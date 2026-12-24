package cn.novel.yonren.domain.novel.service.armory.memory;

import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


public final class OutlineSegmentParser {

    private static final String RANGE = "[-–—~～－]";
    private static final String NUMERAL = "(?:[0-9]+|[一二三四五六七八九十]+)";
    /** 先识别完整卷头（含括号备注），即使卷号/范围无效也不能把括号内章区间读成章段。 */
    private static final Pattern VOLUME_PATTERN = Pattern.compile(
            "【\\s*(?:卷\\s*(" + NUMERAL + ")|第\\s*(" + NUMERAL + ")\\s*卷)"
                    + "\\s*[·・:：]?\\s*([^】\\r\\n]*)】(?:\\s*[（(]([^）)\\r\\n]*)[）)])?");
    private static final Pattern SEGMENT_HEAD = Pattern.compile(
            "(?<![0-9])(?:第\\s*)?([0-9]+)\\s*" + RANGE + "\\s*(?:第\\s*)?([0-9]+)\\s*章");

    private static final String JOIN = "(?:" + RANGE + "|至|到)";
    private static final String YEAR_SUFFIX = "(?:\\s*(?:上半年|下半年|初|末|中|底|寒假|暑假|[春夏秋冬][季初末]?|[0-9]{1,2}月(?:[0-9]{1,2}[日号])?))?";
    private static final Pattern YEAR_RANGE = Pattern.compile(
            "([0-9]{4})(?:\\s*年" + YEAR_SUFFIX + ")?\\s*" + JOIN + "\\s*([0-9]{4})\\s*年" + YEAR_SUFFIX);
    private static final Pattern YEAR_BARE_RANGE = Pattern.compile(
            "([12][0-9]{3})\\s*" + JOIN + "\\s*([12][0-9]{3})(?![0-9章岁])");
    private static final Pattern YEAR_SINGLE = Pattern.compile("([0-9]{4})\\s*年" + YEAR_SUFFIX);
    private static final Pattern AGE_RANGE = Pattern.compile(
            "(" + NUMERAL + ")\\s*岁?\\s*" + JOIN + "\\s*(" + NUMERAL + ")\\s*岁");
    private static final Pattern AGE_SINGLE = Pattern.compile("(" + NUMERAL + ")\\s*岁");
    private static final Pattern TIME_GROUP = Pattern.compile("\\s*[（(]([^）)\\r\\n]*)[）)]");
    private static final Pattern METADATA_SEPARATOR = Pattern.compile("^[\\s|｜/、,，:：]+");
    private static final Pattern LEADING_MARK_PUNCT = Pattern.compile("^[\\s：:、,，.．]+");
    private static final int MAX_STAGE_TAG_LENGTH = 40;
    private static final String ERA_PREFIX_CHARS = "[^\\d〇零○一二三四五六七八九十百千元两\\s/｜|，,、.。:：;；·—\\-–~～－至到（）()\\[\\]【】]";
    private static final String ERA_NUM = "(?:[0-9]{1,6}|元|[〇零○一二三四五六七八九十百千两]+)";
    private static final Pattern ERA_RANGE = Pattern.compile(
            "(" + ERA_PREFIX_CHARS + "{1,6})\\s*(" + ERA_NUM + ")\\s*年?(?![级龄])" + YEAR_SUFFIX
                    + "\\s*" + JOIN + "\\s*(?:\\1\\s*)?(" + ERA_NUM + ")\\s*年(?![级龄])" + YEAR_SUFFIX);
    private static final Pattern ERA_SINGLE = Pattern.compile(
            "(" + ERA_PREFIX_CHARS + "{1,6})\\s*(" + ERA_NUM + ")\\s*年(?![级龄])" + YEAR_SUFFIX);

    private static final Map<String, Integer> CN_NUMERAL = Map.ofEntries(
            Map.entry("一", 1), Map.entry("二", 2), Map.entry("三", 3), Map.entry("四", 4),
            Map.entry("五", 5), Map.entry("六", 6), Map.entry("七", 7), Map.entry("八", 8),
            Map.entry("九", 9), Map.entry("十", 10));

