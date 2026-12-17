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
        when(finale.review(any(), any(), any(), any(), any())).thenAnswer(inv -> {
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
                Map.entry("foreshadowSettlementService", mock(ForeshadowSettlementService.class)),
                Map.entry("storyMemoryService", mock(StoryMemoryService.class)),
                Map.entry("qualityReviewService", mock(QualityReviewService.class)),
                Map.entry("ledgerAdjudicateService", mock(LedgerAdjudicateService.class)),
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

        verify(finale).review(any(), any(), any(), any(), any());
        assertEquals(committedTime, Files.getLastModifiedTime(chapterFile));
        var reopened = new StoryRepository();
        reopened.recoverChapterCommit(storyDir);
        assertEquals(List.of(1), reopened.readCommittedChapterNumbers(storyDir));
        assertEquals("渡船靠岸。", reopened.readChapterSummaries(storyDir).get(0).getSummary());
        var stages = reopened.readStageBlueprints(storyDir);
        assertEquals(List.of(rework), stages.get(0).getFinaleAudit().getReworkTasks());
        assertEquals(2, stages.get(1).getStartChapter());
        assertTrue(Files.readString(runDir.resolve(StorageKeys.CHAPTER_PLAN_FILE)).contains(rework));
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
        var worker = new ChapterWorker();
        ReflectionTestUtils.setField(worker, "storyRepository", repository);
        ReflectionTestUtils.setField(worker, "stageExitReviewService", new StageExitReviewService((module, call) -> """
                {"results":[{"conditionId":"B","verdict":"MET","chapterNo":2,"evidence":"订单正式取消。"}]}
                """));
        String[] prose = {"沈砚接下订单。","订单正式取消。依约须退回订金。"};
        for (int no = 1; no <= 2; no++) {
            var history = repository.readChapterSummaries(dir);
            var item = ChapterPlanItemEntity.builder().chapterNo(no).title("第" + no + "章").build();
            var chapter = chapter(no, item.getTitle(), prose[no - 1]);
            var ms = ChapterManuscript.of(chapter);
            var s = summaries.summarize(new StoryVO(), item, ms.content(), no, null, List.of(), history);
            s.setManuscriptHash(ms.hash());
            cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder.bind(s, ms, history, false);
            var all = new java.util.ArrayList<>(history);
            all.add(s);
            var ctx = DefaultArmoryFactory.DynamicContext.builder().stageBlueprints(List.of(source, next))
                    .chapterSummaries(all).storyDir(dir).maxChapterCount(4).build();
            source.setEvidenceRangeFingerprint(NarrativeEvidenceRange.fingerprint(1, 2, all));
            ReflectionTestUtils.invokeMethod(worker, "applyNarrativeDecisionAndFrame", config.getNarrative(),
                    new StoryVO.Module(), source, no, ms, s, all, List.of(chapter), ctx, null);
            var state = new ChapterCommitState(all, null, null, null, null, null, null, ctx.getStageBlueprints(), null);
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
                var result = new cn.novel.yonren.domain.novel.service.armory.narrative.EffectivePlanService()
                        .prepare(new cn.novel.yonren.domain.novel.service.armory.narrative.EffectivePlanService.PrepareRequest(
                                null, null, candidate, saved, target,
                                dir, null, config.getNarrative(), false, null, null));
                assertFalse(result.isBlocked(), result.blockReason());
                assertTrue(result.impactReport().unconsumedConsequences().get(0).contains("退回订金"));
            }
        }
    }

}
