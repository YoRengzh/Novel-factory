package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ClosingMove;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ContinuityMode;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.OpeningMove;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.DayPhase;
import cn.novel.yonren.types.enums.ChapterType;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 全题材通用章间时间节奏与开尾姿态硬门禁（纯确定性代码校验）。
 *
 * <p>不绑定公历/农历/修仙历法，全部基于 {@link StoryClock} 相对天数与时段枚举、
 * {@link ContinuityMode}、{@link OpeningMove} 与 {@link ClosingMove} 执行算术与窗口互斥校验。
 */
public final class ContinuityRhythmPolicy {

    /** 短期内无迁徙/换境声明禁止跨极端的默认天数阈值 */
    public static final int SHORT_TERM_CLIMATE_DAYS = 30;

    /** 环境起手 / 余韵收尾在近 N 章内最多出现次数 */
    private static final int ATMOSPHERE_WINDOW_SIZE = 4;

    /** 咬合锚校验：提取连续 2+ 个汉字词或英数字词 */
    private static final Pattern ANCHOR_TOKEN = Pattern.compile("[\\p{IsHan}]{2,}|[A-Za-z0-9]{2,}");

    /** 西幻/译名/多段姓名分隔符（间隔号、连字符、空白、撇号等） */
    private static final Pattern NAME_SEGMENT_SPLIT = Pattern.compile("[·•・‧∙\\s\\-—'’]+");

    /** 纯汉字串检测（用于识别中式传统三字及以上姓名） */
    private static final Pattern PURE_HAN = Pattern.compile("^[\\p{IsHan}]+$");

    /** 摘要 timePoint 禁止的模糊占位词（计划已有权威时钟时确定性回退） */
    private static final Pattern FUZZY_TIME_POINT = Pattern.compile("(某日|某月|某年|某天|某时|未知|不详)");

    /** 阿拉伯或中文数字纪年提取（如 "2002年" / "四零六年" / "四零七年"） */
    private static final Pattern YEAR_TOKEN = Pattern.compile("([0-9]{2,4}|[〇零一二三四五六七八九]{2,4})\\s*年");

    /** 显式跨年大跳词：命中时不强拼旧年份或旧纪年 */
    private static final Pattern EXPLICIT_CROSS_YEAR_JUMP = Pattern.compile(
            "(?:次年|翌年|来年|明年|后年|一年后|两年后|三年后|数年后|多年后|数载后|多载后|几载后|几年后|一载后)");

    /** 完整或含年份的公历前缀检测（阿拉伯或中文四位年） */
    private static final Pattern GREGORIAN_YEAR_PREFIX = Pattern.compile(
            "(?:\\d{4}|[〇零一二三四五六七八九]{4})\\s*年");

    /** 公历仅月日匹配（阿拉伯或中文数字，用于定位替换并补全 YYYY年M月D日） */
    private static final Pattern GREGORIAN_MD_FRAGMENT = Pattern.compile(
            "(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*[日号]"
                    + "|(?<![第初廿卅\\d〇零一二三四五六七八九十])(十[一二]|[一二三四五六七八九十])\\s*月\\s*([二三]?十[一二三四五六七八九]?|[一二三四五六七八九])\\s*[日号]");

    /** 相对日期前缀词（用于公历补全后剥离多余相对词，防下游二次推进） */
    private static final Pattern RELATIVE_DATE_PREFIX = Pattern.compile(
            "^(?:承接上章)?(?:次日|第二天|隔日|翌日|转天|同日|当日|当天|是日|次晨|当晚)[，,、\\s]*");

    /** 相对推进时长片段（用于公历补全时剥离推进词，保留后续时段） */
    private static final Pattern RELATIVE_ADVANCE_FRAGMENT = Pattern.compile(
            "^(?:(?:推进|经过|过去|隔了|隔|过了|相隔|耗时)\\s*)?(?:\\d{1,4}|[一二两三四五六七八九十]{1,3})\\s*(?:天|周|个月|日|月)(?:后|之后|以后)?[，,、\\s]*");

    /** 跨日相对词检测（非公历分支判断同日/跨日用） */
    private static final Pattern RELATIVE_CROSS_DAY = Pattern.compile(
            "次日|第二天|隔日|翌日|转天|次晨|(?:\\d{1,4}|[一二两三四五六七八九十]{1,3})\\s*(?:天|日|周|个月|月)(?:后|之后|以后)");

    /** L1 结构化非公历纪年锚（如 "大衍历三百零五年" / "贞观三年" / "星历2145年" / "太初历370年" / "王国历四零七年" / "壬午年"） */
    private static final String ERA_YEAR_NUM = "(?:元|\\d{1,5}|[〇零一二两三四五六七八九十百千万]{1,7})";
    private static final Pattern L1_ERA_CALENDAR = Pattern.compile(
            "(?!公历|西历|阳历|新历|农历|日历|黄历)[\\p{IsHan}]{1,6}(?:历|纪元)\\s*" + ERA_YEAR_NUM + "\\s*年");
    private static final Pattern L1_GANZHI_YEAR = Pattern.compile(
            "[甲乙丙丁戊己庚辛壬癸][子丑寅卯辰巳午未申酉戌亥]\\s*年");
    private static final Pattern L1_REIGN_YEAR = Pattern.compile(
            "(?<![第\\d〇零一二三四五六七八九十])([\\p{IsHan}]{2,4})\\s*(" + ERA_YEAR_NUM + ")\\s*年");
    private static final Pattern NON_REIGN_PREFIX = Pattern.compile(
            "(?:过去|经过|已经|还有|不到|大约|相隔|耗时|持续|闭关|修炼|离开|回到|来到|至今|之前|之后|以前|以后|次年|翌年|来年|明年|去年|今年|当年|那年|某年|第|约莫|整整|足足|一共|将近)");

    /** L2 非公历月/季锚（如 "三月" / "正月" / "霜月" / "春" / "春末" / "深秋"） */
    private static final Pattern L2_MONTH_ANCHOR = Pattern.compile(
            "(?:正月|腊月|冬月|霜月|雪月|花月|星月|秋月|寒月|闰[一二三四五六七八九十]{1,2}月"
                    + "|(?<![个\\d〇零一二两三四五六七八九十])(?:十[一二]|[一二三四五六七八九十]|\\d{1,2})\\s*月(?!\\s*(?:后|之后|以后|内|多)))");
    private static final Pattern L2_SEASON_ANCHOR = Pattern.compile(
            "(?:初|仲|季|深|盛|隆|残|晚|暮)?[春夏秋冬](?:初|末|季)?");

    /** L3 非公历日锚（如 "初三" / "初五" / "廿二" / "第6日" / "十五日"） */
    private static final Pattern L3_DAY_ANCHOR = Pattern.compile(
            "(?:初[一二三四五六七八九十]|廿[一二三四五六七八九]?|卅|第\\s*(?:\\d{1,2}|[一二三四五六七八九十]{1,3})\\s*[日天]"
                    + "|(?<![第\\d〇零一二三四五六七八九十])(?:[二三]?十[一二三四五六七八九]?|[一二三四五六七八九]|\\d{1,2})\\s*[日号](?!\\s*(?:后|之后|以后|内|左右|多)))");

    private static final Set<String> ANCHOR_STOP_WORDS = Set.of(
            "上一章", "上章", "本章", "这一章", "开头", "结尾", "时候", "继续", "接着", "随后", "直接", "决定", "问题", "事情");

