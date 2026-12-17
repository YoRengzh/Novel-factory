package cn.novel.yonren.domain.novel.service.armory.writer;

import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.LedgerEntry;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.StoryCommandAssembler;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ConsistencyIndexService;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import java.util.regex.Pattern;

/** DIRECT 路径的按需装配：不建立全量规划前缀，只准备正文会实际消费的语义材料。 */
public final class WriterContextSupport {

    private static final int INITIAL_SETTING_CLIP_CHARS = 180;
    private static final int DIRECT_MEMORY_RECALL_CHARS = 350;
    private static final int DIRECT_RECENT_SYNOPSIS_CHARS = 700;
    private static final int DIRECT_RECENT_SYNOPSIS_ITEM_CHARS = 220;
    private static final int DIRECT_RECENT_SYNOPSIS_CHAPTERS = 3;
    private static final int DIRECT_COMPACT_LAST_CHAPTER_CHARS = 140;
    private static final int DIRECT_COMPACT_EARLIER_CHARS = 100;
    private static final int DIRECT_COMPACT_TOTAL_CHARS = 400;
    private static final int CONTINUITY_LIMIT = 3;
    private static final Pattern MATCH_DELIMITERS = Pattern.compile("[\\s，。；：、“”‘’（）()《》]");
    private static final Pattern WORD_BOUNDARY = Pattern.compile("[^\\p{IsHan}A-Za-z0-9]+");
    private static final String RECENT_SYNOPSIS_HEADER =
            "【近章前情】续接已发生的交涉与结果。摘要供写手衔接，各人物只能使用自己已获知的信息。";

    private WriterContextSupport() {
    }

    public static String edgeState(ChapterMemoryService memory, List<ChapterSummaryEntity> summaries) {
        return edgeState(memory.renderLedgerEdgeFacts(summaries));
    }

    public static String edgeState(String facts) {
        return StringUtils.isBlank(facts) ? "" :
                "【截至上一章末的核心状态】关键物品、伤势与核心能力状态须保持连续；常规地点切换可利落剪接转场，不必逐帧描写走路或开关门。\n"
                        + facts;
    }

    /**
     * DIRECT 写手统一合并版开场状态：合并上章核心物态（自动剥离与【世界与时间基准】重复的时间线）+ 在场人物状态 + 此前选择观察，
     * 把原来相互重叠的四张状态表收敛成一张干净的【本章开场状态】。
     */
    public static String mergedOpeningState(String edgeFacts, String castStatesText, String feedbackText) {
        List<String> lines = new ArrayList<>();
        if (StringUtils.isNotBlank(edgeFacts)) {
            for (String line : edgeFacts.lines().toList()) {
                String trimmed = line.strip();
                if (!trimmed.isEmpty() && !trimmed.startsWith("- 时间与地点：")) {
                    lines.add(trimmed);
                }
            }
        }
        if (StringUtils.isNotBlank(castStatesText)) {
            for (String line : castStatesText.lines().toList()) {
                String trimmed = line.strip();
                if (!trimmed.isEmpty() && !trimmed.startsWith("【")) {
                    lines.add(trimmed);
                }
            }
        }
        if (StringUtils.isNotBlank(feedbackText)) {
            for (String line : feedbackText.lines().toList()) {
                String trimmed = line.strip();
                if (!trimmed.isEmpty() && !trimmed.startsWith("【")) {
                    lines.add(trimmed);
                }
            }
        }
        if (lines.isEmpty()) {
            return "";
        }
        return "【本章开场状态】仅作入场基准。物品归属以关键物现状为准，人物记录用于理解处境与决定。场内变化随后生效。\n" + String.join("\n", lines);
    }

