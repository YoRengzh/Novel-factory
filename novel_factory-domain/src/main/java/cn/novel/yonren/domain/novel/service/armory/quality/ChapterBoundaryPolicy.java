package cn.novel.yonren.domain.novel.service.armory.quality;

import cn.novel.yonren.domain.novel.model.entity.ChapterIssueEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StyleStatEntity;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ContinuityMode;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.OpeningMove;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock;
import cn.novel.yonren.domain.novel.service.armory.plan.ContinuityRhythmPolicy;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 正文首尾衔接与边界防同构机械验收（纯代码确定性校验，全题材通用）。
 *
 * <p>补齐正文全局 3-gram 查重对“章首固定环境起手、章尾固定余韵收尾、IMMEDIATE 章硬插次日重启”
 * 的检测盲区，可直接作为 {@link QualityGate} 的机械门禁驱动修订或回灌规划层。
 */
public final class ChapterBoundaryPolicy {

    public static final int EXCERPT_OPENING_CHARS = 160;
    public static final int EXCERPT_CLOSING_CHARS = 180;

    private static final int MIN_NGRAM_NORM_CHARS = 18;
    private static final double BOUNDARY_JACCARD_COMBINED = 0.18;
    private static final int BOUNDARY_OVERLAP_THRESHOLD = 6;
    private static final double BOUNDARY_JACCARD_STRICT = 0.30;

    private static final Pattern TITLE_LINE = Pattern.compile("^第\\d+章(?:\\s+.*)?$");
    private static final Pattern QUOTE_SPAN = Pattern.compile(
            "“[^”\\r\\n]*”|「[^」\\r\\n]*」|『[^』\\r\\n]*』|\"[^\"\\r\\n]*\"");
    private static final Pattern ANY_QUOTE_CHAR = Pattern.compile("[“”「」『』\"]");
    private static final Pattern NON_HAN_OR_ALNUM = Pattern.compile("[^\\p{IsHan}A-Za-z]");
    private static final Pattern IMMEDIATE_SKIP_RESTART = Pattern.compile(
            "次日|第二天|翌日|转天|隔日|天刚亮|天亮了|清晨的雾|晨光透过|晨雾还没散|一夜过去|睡到天亮|天色大亮");
    private static final Pattern PRONOUN_OR_SUBJECT = Pattern.compile("他|她|我|众人|两人|几人|一行人");

    private static final Pattern WINTER_COLD_MARKERS = Pattern.compile(
            "寒冬|严冬|隆冬|冬末|初冬|冬日|大雪|暴雪|风雪|积雪|冰封|霜冻|刺骨|棉袄|棉衣|羽绒服|呵出白气|鼻尖冻");
    private static final Pattern SUMMER_HEAT_MARKERS = Pattern.compile(
            "盛夏|酷暑|初夏|夏日|烈日|炎夏|知了|蝉鸣|竹席|凉席|蒲扇|汗流浃背|酷热|暑气");

    private static final Pattern AMBIENT_SCENERY_WORD = Pattern.compile(
            "窗外|微风|晚风|晨风|薄雾|阳光|月光|星光|灯影|天边|树影|炉火|雨声|风声");
    private static final Pattern AMBIENT_SOUND_OR_PROP_WORD = Pattern.compile(
            "收音机|广播|铃声|歌声|戏曲|钟声|日历|挂历|烟卷|茶香|饭菜香");
    private static final Pattern ALNUM_ANCHOR_TOKEN = Pattern.compile("[A-Za-z0-9]{2,}");
    private static final Pattern HAN_RUN = Pattern.compile("[\\p{IsHan}]+");
    /** 用于过滤 2 字片段两端的纯语法结构虚字（非题材词表，仅防止“的/了/在”凑出伪 2-gram） */
    private static final String GRAMMAR_EDGE_CHARS = "的了着过在是和与及将把被给对从到这那";

    private ChapterBoundaryPolicy() {
    }

