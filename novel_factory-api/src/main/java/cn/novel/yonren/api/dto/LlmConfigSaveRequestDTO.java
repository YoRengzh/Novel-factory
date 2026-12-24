package cn.novel.yonren.api.dto;

import lombok.Data;

import java.util.Map;

/**
 * LLM 运行时配置保存请求（PUT /api/config/llm）：
 * 全局字段仅非空生效覆盖；apiKey 留空/空白表示保留现有值（不回显原文，避免被清空）；
 * reset=true 清空全部运行时覆盖（含场景覆盖），回退 novel-generation.yml 静态配置。
 * scenes：按场景覆盖（key=ModelScene.configKey），前端场景矩阵全量提交、后端整体替换——
 * 条目内空字段=清除该字段覆盖（区别于全局字段的"留空保留"）；scenes=null 表示本次不动场景覆盖；
 * resetScenes=true 仅清空场景覆盖（不动全局覆盖），可与全局字段同请求
 */
@Data
public class LlmConfigSaveRequestDTO {
    /** 主聊天模型认证方式：api-key 或 chatgpt；null=保持现状 */
    private String authMode;
    /** 接口地址覆盖；留空/空白=保留现有值 */
    private String baseUrl;
    /**
     * 手动模式接口协议覆盖（openai/anthropic/responses）；null=保持现状，空串=清除回 openai。
     * 全局选中中转站时以该站协议优先，本字段只管手动地址模式
     */
    private String protocol;
    /** 新密钥；留空/空白=保留现有值（原文不回显，避免被误清空） */
    private String apiKey;
    /** 模型名覆盖；留空/空白=保留现有值 */
    private String model;
    /** 最大输出 token 覆盖；null=保留现有值 */
    private Long maxTokens;
    /** true=清空全部运行时覆盖（含场景覆盖），回退 novel-generation.yml 静态配置 */
    private boolean reset;
    /** 仅清空分场景覆盖（保留全局覆盖与全局字段语义） */
    private boolean resetScenes;
    /**
     * 场景级 API 总开关（null=本次不改动）：false=所有场景强制走全局 ai-api 的 base-url/api-key，
     * 场景自带地址密钥（yml 与场景覆盖）一律不生效；true=场景可自带地址密钥。
     * 缺省（从未设置过）=true，保持"场景可自带 API"的既有行为
     */
    private Boolean sceneApiEnabled;
    /** 分场景覆盖全量替换表；null=本次不触碰场景覆盖（区别于空表=清空） */
    private Map<String, SceneOverride> scenes;
    /** 嵌入分区覆盖；null=本次不触碰嵌入覆盖；字段级：null=保留现状、空串=清除该字段覆盖 */
    private EmbeddingOverride embedding;
    /** true=仅清空嵌入覆盖（不动全局/场景覆盖），回退 yml 静态嵌入配置 */
    private boolean resetEmbedding;
    /**
     * 动态资料选择器模式（null=本次不改动）：llm = LLM 索引选择；vector = 向量语义检索；
     * 空串=清除覆盖回退 yml 静态值。设置页「资料检索方式」开关读写它。
     */
    private String referenceMode;

    /**
     * 功能开关覆盖（key = FeatureToggles 常量名，value = 是否开启）。
     * null = 本次不改动开关覆盖（区别于空表 = 清空全部开关覆盖、全部回退 yml 静态值）。
     */
    private Map<String, Boolean> toggles;

    /** 叙事引擎动态控制覆盖；null=本次不改动；resetNarrative=true 清空全部叙事覆盖回退静态 yml */
    private NarrativeOverride narrative;

    /** true=仅清空叙事配置覆盖（不动全局/场景/开关覆盖），回退 yml 静态值 */
    private boolean resetNarrative;

    /** 叙事动态控制覆盖条目：null=保持现状，空串=清除该项覆盖回退静态 yml */
    @Data
    public static class NarrativeOverride {
        private String planStrategy;
        private Boolean rollingSingleChapter;
        private String planMode;
        private String actionDependencyMode;
        private String mode;
        private String maxAutoScope;
        private String stageTransition;
        private Boolean strictCharacterSupport;
    }

