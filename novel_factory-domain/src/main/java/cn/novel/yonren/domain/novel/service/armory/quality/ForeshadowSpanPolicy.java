package cn.novel.yonren.domain.novel.service.armory.quality;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;


public final class ForeshadowSpanPolicy {
    private static final Pattern NORMALIZE_DELIMITERS = Pattern.compile("[\\s\u3000“”\"「」『』]");


    public static final int SHORT_SPAN_CHAPTERS = 3;

    /** 触发反馈所需的最小样本量：回收条数太少时比例没有统计意义，不报 */
    public static final int MIN_SAMPLES_FOR_FEEDBACK = 5;

    /** 触发反馈的短命占比线：低于此值说明伏笔结构已经健康，不再唠叨 */
    public static final double SHORT_SPAN_RATE_LINE = 0.5;


    private ForeshadowSpanPolicy() {
    }

    public record Span(int plantChapterNo, int resolveChapterNo, String content) {
        public int chapters() {
            return resolveChapterNo - plantChapterNo;
        }

        public boolean shortLived() {
            return chapters() < SHORT_SPAN_CHAPTERS;
        }
    }

    public static List<Span> spans(List<ChapterSummaryEntity> summaries) {
        return spans(summaries, List.of());
    }

    public static List<Span> spans(List<ChapterSummaryEntity> summaries, Collection<String> voided) {
        return spans(ForeshadowReplay.replay(summaries).excludingLegacyVoids(voided), true);
    }

    public static List<Span> feedbackSpans(List<ChapterSummaryEntity> summaries) {
        return feedbackSpans(summaries, List.of());
    }

    /** 严格样本不足时退回宽松口径，配对仍来自同一份已重放的账本。 */
    public static List<Span> feedbackSpans(List<ChapterSummaryEntity> summaries, Collection<String> voided) {
        return feedbackSpansFromProjection(ForeshadowReplay.replay(summaries).excludingLegacyVoids(voided));
    }

    public static List<Span> feedbackSpansFromProjection(ForeshadowReplay.Projection projection) {
        List<Span> strict = spans(projection, true);
        return strict.size() >= MIN_SAMPLES_FOR_FEEDBACK ? strict : spans(projection, false);
    }

    public record Analysis(List<Span> spans, List<Pending> pending) {
    }

    public static Analysis analyze(List<ChapterSummaryEntity> summaries, int currentChapter, Collection<String> voided) {
        var projection = ForeshadowReplay.through(summaries, null, currentChapter).excludingLegacyVoids(voided);
        return analyze(projection, currentChapter);
    }

    public static Analysis analyze(ForeshadowReplay.Projection projection, int currentChapter) {
        return new Analysis(spans(projection, true), pending(projection, currentChapter));
    }

    private static List<Span> spans(ForeshadowReplay.Projection projection, boolean strict) {
        return projection.lines().stream()
                .filter(line -> line.state() == ForeshadowReplay.State.DONE && line.planting().hasSeed())
                .filter(line -> !strict || line.planting().countedForSpan())
                .sorted(Comparator.comparing(ForeshadowReplay.Line::payoffChapter))
                .map(line -> new Span(line.planting().chapterNo(), line.payoffChapter(), line.planting().content()))
                .toList();
    }

    /** 平均跨度（章）；无样本返回 0（调用方据此跳过指标，而不是报 0） */
    public static double averageSpan(List<ChapterSummaryEntity> summaries) {
        List<Span> all = spans(summaries);
        if (all.isEmpty()) {
            return 0.0;
        }        return all.stream().mapToInt(Span::chapters).average().orElse(0.0);
    }

    /** 短命伏笔占比（0~1）；无样本返回 0 */
    public static double shortSpanRate(List<ChapterSummaryEntity> summaries) {
        List<Span> all = spans(summaries);
        if (all.isEmpty()) {
            return 0.0;
        }
        long shortCount = all.stream().filter(Span::shortLived).count();
        return (double) shortCount / all.size();
    }

    /**
     * 该不该给规划层发反馈：样本足够且短命占比超线。
     * 返回 false 时不注入 prompt——**欠采样与健康态都不该唠叨**。
     *
     * 样本取自 {@link #feedbackSpans}（严格口径不足时退回宽松口径）——
     * 用严格口径会让"老数据全未标注"的故事**永久失明**，治本通道静默失效。
     */
    public static boolean shouldAdvise(List<ChapterSummaryEntity> summaries) {
        List<Span> all = feedbackSpans(summaries);
        if (all.size() < MIN_SAMPLES_FOR_FEEDBACK) {
            return false;
        }
        long shortCount = all.stream().filter(Span::shortLived).count();
        return (double) shortCount / all.size() > SHORT_SPAN_RATE_LINE;
    }

    /**
     * 最典型的短命样本（按跨度升序取前 N 条），供反馈文本举例。
     * 与 {@link #shouldAdvise} 同口径（{@link #feedbackSpans}），否则会出现
     * "触发了反馈却举不出例子"或"举例数与触发数对不上"的矛盾。
     */
    public static List<Span> shortest(List<ChapterSummaryEntity> summaries, int limit) {
        return feedbackSpans(summaries).stream()
                .filter(Span::shortLived)
                .sorted((a, b) -> Integer.compare(a.chapters(), b.chapters()))
                .limit(Math.max(0, limit))
                .toList();
    }

