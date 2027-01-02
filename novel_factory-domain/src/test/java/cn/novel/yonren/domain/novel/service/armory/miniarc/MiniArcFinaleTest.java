package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.config.PromptBudgetProperties;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.*;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.memory.FinaleReviewService;
import cn.novel.yonren.domain.novel.service.armory.memory.OutlineSegmentParser;
import cn.novel.yonren.domain.novel.service.armory.node.GenerateMiniArcNode;
import cn.novel.yonren.domain.novel.service.armory.worker.ChapterWorker;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MiniArcFinaleTest {
    private static final String GOAL = """
            1-45章：家人团聚，开始学艺。
            46-525章：接手店铺，成立工坊。
            526-550章：试制失败，找到原因。
            551-578章：公开图纸，承担后果。
            579-600章（全书收尾）：交棒学徒，回乡团聚。
            """;
    private final MiniArcPlannerService planner = new MiniArcPlannerService();
    private final ArmoryCommandEntity cmd = ArmoryCommandEntity.builder().storyContextEntity(
            StoryContextEntity.builder().chapterGoal(GOAL).chapterCount(1).build()).build();

    private static DefaultArmoryFactory.DynamicContext context(Integer cap) {
        return DefaultArmoryFactory.DynamicContext.builder().maxChapterCount(cap).build();
    }

    private static MiniArcFinalePlan plan(int start, Integer cap) {
        var outline = OutlineSegmentParser.parse(GOAL);
        var stage = StageProgressTracker.evaluate(outline, null,
                List.of(ChapterSummaryEntity.builder().chapterNo(start - 1).build()), start);
        return MiniArcFinalePlan.forPlanning(GOAL, cap, start, stage, "");
    }

    @Test void stagesAreOnlySpaceReferencesAndDoNotRollForward() {
        assertTrue(plan(32,600).guidance().contains("参考余量 14 章，后续各段原分配 555 章"));
        assertTrue(plan(525,600).source().isBlank());
        assertTrue(plan(526,600).source().contains("公开图纸"));
        assertTrue(plan(526,600).source().contains("交棒学徒"));
        assertTrue(plan(550,600).guidance().contains("检查还缺哪些前因"));
        assertTrue(plan(551,600).guidance().contains("留出约 22 章"));
        assertTrue(planner.buildPlanPrompt(cmd,context(600),List.of(),566,1).contains("还可写 35 章"));
        assertTrue(plan(579,600).guidance().contains("尚未解决的关键选择"));
        assertTrue(plan(600,650).guidance().contains("约 1 章"));
        assertTrue(plan(601,650).guidance().contains("无需为凑章数扩线"));
        assertTrue(plan(526,null).source().contains("交棒学徒"));
    }

    @Test void compressedCapRoundsCumulativeBoundariesAndKeepsRealStage() {
        assertTrue(plan(2,300).guidance().contains("余量 22 章"));
        assertTrue(plan(263,300).source().isBlank());
        assertTrue(plan(264,300).source().contains("交棒学徒"));
        assertTrue(plan(276,300).guidance().contains("留出约 11 章"));
        var outline = OutlineSegmentParser.parse(GOAL);
        var lag = StageProgressTracker.evaluate(outline,null,List.of(ChapterSummaryEntity.builder().chapterNo(535).build()),536);
        String text = MiniArcFinalePlan.forPlanning(GOAL,600,566,lag,"").guidance();
        assertTrue(text.contains("已超出参考篇幅 15 章"), text);
        assertTrue(text.contains("后续各段原分配 50 章"), text);
    }

    @Test void partialVolumeGapsAndOverlapDoNotCreateAFalseSchedule() {
        var partial = GOAL.replace("全书收尾","本卷收尾");
        assertEquals("", MiniArcFinalePlan.forPlanning(partial,600,555,null,"").guidance());
        assertTrue(MiniArcFinalePlan.forPlanning(GOAL.replace("全书收尾","并非全书结局"),600,555,null,"").source().isEmpty());
        for (String goal : List.of(GOAL.replace("46-","44-"), GOAL.replace("46-","47-"))) {
            var p = MiniArcFinalePlan.forPlanning(goal,600,590,null,"");
            assertTrue(p.guidance().contains("无法连续对齐"));
            assertTrue(p.source().contains("交棒学徒"));
            assertFalse(p.source().contains("公开图纸"));
        }
        assertTrue(MiniArcFinalePlan.forPlanning(GOAL,2,1,null,"").guidance().contains("无法连续对齐"));
        assertEquals("",MiniArcFinalePlan.forPlanning(GOAL,600,580,null,GOAL).source());
        assertEquals("",MiniArcFinalePlan.forPlanning(null,null,1,null,"").guidance());
    }

    @Test void batchLimitDoesNotCloseBookOrSendDistantAuthorTextToWriter() {
        var ctx = context(600);
        String plan = planner.buildPlanPrompt(cmd,ctx,List.of(),526,1);
        assertTrue(plan.contains("含本章还可写 75 章"),plan);
        assertTrue(plan.contains("检查还缺哪些前因"));
        assertEquals(plan.indexOf("交棒学徒"),plan.lastIndexOf("交棒学徒"));
        assertTrue(plan.contains("交棒学徒"));
        assertFalse(plan.contains("本章到达全书上限"));
        assertFalse(writer(526,ctx).contains("交棒学徒"));
        assertFalse(writer(526,ctx).contains("全书最后一章"));
        assertTrue(writer(600,ctx).contains("全书最后一章"));
        assertFalse(writer(600,context(null)).contains("全书最后一章"));
    }

    private String writer(int start, DefaultArmoryFactory.DynamicContext ctx) {
        return writer(start, ctx, 1);
    }

    private String writer(int start, DefaultArmoryFactory.DynamicContext ctx, int deliverable) {
        return planner.buildWriterPrompt(cmd,ctx,List.of(),start,deliverable,
                new MiniArcPlannerService.AuthorBible(List.of(),List.of(),""),
                new MiniArcPlannerService.MaterialSelection(List.of(),List.of(),true),
                new MiniArcPlannerService.ArcIdea("当晚","讨论工坊困境",List.of()),"");
    }

    @Test void possibleFinalArcReachesBothPromptsWithoutForcingAChapterCount() {
        cmd.getStoryContextEntity().setChapterGoal(null);
        var ctx = context(100);
        for (int remaining = 2; remaining <= 6; remaining++) {
            int start = 101 - remaining;
            int limit = GenerateMiniArcNode.maxDeliverable(cmd.getStoryContextEntity(),100,100,start);
            String plan = planner.buildPlanPrompt(cmd,ctx,List.of(),start,limit);
            String draft = writer(start,ctx,limit);
            assertTrue(plan.contains("本幕可能到达全书上限"), plan);
            assertTrue(draft.contains("本幕可能到达全书上限"), draft);
            assertFalse(draft.contains("全书最后一章"));
            assertFalse(writer(start,ctx,limit - 1).contains("可能到达全书上限"));
            assertFalse(planner.buildPlanPrompt(cmd,ctx,List.of(),start,limit - 1).contains("可能到达全书上限"));
        }
        var cuts = java.util.stream.IntStream.rangeClosed(1,4)
                .mapToObj(i -> new MiniArcSplitter.CutItem(i,"章"+i,"摘要",null,null)).toList();
        var slices = MiniArcSplitter.split(("甲".repeat(1400)+"\n").repeat(4),cuts,4,97,
                MiniArcSplitter.minChapterChars(cmd));
        assertEquals(100, slices.get(3).chapterNo());
        assertFalse(writer(1,ctx,100).contains("可能到达全书上限"));
        assertFalse(writer(97,context(null),4).contains("可能到达全书上限"));
        assertFalse(planner.buildPlanPrompt(cmd,ctx,List.of(),1,100).contains("可能到达全书上限"));
    }

    @Test void writerLimitAlsoConstrainsTheSoftClosingWindow() {
        var story = new StoryVO();
        var module = new StoryVO.Module();
        var chat = new StoryVO.Module.ChatModel();
        chat.setMaxTokens(3000L);
        module.setChatModel(chat);
        story.setModule(module);
        cmd.setStoryVO(story);
        assertFalse(writer(97,context(100),4).contains("可能到达全书上限"));
        assertTrue(writer(98,context(100),3).contains("可能到达全书上限"));
    }

    @Test void undecidedEndingIsNotAnAuthorDeadline() {
        String prefix = "1-10章：起点。\n11-20章：经过。\n21-30章";
        for (String tail : List.of("：全书结局：待定，后续卷未规划。","（全书收尾）：暂未确定。",
                "（全书收尾待定）","：并非全书结局。","（本卷终章）")) {
            cmd.getStoryContextEntity().setChapterGoal(prefix+tail);
            String plan = planner.buildPlanPrompt(cmd,context(600),List.of(),31,3);
            assertTrue(plan.contains("还可写 570 章"));
            assertFalse(plan.contains("已到大纲参考终点"), plan);
            assertFalse(plan.contains("【作者收官原文"), plan);
        }
        for (String tail : List.of("：回到家乡，全书收尾。","（全书收尾）：回乡，学徒去向待定。","：全书完。")) {
            assertTrue(MiniArcFinalePlan.forPlanning(prefix+tail,600,31,null,"").guidance()
                    .contains("已到大纲参考终点"),tail);
        }
    }

    @Test void tightBudgetKeepsTheLastWholeArcOrDropsTheCostQuestion() {
        var budget = new PromptBudgetProperties();
        ReflectionTestUtils.setField(planner,"promptBudgetProperties",budget);
        var history = java.util.stream.IntStream.rangeClosed(1,15).mapToObj(i ->
                ChapterSummaryEntity.builder().chapterNo(i).title("卷宗"+i).validChars(1000+i)
                        .arcReview(ArcReview.builder().startChapter(i).result("交接完毕").build()).build()).toList();
        cmd.getStoryContextEntity().setChapterGoal(null);
        var ctx = context(16);
        String full = planner.buildPlanPrompt(cmd,ctx,history,16,1);
        String recent = MiniArcPlannerService.recentReviewBlock(history,16,900);
        assertTrue(full.contains(recent));
        // 空风格块仍计入准入预算，最终显示时才省去。
        int without = full.length() + "\n\n类型：。格调：。语气：。".length() - recent.length() - 2;
        budget.setPlanPrefixChars(without+60);
        String one = planner.buildPlanPrompt(cmd,ctx,history,16,1);
        assertTrue(one.contains("第15章（共 1015 有效字，卷宗15）"),one);
        assertFalse(one.contains("卷宗14"));
        assertTrue(one.contains("花了多少篇幅"));
        assertTrue(one.length() <= without+60);
        budget.setPlanPrefixChars(without);
        String none = planner.buildPlanPrompt(cmd,ctx,history,16,1);
        assertFalse(none.contains("近期各幕篇幅"),none);
        assertFalse(none.contains("花了多少篇幅"));
        assertFalse(none.contains("已用篇幅"));
        assertTrue(none.contains("人物的处境有了什么不同"));
        assertTrue(none.contains("交接完毕") && none.contains("本章到达全书上限"));
        assertTrue(none.length() <= without);
    }

    @Test void capWorksWithoutAnOutlineAndOversizedOptionalEndingNeverBlocksPlanning() {
        cmd.getStoryContextEntity().setChapterGoal(null);
        assertTrue(planner.buildPlanPrompt(cmd,context(300),List.of(),300,1).contains("本章到达全书上限"));
        assertFalse(planner.buildPlanPrompt(cmd,context(null),List.of(),300,1).contains("到达全书上限"));
        assertTrue(planner.buildPlanPrompt(cmd,context(300),List.of(),298,1).contains("接近全书上限"));
        var budget = new PromptBudgetProperties();
        budget.setPlanPrefixChars(3000);
        ReflectionTestUtils.setField(planner,"promptBudgetProperties",budget);
        cmd.getStoryContextEntity().setChapterGoal(GOAL.replace("交棒学徒","交棒学徒".repeat(1200)));
        String prompt = planner.buildPlanPrompt(cmd,context(300),List.of(),264,1);
        assertTrue(prompt.length()<=3000);
        assertFalse(prompt.contains("【作者收官原文"));
    }

    private static ChapterContentEntity chapter(int n, String text) {
        return ChapterContentEntity.builder().chapterNo(n).title("章"+n).content(text).build();
    }

    private static ChapterSummaryEntity summary(ChapterContentEntity chapter, ArcReview review) {
        return ChapterSummaryEntity.builder().chapterNo(chapter.getChapterNo()).title(chapter.getTitle())
                .manuscriptHash(ChapterManuscript.of(chapter).hash()).arcReview(review).build();
    }

    private static String reply(String quote) {
        String row = "{\"dimension\":\"%s\",\"met\":true,\"chapterNo\":1,\"evidence\":\""+quote+"\"}";
        return "{\"overall\":true,\"dimensions\":[" + String.join(",",List.of("FINALE_COMMITMENTS",
                "FORESHADOW","CHARACTER_FATE","WORLD_STATE").stream().map(row::formatted).toList()) + "]}";
    }

    @Test void miniArcAuditRequiresAnUncutLiteralQuoteInTheCitedExcerpt() throws Exception {
        var gateway = mock(LlmGateway.class);
        var service = new FinaleReviewService(gateway);
        String sentence = "图纸已经公开。所有工匠都拿到了图纸。";
        String text = sentence + "后来……交棒。" + "甲".repeat(81);
        var last = ChapterSummaryEntity.builder().chapterNo(2).build();
        for (String quote : List.of("所有工匠都拿到了图纸……图纸已经公开","图纸已经公开……所有工匠",
                "图纸已经公开所有工匠","甲".repeat(80)+"乙","甲".repeat(81),"……","交接完毕")) {
            when(gateway.complete(any(),any())).thenReturn(reply(quote));
            assertNull(service.reviewMiniArc(null,GOAL,"",List.of(last),Map.of(2,"交接完毕"),Map.of(1,text),null),quote);
        }
        for (String quote : List.of(sentence,"后来……交棒","甲".repeat(80))) {
            when(gateway.complete(any(),any())).thenReturn(reply(quote));
            assertTrue(service.reviewMiniArc(null,GOAL,"",List.of(last),Map.of(2,"交接完毕"),Map.of(1,text),null)
                    .isOverallPass(),quote);
        }
        when(gateway.complete(any(),any())).thenReturn(reply("所有工匠……图纸已经公开"));
        assertNull(service.reviewMiniArc(null,GOAL,"",List.of(ChapterSummaryEntity.builder().chapterNo(1).build()),
                Map.of(1,text),null));
    }

    private static ChapterSummaryEntity progress(ChapterContentEntity chapter,String ref,String outcome) {
        return summary(chapter,ArcReview.builder().startChapter(chapter.getChapterNo()).progress(List.of(
                ArcProgress.builder().chapterNo(chapter.getChapterNo()).paragraphStart(1).paragraphEnd(1)
                        .outlineRef(ref).outcome(outcome).build())).build());
    }

    @Test void sharedOutlineKeepsDistinctConsequencesButOtherSubjectsGetFirstChoice() {
        String ref = "公开图纸，交棒学徒";
        var a = chapter(1,"图纸已经公开。");
        var b = chapter(2,"学徒接手。");
        var c = chapter(3,"再次提到学徒接手。");
        var d = chapter(4,"试制失败。");
        var e = chapter(5,"回乡团聚。");
        var f = chapter(6,"接手店铺。");
        var chapters = List.of(a,b,c,d,e,f);
        var history = List.of(progress(a,ref,"公开图纸"),progress(b,ref,"交棒学徒"),progress(c,ref,"交棒学徒"),
                progress(d,"试制失败","试制失败"),progress(e,"回乡团聚","回乡团聚"),progress(f,"接手店铺","接手店铺"));
        var few = MiniArcFinaleEvidence.earlier(null,null,history,chapters,4,GOAL).orElseThrow();
        assertEquals(Map.of(1,a.getContent(),3,c.getContent()),few);
        var full = MiniArcFinaleEvidence.earlier(null,null,history,chapters,7,GOAL).orElseThrow();
        assertEquals(java.util.Set.of(3,4,5,6),full.keySet());
    }

    @Test void firstAndRetryReadTheSameCommittedSourcesAndRejectStaleHistory() throws Exception {
        var worker = new ChapterWorker();
        var repo = mock(IStoryRepository.class);
        var gateway = mock(LlmGateway.class);
        ReflectionTestUtils.setField(worker,"storyRepository",repo);
        ReflectionTestUtils.setField(worker,"finaleReviewService",new FinaleReviewService(gateway));
        var ctx = context(2);
        var dir = Path.of("sample");
        ctx.setStoryDir(dir);
        var first = chapter(1,"未展示的旧句。\n"+"前情过渡。\n".repeat(300)+"他把图纸交给了所有工匠。\n"+"时光流逝。\n".repeat(300));
        var last = chapter(2,"他回到了家乡。");
        var history = List.of(summary(first, ArcReview.builder().startChapter(1).stageGoalUpdates(List.of(
                StageGoalUpdate.builder().chapterNo(1).goal("公开图纸").status("COMPLETED")
                        .evidence("他把图纸交给了所有工匠").build())).build()),
                summary(last,ArcReview.builder().startChapter(2).result("回乡").build()));
        when(repo.readChapter(dir,1)).thenReturn(first);
        when(repo.readChapter(dir,2)).thenReturn(last);
        when(gateway.complete(any(),any())).thenReturn(reply("交给了所有工匠"),reply("交给了所有工匠"),reply("未展示的旧句"));
        var story = cmd.getStoryContextEntity();
        assertTrue(worker.reviewMiniArcFinale(null,story,ctx,history,List.of(first,last)).isOverallPass());
        String prompt = ctx.getUsedPromptMap().get("finale-audit:user");
        assertTrue(prompt.contains("他把图纸交给了所有工匠。"));
        assertTrue(prompt.contains("他回到了家乡。"));
        assertFalse(prompt.contains("未展示的旧句"));
        assertTrue(worker.reviewMiniArcFinale(null,story,ctx,history,List.of(last)).isOverallPass());
        assertEquals(prompt,ctx.getUsedPromptMap().get("finale-audit:user"));
        assertNull(worker.reviewMiniArcFinale(null,story,ctx,history,List.of(last)));
        when(repo.readChapter(dir,1)).thenReturn(chapter(1,"已改稿"),null);
        assertNull(worker.reviewMiniArcFinale(null,story,ctx,history,List.of(first,last)));
        assertNull(worker.reviewMiniArcFinale(null,story,ctx,history,List.of(last)));
        verify(gateway,times(3)).complete(any(),any());
    }

    @Test void multipleConsequencesInOneChapterStayInOneContinuousExcerpt() {
        String text = "前文。\n".repeat(300) + "图纸公开。\n" + "经过了许多天。\n".repeat(95)
                + "工坊复工。\n" + "后文。\n".repeat(300);
        var chapter = chapter(1,text);
        var history = List.of(summary(chapter, ArcReview.builder().startChapter(1).stageGoalUpdates(List.of(
                StageGoalUpdate.builder().chapterNo(1).goal("公开图纸").evidence("图纸公开").build(),
                StageGoalUpdate.builder().chapterNo(1).goal("承担后果").evidence("工坊复工").build())).build()));
        String excerpt = MiniArcFinaleEvidence.earlier(null,null,history,List.of(chapter),2,GOAL).orElseThrow().get(1);
        assertTrue(excerpt.contains("图纸公开") && excerpt.contains("工坊复工"));
        assertTrue(excerpt.length() <= 1200 && text.contains(excerpt));
    }

    @Test void progressUsesActualEndChapterAndDoesNotExposeUnverifiedOrFutureText() {
        var a = chapter(1,"准备材料。");
        var b = chapter(2,"工坊公开了图纸。");
        var c = chapter(3,"未来。");
        var history = List.of(summary(a,null),summary(b,ArcReview.builder().startChapter(1)
                .progress(List.of(ArcProgress.builder().chapterNo(1).endChapterNo(2).paragraphEnd(1)
                        .outlineRef("公开图纸").outcome("交出图纸").build())).build()),summary(c,null));
        assertEquals(Map.of(2,b.getContent()),MiniArcFinaleEvidence.earlier(null,null,history,List.of(a,b,c),3,GOAL).orElseThrow());
        history.get(1).setManuscriptHash(null);
        assertTrue(MiniArcFinaleEvidence.earlier(null,null,history,List.of(a,b,c),3,GOAL).orElseThrow().isEmpty());
    }
}
