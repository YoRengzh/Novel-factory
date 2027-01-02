package cn.novel.yonren.domain.novel.service.armory.miniarc;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import cn.novel.yonren.domain.novel.service.armory.memory.OutlineSegmentParser;
import static cn.novel.yonren.domain.novel.service.armory.miniarc.StageProgressTracker.*;

class StageProgressPromptTest {
    private final String raw = "1-10章（2002年—2004年｜小学）：村口相遇；修理车子；借书回家；归还雨伞；结伴赶集。";
    private final OutlineSegmentParser.Outline outline = OutlineSegmentParser.parse(raw);
    private StageSnapshot snap() {
        var states = List.of(
                new GoalState("G1","1-10","村口相遇",STATUS_COMPLETED,2,"相遇",true),
                new GoalState("G2","1-10","修理车子",STATUS_IN_PROGRESS,3,"修理",true),
                new GoalState("G3","1-10","借书回家",STATUS_SKIPPED,4,"改天",true),
                new GoalState("G4","1-10","归还雨伞",STATUS_PENDING,null,null,false),
                new GoalState("G5","1-10","结伴赶集",STATUS_PENDING,null,null,false));
        return new StageSnapshot(outline.segmentFor(7),"1-10",states,false,0,true,false,null,null,true);
    }
    @Test void coveredDoesNotRemoveAnchorsOrChangeSummary() {
        var s = snap();
        var text = renderForPlanPrompt(s,9,raw);
        assertFalse(text.contains("尚未核实目标"));
        for (String a : List.of("村口相遇（第2章）","修理车子（第3章）","借书回家（第4章）","仅按章号定位","节奏提醒")) {
            assertTrue(text.contains(a), text);
        }
        var p = pendingGoals(outline,null,s,9);
        assertEquals(List.of("G2","G3","G4","G5"),p.stream().map(IndexedGoal::id).toList());
        String summary = renderForSummaryPrompt(p,true);
        assertTrue(summary.contains("[G4] 归还雨伞") && summary.contains("[G5] 结伴赶集"));
    }
    @Test void missingOrPartialSourceKeepsLine() {
        for (String source : Arrays.asList(null,"","归还雨伞")) {
            assertTrue(renderForPlanPrompt(snap(),9,source).contains("归还雨伞；结伴赶集"));
        }
    }
    @Test void pastProgressIsNotPresentedAsCurrentWorkOrCompletion() {
        var s = snap();
        String text = renderForPlanPrompt(s,9,raw);
        assertTrue(text.contains("曾标为进行中（未确认完成）：修理车子（第3章）"), text);
        assertFalse(text.contains("正在推进目标"));
        assertTrue(text.contains("已完成关键事件：村口相遇（第2章）"));
        assertTrue(text.contains("已跳过，未确认完成：借书回家（第4章）"));
        assertTrue(renderForSummaryPrompt(pendingGoals(outline,null,s,9),true).contains("[G2] 修理车子"));
    }
    @Test void stallDoesNotReferToRemovedList() {
        var v = snap();
        var s = new StageSnapshot(v.activeSegment(),v.stageKey(),v.goals(),false,0,true,true,null,null,true);
        var text = renderForPlanPrompt(s,10,raw);
        assertTrue(text.contains("防滞留提示"));
        assertFalse(text.contains("以上待核事件"));
        assertFalse(text.contains("尚未核实目标"));
    }
    @Test void emptyHistoryAndSingleGoalStaySilent() {
        assertEquals("",renderForPlanPrompt(null,1,raw));
        var v = snap();
        var s = new StageSnapshot(v.activeSegment(),v.stageKey(),v.goals().subList(3,4),false,0,false,false,null,null,true);
        assertEquals("",renderForPlanPrompt(s,3,raw));
    }
}
