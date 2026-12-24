package cn.novel.yonren.domain.novel.service.armory.prompt.strategy;

import cn.novel.yonren.domain.novel.service.armory.prompt.PromptRuleFileLoader;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptRule;
import cn.novel.yonren.types.enums.PromptScene;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 去 AI 味规则的**注入范围**测试。
 *
 * 此前的空白：{@code supports()} 恒真，7637 字符的正文文风判据进了所有 6 个场景（含两份蓝图），
 * 却没有任何测试断言"哪些场景该拿到哪些小节"。本次收窄正是因为缺少这层断言而长期未被发现。
 */
class AntiAiToneStrategyTest {

    private final AntiAiToneStrategy strategy = new AntiAiToneStrategy(new PromptRuleFileLoader());

    private static PromptContext ctx() {
        return PromptContext.builder().build();
    }

    private String contentOf(PromptScene scene) {
        List<PromptRule> rules = strategy.load(scene, ctx());
        assertEquals(1, rules.size(), scene + " 应注入一条规则");
        return rules.get(0).getContent();
    }

    @Test
    @DisplayName("章节计划不注入正文文风规则：结构化规划 JSON 由 plan-targets 引导，不注入去 AI 味文风条文")
    void planSceneExcludesProseAntiAiRules() {
        assertFalse(strategy.supports(PromptScene.CHAPTER_PLAN, ctx()));
        assertTrue(strategy.load(PromptScene.CHAPTER_PLAN, ctx()).isEmpty());
    }

    @Test
    @DisplayName("蓝图场景不注入：结构化 JSON 输出，正文文风规则无适用面")
    void blueprintScenesAreExcluded() {
        for (PromptScene scene : List.of(PromptScene.STAGE_BLUEPRINT, PromptScene.VOLUME_BLUEPRINT)) {
            assertFalse(strategy.supports(scene, ctx()), scene + " 不应注入");
            assertTrue(strategy.load(scene, ctx()).isEmpty());
        }
    }

    @Test
    @DisplayName("注入位置为 SYSTEM，规则名按正文/审校清晰区分")
    void injectsAsSystemRule() {
        PromptRule contentRule = strategy.load(PromptScene.CHAPTER_CONTENT, ctx()).get(0);
        PromptRule auditRule = strategy.load(PromptScene.CHAPTER_AUDIT, ctx()).get(0);

        assertEquals("writer-prose-guide", contentRule.getName());
        assertEquals("anti-ai-tone", auditRule.getName());
        assertEquals(PromptRule.InjectPosition.SYSTEM, contentRule.getInjectPosition());
        assertNotNull(contentRule.getContent());
    }

    @Test
    @DisplayName("loadSections 抽节：命中多节、不夹带文件引言、未命中返回 null")
    void loadSectionsExtractsOnlyMatchingBlocks() {
        PromptRuleFileLoader loader = new PromptRuleFileLoader();

        String one = loader.loadSections("rules/anti-ai-tone.md", "## 一、");
        assertTrue(one != null);
        assertTrue(one.startsWith("## 一、"));
        assertFalse(one.contains("# 去 AI 味判据"), "不应带上文件一级标题与引言（引言交叉引用别节）");

        String two = loader.loadSections("rules/anti-ai-tone.md", "## 一、", "## 四、");
        assertTrue(two != null);
        assertTrue(two.contains("## 一、"));
        assertTrue(two.contains("## 四、"));
        assertTrue(two.indexOf("## 一、") < two.indexOf("## 四、"), "按传入顺序输出");

        assertEquals(null, loader.loadSections("rules/anti-ai-tone.md", "## 不存在的节"));
        assertEquals(null, loader.loadSections("rules/not-exist.md", "## 一、"));
        assertEquals(null, loader.loadSections("rules/anti-ai-tone.md"));
    }

    @Test
    @DisplayName("DIRECT 使用无示范台词和固定动作的行文指引")
    void directWriterModeLoadsWriterProseGuide() {
        PromptContext direct = PromptContext.builder().directWriterMode(true).build();
        List<PromptRule> rules = strategy.load(PromptScene.CHAPTER_CONTENT, direct);

        assertEquals(1, rules.size());
        String content = rules.get(0).getContent();
        assertTrue(content.contains("人物此时的认知边界"));
        assertTrue(content.contains("内心活动"));
        assertFalse(content.contains("“"));
        assertFalse(content.contains("话赶话"));
    }
}
