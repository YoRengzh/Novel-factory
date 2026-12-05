package cn.novel.yonren.domain.novel.service.armory.prompt.reference;

import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.types.enums.PromptScene;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 本地资格测试：不调用 LLM、向量库、索引预热或生产服务。 */
class ReferenceUsagePolicyTest {

    private final ReferenceUsagePolicy policy = new ReferenceUsagePolicy();
    private final PromptContext fantasy = PromptContext.builder().theme("玄幻修仙").build();

    @Test
    void breakthroughExemplarRequiresMatchingChapterTask() {
        PromptContext extraction = PromptContext.builder().theme("玄幻修仙")
                .chapterBrief("苏尘用道瞳辨出残株年份，去丹房换药。").build();
        PromptContext breakthrough = PromptContext.builder().theme("玄幻修仙")
                .chapterBrief("苏尘在旧关隘前尝试破境，行功冲关。").build();
        assertFalse(policy.allowsDocument("exemplar-breakthrough", PromptScene.CHAPTER_CONTENT, extraction));
        assertTrue(policy.allowsDocument("exemplar-breakthrough", PromptScene.CHAPTER_CONTENT, breakthrough));
        assertFalse(policy.allowsDocument("exemplar-breakthrough", PromptScene.CHAPTER_CONTENT,
                PromptContext.builder().theme("玄幻修仙").build()), "未知章节任务不得强行注入专用范例");
        PromptContext battle = PromptContext.builder().theme("玄幻修仙")
                .chapterBrief("沈砚在湿木擂台上与剑客交手。").build();
        assertTrue(policy.allowsDocument("exemplar-battle", PromptScene.CHAPTER_CONTENT, battle),
                "战斗范例仅在战斗章可用");
        assertFalse(policy.allowsDocument("exemplar-battle", PromptScene.CHAPTER_CONTENT, extraction),
                "非战斗章不得注入战斗范例");
        PromptContext deferred = PromptContext.builder().theme("玄幻修仙")
                .chapterBrief("本章暂不破境，先整理药园账目。").build();
        assertFalse(policy.allowsDocument("exemplar-breakthrough", PromptScene.CHAPTER_CONTENT, deferred),
                "否定任务不得命中突破范例");
    }

    @ParameterizedTest
    @CsvSource({
            "玄幻修仙, 沈砚卡在修为瓶颈，试着绕开原来的关隘。, true",
            "玄幻修仙, 她从潮汐涨落中参悟功法，回书房重画脉络图。, true",
            "武侠, 主脉不通，他改走支脉再试一次。, true",
            "玄幻修仙, 主角受功法反噬，改约比试日期。, true",
            "玄幻修仙, 主角测试新生的力量，先稳固境界。, true",
            "现代言情, 她在晚餐时突破谈判僵局。, false",
            "都市, 主管让他参加销售进阶课。, false",
            "玄幻修仙, 本章暂不参悟功法，先去药房交账。, false",
            "玄幻修仙, 兄妹去领饭，顺路拿回一本功法册。, false"
    })
    void breakthroughExemplarCoversAdjacentCultivationTasks(String theme, String brief, boolean expected) {
        var context = PromptContext.builder().theme(theme).chapterBrief(brief).build();
        assertEquals(expected, policy.allowsDocument("exemplar-breakthrough", PromptScene.CHAPTER_CONTENT, context));
    }

    @Test
    void fantasyExemplarDoesNotFollowEveryChapterByDefault() {
        PromptContext resourceExchange = PromptContext.builder().theme("玄幻修仙")
                .chapterBrief("沈砚领取例钱，检查灵石并争取更换巡山灯材料。").build();

        assertFalse(policy.allowsFixed("references/genres/fantasy/exemplars.md", PromptScene.CHAPTER_CONTENT, fantasy));
        assertTrue(policy.allowsFixed("references/genres/fantasy/exemplars.md", PromptScene.CHAPTER_CONTENT, resourceExchange));
    }

    @Test
    void unknownAssetsAndNullSceneAreDenied() {
        assertFalse(policy.allowsDocument(null, PromptScene.SETTING_DRAFT, fantasy));
        assertFalse(policy.allowsDocument("unregistered-new-doc", PromptScene.CHAPTER_CONTENT, fantasy));
        assertFalse(policy.allowsDocument("worldbuilding", null, fantasy));
        assertFalse(policy.allowsSection(null, "导言", PromptScene.SETTING_DRAFT, fantasy));
        assertFalse(policy.allowsSection("worldbuilding", "", PromptScene.SETTING_DRAFT, fantasy));
        assertFalse(policy.allowsSection("unregistered-new-doc", "导言", PromptScene.SETTING_DRAFT, fantasy));
        assertFalse(policy.allowsFixed("references/genres/new/exemplars.md", PromptScene.CHAPTER_CONTENT, fantasy));
        assertFalse(policy.allowsFixed("assets/../styles/fantasy.md", PromptScene.CHAPTER_CONTENT, fantasy));
        assertFalse(policy.allowsRule("unknown-business-rule", PromptScene.CHAPTER_CONTENT, fantasy));
    }

