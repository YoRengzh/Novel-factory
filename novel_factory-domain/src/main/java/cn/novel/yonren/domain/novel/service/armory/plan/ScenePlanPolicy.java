package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.service.armory.narrative.EffectiveRoutePolicy;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.valobj.plan.FactReference;
import cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import com.alibaba.fastjson2.JSON;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** 场景是 v2 唯一权威；本策略不把旧事件转换成场景，也不证明里程碑完成。 */
public final class ScenePlanPolicy {
    private static final Pattern RECOVERY_MARKER_LINE =
            Pattern.compile("(?m)^\\h*【本章回收\\h+F[0-9]+-[0-9]+】\\h*(?:\\R|$)");
    private static final Pattern AUDIT_TOKEN_IN_FORBIDDEN =
            Pattern.compile("\\s*[（(]?(?:factId|hash|chapterNo|evidence)\\s*[:=][^）)\\s]+[）)]?");
    private static final Pattern NEGATED_ACTION_PREFIX =
            Pattern.compile("(?:不得|不再|不要|不可|禁止|严禁|不能|并未|尚未|还没|未|没有|没|并非|拒绝|取消|放弃)$");
    private static final Pattern FOLLOWUP_ACTION_CONTEXT =
            Pattern.compile("核对|核实|核查|查验|查证|检查|确认|回忆|追问|询问|谈及|提起|质疑|质问|补办|补签|核销|盘点|清点");

    // 交付、返还和转交方向不同，动词只负责初筛。后续必须核对正文中的双方身份。
    private record ActionGroup(Pattern action, boolean needsRecipient) {
        ActionGroup(String verbs, boolean needsRecipient) {
            this(Pattern.compile(verbs), needsRecipient);
        }
    }

    private static final List<ActionGroup> ONE_TIME_ACTION_GROUPS = List.of(
            new ActionGroup("交付|交出|递交|送达|交给", true),
            new ActionGroup("转交|移交", true),
            new ActionGroup("交还|归还|退还", true),
            new ActionGroup("签署|签字|签约", false),
            new ActionGroup("签收", false),
            new ActionGroup("签批", false),
            new ActionGroup("盖章", false),
            new ActionGroup("销毁|撕毁|烧毁|焚毁", false),
            new ActionGroup("作废|注销", false),
            new ActionGroup("公开|披露|公布|揭晓|揭穿|宣读", false),
            new ActionGroup("告知", true));

    public record CompletedActionConflict(String subject, String verifiedStatus, String conflictingStepAction,
                                          String sceneId, int stepIndex, String stepHash, FactReference source) {
        public boolean matches(ScenePlan scene, int index, SceneCausality.CausalStep step) {
            return Objects.equals(sceneId, scene.id()) && index == stepIndex
                    && stepHash.equals(ChapterManuscript.digest(JSON.toJSONString(step)));
        }
    }

    private ScenePlanPolicy() {
    }

    /** 仅刷新 v2 兼容视图，不重建场景，保留可选 causality、ID、事实和结果。 */
    public static void normalize(ChapterPlanItemEntity item) {
        if (item == null || !Integer.valueOf(2).equals(item.getSchemaVersion())) {
            return;
        }
        Set<String> characters = new LinkedHashSet<>();
        List<String> events = new ArrayList<>();
        if (item.getScenes() != null) {
            for (ScenePlan scene : item.getScenes()) {
                if (scene == null) {
                    continue;
                }
                for (String character : scene.characters()) {
                    if (StringUtils.isNotBlank(character)) {
                        characters.add(character);
                    }
                }
                StringBuilder event = new StringBuilder();
                event.append(String.join("、", scene.characters().stream()
                        .filter(StringUtils::isNotBlank).toList()));
                event.append("意图：").append(text(scene.intention()));
                if (StringUtils.isNotBlank(scene.resistance())) {
                    event.append("；阻力：").append(scene.resistance());
                }
                if (StringUtils.isNotBlank(scene.outcome())) {
                    event.append("；结果：").append(scene.outcome());
                }
                if (StringUtils.isNotBlank(scene.function())) {
                    event.append("；场景功能：").append(scene.function());
                }
                events.add(event.append("。").toString());
            }
        }
        item.setCharacters(new ArrayList<>(characters));
        item.setKeyEvents(events);
        // ScenePlan 没有对白事实字段；不可凭空推断对白或设置配额。
        item.setDialogueScenes(List.of());
        if (item.getContinuity() != null && StringUtils.isBlank(item.getTimeAdvance())) {
            var continuity = item.getContinuity();
            if (continuity.getMode() == cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ContinuityMode.TIME_SKIP
                    && StringUtils.isNotBlank(continuity.getDisplayTime())) {
                item.setTimeAdvance(continuity.getDisplayTime().trim());
            }
        }
    }

