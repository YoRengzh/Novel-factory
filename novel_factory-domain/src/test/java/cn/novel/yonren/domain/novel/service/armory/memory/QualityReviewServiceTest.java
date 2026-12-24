package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.config.QualityReviewProperties;
import cn.novel.yonren.types.enums.ModelScene;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 全书质量评分测试：
 * 抽样均匀性、按窗口触发的门禁、趋势行内容、以及**全程 fail-soft**（模型异常/输出不可解析都不得抛出）。
 */
class QualityReviewServiceTest {

    private LlmGateway llmGateway;
    private IStoryRepository storyRepository;
    private QualityReviewProperties properties;

    private final Path storyDir = Paths.get("docs/workspace/stories/20260927-story-0001");

    /** 模型输出不带 chapterNo：顺带覆盖"单章调用时回填章号"的容错分支 */
    private static final String REVIEW_JSON = "{\"reviews\":[{\"personaConsistency\":8,\"prose\":6,"
            + "\"dialogue\":6,\"expectation\":6,\"payoff\":6,\"problems\":[\"第3段空转\"],"
            + "\"highlight\":\"旧茶缸那一脚\"}]}";

    @BeforeEach
    void setUp() {
        llmGateway = mock(LlmGateway.class);
        storyRepository = mock(IStoryRepository.class);
        properties = new QualityReviewProperties();
        properties.setEnabled(true);
        properties.setIntervalChapters(10);
        properties.setSampleSize(3);
        properties.setRubricVersion("v1");
    }

    private QualityReviewService service() {
        return new QualityReviewService(llmGateway, storyRepository, properties);
    }

    private StoryVO storyVO() {
        StoryVO vo = new StoryVO();
        vo.setModule(new StoryVO.Module());
        return vo;
    }

    // ------------------------------------------------------------------ 抽样

    /** 首尾必取，中间名额给机械最差章，避免均匀三点抽样错过内部不达标章 */
    @Test
    void sampleChapters_middleSlotGoesToMechanicalWorst() {
        List<Integer> all = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            all.add(i);
        }
        Map<Integer, ChapterSummaryEntity> metrics = new HashMap<>();
        for (int i = 1; i <= 10; i++) {
            metrics.put(i, ChapterSummaryEntity.builder()
                    .chapterNo(i).validChars(i == 8 ? 1055 : 2000).build());
        }

        List<Integer> picked = QualityReviewService.sampleChapters(all, 3, metrics);

