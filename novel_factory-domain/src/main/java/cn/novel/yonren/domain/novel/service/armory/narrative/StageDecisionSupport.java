package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.config.StoryProperties.NarrativeProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.narrative.*;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.*;
import java.util.regex.Pattern;

/** 目标契约的兼容适配及正文核验。规划输出不能签发执行凭据。 */
@Slf4j
public final class StageDecisionSupport {
    private StageDecisionSupport() {}

    public static final String PROMPT = """

            请在上方 JSON 根对象中同步输出顶层字段 "stageObjective"（与 carriedTasks 同级）。只写本阶段可观察的选择及其代价，允许失败后交接：
            "stageObjective":{"question":"本阶段需要回答的核心问题","conditions":[
            {"conditionId":"A","kind":"REQUIRED_STATE","description":"正式稿可验证条件"},
            {"conditionId":"B","kind":"REQUIRED_STATE","description":"明确拒绝/暂停核实等其他合法结果"}],
            "routes":[
            {"routeId":"R1","label":"路线1名称","requiredConditionIds":["A"],"nextTarget":"下一章具体行动","failureRoute":false,"compatibleWithAuthorLocks":true},
            {"routeId":"R2","label":"路线2名称","requiredConditionIds":["B"],"nextTarget":"失败或改道后谁承担代价并采取何种行动","failureRoute":true,"compatibleWithAuthorLocks":true}],
            "requiredPayoffIds":[],"entryConditions":[]}
            只提供作者设定内可选的路线。作者硬条件用 AUTHOR_LOCK，必须承担的后果用 REQUIRED_PAYOFF。
            requiredPayoffIds 与后继入口 entryConditions 只填已列出的条件编号，路线间共享。
            每条路线须写出独立观察条件，nextTarget 明确谁知道什么、谁承担代价并将采取何种行动。
            可用全角竖线「｜」分隔交接后连续两章的具体行动。路线标签逐字使用作者允许的路线名称。
            需要补足的代价写进对应条件描述，指明谁知情和谁负责。
            不填客观核验结果、执行版本或审批记录。
            """;

    public static boolean applying(NarrativeProperties p) {
        return p != null && p.getMode() == NarrativeProperties.Mode.APPLY
                && p.getStageTransition() == NarrativeProperties.StageTransitionMode.APPLY
                && p.getMaxAutoScope() == NarrativeProperties.AutoScope.L3;
    }

    public static void initialize(StageBlueprintEntity stage, NarrativeProperties props) {
        stage.setStageDecision(null);
        stage.setRouteRevisions(null);
        stage.setExitResults(null);
        stage.setStageReport(null);
        stage.setEvidenceRangeFingerprint(null);
        StageObjective proposed = stage.getStageObjective();
        stage.setStageObjective(null);
        if (props == null || props.getMode() != NarrativeProperties.Mode.APPLY) return;
        var legacy = StageObjective.fromLegacyStage(stage);
        if (proposed == null) {
            log.info("阶段蓝图未提供 stageObjective，回退为默认出口目标：stageNo={}", stage.getStageNo());
            stage.setStageObjective(legacy);
            return;
        }
        String invalidReason = invalidReason(proposed);
        if (invalidReason != null) {
            log.warn("阶段蓝图 stageObjective 校验未通过，回退为默认出口目标：stageNo={}, reason={}",
                    stage.getStageNo(), invalidReason);
            stage.setStageObjective(legacy);
            return;
        }
        Integer earliest = proposed.boundary() == null ? null : proposed.boundary().earliestTransition();
        if (earliest != null && (stage.getStartChapter() == null || earliest < stage.getStartChapter())) earliest = null;
        var boundary = new StageObjective.Boundary(earliest, stage.getEndChapter(), false,
                stage.getStartChapter(), stage.getEndChapter());
        stage.setStageObjective(new StageObjective(legacy.objectiveId(), 1, stage.getVolumeNo(), proposed.question(),
                proposed.entryConditions(), proposed.conditions(), proposed.routes(), proposed.requiredPayoffIds(),
                boundary, List.of()));
        log.info("阶段蓝图 stageObjective 已采纳：stageNo={}, conditions={}, routes={}",
                stage.getStageNo(), proposed.conditions().size(), proposed.routes().size());
    }

    private static boolean valid(StageObjective o) {
        return invalidReason(o) == null;
    }