    private OutlineSegmentParser() {
    }

    /** 卷骨架：卷号 + 卷名 + 章区间 */
    public record OutlineVolumeSkeleton(int volumeNo, String title, int startChapter, int endChapter) {
    }

    /**
     * 章段：章区间 + 时间标记（全部可缺省）+ 里程碑描述 + 可选阶段标签与自定义纪年。
     * timeLabel 保留原始时间标记，渲染时逐字引用不转译；stageTag 保留段首括号内的阶段/时间标签原文。
     */
    public record OutlineSegment(int startChapter, int endChapter, int volumeNo, String timeLabel,
                                 Integer yearStart, Integer yearEnd, Integer ageStart, Integer ageEnd,
                                 String milestone, String stageTag,
                                 String eraPrefix, Integer eraYearStart, Integer eraYearEnd) {
        public OutlineSegment {
            timeLabel = timeLabel == null ? "" : timeLabel;
            milestone = milestone == null ? "" : milestone;
            stageTag = stageTag == null ? "" : stageTag;
        }

        public OutlineSegment(int startChapter, int endChapter, int volumeNo, String timeLabel,
                              Integer yearStart, Integer yearEnd, Integer ageStart, Integer ageEnd,
                              String milestone) {
            this(startChapter, endChapter, volumeNo, timeLabel, yearStart, yearEnd, ageStart, ageEnd,
                    milestone, "", null, null, null);
        }
    }

    /** 解析产物：卷骨架 + 章段（各自可为空列表——空=大纲无可识别结构，消费端 fail-soft 豁免） */
    public record Outline(List<OutlineVolumeSkeleton> volumes, List<OutlineSegment> segments) {

        public static final Outline EMPTY = new Outline(List.of(), List.of());

        public boolean isEmpty() {
            return volumes.isEmpty() && segments.isEmpty();
        }

        /** 未落在作者明确卷范围内时不外推卷号。 */
        public OutlineVolumeSkeleton volumeFor(int chapterNo) {
            for (OutlineVolumeSkeleton volume : volumes) {
                if (chapterNo >= volume.startChapter() && chapterNo <= volume.endChapter()) {
                    return volume;
                }
            }
            return null;
        }

        /** 定位章号所在段；超出大纲覆盖（含章号大于最末段）返回 null——调用方不得拿别的段冒充 */
        public OutlineSegment segmentFor(int chapterNo) {
            for (OutlineSegment s : segments) {
                if (chapterNo >= s.startChapter() && chapterNo <= s.endChapter()) {
                    return s;
                }
            }
            return null;
        }
    }

    /** 原文切分片段：保留源文本精确起止位置，供窗口裁剪直接切原文而不重写作者语句。 */
    public record RawSegmentSpan(int startChapter, int endChapter, int volumeNo, int startPos, int endPos) {
    }

    /** 原文卷切分片段：保留卷头与卷内说明在源文本中的精确起止位置。 */
    public record RawVolumeSpan(int volumeNo, String title, int startChapter, int endChapter,
                                int headerStart, int headerEnd, int bodyEnd) {
    }

    /** 原文结构视图：供章节目标窗口化复用同一套卷/段解析，避免两套正则口径分叉。 */
    public record RawOutlineSpans(int prefaceEnd, List<RawVolumeSpan> volumes, List<RawSegmentSpan> segments) {
        public static final RawOutlineSpans EMPTY = new RawOutlineSpans(0, List.of(), List.of());

        public boolean isEmpty() {
            return volumes.isEmpty() && segments.isEmpty();
        }
    }

