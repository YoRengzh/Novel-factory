package cn.novel.yonren.domain.novel.model.valobj.plan;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import org.apache.commons.lang3.StringUtils;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 故事日期：可比较的绝对日期值 + 自由文本的解析口径。
 */
public final class StoryDate implements Comparable<StoryDate> {

    private static final Pattern YMD = Pattern.compile("(\\d{4})\\s*年\\s*(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*[日号]");
    private static final Pattern YM = Pattern.compile("(\\d{4})\\s*年\\s*(\\d{1,2})\\s*月");
    /**
     * 月日写法：N月M日。**必须排除"某日/某月"**——"七月某日"是模糊表述（不定位具体日期），
     * 若被当成 7 月固定日期解析，会拿链上基准年份拼出一个看似合理实则编造的日期
     * 模糊日期宁可返回 null 跳过验收，也不产出假值。
     */
    private static final Pattern MD = Pattern.compile("(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*[日号]");
    /**
     * 推进量：N 天 / N 周 / N 个月，或带时长前后缀的 N 日或 N 月（"3日后""推进5日""隔2日"）。
     * 严禁把单独的日历日期（"19日清晨"）误当成 "+19天"。
     */
    private static final Pattern ADVANCE = Pattern.compile(
            "(?<![第\\d〇零一二两三四五六七八九十百千万])(\\d{1,4}|[一二两三四五六七八九十]{1,3})\\s*(天|周|个月)(?!后\\s*[上下]旬)"
                    + "|(?<![第\\d〇零一二两三四五六七八九十百千万])(\\d{1,4}|[一二两三四五六七八九十]{1,3})\\s*(日|月)(?=\\s*(?:后(?![上下]旬)|之后|以后|内|左右|多))"
                    + "|(?:推进|经过|过去|隔了|隔|过了|相隔|耗时)\\s*(\\d{1,4}|[一二两三四五六七八九十]{1,3})\\s*(日|月)");
    /** 相对表述：次日 / 第二天 / 当晚 / 同日 / 当日 / 隔日 / 翌日 / 次晨 */
    private static final Pattern REL_NEXT_DAY = Pattern.compile("(次日|第二天|隔日|翌日|转天|次晨)");
    private static final Pattern REL_SAME_DAY = Pattern.compile("(同日|当日|当晚|当天|是日)");
    /** 否定跨夜/否定次日语境：命中时不将“次日/跨夜”按推进一天处理 */
    private static final Pattern NEGATED_OVERNIGHT = Pattern.compile(
            "(?:没有|未|并未|并非|不是|不算|不曾|还未|尚未|并不)\\s*(?:跨夜|过夜|到次日|至次日|到第二天|至第二天|到次晨|至次晨|到次日清晨|至次日清晨)");
    /** 区间终点段："2002年5月18日深夜至5月19日清晨" / "5月18日晚到次日清晨" */
    private static final Pattern RANGE_END_SEGMENT = Pattern.compile("(?:至|到|跨至|直到|延续至|延续到)\\s*([^，,。；;]+)");
    /** 显式起点标记："从 7 月 3 日推进 4 天" / "从7月3日至7月9日" */
    private static final Pattern START_DATE_PREFIX = Pattern.compile(
            "(?:从|自|由)\\s*((?:\\d{4}\\s*年\\s*)?\\d{1,2}\\s*月(?:\\s*\\d{1,2}\\s*[日号]?)?)(.*)$");
    /** 省略年月的日历日（用于区间终点，如 "2002年5月18日晚至19日清晨" 里的 "19日"） */
    private static final Pattern DAY_ONLY = Pattern.compile(
            "^\\s*(\\d{1,2})\\s*[日号](?!\\s*(?:后|之后|以后|内|左右|多))");
    /** 模糊日期（不可定位）："七月某日""某月中旬""次年春天"——一律不解析，宁 null 不编造 */
    private static final Pattern FUZZY_DATE = Pattern.compile("(某日|某月|某天|次年|翌年|第二年春|开春|春天|夏天|秋天|冬天|初春|盛夏|深秋|隆冬)");
    /** 架空历法/非公历月名（无四位公历年份时不强造公历日期） */
    private static final Pattern FICTIONAL_CALENDAR = Pattern.compile("(?:圣历|霜月|雪月|花月|星月|纪元\\s*[一二三四五六七八九十零\\d]+年)");

    /** 统一日期区间解析结果（计划与摘要共用同一口径）。 */
    public record DateRange(StoryDate start, StoryDate end, boolean reliable, String basis) {
        public static final DateRange EMPTY = new DateRange(null, null, false, "NONE");
    }

    private final LocalDate date;

    private StoryDate(LocalDate date) {
        this.date = date;
    }