    private static final Pattern WINTER_COLD_MARKERS = Pattern.compile(
            "寒冬|严冬|隆冬|冬末|初冬|冬日|大雪|暴雪|风雪|积雪|冰封|霜冻|刺骨|棉袄|棉衣|羽绒服|呵出白气|鼻尖冻");

    private static final Pattern SUMMER_HEAT_MARKERS = Pattern.compile(
            "盛夏|酷暑|初夏|夏日|烈日|炎夏|知了|蝉鸣|竹席|凉席|蒲扇|汗流浃背|酷热|暑气");

    private static final Pattern EXPLICIT_OVERNIGHT_MARKERS = Pattern.compile(
            "(?:至|到|跨至|直到|延续至|延续到)\\s*(?:次日|第二天|翌日|隔日|转天|次晨)|(?<!未|没|没有|并未|并非|不是|不算|不曾|还未|尚未)跨夜");

    private ContinuityRhythmPolicy() {
    }

    /**
     * 判定计划是否显式声明了章内跨夜（如夜间无缝紧接并在章内睡到次日清晨）：
     * 先识别否定跨夜语境（未跨夜/没有跨夜/并未到次日），再核验明确日期跨度或可靠次日终点。
     */
    public static boolean isExplicitOvernight(ChapterPlanItemEntity item, ChapterContinuity c) {
        if (c == null) {
            return false;
        }
        DayPhase start = c.getStartPhase();
        DayPhase end = c.getEndPhase();
        if ((start != DayPhase.EVENING && start != DayPhase.NIGHT)
                || (end != DayPhase.DAWN && end != DayPhase.MORNING)) {
            return false;
        }
        String ta = item == null ? null : item.getTimeAdvance();
        String dt = c.getDisplayTime();
        if (cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate.hasNegatedOvernight(ta)
                || cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate.hasNegatedOvernight(dt)) {
            return false;
        }
        return declaresNextDaySpan(ta, false) || declaresNextDaySpan(dt, true);
    }

    // displayTime 是定位标签，单独的相对称谓可能连续多章沿用，不能每次都从上章再推进。
    private static StoryDate.DateRange clockRange(String text, StoryDate anchor, boolean displayOnly) {
        var range = StoryDate.parseRange(text, anchor);
        return displayOnly && "RELATIVE".equals(range.basis()) ? StoryDate.DateRange.EMPTY : range;
    }

    private static boolean declaresNextDaySpan(String text, boolean displayOnly) {
        if (StringUtils.isBlank(text)
                || cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate.hasNegatedOvernight(text)) {
            return false;
        }
        if (EXPLICIT_OVERNIGHT_MARKERS.matcher(text).find()) {
            return true;
        }
        // 使用临时公历基准仅用于比较同一文本内的起止日差，不向外部暴露年份
        var probeBase = cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate.of(2000, 1, 1);
        var range = clockRange(text, probeBase, displayOnly);
        return range.reliable() && range.start() != null && range.end() != null && range.end().isAfter(range.start());
    }

    /** 基于上章时钟与本章计划确定性推算本章结束时的 {@link StoryClock}。 */
    public static StoryClock resolveClock(ChapterPlanItemEntity item, StoryClock prevClock) {
        return resolveClock(item, prevClock, null);
    }

    /**
     * 基于上章时钟、上章可靠日历日期与本章计划推算本章结束时的 {@link StoryClock}：
     * 有明确日历锚时按上章结束到本章结束的真实日差累加（不与 deltaDays/跨夜重复叠加）；
     * 无日历锚时回退至 deltaDays 或显式跨夜 +1。
     */
    public static StoryClock resolveClock(ChapterPlanItemEntity item,
                                          StoryClock prevClock,
                                          cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate prevDate) {
        if (item == null) {
            return prevClock;
        }
        ChapterContinuity continuity = item.getContinuity();
        int baseDays = prevClock == null || prevClock.getElapsedDays() == null ? 0 : Math.max(0, prevClock.getElapsedDays());
        int elapsedDays = baseDays;

        String timeText = firstNonBlank(item.getTimeAdvance(),
                continuity == null ? null : continuity.getDisplayTime());
        var calendarAnchor = prevDate != null ? prevDate
                : (prevClock == null ? null
                : cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate.parseRangeEnd(prevClock.getDisplayTime(), null));
        boolean displayOnly = StringUtils.isBlank(item.getTimeAdvance());
        var range = clockRange(timeText, calendarAnchor, displayOnly);

        Integer calendarDelta = null;
        if (range.reliable() && range.end() != null) {
            if (calendarAnchor != null && !range.end().isBefore(calendarAnchor)) {
                calendarDelta = calendarAnchor.daysUntil(range.end());
            } else if (range.start() != null && range.end().isAfter(range.start())) {
                calendarDelta = range.start().daysUntil(range.end());
            }
        } else if (StringUtils.isNotBlank(timeText)
                && !cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate.hasNegatedOvernight(timeText)) {
            // 无年份锚的显式日期区间（如"5月18日至5月22日"），用临时基准仅求区间内日差
            var probe = clockRange(timeText, StoryDate.of(2000, 1, 1), displayOnly);
            if (probe.reliable() && probe.start() != null && probe.end() != null && probe.end().isAfter(probe.start())) {
                calendarDelta = probe.start().daysUntil(probe.end());
            }
        }

        if (calendarDelta != null) {
            elapsedDays = baseDays + Math.max(0, calendarDelta);
        } else if (continuity != null && continuity.getMode() == ContinuityMode.TIME_SKIP) {
            int delta = continuity.getDeltaDays() == null ? 1 : Math.max(1, continuity.getDeltaDays());
            elapsedDays = baseDays + delta;
        } else if (isExplicitOvernight(item, continuity)) {
            elapsedDays = baseDays + 1;
        } else if (continuity == null && prevClock != null && StringUtils.isNotBlank(item.getTimeAdvance())) {
            // 兼容旧计划无 continuity 但有显式次日/跨天描述的情况
            String ta = item.getTimeAdvance().trim();
            if (!cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate.hasNegatedOvernight(ta)
                    && (ta.contains("次日") || ta.contains("第二天") || ta.contains("翌日") || ta.contains("隔日") || ta.contains("转天") || ta.contains("次晨"))) {
                elapsedDays = baseDays + 1;
            }
        }

        DayPhase endPhase = DayPhase.UNSPECIFIED;
        if (continuity != null) {
            if (continuity.getEndPhase() != null && continuity.getEndPhase().isSpecified()) {
                endPhase = continuity.getEndPhase();
            } else if (continuity.getStartPhase() != null && continuity.getStartPhase().isSpecified()) {
                endPhase = continuity.getStartPhase();
            }
        }
        if (!endPhase.isSpecified()) {
            endPhase = inferPhaseFromItem(item);
        }
        if (!endPhase.isSpecified() && prevClock != null && prevClock.getDayPhase() != null
                && elapsedDays == baseDays) {
            endPhase = prevClock.getDayPhase();
        }

        String climate = continuity != null && StringUtils.isNotBlank(continuity.getClimateOrSeason())
                ? continuity.getClimateOrSeason().trim()
                : (prevClock == null ? null : prevClock.getClimateOrSeason());

        String displayTime = continuity != null && StringUtils.isNotBlank(continuity.getDisplayTime())
                ? continuity.getDisplayTime().trim()
                : firstNonBlank(item.getTimeAdvance(), lastSceneTime(item), prevClock == null ? null : prevClock.getDisplayTime());

        return StoryClock.builder()
                .elapsedDays(elapsedDays)
                .dayPhase(endPhase)
                .climateOrSeason(climate)
                .displayTime(displayTime)
                .build();
    }

