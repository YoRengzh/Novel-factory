package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity;
import cn.novel.yonren.domain.novel.model.entity.QualityDebtEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.config.PromptBudgetProperties;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect;
import cn.novel.yonren.domain.novel.model.valobj.plan.FactReference;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.CharacterStateProjector;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowPriorityService;
import cn.novel.yonren.domain.novel.service.armory.memory.RollingOutlineService;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import cn.novel.yonren.domain.novel.service.armory.prompt.PromptBudgetGuard;
import cn.novel.yonren.types.enums.ChapterType;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.mockito.Spy;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 章节计划 prompt 装配测试（自 BuildChapterPlanPromptNodeTest 迁移，装配逻辑同址）：
 * 续写注入记忆前缀 + 全局起始章号，首发与现状一致；
 * 跨阶段批次按阶段蓝图分段，逐段限定章号区间与 finale 要求
 */
class ChapterPlanPromptServiceTest {

    @Mock
    private ChapterMemoryService chapterMemoryService;

    @Spy
    private RollingOutlineService rollingOutlineService = new RollingOutlineService();

    @Mock
    private StoryMemoryService storyMemoryService;

    @Mock
    private IStoryRepository storyRepository;

    /** 预算属性：默认值下不裁剪（既有用例行为不变），逐用例可调 */
    private final PromptBudgetProperties budgetProperties = new PromptBudgetProperties();

    /** 输入段总量守门：真实实现（spy）——淘汰/截断规则由 PromptBudgetGuardTest 覆盖 */
    @Spy
    private PromptBudgetGuard promptBudgetGuard = new PromptBudgetGuard(budgetProperties);

