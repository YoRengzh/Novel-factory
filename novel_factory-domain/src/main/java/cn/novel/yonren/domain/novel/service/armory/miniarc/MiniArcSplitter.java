package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.types.utils.ChapterTitleNormalizer;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 整幕正文确定性分章工具：按非空自然段编号，依据整理模型给出的段尾切点按原串偏移切割。
 *
 * <p>不修改正文文字，不塞入标题或编号，按交付上限和配置的短章阈值合并相邻切片，
 * 切割结果必须能无损拼回原稿（含对话、空行与最后一段）。
 */
public final class MiniArcSplitter {

    private MiniArcSplitter() {
    }

    /** 排戏估算本幕能否触顶，与实际分章共用同一短章合并下限。 */
    public static int minChapterChars(ArmoryCommandEntity command) {
        var story = command == null ? null : command.getStoryVO();
        Long target = story != null && story.getDefaults() != null ? story.getDefaults().getTotalCount() : null;
        long base = target != null && target > 0 ? target : 2000L;
        return (int) Math.max(1L, Math.round(base * 0.55));
    }

    /** 模型返回的单条切点建议（end 为自然段号，1 起闭区间）。 */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CutItem {
        private Integer end;
        private String title;
        private String summary;
        /** 可选主线时间原话及整幕段号，定稿后换算成章内位置。 */
        private String timePoint;
        private Integer timeParagraph;
        private String cheatMechanismEvidence;

        public CutItem(Integer end, String title, String summary, String timePoint, Integer timeParagraph) {
            this(end, title, summary, timePoint, timeParagraph, null);
        }

        public CutItem(Integer end, String title, String summary) {
            this(end, title, summary, null, null);
        }

        public CutItem(Integer end) {
            this(end, null, null);
        }
    }

    /** 向量索引与 BM25 共用切窗。相邻窗口重叠一段，单段超长时仍保证前进。 */
    public record MemoryWindow(int first, int last, String text) {}

    public static List<MemoryWindow> memoryWindows(String content, List<ParagraphSpan> spans) {
        List<MemoryWindow> windows = new ArrayList<>();
        for (int i = 0; i < spans.size();) {
            int end = i;
            int chars = spans.get(i).text().length();
            while (end + 1 < spans.size() && chars + spans.get(end + 1).text().length() + 1 <= 420) {
                chars += spans.get(++end).text().length() + 1;
            }
            ParagraphSpan first = spans.get(i), last = spans.get(end);
            String raw = content.substring(first.start(), last.end());
            windows.add(new MemoryWindow(first.number(), last.number(), StringUtils.abbreviate(raw.strip(), 600)));
            if (end == spans.size() - 1) break;
            i = end > i ? end : i + 1;
        }
        return windows;
    }

    /** 非空自然段在原串中的精确位置（半开区间 [start, end)，不含行尾换行）。 */
    public record ParagraphSpan(int number, int start, int end, String text) {
    }

    /** 切出的一章：正文为原串精确子串，附本段区间与段号区间。 */
    public record ChapterSlice(int chapterNo, int startParagraph, int endParagraph,
                               String title, String summary, String content,
                               int startOffset, int endOffset) {
        public String paragraphRangeLabel() {
            return startParagraph == endParagraph
                    ? String.valueOf(startParagraph) : startParagraph + "-" + endParagraph;
        }
    }

    /** 按非空行切分自然段并保留原串偏移：单换行与空行分隔的排版均适用。 */
    public static List<ParagraphSpan> paragraphs(String raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<ParagraphSpan> result = new ArrayList<>();
        int pos = 0;
        int length = raw.length();
        while (pos < length) {
            int nl = raw.indexOf('\n', pos);
            int lineLimit = nl < 0 ? length : nl;
            if (lineLimit > pos && raw.charAt(lineLimit - 1) == '\r') {
                lineLimit--;
            }
            String line = raw.substring(pos, lineLimit);
            if (!line.isBlank()) {
                int start = pos + leadingSpaces(line);
                int end = pos + lastNonSpaceIndex(line) + 1;
                if (end > start) {
                    result.add(new ParagraphSpan(result.size() + 1, start, end, raw.substring(start, end)));
                }
            }
            pos = nl < 0 ? length : nl + 1;
        }
        return List.copyOf(result);
    }

    private static int leadingSpaces(String line) {
        int i = 0;
        while (i < line.length() && Character.isWhitespace(line.charAt(i))) {
            i++;
        }
        return i;
    }

    private static int lastNonSpaceIndex(String line) {
        int i = line.length() - 1;
        while (i >= 0 && Character.isWhitespace(line.charAt(i))) {
            i--;
        }
        return i;
    }

