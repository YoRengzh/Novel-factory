package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef;
import cn.novel.yonren.domain.novel.model.valobj.narrative.NarrativeFrame;
import cn.novel.yonren.domain.novel.model.valobj.narrative.PlanBinding;
import cn.novel.yonren.domain.novel.model.valobj.narrative.RoutePatch;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent;
import cn.novel.yonren.domain.novel.model.valobj.plan.FactReference;
import cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.memory.CharacterStateProjector;
import cn.novel.yonren.types.enums.ChapterType;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlanImpactPolicyTest {

    @Test
    void detectsClosedEventReenactmentAsL2AndCompletedActionRepeatAsL1() {
        ChapterManuscript ms1 = new ChapterManuscript(1, "第1章", "林默当众签批并交付了北仓密钥给周贵。");
        ChapterSummaryEntity s1 = ChapterSummaryEntity.builder()
                .chapterNo(1).title("第1章").summary("林默交付密钥").manuscriptHash(ms1.hash())
                .characterEffects(List.of(new CharacterEffect(
                        "林默", CharacterEffect.Kind.ACTION, "交付北仓密钥",
                        CharacterEffect.State.COMPLETED, "当众交付", "林默当众签批并交付了北仓密钥给周贵。",
                        "正文明确描写", null)))
                .build();
        cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder.bind(s1, ms1, List.of(), false);
        NarrativeFrame f1 = NarrativeFrameBuilder.build(
                NarrativeReplay.through(List.of(), 0), s1, ms1,
                List.of(new StoryEvent("evt-0001", "MAIN", List.of("林默"), "是否交付密钥", "信物",
                        List.of("RESOLVED"), StoryEvent.Origin.CHARACTER_CHOICE, List.of(), List.of())),
                List.of(
                        new EventChange(null, "evt-0001", EventChange.Kind.OPEN, null, 1,
                                List.of(new EvidenceRef(1, ms1.hash(), EvidenceRef.SourceType.MANUSCRIPT,
                                        "ch1", 0, 8, "林默当众签批", "EXPLICIT_NARRATION", null)),
                                null, null, null, null, null, null, null),
                        new EventChange(null, "evt-0001", EventChange.Kind.CLOSE, StoryEvent.Outcome.RESOLVED, 1,
                                List.of(new EvidenceRef(1, ms1.hash(), EvidenceRef.SourceType.MANUSCRIPT,
                                        "ch1", 9, 17, "交付了北仓密钥", "EXPLICIT_NARRATION", null)),
                                null, List.of("密钥已交付"), List.of("conseq-库房开启"), null, null, null, null)),
                List.of(), "narrative-v1");
        s1.setNarrativeFrame(f1);

        var view1 = NarrativeReplay.through(List.of(s1), 1);
        var charSnap = CharacterStateProjector.project(List.of(s1), 2);

        FactReference delivered = new FactReference("ITEM", 1, ms1.hash(), "北仓密钥", "已交付", "林默当众签批并交付了北仓密钥给周贵。");
        SceneCausality causality = new SceneCausality(
                List.of(new SceneCausality.ActorInput("林默", "交付", "阻力", List.of(), List.of())),
                List.of(new SceneCausality.CausalStep("林默", "再次交付北仓密钥", "周贵", "收下", "推进", List.of())),
                null, List.of(delivered));
        ScenePlan scene = new ScenePlan("S1", List.of("林默", "周贵"), "继续交付", "戒备",
                List.of(delivered), "完成交付", "交付场", List.of("evt-0001"), "库房", "午后", causality, null);
        ChapterPlanItemEntity item = ChapterPlanItemEntity.builder()
                .chapterNo(2).title("第2章").goal("交接").chapterType(ChapterType.NORMAL)
                .schemaVersion(2).scenes(List.of(scene))
                .planBinding(new PlanBinding(2, "bh", "stage-1", 1, null, null,
                        List.of("evt-0001"), List.of(new PlanBinding.Dependency(
                                PlanBinding.DependencyKind.REQUIRES_OPEN, "evt-0001", "OPEN", "STAGE")),
                        List.of(), null, "narrative-v1"))
                .build();

        PlanImpactPolicy.ImpactReport report = PlanImpactPolicy.analyze(item, view1, charSnap, Set.of(delivered));

        assertTrue(report.hasHardConflict());
        assertEquals(RoutePatch.Scope.L2, report.maxScope());
        assertTrue(report.findings().stream().anyMatch(f -> "CLOSED_EVENT_REENACTMENT".equals(f.code())));
        assertTrue(report.findings().stream().anyMatch(f -> "COMPLETED_ACTION_REPEAT".equals(f.code())));
        assertFalse(report.suggestedForbiddenActions().isEmpty());
        // 禁止将内部 factId / hash 暴露进建议禁用动作文案
        assertTrue(report.suggestedForbiddenActions().stream()
                .noneMatch(s -> s.contains("fact-1") || s.contains(ms1.hash())));
        assertEquals(List.of("conseq-库房开启"), report.unconsumedConsequences());
    }

    @Test
    void detectsStaleWithdrawnPremiseAsL1AndLegacyWithoutFramesAsNone() {
        ChapterManuscript ms1 = new ChapterManuscript(1, "第1章", "证人答应出席听证会。");
        ChapterSummaryEntity s1 = ChapterSummaryEntity.builder()
                .chapterNo(1).title("第1章").summary("证人承诺出席").manuscriptHash(ms1.hash())
                .characterEffects(List.of(new CharacterEffect(
                        "证人", CharacterEffect.Kind.COMMITMENT, "出席听证会",
                        CharacterEffect.State.ACCEPTED, "答应出席", "证人答应出席听证会。",
                        "正文描写", null)))
                .build();
        cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder.bind(s1, ms1, List.of(), false);
        String priorFactId = s1.getCharacterEffects().get(0).factId();

        ChapterManuscript ms2 = new ChapterManuscript(2, "第2章", "证人正式撤回出席承诺。");
        ChapterSummaryEntity s2 = ChapterSummaryEntity.builder()
                .chapterNo(2).title("第2章").summary("证人撤回承诺").manuscriptHash(ms2.hash())
                .characterEffects(List.of(new CharacterEffect(
                        "证人", CharacterEffect.Kind.COMMITMENT, "出席听证会",
                        CharacterEffect.State.WITHDRAWN, "拒绝出席", "证人正式撤回出席承诺。",
                        "正文描写", priorFactId)))
                .build();
        cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder.bind(s2, ms2, List.of(s1), false);
        var charSnap = CharacterStateProjector.project(List.of(s1, s2), 3);
        var staleRef = new FactReference("CHARACTER", 1, ms1.hash(), "证人出席听证会", "已接受待出席", "旧安排");
        ScenePlan scene = new ScenePlan("S1", List.of("证人", "记者"), "质询证人", "紧张",
                List.of(staleRef), "获得证词", "质询", List.of(), "听证室", "上午");
        ChapterPlanItemEntity item = ChapterPlanItemEntity.builder()
                .chapterNo(3).title("第3章").schemaVersion(2).scenes(List.of(scene)).build();

        PlanImpactPolicy.ImpactReport report = PlanImpactPolicy.analyze(item, NarrativeReplay.through(List.of(), 2), charSnap, Set.of());
        assertTrue(report.hasHardConflict());
        assertEquals(RoutePatch.Scope.L1, report.maxScope());
        assertTrue(report.findings().stream().anyMatch(f -> "STALE_SCENE_PREMISE".equals(f.code())));

        // 旧书无任何帧和人物效果时应返回 NONE，绝不误判失效
        ChapterPlanItemEntity legacyItem = ChapterPlanItemEntity.builder()
                .chapterNo(2).title("第2章").keyEvents(List.of("推进剧情")).build();
        PlanImpactPolicy.ImpactReport legacyReport = PlanImpactPolicy.analyze(
                legacyItem, NarrativeReplay.through(List.of(), 1),
                CharacterStateProjector.project(List.of(), 2), Set.of());
        assertEquals(RoutePatch.Scope.NONE, legacyReport.maxScope());
        assertFalse(legacyReport.hasHardConflict());
    }

    @Test
    void dormantEventBlocksRequiresOpenPremiseWhileAllowingOmittedOrWakePlan() {
        ChapterManuscript ms1 = new ChapterManuscript(1, "第1章", "议会立案表决码头扩建案。");
        ChapterSummaryEntity s1 = ChapterSummaryEntity.builder().chapterNo(1).title("第1章").manuscriptHash(ms1.hash()).build();
        s1.setNarrativeFrame(NarrativeFrameBuilder.build(
                NarrativeReplay.through(List.of(), 0), s1, ms1,
                List.of(new StoryEvent("evt-vote", "MAIN", List.of("林默"), "码头扩建案是否通过表决", null,
                        List.of(), StoryEvent.Origin.CHARACTER_CHOICE, List.of(), List.of())),
                List.of(new EventChange(null, "evt-vote", EventChange.Kind.OPEN, null, 1,
                        List.of(new EvidenceRef(1, ms1.hash(), EvidenceRef.SourceType.MANUSCRIPT, "ch1",
                                0, ms1.content().length(), ms1.content(), "EXPLICIT_NARRATION", null)),
                        null, null, null, null, null, null, null)),
                List.of(), "narrative-v1"));

        ChapterManuscript ms2Defer = new ChapterManuscript(2, "第2章", "议会延期表决，等待听证重启。");
        ChapterSummaryEntity s2Defer = ChapterSummaryEntity.builder().chapterNo(2).title("第2章").manuscriptHash(ms2Defer.hash()).build();
        s2Defer.setNarrativeFrame(NarrativeFrameBuilder.build(
                NarrativeReplay.through(List.of(s1), 1), s2Defer, ms2Defer, List.of(),
                List.of(new EventChange(null, "evt-vote", EventChange.Kind.DEFER, null, 2,
                        List.of(new EvidenceRef(2, ms2Defer.hash(), EvidenceRef.SourceType.MANUSCRIPT, "ch2",
                                0, ms2Defer.content().length(), ms2Defer.content(), "EXPLICIT_NARRATION", null)),
                        null, null, null, "听证重启", 4, null, null)),
                List.of(), "narrative-v1"));

        var openView = NarrativeReplay.through(List.of(s1), 1);
        var dormantView = NarrativeReplay.through(List.of(s1, s2Defer), 2);
        assertTrue(dormantView.isDormant("evt-vote"));

        ScenePlan voteScene = new ScenePlan("S1", List.of("林默", "代表"), "继续推进表决", "反对派拖延",
                List.of(), "完成表决", "表决场", List.of(), "议事厅", "上午");
        ChapterPlanItemEntity requiresOpenPlan = ChapterPlanItemEntity.builder()
                .chapterNo(3).title("第3章").schemaVersion(2).scenes(List.of(voteScene))
                .planBinding(new PlanBinding(3, "bh", "stage-1", 1, null, null,
                        List.of("evt-vote"),
                        List.of(new PlanBinding.Dependency(PlanBinding.DependencyKind.REQUIRES_OPEN, "evt-vote", "OPEN", "CHAPTER")),
                        List.of(), null, "narrative-v1"))
                .build();
        ChapterPlanItemEntity omittedPremisePlan = ChapterPlanItemEntity.builder()
                .chapterNo(3).title("第3章").schemaVersion(2).scenes(List.of(voteScene)).build();
        ChapterPlanItemEntity wakePlan = ChapterPlanItemEntity.builder()
                .chapterNo(3).title("第3章").schemaVersion(2).scenes(List.of(voteScene))
                .planBinding(new PlanBinding(3, "bh", "stage-1", 1, null, null,
                        List.of("evt-vote"),
                        List.of(new PlanBinding.Dependency(PlanBinding.DependencyKind.SOFT_MOTIVE, "evt-vote", "WAKE", "CHAPTER")),
                        List.of(), null, "narrative-v1"))
                .build();

        var emptySnap = CharacterStateProjector.project(List.of(), 3);
        // OPEN 状态下 REQUIRES_OPEN 放行
        assertFalse(PlanImpactPolicy.analyze(requiresOpenPlan, openView, emptySnap, Set.of()).hasHardConflict());
        // DORMANT 状态下 REQUIRES_OPEN 必须识别 L2 硬冲突
        var dormantReport = PlanImpactPolicy.analyze(requiresOpenPlan, dormantView, emptySnap, Set.of());
        assertTrue(dormantReport.hasHardConflict(), "休眠事件不得放行要求进行中(REQUIRES_OPEN)的旧计划");
        assertEquals(RoutePatch.Scope.L2, dormantReport.maxScope());
        assertTrue(dormantReport.findings().stream().anyMatch(f -> "DORMANT_EVENT_PREMISE_PAUSED".equals(f.code())));
        // DORMANT 状态下省略前提或明确标记 WAKE 放行
        assertFalse(PlanImpactPolicy.analyze(omittedPremisePlan, dormantView, emptySnap, Set.of()).hasHardConflict());
        assertFalse(PlanImpactPolicy.analyze(wakePlan, dormantView, emptySnap, Set.of()).hasHardConflict());
    }
}
