package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EventLifecyclePolicyTest {

    private static final String HASH_CH1 = "h-ch1";
    private static final String HASH_CH2 = "h-ch2";

    @Test
    void openAdvanceDeferWakeCloseAndCorrectTransitions() {
        Map<String, EventLifecyclePolicy.EventState> states = new HashMap<>();
        Map<String, String> aliases = new HashMap<>();
        Set<String> seen = new HashSet<>();

        EvidenceRef openEv = new EvidenceRef(1, HASH_CH1, EvidenceRef.SourceType.MANUSCRIPT,
                "ch1", 10, 20, "队长接过了通知单", "EXPLICIT_NARRATION", null);
        assertTrue(EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("chg-1", "evt-0001", EventChange.Kind.OPEN, null, 1,
                        List.of(openEv), null, null, null, null, null, null, null),
                HASH_CH1).applied());
        assertEquals(StoryEvent.Status.OPEN, states.get("evt-0001").status());

        // 停滞触达累计但不自动关闭
        assertTrue(EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("chg-2", "evt-0001", EventChange.Kind.TOUCH_NO_PROGRESS, null, 2,
                        List.of(), null, null, null, null, null, null, null),
                HASH_CH2).applied());
        assertTrue(EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("chg-3", "evt-0001", EventChange.Kind.TOUCH_NO_PROGRESS, null, 3,
                        List.of(), null, null, null, null, null, null, null),
                HASH_CH2).applied());
        assertEquals(StoryEvent.Status.OPEN, states.get("evt-0001").status());
        assertTrue(EventLifecyclePolicy.needsStallReview(states.get("evt-0001"), 2));

        // 暂放后唤醒重置停滞计数
        assertTrue(EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("chg-4", "evt-0001", EventChange.Kind.DEFER, null, 3,
                        List.of(), null, null, null, "收到正式批复", 6, null, null),
                HASH_CH2).applied());
        assertEquals(StoryEvent.Status.DORMANT, states.get("evt-0001").status());
        assertFalse(EventLifecyclePolicy.needsDormantRecheck(states.get("evt-0001"), 5));
        assertTrue(EventLifecyclePolicy.needsDormantRecheck(states.get("evt-0001"), 6));

        assertTrue(EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("chg-5", "evt-0001", EventChange.Kind.WAKE, null, 6,
                        List.of(), null, null, null, null, null, null, null),
                HASH_CH2).applied());
        assertEquals(StoryEvent.Status.OPEN, states.get("evt-0001").status());
        assertEquals(0, states.get("evt-0001").stalledTouches());

        // 带有效正文证据关闭，保留未消费后果
        assertTrue(EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("chg-6", "evt-0001", EventChange.Kind.CLOSE, StoryEvent.Outcome.RESOLVED, 7,
                        List.of(openEv), null, List.of("队长退出"), List.of("conseq-替补待定"),
                        null, null, null, null),
                HASH_CH1).applied());
        assertEquals(StoryEvent.Status.CLOSED, states.get("evt-0001").status());
        assertEquals(StoryEvent.Outcome.RESOLVED, states.get("evt-0001").outcome());
        assertEquals(List.of("conseq-替补待定"), states.get("evt-0001").activeConsequences());

        // 同 ID 重试与再次 CLOSE 保持严格幂等
        assertTrue(EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("chg-6", "evt-0001", EventChange.Kind.CLOSE, StoryEvent.Outcome.RESOLVED, 7,
                        List.of(openEv), null, null, null, null, null, null, null),
                HASH_CH1).duplicateIgnored());
        assertTrue(EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("chg-6b", "evt-0001", EventChange.Kind.CLOSE, StoryEvent.Outcome.FAILED, 7,
                        List.of(openEv), null, null, null, null, null, null, null),
                HASH_CH1).duplicateIgnored());
        assertEquals(StoryEvent.Outcome.RESOLVED, states.get("evt-0001").outcome());

        // 仅允许携带 AUTHOR_CORRECTION 更正重开
        assertTrue(EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("chg-7-bad", "evt-0001", EventChange.Kind.CORRECT, null, 8,
                        List.of(openEv), null, null, null, null, null, null, null),
                HASH_CH1).rejected());
        EvidenceRef correction = new EvidenceRef(7, null, EvidenceRef.SourceType.AUTHOR_CORRECTION,
                "author-corr-1", null, null, "实际未签字", null, null);
        assertTrue(EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("chg-7", "evt-0001", EventChange.Kind.CORRECT, null, 8,
                        List.of(correction), null, null, null, null, null, null, null),
                HASH_CH1).applied());
        assertEquals(StoryEvent.Status.OPEN, states.get("evt-0001").status());
        assertNull(states.get("evt-0001").outcome());
    }

    @Test
    void rejectsRetireOnOpenedEventAndHypotheticalClose() {
        Map<String, EventLifecyclePolicy.EventState> states = new HashMap<>();
        Map<String, String> aliases = new HashMap<>();
        Set<String> seen = new HashSet<>();

        EvidenceRef realEv = new EvidenceRef(1, HASH_CH1, EvidenceRef.SourceType.MANUSCRIPT,
                "ch1", 0, 8, "正式签署通知", "EXPLICIT_NARRATION", null);
        assertTrue(EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("chg-open", "evt-0002", EventChange.Kind.OPEN, null, 1,
                        List.of(realEv), null, null, null, null, null, null, null),
                HASH_CH1).applied());

        // 禁止撤销已启动事件
        assertTrue(EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("chg-retire", "evt-0002", EventChange.Kind.RETIRE, null, 2,
                        List.of(), null, null, null, null, null, null, null),
                HASH_CH2).rejected());

        // 角色主观假设/转述证据不得关闭世界事件，且哈希不匹配也拒收
        EvidenceRef hypothetical = new EvidenceRef(2, HASH_CH2, EvidenceRef.SourceType.CHARACTER_EFFECT,
                "eff-1", 5, 12, "我猜他放弃了", "HYPOTHETICAL", null);
        assertTrue(EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("chg-close-hypo", "evt-0002", EventChange.Kind.CLOSE, StoryEvent.Outcome.ABANDONED, 2,
                        List.of(hypothetical), null, null, null, null, null, null, null),
                HASH_CH2).rejected());
        EvidenceRef wrongHash = new EvidenceRef(2, "other-branch-hash", EvidenceRef.SourceType.MANUSCRIPT,
                "ch2", 5, 12, "他放弃了", "EXPLICIT_NARRATION", null);
        assertTrue(EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("chg-close-wrong", "evt-0002", EventChange.Kind.CLOSE, StoryEvent.Outcome.ABANDONED, 2,
                        List.of(wrongHash), null, null, null, null, null, null, null),
                HASH_CH2).rejected());
        assertEquals(StoryEvent.Status.OPEN, states.get("evt-0002").status());
    }

    @Test
    void ordersSameChapterChangesByUtf16OffsetAndIsolatesAmbiguousConflicts() {
        // 乱序传入 OPEN(offset=40) 与 CLOSE(offset=120)：应按原文偏移排成 OPEN → CLOSE
        EvidenceRef openEv = new EvidenceRef(3, HASH_CH1, EvidenceRef.SourceType.MANUSCRIPT,
                "ch3", 40, 50, "承诺出席", "DIRECT_STATEMENT", null);
        EvidenceRef closeEv = new EvidenceRef(3, HASH_CH1, EvidenceRef.SourceType.MANUSCRIPT,
                "ch3", 120, 132, "当众撤回承诺", "EXPLICIT_NARRATION", null);
        EventChange closeFirstInList = new EventChange("c-close", "evt-0003", EventChange.Kind.CLOSE,
                StoryEvent.Outcome.ABANDONED, 3, List.of(closeEv), null, null, null, null, null, null, null);
        EventChange openSecondInList = new EventChange("c-open", "evt-0003", EventChange.Kind.OPEN,
                null, 3, List.of(openEv), null, null, null, null, null, null, null);

        var ordered = EventLifecyclePolicy.orderChapterChanges(List.of(closeFirstInList, openSecondInList));
        assertTrue(ordered.ambiguities().isEmpty());
        assertEquals(List.of(openSecondInList, closeFirstInList), ordered.ordered());

        // 缺少偏移且操作互斥时不得盲取最后一项，应进入歧义待核
        EventChange noOffsetClose = new EventChange("c-no-1", "evt-0004", EventChange.Kind.CLOSE,
                StoryEvent.Outcome.RESOLVED, 3, List.of(), null, null, null, null, null, null, null);
        EventChange noOffsetAdvance = new EventChange("c-no-2", "evt-0004", EventChange.Kind.ADVANCE,
                null, 3, List.of(), null, null, null, null, null, null, null);
        var ambiguous = EventLifecyclePolicy.orderChapterChanges(List.of(noOffsetClose, noOffsetAdvance));
        assertTrue(ambiguous.ordered().isEmpty());
        assertEquals(1, ambiguous.ambiguities().size());
    }

    @Test
    void mergePreventsCyclesAndTransfersConsequences() {
        Map<String, EventLifecyclePolicy.EventState> states = new HashMap<>();
        Map<String, String> aliases = new HashMap<>();
        Set<String> seen = new HashSet<>();

        EvidenceRef ev = new EvidenceRef(1, HASH_CH1, EvidenceRef.SourceType.MANUSCRIPT,
                "ch1", 0, 6, "达成协议", "EXPLICIT_NARRATION", null);
        EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("m-1", "evt-0001", EventChange.Kind.OPEN, null, 1, List.of(ev),
                        null, null, null, null, null, null, null), HASH_CH1);
        EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("m-2", "evt-0002", EventChange.Kind.OPEN, null, 1, List.of(ev),
                        null, null, null, null, null, null, null), HASH_CH1);
        // 先合并 evt-0002 → evt-0001
        assertTrue(EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("m-3", "evt-0002", EventChange.Kind.MERGE, null, 2, List.of(),
                        null, null, null, null, null, "evt-0001", null), HASH_CH2).applied());
        assertEquals("evt-0001", EventLifecyclePolicy.resolveCanonicalId("evt-0002", aliases));
        assertEquals(StoryEvent.Status.RETIRED, states.get("evt-0002").status());
        // 禁止反过来再将 evt-0001 合并进 evt-0002 制造环路
        assertTrue(EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("m-4", "evt-0001", EventChange.Kind.MERGE, null, 2, List.of(),
                        null, null, null, null, null, "evt-0002", null), HASH_CH2).rejected());

        // 已关闭事件匹配重演计划应建议 REPLAN
        EventLifecyclePolicy.applyChange(states, aliases, seen,
                new EventChange("m-5", "evt-0001", EventChange.Kind.CLOSE, StoryEvent.Outcome.RESOLVED, 2, List.of(ev),
                        null, null, List.of("conseq-1"), null, null, null, null), HASH_CH1);
        assertEquals(StoryEvent.Action.REPLAN,
                EventLifecyclePolicy.recommendAction(states.get("evt-0001"), true, true));
        assertEquals(StoryEvent.Action.FOLLOW_CONSEQUENCE,
                EventLifecyclePolicy.recommendAction(states.get("evt-0001"), true, false));
        assertNotNull(NarrativeHashSupport.allocateEventId("prefix", 1, 2, 0));
    }
}