    @InjectMocks
    private ChapterPlanPromptService service;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
    }

    @Test
    void buildPlanPrompt_resumeContainsMemoryPrefixAndGlobalStartNo() {
        when(chapterMemoryService.buildMemoryBlocks(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(new PromptBudgetGuard.Block("近章摘要", 2, true, "【前情记忆标记】")));
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .chapterOffset(2)
                .chapterSummaries(List.of(ChapterSummaryEntity.builder().chapterNo(2).build()))
                .prevChapterTail("上一章结尾原文")
                .build();

        String prompt = service.buildPlanPrompt(ctx);

        assertTrue(prompt.startsWith("故事上下文"));
        assertTrue(prompt.contains("【前情记忆标记】"));
        assertTrue(prompt.contains("chapterNo 从 3 开始连续递增"));
        assertTrue(prompt.contains("\"chapterNo\":3"));
        assertTrue(prompt.contains("这是续写批次"));
    }

    @Test
    void rollingPlanStartsWithActualEndingAndQueriesByCurrentChapter() {
        var previous = ChapterSummaryEntity.builder().chapterNo(2).summary("她已退回门钥匙。").build();
        var blueprint = StageBlueprintEntity.builder().stageGoal("两人各自搬家").build();
        var context = DefaultArmoryFactory.DynamicContext.builder().storyContext("旧的安排").chapterOffset(2)
                .prevChapterTail("她把门钥匙推回桌对面。").chapterSummaries(List.of(previous)).build();
        String prompt = service.buildPlanPrompt(context, 3, 3, blueprint, true, null, null);
        assertTrue(prompt.indexOf("【上一章实际落点】") < prompt.indexOf("旧的安排"), prompt);
        assertTrue(prompt.contains("她把门钥匙推回桌对面。"), prompt);
        var query = ChapterPlanPromptService.referenceContext(
                cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext.builder().theme("现实").build(),
                blueprint, List.of(previous), 3, 3);
        assertEquals(3, query.getChapterNo());
        assertTrue(query.getChapterBrief().contains("已退回门钥匙"));
        assertTrue(query.getChapterBrief().contains("两人各自搬家"));
    }

    @Test
    void buildPlanPrompt_suppliesCompleteReferencesFromAvailableEarlierManuscripts() throws Exception {
        ReflectionTestUtils.setField(service, "chapterMemoryService",
                new ChapterMemoryService(new ForeshadowPriorityService()));
        Path storyDir = Path.of("test-story");
        var chapter = ChapterContentEntity.builder().chapterNo(1).title("浅采")
                .content("苏尘收起浅采牌。牌背刻着“只许在后山外围采药”。").build();
        var reference = new FactReference("ITEM", 1, ChapterManuscript.of(chapter).hash(),
                "浅采牌", "持有，仅限外围", "牌背刻着“只许在后山外围采药”");
        var selectedSummary = ChapterSummaryEntity.builder().chapterNo(1).title(chapter.getTitle())
                .summary("苏尘领到浅采牌。").manuscriptHash(reference.manuscriptHash())
                .itemStates(List.of(new ChapterSummaryEntity.StateEntry(
                        reference.subject(), reference.status(), reference.evidence()))).build();
        var unreadable = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash("a".repeat(64))
                .itemStates(List.of(new ChapterSummaryEntity.StateEntry("旧信", "封存", "原文"))).build();
        var future = ChapterSummaryEntity.builder().chapterNo(3).manuscriptHash("b".repeat(64))
                .itemStates(List.of(new ChapterSummaryEntity.StateEntry("钥匙", "取得", "原文"))).build();
        when(storyRepository.readChapter(storyDir, 1)).thenReturn(chapter);
        when(storyRepository.readChapter(storyDir, 2)).thenThrow(new IOException("来源不可读"));
        var context = DefaultArmoryFactory.DynamicContext.builder().storyContext("苏尘继续采药。")
                .chapterOffset(2).storyDir(storyDir).chapterSummaries(List.of(selectedSummary, unreadable, future))
                .build();

        String prompt = service.buildPlanPrompt(context);

        assertTrue(prompt.contains("【前章剧情摘要】"));
        String referencesJson = prompt.lines()
                .dropWhile(line -> !line.startsWith("【可引用的正式事实】"))
                .skip(1).findFirst().orElseThrow();
        ObjectMapper mapper = new ObjectMapper();
        assertEquals(mapper.valueToTree(List.of(reference)), mapper.readTree(referencesJson));
        verify(storyRepository, never()).readChapter(storyDir, 3);

        budgetProperties.setPlanPrefixChars(180);
        String smallPrompt = service.buildPlanPrompt(context);
        assertFalse(smallPrompt.contains("【可引用的正式事实】"));
        assertFalse(smallPrompt.contains(reference.manuscriptHash()));
        assertTrue(smallPrompt.contains("没有完整可核验来源时 entryStates=[]、constraints=[]"));
    }

    @Test
    void buildPlanPrompt_exposesOnlyVisibleConfirmedCharacterIdsFromBoundHistory() {
        ReflectionTestUtils.setField(service, "chapterMemoryService",
                new ChapterMemoryService(new ForeshadowPriorityService()));
        var permit = knowledge("浅采牌限制", "浅采牌只许在后山外围采药", "苏尘知道浅采牌只许在后山外围采药。");
        var westGate = knowledge("药库入口", "药库入口在西门", "苏尘知道药库入口在西门。");
        var first = bindHistory(1, permit.evidence() + "\n" + westGate.evidence(), List.of(permit, westGate), List.of());
        var eastGate = knowledge("药库入口", "药库入口在东门", "苏尘知道药库入口在东门。");
        var second = bindHistory(2, "苏尘把木牌塞回衣襟。", List.of(eastGate), List.of(first));
        var watch = knowledge("换班时辰", "看守在正午换班", "苏尘知道看守在正午换班。");
        var future = bindHistory(3, watch.evidence(), List.of(watch), List.of(first, second));
        assertEquals(2, first.getCharacterEffects().size(), "夹具中的历史事实必须由真实正文绑定");
        assertEquals(1, future.getCharacterEffects().size(), "对照编号来自同一套绑定机制");
        String permitId = first.getCharacterEffects().get(0).factId();
        String unresolvedId = first.getCharacterEffects().get(1).factId();
        String futureId = future.getCharacterEffects().get(0).factId();
        assertEquals(List.of(eastGate), second.getPendingCharacterEffects(), "缺少正文引文的候选必须待核");
        var context = DefaultArmoryFactory.DynamicContext.builder().storyContext("苏尘继续采药。")
                .chapterOffset(2).chapterSummaries(List.of(first, second, future)).build();

        String prompt = service.buildPlanPrompt(context, 3, 3, null, false, null, null);

        assertTrue(prompt.contains("【人物状态】只代表该人物已确认的状态"), prompt);
        assertTrue(prompt.contains(permitId + "｜苏尘｜KNOWLEDGE/ESTABLISHED｜浅采牌限制：浅采牌只许在后山外围采药"), prompt);
        assertTrue(prompt.contains("仅填本次输入【人物状态】中实际列出的 character-fact- 编号"), prompt);
        assertFalse(prompt.contains(unresolvedId), prompt);
        assertFalse(prompt.contains(futureId), prompt);

        budgetProperties.setPlanPrefixChars(80);
        String tightPrompt = service.buildPlanPrompt(context, 3, 3, null, false, null, null);
        assertFalse(tightPrompt.contains("【人物状态】"), tightPrompt);
        assertFalse(tightPrompt.contains("character-fact-"), tightPrompt);
        assertTrue(tightPrompt.contains("knowledgeRefs 与 steps.requires 如需填写，一律填 []"), tightPrompt);
    }

    @Test
    void buildPlanPrompt_tinyBudgetDoesNotExposeAForcedTruncatedCharacterFactBlock() {
        var permit = knowledge("浅采牌限制", "浅采牌只许在后山外围采药", "苏尘知道浅采牌只许在后山外围采药。");
        var source = bindHistory(1, permit.evidence(), List.of(permit), List.of());
        assertEquals(1, source.getCharacterEffects().size(), "确保窄预算确实在尝试装配一个已确认编号");
        var context = DefaultArmoryFactory.DynamicContext.builder().chapterOffset(1)
                .chapterSummaries(List.of(source)).build();
        budgetProperties.setPlanPrefixChars(95);

        String prompt = service.buildPlanPrompt(context);

        assertTrue(prompt.startsWith("\n\n请先规划完整章节计划"), prompt);
        assertFalse(prompt.contains("【人物状态】"), prompt);
        assertFalse(prompt.contains("character-fact-"), prompt);
    }

    private static CharacterEffect knowledge(String key, String value, String evidence) {
        return new CharacterEffect("苏尘", CharacterEffect.Kind.KNOWLEDGE, key, CharacterEffect.State.ESTABLISHED,
                value, evidence, "正文明确描写", null, new CharacterEffect.EvidenceSupport(
                        1, CharacterEffect.Attribution.EXPLICIT_NARRATION, "苏尘", evidence,
                        null, null, null, null, null));
    }

    private static ChapterSummaryEntity bindHistory(int no, String content, List<CharacterEffect> effects,
                                                     List<ChapterSummaryEntity> prior) {
        var manuscript = new ChapterManuscript(no, "采药", content);
        var summary = ChapterSummaryEntity.builder().chapterNo(no).title(manuscript.title())
                .summary(content).manuscriptHash(manuscript.hash()).characterEffects(effects).build();
        CharacterStateProjector.bind(summary, manuscript, prior, true);
        return summary;
    }

    @Test
    void buildPlanPrompt_worldLanguageRuleIsGenreAware() {
        DefaultArmoryFactory.DynamicContext urban = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .storyContextEntity(StoryContextEntity.builder()
                        .theme("都市重生").style("年代成长").build())
                .build();
        String urbanPrompt = service.buildPlanPrompt(urban);
        assertTrue(urbanPrompt.contains("人物身份一致的世界内语言"));
        assertFalse(urbanPrompt.contains("灵气、阵纹、符箓"), "非 fantasy 规划不得注入仙侠词表");

        DefaultArmoryFactory.DynamicContext fantasy = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .storyContextEntity(StoryContextEntity.builder()
                        .theme("仙侠修真").style("热血").build())
                .build();
        String fantasyPrompt = service.buildPlanPrompt(fantasy);
        assertTrue(fantasyPrompt.contains("灵气、阵纹、符箓"));
        assertTrue(fantasyPrompt.contains("不进入计划事件名词"));
    }

    @Test
    void buildPlanPrompt_firstRunHasNoMemoryPrefix() {
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .build();

        String prompt = service.buildPlanPrompt(ctx);

        assertTrue(prompt.contains("chapterNo 从 1 开始连续递增"));
        assertTrue(prompt.contains("\"chapterNo\":1"));
        // 首发不注入记忆前缀（要求文本中可出现"前情记忆"字样的条件指令，此处只校验前缀本体）
        assertFalse(prompt.contains("以下为前情记忆"));
        assertFalse(prompt.contains("这是续写批次"));
    }

    @Test
    void buildPlanPrompt_resumeKeepsCountAndTypeRequirements() {
        when(chapterMemoryService.buildMemoryBlocks(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(new PromptBudgetGuard.Block("近章摘要", 2, true, "【前情记忆标记】")));
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .chapterOffset(6)
                .chapterSummaries(List.of(ChapterSummaryEntity.builder().chapterNo(6).build()))
                .build();

        String prompt = service.buildPlanPrompt(ctx);

        assertTrue(prompt.contains("章节数量必须等于输入的章节数量"));
        assertTrue(prompt.contains("chapterType"));
    }

    @Test
    void buildPlanPrompt_hardForeshadowsRequireExplicitEvaluation() {
        when(chapterMemoryService.buildMemoryBlocks(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(new PromptBudgetGuard.Block("近章摘要", 2, true, "【前情记忆标记】")));
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .build();

        String prompt = service.buildPlanPrompt(ctx);

        // 评估制：硬级必须逐条评估（相关则回收、无关需说明理由），但不强排——反注水
        assertTrue(prompt.contains("标【硬】的条目"));
        assertTrue(prompt.contains("必须逐条显式评估"));
        assertTrue(prompt.contains("与本章场景无关：一句理由"));
        assertTrue(prompt.contains("标【软】的条目"));
        assertTrue(prompt.contains("每章合计至多安排 1 条回收"));
    }

    @Test
    void buildPlanPrompt_conflictAsymmetryInstruction() {
        when(chapterMemoryService.buildMemoryBlocks(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(new PromptBudgetGuard.Block("近章摘要", 2, true, "【前情记忆标记】")));
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .build();

        String prompt = service.buildPlanPrompt(ctx);

        assertFalse(prompt.contains("【禁止对称出场】"));
        assertFalse(prompt.contains("两次危机之间必须"));
        assertTrue(prompt.contains("多方冲突的出场顺序、信息差与时间差按情境决定"));
    }

    @Test
    void buildPlanPrompt_spellsOutFactReferenceShape() throws Exception {
        when(chapterMemoryService.buildMemoryBlocks(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(new PromptBudgetGuard.Block("近章摘要", 2, true, "【前情记忆标记】")));
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .build();

        String prompt = service.buildPlanPrompt(ctx);

        assertTrue(prompt.contains("每个元素都必须是 FactReference 对象"));
        assertTrue(prompt.contains("完整六字段 ledger/chapterNo/manuscriptHash/subject/status/evidence"));
        assertTrue(prompt.contains("从本次输入提供的真实来源逐字段原样复制"));
        assertTrue(prompt.contains("没有完整可核验来源时 entryStates=[]、constraints=[]"));
        assertTrue(prompt.contains("禁止写成裸字符串"));
        assertTrue(prompt.contains("禁止为凑字段编造章号、manuscriptHash、状态或正文引文"));
        assertTrue(prompt.contains("拟发生的场景结果不能充当历史来源"));
        assertTrue(prompt.contains("占位文字不是事实，不能作为引用"));
        assertTrue(prompt.contains("chapterNo 实际应复制来源中的整数章号"));

        // 单列形状是合法 JSON，占位值不可当作历史事实。
        int shapeMarker = prompt.indexOf("【FactReference 元素形状】");
        int schemaMarker = prompt.indexOf(ChapterPlanPromptService.PLAN_SCHEMA_MARKER);
        assertTrue(shapeMarker >= 0 && shapeMarker < schemaMarker);
        int shapeStart = prompt.indexOf("\n{", shapeMarker);
        assertTrue(shapeStart > shapeMarker && shapeStart < schemaMarker);
        JsonNode shape = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readTree(prompt.substring(shapeStart, schemaMarker).trim());
        assertTrue(shape.isObject());
        assertEquals(6, shape.size());
        for (String field : List.of("ledger", "chapterNo", "manuscriptHash", "subject", "status", "evidence")) {
            assertTrue(shape.has(field), field);
            assertTrue(shape.get(field).isTextual(), "形状示例使用明确占位文字：" + field);
            assertTrue(shape.get(field).asText().contains("来源"), field);
        }
    }

    @Test
    void buildPlanPrompt_jsonExampleKeepsHistoricalReferencesEmptyWithoutSources() throws Exception {
        when(chapterMemoryService.buildMemoryBlocks(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of());
        ObjectMapper mapper = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        for (int offset : List.of(0, 6)) {
            DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                    .storyContext("故事上下文")
                    .chapterOffset(offset)
                    .build();

            String prompt = service.buildPlanPrompt(ctx);
            String schemaPrefix = ChapterPlanPromptService.PLAN_SCHEMA_MARKER + ":";
            int schemaMarker = prompt.indexOf(schemaPrefix);
            assertTrue(schemaMarker >= 0);
            JsonNode example = mapper.readTree(prompt.substring(schemaMarker + schemaPrefix.length()).trim());

            assertTrue(example.isObject());
            assertTrue(example.path("chapters").isArray());
            assertEquals(1, example.path("chapters").size());
            JsonNode chapter = example.path("chapters").get(0);
            assertEquals(offset + 1, chapter.path("chapterNo").asInt());
            assertEquals(2, chapter.path("schemaVersion").asInt());
            assertTrue(chapter.path("scenes").isArray());
            assertEquals(1, chapter.path("scenes").size());
            for (JsonNode scene : chapter.path("scenes")) {
                assertTrue(scene.path("entryStates").isArray());
                assertTrue(scene.path("entryStates").isEmpty(), "无完整来源时不得示范历史事实");
                JsonNode constraints = scene.path("causality").path("constraints");
                assertTrue(constraints.isArray());
                assertTrue(constraints.isEmpty(), "总体示例不得用占位来源填充 constraints");
            }
        }
    }

    @Test
    void buildPlanPrompt_stageBlueprintMilestoneFraming() {
        when(chapterMemoryService.buildMemoryBlocks(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(new PromptBudgetGuard.Block("近章摘要", 2, true, "【前情记忆标记】")));
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .build();

        String prompt = service.buildPlanPrompt(ctx);

        // 蓝图任务只作方向语境：自然推进可写入计划，严禁配额化注水或提前透支高潮
        assertTrue(prompt.contains("【阶段蓝图】"));
        assertTrue(prompt.contains("方向语境"));
        assertTrue(prompt.contains("无需每章都推进任务"));
        assertTrue(prompt.contains("严禁为凑任务强行编造事件"));
    }

    @Test
    void buildPlanPrompt_segmentScopesChapterRangeAndStartNo() {
        when(chapterMemoryService.buildMemoryBlocks(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(new PromptBudgetGuard.Block("近章摘要", 2, true, "【前情记忆标记】")));
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .chapterOffset(10)
                .chapterSummaries(List.of(ChapterSummaryEntity.builder().chapterNo(10).build()))
                .build();
        // 收官卷蓝图（finalVolumeDeclared + EPILOGUE）：末段承担全书收束要求
        StageBlueprintEntity finalVolume = StageBlueprintEntity.builder()
                .stageNo(2).startChapter(11).endChapter(55)
                .finalVolumeDeclared(true).storyPhase("EPILOGUE")
                .build();

        String prompt = service.buildPlanPrompt(ctx, 11, 17, finalVolume, true, null, null);

        assertTrue(prompt.contains("本段只规划第 11 章至第 17 章（共 7 章）"));
        assertTrue(prompt.contains("chapterNo 从 11 开始连续递增"));
        assertTrue(prompt.contains("\"chapterNo\":11"));
        // 末段承担全书收束要求
        assertTrue(prompt.contains("只有收官卷的最后一章才标 finale"));
        assertTrue(prompt.contains("remainingFinaleBeats 必须在正文中全部完成"));
    }

    @Test
    void buildPlanPrompt_middleSegmentRelaxesFinaleRequirement() {
        when(chapterMemoryService.buildMemoryBlocks(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(new PromptBudgetGuard.Block("近章摘要", 2, true, "【前情记忆标记】")));
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .chapterOffset(10)
                .build();

        String prompt = service.buildPlanPrompt(ctx, 11, 17, blueprint(2, 11, 55), false, null, null);

        // 非末段：不要求段尾标 finale，避免卷末收束章提前出现
        assertFalse(prompt.contains("只有收官卷的最后一章才标 finale"));
        assertTrue(prompt.contains("本段末章不得因批次结束而标 finale"));
    }

    @Test
    void buildPlanPrompt_segmentUsesItsOwnBlueprintInMemoryPrefix() {
        StageBlueprintEntity stage2 = blueprint(2, 11, 55);
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .chapterSummaries(List.of(ChapterSummaryEntity.builder().chapterNo(10).build()))
                .stageBlueprint(blueprint(1, 1, 10))
                .build();

        service.buildPlanPrompt(ctx, 11, 17, stage2, true, null, null);

        // 记忆子块必须按段归属蓝图构造（第 5 个入参），而非上下文默认蓝图
        ArgumentCaptor<StageBlueprintEntity> captor = ArgumentCaptor.forClass(StageBlueprintEntity.class);
        verify(chapterMemoryService).buildMemoryBlocks(any(), any(), any(), any(), captor.capture(), any(), any(), any());
        assertSame(stage2, captor.getValue());
    }

    @Test
    void buildPlanPrompt_passesQualityDebtsIntoMemoryPrefix() {
        // 规划层必须看到审校确认的质量债（与正文层同源）：此前传 null，规划会把已标记的
        // 劣质模式（重复套路/低密度编排）再安排一遍，写作层只能照办
        List<QualityDebtEntity> debts = List.of(QualityDebtEntity.builder().chapterNo(5).resolved(false).build());
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .chapterOffset(5)
                .chapterSummaries(List.of(ChapterSummaryEntity.builder().chapterNo(5).build()))
                .qualityDebts(debts)
                .build();

        service.buildPlanPrompt(ctx);

        ArgumentCaptor<List<QualityDebtEntity>> captor = ArgumentCaptor.forClass(List.class);
        verify(chapterMemoryService).buildMemoryBlocks(any(), any(), any(), captor.capture(), any(), any(), any(), any());
        assertSame(debts, captor.getValue(), "质量债必须按上下文实例原样传入，缺省不得回落为 null");
    }

    @Test
    void buildPlanPrompt_gatesInputSegmentButKeepsPlanContract() {
        // 输入段总量守门：故事设定 + 记忆前缀会随连载增长；超限时截断输入段，
        // 但"要求"与 schema 段属于规划契约，必须原样保留
        budgetProperties.setPlanPrefixChars(300);
        // 记忆子块 priority=1（高于设定段的 5）：超限时应保住记忆、丢设定
        when(chapterMemoryService.buildMemoryBlocks(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(new PromptBudgetGuard.Block("近章摘要", 1, true, "记忆".repeat(500))));
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("设定".repeat(500))
                .build();

        String prompt = service.buildPlanPrompt(ctx);

        assertTrue(prompt.contains("[本块已按前缀总预算截断]"), "超限输入段应被截断");
        assertTrue(prompt.startsWith("记忆"), "存储更久的前情记忆优先保留（priority 更高）并排在最前");
        assertFalse(prompt.contains("设定".repeat(50)), "预算耗尽后设定段应被丢弃");
        assertTrue(prompt.contains("请先规划完整章节计划"), "规划契约段不得被裁");
        assertTrue(prompt.contains("\"chapterNo\":1"), "输出 schema 不得被裁");
    }

    @Test
    void buildPlanPrompt_injectsEntryConstraintsGuardrail() {
        // 分段蓝图带进入护栏：护栏清单必须出现在规划 prompt 中，并要求先补齐过渡
        StageBlueprintEntity stage2 = blueprint(2, 11, 55);
        stage2.setEntryConstraints(List.of("主角已突破至炼气九层", "幽冥谷与外门已公开敌对"));
        when(chapterMemoryService.buildMemoryBlocks(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of());
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .chapterSummaries(List.of(ChapterSummaryEntity.builder().chapterNo(10).build()))
                .build();

        String prompt = service.buildPlanPrompt(ctx, 11, 20, stage2, true, null, null);

        assertTrue(prompt.contains("【阶段进入护栏】"));
        assertTrue(prompt.contains("主角已突破至炼气九层"));
        assertTrue(prompt.contains("幽冥谷与外门已公开敌对"));
        assertTrue(prompt.contains("过渡补齐"));
    }

    @Test
    void buildPlanPrompt_noEntryConstraintsOmitsGuardrail() {
        when(chapterMemoryService.buildMemoryBlocks(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of());
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .build();

        String prompt = service.buildPlanPrompt(ctx, 1, 10, blueprint(1, 1, 10), true, null, null);

        assertFalse(prompt.contains("【阶段进入护栏】"));
    }

    @Test
    void settlementRecovery_capsInjectionAndPrioritizesMostStagnant() {
        // 15 条限期回收（埋设章号 1~15），注入上限 12：取滞留最久（章号最小）的 12 条，余 3 条留池
        List<ForeshadowSettlementEntity.SettlementDecision> decisions = new ArrayList<>();
        for (int ch = 1; ch <= 15; ch++) {
            decisions.add(ForeshadowSettlementEntity.SettlementDecision.builder()
                    .content("未填伏笔" + ch).chapterNo(ch)
                    .decision(ForeshadowSettlementEntity.DECISION_RECOVER).reason("连接点" + ch)
                    .build());
        }
        List<ForeshadowSettlementEntity> settlements = List.of(ForeshadowSettlementEntity.builder()
                .stageNo(4).stageEndChapter(60).decisions(decisions).build());

        StringBuilder sb = new StringBuilder();
        ChapterPlanPromptService.appendSettlementRecovery(sb, settlements, 61);

        String prompt = sb.toString();
        assertTrue(prompt.contains("【卷末清账·限期回收】"));
        assertTrue(prompt.contains("未填伏笔1（第1章埋设；连接点：连接点1）"));
        assertTrue(prompt.contains("未填伏笔12（第12章埋设；连接点：连接点12）"));
        assertFalse(prompt.contains("未填伏笔13（第13章埋设"));
        assertTrue(prompt.contains("另有 3 条经裁决可自然兑现的未填伏笔本段暂不安排"));
    }

    @Test
    void settlementRecovery_otherSegmentStartGetsNothing() {
        // 结算阶段末章 60 只对起点 61 的段生效；起点 62（段中/无对应结算）不注入
        List<ForeshadowSettlementEntity> settlements = List.of(ForeshadowSettlementEntity.builder()
                .stageNo(4).stageEndChapter(60)
                .decisions(List.of(ForeshadowSettlementEntity.SettlementDecision.builder()
                        .content("未填伏笔").chapterNo(4)
                        .decision(ForeshadowSettlementEntity.DECISION_RECOVER).reason("连接点").build()))
                .build());

        StringBuilder sb = new StringBuilder();
        ChapterPlanPromptService.appendSettlementRecovery(sb, settlements, 62);

        assertTrue(sb.isEmpty());
    }

    @Test
    void densityFeedback_lowDensityChapterInjectsInstruction() {
        // 最近窗口内有有效字 < 1500 的章节 → 注入密度反馈
        List<ChapterSummaryEntity> summaries = new ArrayList<>();
        for (int ch = 1; ch <= 5; ch++) {
            summaries.add(ChapterSummaryEntity.builder()
                    .chapterNo(ch).validChars(2000).keyEventCount(3).build());
        }
        summaries.get(3).setValidChars(1100);
        summaries.get(3).setKeyEventCount(2);

        StringBuilder sb = new StringBuilder();
        ChapterPlanPromptService.appendDensityFeedback(sb, summaries);

        String text = sb.toString();
        assertTrue(text.contains("【篇幅观测】"));
        assertTrue(text.contains("第4章（实际 1100 有效字 / 2 个关键事件）"));
        assertTrue(text.contains("仅凭字数不能判定供给不足"));
        assertFalse(text.contains("关键事件 ≥ 3"));
        assertFalse(text.contains("≥ 4 个"));
        assertTrue(text.contains("保留其篇幅和静场功能"));
    }

    @Test
    void densityFeedback_transitionChapterIsExempt() {
        // 过渡章本就是有意留白：不得计入"供给不足"，否则规划层会给过渡章也塞满事件（每章换场的成因之一）
        List<ChapterSummaryEntity> summaries = new ArrayList<>();
        for (int ch = 1; ch <= 5; ch++) {
            summaries.add(ChapterSummaryEntity.builder()
                    .chapterNo(ch).validChars(2000).keyEventCount(3).build());
        }
        summaries.get(3).setValidChars(900);
        summaries.get(3).setKeyEventCount(1);
        summaries.get(3).setChapterType(ChapterType.TRANSITION.getCode());

        StringBuilder sb = new StringBuilder();
        ChapterPlanPromptService.appendDensityFeedback(sb, summaries);

        assertFalse(sb.toString().contains("【密度反馈】"), "过渡章不应触发密度反馈");
    }

    @Test
    void placeTrajectory_isInjectedWithBudgetAndChurnWarning() {
        // 地点轨迹回灌：规划层此前完全看不到地点信息，导致每章换场
        List<ChapterSummaryEntity> summaries = new ArrayList<>();
        for (int ch = 1; ch <= 6; ch++) {
            summaries.add(ChapterSummaryEntity.builder()
                    .chapterNo(ch)
                    .placePoint("地点" + ch)   // 6 章 6 个地点 = 每章一个新地点
                    .build());
        }

        String block = cn.novel.yonren.domain.novel.service.armory.quality.PlaceTrajectoryPolicy
                .renderTrajectory(summaries);

        assertNotNull(block);
        assertTrue(block.contains("【地点轨迹】"));
        assertTrue(block.contains("第1章：地点1"));
        assertTrue(block.contains("新增地点 ≤ 3"));
        assertTrue(block.contains("严禁每章换新场景"));
        assertTrue(block.contains("⚠ 警示"), "每章一个新地点必须触发警示");
    }

    @Test
    void placeTrajectory_reusedPlaceHasNoChurnWarning() {
        List<ChapterSummaryEntity> summaries = new ArrayList<>();
        for (int ch = 1; ch <= 6; ch++) {
            summaries.add(ChapterSummaryEntity.builder()
                    .chapterNo(ch).placePoint(ch <= 4 ? "讲堂" : "后山禁地")
                    .build());
        }

        String block = cn.novel.yonren.domain.novel.service.armory.quality.PlaceTrajectoryPolicy
                .renderTrajectory(summaries);

        assertNotNull(block);
        assertTrue(block.contains("讲堂×4"), "复用地点应被列出供规划层继续复用");
        assertFalse(block.contains("⚠ 警示"), "有复用即不算每章换场");
    }

    @Test
    void densityFeedback_allDenseEnough_injectsNothing() {
        List<ChapterSummaryEntity> summaries = new ArrayList<>();
        for (int ch = 1; ch <= 3; ch++) {
            summaries.add(ChapterSummaryEntity.builder()
                    .chapterNo(ch).validChars(2200).keyEventCount(3).build());
        }

        StringBuilder sb = new StringBuilder();
        ChapterPlanPromptService.appendDensityFeedback(sb, summaries);

        assertTrue(sb.isEmpty());
    }

    @Test
    void densityFeedback_legacyNullValidChars_skipped() {
        // 老数据 validChars 为 null 的章节不参与判定（宁可漏报不误伤）
        List<ChapterSummaryEntity> summaries = List.of(
                ChapterSummaryEntity.builder().chapterNo(1).build(),
                ChapterSummaryEntity.builder().chapterNo(2).validChars(2000).keyEventCount(3).build());

        StringBuilder sb = new StringBuilder();
        ChapterPlanPromptService.appendDensityFeedback(sb, summaries);

        assertTrue(sb.isEmpty());
    }

    @Test
    void densityFeedback_onlyLooksBackFiveChapters() {
        // 第 1 章低密度但超出回看窗口（最近 5 章为 3-7），不注入
        List<ChapterSummaryEntity> summaries = new ArrayList<>();
        summaries.add(ChapterSummaryEntity.builder().chapterNo(1).validChars(800).keyEventCount(1).build());
        for (int ch = 2; ch <= 7; ch++) {
            summaries.add(ChapterSummaryEntity.builder()
                    .chapterNo(ch).validChars(2500).keyEventCount(3).build());
        }

        StringBuilder sb = new StringBuilder();
        ChapterPlanPromptService.appendDensityFeedback(sb, summaries);

        assertTrue(sb.isEmpty(), "窗口外的早期章节不回溯");
    }

    // ---- 悬念推进锚：主线原地转圈的结构性防线 ----

    @Test
    void buildPlanPrompt_injectsSuspenseLadderAnchorAndSchema() {
        List<String> ladder = List.of("双方都不知道对方身份", "一方起疑并留下物证", "双方各持证据", "身份被公开摊牌");
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .stageBlueprint(StageBlueprintEntity.builder()
                        .stageNo(1).stageGoal("目标")
                        .coreSuspense("双方的真实身份何时暴露")
                        .suspenseLadder(ladder)
                        .build())
                .build();

        String prompt = service.buildPlanPrompt(ctx);

        assertTrue(prompt.contains("【悬念推进锚】"), "档位表必须摆到规划那一刻");
        assertTrue(prompt.contains("双方的真实身份何时暴露"), "核心悬念要一并给出");
        assertTrue(prompt.contains("1. 双方都不知道对方身份"), "档位要带序呈现，模型才能按序回填");
        assertTrue(prompt.contains("不得连续 3 章"), "规则要写明，否则模型不知道会被机械驳回");
        assertTrue(prompt.contains("suspenseBeat"), "要求段与 schema 都要有该字段");
        assertTrue(prompt.contains("\"suspenseBeat\":\"档位表原文之一\""), "JSON schema 必须回填字段");
    }

    @Test
    void buildPlanPrompt_allowsVerifiedFineProgressWithoutForcingRungChangeOrBeatPadding() {
        StageBlueprintEntity blueprint = StageBlueprintEntity.builder()
                .stageNo(1).startChapter(1).endChapter(80)
                .suspenseLadder(List.of("双方不知", "一方持证", "公开摊牌"))
                .mainLineByChapter(List.of(
                        new StageBlueprintEntity.MainLineBeat(1, "林舟拿到带封印的账册"),
                        new StageBlueprintEntity.MainLineBeat(2, "沈宁决定隐瞒证人住址"),
                        new StageBlueprintEntity.MainLineBeat(3, "周砚拒绝提供仓库钥匙")))
                .build();
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .stageBlueprint(blueprint).chapterSummaries(List.of()).build();

        String prompt = service.buildPlanPrompt(ctx, 1, 3, blueprint, false, null, null);

        assertTrue(prompt.contains("允许多章同档"), prompt);
        assertTrue(prompt.contains("mainLineAdvance 已与蓝图逐字对表"), prompt);
        assertTrue(prompt.contains("去掉章号/线名/档位"), prompt);
        assertTrue(prompt.contains("mainLineAdvance 只作蓝图原文追溯"), prompt);
        assertTrue(prompt.contains("不重演旧事件，不推翻既成事实"), prompt);
        assertTrue(prompt.contains("intention/resistance/outcome 写清承接后的行动、阻力和结果"), prompt);
        assertTrue(prompt.contains("function 或 causality.steps[].because 交代调整依据"), prompt);
        assertTrue(prompt.contains("第1章：林舟拿到带封印的账册"), prompt);
        assertTrue(prompt.contains("不要给 suspenseBeat 追加文字"), prompt);
        assertTrue(prompt.contains("无蓝图或缺少可核验细推进时保留原门禁"), prompt);
        assertFalse(prompt.contains("宁可让悬念早一点挑明"), prompt);
        assertFalse(prompt.contains("在档位原文**之后**附本章独有的推进子项"), prompt);
        assertFalse(prompt.contains("**相邻两章的 suspenseBeat 不得逐字相同**"), prompt);
    }

    @Test
    void buildPlanPrompt_omitsAnchorWithoutLadder() {
        // 无蓝图模式 / 老故事：不注入锚块（校验侧同样会跳过，不得凭空判定）
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .stageBlueprint(blueprint(1, 1, 6))
                .build();

        String prompt = service.buildPlanPrompt(ctx);

        assertFalse(prompt.contains("【悬念推进锚】"));
    }

    // ---- 导演通道：作者创作要点注入规划 prompt 顶部 ----

    @Test
    void buildPlanPrompt_creativeNotesInjectedAtTop() {
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .creativeNotes("金手指是完整记忆，禁止发明记忆迷雾；第1章必须展示信息差的第一笔价值")
                .build();

        String prompt = service.buildPlanPrompt(ctx);

        assertTrue(prompt.contains("【本批创作要点·作者指令】"), "作者指令块必须存在");
        assertTrue(prompt.contains("禁止发明记忆迷雾"));
        assertTrue(prompt.contains("与既有约束冲突时以本清单为准"), "冲突优先级声明缺失");
        // 在最顶部：先于故事设定出现
        assertTrue(prompt.indexOf("本批创作要点") < prompt.indexOf("故事上下文"),
                "作者指令必须先于故事设定（prompt 最顶部）");
    }

    @Test
    void buildPlanPrompt_withoutNotes_hasNoDirectorBlock() {
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .build();

        String prompt = service.buildPlanPrompt(ctx);

        assertFalse(prompt.contains("本批创作要点"), "未传要点时不得出现导演块");
    }

    private StageBlueprintEntity blueprint(int stageNo, int start, Integer end) {
        return StageBlueprintEntity.builder()
                .stageNo(stageNo)
                .startChapter(start)
                .endChapter(end)
                .build();
    }

    // ==================== 章级主线推进注入块 ====================

    /**
     * 注入块只渲染**本段用得到的章**：蓝图按 15 章窗产出，而一段通常只有 5 章——* 全量渲染纯占前缀预算（而前缀预算实测长期 99-100%）。
     */
    @Test
    void appendMainLineBlock_rendersOnlyChaptersInSegment() {
        StageBlueprintEntity blueprint = StageBlueprintEntity.builder()
                .startChapter(11).endChapter(25)
                .mainLineByChapter(List.of(
                        new StageBlueprintEntity.MainLineBeat(11, "首次察觉异样"),
                        new StageBlueprintEntity.MainLineBeat(12, "向师姐试探"),
                        new StageBlueprintEntity.MainLineBeat(13, "确认识海被侵"),
                        new StageBlueprintEntity.MainLineBeat(14, "本段之外，不该渲染")))
                .build();
        StringBuilder sb = new StringBuilder();

        ChapterPlanPromptService.appendMainLineBlock(sb, blueprint, 11, 13);
        String text = sb.toString();

        assertTrue(text.contains("【章级主线推进】"), text);
        assertTrue(text.contains("第11章：首次察觉异样"), text);
        assertTrue(text.contains("第13章：确认识海被侵"), text);
        assertFalse(text.contains("第14章"), "段外章节不得渲染：" + text);
        assertTrue(text.contains("逐字取自"), "必须写明是照抄而非自由发挥：" + text);
    }

    /** 蓝图无该字段（老数据/补采失败）→ 整块不出现；不能提一个不存在的块让模型去猜 */
    @Test
    void appendMainLineBlock_absentWhenBlueprintHasNoField() {
        StringBuilder sb = new StringBuilder();

        ChapterPlanPromptService.appendMainLineBlock(sb, blueprint(1, 1, 10), 1, 5);

        assertEquals("", sb.toString());
    }

    /** 排期窗与段无交集（越界）→ 不渲染，避免出现空块 */
    @Test
    void appendMainLineBlock_absentWhenNoOverlap() {
        StageBlueprintEntity blueprint = StageBlueprintEntity.builder()
                .startChapter(11).endChapter(25)
                .mainLineByChapter(List.of(
                        new StageBlueprintEntity.MainLineBeat(11, "首次察觉异样")))
                .build();
        StringBuilder sb = new StringBuilder();

        ChapterPlanPromptService.appendMainLineBlock(sb, blueprint, 30, 34);

        assertEquals("", sb.toString());
    }

    // ==================== 输出 JSON 示例（= 模型的有效 schema） ====================

    /**
     * **回归：`mainLineAdvance` 必须出现在输出 JSON 示例里**。
     *
     * 实测教训：只写要求（8.2）与注入块、**漏了示例里的字段**，
     * 结果 qwen3.7-max 五章全部不回填 `mainLineAdvance`，闸门打回重规划后依然为空，
     * 只能二次放行。**要求文本 ≠ 契约，字段不进示例就等于不存在。**
     */
    @Test
    void segmentPrompt_declaresMainLineAdvanceInJsonExample() {
        StageBlueprintEntity blueprint = StageBlueprintEntity.builder()
                .stageNo(3).startChapter(16).endChapter(20)
                .mainLineByChapter(List.of(
                        new StageBlueprintEntity.MainLineBeat(16, "首次登门受挫")))
                .build();
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .stageBlueprint(blueprint)
                .chapterSummaries(new ArrayList<>())
                .build();

        String prompt = service.buildPlanPrompt(ctx, 16, 20, blueprint, false, null, null);

        assertTrue(prompt.contains("\"mainLineAdvance\""),
                "输出示例必须包含 mainLineAdvance，否则模型不会回填该字段");
    }

    /** 蓝图没有章级推进时，示例里也不该出现该字段（避免要求一个不存在的块） */
    @Test
    void segmentPrompt_omitsMainLineAdvanceWithoutBlueprintField() {
        StageBlueprintEntity blueprint = StageBlueprintEntity.builder()
                .stageNo(3).startChapter(16).endChapter(20).build();
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .stageBlueprint(blueprint)
                .chapterSummaries(new ArrayList<>())
                .build();

        String prompt = service.buildPlanPrompt(ctx, 16, 20, blueprint, false, null, null);

        assertFalse(prompt.contains("\"mainLineAdvance\""),
                "无章级推进时不应在示例里声明该字段");
    }

    // ==================== 伏笔排期注入块（P2b） ====================

    private static ForeshadowScheduleEntity.ScheduleItem sched(String intent, int plant, int payoff, String status) {
        return ForeshadowScheduleEntity.ScheduleItem.builder()
                .intent(intent).plantChapter(plant).payoffChapter(payoff)
                .status(status).actualPlantChapter(status.equals(ForeshadowScheduleEntity.STATUS_PLANTED) ? plant : null)
                .build();
    }

    private static List<ForeshadowScheduleEntity> schedulesOf(ForeshadowScheduleEntity.ScheduleItem... items) {
        return List.of(ForeshadowScheduleEntity.builder().stageNo(1).items(new ArrayList<>(List.of(items))).build());
    }

    /**
     * 三块各自的触发条件：本段必埋（且**本段不得兑现**）、本段必兑、**逾期补收**。
     *
     * 「本段不得兑现」这半句是把 D3 的抽象要求落成可执行约束的关键——* 否则段计划看到"本段要埋 X"的第一反应就是顺手收掉。
     */
    @Test
    void scheduleBlock_rendersThreeSections() {
        StringBuilder sb = new StringBuilder();
        ChapterPlanPromptService.appendForeshadowScheduleBlock(sb, schedulesOf(
                sched("角色戊是否收徒", 22, 35, ForeshadowScheduleEntity.STATUS_PLANNED),
                sched("某科技公司骗局清算", 18, 23, ForeshadowScheduleEntity.STATUS_PLANTED),
                sched("陆周氏旧锁承诺", 12, 19, ForeshadowScheduleEntity.STATUS_PLANTED)), 21, 25);
        String text = sb.toString();

        assertTrue(text.contains("必须埋设"), text);
        assertTrue(text.contains("本段不得兑现"), "必须明确禁止本段兑现：" + text);
        assertTrue(text.contains("必须兑现"), text);
        assertTrue(text.contains("逾期补收"), text);
        assertTrue(text.contains("角色戊是否收徒"), text);
    }

    /**
     * **逾期线必须每段持续注入**（B2）：payoff 落在本段之后的 PLANTED 线若不注入，
     * 它下一段就掉出视野、只能等阶段出口——而阶段可长达 30-80 章。
     */
    @Test
    void sameSegmentPlantingHonorsItsPayoffInsteadOfBeingMisclassifiedAsLongTerm() {
        for (int[] schedule : new int[][]{{21, 21}, {21, 25}, {23, 23}, {24, 25}}) {
            StringBuilder sb = new StringBuilder();
            ChapterPlanPromptService.appendForeshadowScheduleBlock(sb, schedulesOf(
                    sched("同段线索", schedule[0], schedule[1], ForeshadowScheduleEntity.STATUS_PLANNED)), 21, 25);
            assertTrue(sb.toString().contains("第 " + schedule[1] + " 章兑现"));
            assertFalse(sb.toString().contains("本段不得兑现"));
        }
        StringBuilder future = new StringBuilder();
        ChapterPlanPromptService.appendForeshadowScheduleBlock(future, schedulesOf(
                sched("跨段线索", 21, 26, ForeshadowScheduleEntity.STATUS_PLANNED)), 21, 25);
        assertTrue(future.toString().contains("本段不得兑现"));
    }

    @Test
    void appliedScenePlanDoesNotContainObsoleteWritingQuotas() {
        var context = DefaultArmoryFactory.DynamicContext.builder().storyContext("本书设定")
                .storyContextEntity(StoryContextEntity.builder().theme("玄幻修真").style("升级流").build())
                .chapterSummaries(List.of()).build();
        String prompt = service.buildPlanPrompt(context);
        for (String obsolete : List.of("3-5 字一句", "能力展示节奏·硬约束", "不像孩子", "两次危机之间必须", "【禁止对称出场】")) {
            assertFalse(prompt.contains(obsolete), obsolete);
        }
        assertTrue(prompt.contains("scenes 是唯一生成源"));
        assertTrue(prompt.contains("既成事实与能力限制高于预想情节"));
        assertTrue(prompt.contains("不要求每场转折或付出代价"));
    }

    @Test
    void scheduleBlock_persistsOverdueInjection() {
        StringBuilder sb = new StringBuilder();
        // 段区间 21-25；该线计划第 19 章收，已逾期
        ChapterPlanPromptService.appendForeshadowScheduleBlock(sb, schedulesOf(
                sched("一条早已该收的老线", 12, 19, ForeshadowScheduleEntity.STATUS_PLANTED)), 21, 25);

        assertTrue(sb.toString().contains("已逾期"), "逾期线必须每段持续注入：" + sb);
    }

    /** 无排期表/本段无相关条目 → 整块不出现（老故事行为不变） */
    @Test
    void scheduleBlock_absentWhenNothingRelevant() {
        StringBuilder sb1 = new StringBuilder();
        ChapterPlanPromptService.appendForeshadowScheduleBlock(sb1, null, 21, 25);
        assertEquals("", sb1.toString());

        StringBuilder sb2 = new StringBuilder();
        ChapterPlanPromptService.appendForeshadowScheduleBlock(sb2, schedulesOf(
                sched("与本段无关的线", 40, 45, ForeshadowScheduleEntity.STATUS_PLANNED)), 21, 25);
        assertEquals("", sb2.toString());
    }

    /**
     * 同一条线跨阶段重复保存时，注入前按身份去重并保留最后一条，避免重复占用名额。
     */
    @Test
    void scheduleBlock_dedupesSameIntentAcrossBlocks() {
        List<ForeshadowScheduleEntity> twoBlocks = List.of(
                ForeshadowScheduleEntity.builder().stageNo(1).items(new ArrayList<>(List.of(
                        sched("主角无意识写出未来年份的日期", 5, 19,
                                ForeshadowScheduleEntity.STATUS_PLANTED)))).build(),
                ForeshadowScheduleEntity.builder().stageNo(2).items(new ArrayList<>(List.of(
                        sched("主角无意识写出未来年份的日期", 5, 17,
                                ForeshadowScheduleEntity.STATUS_PLANTED)))).build());
        StringBuilder sb = new StringBuilder();

        ChapterPlanPromptService.appendForeshadowScheduleBlock(sb, twoBlocks, 21, 25);

        String text = sb.toString();
        int at = text.indexOf("主角无意识写出未来年份的日期");
        assertTrue(at >= 0, "逾期条目必须注入：" + text);
        assertEquals(-1, text.indexOf("主角无意识写出未来年份的日期", at + 1),
                "同一 intent 跨块出现只应注入一次：" + text);
        assertTrue(text.contains("第17章"), "同键时应保留最后一条（payoff 17 在块 2）：" + text);
        assertFalse(text.contains("第19章"), "被覆盖的那条不应出现：" + text);
    }

    /**
     * 去重必须发生在**条数上限之前**：否则上限仍会被重复项吃满，其它线进不了注入。
     * 样本复刻实测形态（5 条重复 + 6 条独立 = 11 条，上限 8）。
     */
    @Test
    void scheduleBlock_overdueLimitNotConsumedByDuplicates() {
        List<ForeshadowScheduleEntity.ScheduleItem> items = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            items.add(sched("主角无意识写出未来年份的日期", 5, 19,
                    ForeshadowScheduleEntity.STATUS_PLANTED));
        }
        for (int i = 1; i <= 6; i++) {
            items.add(sched("第" + i + "条独立的线", 5, 19,
                    ForeshadowScheduleEntity.STATUS_PLANTED));
        }
        StringBuilder sb = new StringBuilder();

        ChapterPlanPromptService.appendForeshadowScheduleBlock(sb,
                schedulesOf(items.toArray(new ForeshadowScheduleEntity.ScheduleItem[0])), 21, 25);

        String text = sb.toString();
        assertTrue(text.contains("第1条独立的线"), text);
        assertTrue(text.contains("第6条独立的线"),
                "7 条不同条目应全部装进 8 条上限——去重前的实现只能装下前 3 条：" + text);
    }

    /**
     * 与【卷末清账·限期回收】块去重：同一条线被两块各说一遍时，保留结算块那条
     * （它带连接点信息，对规划更有用），排期块让位。
     */
    @Test
    void scheduleBlock_skipsIntentsAlreadyListedBySettlement() {
        String content = "主角无意识写出未来年份的日期";
        List<ForeshadowSettlementEntity> settlements = List.of(ForeshadowSettlementEntity.builder()
                .stageNo(1)
                .stageEndChapter(20)
                .decisions(new ArrayList<>(List.of(ForeshadowSettlementEntity.SettlementDecision.builder()
                        .content(content).chapterNo(5)
                        .decision(ForeshadowSettlementEntity.DECISION_RECOVER)
                        .reason("第95章已由角色甲点出").build())))
                .build());
        StringBuilder sb = new StringBuilder();

        ChapterPlanPromptService.appendForeshadowScheduleBlock(sb,
                schedulesOf(sched(content, 5, 19, ForeshadowScheduleEntity.STATUS_PLANTED)), 21, 25,
                ChapterPlanPromptService.settlementListedIntents(settlements, 21));

        assertEquals("", sb.toString(), "结算块已列出的线不应在排期块重复下令：" + sb);
    }

    /**
     * 逾期 ≥ 30 章时停止自动补收，进入待裁定块，避免每段重复安排同一事项。
     */
    @Test
    void scheduleBlock_suspendsChronicallyOverdueInsteadOfReordering() {
        StringBuilder sb = new StringBuilder();

        ChapterPlanPromptService.appendForeshadowScheduleBlock(sb, schedulesOf(
                sched("主角无意识写出未来年份的日期", 5, 45, ForeshadowScheduleEntity.STATUS_PLANTED),
                sched("蓝玻璃石子信物", 9, 26, ForeshadowScheduleEntity.STATUS_PLANTED)), 96, 100);

        String text = sb.toString();
        assertTrue(text.contains("逾期挂起·待人工裁定"), text);
        assertTrue(text.contains("已逾期 51 章"), "必须写明逾期了多少章：" + text);
        assertTrue(text.contains("本段不再自动安排"), text);
        assertFalse(text.contains("本段必须补收"), "挂起项不得再带「必须补收」的命令：" + text);
    }

    /** 未达挂起阈值的逾期线仍走「必须补收」——挂起只针对慢性欠账，不放过普通逾期 */
    @Test
    void scheduleBlock_stillOrdersRecoveryBelowSuspendThreshold() {
        StringBuilder sb = new StringBuilder();

        ChapterPlanPromptService.appendForeshadowScheduleBlock(sb, schedulesOf(
                sched("一条刚过期的线", 5, 49, ForeshadowScheduleEntity.STATUS_PLANTED)), 51, 55);

        String text = sb.toString();
        assertTrue(text.contains("逾期补收"), text);
        assertTrue(text.contains("本段必须补收"), text);
        assertFalse(text.contains("逾期挂起·待人工裁定"),
                "只逾期 2 章的线不该被挂起（尾句的豁免说明不算）：" + text);
    }

    /**
     * 长线在养仍明确点名，但不下达回收指令，避免被误当成遗忘事项。
     */
    @Test
    void scheduleBlock_showsParkedLongLinesWithoutOrderingRecovery() {
        ForeshadowScheduleEntity.ScheduleItem parked = sched("主角无意识写出未来年份的日期", 5, 45,
                ForeshadowScheduleEntity.STATUS_PLANTED);
        parked.setParkedAtChapter(100);
        StringBuilder sb = new StringBuilder();

        ChapterPlanPromptService.appendForeshadowScheduleBlock(sb, schedulesOf(parked,
                sched("另一条刚过期的线", 5, 49, ForeshadowScheduleEntity.STATUS_PLANTED)), 51, 55);

        String text = sb.toString();
        assertTrue(text.contains("长线在养·本段不主动安排"), text);
        assertTrue(text.contains("主角无意识写出未来年份的日期"), "在养项仍要点名（否则会被当忘了）：" + text);
        assertFalse(text.contains("《主角无意识写出未来年份的日期》（原计划"),
                "在养项不得再进逾期桶被要求补收：" + text);
        assertTrue(text.contains("另一条刚过期的线"), "其它线照常催收：" + text);
    }

    /** 在养必须压过「逾期挂起」：前者是有意为之、后者是待人工裁定，两者不该同时出现 */
    @Test
    void scheduleBlock_parkedLineNeverFallsIntoOverdueOrSuspended() {
        ForeshadowScheduleEntity.ScheduleItem parked = sched("主角无意识写出未来年份的日期", 5, 45,
                ForeshadowScheduleEntity.STATUS_PLANTED);
        parked.setParkedAtChapter(95);
        StringBuilder sb = new StringBuilder();

        // 逾期 51 章：若不看在养标记，这本该落进「逾期挂起」
        ChapterPlanPromptService.appendForeshadowScheduleBlock(sb, schedulesOf(parked), 96, 100);

        String text = sb.toString();
        assertTrue(text.contains("长线在养"), text);
        assertFalse(text.contains("■ **逾期挂起·待人工裁定**"),
                "在养项不该再进挂起块（尾句的豁免说明不算）：" + text);
        assertFalse(text.contains("本段必须补收"), "在养项不该再被催收：" + text);
    }

    @Test
    void optionalVerificationShapeBindsOriginalSubjectAndDoesNotTurnOrdinaryExampleIntoATask() throws Exception {
        var context = DefaultArmoryFactory.DynamicContext.builder().storyContext("本书设定").build();
        String prompt = service.buildPlanPrompt(context);
        for (String required : List.of("核验必须绑定原主体、项目与标准", "查出对手的问题不能代替证明主角达标",
                "没有授权就省略", "不能临时新增", "核验失败、待验或暂缓也可作为合法落点",
                "非核验场景省略整个字段，不为填表新增任务")) {
            assertTrue(prompt.contains(required), required);
        }
        int marker = prompt.indexOf("【VerificationObligation 元素形状】");
        int next = prompt.indexOf("【FactReference 元素形状】");
        int start = prompt.indexOf("\n{", marker);
        var mapper = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        JsonNode shape = mapper.readTree(prompt.substring(start, next).trim());
        assertEquals(mapper.readTree("""
                {"verifier":"在场核验者","subject":"在场被验主体","item":"被验项目",
                 "criterion":"原定判定标准","resultUse":"结果如何影响本场决定",
                 "allowedAlternative":"仅填写已授权的替代和适用条件"}
                """), shape);
        String schemaPrefix = ChapterPlanPromptService.PLAN_SCHEMA_MARKER + ":";
        JsonNode example = mapper.readTree(prompt.substring(prompt.indexOf(schemaPrefix) + schemaPrefix.length()).trim());
        assertFalse(example.path("chapters").get(0).path("scenes").get(0).path("causality")
                .has("verificationObligations"), "普通场景总体示例不强制核验");
    }

    // ==================== 对白坍缩反馈块 ====================

    /**
     * 最近章轮次密度低于劣化线时，反馈给规划层调整对话承载，而不仅是正文格式。
     */
    @Test
    void dialogueCollapseFeedback_injectedWhenRecentChapterCollapsed() {
        List<ChapterSummaryEntity> summaries = new ArrayList<>();
        for (int ch = 91; ch <= 95; ch++) {
            ChapterSummaryEntity s = ChapterSummaryEntity.builder()
                    .chapterNo(ch)
                    .validChars(ch == 95 ? 2066 : 2000)
                    .dialogueUtterances(ch == 95 ? 9 : 25)
                    .build();
            summaries.add(s);
        }
        StringBuilder sb = new StringBuilder();

        ChapterPlanPromptService.appendDialogueCollapseFeedback(sb, summaries);

        String text = sb.toString();
        assertTrue(text.contains("【对白轮次观测】"), text);
        assertTrue(text.contains("第95章"), "保留观测章号：" + text);
        assertTrue(text.contains("4.4"), "保留实测密度：" + text);
        assertTrue(text.contains("不据此增加对白、交锋或人物"), text);
        assertFalse(text.contains("让多数场景由对话承载"), text);
    }

    /** 反向：对白密度健康时不注入（欠采样与健康态都不唠叨，否则模型会当噪声忽略） */
    @Test
    void dialogueCollapseFeedback_absentWhenHealthy() {
        List<ChapterSummaryEntity> summaries = new ArrayList<>();
        for (int ch = 91; ch <= 95; ch++) {
            summaries.add(ChapterSummaryEntity.builder()
                    .chapterNo(ch).validChars(2000).dialogueUtterances(25).build());
        }
        StringBuilder sb = new StringBuilder();

        ChapterPlanPromptService.appendDialogueCollapseFeedback(sb, summaries);

        assertEquals("", sb.toString(), "健康态不应注入反馈块：" + sb);
    }

    /** 场景保持权威与可理解性，但不以对白配额替代完整过程。 */
    @Test
    void segmentPrompt_requiresDialogueCarriageAndSceneLevelScenes() {
        StageBlueprintEntity blueprint = StageBlueprintEntity.builder()
                .stageNo(3).startChapter(16).endChapter(20).build();
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .stageBlueprint(blueprint)
                .chapterSummaries(new ArrayList<>())
                .build();

        String prompt = service.buildPlanPrompt(ctx, 16, 20, blueprint, false, null, null);

        assertFalse(prompt.contains("多数场景应由人物当面的对话/冲突/协作承载"), prompt);
        assertTrue(prompt.contains("按场景的重要性展开起因、行动、回应和结果"), prompt);
        assertTrue(prompt.contains("不为场景数量、轮次或通用字数目标制造内容"), prompt);
        // 输出示例必须以场景为权威来源，并带上 schemaVersion=2。
        assertTrue(prompt.contains("\"schemaVersion\":2"), "输出示例必须声明 v2 场景契约：" + prompt);
        assertTrue(prompt.contains("\"scenes\":[{\"id\":\"ch-"), "输出示例必须含 scenes 字段：" + prompt);
        assertTrue(prompt.contains("scenes 是唯一生成源"), prompt);
        assertTrue(prompt.contains("禁止双份独立生成"), prompt);
        assertFalse(prompt.contains("【逐章人物驱动推演】"));

        String singlePrompt = service.buildPlanPrompt(ctx, 16, 16, blueprint, false, null, null);
        assertTrue(singlePrompt.contains("【逐章人物驱动推演】"));
        assertTrue(singlePrompt.contains("谁眼下最急、想保护什么"));
        assertTrue(singlePrompt.contains("哪项条件或关系因此变化"));
        assertTrue(singlePrompt.contains("严禁把上章刚做完的操作换个物品名再演一遍"));
        assertTrue(singlePrompt.contains("若本书格调明确强调爽文"));
        for (String planPrompt : List.of(prompt, singlePrompt)) {
            assertTrue(planPrompt.contains("区分开价、成交、交付三个阶段"));
            assertTrue(planPrompt.contains("延续旧约时按双方最后确认的条件"));
            assertTrue(planPrompt.contains("knowledgeRefs 与 steps.requires 如需填写，一律填 []"));
            assertFalse(planPrompt.contains("【人物状态】"));
            assertTrue(planPrompt.contains("禁止填裸人名、物品名或正式事实的对象/键"));
            assertTrue(planPrompt.contains("正式事实引用放在 entryStates 或 constraints"));
            assertFalse(planPrompt.contains("或下方正式事实来源中的引用对象/键"));
            assertTrue(planPrompt.contains("voiceAndTics 与 tactic 均可省略"));
            assertTrue(planPrompt.contains("不写成需要每次出场都重复的固定动作"));
            assertTrue(planPrompt.contains("禁止给同一人物跨场/跨章反复贴同一个机械小动作标签"));
            assertTrue(planPrompt.contains("本场说话腔调与态度变化（选填，不填重复动作癖）"));
            assertTrue(planPrompt.contains("禁止写成“说话短/短句/少话/惜字如金/动作短促”这类压缩句长或压低对白的指令"));
            assertTrue(planPrompt.contains("坦白、认错、直接请求和迂回试探都可以"));
            assertFalse(planPrompt.contains("绝不把真实目的直白当台词念出来"));
        }
    }
}
