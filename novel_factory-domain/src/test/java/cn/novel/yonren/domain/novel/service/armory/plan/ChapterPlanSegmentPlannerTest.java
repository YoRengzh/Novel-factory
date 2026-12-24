package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.model.aggregate.ChapterPlanAggregate;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmInvokeService;
import cn.novel.yonren.domain.novel.service.armory.llm.PlanBranchService;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowReplay;
import cn.novel.yonren.domain.novel.service.job.GenerationJob;
import cn.novel.yonren.types.exception.AppException;
import com.alibaba.fastjson2.JSON;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 章节计划段规划执行器测试：三条规划路径（链式单段/链式分段/worker 惰性）共用的闭环——* 三级降级 + 章数纠错、编号平移、结构校验、主线推进闸门（驳回→带反馈重规划→二次放行）、
 * 分支推演回退。LlmInvokeService / PlanBranchService 打桩，其余全部真实执行
 */
class ChapterPlanSegmentPlannerTest {

    /**
     * 四档文案互不共享字符：夹具事件以档位原文收尾，若档位间共享前缀（如"双方"），
     * 会把事件模板的共享段顶过 10 字判定线、误触跨章场景重演校验（实测踩过）
     */
    private static final List<String> LADDER = List.of("彼此不知", "有人起疑", "互持实证", "摊牌对质");

    @Mock
    private LlmInvokeService llmInvokeService;

    @Mock
    private PlanBranchService planBranchService;

    private ChapterPlanSegmentPlanner planner;