    /** 嵌入分区覆盖条目：与全局字段不同，显式空串=清除该字段覆盖（嵌入分区按字段精细控制） */
    @Data
    public static class EmbeddingOverride {
        /** 嵌入接口地址覆盖；null=保留现状，空串=清除覆盖回退静态 */
        private String baseUrl;
        /** 新嵌入密钥；null=保留现状，空串=清除覆盖回退静态 */
        private String apiKey;
        /** 嵌入模型名覆盖；null=保留现状，空串=清除覆盖回退静态 */
        private String model;
        /** 向量维度覆盖；null=保留现状。⚠️ 与 Qdrant 集合维度绑死，改动需重建索引 */
        private Integer dimensions;
    }

    /** 单场景覆盖条目：任一字段为空=该字段清除覆盖，回退全局覆盖/静态配置 */
    @Data
    public static class SceneOverride {
        /** 场景模型名覆盖；null=清除该字段覆盖（回退全局覆盖/静态配置） */
        private String model;
        /** 场景最大输出 token 覆盖；null=清除该字段覆盖 */
        private Long maxTokens;
        /** 场景采样温度覆盖；null=清除该字段覆盖 */
        private Double temperature;
        /** 场景思考开关覆盖；null=跟随静态/默认 */
        private Boolean enableThinking;
        /** 仅 chapter-content 普通 API：读取超时 1–600 秒；null=清除覆盖并继承 */
        private Number readTimeoutSeconds;
        /** 场景级中转站引用（推荐）：该站的地址/密钥/协议接管本场景；null/空=不引用 */
        private String providerId;
        /** 场景级接口地址覆盖（高级逃生口）；null/空=清除该字段覆盖（回退场景 yml / 全局地址） */
        private String baseUrl;
        /** 场景级新密钥；null=保留该场景现有密钥覆盖（密钥不回显，避免被静默清空），空串=显式清除 */
        private String apiKey;

        public boolean isEmpty() {
            return model == null && maxTokens == null && temperature == null && enableThinking == null
                    && readTimeoutSeconds == null && providerId == null && baseUrl == null && apiKey == null;
        }
    }

    /**
     * 全局兜底模型覆盖：所有场景共用这一份，字段级合并。
     * null=本次不动兜底覆盖；resetFallback=true 清空。
     * 字段语义同 SceneOverride：null=保留现状，空串=显式清除该字段。
     * 支持独立 base-url/api-key——兜底的意义就是换供应商，地址密钥必须能跟着变。
     */
    private SceneOverride fallback;

    /** true=仅清空兜底模型覆盖（不动全局/场景/嵌入覆盖），回退 yml 静态值 */
    private boolean resetFallback;

    /**
     * 全局中转站引用（null=本次不改动；空串=清除引用回退手动地址密钥；值须为 providers 里的 id）。
     * 选中后全局 baseUrl/apiKey 按字段优先取中转站的值，下方手动输入仍可逐字段压过（高级逃生口）
     */
    private String providerId;

    /**
     * 中转站注册表全量替换（null=本次不触碰；resetProviders=true 或空表=清空）。
     * key=供应商 id（前端生成，[a-z0-9-]），apiKey 与场景矩阵同款：null=保留现有密钥，空串=显式清除
     */
    private Map<String, ProviderSave> providers;

    /** true=仅清空中转站注册表（不动其它覆盖）；若全局 providerId 指向被清掉的条目则一并清除引用 */
    private boolean resetProviders;

    /**
     * 删除站点时定点解除引用（全局/场景/兜底）：只清 providerId 与其旧地址密钥，
     * 保留模型、Tokens、温度等其它覆盖。用于替代"删除站点时整表重提场景覆盖"，
     * 避免误伤同表里其它场景的配置。null=不做定点解除。
     */
    private String detachProviderId;

    /** 中转站条目：name 仅供前端展示，baseUrl 为 OpenAI 兼容地址（不带 /v1 也行，取模型时自动适配） */
    @Data
    public static class ProviderSave {
        /** 显示名（如：硅基流动、本地 one-api） */
        private String name;
        /** OpenAI 兼容 Base URL */
        private String baseUrl;
        /** 接口协议（openai/anthropic/responses）；null/空=按 openai 处理 */
        private String protocol;
        /** 新密钥；null=保留现有值（密钥不回显），空串=显式清除 */
        private String apiKey;
    }
}
