package cn.novel.yonren.domain.novel.model.entity;

import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.EvidenceSupport;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 章节摘要实体：记忆系统的滚动数据源。
 * 由刚生成完的正文压缩而来，供后续章节组装记忆前缀；
 * 角色/物品/势力账本与伏笔账均可由摘要列表确定性重建，不另设存储。
 * continuityConflicts 为摘要模型对照当前账本发现的正文偏差（一致性软校验）
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class ChapterSummaryEntity {

    // 章节号
    private Integer chapterNo;

    @com.fasterxml.jackson.annotation.JsonIgnore
    @com.alibaba.fastjson2.annotation.JSONField(serialize = false, deserialize = false)
    private transient java.util.List<cn.novel.yonren.domain.novel.model.valobj.narrative.EventCandidate> eventCandidates;
    @com.fasterxml.jackson.annotation.JsonIgnore
    @com.alibaba.fastjson2.annotation.JSONField(serialize = false, deserialize = false)
    private transient java.util.Map<String, String> eventReferenceTable;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private java.util.List<String> narrativePending;
    /** 分级叙事诊断（候选拒收 / 事件依赖失效 / 阶段证据失效 / 历史损坏），旧摘要为 null 时省略。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private java.util.List<cn.novel.yonren.domain.novel.model.valobj.narrative.NarrativeDiagnostic> narrativeDiagnostics;
    // 章节标题（以正式稿标题为准）
    private String title;
    // 计划原标题（正式稿改题时留作溯源；旧摘要为 null 时省略）
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String plannedTitle;
    // 150-200 字核心剧情摘要
    private String summary;
    /**
     * 截至本章末的覆盖式当前状态快照（唯一权威存储，随 summaries.json 一起提交与回滚，绝不双写独立文件）。
     * 旧摘要缺省为 null，自动回退旧账本展示。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private StoryStateSnapshot stateSnapshot;
    // 本章结束时状态发生变化（或首次登场）的角色状态
    private List<StateEntry> characterStates;
    // 本章关键配角的独立行为轨迹；旧摘要缺省为空，兼容既有 summaries.json
    private List<CharacterBeat> characterBeats;
    /**
     * 人物状态增量（已通过证据与身份校验）。身份、章号与稿件哈希由代码绑定，
     * 模型只提供人物、种类、事项、状态、取值、证据与获知方式。
     * 旧摘要缺省为空，天然兼容既有 summaries.json。
     */
    private List<cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect> characterEffects;
    /**
     * 证据或身份校验未通过的人物状态增量：隔离而不入权威状态，供复盘与人工确认。
     * 与 pendingFacts 同一取舍——宁可留待核对，也不把无法定位的表述当成事实。
     */
    private List<cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect> pendingCharacterEffects;
    /**
     * 本章正文哈希：人物状态重建时据此确认增量确实属于这一版正文。
     * 旧摘要缺省为 null，此时该章人物增量不参与重建（无法确认来源就不使用）。
     */
    private String manuscriptHash;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private cn.novel.yonren.domain.novel.model.valobj.character.CharacterDepthReview characterDepthReview;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String characterDesignMode;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String characterDesignRevision;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Integer characterProfilesInjected;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Integer characterFieldsInjected;
    // 本章状态发生变化（或首次出现）的关键物品（法宝/金手指等）
    private List<StateEntry> itemStates;
    // 本章状态发生变化（或首次出现）的势力/组织
    private List<StateEntry> factionStates;
    // 本章新埋下、尚未兑现的伏笔
    private List<String> foreshadowingNew;
    // 本章新埋伏笔的种子：content 与 foreshadowingNew 对应条目一致，excerpt 为埋设处正文原文引用（≤80 字）。
    // excerpt 经 content.indexOf 子串校验，失败置空（防模型编造引用）；老数据该字段为 null，天然兼容
    private List<SeedEntry> foreshadowSeeds;
    // 本章回收/印证的此前伏笔（新章只镜像已确认的结案）
    private List<String> foreshadowingResolved;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult foreshadowResult;
    /** 章内已分配序号的水位。编辑删去种子也不回收其 ID，避免旧引用绑到另一条线。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Long foreshadowSequence;
    /** 章末可见的阶段裁决及经排期确认的旧账回收，供只持有摘要的读侧重放。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private List<ForeshadowSettlementEntity.SettlementDecision> foreshadowClosures;
    // 仅供当章摘要协议提交候选，引文和身份核验前不落账。
    @com.alibaba.fastjson2.annotation.JSONField(serialize = false, deserialize = false)
    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
    private List<ForeshadowResolutionClaim> foreshadowResolutionClaims;
    // 本章结束时的时间与地点（时间线连续性锚点）
    private String timePoint;
    /** CURRENT 仅由唯一正文引文签发，PENDING 不作为日历锚，旧书缺省为 null。 */
    private String timePointScope;

    /** 未确认、回忆引用或未知的时间只供排查，不能推进续写时钟。 */
    public boolean hasUnconfirmedTime() {
        return "PENDING".equalsIgnoreCase(timePointScope)
                || "REFERENCE".equalsIgnoreCase(timePointScope)
                || "UNKNOWN".equalsIgnoreCase(timePointScope);
    }

    public String establishedTimePoint() {
        return hasUnconfirmedTime() ? null : timePoint;
    }
    // 主角当前真实境界（如"炼气一层"）：随摘要滚动更新，记忆前缀置顶锁定，治境界数值瞬移
    private String cultivationRealm;
    // 本章核心机制是否产生实际作用；null 表示未核实。老摘要的既有布尔值照旧读取。
    private Boolean cheatMechanismUsed;
    // 新摘要确认使用时，保存本版正文逐字连续引文（≤40 字）；老档可缺失，不回迁历史。
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String cheatMechanismEvidence;
    // 时间线/伤情/术语/关键数字候选；证据不匹配者隔离，不进入一致性索引
    private List<ConsistencyFact> consistencyFacts;
    private List<ConsistencyFact> pendingConsistencyFacts;
    // 与当前账本冲突的正文偏差描述（一致性软校验结果）
    private List<String> continuityConflicts;
    // 证据校验未通过的状态事实（evidence 非当章正文子串，疑似编造/漂移）：不入三账本，待人工确认；老数据缺省 null
    private List<StateEntry> pendingFacts;
    // 残缺记忆标记：三级降级仅抢救到 summary 字段时为 true（账本状态/伏笔账缺失），供复盘与后续决策；老数据缺省 false
    private boolean partial;
    // 本章正文有效字符数（机械统计，非模型输出）：密度信号数据源，老数据为 null
    private Integer validChars;
    // 本章正式正文字符串长度（机械统计，供跨批阶段报告复算总字数；老数据缺省为 null）
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Integer contentLength;

    /** 对白行占比（机械统计，0~1）：含「」“”引号的非空行 / 全部非空行。
     *  与关系/互动投影互补，让正文中人物互动的密度成为可观测指标。 */
    private Double dialogueRatio;

    /** 题材（机械写入，GenreType.code）：体检的"对话驱动题材"阈值据此切换。
     *  落进摘要而非走参数，是为了让批末日志与 /health 端点的口径自动一致（观测层口径必须同一份） */
    private String storyGenre;

    /** 对白轮次（机械统计）：引号包裹的发言次数。与"行级占比"度量的是不同的事——
     *  占比高但轮次少 = 几段长对白；恋爱/智斗题材要的是高频短交锋（拉扯感来自轮次密度） */
    private Integer dialogueUtterances;
    // 本章计划的关键事件数（机械统计）：与 validChars 配合衡量"计划供给 vs 实际承载"
    private Integer keyEventCount;
    // 本章章型（机械取自章节计划 ChapterType.code）：密度反馈据此豁免过渡章，老数据为 null
    private String chapterType;
    // 本章结束时的**地点**（模型输出，与 timePoint 分开）：地点轨迹校准的机械可统计信号。
    // 此前只有 timePoint（"时间与地点"混在一串），按整串去重会把时间前缀算成不同地点；老数据为 null
    private String placePoint;
    // 本章是否出现"机制名 + 原理解释"的大段描述（机械统计，非模型输出）：供金手指机制
    // 跨章重复描述检查跨批累计——批内 contents 每批从空开始，只有落进摘要才能守住"全篇至多 2 次"；老数据为 null
    private Boolean mechanismDescribed;
    // 本章是否包含"主角能力/高光展示"场景（摘要模型判定）：供 UsedPatternPolicy
    // 检测「主角微动作展示 → 旁人注意/评价」的跨章套路——抽象结构重复抓不了文本相似度，
    // 只能靠结构化标注；老数据为 null（视为无标注，不参与统计）
    private Boolean abilityShowcased;
    // 展示形态短语（8-16 字，如"凭借洞察力点破破绽""旁人惊讶反应远超常理"），abilityShowcased=true 时填写；
    // 用于黑名单里点名"已用过的形态"，逼下章换载体
    private String abilityDisplayForm;

    /**
     * 本章的**生成模式**（FREE / RECOVERY；历史章节还可能有已下线的 SCAFFOLDED）。
     * 落进摘要而非只写日志，是为了让体检能统计模式分布——尤其
     * **非 FREE 占比**（= 兜底路径被吃掉的频率）。
     * 落盘还有个必要原因：{@code StoryJobService} 的健康判停是**读盘重算**的，
     * 只放内存的话那条路看不到。
     */
    private String generationMode;

    /** 本章正文 prompt 是否注入了认知边界（账本里有认知类状态且成功注入） */
    private Boolean knowledgeBoundaryInjected;

    /**
     * 本章生成时跨章记忆检索是否**降级为空召回**（RECALL_DEGRADED）——基础设施抖动，与正文质量无关。
     *
     * 与 {@link #knowledgeBoundaryInjected}、{@link #generationMode} 同属"只写日志看不见、
     * 必须落盘才能被统计"的一类：降级与"确实无命中"返回的命中表完全一样（都是空表），
     * 调用方区分不了，体检也就无从知道"本批有几章是在无记忆前缀下裸跑的"。
     *
     * **刻意不进质量债**：质量债会回灌给写手当作"你上一章犯的错"，把基础设施故障塞进去
     * 等于给模型下错误指令。老批次该字段为 null（落盘前生成的），统计时只计入有记录的章。
     */
    private Boolean recallDegraded;

    /**
     * 本章的修订验证是否**根本没跑成**（AUDIT_VERIFY_DEGRADED）——基础设施抖动，与正文质量无关。
     *
     * 为 true 时本章带着"【未验证】的 BLOCKING"结案：内容侧仍按未通过处理（不放行未验证的稿），
     * 但**不记入质量债**——把基础设施故障写成内容缺陷会回灌给写手当作"你上章犯的错"。
     * 落盘是为了让体检把【未验证】与【真债】分开计数（与 {@link #recallDegraded} 同一约定）。
     * 老批次为 null。
     */
    private Boolean auditVerifyDegraded;

    /**
     * 本章计划声明的**悬念档位**（取自章计划的 {@code suspenseBeat}，逐字对应蓝图档位表）。
     *
     * 落进摘要而非只留在计划文件里，是为了让体检能统计"主线是否在原地打转"——
     * 健康判停走的是**读盘重算**，只看计划文件那条路看不到。
     */
    private String suspenseBeat;

    /**
     * **可核验细节**：本章中被正文明确描写、且**可供机械核验**的标志性动作或物证，
     * 逐字摘录原句片段。
     *
     * 为什么单开一个字段：{@code summary} 按设计只记主干、明确排除情绪与环境渲染，
     * 而阶段退出条件常要求"某动作被文本明确描写"这类**细节证据**——
     * 仅有主干摘要可能遗漏正文里的细节，使已发生事项缺少可定位的核验证据。
     * 放进独立字段既补上了核验所需的粒度，又不会把细节注水进 summary 去自我强化。
     */
    private List<String> verifiableDetails;

    /** 全题材通用叙事时钟（相对天数 + 有序时段 + 气候/季节锚 + 展示时间）；老摘要为 null。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock storyClock;

    /** 本章计划的章间承接模式（供下一章节奏校验与提示词消费）；老摘要为 null。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ContinuityMode continuityMode;

    /** 本章开篇手法；老摘要为 null。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.OpeningMove openingMove;

    /** 本章收尾手法；老摘要为 null。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ClosingMove closingMove;

    /** 本章增量叙事帧（事件变化、阶段裁决与前缀链哈希）；老摘要与 OFF 模式为 null。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private cn.novel.yonren.domain.novel.model.valobj.narrative.NarrativeFrame narrativeFrame;

    /**
     * 小幕模式：仅幕首章保存当前小幕目标、结束信号与当时的动态设定快照。
     * 所在章号即起点，最近有效起点至当前章为当前小幕。
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private ArcStart arcStart;

    /** 小幕书仅在显式终审时由末章记录全书状态。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String completionState;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private FinaleAuditEntity finaleAudit;

    public void applyFinale(FinaleAuditEntity audit) {
        audit.setForcedClose(!audit.isOverallPass());
        setFinaleAudit(audit);
        setCompletionState(audit.isOverallPass() ? "STORY_COMPLETED" : "STORY_FORCE_CLOSED");
    }

    public static String completionOf(List<ChapterSummaryEntity> summaries) {
        return summaries == null || summaries.isEmpty() ? null : summaries.get(summaries.size() - 1).getCompletionState();
    }

    /** 经正文核对的章末日期引文，供改稿后从新前文重算时钟。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String timePointEvidence;
    /** 小幕时间原话在本章内的非空段号，从 1 起。旧书可空。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer timeParagraph;
    /** 短章合并时保留本章内全部经正文逐字核实的有序时间节点，防止章末弱时间词覆盖章首年份或学段锚。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<ChapterTimeNode> chapterTimeNodes;

    /** 章内已核实的单个时间节点（按本章内段号升序保存）。 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ChapterTimeNode {
        private Integer paragraph;
        private String timePoint;
        private String evidence;
        private String scope;
    }

    /** 小幕模式：仅当本章写出的变化足以收束当前小幕时填写（必须附正文逐字依据）。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String arcOutcome;

    /** 小幕收束结论的正文逐字依据；未通过程序核对时不入账。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String arcOutcomeEvidence;

    /** 小幕模式：本章发生的持久事实变更（精确键替换或结束）；新整幕流程仅由幕末章统一承载。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private List<ArcFactChange> factChanges;

    /** 新式整幕流程的幕末记录：仅一幕最后一章写入，表明本幕覆盖 [startChapter, 本章] 的实写回顾与稀疏进展。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private ArcReview arcReview;

    /** 幕末回顾与可选的实写进展；不保存未来排期或预计跨度。 */
    @Data
    @Builder(toBuilder = true)
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ArcReview {
        private Integer startChapter;
        private String brief;
        /** 写完这一幕后已改变的处境或影响下一次重大选择的未决结果；空字符串表示无实质变化，旧记录为 null。 */
        private String result;
        /** 下一幕可紧接的原文位置，仅存位置不存转述；旧记录可为空。 */
        private List<ArcNearSource> nearSources;
        private List<ArcProgress> progress;
        /** 本次作者底稿可见片段编号（按编号确定性回取作者原文，不存模型改写世界观）。 */
        private List<String> bibleUnitIds;
        /** 底稿片段编号对应的作者原文指纹；作者修订后指纹变化即重新筛选。 */
        private String bibleSourceHash;
        /** 本幕经整理核实的阶段目标状态增量（COMPLETED / IN_PROGRESS / SKIPPED）；旧档为 null 时自动回退只读推算。 */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        private List<StageGoalUpdate> stageGoalUpdates;

        public List<ArcProgress> progressOrEmpty() {
            return progress == null ? List.of() : progress;
        }

        public List<ArcNearSource> nearSourcesOrEmpty() {
            return nearSources == null ? List.of() : nearSources;
        }

        public List<StageGoalUpdate> stageGoalUpdatesOrEmpty() {
            return stageGoalUpdates == null ? List.of() : stageGoalUpdates;
        }
    }

    /** 大纲阶段目标的显式状态增量：由幕末整理按正文实写更新，支持替换字面猜测与跨阶段防卡死。 */
    @Data
    @Builder(toBuilder = true)
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class StageGoalUpdate {
        /** 所属大纲段键，如 "1-45" */
        private String stageKey;
        /** 对应的阶段目标原文短语 */
        private String goal;
        /** COMPLETED / IN_PROGRESS / SKIPPED */
        private String status;
        /** 状态确立章号 */
        private Integer chapterNo;
        /** 简短实写依据或替代路径说明 */
        private String evidence;
    }

    /** 上一幕留下的原文段落位置；跨章时首尾段号分别相对所在章。 */
    @Data
    @Builder(toBuilder = true)
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ArcNearSource {
        private Integer chapterNo;
        private Integer endChapterNo;
        private Integer paragraphStart;
        private Integer paragraphEnd;
    }

    /** 与某段作者构思有关的一次重要实写结果及其出处定位。 */
    @Data
    @Builder(toBuilder = true)
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ArcProgress {
        /** 关联的大纲段引用或作者原文短句 */
        private String outlineRef;
        /** 实际发生了什么（结果性描述） */
        private String outcome;
        /** 证据所在实际章节 */
        private Integer chapterNo;
        private Integer endChapterNo;
        /** 起止段号分别相对来源首章、末章（1 起，闭区间） */
        private Integer paragraphStart;
        private Integer paragraphEnd;
        /** 定稿逐字原文摘录 */
        private String evidence;
    }

    /** 小幕首章保存的当前幕契约与动态设定快照。 */
    @Data
    @Builder(toBuilder = true)
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ArcStart {
        /** 作者大纲段引用（段起止章或原文片段摘要） */
        private String outlineRef;
        /** 当前幕目标 */
        private String goal;
        /** 可观察的结束信号/结果标准 */
        private String resultCriteria;
        /** 参考跨度（章），仅作提示，不作为自动收束依据 */
        private Integer estimatedSpan;
        /** 幕首可选跳时：距上章末的天数偏移（0/空=不跳） */
        private Integer entryStartOffsetDays;
        /** 幕首可选跳时的世界内展示时间（明确日期时按公历计算偏移） */
        private String entryTimeText;
        /** 幕首整理出的动态设定事实 */
        private List<BibleFact> bible;

        public List<BibleFact> bibleOrEmpty() {
            return bible == null ? List.of() : bible;
        }
    }

    /** 动态设定表中的一条稳定事实（支持主体/事项归属、生命周期状态、历史值溯源与待核隔离）。 */
    @Data
    @Builder(toBuilder = true)
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class BibleFact {
        public static final String STATUS_ACTIVE = "ACTIVE";
        public static final String STATUS_SUPERSEDED = "SUPERSEDED";
        public static final String STATUS_RESOLVED = "RESOLVED";
        public static final String STATUS_PENDING_REVIEW = "PENDING_REVIEW";

        /** 精确匹配键（旧项无 factId 时原键替换/结束，不做模糊合并） */
        private String key;
        /** 栏目：IDENTITY/HOME/ASSET/RELATION/AGREEMENT/OTHER */
        private String category;
        /** 当前值 */
        private String value;
        /** 确立或最近更新章号 */
        private Integer chapterNo;
        /** 正文逐字依据（可为空，作者确认项可无） */
        private String evidence;
        /** 来源：MODEL / AUTHOR / PROGRAM */
        private String source;
        /** 稳定身份编号（由程序按首次来源章与变更序号分配；旧数据可为空，空时按原键兼容） */
        private String factId;
        /** 事项归属主体（如人物名/家庭/店铺）；旧数据可为空，读取时可由策略确定性推断 */
        private String subject;
        /** 规范事项名（如在读年级/在读学校/常驻住址/职业岗位）；旧数据可为空 */
        private String topic;
        /** 生命周期状态：ACTIVE / SUPERSEDED / RESOLVED / PENDING_REVIEW；旧数据为 null 视为 ACTIVE */
        private String status;
        /** 历次被更替前的旧值记录（旧值退出当前有效记忆后留痕溯源） */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        private List<FactHistoryEntry> previousValues;
        /** 待核状态时指向疑似相关的既有 factId，不覆盖原记录 */
        private String candidateFactId;
        /** 待核原因说明 */
        private String reviewReason;

        public BibleFact(String key, String category, String value, Integer chapterNo, String evidence, String source) {
            this(key, category, value, chapterNo, evidence, source, null);
        }

        public BibleFact(String key, String category, String value, Integer chapterNo, String evidence, String source,
                         String factId) {
            this(key, category, value, chapterNo, evidence, source, factId, null, null, null, null, null, null);
        }

        @com.fasterxml.jackson.annotation.JsonIgnore
        @com.alibaba.fastjson2.annotation.JSONField(serialize = false)
        public boolean isPendingReview() {
            return STATUS_PENDING_REVIEW.equalsIgnoreCase(status);
        }

        @com.fasterxml.jackson.annotation.JsonIgnore
        @com.alibaba.fastjson2.annotation.JSONField(serialize = false)
        public boolean isActive() {
            return status == null || STATUS_ACTIVE.equalsIgnoreCase(status);
        }

        public BibleFact copy() {
            List<FactHistoryEntry> historyCopy = previousValues == null ? null
                    : previousValues.stream().map(e -> e == null ? null
                            : new FactHistoryEntry(e.getValue(), e.getChapterNo(), e.getEvidence())).toList();
            return new BibleFact(key, category, value, chapterNo, evidence, source, factId,
                    subject, topic, status, historyCopy, candidateFactId, reviewReason);
        }
    }

    /** 动态事实被更新前的历史值快照。 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class FactHistoryEntry {
        private String value;
        private Integer chapterNo;
        private String evidence;
    }

    /** 事实变更：SET 替换或新增，END 结束；有 factId 按身份定位，无 factId 按原键兼容。 */
    @Data
    @Builder(toBuilder = true)
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ArcFactChange {
        private String key;
        private String category;
        private String value;
        /** SET / END */
        private String operation;
        private String evidence;
        /** 证据来源起始章号，由程序绑定 */
        private Integer chapterNo;
        /** 目标稳定身份（更新已有无 ID 旧项或新增无 ID 兼容项时为空） */
        private String factId;
        /** 跨章证据结束章号（单章证据为空） */
        private Integer endChapterNo;
        /** 起止段号分别相对来源首章、末章（1 起，闭区间） */
        private Integer paragraphStart;
        private Integer paragraphEnd;
        /** 事项归属主体（可选） */
        private String subject;
        /** 规范事项名（可选） */
        private String topic;
        /** ACTIVE / PENDING_REVIEW / RESOLVED；旧档为 null 视同常规 SET/END */
        private String status;
        /** 待核变更疑似关联的既有 factId */
        private String candidateFactId;
        /** 待核原因 */
        private String reviewReason;

        public ArcFactChange(String key, String category, String value, String operation, String evidence,
                             Integer chapterNo) {
            this(key, category, value, operation, evidence, chapterNo, null, null, null, null);
        }

        public ArcFactChange(String key, String category, String value, String operation, String evidence,
                             Integer chapterNo, String factId, Integer endChapterNo,
                             Integer paragraphStart, Integer paragraphEnd) {
            this(key, category, value, operation, evidence, chapterNo, factId, endChapterNo, paragraphStart, paragraphEnd,
                    null, null, null, null, null);
        }
    }

    /**
     * 三账本归属：挂起层（pendingFacts）是三本账混合后的扁平列表，
     * 裁决入账时必须知道该条原本属于哪一本，否则救回的事实会写错账。
     */
    public enum AccountKind {
        CHARACTER("character"),
        ITEM("item"),
        FACTION("faction");

        private final String code;

        AccountKind(String code) {
            this.code = code;
        }

        public String getCode() {
            return code;
        }
    }

    /**
     * 通用状态条目：摘要模型输出载体，角色/物品/势力三账本共用
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class StateEntry {
        // 名称（角色名/物品名/势力名）
        private String name;
        // 本章结束时的当前状态（伤势/修为/位置/持有物/动向等）
        private String status;
        // 支持该状态的正文原句片段（≤50 字）：经 EvidenceMatch 分档命中校验，表述差异
        // （归一化/省略号截断/短语覆盖/跨章引用/单短语锚定）可正常入账，完全无法在正文定位者
        // 转入 pendingFacts 隔离；缺省（降级路径/模型未遵从）沿用旧规则直接入账
        private String evidence;
        // 证据档位（EvidenceMatch.Tier.code）：①被隔离条目填逐出档（phrase-partial 值得裁决、
        // no-match 优先级最低），供裁决层分流；②放宽留痕档（spread / anchored）入账时也填，
        // 供观测层统计放宽档占账本比例
        private String evidenceTier;
        // 来源账本（AccountKind.code）：仅被隔离条目填充，供裁决层把救回的事实写回原账本
        private String sourceAccount;
        /** 已定位的叙述层次、归属和原文上下文。历史记录可缺省。 */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private EvidenceSupport evidenceSupport;

        /**
         * 兼容构造器：evidenceTier / sourceAccount 由证据校验与裁决层回填，构造时无需提供。
         * 保留旧三元签名，避免既有调用点随字段新增而失效
         */
        public StateEntry(String name, String status, String evidence) {
            this(name, status, evidence, null, null, null);
        }

        public StateEntry(String name, String status, String evidence, String evidenceTier, String sourceAccount) {
            this(name, status, evidence, evidenceTier, sourceAccount, null);
        }
    }

    /** 配角在本章的观察轨迹；不是人物权威状态增量，五个观察字段均可缺省。 */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CharacterBeat {
        private String name;
        private String goal;
        private String decision;
        private String consequence;
        private String relationshipChange;
        private String nextIntent;
        // 旧共享引文仅用于阅读旧观察，不能证明五个字段。
        private String evidence;
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private Integer schemaVersion;
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private java.util.Map<BeatField, BeatFieldSupport> support;
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private java.util.Map<BeatField, PendingBeatField> pendingFields;
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private Integer chapterNo;
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private String manuscriptHash;

        /** 旧七参签名与 support 缺省的 JSON/hash 形态保持不变。 */
        public CharacterBeat(String name, String goal, String decision, String consequence,
                             String relationshipChange, String nextIntent, String evidence) {
            this.name = name;
            this.goal = goal;
            this.decision = decision;
            this.consequence = consequence;
            this.relationshipChange = relationshipChange;
            this.nextIntent = nextIntent;
            this.evidence = evidence;
        }
    }

    public enum BeatField { goal, decision, consequence, relationshipChange, nextIntent }
    public enum BeatAttribution { OBSERVABLE, DIRECT_STATEMENT, INTERPRETATION, REPORTED, HYPOTHETICAL, AMBIGUOUS }

    /** 原句/上下文均为连续正文；位置与 verification 只记录定位检查，不代表语义证明。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record BeatFieldSupport(BeatAttribution attribution, String quote, String context,
                                   List<BeatEffectRef> effectRefs, Integer quoteStart, Integer quoteEnd,
                                   String verification) {
        public BeatFieldSupport {
            if (effectRefs != null) effectRefs = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(effectRefs));
        }
        public BeatFieldSupport(BeatAttribution attribution, String quote, String context, List<BeatEffectRef> effectRefs) {
            this(attribution, quote, context, effectRefs, null, null, null);
        }
    }

    public record BeatEffectRef(String effectId, Integer chapterNo, String manuscriptHash) { }
    public record PendingBeatField(String value, BeatFieldSupport support, String reason) { }

    public record ForeshadowResolutionClaim(String foreshadowId, String content, String quote) { }

    /**
     * 伏笔种子条目：新埋伏笔 + 埋设处原文引用 + 主线重要度，供伏笔账回灌与动态权重打分
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SeedEntry {
        // 伏笔描述（与 foreshadowingNew 中对应条目一致）
        private String content;
        // 埋设处正文原文引用（≤80 字）；经子串校验，编造/漂移则为 null
        private String excerpt;

        /**
         * **伏笔稳定 ID**：格式 {@code F{埋设章号}-{本章序号}}，如 {@code F7-2}。
         *
         * 为什么需要它：仅靠文本匹配关联伏笔时，摘要措辞与登记原文不一致会导致
         * 已兑现事项无法识别；稳定 ID 将语义判定与记账身份分离。
         *
         * 为什么由机械层分配、不由模型填写：ID 是记账凭据，模型的职责是语义判断
         * （这是不是伏笔、算不算已兑现），记账归机械层。模型只需在回收时**回抄 ID**
         * （选择题远比复述题可靠），机械层做集合差集即可，零模糊匹配。
         *
         * 兼容性：老数据为 null——所有消费端在 ID 缺失时回退到既有文本匹配，
         * 行为与引入前完全一致（与 {@code resolvable}/{@code scheduledPayoffChapter} 同款约定）。
         */
        private String foreshadowId;

        // 埋设时评估的主线重要度（1-5）：1=路人闲聊/氛围点缀，2=装备/支线，3=势力/地图级布局，
        // 4=重大转折/关系变化，5=主线核心/生死攸关；老数据为 null，打分时按默认档处理
        private Integer importance;
        // 谜底/答案关键词（3-8 条，≤20 字）：揭示前任何章节的正文严禁出现这些词——
        // 机械层逐字拦截 + 审校判变相泄露，揭示章按计划关键事件豁免；老数据为 null，天然兼容
        private List<String> payoffHints;

        /**
         * **是否承担"兑现义务"**——用于把"要养/要收的伏笔"与
         * "人物状态、氛围点缀、当时的事实陈述"分开。
         *
         * 状态与氛围条目没有后续兑现义务，混入伏笔统计会扩大在途数量并污染寿命指标。
         * Boolean 将是否需要兑现与 importance 的重要程度分开，避免用多级刻度代替分类。
         *
         * 取值语义：
         *
         *   · {@code TRUE} —— 有人承诺/约定，或出现了未解释的物件/信息，后续**必须**收束（兑现或明确弃置）；
         *   · {@code FALSE} —— 人物状态判断、氛围描写、当时的事实陈述，不承担兑现义务；
         *       不计入伏笔寿命指标与在途统计；
         *   · {@code null} —— 老数据或模型未判定。指标侧**单独统计"未标注占比"**，
         *       不计入寿命样本（避免旧数据继续污染），用占比观测判断模型是否在漏标。
         *
         */
        private Boolean resolvable;

        /**
         * **计划回收章**，由排期表回填。
         *
         * 由记忆层在**埋设章**机械回填：把本章新埋 seed 与排期表中 {@code plantChapter} 落在此章
         * （窗口 ±2）的条目匹配，命中则写入。模型不填——兑现时机是长视野决策。
         *
         * 下游消费：清账候选过滤（未到期的排期线不进清账）、漏收指标 {@code foreshadowMissed}。
         * {@code null} = 未排期（老数据/自由萌发）——此时所有消费端行为与引入该字段前**完全一致**。
         */
        private Integer scheduledPayoffChapter;

        /** 命中的待埋排期稳定编号（如 S1-2），由摘要模型回抄或灰区裁决回填；自由新伏笔/老数据为 null */
        private String scheduleId;

        /** 三参便利构造器（老 schema：无谜底关键词），兼容既有调用点 */
        public SeedEntry(String content, String excerpt, Integer importance) {
            this.content = content;
            this.excerpt = excerpt;
            this.importance = importance;
        }

        /** 是否计入伏笔寿命统计：只有**明确声明承担兑现义务**的条目才计入 */
        public boolean countedForSpan() {
            return Boolean.TRUE.equals(resolvable);
        }
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ConsistencyFact {
        // TIMELINE / INJURY / TERM / NUMBER
        private String type;
        private String subject;
        private String value;
        private String scope;
        private String evidence;
        // 证据档位（EvidenceMatch.Tier.code）：被隔离条目填逐出档供裁决层分流；放宽留痕档
        // （spread / anchored）入账时也填，供观测层统计
        private String evidenceTier;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private EvidenceSupport evidenceSupport;

        /**
         * 兼容构造器：evidenceTier 由证据校验回填，构造时无需提供。
         * 保留旧五元签名，避免既有调用点随字段新增而失效
         */
        public ConsistencyFact(String type, String subject, String value, String scope, String evidence) {
            this(type, subject, value, scope, evidence, null, null);
        }

        public ConsistencyFact(String type, String subject, String value, String scope, String evidence,
                               String evidenceTier) {
            this(type, subject, value, scope, evidence, evidenceTier, null);
        }
    }

    /** 截至本章末的覆盖式状态快照：人机皆可读，已完结事项移出归档，人物近况按人名覆盖刷新。 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class StoryStateSnapshot {
        /** 长期核心档案受控 5 类目（全题材通用，置顶渲染防截断） */
        public static final List<String> DURABLE_CATEGORIES = List.of(
                "IDENTITY", "BASE", "RESOURCE", "CAPABILITY", "BOND");
        public static final int MAX_DURABLE_PER_CATEGORY = 4;
        public static final int MAX_DURABLE_TOTAL = 12;

        private String currentTime;
        private String currentPlace;
        /** 长期核心档案（身份/据点/核心资产/核心能力/核心羁绊）：跨章永久继承，独立物理分层防被近期琐事挤出 */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private List<DurableFact> durableFacts;
        private List<OpenThread> openThreads;
        private List<String> resolvedMilestones;
        private List<String> knownFacts;
        private List<CharacterSnapshot> characterSnapshots;
        /** 可选：当本章自身未产生有效状态快照、仅携带继承底板时，记录该底板事实的真实来源章；正常本章产出可为 null 或等于本章号 */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private Integer snapshotSourceChapter;
        /** 可选：true 表示本章降级或模型未产出有效快照，仅承载已确认长期事实与可靠时钟，不包含本章新确认的人物动作/临时待办/知情范围 */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private Boolean carriedOnly;

        @Data
        @Builder
        @NoArgsConstructor
        @AllArgsConstructor
        public static class DurableFact {
            private String category;
            private String key;
            private String value;
            @JsonInclude(JsonInclude.Include.NON_NULL)
            private Integer updatedChapter;
            @JsonInclude(JsonInclude.Include.NON_NULL)
            private Boolean obsolete;
        }

        @Data
        @Builder
        @NoArgsConstructor
        @AllArgsConstructor
        public static class OpenThread {
            private String title;
            private String status;
            /** 纯客观起始章号（由程序自动继承维护，只供规划与写手了解跨度，不作机械硬拦截） */
            private Integer startedChapter;
        }

        @Data
        @Builder
        @NoArgsConstructor
        @AllArgsConstructor
        public static class CharacterSnapshot {
            private String name;
            private String state;
            private String knows;
        }

        @com.fasterxml.jackson.annotation.JsonIgnore
        @com.alibaba.fastjson2.annotation.JSONField(serialize = false)
        public boolean isCarriedOnly() {
            return Boolean.TRUE.equals(carriedOnly);
        }

        @com.fasterxml.jackson.annotation.JsonIgnore
        @com.alibaba.fastjson2.annotation.JSONField(serialize = false)
        public boolean hasConfirmedFullSnapshot() {
            return !isCarriedOnly() && hasSubstantiveContent();
        }

        @com.fasterxml.jackson.annotation.JsonIgnore
        @com.alibaba.fastjson2.annotation.JSONField(serialize = false)
        public boolean hasSubstantiveContent() {
            return (durableFacts != null && !durableFacts.isEmpty())
                    || (openThreads != null && !openThreads.isEmpty())
                    || (resolvedMilestones != null && !resolvedMilestones.isEmpty())
                    || (knownFacts != null && !knownFacts.isEmpty())
                    || (characterSnapshots != null && !characterSnapshots.isEmpty());
        }

        @com.fasterxml.jackson.annotation.JsonIgnore
        @com.alibaba.fastjson2.annotation.JSONField(serialize = false)
        public boolean hasContent() {
            return org.apache.commons.lang3.StringUtils.isNotBlank(currentTime)
                    || org.apache.commons.lang3.StringUtils.isNotBlank(currentPlace)
                    || hasSubstantiveContent();
        }

        public String render(int throughChapter, java.util.Collection<String> focusCast, boolean includeSpan) {
            return render(throughChapter, focusCast, includeSpan, true);
        }

        public String render(int throughChapter, java.util.Collection<String> focusCast,
                             boolean includeSpan, boolean includeOffstageCast) {
            StringBuilder sb = new StringBuilder();
            sb.append("【当前故事状态（截至第 ").append(throughChapter).append(" 章）】\n");
            if (org.apache.commons.lang3.StringUtils.isNotBlank(currentTime)
                    || org.apache.commons.lang3.StringUtils.isNotBlank(currentPlace)) {
                sb.append("- 当前时地：")
                        .append(org.apache.commons.lang3.StringUtils.defaultIfBlank(currentTime, "沿用上章"))
                        .append("｜")
                        .append(org.apache.commons.lang3.StringUtils.defaultIfBlank(currentPlace, "沿用上章"))
                        .append('\n');
            }
            if (durableFacts != null && !durableFacts.isEmpty()) {
                List<DurableFact> renderedDurable = selectDurableFactsForRender(durableFacts, focusCast);
                if (!renderedDurable.isEmpty()) {
                    sb.append("【长期核心档案】\n");
                    for (DurableFact df : renderedDurable) {
                        sb.append("- [").append(df.getCategory()).append("] ")
                                .append(df.getKey().trim()).append("：")
                                .append(df.getValue().trim()).append('\n');
                    }
                }
            }
            if (openThreads != null && !openThreads.isEmpty()) {
                sb.append("【未决事项】\n");
                for (OpenThread t : openThreads) {
                    if (t == null || org.apache.commons.lang3.StringUtils.isBlank(t.getTitle())) continue;
                    sb.append("- ").append(t.getTitle().trim());
                    if (includeSpan && t.getStartedChapter() != null && t.getStartedChapter() > 0) {
                        int span = Math.max(1, throughChapter - t.getStartedChapter() + 1);
                        sb.append("（第").append(t.getStartedChapter()).append("章起，已跨").append(span).append("章）");
                    }
                    if (org.apache.commons.lang3.StringUtils.isNotBlank(t.getStatus())) {
                        sb.append("：").append(t.getStatus().trim());
                    }
                    sb.append('\n');
                }
            }
            if (knownFacts != null && !knownFacts.isEmpty()) {
                sb.append("【已知事实与说法归属（数字、材质、约定与关系保持前后一致）】\n");
                // 读取侧保护：兼容旧存档中的超长快照，最多渲染 20 条；超限时优先保留与未决事项/出场人物相关的事实，再按新近补齐
                List<String> selectedFacts = selectRelevantFacts(knownFacts, openThreads, focusCast, 20);
                for (String fact : selectedFacts) {
                    if (org.apache.commons.lang3.StringUtils.isNotBlank(fact)) {
                        sb.append("- ").append(fact.trim()).append('\n');
                    }
                }
            }
            if (characterSnapshots != null && !characterSnapshots.isEmpty()) {
                java.util.Set<String> focus = new java.util.LinkedHashSet<>();
                if (focusCast != null) {
                    focusCast.stream().filter(org.apache.commons.lang3.StringUtils::isNotBlank)
                            .map(String::trim).forEach(focus::add);
                }
                List<CharacterSnapshot> ordered = new java.util.ArrayList<>();
                if (focus.isEmpty()) {
                    ordered.addAll(characterSnapshots);
                } else {
                    characterSnapshots.stream().filter(c -> c != null && focus.contains(org.apache.commons.lang3.StringUtils.trimToEmpty(c.getName()))).forEach(ordered::add);
                    if (includeOffstageCast) {
                        characterSnapshots.stream().filter(c -> c != null && !focus.contains(org.apache.commons.lang3.StringUtils.trimToEmpty(c.getName()))).limit(4).forEach(ordered::add);
                    }
                }
                if (!ordered.isEmpty()) {
                    sb.append("【人物此刻近况与信息边界】\n");
                    for (CharacterSnapshot c : ordered) {
                        if (c == null || org.apache.commons.lang3.StringUtils.isBlank(c.getName())
                                || org.apache.commons.lang3.StringUtils.isBlank(c.getState())) continue;
                        sb.append("- ").append(c.getName().trim()).append("：").append(c.getState().trim());
                        if (org.apache.commons.lang3.StringUtils.isNotBlank(c.getKnows())) {
                            sb.append("（知情范围：").append(c.getKnows().trim()).append("）");
                        }
                        sb.append('\n');
                    }
                }
            }
            if (resolvedMilestones != null && !resolvedMilestones.isEmpty()) {
                sb.append("【近期刚完结的大事（已翻篇，不重演）】\n");
                int from = Math.max(0, resolvedMilestones.size() - 8);
                for (int i = from; i < resolvedMilestones.size(); i++) {
                    String m = resolvedMilestones.get(i);
                    if (org.apache.commons.lang3.StringUtils.isNotBlank(m)) sb.append("- ").append(m.trim()).append('\n');
                }
            }
            return sb.toString().trim();
        }

        public static List<DurableFact> selectDurableFactsForRender(List<DurableFact> facts) {
            return selectDurableFactsForRender(facts, null);
        }

        public static List<DurableFact> selectDurableFactsForRender(
                List<DurableFact> facts, java.util.Collection<String> focusCast) {
            if (facts == null || facts.isEmpty()) {
                return List.of();
            }
            java.util.Set<String> focusNames = new java.util.LinkedHashSet<>();
            if (focusCast != null) {
                for (String name : focusCast) {
                    if (org.apache.commons.lang3.StringUtils.isNotBlank(name)) {
                        String trimmed = name.trim();
                        if (trimmed.length() >= 2) {
                            focusNames.add(trimmed);
                        }
                    }
                }
            }
            record IndexedFact(DurableFact fact, int originalIndex, boolean focusMatched, int updatedChapter) {}
            List<IndexedFact> valid = new java.util.ArrayList<>();
            for (int i = 0; i < facts.size(); i++) {
                DurableFact f = facts.get(i);
                if (f == null || Boolean.TRUE.equals(f.getObsolete())
                        || org.apache.commons.lang3.StringUtils.isBlank(f.getKey())
                        || org.apache.commons.lang3.StringUtils.isBlank(f.getValue())) {
                    continue;
                }
                String cat = org.apache.commons.lang3.StringUtils.trimToEmpty(f.getCategory())
                        .toUpperCase(java.util.Locale.ROOT);
                if (!DURABLE_CATEGORIES.contains(cat)) {
                    cat = "IDENTITY";
                }
                String key = f.getKey().trim();
                String value = f.getValue().trim();
                boolean matched = false;
                if (!focusNames.isEmpty()) {
                    for (String name : focusNames) {
                        if (key.contains(name) || value.contains(name)) {
                            matched = true;
                            break;
                        }
                    }
                }
                int updated = f.getUpdatedChapter() == null ? 0 : f.getUpdatedChapter();
                valid.add(new IndexedFact(
                        DurableFact.builder()
                                .category(cat)
                                .key(key)
                                .value(value)
                                .updatedChapter(f.getUpdatedChapter())
                                .build(),
                        i, matched, updated));
            }
            if (valid.isEmpty()) {
                return List.of();
            }
            valid.sort((a, b) -> {
                int cmp = Boolean.compare(b.focusMatched(), a.focusMatched());
                if (cmp != 0) {
                    return cmp;
                }
                cmp = Integer.compare(b.updatedChapter(), a.updatedChapter());
                if (cmp != 0) {
                    return cmp;
                }
                return Integer.compare(b.originalIndex(), a.originalIndex());
            });
            java.util.Map<String, List<DurableFact>> byCat = new java.util.LinkedHashMap<>();
            for (String cat : DURABLE_CATEGORIES) {
                byCat.put(cat, new java.util.ArrayList<>());
            }
            int totalPicked = 0;
            for (IndexedFact item : valid) {
                if (totalPicked >= MAX_DURABLE_TOTAL) {
                    break;
                }
                List<DurableFact> bucket = byCat.get(item.fact().getCategory());
                if (bucket.size() < MAX_DURABLE_PER_CATEGORY) {
                    bucket.add(item.fact());
                    totalPicked++;
                }
            }
            List<DurableFact> result = new java.util.ArrayList<>(totalPicked);
            for (List<DurableFact> bucket : byCat.values()) {
                result.addAll(bucket);
            }
            return result;
        }

        private static List<String> selectRelevantFacts(List<String> facts, List<OpenThread> threads,
                                                        java.util.Collection<String> focusCast, int limit) {
            List<String> cleaned = facts.stream()
                    .filter(org.apache.commons.lang3.StringUtils::isNotBlank)
                    .map(String::trim)
                    .toList();
            if (cleaned.size() <= limit) {
                return cleaned;
            }
            java.util.Set<String> anchors = new java.util.LinkedHashSet<>();
            if (focusCast != null) {
                focusCast.stream().filter(org.apache.commons.lang3.StringUtils::isNotBlank)
                        .map(String::trim).filter(s -> s.length() >= 2).forEach(anchors::add);
            }
            if (threads != null) {
                for (OpenThread t : threads) {
                    if (t != null && org.apache.commons.lang3.StringUtils.isNotBlank(t.getTitle())) {
                        String title = t.getTitle().trim();
                        if (title.length() >= 2) anchors.add(title);
                    }
                }
            }
            java.util.LinkedHashSet<Integer> picked = new java.util.LinkedHashSet<>();
            if (!anchors.isEmpty()) {
                for (int i = cleaned.size() - 1; i >= 0 && picked.size() < limit; i--) {
                    String f = cleaned.get(i);
                    for (String anchor : anchors) {
                        if (f.contains(anchor)) {
                            picked.add(i);
                            break;
                        }
                    }
                }
            }
            for (int i = cleaned.size() - 1; i >= 0 && picked.size() < limit; i--) {
                picked.add(i);
            }
            List<Integer> sortedIdx = new java.util.ArrayList<>(picked);
            java.util.Collections.sort(sortedIdx);
            List<String> result = new java.util.ArrayList<>(sortedIdx.size());
            for (int idx : sortedIdx) {
                result.add(cleaned.get(idx));
            }
            return result;
        }
    }

}
