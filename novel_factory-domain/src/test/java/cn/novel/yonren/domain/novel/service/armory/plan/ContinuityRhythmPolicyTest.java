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
}
