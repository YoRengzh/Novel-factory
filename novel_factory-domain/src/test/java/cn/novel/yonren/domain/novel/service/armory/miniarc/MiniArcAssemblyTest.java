package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcProgress;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcReview;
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
                // 选 C 中包含留货原话的那一项（找不到就空选）
                return "{\"evidenceIds\":[\"C1\"],\"factRefs\":[],\"revisedConception\":\"阿青去核对留货原话与下周五回话期限，尚未付定金。\",\"revisedWhen\":null}";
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
        String planPrompt = planner.buildPlanPrompt(command, ctx, history, 2, 4, "阿青把条件记在账页背面。");
        assertTrue(planPrompt.contains(OUTLINE_SENTENCE), "排戏必须看到作者大纲原文短句");
        assertTrue(planPrompt.contains("拒绝了当场付定金，改为先留十块钱的货"), "早期重要结果进入排戏");
        var idea = planner.planArc(command, ctx, planPrompt, 2, "盘铺周转");
        var selection = planner.selectMaterials(command, ctx, history, null, idea, 2, List.of(), bible);
        // selectMaterials 的 lookup 参数传 null 时不检索原稿；这里用真实 lookup 再跑一遍以验证选材证据
        var lookup = HistoryManuscriptLookupService.load(repo, dir, 2, null);
        selection = planner.selectMaterials(command, ctx, history, lookup, idea, 2, List.of(), bible);
        String writerPrompt = planner.buildWriterPrompt(command, ctx, history, 2, 4, bible, selection, "阿青把条件记在账页背面。");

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
        assertTrue(writerFull.contains("阿青去核对留货原话与下周五回话期限，尚未付定金"), "修正后的构想进入写手");
        assertFalse(writerFull.contains("阿青误以为上回已经谈妥定金，准备直接付定金拿全部货"),
                "错误原构想不能与修正版一起交给写手");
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
        String emptyWriter = emptyPlanner.buildWriterPrompt(command, ctx, history, 2, 4, bible, emptySel, "");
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
        String promptFew = planner.buildPlanPrompt(cmd, ctx, new ArrayList<>(buildHistory), 3, 3, "");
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
        String promptMany = planner.buildPlanPrompt(cmd, ctx, buildHistory, 81, 4, "");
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
        String plan = planner.buildPlanPrompt(cmd, ctx, history, 2, 1, "");
        assertFalse(plan.contains("孙大夫"));
        assertFalse(plan.contains("旧账"));
    }

    @Test
    void progressFromUncoveredOldChaptersRemainsSearchable() {
        var old = ChapterSummaryEntity.builder().chapterNo(1).summary("主角已经拒绝入学邀请").build();
        var covered = ChapterSummaryEntity.builder().chapterNo(2).summary("入学邀请重复摘要").build();
        var recent = ChapterSummaryEntity.builder().chapterNo(3).arcReview(ArcReview.builder().startChapter(2)
                .progress(List.of(ArcProgress.builder().outcome("领取工资").build())).build()).build();
        String projection = MiniArcPlannerService.renderProgressProjection(List.of(old, covered, recent), 4, "入学邀请", 300);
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
        var selection = new MiniArcPlannerService.MaterialSelection(List.of(history, large), List.of(), "回家", "当日", true);
        String tail = "尾文".repeat(400);
        String prompt = planner.buildWriterPrompt(cmd, new DefaultArmoryFactory.DynamicContext(), List.of(), 2, 1,
                new MiniArcPlannerService.AuthorBible(List.of(), List.of(), ""), selection, tail);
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
            var writer = planner.buildWriterPrompt(cmd, ctx, history, 3, 1, bible, selection, "");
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
                if (call.getScene() == ModelScene.CHAPTER_CONTENT) return "守塔人已承认自己是领航员，交出了港口的钥匙。";
                assertEquals(ModelScene.CHAPTER_SUMMARY, call.getScene());
                if (mode.equals("cancel")) job.cancelNow();
                if (mode.equals("budget")) job.requestBudgetExceeded();
                if (mode.equals("briefOnly")) return "{\"brief\":\"缺少分章\"}";
                return "{\"brief\":\"交接完成\",\"chapters\":[{\"end\":1,\"title\":\"交接\",\"summary\":\"交出钥匙\"}]}";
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
                    .content("守塔人已承认自己是领航员，交出了港口的钥匙。").build());
            var ctx = DefaultArmoryFactory.DynamicContext.builder().job(job).storyDir(dir).build();
            var cmd = ArmoryCommandEntity.builder().storyVO(new StoryVO()).storyContextEntity(
                    StoryContextEntity.builder().theme("都市").style("小说").chapterCount(2).build()).build();
            if (mode.equals("normal")) {
                node.doApply(cmd, ctx);
                assertEquals(2, ctx.getChapterSummaries().size());
                assertTrue(calls.stream().anyMatch(c -> c.getLabel().startsWith("mini-arc-plan-第2章")
                        && c.getUserPrompt().contains("交接完成")));
                assertTrue(calls.stream().anyMatch(c -> c.getLabel().startsWith("mini-arc-summary-第2章")
                        && c.getUserPrompt().contains("本周") && !c.getUserPrompt().contains("下周")));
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
}