    /** 提取章首摘录（跳过章标题行后取前 2 段，最多 160 字）。 */
    public static String extractOpeningExcerpt(String content) {
        List<String> paragraphs = nonEmptyParagraphs(content);
        if (paragraphs.isEmpty()) {
            return "";
        }
        String joined = paragraphs.size() == 1
                ? paragraphs.get(0)
                : paragraphs.get(0) + "\n" + paragraphs.get(1);
        return joined.length() <= EXCERPT_OPENING_CHARS ? joined : joined.substring(0, EXCERPT_OPENING_CHARS);
    }

    /** 提取章尾摘录（取最后 2 段，最多 180 字）。 */
    public static String extractClosingExcerpt(String content) {
        List<String> paragraphs = nonEmptyParagraphs(content);
        if (paragraphs.isEmpty()) {
            return "";
        }
        int size = paragraphs.size();
        String joined = size == 1
                ? paragraphs.get(0)
                : paragraphs.get(size - 2) + "\n" + paragraphs.get(size - 1);
        return joined.length() <= EXCERPT_CLOSING_CHARS ? joined : joined.substring(joined.length() - EXCERPT_CLOSING_CHARS);
    }

    /**
     * 章首衔接、开篇姿态与短期气候机械验收。
     * 老计划（item.getContinuity() == null）直接返回空表，100% 兼容。
     */
    public static List<ChapterIssueEntity> checkOpeningContinuity(ChapterPlanItemEntity item,
                                                                String content,
                                                                List<ChapterSummaryEntity> history) {
        if (item == null || item.getContinuity() == null || StringUtils.isBlank(content)) {
            return List.of();
        }
        ChapterContinuity continuity = item.getContinuity();
        List<String> paragraphs = nonEmptyParagraphs(content);
        if (paragraphs.isEmpty()) {
            return List.of();
        }

        List<ChapterIssueEntity> issues = new ArrayList<>();
        String firstTwo = paragraphs.size() == 1 ? paragraphs.get(0) : paragraphs.get(0) + "\n" + paragraphs.get(1);
        String firstTwoNarration = stripQuotes(firstTwo);
        String firstThree = String.join("\n", paragraphs.subList(0, Math.min(3, paragraphs.size())));

        ChapterSummaryEntity prev = latestSummary(history, item.getChapterNo());

        // 1. IMMEDIATE 模式严禁出现跨日/晨光重启词
        if (continuity.getMode() == ContinuityMode.IMMEDIATE) {
            Matcher skipMatcher = IMMEDIATE_SKIP_RESTART.matcher(firstTwoNarration);
            if (skipMatcher.find()) {
                issues.add(ChapterIssueEntity.builder()
                        .dimension("continuity")
                        .severity("BLOCKING")
                        .evidence(skipMatcher.group())
                        .description("计划要求无缝紧接上章（IMMEDIATE），但正文开篇前两段出现跨日/重新起天表达“"
                                + skipMatcher.group() + "”")
                        .suggestion("删去重新起天/晨光/次日表述，第一段直接紧接上章最后一刻的人、动作或未完对白")
                        .build());
            }

            // 2. IMMEDIATE 模式下检查咬合锚实词落位
            if (StringUtils.isNotBlank(continuity.getCarryoverAnchor())) {
                if (!matchesCarryoverAnchor(firstThree, continuity.getCarryoverAnchor(), item, prev)) {
                    boolean adaptive = item.getPlanBinding() != null && item.getPlanBinding().requiredDeliveries() != null;
                    issues.add(ChapterIssueEntity.builder()
                            .dimension("continuity")
                            .severity(adaptive ? "MINOR" : "BLOCKING")
                            .evidence(StringUtils.left(firstTwo, 80))
                            .description(adaptive ? "前三段未命中承接词，请对照上章实际结尾核对"
                                    : "计划要求无缝紧接“" + continuity.getCarryoverAnchor()
                                    + "”，但正文前三段未承接上章结尾的关键人物、物件或动作")
                            .suggestion(adaptive ? "仅在实际发生衔接断裂时调整开篇"
                                    : "重写开篇前两段，使首段直接咬住「" + continuity.getCarryoverAnchor() + "」")
                            .build());
                }
            }
        }

        // 3. 禁止偏离计划的纯环境空镜起手
        OpeningMove move = continuity.getOpeningMove();
        if (move != null && move != OpeningMove.SCENE_ATMOSPHERE && move != OpeningMove.TIME_BRIDGE) {
            String firstPara = paragraphs.get(0);
            if (isPureSceneryParagraph(firstPara, item.getCharacters())) {
                boolean prevUsedAtmosphere = prev != null && prev.getOpeningMove() == OpeningMove.SCENE_ATMOSPHERE;
                issues.add(ChapterIssueEntity.builder()
                        .dimension("style")
                        .severity(prevUsedAtmosphere || continuity.getMode() == ContinuityMode.IMMEDIATE
                                ? "BLOCKING" : "MINOR")
                        .evidence(StringUtils.left(firstPara, 60))
                        .description("计划指定开篇手法为 " + move + "，但首段仍写成无人物、无对白的纯环境空镜起手")
                        .suggestion("删去首段独立环境铺垫，改由" + describeOpeningMove(move) + "直接开篇")
                        .build());
            }
        }

        // 4. 短期气候/季节漂移拦截
        int deltaDays = continuity.getDeltaDays() == null ? 0 : continuity.getDeltaDays();
        if (deltaDays < ContinuityRhythmPolicy.SHORT_TERM_CLIMATE_DAYS
                && !Boolean.TRUE.equals(continuity.getClimateShiftDeclared())) {
            StoryClock prevClock = ContinuityRhythmPolicy.latestClock(history, item.getChapterNo());
            String climateAnchor = StringUtils.firstNonBlank(
                    continuity.getClimateOrSeason(),
                    prevClock == null ? null : prevClock.getClimateOrSeason());
            String narrationOnly = stripQuotes(content);
            String conflictEvidence = findClimateConflictEvidence(climateAnchor, narrationOnly);
            if (conflictEvidence != null) {
                issues.add(ChapterIssueEntity.builder()
                        .dimension("consistency")
                        .severity("BLOCKING")
                        .evidence(conflictEvidence)
                        .description("正文出现与当前气候/季节锚「" + climateAnchor + "」直接冲突的季节描写“"
                                + conflictEvidence + "”（跨度仅 " + deltaDays + " 天）")
                        .suggestion("修正与气候锚「" + climateAnchor + "」冲突的衣着、物候或气候描写，保持季节连续")
                        .build());
            }
        }

        return issues;
    }

