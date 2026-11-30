package cn.novel.yonren.domain.novel.service.armory.prompt.strategy;

import cn.novel.yonren.domain.novel.service.armory.prompt.PromptRuleFileLoader;
import cn.novel.yonren.domain.novel.service.armory.prompt.PromptBuilder;
import cn.novel.yonren.domain.novel.service.armory.prompt.reference.ReferenceUsagePolicy;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptRule;
import cn.novel.yonren.types.enums.PromptScene;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 题材资料策略测试：整包装配、场景过滤、DEFAULT 兜底与空内容跳过
 */
class GenreMaterialStrategyTest {

    private PromptRuleFileLoader fileLoader;
    private GenreMaterialStrategy strategy;

    @BeforeEach
    void setUp() {
        fileLoader = mock(PromptRuleFileLoader.class);
        strategy = new GenreMaterialStrategy(fileLoader, new ReferenceUsagePolicy());
        when(fileLoader.load(anyString())).thenReturn(null);
    }

    @Test
    void fantasyPlanLoadsStyleAndArc() {
        stubFantasy();

        List<PromptRule> rules = strategy.load(PromptScene.CHAPTER_PLAN, ctx("玄幻"));

        assertEquals(List.of("style-fantasy", "genre-style-fantasy", "genre-arc-fantasy"), names(rules));
        rules.forEach(rule -> assertEquals(PromptRule.InjectPosition.USER_TAIL, rule.getInjectPosition()));
    }

    @Test
    void wuxiaPackLoadsPlannedMaterialsAndChapterExemplar() {
        GenreMaterialStrategy registered = new GenreMaterialStrategy(
                new PromptRuleFileLoader(), new ReferenceUsagePolicy());

        List<String> plan = names(registered.load(PromptScene.CHAPTER_PLAN, ctx("武侠")));
        assertEquals(List.of("style-wuxia", "genre-style-wuxia", "genre-arc-wuxia"), plan);

        List<String> content = names(registered.load(PromptScene.CHAPTER_CONTENT,
                PromptContext.builder().theme("武侠").chapterBrief("长老要按门规处置弟子").build()));
        assertTrue(content.contains("genre-exemplar-wuxia"), content.toString());
    }

    @Test
    void fantasyContentSceneSkipsArcTemplates() {
        stubFantasy();

        List<PromptRule> rules = strategy.load(PromptScene.CHAPTER_CONTENT,
                PromptContext.builder().theme("玄幻").chapterBrief("排队领例钱").build());

        // 弧线模板是规划素材，正文场景不注入；范例双场景注入
        assertEquals(List.of("style-fantasy", "genre-style-fantasy", "genre-exemplar-fantasy"), names(rules));
    }

    @ParameterizedTest
    @CsvSource({
            "现代言情, 她第一次主动向对方发出约会邀请。, 桂花酒酿, 股东授权书",
            "悬疑刑侦, 程野回访死者家，想弄清谁来过。, 男式拖鞋, 监控截图",
            "悬疑刑侦, 刑警拿着监控逐项核对口供。, 监控截图, 男式拖鞋",
            "悬疑刑侦, 本章暂不核对口供，先回访死者家。, 男式拖鞋, 监控截图"
    })
    void rendersOnlyTheProseForThePlannedScene(String theme, String brief, String included, String excluded) {
        String content = fixedExemplar(theme, brief).orElseThrow();
        assertEquals(1, content.lines().filter(line -> line.startsWith("## ")).count());
        assertTrue(content.contains(included));
        assertFalse(content.contains(excluded));
    }

    @Test
    void multipleMatchingScenesKeepSourceOrder() {
        String content = fixedExemplar("悬疑", "本章先核对口供，下午回访死者家。").orElseThrow();
        assertEquals(List.of("## 范例一：日常违和感（线索自然埋设）", "## 范例二：审讯对峙（信息控制）"),
                content.lines().filter(line -> line.startsWith("## ")).toList());
        assertTrue(content.contains("男式拖鞋"));
        assertTrue(content.contains("监控截图"));
    }

