package cn.novel.yonren.domain.novel.model.valobj.plan;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 可选的场景因果补充，不是每场必填的冲突、交易、对白或转折模板。
 * null/空集合表示未声明；仅保存调用方提供的内容，不补造动机、回应或条件。
 * 角色认知与世界事实分开：belief 允许误信，knowledgeRefs 引用人物事实 ID，
 * constraints 才是交给事实验收策略核验的 FactReference，不能按主体合并为角色认知。
 * profileRef 只引用作者人物档案的指定版本/字段，不证明人物已经知道、承诺或完成任何事。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record SceneCausality(List<ActorInput> actors, List<CausalStep> steps,
                             Terms terms, List<FactReference> constraints,
                             List<VerificationObligation> verificationObligations,
                             List<String> forbiddenActions, List<LocalUse> localUses) {

    /** 只标出后步实际消费的本章来源，excerpt 用于定位原字段，不是新增事实。 */
    public record LocalUse(String at, String from, String excerpt, boolean past) {}

    public SceneCausality(List<ActorInput> actors, List<CausalStep> steps,
                          Terms terms, List<FactReference> constraints,
                          List<VerificationObligation> verificationObligations, List<String> forbiddenActions) {
        this(actors, steps, terms, constraints, verificationObligations, forbiddenActions, null);
    }


    public SceneCausality withConstraints(List<FactReference> resolved) {
        return new SceneCausality(actors, steps, terms, resolved, verificationObligations, forbiddenActions, localUses);
    }

    /** 兼容旧计划和调用方；普通场景不自动添加核验义务与禁演约束。 */
    public SceneCausality(List<ActorInput> actors, List<CausalStep> steps,
                          Terms terms, List<FactReference> constraints) {
        this(actors, steps, terms, constraints, null, null);
    }

    /** 兼容五参构造器；不改变既有计划的 JSON 序列化和哈希。 */
    public SceneCausality(List<ActorInput> actors, List<CausalStep> steps,
                          Terms terms, List<FactReference> constraints,
                          List<VerificationObligation> verificationObligations) {
        this(actors, steps, terms, constraints, verificationObligations, null);
    }

    public SceneCausality {
        actors = optionalList(actors);
        steps = optionalList(steps);
        constraints = optionalList(constraints);
        verificationObligations = optionalList(verificationObligations);
        forbiddenActions = optionalList(forbiddenActions);
        localUses = optionalList(localUses);
    }

    /**
     * knowledgeRefs 是 P1 提供的确定性人物事实 ID，不是按 subject 唯一的世界状态引用。
     * belief 是角色主观所信，即使错误也不自动构成世界事实矛盾。
     * withheld 供规划和审校理解隐情。写手只在 voiceAndTics 或 tactic 接收本场可见的表现。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ActorInput(String character, String want, String pressure,
                             List<String> knowledgeRefs, List<String> resources, String belief,
                             ProfileRef profileRef, String voiceAndTics, String tactic, String withheld) {
        public ActorInput(String character, String want, String pressure,
                          List<String> knowledgeRefs, List<String> resources) {
            this(character, want, pressure, knowledgeRefs, resources, null, null, null, null, null);
        }

        public ActorInput(String character, String want, String pressure,
                          List<String> knowledgeRefs, List<String> resources, String belief) {
            this(character, want, pressure, knowledgeRefs, resources, belief, null, null, null, null);
        }

        public ActorInput(String character, String want, String pressure,
                          List<String> knowledgeRefs, List<String> resources, String belief,
                          ProfileRef profileRef) {
            this(character, want, pressure, knowledgeRefs, resources, belief, profileRef, null, null, null);
        }

        public ActorInput(String character, String want, String pressure,
                          List<String> knowledgeRefs, List<String> resources, String belief,
                          String voiceAndTics, String tactic) {
            this(character, want, pressure, knowledgeRefs, resources, belief, null, voiceAndTics, tactic, null);
        }

        public ActorInput(String character, String want, String pressure,
                          List<String> knowledgeRefs, List<String> resources, String belief,
                          ProfileRef profileRef, String voiceAndTics, String tactic) {
            this(character, want, pressure, knowledgeRefs, resources, belief, profileRef, voiceAndTics, tactic, null);
        }

        public ActorInput {
            knowledgeRefs = optionalList(knowledgeRefs);
            resources = optionalList(resources);
        }
    }

    /** 作者档案引用；revision/contentHash 固定版本，fields 只指向该版本里明确使用的字段。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ProfileRef(String characterId, String revision, String contentHash, List<String> fields) {
        public ProfileRef {
            fields = optionalList(fields);
        }
    }

    /** 可只有一个人的行动；回应、原因与前置条件均不构成填写配额。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CausalStep(String actor, String action, String responder, String response,
                             String because, List<String> requires, Choice choice,
                             List<Integer> actionUses, List<Integer> responseUses) {
        /** 两个 uses 分别指向本场 constraints 的序号（从 1 起），缺省表示未标注。requires 仍是人物事实 ID。 */
        public CausalStep(String actor, String action, String responder, String response,
                          String because, List<String> requires, Choice choice) {
            this(actor, action, responder, response, because, requires, choice, null, null);
        }

        public CausalStep(String actor, String action, String responder, String response,
                          String because, List<String> requires) {
            this(actor, action, responder, response, because, requires, null);
        }

        public CausalStep {
            requires = optionalList(requires);
            actionUses = optionalList(actionUses);
            responseUses = optionalList(responseUses);
        }
    }

    /** 可选的选择语境；已选行动仍在 action，理由仍在 because，不强制冲突、放弃项或代价。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Choice(String valueConflict, String foregoneOption, String cost,
                         String expectedRelationshipImpact) {
    }

    /**
     * 仅在场景实际声明交换时使用；无偿也可明示为无偿，不凭空追加代价。
     * verificationBy 是核验主体/方式说明，deadline/onFailure 可不适用，不要求即时交易填写。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Terms(String offerer, String receiver, String consideration, String payment,
                        String verificationBy, String deadline, String onFailure) {
    }

    /**
     * 仅在本场确有核验任务时声明。verifier 核验 subject 的 item，按 criterion 判定，
     * resultUse 说明结果如何影响本场决定；失败、未完成也可作为计划的合法结果。
     * allowedAlternative 只记录作者/既定规则明确授权的替代及条件，null 不授予任何替代权。
     * 此项不是历史事实引用，也不要求交易；允许自验，不要求每场增加核验。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record VerificationObligation(String verifier, String subject, String item, String criterion,
                                         String resultUse, String allowedAlternative) {
    }

    private static <T> List<T> optionalList(List<T> values) {
        // 保留 absence 和非法 null 元素，后者由纯 policy 按位置报错，不在读取时丢弃。
        return values == null ? null : Collections.unmodifiableList(new ArrayList<>(values));
    }
}
