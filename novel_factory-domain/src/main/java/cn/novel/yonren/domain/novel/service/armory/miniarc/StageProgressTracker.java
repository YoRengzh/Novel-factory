package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.BibleFact;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.StageGoalUpdate;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.service.armory.memory.OutlineSegmentParser;
import cn.novel.yonren.domain.novel.service.armory.plan.StoryPacing;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** 只依据已提交的显式进度判定完成。旧稿没有可核实记录时保持待核。 */
public final class StageProgressTracker {

    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_IN_PROGRESS = "IN_PROGRESS";
    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_SKIPPED = "SKIPPED";

    private static final Pattern STAGE_STYLE_CLAUSE = Pattern.compile(
            "^(?:节奏|风格|基调|氛围|笔触|整体|主打|保持|注重).{0,16}$");

    public record IndexedGoal(String id, String stageKey, String goal) {
    }

    public record GoalState(String id, String stageKey, String goal, String status,
                            Integer chapterNo, String evidence, boolean explicit) {
        public boolean isClosed() {
            return STATUS_COMPLETED.equalsIgnoreCase(status);
        }
    }

    public record StageSnapshot(OutlineSegmentParser.OutlineSegment activeSegment,
                                String stageKey,
                                List<GoalState> goals,
                                boolean behind,
                                int overdueChapters,
                                boolean nearEnd,
                                boolean stallRisk,
                                String gapBasis,
                                OutlineSegmentParser.OutlineSegment nextSegment,
                                boolean outlineReferenceOnly) {
        public StageSnapshot(OutlineSegmentParser.OutlineSegment activeSegment,
                             String stageKey,
                             List<GoalState> goals,
                             boolean behind,
                             int overdueChapters,
                             boolean nearEnd,
                             boolean stallRisk,
                             String gapBasis,
                             OutlineSegmentParser.OutlineSegment nextSegment) {
            this(activeSegment, stageKey, goals, behind, overdueChapters, nearEnd, stallRisk, gapBasis, nextSegment, false);
        }
    }

    /** 从现有对齐结果区分是否有年份、学籍、落后等明确依据；仅按章号选段不算明确依据。 */
    public static boolean hasExplicitAlignmentBasis(StoryPacing.OutlineAlignment alignment) {
        if (alignment == null || alignment.activeSegment() == null
                || alignment.status() == StoryPacing.AlignmentStatus.UNAVAILABLE) {
            return false;
        }
        // 超前但没有命中后续段时，对齐器会退回章号段。快照只作展示，不证明所属阶段。
        if (alignment.status() == StoryPacing.AlignmentStatus.AHEAD
                && alignment.activeSegment().equals(alignment.chapterSegment())) return false;
        return StringUtils.isNotBlank(alignment.basis());
    }

    private StageProgressTracker() {
    }

    public static String stageKeyOf(OutlineSegmentParser.OutlineSegment seg) {
        return seg == null ? "" : seg.startChapter() + "-" + seg.endChapter();
    }

    /** 提取当前大纲段的编号目标列表（G1, G2, ...）。 */
    public static List<IndexedGoal> extractGoals(OutlineSegmentParser.OutlineSegment seg) {
        if (seg == null || StringUtils.isBlank(seg.milestone())) {
            return List.of();
        }
        String stageKey = stageKeyOf(seg);
        List<IndexedGoal> out = new ArrayList<>();
        int idx = 1;
        for (String sentence : seg.milestone().split("[；;。\\n]+")) {
            // 顿号常用于并列人名或学科，保留在同一个目标内；逗号仍按原有粒度拆分。
            for (String sub : sentence.split("[，,]+")) {
                String clean = sub.strip();
                if (clean.length() < 4 || STAGE_STYLE_CLAUSE.matcher(clean).matches()) continue;
                out.add(new IndexedGoal("G" + (idx++), stageKey, clean));
            }
        }
        return List.copyOf(out);
    }

