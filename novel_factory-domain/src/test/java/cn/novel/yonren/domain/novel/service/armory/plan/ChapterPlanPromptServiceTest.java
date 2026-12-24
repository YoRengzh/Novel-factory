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
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowReplay;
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
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    @Test
    void handoffUsesOnlyVerifiedResultsAndExpiresWithManuscript() {
        var summary = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash("v1").build();
        var prior = StageBlueprintEntity.builder().stageNo(1).startChapter(1).endChapter(1)
                .exitResults(List.of(new StageBlueprintEntity.ExitConditionResult("甲作出决定", true, 1, "决定延期", null),
                        new StageBlueprintEntity.ExitConditionResult("完成交接", false, 1, "尚无结果", null))).build();
        var next = StageBlueprintEntity.builder().stageNo(2).startChapter(2).endChapter(12).build();
        var context = DefaultArmoryFactory.DynamicContext.builder().stageBlueprints(List.of(prior, next))
                .chapterSummaries(List.of(summary)).build();
        prior.setEvidenceRangeFingerprint(cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeEvidenceRange
                .fingerprint(1, 1, context.getChapterSummaries()));
        StringBuilder prompt = new StringBuilder();
        ChapterPlanPromptService.appendConfirmedHandoff(prompt, context, next, 3);
        assertTrue(prompt.toString().contains("决定延期"));
        assertFalse(prompt.toString().contains("完成交接"));
        summary.setManuscriptHash("v2");
        prompt.setLength(0);
        ChapterPlanPromptService.appendConfirmedHandoff(prompt, context, next, 3);
        assertEquals("", prompt.toString());
    }

    @Mock
    private ChapterMemoryService chapterMemoryService;

    @Spy
    private RollingOutlineService rollingOutlineService = new RollingOutlineService();

    @Mock
    private StoryMemoryService storyMemoryService;

    @Mock
    private cn.novel.yonren.domain.novel.service.armory.memory.QualityReviewService qualityReviewService;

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
    void segmentSeparatesVerifiedProgressFromPlannedMilestones() throws Exception {
        Path dir = Path.of("story");
        var draft = ChapterContentEntity.builder().chapterNo(3).title("交还")
                .content("她把登记卡还给了门卫。还有一扇门始终锁着。").build();
        var previous = ChapterSummaryEntity.builder().chapterNo(3)
                .manuscriptHash(ChapterManuscript.of(draft).hash())
                .verifiableDetails(List.of("她把登记卡还给了门卫。", "她查明了门后的秘密。")).build();
        var stale = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash("different-version")
                .verifiableDetails(List.of("早一版的详情")).build();
        when(storyRepository.readChapter(dir, 3)).thenReturn(draft);
        when(storyRepository.readChapter(dir, 2)).thenReturn(ChapterContentEntity.builder().chapterNo(2)
                .title("早一版").content("早一版的详情").build());
        var blueprint = StageBlueprintEntity.builder().stageNo(1).startChapter(2).endChapter(7)
                .stageGoal("调查门后的秘密").tasks(List.of("领取第二份许可"))
                .carriedTasks(List.of(new StageBlueprintEntity.CarriedTaskEntity("保持静默期", "进行中", "未取得第一份许可")))
                .mainLineByChapter(List.of(new StageBlueprintEntity.MainLineBeat(4, "交还登记卡"),
                        new StageBlueprintEntity.MainLineBeat(7, "查出门后的秘密"))).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().storyDir(dir)
                .stageBlueprint(blueprint).chapterSummaries(List.of(stale, previous)).build();

        String prompt = service.buildPlanPrompt(ctx, 4, 4, blueprint, false, null, null);

        assertTrue(prompt.contains("【里程碑正文依据】"));
        assertTrue(prompt.contains("第3章「她把登记卡还给了门卫。」"));
        assertFalse(prompt.contains("她查明了门后的秘密。"));
        assertFalse(prompt.contains("早一版的详情"));
        assertTrue(prompt.contains("第4章：交还登记卡"));
        assertFalse(prompt.contains("第7章：查出门后的秘密"));
        assertFalse(prompt.contains("不要将下列内容写进本段"));
        var direction = ChapterMemoryService.chapterDirection(blueprint, 4);
        assertEquals("调查门后的秘密", direction.getStageGoal());
        assertEquals(List.of("领取第二份许可"), direction.getTasks());
        assertEquals("保持静默期", direction.getCarriedTasks().get(0).getContent());
        assertNull(direction.getCarriedTasks().get(0).getNote());
        assertEquals("未取得第一份许可", blueprint.getCarriedTasks().get(0).getNote());
        assertEquals("调查门后的秘密", ChapterMemoryService.chapterDirection(blueprint, 5).getStageGoal());
        assertEquals(List.of("领取第二份许可"), ChapterMemoryService.chapterDirection(blueprint, 5).getTasks());
        String multi = service.buildPlanPrompt(ctx, 4, 5, blueprint, false, null, null);
        assertTrue(multi.contains("第7章：查出门后的秘密"));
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

        assertFalse(prompt.contains("【开篇黄金三章契约】"), "移除通用黄金三章硬模板");
        assertTrue(prompt.contains("故事上下文"));
        assertTrue(prompt.contains("【前情记忆标记】"));
        assertTrue(prompt.contains("chapterNo 从 3 开始连续递增"));
        assertTrue(prompt.contains("\"chapterNo\":3"));
        assertTrue(prompt.contains("这是续写批次"));
    }

    @Test
    void onlyExposeRecallSourcesWhileCatalogFitsThisPrompt() {
        var source = ChapterSummaryEntity.builder().chapterNo(1).itemStates(List.of(
                new ChapterSummaryEntity.StateEntry("座钟", "尚未修好", "座钟送进铺子。"))).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().chapterOffset(2).storyContext("城中")
                .chapterSummaries(List.of(source, ChapterSummaryEntity.builder().chapterNo(2).build())).build();
        when(storyMemoryService.buildPlanQuery(any(), any(), any())).thenReturn("取回座钟");
        String prompt = service.buildPlanPrompt(ctx);
        assertTrue(prompt.contains("R1 第1章 座钟｜尚未修好"));
        assertEquals("座钟送进铺子。", ctx.getSceneRecallSources().get("R1").evidence());
        budgetProperties.setPlanPrefixChars(10);
        assertFalse(service.buildPlanPrompt(ctx).contains("R1 第1章"));
        assertTrue(ctx.getSceneRecallSources().isEmpty());
        budgetProperties.setPlanPrefixChars(8000);
        when(storyMemoryService.isDisabled()).thenReturn(true);
        assertFalse(service.buildPlanPrompt(ctx).contains("R1 第1章"));
        assertTrue(ctx.getSceneRecallSources().isEmpty());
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
        assertTrue(query.isSkipDynamicReferences(), "章节规划默认跳过冗余动态教材，压低规划输入开销");
        assertTrue(query.getChapterBrief().contains("已退回门钥匙"));
        assertTrue(query.getChapterBrief().contains("两人各自搬家"));
    }

    @Test
    void buildPlanPrompt_suppliesLastChapterEndingWithoutPromotingLegacyState() throws Exception {
        ReflectionTestUtils.setField(service, "chapterMemoryService",
                new ChapterMemoryService(new ForeshadowPriorityService()));
        var selectedSummary = ChapterSummaryEntity.builder().chapterNo(1).title("浅采")
                .summary("苏尘领到浅采牌。")
                .itemStates(List.of(new ChapterSummaryEntity.StateEntry("浅采牌", "持有，仅限外围", "牌背刻着“只许在后山外围采药”")))
                .characterStates(List.of(new ChapterSummaryEntity.StateEntry("苏尘", "已回到外门东厢", "苏尘推门回了东厢")))
                .build();
        var context = DefaultArmoryFactory.DynamicContext.builder().storyContext("苏尘继续采药。")
                .chapterOffset(1).prevChapterTail("前文铺垫。".repeat(200) + "苏尘把浅采牌贴身收好。")
                .chapterSummaries(List.of(selectedSummary)).build();

        String prompt = service.buildPlanPrompt(context, 2, 2, null, false, null, null);

        assertTrue(prompt.contains("【上一章实际落点】"));
        assertFalse(prompt.contains("章末物品状态：浅采牌｜持有，仅限外围"));
        assertFalse(prompt.contains("章末人物状态：苏尘｜已回到外门东厢"));
        assertTrue(prompt.contains("苏尘把浅采牌贴身收好。"));
        assertFalse(prompt.contains("【可引用的正式事实】"), "不再向规划灌入 64 位 SHA-256 JSON 垃圾块");
        assertFalse(prompt.contains("【人物状态】"), "不再向规划重复注入 4k 人物事实表");
        assertFalse(prompt.contains("character-fact-"));
    }

    @Test
    void buildPlanPrompt_tinyBudgetStillKeepsCompactPlanContract() {
        var source = ChapterSummaryEntity.builder().chapterNo(1).summary("苏尘得到浅采牌。").build();
        var context = DefaultArmoryFactory.DynamicContext.builder().chapterOffset(1)
                .chapterSummaries(List.of(source)).build();
        budgetProperties.setPlanPrefixChars(95);

        String prompt = service.buildPlanPrompt(context);

        assertTrue(prompt.contains("请先规划完整章节计划"));
        assertFalse(prompt.contains("【人物状态】"), prompt);
        assertFalse(prompt.contains("character-fact-"), prompt);
    }

    @Test
    void corePremiseIsInFixedContractEvenWhenBudgetDropsTheBackground() {
        String core = "主角是隐姓埋名的行商，借前世账簿辨伪；至少每三章具体体现一次，不宣讲来源。";
        String backdrop = "长设定低优先背景".repeat(900);
        var ctx = DefaultArmoryFactory.DynamicContext.builder()
                .corePremiseAnchor(core).storyContext(backdrop).chapterOffset(9).build();
        budgetProperties.setPlanPrefixChars(12);

        String prompt = service.buildPlanPrompt(ctx, 10, 11, null, false, null, null);

        assertTrue(prompt.contains("【核心立意与主角优势锚】\n" + core + "\n\n"), prompt);
        assertFalse(prompt.contains(backdrop));
        assertTrue(prompt.contains(ChapterPlanPromptService.PLAN_SCHEMA_MARKER));
    }

    @Test
    void openingContractOnlyCoversChaptersOneThroughThreeAndUsesVersionedReviewFeedback() {
        Path storyDir = Path.of("story-feedback");
        var ctx = DefaultArmoryFactory.DynamicContext.builder().storyDir(storyDir).build();
        when(qualityReviewService.planningFeedback(storyDir, 4)).thenReturn("第 1–3 章抽评：先交付实质回报。");

        String opening = service.buildPlanPrompt(ctx, 1, 5, null, false, null, null);
        String continuation = service.buildPlanPrompt(ctx, 4, 6, null, false, null, null);

        assertFalse(opening.contains("【开篇黄金三章契约】"), "不再强加通用黄金三章破局/回报硬模板");
        assertFalse(opening.contains("【盲评反馈·"));
        assertFalse(continuation.contains("【开篇黄金三章契约】"));
        assertTrue(continuation.contains("【盲评反馈·规划参考，不是既成事实】\n第 1–3 章抽评"));
        verify(qualityReviewService).planningFeedback(storyDir, 4);
    }

    @Test
    void exposesExistingSecretIdAndOptionalSceneSubtextWithoutAutomaticReveal() {
        var seed = new ChapterSummaryEntity.SeedEntry();
        seed.setForeshadowId("F7-2");
        seed.setContent("账簿缺去一页");
        seed.setImportance(5);
        seed.setResolvable(true);
        seed.setScheduledPayoffChapter(12);
        var written = ChapterSummaryEntity.builder().chapterNo(7)
                .foreshadowSeeds(List.of(seed)).foreshadowingNew(List.of(seed.getContent())).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().chapterSummaries(List.of(written)).build();

        String prompt = service.buildPlanPrompt(ctx, 8, 8, null, false, null, null);

        assertFalse(prompt.contains("本段不得兑现"));
        assertFalse(prompt.contains("不要将下列内容写进本段"));
    }

    @Test
    void oversizedPremiseIsBoundedOutsideTheBudgetGuard() {
        var ctx = DefaultArmoryFactory.DynamicContext.builder()
                .corePremiseAnchor("稳".repeat(498) + "𠮷" + "尾部不得注入").build();
        budgetProperties.setPlanPrefixChars(5);

        String prompt = service.buildPlanPrompt(ctx, 1, 1, null, false, null, null);
        String heading = "【核心立意与主角优势锚】\n";
        assertTrue(prompt.contains(heading + "稳".repeat(498) + "…\n\n"));
        assertFalse(prompt.contains("尾部不得注入"));
    }

    @Test
    void outlinePacingUsesTheCallWindowAndOnlyExecutedDates() {
        var story = StoryContextEntity.builder()
                .chapterGoal("第1-45章（2002年—2008年｜4岁至小学中期）：在老街取得第一份证据。")
                .build();
        var oldBlueprint = StageBlueprintEntity.builder().startChapter(1).endChapter(2).stageGoal("过期阶段目标").build();
        var liveBlueprint = StageBlueprintEntity.builder().startChapter(3).endChapter(12).stageGoal("当前阶段目标").build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().storyContextEntity(story)
                .stageBlueprint(oldBlueprint)
                .chapterSummaries(List.of(dated(2, "2004-03-01"), dated(3, "2090年1月1日"), dated(1, "2004年2月28日傍晚")))
                .build();

        String prompt = service.buildPlanPrompt(ctx, 3, 4, liveBlueprint, false, null, null);

        assertTrue(prompt.contains("【大纲节奏刻度】"));
        assertTrue(prompt.contains("本次规划从第 3 章起，止于第 4 章"));
        assertTrue(prompt.contains("阶段窗口：第 3–12 章（含本章余 10 章）"));
        assertTrue(prompt.contains("阶段目标：当前阶段目标"));
        assertFalse(prompt.contains("过期阶段目标"));
        assertTrue(prompt.contains("段内已写 2/45 章"));
        assertTrue(prompt.contains("原段目标：在老街取得第一份证据。"));
        assertTrue(prompt.contains("第 1 章末至第 2 章末可信跨度 2 天"));
        assertTrue(prompt.contains("选择这次最值得展开的部分"));
    }

    @Test
    void outlinePacingDoesNotReportDaysFromIncompleteInvalidOrReversedDates() {
        var story = StoryContextEntity.builder().chapterGoal("第1-45章（2002年—2008年）：前往旧城。").build();
        for (String untrusted : List.of("2004年3月", "2004年2月30日", "第三天中午", "2004年2月29日或2004年3月1日", "2004年2月27日")) {
            var ctx = DefaultArmoryFactory.DynamicContext.builder().storyContextEntity(story)
                    .chapterSummaries(List.of(dated(1, "2004年2月28日"), dated(2, untrusted)))
                    .build();
            String prompt = service.buildPlanPrompt(ctx, 3, 3, null, false, null, null);
            assertTrue(prompt.contains("段内已写 2/45 章"));
            assertFalse(prompt.contains("可信跨度"), untrusted);
        }
    }

    private static ChapterSummaryEntity dated(int no, String timePoint) {
        return ChapterSummaryEntity.builder().chapterNo(no).summary("有实写结果").timePoint(timePoint).build();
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

        // 解除硬软伏笔逐条表态与回收数量上限，改为自然承接
        assertFalse(prompt.contains("标【硬】的条目"));
        assertFalse(prompt.contains("必须逐条显式评估"));
        assertFalse(prompt.contains("每章合计至多安排 1 条回收"));
        assertTrue(prompt.contains("未决线索仅在与本章情节自然相关时顺势承接"));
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
        assertTrue(prompt.contains("不设固定场数或对白配额"));
    }

    @Test
    void buildPlanPrompt_forbidsMicromanagingDialogueAndTicsInSlimContract() {
        when(chapterMemoryService.buildMemoryBlocks(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(new PromptBudgetGuard.Block("近章摘要", 2, true, "【前情记忆标记】")));
        DefaultArmoryFactory.DynamicContext ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("故事上下文")
                .build();

        String prompt = service.buildPlanPrompt(ctx);

        assertFalse(prompt.contains("反复敲桌"));
        assertTrue(prompt.contains("不替写手写死台词或动作微操"));
        assertFalse(prompt.contains("【FactReference 元素形状】"));
        assertFalse(prompt.contains("【VerificationObligation 元素形状】"));
        assertFalse(prompt.contains("\"voiceAndTics\""));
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
                assertFalse(scene.has("entryStates"), "精简示例不再要求模型输出空 entryStates 数组");
                assertFalse(scene.has("causality"), "精简示例不再强迫填充 causality 微操槽位");
                assertTrue(scene.has("intention"));
                assertTrue(scene.has("function"));
                assertFalse(scene.has("outcome"), "默认场景示例留给写手自然落笔，不预设死板 outcome");
            }
            assertFalse(chapter.has("endingHook"), "默认章纲示例不附带自动 endingHook");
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

        // 蓝图任务只作方向参考：顺着真实前情自然推进
        assertTrue(prompt.contains("【阶段蓝图】"));
        assertTrue(prompt.contains("仅作方向参考"));
        assertTrue(prompt.contains("不要重演已发生过的戏"));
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
        // 末段承担全书收束提示
        assertTrue(prompt.contains("仅收官卷末章可标 finale"));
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
        int memory = prompt.indexOf("记忆".repeat(50));
        assertTrue(memory >= 0 && memory < prompt.indexOf("请先规划完整章节计划"), "高优先级记忆在输入段优先保留");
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
    void buildPlanPrompt_doesNotInjectRigidSuspenseLadderOrVerbatimRules() {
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

        // 单轨精简：撤除静态档位表逐字照抄约束，改为自然承接真实前情与软参考。
        assertFalse(prompt.contains("【悬念推进锚】"));
        assertFalse(prompt.contains("不得连续 3 章"));
        assertTrue(prompt.contains("【阶段蓝图】与附近预排仅作方向参考"));
    }

    @Test
    void buildPlanPrompt_treatsMainLineBeatsAsSoftReferenceWithoutForcingVerbatimCopy() {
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

        assertTrue(prompt.contains("第1章：林舟拿到带封印的账册"), prompt);
        assertTrue(prompt.contains("可选参考"), prompt);
        assertFalse(prompt.contains("蓝图逐字对表"), prompt);
        assertFalse(prompt.contains("不要将下列内容写进本段"), prompt);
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

        assertTrue(text.contains("【蓝图附近预排（仅供参考与启发，不要求逐字照抄）】"), text);
        assertTrue(text.contains("参考第11章：首次察觉异样"), text);
        assertTrue(text.contains("参考第13章：确认识海被侵"), text);
        assertTrue(text.contains("参考第14章：本段之外，不该渲染"), "软参考窗口包含邻近后两章以把握走向：" + text);
        assertFalse(text.contains("逐字取自"), "单轨软参考不再要求机械照抄：" + text);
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

    @Test
    void appliedScenePlanDoesNotContainObsoleteWritingQuotas() {
        var context = DefaultArmoryFactory.DynamicContext.builder().storyContext("本书设定")
                .storyContextEntity(StoryContextEntity.builder().theme("玄幻修真").style("升级流").build())
                .chapterSummaries(List.of()).build();
        String prompt = service.buildPlanPrompt(context);
        for (String obsolete : List.of("3-5 字一句", "能力展示节奏·硬约束", "不像孩子", "两次危机之间必须", "【禁止对称出场】")) {
            assertFalse(prompt.contains(obsolete), obsolete);
        }
        assertTrue(prompt.contains("【场景构思】"));
        assertTrue(prompt.contains("既成事实与人物的年龄、身份、已知信息边界高于预想情节"));
        assertFalse(prompt.contains("必须推动实质性局面变化"));
    }

    @Test
    void slimSchemaOmitsActorsMicromanagementAndVerificationBoilerplate() throws Exception {
        var context = DefaultArmoryFactory.DynamicContext.builder().storyContext("本书设定").build();
        String prompt = service.buildPlanPrompt(context);
        assertFalse(prompt.contains("【VerificationObligation 元素形状】"));
        assertFalse(prompt.contains("【FactReference 元素形状】"));
        String schemaPrefix = ChapterPlanPromptService.PLAN_SCHEMA_MARKER + ":";
        var mapper = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        JsonNode example = mapper.readTree(prompt.substring(prompt.indexOf(schemaPrefix) + schemaPrefix.length()).trim());
        JsonNode scene = example.path("chapters").get(0).path("scenes").get(0);
        assertFalse(scene.has("causality"), "精简示例不再强迫输出 causality/steps/actors 样板");
        assertFalse(scene.has("entryStates"));
        assertFalse(scene.has("milestoneRefs"));
        assertFalse(example.path("chapters").get(0).has("suspenseBeat"));
        assertTrue(scene.has("intention"));
        assertTrue(scene.has("resistance"));
        assertTrue(scene.has("function"));
        assertFalse(scene.has("outcome"));
        assertFalse(example.path("chapters").get(0).has("endingHook"));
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
        assertTrue(prompt.contains("不设固定场数或对白配额"), prompt);
        assertTrue(prompt.contains("\"schemaVersion\":2"), "输出示例必须声明 v2 场景契约：" + prompt);
        assertTrue(prompt.contains("\"scenes\":[{\"id\":\"ch-"), "输出示例必须含轻量 scenes 构思：" + prompt);
        assertTrue(prompt.contains("【场景构思】"), prompt);
        assertFalse(prompt.contains("【人物驱动构思】"));

        String singlePrompt = service.buildPlanPrompt(ctx, 16, 16, blueprint, false, null, null);
        assertTrue(singlePrompt.contains("【人物驱动构思】"));
        assertFalse(singlePrompt.contains("2-3 场轻量构思"), "单章不再给 2-3 场与 1-3 场互相冲突的场数要求");
        assertFalse(singlePrompt.contains("1-3 场轻量构思"));
        assertFalse(singlePrompt.contains("收束余韵与下批引子"), "单章不附带多章批末引子话术");
        assertTrue(singlePrompt.contains("自由决定场数与展开方式"));
        assertFalse(singlePrompt.contains("必须推动实质性局面变化"));
        for (String planPrompt : List.of(prompt, singlePrompt)) {
            assertFalse(planPrompt.contains("【人物状态】"));
            assertTrue(planPrompt.contains("不替写手写死台词或动作微操"));
            assertFalse(planPrompt.contains("voiceAndTics 与 tactic 均可省略"));
            assertFalse(planPrompt.contains("绝不把真实目的直白当台词念出来"));
        }
    }

    @Test
    void unifiedPromptDoesNotDemandVerbatimScheduleOrBlockFutureMilestones() {
        var props = new cn.novel.yonren.domain.novel.config.StoryProperties();
        props.getPlan().setStrategy(cn.novel.yonren.domain.novel.config.StoryProperties.PlanProperties.Strategy.ADAPTIVE);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "storyProperties", props);
        var stage = StageBlueprintEntity.builder().stageNo(3).startChapter(16).endChapter(20)
                .mainLineByChapter(List.of(
                        new StageBlueprintEntity.MainLineBeat(16, "预定走向"),
                        new StageBlueprintEntity.MainLineBeat(17, "下章软参考")))
                .suspenseLadder(List.of("不知","起疑","确认")).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().stageBlueprint(stage)
                .chapterSummaries(new ArrayList<>()).build();
        String prompt = service.buildPlanPrompt(ctx, 16, 16, stage, false, null, null);
        assertTrue(prompt.contains("第16章：预定走向"), "单章滚动也应看到本章蓝图软参考");
        assertFalse(prompt.contains("不要将下列内容写进本段"), "不再把后几章里程碑作为禁写黑名单");
        assertFalse(prompt.contains("蓝图逐字对表"));
    }

    @Test
    void buildPlanPrompt_alignsDesyncedOutlineAcrossCalendarFantasyAndCustomEra() {
        // 1. 公历年代脱节：第 46 章实写停在 2002 年 4 岁 vs 大纲 46-95章（2009-2013｜小学高年级）
        StoryContextEntity calendarStory = StoryContextEntity.builder()
                .novel_title("旧巷时光").theme("都市重生")
                .chapterGoal("""
                        1-45章（2002年—2008年｜4岁至小学中期）：在旧巷稳住家业。
                        46-95章（2009-2013｜小学高年级）：省城求学参赛。
                        """)
                .build();
        var ch45Calendar = ChapterSummaryEntity.builder().chapterNo(45).timePoint("2002年冬夜")
                .consistencyFacts(List.of(new ChapterSummaryEntity.ConsistencyFact("NUMBER", "主角年龄", "4岁", "主角", "4岁")))
                .build();
        var calendarCtx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContextEntity(calendarStory)
                .chapterSummaries(List.of(ch45Calendar))
                .build();
        String calendarPrompt = service.buildPlanPrompt(calendarCtx, 46, 46, null, false, null, null);
        assertTrue(calendarPrompt.contains("【当前实写所处大纲段（第1-45章）】"), calendarPrompt);
        assertTrue(calendarPrompt.contains("在旧巷稳住家业"), calendarPrompt);
        assertTrue(calendarPrompt.contains("【后续待跃迁目标段（第46-95章，尚未进入）】"), calendarPrompt);
        assertTrue(calendarPrompt.contains("当前实写所处段：第 1–45 章（已超出原章预算 1 章）"), calendarPrompt);
        assertTrue(calendarPrompt.contains("按章号对应的目标段：第 46–95 章"), calendarPrompt);
        assertTrue(calendarPrompt.contains("进度对齐依据：公历年份轴：实写停留在 2002 年，落后于目标段起始 2009 年"), calendarPrompt);
        assertTrue(calendarPrompt.contains("避免提前引入未到期的年代、年龄、境界或身份设定"), calendarPrompt);
        assertTrue(calendarPrompt.contains("不要把前序段已完成事件再次分配"), calendarPrompt);
        assertEquals(1, calendarPrompt.split("已超出原章预算", -1).length - 1, "超期提示只应出现一次：" + calendarPrompt);
        assertFalse(calendarPrompt.contains("优先安排明确的时间跳跃或阶段转场"), "不给规划追加强跳/追赶命令：" + calendarPrompt);
        assertFalse(calendarPrompt.contains("避免继续碎步原地滞留"), calendarPrompt);
        assertFalse(calendarPrompt.contains("切勿在未完成自然时间或阶段跃迁前"), calendarPrompt);

        // 1b. 第 81 章实写停在 2002 年 vs 目标段起点 2009 年：进度落后清晰可见、偏差说明合并为单份且无追赶命令
        var ch80Calendar = ChapterSummaryEntity.builder().chapterNo(80).timePoint("2002年6月26日（周三）傍晚")
                .consistencyFacts(List.of(new ChapterSummaryEntity.ConsistencyFact("NUMBER", "主角年龄", "4岁", "主角", "4岁")))
                .build();
        var ch81Ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContextEntity(calendarStory)
                .chapterSummaries(List.of(ch80Calendar))
                .build();
        String ch81Prompt = service.buildPlanPrompt(ch81Ctx, 81, 81, null, false, null, null);
        assertTrue(ch81Prompt.contains("【当前实写所处大纲段（第1-45章）】"), ch81Prompt);
        assertTrue(ch81Prompt.contains("【后续待跃迁目标段（第46-95章，尚未进入）】"), ch81Prompt);
        assertTrue(ch81Prompt.contains("当前实写所处段：第 1–45 章（已超出原章预算 36 章）"), ch81Prompt);
        assertTrue(ch81Prompt.contains("按章号对应的目标段：第 46–95 章"), ch81Prompt);
        assertTrue(ch81Prompt.contains("实写停留在 2002 年，落后于目标段起始 2009 年"), ch81Prompt);
        assertEquals(1, ch81Prompt.split("已超出原章预算", -1).length - 1, ch81Prompt);
        assertFalse(ch81Prompt.contains("优先收束并安排自然时间/阶段推进"), ch81Prompt);
        assertFalse(ch81Prompt.contains("优先安排明确的时间跳跃或阶段转场"), ch81Prompt);
        assertFalse(ch81Prompt.contains("【防错位与推进提醒】"), ch81Prompt);

        // 2. 玄幻修真无历法阶段脱节：炼气六层/外门 vs 筑基期/内门
        StoryContextEntity fantasyStory = StoryContextEntity.builder()
                .novel_title("青云录").theme("仙侠修真")
                .chapterGoal("""
                        1-45章（炼气期/外门）：外门打牢根基。
                        46-95章（筑基期/内门）：内门秘境历练。
                        """)
                .build();
        var fantasyCtx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContextEntity(fantasyStory)
                .chapterSummaries(List.of(ChapterSummaryEntity.builder()
                        .chapterNo(45).cultivationRealm("炼气六层").placePoint("外门").build()))
                .build();
        String fantasyPrompt = service.buildPlanPrompt(fantasyCtx, 46, 46, null, false, null, null);
        assertTrue(fantasyPrompt.contains("当前实写所处段：第 1–45 章（已超出原章预算 1 章）"), fantasyPrompt);
        assertTrue(fantasyPrompt.contains("外门打牢根基"), fantasyPrompt);
        assertTrue(fantasyPrompt.contains("【后续待跃迁目标段"), fantasyPrompt);

        // 3. 自定义古风纪年脱节：天启二年 vs 天启五年—十年
        StoryContextEntity eraStory = StoryContextEntity.builder()
                .novel_title("长安雪").theme("历史权谋")
                .chapterGoal("""
                        1-45章（天启元年—三年）：潜伏京师查案。
                        46-95章（天启五年—十年）：入朝主政变法。
                        """)
                .build();
        var eraCtx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContextEntity(eraStory)
                .chapterSummaries(List.of(dated(45, "天启二年秋")))
                .build();
        String eraPrompt = service.buildPlanPrompt(eraCtx, 46, 46, null, false, null, null);
        assertTrue(eraPrompt.contains("当前实写所处段：第 1–45 章（已超出原章预算 1 章）"), eraPrompt);
        assertTrue(eraPrompt.contains("天启"), eraPrompt);

        // 4. 正常对齐（2009 年）：保持原有作者大纲段格式
        var alignedCtx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContextEntity(calendarStory)
                .chapterSummaries(List.of(dated(45, "2009年秋")))
                .build();
        String alignedPrompt = service.buildPlanPrompt(alignedCtx, 46, 46, null, false, null, null);
        assertTrue(alignedPrompt.contains("作者大纲段：第 46–95 章"), alignedPrompt);
        assertFalse(alignedPrompt.contains("【当前实写所处大纲段"), alignedPrompt);
    }

    @Test
    void autoExtractForeshadowOffOmitsLegacyForeshadowsInPlanWhileKeepingAuthorGuidanceAndSummaries() {
        var props = new cn.novel.yonren.domain.novel.config.StoryProperties();
        var realMemory = new ChapterMemoryService(new ForeshadowPriorityService());
        realMemory.setStoryProperties(props);
        ReflectionTestUtils.setField(service, "chapterMemoryService", realMemory);
        ReflectionTestUtils.setField(service, "storyProperties", props);

        var oldSeed = new ChapterSummaryEntity.SeedEntry("旧阁楼铜铃暗记", "旧阁楼里挂着一枚铜铃。", 4);
        oldSeed.setForeshadowId("F1-1");
        var ch1 = ChapterSummaryEntity.builder().chapterNo(1).title("旧阁楼").summary("整理旧阁楼与书架。")
                .itemStates(List.of(new ChapterSummaryEntity.StateEntry("旧座钟", "放在厅堂", "厅堂里立着旧座钟。")))
                .foreshadowSeeds(List.of(oldSeed)).foreshadowingNew(List.of("旧阁楼铜铃暗记")).build();
        var ch5 = ChapterSummaryEntity.builder().chapterNo(5).title("盘账").summary("核对月度账目。").build();

        when(storyMemoryService.isDisabled()).thenReturn(false);
        when(storyMemoryService.buildPlanQuery(any(), any(), any())).thenReturn("旧座钟");
        when(storyMemoryService.retrieve(any(), any(), any(), any(), any())).thenReturn(List.of(
                new StoryMemoryService.RecallHit("第1章《旧阁楼》\n剧情：整理旧阁楼。\n伏笔埋设：旧阁楼铜铃暗记",
                        0.9, StoryMemoryService.KIND_CHAPTER, 1)));

        var authorEntry = new cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot.Entry(
                "e-1",
                cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot.Kind.FORESHADOW,
                "南码头密信",
                cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot.Operation.FUTURE_INTENT,
                null, "第6章由作者手工引出南码头密信", "作者手工安排", null, null, null, 6,
                cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot.Status.INTENT);
        var authoring = new cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot(
                2, "rev-1", "h1", 1, java.util.Map.of(), List.of(authorEntry), null);
        var story = StoryContextEntity.builder().novel_title("旧城记").storyAuthoring(authoring).build();

        var ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContextEntity(story)
                .chapterSummaries(List.of(ch1, ch5))
                .build();

        // 默认关闭：规划 prompt 无旧自动伏笔账与旧伏笔召回，保留正常摘要、物品旧事与作者手工安排
        String offPrompt = service.buildPlanPrompt(ctx, 6, 6, null, false, null, null);
        assertFalse(offPrompt.contains("旧阁楼铜铃暗记"), "默认关闭时规划 prompt 不应含旧自动伏笔账或旧伏笔召回：" + offPrompt);
        assertTrue(offPrompt.contains("核对月度账目"), "近章正常摘要应完整保留");
        assertTrue(offPrompt.contains("旧座钟"), "正常物品旧事召回应完整保留");
        assertTrue(offPrompt.contains("第6章由作者手工引出南码头密信"), "作者手工安排必须保留");

        // 显式开启：历史摘要数据完好，旧自动伏笔账与召回均可完整恢复
        props.getSummary().setAutoExtractForeshadow(true);
        String onPrompt = service.buildPlanPrompt(ctx, 6, 6, null, false, null, null);
        assertTrue(onPrompt.contains("旧阁楼铜铃暗记"), "显式开启后应恢复旧自动伏笔账与召回：" + onPrompt);
        assertTrue(onPrompt.contains("第6章由作者手工引出南码头密信"));
    }
}