    /**
     * 首尾段跨章查重：独立比对最近若干章的章首与章尾 2-gram 重合与静态余韵套路。
     */
    public static List<ChapterIssueEntity> checkBoundaryRepetition(String content, StyleStatEntity styleStat) {
        return checkBoundaryRepetition(content, styleStat, null, null);
    }

    /**
     * 带人物名册的重载：在计算首尾 2-gram 前剔除重复出场人名，防止同主角/同配角连续出现引发假阳性误杀。
     */
    public static List<ChapterIssueEntity> checkBoundaryRepetition(String content,
                                                                   StyleStatEntity styleStat,
                                                                   List<String> characters) {
        return checkBoundaryRepetition(content, styleStat, characters, null);
    }

    /**
     * 带人物名册与当前章号的重载：汇总各层命中后按严重度（紧邻 BLOCKING > 远章 MINOR）→ 章距 → 层级权重择优，
     * 防止远章整段命中短路掉紧邻章首分句/静态余韵的 BLOCKING 重复。
     */
    public static List<ChapterIssueEntity> checkBoundaryRepetition(String content,
                                                                   StyleStatEntity styleStat,
                                                                   List<String> characters,
                                                                   Integer currentChapterNo) {
        if (StringUtils.isBlank(content) || styleStat == null) {
            return List.of();
        }
        List<ChapterIssueEntity> issues = new ArrayList<>();
        String opening = extractOpeningExcerpt(content);
        String closing = extractClosingExcerpt(content);

        List<BoundaryCandidate> openingCandidates = extractCandidates(styleStat, currentChapterNo, true);
        if (!openingCandidates.isEmpty()) {
            List<BoundaryHit> openingHits = new ArrayList<>();
            String curFirstPara = firstNonEmptyParagraph(opening);
            String curFirstSent = firstSentence(opening);
            int total = openingCandidates.size();
            for (int i = 0; i < total; i++) {
                BoundaryCandidate candidate = openingCandidates.get(i);
                int distance = distanceOf(i, total, candidate.chapterNo(), currentChapterNo);
                Double fullScore = blockSimilarityScore(opening, candidate.excerpt(), characters);
                if (fullScore != null) {
                    openingHits.add(new BoundaryHit(i, candidate.chapterNo(), distance, 3, fullScore));
                }
                Double paraScore = blockSimilarityScore(curFirstPara, firstNonEmptyParagraph(candidate.excerpt()), characters);
                if (paraScore != null) {
                    openingHits.add(new BoundaryHit(i, candidate.chapterNo(), distance, 2, paraScore));
                }
                Double sentScore = sentenceSimilarityScore(curFirstSent, firstSentence(candidate.excerpt()), characters);
                if (sentScore != null) {
                    openingHits.add(new BoundaryHit(i, candidate.chapterNo(), distance, 1, sentScore));
                }
            }
            BoundaryHit worstOpening = pickWorstHit(openingHits);
            if (worstOpening != null) {
                issues.add(ChapterIssueEntity.builder()
                        .dimension("style")
                        .severity(worstOpening.isImmediatePrevious() ? "BLOCKING" : "MINOR")
                        .evidence(StringUtils.left(opening, 60))
                        .description("章首写法与" + formatHitTarget(worstOpening) + "高度同构，出现套路化开篇撞车")
                        .suggestion("换掉与上章相同的起手切入点与景物意象，改用对白、行动中段或即时反应直接开篇")
                        .build());
            }
        }

        List<BoundaryCandidate> closingCandidates = extractCandidates(styleStat, currentChapterNo, false);
        if (!closingCandidates.isEmpty()) {
            List<BoundaryHit> closingHits = new ArrayList<>();
            boolean curAfterglow = isAmbientAfterglowTail(closing);
            int total = closingCandidates.size();
            for (int i = 0; i < total; i++) {
                BoundaryCandidate candidate = closingCandidates.get(i);
                int distance = distanceOf(i, total, candidate.chapterNo(), currentChapterNo);
                Double fullScore = blockSimilarityScore(closing, candidate.excerpt(), characters);
                if (fullScore != null) {
                    closingHits.add(new BoundaryHit(i, candidate.chapterNo(), distance, 2, fullScore));
                }
                if (curAfterglow && isAmbientAfterglowTail(candidate.excerpt())) {
                    closingHits.add(new BoundaryHit(i, candidate.chapterNo(), distance, 1, 1.0));
                }
            }
            BoundaryHit worstClosing = pickWorstHit(closingHits);
            if (worstClosing != null) {
                issues.add(ChapterIssueEntity.builder()
                        .dimension("style")
                        .severity(worstClosing.isImmediatePrevious() ? "BLOCKING" : "MINOR")
                        .evidence(StringUtils.right(closing, 60))
                        .description("章尾收束与" + formatHitTarget(worstClosing) + "高度同构（同款环境余韵/静物收尾）")
                        .suggestion("改用具体行动决定、未完对白悬停或新线索露头收尾，删除重复的风声/光线/背景音余韵段")
                        .build());
            }
        }

        return issues;
    }

