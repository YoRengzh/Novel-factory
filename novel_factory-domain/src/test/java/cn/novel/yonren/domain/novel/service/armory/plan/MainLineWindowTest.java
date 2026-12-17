package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.config.PromptBudgetProperties;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.*;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.narrative.*;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory.DynamicContext;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmInvokeService;
import cn.novel.yonren.domain.novel.service.armory.llm.PlanBranchService;
import cn.novel.yonren.domain.novel.service.armory.memory.*;
import cn.novel.yonren.domain.novel.service.armory.narrative.EventEvidenceBinder;
import cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeFrameBuilder;
import cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay;
import cn.novel.yonren.domain.novel.service.armory.prompt.PromptBudgetGuard;
import cn.novel.yonren.types.enums.PromptScene;
import com.alibaba.fastjson2.JSON;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.*;

import java.util.*;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MainLineWindowTest {
    @Mock private LlmInvokeService llm;
    @Mock private StoryMemoryService storyMemory;
    @Mock private ChapterMemoryService memory;
    @Spy private RollingOutlineService outlines = new RollingOutlineService();
    @Spy private PromptBudgetGuard budget = new PromptBudgetGuard(new PromptBudgetProperties());
    @InjectMocks private ChapterPlanPromptService prompts;

    private final ArmoryCommandEntity command = ArmoryCommandEntity.builder()
            .storyVO(new StoryVO()).storyContextEntity(StoryContextEntity.builder().build()).build();

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
    }

    private static String advance(int chapter) {
        return "【主线】第" + chapter + "号申请完成复核";
    }

    private static List<StageBlueprintEntity.MainLineBeat> beats(int start, int end) {
        return IntStream.rangeClosed(start, end)
                .mapToObj(i -> new StageBlueprintEntity.MainLineBeat(i, advance(i))).toList();
    }

    private static String response(int start, int end) {
        return JSON.toJSONString(Map.of("mainLineByChapter", beats(start, end)));
    }

    private static StageBlueprintEntity stage(int number, int first, int last) {
        var blueprint = StageBlueprintEntity.builder().stageNo(number).startChapter(first).endChapter(last)
                .stageGoal("完成本期评审").suspenseLadder(List.of("初步了解", "取得证据", "作出结论")).build();
        blueprint.setMainLineByChapter(beats(first, RollingOutlineService.mainLineWindowEnd(blueprint)));
        return blueprint;
    }

    @Test
    void spansWindowsWithoutReplacingExistingRouteOrCrossingStageEnd() {
        var stage = stage(2, 11, 45);
        var original = new ArrayList<>(stage.getMainLineByChapter());
        original.add(new StageBlueprintEntity.MainLineBeat(28, "按修订路线交接"));
        stage.setMainLineByChapter(original);
        var context = DynamicContext.builder().chapterSummaries(List.of()).build();
        var segment = new RollingOutlineService.StageSegment(24, 45, stage);
        when(llm.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any()))
                .thenReturn(response(26, 27), response(29, 43), response(44, 45));
        prompts.ensureMainLineWindow(command, context, segment);
        prompts.ensureMainLineWindow(command, context, segment);
        assertEquals(35, stage.getMainLineByChapter().size());
        assertTrue(stage.getMainLineByChapter().containsAll(original));
        verify(llm, times(3)).invoke(any(), any(), any(), anyString(), any());
    }

    @Test
    void incompleteResponseDefersOnlyMissingRowsAndRetriesAfterRestart() {
        var stage = stage(2, 11, 40);
        var context = DynamicContext.builder().chapterSummaries(List.of()).build();
        when(llm.invoke(any(), any(), any(), anyString(), any()))
                .thenReturn(response(26, 33), response(28, 40));
        prompts.ensureMainLineWindow(command, context, new RollingOutlineService.StageSegment(25, 26, stage));
        prompts.ensureMainLineWindow(command, context, new RollingOutlineService.StageSegment(27, 27, stage));
        assertEquals(beats(11, 25), stage.getMainLineByChapter());
        String prompt = prompts.buildPlanPrompt(context, 27, 27, stage, false, null, null);
        assertFalse(prompt.contains(ChapterPlanPromptService.MAINLINE_REQUIREMENT_MARKER));
        assertFalse(prompt.contains("\"mainLineAdvance\""));
        var missing = ChapterPlanItemEntity.builder().chapterNo(27).build();
        var covered = ChapterPlanItemEntity.builder().chapterNo(25).build();
        assertNull(ChapterPlanChecks.validateMainLineAdvance(List.of(missing), stage.getMainLineByChapter()));
        assertNotNull(ChapterPlanChecks.validateMainLineAdvance(List.of(covered, missing), stage.getMainLineByChapter()));
        missing.setMainLineAdvance("凭空填写的安排");
        assertNotNull(ChapterPlanChecks.validateMainLineAdvance(List.of(missing), stage.getMainLineByChapter()));
        prompts.ensureMainLineWindow(command, DynamicContext.builder().build(),
                new RollingOutlineService.StageSegment(28, 28, stage));
        assertEquals(advance(28), stage.getMainLineByChapter().get(15).getAdvance());
        verify(llm, times(2)).invoke(any(), any(), any(), anyString(), any());
    }

    @Test
    void threeHundredChaptersAcrossStageBoundariesAndRestarts() throws Exception {
        var planner = new ChapterPlanSegmentPlanner(llm, mock(PlanBranchService.class));
        var stages = List.of(stage(1, 1, 10), stage(2, 11, 40), stage(3, 41, 71), stage(4, 72, 130),
                stage(5, 131, 210), stage(6, 211, 255), stage(7, 256, 300));
        var context = DynamicContext.builder().stageBlueprints(stages).chapterSummaries(new ArrayList<>()).build();
        var windows = new ArrayList<Integer>();
        when(llm.invoke(any(), eq(PromptScene.STAGE_BLUEPRINT), any(), anyString(), any())).thenAnswer(inv -> {
            int first = inv.<PromptContext>getArgument(2).getChapterNo();
            int last = stages.stream().mapToInt(StageBlueprintEntity::getEndChapter).filter(i -> i >= first)
                    .findFirst().orElseThrow();
            int end = Math.min(last, first + RollingOutlineService.MAINLINE_WINDOW - 1);
            String prompt = inv.getArgument(3);
            assertTrue(prompt.contains("第 " + first + "–" + end + " 章"));
            assertTrue(prompt.contains("第" + (first - 1) + "章："));
            windows.add(first);
            return response(first, end);
        });
        when(llm.invoke(any(), eq(PromptScene.CHAPTER_PLAN), any(), anyString(), any())).thenAnswer(inv -> {
            int n = inv.<PromptContext>getArgument(2).getChapterNo();
            String prompt = inv.getArgument(3);
            assertTrue(prompt.contains("第" + n + "章：" + advance(n)), "排期缺失 " + n);
            return """
                    {"chapters":[{"chapterNo":%d,"schemaVersion":2,"title":"来件%d","goal":"审核",
                     "mainLineAdvance":"%s","suspenseBeat":"初步了解","chapterType":"normal","timeAdvance":"",
                     "scenes":[{"id":"ch%d-sc1","characters":["小周"],"intention":"核对","resistance":"存疑",
                     "outcome":"核准%d号材料","function":"查证"}],"endingHook":"等待答复"}]}
                    """.formatted(n, n, advance(n), n, n);
        });
        for (int n = 1; n <= 300; n++) {
            var segment = outlines.segmentBatch(context.getStageBlueprints(), n, n).get(0);
            prompts.ensureMainLineWindow(command, context, segment);
            var stage = segment.blueprint();
            String prompt = prompts.buildPlanPrompt(context, n, n, stage, false, null, null);
            var planned = planner.planSegment(command.getStoryVO(), PromptContext.builder().chapterNo(n).build(),
                    prompt, n, n, stage, null, new HashMap<>(), context.getChapterSummaries(), List.of());
            var item = planned.plan().getChapters().get(0);
            assertEquals(advance(n), item.getMainLineAdvance());
            appendSummary(item, context.getChapterSummaries());
            if (n % 17 == 0 || n == 25 || n == 26) {
                context = DynamicContext.builder()
                        .stageBlueprints(JSON.parseArray(JSON.toJSONString(context.getStageBlueprints()), StageBlueprintEntity.class))
                        .chapterSummaries(JSON.parseArray(JSON.toJSONString(context.getChapterSummaries()), ChapterSummaryEntity.class))
                        .build();
            }
        }
        assertEquals(List.of(26, 56, 71, 87, 102, 117, 146, 161, 176, 191, 206, 226, 241, 271, 286), windows);
        for (var stage : context.getStageBlueprints()) {
            assertEquals(beats(stage.getStartChapter(), stage.getEndChapter()), stage.getMainLineByChapter());
        }
        verify(llm, times(300)).invoke(any(), eq(PromptScene.CHAPTER_PLAN), any(), anyString(), any());
        var view = NarrativeReplay.through(context.getChapterSummaries(), 300);
        assertEquals(25, view.closedEventIds().size());
        assertTrue(view.unconsumedConsequences().isEmpty());
        assertFalse(view.hasPendingVerifications());
    }

    // 每十二章独立走完一件事，周期刻意与排期窗口、批次和阶段错开。
    private static void appendSummary(ChapterPlanItemEntity item, List<ChapterSummaryEntity> history) throws Exception {
        int chapter = item.getChapterNo();
        int step = (chapter - 1) % 12;
        String subject = "第" + (1 + (chapter - 1) / 12) + "组评审";
        String body = subject + switch (step) {
            case 0 -> "是否接受委托。双方决定当面商议。";
            case 4 -> "收到完整的补充材料。";
            case 10 -> "拒绝委托，小周须承担相关费用。";
            case 11 -> "结束，小周承担了相关费用。";
            default -> "记录更新至编号" + chapter + "。";
        };
        var kind = switch (step) {
            case 0 -> EventChange.Kind.OPEN;
            case 4 -> EventChange.Kind.ADVANCE;
            case 10 -> EventChange.Kind.CLOSE;
            case 11 -> EventChange.Kind.CONSUME;
            default -> null;
        };
        var candidate = new EventCandidate(step == 0 ? null : "E1", kind,
                step == 0 ? subject + "是否接受委托" : null, body, "EXPLICIT_NARRATION",
                step == 10 || step == 4 ? body : null, step == 10 ? StoryEvent.Outcome.FAILED : null,
                step == 10 ? "承担相关费用" : null, step == 11 ? "C1" : null, null, null, null);
        String raw = JSON.toJSONString(Map.of("summary", body,
                "eventCandidates", kind == null ? List.of() : List.of(candidate)));
        var settings = new StoryProperties();
        settings.getNarrative().setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        var service = new ChapterSummaryService((module, call) -> raw);
        service.setStoryProperties(settings);
        var manuscript = new ChapterManuscript(chapter, item.getTitle(), body);
        var summary = service.summarize(new StoryVO(), item, body, chapter, null, List.of(), history);
        summary.setManuscriptHash(manuscript.hash());
        summary.setSuspenseBeat(item.getSuspenseBeat());
        CharacterEvidenceBinder.bind(summary, manuscript, history, false);
        var prior = NarrativeReplay.through(history, chapter - 1);
        var delta = EventEvidenceBinder.bind(history, prior, summary, manuscript);
        assertEquals(kind == null ? List.of() : List.of(kind),
                delta.changes().stream().map(EventChange::kind).toList(), "第" + chapter + "章");
        summary.setNarrativeFrame(NarrativeFrameBuilder.build(prior, summary, manuscript,
                delta.definitions(), delta.changes(), List.of(), "v1"));
        history.add(summary);
    }
}