    @Test
    void mixedDocumentIsNotWholeSafeButItsPrincipleSectionRemainsEligible() {
        assertFalse(policy.allowsDocument("outline-template", PromptScene.SETTING_DRAFT, fantasy));
        assertTrue(policy.allowsSection("outline-template", "第一步：先判断作品长度级别",
                PromptScene.SETTING_DRAFT, fantasy));
        assertFalse(policy.allowsSection("outline-template", "大纲的分层与字段口径",
                PromptScene.SETTING_DRAFT, fantasy));
        assertTrue(policy.allowsDocument("worldbuilding", PromptScene.SETTING_DRAFT, fantasy));
    }

    @Test
    void proseExamplesStayInExpressionScenesAndGenrePrinciplesRemainAvailable() {
        PromptContext breakthrough = PromptContext.builder().theme("玄幻修仙")
                .chapterBrief("主角尝试破境冲关。").build();
        PromptContext battle = PromptContext.builder().theme("玄幻修仙")
                .chapterBrief("双方在擂台上交手，斗法三回合。").build();
        for (String id : List.of("exemplar-battle", "exemplar-breakthrough")) {
            PromptContext expressionContext = "exemplar-breakthrough".equals(id) ? breakthrough : battle;
            assertFalse(policy.allowsDocument(id, PromptScene.SETTING_DRAFT, expressionContext));
            assertFalse(policy.allowsDocument(id, PromptScene.CHAPTER_PLAN, expressionContext));
            assertTrue(policy.allowsDocument(id, PromptScene.CHAPTER_CONTENT, expressionContext));
        }
        for (PromptScene scene : PromptScene.values()) {
            boolean expression = Set.of(PromptScene.CHAPTER_CONTENT, PromptScene.CHAPTER_REVISE,
                    PromptScene.CHAPTER_AUDIT).contains(scene);
            assertFalse(policy.allowsFixed("references/genres/fantasy/exemplars.md", scene, fantasy),
                    "缺少匹配的本章任务时，不注入物品细节范例");
            assertTrue(policy.allowsFixed("styles/fantasy.md", scene, fantasy));
        }
        assertFalse(policy.allowsFixed("references/genres/fantasy/arc-templates.md", PromptScene.SETTING_DRAFT, fantasy));
        assertTrue(policy.allowsFixed("references/genres/fantasy/arc-templates.md", PromptScene.VOLUME_BLUEPRINT, fantasy));
        assertTrue(policy.allowsFixed("assets/styles/fantasy.md", PromptScene.SETTING_DRAFT, fantasy));
        assertTrue(policy.allowsRule("genre-exemplar-fantasy", PromptScene.CHAPTER_CONTENT,
                PromptContext.builder().theme("玄幻修仙").chapterBrief("领取例钱并检查灵石").build()));
        assertFalse(policy.allowsRule("genre-exemplar-fantasy", PromptScene.SETTING_DRAFT, fantasy));
    }