    /** 提取文本中纯叙述性 2-gram 集合；公开供单测核对。 */
    static Set<String> narrationBigrams(String excerpt, List<String> characters) {
        String norm = normalizeNarration(excerpt, characters);
        if (norm.length() < 2) {
            return Set.of();
        }
        Set<String> bigrams = new HashSet<>(norm.length() * 2);
        for (int i = 0; i < norm.length() - 1; i++) {
            bigrams.add(norm.substring(i, i + 2));
        }
        return bigrams;
    }

    private record BoundaryCandidate(Integer chapterNo, String excerpt) {
    }

    private record BoundaryHit(int index, Integer chapterNo, int distance, int layerPriority, double score) {
        boolean isImmediatePrevious() {
            return distance == 1;
        }
    }

    private static List<BoundaryCandidate> extractCandidates(StyleStatEntity styleStat,
                                                             Integer currentChapterNo,
                                                             boolean openingSide) {
        List<StyleStatEntity.BoundaryEntry> window = styleStat.getBoundaryWindow();
        if (window != null && !window.isEmpty()) {
            List<BoundaryCandidate> candidates = new ArrayList<>(window.size());
            for (StyleStatEntity.BoundaryEntry entry : window) {
                if (entry == null) {
                    continue;
                }
                if (currentChapterNo != null && entry.getChapterNo() != null && entry.getChapterNo() >= currentChapterNo) {
                    continue;
                }
                String excerpt = openingSide ? entry.getOpening() : entry.getClosing();
                if (StringUtils.isNotBlank(excerpt)) {
                    candidates.add(new BoundaryCandidate(entry.getChapterNo(), excerpt));
                }
            }
            candidates.sort(Comparator.comparingInt(c -> c.chapterNo() == null ? 0 : c.chapterNo()));
            return candidates;
        }
        List<String> legacy = openingSide ? styleStat.getRecentOpenings() : styleStat.getRecentClosings();
        if (legacy == null || legacy.isEmpty()) {
            return List.of();
        }
        List<BoundaryCandidate> candidates = new ArrayList<>(legacy.size());
        for (String excerpt : legacy) {
            if (StringUtils.isNotBlank(excerpt)) {
                candidates.add(new BoundaryCandidate(null, excerpt));
            }
        }
        return candidates;
    }