    /** 汇总当前大纲段的实写阶段状态（显式进展与阶段差距）。 */
    public static StageSnapshot evaluate(OutlineSegmentParser.Outline outline,
                                         StoryPacing.OutlineAlignment alignment,
                                         List<ChapterSummaryEntity> history,
                                         int startChapter) {
        if (outline == null || outline.isEmpty() || history == null || history.isEmpty() || startChapter <= 1) {
            return null;
        }
        OutlineSegmentParser.OutlineSegment activeSeg = alignment != null && alignment.activeSegment() != null
                ? alignment.activeSegment() : outline.segmentFor(startChapter);
        if (activeSeg == null) {
            return null;
        }
        String stageKey = stageKeyOf(activeSeg);
        List<IndexedGoal> indexed = extractGoals(activeSeg);
        boolean behind = alignment != null && alignment.isBehind();
        int overdue = alignment != null ? Math.max(0, alignment.overdueChapters()) : 0;
        int segSpan = Math.max(1, activeSeg.endChapter() - activeSeg.startChapter() + 1);
        int progressed = startChapter - activeSeg.startChapter();
        boolean nearEnd = segSpan >= 6 && progressed >= Math.round(segSpan * 0.75f);

        // 1. 重放历史上已提交的显式阶段目标增量
        Map<String, StageGoalUpdate> explicitByGoal = new LinkedHashMap<>();
        for (ChapterSummaryEntity s : history) {
            if (s == null || s.getChapterNo() == null || s.getChapterNo() >= startChapter) continue;
            if (s.getArcReview() == null) continue;
            for (StageGoalUpdate u : s.getArcReview().stageGoalUpdatesOrEmpty()) {
                if (u == null || StringUtils.isBlank(u.getGoal()) || StringUtils.isBlank(u.getStatus())) continue;
                String recordedStageKey = StringUtils.trimToNull(u.getStageKey());
                if (recordedStageKey != null) {
                    if (!stageKey.equals(recordedStageKey)) continue;
                } else {
                    // 旧档缺少阶段键时，仅当记录章号落在当前段内才视为同阶段，避免同名目标跨阶段误关。
                    int recordedChapter = u.getChapterNo() != null ? u.getChapterNo() : s.getChapterNo();
                    if (recordedChapter < activeSeg.startChapter() || recordedChapter > activeSeg.endChapter()) continue;
                }
                String normGoal = normalizeGoalKey(u.getGoal());
                String newStatus = normalizeStatus(u.getStatus());
                if (newStatus == null || StringUtils.isBlank(u.getEvidence())) continue;
                StageGoalUpdate prev = explicitByGoal.get(normGoal);
                // 已完成或已跳过的目标不再被后续 IN_PROGRESS 倒退
                if (prev != null && STATUS_COMPLETED.equals(prev.getStatus())) {
                    continue;
                }
                explicitByGoal.put(normGoal, StageGoalUpdate.builder()
                        .stageKey(stageKey)
                        .goal(u.getGoal().strip())
                        .status(newStatus)
                        .chapterNo(u.getChapterNo() != null ? u.getChapterNo() : s.getChapterNo())
                        .evidence(u.getEvidence())
                        .build());
            }
        }

        List<GoalState> states = new ArrayList<>(indexed.size());
        int closedCount = 0;
        for (IndexedGoal g : indexed) {
            StageGoalUpdate exp = explicitByGoal.get(normalizeGoalKey(g.goal()));
            if (exp != null) {
                GoalState st = new GoalState(g.id(), stageKey, g.goal(), exp.getStatus(),
                        exp.getChapterNo(), exp.getEvidence(), true);
                states.add(st);
                if (st.isClosed()) closedCount++;
                continue;
            }
            states.add(new GoalState(g.id(), stageKey, g.goal(), STATUS_PENDING, null, null, false));
        }
        int pendingCount = states.size() - closedCount;
        boolean mostDone = !states.isEmpty() && (double) closedCount / states.size() >= 0.60;
        boolean stallRisk = (behind && overdue >= 2)
                || (segSpan >= 6 && progressed >= Math.round(segSpan * 0.85f) && mostDone && pendingCount > 0);

        OutlineSegmentParser.OutlineSegment nextSeg = alignment != null ? alignment.nextSegment() : nextSegmentOf(outline, activeSeg);
        String gapBasis = alignment != null ? alignment.basis() : null;
        return new StageSnapshot(activeSeg, stageKey, List.copyOf(states), behind, overdue, nearEnd,
                stallRisk, gapBasis, nextSeg, !hasExplicitAlignmentBasis(alignment));
    }

