package cn.novel.yonren.domain.novel.service.armory.revise;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterIssueEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.authoring.StoryAuthoringService;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier;
import cn.novel.yonren.domain.novel.service.armory.prompt.WritingContractPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.ChapterLengthPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.NarrativeStylePolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.PatchIntegrityPolicy;
import cn.novel.yonren.types.enums.ModelScene;
import cn.novel.yonren.types.utils.JsonParseFallback;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 只删不扩·主编去解释刮油刀：专在轻装写手（DIRECT）出稿后剥离残余解释句与 AI 味套话。
 * 只允许删减或极短缩句，禁止改写文风、扩写与删改人物/数字/对白事实；失败或越界静默保留原稿。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProseScalpelService {

    private static final double MIN_KEEP_RATIO = 0.80;
    private static final double SCALPEL_TEMPERATURE = 0.2;
    private static final String TERMINAL_PUNCTUATIONS = "，,、。！？!?；;";
    private static final Pattern BROKEN_DURATION_CLAUSE = Pattern.compile(
            "(?:^|[。！？!?；;\\r\\n])\\h*(?:缓|等|停|过|顿|静|默|僵|撑|熬)了[，,、。！？!?]");
    private static final Pattern INLINE_ASIDE = Pattern.compile("[—–]+([^—–。！？!?；;\\r\\n]+)[—–]*");
    private static final Pattern SCALPEL_SIGNAL_PATTERN = Pattern.compile(
            "(?:不是|并非|不再是)[^，,。！？!?\\r\\n“”「」]{1,24}[，,。]\\s*(?:而是|是)"
                    + "|不像[^，,。！？!?\\r\\n“”「」]{1,20}[，,]?\\s*更像"
                    + "|没有立刻[^，,。！？!?\\r\\n“”「」]{1,20}[，,]?\\s*而是"
                    + "|——[^—\\r\\n]{4,}——"
                    + "|(?i)\\b(?:somehow|actually|basically|literally|until|however)\\b");

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private final LlmGateway llmGateway;
    private final StoryProperties storyProperties;

    public String trim(StoryVO.Module module, ChapterPlanItemEntity item, String content, int chapterNo) {
        return trim(module, item, content, chapterNo, null);
    }

    public String trim(StoryVO.Module module, ChapterPlanItemEntity item, String content, int chapterNo,
                       StoryContextEntity story) {
        var props = storyProperties == null ? null : storyProperties.getProseScalpel();
        if (props == null || !props.isEnabled() || StringUtils.isBlank(content)) {
            return null;
        }
        int maxPatches = Math.max(1, props.getMaxPatches());
        try {
            String raw = llmGateway.complete(module, LlmCall.builder()
                    .scene(ModelScene.PARAGRAPH_AUDIT)
                    .temperature(SCALPEL_TEMPERATURE)
                    .label("prose-scalpel-第" + chapterNo + "章")
                    .userPrompt(buildPrompt(content, maxPatches, story, chapterNo))
                    .build());
            PatchEnvelope envelope = JsonParseFallback.parse(raw, this::readEnvelope);
            if (envelope == null || envelope.getPatches() == null || envelope.getPatches().isEmpty()) {
                return null;
            }
            List<ChapterReviseService.Patch> validPatches = filterShrinkOnlyPatches(envelope.getPatches(), maxPatches);
            if (validPatches.isEmpty()) {
                return null;
            }
            List<String> keyEvents = item == null ? null : item.getKeyEvents();
            List<String> anchors = buildAnchors(item, content);
            String patched = applySafely(content, validPatches, keyEvents, anchors, chapterNo);
            if (patched == null || patched.equals(content)) {
                return null;
            }
            String normalized = patched.replaceAll("\n{3,}", "\n\n").strip();
            // 保留对白开端的原始空白，避免 strip() 改变既有引文识别器的边界。
            if (!normalized.equals(patched) && NarrativeStylePolicy.quotedTextUnchanged(content, patched)
                    && NarrativeStylePolicy.quotedTextUnchanged(content, normalized)) {
                patched = normalized;
            }
            if (!NarrativeStylePolicy.quotedTextUnchanged(content, patched)
                    || !passesIntegrityAndLength(content, patched, keyEvents, anchors, chapterNo)) {
                return null;
            }
            log.info("第 {} 章去解释刮油刀完成：原 {} 字 → 精修后 {} 字",
                    chapterNo, ChapterLengthPolicy.effectiveCharacterCount(content),
                    ChapterLengthPolicy.effectiveCharacterCount(patched));
            return patched;
        } catch (Exception e) {
            LlmErrorClassifier.rethrowControlSignal(e);
            log.warn("第 {} 章去解释刮油刀异常，保留原稿：{}", chapterNo, e.getMessage());
            return null;
        }
    }

    /** 门控：仅当命中机械超标问题或典型 AI 解释腔/破折号注解/孤立英文虚词时才值得调用刮油刀。 */
    public static boolean shouldTrim(String content) {
        if (StringUtils.isBlank(content)) {
            return false;
        }
        int effectiveChars = ChapterLengthPolicy.effectiveCharacterCount(content);
        if (!NarrativeStylePolicy.inspect(content).issues(effectiveChars).isEmpty()) {
            return true;
        }
        return SCALPEL_SIGNAL_PATTERN.matcher(content).find();
    }

    /** 锁 1：只删不扩锁——禁止 replacement 长于 anchor，等长仅允许末尾标点修正。 */
    static List<ChapterReviseService.Patch> filterShrinkOnlyPatches(List<ChapterReviseService.Patch> rawPatches, int maxPatches) {
        List<ChapterReviseService.Patch> result = new ArrayList<>();
        for (ChapterReviseService.Patch patch : rawPatches) {
            if (patch == null || StringUtils.isBlank(patch.getAnchor()) || patch.getReplacement() == null) {
                continue;
            }
            String anchor = patch.getAnchor();
            String replacement = patch.getReplacement();
            if (anchor.equals(replacement) || replacement.length() > anchor.length()) {
                continue;
            }
            if (replacement.length() == anchor.length() && !isPunctuationOnlyAdjustment(anchor, replacement)) {
                continue;
            }
            result.add(patch);
            if (result.size() >= maxPatches) {
                break;
            }
        }
        return result;
    }

    private static boolean isPunctuationOnlyAdjustment(String anchor, String replacement) {
        int len = anchor.length();
        if (len == 0 || replacement.length() != len) {
            return false;
        }
        char a = anchor.charAt(len - 1);
        char r = replacement.charAt(len - 1);
        return a != r
                && TERMINAL_PUNCTUATIONS.indexOf(a) >= 0
                && TERMINAL_PUNCTUATIONS.indexOf(r) >= 0
                && anchor.regionMatches(0, replacement, 0, len - 1);
    }

    /** 锁 2：优先批量套用；不通过时逐条试套并累计校验长度底线，避免末条越线牵连整批作废。 */
    private String applySafely(String content, List<ChapterReviseService.Patch> validPatches,
                               List<String> keyEvents, List<String> anchors, int chapterNo) {
        List<String> asides = INLINE_ASIDE.matcher(content).results()
                .map(match -> match.group(1).strip()).filter(StringUtils::isNotBlank).distinct().toList();
        ChapterReviseService.PatchOutcome batch = ChapterReviseService.applyPatchesKeepingParagraphs(content, validPatches);
        if (batch.applied() && NarrativeStylePolicy.quotedTextUnchanged(content, batch.content())
                && asides.stream().allMatch(batch.content()::contains)
                && !introducesBrokenDurationClause(content, batch.content())
                && PatchIntegrityPolicy.check(content, batch.content(), keyEvents, anchors, 0, 0).acceptable()
                && passesLengthFloor(content, batch.content(), chapterNo, false)) {
            return batch.content();
        }
        String current = content;
        int applied = 0;
        for (ChapterReviseService.Patch patch : validPatches) {
            ChapterReviseService.PatchOutcome single = ChapterReviseService.applyPatchesKeepingParagraphs(current, List.of(patch));
            if (!single.applied() || !NarrativeStylePolicy.quotedTextUnchanged(current, single.content())) {
                continue;
            }
            String candidate = single.content();
            if (!asides.stream().allMatch(candidate::contains)) {
                continue;
            }
            if (introducesBrokenDurationClause(current, candidate)) {
                log.info("第 {} 章跳过导致残缺动补短语的单条刮油补丁", chapterNo);
                continue;
            }
            PatchIntegrityPolicy.Verdict verdict = PatchIntegrityPolicy.check(current, candidate, keyEvents, anchors, 0, 0);
            if (!verdict.acceptable()) {
                log.info("第 {} 章跳过破坏关键事件/实体/数字锚点的单条刮油补丁：{}", chapterNo, verdict.reason());
                continue;
            }
            if (!passesLengthFloor(content, candidate, chapterNo, true)) {
                continue;
            }
            current = candidate;
            applied++;
        }
        return applied > 0 ? current : null;
    }

    private static List<String> buildAnchors(ChapterPlanItemEntity item, String original) {
        List<String> anchors = new ArrayList<>(
                PatchIntegrityPolicy.characterAnchors(item == null ? null : item.getCharacters()));
        anchors.addAll(PatchIntegrityPolicy.numberAnchors(original));
        if (item != null && StringUtils.isNotBlank(item.getEndingHook())) {
            anchors.addAll(PatchIntegrityPolicy.numberAnchors(item.getEndingHook()));
        }
        return anchors;
    }

    /** 锁 3 & 锁 4：事实与关键事件完整性、语法完整与本次删减的长度底线。 */
    private boolean passesIntegrityAndLength(String original, String patched, List<String> keyEvents,
                                             List<String> anchors, int chapterNo) {
        if (introducesBrokenDurationClause(original, patched)) {
            log.info("第 {} 章刮油补丁留下残缺动补短语，保留原稿", chapterNo);
            return false;
        }
        PatchIntegrityPolicy.Verdict verdict = PatchIntegrityPolicy.check(original, patched, keyEvents, anchors, 0, 0);
        if (!verdict.acceptable()) {
            log.info("第 {} 章刮油补丁被完整性锁拦截，保留原稿：{}", chapterNo, verdict.reason());
            return false;
        }
        return passesLengthFloor(original, patched, chapterNo, true);
    }

    private boolean passesLengthFloor(String original, String candidate, int chapterNo, boolean logOnFail) {
        int originalEffective = ChapterLengthPolicy.effectiveCharacterCount(original);
        int candidateEffective = ChapterLengthPolicy.effectiveCharacterCount(candidate);
        int ratioFloor = (int) (originalEffective * MIN_KEEP_RATIO);
        int floor = originalEffective >= ChapterLengthPolicy.COLLAPSE_FLOOR_CHARACTERS
                ? Math.max(ChapterLengthPolicy.COLLAPSE_FLOOR_CHARACTERS, ratioFloor)
                : ratioFloor;
        if (candidateEffective < floor) {
            if (logOnFail) {
                log.info("第 {} 章刮油后有效字 {} 低于下限 {}（原 {}），回退跳过",
                        chapterNo, candidateEffective, floor, originalEffective);
            }
            return false;
        }
        return true;
    }

    static boolean introducesBrokenDurationClause(String before, String after) {
        return countMatches(BROKEN_DURATION_CLAUSE, after) > countMatches(BROKEN_DURATION_CLAUSE, before);
    }

    private static int countMatches(Pattern pattern, String text) {
        if (StringUtils.isBlank(text)) {
            return 0;
        }
        int count = 0;
        var matcher = pattern.matcher(text);
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    private static String buildPrompt(String content, int maxPatches, StoryContextEntity story, int chapterNo) {
        String mechanicalHint = renderMechanicalStyleHint(content);
        return """
                你是资深网文主编，只做一件事：在不改变剧情、不改动任何引号内人物对白、不新增任何词句的前提下，用定向删除/缩句刮掉正文里残余的“AI解释腔”。
                %s%s

                每条补丁先做删除测试：连读改处前后。若删减会损失事实、证据、人物声口、关键停顿、伏笔或必要衔接，保留原文。
                并做具体性测试：若某处空泛概括只用空词解释空词、不对应具体事实/动作/后果，可按删冗处理，但绝不编造新词句或新细节。

                只处理以下五类问题（最多给出 %d 条补丁）：
                1. 引号外的“不是A，而是B / 并非A，而是B / 不再是A，而是B”：删去虚设的否定前半句，保留肯定内容 B；
                   “是A，而不是B”：删去虚设的否定后半句，保留肯定内容 A（replacement 长度不得超过 anchor）。
                   同理处理无“而”字或多重排比变体（“不是A，是B”“不是A。是B。”“不是A，不是B，是C”“不像A，更像B”“没有立刻A，而是B / 并未立刻A，而是B”）：若前文并无人持有误解 A/B，删去虚设的否定前半句，直接保留肯定陈述 B/C。
                2. 删去动作或对白已经交代过的用意、无新增信息的事后总结，以及重复同一信息的规则或伏笔路标，以及旁白刚科普完招式/阵法/机制原理、紧接着对白又复述同一原理的重复旁白说明。新增的判断、交换条件、情绪余波或人物取舍有叙事作用，应保留。
                3. 人物（尤其是配角）刚露面时的年龄、修为、资历、性格等静态档案介绍，打断节奏的突兀背景百科科普句，以及脱离当下行动的“物证图鉴式”逐项外形/编号/渠道定性细描：删冗余说明，保留现场动作、交易冲突与对白。
                   行内用双破折号/单破折号插入的物品用途注解或设定说明，只删正文别处已有相同原文的重复片段；首次交代的用途、来源、能力、因果或伏笔须保留。
                   例如“星盘里忽然传来一声叹息——那是师父留在星盘里的神念”，若这是唯一交代声音来源的一处，保留整句。
                4. 限知视角下，删除越界解读配角内心或给神态贴标签的冗余说明，按当前视角保留可感知的动作、停顿、神态与对白。保留作者已经授权的切换场景及其中有用的信息。
                5. 中文叙述中偶发混入的孤立英文虚词或连词（如 somehow、until、actually）：直接删除或替换为更短的中文词。

                铁律：
                - 绝对不要扩写，绝对不要重写正常叙事段落，不要润色已经生动的动作、感官与对白。
                - 保留所有出场人名、关键数字、物件位置与因果事件，只删多余“解说词”。
                - anchor 必须逐字复制原稿中唯一出现的连续原文（含标点），replacement 只能是更短文本或空字符串 ""。
                - 删去计时词（如“两息”“半晌”）或修饰词时须保持前后语法完整，严禁删成“缓了，”“等了，”“停了，”这类缺少补语的残句。
                - 删除整句时必须连同其句末标点一起删除，并保证删除后相邻句子仍以完整标点收尾，不得留下以逗号、顿号收尾或缺句号的残句。
                - 没有明显问题时输出 {"patches":[]}。

                只输出 JSON：{"patches":[{"anchor":"原稿逐字唯一片段","replacement":"删减后文本或空串"}]}
                %s
                【待精修正文】
                """.formatted(WritingContractPolicy.renderPerspective(story == null ? null : story.getPerspective()),
                        StoryAuthoringService.renderGuidance(story, chapterNo, chapterNo), maxPatches, mechanicalHint) + content;
    }

    private static String renderMechanicalStyleHint(String content) {
        NarrativeStylePolicy.Observations obs = NarrativeStylePolicy.inspect(content);
        int effectiveChars = ChapterLengthPolicy.effectiveCharacterCount(content);
        List<ChapterIssueEntity> styleIssues = obs.issues(effectiveChars);
        if (styleIssues.isEmpty()) {
            return "";
        }
        boolean overNegativeTurn = false;
        boolean overSimile = false;
        boolean overClosestSimile = false;
        boolean overBreathTiming = false;
        boolean overSummaryCue = false;
        StringBuilder sb = new StringBuilder("\n【本章机械定位的高频重复句式（按需定点清理）】\n");
        for (ChapterIssueEntity issue : styleIssues) {
            if (issue == null || StringUtils.isBlank(issue.getDescription())) {
                continue;
            }
            String desc = issue.getDescription();
            sb.append("- ").append(desc).append('\n');
            if (desc.startsWith("否定转折")) {
                overNegativeTurn = true;
            } else if (desc.startsWith("明喻")) {
                overSimile = true;
            } else if (desc.contains("邻近") && desc.contains("明喻")) {
                overClosestSimile = true;
            } else if (desc.startsWith("按息计时")) {
                overBreathTiming = true;
            } else if (desc.startsWith("旁白小结")) {
                overSummaryCue = true;
            }
        }
        if (overNegativeTurn) {
            appendSampleLine(sb, "否定转折候选", obs.negativeTurns());
        }
        if (overSimile) {
            appendSampleLine(sb, "明喻候选", obs.similes());
        }
        if ((overSimile || overClosestSimile) && obs.closestSimiles().size() >= 3) {
            appendSampleLine(sb, "邻近扎堆明喻", obs.closestSimiles());
        }
        if (overBreathTiming) {
            appendSampleLine(sb, "按息计时候选", obs.breathTimings());
        }
        if (overSummaryCue) {
            appendSampleLine(sb, "旁白小结候选", obs.summaryCues());
        }
        sb.append("清理边界（严格遵守只删不扩且不删人物/数字/事件）：\n");
        if (overSimile || overClosestSimile) {
            sb.append("- 超标明喻：保留最准确、带来新感官信息的 2~3 处，其余只重复已知状态的明喻（“像……/……似的”）删去多余喻体分句，保留本体直写；\n");
        }
        if (overBreathTiming) {
            sb.append("- 超标按“息”计时：保留真正影响行动/冷却/倒计时的明确时限，普通停顿/等待中的“站了五息/停了半息”删去多余计时词；\n");
        }
        if (overNegativeTurn) {
            sb.append("- 超标否定转折：对照第 1 类规则逐处删去虚设否定前半句；\n");
        }
        if (overSummaryCue) {
            sb.append("- 超标旁白小结：删除重复读者已知结论的总结句，保留带来新信息或情绪落点的句子。\n");
        }
        return sb.toString();
    }

    private static void appendSampleLine(StringBuilder sb, String label, List<String> rawSamples) {
        if (rawSamples == null || rawSamples.isEmpty()) {
            return;
        }
        List<String> unique = new ArrayList<>(new LinkedHashSet<>(rawSamples));
        int limit = Math.min(6, unique.size());
        sb.append("  ").append(label).append("示例（").append(unique.size()).append(" 处）：");
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append(" ｜ ");
            sb.append(StringUtils.abbreviate(unique.get(i).strip(), 60));
        }
        sb.append('\n');
    }

    private PatchEnvelope readEnvelope(String raw) {
        try {
            return JSON.readValue(raw, PatchEnvelope.class);
        } catch (Exception ignored) {
            return null;
        }
    }

    @Data
    public static class PatchEnvelope {
        private List<ChapterReviseService.Patch> patches;
    }
}
