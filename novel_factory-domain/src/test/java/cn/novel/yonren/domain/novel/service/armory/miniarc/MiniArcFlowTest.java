package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcFactChange;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcNearSource;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcProgress;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcReview;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.BibleFact;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate;
import cn.novel.yonren.types.enums.ModelScene;
import cn.novel.yonren.types.exception.AppException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 新小幕核心契约：事实身份重放、实写主线时钟、无损分章、来源映射与检索缓存。 */
class MiniArcFlowTest {

    private static BibleFact fact(String factId, String key, String cat, String value, int ch) {
        return new BibleFact(key, cat, value, ch, null, "MODEL", factId);
    }

    private static ChapterSummaryEntity arcEnd(int start, int end, List<ArcFactChange> changes, String brief) {
        return ChapterSummaryEntity.builder().chapterNo(end)
                .summary(brief)
                .arcReview(ArcReview.builder().startChapter(start).brief(brief).build())
                .factChanges(changes)
                .build();
    }

    @Test
    void unselectedFactsSurviveAndDifferentSameNameAgreementsCoexistUntilTargetedEnd() {
        ArcFactChange a1 = new ArcFactChange("周末安排", "AGREEMENT", "一起去邻镇进绸缎", "SET", "约好一起去邻镇进绸缎", 1,
                "1-1", null, 1, 1);
        ArcFactChange a2 = new ArcFactChange("周末安排", "AGREEMENT", "教阿青认秤", "SET", "得空教他认秤", 1,
                "1-2", null, 2, 2);
        ArcFactChange home = new ArcFactChange("住所", "HOME", "城南旧巷", "SET", "住在城南旧巷", 1,
                "1-3", null, 3, 3);
        var h1 = arcEnd(1, 1, List.of(a1, a2, home), "第一幕约定");

        // 第二幕完全没提到“教认秤”和“住所”，也没有选它们进正文——绝不删除
        var h2 = arcEnd(2, 2, List.of(), "第二幕日常琐事");
        List<ChapterSummaryEntity> history = List.of(h1, h2);
        List<BibleFact> current = DynamicBible.currentFacts(history, 3, null);
        assertEquals(3, current.size(), "未提及、未选中的状态不能因开新幕被清空");

        // 第三幕明确只履行“一起出行”（ref 指向 1-1），END 必须只退出出行，不影响同键的另一项约定
        ArcFactChange endTrip = new ArcFactChange("周末安排", "AGREEMENT", null, "END", "已从邻镇回来", 3,
                "1-1", null, 1, 1);
        var h3 = arcEnd(3, 3, List.of(endTrip), "第三幕出行归来");
        List<BibleFact> afterEnd = DynamicBible.currentFacts(List.of(h1, h2, h3), 4, null);
        assertEquals(2, afterEnd.size());
        assertTrue(afterEnd.stream().anyMatch(f -> "教阿青认秤".equals(f.getValue())));
        assertTrue(afterEnd.stream().anyMatch(f -> "城南旧巷".equals(f.getValue())));
        assertTrue(afterEnd.stream().noneMatch(f -> "一起去邻镇进绸缎".equals(f.getValue())));

        // 已 END 事项仍保留在历史 factChanges 与原文检索可及范围内
        assertTrue(h3.getFactChanges().get(0).getOperation().equals("END"));
        assertEquals("已从邻镇回来", h3.getFactChanges().get(0).getEvidence());
    }

    @Test
    void mixedHistoryInitializesFromLegacyViewBeforeFirstNewArcThenOnlyReplaysNewChanges() {
        var legacyStart = ChapterSummaryEntity.ArcStart.builder().goal("旧幕").bible(List.of(
                new BibleFact("旧债", "ASSET", "五十两", 1, null, "MODEL"),
                new BibleFact("路费", "ASSET", "十两", 1, null, "MODEL"))).build();
        var legacyCh1 = ChapterSummaryEntity.builder().chapterNo(1).arcStart(legacyStart).build();
        var legacyCh2 = ChapterSummaryEntity.builder().chapterNo(2)
                .factChanges(List.of(new ArcFactChange("旧债", "ASSET", "三十两", "SET", "还了二十两", 2))).build();
        var newCh3 = arcEnd(3, 3, List.of(new ArcFactChange("路费", "ASSET", "五两", "SET", "又花五两", 3,
                null, null, null, null)), "第三幕").toBuilder().build();
        // 为新变更补 factId 场景同时验证旧键兼容更新
        var newCh4 = arcEnd(4, 5, List.of(
                new ArcFactChange("新约定", "AGREEMENT", "月底还书", "SET", "说好月底还书", 4, "4-1", null, 2, 2)),
                "四五幕").toBuilder().chapterNo(5).build();

        List<ChapterSummaryEntity> history = List.of(legacyCh1, legacyCh2, newCh3, newCh4);
        var facts = DynamicBible.currentFacts(history, 6, null);
        // 旧视图里已还到三十两的旧债保留，不因进入新流程重置回五十两
        assertEquals("三十两", facts.stream().filter(f -> "旧债".equals(f.getKey())).findFirst().orElseThrow().getValue());
        // 旧键兼容更新命中原来源旧项
        assertEquals("五两", facts.stream().filter(f -> "路费".equals(f.getKey())).findFirst().orElseThrow().getValue());
        assertTrue(facts.stream().anyMatch(f -> "4-1".equals(f.getFactId())));
    }

    @Test
    void authorCorrectionOverridesCurrentFactsAtEffectiveChapter() {
        var entry = new StoryAuthoringSnapshot.Entry("c1", StoryAuthoringSnapshot.Kind.ITEM, "存款",
                StoryAuthoringSnapshot.Operation.EXTRACTION_CORRECTION, "1000", "800", "作者核对",
                1, "h", "正文里其实是八百", 3, StoryAuthoringSnapshot.Status.AUTHOR_CORRECTED);
        var story = StoryContextEntity.builder().storyAuthoring(new StoryAuthoringSnapshot(
                3, "r", "h", 3, Map.of(), List.of(entry), "OFF", null)).build();
        var ch1 = arcEnd(1, 1, List.of(new ArcFactChange("存款", "ASSET", "1000", "SET", "正文里其实是八百", 1)),
                "存了一千");
        var ch2 = ChapterSummaryEntity.builder().chapterNo(2).summary("第二章").build();
        List<ChapterSummaryEntity> history = List.of(ch1, ch2);

        // 纠错第 3 章生效：写第 2 章时（chapterNo=2）仍是 1000，写第 3 章时变为 800
        var beforeEffective = DynamicBible.currentFacts(history, 2, story);
        assertEquals("1000", beforeEffective.get(0).getValue());
        var effective = DynamicBible.currentFacts(history, 3, story);
        assertEquals("800", effective.get(0).getValue());
        assertEquals("AUTHOR", effective.get(0).getSource());
    }

    @Test
    void arcClockUsesActualManuscriptDateAndNeverMovesOnFlashbackAppointmentOrBareWeekday() {
        StoryClock prevClock = StoryClock.builder().elapsedDays(10).dayPhase(StoryClock.DayPhase.EVENING)
                .displayTime("2002年5月18日 周六 傍晚").build();
        StoryDate prevDate = StoryDate.ofStrict(2002, 5, 18);

        // 闰日：2004-02-28 的次日是 2004-02-29 周日
        StoryClock leapPrev = StoryClock.builder().elapsedDays(60).displayTime("2004年2月28日 周六").build();
        var leap = MiniArcClock.resolveArcTime(leapPrev, StoryDate.ofStrict(2004, 2, 28),
                "次日清晨", "次日清晨，雨停了。", null, "第二天没见着人，次日清晨，雨停了。他推门出去。");
        assertEquals("CURRENT", leap.timePointScope());
        assertTrue(leap.timePoint().contains("2004年2月29日"), leap.timePoint());
        assertTrue(leap.timePoint().contains("周日"), leap.timePoint());
        assertEquals(61, leap.clock().getElapsedDays());

        // 跨月跨年正文绝对日期优先于预期
        var crossYear = MiniArcClock.resolveArcTime(prevClock, prevDate, "2003年1月2日", "已是2003年1月2日", null,
                "转眼到了年关，已是2003年1月2日。他合上账本。");
        assertEquals("CURRENT", crossYear.timePointScope());
        assertTrue(crossYear.timePoint().contains("2003年1月2日"));

        // 回忆旧日期不推进也不倒退
        var flashback = MiniArcClock.resolveArcTime(prevClock, prevDate, "2002年5月10日",
                "那是2002年5月10日的事", null, "他想起那是2002年5月10日的事，当时还没搬家。");
        assertEquals("PENDING", flashback.timePointScope());
        assertNull(MiniArcClock.latestExactDate(List.of(
                ChapterSummaryEntity.builder().chapterNo(1).timePoint("2002年5月18日")
                        .storyClock(prevClock).timePointScope("CURRENT").build(),
                ChapterSummaryEntity.builder().chapterNo(2).timePoint(flashback.timePoint())
                        .storyClock(flashback.clock()).timePointScope(flashback.timePointScope()).build())));

        // 未来约定日期不移动主线时钟
        var future = MiniArcClock.resolveArcTime(prevClock, prevDate, "2002年5月25日",
                "约好2002年5月25日交货", null, "两人约好2002年5月25日交货，随后各自散了。");
        assertEquals("PENDING", future.timePointScope());

        // 只给周日到周六不能断言隔一天也不能断言隔六天
        var sundayOnly = MiniArcClock.resolveArcTime(prevClock, prevDate, "周日", "周日傍晚才收摊", null,
                "一晃到了周日傍晚才收摊，他把门板一块块上好。");
        assertEquals("PENDING", sundayOnly.timePointScope());
        assertEquals("周日", sundayOnly.timePoint());
        assertEquals(10, sundayOnly.clock().getElapsedDays().intValue(), "未确认天数不能瞎推");

        // 模糊下旬保留精度，且 latestTimeDisplay 不向前捞旧精确锚伪装成当前日期
        var monthEnd = MiniArcClock.resolveArcTime(prevClock, prevDate, "2002年5月下旬", "五月下旬的风已经暖了",
                null, "五月下旬的风已经暖了，铺子还没盘出去。");
        assertEquals("2002年5月下旬", monthEnd.timePoint());
        List<ChapterSummaryEntity> chain = List.of(
                ChapterSummaryEntity.builder().chapterNo(1).timePoint("2002年5月18日")
                        .storyClock(prevClock).timePointScope("CURRENT").build(),
                ChapterSummaryEntity.builder().chapterNo(2).timePoint(monthEnd.timePoint())
                        .storyClock(monthEnd.clock()).timePointScope(monthEnd.timePointScope()).build());
        String display = MiniArcClock.latestTimeDisplay(chain);
        assertTrue(display.startsWith("2002年5月下旬"), display);
        assertFalse(display.contains("2002年5月18日"), "不能拿旧精确日期伪装当前时间");
        assertNull(MiniArcClock.latestExactDate(chain));

        // 引文不在正文中不得作为时钟依据
        var fakeEvidence = MiniArcClock.resolveArcTime(prevClock, prevDate, "2002年5月20日",
                "正文不存在的句子", null, "正文只有这一句。");
        assertEquals("PENDING", fakeEvidence.timePointScope());
    }

    @Test
    void uncertainClockDoesNotCarryAnUnsupportedYearAcrossNewYear() {
        var previous = StoryClock.builder().displayTime("2002年除夕夜").build();
        String evidence = "消息传来时，已经是阳历四月了。";
        var time = MiniArcClock.resolveArcTime(previous, null, "2002年4月", evidence, null,
                "过了正月。\n" + evidence);
        assertEquals("4月", time.timePoint());
        assertEquals("4月", time.clock().getDisplayTime());
        assertEquals("PENDING", time.timePointScope());
        var explicit = MiniArcClock.resolveArcTime(previous, null, "2003年4月", evidence, null,
                "2003年春，店里渐渐忙起来。\n" + evidence);
        assertEquals("2003年4月", explicit.timePoint());
    }

    @Test
    void rejectedClockEvidenceCannotAdvanceOrReplaceMainTime() {
        var prev = StoryClock.builder().elapsedDays(10).displayTime("2026年3月1日").build();
        var date = StoryDate.ofStrict(2026, 3, 1);
        for (String evidence : List.of("他们约好2026年3月8日见面。", "他回忆起2026年3月8日的那一幕。", "上午吃完饭，他出门了。")) {
            var tm = MiniArcClock.resolveArcTime(prev, date, "2026年3月8日", evidence, 7, evidence);
            assertEquals("PENDING", tm.timePointScope());
            assertEquals(10, tm.clock().getElapsedDays());
            assertEquals(prev.getDisplayTime(), tm.timePoint());
            assertNull(tm.timePointEvidence());
        }
        var noDate = MiniArcClock.resolveArcTime(prev, null, "过了三天", "过了三天", 3, "过了三天。");
        assertEquals(13, noDate.clock().getElapsedDays());
        assertEquals("过了三天", noDate.timePoint());
    }

    @Test
    void splitterHandlesBlankLinesDuplicatesUnorderedMissingTailOverLimitAndLosslessReassembly() {
        String raw = "第一段只有五字。\n\n第二段：“留十块钱的货。”\n\n\n第三段：“最迟下周五回话。”\n第四段收尾。\n第五段余韵。\n";
        // 乱序 + 重复末段 + 缺尾切点
        List<MiniArcSplitter.ChapterSlice> slices = MiniArcSplitter.split(raw,
                List.of(new MiniArcSplitter.CutItem(3, "第三段", "s3"),
                        new MiniArcSplitter.CutItem(1, "首章", "s1"),
                        new MiniArcSplitter.CutItem(3, "重复三", "s3b")), 5, 10);
        // 重复 3 去重为 1、3，因 3 < 全文 5 段自动补末切点 5 → 共 3 章，末切点必须覆盖全文
        assertEquals(3, slices.size());
        assertEquals(10, slices.get(0).chapterNo());
        assertEquals("首章", slices.get(0).title());
        assertEquals("第三段", slices.get(1).title());
        assertEquals(2, slices.get(1).startParagraph());
        assertEquals(3, slices.get(1).endParagraph());
        assertTrue(slices.get(1).content().contains("第二段") && slices.get(1).content().contains("第三段")
                && !slices.get(1).content().contains("第四段"));
        assertEquals(4, slices.get(2).startParagraph());
        assertEquals(5, slices.get(2).endParagraph());
        assertEquals("第四段收尾。\n第五段余韵。", slices.get(2).content());
        assertTrue(MiniArcSplitter.verifyLossless(raw, slices));

        // 超过本批准许章数：5 个切点压到 2 章，合并过短相邻段，合简介选原题，不裁正文
        List<MiniArcSplitter.CutItem> many = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            many.add(new MiniArcSplitter.CutItem(i, "题" + i, "述" + i));
        }
        String fiveParas = "甲。\n乙。\n丙。\n丁。\n戊。\n";
        List<MiniArcSplitter.ChapterSlice> merged = MiniArcSplitter.split(fiveParas, many, 2, 1);
        assertEquals(2, merged.size());
        assertEquals(5, merged.get(1).endParagraph());
        assertTrue(MiniArcSplitter.verifyLossless(fiveParas, merged));
        assertFalse(merged.get(0).summary().isBlank());

        // 切点全不可用：允许一章并覆盖全文
        List<MiniArcSplitter.ChapterSlice> fallback = MiniArcSplitter.split(fiveParas,
                List.of(new MiniArcSplitter.CutItem(99, "越界", null)), 3, 7);
        assertEquals(1, fallback.size());
        assertEquals(7, fallback.get(0).chapterNo());
        assertEquals("甲。\n乙。\n丙。\n丁。\n戊。", fallback.get(0).content());
        assertTrue(MiniArcSplitter.verifyLossless(fiveParas, fallback));

