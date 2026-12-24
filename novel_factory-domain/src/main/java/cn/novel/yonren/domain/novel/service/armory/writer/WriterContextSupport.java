package cn.novel.yonren.domain.novel.service.armory.writer;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.LedgerEntry;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.plan.FactReference;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.StoryCommandAssembler;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ConsistencyIndexService;
import cn.novel.yonren.domain.novel.service.armory.quality.EvidenceMatch;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import org.apache.commons.lang3.StringUtils;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import java.util.regex.Pattern;

/** DIRECT 路径的按需装配：不建立全量规划前缀，只准备正文会实际消费的语义材料。 */
public final class WriterContextSupport {

    private static final int INITIAL_SETTING_CLIP_CHARS = 700;
    public static final int DIRECT_MEMORY_RECALL_CHARS = 500;
    private static final int DIRECT_RECENT_SYNOPSIS_CHARS = 1000;
    private static final int DIRECT_RECENT_SYNOPSIS_ITEM_CHARS = 320;
    private static final int DIRECT_COMPACT_LAST_CHAPTER_CHARS = 320;
    private static final int DIRECT_COMPACT_EARLIER_CHARS = 280;
    private static final int DIRECT_COMPACT_TOTAL_CHARS = 950;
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

    /** 伏笔只保留与本章计划有文本关联、且未被当前状态快照已覆盖的条目；无关联时不用全量账本占据正文注意力。 */
    public static String relevantContinuity(ChapterMemoryService memory,
                                            List<ChapterSummaryEntity> summaries,
                                            ChapterPlanItemEntity item) {
        return relevantContinuity(memory, summaries, item, null);
    }

    /** 自动伏笔开关关闭时直接返回空串，避免借人名或四字短串从旧自动伏笔账误召回旧线索。 */
    public static String relevantContinuity(ChapterMemoryService memory,
                                            List<ChapterSummaryEntity> summaries,
                                            ChapterPlanItemEntity item,
                                            String existingSnapshot,
                                            boolean autoExtractForeshadow) {
        if (!autoExtractForeshadow) {
            return "";
        }
        return relevantContinuity(memory, summaries, item, existingSnapshot);
    }

