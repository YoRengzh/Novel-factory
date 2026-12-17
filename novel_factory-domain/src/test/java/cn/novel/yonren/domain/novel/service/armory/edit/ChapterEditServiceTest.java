package cn.novel.yonren.domain.novel.service.armory.edit;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.ChapterReflowState;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.PendingChapterEdit;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity;
import cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterSummaryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ConsistencyIndexService;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowScheduleService;
import cn.novel.yonren.domain.novel.service.armory.memory.LedgerAdjudicateService;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowReplay;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChapterEditServiceTest {
    private static final String ID = "F1-1";
    private static final String SID = "S1-1";
    private static final String SEED = "门锁里的半把铜钥匙";
    private static final String PAYOFF = "铜钥匙开启了仓库的门";

    @TempDir
    Path storyDir;

    @Mock
    private IStoryRepository repository;
    @Mock
    private ChapterSummaryService chapterSummaryService;
    @Mock
    private ChapterMemoryService chapterMemoryService;
    @Mock
    private StoryMemoryService storyMemoryService;
    @Mock
    private LedgerAdjudicateService ledgerAdjudicateService;

    private ChapterEditService service;

    @BeforeEach
    void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);
        var config = new StoryProperties();
        config.setDefaults(new StoryVO.Defaults());
        config.setModule(new StoryVO.Module());
        config.setConstraints(new StoryVO.Constraints());
        service = new ChapterEditService(repository, chapterSummaryService, chapterMemoryService, storyMemoryService,
                config, new ConsistencyIndexService(), new ForeshadowScheduleService(), ledgerAdjudicateService);
        when(repository.chapterWorkBasis(storyDir)).thenReturn("basis");
        when(storyMemoryService.rebuildIndexForEdit(any(), eq(storyDir), anyList(), isNull())).thenReturn(true);
        when(chapterSummaryService.summarize(any(), any(), anyString(), anyInt(), nullable(String.class), anyList(), anyList()))
                .thenAnswer(inv -> ChapterSummaryEntity.builder().chapterNo(inv.getArgument(3)).summary("重建摘要").build());
        when(ledgerAdjudicateService.adjudicateForeshadows(any(), any(), any(ChapterManuscript.class), anyList(), anyList(), eq(true)))
                .thenAnswer(inv -> {
                    ChapterSummaryEntity summary = inv.getArgument(1);
                    ChapterManuscript manuscript = inv.getArgument(2);
                    summary.setForeshadowResult(result(manuscript, List.of(), List.of()));
                    return LedgerAdjudicateService.ForeshadowAdjudicationResult.EMPTY;
                });
    }

    @Test
    void reflow_sameManuscriptKeepsVersionedResultsWithoutAdjudication() throws Exception {
        var first = manuscript(1, SEED);
        var last = manuscript(2, PAYOFF);
        var decision = new ForeshadowChapterResult.Decision(PAYOFF, ID, null, 1, SEED,
                ForeshadowChapterResult.Status.CONFIRMED, ForeshadowChapterResult.Source.LOCAL, PAYOFF, "已核验");
        var oldResult = result(last, List.of(), List.of(decision));
        var original = summary(last);
        original.setForeshadowResult(oldResult);
        original.setForeshadowingResolved(List.of(ID));
        stubStory(List.of(first, last), List.of(planting(first), original), new PendingChapterEdit(2, false));
        when(repository.readForeshadowSchedule(storyDir)).thenReturn(List.of(paid()));

        var reflow = service.reflow(storyDir, 2, PAYOFF);

        assertTrue(reflow.summaryUpdated());
        assertNull(reflow.warning());
        verifyNoInteractions(ledgerAdjudicateService);
        var state = committed();
        assertEquals(oldResult, state.summaries().get(1).getForeshadowResult());
        assertEquals(List.of(ID), state.summaries().get(1).getForeshadowingResolved());
        assertNull(state.schedules(), "同稿回流不重写已持久化的排期");
        verify(repository).completeChapterReflow(storyDir, "basis", new PendingChapterEdit(2, true));
    }

    @Test
    void reflow_restoresDeclaredMechanismFromBibleBeforeResummarizing() throws Exception {
        var doc = manuscript(1, "她借回声之钥听见了门外的脚步，放下本就要推开的门闩。");
        stubStory(List.of(doc), List.of(summary(doc)), new PendingChapterEdit(1, false));
        when(repository.readStoryBible(storyDir)).thenReturn("""
                存在金手指: true
                金手指名称: 回声之钥
                这里是机制的补充说明。
                金手指使用间隔: 6
                """);

        assertTrue(service.reflow(storyDir, 1, doc.content()).summaryUpdated());

        var story = ArgumentCaptor.forClass(StoryVO.class);
        verify(chapterSummaryService).summarize(story.capture(), any(), eq(doc.content()), eq(1),
                nullable(String.class), anyList(), anyList());
        var features = story.getValue().getFeatures();
        assertNotNull(features);
        assertEquals(Boolean.TRUE, features.getHasCheatMechanism());
        assertEquals("回声之钥", features.getCheatMechanismName());
        assertEquals(6, features.getCheatUsageInterval());
    }

    @Test
    void reflow_legacySameManuscriptUsesPersistedPaidWithoutUpgradingChapterDecision() throws Exception {
        var first = manuscript(1, SEED);
        var last = manuscript(2, PAYOFF);
        var original = summary(last);
        stubStory(List.of(first, last), List.of(planting(first), original), new PendingChapterEdit(2, false));
        when(repository.readForeshadowSchedule(storyDir)).thenReturn(List.of(paid()));

        assertTrue(service.reflow(storyDir, 2, PAYOFF).summaryUpdated());

        verifyNoInteractions(ledgerAdjudicateService);
        var state = committed();
        assertNull(state.summaries().get(1).getForeshadowResult());
        assertNull(state.summaries().get(1).getForeshadowingResolved());
        assertEquals(ForeshadowReplay.State.DONE, ForeshadowReplay.replay(state.summaries()).find(ID, 1, SEED).state());
        assertNull(state.schedules());
    }

    @Test
    void reflow_deletedPlantInvalidatesUnchangedSuccessorAndStageClosure() throws Exception {
        var oldFirst = manuscript(1, SEED);
        var edited = manuscript(1, "他走进庭院");
        var last = manuscript(2, PAYOFF);
        var decision = new ForeshadowChapterResult.Decision(PAYOFF, ID, null, 1, SEED,
                ForeshadowChapterResult.Status.CONFIRMED, ForeshadowChapterResult.Source.MODEL, PAYOFF, null);
        var oldLast = summary(last);
        oldLast.setForeshadowResult(result(last, List.of(), List.of(decision)));
        oldLast.setForeshadowingResolved(List.of(ID));
        var oldStage = ForeshadowSettlementEntity.builder().stageNo(1).stageEndChapter(2).decisions(List.of(
                ForeshadowSettlementEntity.SettlementDecision.builder().decision(ForeshadowSettlementEntity.DECISION_DONE)
                        .foreshadowId(ID).content(SEED).chapterNo(1).actualPayoffChapter(2).build())).build();
        stubStory(List.of(edited, last), List.of(planting(oldFirst), oldLast), new PendingChapterEdit(1, false));
        var paid = paid();
        when(repository.readForeshadowSchedule(storyDir)).thenReturn(List.of(paid));
        when(repository.readForeshadowSettlements(storyDir)).thenReturn(List.of(oldStage));

        assertTrue(service.reflow(storyDir, 1, edited.content()).summaryUpdated());

        verify(ledgerAdjudicateService).adjudicateForeshadows(any(), any(), eq(edited), anyList(), anyList(), eq(true));
        verifyNoMoreInteractions(ledgerAdjudicateService);
        var state = committed();
        assertEquals(ForeshadowChapterResult.Status.UNVERIFIED, state.summaries().get(1).getForeshadowResult().resolutions().get(0).status());
        assertTrue(state.summaries().get(1).getForeshadowingResolved().isEmpty());
        assertTrue(state.settlements().get(0).getDecisions().isEmpty());
        var item = state.schedules().get(0).getItems().get(0);
        assertEquals(ForeshadowScheduleEntity.STATUS_PLANNED, item.getStatus());
        assertNull(item.getForeshadowId());
        assertNull(item.getActualPayoffChapter());
        assertEquals(ForeshadowScheduleEntity.STATUS_PAID, paid.getItems().get(0).getStatus(), "正式输入只读");
    }

    @Test
    void reflow_editPayoffReopensScheduleAndDoesNotReplayOldDone() throws Exception {
        var first = manuscript(1, SEED);
        var oldLast = manuscript(2, PAYOFF);
        var edited = manuscript(2, "众人徒劳地检查门锁");
        var done = ForeshadowSettlementEntity.SettlementDecision.builder().decision(ForeshadowSettlementEntity.DECISION_DONE)
                .foreshadowId(ID).content(SEED).chapterNo(1).actualPayoffChapter(2).build();
        stubStory(List.of(first, edited), List.of(planting(first), summary(oldLast)), new PendingChapterEdit(2, false));
        when(repository.readForeshadowSchedule(storyDir)).thenReturn(List.of(paid()));
        when(repository.readForeshadowSettlements(storyDir)).thenReturn(List.of(ForeshadowSettlementEntity.builder()
                .stageNo(1).stageEndChapter(2).decisions(List.of(done)).build()));

        assertTrue(service.reflow(storyDir, 2, edited.content()).summaryUpdated());

        var state = committed();
        assertTrue(state.settlements().get(0).getDecisions().isEmpty());
        assertTrue(ForeshadowReplay.replay(state.summaries()).find(ID, 1, SEED).open());
        var item = state.schedules().get(0).getItems().get(0);
        assertEquals(ForeshadowScheduleEntity.STATUS_PLANTED, item.getStatus());
        assertEquals(ID, item.getForeshadowId());
        assertNull(item.getActualPayoffChapter());
    }

    @Test
    void reflow_retainsMultipleSettlementRecordsOnSameStageEndChapter() throws Exception {
        var c1 = manuscript(1, "第1章原文：书签夹在卷宗里。");
        var c2 = manuscript(2, "第2章原文：后巷交割了铜锁。");
        var c3Old = manuscript(3, "第3章旧原文：旧结算章节。");
        var c3Edited = manuscript(3, "第3章修改后：普通收尾。");
        var seed1 = new ChapterSummaryEntity.SeedEntry(SEED, "书签夹在卷宗里。", 3);
        seed1.setForeshadowId(ID);
        var seed2 = new ChapterSummaryEntity.SeedEntry("铜锁暗记", "后巷交割了铜锁。", 3);
        seed2.setForeshadowId("F2-1");
        var s1 = summary(c1);
        s1.setForeshadowingNew(List.of(SEED, "铜锁暗记"));
        s1.setForeshadowSeeds(List.of(seed1, seed2));
        var s2 = summary(c2);
        var s3 = summary(c3Old);

        var sched1 = ForeshadowScheduleEntity.ScheduleItem.builder().foreshadowId(ID).intent(SEED)
                .actualPlantChapter(1).status(ForeshadowScheduleEntity.STATUS_PLANTED).build();
        var sched2 = ForeshadowScheduleEntity.ScheduleItem.builder().foreshadowId("F2-1").intent("铜锁暗记")
                .actualPlantChapter(1).status(ForeshadowScheduleEntity.STATUS_PLANTED).build();
        when(repository.readForeshadowSchedule(storyDir)).thenReturn(List.of(
                ForeshadowScheduleEntity.builder().items(List.of(sched1, sched2)).build()));

        var d1Void = ForeshadowSettlementEntity.SettlementDecision.builder().decision(ForeshadowSettlementEntity.DECISION_VOID)
                .foreshadowId(ID).chapterNo(1).content(SEED).build();
        var d2Done = ForeshadowSettlementEntity.SettlementDecision.builder().decision(ForeshadowSettlementEntity.DECISION_DONE)
                .foreshadowId("F2-1").chapterNo(1).content("铜锁暗记").actualPayoffChapter(2).build();
        var d3Stale = ForeshadowSettlementEntity.SettlementDecision.builder().decision(ForeshadowSettlementEntity.DECISION_DONE)
                .foreshadowId("F3-1").chapterNo(1).content("失效线").actualPayoffChapter(3).build();
        when(repository.readForeshadowSettlements(storyDir)).thenReturn(List.of(
                ForeshadowSettlementEntity.builder().stageNo(1).stageEndChapter(3).decisions(List.of(d1Void)).build(),
                ForeshadowSettlementEntity.builder().stageNo(2).stageEndChapter(3).decisions(List.of(d2Done, d3Stale)).build()));
        stubStory(List.of(c1, c2, c3Edited), List.of(s1, s2, s3), new PendingChapterEdit(3, false));
        when(chapterSummaryService.summarize(any(), any(), eq(c3Edited.content()), eq(3), nullable(String.class), anyList(), anyList()))
                .thenReturn(summary(c3Edited));

        assertTrue(service.reflow(storyDir, 3, c3Edited.content()).summaryUpdated());

        var state = committed();
        assertNotNull(state.settlements());
        assertEquals(2, state.settlements().size(), "同章两份结算都必须保留而非被后一份覆盖");
        var proj = ForeshadowReplay.replay(state.summaries(), state.settlements());
        assertEquals(ForeshadowReplay.State.VOID, proj.find(ID, 1, SEED).state());
        assertEquals(ForeshadowReplay.State.DONE, proj.find("F2-1", 2, "铜锁暗记").state());
        assertEquals(1, state.settlements().get(1).getDecisions().size(), "仅失效条目 d3Stale 应被剔除");
    }

    @Test
    void reflow_partialDoesNotPublishOrClearPending() throws Exception {
        var doc = manuscript(1, "很短的人工稿");
        stubStory(List.of(doc), List.of(summary(doc)), new PendingChapterEdit(1, false));
        when(chapterSummaryService.summarize(any(), any(), eq(doc.content()), eq(1), nullable(String.class), anyList(), anyList()))
                .thenReturn(ChapterSummaryEntity.builder().chapterNo(1).summary("残缺").partial(true).build());

        var reflow = service.reflow(storyDir, 1, doc.content());

        assertFalse(reflow.summaryUpdated());
        assertTrue(reflow.partial());
        assertTrue(reflow.warning().contains("原记忆未覆盖"));
        verify(repository, never()).commitChapterReflow(any(), any(), any(), any());
        verify(repository, never()).completeChapterReflow(any(), any(), any());
    }

    @Test
    void reflow_preparesMinimalPlanForShortBodyAndKeepsPendingOnIndexFailure() throws Exception {
        var doc = manuscript(1, "短正文");
        stubStory(List.of(doc), List.of(summary(doc)), new PendingChapterEdit(1, false));
        when(storyMemoryService.rebuildIndexForEdit(any(), eq(storyDir), anyList(), isNull())).thenReturn(false);

        var reflow = service.reflow(storyDir, 1, doc.content());

        assertTrue(reflow.summaryUpdated());
        assertTrue(reflow.warning().contains("向量对账未完成"));
        assertTrue(committed().pending().summariesReady());
        ArgumentCaptor<ChapterPlanItemEntity> plan = ArgumentCaptor.forClass(ChapterPlanItemEntity.class);
        verify(chapterSummaryService).summarize(any(), plan.capture(), eq(doc.content()), eq(1), nullable(String.class), anyList(), anyList());
        assertEquals(1, plan.getValue().getChapterNo());
        verify(repository, never()).completeChapterReflow(any(), any(), any());
    }

    @Test
    void pendingWithPublishedSummariesRetriesOnlyIndex() throws Exception {
        var doc = manuscript(1, "当前正文");
        var list = List.of(summary(doc));
        var ready = new PendingChapterEdit(1, true);
        stubStory(List.of(doc), list, ready);
        var storyVO = new StoryVO();
        storyVO.setModule(new StoryVO.Module());

        service.reflowPending(storyDir, ready, list, storyVO, null);

        verify(storyMemoryService).rebuildIndexForEdit(storyVO.getModule(), storyDir, list, null);
        verify(repository).completeChapterReflow(storyDir, "basis", ready);
        verifyNoInteractions(chapterSummaryService, ledgerAdjudicateService);
        verify(repository, never()).commitChapterReflow(any(), any(), any(), any());
    }

    @Test
    void reflow_outOfBoundsBlankAndStaleRequestDoNotRunModel() throws Exception {
        var doc = manuscript(1, "落盘正文");
        stubStory(List.of(doc), List.of(summary(doc)), null);

        assertTrue(service.reflow(storyDir, 2, "越界").warning().contains("越界"));
        assertTrue(service.reflow(storyDir, 1, " ").warning().contains("为空"));
        assertTrue(service.reflow(storyDir, 1, "不是落盘的稿").warning().contains("版本已变化"));

        verifyNoInteractions(chapterSummaryService, ledgerAdjudicateService);
    }

    @Test
    void reflow_refreshesStyleStatBoundaryWindowWithEditedContent() throws Exception {
        var oldDoc = manuscript(1, "晨光透过糊着旧报纸的木格窗棂，煤球炉刚生起火，空气里浮动着硫磺味。\n\n正文推进。\n\n旧尾段。");
        var editedDoc = manuscript(1, "“爸，这单子你到底签不签？”陆瑾瑜盯着父亲手里那张纸。\n\n正文推进。\n\n新尾段决定今晚查清。");
        var oldSummary = summary(oldDoc);
        var styleStat = cn.novel.yonren.domain.novel.model.entity.StyleStatEntity.builder()
                .boundaryWindow(new java.util.ArrayList<>(List.of(
                        cn.novel.yonren.domain.novel.model.entity.StyleStatEntity.BoundaryEntry.builder()
                                .chapterNo(1)
                                .manuscriptHash(oldDoc.hash())
                                .opening("晨光透过糊着旧报纸的木格窗棂")
                                .closing("旧尾段。")
                                .build())))
                .build();
        when(repository.readStyleStat(storyDir)).thenReturn(styleStat);
        stubStory(List.of(editedDoc), List.of(oldSummary), null);
        when(chapterSummaryService.summarize(any(), any(), any(), eq(1), any(), any(), any()))
                .thenReturn(ChapterSummaryEntity.builder().chapterNo(1).summary("新摘要").build());
        when(storyMemoryService.rebuildIndexForEdit(any(), eq(storyDir), anyList(), any())).thenReturn(true);

        var result = service.reflow(storyDir, 1, editedDoc.content());

        assertTrue(result.summaryUpdated());
        var statCaptor = ArgumentCaptor.forClass(cn.novel.yonren.domain.novel.model.entity.StyleStatEntity.class);
        verify(repository).writeStyleStat(eq(storyDir), statCaptor.capture());
        var saved = statCaptor.getValue();
        assertEquals(1, saved.getBoundaryWindow().size());
        assertEquals(editedDoc.hash(), saved.getBoundaryWindow().get(0).getManuscriptHash());
        assertTrue(saved.getBoundaryWindow().get(0).getOpening().contains("“爸，这单子你到底签不签？”"));
        assertFalse(saved.getRecentOpenings().get(0).contains("煤球炉"));
    }

    private void stubStory(List<ChapterManuscript> bodies, List<ChapterSummaryEntity> summaries, PendingChapterEdit pending) throws Exception {
        when(repository.readChapterSummaries(storyDir)).thenReturn(summaries);
        when(repository.readPendingChapterEdit(storyDir)).thenReturn(pending);
        for (var body : bodies) when(repository.readChapter(storyDir, body.chapterNo())).thenReturn(body.toChapter());
    }

    private ChapterReflowState committed() throws Exception {
        var commit = ArgumentCaptor.forClass(ChapterReflowState.class);
        verify(repository).commitChapterReflow(eq(storyDir), eq("basis"), any(), commit.capture());
        return commit.getValue();
    }

    private static ChapterManuscript manuscript(int no, String text) { return new ChapterManuscript(no, "第" + no + "个标题", text); }

    private static ChapterSummaryEntity summary(ChapterManuscript doc) {
        return ChapterSummaryEntity.builder().chapterNo(doc.chapterNo()).title(doc.title()).summary("旧摘要")
                .manuscriptHash(doc.hash()).build();
    }

    private static ChapterSummaryEntity planting(ChapterManuscript doc) {
        var summary = summary(doc);
        summary.setForeshadowingNew(List.of(SEED));
        summary.setForeshadowSequence(1L);
        var seed = new ChapterSummaryEntity.SeedEntry();
        seed.setForeshadowId(ID);
        seed.setContent(SEED);
        seed.setExcerpt(doc.content());
        seed.setResolvable(true);
        seed.setScheduleId(SID);
        seed.setScheduledPayoffChapter(2);
        summary.setForeshadowSeeds(List.of(seed));
        return summary;
    }

    private static ForeshadowChapterResult result(ChapterManuscript doc,
                                                  List<ForeshadowChapterResult.Decision> plantings,
                                                  List<ForeshadowChapterResult.Decision> resolutions) {
        return new ForeshadowChapterResult(ForeshadowChapterResult.CURRENT_VERSION, doc.hash(), plantings, resolutions);
    }

    private static ForeshadowScheduleEntity paid() {
        return ForeshadowScheduleEntity.builder().stageNo(1).startChapter(1).endChapter(2).items(List.of(
                ForeshadowScheduleEntity.ScheduleItem.builder().scheduleId(SID).foreshadowId(ID).intent(SEED)
                        .plantChapter(1).payoffChapter(2).actualPlantChapter(1).actualPayoffChapter(2)
                        .status(ForeshadowScheduleEntity.STATUS_PAID).build())).build();
    }

    @Test
    void reflow_bindsCharacterEffectsAndBeatFieldObservationsConsistently() throws Exception {
        var doc = manuscript(1, "沈砚决定先查清库房旧账。");
        var old = summary(doc);
        old.setManuscriptHash("stale-hash");
        stubStory(List.of(doc), List.of(old), new PendingChapterEdit(1, false));

        var effect = new cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect(
                "沈砚",
                cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.Kind.DECISION,
                "查库房旧账",
                cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.State.ESTABLISHED,
                "先查清库房旧账",
                "沈砚决定先查清库房旧账。",
                "正文明确描写",
                null);
        var unverifiedBeat = new ChapterSummaryEntity.CharacterBeat(
                "周贵", null, "捏造的决定", null, null, null, "旧引文");
        unverifiedBeat.setSchemaVersion(cn.novel.yonren.domain.novel.service.armory.memory.CharacterBeatEvidencePolicy.SCHEMA_VERSION);
        when(chapterSummaryService.summarize(any(), any(), eq(doc.content()), eq(1),
                nullable(String.class), anyList(), anyList()))
                .thenReturn(ChapterSummaryEntity.builder()
                        .chapterNo(1).summary("沈砚决定先查清库房旧账。")
                        .characterEffects(List.of(effect))
                        .characterBeats(List.of(unverifiedBeat))
                        .build());

        var reflow = service.reflow(storyDir, 1, doc.content());

        assertTrue(reflow.summaryUpdated());
        var saved = committed().summaries().get(0);
        assertEquals(1, saved.getCharacterEffects().size());
        assertEquals(doc.hash(), saved.getCharacterEffects().get(0).manuscriptHash());
        assertNotNull(saved.getCharacterBeats().get(0).getPendingFields(),
                "编辑回流必须与正常生成共用 CharacterEvidenceBinder，对无字段级证据的 beat 隔离至 pendingFields");
        assertNull(saved.getCharacterBeats().get(0).getDecision());
    }

    @Test
    void reflow_rebuildsNarrativeFrameInApplyModeWithoutMutatingBlueprints() throws Exception {
        var config = new StoryProperties();
        config.setDefaults(new StoryVO.Defaults());
        config.setModule(new StoryVO.Module());
        config.setConstraints(new StoryVO.Constraints());
        config.getNarrative().setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        var applyService = new ChapterEditService(repository, chapterSummaryService, chapterMemoryService,
                storyMemoryService, config, new ConsistencyIndexService(),
                new ForeshadowScheduleService(), ledgerAdjudicateService);

        var doc1 = manuscript(1, "林默在早章修改了抉择。");
        var staleSummary = summary(doc1);
        staleSummary.setManuscriptHash("old-hash");
        stubStory(List.of(doc1), List.of(staleSummary), new PendingChapterEdit(1, false));

        var reflow = applyService.reflow(storyDir, 1, doc1.content());

        assertTrue(reflow.summaryUpdated());
        var saved = committed().summaries().get(0);
        assertNotNull(saved.getNarrativeFrame(), "APPLY 模式下编辑回流应重签 narrativeFrame");
        assertEquals(doc1.hash(), saved.getNarrativeFrame().manuscriptHash());
        assertEquals(1, saved.getNarrativeFrame().chapterNo());
        verify(repository, never()).writeStageBlueprints(any(), anyList());
        verify(repository, never()).writeVolumes(any(), anyList());
    }

    @Test
    void reflow_preservesUnchangedSuffixChapterEventsAndRechainsHashChain() throws Exception {
        var config = new StoryProperties();
        config.setDefaults(new StoryVO.Defaults());
        config.setModule(new StoryVO.Module());
        config.setConstraints(new StoryVO.Constraints());
        config.getNarrative().setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        var applyService = new ChapterEditService(repository, chapterSummaryService, chapterMemoryService,
                storyMemoryService, config, new ConsistencyIndexService(),
                new ForeshadowScheduleService(), ledgerAdjudicateService);

        var doc1New = manuscript(1, "林默在第1章改写了立场。");
        var doc2Same = manuscript(2, "第2章林默立下公开承诺。");

        var oldSum1 = summary(doc1New);
        oldSum1.setManuscriptHash("old-ch1-hash");
        var oldSum2 = summary(doc2Same);
        // 第 2 章原本在旧分支下已经记录了事件定义、OPEN 变更和旧的阶段裁决
        var def2 = new cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent(
                "evt-0001", "MAIN", List.of("林默"), "是否兑现承诺", "信任",
                List.of("RESOLVED"), cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent.Origin.CHARACTER_CHOICE,
                List.of(), List.of());
        var chg2 = new cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange(
                "old-chg", "evt-0001",
                cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange.Kind.OPEN,
                null, 2,
                List.of(new cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef(
                        2, doc2Same.hash(),
                        cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef.SourceType.MANUSCRIPT,
                        "ch2", 0, 8, "第2章林默立下", "EXPLICIT_NARRATION", null)),
                null, null, null, null, null, null, null);
        var oldDec2 = new cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision(
                cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision.Scope.STAGE,
                "stage-1", 1, 2, doc2Same.hash(),
                cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision.Verdict.ADVANCE,
                "DEFAULT", List.of(), List.of(), List.of(), "OLD", 3, "dk", true);
        oldSum2.setNarrativeFrame(new cn.novel.yonren.domain.novel.model.valobj.narrative.NarrativeFrame(
                1, 2, doc2Same.hash(), "old-frame1-hash", "old-frame2-hash", null, "narrative-v1",
                List.of(def2), List.of(chg2), List.of(oldDec2), "ADVANCE"));

        oldSum2.setNarrativeFrame(cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeHashSupport
                .withComputedFrameHash(oldSum2.getNarrativeFrame()));
        stubStory(List.of(doc1New, doc2Same), List.of(oldSum1, oldSum2), new PendingChapterEdit(1, false));

        var reflow = applyService.reflow(storyDir, 1, doc1New.content());

        assertTrue(reflow.summaryUpdated());
        var savedSummaries = committed().summaries();
        var frame1 = savedSummaries.get(0).getNarrativeFrame();
        var frame2 = savedSummaries.get(1).getNarrativeFrame();
        assertNotNull(frame1);
        assertNotNull(frame2);
        assertEquals(frame1.frameHash(), frame2.previousHash(), "未改稿第2章应衔接第1章的新帧哈希");
        assertEquals(1, frame2.newDefinitions().size(), "应保留第2章原本的 newDefinitions");
        assertEquals(1, frame2.changes().size(), "应保留第2章原本的 event changes");
        assertTrue(frame2.stageDecisions().isEmpty(), "应清空可能因早章修改而失效的旧 stageDecisions");

        var replayed = cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay.through(savedSummaries, 2);
        assertFalse(replayed.hasPendingVerifications(), "回流重签后的整条帧链应无任何断链或哈希冲突");
        assertEquals(List.of("evt-0001"), replayed.openEventIds());
    }

    @Test
    void reflow_backfillsPausedChapterInApplyMode() throws Exception {
        var doc1 = manuscript(1, "林默在第1章定下计划。");
        var doc2 = manuscript(2, "林默决定查清旧账。");

        var sum1 = summary(doc1);
        var f1 = cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeFrameBuilder.build(
                cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay.through(List.of(), 0),
                sum1, doc1, List.of(), List.of(), List.of(), "narrative-v1");
        sum1.setNarrativeFrame(f1);

        var sum2Paused = summary(doc2);
        sum2Paused.setNarrativeFrame(cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeFrameBuilder
                .paused(f1.frameHash(), doc2, "narrative-v1"));

        var applyConfig = new StoryProperties();
        applyConfig.setDefaults(new StoryVO.Defaults());
        applyConfig.setModule(new StoryVO.Module());
        applyConfig.setConstraints(new StoryVO.Constraints());
        applyConfig.getNarrative().setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        var applyService = new ChapterEditService(repository, chapterSummaryService, chapterMemoryService,
                storyMemoryService, applyConfig, new ConsistencyIndexService(),
                new ForeshadowScheduleService(), ledgerAdjudicateService);

        stubStory(List.of(doc1, doc2), List.of(sum1, sum2Paused), new PendingChapterEdit(2, false));
        when(chapterSummaryService.summarize(any(), any(), eq(doc2.content()), eq(2),
                nullable(String.class), anyList(), anyList()))
                .thenReturn(ChapterSummaryEntity.builder().chapterNo(2).summary("查清旧账")
                        .eventCandidates(List.of(new cn.novel.yonren.domain.novel.model.valobj.narrative.EventCandidate(
                                null, cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange.Kind.OPEN,
                                "旧账是否造假", doc2.content(), "EXPLICIT_NARRATION", null,
                                null, null, null, null, null, null)))
                        .build());

        var applyReflow = applyService.reflow(storyDir, 2, doc2.content());
        assertTrue(applyReflow.summaryUpdated());
        var afterApply = committed().summaries();
        assertNotEquals("PAUSED", afterApply.get(1).getNarrativeFrame().nextDirective(),
                "APPLY 下回流暂停章应补提取并转为正式帧，而非继续保留空 PAUSED 帧");
        var applyView = cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay.through(afterApply, 2);
        assertFalse(applyView.hasHistoryCorruption());
        assertEquals(1, applyView.openEventIds().size(), "暂停章中的关键转折应通过正式回流补提取入账");
    }

    @Test
    void reflow_rehashesPausedChapterInOffModeWithoutBreakingChain() throws Exception {
        var doc1 = manuscript(1, "林默在第1章定下计划。");
        var doc2Old = manuscript(2, "林默决定查清旧账。");
        var doc2Edited = manuscript(2, "林默决定今晚就查清旧账。");

        var sum1 = summary(doc1);
        var f1 = cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeFrameBuilder.build(
                cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay.through(List.of(), 0),
                sum1, doc1, List.of(), List.of(), List.of(), "narrative-v1");
        sum1.setNarrativeFrame(f1);

        var sum2Paused = summary(doc2Old);
        sum2Paused.setNarrativeFrame(cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeFrameBuilder
                .paused(f1.frameHash(), doc2Old, "narrative-v1"));

        var offConfig = new StoryProperties();
        offConfig.setDefaults(new StoryVO.Defaults());
        offConfig.setModule(new StoryVO.Module());
        offConfig.setConstraints(new StoryVO.Constraints());
        offConfig.getNarrative().setMode(StoryProperties.NarrativeProperties.Mode.OFF);
        var offService = new ChapterEditService(repository, chapterSummaryService, chapterMemoryService,
                storyMemoryService, offConfig, new ConsistencyIndexService(),
                new ForeshadowScheduleService(), ledgerAdjudicateService);

        stubStory(List.of(doc1, doc2Edited), List.of(sum1, sum2Paused), new PendingChapterEdit(2, false));
        when(chapterSummaryService.summarize(any(), any(), eq(doc2Edited.content()), eq(2),
                nullable(String.class), anyList(), anyList()))
                .thenReturn(ChapterSummaryEntity.builder().chapterNo(2).summary("编辑后的第2章").build());

        var offReflow = offService.reflow(storyDir, 2, doc2Edited.content());
        assertTrue(offReflow.summaryUpdated());
        var afterOff = committed().summaries();
        assertEquals("PAUSED", afterOff.get(1).getNarrativeFrame().nextDirective());
        assertEquals(doc2Edited.hash(), afterOff.get(1).getNarrativeFrame().manuscriptHash(),
                "OFF 下编辑暂停章必须用新稿哈希重签 PAUSED 帧");
        assertFalse(cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay
                .through(afterOff, 2).hasHistoryCorruption(), "重签后切回 APPLY 不得断链");
    }
}
