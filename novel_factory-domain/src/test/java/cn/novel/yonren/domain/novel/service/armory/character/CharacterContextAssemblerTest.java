package cn.novel.yonren.domain.novel.service.armory.character;

import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterDecisionProfile;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterDepthSettings;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CharacterContextAssemblerTest {
    @Test
    void writerViewKeepsDesignFieldsWithoutIdentityAndVersionMetadata() {
        var profiles = CharacterDecisionProfileService.adoptAuthor(null, List.of(
                new CharacterDecisionProfile("沈砚", false, "查明盐账", "获得信任", "害怕牵连无辜",
                        "先救人再查账", "不拿无辜者作交换", "管事的异常举动", "有证据才行动")), 1);
        var story = StoryContextEntity.builder()
                .characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(profiles).build();

        String planning = new CharacterContextAssembler().assemble(story, List.of("沈砚"), 3).text();
        String writing = new CharacterContextAssembler().assembleForWriter(story, List.of("沈砚"), 3).text();

        assertTrue(writing.contains("不拿无辜者作交换"));
        assertTrue(writing.contains("有证据才行动"));
        assertFalse(writing.contains("character-"));
        assertFalse(writing.contains("hash"));
        assertFalse(writing.contains("档案版本"));
        assertFalse(writing.contains("scenes.causality"));
        assertTrue(planning.contains("档案版本"), "原规划视图必须保持兼容");
        assertTrue(planning.contains("scenes.causality"));
    }

    @Test
    void compactWriterViewDropsAcademicFieldsAndKeepsDramaticHooks() {
        var profiles = CharacterDecisionProfileService.adoptAuthor(null, List.of(
                new CharacterDecisionProfile("苏尘", false, "保住大考资格", "在稳妥与冒险间建立稳定判断",
                        "怕被逐出药园", "长生大道＞名声排面", "不拿同门作弃子", "下品杂灵根进度慢",
                        "先侦察再评估收益成本")), 1);
        var story = StoryContextEntity.builder()
                .characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(profiles).build();

        String compact = new CharacterContextAssembler().assembleCompactForWriter(story, List.of("苏尘"), 1).text();

        assertTrue(compact.contains("【出场人物底色】"));
        assertTrue(compact.contains("诉求：保住大考资格"));
        assertTrue(compact.contains("忌惮与软肋：怕被逐出药园"));
        assertTrue(compact.contains("底线：不拿同门作弃子"));
        assertTrue(compact.contains("眼下牵挂：下品杂灵根进度慢"));
        assertFalse(compact.contains("在稳妥与冒险间建立稳定判断"));
        assertFalse(compact.contains("长生大道＞名声排面"));
        assertFalse(compact.contains("先侦察再评估收益成本"));
        assertFalse(compact.contains("character-"));
        assertFalse(compact.contains("hash"));
    }

    @Test
    void compactWriterViewDeduplicatesPrefixedAndBareProtagonistProfiles() {
        var prefixed = new CharacterDecisionProfile("主角黎恩", false, "带妹妹进内层", "家庭＞个人",
                "怕失控伤人", "尽量克制", "不滥杀无辜", "配额快断", "保留退路");
        var bare = new CharacterDecisionProfile("黎恩", false, "攒够资源进内层", "家人＞安全",
                "怕异化", "先避险", "不连累妹妹", "晶纹逼近临界", "先稳住药剂");
        var profiles = CharacterDecisionProfileService.adoptAuthor(null, List.of(prefixed, bare), 1);
        var story = StoryContextEntity.builder()
                .characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(profiles).build();

        String compact = new CharacterContextAssembler().assembleCompactForWriter(story, List.of("黎恩"), 1).text();

        assertFalse(compact.contains("主角黎恩"));
        assertTrue(compact.contains("\n黎恩\n"));
        assertTrue(compact.contains("诉求：攒够资源进内层"));
        assertFalse(compact.contains("诉求：带妹妹进内层"));

        var legacyOnly = CharacterDecisionProfileService.adoptAuthor(null, List.of(prefixed), 1);
        var legacyStory = StoryContextEntity.builder()
                .characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(legacyOnly).build();
        String legacyCompact = new CharacterContextAssembler().assembleCompactForWriter(legacyStory, List.of("黎恩"), 1).text();
        assertFalse(legacyCompact.contains("主角黎恩"));
        assertTrue(legacyCompact.contains("\n黎恩\n"));
        assertTrue(legacyCompact.contains("诉求：带妹妹进内层"));
    }

    @Test
    void compactWriterViewKeepsLockedFieldsAndFillsGapsFromBareAlias() {
        var locked = new CharacterDecisionProfile("主角黎恩", true, "寻找妹妹", null, null, null, null, null, null);
        var generated = new CharacterDecisionProfile("黎恩", false, "攒钱离开", null, "怕被认出来", null, null, null, null);
        var authorProfiles = CharacterDecisionProfileService.adoptAuthor(null, List.of(locked), 1);
        var profiles = CharacterDecisionProfileService.adoptAuto(authorProfiles, List.of(generated), 2);
        var story = StoryContextEntity.builder().characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(profiles).build();
        String lockedId = authorProfiles.profiles().get(0).characterId();
        String bareId = CharacterDecisionProfileService.characterId("黎恩");

        var compact = new CharacterContextAssembler().assembleCompactForWriter(story, List.of(lockedId), 2);

        assertTrue(compact.text().contains("\n黎恩\n诉求：寻找妹妹\n忌惮与软肋：怕被认出来"));
        assertFalse(compact.text().contains("攒钱离开"));
        assertEquals(List.of(lockedId + ":want", bareId + ":fearAndDefense"), compact.visibleFieldIds());
    }

    @Test
    void expressionBoundaryIsProjectedToWriterAndPlanningAndPreservesLegacyHashCompatibility() {
        var legacyCard = new CharacterDecisionProfile("陆瑾瑜", false, "护住家里安稳", "弥补前世遗憾",
                "怕家人受骗", "家人＞名利", "不伤至亲", "家里存单快到期", "借势观察");
        var legacySet = CharacterDecisionProfileService.adoptAuthor(null, List.of(legacyCard), 1);
        // 老档案（无 expressionBoundary 字段）经序列化反序列化后，contentHash 与 validatePersisted 必须保持兼容。
        String legacyJson = com.alibaba.fastjson2.JSON.toJSONString(legacySet);
        assertFalse(legacyJson.contains("expressionBoundary"));
        var reloadedLegacy = com.alibaba.fastjson2.JSON.parseObject(legacyJson,
                cn.novel.yonren.domain.novel.model.valobj.character.CharacterDecisionProfileSet.class);
        assertDoesNotThrow(() -> CharacterDecisionProfileService.validatePersisted(reloadedLegacy));
        assertEquals(legacySet.hash(), CharacterDecisionProfileService.contentHash(reloadedLegacy));

        // 带外在表达边界的新卡：参与 hash 防篡改，并在轻装写手视图与全量规划视图中透传。
        var boundedCard = new CharacterDecisionProfile("陆瑾瑜", false, "护住家里安稳", "弥补前世遗憾",
                "怕家人受骗", "家人＞名利", "不伤至亲", "家里存单快到期", "借势观察",
                "生理与身份受当前幼龄外壳约束：口语只能零碎短句与日常具象词，不可分条分析或使用成人专业术语");
        var boundedSet = CharacterDecisionProfileService.adoptAuthor(null, List.of(boundedCard), 1);
        assertNotEquals(legacySet.hash(), boundedSet.hash());

        var story = StoryContextEntity.builder()
                .characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(boundedSet).build();
        String compact = new CharacterContextAssembler().assembleCompactForWriter(story, List.of("陆瑾瑜"), 1).text();
        String planning = new CharacterContextAssembler().assemble(story, List.of("陆瑾瑜"), 1).text();

        assertTrue(compact.contains("外在表达与行动边界：生理与身份受当前幼龄外壳约束"));
        assertTrue(planning.contains("外在表达边界 [expressionBoundary]：生理与身份受当前幼龄外壳约束"));
    }

    @Test
    void safetyValveSuppressesStaleModelExpressionBoundaryAcrossUrbanGrowthAndRealmBreakthrough() {
        var urbanCard = new CharacterDecisionProfile("陆瑾瑜", false, "护住家里安稳", "弥补前世遗憾",
                "怕家人受骗", "家人＞名利", "不伤至亲", "家里存单快到期", "借势观察",
                "生理与身份受4岁幼童外壳约束：口语只能零碎短句");
        var urbanSet = CharacterDecisionProfileService.adoptAuto(null, List.of(urbanCard), 1);
        var urbanStory = StoryContextEntity.builder()
                .characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(urbanSet).build();
        var urbanSummaries = List.of(
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(1).timePoint("2002年正月初八")
                        .consistencyFacts(List.of(new cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ConsistencyFact(
                                "NUMBER", "主角年龄", "4岁", "陆瑾瑜", "四岁"))).build(),
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(45).timePoint("2008年九月初三")
                        .consistencyFacts(List.of(new cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ConsistencyFact(
                                "NUMBER", "主角年龄", "10岁", "陆瑾瑜", "十岁"))).build());

        var urbanAssembly = new CharacterContextAssembler()
                .assembleCompactForWriter(urbanStory, List.of("陆瑾瑜"), 46, urbanSummaries);
        assertTrue(urbanAssembly.text().contains("底色建档于第 1 章"));
        assertTrue(urbanAssembly.text().contains("诉求：护住家里安稳"));
        assertFalse(urbanAssembly.text().contains("4岁幼童外壳"), "显著代差下过期的模型 expressionBoundary 必须自动抑制");
        assertTrue(urbanAssembly.diagnostics().contains("STALE_EXPRESSION_BOUNDARY_SUPPRESSED:"
                + CharacterDecisionProfileService.characterId("陆瑾瑜")));

        // 玄幻修真：突破筑基但卡片未刷新时同样自动抑制过期 expressionBoundary
        var xianxiaCard = new CharacterDecisionProfile("苏尘", false, "稳固修为", "求长生",
                "怕强敌窥伺", "安全＞虚名", "不拿同门换利", "丹药紧缺", "先谋后动",
                "炼气三层低阶杂役：对外门执事只能低眉顺眼");
        var xianxiaSet = CharacterDecisionProfileService.adoptAuto(null, List.of(xianxiaCard), 1);
        var xianxiaStory = StoryContextEntity.builder()
                .characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(xianxiaSet).build();
        var xianxiaSummaries = List.of(
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(1).cultivationRealm("炼气三层").build(),
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(20).cultivationRealm("筑基初期").build());

        var xianxiaAssembly = new CharacterContextAssembler()
                .assembleForWriter(xianxiaStory, List.of("苏尘"), 21, xianxiaSummaries);
        assertTrue(xianxiaAssembly.text().contains("底色建档于第 1 章"));
        assertFalse(xianxiaAssembly.text().contains("炼气三层低阶杂役"));
        assertTrue(xianxiaAssembly.diagnostics().contains("STALE_EXPRESSION_BOUNDARY_SUPPRESSED:"
                + CharacterDecisionProfileService.characterId("苏尘")));

        // 一旦完成 refreshAuto 刷新至第 21 章，新阶段 expressionBoundary 正常渲染不被抑制
        var refreshedSet = CharacterDecisionProfileService.refreshAuto(xianxiaSet, List.of(
                new CharacterDecisionProfile("苏尘", false, "争夺真传名额", null, null, null, null, null, null,
                        "筑基初期内门修士：与执事平起平坐、言辞沉静")), 21);
        xianxiaStory.setCharacterDecisionProfiles(refreshedSet);
        var refreshedAssembly = new CharacterContextAssembler()
                .assembleCompactForWriter(xianxiaStory, List.of("苏尘"), 22, List.of(
                        xianxiaSummaries.get(0), xianxiaSummaries.get(1),
                        cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(21).cultivationRealm("筑基初期").build()));
        assertTrue(refreshedAssembly.text().contains("筑基初期内门修士"));
        assertTrue(refreshedAssembly.diagnostics().stream().noneMatch(d -> d.startsWith("STALE_EXPRESSION_BOUNDARY_SUPPRESSED:")));
    }

    @Test
    void safetyValveNeverSuppressesLockedOrAuthorCardsAndKeepsFreshModelBoundaryOnSmallStep() {
        var authorCard = new CharacterDecisionProfile("陆瑾瑜", false, "护住家里", null, null, null, null, null, null,
                "作者手写的外在表达约束");
        var lockedAuthorSet = CharacterDecisionProfileService.adoptAuthor(null, List.of(authorCard), 1);
        var story = StoryContextEntity.builder()
                .characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(lockedAuthorSet).build();
        var bigDrift = List.of(
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(1)
                        .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder().elapsedDays(0).build()).build(),
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(40)
                        .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder().elapsedDays(500).build()).build());

        var authorAssembly = new CharacterContextAssembler()
                .assembleCompactForWriter(story, List.of("陆瑾瑜"), 41, bigDrift);
        assertTrue(authorAssembly.text().contains("作者手写的外在表达约束"), "作者手写/确认卡绝不可被安全阀抑制");
        assertTrue(authorAssembly.diagnostics().stream().noneMatch(d -> d.startsWith("STALE_EXPRESSION_BOUNDARY_SUPPRESSED:")));

        // 仅推进几天且无代差：保留未刷新模型卡的 expressionBoundary
        var modelSet = CharacterDecisionProfileService.adoptAuto(null, List.of(
                new CharacterDecisionProfile("苏尘", false, "守药园", null, null, null, null, null, null, "外门弟子谨慎克制")), 1);
        var freshStory = StoryContextEntity.builder()
                .characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(modelSet).build();
        var smallStep = List.of(
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(1).cultivationRealm("炼气三层")
                        .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder().elapsedDays(0).build()).build(),
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(3).cultivationRealm("炼气三层")
                        .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder().elapsedDays(5).build()).build());

        var freshAssembly = new CharacterContextAssembler()
                .assembleCompactForWriter(freshStory, List.of("苏尘"), 4, smallStep);
        assertTrue(freshAssembly.text().contains("底色建档于第 1 章"));
        assertTrue(freshAssembly.text().contains("外门弟子谨慎克制"));
        assertTrue(freshAssembly.diagnostics().stream().noneMatch(d -> d.startsWith("STALE_EXPRESSION_BOUNDARY_SUPPRESSED:")));
    }

    @Test
    void perCardBaselineIsolatesRefreshedStaleLockedAndAuthorConfirmedCardsInSameAssembly() {
        var authorConfirmedCard = new CharacterDecisionProfile("陆远山", false, "保住厂里岗位", null, null, null,
                "不借高利贷", null, null, "作者确认的沉稳厂工口吻");
        var lockedCard = new CharacterDecisionProfile("周秀兰", true, "操持家务", null, null, null,
                "不欠外债", null, null, "锁定的精明母亲口吻");
        var baseSet = CharacterDecisionProfileService.adoptAuthor(null, List.of(authorConfirmedCard, lockedCard), 1);

        var refreshedHero = new CharacterDecisionProfile("陆瑾瑜", false, "劝父母避坑", null, null, null,
                "不伤至亲", null, null, "4岁幼童外壳：零碎短句");
        var staleFriend = new CharacterDecisionProfile("沈清欢", false, "弄堂玩伴", null, null, null,
                "不欺弱小", null, null, "4岁孩童零散口吻");
        var withModels = CharacterDecisionProfileService.adoptAuto(baseSet, List.of(refreshedHero, staleFriend), 1);

        // 仅刷新陆瑾瑜至第 46 章；沈清欢未刷新（仍为第 1 章），陆远山/周秀兰受保护
        var partialRefreshed = CharacterDecisionProfileService.refreshAuto(withModels, List.of(
                new CharacterDecisionProfile("陆瑾瑜", false, "组建小范围信息网", null, null, null, null, null, null,
                        "10岁少年清晰口吻，不再受幼童短句限制")
        ), 46);

        var story = StoryContextEntity.builder()
                .characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(partialRefreshed).build();
        var summaries = List.of(
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(1).timePoint("2002年正月初八")
                        .consistencyFacts(List.of(new cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ConsistencyFact(
                                "NUMBER", "主角年龄", "4岁", "陆瑾瑜", "四岁"))).build(),
                cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.builder().chapterNo(45).timePoint("2008年九月初三")
                        .consistencyFacts(List.of(new cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ConsistencyFact(
                                "NUMBER", "主角年龄", "10岁", "陆瑾瑜", "十岁"))).build());

        var assembly = new CharacterContextAssembler().assembleCompactForWriter(
                story, List.of("陆远山", "周秀兰", "陆瑾瑜", "沈清欢"), 46, summaries);

        assertTrue(assembly.text().contains("10岁少年清晰口吻"), "已刷新的卡应展示新表达边界");
        assertTrue(assembly.text().contains("作者确认的沉稳厂工口吻"), "作者确认卡永不被抑制");
        assertTrue(assembly.text().contains("锁定的精明母亲口吻"), "锁定卡永不被抑制");
        assertFalse(assembly.text().contains("4岁孩童零散口吻"), "未刷新的过期自动卡应抑制其 expressionBoundary");
        assertTrue(assembly.text().contains("弄堂玩伴"), "过期自动卡的诉求等非边界字段不得被屏蔽");
        assertTrue(assembly.text().contains("不欺弱小"), "过期自动卡的底线等非边界字段不得被屏蔽");
        assertEquals(List.of("STALE_EXPRESSION_BOUNDARY_SUPPRESSED:" + CharacterDecisionProfileService.characterId("沈清欢")),
                assembly.diagnostics());
    }
}