    private static int distanceOf(int index, int totalSize, Integer candidateChapterNo, Integer currentChapterNo) {
        if (currentChapterNo != null && candidateChapterNo != null && currentChapterNo > candidateChapterNo) {
            return currentChapterNo - candidateChapterNo;
        }
        return Math.max(1, totalSize - index);
    }

    private static BoundaryHit pickWorstHit(List<BoundaryHit> hits) {
        if (hits == null || hits.isEmpty()) {
            return null;
        }
        return hits.stream()
                .max(Comparator.comparing((BoundaryHit h) -> h.isImmediatePrevious() ? 1 : 0)
                        .thenComparing(Comparator.comparingInt(BoundaryHit::distance).reversed())
                        .thenComparingInt(BoundaryHit::layerPriority)
                        .thenComparingDouble(BoundaryHit::score))
                .orElse(null);
    }

    private static String formatHitTarget(BoundaryHit hit) {
        if (hit.chapterNo() != null) {
            return hit.isImmediatePrevious()
                    ? "紧邻上一章（第 " + hit.chapterNo() + " 章）"
                    : "近期章节（第 " + hit.chapterNo() + " 章）";
        }
        return hit.isImmediatePrevious() ? "紧邻上一章" : "近期章节";
    }

    private static Double blockSimilarityScore(String currentExcerpt,
                                               String prevExcerpt,
                                               List<String> characters) {
        String curNorm = normalizeNarration(currentExcerpt, characters);
        String prevNorm = normalizeNarration(prevExcerpt, characters);
        if (curNorm.length() < MIN_NGRAM_NORM_CHARS || prevNorm.length() < MIN_NGRAM_NORM_CHARS) {
            return null;
        }
        Set<String> curGrams = narrationBigrams(currentExcerpt, characters);
        Set<String> prevGrams = narrationBigrams(prevExcerpt, characters);
        int overlap = 0;
        for (String g : curGrams) {
            if (prevGrams.contains(g)) {
                overlap++;
            }
        }
        int union = curGrams.size() + prevGrams.size() - overlap;
        double jaccard = union <= 0 ? 0.0 : (double) overlap / union;
        if ((jaccard >= BOUNDARY_JACCARD_COMBINED && overlap >= BOUNDARY_OVERLAP_THRESHOLD)
                || jaccard >= BOUNDARY_JACCARD_STRICT) {
            return jaccard;
        }
        return null;
    }

