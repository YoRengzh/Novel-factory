package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ClosingMove;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ContinuityMode;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.OpeningMove;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.DayPhase;
import cn.novel.yonren.types.enums.ChapterType;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContinuityRhythmPolicyTest {

    @Test
    void repeatedCalendarLabelsDoNotAddDaysButExplicitSpansStillAdvance() {
        var anchor = cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate.of(2024, 2, 1);
        var same = ChapterContinuity.builder().mode(ContinuityMode.SAME_DAY).deltaDays(0).build();
        var item = ChapterPlanItemEntity.builder().chapterNo(1).continuity(same).build();
        for (String label : List.of("展会四月开幕", "12月中旬", "活动次日", "第123天夜")) {
            same.setDisplayTime(label);
            assertEquals(0, ContinuityRhythmPolicy.resolveClock(item, null).getElapsedDays(), label);
            assertEquals(0, ContinuityRhythmPolicy.resolveClock(item, null, anchor).getElapsedDays(), label);
        }
        same.setDisplayTime("7月29日至8月2日");
        assertEquals(4, ContinuityRhythmPolicy.resolveClock(item, null).getElapsedDays());
        item.setTimeAdvance("三个月后");
        assertEquals(90, ContinuityRhythmPolicy.resolveClock(item, null, anchor).getElapsedDays());
        item.setTimeAdvance("从第244天到第245天");
        item.setContinuity(ChapterContinuity.builder().mode(ContinuityMode.TIME_SKIP).deltaDays(1).build());
        assertEquals(1, ContinuityRhythmPolicy.resolveClock(item, null, anchor).getElapsedDays());
    }

    @Test
    void validate_skipsLegacyPlansWithoutContinuity() {
        ChapterPlanItemEntity legacy = ChapterPlanItemEntity.builder()
                .chapterNo(2)
                .title("旧计划")
                .goal("继续推进")
                .build();
        assertNull(ContinuityRhythmPolicy.validate(List.of(legacy), List.of(), false));
    }

    @Test
    void validate_rejectsSameDayTimeRegression_inXianxia() {
        ChapterSummaryEntity prev = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .summary("林玄在丹房练气受阻，周执事傍晚送来残丹。")
                .placePoint("外门丹房")
                .storyClock(StoryClock.builder()
                        .elapsedDays(0)
                        .dayPhase(DayPhase.AFTERNOON)
                        .climateOrSeason("深秋山寒")
                        .displayTime("太初历370年秋")
                        .build())
                .continuityMode(ContinuityMode.SAME_DAY)
                .closingMove(ClosingMove.CONCRETE_DECISION)
                .build();
        ChapterPlanItemEntity ch2 = ChapterPlanItemEntity.builder()
                .chapterNo(2)
                .chapterType(ChapterType.NORMAL)
                .continuity(ChapterContinuity.builder()
                        .mode(ContinuityMode.SAME_DAY)
                        .deltaDays(0)
                        .startPhase(DayPhase.MORNING)
                        .endPhase(DayPhase.NOON)
                        .climateOrSeason("深秋山寒")
                        .carryoverAnchor("林玄拿着丹房的残丹找周执事对质")
                        .openingMove(OpeningMove.ACTION_IN_PROGRESS)
                        .closingMove(ClosingMove.CONCRETE_DECISION)
                        .build())
                .build();

        String issue = ContinuityRhythmPolicy.validate(List.of(ch2), List.of(prev), false);
        assertNotNull(issue);
        assertTrue(issue.contains("时间倒流"));
    }

    @Test
    void validate_rejectsConsecutiveTimeSkips_unlessTransitionOrHardJump() {
        ChapterSummaryEntity prev = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .summary("亚瑟率领骑士团抵达黑铁要塞。")
                .placePoint("黑铁要塞")
                .storyClock(StoryClock.builder().elapsedDays(3).dayPhase(DayPhase.DAWN).climateOrSeason("霜月冷风").build())
                .continuityMode(ContinuityMode.TIME_SKIP)
                .closingMove(ClosingMove.CONCRETE_DECISION)
                .build();
        ChapterPlanItemEntity ch2 = ChapterPlanItemEntity.builder()
                .chapterNo(2)
                .chapterType(ChapterType.NORMAL)
                .continuity(ChapterContinuity.builder()
                        .mode(ContinuityMode.TIME_SKIP)
                        .deltaDays(2)
                        .startPhase(DayPhase.MORNING)
                        .endPhase(DayPhase.NOON)
                        .climateOrSeason("霜月冷风")
                        .carryoverAnchor("亚瑟在黑铁要塞校阅骑士")
                        .openingMove(OpeningMove.TIME_BRIDGE)
                        .closingMove(ClosingMove.REVEAL_OR_SHIFT)
                        .build())
                .build();

        String normalIssue = ContinuityRhythmPolicy.validate(List.of(ch2), List.of(prev), false);
        assertNotNull(normalIssue);
        assertTrue(normalIssue.contains("不可连续跨日跳接"));

        assertNull(ContinuityRhythmPolicy.validate(List.of(ch2), List.of(prev), true));

        ch2.setChapterType(ChapterType.TRANSITION);
        assertNull(ContinuityRhythmPolicy.validate(List.of(ch2), List.of(prev), false));
    }

    @Test
    void validate_enforcesImmediateAfterCliffhanger_inInfiniteFlow() {
        ChapterSummaryEntity prev = ChapterSummaryEntity.builder()
                .chapterNo(4)
                .summary("副本倒计时仅剩三分钟，门外传来铁链拖地声。")
                .placePoint("废弃病院走廊")
                .storyClock(StoryClock.builder().elapsedDays(2).dayPhase(DayPhase.NIGHT).climateOrSeason("阴冷潮湿").build())
                .continuityMode(ContinuityMode.SAME_DAY)
                .closingMove(ClosingMove.CLIFFHANGER_ACTION)
                .build();

        ChapterPlanItemEntity skipped = ChapterPlanItemEntity.builder()
                .chapterNo(5)
                .chapterType(ChapterType.NORMAL)
                .continuity(ChapterContinuity.builder()
                        .mode(ContinuityMode.TIME_SKIP)
                        .deltaDays(1)
                        .startPhase(DayPhase.MORNING)
                        .endPhase(DayPhase.NOON)
                        .carryoverAnchor("病院走廊的铁链声")
                        .openingMove(OpeningMove.TIME_BRIDGE)
                        .closingMove(ClosingMove.CONCRETE_DECISION)
                        .build())
                .build();

        String issue = ContinuityRhythmPolicy.validate(List.of(skipped), List.of(prev), false);
        assertNotNull(issue);
        assertTrue(issue.contains("IMMEDIATE"));

        ChapterPlanItemEntity immediate = ChapterPlanItemEntity.builder()
                .chapterNo(5)
                .chapterType(ChapterType.NORMAL)
                .continuity(ChapterContinuity.builder()
                        .mode(ContinuityMode.IMMEDIATE)
                        .deltaDays(0)
                        .startPhase(DayPhase.NIGHT)
                        .endPhase(DayPhase.NIGHT)
                        .carryoverAnchor("废弃病院走廊门外逼近的铁链声")
                        .openingMove(OpeningMove.ACTION_IN_PROGRESS)
                        .closingMove(ClosingMove.REVEAL_OR_SHIFT)
                        .build())
                .build();
        assertNull(ContinuityRhythmPolicy.validate(List.of(immediate), List.of(prev), false));
    }

    @Test
    void validate_rejectsConsecutiveAtmosphereOpeningAndAfterglowClosing() {
        ChapterSummaryEntity prev = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .summary("陆瑾瑜和父亲看旧日历，宏达投资传单被塞进抽屉。")
                .placePoint("弄堂家中")
                .storyClock(StoryClock.builder().elapsedDays(0).dayPhase(DayPhase.EVENING).climateOrSeason("冬末寒意").build())
                .continuityMode(ContinuityMode.SAME_DAY)
                .openingMove(OpeningMove.SCENE_ATMOSPHERE)
                .closingMove(ClosingMove.AMBIENT_AFTERGLOW)
                .build();

        ChapterPlanItemEntity repeatOpenAndClose = ChapterPlanItemEntity.builder()
                .chapterNo(2)
                .chapterType(ChapterType.NORMAL)
                .continuity(ChapterContinuity.builder()
                        .mode(ContinuityMode.SAME_DAY)
                        .deltaDays(0)
                        .startPhase(DayPhase.NIGHT)
                        .endPhase(DayPhase.NIGHT)
                        .climateOrSeason("冬末寒意")
                        .carryoverAnchor("陆瑾瑜和陆远山盯着抽屉里的宏达投资传单")
                        .openingMove(OpeningMove.SCENE_ATMOSPHERE)
                        .closingMove(ClosingMove.AMBIENT_AFTERGLOW)
                        .build())
                .build();

        String issue = ContinuityRhythmPolicy.validate(List.of(repeatOpenAndClose), List.of(prev), false);
        assertNotNull(issue);
        assertTrue(issue.contains("SCENE_ATMOSPHERE"));
        assertTrue(issue.contains("AMBIENT_AFTERGLOW"));
    }

    @Test
    void validate_rejectsShortTermWinterToSummerDrift_unlessShiftDeclared() {
        ChapterSummaryEntity prev = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .summary("初八寒风里陆瑾瑜穿棉袄吃泡饭。")
                .placePoint("江南弄堂")
                .storyClock(StoryClock.builder().elapsedDays(0).dayPhase(DayPhase.MORNING).climateOrSeason("冬末严寒").build())
                .closingMove(ClosingMove.CONCRETE_DECISION)
                .build();

        ChapterPlanItemEntity ch2 = ChapterPlanItemEntity.builder()
                .chapterNo(2)
                .chapterType(ChapterType.NORMAL)
                .scenes(List.of(new ScenePlan("s1", List.of("陆瑾瑜"), "出门", "天热", List.of(), "听知了叫", "推进", List.of(), "弄堂", "初夏午后", null)))
                .continuity(ChapterContinuity.builder()
                        .mode(ContinuityMode.SAME_DAY)
                        .deltaDays(0)
                        .startPhase(DayPhase.AFTERNOON)
                        .endPhase(DayPhase.EVENING)
                        .climateOrSeason("初夏微风")
                        .carryoverAnchor("陆瑾瑜在江南弄堂吃早饭后出门")
                        .openingMove(OpeningMove.ACTION_IN_PROGRESS)
                        .closingMove(ClosingMove.CONCRETE_DECISION)
                        .build())
                .build();

        String issue = ContinuityRhythmPolicy.validate(List.of(ch2), List.of(prev), false);
        assertNotNull(issue);
        assertTrue(issue.contains("极端气候/季节冲突"));

        ch2.getContinuity().setClimateShiftDeclared(true);
        assertNull(ContinuityRhythmPolicy.validate(List.of(ch2), List.of(prev), false));
    }

    @Test
    void resolveClock_accumulatesElapsedDaysAndInheritsClimate() {
        StoryClock ch1Clock = StoryClock.builder()
                .elapsedDays(0)
                .dayPhase(DayPhase.EVENING)
                .climateOrSeason("圣历霜月严寒")
                .displayTime("霜月第1日傍晚")
                .build();
        ChapterPlanItemEntity ch2 = ChapterPlanItemEntity.builder()
                .chapterNo(2)
                .continuity(ChapterContinuity.builder()
                        .mode(ContinuityMode.TIME_SKIP)
                        .deltaDays(5)
                        .startPhase(DayPhase.DAWN)
                        .endPhase(DayPhase.AFTERNOON)
                        .displayTime("霜月第6日午后")
                        .build())
                .build();

        StoryClock ch2Clock = ContinuityRhythmPolicy.resolveClock(ch2, ch1Clock);
        assertEquals(5, ch2Clock.getElapsedDays());
        assertEquals(DayPhase.AFTERNOON, ch2Clock.getDayPhase());
        assertEquals("圣历霜月严寒", ch2Clock.getClimateOrSeason());
        assertEquals("霜月第6日午后", ch2Clock.getDisplayTime());
    }

    @Test
    void explicitOvernightImmediateChapterIsAllowedAndAdvancesElapsedDay() {
        StoryClock ch4Clock = StoryClock.builder()
                .elapsedDays(2)
                .dayPhase(DayPhase.NIGHT)
                .climateOrSeason("江南初夏")
                .displayTime("2002年5月18日深夜")
                .build();
        ChapterPlanItemEntity ch5 = ChapterPlanItemEntity.builder()
                .chapterNo(5)
                .timeAdvance("2002年5月18日深夜至5月19日清晨")
                .continuity(ChapterContinuity.builder()
                        .mode(ContinuityMode.IMMEDIATE)
                        .deltaDays(0)
                        .startPhase(DayPhase.NIGHT)
                        .endPhase(DayPhase.MORNING)
                        .displayTime("2002年5月18日深夜至5月19日清晨")
                        .carryoverAnchor("承接上章客厅摊开的传单与白条")
                        .openingMove(OpeningMove.ACTION_IN_PROGRESS)
                        .closingMove(ClosingMove.CONCRETE_DECISION)
                        .build())
                .build();

        assertTrue(ContinuityRhythmPolicy.isExplicitOvernight(ch5, ch5.getContinuity()));
        ChapterSummaryEntity prevSummary = ChapterSummaryEntity.builder()
                .chapterNo(4)
                .storyClock(ch4Clock)
                .continuityMode(ContinuityMode.SAME_DAY)
                .closingMove(ClosingMove.CONCRETE_DECISION)
                .build();
        String violation = ContinuityRhythmPolicy.validate(List.of(ch5), List.of(prevSummary), false);
        assertTrue(violation == null || !violation.contains("时段倒流"),
                "显式声明跨夜至次日清晨的 IMMEDIATE 章不应误报时段倒流，实际: " + violation);
        StoryClock resolved = ContinuityRhythmPolicy.resolveClock(ch5, ch4Clock);
        assertEquals(3, resolved.getElapsedDays(), "显式章内跨夜应使 elapsedDays + 1");
        assertEquals(DayPhase.MORNING, resolved.getDayPhase());
    }

    @Test
    void negatedOvernightMultiDaySpanAndLegacyClockRecoveryWorkAsExpected() {
        // 1. 否定跨夜语境（"未跨夜"）绝不豁免时段倒流、绝不自动加天
        StoryClock ch4Clock = StoryClock.builder()
                .elapsedDays(2).dayPhase(DayPhase.NIGHT).displayTime("2002年5月18日深夜").build();
        ChapterPlanItemEntity negated = ChapterPlanItemEntity.builder()
                .chapterNo(5)
                .timeAdvance("2002年5月18日深夜（未跨夜）")
                .continuity(ChapterContinuity.builder()
                        .mode(ContinuityMode.IMMEDIATE).deltaDays(0)
                        .startPhase(DayPhase.NIGHT).endPhase(DayPhase.MORNING)
                        .displayTime("2002年5月18日深夜，未跨夜")
                        .carryoverAnchor("承接客厅争论")
                        .openingMove(OpeningMove.ACTION_IN_PROGRESS)
                        .closingMove(ClosingMove.CONCRETE_DECISION)
                        .build())
                .build();
        org.junit.jupiter.api.Assertions.assertFalse(ContinuityRhythmPolicy.isExplicitOvernight(negated, negated.getContinuity()));
        String violation = ContinuityRhythmPolicy.validate(List.of(negated), List.of(), false);
        assertNotNull(violation);
        assertTrue(violation.contains("时段倒流"), "否定跨夜却写夜间到清晨必须保留时段倒流提示");
        assertEquals(2, ContinuityRhythmPolicy.resolveClock(negated, ch4Clock).getElapsedDays());

        // 2. 多日区间 "5月18日至5月22日" 上章结束于 18 日时累计增加 4 天（不与 deltaDays 重复叠加）
        ChapterPlanItemEntity multiDay = ChapterPlanItemEntity.builder()
                .chapterNo(6)
                .timeAdvance("2002年5月18日至2002年5月22日")
                .continuity(ChapterContinuity.builder()
                        .mode(ContinuityMode.TIME_SKIP).deltaDays(1)
                        .startPhase(DayPhase.MORNING).endPhase(DayPhase.EVENING)
                        .build())
                .build();
        StoryClock multiClock = ContinuityRhythmPolicy.resolveClock(multiDay, ch4Clock,
                cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate.of(2002, 5, 18));
        assertEquals(6, multiClock.getElapsedDays(), "5月18日至5月22日应按真实日差 +4，从 2 增至 6");

        // 3. 旧书第 5 章续写到第 6 章：旧时钟 elapsedDays=1 经可信锚只读恢复为 2，第 6 章同日续写仍为 2
        ChapterSummaryEntity s1 = ChapterSummaryEntity.builder()
                .chapterNo(1).timePoint("2002年5月17日傍晚")
                .storyClock(StoryClock.builder().elapsedDays(0).dayPhase(DayPhase.EVENING).displayTime("2002年5月17日傍晚").build())
                .build();
        ChapterSummaryEntity s5 = ChapterSummaryEntity.builder()
                .chapterNo(5).timePoint("2002年5月18日深夜至2002年5月19日清晨")
                .storyClock(StoryClock.builder().elapsedDays(1).dayPhase(DayPhase.MORNING).displayTime("2002年5月18日深夜至5月19日清晨").build())
                .build();
        StoryClock recovered = ContinuityRhythmPolicy.latestClock(List.of(s1, s5), 6);
        assertEquals(2, recovered.getElapsedDays(), "旧书第5章应从可信日历锚(5月17->5月19)在内存恢复为 2");
        assertEquals(1, s5.getStoryClock().getElapsedDays(), "只读恢复不得永久改写历史摘要原对象");

        ChapterPlanItemEntity ch6SameDay = ChapterPlanItemEntity.builder()
                .chapterNo(6)
                .timeAdvance("2002年5月19日上午")
                .continuity(ChapterContinuity.builder()
                        .mode(ContinuityMode.SAME_DAY).deltaDays(0)
                        .startPhase(DayPhase.MORNING).endPhase(DayPhase.NOON)
                        .build())
                .build();
        ChapterSummaryEntity s6 = ChapterSummaryEntity.builder().chapterNo(6).timePoint("2002年5月19日午间").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(s6, ch6SameDay, List.of(s1, s5));
        assertEquals(2, s6.getStoryClock().getElapsedDays(), "第 6 章同日续写累计天数应保持 2");
        assertEquals("2002年5月19日午间", s6.getTimePoint(), "有效且不倒流的 timePoint 应原样保留");
    }

    @Test
    void bindSummaryClockAndMoves_overridesFuzzyOrRegressedTimePointWithAuthorityClock() {
        ChapterSummaryEntity prev = ChapterSummaryEntity.builder()
                .chapterNo(8)
                .timePoint("午时")
                .storyClock(StoryClock.builder()
                        .elapsedDays(245).dayPhase(DayPhase.NOON)
                        .climateOrSeason("春末").displayTime("王国历四零七年春末，第245天，午时")
                        .build())
                .build();
        ChapterPlanItemEntity ch9 = ChapterPlanItemEntity.builder()
                .chapterNo(9)
                .continuity(ChapterContinuity.builder()
                        .mode(ContinuityMode.IMMEDIATE).deltaDays(0)
                        .startPhase(DayPhase.NOON).endPhase(DayPhase.AFTERNOON)
                        .displayTime("王国历四零七年春末，第245天，午时")
                        .build())
                .build();

        // 1. 含“某日”且把旧案年份“四零六年”抄成当前时间点 → 确定性回退为权威计划时钟
        ChapterSummaryEntity fuzzyAndRegressed = ChapterSummaryEntity.builder()
                .chapterNo(9).timePoint("四零六年冬某日午前").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(fuzzyAndRegressed, ch9, List.of(prev));
        assertEquals("王国历四零七年春末，第245天，午时", fuzzyAndRegressed.getTimePoint());

        // 2. 仅中文纪年倒流（无“某日”）同样回退
        ChapterSummaryEntity regressedOnly = ChapterSummaryEntity.builder()
                .chapterNo(9).timePoint("王国历四零六年冬初午时").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(regressedOnly, ch9, List.of(prev));
        assertEquals("王国历四零七年春末，第245天，午时", regressedOnly.getTimePoint());

        // 3. 同纪年正常时间点不被误覆写
        ChapterSummaryEntity valid = ChapterSummaryEntity.builder()
                .chapterNo(9).timePoint("王国历四零七年春末午后").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(valid, ch9, List.of(prev));
        assertEquals("王国历四零七年春末午后", valid.getTimePoint());
    }

    @Test
    void pendingSummaryDateDoesNotReplaceThePlannedClockOrCreateAnAnchor() {
        var pending = ChapterSummaryEntity.builder().chapterNo(1)
                .timePoint("翌日夜里").timePointScope("PENDING").build();
        assertNull(ContinuityRhythmPolicy.latestClock(List.of(pending), 2));

        var item = ChapterPlanItemEntity.builder().chapterNo(1).timeAdvance("清晨").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(pending, item, List.of());
        // PENDING 时间不采用未兑现计划日期造假时钟，也不进入 latestClock
        assertNull(pending.getStoryClock().getDisplayTime());
        assertNull(ContinuityRhythmPolicy.latestClock(List.of(pending), 2));

        var noTime = ChapterPlanItemEntity.builder().chapterNo(1).build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(pending, noTime, List.of());
        assertNull(pending.getStoryClock().getDisplayTime());
    }
    @Test
    void isolatedDocumentDateDoesNotOverrideExplicitRelativeClock() {
        var first = cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder()
                .chapterNo(1).timePoint("2026年5月1日").build();
        var second = cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder()
                .chapterNo(2).timePoint("2026年8月6日")
                .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder()
                        .displayTime("次日").elapsedDays(1).build()).build();
        var history = java.util.List.of(first, second);
        org.junit.jupiter.api.Assertions.assertEquals(1, ContinuityRhythmPolicy.latestClock(history, 3).getElapsedDays());
        org.junit.jupiter.api.Assertions.assertEquals(cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate.of(2026, 5, 2),
                ContinuityRhythmPolicy.latestDate(history, 3));
        second.getStoryClock().setDisplayTime("2026年8月6日");
        org.junit.jupiter.api.Assertions.assertEquals(cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate.of(2026, 8, 6),
                ContinuityRhythmPolicy.latestDate(history, 3));
    }

    @Test
    void preserveCalendarPrecision_gregorianGuardsAgainstYearAndDateLoss() {
        // 2002年6月24日是周一
        ChapterSummaryEntity ch1 = ChapterSummaryEntity.builder()
                .chapterNo(1).timePoint("2002年6月24日上午")
                .storyClock(StoryClock.builder().elapsedDays(10).dayPhase(DayPhase.MORNING)
                        .displayTime("2002年6月24日上午").build())
                .build();

        // 1. 中文/阿拉伯月日缺年份 -> 补齐 YYYY年M月D日 并同步 elapsedDays
        ChapterSummaryEntity ch2CnMd = ChapterSummaryEntity.builder().chapterNo(2).timePoint("六月二十四日傍晚六点").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(ch2CnMd,
                ChapterPlanItemEntity.builder().chapterNo(2).build(), List.of(ch1));
        assertEquals("2002年6月24日傍晚六点", ch2CnMd.getTimePoint());
        assertEquals("2002年6月24日傍晚六点", ch2CnMd.getStoryClock().getDisplayTime());
        assertEquals(10, ch2CnMd.getStoryClock().getElapsedDays());

        ChapterSummaryEntity ch2NumMd = ChapterSummaryEntity.builder().chapterNo(2).timePoint("6月25日清晨").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(ch2NumMd,
                ChapterPlanItemEntity.builder().chapterNo(2).build(), List.of(ch1));
        assertEquals("2002年6月25日清晨", ch2NumMd.getTimePoint());
        assertEquals(11, ch2NumMd.getStoryClock().getElapsedDays());

        // 2. 仅星期+时段（周三傍晚）-> 从周一(6/24)对齐首个周三(6/26)并更新 elapsedDays (+2)
        ChapterSummaryEntity ch3Weekday = ChapterSummaryEntity.builder().chapterNo(3).timePoint("周三傍晚").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(ch3Weekday,
                ChapterPlanItemEntity.builder().chapterNo(3).build(), List.of(ch1));
        assertEquals("2002年6月26日（周三）傍晚", ch3Weekday.getTimePoint());
        assertEquals(12, ch3Weekday.getStoryClock().getElapsedDays());

        // 计划 delta=9 且星期吻合（下周三 7/3）-> 优先对齐计划目标
        ChapterSummaryEntity ch3NextWed = ChapterSummaryEntity.builder().chapterNo(3).timePoint("周三傍晚").build();
        ChapterPlanItemEntity planNextWed = ChapterPlanItemEntity.builder().chapterNo(3)
                .continuity(ChapterContinuity.builder().mode(ContinuityMode.TIME_SKIP).deltaDays(9).build())
                .build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(ch3NextWed, planNextWed, List.of(ch1));
        assertEquals("2002年7月3日（周三）傍晚", ch3NextWed.getTimePoint());
        assertEquals(19, ch3NextWed.getStoryClock().getElapsedDays());

        // 3. 相对推进词（次日清晨）-> 补全 YYYY年M月D日 前缀
        ChapterSummaryEntity ch4Rel = ChapterSummaryEntity.builder().chapterNo(4).timePoint("次日清晨").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(ch4Rel,
                ChapterPlanItemEntity.builder().chapterNo(4).build(), List.of(ch1));
        assertEquals("2002年6月25日清晨", ch4Rel.getTimePoint());
        assertEquals(11, ch4Rel.getStoryClock().getElapsedDays());

        // 4. 纯时段且同日（delta=0）-> 补全 prevDate 前缀
        ChapterSummaryEntity ch5Phase = ChapterSummaryEntity.builder().chapterNo(5).timePoint("深夜").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(ch5Phase,
                ChapterPlanItemEntity.builder().chapterNo(5).build(), List.of(ch1));
        assertEquals("2002年6月24日深夜", ch5Phase.getTimePoint());
        assertEquals(10, ch5Phase.getStoryClock().getElapsedDays());

        // 5. 跨年 12月 -> 1月 自动 year+1
        ChapterSummaryEntity dec = ChapterSummaryEntity.builder()
                .chapterNo(10).timePoint("2002年12月30日晚")
                .storyClock(StoryClock.builder().elapsedDays(100).dayPhase(DayPhase.NIGHT)
                        .displayTime("2002年12月30日晚").build())
                .build();
        ChapterSummaryEntity jan = ChapterSummaryEntity.builder().chapterNo(11).timePoint("1月2日清晨").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(jan,
                ChapterPlanItemEntity.builder().chapterNo(11).build(), List.of(dec));
        assertEquals("2003年1月2日清晨", jan.getTimePoint());
        assertEquals(103, jan.getStoryClock().getElapsedDays());

        // 6. 显式跨年大跳词绝不强拼旧年份
        ChapterSummaryEntity nextYear = ChapterSummaryEntity.builder().chapterNo(12).timePoint("次年春初").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(nextYear,
                ChapterPlanItemEntity.builder().chapterNo(12).build(), List.of(dec));
        assertEquals("次年春初", nextYear.getTimePoint());
    }

    @Test
    void preserveCalendarPrecision_supportsXianxiaAncientStardateAndNoCalendarGenres() {
        // 1. 玄幻纪年：大衍历三百零五年春
        ChapterSummaryEntity xianxiaPrev = ChapterSummaryEntity.builder()
                .chapterNo(1).timePoint("大衍历三百零五年春")
                .storyClock(StoryClock.builder().elapsedDays(0).dayPhase(DayPhase.MORNING)
                        .displayTime("大衍历三百零五年春").build())
                .build();
        ChapterSummaryEntity xianxiaSameDay = ChapterSummaryEntity.builder().chapterNo(2).timePoint("傍晚").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(xianxiaSameDay,
                ChapterPlanItemEntity.builder().chapterNo(2).build(), List.of(xianxiaPrev));
        assertEquals("大衍历三百零五年春傍晚", xianxiaSameDay.getTimePoint());

        ChapterSummaryEntity xianxiaNextDay = ChapterSummaryEntity.builder().chapterNo(2).timePoint("次日清晨").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(xianxiaNextDay,
                ChapterPlanItemEntity.builder().chapterNo(2).build(), List.of(xianxiaPrev));
        assertEquals("大衍历三百零五年春，次日清晨", xianxiaNextDay.getTimePoint());

        ChapterSummaryEntity xianxiaSkipYears = ChapterSummaryEntity.builder().chapterNo(3).timePoint("数年后深秋").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(xianxiaSkipYears,
                ChapterPlanItemEntity.builder().chapterNo(3).build(), List.of(xianxiaPrev));
        assertEquals("数年后深秋", xianxiaSkipYears.getTimePoint(), "跨年大跳词不得强拼旧纪年");

        // 2. 古风年号：贞观三年三月初三傍晚
        ChapterSummaryEntity ancientPrev = ChapterSummaryEntity.builder()
                .chapterNo(1).timePoint("贞观三年三月初三傍晚")
                .storyClock(StoryClock.builder().elapsedDays(0).dayPhase(DayPhase.EVENING)
                        .displayTime("贞观三年三月初三傍晚").build())
                .build();
        ChapterSummaryEntity ancientLostEra = ChapterSummaryEntity.builder().chapterNo(2).timePoint("三月初四午后").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(ancientLostEra,
                ChapterPlanItemEntity.builder().chapterNo(2).build(), List.of(ancientPrev));
        assertEquals("贞观三年三月初四午后", ancientLostEra.getTimePoint());

        ChapterSummaryEntity ancientLostMonth = ChapterSummaryEntity.builder().chapterNo(3).timePoint("初五夜里").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(ancientLostMonth,
                ChapterPlanItemEntity.builder().chapterNo(3).build(), List.of(ancientPrev));
        assertEquals("贞观三年三月初五夜里", ancientLostMonth.getTimePoint());

        // 3. 星历：星历2145年3月5日 -> 丢纪年 3月6日午后 补回星历纪年（不误当公历）
        ChapterSummaryEntity starPrev = ChapterSummaryEntity.builder()
                .chapterNo(1).timePoint("星历2145年3月5日")
                .storyClock(StoryClock.builder().elapsedDays(0).dayPhase(DayPhase.NOON)
                        .displayTime("星历2145年3月5日").build())
                .build();
        ChapterSummaryEntity starLostEra = ChapterSummaryEntity.builder().chapterNo(2).timePoint("3月6日午后").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(starLostEra,
                ChapterPlanItemEntity.builder().chapterNo(2).build(), List.of(starPrev));
        assertEquals("星历2145年3月6日午后", starLostEra.getTimePoint());

        // 4. 纯天数/无历法（无限流/悬疑）：绝不强造公历或虚构纪年
        ChapterSummaryEntity dungeonPrev = ChapterSummaryEntity.builder()
                .chapterNo(1).timePoint("副本第3夜")
                .storyClock(StoryClock.builder().elapsedDays(2).dayPhase(DayPhase.NIGHT)
                        .displayTime("副本第3夜").build())
                .build();
        ChapterSummaryEntity dungeonNext = ChapterSummaryEntity.builder().chapterNo(2).timePoint("次日清晨").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(dungeonNext,
                ChapterPlanItemEntity.builder().chapterNo(2).build(), List.of(dungeonPrev));
        assertEquals("次日清晨", dungeonNext.getTimePoint(), "纯天数无历法题材绝不强造公历或虚构纪年");
    }

    @Test
    void preserveCalendarPrecision_relativeWeekdaysAppointmentsConflictsAndReplay() {
        // 基准：2002年6月26日（周三），elapsedDays = 56
        ChapterSummaryEntity chWed = ChapterSummaryEntity.builder()
                .chapterNo(80).timePoint("2002年6月26日（周三）傍晚")
                .storyClock(StoryClock.builder().elapsedDays(56).dayPhase(DayPhase.EVENING)
                        .displayTime("2002年6月26日（周三）傍晚").build())
                .build();

        // 1. 裸星期：周五傍晚 -> 6月28日（+2天）
        ChapterSummaryEntity fri = ChapterSummaryEntity.builder().chapterNo(81).timePoint("周五傍晚").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(fri,
                ChapterPlanItemEntity.builder().chapterNo(81).build(), List.of(chWed));
        assertEquals("2002年6月28日（周五）傍晚", fri.getTimePoint());
        assertEquals(58, fri.getStoryClock().getElapsedDays());

        // 2. 下周三傍晚 -> 7月3日（+7天），且绝无残留“下”字
        ChapterSummaryEntity nextWed = ChapterSummaryEntity.builder().chapterNo(81).timePoint("下周三傍晚").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(nextWed,
                ChapterPlanItemEntity.builder().chapterNo(81).build(), List.of(chWed));
        assertEquals("2002年7月3日（周三）傍晚", nextWed.getTimePoint());
        assertEquals(63, nextWed.getStoryClock().getElapsedDays());

        // 3. 两周后周三 / 两周后的周三 -> 7月10日（+14天），同一推进量只算一次且无残留前缀
        ChapterSummaryEntity twoWeeks1 = ChapterSummaryEntity.builder().chapterNo(81).timePoint("两周后周三傍晚").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(twoWeeks1,
                ChapterPlanItemEntity.builder().chapterNo(81).build(), List.of(chWed));
        assertEquals("2002年7月10日（周三）傍晚", twoWeeks1.getTimePoint());
        assertEquals(70, twoWeeks1.getStoryClock().getElapsedDays());

        ChapterSummaryEntity twoWeeks2 = ChapterSummaryEntity.builder().chapterNo(81).timePoint("两周后的周三清晨").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(twoWeeks2,
                ChapterPlanItemEntity.builder().chapterNo(81).build(), List.of(chWed));
        assertEquals("2002年7月10日（周三）清晨", twoWeeks2.getTimePoint());
        assertEquals(70, twoWeeks2.getStoryClock().getElapsedDays());

        // 4. 周日说下周一（2002-06-30 周日 -> 2002-07-01 周一，+1天）
        ChapterSummaryEntity chSun = ChapterSummaryEntity.builder()
                .chapterNo(80).timePoint("2002年6月30日晚")
                .storyClock(StoryClock.builder().elapsedDays(60).dayPhase(DayPhase.NIGHT)
                        .displayTime("2002年6月30日晚").build())
                .build();
        ChapterSummaryEntity nextMon = ChapterSummaryEntity.builder().chapterNo(81).timePoint("下周一清晨").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(nextMon,
                ChapterPlanItemEntity.builder().chapterNo(81).build(), List.of(chSun));
        assertEquals("2002年7月1日（周一）清晨", nextMon.getTimePoint());
        assertEquals(61, nextMon.getStoryClock().getElapsedDays());

        // 5. 跨年相对周（2002-12-29 周日 -> 下周三 = 2003-01-01，+3天）
        ChapterSummaryEntity chDecSun = ChapterSummaryEntity.builder()
                .chapterNo(90).timePoint("2002年12月29日晚")
                .storyClock(StoryClock.builder().elapsedDays(120).dayPhase(DayPhase.NIGHT)
                        .displayTime("2002年12月29日晚").build())
                .build();
        ChapterSummaryEntity crossYearWed = ChapterSummaryEntity.builder().chapterNo(91).timePoint("下周三清晨").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(crossYearWed,
                ChapterPlanItemEntity.builder().chapterNo(91).build(), List.of(chDecSun));
        assertEquals("2003年1月1日（周三）清晨", crossYearWed.getTimePoint());
        assertEquals(123, crossYearWed.getStoryClock().getElapsedDays());

        // 6. 约定日期不把章末推进到下周三
        ChapterSummaryEntity appointSameDay = ChapterSummaryEntity.builder()
                .chapterNo(81).timePoint("当晚约好下周三去县城").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(appointSameDay,
                ChapterPlanItemEntity.builder().chapterNo(81).build(), List.of(chWed));
        assertTrue(appointSameDay.getTimePoint().startsWith("2002年6月26日"), appointSameDay.getTimePoint());
        assertTrue(!appointSameDay.getTimePoint().contains("7月3日"), appointSameDay.getTimePoint());
        assertEquals(56, appointSameDay.getStoryClock().getElapsedDays());

        ChapterSummaryEntity appointOnly = ChapterSummaryEntity.builder()
                .chapterNo(81).timePoint("约好下周三傍晚去县城").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(appointOnly,
                ChapterPlanItemEntity.builder().chapterNo(81).build(), List.of(chWed));
        assertEquals("约好下周三傍晚去县城", appointOnly.getTimePoint());
        assertEquals(56, appointOnly.getStoryClock().getElapsedDays());

        // 7. 无法唯一解析（天数与星期冲突 / 本周回退）保留原文不编造
        ChapterSummaryEntity conflict = ChapterSummaryEntity.builder().chapterNo(81).timePoint("三天后周二傍晚").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(conflict,
                ChapterPlanItemEntity.builder().chapterNo(81).build(), List.of(chWed));
        assertEquals("三天后周二傍晚", conflict.getTimePoint());
        assertEquals(56, conflict.getStoryClock().getElapsedDays());

        ChapterSummaryEntity thisWeekPast = ChapterSummaryEntity.builder().chapterNo(81).timePoint("本周一傍晚").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(thisWeekPast,
                ChapterPlanItemEntity.builder().chapterNo(81).build(), List.of(chWed));
        assertEquals("本周一傍晚", thisWeekPast.getTimePoint());
        assertEquals(56, thisWeekPast.getStoryClock().getElapsedDays());

        // 8. 非公历（玄幻/古风）不受公历星期规则干扰
        ChapterSummaryEntity xianxiaPrev = ChapterSummaryEntity.builder()
                .chapterNo(1).timePoint("大衍历三百零五年春")
                .storyClock(StoryClock.builder().elapsedDays(10).dayPhase(DayPhase.MORNING)
                        .displayTime("大衍历三百零五年春").build())
                .build();
        ChapterSummaryEntity xianxiaWeek = ChapterSummaryEntity.builder().chapterNo(2).timePoint("下周三傍晚").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(xianxiaWeek,
                ChapterPlanItemEntity.builder().chapterNo(2).build(), List.of(xianxiaPrev));
        assertTrue(!xianxiaWeek.getTimePoint().contains("2002年"), xianxiaWeek.getTimePoint());

        // 9. 计划已有 plannedDelta 优先对齐裸星期
        ChapterSummaryEntity plannedWed = ChapterSummaryEntity.builder().chapterNo(81).timePoint("周三傍晚").build();
        ChapterPlanItemEntity planDelta7 = ChapterPlanItemEntity.builder().chapterNo(81)
                .continuity(ChapterContinuity.builder().mode(ContinuityMode.TIME_SKIP).deltaDays(7).build())
                .build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(plannedWed, planDelta7, List.of(chWed));
        assertEquals("2002年7月3日（周三）傍晚", plannedWed.getTimePoint());
        assertEquals(63, plannedWed.getStoryClock().getElapsedDays());

        // 10. 模拟回放 78 -> 79 -> 80 章累计天数保持 53、54、56 不漂移
        ChapterSummaryEntity ch78 = ChapterSummaryEntity.builder()
                .chapterNo(78).timePoint("2002年6月24日傍晚")
                .storyClock(StoryClock.builder().elapsedDays(53).dayPhase(DayPhase.EVENING)
                        .displayTime("2002年6月24日傍晚").build())
                .build();
        ChapterSummaryEntity ch79 = ChapterSummaryEntity.builder().chapterNo(79).timePoint("次日清晨").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(ch79,
                ChapterPlanItemEntity.builder().chapterNo(79).build(), List.of(ch78));
        assertEquals("2002年6月25日清晨", ch79.getTimePoint());
        assertEquals(54, ch79.getStoryClock().getElapsedDays());

        ChapterSummaryEntity ch80 = ChapterSummaryEntity.builder().chapterNo(80).timePoint("周四傍晚").build();
        ContinuityRhythmPolicy.bindSummaryClockAndMoves(ch80,
                ChapterPlanItemEntity.builder().chapterNo(80).build(), List.of(ch78, ch79));
        assertEquals("2002年6月27日（周四）傍晚", ch80.getTimePoint());
        assertEquals(56, ch80.getStoryClock().getElapsedDays());

        StoryClock replayed = ContinuityRhythmPolicy.latestClock(List.of(ch78, ch79, ch80), 81);
        assertEquals(56, replayed.getElapsedDays());
    }
}
