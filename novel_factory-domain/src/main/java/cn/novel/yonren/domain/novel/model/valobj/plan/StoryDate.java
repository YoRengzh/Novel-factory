package cn.novel.yonren.domain.novel.model.valobj.plan;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import org.apache.commons.lang3.StringUtils;

import java.time.DayOfWeek;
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
    private static final Pattern FICTIONAL_CALENDAR = Pattern.compile(
            "(?:圣历|霜月|雪月|花月|星月|纪元\\s*[一二三四五六七八九十零〇\\d]+年"
                    + "|(?!公历|西历|阳历|新历|农历|日历|黄历)[\\p{IsHan}]{1,4}历\\s*(?:元|[0-9〇零一二两三四五六七八九十百千]{1,7})\\s*年)");
    /** 农历特征词：命中时不将中文月日误当公历解析 */
    private static final Pattern LUNAR_MARKERS = Pattern.compile(
            "(?:正月|腊月|冬月|初[一二三四五六七八九十]|廿|闰)");
    /** 中文/混合公历年月日（如 "二零零二年六月二十四日" / "2002年六月二十四日"） */
    private static final Pattern CN_YMD = Pattern.compile(
            "([〇零一二三四五六七八九]{4}|\\d{4})\\s*年\\s*(十[一二]|[一二三四五六七八九十]|\\d{1,2})\\s*月\\s*([二三]?十[一二三四五六七八九]?|[一二三四五六七八九]|\\d{1,2})\\s*[日号]");
    /** 中文/混合公历年月（如 "二零零二年六月"） */
    private static final Pattern CN_YM = Pattern.compile(
            "([〇零一二三四五六七八九]{4}|\\d{4})\\s*年\\s*(十[一二]|[一二三四五六七八九十]|\\d{1,2})\\s*月");
    /** 中文公历月日（如 "六月二十四日"） */
    private static final Pattern CN_MD = Pattern.compile(
            "(?<![第初廿卅\\d〇零一二三四五六七八九十])(十[一二]|[一二三四五六七八九十])\\s*月\\s*([二三]?十[一二三四五六七八九]?|[一二三四五六七八九])\\s*[日号]");
    /** 星期表达：周一~周日 / 星期一~星期天 */
    private static final Pattern DAY_OF_WEEK = Pattern.compile("(?:周|星期)([一二三四五六日天])");
    /**
     * 相对周/天数 + 星期组合表达（长修饰模式在前、裸星期在后，确保同一推进量只计算一次，
     * 并返回完整匹配区间供调用方整段替换，不残留“下”“两周后”等前缀）。
     */
    private static final Pattern RELATIVE_WEEKDAY_EXPR = Pattern.compile(
            "(?<past>上(?:上)?(?:个)?(?:周|星期)[一二三四五六日天])"
                    + "|(?<nWeekPrefix>(?:隔了?|过了?|相隔|经过|过去|推进)\\s*(?<nw1>\\d{1,3}|[一二两三四五六七八九十]{1,3})\\s*(?:个)?(?:周|星期)\\s*(?:后|之后|以后)?\\s*(?:的|[，,、\\s（(])?\\s*(?:周|星期)(?<dow1>[一二三四五六日天])[）)]?)"
                    + "|(?<nWeekSuffix>(?<![第\\d〇零一二两三四五六七八九十])(?<nw2>\\d{1,3}|[一二两三四五六七八九十]{1,3})\\s*(?:个)?(?:周|星期)\\s*(?:后|之后|以后)\\s*(?:的|[，,、\\s（(])?\\s*(?:周|星期)(?<dow2>[一二三四五六日天])[）)]?)"
                    + "|(?<next2Week>下下(?:个)?(?:周|星期)(?<dow3>[一二三四五六日天]))"
                    + "|(?<nextWeek>下(?:个)?(?:周|星期)(?<dow4>[一二三四五六日天]))"
                    + "|(?<thisWeek>(?:本|这)(?:个)?(?:周|星期)(?<dow5>[一二三四五六日天]))"
                    + "|(?<nextDayWeek>(?:次日|第二天|隔日|翌日|转天|次晨)\\s*(?:的|[，,、\\s（(])?\\s*(?:周|星期)(?<dow6>[一二三四五六日天])[）)]?)"
                    + "|(?<sameDayWeek>(?:同日|当日|当晚|当天|是日)\\s*(?:的|[，,、\\s（(])?\\s*(?:周|星期)(?<dow7>[一二三四五六日天])[）)]?)"
                    + "|(?<nDayPrefix>(?:推进|经过|过去|隔了?|过了?|相隔|耗时)\\s*(?<nd1>\\d{1,3}|[一二两三四五六七八九十]{1,3})\\s*[天日]\\s*(?:后|之后|以后)?\\s*(?:的|[，,、\\s（(])?\\s*(?:周|星期)(?<dow8>[一二三四五六日天])[）)]?)"
                    + "|(?<nDaySuffix>(?<![第\\d〇零一二两三四五六七八九十])(?<nd2>\\d{1,3}|[一二两三四五六七八九十]{1,3})\\s*[天日]\\s*(?:后|之后|以后)\\s*(?:的|[，,、\\s（(])?\\s*(?:周|星期)(?<dow9>[一二三四五六日天])[）)]?)"
                    + "|(?<bareWeek>(?:周|星期)(?<dow10>[一二三四五六日天]))");
    /** 未来约定/待办/引用语境前缀：命中时不将约定日期视作本章末已到达的当前日期 */
    private static final Pattern DEFERRED_APPOINTMENT_PREFIX = Pattern.compile(
            "(?:约好|约定|约在|相约|说好|谈好|订好|定好|定于|定在|敲定|商定|预约|打算|计划|准备|拟定|拟于|安排在|安排于|改在|改到|改期至|推迟到|推迟至|延至|延到|预计|预期|承诺|答应|写明|注明|标注)(?:于|在|到|至)?\\s*$");

    /** 统一日期区间解析结果（计划与摘要共用同一口径）。 */
    public record DateRange(StoryDate start, StoryDate end, boolean reliable, String basis) {
        public static final DateRange EMPTY = new DateRange(null, null, false, "NONE");
    }

    /**
     * 相对周/天数+星期统一解析结果（供 {@link #advanceFromRelative(String, StoryDate)} 与时钟精度防退化共用）：
     * - {@code resolvedDate}：唯一确定的目标公历日期；冲突、非法回退或仅命中约定语境时为 null；
     * - {@code matchStart}/{@code matchEnd}：原始文本中需整段替换的相对周/天数+星期区间；
     * - {@code rejected}：显式周/天数与星期冲突、非法回退或回溯过去（如“三天后周二”“本周一”“上周三”），调用方须保留原文不编造；
     * - {@code firstDeferredStart}：首个被识别为未来约定引导词的起始下标（未命中为 -1）。
     */
    public record RelativeWeekdayResolution(
            StoryDate resolvedDate,
            DayOfWeek matchedDayOfWeek,
            int matchStart,
            int matchEnd,
            boolean rejected,
            int firstDeferredStart) {
        public boolean hasDate() {
            return resolvedDate != null;
        }

        public boolean hasDeferredOnly() {
            return resolvedDate == null && !rejected && firstDeferredStart >= 0;
        }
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

    public DayOfWeek dayOfWeek() {
        return date.getDayOfWeek();
    }

    /** 是否命中架空历法或非公历纪年/月名标记。 */
    public static boolean isFictionalCalendar(String text) {
        return StringUtils.isNotBlank(text) && FICTIONAL_CALENDAR.matcher(text).find();
    }

    /** 是否含农历特征词（正月/腊月/冬月/初一~初十/廿/闰）。 */
    public static boolean hasLunarMarkers(String text) {
        return StringUtils.isNotBlank(text) && LUNAR_MARKERS.matcher(text).find();
    }

    /** 解析文本中的星期表达（周[一二三四五六日天] / 星期[一二三四五六日天]）；未命中返回 null。 */
    public static DayOfWeek parseDayOfWeek(String text) {
        if (StringUtils.isBlank(text)) {
            return null;
        }
        Matcher m = DAY_OF_WEEK.matcher(text);
        if (!m.find()) {
            return null;
        }
        return toDayOfWeek(m.group(1));
    }

    private static DayOfWeek toDayOfWeek(String token) {
        if (token == null) {
            return null;
        }
        return switch (token) {
            case "一" -> DayOfWeek.MONDAY;
            case "二" -> DayOfWeek.TUESDAY;
            case "三" -> DayOfWeek.WEDNESDAY;
            case "四" -> DayOfWeek.THURSDAY;
            case "五" -> DayOfWeek.FRIDAY;
            case "六" -> DayOfWeek.SATURDAY;
            case "日", "天" -> DayOfWeek.SUNDAY;
            default -> null;
        };
    }

    /**
     * 统一解析相对周/相对天数 + 星期（自然周以 ISO 周一=1..周日=7 为起点）：
     * - 显式周偏移 + 星期（本周/这周/下周/下下周/N周后/隔N周/过N周 + 周X）：按目标周定位目标星期，同一推进量只算一次；
     * - 显式天数 + 星期（次日/同日/N天后 + 周X）：先按天数推进，仅当结果星期与所写星期一致时采纳，冲突则拒绝返回 null；
     * - 裸星期（周X/星期X）：若有合法 plannedDelta > 0 且星期吻合优先对齐，否则在 0..6 天内向后找首个匹配星期；
     * - 约定/待办语境（如“约好下周三”“定于周五”）自动跳过，不把未来约定当成本章末落点；
     * - 非公历/架空历法/农历/模糊词直接返回 null，不受公历星期规则干扰。
     */
    public static RelativeWeekdayResolution resolveRelativeWeekday(String text, StoryDate base, int plannedDelta) {
        if (StringUtils.isBlank(text) || base == null || FUZZY_DATE.matcher(text).find()
                || isFictionalCalendar(text) || hasLunarMarkers(text)) {
            return null;
        }
        StoryDate baseMonday = base.plusDays(1 - base.dayOfWeek().getValue());
        Matcher m = RELATIVE_WEEKDAY_EXPR.matcher(text);
        int firstDeferredStart = -1;
        boolean sawPastOnly = false;
        while (m.find()) {
            int start = m.start();
            int end = trimUnmatchedClosingParen(text, start, m.end());
            int deferredPos = deferredPrefixStart(text, start);
            if (deferredPos >= 0) {
                if (firstDeferredStart < 0) {
                    firstDeferredStart = deferredPos;
                }
                continue;
            }
            if (m.group("past") != null) {
                sawPastOnly = true;
                continue;
            }
            if (m.group("nWeekPrefix") != null || m.group("nWeekSuffix") != null) {
                String nStr = m.group("nw1") != null ? m.group("nw1") : m.group("nw2");
                DayOfWeek targetDow = toDayOfWeek(m.group("dow1") != null ? m.group("dow1") : m.group("dow2"));
                int weeks = parseCount(nStr);
                if (weeks <= 0 || targetDow == null) {
                    return new RelativeWeekdayResolution(null, targetDow, start, end, true, firstDeferredStart);
                }
                StoryDate candidate = baseMonday.plusDays(weeks * 7 + targetDow.getValue() - 1);
                if (candidate.isBefore(base)) {
                    return new RelativeWeekdayResolution(null, targetDow, start, end, true, firstDeferredStart);
                }
                return new RelativeWeekdayResolution(candidate, targetDow, start, end, false, firstDeferredStart);
            }
            if (m.group("next2Week") != null) {
                DayOfWeek targetDow = toDayOfWeek(m.group("dow3"));
                StoryDate candidate = baseMonday.plusDays(14 + targetDow.getValue() - 1);
                return new RelativeWeekdayResolution(candidate, targetDow, start, end, false, firstDeferredStart);
            }
            if (m.group("nextWeek") != null) {
                DayOfWeek targetDow = toDayOfWeek(m.group("dow4"));
                StoryDate candidate = baseMonday.plusDays(7 + targetDow.getValue() - 1);
                return new RelativeWeekdayResolution(candidate, targetDow, start, end, false, firstDeferredStart);
            }
            if (m.group("thisWeek") != null) {
                DayOfWeek targetDow = toDayOfWeek(m.group("dow5"));
                StoryDate candidate = baseMonday.plusDays(targetDow.getValue() - 1);
                if (candidate.isBefore(base)) {
                    return new RelativeWeekdayResolution(null, targetDow, start, end, true, firstDeferredStart);
                }
                return new RelativeWeekdayResolution(candidate, targetDow, start, end, false, firstDeferredStart);
            }
            if (m.group("nextDayWeek") != null) {
                DayOfWeek targetDow = toDayOfWeek(m.group("dow6"));
                if (hasNegatedOvernight(text)) {
                    return new RelativeWeekdayResolution(null, targetDow, start, end, true, firstDeferredStart);
                }
                StoryDate candidate = base.plusDays(1);
                if (candidate.dayOfWeek() != targetDow) {
                    return new RelativeWeekdayResolution(null, targetDow, start, end, true, firstDeferredStart);
                }
                return new RelativeWeekdayResolution(candidate, targetDow, start, end, false, firstDeferredStart);
            }
            if (m.group("sameDayWeek") != null) {
                DayOfWeek targetDow = toDayOfWeek(m.group("dow7"));
                if (base.dayOfWeek() != targetDow) {
                    return new RelativeWeekdayResolution(null, targetDow, start, end, true, firstDeferredStart);
                }
                return new RelativeWeekdayResolution(base, targetDow, start, end, false, firstDeferredStart);
            }
            if (m.group("nDayPrefix") != null || m.group("nDaySuffix") != null) {
                String nStr = m.group("nd1") != null ? m.group("nd1") : m.group("nd2");
                DayOfWeek targetDow = toDayOfWeek(m.group("dow8") != null ? m.group("dow8") : m.group("dow9"));
                int days = parseCount(nStr);
                if (days <= 0 || targetDow == null) {
                    return new RelativeWeekdayResolution(null, targetDow, start, end, true, firstDeferredStart);
                }
                StoryDate candidate = base.plusDays(days);
                if (candidate.dayOfWeek() != targetDow) {
                    return new RelativeWeekdayResolution(null, targetDow, start, end, true, firstDeferredStart);
                }
                return new RelativeWeekdayResolution(candidate, targetDow, start, end, false, firstDeferredStart);
            }
            if (m.group("bareWeek") != null) {
                DayOfWeek targetDow = toDayOfWeek(m.group("dow10"));
                StoryDate aligned = null;
                if (plannedDelta > 0) {
                    StoryDate plannedCand = base.plusDays(plannedDelta);
                    if (plannedCand.dayOfWeek() == targetDow) {
                        aligned = plannedCand;
                    }
                }
                if (aligned == null) {
                    for (int offset = 0; offset <= 6; offset++) {
                        StoryDate cand = base.plusDays(offset);
                        if (cand.dayOfWeek() == targetDow) {
                            aligned = cand;
                            break;
                        }
                    }
                }
                return new RelativeWeekdayResolution(aligned, targetDow, start, end, false, firstDeferredStart);
            }
        }
        if (firstDeferredStart >= 0) {
            return new RelativeWeekdayResolution(null, null, -1, -1, false, firstDeferredStart);
        }
        if (sawPastOnly) {
            return new RelativeWeekdayResolution(null, null, -1, -1, true, -1);
        }
        return null;
    }

    /** 查找文本中首次将相对时间词当作未来约定/待办引导的位置；未命中返回 -1。 */
    public static int firstDeferredAppointmentStart(String text) {
        if (StringUtils.isBlank(text)) {
            return -1;
        }
        int earliest = -1;
        for (Pattern p : List.of(RELATIVE_WEEKDAY_EXPR, REL_NEXT_DAY, ADVANCE)) {
            Matcher m = p.matcher(text);
            while (m.find()) {
                int pos = deferredPrefixStart(text, m.start());
                if (pos >= 0 && (earliest < 0 || pos < earliest)) {
                    earliest = pos;
                }
            }
        }
        return earliest;
    }

    /** 判断文本中是否存在处于未来约定语境下的“次日/翌日”词且无非约定次日推进。 */
    public static boolean hasNonDeferredNextDay(String text) {
        if (StringUtils.isBlank(text) || hasNegatedOvernight(text)) {
            return false;
        }
        Matcher m = REL_NEXT_DAY.matcher(text);
        while (m.find()) {
            if (deferredPrefixStart(text, m.start()) < 0) {
                return true;
            }
        }
        return false;
    }

    private static int deferredPrefixStart(String text, int matchStart) {
        if (matchStart <= 0) {
            return -1;
        }
        String before = text.substring(0, matchStart);
        Matcher m = DEFERRED_APPOINTMENT_PREFIX.matcher(before);
        return m.find() ? m.start() : -1;
    }

    private static int trimUnmatchedClosingParen(String text, int start, int end) {
        if (end > start) {
            char last = text.charAt(end - 1);
            if ((last == '）' && text.indexOf('（', start) < 0)
                    || (last == ')' && text.indexOf('(', start) < 0)) {
                return end - 1;
            }
        }
        return end;
    }

    /** 将 DayOfWeek 格式化为中文短称（周一~周日）。 */
    public static String formatDayOfWeekCn(DayOfWeek dow) {
        if (dow == null) {
            return "";
        }
        return switch (dow) {
            case MONDAY -> "周一";
            case TUESDAY -> "周二";
            case WEDNESDAY -> "周三";
            case THURSDAY -> "周四";
            case FRIDAY -> "周五";
            case SATURDAY -> "周六";
            case SUNDAY -> "周日";
        };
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

    public static boolean hasCalendarMonth(String text) {
        return StringUtils.isNotBlank(text) && CN_YM.matcher(text).find()
                && !isFictionalCalendar(text) && !hasLunarMarkers(text);
    }

    /**
     * 解析完整年月日或带基准年份的月日。只有年月不能确定日。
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
        boolean fictional = FICTIONAL_CALENDAR.matcher(text).find();
        boolean lunar = LUNAR_MARKERS.matcher(text).find();
        if (fictional) {
            return null;
        }
        Matcher ymd = YMD.matcher(text);
        if (ymd.find()) {
            return ofStrict(num(ymd.group(1)), num(ymd.group(2)), num(ymd.group(3)));
        }
        if (!lunar) {
            Matcher cnYmd = CN_YMD.matcher(text);
            if (cnYmd.find()) {
                int y = parseYearToken(cnYmd.group(1));
                int m = parseCount(cnYmd.group(2));
                int d = parseCount(cnYmd.group(3));
                return ofStrict(y, m, d);
            }
        }
        Matcher md = MD.matcher(text);
        if (md.find()) {
            if (base == null) {
                return null;
            }
            return ofStrict(base.year(), num(md.group(1)), num(md.group(2)));
        }
        if (!lunar) {
            Matcher cnMd = CN_MD.matcher(text);
            if (cnMd.find()) {
                if (base == null) {
                    return null;
                }
                return ofStrict(base.year(), parseCount(cnMd.group(1)), parseCount(cnMd.group(2)));
            }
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
        if (FICTIONAL_CALENDAR.matcher(text).find()) {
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
            if (start != null && !hasCalendarMonth(text.substring(beforeEnd.length()))) {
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
        // 1. 完整年月日
        boolean lunar = LUNAR_MARKERS.matcher(segment).find();
        Matcher ymd = YMD.matcher(segment);
        if (ymd.find()) {
            return ofStrict(num(ymd.group(1)), num(ymd.group(2)), num(ymd.group(3)));
        }
        if (!lunar) {
            Matcher cnYmd = CN_YMD.matcher(segment);
            if (cnYmd.find()) {
                return ofStrict(parseYearToken(cnYmd.group(1)), parseCount(cnYmd.group(2)), parseCount(cnYmd.group(3)));
            }
        }
        // 2. 省略年份的月日（支持跨年：如 2002年12月31日晚至1月1日 -> 2003年1月1日）
        Matcher md = MD.matcher(segment);
        int parsedMonth = -1;
        int parsedDay = -1;
        if (md.find()) {
            parsedMonth = num(md.group(1));
            parsedDay = num(md.group(2));
        } else if (!lunar) {
            Matcher cnMd = CN_MD.matcher(segment);
            if (cnMd.find()) {
                parsedMonth = parseCount(cnMd.group(1));
                parsedDay = parseCount(cnMd.group(2));
            }
        }
        if (parsedMonth > 0 && parsedDay > 0) {
            if (anchor == null) {
                return null;
            }
            int month = parsedMonth;
            int day = parsedDay;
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
     *   · 日期不明时用相邻已确认时钟的累计天数差推进。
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
        Integer previousElapsed = null;
        StoryDate disputed = null;
        for (ChapterSummaryEntity summary : summaries) {
            if (summary == null || summary.hasUnconfirmedTime()) {
                resolved.add(null);
                continue;
            }
            String point = summary.getTimePoint();
            StoryDate current = parseRangeEnd(point, last);
            if (current == null) current = advanceFromRelative(point, last);
            var clock = summary.getStoryClock();
            Integer elapsed = clock == null ? null : clock.getElapsedDays();
            if (current == null && last != null && elapsed != null && previousElapsed != null
                    && elapsed > previousElapsed) {
                current = last.plusDays(elapsed - previousElapsed);
            }
            if ("CURRENT".equals(summary.getTimePointScope())) {
                disputed = null;
            } else if (last != null && current != null && clock != null) {
                String display = summary.getStoryClock().getDisplayTime();
                StoryDate explicit = parseAbsolute(display, last);
                StoryDate clockDay = advanceFromRelative(display, last);
                // 只有相对日锚与绝对日冲突且主时钟无明确日期时，隔离单独出现的日期。
                if (explicit == null && clockDay == null && elapsed != null && previousElapsed != null
                        && elapsed >= previousElapsed && summary.getContinuityMode() != null
                        && StringUtils.isNotBlank(display) && FUZZY_DATE.matcher(display).find()) {
                    clockDay = last.plusDays(elapsed - previousElapsed);
                }
                if (explicit == null && clockDay != null && !current.equals(clockDay)) {
                    disputed = current;
                    current = clockDay;
                } else if (current.equals(disputed) && summary.getContinuityMode() != null
                        && !"TIME_SKIP".equals(summary.getContinuityMode().name())) {
                    // 旧档接续章照抄争议日期不构成新的跳时依据。
                    current = last;
                } else {
                    disputed = null;
                }
            }
            // 旧章可能保存了回退的累计天数，下一次正常推进不能重复计算已走过的天数。
            if (elapsed != null && (previousElapsed == null || elapsed > previousElapsed)) {
                previousElapsed = elapsed;
            }
            resolved.add(current);
            if (current != null) {
                last = current;
            }
        }
        return resolved;
    }

    /** 相对表述 → 基于上一章日期推算；无法判定返回 null（不猜）。模糊表述（"某日""次年"）、约定语境及否定跨夜同样拒绝 */
    public static StoryDate advanceFromRelative(String text, StoryDate base) {
        if (StringUtils.isBlank(text) || base == null || FUZZY_DATE.matcher(text).find()) {
            return null;
        }
        RelativeWeekdayResolution weekday = resolveRelativeWeekday(text, base, 0);
        if (weekday != null) {
            if (weekday.rejected()) {
                return null;
            }
            if (weekday.hasDate()) {
                return weekday.resolvedDate();
            }
        }
        Matcher sameDay = REL_SAME_DAY.matcher(text);
        while (sameDay.find()) {
            if (deferredPrefixStart(text, sameDay.start()) < 0) {
                return base;
            }
        }
        if (!hasNegatedOvernight(text)) {
            Matcher nextDay = REL_NEXT_DAY.matcher(text);
            while (nextDay.find()) {
                if (deferredPrefixStart(text, nextDay.start()) < 0) {
                    return base.plusDays(1);
                }
            }
        }
        Matcher adv = ADVANCE.matcher(text);
        while (adv.find()) {
            if (deferredPrefixStart(text, adv.start()) >= 0) {
                continue;
            }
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

    /** 无公历锚时，只核实原句明确给出的相对天数。月长依赖具体日期。 */
    public static boolean supportsElapsedDays(String text, int days) {
        if (days == 1 && hasNonDeferredNextDay(text)) return true;
        Matcher m = ADVANCE.matcher(text);
        while (m.find()) {
            if (deferredPrefixStart(text, m.start()) >= 0) continue;
            for (int i = 1; i <= 5; i += 2) {
                if (m.group(i) == null) continue;
                String unit = m.group(i + 1);
                if (!unit.endsWith("月") && parseCount(m.group(i)) * ("周".equals(unit) ? 7 : 1) == days) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int num(String s) {
        return Integer.parseInt(s);
    }

    private static int parseYearToken(String s) {
        if (StringUtils.isBlank(s)) {
            return 0;
        }
        if (s.matches("\\d{4}")) {
            return Integer.parseInt(s);
        }
        if (s.length() == 4) {
            int val = 0;
            for (int i = 0; i < 4; i++) {
                int d = switch (s.charAt(i)) {
                    case '〇', '零' -> 0;
                    case '一' -> 1;
                    case '二' -> 2;
                    case '三' -> 3;
                    case '四' -> 4;
                    case '五' -> 5;
                    case '六' -> 6;
                    case '七' -> 7;
                    case '八' -> 8;
                    case '九' -> 9;
                    default -> -1;
                };
                if (d < 0) {
                    return 0;
                }
                val = val * 10 + d;
            }
            return val;
        }
        return 0;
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
