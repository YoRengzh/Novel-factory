package cn.novel.yonren.domain.novel.service.armory.quality;

import cn.novel.yonren.domain.novel.model.entity.ChapterIssueEntity;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 叙述中可直接定位的重复表达。词面候选供编辑复核，不能证明一处比喻或判断多余。 */
public final class NarrativeStylePolicy {
    private static final String NEGATION = "(?:(?<![是要])不是|并非|不再是)";
    private static final String TURN_CLAUSE = "[^，,。！？!?；;\r\n]";
    private static final String TURN_MARKER = "(?:而是|只是|是(?!以|时候|否|非))";
    private static final Pattern NEGATIVE_TURN = Pattern.compile(
            NEGATION + TURN_CLAUSE + "{1,50}?"
                    + "(?:[，,]\\h*(?:也|更|既)?" + NEGATION + TURN_CLAUSE + "{1,18}?){0,2}"
                    + "(?:[，,]\\h*(?:因为|毕竟)" + TURN_CLAUSE + "{1,18}?)?"
                    + "(?:(?:[，,：:。]|—+)\\h*" + TURN_MARKER + "|而是)"
                    + TURN_CLAUSE + "{1,50}");
    private static final Pattern NO_IMMEDIATE_TURN = Pattern.compile(
            "(?:没有|没|并未)(?:立刻|马上|急着)[^，,。！？!?；;\r\n]{0,24}?[，,]\\h*而是[^，,。！？!?；;\r\n]{1,50}");
    private static final Pattern LEAD_TRIM = Pattern.compile(
            "^[\\s\\u3000‘’“”\"'《》〈〉【】\\[\\]（）()—…·，。！？!?：:；;、]+");
    private static final Pattern MARKDOWN_DIVIDER = Pattern.compile("^[-_*=]{3,}$");
    private static final Pattern SENTENCE_END_SPLIT = Pattern.compile("[。！？!?]");
    private static final int STRUCTURE_LEAD_WIDTH = 4;
    private static final int STRUCTURE_REPEATED_MIN_COUNT = 3;
    private static final int STRUCTURE_REPEATED_TOP = 6;
    private static final int SHORT_SENTENCE_MIN_CHARS = 4;
    private static final int SHORT_SENTENCE_MAX_CHARS = 24;
    private static final String CLAUSE_BOUNDARIES = "，,。！？!?；;：:\r\n";
    /** 「问的不是疼不疼，是为何不说」是在选择调查对象，不是对读者误解的纠正。 */
    private static final Pattern RESEARCH_QUESTION_PREFIX = Pattern.compile(
            "(?:问|询问|追问|说|表示|研究|讨论|探讨|调查|查|查问|核查|关心|关注|考虑|琢磨|探究|思考|弄清楚|搞清|弄清|查明|想了解|想知道)"
                    + "(?:的|的是|过|一下|一番|个问题)?$");
    private static final Pattern CONDITIONAL_PREFIX = Pattern.compile(
            "\\h*(?:倘若|如果|假如|假若|要是|只要|万一|除非|若(?!干)|倘)[^，,。！？!?；;：:\r\n]{0,24}");
    private static final String NUMBER_AND_CLASSIFIER = "[一二两三几数半]?[大小]?[个条把块团片层粒柄口根道只张场股缕枚座面滩截束]";
    private static final Pattern LIKE = Pattern.compile(
            "(?<![不画雕塑铜佛偶肖头图录摄映成造镜显想影人好])像(?![素貌差]|样[子儿]?|是(?!"
                    + NUMBER_AND_CLASSIFIER + ")|什么都|往常|平时|[他她]自己|[他她]这[样种])"
                    + "|(?<=[影人头])像(?=" + NUMBER_AND_CLASSIFIER + ")"
                    + "|好像(?=" + NUMBER_AND_CLASSIFIER + ")");
    private static final Pattern CLAUSE = Pattern.compile("[^，,；;：:]+");
    private static final Pattern SENTENCE = Pattern.compile("[^。！？!?；;\r\n]+[。！？!?；;]?");
    private static final int SIMILE_WINDOW_CHARS = 160;
    private static final Pattern SHORT_SIMILE = Pattern.compile("像[\\p{IsHan}]{2,8}?(?:一样|一般|似的)");
    private static final Pattern BREATH_TIME = Pattern.compile(
            "(?<!奄奄)(?<![一二两三四五六七八九十百千万零〇\\d])"
                    + "(?:[一二两三四五六七八九十百千万零〇\\d]+(?:来|余|多|几)?|半|几|数)息"
                    + "(?![尚犹仍]存|未[绝尽断]|尚在|尚未断|一吐|入定|法|观)");
    private static final Pattern BREATH_PRACTICE_PREFIX = Pattern.compile(
            "(?:盘膝|闭目|静坐|调息|入定|凝神|学过|学会|练过|练习|修习)$");
    private static final Pattern BREATH_DURATION_PREFIX = Pattern.compile(
            "(?:(?:等|待|停|愣|僵持|沉默|撑|熬|拖|隔|耗|持续)了?|过了|再过|整整|足足|短短|不到|不消|至少)$");
    private static final Pattern BREATH_DURATION_SUFFIX = Pattern.compile(
            "(?:(?:之|以)?后|过去|过后|之间|之内|以内|间|内(?!观))");
    private static final Pattern BREATH_ACTION_PREFIX = Pattern.compile(
            "(?:吊着|咽下|吐出|呼出|吸入)了?(?:最后)?$");
    private static final Pattern BREATH_REMAINING_PREFIX = Pattern.compile(
            "(?:只剩|只余|仅剩|尚余|尚存|仅存|还剩|留着)了?(?:最后)?$");
    private static final Pattern BREATH_COUNTDOWN_SUFFIX = Pattern.compile("(?:(?:就|便|即)(?:要|会|将)|时间|工夫|功夫|冷却|倒计时)");
    private static final Pattern SUMMARY = Pattern.compile(
            "把这[\\p{IsHan}]{1,8}记下了|记在了?心里|这笔账[，,]?[他她]算得清楚"
                    + "|前者[^。！？；;]{1,50}?后者|归根结底|总而言之"
                    + "|[两二三四五几][样件条](?:东西|线索|证物)[，,]一[根条]线"
                    + "|这意味着|真正的问题(?:在于|是)");
    private static final Pattern ACTION_LEAD_DIALOGUE_LINE = Pattern.compile(
            "^[^“”「」\"\\r\\n]{2,36}[：:,，]\\h*(?:“[^”\\r\\n]{1,40}”|「[^」\\r\\n]{1,40}」|\"[^\"\\r\\n]{1,40}\")[。！？!?]?$");
    private static final Pattern INLINE_ASIDE_DASH = Pattern.compile("——[^—\\r\\n]{4,}——");

