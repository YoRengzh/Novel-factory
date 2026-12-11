package cn.novel.yonren.domain.novel.service.armory.prompt.reference;

import cn.novel.yonren.domain.novel.model.valobj.prompt.ReferenceIndexEntry;

import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.config.ReferenceSelectorProperties;
import cn.novel.yonren.domain.novel.service.armory.FeatureToggles;
import cn.novel.yonren.domain.novel.service.armory.prompt.PromptRuleFileLoader;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptRule;
import cn.novel.yonren.types.enums.PromptScene;
import cn.novel.yonren.types.enums.ResponseCode;
import cn.novel.yonren.types.exception.AppException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Component
@RequiredArgsConstructor
public class DynamicReferenceService {

    private final ReferenceIndexLoader referenceIndexLoader;
    private final LlmReferenceSelector llmReferenceSelector;
    private final VectorReferenceRetriever vectorReferenceRetriever;
    private final PromptRuleFileLoader fileLoader;
    private final ReferenceSelectorProperties selectorProperties;
    private final cn.novel.yonren.domain.novel.service.armory.LlmRuntimeConfig llmRuntimeConfig;
    /** 功能开关（可选）：资料分组开关关闭时整组不参与选择。为 null 时按全开处理（单测直接 new） */
    private final cn.novel.yonren.domain.novel.service.armory.FeatureToggles toggles;
    /** 用途资格：候选进入选择器前过滤，未登记来源默认拒绝。 */
    private final ReferenceUsagePolicy usagePolicy;

    /**
     * 块级检索器（可选注入）：为 null 时保持文件级行为，单测可直接构造。
     * 块模式只在配置开启时启用，关闭后不触碰向量索引。
     */
    private final ReferenceBlockRetriever blockRetriever;

