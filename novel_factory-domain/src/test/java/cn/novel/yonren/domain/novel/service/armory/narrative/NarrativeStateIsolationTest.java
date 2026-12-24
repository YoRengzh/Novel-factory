package cn.novel.yonren.domain.novel.service.armory.narrative;

import static cn.novel.yonren.domain.novel.service.armory.memory.FactAuthorityFixtures.observedState;
import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.narrative.ConditionVerdict;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef;
import cn.novel.yonren.domain.novel.model.valobj.narrative.FactChange;
import cn.novel.yonren.domain.novel.model.valobj.narrative.FactEventLink;
import cn.novel.yonren.domain.novel.model.valobj.narrative.NarrativeFrame;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent;
import cn.novel.yonren.domain.novel.model.valobj.plan.FactReference;
import cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowPriorityService;
import cn.novel.yonren.domain.novel.service.armory.memory.LedgerAdjudicateService;
import cn.novel.yonren.domain.novel.service.armory.plan.FactReferenceSource;
import cn.novel.yonren.domain.novel.service.armory.writer.WriterChapterContext;
import cn.novel.yonren.domain.novel.service.armory.writer.WriterContextAssembler;
import cn.novel.yonren.types.enums.ChapterType;
import com.alibaba.fastjson2.JSON;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PR 5 跨通道隔离回归测试：
 * 从计划解析、旧账本投影、事件目录、写手材料、补证救回身份约束、阶段决策复用失效，
 * 到 300 章含断点重放与重启一致性全链路验证。
 */
class NarrativeStateIsolationTest {

