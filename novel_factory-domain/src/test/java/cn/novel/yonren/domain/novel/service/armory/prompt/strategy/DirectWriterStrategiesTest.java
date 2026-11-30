package cn.novel.yonren.domain.novel.service.armory.prompt.strategy;

import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.domain.novel.service.armory.prompt.PromptRuleFileLoader;
import cn.novel.yonren.types.enums.ChapterType;
import cn.novel.yonren.types.enums.PromptScene;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class DirectWriterStrategiesTest {

    @Test
    void proseRulesApplyToDirectChapterContentSameAsLegacy() {
        PromptRuleFileLoader loader = mock(PromptRuleFileLoader.class);
        var antiPadding = new AntiPaddingStrategy(loader);
        var hook = new HookTechniqueStrategy(loader);
        var perspective = new PerspectiveDisciplineStrategy(loader);

        PromptContext legacy = PromptContext.builder().chapterType(ChapterType.CLIMAX).directWriterMode(false).build();
        PromptContext direct = PromptContext.builder().chapterType(ChapterType.CLIMAX).directWriterMode(true).build();

        assertTrue(antiPadding.supports(PromptScene.CHAPTER_CONTENT, legacy));
        assertTrue(hook.supports(PromptScene.CHAPTER_CONTENT, legacy));
        assertTrue(perspective.supports(PromptScene.CHAPTER_CONTENT, legacy));

        assertTrue(antiPadding.supports(PromptScene.CHAPTER_CONTENT, direct));
        assertTrue(hook.supports(PromptScene.CHAPTER_CONTENT, direct));
        assertTrue(perspective.supports(PromptScene.CHAPTER_CONTENT, direct));
    }
}