    private NarrativeStylePolicy() { }

    /** 检测连续出现“短动作/神态 + 冒号/逗号 + 短引号台词”的机械交替最长连击段数。 */
    public static int countActionLeadDialogueStreak(String content) {
        if (content == null || content.isBlank()) {
            return 0;
        }
        int current = 0;
        int longest = 0;
        for (String line : content.split("\\R")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (ACTION_LEAD_DIALOGUE_LINE.matcher(trimmed).matches()) {
                current++;
                if (current > longest) {
                    longest = current;
                }
            } else {
                current = 0;
            }
        }
        return longest;
    }

    /** 检测非对白叙述中双破折号旁白解释段出现次数。 */
    public static int countInlineAsideDashes(String content) {
        if (content == null || content.isBlank()) {
            return 0;
        }
        int count = 0;
        for (Span span : narrationSpans(content)) {
            Matcher matcher = INLINE_ASIDE_DASH.matcher(span.text());
            while (matcher.find()) {
                count++;
            }
        }
        return count;
    }

    /** 少量近期叙述原句里的表达，只用于提醒写手。对白和有意呼应不受限制。 */
    public static String recentExpressionWarning(String latest, String older) {
        var matches = new LinkedHashSet<String>();
        List<Span> recent = new ArrayList<>(narrationSpans(latest));
        recent.addAll(narrationSpans(older));
        for (Span span : recent) {
            Matcher matcher = SHORT_SIMILE.matcher(span.text());
            while (matcher.find()) matches.add(matcher.group());
        }
        for (Span span : recent) {
            for (String phrase : FatiguePatternCatalog.get().bodyCliches()) {
                if (span.text().contains(phrase)) matches.add(phrase);
            }
        }
        List<String> notes = new ArrayList<>();
        List<String> phrases = matches.stream().limit(4).toList();
        if (!phrases.isEmpty()) {
            notes.add("前两章叙述用过“" + String.join("”“", phrases) + "”，同类情境可换落笔处，保留有意呼应、伏笔和人物口头禅");
        }
        // 以下两条仅在上一章实测命中高频机械痕迹时条件注入纠偏提示，严禁平时作为静态写法条文下发。
        if (countActionLeadDialogueStreak(latest) >= 3) {
            notes.add("上章对话段落连续多处以动作引导短句起手，本章可变换说话起手与行文节奏，让对白顺着情绪和语境自然展开");
        }
        int dashes = countInlineAsideDashes(latest);
        int latestChars = ChapterLengthPolicy.effectiveCharacterCount(latest);
        if (dashes >= 4 && (latestChars <= 0 || dashes * 1000.0 / latestChars >= 2.5)) {
            notes.add("减少双破折号插入的旁白说明，改由现场动作或对白自然带出");
        }
        return notes.isEmpty() ? "" : "【近期写法参考】" + String.join("；", notes) + "。";
    }