    /** 伏笔只保留与本章计划有文本关联的条目；无关联时不用全量账本占据正文注意力。 */
    public static String relevantContinuity(ChapterMemoryService memory,
                                            List<ChapterSummaryEntity> summaries,
                                            ChapterPlanItemEntity item) {
        String plan = planText(item);
        String normalizedPlan = MATCH_DELIMITERS.matcher(plan).replaceAll("");
        if (normalizedPlan.length() < 4) {
            return "";
        }
        List<ChapterMemoryService.PendingForeshadow> exact = new ArrayList<>();
        List<ChapterMemoryService.PendingForeshadow> partial = new ArrayList<>();
        for (var pending : memory.buildPendingForeshadowDetailed(summaries)) {
            if (exactMatch(plan, normalizedPlan, pending.content()) || exactMatch(plan, normalizedPlan, pending.excerpt())) {
                exact.add(pending);
                if (exact.size() == CONTINUITY_LIMIT) {
                    break;
                }
            } else if (partial.size() < CONTINUITY_LIMIT
                    && (partialMatch(normalizedPlan, pending.content()) || partialMatch(normalizedPlan, pending.excerpt()))) {
                partial.add(pending);
            }
        }
        List<String> related = Stream.concat(exact.stream(), partial.stream())
                .limit(CONTINUITY_LIMIT).map(WriterContextSupport::renderContinuityItem).toList();
        if (related.isEmpty()) {
            return "";
        }
        return "【与本章有关的未收线索】只在场景实际触及时处理，不为回收而增加事件；本章未兑现的线索仍保持未决。\n"
                + String.join("\n", related);
    }

    private static String renderContinuityItem(ChapterMemoryService.PendingForeshadow item) {
        String content = item.content().strip();
        if (StringUtils.isBlank(item.excerpt())) {
            return "- " + content;
        }
        String excerpt = item.excerpt().strip();
        if (content.contains(excerpt)) {
            return "- " + content;
        }
        return "- " + content + "（原话：" + excerpt + "）";
    }

    /**
     * 在场人物的物理末态。角色账本含情绪/认知等混合文本，不能假装这里只有物理事实；
     * 因此只取当前人物的最新条目并标明它是"开场前状态"，由场内新证据更新，不注入历史证据和章号。
     */
    public static String castStates(ChapterMemoryService memory,
                                    List<cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity> summaries,
                                    ChapterPlanItemEntity item) {
        if (item == null) return "";
        return castStates(memory.buildCharacterLedger(summaries), item);
    }

    public static String castStates(List<LedgerEntry> characters, ChapterPlanItemEntity item) {
        if (item == null || characters == null || characters.isEmpty()) return "";
        Set<String> cast = new LinkedHashSet<>();
        if (item.getCharacters() != null) {
            item.getCharacters().stream().filter(StringUtils::isNotBlank).forEach(cast::add);
        }
        if (item.getScenes() != null) {
            item.getScenes().stream().filter(Objects::nonNull)
                    .forEach(scene -> scene.characters().stream().filter(StringUtils::isNotBlank).forEach(cast::add));
        }
        List<String> states = characters.stream()
                .filter(entry -> cast.contains(entry.getName()))
                .filter(entry -> StringUtils.isNotBlank(entry.getStatus()))
                .limit(8)
                .map(entry -> entry.isReversalSuspect()
                        ? "- " + entry.getName() + "：生死记录存在冲突，复活尚未确认；不得作为已恢复行动能力的依据"
                        : "- " + entry.getName() + "：" + entry.getStatus().strip())
                .toList();
        if (states.isEmpty()) return "";
        return "【本章开场前的在场人物状态】场内发生的新变化以实际正文为准，不把这份开场状态反复写回。\n"
                + String.join("\n", states);
    }

    /** 供给 DIRECT 写手的近几章事件摘要，避免跨章忘记已发生过的对话、判定与交涉。 */
    public static String recentSynopsis(List<ChapterSummaryEntity> summaries, int currentChapterNo) {
        if (summaries == null || summaries.isEmpty() || currentChapterNo <= 1) {
            return "";
        }
        List<ChapterSummaryEntity> recent = summaries.stream()
                .filter(s -> s != null && s.getChapterNo() != null
                        && s.getChapterNo() < currentChapterNo && StringUtils.isNotBlank(s.getSummary()))
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();
        if (recent.isEmpty()) {
            return "";
        }
        int start = Math.max(0, recent.size() - DIRECT_RECENT_SYNOPSIS_CHAPTERS);
        List<String> lines = new ArrayList<>();
        for (int i = start; i < recent.size(); i++) {
            ChapterSummaryEntity item = recent.get(i);
            String clipped = clipSynopsis(item.getSummary());
            lines.add("- 第" + item.getChapterNo() + "章：" + clipped);
        }
        while (lines.size() > 1 && formattedSynopsisLength(lines) > DIRECT_RECENT_SYNOPSIS_CHARS) {
            lines.remove(0);
        }
        return RECENT_SYNOPSIS_HEADER + "\n" + String.join("\n", lines);
    }

