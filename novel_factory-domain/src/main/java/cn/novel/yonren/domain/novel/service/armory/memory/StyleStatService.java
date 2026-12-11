package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StyleStatEntity;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.quality.ChapterBoundaryPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.DialogueRatioPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.RepetitionWatchlistCatalog;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 风格统计服务：跨章逐字/近重复句查重、疲劳词与意象计数、文风指纹与章内重复句机械检测。
 */
@Slf4j
@Service
public class StyleStatService {

    public static final int MIN_SENTENCE_LENGTH = 10;
    public static final int MAX_USED_SENTENCES = 300;
    public static final int MAX_REPEATED_SENTENCES = 20;
    private static final int RENDER_REPEATED_COUNT = 10;
    public static final int FATIGUE_THRESHOLD = 5;
    public static final int IMAGERY_THRESHOLD = 4;
    private static final int MAX_RENDER_IMAGERY = 6;
    public static final int MIN_DIALOGUE_LINE_LENGTH = 8;
    public static final int MAX_USED_DIALOGUE_LINES = 400;
    private static final double NEAR_DUPLICATE_JACCARD = 0.70;
    private static final int NEAR_DUPLICATE_NGRAM = 3;

    private static final Pattern SENTENCE_SPLIT = Pattern.compile("[。！？…\\n]+");

    private static final List<String> FATIGUE_WORDS =
            cn.novel.yonren.domain.novel.service.armory.quality.FatiguePatternCatalog.get().all();

    public static final int FINGERPRINT_MIN_LENGTH = 18;
    public static final int FINGERPRINT_MAX_LENGTH = 60;
    public static final int FINGERPRINT_PER_CHAPTER = 2;
    public static final int MAX_FINGERPRINTS = 50;
    public static final int MAX_BOUNDARY_WINDOW = 6;

    public StyleStatEntity empty() {
        return StyleStatEntity.builder()
                .usedSentences(new ArrayList<>())
                .repeatedSentences(new ArrayList<>())
                .fatigueWords(new LinkedHashMap<>())
                .usedDialogueLines(new ArrayList<>())
                .imageryWords(new LinkedHashMap<>())
                .recentOpenings(new ArrayList<>())
                .recentClosings(new ArrayList<>())
                .boundaryWindow(new ArrayList<>())
                .build();
    }

    public void merge(StyleStatEntity stat, String content) {
        merge(stat, 0, null, content, null);
    }

    public void merge(StyleStatEntity stat, String content, String genreCode) {
        merge(stat, 0, null, content, genreCode);
    }

