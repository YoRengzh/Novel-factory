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
import java.util.Map;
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
        when(emptyGateway.complete(any(), any(LlmCall.class))).thenReturn("{\"ids\":[]}");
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
        budget.setPlanPrefixChars(base.length());
        assertEquals(base, planner.buildPlanPrompt(cmd, ctx, history, 2, 1, null, facts));
    }

    @Test
    void writerAddsMissingNamedIdentitiesOnlyOnceEvenWithEmptySelection() {
        var planner = new MiniArcPlannerService();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder().build()).build();
        var ctx = new DefaultArmoryFactory.DynamicContext();
        var bible = new MiniArcPlannerService.AuthorBible(List.of(), List.of(), "");
        var idea = new MiniArcPlannerService.ArcIdea("开学", "陈佩兰通知宋知渔参赛", List.of(), "");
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
    void selectionResolvesMixedIdsAndSwappedLegacyArraysFromAdmittedMaterials() throws Exception {
        var dir = Path.of("mixed-selection");
        var repo = mock(IStoryRepository.class);
        String text = "林掌柜说：“留十块钱的货，最迟下周五回话。”";
        when(repo.readChapter(dir, 1)).thenReturn(ChapterContentEntity.builder().chapterNo(1).content(text).build());
        var lookup = HistoryManuscriptLookupService.load(repo, dir, 2, null);
        var cmd = ArmoryCommandEntity.builder().storyVO(new StoryVO())
                .storyContextEntity(StoryContextEntity.builder().theme("都市").build()).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().storyDir(dir).build();
        var idea = new MiniArcPlannerService.ArcIdea("次日", "核对留货约定", List.of("留十块钱的货"), "");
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
                    new MiniArcPlannerService.ArcIdea("", "师兄出席酒宴", List.of(), ""), "");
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
        var intro = new MiniArcPlannerService.ArcIdea("", "寻找幕后黑手。", List.of(), "");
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
        assertEquals("去码头取账簿。", planner.planArc(cmd, ctx, "排戏", 1, "", bible).conception());
        assertFalse(planner.checkProse(cmd, ctx, bible, "门房轻声道：“白鹭衔珠。”", 1).isBlank());
        verify(gateway, times(2)).complete(any(), any());
        assertThrows(AppException.class, () -> planner.buildWriterPrompt(cmd, ctx, List.of(), 1, 1, bible,
                new MiniArcPlannerService.MaterialSelection(List.of(), List.of(), false),
                new MiniArcPlannerService.ArcIdea("", "沈青发现顾砚是幕后黑手。", List.of(), ""), ""));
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
        assertEquals("林舟推开酒杯。", planner.planArc(cmd, ctx, "排戏", 1, "", bible).conception());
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
        assertFalse(MiniArcSummaryService.missingMechanism(vo, List.of(), longSlice, List.of(first)).isEmpty());
        first.setCheatMechanismEvidence(longQuote);
        assertTrue(MiniArcSummaryService.missingMechanism(vo, List.of(), longSlice, List.of(first)).isEmpty());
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
                    new MiniArcPlannerService.ArcIdea("", "掌柜查货", List.of(), ""), "");
            for (String text : List.of(plan, writer)) {
                assertTrue(text.contains("喜欢考据的成年行业读者"));
                assertEquals(interval >= 0, text.contains("照谎银针"));
                assertEquals(interval == 1, text.contains("每章至少有一次"));
                assertEquals(interval == 3, text.contains("最迟第 8 章"));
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
        var idea = new MiniArcPlannerService.ArcIdea("", "辨认墨印的真伪", List.of("墨印"), "");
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
                "重筛应携带当前大纲阶段原文供模型判断可见范围");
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
    void correctionCannotInsertPlotAtWhitespace() {
        var raw = new MiniArcPlannerService.ArcIdea("今天", "放学后 父亲带着孩子逛街买鞋。", List.of(), "");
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
        assertTrue(fullPlan.indexOf("【上一幕正文节选") < fullPlan.indexOf("翻看大纲和已经写过的故事"));

        // 2. 无 lookup 旧重载输出保持原行为，不带节选块
        String legacyPlan = planner.buildPlanPrompt(cmd, ctx, history, 4, 2, null, List.of());
        assertFalse(legacyPlan.contains("【上一幕正文节选"));

        // 3. 剩余预算 = 0 / 只够标题 / 剩余约 80 字（只放得下部分句）：绝不挤掉原有非必选块（如重要经历）
        int baseLen = legacyPlan.length();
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
        int taskStart = capped.indexOf("\n\n翻看大纲和已经写过的故事");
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
                List.of("二年级"), "童年");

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
                "沈清欢瞪他一眼“你才上幼儿园大班”。两人准备一起去书店买练习册，顺便给家里捎两斤糖藕。", List.of(), "");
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
        var idea = new MiniArcPlannerService.ArcIdea("清晨", "弄堂里相遇。", List.of(), "");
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
}
