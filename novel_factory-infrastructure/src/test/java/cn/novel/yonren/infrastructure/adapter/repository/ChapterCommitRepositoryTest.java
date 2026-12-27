package cn.novel.yonren.infrastructure.adapter.repository;

import cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeEvidenceRange;
import cn.novel.yonren.domain.novel.service.armory.memory.StageExitReviewService;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective;
import cn.novel.yonren.domain.novel.service.armory.narrative.EffectiveRoutePolicy;
import cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay;
import cn.novel.yonren.domain.novel.service.armory.narrative.EventEvidenceBinder;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.aggregate.ChapterPlanAggregate;
import cn.novel.yonren.domain.novel.model.entity.ConsistencyIndexEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity;
import cn.novel.yonren.types.enums.CheckpointType;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.FinaleAuditEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterAcceptance;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterCommitState;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.node.PersistChapterPlanNode;
import cn.novel.yonren.domain.novel.service.armory.node.GenerateChapterContentNode;
import cn.novel.yonren.domain.novel.service.armory.worker.ChapterWorker;
import cn.novel.yonren.domain.novel.service.armory.candidate.ChapterCandidateService;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmInvokeService;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterSummaryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ConsistencyIndexService;
import cn.novel.yonren.domain.novel.service.armory.memory.FinaleReviewService;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowPriorityService;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowScheduleService;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowSettlementService;
import cn.novel.yonren.domain.novel.service.armory.memory.LedgerAdjudicateService;
import cn.novel.yonren.domain.novel.service.armory.memory.QualityReviewService;
import cn.novel.yonren.domain.novel.service.armory.memory.StageReportService;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.StyleStatService;
import cn.novel.yonren.domain.novel.service.armory.quality.BatchHealthService;
import cn.novel.yonren.domain.novel.service.armory.quality.QualityGate;
import cn.novel.yonren.domain.novel.model.valobj.prompt.ChapterWritingPrompt;
import cn.novel.yonren.domain.novel.service.job.GenerationJob;
import cn.novel.yonren.types.enums.ChapterType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 逐章提交、恢复与批末补写的磁盘回归。
 *
 * <p>覆盖四类风险：日志残留后的重放、外部改动冲突、依据漂移与人工编辑回流标记。
 */
class ChapterCommitRepositoryTest {

    @TempDir
    Path workspace;

    private final StoryRepository repository = new StoryRepository();

    @Test
    void commitChapter_writesBodyAndMemoryWithoutJournalResidue() throws Exception {
        Path storyDir = storyDir("20260902-story-0001");

        repository.commitChapter(storyDir, chapter(1, "开端", "正文一"), List.of(summary(1, "梗概一")), null);

        assertEquals("正文一", repository.readChapter(storyDir, 1).getContent());
        assertEquals(1, repository.readChapterSummaries(storyDir).size());
        assertFalse(Files.exists(journal(storyDir)), "提交完成后必须删除日志");
        assertNoTmpResidue(storyDir);
    }

    @Test
    void commitChapter_rejectsChapterWithoutMatchingSummary() throws Exception {
        Path storyDir = storyDir("20260902-story-0002");

        assertThrows(IllegalArgumentException.class, () -> repository.commitChapter(
                storyDir, chapter(1, "开端", "正文一"), List.of(summary(2, "错章摘要")), null));
        assertFalse(Files.exists(storyDir.resolve(StorageKeys.CHAPTER_DIR).resolve("chapter-0001.txt")));
    }

    @Test
    void recoverChapterCommit_replaysInterruptedCommit() throws Exception {
        Path storyDir = storyDir("20260902-story-0003");
        // 模拟崩溃现场：日志已写，正文与摘要都还没落盘。
        Files.createDirectories(storyDir.resolve(StorageKeys.CHAPTER_DIR));
        String journal = "{\"schema\":\"CHAPTER_COMMIT_V1\",\"chapter\":{\"chapterNo\":1,\"title\":\"开端\","
                + "\"content\":\"正文一\"},\"summaries\":[{\"chapterNo\":1,\"title\":\"开端\",\"summary\":\"梗概一\"}]}";
        Files.writeString(journal(storyDir), journal, StandardCharsets.UTF_8);

        repository.recoverChapterCommit(storyDir);

        assertEquals("正文一", repository.readChapter(storyDir, 1).getContent());
        assertEquals("梗概一", repository.readChapterSummaries(storyDir).get(0).getSummary());
        assertFalse(Files.exists(journal(storyDir)), "重放完成后必须删除日志");
    }

    @Test
    void reflowJournal_recoversScheduleAndSummariesBeforeCheckpointWithoutReplacingBody() throws Exception {
        Path storyDir = storyDir("20260902-story-reflow");
        var first = chapter(1, "开端", "埋下铜钥匙");
        var second = chapter(2, "兑现", "钥匙打开了旧仓库");
        var oldSummaries = List.of(summary(1, "伏笔登记"), summary(2, "钥匙已经兑现"));
        repository.commitChapter(storyDir, first, oldSummaries.subList(0, 1), null);
        repository.commitChapter(storyDir, second, oldSummaries, null);
        var oldSchedule = ForeshadowScheduleEntity.builder().stageNo(1).items(List.of(
                ForeshadowScheduleEntity.ScheduleItem.builder().scheduleId("S1-1").foreshadowId("F1-1")
                        .intent("铜钥匙").plantChapter(1).payoffChapter(2).actualPlantChapter(1).actualPayoffChapter(2)
                        .status(ForeshadowScheduleEntity.STATUS_PAID).build())).build();
        var oldSettlement = ForeshadowSettlementEntity.builder().stageNo(1).stageEndChapter(2)
                .decisions(List.of(ForeshadowSettlementEntity.SettlementDecision.builder()
                        .decision(ForeshadowSettlementEntity.DECISION_DONE).foreshadowId("F1-1").chapterNo(1)
                        .content("铜钥匙").actualPayoffChapter(2).build())).build();
        repository.writeForeshadowSchedule(storyDir, List.of(oldSchedule));
        repository.writeForeshadowSettlements(storyDir, List.of(oldSettlement));
        String oldCheckpoint = repository.snapshotCheckpoint(storyDir, CheckpointType.MANUAL, "改稿前");

        var pending = new IStoryRepository.PendingChapterEdit(2, false);
        var ready = new IStoryRepository.PendingChapterEdit(2, true);
        var edited = chapter(2, "兑现", "锁依旧没打开");
        repository.saveHumanEdit(storyDir, edited, pending);
        Path acceptance = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.CHAPTER_ACCEPTANCES_FILE);
        String beforeAcceptance = Files.readString(acceptance);
        String hash = ChapterManuscript.of(edited).hash();
        var rebuilt = summary(2, "重建摘要：门仍上锁");
        rebuilt.setManuscriptHash(hash);
        var state = new IStoryRepository.ChapterReflowState(ready, Map.of(2, hash), List.of(oldSummaries.get(0), rebuilt),
                ConsistencyIndexEntity.builder().build(), List.of(), List.of());
        var failing = new StoryRepository() {
            @Override
            public void writeForeshadowSchedule(Path path, List<ForeshadowScheduleEntity> schedules) throws IOException {
                throw new IOException("模拟摘要已写、排期未写时中断");
            }
        };
        String basis = repository.chapterWorkBasis(storyDir);
        assertThrows(IOException.class, () -> failing.commitChapterReflow(storyDir, basis, pending, state));
        assertTrue(Files.exists(journal(storyDir)));
        assertEquals("重建摘要：门仍上锁", repository.readChapterSummaries(storyDir).get(1).getSummary());
        assertEquals(List.of(oldSchedule), repository.readForeshadowSchedule(storyDir));
        assertEquals(pending, repository.readPendingChapterEdit(storyDir));

        String newCheckpoint = repository.snapshotCheckpoint(storyDir, CheckpointType.MANUAL, "改稿后");
        assertFalse(Files.exists(journal(storyDir)));
        assertTrue(repository.readForeshadowSchedule(storyDir).isEmpty());
        assertTrue(repository.readForeshadowSettlements(storyDir).isEmpty());
        assertEquals(ready, repository.readPendingChapterEdit(storyDir));
        assertEquals(beforeAcceptance, Files.readString(acceptance));
        assertEquals(edited.getContent(), repository.readChapter(storyDir, 2).getContent());
        repository.completeChapterReflow(storyDir, repository.chapterWorkBasis(storyDir), ready);
        assertNull(repository.readPendingChapterEdit(storyDir));