    /** 合并本章正文的风格统计，并在 chapterNo > 0 时按章号与正文哈希更新首尾查重窗口。 */
    public void merge(StyleStatEntity stat, int chapterNo, String manuscriptHash, String content, String genreCode) {
        if (stat == null || StringUtils.isBlank(content)) {
            return;
        }
        String normalized = content.replace("\\n", "\n");

        List<String> usedSentences = stat.getUsedSentences();
        List<String> repeatedSentences = stat.getRepeatedSentences();
        Set<String> usedExact = new HashSet<>(Math.max(16, usedSentences.size() * 2));
        Set<String> repeatedSet = new HashSet<>(Math.max(16, repeatedSentences.size() * 2));
        List<long[]> usedGrams = new ArrayList<>(usedSentences.size());
        List<Integer> usedLengths = new ArrayList<>(usedSentences.size());
        for (String used : usedSentences) {
            if (used == null) continue;
            usedExact.add(used);
            usedGrams.add(sortedUniqueTrigrams(used));
            usedLengths.add(used.length());
        }
        repeatedSet.addAll(repeatedSentences);

        for (String raw : splitSentences(normalized)) {
            String sentence = raw.trim();
            if (sentence.length() < MIN_SENTENCE_LENGTH) {
                continue;
            }
            long[] candGrams = null;
            boolean repeat = usedExact.contains(sentence);
            if (!repeat) {
                candGrams = sortedUniqueTrigrams(sentence);
                int candLen = sentence.length();
                for (int i = 0; i < usedGrams.size(); i++) {
                    int usedLen = usedLengths.get(i);
                    int maxLen = Math.max(candLen, usedLen);
                    int minLen = Math.min(candLen, usedLen);
                    if (minLen >= MIN_SENTENCE_LENGTH && maxLen <= minLen * 2
                            && isNearDuplicate(usedGrams.get(i), candGrams)) {
                        repeat = true;
                        break;
                    }
                }
            }
            if (repeat) {
                if (repeatedSet.add(sentence)) {
                    repeatedSentences.add(sentence);
                    if (repeatedSentences.size() > MAX_REPEATED_SENTENCES) {
                        String evicted = repeatedSentences.remove(0);
                        repeatedSet.remove(evicted);
                    }
                }
            } else {
                usedSentences.add(sentence);
                usedExact.add(sentence);
                usedGrams.add(candGrams);
                usedLengths.add(sentence.length());
                if (usedSentences.size() > MAX_USED_SENTENCES) {
                    String evicted = usedSentences.remove(0);
                    usedExact.remove(evicted);
                    usedGrams.remove(0);
                    usedLengths.remove(0);
                }
            }
        }

        if (stat.getUsedDialogueLines() == null) {
            stat.setUsedDialogueLines(new ArrayList<>());
        }
        List<String> usedDialogues = stat.getUsedDialogueLines();
        Set<String> dialogueSet = new HashSet<>(Math.max(16, usedDialogues.size() * 2));
        dialogueSet.addAll(usedDialogues);
        for (String utterance : DialogueRatioPolicy.utterances(normalized)) {
            String line = stripAsciiWhitespace(utterance);
            if (line.length() < MIN_DIALOGUE_LINE_LENGTH) {
                continue;
            }
            if (dialogueSet.add(line)) {
                usedDialogues.add(line);
                if (usedDialogues.size() > MAX_USED_DIALOGUE_LINES) {
                    String evicted = usedDialogues.remove(0);
                    dialogueSet.remove(evicted);
                }
            }
        }

        for (String word : FATIGUE_WORDS) {
            int count = countOccurrences(normalized, word);
            if (count > 0) {
                stat.getFatigueWords().merge(word, count, Integer::sum);
            }
        }
        mergeImagery(stat, normalized, genreCode);
        mergeBoundaryExcerpts(stat, chapterNo, manuscriptHash, normalized);
    }

    private void mergeBoundaryExcerpts(StyleStatEntity stat, int chapterNo, String manuscriptHash, String normalized) {
        String opening = ChapterBoundaryPolicy.extractOpeningExcerpt(normalized);
        String closing = ChapterBoundaryPolicy.extractClosingExcerpt(normalized);
        if (chapterNo > 0) {
            if (stat.getBoundaryWindow() == null) {
                stat.setBoundaryWindow(new ArrayList<>());
            }
            List<StyleStatEntity.BoundaryEntry> window = stat.getBoundaryWindow();
            window.removeIf(e -> e == null || Objects.equals(e.getChapterNo(), chapterNo));
            if (StringUtils.isNotBlank(opening) || StringUtils.isNotBlank(closing)) {
                window.add(StyleStatEntity.BoundaryEntry.builder()
                        .chapterNo(chapterNo)
                        .manuscriptHash(manuscriptHash)
                        .opening(opening)
                        .closing(closing)
                        .build());
            }
            window.sort(Comparator.comparingInt(e -> e.getChapterNo() == null ? 0 : e.getChapterNo()));
            while (window.size() > MAX_BOUNDARY_WINDOW) {
                window.remove(0);
            }
            syncLegacyBoundaryLists(stat);
            return;
        }
        if (StringUtils.isNotBlank(opening)) {
            if (stat.getRecentOpenings() == null) {
                stat.setRecentOpenings(new ArrayList<>());
            }
            stat.getRecentOpenings().add(opening);
            while (stat.getRecentOpenings().size() > MAX_BOUNDARY_WINDOW) {
                stat.getRecentOpenings().remove(0);
            }
        }
        if (StringUtils.isNotBlank(closing)) {
            if (stat.getRecentClosings() == null) {
                stat.setRecentClosings(new ArrayList<>());
            }
            stat.getRecentClosings().add(closing);
            while (stat.getRecentClosings().size() > MAX_BOUNDARY_WINDOW) {
                stat.getRecentClosings().remove(0);
            }
        }
    }

