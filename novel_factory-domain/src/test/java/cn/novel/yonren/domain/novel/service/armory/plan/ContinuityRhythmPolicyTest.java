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
}
