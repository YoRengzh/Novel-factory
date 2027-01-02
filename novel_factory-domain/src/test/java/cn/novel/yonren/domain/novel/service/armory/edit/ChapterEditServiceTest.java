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
        config.getForeshadowAdjudicate().setEnabled(true);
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
    void reflow_miniArcRewritesChangedChapterByLightSummaryAndClockKeepsUnchanged() throws Exception {
        var first = manuscript(1, "林掌柜把信推到桌边：“下月初五前交货，逾期不收。”");
        var second = manuscript(2, "2002年5月9日，阿青清点了货箱。");
        var ch1 = summary(first);
        ch1.setArcStart(ChapterSummaryEntity.ArcStart.builder()
                .goal("完成交货").resultCriteria("货物交讫并结算").estimatedSpan(3)
                .bible(java.util.List.of(new ChapterSummaryEntity.BibleFact("约定-交货", "AGREEMENT", "下月初五前交货", 1, null, "MODEL")))
                .build());
        ch1.setFactChanges(java.util.List.of(
                new ChapterSummaryEntity.ArcFactChange("约定-交货", "AGREEMENT", "下月初五前交货", "SET", "下月初五前交货", 1)));
        var ch2 = summary(second);
        ch2.setValidChars(3000);
        ch2.setTimePointEvidence("2002年5月9日");
        ch2.setArcStart(ChapterSummaryEntity.ArcStart.builder().goal("结账")
                .bible(ch1.getArcStart().bibleOrEmpty()).build());
        ch2.setFactChanges(java.util.List.of(
                new ChapterSummaryEntity.ArcFactChange("存款", "ASSET", "1500", "SET", "花掉两千", 2)));
        stubStory(List.of(first, second), List.of(ch1, ch2), new PendingChapterEdit(1, false));
        when(repository.readStoryMeta(storyDir)).thenReturn(new IStoryRepository.StoryMeta(0, "MINI_ARC"));
        when(repository.readChapterPlanItem(storyDir, 1)).thenReturn(ChapterPlanItemEntity.builder()
                .chapterNo(1).title("第1章").continuity(cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.builder()
                        .startOffsetDays(0).spanDays(1).displayTime("2002年5月1日").build()).build());
        when(repository.readChapterPlanItem(storyDir, 2)).thenReturn(ChapterPlanItemEntity.builder()
                .chapterNo(2).title("第2章").continuity(cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.builder()
                        .startOffsetDays(1).spanDays(1).build()).build());

        var miniSummary = mock(cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.class);
        when(miniSummary.summarize(any(), any(), anyString(), eq(1), any(), any()))
                .thenAnswer(inv -> new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.ArcSummaryResult(
                        ChapterSummaryEntity.builder().chapterNo(1).summary("交货约定改为下月初十")
                                .factChanges(java.util.List.of(new ChapterSummaryEntity.ArcFactChange(
                                        "约定-交货", "AGREEMENT", "下月初十前交货", "SET", "改到下月初十", 1))).build(),
                        null, null, null, null));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "miniArcSummaryService", miniSummary);

        var updated = manuscript(1, "林掌柜把信推到桌边：“改到下月初十前交货，逾期不收。”");
        when(repository.readChapter(storyDir, 1)).thenReturn(updated.toChapter());
        when(repository.readChapter(storyDir, 2)).thenReturn(second.toChapter());
        var reflow = service.reflow(storyDir, 1, updated.content());

        assertTrue(reflow.summaryUpdated());
        var state = committed();
        assertEquals(2, state.summaries().size());
        var newCh1 = state.summaries().get(0);
        assertEquals("交货约定改为下月初十", newCh1.getSummary());
        assertEquals("下月初十前交货", newCh1.getFactChanges().get(0).getValue());
        assertNotNull(newCh1.getStoryClock());
        assertTrue(newCh1.getTimePoint().startsWith("2002年5月1日"), newCh1.getTimePoint());
        // 未改章节保留原事实变化，不被重新生成
        var newCh2 = state.summaries().get(1);
        assertEquals(ch2.getFactChanges(), newCh2.getFactChanges());
        assertEquals(3000, newCh2.getValidChars());
        assertTrue(newCh2.getTimePoint().startsWith("2002年5月9日"));
        verify(repository, never()).readForeshadowSchedule(storyDir);
        verify(repository, never()).readForeshadowSettlements(storyDir);
        assertEquals("下月初十前交货", newCh2.getArcStart().bibleOrEmpty().get(0).getValue());
        verify(chapterSummaryService, never()).summarizeWithDiagnostics(any(), any(), anyString(), anyInt(), any(), anyList(), any(), any());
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

    @Test
    void reflow_skipsForeshadowContextWhenAutoExtractDisabledAndRestoresWhenEnabled() throws Exception {
        var first = manuscript(1, SEED);
        var edited = manuscript(2, "林默核对了仓库账簿。");
        var old2 = summary(manuscript(2, "旧正文"));
        stubStory(List.of(first, edited), List.of(planting(first), old2), new PendingChapterEdit(2, false));

        // 默认关闭：跳过 foreshadowContext 查询并传空候选列表
        var offConfig = new StoryProperties();
        offConfig.setDefaults(new StoryVO.Defaults());
        offConfig.setModule(new StoryVO.Module());
        offConfig.setConstraints(new StoryVO.Constraints());
        var offService = new ChapterEditService(repository, chapterSummaryService, chapterMemoryService,
                storyMemoryService, offConfig, new ConsistencyIndexService(),
                new ForeshadowScheduleService(), ledgerAdjudicateService);
        assertTrue(offService.reflow(storyDir, 2, edited.content()).summaryUpdated());
        verify(chapterMemoryService, never()).foreshadowContext(anyList(), anyInt());
        verify(chapterSummaryService).summarize(any(), any(), eq(edited.content()), eq(2),
                nullable(String.class), eq(List.of()), anyList());

        // 显式开启：正常查询 foreshadowContext 并透传待回收伏笔列表
        var onConfig = new StoryProperties();
        onConfig.setDefaults(new StoryVO.Defaults());
        onConfig.setModule(new StoryVO.Module());
        onConfig.setConstraints(new StoryVO.Constraints());
        onConfig.getSummary().setAutoExtractForeshadow(true);
        var pending = new ChapterMemoryService.PendingForeshadow(1, SEED, first.content(), 4, ID);
        when(chapterMemoryService.foreshadowContext(anyList(), anyInt())).thenReturn(List.of(pending));
        var onService = new ChapterEditService(repository, chapterSummaryService, chapterMemoryService,
                storyMemoryService, onConfig, new ConsistencyIndexService(),
                new ForeshadowScheduleService(), ledgerAdjudicateService);
        assertTrue(onService.reflow(storyDir, 2, edited.content()).summaryUpdated());
        verify(chapterMemoryService).foreshadowContext(anyList(), anyInt());
        verify(chapterSummaryService).summarize(any(), any(), eq(edited.content()), eq(2),
                nullable(String.class), eq(List.of("[" + ID + "] " + SEED)), anyList());
    }

    @Test
    void miniArcEditedMiddleChapterKeepsItsVerifiedOutcome() throws Exception {
        var first = manuscript(1, "借走钥匙。");
        var old = manuscript(2, "他没有回来。");
        var edited = manuscript(2, "他已交还钥匙。");
        var start = summary(first);
        start.setArcStart(ChapterSummaryEntity.ArcStart.builder().goal("归还钥匙").build());
        stubStory(List.of(first, edited), List.of(start, summary(old)), new PendingChapterEdit(2, false));
        when(repository.readStoryMeta(storyDir)).thenReturn(new IStoryRepository.StoryMeta(0, "MINI_ARC"));
        var gateway = mock(cn.novel.yonren.domain.novel.adapter.llm.LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn(
                "{\"brief\":\"还了钥匙\",\"arcOutcome\":\"归还完成\",\"arcOutcomeEvidence\":\"已交还钥匙\"}");
        org.springframework.test.util.ReflectionTestUtils.setField(service, "miniArcSummaryService",
                new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService(gateway));

        assertTrue(service.reflow(storyDir, 2, edited.content()).summaryUpdated());
        var updated = committed().summaries().get(1);
        assertNull(updated.getArcStart());
        assertEquals("归还完成", updated.getArcOutcome());
        assertEquals("已交还钥匙", updated.getArcOutcomeEvidence());
    }

    @Test
    void miniArcPartialEditDoesNotReplaceCommittedMemory() throws Exception {
        var old = manuscript(1, "原稿。");
        var edited = manuscript(1, "修改后。");
        stubStory(List.of(edited), List.of(summary(old)), new PendingChapterEdit(1, false));
        when(repository.readStoryMeta(storyDir)).thenReturn(new IStoryRepository.StoryMeta(0, "MINI_ARC"));
        var mini = mock(cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.class);
        when(mini.summarize(any(), any(), anyString(), eq(1), any(), any())).thenReturn(
                new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.ArcSummaryResult(
                        ChapterSummaryEntity.builder().chapterNo(1).partial(true).build(), null, null, null, null));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "miniArcSummaryService", mini);

        assertTrue(service.reflow(storyDir, 1, edited.content()).partial());
        verify(repository, never()).commitChapterReflow(any(), any(), any(), any());
        verify(repository, never()).completeChapterReflow(any(), any(), any());
    }

    private static ChapterSummaryEntity newArcChapter(ChapterManuscript m, Integer arcStart, String brief,
                                                      List<ChapterSummaryEntity.ArcFactChange> changes,
                                                      cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock clock) {
        var s = summary(m);
        s.setSummary("第" + m.chapterNo() + "章旧概述");
        if (arcStart != null) {
            s.setArcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(arcStart).brief(brief)
                    .progress(List.of(ChapterSummaryEntity.ArcProgress.builder().outlineRef("旧纲").outcome("旧进展")
                            .chapterNo(arcStart).evidence("旧证据").build()))
                    .bibleUnitIds(List.of("U1")).bibleSourceHash("bh").build());
            s.setFactChanges(changes);
            s.setStoryClock(clock);
            s.setTimePoint(clock != null ? clock.getDisplayTime() : null);
            s.setTimePointScope("CURRENT");
        }
        return s;
    }

    @Test
    void reflow_editingMiddleOfNewArcRebuildsFromArcStartKeepsCutsAndRecomputesSuccessorArcs() throws Exception {
        var m1 = manuscript(1, "第1章前段原文，不涉及本次修改。");
        var m2 = manuscript(2, "旧第二段甲。\n旧第二段乙。");
        var edited = new ChapterManuscript(3, "作者自定第三章标题", "初夏，改后段甲：定金改成只留货。\n改后段乙：最迟下周五回话。");
        var m4 = manuscript(4, "旧第四段甲。\n旧第四段乙。");
        var m5 = manuscript(5, "旧第五段甲：顺着新条件备货。\n旧第五段乙。");
        var m6 = manuscript(6, "旧第六段甲。\n旧第六段乙。");
        List<ChapterManuscript> bodies = List.of(m1, m2, edited, m4, m5, m6);

        var c1 = summary(m1);
        var clockA = cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder()
                .elapsedDays(1).displayTime("2002年5月10日").build();
        var clockB = cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder()
                .elapsedDays(2).displayTime("2002年5月11日").build();
        var sA = newArcChapter(m4, 2, "旧A幕回顾", List.of(new ChapterSummaryEntity.ArcFactChange(
                "定金约定", "AGREEMENT", "已付定金", "SET", "已付定金", 3)), clockA);
        var sB = newArcChapter(m6, 5, "旧B幕回顾", List.of(), clockB);
        var oldCh3 = ChapterSummaryEntity.builder().chapterNo(3).title(m2.title()).summary("第3章旧概述")
                .manuscriptHash(m1.hash()).build(); // 与 edited 不同 hash，触发本幕重建
        List<ChapterSummaryEntity> summaries = List.of(c1, summary(m2), oldCh3, sA, summary(m5), sB);

        stubStory(List.of(m1, m2, edited, m4, m5, m6), summaries, new PendingChapterEdit(3, false));
        when(repository.readStoryMeta(storyDir)).thenReturn(new IStoryRepository.StoryMeta(0, "MINI_ARC"));
        when(repository.readStoryBible(storyDir)).thenReturn("");

        var summaryService = mock(cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.class);
        // summarizeArc 只按幕组调用；mapArtifacts 走真实纯函数映射
        var realMapper = new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService(mock(cn.novel.yonren.domain.novel.adapter.llm.LlmGateway.class));
        when(summaryService.mapArtifacts(any(), anyString(), anyList(), any(), any(), anyString()))
                .thenAnswer(inv -> realMapper.mapArtifacts(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2),
                        inv.getArgument(3), inv.getArgument(4), inv.getArgument(5)));

        org.mockito.stubbing.Answer<cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.ArcReviewResult> answer =
                inv -> {
                    int startChapter = inv.getArgument(2);
                    String raw = inv.getArgument(1);
                    var spans = cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSplitter.paragraphs(raw);
                    List<Integer> ends = inv.getArgument(7);
                    assertEquals(startChapter == 2 ? List.of(2, 4, 6) : List.of(2, 4), ends);
                    var cuts = ends.stream().map(end -> new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSplitter.CutItem(
                            end, "模型标题", "新概述" + end)).toList();
                    if (startChapter == 2) {
                        var out = new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.ArcReviewOutput();
                        cuts.get(1).setTimePoint("初夏");
                        cuts.get(1).setTimeParagraph(3);
                        out.setChapters(cuts);
                        // groupRaw 共 6 段：ch2(1-2)、ch3(3-4)、ch4(5-6)；取第 3 段即 ch3 第 1 段
                        String ev = "定金改成只留货";
                        var fact = new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.FactUpdateItem(
                                null, "留货方式", "AGREEMENT", "只留货不付定金", "SET", 3, 3, ev);
                        out.setFactUpdates(List.of(fact));
                        out.setResult("改后A幕结果：双方只留货未付款");
                        out.setNearSources(List.of(
                                new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.NearSourceItem(3, 4)));
                        out.setTimePoint("次日"); // 相对前锚，若前锚可解则算日期
                        out.setTimePointEvidence(spans.get(spans.size() - 1).text());
                        return new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.ArcReviewResult(
                                out, List.of());
                    }
                    String timeline = inv.getArgument(3);
                    assertTrue(timeline.contains("第3章 初夏"));
                    assertFalse(timeline.contains("2002年5月10日"), "改稿后不读取旧幕时钟");
                    var out2 = new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.ArcReviewOutput();
                    out2.setChapters(cuts);
                    out2.setFactUpdates(List.of(new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.FactUpdateItem(
                            null, "备货状态", "OTHER", "按只留货条件备货", "SET", 1, 1, "顺着新条件备货")));
                    out2.setTimePoint(null);
                    return new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.ArcReviewResult(out2, List.of());
                };
        when(summaryService.summarizeArc(any(), anyString(), anyInt(), any(), any(), anyList(), anyMap(), anyList(), anyList(), anyBoolean()))
                .thenAnswer(answer);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "miniArcSummaryService", summaryService);

        var result = service.reflow(storyDir, 3, edited.content());
        assertTrue(result.summaryUpdated(), "回流应成功：" + result.warning());
        var state = committed();
        assertEquals(6, state.summaries().size());
        assertSame(summaries.get(0), state.summaries().get(0), "幕首之前未受影响章节摘要原样复用");

        // 验证只调了 2 次整幕整理（第2章幕首起 + 后继第5章幕组），且没有按章调用旧轻量摘要
        verify(summaryService, times(2)).summarizeArc(any(), anyString(), anyInt(), any(), any(), anyList(), anyMap(), anyList(), anyList(), anyBoolean());
        verify(summaryService, never()).summarize(any(), any(), anyString(), anyInt(), any(), any());
        verify(repository, never()).readChapterPlanItem(any(), anyInt());

        // 章号、标题、正文版本、分章保持不变（每章摘要仍为该章实写概述而非幕回顾）
        for (int no = 2; no <= 6; no++) {
            var s = state.summaries().get(no - 1);
            ChapterSummaryEntity old = summaries.get(no - 1);
            ChapterManuscript m = bodies.get(no - 1);
            assertEquals(Integer.valueOf(no), s.getChapterNo());
            assertEquals(m.title(), s.getTitle(), "作者标题不变");
            assertEquals(m.hash(), s.getManuscriptHash(), "绑定正式落盘正文版本");
            assertTrue(s.getSummary().startsWith("新概述"));
            assertNull(s.getArcStart());
        }
        assertNull(state.summaries().get(1).getArcReview());
        assertNull(state.summaries().get(2).getArcReview());
        assertEquals("初夏", state.summaries().get(2).getTimePoint());
        assertEquals(1, state.summaries().get(2).getTimeParagraph());
        var endA = state.summaries().get(3);
        assertEquals(2, endA.getArcReview().getStartChapter());
        assertEquals("第2章：新概述2\n第3章：新概述4\n第4章：新概述6", endA.getArcReview().getBrief());
        assertEquals("改后A幕结果：双方只留货未付款", endA.getArcReview().getResult());
        assertEquals(1, endA.getArcReview().nearSourcesOrEmpty().size(), "编辑回流重算近期原文位置");
        var near = endA.getArcReview().nearSourcesOrEmpty().get(0);
        assertEquals(Integer.valueOf(3), near.getChapterNo());
        assertTrue(edited.content().contains(
                cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSplitter.paragraphs(edited.content())
                        .get(near.getParagraphStart() - 1).text()), "近期位置指向编辑后的新稿");
        assertEquals(List.of("U1"), endA.getArcReview().getBibleUnitIds());
        assertEquals(1, endA.getFactChanges().size());
        var fc = endA.getFactChanges().get(0);
        assertEquals(Integer.valueOf(3), fc.getChapterNo(), "事实来源章指向第3章");
        assertEquals(Integer.valueOf(1), fc.getParagraphStart(), "段号转为第3章本章内的第1段");
        assertTrue(edited.content().contains(fc.getEvidence()), "证据为新稿定稿逐字内容");
        assertEquals("PENDING", endA.getTimePointScope(), "只有相对次日且前锚不精确时不编造具体日期");

        var endB = state.summaries().get(5);
        assertEquals(5, endB.getArcReview().getStartChapter());
        assertEquals("第5章：新概述2\n第6章：新概述4", endB.getArcReview().getBrief());
        assertEquals("按只留货条件备货", endB.getFactChanges().get(0).getValue());
        verify(repository).completeChapterReflow(eq(storyDir), anyString(), eq(new PendingChapterEdit(3, true)));
    }

    @Test
    void reflow_mixedLegacySegmentBeforeNewArcUsesLegacyThenWholeArcAndFailureKeepsPending() throws Exception {
        var m1 = manuscript(1, "旧首章约定周五交货。");
        var edited1 = manuscript(1, "作者改为下周三前交货，附字据。");
        var m3 = manuscript(3, "新幕段落一。\n新幕段落二。");
        var m4 = manuscript(4, "新幕段落三。");
        var oldArcStart = ChapterSummaryEntity.ArcStart.builder().goal("旧幕").bible(List.of()).build();
        var s1 = summary(m1); s1.setArcStart(oldArcStart);
        var s2 = summary(new ChapterManuscript(2, "第2个标题", "旧第二章正文未改")); s2.setArcStart(oldArcStart);
        var s3 = summary(m3);
        var s4 = summary(m4);
        s4.setArcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(3).brief("旧幕回顾").build());
        List<ChapterSummaryEntity> summaries = List.of(s1, s2, s3, s4);
        stubStory(List.of(edited1, new ChapterManuscript(2, "第2个标题", "旧第二章正文未改"), m3, m4), summaries,
                new PendingChapterEdit(1, false));
        when(repository.readStoryMeta(storyDir)).thenReturn(new IStoryRepository.StoryMeta(0, "MINI_ARC"));
        when(repository.readStoryBible(storyDir)).thenReturn("");

        var miniSummary = mock(cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.class);
        when(miniSummary.summarize(any(), any(), anyString(), eq(1), any(), any())).thenReturn(
                new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.ArcSummaryResult(
                        ChapterSummaryEntity.builder().chapterNo(1).summary("改为下周三交货").build(),
                        null, null, null, null));
        var out = new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.ArcReviewOutput();
        out.setChapters(List.of(
                new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSplitter.CutItem(2, "甲", "新幕一二段"),
                new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSplitter.CutItem(3, "乙", "新幕三段")));
        when(miniSummary.summarizeArc(any(), anyString(), eq(3), any(), any(), anyList(), anyMap(), anyList(), anyList(), anyBoolean()))
                .thenReturn(new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.ArcReviewResult(out, List.of()));
        when(miniSummary.mapArtifacts(any(), anyString(), anyList(), any(), any(), any()))
                .thenReturn(new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.ArcDomainArtifacts(
                        null, null, new cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcClock.ArcTime(
                                cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder().elapsedDays(0).displayTime("2002年5月1日").build(),
                                "2002年5月1日", null, "CURRENT")));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "miniArcSummaryService", miniSummary);

        assertTrue(service.reflow(storyDir, 1, edited1.content()).summaryUpdated());
        var state = committed();
        assertEquals(4, state.summaries().size());
        assertEquals("改为下周三交货", state.summaries().get(0).getSummary());
        assertNotNull(state.summaries().get(1).getArcStart(), "旧段未改章保留旧格式信息");
        assertEquals("第3章：新幕一二段\n第4章：新幕三段", state.summaries().get(3).getArcReview().getBrief());
        assertEquals(3, state.summaries().get(3).getArcReview().getStartChapter());
        verify(miniSummary, times(1)).summarizeArc(any(), anyString(), eq(3), any(), any(), anyList(), anyMap(), anyList(), anyList(), anyBoolean());
    }

    @Test
    void reflow_newArcModelFailureKeepsCommittedSummariesAndPendingMark() throws Exception {
        var m1 = manuscript(1, "新幕第一段。\n新幕第二段。");
        var edited = manuscript(1, "人工改过的新幕第一段。\n新幕第二段。");
        var s1 = newArcChapter(m1, 1, "旧完整回顾", null,
                cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder().elapsedDays(0).displayTime("2002年5月1日").build());
        s1.setSummary("旧第一段完整摘要");
        stubStory(List.of(edited), List.of(s1), new PendingChapterEdit(1, false));
        when(repository.readStoryMeta(storyDir)).thenReturn(new IStoryRepository.StoryMeta(0, "MINI_ARC"));
        when(repository.readStoryBible(storyDir)).thenReturn("");

        var miniSummary = mock(cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.class);
        when(miniSummary.summarizeArc(any(), anyString(), eq(1), any(), any(), anyList(), anyMap(), anyList(), anyList(), anyBoolean()))
                .thenThrow(new RuntimeException("模拟整理服务连续失败"));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "miniArcSummaryService", miniSummary);

        var result = service.reflow(storyDir, 1, edited.content());
        assertFalse(result.summaryUpdated());
        assertFalse(result.partial());
        verify(repository, never()).commitChapterReflow(any(), any(), any(), any());
        verify(repository, never()).completeChapterReflow(any(), any(), any());
        assertEquals("旧第一段完整摘要", s1.getSummary(), "内存原摘要对象也不被污染");
    }
}