    /**
     * 按章号与正式稿哈希校验首尾查重窗口；缺失或过期时从近章正式稿确定性重建。
     *
     * @return true 表示内存中的窗口发生了重建或清理（调用方可据此回写磁盘）
     */
    public static boolean syncBoundaryWindow(StyleStatEntity stat,
                                             IStoryRepository repository,
                                             Path storyDir,
                                             List<ChapterSummaryEntity> history,
                                             Integer beforeChapterNo) {
        if (stat == null || repository == null || storyDir == null) {
            return false;
        }
        List<Integer> targetChapters = resolveTargetWindowChapters(repository, storyDir, history, beforeChapterNo);
        if (targetChapters.isEmpty()) {
            if (stat.getBoundaryWindow() != null && !stat.getBoundaryWindow().isEmpty()) {
                stat.setBoundaryWindow(new ArrayList<>());
                syncLegacyBoundaryLists(stat);
                return true;
            }
            return false;
        }

        List<StyleStatEntity.BoundaryEntry> rebuilt = new ArrayList<>(targetChapters.size());
        for (Integer chapterNo : targetChapters) {
            ChapterContentEntity chapter;
            try {
                chapter = repository.readChapter(storyDir, chapterNo);
            } catch (Exception e) {
                log.warn("核验首尾窗口读取第 {} 章正式稿失败，跳过窗口重建：{}", chapterNo, e.getMessage());
                return false;
            }
            if (chapter == null || StringUtils.isBlank(chapter.getContent())) {
                continue;
            }
            ChapterManuscript manuscript = ChapterManuscript.of(chapter);
            String opening = ChapterBoundaryPolicy.extractOpeningExcerpt(manuscript.content());
            String closing = ChapterBoundaryPolicy.extractClosingExcerpt(manuscript.content());
            if (StringUtils.isBlank(opening) && StringUtils.isBlank(closing)) {
                continue;
            }
            rebuilt.add(StyleStatEntity.BoundaryEntry.builder()
                    .chapterNo(chapterNo)
                    .manuscriptHash(manuscript.hash())
                    .opening(opening)
                    .closing(closing)
                    .build());
        }

        // 若目标章节均无法读出正式正文（如部分 mock 测试环境），保留内存既有夹具不误清空
        if (rebuilt.isEmpty()) {
            return false;
        }

        if (matchesWindow(stat.getBoundaryWindow(), rebuilt)) {
            syncLegacyBoundaryLists(stat);
            return false;
        }

        stat.setBoundaryWindow(rebuilt);
        syncLegacyBoundaryLists(stat);
        log.info("首尾查重窗口已按近 {} 章正式稿校准（章号={}）",
                rebuilt.size(), rebuilt.stream().map(StyleStatEntity.BoundaryEntry::getChapterNo).toList());
        return true;
    }

    private static List<Integer> resolveTargetWindowChapters(IStoryRepository repository,
                                                             Path storyDir,
                                                             List<ChapterSummaryEntity> history,
                                                             Integer beforeChapterNo) {
        List<Integer> candidates = new ArrayList<>();
        if (history != null && !history.isEmpty()) {
            Set<Integer> seen = new LinkedHashSet<>();
            history.stream()
                    .filter(Objects::nonNull)
                    .map(ChapterSummaryEntity::getChapterNo)
                    .filter(no -> no != null && no > 0)
                    .filter(no -> beforeChapterNo == null || no < beforeChapterNo)
                    .sorted()
                    .forEach(no -> {
                        if (seen.add(no)) {
                            candidates.add(no);
                        }
                    });
        }
        if (candidates.isEmpty()) {
            try {
                List<Integer> diskNos = repository.readChapterNumbers(storyDir);
                if (diskNos != null) {
                    diskNos.stream()
                            .filter(no -> no != null && no > 0)
                            .filter(no -> beforeChapterNo == null || no < beforeChapterNo)
                            .sorted()
                            .distinct()
                            .forEach(candidates::add);
                }
            } catch (Exception e) {
                log.warn("读取章节号清单失败，跳过首尾窗口校验：{}", e.getMessage());
                return List.of();
            }
        }
        if (candidates.size() <= MAX_BOUNDARY_WINDOW) {
            return candidates;
        }
        return new ArrayList<>(candidates.subList(candidates.size() - MAX_BOUNDARY_WINDOW, candidates.size()));
    }

