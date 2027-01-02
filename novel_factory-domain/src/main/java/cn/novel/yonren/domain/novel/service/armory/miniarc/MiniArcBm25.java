package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcPlannerService.Candidate;
import cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcPlannerService.CandidateVisibility;

import java.util.*;
import java.util.regex.Pattern;

/** 只在准入之后对原文重排，不参与去重、事实裁决、编号或预算分配。 */
final class MiniArcBm25 {
    private static final double K1 = 1.2;
    private static final double B = 0.75;
    private static final Pattern RUN = Pattern.compile("[\\u3400-\\u9fffA-Za-z0-9]+");

    private final Map<Integer, Integer> documentFrequency = new HashMap<>();
    private int documents;
    private long totalTerms;

    // 和第 67 项相同，汉字及字母数字连续串内取二元词项。查询重复词只计一次。
    private static Map<Integer, Integer> counts(String text) {
        var frequencies = new LinkedHashMap<Integer, Integer>();
        var matcher = RUN.matcher(text);
        while (matcher.find()) {
            for (int k = matcher.start() + 1; k < matcher.end(); k++) {
                int term = text.charAt(k - 1) << 16 | text.charAt(k);
                frequencies.merge(term, 1, Integer::sum);
            }
        }
        return frequencies;
    }

    void addChapter(String content, List<MiniArcSplitter.ParagraphSpan> spans) {
        for (var window : MiniArcSplitter.memoryWindows(content, spans)) {
            documents++;
            counts(window.text()).forEach((term, tf) -> {
                totalTerms += tf;
                documentFrequency.merge(term, 1, Integer::sum);
            });
        }
    }

    private double score(Set<Integer> terms, String visibleText) {
        var tf = counts(visibleText);
        int length = tf.values().stream().mapToInt(Integer::intValue).sum();
        double adjustment = K1 * (1 - B + B * length / ((double) totalTerms / documents));
        double value = 0;
        for (int term : terms) {
            int frequency = tf.getOrDefault(term, 0);
            if (frequency == 0) continue;
            int df = documentFrequency.getOrDefault(term, 0);
            double idf = Math.log1p((documents - df + 0.5) / (df + 0.5));
            value += idf * frequency * (K1 + 1) / (frequency + adjustment);
        }
        return value;
    }

    List<Candidate> order(String query, List<Candidate> admitted, Map<String, CandidateVisibility> visibility) {
        if (totalTerms == 0 || admitted.size() < 2 || query == null) return admitted;
        var terms = counts(query).keySet();
        if (terms.isEmpty()) return admitted;
        record Ranked(Candidate candidate, double score) {}
        List<Ranked> ranked = new ArrayList<>();
        List<Integer> positions = new ArrayList<>();
        for (int i = 0; i < admitted.size(); i++) {
            var c = admitted.get(i);
            var view = visibility.get(c.id());
            if (c.passage() == null || view == null || view.visiblePrefix().isBlank()) continue;
            positions.add(i);
            ranked.add(new Ranked(c, score(terms, view.visiblePrefix())));
        }
        // 稳定排序，同分维持混合召回顺序。作者材料与事实历史留在原位。
        ranked.sort(Comparator.comparingDouble(Ranked::score).reversed());
        var ordered = new ArrayList<>(admitted);
        for (int i = 0; i < positions.size(); i++) ordered.set(positions.get(i), ranked.get(i).candidate());
        return ordered;
    }
}