    /** 将计划的时钟与开尾姿态确定性绑定到章节摘要（供正常摘要与降级路径共用）。 */
    public static void bindSummaryClockAndMoves(ChapterSummaryEntity summary,
                                                ChapterPlanItemEntity item,
                                                List<ChapterSummaryEntity> history) {
        if (summary == null) {
            return;
        }
        StoryClock prevClock = latestClock(history, summary.getChapterNo());
        var prevDate = latestDate(history, summary.getChapterNo());
        StoryClock resolved = resolveClock(item, prevClock, prevDate);
        String actualTime = StringUtils.trimToNull(summary.establishedTimePoint());
        if (resolved != null) {
            if (summary.hasUnconfirmedTime()) {
                // 待确认/回忆/未知时间：沿用上一可信时钟，不用未兑现计划日期覆盖正文，也不累推推测天数
                if (prevClock != null) {
                    resolved = StoryClock.builder()
                            .elapsedDays(prevClock.getElapsedDays())
                            .dayPhase(prevClock.getDayPhase())
                            .climateOrSeason(StringUtils.defaultIfBlank(resolved.getClimateOrSeason(), prevClock.getClimateOrSeason()))
                            .displayTime(prevClock.getDisplayTime())
                            .build();
                } else {
                    resolved.setDisplayTime(null);
                }
            } else if (actualTime != null) {
                // 正文已给出主叙事章末时间：仅当明显相对「上一章已确认时钟」发生纪年倒流/模糊“某日”时才回退上章时钟，
                // 绝不用未兑现的计划日期覆盖正文实际时间。
                if (!"CURRENT".equals(summary.getTimePointScope())
                        && prevClock != null && StringUtils.isNotBlank(prevClock.getDisplayTime())
                        && isUnreliableSummaryTimePoint(actualTime, prevClock.getDisplayTime(), prevDate)) {
                    actualTime = prevClock.getDisplayTime().trim();
                    summary.setTimePoint(actualTime);
                }
                int base = prevClock == null || prevClock.getElapsedDays() == null ? 0 : prevClock.getElapsedDays();
                int plannedDelta = resolved.getElapsedDays() == null ? 0 : Math.max(0, resolved.getElapsedDays() - base);
                String prevDisplay = prevClock == null ? null : StringUtils.trimToNull(prevClock.getDisplayTime());
                PreservedTime preserved = preserveCalendarPrecision(actualTime, prevDate, prevDisplay, plannedDelta, base);
                if (!actualTime.equals(preserved.displayTime())) {
                    actualTime = preserved.displayTime();
                    summary.setTimePoint(actualTime);
                }
                var actualDate = preserved.resolvedDate() != null
                        ? preserved.resolvedDate()
                        : (preserved.deferredOrRejected() ? null : StoryDate.parseRangeEnd(actualTime, prevDate));
                if (preserved.resolvedElapsedDays() != null) {
                    resolved.setElapsedDays(preserved.resolvedElapsedDays());
                } else if (actualDate != null && prevDate != null && !actualDate.isBefore(prevDate)) {
                    resolved.setElapsedDays(base + prevDate.daysUntil(actualDate));
                } else if (!preserved.deferredOrRejected() && prevClock != null
                        && StoryDate.hasNonDeferredNextDay(actualTime)) {
                    resolved.setElapsedDays(base + 1);
                } else if (prevClock != null && item != null && item.getContinuity() != null
                        && item.getContinuity().getMode() == ContinuityMode.TIME_SKIP
                        && actualDate == null) {
                    // 只写到年月时保留明确的跨日量，不把默认的一天当作已发生。
                    Integer delta = item.getContinuity().getDeltaDays();
                    resolved.setElapsedDays(delta != null && StoryDate.hasCalendarMonth(actualTime)
                            ? base + Math.max(0, delta) : base);
                } else if (preserved.deferredOrRejected() && prevClock != null) {
                    // 冲突或未来约定语境不采用未兑现推进天数，保底沿用上章累计天数
                    resolved.setElapsedDays(base);
                }
                resolved.setDisplayTime(actualTime);
                if (!preserved.deferredOrRejected()) {
                    DayPhase parsedPhase = StoryClock.parsePhase(actualTime);
                    if (parsedPhase.isSpecified()) {
                        resolved.setDayPhase(parsedPhase);
                    }
                }
            } else if (!summary.isPartial() && StringUtils.isBlank(summary.getTimePoint()) && StringUtils.isNotBlank(resolved.getDisplayTime())) {
                summary.setTimePoint(resolved.getDisplayTime());
            }
            summary.setStoryClock(resolved);
        }
        if (item != null && item.getContinuity() != null) {
            ChapterContinuity c = item.getContinuity();
            if (c.getMode() != null) {
                summary.setContinuityMode(c.getMode());
            }
            if (c.getOpeningMove() != null) {
                summary.setOpeningMove(c.getOpeningMove());
            }
            if (c.getClosingMove() != null) {
                summary.setClosingMove(c.getClosingMove());
            }
        }
    }

    /** 取小于 beforeChapterNo 的最新一条可信绝对日期锚；无可靠日期锚时返回 null。 */
    public static cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate latestDate(
            List<ChapterSummaryEntity> history, Integer beforeChapterNo) {
        if (history == null || history.isEmpty()) {
            return null;
        }
        List<ChapterSummaryEntity> ordered = history.stream()
                .filter(Objects::nonNull)
                .filter(s -> s.getChapterNo() != null)
                .filter(s -> beforeChapterNo == null || s.getChapterNo() < beforeChapterNo)
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();
        var chain = cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate.resolveChain(ordered);
        for (int i = chain.size() - 1; i >= 0; i--) {
            if (chain.get(i) != null) {
                return chain.get(i);
            }
        }
        return null;
    }