    private static boolean matchesWindow(List<StyleStatEntity.BoundaryEntry> cached,
                                         List<StyleStatEntity.BoundaryEntry> expected) {
        if (cached == null || cached.size() != expected.size()) {
            return false;
        }
        for (int i = 0; i < expected.size(); i++) {
            StyleStatEntity.BoundaryEntry c = cached.get(i);
            StyleStatEntity.BoundaryEntry e = expected.get(i);
            if (c == null || !Objects.equals(c.getChapterNo(), e.getChapterNo())
                    || StringUtils.isBlank(c.getManuscriptHash())
                    || !Objects.equals(c.getManuscriptHash(), e.getManuscriptHash())
                    || StringUtils.isBlank(c.getOpening())
                    || StringUtils.isBlank(c.getClosing())) {
                return false;
            }
        }
        return true;
    }

    private static void syncLegacyBoundaryLists(StyleStatEntity stat) {
        List<StyleStatEntity.BoundaryEntry> window = stat.getBoundaryWindow();
        if (window == null) {
            return;
        }
        List<String> openings = new ArrayList<>(window.size());
        List<String> closings = new ArrayList<>(window.size());
        for (StyleStatEntity.BoundaryEntry entry : window) {
            if (entry == null) {
                continue;
            }
            if (StringUtils.isNotBlank(entry.getOpening())) {
                openings.add(entry.getOpening());
            }
            if (StringUtils.isNotBlank(entry.getClosing())) {
                closings.add(entry.getClosing());
            }
        }
        stat.setRecentOpenings(openings);
        stat.setRecentClosings(closings);
    }

    /** 渲染最近 2 章的章首/章尾摘要，供写手在开尾段避开同构套路（无数据时返回空串）。 */
    public String renderBoundaryAvoidance(StyleStatEntity stat) {
        if (stat == null) {
            return "";
        }
        List<StyleStatEntity.BoundaryEntry> window = stat.getBoundaryWindow();
        if (window != null && !window.isEmpty()) {
            StringBuilder sb = new StringBuilder("【近章首尾避让·禁写同构】以下最近章节的起手与收束方式已用过，本章必须换用不同切入视角/动作/对白或事件落点：");
            int from = Math.max(0, window.size() - 2);
            boolean appended = false;
            for (int i = from; i < window.size(); i++) {
                StyleStatEntity.BoundaryEntry entry = window.get(i);
                if (entry == null) {
                    continue;
                }
                String tag = entry.getChapterNo() == null ? "" : "（第" + entry.getChapterNo() + "章）";
                if (StringUtils.isNotBlank(entry.getOpening())) {
                    String snippet = entry.getOpening().replaceAll("\\s+", " ").trim();
                    sb.append("\n- 近期章首").append(tag).append("：").append(StringUtils.left(snippet, 48));
                    appended = true;
                }
                if (StringUtils.isNotBlank(entry.getClosing())) {
                    String snippet = entry.getClosing().replaceAll("\\s+", " ").trim();
                    String tail = snippet.length() <= 48 ? snippet : snippet.substring(snippet.length() - 48);
                    sb.append("\n- 近期章尾").append(tag).append("：").append(tail);
                    appended = true;
                }
            }
            return appended ? sb.toString() : "";
        }
        List<String> openings = stat.getRecentOpenings();
        List<String> closings = stat.getRecentClosings();
        boolean hasOpen = openings != null && !openings.isEmpty();
        boolean hasClose = closings != null && !closings.isEmpty();
        if (!hasOpen && !hasClose) {
            return "";
        }
        StringBuilder sb = new StringBuilder("【近章首尾避让·禁写同构】以下最近章节的起手与收束方式已用过，本章必须换用不同切入视角/动作/对白或事件落点：");
        if (hasOpen) {
            int from = Math.max(0, openings.size() - 2);
            for (int i = from; i < openings.size(); i++) {
                String snippet = openings.get(i).replaceAll("\\s+", " ").trim();
                sb.append("\n- 近期章首：").append(StringUtils.left(snippet, 48));
            }
        }
        if (hasClose) {
            int from = Math.max(0, closings.size() - 2);
            for (int i = from; i < closings.size(); i++) {
                String snippet = closings.get(i).replaceAll("\\s+", " ").trim();
                String tail = snippet.length() <= 48 ? snippet : snippet.substring(snippet.length() - 48);
                sb.append("\n- 近期章尾：").append(tail);
            }
        }
        return sb.toString();
    }

