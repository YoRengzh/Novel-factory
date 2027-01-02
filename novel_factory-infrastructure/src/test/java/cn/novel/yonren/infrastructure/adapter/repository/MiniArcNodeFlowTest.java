package cn.novel.yonren.infrastructure.adapter.repository;

import cn.novel.yonren.domain.framework.StrategyHandler;
import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.aggregate.StoryGenerateResultAggregate;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ConsistencyIndexEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.quality.DeliveryReview;
import cn.novel.yonren.domain.novel.model.valobj.quality.GateResult;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterCommitState;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.model.valobj.work.PlanningMode;
import cn.novel.yonren.domain.novel.service.armory.StoryGenerateService;
import cn.novel.yonren.domain.novel.service.armory.candidate.CandidateSampleService;
import cn.novel.yonren.domain.novel.service.armory.edit.ChapterEditService;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmInvokeService;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ConsistencyIndexService;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowPriorityService;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowScheduleService;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import cn.novel.yonren.domain.novel.service.armory.miniarc.DynamicBible;
import cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcPlannerService;
import cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSplitter;
import cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService;
import cn.novel.yonren.domain.novel.service.armory.node.GenerateChapterContentNode;
import cn.novel.yonren.domain.novel.service.armory.node.GenerateMiniArcNode;
import cn.novel.yonren.domain.novel.service.armory.node.PersistChapterPlanNode;
import cn.novel.yonren.domain.novel.service.armory.prompt.PromptBuilder;
import cn.novel.yonren.domain.novel.service.armory.prompt.reference.DynamicReferenceService;
import cn.novel.yonren.domain.novel.service.armory.quality.BatchHealthService;
import cn.novel.yonren.domain.novel.service.armory.quality.QualityGate;
import cn.novel.yonren.domain.novel.service.armory.worker.ChapterWorker;
import cn.novel.yonren.domain.novel.service.job.GenerationJob;
import cn.novel.yonren.types.enums.ModelScene;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 小幕整幕节点基于真实磁盘仓储与恢复日志的端到端验收。 */
class MiniArcNodeFlowTest {

    @TempDir
    Path tempWorkspace;

    private TestRepo repo;
    private StoryProperties props;
    private LlmGateway gateway;
    private FakeLlm fake;
    private StoryGenerateService generateService;
    private QualityGate qualityGate;
    private StoryMemoryService storyMemory;

    private static class TestRepo extends StoryRepository {
        final Path workspace;
        TestRepo(Path workspace) { this.workspace = workspace; }

        @Override
        public Path createStoryDirectory() throws IOException {
            String date = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
            Files.createDirectories(workspace);
            for (int i = 1; i < 10000; i++) {
                Path candidate = workspace.resolve(String.format("%s-story-%04d", date, i));
                try {
                    Files.createDirectory(candidate);
                    Files.createDirectories(candidate.resolve("chapters"));
                    Files.createDirectories(candidate.resolve("memory"));
                    Files.createDirectories(candidate.resolve("generation-records"));
                    return candidate;
                } catch (java.nio.file.FileAlreadyExistsException ignored) {
                    // 继续找下一个序号
                }
            }
            throw new IOException("无法分配测试故事目录");
        }

        @Override
        public Path resolveStoryDirectory(String storyDirName) throws IOException {
            if (storyDirName == null || !storyDirName.matches("\\d{8}-story-\\d{4}")) {
                throw new IllegalArgumentException("非法故事目录名：" + storyDirName);
            }
            Path dir = workspace.resolve(storyDirName);
            if (!Files.isDirectory(dir)) {
                throw new IllegalArgumentException("故事目录不存在：" + storyDirName);
            }
            Files.createDirectories(dir.resolve("memory"));
            return dir;
        }
    }

    /** 结构化假模型：按场景与职责标签回答，整幕正文进队列，整理 JSON 按实际原稿段号动态生成。 */
    private static class FakeLlm {
        final Queue<String> prose = new ArrayDeque<>();
        final Queue<String> planJson = new ArrayDeque<>();
        final Queue<Map<String, Object>> reviewJson = new ArrayDeque<>();
        final Queue<String> selectJson = new ArrayDeque<>();
        final List<LlmCall> allCalls = new ArrayList<>();
        final List<String> writerUserPrompts = new ArrayList<>();
        final List<String> planUserPrompts = new ArrayList<>();
        final List<String> selectUserPrompts = new ArrayList<>();
        String lastProse = "";
        StoryContextEntity currentStory;
        GenerationJob cancelAfterSummaryOfArc;

        String answer(LlmCall call) {
            allCalls.add(call);
            String label = String.valueOf(call.getLabel());
            if (call.getScene() == ModelScene.CHAPTER_CONTENT) {
                lastProse = prose.isEmpty() ? defaultProse() : prose.poll();
                writerUserPrompts.add(call.getUserPrompt());
                return lastProse;
            }
            if (call.getScene() == ModelScene.CHAPTER_SUMMARY) {
                Map<String, Object> spec = reviewJson.isEmpty() ? defaultReview() : reviewJson.poll();
                String json = buildReviewJson(spec, lastProse);
                if (cancelAfterSummaryOfArc != null) {
                    cancelAfterSummaryOfArc.requestCancel();
                    cancelAfterSummaryOfArc = null;
                }
                return json;
            }
            if (label.startsWith("mini-arc-bible-filter")) {
                var units = MiniArcPlannerService.bibleUnits(currentStory);
                String ids = units.stream().filter(u -> !u.text().contains("未来剧透身份"))
                        .map(u -> "\"" + u.id() + "\"").collect(Collectors.joining(","));
                return "{\"visibleIds\":[" + ids + "]}";
            }
            if (label.startsWith("mini-arc-select")) {
                selectUserPrompts.add(call.getUserPrompt());
                if (!selectJson.isEmpty()) return selectJson.poll();
                return "{\"ids\":[\"C1\",\"B1\"]}";
            }
            // 排戏
            planUserPrompts.add(call.getUserPrompt());
            if (!planJson.isEmpty()) return planJson.poll();
            return "{\"when\":\"次日清晨\",\"conception\":\"顺接上次落点推进下一段经历\",\"queries\":[],\"outlineRef\":\"推进\"}";
        }