    /** 解析原文卷头与章段位置（复用与 {@link #parse} 完全一致的卷头/章段识别规则）。 */
    public static RawOutlineSpans parseRawSpans(String chapterGoal) {
        if (StringUtils.isBlank(chapterGoal)) {
            return RawOutlineSpans.EMPTY;
        }
        record Token(int pos, int end, boolean isVolume, OutlineVolumeSkeleton volume, int startChapter, int endChapter) {
        }
        List<Token> tokens = new ArrayList<>();
        Matcher vm = VOLUME_PATTERN.matcher(chapterGoal);
        char[] masked = chapterGoal.toCharArray();
        while (vm.find()) {
            java.util.Arrays.fill(masked, vm.start(), vm.end(), ' ');
            Integer volNo = readNumeral(vm.group(1) != null ? vm.group(1) : vm.group(2));
            Matcher range = SEGMENT_HEAD.matcher(StringUtils.defaultString(vm.group(4)).stripLeading());
            OutlineVolumeSkeleton volume = null;
            if (volNo != null && volNo > 0 && range.lookingAt()) {
                Integer start = readNumeral(range.group(1));
                Integer end = readNumeral(range.group(2));
                if (validRange(start, end)) {
                    volume = new OutlineVolumeSkeleton(volNo, vm.group(3).strip(), start, end);
                }
            }
            tokens.add(new Token(vm.start(), vm.end(), true, volume, 0, 0));
        }
        Matcher sm = SEGMENT_HEAD.matcher(new String(masked));
        while (sm.find()) {
            Integer start = readNumeral(sm.group(1));
            Integer end = readNumeral(sm.group(2));
            if (validRange(start, end)) {
                tokens.add(new Token(sm.start(), sm.end(), false, null, start, end));
            }
        }
        if (tokens.isEmpty()) {
            return RawOutlineSpans.EMPTY;
        }
        tokens.sort(Comparator.comparingInt(Token::pos));

        int prefaceEnd = tokens.get(0).pos();
        List<RawVolumeSpan> volumes = new ArrayList<>();
        List<RawSegmentSpan> segments = new ArrayList<>();
        OutlineVolumeSkeleton current = null;
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.isVolume()) {
                current = token.volume();
                if (current != null) {
                    int nextVolPos = chapterGoal.length();
                    for (int j = i + 1; j < tokens.size(); j++) {
                        if (tokens.get(j).isVolume()) {
                            nextVolPos = tokens.get(j).pos();
                            break;
                        }
                    }
                    int firstSegInVol = nextVolPos;
                    for (int j = i + 1; j < tokens.size() && tokens.get(j).pos() < nextVolPos; j++) {
                        if (!tokens.get(j).isVolume()) {
                            firstSegInVol = tokens.get(j).pos();
                            break;
                        }
                    }
                    volumes.add(new RawVolumeSpan(current.volumeNo(), current.title(),
                            current.startChapter(), current.endChapter(), token.pos(), firstSegInVol, nextVolPos));
                }
                continue;
            }
            int bodyEnd = i + 1 < tokens.size() ? tokens.get(i + 1).pos() : chapterGoal.length();
            int volumeNo = current != null && token.startChapter() >= current.startChapter()
                    && token.endChapter() <= current.endChapter() ? current.volumeNo() : 0;
            segments.add(new RawSegmentSpan(token.startChapter(), token.endChapter(), volumeNo, token.pos(), bodyEnd));
        }
        return volumes.isEmpty() && segments.isEmpty() ? RawOutlineSpans.EMPTY
                : new RawOutlineSpans(prefaceEnd, List.copyOf(volumes), List.copyOf(segments));
    }

    /** 解析入口：null/空白返回 {@link Outline#EMPTY}；解析不出的片段跳过 */
    public static Outline parse(String chapterGoal) {
        if (StringUtils.isBlank(chapterGoal)) {
            return Outline.EMPTY;
        }
        List<OutlineVolumeSkeleton> volumes = new ArrayList<>();
        List<OutlineSegment> segments = new ArrayList<>();
        record Token(int pos, int end, boolean isVolume, OutlineVolumeSkeleton volume, int startChapter, int endChapter) {
        }
        List<Token> tokens = new ArrayList<>();
        Matcher vm = VOLUME_PATTERN.matcher(chapterGoal);
        char[] masked = chapterGoal.toCharArray();
        while (vm.find()) {
            java.util.Arrays.fill(masked, vm.start(), vm.end(), ' ');
            Integer volNo = readNumeral(vm.group(1) != null ? vm.group(1) : vm.group(2));
            Matcher range = SEGMENT_HEAD.matcher(StringUtils.defaultString(vm.group(4)).stripLeading());
            OutlineVolumeSkeleton volume = null;
            if (volNo != null && volNo > 0 && range.lookingAt()) {
                Integer start = readNumeral(range.group(1));
                Integer end = readNumeral(range.group(2));
                if (validRange(start, end)) {
                    volume = new OutlineVolumeSkeleton(volNo, vm.group(3).strip(), start, end);
                }
            }
            // 不可解析的卷头仍截断上一段的正文，也不继承上一卷的归属。
            tokens.add(new Token(vm.start(), vm.end(), true, volume, 0, 0));
        }
        Matcher sm = SEGMENT_HEAD.matcher(new String(masked));
        while (sm.find()) {
            Integer start = readNumeral(sm.group(1));
            Integer end = readNumeral(sm.group(2));
            if (validRange(start, end)) {
                tokens.add(new Token(sm.start(), sm.end(), false, null, start, end));
            }
        }
        tokens.sort(Comparator.comparingInt(Token::pos));

        OutlineVolumeSkeleton current = null;
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.isVolume()) {
                current = token.volume();
                if (current != null) {
                    volumes.add(current);
                }
                continue;
            }
            int bodyEnd = i + 1 < tokens.size() ? tokens.get(i + 1).pos() : chapterGoal.length();
            TimeMark mark = parseTimeMark(chapterGoal.substring(token.end(), bodyEnd));
            int volumeNo = current != null && token.startChapter() >= current.startChapter()
                    && token.endChapter() <= current.endChapter() ? current.volumeNo() : 0;
            segments.add(new OutlineSegment(token.startChapter(), token.endChapter(), volumeNo,
                    mark.label(), mark.yearStart(), mark.yearEnd(), mark.ageStart(), mark.ageEnd(), mark.milestone(),
                    mark.stageTag(), mark.eraPrefix(), mark.eraYearStart(), mark.eraYearEnd()));
        }
        return volumes.isEmpty() && segments.isEmpty() ? Outline.EMPTY
                : new Outline(List.copyOf(volumes), List.copyOf(segments));
    }

    /** 时间标记提取结果：label 保留原文供渲染，数值与自定义纪年供进度对齐计算（均可空） */
    private record TimeMark(String label, Integer yearStart, Integer yearEnd,
                            Integer ageStart, Integer ageEnd, String milestone,
                            String stageTag, String eraPrefix, Integer eraYearStart, Integer eraYearEnd) {
    }

    private record NumericMark(Integer start, Integer end, int consumed) {
    }

    private record EraMark(String prefix, Integer start, Integer end) {
    }

    /** 只取段头旁的元数据；后文的年份、年龄是里程碑内容，不用来覆盖段首时序。 */
    private static TimeMark parseTimeMark(String body) {
        String text = LEADING_MARK_PUNCT.matcher(body).replaceFirst("");
        int consumed = 0;
        NumericMark year;
        NumericMark age = null;
        String stageTag = "";
        EraMark era = null;
        Matcher group = TIME_GROUP.matcher(text);
        if (group.lookingAt()) {
            String metadata = group.group(1).strip();
            year = matchYear(metadata, true);
            String agePart = year == null ? metadata : METADATA_SEPARATOR.matcher(
                    metadata.substring(year.consumed())).replaceFirst("");
            age = matchAge(agePart, true);
            if (year != null || age != null) {
                consumed = group.end();
                stageTag = metadata;
            } else if (!metadata.isEmpty() && metadata.length() <= MAX_STAGE_TAG_LENGTH) {
                stageTag = metadata;
                era = matchEra(metadata, false);
            }
        } else {
            year = matchYear(text, false);
            if (year != null) {
                consumed = year.consumed();
            } else {
                era = matchEra(text, true);
            }
        }
        // 旧格式为「2005-2006年（7-8岁）」，年份与年龄分在两个标记中。
        if (year != null && age == null && group.region(consumed, text.length()).lookingAt()) {
            String secondMeta = group.group(1).strip();
            age = matchAge(secondMeta, true);
            if (age != null) {
                consumed = group.end();
                if (stageTag.isEmpty()) {
                    stageTag = secondMeta;
                }
            } else if (stageTag.isEmpty() && !secondMeta.isEmpty() && secondMeta.length() <= MAX_STAGE_TAG_LENGTH) {
                stageTag = secondMeta;
            }
        }
        String label = text.substring(0, consumed).strip();
        String milestone = LEADING_MARK_PUNCT.matcher(text.substring(consumed)).replaceFirst("").strip();
        return new TimeMark(label, year == null ? null : year.start(), year == null ? null : year.end(),
                age == null ? null : age.start(), age == null ? null : age.end(), milestone,
                stageTag, era == null ? null : era.prefix(),
                era == null ? null : era.start(), era == null ? null : era.end());
    }

    private static EraMark matchEra(String text, boolean anchorStart) {
        if (StringUtils.isBlank(text)) {
            return null;
        }
        Matcher range = ERA_RANGE.matcher(text);
        if (anchorStart ? range.lookingAt() : range.find()) {
            Integer start = parseEraNumber(range.group(2));
            Integer end = parseEraNumber(range.group(3));
            if (start != null && end != null && start > 0 && end >= start) {
                return new EraMark(range.group(1).strip(), start, end);
            }
        }
        Matcher single = ERA_SINGLE.matcher(text);
        if (anchorStart ? single.lookingAt() : single.find()) {
            Integer start = parseEraNumber(single.group(2));
            if (start != null && start > 0) {
                return new EraMark(single.group(1).strip(), start, start);
            }
        }
        return null;
    }

    /**
     * 在自由文本中解析指定自定义纪年前缀的年份序数（如 eraPrefix="天启" 匹配 "天启二年秋" -> 2）。
     * 与段首自定义纪年解析同源，避免大纲与实写口径分裂。
     */
    public static Integer parseEraYear(String text, String eraPrefix) {
        if (StringUtils.isBlank(text) || StringUtils.isBlank(eraPrefix)) {
            return null;
        }
        Pattern p = Pattern.compile(Pattern.quote(eraPrefix.strip()) + "\\s*(" + ERA_NUM + ")\\s*年(?![级龄])");
        Matcher m = p.matcher(text);
        while (m.find()) {
            Integer year = parseEraNumber(m.group(1));
            if (year != null && year > 0) {
                return year;
            }
        }
        return null;
    }

    /** 解析自定义纪年序数：支持「元」=1、阿拉伯数字、中文位值式（一百二十/三百零五）及逐位式。 */
    public static Integer parseEraNumber(String raw) {
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        String value = raw.strip();
        if ("元".equals(value)) {
            return 1;
        }
        if (value.matches("[0-9]{1,6}")) {
            try {
                int parsed = Integer.parseInt(value);
                return parsed > 0 ? parsed : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        Integer simple = chineseNumeral(value);
        if (simple != null) {
            return simple;
        }
        boolean positional = value.indexOf('千') >= 0 || value.indexOf('百') >= 0 || value.indexOf('十') >= 0;
        if (positional) {
            int total = 0;
            Integer pending = null;
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c == '千') {
                    total += (pending == null ? 1 : pending) * 1000;
                    pending = null;
                } else if (c == '百') {
                    total += (pending == null ? 1 : pending) * 100;
                    pending = null;
                } else if (c == '十') {
                    total += (pending == null ? 1 : pending) * 10;
                    pending = null;
                } else {
                    Integer d = cnEraDigit(c);
                    if (d == null) {
                        return null;
                    }
                    if (d == 0) {
                        if (pending != null) {
                            total += pending;
                            pending = null;
                        }
                    } else {
                        if (pending != null) {
                            return null;
                        }
                        pending = d;
                    }
                }
            }
            if (pending != null) {
                total += pending;
            }
            return total > 0 ? total : null;
        }
        // 纯中文逐位式（如「三〇五」-> 305）
        if (value.length() > 6) {
            return null;
        }
        int total = 0;
        for (int i = 0; i < value.length(); i++) {
            Integer d = cnEraDigit(value.charAt(i));
            if (d == null) {
                return null;
            }
            total = total * 10 + d;
        }
        return total > 0 ? total : null;
    }

    private static Integer cnEraDigit(char c) {
        return switch (c) {
            case '〇', '零', '○' -> 0;
            case '一' -> 1;
            case '二', '两' -> 2;
            case '三' -> 3;
            case '四' -> 4;
            case '五' -> 5;
            case '六' -> 6;
            case '七' -> 7;
            case '八' -> 8;
            case '九' -> 9;
            default -> null;
        };
    }

    private static NumericMark matchYear(String text, boolean allowBareRange) {
        Matcher range = YEAR_RANGE.matcher(text);
        if (range.lookingAt()) {
            return new NumericMark(Integer.valueOf(range.group(1)), Integer.valueOf(range.group(2)), range.end());
        }
        Matcher single = YEAR_SINGLE.matcher(text);
        if (single.lookingAt()) {
            int year = Integer.parseInt(single.group(1));
            return new NumericMark(year, year, single.end());
        }
        if (allowBareRange) {
            Matcher bare = YEAR_BARE_RANGE.matcher(text);
            if (bare.lookingAt()) {
                int start = Integer.parseInt(bare.group(1));
                int end = Integer.parseInt(bare.group(2));
                if (end >= start) {
                    return new NumericMark(start, end, bare.end());
                }
            }
        }
        return null;
    }

    private static NumericMark matchAge(String text, boolean allowDescriptiveEnd) {
        Matcher range = AGE_RANGE.matcher(text);
        if (range.lookingAt()) {
            Integer start = readNumeral(range.group(1));
            Integer end = readNumeral(range.group(2));
            return start == null || end == null ? null : new NumericMark(start, end, range.end());
        }
        Matcher single = AGE_SINGLE.matcher(text);
        if (single.lookingAt()) {
            Integer start = readNumeral(single.group(1));
            // 「4岁至小学中期」只给了起始岁数；不要把文字终点伪装成精确年龄。
            String suffix = text.substring(single.end()).stripLeading();
            Integer end = allowDescriptiveEnd && (suffix.startsWith("至") || suffix.startsWith("到")) ? null : start;
            return start == null ? null : new NumericMark(start, end, single.end());
        }
        return null;
    }

    private static boolean validRange(Integer start, Integer end) {
        return start != null && end != null && start > 0 && end >= start;
    }

    private static Integer readNumeral(String value) {
        if (StringUtils.isEmpty(value)) {
            return null;
        }
        if (value.charAt(0) < '0' || value.charAt(0) > '9') {
            return chineseNumeral(value);
        }
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /** 中文数字 → 序号（一~九十九；无法解析返回 null） */
    public static Integer chineseNumeral(String cn) {
        if (cn == null || cn.isEmpty()) {
            return null;
        }
        Integer n = CN_NUMERAL.get(cn);
        if (n != null) {
            return n;
        }
        if (cn.length() == 2) {
            if (cn.startsWith("十")) {
                Integer ones = CN_NUMERAL.get(cn.substring(1));
                return ones == null || ones >= 10 ? null : 10 + ones;
            }
            if (cn.endsWith("十")) {
                Integer tens = CN_NUMERAL.get(cn.substring(0, 1));
                return tens == null || tens < 2 || tens >= 10 ? null : tens * 10;
            }
            return null;
        }
        if (cn.length() == 3 && cn.charAt(1) == '十') {
            Integer tens = CN_NUMERAL.get(cn.substring(0, 1));
            Integer ones = CN_NUMERAL.get(cn.substring(2));
            if (tens != null && tens >= 2 && tens < 10 && ones != null && ones < 10) {
                return tens * 10 + ones;
            }
        }
        return null;
    }
}
