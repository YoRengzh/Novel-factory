package cn.novel.yonren.domain.novel.service.armory.node;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmInvokeService;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowPriorityService;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowSettlementService;
import cn.novel.yonren.domain.novel.service.armory.memory.RollingOutlineService;
import cn.novel.yonren.domain.novel.service.armory.memory.StageExitReviewService;
import cn.novel.yonren.domain.novel.service.armory.quality.SuspenseLadderPolicy;
import cn.novel.yonren.types.enums.PromptScene;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.mockito.Spy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 阶段蓝图节点测试：阶段内复用不调模型、跨边界生成新蓝图、解析失败 fail-soft、prompt 四件套
 */
class BuildStageBlueprintNodeTest {

    /**
     * 伏笔排期表 JSON 片段（第 11-55 章阶段的排期）。
     *
     * 必须带全：缺了它会触发**第三次聚焦补采**，于是所有"恰好调用一次"的断言都会失败。
     * 本夹具的 payoff 全部落在阶段内（≤55）——因为测试未设 `maxChapterCount`，
     * hardTotal 退化为阶段末章，"跨阶段"要求在那种情形下被**条件化跳过**（见
     * `BuildStageBlueprintNode#repairForeshadowSchedule` 的 crossStagePossible）。
     */
    private static final String SCHEDULE_FIELD = "\"foreshadowSchedule\":["
            + "{\"intent\":\"角色戊是否收角色丙为徒\",\"plantChapter\":12,\"payoffChapter\":30},"
            + "{\"intent\":\"某科技公司骗局的最终清算\",\"plantChapter\":20,\"payoffChapter\":45}]";

    /**
     * 章级主线推进的 JSON 片段（第 11-25 章，15 条）。
     *
     * 条数必须**恰好覆盖排期窗**：{@code RollingOutlineService.MAINLINE_WINDOW = 15}，
     * 而 {@code parseMainLinePatch} 会严格校验"章号连续覆盖"——补采只给前几条会被判不可用
     * （半张表比没有更危险：校验会因"缺章"不断驳回，而模型每次补采都只给前几条）。
     */
    private static final String MAINLINE_FIELD = "\"mainLineByChapter\":["
            + "{\"chapterNo\":11,\"advance\":\"【暗线】首次察觉体内异样\"},"
            + "{\"chapterNo\":12,\"advance\":\"【主线】向师姐试探口风\"},"
            + "{\"chapterNo\":13,\"advance\":\"【暗线】确认识海被侵\"},"
            + "{\"chapterNo\":14,\"advance\":\"【成长】暗中翻阅宗门典籍\"},"
            + "{\"chapterNo\":15,\"advance\":\"【暗线】找到前任受害者的记录\"},"
            + "{\"chapterNo\":16,\"advance\":\"【主线】锁定嫌疑人范围\"},"
            + "{\"chapterNo\":17,\"advance\":\"【暗线】设局试探长老\"},"
            + "{\"chapterNo\":18,\"advance\":\"【主线】取得长老的把柄\"},"
            + "{\"chapterNo\":19,\"advance\":\"【暗线】把柄被对方察觉\"},"
            + "{\"chapterNo\":20,\"advance\":\"【主线】遭到伏击身受重伤\"},"
            + "{\"chapterNo\":21,\"advance\":\"【暗线】疗伤期间想通夺舍手法\"},"
            + "{\"chapterNo\":22,\"advance\":\"【成长】找到破解夺舍的阵法\"},"
            + "{\"chapterNo\":23,\"advance\":\"【暗线】布阵失败被反制\"},"
            + "{\"chapterNo\":24,\"advance\":\"【主线】以自身神魂为饵诱敌\"},"
            + "{\"chapterNo\":25,\"advance\":\"【主线】当众揭穿长老身份\"}]";

    /**
     * 正常蓝图夹具：**带悬念档位表 + 章级主线推进**。
     *
     * ⚠️ 这两个字段都不是可选项——缺了任何一个，蓝图节点都会触发对应的"聚焦补采"
     * 再调一次模型（见 {@code prepare_repairsMissingSuspenseLadderByFocusedRecall}），
     * 于是所有"恰好调用一次"的断言都会失败。这里带上它们，代表**正常情形**，
     * 让本类其余用例继续专注于各自要验的东西。
     */
    private static final String VALID_BLUEPRINT_JSON =
            "{\"stageNo\":2,\"startChapter\":11,\"endChapter\":55,\"stageGoal\":\"主角筑基\","
                    + "\"coreSuspense\":\"主角何时发现自己被夺舍\","
                    + "\"suspenseLadder\":[\"完全不知情\",\"察觉异常\",\"找到关键证据\",\"当面对质\"],"
                    + "\"tasks\":[\"突破至筑基期\"],\"carriedTasks\":[],"
                    + MAINLINE_FIELD + ","
                    + SCHEDULE_FIELD + "}";

    @Mock
    private LlmInvokeService llmInvokeService;

    @Mock
    private BuildChapterPlanPromptNode buildChapterPlanPromptNode;

    @Spy
    private RollingOutlineService rollingOutlineService = new RollingOutlineService();

    @Spy
    private ChapterMemoryService chapterMemoryService = new ChapterMemoryService(new ForeshadowPriorityService());

    @Mock
    private StageExitReviewService stageExitReviewService;

    @Mock
    private ForeshadowSettlementService foreshadowSettlementService;

    @Mock
    private IStoryRepository storyRepository;

