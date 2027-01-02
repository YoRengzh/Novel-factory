package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.service.armory.memory.OutlineSegmentParser;
import cn.novel.yonren.domain.novel.service.armory.memory.OutlineSegmentParser.RawSegmentSpan;

import java.util.List;
import java.util.regex.Pattern;

/** 只供排戏参考。原章带决定篇幅分配，实际进度仍由已写正文决定。 */
record MiniArcFinalePlan(String guidance, String source) {
    private static final MiniArcFinalePlan NONE = new MiniArcFinalePlan("", "");
    private static final Pattern END = Pattern.compile(
            "[章（(【：:年｜|\\s，。；→]全书(?:收尾|收官|完结|结局|终章|尾声)(?=[）)】：:，。！\\s]|$)"
            + "|[（(【](?:大结局|终章)[）)】]|[\\s，。；：→](?:全书完结?|全书终|全文完|大结局|全书落幕)[。！）】\\s]*$");
    // 标题后的占位说明只约束该标记，不能因其他人物的去向待定就否掉全书结局。
    private static final Pattern UNDECIDED = Pattern.compile(
            "[\\s）)】：:，,（(【、—]*(?:暂时?|尚)?(?:待[定补写续]|未(?:定|决|写|完|确定|决定|规划|安排|明确|给出|提供)|不确定|空缺)");

    static MiniArcFinalePlan forPlanning(String goal, Integer cap, int start,
                                        StageProgressTracker.StageSnapshot stage, String visible) {
        var spans = OutlineSegmentParser.parseRawSpans(goal).segments();
        if (spans.isEmpty()) return NONE;
        int last = spans.size() - 1;
        var ending = spans.get(last);
        String tail = goal.substring(ending.startPos(), ending.endPos()).strip();
        var marker = END.matcher(tail);
        do {
            if (!marker.find()) return NONE;
        } while (UNDECIDED.matcher(tail).region(marker.end(), tail.length()).lookingAt());

        int total = ending.endChapter();
        int target = cap == null || cap <= 0 ? total : Math.min(cap, total);
        int written = start - 1;
        if (!continuous(spans, target, total)) {
            // 旧纲可能把“已完成第1-50章”也解析为一段。此时不按错误权重分配篇幅。
            if (start < ending.startChapter() && target - written > MiniArcPlannerService.MAX_CHAPTERS_PER_ARC) return NONE;
            return new MiniArcFinalePlan("章段无法连续对齐，仅参考作者收尾原文。", missing(tail, visible));
        }

        String space = "";
        if (stage != null && stage.activeSegment() != null) {
            int boundary = scaled(stage.activeSegment().endChapter(), target, total);
            int left = boundary - written;
            space = (left >= 0 ? "当前对照段参考余量 " + left + " 章" : "当前对照段已超出参考篇幅 " + -left + " 章")
                    + "，后续各段原分配 " + (target - boundary) + " 章。";
        }
        // 最后两段可能同时包含冲突与归宿，不预设尾段只是尾声。前一段只核对必要前因。
        int resolve = Math.max(0, last - 1);
        int until = target - written;
        // 短纲不从开篇便要求收束。单段没有可外推的提前窗口。
        int window = last == 0 ? target : scaled(spans.get(Math.max(1, last - 2)).startChapter() - 1, target, total);
        if (written < window && until > MiniArcPlannerService.MAX_CHAPTERS_PER_ARC) {
            return new MiniArcFinalePlan(space, "");
        }
        int finalStart = scaled(ending.startChapter() - 1, target, total) + 1;
        int resolveStart = scaled(spans.get(resolve).startChapter() - 1, target, total) + 1;
        String advice;
        if (start >= finalStart || until <= MiniArcPlannerService.MAX_CHAPTERS_PER_ARC) {
            advice = "优先写清尚未解决的关键选择、后果与人物归宿，已写成的无需重演。";
        } else if (start >= resolveStart && resolve > 0) {
            advice = "让本幕直接影响核心冲突或补足必要前因，给最后一段留出约 " + (target - finalStart + 1) + " 章。";
        } else {
            advice = "对照结局检查还缺哪些前因，少开无关长线，避免提前揭底。";
        }
        String previous = resolve == last ? "" : goal.substring(spans.get(resolve).startPos(), spans.get(resolve).endPos()).strip();
        String source = String.join("\n", missing(previous, visible), missing(tail, visible)).strip();
        String horizon = until <= 0 ? "已到大纲参考终点，无需为凑章数扩线。"
                : cap != null && cap == target ? "" : "按大纲收束还可安排约 " + until + " 章。";
        return new MiniArcFinalePlan(space + horizon + advice + "远段只作方向，人物和时间以实写及生效修订为准。", source);
    }

    private static String missing(String text, String visible) {
        return visible.contains(text) ? "" : text;
    }

    private static boolean continuous(List<RawSegmentSpan> spans, int target, int total) {
        int end = 0, previous = 0;
        for (var span : spans) {
            if (span.startChapter() != end + 1) return false;
            end = span.endChapter();
            int boundary = scaled(end, target, total);
            if (boundary <= previous) return false;
            previous = boundary;
        }
        return true;
    }

    private static int scaled(int end, int target, int total) {
        return (int) Math.round((double) end * target / total);
    }
}
