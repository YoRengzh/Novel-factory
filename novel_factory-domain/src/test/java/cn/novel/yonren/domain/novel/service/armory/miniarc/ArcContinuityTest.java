package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcFactChange;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.BibleFact;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.memory.OutlineSegmentParser;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ArcContinuityTest {
    private static final String NAME = "陆瑾瑜";
    private static final BibleFact SCHOOL = new BibleFact("陆瑾瑜的学校", "IDENTITY", "文庙路小学", 3, null, "MODEL", "3-1");

    @Test
    void inferredUpdateNeedsTheSameEvidenceAsExplicitUpdate() {
        for (String ref : new String[]{"B1", "[B1]", null}) {
            assertNull(schoolChange(ref, null, NAME));
            assertNull(schoolChange(ref, "他转到南门小学。", NAME));
            assertNull(schoolChange(ref, "陆瑾瑜转到南门小学。", "沈清欢"));
            assertEquals("3-1", schoolChange(ref, "陆瑾瑜转到南门小学。", NAME).get(0).getFactId());
        }
    }

    @Test
    void exactAgreementCanBeReportedByTheOtherPartyButStillNeedsAQuote() {
        var old = new BibleFact("蒋老师要陆瑾瑜问陈爱华试互审", "AGREEMENT", "问能否试一个月", 45, null, "MODEL", "45-1");
        old.setSubject(NAME);
        String text = "陈爱华答应了。";
        var item = new MiniArcSummaryService.FactUpdateItem("B1", old.getKey(), "AGREEMENT",
                null, "END", 1, 1, null, "陈爱华", "试互审");
        assertNull(update(old, item, text));
        item.setEvidence(text);
        assertEquals("45-1", update(old, item, text).get(0).getFactId());
        item.setSubject("李老师");
        assertNull(update(old, item, text));
        item.setSubject("陈爱华");
        item.setKey("陈爱华试互审");
        assertNull(update(old, item, text));
        item.setKey(old.getKey());
        item.setRef("[B9]");
        assertNull(update(old, item, text));
    }

    @Test
    void temporaryActivityDoesNotReplaceEnrollmentButAnActualClassChangeCan() {
        var old = new BibleFact("沈清欢的身份", "IDENTITY", "一（2）班学生，斜后方邻座", 6, null, "MODEL", "6-2");
        String text = "沈清欢去后墙旁听。";
        var item = new MiniArcSummaryService.FactUpdateItem("B1", old.getKey(), "IDENTITY",
                "坐后墙那排旁听", "SET", 1, 1, text, "沈清欢", "班级与在校关系");
        var change = update(old, item, text).get(0);
        assertEquals(BibleFact.STATUS_PENDING_REVIEW, change.getStatus());
        assertEquals("6-2", change.getCandidateFactId());
        assertNotEquals("6-2", change.getFactId());
        var active = new LinkedHashMap<String, BibleFact>();
        active.put(DynamicBible.identityKey(old), old);
        DynamicBible.applyReplayChange(active, change, 61);
        assertEquals(List.of(old), List.copyOf(active.values()));
        item.setValue("二（1）班学生");
        item.setEvidence("沈清欢已转入二（1）班。");
        assertEquals("6-2", update(old, item, item.getEvidence()).get(0).getFactId());
    }

    private List<ArcFactChange> update(BibleFact old, MiniArcSummaryService.FactUpdateItem item, String text) {
        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setFactUpdates(List.of(item));
        var review = new MiniArcSummaryService.ArcReviewResult(out, List.of(new MiniArcSummaryService.OldFactRef("B1", old)));
        return new MiniArcSummaryService(null).mapArtifacts(review, text,
                MiniArcSplitter.split(text, List.of(new MiniArcSplitter.CutItem(1)), 1, 61), null, null, "").factChanges();
    }

    @Test
    void planShowsTheInterveningResultOnlyForAnOlderRelatedAgreement() {
        var story = StoryContextEntity.builder().protagonist(NAME).chapterGoal("1-60章：陈爱华试互审").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var planner = new MiniArcPlannerService();
        var ctx = new DefaultArmoryFactory.DynamicContext();
        var earlier = ChapterSummaryEntity.builder().chapterNo(47).arcReview(ChapterSummaryEntity.ArcReview.builder()
                .startChapter(46).result("陈爱华同意的互审试验已结束。晚饭吃面。").build()).build();
        var prev = ChapterSummaryEntity.builder().chapterNo(49).arcReview(ChapterSummaryEntity.ArcReview.builder()
                .startChapter(48).result("已经汇报提分情况。").build()).build();
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(46).build(), earlier,
                ChapterSummaryEntity.builder().chapterNo(48).build(), prev);
        var old = new BibleFact("陈爱华试互审", "AGREEMENT", "问能否试一个月", 45, null, "MODEL", "45-1");
        var plan = planner.buildPlanPrompt(cmd, ctx, history, 50, 2, null, List.of(old));
        assertTrue(plan.contains("第47章幕末结果") && plan.contains("互审试验已结束。"), plan);
        assertTrue(plan.contains("已经汇报提分情况。"));
        assertFalse(plan.contains("晚饭吃面"));
        assertFalse(planner.buildPlanPrompt(cmd, ctx, history, 50, 2, null, List.of()).contains("第47章幕末结果"));
        var other = new BibleFact("陈爱华代收书款", "AGREEMENT", "明天到办公室", 45, null, "MODEL", "45-2");
        assertFalse(planner.buildPlanPrompt(cmd, ctx, history, 50, 2, null, List.of(other)).contains("第47章幕末结果"));
        old.setChapterNo(48);
        assertFalse(planner.buildPlanPrompt(cmd, ctx, history, 50, 2, null, List.of(old)).contains("第47章幕末结果"));
        earlier.setFactChanges(List.of(new ArcFactChange(old.getKey(), "AGREEMENT", null, "END",
                "试验已结束", 47, "45-1", null, 1, 1)));
        String closed = planner.buildPlanPrompt(cmd, ctx, history, 50, 2, null, List.of());
        assertTrue(closed.contains("互审试验已结束。"));
        assertFalse(closed.contains("问能否试一个月"));
    }

    private List<ArcFactChange> schoolChange(String ref, String evidence, String subject) {
        String text = "陆瑾瑜转到南门小学。";
        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setFactUpdates(List.of(new MiniArcSummaryService.FactUpdateItem(ref, SCHOOL.getKey(), "IDENTITY",
                "南门小学", "SET", 1, 1, evidence, subject, "在读学校")));
        var review = new MiniArcSummaryService.ArcReviewResult(out, List.of(new MiniArcSummaryService.OldFactRef("B1", SCHOOL)));
        return new MiniArcSummaryService(null).mapArtifacts(review, text,
                MiniArcSplitter.split(text, List.of(new MiniArcSplitter.CutItem(1)), 1, 7), null, null, "").factChanges();
    }

    @Test
    void replayPreservesDistinctIdsAndClassOfficeDoesNotChangeGrade() {
        var facts = new LinkedHashMap<String, BibleFact>();
        DynamicBible.applyReplayChange(facts, new ArcFactChange("陆瑾瑜的年级", "IDENTITY", "三年级",
                "SET", "三年级", 3, "3-1", null, 1, 1), 3);
        DynamicBible.applyReplayChange(facts, new ArcFactChange("陆瑾瑜的班级职务", "IDENTITY", "班长",
                "SET", "当班长", 4, "4-1", null, 1, 1), 4);
        assertEquals(2, facts.size());
        var state = MiniArcClock.resolveWorldTimeState(List.of(), List.copyOf(facts.values()), NAME, 5, null);
        assertEquals(3, state.growthGradeLevel());
        assertFalse(MiniArcClock.isProtagonistGrowthFact(
                new BibleFact("陆瑾瑜的同桌周进", "IDENTITY", "五年级学生", 6, null, "MODEL", "6-1"), NAME));
    }

    @Test
    void passingMentionDoesNotCloseStageGoals() {
        var story = StoryContextEntity.builder().protagonist(NAME)
                .chapterGoal("1-45章（2002年—2008年｜4岁至小学中期）：搬家安顿；躲非典板蓝根。\n"
                        + "46-95章（2009年—2013年夏｜小学高年级至初中毕业）：初遇宋知渔。").build();
        var h = List.of(ChapterSummaryEntity.builder().chapterNo(45)
                .summary("父亲说暂时不搬家安顿，妈妈感冒戴了口罩。").build());
        var grade = new BibleFact("陆瑾瑜的年级", "IDENTITY", "三年级", 45, null, "MODEL", "45-1");
        var pending = StageProgressTracker.pendingGoalsForSummary(story, h, 46, List.of(grade), NAME);
        var arc = MiniArcPlannerService.arcContext(story, h, 46, List.of(grade));
        assertEquals("1-45", arc.stageKey());
        assertTrue(arc.outlineHint().startsWith("1-45章"));
        assertEquals(pending, arc.pendingGoals());
        assertTrue(arc.alignment().isBehind());
        assertEquals(List.of("搬家安顿", "躲非典板蓝根"), pending.stream().map(StageProgressTracker.IndexedGoal::goal).toList());
    }

    @Test
    void goalExtractionKeepsParallelPeopleAndSubjectsAndReplaysOnlyExactStageGoals() {
        var story = StoryContextEntity.builder().protagonist(NAME)
                .chapterGoal("1-10章（2002年—2004年｜小学）：拿数、信双科正式省队名额；与宋知渔、苏星河跑通三人互出题通信网；搬家安顿；躲非典板蓝根；买旧自行车。\n"
                        + "11-20章（2005年—2007年｜小学高年级）：拿数、信双科正式省队名额；进入重点小学。").build();
        var parsed = OutlineSegmentParser.parse(story.getChapterGoal());
        var goals = StageProgressTracker.extractGoals(parsed.segmentFor(1));
        assertEquals(List.of("拿数、信双科正式省队名额", "与宋知渔、苏星河跑通三人互出题通信网",
                        "搬家安顿", "躲非典板蓝根", "买旧自行车"),
                goals.stream().map(StageProgressTracker.IndexedGoal::goal).toList());
        assertEquals(List.of("G1", "G2", "G3", "G4", "G5"),
                goals.stream().map(StageProgressTracker.IndexedGoal::id).toList());

        // 旧残句完成记录不能关闭新版整句目标；完整老目标仍可识别为已完成
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(5)
                .arcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(1)
                        .stageGoalUpdates(List.of(
                                ChapterSummaryEntity.StageGoalUpdate.builder().stageKey("1-10")
                                        .goal("信双科正式省队名额").status("COMPLETED").chapterNo(5).evidence("旧残句依据").build(),
                                ChapterSummaryEntity.StageGoalUpdate.builder().stageKey("1-10")
                                        .goal("搬家安顿").status("COMPLETED").chapterNo(5).evidence("搬进新租平房").build()))
                        .build()).build());
        var snap = StageProgressTracker.evaluate(parsed, null, history, 6);
        assertEquals(5, snap.goals().size());
        assertEquals("PENDING", snap.goals().get(0).status(), "旧残句完成不能关闭整句目标");
        assertEquals("COMPLETED", snap.goals().get(2).status(), "完整老目标仍按原文匹配");
        var pending = StageProgressTracker.pendingGoals(parsed, null, snap, 6);
        assertEquals(List.of("G1", "G2", "G4", "G5"),
                pending.stream().map(StageProgressTracker.IndexedGoal::id).toList());
        assertEquals("拿数、信双科正式省队名额", pending.get(0).goal());

        // 同名目标跨阶段按 stageKey 隔离：上一阶段已完成不关闭下一阶段同名目标
        var stageOneDone = List.of(ChapterSummaryEntity.builder().chapterNo(9)
                .arcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(1)
                        .stageGoalUpdates(List.of(ChapterSummaryEntity.StageGoalUpdate.builder().stageKey("1-10")
                                .goal("拿数、信双科正式省队名额").status("COMPLETED").chapterNo(9)
                                .evidence("拿数、信双科正式省队名额").build()))
                        .build()).build());
        var nextSnap = StageProgressTracker.evaluate(parsed, null, stageOneDone, 11);
        assertEquals("11-20", nextSnap.stageKey());
        assertEquals("PENDING", nextSnap.goals().get(0).status());
        assertEquals("拿数、信双科正式省队名额", nextSnap.goals().get(0).goal());

        // 旧档缺少 stageKey 时按记录章号落在当前段内隔离，不跨阶段误关
        var legacyNoStageKey = List.of(ChapterSummaryEntity.builder().chapterNo(9)
                .arcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(1)
                        .stageGoalUpdates(List.of(ChapterSummaryEntity.StageGoalUpdate.builder()
                                .goal("拿数、信双科正式省队名额").status("COMPLETED").chapterNo(9).evidence("旧档依据").build()))
                        .build()).build());
        assertEquals("PENDING", StageProgressTracker.evaluate(parsed, null, legacyNoStageKey, 11).goals().get(0).status());

        // 生成与编辑共用同一待核目标列表，编号一致
        var arc = MiniArcPlannerService.arcContext(story, history, 6, List.of());
        assertEquals(pending, arc.pendingGoals());
    }

    @Test
    void hiddenSchoolIsNotOverwrittenAndUnknownRefCannotAddressIt() {
        String text = "陆瑾瑜转到南门小学。";
        var out = new MiniArcSummaryService.ArcReviewOutput();
        out.setFactUpdates(List.of(
                new MiniArcSummaryService.FactUpdateItem("B1", SCHOOL.getKey(), "IDENTITY", "南门小学", "SET", 1, 1, text),
                new MiniArcSummaryService.FactUpdateItem(null, SCHOOL.getKey(), "IDENTITY", "南门小学", "SET", 1, 1, text)));
        var review = new MiniArcSummaryService.ArcReviewResult(out, List.of(), List.of(), List.of(SCHOOL));
        var changes = new MiniArcSummaryService(null).mapArtifacts(review, text,
                MiniArcSplitter.split(text, List.of(new MiniArcSplitter.CutItem(1)), 1, 7), null, null, "").factChanges();
        assertEquals(1, changes.size());
        assertEquals(BibleFact.STATUS_PENDING_REVIEW, changes.get(0).getStatus());
        assertEquals("3-1", changes.get(0).getCandidateFactId());
    }

    @Test
    void oldSchoolIsOnlyAHistoricalReferenceAndNeverBeatsAnActiveFact() {
        var story = StoryContextEntity.builder().protagonist(NAME).build();
        var h = List.of(ChapterSummaryEntity.builder().chapterNo(5)
                .arcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(3)
                        .result("第一天，陆瑾瑜已在文庙路小学一（2）班落座。").build()).build());
        var arc = MiniArcPlannerService.arcContext(story, h, 6);
        assertTrue(arc.schoolHistory().contains("文庙路小学"));
        assertNull(arc.characters().school());
        assertTrue(arc.activeFacts().isEmpty());
        var current = new BibleFact("陆瑾瑜的学校", "IDENTITY", "新学校", 5, null, "MODEL", "5-2");
        var updated = MiniArcPlannerService.arcContext(story, h, 6, List.of(current));
        assertTrue(updated.schoolHistory().isBlank());
        assertTrue(updated.characters().render(false).contains("新学校"));
    }

    @Test
    void observationsKeepLocalParagraphsAndDoNotPromoteMentionsToFacts() {
        var story = StoryContextEntity.builder().protagonist(NAME).build();
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(1).timePoint("他四岁").build());
        var arc = MiniArcPlannerService.arcContext(story, history, 17, List.of(SCHOOL));
        String text = "女孩校徽上印着新建路小学。\n陆瑾瑜在看五年级教材。\n\n"
                + "他一个十一岁的孩子。\n\n傅家弄小学放了假。\n这一世他才十岁。";
        var slices = MiniArcSplitter.split(text, List.of(new MiniArcSplitter.CutItem(2),
                new MiniArcSplitter.CutItem(5)), 2, 17);
        var observations = ArcContinuityReview.observe(arc, NAME, null, slices, List.of());
        assertEquals(List.of("年龄18.1", "学校18.2", "年龄18.3"),
                observations.stream().map(o -> o.topic() + o.chapter() + "." + o.paragraph()).toList());
        assertTrue(observations.get(1).prior().contains("文庙路小学"));
        assertEquals(List.of(SCHOOL), arc.activeFacts());
        assertTrue(com.alibaba.fastjson2.JSON.toJSONString(observations).contains("十一岁的孩子"));
    }

    @Test
    void gradeReviewRequiresDirectAttribution() {
        var story = StoryContextEntity.builder().protagonist(NAME).build();
        var grade = new BibleFact("陆瑾瑜的年级", "IDENTITY", "三年级", 3, null, "MODEL", "3-1");
        var arc = MiniArcPlannerService.arcContext(story, List.of(), 17, List.of(grade));
        String text = "正月初一陆瑾瑜去拜年。\n陆瑾瑜碰到一个五年级男孩。\n陆瑾瑜读五年级教材。\n陆瑾瑜升入四年级。";
        var slices = MiniArcSplitter.split(text, List.of(new MiniArcSplitter.CutItem(4)), 1, 17);
        var notes = ArcContinuityReview.observe(arc, NAME, null, slices, null);
        assertEquals(1, notes.size());
        assertEquals("年级", notes.get(0).topic());
        assertEquals(4, notes.get(0).paragraph());
    }

    @Test
    void yearInSnapshotAloneDoesNotConfirmAnOutlineStage() {
        var planner = new MiniArcPlannerService();
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(18).timePoint("2002年秋")
                .timePointEvidence("2002年秋").timePointScope("CURRENT").build());
        for (String outline : List.of(
                "1-20章（2018年—2019年｜高一）：参加高中联赛；升入高中就读。",
                "1-20章（1998年—1999年）：参加高中联赛；升入高中就读。",
                "1-10章：进入旧城生活；认识街坊朋友。\n11-20章：参加高中联赛；升入高中就读。")) {
            var story = StoryContextEntity.builder().protagonist(NAME).chapterGoal(outline).build();
            var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).build();
            var arc = MiniArcPlannerService.arcContext(story, history, 19);
            assertTrue(arc.outlineReferenceOnly(), outline);
            String plan = planner.buildPlanPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), history, 19, 1);
            assertTrue(plan.contains("2002年秋") && plan.contains("参加高中联赛"), plan);
            assertTrue(plan.contains("仅按章号定位"), plan);
            assertFalse(plan.contains("当前所处阶段") || plan.contains("主动推进尚未完成的阶段目标"), plan);
        }
    }

    @Test
    void ageAndEraConfirmAStageOnlyWhenTheyMatchTheOutline() {
        var age = new ChapterSummaryEntity.ConsistencyFact("NUMBER", NAME + "年龄", "11岁", NAME, "他今年十一岁");
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(18).timePoint("天启二年秋夜")
                .consistencyFacts(List.of(age)).build());
        var story = StoryContextEntity.builder().protagonist(NAME).build();
        for (String label : List.of("10岁至12岁", "天启元年—三年")) {
            story.setChapterGoal("1-20章（" + label + "）：入京求学。");
            assertFalse(MiniArcPlannerService.arcContext(story, history, 19).outlineReferenceOnly(), label);
        }
        for (String label : List.of("15岁至16岁", "天启五年—十年", "京师")) {
            story.setChapterGoal("1-20章（" + label + "）：入京求学。");
            assertTrue(MiniArcPlannerService.arcContext(story, history, 19).outlineReferenceOnly(), label);
        }
    }

    @Test
    void invalidOrIncompletePreviousArcCannotSupplyTheHandoverOrSceneTime() {
        var story = StoryContextEntity.builder().protagonist(NAME).chapterGoal("1-20章：开店").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var planner = new MiniArcPlannerService();
        var ch8 = ChapterSummaryEntity.builder().chapterNo(8).timePoint("深秋")
                .timePointEvidence("深秋").timePointScope("CURRENT").build();
        var ch9 = ChapterSummaryEntity.builder().chapterNo(9).summary("旧章摘要").build();
        var end = ChapterSummaryEntity.builder().chapterNo(10).arcReview(
                ChapterSummaryEntity.ArcReview.builder().startChapter(8).result("上幕旧约").build()).build();
        for (var history : List.of(List.of(ch8, end), List.of(ch8, ch8, end), List.of(ch9, end),
                List.of(ch8, ch9))) {
            assertNull(MiniArcPlannerService.immediatePrevArc(history, 11));
            assertEquals("", MiniArcPlannerService.previousArcResult(history, 11));
            String plan = planner.buildPlanPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), history, 11, 1);
            assertFalse(plan.contains("【上一幕实际结果】"), plan);
            assertFalse(plan.contains("当前场景时间：深秋"), plan);
        }
        assertEquals("上幕旧约", MiniArcPlannerService.previousArcResult(List.of(end, ch8, ch9), 11));
        assertEquals("旧章摘要", MiniArcPlannerService.previousArcResult(List.of(ch9), 10));
    }

    @Test
    void previousArcBoundsSurviveEmptyHandoverAndKeepClockRange() {
        var story = StoryContextEntity.builder().protagonist(NAME).chapterGoal("1-20章：开店").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var ctx = new DefaultArmoryFactory.DynamicContext();

        var ch8 = ChapterSummaryEntity.builder().chapterNo(8).summary("第八章").build();
        var ch9 = ChapterSummaryEntity.builder().chapterNo(9).timePoint("深秋")
                .timePointEvidence("深秋").timePointScope("PENDING").build();

        var nonEmpty = ChapterSummaryEntity.builder().chapterNo(10)
                .arcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(8).result("上幕交接文字").build()).build();
        var explicitEmpty = ChapterSummaryEntity.builder().chapterNo(10)
                .arcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(8).result("").brief("旧回顾").build()).build();
        var legacyNull = ChapterSummaryEntity.builder().chapterNo(10).summary("末章摘要")
                .arcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(8).brief("旧回顾")
                        .progress(List.of(ChapterSummaryEntity.ArcProgress.builder().outcome("上幕进展").build())).build()).build();

        for (var end : List.of(nonEmpty, explicitEmpty, legacyNull)) {
            var history = List.of(ch8, ch9, end);
            var bounds = MiniArcPlannerService.immediatePrevArc(history, 11);
            assertNotNull(bounds);
            assertEquals(8, bounds.startChapter());
            assertEquals(10, bounds.endChapter());
            var arc = MiniArcPlannerService.arcContext(story, history, 11, List.of());
            assertEquals("深秋（第9章）", arc.clock().currentSceneTime(), "上幕范围有效时取同幕较早章节的最后节点");
        }
        assertEquals("上幕交接文字", MiniArcPlannerService.previousArcResult(List.of(ch8, ch9, nonEmpty), 11));
        assertEquals("", MiniArcPlannerService.previousArcResult(List.of(ch8, ch9, explicitEmpty), 11));
        assertEquals("上幕进展", MiniArcPlannerService.previousArcResult(List.of(ch8, ch9, legacyNull), 11));
        String planEmpty = new MiniArcPlannerService().buildPlanPrompt(cmd, ctx, List.of(ch8, ch9, explicitEmpty), 11, 1);
        assertTrue(planEmpty.contains("当前场景时间：深秋（第9章）"), planEmpty);
        assertFalse(planEmpty.contains("【上一幕实际结果】"), planEmpty);

        // 单章上幕
        var single = ChapterSummaryEntity.builder().chapterNo(10)
                .arcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(10).result("").build()).build();
        var singleBounds = MiniArcPlannerService.immediatePrevArc(List.of(single), 11);
        assertNotNull(singleBounds);
        assertEquals(10, singleBounds.startChapter());
        assertEquals(10, singleBounds.endChapter());

        // 缺末章：历史只到第9章，不借用更早一幕
        var missingEnd = List.of(
                ChapterSummaryEntity.builder().chapterNo(8).arcReview(
                        ChapterSummaryEntity.ArcReview.builder().startChapter(8).result("旧幕").build()).build(),
                ChapterSummaryEntity.builder().chapterNo(9).arcReview(
                        ChapterSummaryEntity.ArcReview.builder().startChapter(8).result("旧幕").build()).build());
        assertNull(MiniArcPlannerService.immediatePrevArc(missingEnd, 11));
        assertEquals("", MiniArcPlannerService.previousArcResult(missingEnd, 11));
        String plan = new MiniArcPlannerService().buildPlanPrompt(cmd, ctx, missingEnd, 11, 1);
        assertFalse(plan.contains("【上一幕实际结果】"), plan);

        // 非法起章
        for (Integer bad : java.util.Arrays.asList(null, 0, 11)) {
            var badEnd = ChapterSummaryEntity.builder().chapterNo(10).arcReview(
                    ChapterSummaryEntity.ArcReview.builder().startChapter(bad).result("旧幕").build()).build();
            assertNull(MiniArcPlannerService.immediatePrevArc(List.of(badEnd), 11));
            assertEquals("", MiniArcPlannerService.previousArcResult(List.of(badEnd), 11));
            String badPlan = new MiniArcPlannerService().buildPlanPrompt(cmd, ctx, List.of(badEnd), 11, 1);
            assertFalse(badPlan.contains("【上一幕实际结果】"), badPlan);
        }
    }
}
