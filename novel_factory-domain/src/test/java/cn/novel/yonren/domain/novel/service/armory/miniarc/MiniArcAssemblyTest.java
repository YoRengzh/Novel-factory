package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcProgress;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcReview;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.BibleFact;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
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
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertFalse;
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
                return "{\"evidenceIds\":[\"C1\"],\"factRefs\":[],\"revisedConception\":\"阿青去核对留货原话与下周五回话期限，尚未付定金。\",\"revisedWhen\":\"当天\"}";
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
        assertTrue(planPrompt.contains(OUTLINE_SENTENCE), "排戏必须看到作者大纲原文短句");
        assertTrue(planPrompt.contains("大纲跨度和已用篇幅"));
        assertTrue(planPrompt.contains("本幕参考篇幅约 6000 字"));
        assertTrue(planPrompt.contains("拒绝了当场付定金，改为先留十块钱的货"), "早期重要结果进入排戏");
        var idea = planner.planArc(command, ctx, planPrompt, 2, "盘铺周转");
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
        when(emptyGateway.complete(any(), any(LlmCall.class))).thenReturn("{\"evidenceIds\":[],\"factRefs\":[]}");
        MiniArcPlannerService emptyPlanner = newPlanner(emptyGateway, memory);
        var emptySel = emptyPlanner.selectMaterials(command, ctx, history, lookup, idea, 2, List.of(), bible);
        assertTrue(emptySel.selectedPassages().isEmpty());
        assertTrue(emptySel.selectedFacts().isEmpty());
        String emptyWriter = emptyPlanner.buildWriterPrompt(command, ctx, history, 2, 4, bible, emptySel, idea, "");
        assertFalse(emptyWriter.contains("【此前正文原文"), "命中为空时不自动补满原文");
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
        var idea = new MiniArcPlannerService.ArcIdea("", "火箭发射前检查燃料", List.of(), "");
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
                new MiniArcPlannerService.ArcIdea("当日", "回家", List.of(), ""), tail);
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
                .brief("守塔人已经承认自己是前任领航员").bibleUnitIds(List.of("U1")).bibleSourceHash(hash).build()).build());
        var ctx = DefaultArmoryFactory.DynamicContext.builder().usedPromptMap(new java.util.HashMap<>()).build();
        var bible = planner.prepareAuthorBible(cmd, ctx, history, 3, ctx.getUsedPromptMap());
        var idea = new MiniArcPlannerService.ArcIdea("当晚", "请守塔人带路", List.of(), "");
        when(gateway.complete(any(), any())).thenReturn("{\"evidenceIds\":[]}", "{\"evidenceIds\":[\"C1\"]}");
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
                    return "{\"evidenceIds\":[],\"revisedWhen\":\"本周\"}";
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
                List.of(), null, new MiniArcPlannerService.ArcIdea("当日", "去取回以前寄放的铜箱", List.of("铜箱"), null), 2, List.of(), null);
        verify(repo, never()).readChapter(any(), anyInt());
    }

    @Test
    void plannerSeesOnlyResultAndTitlesWhileNearSourceAndWriterTailStayConsistent() {
        MiniArcPlannerService planner = new MiniArcPlannerService();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder()
                .theme("都市").chapterGoal("1-20章：盘铺周转").build()).build();
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(2).title("旧章")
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
        var idea = new MiniArcPlannerService.ArcIdea("次日", "去核对留货", List.of(), "盘铺周转");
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
        var idea = new MiniArcPlannerService.ArcIdea("次日", "核对留货约定", List.of(), "");
        var fact = new BibleFact("留货约定", "AGREEMENT", "保留十件", 1, null, "MODEL", "1-1");
        for (String result : List.of("已谈妥", "")) {
            var gateway = mock(LlmGateway.class);
            when(gateway.complete(any(), any())).thenReturn("{\"factRefs\":[],\"evidenceIds\":[]}");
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
                new MiniArcPlannerService.ArcIdea("次日", "核对留货", List.of(), ""), tail);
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
                new MiniArcPlannerService.ArcIdea("次日", "核对留货", List.of(), ""), "记事本上写着：" + tail);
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
                new MiniArcPlannerService.ArcIdea("清晨", "父亲来接孩子", List.of(), ""), "");
        assertTrue(prompt.contains("林仲：小林的父亲。"));
        assertFalse(prompt.contains("林琦"));
        assertFalse(prompt.contains("张云"));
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
        var idea = new MiniArcPlannerService.ArcIdea("次日", "开门迎客", List.of(), "");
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
        var idea = new MiniArcPlannerService.ArcIdea("次日", "开门迎客", List.of(), "");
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
                new MiniArcPlannerService.ArcIdea("次日", "核对留货", List.of(), ""), "短尾文");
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
        var idea = new MiniArcPlannerService.ArcIdea("次日", "去集市", List.of(), "");
        var covered = planner.selectMaterials(cmd, ctx, history, lookup, idea, 2, List.of(), null,
                "他停下脚步。\n\n" + exchange.replace("\n", "\n\n"));
        assertTrue(covered.selectedPassages().isEmpty());
        verify(gateway, never()).complete(any(), any());

        when(gateway.complete(any(), any())).thenReturn("{\"evidenceIds\":[\"C1\"],\"factRefs\":[]}");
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
        when(gateway.complete(any(), any())).thenReturn("{\"evidenceIds\":[\"C1\"],\"factRefs\":[]}");
        var selection = newPlanner(gateway, null).selectMaterials(
                ArmoryCommandEntity.builder().storyVO(new StoryVO())
                        .storyContextEntity(StoryContextEntity.builder().theme("都市").build()).build(),
                DefaultArmoryFactory.DynamicContext.builder().storyDir(dir).build(), history, lookup,
                new MiniArcPlannerService.ArcIdea("次日", "核对市场摊位月租和押金", List.of("市场摊位月租"), ""),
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
            return "{\"evidenceIds\":[],\"factRefs\":[]}";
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
                    history, lookup, new MiniArcPlannerService.ArcIdea("", "核对留货约定", List.of(), ""),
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
    void onlyFactsOrOnlyPassagesNeverBypassAdmissionAndEmptySelectionIsAllowed() throws Exception {
        var planner = new MiniArcPlannerService();
        var fact = new BibleFact("留货约定", "AGREEMENT", "留十块钱的货", 1, null, "MODEL", "1-1");
        var unrelated = new BibleFact("无关住处", "HOME", "城南旧巷", 1, null, "MODEL", "1-2");
        var story = StoryContextEntity.builder().theme("都市").build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().storyDir(Path.of("fixture-select")).build();
        var idea = new MiniArcPlannerService.ArcIdea("次日", "核对留货约定", List.of(), "");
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
            return "{\"evidenceIds\":[],\"factRefs\":[]}";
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
            return "{\"evidenceIds\":[],\"factRefs\":[]}";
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
                List.of("沈清欢 陆瑾瑜 幼儿园"), "");
        planner.selectMaterials(cmd, ctx, history, lookup, idea, 11, List.of(), null, ch10Tail);

        assertEquals(1, captured.size());
        String prompt = captured.get(0);
        assertTrue(prompt.contains("比陆瑾瑜小半岁"), "排戏显式 query 命中的关键短章应保底进入选材");
        assertTrue(prompt.contains("已见下方上章结尾"), "大段尾文重叠在选材展示侧应折叠以节省预算");
        assertEquals(10, prompt.split("梧桐树影洒在门口", -1).length - 1,
                "尾文重复内容只应在【上一章实际结尾】出现，不再在候选中重复占用预算");
        assertTrue(prompt.contains(ch10Head), "未覆盖的前半段正文仍完整保留在选材候选中");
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
                "重筛应携带当前大纲阶段原文供模型判断可见范围");
    }
}
