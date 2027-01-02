package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcFactChange;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcProgress;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcReview;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.BibleFact;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterDecisionProfile;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterDepthSettings;
import cn.novel.yonren.domain.novel.service.armory.character.CharacterContextAssembler;
import cn.novel.yonren.domain.novel.service.armory.character.CharacterDecisionProfileService;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmInvokeService;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import cn.novel.yonren.domain.novel.service.armory.prompt.PromptBuilder;
import cn.novel.yonren.domain.novel.service.armory.prompt.PromptRuleFileLoader;
import cn.novel.yonren.domain.novel.service.armory.prompt.reference.DynamicReferenceService;
import cn.novel.yonren.domain.novel.service.armory.prompt.reference.ReferenceUsagePolicy;
import cn.novel.yonren.domain.novel.service.armory.prompt.strategy.GenreMaterialStrategy;
import cn.novel.yonren.domain.novel.service.armory.prompt.strategy.HardConstraintStrategy;
import cn.novel.yonren.types.enums.ModelScene;
import cn.novel.yonren.domain.novel.service.armory.node.GenerateMiniArcNode;
import cn.novel.yonren.domain.novel.service.armory.node.GenerateChapterContentNode;
import cn.novel.yonren.domain.novel.service.armory.node.PersistChapterPlanNode;
import cn.novel.yonren.domain.novel.service.armory.worker.ChapterWorker;
import cn.novel.yonren.domain.novel.service.job.GenerationJob;
import cn.novel.yonren.domain.novel.config.PromptBudgetProperties;
import cn.novel.yonren.types.exception.AppException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.times;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 规划、选材、正文材料装配契约：捕获真实最终 system/user，验证取舍与前提修正。 */
class MiniArcAssemblyTest {

    private static final String WORLD_TAIL_RULE = "世界铁律：月蚀之夜炉火绝不能熄灭，违者全城失忆。";
    private static final String FUTURE_SECRET = "沈清欢的真实身份是失踪的北境皇子，结局登基称帝。";
    private static final String IRRELEVANT_CAST = "无关路人丁：住在另一座城的开染坊老头，与主线无关从不登场。";
    private static final String OUTLINE_SENTENCE = "把旧绸缎铺盘出去换成现钱周转";

    private MiniArcPlannerService newPlanner(LlmGateway gateway, StoryMemoryService memory) {
        PromptRuleFileLoader fileLoader = mock(PromptRuleFileLoader.class);
        when(fileLoader.load(anyString())).thenReturn("SENTINEL_STATIC_OLD_RULE");
        ReferenceUsagePolicy usagePolicy = mock(ReferenceUsagePolicy.class);
        when(usagePolicy.allowsRule(anyString(), any(), any())).thenReturn(true);
        when(usagePolicy.allowsFixed(anyString(), any(), any())).thenReturn(true);
        PromptBuilder promptBuilder = new PromptBuilder(List.of(
                new HardConstraintStrategy(fileLoader), new GenreMaterialStrategy(fileLoader, usagePolicy)));
        LlmInvokeService invoke = new LlmInvokeService(promptBuilder, gateway, mock(DynamicReferenceService.class));
        var planner = new MiniArcPlannerService();
        ReflectionTestUtils.setField(planner, "llmInvokeService", invoke);
        ReflectionTestUtils.setField(planner, "storyMemoryService", memory);
        return planner;
    }

    @Test
    void writerGetsTailWorldRuleFilteredOriginalsAndOnlyFinalCorrectedConception() throws Exception {
        StoryContextEntity story = StoryContextEntity.builder()
                .theme("都市").style("现实克制").tone("平实").perspective("第三人称有限")
                .protagonist("沈清欢，绸缎铺学徒，家中欠债。")
                .characterProfiles("沈清欢：十七岁学徒，谨慎。" + "\n" + IRRELEVANT_CAST + "\n沈清欢番外：" + FUTURE_SECRET)
                .worldSetting("本地商号林立，现银紧缺。" + "商路规矩繁杂，各码头的牙行抽成各不相同，记账须留底单。".repeat(30)
                        + "\n" + WORLD_TAIL_RULE)
                .outline("后续大纲结局暗号，不在正文提前泄露。")
                .chapterGoal("1-20章（2002年）：" + OUTLINE_SENTENCE + "，同时维持家中开销。")
                .chapterCount(4).build();
        StoryVO storyVO = new StoryVO();
        StoryVO.Defaults defaults = new StoryVO.Defaults();
        defaults.setTotalCount(2000L);
        storyVO.setDefaults(defaults);
        var command = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(storyVO).build();
        Path dir = Path.of("fixture-assembly");
        String ch1Text = "林掌柜把烟盒推过来：“留十块钱的货，最迟下周五回话。”\n阿青没有掏定金，只把条件记在账页背面。";

        LlmGateway gateway = mock(LlmGateway.class);
        List<LlmCall> captured = new ArrayList<>();
        when(gateway.complete(any(), any(LlmCall.class))).thenAnswer(inv -> {
            LlmCall call = inv.getArgument(1);
            captured.add(call);
            String label = String.valueOf(call.getLabel());
            if (label.startsWith("mini-arc-bible-filter")) {
                var units = MiniArcPlannerService.bibleUnits(story);
                List<String> visible = new ArrayList<>();
                for (var u : units) {
                    if ("WORLD".equals(u.kind()) || "PROTAGONIST".equals(u.kind())) {
                        visible.add(u.id());
                    } else if (u.text().startsWith("沈清欢：十七岁学徒")) {
                        visible.add(u.id());
                    }
                }
                String idsJson = visible.stream().map(id -> "\"" + id + "\"").collect(Collectors.joining(","));
                return "{\"visibleIds\":[" + idsJson + "]}";
            }
            if (label.startsWith("mini-arc-plan")) {
                return "{\"when\":\"紧接上章次日上午，约两三天\",\"conception\":\"阿青误以为上回已经谈妥定金，准备直接付定金拿全部货。\",\"queries\":[\"留十块钱的货 回话\"],\"outlineRef\":\"盘铺周转\"}";
            }
            if (label.startsWith("mini-arc-select")) {
                // 旧返回即使带修订字段也不生效：只按编号选择，构想与时间保持排戏原意
                return "{\"ids\":[\"C1\"],\"revisedConception\":\"阿青去核对留货原话与下周五回话期限，尚未付定金。\",\"revisedWhen\":\"当天\"}";
            }
            return "{}";
        });

        IStoryRepository repo = mock(IStoryRepository.class);
        when(repo.readChapter(dir, 1)).thenReturn(ChapterContentEntity.builder().chapterNo(1)
                .title("留货").content(ch1Text).build());
        StoryMemoryService memory = mock(StoryMemoryService.class);
        when(memory.isDisabled()).thenReturn(false);

        // 早期重要决定进展（归属同一大纲方向）——不应被后续日常幕抹掉
        ChapterSummaryEntity early = ChapterSummaryEntity.builder().chapterNo(1)
                .summary("林叔答应留货，定下回话期限")
                .contentLength(1200)
                .arcReview(ArcReview.builder().startChapter(1).brief("林叔留货，阿青未付定金，约下周五回话。")
                        .progress(List.of(ArcProgress.builder().outlineRef("盘铺周转与留货")
                                .outcome("拒绝了当场付定金，改为先留十块钱的货").chapterNo(1)
                                .paragraphStart(1).paragraphEnd(1).evidence("留十块钱的货，最迟下周五回话").build()))
                        .build()).build();

        MiniArcPlannerService planner = newPlanner(gateway, memory);
        var ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyDir(dir).storyContextEntity(story).creativeNotes("文风克制，不喊口号").build();
        ctx.setUsedPromptMap(new java.util.HashMap<>());
        List<ChapterSummaryEntity> history = List.of(early);

        var bible = planner.prepareAuthorBible(command, ctx, history, 2, ctx.getUsedPromptMap());
        String planPrompt = planner.buildPlanPrompt(command, ctx, history, 2, 4);
        assertFalse(planPrompt.contains("\"outlineRef\""));
        assertTrue(planPrompt.contains(OUTLINE_SENTENCE), "排戏必须看到作者大纲原文短句");
        assertTrue(planPrompt.contains("大纲跨度和已用篇幅"));
        assertTrue(planPrompt.contains("本幕参考篇幅约 6000 字"));
        assertTrue(planPrompt.contains("拒绝了当场付定金，改为先留十块钱的货"), "早期重要结果进入排戏");
        var idea = planner.planArc(command, ctx, planPrompt, 2, null);
        var selection = planner.selectMaterials(command, ctx, history, null, idea, 2, List.of(), bible);
        // selectMaterials 的 lookup 参数传 null 时不检索原稿；这里用真实 lookup 再跑一遍以验证选材证据
        var lookup = HistoryManuscriptLookupService.load(repo, dir, 2, null);
        selection = planner.selectMaterials(command, ctx, history, lookup, idea, 2, List.of(), bible);
        String writerPrompt = planner.buildWriterPrompt(command, ctx, history, 2, 4, bible, selection, idea, "阿青把条件记在账页背面。");

        // 真实经 LlmInvokeService 发送写手调用，捕获最终 system/user 与 jsonMode
        PromptRuleFileLoader loader2 = mock(PromptRuleFileLoader.class);
        when(loader2.load(anyString())).thenReturn("SENTINEL_STATIC_OLD_RULE");
        PromptBuilder pb2 = new PromptBuilder(List.of(new HardConstraintStrategy(loader2),
                new GenreMaterialStrategy(loader2, mock(ReferenceUsagePolicy.class))));
        LlmInvokeService realInvoke = new LlmInvokeService(pb2, gateway, mock(DynamicReferenceService.class));
        var writeCtx = cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext.builder()
                .theme(story.getTheme()).style(story.getStyle()).chapterNo(2)
                .directWriterMode(true).miniArcMode(true).skipDynamicReferences(true).build();
        realInvoke.invokeWritingWithScene(storyVO, writeCtx,
                new cn.novel.yonren.domain.novel.model.valobj.prompt.ChapterWritingPrompt(writerPrompt, ""),
                new java.util.HashMap<>(), ModelScene.CHAPTER_CONTENT, "mini-arc-write-第2章", null);

        ArgumentCaptor<LlmCall> callCaptor = ArgumentCaptor.forClass(LlmCall.class);
        verify(gateway, org.mockito.Mockito.atLeastOnce()).complete(any(), callCaptor.capture());
        LlmCall writerCall = callCaptor.getAllValues().stream()
                .filter(c -> c.getScene() == ModelScene.CHAPTER_CONTENT).findFirst().orElseThrow();
        String writerFull = String.valueOf(writerCall.getSystemPrompt()) + "\n" + writerCall.getUserPrompt();
        assertTrue(writerPrompt.contains(WORLD_TAIL_RULE), "世界观尾部必要规则不能被层层截前缀挤掉");
        assertTrue(writerFull.contains(WORLD_TAIL_RULE));
        assertFalse(writerFull.contains("真实身份是失踪的北境皇子"), "未来身份揭晓不能进入正文");
        assertFalse(writerFull.contains("无关路人丁"), "无关人物档案不进正文");
        assertFalse(writerFull.contains("后续大纲结局暗号"), "未来大纲概述不进正文");
        assertFalse(writerFull.contains(OUTLINE_SENTENCE), "作者大纲原文不直接进正文，只进排戏");
        assertTrue(writerFull.contains("阿青误以为上回已经谈妥定金，准备直接付定金拿全部货"),
                "原始构想直达写手，选材不再有改写权限");
        assertTrue(writerFull.contains("紧接上章次日上午"), "排戏时间意图直达写手");
        assertFalse(writerFull.contains("阿青去核对留货原话与下周五回话期限，尚未付定金"),
                "旧选材返回里的修订字段不得生效");
        assertFalse(writerFull.contains("当天"), "旧选材返回里的修订时间不得生效");
        assertFalse(writerFull.contains("SENTINEL_STATIC_OLD_RULE"), "旧静态 plan/genre 规则不应二次注入");
        assertFalse(writerFull.contains("estimatedSpan") || writerFull.contains("resistance"), "正文不收旧计划字段");
        assertFalse(Boolean.TRUE.equals(writerCall.getJsonMode()), "整幕正文应以纯文本返回");

        // 选材返回空选时不补满
        LlmGateway emptyGateway = mock(LlmGateway.class);
        when(emptyGateway.complete(any(), any(LlmCall.class))).thenReturn("{\"ids\":[]}");
        MiniArcPlannerService emptyPlanner = newPlanner(emptyGateway, memory);
        var emptySel = emptyPlanner.selectMaterials(command, ctx, history, lookup, idea, 2, List.of(), bible);
        assertTrue(emptySel.selectedPassages().isEmpty());
        assertTrue(emptySel.selectedFacts().isEmpty());
        String emptyWriter = emptyPlanner.buildWriterPrompt(command, ctx, history, 2, 4, bible, emptySel, idea, "");
        assertFalse(emptyWriter.contains("【此前正文原文"), "命中为空时不自动补满原文");
    }

    @Test
    void onlyContinuationWeighsSceneValueAgainstPriorCostAndOutcome() {
        var planner = new MiniArcPlannerService();
        var story = StoryContextEntity.builder().chapterGoal("1-20章：开店；接手经营；搬家。").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().build();
        String opening = planner.buildPlanPrompt(cmd, ctx, List.of(), 1, 3);
        assertTrue(opening.contains("翻看大纲和已经写过的故事"));
        assertFalse(opening.contains("前几幕花了多少篇幅"));

        var first = ChapterSummaryEntity.builder().chapterNo(1).title("对账")
                .validChars(1200).contentLength(1500).build();
        var last = ChapterSummaryEntity.builder().chapterNo(2).title("交账")
                .validChars(1600).contentLength(1900)
                .arcReview(ArcReview.builder().startChapter(1).result("父亲把小账交给了孩子").build()).build();
        String next = planner.buildPlanPrompt(cmd, ctx, List.of(first, last), 3, 3);
        assertTrue(next.contains("第1-2章（共 2800 有效字，对账／交账）"), next);
        assertTrue(next.contains("父亲把小账交给了孩子"));
        assertTrue(next.contains("人物的处境有了什么不同"));
        assertTrue(next.contains("若把眼前的事一句带过，读者会错过什么"));
        assertEquals(opening.substring(opening.lastIndexOf("只输出 JSON")), next.substring(next.lastIndexOf("只输出 JSON")));
    }

