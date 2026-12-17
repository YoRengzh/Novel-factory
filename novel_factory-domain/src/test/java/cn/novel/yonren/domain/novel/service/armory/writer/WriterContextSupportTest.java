package cn.novel.yonren.domain.novel.service.armory.writer;

import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.LedgerEntry;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowPriorityService;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WriterContextSupportTest {

    @Test
    void nullCastListRendersNoCastStates() {
        assertEquals("", WriterContextSupport.castStates(null, ChapterPlanItemEntity.builder().build()));
    }
    @Test
    void edgeStateUsesDirectGuidanceWithTheSameLedgerFacts() {
        var memory = new ChapterMemoryService(new ForeshadowPriorityService());
        var summary = ChapterSummaryEntity.builder().chapterNo(2)
                .timePoint("昨夜，药铺外间").cultivationRealm("炼气三层")
                .itemStates(List.of(new ChapterSummaryEntity.StateEntry("青铜钥匙", "沈砚持有", null)))
                .build();
        var summaries = List.of(summary);

        String direct = WriterContextSupport.edgeState(memory, summaries);
        String ledger = memory.renderLedgerEdgeState(summaries);

        assertTrue(direct.startsWith("【截至上一章末的核心状态】"));
        assertTrue(direct.contains("关键物品、伤势与核心能力状态须保持连续"));
        assertTrue(direct.contains("常规地点切换可利落剪接转场"));
        assertFalse(direct.contains("账本末态红线"));
        assertTrue(ledger.startsWith("==== 以下为账本末态红线"));
        assertEquals(List.of("- 时间与地点：昨夜，药铺外间", "- 主角境界：炼气三层", "- 关键物现状：青铜钥匙（沈砚持有）"),
                direct.lines().skip(1).toList());
        assertEquals(ledger.lines().skip(1).toList(), direct.lines().skip(1).toList());
    }

    @Test
    void edgeStateOmitsBothHeadingsWhenThereAreNoFacts() {
        var memory = new ChapterMemoryService(new ForeshadowPriorityService());
        var summaries = List.of(ChapterSummaryEntity.builder().chapterNo(1).summary("无可提取事实").build());

        assertEquals("", WriterContextSupport.edgeState(memory.renderLedgerEdgeFacts(summaries, memory.ledgerBefore(summaries, 3))));
        assertEquals("", memory.renderLedgerEdgeState(summaries));
        assertEquals("", WriterContextSupport.edgeState(""));
    }
    @Test
    void suspiciousResurrectionIsNotAnEstablishedOpeningFact() {
        var memory = Mockito.mock(ChapterMemoryService.class);
        Mockito.when(memory.buildCharacterLedger(Mockito.anyList())).thenReturn(List.of(
                new LedgerEntry("沈砚", "恢复行动并走进药铺", 1, 2, "已经死亡", null, true)));
        var item = ChapterPlanItemEntity.builder().chapterNo(3).characters(List.of("沈砚")).build();

        String text = WriterContextSupport.castStates(memory, List.of(), item);

        assertTrue(text.contains("复活尚未确认"));
        assertFalse(text.contains("恢复行动并走进药铺"));
    }

    @Test
    void keepsOnlyCurrentCastLatestState() {
        var memory = Mockito.mock(ChapterMemoryService.class);
        Mockito.when(memory.buildCharacterLedger(Mockito.anyList())).thenReturn(List.of(
                new LedgerEntry("沈砚", "左臂有伤，人在药铺外间", 1, 2, null, null, false),
                new LedgerEntry("周芸", "远在县城另一端", 1, 2, null, null, false)));
        var item = ChapterPlanItemEntity.builder().chapterNo(3).characters(List.of("沈砚")).build();

        String text = WriterContextSupport.castStates(memory, List.of(), item);

        assertTrue(text.contains("左臂有伤"));
        assertFalse(text.contains("县城另一端"));
        assertFalse(text.contains("第2章"));
        assertFalse(text.contains("hash"));
    }

    @Test
    void initialFactsClipsLongSettingsAtSentenceBoundaryAndSkipsAfterChapterOne() {
        String longWorld = "修真界灵气渐枯，各大宗门争夺残存灵脉。".repeat(20);
        var story = cn.novel.yonren.domain.novel.model.entity.StoryContextEntity.builder()
                .worldSetting(longWorld)
                .protagonist("苏尘是个外门杂役。")
                .build();

        String ch1 = WriterContextSupport.initialFacts(story, List.of());
        assertTrue(ch1.contains("【世界与时间基准】"));
        assertTrue(ch1.length() < longWorld.length(), "超长开篇设定应做温和裁剪，避免首章注意力分散");
        assertTrue(ch1.contains("世界与处境：修真界灵气渐枯，各大宗门争夺残存灵脉。"));
        assertTrue(ch1.contains("主人公：苏尘是个外门杂役。"));

        String ch2 = WriterContextSupport.initialFacts(story, List.of(
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(1).summary("已写").build()));
        assertTrue(ch2.contains("【世界与时间基准】"));
        assertTrue(ch2.contains("主人公：苏尘是个外门杂役。"));
        assertTrue(ch2.length() < 500, "第2章起常驻设定卡必须精简控制体积");

        var childStory = cn.novel.yonren.domain.novel.model.entity.StoryContextEntity.builder()
                .worldSetting("主角在2002年以4岁幼童的身份苏醒。")
                .protagonist("陆瑾瑜，灵魂是前世创始人。")
                .build();
        String childCh1 = WriterContextSupport.initialFacts(childStory, List.of());
        assertTrue(childCh1.contains("起始年龄=4岁"));
        assertTrue(childCh1.contains("体能言行贴合该年龄边界"));
    }

    @Test
    void initialFactsKeepsDeclaredAdvantageInFirstAndLaterChapters() {
        var story = StoryContextEntity.builder()
                .worldSetting("主角在2002年以4岁幼童的身份苏醒。" + "街巷里的摊位依市集轮换。".repeat(30))
                .protagonist("许临，保有作者明确授权的旧世记忆。")
                .build();
        var features = new StoryVO.StoryFeatures();
        features.setHasCheatMechanism(true);
        features.setCheatMechanismName(" 观隙印  \r\n不进入短锚的操作说明");
        features.setCheatUsageInterval(5);
        var summary = ChapterSummaryEntity.builder().chapterNo(1).timePoint("次日清晨").build();

        String first = WriterContextSupport.initialFacts(story, List.of(), features);
        String next = WriterContextSupport.initialFacts(story, List.of(summary), features);

        assertTrue(first.contains("起始年龄=4岁"));
        assertTrue(next.contains("次日清晨"));
        for (String text : List.of(first, next)) {
            assertTrue(text.contains("主角核心优势：观隙印（间隔≤5章"));
            assertTrue(text.contains("年龄约束外在生理、体能和公开身份"));
            assertTrue(text.contains("词汇、句式条理、表达方式与社交话语权"));
            assertTrue(text.contains("旁人面对超出该角色当前年龄/身份壳子的言行须给出合乎人设与已知信息的真实反应"));
            assertTrue(text.contains("不得为展示优势而让角色说出越界超格的台词"));
            assertTrue(text.contains("不因年龄或伪装削弱已授权认知"));
            assertTrue(text.contains("仅提及名称、口头宣读或无效复述原理不算"));
            assertFalse(text.contains("不进入短锚的操作说明"));
        }
    }

    @Test
    void initialFactsDoesNotInferUnknownOrExplicitlyDisabledMechanisms() {
        var story = StoryContextEntity.builder().worldSetting("传说有人凭系统预知未来。")
                .protagonist("主角从不信这一套。")
                .build();
        var features = new StoryVO.StoryFeatures();
        features.setCheatMechanismName("未声明的传闻");
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(1).summary("传闻尚未证实。").build());

        for (var summaries : List.of(List.<ChapterSummaryEntity>of(), history)) {
            features.setHasCheatMechanism(null);
            String unknown = WriterContextSupport.initialFacts(story, summaries, features);
            features.setHasCheatMechanism(false);
            assertEquals(unknown, WriterContextSupport.initialFacts(story, summaries, features));
            assertEquals(unknown, WriterContextSupport.initialFacts(story, summaries));
            assertFalse(unknown.contains("主角核心优势"));
            assertFalse(unknown.contains("未声明的传闻"));
        }
    }

    @Test
    void initialFactsUsesDefaultIntervalWithoutMakingUpAnUndeclaredName() {
        var story = StoryContextEntity.builder().build();
        var features = new StoryVO.StoryFeatures();
        features.setHasCheatMechanism(true);
        features.setCheatUsageInterval(null);

        String text = WriterContextSupport.initialFacts(story, List.of(), features);

        assertTrue(text.contains("主角核心优势：已声明的核心机制（未命名）"));
        assertTrue(text.contains("间隔≤3章"));
        assertNull(features.getCheatMechanismName());
        assertNull(features.getCheatUsageInterval());
    }

    @Test
    void mergedOpeningStateAndEarlierSynopsisDeduplicatePreviousChapter() {
        String merged = WriterContextSupport.mergedOpeningState(
                "- 时间与地点：2002年3月2日傍晚\n- 关键物现状：铁盒",
                "【本章开场前的在场人物状态】说明\n- 陆瑾瑜：手里攥着糖纸",
                "- 此前选择参考：把钱存进铁盒");
        assertTrue(merged.contains("【本章开场状态】"));
        assertTrue(merged.contains("物品归属以关键物现状为准"));
        assertFalse(merged.contains("- 时间与地点："), "时间与地点已在【世界与时间基准】提供，不得在开场状态重复");
        assertTrue(merged.contains("- 关键物现状：铁盒"));
        assertTrue(merged.contains("- 陆瑾瑜：手里攥着糖纸"));
        assertTrue(merged.contains("- 此前选择参考：把钱存进铁盒"));

        var summaries = List.of(
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(1).summary("第1章要点。").build(),
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(2).summary("第2章要点。").build(),
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(3).summary("第3章要点。").build()
        );
        String ch2Compact = WriterContextSupport.recentCompactSynopsis(summaries, 2);
        assertTrue(ch2Compact.contains("第1章要点"), "第N-1章前半段要点必须保留，不得与结尾原文产生断层");
        String ch4Compact = WriterContextSupport.recentCompactSynopsis(summaries, 4);
        assertTrue(ch4Compact.contains("第2章要点"));
        assertTrue(ch4Compact.contains("第3章要点"));
        assertTrue(ch4Compact.length() <= 460);
    }

    @Test
    void filtersOutVolumeSpoilersBibleAndRecentChapterFromMemories() {
        List<StoryMemoryService.RecallHit> hits = List.of(
                new StoryMemoryService.RecallHit("终局叩关飞升天门", 0.95, StoryMemoryService.KIND_VOLUME, 1),
                new StoryMemoryService.RecallHit("修真界五大势力设定", 0.90, StoryMemoryService.KIND_BIBLE, 0),
                new StoryMemoryService.RecallHit("第2章救活青纹藤", 0.85, StoryMemoryService.KIND_CHAPTER, 2),
                new StoryMemoryService.RecallHit("第1章药匣底部残阵线", 0.80, StoryMemoryService.KIND_CHAPTER, 1)
        );

        String memories = WriterContextSupport.memories(hits, 3);

        assertFalse(memories.contains("终局叩关飞升天门"));
        assertFalse(memories.contains("修真界五大势力设定"));
        assertFalse(memories.contains("第2章救活青纹藤"));
        assertTrue(memories.contains("第1章药匣底部残阵线"));
    }

    @Test
    void vectorRecallDoesNotRepeatSynopsisOrPromoteAnOldLedgerState() {
        var recent = cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder()
                .chapterNo(5).summary("采药牌已经归还苏尘。").build();
        var hits = List.of(
                new StoryMemoryService.RecallHit("物品：后山采药牌。状态：周平按在桌上", 0.9, StoryMemoryService.KIND_LEDGER, 2),
                new StoryMemoryService.RecallHit("现有近章摘要", 0.8, StoryMemoryService.KIND_CHAPTER, 5),
                new StoryMemoryService.RecallHit("前章很久以前的约定", 0.7, StoryMemoryService.KIND_CHAPTER, 1));
        String material = WriterContextSupport.memoriesOutsideSynopsis(hits, List.of(recent), 7);
        assertFalse(material.contains("周平按在桌上"));
        assertFalse(material.contains("现有近章摘要"));
        assertTrue(material.contains("很久以前的约定"));
    }

    @Test
    void recentSynopsis_keepsLastThreeEarlierChaptersWithinBudgetAndReturnsEmptyWhenBlank() {
        assertEquals("", WriterContextSupport.recentSynopsis(List.of(), 2));
        assertEquals("", WriterContextSupport.recentSynopsis(null, 3));

        var summaries = List.of(
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(1).summary("第1章要点。").build(),
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(2).summary("第2章要点。").build(),
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(3).summary("第3章要点。").build(),
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(4).summary("第4章要点。").build(),
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(5).summary("第5章要点。").build()
        );
        assertEquals("", WriterContextSupport.recentSynopsis(summaries, 1), "首章无前情应返回空串");

        String ch5 = WriterContextSupport.recentSynopsis(summaries, 5);
        assertTrue(ch5.contains("【近章前情"));
        assertFalse(ch5.contains("第1章要点"), "只取 currentChapterNo 之前最近 3 章");
        assertTrue(ch5.contains("- 第2章：第2章要点。"));
        assertTrue(ch5.contains("- 第3章：第3章要点。"));
        assertTrue(ch5.contains("- 第4章：第4章要点。"));
        assertFalse(ch5.contains("第5章要点"), "不应包含当前章及之后章节");

        String longUnit = "周管事当众驳回苏尘的复验请求。".repeat(20);
        var longSummaries = List.of(
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(1).summary("极旧：" + longUnit).build(),
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(2).summary("次新：" + longUnit).build(),
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(3).summary("最新：" + longUnit).build()
        );
        String capped = WriterContextSupport.recentSynopsis(longSummaries, 4);
        assertTrue(capped.length() <= 700, "近章前情总长度必须控制在 700 字以内，实际=" + capped.length());
        assertTrue(capped.contains("最新："), "超限时应保留最新章节前情");
        var longEnding = cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder()
                .chapterNo(2).summary("苏尘从后山坠入石室。" + longUnit
                        + "药童把灰叶凝露草丢还给苏尘。药童警告他不得声张私入后山之事。").build();
        String synopsis = WriterContextSupport.recentSynopsis(List.of(longEnding), 3);
        assertTrue(synopsis.contains("从后山坠入石室"));
        assertTrue(synopsis.contains("把灰叶凝露草丢还给苏尘"));
        assertTrue(synopsis.contains("警告他不得声张"));
    }

    @Test
    void relevantContinuityMatchesExcerptAndIncludesOriginalCue() {
        var memory = new ChapterMemoryService(new ForeshadowPriorityService());
        String excerpt = "老渔夫沿着石阶缓缓走到岸边，把沾了泥的蓑衣挂在木桩上。"
                + "他拢起袖口抖了抖，又将油灯挪到遮雨的檐下，压低声音指向湖西乱石滩。";
        var seed = new ChapterSummaryEntity.SeedEntry(
                "周老汉称曾见使竹剑老道士入水府取石",
                excerpt,
                3);
        seed.setForeshadowId("F1-2");
        var summary = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .foreshadowingNew(List.of("周老汉称曾见使竹剑老道士入水府取石"))
                .foreshadowSeeds(List.of(seed))
                .build();
        var item = ChapterPlanItemEntity.builder()
                .chapterNo(2)
                .goal("谢云舟核对湖西乱石滩方位。")
                .build();

        String text = WriterContextSupport.relevantContinuity(memory, List.of(summary), item);

        assertTrue(text.contains("周老汉称曾见使竹剑老道士入水府取石"));
        assertTrue(text.contains("原话：" + excerpt), text);
    }

    @Test
    void relevantContinuityPrioritizesExactMatchOverOlderPartialMatches() {
        var memory = new ChapterMemoryService(new ForeshadowPriorityService());
        var oldSeeds = List.of(
                new ChapterSummaryEntity.SeedEntry("玉佩暗藏旧地图", "发现玉佩后转身离开。", 3),
                new ChapterSummaryEntity.SeedEntry("木偶手臂藏有密函", "碰了碰木偶，便转身离开。", 3),
                new ChapterSummaryEntity.SeedEntry("旧井里传出钟声", "他听见钟声就转身离开。", 3),
                new ChapterSummaryEntity.SeedEntry("货栈里的铜镜落了灰", "掀开包住铜镜的布，他转身离开。", 3));
        var oldSummary = ChapterSummaryEntity.builder().chapterNo(1)
                .foreshadowingNew(oldSeeds.stream().map(ChapterSummaryEntity.SeedEntry::getContent).toList())
                .foreshadowSeeds(oldSeeds).build();
        var newSummary = ChapterSummaryEntity.builder().chapterNo(2)
                .foreshadowingNew(List.of("湖西乱石滩")).build();
        var item = ChapterPlanItemEntity.builder().chapterNo(3).goal("谢云舟核对湖西乱石滩后转身离开。").build();

        String text = WriterContextSupport.relevantContinuity(memory, List.of(oldSummary, newSummary), item);

        List<String> lines = text.lines().skip(1).toList();
        assertEquals(3, lines.size());
        assertEquals("- 湖西乱石滩", lines.get(0));
        assertFalse(text.contains("旧井里传出钟声"), text);
        assertFalse(text.contains("货栈里的铜镜落了灰"), text);
    }

    @Test
    void recentCompactSynopsisUsesDualEndsToPreserveMidToLateHandover() {
        String longPrev = "清晨赵明先去东市巡查铺面，途中核对了上旬进货单据并盘点库房存货，确认账实相符没有短少。"
                + "午后他在巷口茶棚坐了半个时辰，顺便打听北街铺面租赁行情与往来货车动向，其间遇上老张寒暄了几句陈年往事，随后又到街尾米铺买了两斤绿豆。"
                + "临近傍晚时分，钱掌柜突然登门与赵明完成密约交割：正式签下北仓半数货权契书，并当场交付铜钥匙、承诺三日后亥时在南码头接应。";
        var summaries = List.of(
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder()
                        .chapterNo(2).summary("第2章开局铺垫。").build(),
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder()
                        .chapterNo(3).summary(longPrev).build()
        );

        String compact = WriterContextSupport.recentCompactSynopsis(summaries, 4);
        assertTrue(compact.contains("清晨赵明先去东市巡查铺面"), "前情开头事件应保留：" + compact);
        assertTrue(compact.contains("交付铜钥匙") || compact.contains("南码头接应"),
                "中后段重要交割与承诺不能被单向截断丢弃：" + compact);
        assertTrue(compact.contains("……"), "双端摘录应保留衔接省略号：" + compact);
    }
}