    private void mergeImagery(StyleStatEntity stat, String normalized, String genreCode) {
        List<String> phrases = RepetitionWatchlistCatalog.get().forGenre(genreCode);
        if (phrases.isEmpty()) {
            return;
        }
        if (stat.getImageryWords() == null) {
            stat.setImageryWords(new LinkedHashMap<>());
        }
        for (String phrase : phrases) {
            int count = countOccurrences(normalized, phrase);
            if (count > 0) {
                stat.getImageryWords().merge(phrase, count, Integer::sum);
            }
        }
    }

    /** 本章对白中与早期章节去空白后逐字相同的句子。 */
    public List<String> crossChapterDialogueRepeats(StyleStatEntity stat, String content) {
        if (stat == null || StringUtils.isBlank(content) || stat.getUsedDialogueLines() == null
                || stat.getUsedDialogueLines().isEmpty()) {
            return List.of();
        }
        Set<String> usedSet = new HashSet<>(stat.getUsedDialogueLines());
        Set<String> repeatSet = new LinkedHashSet<>();
        for (String utterance : DialogueRatioPolicy.utterances(content)) {
            String line = stripAsciiWhitespace(utterance);
            if (line.length() < MIN_DIALOGUE_LINE_LENGTH || !usedSet.contains(line)) {
                continue;
            }
            repeatSet.add(line);
        }
        return repeatSet.isEmpty() ? List.of() : new ArrayList<>(repeatSet);
    }

    static boolean isNearDuplicate(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        int maxLen = Math.max(a.length(), b.length());
        int minLen = Math.min(a.length(), b.length());
        if (minLen < MIN_SENTENCE_LENGTH || maxLen > minLen * 2) {
            return false;
        }
        return isNearDuplicate(sortedUniqueTrigrams(a), sortedUniqueTrigrams(b));
    }

    /** 将 3-gram 编码为排序去重 long[]，消除 Jaccard 比对中的 HashSet 风暴。 */
    private static long[] sortedUniqueTrigrams(String text) {
        int len = text.length();
        if (len < NEAR_DUPLICATE_NGRAM) {
            return new long[0];
        }
        int n = len - NEAR_DUPLICATE_NGRAM + 1;
        long[] grams = new long[n];
        for (int i = 0; i < n; i++) {
            grams[i] = ((long) text.charAt(i) << 32)
                    | ((long) text.charAt(i + 1) << 16)
                    | (long) text.charAt(i + 2);
        }
        Arrays.sort(grams);
        int unique = 1;
        for (int i = 1; i < n; i++) {
            if (grams[i] != grams[unique - 1]) {
                grams[unique++] = grams[i];
            }
        }
        return unique == n ? grams : Arrays.copyOf(grams, unique);
    }

    private static boolean isNearDuplicate(long[] ga, long[] gb) {
        int la = ga.length;
        int lb = gb.length;
        if (la == 0 || lb == 0) {
            return false;
        }
        int minSize = Math.min(la, lb);
        int maxSize = Math.max(la, lb);
        if ((double) minSize / maxSize < NEAR_DUPLICATE_JACCARD) {
            return false;
        }
        int i = 0;
        int j = 0;
        int intersection = 0;
        while (i < la && j < lb) {
            long va = ga[i];
            long vb = gb[j];
            if (va == vb) {
                intersection++;
                i++;
                j++;
            } else if (va < vb) {
                i++;
            } else {
                j++;
            }
        }
        int union = la + lb - intersection;
        return union > 0 && (double) intersection / union >= NEAR_DUPLICATE_JACCARD;
    }

