package cn.novel.yonren.domain.novel.service.armory.prompt.strategy;

import cn.novel.yonren.domain.novel.service.armory.PromptRuleStrategy;
import cn.novel.yonren.domain.novel.service.armory.prompt.CriticalPromptRule;
import cn.novel.yonren.domain.novel.service.armory.prompt.PromptRuleFileLoader;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptRule;
import cn.novel.yonren.types.enums.PromptScene;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@RequiredArgsConstructor
public class AntiAiToneStrategy implements PromptRuleStrategy, CriticalPromptRule {

    @Override
    public String assetDescription() {
        return "rules/writer-prose-guide.md（正文/修订）与 rules/anti-ai-tone.md（审校）";
    }

    private static final String FILE = "rules/anti-ai-tone.md";
    private static final String WRITER_FILE = "rules/writer-prose-guide.md";

    private final PromptRuleFileLoader fileLoader;

    @Override
    public boolean supports(PromptScene scene, PromptContext ctx) {
        return scene == PromptScene.CHAPTER_CONTENT || scene == PromptScene.CHAPTER_REVISE
                || scene == PromptScene.CHAPTER_AUDIT;
    }

    @Override
    public List<PromptRule> load(PromptScene scene, PromptContext ctx) {
        if (!supports(scene, ctx)) {
            return List.of();
        }
        String content = switch (scene) {
            case CHAPTER_CONTENT, CHAPTER_REVISE -> fileLoader.load(WRITER_FILE);
            case CHAPTER_AUDIT -> fileLoader.load(FILE);
            default -> null;
        };
        if (content == null) {
            return List.of();
        }
        String ruleName = (scene == PromptScene.CHAPTER_CONTENT || scene == PromptScene.CHAPTER_REVISE)
                ? "writer-prose-guide"
                : "anti-ai-tone";
        return List.of(new PromptRule(ruleName, content, PromptRule.InjectPosition.SYSTEM));
    }
}
