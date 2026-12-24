package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcFactChange;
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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
                raw, 3, "2002年5月18日", "约两三天", "留货与回话", List.of(oldFact), new java.util.HashMap<>(), List.of());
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
    void fixedReviewRejectsRegroupingAndRetriesWithSameManuscript() {
        LlmGateway gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn(
                "{\"brief\":\"全幕\",\"chapters\":[{\"end\":2,\"summary\":\"错误合章\"}]}",
                "{\"brief\":\"全幕\",\"chapters\":[{\"end\":1,\"summary\":\"甲\"},{\"end\":2,\"summary\":\"乙\"}]}");
        var service = new MiniArcSummaryService(gateway);
        var review = service.summarizeArc(null, "甲章。\n乙章。", 1, null, null, null, List.of(), null, List.of(1, 2));
        assertEquals("甲", review.output().getChapters().get(0).getSummary());
        var calls = ArgumentCaptor.forClass(LlmCall.class);
        verify(gateway, times(2)).complete(any(), calls.capture());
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
        assertTrue(change.getEvidence().contains(answer));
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
    }

    @Test
    void summaryFailureNeverPublishesBriefOnlySalvage() {
        LlmGateway gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn("{\"brief\":\"只抢救出来的半句\"");
        var service = new MiniArcSummaryService(gateway);
        String raw = "正文第一段。\n\n正文第二段。";
        AppException ex = assertThrows(AppException.class, () -> service.summarizeArc(
                new cn.novel.yonren.domain.novel.model.valobj.StoryVO(), raw, 1, null, null, null, List.of(), new java.util.HashMap<>(), List.of()));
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
    void legacyCatalogAndRenderHelpersRemainCompatible() {
        // selectBible 仅保留选中的键、AUTHOR 与 AGREEMENT
        var selected = DynamicBible.selectBible(List.of(
                new BibleFact("未选", "OTHER", "v", 1, null, "MODEL"),
                new BibleFact("约定", "AGREEMENT", "v", 1, null, "MODEL")), List.of());
        assertEquals(1, selected.size());
        assertEquals("约定", selected.get(0).getKey());
    }
}