    public String renderWarning(StyleStatEntity stat) {
        if (stat == null) {
            return "";
        }
        List<String> overused = stat.getFatigueWords().entrySet().stream()
                .filter(e -> e.getValue() >= FATIGUE_THRESHOLD)
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .map(e -> e.getKey() + "(" + e.getValue() + "次)")
                .collect(Collectors.toList());
        if (stat.getRepeatedSentences().isEmpty() && overused.isEmpty()) {
            return "";
        }

        StringBuilder sb = new StringBuilder("==== 以下为风格警示，本章必须遵守 ====\n");
        if (!stat.getRepeatedSentences().isEmpty()) {
            sb.append("【跨章重复句】以下句子已在早期章节出现过，或与早期句子高度相似（仅改一两个字也算），"
                    + "同类句式严禁再次使用——换一个切入角度或落笔对象，而不是换个词重说一遍：\n");
            List<String> recent = stat.getRepeatedSentences();
            recent.stream()
                    .skip(Math.max(0, recent.size() - RENDER_REPEATED_COUNT))
                    .forEach(s -> sb.append("- ").append(s).append("\n"));
        }
        if (!overused.isEmpty()) {
            sb.append("【疲劳词超频】以下词全篇已超频，本章禁用或至多出现一次：")
                    .append(String.join("、", overused)).append("\n");
        }
        return sb.toString();
    }

    public String renderReviseFatigueBlacklist(StyleStatEntity stat) {
        StringBuilder sb = new StringBuilder("【疲劳词禁新增名单】修订稿严禁新增或推高以下词的全书累计次数（跨章累计达到")
                .append(FATIGUE_THRESHOLD).append("次即进入全书风格警示，代价由后续每一章承担）：");
        for (String word : FATIGUE_WORDS) {
            sb.append("、").append(word);
        }
        sb.append("\n注意：即便原稿某词未超频，修订稿也绝不能在全书累计上再推高它。");
        List<String> nearLimit = nearLimitWords(stat);
        if (!nearLimit.isEmpty()) {
            sb.append("\n【已逼近阈值的词】").append(String.join("、", nearLimit)).append("——修订中绝对禁止再出现");
        }
        return sb.toString();
    }

    public String renderContentFatigueBlacklist(StyleStatEntity stat) {
        List<String> focusWords = new ArrayList<>();
        if (stat != null && stat.getFatigueWords() != null && !stat.getFatigueWords().isEmpty()) {
            stat.getFatigueWords().entrySet().stream()
                    .filter(e -> e.getValue() != null && e.getValue() > 0)
                    .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                    .limit(8)
                    .map(Map.Entry::getKey)
                    .forEach(focusWords::add);
        }
        StringBuilder sb = new StringBuilder("【表达新鲜度提醒】叙述中少用刻板情绪副词、泛滥的眼神/喉结套话；保持动词与对话自然变化。");
        if (!focusWords.isEmpty()) {
            sb.append("本书近期需重点避开的熟词：").append(String.join("、", focusWords)).append("。");
        }
        List<String> nearLimit = nearLimitWords(stat);
        if (!nearLimit.isEmpty()) {
            sb.append("\n【已逼近阈值的词】").append(String.join("、", nearLimit)).append("——本章绝对禁止再出现");
        }
        return sb.toString();
    }

    private List<String> nearLimitWords(StyleStatEntity stat) {
        if (stat == null || stat.getFatigueWords() == null) {
            return List.of();
        }
        return FATIGUE_WORDS.stream()
                .filter(w -> stat.getFatigueWords().containsKey(w))
                .filter(w -> stat.getFatigueWords().get(w) >= FATIGUE_THRESHOLD - 1)
                .map(w -> w + "（全书已累计" + stat.getFatigueWords().get(w) + "次）")
                .collect(Collectors.toList());
    }