    public static String relevantContinuity(ChapterMemoryService memory,
                                            List<ChapterSummaryEntity> summaries,
                                            ChapterPlanItemEntity item,
                                            String existingSnapshot) {
        String plan = planText(item);
        String normalizedPlan = MATCH_DELIMITERS.matcher(plan).replaceAll("");
        if (normalizedPlan.length() < 4) {
            return "";
        }
        String normalizedSnapshot = StringUtils.isBlank(existingSnapshot)
                ? "" : MATCH_DELIMITERS.matcher(existingSnapshot).replaceAll("");
        boolean compactNoQuote = StringUtils.isNotBlank(existingSnapshot)
                || (item != null && item.getScenes() != null && !item.getScenes().isEmpty());
        List<ChapterMemoryService.PendingForeshadow> exact = new ArrayList<>();
        List<ChapterMemoryService.PendingForeshadow> partial = new ArrayList<>();
        for (var pending : memory.buildPendingForeshadowDetailed(summaries)) {
            if (!normalizedSnapshot.isEmpty() && alreadyCoveredBySnapshot(normalizedSnapshot, pending.content())) {
                continue;
            }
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
                .limit(CONTINUITY_LIMIT)
                .map(p -> compactNoQuote ? "- " + p.content().strip() : renderContinuityItem(p))
                .toList();
        if (related.isEmpty()) {
            return "";
        }
        return "【与本章有关的未收线索】只在场景实际触及时处理，不为回收而增加事件；本章未兑现的线索仍保持未决。\n"
                + String.join("\n", related);
    }

    private static boolean alreadyCoveredBySnapshot(String normalizedSnapshot, String content) {
        if (StringUtils.isBlank(content)) return false;
        String norm = MATCH_DELIMITERS.matcher(content).replaceAll("");
        return norm.length() >= 6 && normalizedSnapshot.contains(norm);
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
        int start = Math.max(0, recent.size() - ChapterMemoryService.WRITER_RECENT_SUMMARY_COUNT);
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
        int start = Math.max(0, recent.size() - ChapterMemoryService.WRITER_RECENT_SUMMARY_COUNT);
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
        String[] splitCast = StoryCommandAssembler.splitProtagonistAndCharacters(
                story.getProtagonist(), story.getCharacterProfiles());
        appendClipped(text, continuation ? "世界规则" : "世界与处境", story.getWorldSetting(),
                continuation ? 650 : INITIAL_SETTING_CLIP_CHARS);
        appendClipped(text, "主人公", splitCast[0], continuation ? 500 : INITIAL_SETTING_CLIP_CHARS);
        appendClipped(text, "主要人物", splitCast[1], continuation ? 800 : 800);
        String timeAnchor = continuation ? ConsistencyIndexService.renderWriterTimeAnchor(summaries)
                : ConsistencyIndexService.renderWriterSettingsAgeAnchor(story.getWorldSetting(), story.getProtagonist(),
                        story.getOutline());
        if (StringUtils.isNotBlank(timeAnchor)) {
            text.append(timeAnchor.strip()).append('\n');
        }
        boolean hasCheat = features != null && Boolean.TRUE.equals(features.getHasCheatMechanism());
        if (hasCheat || StringUtils.isNotBlank(timeAnchor)) {
            text.append("年龄与身份边界：人物对外言行、体能与话语权贴合当前年龄和公开身份，")
                    .append("旁人面对超龄或越界言行应有合乎常理的真实反应；内在认知按设定正常发挥。\n");
        }
        if (hasCheat) {
            String name = StringUtils.defaultIfBlank(StoryCommandAssembler.mechanismIdentifier(features.getCheatMechanismName()),
                    "已声明的核心机制（未命名）");
            Integer explicitInterval = StoryCommandAssembler.explicitCheatUsageInterval(features.getCheatUsageInterval());
            text.append("主角核心优势：").append(clipAtBoundary(name, 40));
            if (explicitInterval != null) {
                text.append("（间隔≤").append(explicitInterval).append("章有一次有意义的体现）");
            }
            text.append("；通过内心判断、认知或信息差与合乎当前外在边界的行动自然改变局面，")
                    .append("不得为展示优势而让角色说出越界超格的台词，仅提及名称、口头宣读或无效复述原理不算。\n");
        }
        return text.length() > (continuation ? 26 : 30) ? text.toString().trim() : "";
    }

    public static String memories(List<StoryMemoryService.RecallHit> hits) {
        return memories(hits, null);
    }

    /** 旧事只注入跨章叙事与已核对正文原文。标题、标签与换行一并计入 500 字符上限。 */
    public static String memories(List<StoryMemoryService.RecallHit> hits, Integer currentChapterNo) {
        if (hits == null || hits.isEmpty()) {
            return "";
        }
        String header = "【相关旧事·只用于回顾，以当前章末状态为准】\n";
        StringBuilder text = new StringBuilder(header);
        int totalChars = header.length();
        boolean added = false;
        for (var hit : hits) {
            if (hit == null || StringUtils.isBlank(hit.text())) continue;
            if (!isAdmissibleDirectRecallHit(hit, currentChapterNo)) {
                continue;
            }
            String line = "- " + hit.text().strip().replace('\n', '；') + "\n";
            if (totalChars + line.length() > DIRECT_MEMORY_RECALL_CHARS) continue;
            text.append(line);
            totalChars += line.length();
            added = true;
        }
        return added ? text.toString() : "";
    }

    private static boolean isAdmissibleDirectRecallHit(StoryMemoryService.RecallHit hit, Integer currentChapterNo) {
        if (hit == null || StringUtils.isBlank(hit.text())) {
            return false;
        }
        if (StoryMemoryService.KIND_VOLUME.equals(hit.kind())
                || StoryMemoryService.KIND_BIBLE.equals(hit.kind())) {
            return false;
        }
        if (StoryMemoryService.KIND_LEDGER.equals(hit.kind())
                && !hit.text().strip().contains("章正文：")) {
            return false;
        }
        return currentChapterNo == null || hit.chapterNo() == null || hit.chapterNo() < currentChapterNo - 1;
    }

    public static String sceneKey(ScenePlan scene, int index) {
        if (scene != null && StringUtils.isNotBlank(scene.id())) {
            return scene.id().trim();
        }
        return "scene-" + (index + 1);
    }

    /** 先保留场景明确引用且已核实的事实窗口，再使用规划选中的原文。 */
    public static Map<String, String> assembleSceneRecalls(
            ChapterPlanItemEntity item, List<ChapterSummaryEntity> history, int currentChapterNo,
            Map<FactReference, String> verifiedWindows, IStoryRepository repository, Path storyDir,
            String alreadyShown) {
        Map<String, String> result = new LinkedHashMap<>();
        Map<Integer, ChapterManuscript> cache = new HashMap<>();
        var scenes = item.getScenes();
        int remaining = DIRECT_MEMORY_RECALL_CHARS;
        String shown = EvidenceMatch.normalize(alreadyShown);
        for (int i = 0; i < scenes.size() && !verifiedWindows.isEmpty(); i++) {
            var scene = scenes.get(i);
            if (scene == null) continue;
            var refs = new ArrayList<>(scene.entryStates());
            if (scene.causality() != null && scene.causality().constraints() != null) {
                refs.addAll(scene.causality().constraints());
            }
            for (var ref : refs) {
                if (ref == null || ref.chapterNo() == null || ref.chapterNo() >= currentChapterNo) continue;
                String window = verifiedWindows.get(ref);
                if (StringUtils.isBlank(window) || shown.contains(EvidenceMatch.normalize(ref.evidence()))) continue;
                String passage = sourceLabel(ref.chapterNo()) + window.strip();
                if (passage.length() + 1 > remaining) continue;
                result.put(sceneKey(scene, i), passage);
                remaining -= passage.length() + 1;
                shown += EvidenceMatch.normalize(window);
                break;
            }
        }
        for (int i = 0; i < scenes.size() && remaining > 0; i++) {
            var scene = scenes.get(i);
            if (scene == null || scene.recall() == null) continue;
            var source = scene.recall();
            Integer no = source.chapterNo();
            if (no == null || no >= currentChapterNo || StringUtils.isBlank(source.evidence())) continue;
            var summary = findSummary(history, no);
            var manuscript = loadVerifiedManuscript(summary, cache, repository, storyDir);
            if (manuscript == null) continue;
            String label = sourceLabel(no);
            String excerpt = sourceExcerpt(manuscript.content(), source.evidence(), remaining - label.length() - 1, shown);
            if (excerpt == null) continue;
            result.merge(sceneKey(scene, i), label + excerpt, (a, b) -> a + "\n" + b);
            remaining -= label.length() + excerpt.length() + 1;
            shown += EvidenceMatch.normalize(excerpt);
        }
        return result;
    }

    private static String sourceLabel(int chapterNo) {
        return "[第" + chapterNo + "章原文]\n";
    }

    static String sourceExcerpt(String text, String evidence, int limit, String shown) {
        var span = EvidenceMatch.uniqueSpan(evidence, text);
        if (span == null) {
            int start = -1, end = 0;
            for (String part : evidence.split("…+|\\.{3,}")) {
                if (part.isBlank()) continue;
                var fragment = EvidenceMatch.uniqueSpan(part.strip(), text);
                if (fragment == null || fragment.start() < end) return null;
                if (start < 0) start = fragment.start();
                end = fragment.end();
            }
            if (start < 0) return null;
            span = new EvidenceMatch.Span(start, end);
        }
        if (shown.contains(EvidenceMatch.normalize(text.substring(span.start(), span.end())))) return null;
        int start = text.lastIndexOf('\n', span.start() - 1) + 1;
        int end = text.indexOf('\n', span.end());
        if (end < 0) end = text.length();
        if (end - start > limit) return null;

        // 只顺着相邻对话延伸，遇到叙述段即停。保留引文之间的原文，不拼接省略号两端。
        int left = start, right = end;
        boolean before = true, after = true;
        while (before || after) {
            if (before && (!after || start - left < right - end)) {
                int prev = left;
                while (prev > 0 && Character.isWhitespace(text.charAt(prev - 1))) prev--;
                int from = text.lastIndexOf('\n', prev - 1) + 1;
                before = right - from <= limit && endsInSpeech(text, prev);
                if (before) left = from;
            } else {
                int next = right;
                while (next < text.length() && Character.isWhitespace(text.charAt(next))) next++;
                int to = text.indexOf('\n', next);
                if (to < 0) to = text.length();
                // 一轮对话已经结束、下段又以叙述开头时，不带入下一件事。
                after = to - left <= limit && StringUtils.containsAny(text.substring(next, to), '“', '「', '『', '"')
                        && (!endsInSpeech(text, right) || "“「『\"".indexOf(text.charAt(next)) >= 0);
                if (after) right = to;
            }
        }
        return text.substring(left, right).strip();
    }

    private static boolean endsInSpeech(String text, int end) {
        return end > 0 && "”」』\"".indexOf(text.charAt(end - 1)) >= 0;
    }

    private static ChapterSummaryEntity findSummary(List<ChapterSummaryEntity> prior, int chapterNo) {
        for (ChapterSummaryEntity s : prior) {
            if (s != null && Integer.valueOf(chapterNo).equals(s.getChapterNo())) {
                return s;
            }
        }
        return null;
    }

    private static ChapterManuscript loadVerifiedManuscript(ChapterSummaryEntity summary,
                                                            Map<Integer, ChapterManuscript> cache,
                                                            IStoryRepository storyRepository,
                                                            Path storyDir) {
        if (summary == null || summary.getChapterNo() == null || storyRepository == null || storyDir == null) {
            return null;
        }
        int no = summary.getChapterNo();
        if (!cache.containsKey(no)) {
            ChapterManuscript loaded = null;
            try {
                ChapterContentEntity content = storyRepository.readChapter(storyDir, no);
                if (content != null && StringUtils.isNotBlank(content.getContent())) {
                    ChapterManuscript ms = ChapterManuscript.of(content);
                    if (StringUtils.isBlank(summary.getManuscriptHash())
                            || summary.getManuscriptHash().equals(ms.hash())) {
                        loaded = ms;
                    }
                }
            } catch (Exception ignored) {
                loaded = null;
            }
            cache.put(no, loaded);
        }
        return cache.get(no);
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