    /** 获取当前阶段尚未完成的编号目标列表（供幕末整理模型复用当前调用做增量标注，零额外模型请求）。 */
    public static List<IndexedGoal> pendingGoalsForSummary(StoryContextEntity story,
                                                           List<ChapterSummaryEntity> history,
                                                           int startChapter,
                                                           List<BibleFact> activeFacts,
                                                           String protagonistName) {
        var parsed = OutlineSegmentParser.parse(story == null ? null : story.getChapterGoal());
        var align = MiniArcPlannerService.alignment(parsed, startChapter, history, activeFacts, protagonistName);
        return pendingGoals(parsed, align, evaluate(parsed, align, history, startChapter), startChapter);
    }

    static List<IndexedGoal> pendingGoals(OutlineSegmentParser.Outline outline,
                                          StoryPacing.OutlineAlignment alignment,
                                          StageSnapshot snap, int startChapter) {
        if (snap == null) {
            return extractGoals(alignment != null && alignment.activeSegment() != null
                    ? alignment.activeSegment() : outline.segmentFor(startChapter));
        }
        List<IndexedGoal> pending = new ArrayList<>();
        for (GoalState gs : snap.goals()) {
            if (!gs.isClosed()) {
                pending.add(new IndexedGoal(gs.id(), gs.stageKey(), gs.goal()));
            }
        }
        return List.copyOf(pending);
    }

    /** 渲染给幕末整理模型的极简待核阶段目标清单。 */
    public static String renderForSummaryPrompt(List<IndexedGoal> pendingGoals) {
        return renderForSummaryPrompt(pendingGoals, false);
    }