    public record Observations(List<String> negativeTurns, List<String> similes,
                               List<String> breathTimings, List<String> summaryCues, List<String> closestSimiles) {
        public Observations {
            negativeTurns = List.copyOf(negativeTurns);
            similes = List.copyOf(similes);
            breathTimings = List.copyOf(breathTimings);
            summaryCues = List.copyOf(summaryCues);
            closestSimiles = List.copyOf(closestSimiles);
        }

        public List<ChapterIssueEntity> issues(int effectiveCharacters) {
            List<ChapterIssueEntity> result = new ArrayList<>();
            for (Family family : families(effectiveCharacters)) {
                int count = family.samples().size();
                if (count <= family.allowance()) continue;
                boolean blocking = family.blockingThreshold() != null && count >= family.blockingThreshold();
                result.add(ChapterIssueEntity.builder().dimension("aesthetic")
                        .severity(blocking ? "BLOCKING" : "MINOR")
                        .description(family.name() + "候选共 " + count + " 处"
                                + (blocking ? "，已达重度失控阈值" : "，需结合原文复核"))
                        .evidence(family.samples().get(family.allowance()))
                        .suggestion(blocking ? family.blockingSuggestion() : family.suggestion())
                        .build());
            }
            if (closestSimiles.size() >= 3 && similes.size() <= simileAllowance(effectiveCharacters)) {
                result.add(ChapterIssueEntity.builder().dimension("aesthetic").severity("MINOR")
                        .description("邻近 " + SIMILE_WINDOW_CHARS + " 字内出现 " + closestSimiles.size() + " 处明喻候选")
                        .evidence(closestSimiles.get(1)).suggestion("在原段核对比喻是否各有作用。").build());
            }
            return result;
        }

        private List<Family> families(int effectiveCharacters) {
            // 短样稿至少出现四处才按明喻密度提示，防止单一修辞被放大为每千字超标。
            // 否定转折与按息计时在正常超标时保持 MINOR，达到 >= 5 处严重失控阈值才升级 BLOCKING 触发修订。
            return List.of(
                    new Family("否定转折", 2, 5, negativeTurns, true,
                            "优先压缩重复纠正同一判断的句子，保留有依据的辨析。",
                            "本章否定转折句式严重扎堆，请删去虚设的否定前半句并直接陈述事实。"),
                    new Family("明喻", simileAllowance(effectiveCharacters), null, similes, true,
                            "逐句核对喻体带来的新信息，保留有作用的比喻。", null),
                    new Family("按息计时", 2, 5, breathTimings, true,
                            "优先省去多余的等待刻度，保留设定和事件依赖的时限。",
                            "本章用‘息’计时严重扎堆，请删去普通停顿中的多余计时词，仅保留影响行动的明确时限。"),
                    new Family("旁白小结", 0, null, summaryCues, false,
                            "核对这句是否重复读者已知的结论，保留有新信息的记忆、比较或判断。", null));
        }

        private static int simileAllowance(int effectiveCharacters) {
            return (int) Math.max(3L, effectiveCharacters * 3L / 1000);
        }
    }