    /** 验证当前计划内 ID 唯一；跨章重复 ID 由批次审批/执行入口结合其他计划校验。 */
    public static List<String> violations(ChapterPlanItemEntity item) {
        List<String> violations = new ArrayList<>();
        if (item == null || !Integer.valueOf(2).equals(item.getSchemaVersion())) {
            violations.add("场景契约版本(schemaVersion=2)缺失或不支持；legacy 仅可读取");
        }
        if (item == null || item.getScenes() == null || item.getScenes().isEmpty()) {
            violations.add("权威场景(scenes)必须非空");
            return violations;
        }
        Set<String> ids = new HashSet<>();
        int index = 0;
        for (ScenePlan scene : item.getScenes()) {
            String at = "scenes[" + index++ + "]";
            if (scene == null) {
                violations.add(at + "场景不能为空");
                continue;
            }
            if (StringUtils.isBlank(scene.id())) {
                violations.add(at + ".id 必须非空");
            } else if (!ids.add(scene.id().trim())) {
                violations.add(at + ".id 重复：" + scene.id());
            }
            if (scene.characters().isEmpty() || scene.characters().stream().anyMatch(StringUtils::isBlank)) {
                violations.add(at + ".characters 必须包含有效人物");
            }
            if (StringUtils.isBlank(scene.intention())) {
                violations.add(at + ".intention 人物意图必须非空");
            }
            if (StringUtils.isBlank(scene.outcome()) && StringUtils.isBlank(scene.function())) {
                violations.add(at + ".outcome 或 function 必须非空");
            }
            if (StringUtils.isBlank(writerOutcome(scene))
                    && (hasRecoveryMarker(scene.function()) || hasRecoveryMarker(scene.outcome()))) {
                violations.add(at + ".outcome 回收登记必须附实际结果");
            }
            if (StringUtils.isBlank(scene.resistance()) && !quietFunction(scene.function())) {
                violations.add(at + ".resistance 推进场景需要阻力或 uncertainty（过渡/消化/余韵可无外部冲突）");
            }
            if (scene.entryStates().stream().anyMatch(fact -> fact == null)) {
                violations.add(at + ".entryStates 不能含空引用");
            }
            if (scene.milestoneRefs().stream().anyMatch(StringUtils::isBlank)) {
                violations.add(at + ".milestoneRefs 不能含空引用");
            }
            for (String violation : SceneCausalityPolicy.violations(scene)) {
                violations.add(at + "." + violation);
            }
        }
        return violations;
    }

    private static boolean quietFunction(String function) {
        String value = text(function).trim().toLowerCase(Locale.ROOT);
        // 功能词可带自由说明，不根据整章章型或任意意图中的“未知”豁免推进场景。
        // 这是结构检查，不声称机械证明意图、阻力或结果在语义上已经充分。
        if (List.of("过渡", "消化", "余韵", "静场").stream().anyMatch(value::startsWith)) {
            return true;
        }
        return List.of("transition", "digestion", "afterglow", "quiet").stream()
                .anyMatch(type -> value.equals(type) || value.startsWith(type + ":")
                        || value.startsWith(type + "：") || value.startsWith(type + " "));
    }

    public static boolean hasRecoveryMarker(String text) {
        return text != null && RECOVERY_MARKER_LINE.matcher(text).find();
    }

    public static String deliveryGuidance(ChapterPlanItemEntity item) {
        var binding = item == null ? null : item.getPlanBinding();
        if (binding == null || binding.requiredDeliveries() == null) return "";
        StringBuilder text = new StringBuilder("场景是建议。可按人物选择改变结果，未发生的结果不能供后续行动使用。保留作者约束与授权路线。");
        for (String required : binding.requiredDeliveries()) {
            if (StringUtils.isNotBlank(required)) text.append("\n本章须交代：").append(required);
        }
        return text.toString();
    }

    /** 伏笔回收登记只留在权威计划；写手只读实质落点，不删同行叙述或对白。 */
    public static String writerOutcome(ScenePlan scene) {
        String outcome = scene == null ? null : scene.outcome();
        if (StringUtils.isEmpty(outcome)) return outcome;
        var marker = RECOVERY_MARKER_LINE.matcher(outcome);
        return marker.find() ? marker.replaceAll("").stripTrailing() : outcome;
    }

    /** 无核验上下文时仍提供场景内容，略过不能证实的事实引用和未投影的戏底。 */
    public static String renderForWriting(ChapterPlanItemEntity item) {
        return renderForWriting(item, Set.of());
    }