    /**
     * 取小于 beforeChapterNo 的最新一条有效时钟；
     * 若历史摘要带有可验证的日历日期锚链且旧时钟累计天数与真实日差不符，则在内存中从最近可信锚只读恢复（不改写原摘要对象）。
     */
    public static StoryClock latestClock(List<ChapterSummaryEntity> history, Integer beforeChapterNo) {
        if (history == null || history.isEmpty()) {
            return null;
        }
        List<ChapterSummaryEntity> ordered = history.stream()
                .filter(Objects::nonNull)
                .filter(s -> s.getChapterNo() != null)
                .filter(s -> beforeChapterNo == null || s.getChapterNo() < beforeChapterNo)
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();
        var dates = cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate.resolveChain(ordered);
        StoryClock rolling = null;
        cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate firstAnchorDate = null;
        int firstAnchorElapsed = 0;
        cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate lastAnchorDate = null;
        int postAnchorDelta = 0;

        for (int i = 0; i < ordered.size(); i++) {
            ChapterSummaryEntity s = ordered.get(i);
            var chapterDate = i < dates.size() ? dates.get(i) : null;
            int prevElapsed = rolling == null || rolling.getElapsedDays() == null ? 0 : Math.max(0, rolling.getElapsedDays());
            StoryClock current;
            if (s.hasUnconfirmedTime()) {
                continue;
            }
            if (s.getStoryClock() != null) {
                current = StoryClock.builder()
                        .elapsedDays(s.getStoryClock().getElapsedDays())
                        .dayPhase(s.getStoryClock().getDayPhase())
                        .climateOrSeason(s.getStoryClock().getClimateOrSeason())
                        .displayTime(s.getStoryClock().getDisplayTime())
                        .build();
            } else if (StringUtils.isNotBlank(s.establishedTimePoint())) {
                DayPhase phase = StoryClock.parsePhase(s.establishedTimePoint());
                int days = prevElapsed;
                if (rolling != null && isExplicitNextDay(s.establishedTimePoint())) {
                    days += 1;
                }
                current = StoryClock.builder()
                        .elapsedDays(days)
                        .dayPhase(phase)
                        .climateOrSeason(rolling == null ? null : rolling.getClimateOrSeason())
                        .displayTime(s.establishedTimePoint().trim())
                        .build();
            } else {
                continue;
            }

            if (chapterDate != null && lastAnchorDate != null) {
                var claimed = StoryDate.parseAbsolute(current.getDisplayTime(), lastAnchorDate);
                if (claimed != null && !claimed.equals(chapterDate)
                        && !chapterDate.equals(StoryDate.parseRangeEnd(current.getDisplayTime(), lastAnchorDate))) {
                    current.setDisplayTime("日期待核，按相对顺序承接");
                }
            }
            if (chapterDate != null) {
                if (firstAnchorDate == null) {
                    firstAnchorDate = chapterDate;
                    firstAnchorElapsed = current.getElapsedDays() == null ? 0 : Math.max(0, current.getElapsedDays());
                }
                if (lastAnchorDate == null || !chapterDate.isBefore(lastAnchorDate)) {
                    lastAnchorDate = chapterDate;
                    postAnchorDelta = 0;
                }
            } else if (lastAnchorDate != null) {
                int curElapsed = current.getElapsedDays() == null ? prevElapsed : Math.max(0, current.getElapsedDays());
                if (curElapsed > prevElapsed) {
                    postAnchorDelta += (curElapsed - prevElapsed);
                }
            }
            rolling = current;
        }

        if (rolling != null && firstAnchorDate != null && lastAnchorDate != null && !lastAnchorDate.isBefore(firstAnchorDate)) {
            int expectedElapsed = firstAnchorElapsed + firstAnchorDate.daysUntil(lastAnchorDate) + postAnchorDelta;
            int storedElapsed = rolling.getElapsedDays() == null ? 0 : rolling.getElapsedDays();
            if (storedElapsed != expectedElapsed) {
                rolling.setElapsedDays(expectedElapsed);
            }
        }
        return rolling;
    }

    public static String timeOrderIssue(ChapterPlanItemEntity item, StoryClock previousClock) {
        if (item == null || item.getContinuity() == null) return null;
        List<String> violations = new ArrayList<>();
        collectTimeOrderViolations(item, previousClock, violations);
        return violations.isEmpty() ? null : String.join("；", violations);
    }

    private static void collectTimeOrderViolations(ChapterPlanItemEntity item, StoryClock prevClock,
                                                  List<String> violations) {
        ChapterContinuity c = item.getContinuity();
        String ch = Objects.toString(item.getChapterNo(), "?");
        ContinuityMode mode = c.getMode();
        int delta = c.getDeltaDays() == null ? 0 : c.getDeltaDays();
        DayPhase startPhase = c.getStartPhase() == null ? DayPhase.UNSPECIFIED : c.getStartPhase();
        DayPhase endPhase = c.getEndPhase() == null ? DayPhase.UNSPECIFIED : c.getEndPhase();
        if ((mode == ContinuityMode.IMMEDIATE || mode == ContinuityMode.SAME_DAY) && delta > 0) {
            violations.add("第" + ch + "章 continuity.mode=" + mode + " 时 deltaDays 必须为 0（当前=" + delta + "）");
        }
        if (mode == ContinuityMode.TIME_SKIP && delta < 1) {
            violations.add("第" + ch + "章 continuity.mode=TIME_SKIP 时 deltaDays 必须 ≥ 1（当前=" + delta + "）");
        }
        if (mode == ContinuityMode.SAME_DAY && prevClock != null && prevClock.getDayPhase() != null
                && prevClock.getDayPhase().isSpecified() && startPhase.isSpecified()
                && startPhase.order() < prevClock.getDayPhase().order()) {
            violations.add("第" + ch + "章同日顺延（SAME_DAY）时间倒流：上章停在 "
                    + prevClock.getDayPhase().label() + "，本章不能从 " + startPhase.label() + " 起手");
        }
        if (startPhase.isSpecified() && endPhase.isSpecified() && endPhase.order() < startPhase.order()
                && !isExplicitOvernight(item, c)) {
            violations.add("第" + ch + "章章内时段倒流：startPhase=" + startPhase.label()
                    + " 晚于 endPhase=" + endPhase.label() + "；跨夜请直接推进至次日或置 endPhase=NIGHT");
        }
    }

    /**
     * 规划段机械硬校验：返回 null 表示通过，非空为需要带反馈重规划的违规描述。
     *
     * <p>兼容策略：若章节未携带 {@code continuity} 对象（老计划或老单测），该章跳过此门禁。
     */
    public static String validate(List<ChapterPlanItemEntity> chapters,
                                  List<ChapterSummaryEntity> history,
                                  boolean hardJumpRequired) {
        return validate(chapters, history, hardJumpRequired, false);
    }