    private record Family(String name, int allowance, Integer blockingThreshold, List<String> samples,
                          boolean checkCountOnRevision, String suggestion, String blockingSuggestion) { }

    /** 每个匹配保留一处连续原文；同句有多处时保留其次数。对白中的句式不参与密度判断。 */
    public static Observations inspect(String content) {
        List<String> negativeTurns = new ArrayList<>();
        List<String> similes = new ArrayList<>();
        List<Integer> similePositions = new ArrayList<>();
        List<String> breathTimings = new ArrayList<>();
        List<String> summaryCues = new ArrayList<>();
        for (Span narration : narrationSpans(content)) {
            Matcher turns = NEGATIVE_TURN.matcher(narration.text());
            while (turns.find()) {
                if (!insideConditionalClause(narration.text(), turns.start())
                        && !isResearchQuestion(narration.text(), turns.start())) negativeTurns.add(turns.group());
            }
            Matcher noImmediateTurns = NO_IMMEDIATE_TURN.matcher(narration.text());
            while (noImmediateTurns.find()) {
                if (!insideConditionalClause(narration.text(), noImmediateTurns.start())) {
                    negativeTurns.add(noImmediateTurns.group());
                }
            }
            Matcher sentences = SENTENCE.matcher(narration.text());
            while (sentences.find()) {
                String sentence = sentences.group();
                collectBreathTimings(sentence, breathTimings);
                collect(SUMMARY, sentence, summaryCues);
                Matcher clauses = CLAUSE.matcher(sentence);
                while (clauses.find()) {
                    String clause = clauses.group();
                    Matcher likes = LIKE.matcher(clause);
                    int clauseStart = narration.start() + sentences.start() + clauses.start();
                    boolean found = false;
                    while (likes.find()) {
                        found = true;
                        similes.add(sentence);
                        similePositions.add(clauseStart + likes.start());
                    }
                    int ending = clause.indexOf("似的");
                    if (!found && ending >= 0) {
                        similes.add(sentence);
                        similePositions.add(clauseStart + ending);
                    }
                }
            }
        }
        int first = 0, peakStart = 0, peakSize = 0;
        for (int i = 0; i < similePositions.size(); i++) {
            while (similePositions.get(i) - similePositions.get(first) >= SIMILE_WINDOW_CHARS) first++;
            int size = i - first + 1;
            if (size > peakSize) {
                peakStart = first;
                peakSize = size;
            }
        }
        return new Observations(negativeTurns, similes, breathTimings, summaryCues,
                similes.subList(peakStart, peakStart + peakSize));
    }

    private record Span(int start, String text) { }

    private static boolean insideConditionalClause(String text, int offset) {
        if (offset > 0 && "若倘".indexOf(text.charAt(offset - 1)) >= 0) return true;
        int start = offset;
        while (start > 0 && CLAUSE_BOUNDARIES.indexOf(text.charAt(start - 1)) < 0) {
            if (offset - start >= 32) return false;
            start--;
        }
        return CONDITIONAL_PREFIX.matcher(text).region(start, offset).matches();
    }

