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
import cn.novel.yonren.domain.novel.service.armory.quality.ChapterTextMetrics;
import cn.novel.yonren.domain.novel.service.armory.quality.DialogueRatioPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowSpanPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.NarrativeStylePolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.ParagraphStructurePolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.PatchIntegrityPolicy;
import cn.novel.yonren.types.enums.GenreType;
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
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 主编轻精修（信号门控刮油刀）：专在轻装写手（DIRECT）出稿后剥离解释腔、上帝旁白与“动作先行→冒号→短台词”机械交替。
 * 允许删减与适度理顺（单条 ≤+40 字且守住全章 [0.80, 1.08] 比例），由 PatchIntegrityPolicy 守住人名/数字/事件完整；失败或越界静默保留原稿。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProseScalpelService {

    private static final int SHORT_CHAPTER_CHARS = 1800;
    private static final double MIN_KEEP_RATIO = 0.80;
    private static final double MAX_KEEP_RATIO = 1.08;
    private static final double MAX_PATCH_GROWTH_RATIO = 1.08;
    private static final int MAX_PATCH_GROWTH_CHARS = 40;
    private static final double SCALPEL_TEMPERATURE = 0.2;
    private static final String TERMINAL_PUNCTUATIONS = "，,、。！？!?；;";
    private static final Pattern BROKEN_DURATION_CLAUSE = Pattern.compile(
            "(?:^|[。！？!?；;\\r\\n])\\h*(?:缓|等|停|过|顿|静|默|僵|撑|熬)了[，,、。！？!?]");
    private static final Pattern SCALPEL_SIGNAL_PATTERN = Pattern.compile(
            "(?:不是|并非|不再是)[^，,。！？!?\\r\\n“”「」]{1,24}[，,。]\\s*(?:而是|是)"
                    + "|不像[^，,。！？!?\\r\\n“”「」]{1,20}[，,]?\\s*更像"
                    + "|没有立刻[^，,。！？!?\\r\\n“”「」]{1,20}[，,]?\\s*而是"
                    + "|——[^—\\r\\n]{4,}——"
                    + "|(?i)\\b(?:somehow|actually|basically|literally|until|however)\\b");
    private static final Pattern ANY_QUOTE_SPAN = Pattern.compile(
            "“[^”\\r\\n]*”|「[^」\\r\\n]*」|『[^』\\r\\n]*』|‘[^’\\r\\n]*’|\"[^\"\\r\\n]*\"");
    private static final Pattern INTERIOR_OR_SUBTEXT = Pattern.compile(
            "心[里底头中下]|内心|脑海|暗自|暗想|盘算|权衡|琢磨|想[到起]|以为|料到|意识到|明白|察觉|记得|回[想忆]"
                    + "|后怕|后悔|愧疚|不甘|委屈|迟疑|犹豫|忍住|才敢|说不清|想不通|拿不准"
                    + "|话到嘴边|咽(?:了)?回|(?:没[有能]?|不敢|不肯)说(?:出口|出来)|不[愿敢]承认"
                    + "|质疑|问的不是|为什么|为何|怎么会|难道|凭什么|[？?]");
    private static final Pattern LONG_QUOTE_SPAN = Pattern.compile("“[^”\\r\\n]{6,}”|「[^」\\r\\n]{6,}」|\"[^\"\\r\\n]{6,}\"");
    private static final Pattern SENTENCE_SPLIT = Pattern.compile("(?<=[。！？!?])|\\r?\\n+");
    private static final Pattern REACTION_SILENCE_PATTERN = Pattern.compile("没吭声|没接话|没说话|没再问|没应声|不说话了|不再说话");
    private static final Pattern REACTION_PAUSE_PATTERN = Pattern.compile("愣了一下|怔了一下|顿了一下|顿了顿|停了停|手一顿");
    private static final Pattern REACTION_FACE_PATTERN = Pattern.compile("嘴角一扯|嘴角动了动|嘴角勾了勾|嘴角微微一勾|眉头拧|皱了皱眉|眉梢一挑");
    private static final Pattern NON_WORD_PATTERN = Pattern.compile("[^\\p{IsHan}\\p{IsLetter}\\p{IsDigit}]");
    private static final int REACTION_TOTAL_THRESHOLD = 6;
    private static final int REACTION_FAMILY_THRESHOLD = 4;
    private static final int REPLAY_WINDOW = 5;
    private static final int REPLAY_MIN_NORM_CHARS = 18;
    private static final int REPLAY_MIN_COMMON_BIGRAMS = 8;
    private static final double REPLAY_MIN_OVERLAP = 0.25;
    private static final int REPLAY_MIN_LCS = 9;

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
        if (props == null || !props.isEnabled()) {
            return null;
        }
        var metrics = new ChapterTextMetrics();
        int maxPatches = Math.max(1, props.getMaxPatches());
        try {
            if (!shouldAttemptTrim(content, metrics, props.isGateBySignals())) {
                return null;
            }
            String raw = llmGateway.complete(module, LlmCall.builder()
                    .scene(ModelScene.PARAGRAPH_AUDIT)
                    .temperature(SCALPEL_TEMPERATURE)
                    .label("prose-scalpel-第" + chapterNo + "章")
                    .userPrompt(buildPrompt(content, maxPatches, story, chapterNo, metrics))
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
            String genreCode = story == null ? null : GenreType.match(story.getTheme(), story.getStyle()).getCode();
            String patched = applySafely(content, validPatches, keyEvents, anchors, genreCode, chapterNo);
            if (patched == null || patched.equals(content)) {
                return null;
            }
            String normalized = patched.replaceAll("\n{3,}", "\n\n").strip();
            // 排空也可能改变重排后的对白占比，先验再采纳；不安全则保留已通过的补丁稿。
            if (!normalized.equals(patched) && passesMechanicalGuard(patched, normalized, genreCode)) {
                patched = normalized;
            }
            if (!passesMechanicalGuard(content, patched, genreCode)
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

    /** 旧信号探针：保留仅凭典型解释腔触发的行为，不在此处做篇幅门控。 */
    public static boolean shouldTrim(String content) {
        return shouldTrim(content, null);
    }

    public static boolean shouldTrim(String content, ChapterTextMetrics sharedMetrics) {
        if (StringUtils.isBlank(content)) {
            return false;
        }
        ChapterTextMetrics metrics = sharedMetrics == null ? new ChapterTextMetrics() : sharedMetrics;
        return !metrics.narrative(content).issues(metrics.effectiveChars(content)).isEmpty()
                || SCALPEL_SIGNAL_PATTERN.matcher(content).find()
                || hasRepeatedMechanicalSignals(content);
    }

    /** 短章优先保住篇幅；无论是否开启常规信号门控，都只因机械写法确实扎堆才试剪。 */
    public static boolean shouldAttemptTrim(String content, ChapterTextMetrics sharedMetrics, boolean gateBySignals) {
        if (StringUtils.isBlank(content)) {
            return false;
        }
        ChapterTextMetrics metrics = sharedMetrics == null ? new ChapterTextMetrics() : sharedMetrics;
        int effectiveChars = metrics.effectiveChars(content);
        if (effectiveChars >= SHORT_CHAPTER_CHARS) {
            return !gateBySignals || shouldTrim(content, metrics);
        }
        var narrative = metrics.narrative(content);
        // 叙述策略对首次旁白小结也提示复核；这只是一处词面候选，不算短章机械超阈。
        boolean singleSummaryCue = narrative.summaryCues().size() == 1;
        return narrative.issues(effectiveChars).stream()
                .anyMatch(issue -> !singleSummaryCue || !issue.getDescription().startsWith("旁白小结"))
                || hasRepeatedMechanicalSignals(content);
    }

    private static boolean hasRepeatedMechanicalSignals(String content) {
        return !detectMechanicalReactionOveruse(content).isEmpty()
                || !findAdjacentParagraphActionReplays(content).isEmpty()
                || NarrativeStylePolicy.countActionLeadDialogueStreak(content) >= 3
                || NarrativeStylePolicy.countInlineAsideDashes(content) >= 4
                || hasStructuralAiSignals(content);
    }

    /** 信号 A：识别非对白叙述中扎堆出现的机械反应过渡套话（沉默回避 / 愣顿停顿 / 嘴角眉头）。 */
    static List<String> detectMechanicalReactionOveruse(String content) {
        if (StringUtils.isBlank(content)) {
            return List.of();
        }
        int silenceCount = 0;
        int pauseCount = 0;
        int faceCount = 0;
        LinkedHashSet<String> samples = new LinkedHashSet<>();
        // 先剔除引号内文本，否则对白句末标点会拆散引号，误把台词中的词计作叙述反应。
        for (String rawSentence : SENTENCE_SPLIT.split(ANY_QUOTE_SPAN.matcher(content).replaceAll(" "))) {
            String sentence = rawSentence.strip();
            if (sentence.isEmpty()) {
                continue;
            }
            int sHits = countMatches(REACTION_SILENCE_PATTERN, sentence);
            int pHits = countMatches(REACTION_PAUSE_PATTERN, sentence);
            int fHits = countMatches(REACTION_FACE_PATTERN, sentence);
            if (sHits > 0 || pHits > 0 || fHits > 0) {
                silenceCount += sHits;
                pauseCount += pHits;
                faceCount += fHits;
                if (samples.size() < 6) {
                    samples.add(sentence);
                }
            }
        }
        int total = silenceCount + pauseCount + faceCount;
        if (total >= REACTION_TOTAL_THRESHOLD
                || silenceCount >= REACTION_FAMILY_THRESHOLD
                || pauseCount >= REACTION_FAMILY_THRESHOLD
                || faceCount >= REACTION_FAMILY_THRESHOLD) {
            return List.copyOf(samples);
        }
        return List.of();
    }

    /** 信号 B：识别邻近段落（间距 1~5 段）或章末刚做完同一套动作又机械重复一次的鬼打墙段落。 */
    static List<String> findAdjacentParagraphActionReplays(String content) {
        if (StringUtils.isBlank(content)) {
            return List.of();
        }
        List<String> paragraphs = new ArrayList<>();
        List<String> norms = new ArrayList<>();
        List<Set<String>> bigramsList = new ArrayList<>();
        for (String line : content.split("\\r?\\n")) {
            String p = line.strip();
            if (p.isEmpty()) {
                continue;
            }
            String stripped = LONG_QUOTE_SPAN.matcher(p).replaceAll("");
            String norm = NON_WORD_PATTERN.matcher(stripped).replaceAll("");
            if (norm.length() < REPLAY_MIN_NORM_CHARS) {
                continue;
            }
            paragraphs.add(p);
            norms.add(norm);
            bigramsList.add(extractBigrams(norm));
        }
        LinkedHashSet<String> replayed = new LinkedHashSet<>();
        for (int i = 0; i < paragraphs.size(); i++) {
            int maxJ = Math.min(paragraphs.size() - 1, i + REPLAY_WINDOW);
            for (int j = i + 1; j <= maxJ; j++) {
                String normA = norms.get(i);
                String normB = norms.get(j);
                Set<String> a = bigramsList.get(i);
                Set<String> b = bigramsList.get(j);
                int common = countIntersection(a, b);
                int minSize = Math.min(a.size(), b.size());
                double overlap = minSize == 0 ? 0.0 : (double) common / minSize;
                int lcs = ForeshadowSpanPolicy.longestCommonSubstringText(normA, normB).length();
                if ((common >= REPLAY_MIN_COMMON_BIGRAMS && overlap >= REPLAY_MIN_OVERLAP)
                        || lcs >= REPLAY_MIN_LCS) {
                    replayed.add(paragraphs.get(j));
                    if (replayed.size() >= 4) {
                        return List.copyOf(replayed);
                    }
                }
            }
        }
        return List.copyOf(replayed);
    }

    /** 信号 C：纯叙述碎段连发或重复段首（刻意不纳入 repeatedShortSentences，避免误伤反复出现的人物短对白引导句）。 */
    private static boolean hasStructuralAiSignals(String content) {
        NarrativeStylePolicy.StructureObservations structure = NarrativeStylePolicy.inspectStructure(content);
        return structure.hasFragmentedNarration() || !structure.repeatedParagraphLeads().isEmpty();
    }

    private static Set<String> extractBigrams(String norm) {
        Set<String> bigrams = new HashSet<>();
        for (int i = 0; i + 1 < norm.length(); i++) {
            bigrams.add(norm.substring(i, i + 2));
        }
        return bigrams;
    }

    private static int countIntersection(Set<String> a, Set<String> b) {
        int count = 0;
        for (String s : a) {
            if (b.contains(s)) {
                count++;
            }
        }
        return count;
    }

    /** 锁 1：节制精修上限——允许删减与温和顺句，拒绝无意义改动或超限扩写（≤ max(anchor*1.08, anchor+12) 且绝对增量 ≤ +40 字）。 */
    static List<ChapterReviseService.Patch> filterShrinkOnlyPatches(List<ChapterReviseService.Patch> rawPatches, int maxPatches) {
        List<ChapterReviseService.Patch> result = new ArrayList<>();
        for (ChapterReviseService.Patch patch : rawPatches) {
            if (patch == null || StringUtils.isBlank(patch.getAnchor()) || patch.getReplacement() == null) {
                continue;
            }
            String anchor = patch.getAnchor();
            String replacement = ParagraphStructurePolicy.stripStarMarkup(patch.getReplacement());
            if (anchor.equals(replacement) || anchor.contains("\n") || anchor.contains("\r")
                    || replacement.contains("\n") || replacement.contains("\r")) {
                continue;
            }
            int maxAllowed = Math.min(anchor.length() + MAX_PATCH_GROWTH_CHARS,
                    Math.max(anchor.length() + 12, (int) Math.ceil(anchor.length() * MAX_PATCH_GROWTH_RATIO)));
            if (replacement.length() > maxAllowed) {
                continue;
            }
            patch.setReplacement(replacement);
            result.add(patch);
            if (result.size() >= maxPatches) {
                break;
            }
        }
        return result;
    }

    /** 对白守卫：禁止改变或删掉任何引号内的对白文本与顺序，只允许调整引号外的动作引导语与旁白。 */
    private static boolean preservesDialoguePresence(String before, String after) {
        return extractQuotedSpans(before).equals(extractQuotedSpans(after));
    }

    private static List<String> extractQuotedSpans(String text) {
        if (StringUtils.isBlank(text)) {
            return List.of();
        }
        List<String> spans = new ArrayList<>();
        var matcher = ANY_QUOTE_SPAN.matcher(text);
        while (matcher.find()) {
            spans.add(matcher.group());
        }
        return spans;
    }

    /** 批量、逐条及终稿共用；保守保护疑似心理段，且不以删叙述把对白占比推过上限或继续推高。 */
    private static boolean passesMechanicalGuard(String before, String after, String genreCode) {
        if (!preservesDialoguePresence(before, after) || !preservesInteriorParagraphs(before, after)) {
            return false;
        }
        var original = before.lines().filter(line -> !line.isBlank()).iterator();
        for (String line : after.lines().filter(s -> !s.isBlank()).toList()) {
            if (!original.hasNext()) return false;
            String prior = original.next().stripTrailing();
            // 轻修不得把正常收束的段落截在引出下文的标点上。
            String edited = line.stripTrailing();
            if ("—：:；;".indexOf(edited.charAt(edited.length() - 1)) >= 0
                    && !prior.endsWith(edited.substring(edited.length() - 1))) return false;
        }
        return !original.hasNext() && preservesDialogueRatio(before, after, genreCode);
    }

    static boolean preservesDialogueRatio(String before, String after, String genreCode) {
        double afterRatio = DialogueRatioPolicy.ratioOf(ParagraphStructurePolicy.reparagraph(after));
        return !DialogueRatioPolicy.ratioTooHigh(afterRatio, genreCode)
                || afterRatio <= DialogueRatioPolicy.ratioOf(ParagraphStructurePolicy.reparagraph(before));
    }

    private static boolean preservesInteriorParagraphs(String before, String after) {
        // 只在叙述部分找心理/认知/潜台词线索；命中即保留整段，而不是让一个新写的同类词抵消删段。
        var remaining = new ArrayList<>(after.lines().map(String::strip).toList());
        return before.lines().map(String::strip)
                .filter(line -> INTERIOR_OR_SUBTEXT.matcher(ANY_QUOTE_SPAN.matcher(line).replaceAll(" ")).find())
                .allMatch(remaining::remove);
    }

    /** 锁 2：优先批量套用；不通过时逐条试套并累计校验长度底线，避免末条越线牵连整批作废。 */
    private String applySafely(String content, List<ChapterReviseService.Patch> validPatches,
                               List<String> keyEvents, List<String> anchors, String genreCode, int chapterNo) {
        ChapterReviseService.PatchOutcome batch = ChapterReviseService.applyPatchesKeepingParagraphs(content, validPatches);
        if (batch.applied() && passesMechanicalGuard(content, batch.content(), genreCode)
                && !introducesBrokenDurationClause(content, batch.content())
                && PatchIntegrityPolicy.check(content, batch.content(), keyEvents, anchors, 0, 0).acceptable()
                && passesLengthBounds(content, batch.content(), chapterNo, false)) {
            return batch.content();
        }
        String current = content;
        int applied = 0;
        for (ChapterReviseService.Patch patch : validPatches) {
            if (!preservesPatchDialogue(patch)) {
                continue;
            }
            ChapterReviseService.PatchOutcome single = ChapterReviseService.applyPatchesKeepingParagraphs(current, List.of(patch));
            if (!single.applied() || !passesMechanicalGuard(current, single.content(), genreCode)) {
                continue;
            }
            String candidate = single.content();
            if (introducesBrokenDurationClause(current, candidate)) {
                log.info("第 {} 章跳过导致残缺动补短语的单条刮油补丁", chapterNo);
                continue;
            }
            PatchIntegrityPolicy.Verdict verdict = PatchIntegrityPolicy.check(current, candidate, keyEvents, anchors, 0, 0);
            if (!verdict.acceptable()) {
                log.info("第 {} 章跳过破坏关键事件/实体/数字锚点的单条刮油补丁：{}", chapterNo, verdict.reason());
                continue;
            }
            if (!passesLengthBounds(content, candidate, chapterNo, true)) {
                continue;
            }
            current = candidate;
            applied++;
        }
        return applied > 0 ? current : null;
    }

    private static boolean preservesPatchDialogue(ChapterReviseService.Patch patch) {
        return extractQuotedSpans(patch.getAnchor()).equals(extractQuotedSpans(patch.getReplacement()));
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

    /** 锁 3 & 锁 4：事实与关键事件完整性、语法完整与全章有效字数上下限（[0.80, 1.08]）。 */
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
        return passesLengthBounds(original, patched, chapterNo, true);
    }

    private boolean passesLengthBounds(String original, String candidate, int chapterNo, boolean logOnFail) {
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
        int ceiling = (int) Math.ceil(originalEffective * MAX_KEEP_RATIO);
        if (candidateEffective > ceiling) {
            if (logOnFail) {
                log.info("第 {} 章刮油后有效字 {} 超过全章上限 {}（原 {}×1.08），回退跳过",
                        chapterNo, candidateEffective, ceiling, originalEffective);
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

    private static String buildPrompt(String content, int maxPatches, StoryContextEntity story, int chapterNo,
                                      ChapterTextMetrics metrics) {
        String mechanicalHint = renderMechanicalStyleHint(content, metrics);
        return """
                你是资深网文主编，只做一件事：在不改变剧情、人物立场、人名数字与已发生事实的前提下，用精炼删除或微调理顺正文里残余的“AI解释腔与机械节奏套话”。
                %s%s

                每条补丁先做删除与必要性测试：连读改处前后。若删减会损失事实、证据、人物声口、关键停顿、伏笔或必要衔接，保留原文。
                并做具体性测试：若某处空泛概括只用空词解释空词、不对应具体事实/动作/后果，可按删冗处理，绝不凭空编造新事件或新设定。
                贴身心理、记忆与认知反差、情绪余波、潜台词和配角的真实质疑不是解释腔。即使用了否定转折、因果词或破折号也要保留，不把内心权衡改成台词。拿不准是否冗余，就保留原稿，不出补丁。

                聚焦清理以下核心靶点（最多给出 %d 条补丁）：
                1. 上帝旁白与破折号注解（——……—— / 括号补充动机）：只删出戏的事后科普与“替读者划重点”的破折号插叙，保留唯一用途、伏笔和贴身心理。
                2. 人物自我解释动机与否定转折套话：
                   - 引号外“不是A，而是B / 并非A，而是B / 不再是A，而是B”“是A，而不是B”“不像A，更像B”“没有立刻A，而是B”：只有否定项是虚设、转折不承载真实判断时，才去掉虚设项，保留肯定句。
                   - 删去“这是因为/意味着/归根结底”等只复述已知的事后复盘，以及动作或对白已交代过的旁白说明（紧接对白、只复述同一原理的旁白可精简）。有新决策或情绪余波的句子保留。
                3. 连续机械动作引导与扎堆微动作套话（如反复“没吭声/愣了一下/顿了顿/嘴角一扯”）：可删改引号外多余的动作垫步，或理顺情绪承接，严禁改动任何引号内的对白文字。
                4. 明喻扎堆、静态档案插播与孤立英文虚词：删去配角出场百科简历、重叠明喻喻体分句以及 somehow/actually/until 等中文叙述中的杂词，保留现场交易与冲突。

                铁律：
                - 只在段内做必要删除或微调顺句，不得跨段、清空整段或留下悬空的引导语（全章及单条均不允许扩写，禁止改变剧情走向或吞掉伏笔）。
                - 保留所有出场人名、关键数字、物件位置与因果事件，严禁修改或删空任何引号内的对白内容。
                - anchor 必须逐字复制原稿中唯一出现的连续原文（含标点），允许温和顺句或删减为更干净的表达（或 ""）。
                - 删去计时词（如“两息”“半晌”）或修饰词时须保持前后语法完整，严禁删成“缓了，”“等了，”“停了，”这类缺少补语的残句。
                - 删除整句时连同其句末标点一起删除，保持相邻句子标点完整。
                - 没有明显问题时输出 {"patches":[]}。

                只输出 JSON：{"patches":[{"anchor":"原稿逐字唯一片段","replacement":"精修后文本或空串"}]}
                %s
                【待精修正文】
                """.formatted(WritingContractPolicy.renderPerspective(story == null ? null : story.getPerspective()),
                        StoryAuthoringService.renderGuidance(story, chapterNo, chapterNo), maxPatches, mechanicalHint) + content;
    }

    private static String renderMechanicalStyleHint(String content, ChapterTextMetrics metrics) {
        NarrativeStylePolicy.Observations obs = metrics.narrative(content);
        List<ChapterIssueEntity> styleIssues = obs.issues(metrics.effectiveChars(content));
        List<String> reactionOveruse = detectMechanicalReactionOveruse(content);
        List<String> adjacentReplays = findAdjacentParagraphActionReplays(content);
        int actionDialogueStreak = NarrativeStylePolicy.countActionLeadDialogueStreak(content);
        int dashAsideCount = NarrativeStylePolicy.countInlineAsideDashes(content);
        NarrativeStylePolicy.StructureObservations structureObs = NarrativeStylePolicy.inspectStructure(content);
        boolean hasStructureIssue = structureObs.hasFragmentedNarration()
                || !structureObs.repeatedParagraphLeads().isEmpty();
        if (styleIssues.isEmpty() && reactionOveruse.isEmpty() && adjacentReplays.isEmpty()
                && !hasStructureIssue && actionDialogueStreak < 3 && dashAsideCount < 4) {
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
        if (!reactionOveruse.isEmpty()) {
            sb.append("- 机械反应套话扎堆（沉默回避/愣顿停顿/嘴角眉头类反复出现）\n");
        }
        if (!adjacentReplays.isEmpty()) {
            sb.append("- 邻近段落动作复读（疑似鬼打墙重复动作共 ").append(adjacentReplays.size()).append(" 处）\n");
        }
        if (actionDialogueStreak >= 3) {
            sb.append("- 连续“动作先行→冒号→短台词”机械交替（最长连续 ").append(actionDialogueStreak).append(" 段）\n");
        }
        if (dashAsideCount >= 4) {
            sb.append("- 双破折号旁白解释偏多（共 ").append(dashAsideCount).append(" 处——请剥离上帝视角的注解）\n");
        }
        if (hasStructureIssue) {
            sb.append("- 结构节奏信号：").append(structureObs.renderSummary()).append('\n');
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
        if (!reactionOveruse.isEmpty()) {
            appendSampleLine(sb, "机械反应套话候选", reactionOveruse);
        }
        if (!adjacentReplays.isEmpty()) {
            appendSampleLine(sb, "邻近动作复读候选", adjacentReplays);
        }
        sb.append("清理边界（严格遵守只删不扩且不删人物/数字/事件）：\n");
        if (overSimile || overClosestSimile) {
            sb.append("- 超标明喻：保留最准确、带来新感官信息的 2~3 处，其余只重复已知状态的明喻（“像……/……似的”）删去多余喻体分句，保留本体直写；\n");
        }
        if (overBreathTiming) {
            sb.append("- 超标按“息”计时：保留真正影响行动/冷却/倒计时的明确时限，普通停顿/等待中的“站了五息/停了半息”删去多余计时词；\n");
        }
        if (overNegativeTurn) {
            sb.append("- 超标否定转折：对照第 2 类规则，只删不承载真实判断的虚设否定项；\n");
        }
        if (overSummaryCue) {
            sb.append("- 超标旁白小结：删除重复读者已知结论的总结句，保留带来新信息或情绪落点的句子。\n");
        }
        if (!reactionOveruse.isEmpty()) {
            sb.append("- 超标机械反应套话：仅保留真正转折情绪或停顿需要的一两处，其余单纯占位用的“没吭声/愣了一下/顿了顿/嘴角一扯”整句或整分句删去；\n");
        }
        if (!adjacentReplays.isEmpty()) {
            sb.append("- 邻近动作复读：若后段与前文只是重复同一套收起/折叠/交代动作而无新结果，整段删去以免章末鬼打墙。\n");
        }
        if (hasStructureIssue) {
            sb.append("- 碎段/重复段首：在不改动引号对白的前提下，删去纯重复过渡短句。\n");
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
