package cn.novel.yonren.domain.novel.service.armory.node;

import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 故事上下文拼装测试：侧重「人物档案」行的出现/缺席。
 *
 * 人物档案由作者在 bible 中声明，为跨章固定设定提供事实锚。
 * 本节点将其渲染进故事设定段，让规划与正文场景共享相同约束。
 */
class BuildStoryContextNodeTest {

    @Mock
    private BuildVolumeBlueprintNode buildVolumeBlueprintNode;

    @InjectMocks
    private BuildStoryContextNode node;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
    }

    private static ArmoryCommandEntity commandWith(String characterProfiles) {
        return ArmoryCommandEntity.builder()
                .storyContextEntity(StoryContextEntity.builder()
                        .novel_title("甲").theme("乙").style("丙").worldSetting("丁")
                        .perspective("戊").targetAudience("己").tone("庚")
                        .protagonist("角色丙").characterProfiles(characterProfiles)
                        .outline("概述").chapterCount(5).chapterGoal("章节目标")
                        .build())
                .build();
    }

    private static ArmoryCommandEntity commandWithFeatures(StoryVO.StoryFeatures features) {
        ArmoryCommandEntity command = commandWith(null);
        StoryVO storyVO = new StoryVO();
        storyVO.setFeatures(features);
        command.setStoryVO(storyVO);
        return command;
    }

    @Test
    @DisplayName("声明了人物档案：渲染进故事设定，并标注「不得改变」")
    void rendersCharacterProfilesWhenDeclared() throws Exception {
        DefaultArmoryFactory.DynamicContext ctx = new DefaultArmoryFactory.DynamicContext();

        node.doApply(commandWith("角色己（女，用「她」）；角色丙（男，用「他」）"), ctx);

        String storyContext = ctx.getStoryContext();
        assertTrue(storyContext.contains("主要人物（代词与既定事实，全书必须一致，不得改变）"),
                "人物档案必须进故事设定（规划与正文共用这一段）：" + storyContext);
        assertTrue(storyContext.contains("角色己（女，用「她」）"), storyContext);
    }

    @Test
    void globalCharacterFactsSurviveChapterGoalWindowing() throws Exception {
        ArmoryCommandEntity command = commandWith("周秀兰：主角母亲，姓名为既定事实。");
        command.getStoryContextEntity().setChapterGoal(
                "第一卷（1-20章）：1-3章：开篇入学；4-20章：结识朋友||"
                        + "第二卷（306-374章）：306-374章：周秀兰处理远期家业危机");
        DefaultArmoryFactory.DynamicContext ctx = new DefaultArmoryFactory.DynamicContext();
        node.doApply(command, ctx);
        assertTrue(ctx.getStoryContext().contains("周秀兰：主角母亲，姓名为既定事实。"));
        assertTrue(ctx.getStoryContext().contains("开篇入学"));
        assertFalse(ctx.getStoryContext().contains("远期家业危机"));
    }

    @Test
    @DisplayName("未声明（老故事）：整行不出现——不能给模型一个空栏去猜")
    void omitsCharacterProfileLineWhenBlank() throws Exception {
        DefaultArmoryFactory.DynamicContext ctx = new DefaultArmoryFactory.DynamicContext();

        node.doApply(commandWith("   "), ctx);

        assertFalse(ctx.getStoryContext().contains("主要人物"), ctx.getStoryContext());
        assertTrue(ctx.getStoryContext().contains("主人公：角色丙"), "其余字段不受影响");
    }

    @Test
    @DisplayName("声明了金手指：名称与使用纪律进故事设定（规划与正文共用，首章就能拿到）")
    void rendersCheatMechanismWhenDeclared() throws Exception {
        StoryVO.StoryFeatures features = new StoryVO.StoryFeatures();
        features.setHasCheatMechanism(true);
        features.setCheatMechanismName("签到系统");
        features.setCheatUsageInterval(3);
        DefaultArmoryFactory.DynamicContext ctx = new DefaultArmoryFactory.DynamicContext();

        node.doApply(commandWithFeatures(features), ctx);

        String storyContext = ctx.getStoryContext();
        assertTrue(storyContext.contains("核心机制：故事存在金手指/系统「签到系统」"), storyContext);
        assertTrue(storyContext.contains("连续 3 章内至少有一次有意义的使用；普通提及不计"), storyContext);
        assertTrue(ctx.getCorePremiseAnchor().contains("主角核心优势：签到系统"));

        // 未显式填写使用频率时，不默认推导 3 章纪律
        StoryVO.StoryFeatures noInterval = new StoryVO.StoryFeatures();
        noInterval.setHasCheatMechanism(true);
        noInterval.setCheatMechanismName("签到系统");
        noInterval.setCheatUsageInterval(null);
        DefaultArmoryFactory.DynamicContext noIntervalCtx = new DefaultArmoryFactory.DynamicContext();
        node.doApply(commandWithFeatures(noInterval), noIntervalCtx);
        assertFalse(noIntervalCtx.getStoryContext().contains("连续 3 章"), noIntervalCtx.getStoryContext());
        assertTrue(noIntervalCtx.getStoryContext().contains("按剧情需要自然体现"), noIntervalCtx.getStoryContext());
    }

    @Test
    void extractsBoundedStablePremiseAcrossChapterOffsets() throws Exception {
        ArmoryCommandEntity command = commandWith(null);
        StoryContextEntity story = command.getStoryContextEntity();
        story.setTheme("悬疑");
        story.setTone("冷峻");
        story.setProtagonist("被误认成小偷的修表师。" + "其余经历".repeat(400));
        story.setOutline("途中琐事".repeat(1000)
                + "\n- 核心矛盾：城中钟楼将锈停\n- 终局目标：让幸存者找到归途\n");
        story.setChapterGoal("当章窗口不应写入书级核心锚");
        var first = new DefaultArmoryFactory.DynamicContext();
        var continued = DefaultArmoryFactory.DynamicContext.builder().chapterOffset(19).build();

        node.doApply(command, first);
        node.doApply(command, continued);

        String anchor = first.getCorePremiseAnchor();
        assertEquals(anchor, continued.getCorePremiseAnchor());
        assertTrue(anchor.length() <= 500, anchor);
        assertTrue(anchor.contains("题材：悬疑") && anchor.contains("基调：冷峻"), anchor);
        assertTrue(anchor.contains("被误认成小偷的修表师"), anchor);
        assertTrue(anchor.contains("城中钟楼将锈停") && anchor.contains("让幸存者找到归途"), anchor);
        assertFalse(anchor.contains("当章窗口") || anchor.contains("途中琐事"), anchor);
    }

    @Test
    @DisplayName("未声明或明确没有金手指：整段不出现，历史行为不变")
    void omitsCheatMechanismWhenNotEnabled() throws Exception {
        StoryVO.StoryFeatures features = new StoryVO.StoryFeatures();
        features.setHasCheatMechanism(false);
        DefaultArmoryFactory.DynamicContext ctx = new DefaultArmoryFactory.DynamicContext();

        node.doApply(commandWithFeatures(features), ctx);

        assertFalse(ctx.getStoryContext().contains("核心机制"), ctx.getStoryContext());
    }

    @Test
    @DisplayName("规划核心设定 4 参重载：实写落后于章号预算时保留当前实写段并隔离后续待跃迁段，3 参重载保持兼容")
    void renderPlanCoreSetting_alignsChapterGoalAcrossGenres() {
        StoryContextEntity calendarStory = StoryContextEntity.builder()
                .novel_title("旧巷年华").theme("都市重生")
                .chapterGoal("""
                        1-45章（2002年—2008年｜4岁至小学中期）：在旧巷守住家业。
                        46-95章（2009-2013｜小学高年级）：省城求学参赛。
                        """)
                .build();
        List<ChapterSummaryEntity> behindSummaries = List.of(
                ChapterSummaryEntity.builder().chapterNo(45).timePoint("2002年冬").build());

        String alignedView = BuildStoryContextNode.renderPlanCoreSetting(calendarStory, 46, 46, behindSummaries);
        assertTrue(alignedView.contains("【当前实写所处大纲段"), alignedView);
        assertTrue(alignedView.contains("在旧巷守住家业"), alignedView);
        assertTrue(alignedView.contains("【后续待跃迁目标段"), alignedView);
        assertTrue(alignedView.contains("省城求学参赛"), alignedView);

        // 3 参旧重载与无摘要时保持原窗口化行为
        String legacyView = BuildStoryContextNode.renderPlanCoreSetting(calendarStory, 46, 46);
        assertFalse(legacyView.contains("【当前实写所处大纲段"), legacyView);
        assertTrue(legacyView.contains("省城求学参赛"), legacyView);
        assertEquals(legacyView, BuildStoryContextNode.renderPlanCoreSetting(calendarStory, 46, 46, List.of()));

        // 玄幻无历法阶段脱节同样识别
        StoryContextEntity fantasyStory = StoryContextEntity.builder()
                .novel_title("青云问道").theme("仙侠修真")
                .chapterGoal("""
                        1-45章（炼气期/外门）：外门打磨根基。
                        46-95章（筑基期/内门）：内门争锋夺宝。
                        """)
                .build();
        String fantasyView = BuildStoryContextNode.renderPlanCoreSetting(fantasyStory, 46, 46, List.of(
                ChapterSummaryEntity.builder().chapterNo(45).cultivationRealm("炼气六层").placePoint("外门").build()));
        assertTrue(fantasyView.contains("【当前实写所处大纲段"), fantasyView);
        assertTrue(fantasyView.contains("外门打磨根基"), fantasyView);
        assertTrue(fantasyView.contains("【后续待跃迁目标段"), fantasyView);
    }
}
