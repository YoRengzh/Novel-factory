package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.quality.EvidenceMatch;
import org.apache.commons.lang3.StringUtils;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 小幕旧事原文检索：一次加载按章缓存，批内新增章节增量追加，按段落窗口与稀有词权重定位原话。
 *
 * <p>保留窗口查找、已展示原文去重与来源回填；新整幕流程使用 {@link #search}、{@link #directByEvidence}
 * 和 {@link #passagesForParagraphs} 取候选，不做按场景自动补满。
 */
public final class HistoryManuscriptLookupService {

    static final int MAX_WINDOW_CHARS = 900;
    static final String CHAPTER_SEPARATOR = "\n\n";
    private static final Pattern SPEECH = Pattern.compile("[“「\"]([^”」\"\\n]+)[”」\"]");
    private static final Pattern HAN_SEQUENCE = Pattern.compile("[\\p{IsHan}]{2,}");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9._-]{0,62}[A-Za-z0-9])");
    private static final Pattern CONDITION_OR_NUMBER = Pattern.compile(
            "[0-9一二三四五六七八九十百千万两]+|不|没|未|已|只|最迟|期限|条件|按|退|结清|拒绝|答应|定金");
    private static final Set<String> STOP_TOKENS = Set.of(
            "什么", "一个", "自己", "这个", "那个", "不是", "没有", "已经", "可以", "知道",
            "这里", "那里", "起来", "出来", "下来", "过来", "时候", "现在", "然后", "但是",
            "因为", "所以", "如果", "虽然", "他们", "我们", "你们", "只是", "还是", "就是",
            "这样", "那样", "一下", "一样", "有些", "有点", "之后", "之前", "以后", "以前",
            "可能", "应该", "需要", "一定", "继续", "开始", "结束", "事情", "问题", "东西",
            "地方", "时间", "今天", "明天", "昨天", "本章", "上一章", "上章", "接着", "随后",
            "第一次", "已经答应", "还欠");

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(HistoryManuscriptLookupService.class);
    private final Path book;
    private final Map<Integer, String> chapters = new LinkedHashMap<>();
    private final Map<Integer, String> hashes = new LinkedHashMap<>();
    private final Map<Integer, ParagraphIndex> indexes = new LinkedHashMap<>();
    private final String shown;
    private MiniArcBm25 bm25;

    /** 按批次惰性建库。新章只追加，改稿、删除或回滚后重新统计。 */
    MiniArcBm25 bm25() {
        if (bm25 == null) {
            var built = new MiniArcBm25();
            chapters.forEach((no, text) -> built.addChapter(text, chapterParagraphs(no)));
            bm25 = built;
        }
        return bm25;
    }

    /** 每章单独排序。高 32 位保存 tokens() 的两个 UTF-16 单元，低 32 位保存从 0 开始的段索引。 */
    private record ParagraphIndex(List<MiniArcSplitter.ParagraphSpan> spans, long[] postings,
                                  String[] speech, int[] markers) {
        static ParagraphIndex build(String content) {
            var spans = MiniArcSplitter.paragraphs(content);
            int size = spans.stream().mapToInt(s -> s.text().length() - 1).sum();
            long[] postings = new long[size];
            // 两个表达式均不跨行。用换行隔开对白，避免不同引文拼成命中词。
            String[] speech = new String[spans.size()];
            int[] markers = new int[spans.size()];
            int at = 0;
            for (var span : spans) {
                int p = span.number() - 1;
                speech[p] = SPEECH.matcher(span.text()).results().map(m -> m.group(1))
                        .collect(java.util.stream.Collectors.joining("\n"));
                Matcher matcher = CONDITION_OR_NUMBER.matcher(span.text());
                while (markers[p] < 8 && matcher.find()) markers[p]++;
                for (int i = 1; i < span.text().length(); i++) {
                    postings[at++] = term(span.text(), i) | (span.number() - 1);
                }
            }
            Arrays.sort(postings);
            return new ParagraphIndex(List.copyOf(spans), postings, speech, markers);
        }

        private static long term(String s, int i) {
            return ((long) s.charAt(i - 1) << 48) | ((long) s.charAt(i) << 32);
        }

        // 0 表示无命中，正数是唯一命中词的序号，负数表示至少两个不同词。
        int[] matches(Set<String> tokens, Map<String, Integer> frequency) {
            int[] hits = null;
            int id = 0;
            for (String token : tokens) {
                id++;
                long key = term(token, 1);
                int start = Arrays.binarySearch(postings, key);
                if (start < 0) start = -start - 1;
                if (start == postings.length || (postings[start] & 0xffffffff00000000L) != key) continue;
                frequency.merge(token, 1, Integer::sum);
                if (hits == null) hits = new int[spans.size()];
                for (int j = start; j < postings.length && (postings[j] & 0xffffffff00000000L) == key; j++) {
                    int p = (int) postings[j];
                    hits[p] = hits[p] == 0 || hits[p] == id ? id : -1;
                }
            }
            return hits;
        }
    }

    private HistoryManuscriptLookupService(Path storyDir, String alreadyShown) {
        this.book = storyDir == null ? null : storyDir.toAbsolutePath().normalize();
        this.shown = EvidenceMatch.normalize(alreadyShown);
    }

    /** 带来源段号与偏移的原话窗口。 */
    public record Passage(int chapterNo, int startOffset, int endOffset,
                          int paragraphStart, int paragraphEnd, String text, double score, int endChapterNo) {
        public Passage(int chapterNo, int startOffset, int endOffset, int paragraphStart, int paragraphEnd,
                       String text, double score) {
            this(chapterNo, startOffset, endOffset, paragraphStart, paragraphEnd, text, score, chapterNo);
        }

        /** 先比较章号，仅在同章内比较段号。 */
        public boolean covers(Passage other) {
            return BY_START.compare(this, other) <= 0 && BY_END.compare(this, other) >= 0;
        }

        public boolean overlaps(Passage other) {
            return !endsBefore(other) && !other.endsBefore(this);
        }

        private boolean endsBefore(Passage other) {
            return endChapterNo < other.chapterNo
                    || endChapterNo == other.chapterNo && paragraphEnd < other.paragraphStart;
        }

        public String sourceKey() {
            return chapterNo + ":" + paragraphStart + "-" + endChapterNo + ":" + paragraphEnd;
        }
    }

    public static HistoryManuscriptLookupService load(IStoryRepository repository, Path storyDir,
                                                      int currentChapterNo, String alreadyShown) {
        var service = new HistoryManuscriptLookupService(storyDir, alreadyShown);
        service.appendCommitted(repository, storyDir, 1, Math.max(0, currentChapterNo - 1));
        return service;
    }

    /** 增量读取指定闭区间章号加入缓存；已缓存且未要求刷新的章节不重复读盘。 */
    public void appendCommitted(IStoryRepository repository, Path storyDir, int fromChapterNo, int toChapterNo) {
        appendCommitted(repository, storyDir, fromChapterNo, toChapterNo, false);
    }

    /** 从已提交版本重建指定区间（编辑、回滚后强制刷新使用 forceReload=true）。 */
    public void appendCommitted(IStoryRepository repository, Path storyDir, int fromChapterNo, int toChapterNo,
                                boolean forceReload) {
        if (repository == null || storyDir == null || toChapterNo < fromChapterNo) {
            return;
        }
        if (!storyDir.toAbsolutePath().normalize().equals(book)) {
            throw new IllegalArgumentException("原文缓存不可跨书或跨分支复用");
        }
        for (int chapterNo = Math.max(1, fromChapterNo); chapterNo > 0 && chapterNo <= toChapterNo; chapterNo++) {
            if (!forceReload && chapters.containsKey(chapterNo)) {
                continue;
            }
            try {
                ChapterContentEntity chapter = repository.readChapter(storyDir, chapterNo);
                if (chapter != null && StringUtils.isNotBlank(chapter.getContent())
                        && (chapter.getChapterNo() == null || chapter.getChapterNo() == chapterNo)) {
                    if (chapters.containsKey(chapterNo)) bm25 = null;
                    indexes.put(chapterNo, ParagraphIndex.build(chapter.getContent()));
                    chapters.put(chapterNo, chapter.getContent());
                    hashes.put(chapterNo, chapter.getChapterNo() == null ? null : ChapterManuscript.of(chapter).hash());
                    if (bm25 != null) bm25.addChapter(chapter.getContent(), chapterParagraphs(chapterNo));
                } else {
                    evict(chapterNo);
                    if (forceReload) LOG.warn("原文刷新缺测 chapter={}", chapterNo);
                }
            } catch (Exception unreadable) {
                // 刷新失败后不再用旧稿。下次追加时允许重新读盘。
                evict(chapterNo);
                LOG.warn("原文不可读 chapter={} reason={}", chapterNo, unreadable.getClass().getSimpleName());
            }
        }
    }

    private void evict(int chapterNo) {
        if (chapters.remove(chapterNo) != null) bm25 = null;
        indexes.remove(chapterNo);
        hashes.remove(chapterNo);
    }

    String manuscriptHash(int chapterNo) {
        return hashes.get(chapterNo);
    }

    /** 回到旧检查点时，后缀的原文、词项和版本同时失效。 */
    public void discardFrom(int firstUncommittedChapter) {
        chapters.keySet().stream().filter(n -> n >= firstUncommittedChapter).toList().forEach(this::evict);
    }

    /** 当前已缓存的最新章号（无缓存为 0）。 */
    public int cachedMaxChapter() {
        return chapters.keySet().stream().mapToInt(Integer::intValue).max().orElse(0);
    }

    /** 读取已缓存章节的真实非空段落列表（与检索窗口使用同一份正文）。 */
    public List<MiniArcSplitter.ParagraphSpan> chapterParagraphs(int chapterNo) {
        var index = indexes.get(chapterNo);
        return index == null ? List.of() : index.spans();
    }

    /**
     * 语义段落窗口检索：同一章允许不同段入选，保留连续问答、否定、数量与条件；
     * 相邻命中窗口合并，整段引用均为原串精确子串。
     */
    public List<Passage> search(String query, int maxWindows, int maxChars) {
        return search(query, maxWindows, maxChars, null);
    }

    public List<Passage> search(String query, int maxWindows, int maxChars, Set<Integer> preferredChapters) {
        return searchInScope(this.chapters, query, maxWindows, maxChars, preferredChapters);
    }

    /**
     * 仅在指定闭区间 [fromChapterNo, toChapterNo] 内计算词频、权重与窗口排名，
     * 供排戏前限量取证使用，不受区间外章节词频影响。
     */
    public List<Passage> searchInChapterRange(String query, int maxWindows, int maxChars,
                                              int fromChapterNo, int toChapterNo) {
        if (fromChapterNo > toChapterNo || StringUtils.isBlank(query) || maxWindows <= 0 || maxChars <= 0) {
            return List.of();
        }
        Map<Integer, String> scoped = new LinkedHashMap<>();
        for (var entry : chapters.entrySet()) {
            int ch = entry.getKey();
            if (ch >= fromChapterNo && ch <= toChapterNo) {
                scoped.put(ch, entry.getValue());
            }
        }
        if (scoped.isEmpty()) {
            return List.of();
        }
        return searchInScope(scoped, query, maxWindows, maxChars, null);
    }

    private List<Passage> searchInScope(Map<Integer, String> scope, String query, int maxWindows, int maxChars,
                                        Set<Integer> preferredChapters) {
        if (scope == null || scope.isEmpty() || StringUtils.isBlank(query) || maxWindows <= 0 || maxChars <= 0) {
            return List.of();
        }
        // 两字专名只有一个二元组，编号甚至没有汉字。仅对独立的短查询放宽，
        // 长句仍须至少匹配两个不同词，不能靠偶然命中一个常用词召回整段。
        String key = query.strip();
        boolean identifier = IDENTIFIER.matcher(key).matches();
        Pattern exactId = identifier
                ? Pattern.compile("(?<![A-Za-z0-9._-])" + Pattern.quote(key) + "(?![A-Za-z0-9._-])") : null;
        var tokens = identifier ? Set.of(key) : tokens(key);
        boolean exact = identifier || (key.length() == 2 && tokens.contains(key));
        if (tokens.isEmpty()) {
            return List.of();
        }
        Map<String, Integer> frequency = new LinkedHashMap<>();
        Map<Integer, int[]> byChapter = new LinkedHashMap<>();
        for (var entry : scope.entrySet()) {
            // 编号沿用原有整章词频及段内边界检查。
            if (identifier) {
                if (entry.getValue().contains(key)) frequency.merge(key, 1, Integer::sum);
            } else {
                int[] hits = indexes.get(entry.getKey()).matches(tokens, frequency);
                if (hits != null) byChapter.put(entry.getKey(), hits);
            }
        }
        Map<String, Double> weights = new LinkedHashMap<>();
        for (String token : tokens) {
            weights.put(token, Math.log((scope.size() + 1.0) / (frequency.getOrDefault(token, 0) + 1.0)) + 0.5);
        }

        List<Passage> all = new ArrayList<>();
        for (var entry : scope.entrySet()) {
            int chapterNo = entry.getKey();
            int[] hits = byChapter.get(chapterNo);
            if (identifier ? !entry.getValue().contains(key) : hits == null) continue;
            var spans = chapterParagraphs(chapterNo);
            for (int i = 0; i < spans.size(); i++) {
                if (exact && (identifier ? !exactId.matcher(spans.get(i).text()).find() : hits[i] == 0)) continue;
                // 长查询可由不同段共同满足；保留没有命中词的窗口中心以及原始枚举顺序。
                if (!exact && !hasTwoTerms(hits, Math.max(0, i - 2), Math.min(hits.length - 1, i + 2))) continue;
                // 以命中段为中心向两侧扩展邻接段，保留问答双方与条件上下文
                for (int left = Math.max(0, i - 2); left <= i; left++) {
                    for (int right = i; right <= Math.min(spans.size() - 1, i + 2); right++) {
                        int fromP = spans.get(left).number();
                        int toP = spans.get(right).number();
                        int start = spans.get(left).start();
                        int end = spans.get(right).end();
                        int len = end - start;
                        if ((!exact && len < 20) || len > 650) {
                            continue;
                        }
                        if (!exact && !hasTwoTerms(hits, left, right)) continue;
                        String text = entry.getValue().substring(start, end);
                        double score = windowScore(text, exact, weights, indexes.get(chapterNo),
                                left, right, identifier || hits[i] != 0);
                        if (score <= 0) {
                            continue;
                        }
                        if (preferredChapters != null && preferredChapters.contains(chapterNo)) {
                            score += 1.5;
                        }
                        all.add(new Passage(chapterNo, start, end, fromP, toP, text, score));
                    }
                }
            }
        }

        all.sort(Comparator.comparingDouble(Passage::score).reversed()
                .thenComparing(Comparator.comparingInt(Passage::chapterNo).reversed())
                .thenComparingInt(Passage::startOffset));
        List<Passage> chosen = new ArrayList<>();
        int usedChars = 0;
        for (Passage candidate : all) {
            if (chosen.size() >= maxWindows) {
                break;
            }
            if (chosen.stream().anyMatch(existing -> overlapsSameChapter(existing, candidate))) {
                continue;
            }
            // 与已选同章窗口距离很近时合并成连续原文窗口，避免碎片与重复
            Passage adjacent = null;
            for (Passage existing : chosen) {
                if (existing.chapterNo() == candidate.chapterNo()
                        && candidate.paragraphStart() <= existing.paragraphEnd() + 2
                        && candidate.paragraphEnd() >= existing.paragraphStart() - 2) {
                    adjacent = existing;
                    break;
                }
            }
            if (adjacent != null) {
                Passage merged = mergePassages(adjacent, candidate);
                if (merged != null && merged.text() != null) {
                    int idx = chosen.indexOf(adjacent);
                    int delta = merged.text().length() - adjacent.text().length();
                    if (usedChars + delta <= maxChars) {
                        chosen.set(idx, merged);
                        usedChars += delta;
                    }
                }
                continue;
            }
            String labelLen = "【此前正文原文 · 第" + candidate.chapterNo() + "章】\n\n";
            int cost = candidate.text().length() + labelLen.length() + 2;
            if (usedChars + cost > maxChars) {
                continue;
            }
            if (!shown.isEmpty() && shown.contains(EvidenceMatch.normalize(candidate.text()))) {
                continue;
            }
            chosen.add(candidate);
            usedChars += cost;
        }
        chosen.sort(Comparator.comparing(Passage::chapterNo).thenComparingInt(Passage::startOffset));
        return List.copyOf(chosen);
    }

    /** 同章按偏移合并，跨章使用首尾各自的局部段号重新取文。 */
    public Passage mergeOverlapping(Passage a, Passage b) {
        if (a == null || b == null || !a.overlaps(b)) return null;
        if (a.covers(b)) return a;
        if (b.covers(a)) return b;
        Passage first = BY_START.compare(a, b) < 0 ? a : b;
        Passage last = first == a ? b : a;
        if (first.chapterNo() == last.endChapterNo()) return mergePassages(first, last);
        Passage merged = passagesForRange(first.chapterNo(), last.endChapterNo(), first.paragraphStart(), last.paragraphEnd());
        return merged != null && merged.text().length() <= MAX_WINDOW_CHARS ? merged : null;
    }

    private static final Comparator<Passage> BY_START = Comparator.comparingInt(Passage::chapterNo)
            .thenComparingInt(Passage::paragraphStart);
    private static final Comparator<Passage> BY_END = Comparator.comparingInt(Passage::endChapterNo)
            .thenComparingInt(Passage::paragraphEnd);

    /** 起点排序后只需和上一个窗口合并，覆盖与连续交叠共用同一路径。 */
    public List<Passage> deduplicatePassages(List<Passage> passages) {
        List<Passage> result = new ArrayList<>();
        if (passages == null) return result;
        for (Passage candidate : passages.stream().filter(java.util.Objects::nonNull).sorted(BY_START).toList()) {
            // 旧来源可能横跨大半幕，不能让它覆盖同一位置更精确的问答和检索命中。
            if (candidate.chapterNo() != candidate.endChapterNo() && candidate.text().length() > MAX_WINDOW_CHARS) continue;
            int index = result.size() - 1;
            if (index < 0 || !result.get(index).overlaps(candidate)) {
                result.add(candidate);
                continue;
            }
            Passage kept = result.get(index);
            Passage merged = mergeOverlapping(kept, candidate);
            if (merged != null) {
                result.set(index, merged);
            } else if (candidate.score() > kept.score()) {
                result.set(index, candidate);
            }
        }
        return result;
    }

    private Passage mergePassages(Passage a, Passage b) {
        if (a.chapterNo() != b.chapterNo() || a.chapterNo() != a.endChapterNo() || b.chapterNo() != b.endChapterNo()) {
            return null;
        }
        String content = chapters.get(a.chapterNo());
        if (content == null) {
            return null;
        }
        int start = Math.min(a.startOffset(), b.startOffset());
        int end = Math.max(a.endOffset(), b.endOffset());
        if (end - start > MAX_WINDOW_CHARS) {
            return null;
        }
        return new Passage(a.chapterNo(), start, end,
                Math.min(a.paragraphStart(), b.paragraphStart()),
                Math.max(a.paragraphEnd(), b.paragraphEnd()),
                content.substring(start, end), Math.max(a.score(), b.score()));
    }

    private static boolean overlapsSameChapter(Passage a, Passage b) {
        return a.chapterNo() == b.chapterNo() && a.startOffset() < b.endOffset() && b.startOffset() < a.endOffset();
    }

    private static boolean hasTwoTerms(int[] hits, int left, int right) {
        int first = 0;
        for (int i = left; i <= right; i++) {
            if (hits[i] == 0) continue;
            if (hits[i] < 0 || first != 0 && first != hits[i]) return true;
            first = hits[i];
        }
        return false;
    }

    private static double windowScore(String text, boolean exact, Map<String, Double> weights,
                                      ParagraphIndex index, int left, int right, boolean anchorHasToken) {
        int distinct = 0;
        double score = 0;
        for (var entry : weights.entrySet()) {
            String token = entry.getKey();
            if (!text.contains(token)) {
                continue;
            }
            distinct++;
            boolean spoken = false;
            for (int p = left; p <= right && !spoken; p++) spoken = index.speech()[p].contains(token);
            score += entry.getValue() * (spoken ? 1.8 : 1.0);
        }
        if (distinct < (exact ? 1 : 2)) {
            return 0;
        }
        // 条件、数量、否定与答复词帮助完整呈现交易/承诺条款；完整问答比孤立半句优先
        int markers = 0;
        for (int p = left; p <= right && markers < 8; p++) markers += index.markers()[p];
        score += Math.min(markers, 8) * 0.15;
        if (!anchorHasToken) {
            score -= 1.0;
        }
        if (left < right) {
            score += 0.2;
        }
        return score;
    }

    /** 按已知出处段号区间直取原文（用于进展/事实来源定位回取）。 */
    public Passage passagesForParagraphs(int chapterNo, int paragraphStart, int paragraphEnd) {
        String content = chapters.get(chapterNo);
        if (content == null) {
            return null;
        }
        var spans = chapterParagraphs(chapterNo);
        if (paragraphStart < 1 || paragraphEnd < paragraphStart || paragraphEnd > spans.size()) {
            return null;
        }
        int start = spans.get(paragraphStart - 1).start();
        int end = spans.get(paragraphEnd - 1).end();
        return new Passage(chapterNo, start, end, paragraphStart, paragraphEnd,
                content.substring(start, end), 1.0);
    }

    /** 按跨章位置取原文；首尾段号分别相对所在章，中间章完整保留。 */
    public Passage passagesForRange(int chapterNo, Integer endChapterNo, int paragraphStart, int paragraphEnd) {
        return passagesForRange(chapterNo, endChapterNo, paragraphStart, paragraphEnd, Integer.MAX_VALUE);
    }

    private Passage passagesForRange(int chapterNo, Integer endChapterNo, int paragraphStart, int paragraphEnd,
                                     int maxChars) {
        int endNo = endChapterNo == null ? chapterNo : endChapterNo;
        if (endNo <= chapterNo) {
            Passage direct = passagesForParagraphs(chapterNo, paragraphStart, paragraphEnd);
            if (direct == null || direct.text().length() > maxChars) {
                return null;
            }
            return new Passage(chapterNo, direct.startOffset(), direct.endOffset(),
                    direct.paragraphStart(), direct.paragraphEnd(), direct.text(), 5.0, chapterNo);
        }
        StringBuilder text = new StringBuilder();
        int fromOffset = 0;
        int toOffset = 0;
        for (int no = chapterNo; no <= endNo; no++) {
            String content = chapters.get(no);
            if (content == null) {
                return null;
            }
            var spans = chapterParagraphs(no);
            int first = no == chapterNo ? paragraphStart : 1;
            int last = no == endNo ? paragraphEnd : spans.size();
            if (first < 1 || last < first || last > spans.size()) {
                return null;
            }
            int left = spans.get(first - 1).start();
            int right = spans.get(last - 1).end();
            if (no == chapterNo) {
                fromOffset = left;
            }
            toOffset = right;
            if (!text.isEmpty()) {
                text.append(CHAPTER_SEPARATOR);
            }
            if (right - left > maxChars - text.length()) return null;
            text.append(content, left, right);
        }
        return new Passage(chapterNo, fromOffset, toOffset, paragraphStart, paragraphEnd,
                text.toString(), 5.0, endNo);
    }

    /** 优先按位置取完整问答。过宽的范围只尝试短引文，其余交给原稿检索。 */
    public Passage sourceWindow(int chapter, Integer endChapter, Integer start, Integer end, String evidence) {
        if (start != null && end != null) {
            Passage positioned = passagesForRange(chapter, endChapter, start, end, MAX_WINDOW_CHARS);
            if (positioned != null) return positioned;
        }
        if (StringUtils.isBlank(evidence) || evidence.length() > MAX_WINDOW_CHARS) return null;
        Passage direct = directByEvidence(chapter, evidence);
        return direct != null && direct.text().length() <= MAX_WINDOW_CHARS ? direct : null;
    }

    /** 按正文逐字引文定位所在段并带出相邻问答上下文。 */
    public Passage directByEvidence(int chapterNo, String evidence) {
        String content = chapters.get(chapterNo);
        if (content == null || StringUtils.isBlank(evidence)) {
            return null;
        }
        int at = content.indexOf(evidence);
        if (at < 0) {
            return null;
        }
        int endAt = at + evidence.length();
        var spans = chapterParagraphs(chapterNo);
        int pStart = -1;
        int pEnd = -1;
        for (MiniArcSplitter.ParagraphSpan span : spans) {
            if (pStart < 0 && span.end() > at) {
                pStart = span.number();
            }
            if (span.start() < endAt) {
                pEnd = span.number();
            }
        }
        if (pStart < 0 || pEnd < pStart) {
            return null;
        }
        // 带上紧邻的对白回应或问句引导段，避免只截到单方短句
        int left = Math.max(1, pStart - 1);
        int right = Math.min(spans.size(), pEnd + 1);
        if (left < pStart && !SPEECH.matcher(spans.get(left - 1).text()).find()
                && !spans.get(left - 1).text().endsWith("：")) {
            left = pStart;
        }
        if (right > pEnd && !SPEECH.matcher(spans.get(right - 1).text()).find()) {
            right = pEnd;
        }
        int start = spans.get(left - 1).start();
        int end = spans.get(right - 1).end();
        if (end - start > 800) {
            start = spans.get(pStart - 1).start();
            end = spans.get(pEnd - 1).end();
            left = pStart;
            right = pEnd;
        }
        return new Passage(chapterNo, start, end, left, right, content.substring(start, end), 5.0);
    }

    public static Set<String> tokens(String query) {
        Set<String> tokens = new LinkedHashSet<>();
        Matcher matcher = HAN_SEQUENCE.matcher(StringUtils.defaultString(query));
        while (matcher.find()) {
            String seq = matcher.group();
            for (int i = 0; i + 1 < seq.length(); i++) {
                String bigram = seq.substring(i, i + 2);
                if (!STOP_TOKENS.contains(bigram)) {
                    tokens.add(bigram);
                }
            }
        }
        return tokens;
    }

}