    private static boolean isAmbientAfterglowTail(String closingExcerpt) {
        if (StringUtils.isBlank(closingExcerpt)) {
            return false;
        }
        List<String> lines = nonEmptyParagraphs(closingExcerpt);
        if (lines.isEmpty()) {
            return false;
        }
        String lastPara = lines.get(lines.size() - 1);
        if (lastPara.length() < 20 || ANY_QUOTE_CHAR.matcher(lastPara).find()) {
            return false;
        }
        return AMBIENT_SCENERY_WORD.matcher(closingExcerpt).find()
                && AMBIENT_SOUND_OR_PROP_WORD.matcher(closingExcerpt).find();
    }

    private static boolean isPureSceneryParagraph(String paragraph, List<String> characters) {
        if (StringUtils.isBlank(paragraph) || paragraph.length() < 35) {
            return false;
        }
        if (ANY_QUOTE_CHAR.matcher(paragraph).find()) {
            return false;
        }
        if (PRONOUN_OR_SUBJECT.matcher(paragraph).find()) {
            return false;
        }
        if (characters != null) {
            for (String ch : characters) {
                for (String alias : ContinuityRhythmPolicy.expandNameAliases(ch)) {
                    if (paragraph.contains(alias)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static String describeOpeningMove(OpeningMove move) {
        return switch (move) {
            case ACTION_IN_PROGRESS -> "人物正在进行的动作或事件中段";
            case DIALOGUE_FIRST -> "直接对白或回应";
            case REACTION_CONSEQUENCE -> "紧承上章结果的即时反应或处置";
            case SCENE_ATMOSPHERE -> "场景氛围";
            case TIME_BRIDGE -> "极简时间过渡后直落行动";
        };
    }

    /**
     * 校验正文前三段是否有效承接了 {@code carryoverAnchor}（纯结构化匹配，全题材通用）：
     * 1. 上章物品名或英数字标识符精确命中；
     * 2. 对无标点中文长锚点，剥离已知人物名后（防止“仅同主角但换无关场景”被放行），
     *    检查锚点动作/物件片段与正文前三段是否存在 >=3 字连续汉字重合，或 >=2 个不重叠实义 2 字重合；
     * 3. 极短锚点（剥离人名后剩余 2 字）要求完整命中该 2 字；纯人名锚点命中任一别名即放行。
     */
    private static boolean matchesCarryoverAnchor(String firstThree,
                                                  String carryoverAnchor,
                                                  ChapterPlanItemEntity item,
                                                  ChapterSummaryEntity prev) {
        if (StringUtils.isBlank(carryoverAnchor) || StringUtils.isBlank(firstThree)) {
            return true;
        }
        String anchor = carryoverAnchor.trim();
        if (firstThree.contains(anchor)) {
            return true;
        }
        // 1. 英数字编号/专名快速通道（如 "Mission 7B" / "A03"）
        Matcher alnum = ALNUM_ANCHOR_TOKEN.matcher(anchor);
        while (alnum.find()) {
            if (firstThree.contains(alnum.group())) {
                return true;
            }
        }
        // 2. 上章物品名快速通道（若锚点显式点到某物品，正文前三段出现该物品名即承接）
        if (prev != null && prev.getItemStates() != null) {
            for (var entry : prev.getItemStates()) {
                if (entry != null && StringUtils.isNotBlank(entry.getName())) {
                    String itemName = entry.getName().trim();
                    if (itemName.length() >= 2 && anchor.contains(itemName) && firstThree.contains(itemName)) {
                        return true;
                    }
                }
            }
        }

        // 3. 收集上章与本章人物全名及别名（含西幻间隔号分段名与中式简称），从锚点中剥离后再比对动作/物件片段
        Set<String> characterAliases = collectCharacterAliases(item, prev);
        List<String> matchedAliasesInAnchor = new ArrayList<>();
        for (String alias : characterAliases) {
            if (alias.length() >= 2 && anchor.contains(alias)) {
                matchedAliasesInAnchor.add(alias);
            }
        }
        matchedAliasesInAnchor.sort((a, b) -> Integer.compare(b.length(), a.length()));

        String stripped = anchor;
        for (String alias : matchedAliasesInAnchor) {
            stripped = stripped.replace(alias, " ");
        }

        List<String> hanSegments = new ArrayList<>();
        int totalHanChars = 0;
        Matcher hanMatcher = HAN_RUN.matcher(stripped);
        while (hanMatcher.find()) {
            String seg = hanMatcher.group();
            if (seg.length() >= 2) {
                hanSegments.add(seg);
                totalHanChars += seg.length();
            }
        }

        // 锚点去除已知人物名后已无 >=2 字中文片段（如纯人名锚点）→ 命中任一人物别名即可
        if (hanSegments.isEmpty()) {
            if (!matchedAliasesInAnchor.isEmpty()) {
                for (String alias : matchedAliasesInAnchor) {
                    if (firstThree.contains(alias)) {
                        return true;
                    }
                }
                return false;
            }
            Set<String> fallbackTokens = new LinkedHashSet<>();
            ContinuityRhythmPolicy.collectTokens(anchor, fallbackTokens);
            return fallbackTokens.isEmpty() || containsAnyCandidate(firstThree, fallbackTokens);
        }

        // 极短动作/物件锚点（去人名后仅剩 2 字，如 "陆瑾瑜出门" -> "出门"）：要求该 2 字完整命中
        if (totalHanChars == 2 && hanSegments.size() == 1) {
            return firstThree.contains(hanSegments.get(0));
        }

        // 4. 连续汉字片段结构化重合：
        //    - 任一 >=3 字连续公共子串（如 "任务厅"、"灰白粉末"、"入列牌"、"午时集合"、"集资传单"）直接判定命中；
        //    - 或至少 2 个不重叠的实义 2 字连续子串命中（如 "掌心"+"灰白"、"收刀"+"转身"）。
        int nonOverlappingTwoGramHits = 0;
        Set<String> countedTwoGrams = new HashSet<>();
        for (String seg : hanSegments) {
            if (hasCommonSubstringOfLength(seg, firstThree, 3)) {
                return true;
            }
            int i = 0;
            while (i + 2 <= seg.length()) {
                String gram = seg.substring(i, i + 2);
                if (isSubstantiveTwoGram(gram) && firstThree.contains(gram) && countedTwoGrams.add(gram)) {
                    nonOverlappingTwoGramHits++;
                    if (nonOverlappingTwoGramHits >= 2) {
                        return true;
                    }
                    i += 2;
                } else {
                    i++;
                }
            }
        }
        return false;
    }

    private static Set<String> collectCharacterAliases(ChapterPlanItemEntity item, ChapterSummaryEntity prev) {
        Set<String> aliases = new LinkedHashSet<>();
        if (item != null && item.getCharacters() != null) {
            for (String ch : item.getCharacters()) {
                aliases.addAll(ContinuityRhythmPolicy.expandNameAliases(ch));
            }
        }
        if (prev != null && prev.getCharacterStates() != null) {
            for (var entry : prev.getCharacterStates()) {
                if (entry != null) {
                    aliases.addAll(ContinuityRhythmPolicy.expandNameAliases(entry.getName()));
                }
            }
        }
        return aliases;
    }

    private static boolean hasCommonSubstringOfLength(String source, String target, int length) {
        if (source.length() < length || target.length() < length) {
            return false;
        }
        for (int i = 0; i + length <= source.length(); i++) {
            if (target.contains(source.substring(i, i + length))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSubstantiveTwoGram(String gram) {
        return gram.length() == 2
                && GRAMMAR_EDGE_CHARS.indexOf(gram.charAt(0)) < 0
                && GRAMMAR_EDGE_CHARS.indexOf(gram.charAt(1)) < 0;
    }

    private static boolean containsAnyCandidate(String text, Set<String> candidates) {
        for (String c : candidates) {
            if (StringUtils.isNotBlank(c) && text.contains(c)) {
                return true;
            }
        }
        return false;
    }

    private static String findClimateConflictEvidence(String climateAnchor, String narration) {
        if (StringUtils.isBlank(climateAnchor) || StringUtils.isBlank(narration)) {
            return null;
        }
        boolean anchorCold = WINTER_COLD_MARKERS.matcher(climateAnchor).find();
        boolean anchorHot = SUMMER_HEAT_MARKERS.matcher(climateAnchor).find();
        if (anchorCold) {
            Matcher hot = SUMMER_HEAT_MARKERS.matcher(narration);
            if (hot.find()) {
                return hot.group();
            }
        }
        if (anchorHot) {
            Matcher cold = WINTER_COLD_MARKERS.matcher(narration);
            if (cold.find()) {
                return cold.group();
            }
        }
        return null;
    }

    private static ChapterSummaryEntity latestSummary(List<ChapterSummaryEntity> history, Integer currentChapterNo) {
        if (history == null || history.isEmpty()) {
            return null;
        }
        return history.stream()
                .filter(Objects::nonNull)
                .filter(s -> s.getChapterNo() != null)
                .filter(s -> currentChapterNo == null || s.getChapterNo() < currentChapterNo)
                .max(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .orElse(null);
    }

    private static Double sentenceSimilarityScore(String currentSent,
                                                  String prevSent,
                                                  List<String> characters) {
        String curNorm = normalizeNarration(currentSent, characters);
        String prevNorm = normalizeNarration(prevSent, characters);
        if (curNorm.length() < 8 || prevNorm.length() < 8) {
            return null;
        }
        Set<String> curGrams = narrationBigrams(currentSent, characters);
        Set<String> prevGrams = narrationBigrams(prevSent, characters);
        int overlap = 0;
        for (String g : curGrams) {
            if (prevGrams.contains(g)) {
                overlap++;
            }
        }
        int union = curGrams.size() + prevGrams.size() - overlap;
        int minSize = Math.min(curGrams.size(), prevGrams.size());
        double jaccard = union <= 0 ? 0.0 : (double) overlap / union;
        double minCoverage = minSize <= 0 ? 0.0 : (double) overlap / minSize;
        if (overlap >= 5 && (jaccard >= 0.22 || minCoverage >= 0.25)) {
            return Math.max(jaccard, minCoverage);
        }
        return null;
    }

    private static String firstSentence(String excerpt) {
        String para = firstNonEmptyParagraph(excerpt);
        if (para.isEmpty()) {
            return "";
        }
        String[] parts = para.split("[，,。！？!?]");
        return parts.length == 0 ? para : parts[0].strip();
    }

    private static String firstNonEmptyParagraph(String excerpt) {
        if (StringUtils.isBlank(excerpt)) {
            return "";
        }
        for (String line : excerpt.split("\\r?\\n")) {
            String t = line.strip();
            if (!t.isEmpty()) {
                return t;
            }
        }
        return "";
    }

    private static List<String> nonEmptyParagraphs(String content) {
        if (StringUtils.isBlank(content)) {
            return List.of();
        }
        List<String> list = new ArrayList<>();
        String[] lines = content.replace("\\n", "\n").split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (list.isEmpty() && i == 0 && TITLE_LINE.matcher(trimmed).matches()) {
                continue;
            }
            list.add(trimmed);
        }
        return list;
    }

    private static String stripQuotes(String text) {
        if (StringUtils.isBlank(text)) {
            return "";
        }
        return QUOTE_SPAN.matcher(text).replaceAll("");
    }

    private static String normalizeNarration(String excerpt, List<String> characters) {
        if (StringUtils.isBlank(excerpt)) {
            return "";
        }
        String withoutQuotes = stripQuotes(excerpt);
        if (characters != null) {
            for (String ch : characters) {
                if (StringUtils.isNotBlank(ch) && ch.trim().length() >= 2) {
                    withoutQuotes = withoutQuotes.replace(ch.trim(), "");
                }
            }
        }
        return NON_HAN_OR_ALNUM.matcher(withoutQuotes).replaceAll("");
    }
}