    @ParameterizedTest
    @CsvSource({
            "现代言情, 她花了一下午整理发票。",
            "悬疑刑侦, ",
            "悬疑刑侦, 本章暂不核对口供。",
            "现代言情, 本章暂不揭穿身份。",
            "玄幻修仙, 沈砚领取两块竹牌，随后回屋整理床铺。"
    })
    void ordinaryMissingOrDeferredTasksSkipTheGenreExemplar(String theme, String brief) {
        assertTrue(fixedExemplar(theme, brief).isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
            "玄幻修仙, 出门领例钱, 领例钱的队伍",
            "异能, 显露异能, 能力展示",
            "末世, 收留幸存者, 收人的决定",
            "无限流, 规则冲突, 矛盾规则",
            "架空历史, 廷议, 廷议争的是粮道",
            "都市重生, 抢占商机, 先知信息差"
    })
    void otherGenresLoadTheirRelevantExample(String theme, String brief, String expectedHeading) {
        List<String> headings = fixedExemplar(theme, brief).orElseThrow().lines()
                .filter(line -> line.startsWith("## ")).toList();
        assertEquals(1, headings.size());
        assertTrue(headings.get(0).contains(expectedHeading));
    }

    private Optional<String> fixedExemplar(String theme, String brief) {
        GenreMaterialStrategy registered = new GenreMaterialStrategy(new PromptRuleFileLoader(), new ReferenceUsagePolicy());
        PromptContext context = PromptContext.builder().theme(theme).chapterBrief(brief).build();
        return registered.load(PromptScene.CHAPTER_CONTENT, context).stream()
                .filter(rule -> rule.getName().startsWith("genre-exemplar-"))
                .map(PromptRule::getContent)
                .findFirst();
    }

    @Test
    void writingAndRevisionUseProseWhileAuditKeepsTeachingNotes() {
        GenreMaterialStrategy registered = new GenreMaterialStrategy(new PromptRuleFileLoader(), new ReferenceUsagePolicy());
        PromptContext context = PromptContext.builder().theme("悬疑").chapterBrief("程野回访死者家").build();
        for (PromptScene scene : List.of(PromptScene.CHAPTER_CONTENT, PromptScene.CHAPTER_REVISE, PromptScene.CHAPTER_AUDIT)) {
            String content = registered.load(scene, context).stream()
                    .filter(rule -> rule.getName().equals("genre-exemplar-suspense"))
                    .findFirst().orElseThrow().getContent();
            assertTrue(content.contains("水池里放着两只饭碗"));
            assertEquals(scene == PromptScene.CHAPTER_AUDIT, content.contains("【场景指令】"));
            assertEquals(scene == PromptScene.CHAPTER_AUDIT, content.contains("【思维链拆解】"));
        }
    }

    @Test
    void missingGenreExemplarsAreSkippedWithoutChangingStyleOrFallingBackToSharedProse() {
        var registered = new GenreMaterialStrategy(new PromptRuleFileLoader(), new ReferenceUsagePolicy());

        for (String theme : List.of("架空历史", "武侠江湖", "剑与魔法", "战争群像", "网游",
                "体育竞技", "种田", "青春校园", "娱乐圈", "职业文", "航海探险", "校园电竞")) {
            PromptContext context = PromptContext.builder().theme(theme)
                    .chapterBrief("人物处理本章任务并面对后果。").build();
            List<PromptRule> rules = registered.load(PromptScene.CHAPTER_CONTENT, context);
            assertTrue(rules.stream().noneMatch(rule -> rule.getName().startsWith("genre-exemplar-")), theme);
        }
    }

    @ParameterizedTest
    @CsvSource({
            "架空历史, 复查旧案查验底簿。, 旧案里的一张签收单",
            "民俗怪谈, 调查者开始追查传闻。, 传闻从哪一家开始",
            "科幻末世, 为整栋楼采购物资。, 囤货写过程感"
    })
    void existingGenreExemplarsRemainAvailable(String theme, String brief, String heading) {
        String excerpt = fixedExemplar(theme, brief).orElseThrow();
        List<String> headings = excerpt.lines().filter(line -> line.startsWith("## ")).toList();
        assertEquals(1, headings.size());
        assertTrue(headings.get(0).contains(heading));
    }

    @Test
    void defaultGenreOnlyFallsBackToDefaultStyle() {
        when(fileLoader.load("styles/default.md")).thenReturn("默认风格内容");

        List<PromptRule> rules = strategy.load(PromptScene.CHAPTER_PLAN, ctx("信件体小品"));

        assertEquals(List.of("style-default"), names(rules));
        assertEquals("默认风格内容", rules.get(0).getContent());
    }

