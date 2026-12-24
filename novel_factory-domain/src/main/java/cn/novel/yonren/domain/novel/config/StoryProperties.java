package cn.novel.yonren.domain.novel.config;

import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.work.PlanningMode;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 故事生成配置绑定：模型接入与默认值。
 * 动态资料选择器开关（story.prompt.reference-selector）由 domain 的 ReferenceSelectorProperties 独立绑定，此处不含
 */
@Data
@ConfigurationProperties(prefix = "story", ignoreInvalidFields = true)
public class StoryProperties {

    //默认设置
    private StoryVO.Defaults defaults;
    // 模型
    private StoryVO.Module module;
    //限制
    private StoryVO.Constraints constraints;
    private StoryVO.StoryFeatures features;
    // 章节审校开关
    private AuditProperties audit = new AuditProperties();
    // 章节修订开关
    private ReviseProperties revise = new ReviseProperties();
    // 候选选优（低置信通过时第二模型族重写 + 异模型评审二选一）
    private CandidateProperties candidate = new CandidateProperties();

    /** 兼容历史 yml 键绑定保留（业务已由 {@link #proseScalpel} 替代）。 */
    @Deprecated
    private ParagraphAuditProperties paragraphAudit = new ParagraphAuditProperties();
    // 预算熔断（按作业累计 token 超阈值停机）
    private BudgetProperties budget = new BudgetProperties();
    // 章节计划（分支推演版数等）
    private volatile PlanProperties plan = new PlanProperties();

    public boolean adaptivePlanning() {
        return plan != null && plan.strategy == PlanProperties.Strategy.ADAPTIVE;
    }

    public boolean dynamicPlanning() {
        return plan != null && plan.strategy == PlanProperties.Strategy.DYNAMIC;
    }

    public void validatePlanning() {
        // 单轨精简模式：不再强制要求叠加叙事 APPLY / 计划因果 ENFORCE / 行动依赖等联动开关。
    }
    // 账本挂起事实裁决（L1 兜底：LLM 判定 + 引文回检）
    private LedgerAdjudicateProperties ledgerAdjudicate = new LedgerAdjudicateProperties();
    // 章内伏笔灰区裁决：独立开关和预算，不复用账本裁决配置。
    private ForeshadowAdjudicateProperties foreshadowAdjudicate = new ForeshadowAdjudicateProperties();
    // 无人值守续写计划（自续批；默认关闭，开启后作业会自动连续花 token）
    private RunPlanProperties runPlan = new RunPlanProperties();
    // 场景因果核验：planMode 检查计划前提，auditMode 验收正文交付；各自默认 OFF
    private volatile CausalityProperties causality = new CausalityProperties();

    /**
     * 新书默认规划模式：LEGACY=原卷/阶段蓝图链路；MINI_ARC=作者大纲→当前小幕→单章计划→正文。
     * 只影响新书创建时的默认值；已建书在 story-meta.json 中固化自身模式，不随此配置切换。
     */
    private String newBookPlanningMode = PlanningMode.MINI_ARC.name();

    public PlanningMode newBookPlanningMode() {
        return PlanningMode.normalize(newBookPlanningMode);
    }

    /**
     * 正文材料组装方式：LEGACY 用 LLM 把完整背景压成分段任务摘要（旧行为，默认保持兼容）；
     * DIRECT 由代码确定性组装——场景原文照录、只给本段在场人物状态，不经中间模型改写。
     * 切换后可用同一批故事与模型做 A/B 对照，定位"信息断流"与"提示词拥挤"各占多少。
     */
    private WriterContextMode writerContextMode = WriterContextMode.DIRECT;

    /**
     * 预留分段预算；生产 DIRECT 当前固定整章一段，不以字数切段冒充知识隔离。
     * 语义分段、视角权限和场内工作态完成后再启用。
     */
    private int writerContextSectionChars = 0;

    public enum WriterContextMode { LEGACY, DIRECT }

    // 观察式 Rebase：根据真实人物状态生成章节计划差异候选，默认关闭。
    private RebaseProperties rebase = new RebaseProperties();

    /** 只删不扩的去解释精修刀（后置刮油，默认 false 不改变既有单测行为） */
    private ProseScalpelProperties proseScalpel = new ProseScalpelProperties();

    /** 叙事证据抽取与动态路线配置：默认 OFF，保持既有行为与提示词零变化。 */
    private volatile NarrativeProperties narrative = new NarrativeProperties();

    /** 章节摘要行为配置（默认关闭：停用每章自动挖伏笔，旧自动伏笔账退出摘要/规划/写手/阶段清账与体检，保留历史数据与作者手工安排） */
    private SummaryProperties summary = new SummaryProperties();