    /**
     * 构造：月/日超界时钳到该月的合法范围（模型偶尔写"13月""2月30日"），
     * 避免解析异常打断整批。按真实历法取当月天数，不做"每月 28/30 天"的粗糙截断——
     * 那会让 7 月 30 日、31 日这类正常日期被静默改写。
     */
    public static StoryDate of(int year, int month, int day) {
        int y = clamp(year, 1, 9999);
        int m = clamp(month, 1, 12);
        int maxDay = LocalDate.of(y, m, 1).lengthOfMonth();
        return new StoryDate(LocalDate.of(y, m, clamp(day, 1, maxDay)));
    }

    /** 严格公历校验构造：非法日期（如 4 月 31 日、平年 2 月 29 日）返回 null，不静默纠偏。 */
    public static StoryDate ofStrict(int year, int month, int day) {
        if (year < 1 || year > 9999 || month < 1 || month > 12) {
            return null;
        }
        int maxDay = LocalDate.of(year, month, 1).lengthOfMonth();
        if (day < 1 || day > maxDay) {
            return null;
        }
        return new StoryDate(LocalDate.of(year, month, day));
    }

    public boolean isBefore(StoryDate other) {
        return other != null && date.isBefore(other.date);
    }

    public static boolean hasNegatedOvernight(String text) {
        return StringUtils.isNotBlank(text) && NEGATED_OVERNIGHT.matcher(text).find();
    }

    public int year() {
        return date.getYear();
    }

    public int month() {
        return date.getMonthValue();
    }

    public int day() {
        return date.getDayOfMonth();
    }

    /** 与另一日期的天数差（本日期 − 另一日期）；负数表示本日期更早 */
    public int daysUntil(StoryDate other) {
        return other == null ? 0 : (int) ChronoUnit.DAYS.between(date, other.date);
    }

    @Override
    public int compareTo(StoryDate other) {
        return other == null ? 1 : date.compareTo(other.date);
    }

    public boolean isAfter(StoryDate other) {
        return other != null && date.isAfter(other.date);
    }

    public StoryDate plusDays(int days) {
        return days == 0 ? this : new StoryDate(date.plusDays(days));
    }

    public StoryDate plusMonths(int months) {
        return months == 0 ? this : new StoryDate(date.plusMonths(months));
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof StoryDate d && date.equals(d.date);
    }

    @Override
    public int hashCode() {
        return date.hashCode();
    }

    @Override
    public String toString() {
        return date.getYear() + "年" + date.getMonthValue() + "月" + date.getDayOfMonth() + "日";
    }

    /**
     * 解析自由文本里的**绝对日期**：完整年月日优先，其次年月（日按 1 号）、再次月日（年按基准补）。
     * 取不到返回 null——调用方据此走相对推算或判"无法验收"，不臆造。
     *
     * **模糊日期一律不收**："七月某日""某月中旬""次年春天"这类表述不含可定位的数字，
     * 收下等于编造。宁可 null 让该章跳过验收。
     *
     * @param base 补全缺省年份用的基准（月日写法常见于同一年的上下文）；可为 null
     */
    public static StoryDate parseAbsolute(String text, StoryDate base) {
        if (StringUtils.isBlank(text) || FUZZY_DATE.matcher(text).find()) {
            return null;
        }
        Matcher ymd = YMD.matcher(text);
        if (ymd.find()) {
            return ofStrict(num(ymd.group(1)), num(ymd.group(2)), num(ymd.group(3)));
        }
        Matcher ym = YM.matcher(text);
        if (ym.find()) {
            return ofStrict(num(ym.group(1)), num(ym.group(2)), 1);
        }
        if (FICTIONAL_CALENDAR.matcher(text).find()) {
            return null;
        }
        Matcher md = MD.matcher(text);
        if (md.find()) {
            if (base == null) {
                return null;
            }
            return ofStrict(base.year(), num(md.group(1)), num(md.group(2)));
        }
        return null;
    }

