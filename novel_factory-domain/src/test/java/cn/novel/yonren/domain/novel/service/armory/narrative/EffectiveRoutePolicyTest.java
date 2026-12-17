package cn.novel.yonren.domain.novel.service.armory.narrative;

import org.springframework.test.util.ReflectionTestUtils;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.worker.ChapterWorker;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.*;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect;
import cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder;
import cn.novel.yonren.domain.novel.model.valobj.narrative.*;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import com.alibaba.fastjson2.JSON;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.service.armory.memory.StageExitReviewService;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import cn.novel.yonren.domain.novel.service.armory.plan.ScenePlanPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.DeliveryReviewPolicy;
import cn.novel.yonren.domain.novel.service.armory.writer.WriterContextAssembler;

class EffectiveRoutePolicyTest {
    private static final String JOINT = "甲乙都看过到账单，甲提出平摊首笔支出，乙要求暂缓";
    private static final String SOLO = "甲已知乙拒绝，甲扣除损失后独自按余款选货";
    private static final String COST = "甲向乙出示收据，甲自行承担订金损失";
    private static final String YES = "甲乙自愿签字，合伙款到账";
    private static final String NO = "乙当面对甲拒绝合伙";
    private final StoryProperties.NarrativeProperties props = new StoryProperties.NarrativeProperties();
    private final List<ChapterSummaryEntity> history = new ArrayList<>();
    private final Map<Integer,String> texts = new LinkedHashMap<>();
    private final StageBlueprintEntity source = StageBlueprintEntity.builder().stageNo(1).volumeNo(1)
            .startChapter(1).endChapter(5).build();
    private StageBlueprintEntity target = fresh();

    private StageBlueprintEntity fresh() {
        return StageBlueprintEntity.builder().stageNo(2).volumeNo(1).startChapter(6).endChapter(9)
                .mainLineByChapter(List.of(new StageBlueprintEntity.MainLineBeat(6, "共同签约"),
                        new StageBlueprintEntity.MainLineBeat(7, "一起进货"),
                        new StageBlueprintEntity.MainLineBeat(8, "邻居搬家"))).build();
    }

    private StageObjective.ConditionSpec spec(String id, String desc, StageObjective.ConditionKind kind) {
        return new StageObjective.ConditionSpec(id, desc, kind, StageObjective.ConditionSource.AUTHOR, "STAGE", 1);
    }