    /** 是否启用自动伏笔全链路（默认 false；显式开启或经 FeatureToggles 动态覆盖为 true 时恢复原流程）。 */
    public boolean isAutoExtractForeshadowEnabled() {
        return summary != null && summary.isAutoExtractForeshadow();
    }

    public StoryVO toStoryVO() {
        StoryVO storyVO = new StoryVO();
        storyVO.setDefaults(defaults);
        storyVO.setModule(module);
        storyVO.setConstraints(constraints);
        storyVO.setFeatures(features);
        return storyVO;
    }

    @Data
    public static class AuditProperties {
        /** 是否开启自动审校（单轨精简默认关闭，改为按需手动审校） */
        private boolean enabled = false;
        /** 是否执行正文有效字符数硬门禁（1500 参考线**告警**） */
        private boolean enforceMinimumChapterLength = true;

        /**
         * 是否启用**篇幅坍缩硬底线**（800 有效字 = 提纲式废稿，记 BLOCKING 进修订闭环）。
         *
         * 独立于 {@link #enforceMinimumChapterLength}：两者答的是不同问题
         * （见 {@code ChapterLengthPolicy#COLLAPSE_FLOOR_CHARACTERS} 的类注释）——
         * 前者答"计划给的料够不够"（只告警、回灌规划层），后者答"这一稿是不是根本不成篇"（必须返工）。
         * 未配置独立开关时，关闭计划供给告警可能连带关闭成篇硬底线，导致不完整稿件被放行。默认开启。
         */
        private boolean enforceCollapseFloor = true;
    }

    @Data
    public static class ReviseProperties {
        /** 是否开启修订 */
        private boolean enabled = true;
        /** 单章最大修订轮数 */
        private int maxAttempts = 1;

        /**
         * 是否优先尝试「定向补丁」。
         *
         * 开启时，修订先让模型只产出「原文锚点 → 替换文本」的补丁，机械套用后再走同一套采纳闸门；
         * 补丁未给出 / 锚点不合法 / 补丁不过闸门时，自动回退到既有的整章重写路径——
         * 因为回退存在，本开关不会降低行为的下界，只是多一次便宜的尝试（补丁输出仅数十 token）。
         *
         * 动机：整章重写会把**所有未被问题命中的段落**一并重出，文风回退风险与修复范围完全不成比例。
         * 局部补丁避免无关段落重写，也减少因跨章累计风格约束导致整稿被拒绝的风险。
         */
        private boolean patchEnabled = true;
    }

    @Data
    public static class CandidateProperties {
        /** 是否开启候选选优：需先在 scene-models.chapter-judge 配置第二模型族（含 base-url/api-key） */
        private boolean enabled = false;
        /** 每次低置信通过时并发生成的候选数（不含原稿） */
        private int maxCandidates = 1;
        /**
         * MINOR 残留（首轮通过但有 MINOR）是否触发候选，默认关闭。
         *
         * 审计笔记条数不能单独证明章节需要整章重写；候选链路会增加费用和文风回退风险。
         * MINOR 仍照常记债并回灌规划层，只是不因残留数量自动起候选。
         */
        private boolean triggerOnMinorResidue = false;

        /**
         * MINOR 残留触发候选的**条数门槛**。
         *
         * 仅在 {@code triggerOnMinorResidue} 开启时生效；启用前应验证条数信号能否区分值得重写的章节。
         */
        private int minorResidueThreshold = 6;

        /** 修订过 N 轮后才闭环是否触发候选：开源仓默认关闭（触发即自动连花 token，须用户显式打开） */
        private boolean triggerOnRevisedPass = false;

        /**
         * 修订耗尽仍有未修复 BLOCKING（{@code DEBT}）是否触发候选，默认关闭。
         *
         * 候选仍使用同一份计划与约束，结构性问题可能继续存在。
         * 已确认交付 ISSUE 可以显式开启本通道救场；UNKNOWN、未验证或计划待调整时不调用候选。
         * 挑战者即使赢下盲评，也必须通过自身复检；正文交付严格模式须有同稿同计划的 PASS。
         * 开启前应独立评估采纳收益与额外模型费用，交付模式不会自动开启本开关。
         */
        private boolean triggerOnDebt = false;
        /** 候选重写调用的单次输出上限（评审场景 yml max-tokens 为小值，重写时按此覆盖） */
        private Long rewriteMaxTokens = 16384L;
    }