    static String invalidReason(StageObjective o) {
        if (o == null) return "stageObjective为空";
        if (StringUtils.isBlank(o.question())) return "缺少question";
        if (o.conditions() == null || o.conditions().isEmpty()) return "conditions为空";
        if (o.routes() == null || o.routes().isEmpty()) return "routes为空";
        var ids = new HashSet<String>();
        var routeIds = new HashSet<String>();
        for (var c : o.conditions()) {
            if (c == null || c.kind() == null || StringUtils.isBlank(c.conditionId())
                    || StringUtils.isBlank(c.description())) return "condition缺少必填字段";
            if (!ids.add(c.conditionId())) return "conditionId重复:" + c.conditionId();
        }
        for (var route : o.routes()) {
            if (route == null || StringUtils.isBlank(route.routeId())) return "route缺少routeId";
            if (!routeIds.add(route.routeId())) return "routeId重复:" + route.routeId();
            if (route.requiredConditionIds() == null || route.requiredConditionIds().isEmpty())
                return "route缺少requiredConditionIds:" + route.routeId();
            if (!ids.containsAll(route.requiredConditionIds()))
                return "route引用了未声明的conditionId:" + route.routeId();
        }
        if (o.entryConditions() != null && !ids.containsAll(o.entryConditions()))
            return "entryConditions引用了未声明的conditionId";
        if (o.requiredPayoffIds() != null && !ids.containsAll(o.requiredPayoffIds()))
            return "requiredPayoffIds引用了未声明的conditionId";
        return null;
    }

    public static boolean hasExplicitRoutes(StageBlueprintEntity stage) {
        var o = stage == null ? null : stage.getStageObjective();
        return valid(o) && o.routes().stream().anyMatch(r -> StringUtils.isNotBlank(r.nextTarget()));
    }

    public static boolean entryReady(StageObjective objective, List<StageDecision.ConditionEvaluation> evaluations) {
        if (objective.entryConditions() == null || objective.entryConditions().isEmpty()) return true;
        if (evaluations == null) return false;
        return objective.entryConditions().stream().allMatch(id -> evaluations.stream().anyMatch(e -> e != null
                && id.equals(e.conditionId()) && e.verdict() == ConditionVerdict.MET));
    }

    /** 仅收集正式执行裁决的去重键；影子记录不占用正式执行去重键。 */
    public static Set<String> seen(List<ChapterSummaryEntity> history, StageObjective objective) {
        var keys = new LinkedHashSet<String>();
        for (var summary : history) {
            var frame = summary.getNarrativeFrame();
            if (frame == null || frame.stageDecisions() == null || !Objects.equals(frame.manuscriptHash(), summary.getManuscriptHash())
                    || !NarrativeHashSupport.frameHash(frame).equals(frame.frameHash())) continue;
            for (var d : frame.stageDecisions()) {
                if (d != null && !d.shadowOnly() && d.scope() == StageDecision.Scope.STAGE
                        && Objects.equals(objective.objectiveId(), d.objectiveId())
                        && Objects.equals(objective.revision(), d.revision()) && d.dedupKey() != null
                        && NarrativeEvidenceRange.matches(d.evidenceRangeFingerprint(), history)) keys.add(d.dedupKey());
            }
        }
        return keys;
    }

    public static boolean reusable(StageBlueprintEntity stage, StageObjective objective) {
        return reusable(stage, objective, null, null);
    }

    /**
     * 复用校验：除目标指纹与正文区间指纹外，同步核对决策之前的事实前缀指纹与策略版本，
     * 防止同稿作者更正、v2 事实断点变更或策略升级时错误复用旧阶段裁决。
     */
    public static boolean reusable(StageBlueprintEntity stage, StageObjective objective,
                                   NarrativeReplay.NarrativeView preDecisionView, String policyVersion) {
        var cached = stage.getStageDecision();
        if (cached == null || !EffectiveRoutePolicy.fingerprint(objective).equals(cached.objectiveFingerprint())
                || cached.conditionResults() == null || cached.evidenceRangeFingerprint() == null
                || !cached.evidenceRangeFingerprint().equals(stage.getEvidenceRangeFingerprint())
                || !Objects.equals(cached.revision(), objective.revision())
                || !Objects.equals(cached.objectiveId(), objective.objectiveId())) {
            return false;
        }
        String currentFactFp = preDecisionView == null ? null : preDecisionView.factPrefixFingerprint();
        if (currentFactFp != null || cached.factPrefixFingerprint() != null) {
            if (!Objects.equals(currentFactFp, cached.factPrefixFingerprint())) {
                return false;
            }
        }
        if (StringUtils.isNotBlank(policyVersion) && StringUtils.isNotBlank(cached.policyVersion())
                && !policyVersion.equals(cached.policyVersion())) {
            return false;
        }
        return true;
    }

