package cn.novel.yonren.domain.novel.service.armory.worker;

import cn.novel.yonren.domain.novel.model.valobj.narrative.PlanBinding;
import cn.novel.yonren.domain.novel.service.armory.writer.ChapterWritingPlan;
import cn.novel.yonren.domain.novel.service.armory.writer.ChapterWritingPlanService;
import cn.novel.yonren.domain.novel.model.valobj.prompt.ChapterWritingPrompt;
import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.config.ReferenceSelectorProperties;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptRule;
import cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext;
import cn.novel.yonren.domain.novel.service.armory.CreativeNotes;
import cn.novel.yonren.domain.novel.service.armory.PromptRuleStrategy;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterSummaryService;
import cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowPriorityService;
import cn.novel.yonren.domain.novel.service.armory.prompt.PromptBuilder;
import cn.novel.yonren.domain.novel.service.armory.prompt.reference.DynamicReferenceService;
import cn.novel.yonren.domain.novel.service.armory.revise.ChapterReviseService;
import cn.novel.yonren.types.enums.ModelScene;
import cn.novel.yonren.types.enums.PromptScene;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.config.StoryProperties.CausalityProperties.Mode;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect;
import cn.novel.yonren.domain.novel.model.valobj.plan.CausalVerdict;
import cn.novel.yonren.domain.novel.model.valobj.quality.DeliveryReview;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.quality.DeliveryReviewPolicy;
import cn.novel.yonren.domain.novel.service.armory.writer.WriterSampleService;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterCommitState;
import cn.novel.yonren.domain.novel.model.aggregate.ChapterPlanAggregate;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.entity.StyleStatEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmInvokeService;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterSummaryService;
import cn.novel.yonren.domain.novel.service.armory.memory.CharacterStateProjector;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowScheduleService;
import cn.novel.yonren.domain.novel.service.armory.memory.LedgerAdjudicateService;
import cn.novel.yonren.domain.novel.service.armory.memory.QualityDebtService;
import cn.novel.yonren.domain.novel.service.armory.memory.RollingOutlineService;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ConsistencyIndexService;
import cn.novel.yonren.domain.novel.model.entity.ConsistencyIndexEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterIssueEntity;
import cn.novel.yonren.types.exception.AppException;
import cn.novel.yonren.domain.novel.service.armory.memory.StyleStatService;
import cn.novel.yonren.domain.novel.service.armory.plan.ChapterPlanPromptService;
import cn.novel.yonren.domain.novel.service.armory.plan.ChapterPlanSegmentPlanner;
import cn.novel.yonren.domain.novel.service.armory.quality.QualityGate;
import cn.novel.yonren.domain.novel.service.armory.candidate.CandidateSampleService;
import cn.novel.yonren.domain.novel.model.valobj.quality.BatchHealthReport;
import cn.novel.yonren.domain.novel.service.armory.quality.BatchHealthService;
import cn.novel.yonren.domain.novel.model.valobj.quality.GateResult;
import cn.novel.yonren.domain.novel.model.valobj.quality.MechanismUsageReview;
import cn.novel.yonren.domain.novel.service.armory.candidate.ChapterCandidateService;
import cn.novel.yonren.domain.novel.service.job.GenerationJob;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.ArgumentCaptor;
import org.mockito.MockitoAnnotations;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 逐章生成循环测试：job=null 与拆分前行为一致、协作取消（首章前/一章后）、
 * 进度上报与每章状态落盘
 */
class ChapterWorkerTest {

    private static final String RAW_CHAPTER = "{\"chapterNo\":1,\"title\":\"第一章\",\"content\":\"正文内容\"}";
    private static final Path STORY_DIR = Paths.get("docs/workspace/stories/20260903-story-0001");

    @Mock
    private ForeshadowScheduleService foreshadowScheduleService;

    @Mock
    private LlmInvokeService llmInvokeService;

    @Mock
    private ChapterSummaryService chapterSummaryService;

    @Mock
    private LedgerAdjudicateService ledgerAdjudicateService;

    @Mock
    private ChapterMemoryService chapterMemoryService;

    @Mock
    private StyleStatService styleStatService;

    @Mock
    private QualityDebtService qualityDebtService;

    @Mock
    private BatchHealthService batchHealthService;

    @Mock
    private CandidateSampleService candidateSampleService;

    @Mock
    private QualityGate qualityGate;

    @Mock
    private ChapterCandidateService chapterCandidateService;

    @Mock
    private ChapterWritingPlanService chapterWritingPlanService;

    @Mock
    private StoryMemoryService storyMemoryService;

    @Mock
    private ConsistencyIndexService consistencyIndexService;

    @Mock
    private IStoryRepository storyRepository;

    /** 惰性分段规划：prompt 组装与规划执行均下沉到 plan 包服务，worker 只做编排与追加 */
    @Mock
    private ChapterPlanPromptService planPromptService;

    @Mock
    private ChapterPlanSegmentPlanner planSegmentPlanner;

    @Mock
    private cn.novel.yonren.domain.novel.service.armory.memory.StageExitReviewService stageExitReviewService;

    @Mock
    private cn.novel.yonren.domain.novel.service.armory.memory.StageReportService stageReportService;

    @Mock
    private cn.novel.yonren.domain.novel.service.armory.memory.FinaleReviewService finaleReviewService;

    @Mock
    private cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowSettlementService foreshadowSettlementService;

    /** 全书质量评分：每章调一次（触发门禁在服务内），此处仅需替身，不校验其内部行为 */
    @Mock
    private cn.novel.yonren.domain.novel.service.armory.memory.QualityReviewService qualityReviewService;

    /** 前缀总预算守门：无状态纯函数，用真实实现（spy）保持"块拼接语义"不变；
     *  其淘汰/截断规则由 PromptBudgetGuardTest 覆盖，此处不重复校验 */
    @org.mockito.Spy
    private cn.novel.yonren.domain.novel.service.armory.prompt.PromptBudgetGuard promptBudgetGuard =
            new cn.novel.yonren.domain.novel.service.armory.prompt.PromptBudgetGuard(
                    new cn.novel.yonren.domain.novel.config.PromptBudgetProperties());

    /** 卷链语义：用真实实现（spy）——章号所属卷的选取由 RollingOutlineServiceTest 覆盖 */
    @org.mockito.Spy
    private RollingOutlineService rollingOutlineService = new RollingOutlineService();

    @org.mockito.Spy
    private StoryProperties storyProperties = new StoryProperties();

    @Mock
    private WriterSampleService writerSampleService;

    @Mock
    private cn.novel.yonren.domain.novel.service.armory.node.BuildStageBlueprintNode blueprintNode;

    @InjectMocks
    private ChapterWorker chapterWorker;