    private final Map<String, String> usedPromptMap = new HashMap<>();

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        planner = new ChapterPlanSegmentPlanner(llmInvokeService, planBranchService);
        when(planBranchService.enabled()).thenReturn(false);
    }

    @Test
    void openThreadsUseAsOfLedgerAndDoNotTrustVersionedRawOrFutureClosures() {
        String content = "调查借阅名单";
        var voidSeed = new ChapterSummaryEntity.SeedEntry(content, null, 3);
        voidSeed.setForeshadowId("F1-1");
        var openSeed = new ChapterSummaryEntity.SeedEntry(content, null, 3);
        openSeed.setForeshadowId("F2-1");
        var a = ChapterSummaryEntity.builder().chapterNo(1).foreshadowingNew(List.of(content))
                .foreshadowSeeds(List.of(voidSeed)).build();
        var b = ChapterSummaryEntity.builder().chapterNo(2).foreshadowingNew(List.of(content))
                .foreshadowSeeds(List.of(openSeed)).build();
        var end = ChapterSummaryEntity.builder().chapterNo(3).manuscriptHash("v1")
                .foreshadowingResolved(List.of(content, "F2-1"))
                .foreshadowResult(new ForeshadowChapterResult(ForeshadowChapterResult.CURRENT_VERSION,
                        "v1", List.of(), List.of())).build();
        var future = ChapterSummaryEntity.builder().chapterNo(4).foreshadowingResolved(List.of("F2-1")).build();
        var decision = ForeshadowSettlementEntity.SettlementDecision.builder().chapterNo(1).content(content)
                .foreshadowId("F1-1").decision(ForeshadowSettlementEntity.DECISION_VOID).build();
        var settlements = List.of(ForeshadowSettlementEntity.builder().stageEndChapter(3)
                .decisions(List.of(decision)).build());
        var history = List.of(future, a, b, end);

        assertEquals(List.of(content), ChapterPlanSegmentPlanner.openThreadsOf(
                ForeshadowReplay.through(history, settlements, 3)));
        assertEquals(List.of(), ChapterPlanSegmentPlanner.openThreadsOf(
                ForeshadowReplay.through(history, settlements, 4)));
    }

    @Test
    void projectsV2ScenesAtBothInitialAndRollingSegmentBoundaries() {
        String raw = """
                {"chapters":[{"chapterNo":1,"schemaVersion":2,"title":"归还",
                  "goal":"领回信物","endingHook":"乙将信物交还","chapterType":"normal",
                  "scenes":[{"id":"return","characters":["甲","乙"],"intention":"甲索回信物",
                    "resistance":"乙想再借一天","outcome":"乙交还信物","function":"归还"}]}]}
                """;
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(raw);
        for (int start : List.of(1, 3)) {
            var item = planner.planSegment(null, PromptContext.builder().build(), "规划", start, start,
                    null, List.of(), usedPromptMap).plan().getChapters().get(0);
            assertEquals(start, item.getChapterNo());
            assertEquals(List.of("甲", "乙"), item.getCharacters());
            assertEquals(1, item.getKeyEvents().size());
            assertTrue(item.getKeyEvents().get(0).contains("乙交还信物"));
        }
    }

    @Test
    void unsupportedPrerequisiteIsHandedOffOnceWithoutReplanningOrWriterFeedback() {
        var repository = org.mockito.Mockito.mock(cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(planner, "storyRepository", repository);
        String unsupported = plotDraft("取回", "接手人领走了凭据").replace("\"id\":\"ch3-sc1\"",
                "\"id\":\"ch3-sc1\",\"causality\":{\"constraints\":[{\"ledger\":\"ITEM\",\"subject\":\"转让单\",\"chapterNo\":2}]}");
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any())).thenReturn(unsupported);
        var planned = planner.planSegment(new StoryVO(), PromptContext.builder().build(), "规划", 3, 3, null,
                List.of(), usedPromptMap, List.of(), List.of(), null, java.nio.file.Path.of("story"));
        assertEquals("取回", planned.plan().getChapters().get(0).getTitle());
        assertEquals(null, planned.residualGateIssues());
        verify(llmInvokeService, times(1)).invoke(any(), any(), any(), anyString(), any());
    }

    private static String plotDraft(String title, String outcome) {
        return """
                {"chapters":[{"chapterNo":3,"schemaVersion":2,"title":"%s","goal":"处理旧单",
                  "scenes":[{"id":"ch3-sc1","characters":["秦瑛"],"intention":"复核这张转让单",
                    "resistance":"手中的手续不齐","outcome":"%s","function":"承接"}],
                  "timeAdvance":"","endingHook":"街口有人敲门","chapterType":"normal"}]}
                """.formatted(title, outcome);
    }

    /** 档位 compliant 的 3 章计划（逐档前进） */
    private static String compliantPlan() {
        return planJson("1", LADDER.get(0), "2", LADDER.get(1), "3", LADDER.get(2));
    }

    /** 档位原地踏步的 3 章计划（全部停在第二档，非 transition） */
    private static String stagnantPlan() {
        return planJson("1", LADDER.get(1), "2", LADDER.get(1), "3", LADDER.get(1));
    }

    /** 档位逐章不同：既满足停留规则，也满足"相邻章不得逐字相同" */
    private static String distinctPlan() {
        return planJson("1", LADDER.get(0), "2", LADDER.get(1), "3", LADDER.get(2));
    }

    /** 与 {@link #planJson} 同构但**缺 dialogueScenes**：专测对话承载闸门的"缺声明"分支 */
    private static String planJsonMissingDialogue(String... noAndBeat) {
        return planJson(false, noAndBeat);
    }

    private static String planJson(String... noAndBeat) {
        return planJson(true, noAndBeat);
    }

    /**
     * 计划 JSON 夹具。事件文本以**档位原文收尾**：档位逐章不同时，跨章关键事件的共享模板
     * 片段均 <10 字，不会误触「跨章场景重演」校验（stagnant 夹具全章同档，属预期失败用例，
     * 多报一条重演不影响断言）。dialogueScenes 为合规声明（≥2 条逐字复制 + 双人名 + 单人事件
     * 不过半），使夹具默认通过对话承载闸门，各用例只针对自己要测的闸门。
     */
    private static String planJson(boolean withDialogueScenes, String... noAndBeat) {
        StringBuilder sb = new StringBuilder("{\"chapters\":[");
        for (int i = 0; i < noAndBeat.length; i += 2) {
            if (i > 0) {
                sb.append(",");
            }
            String beat = noAndBeat[i + 1];
            String scene1 = "角色甲与角色乙商议" + beat;
            String scene2 = "角色乙向角色甲求证" + beat;
            sb.append("{\"chapterNo\":").append(noAndBeat[i])
                    .append(",\"title\":\"第").append(noAndBeat[i]).append("章\",\"goal\":\"目标\",")
                    .append("\"characters\":[\"角色甲\",\"角色乙\"],")
                    .append("\"keyEvents\":[\"").append(scene1).append("\",\"").append(scene2)
                    .append("\",\"角色甲独自复盘").append(beat).append("\"],");
            if (withDialogueScenes) {
                sb.append("\"dialogueScenes\":[\"").append(scene1).append("\",\"").append(scene2).append("\"],");
            }
            sb.append("\"timeAdvance\":\"推进3天，至2003年1月").append(noAndBeat[i]).append("日\",")
                    .append("\"endingHook\":\"悬念\",")
                    .append("\"chapterType\":\"normal\",\"suspenseBeat\":\"").append(beat).append("\"}");
        }
        return sb.append("]}").toString();
    }

    private StageBlueprintEntity blueprintWithLadder() {
        return StageBlueprintEntity.builder()
                .stageNo(1).startChapter(1).endChapter(3)
                .coreSuspense("双方身份")
                .suspenseLadder(LADDER)
                .build();
    }

    /** 带章级主线推进的蓝图：与档位表是两个维度（档位答"走到第几格"，本项答"这章做了什么"） */
    private StageBlueprintEntity blueprintWithMainLine() {
        return StageBlueprintEntity.builder()
                .stageNo(1).startChapter(1).endChapter(3)
                .coreSuspense("双方身份")
                .suspenseLadder(LADDER)
                .mainLineByChapter(List.of(
                        new StageBlueprintEntity.MainLineBeat(1, "角色戊首次听到投资提议"),
                        new StageBlueprintEntity.MainLineBeat(2, "角色戊翻看凭证起疑"),
                        new StageBlueprintEntity.MainLineBeat(3, "夫妻夜谈定下对策")))
                .build();
    }

    /**
     * 章级主线推进闸门必须接进规划器——章计划未回填 mainLineAdvance 时要打回重规划，
     * 且回注文本必须**点名问题**（否则"重规划"只是原样重生成一遍）。
     */
    @Test
    void planSegment_sameCoarseRungWithVerifiedDistinctAdvancesDoesNotReplan() {
        StageBlueprintEntity blueprint = blueprintWithMainLine();
        ChapterPlanAggregate aggregate = ChapterPlanChecks.parseLenient(compliantPlan());
        for (int i = 0; i < aggregate.getChapters().size(); i++) {
            aggregate.getChapters().get(i).setSuspenseBeat(LADDER.get(1));
            aggregate.getChapters().get(i).setMainLineAdvance(blueprint.getMainLineByChapter().get(i).getAdvance());
        }
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(JSON.toJSONString(aggregate));

        ChapterPlanSegmentPlanner.PlannedSegment planned = planner.planSegment(
                new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 3, blueprint, null, usedPromptMap);

        assertEquals(3, planned.plan().getChapters().size());
        verify(llmInvokeService, times(1)).invoke(any(), any(), any(), anyString(), any());
    }

    @Test
    void formattingOnlyBeatVariantIsCanonicalizedWithoutAnotherPlanningCall() {
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(planJson("1", "彼此，不知。"));

        var planned = planner.planSegment(new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 1, blueprintWithLadder(), null, usedPromptMap);

        assertEquals(LADDER.get(0), planned.plan().getChapters().get(0).getSuspenseBeat());
        verify(llmInvokeService, times(1)).invoke(any(), any(), any(), anyString(), any());
    }

    @Test
    void planSegment_skipsHoldGateWithoutUsableLadder() {
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(distinctPlan());

        ChapterPlanSegmentPlanner.PlannedSegment planned = planner.planSegment(
                new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 3, null, null, usedPromptMap);

        assertEquals(3, planned.plan().getChapters().size());
        verify(llmInvokeService, times(1)).invoke(any(), any(), any(), anyString(), any());
    }

    @Test
    void planSegment_shiftsBatchLocalNumbersAndValidatesStructure() {
        // 模型输出段内编号 1..3，段起点 71：平移为全局编号后结构校验通过
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(planJson("1", LADDER.get(0), "2", LADDER.get(1), "3", LADDER.get(2)));

        ChapterPlanSegmentPlanner.PlannedSegment planned = planner.planSegment(
                new StoryVO(), PromptContext.builder().build(), "prompt",
                71, 73, blueprintWithLadder(), null, usedPromptMap);

        assertEquals(List.of(71, 72, 73),
                planned.plan().getChapters().stream().map(c -> c.getChapterNo()).toList());
    }

    @Test
    void planSegment_structureFailure_terminatesBatch() {
        // 可解析、章数正确，但编号不连续：结构校验直接判死（不重试——这是结构性故障）
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(planJson("5", LADDER.get(0)));

        assertThrows(AppException.class, () -> planner.planSegment(
                new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 1, blueprintWithLadder(), null, usedPromptMap));
    }

    @Test
    void planSegment_countMismatch_retriesWithCorrection() {
        // 章数不符（预期 3 实际 1）：计入失败并带纠错指令重试
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(planJson("1", LADDER.get(0)), compliantPlan());

        ChapterPlanSegmentPlanner.PlannedSegment planned = planner.planSegment(
                new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 3, blueprintWithLadder(), null, usedPromptMap);

        assertEquals(3, planned.plan().getChapters().size());
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(llmInvokeService, times(2)).invoke(any(), any(), any(), promptCaptor.capture(), any());
        assertTrue(promptCaptor.getAllValues().get(1).contains("数量纠错"),
                "第二次调用应注入数量纠错指令");
    }

    @Test
    void planSegment_branchExplorationFeedsDirectionIntoPlanCall() {
        when(planBranchService.enabled()).thenReturn(true);
        when(planBranchService.exploreAndPick(any(), any(), anyString(), anyString(), any(), any()))
                .thenReturn("{\"structure\":\"双线并进\",\"direction\":\"先抑后扬\",\"risks\":[\"节奏压力\"]}");
        when(llmInvokeService.invoke(any(), any(), any(), contains("【已选规划方向】"), any()))
                .thenReturn(compliantPlan());

        ChapterPlanSegmentPlanner.PlannedSegment planned = planner.planSegment(
                new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 3, blueprintWithLadder(), null, usedPromptMap);

        assertNotNull(planned);
        assertEquals(3, planned.plan().getChapters().size());
        // 正式计划调用必须携带胜出方向；分支方向调用发生（2 稿 + 评审均走 mock）
        verify(llmInvokeService, times(1)).invoke(any(), any(), any(), contains("【已选规划方向】"), any());
    }

    @Test
    void planSegment_branchFails_fallsBackToSingleDraft() {
        // 分支推演未产出可用方向：静默回退单稿路径，不失败
        when(planBranchService.enabled()).thenReturn(true);
        when(planBranchService.exploreAndPick(any(), any(), anyString(), anyString(), any(), any()))
                .thenReturn(null);
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(compliantPlan());

        ChapterPlanSegmentPlanner.PlannedSegment planned = planner.planSegment(
                new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 3, blueprintWithLadder(), null, usedPromptMap);

        assertEquals(3, planned.plan().getChapters().size());
        verify(llmInvokeService, times(1)).invoke(any(), any(), any(), anyString(), any());
    }

    /**
     * 取消在重试轮次头部生效：第一轮输出章数不符 → 置位取消 → 第二轮**不得发出**，
     * 且以取消语义（AppException）终止而非"计划彻底失败"。
     */
    @Test
    void planSegment_cancelRequestedBetweenAttempts_stopsBeforeNextCall() {
        GenerationJob job = new GenerationJob("job-cancel-1");
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenAnswer(invocation -> {
                    // 第一次调用已发出，模拟用户在响应返回前点了取消
                    job.requestCancel();
                    return planJson("1", LADDER.get(0));
                });

        assertThrows(AppException.class, () -> planner.planSegment(
                new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 3, blueprintWithLadder(), null, usedPromptMap, null, null, job));
        // 取消后不再重试：总共只发生一次模型调用
        verify(llmInvokeService, times(1)).invoke(any(), any(), any(), anyString(), any());
    }

    @Test
    void successfulPlanResponseCannotSwallowCancellationOrBudgetEvenWithReviewOff() {
        for (boolean budget : List.of(false, true)) {
            GenerationJob job = new GenerationJob("cancel-after-success-" + budget);
            when(llmInvokeService.invoke(any(), any(), any(), anyString(), any())).thenAnswer(call -> {
                if (budget) job.setBudgetExceeded(true); else job.requestCancel();
                return compliantPlan();
            });
            Class<? extends RuntimeException> expected = budget
                    ? GenerationJob.BudgetExceededException.class : AppException.class;
            assertThrows(expected, () -> planner.planSegment(new StoryVO(), PromptContext.builder().build(), "prompt",
                    1, 3, blueprintWithLadder(), null, usedPromptMap, null, null, job));
        }
        verify(llmInvokeService, times(2)).invoke(any(), any(), any(), anyString(), any());
    }

    /** 取消信号在首次调用前已置位：一次模型调用都不应发出 */
    @Test
    void planSegment_alreadyCancelled_makesNoCall() {
        GenerationJob job = new GenerationJob("job-cancel-2");
        job.requestCancel();

        assertThrows(AppException.class, () -> planner.planSegment(
                new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 3, blueprintWithLadder(), null, usedPromptMap, null, null, job));
        verify(llmInvokeService, never()).invoke(any(), any(), any(), anyString(), any());
    }

    @Test
    void singleChapterRollingSkipsHardJumpAfterAnchorCatchesUp_andInvalidJsonRetryAvoidsMinusOne() {
        StageBlueprintEntity lagTwo = StageBlueprintEntity.builder()
                .stageNo(1).startChapter(1).endChapter(5).suspenseLadder(LADDER).build();
        lagTwo.setPacingBudgetStartYear(2050);
        lagTwo.setPacingLagYears(2);
        var summaries = List.of(cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder()
                .chapterNo(1).summary("已进入预算年").timePoint("2050年秋").build());
        String noAdvanceChapter2 = "{\"chapters\":["
                + "{\"chapterNo\":2,\"schemaVersion\":2,\"title\":\"第2章\",\"goal\":\"同日续接\","
                + "\"scenes\":[{\"id\":\"ch-2-s1\",\"characters\":[\"陈远\",\"林岚\"],\"intention\":\"核对线索\","
                + "\"resistance\":\"时间紧迫\",\"entryStates\":[],\"outcome\":\"找到旧册\",\"function\":\"推进\","
                + "\"causality\":{\"actors\":[],\"steps\":[{\"actor\":\"陈远\",\"action\":\"翻册\",\"because\":\"查旧账\"}]}}],"
                + "\"timeAdvance\":\"\",\"endingHook\":\"门外脚步声\",\"chapterType\":\"normal\","
                + "\"dialogueScenes\":[\"核对线索\",\"询问旧账\"],\"suspenseBeat\":\"" + LADDER.get(0) + "\"}"
                + "]}";
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any())).thenReturn("不是JSON", noAdvanceChapter2);

        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        var planned = planner.planSegment(new StoryVO(), PromptContext.builder().build(), "prompt",
                2, 2, lagTwo, List.of("陈远", "林岚"), usedPromptMap, summaries, List.of(), null, null);

        org.junit.jupiter.api.Assertions.assertNotNull(planned.plan());
        verify(llmInvokeService, times(2)).invoke(any(), any(), any(), promptCaptor.capture(), any());
        String retryPrompt = promptCaptor.getAllValues().get(1);
        org.junit.jupiter.api.Assertions.assertFalse(retryPrompt.contains("-1 章"), "JSON 解析失败重试不得注入 '只有 -1 章'");
        org.junit.jupiter.api.Assertions.assertTrue(retryPrompt.contains("未能解析为合法 JSON"));
    }

    @Test
    void singleChapterPlanReturnsDirectlyWithoutRedundantGateReplanning() {
        var raw = plotDraft("抉择", "达成初步共识");
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any())).thenReturn(raw);
        var result = planner.planSegment(new StoryVO(), PromptContext.builder().build(), "prompt",
                3, 3, blueprintWithMainLine(), null, usedPromptMap);
        var chapter = result.plan().getChapters().get(0);
        assertEquals("抉择", chapter.getTitle());
        assertEquals("街口有人敲门", chapter.getEndingHook());
        verify(llmInvokeService, times(1)).invoke(any(), any(), any(), anyString(), any());
    }
}