    @Test
    void f7BreakpointIsIsolatedAcrossLedgerFactSourceEventsAndWriterWhileF8RecoversIndependently() throws Exception {
        Path storyDir = Path.of("synthetic-f7-f8");
        var repo = mock(IStoryRepository.class);

        // 第1章：确立旧药箱由林默持有，同时写入传统 itemStates 与 v2 帧
        var ch1Content = ChapterContentEntity.builder().chapterNo(1).title("携箱")
                .content("林默背起旧药箱离开医馆。夜巡排班正式启动。").build();
        ChapterManuscript ms1 = ChapterManuscript.of(ch1Content);
        when(repo.readChapter(storyDir, 1)).thenReturn(ch1Content);

        var admit1 = FactTransitionPolicy.evaluate(NarrativeReplay.through(List.of(), 0), ms1, List.of(
                FactTransitionPolicy.CandidateChange.observation(
                        "旧药箱", FactChange.Attribute.HOLDING, FactChange.Operation.SET,
                        "林默持有", "林默", "林默背起旧药箱离开医馆")
        ));
        String ver1 = admit1.admitted().get(0).versionId();
        ChapterSummaryEntity s1 = ChapterSummaryEntity.builder()
                .chapterNo(1).title("携箱").manuscriptHash(ms1.hash())
                .itemStates(List.of(observedState("旧药箱", "林默持有", "林默背起旧药箱离开医馆", ms1.content())))
                .build();
        s1.setNarrativeFrame(NarrativeFrameBuilder.buildWithFacts(
                NarrativeReplay.through(List.of(), 0), s1, ms1,
                List.of(
                        new StoryEvent("evt-handover", "MAIN", List.of("林默"), "是否交接旧药箱", "药箱归属",
                                List.of("RESOLVED"), StoryEvent.Origin.CHARACTER_CHOICE, List.of(), List.of()),
                        new StoryEvent("evt-patrol", "SIDE", List.of("周贵"), "夜巡排班", "治安",
                                List.of("RESOLVED"), StoryEvent.Origin.CHARACTER_CHOICE, List.of(), List.of())),
                List.of(
                        new EventChange(null, "evt-handover", EventChange.Kind.OPEN, null, 1,
                                List.of(new EvidenceRef(1, ms1.hash(), EvidenceRef.SourceType.MANUSCRIPT,
                                        "e1", 0, 11, "林默背起旧药箱离开医馆", "EXPLICIT_NARRATION", null)),
                                null, null, null, null, null, null, null),
                        new EventChange(null, "evt-patrol", EventChange.Kind.OPEN, null, 1,
                                List.of(new EvidenceRef(1, ms1.hash(), EvidenceRef.SourceType.MANUSCRIPT,
                                        "e2", 12, 20, "夜巡排班正式启动", "EXPLICIT_NARRATION", null)),
                                null, null, null, null, null, null, null)),
                List.of(), admit1.admitted(),
                List.of(new FactEventLink("evt-handover", null, ver1, "旧药箱", FactChange.Attribute.HOLDING)),
                "narrative-v1"));

        // 第2章（模拟 F7 争议断点）：交接义务与仍在身侧观察冲突 -> 仅挂起“旧药箱”持有属性
        var ch2Content = ChapterContentEntity.builder().chapterNo(2).title("疑点")
                .content("登记簿写着交接在即，但桌角仍见一只旧药箱影踪难辨。").build();
        ChapterManuscript ms2 = ChapterManuscript.of(ch2Content);
        when(repo.readChapter(storyDir, 2)).thenReturn(ch2Content);

        var view1 = NarrativeReplay.through(List.of(s1), 1);
        var admit2 = FactTransitionPolicy.evaluate(view1, ms2, List.of(
                FactTransitionPolicy.CandidateChange.observation(
                        "旧药箱", FactChange.Attribute.HOLDING, FactChange.Operation.SUSPEND,
                        null, null, "桌角仍见一只旧药箱影踪难辨")
        ));
        ChapterSummaryEntity s2 = ChapterSummaryEntity.builder()
                .chapterNo(2).title("疑点").manuscriptHash(ms2.hash()).build();
        s2.setNarrativeFrame(NarrativeFrameBuilder.buildWithFacts(
                view1, s2, ms2, List.of(), List.of(), List.of(), admit2.admitted(), List.of(), "narrative-v1"));

        List<ChapterSummaryEntity> historyThroughF7 = List.of(s1, s2);

        // 1) FactReferenceSource 绝不允许通过旧 itemStates 复活第1章“林默持有”
        FactReference staleBox = new FactReference("ITEM", 1, ms1.hash(), "旧药箱", "林默持有", "林默背起旧药箱离开医馆");
        ScenePlan planScene = new ScenePlan("s-1", List.of("林默"), "打开旧药箱取药", "药箱上锁",
                List.of(staleBox), "取出药瓶", "取药", List.of(), "厢房", "夜",
                new SceneCausality(null, List.of(new SceneCausality.CausalStep("林默", "打开旧药箱", "周贵", "接药", null, List.of())),
                        null, List.of(staleBox)), null);
        ChapterPlanItemEntity planCh3 = ChapterPlanItemEntity.builder()
                .chapterNo(3).schemaVersion(2).title("第3章").characters(List.of("林默", "周贵")).scenes(List.of(planScene)).build();

        var hydratedCh3 = FactReferenceSource.planReviewer(historyThroughF7, 3, repo, storyDir).apply(planCh3);
        assertEquals(1, hydratedCh3.requiredFailures().size(), "断点属性不得继续作为有效必要前提放行");
        assertEquals(FactReferenceSource.ResolutionStatus.UNVERIFIABLE_PREFIX,
                hydratedCh3.requiredFailures().get(0).status());
        assertTrue(hydratedCh3.verifiedReferences().isEmpty());

        // 2) ChapterMemoryService 旧物品账本不把过时“林默持有”二次灌入记忆
        var ledgerCh3 = new ChapterMemoryService(new ForeshadowPriorityService()).ledgerBefore(historyThroughF7, 3);
        assertEquals(1, ledgerCh3.items().size());
        assertFalse(ledgerCh3.items().get(0).getStatus().contains("林默持有"), "旧账本不得穿透断点沿用旧状态");
        assertTrue(ledgerCh3.items().get(0).getStatus().contains("禁止沿用旧状态"));

        // 3) EventEvidenceBinder.catalog 隔离受 F7 断点影响的 evt-handover，保留无关事件 evt-patrol
        var catalogCh3 = EventEvidenceBinder.catalog(historyThroughF7, 3, planCh3);
        assertFalse(catalogCh3.ids().containsValue("evt-handover"), "受断点事实影响的事件不得作为可信事件投放");
        assertTrue(catalogCh3.ids().containsValue("evt-patrol"), "无关独立事件必须继续投放");

        // 4) WriterContextAssembler 写手最终材料绝不背书旧状态
        var writerCtx = new WriterChapterContext(hydratedCh3.verifiedReferences(), "", "", "", "", "", "", "", "", "",
                "林默", List.of());
        String writerText = WriterContextAssembler.assemble(hydratedCh3.resolvedItem(), historyThroughF7, writerCtx, 0)
                .sections().get(0).render();
        assertFalse(writerText.contains("旧药箱：林默持有"), "写手材料中绝不得出现被断点隔离的旧状态背书");

        // 5) 第3章（模拟 F8）：独立明确新观察确立交接完成，仅从第3章往后恢复有效
        var ch3Content = ChapterContentEntity.builder().chapterNo(3).title("交割")
                .content("林默当面将旧药箱交予周贵签收，箱锁完好。").build();
        ChapterManuscript ms3 = ChapterManuscript.of(ch3Content);
        when(repo.readChapter(storyDir, 3)).thenReturn(ch3Content);

        var view2 = NarrativeReplay.through(historyThroughF7, 2);
        var admit3 = FactTransitionPolicy.evaluate(view2, ms3, List.of(
                FactTransitionPolicy.CandidateChange.observation(
                        "旧药箱", FactChange.Attribute.HOLDING, FactChange.Operation.SET,
                        "周贵持有", "周贵", "林默当面将旧药箱交予周贵签收")
        ));
        ChapterSummaryEntity s3 = ChapterSummaryEntity.builder()
                .chapterNo(3).title("交割").manuscriptHash(ms3.hash())
                .itemStates(List.of(observedState("旧药箱", "周贵持有", "林默当面将旧药箱交予周贵签收", ms3.content())))
                .build();
        s3.setNarrativeFrame(NarrativeFrameBuilder.buildWithFacts(
                view2, s3, ms3, List.of(), List.of(), List.of(), admit3.admitted(), List.of(), "narrative-v1"));

        var view3 = NarrativeReplay.through(List.of(s1, s2, s3), 3);
        assertEquals(NarrativeReplay.FactStatus.CONFIRMED, view3.factOf("旧药箱", FactChange.Attribute.HOLDING).status());
        assertEquals("周贵持有", view3.factOf("旧药箱", FactChange.Attribute.HOLDING).value());
        var ledgerCh4 = new ChapterMemoryService(new ForeshadowPriorityService()).ledgerBefore(List.of(s1, s2, s3), 4);
        assertEquals("周贵持有", ledgerCh4.items().get(0).getStatus(), "F8 独立新观察确立后账本恢复当前有效状态");
    }