    @ParameterizedTest
    @CsvSource({
            "CHAPTER_CONTENT, 武侠, 传统武侠, wuxia",
            "CHAPTER_REVISE, 玄幻, 语域：冷峻白描古风，叙事克制, fantasy",
            "CHAPTER_PLAN, 武侠, 本书采用传统武侠风格, wuxia",
            "CHAPTER_AUDIT, 玄幻, 冷峻白描古风, fantasy",
            "SETTING_DRAFT, 武侠, 古典评书风, wuxia"
    })
    void authorStyleDescriptionsUseGenreStyleInTheAssembledPrompt(PromptScene scene, String theme, String style,
                                                                 String genre) {
        var registered = new GenreMaterialStrategy(new PromptRuleFileLoader(), new ReferenceUsagePolicy());
        var builder = new PromptBuilder(List.of(registered));
        var context = PromptContext.builder().theme(theme).style(style).build();
        String prompt = builder.buildUserTail(scene, context);

        assertTrue(prompt.contains("【style-" + genre + "】"));
        assertFalse(prompt.contains("【style-register-"));
        assertEquals(style, context.getStyle());
    }

    @ParameterizedTest
    @CsvSource(value = {"武侠江湖|", "传统武侠|避免传统武侠", "武侠|传统武侠，冷峻白描古风",
            "武侠|传统武侠", "武侠|传统古典评书风"}, delimiter = '|')
    void authorStyleTextDoesNotOverrideGenreStyle(String theme, String style) {
        when(fileLoader.load("styles/wuxia.md")).thenReturn("作者保存的武侠题材卡");
        var context = PromptContext.builder().theme(theme).style(style).build();
        List<PromptRule> rules = strategy.load(PromptScene.CHAPTER_CONTENT, context);

        assertEquals(List.of("style-wuxia"), names(rules));
        assertEquals("作者保存的武侠题材卡", rules.get(0).getContent());
    }

    @Test
    void authorStyleKeepsMatchingGenreExemplar() {
        var registered = new GenreMaterialStrategy(new PromptRuleFileLoader(), new ReferenceUsagePolicy());
        var context = PromptContext.builder().theme("玄幻").style("冷峻白描古风").chapterBrief("排队领例钱").build();
        List<PromptRule> rules = registered.load(PromptScene.CHAPTER_CONTENT, context);

        assertEquals(List.of("style-fantasy", "genre-style-fantasy", "genre-exemplar-fantasy"),
                names(rules));
    }

    @Test
    void wuxiaGenreLoadsGenrePack() {
        when(fileLoader.load("styles/wuxia.md")).thenReturn("武侠风格");
        when(fileLoader.load("references/genres/wuxia/style-references.md")).thenReturn("武侠题材风格");
        when(fileLoader.load("references/genres/wuxia/arc-templates.md")).thenReturn("武侠弧线");
        when(fileLoader.load("references/genres/wuxia/exemplars.md")).thenReturn("武侠范例");

        List<PromptRule> rules = strategy.load(PromptScene.CHAPTER_PLAN, ctx("武侠江湖"));

        assertEquals(List.of("style-wuxia", "genre-style-wuxia", "genre-arc-wuxia"), names(rules));
    }

    @Test
    void urbanGenreLoadsGenrePack() {
        // 都市现实题材包：此前"都市重生"落 DEFAULT 完全没有题材资料
        when(fileLoader.load("styles/urban.md")).thenReturn("都市风格");
        when(fileLoader.load("references/genres/urban/style-references.md")).thenReturn("都市题材风格");
        when(fileLoader.load("references/genres/urban/arc-templates.md")).thenReturn("都市弧线");
        when(fileLoader.load("references/genres/urban/exemplars.md")).thenReturn("都市范例");

        List<PromptRule> rules = strategy.load(PromptScene.CHAPTER_PLAN, ctx("都市重生"));

        assertEquals(List.of("style-urban", "genre-style-urban", "genre-arc-urban"), names(rules));
    }

    @Test
    void styleFileMissingFallsBackToDefault() {
        when(fileLoader.load("styles/fantasy.md")).thenReturn(null);
        when(fileLoader.load("styles/default.md")).thenReturn("默认风格内容");
        when(fileLoader.load("references/genres/fantasy/style-references.md")).thenReturn("题材风格");
        when(fileLoader.load("references/genres/fantasy/arc-templates.md")).thenReturn("弧线模板");

        List<PromptRule> rules = strategy.load(PromptScene.CHAPTER_PLAN, ctx("玄幻修仙"));

        assertEquals("默认风格内容", byName(rules, "style-fantasy").getContent());
    }