    @InjectMocks
    private BuildStageBlueprintNode node;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
    }

    private String repetitiveBlueprint() {
        return VALID_BLUEPRINT_JSON
                .replace("【暗线】首次察觉体内异样", "【暗线】发现电脑故障，主角修复电脑，同事震惊")
                .replace("【主线】向师姐试探口风", "【主线】遇到水管难题，主角修好水管，邻居惊叹");
    }

    @Test
    void prepare_doesNotTriggerTemplateRepairOrForeshadowScheduleBackfill() {
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn(repetitiveBlueprint());
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(10).stageBlueprints(new ArrayList<>(List.of(blueprint(1, 1, 10)))).build();

        node.prepareBlueprint(command(45), ctx);

        // 单轨精简：蓝图直接作为软参考交付，不再触发模板返修或伏笔排期二次补采。
        verify(llmInvokeService, times(1)).invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any());
        assertNotNull(ctx.getStageBlueprint());
    }

    @Test
    void prepare_reusesCurrentBlueprintWithoutLlmCall() {
        StageBlueprintEntity current = blueprint(2, 11, 40);
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(15)
                .stageBlueprints(new ArrayList<>(List.of(blueprint(1, 1, 10), current)))
                .build();

        // 本批 5 章（16-20）完全落在第 2 阶段覆盖区间（11-40）内
        node.prepareBlueprint(command(5), ctx);

        verifyNoInteractions(llmInvokeService);
        assertSame(current, ctx.getStageBlueprint());
    }

    @Test
    void fourAndFiveShareOneLongStageAndNeverReviewAnUnwrittenExit() {
        var previous = blueprint(1, 1, 3);
        var command = command(1);
        command.getStoryContextEntity().setChapterGoal("【第一卷·旧城】（1–210章）：第1–45章（2002年—2008年）建立新关系。");
        var ctx = DefaultArmoryFactory.DynamicContext.builder().chapterOffset(3)
                .chapterSummaries(List.of(ChapterSummaryEntity.builder().chapterNo(3).timePoint("2002年1月1日").build()))
                .stageBlueprints(List.of(previous)).build();
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn(VALID_BLUEPRINT_JSON);

        node.prepareBlueprint(command, ctx);
        var covering = ctx.getStageBlueprint();
        assertEquals(4, covering.getStartChapter());
        assertEquals(45, covering.getEndChapter());
        assertNull(covering.getPacingLagYears(), "本批只写一章，不对全阶段跨度强制跳年");
        ctx.setChapterOffset(4);
        node.prepareBlueprint(command, ctx);

        assertSame(covering, ctx.getStageBlueprint());
        assertEquals(2, ctx.getStageBlueprints().size());
        verifyNoInteractions(stageExitReviewService);
        verify(foreshadowSettlementService).reviewStageBreakers(any(), eq(previous), any(), any(), any(), any());
        verify(llmInvokeService, times(1)).invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any());
    }

    @Test
    void crossVolumeWaitsForWrittenStageBeforeGeneratingNextWindow() {
        var before = VolumeBlueprintEntity.builder().volumeNo(1).title("前卷").startChapter(1).endChapter(210).build();
        var after = VolumeBlueprintEntity.builder().volumeNo(2).title("后卷").startChapter(211).endChapter(380).build();
        var legacy = blueprint(5, 180, 230);
        legacy.setExitConditions(List.of("取得实证"));
        legacy.setExitResults(List.of(new StageBlueprintEntity.ExitConditionResult("取得实证", false, null, null, "旧版预核验")));
        var ctx = DefaultArmoryFactory.DynamicContext.builder().chapterOffset(208).volumes(List.of(before, after))
                .currentVolume(after).stageBlueprints(List.of(legacy)).chapterSummaries(List.of(
                        ChapterSummaryEntity.builder().chapterNo(208).summary("真正写完的最后一章。").build(),
                        ChapterSummaryEntity.builder().chapterNo(210).summary("不能用来核验的未来计划。").build())).build();
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn(VALID_BLUEPRINT_JSON);
        node.prepareBlueprint(command(5), ctx);

        assertSame(legacy, ctx.getStageBlueprint());
        assertEquals(180, legacy.getStartChapter());
        assertEquals(210, legacy.getEndChapter());
        assertEquals(List.of("取得实证"), legacy.getExitConditions());
        assertNull(legacy.getExitResults());
        verifyNoInteractions(llmInvokeService);
        ctx.setChapterSummaries(List.of(ChapterSummaryEntity.builder().chapterNo(210).summary("卷末已取得实证。").build()));
        var next = node.prepareStageAt(command(5), ctx, 210);
        assertEquals(211, next.getStartChapter());
        assertEquals(2, next.getVolumeNo());
        assertEquals("后卷", next.getVolumeTitle());
        verifyNoInteractions(stageExitReviewService, foreshadowSettlementService);
        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(llmInvokeService, times(1)).invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), prompts.capture(), any());
        assertTrue(prompts.getAllValues().get(0).contains("第 2 卷《后卷》"));
        assertTrue(prompts.getAllValues().get(0).contains("卷末已取得实证"));
        assertFalse(prompts.getAllValues().get(0).contains("不能用来核验的未来计划"));
    }

    @Test
    void reusedLegacyStageIsClippedAndBecomesFinalOnlyAtTheBookCap() {
        var legacy = blueprint(5, 160, 220);
        legacy.setStoryPhase("NORMAL");
        legacy.setExitConditions(List.of("取得实证"));
        var ctx = DefaultArmoryFactory.DynamicContext.builder().chapterOffset(178).maxChapterCount(180)
                .stageBlueprints(List.of(legacy)).build();

        node.prepareBlueprint(command(1), ctx);

        assertSame(legacy, ctx.getStageBlueprint());
        assertEquals(160, legacy.getStartChapter());
        assertEquals(180, legacy.getEndChapter());
        assertEquals("RESOLUTION", legacy.getStoryPhase());
        assertTrue(legacy.getFinalVolumeDeclared());
        assertEquals(List.of("取得实证"), legacy.getExitConditions());
        verifyNoInteractions(llmInvokeService, stageExitReviewService, foreshadowSettlementService);
    }

    @Test
    void crossVolumeGeneratesShortFirstTailAndLongerNextStage() {
        var before = VolumeBlueprintEntity.builder().volumeNo(1).title("前卷").startChapter(1).endChapter(210).build();
        var after = VolumeBlueprintEntity.builder().volumeNo(2).title("后卷").startChapter(211).endChapter(380).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().chapterOffset(208).volumes(List.of(before, after))
                .currentVolume(after).stageBlueprints(List.of(blueprint(5, 180, 208))).build();
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn(VALID_BLUEPRINT_JSON);

        node.prepareBlueprint(command(5), ctx);

        var first = ctx.getStageBlueprint();
        assertEquals(209, first.getStartChapter());
        assertEquals(210, first.getEndChapter());
        assertEquals(1, first.getVolumeNo());
        assertEquals("前卷", first.getVolumeTitle());
        assertEquals(2, ctx.getStageBlueprints().size());
        ctx.setChapterSummaries(List.of(ChapterSummaryEntity.builder().chapterNo(210).summary("前卷实写完结。").build()));
        var next = node.prepareStageAt(command(5), ctx, 210);
        assertEquals(211, next.getStartChapter());
        assertEquals(240, next.getEndChapter());
        assertEquals(2, next.getVolumeNo());
        verifyNoInteractions(stageExitReviewService, foreshadowSettlementService);
    }

    @Test
    void prepare_generatesNewBlueprintAtStageBoundary() {
        // 模拟 LlmInvokeService 真实契约：把实际使用的 prompt 写入传入的 map
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenAnswer(invocation -> {
                    Map<String, String> prompts = invocation.getArgument(4);
                    prompts.put("system", "system-prompt");
                    prompts.put("user", "user-prompt");
                    return VALID_BLUEPRINT_JSON;
                });
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(10)
                .stageBlueprints(new ArrayList<>(List.of(blueprint(1, 1, 10))))
                .build();

        // 本批 45 章（11-55）：终点 55 恰为钳制区间上界，一次生成即覆盖批次末章
        node.prepareBlueprint(command(45), ctx);

        // 第 11 章跨过第 1 阶段边界 → 生成第 2 阶段蓝图：起点机械给定，终点取模型自定值（55 在 30-80 章钳制区间内）
        StageBlueprintEntity blueprint = ctx.getStageBlueprint();
        assertEquals(2, blueprint.getStageNo());
        assertEquals(11, blueprint.getStartChapter());
        assertEquals(55, blueprint.getEndChapter());
        assertEquals(2, ctx.getStageBlueprints().size());
        // 蓝图 prompt 以 blueprint: 前缀并入 usedPromptMap 供复盘
        assertNotNull(ctx.getUsedPromptMap());
        assertTrue(ctx.getUsedPromptMap().containsKey("blueprint:user"));
    }

    @Test
    void prepare_skipsForeshadowScheduleBackfillAndPreservesExistingSchedules() {
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn(VALID_BLUEPRINT_JSON);
        DefaultArmoryFactory.DynamicContext ctx = contextWithCarriedSchedule(null);
        ForeshadowScheduleEntity previous = ForeshadowScheduleEntity.latestOf(ctx.getForeshadowSchedules());

        node.prepareBlueprint(command(45), ctx);

        // 单轨精简：跳过把普通剧情硬拆成“埋设/回收章”的伏笔排期补采，仅保留原有记录。
        verify(llmInvokeService, times(1)).invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any());
        assertEquals(List.of(previous), ctx.getForeshadowSchedules());
    }

    @Test
    void prepare_skipsRedundantForeshadowScheduleAtExplicitBookCap() {
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn(VALID_BLUEPRINT_JSON);
        DefaultArmoryFactory.DynamicContext ctx = contextWithCarriedSchedule(55);
        ForeshadowScheduleEntity previous = ForeshadowScheduleEntity.latestOf(ctx.getForeshadowSchedules());

        node.prepareBlueprint(command(45), ctx);

        verify(llmInvokeService).invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any());
        assertEquals(55, ctx.getStageBlueprint().getEndChapter());
        assertEquals(List.of(previous), ctx.getForeshadowSchedules());
    }

    private DefaultArmoryFactory.DynamicContext contextWithCarriedSchedule(Integer bookCap) {
        ForeshadowScheduleEntity previous = ForeshadowScheduleEntity.builder()
                .stageNo(1).startChapter(1).endChapter(10)
                .items(List.of(ForeshadowScheduleEntity.ScheduleItem.builder()
                        .intent("失踪账册的来源").plantChapter(5).payoffChapter(35)
                        .status(ForeshadowScheduleEntity.STATUS_PLANTED).build()))
                .build();
        return DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(10).maxChapterCount(bookCap)
                .stageBlueprints(new ArrayList<>(List.of(blueprint(1, 1, 10))))
                .foreshadowSchedules(new ArrayList<>(List.of(previous)))
                .build();
    }

    @Test
    void prepare_freshRunGeneratesStageOne() {
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn(VALID_BLUEPRINT_JSON);
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(0)
                .build();

        // 本批 10 章：首版固定窗口 1-10 恰好覆盖批次，无需链式生成
        node.prepareBlueprint(command(10), ctx);

        StageBlueprintEntity blueprint = ctx.getStageBlueprint();
        assertEquals(1, blueprint.getStageNo());
        assertEquals(1, blueprint.getStartChapter());
        assertEquals(10, blueprint.getEndChapter());
        assertEquals(1, ctx.getStageBlueprints().size());
    }

    @Test
    void prepare_midFlightAdoptionGeneratesAdaptiveFirstBlueprint() {
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn(VALID_BLUEPRINT_JSON);
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(14)
                .build();

        node.prepareBlueprint(command(), ctx);

        // 老故事第 15 章接入：首版蓝图不再写死 1-10，直接从下一章起自适应（终点取模型自定值）
        StageBlueprintEntity blueprint = ctx.getStageBlueprint();
        assertEquals(1, blueprint.getStageNo());
        assertEquals(15, blueprint.getStartChapter());
        assertEquals(55, blueprint.getEndChapter());
    }

    @Test
    void prepare_failSoftOnUnparseableOutput() {
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn("模型胡言乱语，不是 JSON");
        StageBlueprintEntity previous = blueprint(1, 1, 10);
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(10)
                .stageBlueprints(new ArrayList<>(List.of(previous)))
                .build();

        node.prepareBlueprint(command(), ctx);

        // 蓝图是增强件：解析失败回退上一版，不追加、不抛异常、不阻断计划生成
        // 起失败自动重试一次，重试仍失败才降级——两次调用均返回垃圾，行为不变）
        assertSame(previous, ctx.getStageBlueprint());
        assertEquals(1, ctx.getStageBlueprints().size());
        verify(llmInvokeService, times(2)).invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any());
    }

    @Test
    void prepare_retriesOnceThenSucceeds() {
        // 蓝图解析失败自动重试一次——任务/退出条件/排期都挂在蓝图上，
        // 静默降级的代价是整批规划缺位（36-40 章实测排期 71 条原地踏步），重试成本（60s）远低于此
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn("模型胡言乱语，不是 JSON", VALID_BLUEPRINT_JSON);
        StageBlueprintEntity previous = blueprint(1, 1, 10);
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(10)
                .stageBlueprints(new ArrayList<>(List.of(previous)))
                .build();

        node.prepareBlueprint(command(), ctx);

        assertEquals(2, ctx.getStageBlueprints().size());
        assertEquals(11, ctx.getStageBlueprint().getStartChapter());
        assertEquals(55, ctx.getStageBlueprint().getEndChapter(), "重试成功也不提前生成后续阶段");
    }

    @Test
    void prepare_failSoftOnFreshRunKeepsNoBlueprint() {
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn("模型胡言乱语，不是 JSON");
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(0)
                .build();

        node.prepareBlueprint(command(), ctx);

        assertNull(ctx.getStageBlueprint());
        assertNull(ctx.getStageBlueprints());
    }

    @Test
    void prepare_batchSpanningTwoStagesUsesCommittedProgress() {
        // 首发批次 25 章：首版蓝图固定覆盖 1-10，11-25 等第 10 章提交后再定稿
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn(VALID_BLUEPRINT_JSON, VALID_BLUEPRINT_JSON);
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(0)
                .build();

        node.prepareBlueprint(command(25), ctx);

        assertEquals(1, ctx.getStageBlueprints().size());
        StageBlueprintEntity first = ctx.getStageBlueprints().get(0);
        assertEquals(1, first.getStageNo());
        assertEquals(1, first.getStartChapter());
        assertEquals(10, first.getEndChapter());
        assertSame(first, ctx.getStageBlueprint());
        verify(llmInvokeService, times(1)).invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any());
        ctx.setChapterSummaries(List.of(ChapterSummaryEntity.builder().chapterNo(10).summary("双方已作出新的约定。").build()));
        first.setExitResults(List.of(new StageBlueprintEntity.ExitConditionResult("达成约定", true, 10, "已作出新的约定", null)));
        var second = node.prepareStageAt(command(25), ctx, 10);
        assertSame(first, ctx.getStageBlueprints().get(0));
        assertSame(second, ctx.getStageBlueprints().get(1));
        assertEquals(0, ctx.getChapterOffset());
        assertEquals(2, second.getStageNo());
        assertEquals(11, second.getStartChapter());
        // 第 25 章只是批次末章，不强制阶段收束，模型给出的第 55 章仍合法。
        assertEquals(55, second.getEndChapter());
        assertSame(second, ctx.getStageBlueprint());
        verifyNoInteractions(stageExitReviewService);
        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(llmInvokeService, times(2)).invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), prompts.capture(), any());
        assertTrue(prompts.getAllValues().get(1).contains("双方已作出新的约定"));
        assertTrue(prompts.getAllValues().get(1).contains("已达成：达成约定"));
    }

    @Test
    void prepare_resumeBatchInsideExistingWindowReusesWithoutChain() {
        // 续写批次（第 16-20 章）完全落在第 2 阶段蓝图（11-40）内：不生成新蓝图
        StageBlueprintEntity current = blueprint(2, 11, 40);
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(15)
                .stageBlueprints(new ArrayList<>(List.of(blueprint(1, 1, 10), current)))
                .build();

        node.prepareBlueprint(command(5), ctx);

        verifyNoInteractions(llmInvokeService);
        assertEquals(2, ctx.getStageBlueprints().size());
        assertSame(current, ctx.getStageBlueprint());
    }

    @Test
    void prepare_promptCarriesFourInputs() {
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn(VALID_BLUEPRINT_JSON);
        List<ChapterSummaryEntity> summaries = new ArrayList<>();
        for (int no = 1; no <= 15; no++) {
            summaries.add(ChapterSummaryEntity.builder()
                    .chapterNo(no).title("第" + no + "章").summary("剧情推进。").build());
        }
        summaries.get(0).setForeshadowingNew(List.of("古物来历"));
        summaries.get(0).setForeshadowSeeds(List.of(
                new ChapterSummaryEntity.SeedEntry("古物来历", null, 5)));
        StageBlueprintEntity previous = blueprint(1, 1, 10);
        previous.setTasks(List.of("上一版任务"));
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(10)
                .chapterSummaries(summaries)
                .stageBlueprints(new ArrayList<>(List.of(previous)))
                .build();

        // 本批 45 章（11-55）：一次生成即覆盖，prompt 断言基于该窗口
        node.prepareBlueprint(command(45), ctx);

        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(llmInvokeService, times(1)).invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), promptCaptor.capture(), any());
        String prompt = promptCaptor.getAllValues().get(0);
        // 四件套：原始大纲 + 上一版蓝图（结转） + 近章摘要 + 待回收伏笔
        assertTrue(prompt.contains("主角身世之谜"));
        assertTrue(prompt.contains("- 上一版任务"));
        assertTrue(prompt.contains("第10章"));
        assertTrue(prompt.contains("【硬】古物来历（第1章埋）"));
        // 第 11 章触发第 2 阶段：窗口不再写死，由模型自定终点（30-80 章钳制）
        assertTrue(prompt.contains("起点为第 11 章"));
        assertTrue(prompt.contains("窗长约束 30-80 章"));
    }

    private ArmoryCommandEntity command() {
        // 默认百章长篇：阶段窗口保持标准 30-80 章语义，不触发"收束全书"钳制
        return command(100);
    }

    private ArmoryCommandEntity command(int chapterCount) {
        StoryContextEntity story = StoryContextEntity.builder()
                .novel_title("镜中仙途")
                .theme("仙侠")
                .style("热血")
                .protagonist("小陈")
                .outline("主角身世之谜")
                .chapterCount(chapterCount)
                .build();
        return ArmoryCommandEntity.builder().storyContextEntity(story).build();
    }

    @Test
    void prepare_reviewsExitConditionsAndMechanicallyCarriesUnmetInFinalVolume() {
        StageBlueprintEntity previous = blueprint(1, 1, 10);
        previous.setFinalVolumeDeclared(true);
        previous.setExitConditions(List.of("主角突破至炼气九层"));
        // 外部审计判未达成（证据校验失败）；真实服务会把 prompt 写入 sink，mock 需模拟同一契约
        when(stageExitReviewService.recheckAgainstChapterText(any(), eq(previous), any(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(2));
        when(stageExitReviewService.review(any(), eq(previous), any(), any())).thenAnswer(invocation -> {
            Map<String, String> sink = invocation.getArgument(3);
            if (sink != null) {
                sink.put("user", "exit-review-prompt");
            }
            return List.of(new StageBlueprintEntity.ExitConditionResult(
                    "主角突破至炼气九层", false, null, null, "境界仍为炼气八层"));
        });
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenAnswer(invocation -> {
                    Map<String, String> prompts = invocation.getArgument(4);
                    prompts.put("system", "system-prompt");
                    prompts.put("user", "user-prompt");
                    // VALID_BLUEPRINT_JSON 未结转任何任务：机械结转必须补入未达成退出条件
                    return VALID_BLUEPRINT_JSON;
                });
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(10)
                .chapterSummaries(List.of(ChapterSummaryEntity.builder().chapterNo(10).summary("本阶段末章已写完。").build()))
                .stageBlueprints(new ArrayList<>(List.of(previous)))
                .build();

        node.prepareBlueprint(command(45), ctx);

        // 核验先于蓝图生成，未达成条件进入生成 prompt 的结转指令
        verify(stageExitReviewService).review(any(), eq(previous), any(), any());
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(llmInvokeService, times(1)).invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), promptCaptor.capture(), any());
        assertTrue(promptCaptor.getAllValues().get(0).contains("未达成：主角突破至炼气九层"));
        // 机械结转：模型未结转（VALID_BLUEPRINT_JSON carriedTasks 为空），缺失即补
        StageBlueprintEntity blueprint = ctx.getStageBlueprint();
        assertNotNull(blueprint.getCarriedTasks());
        assertTrue(blueprint.getCarriedTasks().stream()
                .anyMatch(t -> t.getContent().contains("【未达成退出条件】主角突破至炼气九层")));
        // 退场规则：未达成条件必须被**原样注入**本阶段退出条件，否则永不被重验；
        // 同时登记继承谱系，供下一轮判定"是否已重验过一次"
        assertTrue(blueprint.getExitConditions().contains("主角突破至炼气九层"),
                "未达成条件须原样注入本阶段 exitConditions 才能进入核验层");
        assertEquals(List.of("主角突破至炼气九层"), blueprint.getInheritedExitConditions());
        // 核验与蓝图 prompt 均入 usedPromptMap 供复盘（合并式不互相覆盖）
        assertTrue(ctx.getUsedPromptMap().containsKey("exit-review:user"));
        assertTrue(ctx.getUsedPromptMap().containsKey("blueprint:user"));
    }

    @Test
    void prepare_unmetConditionReverifiedOnce_thenWrittenOffInFinalVolume() {
        // 退场规则（仅收官卷生效）：上一版已把该条件继承注入（= 已重验过一次），本版仍不达成 ⇒ 强制出账，不再注入
        StageBlueprintEntity previous = blueprint(2, 11, 20);
        previous.setFinalVolumeDeclared(true);
        previous.setExitConditions(List.of("主角突破至炼气九层"));
        previous.setInheritedExitConditions(List.of("主角突破至炼气九层"));
        when(stageExitReviewService.recheckAgainstChapterText(any(), eq(previous), any(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(2));
        when(stageExitReviewService.review(any(), eq(previous), any(), any()))
                .thenReturn(List.of(new StageBlueprintEntity.ExitConditionResult(
                        "主角突破至炼气九层", false, null, null, "境界仍为炼气八层")));
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenAnswer(invocation -> {
                    Map<String, String> prompts = invocation.getArgument(4);
                    prompts.put("user", "user-prompt");
                    return VALID_BLUEPRINT_JSON;
                });
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(20)
                .chapterSummaries(List.of(ChapterSummaryEntity.builder().chapterNo(20).summary("最后一章已写完。").build()))
                .stageBlueprints(new ArrayList<>(List.of(previous)))
                .build();

        node.prepareBlueprint(command(45), ctx);

        StageBlueprintEntity blueprint = ctx.getStageBlueprint();
        assertFalse(blueprint.getExitConditions().contains("主角突破至炼气九层"),
                "重验一次仍不达成 ⇒ 不再注入，避免单调累积");
        assertTrue(blueprint.getCarriedTasks().stream().anyMatch(t ->
                        t.getContent().contains("【未达成退出条件·出账】") && "放弃".equals(t.getStatus())),
                "应记一条『放弃 + 机械出账』结转，交人工复盘裁定");
    }

    @Test
    void prepare_normalStageDoesNotMechanicallyCarryUnmetExitConditions() {
        StageBlueprintEntity previous = blueprint(1, 1, 10);
        previous.setFinalVolumeDeclared(false);
        previous.setExitConditions(List.of("主角突破至炼气九层"));
        when(stageExitReviewService.recheckAgainstChapterText(any(), eq(previous), any(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(2));
        when(stageExitReviewService.review(any(), eq(previous), any(), any()))
                .thenReturn(List.of(new StageBlueprintEntity.ExitConditionResult(
                        "主角突破至炼气九层", false, null, null, "境界仍为炼气八层")));
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn(VALID_BLUEPRINT_JSON);
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(10)
                .chapterSummaries(List.of(ChapterSummaryEntity.builder().chapterNo(10).summary("本阶段末章已写完。").build()))
                .stageBlueprints(new ArrayList<>(List.of(previous)))
                .build();

        node.prepareBlueprint(command(45), ctx);

        StageBlueprintEntity blueprint = ctx.getStageBlueprint();
        assertFalse(blueprint.getExitConditions().contains("主角突破至炼气九层"),
                "常规非收官卷不再把旧未达成退出条件机械灌入新阶段");
        assertTrue(blueprint.getCarriedTasks() == null || blueprint.getCarriedTasks().stream()
                .noneMatch(t -> t.getContent().contains("【未达成退出条件】")));
    }

    /**
     * 悬念档位缺失时的**聚焦补采**：主调用漏了档位表 → 必须再问一次并把结果合并进蓝图。
     *
     * 这条守的是实测踩到的坑：把"给出档位表"当作完整蓝图 prompt 里的第 11 条要求，
     * 模型会在长 prompt 里静默省略它；若就此放过，档位表恒为 null，
     * 锚块不注入、校验跳过、指标不出——整条"主线推进"链路**一声不响地空转**。
     */
    @Test
    void prepare_skipsSecondaryMainLineBackfillWhenStageBlueprintOmitsMainLine() {
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn("{\"stageGoal\":\"目标\",\"endChapter\":55,\"tasks\":[\"任务\"],\"carriedTasks\":[]}");
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(10)
                .stageBlueprints(new ArrayList<>(List.of(blueprint(1, 1, 10))))
                .build();

        node.prepareBlueprint(command(45), ctx);

        StageBlueprintEntity blueprint = ctx.getStageBlueprint();
        assertNotNull(blueprint);
        assertEquals("目标", blueprint.getStageGoal());
        verify(llmInvokeService, times(1))
                .invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any());
    }

    private StageBlueprintEntity blueprint(int stageNo, int start, Integer end) {
        return StageBlueprintEntity.builder()
                .stageNo(stageNo)
                .startChapter(start)
                .endChapter(end)
                .build();
    }

    @Test
    void prepare_backFillsVolumeOwnershipFromCurrentVolume() {
        // 模型输出自带 arcNo/arcGoal，但卷号/卷标题被机械回填（不信任模型重算）
        // 章级主线推进字段也带上——缺了它会额外触发一次聚焦补采（见类注释的夹具说明）
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn("{\"stageGoal\":\"目标\",\"endChapter\":55,\"arcNo\":3,\"arcGoal\":\"外门立身\","
                        + "\"coreSuspense\":\"外门何时露出破绽\","
                        + "\"suspenseLadder\":[\"无人察觉\",\"个别弟子起疑\",\"当众揭穿\"],"
                        + "\"mainLineByChapter\":[{\"chapterNo\":11,\"advance\":\"【暗线】弟子首次察觉异常\"},"
                        + "{\"chapterNo\":12,\"advance\":\"【主线】向执事试探口风\"}],"
                        + SCHEDULE_FIELD + "}");
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(10)
                .currentVolume(VolumeBlueprintEntity.builder()
                        .volumeNo(1).title("外门篇").startChapter(1).endChapter(300).build())
                .stageBlueprints(new ArrayList<>(List.of(blueprint(1, 1, 10))))
                .build();

        node.prepareBlueprint(command(45), ctx);

        StageBlueprintEntity blueprint = ctx.getStageBlueprint();
        // 卷号/卷标题机械回填自当前卷
        assertEquals(1, blueprint.getVolumeNo());
        assertEquals("外门篇", blueprint.getVolumeTitle());
        // arcNo/arcGoal 保留模型自报
        assertEquals(3, blueprint.getArcNo());
        assertEquals("外门立身", blueprint.getArcGoal());
        // 当前卷方向锚进入生成 prompt
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(llmInvokeService, times(1)).invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), promptCaptor.capture(), any());
        assertTrue(promptCaptor.getAllValues().get(0).contains("【所属卷方向锚】"));
    }

    @Test
    void prepare_withoutVolume_leavesOwnershipNull() {
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn(VALID_BLUEPRINT_JSON);
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(10)
                .stageBlueprints(new ArrayList<>(List.of(blueprint(1, 1, 10))))
                .build();

        node.prepareBlueprint(command(45), ctx);

        // 存量/无卷：不注入方向锚，归属字段保持 null（两段式）
        StageBlueprintEntity blueprint = ctx.getStageBlueprint();
        assertNull(blueprint.getVolumeNo());
        assertNull(blueprint.getVolumeTitle());
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(llmInvokeService, times(1)).invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), promptCaptor.capture(), any());
        assertTrue(!promptCaptor.getAllValues().get(0).contains("【所属卷方向锚】"));
    }

    // ===== stageEnd 重锚回填（修正 + 下限口径改造）=====

    /**
     * 快进段夹具：小窗口不能提前继承后段完整预算，避免计划年份单向抬升。
     */
    private static final String FAST_FORWARD_GOAL =
            "【卷二·测试】(131-240章)：221-230章 2012年冬至2013年（14岁） 初三与中考；"
                    + "231-240章 2013年秋至2016年夏（14-17岁） 高中三年（快进段）；"
                    + "【卷三·测试】(241-420章)：241-250章 2016年秋（17岁） 大一新生报到。";

    // ===== 追进度字段接线（此前是死代码）=====

    /**
     * 三个 {@code transient} pacing 字段此前**没有任何一处赋值**——注释写着"由 BuildStageBlueprintNode
     * 计算、ChapterPlanSegmentPlanner 消费"，而消费端 {@code jumpRequired} 依赖它们，
     * 于是恒为 false，设计好的"跳接段 fail-closed"从未生效。本测试锁定"必须被赋值"。
     */
    private StageBlueprintEntity invokeWirePacing(String goal, int start, int end, Integer anchorYear)
            throws Exception {
        ChapterSummaryEntity anchor = ChapterSummaryEntity.builder().chapterNo(start - 1).build();
        if (anchorYear != null) {
            anchor.setTimePoint(anchorYear + "年夏");
        }
        StageBlueprintEntity blueprint = StageBlueprintEntity.builder()
                .stageNo(36).startChapter(start).endChapter(end).build();
        var m = BuildStageBlueprintNode.class.getDeclaredMethod("wirePacingFields",
                StoryContextEntity.class, List.class, StageBlueprintEntity.class);
        m.setAccessible(true);
        m.invoke(node, StoryContextEntity.builder().chapterGoal(goal).build(),
                List.of(anchor), blueprint);
        return blueprint;
    }

    /** 阶段未开始：整窗口都要走 → 滞后 = 窗口年数（快进段 3 年） */
    @Test
    void wirePacing_setsLagForUnstartedFastForwardStage() throws Exception {
        StageBlueprintEntity bp = invokeWirePacing(FAST_FORWARD_GOAL, 231, 240, 2012);

        assertEquals(2012, bp.getPacingAnchorYear(), "锚点取最新摘要年份");
        assertEquals(2015, bp.getPacingBudgetStartYear(), "预算 = 锚点 + 窗口增量 3 年");
        assertEquals(3, bp.getPacingLagYears(), "阶段未开始 → 滞后 = 整个窗口年数");
    }

    /**
     * 短窗口：增量 1 年 → 滞后 1 年，**低于硬跳阈值 2**，不触发 fail-closed 强制跳接
     * （那会整批终止），交由章后欠账回灌逐章追讨。字段仍写入，供观测与诊断。
     */
    @Test
    void wirePacing_shortWindowDoesNotTriggerHardJump() throws Exception {
        StageBlueprintEntity bp = invokeWirePacing(FAST_FORWARD_GOAL, 238, 242, 2012);

        assertEquals(2013, bp.getPacingBudgetStartYear());
        assertEquals(1, bp.getPacingLagYears(), "滞后 1 年记录在案");
        assertTrue(bp.getPacingLagYears() < 2, "低于硬跳阈值 → 消费端 jumpRequired=false，不硬停批次");
    }

    /** 无年份锚时不臆造：全部字段保持 null，消费端自然休眠（与引入前行为一致） */
    @Test
    void wirePacing_skipsWithoutYearAnchor() throws Exception {
        StageBlueprintEntity bp = invokeWirePacing(FAST_FORWARD_GOAL, 231, 240, null);

        assertNull(bp.getPacingAnchorYear());
        assertNull(bp.getPacingBudgetStartYear());
        assertNull(bp.getPacingLagYears());
    }

    @Test
    void prepare_singleBlueprintCallKeepsDynamicReferencesAndNoSecondaryRepair() {
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn("{\"stageNo\":2,\"startChapter\":11,\"endChapter\":55,\"stageGoal\":\"主角筑基\"}");
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(10).stageBlueprints(new ArrayList<>(List.of(blueprint(1, 1, 10)))).build();

        node.prepareBlueprint(command(45), ctx);

        ArgumentCaptor<cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext> ctxCaptor =
                ArgumentCaptor.forClass(cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext.class);
        verify(llmInvokeService, times(1)).invoke(any(), eq(PromptScene.STAGE_BLUEPRINT),
                ctxCaptor.capture(), anyString(), any());
        assertFalse(ctxCaptor.getValue().isSkipDynamicReferences(), "主蓝图生成保持动态资料注入");
    }

    @Test
    void cancelledExitReviewDoesNotPublishConcurrentSettlement() throws Exception {
        var previous = blueprint(1, 1, 10);
        previous.setExitConditions(List.of("确认角色下落"));
        var job = new cn.novel.yonren.domain.novel.service.job.GenerationJob("cancel-stage-exit");
        var started = new java.util.concurrent.CountDownLatch(1);
        var cancelled = new java.util.concurrent.CountDownLatch(1);
        var ctx = DefaultArmoryFactory.DynamicContext.builder().chapterOffset(10).job(job)
                .chapterSummaries(List.of(ChapterSummaryEntity.builder().chapterNo(10).summary("实际阶段末章。").build()))
                .storyDir(java.nio.file.Path.of("story"))
                .stageBlueprints(new ArrayList<>(List.of(previous))).build();
        when(foreshadowSettlementService.reviewStageBreakers(any(), eq(previous), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    started.countDown();
                    org.junit.jupiter.api.Assertions.assertTrue(cancelled.await(5, java.util.concurrent.TimeUnit.SECONDS));
                    return List.of(new cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity.SettlementDecision());
                });
        when(stageExitReviewService.review(any(), eq(previous), any(), any())).thenAnswer(invocation -> {
            org.junit.jupiter.api.Assertions.assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS));
            job.requestCancel();
            cancelled.countDown();
            job.checkActive();
            return null;
        });
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            node.setParallelLlmExecutor(pool);
            org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.CancellationException.class,
                    () -> node.prepareBlueprint(command(30), ctx));
            verify(foreshadowSettlementService, never()).applyStageDecisions(any(), any(), any(), any());
            verify(storyRepository, never()).writeForeshadowSettlements(any(), any());
        } finally {
            cancelled.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void prepare_recordsPrimaryUsedPromptsWithoutSecondaryMainLineRepair() {
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenAnswer(inv -> {
                    Map<String, String> used = inv.getArgument(4);
                    used.put("main-key", "main-val");
                    return "{\"stageNo\":2,\"startChapter\":11,\"endChapter\":40,\"stageGoal\":\"主角筑基\"}";
                });
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(10).stageBlueprints(new ArrayList<>(List.of(blueprint(1, 1, 10)))).build();

        node.prepareBlueprint(command(30), ctx);

        assertNotNull(ctx.getStageBlueprint());
        assertEquals("main-val", ctx.getUsedPromptMap().get("blueprint:main-key"));
        verify(llmInvokeService, times(1)).invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any());
    }

    @Test
    void prepare_skipsExternalExitReviewWhenAuditDisabledByDefault() {
        var props = new cn.novel.yonren.domain.novel.config.StoryProperties();
        org.springframework.test.util.ReflectionTestUtils.setField(node, "storyProperties", props);
        var previous = blueprint(1, 1, 10);
        previous.setExitConditions(List.of("完成第一阶段目标"));
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn(VALID_BLUEPRINT_JSON);
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(10)
                .stageBlueprints(new ArrayList<>(List.of(previous)))
                .chapterSummaries(List.of(ChapterSummaryEntity.builder().chapterNo(10).summary("第10章摘要").build()))
                .build();

        node.prepareBlueprint(command(30), ctx);

        verifyNoInteractions(stageExitReviewService);
        verifyNoInteractions(foreshadowSettlementService);
        assertEquals(2, ctx.getStageBlueprints().size());
    }

    @Test
    void prepare_skipsBreakerSettlementAndLegacyBlueprintForeshadowsWhenAutoExtractDisabledEvenIfAuditEnabled() {
        var props = new cn.novel.yonren.domain.novel.config.StoryProperties();
        props.getAudit().setEnabled(true);
        props.getSummary().setAutoExtractForeshadow(false);
        org.springframework.test.util.ReflectionTestUtils.setField(node, "storyProperties", props);

        var previous = blueprint(1, 1, 10);
        List<ChapterSummaryEntity> summaries = new ArrayList<>();
        for (int no = 1; no <= 10; no++) {
            summaries.add(ChapterSummaryEntity.builder().chapterNo(no).title("第" + no + "章").summary("剧情推进。").build());
        }
        summaries.get(0).setForeshadowingNew(List.of("陈年旧伏笔"));
        summaries.get(0).setForeshadowSeeds(List.of(new ChapterSummaryEntity.SeedEntry("陈年旧伏笔", null, 5)));
        when(llmInvokeService.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn(VALID_BLUEPRINT_JSON);
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(10)
                .stageBlueprints(new ArrayList<>(List.of(previous)))
                .chapterSummaries(summaries)
                .build();

        node.prepareBlueprint(command(45), ctx);

        verifyNoInteractions(foreshadowSettlementService);
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(llmInvokeService, times(1)).invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), promptCaptor.capture(), any());
        assertFalse(promptCaptor.getValue().contains("陈年旧伏笔"),
                "关闭自动伏笔时新阶段蓝图 prompt 不应注入旧自动伏笔账：" + promptCaptor.getValue());

        // 显式开启 autoExtractForeshadow 后恢复阶段清账调用
        props.getSummary().setAutoExtractForeshadow(true);
        DefaultArmoryFactory.DynamicContext ctxOn = DefaultArmoryFactory.DynamicContext.builder()
                .chapterOffset(10)
                .stageBlueprints(new ArrayList<>(List.of(previous)))
                .chapterSummaries(summaries)
                .build();
        node.prepareBlueprint(command(45), ctxOn);
        verify(foreshadowSettlementService).reviewStageBreakers(any(), eq(previous), any(), any(), any(), any());
    }
}
