package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcFactChange;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcStart;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.BibleFact;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 旧格式小幕存档只读兼容断言（幕首快照重置与计划偏移时钟仅用于读取旧格式记录）。 */
class LegacyMiniArcCompatibilityTest {

    @Test
    void legacyDynamicBibleRebuildsFromLastArcStartSnapshot() {
        ArcStart first = ArcStart.builder().goal("卖旧货").estimatedSpan(3)
                .bible(List.of(new BibleFact("存款", "ASSET", "3500", 1, null, "AUTHOR"),
                        new BibleFact("约定-周四交货", "AGREEMENT", "周四上午交货", 1, null, "MODEL")))
                .build();
        ChapterSummaryEntity ch1 = ChapterSummaryEntity.builder().chapterNo(1).summary("第一章").arcStart(first).build();
        ChapterSummaryEntity ch2 = ChapterSummaryEntity.builder().chapterNo(2).summary("第二章")
                .factChanges(List.of(new ArcFactChange("存款", "ASSET", "1500", "SET", "花掉两千", 2),
                        new ArcFactChange("约定-周四交货", "AGREEMENT", null, "END", "交货完成", 2))).build();
        ChapterSummaryEntity ch3 = ChapterSummaryEntity.builder().chapterNo(3).summary("第三章")
                .arcOutcome("货物卖完拿到钱").arcOutcomeEvidence("货物全卖完了").build();
        List<ChapterSummaryEntity> history = List.of(ch1, ch2, ch3);

        var view = DynamicBible.view(history, 4);
        assertTrue(view.hasArc());
        assertTrue(view.closed());
        assertEquals("1500", view.facts().stream().filter(f -> "存款".equals(f.getKey())).findFirst().orElseThrow().getValue());

        var nextArc = ArcStart.builder().goal("下一幕").estimatedSpan(3)
                .bible(List.of(new BibleFact("存款", "ASSET", "1500", 2, null, "MODEL"))).build();
        List<ChapterSummaryEntity> extended = new java.util.ArrayList<>(history);
        extended.add(ChapterSummaryEntity.builder().chapterNo(4).summary("第四章").arcStart(nextArc).build());
        var nextView = DynamicBible.view(extended, 5);
        assertEquals(4, nextView.startChapter());
        assertEquals(1, nextView.facts().size());
        assertFalse(nextView.closed());

        // 新流程重放在没有新式 arcReview 时以最后旧视图作为内存起点
        var replayed = DynamicBible.replayFactMap(extended, 5);
        assertEquals(1, replayed.size());
        assertEquals("存款", replayed.values().iterator().next().getKey());
    }

    @Test
    void legacyPlanContinuityOffsetsDriveClockWhenStructuredOffsetsProvided() {
        var date = StoryDate.ofStrict(2002, 6, 26);
        var prev = StoryClock.builder().elapsedDays(56).displayTime("2002年6月26日").build();
        var c = ChapterContinuity.builder().startOffsetDays(3).spanDays(1).displayTime("2002年6月25日").build();
        var clock = MiniArcClock.resolve(prev, date, c, null);
        assertEquals(60, clock.end().getElapsedDays());
        assertTrue(clock.end().getDisplayTime().startsWith("2002年6月30日"));
        assertEquals(clock, MiniArcClock.applyEvidence(prev, date, clock, "2002年6月27日"));
    }

    @Test
    void legacyInitialAndArcViewWithAuthoringRemainReadable() {
        ArcStart arc = ArcStart.builder().goal("卖货").estimatedSpan(2)
                .bible(List.of(new BibleFact("存款", "ASSET", "3500", 1, null, "MODEL"))).build();
        var s1 = ChapterSummaryEntity.builder().chapterNo(1).arcStart(arc).build();
        var view = DynamicBible.view(List.of(s1), 2);
        assertTrue(view.hasArc());
        assertTrue(DynamicBible.render(view.facts(), 300).contains("3500"));
    }
}