    /**
     * DIRECT 写手紧凑前情：恢复首尾双端摘录，保留第 N-1 章核心概要（≤140字）
     * 以及第 N-2、N-3 章各 ≤100字概要，既控预算又避免中后段关键交割与承诺因单向截断丢失。
     */
    public static String recentCompactSynopsis(List<ChapterSummaryEntity> summaries, int currentChapterNo) {
        if (summaries == null || summaries.isEmpty() || currentChapterNo <= 1) {
            return "";
        }
        List<ChapterSummaryEntity> recent = summaries.stream()
                .filter(s -> s != null && s.getChapterNo() != null
                        && s.getChapterNo() < currentChapterNo && StringUtils.isNotBlank(s.getSummary()))
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();
        if (recent.isEmpty()) {
            return "";
        }
        int start = Math.max(0, recent.size() - DIRECT_RECENT_SYNOPSIS_CHAPTERS);
        List<String> lines = new ArrayList<>();
        for (int i = start; i < recent.size(); i++) {
            ChapterSummaryEntity item = recent.get(i);
            boolean isPrev = Integer.valueOf(currentChapterNo - 1).equals(item.getChapterNo());
            int cap = isPrev ? DIRECT_COMPACT_LAST_CHAPTER_CHARS : DIRECT_COMPACT_EARLIER_CHARS;
            String clipped = clipDualEnds(item.getSummary().strip(), cap);
            lines.add("- 第" + item.getChapterNo() + "章：" + clipped);
        }
        while (lines.size() > 1 && String.join("\n", lines).length() > DIRECT_COMPACT_TOTAL_CHARS) {
            lines.remove(0);
        }
        return "【近章前情】仅作衔接参考，写手各人物只能使用自己已获知的信息。\n" + String.join("\n", lines);
    }

    private static String clipDualEnds(String raw, int cap) {
        if (StringUtils.isBlank(raw) || cap <= 0) {
            return "";
        }
        String text = raw.strip();
        if (text.length() <= cap) {
            return text;
        }
        String sep = "……";
        if (cap <= sep.length() + 8) {
            return clipAtBoundary(text, cap);
        }
        int headBudget = Math.max(24, (cap - sep.length()) * 2 / 5);
        String opening = clipAtBoundary(text, headBudget);
        if (opening.endsWith("…")) {
            opening = opening.substring(0, opening.length() - 1).stripTrailing();
        }
        int tailBudget = cap - opening.length() - sep.length();
        if (tailBudget <= 8) {
            return clipAtBoundary(text, cap);
        }
        String rawTail = text.substring(Math.max(opening.length(), text.length() - tailBudget)).stripLeading();
        String alignedTail = rawTail;
        for (int i = 0; i < rawTail.length() / 2; i++) {
            if ("。！？；\n".indexOf(rawTail.charAt(i)) >= 0) {
                String after = rawTail.substring(i + 1).stripLeading();
                if (after.length() >= Math.max(8, tailBudget / 2)) {
                    alignedTail = after;
                }
                break;
            }
        }
        return opening + sep + alignedTail;
    }

    private static int formattedSynopsisLength(List<String> lines) {
        int linesLength = lines.stream().mapToInt(String::length).sum() + Math.max(0, lines.size() - 1);
        return RECENT_SYNOPSIS_HEADER.length() + 1 + linesLength;
    }

    private static String clipSynopsis(String raw) {
        String text = raw.strip();
        if (text.length() <= DIRECT_RECENT_SYNOPSIS_ITEM_CHARS) {
            return text;
        }
        // 多数摘要按事件顺序写，末尾优先保留交割、尚未处理的事与离场状态。
        String opening = clipAtBoundary(text, DIRECT_RECENT_SYNOPSIS_ITEM_CHARS / 3);
        int tailBudget = DIRECT_RECENT_SYNOPSIS_ITEM_CHARS - opening.length() - 3;
        String tail = text.substring(text.length() - tailBudget);
        for (int i = 0; i < tail.length() / 2; i++) {
            if ("。！？；\n".indexOf(tail.charAt(i)) >= 0) {
                tail = tail.substring(i + 1).stripLeading();
                break;
            }
        }
        return opening + " … " + tail;
    }