    /** 取指定闭区间自然段对应的原文（含段间原有换行与空行）。 */
    public static String rangeText(String raw, List<ParagraphSpan> spans, int fromParagraph, int toParagraph) {
        if (spans == null || spans.isEmpty() || fromParagraph < 1 || toParagraph < fromParagraph
                || toParagraph > spans.size()) {
            return null;
        }
        ParagraphSpan from = spans.get(fromParagraph - 1);
        ParagraphSpan to = spans.get(toParagraph - 1);
        return raw.substring(from.start(), to.end());
    }

    /**
     * 按切点建议切割整幕正文。切点去重升序、末切点兜底覆盖全文；超过 {@code maxDeliverable}
     * 时优先合并最短的相邻片段；切点全部不可用时回落为一章。
     */
    public static List<ChapterSlice> split(String raw, List<CutItem> suggestions,
                                           int maxDeliverable, int firstChapterNo) {
        return split(raw, suggestions, maxDeliverable, firstChapterNo, 0);
    }

    /**
     * 按切点建议切割整幕正文，并支持按 {@code minChapterChars} 自动合并过短碎章：
     * 超出 {@code maxDeliverable} 时先合并最短相邻对；当 {@code minChapterChars > 0} 且存在
     * 低于该下限的切片时，定向将该过短切片并入左右较短一侧相邻章，不裁正文、保证无损拼回。
     */
    public static List<ChapterSlice> split(String raw, List<CutItem> suggestions,
                                           int maxDeliverable, int firstChapterNo, int minChapterChars) {
        List<ParagraphSpan> spans = paragraphs(raw);
        if (spans.isEmpty()) {
            throw new IllegalArgumentException("整幕正文为空，无法分章");
        }
        int limit = Math.max(1, maxDeliverable);
        List<CutItem> cuts = normalizeCuts(suggestions, spans);
        while (cuts.size() > limit) {
            mergeShortestPair(spans, cuts);
        }
        if (minChapterChars > 0) {
            while (cuts.size() > 1) {
                int shortIndex = shortestBelow(spans, cuts, minChapterChars);
                if (shortIndex < 0) {
                    break;
                }
                mergeIndexWithShorterNeighbor(spans, cuts, shortIndex);
            }
        }

        List<ChapterSlice> slices = new ArrayList<>();
        int fromPara = 1;
        int baseNo = Math.max(1, firstChapterNo);
        for (CutItem cut : cuts) {
            int toPara = cut.getEnd();
            ParagraphSpan fromSpan = spans.get(fromPara - 1);
            ParagraphSpan toSpan = spans.get(toPara - 1);
            int chapterNo = baseNo + slices.size();
            String title = ChapterTitleNormalizer.normalize(StringUtils.trimToNull(cut.getTitle()));
            if (StringUtils.isBlank(title)) {
                title = "第" + chapterNo + "章";
            }
            String content = raw.substring(fromSpan.start(), toSpan.end());
            slices.add(new ChapterSlice(chapterNo, fromPara, toPara, title,
                    StringUtils.trimToEmpty(cut.getSummary()), content, fromSpan.start(), toSpan.end()));
            fromPara = toPara + 1;
        }
        if (!verifyLossless(raw, slices, spans)) {
            throw new IllegalStateException("整幕分章无损校验失败");
        }
        return List.copyOf(slices);
    }

    private static List<CutItem> normalizeCuts(List<CutItem> suggestions, List<ParagraphSpan> spans) {
        int total = spans.size();
        Map<Integer, CutItem> byEnd = new LinkedHashMap<>();
        if (suggestions != null) {
            suggestions.stream()
                    .filter(c -> c != null && c.getEnd() != null && c.getEnd() >= 1 && c.getEnd() <= total)
                    .sorted(Comparator.comparingInt(CutItem::getEnd))
                    .forEach(c -> byEnd.putIfAbsent(c.getEnd(), c));
        }
        List<CutItem> cuts = new ArrayList<>(byEnd.values());
        if (cuts.isEmpty() || cuts.get(cuts.size() - 1).getEnd() < total) {
            cuts.add(new CutItem(total, null, null));
        }
        return cuts;
    }

    private static void mergeShortestPair(List<ParagraphSpan> spans, List<CutItem> cuts) {
        int bestIndex = 0;
        long bestLength = Long.MAX_VALUE;
        int fromPara = 1;
        for (int i = 0; i < cuts.size() - 1; i++) {
            int toPara = cuts.get(i + 1).getEnd();
            long len = (long) spans.get(toPara - 1).end() - spans.get(fromPara - 1).start();
            if (len < bestLength) {
                bestLength = len;
                bestIndex = i;
            }
            fromPara = cuts.get(i).getEnd() + 1;
        }
        mergePairAt(cuts, bestIndex);
    }