    /** 「问的不是疼不疼，是为何不说」是在选择调查对象，不是对读者误解的纠正。 */
    private static boolean isResearchQuestion(String text, int offset) {
        int start = offset;
        while (start > 0 && CLAUSE_BOUNDARIES.indexOf(text.charAt(start - 1)) < 0) {
            if (offset - start >= 24) return false;
            start--;
        }
        String prefix = text.substring(start, offset).strip();
        int end = offset;
        while (end < text.length() && CLAUSE_BOUNDARIES.indexOf(text.charAt(end)) < 0) end++;
        String negated = text.substring(offset, end).replaceFirst("^(?:不是|并非|不再是)", "");
        if (!negated.matches(".{1,18}[不没未].{1,18}")) return false;
        return RESEARCH_QUESTION_PREFIX.matcher(prefix).find();
    }

    /** 正文删改保留引号原样；顺序、重复出现的对白与引号本身都不能变。 */
    public static boolean quotedTextUnchanged(String before, String after) {
        return quotationSpans(before).stream().map(Span::text).toList()
                .equals(quotationSpans(after).stream().map(Span::text).toList());
    }

    private static List<Span> narrationSpans(String content) {
        if (content == null || content.isBlank()) return List.of();
        List<Span> spans = new ArrayList<>();
        int start = 0;
        for (Span quote : quotationSpans(content)) {
            if (start < quote.start()) spans.add(new Span(start, content.substring(start, quote.start())));
            start = quote.start() + quote.text().length();
        }
        if (start < content.length()) spans.add(new Span(start, content.substring(start)));
        return spans;
    }