    /**
     * 识别本场已核实入场终态（如“物件已交付”）与计划步骤中重演首次动作的冲突。
     */
    public static List<CompletedActionConflict> findCompletedActionConflicts(ScenePlan scene,
                                                                             Set<FactReference> verified) {
        if (scene == null || scene.causality() == null || scene.causality().steps() == null
                || scene.causality().steps().isEmpty() || verified == null || verified.isEmpty()) {
            return List.of();
        }
        List<FactReference> verifiedFacts = collectVerifiedSceneFacts(scene, verified);
        if (verifiedFacts.isEmpty()) {
            return List.of();
        }
        List<CompletedActionConflict> conflicts = new ArrayList<>();
        for (int index = 0; index < scene.causality().steps().size(); index++) {
            var step = scene.causality().steps().get(index);
            FactReference matched = matchCompletedActionFact(step, verifiedFacts);
            if (matched != null) {
                conflicts.add(new CompletedActionConflict(
                        matched.subject().trim(), matched.status().trim(), step.action().trim(),
                        scene.id(), index, ChapterManuscript.digest(JSON.toJSONString(step)), matched));
            }
        }
        return conflicts;
    }

    /**
     * 投影供写手消费的场景步骤：剔除与已核实入场终态冲突的重复首次动作，不改动原计划。
     */
    public static List<SceneCausality.CausalStep> projectWriterSteps(ScenePlan scene, Set<FactReference> verified) {
        if (scene == null || scene.causality() == null || scene.causality().steps() == null) {
            return List.of();
        }
        List<SceneCausality.CausalStep> steps = scene.causality().steps();
        if (steps.isEmpty() || verified == null || verified.isEmpty()) {
            return steps;
        }
        List<FactReference> verifiedFacts = collectVerifiedSceneFacts(scene, verified);
        if (verifiedFacts.isEmpty()) {
            return steps;
        }
        List<SceneCausality.CausalStep> projected = new ArrayList<>(steps.size());
        for (SceneCausality.CausalStep step : steps) {
            if (matchCompletedActionFact(step, verifiedFacts) == null) {
                projected.add(step);
            }
        }
        return List.copyOf(projected);
    }

    /**
     * 投影供写手消费的结构化不可重演边界：汇总显式 {@code forbiddenActions} 与写前消解出的已完成终态约束。
     */
    public static List<String> projectWriterForbiddenActions(ScenePlan scene, Set<FactReference> verified) {
        if (scene == null || scene.causality() == null) {
            return List.of();
        }
        Set<String> result = new LinkedHashSet<>();
        if (scene.causality().forbiddenActions() != null) {
            for (String raw : scene.causality().forbiddenActions()) {
                if (StringUtils.isBlank(raw)) {
                    continue;
                }
                String cleaned = AUDIT_TOKEN_IN_FORBIDDEN.matcher(raw.trim()).replaceAll("").trim();
                if (StringUtils.isNotBlank(cleaned)) {
                    result.add(cleaned);
                }
            }
        }
        for (CompletedActionConflict conflict : findCompletedActionConflicts(scene, verified)) {
            result.add("「" + conflict.subject() + "」已处于「" + conflict.verifiedStatus() + "」，不得重演该动作");
        }
        return List.copyOf(result);
    }

    private static List<FactReference> collectVerifiedSceneFacts(ScenePlan scene, Set<FactReference> verified) {
        List<FactReference> list = new ArrayList<>();
        if (scene.entryStates() != null) {
            for (FactReference fact : scene.entryStates()) {
                if (fact != null && verified.contains(fact)
                        && StringUtils.isNotBlank(fact.subject()) && StringUtils.isNotBlank(fact.status())) {
                    list.add(fact);
                }
            }
        }
        if (scene.causality().constraints() != null) {
            for (FactReference fact : scene.causality().constraints()) {
                if (fact != null && verified.contains(fact)
                        && StringUtils.isNotBlank(fact.subject()) && StringUtils.isNotBlank(fact.status())) {
                    list.add(fact);
                }
            }
        }
        return list;
    }

    private static FactReference matchCompletedActionFact(SceneCausality.CausalStep step,
                                                          List<FactReference> verifiedFacts) {
        if (step == null || StringUtils.isBlank(step.action())) {
            return null;
        }
        String action = step.action().trim();
        for (FactReference fact : verifiedFacts) {
            String subject = fact.subject().trim();
            String status = fact.status().trim();
            if (!action.contains(subject)) {
                continue;
            }
            String evidence = StringUtils.trimToEmpty(fact.evidence());
            String actor = StringUtils.trimToEmpty(step.actor());
            if (actor.isEmpty() || !evidence.contains(subject) || FOLLOWUP_ACTION_CONTEXT.matcher(action).find()
                    || evidence.matches("(?s).*(?:据说|传言|打算|声称|准备|想要|计划|假如|并未|尚未|没有|否认|拒绝).*")) {
                continue;
            }
            for (ActionGroup group : ONE_TIME_ACTION_GROUPS) {
                var state = group.action().matcher(status);
                var verb = group.action().matcher(action);
                var source = group.action().matcher(evidence);
                if (!state.find() || state.start() == 0 || status.charAt(state.start() - 1) != '已'
                        || hasNegationPrefix(status, state.start() - 1)
                        || !verb.find() || hasNegationPrefix(action, verb.start())
                        || !source.find() || hasNegationPrefix(evidence, source.start())) continue;
                String prefix = evidence.substring(0, source.start());
                int actorAt = prefix.lastIndexOf(actor);
                if (actorAt < 0 || prefix.substring(actorAt).matches("(?s).*[，。！？；、：].*")) continue;
                if (group.needsRecipient()) {
                    String recipient = StringUtils.trimToEmpty(step.responder());
                    if (recipient.isEmpty() || recipient.equals(actor)) continue;
                    String target = "(?:给|向|交付|告知|归还|退还|交还|转交|递交|移交|送达)了?" + Pattern.quote(recipient);
                    if (!Pattern.compile(target).matcher(evidence).find()) continue;
                    if (action.contains("给") && !Pattern.compile(target).matcher(action).find()) continue;
                }
                return fact;
            }
        }
        return null;
    }

