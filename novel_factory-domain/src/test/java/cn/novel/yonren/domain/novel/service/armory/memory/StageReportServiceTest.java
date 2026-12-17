package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.types.enums.ChapterType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段节奏报告测试。
 *
 * 起报告新增两个维度：**地点**（本阶段不同地点数 / 章均新地点）与**章型**
 *（过渡章数）。此前报告只统字数/伏笔/账本，而"每章换场"正因为无人统计而无人校准。
 */
class StageReportServiceTest {

    private final StageReportService service = new StageReportService();

    private static StageBlueprintEntity stage(int start, int end) {
        return StageBlueprintEntity.builder().stageNo(1).startChapter(start).endChapter(end).build();
    }

    private static ChapterContentEntity content(int ch, int length) {
        return ChapterContentEntity.builder().chapterNo(ch).title("第" + ch + "章")
                .content("字".repeat(length)).build();
    }

    private static ChapterSummaryEntity summary(int ch, String place, String type) {
        return ChapterSummaryEntity.builder().chapterNo(ch).placePoint(place).chapterType(type).build();
    }

    @Test
    void reportsOnlyReplayedPayoffsIncludingPriorStagePlantings() {
        String content = "背面的档案编号";
        var plant = ChapterSummaryEntity.builder().chapterNo(1).foreshadowingNew(List.of(content)).build();
        var rejected = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash("proof")
                .foreshadowingResolved(List.of(content))
                .foreshadowResult(new ForeshadowChapterResult(ForeshadowChapterResult.CURRENT_VERSION,
                        "proof", List.of(), List.of())).build();
        var actual = ChapterSummaryEntity.builder().chapterNo(3).foreshadowingResolved(List.of(content)).build();

        var report = service.buildStageReport(stage(2, 3), List.of(plant, rejected, actual),
                List.of(content(2, 2000), content(3, 2000)));

        assertTrue(report.contains("新埋 0 条 / 回收 1 条"), report);
    }

    @Test
    void noContentsReturnsNull() {
        assertNull(service.buildStageReport(stage(1, 4), List.of(), List.of()));
    }

    @Test
    void reportsPlaceAndChapterTypeDimensions() {
        List<ChapterContentEntity> contents = List.of(
                content(1, 2000), content(2, 2000), content(3, 2000));
        List<ChapterSummaryEntity> summaries = new ArrayList<>();
        summaries.add(summary(1, "讲堂", null));
        summaries.add(summary(2, "讲堂", ChapterType.TRANSITION.getCode()));
        summaries.add(summary(3, "讲堂", ChapterType.NORMAL.getCode()));

        String report = service.buildStageReport(stage(1, 3), summaries, contents);

        assertNotNull(report);
        assertTrue(report.contains("- 地点：本阶段出现 1 个不同地点（0.33 个/章）；其中复用 ≥2 章的地点 1 个"));
        assertTrue(report.contains("- 章型：过渡章 1 章 / 共 3 章"));
        assertFalse(report.contains("每章都在换新场景"), "地点高度复用，不应警示");
        assertFalse(report.contains("过渡章占比超过 1/3"), "1/3 未超过阈值（需严格大于）");
    }

    @Test
    void warnsWhenEveryChapterIsANewPlace() {
        List<ChapterContentEntity> contents = List.of(
                content(1, 2000), content(2, 2000), content(3, 2000), content(4, 2000));
        List<ChapterSummaryEntity> summaries = List.of(
                summary(1, "甲地", null), summary(2, "乙地", null),
                summary(3, "丙地", null), summary(4, "丁地", null));

        String report = service.buildStageReport(stage(1, 4), summaries, contents);

        assertNotNull(report);
        assertTrue(report.contains("每章都在换新场景"), "地点数 ≥ 章数即每章换新场景，必须警示");
    }

    @Test
    void warnsWhenTransitionShareExceedsThird() {
        List<ChapterContentEntity> contents = List.of(
                content(1, 2000), content(2, 2000), content(3, 2000));
        List<ChapterSummaryEntity> summaries = List.of(
                summary(1, "讲堂", ChapterType.TRANSITION.getCode()),
                summary(2, "讲堂", ChapterType.TRANSITION.getCode()),
                summary(3, "讲堂", null));

        String report = service.buildStageReport(stage(1, 3), summaries, contents);

        assertNotNull(report);
        assertTrue(report.contains("过渡章占比超过 1/3"), "2/3 过渡章必须警示节奏偏松");
    }

    @Test
    void legacySummariesWithoutPlacePointFallBackToTimePoint() {
        // 老数据无 placePoint：由 timePoint 最后一段回退，保证存量故事同样受统计覆盖
        List<ChapterContentEntity> contents = List.of(content(1, 2000), content(2, 2000));
        List<ChapterSummaryEntity> summaries = List.of(
                ChapterSummaryEntity.builder().chapterNo(1).timePoint("当日深夜，讲堂密室").build(),
                ChapterSummaryEntity.builder().chapterNo(2).timePoint("次日黎明，讲堂密室").build());

        String report = service.buildStageReport(stage(1, 2), summaries, contents);

        assertNotNull(report);
        assertTrue(report.contains("1 个不同地点"));
    }