    /** 渲染待核目标清单；仅按章号选段时明确标为作者大纲参考段。 */
    public static String renderForSummaryPrompt(List<IndexedGoal> pendingGoals, boolean outlineReferenceOnly) {
        if (pendingGoals == null || pendingGoals.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(outlineReferenceOnly
                ? "【作者大纲参考段待核目标（仅当本幕正文实际完成、推进或明确绕过时在 stageGoals 标注）】\n"
                : "【当前阶段待核目标（仅当本幕正文实际完成、推进或明确绕过时在 stageGoals 标注）】\n");
        for (IndexedGoal g : pendingGoals) {
            sb.append('[').append(g.id()).append("] ").append(g.goal()).append('\n');
        }
        return sb.toString().strip();
    }

    /** 渲染给排戏模型的当前阶段实际进度核对块；仅按章号选段时改称作者大纲参考段并取消强制推进断言。 */
    public static String renderForPlanPrompt(StageSnapshot snap, int startChapter) {
        return renderForPlanPrompt(snap, startChapter, "");
    }

    static String renderForPlanPrompt(StageSnapshot snap, int startChapter, String segmentText) {
        if (snap == null || (snap.goals().size() < 2 && !snap.behind())) {
            return "";
        }
        boolean referenceOnly = snap.outlineReferenceOnly();
        List<String> done = new ArrayList<>();
        List<String> inProgress = new ArrayList<>();
        List<String> pending = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (GoalState g : snap.goals()) {
            String label = g.goal();
            if (g.explicit() && g.chapterNo() != null && g.chapterNo() > 0) {
                label += "（第" + g.chapterNo() + "章）";
            }
            if (STATUS_COMPLETED.equalsIgnoreCase(g.status())) {
                done.add(label);
            } else if (STATUS_IN_PROGRESS.equalsIgnoreCase(g.status())) {
                inProgress.add(label);
            } else if (STATUS_SKIPPED.equalsIgnoreCase(g.status())) {
                skipped.add(label);
            } else {
                pending.add(label);
            }
        }

        StringBuilder sb = new StringBuilder(referenceOnly
                ? "【作者大纲参考段】\n"
                : "【当前阶段实际进度核对】\n");
        sb.append(referenceOnly ? "- 作者大纲参考段：第" : "- 当前所处阶段：第")
                .append(snap.activeSegment().startChapter()).append("-")
                .append(snap.activeSegment().endChapter()).append("章");
        if (StringUtils.isNotBlank(snap.activeSegment().stageTag())) {
            sb.append("（").append(snap.activeSegment().stageTag()).append("）");
        }
        if (referenceOnly) {
            sb.append("（仅按章号定位，不代表实写已到该阶段）");
        }
        sb.append("\n");
        if (!done.isEmpty()) {
            sb.append("- 已完成关键事件：").append(String.join("；", done)).append("\n");
        }
        if (!inProgress.isEmpty()) {
            sb.append("- 曾标为进行中（未确认完成）：").append(String.join("；", inProgress)).append("\n");
        }
        // 原文已随必带大纲段提供。原段缺失或目标未被完整覆盖时，保留待核行。
        if (!pending.isEmpty() && (StringUtils.isBlank(segmentText) || !pending.stream().allMatch(segmentText::contains))) {
            sb.append("- 尚未核实目标（对照已写经历，避免重演）：").append(String.join("；", pending)).append("\n");
        }
        if (!skipped.isEmpty()) {
            sb.append("- 已跳过，未确认完成：").append(String.join("；", skipped)).append("\n");
        }
        if (snap.behind()) {
            sb.append("- 阶段差距与过渡：").append(StringUtils.defaultString(snap.gapBasis()))
                    .append("（已超出本段参考章号 ").append(snap.overdueChapters()).append(" 章）。");
            if (snap.nextSegment() != null && StringUtils.isNotBlank(snap.nextSegment().stageTag())) {
                sb.append("距下一阶段「").append(snap.nextSegment().stageTag()).append("」仍有时间与成长跨度；");
            }
            sb.append("请优先收束核心未完成事项并安排合理的季节/升学成长过渡，避免直接套用下一阶段年份剧情；");
            sb.append("对于已偏离主线的次要过程允许自然跳过，不要为补齐单个旧条目而无限滞留当前阶段。");
        } else if (snap.stallRisk()) {
            sb.append("- 防滞留提示");
            if (referenceOnly) {
                sb.append("（仅按章号）：已行至作者大纲参考段后段（第").append(startChapter).append("/")
                        .append(snap.activeSegment().endChapter()).append("章），参考段核心事件已大部核实。")
                        .append("该段事件仅作参考，不要求按章号把时间与成长直接推进到下一阶段起点；非关键过程可直接略过或简写过渡。");
            } else {
                sb.append("：当前已临近本阶段末（第").append(startChapter).append("/")
                        .append(snap.activeSegment().endChapter()).append("章），核心目标已大部完成。非关键过程可直接略过或简写过渡，主动把时间与成长推进至下一阶段起点。");
            }
        } else if (snap.nearEnd() && (!pending.isEmpty() || !inProgress.isEmpty())) {
            sb.append("- 节奏提醒：").append(referenceOnly ? "按章号已行至作者大纲参考段后段" : "当前已行至本阶段后段")
                    .append("（第").append(startChapter).append("/").append(snap.activeSegment().endChapter()).append("章），")
                    .append(referenceOnly
                            ? "请对照已写经历处理尚未核实的参考段事件，非关键日常过程可略过；是否拉动时间跨度以正文实际为准，勿仅按章号硬套下一阶段。"
                            : "请主动推进尚未完成的阶段目标并自然拉动时间跨度，非关键日常过程可直接跳过。");
        }
        return sb.toString().strip();
    }

    public static String normalizeStatus(String raw) {
        if (StringUtils.isBlank(raw)) return null;
        String up = raw.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case STATUS_COMPLETED, "DONE", "已完成" -> STATUS_COMPLETED;
            case STATUS_IN_PROGRESS, "PROGRESS", "进行中" -> STATUS_IN_PROGRESS;
            case STATUS_SKIPPED, "BYPASSED", "已跳过" -> STATUS_SKIPPED;
            case STATUS_PENDING, "未完成" -> STATUS_PENDING;
            default -> null;
        };
    }

    private static String normalizeGoalKey(String goal) {
        return StringUtils.defaultString(goal).replaceAll("[\\s，,。；;：:（）()\\[\\]]", "");
    }

    private static OutlineSegmentParser.OutlineSegment nextSegmentOf(OutlineSegmentParser.Outline outline,
                                                                     OutlineSegmentParser.OutlineSegment active) {
        var segs = outline.segments();
        for (int i = 0; i < segs.size() - 1; i++) {
            if (segs.get(i).startChapter() == active.startChapter()
                    && segs.get(i).endChapter() == active.endChapter()) {
                return segs.get(i + 1);
            }
        }
        return null;
    }
}