    private static boolean hasNegationPrefix(String text, int index) {
        String prefix = text.substring(Math.max(0, index - 6), index);
        return NEGATED_ACTION_PREFIX.matcher(prefix).find();
    }

    /** 写作只需场景经过、落点与核实后的前情。旧版无结构化场景时由调用方使用关键事件。 */
    public static String renderForWriting(ChapterPlanItemEntity item, Set<FactReference> verifiedReferences) {
        if (item == null || !Integer.valueOf(2).equals(item.getSchemaVersion()) || item.getScenes() == null
                || item.getScenes().stream().noneMatch(Objects::nonNull)) {
            return "";
        }
        StringBuilder sb = new StringBuilder("\n\n【场景安排】用这些信息安排人物的反应和本场经过。\n");
        String guidance = deliveryGuidance(item);
        if (!guidance.isBlank()) sb.append(guidance).append('\n');
        if (EffectiveRoutePolicy.hasRoute(item)) appendWritingLine(sb, "选择带来的行动", item.getMainLineAdvance());
        int index = 1;
        for (ScenePlan scene : item.getScenes()) {
            if (scene == null) {
                continue;
            }
            sb.append("\n场景 ").append(index++);
            String whereWhen = formatWhereWhen(scene.time(), scene.location());
            if (!whereWhen.isEmpty()) {
                sb.append("（").append(whereWhen).append("，仅作定位，不必在首句报时）");
            }
            sb.append("\n- 在场人物：").append(String.join("、", scene.characters()));
            appendWritingLine(sb, "当下想做的事", scene.intention());
            appendWritingLine(sb, "眼前的阻碍", scene.resistance());
            String outcome = writerOutcome(scene);
            if (StringUtils.isBlank(outcome)) appendWritingLine(sb, "本场作用（结果开放）", scene.function());
            else appendWritingLine(sb, "本场落点", outcome);
            if (StringUtils.isNotBlank(outcome) && quietFunction(scene.function())
                    && !outcome.trim().equals(scene.function().trim())) {
                appendWritingLine(sb, "余味与节奏", scene.function());
            }
            appendWritingFacts(sb, "已证实的前情", scene.entryStates(), verifiedReferences);
            if (scene.causality() != null) {
                appendWritingCausality(sb, scene, verifiedReferences);
                appendWritingFacts(sb, "已证实的限制", scene.causality().constraints(), verifiedReferences);
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    private static void appendWritingCausality(StringBuilder sb, ScenePlan scene, Set<FactReference> verified) {
        SceneCausality causality = scene.causality();
        if (causality.actors() != null) {
            for (var actor : causality.actors()) {
                if (actor != null) {
                    appendWritingLine(sb, StringUtils.defaultIfBlank(actor.character(), "人物") + "此刻相信", actor.belief());
                }
            }
        }
        List<SceneCausality.CausalStep> steps = projectWriterSteps(scene, verified);
        for (var step : steps) {
            if (step == null) continue;
            appendWritingLine(sb, StringUtils.defaultIfBlank(step.actor(), "人物") + "的行动", step.action());
            appendWritingLine(sb, StringUtils.defaultIfBlank(step.responder(), "对方") + "的回应", step.response());
            if (step.choice() != null) {
                appendWritingLine(sb, "放弃的做法", step.choice().foregoneOption());
                appendWritingLine(sb, "这个选择的代价", step.choice().cost());
            }
        }
        List<String> forbidden = projectWriterForbiddenActions(scene, verified);
        if (!forbidden.isEmpty()) {
            appendWritingLine(sb, "不可重演限制", String.join("；", forbidden));
        }
        var terms = causality.terms();
        if (SceneCausalityPolicy.hasTerms(terms)) {
            appendWritingLine(sb, StringUtils.trimToEmpty(terms.offerer()) + "向"
                    + StringUtils.trimToEmpty(terms.receiver()) + "提供", terms.consideration());
            appendWritingLine(sb, "回报", terms.payment());
            appendWritingLine(sb, "验收方式", terms.verificationBy());
            appendWritingLine(sb, "期限", terms.deadline());
            appendWritingLine(sb, "未达约定时", terms.onFailure());
        }
        if (causality.verificationObligations() != null) {
            for (var obligation : causality.verificationObligations()) {
                if (obligation == null) continue;
                sb.append("\n- 本场核验：").append(text(obligation.verifier())).append("核验")
                        .append(text(obligation.subject())).append("的").append(text(obligation.item()));
                appendWritingLine(sb, "判定标准", obligation.criterion());
                appendWritingLine(sb, "结果用于", obligation.resultUse());
                if (StringUtils.isNotBlank(obligation.allowedAlternative())) {
                    appendWritingLine(sb, "已授权替代及条件", obligation.allowedAlternative());
                } else {
                    sb.append("\n- 替代边界：未授权替代，不得换被验主体、项目或标准来宣称已完成。");
                }
            }
        }
    }

    private static void appendWritingFacts(StringBuilder sb, String label, List<FactReference> references,
                                           Set<FactReference> verifiedReferences) {
        if (references == null || verifiedReferences == null || verifiedReferences.isEmpty()) return;
        List<String> facts = references.stream().filter(Objects::nonNull)
                .filter(verifiedReferences::contains)
                .map(fact -> fact.subject().trim() + "：" + fact.status().trim())
                .distinct()
                .toList();
        appendWritingLine(sb, label, String.join("；", facts));
    }

    private static void appendWritingLine(StringBuilder sb, String label, String value) {
        if (StringUtils.isNotBlank(value)) {
            sb.append("\n- ").append(label).append("：").append(value.trim());
        }
    }

    private static String formatWhereWhen(String time, String location) {
        boolean hasTime = StringUtils.isNotBlank(time);
        boolean hasLoc = StringUtils.isNotBlank(location);
        if (hasTime && hasLoc) {
            return time.trim() + " · " + location.trim();
        }
        return hasTime ? time.trim() : (hasLoc ? location.trim() : "");
    }

    /** 完整渲染权威场景，保留 ID 和引用边界，不把入场事实或里程碑引用写成新结果。 */
    public static String render(List<ScenePlan> scenes) {
        return render(scenes, null);
    }

    public static String renderForWritingPreparation(List<ScenePlan> scenes, List<String> unrevealedKeywords) {
        return render(scenes, unrevealedKeywords == null ? List.of() : unrevealedKeywords);
    }

    /**
     * 审校与复核专用的紧凑可读场景契约：保留时间/地点/在场/意图/阻碍/关键步骤/落点与约束语义，
     * 剥离 ActorInput 微操字段、冗余 64 位 manuscriptHash 与整段字段说明书，每章可省 3k~5k 字。
     */
    public static String renderCompact(List<ScenePlan> scenes) {
        return renderCompact(scenes, null);
    }

    /**
     * 带已核验引用过滤的场景契约渲染；{@code verifiedReferences} 非空时仅渲染通过核验的
     * {@code entryStates} 与 {@code constraints}（与写作期保持同源一致，不把已剔除的过期前提呈现给审校）。
     */
    public static String renderCompact(List<ScenePlan> scenes, Set<FactReference> verifiedReferences) {
        if (scenes == null || scenes.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("\n\n【权威场景契约】场景最终交付以意图、行动回应与 outcome/function 为准。\n");
        int index = 1;
        for (ScenePlan scene : scenes) {
            if (scene == null) {
                sb.append("场景 ").append(index++).append("：（无效空场景）\n");
                continue;
            }
            sb.append("场景 ").append(index++).append("｜id：").append(text(scene.id()))
                    .append("（").append(text(scene.time())).append(" · ").append(text(scene.location()))
                    .append("｜在场：").append(scene.characters()).append("）\n")
                    .append("  意图：").append(text(scene.intention()))
                    .append("｜阻碍：").append(text(scene.resistance())).append('\n')
                    .append("  最终结果(outcome)：").append(text(scene.outcome()));
            if (StringUtils.isNotBlank(scene.function())) {
                sb.append("｜作用：").append(scene.function().trim());
            }
            sb.append('\n');
            List<FactReference> visibleEntryStates = verifiedReferences == null
                    ? scene.entryStates()
                    : scene.entryStates().stream().filter(f -> f != null && verifiedReferences.contains(f)).toList();
            if (!visibleEntryStates.isEmpty()) {
                sb.append("  入场前提：");
                for (int i = 0; i < visibleEntryStates.size(); i++) {
                    FactReference fact = visibleEntryStates.get(i);
                    if (i > 0) sb.append("；");
                    sb.append(fact == null ? "空引用"
                            : text(fact.subject()) + "：" + text(fact.status())
                                    + (StringUtils.isNotBlank(fact.evidence()) ? "（" + fact.evidence().trim() + "）" : ""));
                }
                sb.append('\n');
            }
            if (scene.causality() != null) {
                SceneCausality causality = scene.causality();
                if (causality.steps() != null && !causality.steps().isEmpty()) {
                    for (var step : causality.steps()) {
                        if (step == null || StringUtils.isBlank(step.action())) continue;
                        sb.append("  步骤：").append(text(step.actor())).append(" → ").append(step.action().trim());
                        if (StringUtils.isNotBlank(step.response())) {
                            sb.append("｜").append(text(step.responder())).append(" 回应：").append(step.response().trim());
                        }
                        sb.append('\n');
                    }
                }
                if (causality.terms() != null) {
                    var t = causality.terms();
                    sb.append("  约定：").append(text(t.offerer())).append("→").append(text(t.receiver()))
                            .append(" 提供[").append(text(t.consideration())).append("] 回报[")
                            .append(text(t.payment())).append("] 核验[").append(text(t.verificationBy())).append("]\n");
                }
                if (causality.verificationObligations() != null && !causality.verificationObligations().isEmpty()) {
                    for (var v : causality.verificationObligations()) {
                        if (v == null) continue;
                        sb.append("  待证实：").append(text(v.verifier())).append(" 核验 ").append(text(v.subject()))
                                .append("[").append(text(v.item())).append("] 标准[").append(text(v.criterion()))
                                .append("] 影响[").append(text(v.resultUse())).append("]\n");
                    }
                }
                List<FactReference> rawConstraints = causality.constraints() == null ? List.of() : causality.constraints();
                List<FactReference> visibleConstraints = verifiedReferences == null
                        ? rawConstraints
                        : rawConstraints.stream().filter(f -> f != null && verifiedReferences.contains(f)).toList();
                if (!visibleConstraints.isEmpty()) {
                    sb.append("  限制：");
                    for (int i = 0; i < visibleConstraints.size(); i++) {
                        FactReference c = visibleConstraints.get(i);
                        if (i > 0) sb.append("；");
                        sb.append(c == null ? "空引用" : text(c.subject()) + "：" + text(c.status()));
                    }
                    sb.append('\n');
                }
            }
        }
        return sb.toString();
    }

    private static String render(List<ScenePlan> scenes, List<String> unrevealedKeywords) {
        if (scenes == null || scenes.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("\n\n【权威场景契约】场景最终结果以 outcome/function 为准。location/time 是连续性元数据，用于核对场景状态，不要求在首句或第一段显式写出。\n");
        int index = 1;
        for (ScenePlan scene : scenes) {
            if (scene == null) {
                sb.append("场景 ").append(index++).append("：（无效空场景）\n");
                continue;
            }
            sb.append("场景 ").append(index++).append("｜id：").append(text(scene.id()))
                    .append("\n人物：").append(scene.characters())
                    .append("\n意图(intention)：").append(text(scene.intention()))
                    .append("\n阻力(resistance)：").append(text(scene.resistance()))
                    .append("\n最终结果(outcome)：").append(text(unrevealedKeywords == null ? scene.outcome() : writerOutcome(scene)))
                    .append("\n场景功能(function)：").append(text(scene.function()))
                    .append("\n地点(location)：").append(text(scene.location()))
                    .append("\n时间(time)：").append(text(scene.time()))
                    .append("\n入场前提引用(entryStates，待核验，不是本场新结果)：");
            if (scene.entryStates().isEmpty()) {
                sb.append("[]");
            }
            for (int i = 0; i < scene.entryStates().size(); i++) {
                FactReference fact = scene.entryStates().get(i);
                sb.append("\n  entryStates[").append(i).append("]：").append(sourceStatus(fact));
                if (fact == null) {
                    sb.append("（空引用）");
                    continue;
                }
                sb.append("\n  {ledger=").append(text(fact.ledger()))
                        .append(", chapterNo=").append(fact.chapterNo())
                        .append(", manuscriptHash=").append(text(fact.manuscriptHash()))
                        .append(", subject=").append(text(fact.subject()))
                        .append(", status=").append(text(fact.status()))
                        .append(", evidence=").append(text(fact.evidence())).append("}");
            }
            sb.append("\n里程碑引用(milestoneRefs，仅映射待推进目标，不代表已完成)：")
                    .append(scene.milestoneRefs());
            sb.append("\n");
            if (scene.causality() != null) {
                SceneCausality causality = scene.causality();
                if (unrevealedKeywords != null && causality.actors() != null) {
                    var writerActors = causality.actors().stream().map(actor -> actor == null ? null
                            : new SceneCausality.ActorInput(actor.character(), actor.want(), actor.pressure(),
                                    actor.knowledgeRefs(), actor.resources(), actor.belief(), actor.profileRef(),
                                    permittedWriterCue(actor.voiceAndTics(), actor.withheld(), unrevealedKeywords),
                                    permittedWriterCue(actor.tactic(), actor.withheld(), unrevealedKeywords))).toList();
                    causality = new SceneCausality(writerActors, causality.steps(), causality.terms(),
                            causality.constraints(), causality.verificationObligations(), causality.forbiddenActions());
                }
                sb.append("可选因果补充(causality；belief 是角色主观所信，可与事实不符；")
                        .append("knowledgeRefs 是人物事实 ID；requires 同样只引用人物事实 ID；")
                        .append("profileRef 是作者档案的 characterId/revision/contentHash/fields 引用，")
                        .append("不等于人物已知或正文事实，不得放入 knowledgeRefs/requires；")
                        .append("choice 仅为选择语境，已选行动见 action、理由见 because；")
                        .append("冲突、放弃项、代价与关系影响均按实际适用，不要求补齐；")
                        .append("verificationObligations 按 verifier/subject/item/criterion/resultUse 绑定核验任务，")
                        .append("allowedAlternative 仅为已授权替代，缺省不得新增替代规则；核验结果不等于自动成功；")
                        .append("constraints 是待核验约束引用，非本场新结果)：\n")
                        .append(JSON.toJSONString(causality)).append("\n");
                List<FactReference> constraints = causality.constraints();
                if (constraints != null) {
                    for (int i = 0; i < constraints.size(); i++) {
                        sb.append("  causality.constraints[").append(i).append("]：")
                                .append(sourceStatus(constraints.get(i))).append("\n");
                    }
                }
            }
        }
        return sb.toString();
    }

    /** 只把已有场景落点中的短片段投给写手；不是事实，也不新设交付要求。 */
    public static WriterPayoff projectWriterPayoff(ChapterPlanItemEntity item, List<String> unrevealedKeywords) {
        if (item == null || !Integer.valueOf(2).equals(item.getSchemaVersion()) || item.getScenes() == null
                || unrevealedKeywords == null) {
            return null;
        }
        String payoff = StringUtils.stripToNull(item.getChapterPayoff());
        if (payoff == null || payoff.length() > 80 || payoff.lines().count() != 1) {
            return null;
        }
        String guidance = "【本章读者回报】可从本场既有结果或人物反应让读者感到「" + payoff
                + "」；已经呈现就不再解释或复述。仅作写作提示，不是已发生事实或新增交付项。";
        if (permittedWriterCue(guidance, null, unrevealedKeywords) == null) return null;
        var scenes = item.getScenes().stream().filter(Objects::nonNull).toList();
        for (int i = scenes.size() - 1; i >= 0; i--) {
            var scene = scenes.get(i);
            if (StringUtils.contains(writerOutcome(scene), payoff) && !containsWithheldCue(scene.causality(), guidance)) {
                return new WriterPayoff(i + 1, payoff, guidance);
            }
        }
        return null;
    }

    /** 非空场景的 1 基序号，与 LEGACY 写作整理的 scene.number 一致。 */
    public record WriterPayoff(int sceneNumber, String excerpt, String guidance) { }

    /** 写手专用戏底：不依赖自动禁泄词表，保留在场人物、POV 归属与显式隐匿约束检查。 */
    public static String projectWriterSubtext(ScenePlan scene, String trustedPov, List<String> unrevealedKeywords) {
        if (scene == null || StringUtils.isBlank(scene.subtext())) {
            return "";
        }
        List<String> keywords = unrevealedKeywords == null ? List.of() : unrevealedKeywords;
        String[] lines = scene.subtext().strip().split("\\R");
        if (lines.length > 2) {
            return "";
        }
        List<String> cues = new ArrayList<>(lines.length);
        SceneCausality causality = scene.causality();
        for (String line : lines) {
            String[] fields = line.split("｜", -1);
            if (fields.length != 3) continue;
            String kind = fields[0].strip();
            String actor = fields[1].strip();
            String cue = fields[2].strip();
            if (actor.isEmpty() || cue.isEmpty() || !scene.characters().contains(actor)
                    || permittedWriterCue(line, null, keywords) == null
                    || containsWithheldCue(causality, line)) {
                continue;
            }
            if ("内心".equals(kind) && actor.equals(StringUtils.strip(trustedPov))) {
                cues.add(actor + "的盘算：" + cue);
            } else if ("可见".equals(kind) && matchesVisibleStep(causality, actor, cue)) {
                cues.add(actor + "的可见反应：" + cue);
            }
        }
        if (cues.isEmpty()) return "";
        String projected = "台面下心思与信息差：" + String.join("；", cues)
                + "（仅作表演指引，不新增事实或任务，不把规划句子原样写成台词；按各自立场写出真实反应。）";
        return permittedWriterCue(projected, null, keywords) == null ? "" : projected;
    }

    private static boolean matchesVisibleStep(SceneCausality causality, String actor, String cue) {
        return causality != null && causality.steps() != null && causality.steps().stream().filter(Objects::nonNull)
                .anyMatch(step -> (actor.equals(StringUtils.strip(step.actor())) && cue.equals(StringUtils.strip(step.action())))
                        || (actor.equals(StringUtils.strip(step.responder())) && cue.equals(StringUtils.strip(step.response()))));
    }

    private static boolean containsWithheldCue(SceneCausality causality, String line) {
        return causality != null && causality.actors() != null && causality.actors().stream().filter(Objects::nonNull)
                .map(SceneCausality.ActorInput::withheld).filter(StringUtils::isNotBlank)
                .anyMatch(withheld -> line.contains(withheld.strip()));
    }

    public static String permittedWriterCue(String cue, String withheld, List<String> unrevealedKeywords) {
        if (StringUtils.isBlank(cue)
                || StringUtils.isNotBlank(withheld) && cue.contains(withheld.strip())
                || unrevealedKeywords != null && unrevealedKeywords.stream()
                        .filter(StringUtils::isNotBlank).anyMatch(cue::contains)) {
            return null;
        }
        return cue;
    }

    /** 只检查来源形状；字段齐全不证明已与正文或账本核对。 */
    private static String sourceStatus(FactReference fact) {
        if (fact != null && StringUtils.isNotBlank(fact.ledger())
                && fact.chapterNo() != null && fact.chapterNo() > 0
                && fact.manuscriptHash() != null && fact.manuscriptHash().matches("[0-9a-fA-F]{64}")
                && StringUtils.isNotBlank(fact.subject()) && StringUtils.isNotBlank(fact.status())
                && StringUtils.isNotBlank(fact.evidence())) {
            return "来源字段齐全，仍须与可信来源核对；字段齐全不等于已核验。";
        }
        return "来源缺失或不完整：未核验描述，不得仅凭此条认定既成事实或已具备能力。";
    }

    private static String text(String value) {
        return StringUtils.defaultString(value);
    }
    /** 只裁剪本版被撤权的用途。计划原件和独立步骤保留，受影响场景的落点留给正文建立。 */
    public static ChapterPlanItemEntity restrictForWriting(ChapterPlanItemEntity item, Set<String> sites,
                                                            Set<String> blockedSteps, Set<FactReference> allowed) {
        if (sites.isEmpty() || item.getScenes() == null) return copyWithScenes(item, item.getScenes());
        var scenes = new ArrayList<ScenePlan>();
        for (var scene : item.getScenes()) {
            String prefix = "s" + (scenes.size() + 1) + ".";
            boolean affected = sites.stream().anyMatch(key -> key.startsWith(prefix));
            if (scene == null) {
                scenes.add(null);
                continue;
            }
            var causal = scene.causality();
            if (causal != null) {
                var steps = causal.steps();
                if (affected && steps != null) {
                    var kept = new ArrayList<SceneCausality.CausalStep>();
                    for (int i = 0; i < steps.size(); i++) {
                        var step = steps.get(i);
                        String key = prefix + (i + 1);
                        if (step == null || blockedSteps.contains(key + "a")) continue;
                        kept.add(blockedSteps.contains(key + "r")
                                ? new SceneCausality.CausalStep(step.actor(), step.action(), null, null, null, step.requires())
                                : step);
                    }
                    steps = kept;
                }
                causal = new SceneCausality(causal.actors(), steps, affected ? null : causal.terms(),
                        causal.constraints() == null ? null : causal.constraints().stream().filter(allowed::contains).toList(),
                        causal.verificationObligations(), causal.forbiddenActions());
            }
            scenes.add(new ScenePlan(scene.id(), scene.characters(), sites.contains(prefix + "intent") ? null : scene.intention(),
                    scene.resistance(), scene.entryStates().stream().filter(allowed::contains).toList(),
                    affected ? null : scene.outcome(), affected ? "本场结果开放，必要条件可由正文建立，未成立时保留尝试或疑问。" : scene.function(),
                    scene.milestoneRefs(), scene.location(), scene.time(), causal, affected ? null : scene.subtext(), scene.recall()));
        }
        var projected = copyWithScenes(item, scenes);
        normalize(projected);
        if (sites.contains("goal")) projected.setGoal(null);
        if (sites.contains("payoff")) projected.setChapterPayoff(null);
        if (sites.contains("ending")) projected.setEndingHook(null);
        return projected;
    }

    public static ChapterPlanItemEntity copyWithScenes(ChapterPlanItemEntity src, List<ScenePlan> scenes) {
        return new ChapterPlanItemEntity(
                src.getChapterNo(),
                src.getTitle(),
                src.getGoal(),
                src.getCharacters() == null ? null : new ArrayList<>(src.getCharacters()),
                src.getKeyEvents() == null ? null : new ArrayList<>(src.getKeyEvents()),
                src.getDialogueScenes() == null ? null : new ArrayList<>(src.getDialogueScenes()),
                src.getEndingHook(),
                src.getTimeAdvance(),
                src.getChapterType(),
                src.getSuspenseBeat(),
                src.getMainLineAdvance(),
                src.getSchemaVersion(),
                scenes == null ? null : new ArrayList<>(scenes),
                src.getContinuity(),
                src.getChapterPayoff(),
                src.getPlanBinding());
    }


}