    @Test
    void crossBatchSplitProducesIdenticalReportWhenSummariesCarryContentLength() {
        List<ChapterContentEntity> allContents = new ArrayList<>();
        List<ChapterSummaryEntity> summaries = new ArrayList<>();
        for (int ch = 1; ch <= 10; ch++) {
            int len = 3800 + ch * 42;
            ChapterContentEntity c = content(ch, len);
            allContents.add(c);
            summaries.add(ChapterSummaryEntity.builder()
                    .chapterNo(ch)
                    .manuscriptHash(ChapterManuscript.of(c).hash())
                    .contentLength(len)
                    .validChars(len - 100)
                    .placePoint(ch <= 5 ? "讲堂" : "后山")
                    .chapterType(ch == 5 ? ChapterType.TRANSITION.getCode() : ChapterType.NORMAL.getCode())
                    .characterStates(List.of(new ChapterSummaryEntity.StateEntry("沈砚", "正常", "原文")))
                    .build());
        }
        StageBlueprintEntity stage = stage(1, 10);

        String singleBatch = service.buildStageReport(stage, summaries, allContents);
        String threeBatches = service.buildStageReport(stage, summaries, allContents.subList(5, 10));
        String tenBatches = service.buildStageReport(stage, summaries, List.of(allContents.get(9)));

        assertNotNull(singleBatch);
        assertEquals(singleBatch, threeBatches, "三批生成的报告应与单批完全一致");
        assertEquals(singleBatch, tenBatches, "逐章批生成的报告应与单批完全一致");
        assertTrue(singleBatch.contains("共 10 章"), singleBatch);
        assertTrue(singleBatch.contains("有效字合计"), singleBatch);
    }

    @Test
    void deduplicatesAndRejectsMismatchedManuscriptHashFallingBackToSummaryLength() {
        ChapterContentEntity oldDraft = content(1, 1200);
        ChapterContentEntity validDraft = content(2, 2400);
        ChapterContentEntity staleContentForCh1 = ChapterContentEntity.builder()
                .chapterNo(1).title("第1章").content("错误稿件").build();
        List<ChapterSummaryEntity> summaries = List.of(
                ChapterSummaryEntity.builder().chapterNo(1)
                        .manuscriptHash(ChapterManuscript.of(oldDraft).hash())
                        .contentLength(1200).placePoint("药铺").build(),
                ChapterSummaryEntity.builder().chapterNo(2)
                        .manuscriptHash(ChapterManuscript.of(validDraft).hash())
                        .contentLength(2400).placePoint("药铺").build());

        String report = service.buildStageReport(stage(1, 2), summaries,
                List.of(staleContentForCh1, validDraft, validDraft));

        assertNotNull(report);
        assertTrue(report.contains("共 2 章，合计 3600 字"), report);
    }

    @Test
    void incompleteCoverageDoesNotEmitFullDenominatorDensityOrRatioWarnings() {
        List<ChapterContentEntity> batchContents = new ArrayList<>();
        List<ChapterSummaryEntity> partialSummaries = new ArrayList<>();
        for (int ch = 6; ch <= 10; ch++) {
            batchContents.add(content(ch, 900));
            partialSummaries.add(ChapterSummaryEntity.builder()
                    .chapterNo(ch).placePoint("地点" + ch).chapterType(ChapterType.TRANSITION.getCode()).build());
        }

        String report = service.buildStageReport(stage(1, 10), partialSummaries, batchContents);

        assertNotNull(report);
        assertTrue(report.contains("已统计长度 5/10 章"), report);
        assertTrue(report.contains("覆盖不足，暂不生成字数密度建议"), report);
        assertFalse(report.contains("章均字数偏低"), report);
        assertFalse(report.contains("每章都在换新场景"), report);
        assertFalse(report.contains("过渡章占比超过 1/3"), report);
    }

    @Test
    void unverifiedDisabledResolutionsSuppressFalseNeverResolvedWarningAndDeduplicate() {
        String foreshadowText = "密信背后的印章来历";
        var plant = ChapterSummaryEntity.builder()
                .chapterNo(1).contentLength(2000).placePoint("书房")
                .foreshadowingNew(List.of(foreshadowText))
                .foreshadowSeeds(List.of(seed(foreshadowText, "F1-1")))
                .build();
        var claim = new ForeshadowChapterResult.Decision("F1-1", "F1-1", null, 1,
                foreshadowText, ForeshadowChapterResult.Status.UNVERIFIED,
                ForeshadowChapterResult.Source.NONE, null, "DISABLED");
        var ch2 = ChapterSummaryEntity.builder()
                .chapterNo(2).contentLength(2000).placePoint("书房").manuscriptHash("h2")
                .foreshadowResult(new ForeshadowChapterResult(
                        ForeshadowChapterResult.CURRENT_VERSION, "h2", List.of(), List.of(claim, claim)))
                .build();

        String report = service.buildStageReport(stage(1, 2), List.of(plant, ch2),
                List.of(content(1, 2000), content(2, 2000)));

        assertNotNull(report);
        assertTrue(report.contains("待核验回收 1 条（裁决未启用）"), report);
        assertFalse(report.contains("本阶段伏笔只埋未收，下一阶段需安排回收"), report);
        assertTrue(report.contains("暂不按“只埋未收”安排补戏"), report);
    }

    private static ChapterSummaryEntity.SeedEntry seed(String content, String id) {
        var seed = new ChapterSummaryEntity.SeedEntry(content, "原文", 3);
        seed.setForeshadowId(id);
        seed.setResolvable(true);
        return seed;
    }
}