    @Test
    void stageDecisionReuseInvalidatesWhenFactPrefixOrPolicyVersionChangesOnSameManuscript() {
        ChapterManuscript ms1 = new ChapterManuscript(1, "立约", "林默接下铜镜并锁进匣中。");
        var objective = new StageObjective("stage-1", 1, 1, "是否完成交接", List.of(),
                List.of(new StageObjective.ConditionSpec("C1", "交接完成", StageObjective.ConditionKind.REQUIRED_STATE,
                        StageObjective.ConditionSource.BLUEPRINT, "STAGE", 1)),
                List.of(new StageObjective.RouteSpec("R1", "常规推进", List.of("C1"), "下一章启程", false, true)),
                List.of(), null, List.of());
        String objFp = EffectiveRoutePolicy.fingerprint(objective);
        String rangeFp = "1:1:" + ms1.hash();

        var viewA = NarrativeReplay.through(List.of(ChapterSummaryEntity.builder()
                .chapterNo(1).manuscriptHash(ms1.hash())
                .narrativeFrame(NarrativeFrameBuilder.buildWithFacts(
                        NarrativeReplay.through(List.of(), 0),
                        ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ms1.hash()).build(),
                        ms1, List.of(), List.of(), List.of(),
                        FactTransitionPolicy.evaluate(NarrativeReplay.through(List.of(), 0), ms1, List.of(
                                FactTransitionPolicy.CandidateChange.observation("铜镜", FactChange.Attribute.HOLDING,
                                        FactChange.Operation.SET, "林默持有", "林默", "林默接下铜镜")
                        )).admitted(), List.of(), "narrative-v1"))
                .build()), 1);