    /**
     * 统一日期区间解析（计划 {@code timeAdvance} 与摘要 {@code timePoint} 共用）：
     * 先区分公历日期与相对时长，支持显式起点+推进、省略年月终点（如"至19日"）、跨年终点（如"12月31日至1月1日"）与相对终点（如"至次日清晨"），
     * 拒绝非法历法日期（4月31日/平年2月29日）、架空历法及否定跨夜语境。
     */
    public static DateRange parseRange(String text, StoryDate base) {
        if (StringUtils.isBlank(text) || FUZZY_DATE.matcher(text).find()) {
            return DateRange.EMPTY;
        }
        if (FICTIONAL_CALENDAR.matcher(text).find() && !YMD.matcher(text).find() && !YM.matcher(text).find()) {
            return DateRange.EMPTY;
        }
        Matcher startPrefix = START_DATE_PREFIX.matcher(text);
        if (startPrefix.find()) {
            StoryDate start = parseAbsolute(startPrefix.group(1), base);
            if (start == null) {
                return DateRange.EMPTY;
            }
            String rest = startPrefix.group(2);
            StoryDate endFromSegment = resolveRangeEndSegment(rest, start);
            if (endFromSegment != null) {
                return new DateRange(start, endFromSegment, true, "START_TO_TARGET");
            }
            StoryDate advanced = advanceFromRelative(rest, start);
            if (advanced != null) {
                return new DateRange(start, advanced, true, "START_PLUS_RELATIVE");
            }
            return new DateRange(start, null, false, "START_ONLY_NO_TARGET");
        }

        Matcher rangeMatcher = RANGE_END_SEGMENT.matcher(text);
        if (rangeMatcher.find()) {
            String beforeEnd = text.substring(0, rangeMatcher.start());
            StoryDate start = parseAbsolute(beforeEnd, base);
            StoryDate anchor = start != null ? start : base;
            StoryDate rangeEnd = null;
            String basis = "RANGE_END";
            rangeMatcher.reset();
            while (rangeMatcher.find()) {
                StoryDate candidate = resolveEndSegmentSingle(rangeMatcher.group(1), anchor, hasNegatedOvernight(text));
                if (candidate != null) {
                    rangeEnd = candidate;
                    anchor = candidate;
                    basis = start != null ? "EXPLICIT_RANGE" : "ANCHORED_RANGE_END";
                }
            }
            if (rangeEnd != null) {
                return new DateRange(start, rangeEnd, true, basis);
            }
            if (start != null) {
                return new DateRange(start, start, true, "START_FALLBACK");
            }
            return DateRange.EMPTY;
        }

        StoryDate absolute = parseAbsolute(text, base);
        if (absolute != null) {
            return new DateRange(absolute, absolute, true, "ABSOLUTE");
        }
        StoryDate relative = advanceFromRelative(text, base);
        if (relative != null) {
            return new DateRange(base, relative, true, "RELATIVE");
        }
        return DateRange.EMPTY;
    }

    private static StoryDate resolveRangeEndSegment(String text, StoryDate anchor) {
        if (StringUtils.isBlank(text)) {
            return null;
        }
        boolean negated = hasNegatedOvernight(text);
        Matcher matcher = RANGE_END_SEGMENT.matcher(text);
        StoryDate end = null;
        StoryDate cur = anchor;
        while (matcher.find()) {
            StoryDate candidate = resolveEndSegmentSingle(matcher.group(1), cur, negated);
            if (candidate != null) {
                end = candidate;
                cur = candidate;
            }
        }
        return end;
    }

    private static StoryDate resolveEndSegmentSingle(String segment, StoryDate anchor, boolean negatedOvernight) {
        if (StringUtils.isBlank(segment) || FUZZY_DATE.matcher(segment).find()) {
            return null;
        }
        // 1. 完整年月日或年月
        Matcher ymd = YMD.matcher(segment);
        if (ymd.find()) {
            return ofStrict(num(ymd.group(1)), num(ymd.group(2)), num(ymd.group(3)));
        }
        Matcher ym = YM.matcher(segment);
        if (ym.find()) {
            return ofStrict(num(ym.group(1)), num(ym.group(2)), 1);
        }
        // 2. 省略年份的月日（支持跨年：如 2002年12月31日晚至1月1日 -> 2003年1月1日）
        Matcher md = MD.matcher(segment);
        if (md.find()) {
            if (anchor == null) {
                return null;
            }
            int month = num(md.group(1));
            int day = num(md.group(2));
            int year = anchor.year();
            StoryDate sameYear = ofStrict(year, month, day);
            if (sameYear == null) {
                // 可能是闰年跨年（如 2003-12-31 至 2月29日）
                if (month < anchor.month() || (month == anchor.month() && day < anchor.day())) {
                    return ofStrict(year + 1, month, day);
                }
                return null;
            }
            if (sameYear.isBefore(anchor)) {
                return ofStrict(year + 1, month, day);
            }
            return sameYear;
        }
        // 3. 省略年月的日历日（如 "2002年5月18日晚至19日清晨" 的 "19日"，支持跨月）
        Matcher dayOnly = DAY_ONLY.matcher(segment);
        if (dayOnly.find()) {
            if (anchor == null) {
                return null;
            }
            int day = num(dayOnly.group(1));
            if (day >= anchor.day()) {
                return ofStrict(anchor.year(), anchor.month(), day);
            }
            LocalDate nextMonth = LocalDate.of(anchor.year(), anchor.month(), 1).plusMonths(1);
            return ofStrict(nextMonth.getYear(), nextMonth.getMonthValue(), day);
        }
        // 4. 相对终点（如 "次日清晨" / "次晨" / "3天后"）；否定跨夜语境下不按次日推进
        if (negatedOvernight && REL_NEXT_DAY.matcher(segment).find()) {
            return null;
        }
        return advanceFromRelative(segment, anchor);
    }