    @BeforeEach
    void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);
        when(consistencyIndexService.rebuild(anyList(), any())).thenReturn(ConsistencyIndexEntity.builder().build());
        // retrieveWithOutcome 返回 record，Mockito 默认给 null（只有 List 才默认给空表），
        // 故必须显式桩成"未降级的无命中"——否则 worker 在取 hits() 时 NPE。
        // 全参用 any()：buildContentQuery 也是 mock，返回 null，用 anyString() 会匹配不上
        when(storyMemoryService.retrieveWithOutcome(any(), any(), any(), any(), any()))
                .thenReturn(StoryMemoryService.RecallOutcome.of(List.of()));
        when(qualityGate.auditEnabled()).thenReturn(false);
        when(qualityGate.auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any()))
                .thenReturn(GateResult.of(List.of(), 0, 0));
        when(chapterCandidateService.challengeWriting(any(), any(), any(), any(ChapterWritingPrompt.class), any(), any(), anyList(), any(), anyInt(), any(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(5));
        when(chapterMemoryService.buildSecrecyGuard(anyList(), any()))
                .thenReturn(ChapterMemoryService.NO_SECRECY);
        when(chapterMemoryService.buildMemoryBlocks(anyList(), any(), anyList(), anyList(), any(), any(), anyList(), any(), any())).thenReturn(List.of());
        var memory = new ChapterMemoryService(new cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowPriorityService());
        when(chapterMemoryService.ledgerBefore(anyList(), anyInt())).thenAnswer(
                inv -> memory.ledgerBefore(inv.getArgument(0), inv.getArgument(1)));
        when(chapterMemoryService.renderSummaryLedgerPrompt(anyList(), any(), anyString(), any())).thenReturn("");
        when(chapterMemoryService.buildForeshadowContextList(anyList(), anyInt())).thenReturn(List.of());
        when(chapterWritingPlanService.prepare(any(), any(), anyInt(), anyString(), anyList()))
                .thenReturn(new ChapterWritingPlan(List.of(writingSection(1, "交付药签"))));
        when(styleStatService.empty()).thenReturn(StyleStatEntity.builder().build());
        when(styleStatService.renderWarning(any())).thenReturn("");
        stubWritingReturn(RAW_CHAPTER);
        when(chapterSummaryService.summarizeWithDiagnostics(any(), any(), anyString(), anyInt(), anyString(), anyList(), any(), any()))
                .thenReturn(new ChapterSummaryService.SummaryResult(summary(1), null, null));
        when(storyRepository.createStoryDirectory()).thenReturn(STORY_DIR);
        // 批末体检：只报不动作，测试里固定返回"健康"结论（其自身逻辑由 BatchHealthServiceTest 覆盖）。
        // 用 any() 而非 anyList()：ctx.getStageBlueprints() 可能为 null，anyList() 不匹配 null
        // 注意：ChapterWorker 调的是 **7 参重载**（候选统计 + 结算台账 + 章目标 + 质量趋势），桩必须同元数，
        // 否则静默不匹配返回 null → 调用点 NPE。**改 assess 的元数时必须同步改这里。**
        // 排期打标：默认无排期表 ⇒ 无状态变化（与未启用排期时行为一致）
        when(foreshadowScheduleService.stamp(any(), any()))
                .thenReturn(ForeshadowScheduleService.StampResult.EMPTY);
        when(batchHealthService.assess(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new BatchHealthReport(0, List.of(), BatchHealthReport.Level.OK, List.of()));
        // 候选统计：默认无样本（stats.triggered=0 → 体检不产生候选指标）
        when(candidateSampleService.readStats(any()))
                .thenReturn(new cn.novel.yonren.domain.novel.service.armory.candidate.CandidateSampleService.CandidateStats(0, 0));
    }

    private void stubWritingReturn(String first, String... subsequent) {
        when(llmInvokeService.invokeWriting(any(), any(), any(ChapterWritingPrompt.class), anyMap()))
                .thenReturn(new LlmInvokeService.WritingCompletion(first, null, null),
                        java.util.Arrays.stream(subsequent)
                                .map(raw -> new LlmInvokeService.WritingCompletion(raw, null, null))
                                .toArray(LlmInvokeService.WritingCompletion[]::new));
    }

    private static ChapterWritingPlan.Section writingSection(int number, String events) {
        return new ChapterWritingPlan.Section("跟随沈砚", "他在药铺门口，手中没有药签。",
                List.of(new ChapterWritingPlan.Scene(number, events)));
    }

    @Test
    void generateAllSeparatesPlanningContextFromWriterAndReferenceQuery() throws Exception {
        var ctx = context(null);
        ctx.setStoryContext("下卷隐藏答案红色石匣");
        ctx.setPlanResidualViolations("相邻章将有人自认藏匣");
        when(chapterMemoryService.buildSecrecyGuard(anyList(), any()))
                .thenReturn(new ChapterMemoryService.SecrecyGuard(List.of("红色石匣"), "禁泄：红色石匣"));

        chapterWorker.generateAll(command(), ctx);

        var planning = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(chapterWritingPlanService).prepare(any(), any(), eq(1), planning.capture(), eq(List.of("红色石匣")));
        assertTrue(planning.getValue().contains("下卷隐藏答案红色石匣"));
        assertTrue(planning.getValue().contains("相邻章将有人自认藏匣"));

        var writer = ArgumentCaptor.forClass(ChapterWritingPrompt.class);
        var reference = org.mockito.ArgumentCaptor.forClass(cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext.class);
        verify(llmInvokeService, org.mockito.Mockito.atLeastOnce())
                .invokeWriting(any(), reference.capture(), writer.capture(), anyMap());
        for (ChapterWritingPrompt payload : writer.getAllValues()) {
            String prompt = payload.render();
            assertTrue(prompt.contains("交付药签"));
            assertFalse(prompt.contains("红色石匣"));
            assertFalse(prompt.contains("相邻章将有人自认藏匣"));
        }
        assertTrue(reference.getAllValues().stream().allMatch(r -> r.getChapterBrief().equals("交付药签")));
    }

    @Test
    void legacyMemoryLedgerBlocksAreAppendedOnlyOnce() throws Exception {
        when(chapterMemoryService.buildMemoryBlocks(anyList(), any(), any(), any(), any(), any(), anyList(), any(), any()))
                .thenReturn(List.of(
                        new cn.novel.yonren.domain.novel.service.armory.prompt.PromptBudgetGuard.Block(
                                "近章摘要", 3, true, "最近一次正文已经确认的事实"),
                        new cn.novel.yonren.domain.novel.service.armory.prompt.PromptBudgetGuard.Block(
                                ChapterMemoryService.LEDGER_BLOCK_LABEL, 4, true, "药签仍在柜中"),
                        new cn.novel.yonren.domain.novel.service.armory.prompt.PromptBudgetGuard.Block(
                                ChapterMemoryService.FORESHADOW_BLOCK_LABEL, 4, true, "旧约尚未兑现")));

        chapterWorker.generateAll(command(), context(null));

        var blocks = org.mockito.ArgumentCaptor.forClass(java.util.List.class);
        verify(promptBudgetGuard, atLeastOnce()).assembleChapterPrefix(anyInt(), blocks.capture());
        for (Object captured : blocks.getAllValues()) {
            var supplied = (List<cn.novel.yonren.domain.novel.service.armory.prompt.PromptBudgetGuard.Block>) captured;
            assertEquals(1, supplied.stream().filter(b -> ChapterMemoryService.LEDGER_BLOCK_LABEL.equals(b.label())).count());
            assertEquals(1, supplied.stream().filter(b -> ChapterMemoryService.FORESHADOW_BLOCK_LABEL.equals(b.label())).count());
            assertEquals(ChapterMemoryService.FORESHADOW_BLOCK_LABEL, supplied.get(supplied.size() - 1).label());
        }
    }

    @Test
    void directWriterContextSkipsMiddleModelAndKeepsSceneProse() throws Exception {
        storyProperties.setWriterContextMode(StoryProperties.WriterContextMode.DIRECT);
        var ctx = context(null);
        ctx.setChapterPlanAggregate(ChapterPlanAggregate.builder().storyId("story-1")
                .chapters(List.of(sceneItem(1))).build());
        ctx.setPlotStagnationNotices(java.util.Map.of(1, "本章落实借钥匙的结果", 2, "第二章的节奏提醒"));

        chapterWorker.generateAll(command(), ctx);

        verify(chapterWritingPlanService, never()).prepare(any(), any(), anyInt(), anyString(), anyList());
        var writer = ArgumentCaptor.forClass(ChapterWritingPrompt.class);
        var reference = ArgumentCaptor.forClass(cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext.class);
        verify(llmInvokeService, atLeastOnce())
                .invokeWriting(any(), reference.capture(), writer.capture(), anyMap());
        assertTrue(writer.getAllValues().stream().anyMatch(p -> p.render().contains("沈砚要借钥匙")));
        assertTrue(writer.getAllValues().stream().anyMatch(p -> p.render().contains("本章落实借钥匙的结果")));
        assertTrue(writer.getAllValues().stream().noneMatch(p -> p.render().contains("第二章的节奏提醒")));
        assertTrue(reference.getAllValues().stream().allMatch(p -> p.getChapterBrief().contains("沈砚要借钥匙")));
    }

    @Test
    void directWriterKeepsCastStateWhenOnlyTheStatusMatchesTheEdge() {
        storyProperties.setWriterContextMode(StoryProperties.WriterContextMode.DIRECT);
        when(chapterMemoryService.renderLedgerEdgeFacts(anyList(), any())).thenReturn("- 主角境界：炼气三层");
        var prior = ChapterSummaryEntity.builder().chapterNo(2)
                .characterStates(List.of(new ChapterSummaryEntity.StateEntry("沈砚", "炼气三层", null)))
                .build();
        var history = List.of(prior);
        var ledger = new ChapterMemoryService(new ForeshadowPriorityService()).ledgerBefore(history, 3);
        when(chapterMemoryService.ledgerBefore(history, 3)).thenReturn(ledger);

        var plan = chapterWorker.prepareWritingPlan(command().getStoryVO(), sceneItem(3), 3, "",
                ChapterMemoryService.NO_SECRECY, history, StoryContextEntity.builder().build(),
                java.util.Set.of(), List.of(), "");

        assertTrue(plan.sections().get(0).render().contains("沈砚：炼气三层"));
    }

    @Test
    void dialogueLineRatioDoesNotInstructTheNextWriter() {
        String medium = "「把门锁好。」\n".repeat(7) + "廊下空着。\n".repeat(3);
        String high = "「把门锁好。」\n".repeat(3) + "廊下空着。\n";
        String oneMedium = ChapterWorker.buildDirectStyleWarning(null, medium, null, 0);
        String twoMedium = ChapterWorker.buildDirectStyleWarning(null, medium, medium, 0);
        String oneHigh = ChapterWorker.buildDirectStyleWarning(null, high, null, 0);

        assertFalse(java.util.Objects.toString(oneMedium, "").contains("近章对白提醒"));
        assertFalse(java.util.Objects.toString(twoMedium, "").contains("对白行占比"));
        assertFalse(java.util.Objects.toString(oneHigh, "").contains("对白行占比"));
    }

    @Test
    void directWriterReceivesDeclaredAdvantageAtStartAndOnContinuation() {
        storyProperties.setWriterContextMode(StoryProperties.WriterContextMode.DIRECT);
        var storyVO = command().getStoryVO();
        var features = new cn.novel.yonren.domain.novel.model.valobj.StoryVO.StoryFeatures();
        features.setHasCheatMechanism(true);
        features.setCheatMechanismName("历书残页");
        features.setCheatUsageInterval(4);
        storyVO.setFeatures(features);
        var memory = new ChapterMemoryService(new ForeshadowPriorityService());

        for (int no : List.of(1, 8)) {
            List<ChapterSummaryEntity> history = no == 1 ? List.of() : List.of(
                    ChapterSummaryEntity.builder().chapterNo(7).build());
            when(chapterMemoryService.ledgerBefore(history, no)).thenReturn(memory.ledgerBefore(history, no));
            var plan = chapterWorker.prepareWritingPlan(storyVO, sceneItem(no), no, "",
                    ChapterMemoryService.NO_SECRECY, history, StoryContextEntity.builder().build(),
                    java.util.Set.of(), List.of(), "");

            assertTrue(plan.sections().get(0).render().contains("历书残页"));
        }
    }

    private static ChapterPlanItemEntity sceneItem(int no) {
        return ChapterPlanItemEntity.builder()
                .chapterNo(no)
                .title("第" + no + "章")
                .goal("本章目标")
                .schemaVersion(2)
                .characters(List.of("沈砚"))
                .scenes(List.of(new cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan(
                        "s-" + no, List.of("沈砚"), "沈砚要借钥匙", "管事说没带钥匙", List.of(),
                        "管事拒绝", "推进", List.of(), "药铺", null)))
                .build();
    }

    @Test
    void writeDraftSendsEachSectionAloneAndContinuesFromActualProse() throws Exception {
        var earlier = writingSection(1, "沈砚借钥匙，管事说没带。");
        var later = writingSection(2, "沈砚发现红色石匣，第一次知道管事偷了账本。");
        var story = StoryContextEntity.builder().theme("悬疑").outline("下一卷进盐仓").build();
        when(chapterMemoryService.tailByParagraph(eq("管事朝门口喊了一声。"), anyInt()))
                .thenReturn("管事朝门口喊了一声。");
        stubWritingReturn("{\"title\":\"借钥匙\",\"content\":\"管事朝门口喊了一声。\"}",
                            "{\"title\":\"找到匣子\",\"content\":\"沈砚拉开抽屉。\"}");
        var prompts = new java.util.HashMap<String, String>();

        var draft = chapterWorker.writeDraft(command(), item(1), story, 1, 2,
                new ChapterWritingPlan(List.of(earlier, later)), null, prompts, () -> {});

        var sent = ArgumentCaptor.forClass(ChapterWritingPrompt.class);
        verify(llmInvokeService, org.mockito.Mockito.times(2))
                .invokeWriting(any(), any(), sent.capture(), anyMap());
        assertFalse(sent.getAllValues().get(0).render().contains("红色石匣"));
        assertFalse(sent.getAllValues().get(1).render().contains("下一卷进盐仓"));
        assertTrue(sent.getAllValues().get(1).render().contains("管事朝门口喊了一声。"));
        assertTrue(sent.getAllValues().get(1).render().contains("红色石匣"));
        assertEquals("管事朝门口喊了一声。\n\n沈砚拉开抽屉。", draft.chapter().getContent());
        assertEquals("借钥匙", draft.chapter().getTitle());
        assertNull(draft.rewriteContext(ChapterManuscript.of(draft.chapter()), null).writerUserPrompt());
    }

    @ParameterizedTest
    @EnumSource(StoryProperties.WriterContextMode.class)
    void writingPayloadTracesFormatButRevisionInheritsOnlyTaskAndInjectedReferences(StoryProperties.WriterContextMode mode) {
        boolean direct = mode == StoryProperties.WriterContextMode.DIRECT;
        var properties = new StoryProperties();
        properties.setWriterContextMode(mode);
        properties.getRevise().setPatchEnabled(true);
        String original = direct ? "他收起钥匙。" : "他对过门牌号，把铜钥匙放在信封旁，等院里的人出来。".repeat(44);
        String output = direct ? "借钥匙\n\n" + original
                : com.alibaba.fastjson2.JSON.toJSONString(new ChapterContentEntity(1, "借钥匙", original));
        var gateway = org.mockito.Mockito.mock(LlmGateway.class);
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn(output, "{\"completed\":false,\"reason\":\"无可靠证据\"}");
        var worker = writerWithGateway(gateway, properties);
        var request = command();
        var item = sceneItem(1);
        var story = request.getStoryContextEntity();

        var first = issue("character", "只在人物确实误解来信时参考。\n【限定】不能把猜测改成确定事实。");
        first.setEvidence("他把药签交给了管事。");
        first.setSuggestion("可以继续保留不信任的反应。");
        var second = issue("aesthetic", "只省略重复的解释。");
        second.setEvidence("他已经核对过了。");
        second.setSuggestion("遇到新证据仍应写出判断变化。");
        var third = issue("pacing", "同一信息到第三个人时，确认可能有新用途。");
        third.setEvidence("她又问了一遍日期。");
        third.setSuggestion("不为赶进度删除新用途。");
        String feedback = ChapterWorker.renderReviewFeedback(List.of(first, second, third));
        String notes = "  以限知视角写交接。" + "甲".repeat(CreativeNotes.MAX_CHARS) + "超长末尾不可见  ";
        var plan = direct ? worker.prepareWritingPlan(request.getStoryVO(), item, 1, null,
                ChapterMemoryService.NO_SECRECY, story, java.util.Set.of(), List.of(), null,
                ChapterWorker.renderDirectExtraFeedback(item, List.of(), notes),
                new ChapterMemoryService(new ForeshadowPriorityService()).ledgerBefore(List.of(), 1))
                : new ChapterWritingPlan(List.of(writingSection(1, "沈砚要借钥匙")));
        var trace = new HashMap<String, String>();

        var draft = worker.writeDraft(request, item, story, 1, 1, plan, null, trace, () -> {});
        var frozen = draft.rewriteContext(ChapterManuscript.of(draft.chapter()), null);
        var issue = ChapterIssueEntity.builder().dimension("foreshadow").severity("BLOCKING")
                .description("核对认知边界").evidence("钥匙").build();
        var decision = new ChapterReviseService(gateway, new StyleStatService(), properties)
                .revise(request.getStoryVO(), item, draft.chapter().getContent(), List.of(issue),
                        null, null, null, 1, null, frozen).decision();

        var calls = ArgumentCaptor.forClass(LlmCall.class);
        verify(gateway, times(2)).complete(any(), calls.capture());
        LlmCall writingCall = calls.getAllValues().get(0);
        LlmCall revisionCall = calls.getAllValues().get(1);
        String sent = writingCall.getUserPrompt();
        String revised = revisionCall.getUserPrompt();
        String format = direct ? "直接输出纯文本，第一行写章节标题" : "请严格按照以下 JSON 格式输出：";
        String tail = "【语感切片】\n用停顿表现迟疑，而非补写背景。";
        assertEquals(ModelScene.CHAPTER_CONTENT, writingCall.getScene());
        assertEquals(sent, trace.get("chapter-1:user"));
        assertEquals(writingCall.getSystemPrompt(), trace.get("chapter-1:system"));
        assertEquals(writingCall.getSystemPrompt(), frozen.writerSystemPrompt());
        assertTrue(sent.contains(format));
        assertTrue(sent.indexOf(tail) < sent.indexOf(format),
                "Prefix-Cache-First：静态注入规则应前置到业务局面与输出格式之前");
        assertTrue(trace.containsKey("chapter-1:rule:语感切片"));
        assertTrue(frozen.writerUserPrompt().contains(tail));
        assertTrue(revised.contains(frozen.writerUserPrompt()));
        assertTrue(revised.contains("沈砚要借钥匙"));
        assertFalse(revised.contains(format));
        assertTrue(revised.contains(direct ? "坍缩稿完整重写" : "请严格按照以下 JSON 格式输出补丁"));
        assertEquals(ModelScene.CHAPTER_REVISE, revisionCall.getScene());
        assertEquals(direct ? "collapse-rewrite-第1章" : "patch-第1章", revisionCall.getLabel());
        assertTrue(revisionCall.getSystemPrompt().contains("审校修订员"));
        assertFalse(decision.isAccepted());
        if (direct) {
            String renderedNotes = sent.lines().filter(l -> l.startsWith("【作者创作要点】"))
                    .findFirst().orElseThrow().substring("【作者创作要点】".length());
            assertEquals(CreativeNotes.MAX_CHARS, renderedNotes.length());
            assertEquals(CreativeNotes.normalize(notes), renderedNotes);
            assertTrue(CreativeNotes.block(notes).contains("\n" + renderedNotes + "\n"));
            assertFalse(sent.contains("超长末尾不可见"));
            assertFalse(sent.contains(feedback));
            assertFalse(revised.contains(feedback));
        }
    }

    private static ChapterWorker writerWithGateway(LlmGateway gateway, StoryProperties properties) {
        var rules = new PromptRuleStrategy() {
            @Override
            public boolean supports(PromptScene scene, PromptContext ctx) {
                return scene == PromptScene.CHAPTER_CONTENT;
            }

            @Override
            public List<PromptRule> load(PromptScene scene, PromptContext ctx) {
                return List.of(new PromptRule("写手规则", "叙述限于在场人物所知。", PromptRule.InjectPosition.SYSTEM),
                        new PromptRule("语感切片", "用停顿表现迟疑，而非补写背景。", PromptRule.InjectPosition.USER_TAIL));
            }
        };
        var selector = new ReferenceSelectorProperties();
        selector.setEnabled(false);
        var references = new DynamicReferenceService(null, null, null, null, selector, null, null, null, null);
        var worker = new ChapterWorker();
        ReflectionTestUtils.setField(worker, "llmInvokeService", new LlmInvokeService(new PromptBuilder(List.of(rules)), gateway, references));
        ReflectionTestUtils.setField(worker, "chapterMemoryService", new ChapterMemoryService(new ForeshadowPriorityService()));
        ReflectionTestUtils.setField(worker, "storyProperties", properties);
        return worker;
    }

    @Test
    void writingPromptRetainsObjectFocusAndGenreLanguage() {
        var section = writingSection(1, "取药");
        String urban = chapterWorker.buildWritingPrompt(StoryContextEntity.builder()
                .theme("都市重生").style("年代成长").build(), null, 2, section, null, null, false, true);
        String fantasy = chapterWorker.buildWritingPrompt(StoryContextEntity.builder()
                .theme("仙侠修真").style("热血").build(), null, 2, section, null, null, false, true);

        assertTrue(urban.contains("【语言与语域契约】"));
        assertTrue(urban.contains("物品出现不等于需要外观特写"));
        assertTrue(urban.contains("当前人物有理由注意"));
        assertFalse(urban.contains("灵气、阵纹、符箓"));
        assertTrue(fantasy.contains("灵气、阵纹、符箓"));
    }

    @Test
    void planningContractUsesRelevantStructuredKnowledge() {
        String suspicion = "陈九看见了黑气，怀疑林长渊藏着东西。";
        String unrelated = "周管事得知粮价涨了。";
        var manuscript = new ChapterManuscript(1, "柴房", suspicion + unrelated);
        var summary = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(manuscript.hash())
                .characterStates(List.of(new ChapterSummaryEntity.StateEntry("陈九", "陈九确认铁片的来历", suspicion)))
                .characterEffects(List.of(
                        new CharacterEffect("陈九", CharacterEffect.Kind.BELIEF,
                                "林长渊藏了东西", CharacterEffect.State.SUSPECTED,
                                "林长渊藏着东西", suspicion, "亲眼看见黑气", null),
                        new CharacterEffect("周管事", CharacterEffect.Kind.KNOWLEDGE, "粮价",
                                CharacterEffect.State.ESTABLISHED, "粮价涨了", unrelated, "听商人说", null)))
                .pendingCharacterEffects(List.of(new CharacterEffect("陈九", CharacterEffect.Kind.KNOWLEDGE,
                        "铁片来历", CharacterEffect.State.ESTABLISHED, "铁片来自矿洞", "未能定位", "推断", null)))
                .build();
        CharacterStateProjector.bind(summary, manuscript, List.of());
        var item = ChapterPlanItemEntity.builder().chapterNo(2).title("矿柴").characters(List.of("陈九"))
                .suspenseBeat("陈九仍只怀疑林长渊藏着东西，没有见到铁片。").build();
        String prompt = chapterWorker.buildChapterContract(item, List.of(summary)).knowledgeBoundary();

        assertTrue(prompt.contains("BELIEF/SUSPECTED"));
        assertTrue(prompt.contains("亲眼看见黑气"));
        assertTrue(prompt.contains("UNRESOLVED 1 项"));
        assertFalse(prompt.contains("陈九确认铁片的来历"));
        assertFalse(prompt.contains("铁片来自矿洞"));
        assertFalse(prompt.contains("粮价涨了"));
    }

    @Test
    void observeDoesNotEnforceUnresolvedFactStop() throws Exception {
        var ctx = deliveryContext(Mode.OFF, new GenerationJob("observe-debt"));
        storyProperties.getNarrative().setMode(StoryProperties.NarrativeProperties.Mode.OBSERVE);
        var issue = ChapterIssueEntity.builder().severity("BLOCKING").dimension("consistency")
                .factEvidenceVerified(true).description("冲突").build();
        when(qualityGate.auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any()))
                .thenReturn(GateResult.of(List.of(issue), 0, 2), GateResult.of(List.of(), 0, 0));
        chapterWorker.generateAll(command(), ctx);
        verify(storyRepository, never()).saveUncommittedChapter(any(), any(), any(), any(), any(), anyString());
        verify(storyRepository, times(2)).commitChapter(any(), any(), any());
    }

    @Test
    void mechanicalDebtDoesNotStopApplyMode() throws Exception {
        var ctx = deliveryContext(Mode.OFF, new GenerationJob("mechanical-debt"));
        storyProperties.getNarrative().setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        var issue = ChapterIssueEntity.builder().severity("BLOCKING").dimension("opening")
                .description("开篇形式未对齐").build();
        when(qualityGate.auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any()))
                .thenReturn(GateResult.of(List.of(issue), 0, 2), GateResult.of(List.of(), 0, 0));
        chapterWorker.generateAll(command(), ctx);
        verify(storyRepository, never()).saveUncommittedChapter(any(), any(), any(), any(), any(), anyString());
        verify(storyRepository, times(2)).commitChapter(any(), any(), any());
    }

    @Test
    void verifiedFactConflictPreservesUncommittedDraftEvenWithDeliveryOff() throws Exception {
        var ctx = deliveryContext(Mode.OFF, new GenerationJob("verified-fact"));
        storyProperties.getNarrative().setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        var issue = ChapterIssueEntity.builder().severity("BLOCKING").dimension("consistency")
                .factEvidenceVerified(true).build();
        when(qualityGate.auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any()))
                .thenReturn(GateResult.of(List.of(issue), 0, 2));
        when(storyRepository.saveUncommittedChapter(any(), any(), any(), any(), any(), anyString()))
                .thenReturn(ctx.getRunDir().resolve("uncommitted/conflict.json"));
        AppException failure = assertThrows(AppException.class, () -> chapterWorker.generateAll(command(), ctx));
        assertTrue(failure.getInfo().contains("非正式草稿已保存"), failure.getInfo());
        assertEquals(GenerationJob.FACT_CONFLICT_UNRESOLVED, ctx.getJob().getCurrentStage());
        assertTrue(ctx.getChapterContents().isEmpty());
        verify(storyRepository, never()).commitChapter(any(), any(), any());
        verify(chapterSummaryService, never()).summarizeWithDiagnostics(any(), any(), any(), anyInt(), any(), any(), any(), any());
        verify(writerSampleService, never()).record(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void enforceDeliveryFailurePreservesDraftBeforeAnyOfficialSideEffect() throws Exception {
        var ctx = deliveryContext(Mode.ENFORCE, new GenerationJob("job-delivery-fail"));
        stubDeliveryGate(DeliveryReview.Status.ISSUE);
        Path draft = ctx.getRunDir().resolve("uncommitted/chapter-0001-test.json");
        when(storyRepository.saveUncommittedChapter(any(), any(), any(), any(), any(), anyString())).thenReturn(draft);

        AppException failure = assertThrows(AppException.class, () -> chapterWorker.generateAll(command(), ctx));

        assertTrue(failure.getInfo().contains("非正式草稿已保存"));
        assertTrue(failure.getInfo().contains("第 1 章重新续写"));
        assertEquals(GenerationJob.DELIVERY_REVIEW_FAILED, ctx.getJob().getCurrentStage());
        assertTrue(ctx.getChapterContents().isEmpty());
        verify(storyRepository).saveUncommittedChapter(eq(STORY_DIR), eq(ctx.getRunDir()), any(), any(), any(), anyString());
        verify(storyRepository, never()).commitChapter(any(), any(), any());
        verify(chapterSummaryService, never()).summarizeWithDiagnostics(any(), any(), anyString(), anyInt(), anyString(), anyList(), any(), any());
        verify(qualityDebtService, never()).settle(any(), any());
        verify(writerSampleService, never()).record(any(), any(), any(), any(), any(), any(), any());
        verify(styleStatService, never()).merge(any(), anyString(), anyString());
        verify(llmInvokeService, times(1)).invokeWriting(any(), any(), any(), anyMap());
    }

    @Test
    void enforceUnknownDoesNotTriggerCandidateOrSettleOldDebts() throws Exception {
        var ctx = deliveryContext(Mode.ENFORCE, new GenerationJob("job-delivery-unknown"));
        stubDeliveryGate(DeliveryReview.Status.UNKNOWN);
        when(storyRepository.saveUncommittedChapter(any(), any(), any(), any(), any(), anyString()))
                .thenReturn(ctx.getRunDir().resolve("uncommitted/unknown.json"));
        when(qualityGate.auditEnabled()).thenReturn(true);

        assertThrows(AppException.class, () -> chapterWorker.generateAll(command(), ctx));

        assertEquals(GenerationJob.DELIVERY_REVIEW_UNAVAILABLE, ctx.getJob().getCurrentStage());
        verify(chapterCandidateService, never()).challengeWriting(any(), any(), any(), any(ChapterWritingPrompt.class), any(), any(), anyList(), any(), anyInt(), any(), any(), any());
        verify(qualityDebtService, never()).settle(any(), any());
        verify(storyRepository, never()).commitChapter(any(), any(), any());
        verify(chapterSummaryService, never()).summarizeWithDiagnostics(any(), any(), anyString(), anyInt(), anyString(), anyList(), any(), any());
    }

    @Test
    void draftSaveFailureIsReportedWithoutPretendingTheDraftWasSaved() throws Exception {
        var ctx = deliveryContext(Mode.ENFORCE, new GenerationJob("job-draft-disk"));
        stubDeliveryGate(DeliveryReview.Status.ISSUE);
        when(storyRepository.saveUncommittedChapter(any(), any(), any(), any(), any(), anyString()))
                .thenThrow(new java.io.IOException("disk full"));

        AppException failure = assertThrows(AppException.class, () -> chapterWorker.generateAll(command(), ctx));

        assertTrue(failure.getInfo().contains("保全失败"));
        assertTrue(failure.getInfo().contains("disk full"));
        assertFalse(failure.getInfo().contains("非正式草稿已保存"));
        verify(storyRepository, never()).commitChapter(any(), any(), any());
    }

    @Test
    void summaryUsesOnlyTheMechanismVerdictBoundToTheFinalManuscript() throws Exception {
        var ctx = context(null);
        when(qualityGate.auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    var manuscript = ChapterManuscript.of(inv.getArgument(2));
                    var reviewed = manuscript.chapterNo() == 1 ? manuscript
                            : new ChapterManuscript(2, manuscript.title(), "已经被替换的旧稿");
                    String evidence = manuscript.chapterNo() == 1 ? "正文内容" : "已经被替换的旧稿";
                    return GateResult.of(List.of(), 0, 0).withMechanismUsageReview(
                            MechanismUsageReview.bind(reviewed, MechanismUsageReview.Status.USED, evidence));
                });
        when(chapterSummaryService.summarizeWithDiagnostics(any(), any(), anyString(), anyInt(), anyString(), anyList(), any(), any()))
                .thenAnswer(inv -> {
                    var summary = summary(inv.getArgument(3));
                    summary.setCheatMechanismUsed(false);
                    return new ChapterSummaryService.SummaryResult(summary, null, null);
                });

        chapterWorker.generateAll(command(), ctx);

        assertEquals(Boolean.TRUE, ctx.getChapterSummaries().get(0).getCheatMechanismUsed());
        assertEquals("正文内容", ctx.getChapterSummaries().get(0).getCheatMechanismEvidence());
        assertNull(ctx.getChapterSummaries().get(1).getCheatMechanismUsed());
        assertNull(ctx.getChapterSummaries().get(1).getCheatMechanismEvidence());
    }

    @Test
    void priorCommittedChapterSurvivesTheNextUnverifiedChapter() throws Exception {
        var ctx = deliveryContext(Mode.ENFORCE, new GenerationJob("job-second-fails"));
        when(qualityGate.auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any()))
                .thenAnswer(inv -> deliveryGate(inv.getArgument(1), inv.getArgument(2),
                        (int) inv.getArgument(5) == 1 ? DeliveryReview.Status.PASS : DeliveryReview.Status.ISSUE, true));
        when(chapterSummaryService.summarizeWithDiagnostics(any(), any(), anyString(), anyInt(), anyString(), anyList(), any(), any()))
                .thenAnswer(inv -> new ChapterSummaryService.SummaryResult(summary(inv.getArgument(3)), null, null));
        when(storyRepository.saveUncommittedChapter(any(), any(), any(), any(), any(), anyString()))
                .thenReturn(ctx.getRunDir().resolve("uncommitted/chapter-0002.json"));

        assertThrows(AppException.class, () -> chapterWorker.generateAll(command(), ctx));

        assertEquals(1, ctx.getChapterContents().size());
        assertEquals(1, ctx.getChapterContents().get(0).getChapterNo());
        assertEquals(1, ctx.getChapterSummaries().size());
        verify(storyRepository, times(1)).commitChapter(eq(STORY_DIR), any(), any());
        verify(chapterSummaryService, times(1)).summarizeWithDiagnostics(any(), any(), anyString(), anyInt(), anyString(), anyList(), any(), any());
        assertEquals(2, ctx.getJob().getCurrentChapter(), "当前尝试章不是已提交章数");
        ArgumentCaptor<ChapterManuscript> saved = ArgumentCaptor.forClass(ChapterManuscript.class);
        verify(storyRepository).saveUncommittedChapter(any(), any(), saved.capture(), any(), any(), anyString());
        assertEquals(2, saved.getValue().chapterNo());
    }

    @Test
    void finalCandidateSwapCannotReuseOriginalDeliveryPass() throws Exception {
        var ctx = deliveryContext(Mode.ENFORCE, null);
        stubDeliveryGate(DeliveryReview.Status.PASS);
        when(chapterCandidateService.challengeWriting(any(), any(), any(), any(ChapterWritingPrompt.class), any(), any(), anyList(), any(), anyInt(), any(), any(), any()))
                .thenAnswer(inv -> {
                    ChapterContentEntity chapter = inv.getArgument(4);
                    chapter.setContent("候选只有宣布成功。");
                    return inv.getArgument(5);
                });
        when(storyRepository.saveUncommittedChapter(any(), any(), any(), any(), any(), anyString()))
                .thenReturn(ctx.getRunDir().resolve("uncommitted/stale.json"));

        AppException failure = assertThrows(AppException.class, () -> chapterWorker.generateAll(command(), ctx));

        assertTrue(failure.getInfo().contains("DELIVERY_VERSION_MISMATCH"));
        verify(storyRepository, never()).commitChapter(any(), any(), any());
    }

    @Test
    void generationSharesChapterLedgerAndSummarizesTheAdoptedCandidate() throws Exception {
        var ctx = context(null);
        var firstLedger = new ChapterMemoryService(new ForeshadowPriorityService()).ledgerBefore(List.of(), 1);
        when(chapterMemoryService.ledgerBefore(anyList(), eq(1))).thenReturn(firstLedger);
        when(chapterSummaryService.summarizeWithDiagnostics(any(), any(), anyString(), anyInt(), anyString(), anyList(), any(), any()))
                .thenAnswer(inv -> new ChapterSummaryService.SummaryResult(summary(inv.getArgument(3)), null, null));
        when(qualityGate.auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    var metrics = inv.getArgument(9, cn.novel.yonren.domain.novel.service.armory.quality.ChapterTextMetrics.class);
                    metrics.effectiveChars(inv.getArgument(2, ChapterContentEntity.class).getContent());
                    return GateResult.of(List.of(), 1, 0);
                });
        String candidate = "“钥匙找到了。”\n门外还有脚印。";
        when(chapterCandidateService.challengeWriting(any(), any(), any(), any(), any(), any(),
                anyList(), any(), eq(1), any(), any(), any())).thenAnswer(inv -> {
                    inv.getArgument(4, ChapterContentEntity.class).setContent(candidate);
                    return inv.getArgument(5);
                });

        chapterWorker.generateAll(command(), ctx);

        verify(chapterMemoryService).ledgerBefore(anyList(), eq(1));
        verify(qualityGate).auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), eq(1), any(), any(),
                org.mockito.ArgumentMatchers.same(firstLedger), any());
        verify(chapterCandidateService).challengeWriting(any(), any(), any(), any(), any(), any(),
                anyList(), any(), eq(1), any(), org.mockito.ArgumentMatchers.same(firstLedger), any());
        var prior = ArgumentCaptor.forClass(ChapterManuscript.class);
        var selected = ArgumentCaptor.forClass(ChapterManuscript.class);
        verify(writerSampleService, org.mockito.Mockito.atLeastOnce()).recordCandidateChange(
                any(), any(), prior.capture(), selected.capture());
        assertEquals("正文内容", prior.getAllValues().get(0).content());
        assertEquals(candidate, selected.getAllValues().get(0).content());
        verify(chapterMemoryService).renderSummaryLedgerPrompt(anyList(), any(), eq(candidate),
                org.mockito.ArgumentMatchers.same(firstLedger));
        var summary = ctx.getChapterSummaries().get(0);
        assertEquals(11, summary.getValidChars());
        assertEquals(0.5, summary.getDialogueRatio());
        assertEquals(1, summary.getDialogueUtterances());
    }

    @Test
    void observeUnknownIsVisibleButNotAContentDebtOrQualifiedSample() throws Exception {
        var ctx = deliveryContext(Mode.OBSERVE, null);
        stubDeliveryGate(DeliveryReview.Status.UNKNOWN);
        when(qualityGate.auditEnabled()).thenReturn(true);
        chapterWorker.generateAll(command(), ctx);

        assertEquals(2, ctx.getChapterContents().size());
        verify(storyRepository, times(2)).recordDeliveryReview(any(), any(), any(), any(), any());
        verify(storyRepository, times(2)).commitChapter(any(), any(), any());
        verify(qualityDebtService, never()).settle(any(), any());
        verify(writerSampleService, never()).record(any(), any(), any(), any(), any(), any(), any());
        verify(styleStatService, never()).extractFingerprints(anyString());
        verify(chapterCandidateService, never()).challengeWriting(any(), any(), any(), any(ChapterWritingPrompt.class), any(), any(), anyList(), any(), anyInt(), any(), any(), any());
    }

    @Test
    void conflictingAuditConfigurationFailsBeforeAnyGeneration() {
        storyProperties.getCausality().setAuditMode(Mode.ENFORCE);
        storyProperties.getAudit().setEnabled(false);
        assertThrows(IllegalArgumentException.class, () -> chapterWorker.generateAll(command(), context(null)));
        verify(llmInvokeService, never()).invokeWriting(any(), any(), any(), anyMap());
    }

    private DefaultArmoryFactory.DynamicContext deliveryContext(Mode mode, GenerationJob job) {
        storyProperties.getCausality().setAuditMode(mode);
        var ctx = context(job);
        ctx.setStoryDir(STORY_DIR);
        ctx.setRunDir(STORY_DIR.resolve("generation-records/run-0001"));
        for (var plan : ctx.getChapterPlanAggregate().getChapters()) plan.setKeyEvents(List.of("交付药签"));
        return ctx;
    }

    private void stubDeliveryGate(DeliveryReview.Status status) {
        when(qualityGate.auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any()))
                .thenAnswer(inv -> deliveryGate(inv.getArgument(1), inv.getArgument(2), status,
                        storyProperties.getCausality().getAuditMode() == Mode.ENFORCE));
    }

    private static GateResult deliveryGate(ChapterPlanItemEntity plan, ChapterContentEntity chapter,
                                           DeliveryReview.Status status, boolean enforce) {
        var request = new DeliveryReviewPolicy.Request(DeliveryReviewPolicy.contract(plan), ChapterManuscript.of(chapter), enforce);
        DeliveryReview report;
        if (status == DeliveryReview.Status.UNKNOWN) {
            report = DeliveryReviewPolicy.unavailable(request, "缺少可靠的核验结果");
        } else {
            var issue = status == DeliveryReview.Status.ISSUE;
            var check = new CausalVerdict(null, issue ? CausalVerdict.Status.ISSUE : CausalVerdict.Status.PASS,
                    chapter.getContent(), null, issue ? "正文仅有结果，没有计划承诺的交接过程" : "正文已交代交接过程",
                    issue ? "只补齐交接和确认的必要过程" : null,
                    issue ? CausalVerdict.FailureType.RESULT_WITHOUT_CAUSE : null,
                    null, null, null, null, "event:1", "keyEvents[0]", "交付药签");
            report = DeliveryReviewPolicy.consume(request, List.of(check));
        }
        return GateResult.of(DeliveryReviewPolicy.blockingIssues(report), 0, 0).withDeliveryReview(report);
    }

    @Test
    void ledgerBudgetBreachDisablesForeshadowModelAndStillCommitsCurrentChapter() throws Exception {
        var job = new GenerationJob("ledger-budget-breach");
        var ctx = context(job);
        when(ledgerAdjudicateService.adjudicate(any(), any(), anyString())).thenAnswer(invocation -> {
            assertTrue(job.requestBudgetExceeded());
            return 0;
        });

        chapterWorker.generateAll(command(), ctx);

        var manuscript = ArgumentCaptor.forClass(ChapterManuscript.class);
        var chapter = ArgumentCaptor.forClass(ChapterContentEntity.class);
        var state = ArgumentCaptor.forClass(ChapterCommitState.class);
        var order = org.mockito.Mockito.inOrder(ledgerAdjudicateService, storyRepository);
        order.verify(ledgerAdjudicateService).adjudicate(any(), any(), eq("正文内容"));
        order.verify(ledgerAdjudicateService).adjudicateForeshadows(
                any(), any(), manuscript.capture(), anyList(), any(), eq(false));
        order.verify(storyRepository).commitChapter(eq(STORY_DIR), chapter.capture(), state.capture());
        assertEquals(1, chapter.getValue().getChapterNo());
        assertEquals(ChapterManuscript.of(chapter.getValue()), manuscript.getValue());
        assertEquals(1, state.getValue().summaries().size());
        assertEquals(manuscript.getValue().hash(), state.getValue().summaries().get(0).getManuscriptHash());
        verify(llmInvokeService).invokeWriting(any(), any(), any(ChapterWritingPrompt.class), anyMap());
    }

    @Test
    void batchHealthWaitsForOutstandingQualityReview() throws Exception {
        var ctx = context(new GenerationJob("quality-window"));
        var window = new java.util.concurrent.CompletableFuture<Void>();
        var submitted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.Executor direct = Runnable::run;
        org.springframework.test.util.ReflectionTestUtils.setField(chapterWorker, "qualityReviewExecutor", direct);
        when(qualityReviewService.reviewWindowAsync(any(), any(), any(), eq(1), eq(direct), eq(ctx.getJob())))
                .thenReturn(java.util.concurrent.CompletableFuture.completedFuture(null));
        when(qualityReviewService.reviewWindowAsync(any(), any(), any(), eq(2), eq(direct), eq(ctx.getJob())))
                .thenAnswer(inv -> {
                    submitted.countDown();
                    return window;
                });
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var batch = worker.submit(() -> {
                chapterWorker.generateAll(command(), ctx);
                return null;
            });
            assertTrue(submitted.await(5, java.util.concurrent.TimeUnit.SECONDS));
            org.mockito.Mockito.verifyNoInteractions(batchHealthService);
            window.complete(null);
            batch.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertNotNull(ctx.getJob().getLastHealthReport());
        } finally {
            window.complete(null);
            worker.shutdownNow();
        }
    }

    @Test
    void generateAll_jobNull_generatesAllChapters_noStatusPersistence() throws Exception {
        DefaultArmoryFactory.DynamicContext ctx = context(null);

        chapterWorker.generateAll(command(), ctx);

        assertEquals(2, ctx.getChapterContents().size());
        assertEquals(2, ctx.getChapterSummaries().size());
        verify(llmInvokeService, times(2)).invokeWriting(any(), any(), any(), anyMap());
        verify(storyRepository, never()).writeJobStatus(any(), any());
        // 接线校验：每章完成后必须叫一次全书质量评分（"每 N 章评一次"的门禁在服务内部，
        // worker 侧只管逐章调用）。此处只验调用次数与参数形状，评分内容由 QualityReviewServiceTest 覆盖。
        verify(qualityReviewService, times(2)).reviewWindow(any(), any(), any(), anyInt());
    }

    @Test
    void generateAll_planAdjustmentRequired_stopsAfterCurrentChapterAndKeepsCommit() throws Exception {
        // 计划与事实冲突不是写作缺陷：当前章照常提交，但不继续消耗后续章节。
        when(qualityGate.auditEnabled()).thenReturn(true);
        when(qualityGate.auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any()))
                .thenAnswer(inv -> GateResult.of(List.of(), 0, 0)
                        .withPlanAdjustmentRequired("冻结事实中没有药签"));
        GenerationJob job = new GenerationJob("job-plan-conflict");
        DefaultArmoryFactory.DynamicContext ctx = context(job);

        chapterWorker.generateAll(command(), ctx);

        assertEquals(1, ctx.getChapterContents().size(), "计划需调整时应停在当前章，不再生成下一章");
        assertEquals(GenerationJob.PLAN_ADJUSTMENT_REQUIRED, job.getCurrentStage());
        assertEquals(1, job.getCurrentChapter());
        assertEquals(2, job.getTotalChapters());
        assertTrue(job.getErrorMessage().contains("冻结事实中没有药签"));
        verify(chapterCandidateService, never()).challengeWriting(
                any(), any(), any(), any(ChapterWritingPrompt.class), any(), any(), anyList(), any(), anyInt(), any(), any(), any());
        verify(llmInvokeService, times(1)).invokeWriting(any(), any(), any(), anyMap());
        verify(storyRepository, times(1)).commitChapter(eq(STORY_DIR), any(), any(ChapterCommitState.class));
    }

    @Test
    void cancellationAfterMalformedDraftStopsBeforeAnotherWriterCall() throws Exception {
        var job = new GenerationJob("cancel-before-writer-retry");
        when(llmInvokeService.invokeWriting(any(), any(), any(ChapterWritingPrompt.class), anyMap())).thenAnswer(inv -> {
            job.requestCancel();
            return new LlmInvokeService.WritingCompletion("", null, null);
        });
        assertThrows(java.util.concurrent.CancellationException.class, () -> chapterWorker.generateAll(command(), context(job)));
        verify(llmInvokeService).invokeWriting(any(), any(), any(), anyMap());
        verify(storyRepository, never()).commitChapter(any(), any(), any());
    }

    @Test
    void generateAll_cancelBeforeFirstChapter_generatesZeroChapters() throws Exception {
        GenerationJob job = new GenerationJob("job-1");
        job.requestCancel();
        DefaultArmoryFactory.DynamicContext ctx = context(job);
        ctx.setChapterStateCommitted(true);
        ctx.setStageBlueprintsChangedAfterCommit(true);

        chapterWorker.generateAll(command(), ctx);

        assertTrue(ctx.getChapterContents().isEmpty(), "取消已受理时不应生成任何章节");
        assertFalse(ctx.isChapterStateCommitted());
        assertFalse(ctx.isStageBlueprintsChangedAfterCommit());
        verify(llmInvokeService, never()).invokeWriting(any(), any(), any(), anyMap());
        verify(storyRepository, never()).writeJobStatus(any(), any());
    }

    @Test
    void generateAll_cancelAfterFirstChapter_generatesExactlyOneChapter() throws Exception {
        GenerationJob job = new GenerationJob("job-2");
        when(chapterSummaryService.summarizeWithDiagnostics(any(), any(), anyString(), anyInt(), anyString(), anyList(), any(), any()))
                .thenAnswer(invocation -> {
                    job.requestCancel();
                    return new ChapterSummaryService.SummaryResult(summary(1), null, null);
                });
        DefaultArmoryFactory.DynamicContext ctx = context(job);

        chapterWorker.generateAll(command(), ctx);

        assertEquals(1, ctx.getChapterContents().size(), "取消信号置位后应完成当前章即停");
        verify(llmInvokeService, times(1)).invokeWriting(any(), any(), any(), anyMap());
        verify(storyRepository, times(1)).commitChapter(eq(STORY_DIR), any(), any(ChapterCommitState.class));
        verify(storyRepository, times(1)).writeJobStatus(eq(STORY_DIR), same(job));
        assertEquals(Integer.valueOf(1), job.getCurrentChapter());
    }

    @Test
    void generateAll_jobPresent_reportsProgressAndPersistsStatusPerChapter() throws Exception {
        GenerationJob job = new GenerationJob("job-3");
        DefaultArmoryFactory.DynamicContext ctx = context(job);

        chapterWorker.generateAll(command(), ctx);

        assertEquals("CHAPTER_GENERATION", job.getCurrentStage());
        assertEquals(Integer.valueOf(2), job.getCurrentChapter());
        assertEquals(Integer.valueOf(2), job.getTotalChapters());
        assertEquals("20260903-story-0001", job.getStoryDirName());
        assertEquals(2, job.getChapterDurations().size());
        verify(storyRepository, times(2)).writeJobStatus(eq(STORY_DIR), same(job));
    }

    @Test
    void generateAll_lazySegmentPlanning_plansNextSegmentAtBoundary() throws Exception {
        // 首段 1-2 章已预规划，批次 4 章：生成推进到第 3 章时用最新记忆惰性规划 3-4 段
        stubWritingReturn(RAW_CHAPTER);
        when(chapterSummaryService.summarizeWithDiagnostics(any(), any(), anyString(), anyInt(), anyString(), anyList(), any(), any()))
                .thenAnswer(invocation -> new ChapterSummaryService.SummaryResult(summary(invocation.getArgument(3, Integer.class)), null, null));
        when(planPromptService.buildPlanPrompt(any(), eq(3), eq(4), any(), eq(true), any(), any()))
                .thenReturn("segment-2-plan-prompt");
        ChapterPlanAggregate segment2Plan = ChapterPlanAggregate.builder()
                .chapters(new java.util.ArrayList<>(List.of(
                        plannedItem(3), plannedItem(4))))
                .build();

        ArmoryCommandEntity command = ArmoryCommandEntity.builder()
                .storyVO(new StoryVO())
                .storyContextEntity(StoryContextEntity.builder()
                        .theme("都市异能").style("逆袭打脸爽文").chapterCount(4).build())
                .build();
        var first = StageBlueprintEntity.builder().stageNo(1).startChapter(1).endChapter(2).build();
        var next = StageBlueprintEntity.builder().stageNo(2).startChapter(3).endChapter(4).build();
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterPlanAggregate(ChapterPlanAggregate.builder()
                        .storyId("story-1")
                        .chapters(new java.util.ArrayList<>(List.of(item(1), item(2))))
                        .build())
                .stageBlueprints(List.of(first))
                .planSegments(List.of(new RollingOutlineService.StageSegment(1, 2, first),
                        new RollingOutlineService.StageSegment(3, 4, null)))
                .plannedSegmentEnd(2)
                .plannedChapterCount(2)
                .usedPromptMap(new HashMap<>())
                .build();

        when(blueprintNode.prepareStageAt(command, ctx, 2)).thenAnswer(invocation -> {
            assertTrue(ctx.isChapterStateCommitted());
            assertEquals(2, ctx.getChapterSummaries().size());
            ctx.setStageBlueprints(List.of(first, next));
            return next;
        });
        // 段规划经规划执行器（与链式路径同一实现）：打桩并验证调用契约
        when(planSegmentPlanner.planSegment(any(), any(), anyString(), eq(3), eq(4), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new ChapterPlanSegmentPlanner.PlannedSegment("segment-2-raw", segment2Plan, null));

        chapterWorker.generateAll(command, ctx);

        verify(planSegmentPlanner, times(1)).planSegment(any(), any(), anyString(), eq(3), eq(4), any(), any(), any(), any(), any(), any(), any());

        // 4 章全部生成（首段 2 章 + 惰性规划段 2 章），段计划已合并进整批计划
        assertEquals(4, ctx.getChapterContents().size());
        assertEquals(4, ctx.getChapterSummaries().size());
        assertEquals(4, ctx.getChapterPlanAggregate().getChapters().size());
        assertEquals(4, ctx.getPlannedSegmentEnd());
        // 惰性规划恰好一次：prompt 组装（含段边界与末段 finale 标记参数）
        var order = org.mockito.Mockito.inOrder(storyRepository, blueprintNode, planPromptService);
        order.verify(storyRepository, times(2)).commitChapter(eq(STORY_DIR), any(), any());
        order.verify(blueprintNode).prepareStageAt(command, ctx, 2);
        assertEquals(next, ctx.getPlanSegments().get(1).blueprint());
        order.verify(planPromptService).ensureMainLineWindow(command, ctx, ctx.getPlanSegments().get(1));
        order.verify(planPromptService).buildPlanPrompt(any(), eq(3), eq(4), same(next), eq(true), any(), any());
        // 内容生成 4 次（4 章正文；段规划走 planner 桩，不占内容调用次数）
        verify(llmInvokeService, times(4)).invokeWriting(any(), any(), any(), anyMap());
    }

    @Test
    void stageBindingSplitsOnlyThePendingPartAndPreservesSingleChapterPlanning() {
        var next = StageBlueprintEntity.builder().stageNo(2).startChapter(11).endChapter(12).build();
        var past = new RollingOutlineService.StageSegment(1, 10, null);
        var segments = new java.util.ArrayList<>(List.of(past, new RollingOutlineService.StageSegment(11, 20, null)));
        ChapterWorker.bindPendingSegments(segments, 10, next);
        assertEquals(List.of(past, new RollingOutlineService.StageSegment(11, 12, next),
                new RollingOutlineService.StageSegment(13, 20, null)), segments);
        var singles = new java.util.ArrayList<>(List.of(new RollingOutlineService.StageSegment(11, 11, null),
                new RollingOutlineService.StageSegment(12, 12, null)));
        ChapterWorker.bindPendingSegments(singles, 10, next);
        assertEquals(List.of(new RollingOutlineService.StageSegment(11, 11, next),
                new RollingOutlineService.StageSegment(12, 12, next)), singles);
    }

    @Test
    void generateAll_finaleAuditFailed_appendReworkWindow_andNotDeclareComplete() throws Exception {
        // 收官蓝图：EPILOGUE + finalVolumeDeclared + beats 已清 + 退出条件全 MET → isStoryComplete=true
        StageBlueprintEntity blueprint = StageBlueprintEntity.builder()
                .stageNo(5)
                .startChapter(1)
                .endChapter(1)
                .storyPhase("EPILOGUE")
                .finalVolumeDeclared(true)
                .completedFinaleBeats(List.of("平定兽潮"))
                .remainingFinaleBeats(new java.util.ArrayList<>())
                .exitConditions(List.of("兽潮平息"))
                .exitResults(List.of(new StageBlueprintEntity.ExitConditionResult(
                        "兽潮平息", true, 1, "兽潮退去", null)))
                .build();
        ChapterPlanAggregate plan = ChapterPlanAggregate.builder()
                .storyId("story-1")
                .chapters(new java.util.ArrayList<>(List.of(
                        ChapterPlanItemEntity.builder().chapterNo(1)
                                .chapterType(cn.novel.yonren.types.enums.ChapterType.FINALE).build())))
                .build();
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterPlanAggregate(plan)
                .stageBlueprints(new java.util.ArrayList<>(List.of(blueprint)))
                .maxChapterCount(100)
                .usedPromptMap(new HashMap<>())
                .build();

        // 终局审查：不通过、0 轮返工 → 触发写回末卷返工
        when(finaleReviewService.review(any(), any(), any(), any(), any())).thenReturn(
                cn.novel.yonren.domain.novel.model.entity.FinaleAuditEntity.builder()
                        .overallPass(false)
                        .forcedClose(false)
                        .reworkTasks(List.of("收束灾后世界状态"))
                        .dimensions(List.of(cn.novel.yonren.domain.novel.model.entity.FinaleAuditEntity.DimensionResult.builder()
                                .dimension("WORLD_STATE").met(false).note("灾后未收束").build()))
                        .build());

        chapterWorker.generateAll(command(), ctx);

        // 拒绝宣告完结：未把返工头寸写尽前不停止，追加 REPENT_BATCH(3) 个返工章
        assertEquals(1 + 3, ctx.getChapterPlanAggregate().getChapters().size());
        // 返工轮数 +1、缺口注入新窗口的 remainingFinaleBeats
        assertEquals(1, blueprint.getFinaleAudit().getReworkCount());
        StageBlueprintEntity rework = ctx.getStageBlueprints().get(1);
        assertEquals(Integer.valueOf(2), rework.getStartChapter());
        assertEquals(Integer.valueOf(4), rework.getEndChapter());
        assertEquals(List.of("收束灾后世界状态"), rework.getRemainingFinaleBeats());
        assertTrue(rework.getRemainingFinaleBeats().isEmpty() == Boolean.FALSE);
        verify(finaleReviewService, times(1)).review(any(), any(), any(), any(), any());
    }

    @Test
    void generateAll_unresolvedLengthIssueNoLongerRejects_persistsAndRecordsDebt() throws Exception {
        // 字数不足不再拒收（拒收只会逼模型注水）：章节正常落盘，未闭环问题记为质量债
        when(qualityGate.auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any()))
                .thenReturn(GateResult.of(List.of(ChapterIssueEntity.builder().dimension("length").severity("BLOCKING").build()), 0, 0));
        DefaultArmoryFactory.DynamicContext ctx = context(null);

        chapterWorker.generateAll(command(), ctx);

        verify(storyRepository, times(2)).commitChapter(eq(STORY_DIR), any(), any(ChapterCommitState.class));
        verify(chapterSummaryService, times(2)).summarizeWithDiagnostics(any(), any(), anyString(), anyInt(), anyString(), anyList(), any(), any());
    }

    @Test
    void repeatedContentKeyCannotReplaceCompleteBodyWithAShortFragment() {
        String complete = "苏尘核对药签，确认根须完好后把青纹兰送到丹房。".repeat(55);
        String raw = "{\"chapterNo\":1,\"title\":\"原题\",\"content\":"
                + com.alibaba.fastjson2.JSON.toJSONString(complete) + ",\"content\":\"短片段\"}";
        stubWritingReturn(raw);
        ChapterPlanItemEntity item = ChapterPlanItemEntity.builder().chapterNo(1).title("计划标题").build();
        var request = command();
        var chapter = chapterWorker.writeDraft(request, item, request.getStoryContextEntity(), 1, 1,
                new ChapterWritingPlan(List.of(writingSection(1, "计划"))), null, new HashMap<>(), () -> {}).chapter();
        assertEquals(complete, chapter.getContent());
        assertEquals("计划标题", chapter.getTitle());
    }

    @Test
    void generateAll_recordsDensitySignalsOnSummary() throws Exception {
        // 密度信号机械入账：摘要携带 validChars/keyEventCount，供规划层判断供给是否太稀
        when(qualityGate.auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any()))
                .thenReturn(GateResult.of(List.of(), 0, 0));
        when(chapterSummaryService.summarizeWithDiagnostics(any(), any(), anyString(), anyInt(), anyString(), anyList(), any(), any()))
                .thenAnswer(inv -> new ChapterSummaryService.SummaryResult(ChapterSummaryEntity.builder()
                        .chapterNo(inv.getArgument(3)).summary("摘要").build(), null, null));
        DefaultArmoryFactory.DynamicContext ctx = context(null);

        chapterWorker.generateAll(command(), ctx);

        List<ChapterSummaryEntity> summaries = ctx.getChapterSummaries();
        assertEquals(2, summaries.size());
        for (ChapterSummaryEntity s : summaries) {
            assertEquals(4, s.getValidChars().intValue(), "有效字数应机械统计自正文");
            assertEquals(0, s.getKeyEventCount().intValue(), "计划未给关键事件时应记 0");
        }
        // 账本挂起裁决必须逐章调用（在摘要落盘前），否则本章记忆前缀拿不到救回的事实
        verify(ledgerAdjudicateService, times(2)).adjudicate(any(), any(), anyString());
    }

    @Test
    void generateAll_bindsManuscriptHashAndRejectsUnlocatableCharacterEvidence() throws Exception {
        // 人物状态增量必须绑定到具体正文版本；定位不到证据的条目转 pending，不进权威状态。
        when(qualityGate.auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any()))
                .thenReturn(GateResult.of(List.of(), 0, 0));
        when(chapterSummaryService.summarizeWithDiagnostics(any(), any(), anyString(), anyInt(), anyString(), anyList(), any(), any()))
                .thenAnswer(inv -> new ChapterSummaryService.SummaryResult(ChapterSummaryEntity.builder()
                        .chapterNo(inv.getArgument(3)).summary("摘要")
                        .characterEffects(new java.util.ArrayList<>(List.of(
                                new cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect(
                                        "角色甲",
                                        cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.Kind.GOAL,
                                        "复仇", cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.State.ESTABLISHED,
                                        "向宗门复仇", "正文里根本不存在的句子", null, null))))
                        .build(), null, null));
        DefaultArmoryFactory.DynamicContext ctx = context(null);

        chapterWorker.generateAll(command(), ctx);

        for (ChapterSummaryEntity s : ctx.getChapterSummaries()) {
            assertNotNull(s.getManuscriptHash(), "摘要必须携带本章正文哈希，否则人物增量无法确认来源");
            assertFalse(s.getManuscriptHash().isBlank());
            assertTrue(s.getCharacterEffects() == null || s.getCharacterEffects().isEmpty(),
                    "证据无法在正文定位的条目不得进入权威人物状态");
            assertNotNull(s.getPendingCharacterEffects(), "被拒条目应隔离到 pending 供核对");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void generateAll_mechanicalStyleMinor_isRecordedAsDebt() throws Exception {
        // 严重度分层的配套要求：降档后的文风 MINOR 不触发修订、不触发候选、不计入 grade，
        // 但必须落质量债——否则「降档」等于把问题直接丢掉，观测层与规划层回灌都拿不到信号
        when(qualityGate.auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any()))
                .thenReturn(GateResult.of(List.of(), 0,
                        List.of(ChapterIssueEntity.builder()
                                .dimension("aesthetic").severity("MINOR")
                                .description("万能副词密度超标").build()), 0));
        DefaultArmoryFactory.DynamicContext ctx = context(null);

        chapterWorker.generateAll(command(), ctx);

        ArgumentCaptor<ChapterCommitState> captor = ArgumentCaptor.forClass(ChapterCommitState.class);
        verify(storyRepository, atLeastOnce()).commitChapter(any(), any(), captor.capture());
        var last = captor.getValue().debts();
        boolean recorded = last.stream().flatMap(d -> d.getIssues().stream())
                .anyMatch(i -> "aesthetic".equals(i.getDimension())
                        && "MINOR".equals(i.getSeverity()));
        assertTrue(recorded, "降档的文风 MINOR 必须落质量债，否则信号被丢弃");
    }

    @Test
    void generateAll_finaleAuditPasses_declaresComplete() throws Exception {
        StageBlueprintEntity blueprint = StageBlueprintEntity.builder()
                .stageNo(5)
                .startChapter(1)
                .endChapter(1)
                .storyPhase("EPILOGUE")
                .finalVolumeDeclared(true)
                .completedFinaleBeats(List.of("平定兽潮"))
                .remainingFinaleBeats(new java.util.ArrayList<>())
                .exitConditions(List.of("兽潮平息"))
                .exitResults(List.of(new StageBlueprintEntity.ExitConditionResult(
                        "兽潮平息", true, 1, "兽潮退去", null)))
                .build();
        ChapterPlanAggregate plan = ChapterPlanAggregate.builder()
                .storyId("story-1")
                .chapters(new java.util.ArrayList<>(List.of(
                        ChapterPlanItemEntity.builder().chapterNo(1)
                                .chapterType(cn.novel.yonren.types.enums.ChapterType.FINALE).build())))
                .build();
        GenerationJob job = new GenerationJob("finale-pass");
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterPlanAggregate(plan)
                .stageBlueprints(new java.util.ArrayList<>(List.of(blueprint)))
                .maxChapterCount(100)
                .usedPromptMap(new HashMap<>())
                .job(job)
                .build();

        when(finaleReviewService.review(any(), any(), any(), any(), any())).thenReturn(
                cn.novel.yonren.domain.novel.model.entity.FinaleAuditEntity.builder()
                        .overallPass(true)
                        .forcedClose(false)
                        .dimensions(java.util.List.of())
                        .build());

        chapterWorker.generateAll(command(), ctx);

        // 通过 → 宣告完结，不再追加返工章
        assertEquals(1, ctx.getChapterPlanAggregate().getChapters().size());
        assertEquals(true, job.getCurrentStage().equals("STORY_COMPLETED"));
        assertTrue(ctx.isChapterStateCommitted());
        assertTrue(ctx.isStageBlueprintsChangedAfterCommit(), "终局审查晚于逐章提交，批末必须保存审查结果");
    }

    private static ChapterPlanItemEntity plannedItem(int no) {
        return ChapterPlanItemEntity.builder()
                .chapterNo(no)
                .title("第" + no + "章")
                .goal("本章目标")
                .keyEvents(List.of("关键事件"))
                .build();
    }

    private ArmoryCommandEntity command() {
        StoryVO storyVO = new StoryVO();
        StoryVO.Module module = new StoryVO.Module();
        module.setEmbeddingApi(new StoryVO.Module.EmbeddingApi());
        storyVO.setModule(module);
        return ArmoryCommandEntity.builder()
                .storyVO(storyVO)
                .storyContextEntity(StoryContextEntity.builder()
                        .theme("都市异能")
                        .style("逆袭打脸爽文")
                        .build())
                .build();
    }

    private DefaultArmoryFactory.DynamicContext context(GenerationJob job) {
        return DefaultArmoryFactory.DynamicContext.builder()
                .chapterPlanAggregate(ChapterPlanAggregate.builder()
                        .storyId("story-1")
                        .chapters(List.of(item(1), item(2)))
                        .build())
                .usedPromptMap(new HashMap<>())
                .job(job)
                .build();
    }

    private static ChapterPlanItemEntity item(int no) {
        return ChapterPlanItemEntity.builder()
                .chapterNo(no)
                .title("第" + no + "章")
                .goal("本章目标")
                .build();
    }

    private static ChapterSummaryEntity summary(int no) {
        return ChapterSummaryEntity.builder()
                .chapterNo(no)
                .title("摘要")
                .continuityConflicts(List.of())
                .build();
    }

    @Test
    void directContinuationKeepsThePreviousTextWithoutReviewInstructions() throws Exception {
        storyProperties.setWriterContextMode(StoryProperties.WriterContextMode.DIRECT);
        var ctx = deliveryContext(Mode.OFF, null);
        ctx.getChapterPlanAggregate().setChapters(List.of(sceneItem(1), sceneItem(2)));
        when(chapterSummaryService.summarizeWithDiagnostics(any(), any(), anyString(), anyInt(), anyString(), anyList(), any(), any()))
                .thenAnswer(inv -> new ChapterSummaryService.SummaryResult(summary(inv.getArgument(3)), null, null));
        when(qualityGate.auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    var version = ChapterManuscript.of(inv.getArgument(2));
                    var minor = issue("character", "上章表演意见");
                    minor.setEvidence(version.content());
                    minor.setSuggestion("仅供上章复盘的建议");
                    return GateResult.of(List.of(), 1, List.of(), 0, List.of(minor)).withSemanticFeedbackHash(version.hash());
                });
        when(chapterMemoryService.tailByParagraph(anyString(), anyInt())).thenAnswer(inv -> inv.getArgument(0));
        stubWritingReturn("第一章标题\n\n上章已确定的事实。", "第二章标题\n\n继续。");
        chapterWorker.generateAll(command(), ctx);
        var prompts = ArgumentCaptor.forClass(ChapterWritingPrompt.class);
        verify(llmInvokeService, org.mockito.Mockito.times(2)).invokeWriting(any(), any(), prompts.capture(), anyMap());
        String second = prompts.getValue().render();
        assertTrue(second.contains("上章已确定的事实。"));
        assertFalse(second.contains("上章表演意见"));
        assertFalse(second.contains("仅供上章复盘的建议"));
    }

    @Test
    void renderReviewFeedback_filtersDimensionsAndCapsThree() {
        List<ChapterIssueEntity> minors = List.of(
                issue("consistency", "设定甲与前文冲突"),
                issue("character", "配角沦为工具人"),
                issue("aesthetic", "定义旁白连用"),
                issue("pacing", "节奏偏快"));
        minors.forEach(item -> item.setEvidence("他把药签交给执事。"));
        String feedback = ChapterWorker.renderReviewFeedback(minors);

        assertNotNull(feedback);
        assertTrue(feedback.contains("审校反馈"));
        assertTrue(feedback.contains("工具人"));
        assertTrue(feedback.contains("他把药签交给执事。"));
        assertFalse(feedback.contains("相反的写法"));
        assertFalse(feedback.contains("设定甲"), "一致性类问题走账本通道，不进反馈块");
        assertNull(ChapterWorker.renderReviewFeedback(List.of()));
        assertNull(ChapterWorker.renderReviewFeedback(List.of(issue("pacing", "无证据判断"))));
    }

    @Test
    void reviewFeedbackKeepsConditionsAndSuggestionIntact() {
        String description = "此处连续确认同一个条件。".repeat(12)
                + "但如果本章是在向第三人核实，新一轮询问可以保留。";
        ChapterIssueEntity advice = issue("pacing", description);
        advice.setEvidence("三日之内交回药签。");
        advice.setSuggestion("只在没有新增阅读功能时压缩；不要修改已有事实。");
        String feedback = ChapterWorker.renderReviewFeedback(List.of(advice));
        assertTrue(feedback.contains(description), "不能截断后半段适用条件");
        assertTrue(feedback.contains(advice.getSuggestion()));
        assertTrue(feedback.contains("本章契约"));
        assertFalse(feedback.contains("必须避免同类问题"));
    }

    private ChapterIssueEntity issue(String dimension, String description) {
        ChapterIssueEntity issue = new ChapterIssueEntity();
        issue.setDimension(dimension);
        issue.setSeverity("MINOR");
        issue.setDescription(description);
        return issue;
    }


    // ==================== 移植自旧系统的闸门用例 ====================

    /**
     * 回归：模型输出**重复 content 键**（先完整正文、后补空串）时不得判死。
     * JSON 库对重复键取后一个值（空串），旧实现认为"解析成功"直接返回空稿；
     * 现在空正文视为失败，并由抢救逻辑取首个非空 content 拿回真正文。
     */
    @Test
    void generateAll_duplicateContentKey_salvagesFirstNonBlankContent() throws Exception {
        String duplicated = "{\"chapterNo\":1,\"title\":\"第一章\","
                + "\"content\":\"这是真正文内容，长度足够。\",\"content\":\"\",\"note\":\"\"}";
        stubWritingReturn(duplicated);

        GenerationJob job = new GenerationJob("job-dupkey");
        DefaultArmoryFactory.DynamicContext ctx = context(job);

        chapterWorker.generateAll(command(), ctx);

        // 落盘正文必须是抢救回来的那段（不是空串）
        org.mockito.ArgumentCaptor<cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity> captor =
                org.mockito.ArgumentCaptor.forClass(cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity.class);
        verify(storyRepository, org.mockito.Mockito.atLeastOnce())
                .commitChapter(any(), captor.capture(), any(ChapterCommitState.class));
        assertTrue(captor.getAllValues().stream()
                        .anyMatch(c -> c.getContent() != null && c.getContent().contains("这是真正文内容")),
                "重复键时必须抢救首个非空 content，而不是落盘空稿");
    }

    @Test
    void generateAll_keepsDialogueAndEndingAfterRepairingBareQuotesAndNewlines() throws Exception {
        String body = "他推开门。\n\n\"你也在？\"陈九转过来。\n\n他们听见了第三声锣。";
        String response = "{\"chapterNo\":1,\"title\":\"柴房\",\"content\":\"" + body + "\"}";
        stubWritingReturn(response);

        var ctx = context(new GenerationJob("job-quotes"));
        ctx.getChapterPlanAggregate().setChapters(List.of(item(1)));
        chapterWorker.generateAll(command(), ctx);

        var captor = org.mockito.ArgumentCaptor.forClass(
                cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity.class);
        verify(storyRepository).commitChapter(any(), captor.capture(), any(ChapterCommitState.class));
        assertEquals(body, captor.getValue().getContent());
        verify(llmInvokeService).invokeWriting(any(), any(), any(), anyMap());
    }

    @Test
    void generateAll_retriesAnUnclosedBodyInsteadOfSubmittingItsPrefix() throws Exception {
        String truncated = "{\"chapterNo\":1,\"title\":\"柴房\",\"content\":\"他推开门。\"你也在？\"陈九";
        stubWritingReturn(truncated, "{\"chapterNo\":\"第一章\",\"title\":\"柴房\","
                        + "\"content\":\"他放下斧头，走出柴房。\",\"note\":{\"content\":\"这段嵌套内容更长但不能覆盖正文。\"}}");

        var ctx = context(new GenerationJob("job-truncated"));
        ctx.getChapterPlanAggregate().setChapters(List.of(item(1)));
        chapterWorker.generateAll(command(), ctx);

        var captor = org.mockito.ArgumentCaptor.forClass(
                cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity.class);
        verify(storyRepository).commitChapter(any(), captor.capture(), any(ChapterCommitState.class));
        assertEquals(1, captor.getValue().getChapterNo());
        assertEquals("他放下斧头，走出柴房。", captor.getValue().getContent());
        verify(llmInvokeService, org.mockito.Mockito.times(2)).invokeWriting(any(), any(), any(), anyMap());
    }

    @Test
    void directWriterModeSendsSlimPromptAcceptsPlainTextAndRejectsBrokenJson() throws Exception {
        storyProperties.setWriterContextMode(StoryProperties.WriterContextMode.DIRECT);
        var ctx = context(null);
        ctx.setChapterPlanAggregate(ChapterPlanAggregate.builder().storyId("story-1")
                .chapters(List.of(sceneItem(1))).build());
        stubWritingReturn("{\"chapterNo\":1,\"title\":\"残缺",
                        "# 第1章 崖缝惊变\n\n*他抓紧石缝*，冷汗滑落。\n\n***\n\n“是谁？”声音从身后传来。");

        chapterWorker.generateAll(command(), ctx);

        var promptCaptor = ArgumentCaptor.forClass(ChapterWritingPrompt.class);
        var pcCaptor = ArgumentCaptor.forClass(cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext.class);
        verify(llmInvokeService, org.mockito.Mockito.times(2))
                .invokeWriting(any(), pcCaptor.capture(), promptCaptor.capture(), anyMap());

        assertTrue(pcCaptor.getAllValues().stream().allMatch(cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext::isDirectWriterMode));
        assertTrue(pcCaptor.getAllValues().stream().allMatch(cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext::isSkipDynamicReferences));
        String prompt = promptCaptor.getValue().render();
        assertTrue(prompt.contains("直接输出纯文本"));
        assertFalse(prompt.contains("严格按照以下 JSON 格式输出"));
        assertFalse(prompt.contains("让读者自己理解它的意义"));

        var savedCaptor = ArgumentCaptor.forClass(cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity.class);
        verify(storyRepository).commitChapter(any(), savedCaptor.capture(), any(ChapterCommitState.class));
        assertEquals("崖缝惊变", savedCaptor.getValue().getTitle());
        assertTrue(savedCaptor.getValue().getContent().startsWith("他抓紧石缝"));
        assertFalse(savedCaptor.getValue().getContent().contains("*"));
    }

    @Test
    void directWriterModeStillAcceptsValidJsonResponseAndNormalizesPlainText() throws Exception {
        storyProperties.setWriterContextMode(StoryProperties.WriterContextMode.DIRECT);
        var ctx = context(null);
        ctx.setChapterPlanAggregate(ChapterPlanAggregate.builder().storyId("story-1")
                .chapters(List.of(sceneItem(1))).build());
        stubWritingReturn("{\"chapterNo\":1,\"title\":\"兼容标题\",\"content\":\"这是JSON正文。\"}");

        chapterWorker.generateAll(command(), ctx);

        var savedCaptor = ArgumentCaptor.forClass(cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity.class);
        verify(storyRepository).commitChapter(any(), savedCaptor.capture(), any(ChapterCommitState.class));
        assertEquals("兼容标题", savedCaptor.getValue().getTitle());
        assertEquals("这是JSON正文。", savedCaptor.getValue().getContent());

        var parsed = ChapterWorker.readPlainTextChapterResponse("第一章 夜探\n\n风吹过药园。", sceneItem(1));
        assertEquals("夜探", parsed.getTitle());
        assertEquals("风吹过药园。", parsed.getContent());

        var noTitle = ChapterWorker.readPlainTextChapterResponse("第一句就已经有句号，这是正文。\n\n第二段。", sceneItem(1));
        assertEquals("第1章", noTitle.getTitle());
        assertTrue(noTitle.getContent().startsWith("第一句就已经有句号"));

        org.junit.jupiter.api.Assertions.assertNull(
                ChapterWorker.readPlainTextChapterResponse("```json\n{\"chapterNo\":1,\"content\":\"残缺", sceneItem(1)));

        String bracketedProse = "[警报] 门外传来一声闷响。";
        var bracketed = ChapterWorker.readPlainTextChapterResponse("夜探\n\n" + bracketedProse, sceneItem(1));
        assertEquals(bracketedProse, bracketed.getContent());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void directWriterRetriesToolCallArrayInsteadOfSavingIt(boolean withTitleAndFence) throws Exception {
        storyProperties.setWriterContextMode(StoryProperties.WriterContextMode.DIRECT);
        var ctx = context(null);
        ctx.getChapterPlanAggregate().setChapters(List.of(sceneItem(1)));
        String invalid = brokenToolCallChapterResponse();
        if (withTitleAndFence) {
            invalid = "后山残瞳\n\n```json\n" + invalid + "\n```";
        }
        String body = "他放下药篓，朝后山走去。";
        stubWritingReturn(invalid, "后山残瞳\n\n" + body);

        chapterWorker.generateAll(command(), ctx);

        verify(llmInvokeService, times(2)).invokeWriting(any(), any(), any(), anyMap());
        var saved = ArgumentCaptor.forClass(ChapterContentEntity.class);
        verify(storyRepository).commitChapter(any(), saved.capture(), any(ChapterCommitState.class));
        assertEquals(body, saved.getValue().getContent());
    }

    @Test
    void directWriterStopsBeforeAuditAndCommitWhenBothResponsesAreToolCallArrays() throws Exception {
        storyProperties.setWriterContextMode(StoryProperties.WriterContextMode.DIRECT);
        var ctx = context(null);
        ctx.getChapterPlanAggregate().setChapters(List.of(sceneItem(1)));
        stubWritingReturn(brokenToolCallChapterResponse());

        assertThrows(AppException.class, () -> chapterWorker.generateAll(command(), ctx));

        verify(llmInvokeService, times(2)).invokeWriting(any(), any(), any(), anyMap());
        verify(qualityGate, never()).auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any());
        verify(storyRepository, never()).commitChapter(any(), any(), any());
    }

    private static String brokenToolCallChapterResponse() {
        return "[\n{\"id\":\"call_1234567890\",\"function\":{\"name\":\"write_chapter\","
                + "\"arguments\":\"{\\\"title\\\":\\\"残瞳初开\\\",\\\"content\\\":\\\""
                + "晨雾未散，灵药园里的湿气重得能拧出水来。\\\\n\\\\n".repeat(66);
    }

    @Test
    void directWriterUsesAuthorVoiceAndPerspectiveWithoutInferringRegisterFromKeywords() {
        var section = writingSection(1, "交锋");
        var story = StoryContextEntity.builder().theme("混合题材").style("平实").tone("克制").build();
        String prompt = chapterWorker.buildWritingPrompt(story, "中文", 1, section, null, null, false, true, true);
        story.setWorldSetting("古代城镇自有灌溉系统");
        story.setProtagonist("曾经穿越山谷");
        String mixed = chapterWorker.buildWritingPrompt(story, "中文", 1, section, null, null, false, true, true);
        assertEquals(prompt, mixed);
        assertTrue(prompt.contains("类型：混合题材。格调：平实。语气：克制"));
        assertTrue(prompt.contains("各自的经历与认知"));
        assertFalse(prompt.contains("话赶话"));
        assertFalse(prompt.contains("1500~2600 字"));
        assertTrue(prompt.contains("采用自然流畅的第三人称叙事"));
        story.setPerspective("第一人称，只写我亲历的事");
        String fixed = chapterWorker.buildWritingPrompt(story, "中文", 3, section, null, null, false, true, true);
        assertTrue(fixed.contains("严守第一人称“我”的所见所感"));
        assertTrue(fixed.contains("【章末视角】"));

        String sectioned = chapterWorker.buildWritingPrompt(StoryContextEntity.builder()
                .theme("都市职场").build(),
                "中文", 1, section, null, null, true, false, true);
        assertFalse(sectioned.contains("1500~2600 字"), "分段非整章输出不应硬塞整章字数上限");
        assertFalse(sectioned.contains("动作+冒号+短台词"));
        assertTrue(sectioned.contains("写到本段事件完成即收"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(Mode.class)
    void directWriterModeRunsProseScalpelBeforeAuditAndCommit(Mode mode) throws Exception {
        storyProperties.setWriterContextMode(StoryProperties.WriterContextMode.DIRECT);
        var scalpel = org.mockito.Mockito.mock(cn.novel.yonren.domain.novel.service.armory.revise.ProseScalpelService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(chapterWorker, "proseScalpelService", scalpel);
        String narration = "山风刮过药棚屋檐，他顺手把篮筐往后挪了半步。".repeat(95);
        String body = "苏尘不是犹豫，而是小心探出头。苏尘交付药签。" + narration;
        String trimmed = "苏尘小心探出头，走到执事面前交付药签。" + narration;
        stubWritingReturn("初稿标题\n\n" + body);
        when(scalpel.trim(any(), any(), eq(body), eq(1), any(StoryContextEntity.class)))
                .thenReturn(trimmed);
        when(qualityGate.auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    ChapterContentEntity chapter = inv.getArgument(2);
                    assertEquals(trimmed, chapter.getContent());
                    return mode == Mode.OFF ? GateResult.of(List.of(), 0, 0)
                            : deliveryGate(inv.getArgument(1), chapter, DeliveryReview.Status.PASS, mode == Mode.ENFORCE);
                });
        var ctx = deliveryContext(mode, null);
        ctx.getChapterPlanAggregate().setChapters(List.of(ctx.getChapterPlanAggregate().getChapters().get(0)));

        chapterWorker.generateAll(command(), ctx);

        var saved = ArgumentCaptor.forClass(ChapterContentEntity.class);
        verify(storyRepository).commitChapter(any(), saved.capture(), any(ChapterCommitState.class));
        assertEquals(trimmed, saved.getValue().getContent());
        var first = ArgumentCaptor.forClass(ChapterManuscript.class);
        verify(writerSampleService).recordDraft(eq(ctx.getStoryDir()), eq(ctx.getRunDir()),
                first.capture(), eq(ChapterManuscript.of(saved.getValue())));
        assertEquals(body, first.getValue().content());
        if (mode != Mode.OFF) {
            var report = ArgumentCaptor.forClass(GateResult.class);
            verify(storyRepository).recordDeliveryReview(any(), any(), any(), any(), report.capture());
            assertTrue(report.getValue().deliveryReview().passed());
            assertEquals(ChapterManuscript.of(saved.getValue()).hash(), report.getValue().deliveryReview().manuscriptHash());
        }
    }

    @Test
    void directWriterSkipsCleanShortDraftEvenWithoutSignalGate() throws Exception {
        storyProperties.setWriterContextMode(StoryProperties.WriterContextMode.DIRECT);
        storyProperties.getProseScalpel().setGateBySignals(false);
        var scalpel = org.mockito.Mockito.mock(cn.novel.yonren.domain.novel.service.armory.revise.ProseScalpelService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(chapterWorker, "proseScalpelService", scalpel);
        String body = "窗格把斜阳切成几块，纸上的墨色渐淡，墙边还留着一小片暖光。".repeat(43);
        var metrics = new cn.novel.yonren.domain.novel.service.armory.quality.ChapterTextMetrics();
        assertFalse(metrics.isCollapsed(body));
        assertTrue(metrics.effectiveChars(body) < 1800);
        stubWritingReturn("初稿标题\n\n" + body);
        var ctx = deliveryContext(Mode.OFF, null);
        ctx.getChapterPlanAggregate().setChapters(List.of(ctx.getChapterPlanAggregate().getChapters().get(0)));

        chapterWorker.generateAll(command(), ctx);

        org.mockito.Mockito.verifyNoInteractions(scalpel);
    }

    @Test
    void directWriterModeSkipsProseScalpelWhenDraftIsCollapsed() throws Exception {
        storyProperties.setWriterContextMode(StoryProperties.WriterContextMode.DIRECT);
        var scalpel = org.mockito.Mockito.mock(cn.novel.yonren.domain.novel.service.armory.revise.ProseScalpelService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(chapterWorker, "proseScalpelService", scalpel);
        stubWritingReturn("初稿标题\n\n[1]");
        when(qualityGate.auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any()))
                .thenReturn(GateResult.of(List.of(), 0, 0));
        var ctx = deliveryContext(Mode.OFF, null);
        ctx.getChapterPlanAggregate().setChapters(List.of(ctx.getChapterPlanAggregate().getChapters().get(0)));

        chapterWorker.generateAll(command(), ctx);

        verify(scalpel, org.mockito.Mockito.never()).trim(any(), any(), any(), anyInt(), any());
    }

    @Test
    void directContinuationReceivesRecentNarrationAndSynopsis() throws Exception {
        storyProperties.setWriterContextMode(StoryProperties.WriterContextMode.DIRECT);
        var ctx = context(null);
        ctx.setChapterOffset(2);
        ctx.setStoryDir(STORY_DIR);
        ctx.setChapterPlanAggregate(ChapterPlanAggregate.builder().storyId("story-1")
                .chapters(List.of(sceneItem(3))).build());
        ctx.setChapterSummaries(new ArrayList<>(List.of(ChapterSummaryEntity.builder().chapterNo(2)
                .summary("周管事已拒绝复验。药童丢还草茎，警告苏尘不得声张。").build())));
        when(storyRepository.readChapter(STORY_DIR, 1)).thenReturn(new ChapterContentEntity(1, "前章", "灵气像退潮一样散去。"));
        when(storyRepository.readChapter(STORY_DIR, 2)).thenReturn(new ChapterContentEntity(2, "上章",
                "草茎被丢还。“窗外像下雪一样。”"));
        stubWritingReturn("正文标题\n\n苏尘将草茎放在桌上。");

        chapterWorker.generateAll(command(), ctx);

        var prompt = ArgumentCaptor.forClass(ChapterWritingPrompt.class);
        verify(llmInvokeService).invokeWriting(any(), any(), prompt.capture(), anyMap());
        assertTrue(prompt.getValue().render().contains("【近章前情】"));
        assertTrue(prompt.getValue().render().contains("周管事已拒绝复验"));
        assertTrue(prompt.getValue().render().contains("像退潮一样"));
        assertFalse(prompt.getValue().render().contains("像下雪一样"));
    }

    @Test
    void resolveDirectPovCharacterFallsBackToOutlineWhenProtagonistOmitsName() {
        var chapterItem = ChapterPlanItemEntity.builder().chapterNo(1)
                .characters(List.of("周贵", "苏尘")).build();

        var explicitProtagonist = StoryContextEntity.builder()
                .perspective("第三人称限知视角")
                .protagonist("身具下品杂灵根的杂役弟子")
                .outline("周贵负责看守灵药园，主角苏尘在后山得到残瞳。")
                .build();
        assertEquals("苏尘", ChapterWorker.resolveDirectPovCharacter(explicitProtagonist, chapterItem));

        var earliestInOutline = StoryContextEntity.builder()
                .perspective("第三人称限知视角")
                .protagonist("杂役弟子")
                .outline("苏尘夜入后山采药，次日向周贵交差。")
                .build();
        assertEquals("苏尘", ChapterWorker.resolveDirectPovCharacter(earliestInOutline, chapterItem));

        var omniscient = StoryContextEntity.builder()
                .perspective("全知视角")
                .protagonist("苏尘")
                .outline("苏尘与周贵")
                .build();
        org.junit.jupiter.api.Assertions.assertNull(ChapterWorker.resolveDirectPovCharacter(omniscient, chapterItem));
    }

    @Test
    void resolveDirectPovCharacterNormalizesLegacyRolePrefixedProfileName() {
        var prefixed = new cn.novel.yonren.domain.novel.model.valobj.character.CharacterDecisionProfile(
                "主角黎恩", false, "带妹妹进内层", "家庭＞安全", "怕异化", "先避险",
                "不连累妹妹", "药剂将断", "保留退路");
        var set = cn.novel.yonren.domain.novel.service.armory.character.CharacterDecisionProfileService
                .adoptAuthor(null, List.of(prefixed), 1);
        var story = StoryContextEntity.builder()
                .perspective("第三人称限知视角")
                .protagonist("主角黎恩，底层高塔外城区的一名边缘猎雾者。")
                .characterDecisionProfiles(set)
                .build();
        var chapterItem = ChapterPlanItemEntity.builder().chapterNo(1)
                .characters(List.of("黎恩", "小满")).build();

        assertEquals("黎恩", ChapterWorker.resolveDirectPovCharacter(story, chapterItem));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "第三人称限知，禁止多视角", "第一人称，不允许多视角叙事",
            "第三人称，严禁全知或多视角", "禁止多视角", "单视角，不切换叙述视角"
    })
    void resolveDirectPovCharacterKeepsFixedFocusWhenMultipleViewsAreProhibited(String perspective) {
        var chapterItem = ChapterPlanItemEntity.builder().characters(List.of("周贵", "苏尘")).build();
        var story = StoryContextEntity.builder().perspective(perspective).protagonist("苏尘").build();

        assertEquals("苏尘", ChapterWorker.resolveDirectPovCharacter(story, chapterItem));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "第三人称多视角", "禁止全知，但允许多视角", "第三人称，不禁止多视角",
            "限知叙事，可按场景切换视角", "全知视角，禁止多视角", "上帝视角", "群像叙事"
    })
    void resolveDirectPovCharacterDoesNotPinAllowedMultipleOrOmniscientViews(String perspective) {
        var chapterItem = ChapterPlanItemEntity.builder().characters(List.of("苏尘", "周贵")).build();
        var story = StoryContextEntity.builder().perspective(perspective).protagonist("苏尘").build();

        assertNull(ChapterWorker.resolveDirectPovCharacter(story, chapterItem));
    }

    @Test
    void directModeFeedsBackPreviousMechanicalStyleOveruseAndStyleStatWarnings() throws Exception {
        storyProperties.setWriterContextMode(StoryProperties.WriterContextMode.DIRECT);
        var ctx = context(null);
        ctx.setChapterOffset(1);
        ctx.setStoryDir(STORY_DIR);
        ctx.setChapterPlanAggregate(ChapterPlanAggregate.builder().storyId("story-1")
                .chapters(List.of(sceneItem(2))).build());
        ctx.setChapterSummaries(new ArrayList<>(List.of(ChapterSummaryEntity.builder().chapterNo(1)
                .summary("黎恩进入废墟，发现私兵封锁。")
                .build())));
        String noisyPrev = "他不是怕了，而是手腕发麻。不是毒，而是雾。不是风，而是脚步声。\n\n"
                + "白光像星子一样亮，雾气像灰水一样涌，爪痕像刀刻一样深，刀锋像冰一样冷，影子像水草一样晃。\n\n"
                + "他在墙角站了五息，等了三息，又停了半息。\n\n"
                + "他摸出猎刀，沿着墙根往前走去。".repeat(25);
        when(storyRepository.readChapter(STORY_DIR, 1)).thenReturn(new ChapterContentEntity(1, "前章", noisyPrev));
        var stat = new StyleStatEntity();
        stat.setRepeatedSentences(new ArrayList<>(List.of("腕骨里的源晶又隐隐发胀起来。")));
        stat.setFatigueWords(new java.util.LinkedHashMap<>(java.util.Map.of("不由得", 5)));
        when(styleStatService.renderWarning(stat)).thenCallRealMethod();
        ctx.setStyleStat(stat);
        stubWritingReturn("正文标题\n\n黎恩抬手挡住碎石。");

        chapterWorker.generateAll(command(), ctx);

        var prompt = ArgumentCaptor.forClass(ChapterWritingPrompt.class);
        verify(llmInvokeService).invokeWriting(any(), any(), prompt.capture(), anyMap());
        String sent = prompt.getValue().render();
        assertTrue(sent.contains("【上章机械文风警示】"));
        assertTrue(sent.contains("否定转折候选共 3 处"));
        assertTrue(sent.contains("明喻候选共 5 处"));
        assertTrue(sent.contains("按息计时候选共 3 处"));
        assertTrue(sent.contains("【跨章重复句】"));
        assertTrue(sent.contains("腕骨里的源晶又隐隐发胀起来"));
        assertTrue(sent.contains("【疲劳词超频】"));
        assertTrue(sent.contains("不由得(5次)"));
        assertTrue(sent.contains("不要抢跑提前演完后续章节才会发生的阶段交割"));
        assertFalse(sent.contains("动作先行→冒号→短台词"));
    }

    @Test
    void directWriterPreservesLateChapterHandoverWhenChapterTailIsPureAfterglow() throws Exception {
        storyProperties.setWriterContextMode(StoryProperties.WriterContextMode.DIRECT);
        var ctx = context(null);
        ctx.setChapterOffset(1);
        ctx.setStoryDir(STORY_DIR);
        String longSummaryWithLateHandover = "清晨赵明在货棚清点药箱，确认昨夜暴雨未淋湿底层的紫苏叶与桂枝。"
                + "上午与伙计核对完东市来往账目，把退货单单独装订成册搁在西侧书架备用，又吩咐学徒清扫石阶积水。"
                + "临别时，林管事当面把北仓密匙交到赵明手里，并约明早卯时凭暗记核验账本。";
        ctx.setChapterSummaries(new ArrayList<>(List.of(
                ChapterSummaryEntity.builder().chapterNo(1).summary(longSummaryWithLateHandover).build())));
        // 章末超过 600 字纯属离场与夜间余韵，完全不提密匙与明早卯时约定
        String pureAfterglowTail = "他推开院门走进暮色里，巷口风铃沿着青砖墙轻轻摇晃，石板路上还留着雨后潮气。\n\n".repeat(25);
        ctx.setChapterContents(new ArrayList<>(List.of(
                new ChapterContentEntity(1, "第1章", pureAfterglowTail))));
        ctx.setChapterPlanAggregate(ChapterPlanAggregate.builder().storyId("story-1")
                .chapters(List.of(sceneItem(2))).build());
        stubWritingReturn("第2章标题\n\n赵明揣着北仓密匙走入北屋。");

        chapterWorker.generateAll(command(), ctx);

        var prompt = ArgumentCaptor.forClass(ChapterWritingPrompt.class);
        verify(llmInvokeService).invokeWriting(any(), any(), prompt.capture(), anyMap());
        String sent = prompt.getValue().render();
        assertTrue(sent.contains("北仓密匙") || sent.contains("明早卯时"),
                "DIRECT 写手完整提示词必须通过紧凑前情双端摘录保留中后段密匙/约定交割：\n" + sent);
    }

    @Test
    @SuppressWarnings("unchecked")
    void stageExitRecheckUsesInMemoryStageEndChapterBeforeCommitAndFiltersByStageRange() throws Exception {
        var ctx = context(null);
        ctx.setChapterOffset(1);
        ctx.setStoryDir(STORY_DIR);
        StageBlueprintEntity stage2 = StageBlueprintEntity.builder()
                .stageNo(2).startChapter(2).endChapter(2)
                .exitConditions(List.of("拿到密信"))
                .build();
        ctx.setStageBlueprints(new ArrayList<>(List.of(stage2)));
        ctx.setChapterSummaries(new ArrayList<>(List.of(
                ChapterSummaryEntity.builder().chapterNo(1).summary("前阶段旧章").build())));
        ctx.setChapterContents(new ArrayList<>(List.of(
                new ChapterContentEntity(1, "第1章", "旧阶段不该混入的正文"))));
        ctx.setChapterPlanAggregate(ChapterPlanAggregate.builder().storyId("story-1")
                .chapters(List.of(item(2))).build());

        when(stageExitReviewService.review(any(), eq(stage2), anyList(), anyMap()))
                .thenReturn(new ArrayList<>(List.of(
                        new StageBlueprintEntity.ExitConditionResult("拿到密信", false, null, null, "摘要未记"))));
        when(stageExitReviewService.recheckAgainstChapterText(any(), eq(stage2), anyList(), anyMap(), anyMap()))
                .thenAnswer(inv -> {
                    java.util.Map<Integer, String> texts = inv.getArgument(3, java.util.Map.class);
                    assertFalse(texts.containsKey(1), "不应混入上阶段内存正文");
                    assertTrue(texts.containsKey(2), "未落盘前应包含本阶段末章内存正文");
                    List<StageBlueprintEntity.ExitConditionResult> r = inv.getArgument(2, List.class);
                    r.get(0).setMet(true);
                    return r;
                });

        chapterWorker.generateAll(command(), ctx);

        verify(stageExitReviewService).recheckAgainstChapterText(any(), eq(stage2), anyList(), anyMap(), anyMap());
        assertTrue(stage2.getExitResults().get(0).getMet());
    }

    @Test
    @SuppressWarnings("unchecked")
    void stageReportLoadsMissingPriorStageChaptersFromRepositoryWhenContentLengthAbsent() throws Exception {
        var ctx = context(null);
        ctx.setChapterOffset(1);
        ctx.setStoryDir(STORY_DIR);
        StageBlueprintEntity stage1 = StageBlueprintEntity.builder()
                .stageNo(1).startChapter(1).endChapter(2)
                .build();
        ctx.setStageBlueprints(new ArrayList<>(List.of(stage1)));
        // 模拟跨批续写：第 1 章仅在摘要中，且摘要缺 contentLength；第 2 章在本批生成
        ctx.setChapterSummaries(new ArrayList<>(List.of(
                ChapterSummaryEntity.builder().chapterNo(1).summary("前批第一阶段首章").build())));
        ctx.setChapterPlanAggregate(ChapterPlanAggregate.builder().storyId("story-1")
                .chapters(List.of(item(2))).build());

        ChapterContentEntity diskChapter1 = new ChapterContentEntity(1, "第1章", "磁盘历史正文内容");
        when(storyRepository.readChapter(STORY_DIR, 1)).thenReturn(diskChapter1);
        when(stageReportService.buildStageReport(eq(stage1), anyList(), anyList()))
                .thenAnswer(inv -> {
                    List<ChapterContentEntity> passedContents = inv.getArgument(2, List.class);
                    assertEquals(2, passedContents.size(), "应补齐历史第 1 章正文并与本批第 2 章合并");
                    assertEquals(1, passedContents.get(0).getChapterNo());
                    assertEquals(2, passedContents.get(1).getChapterNo());
                    return "完整阶段报告";
                });

        chapterWorker.generateAll(command(), ctx);

        verify(storyRepository, atLeastOnce()).readChapter(STORY_DIR, 1);
        assertEquals("完整阶段报告", stage1.getStageReport());
    }

    @Test
    void narrativeObserveModeDoesNotRunASecondSummaryOrPolluteHistory() throws Exception {
        storyProperties.getNarrative().setMode(StoryProperties.NarrativeProperties.Mode.OBSERVE);
        var ctx = context(null);
        ctx.setChapterPlanAggregate(ChapterPlanAggregate.builder().storyId("story-1")
                .chapters(List.of(item(1))).build());

        chapterWorker.generateAll(command(), ctx);

        verify(chapterSummaryService, never()).observeCharacterEvidence(any(), any(), any(), anyList());
        assertFalse(ctx.getChapterSummaries().isEmpty());
        assertEquals(null, ctx.getChapterSummaries().get(0).getCharacterEffects(),
                "OBSERVE 旁路观测绝不能污染正式摘要");
        assertNull(ctx.getChapterSummaries().get(0).getNarrativeFrame(),
                "OBSERVE 模式不写入正式 narrativeFrame");
    }

    @Test
    void narrativeApplyModeWritesFrameStageShadowDecisionAndVolumeExitObservation() throws Exception {
        storyProperties.getNarrative().setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        var ctx = context(null);
        ctx.setChapterOffset(0);
        ctx.setStoryDir(STORY_DIR);
        StageBlueprintEntity stage1 = StageBlueprintEntity.builder()
                .stageNo(1).startChapter(1).endChapter(1)
                .stageGoal("立稳脚跟")
                .exitConditions(List.of("拿到密信"))
                .build();
        cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity volume1 =
                cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity.builder()
                        .volumeNo(1).startChapter(1).endChapter(1)
                        .themeShift("初入宗门")
                        .volumeExitConditions(List.of("通过考核"))
                        .build();
        ctx.setStageBlueprints(new ArrayList<>(List.of(stage1)));
        ctx.setVolumes(new ArrayList<>(List.of(volume1)));
        ctx.setChapterPlanAggregate(ChapterPlanAggregate.builder().storyId("story-1")
                .chapters(List.of(item(1))).build());

        when(rollingOutlineService.volumeAt(anyList(), eq(1))).thenReturn(volume1);
        when(stageExitReviewService.review(any(), eq(stage1), anyList(), anyMap()))
                .thenReturn(new ArrayList<>(List.of(
                        new StageBlueprintEntity.ExitConditionResult("拿到密信", true, 1, "密信到手", null, 1, 1))));
        when(stageExitReviewService.recheckAgainstChapterText(any(), eq(stage1), anyList(), anyMap(), anyMap()))
                .thenAnswer(inv -> inv.getArgument(2));
        when(stageExitReviewService.reviewVolumeExitConditions(any(), eq(volume1), anyList(), anyMap(), anyMap()))
                .thenReturn(new cn.novel.yonren.domain.novel.service.armory.memory.StageExitReviewService.VolumeReviewResult(
                        List.of(cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity.ExitConditionResult.builder()
                                .condition("通过考核").met(true).evidence("通过外门考核").build()),
                        List.of(new cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision.ConditionEvaluation(
                                "VC1", 1, "通过考核",
                                cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective.ConditionKind.REQUIRED_STATE,
                                cn.novel.yonren.domain.novel.model.valobj.narrative.ConditionVerdict.MET,
                                List.of(), "已通过", 1, 1)),
                        false));

        chapterWorker.generateAll(command(), ctx);

        var summary = ctx.getChapterSummaries().get(0);
        assertNotNull(summary.getNarrativeFrame(), "APPLY 模式下应签发本章增量 narrativeFrame");
        assertEquals(1, summary.getNarrativeFrame().chapterNo());
        assertNotNull(stage1.getStageDecision(), "阶段末章应记录多态 StageDecision");
        assertEquals(cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision.Verdict.ADVANCE,
                stage1.getStageDecision().verdict());
        assertTrue(stage1.getStageDecision().shadowOnly(), "stageTransition 默认 OBSERVE 时裁决应标记为影子");
        assertNotNull(volume1.getVolumeExitResults(), "卷末章应补写卷出口观察结果");
        assertNotNull(volume1.getVolumeDecision(), "卷末章应记录卷级多态裁决");
    }

    @Test
    void effectivePlanServiceAppliesL1BeforeRecallAndTakesOverStagnationNotice() throws Exception {
        storyProperties.getNarrative().setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        storyProperties.getNarrative().setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L1);
        storyProperties.setWriterContextMode(StoryProperties.WriterContextMode.DIRECT);

        var ms1 = new ChapterManuscript(1, "第1章", "林默当众签批并交付了北仓密钥给周贵。");
        var sum1 = ChapterSummaryEntity.builder()
                .chapterNo(1).title("第1章").summary("交付密钥").manuscriptHash(ms1.hash())
                .characterEffects(List.of(new CharacterEffect(
                        "林默", CharacterEffect.Kind.ACTION, "交付北仓密钥",
                        CharacterEffect.State.COMPLETED, "当众交付", "林默当众签批并交付了北仓密钥给周贵。",
                        "正文描写", null)))
                .build();
        sum1.setItemStates(List.of(new ChapterSummaryEntity.StateEntry("北仓密钥", "已交付", ms1.content())));
        when(storyRepository.readChapter(STORY_DIR, 1)).thenReturn(new ChapterContentEntity(1, ms1.title(), ms1.content()));
        CharacterEvidenceBinder.bind(sum1, ms1, List.of(), false);
        // 构建连续停滞事件，触发事件级 L0 停滞提醒并抑制旧正则 PlotStagnationPolicy 提醒
        var openFrame = cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeFrameBuilder.build(
                cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay.through(List.of(), 0),
                sum1, ms1,
                List.of(new cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent(
                        "evt-0001", "MAIN", List.of("林默"), "是否核查旧账", "账册",
                        List.of("RESOLVED"),
                        cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent.Origin.CHARACTER_CHOICE,
                        List.of(), List.of())),
                List.of(
                        new cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange(
                                null, "evt-0001",
                                cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange.Kind.OPEN,
                                null, 1,
                                List.of(new cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef(
                                        1, ms1.hash(),
                                        cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef.SourceType.MANUSCRIPT,
                                        "ch1", 0, 8, "林默当众签批", "EXPLICIT_NARRATION", null)),
                                null, null, null, null, null, null, null),
                        new cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange(
                                null, "evt-0001",
                                cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange.Kind.TOUCH_NO_PROGRESS,
                                null, 1, List.of(), null, null, null, null, null, null, null),
                        new cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange(
                                null, "evt-0001",
                                cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange.Kind.TOUCH_NO_PROGRESS,
                                null, 1, List.of(), null, null, null, null, null, null, null)),
                List.of(), "narrative-v1");
        sum1.setNarrativeFrame(openFrame);

        var delivered = new cn.novel.yonren.domain.novel.model.valobj.plan.FactReference(
                "ITEM", 1, ms1.hash(), "北仓密钥", "已交付", "林默当众签批并交付了北仓密钥给周贵。");
        var causality = new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality(
                List.of(new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality.ActorInput(
                        "林默", "清点", "怀疑", List.of(), List.of())),
                List.of(
                        new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality.CausalStep(
                                "林默", "再次交付北仓密钥", "周贵", "接过", "推进", List.of()),
                        new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality.CausalStep(
                                "林默", "清点余账", "周贵", "记录", "收尾", List.of())),
                null, List.of(delivered));
        var scene = new cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan(
                "S1", List.of("林默", "周贵"), "继续交接", "疑虑",
                List.of(delivered), "确认交接", "交接场", List.of(), "库房", "午后", causality, null);
        var plan2 = ChapterPlanItemEntity.builder()
                .chapterNo(2).title("第2章").goal("交接回执")
                .characters(List.of("林默", "周贵")).chapterType(cn.novel.yonren.types.enums.ChapterType.NORMAL)
                .mainLineAdvance("主线").schemaVersion(2).scenes(List.of(scene)).build();
        cn.novel.yonren.domain.novel.service.armory.plan.ScenePlanPolicy.normalize(plan2);

        var ctx = context(null);
        ctx.setStoryDir(STORY_DIR);
        ctx.setChapterOffset(1);
        ctx.setChapterSummaries(new ArrayList<>(List.of(sum1)));
        ctx.setChapterPlanAggregate(ChapterPlanAggregate.builder().storyId("story-1")
                .chapters(new ArrayList<>(List.of(plan2))).build());
        ctx.setPlotStagnationNotices(java.util.Map.of(2, "旧正则停滞提醒不应重复注入"));

        when(storyMemoryService.buildSceneQuery(anyString(), any(), anyList(), anyList())).thenReturn("scene-query");
        when(chapterSummaryService.summarizeWithDiagnostics(any(), any(), anyString(), eq(2), anyString(), anyList(), any(), any()))
                .thenReturn(new ChapterSummaryService.SummaryResult(summary(2), null, null));

        chapterWorker.generateAll(command(), ctx);

        var queryPlanCaptor = ArgumentCaptor.forClass(ChapterPlanItemEntity.class);
        verify(storyMemoryService).buildSceneQuery(anyString(), queryPlanCaptor.capture(), anyList(), anyList());
        ChapterPlanItemEntity itemBeforeRecall = queryPlanCaptor.getValue();
        assertNotNull(itemBeforeRecall.getPlanBinding(), "recallQuery 之前必须已冻结 PlanBinding");
        assertEquals("P2-L1", itemBeforeRecall.getPlanBinding().appliedPatchId(),
                "recallQuery 消费的计划必须已经是 L1 修补后的生效计划");
        var stepsBeforeRecall = itemBeforeRecall.getScenes().get(0).causality().steps();
        assertTrue(stepsBeforeRecall.stream().noneMatch(s -> s.action().contains("再次交付")),
                "重复首次动作必须在进入 recallQuery 和写手前被移除");
        assertFalse(itemBeforeRecall.getScenes().get(0).causality().forbiddenActions().isEmpty(),
                "L1 修补应向场景注入 forbiddenActions");
        assertEquals("P2-L1", ctx.getChapterPlanAggregate().getChapters().get(0).getPlanBinding().appliedPatchId());

        var promptCaptor = ArgumentCaptor.forClass(ChapterWritingPrompt.class);
        verify(llmInvokeService).invokeWriting(any(), any(), promptCaptor.capture(), anyMap());
        String styleWarning = promptCaptor.getValue().render();
        assertTrue(styleWarning != null && styleWarning.contains("【本章节奏提醒（事件级）】"),
                "应使用事件级停滞提醒");
        assertFalse(styleWarning.contains("旧正则停滞提醒不应重复注入"),
                "事件级停滞接管后不应再同时注入旧正则 PlotStagnationPolicy 提醒");
    }

    @Test
    void effectivePlanServiceStopsSafelyWhenClosedEventL2ConflictCannotBeReplanned() throws Exception {
        storyProperties.getNarrative().setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        storyProperties.getNarrative().setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L2);
        storyProperties.getNarrative().setMaxReplansPerCause(0); // 禁止重排，直接触发止损

        var ms1 = new ChapterManuscript(1, "第1章", "林默当众交付密钥。");
        var sum1 = ChapterSummaryEntity.builder()
                .chapterNo(1).title("第1章").summary("交付完成").manuscriptHash(ms1.hash()).build();
        sum1.setNarrativeFrame(cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeFrameBuilder.build(
                cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay.through(List.of(), 0), sum1, ms1,
                List.of(new cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent(
                        "evt-0001", "MAIN", List.of("林默"), "是否交付密钥", "信物",
                        List.of("RESOLVED"),
                        cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent.Origin.CHARACTER_CHOICE,
                        List.of(), List.of())),
                List.of(
                        new cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange(
                                null, "evt-0001",
                                cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange.Kind.OPEN,
                                null, 1,
                                List.of(new cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef(
                                        1, ms1.hash(),
                                        cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef.SourceType.MANUSCRIPT,
                                        "ch1", 0, 4, "林默", "EXPLICIT_NARRATION", null)),
                                null, null, null, null, null, null, null),
                        new cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange(
                                null, "evt-0001",
                                cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange.Kind.CLOSE,
                                cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent.Outcome.RESOLVED, 1,
                                List.of(new cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef(
                                        1, ms1.hash(),
                                        cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef.SourceType.MANUSCRIPT,
                                        "ch1", 4, 8, "当众交付", "EXPLICIT_NARRATION", null)),
                                null, null, null, null, null, null, null)),
                List.of(), "narrative-v1"));

        var stalePlan2 = ChapterPlanItemEntity.builder()
                .chapterNo(2).title("第2章").goal("重演交付")
                .characters(List.of("林默")).schemaVersion(2)
                .scenes(List.of(new cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan(
                        "S1", List.of("林默"), "交付", "阻力", List.of(), "完成", "功能",
                        List.of("evt-0001"), "库房", "上午")))
                .build();
        cn.novel.yonren.domain.novel.service.armory.plan.ScenePlanPolicy.normalize(stalePlan2);
        stalePlan2.setPlanBinding(new PlanBinding(2, "old", "stage-1", 1, null, null, List.of("evt-0001"),
                List.of(new PlanBinding.Dependency(PlanBinding.DependencyKind.REQUIRES_OPEN, "evt-0001", "OPEN", "STAGE")),
                List.of("lock"), null, "v1"));

        var job = new GenerationJob("job-stop");
        var ctx = context(job);
        ctx.setChapterOffset(1);
        ctx.setStoryDir(STORY_DIR);
        ctx.setChapterSummaries(new ArrayList<>(List.of(sum1)));
        ctx.setChapterPlanAggregate(ChapterPlanAggregate.builder().storyId("story-1")
                .chapters(new ArrayList<>(List.of(stalePlan2))).build());

        chapterWorker.generateAll(command(), ctx);

        verify(llmInvokeService, never()).invokeWriting(any(), any(), any(), anyMap());
        assertEquals(GenerationJob.PLAN_ADJUSTMENT_REQUIRED, job.getCurrentStage());
        assertEquals(1, ctx.getChapterSummaries().size(), "阻塞止损后绝不写入失效第2章摘要");
    }
}
