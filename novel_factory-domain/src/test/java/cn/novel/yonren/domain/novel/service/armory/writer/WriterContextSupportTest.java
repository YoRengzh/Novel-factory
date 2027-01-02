package cn.novel.yonren.domain.novel.service.armory.writer;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.valobj.plan.SceneRecall;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import static cn.novel.yonren.domain.novel.service.armory.memory.FactAuthorityFixtures.observedState;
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

import java.nio.file.Path;
import java.util.Map;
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
                .itemStates(List.of(observedState("青铜钥匙", "沈砚持有", null)))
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
        String longWorld = "修真界灵气渐枯，各大宗门争夺残存灵脉。".repeat(45);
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
        assertTrue(ch2.length() < 900, "第2章起常驻设定卡必须控制在合理预算内");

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
            assertTrue(text.contains("主角核心优势：观隙印（建议每 5 章左右自然体现一次"));
            assertTrue(text.contains("年龄与身份边界"));
            assertTrue(text.contains("旁人面对超龄或越界言行应有合乎常理的真实反应"));
            assertTrue(text.contains("不得为展示优势而让角色说出越界超格的台词"));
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
    void initialFactsOmitsIntervalWhenUndeclaredAndKeepsExplicitInterval() {
        var story = StoryContextEntity.builder().build();
        var features = new StoryVO.StoryFeatures();
        features.setHasCheatMechanism(true);
        features.setCheatUsageInterval(null);

        String text = WriterContextSupport.initialFacts(story, List.of(), features);

        assertTrue(text.contains("主角核心优势：已声明的核心机制（未命名）"));
        assertFalse(text.contains("建议每 3 章左右自然体现一次"), "未声明使用频率时不得强推默认 3 章");
        assertNull(features.getCheatMechanismName());
        assertNull(features.getCheatUsageInterval());

        features.setCheatUsageInterval(3);
        String explicitText = WriterContextSupport.initialFacts(story, List.of(), features);
        assertTrue(explicitText.contains("建议每 3 章左右自然体现一次"), "显式配置使用频率时仍保留原间隔说明");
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
        assertTrue(capped.length() <= 1100, "近章前情总长度必须控制在放宽后的预算内，实际=" + capped.length());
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
                + "他又绕道城西货栈核对了两批木料成色，顺道与账房对清了上月车马费与库房守夜津贴，路上还帮邻铺掌柜捎了一封寄往南镇的书信，随后又去码头看了两艘刚靠岸的漕船装卸情况，记下船老大报出的冬日运价，接着在南市铁匠铺定制了三把备用门锁并结清定金，还在拐角药铺抓了两贴驱寒姜茶带回铺中，前后耽搁了将近三个时辰才回到正街。"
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

    @Test
    void followsOnlySelectedEvidenceAndPreservesOrder() {
        String text = "“篮球赛比分是八十比六十。”\n\n比赛散场了。\n\n钟表店里，师傅把座钟翻过来。\n"
                + "“齿轮坏了。”\n“换一个要多久？”\n“下周来取。”\n灯灭了。球馆广播说：“比分是七十比六十。”";
        String excerpt = WriterContextSupport.sourceExcerpt(text, "座钟翻过来...齿轮坏了", 500, "");
        assertTrue(text.contains(excerpt));
        assertTrue(excerpt.contains("下周来取"));
        assertFalse(excerpt.contains("比分"));
        assertNull(WriterContextSupport.sourceExcerpt(text, "齿轮坏了……座钟翻过来", 500, ""));
        assertNull(WriterContextSupport.sourceExcerpt(text, "座钟翻过来…已经修好", 500, ""));
        assertNull(WriterContextSupport.sourceExcerpt(text + "齿轮坏了", "齿轮坏了", 500, ""));
        assertNull(WriterContextSupport.sourceExcerpt(text, "齿轮坏了", 500, "齿轮坏了"));
    }

    private static ScenePlan scene(String id, int no, String quote) {
        return new ScenePlan(id, List.of("林舟"), "核对约定", null, List.of(), null,
                null, List.of(), null, null).withRecall(new SceneRecall(no, quote));
    }

    @Test
    void verifiedWindowPrecedesOptionalRecallAndIsNotRepeated() throws Exception {
        var ref = new cn.novel.yonren.domain.novel.model.valobj.plan.FactReference(
                "ITEM", 2, null, "座钟", "已归还", "座钟已经还了。");
        var first = scene("first", 1, "取钟");
        var second = new ScenePlan("second", List.of("林舟"), "查账", "", List.of(ref),
                null, null, List.of(), null, null);
        var item = ChapterPlanItemEntity.builder().scenes(List.of(first, second)).build();
        var repo = Mockito.mock(IStoryRepository.class);
        var dir = Path.of("book");
        Mockito.when(repo.readChapter(dir, 1)).thenReturn(ChapterContentEntity.builder().chapterNo(1)
                .content("取钟" + "甲".repeat(486)).build());
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(1).build());
        var windows = Map.of(ref, "座钟已经还了。");
        var hits = WriterContextSupport.assembleSceneRecalls(item, history, 3, windows, repo, dir, "");
        assertEquals(Map.of("second", "[第2章原文]\n座钟已经还了。"), hits);
        var shown = WriterContextSupport.assembleSceneRecalls(item, history, 3, windows, repo, dir, "座钟已经还了。");
        assertEquals(List.of("first"), List.copyOf(shown.keySet()));
    }

    @Test
    void originalOnlyOnceWithSharedBudgetAndNoStaleFallback() throws Exception {
        var repo = Mockito.mock(IStoryRepository.class);
        var dir = Path.of("book");
        String a = "甲".repeat(241), b = "乙".repeat(241);
        var body = ChapterContentEntity.builder().chapterNo(1).content(a + "\n" + b).build();
        Mockito.when(repo.readChapter(dir, 1)).thenReturn(body);
        var old = ChapterSummaryEntity.builder().chapterNo(1)
                .manuscriptHash(cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript.of(body).hash()).build();
        var item = ChapterPlanItemEntity.builder().scenes(List.of(scene("s1", 1, a), scene("s2", 1, a),
                scene("s3", 1, b), scene("s4", 5, "未来"))).build();
        var hits = WriterContextSupport.assembleSceneRecalls(item, List.of(old), 5, Map.of(), repo, dir, "");
        assertEquals(List.of("s1", "s3"), List.copyOf(hits.keySet()));
        assertEquals(500, hits.values().stream().mapToInt(v -> v.length() + 1).sum());
        Mockito.verify(repo).readChapter(dir, 1);
        body.setContent(a + "\n" + b + "改");
        assertTrue(WriterContextSupport.assembleSceneRecalls(item, List.of(old), 5, Map.of(), repo, dir, "").isEmpty());
        old.setManuscriptHash(null);
        assertEquals(1, WriterContextSupport.assembleSceneRecalls(item, List.of(old), 5, Map.of(), repo, dir, "").size());
    }

    @Test
    void relevantContinuityReturnsEmptyWhenAutoExtractForeshadowDisabled() {
        var memory = new ChapterMemoryService(new ForeshadowPriorityService());
        var seed = new ChapterSummaryEntity.SeedEntry("谢云舟在湖西乱石滩藏下旧契", "谢云舟在湖西乱石滩藏下旧契。", 4);
        seed.setForeshadowId("F1-1");
        var summary = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .foreshadowingNew(List.of("谢云舟在湖西乱石滩藏下旧契"))
                .foreshadowSeeds(List.of(seed))
                .build();
        var item = ChapterPlanItemEntity.builder()
                .chapterNo(2)
                .goal("谢云舟核对湖西乱石滩方位。")
                .build();

        assertEquals("", WriterContextSupport.relevantContinuity(memory, List.of(summary), item, null, false),
                "关闭自动伏笔时即使命中人名或4字短串也不得召回旧自动伏笔线索");
        String enabled = WriterContextSupport.relevantContinuity(memory, List.of(summary), item, null, true);
        assertTrue(enabled.contains("【与本章有关的未收线索】"), enabled);
        assertTrue(enabled.contains("谢云舟在湖西乱石滩藏下旧契"), enabled);
    }
}