    /** 首章给开篇核心设定；第2章起保留精简锚点与时序基准。 */
    public static String initialFacts(StoryContextEntity story, List<ChapterSummaryEntity> summaries) {
        return initialFacts(story, summaries, null);
    }

    public static String initialFacts(StoryContextEntity story, List<ChapterSummaryEntity> summaries,
                                      StoryVO.StoryFeatures features) {
        if (story == null) {
            return "";
        }
        boolean continuation = summaries != null && !summaries.isEmpty();
        StringBuilder text = new StringBuilder(continuation
                ? "【世界与时间基准】不可违背，严禁正文复读。\n"
                : "【世界与时间基准】仅使用与本章场景有关的部分，不在开头集中科普。\n");
        appendClipped(text, continuation ? "世界规则" : "世界与处境", story.getWorldSetting(),
                continuation ? 150 : INITIAL_SETTING_CLIP_CHARS);
        appendClipped(text, "主人公", story.getProtagonist(), continuation ? 140 : INITIAL_SETTING_CLIP_CHARS);
        appendClipped(text, "主要人物", story.getCharacterProfiles(), continuation ? 130 : 150);
        String timeAnchor = continuation ? ConsistencyIndexService.renderWriterTimeAnchor(summaries)
                : ConsistencyIndexService.renderWriterSettingsAgeAnchor(story.getWorldSetting(), story.getProtagonist(),
                        story.getOutline());
        if (StringUtils.isNotBlank(timeAnchor)) {
            text.append(timeAnchor.strip()).append('\n');
        }
        boolean hasCheat = features != null && Boolean.TRUE.equals(features.getHasCheatMechanism());
        if (hasCheat || StringUtils.isNotBlank(timeAnchor)) {
            text.append("年龄与身份边界：年龄约束外在生理、体能和公开身份，同样约束对外说出口的词汇、句式条理、表达方式与社交话语权；伪装只限制对外显露。")
                    .append("内在记忆与认知只按作者设定的明确授权使用，不因年龄或伪装削弱已授权认知，")
                    .append("也不得借内在优势在公开言行中突破外在限制；旁人面对超出该角色当前年龄/身份壳子的言行须给出合乎人设与已知信息的真实反应（疑惑、追问或当胡闹打断等），严禁无波澜配合；未授权不推断。\n");
        }
        if (hasCheat) {
            String name = StringUtils.defaultIfBlank(StoryCommandAssembler.mechanismIdentifier(features.getCheatMechanismName()),
                    "已声明的核心机制（未命名）");
            int interval = StoryCommandAssembler.effectiveCheatUsageInterval(features.getCheatUsageInterval());
            text.append("主角核心优势：").append(clipAtBoundary(name, 40)).append("（间隔≤").append(interval)
                    .append("章有一次有意义的体现）；通过内心判断、认知或信息差与合乎当前外在边界的行动自然改变局面，")
                    .append("不得为展示优势而让角色说出越界超格的台词，仅提及名称、口头宣读或无效复述原理不算。\n");
        }
        return text.length() > (continuation ? 26 : 30) ? text.toString().trim() : "";
    }

    public static String memories(List<StoryMemoryService.RecallHit> hits) {
        return memories(hits, null);
    }

    /** 旧事只注入跨章叙事。当前账本状态通过正式账本和场景引用提供。 */
    public static String memories(List<StoryMemoryService.RecallHit> hits, Integer currentChapterNo) {
        if (hits == null || hits.isEmpty()) {
            return "";
        }
        StringBuilder text = new StringBuilder("【相关旧事·只用于回顾，以当前章末状态为准】\n");
        int chars = 0;
        for (var hit : hits) {
            if (hit == null || StringUtils.isBlank(hit.text())) continue;
            if (StoryMemoryService.KIND_VOLUME.equals(hit.kind())
                    || StoryMemoryService.KIND_BIBLE.equals(hit.kind())
                    || StoryMemoryService.KIND_LEDGER.equals(hit.kind())) {
                continue;
            }
            if (currentChapterNo != null && hit.chapterNo() != null
                    && hit.chapterNo() >= currentChapterNo - 1) {
                continue;
            }
            String line = "- " + hit.text().strip().replace('\n', '；') + "\n";
            if (chars + line.length() > DIRECT_MEMORY_RECALL_CHARS) continue;
            text.append(line);
            chars += line.length();
        }
        return chars == 0 ? "" : text.toString();
    }