    /**
     * 解析自由文本中**区间结束端**的绝对日期（委托统一解析器 {@link #parseRange(String, StoryDate)}）。
     */
    public static StoryDate parseRangeEnd(String text, StoryDate base) {
        return parseRange(text, base).end();
    }

    /**
     * 沿链推算摘要时点的绝对日期。
     *
     * 为什么必须沿链：摘要 {@code timePoint} 有 127/242 章不含年份（"次日""承接上章同日"
     * "搬家当日傍晚"），单独看无法定位。但这些表述的语义恰好是**相对上一章**的增量，
     * 从最近一个已知绝对日期的章节向后滚，就能把整条链还原成绝对日期。
     *
     * 推算规则（从严到宽，命中即停）：
     *
     *   · 自身含绝对日期 → 直接采用（链的锚点）；
     *   · "同日/当日/当晚" → 沿用上一章日期（不推进）；
     *   · "次日/第二天/隔日/翌日" → 上一章 + 1 天；
     *   · "N 天后/N 周后" → 上一章 + 相应天数；
     *   · 以上都不中 → 保持 null（**不臆造推进**）。
     *
     *
     * @return 与入参等长的日期列表，无法定位的位次为 null（保留 null 而不是填假值，
     *         调用方据此跳过该章的验收，避免拿编造的日期去判违规）
     */
    public static List<StoryDate> resolveChain(List<ChapterSummaryEntity> summaries) {
        if (summaries == null || summaries.isEmpty()) {
            return List.of();
        }
        List<StoryDate> resolved = new ArrayList<>(summaries.size());
        StoryDate last = null;
        for (ChapterSummaryEntity summary : summaries) {
            StoryDate current = summary == null ? null : parseRangeEnd(summary.getTimePoint(), last);
            if (current == null && last != null && summary != null) {
                current = advanceFromRelative(summary.getTimePoint(), last);
            }
            resolved.add(current);
            if (current != null) {
                last = current;
            }
        }
        return resolved;
    }

    /** 相对表述 → 基于上一章日期推算；无法判定返回 null（不猜）。模糊表述（"某日""次年"）及否定跨夜同样拒绝 */
    public static StoryDate advanceFromRelative(String text, StoryDate base) {
        if (StringUtils.isBlank(text) || base == null || FUZZY_DATE.matcher(text).find()) {
            return null;
        }
        if (REL_SAME_DAY.matcher(text).find()) {
            return base;
        }
        if (!hasNegatedOvernight(text) && REL_NEXT_DAY.matcher(text).find()) {
            return base.plusDays(1);
        }
        Matcher adv = ADVANCE.matcher(text);
        if (adv.find()) {
            String numStr = adv.group(1) != null ? adv.group(1)
                    : (adv.group(3) != null ? adv.group(3) : adv.group(5));
            String unit = adv.group(2) != null ? adv.group(2)
                    : (adv.group(4) != null ? adv.group(4) : adv.group(6));
            int n = parseCount(numStr);
            if (n <= 0 || unit == null) {
                return null;
            }
            if (unit.endsWith("周")) {
                return base.plusDays(n * 7);
            }
            if (unit.endsWith("月")) {
                return base.plusMonths(n);
            }
            return base.plusDays(n);
        }
        return null;
    }

    private static int num(String s) {
        return Integer.parseInt(s);
    }

    private static int parseCount(String s) {
        if (StringUtils.isBlank(s)) {
            return 0;
        }
        if (s.matches("\\d+")) {
            return Integer.parseInt(s);
        }
        return cnNumber(s);
    }

    /** 中文数字 → int（一~九十九，支持“两”）；无法解析返回 0 */
    private static int cnNumber(String cn) {
        if (StringUtils.isBlank(cn)) {
            return 0;
        }
        if ("两".equals(cn)) {
            return 2;
        }
        String digits = "〇一二三四五六七八九";
        if (cn.length() == 1) {
            int idx = digits.indexOf(cn);
            return idx < 0 ? 0 : idx;
        }
        if (cn.equals("十")) {
            return 10;
        }
        int tenIdx = cn.indexOf('十');
        if (tenIdx >= 0) {
            int tens = tenIdx == 0 ? 1 : digits.indexOf(cn.charAt(0));
            int ones = tenIdx == cn.length() - 1 ? 0 : digits.indexOf(cn.charAt(cn.length() - 1));
            return (tens < 0 ? 0 : tens) * 10 + (ones < 0 ? 0 : ones);
        }
        return 0;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
