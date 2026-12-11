package cn.novel.yonren.domain.novel.service.armory.quality;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity.SettlementDecision;
import cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult;
import cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult.Decision;
import cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult.Status;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowPriorityService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity.DECISION_DONE;
import static cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity.DECISION_PARKED;
import static cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity.DECISION_VOID;
import static cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult.CURRENT_VERSION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ForeshadowReplayTest {
    private static final String CONTENT = "旧案卷宗的借阅名单";
    private final ChapterMemoryService memory = new ChapterMemoryService(new ForeshadowPriorityService());

    @Test
    void rawClosuresCannotReviveEmptyRejectedOrStaleVersionedResult() {
        var a = plant(1, "F1-1");
        var b = plant(2, "F2-1");
        var empty = versioned(3, List.of("F1-1", "F2-1"), List.of());
        var rejected = versioned(4, List.of("F2-1"), List.of(decision("F2-1", null, null, Status.REJECTED)));
        var stale = versioned(5, List.of("F2-1"), List.of(decision("F2-1", null, null, Status.CONFIRMED)));
        stale.setManuscriptHash("edited");
        var unknown = versioned(6, List.of("F2-1"), List.of());
        unknown.setForeshadowResult(new ForeshadowChapterResult(CURRENT_VERSION + 1, "manuscript", List.of(),
                List.of(decision("F2-1", null, null, Status.CONFIRMED))));
        var confirmed = versioned(7, List.of("F2-1"), List.of(decision("[f1-1]", null, null, Status.CONFIRMED)));
        var history = List.of(confirmed, stale, empty, unknown, rejected, b, a);

        assertEquals(List.of("[F2-1] " + CONTENT), memory.buildForeshadowContextListWithIds(history, 10));
        assertEquals(List.of(new ForeshadowSpanPolicy.Span(1, 7, CONTENT)), ForeshadowSpanPolicy.spans(history));
        assertEquals(1, ForeshadowLedgerPressurePolicy.pendingCount(history, List.of()));
        assertEquals(1, ForeshadowSpanPolicy.pending(history, 7).size());
    }

    @Test
    void versionedFreeSeedDoesNotNeedAnApprovedScheduleButMustHaveEvidence() {
        var free = plant(1, "F1-1");
        var seed = free.getForeshadowSeeds().get(0);
        seed.setScheduleId("S1-1");
        seed.setScheduledPayoffChapter(3);
        var rejected = new Decision(CONTENT, "F1-1", "S1-1", 1, null,
                Status.REJECTED, ForeshadowChapterResult.Source.MODEL, null, null);
        free.setManuscriptHash("manuscript");
        free.setForeshadowResult(new ForeshadowChapterResult(CURRENT_VERSION, "manuscript", List.of(rejected), List.of()));
        var line = ForeshadowReplay.replay(List.of(free)).find("F1-1", null, null);
        assertTrue(line.open());
        assertNull(line.planting().scheduledPayoffChapter());
        assertNull(line.planting().scheduleId());

        seed.setExcerpt(null);
        assertTrue(ForeshadowReplay.replay(List.of(free)).lines().isEmpty());
    }

    @Test
    void legacyCompoundReferenceIsExactAndUniqueWithinPlantChapter() {
        var first = plant(1, null);
        var second = plant(2, null);
        var wrongOriginal = versioned(3, List.of(CONTENT),
                List.of(decision(null, 1, "「" + CONTENT + "」", Status.CONFIRMED)));
        var exactFirst = versioned(4, List.of(CONTENT), List.of(decision(null, 1, CONTENT, Status.CONFIRMED)));
        var history = List.of(first, second, wrongOriginal, exactFirst);

        assertEquals(List.of(new ForeshadowSpanPolicy.Span(1, 4, CONTENT)), ForeshadowSpanPolicy.spans(history));
        assertEquals(List.of(2), memory.buildPendingForeshadowDetailed(history).stream()
                .map(ChapterMemoryService.PendingForeshadow::chapterNo).toList());
        assertEquals(2, memory.buildPendingForeshadowDetailed(List.of(first, plant(1, null), exactFirst)).size(),
                "连章号和原文也冲突时不许选中第一条");
    }

    @Test
    void legacyPhaseAliasCannotAlsoCloseAnotherSameNamedLine() {
        var first = plant(1, null);
        var second = plant(2, null);
        var end = ChapterSummaryEntity.builder().chapterNo(6).foreshadowingResolved(List.of(CONTENT)).build();
        var decisions = List.of(settlement(DECISION_DONE, null, 1, 4));
        var phases = List.of(ForeshadowSettlementEntity.builder().stageEndChapter(6).decisions(decisions).build());
        var history = List.of(first, second, end);

        ForeshadowReplay.restoreClosures(history, List.of(), phases);

        assertEquals(decisions, end.getForeshadowClosures());
        assertEquals(List.of(CONTENT), end.getForeshadowingResolved(), "只更新章末镜像");
        assertEquals(List.of(new ForeshadowSpanPolicy.Span(1, 4, CONTENT)), ForeshadowSpanPolicy.spans(history));
        assertEquals(List.of(2), memory.buildPendingForeshadowDetailed(history).stream()
                .map(ChapterMemoryService.PendingForeshadow::chapterNo).toList());
    }

    @Test
    void restoresLegacyPaidOnlyWhenActualCoordinatesAndFAlignUniquely() {
        var first = plant(1, "F1-1");
        var second = plant(2, "F2-1");
        var payoff = ChapterSummaryEntity.builder().chapterNo(5).build();
        var history = List.of(first, second, payoff);
        var paid = ForeshadowScheduleEntity.ScheduleItem.builder().scheduleId("S1-1").intent("不同措辞")
                .foreshadowId("[f1-1]").plantChapter(2).payoffChapter(7)
                .actualPlantChapter(1).actualPayoffChapter(5).status(ForeshadowScheduleEntity.STATUS_PAID).build();
        var schedules = List.of(ForeshadowScheduleEntity.builder().items(List.of(paid)).build());

        ForeshadowReplay.restoreClosures(history, schedules, List.of());
        ForeshadowReplay.restoreClosures(history, schedules, List.of());
        assertEquals(1, payoff.getForeshadowClosures().size(), "重复恢复不累加");
        assertEquals(List.of(new ForeshadowSpanPolicy.Span(1, 5, CONTENT)), ForeshadowSpanPolicy.spans(history));
        assertEquals(List.of("[F2-1] " + CONTENT), memory.buildForeshadowContextListWithIds(history, 10));
        assertEquals(1, ForeshadowSpanPolicy.analyze(ForeshadowReplay.replay(history, List.of()), 5).spans().size());
        assertEquals(ForeshadowScheduleEntity.STATUS_PAID, paid.getStatus(), "仅修改摘要镜像");

        paid.setActualPlantChapter(2);
        ForeshadowReplay.restoreClosures(history, schedules, List.of());
        assertNull(payoff.getForeshadowClosures());
        paid.setActualPlantChapter(1);
        var duplicate = plant(1, "F1-1");
        ForeshadowReplay.restoreClosures(List.of(first, duplicate, payoff), schedules, List.of());
        assertNull(payoff.getForeshadowClosures());

        payoff.setManuscriptHash("manuscript");
        payoff.setForeshadowResult(new ForeshadowChapterResult(CURRENT_VERSION, "manuscript", List.of(),
                List.of(decision("F1-1", null, null, Status.REJECTED))));
        ForeshadowReplay.restoreClosures(history, schedules, List.of());
        assertNull(payoff.getForeshadowClosures(), "有版本的否决不能由旧排期复活");
    }

    @Test
    void stageFilesOverrideStaleMirrorsAndLegacyPaid() {
        var a = plant(1, "F1-1");
        var b = plant(2, "F2-1");
        var oldPayoff = ChapterSummaryEntity.builder().chapterNo(3).build();
        var end = ChapterSummaryEntity.builder().chapterNo(4)
                .foreshadowClosures(List.of(settlement(DECISION_VOID, "F2-1", 2, null))).build();
        var history = List.of(a, b, oldPayoff, end);
        var paid = ForeshadowScheduleEntity.ScheduleItem.builder().foreshadowId("F1-1")
                .actualPlantChapter(1).actualPayoffChapter(3).status(ForeshadowScheduleEntity.STATUS_PAID).build();
        var phase = ForeshadowSettlementEntity.builder().stageEndChapter(4)
                .decisions(List.of(settlement(DECISION_VOID, "F1-1", 1, null))).build();

        ForeshadowReplay.restoreClosures(history,
                List.of(ForeshadowScheduleEntity.builder().items(List.of(paid)).build()), List.of(phase));

        assertNull(oldPayoff.getForeshadowClosures(), "阶段文件已决定 VOID，不再补旧 PAID");
        assertEquals(phase.getDecisions(), end.getForeshadowClosures());
        assertEquals(List.of("[F2-1] " + CONTENT), memory.buildForeshadowContextListWithIds(history, 10));
        assertTrue(ForeshadowSpanPolicy.spans(history).isEmpty());
    }

    @Test
    void mergesMultipleSettlementsOnSameChapterByIdAndLegacyKeyWithoutRevivingPriorVoids() {
        var f1 = plant(1, "F1-1");
        var seed2 = new ChapterSummaryEntity.SeedEntry("北仓密匙去向", "她把铜钥匙藏进衣领。", 4);
        seed2.setForeshadowId("F2-1");
        seed2.setResolvable(true);
        var f2 = ChapterSummaryEntity.builder().chapterNo(2).foreshadowingNew(List.of("北仓密匙去向"))
                .foreshadowSeeds(List.of(seed2)).build();
        var legacyA = ChapterSummaryEntity.builder().chapterNo(3).foreshadowingNew(List.of("旧线甲")).build();
        var legacyB = ChapterSummaryEntity.builder().chapterNo(3).foreshadowingNew(List.of("旧线乙")).build();
        var end = ChapterSummaryEntity.builder().chapterNo(5).build();
        var history = List.of(f1, f2, legacyA, legacyB, end);

        var s1 = ForeshadowSettlementEntity.builder().stageNo(1).stageEndChapter(5)
                .decisions(List.of(
                        settlement(DECISION_VOID, "F1-1", 1, null),
                        SettlementDecision.builder().decision(DECISION_VOID).chapterNo(3).content("旧线甲").build()))
                .build();
        var s2 = ForeshadowSettlementEntity.builder().stageNo(2).stageEndChapter(5)
                .decisions(List.of(
                        SettlementDecision.builder().decision(DECISION_DONE).foreshadowId("F2-1")
                                .chapterNo(2).content("北仓密匙去向").actualPayoffChapter(4).build(),
                        SettlementDecision.builder().decision(DECISION_PARKED).chapterNo(3).content("旧线乙").build()))
                .build();

        var projection = ForeshadowReplay.replay(history, List.of(s1, s2));
        assertEquals(ForeshadowReplay.State.VOID, projection.find("F1-1", 1, CONTENT).state(),
                "第二份同章结算仅涉及 F2-1 时不得复活第一份的 F1-1 VOID");
        assertEquals(ForeshadowReplay.State.DONE, projection.find("F2-1", 2, "北仓密匙去向").state());
        assertEquals(ForeshadowReplay.State.VOID, projection.find(null, 3, "旧线甲").state());
        assertEquals(ForeshadowReplay.State.PARKED, projection.find(null, 3, "旧线乙").state());

        ForeshadowReplay.mirrorStageClosure(history, s1);
        ForeshadowReplay.mirrorStageClosure(history, s2);
        assertEquals(4, end.getForeshadowClosures().size(), "mirrorStageClosure 同章连续调用应按 key 逐条合并保留 4 条结案");
    }

    private static ChapterSummaryEntity plant(int no, String id) {
        var seed = new ChapterSummaryEntity.SeedEntry(CONTENT, "他翻开借阅簿。", 3);
        seed.setForeshadowId(id);
        seed.setResolvable(true);
        return ChapterSummaryEntity.builder().chapterNo(no).foreshadowingNew(List.of(CONTENT))
                .foreshadowSeeds(List.of(seed)).build();
    }

    private static ChapterSummaryEntity versioned(int no, List<String> raw, List<Decision> resolutions) {
        return ChapterSummaryEntity.builder().chapterNo(no).manuscriptHash("manuscript").foreshadowingResolved(raw)
                .foreshadowResult(new ForeshadowChapterResult(CURRENT_VERSION, "manuscript", List.of(), resolutions)).build();
    }

    private static Decision decision(String id, Integer plant, String content, Status status) {
        return new Decision("正文回收", id, null, plant, content, status,
                ForeshadowChapterResult.Source.LOCAL, "他归还了卷宗。", null);
    }

    private static SettlementDecision settlement(String status, String id, int plant, Integer payoff) {
        return SettlementDecision.builder().decision(status).foreshadowId(id).chapterNo(plant).content(CONTENT)
                .actualPayoffChapter(payoff).build();
    }
}
