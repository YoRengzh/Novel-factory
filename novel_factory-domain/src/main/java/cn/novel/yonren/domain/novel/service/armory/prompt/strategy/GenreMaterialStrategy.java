package cn.novel.yonren.domain.novel.service.armory.prompt.strategy;

import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptRule;
import cn.novel.yonren.domain.novel.service.armory.PromptRuleStrategy;
import cn.novel.yonren.domain.novel.service.armory.prompt.PromptRuleFileLoader;
import cn.novel.yonren.domain.novel.service.armory.prompt.reference.ReferenceUsagePolicy;
import cn.novel.yonren.types.enums.GenreType;
import cn.novel.yonren.types.enums.PromptScene;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/** 题材文风与参考资料按主类及本章任务装配。 */
@Component
@RequiredArgsConstructor
public class GenreMaterialStrategy implements PromptRuleStrategy {

    private static final List<MaterialEntry> MATERIALS = List.of(
            new MaterialEntry("genre-style-%s", "references/genres/%s/style-references.md", false),
            new MaterialEntry("genre-arc-%s", "references/genres/%s/arc-templates.md", true));

    static String exemplarPath(String code) {
        return "references/genres/" + code + "/exemplars.md";
    }

    private final PromptRuleFileLoader fileLoader;
    private final ReferenceUsagePolicy usagePolicy;

    @Override
    public boolean supports(PromptScene scene, PromptContext ctx) {
        return ctx != null && scene != PromptScene.STAGE_BLUEPRINT && scene != PromptScene.VOLUME_BLUEPRINT;
    }

    @Override
    public List<PromptRule> load(PromptScene scene, PromptContext ctx) {
        List<GenreType> genres = GenreType.matching(ctx.getTheme(), ctx.getStyle());
        if (PromptContext.isDirectWriter(scene, ctx)) {
            return loadDirectStyleAnchor(genres);
        }
        GenreType primary = genres.isEmpty() ? GenreType.DEFAULT : genres.get(0);
        List<PromptRule> rules = new ArrayList<>();
        PromptRule styleRule = loadStyle(scene, ctx, primary);
        if (styleRule != null) {
            rules.add(styleRule);
        }
        for (MaterialEntry entry : MATERIALS) {
            if (entry.planOnly() && scene != PromptScene.CHAPTER_PLAN) {
                continue;
            }
            String ruleName = entry.namePattern().formatted(primary.getCode());
            if (!usagePolicy.allowsRule(ruleName, scene, ctx)) {
                continue;
            }
            String content = fileLoader.load(entry.pathPattern().formatted(primary.getCode()));
            if (content != null && !content.isBlank()) {
                rules.add(new PromptRule(ruleName, content, PromptRule.InjectPosition.USER_TAIL));
            }
        }

        // 只加载已登记的原有题材范例；没有范例资料的题材保持主文风，不注入通用桥段。
        for (GenreType genre : genres) {
            String path = exemplarPath(genre.getCode());
            if (!usagePolicy.allowsFixed(path, scene, ctx)) {
                continue;
            }
            String content = usagePolicy.fixedContent(path, fileLoader.load(path), scene, ctx);
            if (scene == PromptScene.CHAPTER_CONTENT || scene == PromptScene.CHAPTER_REVISE) {
                content = stripTeachingCommentary(content);
            }
            if (!content.isBlank()) {
                rules.add(new PromptRule("genre-exemplar-" + genre.getCode(), content, PromptRule.InjectPosition.USER_TAIL));
                break;
            }
        }
        return rules;
    }

    /** DIRECT 正文只使用一份短语感参考，不回退到长文风或题材范例。 */
    private List<PromptRule> loadDirectStyleAnchor(List<GenreType> genres) {
        List<GenreType> candidates = new ArrayList<>(genres);
        candidates.add(GenreType.DEFAULT);
        for (GenreType genre : candidates) {
            String code = genre.getCode();
            String anchor = fileLoader.load("styles/anchors/" + code + ".md");
            if (anchor != null && !anchor.isBlank()) {
                return List.of(new PromptRule("style-anchor-" + code, anchor, PromptRule.InjectPosition.USER_TAIL));
            }
        }
        return List.of();
    }

    private PromptRule loadStyle(PromptScene scene, PromptContext ctx, GenreType primary) {
        String ruleName = "style-" + primary.getCode();
        if (!usagePolicy.allowsRule(ruleName, scene, ctx)) {
            return null;
        }
        String content = fileLoader.load("styles/" + primary.getCode() + ".md");
        if (content == null && primary != GenreType.DEFAULT) {
            content = fileLoader.load("styles/default.md");
        }
        return content == null || content.isBlank()
                ? null : new PromptRule(ruleName, content, PromptRule.InjectPosition.USER_TAIL);
    }

    /** 保留已选中的正文小节，有标签的长范例与无标签的短篇使用同一路径。 */
    static String stripTeachingCommentary(String content) {
        if (content == null || content.isBlank()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        boolean skipping = content.lines().anyMatch(line -> line.stripLeading().startsWith("## "));
        for (String line : content.lines().toList()) {
            String trimmed = line.trim();
            if (trimmed.startsWith("## ")) {
                skipping = false;
            }
            if (trimmed.startsWith("【思维链拆解】") || trimmed.startsWith("（要点：")) {
                skipping = true;
            }
            if (!skipping && !trimmed.startsWith("【场景指令】") && !trimmed.equals("【正文片段】")) {
                out.append(line).append("\n");
            }
        }
        return out.toString().trim();
    }

    private record MaterialEntry(String namePattern, String pathPattern, boolean planOnly) { }
}