    @Test
    void planGroupsDirectionWithoutReducingTheSourceUsedForHistoryOrCast() {
        String future = "盐商贺舟抵港，暗中买下整支船队并改换旗号。";
        String outline = "卷首要求保留家书。\n1-40章（2000年）：试航，遇风立即返航。；"
                + "41-70章（2001年｜外海）：" + future + "；71-90章（2002年）：回港。；"
                + "91-120章（2003年）：交船，全书收尾。";
        var story = StoryContextEntity.builder().chapterGoal(outline).theme("航海").style("克制").tone("克制")
                .perspective("船长视角，不得写对岸内心").worldSetting("风暴期间封港。")
                .protagonist("林风，船长。").characterProfiles("贺舟：外港盐商，怕水。").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().maxChapterCount(120)
                .usedPromptMap(new java.util.HashMap<>()).build();
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(9).timePoint("2000年春")
                .timePointEvidence("2000年春").timePointScope("PENDING")
                .arcReview(ArcReview.builder().startChapter(9).result("船队刚到码头").build()).build());
        String source = MiniArcPlannerService.outlineWindowText(story, history, 10);
        assertTrue(source.contains(future));
        String plan = new MiniArcPlannerService().buildPlanPrompt(cmd, ctx, history, 10, 3);
        assertTrue(plan.contains("卷首要求保留家书。") && plan.contains("试航，遇风立即返航。"), plan);
        assertEquals(plan.indexOf("试航，遇风立即返航。"), plan.lastIndexOf("试航，遇风立即返航。"));
        assertShownOnce(plan, "41-70章（2001年｜外海）：" + future);
        assertTrue(plan.contains("外港盐商，怕水"), plan);
        assertTrue(plan.contains("船长视角，不得写对岸内心") && plan.contains("风暴期间封港。"), plan);
        assertEquals(plan.indexOf("克制"), plan.lastIndexOf("克制"));
        assertTrue(plan.contains("克制") && plan.contains("船队刚到码头"));
        int from = plan.indexOf("当前故事进度");
        String direction = plan.substring(from, plan.indexOf("\n\n", from));
        assertTrue(direction.contains("当前对照段参考余量") && direction.contains("【相关大纲原文】")
                && direction.contains("2000年春") && direction.contains("【主角原文】"), direction);
        assertTrue(ctx.getUsedPromptMap().get("mini-arc-plan-第10章:blocks-chars")
                .contains("排戏方向=" + direction.length() + " "));
    }

    @Test
    void previewStaysWholeAtBoundariesOrWithoutReliableAlignment() {
        String future = "联络南岸，抵港前须先点灯。";
        String goal = "1-40章（2000年）：试航。；41-80章（2001年）：" + future;
        var story = StoryContextEntity.builder().chapterGoal(goal).build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().maxChapterCount(80).build();
        var planner = new MiniArcPlannerService();
        var dated = ChapterSummaryEntity.builder().chapterNo(8).timePoint("2000年春")
                .timePointEvidence("2000年春").timePointScope("PENDING").build();
        assertShownOnce(planner.buildPlanPrompt(cmd, ctx, List.of(dated), 9, 3), future);
        assertTrue(planner.buildPlanPrompt(cmd, ctx, List.of(), 1, 3).contains(future));
        assertTrue(planner.buildPlanPrompt(cmd, ctx, List.of(ChapterSummaryEntity.builder()
                .chapterNo(8).title("风平").build()), 9, 3).contains(future));
        assertTrue(planner.buildPlanPrompt(cmd, ctx, List.of(dated), 35, 3).contains(future));
        assertTrue(planner.buildPlanPrompt(cmd, ctx, List.of(dated), 41, 3).contains(future));
        ctx.setMaxChapterCount(10);
        assertTrue(planner.buildPlanPrompt(cmd, ctx, List.of(dated), 9, 3).contains(future));
        ctx.setMaxChapterCount(80);
        story.setChapterGoal(goal + "全书收尾。");
        assertTrue(planner.buildPlanPrompt(cmd, ctx, List.of(dated), 9, 3).contains(future));
        story.setChapterGoal(goal + "\n全卷要求：潮汐不可逆转。");
        assertTrue(planner.buildPlanPrompt(cmd, ctx, List.of(dated), 9, 3).contains("潮汐不可逆转"));
        story.setChapterGoal("无章带，雾起时不得离港。");
        assertTrue(planner.buildPlanPrompt(cmd, ctx, List.of(dated), 9, 3).contains("无章带，雾起时不得离港。"));
    }

    @Test
    void alignedWindowKeepsSeparateStageLabelsAndInlineAuthorRules() {
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(9).timePoint("2000年春")
                .timePointEvidence("2000年春").timePointScope("PENDING").build());
        var ctx = DefaultArmoryFactory.DynamicContext.builder().maxChapterCount(120).build();
        for (String next : List.of("41-70章2001年（外海禁航期）：接船。",
                "41-70章（2001年｜外海）：接船。全卷要求：严禁使用无线电。")) {
            String goal = "1-40章（2000年）：试航。；" + next + "；71-90章（2002年）：回港。；91-120章（2003年）：交船，全书收尾。";
            var cmd = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder().chapterGoal(goal).build()).build();
            assertShownOnce(new MiniArcPlannerService().buildPlanPrompt(cmd, ctx, history, 10, 3), next);
        }
    }

    private static final String REFUND = "港务处已退还全部押金。";
    private static final String REFUND_SOURCE = "【第8章幕末结果，核对旧约定是否已办结】\n" + REFUND;

    private static String portPlan(int firstModern, int budget, String firstTitle, String nextEvent, boolean inProgress) {
        var history = new ArrayList<ChapterSummaryEntity>();
        for (int i = 1; i <= 9; i++) {
            var ch = ChapterSummaryEntity.builder().chapterNo(i).title(i == 1 ? firstTitle : "泊位" + i).validChars(1300);
            if (i == 9) ch.timePoint("2000年春").timePointEvidence("2000年春").timePointScope("PENDING");
            if (i < firstModern) {
                if (i % 2 == 1) ch.arcStart(ChapterSummaryEntity.ArcStart.builder().goal("目标" + i).build());
            } else {
                var review = ArcReview.builder().startChapter(i).result(i == 8 ? REFUND : "试航第" + i + "日。");
                if (i == 8) {
                    ch.factChanges(List.of(new ArcFactChange("港务处退还押金约定", "AGREEMENT", REFUND, "END",
                            REFUND, 8, "2-1", null, 1, 1)));
                    if (inProgress) review.progress(List.of(ArcProgress.builder().chapterNo(i).outcome(REFUND).build()));
                }
                ch.arcReview(review.build());
            }
            history.add(ch.build());
        }
        String goal = "1-40章（2000年）：试航。；41-70章（2001年｜外海禁航期）：" + nextEvent
                + "；71-90章（2002年）：回港。；91-120章（2003年）：交船，全书收尾。";
        var story = StoryContextEntity.builder().chapterGoal(goal).theme("远航").style("克制").tone("克制").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().maxChapterCount(120).build();
        var props = new PromptBudgetProperties();
        props.setPlanPrefixChars(budget);
        var planner = new MiniArcPlannerService();
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", props);
        String prompt = planner.buildPlanPrompt(cmd, ctx, history, 10, 3);
        assertTrue(prompt.length() <= budget, prompt);
        return prompt;
    }

    @Test
    void agreementNeedsHistoricalEvidenceEvenIfTitleOrOutlineMatches() {
        String title = portPlan(1, 1900, REFUND, "接船。", false);
        assertShownOnce(title, REFUND);
        assertTrue(title.contains(REFUND_SOURCE), title);
        String future = portPlan(1, 1900, "泊位1", REFUND, false);
        assertTrue(future.contains("外海禁航期）：" + REFUND), future);
        assertShownOnce(future, REFUND_SOURCE);
        String progress = portPlan(1, 1900, "泊位1", "接船。", true);
        assertShownOnce(progress, REFUND);
        assertTrue(progress.contains("实际结果：" + REFUND), progress);
    }

    @Test
    void mixedLegacyBudgetKeepsOriginalAdmissionAndDisplaysRealBoundaries() {
        // 第109项逐字符扫描的两处反向变化。分幕校正不得占用已分给旧约后续的空间，也不补选。
        String tight = portPlan(8, 935, "泊位1", "接船。", false);
        assertFalse(tight.contains(REFUND_SOURCE), tight);
        String wider = portPlan(8, 975, "泊位1", "接船。", false);
        assertShownOnce(wider, REFUND_SOURCE);
        assertTrue(wider.contains("第7章（共 1300 有效字，泊位7）"), wider);
        assertFalse(wider.contains("第4-7章"), wider);
    }

    @Test
    void oldOnlyKeepsOriginalNoLengthFallbackAndCorrectsDisplayWhenThereIsRoom() {
        String tight = portPlan(10, 850, "泊位1", "接船。", false);
        assertFalse(tight.contains("近期各幕篇幅") || tight.contains("前几幕花了多少篇幅"), tight);
        String ample = portPlan(10, 1900, "泊位1", "接船。", false);
        assertTrue(ample.contains("第5-6章") && ample.contains("第7-8章") && ample.contains("第9章"), ample);
        assertFalse(ample.contains("第1-9章"), ample);
    }

    @Test
    void onlyEqualStyleAndToneFoldAndAuthorLineBreaksStayIntact() {
        var story = StoryContextEntity.builder().style("克制").tone("克制。\n雨夜禁止用旁白。")
                .perspective("第一人称").worldSetting("没有魔法。\n例外仅限梦境。").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().build();
        String plan = new MiniArcPlannerService().buildPlanPrompt(cmd, ctx, List.of(), 1, 3);
        assertTrue(plan.contains("格调：克制\n语气：克制。\n雨夜禁止用旁白。"), plan);
        assertTrue(plan.contains("视角：第一人称") && plan.contains("例外仅限梦境。"));
        assertFalse(plan.contains("类型："));
        assertFalse(plan.contains("当前对照段参考余量"));
    }

    @Test
    void planShowsOnlyThreeWholeArcsButKeepsEarlierProgressAndReportsSentLength() {
        var first = ChapterSummaryEntity.builder().chapterNo(1).title("早期章名").validChars(600)
                .arcReview(ArcReview.builder().startChapter(1).progress(List.of(ArcProgress.builder()
                        .chapterNo(1).outcome("渡口已移至东岸").build())).build()).build();
        var second = ChapterSummaryEntity.builder().chapterNo(2).title("来信").validChars(1200)
                .arcReview(ArcReview.builder().startChapter(2).build()).build();
        var thirdStart = ChapterSummaryEntity.builder().chapterNo(3).title("出发").validChars(800).build();
        var thirdEnd = ChapterSummaryEntity.builder().chapterNo(4).title("过河").validChars(900)
                .arcReview(ArcReview.builder().startChapter(3).build()).build();
        var last = ChapterSummaryEntity.builder().chapterNo(5).title("靠岸").validChars(700)
                .arcReview(ArcReview.builder().startChapter(5).result("货已送到").build()).build();
        var history = List.of(last, first, thirdEnd, second, thirdStart);
        String expected = """
                【近期各幕篇幅与章名】
                - 第2章（共 1200 有效字，来信）
                - 第3-4章（共 1700 有效字，出发／过河）
                - 第5章（共 700 有效字，靠岸）""";
        assertEquals(expected, MiniArcPlannerService.recentReviewBlock(history, 6, 900));
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder().build()).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().usedPromptMap(new java.util.HashMap<>()).build();
        String plan = new MiniArcPlannerService().buildPlanPrompt(cmd, ctx, history, 6, 3);
        assertTrue(plan.contains(expected), plan);
        assertFalse(plan.contains("早期章名"));
        assertTrue(plan.contains("渡口已移至东岸") && plan.contains("货已送到"));
        assertTrue(ctx.getUsedPromptMap().get("mini-arc-plan-第6章:blocks-chars")
                .contains("近期各幕篇幅与章名=" + expected.length() + " "));
    }

    @Test
    void shorterDisplayDoesNotAdmitAnExtraProgressBlockUnderTheSameBudget() {
        var planner = new MiniArcPlannerService();
        var budget = new PromptBudgetProperties();
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", budget);
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder().build()).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().build();
        String oldTitle = "长篇旧题".repeat(50);
        var history = java.util.stream.IntStream.rangeClosed(1, 4).mapToObj(i ->
                ChapterSummaryEntity.builder().chapterNo(i).title(i == 1 ? oldTitle : "新卷" + i)
                        .arcReview(ArcReview.builder().startChapter(i).result("上幕交接").build()).build()).toList();
        String base = planner.buildPlanPrompt(cmd, ctx, history, 5, 3);
        assertFalse(base.contains(oldTitle));
        history.get(0).getArcReview().setProgress(List.of(ArcProgress.builder().outcome("迁往新港").build()));
        assertTrue(planner.buildPlanPrompt(cmd, ctx, history, 5, 3).contains("迁往新港"));
        // 原预算刚好容纳全部篇幅记录，缩短显示后也不应把原来放不下的进展补进来。
        int beforeMerge = base.length() + "\n\n类型：。格调：。语气：。".length();
        budget.setPlanPrefixChars(beforeMerge + ("- 第1章（篇幅未知，" + oldTitle + "）\n").length());
        assertEquals(base, planner.buildPlanPrompt(cmd, ctx, history, 5, 3));
    }

    @Test
    void legacyArcStartsDefineBoundariesEvenBeforeModernReviews() {
        var history = new ArrayList<ChapterSummaryEntity>();
        for (int chapter = 1; chapter <= 8; chapter++) {
            var item = ChapterSummaryEntity.builder().chapterNo(chapter).validChars(300);
            if (List.of(1, 2, 5, 7).contains(chapter)) {
                item.arcStart(ChapterSummaryEntity.ArcStart.builder().goal("旧幕" + chapter).build());
            }
            history.add(item.build());
        }
        String old = MiniArcPlannerService.recentReviewBlock(history, 9, 900);
        assertFalse(old.contains("旧幕1"), old);
        assertTrue(old.contains("第2-4章（共 900 有效字，目标「旧幕2」）"), old);
        assertTrue(old.contains("第5-6章") && old.contains("第7-8章"), old);
        history.add(ChapterSummaryEntity.builder().chapterNo(9).title("新幕")
                .arcReview(ArcReview.builder().startChapter(9).build()).build());
        String mixed = MiniArcPlannerService.recentReviewBlock(history, 10, 900);
        assertFalse(mixed.contains("旧幕2"), mixed);
        assertTrue(mixed.contains("第5-6章") && mixed.contains("第7-8章") && mixed.contains("第9章"), mixed);
    }

    @Test
    void summariesWithoutArcMarkersKeepOnlyTheLastThreeFallbackGroups() {
        var history = java.util.stream.IntStream.rangeClosed(1, 16).mapToObj(i ->
                ChapterSummaryEntity.builder().chapterNo(i).contentLength(200).build()).toList();
        String recent = MiniArcPlannerService.recentReviewBlock(history, 17, 900);
        assertEquals("""
                【近期各幕篇幅与章名】
                - 第5-8章（正文 800 字符）
                - 第9-12章（正文 800 字符）
                - 第13-16章（正文 800 字符）""", recent);
    }

    @Test
    void oversizedRecentEntryDoesNotPullInAnOlderArc() {
        var history = java.util.stream.IntStream.rangeClosed(1, 4).mapToObj(i ->
                ChapterSummaryEntity.builder().chapterNo(i).title(i == 2 ? "题".repeat(100) : "卷" + i)
                        .arcReview(ArcReview.builder().startChapter(i).build()).build()).toList();
        String recent = MiniArcPlannerService.recentReviewBlock(history, 5, 80);
        assertEquals("【近期各幕篇幅与章名】\n- 第3章（篇幅未知，卷3）\n- 第4章（篇幅未知，卷4）", recent);
    }

    @Test
    void recentLengthFallsBackForWholeArcWithoutMixingCountsOrInventingMissingWords() {
        var old = ChapterSummaryEntity.builder().chapterNo(1).title("旧店").contentLength(1000).build();
        var modern = ChapterSummaryEntity.builder().chapterNo(2).title("新铺")
                .validChars(800).contentLength(1100).build();
        var validOnly = ChapterSummaryEntity.builder().chapterNo(3).title("接手").validChars(900)
                .arcReview(ArcReview.builder().startChapter(3).build()).build();
        var future = ChapterSummaryEntity.builder().chapterNo(4).title("未来").validChars(9999).build();
        String mixed = MiniArcPlannerService.recentReviewBlock(List.of(future, modern, old, validOnly), 4, 900);
        assertTrue(mixed.contains("第1-2章（正文 2100 字符，旧店／新铺）"), mixed);
        assertTrue(mixed.contains("第3章（共 900 有效字，接手）"), mixed);
        assertFalse(mixed.contains("未来"));
        assertTrue(MiniArcPlannerService.recentReviewBlock(List.of(old), 2, 900).contains("正文 1000 字符"));
        assertTrue(MiniArcPlannerService.recentReviewBlock(List.of(modern), 3, 900).contains("篇幅未知，新铺"));
        assertTrue(MiniArcPlannerService.recentReviewBlock(List.of(future), 4, 900).isBlank());
    }

    @Test
    void twoDifferentDecisionsOnSameOutlineCoexistAndIrrelevantHistoryDoesNotInflatePrompts() {
        MiniArcPlannerService planner = new MiniArcPlannerService();
        StoryContextEntity story = StoryContextEntity.builder()
                .theme("架空奇幻").chapterGoal("1-50章：处置雾港铺面归属，站稳脚跟。").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).build();

        List<ChapterSummaryEntity> buildHistory = new ArrayList<>();
        ChapterSummaryEntity arc1 = ChapterSummaryEntity.builder().chapterNo(2).contentLength(3000)
                .arcReview(ArcReview.builder().startChapter(1).brief("雾港初立")
                        .progress(List.of(ArcProgress.builder().outlineRef("处置雾港铺面归属")
                                .outcome("拒绝了灯塔行会的低价强买").chapterNo(2).evidence("不卖，这铺面不卖给灯塔行会").build()))
                        .build()).build();
        ChapterSummaryEntity arc2 = ChapterSummaryEntity.builder().chapterNo(5).contentLength(4000)
                .arcReview(ArcReview.builder().startChapter(3).brief("改为租约")
                        .progress(List.of(ArcProgress.builder().outlineRef("处置雾港铺面归属")
                                .outcome("改为只出租二层仓库并保留铺面所有权").chapterNo(5).evidence("二楼租给你们，铺面还是我的").build()))
                        .build()).build();
        buildHistory.add(arc1);
        buildHistory.add(arc2);

        var ctx = DefaultArmoryFactory.DynamicContext.builder().chapterOffset(2).build();
        String promptFew = planner.buildPlanPrompt(cmd, ctx, new ArrayList<>(buildHistory), 3, 3);
        assertTrue(promptFew.contains("拒绝了灯塔行会的低价强买"));
        assertTrue(promptFew.contains("改为只出租二层仓库并保留铺面所有权"), "同一大纲短句下的两次不同决定都要并存");

        // 加入大量无关日常章节和无关幕记录
        for (int i = 6; i <= 80; i++) {
            final int n = i;
            buildHistory.add(ChapterSummaryEntity.builder().chapterNo(n).contentLength(2000)
                    .summary("无关日常吃饭闲逛记录第" + n + "号完全无关事项甲乙丙丁戊己庚辛")
                    .arcReview(ArcReview.builder().startChapter(n).brief("无关日常吃饭闲逛第" + n + "天").build())
                    .build());
        }
        buildHistory.sort(java.util.Comparator.comparing(ChapterSummaryEntity::getChapterNo));
        String promptMany = planner.buildPlanPrompt(cmd, ctx, buildHistory, 81, 4);
        assertTrue(promptMany.contains("拒绝了灯塔行会的低价强买"), "后来的日常幕不能抹掉关键第一次/早期结果");
        assertTrue(promptMany.contains("改为只出租二层仓库并保留铺面所有权"));
        assertFalse(promptMany.contains("无关日常吃饭闲逛记录第70号"), "不相关的远期日常不全量灌入");
        assertTrue(promptMany.length() <= 22000, "加入大量无关章节后输入仍受预算控制");
    }

    @Test
    void noMatchLeavesFactsCastAndEndedRemindersEmpty() {
        var planner = new MiniArcPlannerService();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder()
                .characterProfiles("孙大夫：乡村诊所医生。").chapterGoal("火箭发射前检查燃料").build()).build();
        var ctx = new DefaultArmoryFactory.DynamicContext();
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(1).summary("在外度假")
                .factChanges(List.of(new ChapterSummaryEntity.ArcFactChange("旧账", "ASSET", null, "END", "已还款", 1))).build());
        var idea = new MiniArcPlannerService.ArcIdea("", "火箭发射前检查燃料", List.of());
        var fact = new ChapterSummaryEntity.BibleFact("诊所欠款", "AGREEMENT", "尾款未付", 1, null, "MODEL");
        assertTrue(planner.selectMaterials(cmd, ctx, history, null, idea, 2, List.of(fact), null).selectedFacts().isEmpty());
        String plan = planner.buildPlanPrompt(cmd, ctx, history, 2, 1);
        assertFalse(plan.contains("孙大夫"));
        assertFalse(plan.contains("旧账"));
    }

    @Test
    void progressFromUncoveredOldChaptersRemainsSearchable() {
        var old = ChapterSummaryEntity.builder().chapterNo(1).summary("主角已经拒绝入学邀请").build();
        var covered = ChapterSummaryEntity.builder().chapterNo(2).summary("入学邀请重复摘要").build();
        var recent = ChapterSummaryEntity.builder().chapterNo(3).arcReview(ArcReview.builder().startChapter(2)
                .progress(List.of(ArcProgress.builder().outcome("领取工资").build())).build()).build();
        String projection = MiniArcPlannerService.renderProgressProjection(List.of(old, covered, recent), "", "入学邀请", 300);
        assertTrue(projection.contains("拒绝入学邀请"));
        assertFalse(projection.contains("重复摘要"));
        assertTrue(projection.length() <= 300);
    }

    @Test
    void wordHintHonorsActualWriterOverrideEvenBelowTheOldFloor() {
        var planner = new MiniArcPlannerService();
        var config = mock(cn.novel.yonren.domain.novel.service.armory.LlmRuntimeConfig.class);
        ReflectionTestUtils.setField(planner, "llmRuntimeConfig", config);
        var story = new StoryVO();
        var module = new StoryVO.Module();
        var base = new StoryVO.Module.ChatModel();
        base.setMaxTokens(8192L);
        module.setChatModel(base);
        story.setModule(module);
        var active = new StoryVO.Module.ChatModel();
        active.setMaxTokens(1200L);
        when(config.applyModel(ModelScene.CHAPTER_CONTENT, base)).thenReturn(active);
        assertEquals(1200, planner.softArcWordCount(ArmoryCommandEntity.builder().storyVO(story).build(), 5));
    }

    @Test
    void writerReservesTailAndTaskBeforeOptionalSourcesAndSeparatesProvenance() {
        var planner = new MiniArcPlannerService();
        var budget = new PromptBudgetProperties();
        budget.setTotalPrefixChars(1600);
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", budget);
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder().build()).build();
        var history = new MiniArcPlannerService.Candidate("C1", "FACT_HISTORY", 1, "", "欠款已结清", 5, null);
        String oversized = "大段原文".repeat(300);
        var passage = new HistoryManuscriptLookupService.Passage(1, 0, oversized.length(), 1, 1, oversized, 2);
        var large = new MiniArcPlannerService.Candidate("C2", "ORIGINAL", 1, "此前正文原文 · 第1章", oversized, 2, passage);
        var selection = new MiniArcPlannerService.MaterialSelection(List.of(history, large), List.of(), true);
        String tail = "尾文".repeat(400);
        String prompt = planner.buildWriterPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), List.of(), 2, 1,
                new MiniArcPlannerService.AuthorBible(List.of(), List.of(), ""), selection,
                new MiniArcPlannerService.ArcIdea("当日", "回家", List.of()), tail);
        assertTrue(prompt.length() <= 1600);
        assertTrue(prompt.contains("历史事项整理") && prompt.contains("欠款已结清"));
        assertTrue(prompt.contains(tail) && prompt.contains("直接输出连续小说正文"));
        assertFalse(prompt.contains("此前正文原文"));
    }

    @Test
    void laterRevealUsesExistingSelectorAndNeverAutomaticallyPublishesHiddenUnits() {
        var gateway = mock(LlmGateway.class);
        var planner = newPlanner(gateway, null);
        var story = StoryContextEntity.builder().worldSetting("港口关闭。守塔人是前任领航员。").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var units = MiniArcPlannerService.bibleUnits(story);
        String hash = MiniArcPlannerService.bibleSourceHash(units);
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(2).arcReview(ArcReview.builder()
                .startChapter(2).brief("守塔人已经承认自己是前任领航员").bibleUnitIds(List.of("U1")).bibleSourceHash(hash).build()).build());
        var ctx = DefaultArmoryFactory.DynamicContext.builder().usedPromptMap(new java.util.HashMap<>()).build();
        var bible = planner.prepareAuthorBible(cmd, ctx, history, 3, ctx.getUsedPromptMap());
        var idea = new MiniArcPlannerService.ArcIdea("当晚", "请守塔人带路", List.of());
        when(gateway.complete(any(), any())).thenReturn("{\"ids\":[]}", "{\"ids\":[\"C1\"]}");
        for (boolean chosen : List.of(false, true)) {
            var selection = planner.selectMaterials(cmd, ctx, history, null, idea, 3, List.of(), bible);
            var writer = planner.buildWriterPrompt(cmd, ctx, history, 3, 1, bible, selection, idea, "");
            assertEquals(chosen, writer.contains("守塔人是前任领航员"));
        }
        verify(gateway, times(2)).complete(any(), any());
    }

    @Test
    void twoRealArcsOrInterruptedReviewUseOnlyCommittedHistory() throws Exception {
        for (String mode : List.of("normal", "cancel", "budget", "briefOnly")) {
            var job = new GenerationJob(mode);
            job.markRunning();
            var repo = mock(IStoryRepository.class);
            var gateway = mock(LlmGateway.class);
            var calls = new ArrayList<LlmCall>();
            when(gateway.complete(any(), any(LlmCall.class))).thenAnswer(inv -> {
                LlmCall call = inv.getArgument(1);
                calls.add(call);
                if (call.getLabel().startsWith("mini-arc-plan")) {
                    return "{\"conception\":\"回港核实领航员身份\",\"when\":\"下周\",\"queries\":[]}";
                }
                if (call.getLabel().startsWith("mini-arc-select")) {
                    return "{\"ids\":[],\"revisedWhen\":\"本周\"}";
                }
                if (call.getScene() == ModelScene.CHAPTER_CONTENT) return "深秋，守塔人已承认自己是领航员，交出了港口的钥匙。";
                assertEquals(ModelScene.CHAPTER_SUMMARY, call.getScene());
                if (mode.equals("cancel")) job.cancelNow();
                if (mode.equals("budget")) job.requestBudgetExceeded();
                if (mode.equals("briefOnly")) return "{\"brief\":\"缺少分章\"}";
                return """
                        {"result":"交接完成","chapters":[{"end":1,"title":"交接","summary":"交出钥匙",
                        "timePoint":"深秋","timeParagraph":1}]}
                        """;
            });
            var planner = newPlanner(gateway, null);
            var worker = new ChapterWorker();
            ReflectionTestUtils.setField(worker, "llmInvokeService", ReflectionTestUtils.getField(planner, "llmInvokeService"));
            var node = new GenerateMiniArcNode();
            ReflectionTestUtils.setField(node, "storyRepository", repo);
            ReflectionTestUtils.setField(node, "miniArcPlannerService", planner);
            ReflectionTestUtils.setField(node, "miniArcSummaryService", new MiniArcSummaryService(gateway));
            ReflectionTestUtils.setField(node, "chapterWorker", worker);
            ReflectionTestUtils.setField(node, "generateChapterContentNode", mock(GenerateChapterContentNode.class));
            ReflectionTestUtils.setField(node, "persistChapterPlanNode", mock(PersistChapterPlanNode.class));
            Path dir = Path.of("fixture-two-arcs");
            when(repo.readChapter(dir, 1)).thenReturn(ChapterContentEntity.builder().chapterNo(1)
                    .content("深秋，守塔人已承认自己是领航员，交出了港口的钥匙。").build());
            var ctx = DefaultArmoryFactory.DynamicContext.builder().job(job).storyDir(dir).build();
            var cmd = ArmoryCommandEntity.builder().storyVO(new StoryVO()).storyContextEntity(
                    StoryContextEntity.builder().theme("都市").style("小说").chapterCount(2).build()).build();
            if (mode.equals("normal")) {
                node.doApply(cmd, ctx);
                assertEquals(2, ctx.getChapterSummaries().size());
                assertEquals(1, ctx.getChapterSummaries().get(0).getTimeParagraph());
                for (String role : List.of("plan", "write", "summary")) {
                    var call = calls.stream().filter(c -> c.getLabel().startsWith("mini-arc-" + role + "-第2章"))
                            .findFirst().orElseThrow();
                    assertTrue(call.getUserPrompt().contains("第1章 深秋"), role);
                }
                assertEquals(2, calls.stream().filter(c -> c.getScene() == ModelScene.CHAPTER_SUMMARY).count());
                assertTrue(calls.stream().anyMatch(c -> c.getLabel().startsWith("mini-arc-plan-第2章")
                        && c.getUserPrompt().contains("交接完成")));
                assertTrue(calls.stream().anyMatch(c -> c.getLabel().startsWith("mini-arc-write-第2章")
                        && c.getUserPrompt().contains("下周")));
                assertTrue(calls.stream().anyMatch(c -> c.getLabel().startsWith("mini-arc-summary-第2章")
                        && !c.getUserPrompt().contains("下周") && !c.getUserPrompt().contains("本周")),
                        "整理不再看排戏预期时间或选材修订时间");
            } else if (mode.equals("briefOnly")) {
                assertThrows(AppException.class, () -> node.doApply(cmd, ctx));
                assertEquals(2, calls.stream().filter(c -> c.getScene() == ModelScene.CHAPTER_SUMMARY).count());
                assertEquals(1, calls.stream().filter(c -> c.getScene() == ModelScene.CHAPTER_CONTENT).count());
            } else {
                assertThrows(java.util.concurrent.CancellationException.class, () -> node.doApply(cmd, ctx));
            }
            verify(repo, times(mode.equals("normal") ? 2 : 0)).commitArc(any(), any(), any(), any(), any(), any());
        }
    }

    @Test
    void memoryDisabledNeverReadsHistoricalManuscript() throws Exception {
        IStoryRepository repo = mock(IStoryRepository.class);
        StoryMemoryService memory = mock(StoryMemoryService.class);
        when(memory.isDisabled()).thenReturn(true);
        MiniArcPlannerService planner = newPlanner(null, memory);
        planner.selectMaterials(ArmoryCommandEntity.builder().storyVO(new StoryVO())
                        .storyContextEntity(StoryContextEntity.builder().build()).build(),
                DefaultArmoryFactory.DynamicContext.builder().storyDir(Path.of("no-read")).build(),
                List.of(), null, new MiniArcPlannerService.ArcIdea("当日", "去取回以前寄放的铜箱", List.of("铜箱")), 2, List.of(), null);
        verify(repo, never()).readChapter(any(), anyInt());
    }

    @Test
    void plannerSeesOnlyResultAndTitlesWhileNearSourceAndWriterTailStayConsistent() {
        MiniArcPlannerService planner = new MiniArcPlannerService();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder()
                .theme("都市").chapterGoal("1-20章：盘铺周转").build()).build();
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(1).build(),
                ChapterSummaryEntity.builder().chapterNo(2).title("旧章")
                .summary("旧摘要")
                .arcReview(ArcReview.builder().startChapter(1).brief("RESULT_BRIEF_MARK")
                        .result("RESULT_MARK 未付款")
                        .nearSources(List.of(ChapterSummaryEntity.ArcNearSource.builder()
                                .chapterNo(1).paragraphStart(2).paragraphEnd(3).build()))
                        .progress(List.of(ArcProgress.builder().outlineRef("盘铺周转")
                                .outcome("PROGRESS_MARK 拒绝低价").evidence("QUOTE_MARK").chapterNo(2).build()))
                        .build()).build());
        var ctx = DefaultArmoryFactory.DynamicContext.builder().build();
        String plan = planner.buildPlanPrompt(cmd, ctx, history, 3, 2);
        assertTrue(plan.contains("RESULT_MARK 未付款"), "排戏看到上幕结果");
        assertTrue(plan.contains("PROGRESS_MARK 拒绝低价"), "排戏看到重要进展");
        assertTrue(plan.contains("旧章"), "近期展示章名");
        assertFalse(plan.contains("RESULT_BRIEF_MARK"), "排戏不再注入逐幕 brief");
        assertFalse(plan.contains("QUOTE_MARK"), "排戏不再拼附短证据原话");
        assertFalse(plan.contains("上一章实际结尾"), "排戏不再带尾文");

        var fact = new BibleFact("留货约定", "AGREEMENT", "留十块钱的货", 1, "EVIDENCE_MARK", "MODEL", "1-1");
        var unrelated = new BibleFact("无关住处", "HOME", "城南旧巷", 1, null, "MODEL", "1-2");
        var idea = new MiniArcPlannerService.ArcIdea("次日", "去核对留货", List.of());
        var sel = planner.selectMaterials(cmd, ctx, history, null, idea, 3, List.of(fact, unrelated), null);
        assertTrue(sel.selectedPassages().isEmpty(), "无模型时无原稿检索不会直通候选");
        assertTrue(sel.selectedFacts().stream().anyMatch(f -> "留货约定".equals(f.getKey())));
        assertTrue(sel.selectedFacts().stream().noneMatch(f -> "无关住处".equals(f.getKey())),
                "只从实际相关的 B 中选择，不能全量透传");
        assertFalse(planner.buildPlanPrompt(cmd, ctx, List.of(), 3, 2).contains("RESULT_BRIEF_MARK"));
    }

    @Test
    void previousResultSurvivesProgressBudgetAndAppearsOnlyOnce() {
        var planner = new MiniArcPlannerService();
        var budget = new PromptBudgetProperties();
        budget.setPlanPrefixChars(8000);
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", budget);
        var story = StoryContextEntity.builder().chapterGoal("1-20章：开店").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var progress = List.of(ArcProgress.builder().outcome("已签租约").outlineRef("开店").build(),
                ArcProgress.builder().outcome("较早经历" + "甲".repeat(3000)).build());
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(1).arcReview(ArcReview.builder()
                .startChapter(1).result("已签租约").progress(progress).build()).build());
        for (boolean tight : List.of(false, true)) {
            story.setWorldSetting(tight ? "乙".repeat(5100) : "");
            String plan = planner.buildPlanPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), history, 2, 1);
            assertEquals(!tight, plan.contains("较早经历"));
            assertEquals(1, plan.split("已签租约", -1).length - 1);
            assertTrue(plan.contains("【上一幕实际结果】\n已签租约"));
        }
    }

    @Test
    void legacyHistoryUsesLatestSummaryButExplicitEmptyResultStaysEmpty() {
        var planner = new MiniArcPlannerService();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder()
                .chapterGoal("1-20章：开店").build()).build();
        var old = ChapterSummaryEntity.builder().chapterNo(1).summary("更早的摘要").build();
        var last = ChapterSummaryEntity.builder().chapterNo(2).summary("渡船已离岸").build();
        var ctx = new DefaultArmoryFactory.DynamicContext();
        String plan = planner.buildPlanPrompt(cmd, ctx, List.of(old, last), 3, 1);
        assertTrue(plan.contains("【上一幕实际结果】\n渡船已离岸"));
        assertFalse(plan.contains("更早的摘要"));
        last.setArcReview(ArcReview.builder().startChapter(2).brief("详细回顾").result("").build());
        assertEquals("", MiniArcPlannerService.previousArcResult(List.of(old, last), 3));
    }

    @Test
    void selectionUsesOnlyPreviousResultAndRespectsExplicitEmpty() {
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder().build())
                .storyVO(new StoryVO()).build();
        var idea = new MiniArcPlannerService.ArcIdea("次日", "核对留货约定", List.of());
        var fact = new BibleFact("留货约定", "AGREEMENT", "保留十件", 1, null, "MODEL", "1-1");
        for (String result : List.of("已谈妥", "")) {
            var gateway = mock(LlmGateway.class);
            when(gateway.complete(any(), any())).thenReturn("{\"ids\":[]}");
            var history = List.of(ChapterSummaryEntity.builder().chapterNo(1).arcReview(ArcReview.builder()
                    .startChapter(1).brief("掌柜只答应留货，未收定金").result(result).build()).build());
            newPlanner(gateway, null).selectMaterials(cmd, new DefaultArmoryFactory.DynamicContext(),
                    history, null, idea, 2, List.of(fact), null);
            var request = ArgumentCaptor.forClass(LlmCall.class);
            verify(gateway).complete(any(), request.capture());
            String prompt = request.getValue().getUserPrompt();
            assertFalse(prompt.contains("掌柜只答应留货，未收定金"));
            assertEquals(!result.isEmpty(), prompt.contains("【上一幕实际结果】已谈妥"));
        }
    }

    @Test
    void writerPromptDeduplicatesTailOverlapAndOverlappingWindowsWhileKeepingQuestionAndAnswer() {
        var planner = new MiniArcPlannerService();
        var budget = new PromptBudgetProperties();
        budget.setTotalPrefixChars(8000);
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", budget);
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder().build()).build();
        var tail = "林叔说：“留十块钱的货，最迟下周五回话。”\n阿青点头。";
        var questionAnswer = new HistoryManuscriptLookupService.Passage(1, 0, 30, 1, 2,
                "阿青问：“定金要付吗？”\n林叔说：“留十块钱的货，最迟下周五回话。”", 3);
        var overlap = new HistoryManuscriptLookupService.Passage(1, 10, 45, 2, 3,
                "林叔说：“留十块钱的货，最迟下周五回话。”\n阿青点头。", 2);
        var covered = new HistoryManuscriptLookupService.Passage(1, 0, 45, 1, 3,
                "阿青问：“定金要付吗？”\n林叔说：“留十块钱的货，最迟下周五回话。”\n阿青点头。", 1);
        var selection = new MiniArcPlannerService.MaterialSelection(List.of(
                new MiniArcPlannerService.Candidate("C1", "ORIGINAL", 1, "此前正文原文 · 第1章",
                        questionAnswer.text(), 3, questionAnswer),
                new MiniArcPlannerService.Candidate("C2", "ORIGINAL", 1, "此前正文原文 · 第1章",
                        overlap.text(), 2, overlap),
                new MiniArcPlannerService.Candidate("C3", "ORIGINAL", 1, "此前正文原文 · 第1章",
                        covered.text(), 1, covered)), List.of(), true);
        String prompt = planner.buildWriterPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), List.of(), 2, 1,
                new MiniArcPlannerService.AuthorBible(List.of(), List.of(), ""), selection,
                new MiniArcPlannerService.ArcIdea("次日", "核对留货", List.of()), tail);
        assertEquals(1, prompt.split("【此前正文原文", -1).length - 1,
                "重叠窗口只保留一个代表，不重复提供同一段");
        assertTrue(prompt.contains("阿青问：“定金要付吗？”"), "保留理解条件所需的问题上下文");
        assertEquals(1, prompt.split("最迟下周五回话", -1).length - 1, "答复在尾文里只出现一次");
        assertTrue(prompt.contains(tail));
        assertTrue(prompt.contains("【上一章实际结尾"), "尾文仍用于承接");
        assertTrue(prompt.contains("承接其后果"));
        assertTrue(prompt.contains("结构标签"));

        String different = planner.buildWriterPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), List.of(), 2, 1,
                new MiniArcPlannerService.AuthorBible(List.of(), List.of(), ""), selection,
                new MiniArcPlannerService.ArcIdea("次日", "核对留货", List.of()), "记事本上写着：" + tail);
        assertTrue(different.contains(questionAnswer.text()), "答复仅为另一段的子串时不应删除");
    }

    @Test
    void writerUsesVisibleRelationshipWhenOnlyRoleIsMentioned() {
        var story = StoryContextEntity.builder().characterProfiles(
                "林仲：小林的父亲。\n张云：小林的母亲。\n林琦：隐瞒身份的父亲。").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var units = MiniArcPlannerService.bibleUnits(story);
        var bible = new MiniArcPlannerService.AuthorBible(units, List.of("U1", "U2"), "");
        var planner = new MiniArcPlannerService();
        var prompt = planner.buildWriterPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), List.of(), 1, 3,
                bible, new MiniArcPlannerService.MaterialSelection(List.of(), List.of(), false),
                new MiniArcPlannerService.ArcIdea("清晨", "父亲来接孩子", List.of()), "");
        assertTrue(prompt.contains("林仲：小林的父亲。"));
        assertFalse(prompt.contains("林琦"));
        assertFalse(prompt.contains("张云"));
    }

    @Test
    void planUsesActiveIdentitiesFromOutlineAndLastResultWithoutCrowdingOutProgress() {
        var planner = new MiniArcPlannerService();
        var budget = new PromptBudgetProperties();
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", budget);
        var story = StoryContextEntity.builder().chapterGoal("1-20章：阿芬回乡").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var ctx = new DefaultArmoryFactory.DynamicContext();
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(1).arcReview(ArcReview.builder()
                .startChapter(1).result("宋知渔寄来回信")
                .progress(List.of(ArcProgress.builder().outcome("两校联合训练").build())).build()).build());
        var facts = List.of(
                new BibleFact("阿芬身份", "IDENTITY", "桥头摊主", 1, null, "MODEL", "1-1"),
                new BibleFact("宋知渔身份", "IDENTITY", "实验小学学生", 1, null, "MODEL", "1-2"),
                new BibleFact("宋知渔的班级", "IDENTITY", "旧班级", 1, null, "MODEL", "1-3"),
                new BibleFact("阿芬身份", "OTHER", "路人猜测", 1, null, "MODEL", "1-4"));
        String base = planner.buildPlanPrompt(cmd, ctx, history, 2, 1, null, List.of());
        String plan = planner.buildPlanPrompt(cmd, ctx, history, 2, 1, null, facts);
        assertTrue(plan.contains("阿芬身份：桥头摊主"));
        assertTrue(plan.contains("宋知渔身份：实验小学学生（第1章）"));
        assertFalse(plan.contains("旧班级") || plan.contains("路人猜测"));
        assertTrue(base.contains("两校联合训练"));
        // 按准入时的分块计量，含空风格块及时间与大纲之间多出的一个换行。
        budget.setPlanPrefixChars(base.length() + "\n\n类型：。格调：。语气：。".length() + 1);
        assertEquals(base, planner.buildPlanPrompt(cmd, ctx, history, 2, 1, null, facts));
    }

    @Test
    void writerAddsMissingNamedIdentitiesOnlyOnceEvenWithEmptySelection() {
        var planner = new MiniArcPlannerService();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder().build()).build();
        var ctx = new DefaultArmoryFactory.DynamicContext();
        var bible = new MiniArcPlannerService.AuthorBible(List.of(), List.of(), "");
        var idea = new MiniArcPlannerService.ArcIdea("开学", "陈佩兰通知宋知渔参赛", List.of());
        var pupil = new BibleFact("宋知渔身份", "IDENTITY", "实验小学学生", 1, null, "MODEL", "1-1");
        var facts = List.of(pupil,
                new BibleFact("陈佩兰的班主任身份", "IDENTITY", "陆瑾瑜的语文老师", 1, null, "MODEL", "1-2"),
                new BibleFact("陆瑾瑜身份", "IDENTITY", "西街小学学生", 1, null, "MODEL", "1-3"),
                new BibleFact("宋知渔的年级", "IDENTITY", "三年级", 1, null, "MODEL", "1-4"),
                new BibleFact("陈佩兰的约定", "AGREEMENT", "课后补习", 1, null, "MODEL", "1-5"));
        for (var selected : List.of(List.<BibleFact>of(), List.of(pupil.copy()))) {
            var selection = new MiniArcPlannerService.MaterialSelection(List.of(), selected, true);
            String writer = planner.buildWriterPrompt(cmd, ctx, List.of(), 2, 1, bible, selection, idea,
                    "陆瑾瑜走出教室。", facts);
            assertEquals(1, writer.split("实验小学学生", -1).length - 1);
            assertTrue(writer.contains("陈佩兰的班主任身份：陆瑾瑜的语文老师"));
            assertFalse(writer.contains("西街小学学生") || writer.contains("三年级") || writer.contains("课后补习"));
        }
    }

    @Test
    void writerShowsFactsAfterTailButKeepsThemAheadOfHistoryInBudget() {
        var planner = new MiniArcPlannerService();
        var budget = new PromptBudgetProperties();
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", budget);
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder().build()).build();
        var ctx = new DefaultArmoryFactory.DynamicContext();
        var selection = new MiniArcPlannerService.MaterialSelection(
                List.of(new MiniArcPlannerService.Candidate("C1", "AUTHOR", null, "", "旧材料".repeat(40), 1, null)),
                List.of(new BibleFact("现价", "ASSET", "每份五毛", 1, null, "MODEL", "1-1")), true);
        var bible = new MiniArcPlannerService.AuthorBible(List.of(), List.of(), "");
        var idea = new MiniArcPlannerService.ArcIdea("次日", "开门迎客", List.of());
        String prompt = planner.buildWriterPrompt(cmd, ctx, List.of(), 2, 3, bible, selection, idea, "上章尾文");
        assertTrue(prompt.contains("参考篇幅约 6000 字"));
        assertTrue(planner.buildPlanPrompt(cmd, ctx, List.of(), 2, 3).contains("参考篇幅约 6000 字"));
        assertTrue(prompt.contains("旧材料"));
        assertTrue(prompt.indexOf("旧材料") < prompt.indexOf("上章尾文"));
        assertTrue(prompt.indexOf("上章尾文") < prompt.indexOf("每份五毛"));
        assertTrue(prompt.indexOf("每份五毛") < prompt.indexOf("结合眼前处境"));
        budget.setTotalPrefixChars(prompt.length() - 1);
        String tight = planner.buildWriterPrompt(cmd, ctx, List.of(), 2, 3, bible, selection, idea, "上章尾文");
        assertFalse(tight.contains("旧材料"));
        assertTrue(tight.contains("每份五毛"));
        assertTrue(tight.contains("上章尾文"));
    }

    @Test
    void writerAttachesOneSourceNoticeToTheFirstFactThatFits() {
        var planner = new MiniArcPlannerService();
        var budget = new PromptBudgetProperties();
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", budget);
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder().build()).build();
        var ctx = new DefaultArmoryFactory.DynamicContext();
        var bible = new MiniArcPlannerService.AuthorBible(List.of(), List.of(), "");
        var idea = new MiniArcPlannerService.ArcIdea("次日", "开门迎客", List.of());
        var facts = List.of(new BibleFact("旧铺陈设", "HOME", "桌椅".repeat(100), 1, null, "MODEL", "1-1"),
                new BibleFact("茶水单价", "ASSET", "每碗三文", 2, null, "MODEL", "2-1"));
        var selection = new MiniArcPlannerService.MaterialSelection(List.of(), facts, true);
        String tail = "从今天起，茶水每碗两文。";
        String all = planner.buildWriterPrompt(cmd, ctx, List.of(), 3, 1, bible, selection, idea, tail);
        String heading = "【相关既有事实与约定】";
        assertEquals(1, all.split(heading, -1).length - 1);
        assertTrue(all.contains("年龄和年级属于来源章当时"));
        assertTrue(all.contains("相对期限从当时约定算起"));
        assertTrue(all.contains("以较新的实际结果为准"));
        assertTrue(all.contains("旧铺陈设："));
        budget.setTotalPrefixChars(all.length() - facts.get(0).getValue().length());
        String one = planner.buildWriterPrompt(cmd, ctx, List.of(), 3, 1, bible, selection, idea, tail);
        assertFalse(one.contains("旧铺陈设"));
        assertTrue(one.contains(tail));
        assertTrue(one.indexOf(heading) > one.indexOf(tail));
        assertTrue(one.indexOf("茶水单价：每碗三文（第2章）") > one.indexOf(heading));
        budget.setTotalPrefixChars(one.length() - 1);
        String none = planner.buildWriterPrompt(cmd, ctx, List.of(), 3, 1, bible, selection, idea, tail);
        assertFalse(none.contains(heading));
        assertFalse(none.contains("茶水单价"));
    }

    @Test
    void writerPromptKeepsShorterUpstreamTailWithoutPadding() {
        var planner = new MiniArcPlannerService();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder().build()).build();
        var selection = new MiniArcPlannerService.MaterialSelection(List.of(), List.of(), true);
        String prompt = planner.buildWriterPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), List.of(), 2, 1,
                new MiniArcPlannerService.AuthorBible(List.of(), List.of(), ""), selection,
                new MiniArcPlannerService.ArcIdea("次日", "核对留货", List.of()), "短尾文");
        assertTrue(prompt.contains("短尾文"), "上游已给更短尾文时原样使用不补齐");
        assertFalse(prompt.contains("【相关既有事实与约定】"));
    }

    @Test
    void selectionSkipsOnlyWholePassagesAlreadyInTheTail() throws Exception {
        var dir = Path.of("tail");
        var repo = mock(IStoryRepository.class);
        String reply = "“等过了十五，我把钱送来。”";
        String exchange = "“余款什么时候结？”\n" + reply;
        when(repo.readChapter(dir, 1)).thenReturn(ChapterContentEntity.builder().content(exchange).build());
        var lookup = HistoryManuscriptLookupService.load(repo, dir, 2, null);
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(1)
                .arcReview(ArcReview.builder().startChapter(1).brief("约定")
                        .nearSources(List.of(ChapterSummaryEntity.ArcNearSource.builder()
                                .chapterNo(1).paragraphStart(1).paragraphEnd(2).build())).build()).build());
        var gateway = mock(LlmGateway.class);
        var planner = newPlanner(gateway, null);
        var cmd = ArmoryCommandEntity.builder().storyVO(new StoryVO())
                .storyContextEntity(StoryContextEntity.builder().theme("都市").build()).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().storyDir(dir).build();
        var idea = new MiniArcPlannerService.ArcIdea("次日", "去集市", List.of());
        var covered = planner.selectMaterials(cmd, ctx, history, lookup, idea, 2, List.of(), null,
                "他停下脚步。\n\n" + exchange.replace("\n", "\n\n"));
        assertTrue(covered.selectedPassages().isEmpty());
        verify(gateway, never()).complete(any(), any());

        when(gateway.complete(any(), any())).thenReturn("{\"ids\":[\"C1\"]}");
        for (String tail : List.of(reply, "记事本上写着：" + exchange)) {
            var selection = planner.selectMaterials(cmd, ctx, history, lookup, idea, 2, List.of(), null, tail);
            assertEquals(exchange, selection.selectedPassages().get(0).text());
        }
    }

    @Test
    void recentExchangeStaysIntactWhenSearchExpandsIntoEarlierQuote() throws Exception {
        var dir = Path.of("rent");
        var repo = mock(IStoryRepository.class);
        String exchange = "“能再便宜点吗？”\n“一个月两百，押金一百。”\n“定。”";
        String content = "市场摊位月租两百二，押金一百，卫生费另计。\n" + exchange;
        when(repo.readChapter(dir, 1)).thenReturn(ChapterContentEntity.builder().content(content).build());
        var lookup = HistoryManuscriptLookupService.load(repo, dir, 2, null);
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(1)
                .arcReview(ArcReview.builder().startChapter(1).brief("议价")
                        .nearSources(List.of(ChapterSummaryEntity.ArcNearSource.builder()
                                .chapterNo(1).paragraphStart(2).paragraphEnd(4).build()))
                        .build()).build());
        var gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn("{\"ids\":[\"C1\"]}");
        var selection = newPlanner(gateway, null).selectMaterials(
                ArmoryCommandEntity.builder().storyVO(new StoryVO())
                        .storyContextEntity(StoryContextEntity.builder().theme("都市").build()).build(),
                DefaultArmoryFactory.DynamicContext.builder().storyDir(dir).build(), history, lookup,
                new MiniArcPlannerService.ArcIdea("次日", "核对市场摊位月租和押金", List.of("市场摊位月租")),
                2, List.of(), null);
        assertEquals(List.of(exchange), selection.selectedPassages().stream()
                .map(MiniArcPlannerService.Candidate::text).toList());
    }

    @Test
    void selectionReadsBothFirstAndLatestSourcesEvenWhenUpdatesHaveOnlyPositions() throws Exception {
        var repo = mock(IStoryRepository.class);
        var dir = Path.of("position-only");
        when(repo.readChapter(dir, 1)).thenReturn(ChapterContentEntity.builder().content("给你留到周三。").build());
        when(repo.readChapter(dir, 2)).thenReturn(ChapterContentEntity.builder().content("改到周五。\n已经取走了。").build());
        var lookup = HistoryManuscriptLookupService.load(repo, dir, 3, null);
        var gateway = mock(LlmGateway.class);
        var prompts = new ArrayList<String>();
        when(gateway.complete(any(), any(LlmCall.class))).thenAnswer(inv -> {
            prompts.add(inv.<LlmCall>getArgument(1).getUserPrompt());
            return "{\"ids\":[]}";
        });
        var planner = newPlanner(gateway, null);
        var cmd = ArmoryCommandEntity.builder().storyVO(new StoryVO())
                .storyContextEntity(StoryContextEntity.builder().theme("都市").build()).build();
        var first = ChapterSummaryEntity.builder().chapterNo(1).arcReview(ArcReview.builder().startChapter(1).build())
                .factChanges(List.of(new ChapterSummaryEntity.ArcFactChange(
                        "留货约定", "AGREEMENT", "周三", "SET", null, 1, "1-1", null, 1, 1))).build();
        for (int paragraph : List.of(1, 2)) {
            var latest = ChapterSummaryEntity.builder().chapterNo(2).factChanges(List.of(
                    new ChapterSummaryEntity.ArcFactChange("留货约定", "AGREEMENT", paragraph == 1 ? "周五" : null,
                            paragraph == 1 ? "SET" : "END", null, 2, "1-1", null, paragraph, paragraph))).build();
            var history = List.of(first, latest);
            planner.selectMaterials(cmd, DefaultArmoryFactory.DynamicContext.builder().storyDir(dir).build(),
                    history, lookup, new MiniArcPlannerService.ArcIdea("", "核对留货约定", List.of()),
                    3, DynamicBible.currentFacts(history, 3, null), null);
        }
        assertEquals(2, prompts.size());
        assertTrue(prompts.stream().allMatch(p -> p.contains("给你留到周三。")));
        assertTrue(prompts.get(0).contains("改到周五。"));
        assertFalse(prompts.get(0).contains("历史事项「留货约定」"));
        assertTrue(prompts.get(1).contains("已经取走了。"));
        assertTrue(prompts.get(1).contains("历史事项「留货约定」最新记录：已结束"));
    }

    @Test
    void selectionResolvesMixedIdsAndSwappedLegacyArraysFromAdmittedMaterials() throws Exception {
        var dir = Path.of("mixed-selection");
        var repo = mock(IStoryRepository.class);
        String text = "林掌柜说：“留十块钱的货，最迟下周五回话。”";
        when(repo.readChapter(dir, 1)).thenReturn(ChapterContentEntity.builder().chapterNo(1).content(text).build());
        var lookup = HistoryManuscriptLookupService.load(repo, dir, 2, null);
        var cmd = ArmoryCommandEntity.builder().storyVO(new StoryVO())
                .storyContextEntity(StoryContextEntity.builder().theme("都市").build()).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().storyDir(dir).build();
        var idea = new MiniArcPlannerService.ArcIdea("次日", "核对留货约定", List.of("留十块钱的货"));
        var fact = new BibleFact("留货约定", "AGREEMENT", "留十块钱的货", 1, null, "MODEL", "1-1");
        for (String response : List.of(
                "{\"ids\":[\"B1\",\"C1\",\"C999\",\"B999\",\" c1 \",\"B1\"]}",
                "{\"evidenceIds\":[\"B1\"],\"factRefs\":[\"C1\"]}")) {
            var gateway = mock(LlmGateway.class);
            when(gateway.complete(any(), any())).thenReturn(response);
            var selected = newPlanner(gateway, null).selectMaterials(cmd, ctx, List.of(), lookup, idea, 2, List.of(fact), null);
            var call = ArgumentCaptor.forClass(LlmCall.class);
            verify(gateway).complete(any(), call.capture());
            String prompt = call.getValue().getUserPrompt();
            assertTrue(prompt.contains("\"ids\":["));
            assertFalse(prompt.contains("evidenceIds") || prompt.contains("factRefs"));
            assertTrue(selected.modelUsed());
            assertEquals(List.of(text), selected.selectedPassages().stream().map(MiniArcPlannerService.Candidate::text).toList());
            assertEquals(List.of("留货约定"), selected.selectedFacts().stream().map(BibleFact::getKey).toList());
        }
    }

    @Test
    void onlyFactsOrOnlyPassagesNeverBypassAdmissionAndEmptySelectionIsAllowed() throws Exception {
        var planner = new MiniArcPlannerService();
        var fact = new BibleFact("留货约定", "AGREEMENT", "留十块钱的货", 1, null, "MODEL", "1-1");
        var unrelated = new BibleFact("无关住处", "HOME", "城南旧巷", 1, null, "MODEL", "1-2");
        var story = StoryContextEntity.builder().theme("都市").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().storyDir(Path.of("fixture-select")).build();
        var idea = new MiniArcPlannerService.ArcIdea("次日", "核对留货约定", List.of());
        var sel = planner.selectMaterials(cmd, ctx, List.of(), null, idea, 2, List.of(fact, unrelated), null);
        assertTrue(sel.selectedFacts().stream().noneMatch(f -> "无关住处".equals(f.getKey())),
                "无模型且未走准入时不把整池事实透传");

        // 只有 C：合法空选返回空，不补满
        var repo = mock(IStoryRepository.class);
        String content = "林掌柜说：“留十块钱的货，最迟下周五回话。”\n阿青没有掏定金。";
        when(repo.readChapter(Path.of("fixture-select"), 1)).thenReturn(
                ChapterContentEntity.builder().chapterNo(1).content(content).build());
        when(repo.readChapter(Path.of("fixture-select"), 2)).thenReturn(
                ChapterContentEntity.builder().chapterNo(2).content(content).build());
        var lookup = HistoryManuscriptLookupService.load(repo, Path.of("fixture-select"), 2, null);
        var gateway = mock(LlmGateway.class);
        List<LlmCall> calls = new ArrayList<>();
        when(gateway.complete(any(), any(LlmCall.class))).thenAnswer(inv -> {
            LlmCall c = inv.getArgument(1);
            calls.add(c);
            return "{\"ids\":[]}";
        });
        var plannerWithLlm = newPlanner(gateway, null);
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(1).title("旧章")
                .arcReview(ArcReview.builder().startChapter(1).brief("旧幕")
                        .nearSources(List.of(ChapterSummaryEntity.ArcNearSource.builder()
                                .chapterNo(1).paragraphStart(1).paragraphEnd(2).build()))
                        .build()).build());
        var empty = plannerWithLlm.selectMaterials(cmd, ctx, history, lookup, idea, 2, List.of(), null);
        assertTrue(empty.selectedPassages().isEmpty() && empty.selectedFacts().isEmpty(), "模型合法空选不补满");
        assertTrue(calls.stream().anyMatch(c -> c.getLabel().startsWith("mini-arc-select-")),
                "只有 C 时仍调用选材");
        assertTrue(calls.stream().anyMatch(c -> c.getLabel().startsWith("mini-arc-select-")
                        && c.getUserPrompt().contains("留十块钱的货")),
                "紧邻上幕 nearSources 的原文进入选材候选");
        String writer = plannerWithLlm.buildWriterPrompt(cmd, ctx, history, 2, 1,
                new MiniArcPlannerService.AuthorBible(List.of(), List.of(), ""), empty, idea, "");
        assertFalse(writer.contains("留十块钱的货"), "空选不进入写手");
    }

    @Test
    void softArcWordCountCapsAtThreeChaptersEvenForLargeBatch() {
        var planner = new MiniArcPlannerService();
        var story = new StoryVO();
        var defaults = new StoryVO.Defaults();
        defaults.setTotalCount(2000L);
        story.setDefaults(defaults);
        var module = new StoryVO.Module();
        var chat = new StoryVO.Module.ChatModel();
        chat.setMaxTokens(12288L);
        module.setChatModel(chat);
        story.setModule(module);
        var cmd = ArmoryCommandEntity.builder().storyVO(story).build();
        assertEquals(6000L, planner.softArcWordCount(cmd, 30), "30章大批次单幕仍封顶3章甜区");
        assertEquals(4000L, planner.softArcWordCount(cmd, 2), "剩余不足3章时按实际剩余章数算");
        assertEquals(2000L, planner.softArcWordCount(cmd, 1));
    }

    @Test
    void selectionFoldsLargeTailOverlapAndPrioritizesExplicitQueryHits() throws Exception {
        var dir = Path.of("query-and-fold");
        var repo = mock(IStoryRepository.class);
        // 第 1 章：写明沈清欢比主角小半岁（短段落，回答显式 query）
        String ch1 = "正月初十，沈清欢跟着外婆来买饼，她住在后弄堂，比陆瑾瑜小半岁，开年才报名幼儿园。";
        when(repo.readChapter(dir, 1)).thenReturn(ChapterContentEntity.builder().chapterNo(1).content(ch1).build());
        // 第 2~9 章：大量泛背景长段落，含高频主角与日常词
        for (int ch = 2; ch <= 9; ch++) {
            String filler = "陆瑾瑜在早点摊前算账看课本，陈秀芝和陆建民忙着揉面炸油饼，街坊议论生意与入学。".repeat(16);
            when(repo.readChapter(dir, ch)).thenReturn(ChapterContentEntity.builder().chapterNo(ch).content(filler).build());
        }
        // 第 10 章（上幕末章）：开头 180 字 + 末尾 400 字（完全被尾文覆盖）
        String ch10Head = "2004年秋天，西街小学报名前夜，母亲替陆瑾瑜熨平了白衬衫领子，准备好了新书包和铅笔盒，叮嘱他明天早起。";
        String ch10Tail = "第二天一早父亲骑车送陆瑾瑜去西街小学报名，梧桐树影洒在门口，父亲把证件袋揣在最里层。".repeat(10);
        when(repo.readChapter(dir, 10)).thenReturn(ChapterContentEntity.builder().chapterNo(10)
                .content(ch10Head + "\n\n" + ch10Tail).build());

        var lookup = HistoryManuscriptLookupService.load(repo, dir, 11, null);
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(10)
                .arcReview(ArcReview.builder().startChapter(10).result("完成报名")
                        .nearSources(List.of(ChapterSummaryEntity.ArcNearSource.builder()
                                .chapterNo(10).paragraphStart(1).paragraphEnd(2).build()))
                        .build()).build());
        var gateway = mock(LlmGateway.class);
        var captured = new ArrayList<String>();
        when(gateway.complete(any(), any(LlmCall.class))).thenAnswer(inv -> {
            captured.add(inv.<LlmCall>getArgument(1).getUserPrompt());
            return "{\"ids\":[]}";
        });
        var planner = newPlanner(gateway, null);
        var budget = new PromptBudgetProperties();
        budget.setPlanPrefixChars(8000);
        budget.setTotalPrefixChars(16000);
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", budget);
        var cmd = ArmoryCommandEntity.builder().storyVO(new StoryVO())
                .storyContextEntity(StoryContextEntity.builder().theme("都市").build()).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().storyDir(dir).build();
        var idea = new MiniArcPlannerService.ArcIdea("9月开学",
                "陆瑾瑜入读西街小学一年级，早点摊生意忙碌，陈秀芝和陆建民商量账目，同时看看沈清欢是否同校。",
                List.of("沈清欢 陆瑾瑜 幼儿园"));
        planner.selectMaterials(cmd, ctx, history, lookup, idea, 11, List.of(), null, ch10Tail);

        assertEquals(1, captured.size());
        String prompt = captured.get(0);
        assertTrue(prompt.contains("比陆瑾瑜小半岁"), "排戏显式 query 命中的关键短章应保底进入选材");
        assertTrue(prompt.contains("\"quote\""));
        assertTrue(prompt.contains(ch10Tail) && prompt.indexOf(ch10Tail) < prompt.indexOf("已见上方上章结尾"));
        assertTrue(prompt.contains("已见上方上章结尾"), "大段尾文重叠在选材展示侧应折叠以节省预算");
        assertEquals(10, prompt.split("梧桐树影洒在门口", -1).length - 1,
                "尾文重复内容只应在【上一章实际结尾】出现，不再在候选中重复占用预算");
        assertTrue(prompt.contains(ch10Head), "未覆盖的前半段正文仍完整保留在选材候选中");
    }

    @Test
    void characterContinuationKeepsOwnerAndSeparateVisibilityInPlanAndProse() {
        for (String boundary : List.of("", "\n", "平日喜欢跑马，养了三匹骏马。".repeat(16) + "\n")) {
            var story = StoryContextEntity.builder().characterProfiles(
                    "林舟：沈青的师兄。" + boundary + "绝不饮酒，宁可赔光家底也不碰一滴酒。真实身份是皇子。\n林越：邻居。喜欢饮酒。")
                    .chapterGoal("1-10章：东家向林舟敬酒。").build();
            var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
            var units = MiniArcPlannerService.bibleUnits(story);
            var allowed = units.stream().filter(u -> !u.text().contains("皇子")).map(u -> u.id()).toList();
            var bible = new MiniArcPlannerService.AuthorBible(units, allowed, "");
            var planner = new MiniArcPlannerService();
            var ctx = new DefaultArmoryFactory.DynamicContext();
            String plan = planner.buildPlanPrompt(cmd, ctx, List.of(), 1, 1, bible);
            String writer = planner.buildWriterPrompt(cmd, ctx, List.of(), 1, 1, bible,
                    new MiniArcPlannerService.MaterialSelection(List.of(), List.of(), false),
                    new MiniArcPlannerService.ArcIdea("", "师兄出席酒宴", List.of()), "");
            for (String text : List.of(plan, writer, MiniArcPlannerService.characterConstraints(bible, "林舟来访"))) {
                assertTrue(text.contains("林舟：绝不饮酒"), text);
                assertTrue(text.contains("林舟：沈青的师兄"));
                assertFalse(text.contains("皇子") || text.contains("林越"));
            }
        }
    }

    @Test
    void sameStageEditedTextRescreensAndNeverReusesInvalidIds() {
        var gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn("{\"visibleIds\":[\"U1\",\"U2\"]}",
                "{\"visibleIds\":[\"U9999\"]}", "{\"visibleIds\":[\"U1\"]}");
        var planner = newPlanner(gateway, null);
        var story = StoryContextEntity.builder().worldSetting("港口关闭。幕后黑手是顾砚，暗号为白鹭衔珠。")
                .chapterGoal("1-20章（寻人）：直接揭晓幕后黑手。").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var ctx = new DefaultArmoryFactory.DynamicContext();
        var original = planner.prepareAuthorBible(cmd, ctx, List.of(), 1, null);
        var hist = List.of(ChapterSummaryEntity.builder().chapterNo(5).arcReview(ArcReview.builder()
                .startChapter(5).bibleUnitIds(original.visibleIds()).bibleSourceHash(original.sourceHash()).build()).build());
        story.setChapterGoal("1-20章（寻人）：严禁揭晓幕后黑手。");
        var filtered = planner.prepareAuthorBible(cmd, ctx, hist, 6, null);
        assertEquals(List.of("U1"), filtered.visibleIds());
        assertEquals(List.of(), MiniArcPlannerService.parseVisibleIds("{\"visibleIds\":[]}", filtered.allUnits()));
        assertFalse(planner.buildPlanPrompt(cmd, ctx, hist, 6, 1, filtered).contains("顾砚"));
        var intro = new MiniArcPlannerService.ArcIdea("", "寻找幕后黑手。", List.of());
        assertTrue(planner.selectMaterials(cmd, ctx, hist, null, intro, 6, List.of(), filtered).selectedPassages().isEmpty());
        verify(gateway, times(3)).complete(any(), any());
    }

    @Test
    void hiddenRevealMustBeReplannedAndBlockedIfInjectedDirectly() {
        var gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn("{\"conception\":\"暗号白鹭衔珠被公之于众。\"}",
                "{\"conception\":\"去码头取账簿。\"}");
        var planner = newPlanner(gateway, null);
        var story = StoryContextEntity.builder().worldSetting("江城开设通商口岸。幕后黑手是沈青的师父顾砚，暗号为白鹭衔珠。")
                .chapterCount(1).build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var ctx = new DefaultArmoryFactory.DynamicContext();
        var bible = new MiniArcPlannerService.AuthorBible(MiniArcPlannerService.bibleUnits(story), List.of("U1"), "");
        assertEquals("去码头取账簿。", planner.planArc(cmd, ctx, "排戏", 1, bible).conception());
        assertFalse(planner.checkProse(cmd, ctx, bible, "门房轻声道：“白鹭衔珠。”", 1).isBlank());
        verify(gateway, times(2)).complete(any(), any());
        assertThrows(AppException.class, () -> planner.buildWriterPrompt(cmd, ctx, List.of(), 1, 1, bible,
                new MiniArcPlannerService.MaterialSelection(List.of(), List.of(), false),
                new MiniArcPlannerService.ArcIdea("", "沈青发现顾砚是幕后黑手。", List.of()), ""));
    }

    @Test
    void deliveryUsesOnlyPreWritingRequirementsAndTracksAllChapters() {
        var cmd = ArmoryCommandEntity.builder().creativeNotes("沈青必须交钥匙。下章必须烧掉收据。不得泄露真凶。").build();
        var frozen = ArcDeliveryContract.freeze(cmd, 1, "1-20章：必须结清旧账。");
        cmd.setCreativeNotes("改为保留钥匙。");
        assertEquals(List.of("沈青必须交钥匙。", "不得泄露真凶。"), frozen.plan().getKeyEvents());
        var first = new cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity(1, "抵达", "沈青推门。");
        var last = new cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity(2, "交接", "沈青交出钥匙。");
        var delivered = frozen.manuscript(List.of(first, last));
        assertTrue(delivered.content().contains("沈青交出钥匙"));
        last.setContent("沈青没有交出钥匙。");
        assertFalse(delivered.hash().equals(frozen.manuscript(List.of(first, last)).hash()));
        assertThrows(IllegalArgumentException.class, () -> frozen.manuscript(List.of(last)));
    }

    @Test
    void replanOnceOnLocatedCharacterConflictAndCheckFinalProse() {
        var gateway = mock(LlmGateway.class);
        String conflict = "{\"conflict\":true,\"rule\":\"绝不饮酒\",\"quote\":\"林舟喝光了酒\"}";
        when(gateway.complete(any(), any())).thenReturn("{\"conception\":\"林舟喝光了酒。\"}", conflict,
                "{\"conception\":\"林舟推开酒杯。\"}", "{\"conflict\":false}", conflict);
        var planner = newPlanner(gateway, null);
        var story = StoryContextEntity.builder().characterProfiles("林舟：绝不饮酒。").chapterCount(1).build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var ctx = new DefaultArmoryFactory.DynamicContext();
        var bible = new MiniArcPlannerService.AuthorBible(MiniArcPlannerService.bibleUnits(story), List.of("U1"), "");
        assertEquals("林舟推开酒杯。", planner.planArc(cmd, ctx, "排戏", 1, bible).conception());
        assertTrue(planner.checkProse(cmd, ctx, bible, "林舟喝光了酒。", 1).contains("绝不饮酒"));
        assertTrue(planner.checkProse(cmd, ctx, bible, "沈青喝光了酒。", 1).isEmpty());
        verify(gateway, times(5)).complete(any(), any());
        assertTrue(ArcConstraintGuard.diagnostic(conflict, "绝不饮酒", "林舟摇头。").contains("未获得"));
    }

    @Test
    void mechanismUsageRequiresEvidenceInThisChapterAndSurvivesMergedCuts() {
        var vo = new StoryVO();
        var features = new StoryVO.StoryFeatures();
        features.setHasCheatMechanism(true);
        features.setCheatMechanismName("照谎银针");
        vo.setFeatures(features);
        String quote = "沈青用照谎银针验出他在说谎。";
        var first = new MiniArcSplitter.CutItem(1, "验谎", "验谎");
        first.setCheatMechanismEvidence(quote);
        var second = new MiniArcSplitter.CutItem(2, "退场", "退场");
        second.setCheatMechanismEvidence(quote);
        var cuts = List.of(first, second);
        var raw = quote + "\n林舟拂袖而去。";
        var summary = ChapterSummaryEntity.builder().chapterNo(2).build();
        MiniArcSummaryService.bindMechanism(vo, summary, MiniArcSplitter.split(raw, cuts, 2, 1).get(1), cuts);
        assertFalse(Boolean.TRUE.equals(summary.getCheatMechanismUsed()));
        MiniArcSummaryService.bindMechanism(vo, summary, MiniArcSplitter.split(raw, cuts, 1, 1).get(0), cuts);
        assertEquals(quote, summary.getCheatMechanismEvidence());
        String longQuote = quote + "桌上的银针指向柜台里侧，掌柜的脸色突然变了，连忙收起账簿。".repeat(2);
        var longSlice = MiniArcSplitter.split(longQuote, List.of(first), 1, 1);
        features.setCheatUsageInterval(1);
        first.setCheatMechanismEvidence(longQuote + "并不存在的原文");
        var verified = ChapterSummaryEntity.builder().chapterNo(1).build();
        MiniArcSummaryService.bindMechanism(vo, verified, longSlice.get(0), List.of(first));
        assertNull(verified.getCheatMechanismUsed());
        assertNull(verified.getCheatMechanismEvidence());
        first.setCheatMechanismEvidence(longQuote);
        MiniArcSummaryService.bindMechanism(vo, verified, longSlice.get(0), List.of(first));
        assertEquals(Boolean.TRUE, verified.getCheatMechanismUsed());
        assertTrue(longQuote.startsWith(verified.getCheatMechanismEvidence()));
    }

    @Test
    void independentAudienceAndExplicitMechanismReachPlanningAndWriting() {
        var planner = new MiniArcPlannerService();
        var ctx = new DefaultArmoryFactory.DynamicContext();
        var story = StoryContextEntity.builder().targetAudience("喜欢考据的成年行业读者").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var features = new StoryVO.StoryFeatures();
        features.setHasCheatMechanism(true);
        features.setCheatMechanismName("照谎银针");
        cmd.getStoryVO().setFeatures(features);
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(5).cheatMechanismUsed(true).build(),
                ChapterSummaryEntity.builder().chapterNo(6).cheatMechanismUsed(false).build());
        var bible = new MiniArcPlannerService.AuthorBible(List.of(), List.of(), "");
        for (int interval : List.of(1, 3, 0, -1)) {
            features.setHasCheatMechanism(interval >= 0);
            features.setCheatUsageInterval(interval < 1 ? null : interval);
            String plan = planner.buildPlanPrompt(cmd, ctx, history, 7, 2, bible);
            String writer = planner.buildWriterPrompt(cmd, ctx, history, 7, 2, bible,
                    new MiniArcPlannerService.MaterialSelection(List.of(), List.of(), false),
                    new MiniArcPlannerService.ArcIdea("", "掌柜查货", List.of()), "");
            for (String text : List.of(plan, writer)) {
                assertTrue(text.contains("喜欢考据的成年行业读者"));
                assertEquals(interval >= 0, text.contains("照谎银针"));
                assertEquals(interval == 1, text.contains("建议每章自然体现"));
                assertEquals(interval == 3, text.contains("建议每 3 章左右自然体现一次"));
                assertEquals(interval >= 0, text.contains("上次确认在第 5 章"));
                assertFalse(text.contains("最迟第") || text.contains("本幕开篇即须体现") || text.contains("每章至少"));
                assertEquals(interval == 0, text.contains("按剧情需要自然体现"));
            }
        }
    }

    @Test
    void exactShortNamesAndIdentifiersPreserveBoundariesAndStopWords() throws Exception {
        var repo = mock(IStoryRepository.class);
        Path dir = Path.of("short-query");
        when(repo.readChapter(dir, 1)).thenReturn(ChapterContentEntity.builder()
                .content("墨印有三道鱼尾纹。编号AB-38。").build());
        when(repo.readChapter(dir, 2)).thenReturn(ChapterContentEntity.builder()
                .content("这里的编号是AB-389，什么都没有。").build());
        var lookup = HistoryManuscriptLookupService.load(repo, dir, 3, null);
        for (String q : List.of("墨印", "AB-38")) {
            var found = lookup.search(q, 5, 1000);
            assertEquals(1, found.size());
            assertTrue(found.get(0).text().contains("三道鱼尾纹"));
        }
        for (String q : List.of("什么", "AB", "墨印无关词")) assertTrue(lookup.search(q, 5, 1000).isEmpty());
        var gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn("{\"ids\":[\"C1\"]}");
        var planner = newPlanner(gateway, null);
        var command = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder().build())
                .storyVO(new StoryVO()).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().storyDir(dir).build();
        var idea = new MiniArcPlannerService.ArcIdea("", "辨认墨印的真伪", List.of("墨印"));
        var result = planner.selectMaterials(command, ctx, List.of(), lookup, idea, 3, List.of(), null);
        assertEquals(1, result.selectedPassages().size());
        assertTrue(result.selectedPassages().get(0).text().contains("三道鱼尾纹"));
    }

    @Test
    void prepareAuthorBibleRescreensWhenCrossingOutlineStage() {
        var gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any(LlmCall.class)))
                .thenReturn("{\"visibleIds\":[\"U1\"]}", "{\"visibleIds\":[\"U1\",\"U2\"]}");
        var planner = newPlanner(gateway, null);
        var story = StoryContextEntity.builder().theme("都市")
                .worldSetting("江南弄堂童年。硅谷算力争霸。")
                .chapterGoal("1-20章（童年）：弄堂日常；21-50章（中学）：结识苏星河").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().usedPromptMap(new java.util.HashMap<>()).build();

        var first = planner.prepareAuthorBible(cmd, ctx, List.of(), 1, ctx.getUsedPromptMap());
        assertEquals(List.of("U1"), first.visibleIds());

        var arcEndCh5 = ChapterSummaryEntity.builder().chapterNo(5)
                .arcReview(ArcReview.builder().startChapter(1)
                        .bibleUnitIds(first.visibleIds()).bibleSourceHash(first.sourceHash()).build()).build();
        var sameStage = planner.prepareAuthorBible(cmd, ctx, List.of(arcEndCh5), 6, ctx.getUsedPromptMap());
        assertEquals(List.of("U1"), sameStage.visibleIds(), "同一大纲阶段内复用缓存不重筛");
        verify(gateway, times(1)).complete(any(), any());

        var arcEndCh20 = ChapterSummaryEntity.builder().chapterNo(20)
                .arcReview(ArcReview.builder().startChapter(6)
                        .bibleUnitIds(sameStage.visibleIds()).bibleSourceHash(sameStage.sourceHash()).build()).build();
        var nextStage = planner.prepareAuthorBible(cmd, ctx, List.of(arcEndCh5, arcEndCh20), 21, ctx.getUsedPromptMap());
        assertEquals(List.of("U1", "U2"), nextStage.visibleIds(), "跨入新大纲阶段自动重筛解锁新阶段设定");
        var captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(gateway, times(2)).complete(any(), captor.capture());
        assertTrue(captor.getAllValues().get(1).getUserPrompt().contains("结识苏星河"),
                "重筛应携带作者大纲参考段原文供模型判断可见范围");
        assertTrue(captor.getAllValues().get(1).getUserPrompt().contains("作者大纲参考段："),
                "仅按章号选段时底稿筛选改称作者大纲参考段");
    }

    @Test
    void rangeSearchIsolatesIdfFromOutsideChaptersAndKeepsGlobalSearchUntouched() throws Exception {
        var repo = mock(IStoryRepository.class);
        Path dir = Path.of("range-idf");
        when(repo.readChapter(dir, 10)).thenReturn(ChapterContentEntity.builder().chapterNo(10)
                .content("四月中旬，期中考试前一两天，老师在黑板角落写下温习清单，众人抄进练习本。").build());
        when(repo.readChapter(dir, 11)).thenReturn(ChapterContentEntity.builder().chapterNo(11)
                .content("放学后大家把算术题对了一遍，天色擦黑才各自背书包回家。").build());
        var baseLookup = HistoryManuscriptLookupService.load(repo, dir, 12, null);
        // 仅用第 10-11 章计算基准结果
        var baseline = baseLookup.searchInChapterRange("期中考试 算术题", 8, 4000, 10, 11);
        assertEquals(2, baseline.size());

        // 区间外（1-9 章）灌入大量相同词条，验证区间内得分与结果完全一致
        for (int ch = 1; ch <= 9; ch++) {
            when(repo.readChapter(dir, ch)).thenReturn(ChapterContentEntity.builder().chapterNo(ch)
                    .content("第" + ch + "章多次提到期中考试与四月中旬的温习清单，整段都围绕期中考试展开。").build());
        }
        var fullLookup = HistoryManuscriptLookupService.load(repo, dir, 12, null);
        var scoped = fullLookup.searchInChapterRange("期中考试 算术题", 8, 4000, 10, 11);
        assertEquals(baseline, scoped, "区间外同词章节不得改变区间内 IDF 权重、得分与窗口顺序");
        var global = fullLookup.search("期中考试 算术题", 8, 4000);
        assertTrue(global.stream().anyMatch(p -> p.chapterNo() < 10), "原全局 search 行为保持不变");
    }

    @Test
    void compactTimelineDoesNotTradeAnAdmittedIdentityForNewlyAffordableProgress() throws Exception {
        var planner = new MiniArcPlannerService();
        var budget = new PromptBudgetProperties();
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", budget);
        var story = StoryContextEntity.builder().chapterGoal("1-100章：宋知渔回乡").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var ctx = new DefaultArmoryFactory.DynamicContext();
        var facts = List.of(new BibleFact("宋知渔身份", "IDENTITY", "实验小学学生", 1, null, "MODEL", "1-2"));
        var history = new ArrayList<ChapterSummaryEntity>();
        for (int i = 1; i <= 6; i++) {
            history.add(ChapterSummaryEntity.builder().chapterNo(i).timePoint("六月第" + i + "天放学后").build());
        }
        String result = "六月底举行期中考试，宋知渔放学后带错题本回去认真准备明天的数学考试。";
        history.get(5).setArcReview(ArcReview.builder().startChapter(6).result(result)
                .progress(List.of(ArcProgress.builder().outcome("两校联合训练" + "比赛安排".repeat(27)).build())).build());
        var repository = mock(IStoryRepository.class);
        Path dir = Path.of("identity-budget");
        when(repository.readChapter(dir, 6)).thenReturn(ChapterContentEntity.builder().content(result).build());
        var lookup = HistoryManuscriptLookupService.load(repository, dir, 7, null);

        // 原来只够放身份，精简时间后刚好够放重要经历，但两者不能同时放下。
        int withProgress = planner.buildPlanPrompt(cmd, ctx, history, 7, 2, null, List.of()).length();
        budget.setPlanPrefixChars(withProgress - 40);
        String baseline = planner.buildPlanPrompt(cmd, ctx, history, 7, 2, null, facts);
        assertTrue(baseline.contains("实验小学学生"));
        assertFalse(baseline.contains("两校联合训练"));
        String compact = planner.buildPlanPrompt(cmd, ctx, history, 7, 2, null, facts, lookup);
        assertTrue(compact.contains("实验小学学生"));
        assertFalse(compact.contains("六月第1天放学后"));
        assertTrue(compact.length() <= budget.getPlanPrefixChars());

        history.get(3).setTimePoint("小学三年级");
        budget.setPlanPrefixChars(8000);
        for (String prompt : List.of(planner.buildPlanPrompt(cmd, ctx, history, 7, 2, null, facts),
                planner.buildPlanPrompt(cmd, ctx, history, 7, 2, null, facts, lookup))) {
            assertShownOnce(prompt, "小学三年级（第4章确立）");
            assertShownOnce(prompt, "当前精确周岁未定");
            assertTrue(prompt.contains("实验小学学生"), prompt);
        }
    }

    @Test
    void planTimelineKeepsNewestOccurrenceAcrossArcBoundary() {
        var history = List.of(
                ChapterSummaryEntity.builder().chapterNo(1).timePoint("2002年").build(),
                ChapterSummaryEntity.builder().chapterNo(2).timePoint("六月底").build(),
                ChapterSummaryEntity.builder().chapterNo(3).timePoint("六月底").build());
        assertEquals("第1章 2002年 → 第3章 六月底", MiniArcClock.planTimeline(history, 4, 3));
        assertEquals("第1章 2002年", MiniArcClock.planTimeline(history, 5, 4));
    }

    @Test
    void correctionRequiresNonBlankAnchor() {
        var raw = new MiniArcPlannerService.ArcIdea("今天", "放学后 父亲带着孩子逛街买鞋。", List.of());
        String quote = "期中考试只剩两天";
        var passage = new HistoryManuscriptLookupService.Passage(1, 0, quote.length(), 1, 1, quote, 1);
        var source = new MiniArcPlannerService.Candidate("C1", "ORIGINAL", 1, "第1章", quote, 1, passage);
        var correction = new MiniArcPlannerService.CorrectionItem("conception", " ", "，他决定退学，", "C1", quote);
        var selection = new MiniArcPlannerService.MaterialSelection(List.of(source), List.of(), true,
                List.of(correction), List.of(), Map.of("C1", new MiniArcPlannerService.CandidateVisibility(quote, "")));
        var result = MiniArcPlannerService.evaluateCorrections(raw, selection, "", 3);
        assertTrue(result.evidence().isEmpty());
        assertEquals(1, result.rejected().size());
    }

    @Test
    void planTimelineKeepsLatestYearGradeAndPrevArcOnlyWithoutBorrowingOlderArc() {
        var history = List.of(
                ChapterSummaryEntity.builder().chapterNo(1).timePoint("2002年秋").build(),
                ChapterSummaryEntity.builder().chapterNo(4).timePoint("2002年10月").build(),
                ChapterSummaryEntity.builder().chapterNo(12).timePoint("三年级竞赛组集训").build(),
                ChapterSummaryEntity.builder().chapterNo(15).timePoint("高年级教材自学").build(),
                ChapterSummaryEntity.builder().chapterNo(23).timePoint("三年级下学期").build(),
                ChapterSummaryEntity.builder().chapterNo(30).timePoint("六月底").build());
        // 上幕为 31-32 章（无时间节点）：仅展示最近明确年份和学段，不借用第 30 章作为上幕节点
        assertEquals("第4章 2002年10月 → 第23章 三年级下学期",
                MiniArcClock.planTimeline(history, 33, 31));
        // 上幕为 29-30 章（有第 30 章六月底）：带入上幕末条
        assertEquals("第4章 2002年10月 → 第23章 三年级下学期 → 第30章 六月底",
                MiniArcClock.planTimeline(history, 31, 29));
        // 竞赛组与教材语境不被误识别为学籍
        assertFalse(MiniArcClock.isExplicitSchoolGrade("三年级竞赛组集训"));
        assertFalse(MiniArcClock.isExplicitSchoolGrade("高年级教材自学"));
        assertTrue(MiniArcClock.isExplicitSchoolGrade("三年级下学期"));
    }

    @Test
    void planPromptPrevArcExcerptRespectsTwoStepBudgetDialogueQuotesAndFallback() throws Exception {
        var repo = mock(IStoryRepository.class);
        Path dir = Path.of("plan-excerpt");
        String ch2 = "“整段都是对白开头，应当跳过。”\n\n"
                + "四月中旬，老师笑问「准备好了吗？」随后拍了拍黑板。第二句不应并入较早章首句。";
        String ch3 = "次日清晨，班长喊道“明天就期中考试！”大家立刻收起课本。紧接着开始默写公式。\n\n"
                + "傍晚放学时，陆瑾瑜把错题本放进书包，准备回家复习。这是末段第二句，在额度充足时应保留全文。";
        when(repo.readChapter(dir, 2)).thenReturn(ChapterContentEntity.builder().chapterNo(2).content(ch2).build());
        when(repo.readChapter(dir, 3)).thenReturn(ChapterContentEntity.builder().chapterNo(3).content(ch3).build());
        var lookup = HistoryManuscriptLookupService.load(repo, dir, 4, null);

        var story = StoryContextEntity.builder().theme("都市").chapterGoal("1-20章：期中复习与考试").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var history = List.of(
                ChapterSummaryEntity.builder().chapterNo(1).timePoint("2002年10月").build(),
                ChapterSummaryEntity.builder().chapterNo(2).timePoint("三年级下学期").build(),
                ChapterSummaryEntity.builder().chapterNo(3).title("考前")
                        .arcReview(ArcReview.builder().startChapter(2)
                                .result("四月中旬期中考试临近，陆瑾瑜收好错题本回家复习。")
                                .progress(List.of(ArcProgress.builder().outlineRef("期中复习")
                                        .outcome("整理完所有错题准备应考").chapterNo(3).build()))
                                .build()).build());

        var planner = new MiniArcPlannerService();
        var budget = new PromptBudgetProperties();
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", budget);
        var ctx = DefaultArmoryFactory.DynamicContext.builder().usedPromptMap(new java.util.HashMap<>()).build();

        // 1. 充足预算（>800 剩余）：包含较早章首句（不截断直角引号内问号）、末章末段全文、按章段升序、且位于排戏任务前
        budget.setPlanPrefixChars(10000);
        String fullPlan = planner.buildPlanPrompt(cmd, ctx, history, 4, 2, null, List.of(), lookup);
        assertTrue(fullPlan.contains("【上一幕正文节选，按原章段顺序】"));
        assertFalse(fullPlan.contains("整段都是对白开头"), "段首对白应跳过");
        assertTrue(fullPlan.contains("2.2 四月中旬，老师笑问「准备好了吗？」随后拍了拍黑板。"), fullPlan);
        assertFalse(fullPlan.contains("第二句不应并入较早章首句"));
        assertTrue(fullPlan.contains("3.1 次日清晨，班长喊道“明天就期中考试！”大家立刻收起课本。"), fullPlan);
        assertTrue(fullPlan.contains("这是末段第二句，在额度充足时应保留全文。"), "末段放得下时保留全文");
        assertTrue(fullPlan.indexOf("2.2 ") < fullPlan.indexOf("3.1 "));
        assertTrue(fullPlan.indexOf("3.1 ") < fullPlan.indexOf("3.2 "));
        assertTrue(fullPlan.indexOf("【上一幕正文节选") < fullPlan.indexOf("前几幕花了多少篇幅"));

        // 2. 无 lookup 旧重载输出保持原行为，不带节选块
        String legacyPlan = planner.buildPlanPrompt(cmd, ctx, history, 4, 2, null, List.of());
        assertFalse(legacyPlan.contains("【上一幕正文节选"));

        // 3. 剩余预算 = 0 / 只够标题 / 剩余约 80 字（只放得下部分句）：绝不挤掉原有非必选块（如重要经历）
        // 准入时保留两个块间空行及空格调、语气，不能用合并后的消息反推节选余量。
        int baseLen = legacyPlan.length() + "\n\n。格调：。语气：。".length();
        budget.setPlanPrefixChars(baseLen);
        String zeroLeft = planner.buildPlanPrompt(cmd, ctx, history, 4, 2, null, List.of(), lookup);
        assertTrue(zeroLeft.contains("整理完所有错题准备应考"), "不能为了节选挤掉原有块");
        assertFalse(zeroLeft.contains("【上一幕正文节选"), "剩余预算为 0 时省略整块");

        budget.setPlanPrefixChars(baseLen + 18); // 只够标题放不下任何一句
        String headingOnly = planner.buildPlanPrompt(cmd, ctx, history, 4, 2, null, List.of(), lookup);
        assertFalse(headingOnly.contains("【上一幕正文节选"), "只够标题时省略整块");

        budget.setPlanPrefixChars(baseLen + 80); // 78字额度：放得下标题(16)+2.2首句(30)+3.2首句(28)=76，放不下3.2全文(97)
        String partial = planner.buildPlanPrompt(cmd, ctx, history, 4, 2, null, List.of(), lookup);
        assertTrue(partial.contains("【上一幕正文节选"));
        assertTrue(partial.contains("整理完所有错题准备应考"));
        assertTrue(partial.length() <= baseLen + 80);
        assertTrue(partial.contains("3.2 傍晚放学时，陆瑾瑜把错题本放进书包，准备回家复习。"), "末段放不下全文时应退化为首句");
        assertFalse(partial.contains("这是末段第二句，在额度充足时应保留全文。"), "紧凑剩余预算下末段不应保留全文");

        // 3b. 剩余预算超过 800 时，节选块仍严格受 800 字符封顶
        var longCh3 = "傍晚放学时，陆瑾瑜把错题本放进书包，准备回家复习。" + "他在灯下把每一道应用题的算式重新演算了一遍。".repeat(45);
        when(repo.readChapter(dir, 3)).thenReturn(ChapterContentEntity.builder().chapterNo(3).content(longCh3).build());
        var longLookup = HistoryManuscriptLookupService.load(repo, dir, 4, null);
        budget.setPlanPrefixChars(10000);
        String capped = planner.buildPlanPrompt(cmd, ctx, history, 4, 2, null, List.of(), longLookup);
        int excerptStart = capped.indexOf("【上一幕正文节选，按原章段顺序】");
        int taskStart = capped.indexOf("\n\n前几幕花了多少篇幅");
        assertTrue(excerptStart >= 0 && taskStart > excerptStart);
        assertTrue(taskStart - excerptStart <= 800, "剩余预算超过 800 时节选块仍须封顶 800 字符");

        // 4. 上幕 result 为空或缺少合法边界时走原输入
        var emptyResultHistory = List.of(ChapterSummaryEntity.builder().chapterNo(3)
                .arcReview(ArcReview.builder().startChapter(2).result("").build()).build());
        budget.setPlanPrefixChars(10000);
        assertFalse(planner.buildPlanPrompt(cmd, ctx, emptyResultHistory, 4, 2, null, List.of(), lookup)
                .contains("【上一幕正文节选"));

        // 5. 英文直引号内句末标点不提前截断
        assertEquals("他喊了一声\"别动！\"转身推开门。",
                MiniArcPlannerService.firstNarrativeSentence("他喊了一声\"别动！\"转身推开门。后面还有一句。"));
    }

    @Test
    void selectionCorrectionsParseTolerantlyAndEnforceVisibilityUniquenessAndLengthGuards() {
        // 1. 畸形 corrections 不拖累合法 ids
        var malformed = MiniArcPlannerService.readSelection("{\"ids\":[\"C1\",\"B1\"],\"corrections\":\"不是数组\"}");
        assertEquals(List.of("C1", "B1"), malformed.getIds());
        assertTrue(malformed.getCorrections().isEmpty());
        assertEquals(1, malformed.getMalformedCorrections().size());

        var mixed = MiniArcPlannerService.readSelection("""
                {"ids":["C1"],"corrections":[
                  {"field":"conception","original":"错误","sourceId":"C1"},
                  {"field":"conception","original":"大班","replacement":"小学","sourceId":"C1","quote":"二年级"}
                ]}""");
        assertEquals(1, mixed.getCorrections().size());
        assertEquals(1, mixed.getMalformedCorrections().size());

        // 2. 校验短片段、B 项/非正文 C 项拒收、交叠弃用、占比与净增长护栏、短 when 允许整体替换
        var passage = new HistoryManuscriptLookupService.Passage(3, 0, 24, 37, 38,
                "他九月直接插班进了二年级，班主任安排了前排座位。", 5.0);
        var c1 = new MiniArcPlannerService.Candidate("C1", "ORIGINAL", 3, "此前正文原文 · 第3章", passage.text(), 5.0, passage);
        var authorC2 = new MiniArcPlannerService.Candidate("C2", "AUTHOR", null, "作者资料", "直接插班进了二年级", 3.0, null);
        var rawIdea = new MiniArcPlannerService.ArcIdea("幼儿园开学头一周",
                "沈清欢瞪他一眼“你才上幼儿园大班”。随后两人一起核对糖藕账本，准备明早去街口出摊。重复词和重复词都在这里。",
                List.of("二年级"));

        var corrections = List.of(
                // 合法短修正
                new MiniArcPlannerService.CorrectionItem("conception", "“你才上幼儿园大班”", "", "C1", "直接插班进了二年级"),
                // 非法：引用 B 项
                new MiniArcPlannerService.CorrectionItem("conception", "糖藕账本", "算术本", "B1", "糖藕"),
                // 非法：引用 AUTHOR 候选（passage == null）
                new MiniArcPlannerService.CorrectionItem("conception", "街口出摊", "家里看书", "C2", "直接插班进了二年级"),
                // 非法：原句不唯一
                new MiniArcPlannerService.CorrectionItem("conception", "重复词", "新词", "C1", "直接插班进了二年级"),
                // 非法：单条净增长超过 15
                new MiniArcPlannerService.CorrectionItem("conception", "出摊", "去城东大集市开一家很大的正式早点铺子并雇伙计", "C1", "直接插班进了二年级"),
                // 合法：短 when 允许整体中性化
                new MiniArcPlannerService.CorrectionItem("when", "幼儿园开学头一周", "开学头一周", "C1", "直接插班进了二年级"));

        var sel = new MiniArcPlannerService.MaterialSelection(List.of(c1, authorC2), List.of(), true,
                corrections, List.of(), Map.of("C1", new MiniArcPlannerService.CandidateVisibility(passage.text(), "")));
        var decision = MiniArcPlannerService.evaluateCorrections(rawIdea, sel, "", 17);
        assertEquals(2, decision.evidence().size());
        assertEquals(4, decision.rejected().size());
        org.junit.jupiter.api.Assertions.assertSame(rawIdea, decision.effectiveIdea());

        // 3. 同字段交叠片段一起弃用
        var overlapSel = new MiniArcPlannerService.MaterialSelection(List.of(c1), List.of(), true,
                List.of(
                        new MiniArcPlannerService.CorrectionItem("conception", "沈清欢瞪他一眼", "沈清欢看他", "C1", "直接插班进了二年级"),
                        new MiniArcPlannerService.CorrectionItem("conception", "瞪他一眼“你才上幼儿园大班”", "笑了笑", "C1", "直接插班进了二年级")),
                List.of(), Map.of());
        var overlapDecision = MiniArcPlannerService.evaluateCorrections(rawIdea, overlapSel, "", 17);
        assertTrue(overlapDecision.evidence().isEmpty());
        assertEquals(2, overlapDecision.rejected().size());
    }

    @Test
    void writerKeepsIdeaAndDeliversFoldedEvidenceWithoutAnotherModelCall() {
        var story = StoryContextEntity.builder()
                .theme("都市").characterProfiles("沈清欢：绝不撒谎，从不私自改账。").worldSetting("巷口安静。幕后黑手是顾砚。").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var units = MiniArcPlannerService.bibleUnits(story);
        var visibleIds = units.stream().filter(u -> !u.text().contains("顾砚")).map(MiniArcPlannerService.BibleUnit::id).toList();
        var bible = new MiniArcPlannerService.AuthorBible(units, visibleIds, "hash");

        // 尾文折叠场景：C1 后缀超过 200 字已折叠进 prevTail，quote 位于折叠后缀中
        String prefix = "上午在学校报名登记完信息。";
        String foldedTail = "老师核对完户籍册后说他直接插班进了二年级，班里同学都很照顾他，放学后由姐姐带着沿老弄堂回家。"
                + "沿途街坊笑着打招呼，空气里飘着刚出锅的葱油饼香气，两人在巷口停下整理书包。".repeat(6);
        String fullText = prefix + "\n" + foldedTail;
        var p1 = new HistoryManuscriptLookupService.Passage(16, 0, fullText.length(), 1, 2, fullText, 5.0);
        var c1 = new MiniArcPlannerService.Candidate("C1", "ORIGINAL", 16, "此前正文原文 · 第16章", fullText, 5.0, p1);
        var rawIdea = new MiniArcPlannerService.ArcIdea("次日",
                "沈清欢瞪他一眼“你才上幼儿园大班”。两人准备一起去书店买练习册，顺便给家里捎两斤糖藕。", List.of());
        var corr = new MiniArcPlannerService.CorrectionItem("conception", "“你才上幼儿园大班”", "", "C1", "直接插班进了二年级");
        var selection = new MiniArcPlannerService.MaterialSelection(List.of(c1), List.of(), true,
                List.of(corr), List.of(), Map.of("C1", new MiniArcPlannerService.CandidateVisibility(prefix, "\n" + foldedTail)));

        var gateway = mock(LlmGateway.class);
        var planner = newPlanner(gateway, null);
        var ctx = DefaultArmoryFactory.DynamicContext.builder().usedPromptMap(new java.util.HashMap<>()).build();
        var handover = planner.prepareWriterHandover(cmd, ctx, List.of(), 17, 2, bible, selection, rawIdea, foldedTail, List.of());
        org.junit.jupiter.api.Assertions.assertSame(rawIdea, handover.effectiveIdea());
        assertEquals(1, handover.decision().evidence().size());
        assertTrue(handover.writerPrompt().contains(rawIdea.conception()));
        assertTrue(handover.writerPrompt().contains("直接插班进了二年级"));
        verify(gateway, never()).complete(any(), any());

        // 反证优先保留，模型建议中的未公开姓名绝不移入构想。
        var overlap = new HistoryManuscriptLookupService.Passage(16, 0, prefix.length(), 1, 1, prefix, 6.0);
        var first = new MiniArcPlannerService.Candidate("C2", "ORIGINAL", 16, "第16章", prefix, 6.0, overlap);
        var advice = new MiniArcPlannerService.CorrectionItem("conception", "“你才上幼儿园大班”", "顾砚", "C1", "直接插班进了二年级");
        var ordered = new MiniArcPlannerService.MaterialSelection(List.of(first, c1), List.of(), true,
                List.of(advice), List.of(), Map.of("C1", new MiniArcPlannerService.CandidateVisibility(fullText, "")));
        var result = planner.prepareWriterHandover(cmd, ctx, List.of(), 17, 2, bible, ordered, rawIdea, "", List.of());
        assertTrue(result.writerPrompt().contains("直接插班进了二年级"));
        assertFalse(result.writerPrompt().contains("顾砚"));
        org.junit.jupiter.api.Assertions.assertSame(rawIdea, result.effectiveIdea());
        verify(gateway, never()).complete(any(), any());

        // 反证被预算裁掉时不记录为已送达
        String bigOrig = "直接插班进了二年级。" + "这段很长的第三章旧正文超出了写手剩余预算。".repeat(30);
        var p3 = new HistoryManuscriptLookupService.Passage(3, 0, bigOrig.length(), 1, 1, bigOrig, 5.0);
        var c3 = new MiniArcPlannerService.Candidate("C1", "ORIGINAL", 3, "此前正文原文 · 第3章", bigOrig, 5.0, p3);
        var budgetSel = new MiniArcPlannerService.MaterialSelection(List.of(c3), List.of(), true,
                List.of(corr), List.of(), Map.of("C1", new MiniArcPlannerService.CandidateVisibility(bigOrig, "")));
        var plannerTight = new MiniArcPlannerService();
        var tightBudget = new PromptBudgetProperties();
        String basePrompt = plannerTight.buildWriterPrompt(cmd, new DefaultArmoryFactory.DynamicContext(),
                List.of(), 17, 2, bible, new MiniArcPlannerService.MaterialSelection(List.of(), List.of(), true), rawIdea, "");
        tightBudget.setTotalPrefixChars(basePrompt.length() + 50); // 放不下 600 字的 c3
        ReflectionTestUtils.setField(plannerTight, "promptBudgetProperties", tightBudget);
        var tightHandover = plannerTight.prepareWriterHandover(cmd, new DefaultArmoryFactory.DynamicContext(),
                List.of(), 17, 2, bible, budgetSel, rawIdea, "", List.of());
        assertTrue(tightHandover.decision().evidence().isEmpty());
        assertTrue(tightHandover.decision().rejected().get(0).reason().contains("未能在预算内完整送达"));
        assertTrue(tightHandover.writerPrompt().contains("幼儿园大班"));
    }

    @Test
    void openingUsesOnlyRemainingBudgetOnFirstArcAndDoesNotChangeTheBible() {
        var cmd = ArmoryCommandEntity.builder().storyVO(new StoryVO())
                .storyContextEntity(StoryContextEntity.builder().theme("都市").worldSetting("旧弄堂。").build()).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().usedPromptMap(new java.util.HashMap<>()).build();
        var planner = new MiniArcPlannerService();
        var bible = new MiniArcPlannerService.AuthorBible(MiniArcPlannerService.bibleUnits(cmd.getStoryContextEntity()), List.of("U1"), "hash");
        var idea = new MiniArcPlannerService.ArcIdea("清晨", "弄堂里相遇。", List.of());
        var selection = new MiniArcPlannerService.MaterialSelection(List.of(), List.of(), false);
        java.util.function.IntFunction<String> plan = n -> planner.buildPlanPrompt(cmd, ctx, List.of(), n, 3, bible);
        java.util.function.IntFunction<String> write = n -> planner.prepareWriterHandover(
                cmd, ctx, List.of(), n, 3, bible, selection, idea, "", List.of()).writerPrompt();
        String p = plan.apply(1), w = write.apply(1), p2 = plan.apply(4), w2 = write.apply(4);
        cmd.setOpeningNotes("  ");
        assertEquals(p, plan.apply(1));
        assertEquals(w, write.apply(1));
        String notes = "2002年，四岁。父亲只称陆师傅，母亲姓许。";
        cmd.setOpeningNotes(notes);
        String extra = "【开篇设定】\n" + notes + "\n\n";
        assertEquals(p, plan.apply(1).replace(extra, ""));
        assertEquals(p.length() + extra.length(), plan.apply(1).length());
        assertEquals(w.replace("【眼前构想】", extra + "【眼前构想】"), write.apply(1));
        assertEquals(p2, plan.apply(4));
        assertEquals(w2, write.apply(4));
        assertEquals(List.of("U1"), bible.visibleIds());
        var budget = new PromptBudgetProperties();
        budget.setPlanPrefixChars(p.length() + extra.length() - 1);
        budget.setTotalPrefixChars(w.length() + extra.length() - 1);
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", budget);
        assertEquals(p, plan.apply(1));
        assertEquals(w, write.apply(1));
    }

    @Test
    void planReceivesCurrentStatusFactsAndSupersedesOutdatedGradeWithoutBloatingBudget() {
        var planner = new MiniArcPlannerService();
        var budget = new PromptBudgetProperties();
        budget.setPlanPrefixChars(8000);
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", budget);

        var story = StoryContextEntity.builder()
                .theme("都市重生")
                .protagonist("陆瑾瑜，前世科技公司创始人，重回2002年。")
                .chapterGoal("""
                        1-45章（2002年—2008年｜4岁至小学中期）：搬家安顿；与青梅沈清欢分桂花糕、在2008年奥运蝉鸣下许下童年约定。
                        46-95章（2009年—2013年夏｜小学高年级至初中毕业）：西街小学考场初遇宋知渔。
                        """).build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var ctx = new DefaultArmoryFactory.DynamicContext();

        var ch3 = ChapterSummaryEntity.builder().chapterNo(3).title("搬家")
                .summary("一家人搬入东站陈婆子平房，陆瑾瑜插班二年级。").contentLength(2200)
                .arcReview(ArcReview.builder().startChapter(1).result("搬入东站陈婆子平房，陆瑾瑜插班读二年级。").build()).build();
        var ch4 = ChapterSummaryEntity.builder().chapterNo(4).title("小菜棚")
                .timePoint("2002年10月").timePointEvidence("2002年10月").timePointScope("PENDING").build();
        var ch16 = ChapterSummaryEntity.builder().chapterNo(16).title("亲戚那本")
                .timePoint("入冬后").timePointEvidence("入冬后").timePointScope("PENDING")
                .arcReview(ArcReview.builder().startChapter(15).result("孙师傅答应试用赊账宽限方案一个月，李秀娟催陆瑾瑜写作业。").build()).build();

        List<BibleFact> activeFacts = List.of(
                new BibleFact("陆建军一家的住址", "HOME", "东站陈婆子旧平房", 3, null, "MODEL", "3-1"),
                new BibleFact("陆建军与李秀娟的就业状态", "IDENTITY", "纺织厂改制后双双下岗", 3, null, "MODEL", "3-2"),
                new BibleFact("陆瑾瑜的年级", "IDENTITY", "二年级插班生", 3, null, "MODEL", "3-3"),
                new BibleFact("孙陆汽配铺稳定客赊账宽限试行", "AGREEMENT", "稳定客宽限到月初五，试行一个月", 16, null, "MODEL", "16-3"),
                new BibleFact("无关远方船票", "ASSET", "海南码头渡船旧票", 2, null, "MODEL", "2-9"));

        // 1. 第 17 章排戏：固定拿到住址、父母就业、主角二年级，以及近期/相关的赊账约定，不带入无关旧票
        String plan17 = planner.buildPlanPrompt(cmd, ctx, List.of(ch3, ch4, ch16), 17, 3, null, activeFacts);
        assertTrue(plan17.length() <= 8000);
        assertTrue(plan17.contains("陆瑾瑜的年级：二年级插班生（第3章）"), plan17);
        assertTrue(plan17.contains("陆建军一家的住址：东站陈婆子旧平房（第3章）"), plan17);
        assertTrue(plan17.contains("陆建军与李秀娟的就业状态：纺织厂改制后双双下岗（第3章）"), plan17);
        assertTrue(plan17.contains("孙陆汽配铺稳定客赊账宽限试行"), plan17);
        assertFalse(plan17.contains("无关远方船票"), "完全无关的旧资产不得盲目塞入排戏");

        // 2. 第 23 章确立三年级下学期后，第 46 章排戏：
        //    - 识别人物仍处小学三年级（未达46-95章“小学高年级至初中”门槛），触发 BEHIND 阶段过渡，不硬套2009年；
        //    - 剔除第 3 章已过期的“二年级插班生”，不回流；
        //    - 旧摘要没有显式完成记录，阶段目标留待核实。
        var ch23 = ChapterSummaryEntity.builder().chapterNo(23).title("第二个学生")
                .timePoint("三年级下学期").timePointEvidence("三年级下学期").timePointScope("PENDING").build();
        var ch45 = ChapterSummaryEntity.builder().chapterNo(45).title("学期收尾")
                .summary("五班卡点纸传阅两周，学期收尾。").contentLength(1900)
                .arcReview(ArcReview.builder().startChapter(44).result("五班卡点纸传阅收尾，学期结束。").build()).build();

        String plan46 = planner.buildPlanPrompt(cmd, ctx, List.of(ch3, ch4, ch16, ch23, ch45), 46, 3, null, activeFacts);
        assertTrue(plan46.length() <= 8000);
        assertTrue(plan46.contains("【当前实写所处大纲段（第1-45章）】"), plan46);
        assertTrue(plan46.contains("【后续待跃迁目标段（第46-95章，尚未进入）】"), plan46);
        assertTrue(plan46.contains("【当前阶段实际进度核对】"), plan46);
        assertFalse(plan46.contains("已完成关键事件：搬家安顿"), plan46);
        assertFalse(plan46.contains("尚未核实目标"), plan46);
        assertShownOnce(plan46, "奥运蝉鸣下许下童年约定");
        assertShownOnce(plan46, "三年级下学期（第23章确立");
        assertTrue(plan46.contains("最近确认的学段尚未达到第46-95章段起点"), plan46);
        assertFalse(plan46.contains("二年级插班生"), "第23章升三年级后，第3章旧二年级事实不得再回流至排戏");
    }

    @Test
    void chapterOnlyOutlineIsAuthorReferenceWhileEvidenceKeepsCurrentStageWording() {
        var planner = new MiniArcPlannerService();
        var ctx = new DefaultArmoryFactory.DynamicContext();
        String outline = """
                1-10章（2002年—2004年｜小学低年级）：江南旧弄堂苏醒；买旧自行车。
                11-40章（2005年—2017年｜小学高年级至初中）：进入重点小学；参加奥数。
                41-50章（2018年—2020年｜高一）：高中开学；数学竞赛。
                """;
        var story = StoryContextEntity.builder().protagonist("陆瑾瑜").chapterGoal(outline).build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();

        // 1. 新书无历史：只展示作者大纲参考段，不称人物已在高一
        String newBook = planner.buildPlanPrompt(cmd, ctx, List.of(), 1, 2);
        assertTrue(newBook.contains("【作者大纲参考段原文】"), newBook);
        assertTrue(newBook.contains("江南旧弄堂苏醒"), newBook);
        assertFalse(newBook.contains("当前所处阶段"), newBook);
        assertFalse(newBook.contains("成长阶段：高一"), newBook);

        // 2. 仅章号：有历史但无年份/学籍依据，不称当前所处阶段，也不要求推进到下一阶段起点
        var ch48 = ChapterSummaryEntity.builder().chapterNo(48).summary("高中开学前的一段日常").build();
        String chapterOnly = planner.buildPlanPrompt(cmd, ctx, List.of(ch48), 49, 2);
        assertTrue(chapterOnly.contains("【作者大纲参考段原文】"), chapterOnly);
        assertTrue(chapterOnly.contains("【作者大纲参考段】"), chapterOnly);
        assertTrue(chapterOnly.contains("- 作者大纲参考段：第41-50章"), chapterOnly);
        assertTrue(chapterOnly.contains("高中开学"), chapterOnly);
        assertFalse(chapterOnly.contains("当前所处阶段"), chapterOnly);
        assertFalse(chapterOnly.contains("主动推进尚未完成的阶段目标"), chapterOnly);
        assertTrue(chapterOnly.contains("节奏提醒：按章号已行至作者大纲参考段后段"), chapterOnly);

        // 3. 旧年份后有新学籍：时间块展示一次学段，旧年份不冒充当前，大纲段仍为参考段
        var oldCh3 = ChapterSummaryEntity.builder().chapterNo(3).timePoint("2002年秋")
                .timePointEvidence("2002年秋").timePointScope("PENDING")
                .arcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(1)
                        .result("陆瑾瑜已在文庙路小学一（2）班落座。").build()).build();
        var grade = new BibleFact("陆瑾瑜的年级", "IDENTITY", "高一", 48, null, "MODEL", "48-1");
        var arcOldYear = MiniArcPlannerService.arcContext(story, List.of(oldCh3), 49, List.of(grade));
        assertTrue(arcOldYear.outlineReferenceOnly(), "超出近期窗口的旧年份不能作为当前对齐依据");
        assertTrue(arcOldYear.schoolHistory().isBlank(), "旧书历史学籍不升级为当前断言");
        String oldYear = planner.buildPlanPrompt(cmd, ctx, List.of(oldCh3), 49, 2, null, List.of(grade));
        assertTrue(oldYear.contains("勿直接冒充当年"), oldYear);
        assertTrue(oldYear.contains("成长阶段：高一"), oldYear);
        assertShownOnce(oldYear, "高一（第48章确立");
        assertFalse(oldYear.contains("实写成长状态："), oldYear);
        assertTrue(oldYear.contains("【作者大纲参考段原文】"), oldYear);
        assertFalse(oldYear.contains("当前所处阶段"), oldYear);

        // 4. 可靠证据显示落后：保留原有当前段/后续段窗口与阶段差距提示
        var ch9Year = ChapterSummaryEntity.builder().chapterNo(9).timePoint("2002年秋")
                .timePointEvidence("2002年秋").timePointScope("PENDING").build();
        String behind = planner.buildPlanPrompt(cmd, ctx, List.of(ch9Year), 21, 2);
        assertTrue(behind.contains("【当前实写所处大纲段（第1-10章）】"), behind);
        assertTrue(behind.contains("【后续待跃迁目标段（第11-40章，尚未进入）】"), behind);
        assertTrue(behind.contains("【当前阶段实际进度核对】"), behind);
        assertTrue(behind.contains("- 当前所处阶段：第1-10章"), behind);
        assertTrue(behind.contains("阶段差距与过渡：公历年份轴"), behind);
        String historical = planner.buildPlanPrompt(cmd, ctx, List.of(ch9Year), 23, 2);
        assertTrue(historical.contains("勿直接冒充当年") && historical.contains("第1-10章"), historical);
        assertTrue(historical.contains("最后明确年份") && historical.contains("2005"), historical);
        assertFalse(historical.contains("实写停留在"), historical);

        // 5. 正常已对齐：年份锚在目标段内，仍按当前段措辞
        var ch40Year = ChapterSummaryEntity.builder().chapterNo(40).timePoint("2018年秋")
                .timePointEvidence("2018年秋").timePointScope("PENDING").build();
        String aligned = planner.buildPlanPrompt(cmd, ctx, List.of(ch40Year), 41, 2);
        assertTrue(aligned.contains("【相关大纲原文】"), aligned);
        assertTrue(aligned.contains("【当前阶段实际进度核对】"), aligned);
        assertTrue(aligned.contains("- 当前所处阶段：第41-50章"), aligned);
        assertFalse(aligned.contains("作者大纲参考段"), aligned);

        // 无大纲、单目标仍可用
        var noOutlineStory = StoryContextEntity.builder().protagonist("陆瑾瑜").build();
        var noOutlineCmd = ArmoryCommandEntity.builder().storyContextEntity(noOutlineStory).storyVO(new StoryVO()).build();
        String noOutline = planner.buildPlanPrompt(noOutlineCmd, ctx, List.of(ch48), 49, 2);
        assertFalse(noOutline.contains("当前所处阶段"));
        var ch5 = ChapterSummaryEntity.builder().chapterNo(5).summary("普通一天").build();
        var singleStory = StoryContextEntity.builder().protagonist("陆瑾瑜").chapterGoal("1-10章：只做一件事。").build();
        var singleArc = MiniArcPlannerService.arcContext(singleStory, List.of(ch5), 9, List.of());
        assertEquals(1, singleArc.pendingGoals().size());
        assertEquals("", StageProgressTracker.renderForPlanPrompt(singleArc.stage(), 9));

        // 排戏与整理对同一参考段的称呼一致
        assertTrue(StageProgressTracker.renderForSummaryPrompt(singleArc.pendingGoals(), true)
                .startsWith("【作者大纲参考段待核目标"));
        assertTrue(StageProgressTracker.renderForSummaryPrompt(singleArc.pendingGoals(), false)
                .startsWith("【当前阶段待核目标"));
        String referenceSummaryPrompt = new MiniArcSummaryService(null).buildArcReviewPrompt(
                null, "1-10章：只做一件事。", "【旧动态设定项（ref 只引用下列 B 编号）】", "[1] 正文", List.of(),
                2000L, "【作者大纲参考段待核目标】", true);
        assertTrue(referenceSummaryPrompt.contains("【作者大纲参考段原文短段"), referenceSummaryPrompt);
        String currentSummaryPrompt = new MiniArcSummaryService(null).buildArcReviewPrompt(
                null, "1-10章：只做一件事。", "【旧动态设定项（ref 只引用下列 B 编号）】", "[1] 正文", List.of(),
                2000L, "【当前阶段待核目标】", false);
        assertTrue(currentSummaryPrompt.contains("【当前相关大纲原文短段"), currentSummaryPrompt);
    }

    private static final String OLD_VOICE = "四岁幼童口吻，行动受限";
    private static final String ROLL_CALL = "“三（1）班，陆瑾瑜。”";
    private static final String CLASS_FACT = "开学后陆瑾瑜进西街小学三（1）班";

    private static StoryContextEntity growthStory(String voice, int from) {
        var hero = new CharacterDecisionProfile("陆瑾瑜", false, "护住家人", null, "怕连累父母",
                null, "不伤至亲", "牵挂邻里", null, voice);
        var friend = new CharacterDecisionProfile("沈清欢", false, "画画", null, null,
                null, null, null, null, "四岁伙伴口吻");
        return StoryContextEntity.builder().protagonist("陆瑾瑜，重回童年。")
                .characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(CharacterDecisionProfileService.adoptAuto(null, List.of(hero, friend), from))
                .build();
    }

    private static ChapterSummaryEntity classRecord(int paragraph, String quote) {
        var fact = new ArcFactChange("陆瑾瑜、沈清欢的班级", "IDENTITY",
                CLASS_FACT, "SET", null, 68, "35-2", null, 32, 32);
        var progress = ArcProgress.builder().chapterNo(68).paragraphStart(paragraph).paragraphEnd(paragraph)
                .outcome("陆瑾瑜报名。").evidence(quote).build();
        return ChapterSummaryEntity.builder().chapterNo(68).factChanges(List.of(fact))
                .arcReview(ArcReview.builder().startChapter(68).result("").progress(List.of(progress)).build()).build();
    }

    private static String growthWriter(MiniArcPlannerService planner, StoryContextEntity story,
                                       List<ChapterSummaryEntity> history, int start) {
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        return planner.buildWriterPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), history, start, 2,
                new MiniArcPlannerService.AuthorBible(List.of(), List.of(), ""),
                new MiniArcPlannerService.MaterialSelection(List.of(), List.of(), false),
                new MiniArcPlannerService.ArcIdea("次日", "陆瑾瑜和沈清欢见面", List.of()), "他们约好明天见。");
    }

    @Test
    void writerCombinesVisibleSettingAndAuthorNotesWithoutDroppingExceptions() {
        var story = StoryContextEntity.builder().style("克制。").tone("克制。").perspective("第一人称。")
                .targetAudience("青年").chapterGoal("终局打捞失船。").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().creativeNotes("慢写启航，略写返航。")
                .usedPromptMap(new java.util.HashMap<>()).build();
        var bible = new MiniArcPlannerService.AuthorBible(List.of(
                new MiniArcPlannerService.BibleUnit("w", "WORLD", "", "航道封闭。\n例外仅限救援。", 1),
                new MiniArcPlannerService.BibleUnit("p", "PROTAGONIST", "", "领航员听不见汽笛。", 2),
                new MiniArcPlannerService.BibleUnit("h", "WORLD", "", "海底藏有另一座城。", 3)),
                List.of("w", "p"), "");
        var planner = new MiniArcPlannerService();
        var selection = new MiniArcPlannerService.MaterialSelection(List.of(), List.of(), true);
        var idea = new MiniArcPlannerService.ArcIdea("傍晚", "返航", List.of());
        String prompt = planner.buildWriterPrompt(cmd, ctx, List.of(), 1, 3, bible, selection, idea, "");
        assertTrue(prompt.startsWith("格调与语气：克制。\n叙述视角：第一人称。\n目标读者：青年"), prompt);
        assertShownOnce(prompt, "慢写启航，略写返航。");
        assertTrue(prompt.contains("航道封闭。\n例外仅限救援。\n领航员听不见汽笛。"), prompt);
        assertFalse(prompt.contains("海底藏有") || prompt.contains("终局打捞") || prompt.contains("类型："), prompt);
        String stats = ctx.getUsedPromptMap().get("mini-arc-write-第1章:blocks-chars");
        assertTrue(stats.startsWith("叙述与设定=" + prompt.indexOf("\n\n【眼前构想】") + " "), stats);
        story.setTone("克制。\n遇险时例外。");
        assertTrue(planner.buildWriterPrompt(cmd, ctx, List.of(), 1, 3, bible, selection, idea, "")
                .startsWith("格调：克制。\n语气：克制。\n遇险时例外。\n叙述视角：第一人称。"));
    }

    @Test
    void writerKeepsUndatedCardsAloneBeforeOpeningIdea() {
        String prompt = growthWriter(new MiniArcPlannerService(), growthStory(OLD_VOICE, 1), List.of(), 1);
        assertTrue(prompt.startsWith("【出场人物底色】"), prompt);
        assertFalse(prompt.contains("建档于") || prompt.contains("【当前人物与成长现状"), prompt);
        assertTrue(prompt.indexOf("四岁伙伴口吻") < prompt.indexOf("【眼前构想】"), prompt);
        assertShownOnce(prompt, OLD_VOICE);
    }

    @Test
    void writerPlacesDatedCardsAfterCurrentStatusOnlyWhenBothFitOriginalBudget() {
        var planner = new MiniArcPlannerService();
        var budget = new PromptBudgetProperties();
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", budget);
        var story = growthStory(OLD_VOICE, 2);
        var grade = new ArcFactChange("陆瑾瑜的年级", "IDENTITY", "二年级插班生", "SET", "插班二年级", 3, "3-1", null, 1, 1);
        var home = new ArcFactChange("陆家住址", "HOME", "东站平房", "SET", "搬入东站平房", 3, "3-2", null, 2, 2);
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(3)
                .arcReview(ArcReview.builder().startChapter(1).result("插班二年级并搬入东站平房").build())
                .factChanges(List.of(grade, home)).build());
        String wide = growthWriter(planner, story, history, 4);
        String status = MiniArcPlannerService.arcContext(story, history, 4).characters().render(false);
        assertTrue(status.contains("二年级插班生") && status.contains("东站平房"), status);
        assertTrue(wide.contains(status + "\n【出场人物底色】建档于第 2 章，牵挂指建档时。"), wide);
        assertTrue(wide.indexOf(status) > wide.indexOf("他们约好明天见。"), wide);
        for (String field : List.of("陆瑾瑜\n诉求：护住家人", "眼下牵挂：牵挂邻里", "沈清欢\n诉求：画画", "四岁伙伴口吻")) {
            assertShownOnce(wide, field);
        }
        assertFalse(wide.contains(OLD_VOICE), wide);
        var cards = new CharacterContextAssembler().assembleCompactForWriter(story, List.of("陆瑾瑜", "沈清欢"),
                4, history, (profile, from) -> OLD_VOICE.equals(profile.expressionBoundary()));
        int raw = wide.length() + "类型：。格调：。语气：。\n\n".length() + 1
                + cards.text().strip().length() - cards.miniArcText().strip().length();
        budget.setTotalPrefixChars(raw);
        assertEquals(wide, growthWriter(planner, story, history, 4));
        budget.setTotalPrefixChars(raw - 1);
        String tight = growthWriter(planner, story, history, 4);
        assertTrue(tight.contains(status) && !tight.contains("【出场人物底色】"), tight);
        assertEquals(wide.replace("\n" + cards.miniArcText().strip(), ""), tight);
    }

    @Test
    void planningStyleExampleCannotReplaceGrowthEvidence() {
        var story = growthStory(OLD_VOICE, 1);
        story.setStyle("对话格式示例：" + ROLL_CALL);
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var planner = new MiniArcPlannerService();
        var budget = new PromptBudgetProperties();
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", budget);
        var history = List.of(classRecord(32, ROLL_CALL));
        String source = "【第68章班级原文，仅供回查】" + ROLL_CALL;
        // 事实整条装不下时仍有空间补短引文。作者示例不能冒充实写出处。
        budget.setPlanPrefixChars(740);
        String tight = planner.buildPlanPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), history, 100, 2);
        assertTrue(tight.contains("对话格式示例：" + ROLL_CALL) && !tight.contains(CLASS_FACT), tight);
        assertShownOnce(tight, source);
        budget.setPlanPrefixChars(1200);
        String wide = planner.buildPlanPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), history, 100, 2);
        assertTrue(wide.contains(CLASS_FACT) && !wide.contains(source), wide);
    }

    @Test
    void jointClassSourceReachesBothPromptsWithoutPromotingItOrChangingCards() {
        var planner = new MiniArcPlannerService();
        var story = growthStory(OLD_VOICE, 1);
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var history = List.of(classRecord(32, ROLL_CALL));
        for (int start : List.of(100, 101)) {
            var arc = MiniArcPlannerService.arcContext(story, history, start);
            assertNull(arc.clock().growthGradeLevel());
            assertNull(arc.characters().school());
            assertEquals(List.of("35-2"), arc.activeFacts().stream().map(BibleFact::getFactId).toList());
            String plan = planner.buildPlanPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), history, start, 2);
            String writer = growthWriter(planner, story, history, start);
            for (String prompt : List.of(plan, writer)) {
                assertTrue(prompt.contains(ROLL_CALL) ^ prompt.contains(CLASS_FACT), prompt);
                assertEquals(prompt.indexOf(ROLL_CALL), prompt.lastIndexOf(ROLL_CALL));
                assertTrue(prompt.contains("第68章"), prompt);
                assertShownOnce(prompt, "当前精确周岁未");
                assertFalse(prompt.contains("【当前人物与成长现状"), "只有历史班级时不为未知年龄另开现状栏：" + prompt);
                assertFalse(prompt.contains("成长阶段：三年级"), prompt);
            }
            assertTrue(writer.contains(ROLL_CALL), writer);
            assertFalse(writer.contains(OLD_VOICE), writer);
            for (String kept : List.of("护住家人", "怕连累父母", "不伤至亲", "牵挂邻里", "四岁伙伴口吻")) {
                assertTrue(writer.contains(kept), writer);
            }
        }
        assertTrue(new CharacterContextAssembler().assembleCompactForWriter(
                story, List.of("陆瑾瑜"), 100, history).text().contains(OLD_VOICE));
    }

    @Test
    void confirmedAgeNeverCompetesWithAnUnknownAgeFromTheGrade() {
        var planner = new MiniArcPlannerService();
        var story = growthStory(OLD_VOICE, 1);
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(3).timePoint("小学二年级").build(),
                ChapterSummaryEntity.builder().chapterNo(4).timePoint("他四岁").build());
        String plan = planner.buildPlanPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), history, 5, 2);
        String writer = growthWriter(planner, story, history, 5);
        for (String prompt : List.of(plan, writer)) {
            assertTrue(prompt.contains("4岁（第4章确立）"), prompt);
            assertFalse(prompt.contains("周岁未"), prompt);
            assertShownOnce(prompt, "小学二年级（第3章确立");
        }
        assertTrue(writer.contains(OLD_VOICE), writer);
    }

    private static void assertShownOnce(String prompt, String text) {
        assertTrue(prompt.contains(text), prompt);
        assertEquals(prompt.indexOf(text), prompt.lastIndexOf(text), prompt);
    }

    @Test
    void gradeOnlyHasOneUncertaintyAndNoEmptyPlanningPanel() {
        var planner = new MiniArcPlannerService();
        var story = growthStory(OLD_VOICE, 1);
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(3).timePoint("小学二年级").build());
        String plan = planner.buildPlanPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), history, 4, 2);
        String writer = growthWriter(planner, story, history, 4);
        for (String prompt : List.of(plan, writer)) {
            assertShownOnce(prompt, "小学二年级（第3章确立");
            assertShownOnce(prompt, "精确周岁未");
            assertFalse(prompt.contains("正文写明") || prompt.contains("以在读阶段为准"), prompt);
        }
        assertFalse(plan.contains("【当前人物与成长现状"), plan);
        assertTrue(writer.contains("成长阶段：小学二年级"), writer);
        assertFalse(growthWriter(planner, story, List.of(), 1).contains("精确周岁未"));
    }

    @Test
    void previousGradeStaysHistoricalForPlannerAndWriter() {
        var planner = new MiniArcPlannerService();
        var story = growthStory(OLD_VOICE, 1);
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var old = new ArcFactChange("陆瑾瑜的年级", "IDENTITY", "二年级", "SET", null, 2, "2-1", null, 1, 1);
        var latest = new ArcFactChange("陆瑾瑜的年级", "IDENTITY", "三年级", "SET", null, 5, "2-1", null, 1, 1);
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(2).factChanges(List.of(old))
                        .arcReview(ArcReview.builder().startChapter(2).build()).build(),
                ChapterSummaryEntity.builder().chapterNo(5).factChanges(List.of(latest)).build());
        String plan = planner.buildPlanPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), history, 6, 2);
        String writer = growthWriter(planner, story, history, 6);
        for (String prompt : List.of(plan, writer)) {
            assertShownOnce(prompt, "三年级（第5章确立）");
            assertShownOnce(prompt, "曾为：二年级");
            assertShownOnce(prompt, "精确周岁未");
            assertFalse(prompt.contains("成长阶段：二年级"), prompt);
        }
    }

    @Test
    void oversizedPanelPreservesAgeEvidenceWithoutRepeatingTimeBlock() {
        for (String prompt : promptsWithoutFullPanel(List.of())) {
            assertShownOnce(prompt, "第1章曾为4岁");
            assertShownOnce(prompt, "当前精确周岁未定");
        }
    }

    @Test
    void currentAgeFromFactsIsSharedEvenWhenThePanelDoesNotFit() {
        var age = new ArcFactChange("陆瑾瑜的年龄", "IDENTITY", "六岁", "SET", null, 6, "6-1", null, 1, 1);
        for (String prompt : promptsWithoutFullPanel(List.of(age))) {
            assertFalse(prompt.contains("周岁未"), prompt);
            assertShownOnce(prompt, "6岁（第6章确立）");
        }
    }

    private static List<String> promptsWithoutFullPanel(List<ArcFactChange> changes) {
        var planner = new MiniArcPlannerService();
        var budget = new PromptBudgetProperties();
        budget.setPlanPrefixChars(3000);
        budget.setTotalPrefixChars(1600);
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", budget);
        var story = growthStory(OLD_VOICE, 1);
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var facts = new ArrayList<>(changes);
        facts.add(new ArcFactChange("陆瑾瑜的住址", "HOME", "很长的地址".repeat(800),
                "SET", null, 6, "6-2", null, 2, 2));
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(1).timePoint("他四岁").build(),
                ChapterSummaryEntity.builder().chapterNo(3).timePoint("小学二年级").build(),
                ChapterSummaryEntity.builder().chapterNo(6).factChanges(facts)
                        .arcReview(ArcReview.builder().startChapter(6).build()).build());
        String plan = planner.buildPlanPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), history, 7, 2);
        String writer = growthWriter(planner, story, history, 7);
        for (String prompt : List.of(plan, writer)) {
            assertFalse(prompt.contains("【当前人物与成长现状"), prompt);
            assertShownOnce(prompt, "小学二年级（第3章确立）");
        }
        assertTrue(plan.length() <= 3000 && writer.length() <= 1600);
        assertTrue(writer.contains("他们约好明天见。") && !writer.contains(OLD_VOICE), writer);
        return List.of(plan, writer);
    }

    @Test
    void ageLimitedVoiceRequiresNewPersonalEvidenceAndRespectsCardDate() {
        var planner = new MiniArcPlannerService();
        var story = growthStory(OLD_VOICE, 1);
        var grade = ChapterSummaryEntity.builder().chapterNo(3).timePoint("小学二年级").build();
        var same = ChapterSummaryEntity.builder().chapterNo(4).timePoint("他四岁").build();
        var older = ChapterSummaryEntity.builder().chapterNo(5).timePoint("他六岁").build();
        assertTrue(growthWriter(planner, story, List.of(), 1).contains(OLD_VOICE));
        assertFalse(growthWriter(planner, story, List.of(grade), 4).contains(OLD_VOICE));
        assertFalse(growthWriter(planner, story, List.of(older), 6).contains(OLD_VOICE));
        assertTrue(growthWriter(planner, story, List.of(grade, same), 5).contains(OLD_VOICE));
        assertTrue(growthWriter(planner, story, List.of(older), 100).contains(OLD_VOICE));
        assertTrue(growthWriter(planner, growthStory(OLD_VOICE, 4), List.of(grade), 5).contains(OLD_VOICE));
        assertTrue(growthWriter(planner, growthStory("比同伴小两岁，语速慢", 1),
                List.of(grade), 4).contains("语速慢"));
    }

    @Test
    void jointClassRetainsAuthorExpressionAndMixedCardFields() {
        var planner = new MiniArcPlannerService();
        for (boolean locked : List.of(true, false)) {
            var author = new CharacterDecisionProfile("主角陆瑾瑜", locked, "守信", null, null,
                    null, null, null, null, "四岁口吻，作者指定");
            var guarded = CharacterDecisionProfileService.adoptAuthor(null, List.of(author), 1);
            var story = growthStory(OLD_VOICE, 1);
            story.setCharacterDecisionProfiles(CharacterDecisionProfileService.adoptAuto(
                    guarded, story.getCharacterDecisionProfiles().profiles(), 1));
            String writer = growthWriter(planner, story, List.of(classRecord(32, ROLL_CALL)), 100);
            assertTrue(writer.contains("四岁口吻，作者指定") && writer.contains("守信"), writer);
            assertTrue(writer.contains("牵挂邻里") && !writer.contains(OLD_VOICE), writer);
        }
    }

    @Test
    void jointClassUsesSpareBudgetOnlyAndDoesNotRepeatAdmittedQuote() {
        var planner = new MiniArcPlannerService();
        var budget = new PromptBudgetProperties();
        budget.setTotalPrefixChars(1600);
        budget.setPlanPrefixChars(3000);
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", budget);
        var story = growthStory(OLD_VOICE, 1);
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var home = new ArcFactChange("陆瑾瑜的住址", "HOME", "很长的地址".repeat(800),
                "SET", null, 69, "69-1", null, 1, 1);
        var history = List.of(classRecord(32, ROLL_CALL),
                ChapterSummaryEntity.builder().chapterNo(69).factChanges(List.of(home)).build());
        assertTrue(MiniArcPlannerService.arcContext(story, history, 100).characters().render().length() > 3000);
        String plan = planner.buildPlanPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), history, 100, 2);
        String writer = growthWriter(planner, story, history, 100);
        assertTrue(plan.length() <= 3000 && (plan.contains(ROLL_CALL) ^ plan.contains(CLASS_FACT)), plan);
        assertTrue(writer.length() <= 1600 && writer.contains(ROLL_CALL), writer);
        assertTrue(writer.contains("他们约好明天见。") && writer.contains("护住家人"), writer);
        assertFalse(writer.contains(OLD_VOICE));
        String withTail = planner.buildWriterPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), history, 100, 2,
                new MiniArcPlannerService.AuthorBible(List.of(), List.of(), ""),
                new MiniArcPlannerService.MaterialSelection(List.of(), List.of(), false),
                new MiniArcPlannerService.ArcIdea("次日", "陆瑾瑜见面", List.of()), ROLL_CALL);
        assertTrue(withTail.contains(ROLL_CALL));
        assertEquals(withTail.indexOf(ROLL_CALL), withTail.lastIndexOf(ROLL_CALL));

        // 只剩此前已装入的材料能放下时，交付继续，过时表达也不能复活。
        // 按展示合并前的空风格栏和已筛选卡片计算，精简出的字符不用于补出处。
        var cards = new CharacterContextAssembler().assembleCompactForWriter(story, List.of("陆瑾瑜", "沈清欢"),
                100, history, (profile, from) -> OLD_VOICE.equals(profile.expressionBoundary()));
        int noSpare = "类型：。格调：。语气：。\n\n".length() + cards.text().strip().length() + 2
                + writer.substring(writer.indexOf("【眼前构想】")).length();
        budget.setTotalPrefixChars(noSpare);
        String tight = growthWriter(planner, story, history, 100);
        assertTrue(tight.length() <= noSpare && tight.contains("他们约好明天见。"), tight);
        assertTrue(tight.contains("护住家人") && !tight.contains(OLD_VOICE) && !tight.contains(ROLL_CALL), tight);
    }

    @Test
    void jointClassRejectsPendingConflictingAndUnrelatedRecords() {
        var first = new BibleFact("陆瑾瑜、沈清欢的班级", "IDENTITY", CLASS_FACT, 68, ROLL_CALL, "MODEL");
        var other = new BibleFact("陆瑾瑜、沈清欢的班级", "IDENTITY", "陆瑾瑜进三（2）班", 68,
                "陆瑾瑜进三（2）班。", "MODEL");
        var pending = new BibleFact("陆瑾瑜、沈清欢的班级", "IDENTITY", CLASS_FACT, 68, ROLL_CALL, "MODEL");
        pending.setStatus(BibleFact.STATUS_PENDING_REVIEW);
        var friend = new BibleFact("沈清欢的班级", "IDENTITY", "沈清欢进三（1）班", 68, ROLL_CALL, "MODEL");
        var wrongOwner = first.copy();
        wrongOwner.setSubject("沈清欢");
        var study = new BibleFact("陆瑾瑜的年级", "IDENTITY", "自学三年级竞赛教材", 68, null, "MODEL");
        for (var list : List.of(List.of(first, other), List.of(pending), List.of(friend), List.of(wrongOwner), List.of(study))) {
            var status = MiniArcClock.resolveCharacterStatus(List.of(), list, List.of(), "陆瑾瑜", 100, null);
            assertFalse(status.growthBasis().outdatedVoice(OLD_VOICE, 1));
            assertNull(status.growthBasis().classSource());
        }
        var same = ChapterSummaryEntity.builder().chapterNo(69).timePoint("他四岁").build();
        var status = MiniArcClock.resolveCharacterStatus(List.of(same), List.of(first), List.of(), "陆瑾瑜", 70, null);
        assertEquals(ROLL_CALL, status.growthBasis().classSource().quote());
        assertFalse(status.growthBasis().outdatedVoice(OLD_VOICE, 1));
    }

    @Test
    void jointClassWithoutMatchingSourceCannotChangeVoice() {
        var planner = new MiniArcPlannerService();
        var story = growthStory(OLD_VOICE, 1);
        for (var record : List.of(classRecord(31, ROLL_CALL), classRecord(32, "“三（1）班，沈清欢。”"),
                classRecord(32, "陆瑾瑜在三（2）班，沈清欢在三（1）班。"),
                classRecord(32, "陆瑾瑜在十三（1）班。"),
                classRecord(32, "陆瑾瑜在读三年级竞赛教材。"), classRecord(32, "陆瑾瑜翻开课本。"))) {
            assertTrue(growthWriter(planner, story, List.of(record), 100).contains(OLD_VOICE));
        }
    }

    @Test
    void planTopPanelShowsGrowthAgeSchoolResidenceAndPendingReviewWithoutBreakingBudgetInvariant() {
        var planner = new MiniArcPlannerService();
        var budget = new PromptBudgetProperties();
        budget.setPlanPrefixChars(8000);
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", budget);

        var story = StoryContextEntity.builder()
                .theme("都市重生")
                .protagonist("陆瑾瑜，重回2002年。")
                .chapterGoal("1-45章（2002年—2008年｜4岁至小学中期）：搬家安顿；买桂花糕。")
                .build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var ctx = new DefaultArmoryFactory.DynamicContext();

        var ch1 = ChapterSummaryEntity.builder().chapterNo(1).title("醒来")
                .timePoint("2002年春，他四岁").timePointEvidence("2002年春，他四岁").timePointScope("PENDING").build();
        var ch3 = ChapterSummaryEntity.builder().chapterNo(3).title("入学")
                .arcReview(ArcReview.builder().startChapter(1).result("插班二年级并搬入东站平房").build())
                .factChanges(List.of(
                        new ChapterSummaryEntity.ArcFactChange("陆瑾瑜的年级", "IDENTITY", "二年级插班生", "SET", "插班二年级", 3, "3-3", null, 1, 1),
                        new ChapterSummaryEntity.ArcFactChange("陆瑾瑜的学校", "IDENTITY", "文庙路小学", "SET", "文庙路小学", 3, "3-4", null, 2, 2),
                        new ChapterSummaryEntity.ArcFactChange("陆家住址", "HOME", "东站陈婆子平房", "SET", "搬入东站陈婆子平房", 3, "3-1", null, 3, 3)))
                .build();
        var ch16 = ChapterSummaryEntity.builder().chapterNo(16).title("铺子新价")
                .arcReview(ArcReview.builder().startChapter(15).result("铺子里讨论新工价").build())
                .factChanges(List.of(
                        new ChapterSummaryEntity.ArcFactChange("汽配铺计件价", "ASSET", "五毛一件", "SET", "五毛一件", 15, "15-1", null, 1, 1),
                        new ChapterSummaryEntity.ArcFactChange("汽配铺计件单价", "ASSET", "六毛一件", "SET", "六毛一件", 16, "16-1", null, 2, 2,
                                "汽配铺", "计件单价", BibleFact.STATUS_PENDING_REVIEW, "15-1", "疑似重复")))
                .build();

        List<ChapterSummaryEntity> history = List.of(ch1, ch3, ch16);
        List<BibleFact> activeFacts = DynamicBible.currentFacts(history, 17, story);
        String plan17 = planner.buildPlanPrompt(cmd, ctx, history, 17, 3, null, activeFacts);

        assertTrue(plan17.contains("【当前人物与成长现状（已核实当前有效值）】"), plan17);
        assertTrue(plan17.contains("成长阶段：二年级插班生（第3章确立"), plan17);
        assertTrue(plan17.contains("在读学校：文庙路小学（第3章）"), plan17);
        assertTrue(plan17.contains("第1章曾为4岁") && plan17.contains("当前精确周岁未定"), plan17);
        assertShownOnce(plan17, "精确周岁未");
        assertShownOnce(plan17, "二年级插班生（第3章确立");
        assertTrue(plan17.contains("待核变更提醒") && plan17.contains("15-1"), plan17);
        assertTrue(plan17.length() <= 8000);
        // 预算去重验证：已在顶部现状面板完整呈现的住址，不得在下方【相关既有事实与约定】重复打印第二次
        int firstHome = plan17.indexOf("东站陈婆子平房");
        assertTrue(firstHome >= 0);
        assertEquals(-1, plan17.indexOf("东站陈婆子平房", firstHome + 1),
                "顶部现状面板已呈现的住址事实不得在下方事实块重复占用预算");
    }

    @Test
    void planRestoresOrderedObjectQueriesWithoutChangingTheIdea() {
        var gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn("""
                {"when":"周末","conception":"一起选书","queries":[
                  {"陆远山":"选书态度"},
                  {"purpose":"核对是否已借","character":"沈清欢","item":"几何书"},
                  "  陆远山 选书态度  ",null,"", "补查价钱"],"outlineRef":"旧格式引用"}
                """);
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder()
                .chapterCount(3).build()).storyVO(new StoryVO()).build();
        var idea = newPlanner(gateway, null).planArc(cmd, new DefaultArmoryFactory.DynamicContext(), "排戏", 1, null);
        assertEquals("周末", idea.when());
        assertEquals("一起选书", idea.conception());
        assertEquals(List.of("陆远山 选书态度", "沈清欢 几何书 核对是否已借", "补查价钱"), idea.queries());
        verify(gateway, times(1)).complete(any(), any());
    }

    @Test
    void planLimitsDistinctQueriesAfterConversion() {
        var values = new ArrayList<String>();
        for (int i = 0; i < 21; i++) values.add("{\"甲\":\"问题" + i + "\"}");
        var gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn(
                "{\"conception\":\"查询\",\"queries\":[\"甲 问题0\"," + String.join(",", values) + "]}");
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder()
                .chapterCount(3).build()).storyVO(new StoryVO()).build();
        var idea = newPlanner(gateway, null).planArc(cmd, new DefaultArmoryFactory.DynamicContext(), "排戏", 1, null);
        assertEquals(20, idea.queries().size());
        assertEquals("甲 问题19", idea.queries().get(19));
        verify(gateway, times(1)).complete(any(), any());
    }

    @Test
    void planRetriesIncompleteAnswersAndUnsupportedQueryObjects() {
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder()
                .chapterCount(3).build()).storyVO(new StoryVO()).build();
        for (String bad : List.of(
                "{\"queries\":[{\"人\":\"事\"}]}",
                "{\"conception\":\"OK\",\"queries\":[{\"人\":\"事\"}]",
                "{\"conception\":\"OK\",\"queries\":[\"正常\",{\"人\":{\"内层\":\"事\"}}]}",
                "{\"conception\":\"OK\",\"queries\":[{\"character\":\"甲\"}]}",
                "{\"conception\":\"OK\",\"queries\":[{\"character\":\"甲\",\"item\":\"书\"}]}",
                "{\"conception\":\"OK\",\"queries\":[{\"人\":42}]}",
                "{\"conception\":\"OK\",\"queries\":[{}]}",
                "{\"conception\":{\"人\":\"事\"},\"queries\":[]}")) {
            var gateway = mock(LlmGateway.class);
            when(gateway.complete(any(), any())).thenReturn(bad, "{\"conception\":\"RETRY\"}");
            var idea = newPlanner(gateway, null).planArc(cmd, new DefaultArmoryFactory.DynamicContext(), "排戏", 1, null);
            assertEquals("RETRY", idea.conception(), bad);
            verify(gateway, times(2)).complete(any(), any());
        }
    }
}