    /** 已废弃：保留仅兼容历史 yml 绑定，不参与运行时调用。 */
    @Deprecated
    @Data
    public static class ParagraphAuditProperties {
        /** 是否开启：默认 false */
        private boolean enabled = false;
        private int maxPatches = 3;
    }

    @Data
    public static class BudgetProperties {
        /** 单作业 token 预警线（累计 prompt+completion，来自 usage 记账；null=不预警） */
        private Long warnTotalTokens;
        /** 单作业 token 硬上限：达到后当前章完成即停（逐章检查点已落盘，可 resume 续写）；null=不熔断 */
        private Long hardTotalTokens;
    }

    @Data
    public static class PlanProperties {
        public enum Strategy { LEGACY, ADAPTIVE, DYNAMIC }
        private Strategy strategy = Strategy.LEGACY;
        /** 批次计划分支推演版数：1=单稿（默认），2=稳健/进取两版自评风险后由 chapter-judge 评审择优 */
        private int branches = 1;

        /** 逐章滚动规划：为 true 时每次只规划 1 章，写完拿到真实正文结尾与人物状态后再滚动规划下 1 章 */
        private boolean rollingSingleChapter = false;
    }

    /**
     * 账本挂起裁决（L1）开关。机械分档（EvidenceMatch）放行后仍剩「仅部分短语命中」的残余项，
     * 由 LLM 回读当章正文逐条判定，并要求给出可逐字核对的引文（引文须再经 EvidenceMatch 才入账）。
     * 关掉即零 LLM 成本：残余项保持挂起，账本完整度停在机械档水平，交由观测层统计存量
     */
    @Data
    public static class LedgerAdjudicateProperties {
        /** 是否开启账本挂起裁决（默认关闭，状态核销已合并进摘要） */
        private boolean enabled = false;
        /** 单章单次裁决的挂起项上限：超出部分本章不裁（防 prompt/输出去膨胀），仍保留在挂起层 */
        private int maxItems = 12;
    }

    /** 伏笔灰区裁决：只约束本场景的调用，不启用或改变其他核验。 */
    @Data
    public static class ForeshadowAdjudicateProperties {
        public static final int DEFAULT_TIMEOUT_SECONDS = 60;

        private boolean enabled = false;
        /** 单章最多送裁的灰区项数。 */
        private int maxItems = 6;
        /** 单章参与核验的摘要候选池上限。 */
        private int candidateLimit = 20;
        /** 单次模型请求超时；输出上限见对应 scene-models 条目。 */
        private int timeoutSeconds = DEFAULT_TIMEOUT_SECONDS;
    }

    /**
     * 无人值守续写计划（RunPlan，阶段六）。
     *
     * 默认关闭：开启后一次提交会按计划反复自续批，直到达标或触发停机条件——
     * 这是"真正的挂机"，也是最容易失控地花钱的开关。开启前请确认 budget 熔断已配置。
     *
     * 停机条件（任一命中即停并落终态，状态可 resume）：达标（达到 targetChapters）/
     * 批末体检分级达到 stopOnHealthLevel / 续批轮数达 maxBatches / 预算熔断 / 人工取消。
     */
    @Data
    public static class RunPlanProperties {
        /** 是否开启自动续批 */
        private boolean enabled = false;
        /** 目标总章数；null 时用 story.constraints.max-chapter-count，再空则用请求里的 chapterCount */
        private Integer targetChapters;
        /** 单批章数（每个子作业生成多少章）；null 时沿用请求里的 chapterCount */
        private Integer batchSize;
        /** 最多自动续批轮数；0 = 不限制（仍有预算熔断与总章数上限兜底） */
        private int maxBatches = 0;
        /** 批末体检分级达到该档即停止续批，交人工过问：WATCH / DEGRADED / CRITICAL，默认 CRITICAL */
        private String stopOnHealthLevel = "CRITICAL";
    }

    /**
     * 场景因果与正文交付核验，复用同一组模式值，但两个阶段独立配置。
     *
     * <p>{@link #planMode} 检查计划所需前提：OFF 不调用，OBSERVE 只记录，ENFORCE 可驳回计划。
     * {@link #auditMode} 检查已写正文是否兑现当前计划的场景、步骤或关键事件，
     * 不是再次审查计划是否合理，也不因启用正文验收而自动开启计划核验。
     *
     * <p>默认均为 OFF，保持兼容。真实模型校准需用户授权；本地 Mock 只证明控制流，
     * 不证明模型能识别“只有结果、没有必要过程”。完成校准后须显式开启 auditMode=ENFORCE 才拦截提交。
     */
    @Data
    public static class CausalityProperties {
        public enum Mode { OFF, OBSERVE, ENFORCE }