    /** 近章摘要已显示的章节无需再注入一份向量摘要。 */
    public static String memoriesOutsideSynopsis(List<StoryMemoryService.RecallHit> hits,
                                                 List<ChapterSummaryEntity> summaries, int currentChapterNo) {
        if (hits == null || hits.isEmpty()) return "";
        String synopsis = recentSynopsis(summaries, currentChapterNo);
        return memories(hits.stream().filter(Objects::nonNull)
                .filter(hit -> hit.chapterNo() == null || !synopsis.contains("\n- 第" + hit.chapterNo() + "章："))
                .toList(), currentChapterNo);
    }

    private static void appendClipped(StringBuilder text, String label, String value) {
        appendClipped(text, label, value, INITIAL_SETTING_CLIP_CHARS);
    }

    private static void appendClipped(StringBuilder text, String label, String value, int maxChars) {
        if (StringUtils.isNotBlank(value)) {
            text.append(label).append("：").append(clipAtBoundary(value, maxChars)).append('\n');
        }
    }

    static String clipAtBoundary(String raw, int maxChars) {
        String text = raw.strip();
        if (text.length() <= maxChars) {
            return text;
        }
        String head = text.substring(0, maxChars);
        int cut = -1;
        for (char delim : new char[]{'\n', '。', '；', '！', '？'}) {
            int idx = head.lastIndexOf(delim);
            if (idx > cut) {
                cut = idx;
            }
        }
        if (cut >= maxChars / 2) {
            boolean newline = head.charAt(cut) == '\n';
            return text.substring(0, newline ? cut : cut + 1).strip();
        }
        return text.substring(0, Math.max(1, maxChars - 1)).strip() + "…";
    }

    private static String planText(ChapterPlanItemEntity item) {
        if (item == null) return "";
        StringBuilder text = new StringBuilder(StringUtils.defaultString(item.getGoal()))
                .append('\n').append(StringUtils.defaultString(item.getEndingHook()));
        if (item.getKeyEvents() != null) text.append('\n').append(String.join("\n", item.getKeyEvents()));
        if (item.getScenes() != null) {
            item.getScenes().stream().filter(java.util.Objects::nonNull).forEach(scene -> text.append('\n')
                    .append(StringUtils.defaultString(scene.intention())).append('\n')
                    .append(StringUtils.defaultString(scene.resistance())).append('\n')
                    .append(StringUtils.defaultString(scene.outcome())).append('\n')
                    .append(StringUtils.defaultString(scene.location())));
        }
        return text.toString();
    }

    private static final Set<String> FOUR_GRAM_STOPWORDS = Set.of(
            "的是", "一个", "什么", "没有", "已经", "之后", "之前", "可以", "因为", "所以",
            "于是", "然后", "不过", "只是", "然而", "如果", "虽然", "但是", "自己", "他们",
            "她们", "这些", "那些", "这样", "那样", "这里", "那里", "时候", "东西", "地方"
    );

    private static boolean exactMatch(String plan, String normalizedPlan, String pending) {
        if (StringUtils.isBlank(pending)) {
            return false;
        }
        String normalized = MATCH_DELIMITERS.matcher(pending).replaceAll("");
        if (normalized.length() >= 4 && normalizedPlan.contains(normalized)) return true;
        for (String token : MATCH_DELIMITERS.split(pending)) {
            if (token.length() >= 4 && plan.contains(token)) return true;
        }
        return false;
    }

    /** 计划会把旧线索缩写成核心名词，完整匹配不足时用四字片段补充。 */
    private static boolean partialMatch(String normalizedPlan, String pending) {
        if (StringUtils.isBlank(pending)) {
            return false;
        }
        for (String segment : WORD_BOUNDARY.split(pending)) {
            for (int i = 0; i <= segment.length() - 4; i++) {
                String gram = segment.substring(i, i + 4);
                if (normalizedPlan.contains(gram) && FOUR_GRAM_STOPWORDS.stream().noneMatch(gram::contains)) {
                    return true;
                }
            }
        }
        return false;
    }

}