    static String validate(List<ChapterPlanItemEntity> chapters, List<ChapterSummaryEntity> history,
                           boolean hardJumpRequired, boolean adaptive) {
        if (chapters == null || chapters.isEmpty()) {
            return null;
        }
        Integer startNo = chapters.get(0) == null ? null : chapters.get(0).getChapterNo();
        List<ChapterSummaryEntity> priorSummaries = history == null ? List.of() : history.stream()
                .filter(Objects::nonNull)
                .filter(s -> s.getChapterNo() != null && (startNo == null || s.getChapterNo() < startNo))
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();

        StoryClock prevClock = latestClock(priorSummaries, startNo);
        StoryDate prevDate = latestDate(priorSummaries, startNo);
        ChapterSummaryEntity prevSummary = priorSummaries.isEmpty() ? null : priorSummaries.get(priorSummaries.size() - 1);
        ContinuityMode prevMode = prevSummary == null ? null : prevSummary.getContinuityMode();
        DayPhase prevStartPhase = DayPhase.UNSPECIFIED;
        ClosingMove prevClosing = prevSummary == null ? null : prevSummary.getClosingMove();

        List<OpeningMove> recentOpenings = new ArrayList<>();
        List<ClosingMove> recentClosings = new ArrayList<>();
        for (ChapterSummaryEntity s : priorSummaries) {
            if (s.getOpeningMove() != null) {
                recentOpenings.add(s.getOpeningMove());
            }
            if (s.getClosingMove() != null) {
                recentClosings.add(s.getClosingMove());
            }
        }
        trimToWindow(recentOpenings, ATMOSPHERE_WINDOW_SIZE - 1);
        trimToWindow(recentClosings, ATMOSPHERE_WINDOW_SIZE - 1);

        Set<String> prevEntities = extractPrevReferenceTokens(prevSummary);
        String prevClimate = prevClock == null ? null : prevClock.getClimateOrSeason();

        List<String> violations = new ArrayList<>();
        for (ChapterPlanItemEntity item : chapters) {
            if (item == null || item.getChapterNo() == null) {
                continue;
            }
            int ch = item.getChapterNo();
            ChapterContinuity c = item.getContinuity();
            StoryClock nextClock = resolveClock(item, prevClock, prevDate);
            String time = firstNonBlank(item.getTimeAdvance(), c == null ? null : c.getDisplayTime());
            StoryDate endDate = StoryDate.parseRangeEnd(time, prevDate);
            if (endDate != null && (prevDate == null || !endDate.isBefore(prevDate))) {
                prevDate = endDate;
            } else if (prevDate != null && nextClock != null && prevClock != null
                    && nextClock.getElapsedDays() != null && prevClock.getElapsedDays() != null) {
                prevDate = prevDate.plusDays(Math.max(0, nextClock.getElapsedDays() - prevClock.getElapsedDays()));
            }
            if (c == null) {
                prevClock = nextClock;
                prevMode = null;
                prevStartPhase = DayPhase.UNSPECIFIED;
                prevClosing = null;
                prevEntities = Set.of();
                continue;
            }

            ContinuityMode mode = c.getMode();
            int delta = c.getDeltaDays() == null ? 0 : c.getDeltaDays();
            DayPhase startPhase = c.getStartPhase() == null ? DayPhase.UNSPECIFIED : c.getStartPhase();
            OpeningMove opening = c.getOpeningMove();
            ClosingMove closing = c.getClosingMove();

            collectTimeOrderViolations(item, prevClock, violations);

            // 2. 禁止连续跨日碎跳
            if (ch > 1 && !hardJumpRequired && item.getChapterType() != ChapterType.TRANSITION
                    && prevMode == ContinuityMode.TIME_SKIP && mode == ContinuityMode.TIME_SKIP) {
                violations.add("第" + ch + "章不可连续跨日跳接（TIME_SKIP）：上一章已跨时间，本章应改用 IMMEDIATE 或 SAME_DAY 把情节演透");
            }

            // 3. 禁止连续“跨日清晨重启”
            if (ch > 1 && !hardJumpRequired
                    && prevMode == ContinuityMode.TIME_SKIP && isMorningPhase(prevStartPhase)
                    && mode == ContinuityMode.TIME_SKIP && isMorningPhase(startPhase)) {
                violations.add("第" + ch + "章禁止连续跨日并在清晨/上午重启（上章与本章均为 TIME_SKIP+" + startPhase + "）");
            }

            // 4. 悬停收尾强锁下章无缝紧接
            if (ch > 1 && (prevClosing == ClosingMove.CLIFFHANGER_ACTION || prevClosing == ClosingMove.UNRESOLVED_DIALOGUE)
                    && mode != ContinuityMode.IMMEDIATE) {
                violations.add("第" + ch + "章承接失配：上一章以 " + prevClosing + "（动作/对白悬停）收尾，本章 mode 必须为 IMMEDIATE 无缝紧接");
            }

            // 5. 开尾姿态防同构互斥
            if (mode == ContinuityMode.IMMEDIATE
                    && (opening == OpeningMove.SCENE_ATMOSPHERE || opening == OpeningMove.TIME_BRIDGE)) {
                violations.add("第" + ch + "章为无缝紧接（IMMEDIATE），openingMove 严禁选用 " + opening
                        + "，请改用 ACTION_IN_PROGRESS / DIALOGUE_FIRST / REACTION_CONSEQUENCE");
            }
            if (mode != ContinuityMode.TIME_SKIP && opening == OpeningMove.TIME_BRIDGE) {
                violations.add("第" + ch + "章非 TIME_SKIP，openingMove 不能为 TIME_BRIDGE");
            }
            if (opening == OpeningMove.SCENE_ATMOSPHERE && recentOpenings.contains(OpeningMove.SCENE_ATMOSPHERE)) {
                violations.add("第" + ch + "章 openingMove=SCENE_ATMOSPHERE 与近 " + (ATMOSPHERE_WINDOW_SIZE - 1)
                        + " 章撞车（环境白描开头不得连续或高频复用）");
            }
            if (closing == ClosingMove.AMBIENT_AFTERGLOW && recentClosings.contains(ClosingMove.AMBIENT_AFTERGLOW)) {
                violations.add("第" + ch + "章 closingMove=AMBIENT_AFTERGLOW 与近 " + (ATMOSPHERE_WINDOW_SIZE - 1)
                        + " 章撞车（环境余韵收尾不得连续或高频复用）");
            }

            // 6. 第 2 章起必填承接咬合锚
            if (ch > 1) {
                String anchor = StringUtils.trimToEmpty(c.getCarryoverAnchor());
                if (anchor.length() < 4) {
                    violations.add("第" + ch + "章缺少有效 carryoverAnchor（至少 4 字，说明直接咬住上章结尾哪个人/物/未完动作）");
                } else if (!adaptive && (mode == ContinuityMode.IMMEDIATE || mode == ContinuityMode.SAME_DAY)
                        && !prevEntities.isEmpty() && !sharesAnyToken(anchor, prevEntities)) {
                    violations.add("第" + ch + "章 carryoverAnchor（" + anchor + "）未命中上章结尾人物/物品/地点/核心事项，疑似另起炉灶");
                }
            }

            // 7. 短期气候/季节突变拦截
            String curClimate = StringUtils.trimToNull(c.getClimateOrSeason());
            if (ch > 1 && delta < SHORT_TERM_CLIMATE_DAYS && !Boolean.TRUE.equals(c.getClimateShiftDeclared())) {
                String checkText = StringUtils.defaultString(curClimate) + " " + collectScenesText(item);
                if (isOppositeClimate(prevClimate, checkText)) {
                    violations.add("第" + ch + "章短期内出现极端气候/季节冲突（上章气候锚「"
                            + prevClimate + "」，跨度仅 " + delta + " 天且未声明换境/迁徙）");
                }
            }

            // 推进滚动状态供同段下一章检查
            prevClock = nextClock;
            prevMode = mode;
            prevStartPhase = startPhase;
            prevClosing = closing;
            if (curClimate != null) {
                prevClimate = curClimate;
            } else if (prevClock != null && StringUtils.isNotBlank(prevClock.getClimateOrSeason())) {
                prevClimate = prevClock.getClimateOrSeason();
            }
            if (opening != null) {
                recentOpenings.add(opening);
                trimToWindow(recentOpenings, ATMOSPHERE_WINDOW_SIZE - 1);
            }
            if (closing != null) {
                recentClosings.add(closing);
                trimToWindow(recentClosings, ATMOSPHERE_WINDOW_SIZE - 1);
            }
            prevEntities = extractItemTokens(item);
        }

        return violations.isEmpty() ? null : String.join("；", violations);
    }

    /** 为规划层渲染客观时间参考（不再施加连续跳时禁用、强制无缝承接或开尾手法互斥）。 */
    public static String renderPlanningGuidance(List<ChapterSummaryEntity> history, boolean hardJumpRequired) {
        if (history == null || history.isEmpty()) {
            return "";
        }
        List<ChapterSummaryEntity> ordered = history.stream()
                .filter(Objects::nonNull)
                .filter(s -> s.getChapterNo() != null)
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();
        if (ordered.isEmpty()) {
            return "";
        }
        StoryClock lastClock = latestClock(ordered, null);
        if (lastClock == null) {
            return "";
        }
        return "\n\n【当前时间参考】\n- 上章结束时间基准：" + lastClock.renderLabel()
                + "\n- 本章可根据剧情需要自由选择无缝承接、同日顺延、略过过渡或连续跳时，只需与既成时间线保持一致。";
    }

