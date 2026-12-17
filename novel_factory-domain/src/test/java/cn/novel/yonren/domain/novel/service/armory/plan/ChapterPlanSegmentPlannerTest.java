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

    @Mock
    private PlanCausalityReviewService causalityReview;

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
    void plotStagnationSharesOneGateRetryAndAcceptsConcreteResolution() {
        String first = plotDraft("等候", "仍未办结");
        String resolved = plotDraft("正式交割", "双方盖章交割转让单");
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any())).thenReturn(first, resolved);

        var planned = planCh3AfterRepeatedChecks(null, null);

        assertEquals(resolved, planned.raw());
        assertEquals(Map.of(), planned.plotStagnationNotices());
        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(llmInvokeService, times(2)).invoke(any(), any(), any(), prompts.capture(), any());
        assertTrue(prompts.getAllValues().get(1).contains("微观事务停滞·规划纠偏"));
        assertTrue(prompts.getAllValues().get(1).contains("第 1–2 章的实写摘要"));
    }

    @Test
    void plotStagnationRetryThatReturnsNothingKeepsValidFirstPlanAndTargetedNotice() {
        String first = plotDraft("先稿", "仍未办结");
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any())).thenReturn(first, null, null);

        var planned = planCh3AfterRepeatedChecks(null, null);

        assertEquals(first, planned.raw());
        assertEquals("先稿", planned.plan().getChapters().get(0).getTitle());
        assertEquals(java.util.Set.of(3), planned.plotStagnationNotices().keySet());
        String notice = planned.plotStagnationNotices().get(3);
        assertTrue(notice.contains("转让单"));
        org.junit.jupiter.api.Assertions.assertFalse(notice.contains("输出完整计划"));
        // 一次闸门重试内部仍走原有的解析纠错上限。
        verify(llmInvokeService, times(3)).invoke(any(), any(), any(), anyString(), any());
    }

    @Test
    void plotStagnationRetryProviderExceptionKeepsValidFirstPlan() {
        String first = plotDraft("先稿", "仍未办结");
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any())).thenReturn(first)
                .thenThrow(new IllegalStateException("上游暂不可用"));

        assertEquals(first, planCh3AfterRepeatedChecks(null, null).raw());
        verify(llmInvokeService, times(2)).invoke(any(), any(), any(), anyString(), any());
    }

    @Test
    void plotStagnationRetryStructuralFailureOrStillStalledKeepsValidFirstPlan() {
        String first = plotDraft("先稿", "仍未办结");
        String stillStalled = plotDraft("只换标题", "还是没有结果");
        String wrongChapter = plotDraft("错章", "已交付转让单").replace("\"chapterNo\":3", "\"chapterNo\":4");
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(first, wrongChapter, first, stillStalled);

        assertEquals(first, planCh3AfterRepeatedChecks(null, null).raw());
        assertEquals(first, planCh3AfterRepeatedChecks(null, null).raw());
        verify(llmInvokeService, times(4)).invoke(any(), any(), any(), anyString(), any());
    }

    @Test
    void plotStagnationCannotRescueFirstPlanThatDoesNotMeetHardTimeContract() {
        String first = plotDraft("先稿", "仍未办结");
        StageBlueprintEntity jump = StageBlueprintEntity.builder().startChapter(1).endChapter(10).build();
        jump.setPacingBudgetStartYear(2010);
        jump.setPacingLagYears(4);
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any())).thenReturn(first, null, null);

        assertThrows(AppException.class, () -> planCh3AfterRepeatedChecks(jump, null));
        verify(llmInvokeService, times(3)).invoke(any(), any(), any(), anyString(), any());
    }

    @Test
    void plotStagnationCannotRescueFirstPlanWithInvalidContinuityTime() {
        String first = plotDraft("先稿", "仍未办结").replace("\"timeAdvance\":\"\",",
                "\"timeAdvance\":\"\",\"continuity\":{\"mode\":\"TIME_SKIP\",\"deltaDays\":0,\"carryoverAnchor\":\"转让单手续\"},");
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any())).thenReturn(first, null, null);

        assertThrows(AppException.class, () -> planCh3AfterRepeatedChecks(null, null));
        verify(llmInvokeService, times(3)).invoke(any(), any(), any(), anyString(), any());
    }

    @Test
    void plotStagnationFallbackDoesNotSwallowCancellationOrBudgetFuse() {
        String first = plotDraft("先稿", "仍未办结");
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any())).thenReturn(first)
                .thenThrow(new IllegalStateException("wrapped", new java.util.concurrent.CancellationException()))
                .thenReturn(first)
                .thenThrow(new IllegalStateException("wrapped", new GenerationJob.BudgetExceededException()));

        assertThrows(java.util.concurrent.CancellationException.class, () -> planCh3AfterRepeatedChecks(null, null));
        assertThrows(GenerationJob.BudgetExceededException.class, () -> planCh3AfterRepeatedChecks(null, null));
        verify(llmInvokeService, times(4)).invoke(any(), any(), any(), anyString(), any());
    }

    private ChapterPlanSegmentPlanner.PlannedSegment planCh3AfterRepeatedChecks(StageBlueprintEntity blueprint,
                                                                                 GenerationJob job) {
        return planner.planSegment(new StoryVO(), PromptContext.builder().build(), "规划", 3, 3, blueprint,
                List.of(), usedPromptMap, List.of(
                        ChapterSummaryEntity.builder().chapterNo(1).summary("秦瑛核查转让单，仍未办妥。").build(),
                        ChapterSummaryEntity.builder().chapterNo(2).summary("刘岚查验那张转让单，尚无结果。").build()),
                List.of(), job);
    }

    @Test
    void unsupportedPrerequisiteSharesOneRetryAndCannotBecomeWriterInstruction() {
        var repository = org.mockito.Mockito.mock(cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(planner, "storyRepository", repository);
        String unsupported = plotDraft("取回", "接手人领走了凭据").replace("\"id\":\"ch3-sc1\"",
                "\"id\":\"ch3-sc1\",\"causality\":{\"constraints\":[{\"ledger\":\"ITEM\",\"subject\":\"转让单\",\"chapterNo\":2}]}");
        String revised = plotDraft("暂缓", "接手人要求当面取证");
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(unsupported, revised, unsupported, unsupported);
        java.util.function.Supplier<ChapterPlanSegmentPlanner.PlannedSegment> run = () -> planner.planSegment(
                new StoryVO(), PromptContext.builder().build(), "规划", 3, 3, null, List.of(), usedPromptMap,
                List.of(), List.of(), null, java.nio.file.Path.of("story"));
        assertEquals("暂缓", run.get().plan().getChapters().get(0).getTitle());
        var failure = assertThrows(AppException.class, run::get);
        assertTrue(failure.getInfo().contains("必要前情"), failure.getInfo());
        verify(llmInvokeService, times(2)).invoke(any(), any(), any(), contains("必要前情"), any());
        verify(llmInvokeService, times(4)).invoke(any(), any(), any(), anyString(), any());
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
    void planSegment_mainLineGateRejectsAndReplansWithFeedback() {
        // 计划 JSON 不含 mainLineAdvance ⇒ 必然命中"未声明"
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(distinctPlan(), distinctPlan());

        ChapterPlanSegmentPlanner.PlannedSegment planned = planner.planSegment(
                new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 3, blueprintWithMainLine(), null, usedPromptMap);

        assertEquals(3, planned.plan().getChapters().size());
        verify(llmInvokeService, times(2)).invoke(any(), any(), any(), anyString(), any());
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(llmInvokeService, times(2)).invoke(any(), any(), any(), promptCaptor.capture(), any());
        assertTrue(promptCaptor.getAllValues().get(1).contains("章级主线推进被机械驳回"),
                "回注重规划必须带上章级推进的差异化修正指令：" + promptCaptor.getAllValues().get(1));
        assertTrue(promptCaptor.getAllValues().get(1).contains("逐字取自"),
                "修正指令必须说清正确做法（逐字取自蓝图）");
    }

    @Test
    void planSegment_gateRejects_thenReplansWithFeedbackAndPasses() {
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(stagnantPlan(), compliantPlan());

        ChapterPlanSegmentPlanner.PlannedSegment planned = planner.planSegment(
                new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 3, blueprintWithLadder(), null, usedPromptMap);

        assertEquals(3, planned.plan().getChapters().size());
        verify(llmInvokeService, times(2)).invoke(any(), any(), any(), anyString(), any());
        // 第二次调用必须携带机械驳回的回注文本
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(llmInvokeService, times(2)).invoke(any(), any(), any(), promptCaptor.capture(), any());
        assertTrue(promptCaptor.getAllValues().get(1).contains("【上一版计划被机械驳回】"),
                "回注重规划必须带上违规信息：" + promptCaptor.getAllValues());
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
    void pureScheduleHookTriggersOneCorrectionButDeadlineHasStakes() {
        String base = planJson("1", LADDER.get(0));
        String administrative = base.replace("\"endingHook\":\"悬念\"", "\"endingHook\":\"明天再去问。\"");
        String deadline = planJson("1", "彼此，不知。").replace("\"endingHook\":\"悬念\"",
                "\"endingHook\":\"明天再来核对，否则契书作废。\"");
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any())).thenReturn(administrative, deadline);

        var planned = planner.planSegment(new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 1, blueprintWithLadder(), null, usedPromptMap);

        assertEquals(LADDER.get(0), planned.plan().getChapters().get(0).getSuspenseBeat());
        assertTrue(planned.plan().getChapters().get(0).getEndingHook().contains("契书作废"));
        var prompts = ArgumentCaptor.forClass(String.class);
        verify(llmInvokeService, times(2)).invoke(any(), any(), any(), prompts.capture(), any());
        assertTrue(prompts.getAllValues().get(1).contains("【章末落点纠偏】第 1 章"));
        assertTrue(planned.plotStagnationNotices().isEmpty());
    }

    @Test
    void planSegment_gateFailsTwice_warnsAndReleases() {
        // 两轮都原地踏步：重规划一次后告警放行（不抛异常——规划僵持不该让整批失败）
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(stagnantPlan(), stagnantPlan());

        ChapterPlanSegmentPlanner.PlannedSegment planned = planner.planSegment(
                new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 3, blueprintWithLadder(), null, usedPromptMap);

        assertNotNull(planned);
        assertEquals(3, planned.plan().getChapters().size());
        verify(llmInvokeService, times(2)).invoke(any(), any(), any(), anyString(), any());
    }

    @Test
    void planSegment_enforcesCausalityAfterLocalWarningsAreReleased() {
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(stagnantPlan(), stagnantPlan());
        org.springframework.test.util.ReflectionTestUtils.setField(planner, "planCausalityReviewService", causalityReview);
        when(causalityReview.getMode()).thenReturn(
                cn.novel.yonren.domain.novel.config.StoryProperties.CausalityProperties.Mode.ENFORCE);
        when(causalityReview.check(any(), any(), any(), any(), eq(1), eq(3), any(), any(),
                org.mockito.ArgumentMatchers.<java.nio.file.Path>any()))
                .thenReturn(new cn.novel.yonren.domain.novel.model.valobj.plan.PlanValidationResult(
                        List.of("缺少必要前提"), List.of()));

        var failure = assertThrows(cn.novel.yonren.types.exception.AppException.class, () -> planner.planSegment(
                new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 3, blueprintWithLadder(), null, usedPromptMap));

        assertTrue(failure.getInfo().contains("缺少必要前提"));
        verify(llmInvokeService, times(2)).invoke(any(), any(), any(), anyString(), any());
        verify(causalityReview, times(1)).check(any(), any(), any(), any(), eq(1), eq(3), any(), any(),
                org.mockito.ArgumentMatchers.<java.nio.file.Path>any());
    }

    /**
     * 对话承载闸门必须接进规划器——计划未声明 dialogueScenes 时打回重规划，
     * 回注文本必须点名问题，并给出"里程碑是落点不是事件本体"的修正方向
     * （解开蓝图逐字锁与"要有戏"的死结，否则模型只会原样重生成一遍）。
     */
    @Test
    void planSegment_dialogueGateRejectsAndReplansWithFeedback() {
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(planJsonMissingDialogue("1", LADDER.get(0), "2", LADDER.get(1), "3", LADDER.get(2)),
                        compliantPlan());

        ChapterPlanSegmentPlanner.PlannedSegment planned = planner.planSegment(
                new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 3, blueprintWithLadder(), List.of("角色甲", "角色乙"), usedPromptMap);

        assertEquals(3, planned.plan().getChapters().size());
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(llmInvokeService, times(2)).invoke(any(), any(), any(), promptCaptor.capture(), any());
        assertTrue(promptCaptor.getAllValues().get(1).contains("对话承载被机械驳回"),
                "回注重规划必须带上对话承载的差异化修正指令：" + promptCaptor.getAllValues().get(1));
        assertTrue(promptCaptor.getAllValues().get(1).contains("不是**事件本体**"),
                "修正指令必须解开'蓝图逐字锁'死结：" + promptCaptor.getAllValues().get(1));
    }

    @Test
    void planSegment_dialogueGateFailsTwice_warnsAndReleases() {
        // 两轮都缺声明：重规划一次后告警放行（与其它推进校验同款软闸门，不因规划僵持终止整批）
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(planJsonMissingDialogue("1", LADDER.get(0), "2", LADDER.get(1), "3", LADDER.get(2)),
                        planJsonMissingDialogue("1", LADDER.get(0), "2", LADDER.get(1), "3", LADDER.get(2)));

        ChapterPlanSegmentPlanner.PlannedSegment planned = planner.planSegment(
                new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 3, blueprintWithLadder(), List.of("角色甲", "角色乙"), usedPromptMap);

        assertNotNull(planned);
        assertEquals(3, planned.plan().getChapters().size());
        verify(llmInvokeService, times(2)).invoke(any(), any(), any(), anyString(), any());
    }

    @Test
    void planSegment_skipsHoldGateWithoutUsableLadder() {
        // 无蓝图模式：**档位序比较**跳过（留痕日志），计划照常产出、不重规划
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(distinctPlan());

        ChapterPlanSegmentPlanner.PlannedSegment planned = planner.planSegment(
                new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 3, null, null, usedPromptMap);

        assertEquals(3, planned.plan().getChapters().size());
        verify(llmInvokeService, times(1)).invoke(any(), any(), any(), anyString(), any());
    }

    /**
     * 档位描述去重不依赖档位表，无蓝图模式下也须拦截逐字重复，不能整道跳过。
     */
    @Test
    void planSegment_duplicateBeatsStillReplannedWithoutLadder() {
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(stagnantPlan(), distinctPlan());

        ChapterPlanSegmentPlanner.PlannedSegment planned = planner.planSegment(
                new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 3, null, null, usedPromptMap);

        assertEquals(3, planned.plan().getChapters().size());
        verify(llmInvokeService, times(2)).invoke(any(), any(), any(), anyString(), any());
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
    void planModeOffDoesNotInvokeReviewAndPreservesExactRawPlan() {
        org.springframework.test.util.ReflectionTestUtils.setField(planner, "planCausalityReviewService", causalityReview);
        when(causalityReview.getMode()).thenReturn(
                cn.novel.yonren.domain.novel.config.StoryProperties.CausalityProperties.Mode.OFF);
        String raw = compliantPlan();
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any())).thenReturn(raw);
        var planned = planner.planSegment(new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 3, blueprintWithLadder(), null, usedPromptMap, List.of(), List.of(), null, java.nio.file.Path.of("D:/story"));
        assertEquals(raw, planned.raw());
        org.mockito.Mockito.verify(causalityReview, never()).check(any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(), any(), any(),
                org.mockito.ArgumentMatchers.<java.nio.file.Path>any());
        verify(llmInvokeService, times(1)).invoke(any(), any(), any(), anyString(), any());
    }

    @Test
    void observeUsesFirstSegmentHistoryAndPathButDoesNotAddWritingFeedbackOrReplan() {
        org.springframework.test.util.ReflectionTestUtils.setField(planner, "planCausalityReviewService", causalityReview);
        when(causalityReview.getMode()).thenReturn(
                cn.novel.yonren.domain.novel.config.StoryProperties.CausalityProperties.Mode.OBSERVE);
        List<cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity> history = List.of(
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(70).summary("旧事实").build());
        java.nio.file.Path storyDir = java.nio.file.Path.of("D:/resume-story");
        GenerationJob job = new GenerationJob("observed-resume");
        when(causalityReview.check(any(), any(), any(), org.mockito.ArgumentMatchers.same(history), eq(71), eq(73),
                org.mockito.ArgumentMatchers.same(job), org.mockito.ArgumentMatchers.same(usedPromptMap),
                org.mockito.ArgumentMatchers.same(storyDir))).thenReturn(
                new cn.novel.yonren.domain.novel.model.valobj.plan.PlanValidationResult(List.of(), List.of("OBSERVE 缺少必要前提")));
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any())).thenReturn(compliantPlan());
        var planned = planner.planSegment(new StoryVO(), PromptContext.builder().build(), "prompt",
                71, 73, null, null, usedPromptMap, history, List.of(), job, storyDir);
        assertEquals(null, planned.residualGateIssues());
        verify(causalityReview).check(any(), any(), any(), org.mockito.ArgumentMatchers.same(history), eq(71), eq(73),
                org.mockito.ArgumentMatchers.same(job), org.mockito.ArgumentMatchers.same(usedPromptMap),
                org.mockito.ArgumentMatchers.same(storyDir));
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
        org.mockito.Mockito.verifyNoInteractions(causalityReview);
    }

    @Test
    void enforceUnknownFailsOnceWithoutUnboundedCausalityReplanning() {
        org.springframework.test.util.ReflectionTestUtils.setField(planner, "planCausalityReviewService", causalityReview);
        when(causalityReview.getMode()).thenReturn(
                cn.novel.yonren.domain.novel.config.StoryProperties.CausalityProperties.Mode.ENFORCE);
        when(causalityReview.check(any(), any(), any(), any(), eq(1), eq(3), any(), any(),
                org.mockito.ArgumentMatchers.<java.nio.file.Path>any())).thenReturn(
                new cn.novel.yonren.domain.novel.model.valobj.plan.PlanValidationResult(List.of("CAUSALITY_PLAN_UNKNOWN"), List.of()));
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any())).thenReturn(compliantPlan());
        assertThrows(AppException.class, () -> planner.planSegment(new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 3, blueprintWithLadder(), null, usedPromptMap));
        verify(llmInvokeService, times(1)).invoke(any(), any(), any(), anyString(), any());
        verify(causalityReview, times(1)).check(any(), any(), any(), any(), eq(1), eq(3), any(), any(),
                org.mockito.ArgumentMatchers.<java.nio.file.Path>any());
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
    void planSegment_lagBelowHardJumpThresholdDoesNotRequireJumpAndTimeOrderDoesNotInjectTimeAdvanceHint() {
        StageBlueprintEntity lagOne = blueprintWithLadder();
        lagOne.setPacingBudgetStartYear(2050);
        lagOne.setPacingLagYears(1);

        // 构造时间线倒退的两章（2003年1月2日 -> 2003年1月1日）
        String inverted = "{\"chapters\":["
                + "{\"chapterNo\":1,\"schemaVersion\":2,\"title\":\"第1章\",\"goal\":\"目标1\",\"scenes\":[{\"id\":\"ch-1-s1\",\"characters\":[\"陈远\"],\"intention\":\"x\",\"resistance\":\"y\",\"entryStates\":[],\"outcome\":\"z\",\"function\":\"f\"}],\"timeAdvance\":\"推进3天，至2003年1月5日\",\"endingHook\":\"悬念\",\"chapterType\":\"normal\",\"suspenseBeat\":\"" + LADDER.get(0) + "\"},"
                + "{\"chapterNo\":2,\"schemaVersion\":2,\"title\":\"第2章\",\"goal\":\"目标2\",\"scenes\":[{\"id\":\"ch-2-s1\",\"characters\":[\"陈远\"],\"intention\":\"x\",\"resistance\":\"y\",\"entryStates\":[],\"outcome\":\"z\",\"function\":\"f\"}],\"timeAdvance\":\"回到2003年1月2日\",\"endingHook\":\"悬念\",\"chapterType\":\"normal\",\"suspenseBeat\":\"" + LADDER.get(1) + "\"}"
                + "]}";
        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(inverted, compliantPlan().substring(0, compliantPlan().lastIndexOf(",{\"chapterNo\":3")) + "]}");

        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        planner.planSegment(new StoryVO(), PromptContext.builder().build(), "prompt",
                1, 2, lagOne, null, usedPromptMap);

        verify(llmInvokeService, times(2)).invoke(any(), any(), any(), promptCaptor.capture(), any());
        String retryPrompt = promptCaptor.getAllValues().get(1);
        org.junit.jupiter.api.Assertions.assertFalse(retryPrompt.contains("【时间声明提示】"), "时间倒退不得再同时注入留空提示");
        org.junit.jupiter.api.Assertions.assertFalse(retryPrompt.contains("追进度跳接"), "滞后 1 年低于 PACING_HARD_JUMP_YEARS(2) 不得触发强跳");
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
    void planSegment_continuityViolationTriggersReplanAndPassesOnceFixed() {
        var prevSummary = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .summary("林玄与周执事约定立刻对账。")
                .placePoint("外门丹房")
                .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder()
                        .elapsedDays(0)
                        .dayPhase(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.DayPhase.MORNING)
                        .climateOrSeason("深秋山寒")
                        .build())
                .continuityMode(cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ContinuityMode.SAME_DAY)
                .closingMove(cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ClosingMove.CLIFFHANGER_ACTION)
                .build();

        String badPlan = "{\"chapters\":[{"
                + "\"chapterNo\":2,\"schemaVersion\":2,\"title\":\"再探丹房\",\"goal\":\"核对账册\","
                + "\"scenes\":[{\"id\":\"ch-2-s1\",\"characters\":[\"林玄\",\"周执事\"],\"intention\":\"对账\",\"resistance\":\"遮掩\",\"entryStates\":[],\"outcome\":\"拿到缺页\",\"function\":\"推进\"}],"
                + "\"continuity\":{\"mode\":\"TIME_SKIP\",\"deltaDays\":1,\"startPhase\":\"DAWN\",\"endPhase\":\"MORNING\",\"climateOrSeason\":\"深秋山寒\",\"displayTime\":\"次日清晨\",\"carryoverAnchor\":\"林玄与周执事在丹房对账\",\"openingMove\":\"TIME_BRIDGE\",\"closingMove\":\"CONCRETE_DECISION\"},"
                + "\"endingHook\":\"门外脚步声\",\"chapterType\":\"normal\",\"dialogueScenes\":[\"对账\"]}]}";

        String fixedPlan = "{\"chapters\":[{"
                + "\"chapterNo\":2,\"schemaVersion\":2,\"title\":\"再探丹房\",\"goal\":\"核对账册\","
                + "\"scenes\":[{\"id\":\"ch-2-s1\",\"characters\":[\"林玄\",\"周执事\"],\"intention\":\"对账\",\"resistance\":\"遮掩\",\"entryStates\":[],\"outcome\":\"拿到缺页\",\"function\":\"推进\"}],"
                + "\"continuity\":{\"mode\":\"IMMEDIATE\",\"deltaDays\":0,\"startPhase\":\"MORNING\",\"endPhase\":\"NOON\",\"climateOrSeason\":\"深秋山寒\",\"displayTime\":\"同日上午\",\"carryoverAnchor\":\"林玄与周执事在丹房立刻对账\",\"openingMove\":\"ACTION_IN_PROGRESS\",\"closingMove\":\"CONCRETE_DECISION\"},"
                + "\"endingHook\":\"门外脚步声\",\"chapterType\":\"normal\",\"dialogueScenes\":[\"对账\"]}]}";

        when(llmInvokeService.invoke(any(), any(), any(), anyString(), any())).thenReturn(badPlan, fixedPlan);

        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        var planned = planner.planSegment(new StoryVO(), PromptContext.builder().build(), "prompt",
                2, 2, null, List.of("林玄", "周执事"), usedPromptMap, List.of(prevSummary), List.of(), null, null);

        verify(llmInvokeService, times(2)).invoke(any(), any(), any(), promptCaptor.capture(), any());
        assertTrue(promptCaptor.getAllValues().get(1).contains("【章间连续性与开尾节奏纠偏】"));
        assertEquals(cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ContinuityMode.IMMEDIATE,
                planned.plan().getChapters().get(0).getContinuity().getMode());
    }
}
