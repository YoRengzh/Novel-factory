package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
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
import cn.novel.yonren.domain.novel.service.armory.plan.ScenePlanPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.DeliveryReviewPolicy;
import cn.novel.yonren.domain.novel.service.armory.rebase.ChapterRebaseService;
import cn.novel.yonren.types.enums.ChapterType;
import com.alibaba.fastjson2.JSON;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class EffectivePlanServiceTest {

    @Test
    void planBindingNullPreservesLegacyPlanHash_andRoundTripsInFastjson2AndJackson() throws Exception {
        ChapterPlanItemEntity legacy = new ChapterPlanItemEntity(
                2, "旧第2章", "推进", List.of("林默"), List.of("事件一"),
                List.of(), "悬念", "当晚", ChapterType.NORMAL, "一格", "主线推进",
                null, null, null);
        String oldHash = DeliveryReviewPolicy.contract(legacy).planHash();
        assertNull(legacy.getPlanBinding());

        PlanBinding binding = new PlanBinding(
                2, oldHash, "stage-1", 2, "vh-1", "ch-1",
                List.of("evt-0001"),
                List.of(new PlanBinding.Dependency(PlanBinding.DependencyKind.REQUIRES_OPEN, "evt-0001", "OPEN", "STAGE")),
                List.of("lock-1"), "P2-L1", "narrative-v1");
        ChapterPlanItemEntity withBinding = new ChapterPlanItemEntity(
                2, "旧第2章", "推进", List.of("林默"), List.of("事件一"),
                List.of(), "悬念", "当晚", ChapterType.NORMAL, "一格", "主线推进",
                null, null, null, null, binding);
        String fj = JSON.toJSONString(withBinding);
        ChapterPlanItemEntity fjParsed = JSON.parseObject(fj, ChapterPlanItemEntity.class);
        assertEquals(binding, fjParsed.getPlanBinding());

        JsonMapper mapper = JsonMapper.builder().build();
        ChapterPlanItemEntity jkParsed = mapper.readValue(mapper.writeValueAsString(withBinding), ChapterPlanItemEntity.class);
        assertEquals(binding, jkParsed.getPlanBinding());

        RoutePatch patch = new RoutePatch("P2-1", 2, RoutePatch.Scope.L1, List.of("eff-1"),
                List.of("lock-1"), List.of("S1"),
                List.of(new RoutePatch.Operation(RoutePatch.OperationKind.ADD_FORBIDDEN_ACTION, "S1", "禁重演", "已完成")),
                RoutePatch.Status.APPLIED, null);
        assertEquals(patch, JSON.parseObject(JSON.toJSONString(patch), RoutePatch.class));
        assertEquals(patch, mapper.readValue(mapper.writeValueAsString(patch), RoutePatch.class));
    }

    @Test
    void offAndObserveModesReturnCandidateUntouchedWithZeroSideEffects() {
        ChapterRebaseService rebaseMock = mock(ChapterRebaseService.class);
        EffectivePlanService service = new EffectivePlanService(rebaseMock);
        ChapterPlanItemEntity item = buildDeliveredActionItem(2);

        for (StoryProperties.NarrativeProperties.Mode mode : List.of(
                StoryProperties.NarrativeProperties.Mode.OFF,
                StoryProperties.NarrativeProperties.Mode.OBSERVE)) {
            StoryProperties.NarrativeProperties props = new StoryProperties.NarrativeProperties();
            props.setMode(mode);
            props.setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L2);

            var res = service.prepare(new EffectivePlanService.PrepareRequest(
                    null, null, item, List.of(), StageBlueprintEntity.builder().stageNo(1).build(),
                    null, null, props, true, new HashMap<>(), null));
            assertEquals(EffectivePlanService.ResolutionStatus.UNCHANGED, res.status());
            assertSame(item, res.effectiveItem());
            assertNull(res.effectiveItem().getPlanBinding());
        }
        verifyNoInteractions(rebaseMock);
    }

    @Test
    void applyL1DeterministicallyPatchesRepeatActionWithoutCallingRebaseLlm() {
        ChapterRebaseService rebaseMock = mock(ChapterRebaseService.class);
        EffectivePlanService service = new EffectivePlanService(rebaseMock);

        ChapterManuscript ms1 = new ChapterManuscript(1, "第1章", "林默当众签批并交付了北仓密钥给周贵。");
        ChapterSummaryEntity s1 = ChapterSummaryEntity.builder()
                .chapterNo(1).title("第1章").summary("交付密钥").manuscriptHash(ms1.hash())
                .characterEffects(List.of(new CharacterEffect(
                        "林默", CharacterEffect.Kind.ACTION, "交付北仓密钥",
                        CharacterEffect.State.COMPLETED, "当众交付", "林默当众签批并交付了北仓密钥给周贵。",
                        "正文描写", null)))
                .build();
        cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder.bind(s1, ms1, List.of(), false);

        ChapterPlanItemEntity item = buildDeliveredActionItem(2);
        StoryProperties.NarrativeProperties props = new StoryProperties.NarrativeProperties();
        props.setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        props.setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L1);

        var res = service.prepare(new EffectivePlanService.PrepareRequest(
                null, null, item, List.of(s1), StageBlueprintEntity.builder().stageNo(1).build(),
                null, null, props, false, new HashMap<>(), null), candidate ->
                new cn.novel.yonren.domain.novel.service.armory.plan.FactReferenceSource.HydratedFacts(
                        candidate, java.util.Set.copyOf(candidate.getScenes().get(0).entryStates())));

        assertEquals(EffectivePlanService.ResolutionStatus.PATCHED_L1, res.status());
        assertNotNull(res.appliedPatch());
        assertEquals(RoutePatch.Scope.L1, res.appliedPatch().scope());
        assertNotNull(res.effectiveItem().getPlanBinding());
        assertEquals("P2-L1", res.effectiveItem().getPlanBinding().appliedPatchId());
        var patchedCausality = res.effectiveItem().getScenes().get(0).causality();
        assertTrue(patchedCausality.steps().stream().noneMatch(s -> s.action().contains("交付")),
                "确定性 L1 修补应剔除重复交付步骤");
        assertEquals(List.of("核对北仓密钥的回执"), patchedCausality.steps().stream()
                .map(SceneCausality.CausalStep::action).toList());
        assertNotNull(patchedCausality.forbiddenActions());
        assertFalse(patchedCausality.forbiddenActions().isEmpty());
        verifyNoInteractions(rebaseMock);
    }

    @Test
    void validateL1RejectsProtectedFieldTamperingAndUnauthorizedCharacters() {
        ChapterPlanItemEntity orig = buildDeliveredActionItem(2);

        ChapterPlanItemEntity changedMainLine = new ChapterPlanItemEntity(
                2, orig.getTitle(), orig.getGoal(), orig.getCharacters(), orig.getKeyEvents(),
                orig.getDialogueScenes(), orig.getEndingHook(), orig.getTimeAdvance(), orig.getChapterType(),
                orig.getSuspenseBeat(), "擅自改写主线", orig.getSchemaVersion(), orig.getScenes(), orig.getContinuity());
        assertTrue(EffectivePlanService.validateL1Candidate(orig, changedMainLine).contains("L1_LOCKED_MAINLINE_ADVANCE"));

        ScenePlan badCastScene = new ScenePlan("S1", List.of("林默", "周贵", "神秘新人"), "意图", "阻力",
                orig.getScenes().get(0).entryStates(), "落点", "功能", List.of(), "库房", "午后");
        ChapterPlanItemEntity addedCast = new ChapterPlanItemEntity(
                2, orig.getTitle(), orig.getGoal(), orig.getCharacters(), orig.getKeyEvents(),
                orig.getDialogueScenes(), orig.getEndingHook(), orig.getTimeAdvance(), orig.getChapterType(),
                orig.getSuspenseBeat(), orig.getMainLineAdvance(), orig.getSchemaVersion(), List.of(badCastScene), orig.getContinuity());
        assertTrue(EffectivePlanService.validateL1Candidate(orig, addedCast).stream()
                .anyMatch(v -> v.startsWith("L1_NEW_CHARACTER")));
    }

    @Test
    void applyL2ReplansOnceOnClosedEventAndBlocksWhenReplanExhaustedOrStillConflicting() {
        EffectivePlanService service = new EffectivePlanService();
        ChapterManuscript ms1 = new ChapterManuscript(1, "第1章", "林默当众交付密钥。");
        ChapterSummaryEntity s1 = ChapterSummaryEntity.builder()
                .chapterNo(1).title("第1章").summary("交付完成").manuscriptHash(ms1.hash()).build();
        s1.setNarrativeFrame(NarrativeFrameBuilder.build(
                NarrativeReplay.through(List.of(), 0), s1, ms1,
                List.of(new StoryEvent("evt-0001", "MAIN", List.of("林默"), "是否交付密钥", "信物",
                        List.of("RESOLVED"), StoryEvent.Origin.CHARACTER_CHOICE, List.of(), List.of())),
                List.of(
                        new EventChange(null, "evt-0001", EventChange.Kind.OPEN, null, 1,
                                List.of(new EvidenceRef(1, ms1.hash(), EvidenceRef.SourceType.MANUSCRIPT,
                                        "ch1", 0, 4, "林默", "EXPLICIT_NARRATION", null)),
                                null, null, null, null, null, null, null),
                        new EventChange(null, "evt-0001", EventChange.Kind.CLOSE, StoryEvent.Outcome.RESOLVED, 1,
                                List.of(new EvidenceRef(1, ms1.hash(), EvidenceRef.SourceType.MANUSCRIPT,
                                        "ch1", 4, 8, "当众交付", "EXPLICIT_NARRATION", null)),
                                null, List.of("已交付"), List.of("conseq-清点余账"), null, null, null, null)),
                List.of(), "narrative-v1"));

        ChapterPlanItemEntity staleItem = ChapterPlanItemEntity.builder()
                .chapterNo(2).title("第2章").goal("交付").characters(List.of("林默", "周贵"))
                .chapterType(ChapterType.NORMAL).mainLineAdvance("承接推进").schemaVersion(2)
                .scenes(List.of(new ScenePlan("S1", List.of("林默", "周贵"), "去交付密钥", "疑虑",
                        List.of(), "完成交付", "交付", List.of("evt-0001"), "库房", "上午")))
                .build();
        ScenePlanPolicy.normalize(staleItem);
        staleItem.setPlanBinding(new PlanBinding(2, "old", "stage-1", 1, null, null, List.of("evt-0001"),
                List.of(new PlanBinding.Dependency(PlanBinding.DependencyKind.REQUIRES_OPEN, "evt-0001", "OPEN", "STAGE")),
                List.of("lock"), null, "v1"));

        StoryProperties.NarrativeProperties props = new StoryProperties.NarrativeProperties();
        props.setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        props.setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L2);
        props.setMaxReplansPerCause(1);

        Map<String, Integer> attempts = new HashMap<>();
        EffectivePlanService.SingleChapterReplanner cleanReplanner = (orig, report, guidance) -> {
            ChapterPlanItemEntity next = ChapterPlanItemEntity.builder()
                    .chapterNo(2).title("第2章").goal("清点余账").characters(List.of("林默", "周贵"))
                    .chapterType(ChapterType.NORMAL).mainLineAdvance("承接推进").schemaVersion(2)
                    .scenes(List.of(new ScenePlan("S1", List.of("林默", "周贵"), "清点交接后余账", "账册缺页",
                            List.of(), "发现异常账页", "承接后果", List.of(), "库房", "下午")))
                    .build();
            next.setPlanBinding(new PlanBinding(2, "new", "stage-1", 1, null, null, List.of("evt-0001"),
                    List.of(), List.of("lock"), null, "v1"));
            ScenePlanPolicy.normalize(next);
            return next;
        };

        var replanned = service.prepare(new EffectivePlanService.PrepareRequest(
                null, null, staleItem, List.of(s1), StageBlueprintEntity.builder().stageNo(1).build(),
                null, null, props, false, attempts, cleanReplanner));
        assertEquals(EffectivePlanService.ResolutionStatus.REPLANNED_L2, replanned.status());
        assertNotEquals(staleItem.getGoal(), replanned.effectiveItem().getGoal());
        assertNotNull(replanned.effectiveItem().getPlanBinding());

        // 同因超过 maxReplansPerCause(1) 后再次遇到冲突 → 安全止损 BLOCKED，绝不回退执行旧计划
        var blocked = service.prepare(new EffectivePlanService.PrepareRequest(
                null, null, staleItem, List.of(s1), StageBlueprintEntity.builder().stageNo(1).build(),
                null, null, props, false, attempts, cleanReplanner));
        assertTrue(blocked.isBlocked());
        assertNotNull(blocked.blockReason());
    }

    private static ChapterPlanItemEntity buildDeliveredActionItem(int chapterNo) {
        FactReference delivered = new FactReference("ITEM", 1, "h1", "北仓密钥", "已交付", "林默当众签批并交付了北仓密钥给周贵。");
        SceneCausality causality = new SceneCausality(
                List.of(new SceneCausality.ActorInput("林默", "清点", "怀疑", List.of(), List.of())),
                List.of(
                        new SceneCausality.CausalStep("林默", "再次交付北仓密钥", "周贵", "接过", "推进", List.of()),
                        new SceneCausality.CausalStep("林默", "核对北仓密钥的回执", "周贵", "签字", "收尾", List.of())),
                null, List.of(delivered));
        ScenePlan scene = new ScenePlan("S1", List.of("林默", "周贵"), "处理北仓交接", "戒备",
                List.of(delivered), "确认交接回执", "交接场", List.of(), "库房", "午后", causality, null);
        ChapterPlanItemEntity item = ChapterPlanItemEntity.builder()
                .chapterNo(chapterNo).title("第" + chapterNo + "章").goal("交接回执")
                .characters(List.of("林默", "周贵")).chapterType(ChapterType.NORMAL)
                .mainLineAdvance("主线不变").schemaVersion(2).scenes(List.of(scene))
                .build();
        ScenePlanPolicy.normalize(item);
        return item;
    }

    @Test
    void hydrationPreservesProtectionAndDoesNotMutateContract() {
        var plan = buildDeliveredActionItem(2);
        var c = plan.getScenes().get(0).causality();
        plan.setContinuity(new cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity());
        plan.setPlanBinding(new PlanBinding(2, "base", "goal", 3, "view","state", List.of(), List.of(),
                List.of("lock"), null, "v1"));
        var scene = plan.getScenes().get(0);
        plan.setScenes(List.of(new ScenePlan(scene.id(), scene.characters(), scene.intention(), scene.resistance(),
                scene.entryStates(), scene.outcome(), scene.function(), scene.milestoneRefs(), scene.location(), scene.time(),
                new SceneCausality(c.actors(), c.steps(), c.terms(), c.constraints(), null, List.of("作者限制")), null)));
        var hash = DeliveryReviewPolicy.contract(plan).planHash();
        var hydrated = cn.novel.yonren.domain.novel.service.armory.plan.FactReferenceSource.hydrateForWriting(
                plan, List.of(), 2, mock(cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.class),
                java.nio.file.Path.of("test")).resolvedItem();
        assertEquals(hash, DeliveryReviewPolicy.contract(plan).planHash());
        assertEquals(plan.getContinuity(), hydrated.getContinuity());
        assertEquals(plan.getPlanBinding(), hydrated.getPlanBinding());
        assertEquals(List.of("作者限制"), hydrated.getScenes().get(0).causality().forbiddenActions());
    }

    @Test
    void sameCharacterAndUnverifiedDeliveryCannotDeleteActions() {
        var ms = new ChapterManuscript(1, "第一章", "林默清点粮食。");
        var history = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ms.hash())
                .characterEffects(List.of(new CharacterEffect("林默", CharacterEffect.Kind.ACTION, "清点粮食",
                        CharacterEffect.State.COMPLETED, "清点", ms.content(), "叙述", null))).build();
        cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder.bind(history, ms, List.of(), false);
        var plan = JSON.parseObject(JSON.toJSONString(buildDeliveredActionItem(2)).replace("北仓密钥", "林默的密钥"),
                ChapterPlanItemEntity.class);
        var props = new StoryProperties.NarrativeProperties();
        props.setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        props.setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L1);
        var result = new EffectivePlanService().prepare(new EffectivePlanService.PrepareRequest(
                null, null, plan, List.of(history), null, null, null, props, false, new HashMap<>(), null));
        assertEquals(EffectivePlanService.ResolutionStatus.UNCHANGED, result.status());
        assertEquals(plan.getScenes(), result.effectiveItem().getScenes());
    }



    @Test
    void replannerCannotDropAuthorLocksOrSwallowStopSignals() {
        var ms = new ChapterManuscript(1, "第一章", "林默清点粮食。");
        var h = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ms.hash())
                .characterEffects(List.of(new CharacterEffect("林默", CharacterEffect.Kind.ACTION, "清点粮食",
                        CharacterEffect.State.COMPLETED, "清点", ms.content(), "叙述", null))).build();
        cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder.bind(h, ms, List.of(), false);
        var plan = buildDeliveredActionItem(2);
        var dep = new PlanBinding.Dependency(PlanBinding.DependencyKind.REQUIRES_STATE, "林默:清点粮食", "OPEN", "STAGE");
        plan.setPlanBinding(new PlanBinding(2, "base", "stage-1", 4, null, null, List.of(),
                List.of(dep), List.of("author-lock"), null, "v1"));
        var props = new StoryProperties.NarrativeProperties();
        props.setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        props.setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L2);
        var proposals = mock(ChapterRebaseService.class);
        var service = new EffectivePlanService(proposals);
        java.util.function.Function<EffectivePlanService.SingleChapterReplanner, EffectivePlanService.PrepareResult> run =
                planner -> service.prepare(new EffectivePlanService.PrepareRequest(null, null, plan,
                        List.of(h), null, null, null, props, true, new HashMap<>(), planner));
        assertTrue(run.apply((o, report, guidance) -> buildDeliveredActionItem(2)).isBlocked());
        var approved = run.apply((o, report, guidance) -> {
            o.setPlanBinding(new PlanBinding(2, "new", "stage-1", 4, null, null, List.of(), List.of(),
                    List.of("author-lock"), null, "v1"));
            o.setScenes(List.of(new ScenePlan("S1", List.of("林默", "周贵"), "核对清点结果", "少了一袋",
                    List.of(), "发现漏账", "后果", List.of(), "库房", "午后")));
            ScenePlanPolicy.normalize(o);
            return o;
        });
        assertEquals(EffectivePlanService.ResolutionStatus.REPLANNED_L2, approved.status());
        assertEquals(List.of("author-lock"), approved.effectiveItem().getPlanBinding().lockedRefs());
        for (var stop : List.of(new java.util.concurrent.CancellationException(),
                new cn.novel.yonren.domain.novel.service.job.GenerationJob.BudgetExceededException())) {
            assertSame(stop, org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.CancellationException.class,
                    () -> run.apply((o, report, guidance) -> { throw stop; })));
        }
        verifyNoInteractions(proposals);
    }

    @Test
    void sameCharacterSameKeyDifferentKindsDoNotShadowAndUnresolvedPremiseBlocks() {
        var ms1 = new ChapterManuscript(1, "第1章", "苏青决定寻找手册，并且当众承诺寻找手册。");
        var s1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ms1.hash())
                .characterEffects(List.of(
                        new CharacterEffect("苏青", CharacterEffect.Kind.COMMITMENT, "寻找手册",
                                CharacterEffect.State.ACCEPTED, "寻找手册", "当众承诺寻找手册", "叙述", null),
                        new CharacterEffect("苏青", CharacterEffect.Kind.DECISION, "寻找手册",
                                CharacterEffect.State.ESTABLISHED, "寻找手册", "苏青决定寻找手册", "叙述", null)))
                .build();
        cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder.bind(s1, ms1, List.of(), false);
        String commitFactId = s1.getCharacterEffects().stream()
                .filter(e -> e.kind() == CharacterEffect.Kind.COMMITMENT).findFirst().orElseThrow().factId();

        var ms2 = new ChapterManuscript(2, "第2章", "苏青撤回寻找手册的承诺。");
        var s2 = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(ms2.hash())
                .characterEffects(List.of(
                        new CharacterEffect("苏青", CharacterEffect.Kind.COMMITMENT, "寻找手册",
                                CharacterEffect.State.WITHDRAWN, "撤回承诺", ms2.content(), "叙述", commitFactId)))
                .build();
        cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder.bind(s2, ms2, List.of(s1), false);

        var plan3 = ChapterPlanItemEntity.builder().chapterNo(3).title("第3章").schemaVersion(2)
                .scenes(List.of(new ScenePlan("S1", List.of("苏青", "陈林"), "履行寻找手册承诺", "门锁着",
                        List.of(), "拿到线索", "主场", List.of(), "旧屋", "上午")))
                .planBinding(new PlanBinding(3, "b", "stage-1", 1, null, null, List.of(),
                        List.of(new PlanBinding.Dependency(PlanBinding.DependencyKind.REQUIRES_STATE,
                                commitFactId, "ACCEPTED", "CHAPTER")),
                        List.of(), null, "v1"))
                .build();
        var history = List.of(s1, s2);
        var impact = PlanImpactPolicy.analyze(plan3, NarrativeReplay.through(history, 2),
                CharacterStateProjector.project(history, 3), Set.of());
        assertTrue(impact.hasHardConflict(), "同人物同 key 并存 DECISION 与 COMMITMENT 时，撤回 COMMITMENT 不得被覆盖漏检");
        assertEquals(RoutePatch.Scope.L2, impact.maxScope(), "人物前提失效只能走 L2 重排，不得误标 L1");
        assertTrue(impact.findings().stream().anyMatch(f -> "CHARACTER_PREMISE_INVALIDATED".equals(f.code())));

        // 已绑定的 REQUIRES_STATE 处于 unresolved 状态时必须显式阻断
        var unresolvedSnap = new CharacterStateProjector.Snapshot(Map.of(), Map.of(), Set.of(commitFactId), "h");
        var unresolvedImpact = PlanImpactPolicy.analyze(plan3, NarrativeReplay.through(history, 2), unresolvedSnap, Set.of());
        assertTrue(unresolvedImpact.hasHardConflict());
        assertTrue(unresolvedImpact.findings().stream().anyMatch(f -> "CHARACTER_PREMISE_UNTRUSTED".equals(f.code())));
    }

    @Test
    void multiSceneReplanRejectsUnchangedAffectedSceneAndAllowsDroppingChapterOptionalPremise() {
        var ms1 = new ChapterManuscript(1, "第1章", "苏青当众答应寻找手册。");
        var s1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ms1.hash())
                .characterEffects(List.of(new CharacterEffect("苏青", CharacterEffect.Kind.COMMITMENT, "寻找手册",
                        CharacterEffect.State.ACCEPTED, "寻找手册", ms1.content(), "叙述", null)))
                .build();
        cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder.bind(s1, ms1, List.of(), false);
        String commitFactId = s1.getCharacterEffects().get(0).factId();

        var ms2 = new ChapterManuscript(2, "第2章", "苏青撤回寻找手册的承诺。");
        var s2 = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(ms2.hash())
                .characterEffects(List.of(new CharacterEffect("苏青", CharacterEffect.Kind.COMMITMENT, "寻找手册",
                        CharacterEffect.State.WITHDRAWN, "撤回承诺", ms2.content(), "叙述", commitFactId)))
                .build();
        cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder.bind(s2, ms2, List.of(s1), false);

        var sceneUnrelated = new ScenePlan("S1", List.of("陈林", "摊主"), "买米做饭", "天快下雨",
                List.of(), "买好米回家", "过渡", List.of(), "集市", "清晨");
        var sceneAffected = new ScenePlan("S2", List.of("苏青", "陈林"), "按承诺寻找手册", "柜门反锁",
                List.of(), "撬锁找到线索", "主场", List.of(), "旧屋", "上午");
        var depWithdrawn = new PlanBinding.Dependency(PlanBinding.DependencyKind.REQUIRES_STATE, commitFactId, "ACCEPTED", "CHAPTER");
        var depOptionalEvent = new PlanBinding.Dependency(PlanBinding.DependencyKind.REQUIRES_OPEN, "evt-other", "OPEN", "CHAPTER");
        var original = ChapterPlanItemEntity.builder().chapterNo(3).title("第3章").schemaVersion(2)
                .scenes(List.of(sceneUnrelated, sceneAffected))
                .planBinding(new PlanBinding(3, "b", "stage-1", 1, null, null, List.of("evt-other"),
                        List.of(depWithdrawn, depOptionalEvent), List.of("author-lock"), null, "v1"))
                .build();
        ScenePlanPolicy.normalize(original);

        var props = new StoryProperties.NarrativeProperties();
        props.setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        props.setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L2);
        var service = new EffectivePlanService();
        var history = List.of(s1, s2);

        // 假重排：只改无关场 S1，照抄受影响场 S2 → 必须拦截
        var fakeResult = service.prepare(new EffectivePlanService.PrepareRequest(null, null, original, history,
                null, null, null, props, false, new HashMap<>(), (o, report, guidance) -> {
                    o.setPlanBinding(new PlanBinding(3, "b2", "stage-1", 1, null, null, List.of(), List.of(),
                            List.of("author-lock"), null, "v1"));
                    o.setScenes(List.of(
                            new ScenePlan("S1", List.of("陈林", "摊主"), "去集市买米和菜", "天快下雨",
                                    List.of(), "拎菜回家", "过渡", List.of(), "集市", "清晨"),
                            sceneAffected));
                    ScenePlanPolicy.normalize(o);
                    return o;
                }));
        assertTrue(fakeResult.isBlocked(), "多场景假重排（仅改无关场 S1、照抄受影响场 S2）必须被拦截");

        // 真重排：替换受影响场 S2，且合理改道后不再依赖 CHAPTER 作用域次要前提 evt-other，仍保留 author-lock → 应放行
        var realResult = service.prepare(new EffectivePlanService.PrepareRequest(null, null, original, history,
                null, null, null, props, false, new HashMap<>(), (o, report, guidance) -> {
                    o.setPlanBinding(new PlanBinding(3, "b3", "stage-1", 1, null, null, List.of(), List.of(),
                            List.of("author-lock"), null, "v1"));
                    o.setScenes(List.of(
                            sceneUnrelated,
                            new ScenePlan("S2", List.of("陈林", "管理员"), "陈林独自查旧档案", "管理员要求登记",
                                    List.of(), "查到新去向", "主场", List.of(), "档案室", "上午")));
                    ScenePlanPolicy.normalize(o);
                    return o;
                }));
        assertEquals(EffectivePlanService.ResolutionStatus.REPLANNED_L2, realResult.status(), realResult.blockReason());
        assertEquals(List.of("author-lock"), realResult.effectiveItem().getPlanBinding().lockedRefs());
    }

    @Test
    void dormantPremiseBlocksWithoutReplannerAndAcceptsWakeReplacement() {
        ChapterManuscript ms1 = new ChapterManuscript(1, "第1章", "议会立案表决港口税率。");
        ChapterSummaryEntity s1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ms1.hash()).build();
        s1.setNarrativeFrame(NarrativeFrameBuilder.build(
                NarrativeReplay.through(List.of(), 0), s1, ms1,
                List.of(new StoryEvent("evt-tax", "MAIN", List.of("林默"), "港口税率是否表决通过", null,
                        List.of(), StoryEvent.Origin.CHARACTER_CHOICE, List.of(), List.of())),
                List.of(new EventChange(null, "evt-tax", EventChange.Kind.OPEN, null, 1,
                        List.of(new EvidenceRef(1, ms1.hash(), EvidenceRef.SourceType.MANUSCRIPT, "ch1",
                                0, ms1.content().length(), ms1.content(), "EXPLICIT_NARRATION", null)),
                        null, null, null, null, null, null, null)),
                List.of(), "narrative-v1"));
        ChapterManuscript ms2 = new ChapterManuscript(2, "第2章", "议会休会延期，待听证重启后再表决。");
        ChapterSummaryEntity s2 = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(ms2.hash()).build();
        s2.setNarrativeFrame(NarrativeFrameBuilder.build(
                NarrativeReplay.through(List.of(s1), 1), s2, ms2, List.of(),
                List.of(new EventChange(null, "evt-tax", EventChange.Kind.DEFER, null, 2,
                        List.of(new EvidenceRef(2, ms2.hash(), EvidenceRef.SourceType.MANUSCRIPT, "ch2",
                                0, ms2.content().length(), ms2.content(), "EXPLICIT_NARRATION", null)),
                        null, null, null, "听证重启", 5, null, null)),
                List.of(), "narrative-v1"));

        var oldPlan = ChapterPlanItemEntity.builder().chapterNo(3).title("第3章").schemaVersion(2)
                .scenes(List.of(new ScenePlan("S1", List.of("林默", "代表"), "直接继续税率表决", "争执",
                        List.of(), "表决通过", "表决", List.of(), "议事厅", "上午")))
                .planBinding(new PlanBinding(3, "b", "stage-1", 1, null, null, List.of("evt-tax"),
                        List.of(new PlanBinding.Dependency(PlanBinding.DependencyKind.REQUIRES_OPEN, "evt-tax", "OPEN", "CHAPTER")),
                        List.of(), null, "v1"))
                .build();
        ScenePlanPolicy.normalize(oldPlan);

        var props = new StoryProperties.NarrativeProperties();
        props.setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        props.setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L2);
        var service = new EffectivePlanService();

        // 禁用重排回调时，休眠状态下的 REQUIRES_OPEN 必须阻断
        var blocked = service.prepare(new EffectivePlanService.PrepareRequest(null, null, oldPlan, List.of(s1, s2),
                null, null, null, props, false, new HashMap<>(), null));
        assertTrue(blocked.isBlocked(), "事件休眠后，禁用重排回调时声明 REQUIRES_OPEN 的旧计划必须被阻断");

        // 重排为显式唤醒方案（SOFT_MOTIVE / WAKE）并改写场景后应放行
        var replanned = service.prepare(new EffectivePlanService.PrepareRequest(null, null, oldPlan, List.of(s1, s2),
                null, null, null, props, false, new HashMap<>(), (o, report, guidance) -> {
                    assertTrue(guidance.contains("已休眠"));
                    o.setPlanBinding(new PlanBinding(3, "b2", "stage-1", 1, null, null, List.of("evt-tax"),
                            List.of(new PlanBinding.Dependency(PlanBinding.DependencyKind.SOFT_MOTIVE, "evt-tax", "WAKE", "CHAPTER")),
                            List.of(), null, "v1"));
                    o.setScenes(List.of(new ScenePlan("S1", List.of("林默", "代表"), "递交新证促成听证重启", "书记员推托",
                            List.of(), "听证重启排期落定", "唤醒", List.of(), "议事厅", "上午")));
                    ScenePlanPolicy.normalize(o);
                    return o;
                }));
        assertEquals(EffectivePlanService.ResolutionStatus.REPLANNED_L2, replanned.status(), replanned.blockReason());
    }

    @Test
    void eventStagnationNoticeStaysBoundedAndHidesInternalIdsUnderHeavyBacklog() {
        List<ChapterSummaryEntity> history = new java.util.ArrayList<>();
        for (int n = 1; n <= 150; n++) {
            int chOpen = (n - 1) * 2 + 1;
            int chClose = chOpen + 1;
            String evtId = "evt-" + String.format("%04d", n);
            var msOpen = new ChapterManuscript(chOpen, "第" + chOpen + "章", "议事厅登记第" + n + "号争端。");
            var sOpen = ChapterSummaryEntity.builder().chapterNo(chOpen).manuscriptHash(msOpen.hash()).build();
            sOpen.setNarrativeFrame(NarrativeFrameBuilder.build(
                    NarrativeReplay.through(history, chOpen - 1), sOpen, msOpen,
                    List.of(new StoryEvent(evtId, "MAIN", List.of(), "第" + n + "号争端", null,
                            List.of(), StoryEvent.Origin.WORLD_EVENT, List.of(), List.of())),
                    List.of(new EventChange(null, evtId, EventChange.Kind.OPEN, null, chOpen,
                            List.of(new EvidenceRef(chOpen, msOpen.hash(), EvidenceRef.SourceType.MANUSCRIPT, "e",
                                    0, msOpen.content().length(), msOpen.content(), "EXPLICIT_NARRATION", null)),
                            null, null, null, null, null, null, null)),
                    List.of(), "narrative-v1"));
            history.add(sOpen);

            var msClose = new ChapterManuscript(chClose, "第" + chClose + "章", "第" + n + "号争端结案，须支付第" + n + "笔赔款。");
            var sClose = ChapterSummaryEntity.builder().chapterNo(chClose).manuscriptHash(msClose.hash()).build();
            sClose.setNarrativeFrame(NarrativeFrameBuilder.build(
                    NarrativeReplay.through(history, chClose - 1), sClose, msClose, List.of(),
                    List.of(new EventChange(null, evtId, EventChange.Kind.CLOSE, StoryEvent.Outcome.RESOLVED, chClose,
                            List.of(new EvidenceRef(chClose, msClose.hash(), EvidenceRef.SourceType.MANUSCRIPT, "e",
                                    0, msClose.content().length(), msClose.content(), "EXPLICIT_NARRATION", null)),
                            null, List.of("结案"), List.of(evtId + ":支付第" + n + "笔赔款"), null, null, null, null)),
                    List.of(), "narrative-v1"));
            history.add(sClose);
        }

        var props = new StoryProperties.NarrativeProperties();
        props.setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        props.setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L2);
        var service = new EffectivePlanService();

        var plan30 = ChapterPlanItemEntity.builder().chapterNo(31).title("第31章").schemaVersion(2)
                .scenes(List.of(new ScenePlan("S1", List.of("林默"), "巡视仓库", "雨天", List.of(), "记录情况", "日常", List.of(), "仓库", "上午"))).build();
        ScenePlanPolicy.normalize(plan30);
        var res30 = service.prepare(new EffectivePlanService.PrepareRequest(null, null, plan30, history.subList(0, 30),
                null, null, null, props, false, new HashMap<>(), null));

        var plan300 = ChapterPlanItemEntity.builder().chapterNo(301).title("第301章").schemaVersion(2)
                .scenes(List.of(new ScenePlan("S1", List.of("林默"), "巡视仓库", "雨天", List.of(), "记录情况", "日常", List.of(), "仓库", "上午")))
                .planBinding(new PlanBinding(301, "b", "stage-1", 1, null, null, List.of("evt-0120"),
                        List.of(new PlanBinding.Dependency(PlanBinding.DependencyKind.SOFT_MOTIVE,
                                "evt-0120:支付第120笔赔款", "CONSUME", "CHAPTER")),
                        List.of(), null, "v1"))
                .build();
        ScenePlanPolicy.normalize(plan300);
        var res300 = service.prepare(new EffectivePlanService.PrepareRequest(null, null, plan300, history,
                null, null, null, props, false, new HashMap<>(), null));

        // 账本完整保留全部 150 条待承接后果
        assertEquals(150, res300.impactReport().unconsumedConsequences().size());
        // 写前提醒严格有界且绝不暴露内部 evt- ID，并优先展示本章选中的第 120 笔赔款
        assertNotNull(res30.eventStagnationNotice());
        assertNotNull(res300.eventStagnationNotice());
        assertTrue(res300.eventStagnationNotice().length() < 300,
                "积压 150 条时写前提醒必须严格有界，实际长度=" + res300.eventStagnationNotice().length());
        assertFalse(res300.eventStagnationNotice().contains("evt-"),
                "写前提醒不得泄漏内部事件 ID：" + res300.eventStagnationNotice());
        assertTrue(res300.eventStagnationNotice().contains("支付第120笔赔款"),
                "写前提醒应优先展示本章计划选中的待承接后果");
    }

}