    EffectiveRoutePolicyTest() {
        props.setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        props.setStageTransition(StoryProperties.NarrativeProperties.StageTransitionMode.APPLY);
        props.setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L3);
        source.setStageObjective(new StageObjective("stage-1", 1, 1, "甲乙是否自愿合伙", List.of("P"),
                List.of(spec("A", YES, StageObjective.ConditionKind.REQUIRED_STATE),
                        spec("B", NO, StageObjective.ConditionKind.REQUIRED_STATE),
                        spec("L", "自愿选择", StageObjective.ConditionKind.AUTHOR_LOCK),
                        spec("P", "款项处置已交代，若未签约则" + COST, StageObjective.ConditionKind.REQUIRED_PAYOFF)),
                List.of(new StageObjective.RouteSpec("joint","共同经营", List.of("A"),
                                JOINT + "｜甲乙一起对照账单选择采购数量", false, true),
                        new StageObjective.RouteSpec("solo", "单独经营", List.of("B"), SOLO, true, true)),
                List.of("P"), new StageObjective.Boundary(null, 5, false, 1, 5), List.of()));
        StageDecisionSupport.restrictGeneratedRoutes(source, "【允许路线：共同经营、单独经营】");
        for (int i = 1; i <= 4; i++) add("屋檐滴水。", List.of(), false);
    }

    private Map<String,Object> met(String id, int chapter, String evidence) {
        return Map.of("conditionId", id, "verdict", "MET", "chapterNo", chapter, "evidence", evidence);
    }

    private StageDecision add(String body, List<Map<String,Object>> evidence, boolean shadow) {
        return add(body, evidence, shadow, null);
    }

    private StageDecision add(String body, List<Map<String,Object>> evidence, boolean shadow, CharacterEffect effect) {
        int no = history.size() + 1;
        var ms = new ChapterManuscript(no, "标题", body);
        var s = ChapterSummaryEntity.builder().chapterNo(no).manuscriptHash(ms.hash()).build();
        if (effect != null) {
            s.setCharacterEffects(List.of(effect));
            assertEquals(1, CharacterEvidenceBinder.bind(s, ms, history, false).effectsAccepted());
        }
        history.add(s);
        texts.put(no, body);
        var o = source.getStageObjective();
        var results = o.conditions().stream().map(c -> evidence.stream()
                .filter(e -> c.conditionId().equals(e.get("conditionId"))).findFirst()
                .orElse(Map.of("conditionId", c.conditionId(), "verdict", "UNKNOWN"))).toList();
        var worker = new ChapterWorker();
        var review = new StageExitReviewService((module, call) -> JSON.toJSONString(Map.of("results", results)));
        ReflectionTestUtils.setField(worker, "stageExitReviewService", review);
        var ctx = DefaultArmoryFactory.DynamicContext.builder().stageBlueprints(List.of(source, target))
                .chapterSummaries(history).maxChapterCount(9).build();
        var contents = texts.entrySet().stream().map(e -> new ChapterContentEntity(e.getKey(), "标题", e.getValue())).toList();
        if (no == 5) source.setEvidenceRangeFingerprint(NarrativeEvidenceRange.fingerprint(1, no, history));
        if (shadow) props.setStageTransition(StoryProperties.NarrativeProperties.StageTransitionMode.OBSERVE);
        ReflectionTestUtils.invokeMethod(worker, "applyNarrativeDecisionAndFrame", props, new StoryVO.Module(),
                no <= 5 ? source : target, no, ms, s, history, contents, ctx, null);
        if (shadow) props.setStageTransition(StoryProperties.NarrativeProperties.StageTransitionMode.APPLY);
        var decisions = s.getNarrativeFrame().stageDecisions();
        return decisions.isEmpty() ? null : decisions.get(0);
    }

    private void project() {
        EffectiveRoutePolicy.project(List.of(source, target), target, history, history.size(), 9, List.of(), props);
    }

    private ChapterPlanItemEntity assertDelivered(int chapter, String action) throws Exception {
        project();
        var snapshot = JSON.toJSONString(target);
        assertTrue(EffectiveRoutePolicy.prompt(target, chapter, chapter).contains(action), snapshot);
        target = JSON.parseObject(snapshot, StageBlueprintEntity.class);
        var reloaded = JSON.parseArray(JSON.toJSONString(history), ChapterSummaryEntity.class);
        history.clear();
        history.addAll(reloaded);
        var mapper = JsonMapper.builder().build();
        assertEquals(target, mapper.readValue(mapper.writeValueAsBytes(target), StageBlueprintEntity.class));
        project();
        assertEquals(snapshot, JSON.toJSONString(target));
        var scene = new ScenePlan("s1", List.of("甲", "乙"), "核对收据", "意见不合", List.of(),
                "作出选择", "推进", List.of(), "店门口", null);
        var item = ChapterPlanItemEntity.builder().chapterNo(chapter).mainLineAdvance(action).schemaVersion(2)
                .characters(List.of("甲","乙")).scenes(List.of(scene)).build();
        EffectiveRoutePolicy.bind(target, item, props);
        assertNull(EffectiveRoutePolicy.verifySource(List.of(source, target), target, chapter, history));
        assertNull(EffectiveRoutePolicy.issue(target, item, history));
        var prepared = new EffectivePlanService().prepare(new EffectivePlanService.PrepareRequest(
                null, null, item, history, target, null, null, props, false, new HashMap<>(), null));
        assertFalse(prepared.isBlocked(), prepared.blockReason());
        item = prepared.effectiveItem();
        assertFalse(item.getPlanBinding().lockedRefs().isEmpty());
        assertTrue(item.getPlanBinding().dependsOn().get(0).scope().contains(history.get(chapter - 2)
                .getNarrativeFrame().stageDecisions().get(0).evidenceRangeFingerprint()));
        assertTrue(WriterContextAssembler.assemble(item, history).sections().get(0).render().contains(action));
        assertTrue(ScenePlanPolicy.renderForWriting(item).contains(action));
        assertTrue(JSON.toJSONString(DeliveryReviewPolicy.contract(item).targets()).contains(action));
        assertEquals(chapter == 8 ? action : "邻居搬家", target.getMainLineByChapter().get(2).getAdvance());
        return item;
    }

    @Test void jointAndRestartUseOneRevision() throws Exception {
        var d = add(YES + "。", List.of(met("A",5,YES), met("P",5,"合伙款到账"), met("L",5,YES)),false);
        assertEquals(StageDecision.Verdict.ADVANCE, d.verdict());
        var item = assertDelivered(6, JOINT);
        assertEquals("共同签约", target.getRouteRevisions().get(0).changes().get(0).original());
        assertTrue(target.getMainLineByChapter().get(1).getAdvance().contains("采购数量"));
        var applied = target;
        target = fresh();
        project();
        assertEquals(applied, target);
        item.setMainLineAdvance("共同签约");
        assertNotNull(EffectiveRoutePolicy.issue(target, item, history));
        item.setMainLineAdvance(JOINT);
        history.get(2).setManuscriptHash("edited");
        assertNotNull(EffectiveRoutePolicy.issue(target, item, history));
    }

    @Test void refusalPaysBeforeShopping() throws Exception {
        var refused = met("B", 5, NO);
        var lock = met("L", 5, NO);
        var d = add(NO + "。甲已代付订金。", List.of(refused, lock), false);
        assertEquals(StageDecision.Verdict.WRAP, d.verdict());
        assertDelivered(6, "只处理尚未兑现的后果或入口条件，款项处置已交代，若未签约则" + COST);
        var first = target.getMainLineByChapter().get(0);
        d = add(COST + "。", List.of(refused, lock, met("P", 6, COST)), false);
        assertEquals(StageDecision.Verdict.ADVANCE, d.verdict());
        assertDelivered(7, SOLO);
        assertEquals(first, target.getMainLineByChapter().get(0));
        assertEquals(2, target.getRouteRevisions().size());
    }

    @Test void earlyCompletionIsObservationOnlyUntilAuthorizedBoundary() {
        history.clear();
        texts.clear();
        String action = "乙完成登记";
        source.setStageObjective(new StageObjective("stage-1", 1, 1, "乙是否完成登记", List.of(),
                List.of(spec("A", action, StageObjective.ConditionKind.REQUIRED_STATE)),
                List.of(new StageObjective.RouteSpec("registered", "登记", List.of("A"), "领取回执", false, true)),
                List.of(), new StageObjective.Boundary(5, 5, false, 1, 5), List.of()));
        StageDecisionSupport.restrictGeneratedRoutes(source, "【允许路线：登记】");
        var early = add(action + "。", List.of(), false, new CharacterEffect("乙", CharacterEffect.Kind.ACTION,
                "登记", CharacterEffect.State.COMPLETED, "登记", action, "叙述", null));
        assertEquals(StageDecision.Verdict.READY_WAIT, early.verdict());
        assertTrue(early.shadowOnly());
        assertNull(EffectiveRoutePolicy.decision(source, history, 1));
        assertEquals(fresh(), target);
        for (int no = 2; no < 5; no++) add("又过了一天。", List.of(), false);
        var decision = add("雨停了。", List.of(met("A", 1, action)), false);
        assertEquals(StageDecision.Verdict.ADVANCE, decision.verdict());
        assertEquals("领取回执", target.getMainLineByChapter().get(0).getAdvance());
        assertEquals(5, source.getEndChapter());
    }

    @Test void choiceAgainstOriginalPlanSurvivesTwoWrapChaptersAndRestarts() throws Exception {
        var refusal = List.of(met("B", 5, NO), met("L", 5, NO));
        var choice = new CharacterEffect("乙", CharacterEffect.Kind.DECISION, "合伙",
                CharacterEffect.State.ESTABLISHED, "拒绝合伙", "乙决定拒绝合伙", "叙述", null);
        var d = add("乙决定拒绝合伙。" + NO + "。", refusal, false, choice);
        assertEquals(StageDecision.Verdict.WRAP, d.verdict());
        String wrap = "只处理尚未兑现的后果或入口条件，款项处置已交代，若未签约则" + COST;
        assertDelivered(6, wrap);
        assertEquals(StageDecision.Verdict.WRAP, add("甲索取收据。", refusal, false).verdict());
        assertDelivered(7, wrap);
        var paid = add(COST + "。", List.of(refusal.get(0), refusal.get(1), met("P", 7, COST)), false);
        assertEquals(StageDecision.Verdict.ADVANCE, paid.verdict());
        assertEquals("solo", paid.routeId());
        assertDelivered(8, SOLO);
        assertEquals(3, target.getRouteRevisions().size());
        assertEquals(5, source.getEndChapter());
        assertFalse(NarrativeReplay.through(history, 7).hasPendingVerifications());
    }

    @Test void restartWithStaleBlueprintRestoresOnlyUnwrittenPartOfTwoChapterRoute() {
        add(YES, List.of(met("A", 5, YES), met("P", 5, YES), met("L", 5, YES)), false);
        String expected = target.getMainLineByChapter().get(1).getAdvance();
        assertTrue(expected.contains("采购数量"));
        add(JOINT, List.of(), false);
        assertEquals(1, target.getRouteRevisions().size());
        target = fresh();
        var written = target.getMainLineByChapter().get(0);
        project();
        project();
        assertEquals(written, target.getMainLineByChapter().get(0));
        assertEquals(expected, target.getMainLineByChapter().get(1).getAdvance());
        assertEquals(1, target.getRouteRevisions().size());
        assertNull(EffectiveRoutePolicy.verifySource(List.of(source, target), target, 7, history));
        assertEquals(5, EffectiveRoutePolicy.at(target, 7).evidenceChapter());
        target = fresh();
        history.get(5).setNarrativeFrame(null);
        project();
        assertEquals(fresh(), target, "中间帧缺失时不得从旧裁决恢复后续路线");
    }

    @Test void hearsayOnlyCallsForVerification() throws Exception {
        var d = add("传言" + NO + "。", List.of(met("B", 5, NO), met("L", 5, NO)), false);
        assertEquals(StageDecision.Verdict.CONTINUE, d.verdict());
        assertDelivered(6, "向当事人核实并准备备选行动，不能预设结果，甲乙是否自愿合伙");
    }

    @Test void generatedRoutesRequireAuthorApproval() {
        StageDecisionSupport.restrictGeneratedRoutes(source, "【允许路线：单独经营】");
        // 硬约束兼容标记与执行授权彻底解耦：两条路线仍保持硬约束兼容，但仅 solo 获得自动执行授权
        assertTrue(source.getStageObjective().routes().get(0).compatibleWithAuthorLocks());
        assertTrue(source.getStageObjective().routes().get(1).compatibleWithAuthorLocks());
        assertFalse(StageDecisionSupport.isRouteAuthorized(source, "joint"));
        assertTrue(StageDecisionSupport.isRouteAuthorized(source, "solo"));
        assertEquals(List.of("solo"), source.getStageObjective().authorizedRouteIds());
    }

    @Test void shadowIsReadOnlyEvenAfterEnablingApply() {
        add(YES, List.of(met("A", 5, YES), met("P",5,YES), met("L",5,YES)), true);
        project();
        assertEquals(fresh(), target);
    }

    @Test void scopeVolumeFinaleAndRecallAreIndependent() {
        add(NO, List.of(met("B",5,NO), met("L",5,NO)), false);
        target = fresh();
        props.setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L2);
        project();
        assertEquals(fresh(), target);
        props.setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L3);
        target.setVolumeNo(2);
        project();
        assertNull(target.getRouteRevisions());
        target.setVolumeNo(1);
        target.setFinalVolumeDeclared(true);
        project();
        assertNull(target.getRouteRevisions());
        var fact = new StoryMemoryService.RecallHit("邻居搬家", 1, "summary", 3);
        assertEquals(List.of(fact), EffectiveRoutePolicy.recall(List.of(fact,
                new StoryMemoryService.RecallHit("签约", 1, "volume", null)), true));
    }

    @Test void aLongStageCannotCrowdOutTheChoiceAndWrongConditionIdsNeverAuthorizeIt() {
        var prompt = new HashMap<String, String>();
        var service = new StageExitReviewService((module, call) -> """
                {"results":[{"conditionId":"B","verdict":"MET","chapterNo":5,"evidence":"双方签约"},
                {"conditionId":"A","verdict":"UNKNOWN"},{"conditionId":"L","verdict":"UNKNOWN"},
                {"conditionId":"P","verdict":"UNKNOWN"}]}
                """);
        var result = service.reviewPolymorphic(new StoryVO.Module(), source.getStageObjective(), history,
                Map.of(1, "雨落在石板上。".repeat(3000), 5, "双方签约"), prompt);
        assertTrue(prompt.get("poly-user").contains("双方签约"));
        assertTrue(result.serviceUnavailable());
    }


    @Test void decisionCannotBeReusedAfterChangingAuthorAuthorization() {
        add(YES, List.of(met("A",5,YES), met("P",5,YES), met("L",5,YES)), false);
        assertNotNull(EffectiveRoutePolicy.at(target, 6));
        StageDecisionSupport.restrictGeneratedRoutes(source, "【允许路线：单独经营】");
        assertNotNull(EffectiveRoutePolicy.verifySource(List.of(source, target), target, 6, history));
        target = fresh();
        project();
        assertNull(target.getRouteRevisions());
    }

    @Test void lockedStageIsBoundBeforeWritingAndFallbackCannotActivateAProposal() {
        var item = ChapterPlanItemEntity.builder().chapterNo(2).build();
        EffectiveRoutePolicy.bind(source, item, props);
        assertEquals("stage-1", item.getPlanBinding().objectiveId());
        assertTrue(item.getPlanBinding().lockedRefs().get(0).contains("自愿选择"));
        StageDecisionSupport.restrictGeneratedRoutes(source, "普通介绍，没有授权");
        var d = add(YES, List.of(met("A",5,YES), met("P",5,YES), met("L",5,YES)), false);
        assertEquals(StageDecision.Verdict.ADVANCE, d.verdict(), "未授权不应把合法满足路线的影子判断扭曲成 CONTINUE");
        assertEquals("joint", d.routeId());
        assertTrue(d.shadowOnly());
        assertEquals(Boolean.FALSE, d.executionAuthorized());
        assertEquals("ROUTE_NOT_AUTHORIZED", d.executionBlockedReason());
        assertTrue(StageDecisionSupport.seen(history, source.getStageObjective()).isEmpty(),
                "影子裁决记录不得占用正式执行的去重键");
        project();
        assertNull(target.getRouteRevisions(), "未授权路线绝不得写入正式规划");
    }

    @Test void authorizedAndUnauthorizedShareIdenticalVerdictWhileOnlyAuthorizedWritesPlan() {
        // 未授权时只出影子 ADVANCE，不改正式规划
        StageDecisionSupport.restrictGeneratedRoutes(source, "普通设定，未声明允许路线");
        var shadowDecision = add(YES, List.of(met("A", 5, YES), met("P", 5, YES), met("L", 5, YES)), false);
        assertEquals(StageDecision.Verdict.ADVANCE, shadowDecision.verdict());
        assertEquals("joint", shadowDecision.routeId());
        assertTrue(shadowDecision.shadowOnly());
        assertEquals(Boolean.FALSE, shadowDecision.executionAuthorized());
        project();
        assertEquals(fresh(), target, "未授权组正式规划不得发生任何修改");

        // JSON 双框架往返保留授权与拦截字段
        String fastJson = JSON.toJSONString(shadowDecision);
        StageDecision backFast = JSON.parseObject(fastJson, StageDecision.class);
        assertEquals(shadowDecision, backFast);
        assertEquals("ROUTE_NOT_AUTHORIZED", backFast.executionBlockedReason());
    }


    @Test void noAuthorizationMetadataMeansObservationOnly() {
        var o = source.getStageObjective();
        source.setStageObjective(new StageObjective(o.objectiveId(), o.revision(), o.parentVolumeNo(), o.question(),
                o.entryConditions(), o.conditions(), o.routes(), o.requiredPayoffIds(), o.boundary(), o.anchorRefs()));
        assertFalse(StageDecisionSupport.authorized(source));
    }

    @Test void approvalForOtherRouteCannotReplaceLegacyExitResults() {
        StageDecisionSupport.restrictGeneratedRoutes(source, "【允许路线：单独经营】");
        var original = List.of(new StageBlueprintEntity.ExitConditionResult("原出口", false, null, null, "待核"));
        source.setExitResults(original);
        var d = add(YES, List.of(met("A", 5, YES), met("P", 5, YES), met("L", 5, YES)), false);
        assertTrue(d.shadowOnly());
        assertEquals("joint", d.routeId());
        assertEquals(original, source.getExitResults());
    }

    @Test void deliberatePauseKeepsChainButActualMissingFrameStillFails() {
        for (var mode : List.of(StoryProperties.NarrativeProperties.Mode.OFF,
                StoryProperties.NarrativeProperties.Mode.OBSERVE)) {
            props.setMode(mode);
            int no = history.size() + 1;
            var ms = new ChapterManuscript(no, "停用", "窗外起风了。");
            var s = ChapterSummaryEntity.builder().chapterNo(no).manuscriptHash(ms.hash()).build();
            history.add(s);
            ReflectionTestUtils.invokeMethod(new ChapterWorker(), "applyNarrativeDecisionAndFrame", props,
                    new StoryVO.Module(), null, no, ms, s, history, List.of(), null, null);
            assertNotNull(s.getNarrativeFrame());
            assertEquals("PAUSED", s.getNarrativeFrame().nextDirective());
            assertFalse(NarrativeReplay.through(history, no).hasHistoryCorruption());
        }
        props.setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        add("天亮了。", List.of(), false);
        assertFalse(NarrativeReplay.through(history, 7).hasHistoryCorruption());
        history.get(4).setNarrativeFrame(null);
        assertEquals(5, NarrativeReplay.through(history, 7).firstCorruptedChapter());
    }

    @Test void partialAuthorizationBlocksNonAdvanceLeakageAndRestoresNullLegacyExitReview() {
        StageDecisionSupport.restrictGeneratedRoutes(source, "【允许路线：单独经营】");
        source.setExitConditions(List.of("原旧出口条件"));
        source.setExitResults(null);
        // 1. 仅授权 alone、未授权 joint，且两条路线均未满足（CONTINUE, routeId == null）：
        //    不得把未授权路线 joint 的条件写进正式 exitResults 或投影改写下一阶段 target
        var continueDec = add("双方仍在试探，尚未拍板。", List.of(), false);
        assertEquals(StageDecision.Verdict.CONTINUE, continueDec.verdict());
        assertTrue(continueDec.shadowOnly(), "存在未授权兼容路线时，非 ADVANCE 裁决不得作为正式执行生效");
        assertEquals("UNAPPROVED_ROUTES_PRESENT", continueDec.executionBlockedReason());
        assertNull(EffectiveRoutePolicy.decision(source, history, 5));
        project();
        assertEquals(fresh(), target, "部分授权的 CONTINUE 影子裁决不得改写下一阶段蓝图");

        // 2. 真实测试 exitResults == null 时选中未授权路线 joint，应补跑 reviewStageExitConditions 写入旧出口结果
        history.remove(history.size() - 1);
        source.setStageDecision(null);
        source.setExitResults(null);
        var ms5 = new ChapterManuscript(5, "第5章", YES);
        var s5 = ChapterSummaryEntity.builder().chapterNo(5).manuscriptHash(ms5.hash()).build();
        history.add(s5);
        var evRef = new EvidenceRef(5, ms5.hash(), EvidenceRef.SourceType.MANUSCRIPT, "ch5", 0, YES.length(), YES, "EXPLICIT_NARRATION", null);
        var metEvals = List.of(
                new StageDecision.ConditionEvaluation("A", 1, YES, StageObjective.ConditionKind.REQUIRED_STATE,
                        ConditionVerdict.MET, List.of(evRef), "已达成", 1, 1),
                new StageDecision.ConditionEvaluation("P", 1, "款项处置已交代，若未签约则" + COST, StageObjective.ConditionKind.REQUIRED_PAYOFF,
                        ConditionVerdict.MET, List.of(evRef), "已达成", 1, 1),
                new StageDecision.ConditionEvaluation("L", 1, "自愿选择", StageObjective.ConditionKind.AUTHOR_LOCK,
                        ConditionVerdict.MET, List.of(evRef), "已达成", 1, 1));
        var worker = new ChapterWorker();
        var reviewService = mock(StageExitReviewService.class);
        when(reviewService.reviewPolymorphic(any(), any(), anyList(), anyMap(), anyMap()))
                .thenReturn(new StageExitReviewService.PolymorphicReviewResult(metEvals, List.of(), false));
        var legacyResults = List.of(new StageBlueprintEntity.ExitConditionResult("原旧出口条件", false, null, null, "补核旧出口"));
        when(reviewService.review(any(), eq(source), anyList(), anyMap())).thenReturn(legacyResults);
        when(reviewService.recheckAgainstChapterText(any(), eq(source), eq(legacyResults), anyMap(), anyMap()))
                .thenReturn(legacyResults);
        ReflectionTestUtils.setField(worker, "stageExitReviewService", reviewService);
        source.setEvidenceRangeFingerprint(NarrativeEvidenceRange.fingerprint(1, 5, history));
        var ctx = DefaultArmoryFactory.DynamicContext.builder()
                .stageBlueprints(List.of(source, target)).chapterSummaries(history).maxChapterCount(10).build();
        var ch5 = new ChapterContentEntity(5, "第5章", YES);
        ReflectionTestUtils.invokeMethod(worker, "applyNarrativeDecisionAndFrame", props,
                new StoryVO.Module(), source, 5, ms5, s5, history, List.of(ch5), ctx, null);
        assertEquals(legacyResults, source.getExitResults(), "exitResults 为 null 且命中未授权路线时必须真正补跑旧出口核验");
        assertTrue(source.getStageDecision().shadowOnly());
        assertEquals("ROUTE_NOT_AUTHORIZED", source.getStageDecision().executionBlockedReason());
    }

    @Test void revokingAuthorizationInvalidatesResidualRevisionsAndBlocksHandoff() {
        add(YES, List.of(met("A", 5, YES), met("P", 5, YES), met("L", 5, YES)), false);
        project();
        assertNotNull(EffectiveRoutePolicy.at(target, 6));
        assertNotNull(EffectiveRoutePolicy.activeAt(List.of(source, target), target, 6, history));

        // 撤销授权
        StageDecisionSupport.restrictGeneratedRoutes(source, "无允许路线");
        assertNull(EffectiveRoutePolicy.activeAt(List.of(source, target), target, 6, history),
                "撤销授权后 activeAt 必须判定残留 RouteRevision 失效");
        assertEquals("", EffectiveRoutePolicy.prompt(List.of(source, target), target, history, 6, 8),
                "撤销授权后规划提示不得继续注入作废路线行动");

        // 已有旧路线绑定的计划项在 pruneInactiveRouteBindings 后剥离 REQUIRES_ROUTE 并保留章内其他依赖
        var item = ChapterPlanItemEntity.builder().chapterNo(6).mainLineAdvance(target.getMainLineByChapter().get(0).getAdvance()).build();
        EffectiveRoutePolicy.bind(target, item, props);
        var openDep = new PlanBinding.Dependency(PlanBinding.DependencyKind.REQUIRES_OPEN, "evt-keep", "OPEN", "CHAPTER");
        var withExtra = new ArrayList<>(item.getPlanBinding().dependsOn());
        withExtra.add(openDep);
        item.setPlanBinding(new PlanBinding(6, "h", item.getPlanBinding().objectiveId(), item.getPlanBinding().routeRevision(),
                null, null, List.of("evt-keep"), withExtra, item.getPlanBinding().lockedRefs(), null, "v1"));
        assertTrue(EffectiveRoutePolicy.hasRoute(item));
        EffectiveRoutePolicy.pruneInactiveRouteBindings(List.of(source, target), target, history, List.of(item), props);
        assertFalse(EffectiveRoutePolicy.hasRoute(item), "撤销授权后僵尸路线依赖必须被剥离");
        assertEquals(List.of(openDep), item.getPlanBinding().dependsOn(), "章内其他有效依赖应原样保留");

        // 缺授权元数据的旧档调 handoff 也不得输出交接动作
        var o = source.getStageObjective();
        source.setStageObjective(new StageObjective(o.objectiveId(), o.revision(), o.parentVolumeNo(), o.question(),
                o.entryConditions(), o.conditions(), o.routes(), o.requiredPayoffIds(), o.boundary(), o.anchorRefs()));
        var rawAdv = history.get(4).getNarrativeFrame().stageDecisions().get(0);
        assertFalse(EffectiveRoutePolicy.handoff(source, rawAdv).contains("租下商铺"),
                "缺授权元数据时 handoff/actions 不得绕过授权校验输出行动");
    }

}