    private static final Pattern SUBJECTIVE = Pattern.compile("据说|听说|传言|传闻|相信|以为|听人说|怀疑|猜测|假如|或许|打算|准备要|可能");
    public static List<StageDecision.ConditionEvaluation> verified(List<StageDecision.ConditionEvaluation> source,
                                                                    Map<Integer,String> texts) {
        if (source == null) return List.of();
        List<StageDecision.ConditionEvaluation> result = new ArrayList<>();
        for (var e : source) {
            if (e == null) continue;
            if (e.verdict() == ConditionVerdict.UNKNOWN || e.evidenceRefs() != null && !e.evidenceRefs().isEmpty()
                    && e.evidenceRefs().stream().allMatch(ref -> explicit(ref, texts))) {
                result.add(e);
            } else {
                result.add(new StageDecision.ConditionEvaluation(e.conditionId(), e.revision(), e.description(),
                        e.kind(), ConditionVerdict.UNKNOWN, List.of(), "缺少可核对的正式稿叙述", 0, e.totalAtoms()));
            }
        }
        return List.copyOf(result);
    }

    private static boolean explicit(EvidenceRef ref, Map<Integer,String> texts) {
        if (ref == null || !ref.isStrongWorldEvidence() || !ref.hasValidSpan()
                || ref.manuscriptHash() == null || ref.chapterNo() == null) return false;
        String text = texts.get(ref.chapterNo());
        if (text == null || ref.end() > text.length() || !ref.quote().equals(text.substring(ref.start(), ref.end()))) return false;
        int start = ref.start();
        while (start > 0 && "。！？\n".indexOf(text.charAt(start - 1)) < 0) start--;
        return !SUBJECTIVE.matcher(text.substring(start, ref.end())).find();
    }

    /** 章间仅作本地观察。明确撤回或逐字满足条件才产生信号，不猜测同义关系。 */
    public static StageDecision earlyObservation(StageObjective objective, ChapterSummaryEntity summary,
                    NarrativeReplay.NarrativeView view, List<ChapterSummaryEntity> history, String fingerprint) {
        if (!valid(objective) || summary.getCharacterEffects() == null
                || !view.isObjectiveTrusted(objective.objectiveId(), summary.getChapterNo())) return null;
        var evals = new ArrayList<StageDecision.ConditionEvaluation>();
        for (var condition : objective.conditions()) {
            for (var effect : summary.getCharacterEffects()) {
                if (effect == null || effect.effectId() == null || StringUtils.isBlank(effect.key())
                        || !Objects.equals(summary.getManuscriptHash(), effect.manuscriptHash())
                        || effect.evidence() == null || effect.kind() == null || effect.state() == null
                        || StringUtils.isBlank(effect.character()) || !condition.description().contains(effect.key())) continue;
                var verdict = switch (effect.state()) {
                    case WITHDRAWN -> condition.description().contains(effect.character())
                            ? ConditionVerdict.REFUTED : ConditionVerdict.UNKNOWN;
                    case COMPLETED -> effect.evidence().contains(condition.description())
                            ? ConditionVerdict.MET : ConditionVerdict.UNKNOWN;
                    default -> ConditionVerdict.UNKNOWN;
                };
                if (verdict == ConditionVerdict.UNKNOWN) continue;
                var evidence = new EvidenceRef(summary.getChapterNo(), summary.getManuscriptHash(),
                        EvidenceRef.SourceType.CHARACTER_EFFECT, effect.effectId(), null, null, effect.evidence(),
                        "EXPLICIT_NARRATION", null);
                evals.add(new StageDecision.ConditionEvaluation(condition.conditionId(), condition.revision(),
                        condition.description(), condition.kind(), verdict, List.of(evidence), "人物行动触发复查", 1, 1));
                break;
            }
        }
        if (evals.isEmpty()) return null;
        return StageTransitionPolicy.evaluate(new StageTransitionPolicy.EvaluationContext(objective, evals,
                view, summary.getChapterNo(), summary.getManuscriptHash(), StageDecision.Scope.STAGE, false,
                entryReady(objective, evals), false, true, seen(history, objective))).withEvidenceRange(fingerprint);
    }