    @Test
    void blankContentEntrySkipped() {
        when(fileLoader.load("styles/fantasy.md")).thenReturn("   ");
        when(fileLoader.load("references/genres/fantasy/style-references.md")).thenReturn("题材风格");

        List<PromptRule> rules = strategy.load(PromptScene.CHAPTER_CONTENT, ctx("玄幻"));

        // 空内容条目不产出规则
        assertEquals(List.of("genre-style-fantasy"), names(rules));
    }

    @Test
    void supportsRequiresContext() {
        assertFalse(strategy.supports(PromptScene.CHAPTER_PLAN, null));
        assertTrue(strategy.supports(PromptScene.CHAPTER_PLAN, ctx("悬疑")));
    }

    @Test
    void directFlagDoesNotChangeTheGenrePackInOtherScenes() {
        stubFantasy();
        var context = PromptContext.builder().theme("玄幻").chapterBrief("排队领例钱").directWriterMode(true).build();

        assertEquals(List.of("style-fantasy", "genre-style-fantasy", "genre-arc-fantasy"),
                names(strategy.load(PromptScene.CHAPTER_PLAN, context)));
    }

    @ParameterizedTest
    @CsvSource({
            "修仙, fantasy",
            "魔法, magic",
            "异能, ability",
            "悬疑刑侦, suspense",
            "现代言情, romance",
            "末世, apocalypse",
            "无限流, infinite-flow",
            "电竞, gaming",
            "武侠, wuxia",
            "历史, history",
            "篮球, sports",
            "校园, school",
            "娱乐圈, performing-arts",
            "职场, workplace",
            "探险, adventure",
            "都市重生, urban",
            "科幻末世, apocalypse",
            "星际科幻, default",
            "信件体小品, default"
    })
    void directWriterModeLoadsOnlyTheBundledStyleAnchor(String theme, String genre, @TempDir Path assetRoot) {
        PromptRuleFileLoader classpathLoader = new PromptRuleFileLoader();
        ReflectionTestUtils.invokeMethod(classpathLoader, "overrideUserAssetRootForTest", assetRoot);
        GenreMaterialStrategy bundled = new GenreMaterialStrategy(classpathLoader, new ReferenceUsagePolicy());
        var context = PromptContext.builder().theme(theme).style("冷峻白描").chapterBrief("排队领例钱")
                .directWriterMode(true).build();

        List<PromptRule> rules = bundled.load(PromptScene.CHAPTER_CONTENT, context);

        assertEquals(List.of("style-anchor-" + genre), names(rules));
        assertFalse(rules.get(0).getContent().isBlank());
        assertEquals(classpathLoader.load("styles/anchors/" + genre + ".md"), rules.get(0).getContent());
        assertEquals(PromptRule.InjectPosition.USER_TAIL, rules.get(0).getInjectPosition());
    }

    @Test
    void directWriterModeWithoutAnAnchorDoesNotLoadTheLongGenrePack() {
        stubFantasy();
        when(fileLoader.load("styles/anchors/fantasy.md")).thenReturn("  ");
        var context = PromptContext.builder().theme("玄幻").chapterBrief("排队领例钱").directWriterMode(true).build();

        assertTrue(strategy.load(PromptScene.CHAPTER_CONTENT, context).isEmpty());
    }

    private void stubFantasy() {
        when(fileLoader.load("styles/fantasy.md")).thenReturn("风格内容");
        when(fileLoader.load("references/genres/fantasy/style-references.md")).thenReturn("题材风格");
        when(fileLoader.load("references/genres/fantasy/arc-templates.md")).thenReturn("弧线模板");
        when(fileLoader.load("references/genres/fantasy/exemplars.md"))
                .thenReturn("# 玄幻/修仙 正文范例\n\n## 范例一：领例钱的队伍（利益链与让步依据）\n\n正文范例");
    }

    private PromptContext ctx(String theme) {
        return PromptContext.builder().theme(theme).style(null).build();
    }

    private List<String> names(List<PromptRule> rules) {
        return rules.stream().map(PromptRule::getName).collect(Collectors.toList());
    }

    private PromptRule byName(List<PromptRule> rules, String name) {
        return rules.stream().filter(r -> r.getName().equals(name)).findFirst().orElseThrow();
    }

}