    public static String feedback(String issue) {
        if (StringUtils.isBlank(issue)) {
            return "";
        }
        return "\n【章间连续性与开尾节奏纠偏】" + issue
                + "\n请修正上述违规章节的 continuity 字段（mode/deltaDays/startPhase/endPhase/carryoverAnchor/openingMove/closingMove）与对应场景安排，重新输出完整合规计划。";
    }

    private static boolean isMorningPhase(DayPhase phase) {
        return phase == DayPhase.DAWN || phase == DayPhase.MORNING;
    }

    private static boolean isExplicitNextDay(String timePoint) {
        return timePoint.contains("次日") || timePoint.contains("第二天")
                || timePoint.contains("翌日") || timePoint.contains("隔日") || timePoint.contains("转天");
    }

    private static DayPhase inferPhaseFromItem(ChapterPlanItemEntity item) {
        if (item.getScenes() != null && !item.getScenes().isEmpty()) {
            for (int i = item.getScenes().size() - 1; i >= 0; i--) {
                ScenePlan scene = item.getScenes().get(i);
                if (scene != null && StringUtils.isNotBlank(scene.time())) {
                    DayPhase parsed = StoryClock.parsePhase(scene.time());
                    if (parsed.isSpecified()) {
                        return parsed;
                    }
                }
            }
        }
        if (StringUtils.isNotBlank(item.getTimeAdvance())) {
            return StoryClock.parsePhase(item.getTimeAdvance());
        }
        return DayPhase.UNSPECIFIED;
    }

    private static String lastSceneTime(ChapterPlanItemEntity item) {
        if (item.getScenes() == null) {
            return null;
        }
        for (int i = item.getScenes().size() - 1; i >= 0; i--) {
            ScenePlan scene = item.getScenes().get(i);
            if (scene != null && StringUtils.isNotBlank(scene.time())) {
                return scene.time().trim();
            }
        }
        return null;
    }

    private static String collectScenesText(ChapterPlanItemEntity item) {
        if (item.getScenes() == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ScenePlan s : item.getScenes()) {
            if (s == null) {
                continue;
            }
            sb.append(' ').append(StringUtils.defaultString(s.time()))
                    .append(' ').append(StringUtils.defaultString(s.location()))
                    .append(' ').append(StringUtils.defaultString(s.intention()))
                    .append(' ').append(StringUtils.defaultString(s.outcome()));
        }
        return sb.toString();
    }

    private static boolean isOppositeClimate(String prevClimate, String currentText) {
        if (StringUtils.isBlank(prevClimate) || StringUtils.isBlank(currentText)) {
            return false;
        }
        boolean prevCold = WINTER_COLD_MARKERS.matcher(prevClimate).find();
        boolean prevHot = SUMMER_HEAT_MARKERS.matcher(prevClimate).find();
        boolean curCold = WINTER_COLD_MARKERS.matcher(currentText).find();
        boolean curHot = SUMMER_HEAT_MARKERS.matcher(currentText).find();
        return (prevCold && curHot) || (prevHot && curCold);
    }

    private static Set<String> extractPrevReferenceTokens(ChapterSummaryEntity prev) {
        if (prev == null) {
            return Set.of();
        }
        Set<String> tokens = new LinkedHashSet<>();
        if (StringUtils.isNotBlank(prev.getPlacePoint())) {
            collectTokens(prev.getPlacePoint(), tokens);
        }
        if (prev.getCharacterStates() != null) {
            for (var e : prev.getCharacterStates()) {
                if (e != null) {
                    collectTokens(e.getName(), tokens);
                    tokens.addAll(extractNameSegments(e.getName()));
                    collectTokens(e.getStatus(), tokens);
                }
            }
        }
        if (prev.getItemStates() != null) {
            for (var e : prev.getItemStates()) {
                if (e != null) {
                    collectTokens(e.getName(), tokens);
                    collectTokens(e.getStatus(), tokens);
                }
            }
        }
        collectTokens(prev.getSummary(), tokens);
        return tokens;
    }

    private static Set<String> extractItemTokens(ChapterPlanItemEntity item) {
        Set<String> tokens = new LinkedHashSet<>();
        if (item.getCharacters() != null) {
            item.getCharacters().forEach(c -> {
                collectTokens(c, tokens);
                tokens.addAll(extractNameSegments(c));
            });
        }
        if (item.getScenes() != null) {
            for (ScenePlan s : item.getScenes()) {
                if (s != null) {
                    s.characters().forEach(c -> {
                        collectTokens(c, tokens);
                        tokens.addAll(extractNameSegments(c));
                    });
                    collectTokens(s.location(), tokens);
                    collectTokens(s.outcome(), tokens);
                }
            }
        }
        collectTokens(item.getEndingHook(), tokens);
        collectTokens(item.getGoal(), tokens);
        return tokens;
    }

    /**
     * 提取多段姓名中的间隔号/连字符/空白分段（如 "维尔纳·阿什福德" -> ["维尔纳", "阿什福德"]）。
     * 仅返回长度 >= 2 的分段；不含分隔符时返回空集。全题材通用，零词表依赖。
     */
    public static Set<String> extractNameSegments(String rawName) {
        if (StringUtils.isBlank(rawName)) {
            return Set.of();
        }
        String trimmed = rawName.trim();
        if (!NAME_SEGMENT_SPLIT.matcher(trimmed).find()) {
            return Set.of();
        }
        Set<String> segments = new LinkedHashSet<>();
        for (String part : NAME_SEGMENT_SPLIT.split(trimmed)) {
            String p = part.trim();
            if (p.length() >= 2 && !p.equals(trimmed)) {
                segments.add(p);
            }
        }
        return segments;
    }

    /**
     * 展开人物名称的常见合法指代形态：
     * 1) 规范全名；
     * 2) 含间隔号/连字符/空格的多段名各分段（如 "维尔纳·阿什福德" -> "维尔纳"、"阿什福德"）；
     * 3) 不含分隔符的纯汉字 3 字及以上姓名保留后两字简称（如 "陆远山" -> "远山"）。
     */
    public static Set<String> expandNameAliases(String rawName) {
        if (StringUtils.isBlank(rawName)) {
            return Set.of();
        }
        String trimmed = rawName.trim();
        Set<String> aliases = new LinkedHashSet<>();
        aliases.add(trimmed);
        Set<String> segments = extractNameSegments(trimmed);
        if (!segments.isEmpty()) {
            aliases.addAll(segments);
        } else if (trimmed.length() >= 3 && PURE_HAN.matcher(trimmed).matches()) {
            aliases.add(trimmed.substring(trimmed.length() - 2));
        }
        return aliases;
    }

    private record PreservedTime(String displayTime, StoryDate resolvedDate, Integer resolvedElapsedDays,
                                 boolean deferredOrRejected) {
        private PreservedTime(String displayTime, StoryDate resolvedDate, Integer resolvedElapsedDays) {
            this(displayTime, resolvedDate, resolvedElapsedDays, false);
        }
    }

    private record EraAnchor(String eraYear, String monthSeason, String dayPart) {
        boolean hasStructure() {
            return eraYear != null || monthSeason != null;
        }

        String eraAndMonthPrefix() {
            StringBuilder sb = new StringBuilder();
            if (eraYear != null) sb.append(eraYear);
            if (monthSeason != null) sb.append(monthSeason);
            return sb.toString();
        }

        String dateBase() {
            StringBuilder sb = new StringBuilder();
            if (eraYear != null) sb.append(eraYear);
            if (monthSeason != null) sb.append(monthSeason);
            if (dayPart != null) sb.append(dayPart);
            return sb.toString();
        }
    }