    // ==================== 在途（互补指标） ====================

    /**
     * 一条**尚未兑现**的伏笔：埋设章 + 至今滞留的章数。
     *
     * @param plantChapterNo 埋设章
     * @param ageChapters    滞留章数（当前末章 − 埋设章）
     */
    public record Pending(int plantChapterNo, int ageChapters, String content,
                          Integer scheduledPayoffChapter, boolean parked) {

        public Pending(int plantChapterNo, int ageChapters, String content, Integer scheduledPayoffChapter) {
            this(plantChapterNo, ageChapters, content, scheduledPayoffChapter, false);
        }

        public Pending(int plantChapterNo, int ageChapters, String content) {
            this(plantChapterNo, ageChapters, content, null);
        }

        public boolean overdueAt(int chapterNo) {
            return !parked && scheduledPayoffChapter != null && chapterNo > scheduledPayoffChapter;
        }
    }

    public static List<Pending> pending(List<ChapterSummaryEntity> summaries, int currentChapter) {
        return pending(summaries, currentChapter, List.of());
    }

    public static List<Pending> pending(List<ChapterSummaryEntity> summaries, int currentChapter,
                                       Collection<String> voided) {
        var projection = ForeshadowReplay.through(summaries, null, currentChapter).excludingLegacyVoids(voided);
        return pending(projection, currentChapter);
    }

    static List<Pending> pending(ForeshadowReplay.Projection projection, int currentChapter) {
        return projection.lines().stream()
                .filter(line -> line.open() && line.planting().countedForSpan())
                .filter(line -> line.planting().chapterNo() < currentChapter)
                .map(line -> new Pending(line.planting().chapterNo(), currentChapter - line.planting().chapterNo(),
                        line.planting().content(), line.planting().scheduledPayoffChapter(), line.parked()))
                .toList();
    }

    /** 单章严格口径的未弃置埋设数；多章流量应直接从全量重放读取。 */
    public static int strictSeedCount(ChapterSummaryEntity summary, Collection<String> voided) {
        if (summary == null) return 0;
        return (int) ForeshadowReplay.replay(List.of(summary)).excludingLegacyVoids(voided).lines().stream()
                .filter(line -> line.state() != ForeshadowReplay.State.VOID && line.planting().countedForSpan()).count();
    }

    /** 在途伏笔滞留章数的中位数；无样本返回 0 */
    public static double pendingAgeMedian(List<ChapterSummaryEntity> summaries, int currentChapter) {
        return pendingAgeMedian(summaries, currentChapter, List.of());
    }

    /** 同上（带弃置排除） */
    public static double pendingAgeMedian(List<ChapterSummaryEntity> summaries, int currentChapter,
                                          Collection<String> voided) {
        return pendingAgeMedian(pending(summaries, currentChapter, voided));
    }

    public static double pendingAgeMedian(List<Pending> all) {
        if (all == null || all.isEmpty()) {
            return 0.0;
        }
        List<Integer> ages = all.stream().map(Pending::ageChapters).sorted().toList();
        int size = ages.size();
        return size % 2 == 1
                ? ages.get(size / 2)
                : (ages.get(size / 2 - 1) + ages.get(size / 2)) / 2.0;
    }

    // ==================== 漏收检测（排期落空） ====================

    public static long missedCount(List<ChapterSummaryEntity> summaries, int currentChapter) {
        return missedCount(summaries, currentChapter, List.of());
    }

    /** 同上（带弃置排除） */
    public static long missedCount(List<ChapterSummaryEntity> summaries, int currentChapter,
                                   Collection<String> voided) {
        if (summaries == null || currentChapter <= 0) {
            return 0L;
        }
        return pending(summaries, currentChapter, voided).stream().filter(p -> p.overdueAt(currentChapter)).count();
    }

    public static double unlabeledRate(List<ChapterSummaryEntity> summaries) {
        return unlabeledRate(ForeshadowReplay.replay(summaries));
    }

    static double unlabeledRate(ForeshadowReplay.Projection projection) {
        int total = 0;
        int unlabeled = 0;
        for (var line : projection.lines()) {
            if (!line.planting().hasSeed()) continue;
            total++;
            if (line.planting().resolvable() == null) unlabeled++;
        }
        return total == 0 ? 0.0 : (double) unlabeled / total;
    }


    public static String normalize(String value) {
        return value == null ? "" : NORMALIZE_DELIMITERS.matcher(value).replaceAll("");
    }


    public static int longestCommonSubstring(String a, String b) {
        return PlanAdherencePolicy.longestCommonSubstring(a, b);
    }

    /** 最长公共连续**片段文本**（委托实现）：供需要把重合片段回显给模型的判据使用 */
    public static String longestCommonSubstringText(String a, String b) {
        return PlanAdherencePolicy.longestCommonSubstringText(a, b);
    }
}
