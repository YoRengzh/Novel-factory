package cn.novel.yonren.domain.novel.service.armory.memory;

import static org.mockito.Mockito.doThrow;
import cn.novel.yonren.domain.novel.adapter.llm.EmbeddingGateway;
import cn.novel.yonren.domain.novel.adapter.repository.VectorStore;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.LedgerEntry;
import cn.novel.yonren.domain.novel.model.valobj.ScoredVectorPoint;
import cn.novel.yonren.domain.novel.model.valobj.StoredPoint;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.VectorPoint;
import cn.novel.yonren.domain.novel.config.StoryMemoryProperties;
import cn.novel.yonren.types.exception.AppException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 故事记忆层测试：索引点结构（chapter/ledger/bible 幂等）、检索门控（minScore / 字符预算 / 近章窗口去重）、
 * 检索失败语义（瞬时失败有界重试；重试耗尽或确定性失败则终止作业，不静默降级）
 */
@SuppressWarnings("unchecked")
class StoryMemoryServiceTest { /*MARKER-CHECK-1*/

    private EmbeddingGateway embeddingGateway;
    private VectorStore vectorStore;
    private ChapterMemoryService chapterMemoryService;
    private StoryMemoryProperties properties;
    private StoryMemoryService service;

    @BeforeEach
    void setUp() {
        embeddingGateway = mock(EmbeddingGateway.class);
        vectorStore = mock(VectorStore.class);
        when(vectorStore.collectionDimensions(anyString())).thenReturn((Integer) null);
        chapterMemoryService = mock(ChapterMemoryService.class);
        properties = new StoryMemoryProperties();
        service = spy(new StoryMemoryService(embeddingGateway, vectorStore, chapterMemoryService, properties));
        // 重试退避桩掉：断言重试次数而非真实等待 1s/2s
        doNothing().when(service).sleepBeforeRetry(anyLong());
        when(embeddingGateway.embed(any(), anyList())).thenAnswer(inv -> {
            List<String> texts = inv.getArgument(1);
            return texts.stream().map(t -> new float[8]).toList();
        });
        when(embeddingGateway.embedResolved(any(), anyList())).thenCallRealMethod();
    }

    // ==================== 回滚索引对账（自旧系统对齐） ====================

    private List<ChapterSummaryEntity> threeChapters() {
        return List.of(
                ChapterSummaryEntity.builder().chapterNo(1).title("一").summary("甲").build(),
                ChapterSummaryEntity.builder().chapterNo(2).title("二").summary("乙").build(),
                ChapterSummaryEntity.builder().chapterNo(3).title("三").summary("丙").build());
    }

    @Test
    void rebuildIndexForEdit_distinguishesUnconfiguredOrDisabledFromVectorFailure(@TempDir Path storyDir) {
        var unconfigured = new StoryVO.Module();
        unconfigured.setEmbeddingApi(new StoryVO.Module.EmbeddingApi());
        assertTrue(service.rebuildIndexForEdit(unconfigured, storyDir, threeChapters(), null));
        verify(vectorStore, never()).collectionDimensions(anyString());

        var configured = new StoryVO.Module();
        var api = new StoryVO.Module.EmbeddingApi();
        api.setModel("embedding-test");
        api.setApiKey("test-key");
        api.setBaseUrl("https://example.invalid");
        configured.setEmbeddingApi(api);
        when(vectorStore.collectionDimensions(anyString())).thenThrow(new IllegalStateException("向量库不可用"));
        assertFalse(service.rebuildIndexForEdit(configured, storyDir, threeChapters(), null));

        properties.setEnabled(false);
        assertTrue(service.rebuildIndexForEdit(configured, storyDir, threeChapters(), null));
    }