    public String renderImageryWarning(StyleStatEntity stat) {
        List<String> overused = overusedImagery(stat);
        if (overused.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder("【重复意象警示】以下意象在全书已反复出现，");
        sb.append("本章**不得再用它们承担强行抒情或回忆锚点功能**：");
        sb.append(String.join("、", overused));
        sb.append("\n替换方向：换成**别的具体载体**——一件当时在场的普通物件、一句没说完的话、");
        sb.append("一个具体的人或一次没赴的约；关键是让读者感到「这一次不一样」，");
        sb.append("而不是又一次用同一个符号提醒他们旧事。同一意象若要再次出现，至少间隔 20 章以上，");
        sb.append("且必须承担与上次**不同**的叙事功能。");
        return sb.toString();
    }

    private List<String> overusedImagery(StyleStatEntity stat) {
        if (stat == null || stat.getImageryWords() == null || stat.getImageryWords().isEmpty()) {
            return List.of();
        }
        return stat.getImageryWords().entrySet().stream()
                .filter(e -> e.getValue() != null && e.getValue() >= IMAGERY_THRESHOLD)
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(MAX_RENDER_IMAGERY)
                .map(e -> e.getKey() + "（全书已出现" + e.getValue() + "次）")
                .collect(Collectors.toList());
    }

    public List<String> extractFingerprints(String content) {
        if (StringUtils.isBlank(content)) {
            return List.of();
        }
        String normalized = content.replace("\\n", "\n");
        List<String> candidates = new ArrayList<>();
        for (String raw : splitSentences(normalized)) {
            String sentence = raw.trim();
            if (sentence.length() < FINGERPRINT_MIN_LENGTH || sentence.length() > FINGERPRINT_MAX_LENGTH) {
                continue;
            }
            if (containsFatigueWord(sentence)) {
                continue;
            }
            candidates.add(sentence);
        }
        candidates.sort(Comparator
                .comparingInt((String s) -> containsDigit(s) ? 1 : 0)
                .thenComparingInt(s -> Math.abs(s.length() - 30)));
        return candidates.stream().limit(FINGERPRINT_PER_CHAPTER).collect(Collectors.toList());
    }

    public void mergeFingerprints(List<String> fingerprints, List<String> additions) {
        if (fingerprints == null || additions == null || additions.isEmpty()) {
            return;
        }
        for (String sentence : additions) {
            if (StringUtils.isNotBlank(sentence) && !fingerprints.contains(sentence)) {
                fingerprints.add(sentence);
            }
        }
        while (fingerprints.size() > MAX_FINGERPRINTS) {
            fingerprints.remove(0);
        }
    }

    public String renderFingerprints(List<String> fingerprints) {
        if (fingerprints == null || fingerprints.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("==== 以下为本书已建立的文风基准 ====\n");
        sb.append("以下句子出自本书已定稿章节，代表本书确立的信息密度与句式节奏。")
                .append("写作时对齐其密度与节奏，但严禁逐字复用其中任何一句（跨章重复句查重会命中）：\n");
        for (String sentence : fingerprints) {
            sb.append("- ").append(sentence).append("\n");
        }
        return sb.toString();
    }

    private boolean containsFatigueWord(String sentence) {
        for (String word : FATIGUE_WORDS) {
            if (sentence.contains(word)) {
                return true;
            }
        }
        return false;
    }

    private boolean containsDigit(String sentence) {
        for (int i = 0; i < sentence.length(); i++) {
            if (Character.isDigit(sentence.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /** 章内长句去空白后精确重复检测（BLOCKING）。 */
    public static List<String> intraChapterDuplicateSentences(String content) {
        if (StringUtils.isBlank(content)) {
            return List.of();
        }
        String normalized = content.replace("\\n", "\n");
        Set<String> seen = new HashSet<>();
        Set<String> reported = new LinkedHashSet<>();
        for (String raw : SENTENCE_SPLIT.split(normalized)) {
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String key = stripAsciiWhitespace(trimmed);
            if (key.length() < MIN_SENTENCE_LENGTH) {
                continue;
            }
            if (!seen.add(key)) {
                reported.add(trimmed);
            }
        }
        return reported.isEmpty() ? List.of() : new ArrayList<>(reported);
    }

    private List<String> splitSentences(String text) {
        String[] parts = SENTENCE_SPLIT.split(text);
        List<String> result = new ArrayList<>(parts.length);
        for (String part : parts) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    private static String stripAsciiWhitespace(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        int len = text.length();
        StringBuilder sb = null;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == '\u000B') {
                if (sb == null) {
                    sb = new StringBuilder(len - 1);
                    sb.append(text, 0, i);
                }
            } else if (sb != null) {
                sb.append(c);
            }
        }
        return sb == null ? text : sb.toString();
    }

    private int countOccurrences(String text, String word) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(word, idx)) >= 0) {
            count++;
            idx += word.length();
        }
        return count;
    }
}