    /**
     * 独立绑定作者显式执行授权，不覆写路线自身的 compatibleWithAuthorLocks 硬约束兼容标记：
     * 这样影子判断仍能准确给出合法路线建议，而未获作者明确授权的路线绝不自动写入正式规划。
     */
    public static void restrictGeneratedRoutes(StageBlueprintEntity stage, String... authorTexts) {
        if (!hasExplicitRoutes(stage)) return;
        var o = stage.getStageObjective();
        Set<String> allowed = new LinkedHashSet<>();
        Pattern pattern = Pattern.compile("(?:^|[\\n【])\\s*允许路线[：:]([^\\n。；】]+)");
        StringBuilder authorConcat = new StringBuilder();
        for (var text : authorTexts) {
            if (text == null) continue;
            authorConcat.append(text).append('\n');
            var matcher = pattern.matcher(text);
            while (matcher.find()) {
                for (var label : matcher.group(1).split("[、,，|｜]")) {
                    String trimmed = label.trim();
                    if (!trimmed.isEmpty()) allowed.add(trimmed);
                }
            }
        }
        // 统计路线标签频次：同名标签存在歧义时不自动授予执行权
        Map<String, Long> labelCounts = new HashMap<>();
        for (var r : o.routes()) {
            if (r != null && StringUtils.isNotBlank(r.label())) {
                labelCounts.merge(r.label().trim(), 1L, Long::sum);
            }
        }
        List<String> authorizedIds = new ArrayList<>();
        for (var r : o.routes()) {
            if (r == null || !r.compatibleWithAuthorLocks() || StringUtils.isBlank(r.nextTarget())
                    || StringUtils.isBlank(r.label())) {
                continue;
            }
            String label = r.label().trim();
            if (!allowed.contains(label)) {
                continue;
            }
            if (labelCounts.getOrDefault(label, 0L) > 1L) {
                log.warn("阶段蓝图路线标签存在歧义，不授予自动执行权：stageNo={}, label={}, routeId={}",
                        stage.getStageNo(), label, r.routeId());
                continue;
            }
            authorizedIds.add(r.routeId());
        }
        String policyFp = cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript.digest(
                "author-routes|" + String.join(",", allowed) + "|" + authorConcat);
        if (allowed.isEmpty()) {
            log.info("阶段蓝图路线授权：stageNo={} 作者设定未声明「允许路线：」，显式路线 {} 条均保持未授权（影子判断照常运行，自动改道关闭）",
                    stage.getStageNo(), o.routes().size());
        } else {
            log.info("阶段蓝图路线授权：stageNo={} 解析允许路线={}，授权通过 {}/{} 条（authorizedRouteIds={}）",
                    stage.getStageNo(), allowed, authorizedIds.size(), o.routes().size(), authorizedIds);
        }
        stage.setStageObjective(new StageObjective(o.objectiveId(), o.revision(), o.parentVolumeNo(), o.question(),
                o.entryConditions(), o.conditions(), o.routes(), o.requiredPayoffIds(), o.boundary(), o.anchorRefs(),
                List.copyOf(authorizedIds), policyFp));
    }

    /** 判定阶段目标是否存在至少一条获准自动执行的显式路线。 */
    public static boolean authorized(StageBlueprintEntity stage) {
        if (!hasExplicitRoutes(stage)) return false;
        var o = stage.getStageObjective();
        return o.routes().stream().anyMatch(r -> r != null && isRouteAuthorized(stage, r.routeId()));
    }

    /** 判定阶段目标是否存在未获作者授权但兼容作者锁的显式路线（用于隔离非 ADVANCE 正式执行）。 */
    public static boolean hasUnauthorizedCompatibleRoutes(StageBlueprintEntity stage) {
        if (!hasExplicitRoutes(stage)) return false;
        var o = stage.getStageObjective();
        return o.routes().stream().anyMatch(r -> r != null
                && r.compatibleWithAuthorLocks()
                && StringUtils.isNotBlank(r.nextTarget())
                && !isRouteAuthorized(stage, r.routeId()));
    }

    /** 旧档或导入目标缺少授权来源时仍可作影子判断。 */
    public static boolean isRouteAuthorized(StageBlueprintEntity stage, String routeId) {
        if (!hasExplicitRoutes(stage) || StringUtils.isBlank(routeId)) return false;
        var o = stage.getStageObjective();
        var route = o.routes().stream()
                .filter(r -> r != null && routeId.equals(r.routeId()))
                .findFirst().orElse(null);
        if (route == null || !route.compatibleWithAuthorLocks() || StringUtils.isBlank(route.nextTarget())) {
            return false;
        }
        return StringUtils.isNotBlank(o.authorPolicyFingerprint())
                && o.authorizedRouteIds() != null && o.authorizedRouteIds().contains(routeId);
    }

    /** 保留原证据区间放大窗口时，完整继承 authorizedRouteIds 与 authorPolicyFingerprint。 */
    public static StageObjective evidenceWindow(StageObjective o, int through) {
        var b = o.boundary();
        if (b == null || b.windowEndChapter() == null || b.windowEndChapter() >= through) return o;
        return new StageObjective(o.objectiveId(), o.revision(), o.parentVolumeNo(), o.question(),
                o.entryConditions(), o.conditions(), o.routes(), o.requiredPayoffIds(),
                new StageObjective.Boundary(b.earliestTransition(), b.latestTransition(), b.hardLatest(),
                        b.windowStartChapter(), through), o.anchorRefs(),
                o.authorizedRouteIds(), o.authorPolicyFingerprint());
    }

}
