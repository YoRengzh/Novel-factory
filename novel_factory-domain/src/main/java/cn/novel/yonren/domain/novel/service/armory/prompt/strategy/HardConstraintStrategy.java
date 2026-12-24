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
public class HardConstraintStrategy implements PromptRuleStrategy, CriticalPromptRule {

    @Override
    public String assetDescription() {
        return "rules/plan-targets.md（计划）与 rules/hard-constraints.md（正文/修订）";
    }

    /** 放 rules/ 目录避开 references 索引扫描，防止与动态资料选择重复注入 */
    private static final String FILE = "rules/hard-constraints.md";

    private static final String PLAN_TARGETS_FILE = "rules/plan-targets.md";

    private final PromptRuleFileLoader fileLoader;

    @Override
    public boolean supports(PromptScene scene, PromptContext ctx) {
        if (PromptContext.isDirectWriter(scene, ctx)) {
            return false;
        }
        // 小幕整幕构想与整幕正文自带短任务说明，不再注入逐章 plan-targets / 旧硬约束模板
        if (ctx != null && ctx.isMiniArcMode()) {
            return false;
        }
        // 计划只加载规划层专用指引（plan-targets）；正文（非 DIRECT）与修订加载硬约束
        return scene == PromptScene.CHAPTER_PLAN
                || scene == PromptScene.CHAPTER_CONTENT
                || scene == PromptScene.CHAPTER_REVISE;
    }

    @Override
    public List<PromptRule> load(PromptScene scene, PromptContext ctx) {
        List<PromptRule> rules = new java.util.ArrayList<>();
        if (scene == PromptScene.CHAPTER_PLAN) {
            String targets = fileLoader.load(PLAN_TARGETS_FILE);
            if (targets != null) {
                rules.add(new PromptRule("plan-targets", targets, PromptRule.InjectPosition.USER_TAIL));
            }
            return rules;
        }
        String content = fileLoader.load(FILE);
        if (content != null) {
            rules.add(new PromptRule("hard-constraints", content, PromptRule.InjectPosition.USER_TAIL));
        }
        return rules;
    }

}
