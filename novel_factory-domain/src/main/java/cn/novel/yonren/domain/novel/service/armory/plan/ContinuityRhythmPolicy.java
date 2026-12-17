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
        if (resolved != null) {
            if (StringUtils.isNotBlank(summary.getTimePoint()) && StringUtils.isBlank(resolved.getDisplayTime())) {
                resolved.setDisplayTime(summary.getTimePoint().trim());
            } else if (StringUtils.isNotBlank(summary.getTimePoint()) && item != null && item.getContinuity() == null) {
                // 无结构化 continuity 时尊重摘要实际时间点
                resolved.setDisplayTime(summary.getTimePoint().trim());
                DayPhase parsed = StoryClock.parsePhase(summary.getTimePoint());
                if (parsed.isSpecified()) {
                    resolved.setDayPhase(parsed);
                }
            }
            boolean shouldOverrideTimePoint = StringUtils.isBlank(summary.getTimePoint());
            if (!shouldOverrideTimePoint
                    && item != null && item.getContinuity() != null
                    && StringUtils.isNotBlank(resolved.getDisplayTime())
                    && isUnreliableSummaryTimePoint(summary.getTimePoint(), resolved.getDisplayTime(), prevDate)) {
                shouldOverrideTimePoint = true;
            }
            if (shouldOverrideTimePoint && StringUtils.isNotBlank(resolved.getDisplayTime())) {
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
            if (s.getStoryClock() != null) {
                current = StoryClock.builder()
                        .elapsedDays(s.getStoryClock().getElapsedDays())
                        .dayPhase(s.getStoryClock().getDayPhase())
                        .climateOrSeason(s.getStoryClock().getClimateOrSeason())
                        .displayTime(s.getStoryClock().getDisplayTime())
                        .build();
            } else if (StringUtils.isNotBlank(s.getTimePoint())) {
                DayPhase phase = StoryClock.parsePhase(s.getTimePoint());
                int days = prevElapsed;
                if (rolling != null && isExplicitNextDay(s.getTimePoint())) {
                    days += 1;
                }
                current = StoryClock.builder()
                        .elapsedDays(days)
                        .dayPhase(phase)
                        .climateOrSeason(rolling == null ? null : rolling.getClimateOrSeason())
                        .displayTime(s.getTimePoint().trim())
                        .build();
            } else {
                continue;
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

    /**
     * 规划段机械硬校验：返回 null 表示通过，非空为需要带反馈重规划的违规描述。
     *
     * <p>兼容策略：若章节未携带 {@code continuity} 对象（老计划或老单测），该章跳过此门禁。
     */
    public static String validate(List<ChapterPlanItemEntity> chapters,
                                  List<ChapterSummaryEntity> history,
                                  boolean hardJumpRequired) {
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
            if (c == null) {
                prevClock = resolveClock(item, prevClock);
                prevMode = null;
                prevStartPhase = DayPhase.UNSPECIFIED;
                prevClosing = null;
                prevEntities = Set.of();
                continue;
            }

            ContinuityMode mode = c.getMode();
            int delta = c.getDeltaDays() == null ? 0 : c.getDeltaDays();
            DayPhase startPhase = c.getStartPhase() == null ? DayPhase.UNSPECIFIED : c.getStartPhase();
            DayPhase endPhase = c.getEndPhase() == null ? DayPhase.UNSPECIFIED : c.getEndPhase();
            OpeningMove opening = c.getOpeningMove();
            ClosingMove closing = c.getClosingMove();

            // 1. 算术一致性校验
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
                } else if ((mode == ContinuityMode.IMMEDIATE || mode == ContinuityMode.SAME_DAY)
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
            prevClock = resolveClock(item, prevClock);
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

    /** 为规划层渲染动态节奏与开尾避让硬约束（全题材通用）。 */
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
        ChapterSummaryEntity last = ordered.get(ordered.size() - 1);
        StoryClock lastClock = latestClock(ordered, null);

        StringBuilder sb = new StringBuilder();
        sb.append("\n\n【章间节奏与首尾承接硬约束】");
        if (lastClock != null) {
            sb.append("\n- 当前权威时钟基准：").append(lastClock.renderLabel());
        }
        if (last.getClosingMove() == ClosingMove.CLIFFHANGER_ACTION
                || last.getClosingMove() == ClosingMove.UNRESOLVED_DIALOGUE) {
            sb.append("\n- 上章以 ").append(last.getClosingMove())
                    .append("（动作/对白悬停）收尾：本章 continuity.mode **必须为 IMMEDIATE**，openingMove 必须直接接住该动作或话头。");
        } else if (!hardJumpRequired && last.getContinuityMode() == ContinuityMode.TIME_SKIP) {
            sb.append("\n- 上章已跨日跳接（TIME_SKIP）：本章 **禁止再用 TIME_SKIP**，请选 IMMEDIATE 或 SAME_DAY 把情节演透。");
        } else if (!hardJumpRequired) {
            sb.append("\n- 默认优先使用 IMMEDIATE 或 SAME_DAY 保持整块连续性；仅在当前事件明确告一段落且需要推时间时才用 TIME_SKIP。");
        }

        int from = Math.max(0, ordered.size() - (ATMOSPHERE_WINDOW_SIZE - 1));
        List<ChapterSummaryEntity> window = ordered.subList(from, ordered.size());
        boolean usedAtmOpen = window.stream().anyMatch(s -> s.getOpeningMove() == OpeningMove.SCENE_ATMOSPHERE);
        boolean usedAtmClose = window.stream().anyMatch(s -> s.getClosingMove() == ClosingMove.AMBIENT_AFTERGLOW);
        if (usedAtmOpen || usedAtmClose) {
            sb.append("\n- 开尾手法互斥禁用：");
            if (usedAtmOpen) {
                sb.append("近 ").append(window.size()).append(" 章已用过 SCENE_ATMOSPHERE，本章**禁止再用环境/景物起手**；");
            }
            if (usedAtmClose) {
                sb.append("近 ").append(window.size()).append(" 章已用过 AMBIENT_AFTERGLOW，本章**禁止再用环境/声音余韵收尾**。");
            }
        }
        return sb.toString();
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

    /**
     * 判定摘要模型生成的 timePoint 是否明显不可信（应回退到计划权威时钟）：
     * 1) 含 "某日/某月/某年/某天/某时/未知/不详" 等模糊占位词；
     * 2) 公历绝对日期早于上章可信锚 prevDate；
     * 3) 带有明确的阿拉伯或中文纪年数字（如 "四零六年"），且严格小于权威时钟中的纪年（如 "四零七年"），
     *    常见于摘要把正文回忆/卷宗中的旧案年份错抄成了本章时间点。
     */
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