    private static List<Span> quotationSpans(String content) {
        if (content == null || content.isBlank()) return List.of();
        List<Span> spans = new ArrayList<>();
        Deque<Character> quotes = new ArrayDeque<>();
        int start = 0;
        int lineStart = 0;
        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            if (c == '\n' || c == '\r') {
                lineStart = i + 1;
            }
            if (!quotes.isEmpty() && c == quotes.peek()) {
                quotes.pop();
                if (quotes.isEmpty()) spans.add(new Span(start, content.substring(start, i + 1)));
                continue;
            }
            char closing = switch (c) {
                case '“' -> '”';
                case '‘' -> '’';
                case '「' -> '」';
                case '『' -> '』';
                case '"' -> '"';
                default -> '\0';
            };
            if (closing != '\0') {
                // 同一段长对白可在每个新段落重复左引号，只在末段合上。
                if (quotes.size() == 1 && closing == quotes.peek() && lineStart > start
                        && content.substring(lineStart, i).isBlank()) {
                    continue;
                }
                if (quotes.isEmpty()) start = i;
                quotes.push(closing);
            }
        }
        // 与叙述检测口径一致：未闭合的引号保护到文末。
        if (!quotes.isEmpty()) spans.add(new Span(start, content.substring(start)));
        return spans;
    }

    private static void collectBreathTimings(String sentence, List<String> matches) {
        Matcher matcher = BREATH_TIME.matcher(sentence);
        while (matcher.find()) {
            String before = sentence.substring(0, matcher.start()).stripTrailing();
            String after = sentence.substring(matcher.end()).stripLeading();
            boolean durationSuffix = BREATH_DURATION_SUFFIX.matcher(after).lookingAt();
            if ("数息".equals(matcher.group()) && (BREATH_PRACTICE_PREFIX.matcher(before).find()
                    || !(durationSuffix || BREATH_DURATION_PREFIX.matcher(before).find()))) {
                continue;
            }
            if (BREATH_ACTION_PREFIX.matcher(before).find()
                    || BREATH_REMAINING_PREFIX.matcher(before).find()
                    && !(durationSuffix || BREATH_COUNTDOWN_SUFFIX.matcher(after).lookingAt())) {
                continue;
            }
            matches.add(sentence);
        }
    }

    private static void collect(Pattern pattern, String sentence, List<String> matches) {
        Matcher matcher = pattern.matcher(sentence);
        while (matcher.find()) matches.add(sentence);
    }

    /** 仅在改稿新增同类表达且已经密集时返回原句；旧稿已有的用法不阻碍事实修复。 */
    public static String regressionReason(String before, String after) {
        return regressionReason(before, after, new ChapterTextMetrics());
    }

    public static String regressionReason(String before, String after, ChapterTextMetrics sharedMetrics) {
        ChapterTextMetrics metrics = sharedMetrics == null ? new ChapterTextMetrics() : sharedMetrics;
        var beforeObservations = metrics.narrative(before);
        var afterObservations = metrics.narrative(after);
        var cluster = afterObservations.closestSimiles();
        if (cluster.size() >= 3 && cluster.size() > beforeObservations.closestSimiles().size()) {
            return "邻近 " + SIMILE_WINDOW_CHARS + " 字内明喻候选增至 " + cluster.size() + " 处。原句：" + cluster.get(1);
        }
        List<Family> original = beforeObservations.families(metrics.effectiveChars(before));
        List<Family> revised = afterObservations.families(metrics.effectiveChars(after));
        for (int i = 0; i < revised.size(); i++) {
            Family family = revised.get(i);
            if (!family.checkCountOnRevision()) continue;
            List<String> old = original.get(i).samples();
            List<String> current = family.samples();
            int excess = current.size() - Math.max(family.allowance(), 1);
            int previousExcess = old.size() - Math.max(original.get(i).allowance(), 1);
            if (excess <= 0 || excess <= previousExcess || current.size() <= old.size()) continue;
            String sample = firstAddedSample(old, current);
            return family.name() + "候选由 " + old.size() + " 处增至 " + current.size() + " 处；请缩小此次改动。原句：" + sample;
        }
        return null;
    }

    public record RepeatedItem(String text, int count) { }

    public record StructureObservations(int paragraphCount, int narrativeParagraphCount,
                                        int short12NarrativeCount, double short12NarrativeRatio,
                                        int longestShort15NarrativeRun,
                                        List<RepeatedItem> repeatedParagraphLeads,
                                        List<RepeatedItem> repeatedShortSentences) {
        public StructureObservations {
            repeatedParagraphLeads = List.copyOf(repeatedParagraphLeads);
            repeatedShortSentences = List.copyOf(repeatedShortSentences);
        }

        public boolean hasFragmentedNarration() {
            return narrativeParagraphCount >= 8 && (short12NarrativeRatio > 0.15 || longestShort15NarrativeRun >= 3);
        }

        public boolean hasEditorialSignals() {
            return hasFragmentedNarration() || !repeatedParagraphLeads.isEmpty() || !repeatedShortSentences.isEmpty();
        }

        public String renderSummary() {
            List<String> parts = new ArrayList<>();
            if (!repeatedParagraphLeads.isEmpty()) {
                parts.add("重复段首 " + formatRepeatedItems(repeatedParagraphLeads));
            }
            if (!repeatedShortSentences.isEmpty()) {
                parts.add("重复短句 " + formatRepeatedItems(repeatedShortSentences));
            }
            if (hasFragmentedNarration()) {
                parts.add(String.format("纯叙述单句碎段(<=12字) %.1f%%（%d/%d），最长连续(<=15字) %d 段",
                        short12NarrativeRatio * 100.0, short12NarrativeCount, narrativeParagraphCount,
                        longestShort15NarrativeRun));
            }
            return String.join("；", parts);
        }
    }

    /**
     * 按 anti-ai-tone.md 第九节口径做独立结构节奏观测：
     * 对白行仅计入总段数并打断连续短段，不参与纯叙述碎段统计，且不进入 Observations.issues 阻断门禁。
     */
    public static StructureObservations inspectStructure(String content) {
        if (content == null || content.isBlank()) {
            return new StructureObservations(0, 0, 0, 0.0, 0, List.of(), List.of());
        }
        int paragraphCount = 0;
        int narrativeParagraphCount = 0;
        int short12NarrativeCount = 0;
        int currentShort15Run = 0;
        int longestShort15NarrativeRun = 0;
        Map<String, Integer> leadCounts = new java.util.LinkedHashMap<>();

        for (String rawLine : content.split("\\r?\\n")) {
            String para = rawLine.strip();
            if (para.isEmpty()) {
                continue;
            }
            if (para.startsWith("#") || MARKDOWN_DIVIDER.matcher(para).matches()) {
                currentShort15Run = 0;
                continue;
            }
            paragraphCount++;
            if (containsAnyQuote(para)) {
                currentShort15Run = 0;
                continue;
            }
            narrativeParagraphCount++;
            String lead = paragraphLead(para);
            if (!lead.isEmpty()) {
                leadCounts.merge(lead, 1, Integer::sum);
            }
            int len = ChapterLengthPolicy.effectiveCharacterCount(para);
            boolean singleSentence = countSentences(para) <= 1;
            if (singleSentence && len <= 12) {
                short12NarrativeCount++;
            }
            if (singleSentence && len <= 15) {
                currentShort15Run++;
                if (currentShort15Run > longestShort15NarrativeRun) {
                    longestShort15NarrativeRun = currentShort15Run;
                }
            } else {
                currentShort15Run = 0;
            }
        }

        Map<String, Integer> shortSentenceCounts = new java.util.LinkedHashMap<>();
        for (Span narration : narrationSpans(content)) {
            for (String part : narration.text().split("(?<=[。！？!?])")) {
                String compact = part.replaceAll("\\s+", "");
                if (compact.isEmpty()) {
                    continue;
                }
                int len = ChapterLengthPolicy.effectiveCharacterCount(compact);
                if (len >= SHORT_SENTENCE_MIN_CHARS && len <= SHORT_SENTENCE_MAX_CHARS) {
                    shortSentenceCounts.merge(compact, 1, Integer::sum);
                }
            }
        }

        double ratio = narrativeParagraphCount == 0 ? 0.0
                : (double) short12NarrativeCount / narrativeParagraphCount;
        return new StructureObservations(
                paragraphCount,
                narrativeParagraphCount,
                short12NarrativeCount,
                ratio,
                longestShort15NarrativeRun,
                topRepeated(leadCounts),
                topRepeated(shortSentenceCounts));
    }

    private static boolean containsAnyQuote(String para) {
        for (int i = 0; i < para.length(); i++) {
            char c = para.charAt(i);
            if (c == '“' || c == '”' || c == '「' || c == '」' || c == '『' || c == '』' || c == '"') {
                return true;
            }
        }
        return false;
    }

    private static int countSentences(String para) {
        int count = 0;
        for (String clause : SENTENCE_END_SPLIT.split(para)) {
            if (!clause.isBlank()) {
                count++;
            }
        }
        return count;
    }

    private static String paragraphLead(String paragraph) {
        String cleaned = LEAD_TRIM.matcher(paragraph).replaceFirst("").replaceAll("\\s+", "");
        if (cleaned.length() < 2) {
            return "";
        }
        return cleaned.substring(0, Math.min(STRUCTURE_LEAD_WIDTH, cleaned.length()));
    }

    private static List<RepeatedItem> topRepeated(Map<String, Integer> counts) {
        return counts.entrySet().stream()
                .filter(e -> e.getValue() >= STRUCTURE_REPEATED_MIN_COUNT)
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(STRUCTURE_REPEATED_TOP)
                .map(e -> new RepeatedItem(e.getKey(), e.getValue()))
                .toList();
    }

    private static String formatRepeatedItems(List<RepeatedItem> items) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append("、");
            sb.append("「").append(items.get(i).text()).append("」×").append(items.get(i).count());
        }
        return sb.toString();
    }

    private static String firstAddedSample(List<String> original, List<String> revised) {
        Map<String, Integer> remaining = new HashMap<>();
        original.forEach(s -> remaining.merge(s, 1, Integer::sum));
        for (String sample : revised) {
            if (remaining.getOrDefault(sample, 0) == 0) return sample;
            remaining.merge(sample, -1, Integer::sum);
        }
        throw new IllegalStateException("修订稿缺少已计入的新增候选句");
    }
}