        var cachedDecision = new StageDecision(StageDecision.Scope.STAGE, "stage-1", 1, 1, ms1.hash(),
                StageDecision.Verdict.ADVANCE, "R1",
                List.of(new StageDecision.ConditionEvaluation("C1", 1, "交接完成",
                        StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.MET, List.of(), "成立", 1, 1)),
                List.of(), List.of(), "MET", 2, "dedup-1", false, rangeFp, objFp, true, null,
                viewA.factPrefixFingerprint(), "narrative-v1");

        StageBlueprintEntity stage = StageBlueprintEntity.builder()
                .stageNo(1).startChapter(1).endChapter(1)
                .stageObjective(objective)
                .evidenceRangeFingerprint(rangeFp)
                .stageDecision(cachedDecision)
                .build();

        assertTrue(StageDecisionSupport.reusable(stage, objective, viewA, "narrative-v1"),
                "稿件、事实前缀与策略版本均未变时允许复用阶段决策");
        assertFalse(StageDecisionSupport.reusable(stage, objective, viewA, "narrative-v2"),
                "策略版本变化时必须失效阶段决策缓存");

        // 同稿下通过作者更正挂起铜镜持有属性（稿件哈希与 rangeFp 均未变，但决策前事实前缀已变化）
        var viewB = NarrativeReplay.through(List.of(ChapterSummaryEntity.builder()
                .chapterNo(1).manuscriptHash(ms1.hash())
                .narrativeFrame(NarrativeFrameBuilder.buildWithFacts(
                        NarrativeReplay.through(List.of(), 0),
                        ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ms1.hash()).build(),
                        ms1, List.of(), List.of(), List.of(),
                        FactTransitionPolicy.evaluate(NarrativeReplay.through(List.of(), 0), ms1, List.of(
                                FactTransitionPolicy.CandidateChange.authorCorrection("铜镜", FactChange.Attribute.HOLDING,
                                        FactChange.Operation.SUSPEND, null, null, "作者更正：持有人待核")
                        )).admitted(), List.of(), "narrative-v1"))
                .build()), 1);

        assertFalse(StageDecisionSupport.reusable(stage, objective, viewB, "narrative-v1"),
                "同稿更正改变事实前缀指纹时，严禁复用旧阶段决策");
    }

    @Test
    void ledgerAdjudicateRescueCannotBypassItemIdentityQuarantine() {
        LlmGateway gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn(
                "{\"verdicts\":[{\"index\":1,\"supported\":true,\"quote\":\"收据压在柜底\",\"note\":null}]}");
        StoryProperties props = new StoryProperties();
        props.getLedgerAdjudicate().setEnabled(true);
        LedgerAdjudicateService adjudicate = new LedgerAdjudicateService(gateway, props);

        ChapterSummaryEntity.StateEntry pendingItem = new ChapterSummaryEntity.StateEntry("旧收据", "压在柜底", "柜底有收据");
        pendingItem.setSourceAccount(ChapterSummaryEntity.AccountKind.ITEM.getCode());
        pendingItem.setEvidenceTier("phrase-partial");

        // 该物品在本章已被 ItemStateBinding 标记为身份冲突并隔离
        ChapterSummaryEntity summary = ChapterSummaryEntity.builder()
                .chapterNo(4)
                .continuityConflicts(List.of("物品“旧收据”的身份或状态变化未确认，本章更新已隔离。"))
                .pendingFacts(List.of(pendingItem))
                .build();
        StoryVO storyVO = new StoryVO();
        storyVO.setModule(new StoryVO.Module());

        adjudicate.adjudicate(storyVO, summary, "柜台空无一人，收据压在柜底积灰。");

        assertTrue(summary.getItemStates() == null || summary.getItemStates().isEmpty(),
                "补证救回绝不能绕过 ItemStateBinding 的身份隔离直接写入 itemStates");
        assertNotNull(summary.getPendingFacts());
        assertEquals(1, summary.getPendingFacts().size());
    }

    @Test
    void threeHundredChaptersWithFactBreakpointsMatchAcrossRestartAndStayFast() {
        List<ChapterSummaryEntity> history = new ArrayList<>(300);
        long startNanos = System.nanoTime();
        NarrativeReplay.NarrativeView latest = NarrativeReplay.through(history, 0);

        for (int ch = 1; ch <= 300; ch++) {
            String body = "第" + ch + "节记录：林默保管着青铜古镜，镜面在章" + ch + "完好无损。";
            if (ch == 50) {
                body = "第50节记录：青铜古镜在争斗中彻底碎裂，无法再照影。";
            } else if (ch == 150) {
                body = "第150节记录：工匠用旧碎片重铸了青铜古镜并交还林默。";
            }
            ChapterManuscript ms = new ChapterManuscript(ch, "章" + ch, body);
            List<FactTransitionPolicy.CandidateChange> candidates = List.of();
            if (ch == 1) {
                candidates = List.of(FactTransitionPolicy.CandidateChange.observation(
                        "青铜古镜", FactChange.Attribute.AVAILABILITY, FactChange.Operation.SET,
                        "完好可用", "林默", "镜面在章1完好无损"));
            } else if (ch == 50) {
                candidates = List.of(FactTransitionPolicy.CandidateChange.observation(
                        "青铜古镜", FactChange.Attribute.AVAILABILITY, FactChange.Operation.END,
                        null, null, "青铜古镜在争斗中彻底碎裂"));
            } else if (ch == 150) {
                candidates = List.of(FactTransitionPolicy.CandidateChange.observation(
                        "青铜古镜", FactChange.Attribute.AVAILABILITY, FactChange.Operation.SET,
                        "重铸修复可用", "林默", "工匠用旧碎片重铸了青铜古镜"));
            }
            var admission = FactTransitionPolicy.evaluate(latest, ms, candidates);
            ChapterSummaryEntity summary = ChapterSummaryEntity.builder()
                    .chapterNo(ch).title("章" + ch).manuscriptHash(ms.hash()).build();
            summary.setNarrativeFrame(NarrativeFrameBuilder.buildWithFacts(
                    latest, summary, ms, List.of(), List.of(), List.of(),
                    admission.admitted(), List.of(), "narrative-v1"));
            history.add(summary);
            latest = NarrativeReplay.through(history, ch);

            if (ch == 94) {
                // 古镜损毁 44 章后（第94章），仍保持明确终止断点，不随最近窗口淘汰而丢失反证
                assertEquals(NarrativeReplay.FactStatus.ENDED,
                        latest.factOf("青铜古镜", FactChange.Attribute.AVAILABILITY).status());
            }
        }
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

        // 模拟落盘重启（Fastjson2 全量往返）后重放视图哈希与事实投影完全一致
        List<ChapterSummaryEntity> reloaded = JSON.parseArray(JSON.toJSONString(history), ChapterSummaryEntity.class);
        var replayed300 = NarrativeReplay.through(reloaded, 300);
        assertEquals(latest.viewHash(), replayed300.viewHash());
        assertEquals(latest.factPrefixFingerprint(), replayed300.factPrefixFingerprint());
        assertEquals("重铸修复可用", replayed300.factOf("青铜古镜", FactChange.Attribute.AVAILABILITY).value());
        assertEquals(NarrativeReplay.FactStatus.ENDED,
                NarrativeReplay.through(reloaded, 94).factOf("青铜古镜", FactChange.Attribute.AVAILABILITY).status());
        assertTrue(elapsedMs < 15_000L, "300 章含事实增量重放耗时应保持有界：" + elapsedMs + "ms");
    }
}