    @Test
    void emotionBlocksFollowTheChapterEvenInAnotherGenre() throws IOException {
        String id = "exemplar-emotion";
        String path = "assets/references/" + id + ".md";
        String markdown = new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8);
        var scene = PromptScene.CHAPTER_CONTENT;
        var chapter = PromptContext.builder().theme("悬疑").chapterBrief("两人澄清误会，本章暂不表白。").build();
        var policyBlocks = new ReferenceAtomBuilder().build(id, "情感场面范例", "technique", markdown, new ReferenceChunker());
        assertEquals(List.of("导言", "范例一：误会揭穿（虐点三段式：铺垫→引爆→宣泄）"), policyBlocks.stream()
                .map(ReferenceAtom::headingPath).filter(title -> policy.allowsSection(id, title, scene, chapter)).toList());
        assertFalse(policy.allowsSection(id, "全文", scene, chapter));
        assertFalse(policy.allowsSection(id, "导言", scene, fantasy));
        assertFalse(policy.canSelectDocument(id, scene, fantasy));
        assertFalse(policy.canSelectDocument(id, PromptScene.CHAPTER_PLAN, chapter));
    }

    @Test
    void onlyCurrentSceneMentionsEnableAnExample() {
        var current = PromptContext.builder().theme("言情").chapterBrief("告白留到下一章，这一章她第一次主动邀约。").build();
        assertFalse(policy.canSelectDocument("exemplar-emotion", PromptScene.CHAPTER_CONTENT, current));
        assertTrue(policy.allowsRule("genre-exemplar-romance", PromptScene.CHAPTER_CONTENT, current));
        var deferred = PromptContext.builder().theme("悬疑").chapterBrief("两人下章再核对口供。").build();
        assertFalse(policy.allowsRule("genre-exemplar-suspense", PromptScene.CHAPTER_CONTENT, deferred));
        var mixed = PromptContext.builder().theme("言情").chapterBrief("两人终于冰释前嫌。").build();
        assertTrue(policy.canSelectDocument("exemplar-emotion", PromptScene.CHAPTER_CONTENT, mixed));
    }

    @Test
    void registeredExemplarHeadingsMatchTheShippedMarkdown() throws IOException {
        JSONObject root = JSON.parseObject(usageJson());
        var chunker = new ReferenceChunker();
        for (String group : List.of("documents", "fixed")) {
            JSONObject entries = root.getJSONObject(group);
            for (String key : entries.keySet()) {
                JSONObject headings = entries.getJSONObject(key).getJSONObject("chapterKeywordsByHeading");
                if (headings == null) {
                    continue;
                }
                String path = group.equals("fixed") ? key : "references/" + key + ".md";
                String markdown = new ClassPathResource("assets/" + path).getContentAsString(StandardCharsets.UTF_8);
                List<String> titles = chunker.sections(markdown).stream().map(ReferenceChunker.Section::title).toList();
                assertEquals(titles.size(), headings.size(), path);
                assertEquals(Set.copyOf(titles), headings.keySet(), path);
            }
        }
    }

    @Test
    void explicitGenreAndContextConditionsCannotBeBypassedByWrongOrMissingContext() {
        PromptContext romance = PromptContext.builder().theme("言情").build();
        assertFalse(policy.allowsFixed("styles/fantasy.md", PromptScene.SETTING_DRAFT, romance));
        assertFalse(policy.allowsFixed("styles/fantasy.md", PromptScene.SETTING_DRAFT, null));
        assertTrue(policy.allowsFixed("styles/romance.md", PromptScene.SETTING_DRAFT, romance));
        assertTrue(policy.allowsDocument("seed-atoms-fantasy", PromptScene.SETTING_DRAFT, fantasy));
        assertFalse(policy.allowsDocument("seed-atoms-fantasy", PromptScene.SETTING_DRAFT, romance));
        assertFalse(policy.allowsDocument("transmigration-transition", PromptScene.SETTING_DRAFT, fantasy));
        assertTrue(policy.allowsDocument("transmigration-transition", PromptScene.SETTING_DRAFT,
                PromptContext.builder().theme("玄幻穿越").build()));
    }

    @Test
    void toneRegenerationCannotRetrieveWorldOrVillainDesignButKeepsStyleGuidance() {
        var tone = PromptContext.builder().theme("玄幻").targetFields(List.of("tone")).build();
        assertFalse(policy.allowsDocument("worldbuilding", PromptScene.SETTING_DRAFT, tone));
        assertFalse(policy.allowsDocument("villain-design", PromptScene.SETTING_DRAFT, tone));
        assertTrue(policy.allowsFixed("styles/fantasy.md", PromptScene.SETTING_DRAFT, tone));
        var world = PromptContext.builder().theme("玄幻").targetFields(List.of("worldSetting")).build();
        assertTrue(policy.allowsDocument("worldbuilding", PromptScene.SETTING_DRAFT, world));
        assertFalse(policy.allowsFixed("styles/fantasy.md", PromptScene.SETTING_DRAFT, world));
    }

    @Test
    void usageVersionIsStableAndDependsOnRawRegistryRatherThanEmbedding() throws IOException {
        String json = usageJson();
        assertEquals(64, policy.version().length());
        assertEquals(policy.version(), new ReferenceUsagePolicy(json).version());
        assertNotEquals(policy.version(), new ReferenceUsagePolicy(json + "\n").version());
        JSONObject parsed = JSON.parseObject(json);
        parsed.getJSONObject("documents").getJSONObject("worldbuilding").put("targetFields", List.of("worldSetting"));
        assertNotEquals(policy.version(), new ReferenceUsagePolicy(parsed.toJSONString()).version());
    }

    @Test
    void allRootCatalogAndFixedResourcesAreExplicitlyRegisteredWithRequiredMetadata() throws IOException {
        JSONObject root = JSON.parseObject(usageJson());
        JSONObject docs = root.getJSONObject("documents");
        Set<String> files = new HashSet<>();
        for (Resource resource : new PathMatchingResourcePatternResolver()
                .getResources("classpath*:assets/references/*.md")) {
            String name = resource.getFilename();
            if (name != null && !name.startsWith("design-")) {
                files.add(name.substring(0, name.length() - 3));
            }
        }
        assertEquals(46, files.size());
        assertEquals(files, docs.keySet());
        for (String group : List.of("documents", "fixed")) {
            JSONObject entries = root.getJSONObject(group);
            for (String key : entries.keySet()) {
                JSONObject entry = entries.getJSONObject(key);
                assertNotNull(entry.getString("group"), key);
                assertFalse(entry.getJSONArray("scenes").isEmpty(), key);
                assertFalse(entry.getJSONArray("purposes").isEmpty(), key);
                assertFalse(entry.getJSONArray("types").isEmpty(), key);
            }
        }
        Set<String> fixedFiles = new HashSet<>();
        for (String pattern : List.of("classpath*:assets/styles/*.md", "classpath*:assets/references/genres/*/*.md")) {
            for (Resource resource : new PathMatchingResourcePatternResolver().getResources(pattern)) {
                String url = resource.getURL().toString();
                fixedFiles.add(url.substring(url.lastIndexOf("assets/") + 7));
            }
        }
        assertEquals(fixedFiles, root.getJSONObject("fixed").keySet());
    }

    @Test
    void malformedRegistryFailsClosedDuringConstruction() throws IOException {
        assertThrows(IllegalStateException.class, () -> new ReferenceUsagePolicy("{}"));
        assertThrows(IllegalStateException.class, () -> new ReferenceUsagePolicy(
                usageJson().replace("\"PRINCIPLE\"", "\"UNKNOWN_TYPE\"")));
        assertThrows(IllegalStateException.class, () -> new ReferenceUsagePolicy(
                usageJson().replace("\"group\": \"style\"", "\"group\": null")));
    }

    @Test
    void newExpressionAndStructureResourcesAreRegisteredForTheirScenes() {
        for (String id : List.of("emotion-display-dialogue", "human-texture-rhythm", "register-discipline")) {
            assertTrue(policy.allowsDocument(id, PromptScene.CHAPTER_CONTENT, fantasy), id);
            assertTrue(policy.allowsDocument(id, PromptScene.CHAPTER_REVISE, fantasy), id);
            assertFalse(policy.allowsDocument(id, PromptScene.SETTING_DRAFT, fantasy), id);
        }
        assertTrue(policy.allowsDocument("opening-hooks-goldfinger", PromptScene.CHAPTER_PLAN, fantasy));
        assertFalse(policy.allowsDocument("opening-hooks-goldfinger", PromptScene.SETTING_DRAFT, fantasy));
    }

    private static String usageJson() throws IOException {
        try (var stream = new ClassPathResource("assets/reference-usage-policy.json").getInputStream()) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void userUploadedReferencesAreEligibleAcrossDocumentAndBlockPaths(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir)
            throws IOException {
        java.nio.file.Path refDir = tempDir.resolve("references");
        java.nio.file.Files.createDirectories(refDir);
        java.nio.file.Files.writeString(refDir.resolve("custom-guide.md"), "# 自定义技巧\n内容正文", StandardCharsets.UTF_8);

        var loader = new cn.novel.yonren.domain.novel.service.armory.prompt.PromptRuleFileLoader();
        org.springframework.test.util.ReflectionTestUtils.setField(loader, "userAssetRoot", tempDir);
        ReferenceUsagePolicy userAware = new ReferenceUsagePolicy();
        org.springframework.test.util.ReflectionTestUtils.setField(userAware, "fileLoader", loader);

        assertTrue(userAware.allowsDocument("custom-guide", PromptScene.CHAPTER_PLAN, fantasy));
        assertTrue(userAware.canSelectDocument("custom-guide", PromptScene.CHAPTER_CONTENT, fantasy));
        assertTrue(userAware.allowsSection("custom-guide", "自定义技巧", PromptScene.CHAPTER_PLAN, fantasy));
        assertEquals("# 自定义技巧\n内容正文",
                userAware.documentContent("custom-guide", "# 自定义技巧\n内容正文", PromptScene.CHAPTER_PLAN, fantasy));
        assertFalse(userAware.allowsDocument("unregistered-new-doc", PromptScene.CHAPTER_CONTENT, fantasy),
                "磁盘不存在的未知文档仍必须拒绝");
    }
}
