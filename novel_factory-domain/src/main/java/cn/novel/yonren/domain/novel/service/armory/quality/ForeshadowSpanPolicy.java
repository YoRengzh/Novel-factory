package cn.novel.yonren.domain.novel.service.armory.quality;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;


public final class ForeshadowSpanPolicy {
    private static final Pattern NORMALIZE_DELIMITERS = Pattern.compile("[\\s\u3000“”\"「」『』]");


    public static final int SHORT_SPAN_CHAPTERS = 3;

    /** 触发反馈所需的最小样本量：回收条数太少时比例没有统计意义，不报 */
    public static final int MIN_SAMPLES_FOR_FEEDBACK = 5;

    /** 触发反馈的短命占比线：低于此值说明伏笔结构已经健康，不再唠叨 */
    public static final double SHORT_SPAN_RATE_LINE = 0.5;

    private static final int MATCH_MIN_CHARS = 6;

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
        return spans(summaries, true, List.of());
    }

    public static List<Span> spans(List<ChapterSummaryEntity> summaries, Collection<String> voided) {
        return spans(summaries, true, voided);
    }

    public static List<Span> feedbackSpans(List<ChapterSummaryEntity> summaries) {
        return feedbackSpans(summaries, List.of());
    }

    /** 同上（带弃置排除）：严格样本不足时退回宽松口径，仍排除已弃置条目 */
    public static List<Span> feedbackSpans(List<ChapterSummaryEntity> summaries, Collection<String> voided) {
        List<Span> strict = spans(summaries, true, voided);
        return strict.size() >= MIN_SAMPLES_FOR_FEEDBACK ? strict : spans(summaries, false, voided);
    }

    public record Analysis(List<Span> spans, List<Pending> pending) {
    }

    /** 单次扫描同时计算严格口径下的 spans 与 pending，供批末体检复用。 */
    public static Analysis analyze(List<ChapterSummaryEntity> summaries, int currentChapter,
                                   Collection<String> voided) {
        if (summaries == null || summaries.isEmpty()) {
            return new Analysis(List.of(), List.of());
        }
        List<Seed> seeds = collectSeeds(summaries, true, voided);
        if (seeds.isEmpty()) {
            return new Analysis(List.of(), List.of());
        }
        List<Span> spans = new ArrayList<>();
        BitSet closed = forEachResolution(summaries, seeds, (seed, span) -> spans.add(span));
        List<Pending> pending = new ArrayList<>();
        if (currentChapter > 0) {
            for (int i = 0; i < seeds.size(); i++) {
                Seed seed = seeds.get(i);
                if (!closed.get(i) && seed.chapterNo() < currentChapter) {
                    pending.add(new Pending(seed.chapterNo(), currentChapter - seed.chapterNo(),
                            seed.content(), seed.scheduledPayoffChapter()));
                }
            }
        }
        return new Analysis(spans, pending);
    }

    private static List<Span> spans(List<ChapterSummaryEntity> summaries, boolean strict,
                                    Collection<String> voided) {
        List<Span> result = new ArrayList<>();
        if (summaries == null || summaries.isEmpty()) {
            return result;
        }
        List<Seed> seeds = collectSeeds(summaries, strict, voided);
        forEachResolution(summaries, seeds, (seed, span) -> result.add(span));
        return result;
    }

    private static List<Seed> collectSeeds(List<ChapterSummaryEntity> summaries, boolean strict, Collection<String> voided) {
        Set<String> excluded = normalizedVoided(voided);
        List<Seed> seeds = new ArrayList<>();
        for (ChapterSummaryEntity summary : summaries) {
            if (summary != null && summary.getChapterNo() != null) seeds.addAll(seedsOf(summary, strict, excluded));
        }
        return seeds;
    }

    private record SeedIndex(Map<String, List<Integer>> byId, Map<String, List<Integer>> byNorm) {
        static SeedIndex build(List<Seed> seeds) {
            Map<String, List<Integer>> ids = new HashMap<>();
            Map<String, List<Integer>> norms = new HashMap<>();
            for (int i = 0; i < seeds.size(); i++) {
                Seed seed = seeds.get(i);
                if (seed.foreshadowId() != null) {
                    ids.computeIfAbsent(seed.foreshadowId().toUpperCase(java.util.Locale.ROOT),
                            ignored -> new ArrayList<>()).add(i);
                }
                if (!seed.normalized().isEmpty()) {
                    norms.computeIfAbsent(seed.normalized(), ignored -> new ArrayList<>()).add(i);
                }
            }
            return new SeedIndex(ids, norms);
        }
    }

    /**
     * 为一条回收登记找最匹配的未消费埋设种子：ID 全等优先，其次归一化全等，最后最长公共子串。
     */
    private static int matchSeedIndex(List<Seed> seeds, SeedIndex index, BitSet matched,
                                      int resolveNo, String raw) {
        String id = ForeshadowIds.normalize(raw);
        String textPart = raw;
        if (id == null) {
            String prefix = ForeshadowIds.extractPrefix(raw);
            if (prefix != null) {
                id = prefix;
                textPart = ForeshadowIds.stripPrefix(raw);
            }
        }
        if (id != null) {
            List<Integer> idHits = index.byId().get(id.toUpperCase(java.util.Locale.ROOT));
            if (idHits != null) {
                for (int idx : idHits) {
                    if (!matched.get(idx) && seeds.get(idx).chapterNo() < resolveNo) {
                        return idx;
                    }
                }
            }
            if (StringUtils.isBlank(textPart) || textPart.equals(raw)) {
                return -1;
            }
        }
        String target = normalize(textPart);
        if (target.isEmpty()) {
            return -1;
        }
        List<Integer> exactHits = index.byNorm().get(target);
        if (exactHits != null) {
            for (int idx : exactHits) {
                if (!matched.get(idx) && seeds.get(idx).chapterNo() < resolveNo) {
                    return idx;
                }
            }
        }
        int bestIdx = -1;
        int bestScore = MATCH_MIN_CHARS - 1;
        for (int i = 0; i < seeds.size(); i++) {
            if (matched.get(i)) {
                continue;
            }
            Seed seed = seeds.get(i);
            if (seed.chapterNo() >= resolveNo) {
                continue;
            }
            String candidate = seed.normalized();
            if (Math.min(candidate.length(), target.length()) <= bestScore) {
                continue;
            }
            int score = longestCommonSubstring(candidate, target);
            if (score > bestScore) {
                bestScore = score;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private static BitSet forEachResolution(List<ChapterSummaryEntity> summaries, List<Seed> seeds,
                                            BiConsumer<Seed, Span> consumer) {
        BitSet matched = new BitSet(seeds.size());
        if (seeds.isEmpty()) return matched;
        SeedIndex index = SeedIndex.build(seeds);
        for (ChapterSummaryEntity summary : safeList(summaries)) {
            if (summary == null || summary.getChapterNo() == null
                    || summary.getForeshadowingResolved() == null) {
                continue;
            }
            int resolveNo = summary.getChapterNo();
            for (String raw : summary.getForeshadowingResolved()) {
                if (StringUtils.isBlank(raw)) {
                    continue;
                }
                int idx = matchSeedIndex(seeds, index, matched, resolveNo, raw);
                if (idx >= 0) {
                    matched.set(idx);
                    Seed seed = seeds.get(idx);
                    consumer.accept(seed, new Span(seed.chapterNo(), resolveNo, raw.trim()));
                }
            }
        }
        return matched;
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
                          Integer scheduledPayoffChapter) {

        /** 兼容构造（无排期信息） */
        public Pending(int plantChapterNo, int ageChapters, String content) {
            this(plantChapterNo, ageChapters, content, null);
        }
    }

    public static List<Pending> pending(List<ChapterSummaryEntity> summaries, int currentChapter) {
        return pending(summaries, currentChapter, List.of());
    }

    /** 同上（带弃置排除）：已弃置的条目不算在途——否则死条目会永久推高滞留中位数 */
    public static List<Pending> pending(List<ChapterSummaryEntity> summaries, int currentChapter,
                                       Collection<String> voided) {
        List<Pending> result = new ArrayList<>();
        if (summaries == null || summaries.isEmpty() || currentChapter <= 0) {
            return result;
        }
        List<Seed> seeds = collectSeeds(summaries, true, voided);
        BitSet closed = forEachResolution(summaries, seeds, (seed, span) -> { });
        for (int i = 0; i < seeds.size(); i++) {
            Seed seed = seeds.get(i);
            if (!closed.get(i) && seed.chapterNo() < currentChapter) {
                result.add(new Pending(seed.chapterNo(), currentChapter - seed.chapterNo(), seed.content(),
                        seed.scheduledPayoffChapter()));
            }
        }
        return result;
    }

    /**
     * 单章**严格口径**的埋设条数：声明了兑现义务（{@code resolvable=TRUE}）且未被弃置的种子数。
     *
     * 供"流量统计"（伏笔账压力块的最近净增）与"存量读数"（{@link #pending}）共用同一把尺——
     * 两份实现稍有差异就会出现"净增为 0 却在途上涨"的自相矛盾。
     */
    public static int strictSeedCount(ChapterSummaryEntity summary, Collection<String> voided) {
        if (summary == null) {
            return 0;
        }
        return seedsOf(summary, true, normalizedVoided(voided)).size();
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
        List<Pending> inFlight = pending(summaries, currentChapter, voided);
        return inFlight.stream().filter(p -> p.scheduledPayoffChapter() != null
                && currentChapter > p.scheduledPayoffChapter()).count();
    }

    /** 已弃置内容的归一化集合（供比对照用） */
    private static Set<String> normalizedVoided(Collection<String> voided) {
        if (voided == null || voided.isEmpty()) {
            return Set.of();
        }
        Set<String> set = new HashSet<>();
        for (String v : voided) {
            if (StringUtils.isNotBlank(v)) {
                set.add(normalize(v));
            }
        }
        return set;
    }

    // ==================== 内部 ====================

    private record Seed(int chapterNo, String content, String normalized, Integer scheduledPayoffChapter, String foreshadowId) {
    }

    private static List<Seed> seedsOf(ChapterSummaryEntity summary, boolean strict, Set<String> voided) {
        List<Seed> list = new ArrayList<>();
        if (summary.getForeshadowSeeds() == null) {
            return list;
        }
        for (ChapterSummaryEntity.SeedEntry entry : summary.getForeshadowSeeds()) {
            if (entry == null || StringUtils.isBlank(entry.getContent())) {
                continue;
            }
            if (strict && !entry.countedForSpan()) {
                continue;
            }
            // 已弃置的条目一律不计（与账本同口径——账本读 foreshadowingNew，已被 strip 掉）
            String content = entry.getContent().trim();
            String normalized = normalize(content);
            if (voided.contains(normalized)) {
                continue;
            }
            list.add(new Seed(summary.getChapterNo(), content, normalized,
                    entry.getScheduledPayoffChapter(), entry.getForeshadowId()));
        }
        return list;
    }

    public static double unlabeledRate(List<ChapterSummaryEntity> summaries) {
        int total = 0;
        int unlabeled = 0;
        for (ChapterSummaryEntity summary : safeList(summaries)) {
            if (summary == null || summary.getForeshadowSeeds() == null) {
                continue;
            }
            for (ChapterSummaryEntity.SeedEntry entry : summary.getForeshadowSeeds()) {
                if (entry == null || StringUtils.isBlank(entry.getContent())) {
                    continue;
                }
                total++;
                if (entry.getResolvable() == null) {
                    unlabeled++;
                }
            }
        }
        return total == 0 ? 0.0 : (double) unlabeled / total;
    }

    private static List<ChapterSummaryEntity> safeList(List<ChapterSummaryEntity> summaries) {
        return summaries == null ? List.of() : summaries;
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