    @Test
    void rebuildIndex_writesWholeStoryOnce_whenCollectionEmpty(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：测试\n世界观：架空");
        when(chapterMemoryService.buildCharacterLedger(anyList()))
                .thenReturn(List.of(new LedgerEntry("角色丙", "报名丙班", 1, 3, null, null, false)));
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        List<ChapterSummaryEntity> summaries = threeChapters();
        // 先经末章写入建立索引签名；缺签名时回滚对账会走"整集合重建"分支（那是签名变更的专用路径）
        service.indexAfterChapter(module(), storyDir, summaries, null);
        clearInvocations(vectorStore);

        service.rebuildIndex(module(), storyDir, summaries, null);

        String collection = "novel-memory-" + storyDir.getFileName();
        // 对账路径不删集合：读不到现状（空集合）等价于"全都得写"，无需先清空
        verify(vectorStore, never()).clear(anyString());
        ArgumentCaptor<List<VectorPoint>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, times(1)).upsert(eq(collection), captor.capture());
        List<VectorPoint> points = captor.getValue();
        assertEquals(3, points.stream().filter(p -> "chapter".equals(p.getPayload().get("kind")))
                .map(VectorPoint::getId).distinct().count(), "3 章各写一个章节点，且各只写一次");
        // 账本与设定在百章规模下占单次写入的绝大多数：逐章重嵌会让同一份账本被重写 N 次
        assertEquals(1, points.stream().filter(p -> "ledger".equals(p.getPayload().get("kind"))).count(),
                "账本点只能写一次");
        assertEquals(1, points.stream().filter(p -> "bible".equals(p.getPayload().get("kind"))).count(),
                "设定点只能写一次");
    }

    @Test
    void rebuildIndex_rewritesOnlyChangedPoints_andDeletesVanished(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：测试");
        when(chapterMemoryService.buildCharacterLedger(anyList()))
                .thenReturn(List.of(new LedgerEntry("角色丙", "报名丙班", 1, 3, null, null, false)));
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        List<ChapterSummaryEntity> summaries = threeChapters();
        service.indexAfterChapter(module(), storyDir, summaries, null);
        clearInvocations(vectorStore);

        // 第一遍：集合为空 → 捕获"应有"的完整点集，拿它当集合现状
        service.rebuildIndex(module(), storyDir, summaries, null);
        ArgumentCaptor<List<VectorPoint>> first = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).upsert(anyString(), first.capture());
        List<VectorPoint> desired = first.getValue();
        // 集合现状：第 1、2 章的点原样、第 3 章的点文本过时（模拟状态被回退）、外加一个不该存在的点
        List<StoredPoint> stored = new ArrayList<>();
        for (VectorPoint p : desired) {
            String chapterNo = p.getPayload().get("chapterNo");
            stored.add(StoredPoint.builder()
                    .id((String) p.getId())
                    .kind(p.getPayload().get("kind"))
                    .text("3".equals(chapterNo) ? "过时文本" : p.getPayload().get("text"))
                    .build());
        }
        stored.add(StoredPoint.builder()
                .id("11111111-2222-3333-4444-555555555555").kind("chapter").text("回滚掉的内容").build());
        when(vectorStore.listPoints(anyString())).thenReturn(stored);
        when(vectorStore.count(anyString())).thenReturn((long) desired.size());
        clearInvocations(vectorStore);

        service.rebuildIndex(module(), storyDir, summaries, null);

        ArgumentCaptor<List<VectorPoint>> second = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).upsert(anyString(), second.capture());
        List<VectorPoint> written = second.getValue();
        assertEquals(1, written.size(), "只有文本变了的那个点需要重嵌");
        assertEquals("3", written.get(0).getPayload().get("chapterNo"));
        ArgumentCaptor<List<String>> deleted = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).delete(anyString(), deleted.capture());
        assertEquals(List.of("11111111-2222-3333-4444-555555555555"), deleted.getValue(),
                "集合里多出来的点要删掉，否则会召回已回滚内容");
    }

    @Test
    void rebuildIndex_emptySnapshotDeletesRolledBackChapterButKeepsBibleAndVolume(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：测试\n世界设定：雾港终年潮湿。");
        var chapter = StoredPoint.builder().id("chapter").kind("chapter").text("已回滚的正文").build();
        var bible = StoredPoint.builder().id(UUID.nameUUIDFromBytes(
                        (storyDir.getFileName() + "#bible").getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString())
                .kind("bible").text("小说名称：测试\n世界设定：雾港终年潮湿。").build();
        var volume = StoredPoint.builder().id("volume").kind("volume").text("卷方向").build();
        when(vectorStore.listPoints(anyString())).thenReturn(List.of(chapter, bible, volume));

        service.rebuildIndex(module(), storyDir, List.of(), null);

        var deleted = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).delete(anyString(), deleted.capture());
        assertEquals(List.of("chapter"), deleted.getValue());
        verify(vectorStore, never()).upsert(anyString(), anyList());
    }

    @Test
    void rebuildIndex_emptySnapshotClearsStaleCollectionWhenListPointsFailsOrSignatureChanges(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：测试\n世界设定：雾港终年潮湿。");
        when(vectorStore.listPoints(anyString())).thenThrow(new IllegalStateException("Qdrant 抖动"));

        service.rebuildIndex(module(), storyDir, List.of(), null);

        verify(vectorStore).clear(anyString());
        ArgumentCaptor<List<VectorPoint>> pointsCaptor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).upsert(anyString(), pointsCaptor.capture());
        assertEquals(1, pointsCaptor.getValue().size());
        assertEquals("bible", pointsCaptor.getValue().get(0).getPayload().get("kind"));

        Files.createDirectories(storyDir.resolve("memory"));
        Files.writeString(storyDir.resolve("memory/embedding-index-meta.json"), "{\"signature\":\"old-model\"}");
        org.mockito.Mockito.reset(vectorStore);
        when(vectorStore.collectionDimensions(anyString())).thenReturn(8);
        service.rebuildIndex(module(), storyDir, List.of(), null);

        verify(vectorStore).clear(anyString());
        ArgumentCaptor<List<VectorPoint>> rebuildPoints = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).upsert(anyString(), rebuildPoints.capture());
        assertEquals(1, rebuildPoints.getValue().size());
        assertEquals("bible", rebuildPoints.getValue().get(0).getPayload().get("kind"));
        verify(vectorStore, never()).listPoints(anyString());
    }

    @Test
    void rebuildIndex_keepsVolumePoints_whichItDoesNotManage(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：测试");
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of());
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        List<ChapterSummaryEntity> summaries = threeChapters();
        service.indexAfterChapter(module(), storyDir, summaries, null);
        clearInvocations(vectorStore);

        // 同一集合里还有卷方向点：它是卷生成路径写的，回滚对账不该把它当"多余的点"删掉
        List<StoredPoint> stored = new ArrayList<>();
        stored.add(StoredPoint.builder().id("99999999-8888-7777-6666-555544443333")
                .kind("volume").text("第1卷《外门篇》：站稳外门").build());
        when(vectorStore.listPoints(anyString())).thenReturn(stored);
        when(vectorStore.count(anyString())).thenReturn((long) stored.size());

        service.rebuildIndex(module(), storyDir, summaries, null);

        verify(vectorStore, never()).delete(anyString(), anyList());
    }

    @Test
    void rebuildIndex_fallsBackToFullRewrite_whenStoredUnreadable(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：测试");
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of());
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        List<ChapterSummaryEntity> summaries = threeChapters();
        service.indexAfterChapter(module(), storyDir, summaries, null);
        clearInvocations(vectorStore);
        when(vectorStore.listPoints(anyString())).thenThrow(new IllegalStateException("Qdrant 抖动"));

        service.rebuildIndex(module(), storyDir, summaries, null);

        String collection = "novel-memory-" + storyDir.getFileName();
        verify(vectorStore).clear(collection);
        verify(vectorStore, times(1)).upsert(eq(collection), anyList());
    }

    private StoryVO.Module module() {
        StoryVO.Module module = new StoryVO.Module();
        module.setEmbeddingApi(new StoryVO.Module.EmbeddingApi());
        return module;
    }

    @Test
    void indexAfterChapter_writesChapterLedgerAndBiblePoints(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：测试\n世界观：架空");
        when(chapterMemoryService.buildCharacterLedger(anyList()))
                .thenReturn(List.of(new LedgerEntry("苏晚", "书店店主", 1, 1, null, null, false)));
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());

        ChapterSummaryEntity summary = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .title("雨夜来客")
                .summary("本章摘要内容")
                .timePoint("雨夜，书店")
                .foreshadowSeeds(List.of(new ChapterSummaryEntity.SeedEntry("一只旧信封", "旧信封", 3)))
                .build();

        service.indexAfterChapter(module(), storyDir, List.of(summary), null);

        String collection = "novel-memory-" + storyDir.getFileName();
        ArgumentCaptor<List<VectorPoint>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).ensureCollection(eq(collection), eq(8));
        verify(vectorStore).upsert(eq(collection), captor.capture());
        List<VectorPoint> points = captor.getValue();
        assertEquals(3, points.size());

        VectorPoint chapter = points.get(0);
        assertEquals("chapter", chapter.getPayload().get("kind"));
        assertEquals("1", chapter.getPayload().get("chapterNo"));
        assertTrue(chapter.getPayload().get("text").contains("伏笔埋设：一只旧信封"));
        assertEquals("ledger", points.get(1).getPayload().get("kind"));
        assertEquals("角色", points.get(1).getPayload().get("ledgerType"));
        assertEquals("bible", points.get(2).getPayload().get("kind"));
        assertTrue(points.get(2).getPayload().get("text").contains("小说名称：测试"));
    }

    @Test
    void indexAfterChapter_isIdempotentAcrossCheckpoints(@TempDir Path storyDir) throws Exception {
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of());
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        ChapterSummaryEntity summary = ChapterSummaryEntity.builder()
                .chapterNo(1).title("第一章").summary("摘要").build();

        service.indexAfterChapter(module(), storyDir, List.of(summary), null);
        service.indexAfterChapter(module(), storyDir, List.of(summary), null);

        ArgumentCaptor<List<VectorPoint>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, times(2)).upsert(anyString(), captor.capture());
        List<VectorPoint> first = captor.getAllValues().get(0);
        List<VectorPoint> second = captor.getAllValues().get(1);
        assertEquals(first.size(), second.size());
        assertEquals(first.get(0).getId(), second.get(0).getId());
    }

    @Test
    void retrieve_filtersByMinScoreMinChapterNoAndBudget() {
        when(vectorStore.search(anyString(), any(), anyInt())).thenReturn(List.of(
                ScoredVectorPoint.builder().score(0.9).payload(Map.of("kind", "chapter", "chapterNo", "5", "text", "第5章记忆")).build(),
                ScoredVectorPoint.builder().score(0.8).payload(Map.of("kind", "ledger", "text", "角色：小唐。状态：店内")).build(),
                ScoredVectorPoint.builder().score(0.7).payload(Map.of("kind", "chapter", "chapterNo", "3", "text", "第3章记忆")).build(),
                ScoredVectorPoint.builder().score(0.6).payload(Map.of("kind", "chapter", "chapterNo", "4", "text", "第4章记忆")).build(),
                ScoredVectorPoint.builder().score(0.2).payload(Map.of("kind", "bible", "text", "故事设定")).build()));
        properties.setTopK(6);
        properties.setMinScore(0.35);
        properties.setMaxRecallChars(12);

        List<StoryMemoryService.RecallHit> hits = service.retrieve(module(), Paths.get("story"), "查询", 4, null);

        // 第5章被近章窗口去重（chapterNo>=4）、第4章同理；设定分 0.2 低于 minScore；
        // 账本命中(10字)保留，第3章命中使预算超 12 字被截断
        assertEquals(1, hits.size());
        assertEquals("角色：小唐。状态：店内", hits.get(0).text());
    }

    @Test
    void splitByBoundary_cutsAtSentenceBoundaryAndAlwaysTerminates() {
        // 回归 切块）：此前"一章一个点、整份 bible 一个点"，
        // 单点 2000~3000 字，唤醒预算绑不住、召回粒度也太粗。
        String sentences = "第一句话在这里。第二句话在这里！第三句话在这里？第四句话在这里；第五句话在这里。";
        List<String> pieces = StoryMemoryService.splitByBoundary(sentences, 12);

        assertTrue(pieces.size() > 1, "长文本必须被切开");
        for (String piece : pieces) {
            assertTrue(piece.length() <= 12, "每块不得超过上限（实际 " + piece.length() + "）");
        }
        assertEquals(sentences, String.join("", pieces), "切块不得丢字或改字");
        assertTrue(pieces.get(0).endsWith("。") || pieces.get(0).endsWith("！")
                        || pieces.get(0).endsWith("？") || pieces.get(0).endsWith("；"),
                "优先在句边界断开，而不是硬切在句中");
    }

    @Test
    void splitByBoundary_hardCutsWhenNoPunctuation() {
        // 没有标点的长文本必须靠硬切兜底——否则切块会退化成"一整块"，形同虚设
        String noPunctuation = "字".repeat(100);
        List<String> pieces = StoryMemoryService.splitByBoundary(noPunctuation, 30);

        assertEquals(4, pieces.size());
        for (String piece : pieces) {
            assertTrue(piece.length() <= 30);
        }
        assertEquals(noPunctuation, String.join("", pieces));
    }

    @Test
    void splitByBoundary_shortOrBlankTextStaysWhole() {
        assertEquals(List.of("短文本"), StoryMemoryService.splitByBoundary("短文本", 600));
        assertTrue(StoryMemoryService.splitByBoundary("   ", 600).isEmpty());
        assertTrue(StoryMemoryService.splitByBoundary(null, 600).isEmpty());
    }

    @Test
    void retrieve_truncatesOversizedFirstHitToBudget() {
        // 回归：首条命中也必须按 600 字预算截断，不能因“至少保留首条”而绕过预算。
        // 前缀长度受预算控制后，召回大小才可预测、可配置。
        String oversized = "记".repeat(3000);
        when(vectorStore.search(anyString(), any(), anyInt())).thenReturn(List.of(
                ScoredVectorPoint.builder().score(0.9)
                        .payload(Map.of("kind", "ledger", "text", oversized)).build(),
                ScoredVectorPoint.builder().score(0.85)
                        .payload(Map.of("kind", "ledger", "text", "角色：小唐。状态：店内")).build()));
        properties.setTopK(6);
        properties.setMinScore(0.35);
        properties.setMaxRecallChars(600);

        List<StoryMemoryService.RecallHit> hits = service.retrieve(module(), Paths.get("story"), "查询", null, null);

        assertEquals(1, hits.size(), "首条截断后预算即已用满，第二条不应再进入");
        assertTrue(hits.get(0).text().length() <= 600,
                "首条同样受预算约束（实际长度 " + hits.get(0).text().length() + "）");
        assertTrue(hits.get(0).text().startsWith("记"), "截断保留前段而非丢弃整条");
    }

    @Test
    void retrieve_embeddingFailureDegradesWithEmptyRecall() {
        when(embeddingGateway.embed(any(), anyList())).thenThrow(new RuntimeException("embedding 服务不可用"));

        // 不可重试的失败：降级为空召回继续生成 统一语义，原为终止作业），
        // 调用侧以 RECALL_DEGRADED 日志留痕，不静默
        List<StoryMemoryService.RecallHit> hits =
                service.retrieve(module(), Paths.get("story"), "查询", null, null);

        org.junit.jupiter.api.Assertions.assertTrue(hits.isEmpty());
        verify(embeddingGateway, times(1)).embed(any(), anyList());
    }

    @Test
    void retrieve_transientFailureIsRetriedThenSucceeds() {
        // 瞬时失败（限流/网络抖动）先有界重试：一次抖动不该杀死整批挂机
        when(embeddingGateway.embed(any(), anyList()))
                .thenThrow(new TransientAiException("429 too many requests"))
                .thenReturn(List.of(new float[8]));
        when(vectorStore.search(anyString(), any(), anyInt())).thenReturn(List.of(
                ScoredVectorPoint.builder().score(0.9)
                        .payload(Map.of("kind", "ledger", "text", "角色：小唐。状态：店内")).build()));

        List<StoryMemoryService.RecallHit> hits = service.retrieve(module(), Paths.get("story"), "查询", null, null);

        assertEquals(1, hits.size());
        assertEquals("角色：小唐。状态：店内", hits.get(0).text());
        verify(embeddingGateway, times(2)).embed(any(), anyList());
    }

    @Test
    void retrieve_exhaustsRetriesThenDegradesWithEmptyRecall() {
        when(embeddingGateway.embed(any(), anyList()))
                .thenThrow(new ResourceAccessException("connection reset"));

        List<StoryMemoryService.RecallHit> hits =
                service.retrieve(module(), Paths.get("story"), "查询", null, null);

        org.junit.jupiter.api.Assertions.assertTrue(hits.isEmpty(), "重试耗尽后降级为空召回");
        verify(embeddingGateway, times(3)).embed(any(), anyList());
    }

    @Test
    void retrieve_deterministicFailureIsNotRetried() {
        // 欠费/鉴权/未配置属确定性失败：重试不会变好，立即降级（不浪费调用），主链路自会暴露
        when(embeddingGateway.embed(any(), anyList()))
                .thenThrow(new IllegalStateException("未配置 embedding-api（yml story.module.embedding-api），无法向量化"));

        List<StoryMemoryService.RecallHit> hits =
                service.retrieve(module(), Paths.get("story"), "查询", null, null);

        org.junit.jupiter.api.Assertions.assertTrue(hits.isEmpty());
        verify(embeddingGateway, times(1)).embed(any(), anyList());
    }

    @Test
    void retrieve_maxAttemptsOneDisablesRetry() {
        properties.setRetrieveMaxAttempts(1);
        when(embeddingGateway.embed(any(), anyList()))
                .thenThrow(new TransientAiException("503 service unavailable"));

        List<StoryMemoryService.RecallHit> hits =
                service.retrieve(module(), Paths.get("story"), "查询", null, null);

        org.junit.jupiter.api.Assertions.assertTrue(hits.isEmpty());
        verify(embeddingGateway, times(1)).embed(any(), anyList());
    }

    @Test
    void retrieve_vectorStoreTransientFailureIsRetried() {
        // Qdrant 侧失败经 .get() 抛出，异常链上带 ExecutionException → 同样按瞬时失败重试
        when(vectorStore.search(anyString(), any(), anyInt()))
                .thenThrow(new IllegalStateException("向量检索失败: UNAVAILABLE",
                        new ExecutionException(new RuntimeException("UNAVAILABLE"))))
                .thenReturn(List.of(ScoredVectorPoint.builder().score(0.9)
                        .payload(Map.of("kind", "ledger", "text", "角色：小唐。状态：店内")).build()));

        List<StoryMemoryService.RecallHit> hits = service.retrieve(module(), Paths.get("story"), "查询", null, null);

        assertEquals(1, hits.size());
        verify(vectorStore, times(2)).search(anyString(), any(), anyInt());
    }

    @Test
    void retrieve_capsSingleHitToOneChunkSoLaterCandidatesSurvive() {
        // 非切块点（卷方向）可达数千字：单条必须按一个切块封顶，否则一条就能吃掉整个唤醒预算，
        // 排名靠后的候选全部进不来
        properties.setMaxRecallChars(2000);
        String oversized = "卷".repeat(3000);
        when(vectorStore.search(anyString(), any(), anyInt())).thenReturn(List.of(
                ScoredVectorPoint.builder().score(0.95)
                        .payload(Map.of("kind", "volume", "text", oversized)).build(),
                ScoredVectorPoint.builder().score(0.8)
                        .payload(Map.of("kind", "ledger", "text", "角色：小唐。状态：店内")).build(),
                ScoredVectorPoint.builder().score(0.7)
                        .payload(Map.of("kind", "chapter", "chapterNo", "3", "text", "第三章记忆块")).build()));

        List<StoryMemoryService.RecallHit> hits = service.retrieve(module(), Paths.get("story"), "查询", null, null);

        assertEquals(3, hits.size(), "单条封顶后，后续候选仍应进得来");
        assertTrue(hits.get(0).text().length() <= 600,
                "单条不得超过一个切块（实际 " + hits.get(0).text().length() + "）");
        assertTrue(hits.get(0).text().contains("已截断"), "超长单条应带截断标记");
        assertEquals("角色：小唐。状态：店内", hits.get(1).text());
    }

    @Test
    void retrieve_skipsUnfitCandidateInsteadOfCuttingOffTheRest() {
        // 装不下某条时只跳过该条（贪心填满预算），不得 break——// 否则一条中等命中会把它后面的小候选全部丢掉（尾部丢失）
        properties.setMaxRecallChars(1000);
        when(vectorStore.search(anyString(), any(), anyInt())).thenReturn(List.of(
                ScoredVectorPoint.builder().score(0.9)
                        .payload(Map.of("kind", "chapter", "chapterNo", "3", "text", "甲".repeat(600))).build(),
                ScoredVectorPoint.builder().score(0.8)
                        .payload(Map.of("kind", "chapter", "chapterNo", "4", "text", "乙".repeat(600))).build(),
                ScoredVectorPoint.builder().score(0.7)
                        .payload(Map.of("kind", "ledger", "text", "角色：小唐。状态：店内")).build()));

        List<StoryMemoryService.RecallHit> hits = service.retrieve(module(), Paths.get("story"), "查询", null, null);

        assertEquals(2, hits.size(), "第二条装不下应被跳过，第三条小命中仍应入选");
        assertEquals(600, hits.get(0).text().length());
        assertEquals("角色：小唐。状态：店内", hits.get(1).text());
    }

    @Test
    void retrieve_singleHitNeverExceedsTinyBudget() {
        // 极端小预算（比截断标记还短）：单条长度上界仍必须成立，否则"预算可绑定"就是空话
        properties.setMaxRecallChars(12);
        when(vectorStore.search(anyString(), any(), anyInt())).thenReturn(List.of(
                ScoredVectorPoint.builder().score(0.9)
                        .payload(Map.of("kind", "ledger", "text", "甲".repeat(40))).build()));

        List<StoryMemoryService.RecallHit> hits = service.retrieve(module(), Paths.get("story"), "查询", null, null);

        assertEquals(1, hits.size());
        assertTrue(hits.get(0).text().length() <= 12,
                "单条不得超预算（实际 " + hits.get(0).text().length() + "）");
    }

    @Test
    void retrieve_returnsEmptyWhenDisabledOrMissingModule() {
        properties.setEnabled(false);
        assertTrue(service.retrieve(module(), Paths.get("story"), "查询", null, null).isEmpty());

        properties.setEnabled(true);
        assertTrue(service.retrieve(null, Paths.get("story"), "查询", null, null).isEmpty());
    }

    @Test
    void indexAfterChapter_skipsWhenDisabled() {
        properties.setEnabled(false);

        service.indexAfterChapter(module(), Paths.get("story"), List.of(ChapterSummaryEntity.builder().chapterNo(1).build()), null);

        verify(vectorStore, times(0)).upsert(anyString(), anyList());
    }

    @Test
    void indexAfterChapter_withValidWorldId_writesBibleToWorldCollection(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：测试\n世界观：架空");
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of());
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        ChapterSummaryEntity summary = ChapterSummaryEntity.builder()
                .chapterNo(1).title("第一章").summary("摘要").build();

        service.indexAfterChapter(module(), storyDir, List.of(summary), "urban-01");

        String worldCollection = "novel-world-urban-01";
        verify(vectorStore).ensureCollection(eq(worldCollection), eq(8));
        ArgumentCaptor<List<VectorPoint>> worldCaptor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).upsert(eq(worldCollection), worldCaptor.capture());
        List<VectorPoint> worldPoints = worldCaptor.getValue();
        assertEquals(1, worldPoints.size());
        assertEquals("bible", worldPoints.get(0).getPayload().get("kind"));
        assertTrue(worldPoints.get(0).getPayload().get("text").contains("小说名称：测试"));
    }

    @Test
    void retrieve_withWorldId_mergesAndDedupsAndSharesBudget() {
        String storyCollection = "novel-memory-story";
        String worldCollection = "novel-world-urban-01";
        String sharedBibleText = "共享世界观设定文本";

        when(vectorStore.search(eq(storyCollection), any(), anyInt())).thenReturn(List.of(
                ScoredVectorPoint.builder().score(0.9)
                        .payload(Map.of("kind", "bible", "text", sharedBibleText, "storyId", "story")).build(),
                ScoredVectorPoint.builder().score(0.7)
                        .payload(Map.of("kind", "chapter", "chapterNo", "2", "text", "第2章记忆内容")).build()));
        when(vectorStore.search(eq(worldCollection), any(), anyInt())).thenReturn(List.of(
                ScoredVectorPoint.builder().score(0.85)
                        .payload(Map.of("kind", "bible", "text", sharedBibleText, "storyId", "story")).build(),
                ScoredVectorPoint.builder().score(0.6)
                        .payload(Map.of("kind", "bible", "text", "世界集合独有设定")).build()));
        properties.setTopK(6);
        properties.setMinScore(0.35);
        properties.setMaxRecallChars(1000);

        List<StoryMemoryService.RecallHit> hits = service.retrieve(
                module(), Paths.get("story"), "查询", null, "urban-01");

        assertEquals(3, hits.size());
        long bibleCount = hits.stream().filter(h -> h.text().equals(sharedBibleText)).count();
        assertEquals(1, bibleCount, "相同 bible 文本应去重只留一条");
        assertEquals(0.9, hits.get(0).score(), 0.001);
    }

    @Test
    void indexAfterChapter_withInvalidWorldId_skipsWorldCollection(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：测试");
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of());
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        ChapterSummaryEntity summary = ChapterSummaryEntity.builder()
                .chapterNo(1).title("第一章").summary("摘要").build();

        service.indexAfterChapter(module(), storyDir, List.of(summary), "世界1");

        verify(vectorStore, times(1)).ensureCollection(anyString(), anyInt());
        verify(vectorStore, times(1)).upsert(anyString(), anyList());
    }

    @Test
    void indexVolume_writesVolumePointWithKindAndStableId(@TempDir Path storyDir) throws Exception {
        VolumeBlueprintEntity volume = VolumeBlueprintEntity.builder()
                .volumeNo(1).title("外门篇").themeShift("站稳外门")
                .beats(List.of("承甲", "转乙"))
                .volumeExitConditions(List.of("外门公开敌对"))
                .seeds(List.of("古物"))
                .build();

        service.indexVolume(module(), storyDir, volume);

        String collection = "novel-memory-" + storyDir.getFileName();
        ArgumentCaptor<List<VectorPoint>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).upsert(eq(collection), captor.capture());
        List<VectorPoint> points = captor.getValue();
        assertEquals(1, points.size());
        VectorPoint point = points.get(0);
        assertEquals("volume", point.getPayload().get("kind"));
        assertEquals("1", point.getPayload().get("volumeNo"));
        assertTrue(point.getPayload().get("text").contains("第1卷《外门篇》"));
        assertTrue(point.getPayload().get("text").contains("承转合：承甲；转乙"));
        assertTrue(point.getPayload().get("text").contains("卷级伏笔：古物"));
        assertTrue(point.getId() instanceof String);
    }

    @Test
    void indexVolume_skipsWhenDisabledOrNull() throws Exception {
        properties.setEnabled(false);
        service.indexVolume(module(), storyDir(), VolumeBlueprintEntity.builder().volumeNo(1).build());
        verify(vectorStore, times(0)).upsert(anyString(), anyList());

        properties.setEnabled(true);
        service.indexVolume(module(), storyDir(), null);
        verify(vectorStore, times(0)).upsert(anyString(), anyList());
    }

    @Test
    void indexVolumeThenFirstChapterSameConfig_skipsRebuildAndIndexesBible(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "世界设定：千禧年弄堂。");
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of());
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        var module = module();
        String collection = "novel-memory-" + storyDir.getFileName();
        when(vectorStore.count(collection)).thenReturn(0L);

        service.indexVolume(module, storyDir, VolumeBlueprintEntity.builder()
                .volumeNo(1).title("第一卷").themeShift("起步").build());

        var metaAfterVol = com.alibaba.fastjson2.JSON.parseObject(
                Files.readString(storyDir.resolve("memory").resolve("embedding-index-meta.json")));
        org.junit.jupiter.api.Assertions.assertNotNull(metaAfterVol.getString("signature"));
        org.junit.jupiter.api.Assertions.assertNull(metaAfterVol.getString("bibleHash"), "卷索引尚未嵌入设定，不得提前签入 bibleHash");

        service.indexAfterChapter(module, storyDir, threeChapters().subList(0, 1), null);

        verify(vectorStore, never()).clear(collection);
        var metaAfterCh1 = com.alibaba.fastjson2.JSON.parseObject(
                Files.readString(storyDir.resolve("memory").resolve("embedding-index-meta.json")));
        org.junit.jupiter.api.Assertions.assertNotNull(metaAfterCh1.getString("bibleHash"));
        ArgumentCaptor<List<VectorPoint>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, times(2)).upsert(eq(collection), captor.capture());
        assertTrue(captor.getAllValues().get(1).stream()
                .anyMatch(p -> StoryMemoryService.KIND_BIBLE.equals(p.getPayload().get("kind"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"junit-3722940388312969025", "20260401-story-0001", "story-403"})
    void indexVolumeThenSwitchDimensionsBeforeFirstChapter_preservesCollection(String name, @TempDir Path tempDir) throws Exception {
        Path storyDir = Files.createDirectory(tempDir.resolve(name));
        Files.writeString(storyDir.resolve("story-bible.txt"), "世界设定：千禧年弄堂。");
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of());
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        var module = module();
        module.getEmbeddingApi().setDimensions(8);
        String collection = "novel-memory-" + storyDir.getFileName();
        when(vectorStore.count(collection)).thenReturn(0L);

        service.indexVolume(module, storyDir, VolumeBlueprintEntity.builder()
                .volumeNo(1).title("第一卷").themeShift("起步").build());

        when(vectorStore.collectionDimensions(collection)).thenReturn(8);
        clearInvocations(vectorStore, embeddingGateway);
        module.getEmbeddingApi().setDimensions(4);
        service.indexAfterChapter(module, storyDir, threeChapters().subList(0, 1), null);

        verify(vectorStore, never()).clear(collection);
        verify(vectorStore, never()).upsert(anyString(), anyList());
        verify(embeddingGateway, never()).embedResolved(any(), anyList());

        module.getEmbeddingApi().setDimensions(8);
        service.indexAfterChapter(module, storyDir, threeChapters().subList(0, 2), null);
        ArgumentCaptor<List<VectorPoint>> writes = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).upsert(eq(collection), writes.capture());
        assertEquals(List.of("1", "2"), writes.getValue().stream()
                .filter(point -> "chapter".equals(point.getPayload().get("kind")))
                .map(point -> point.getPayload().get("chapterNo")).toList());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void firstVolumeIndexBackfillsExistingChaptersWithoutClearingCollection(
            boolean legacyMeta, @TempDir Path storyDir) throws Exception {
        var module = module();
        String collection = "novel-memory-" + storyDir.getFileName();
        service.indexVolume(module, storyDir, VolumeBlueprintEntity.builder().volumeNo(2).build());

        assertTrue(indexDirty(storyDir));
        if (legacyMeta) {
            Path metaFile = storyDir.resolve("memory").resolve("embedding-index-meta.json");
            var meta = com.alibaba.fastjson2.JSON.parseObject(Files.readString(metaFile));
            meta.put("dirty", false);
            Files.writeString(metaFile, meta.toJSONString());
        }
        service.indexAfterChapter(module, storyDir, threeChapters(), null);

        ArgumentCaptor<List<VectorPoint>> writes = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, times(2)).upsert(eq(collection), writes.capture());
        assertEquals(List.of("1", "2", "3"), writes.getValue().stream()
                .filter(point -> "chapter".equals(point.getPayload().get("kind")))
                .map(point -> point.getPayload().get("chapterNo")).toList());
        verify(vectorStore, never()).clear(collection);
        assertFalse(indexDirty(storyDir));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void indexMetaUsesConfigurationFromBeforeEmbedding(boolean volume, @TempDir Path storyDir) throws Exception {
        var module = module();
        module.getEmbeddingApi().setModel("original");
        module.getEmbeddingApi().setDimensions(8);
        String collection = "novel-memory-" + storyDir.getFileName();
        when(embeddingGateway.embedResolved(eq(module), anyList())).thenAnswer(invocation -> {
            module.getEmbeddingApi().setModel("updated");
            module.getEmbeddingApi().setDimensions(4);
            return List.of(new float[8]);
        });

        if (volume) {
            service.indexVolume(module, storyDir, VolumeBlueprintEntity.builder().volumeNo(1).build());
        } else {
            service.indexAfterChapter(module, storyDir, threeChapters().subList(0, 1), null);
        }

        var meta = com.alibaba.fastjson2.JSON.parseObject(
                Files.readString(storyDir.resolve("memory/embedding-index-meta.json")));
        assertTrue(meta.getString("signature").endsWith("|original|8"));
        when(vectorStore.collectionDimensions(collection)).thenReturn(8);
        service.indexAfterChapter(module, storyDir, threeChapters().subList(0, 2), null);
        verify(vectorStore, never()).clear(collection);
        verify(vectorStore, never()).ensureCollection(collection, 4);
    }

    @Test
    void oneChapterCannotMonopolizeRecallBudget() {
        when(vectorStore.search(anyString(), any(), anyInt())).thenReturn(List.of(
                point(0.95, "chapter", 5, "第五章片段甲"),
                point(0.94, "chapter", 5, "第五章片段乙"),
                point(0.93, "chapter", 5, "第五章片段丙"),
                point(0.70, "chapter", 2, "第二章旧事")));
        properties.setTopK(10);
        properties.setMinScore(0.35);
        properties.setMaxRecallChars(5000);

        var hits = service.retrieve(module(), storyDir(), "查询", null, null);

        assertEquals(3, hits.size(), "同章最多两段，剩余名额让给跨章召回");
        assertTrue(hits.stream().anyMatch(h -> h.text().equals("第二章旧事")));
    }

    @Test
    void recallHitCarriesChapterSource() {
        when(vectorStore.search(anyString(), any(), anyInt())).thenReturn(List.of(
                point(0.9, "chapter", 7, "第七章旧事")));
        properties.setMinScore(0.35);

        var hits = service.retrieve(module(), storyDir(), "查询", null, null);

        assertEquals("chapter", hits.get(0).kind());
        assertEquals(7, hits.get(0).chapterNo());
    }

    private static ScoredVectorPoint point(double score, String kind, Integer chapterNo, String text) {
        Map<String, String> payload = new HashMap<>();
        payload.put("kind", kind);
        payload.put("text", text);
        if (chapterNo != null) {
            payload.put("chapterNo", String.valueOf(chapterNo));
        }
        return ScoredVectorPoint.builder().score(score).payload(payload).build();
    }

    @Test
    void legacyPlanQueryKeepsCastAndGoal() {
        var item = ChapterPlanItemEntity.builder().characters(List.of("沈砚", "账房先生")).goal("拿到盐账副本").build();
        assertEquals("涉及人物：沈砚、账房先生；本章要完成：拿到盐账副本", service.buildLegacyPlanQuery(item));
    }

    @Test
    void nearWindowExclusionWidensCandidatePool() {
        when(vectorStore.search(anyString(), any(), anyInt())).thenReturn(List.of());
        properties.setTopK(5);

        service.retrieve(module(), storyDir(), "查询", 10, null);

        // 近章窗口只能后过滤，若仍按 topK=5 取候选，最近几章会占满名额
        verify(vectorStore).search(anyString(), any(), org.mockito.ArgumentMatchers.intThat(limit -> limit > 5));
    }

    @Test
    void retrieveDirections_filtersByVolumeKind() {
        // 类型过滤必须在检索前生效：候选池是全局 topK，先取全局再过滤会让无关类型占满名额
        when(vectorStore.search(anyString(), any(), anyInt(), eq("kind"), anyList())).thenReturn(List.of(
                ScoredVectorPoint.builder().score(0.9)
                        .payload(Map.of("kind", "volume", "text", "第一卷方向")).build()));
        properties.setTopK(6);
        properties.setMinScore(0.35);
        properties.setMaxRecallChars(1000);

        List<StoryMemoryService.RecallHit> hits = service.retrieveDirections(
                module(), storyDir(), "当前弧意图", null);

        assertEquals(1, hits.size());
        assertEquals("第一卷方向", hits.get(0).text());
        verify(vectorStore).search(anyString(), any(), anyInt(), eq("kind"), eq(List.of("volume")));
        verify(vectorStore, never()).search(anyString(), any(), anyInt());
    }

    @Test
    void retrieve_truncatesOverlongQueryBeforeEmbed() {
        String overlong = "超".repeat(5000);

        service.retrieve(module(), storyDir(), overlong, null, null);

        // 超长查询在入口统一截断（1200 字符含省略号），否则供应商按参数错误拒绝（智谱 1210），
        // 该路检索会静默失效（唤醒恒为 0）
        ArgumentCaptor<List<String>> captor = ArgumentCaptor.forClass(List.class);
        verify(embeddingGateway).embed(any(), captor.capture());
        String sent = captor.getValue().get(0);
        assertTrue(sent.length() <= 1200);
        assertTrue(sent.startsWith("超"));
    }

    @Test
    void buildPlanQuery_capsStoryContextAndTasksContributions() {
        String hugeContext = "背景".repeat(3000); // 6000 字，超出供应商单条输入上限的量级
        StageBlueprintEntity blueprint = StageBlueprintEntity.builder()
                .stageGoal("阶段目标A")
                .tasks(java.util.Arrays.asList("任务".repeat(500), "任务B"))
                .build();

        String query = service.buildPlanQuery(hugeContext, blueprint);

        // 整条查询落在安全上限内；任务拼接段保留头部、截断尾部（abbreviate 语义），
        // 阶段目标字段完整保留不被故事背景吃掉预算
        assertTrue(query.length() <= 1200);
        assertTrue(query.contains("阶段目标A"));
        assertTrue(query.contains("阶段任务："));
        assertTrue(query.contains("任务任务"));
        assertTrue(!query.contains("任务B"));
    }

    private Path storyDir() {
        return Paths.get("story");
    }



    // ==================== 移植自旧系统的闸门用例 ====================

    @Test
    void indexChapter_repairsFullyAfterFailedWrite(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：测试");
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of(
                new LedgerEntry("主角甲", "报名三班", 1, 1, null, null, false),
                new LedgerEntry("角色丁", "报名一班", 2, 2, null, null, false)));
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        List<ChapterSummaryEntity> summaries = threeChapters();
        // 第一次写入失败 → 索引被标记为脏；下一次写入必须退化为全量，把缺失的块补回来
        doThrow(new IllegalStateException("写入失败")).when(vectorStore).upsert(anyString(), anyList());
        service.indexChapter(module(), storyDir, summaries, 1, null);
        clearInvocations(vectorStore);

        service.indexChapter(module(), storyDir, summaries, 2, null);

        ArgumentCaptor<List<VectorPoint>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, times(1)).upsert(anyString(), captor.capture());
        List<VectorPoint> points = captor.getValue();
        assertEquals(2, points.stream().filter(p -> "ledger".equals(p.getPayload().get("kind"))).count(),
                "脏标记后的写入要带上全量账本，不能只写本章条目");
        assertEquals(1, points.stream().filter(p -> "bible".equals(p.getPayload().get("kind"))).count());
    }

    @Test
    void indexChapter_dirtyRepair_restoresMissingChaptersWithoutReembeddingUnchangedPoints(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：测试");
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of(
                new LedgerEntry("主角甲", "报名三班", 1, 1, null, null, false)));
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        List<ChapterSummaryEntity> summaries = threeChapters();
        String collection = "novel-memory-" + storyDir.getFileName();
        service.indexAfterChapter(module(), storyDir, summaries.subList(0, 1), null);
        ArgumentCaptor<List<VectorPoint>> initial = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).upsert(eq(collection), initial.capture());
        when(vectorStore.listPoints(collection)).thenReturn(storedPoints(initial.getValue()));

        doThrow(new IllegalStateException("第2章写入失败")).doNothing()
                .when(vectorStore).upsert(eq(collection), anyList());
        service.indexAfterChapter(module(), storyDir, summaries.subList(0, 2), null);
        assertTrue(indexDirty(storyDir));
        clearInvocations(vectorStore, embeddingGateway);

        service.indexAfterChapter(module(), storyDir, summaries, null);

        ArgumentCaptor<List<VectorPoint>> repaired = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).upsert(eq(collection), repaired.capture());
        List<VectorPoint> points = repaired.getValue();
        assertEquals(List.of("2", "3"), points.stream()
                .map(p -> p.getPayload().get("chapterNo")).toList(),
                "必须补回失败的第2章以及当前第3章，不重写第1章、未变账本和设定");
        ArgumentCaptor<List<String>> embedded = ArgumentCaptor.forClass(List.class);
        verify(embeddingGateway).embed(any(), embedded.capture());
        assertEquals(points.stream().map(p -> p.getPayload().get("text")).toList(), embedded.getValue());
        assertFalse(indexDirty(storyDir));
        verify(vectorStore, never()).clear(anyString());
        verify(vectorStore, never()).delete(anyString(), anyList());
    }

    @Test
    void indexChapter_dirtyRepair_keepsDirtyAfterFailedCompensationUntilRecovery(@TempDir Path storyDir) throws Exception {
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of());
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        List<ChapterSummaryEntity> summaries = threeChapters();
        String collection = "novel-memory-" + storyDir.getFileName();
        service.indexAfterChapter(module(), storyDir, summaries.subList(0, 1), null);
        ArgumentCaptor<List<VectorPoint>> initial = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).upsert(eq(collection), initial.capture());
        when(vectorStore.listPoints(collection)).thenReturn(storedPoints(initial.getValue()));
        doThrow(new IllegalStateException("第2章失败"))
                .doThrow(new IllegalStateException("补偿失败"))
                .doNothing().when(vectorStore).upsert(eq(collection), anyList());

        service.indexAfterChapter(module(), storyDir, summaries.subList(0, 2), null);
        assertTrue(indexDirty(storyDir));
        service.indexAfterChapter(module(), storyDir, summaries, null);
        assertTrue(indexDirty(storyDir), "补偿 upsert 失败不得清除 dirty");
        clearInvocations(vectorStore, embeddingGateway);

        service.indexAfterChapter(module(), storyDir, summaries, null);

        ArgumentCaptor<List<VectorPoint>> repaired = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).upsert(eq(collection), repaired.capture());
        assertEquals(List.of("2", "3"), repaired.getValue().stream()
                .map(p -> p.getPayload().get("chapterNo")).toList());
        assertFalse(indexDirty(storyDir));
    }

    @Test
    void indexChapter_dirtyRepair_keepsDirtyWhenStoredPointsCannotBeRead(@TempDir Path storyDir) throws Exception {
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of());
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        List<ChapterSummaryEntity> summaries = threeChapters();
        String collection = "novel-memory-" + storyDir.getFileName();
        service.indexAfterChapter(module(), storyDir, summaries.subList(0, 1), null);
        doThrow(new IllegalStateException("写入失败")).doNothing()
                .when(vectorStore).upsert(eq(collection), anyList());
        service.indexAfterChapter(module(), storyDir, summaries.subList(0, 2), null);
        assertTrue(indexDirty(storyDir));
        when(vectorStore.listPoints(collection)).thenThrow(new IllegalStateException("读取失败"));
        clearInvocations(vectorStore, embeddingGateway);

        service.indexAfterChapter(module(), storyDir, summaries, null);

        assertTrue(indexDirty(storyDir), "无法确认现存点时不能宣称补偿成功");
        verify(embeddingGateway, never()).embed(any(), anyList());
        verify(vectorStore, never()).upsert(anyString(), anyList());
        verify(vectorStore, never()).clear(anyString());
    }

    @Test
    void indexChapter_dirtyRepair_skipsAlreadyStoredChunksOfPartiallyWrittenChapter(@TempDir Path storyDir) throws Exception {
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of());
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        List<ChapterSummaryEntity> summaries = threeChapters();
        summaries.get(1).setSummary("长章记忆。".repeat(300));
        String collection = "novel-memory-" + storyDir.getFileName();
        service.indexAfterChapter(module(), storyDir, summaries.subList(0, 1), null);
        doThrow(new IllegalStateException("部分点写入后失败")).doNothing()
                .when(vectorStore).upsert(eq(collection), anyList());
        service.indexAfterChapter(module(), storyDir, summaries.subList(0, 2), null);
        assertTrue(indexDirty(storyDir));
        ArgumentCaptor<List<VectorPoint>> attempted = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, times(2)).upsert(eq(collection), attempted.capture());
        List<VectorPoint> failedChapter = attempted.getAllValues().get(1);
        assertTrue(failedChapter.size() > 1, "失败章应切成多个记忆点");
        List<VectorPoint> persisted = new ArrayList<>(attempted.getAllValues().get(0));
        persisted.add(failedChapter.get(0));
        when(vectorStore.listPoints(collection)).thenReturn(storedPoints(persisted));
        clearInvocations(vectorStore, embeddingGateway);

        service.indexAfterChapter(module(), storyDir, summaries, null);

        ArgumentCaptor<List<VectorPoint>> repaired = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).upsert(eq(collection), repaired.capture());
        List<VectorPoint> points = repaired.getValue();
        assertEquals(failedChapter.subList(1, failedChapter.size()).stream().map(VectorPoint::getId).toList(),
                points.stream().filter(p -> "2".equals(p.getPayload().get("chapterNo")))
                        .map(VectorPoint::getId).toList(), "只补写失败章尚未落入集合的切块");
        assertEquals(1, points.stream().filter(p -> "3".equals(p.getPayload().get("chapterNo"))).count());
        assertTrue(points.stream().noneMatch(p -> persisted.stream().anyMatch(old -> old.getId().equals(p.getId()))));
        ArgumentCaptor<List<String>> embedded = ArgumentCaptor.forClass(List.class);
        verify(embeddingGateway).embed(any(), embedded.capture());
        assertEquals(points.stream().map(p -> p.getPayload().get("text")).toList(), embedded.getValue());
        assertFalse(indexDirty(storyDir));
    }

    @Test
    void indexChapter_dirtyRepair_keepsDirtyUntilWorldWriteSucceedsWithoutReembeddingStory(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：初始设定");
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of());
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        List<ChapterSummaryEntity> summaries = threeChapters();
        String collection = "novel-memory-" + storyDir.getFileName();
        String worldCollection = "novel-world-shared";
        service.indexAfterChapter(module(), storyDir, summaries.subList(0, 1), "shared");
        ArgumentCaptor<List<VectorPoint>> initialWorld = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).upsert(eq(worldCollection), initialWorld.capture());
        when(vectorStore.listPoints(worldCollection)).thenReturn(storedPoints(initialWorld.getValue()));
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：更新设定");
        doThrow(new IllegalStateException("第2章失败")).doNothing()
                .when(vectorStore).upsert(eq(collection), anyList());
        service.indexAfterChapter(module(), storyDir, summaries.subList(0, 2), "shared");
        assertTrue(indexDirty(storyDir));
        doThrow(new IllegalStateException("世界集合补偿失败")).doNothing()
                .when(vectorStore).upsert(eq(worldCollection), anyList());
        clearInvocations(vectorStore, embeddingGateway);

        service.indexAfterChapter(module(), storyDir, summaries, "shared");

        assertTrue(indexDirty(storyDir), "故事集合成功但世界集合失败时仍需保留 dirty");
        ArgumentCaptor<List<VectorPoint>> repairedStory = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).upsert(eq(collection), repairedStory.capture());
        when(vectorStore.listPoints(collection)).thenReturn(storedPoints(repairedStory.getValue()));
        clearInvocations(vectorStore, embeddingGateway);

        service.indexAfterChapter(module(), storyDir, summaries, "shared");

        verify(vectorStore, never()).upsert(eq(collection), anyList());
        ArgumentCaptor<List<String>> embedded = ArgumentCaptor.forClass(List.class);
        verify(embeddingGateway).embed(any(), embedded.capture());
        assertEquals(List.of("小说名称：更新设定"), embedded.getValue(), "重试只嵌入尚未更新的世界设定");
        verify(vectorStore).upsert(eq(worldCollection), anyList());
        assertFalse(indexDirty(storyDir));
        verify(vectorStore, never()).clear(anyString());
    }

    private List<StoredPoint> storedPoints(List<VectorPoint> points) {
        return points.stream().map(p -> StoredPoint.builder()
                .id((String) p.getId()).kind(p.getPayload().get("kind"))
                .storyId(p.getPayload().get("storyId"))
                .text(p.getPayload().get("text")).build()).toList();
    }

    @Test
    void worldBibleShrinkDeletesAllObsoleteChunksOfOnlyThisBook(@TempDir Path storyDir) throws Exception {
        Path bible = storyDir.resolve("story-bible.txt");
        Files.writeString(bible, "旧".repeat(60_000));
        String world = "novel-world-shared";
        var summary = threeChapters().subList(0, 1);
        service.rebuild(module(), storyDir, summary, "shared");
        ArgumentCaptor<List<VectorPoint>> points = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).upsert(eq(world), points.capture());
        var own = storedPoints(points.getValue());
        assertEquals(100, own.size());
        var stored = new ArrayList<>(own);
        stored.add(new StoredPoint("neighbor", "bible", "另一本小说", "different-story"));
        when(vectorStore.listPoints(world)).thenReturn(stored);
        Files.writeString(bible, "新设定");

        service.indexAfterChapter(module(), storyDir, summary, "shared");

        verify(vectorStore).delete(world, own.stream().map(StoredPoint::getId).toList());
        verify(vectorStore, never()).clear(world);
    }

    @Test
    void worldEmbeddingSwitchUsesNewCollectionAndCommitsLocalSignature(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "共享设定");
        var module = module();
        module.getEmbeddingApi().setModel("test-model");
        module.getEmbeddingApi().setDimensions(8);
        String oldWorld = service.worldCollectionOf(module, "shared");
        var summaries = threeChapters();
        service.indexAfterChapter(module, storyDir, summaries.subList(0, 1), "shared");
        module.getEmbeddingApi().setModel("test-model-2");
        String newWorld = service.worldCollectionOf(module, "shared");
        assertNotEquals(oldWorld, newWorld);

        service.indexAfterChapter(module, storyDir, summaries.subList(0, 2), "shared");
        verify(vectorStore).ensureCollection(newWorld, 8);
        verify(vectorStore, never()).clear(oldWorld);
        clearInvocations(vectorStore);

        service.indexAfterChapter(module, storyDir, summaries, "shared");

        verify(vectorStore, never()).clear(anyString());
        verify(vectorStore, never()).upsert(eq(newWorld), anyList());
    }

    private boolean indexDirty(Path storyDir) throws Exception {
        return com.alibaba.fastjson2.JSON.parseObject(Files.readString(
                storyDir.resolve("memory").resolve("embedding-index-meta.json"))).getBooleanValue("dirty");
    }

    @Test
    void indexChapter_writesOnlyTouchedLedgerEntries_andBibleOnlyWhenChanged(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：测试");
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of(
                new LedgerEntry("主角甲", "报名三班", 1, 1, null, null, false),
                new LedgerEntry("角色丁", "报名一班", 2, 2, null, null, false)));
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        List<ChapterSummaryEntity> summaries = threeChapters();
        service.indexChapter(module(), storyDir, summaries, 1, null);
        clearInvocations(vectorStore);

        service.indexChapter(module(), storyDir, summaries, 2, null);

        ArgumentCaptor<List<VectorPoint>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, times(1)).upsert(anyString(), captor.capture());
        List<VectorPoint> points = captor.getValue();
        List<String> ledgerNames = points.stream().filter(p -> "ledger".equals(p.getPayload().get("kind")))
                .map(p -> p.getPayload().get("name")).toList();
        assertEquals(List.of("角色丁"), ledgerNames,
                "只写本章提及过的账本条目：没提及的条目其已存点仍是最新状态，无需重写");
        assertEquals(1, points.stream().filter(p -> "chapter".equals(p.getPayload().get("kind"))).count());
        assertEquals(0, points.stream().filter(p -> "bible".equals(p.getPayload().get("kind"))).count(),
                "bible 未变更则不再逐章重嵌设定点");
    }

    /**
     * 核对口径必须只数**受管的点**。
     *
     * 卷方向点由卷生成路径维护，删除与对账都必须排除这些非受管点。
     * 不得用集合总数与受管期望数比较；卷点存在时不应触发额外写删或点数告警。
     */
    @Test
    void rebuildIndex_countIgnoresUnmanagedVolumePoints(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：测试");
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of());
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        List<ChapterSummaryEntity> summaries = threeChapters();
        // 先让集合内容与期望一致（空集合 → 全写）
        service.rebuildIndex(module(), storyDir, summaries, null);
        ArgumentCaptor<List<VectorPoint>> first = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).upsert(anyString(), first.capture());
        List<VectorPoint> desired = first.getValue();
        clearInvocations(vectorStore);

        // 集合现状 = 期望点集（文本一致）+ 一个卷方向点；总数比受管点数多 1
        List<StoredPoint> stored = new ArrayList<>();
        for (VectorPoint p : desired) {
            stored.add(StoredPoint.builder()
                    .id((String) p.getId())
                    .kind(p.getPayload().get("kind"))
                    .text(p.getPayload().get("text"))
                    .build());
        }
        stored.add(StoredPoint.builder().id("99999999-8888-7777-6666-555544443333")
                .kind("volume").text("第1卷《外门篇》：站稳外门").build());
        when(vectorStore.listPoints(anyString())).thenReturn(stored);
        when(vectorStore.count(anyString())).thenReturn((long) stored.size());

        service.rebuildIndex(module(), storyDir, summaries, null);

        // 卷点不该被删；受管点文本全一致 ⇒ 一个都不该重写
        verify(vectorStore, never()).delete(anyString(), anyList());
        verify(vectorStore, never()).upsert(anyString(), anyList());
    }

    /**
     * 回归：**改写已存在点不得被算成"新增"**。
     *
     * 实测 165 章回滚：日志报「应有受管点 518，实际 524」并给出"可能有漏写/漏删"的 WARN，
     * 而集合里受管点实测恰好 518（多出的 6 正是本次改写数）。旧式
     * {@code managedStored - toDelete + toWrite} 把"文本变了要重写"当成"新增了一个点"，
     * 每次回滚都虚增「改写条数」个点——必现误报会训练人忽略这条 WARN。
     *
     * 本用例只断言行为：改写场景下集合点数不变，因此不应产生任何"点数不符"的告警。
     * 通过 logback 捕获日志验证（不依赖返回值）。
     */
    @Test
    void rebuildIndex_rewriteOnly_doesNotInflateManagedCount(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：测试");
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of());
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        List<ChapterSummaryEntity> summaries = threeChapters();
        service.indexChapter(module(), storyDir, summaries, 1, null);
        clearInvocations(vectorStore);

        // 先拿"应有"点集
        service.rebuildIndex(module(), storyDir, summaries, null);
        ArgumentCaptor<List<VectorPoint>> first = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).upsert(anyString(), first.capture());
        List<VectorPoint> desired = first.getValue();
        clearInvocations(vectorStore);

        // 集合现状：点数与期望完全相同，但**其中一个点的文本过时**（回滚导致的状态回退）
        List<StoredPoint> stored = new ArrayList<>();
        boolean marked = false;
        for (VectorPoint p : desired) {
            boolean stale = !marked;
            if (stale) {
                marked = true;
            }
            stored.add(StoredPoint.builder()
                    .id((String) p.getId())
                    .kind(p.getPayload().get("kind"))
                    .text(stale ? "过时文本" : p.getPayload().get("text"))
                    .build());
        }
        when(vectorStore.listPoints(anyString())).thenReturn(stored);
        // 集合总数 = 受管点数（无卷点）：改写不改变总数
        when(vectorStore.count(anyString())).thenReturn((long) stored.size());

        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(StoryMemoryService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            service.rebuildIndex(module(), storyDir, summaries, null);
        } finally {
            logger.detachAppender(appender);
        }

        // 只改写了 1 个点，点数不变 ⇒ 不得出现"受管点数不符"告警
        boolean mismatchWarned = appender.list.stream()
                .anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN
                        && e.getFormattedMessage().contains("受管点数不符"));
        assertTrue(!mismatchWarned,
                "改写已存在点不得被算成新增（否则每次回滚都误报点数不符）："
                        + appender.list.stream().map(e -> e.getFormattedMessage()).toList());
    }

    @Test
    void rebuild_doesNotClearSharedWorldCollectionAndOnlyUpdatesOwnStoryPoints(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：测试书\n世界观：共世设定");
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of());
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        List<ChapterSummaryEntity> summaries = threeChapters();

        // 写下旧签名，触发 needsRebuild=true 进入 rebuild()
        Files.createDirectories(storyDir.resolve("memory"));
        Files.writeString(storyDir.resolve("memory/embedding-index-meta.json"),
                "{\"signature\":\"old-signature\",\"schemaVersion\":1}");

        service.rebuild(module(), storyDir, summaries, "shared-world");

        verify(vectorStore).clear("novel-memory-" + storyDir.getFileName());
        verify(vectorStore, never()).clear("novel-world-shared-world");
        verify(vectorStore).upsert(eq("novel-world-shared-world"), anyList());
    }

    @Test
    void rebuild_doesNotClearExistingCollectionWhenEmbeddingFails(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：测试");
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of());
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        Files.createDirectories(storyDir.resolve("memory"));
        Files.writeString(storyDir.resolve("memory/embedding-index-meta.json"), "{\"signature\":\"old-sig\"}");
        when(embeddingGateway.embed(any(), anyList())).thenThrow(new IllegalStateException("远程嵌入超时"));

        service.rebuild(module(), storyDir, threeChapters(), null);

        verify(vectorStore, never()).clear(anyString());
        verify(vectorStore, never()).upsert(anyString(), anyList());
        assertEquals("old-sig", com.alibaba.fastjson2.JSON.parseObject(
                Files.readString(storyDir.resolve("memory/embedding-index-meta.json"))).getString("signature"));
    }

    @Test
    void rebuildAndRollbackRejectAnUnconfiguredDimensionChange(@TempDir Path storyDir) {
        String collection = "novel-memory-" + storyDir.getFileName();
        when(vectorStore.collectionDimensions(collection)).thenReturn(4);
        when(vectorStore.count(collection)).thenReturn(1L);

        service.rebuild(module(), storyDir, threeChapters(), null);
        service.rebuildIndex(module(), storyDir, threeChapters(), null);

        verify(embeddingGateway, times(2)).embedResolved(any(), anyList());
        verify(vectorStore, never()).clear(collection);
        verify(vectorStore, never()).upsert(eq(collection), anyList());
        verify(vectorStore, never()).delete(eq(collection), anyList());
    }

    @Test
    void retrieveRejectsDimensionSwitchAndAllowsRebuildWithSameDimensions(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "小说名称：测试");
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of());
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        List<ChapterSummaryEntity> summaries = threeChapters().subList(0, 2);
        var manuscript = new cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript(1, "一", "甲");
        summaries.get(0).setManuscriptHash(manuscript.hash());
        var m = module();
        m.getEmbeddingApi().setModel("emb-v1");
        m.getEmbeddingApi().setDimensions(8);
        service.indexAfterChapter(m, storyDir, summaries, null);
        String collection = "novel-memory-" + storyDir.getFileName();
        when(vectorStore.collectionDimensions(collection)).thenReturn(8);
        clearInvocations(vectorStore, embeddingGateway);

        var repo = mock(cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.class);
        when(repo.readChapterSummaries(storyDir)).thenReturn(summaries);
        when(repo.readChapter(storyDir, 1)).thenReturn(manuscript.toChapter());
        org.springframework.test.util.ReflectionTestUtils.setField(service, "storyRepository", repo);
        m.getEmbeddingApi().setDimensions(4);
        var degraded = service.retrieveWithOutcome(m, storyDir, "检索线索", null, null);
        assertTrue(degraded.degraded());
        verify(vectorStore, never()).clear(collection);
        verify(embeddingGateway, never()).embed(any(), anyList());
        verify(vectorStore, never()).search(anyString(), any(), anyInt());

        m.getEmbeddingApi().setDimensions(8);
        m.getEmbeddingApi().setModel("emb-v2");
        when(vectorStore.search(anyString(), any(), anyInt())).thenReturn(List.of(
                ScoredVectorPoint.builder().id("stale").score(0.99).payload(Map.of("kind", "chapter", "storyId", storyDir.getFileName().toString(), "chapterNo", "1", "text", "第1章《一》：旧章脏片段", "manuscriptHash", manuscript.hash())).build(),
                ScoredVectorPoint.builder().id("p1").score(0.9).payload(Map.of("kind", "chapter", "storyId", storyDir.getFileName().toString(), "chapterNo", "1", "text", "第1章《一》：甲", "manuscriptHash", manuscript.hash())).build()));

        var recovered = service.retrieveWithOutcome(m, storyDir, "检索线索", null, null);
        assertFalse(recovered.degraded());
        assertEquals(1, recovered.hits().size());
        assertTrue(recovered.hits().get(0).text().contains("甲"));
        assertFalse(recovered.hits().get(0).text().contains("旧章脏片段"));
        verify(vectorStore).clear(collection);
    }

    @Test
    void clearingWorldIdDeletesOldWorldPoints_andWorldDeletionClearsOnlyWorldPointer(@TempDir Path storyDir) throws Exception {
        Files.writeString(storyDir.resolve("story-bible.txt"), "共享世界观内容");
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of());
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        var summaries = threeChapters().subList(0, 1);
        service.indexAfterChapter(module(), storyDir, summaries, "world-a");
        ArgumentCaptor<List<VectorPoint>> cap = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).upsert(eq("novel-world-world-a"), cap.capture());
        String worldPointId = (String) cap.getValue().get(0).getId();

        // 管理页删世界集合后清掉 worldCollection 但保留 signature
        String prevSig = com.alibaba.fastjson2.JSON.parseObject(
                Files.readString(storyDir.resolve("memory/embedding-index-meta.json"))).getString("signature");
        service.markWorldCollectionDeleted(storyDir, "novel-world-world-a");
        var metaAfterDrop = com.alibaba.fastjson2.JSON.parseObject(
                Files.readString(storyDir.resolve("memory/embedding-index-meta.json")));
        assertEquals(prevSig, metaAfterDrop.getString("signature"));
        assertEquals(null, metaAfterDrop.getString("worldCollection"));

        // 恢复世界记录后清空 bible 与 worldId：旧世界中的本书点应被清除
        service.indexAfterChapter(module(), storyDir, threeChapters().subList(0, 2), "world-a");
        when(vectorStore.listPoints("novel-world-world-a")).thenReturn(List.of(
                StoredPoint.builder().id(worldPointId).kind("bible").storyId(storyDir.getFileName().toString()).text("共享世界观内容").build(),
                StoredPoint.builder().id("other-book").kind("bible").storyId("another-book").text("他书").build()));
        Files.writeString(storyDir.resolve("story-bible.txt"), "");
        service.indexAfterChapter(module(), storyDir, threeChapters(), null);
        verify(vectorStore).delete("novel-world-world-a", List.of(worldPointId));

        // 规范化 worldId 前后空格与 baseUrl 尾随斜杠
        var m1 = module();
        m1.getEmbeddingApi().setBaseUrl("https://api.example.com/v1/");
        m1.getEmbeddingApi().setModel("m1");
        var m2 = module();
        m2.getEmbeddingApi().setBaseUrl("https://api.example.com/v1");
        m2.getEmbeddingApi().setModel("m1");
        assertEquals(service.worldCollectionOf(m2, "shared"), service.worldCollectionOf(m1, " shared "));
    }

    @Test
    void embeddingAuthRequiresStatusOrCredentialEvidence() {
        for (String message : List.of("401", "403 - denied", "HTTP 401", "status code: 403",
                "invalid_api_key", "Incorrect API key provided", "Authentication failed")) {
            assertTrue(StoryMemoryService.isEmbeddingAuthFailure(new RuntimeException(message)), message);
        }
        for (String message : List.of("novel-memory-20260401-story-0001", "novel-memory-story-403",
                "向量集合已固定为 401 维，当前为 403 维", "HTTP 500 - request 403", "request id 40123")) {
            assertFalse(StoryMemoryService.isEmbeddingAuthFailure(new RuntimeException(message)), message);
        }
        assertTrue(StoryMemoryService.isEmbeddingAuthFailure(new RuntimeException("wrapped",
                new HttpClientErrorException(HttpStatus.FORBIDDEN))));
        assertFalse(StoryMemoryService.isEmbeddingAuthFailure(new RuntimeException("HTTP 401",
                new HttpClientErrorException(HttpStatus.BAD_REQUEST, "request 403"))));
    }

    @Test
    void vectorStoreDenialDoesNotDisableEmbedding(@TempDir Path storyDir) {
        var module = configuredEmbeddingModule();
        when(vectorStore.count(anyString())).thenThrow(new HttpClientErrorException(HttpStatus.FORBIDDEN))
                .thenReturn(1L);
        service.searchMiniArcPassages(module, storyDir, "查询", 2, 1);
        service.searchMiniArcPassages(module, storyDir, "查询", 2, 1);
        verify(embeddingGateway).embedResolved(any(), anyList());
    }

    @Test
    void embeddingDenialStopsFurtherSearchAndIndexing(@TempDir Path storyDir) {
        var module = configuredEmbeddingModule();
        when(vectorStore.count(anyString())).thenReturn(1L);
        doThrow(new RuntimeException("wrapped", new HttpClientErrorException(HttpStatus.UNAUTHORIZED)))
                .when(embeddingGateway).embedResolved(any(), anyList());
        service.searchMiniArcPassages(module, storyDir, "查询", 2, 1);
        service.searchMiniArcPassages(module, storyDir, "查询", 2, 1);
        service.indexChapter(module, storyDir, threeChapters(), 1, null);
        verify(embeddingGateway).embedResolved(any(), anyList());
        verify(vectorStore).count(anyString());
    }

    private StoryVO.Module configuredEmbeddingModule() {
        var module = module();
        module.getEmbeddingApi().setBaseUrl("https://example.invalid");
        module.getEmbeddingApi().setModel("test");
        module.getEmbeddingApi().setApiKey("test-key");
        return module;
    }

    @Test
    void indexChapterFusesRepeatedAuthFailuresUntilKeyChanges(@TempDir Path tempDir) throws Exception {
        Path storyDir = Files.createDirectories(tempDir.resolve("20261225-story-0001"));
        Files.createDirectories(storyDir.resolve("memory"));
        when(chapterMemoryService.buildCharacterLedger(anyList())).thenReturn(List.of());
        when(chapterMemoryService.buildLedger(anyList(), any())).thenReturn(List.of());
        when(embeddingGateway.embed(any(), anyList()))
                .thenThrow(new RuntimeException("401 - Incorrect API key provided (invalid_api_key)"));

        var bad = module();
        bad.getEmbeddingApi().setApiKey("sk-bad-key");
        var summaries = threeChapters();
        service.indexChapter(bad, storyDir, summaries, 1, null);
        service.indexChapter(bad, storyDir, summaries, 2, null);
        service.indexChapter(bad, storyDir, summaries, 3, null);
        verify(embeddingGateway, times(1)).embed(any(), anyList());

        // 更换密钥后自动解除熔断恢复索引
        org.mockito.Mockito.doAnswer(inv -> {
            List<String> texts = inv.getArgument(1);
            return texts.stream().map(t -> new float[8]).toList();
        }).when(embeddingGateway).embed(any(), anyList());
        var good = module();
        good.getEmbeddingApi().setApiKey("sk-good-key");
        service.indexChapter(good, storyDir, summaries, 3, null);
        verify(embeddingGateway, times(2)).embed(any(), anyList());
    }
}