        /** 计划期核验模式；默认 OFF，不新增任何调用与费用 */
        private Mode planMode = Mode.OFF;

        /** 单章行动依赖复核搭载于已有的强制计划审核。仅 ENFORCE 可参与写前准入。 */
        private Mode actionDependencyMode = Mode.OFF;

        public Mode effectiveActionDependencyMode() {
            return planMode == Mode.ENFORCE && actionDependencyMode != null ? actionDependencyMode : Mode.OFF;
        }

        /**
         * 正文交付验收模式（与 planMode 独立）：
         * <ul>
         *   <li>OFF：不追加交付验收，报告 NOT_CHECKED，沿用既有审校与提交行为。</li>
         *   <li>OBSERVE：核验当前正文并记录状态、证据和稿件/计划 hash；报告本身不阻断提交。</li>
         *   <li>ENFORCE：要求同稿同计划的交付 PASS；ISSUE、UNKNOWN、未检查或报告过期均不能继续提交。</li>
         * </ul>
         * 未验证不等于内容缺陷，不能当作已通过或用候选绕过；严格模式要求 story.audit.enabled=true。
         */
        private Mode auditMode = Mode.OFF;
    }

    /**
     * 观察式 Rebase 配置。
     *
     * <p>默认关闭：不发起任何额外模型调用，不改变章节计划或正文。
     * 开启后也只生成“候选计划 + 差异报告”落盘，正文仍走原计划；
     * 是否采纳必须由显式操作决定，服务不会自行切换。
     */
    @Data
    public static class RebaseProperties {
        public enum Mode { OFF, PROPOSE_ONLY }

        /** 总开关；OFF 时不产生候选、不调用模型 */
        private Mode mode = Mode.OFF;

        /** 候选数量上限；>1 时保留多份候选供人工比较，均不自动采纳 */
        private int maxProposals = 1;
    }

    /** 主编轻精修（刮油刀）：按信号门控剥离解释腔、上帝旁白与机械套路。 */
    @Data
    public static class ProseScalpelProperties {
        /** 总开关；Java 默认关闭以兼容旧单测，yml 中开启 */
        private boolean enabled = false;
        /** 单章最多套用的精修补丁数 */
        private int maxPatches = 6;
        /** 仅在初稿命中机械风格或 AI 味信号时才触发（Java 默认 false 兼容单测，yml 开启） */
        private boolean gateBySignals = false;
    }

    /** 叙事证据抽取与动态调整配置：默认 OFF，不影响旧故事与现有摘要调用。 */
    @Data
    public static class NarrativeProperties {
        public enum Mode { OFF, OBSERVE, APPLY }
        public enum StageTransitionMode { OBSERVE, APPLY }
        public enum AutoScope { NONE, L1, L2, L3 }

        /** 总开关：OFF=不改动提示词且不额外调用；OBSERVE=旁路观测不修改正式摘要；APPLY=主摘要抽取并正式绑定 */
        private Mode mode = Mode.OFF;
        /** 自动采纳上限：NONE=只观察冻结不自动改动；L1=允许场景防重演/Rebase补丁；L2=允许受控单章重排；L3=预留路线切换 */
        private AutoScope maxAutoScope = AutoScope.NONE;
        /** 阶段多态切换模式：OBSERVE=仅记录影子裁决不改蓝图；APPLY=经后续门禁放开后才允许自动切换 */
        private StageTransitionMode stageTransition = StageTransitionMode.OBSERVE;
        /** 是否启用 CharacterStateProjector v1 强支持绑定（EXPLICIT_NARRATION + 完整连续句上下文） */
        private boolean strictCharacterSupport = false;
        /** 单章 characterEffects 抽取条数上限（控制 summary 4096 token 预算） */
        private int maxCharacterEffects = 6;
        /** 单章 characterBeats 抽取条数上限 */
        private int maxCharacterBeats = 4;
        /** 同一失效原因在同章内触发单章重排的上限次数 */
        private int maxReplansPerCause = 1;
        /** 同一事件连续选中且无进展触发停滞复查的阈值 */
        private int stallReviewAfterTouches = 2;
        /** 叙事帧与决策策略版本号 */
        private String policyVersion = "narrative-v1";
    }

    /** 章节摘要行为配置 */
    @Data
    public static class SummaryProperties {
        /** 是否启用每章自动挖伏笔与自动伏笔账全链路（默认 false：旧自动伏笔账不注入摘要/规划/写手，不触发自动核销、阶段清账与健康扣分；保留历史数据与作者手工安排，显式开启恢复原流程） */
        private boolean autoExtractForeshadow = false;
    }

}