    /** 选择结果缓存：LRU + 容量封顶，完整正文/启停版本参与 key。 */
    private final Map<String, List<PromptRule>> selectionCache = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, List<PromptRule>> eldest) {
                    return size() > selectorProperties.getCacheMaxEntries();
                }
            });

    /**
     * 为当前场景挑选动态参考资料并包装为规则
     *
     * @param module 请求级模型配置（选择器复用同一 api/模型，仅覆盖小参数）
     */
    public List<PromptRule> selectAsRules(StoryVO.Module module, PromptScene scene, PromptContext ctx) {
        var config = selectorProperties;
        if (!config.isEnabled()) {
            return List.of();
        }

        List<ReferenceIndexEntry> index = filterEnabled(referenceIndexLoader.getIndex());
        if (index.isEmpty()) {
            invalidate();
            return List.of();
        }
        // 按场景裁剪索引：58 份平铺时选择器要在长表里挑 3 份，选准率随条目数下降；
        // 先筛到该场景实际可用的分组，选择范围更聚焦（向量模式不受影响，它走语义召回）
        boolean blockMode = blockRetriever != null && isBlockMode(config, scene);
        List<ReferenceIndexEntry> sceneIndex = filterByScene(index, scene);
        if (!blockMode) {
            sceneIndex = filterByUsage(sceneIndex, scene, ctx);
        }
        if (sceneIndex.isEmpty()) {
            return List.of();
        }
        String cacheKey = buildCacheKey(module, scene, ctx, sceneIndex) + "|" + blockMode;
        ReferenceBlockRetriever.Prepared prepared = null;
        VectorReferenceRetriever.Prepared legacyPrepared = null;
        if (blockMode) {
            try {
                prepared = blockRetriever.prepare(module);
                cacheKey += "|" + prepared.versionKey();
            } catch (Exception e) {
                throw new AppException(ResponseCode.UN_ERROR.getCode(),
                        "动态资料块准备失败，不降级文件级路径，作业终止：" + e.getMessage(), e);
            }
        } else if (isVectorMode(config)) {
            try {
                legacyPrepared = vectorReferenceRetriever.prepare(module);
                cacheKey += "|" + legacyPrepared.versionKey();
            } catch (Exception e) {
                throw new AppException(ResponseCode.UN_ERROR.getCode(),
                        "动态资料向量准备失败，不降级 LLM 选择，作业终止：" + e.getMessage(), e);
            }
        }
        if (config.isCacheEnabled()) {
            List<PromptRule> cached = selectionCache.get(cacheKey);
            if (cached != null) {
                log.info("动态资料命中缓存，key: {}, 规则数: {}", cacheKey, cached.size());
                return cached;
            }
        }

        if (blockMode) {
            List<PromptRule> blocks = selectBlocks(prepared, scene, ctx, sceneIndex);
            if (config.isCacheEnabled()) {
                selectionCache.put(cacheKey, blocks);
            }
            return blocks;
        }

        List<String> selected;
        if (isVectorMode(config)) {
            // 快速失败：向量链路任何失败（欠费/鉴权/向量库/网络）都终止作业，不降级 LLM 选择——
            // llm 选择质量明显差于向量检索，静默降级会让作业在低质量注入下跑完
            try {
                // 只让通过场景/用途/章节任务资格的来源参与 topK 竞争，避免过滤后名额空耗。
                selected = vectorReferenceRetriever.retrieve(legacyPrepared, scene, ctx,
                        sceneIndex.stream().map(ReferenceIndexEntry::getFileName)
                                .collect(Collectors.toUnmodifiableSet()));
            } catch (Exception e) {
                throw new AppException(ResponseCode.UN_ERROR.getCode(),
                        "动态资料向量检索失败，不降级 LLM 选择，作业终止：" + e.getMessage(), e);
            }
        } else {
            selected = llmReferenceSelector.select(module, scene, ctx, sceneIndex);
        }
        // 正文与单章规划场景收紧预算：避免 12k 整篇通用教程挤占核心局面与前后文记忆
        int recallChars = sceneRecallChars(config, scene);
        Set<String> eligibleFiles = sceneIndex.stream().map(ReferenceIndexEntry::getFileName)
                .collect(Collectors.toUnmodifiableSet());
        List<PromptRule> rules = loadRules(selected, config.getMaxSelected(), recallChars, scene, ctx, eligibleFiles);

        if (config.isCacheEnabled()) {
            selectionCache.put(cacheKey, rules);
        }
        log.info("动态资料装配完成，key: {}, 模式: {}, 选中 {} 份，注入 {} 条规则",
                cacheKey, llmRuntimeConfig.effectiveReferenceMode(config.getMode()), selected.size(), rules.size());
        return rules;
    }

    /** 管理变更后可显式清选择缓存；不触发选择、embedding 或向量写入。 */
    public void invalidate() {
        selectionCache.clear();
    }

    private boolean sourceEnabled(String fileName) {
        ReferenceSourcePolicy policy = referenceIndexLoader.sourcePolicy();
        return fileName != null && (policy == null || policy.isEnabled(fileName));
    }

    private List<ReferenceIndexEntry> filterEnabled(List<ReferenceIndexEntry> index) {
        if (index == null || index.isEmpty()) {
            return List.of();
        }
        return index.stream().filter(entry -> entry != null && sourceEnabled(entry.getFileName())).toList();
    }

    /**
     * 按场景裁剪索引：只保留该场景用得上的资料分组。
     *
     * 收益：ref-select 的索引表从 58 行降到十几二十行，模型选择更聚焦。
     * 代价：跨组资料（如技法组的 de-ai-principles 对计划场景也有用）不会出现在该场景——
     * 因此 {@link ReferenceGroup#groupsFor} 每个场景都配了不止一组，且未列出的场景给全量。
     *
     * 三组开关（FeatureToggles 的 referenceGroup*）关闭时该组整体不参与选择，
     * 用于"省 token / 降耗时"——关掉题材组后设定阶段只靠模型自身常识。
     */
    private List<ReferenceIndexEntry> filterByScene(List<ReferenceIndexEntry> index, PromptScene scene) {
        if (index == null || index.isEmpty()) {
            return index;
        }
        java.util.Set<String> allowed = new java.util.HashSet<>(ReferenceGroup.groupsFor(scene));
        // 运行时开关：关掉的组整体剔除（开关未注入时按全开处理，保持旧行为）
        if (toggles != null) {
            if (!toggles.effective(FeatureToggles.REFERENCE_GROUP_TECHNIQUE)) {
                allowed.remove(ReferenceGroup.TECHNIQUE);
            }
            if (!toggles.effective(FeatureToggles.REFERENCE_GROUP_STRUCTURE)) {
                allowed.remove(ReferenceGroup.STRUCTURE);
            }
            if (!toggles.effective(FeatureToggles.REFERENCE_GROUP_GENRE)) {
                allowed.remove(ReferenceGroup.GENRE);
            }
        }
        if (allowed.isEmpty()) {
            // 三组全关：不注入任何资料（用户明确要求省 token）
            return List.of();
        }
        List<ReferenceIndexEntry> filtered = index.stream()
                .filter(e -> e.getGroup() == null || allowed.contains(e.getGroup()))
                .toList();
        // 裁剪后为空（分组配置与文件名不匹配）时回退全量：宁可多给，不可静默断供
        return filtered.isEmpty() ? index : filtered;
    }

    /** 块模式只在配置显式开启且存在块检索器时启用；关闭即保持原文件级路径。 */
    private boolean isBlockMode(ReferenceSelectorProperties config, PromptScene scene) {
        ReferenceSelectorProperties.ContentBlocks blocks = config.blocksFor(scene);
        return blocks != null && blocks.isEnabled() && isVectorMode(config);
    }

    /**
     * 块级选择：本地快照上先按用途资格筛出允许的原子，再把白名单交给服务端过滤，
     * 确保不合格候选不会先占满 topK。失败快速终止，不静默降级到文件级。
     */
    private List<PromptRule> selectBlocks(ReferenceBlockRetriever.Prepared prepared, PromptScene scene, PromptContext ctx,
                                          List<ReferenceIndexEntry> sceneIndex) {
        ReferenceSelectorProperties.ContentBlocks blocks = selectorProperties.blocksFor(scene);
        try {
            Set<String> usageAllowedAtoms = prepared.snapshot().atoms().stream()
                    .filter(atom -> sourceEnabled(atom.docId())
                            && usagePolicy.allowsSection(atom.docId(), atom.headingPath(), scene, ctx))
                    .map(ReferenceAtom::atomId).collect(Collectors.toUnmodifiableSet());
            Set<String> usageDocs = prepared.snapshot().atoms().stream()
                    .filter(atom -> usageAllowedAtoms.contains(atom.atomId()))
                    .map(ReferenceAtom::docId).collect(Collectors.toUnmodifiableSet());
            Set<String> allowed = sceneIndex.stream().map(ReferenceIndexEntry::getFileName)
                    .filter(usageDocs::contains).collect(Collectors.toUnmodifiableSet());
            Set<String> eligible = prepared.snapshot().atoms().stream()
                    .filter(atom -> allowed.contains(atom.docId()) && usageAllowedAtoms.contains(atom.atomId()))
                    .map(ReferenceAtom::atomId).collect(Collectors.toUnmodifiableSet());
            if (eligible.isEmpty()) {
                log.warn("资料块检索跳过：场景 {} 没有合格原子", scene);
                return List.of();
            }
            int maxDocs = blocks.getMaxDocs() == null ? selectorProperties.getMaxSelected()
                    : Math.min(blocks.getMaxDocs(), selectorProperties.getMaxSelected());
            int sceneBudget = sceneRecallChars(selectorProperties, scene);
            int maxChars = Math.min(blocks.getMaxChars(), sceneBudget);
            int perDocMaxChars = Math.min(blocks.getPerDocMaxChars(), maxChars);
            double minScore = blocks.getMinScore() == null ? selectorProperties.getMinScore() : blocks.getMinScore();
            String query = ReferenceQueryBuilder.build(scene, ctx);
            ReferenceBlockRetriever.Retrieval retrieval = blockRetriever.retrieve(prepared, query, allowed,
                    eligible, Math.max(1, blocks.getCandidateTopK()), minScore);
            ReferenceBlockPackager.Result packed = ReferenceBlockPackager.pack(retrieval.hits(), retrieval.snapshot(),
                    allowed, eligible, Math.max(0, maxDocs), Math.max(0, blocks.getMaxBlocks()),
                    Math.max(0, maxChars), Math.max(0, perDocMaxChars));
            log.info("资料块装配完成，场景: {}，命中 {} 块，注入 {} 块，{} 字符，跳过 {}",
                    scene, retrieval.hits().size(), packed.blockCount(), packed.usedChars(), packed.skipped().size());
            return packed.rules();
        } catch (Exception e) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(),
                    "动态资料块检索失败，不降级文件级路径，作业终止：" + e.getMessage(), e);
        }
    }

    private static int sceneRecallChars(ReferenceSelectorProperties config, PromptScene scene) {
        return switch (scene) {
            case CHAPTER_CONTENT -> Math.min(config.getMaxRecallChars(), config.getContentSceneRecallChars());
            case CHAPTER_PLAN -> Math.min(config.getMaxRecallChars(), config.getPlanSceneRecallChars());
            default -> config.getMaxRecallChars();
        };
    }

    /** 用途资格裁剪：未登记或与本场景/目标字段不匹配的来源不进入候选。 */
    private List<ReferenceIndexEntry> filterByUsage(List<ReferenceIndexEntry> index, PromptScene scene, PromptContext ctx) {
        if (index == null || index.isEmpty()) {
            return index;
        }
        return index.stream()
                .filter(entry -> entry.getFileName() != null
                        && usagePolicy.canSelectDocument(entry.getFileName(), scene, ctx))
                .toList();
    }

    private boolean isVectorMode(ReferenceSelectorProperties config) {        // 模式裁决：运行时覆盖（设置页「资料检索方式」开关）优先，未设置回退 yml 静态值。
        // 只在这里判一次——检索/缓存键两处都经此方法与 effectiveMode()，改模式不散落
        String mode = llmRuntimeConfig.effectiveReferenceMode(config.getMode());
        return "vector".equalsIgnoreCase(mode);
    }

    /**
     * 缓存键包含参与选材的章号、剧情要点、生效 REFERENCE_SELECT 模型与索引摘要，避免复用不同剧情或不同模型的资料。
     */
    private String buildCacheKey(StoryVO.Module module, PromptScene scene, PromptContext ctx, List<ReferenceIndexEntry> index) {
        StoryVO.Module apiModule = module;
        if (module != null && llmRuntimeConfig != null) {
            StoryVO.Module overlaid = llmRuntimeConfig.applyApi(module);
            if (overlaid != null) {
                apiModule = overlaid;
            }
        }
        String baseUrl = apiModule != null && apiModule.getAiApi() != null ? apiModule.getAiApi().getBaseUrl() : null;
        StoryVO.Module.ChatModel staticSelector = module != null && module.getSceneModels() != null
                ? module.getSceneModels().get(cn.novel.yonren.types.enums.ModelScene.REFERENCE_SELECT.getConfigKey())
                : null;
        StoryVO.Module.ChatModel fallbackModel = staticSelector != null
                ? staticSelector : (module == null ? null : module.getChatModel());
        StoryVO.Module.ChatModel effectiveSelector = fallbackModel;
        if (llmRuntimeConfig != null) {
            StoryVO.Module.ChatModel overlaidModel = llmRuntimeConfig.applyModel(
                    cn.novel.yonren.types.enums.ModelScene.REFERENCE_SELECT, fallbackModel);
            if (overlaidModel != null) {
                effectiveSelector = overlaidModel;
            }
        }
        String selectorBaseUrl = effectiveSelector != null && org.apache.commons.lang3.StringUtils.isNotBlank(effectiveSelector.getBaseUrl())
                ? effectiveSelector.getBaseUrl() : baseUrl;
        String model = effectiveSelector != null ? effectiveSelector.getModel() : null;
        String briefDigest = shortDigest(ctx.getChapterBrief());
        String indexDigest = index == null ? "[]" : shortDigest(index.stream()
                .map(ReferenceIndexEntry::getFileName)
                .filter(java.util.Objects::nonNull)
                .sorted()
                .collect(Collectors.joining("\n")));
        return scene + "|" + ctx.getTheme() + "|" + ctx.getStyle() + "|"
                + (ctx.getChapterType() == null ? "-" : ctx.getChapterType().getCode()) + "|"
                + ctx.getChapterNo() + "|" + ctx.getTotalChapters() + "|" + briefDigest + "|"
                + String.valueOf(selectorBaseUrl) + "|" + String.valueOf(model) + "|"
                + llmRuntimeConfig.effectiveReferenceMode(selectorProperties.getMode()) + "|"
                + usagePolicy.version() + "|" + ctx.getTargetFields() + "|"
                + referenceIndexLoader.corpusVersion() + "|" + indexDigest;
    }

    private static String shortDigest(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        try {
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", hash[i]));
            }
            return text.length() + ":" + sb;
        } catch (java.security.NoSuchAlgorithmException e) {
            return text.length() + ":" + text.hashCode();
        }
    }

    private List<PromptRule> loadRules(List<String> fileNames, int maxSelected, int maxRecallChars, PromptScene scene,
                                       PromptContext ctx, Set<String> eligibleFiles) {
        if (fileNames == null || fileNames.isEmpty() || eligibleFiles.isEmpty()) {
            return List.of();
        }
        List<PromptRule> rules = new ArrayList<>();
        int remainingChars = Math.max(0, maxRecallChars);
        for (String fileName : fileNames) {
            if (rules.size() >= maxSelected || remainingChars <= 0) {
                break;
            }
            // 选择器或向量检索可能返回未登记来源；落盘前再核一次资格，避免绕过候选过滤。
            if (!eligibleFiles.contains(fileName) || !sourceEnabled(fileName)) {
                continue;
            }
            String content = usagePolicy.documentContent(fileName, fileLoader.load("references/" + fileName + ".md"), scene, ctx);
            if (content.isBlank()) {
                continue;
            }
            String bounded = boundContent(content, remainingChars);
            if (bounded.isBlank()) {
                break;
            }
            rules.add(new PromptRule("ref-" + fileName, bounded, PromptRule.InjectPosition.USER_TAIL));
            remainingChars -= bounded.length();
        }
        return List.copyOf(rules);
    }

    /** 尽量在段落边界截断，且明确告知模型资料是不完整摘录。 */
    private String boundContent(String content, int budget) {
        String normalized = content == null ? "" : content.trim();
        if (normalized.length() <= budget) {
            return normalized;
        }
        if (budget <= 32) {
            return normalized.substring(0, budget);
        }
        int cut = normalized.lastIndexOf("\n\n", budget - 16);
        if (cut < budget / 2) {
            cut = normalized.lastIndexOf('\n', budget - 16);
        }
        if (cut < budget / 2) {
            cut = budget - 16;
        }
        return normalized.substring(0, cut).trim() + "\n[资料已按上下文预算截断]";
    }

}