    /**
     * 全题材主时钟精度防退化：
     * - 遇到显式跨年大跳词时不强拼旧年份/旧纪年；
     * - 公历分支：保留完整公历，补齐缺年份月日（支持 12月→1月 跨年）、星期+时段对齐、相对推进词、同日纯时段；
     * - 非公历/玄幻/古风/星历分支：保留已有 L1 纪年锚，按缺级补回 prevEraYear / prevMonthSeason / 同日底板；
     * - 纯天数/无历法：原样保留，绝不强造公历或虚构纪年。
     */
    static PreservedTime preserveCalendarPrecision(String actualTime,
                                                   StoryDate prevDate,
                                                   String prevDisplay,
                                                   int plannedDelta,
                                                   int baseElapsedDays) {
        if (StringUtils.isBlank(actualTime)) {
            return new PreservedTime(actualTime, null, null);
        }
        String trimmed = actualTime.trim();
        if (EXPLICIT_CROSS_YEAR_JUMP.matcher(trimmed).find()) {
            return new PreservedTime(trimmed, null, null);
        }

        // 1. 公历分支：历史有公历日期锚且本章非架空历法/非农历
        if (prevDate != null && !StoryDate.isFictionalCalendar(trimmed) && !StoryDate.hasLunarMarkers(trimmed)) {
            // 1a. 已有完整公历年月日或已带明确公历年份 -> 原样保留
            if (GREGORIAN_YEAR_PREFIX.matcher(trimmed).find()) {
                StoryDate parsed = StoryDate.parseRangeEnd(trimmed, prevDate);
                Integer elapsed = parsed != null && !parsed.isBefore(prevDate)
                        ? baseElapsedDays + prevDate.daysUntil(parsed) : null;
                return new PreservedTime(trimmed, parsed, elapsed);
            }

            // 1b. 仅含月日缺年份（如 "六月二十四日傍晚六点" / "6月24日傍晚六点"）-> 补齐 YYYY年M月D日（跨年 12月->1月 自动 year+1）
            Matcher mdMatcher = GREGORIAN_MD_FRAGMENT.matcher(trimmed);
            if (mdMatcher.find()) {
                StoryDate parsed = StoryDate.parseAbsolute(trimmed, prevDate);
                if (parsed == null || (parsed.isBefore(prevDate) && prevDate.month() >= 11)) {
                    // 尝试跨年（如 2002-12-30 -> 1月2日，或 2003-12-30 -> 2月29日闰年）
                    StoryDate nextYearBase = StoryDate.of(prevDate.year() + 1, 1, 1);
                    StoryDate nextYearParsed = StoryDate.parseAbsolute(trimmed, nextYearBase);
                    if (nextYearParsed != null && nextYearParsed.month() <= 2 && !nextYearParsed.isBefore(prevDate)) {
                        parsed = nextYearParsed;
                    }
                }
                if (parsed != null) {
                    String rebuilt = trimmed.substring(0, mdMatcher.start())
                            + parsed
                            + trimmed.substring(mdMatcher.end());
                    Integer elapsed = !parsed.isBefore(prevDate)
                            ? baseElapsedDays + prevDate.daysUntil(parsed) : null;
                    return new PreservedTime(rebuilt, parsed, elapsed);
                }
            }

            // 1c. 相对周/天数+星期 或 裸星期（如 "下周三傍晚" / "两周后周三" / "三天后周六" / "周五傍晚"）
            StoryDate.RelativeWeekdayResolution weekdayRes = StoryDate.resolveRelativeWeekday(trimmed, prevDate, plannedDelta);
            if (weekdayRes != null) {
                if (weekdayRes.rejected()) {
                    return new PreservedTime(trimmed, null, null, true);
                }
                if (weekdayRes.hasDate()) {
                    StoryDate aligned = weekdayRes.resolvedDate();
                    String rebuilt = buildGregorianFromWeekday(aligned, weekdayRes, trimmed);
                    return new PreservedTime(rebuilt, aligned, baseElapsedDays + prevDate.daysUntil(aligned));
                }
            }

            // 1d. 仅含相对推进词（如 "次日清晨" / "三天后傍晚" / "当晚"）-> 用 StoryDate.advanceFromRelative 补全 YYYY年M月D日 前缀
            StoryDate relDate = StoryDate.advanceFromRelative(trimmed, prevDate);
            if (relDate != null) {
                String rebuilt = buildGregorianFromRelative(relDate, trimmed);
                Integer elapsed = !relDate.isBefore(prevDate)
                        ? baseElapsedDays + prevDate.daysUntil(relDate) : null;
                return new PreservedTime(rebuilt, relDate, elapsed);
            }

            // 1e. 仅含纯时段且同日（delta == 0）-> 补全 prevDate 前缀（约定语境仅检查约定引导词前的当前时段）
            int deferredStart = (weekdayRes != null && weekdayRes.hasDeferredOnly())
                    ? weekdayRes.firstDeferredStart()
                    : StoryDate.firstDeferredAppointmentStart(trimmed);
            String phaseProbe = deferredStart >= 0 ? trimmed.substring(0, deferredStart) : trimmed;
            if (plannedDelta == 0 && StoryClock.parsePhase(phaseProbe).isSpecified()) {
                return new PreservedTime(prevDate + trimmed, prevDate, baseElapsedDays);
            }
            return new PreservedTime(trimmed, null, null, deferredStart >= 0);
        }

        // 2. 非公历/玄幻/古风/星历分支：prevDate == null 且历史 prevDisplay 含结构化 L1 纪年锚或 L2 月/季锚
        if (prevDate == null && StringUtils.isNotBlank(prevDisplay)) {
            EraAnchor prevEra = parseEraAnchor(prevDisplay);
            if (!prevEra.hasStructure()) {
                // 纯天数/无历法（如 "副本第3夜"、"昨日傍晚"）-> 绝不强造公历或虚构纪年
                return new PreservedTime(trimmed, null, null);
            }
            EraAnchor curEra = parseEraAnchor(trimmed);
            // 2a. 本章已有 L1 纪年锚 -> 原样保留
            if (curEra.eraYear() != null) {
                return new PreservedTime(trimmed, null, null);
            }
            // 2b. 丢纪年但有月/季（如 "三月初三傍晚" / "霜月第6日午后"）-> 补回 prevEraYear
            if (curEra.monthSeason() != null) {
                if (prevEra.eraYear() != null) {
                    return new PreservedTime(prevEra.eraYear() + trimmed, null, null);
                }
                return new PreservedTime(trimmed, null, null);
            }
            // 2c. 丢纪年与月/季但有日（如 "初五夜里"）-> 补回 prevEraYear + prevMonthSeason
            if (curEra.dayPart() != null) {
                String prefix = prevEra.eraAndMonthPrefix();
                if (!prefix.isEmpty()) {
                    return new PreservedTime(prefix + trimmed, null, null);
                }
                return new PreservedTime(trimmed, null, null);
            }
            // 2d. 仅含纯时段或相对词 -> 同日拼回前章日期底板，跨日至少保留 prevEraYear（及月/季锚）前缀
            boolean crossDay = plannedDelta > 0
                    || (RELATIVE_CROSS_DAY.matcher(trimmed).find() && !StoryDate.hasNegatedOvernight(trimmed));
            if (!crossDay) {
                String basePrefix = prevEra.dateBase();
                if (!basePrefix.isEmpty()) {
                    String suffix = stripSameDayRelativeWord(trimmed);
                    return new PreservedTime(basePrefix + suffix, null, null);
                }
            } else {
                String prefix = prevEra.eraAndMonthPrefix();
                if (!prefix.isEmpty()) {
                    return new PreservedTime(prefix + "，" + trimmed, null, null);
                }
            }
        }

        return new PreservedTime(trimmed, null, null);
    }

