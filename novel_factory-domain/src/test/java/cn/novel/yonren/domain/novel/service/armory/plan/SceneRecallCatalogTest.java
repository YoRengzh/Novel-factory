package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.model.valobj.plan.SceneRecall;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService.RecallHit;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SceneRecallCatalogTest {
    @Test
    void onlyOpenSeedsAreOffered() {
        var closedSeed = new ChapterSummaryEntity.SeedEntry("老李垫付修屋顶青瓦钱凭条结算", "下个月修屋顶的青瓦钱，我先替你垫着，回头凭条结算。", 3);
        closedSeed.setForeshadowId("F13-1");
        var openSeed = new ChapterSummaryEntity.SeedEntry("表哥铜铃铛南码头认人凭证", "这只铜铃以后去南码头认人用，别弄丢了。", 3);
        openSeed.setForeshadowId("F14-1");

        var ch13 = ChapterSummaryEntity.builder().chapterNo(13)
                .foreshadowingNew(List.of("老李垫付修屋顶青瓦钱凭条结算"))
                .foreshadowSeeds(List.of(closedSeed)).build();
        var ch14 = ChapterSummaryEntity.builder().chapterNo(14)
                .foreshadowingNew(List.of("表哥铜铃铛南码头认人凭证"))
                .foreshadowSeeds(List.of(openSeed)).build();
        // F13-1 已在第 16 章核销
        var ch16 = ChapterSummaryEntity.builder().chapterNo(16)
                .foreshadowingResolved(List.of("F13-1")).build();

        var catalog = SceneRecallCatalog.select(List.of(ch13, ch14, ch16), 33, "",
                List.of(new RecallHit("回顾", 1, "chapter", 13), new RecallHit("回顾", 1, "chapter", 14)));
        assertFalse(catalog.text().contains("青瓦"));
        assertTrue(catalog.text().contains("铜铃"));
        assertEquals(1, catalog.sources().size());
    }

    @Test
    void vectorOffersRecordsWithoutSendingTheWholeChapter() {
        var records = java.util.stream.IntStream.range(0, 100)
                .mapToObj(n -> new ChapterSummaryEntity.StateEntry("工具" + n, "移交给学徒", "原文" + n))
                .toList();
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(6).itemStates(records).build());
        var catalog = SceneRecallCatalog.select(history, 14, "", List.of(
                new RecallHit("昨日交接工具99，另附无关的整章摘要", 1, "chapter", 6)));
        assertFalse(catalog.text().contains("无关的整章摘要"));
        assertTrue(catalog.text().length() <= 500);
        assertTrue(catalog.sources().containsValue(new SceneRecall(6, "原文99")));
        assertFalse(catalog.sources().containsValue(new SceneRecall(6, "原文98")));
    }

    @Test
    void acceptsOnlyShownIdsAndPersistsSourceWithoutTemporaryId() throws Exception {
        var old = ChapterSummaryEntity.builder().chapterNo(7).itemStates(List.of(
                new ChapterSummaryEntity.StateEntry("座钟", "交给师傅", "师傅收下座钟。"))).build();
        var catalog = SceneRecallCatalog.select(List.of(old), 12, "来取座钟", List.of());
        assertTrue(catalog.text().contains("R1 第7章 座钟｜交给师傅"));
        var plan = ChapterPlanChecks.parseLenient("""
                {"chapters":[{"chapterNo":12,"scenes":[
                  {"recall":"R1"},{"recall":"R2"},{"recall":{"chapterNo":2,"evidence":"伪造"}},
                  {"recall":["R1"]},{}]}]}
                """);
        assertNotNull(plan);
        SceneRecallCatalog.bind(plan.getChapters(), catalog.sources());
        var scenes = plan.getChapters().get(0).getScenes();
        assertEquals(new SceneRecall(7, "师傅收下座钟。"), scenes.get(0).recall());
        assertTrue(scenes.stream().skip(1).allMatch(s -> s.recall() == null));
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        String json = mapper.writeValueAsString(scenes.get(0));
        assertFalse(json.contains("R1"));
        assertEquals(scenes.get(0), mapper.readValue(json, ScenePlan.class));
        assertFalse(mapper.writeValueAsString(scenes.get(4)).contains("recall"));
        var trimmed = ChapterPlanChecks.parseLenient("""
                {"chapters":[{"scenes":[{"recall":"R1"}]}]}
                """);
        SceneRecallCatalog.bind(trimmed.getChapters(), Map.of());
        assertNull(trimmed.getChapters().get(0).getScenes().get(0).recall());
    }

    @Test
    void skipsLegacyAutoForeshadowSeedsWhenDisabledWhileKeepingNormalStates() {
        var openSeed = new ChapterSummaryEntity.SeedEntry("表哥铜铃铛南码头认人凭证", "这只铜铃以后去南码头认人用，别弄丢了。", 3);
        openSeed.setForeshadowId("F14-1");
        var ch14 = ChapterSummaryEntity.builder().chapterNo(14)
                .itemStates(List.of(new ChapterSummaryEntity.StateEntry("旧座钟", "交由师傅保管", "师傅收下了旧座钟。")))
                .foreshadowingNew(List.of("表哥铜铃铛南码头认人凭证"))
                .foreshadowSeeds(List.of(openSeed)).build();
        var ch15 = ChapterSummaryEntity.builder().chapterNo(15)
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .openThreads(List.of(ChapterSummaryEntity.StoryStateSnapshot.OpenThread.builder()
                                .title("去南码头核对货单").status("待出发").startedChapter(14).build()))
                        .build())
                .build();
        var hits = List.of(new RecallHit("旧座钟相关经过", 1, "chapter", 14));

        var offCatalog = SceneRecallCatalog.select(List.of(ch14, ch15), 20, "旧座钟", hits, false);
        assertFalse(offCatalog.text().contains("铜铃"), "关闭自动伏笔时不得从旧伏笔账生成召回候选：" + offCatalog.text());
        assertTrue(offCatalog.text().contains("旧座钟"), "正常物品状态召回应完整保留：" + offCatalog.text());

        var onCatalog = SceneRecallCatalog.select(List.of(ch14, ch15), 20, "旧座钟", hits, true);
        assertTrue(onCatalog.text().contains("铜铃"), "显式开启时应正常保留开放伏笔候选：" + onCatalog.text());
    }
}
