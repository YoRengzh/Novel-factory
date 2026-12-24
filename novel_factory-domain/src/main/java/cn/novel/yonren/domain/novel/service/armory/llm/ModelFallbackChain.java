package cn.novel.yonren.domain.novel.service.armory.llm;

import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.types.enums.ModelScene;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.List;


/**
 * 全局兜底模型链：主模型 → 全局兜底模型（最多 2 站）。
 *
 * 为什么只有一个兜底：兜底的前提是"原路走不通"——额度耗尽、
 * 模型下线这类失败常按供应商计量，同一供应商的另一个模型往往一起挂。所以兜底的价值
 * 全在"换一个供应商"，而不是在同一个供应商里多排几个模型名。此前按场景配 17 条链，
 * 实际填的几乎都是同样的值，维护成本远高于收益，已收敛为单个全局兜底。
 *
 * 兜底自带完整配置：base-url / api-key / max-tokens / temperature 都可独立指定，
 * 缺省时回落主模型的对应字段。这与此前"只换模型名"不同——那时兜底必然同供应商，
 * 现在允许跨族，所以地址密钥与输出上限必须能跟着变。
 */
public final class ModelFallbackChain {

    /** 降级链最大长度（含主模型）：防止配置意外写成多站导致一次失败烧掉整串调用的费用 */
    public static final int MAX_CHAIN_LENGTH = 2;

    private ModelFallbackChain() {
    }

    /**
     * 构建降级链。主模型为 null（无可用配置）时返回空表——调用方据此直接失败，不做无谓尝试。
     *
     * @param module   请求级模型配置（读 fallbackModel）
     * @param scene    本次调用的场景（必须独立的场景禁止添加全局兜底）
     * @param primary  该场景已解析出的主模型配置（已应用运行时覆盖）
     */
    public static List<StoryVO.Module.ChatModel> build(StoryVO.Module module, ModelScene scene,
                                                       StoryVO.Module.ChatModel primary) {
        List<StoryVO.Module.ChatModel> chain = new ArrayList<>();
        if (primary == null || StringUtils.isBlank(primary.getModel())) {
            return chain;
        }
        chain.add(primary);
        if (scene != null && scene.requiresDedicatedRoute()) {
            return chain;
        }
        StoryVO.Module.ChatModel fallback = fallbackOf(module);
        if (fallback == null || StringUtils.isBlank(fallback.getModel())) {
            return chain;
        }
        // 同名且同端点才跳过（同一模型重试只会再失败一次）；
        // 先合并继承字段再比端点：兜底未填地址/密钥/协议本就表示"沿用主模型"，
        // 不能把这些 null 当成不同端点
        StoryVO.Module.ChatModel merged = mergeWithPrimary(fallback, primary);
        if (fallback.getModel().trim().equals(StringUtils.trimToEmpty(primary.getModel()))
                && sameEndpoint(merged, primary)) {
            return chain;
        }
        if (chain.size() >= MAX_CHAIN_LENGTH) {
            return chain;
        }
        chain.add(merged);
        return chain;
    }

    /**
     * 同名兜底是否等于主模型的"同一站"：地址、协议或密钥任一不同即视为不同端点。
     * 空字段表示沿用 module 级 aiApi；两边都缺省即同端点（保持旧行为）。
     * 同一 URL 不同账号也有独立降级价值（例如额度/限流不同），不应被同名过滤。
     */
    private static boolean sameEndpoint(StoryVO.Module.ChatModel fallback,
                                        StoryVO.Module.ChatModel primary) {
        return StringUtils.equals(StringUtils.trimToEmpty(fallback.getBaseUrl()),
                        StringUtils.trimToEmpty(primary.getBaseUrl()))
                && StringUtils.equals(StringUtils.trimToEmpty(fallback.getProtocol()),
                        StringUtils.trimToEmpty(primary.getProtocol()))
                && StringUtils.equals(StringUtils.trimToEmpty(fallback.getApiKey()),
                        StringUtils.trimToEmpty(primary.getApiKey()));
    }

    /** 取全局兜底配置；模块或兜底未配置时返回 null */
    private static StoryVO.Module.ChatModel fallbackOf(StoryVO.Module module) {
        return module == null ? null : module.getFallbackModel();
    }

    /**
     * 兜底缺省字段回落主模型：只填了模型名的兜底配置，地址密钥沿用主模型
     * （同供应商场景仍可只写一个模型名）；显式填了的字段一律以兜底为准。
     *
     * max-tokens 必须可独立指定：异族模型的上限与主模型常不同，
     * 直接沿用会因超出供应商上限而 400。
     */
    static StoryVO.Module.ChatModel mergeWithPrimary(StoryVO.Module.ChatModel fallback,
                                                     StoryVO.Module.ChatModel primary) {
        StoryVO.Module.ChatModel merged = new StoryVO.Module.ChatModel();
        merged.setModel(fallback.getModel().trim());
        // 兜底输出上限不突破主场景天花板，防止 4096 摘要/规划降级后被 100k 兜底上限烧穿
        Long mergedMaxTokens;
        if (fallback.getMaxTokens() != null && primary.getMaxTokens() != null) {
            mergedMaxTokens = Math.min(fallback.getMaxTokens(), primary.getMaxTokens());
        } else {
            mergedMaxTokens = fallback.getMaxTokens() != null ? fallback.getMaxTokens() : primary.getMaxTokens();
        }
        merged.setMaxTokens(mergedMaxTokens);
        merged.setTemperature(fallback.getTemperature() != null
                ? fallback.getTemperature() : primary.getTemperature());
        // 主场景显式关闭思考时，兜底同步保持关闭，避免静默泄漏思考 token
        Boolean mergedThinking = Boolean.FALSE.equals(primary.getEnableThinking())
                ? Boolean.FALSE
                : (fallback.getEnableThinking() != null ? fallback.getEnableThinking() : primary.getEnableThinking());
        merged.setEnableThinking(mergedThinking);
        merged.setBaseUrl(StringUtils.isNotBlank(fallback.getBaseUrl())
                ? fallback.getBaseUrl() : primary.getBaseUrl());
        merged.setApiKey(StringUtils.isNotBlank(fallback.getApiKey())
                ? fallback.getApiKey() : primary.getApiKey());
        // 协议随地址密钥一起继承：兜底指向 Anthropic 站时，地址是 Anthropic 的、
        // 协议却留在 OpenAI 会直接 401/404
        merged.setProtocol(StringUtils.isNotBlank(fallback.getProtocol())
                ? fallback.getProtocol() : primary.getProtocol());
        merged.setCompletionsPath(StringUtils.isNotBlank(fallback.getCompletionsPath())
                ? fallback.getCompletionsPath() : primary.getCompletionsPath());
        return merged;
    }
}
