package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeEvidenceRange;
import org.apache.commons.lang3.StringUtils;

import java.nio.file.Path;
import java.util.*;

/** 已有标注只定位章节。首审和补审都从已提交稿取连续原文，不能以进展描述充当证据。 */
public final class MiniArcFinaleEvidence {
    private static final int MAX_SOURCES = 4;
    private static final int EXCERPT_CHARS = 1200;

    private MiniArcFinaleEvidence() {}

    private record Source(int chapter, String subject, String outcome, String quote, Integer paragraph, double score) {}

    /** 空映射表示没有合适的旧出处。已选稿件缺失或版本变化时返回空 Optional，保留待核。 */
    public static Optional<Map<Integer, String>> earlier(IStoryRepository repository, Path dir,
            List<ChapterSummaryEntity> history, List<ChapterContentEntity> contents, int arcStart, String direction) {
        List<Source> sources = new ArrayList<>();
        Map<Integer, ChapterSummaryEntity> chapters = new HashMap<>();
        for (var s : history) {
            if (s.getChapterNo() >= arcStart) continue;
            chapters.put(s.getChapterNo(), s);
            var review = s.getArcReview();
            if (review == null) continue;
            for (var g : review.stageGoalUpdatesOrEmpty()) {
                if (g == null || g.getChapterNo() == null || StringUtils.isBlank(g.getGoal())) continue;
                if (direction.contains(g.getGoal())) {
                    sources.add(new Source(g.getChapterNo(), g.getGoal(), null, g.getEvidence(), null, Double.MAX_VALUE));
                }
            }
            for (var p : review.progressOrEmpty()) {
                if (p == null || p.getChapterNo() == null) continue;
                String ref = StringUtils.defaultIfBlank(p.getOutlineRef(), p.getOutcome());
                if (StringUtils.isBlank(ref)) continue;
                double score = MiniArcPlannerService.lexicalOverlap(ref + " " + StringUtils.defaultString(p.getOutcome()), direction);
                if (score == 0) continue;
                // 进展跨章时优先看结果所在的末段。
                int no = p.getEndChapterNo() == null ? p.getChapterNo() : p.getEndChapterNo();
                sources.add(new Source(no, ref, p.getOutcome(), null, p.getParagraphEnd(), score));
            }
        }
        sources.sort(Comparator.comparingDouble(Source::score).thenComparingInt(Source::chapter).reversed());
        // 先分散到不同作者事项。共用一段大纲的不同后果，在仍有余位时按原相关性补取。
        Set<Integer> chosen = new LinkedHashSet<>();
        Map<String, Set<String>> outcomes = new HashMap<>();
        List<Source> deferred = new ArrayList<>();
        for (Source source : sources) {
            var chapter = chapters.get(source.chapter());
            if (chapter == null || StringUtils.isBlank(chapter.getManuscriptHash())) continue;
            var seen = outcomes.computeIfAbsent(source.subject(), k -> new HashSet<>());
            if (!seen.add(StringUtils.defaultIfBlank(source.outcome(), source.quote()))) continue;
            if (seen.size() == 1) chosen.add(source.chapter());
            else deferred.add(source);
            if (chosen.size() == MAX_SOURCES) break;
        }
        for (Source source : deferred) {
            if (chosen.size() == MAX_SOURCES) break;
            chosen.add(source.chapter());
        }
        Map<Integer, List<Source>> selected = new TreeMap<>();
        for (Source source : sources) {
            if (chosen.contains(source.chapter())) {
                selected.computeIfAbsent(source.chapter(), n -> new ArrayList<>()).add(source);
            }
        }
        var rows = selected.keySet().stream().map(chapters::get).toList();
        // 有书库时重新读盘，避免首审批内缓存与补审读取不同版本。
        var texts = NarrativeEvidenceRange.collectChapterTexts(repository, null, null, rows,
                dir == null ? contents : List.of(), dir);
        if (texts.size() != selected.size()) return Optional.empty();
        texts.replaceAll((no, text) -> excerpt(text, selected.get(no)));
        texts.values().removeIf(String::isBlank);
        return Optional.of(texts);
    }

    private static String excerpt(String text, List<Source> sources) {
        if (text.length() <= EXCERPT_CHARS) return text;
        var spans = MiniArcSplitter.paragraphs(text);
        // 同章的选择与后果可能分居两段。按相关性尽量同时覆盖，始终只截一段连续原文。
        int left = text.length(), right = 0;
        for (Source source : sources) {
            int start, end;
            if (source.paragraph() != null) {
                int n = source.paragraph();
                if (n < 1 || n > spans.size()) continue;
                var span = spans.get(n - 1);
                start = span.start();
                end = Math.min(span.end(), start + EXCERPT_CHARS);
            } else {
                if (StringUtils.isBlank(source.quote())) continue;
                start = text.indexOf(source.quote());
                if (start < 0) continue;
                end = start + source.quote().length();
            }
            if (Math.max(right, end) - Math.min(left, start) > EXCERPT_CHARS) continue;
            left = Math.min(left, start);
            right = Math.max(right, end);
        }
        if (right == 0) return "";
        int from = Math.max(0, Math.min(left - (EXCERPT_CHARS - (right - left)) / 2, text.length() - EXCERPT_CHARS));
        int to = from + EXCERPT_CHARS;
        // 尽量留完整段落，超长段仍保留锚点附近的连续原文。
        int first = text.indexOf('\n', from);
        int last = text.lastIndexOf('\n', to - 1);
        if (from > 0 && first >= 0 && first < left) from = first + 1;
        if (to < text.length() && last >= right) to = last;
        return text.substring(from, to).strip();
    }
}
