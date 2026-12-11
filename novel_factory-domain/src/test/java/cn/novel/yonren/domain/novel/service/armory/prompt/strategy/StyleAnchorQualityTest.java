package cn.novel.yonren.domain.novel.service.armory.prompt.strategy;

import cn.novel.yonren.domain.novel.service.armory.prompt.PromptRuleFileLoader;
import cn.novel.yonren.types.enums.GenreType;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 全部 17 份风格锚点的结构质检：确保无动作先行连发模板、无电报体碎段、无错别字或缺标点。
 */
class StyleAnchorQualityTest {

    private static final List<GenreType> ANCHOR_GENRES = List.of(
            GenreType.FANTASY, GenreType.MAGIC, GenreType.ABILITY, GenreType.SUSPENSE,
            GenreType.ROMANCE, GenreType.APOCALYPSE, GenreType.INFINITE_FLOW, GenreType.GAMING,
            GenreType.WUXIA, GenreType.HISTORY, GenreType.SPORTS, GenreType.SCHOOL,
            GenreType.PERFORMING_ARTS, GenreType.WORKPLACE, GenreType.ADVENTURE,
            GenreType.URBAN, GenreType.DEFAULT
    );

    private static final Pattern ACTION_BEFORE_DIALOGUE = Pattern.compile("^[^“「\"]{4,45}[：:，,]\\s*[“「]");

    @Test
    void allBundledStyleAnchorsMeetQualityAndDeTemplatingStandards() {
        PromptRuleFileLoader loader = new PromptRuleFileLoader();
        for (GenreType genre : ANCHOR_GENRES) {
            String path = "styles/anchors/" + genre.getCode() + ".md";
            String content = loader.load(path);
            assertNotNull(content, path + " 必须存在");
            String trimmed = content.strip();
            assertTrue(trimmed.length() >= 240 && trimmed.length() <= 400,
                    path + " 长度应控制在 240~400 字（避免喧宾夺主或退化成短剧电报），实际=" + trimmed.length());
            assertFalse(trimmed.contains("让你门"), path + " 不得含错别字");
            assertFalse(trimmed.contains("变的"), path + " 不得含错别字");

            List<String> paras = trimmed.lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
            assertTrue(paras.size() >= 4, path + " 应包含多轮对话或完整场景流转");
            long actionDialogueCount = paras.stream()
                    .filter(p -> ACTION_BEFORE_DIALOGUE.matcher(p).find())
                    .count();
            assertTrue(actionDialogueCount <= 1,
                    path + " 动作先行→冒号→台词最多 1 处，防止感染写手，实际=" + actionDialogueCount);
            long dialogueParas = paras.stream().filter(p -> p.contains("“")).count();
            assertTrue(dialogueParas >= 3, path + " 应包含至少 3 段自然对白");
            for (String p : paras) {
                char last = p.charAt(p.length() - 1);
                assertTrue("。！？…”」".indexOf(last) >= 0, path + " 段落结尾标点缺失：" + p);
            }
        }
    }
}