    private static int shortestBelow(List<ParagraphSpan> spans, List<CutItem> cuts, int minChapterChars) {
        int shortestIdx = -1;
        long shortestLen = Long.MAX_VALUE;
        int fromPara = 1;
        for (int i = 0; i < cuts.size(); i++) {
            long len = sliceLength(spans, fromPara, cuts.get(i).getEnd());
            if (len < minChapterChars && len < shortestLen) {
                shortestLen = len;
                shortestIdx = i;
            }
            fromPara = cuts.get(i).getEnd() + 1;
        }
        return shortestIdx;
    }

    private static void mergeIndexWithShorterNeighbor(List<ParagraphSpan> spans,
                                                               List<CutItem> cuts, int index) {
        if (index <= 0) {
            mergePairAt(cuts, 0);
            return;
        }
        if (index >= cuts.size() - 1) {
            mergePairAt(cuts, cuts.size() - 2);
            return;
        }
        int leftFrom = index == 1 ? 1 : cuts.get(index - 2).getEnd() + 1;
        long leftLen = sliceLength(spans, leftFrom, cuts.get(index - 1).getEnd());
        int rightFrom = cuts.get(index).getEnd() + 1;
        long rightLen = sliceLength(spans, rightFrom, cuts.get(index + 1).getEnd());
        mergePairAt(cuts, leftLen <= rightLen ? index - 1 : index);
    }

    private static long sliceLength(List<ParagraphSpan> spans, int fromPara, int toPara) {
        return (long) spans.get(toPara - 1).end() - spans.get(fromPara - 1).start();
    }

    private static void mergePairAt(List<CutItem> cuts, int leftIndex) {
        // 只改 normalizeCuts 创建的局部列表，不改整理原答。时间和能力引文按最终章界从原答逐条绑定。
        CutItem first = cuts.get(leftIndex);
        CutItem second = cuts.get(leftIndex + 1);
        String title = StringUtils.trimToNull(first.getTitle());
        if (title == null) {
            title = StringUtils.trimToNull(second.getTitle());
        }
        String summary = mergeSummary(first.getSummary(), second.getSummary());
        cuts.set(leftIndex, new CutItem(second.getEnd(), title, summary));
        cuts.remove(leftIndex + 1);
    }

    private static String mergeSummary(String a, String b) {
        String left = StringUtils.trimToEmpty(a);
        String right = StringUtils.trimToEmpty(b);
        if (left.isEmpty()) return right;
        if (right.isEmpty() || left.contains(right)) return left;
        if (right.contains(left)) return right;
        return left + ("。！？；".indexOf(left.charAt(left.length() - 1)) >= 0 ? "" : "；") + right;
    }

    /** 验证所有切片的正文都是原串精确子串，段落连续且拼回后与原稿完全一致。 */
    public static boolean verifyLossless(String raw, List<ChapterSlice> slices) {
        return verifyLossless(raw, slices, paragraphs(raw));
    }

    private static boolean verifyLossless(String raw, List<ChapterSlice> slices, List<ParagraphSpan> spans) {
        if (slices == null || slices.isEmpty()) {
            return false;
        }
        int expectedPara = 1;
        for (int i = 0; i < slices.size(); i++) {
            ChapterSlice s = slices.get(i);
            if (s.startParagraph() != expectedPara || s.endParagraph() < s.startParagraph()
                    || s.endParagraph() > spans.size()) {
                return false;
            }
            int expectedStart = spans.get(s.startParagraph() - 1).start();
            int expectedEnd = spans.get(s.endParagraph() - 1).end();
            if (s.startOffset() != expectedStart || s.endOffset() != expectedEnd
                    || !raw.substring(expectedStart, expectedEnd).equals(s.content())) {
                return false;
            }
            int prevEnd = i == 0 ? 0 : slices.get(i - 1).endOffset();
            String gap = raw.substring(prevEnd, s.startOffset());
            if (!gap.isBlank()) {
                return false;
            }
            expectedPara = s.endParagraph() + 1;
        }
        // 每段已按原串偏移逐字比对，章间只允许空白；末章必须覆盖最后一个非空段。
        return expectedPara == spans.size() + 1
                && raw.substring(slices.get(slices.size() - 1).endOffset()).isBlank();
    }

    /** 人工编辑和审校换稿已有章界，只需转换为整理时的累计段号。 */
    public static List<Integer> chapterEnds(List<cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity> chapters) {
        List<Integer> ends = new ArrayList<>();
        int cumulative = 0;
        for (var chapter : chapters) {
            cumulative += paragraphs(chapter.getContent()).size();
            ends.add(cumulative);
        }
        return ends;
    }

    /** 定位某个自然段号落在哪一章切片。 */
    public static ChapterSlice locate(List<ChapterSlice> slices, int paragraphNo) {
        if (slices == null) {
            return null;
        }
        for (ChapterSlice slice : slices) {
            if (paragraphNo >= slice.startParagraph() && paragraphNo <= slice.endParagraph()) {
                return slice;
            }
        }
        return null;
    }
}
