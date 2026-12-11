package cn.novel.yonren.types.enums;

/**
 * 模型路由场景：与 PromptScene（管规则注入）解耦，专用于按场景选择模型/思考模式。
 * configKey 为 yml 中 scene-models 的键（kebab-case），与 usage 记账 label 前缀一致。
 */
public enum ModelScene {

    /** 阶段蓝图（滚动大纲，每跨阶段边界生成一版） */
    STAGE_BLUEPRINT("stage-blueprint", "阶段蓝图", false, Tier.REASONING, true),

    /** 章节计划（写大纲） */
    CHAPTER_PLAN("chapter-plan", "章节计划", false, Tier.STRUCTURED, false),

    /** 章节写作计划（每章正文前把计划拆成分段写作任务；每章一次的高频小输出任务，独立场景以便与批次计划分开配模型） */
    CHAPTER_BEATS("chapter-beats", "章节写作计划", false, Tier.STRUCTURED, false),

    /** 正文（逐章生成） */
    CHAPTER_CONTENT("chapter-content", "章节正文", false, Tier.WRITING, false),

    /** 章节审校 */
    CHAPTER_AUDIT("audit", "章节审校", false, Tier.REASONING, false),

    PARAGRAPH_AUDIT("paragraph-audit", "主编轻精修（刮油刀）", false, Tier.WRITING, false),

    /** 章节修订 */
    CHAPTER_REVISE("revise", "章节修订", false, Tier.WRITING, false),

    /** 章节摘要（结构化记忆压缩） */
    CHAPTER_SUMMARY("summary", "章节摘要", false, Tier.STRUCTURED, false),

    /**
     * 账本挂起事实裁决（L1 兜底通道）：回读当章正文，判定机械分档放行后仍挂起的状态/一致性事实
     * 是否真的成立，并要求给出可逐字核对的引文；引文须再经 EvidenceMatch 才算入账。
     * 每章至多一次（无挂起项时不调用），低频小输出，配免费档即可
     */
    LEDGER_ADJUDICATE("ledger-adjudicate", "账本裁决", false, Tier.STRUCTURED, false),

    /** 章内伏笔灰区裁决：必须使用独立场景路由，不走通用/摘要模型或降级链。 */
    FORESHADOW_ADJUDICATE("foreshadow-adjudicate", "伏笔灰区裁决", true, Tier.REASONING, true),

    /** 卷末伏笔清账 */
    FORESHADOW_SETTLEMENT("foreshadow-settlement", "伏笔清账", false, Tier.REASONING, false),

    /** 阶段出口条件核验 */
    STAGE_EXIT_REVIEW("exit-review", "阶段出口核验", false, Tier.REASONING, false),

    /** 终局审查（收官门禁：四维完结质量审计） */
    FINALE_REVIEW("finale-review", "终局审查", false, Tier.REASONING, false),

    /** 章节评审（第二模型族：低置信通过时的胜负裁决；条目内可覆盖 base-url/api-key 指向异供应商） */
    CHAPTER_JUDGE("chapter-judge", "章节评审", false, Tier.REASONING, false),

    /** 候选重写（第二模型族：低置信通过时的整章重写；与 chapter-judge 拆分——两稿候选同族、评审异族才无自偏好） */
    CHAPTER_REWRITE("chapter-rewrite", "候选重写", false, Tier.WRITING, false),

    /** 动态资料选择器 */
    REFERENCE_SELECT("ref-select", "动态资料选择", false, Tier.STRUCTURED, false),

    /** 章节重基候选（观察式 Rebase：只产生差异候选，不直接改写正文任务） */
    CHAPTER_REBASE("chapter-rebase", "章节重基候选", false, Tier.STRUCTURED, false),

    QUALITY_REVIEW("quality-review", "全书质量评分", false, Tier.REASONING, false);

    /** 三档模型成本与能力定位 */
    public enum Tier { REASONING, WRITING, STRUCTURED }

    private final String configKey;
    /** 中文显示名（前端场景矩阵用） */
    private final String label;
    private final boolean dedicatedRoute;
    private final Tier tier;
    private final boolean defaultEnableThinking;

    ModelScene(String configKey, String label) {
        this(configKey, label, false, Tier.STRUCTURED, false);
    }

    ModelScene(String configKey, String label, boolean dedicatedRoute) {
        this(configKey, label, dedicatedRoute, Tier.STRUCTURED, false);
    }

    ModelScene(String configKey, String label, boolean dedicatedRoute, Tier tier, boolean defaultEnableThinking) {
        this.configKey = configKey;
        this.label = label;
        this.dedicatedRoute = dedicatedRoute;
        this.tier = tier;
        this.defaultEnableThinking = defaultEnableThinking;
    }

    /** 场景归属的三档分层 */
    public Tier getTier() {
        return tier;
    }

    /** 场景级默认思考开关 */
    public boolean isDefaultEnableThinking() {
        return defaultEnableThinking;
    }

    /** 只允许显式场景配置，不继承通用模型或失败后降级。 */
    public boolean requiresDedicatedRoute() {
        return dedicatedRoute;
    }

    /** yml 中 scene-models 的键（与 usage 记账 label 前缀一致） */
    public String getConfigKey() {
        return configKey;
    }

    /** 中文显示名 */
    public String getLabel() {
        return label;
    }
}