        private static String defaultProse() {
            return "2002年5月20日清晨，主角出门。\n\n去街口问了价钱。\n\n午后回到铺里记账。\n\n夜里合上门。";
        }

        private static Map<String, Object> defaultReview() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("brief", "主角出门问价并回铺记账");
            m.put("cuts", List.of(4));
            m.put("timePoint", null);
            m.put("factUpdates", List.of());
            m.put("progress", List.of());
            return m;
        }

        @SuppressWarnings("unchecked")
        static String buildReviewJson(Map<String, Object> spec, String raw) {
            var spans = MiniArcSplitter.paragraphs(raw);
            List<Map<String, Object>> cuts = new ArrayList<>();
            List<Integer> cutEnds = (List<Integer>) spec.getOrDefault("cuts", List.of());
            List<String> titles = (List<String>) spec.get("titles");
            List<String> summaries = (List<String>) spec.get("chapterSummaries");
            for (int i = 0; i < cutEnds.size(); i++) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("end", cutEnds.get(i));
                c.put("cheatMechanismEvidence", spec.get("cheatMechanismEvidence"));
                c.put("title", titles != null && i < titles.size() ? titles.get(i) : "第" + (i + 1) + "节题");
                c.put("summary", summaries != null && i < summaries.size() ? summaries.get(i) : "本章实写第" + (i + 1) + "段");
                cuts.add(c);
            }
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("brief", spec.getOrDefault("brief", "本幕实写回顾"));
            if (spec.containsKey("result")) root.put("result", spec.get("result"));
            if (spec.containsKey("nearSources")) root.put("nearSources", spec.get("nearSources"));
            root.put("chapters", cuts);
            root.put("factUpdates", spec.getOrDefault("factUpdates", List.of()));
            root.put("progress", spec.getOrDefault("progress", List.of()));
            root.put("timePoint", spec.get("timePoint"));
            String evidence = (String) spec.get("timePointEvidence");
            if (evidence == null && spec.get("timePoint") != null && !spans.isEmpty()) {
                evidence = spans.get(0).text();
            }
            root.put("timePointEvidence", evidence);
            return JSON.toJSONString(root);
        }
    }

    @BeforeEach
    void setUp() {
        repo = new TestRepo(tempWorkspace);
        props = new StoryProperties();
        props.setDefaults(new StoryVO.Defaults());
        props.getDefaults().setTotalCount(2000L);
        props.setModule(new StoryVO.Module());
        StoryVO.Module.ChatModel chat = new StoryVO.Module.ChatModel();
        chat.setMaxTokens(8192L);
        props.getModule().setChatModel(chat);
        props.setConstraints(new StoryVO.Constraints());
        props.getConstraints().setEnforceChapterLimit(false);

        fake = new FakeLlm();
        gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any(LlmCall.class))).thenAnswer(inv -> fake.answer(inv.getArgument(1)));

        storyMemory = mock(StoryMemoryService.class);
        when(storyMemory.isDisabled()).thenReturn(false);

        LlmInvokeService invoke = new LlmInvokeService(new PromptBuilder(List.of()), gateway,
                mock(DynamicReferenceService.class));

        MiniArcPlannerService planner = new MiniArcPlannerService();
        ReflectionTestUtils.setField(planner, "llmInvokeService", invoke);
        ReflectionTestUtils.setField(planner, "storyMemoryService", storyMemory);
        ReflectionTestUtils.setField(planner, "storyProperties", props);

        MiniArcSummaryService summaryService = new MiniArcSummaryService(gateway);
        qualityGate = mock(QualityGate.class);
        when(qualityGate.auditEnabled()).thenReturn(false);

        ChapterWorker worker = new ChapterWorker();
        ReflectionTestUtils.setField(worker, "llmInvokeService", invoke);
        ReflectionTestUtils.setField(worker, "qualityGate", qualityGate);
        ReflectionTestUtils.setField(worker, "storyProperties", props);
        ReflectionTestUtils.setField(worker, "storyRepository", repo);
        ReflectionTestUtils.setField(worker, "chapterMemoryService", new ChapterMemoryService(new ForeshadowPriorityService()));

        GenerateChapterContentNode checkpointNode = new GenerateChapterContentNode();
        ReflectionTestUtils.setField(checkpointNode, "storyRepository", repo);
        ReflectionTestUtils.setField(checkpointNode, "storyProperties", props);

        PersistChapterPlanNode persistNode = new PersistChapterPlanNode();
        ReflectionTestUtils.setField(persistNode, "storyRepository", repo);

        GenerateMiniArcNode miniArcNode = new GenerateMiniArcNode();
        ReflectionTestUtils.setField(miniArcNode, "miniArcPlannerService", planner);
        ReflectionTestUtils.setField(miniArcNode, "miniArcSummaryService", summaryService);
        ReflectionTestUtils.setField(miniArcNode, "chapterWorker", worker);
        ReflectionTestUtils.setField(miniArcNode, "generateChapterContentNode", checkpointNode);
        ReflectionTestUtils.setField(miniArcNode, "persistChapterPlanNode", persistNode);
        ReflectionTestUtils.setField(miniArcNode, "storyRepository", repo);
        ReflectionTestUtils.setField(miniArcNode, "consistencyIndexService", new ConsistencyIndexService());
        BatchHealthService healthService = mock(BatchHealthService.class);
        when(healthService.assessMiniArc(any(), any(), any(), any(), any()))
                .thenReturn(new cn.novel.yonren.domain.novel.model.valobj.quality.BatchHealthReport(
                        0, List.of(), cn.novel.yonren.domain.novel.model.valobj.quality.BatchHealthReport.Level.OK, List.of()));
        ReflectionTestUtils.setField(miniArcNode, "batchHealthService", healthService);
        ReflectionTestUtils.setField(miniArcNode, "storyProperties", props);

        DefaultArmoryFactory factory = mock(DefaultArmoryFactory.class);
        StrategyHandler<ArmoryCommandEntity, DefaultArmoryFactory.DynamicContext, StoryGenerateResultAggregate> handler =
                (c, dc) -> {
                    if (!PlanningMode.isMiniArc(dc.getPlanningMode())) {
                        throw new AssertionError("LEGACY 模式不得进入 GenerateMiniArcNode");
                    }
                    return miniArcNode.apply(c, dc);
                };
        when(factory.armoryStrategyHandler()).thenReturn(handler);

        ChapterEditService editService = new ChapterEditService(repo, mock(cn.novel.yonren.domain.novel.service.armory.memory.ChapterSummaryService.class),
                new ChapterMemoryService(new ForeshadowPriorityService()), storyMemory, props,
                new ConsistencyIndexService(), new ForeshadowScheduleService(),
                mock(cn.novel.yonren.domain.novel.service.armory.memory.LedgerAdjudicateService.class));
        ReflectionTestUtils.setField(editService, "miniArcSummaryService", summaryService);
        when(storyMemory.rebuildIndexForEdit(any(), any(), anyList(), any())).thenReturn(true);

        generateService = new StoryGenerateService();
        ReflectionTestUtils.setField(generateService, "armoryFactory", factory);
        ReflectionTestUtils.setField(generateService, "storyRepository", repo);
        ReflectionTestUtils.setField(generateService, "chapterMemoryService", new ChapterMemoryService(new ForeshadowPriorityService()));
        ReflectionTestUtils.setField(generateService, "consistencyIndexService", new ConsistencyIndexService());
        ReflectionTestUtils.setField(generateService, "chapterEditService", editService);
        ReflectionTestUtils.setField(generateService, "foreshadowScheduleService", new ForeshadowScheduleService());
        ReflectionTestUtils.setField(generateService, "storyProperties", props);
    }

    private ArmoryCommandEntity command(int chapterCount, Integer maxCap) {
        StoryVO storyVO = new StoryVO();
        StoryVO.Defaults d = new StoryVO.Defaults();
        d.setTotalCount(2000L);
        storyVO.setDefaults(d);
        storyVO.setModule(props.getModule());
        StoryContextEntity ctx = StoryContextEntity.builder()
                .novel_title("小幕测试书").theme("都市年代").style("克制写实")
                .worldSetting("小县城以现金交易为主，铺面转让须立字据。")
                .protagonist("沈青，绸缎铺伙计，做事谨慎。")
                .characterProfiles("沈青：绸缎铺伙计。\n林掌柜：收货谨慎的客商。")
                .outline("经营铺面并在县城站稳脚跟。")
                .chapterGoal("1-30章：处理铺面货款与货源周转，结交可靠客商。")
                .chapterCount(chapterCount).build();
        fake.currentStory = ctx;
        return ArmoryCommandEntity.builder().storyContextEntity(ctx).storyVO(storyVO)
                .maxChapterCount(maxCap).planningMode("MINI_ARC").build();
    }

    private static Map<String, Object> reviewSpec(String brief, List<Integer> cuts, String timePoint,
                                                 List<Map<String, Object>> facts, List<Map<String, Object>> progress) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("brief", brief);
        m.put("cuts", cuts);
        m.put("timePoint", timePoint);
        m.put("factUpdates", facts);
        m.put("progress", progress);
        return m;
    }

    private static Map<String, Object> factUpdate(String ref, String key, String val, String op,
                                                  int ps, int pe, String evidence) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ref", ref);
        m.put("key", key);
        m.put("category", "AGREEMENT");
        m.put("value", val);
        m.put("operation", op);
        m.put("paragraphStart", ps);
        m.put("paragraphEnd", pe);
        m.put("evidence", evidence);
        return m;
    }

    @Test
    void batchSpansMultipleArcsMergesExtraCutsAndResumesAcrossBatches() throws Exception {
        String pad1 = "粮行门前人来人往，伙计把麻袋码齐，秤杆晃了几下才落稳，街角传来卖豆浆的吆喝声。".repeat(30);
        String pad2 = "码头石阶湿漉漉的，纤夫拉着货绳靠岸，船老大在棚下翻看单据，风里带点江水味。".repeat(30);
        fake.prose.add("2002年5月18日清晨，沈青推开粮行木门。\n林掌柜说：“留十块钱的货，最迟下周五回话。”\n沈青记下条件，没有掏出定金。" + pad1 + "\n"
                + "午后她去码头问过船期。\n船工说最近涨水，货期要顺延两天。\n傍晚她回到铺里把两件事写进账册。" + pad2);
        fake.prose.add("2002年5月19日，沈青按账册核对存银。\n她决定先把现钱留给下周五的尾款，不去订新货。\n入夜后铺门早早合上。");

        Map<String, Object> arc1Fact = factUpdate(null, "留货约定", "十块钱的货最迟下周五回话", "SET", 2, 2, "留十块钱的货，最迟下周五回话");
        Map<String, Object> arc1Prog = new LinkedHashMap<>();
        arc1Prog.put("outlineRef", "处理铺面货款");
        arc1Prog.put("outcome", "拿到留货承诺但未付定金");
        arc1Prog.put("paragraphStart", 2);
        arc1Prog.put("paragraphEnd", 2);
        Map<String, Object> arc1Spec = reviewSpec("沈青问到留货条件，未付定金，傍晚记账", List.of(3, 6), "2002年5月18日",
                List.of(arc1Fact), List.of(arc1Prog));
        arc1Spec.put("result", "留货十块已谈定，定金未付，下周五前回话");
        arc1Spec.put("nearSources", List.of(Map.of("paragraphStart", 2, "paragraphEnd", 2)));
        fake.reviewJson.add(arc1Spec);
        // 第二幕只剩 1 章可交付，模型却给了 2 个切点 → 合并为一章且不裁正文
        Map<String, Object> arc2Spec = reviewSpec("沈青决定留钱等周五，不订新货", List.of(1, 2, 3), "2002年5月19日",
                List.of(), List.of());
        arc2Spec.put("result", "现钱留着等周五尾款");
        fake.reviewJson.add(arc2Spec);

        var result1 = generateService.generate(command(3, null));
        Path storyDir = tempWorkspace.resolve(result1.getStoryDirName());

        assertEquals(List.of(1, 2, 3), repo.readChapterNumbers(storyDir));
        List<ChapterSummaryEntity> s1 = repo.readChapterSummaries(storyDir);
        assertEquals(3, s1.size());
        assertNull(s1.get(0).getArcReview(), "中间章不复制幕末 arcReview");
        assertNull(s1.get(0).getStoryClock(), "中间章不复制幕末主线时钟");
        assertNotNull(s1.get(1).getArcReview());
        assertEquals(1, s1.get(1).getArcReview().getStartChapter());
        assertEquals(1, s1.get(1).getArcReview().progressOrEmpty().size());
        assertEquals("留货十块已谈定，定金未付，下周五前回话", s1.get(1).getArcReview().getResult());
        assertEquals(1, s1.get(1).getArcReview().nearSourcesOrEmpty().size());
        assertEquals(Integer.valueOf(1), s1.get(1).getArcReview().nearSourcesOrEmpty().get(0).getChapterNo());
        assertEquals(Integer.valueOf(2), s1.get(1).getArcReview().nearSourcesOrEmpty().get(0).getParagraphStart());
        assertEquals("CURRENT", s1.get(1).getTimePointScope());
        assertTrue(s1.get(1).getTimePoint().contains("2002年5月18日") && s1.get(1).getTimePoint().contains("周六"),
                s1.get(1).getTimePoint());
        assertNotNull(s1.get(2).getArcReview());
        assertEquals(3, s1.get(2).getArcReview().getStartChapter(), "上一幕只交付两章时，下一幕从实际落点第3章起");
        assertNull(ChapterSummaryEntity.completionOf(s1), "达到本批章数不能自动宣布全书完结");
        assertNull(s1.get(1).getArcStart(), "新幕不写旧 arcStart");
        assertNull(s1.get(1).getArcOutcome());

        // 第二幕只写一册正文却给两切点，被压成一章且保留原正文
        assertTrue(s1.get(2).getSummary().length() > 0);
        // 每幕各自落一份复盘记录（不互相覆盖），含该幕各职责提示词
        Path runDir;
        try (var runs = Files.list(storyDir.resolve("generation-records"))) {
            runDir = runs.filter(Files::isDirectory).findFirst().orElseThrow();
        }
        String arc1Record = Files.readString(runDir.resolve("mini-arc-1-record.json"), StandardCharsets.UTF_8);
        String arc3Record = Files.readString(runDir.resolve("mini-arc-3-record.json"), StandardCharsets.UTF_8);
        assertTrue(arc1Record.contains("mini-arc-plan-第1章") && arc1Record.contains("mini-arc-write-第1章"));
        assertTrue(arc3Record.contains("mini-arc-write-第3章"));
        assertTrue(Files.exists(runDir.resolve("health-report.json")), "批末体检 JSON 应落盘到 run 目录");
        assertTrue(Files.exists(runDir.resolve("health-report.txt")), "批末体检可读文本应落盘到 run 目录");
        assertTrue(repo.readChapter(storyDir, 3).getContent().contains("入夜后铺门早早合上。"));
        assertTrue(repo.readStageBlueprints(storyDir).isEmpty());
        assertTrue(repo.readVolumes(storyDir).isEmpty());

        // 核心模型调用按幕计而非按章计
        long planCalls = fake.allCalls.stream().filter(c -> c.getLabel() != null && c.getLabel().startsWith("mini-arc-plan-")).count();
        long writeCalls = fake.allCalls.stream().filter(c -> c.getScene() == ModelScene.CHAPTER_CONTENT).count();
        long reviewCalls = fake.allCalls.stream().filter(c -> c.getScene() == ModelScene.CHAPTER_SUMMARY).count();
        assertEquals(2, planCalls, "两幕只有两次排戏调用");
        assertEquals(2, writeCalls, "两幕只有两次正文连写调用");
        assertEquals(2, reviewCalls, "两幕只有两次整幕整理调用，不给每章发摘要");

        // 幕末事实跨幕保留，下一幕规划看得到上一幕回顾与稀疏进展
        var activeFacts = DynamicBible.currentFacts(s1, 4, fake.currentStory);
        assertTrue(activeFacts.stream().anyMatch(f -> "留货约定".equals(f.getKey())), "未选旧约定不删除");

        // 跨一次正常批次重新加载续写 2 章
        fake.prose.clear();
        fake.prose.add("2002年5月20日一早，沈青又去了粮行。" + pad1 + "\n林掌柜把包好的货搬出来。\n她清点完数量记下欠账。\n随后雇车拉回铺里。" + pad2);
        fake.planJson.clear();
        fake.planJson.add("{\"when\":\"次日清晨\",\"conception\":\"去粮行核提留货并记下新欠账\",\"queries\":[\"留货 下周五\"],\"outlineRef\":\"货款周转\"}");
        fake.reviewJson.clear();
        fake.reviewJson.add(reviewSpec("沈青提回留货并记新欠账", List.of(1, 4), "2002年5月20日",
                List.of(factUpdate("B1", "留货约定", null, "END", 2, 2, "把包好的货搬出来")), List.of()));

        ArmoryCommandEntity resumeCmd = command(2, null);
        resumeCmd.setResumeStoryDir(storyDir.getFileName().toString());
        resumeCmd.setPlanningMode("LEGACY"); // 外部请求试图切模式，续写须忽略
        var result2 = generateService.generate(resumeCmd);

        assertEquals(List.of(1, 2, 3, 4, 5), repo.readChapterNumbers(storyDir));
        List<ChapterSummaryEntity> s2 = repo.readChapterSummaries(storyDir);
        assertEquals(5, s2.size());
        assertNotNull(s2.get(4).getArcReview());
        assertEquals(4, s2.get(4).getArcReview().getStartChapter());
        assertEquals("MINI_ARC", repo.readStoryMeta(storyDir).planningMode());
        assertTrue(fake.planUserPrompts.get(1).contains("留货十块已谈定，定金未付，下周五前回话"),
                "下一幕排戏看到紧邻上幕的 result");
        assertTrue(fake.planUserPrompts.get(2).contains("现钱留着等周五尾款"),
                "跨批续写的排戏看到紧邻上幕的 result");
        assertTrue(fake.selectUserPrompts.get(1).contains("留十块钱的货"),
                "选材带回紧邻上幕 nearSources 的原文");
        assertTrue(fake.planUserPrompts.get(1).contains("【上一幕正文节选，按原章段顺序】"),
                "排戏前限量取证带回紧邻上幕的关键原句");
        assertFalse(fake.planUserPrompts.get(1).contains("【上一章实际结尾"),
                "排戏不注入上章完整尾文");

        // 后续幕按 END 引用结束了约定，活动集不再显示为未结义务，但历史仍可检索
        var factsAfterEnd = DynamicBible.currentFacts(s2, 6, fake.currentStory);
        assertTrue(factsAfterEnd.stream().noneMatch(f -> "留货约定".equals(f.getKey())), "明确履行后约定退出活动集");
        assertFalse(fake.planUserPrompts.get(2).contains("未提交的未来构想"), "排戏只看已提交历史");
        assertTrue(fake.planUserPrompts.get(2).contains("现钱留着等周五尾款"), "下一幕排戏能看到上一幕实写结果");
        assertFalse(fake.planUserPrompts.get(2).contains("沈青决定留钱等周五"),
                "排戏不再注入上幕 brief");
        verify(storyMemory, never()).indexChapter(any(), any(), anyList(), anyInt(), any());
    }

    @Test
    void chapterCapMergesExtraCutsAndNeverExceedsLimit() throws Exception {
        fake.prose.add("2002年3月1日，甲与乙见面。\n谈了价。\n约在后日交货。\n午后就散了。");
        fake.reviewJson.add(reviewSpec("会面谈妥后日交货", List.of(1, 2, 3, 4), "2002年3月1日", List.of(), List.of()));
        props.getConstraints().setEnforceChapterLimit(true);
        props.getConstraints().setMaxChapterCount(1);

        var result = generateService.generate(command(5, null));
        Path dir = tempWorkspace.resolve(result.getStoryDirName());
        assertEquals(List.of(1), repo.readChapterNumbers(dir), "上限只剩一章时整幕合并为一章，绝不超上限");
        assertTrue(repo.readChapter(dir, 1).getContent().contains("午后就散了。"));
        var only = repo.readChapterSummaries(dir).get(0);
        assertEquals("第1章：" + only.getSummary(), only.getArcReview().getBrief());
        assertTrue(only.getSummary().contains("本章实写第4段"));
    }

    @Test
    void cancellationDuringSummaryKeepsOnlyTheEarlierCommittedArc() throws Exception {
        var first = generateService.generate(command(1, null));
        Path dir = tempWorkspace.resolve(first.getStoryDirName());
        var original = repo.readChapter(dir, 1).getContent();
        fake.prose.add("2002年6月1日，主角借了钥匙。\n管事交代周五前归还。\n主角把钥匙收进怀里。");
        fake.reviewJson.add(reviewSpec("借到钥匙约定周五归还", List.of(3), "2002年6月1日", List.of(), List.of()));
        GenerationJob job = new GenerationJob("cancel-arc-1");
        fake.cancelAfterSummaryOfArc = job;

        var cmd = command(5, null);
        var dc = generateService.newDynamicContext(job);
        cmd.setResumeStoryDir(first.getStoryDirName());
        assertThrows(java.util.concurrent.CancellationException.class, () -> generateService.generate(cmd, job, dc));
        repo.recoverChapterCommit(dir);
        assertEquals(List.of(1), repo.readChapterNumbers(dir));
        assertEquals(original, repo.readChapter(dir, 1).getContent());
        assertEquals(1, repo.readChapterSummaries(dir).size());
        assertTrue(Files.notExists(dir.resolve(".chapter-commit.json")), "提交日志已清除");
    }

    @Test
    void refusalStopsBeforeSummaryAndUncappedBookCanResumeFromFirstCheckpoint() throws Exception {
        fake.prose.add("抱歉，我无法继续创作。");
        var dc = generateService.newDynamicContext(null);
        assertThrows(cn.novel.yonren.domain.novel.service.armory.quality.GeneratedProseGuard.Rejected.class,
                () -> generateService.generate(command(1, null), null, dc));
        Path dir = dc.getStoryDir();
        assertEquals("MINI_ARC", repo.readStoryMeta(dir).planningMode());
        assertEquals(0, repo.readStoryMeta(dir).maxChapterCount());
        assertTrue(repo.readChapterNumbers(dir).isEmpty());
        assertTrue(repo.readChapterSummaries(dir).isEmpty());
        assertTrue(fake.allCalls.stream().noneMatch(c -> c.getScene() == ModelScene.CHAPTER_SUMMARY));
        assertEquals("抱歉，我无法继续创作。", Files.readString(dc.getRunDir().resolve("mini-arc-1-draft.txt")));
        var next = command(1, null);
        next.setResumeStoryDir(dir.getFileName().toString());
        next.setPlanningMode("LEGACY");
        generateService.generate(next);
        assertEquals(List.of(1), repo.readChapterNumbers(dir));
        assertNotNull(repo.readChapterSummaries(dir).get(0).getArcReview());
    }

    private ArmoryCommandEntity withMechanism() {
        var cmd = command(1, null);
        var features = new StoryVO.StoryFeatures();
        features.setHasCheatMechanism(true);
        features.setCheatMechanismName("照谎银针");
        features.setCheatUsageInterval(1);
        cmd.getStoryVO().setFeatures(features);
        return cmd;
    }

    @Test
    void recordsVerifiedMechanismOnTheFirstDraft() throws Exception {
        String quote = "沈青用照谎银针验出掌柜在说谎。";
        fake.prose.add(quote);
        var spec = reviewSpec("验谎", List.of(1), null, List.of(), List.of());
        spec.put("cheatMechanismEvidence", quote);
        fake.reviewJson.add(spec);

        var dir = repo.resolveStoryDirectory(generateService.generate(withMechanism()).getStoryDirName());
        var summary = repo.readChapterSummaries(dir).get(0);
        assertEquals(1, fake.writerUserPrompts.size());
        assertEquals(1, fake.allCalls.stream().filter(c -> c.getScene() == ModelScene.CHAPTER_SUMMARY).count());
        assertEquals(quote, repo.readChapter(dir, 1).getContent());
        assertEquals(Boolean.TRUE, summary.getCheatMechanismUsed());
        assertEquals(quote, summary.getCheatMechanismEvidence());
    }

    static java.util.stream.Stream<Object> invalidMechanismEvidence() {
        return java.util.stream.Stream.of(null, "沈青用……银针", "照谎银针", List.of("沈青收了钱"));
    }

    @ParameterizedTest
    @MethodSource("invalidMechanismEvidence")
    void missingOrInvalidUsagePublishesWithoutRetry(Object evidence) throws Exception {
        String text = "沈青收了钱，没碰照谎银针。";
        fake.prose.add(text);
        var spec = reviewSpec("收钱", List.of(1), null, List.of(), List.of());
        spec.put("cheatMechanismEvidence", evidence);
        fake.reviewJson.add(spec);

        var dir = repo.resolveStoryDirectory(generateService.generate(withMechanism()).getStoryDirName());
        assertEquals(1, fake.writerUserPrompts.size());
        assertEquals(1, fake.allCalls.stream().filter(c -> c.getScene() == ModelScene.CHAPTER_SUMMARY).count());
        assertEquals(text, repo.readChapter(dir, 1).getContent());
        var summary = repo.readChapterSummaries(dir).get(0);
        assertNull(summary.getCheatMechanismUsed());
        assertNull(summary.getCheatMechanismEvidence());
    }

    @Test
    void auditChangeRefreshesSummaryWithoutRequiringOrReusingTheOriginalQuote() throws Exception {
        String original = "沈青用照谎银针验出掌柜在说谎。";
        String revised = "沈青收了钱，给掌柜开好收据。";
        fake.prose.add(original);
        var first = reviewSpec("验谎", List.of(1), null, List.of(), List.of());
        first.put("cheatMechanismEvidence", original);
        fake.reviewJson.add(first);
        var second = reviewSpec("收钱", List.of(1), null, List.of(), List.of());
        second.put("cheatMechanismEvidence", original);
        fake.reviewJson.add(second);
        props.getAudit().setEnabled(true);
        when(qualityGate.auditEnabled()).thenReturn(true);
        when(qualityGate.auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    inv.<ChapterContentEntity>getArgument(2).setContent(revised);
                    return GateResult.of(List.of(), 0, 0);
                });

        var dir = repo.resolveStoryDirectory(generateService.generate(withMechanism()).getStoryDirName());
        assertEquals(1, fake.writerUserPrompts.size());
        assertEquals(2, fake.allCalls.stream().filter(c -> c.getScene() == ModelScene.CHAPTER_SUMMARY).count());
        assertEquals(revised, repo.readChapter(dir, 1).getContent());
        var summary = repo.readChapterSummaries(dir).get(0);
        assertNull(summary.getCheatMechanismUsed());
        assertNull(summary.getCheatMechanismEvidence());
    }

    @Test
    void explicitDeliveryBlockKeepsWholeArcUncommittedInWorkspace() throws Exception {
        props.getAudit().setEnabled(true);
        props.getCausality().setAuditMode(StoryProperties.CausalityProperties.Mode.ENFORCE);
        when(qualityGate.auditEnabled()).thenReturn(true);
        when(qualityGate.auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any()))
                .thenReturn(GateResult.of(List.of(), 0, 0).withDeliveryReview(
                        new DeliveryReview(DeliveryReview.Status.ISSUE, true, DeliveryReview.Scope.EVENTS,
                                null, null, List.of(), List.of("核验未过"))));
        fake.prose.add("第一段写了谈价。" + "双方在柜台前反复核对货单与成色，字据拟了两遍才定妥。".repeat(50)
                + "\n第二段写付钱成交。" + "掌柜清点银钱入柜，伙计把货箱搬上推车送出巷口。".repeat(50));
        fake.reviewJson.add(reviewSpec("谈价成交", List.of(1, 2), null, List.of(), List.of()));

        var result = generateService.generate(command(4, null));
        Path dir = tempWorkspace.resolve(result.getStoryDirName());
        assertEquals(List.of(), repo.readChapterNumbers(dir), "交付被阻止的整幕不得公开半幕");
        assertTrue(repo.readChapterSummaries(dir).isEmpty());
        Path uncommitted = result.getStoryDirName() != null
                ? findUncommittedDir(dir) : null;
        assertNotNull(uncommitted);
        try (var files = Files.list(uncommitted)) {
            assertEquals(2, files.count(), "整幕两章草稿都保全在 uncommitted 工作区");
        }
        assertNotNull(result.getPendingChapterReason());
        verify(qualityGate, atLeastOnce()).auditAndReviseIfEnabled(any(), any(), any(), anyList(), any(), anyInt(), any(), any(), any(), any());
    }

    private static Path findUncommittedDir(Path storyDir) throws IOException {
        try (var runs = Files.list(storyDir.resolve("generation-records"))) {
            for (Path run : runs.filter(Files::isDirectory).toList()) {
                Path u = run.resolve("uncommitted");
                if (Files.isDirectory(u)) return u;
            }
        }
        return null;
    }

    @Test
    void legacyMiniArcBookContinuesWithNewFlowKeepingOldFactsAndOldChapters() throws Exception {
        Path dir = repo.createStoryDirectory();
        var start = ChapterSummaryEntity.ArcStart.builder().goal("旧幕凑齐货款").estimatedSpan(5)
                .bible(List.of(new ChapterSummaryEntity.BibleFact("货款约定", "AGREEMENT", "下月初五结清三十两", 1, null, "MODEL"),
                        new ChapterSummaryEntity.BibleFact("现银", "ASSET", "十二两", 1, null, "MODEL")))
                .build();
        var oldCh1 = ChapterSummaryEntity.builder().chapterNo(1).title("旧起").summary("立下货款约定")
                .arcStart(start).build();
        oldCh1.setManuscriptHash(ChapterManuscript.of(cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity
                .builder().chapterNo(1).title("旧起").content("正月初三立下字据。").build()).hash());
        var oldCh2 = ChapterSummaryEntity.builder().chapterNo(2).title("旧承").summary("花掉四两现银")
                .factChanges(List.of(new ChapterSummaryEntity.ArcFactChange("现银", "ASSET", "八两", "SET", "买米花了四两", 2))).build();
        var ch1Entity = cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity.builder()
                .chapterNo(1).title("旧起").content("正月初三立下字据。").build();
        var ch2Entity = cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity.builder()
                .chapterNo(2).title("旧承").content("正月里买米花了四两现银。").build();
        repo.commitChapter(dir, ch1Entity, List.of(oldCh1), null);
        repo.commitChapter(dir, ch2Entity, List.of(oldCh1, oldCh2), null);
        repo.writeStoryBible(dir, command(2, null));
        repo.writeStoryMeta(dir, new IStoryRepository.StoryMeta(0, "MINI_ARC"));

        fake.prose.add("正月十二，沈青找到客商商量延期。\n客商答应宽限十日。\n双方重新画押。");
        fake.reviewJson.add(reviewSpec("与客商重立宽限约定", List.of(3), null,
                List.of(factUpdate(null, "延期约定", "宽限十日", "SET", 1, 2, "客商答应宽限十日")), List.of()));

        ArmoryCommandEntity resume = command(1, null);
        resume.setResumeStoryDir(dir.getFileName().toString());
        generateService.generate(resume);

        assertEquals(List.of(1, 2, 3), repo.readChapterNumbers(dir));
        List<ChapterSummaryEntity> after = repo.readChapterSummaries(dir);
        assertEquals("旧起", after.get(0).getTitle());
        assertEquals(start.getGoal(), after.get(0).getArcStart().getGoal(), "旧章节记忆不被新流程回写");
        assertNull(after.get(0).getArcReview());
        assertNotNull(after.get(2).getArcReview());
        assertEquals(3, after.get(2).getArcReview().getStartChapter());

        // 旧视图里的“货款约定”与新幕新增的“延期约定”、变更后的“现银八两”共同存活（混合起点重放）
        var active = DynamicBible.currentFacts(after, 4, fake.currentStory);
        assertTrue(active.stream().anyMatch(f -> "下月初五结清三十两".equals(f.getValue())));
        assertTrue(active.stream().anyMatch(f -> "八两".equals(f.getValue())));
        assertTrue(active.stream().anyMatch(f -> "宽限十日".equals(f.getValue())));
    }

    @Test
    void shortChapterCutBelowThresholdIsMergedLosslesslyBeforeCommit() throws Exception {
        String longPara = "清晨开铺后伙计忙着清点绸缎匹数并核对客商预留单据，柜台内外井井有条。".repeat(45);
        String shortPara = "傍晚收摊前邻居顺路送来半碟桂花糕，两人寒暄两句便各自回屋。";
        fake.prose.add(longPara + "\n\n" + shortPara);
        // 剩余可交付章数充裕（5章），但模型把末尾几十字短过场切为独立第2章，程序须自动合入相邻章
        fake.reviewJson.add(reviewSpec("开铺清点后邻居送桂花糕", List.of(1, 2), null, List.of(), List.of()));
        fake.prose.add(longPara + "\n\n" + longPara);
        fake.reviewJson.add(reviewSpec("次日继续经营", List.of(1, 2), null, List.of(), List.of()));

        var result = generateService.generate(command(3, null));
        Path dir = tempWorkspace.resolve(result.getStoryDirName());
        assertEquals(List.of(1, 2, 3), repo.readChapterNumbers(dir));
        String ch1 = repo.readChapter(dir, 1).getContent();
        assertTrue(ch1.contains("桂花糕"), "过短碎章应无损并入第1章，不单独切出碎章");
        assertTrue(ch1.length() > longPara.length());
        assertEquals(Integer.valueOf(2), repo.readChapterSummaries(dir).get(2).getArcReview().getStartChapter(),
                "第1幕合并后实际交付1章，第2幕从第2章衔接交付2章凑齐3章");
    }

    @Test
    void selectionEvidenceReachesWriterWithoutChangingIdeaOrTimeInRecord() throws Exception {
        String longTail = "放学后她去街口粮行核对留货单，与伙计一起清点麻袋、过秤记账，一直忙到夕阳西下才收拾妥当。".repeat(25);
        fake.prose.add("2002年秋，沈青已经直接插班进了二年级，班主任安排她坐在前排。\n" + longTail);
        fake.reviewJson.add(reviewSpec("插班二年级并去粮行核对留货", List.of(2), "2002年秋", List.of(), List.of()));

        // 第 2 幕：排戏虚设“大班”，选材选入含“直接插班进了二年级”的 C1 并给出局部修正
        fake.planJson.add("{\"when\":\"次日\",\"conception\":\"沈青去粮行核对留货。\",\"queries\":[],\"outlineRef\":\"留货\"}");
        fake.planJson.add("{\"when\":\"幼儿园开学头一周\",\"conception\":\"林掌柜笑她“你才上幼儿园大班”。随后两人核对粮行留货单并商议货期。\",\"queries\":[\"二年级 班主任\"],\"outlineRef\":\"留货\"}");
        fake.selectJson.add("""
                {"ids":["C1"],
                 "corrections":[
                   {"field":"conception","original":"“你才上幼儿园大班”","replacement":"","sourceId":"C1","quote":"直接插班进了二年级"},
                   {"field":"when","original":"幼儿园开学头一周","replacement":"开学头一周","sourceId":"C1","quote":"直接插班进了二年级"}
                 ]}""");
        fake.prose.add("开学头一周，林掌柜把留货单递给沈青。\n两人核对完货期后各自忙去。");
        fake.reviewJson.add(reviewSpec("核对留货单", List.of(2), null, List.of(), List.of()));

        var result = generateService.generate(command(2, null));
        Path storyDir = tempWorkspace.resolve(result.getStoryDirName());

        String writer2 = fake.writerUserPrompts.get(1);
        assertTrue(writer2.contains("林掌柜笑她“你才上幼儿园大班”。随后两人核对粮行留货单"), writer2);
        assertTrue(writer2.contains("【大致时间意图】幼儿园开学头一周"), writer2);
        assertTrue(writer2.contains("直接插班进了二年级"), "绑定反证原段须送达写手");

        Path runDir;
        try (var runs = Files.list(storyDir.resolve("generation-records"))) {
            runDir = runs.filter(Files::isDirectory).findFirst().orElseThrow();
        }
        JSONObject record2 = JSON.parseObject(Files.readString(runDir.resolve("mini-arc-2-record.json"), StandardCharsets.UTF_8));
        assertTrue(record2.getJSONObject("idea").getString("conception").contains("幼儿园大班"), "原始 idea 必须保留");
        assertEquals(record2.getJSONObject("idea").getString("conception"), record2.getString("finalConception"));
        assertEquals("幼儿园开学头一周", record2.getString("finalWhen"));
        assertEquals(2, record2.getJSONObject("corrections").getJSONArray("evidence").size());
        assertTrue(record2.getJSONObject("corrections").getJSONArray("applied").isEmpty());
        assertFalse(record2.getJSONObject("corrections").getBooleanValue("reverted"));
    }
}