        repository.restoreCheckpoint(storyDir, oldCheckpoint);
        assertEquals(List.of(oldSchedule), repository.readForeshadowSchedule(storyDir));
        assertEquals(List.of(oldSettlement), repository.readForeshadowSettlements(storyDir));
        assertEquals(second.getContent(), repository.readChapter(storyDir, 2).getContent());
        assertEquals("钥匙已经兑现", repository.readChapterSummaries(storyDir).get(1).getSummary());
        repository.restoreCheckpoint(storyDir, newCheckpoint);
        assertEquals(ready, repository.readPendingChapterEdit(storyDir));
        assertTrue(repository.readForeshadowSchedule(storyDir).isEmpty());
        assertEquals("重建摘要：门仍上锁", repository.readChapterSummaries(storyDir).get(1).getSummary());
        assertNoTmpResidue(storyDir);
    }

    @Test
    void recoverChapterCommit_isNoOpWhenNoJournal() throws Exception {
        Path storyDir = storyDir("20260902-story-0004");

        repository.recoverChapterCommit(storyDir);

        assertTrue(repository.readChapterSummaries(storyDir).isEmpty());
    }

    @Test
    void recoverChapterCommit_rejectsUnknownSchema() throws Exception {
        Path storyDir = storyDir("20260902-story-0005");
        Files.writeString(journal(storyDir), "{\"schema\":\"FUTURE_V9\",\"chapter\":{\"chapterNo\":1}}",
                StandardCharsets.UTF_8);

        assertThrows(IOException.class, () -> repository.recoverChapterCommit(storyDir));
        assertTrue(Files.exists(journal(storyDir)), "拒绝重放时日志必须保留供人工检查");
    }

    @Test
    void recoverChapterCommit_rejectsExternallyModifiedBody() throws Exception {
        Path storyDir = storyDir("20260902-story-0006");
        repository.writeChapters(storyDir, List.of(chapter(1, "开端", "原正文")));

        String journal = "{\"schema\":\"CHAPTER_COMMIT_V1\",\"chapter\":{\"chapterNo\":1,\"title\":\"开端\","
                + "\"content\":\"新正文\"},\"summaries\":[{\"chapterNo\":1,\"title\":\"开端\",\"summary\":\"梗概\"}],"
                + "\"guard\":{\"oldBodyHash\":\"" + ChapterManuscript.of(chapter(1, "开端", "原正文")).hash()
                + "\",\"physicalNumbers\":[1],\"sourceHashes\":{}}}";
        Files.writeString(journal(storyDir), journal, StandardCharsets.UTF_8);
        // 日志写入后有人手改了同一章：重放会静默覆盖这次修改。
        repository.writeChapters(storyDir, List.of(chapter(1, "开端", "外部改稿")));

        assertThrows(IllegalStateException.class, () -> repository.recoverChapterCommit(storyDir));
        assertEquals("外部改稿", repository.readChapter(storyDir, 1).getContent());
    }

    @Test
    void chapterWorkBasis_changesWithBodyMemoryAndFormalNumbers() throws Exception {
        Path storyDir = storyDir("20260902-story-0007");
        String initial = repository.chapterWorkBasis(storyDir);

        repository.commitChapter(storyDir, chapter(1, "开端", "正文一"), List.of(summary(1, "梗概一")), null);
        String afterCommit = repository.chapterWorkBasis(storyDir);
        assertNotEquals(initial, afterCommit, "提交后正式历史与摘要都变了，依据必须跟着变");

        assertEquals(afterCommit, repository.chapterWorkBasis(storyDir), "同一磁盘状态必须得到同一依据");

        Path authoringContext = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.AUTHORING_CONTEXT_FILE);
        Files.createDirectories(authoringContext.getParent());
        Files.writeString(authoringContext, "{\"revision\":\"rev-2\"}", StandardCharsets.UTF_8);
        String afterAuthoringChange = repository.chapterWorkBasis(storyDir);
        assertNotEquals(afterCommit, afterAuthoringChange, "作者约束快照变更必须立即改变工作依据");

        repository.writePendingChapterEdit(storyDir, new IStoryRepository.PendingChapterEdit(1, false));
        assertThrows(IllegalStateException.class, () -> repository.commitChapterReflow(
                storyDir, afterCommit, new IStoryRepository.PendingChapterEdit(1, false),
                new IStoryRepository.ChapterReflowState(
                        new IStoryRepository.PendingChapterEdit(1, true),
                        Map.of(1, ChapterManuscript.of(chapter(1, "开端", "正文一")).hash()),
                        List.of(summary(1, "梗概一")), new ConsistencyIndexEntity(), null, null)),
                "作者约束快照变更后，基于旧 basis 的回流提交必须被拦截");
    }

    @Test
    void committedPlanSurvivesRunRetention() throws Exception {
        Path dir = storyDir("20260902-story-archive");
        var body = chapter(1, "开端", "正文一");
        var plan = ChapterPlanItemEntity.builder().chapterNo(1).goal("已采纳").build();
        plan.setPlanBinding(new cn.novel.yonren.domain.novel.model.valobj.narrative.PlanBinding(
                1, null, "stage-1", 1, null, null, List.of(), List.of(), List.of(), null, "v1", List.of("必要交代")));
        var archive = new ChapterCommitState.PlanArchive(plan, ChapterManuscript.of(body).hash(), Map.of("raw", "原始答复"));
        repository.commitChapter(dir, body, new ChapterCommitState(List.of(summary(1, "梗概一")),
                null, null, null, null, null, null, null, null, archive));
        for (int i = 0; i < 23; i++) repository.createRunDirectory(dir, null);
        assertEquals("已采纳", repository.readChapterPlanItem(dir, 1).getGoal());
        var checkpoint = repository.snapshotCheckpoint(dir, CheckpointType.MANUAL, "归档测试");
        Path file = dir.resolve(StorageKeys.MEMORY_DIR).resolve("committed-plan-1.json");
        Files.delete(file);
        repository.restoreCheckpoint(dir, checkpoint);
        assertEquals(List.of("必要交代"), repository.readChapterPlanItem(dir, 1).getPlanBinding().requiredDeliveries());
        assertTrue(Files.readString(file).contains("原始答复"));
    }

    @Test
    void commitChapter_stateVariantWritesBlueprintsAndStaysReplayable() throws Exception {
        Path storyDir = storyDir("20260902-story-0008");
        StageBlueprintEntity blueprint = new StageBlueprintEntity();
        blueprint.setStageNo(1);
        blueprint.setStartChapter(1);
        blueprint.setEndChapter(10);
        ChapterCommitState state = new ChapterCommitState(List.of(summary(1, "梗概一")), null, null, null, null,
                null, null, List.of(blueprint), null);

        repository.commitChapter(storyDir, chapter(1, "开端", "正文一"), state);

        assertEquals(1, repository.readStageBlueprints(storyDir).size());
        assertFalse(Files.exists(journal(storyDir)));
        assertEquals(List.of(1), repository.readCommittedChapterNumbers(storyDir));
    }

    @Test
    void batchTailPersistsLateFinaleAndLeavesCommittedChapterFilesAlone() throws Exception {
        Path storyDir = storyDir("20260902-story-batch");
        Path runDir = repository.createRunDirectory(storyDir, null);
        var body = chapter(1, "开端", "正文一");
        var summaries = List.of(summary(1, "梗概一"));
        var stage = StageBlueprintEntity.builder().stageNo(1).startChapter(1).endChapter(1).build();
        repository.commitChapter(storyDir, body, new ChapterCommitState(
                summaries, null, null, null, null, null, null, List.of(stage), null));
        Path chapterFile = storyDir.resolve(StorageKeys.CHAPTER_DIR).resolve("chapter-0001.txt");
        Path summaryFile = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.SUMMARIES_FILE);
        Path blueprintFile = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.ROLLING_OUTLINE_FILE);
        for (Path path : List.of(chapterFile, summaryFile, blueprintFile)) {
            Files.setLastModifiedTime(path, FileTime.fromMillis(1_700_000_000_000L));
        }
        var chapterTime = Files.getLastModifiedTime(chapterFile);
        var summaryTime = Files.getLastModifiedTime(summaryFile);
        var blueprintTime = Files.getLastModifiedTime(blueprintFile);
        var plan = ChapterPlanAggregate.builder().storyId("story-1234567890")
                .chapters(List.of(ChapterPlanItemEntity.builder().chapterNo(1).title("开端").build())).build();
        var story = StoryContextEntity.builder().novel_title("渡口").build();
        var command = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var context = DefaultArmoryFactory.DynamicContext.builder()
                .storyDir(storyDir).runDir(runDir).storyContextEntity(story).chapterPlanAggregate(plan)
                .chapterStateCommitted(true).chapterContents(List.of(body)).chapterSummaries(summaries)
                .stageBlueprints(List.of(stage)).build();
        var tail = new PersistChapterPlanNode();
        ReflectionTestUtils.setField(tail, "storyRepository", repository);
        tail.apply(command, context);
        assertEquals(blueprintTime, Files.getLastModifiedTime(blueprintFile));

        stage.setFinaleAudit(FinaleAuditEntity.builder().overallPass(false)
                .reworkTasks(List.of("交代渡船去向")).build());
        context.setStageBlueprintsChangedAfterCommit(true);
        tail.apply(command, context);

        assertEquals(chapterTime, Files.getLastModifiedTime(chapterFile));
        assertEquals(summaryTime, Files.getLastModifiedTime(summaryFile));
        var restarted = new StoryRepository();
        restarted.recoverChapterCommit(storyDir);
        assertEquals(List.of(1), restarted.readCommittedChapterNumbers(storyDir));
        assertEquals("正文一", restarted.readChapter(storyDir, 1).getContent());
        assertEquals("梗概一", restarted.readChapterSummaries(storyDir).get(0).getSummary());
        assertEquals(List.of("交代渡船去向"), restarted.readStageBlueprints(storyDir).get(0).getFinaleAudit().getReworkTasks());
    }

    @Test
    void generationPersistsTheFinaleReworkPlanWhenCancelledAfterFirstCommit() throws Exception {
        Path storyDir = storyDir("20260902-story-finale-cancel");
        Path runDir = repository.createRunDirectory(storyDir, null);
        Path chapterFile = storyDir.resolve(StorageKeys.CHAPTER_DIR).resolve("chapter-0001.txt");
        FileTime committedTime = FileTime.fromMillis(1_700_000_000_000L);
        String rework = "交代尚未归港的渡船";
        var job = new GenerationJob("finale-then-cancel");
        var finale = mock(FinaleReviewService.class);
        when(finale.review(any(), any(), any(), any(), any(), any())).thenAnswer(inv -> {
            assertEquals(repository.readChapter(storyDir, 1).getContent(), inv.getArgument(4, Map.class).get(1));
            assertEquals(List.of(1), repository.readCommittedChapterNumbers(storyDir));
            Files.setLastModifiedTime(chapterFile, committedTime);
            job.requestCancel();
            return FinaleAuditEntity.builder().overallPass(false).reworkTasks(List.of(rework)).build();
        });
        var writing = mock(LlmInvokeService.class);
        when(writing.invokeWriting(any(), any(), any(ChapterWritingPrompt.class), anyMap())).thenReturn(
                new LlmInvokeService.WritingCompletion(
                        "{\"chapterNo\":1,\"title\":\"渡口\",\"content\":\"渡船靠岸。\"}", null, null));
        var llm = mock(LlmGateway.class);
        when(llm.complete(any(), any())).thenReturn("{\"summary\":\"渡船靠岸。\"}");
        var gate = mock(QualityGate.class);
        when(gate.auditEnabled()).thenReturn(true);
        when(gate.auditAndReviseIfEnabled(any(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any()))
                .thenReturn(cn.novel.yonren.domain.novel.model.valobj.quality.GateResult.of(List.of(), 0, 0));
        var candidate = mock(ChapterCandidateService.class);
        when(candidate.challengeWriting(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(5));
        var properties = new StoryProperties();
        properties.setWriterContextMode(StoryProperties.WriterContextMode.DIRECT);
        var worker = new ChapterWorker();
        Map.<String, Object>ofEntries(
                Map.entry("storyRepository", repository),
                Map.entry("storyProperties", properties),
                Map.entry("llmInvokeService", writing),
                Map.entry("chapterSummaryService", new ChapterSummaryService(llm)),
                Map.entry("chapterMemoryService", new ChapterMemoryService(new ForeshadowPriorityService())),
                Map.entry("consistencyIndexService", new ConsistencyIndexService()),
                Map.entry("styleStatService", new StyleStatService()),
                Map.entry("batchHealthService", new BatchHealthService()),
                Map.entry("foreshadowScheduleService", new ForeshadowScheduleService()),
                Map.entry("stageReportService", new StageReportService()),
                Map.entry("storyMemoryService", mock(StoryMemoryService.class)),
                Map.entry("qualityDebtService", new cn.novel.yonren.domain.novel.service.armory.memory.QualityDebtService()),
                Map.entry("finaleReviewService", finale),
                Map.entry("qualityGate", gate),
                Map.entry("chapterCandidateService", candidate)
        ).forEach((field, value) -> ReflectionTestUtils.setField(worker, field, value));
        var persist = new PersistChapterPlanNode();
        ReflectionTestUtils.setField(persist, "storyRepository", repository);
        var generate = new GenerateChapterContentNode();
        ReflectionTestUtils.setField(generate, "chapterWorker", worker);
        ReflectionTestUtils.setField(generate, "persistChapterPlanNode", persist);
        ReflectionTestUtils.setField(generate, "storyRepository", repository);
        ReflectionTestUtils.setField(generate, "storyProperties", properties);

        var stage = StageBlueprintEntity.builder().stageNo(1).startChapter(1).endChapter(1)
                .storyPhase("EPILOGUE").finalVolumeDeclared(true).completedFinaleBeats(List.of("渡船靠岸"))
                .exitConditions(List.of("渡船靠岸"))
                .exitResults(List.of(new StageBlueprintEntity.ExitConditionResult("渡船靠岸", true, 1, "渡船靠岸。", null)))
                .build();
        var firstChapter = ChapterPlanItemEntity.builder().chapterNo(1).title("渡口").chapterType(ChapterType.FINALE)
                .goal("交接渡船").keyEvents(List.of("渡船靠岸")).build();
        var plan = ChapterPlanAggregate.builder().storyId("story-1234567890")
                .chapters(new ArrayList<>(List.of(firstChapter))).build();
        var story = StoryContextEntity.builder().novel_title("渡口").theme("悬疑").build();
        var storyVO = new StoryVO();
        storyVO.setModule(new StoryVO.Module());
        var command = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(storyVO).build();
        var context = DefaultArmoryFactory.DynamicContext.builder().storyDir(storyDir).runDir(runDir)
                .chapterPlanAggregate(plan).stageBlueprints(new ArrayList<>(List.of(stage)))
                .maxChapterCount(10).usedPromptMap(new HashMap<>()).job(job).build();

        generate.apply(command, context);

        verify(finale).review(any(), any(), any(), any(), any(), any());
        assertEquals(committedTime, Files.getLastModifiedTime(chapterFile));
        var reopened = new StoryRepository();
        reopened.recoverChapterCommit(storyDir);
        assertEquals(List.of(1), reopened.readCommittedChapterNumbers(storyDir));
        assertEquals("渡船靠岸。", reopened.readChapterSummaries(storyDir).get(0).getSummary());
        var stages = reopened.readStageBlueprints(storyDir);
        assertEquals(List.of(rework), stages.get(0).getFinaleAudit().getReworkTasks());
        assertEquals(2, stages.get(1).getStartChapter());
        assertEquals(1, stages.get(1).getReworkRound());
        assertEquals(List.of(rework), stages.get(1).getRemainingFinaleBeats());
        assertFalse(Files.readString(runDir.resolve(StorageKeys.CHAPTER_PLAN_FILE)).contains(rework),
                "未规划的返工窗口不能伪装成已核验章计划");
    }

    @Test
    void commitChapter_stateVariantRejectsDiscontinuousSummaries() throws Exception {
        Path storyDir = storyDir("20260902-story-0009");
        ChapterCommitState state = new ChapterCommitState(List.of(summary(1, "梗概一"), summary(3, "跳章")),
                null, null, null, null, null, null, null, null);

        assertThrows(IllegalArgumentException.class,
                () -> repository.commitChapter(storyDir, chapter(1, "开端", "正文一"), state));
    }

    @Test
    void saveHumanEdit_marksPendingReflowAndRecordsAcceptance() throws Exception {
        Path storyDir = storyDir("20260902-story-0010");
        repository.commitChapter(storyDir, chapter(1, "开端", "正文一"), List.of(summary(1, "梗概一")), null);

        repository.saveHumanEdit(storyDir, chapter(1, "开端", "手改正文"),
                new cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.PendingChapterEdit(1, false));

        assertEquals("手改正文", repository.readChapter(storyDir, 1).getContent());
        var pending = repository.readPendingChapterEdit(storyDir);
        assertNotNull(pending);
        assertEquals(1, pending.fromChapter());
        assertFalse(pending.summariesReady(), "编辑后摘要尚未重建");
        var acceptance = repository.readChapterAcceptance(storyDir, 1);
        assertNotNull(acceptance);
        assertEquals(ChapterAcceptance.Method.HUMAN_EDIT, acceptance.method());
        assertEquals(ChapterManuscript.of(chapter(1, "开端", "手改正文")).hash(), acceptance.manuscriptHash());
        assertFalse(Files.exists(journal(storyDir)));
    }

    /**
     * 传 null 待回流标记 = 「正文已改但不需要重建记忆」（改文风）。
     * 此时不写标记，但编辑纪元仍须推进——否则编辑前生成的旧稿还能提交回来。
     */
    @Test
    void saveHumanEdit_withoutPendingReflow_stillAdvancesEpoch() throws Exception {
        Path storyDir = storyDir("20260902-story-0010b");
        repository.commitChapter(storyDir, chapter(1, "开端", "正文一"), List.of(summary(1, "梗概一")), null);
        Path epochFile = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.CHAPTER_WORK_EPOCH_FILE);
        String oldEpoch = Files.exists(epochFile) ? Files.readString(epochFile) : null;

        repository.saveHumanEdit(storyDir, chapter(1, "开端", "去AI味后的正文"), null);

        assertEquals("去AI味后的正文", repository.readChapter(storyDir, 1).getContent());
        assertNull(repository.readPendingChapterEdit(storyDir), "不承诺稍后回流，就不留下待办");
        var acceptance = repository.readChapterAcceptance(storyDir, 1);
        assertNotNull(acceptance);
        assertEquals(ChapterAcceptance.Method.HUMAN_EDIT, acceptance.method());
        assertTrue(Files.exists(epochFile), "人工编辑必须推进编辑纪元");
        assertNotEquals(oldEpoch, Files.readString(epochFile), "旧稿不能跨编辑提交");
        assertFalse(Files.exists(journal(storyDir)));
    }

    @Test
    void saveHumanEdit_withoutPending_preservesExistingMarker() throws Exception {
        Path storyDir = storyDir("20260902-story-0010c");
        repository.commitChapter(storyDir, chapter(1, "开端", "正文一"), List.of(summary(1, "梗概一")), null);
        repository.saveHumanEdit(storyDir, chapter(1, "开端", "情节修改"),
                new cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.PendingChapterEdit(1, false));

        repository.saveHumanEdit(storyDir, chapter(1, "开端", "情节修改后再润色"), null);

        assertNotNull(repository.readPendingChapterEdit(storyDir), "普通保存不能抹掉此前未完成的补算");
        assertEquals(1, repository.readPendingChapterEdit(storyDir).fromChapter());
    }

    @Test
    void saveHumanEdit_keepsEarliestAffectedChapterAcrossRepeatedEdits() throws Exception {
        Path storyDir = storyDir("20260902-story-0011");
        repository.commitChapter(storyDir, chapter(1, "开端", "正文一"), List.of(summary(1, "梗概一")), null);
        repository.commitChapter(storyDir, chapter(2, "推进", "正文二"), List.of(summary(1, "梗概一"), summary(2, "梗概二")), null);

        repository.saveHumanEdit(storyDir, chapter(2, "推进", "手改二"),
                new cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.PendingChapterEdit(2, false));
        repository.saveHumanEdit(storyDir, chapter(1, "开端", "手改一"),
                new cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.PendingChapterEdit(1, false));

        assertEquals(1, repository.readPendingChapterEdit(storyDir).fromChapter(), "重复编辑必须收敛到最早受影响章");
    }

    @Test
    void saveHumanEdit_rejectsOutOfRangePendingEdit() throws Exception {
        Path storyDir = storyDir("20260902-story-0012");
        repository.commitChapter(storyDir, chapter(1, "开端", "正文一"), List.of(summary(1, "梗概一")), null);

        assertThrows(IllegalArgumentException.class, () -> repository.saveHumanEdit(storyDir,
                chapter(1, "开端", "手改"),
                new cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.PendingChapterEdit(2, false)));
    }

    @Test
    void readPendingChapterEdit_rejectsCorruptFile() throws Exception {
        Path storyDir = storyDir("20260902-story-0013");
        Path file = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.PENDING_CHAPTER_EDIT_FILE);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{not json", StandardCharsets.UTF_8);

        assertThrows(IOException.class, () -> repository.readPendingChapterEdit(storyDir));
    }

    @Test
    void writePendingChapterEdit_nullClearsMarker() throws Exception {
        Path storyDir = storyDir("20260902-story-0014");
        repository.writePendingChapterEdit(storyDir,
                new cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.PendingChapterEdit(3, true));
        assertNotNull(repository.readPendingChapterEdit(storyDir));

        repository.writePendingChapterEdit(storyDir, null);

        assertNull(repository.readPendingChapterEdit(storyDir));
    }

    @Test
    void readChapterAcceptance_flagsBasisChangedAfterEarlierHumanEdit() throws Exception {
        Path storyDir = storyDir("20260902-story-0015");
        repository.commitChapter(storyDir, chapter(1, "开端", "正文一"), List.of(summary(1, "梗概一")), null);
        repository.commitChapter(storyDir, chapter(2, "推进", "正文二"), List.of(summary(1, "梗概一"), summary(2, "梗概二")), null);
        assertNull(repository.readChapterAcceptance(storyDir, 2), "未记录验收的章节返回 null");

        repository.saveHumanEdit(storyDir, chapter(1, "开端", "手改一"),
                new cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.PendingChapterEdit(1, false));

        var earlier = repository.readChapterAcceptance(storyDir, 1);
        assertNotNull(earlier);
        assertFalse(earlier.basisChanged());
    }

    @Test
    void recoverChapterCommit_replaysInterruptedHumanEdit() throws Exception {
        Path storyDir = storyDir("20260902-story-0017");
        repository.commitChapter(storyDir, chapter(1, "开端", "正文一"), List.of(summary(1, "梗概一")), null);
        String oldEpoch = Files.exists(storyDir.resolve(StorageKeys.MEMORY_DIR)
                .resolve(StorageKeys.CHAPTER_WORK_EPOCH_FILE))
                ? Files.readString(storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.CHAPTER_WORK_EPOCH_FILE))
                : null;
        String hash = ChapterManuscript.of(chapter(1, "开端", "手改一")).hash();

        // 模拟编辑事务在写日志后中断：正文、待回流标记、验收记录都还没落盘。
        String journal = "{\"schema\":\"CHAPTER_COMMIT_V1\",\"chapter\":{\"chapterNo\":1,\"title\":\"开端\","
                + "\"content\":\"手改一\"},\"acceptance\":{\"method\":\"HUMAN_EDIT\",\"manuscriptHash\":\"" + hash
                + "\",\"actor\":\"local-author\",\"reason\":\"正式章节手工保存\",\"acceptedAtMs\":1},"
                + "\"edit\":{\"fromChapter\":1,\"summariesReady\":false},\"epoch\":\"epoch-after-edit\"}";
        Files.writeString(journal(storyDir), journal, StandardCharsets.UTF_8);

        repository.recoverChapterCommit(storyDir);

        assertEquals("手改一", repository.readChapter(storyDir, 1).getContent());
        assertEquals(1, repository.readPendingChapterEdit(storyDir).fromChapter());
        assertNotNull(repository.readChapterAcceptance(storyDir, 1));
        assertEquals("epoch-after-edit", Files.readString(
                storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.CHAPTER_WORK_EPOCH_FILE)));
        assertFalse(Files.exists(journal(storyDir)));
        assertNotEquals(oldEpoch, "epoch-after-edit", "编辑纪元必须推进，旧稿不能跨编辑提交");
        // 编辑只改正文，不伪造摘要：重放后摘要仍是提交时的版本，等待回流。
        assertEquals("梗概一", repository.readChapterSummaries(storyDir).get(0).getSummary());
    }

    @Test
    void recoverChapterCommit_replaysHumanEditWithoutPendingAndAdvancesEpoch() throws Exception {
        Path storyDir = storyDir("20260902-story-0017b");
        repository.commitChapter(storyDir, chapter(1, "开端", "正文一"), List.of(summary(1, "梗概一")), null);
        String hash = ChapterManuscript.of(chapter(1, "开端", "仅润色")).hash();
        String journal = "{\"schema\":\"CHAPTER_COMMIT_V1\",\"chapter\":{\"chapterNo\":1,\"title\":\"开端\","
                + "\"content\":\"仅润色\"},\"acceptance\":{\"method\":\"HUMAN_EDIT\",\"manuscriptHash\":\"" + hash
                + "\",\"actor\":\"local-author\",\"reason\":\"正式章节手工保存\",\"acceptedAtMs\":1},"
                + "\"epoch\":\"epoch-without-pending\"}";
        Files.writeString(journal(storyDir), journal, StandardCharsets.UTF_8);

        repository.recoverChapterCommit(storyDir);

        assertEquals("仅润色", repository.readChapter(storyDir, 1).getContent());
        assertNull(repository.readPendingChapterEdit(storyDir));
        assertNotNull(repository.readChapterAcceptance(storyDir, 1));
        assertEquals("epoch-without-pending", Files.readString(storyDir.resolve(StorageKeys.MEMORY_DIR)
                .resolve(StorageKeys.CHAPTER_WORK_EPOCH_FILE)));
        assertFalse(Files.exists(journal(storyDir)));
        assertEquals("梗概一", repository.readChapterSummaries(storyDir).get(0).getSummary());
    }

    @Test
    void recoverChapterCommit_rejectsEditJournalWithoutAcceptance() throws Exception {
        Path storyDir = storyDir("20260902-story-0018");
        String journal = "{\"schema\":\"CHAPTER_COMMIT_V1\",\"chapter\":{\"chapterNo\":1,\"title\":\"开端\","
                + "\"content\":\"手改一\"},\"edit\":{\"fromChapter\":1,\"summariesReady\":false},\"epoch\":\"e\"}";
        Files.writeString(journal(storyDir), journal, StandardCharsets.UTF_8);

        assertThrows(IOException.class, () -> repository.recoverChapterCommit(storyDir));
    }

    @Test
    void commitChapter_leavesNoTmpResidueAnywhere() throws Exception {
        Path storyDir = storyDir("20260902-story-0016");
        repository.commitChapter(storyDir, chapter(1, "开端", "正文一"), List.of(summary(1, "梗概一")), null);

        assertNoTmpResidue(storyDir);
    }

    private Path storyDir(String name) throws IOException {
        Path dir = workspace.resolve(name);
        Files.createDirectories(dir.resolve(StorageKeys.MEMORY_DIR));
        return dir;
    }

    private static Path journal(Path storyDir) {
        return storyDir.resolve(StorageKeys.CHAPTER_COMMIT_FILE);
    }

    private static ChapterContentEntity chapter(int no, String title, String content) {
        ChapterContentEntity entity = new ChapterContentEntity();
        entity.setChapterNo(no);
        entity.setTitle(title);
        entity.setContent(content);
        return entity;
    }

    private static ChapterSummaryEntity summary(int no, String text) {
        ChapterSummaryEntity entity = new ChapterSummaryEntity();
        entity.setChapterNo(no);
        entity.setTitle("第" + no + "章");
        entity.setSummary(text);
        return entity;
    }

    private static void assertNoTmpResidue(Path root) throws IOException {
        try (var stream = Files.walk(root)) {
            List<Path> residues = stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".tmp")).toList();
            assertTrue(residues.isEmpty(), "残留临时文件：" + residues);
        }
    }

    @Test
    void rawSummaryStartsAnEventAndRestoresItsConsequenceFromCommittedChapters() throws Exception {
        verifyNarrativeCommit(false);
    }

    @Test
    void interruptedBlueprintWriteRecoversDecisionAndConsequenceTogether() throws Exception {
        verifyNarrativeCommit(true);
    }

    private void verifyNarrativeCommit(boolean interruptAtHandoff) throws Exception {
        Path dir = storyDir("20260902-story-0082");
        var config = new StoryProperties();
        config.getNarrative().setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        var llm = mock(LlmGateway.class);
        var summaries = new ChapterSummaryService(llm);
        summaries.setStoryProperties(config);
        when(llm.complete(any(), any())).thenReturn("""
                {"summary":"接单","eventCandidates":[{"kind":"OPEN","question":"订单能否按时交货",
                "quote":"沈砚接下订单。","attribution":"EXPLICIT_NARRATION"}]}
                """, """
                {"summary":"退单","eventCandidates":[{"kind":"CLOSE","ref":"E1","outcome":"FAILED",
                "quote":"订单正式取消。依约须退回订金。","fact":"订单正式取消","consequence":"退回订金","attribution":"EXPLICIT_NARRATION"}]}
                """);
        config.getNarrative().setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L3);
        config.getNarrative().setStageTransition(StoryProperties.NarrativeProperties.StageTransitionMode.APPLY);
        String action = "沈砚读完取消通知，独自到柜台退回订金";
        var objective = new StageObjective("stage-1", 1, 1, "能否交货", List.of(),
                List.of(new StageObjective.ConditionSpec("B", "订单取消", StageObjective.ConditionKind.REQUIRED_STATE,
                        StageObjective.ConditionSource.AUTHOR, "STAGE", 1)),
                List.of(new StageObjective.RouteSpec("cancel", "退单", List.of("B"), action, true, true)),
                List.of(), new StageObjective.Boundary(null, 2, false, 1, 2), List.of());
        var source = StageBlueprintEntity.builder().stageNo(1).volumeNo(1).startChapter(1).endChapter(2)
                .stageObjective(objective).build();
        cn.novel.yonren.domain.novel.service.armory.narrative.StageDecisionSupport
                .restrictGeneratedRoutes(source, "【允许路线：退单】");
        var next = StageBlueprintEntity.builder().stageNo(2).volumeNo(1).startChapter(3).endChapter(4)
                .mainLineByChapter(List.of(new StageBlueprintEntity.MainLineBeat(3, "发货"))).build();
        String[] prose = {"沈砚接下订单。","订单正式取消。依约须退回订金。"};
        var texts = new java.util.LinkedHashMap<Integer, String>();
        for (int no = 1; no <= 2; no++) {
            var history = repository.readChapterSummaries(dir);
            var item = ChapterPlanItemEntity.builder().chapterNo(no).title("第" + no + "章").build();
            var chapter = chapter(no, item.getTitle(), prose[no - 1]);
            var ms = ChapterManuscript.of(chapter);
            texts.put(no, ms.content());
            var s = summaries.summarize(new StoryVO(), item, ms.content(), no, null, List.of(), history);
            s.setManuscriptHash(ms.hash());
            cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder.bind(s, ms, history, false);
            var priorView = NarrativeReplay.through(history, no - 1);
            var bound = EventEvidenceBinder.bind(history, priorView, s, ms);
            var all = new java.util.ArrayList<>(history);
            all.add(s);
            source.setEvidenceRangeFingerprint(NarrativeEvidenceRange.fingerprint(1, 2, all));
            List<cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision> decisions = new java.util.ArrayList<>();
            if (no == 2) {
                var o = source.getStageObjective();
                var condB = o.conditions().get(0);
                String quote = "订单正式取消。";
                int idx = ms.content().indexOf(quote);
                var rawEval = new cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision.ConditionEvaluation(
                        condB.conditionId(), condB.revision(), condB.description(), condB.kind(),
                        cn.novel.yonren.domain.novel.model.valobj.narrative.ConditionVerdict.MET,
                        List.of(new cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef(
                                2, ms.hash(),
                                cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef.SourceType.MANUSCRIPT,
                                "test", idx, idx + quote.length(), quote, "EXPLICIT_NARRATION", "SUPPORT")),
                        null, 1, 1);
                var evals = cn.novel.yonren.domain.novel.service.armory.narrative.StageDecisionSupport.verified(List.of(rawEval), texts);
                var preview = ChapterSummaryEntity.builder().chapterNo(no).manuscriptHash(ms.hash())
                        .narrativeFrame(cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeFrameBuilder.buildWithFacts(
                                priorView, s, ms, bound.definitions(), bound.changes(), List.of(), List.of(), List.of(),
                                config.getNarrative().getPolicyVersion())).build();
                var prefix = new java.util.ArrayList<>(history);
                prefix.add(preview);
                var currentView = NarrativeReplay.through(prefix, no);
                var dec = cn.novel.yonren.domain.novel.service.armory.narrative.StageTransitionPolicy.evaluate(
                        new cn.novel.yonren.domain.novel.service.armory.narrative.StageTransitionPolicy.EvaluationContext(
                                o, evals, currentView, no, ms.hash(),
                                cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision.Scope.STAGE,
                                false, true, false, false, java.util.Set.of()))
                        .withExecutionControl(false, true, null)
                        .withEvidenceRange(source.getEvidenceRangeFingerprint())
                        .withObjectiveFingerprint(EffectiveRoutePolicy.fingerprint(o));
                source.setStageDecision(dec);
                decisions.add(dec);
            }
            s.setNarrativeFrame(cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeFrameBuilder.buildWithFacts(
                    priorView, s, ms, bound.definitions(), bound.changes(), decisions, List.of(), List.of(),
                    config.getNarrative().getPolicyVersion()));
            List<StageBlueprintEntity> blueprints = List.of(source, next);
            EffectiveRoutePolicy.project(blueprints, next, all, no, 4, List.of(), config.getNarrative());
            var state = new ChapterCommitState(all, null, null, null, null, null, null, blueprints, null);
            if (interruptAtHandoff && no == 2) {
                var interrupted = new StoryRepository() {
                    @Override public void writeStageBlueprints(Path path, List<StageBlueprintEntity> stages) throws IOException {
                        throw new IOException("模拟摘要落盘后蓝图写入中断");
                    }
                };
                var error = assertThrows(IOException.class, () -> interrupted.commitChapter(dir, chapter, state));
                assertEquals("模拟摘要落盘后蓝图写入中断", error.getMessage());
                assertTrue(Files.exists(journal(dir)));
                assertEquals(2, repository.readChapterSummaries(dir).size());
                assertEquals("发货", repository.readStageBlueprints(dir).get(1).getMainLineByChapter().get(0).getAdvance());
            } else {
                repository.commitChapter(dir, chapter, state);
            }
            var reopened = new StoryRepository();
            reopened.recoverChapterCommit(dir);
            assertFalse(Files.exists(journal(dir)));
            reopened.recoverChapterCommit(dir);
            var saved = reopened.readChapterSummaries(dir);
            var after = NarrativeReplay.through(saved, no);
            assertEquals(NarrativeReplay.through(all, no), after);
            assertTrue(after.pendingVerifications().isEmpty(), after.pendingVerifications().toString());
            assertEquals(1, after.events().size());
            assertTrue(saved.get(no - 1).getEventCandidates() == null);
            if (no == 1) assertEquals(1, after.openEventIds().size());
            else {
                assertEquals(1, after.closedEventIds().size());
                assertTrue(EventEvidenceBinder.catalog(saved, 3, null).text().contains("退回订金"));
                var restored = reopened.readStageBlueprints(dir);
                var target = restored.get(1);
                assertEquals(1, target.getRouteRevisions().size());
                assertEquals(action, target.getMainLineByChapter().get(0).getAdvance());
                assertEquals(after.closedEventIds(), target.getRouteRevisions().get(0).eventRefs());
                assertNull(EffectiveRoutePolicy.verifySource(restored, target, 3, saved));
                var candidate = ChapterPlanItemEntity.builder().chapterNo(3).mainLineAdvance(action).build();
                EffectiveRoutePolicy.bind(target, candidate, config.getNarrative());
            }
        }
    }

    @Test
    void commitAndRecoverPreservesV2FactChangesAndBreakpointsIdentically() throws Exception {
        Path dir = storyDir("20261218-story-v2-facts");
        var ch1 = chapter(1, "立钥", "林默亲手将铜钥匙锁入内箱。");
        var ms1 = ChapterManuscript.of(ch1);
        var res1 = cn.novel.yonren.domain.novel.service.armory.narrative.FactTransitionPolicy.evaluate(
                NarrativeReplay.through(List.of(), 0), ms1, List.of(
                        cn.novel.yonren.domain.novel.service.armory.narrative.FactTransitionPolicy.CandidateChange.observation(
                                "铜钥匙",
                                cn.novel.yonren.domain.novel.model.valobj.narrative.FactChange.Attribute.HOLDING,
                                cn.novel.yonren.domain.novel.model.valobj.narrative.FactChange.Operation.SET,
                                "林默持有", "林默", "林默亲手将铜钥匙锁入内箱")));
        var s1 = ChapterSummaryEntity.builder().chapterNo(1).title("立钥").summary("收好铜钥匙")
                .manuscriptHash(ms1.hash()).build();
        s1.setNarrativeFrame(cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeFrameBuilder.buildWithFacts(
                NarrativeReplay.through(List.of(), 0), s1, ms1, List.of(), List.of(), List.of(),
                res1.admitted(), List.of(), "narrative-v2"));
        repository.commitChapter(dir, ch1, new ChapterCommitState(List.of(s1), null, null, null, null, null, null, null, null));

        var view1 = NarrativeReplay.through(repository.readChapterSummaries(dir), 1);
        assertEquals("林默持有", view1.factOf("铜钥匙",
                cn.novel.yonren.domain.novel.model.valobj.narrative.FactChange.Attribute.HOLDING).value());

        // 第2章写入 END 断点并在持久化阶段模拟中断，随后经 recoverChapterCommit 原子恢复
        var ch2 = chapter(2, "失钥", "铜钥匙在渡口落入江底，再无踪迹。");
        var ms2 = ChapterManuscript.of(ch2);
        var res2 = cn.novel.yonren.domain.novel.service.armory.narrative.FactTransitionPolicy.evaluate(
                view1, ms2, List.of(
                        cn.novel.yonren.domain.novel.service.armory.narrative.FactTransitionPolicy.CandidateChange.observation(
                                "铜钥匙",
                                cn.novel.yonren.domain.novel.model.valobj.narrative.FactChange.Attribute.HOLDING,
                                cn.novel.yonren.domain.novel.model.valobj.narrative.FactChange.Operation.END,
                                null, null, "铜钥匙在渡口落入江底")));
        var s2 = ChapterSummaryEntity.builder().chapterNo(2).title("失钥").summary("铜钥匙遗失")
                .manuscriptHash(ms2.hash()).build();
        s2.setNarrativeFrame(cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeFrameBuilder.buildWithFacts(
                view1, s2, ms2, List.of(), List.of(), List.of(), res2.admitted(), List.of(), "narrative-v2"));

        List<ChapterSummaryEntity> expectedSummaries = List.of(s1, s2);
        var interrupted = new StoryRepository() {
            @Override
            public void writeChapterSummaries(Path path, List<ChapterSummaryEntity> summaries) throws IOException {
                throw new IOException("模拟 v2 摘要落盘中断");
            }
        };
        assertThrows(IOException.class, () -> interrupted.commitChapter(dir, ch2,
                new ChapterCommitState(expectedSummaries, null, null, null, null, null, null, null, null)));
        assertTrue(Files.exists(journal(dir)));

        var reopened = new StoryRepository();
        reopened.recoverChapterCommit(dir);
        assertFalse(Files.exists(journal(dir)));

        var recoveredSummaries = reopened.readChapterSummaries(dir);
        var recoveredView = NarrativeReplay.through(recoveredSummaries, 2);
        var expectedView = NarrativeReplay.through(expectedSummaries, 2);
        assertEquals(expectedView.viewHash(), recoveredView.viewHash());
        assertEquals(expectedView.factPrefixFingerprint(), recoveredView.factPrefixFingerprint());
        assertEquals(NarrativeReplay.FactStatus.ENDED, recoveredView.factOf("铜钥匙",
                cn.novel.yonren.domain.novel.model.valobj.narrative.FactChange.Attribute.HOLDING).status());
        assertFalse(recoveredView.hasHistoryCorruption());
    }


    @Test
    void miniArcRestoresOnlyCommittedFactsAndFinaleFromDisk() throws Exception {
        var dir = storyDir("20261220-story-0001");
        repository.writeStoryMeta(dir, new IStoryRepository.StoryMeta(2, "MINI_ARC"));
        var first = summary(1, "约好周六归还");
        first.setArcStart(ChapterSummaryEntity.ArcStart.builder().goal("借钥匙").build());
        first.setArcOutcome("借到钥匙");
        first.setArcOutcomeEvidence("借到了钥匙");
        first.setFactChanges(List.of(new ChapterSummaryEntity.ArcFactChange(
                "归还日", "AGREEMENT", "周六", "SET", "约好周六归还", 1)));
        repository.commitChapter(dir, chapter(1, "借用", "借到了钥匙，约好周六归还。"), List.of(first), null);

        var restored = repository.readChapterSummaries(dir);
        var view = cn.novel.yonren.domain.novel.service.armory.miniarc.DynamicBible.view(restored, 2);
        assertTrue(view.closed());
        assertNull(ChapterSummaryEntity.completionOf(restored));
        assertEquals("周六", view.facts().get(0).getValue());

        var second = summary(2, "如约归还");
        second.setArcStart(ChapterSummaryEntity.ArcStart.builder().goal("还钥匙").bible(view.facts()).build());
        second.setFactChanges(List.of(new ChapterSummaryEntity.ArcFactChange(
                "归还日", "AGREEMENT", null, "END", "已经归还", 2)));
        second.setTimePointEvidence("2002年6月29日");
        second.setCompletionState("PENDING_FINALE_AUDIT");
        repository.commitChapter(dir, chapter(2, "归还", "2002年6月29日，钥匙已经归还。"),
                List.of(restored.get(0), second), null);
        var pending = repository.readChapterSummaries(dir);
        assertEquals("PENDING_FINALE_AUDIT", ChapterSummaryEntity.completionOf(pending));
        pending.get(1).setFinaleAudit(cn.novel.yonren.domain.novel.model.entity.FinaleAuditEntity.builder()
                .overallPass(true).note("终审完成").build());
        pending.get(1).setCompletionState("STORY_COMPLETED");
        repository.writeChapterSummaries(dir, pending);

        var reopened = new StoryRepository();
        var history = reopened.readChapterSummaries(dir);
        assertEquals("MINI_ARC", reopened.readStoryMeta(dir).planningMode());
        assertEquals("STORY_COMPLETED", ChapterSummaryEntity.completionOf(history));
        assertTrue(history.get(1).getFinaleAudit().isOverallPass());
        assertEquals("2002年6月29日", history.get(1).getTimePointEvidence());
        assertTrue(cn.novel.yonren.domain.novel.service.armory.miniarc.DynamicBible.view(history, 3).facts().isEmpty());
        assertTrue(reopened.readStageBlueprints(dir).isEmpty());
    }

    private ChapterCommitState arcState(List<ChapterSummaryEntity> summaries) {
        return new ChapterCommitState(summaries, null, List.of(), null, null, null, null, null, null);
    }

    private ChapterCommitState.PlanArchive arcArchive(int no, ChapterContentEntity chapter, String summary) {
        var plan = ChapterPlanItemEntity.builder().chapterNo(no).title(chapter.getTitle())
                .goal(summary).build();
        return new ChapterCommitState.PlanArchive(plan, ChapterManuscript.of(chapter).hash(),
                Map.of("strategy", "MINI_ARC_WHOLE"));
    }

    @Test
    void arcCommitPublishesWholeArcOnceAndKeepsLegacyBlueprintsUntouched() throws Exception {
        Path dir = storyDir("20261223-story-0001");
        repository.writeStoryMeta(dir, new IStoryRepository.StoryMeta(0, "MINI_ARC"));
        repository.commitChapter(dir, chapter(1, "旧章", "第一章正文"),
                List.of(summary(1, "旧摘要")), null);
        var legacyStage = StageBlueprintEntity.builder().stageNo(1).startChapter(1).endChapter(10)
                .stageGoal("旧模式蓝图").build();
        repository.writeStageBlueprints(dir, List.of(legacyStage));

        var ch2 = chapter(2, "清晨询价", "林叔说：“留十块钱的货，最迟下周五回话。”\n\n阿青记下。");
        var ch3 = chapter(3, "渡口耽搁", "去渡口的路上耽搁了两天。\n\n阿青没有付定金。");
        var ch4 = chapter(4, "回话未定", "下周五还没到，阿青把话又核对了一遍。");
        var s2 = summary(2, "林叔留货待回话");
        s2.setManuscriptHash(ChapterManuscript.of(ch2).hash());
        var s3 = summary(3, "赶路未付款");
        s3.setManuscriptHash(ChapterManuscript.of(ch3).hash());
        var s4 = summary(4, "本幕阿青询价留货，未付定金，等周五回话");
        s4.setManuscriptHash(ChapterManuscript.of(ch4).hash());
        s4.setStoryClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder()
                .elapsedDays(2).displayTime("2002年6月20日 周四").build());
        s4.setTimePoint("2002年6月20日 周四");
        s4.setTimePointScope("CURRENT");
        s4.setArcReview(ChapterSummaryEntity.ArcReview.builder()
                .startChapter(2).brief(s4.getSummary())
                .progress(List.of(ChapterSummaryEntity.ArcProgress.builder()
                        .outlineRef("留货约定").outcome("只询价留货，尚未付定金")
                        .chapterNo(2).paragraphStart(1).paragraphEnd(1)
                        .evidence("留十块钱的货，最迟下周五回话").build()))
                .build());
        s4.setFactChanges(List.of(new ChapterSummaryEntity.ArcFactChange(
                "留货约定", "AGREEMENT", "十块钱的货最迟下周五回话", "SET", "留十块钱的货，最迟下周五回话",
                2, "2-1", null, 1, 1)));

        List<ChapterSummaryEntity> all = List.of(repository.readChapterSummaries(dir).get(0), s2, s3, s4);
        repository.commitArc(dir, List.of(ch2, ch3, ch4), arcState(all), List.of(
                arcArchive(2, ch2, s2.getSummary()), arcArchive(3, ch3, s3.getSummary()),
                arcArchive(4, ch4, s4.getSummary())), repository.chapterWorkBasis(dir));

        assertFalse(Files.exists(journal(dir)));
        assertEquals(4, repository.readChapterNumbers(dir).size());
        assertEquals("林叔说：“留十块钱的货，最迟下周五回话。”\n\n阿青记下。", repository.readChapter(dir, 2).getContent());
        var saved = repository.readChapterSummaries(dir);
        assertEquals(4, saved.size());
        assertNull(saved.get(1).getArcReview());
        assertNull(saved.get(1).getStoryClock());
        assertNull(saved.get(2).getArcReview());
        assertEquals(2, saved.get(3).getArcReview().getStartChapter());
        assertEquals("留货约定", saved.get(3).getFactChanges().get(0).getKey());
        assertEquals("2-1", saved.get(3).getFactChanges().get(0).getFactId());
        assertEquals("清晨询价", repository.readChapterPlanItem(dir, 2).getTitle());
        assertEquals("旧模式蓝图", repository.readStageBlueprints(dir).get(0).getStageGoal());

        var map = cn.novel.yonren.domain.novel.service.armory.miniarc.DynamicBible.replayFactMap(saved, 5);
        assertEquals(1, map.size());
        assertEquals("留货约定", map.values().iterator().next().getKey());
    }

    @Test
    void arcCommitRecoversFromInterruptionsWithoutDuplicatesOrPrematureArcEndFacts() throws Exception {
        for (String point : List.of("second-chapter", "summaries", "consistency-after-summaries")) {
            Path dir = storyDir("20261223-story-010" + List.of("second-chapter", "summaries", "consistency-after-summaries").indexOf(point));
            repository.commitChapter(dir, chapter(1, "前章", "前章正文"), List.of(summary(1, "前章摘要")), null);
            var ch2 = chapter(2, "二", "第二章正文");
            var ch3 = chapter(3, "三", "第三章正文");
            var s1 = repository.readChapterSummaries(dir).get(0);
            var s2 = summary(2, "第二章摘要");
            var s3 = summary(3, "第三章摘要");
            s3.setArcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(2).brief("整幕回顾").build());
            s3.setFactChanges(List.of(new ChapterSummaryEntity.ArcFactChange(
                    "身份", "IDENTITY", "账房掌柜", "SET", "第三章正文", 3, "3-1", null, 1, 1)));
            List<ChapterSummaryEntity> all = List.of(s1, s2, s3);
            var state = arcState(all);
            var archives = List.of(arcArchive(2, ch2, "第二章摘要"), arcArchive(3, ch3, "第三章摘要"));
            String basis = repository.chapterWorkBasis(dir);

            StoryRepository failing = new StoryRepository() {
                @Override
                public void writeChapters(Path path, List<ChapterContentEntity> chapters) throws IOException {
                    if ("second-chapter".equals(point) && chapters.get(0).getChapterNo() == 3) {
                        throw new IOException("模拟第二章写入中断");
                    }
                    super.writeChapters(path, chapters);
                }
                @Override
                public void writeChapterSummaries(Path path, List<ChapterSummaryEntity> summaries) throws IOException {
                    if ("summaries".equals(point)) {
                        throw new IOException("模拟摘要写入中断");
                    }
                    super.writeChapterSummaries(path, summaries);
                }
                @Override
                public void writeConsistencyIndex(Path path, ConsistencyIndexEntity index) throws IOException {
                    if ("consistency-after-summaries".equals(point)) {
                        throw new IOException("模拟写状态后清日志前中断");
                    }
                    super.writeConsistencyIndex(path, index);
                }
            };
            assertThrows(IOException.class, () -> failing.commitArc(dir, List.of(ch2, ch3), state, archives, basis));
            assertTrue(Files.exists(journal(dir)));

            // 已保存的中间章（本章首章 ch2）绝不能挂上幕尾事实或 arcReview；
            // 若摘要已整体落盘（写状态后中断），对应整幕各章正文必须都已落盘。
            List<ChapterSummaryEntity> diskBeforeRecover = repository.readChapterSummaries(dir);
            if (diskBeforeRecover.size() >= 2) {
                assertNull(diskBeforeRecover.get(1).getArcReview());
                assertNull(diskBeforeRecover.get(1).getFactChanges());
            }
            boolean reviewOnDisk = diskBeforeRecover.stream().anyMatch(s -> s.getArcReview() != null);
            if (reviewOnDisk) {
                assertEquals(List.of(1, 2, 3), repository.readChapterNumbers(dir));
            }

            var reopened = new StoryRepository();
            reopened.recoverChapterCommit(dir);
            reopened.recoverChapterCommit(dir);
            assertFalse(Files.exists(journal(dir)));
            assertEquals(List.of(1, 2, 3), reopened.readChapterNumbers(dir));
            assertEquals("第二章正文", reopened.readChapter(dir, 2).getContent());
            assertEquals("第三章正文", reopened.readChapter(dir, 3).getContent());
            var recovered = reopened.readChapterSummaries(dir);
            assertEquals(3, recovered.size());
            assertEquals("整幕回顾", recovered.get(2).getArcReview().getBrief());
            assertEquals("3-1", recovered.get(2).getFactChanges().get(0).getFactId());
            assertEquals("第三章正文", reopened.readChapter(dir, 3).getContent());
        }
    }

    @Test
    void externalEditWithUnchangedLengthInvalidatesArcAndFinale() throws Exception {
        Path dir = storyDir("20261223-story-0229");
        var first = summary(1, "旧稿");
        repository.commitChapter(dir, chapter(1, "前章", "原正文"), List.of(first), null);
        String basis = repository.chapterWorkBasis(dir);
        Path file = dir.resolve("chapters/chapter-0001.txt");
        Files.writeString(file, Files.readString(file).replace("原正文", "新正文"));
        var second = chapter(2, "续章", "旧稿续写");
        var next = summary(2, "旧稿续写");
        next.setArcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(2).brief("幕回顾").build());
        assertNotEquals(basis, repository.chapterWorkBasis(dir));
        assertThrows(IllegalStateException.class, () -> repository.commitArc(dir, List.of(second),
                arcState(List.of(first, next)), List.of(arcArchive(2, second, next.getSummary())), basis));
        assertThrows(IllegalStateException.class, () -> repository.commitFinale(dir, basis, List.of(first)));
        assertEquals(List.of(1), repository.readChapterNumbers(dir));
        assertEquals("新正文", repository.readChapter(dir, 1).getContent());
    }

    @Test
    void arcCommitRefusesBasisDriftAndExternalEditDuringRecovery() throws Exception {
        Path dir = storyDir("20261223-story-0200");
        repository.commitChapter(dir, chapter(1, "前章", "原正文"), List.of(summary(1, "前章摘要")), null);
        String basis = repository.chapterWorkBasis(dir);
        repository.saveHumanEdit(dir, chapter(1, "前章", "作者手改原正文"), new IStoryRepository.PendingChapterEdit(1, false));

        var ch2 = chapter(2, "二", "第二章正文");
        var s2 = summary(2, "第二章摘要");
        s2.setArcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(2).brief("幕回顾").build());
        var failing = new StoryRepository() {
            @Override
            public void writeChapterSummaries(Path path, List<ChapterSummaryEntity> summaries) throws IOException {
                throw new IOException("中断");
            }
        };
        assertThrows(IllegalStateException.class, () -> repository.commitArc(dir,
                List.of(ch2), arcState(List.of(summary(1, "前章摘要"), s2)), List.of(), basis));
        assertEquals("作者手改原正文", repository.readChapter(dir, 1).getContent());
        assertEquals(List.of(1), repository.readChapterNumbers(dir));

        // 新依据下进入日志写入，随后外部改动第 2 章，恢复不得覆盖外部修改
        String freshBasis = repository.chapterWorkBasis(dir);
        var interrupted = new StoryRepository() {
            @Override
            public void writeChapterSummaries(Path path, List<ChapterSummaryEntity> summaries) throws IOException {
                throw new IOException("中断在摘要前");
            }
        };
        s2.setManuscriptHash(ChapterManuscript.of(ch2).hash());
        assertThrows(IOException.class, () -> interrupted.commitArc(dir,
                List.of(ch2), arcState(List.of(repository.readChapterSummaries(dir).get(0), s2)),
                List.of(arcArchive(2, ch2, "第二章摘要")), freshBasis));
        assertTrue(Files.exists(journal(dir)));
        repository.writeChapters(dir, List.of(chapter(2, "外部标题", "外部改稿内容")));

        var reopened = new StoryRepository();
        assertThrows(IllegalStateException.class, () -> reopened.recoverChapterCommit(dir));
        assertEquals("外部改稿内容", reopened.readChapter(dir, 2).getContent());
        assertTrue(Files.exists(journal(dir)));
    }

    @Test
    void cancellationUnderStoryLockLeavesNoJournalToReplay() throws Exception {
        Path dir = storyDir("20261224-story-0001");
        var chapter = chapter(1, "开端", "第一幕正文。");
        var summary = summary(1, "首幕回顾");
        summary.setArcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(1).brief("首幕回顾").build());
        assertThrows(java.util.concurrent.CancellationException.class, () -> repository.commitArc(
                dir, List.of(chapter), arcState(List.of(summary)), List.of(arcArchive(1, chapter, "首幕回顾")),
                null, () -> { throw new java.util.concurrent.CancellationException(); }));
        assertFalse(Files.exists(journal(dir)));
        repository.recoverChapterCommit(dir);
        assertTrue(repository.readChapterNumbers(dir).isEmpty());
    }

    @Test
    void rollbackToCheckpointDropsLaterArcReviewsProgressFactsAndArchives() throws Exception {
        Path dir = storyDir("20261224-story-0001");
        repository.writeStoryMeta(dir, new IStoryRepository.StoryMeta(0, "MINI_ARC"));

        var ch1 = chapter(1, "第一幕末", "主角拒绝了低价强买。\n\n只答应出租铺面。");
        var s1 = summary(1, "第一幕回顾");
        s1.setArcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(1).brief("第一幕回顾")
                .progress(List.of(ChapterSummaryEntity.ArcProgress.builder().outlineRef("卖铺")
                        .outcome("拒绝低价强买").chapterNo(1).evidence("拒绝了低价强买").build())).build());
        s1.setFactChanges(List.of(new ChapterSummaryEntity.ArcFactChange(
                "铺面", "OTHER", "只租不卖", "SET", "只答应出租铺面", 1, "1-1", null, 2, 2)));
        repository.commitArc(dir, List.of(ch1), arcState(List.of(s1)),
                List.of(arcArchive(1, ch1, "第一幕回顾")), null);
        String cp1 = repository.snapshotCheckpoint(dir, CheckpointType.MANUAL, "第一幕后");

        var ch2 = chapter(2, "第二幕末", "后来主角反悔把铺子卖了。");
        var s2 = summary(2, "第二幕回顾");
        s2.setArcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(2).brief("第二幕回顾").build());
        s2.setFactChanges(List.of(new ChapterSummaryEntity.ArcFactChange(
                "铺面", "OTHER", "已出售", "SET", "反悔把铺子卖了", 2, "2-1", null, 1, 1)));
        repository.commitArc(dir, List.of(ch2), arcState(List.of(s1, s2)),
                List.of(arcArchive(2, ch2, "第二幕回顾")), null);
        assertEquals(2, repository.readChapterNumbers(dir).size());
        assertTrue(cn.novel.yonren.domain.novel.service.armory.miniarc.DynamicBible.currentFacts(
                repository.readChapterSummaries(dir), 3, null).stream()
                .anyMatch(f -> "已出售".equals(f.getValue())));

        repository.restoreCheckpoint(dir, cp1);
        assertEquals(List.of(1), repository.readChapterNumbers(dir));
        var restored = repository.readChapterSummaries(dir);
        assertEquals(1, restored.size());
        assertEquals("第一幕回顾", restored.get(0).getArcReview().getBrief());
        assertEquals("只租不卖", restored.get(0).getFactChanges().get(0).getValue());
        assertNull(repository.readChapterPlanItem(dir, 2));
        assertEquals(1, cn.novel.yonren.domain.novel.service.armory.miniarc.DynamicBible.currentFacts(
                restored, 2, null).size());
        assertNoTmpResidue(dir);
    }
}