        // 单段正文 -> 一章
        assertEquals(1, MiniArcSplitter.split("独段。", List.of(), 4, 2).size());
    }

    @Test
    void chapterLimitMergesShortestCombinedSpanIncludingLastAndKeepsSentencePunctuation() {
        String raw = String.join("\n\n", "甲".repeat(1200), "乙".repeat(1300), "丙".repeat(1350), "丁".repeat(181));
        var cuts = List.of(new MiniArcSplitter.CutItem(1, "一", "约好。"),
                new MiniArcSplitter.CutItem(2, "二", "出发。"),
                new MiniArcSplitter.CutItem(3, "三", "买糕"),
                new MiniArcSplitter.CutItem(4, "四", "回家。"));
        var three = MiniArcSplitter.split(raw, cuts, 3, 1);
        assertEquals(List.of(1, 2, 4), three.stream().map(MiniArcSplitter.ChapterSlice::endParagraph).toList());
        var two = MiniArcSplitter.split(raw, cuts, 2, 1);
        assertEquals(List.of("约好。出发。", "买糕；回家。"), two.stream().map(MiniArcSplitter.ChapterSlice::summary).toList());
        assertTrue(MiniArcSplitter.verifyLossless(raw, two));
    }

    @Test
    void summaryArtifactsMapParagraphRangesToActualChaptersAndDropUnverifiableSources() {
        String raw = "段一林叔推过烟盒。\n段二“留十块钱的货，最迟下周五回话。”\n"
                + "段三阿青记下条件。\n段四隔日渡口起雾。\n段五两人改走陆路。";
        // 固定切成两章：ch1 = 段1-2，ch2 = 段3-5
        var slices = MiniArcSplitter.split(raw, List.of(
                new MiniArcSplitter.CutItem(2, "留货", "林叔留货让阿青下周回话"),
                new MiniArcSplitter.CutItem(5, "改道", "阿青改走陆路")), 5, 3);

        var gateway = mock(LlmGateway.class);
        String modelJson = """
                {"brief":"林叔留货限定下周五回话，阿青随后改走陆路。",
                 "chapters":[{"end":2,"title":"留货","summary":"林叔留货让阿青下周回话"},{"end":5,"title":"改道","summary":"阿青改走陆路"}],
                 "factUpdates":[
                   {"ref":null,"key":"留货条件","category":"AGREEMENT","value":"留十块钱的货，最迟下周五回话","operation":"SET","paragraphStart":2,"paragraphEnd":3,"evidence":"留十块钱的货，最迟下周五回话"},
                   {"ref":"B9","key":"鬼条件","operation":"END","paragraphStart":1,"paragraphEnd":1},
                   {"ref":null,"key":"编造","category":"OTHER","value":"不存在的事","operation":"SET","paragraphStart":88,"paragraphEnd":99,"evidence":"原文根本没有这句"}
                 ],
                 "progress":[
                   {"outlineRef":"留货与回话","outcome":"林叔答应留十块钱的货到下周五","paragraphStart":2,"paragraphEnd":2},
                   {"outlineRef":"假出处","outcome":"没有出处的事","paragraphStart":50,"paragraphEnd":60}
                 ],
                 "timePoint":"次日","timePointEvidence":"段四隔日渡口起雾","deltaDays":null}
                """;
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn(modelJson);
        var service = new MiniArcSummaryService(gateway);

        // 已有旧项供 prompt B 编号映射（prompt 中若只放 1 项则 B1；这里用 mapArtifacts 的旧 ref 表）
        var oldFact = fact("1-5", "留货条件", "AGREEMENT", "等候回话", 1);
        var refs = List.of(new MiniArcSummaryService.OldFactRef("B1", oldFact));
        var result = service.summarizeArc(new cn.novel.yonren.domain.novel.model.valobj.StoryVO(),
                raw, 3, "2002年5月18日", "留货与回话", List.of(oldFact), new java.util.HashMap<>(), List.of());
        assertEquals("B1", result.oldFactRefs().get(0).ref());

        // 手工把 B9 不存在验证在 mapArtifacts 中不执行破坏性 END
        var artifacts = service.mapArtifacts(result, raw, slices,
                StoryClock.builder().elapsedDays(5).displayTime("2002年5月18日").build(),
                StoryDate.ofStrict(2002, 5, 18), "留货与回话");
        assertEquals(1, artifacts.factChanges().size(), "来源不可定位与不存在 ref 的变更不得入账");
        ArcFactChange change = artifacts.factChanges().get(0);
        assertEquals(Integer.valueOf(3), change.getChapterNo(), "来源跨到第4章的变更起始章为第3章");
        assertEquals(Integer.valueOf(4), change.getEndChapterNo());
        assertNotNull(change.getFactId());
        assertTrue(slices.get(0).content().contains(change.getEvidence()) || change.getEvidence().contains("留十块钱的货"));

        assertEquals(1, artifacts.progress().size());
        ArcProgress p = artifacts.progress().get(0);
        assertEquals(Integer.valueOf(3), p.getChapterNo());
        assertEquals(Integer.valueOf(2), p.getParagraphStart(), "段2 在第一章 slices(3章起,段1-2) 内是本章第2个自然段");
        assertEquals(Integer.valueOf(2), p.getParagraphEnd());
        assertTrue(slices.get(0).content().contains(p.getEvidence()));
        assertEquals("CURRENT", artifacts.arcTime().timePointScope());
        assertTrue(artifacts.arcTime().timePoint().contains("2002年5月19日"), artifacts.arcTime().timePoint());
    }

    @Test
    void chapterOnlySummariesBuildOneReviewWithoutIndependentRetelling() {
        var gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn("""
                {"chapters":[{"end":1,"summary":"小林听完故事睡着了。"},{"end":2,"summary":"父亲答应不入股。"}],
                 "result":"父亲答应不入股。","factUpdates":[]}
                """);
        var service = new MiniArcSummaryService(gateway);
        String raw = "母亲哄小林睡着了。\n父亲答应不入股。";
        var review = service.summarizeArc(null, raw, 8, null, "", List.of(), null, List.of());
        var request = ArgumentCaptor.forClass(LlmCall.class);
        verify(gateway).complete(any(), request.capture());
        String prompt = request.getValue().getUserPrompt();
        assertFalse(prompt.contains("brief"));
        assertTrue(prompt.contains("只概括本章段落"));
        assertTrue(prompt.contains("只输出 JSON：{\"chapters\""));
        var slices = MiniArcSplitter.split(raw, review.output().getChapters(), 2, 8);
        var art = service.mapArtifacts(review, raw, slices, null, null, "");
        var stored = MiniArcSummaryService.buildArcReview(slices, art, null, null);
        assertEquals("第8章：小林听完故事睡着了。\n第9章：父亲答应不入股。", stored.getBrief());
        assertEquals("父亲答应不入股。", stored.getResult());
    }

    @Test
    void misplacedArcFieldsRetryInsteadOfSilentlyDroppingFacts() {
        var gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn("""
                {"chapters":[{"end":1,"summary":"搬家","result":"已搬家","factUpdates":[]}]}
                """, """
                {"chapters":[{"end":1,"summary":"搬家"}],"result":"已搬家",
                 "factUpdates":[{"key":"住所","value":"新街","operation":"SET","paragraphStart":1,"paragraphEnd":1}]}
                """);
        var review = new MiniArcSummaryService(gateway).summarizeArc(null, "搬到了新街。", 1,
                null, "", List.of(), null, List.of());
        verify(gateway, times(2)).complete(any(), any());
        assertEquals("新街", review.output().getFactUpdates().get(0).getValue());
        assertEquals("已搬家", review.output().getResult());
    }

    @Test
    void fixedReviewRejectsRegroupingAndRetriesWithSameManuscript() {
        LlmGateway gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn(
                "{\"brief\":\"全幕\",\"chapters\":[{\"end\":2,\"summary\":\"错误合章\"}]}",
                "{\"brief\":\"全幕\",\"chapters\":[{\"end\":1,\"summary\":\"甲\"},{\"end\":2,\"summary\":\"乙\"}]}");
        var service = new MiniArcSummaryService(gateway);
        var review = service.summarizeArc(null, "甲章。\n乙章。", 1, null, null, List.of(), null, List.of(1, 2));
        assertEquals("甲", review.output().getChapters().get(0).getSummary());
        var calls = ArgumentCaptor.forClass(LlmCall.class);
        verify(gateway, times(2)).complete(any(), calls.capture());
        assertTrue(calls.getAllValues().get(1).getUserPrompt().contains("只能有 2 项，end 必须依次为 [1, 2]"));
        for (var call : calls.getAllValues()) {
            assertTrue(call.getUserPrompt().contains("end 依次为 [1, 2]"));
            assertTrue(call.getUserPrompt().contains("[1] 甲章。\n[2] 乙章。"));
        }
    }

    @Test
    void crossChapterSourceIncludesAnswerAndMissingKeySkipsOnlyTheInvalidFact() throws Exception {
        String question = "要十元定金？", answer = "不用，周五回话。";
        String raw = "开头。\n" + question + "\n" + answer + "\n后文。";
        var slices = MiniArcSplitter.split(raw, List.of(new MiniArcSplitter.CutItem(2)), 2, 7);
        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setFactUpdates(List.of(
                new MiniArcSummaryService.FactUpdateItem(null, null, null, "无键", "SET", 1, 1, null),
                new MiniArcSummaryService.FactUpdateItem(null, "定金", "AGREEMENT", "不用", "SET", 2, 3, question)));
        out.setProgress(List.of(new MiniArcSummaryService.ProgressItem("交易", "无须定金", 2, 3)));
        var result = new MiniArcSummaryService(null).mapArtifacts(
                new MiniArcSummaryService.ArcReviewResult(out, List.of()), raw, slices, null, null, "");
        assertEquals(1, result.factChanges().size());
        var change = result.factChanges().get(0);
        assertEquals(question, change.getEvidence(), "事实只存模型给出的逐字短句");
        assertEquals(question + "\n" + answer, result.progress().get(0).getEvidence());
        assertEquals(8, result.progress().get(0).getEndChapterNo());
        assertEquals(1, change.getParagraphEnd());
        var repo = mock(IStoryRepository.class);
        var dir = Path.of("cross");
        for (var slice : slices) {
            when(repo.readChapter(dir, slice.chapterNo())).thenReturn(ChapterContentEntity.builder()
                    .chapterNo(slice.chapterNo()).content(slice.content()).build());
        }
        var lookup = HistoryManuscriptLookupService.load(repo, dir, 9, null);
        var passage = lookup.sourceWindow(7, 8, 2, 1, change.getEvidence());
        assertEquals(question + "\n\n" + answer, passage.text());
        assertEquals(passage, lookup.sourceWindow(7, 8, 2, 1, null));
    }

    @Test
    void factsKeepCoordinatesWithoutCopyingMissingMismatchedOrLongQuotes() {
        String longLine = "他把合同从头念了一遍。".repeat(10);
        String raw = "甲借十两。\n乙借十两。\n丙借十两。\n" + longLine + "\n周六还清。";
        var out = new MiniArcSummaryService.ArcReviewOutput();
        var first = new MiniArcSummaryService.FactUpdateItem(null, "借款", "ASSET", "十两", "SET", 1, 1, null);
        out.setFactUpdates(List.of(first, first,
                new MiniArcSummaryService.FactUpdateItem(null, "借款", "ASSET", "十两", "SET", 2, 2, null),
                new MiniArcSummaryService.FactUpdateItem(null, "借款", "ASSET", "十两", "SET", 3, 3, "甲借十两。"),
                new MiniArcSummaryService.FactUpdateItem(null, "合同", "OTHER", "已宣读", "SET", 4, 4, longLine),
                new MiniArcSummaryService.FactUpdateItem(null, "期限", "AGREEMENT", "周六", "SET", null, null, "周六还清")));
        var changes = new MiniArcSummaryService(null).mapArtifacts(
                new MiniArcSummaryService.ArcReviewResult(out, List.of()), raw,
                MiniArcSplitter.split(raw, List.of(), 1, 1), null, null, "").factChanges();
        assertEquals(List.of(1, 2, 3, 4, 5), changes.stream().map(ArcFactChange::getParagraphStart).toList(),
                "新增项按段号定位，错段引文和超长引文不写入");
        assertNotEquals(changes.get(0).getFactId(), changes.get(1).getFactId());
        assertTrue(changes.subList(0, 4).stream().allMatch(c -> c.getEvidence() == null));
        assertEquals("周六还清", changes.get(4).getEvidence());
        assertEquals(5, DynamicBible.currentFacts(List.of(arcEnd(1, 1, changes, "核账")), 2, null).size());
    }

    @Test
    void summaryFailureNeverPublishesBriefOnlySalvage() {
        LlmGateway gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn("{\"brief\":\"只抢救出来的半句\"");
        var service = new MiniArcSummaryService(gateway);
        String raw = "正文第一段。\n\n正文第二段。";
        AppException ex = assertThrows(AppException.class, () -> service.summarizeArc(
                new cn.novel.yonren.domain.novel.model.valobj.StoryVO(), raw, 1, null, null, List.of(), new java.util.HashMap<>(), List.of()));
        assertTrue(ex.getInfo().contains("整幕整理"));
        ArgumentCaptor<LlmCall> callCaptor = ArgumentCaptor.forClass(LlmCall.class);
        verify(gateway, times(2)).complete(any(), callCaptor.capture());
        assertTrue(callCaptor.getAllValues().stream().allMatch(c -> c.getScene() == ModelScene.CHAPTER_SUMMARY));
        assertTrue(callCaptor.getAllValues().stream().allMatch(c -> c.getLabel().contains("mini-arc-summary")));
    }

    @Test
    void rarerTermsOutrankCommonOnesAcrossChapters() throws Exception {
        var repo = mock(IStoryRepository.class);
        var dir = Path.of("rare");
        for (int chapter = 1; chapter <= 5; chapter++) {
            String topic = chapter == 1 ? "蓝琉璃" : "红砖墙";
            when(repo.readChapter(dir, chapter)).thenReturn(ChapterContentEntity.builder()
                    .chapterNo(chapter).content("他们沿小路经过" + topic + "，绕过山脚下的窄巷，随后向北驶去。").build());
        }
        var lookup = HistoryManuscriptLookupService.load(repo, dir, 6, null);
        assertEquals(1, lookup.search("蓝琉璃 红砖墙", 1, 500).get(0).chapterNo());
    }

    @Test
    void lookupAllowsMultiplePassagesPerChapterMergesNeighborsAndAppendsIncrementally() throws Exception {
        IStoryRepository repo = mock(IStoryRepository.class);
        Path dir = Path.of("fixture-lookup");
        String ch1 = String.join("\n",
                "开场闲谈天气很好。".repeat(8),
                "林掌柜把烟盒推过来：“十块钱的货给你留着。”",
                "阿青问：“最迟什么时候回话？”",
                "“最迟下周五，过时不候。”林掌柜说。",
                " filler ".repeat(40),
                " filler ".repeat(40),
                " filler ".repeat(40),
                " filler ".repeat(40),
                " filler ".repeat(40),
                "后来阿青去了渡口核对船期与舱位。");
        when(repo.readChapter(dir, 1)).thenReturn(ChapterContentEntity.builder().chapterNo(1).content(ch1).build());
        when(repo.readChapter(dir, 2)).thenReturn(ChapterContentEntity.builder().chapterNo(2)
                .content("次日阿青在码头等到天黑，没有见到货船进港卸货。").build());
        when(repo.readChapter(dir, 3)).thenReturn(ChapterContentEntity.builder().chapterNo(3)
                .content("第三天阿青终于拿到回信，说绸缎改走陆路。").build());

        var lookup = HistoryManuscriptLookupService.load(repo, dir, 2, null);
        var hits = lookup.search("十块钱的货 下周五 回话", 10, 4000);
        assertFalse(hits.isEmpty());
        assertTrue(hits.stream().anyMatch(h -> h.text().contains("十块钱的货") && h.text().contains("下周五")), () -> hits.toString());
        // 同一章不同段可分别入选或相邻合并；所有返回均为原串子串
        for (var h : hits) {
            assertTrue(ch1.substring(h.startOffset(), h.endOffset()).equals(h.text()));
        }
        var single = lookup.passagesForParagraphs(1, 2, 4);
        assertTrue(single.text().contains("十块钱的货") && single.text().contains("下周五"));

        // 批内新增两章增量追加：第 1 章只读过一次，不整本重读
        lookup.appendCommitted(repo, dir, 2, 3);
        verify(repo, times(1)).readChapter(dir, 1);
        verify(repo, times(1)).readChapter(dir, 2);
        verify(repo, times(1)).readChapter(dir, 3);
        assertEquals(3, lookup.cachedMaxChapter());
    }

    @Test
    void sourceWindowsDeduplicateSameChapterAndKeepCrossChapterParagraphCoordinatesSeparate() throws Exception {
        var repo = mock(IStoryRepository.class);
        var dir = Path.of("dedupe");
        String ch1 = "第一段问题：“要不要付定金？”\n第二段答复：“不用付定金，周五回话。”\n第三段余韵。";
        String ch2 = "第二幕第一段：“货备好了吗？”\n第二幕第二段：“备好了，等回话。”";
        when(repo.readChapter(dir, 1)).thenReturn(ChapterContentEntity.builder().chapterNo(1).content(ch1).build());
        when(repo.readChapter(dir, 2)).thenReturn(ChapterContentEntity.builder().chapterNo(2).content(ch2).build());
        var lookup = HistoryManuscriptLookupService.load(repo, dir, 3, null);
        var a = lookup.passagesForParagraphs(1, 1, 2);
        var b = lookup.passagesForParagraphs(1, 2, 3);
        var merged = lookup.mergeOverlapping(a, b);
        assertNotNull(merged);
        assertTrue(merged.text().contains("不用付定金"));
        var deduped = lookup.deduplicatePassages(List.of(a, b, a));
        assertEquals(1, deduped.size());
        assertTrue(deduped.get(0).text().contains("不用付定金"));
        var cross = lookup.passagesForRange(1, 2, 2, 2);
        assertNotNull(cross);
        assertTrue(cross.text().contains("周五回话") && cross.text().contains("备好了"));
        assertEquals(2, cross.paragraphStart(), "跨章首段号相对首章");
        assertEquals(2, cross.paragraphEnd(), "跨章末段号相对末章");
    }

    @Test
    void crossChapterWindowsMergeByChapterAndParagraphInEitherOrder() throws Exception {
        var repo = mock(IStoryRepository.class);
        var dir = Path.of("cross");
        when(repo.readChapter(dir, 1)).thenReturn(ChapterContentEntity.builder().content("甲\n问价？").build());
        when(repo.readChapter(dir, 2)).thenReturn(ChapterContentEntity.builder()
                .content("月租两百元。\n不收定金。\n散场。").build());
        var lookup = HistoryManuscriptLookupService.load(repo, dir, 3, null);
        var first = lookup.passagesForRange(1, 2, 1, 1);
        var second = lookup.passagesForRange(1, 2, 2, 2);
        var full = lookup.passagesForRange(1, 2, 1, 2);
        var answer = lookup.passagesForParagraphs(2, 1, 1);
        var extra = lookup.passagesForParagraphs(2, 3, 3);
        assertEquals(List.of(full), lookup.deduplicatePassages(List.of(first, full)));
        assertTrue(second.covers(answer));
        assertFalse(second.covers(extra));
        for (var windows : List.of(List.of(first, second, answer), List.of(answer, second, first))) {
            var result = lookup.deduplicatePassages(windows);
            assertEquals(1, result.size());
            assertEquals("1:1-2:2", result.get(0).sourceKey());
            assertEquals("甲\n问价？\n\n月租两百元。\n不收定金。", result.get(0).text());
        }
        assertEquals(List.of(second), lookup.deduplicatePassages(List.of(second, answer)));
        assertEquals(List.of(second, extra), lookup.deduplicatePassages(List.of(second, extra)));
    }

    @Test
    void oversizedCrossChapterSourcesCannotSwallowShorterHits() throws Exception {
        var repo = mock(IStoryRepository.class);
        var dir = Path.of("wide");
        when(repo.readChapter(dir, 1)).thenReturn(ChapterContentEntity.builder()
                .content("甲".repeat(500) + "\n租金多少？").build());
        when(repo.readChapter(dir, 2)).thenReturn(ChapterContentEntity.builder()
                .content("每月两百。\n" + "乙".repeat(500)).build());
        var lookup = HistoryManuscriptLookupService.load(repo, dir, 3, null);
        var wide = lookup.passagesForRange(1, 2, 1, 2);
        var exchange = lookup.passagesForRange(1, 2, 2, 1);
        assertTrue(wide.text().length() > 900, "按位置回读仍保留完整原文");
        assertNull(lookup.sourceWindow(1, 2, 1, 2, wide.text()), "过长的旧证据不整段回灌");
        assertNull(lookup.sourceWindow(1, 2, 1, 2, null));
        assertEquals("租金多少？", lookup.sourceWindow(1, null, null, null, "租金多少").text());
        assertEquals(List.of(exchange), lookup.deduplicatePassages(List.of(wide, exchange)));
        var left = lookup.passagesForRange(1, 2, 1, 1);
        var right = lookup.passagesForRange(1, 2, 2, 2);
        assertNull(lookup.mergeOverlapping(left, right));
        assertNull(lookup.mergeOverlapping(right, left));
        assertEquals(List.of(left), lookup.deduplicatePassages(List.of(right, left)));
    }

    @Test
    void legacyCatalogAndRenderHelpersRemainCompatible() {
        // selectBible 仅保留选中的键、AUTHOR 与 AGREEMENT
        var selected = DynamicBible.selectBible(List.of(
                new BibleFact("未选", "OTHER", "v", 1, null, "MODEL"),
                new BibleFact("约定", "AGREEMENT", "v", 1, null, "MODEL")), List.of());
        assertEquals(1, selected.size());
        assertEquals("约定", selected.get(0).getKey());
    }

    @Test
    void mapArtifactsBuildsResultAndNearSourcesFromFinalManuscriptAndTimeParagraph() {
        String raw = "段一林叔推过烟盒。\n段二“留十块钱的货，最迟下周五回话。”\n段三阿青记下条件。\n段四2002年5月19日清晨，渡口起雾。";
        var slices = MiniArcSplitter.split(raw, List.of(
                new MiniArcSplitter.CutItem(2, "留货", "林叔留货"),
                new MiniArcSplitter.CutItem(4, "次日", "阿青记下条件，次日渡口起雾")), 4, 3);
        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setResult("双方已同意保留场地，是否付款仍未交代。");
        out.setNearSources(List.of(
                new MiniArcSummaryService.NearSourceItem(2, 3),
                new MiniArcSummaryService.NearSourceItem(88, 99)));
        out.setTimePoint("2002年5月19日");
        out.setTimeParagraph(4);
        out.setFactUpdates(List.of(
                new MiniArcSummaryService.FactUpdateItem(null, "留货条件", "AGREEMENT",
                        "留十块钱的货，最迟下周五回话", "SET", 2, 2, "留十块钱的货，最迟下周五回话")));
        var artifacts = new MiniArcSummaryService(null).mapArtifacts(
                new MiniArcSummaryService.ArcReviewResult(out, List.of()), raw, slices,
                StoryClock.builder().elapsedDays(5).displayTime("2002年5月18日").build(),
                StoryDate.ofStrict(2002, 5, 18), "留货");
        assertEquals("双方已同意保留场地，是否付款仍未交代。", artifacts.result());
        assertEquals(1, artifacts.nearSources().size());
        ArcNearSource near = artifacts.nearSources().get(0);
        assertEquals(Integer.valueOf(3), near.getChapterNo());
        assertEquals(Integer.valueOf(4), near.getEndChapterNo());
        assertEquals(Integer.valueOf(2), near.getParagraphStart());
        assertEquals(Integer.valueOf(1), near.getParagraphEnd(), "跨章后段号分别相对所在章");
        assertEquals("CURRENT", artifacts.arcTime().timePointScope());
        assertTrue(artifacts.arcTime().timePoint().contains("2002年5月19日"));
    }

    @Test
    void repeatedUpdatesCompareAgainstLatestValueInSameArc() {
        String raw = "租金调到220。\n仍是220。\n最终改回200。";
        var slices = MiniArcSplitter.split(raw, List.of(new MiniArcSplitter.CutItem(3, "租金", "改回原价")), 1, 2);
        var old = fact("1-1", "月租", "ASSET", "200", 1);
        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setFactUpdates(List.of(
                new MiniArcSummaryService.FactUpdateItem("B1", "月租", "ASSET", "220", "SET", 1, 1, "租金调到220。"),
                new MiniArcSummaryService.FactUpdateItem("B1", "月租", "ASSET", "220", "SET", 2, 2, "仍是220。"),
                new MiniArcSummaryService.FactUpdateItem("B1", "月租", "ASSET", "200", "SET", 3, 3, "最终改回200。")));
        var review = new MiniArcSummaryService.ArcReviewResult(out,
                List.of(new MiniArcSummaryService.OldFactRef("B1", old)));
        var changes = new MiniArcSummaryService(null).mapArtifacts(review, raw, slices, null, null, "").factChanges();
        assertEquals(List.of("220", "200"), changes.stream().map(ArcFactChange::getValue).toList());
        var facts = DynamicBible.replayFactMap(List.of(arcEnd(2, 2, changes, "改回原价")), 3);
        assertEquals("200", facts.get("F:1-1").getValue());
    }

    @Test
    void malformedOptionalPositionsDoNotInvalidateReviewOrOtherSources() {
        var gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn("""
                {"brief":"留货","chapters":[{"end":2,"summary":"约定回话","timePoint":{},"timeParagraph":"坏段号"}],
                 "nearSources":[{"paragraphStart":"第1段","paragraphEnd":1},
                                {"paragraphStart":1,"paragraphEnd":"坏段号"},
                                {"paragraphStart":2,"paragraphEnd":2}],
                 "timeParagraph":"末段","timePoint":"2002年5月19日","timePointEvidence":"2002年5月19日"}
                """);
        var service = new MiniArcSummaryService(gateway);
        String raw = "2002年5月19日。\n下周五回话。";
        var review = service.summarizeArc(null, raw, 1, null, "", List.of(), null, List.of());
        verify(gateway).complete(any(), any());
        var slices = MiniArcSplitter.split(raw, review.output().getChapters(), 1, 1);
        var artifacts = service.mapArtifacts(review, raw, slices, null, null, "");
        assertEquals("第1章：约定回话", MiniArcSummaryService.buildArcReview(slices, artifacts, null, null).getBrief());
        assertEquals(List.of(2), artifacts.nearSources().stream().map(ArcNearSource::getParagraphStart).toList());
        assertEquals("CURRENT", artifacts.arcTime().timePointScope());
    }

    @Test
    void reviewAcceptsQuotedNullForNewSetOnly() {
        var gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn("""
                {"brief":"周慧答应指导。","chapters":[{"end":2,"summary":"答疑"}],
                 "factUpdates":[
                   {"ref":"null","key":"周慧对陆瑾瑜的私人指导约定","category":"AGREEMENT","value":"可随时请教，书可让清欢带来","operation":"SET","paragraphStart":1,"paragraphEnd":2},
                   {"ref":"null","key":"旧约定","operation":"END","paragraphStart":1,"paragraphEnd":2},
                   {"ref":"B99","key":"未知编号","value":"不能新增","operation":"SET","paragraphStart":1,"paragraphEnd":2}]}
                """);
        String raw = "“如果我自己看书，看到不懂的，可以问你吗？”\n“你什么时候想问，就什么时候问。老师家里的书，你想看，也可以让清欢带给你。”";
        var service = new MiniArcSummaryService(gateway);
        var old = fact("1-1", "旧约定", "AGREEMENT", "借书", 1);
        var review = service.summarizeArc(null, raw, 2, null, "", List.of(old), null, List.of());
        var call = ArgumentCaptor.forClass(LlmCall.class);
        verify(gateway).complete(any(), call.capture());
        String prompt = call.getValue().getUserPrompt();
        assertTrue(prompt.contains("\"factUpdates\":[{\"ref\":null"));
        assertTrue(prompt.contains("核对行动者和承诺人"));
        var slices = MiniArcSplitter.split(raw, review.output().getChapters(), 1, 2);
        var changes = service.mapArtifacts(review, raw, slices, null, null, "").factChanges();
        assertEquals(1, changes.size());
        assertEquals("周慧对陆瑾瑜的私人指导约定", changes.get(0).getKey());
        assertNotEquals(old.getFactId(), changes.get(0).getFactId());
    }

    @Test
    void reviewPrioritizesExistingFactsAndKeepsDeadlinesRelativeToTheOriginalScene() {
        String prompt = new MiniArcSummaryService(null).buildArcReviewPrompt(
                "除夕", "", "[B1] 供货商当时说下个月给\n", "[1] 他说过了十五才来。", List.of());
        assertTrue(prompt.contains("期限从当时说话算起"));
        assertTrue(prompt.contains("明确兑现、结清或失效用 END"));
        assertTrue(prompt.contains("部分完成用 SET 留下余项"));
        assertTrue(prompt.contains("key 原样复制对应旧项 key：后的名称，旧名过时也不改"));
        assertTrue(prompt.contains("SET 保留仍有效的条件、数额和相对期限"));
        assertTrue(prompt.contains("保留有效数额和期限参照"));
        assertTrue(prompt.contains("下一步待办只放 nearSources"));
    }

    @Test
    void fixedChapterReviewRequestsFirstPricesAndOnlyDirectlySupportedFinalFacts() {
        String prompt = new MiniArcSummaryService(null).buildArcReviewPrompt(
                null, "", "", "[1] 新铺开张，茶水每碗三文。\n[2] 当晚改为两文。", List.of(1, 2));
        assertTrue(prompt.contains("先查旧项。确实改变才提交，更新或结束旧项时，ref 填方括号内编号，key 原样复制对应旧项 key：后的名称，旧名过时也不改"));
        assertTrue(prompt.contains("首次明确的常驻人物姓名、基础关系与年龄差，重要归属和常驻地点、经营定价、借还与持续规矩"));
        assertTrue(prompt.contains("数额和单位照录原文，不换算；借还写清方向，期限从当时说话算起"));
        assertTrue(prompt.contains("能分别改变就分条，身份单列 IDENTITY"));
        assertTrue(prompt.contains("新 key 写稳定主体和具体事项，value 只写现值"));
        assertTrue(prompt.contains("当前年龄、临时安排、日常物件和一次性收支不新建"));
        assertTrue(prompt.contains("新项 SET，ref 为 null"));
        assertTrue(prompt.contains("evidence 连续摘录直接证明这次变化的原文短句（≤50字）"));
        assertTrue(prompt.contains("\"evidence\":\"直接证明变化的原文短句\""));
        assertFalse(prompt.contains("evidence 可选填逐字短句"));
        assertTrue(prompt.contains("旧项和大纲不能作证"));
    }

    @Test
    void renamedOrUnnamedUpdatesCannotReplaceOrEndAPreviousArcFact() {
        var prior = arcEnd(1, 1, List.of(
                new ArcFactChange("陆家住房", "HOME", "老街", "SET", "住老街", 1, "1-1", null, 1, 1)), "落脚");
        String raw = "桌子改放门口。\n租来的桌子还了。";
        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setFactUpdates(List.of(
                new MiniArcSummaryService.FactUpdateItem("B1", "桌子摆法", "HOME", "门口", "SET", 1, 1, null),
                new MiniArcSummaryService.FactUpdateItem("B1", "租桌", "ASSET", null, "END", 2, 2, null),
                new MiniArcSummaryService.FactUpdateItem("B1", null, null, "门口", "SET", 1, 1, null),
                new MiniArcSummaryService.FactUpdateItem("B1", " ", null, null, "END", 2, 2, null)));
        var before = DynamicBible.currentFacts(List.of(prior), 2, null);
        var review = new MiniArcSummaryService.ArcReviewResult(out, List.of(
                new MiniArcSummaryService.OldFactRef("B1", before.get(0))));
        var changes = new MiniArcSummaryService(null).mapArtifacts(review, raw,
                MiniArcSplitter.split(raw, List.of(), 1, 2), null, null, "").factChanges();
        assertNull(changes);
        var after = DynamicBible.currentFacts(List.of(prior, arcEnd(2, 2, changes, "还桌")), 3, null);
        assertEquals(before, after);
    }

    @Test
    void sameArcUpdatesKeepOriginalCategoryAndOnlyExplicitNewItemsGetAnId() {
        String raw = "每份五毛。\n改为每份六毛。\n改用公筷。\n新店开在街口。";
        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setFactUpdates(List.of(
                new MiniArcSummaryService.FactUpdateItem("B1", "菜单定价", "ASSET", "五毛", "SET", 1, 1, "每份五毛。"),
                new MiniArcSummaryService.FactUpdateItem("B1", " 菜单定价 ", "OTHER", "六毛", "SET", 2, 2, "改为每份六毛。"),
                new MiniArcSummaryService.FactUpdateItem("B1", "卫生规矩", "OTHER", "公筷", "SET", 3, 3, "改用公筷。"),
                new MiniArcSummaryService.FactUpdateItem(null, "新店地址", "HOME", "街口", "SET", 4, 4, null)));
        var review = new MiniArcSummaryService.ArcReviewResult(out, List.of(
                new MiniArcSummaryService.OldFactRef("B1", fact("1-1", "菜单定价", "ASSET", "四毛", 1))));
        var changes = new MiniArcSummaryService(null).mapArtifacts(review, raw,
                MiniArcSplitter.split(raw, List.of(), 1, 2), null, null, "").factChanges();
        assertEquals(List.of("1-1", "1-1", "2-1"), changes.stream().map(ArcFactChange::getFactId).toList());
        assertEquals("菜单定价", changes.get(1).getKey());
        assertEquals("ASSET", changes.get(1).getCategory());
        assertEquals("改为每份六毛。", changes.get(1).getEvidence());
        assertEquals(2, changes.get(1).getParagraphStart());
        var active = DynamicBible.currentFacts(List.of(arcEnd(2, 2, changes, "开店")), 3, null);
        assertEquals(2, active.size());
        assertTrue(active.stream().anyMatch(f -> "1-1".equals(f.getFactId()) && "六毛".equals(f.getValue())));
        assertTrue(active.stream().anyMatch(f -> "2-1".equals(f.getFactId()) && "街口".equals(f.getValue())));
    }

    @Test
    void legacyFactWithoutIdAlsoRequiresOriginalKeyAndKeepsItsIdentity() {
        String raw = "路费五两。\n旧债还剩十两。";
        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setFactUpdates(List.of(
                new MiniArcSummaryService.FactUpdateItem("B1", "路费", "ASSET", "五两", "SET", 1, 1, "路费五两。"),
                new MiniArcSummaryService.FactUpdateItem("B1", "旧债", null, "十两", "SET", 2, 2, "旧债还剩十两。")));
        var review = new MiniArcSummaryService.ArcReviewResult(out, List.of(
                new MiniArcSummaryService.OldFactRef("B1", fact(null, "旧债", "ASSET", "三十两", 1))));
        var changes = new MiniArcSummaryService(null).mapArtifacts(review, raw,
                MiniArcSplitter.split(raw, List.of(), 1, 2), null, null, "").factChanges();
        assertEquals(1, changes.size());
        assertNull(changes.get(0).getFactId());
        assertEquals("旧债", changes.get(0).getKey());
        assertEquals("十两", changes.get(0).getValue());
    }

    @Test
    void moveKeepsIndependentPricesAndLeavesShortTermErrandInNearSources() {
        var previous = arcEnd(1, 1, List.of(
                new ArcFactChange("店址", "HOME", "老街", "SET", "老街", 1, "1-1", null, 1, 1),
                new ArcFactChange("定价", "ASSET", "每份五毛", "SET", "五毛", 1, "1-2", null, 2, 2)), "开店");
        String raw = "小店搬到新街。\n邻居说次日来付早餐钱。";
        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setFactUpdates(List.of(new MiniArcSummaryService.FactUpdateItem(
                "B1", "店址", "HOME", "新街", "SET", 1, 1, "小店搬到新街。")));
        out.setNearSources(List.of(new MiniArcSummaryService.NearSourceItem(2, 2)));
        var review = new MiniArcSummaryService.ArcReviewResult(out, List.of(
                new MiniArcSummaryService.OldFactRef("B1", fact("1-1", "店址", "HOME", "老街", 1)),
                new MiniArcSummaryService.OldFactRef("B2", fact("1-2", "定价", "ASSET", "每份五毛", 1))));
        var art = new MiniArcSummaryService(null).mapArtifacts(review, raw,
                MiniArcSplitter.split(raw, List.of(), 1, 2), null, null, "");
        var facts = DynamicBible.currentFacts(List.of(previous, arcEnd(2, 2, art.factChanges(), "迁址")), 3, null);
        assertEquals(2, facts.size());
        assertTrue(facts.stream().anyMatch(f -> "1-1".equals(f.getFactId()) && "新街".equals(f.getValue())));
        assertTrue(facts.stream().anyMatch(f -> "1-2".equals(f.getFactId()) && "每份五毛".equals(f.getValue())));
        assertEquals(2, art.nearSources().get(0).getParagraphStart());
    }

    @Test
    void supplierSettlementEndsOnlyReceivableAndHouseholdDebtKeepsItsIdentity() {
        var prior = arcEnd(1, 1, List.of(
                new ArcFactChange("欠款", "ASSET", "供货商欠四百二十", "SET", "欠条", 1, "1-1", null, 1, 1),
                new ArcFactChange("欠款", "ASSET", "家里欠四千", "SET", "借款", 1, "1-2", null, 2, 2)), "两笔账");
        String raw = "收回五十，余下三百七以货抵清。\n家里仍欠四千，预计明年还清。";
        var slices = MiniArcSplitter.split(raw, List.of(), 1, 2);
        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setFactUpdates(List.of(
                new MiniArcSummaryService.FactUpdateItem("B1", "欠款", "ASSET", null, "END", 1, 1, "余下三百七以货抵清。"),
                new MiniArcSummaryService.FactUpdateItem("B2", "欠款", "ASSET", "仍欠四千，预计明年还清", "SET", 2, 2, "家里仍欠四千，预计明年还清。")));
        var review = new MiniArcSummaryService.ArcReviewResult(out, List.of(
                new MiniArcSummaryService.OldFactRef("B1", fact("1-1", "欠款", "ASSET", "供货商欠四百二十", 1)),
                new MiniArcSummaryService.OldFactRef("B2", fact("1-2", "欠款", "ASSET", "家里欠四千", 1))));
        var changes = new MiniArcSummaryService(null).mapArtifacts(review, raw, slices, null, null, "").factChanges();
        var current = DynamicBible.currentFacts(List.of(prior, arcEnd(2, 2, changes, "收款")), 3, null);
        assertEquals(1, current.size());
        assertEquals("1-2", current.get(0).getFactId());
        assertEquals("仍欠四千，预计明年还清", current.get(0).getValue());
    }

    @Test
    void unknownRefNeverCreatesOrEndsAndUnchangedValueIsNotRewritten() {
        String raw = "段一摊位月租还是两百元。\n段二林叔说摊位报价仍是两百元。";
        var slices = MiniArcSplitter.split(raw, List.of(new MiniArcSplitter.CutItem(2, "摊位", "摊位")), 2, 1);
        var old = new BibleFact("摊位报价", "ASSET", "两百元", 1, "旧证据", "MODEL", "1-1");
        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setFactUpdates(List.of(
                new MiniArcSummaryService.FactUpdateItem("B9", "未知事项", "OTHER", "新建", "SET", 1, 1, "摊位月租还是两百元"),
                new MiniArcSummaryService.FactUpdateItem("B9", "未知事项", "OTHER", null, "END", 1, 1, "摊位月租还是两百元"),
                new MiniArcSummaryService.FactUpdateItem(null, "摊位报价", "ASSET", null, "END", 1, 1, null),
                new MiniArcSummaryService.FactUpdateItem(" ", "摊位报价", "ASSET", "已结束", "END", 1, 1, null),
                new MiniArcSummaryService.FactUpdateItem("B1", "摊位报价", "OTHER", "两百元", "SET", 2, 2, "摊位报价仍是两百元")));
        var artifacts = new MiniArcSummaryService(null).mapArtifacts(
                new MiniArcSummaryService.ArcReviewResult(out,
                        List.of(new MiniArcSummaryService.OldFactRef("B1", old))),
                raw, slices, null, null, "摊位");
        assertEquals(null, artifacts.factChanges(), "未知 ref 不新建不结束，同值更新不重复写入");
    }

    @Test
    void splitterMergesShortChaptersIntoShorterNeighborWithoutDisturbingHealthyChapters() {
        String raw = String.join("\n\n",
                "甲".repeat(2200),
                "乙".repeat(3000),
                "丙".repeat(502),
                "丁".repeat(2800),
                "戊".repeat(2100));
        var cuts = List.of(
                new MiniArcSplitter.CutItem(1, "一", "首章"),
                new MiniArcSplitter.CutItem(2, "二", "次章"),
                new MiniArcSplitter.CutItem(3, "三", "碎章"),
                new MiniArcSplitter.CutItem(4, "四", "四章"),
                new MiniArcSplitter.CutItem(5, "五", "末章"));
        var merged = MiniArcSplitter.split(raw, cuts, 10, 1, 1100);
        assertEquals(4, merged.size(), "仅合并 502 字碎章，不动已达标的正常章");
        assertEquals(List.of(1, 2, 4, 5), merged.stream().map(MiniArcSplitter.ChapterSlice::endParagraph).toList());
        assertTrue(merged.stream().allMatch(s -> s.content().length() >= 1100));
        assertTrue(MiniArcSplitter.verifyLossless(raw, merged));

        String consecutive = String.join("\n\n",
                "甲".repeat(1800), "乙".repeat(500), "丙".repeat(400), "丁".repeat(2500));
        var consecutiveCuts = List.of(
                new MiniArcSplitter.CutItem(1, "一", "甲"),
                new MiniArcSplitter.CutItem(2, "二", "乙"),
                new MiniArcSplitter.CutItem(3, "三", "丙"),
                new MiniArcSplitter.CutItem(4, "四", "丁"));
        var consecutiveMerged = MiniArcSplitter.split(consecutive, consecutiveCuts, 10, 1, 1100);
        assertEquals(2, consecutiveMerged.size());
        assertEquals(List.of(3, 4), consecutiveMerged.stream().map(MiniArcSplitter.ChapterSlice::endParagraph).toList());
        assertTrue(MiniArcSplitter.verifyLossless(consecutive, consecutiveMerged));
    }

    @Test
    void uncertainClockKeepsSupportedSameYearAndCrossYearAnchor() {
        var aug2002 = StoryClock.builder().displayTime("2002年8月底").build();
        var nov = MiniArcClock.resolveArcTime(aug2002, null, "2002年11月",
                "十一月天冷下来了", null, "十一月天冷下来了，摊子添了小馄饨。");
        assertEquals("2002年11月", nov.timePoint(), "同年单调推进应保留已有年份锚");
        assertEquals("PENDING", nov.timePointScope());

        var febCrossYear = MiniArcClock.resolveArcTime(nov.clock(), null, "2003年2月",
                "过了正月，二月里天气还冷。", null, "过完年，过了正月，二月里天气还冷。");
        assertEquals("2003年2月", febCrossYear.timePoint(), "有跨年与月份回绕依据时应保留进位后的年份锚");

        var unsupportedJump = MiniArcClock.resolveArcTime(aug2002, null, "2005年11月",
                "十一月天冷下来了。", null, "十一月天冷下来了。");
        assertEquals("11月", unsupportedJump.timePoint(), "正文未写年份且非同年/次年推进时不得保留无依据年份");
    }

    @Test
    void chapterTimelineUsesFinalChapterPositionsAndSkipsUnfoundedPoints() {
        String raw = "二〇〇二年，他四岁。\n\n进了院子。\n三年级下学期开学了。\n九月的风吹过。\n约好明年再来。";
        var cuts = List.of(new MiniArcSplitter.CutItem(1, "开篇", "童年", "二〇〇二年，他四岁", 1),
                new MiniArcSplitter.CutItem(3, "开学", "升学", "三年级下学期", 3),
                new MiniArcSplitter.CutItem(4, "秋", "放学", "2002年九月", 4),
                new MiniArcSplitter.CutItem(5, "约", "临别", "九月", 4));
        var history = new ArrayList<ChapterSummaryEntity>();
        for (var slice : MiniArcSplitter.split(raw, cuts, 4, 10)) {
            var s = ChapterSummaryEntity.builder().chapterNo(slice.chapterNo()).build();
            MiniArcClock.bindChapterTime(s, slice, cuts, history, null);
            history.add(s);
        }
        assertEquals(2, history.get(1).getTimeParagraph());
        assertEquals("三年级下学期", history.get(1).getTimePointEvidence());
        assertNull(history.get(2).getTimePoint(), "不能补年份");
        assertNull(history.get(3).getTimePoint(), "不能借另一章的段落");
        assertEquals("第10章 二〇〇二年，他四岁 → 第11章 三年级下学期", MiniArcClock.timeline(history, 14));
        assertEquals("第10章 二〇〇二年，他四岁", MiniArcClock.timeline(history, 11));
        var index = new cn.novel.yonren.domain.novel.service.armory.memory.ConsistencyIndexService()
                .rebuild(history, null);
        assertEquals(2, index.getTimeline().size());
        var merged = MiniArcSplitter.split(raw, cuts, 1, 10).get(0);
        var single = ChapterSummaryEntity.builder().chapterNo(10).build();
        MiniArcClock.bindChapterTime(single, merged, cuts, List.of(), null);
        assertEquals(3, single.getTimeParagraph(), "合章后使用最后一个合法时间的位置");
        assertEquals("三年级下学期", single.getTimePoint());
    }

    @Test
    void timelineStaysShortAndRejectsFutureAndFlashbackEvenWithValidPositions() {
        var history = new ArrayList<ChapterSummaryEntity>();
        for (int i = 1; i <= 9; i++) {
            history.add(ChapterSummaryEntity.builder().chapterNo(i).timePoint("第" + i + "年").build());
        }
        history.add(ChapterSummaryEntity.builder().chapterNo(10).timePoint("第9年").build());
        history.add(ChapterSummaryEntity.builder().chapterNo(11).timePointScope("REFERENCE")
                .timePoint("1980年").timePointEvidence("1980年").build());
        String shown = MiniArcClock.timeline(history, 12);
        assertTrue(shown.startsWith("第4章 第4年"), shown);
        assertTrue(shown.endsWith("第9章 第9年"), shown);
        assertEquals(6, shown.split(" → ").length);
        for (String lead : List.of("他想起", "约好")) {
            var cut = new MiniArcSplitter.CutItem(1, "题", "述", "2009年5月1日", 1);
            var slice = MiniArcSplitter.split(lead + "2009年5月1日出海。", List.of(cut), 1, 12).get(0);
            var next = ChapterSummaryEntity.builder().chapterNo(12).build();
            MiniArcClock.bindChapterTime(next, slice, List.of(cut), history, null);
            assertNull(next.getTimePoint());
        }
    }

    @Test
    void sparseTimeDoesNotInventADateOrLoseTheEarlierFloor() {
        var history = new ArrayList<ChapterSummaryEntity>();
        for (String point : List.of("2008年8月8日", "深秋", "2008年8月7日", "二〇〇二年", "次日", "2009年春")) {
            var cut = new MiniArcSplitter.CutItem(1, "题", "述", point, 1);
            var slice = MiniArcSplitter.split(point + "，风起。", List.of(cut), 1, history.size() + 1).get(0);
            var s = ChapterSummaryEntity.builder().chapterNo(slice.chapterNo()).build();
            MiniArcClock.bindChapterTime(s, slice, List.of(cut), history, null);
            history.add(s);
        }
        assertEquals("CURRENT", history.get(0).getTimePointScope());
        assertNull(history.get(2).getTimePoint());
        assertNull(history.get(3).getTimePoint());
        assertEquals("次日", history.get(4).getTimePoint());
        assertEquals("2009年春", history.get(5).getTimePoint());
        assertNull(MiniArcClock.latestExactDate(history));
    }

    @Test
    void unsupportedLegacyYearCannotLockTheOutlineOrEnterTheNextTimeline() {
        var story = StoryContextEntity.builder().chapterGoal("""
                1-45章（2002年—2008年）：童年
                46-95章（2009年—2013年夏）：竞赛
                96-130章（2013年秋—2014年夏）：高中
                """).build();
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(1)
                        .timePoint("二〇〇二年").timePointScope("PENDING").timePointEvidence("那是二〇〇二年。")
                        .storyClock(StoryClock.builder().displayTime("二〇〇二年").build()).build(),
                ChapterSummaryEntity.builder().chapterNo(99)
                        .timePoint("放学（2002年秋）").timePointScope("PENDING").timePointEvidence("放学了。")
                        .storyClock(StoryClock.builder().displayTime("放学（2002年秋）").build()).build());
        assertEquals("第1章 二〇〇二年", MiniArcClock.timeline(history, 100));
        String window = MiniArcPlannerService.outlineWindowText(story, history, 100);
        assertTrue(window.contains("竞赛") && window.contains("高中"), window);
        assertFalse(window.contains("尚未进入"), window);
        assertTrue(MiniArcPlannerService.currentOutlineSegmentText(story, history, 100).contains("高中"));
    }

    @Test
    void consistencyIndexProjectsMiniArcDynamicFactsAndArcTimeline() {
        var service = new cn.novel.yonren.domain.novel.service.armory.memory.ConsistencyIndexService();
        var s1 = arcEnd(1, 2, List.of(
                new ArcFactChange("陆家早点摊", "ASSET", "葱油饼五毛，十一月净赚四百三十七块六", "SET", "净赚四百三十七块六", 2, "2-1", null, 1, 1),
                new ArcFactChange("陆建民与陆瑾瑜", "RELATION", "察觉早慧但不再深究", "SET", "他是我儿子", 2, "2-2", null, 2, 2),
                new ArcFactChange("父母约定", "AGREEMENT", "不对外声张儿子聪慧", "SET", "闷声过日子", 2, "2-3", null, 3, 3)),
                "早点摊开张");
        s1.setTitle("四百三十七块六");
        s1.setTimePoint("2002年11月");
        s1.setTimePointScope("PENDING");

        var index = service.rebuild(List.of(s1), null);
        assertEquals(1, index.getTimeline().size());
        assertEquals("2002年11月", index.getTimeline().get(0).getStoryTime());
        assertEquals(1, index.getNumbers().size());
        assertEquals("陆家早点摊", index.getNumbers().get(0).getName());
        assertEquals(1, index.getRelations().size());
        assertEquals("陆建民与陆瑾瑜", index.getRelations().get(0).getPair());
        assertEquals(1, index.getTerms().size());
        assertTrue(index.getTerms().get(0).getCanonical().contains("父母约定"));
    }

    @Test
    void sameNameDifferentFactIdsOnlyUpdateMatchingRefAndKey() {
        var prior = arcEnd(1, 1, List.of(
                new ArcFactChange("借书约定", "AGREEMENT", "甲借走代数书", "SET", "甲借走代数书", 1, "1-1", null, 1, 1),
                new ArcFactChange("借书约定", "AGREEMENT", "乙借走几何书", "SET", "乙借走几何书", 1, "1-2", null, 2, 2)), "借书");
        var before = DynamicBible.currentFacts(List.of(prior), 2, null);
        String raw = "甲把代数书延期到下月初还。\n乙把几何书原样收着。";
        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setFactUpdates(List.of(
                new MiniArcSummaryService.FactUpdateItem("B1", "借书约定", "AGREEMENT", "甲延期到下月初还代数书", "SET", 1, 1, "甲把代数书延期到下月初还。"),
                new MiniArcSummaryService.FactUpdateItem("B3", "借书约定", "AGREEMENT", "未展示编号", "SET", 1, 1, "甲把代数书延期到下月初还。"),
                new MiniArcSummaryService.FactUpdateItem("B2", "借书规则", "AGREEMENT", "错名改写", "SET", 2, 2, "乙把几何书原样收着。"),
                new MiniArcSummaryService.FactUpdateItem("B2", null, "AGREEMENT", "缺名改写", "SET", 2, 2, "乙把几何书原样收着。"),
                new MiniArcSummaryService.FactUpdateItem("B9", "借书约定", "AGREEMENT", null, "END", 2, 2, "乙把几何书原样收着。")));
        var review = new MiniArcSummaryService.ArcReviewResult(out, List.of(
                new MiniArcSummaryService.OldFactRef("B1", before.get(0)),
                new MiniArcSummaryService.OldFactRef("B2", before.get(1))));
        var changes = new MiniArcSummaryService(null).mapArtifacts(review, raw,
                MiniArcSplitter.split(raw, List.of(), 1, 2), null, null, "").factChanges();
        assertEquals(1, changes.size());
        assertEquals("1-1", changes.get(0).getFactId());
        var after = DynamicBible.currentFacts(List.of(prior, arcEnd(2, 2, changes, "延期")), 3, null);
        assertEquals(2, after.size());
        assertEquals("甲延期到下月初还代数书", after.stream().filter(f -> "1-1".equals(f.getFactId())).findFirst().orElseThrow().getValue());
        assertEquals("乙借走几何书", after.stream().filter(f -> "1-2".equals(f.getFactId())).findFirst().orElseThrow().getValue());
        assertEquals(Integer.valueOf(1), after.stream().filter(f -> "1-2".equals(f.getFactId())).findFirst().orElseThrow().getChapterNo());
    }

    @Test
    void mixedNewSetUpdateAndEndRejectsOnlyInvalidOldChangesWithoutMutatingOldFacts() {
        String longQuote = "甲说以后租金按季度结算，绝不再拖欠一分钱，说到做到，今天就在场签字画押为凭。".repeat(2);
        var prior = arcEnd(1, 1, List.of(
                new ArcFactChange("铺面月租", "ASSET", "每月一百二十元", "SET", "旧账原话：月租一百二十", 1, "1-1", null, 1, 1),
                new ArcFactChange("送货约定", "AGREEMENT", "每周三送货", "SET", "旧账原话：每周三送货", 1, "1-2", null, 2, 2)), "初定");
        var before = DynamicBible.currentFacts(List.of(prior), 2, null);
        String raw = "段一新招牌挂到东巷口。\n段二" + longQuote + "\n段三周三送货照旧，只是改到下午。";
        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setFactUpdates(List.of(
                new MiniArcSummaryService.FactUpdateItem(null, "招牌位置", "HOME", "东巷口", "SET", 1, 1, "新招牌挂到东巷口。"),
                // 旧项更新：缺引文、超长、越界、引到别段、照抄旧账 -> 全拒绝
                new MiniArcSummaryService.FactUpdateItem("B1", "铺面月租", "ASSET", "改季付", "SET", 2, 2, null),
                new MiniArcSummaryService.FactUpdateItem("B1", "铺面月租", "ASSET", "改季付", "SET", 2, 2, longQuote),
                new MiniArcSummaryService.FactUpdateItem("B1", "铺面月租", "ASSET", "改季付", "SET", 9, 9, "新招牌挂到东巷口。"),
                new MiniArcSummaryService.FactUpdateItem("B1", "铺面月租", "ASSET", "改季付", "SET", 2, 2, "新招牌挂到东巷口。"),
                new MiniArcSummaryService.FactUpdateItem("B1", "铺面月租", "ASSET", "改季付", "SET", 2, 2, "旧账原话：月租一百二十"),
                // 旧项 END：缺引文、超长、越界、引到别段、照抄旧账 -> 全拒绝
                new MiniArcSummaryService.FactUpdateItem("B2", "送货约定", "AGREEMENT", null, "END", 3, 3, null),
                new MiniArcSummaryService.FactUpdateItem("B2", "送货约定", "AGREEMENT", null, "END", 2, 2, longQuote),
                new MiniArcSummaryService.FactUpdateItem("B2", "送货约定", "AGREEMENT", null, "END", 8, 8, "周三送货照旧"),
                new MiniArcSummaryService.FactUpdateItem("B2", "送货约定", "AGREEMENT", null, "END", 3, 3, "新招牌挂到东巷口。"),
                new MiniArcSummaryService.FactUpdateItem("B2", "送货约定", "AGREEMENT", null, "END", 3, 3, "旧账原话：每周三送货")));
        var review = new MiniArcSummaryService.ArcReviewResult(out, List.of(
                new MiniArcSummaryService.OldFactRef("B1", before.get(0)),
                new MiniArcSummaryService.OldFactRef("B2", before.get(1))));
        var changes = new MiniArcSummaryService(null).mapArtifacts(review, raw,
                MiniArcSplitter.split(raw, List.of(), 1, 2), null, null, "").factChanges();
        assertEquals(1, changes.size(), "仅有效新项落盘，所有非法旧项更新与 END 均拒绝且不转新增");
        assertEquals("招牌位置", changes.get(0).getKey());
        var after = DynamicBible.currentFacts(List.of(prior, arcEnd(2, 2, changes, "挂招牌")), 3, null);
        assertEquals(3, after.size());
        var rent = after.stream().filter(f -> "1-1".equals(f.getFactId())).findFirst().orElseThrow();
        var delivery = after.stream().filter(f -> "1-2".equals(f.getFactId())).findFirst().orElseThrow();
        assertEquals("每月一百二十元", rent.getValue());
        assertEquals(Integer.valueOf(1), rent.getChapterNo());
        assertEquals("旧账原话：月租一百二十", rent.getEvidence());
        assertEquals("每周三送货", delivery.getValue());
        assertEquals(Integer.valueOf(1), delivery.getChapterNo());
        assertEquals("旧账原话：每周三送货", delivery.getEvidence());
    }

    @Test
    void newSetKeepsValidPositionWhenQuoteSkipsDialogueButRequiresUniqueQuoteWithoutPosition() {
        String raw = "林叔答应用老秤。\n两人点点头说好。\n林叔又交代用老秤。\n两人点点头说好。";
        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setFactUpdates(List.of(
                new MiniArcSummaryService.FactUpdateItem(null, "称重工具", "OTHER", "用老秤", "SET", 1, 1, null),
                new MiniArcSummaryService.FactUpdateItem(null, "称重约定", "AGREEMENT", "用老秤", "SET", 1, 2, "林叔答应用老秤。说好。"),
                new MiniArcSummaryService.FactUpdateItem(null, "越界条款", "AGREEMENT", "越界", "SET", 9, 9, "林叔答应用老秤。"),
                new MiniArcSummaryService.FactUpdateItem(null, "无段号重复句", "OTHER", "点头", "SET", null, null, "两人点点头说好。"),
                new MiniArcSummaryService.FactUpdateItem(null, "无段号唯一句", "OTHER", "交代用老秤", "SET", null, null, "林叔又交代用老秤。")));
        var changes = new MiniArcSummaryService(null).mapArtifacts(
                new MiniArcSummaryService.ArcReviewResult(out, List.of()), raw,
                MiniArcSplitter.split(raw, List.of(), 1, 2), null, null, "").factChanges();
        assertEquals(List.of("称重工具", "称重约定", "无段号唯一句"), changes.stream().map(ArcFactChange::getKey).toList());
        assertNull(changes.get(0).getEvidence());
        assertEquals(Integer.valueOf(1), changes.get(0).getParagraphStart());
        assertNull(changes.get(1).getEvidence());
        assertEquals(Integer.valueOf(1), changes.get(1).getParagraphStart());
        assertEquals(Integer.valueOf(2), changes.get(1).getParagraphEnd());
        assertEquals("林叔又交代用老秤。", changes.get(2).getEvidence());
        assertEquals(Integer.valueOf(3), changes.get(2).getParagraphStart());
    }

    @Test
    void sameArcRejectedUpdateDoesNotBlockNextValidChangeAndSetThenEndNeverRevivesOldValue() {
        var prior = arcEnd(1, 1, List.of(
                new ArcFactChange("借款", "ASSET", "欠三百元", "SET", "借了三百元", 1, "1-1", null, 1, 1),
                new ArcFactChange("修车摊位", "HOME", "北门路口", "SET", "在北门路口摆摊", 1, "1-2", null, 2, 2)), "起账");
        var before = DynamicBible.currentFacts(List.of(prior), 2, null);
        String raw = "上午先还了两百元，还剩一百元。\n傍晚把最后一百元也还清了，欠条当场撕掉。\n摊位搬到了泡桐树下。";
        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setFactUpdates(List.of(
                // 先拒绝（假引文）再合法更新 B2 -> 拒绝不能影响后续合法变更
                new MiniArcSummaryService.FactUpdateItem("B2", "修车摊位", "HOME", "错误位置", "SET", 3, 3, "不存在的引文"),
                new MiniArcSummaryService.FactUpdateItem("B2", "修车摊位", "HOME", "泡桐树下", "SET", 3, 3, "摊位搬到了泡桐树下。"),
                // B1 先合法 SET，再明确 END，再尝试 SET（已结束不得复活）
                new MiniArcSummaryService.FactUpdateItem("B1", "借款", "ASSET", "还剩一百元", "SET", 1, 1, "上午先还了两百元，还剩一百元。"),
                new MiniArcSummaryService.FactUpdateItem("B1", "借款", "ASSET", null, "END", 2, 2, "欠条当场撕掉。"),
                new MiniArcSummaryService.FactUpdateItem("B1", "借款", "ASSET", "复活旧债", "SET", 1, 1, "上午先还了两百元，还剩一百元。")));
        var review = new MiniArcSummaryService.ArcReviewResult(out, List.of(
                new MiniArcSummaryService.OldFactRef("B1", before.get(0)),
                new MiniArcSummaryService.OldFactRef("B2", before.get(1))));
        var changes = new MiniArcSummaryService(null).mapArtifacts(review, raw,
                MiniArcSplitter.split(raw, List.of(), 1, 2), null, null, "").factChanges();
        assertEquals(3, changes.size());
        assertEquals(List.of("1-2", "1-1", "1-1"), changes.stream().map(ArcFactChange::getFactId).toList());
        assertEquals(List.of("SET", "SET", "END"), changes.stream().map(ArcFactChange::getOperation).toList());
        var after = DynamicBible.currentFacts(List.of(prior, arcEnd(2, 2, changes, "清账搬摊")), 3, null);
        assertEquals(1, after.size());
        assertEquals("1-2", after.get(0).getFactId());
        assertEquals("泡桐树下", after.get(0).getValue());
    }

    @Test
    void evidenceBoundaryCoversLength50And51CrossChapterDuplicatesQuotesNewlinesAndEllipsis() throws Exception {
        String exactly50 = "一二三四五六七八九十".repeat(5);
        String length51 = exactly50 + "零";
        assertEquals(50, exactly50.length());
        assertEquals(51, length51.length());
        String raw = String.join("\n",
                "甲段：" + length51,
                "乙段：“每周五放学来拿货。”",
                "丙段：他点头应下，说不收押金。",
                "丁段：重复句在此出现。",
                "戊段：重复句在此出现。",
                "己段：陈老师把磁带递给他，又叮嘱说，用完记得原样放回抽屉。");
        // 切成两章：第5章 = 段1-2，第6章 = 段3-6
        var slices = MiniArcSplitter.split(raw, List.of(
                new MiniArcSplitter.CutItem(2, "问货", "谈妥取货"),
                new MiniArcSplitter.CutItem(6, "交接", "拿走磁带")), 2, 5);
        var old1 = fact("1-1", "旧长度测试", "OTHER", "旧值", 1);
        var old2 = fact("1-2", "旧跨章测试", "AGREEMENT", "旧值", 1);
        var old3 = fact("1-3", "旧重复测试", "OTHER", "旧值", 1);
        var old4 = fact("1-4", "旧省略测试", "ASSET", "旧值", 1);
        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setFactUpdates(List.of(
                // 51字拒绝，50字通过
                new MiniArcSummaryService.FactUpdateItem("B1", "旧长度测试", "OTHER", "51字应拒", "SET", 1, 1, length51),
                new MiniArcSummaryService.FactUpdateItem("B1", "旧长度测试", "OTHER", "50字通过", "SET", 1, 1, exactly50),
                // 跨章相邻段（段2-3）且含引号与换行差异 -> 通过并回取原稿连续片段
                new MiniArcSummaryService.FactUpdateItem("B2", "旧跨章测试", "AGREEMENT", "周五拿货不收押金", "SET", 2, 3,
                        "\"每周五放学来拿货。\"丙段：他点头应下，说不收押金。"),
                // 同句在段4和段5重复：只在所标段5内核验通过，标段2却引段4的句必须拒绝
                new MiniArcSummaryService.FactUpdateItem("B3", "旧重复测试", "OTHER", "越段应拒", "SET", 2, 2, "重复句在此出现。"),
                new MiniArcSummaryService.FactUpdateItem("B3", "旧重复测试", "OTHER", "段5通过", "SET", 5, 5, "重复句在此出现。"),
                // 带省略号的片段：按序紧凑通过但 evidence 不存拼接文本；倒序或含假片段拒绝
                new MiniArcSummaryService.FactUpdateItem("B4", "旧省略测试", "ASSET", "倒序应拒", "SET", 6, 6, "原样放回抽屉……陈老师把磁带递给他"),
                new MiniArcSummaryService.FactUpdateItem("B4", "旧省略测试", "ASSET", "借磁带须放回", "SET", 6, 6, "陈老师把磁带递给他……原样放回抽屉")));
        var review = new MiniArcSummaryService.ArcReviewResult(out, List.of(
                new MiniArcSummaryService.OldFactRef("B1", old1),
                new MiniArcSummaryService.OldFactRef("B2", old2),
                new MiniArcSummaryService.OldFactRef("B3", old3),
                new MiniArcSummaryService.OldFactRef("B4", old4)));
        var changes = new MiniArcSummaryService(null).mapArtifacts(review, raw, slices, null, null, "").factChanges();
        assertEquals(4, changes.size());
        assertEquals("50字通过", changes.get(0).getValue());
        assertEquals(exactly50, changes.get(0).getEvidence());

        var cross = changes.get(1);
        assertEquals("周五拿货不收押金", cross.getValue());
        assertEquals(Integer.valueOf(5), cross.getChapterNo());
        assertEquals(Integer.valueOf(6), cross.getEndChapterNo());
        assertEquals(Integer.valueOf(2), cross.getParagraphStart());
        assertEquals(Integer.valueOf(1), cross.getParagraphEnd());
        assertNotNull(cross.getEvidence(), "引号与换行差异在50字内应回取原稿连续片段");
        assertTrue(raw.contains(cross.getEvidence()));

        assertEquals("段5通过", changes.get(2).getValue());
        assertEquals(Integer.valueOf(6), changes.get(2).getChapterNo());
        assertEquals(Integer.valueOf(3), changes.get(2).getParagraphStart());

        var ellip = changes.get(3);
        assertEquals("借磁带须放回", ellip.getValue());
        assertNull(ellip.getEvidence(), "省略号拼接文本核验通过后只保章段位置，不写入逐字引文字段");
        assertEquals(Integer.valueOf(6), ellip.getChapterNo());
        assertEquals(Integer.valueOf(4), ellip.getParagraphStart());

        // 章内坐标可经 HistoryManuscriptLookupService 精确回读
        var repo = mock(IStoryRepository.class);
        var dir = Path.of("boundary-readback");
        for (var slice : slices) {
            when(repo.readChapter(dir, slice.chapterNo())).thenReturn(ChapterContentEntity.builder()
                    .chapterNo(slice.chapterNo()).content(slice.content()).build());
        }
        var lookup = HistoryManuscriptLookupService.load(repo, dir, 7, null);
        var crossReadback = lookup.sourceWindow(cross.getChapterNo(), cross.getEndChapterNo(),
                cross.getParagraphStart(), cross.getParagraphEnd(), cross.getEvidence());
        assertTrue(crossReadback.text().contains("每周五放学来拿货") && crossReadback.text().contains("不收押金"));
        var ellipReadback = lookup.sourceWindow(ellip.getChapterNo(), ellip.getEndChapterNo(),
                ellip.getParagraphStart(), ellip.getParagraphEnd(), ellip.getEvidence());
        assertTrue(ellipReadback.text().contains("陈老师把磁带递给他") && ellipReadback.text().contains("原样放回抽屉"));
    }

    @Test
    void rejectedFactDoesNotAffectSingleCallChaptersTimeProgressResultOrNearSources() {
        var gateway = mock(LlmGateway.class);
        String raw = "三年级下学期开学了，父亲说房租先记着账。\n林叔说明天来拿布料，这笔约定再等等。\n比赛结果公布，阿青拿了区赛第一。";
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"chapters":[{"end":3,"title":"开学","summary":"开学后阿青拿下区赛第一","timePoint":"三年级下学期","timeParagraph":1}],
                 "result":"明天林叔来拿布料，账还没结。",
                 "factUpdates":[
                   {"ref":"B2","key":"父亲房租","category":"HOME","value":"涨到两百","operation":"SET","paragraphStart":1,"paragraphEnd":1,"evidence":"正文里根本没有的句子"},
                   {"ref":"B1","key":"林叔布料约定","category":"AGREEMENT","value":null,"operation":"END","paragraphStart":2,"paragraphEnd":2}],
                 "nearSources":[{"paragraphStart":2,"paragraphEnd":2}],
                 "progress":[{"outlineRef":"区赛","outcome":"阿青拿了区赛第一","paragraphStart":3,"paragraphEnd":3}]}
                """);
        var service = new MiniArcSummaryService(gateway);
        var oldFacts = List.of(
                fact("1-1", "父亲房租", "HOME", "一百二", 1),
                fact("1-2", "林叔布料约定", "AGREEMENT", "周五交货", 1));
        var review = service.summarizeArc(null, raw, 4, null, "区赛", oldFacts, null, List.of());
        verify(gateway, times(1)).complete(any(), any(LlmCall.class));
        assertEquals(2, review.oldFactRefs().size(), "两条旧项须进入本轮 B 编号表以真正测到引文拒收");
        assertEquals("林叔布料约定", review.oldFactRefs().get(0).fact().getKey());
        assertEquals("父亲房租", review.oldFactRefs().get(1).fact().getKey());
        var slices = MiniArcSplitter.split(raw, review.output().getChapters(), 2, 4);
        var art = service.mapArtifacts(review, raw, slices, null, null, "区赛");
        assertNull(art.factChanges(), "两条坏旧项变更都被拒");
        assertEquals("明天林叔来拿布料，账还没结。", art.result());
        assertEquals(1, art.nearSources().size());
        assertEquals(1, art.progress().size());
        assertEquals("阿青拿了区赛第一", art.progress().get(0).getOutcome());
        assertEquals("三年级下学期", review.output().getChapters().get(0).getTimePoint());
        var s = ChapterSummaryEntity.builder().chapterNo(4).build();
        MiniArcClock.bindChapterTime(s, slices.get(0), review.output().getChapters(), List.of(), null);
        assertEquals("三年级下学期", s.getTimePoint());
    }

    @Test
    void relocationPreservesFourMenuPricesAndLoanDirectionInterestAndRelativeDeadline() {
        var prior = arcEnd(1, 24, List.of(
                new ArcFactChange("早点摊位置", "HOME", "老弄堂口", "SET", "在老弄堂口摆早点摊", 6, "6-1", null, 1, 1),
                new ArcFactChange("早点摊单价", "ASSET", "葱油饼五毛一个，豆沙饼六毛一个，小馄饨三毛一碗，鳝丝面两块二一碗", "SET",
                        "葱油饼五毛，豆沙饼六毛，小馄饨三毛，鳝丝面两块二", 19, "19-1", null, 1, 1),
                new ArcFactChange("陆家向外婆借款", "ASSET", "陆家欠外婆三千元，承诺给利息，借款次年还", "SET",
                        "向外婆借了三千元，说好给利息，明年还", 24, "24-1", null, 1, 1)), "开摊借款");
        var before = DynamicBible.currentFacts(List.of(prior), 25, null);
        String raw = "太平弄门面及楼上住屋办完过户，早点摊正式搬进太平弄门面。\n铺子里摆下四张方桌，仍旧按老价钱卖早点。";
        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setFactUpdates(List.of(
                new MiniArcSummaryService.FactUpdateItem("B1", "早点摊位置", "HOME", "太平弄门面", "SET", 1, 1,
                        "早点摊正式搬进太平弄门面。"),
                // 试图用无关条件/错名覆盖借款或用无引文改动单价，必须被拒绝
                new MiniArcSummaryService.FactUpdateItem("B3", "陆家摆桌", "HOME", "四张方桌", "SET", 2, 2, "铺子里摆下四张方桌"),
                new MiniArcSummaryService.FactUpdateItem("B2", "早点摊单价", "ASSET", "涨价", "SET", 2, 2, null),
                new MiniArcSummaryService.FactUpdateItem(null, "太平弄门面摆桌", "HOME", "四张方桌", "SET", 2, 2, "铺子里摆下四张方桌")));
        var review = new MiniArcSummaryService.ArcReviewResult(out, List.of(
                new MiniArcSummaryService.OldFactRef("B1", before.get(0)),
                new MiniArcSummaryService.OldFactRef("B2", before.get(1)),
                new MiniArcSummaryService.OldFactRef("B3", before.get(2))));
        var changes = new MiniArcSummaryService(null).mapArtifacts(review, raw,
                MiniArcSplitter.split(raw, List.of(), 1, 25), null, null, "").factChanges();
        var after = DynamicBible.currentFacts(List.of(prior, arcEnd(25, 25, changes, "迁址")), 26, null);
        assertEquals(4, after.size());
        assertEquals("太平弄门面", after.stream().filter(f -> "6-1".equals(f.getFactId())).findFirst().orElseThrow().getValue());
        String prices = after.stream().filter(f -> "19-1".equals(f.getFactId())).findFirst().orElseThrow().getValue();
        assertTrue(prices.contains("葱油饼五毛") && prices.contains("豆沙饼六毛")
                && prices.contains("小馄饨三毛") && prices.contains("鳝丝面两块二"));
        String loan = after.stream().filter(f -> "24-1".equals(f.getFactId())).findFirst().orElseThrow().getValue();
        assertTrue(loan.contains("陆家欠外婆三千元") && loan.contains("利息") && loan.contains("借款次年还"));
    }

    @Test
    void summaryFormatsOldFactsAsMultilineOmitsMissingChapterAndStillRejectsKeyPrefixOrNote() {
        var fWithCh = fact("25-1", "陆瑾瑜的错题本", "OTHER", "五毛钱横格本，左右分栏", 25);
        var fNoCh = new BibleFact("家规约定", "AGREEMENT", "不对外声张", null, null, "AUTHOR", "0-1");
        var fZeroCh = new BibleFact("初始住址", "HOME", "老弄堂", 0, null, "MODEL", "0-2");
        String rendered = MiniArcSummaryService.renderOldFactBlock(List.of(
                new MiniArcSummaryService.OldFactRef("B1", fWithCh),
                new MiniArcSummaryService.OldFactRef("B2", fNoCh),
                new MiniArcSummaryService.OldFactRef("B3", fZeroCh)));
        assertTrue(rendered.contains("""
                [B1]
                key：陆瑾瑜的错题本
                类别：OTHER
                来源：第25章
                现状：五毛钱横格本，左右分栏"""), rendered);
        assertTrue(rendered.contains("[B2]\nkey：家规约定\n类别：AGREEMENT\n现状：不对外声张"), rendered);
        assertTrue(rendered.contains("[B3]\nkey：初始住址\n类别：HOME\n现状：老弄堂"), rendered);
        assertFalse(rendered.contains("来源：第0章") || rendered.contains("来源：第null章"));

        // 完整经 summarizeArc 发出时使用分行展示，且 mapArtifacts 依然严格拒收多抄 key：前缀或展示注记的更新
        var gateway = mock(LlmGateway.class);
        String raw = "陆瑾瑜在错题本最后一页补了三道题。";
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"chapters":[{"end":1,"title":"补题","summary":"补了三道错题"}],
                 "result":"补完错题",
                 "factUpdates":[
                   {"ref":"B1","key":"key：陆瑾瑜的错题本","category":"OTHER","value":"多抄了前缀","operation":"SET","paragraphStart":1,"paragraphEnd":1,"evidence":"补了三道题"},
                   {"ref":"B1","key":"陆瑾瑜的错题本（OTHER，来源第25章）","category":"OTHER","value":"多抄了注记","operation":"SET","paragraphStart":1,"paragraphEnd":1,"evidence":"补了三道题"},
                   {"ref":"B1","key":"陆瑾瑜的错题本","category":"OTHER","value":"五毛钱横格本，左右分栏并补了三道题","operation":"SET","paragraphStart":1,"paragraphEnd":1,"evidence":"补了三道题"}
                 ]}""");
        var service = new MiniArcSummaryService(gateway);
        var review = service.summarizeArc(null, raw, 26, null, "", List.of(fWithCh), null, List.of());
        var captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(gateway).complete(any(), captor.capture());
        assertTrue(captor.getValue().getUserPrompt().contains("[B1]\nkey：陆瑾瑜的错题本\n类别：OTHER\n来源：第25章\n现状：五毛钱横格本，左右分栏"));

        var slices = MiniArcSplitter.split(raw, review.output().getChapters(), 1, 26);
        var changes = service.mapArtifacts(review, raw, slices, null, null, "").factChanges();
        assertEquals(1, changes.size(), "带 key：前缀和带展示注记的改名都必须继续拒收");
        assertEquals("陆瑾瑜的错题本", changes.get(0).getKey());
        assertEquals("五毛钱横格本，左右分栏并补了三道题", changes.get(0).getValue());
    }

    @Test
    void mergedShortChapterPreservesYearAnchorAndAllChapterTimeNodes() {
        // 场景 1：前半章含明确年份锚，后半章合入短章仅为无年份无月季弱词（如“三天后”）-> 主时间保住年份锚，双节点皆入 chapterTimeNodes
        String rawWeakTail = "2002年10月，汽配铺刚挂起蓝底招牌。\n\n三天后，铺子里头一回来了农用三轮车。";
        var cutsWeak = List.of(
                new MiniArcSplitter.CutItem(1, "挂牌", "挂起招牌", "2002年10月", 1),
                new MiniArcSplitter.CutItem(2, "开张", "来了三轮车", "三天后", 2));
        var mergedWeak = MiniArcSplitter.split(rawWeakTail, cutsWeak, 1, 4).get(0);
        var summaryWeak = ChapterSummaryEntity.builder().chapterNo(4).build();
        MiniArcClock.bindChapterTime(summaryWeak, mergedWeak, cutsWeak, List.of(), null);
        assertEquals("2002年10月", summaryWeak.getTimePoint(), "合章后后半段弱时间词不得吞掉前半段年份锚");
        assertEquals(1, summaryWeak.getTimeParagraph());
        assertNotNull(summaryWeak.getChapterTimeNodes());
        assertEquals(2, summaryWeak.getChapterTimeNodes().size());

        // 场景 2：前半章含年份锚，后半章含同年月季词（如“十一月中旬”）-> chapterTimeNodes 保留两者，四状态时钟与 planTimeline 均可读到年份锚
        String rawSeasonTail = "2002年10月，小菜棚刚搭好。\n\n十一月中旬，头茬小白菜冒了芽。";
        var cutsSeason = List.of(
                new MiniArcSplitter.CutItem(1, "搭棚", "搭好菜棚", "2002年10月", 1),
                new MiniArcSplitter.CutItem(2, "出芽", "小白菜冒芽", "十一月中旬", 2));
        var mergedSeason = MiniArcSplitter.split(rawSeasonTail, cutsSeason, 1, 4).get(0);
        var summarySeason = ChapterSummaryEntity.builder().chapterNo(4).build();
        MiniArcClock.bindChapterTime(summarySeason, mergedSeason, cutsSeason, List.of(), null);
        assertEquals("十一月中旬", summarySeason.getTimePoint());
        assertEquals(2, summarySeason.getChapterTimeNodes().size());
        String timeline = MiniArcClock.planTimeline(List.of(summarySeason), 5, 4);
        assertTrue(timeline.contains("2002年10月") && timeline.contains("十一月中旬"), timeline);
        var clockState = MiniArcClock.resolveWorldTimeState(List.of(summarySeason), List.of(), "陆瑾瑜", 5, 4);
        assertEquals(Integer.valueOf(2002), clockState.trustedYear());
        assertTrue(clockState.trustedAnchor().contains("2002年10月"), clockState.trustedAnchor());
    }

    @Test
    void worldTimeStateTracksFourDimensionsAndSupersedesOutdatedProtagonistGrade() {
        var ch1 = ChapterSummaryEntity.builder().chapterNo(1).timePoint("二零零二年的春末")
                .timePointEvidence("二零零二年的春末").timePointScope("PENDING").build();
        var ch3 = arcEnd(1, 3, List.of(
                new ArcFactChange("陆瑾瑜的年级", "IDENTITY", "二年级插班生", "SET", "直接插班进了二年级", 3, "3-3", null, 38, 38)),
                "搬家并插班二年级");
        var ch4 = ChapterSummaryEntity.builder().chapterNo(4).timePoint("2002年10月")
                .timePointEvidence("2002年10月").timePointScope("PENDING").build();
        var ch16 = arcEnd(15, 16, List.of(), "入冬定规矩");
        ch16.setTimePoint("入冬后");
        ch16.setTimePointEvidence("入冬后");
        ch16.setTimePointScope("PENDING");
        var ch23 = ChapterSummaryEntity.builder().chapterNo(23).timePoint("三年级下学期")
                .timePointEvidence("三年级下学期").timePointScope("PENDING").build();

        List<ChapterSummaryEntity> before17 = List.of(ch1, ch3, ch4, ch16);
        List<BibleFact> facts17 = DynamicBible.currentFacts(before17, 17, null);
        var state17 = MiniArcClock.resolveWorldTimeState(before17, facts17, "陆瑾瑜", 17, 15);
        assertEquals(Integer.valueOf(2002), state17.trustedYear());
        assertEquals("入冬后（第16章）", state17.currentSceneTime());
        assertEquals(Integer.valueOf(2), state17.growthGradeLevel());
        assertTrue(state17.growthState().contains("二年级插班生") && state17.growthState().contains("第3章确立"),
                state17.growthState());
        assertEquals(1, MiniArcPlannerService.filterSupersededGrowthFacts(facts17, "陆瑾瑜", state17.growthEffectiveChapter()).size());

        List<ChapterSummaryEntity> before39 = List.of(ch1, ch3, ch4, ch16, ch23);
        List<BibleFact> facts39 = DynamicBible.currentFacts(before39, 39, null);
        var state39 = MiniArcClock.resolveWorldTimeState(before39, facts39, "陆瑾瑜", 39, 37);
        assertTrue(state39.trustedAnchor().contains("2002年10月") && state39.trustedAnchor().contains("勿直接冒充当年"),
                state39.trustedAnchor());
        assertEquals(Integer.valueOf(3), state39.growthGradeLevel());
        assertEquals(Integer.valueOf(23), state39.growthEffectiveChapter());
        assertTrue(state39.growthState().contains("三年级下学期") && state39.growthState().contains("第23章确立"),
                state39.growthState());
        // 第 3 章的二年级旧事实应被第 23 章的三年级学段自动压制过滤
        assertTrue(MiniArcPlannerService.filterSupersededGrowthFacts(facts39, "陆瑾瑜", state39.growthEffectiveChapter()).isEmpty());
    }

    @Test
    void factLifecycleEvolvesSameExclusiveSlotIsolatesAmbiguousConflictAndProtectsDistinctSlots() {
        var ch3 = arcEnd(1, 3, List.of(
                new ArcFactChange("陆瑾瑜的年级", "IDENTITY", "二年级插班生", "SET", "插班进了二年级", 3, "3-3", null, 1, 1),
                new ArcFactChange("陆瑾瑜的学校", "IDENTITY", "文庙路小学", "SET", "进入文庙路小学读书", 3, "3-4", null, 2, 2)),
                "入学");
        var ch21 = arcEnd(20, 21, List.of(
                new ArcFactChange("汽配铺计件价", "ASSET", "五毛一件", "SET", "按五毛一件算计件价", 21, "21-1", null, 1, 1)),
                "定计件价");
        List<BibleFact> before23 = DynamicBible.currentFacts(List.of(ch3, ch21), 23, null);
        assertEquals(3, before23.size());

        // 1. 正文换说法（只提“开学升学”与主角名），summarizeArc 仍按主体+互斥槽位把原 3-3 召回进 B 表
        var gateway = mock(LlmGateway.class);
        String raw23 = "新学期开学，陆瑾瑜升入了小学三年级。\n铺子里老周说汽配铺计件单价改成了六毛一件。";
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"chapters":[{"end":2,"title":"新学期","summary":"陆瑾瑜升入三年级，计件单价有新说法"}],
                 "result":"升入小学三年级",
                 "factUpdates":[
                   {"ref":null,"key":"陆瑾瑜在读年级","subject":"陆瑾瑜","topic":"在读年级","category":"IDENTITY","value":"小学三年级","operation":"SET","paragraphStart":1,"paragraphEnd":1,"evidence":"陆瑾瑜升入了小学三年级"},
                   {"ref":null,"key":"汽配铺计件单价","category":"ASSET","value":"六毛一件","operation":"SET","paragraphStart":2,"paragraphEnd":2,"evidence":"汽配铺计件单价改成了六毛一件"}
                 ]}""");
        var service = new MiniArcSummaryService(gateway);
        var review = service.summarizeArc(null, raw23, 23, null, "", before23, null, List.of());
        assertTrue(review.oldFactRefs().stream().anyMatch(r -> "3-3".equals(r.fact().getFactId())),
                "即使换说法，同主体受控槽位旧项 3-3 仍须进入整理候选 B 表");

        var slices = MiniArcSplitter.split(raw23, review.output().getChapters(), 1, 23);
        var artifacts = service.mapArtifacts(review, raw23, slices, null, null, "");
        assertNotNull(artifacts.factChanges());
        assertEquals(2, artifacts.factChanges().size());

        // 2. 漏 ref 的“陆瑾瑜在读年级”自动演进回原 factId=3-3；旧值退入 previousValues；学校 3-4 绝不被覆盖
        ArcFactChange gradeChange = artifacts.factChanges().get(0);
        assertEquals("3-3", gradeChange.getFactId());
        assertEquals(BibleFact.STATUS_ACTIVE, gradeChange.getStatus());

        // 3. 非互斥槽位“汽配铺计件单价”与既有 21-1 高度相近但漏 ref：转入 PENDING_REVIEW，不覆写原 21-1
        ArcFactChange priceChange = artifacts.factChanges().get(1);
        assertEquals(BibleFact.STATUS_PENDING_REVIEW, priceChange.getStatus());
        assertEquals("21-1", priceChange.getCandidateFactId());
        assertNotNull(priceChange.getReviewReason());

        List<ChapterSummaryEntity> afterHistory = List.of(ch3, ch21, arcEnd(23, 23, artifacts.factChanges(), "升三年级"));
        List<BibleFact> activeAfter = DynamicBible.currentFacts(afterHistory, 24, null);
        List<BibleFact> pendingAfter = DynamicBible.pendingReviewFacts(afterHistory, 24);
        assertEquals(3, activeAfter.size(), "待核项不污染有效记忆，且升级不产生双份年级");
        BibleFact evolvedGrade = activeAfter.stream().filter(f -> "3-3".equals(f.getFactId())).findFirst().orElseThrow();
        assertEquals("小学三年级", evolvedGrade.getValue());
        assertNotNull(evolvedGrade.getPreviousValues());
        assertEquals("二年级插班生", evolvedGrade.getPreviousValues().get(0).getValue());
        assertEquals("文庙路小学", activeAfter.stream().filter(f -> "3-4".equals(f.getFactId())).findFirst().orElseThrow().getValue(),
                "在读年级更新不得影响在读学校");
        assertEquals("五毛一件", activeAfter.stream().filter(f -> "21-1".equals(f.getFactId())).findFirst().orElseThrow().getValue(),
                "待核项不得静默覆盖原计件价");
        assertEquals(1, pendingAfter.size());
        assertEquals("21-1", pendingAfter.get(0).getCandidateFactId());
        assertTrue(MiniArcSummaryService.renderOldFactBlock(List.of(new MiniArcSummaryService.OldFactRef("B1", evolvedGrade)))
                .contains("曾为：二年级插班生"));
    }

    @Test
    void stageGoalUpdatesPersistAndPreventEndlessStall() {
        var story = StoryContextEntity.builder()
                .protagonist("陆瑾瑜，重回2002年。")
                .chapterGoal("""
                        1-10章（2002年—2004年｜小学低年级）：江南旧弄堂苏醒；蓝皮书启蒙与越级自学；躲非典板蓝根；搬家安顿；买旧自行车。
                        11-20章（2005年—2007年｜小学高年级）：进入重点小学。
                        """).build();
        var pendingAtStart = StageProgressTracker.pendingGoalsForSummary(story, List.of(), 1, List.of(), "陆瑾瑜");
        assertEquals(5, pendingAtStart.size());

        var gateway = mock(LlmGateway.class);
        String raw = "陆瑾瑜醒来后在弄堂里搬进新租平房，靠《华罗庚数学》自学，全城抢购板蓝根时一家人顺利躲过。";
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"chapters":[{"end":1,"title":"安顿","summary":"重回四岁并安顿下来"}],
                 "result":"一家安顿并完成启蒙",
                 "factUpdates":[],
                 "stageGoals":[
                   {"id":"G1","status":"COMPLETED","note":"陆瑾瑜醒来后在弄堂里"},
                   {"id":"G2","status":"COMPLETED","note":"靠《华罗庚数学》自学"},
                   {"id":"G3","status":"COMPLETED","note":"全城抢购板蓝根时一家人顺利躲过"},
                   {"id":"G4","status":"SKIPPED","note":"搬进新租平房"},
                   {"id":"G5","status":"COMPLETED","note":"并不存在的买车经过"},
                   {"id":"G99","status":"COMPLETED","note":"非法编号应忽略"}
                 ]}""");
        var service = new MiniArcSummaryService(gateway);
        var review = service.summarizeArc(null, raw, 9, null, "1-10章", List.of(), null, List.of(), pendingAtStart);
        var slices = MiniArcSplitter.split(raw, review.output().getChapters(), 1, 9);
        var artifacts = service.mapArtifacts(review, raw, slices, null, null, "");
        assertNotNull(artifacts.stageGoalUpdates());
        assertEquals(4, artifacts.stageGoalUpdates().size(), "应精确接纳 4 条合法编号并过滤 G99");

        var ch9 = ChapterSummaryEntity.builder().chapterNo(9).title("安顿").summary("一家安顿")
                .arcReview(MiniArcSummaryService.buildArcReview(slices, artifacts, null, null)).build();
        var parsed = cn.novel.yonren.domain.novel.service.armory.memory.OutlineSegmentParser.parse(story.getChapterGoal());
        var snap = StageProgressTracker.evaluate(parsed, null, List.of(ch9), 10);
        assertNotNull(snap);
        assertFalse(snap.goals().get(3).isClosed());
        assertFalse(snap.goals().get(4).isClosed());
        assertTrue(snap.stallRisk(), "第 10/10 章且 3/5 目标已完成，应触发防滞留提示而非死磕最后一项");
        String rendered = StageProgressTracker.renderForPlanPrompt(snap, 10);
        assertTrue(rendered.contains("已完成关键事件：") && rendered.contains("江南旧弄堂苏醒（第9章）"), rendered);
        assertTrue(rendered.contains("已跳过，未确认完成：") && rendered.contains("搬家安顿（第9章）"), rendered);
        assertTrue(rendered.contains("买旧自行车"), rendered);
        assertTrue(rendered.contains("防滞留提示"), rendered);
        assertTrue(rendered.contains("作者大纲参考段"), rendered);
        assertFalse(rendered.contains("主动把时间与成长推进至下一阶段起点"),
                "仅按章号选段时不得要求直接推进到下一阶段起点：" + rendered);
    }

    @Test
    void factProposalReviewTracesEachProposalWithoutChangingLedgerBehavior() throws Exception {
        String raw = "甲把旧书摊搬到东巷口。\n乙答应周五还回借走的代数书。\n沈清欢去后墙旁听。丙把校徽别在外套上。\n丁说以后每天晨跑两圈。";
        var slices = MiniArcSplitter.split(raw, List.of(new MiniArcSplitter.CutItem(4, "搬迁", "旧书摊与日常")), 1, 4);

        var b1 = fact("1-1", "旧书摊位置", "HOME", "西街口", 1);
        var b2 = fact("1-2", "借书约定", "AGREEMENT", "周一归还", 1);
        var b3 = fact("45-1", "陈爱华试互审", "AGREEMENT", "问能否试一个月", 45);
        b3.setSubject("陆瑾瑜");
        var b4 = fact("6-2", "沈清欢的身份", "IDENTITY", "一（2）班学生，斜后方邻座", 6);
        b4.setSubject("沈清欢");
        b4.setTopic("班级与在校关系");
        var before = List.of(b1, b2, b3, b4);

        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setResult("旧书摊搬完，借书约定已结束");
        out.setProgress(List.of(new MiniArcSummaryService.ProgressItem("旧书摊", "搬到东巷口", 1, 1)));
        out.setTimePoint("2003年春");
        out.setTimeParagraph(1);
        out.setFactUpdates(List.of(
                // 1 有效新增
                new MiniArcSummaryService.FactUpdateItem(null, "新招牌位置", "HOME", "东巷口", "SET",
                        1, 1, "甲把旧书摊搬到东巷口。"),
                // 2 有效更新旧项
                new MiniArcSummaryService.FactUpdateItem("B1", "旧书摊位置", "HOME", "东巷口", "SET",
                        1, 1, "甲把旧书摊搬到东巷口。"),
                // 3 有效结束旧项（附带说明不得当成新值）
                new MiniArcSummaryService.FactUpdateItem("B2", "借书约定", "AGREEMENT", "附带说明：书已归还", "END",
                        2, 2, "乙答应周五还回借走的代数书。"),
                // 4 与旧项当前值相同
                new MiniArcSummaryService.FactUpdateItem("B1", "旧书摊位置", "HOME", "东巷口", "SET",
                        1, 1, "甲把旧书摊搬到东巷口。"),
                // 5 与本次已接纳新增重复
                new MiniArcSummaryService.FactUpdateItem(null, "新招牌位置", "HOME", "东巷口", "SET",
                        1, 1, "甲把旧书摊搬到东巷口。"),
                // 6 旧项缺引文
                new MiniArcSummaryService.FactUpdateItem("B1", "旧书摊位置", "HOME", "北街口", "SET",
                        3, 3, null),
                // 7 无效 ref
                new MiniArcSummaryService.FactUpdateItem("B99", "旧书摊位置", "HOME", "某处", "SET",
                        1, 1, "甲把旧书摊搬到东巷口。"),
                // 8 缺 key
                new MiniArcSummaryService.FactUpdateItem(null, "   ", "OTHER", "某值", "SET",
                        1, 1, "甲把旧书摊搬到东巷口。"),
                // 9 复合主体/事项不符
                new MiniArcSummaryService.FactUpdateItem("B3", "陈爱华试互审", "AGREEMENT", null, "END",
                        3, 3, "丙把校徽别在外套上。", "李老师", "试互审"),
                // 10 身份待核（新值未保留在读班级）
                new MiniArcSummaryService.FactUpdateItem("B4", "沈清欢的身份", "IDENTITY", "坐后墙那排旁听", "SET",
                        3, 3, "沈清欢去后墙旁听。", "沈清欢", "班级与在校关系"),
                // 11 SET 缺新值
                new MiniArcSummaryService.FactUpdateItem(null, "空值项", "OTHER", null, "SET",
                        1, 1, "甲把旧书摊搬到东巷口。")));
        var review = new MiniArcSummaryService.ArcReviewResult(out, List.of(
                new MiniArcSummaryService.OldFactRef("B1", b1),
                new MiniArcSummaryService.OldFactRef("B2", b2),
                new MiniArcSummaryService.OldFactRef("B3", b3),
                new MiniArcSummaryService.OldFactRef("B4", b4)));
        var service = new MiniArcSummaryService(null);
        var artifacts = service.mapArtifacts(review, raw, slices, null, null, "旧书摊");
        var changes = artifacts.factChanges();
        assertNotNull(changes);
        assertEquals(4, changes.size());
        assertEquals("4-1", changes.get(0).getFactId());
        assertEquals("新招牌位置", changes.get(0).getKey());
        assertEquals(BibleFact.STATUS_ACTIVE, changes.get(0).getStatus());
        assertEquals("1-1", changes.get(1).getFactId());
        assertEquals("东巷口", changes.get(1).getValue());
        assertEquals("1-2", changes.get(2).getFactId());
        assertEquals("END", changes.get(2).getOperation());
        assertNull(changes.get(2).getValue());
        assertEquals("4-2", changes.get(3).getFactId());
        assertEquals(BibleFact.STATUS_PENDING_REVIEW, changes.get(3).getStatus());
        assertEquals("6-2", changes.get(3).getCandidateFactId());
        assertEquals("旧书摊搬完，借书约定已结束", artifacts.result());
        assertEquals(1, artifacts.progress().size());
        assertEquals("2003年春", review.output().getTimePoint());

        var trace = artifacts.factProposalReview();
        assertNotNull(trace);
        assertEquals(11, trace.total());
        assertEquals(11, trace.entries().size());
        for (int i = 0; i < trace.entries().size(); i++) {
            assertEquals(i + 1, trace.entries().get(i).index(), "提案按原序号逐一对账");
        }
        var e1 = trace.entries().get(0);
        assertEquals("ADDED", e1.outcome());
        assertNull(e1.ref());
        assertEquals("4-1", e1.targetFactId());
        assertEquals("新招牌位置", e1.targetKey());
        assertEquals("东巷口", e1.proposedValue());
        assertEquals(Integer.valueOf(4), e1.chapterNo());
        assertEquals(Integer.valueOf(1), e1.localParagraphStart());

        var e2 = trace.entries().get(1);
        assertEquals("UPDATED", e2.outcome());
        assertEquals("B1", e2.ref());
        assertEquals("1-1", e2.targetFactId());
        assertEquals("旧书摊位置", e2.targetKey());
        assertEquals("西街口", e2.oldValue());
        assertEquals("东巷口", e2.proposedValue());
        assertEquals(Integer.valueOf(1), e2.oldChapterNo());
        assertEquals(Integer.valueOf(4), e2.chapterNo());
        assertEquals(Integer.valueOf(1), e2.localParagraphStart());

        var e3 = trace.entries().get(2);
        assertEquals("ENDED", e3.outcome());
        assertEquals("END", e3.operation());
        assertEquals("1-2", e3.targetFactId());
        assertEquals("周一归还", e3.oldValue());
        assertNull(e3.proposedValue(), "END 无新值，附带的说明不得记为拟写值");
        assertEquals(Integer.valueOf(2), e3.localParagraphStart());

        var e4 = trace.entries().get(3);
        assertEquals("SAME_VALUE", e4.outcome());
        assertEquals("东巷口", e4.proposedValue());
        assertNull(e4.chapterNo(), "未核实来源不附章内位置");

        var e5 = trace.entries().get(4);
        assertEquals("DUPLICATE_SKIPPED", e5.outcome());
        assertEquals(Integer.valueOf(4), e5.chapterNo());

        var e6 = trace.entries().get(5);
        assertEquals("REJECTED", e6.outcome());
        assertTrue(e6.reason().startsWith("引文或段号失败："), e6.reason());
        assertNull(e6.chapterNo());

        var e7 = trace.entries().get(6);
        assertEquals("REJECTED", e7.outcome());
        assertTrue(e7.reason().contains("无效引用：ref 未命中"), e7.reason());

        var e8 = trace.entries().get(7);
        assertEquals("REJECTED", e8.outcome());
        assertTrue(e8.reason().contains("无效引用：缺少 key"), e8.reason());

        var e9 = trace.entries().get(8);
        assertEquals("REJECTED", e9.outcome());
        assertTrue(e9.reason().contains("主体或事项不符"), e9.reason());
        assertEquals("45-1", e9.targetFactId());
        assertEquals("问能否试一个月", e9.oldValue());

        var e10 = trace.entries().get(9);
        assertEquals("PENDING_REVIEW", e10.outcome());
        assertEquals("B4", e10.ref());
        assertEquals("4-2", e10.targetFactId());
        assertEquals("6-2", e10.candidateFactId());
        assertEquals("一（2）班学生，斜后方邻座", e10.oldValue());
        assertEquals(Integer.valueOf(6), e10.oldChapterNo());
        assertTrue(e10.reason().contains("未保留在读班级"), e10.reason());
        assertEquals(Integer.valueOf(4), e10.chapterNo());
        assertEquals(Integer.valueOf(3), e10.localParagraphStart());

        var e11 = trace.entries().get(10);
        assertEquals("REJECTED", e11.outcome());
        assertTrue(e11.reason().contains("缺少新值"), e11.reason());

        // 账本行为保持不变：新增与更新生效、END 退出、待核不覆盖原值
        var prior = arcEnd(1, 1, List.of(
                new ArcFactChange("旧书摊位置", "HOME", "西街口", "SET", "西街口", 1, "1-1", null, 1, 1),
                new ArcFactChange("借书约定", "AGREEMENT", "周一归还", "SET", "周一归还", 1, "1-2", null, 2, 2),
                new ArcFactChange("陈爱华试互审", "AGREEMENT", "问能否试一个月", "SET", "问能否试一个月", 1, "45-1", null, 3, 3),
                new ArcFactChange("沈清欢的身份", "IDENTITY", "一（2）班学生，斜后方邻座", "SET",
                        "一（2）班学生，斜后方邻座", 1, "6-2", null, 4, 4)), "起账");
        var afterHistory = List.of(prior, arcEnd(4, 4, changes, "搬迁"));
        var activeAfter = DynamicBible.currentFacts(afterHistory, 5, null);
        assertEquals("东巷口", activeAfter.stream().filter(f -> "1-1".equals(f.getFactId())).findFirst().orElseThrow().getValue());
        assertTrue(activeAfter.stream().anyMatch(f -> "4-1".equals(f.getFactId())));
        assertTrue(activeAfter.stream().noneMatch(f -> "1-2".equals(f.getFactId())));
        assertEquals("一（2）班学生，斜后方邻座",
                activeAfter.stream().filter(f -> "6-2".equals(f.getFactId())).findFirst().orElseThrow().getValue());
        var pendingAfter = DynamicBible.pendingReviewFacts(afterHistory, 5);
        assertEquals(1, pendingAfter.size());
        assertEquals("6-2", pendingAfter.get(0).getCandidateFactId());

        // 零提案与全部拒收可区分
        var emptyOut = new MiniArcSummaryService.ArcReviewOutput();
        emptyOut.setFactUpdates(List.of());
        var emptyArt = service.mapArtifacts(new MiniArcSummaryService.ArcReviewResult(emptyOut, List.of()),
                raw, slices, null, null, "");
        assertEquals(0, emptyArt.factProposalReview().total());
        assertTrue(emptyArt.factProposalReview().entries().isEmpty());

        var rejectedOut = new MiniArcSummaryService.ArcReviewOutput();
        rejectedOut.setFactUpdates(List.of(new MiniArcSummaryService.FactUpdateItem(
                "B99", "不存在", "OTHER", "某值", "SET", 1, 1, "甲把旧书摊搬到东巷口。")));
        var rejectedArt = service.mapArtifacts(new MiniArcSummaryService.ArcReviewResult(rejectedOut, List.of()),
                raw, slices, null, null, "");
        assertNull(rejectedArt.factChanges());
        assertEquals(1, rejectedArt.factProposalReview().total());
        assertEquals(1, rejectedArt.factProposalReview().entries().size());
        assertEquals("REJECTED", rejectedArt.factProposalReview().entries().get(0).outcome());

        // 复盘写入运行记录为可选信息；写入失败不抛出、不影响事务
        Path dir = Files.createTempDirectory("miniarc-trace-record");
        var save = cn.novel.yonren.domain.novel.service.armory.node.GenerateMiniArcNode.class.getDeclaredMethod(
                "saveArcRunRecord", Path.class, int.class, int.class,
                MiniArcPlannerService.ArcIdea.class, MiniArcPlannerService.CorrectionDecision.class,
                MiniArcPlannerService.MaterialSelection.class, Map.class, long.class, List.class,
                MiniArcSummaryService.FactProposalReview.class);
        save.setAccessible(true);
        var idea = new MiniArcPlannerService.ArcIdea("2003年春", "搬迁旧书摊", List.of());
        var selection = new MiniArcPlannerService.MaterialSelection(List.of(), List.of(), false);
        save.invoke(null, dir, 4, 4, idea, null, selection, Map.of(), 1L, List.of(), trace);
        String json = Files.readString(dir.resolve("mini-arc-4-record.json"));
        assertTrue(json.contains("factProposalReview"), json);
        assertTrue(json.contains("\"total\":11"), json);
        assertTrue(json.contains("DUPLICATE_SKIPPED"), json);
        Path blocker = Files.createTempFile("miniarc-record-blocker", ".tmp");
        assertDoesNotThrow(() -> save.invoke(null, blocker, 4, 4, idea, null, selection,
                Map.of(), 1L, List.of(), trace));
    }

    @Test
    void repeatedMergesPreserveOriginalCutsAndAllEvidence() {
        String raw = "  2002年10月 A\r\n\r\n B \r\n三天后 C  \r\n";
        var cuts = List.of(
                new MiniArcSplitter.CutItem(1, " ", "A", "2002年10月", 1, "A"),
                new MiniArcSplitter.CutItem(2, "第二段", "B", null, null, "B"),
                new MiniArcSplitter.CutItem(3, "第三段", "C", "三天后", 3, "C"));
        var combined = MiniArcSplitter.split(raw, cuts, 2, 1, 1100);
        assertEquals(1, combined.size());
        var s = combined.get(0);
        assertEquals("第二段", s.title());
        assertEquals("A；B；C", s.summary());
        assertEquals(List.of(1, 2, 3), cuts.stream().map(MiniArcSplitter.CutItem::getEnd).toList());
        assertEquals(List.of("A", "B", "C"), cuts.stream()
                .map(MiniArcSplitter.CutItem::getCheatMechanismEvidence).toList());
        var bound = ChapterSummaryEntity.builder().chapterNo(1).build();
        MiniArcClock.bindChapterTime(bound, s, cuts, List.of(), null);
        assertEquals(2, bound.getChapterTimeNodes().size());
        assertEquals("2002年10月", bound.getTimePoint());
        assertTrue(MiniArcSplitter.verifyLossless(raw, combined));
        assertFalse(MiniArcSplitter.verifyLossless(raw.replace(" B ", " X "), combined));
        assertFalse(MiniArcSplitter.verifyLossless(raw + "D", combined));
        var invalid = new MiniArcSplitter.ChapterSlice(1, 1, 3, "题", "摘要", s.content(), -1, s.endOffset());
        assertFalse(MiniArcSplitter.verifyLossless(raw, List.of(invalid)));
        var fixed = MiniArcSplitter.split(raw, cuts, 3, 1);
        assertEquals(3, fixed.size());
        assertFalse(MiniArcSplitter.verifyLossless(raw, List.of(fixed.get(0), fixed.get(2))));
    }
}