    private static String buildGregorianFromWeekday(StoryDate targetDate,
                                                    StoryDate.RelativeWeekdayResolution resolution,
                                                    String raw) {
        String prefix = raw.substring(0, resolution.matchStart()).trim();
        String matched = raw.substring(resolution.matchStart(), resolution.matchEnd());
        String suffix = raw.substring(resolution.matchEnd()).trim();
        if (prefix.isEmpty()) {
            suffix = suffix.replaceFirst("^[，,、\\s]+", "");
        }
        String phaseFallback = "";
        if (!StoryClock.parsePhase(suffix).isSpecified()) {
            if (matched.startsWith("当晚")) {
                phaseFallback = "晚";
            } else if (matched.startsWith("次晨")) {
                phaseFallback = "清晨";
            }
        }
        String dateLabel = targetDate + "（" + StoryDate.formatDayOfWeekCn(resolution.matchedDayOfWeek()) + "）";
        return prefix + dateLabel + phaseFallback + suffix;
    }

    private static String buildGregorianFromRelative(StoryDate targetDate, String raw) {
        if (raw.startsWith("次晨")) {
            String rest = raw.substring(2).trim();
            return targetDate + (rest.isEmpty() ? "清晨" : (StoryClock.parsePhase(rest).isSpecified() ? rest : "清晨" + rest));
        }
        if (raw.startsWith("当晚")) {
            String rest = raw.substring(2).trim();
            return targetDate + (rest.isEmpty() ? "晚" : (StoryClock.parsePhase(rest).isSpecified() ? rest : "晚" + rest));
        }
        Matcher relPrefix = RELATIVE_DATE_PREFIX.matcher(raw);
        if (relPrefix.find()) {
            String rest = raw.substring(relPrefix.end()).trim();
            return rest.isEmpty() ? targetDate.toString() : targetDate + rest;
        }
        Matcher advPrefix = RELATIVE_ADVANCE_FRAGMENT.matcher(raw);
        if (advPrefix.find()) {
            String rest = raw.substring(advPrefix.end()).trim();
            return rest.isEmpty() ? targetDate.toString() : targetDate + rest;
        }
        return targetDate + "，" + raw;
    }

    private static String stripSameDayRelativeWord(String raw) {
        if (raw.startsWith("当晚")) {
            String rest = raw.substring(2).trim();
            return rest.isEmpty() ? "晚" : rest;
        }
        String stripped = raw.replaceFirst("^(?:承接上章)?(?:同日|当日|当天|是日)[，,、\\s]*", "").trim();
        return stripped.isEmpty() ? raw : stripped;
    }

    private static EraAnchor parseEraAnchor(String text) {
        if (StringUtils.isBlank(text)) {
            return new EraAnchor(null, null, null);
        }
        String eraYear = null;
        int afterEraIdx = 0;

        Matcher cal = L1_ERA_CALENDAR.matcher(text);
        if (cal.find()) {
            eraYear = cal.group().replaceAll("\\s+", "");
            afterEraIdx = cal.end();
        } else {
            Matcher gz = L1_GANZHI_YEAR.matcher(text);
            if (gz.find()) {
                eraYear = gz.group().replaceAll("\\s+", "");
                afterEraIdx = gz.end();
            } else {
                Matcher reign = L1_REIGN_YEAR.matcher(text);
                while (reign.find()) {
                    String prefix = reign.group(1);
                    if (!NON_REIGN_PREFIX.matcher(prefix).find()) {
                        eraYear = reign.group().replaceAll("\\s+", "");
                        afterEraIdx = reign.end();
                        break;
                    }
                }
            }
        }

        String tail = text.substring(afterEraIdx);
        String monthSeason = null;
        int afterMonthIdx = 0;
        Matcher monthMatcher = L2_MONTH_ANCHOR.matcher(tail);
        if (monthMatcher.find()) {
            monthSeason = monthMatcher.group().replaceAll("\\s+", "");
            afterMonthIdx = monthMatcher.end();
        } else {
            Matcher seasonMatcher = L2_SEASON_ANCHOR.matcher(tail);
            if (seasonMatcher.find()) {
                monthSeason = seasonMatcher.group().replaceAll("\\s+", "");
                afterMonthIdx = seasonMatcher.end();
            }
        }

        String dayTail = tail.substring(afterMonthIdx);
        String dayPart = null;
        Matcher dayMatcher = L3_DAY_ANCHOR.matcher(dayTail);
        if (dayMatcher.find()) {
            dayPart = dayMatcher.group().replaceAll("\\s+", "");
        }
        return new EraAnchor(eraYear, monthSeason, dayPart);
    }

    /** 判定摘要模型生成的 timePoint 是否明显不可信（应回退到计划权威时钟）： */
    private static boolean isUnreliableSummaryTimePoint(String summaryTimePoint,
                                                        String authorityDisplayTime,
                                                        StoryDate prevDate) {
        if (StringUtils.isBlank(summaryTimePoint)) {
            return true;
        }
        if (FUZZY_TIME_POINT.matcher(summaryTimePoint).find()) {
            return true;
        }
        if (prevDate != null) {
            StoryDate parsed = StoryDate.parseAbsolute(summaryTimePoint, null);
            if (parsed != null && parsed.isBefore(prevDate)) {
                return true;
            }
        }
        Integer summaryYear = extractNumericYear(summaryTimePoint);
        Integer authorityYear = extractNumericYear(authorityDisplayTime);
        return summaryYear != null && authorityYear != null && summaryYear < authorityYear;
    }

    private static Integer extractNumericYear(String text) {
        if (StringUtils.isBlank(text)) {
            return null;
        }
        Matcher m = YEAR_TOKEN.matcher(text);
        if (!m.find()) {
            return null;
        }
        String raw = m.group(1);
        int value = 0;
        for (int i = 0; i < raw.length(); i++) {
            int digit = toDigit(raw.charAt(i));
            if (digit < 0) {
                return null;
            }
            value = value * 10 + digit;
        }
        return value;
    }

    private static int toDigit(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        return switch (c) {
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
    }

    public static void collectTokens(String text, Set<String> out) {
        if (StringUtils.isBlank(text)) {
            return;
        }
        Matcher m = ANCHOR_TOKEN.matcher(text);
        while (m.find()) {
            String token = m.group().trim();
            if (!ANCHOR_STOP_WORDS.contains(token)) {
                out.add(token);
            }
        }
    }

    private static boolean sharesAnyToken(String anchor, Set<String> referenceTokens) {
        Set<String> anchorTokens = new LinkedHashSet<>();
        collectTokens(anchor, anchorTokens);
        for (String t : anchorTokens) {
            if (referenceTokens.contains(t)) {
                return true;
            }
            for (String ref : referenceTokens) {
                if ((t.length() >= 2 && ref.contains(t)) || (ref.length() >= 2 && t.contains(ref))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static <T> void trimToWindow(List<T> list, int maxSize) {
        while (list.size() > maxSize) {
            list.remove(0);
        }
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (StringUtils.isNotBlank(c)) {
                return c.trim();
            }
        }
        return null;
    }
}