        assertEquals(List.of(1, 8, 10), picked, "中间名额必须换成机械最差章（108 章案例）");
    }

    @Test
    void sampleChapters_fallsBackToEvenWhenMetricsMissing() {
        List<Integer> all = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            all.add(i);
        }

        assertEquals(List.of(1, 6, 10), QualityReviewService.sampleChapters(all, 3, Map.of()),
                "指标全缺失（老数据窗）回退等距，与旧口径兼容");
    }

    @Test
    void sampleChapters_smallWindowTakesAll() {
        Map<Integer, ChapterSummaryEntity> metrics = new HashMap<>();
        metrics.put(2, ChapterSummaryEntity.builder().chapterNo(2).validChars(100).build());
        assertEquals(List.of(1, 2, 3), QualityReviewService.sampleChapters(List.of(1, 2, 3), 5, metrics));
        assertEquals(List.of(1), QualityReviewService.sampleChapters(List.of(1, 2, 3), 1, metrics));
        assertTrue(QualityReviewService.sampleChapters(List.of(), 3, metrics).isEmpty());
    }

    // ------------------------------------------------------------- 触发门禁

    @Test
    void skipsWhenChapterNotOnIntervalBoundary() throws Exception {
        assertDoesNotThrow(() -> service().reviewWindow(storyDir, storyVO(), List.of(), 9));

        verify(llmGateway, never()).complete(any(), any());
        verify(storyRepository, never()).appendQualityTrend(any(), anyString());
        // 未到窗口边界时连章节清单都不该读（避免每章一次无谓 IO）
        verify(storyRepository, never()).readChapterNumbers(any());
    }

    @Test
    void skipsWhenDisabled() throws Exception {
        properties.setEnabled(false);

        assertDoesNotThrow(() -> service().reviewWindow(storyDir, storyVO(), List.of(), 10));

        verify(llmGateway, never()).complete(any(), any());
        verify(storyRepository, never()).appendQualityTrend(any(), anyString());
    }

    // ------------------------------------------------------------- 趋势行

    @Test
    void writesTrendLineWithScoresAndMechanicalMetrics() throws Exception {
        when(storyRepository.readChapterNumbers(storyDir)).thenReturn(numbers(1, 10));
        when(storyRepository.readChapter(eq(storyDir), anyInt()))
                .thenAnswer(inv -> ChapterContentEntity.builder()
                        .chapterNo(inv.getArgument(1))
                        .title("第" + inv.getArgument(1) + "章")
                        .content("正文内容".repeat(50))
                        .build());
        when(llmGateway.complete(any(), any())).thenReturn(REVIEW_JSON);

        service().reviewWindow(storyDir, storyVO(), summaries(), 10);

        ArgumentCaptor<String> line = ArgumentCaptor.forClass(String.class);
        verify(storyRepository).appendQualityTrend(eq(storyDir), line.capture());
        JSONObject row = JSON.parseObject(line.getValue());

        assertEquals("v1", row.getString("rubricVersion"), "量表版本必须随行落盘，否则趋势线会混两把尺子");
        assertEquals(1, row.getIntValue("windowStart"));
        assertEquals(10, row.getIntValue("windowEnd"));
        // 中间名额给机械最差章（夹具里第 4 章 validChars 最低）——均匀三点会系统性错过内部坏章
        assertEquals(List.of(1, 4, 10), row.getJSONArray("sampledChapters").toJavaList(Integer.class));
        assertEquals(3, row.getJSONArray("samples").size());
        // 模型漏填章号时应回填为本次评分的章号（否则该样本无法归因到具体章节）
        assertEquals(1, row.getJSONArray("samples").getJSONObject(0).getIntValue("chapterNo"));
        assertEquals(4, row.getJSONArray("samples").getJSONObject(1).getIntValue("chapterNo"),
                "第二个样本是机械最差章（夹具里第 4 章 validChars 最低）");
        assertEquals(10, row.getJSONArray("samples").getJSONObject(2).getIntValue("chapterNo"));

        JSONObject avg = row.getJSONObject("avg");
        assertEquals(8.0, avg.getDoubleValue("personaConsistency"), 0.001);
        assertEquals(6.4, row.getDoubleValue("overall"), 0.001, "综合分=五维等权平均");

        JSONObject mech = row.getJSONObject("mechanical");
        assertEquals(10, mech.getIntValue("chapterCount"));
        assertEquals(1369, mech.getIntValue("minValidChars"));
        assertEquals(1936.9, mech.getDoubleValue("avgValidChars"), 0.001, "其余 9 章 2000 字 + 1 章 1369 字");
        assertEquals(1L, mech.getLongValue("chaptersBelow1500"));
        assertEquals(0.5, mech.getDoubleValue("avgDialogueRatio"), 0.001);

        ArgumentCaptor<LlmCall> call = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway, times(3)).complete(any(), call.capture());
        assertEquals(ModelScene.QUALITY_REVIEW, call.getValue().getScene(),
                "必须走独立场景，成本与效果才能单独核算");
        assertTrue(call.getValue().getLabel().startsWith("quality-review-第"));
    }

    @Test
    void windowIsClampedToExistingChapters() throws Exception {
        // 续写场景：窗口 1-10，但目录里只有 6-10 章（前段在上一批且未落在本目录）
        when(storyRepository.readChapterNumbers(storyDir)).thenReturn(numbers(6, 10));
        when(storyRepository.readChapter(eq(storyDir), anyInt()))
                .thenAnswer(inv -> ChapterContentEntity.builder()
                        .chapterNo(inv.getArgument(1)).content("正文".repeat(80)).build());
        when(llmGateway.complete(any(), any())).thenReturn(REVIEW_JSON);

        service().reviewWindow(storyDir, storyVO(), List.of(), 10);

        ArgumentCaptor<String> line = ArgumentCaptor.forClass(String.class);
        verify(storyRepository).appendQualityTrend(eq(storyDir), line.capture());
        List<Integer> sampled = JSON.parseObject(line.getValue())
                .getJSONArray("sampledChapters").toJavaList(Integer.class);
        assertEquals(List.of(6, 8, 10), sampled, "只在真实存在的章节里抽样");
    }

    // ------------------------------------------------------------- fail-soft

    @Test
    void failsSoftWhenModelThrows() throws Exception {
        when(storyRepository.readChapterNumbers(storyDir)).thenReturn(numbers(1, 10));
        when(storyRepository.readChapter(eq(storyDir), anyInt()))
                .thenReturn(ChapterContentEntity.builder().content("正文".repeat(80)).build());
        when(llmGateway.complete(any(), any())).thenThrow(new RuntimeException("上游 524"));

        assertDoesNotThrow(() -> service().reviewWindow(storyDir, storyVO(), List.of(), 10),
                "评分失败不得反噬生成主流程");
        verify(storyRepository, never()).appendQualityTrend(any(), anyString());
    }

    @Test
    void failsSoftWhenOutputUnparsable() throws Exception {
        when(storyRepository.readChapterNumbers(storyDir)).thenReturn(numbers(1, 10));
        when(storyRepository.readChapter(eq(storyDir), anyInt()))
                .thenReturn(ChapterContentEntity.builder().content("正文".repeat(80)).build());
        when(llmGateway.complete(any(), any())).thenReturn("这不是 JSON");

        assertDoesNotThrow(() -> service().reviewWindow(storyDir, storyVO(), List.of(), 10));
        verify(storyRepository, never()).appendQualityTrend(any(), anyString());
    }

    @Test
    void failsSoftWhenTrendWriteThrows() throws Exception {
        when(storyRepository.readChapterNumbers(storyDir)).thenReturn(numbers(1, 10));
        when(storyRepository.readChapter(eq(storyDir), anyInt()))
                .thenReturn(ChapterContentEntity.builder().content("正文".repeat(80)).build());
        when(llmGateway.complete(any(), any())).thenReturn(REVIEW_JSON);
        org.mockito.Mockito.doThrow(new java.io.IOException("磁盘只读"))
                .when(storyRepository).appendQualityTrend(any(), anyString());

        assertDoesNotThrow(() -> service().reviewWindow(storyDir, storyVO(), List.of(), 10));
    }

    @Test
    void skipsWhenNoChapterInWindow() throws Exception {
        when(storyRepository.readChapterNumbers(storyDir)).thenReturn(numbers(1, 4));

        service().reviewWindow(storyDir, storyVO(), List.of(), 10);

        verify(llmGateway, never()).complete(any(), any());
        verify(storyRepository, never()).appendQualityTrend(any(), anyString());
    }

    @Test
    void skipsWhenModuleMissing() throws Exception {
        assertDoesNotThrow(() -> service().reviewWindow(storyDir, new StoryVO(), List.of(), 10));

        verify(llmGateway, never()).complete(any(), any());
    }
    // ------------------------------------------------------------------ 工具

    private List<Integer> numbers(int from, int to) {
        List<Integer> list = new ArrayList<>();
        for (int i = from; i <= to; i++) {
            list.add(i);
        }
        return list;
    }

    /** 10 章摘要夹具：第 4 章有效字数 1369，用于模拟不达标章；对白比统一 0.5 */
    private List<ChapterSummaryEntity> summaries() {
        List<ChapterSummaryEntity> list = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            list.add(ChapterSummaryEntity.builder()
                    .chapterNo(i)
                    .validChars(i == 4 ? 1369 : 2000)
                    .dialogueRatio(0.5)
                    .build());
        }
        return list;
    }

    @Test
    void trendLineIsStrictJson() throws Exception {
        when(storyRepository.readChapterNumbers(storyDir)).thenReturn(numbers(1, 10));
        when(storyRepository.readChapter(eq(storyDir), anyInt()))
                .thenReturn(ChapterContentEntity.builder().content("正文".repeat(80)).build());
        when(llmGateway.complete(any(), any())).thenReturn(REVIEW_JSON);

        service().reviewWindow(storyDir, storyVO(), summaries(), 10);

        ArgumentCaptor<String> line = ArgumentCaptor.forClass(String.class);
        verify(storyRepository).appendQualityTrend(eq(storyDir), line.capture());
        // 趋势文件是给分析脚本/jq 读的，必须是严格合法 JSON（同类缺陷见 job-status.json 的整数键问题）
        assertNotNull(new com.fasterxml.jackson.databind.ObjectMapper().readTree(line.getValue()));
    }

    // ==================== 主观分与机械指标的背离自检 ====================

    /** 模型给 dialogue=8（优秀档）的那版输出 */
    private static final String REVIEW_JSON_DIALOGUE_8 = "{\"reviews\":[{\"personaConsistency\":8,\"prose\":8,"
            + "\"dialogue\":8,\"expectation\":8,\"payoff\":8,\"problems\":[],\"highlight\":\"旧茶缸那一脚\"}]}";

    /** 第 10 章机械判对白坍缩（9 轮 / 2066 字 = 4.4 次/千字，低于劣化线 6.0），其余章正常 */
    private List<ChapterSummaryEntity> summariesWithCollapsedDialogue() {
        List<ChapterSummaryEntity> list = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            ChapterSummaryEntity summary = ChapterSummaryEntity.builder()
                    .chapterNo(i)
                    .validChars(i == 10 ? 2066 : 2000)
                    .dialogueRatio(i == 10 ? 0.17 : 0.5)
                    .dialogueUtterances(i == 10 ? 9 : 40)
                    .build();
            list.add(summary);
        }
        return list;
    }

    /**
     * 背离必须留痕：机械判对白坍缩、主观却给 8 分以上。
     *
     * 同一章的主观评分与机械指标给出相反结论时必须落盘，
     * 防止把缺乏分辨力的主观读数直接用于规划层调整。
     */
    @Test
    void divergenceBetweenSubjectiveAndMechanical_isRecorded() throws Exception {
        when(storyRepository.readChapterNumbers(storyDir)).thenReturn(numbers(1, 10));
        when(storyRepository.readChapter(eq(storyDir), anyInt()))
                .thenReturn(ChapterContentEntity.builder().content("正文".repeat(80)).build());
        when(llmGateway.complete(any(), any())).thenReturn(REVIEW_JSON_DIALOGUE_8);

        service().reviewWindow(storyDir, storyVO(), summariesWithCollapsedDialogue(), 10);

        ArgumentCaptor<String> line = ArgumentCaptor.forClass(String.class);
        verify(storyRepository).appendQualityTrend(eq(storyDir), line.capture());
        JSONArray divergences = JSON.parseObject(line.getValue()).getJSONArray("divergences");

        assertEquals(1, divergences.size(), "只有第 10 章机械与主观打架：" + line.getValue());
        assertEquals(10, divergences.getJSONObject(0).getIntValue("chapterNo"));
        assertEquals("dialogue", divergences.getJSONObject(0).getString("dimension"));
        assertEquals(8, divergences.getJSONObject(0).getIntValue("subjective"));
    }

    /** 两把尺子一致时不产生背离行（正常态不该刷噪声） */
    @Test
    void noDivergenceWhenBothRulersAgree() throws Exception {
        when(storyRepository.readChapterNumbers(storyDir)).thenReturn(numbers(1, 10));
        when(storyRepository.readChapter(eq(storyDir), anyInt()))
                .thenReturn(ChapterContentEntity.builder().content("正文".repeat(80)).build());
        when(llmGateway.complete(any(), any())).thenReturn(REVIEW_JSON_DIALOGUE_8);

        // 机械侧全部健康（40 轮 / 2000 字 = 20 次/千字）
        service().reviewWindow(storyDir, storyVO(), summaries(), 10);

        ArgumentCaptor<String> line = ArgumentCaptor.forClass(String.class);
        verify(storyRepository).appendQualityTrend(eq(storyDir), line.capture());
        assertEquals(0, JSON.parseObject(line.getValue()).getJSONArray("divergences").size());
    }

    // ==================== 读回：最新一窗读数（体检层消费） ====================

    /** 只取末行；解析不出来返回 null（宁可不报，也不要造一个 0 分出来） */
    @Test
    void latestSnapshot_parsesLastLineAndFailsSoft() {
        assertNull(QualityReviewService.latestSnapshot(null));
        assertNull(QualityReviewService.latestSnapshot(List.of()));
        assertNull(QualityReviewService.latestSnapshot(List.of("不是 JSON")));

        String first = "{\"windowStart\":1,\"windowEnd\":10,\"overall\":7.9,\"avg\":{\"dialogue\":8.0}}";
        String last = "{\"windowStart\":91,\"windowEnd\":100,\"overall\":7.4,\"avg\":{\"dialogue\":7.5},"
                + "\"divergences\":[{\"chapterNo\":96,\"dimension\":\"dialogue\",\"subjective\":8,"
                + "\"mechanicalDensity\":4.4,\"degradedLine\":6.0}]}";

        QualityReviewService.QualitySnapshot snapshot = QualityReviewService.latestSnapshot(List.of(first, last));

        assertNotNull(snapshot);
        assertEquals(91, snapshot.windowStart(), "末行为最新窗口");
        assertEquals(100, snapshot.windowEnd());
        assertEquals(7.4, snapshot.overall(), 0.001);
        assertEquals(7.5, snapshot.avg().get("dialogue"), 0.001);
        assertEquals(1, snapshot.divergences().size());
        assertTrue(snapshot.divergences().get(0).contains("第96章"), snapshot.divergences().toString());
    }

    @Test
    void latestSnapshot_fallsBackToPreviousLineWhenLastLineCorrupted() {
        String valid = "{\"windowStart\":81,\"windowEnd\":90,\"overall\":8.2,\"avg\":{\"dialogue\":8.5}}";
        String corrupted = "{\"windowStart\":91,\"windowEnd\":";

        QualityReviewService.QualitySnapshot snapshot =
                QualityReviewService.latestSnapshot(List.of(valid, corrupted));

        assertNotNull(snapshot);
        assertEquals(81, snapshot.windowStart());
        assertEquals(90, snapshot.windowEnd());
        assertEquals(8.2, snapshot.overall(), 0.001);
    }

    @Test
    void persistedSampleHashBindsFullManuscriptActuallySentForReview() throws Exception {
        ChapterContentEntity original = finalChapter(10, "原终稿", "相同开头" + "后半段内容甲".repeat(15));
        ChapterContentEntity edited = finalChapter(10, "原终稿", "相同开头" + "后半段内容乙".repeat(15));
        properties.setMaxChapterChars(4);
        when(storyRepository.readChapterNumbers(storyDir)).thenReturn(List.of(10));
        when(storyRepository.readChapter(storyDir, 10)).thenReturn(original, edited);
        // 评分输出里的伪造哈希不能进入文件，代码须绑定本次实际读取的完整原稿。
        when(llmGateway.complete(any(), any())).thenReturn(REVIEW_JSON.replace("\"payoff\":6,",
                "\"payoff\":6,\"manuscriptHash\":\"model-supplied\","));
        QualityReviewService service = service();
        service.reviewWindow(storyDir, storyVO(), List.of(), 10);

        ArgumentCaptor<String> line = ArgumentCaptor.forClass(String.class);
        verify(storyRepository).appendQualityTrend(eq(storyDir), line.capture());
        JSONObject sample = JSON.parseObject(line.getValue()).getJSONArray("samples").getJSONObject(0);
        assertEquals(ChapterManuscript.of(original).hash(), sample.getString("manuscriptHash"));
        ArgumentCaptor<LlmCall> call = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), call.capture());
        assertFalse(call.getValue().getUserPrompt().contains("后半段内容甲"));

        when(storyRepository.readQualityTrend(storyDir)).thenReturn(List.of(line.getValue()));
        assertEquals("", service.planningFeedback(storyDir, 11), "只改未送评的后半段也不能沿用旧评分");
        verify(llmGateway, times(1)).complete(any(), any());
    }

    @Test
    void reviewRejectsExplicitlyWrongModelChapterNumber() throws Exception {
        when(storyRepository.readChapterNumbers(storyDir)).thenReturn(List.of(10));
        when(storyRepository.readChapter(storyDir, 10)).thenReturn(finalChapter(10, "原终稿", "甲"));
        when(llmGateway.complete(any(), any())).thenReturn(REVIEW_JSON.replace("\"payoff\":6,",
                "\"payoff\":6,\"chapterNo\":11,"));
        service().reviewWindow(storyDir, storyVO(), List.of(), 10);
        verify(storyRepository, never()).appendQualityTrend(any(), anyString());
    }

    @Test
    void planningFeedbackUsesLargestEligibleChapterEndNotAppendOrder() throws Exception {
        ChapterContentEntity newest = finalChapter(20, "可信窗口", "第20章正文");
        ChapterContentEntity older = finalChapter(10, "较老窗口", "第10章正文");
        ChapterContentEntity edge = finalChapter(21, "正要规划的章", "不能反哺的未来正文");
        when(storyRepository.readChapter(storyDir, 20)).thenReturn(newest);
        when(storyRepository.readQualityTrend(storyDir)).thenReturn(List.of(
                feedbackRow(11, 20, List.of(feedbackSample(newest, 5, "结案还停在口头约定"))),
                feedbackRow(21, 21, List.of(feedbackSample(edge, 3, "未来问题"))),
                feedbackRow(1, 10, List.of(feedbackSample(older, 4, "较老窗问题"))),
                "{\"windowStart\":31,\"windowEnd\":"));

        String feedback = service().planningFeedback(storyDir, 21);
        assertTrue(feedback.contains("第11–20章，实评1章"), feedback);
        assertTrue(feedback.contains("结案还停在口头约定"));
        assertFalse(feedback.contains("未来问题"));
        assertFalse(feedback.contains("较老窗问题"));
        verify(storyRepository, never()).readChapter(storyDir, 21);
        verify(storyRepository, never()).readChapter(storyDir, 11); // sampledChapters 不是实际评分样本
        verify(llmGateway, never()).complete(any(), any());
        verify(storyRepository, never()).appendQualityTrend(any(), anyString());
    }

    @Test
    void planningFeedbackRejectsWholeWindowWhenAnyScoredManuscriptVersionIsStale() throws Exception {
        ChapterContentEntity original = finalChapter(20, "编辑前标题", "未改的正文");
        ChapterContentEntity changed = finalChapter(20, "编辑后标题", "未改的正文");
        ChapterContentEntity unchanged = finalChapter(17, "同窗未修改", "第17章正文");
        ChapterContentEntity older = finalChapter(10, "旧窗终稿", "第10章正文");
        when(storyRepository.readChapter(storyDir, 20)).thenReturn(changed);
        when(storyRepository.readChapter(storyDir, 17)).thenReturn(unchanged);
        when(storyRepository.readChapter(storyDir, 10)).thenReturn(older);
        when(storyRepository.readQualityTrend(storyDir)).thenReturn(List.of(
                feedbackRow(1, 10, List.of(feedbackSample(older, 6, "可靠旧窗诊断"))),
                feedbackRow(11, 20, List.of(feedbackSample(unchanged, 4, "同窗仍有效的样本"),
                        feedbackSample(original, 5, "标题已改的历史样本")))));

        String feedback = service().planningFeedback(storyDir, 21);
        assertTrue(feedback.contains("可靠旧窗诊断"), feedback);
        assertFalse(feedback.contains("同窗仍有效的样本"));
        assertFalse(feedback.contains("标题已改的历史样本"));
    }

    @Test
    void planningFeedbackNeverBacktracksFromLatestReliableHealthyWindow() throws Exception {
        ChapterContentEntity healthy = finalChapter(20, "达标终稿", "第20章正文");
        ChapterContentEntity older = finalChapter(10, "旧窗终稿", "第10章正文");
        when(storyRepository.readChapter(storyDir, 20)).thenReturn(healthy);
        when(storyRepository.readQualityTrend(storyDir)).thenReturn(List.of(
                feedbackRow(1, 10, List.of(feedbackSample(older, 5, "旧问题"))),
                feedbackRow(11, 20, List.of(feedbackSample(healthy, 7, "新窗正好达标")))));

        assertEquals("", service().planningFeedback(storyDir, 21));
        verify(storyRepository, never()).readChapter(storyDir, 10);
    }

    @Test
    void planningFeedbackLegacyAndReadErrorsReturnEmptyButLegacySnapshotStillDisplays() throws Exception {
        QualityReviewService service = service();
        String legacy = "{\"windowStart\":1,\"windowEnd\":10,\"avg\":{\"payoff\":5},"
                + "\"samples\":[{\"chapterNo\":10,\"payoff\":5,\"problems\":[\"无版本信息\"]}]}";
        when(storyRepository.readQualityTrend(storyDir)).thenReturn(List.of(legacy));
        assertEquals("", service.planningFeedback(null, 11));
        assertEquals("", service.planningFeedback(storyDir, 1));
        assertEquals("", service.planningFeedback(storyDir, 11));
        verify(storyRepository, never()).readChapter(any(), anyInt());
        assertEquals(5.0, QualityReviewService.latestSnapshot(List.of(legacy)).avg().get("payoff"), 0.001);
        when(storyRepository.readQualityTrend(storyDir)).thenThrow(new java.io.IOException("不可读"));
        assertEquals("", service.planningFeedback(storyDir, 11));
    }

    @Test
    void planningFeedbackIsBoundedGenericAndDoesNotAttributeUntaggedProblemsToDimension() throws Exception {
        ChapterContentEntity low = finalChapter(11, "第一章终稿", "正文甲");
        ChapterContentEntity high = finalChapter(20, "末章终稿", "正文乙");
        when(storyRepository.readChapter(storyDir, 11)).thenReturn(low);
        when(storyRepository.readChapter(storyDir, 20)).thenReturn(high);
        when(storyRepository.readQualityTrend(storyDir)).thenReturn(List.of(feedbackRow(11, 20, List.of(
                feedbackSample(low, 4, "第一项问题\n提示" + "补".repeat(160), "第二项问题" + "充".repeat(160), "第三项问题"),
                feedbackSample(high, 9, "不选高分样本问题")))));

        String feedback = service().planningFeedback(storyDir, 21);
        assertTrue(feedback.contains("第11–20章，实评2章"), feedback);
        assertTrue(feedback.contains("第一项问题"));
        assertTrue(feedback.contains("第二项问题"));
        assertFalse(feedback.contains("第三项问题"));
        assertFalse(feedback.contains("不选高分样本问题"));
        assertFalse(feedback.contains("payoff"));
        assertFalse(feedback.contains("\n"));
        assertTrue(feedback.length() <= 150, feedback);
    }

    private static ChapterContentEntity finalChapter(int no, String title, String content) {
        return ChapterContentEntity.builder().chapterNo(no).title(title).content(content).build();
    }

    private static Map<String, Object> feedbackSample(ChapterContentEntity chapter, int score, String... problems) {
        return Map.of("chapterNo", chapter.getChapterNo(), "manuscriptHash", ChapterManuscript.of(chapter).hash(),
                "payoff", score, "problems", List.of(problems));
    }

    private static String feedbackRow(int start, int end, List<Map<String, Object>> samples) {
        return JSON.toJSONString(Map.of("windowStart", start, "windowEnd", end,
                "sampledChapters", List.of(start, end), "samples", samples));
    }

    @Test
    void reviewWindow_scoresSampledChaptersInParallelWhenExecutorConfigured() throws Exception {
        when(storyRepository.readChapterNumbers(storyDir)).thenReturn(numbers(1, 10));
        when(storyRepository.readChapter(eq(storyDir), anyInt()))
                .thenAnswer(inv -> ChapterContentEntity.builder()
                        .chapterNo(inv.getArgument(1))
                        .title("第" + inv.getArgument(1) + "章")
                        .content("正文内容".repeat(50))
                        .build());
        when(llmGateway.complete(any(), any())).thenReturn(REVIEW_JSON);

        QualityReviewService parallelService = service();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(3);
        try {
            parallelService.setParallelLlmExecutor(pool);
            parallelService.reviewWindow(storyDir, storyVO(), summaries(), 10);
        } finally {
            pool.shutdownNow();
        }

        verify(llmGateway, times(3)).complete(any(), any());
        ArgumentCaptor<String> line = ArgumentCaptor.forClass(String.class);
        verify(storyRepository).appendQualityTrend(eq(storyDir), line.capture());
        JSONArray samples = JSON.parseObject(line.getValue()).getJSONArray("samples");
        assertEquals(3, samples.size());
        assertEquals(1, samples.getJSONObject(0).getIntValue("chapterNo"));
        assertEquals(10, samples.getJSONObject(2).getIntValue("chapterNo"));
    }
}
