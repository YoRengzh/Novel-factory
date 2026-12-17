package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect;
import cn.novel.yonren.domain.novel.model.valobj.narrative.PlanBinding;
import cn.novel.yonren.domain.novel.model.valobj.narrative.RoutePatch;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent;
import cn.novel.yonren.domain.novel.model.valobj.plan.FactReference;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.memory.CharacterStateProjector;
import cn.novel.yonren.domain.novel.service.armory.plan.ScenePlanPolicy;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 纯规则写前计划影响范围分析器（L0 / L1 / L2）：
 * <ul>
 *     <li>依据已确认 {@link NarrativeReplay.NarrativeView} 检查已关闭事件重演与停滞/未消费后果；</li>
 *     <li>依据已确认 {@link CharacterStateProjector.Snapshot} 与核验事实检查一次性动作重演与已撤回前提；</li>
 *     <li>只核验计划显式绑定的硬前提，旧计划未绑定的前提不作推断。</li>
 * </ul>
 */
public final class PlanImpactPolicy {

    private PlanImpactPolicy() {
    }

    public record ImpactFinding(
            String code,
            RoutePatch.Scope requiredScope,
            String sceneId,
            String targetId,
            String causeRef,
            String detail,
            boolean hardConflict,
            ScenePlanPolicy.CompletedActionConflict conflict) {
        public ImpactFinding(String code, RoutePatch.Scope scope, String sceneId, String targetId,
                             String causeRef, String detail, boolean hardConflict) {
            this(code, scope, sceneId, targetId, causeRef, detail, hardConflict, null);
        }
    }

    public record ImpactReport(
            RoutePatch.Scope maxScope,
            boolean hasHardConflict,
            List<ImpactFinding> findings,
            List<String> invalidatedSceneIds,
            List<String> suggestedForbiddenActions,
            List<String> unconsumedConsequences,
            List<String> stalledEventIds,
            String causeHash) {

        public ImpactReport {
            findings = findings == null ? List.of() : List.copyOf(findings);
            invalidatedSceneIds = invalidatedSceneIds == null ? List.of() : List.copyOf(invalidatedSceneIds);
            suggestedForbiddenActions = suggestedForbiddenActions == null ? List.of() : List.copyOf(suggestedForbiddenActions);
            unconsumedConsequences = unconsumedConsequences == null ? List.of() : List.copyOf(unconsumedConsequences);
            stalledEventIds = stalledEventIds == null ? List.of() : List.copyOf(stalledEventIds);
        }

        public static ImpactReport empty() {
            return new ImpactReport(RoutePatch.Scope.NONE, false, List.of(), List.of(),
                    List.of(), List.of(), List.of(), ChapterManuscript.digest("EMPTY"));
        }
    }

    public static ImpactReport analyze(ChapterPlanItemEntity item,
                                       NarrativeReplay.NarrativeView narrativeView,
                                       CharacterStateProjector.Snapshot characterSnapshot,
                                       Set<FactReference> verifiedReferences) {
        return analyze(item, narrativeView, characterSnapshot, verifiedReferences, item);
    }

    static ImpactReport analyze(ChapterPlanItemEntity item,
                                NarrativeReplay.NarrativeView narrativeView,
                                CharacterStateProjector.Snapshot characterSnapshot,
                                Set<FactReference> verifiedReferences,
                                ChapterPlanItemEntity resolved) {
        if (item == null) {
            return ImpactReport.empty();
        }
        List<ImpactFinding> findings = new ArrayList<>();
        LinkedHashSet<String> invalidatedScenes = new LinkedHashSet<>();
        LinkedHashSet<String> forbiddenSuggestions = new LinkedHashSet<>();

        // 1. 绑定层面检查前置依赖事件（L2 硬冲突）：不可信依赖显式阻断，不跳过检查误放行
        PlanBinding binding = item.getPlanBinding();
        if (narrativeView != null && binding != null) {
            // eventRefs 仅作追溯。只有显式声明 REQUIRES_OPEN 的前提要求事件仍在进行。
            if (binding.dependsOn() != null) {
                for (PlanBinding.Dependency dep : binding.dependsOn()) {
                    if (dep == null || StringUtils.isBlank(dep.targetId())) {
                        continue;
                    }
                    if (dep.kind() == PlanBinding.DependencyKind.REQUIRES_OPEN) {
                        var eventState = narrativeView.eventOf(dep.targetId());
                        if (!narrativeView.isEventTrusted(dep.targetId())) {
                            findings.add(new ImpactFinding(
                                    "EVENT_DEPENDENCY_UNTRUSTED", RoutePatch.Scope.L2, null, dep.targetId(), dep.targetId(),
                                    "前置依赖事件[" + dep.targetId() + "]处于依赖失效或历史受损区间，复核前阻断自动执行", true));
                        } else if (eventState == null || eventState.status() == StoryEvent.Status.PROPOSED) {
                            findings.add(new ImpactFinding(
                                    "EVENT_PREMISE_MISSING", RoutePatch.Scope.L2, null, dep.targetId(), dep.targetId(),
                                    "当前历史中找不到已开启的前置事件[" + dep.targetId() + "]", true));
                        } else if (narrativeView.isClosed(dep.targetId())) {
                            findings.add(new ImpactFinding(
                                    "CLOSED_EVENT_REENACTMENT", RoutePatch.Scope.L2, null, dep.targetId(), dep.targetId(),
                                    "前置依赖事件[" + dep.targetId() + "]已关闭，原章节目标失效", true));
                        } else if (eventState.status() == StoryEvent.Status.DORMANT) {
                            String wakeHint = StringUtils.isNotBlank(eventState.wakeCondition())
                                    ? "（等待：" + eventState.wakeCondition() + "）" : "";
                            findings.add(new ImpactFinding(
                                    "DORMANT_EVENT_PREMISE_PAUSED", RoutePatch.Scope.L2, null, dep.targetId(), dep.targetId(),
                                    "前置依赖事件[" + dep.targetId() + "]已休眠" + wakeHint
                                            + "，原要求进行中的行动失效；若本章要唤醒请改写为触发唤醒条件并改选唤醒项，否则改写余波或其他行动",
                                    true));
                        } else if (eventState.status() == StoryEvent.Status.RETIRED) {
                            findings.add(new ImpactFinding(
                                    "RETIRED_EVENT_PREMISE_INVALID", RoutePatch.Scope.L2, null, dep.targetId(), dep.targetId(),
                                    "前置依赖事件[" + dep.targetId() + "]已退出，原章节目标失效", true));
                        }
                    }
                }
            }
        }

        // 2. 收集已确认人物世界事实（排除 unresolved 与主观 BELIEF/SUSPECTED/INTENT）
        Map<String, CharacterEffect> confirmedBySubjectKey = indexConfirmedCharacterWorldFacts(characterSnapshot);
        if (narrativeView != null && binding != null && binding.dependsOn() != null) {
            Set<String> unresolved = characterSnapshot == null || characterSnapshot.unresolvedIds() == null
                    ? Set.of() : characterSnapshot.unresolvedIds();
            for (PlanBinding.Dependency dep : binding.dependsOn()) {
                if (dep != null && dep.kind() == PlanBinding.DependencyKind.REQUIRES_STATE
                        && StringUtils.isNotBlank(dep.targetId())) {
                    if (unresolved.contains(dep.targetId())) {
                        findings.add(new ImpactFinding(
                                "CHARACTER_PREMISE_UNTRUSTED", RoutePatch.Scope.L2, null, dep.targetId(),
                                dep.targetId(),
                                "人物前提[" + dep.targetId() + "]处于待核或冲突状态，复核前阻断自动执行",
                                true));
                        continue;
                    }
                    CharacterEffect effect = findConfirmedByIdOrKey(characterSnapshot, dep.targetId());
                    if (effect == null) {
                        findings.add(new ImpactFinding(
                                "CHARACTER_PREMISE_MISSING", RoutePatch.Scope.L2, null, dep.targetId(), dep.targetId(),
                                "当前历史中找不到可确认的人物前提[" + dep.targetId() + "]", true));
                    } else if (StringUtils.isNotBlank(dep.expectedState()) && effect.state() != null
                            && !dep.expectedState().equalsIgnoreCase(effect.state().name())) {
                        findings.add(new ImpactFinding(
                                "CHARACTER_PREMISE_INVALIDATED", RoutePatch.Scope.L2, null, dep.targetId(),
                                effect.effectId() != null ? effect.effectId() : dep.targetId(),
                                "人物前提[" + dep.targetId() + "]已变更为 " + effect.state().name()
                                        + "，原预期为 " + dep.expectedState(),
                                true));
                    } else if (dep.expectedValue() != null && !dep.expectedValue().equals(effect.value())) {
                        // 同一条尚未发生变更的历史事实（effectId 一致）不因纯措辞差异误判为硬冲突；
                        // 若 effectId 已变更（或旧计划未携带 expectedEffectId），仍按值变化拦截同状态实质反转。
                        boolean sameUnchangedEffect = StringUtils.isNotBlank(dep.expectedEffectId())
                                && dep.expectedEffectId().equals(effect.effectId());
                        if (!sameUnchangedEffect) {
                            findings.add(new ImpactFinding(
                                    "CHARACTER_PREMISE_INVALIDATED", RoutePatch.Scope.L2, null, dep.targetId(),
                                    effect.effectId(), effect.character() + "的「" + effect.key() + "」已改为「"
                                            + effect.value() + "」", true));
                        }
                    }
                }
            }
        }

        // 3. 场景层面逐场检查（关闭事件里程碑、重复一次性动作、失效人物前提）
        List<ScenePlan> scenes = item.getScenes() == null ? List.of() : item.getScenes();
        for (int index = 0; index < scenes.size(); index++) {
            ScenePlan scene = scenes.get(index);
            if (scene == null) {
                continue;
            }
            String sceneId = StringUtils.defaultIfBlank(scene.id(), "scene-" + (index + 1));
            ScenePlan verifiedScene = resolved != null && resolved.getScenes() != null && index < resolved.getScenes().size()
                    ? resolved.getScenes().get(index) : null;
            for (ScenePlanPolicy.CompletedActionConflict conflict :
                    ScenePlanPolicy.findCompletedActionConflicts(verifiedScene, verifiedReferences)) {
                invalidatedScenes.add(sceneId);
                String suggestion = "「" + conflict.subject() + "」已处于「" + conflict.verifiedStatus() + "」，不得重演：" + conflict.conflictingStepAction();
                forbiddenSuggestions.add(suggestion);
                findings.add(new ImpactFinding(
                        "COMPLETED_ACTION_REPEAT", RoutePatch.Scope.L1, sceneId, conflict.subject(),
                        conflict.subject() + ":" + conflict.verifiedStatus(),
                        "场景[" + sceneId + "]步骤试图重演已完成动作：" + conflict.conflictingStepAction(), true, conflict));
            }

            if (scene.entryStates() != null && !confirmedBySubjectKey.isEmpty()) {
                for (FactReference entry : scene.entryStates()) {
                    if (entry == null || StringUtils.isBlank(entry.subject())) {
                        continue;
                    }
                    CharacterEffect latest = matchConfirmedFactForReference(entry, confirmedBySubjectKey);
                    if (latest != null && isWithdrawnOrFailed(latest) && !mentionsWithdrawnOrFailed(entry.status())) {
                        invalidatedScenes.add(sceneId);
                        String cause = latest.effectId() != null ? latest.effectId() : latest.factId();
                        forbiddenSuggestions.add("「" + latest.character() + "」的「" + latest.key() + "」已撤销或失败，不得按既有安排推进");
                        findings.add(new ImpactFinding(
                                "STALE_SCENE_PREMISE", RoutePatch.Scope.L1, sceneId, entry.subject(), cause,
                                "场景[" + sceneId + "]入场前提[" + entry.subject() + ":" + entry.status()
                                        + "]已被权威人物事实[" + latest.state() + "]推翻", true));
                    }
                }
            }
        }

        // 4. 停滞保护与未消费后果（L0 软提示）
        List<String> stalledIds = narrativeView == null ? List.of() : narrativeView.stallReviewEventIds();
        List<String> unconsumed = narrativeView == null ? List.of() : narrativeView.unconsumedConsequences();
        if (!stalledIds.isEmpty()) {
            for (String stalledId : stalledIds) {
                findings.add(new ImpactFinding(
                        "EVENT_STALL_REVIEW", RoutePatch.Scope.L0, null, stalledId, stalledId,
                        "在途事件[" + stalledId + "]连续多次触达而无新进展，建议切入新选择、明确后果或压缩等待", false));
            }
        }

        RoutePatch.Scope maxScope = RoutePatch.Scope.NONE;
        boolean hasHard = false;
        for (ImpactFinding f : findings) {
            if (f.hardConflict()) {
                hasHard = true;
            }
            if (f.requiredScope().ordinal() > maxScope.ordinal()) {
                maxScope = f.requiredScope();
            }
        }
        String causeHash = computeCauseHash(findings);
        return new ImpactReport(
                maxScope,
                hasHard,
                findings,
                List.copyOf(invalidatedScenes),
                List.copyOf(forbiddenSuggestions),
                unconsumed,
                stalledIds,
                causeHash);
    }

    private static Map<String, CharacterEffect> indexConfirmedCharacterWorldFacts(CharacterStateProjector.Snapshot snapshot) {
        Map<String, CharacterEffect> map = new LinkedHashMap<>();
        if (snapshot == null || snapshot.facts() == null || snapshot.facts().isEmpty()) {
            return map;
        }
        Set<String> unresolved = snapshot.unresolvedIds() == null ? Set.of() : snapshot.unresolvedIds();
        for (Map.Entry<String, CharacterEffect> entry : snapshot.facts().entrySet()) {
            CharacterEffect effect = entry.getValue();
            if (effect == null || unresolved.contains(entry.getKey())) {
                continue;
            }
            if (!isConfirmedWorldFact(effect)) {
                continue;
            }
            if (StringUtils.isNotBlank(effect.character()) && StringUtils.isNotBlank(effect.key())) {
                map.put(effect.character().trim() + "|" + effect.kind() + "|" + effect.key().trim(), effect);
            }
        }
        return map;
    }

    private static boolean isConfirmedWorldFact(CharacterEffect effect) {
        return effect != null
                && effect.kind() != CharacterEffect.Kind.BELIEF
                && effect.kind() != CharacterEffect.Kind.INTENT
                && effect.kind() != CharacterEffect.Kind.ALIAS
                && effect.state() != CharacterEffect.State.SUSPECTED;
    }

    private static CharacterEffect findConfirmedByIdOrKey(CharacterStateProjector.Snapshot snapshot, String targetId) {
        if (snapshot == null || snapshot.facts() == null) {
            return null;
        }
        Set<String> unresolved = snapshot.unresolvedIds() == null ? Set.of() : snapshot.unresolvedIds();
        CharacterEffect direct = snapshot.facts().get(targetId);
        if (direct != null && !unresolved.contains(targetId) && isConfirmedWorldFact(direct)) {
            return direct;
        }
        CharacterEffect found = null;
        for (var effect : indexConfirmedCharacterWorldFacts(snapshot).values()) {
            if (targetId.equals(effect.factId()) || targetId.equals(effect.effectId())
                    || targetId.equals(effect.character() + ":" + effect.key()) || targetId.equals(effect.key())) {
                if (found != null) return null;
                found = effect;
            }
        }
        return found;
    }

    private static CharacterEffect matchConfirmedFactForReference(FactReference entry, Map<String, CharacterEffect> confirmedFacts) {
        String subject = entry.subject().trim();
        CharacterEffect fallback = null;
        for (CharacterEffect effect : confirmedFacts.values()) {
            if (subject.equals(effect.character().trim() + effect.key().trim())
                    || subject.equals(effect.character().trim() + ":" + effect.key().trim())
                    || subject.equals(effect.factId())) {
                if (isWithdrawnOrFailed(effect)) {
                    return effect;
                }
                if (fallback == null) {
                    fallback = effect;
                }
            }
        }
        return fallback;
    }

    private static boolean isWithdrawnOrFailed(CharacterEffect effect) {
        return effect.state() == CharacterEffect.State.WITHDRAWN
                || effect.state() == CharacterEffect.State.FAILED;
    }

    private static boolean mentionsWithdrawnOrFailed(String status) {
        if (StringUtils.isBlank(status)) {
            return false;
        }
        return status.contains("撤回") || status.contains("放弃") || status.contains("失败")
                || status.contains("作废") || status.contains("取消") || status.contains("WITHDRAWN")
                || status.contains("FAILED");
    }

    private static String computeCauseHash(List<ImpactFinding> findings) {
        if (findings == null || findings.isEmpty()) {
            return ChapterManuscript.digest("EMPTY");
        }
        // 存在硬冲突时，仅基于硬冲突计算原因哈希，防止无关 L0 停滞软提示改变同一硬冲突的 causeHash 绕过重排上限。
        List<ImpactFinding> hardOnly = findings.stream().filter(ImpactFinding::hardConflict).toList();
        List<ImpactFinding> target = hardOnly.isEmpty() ? findings : hardOnly;
        StringBuilder sb = new StringBuilder();
        target.stream()
                .sorted(Comparator.comparing(ImpactFinding::code)
                        .thenComparing(f -> Objects.toString(f.sceneId(), ""))
                        .thenComparing(f -> Objects.toString(f.targetId(), ""))
                        .thenComparing(f -> Objects.toString(f.causeRef(), "")))
                .forEach(f -> sb.append(f.code()).append('|')
                        .append(Objects.toString(f.sceneId(), "")).append('|')
                        .append(Objects.toString(f.targetId(), "")).append('|')
                        .append(Objects.toString(f.causeRef(), "")).append('\n'));
        return ChapterManuscript.digest(sb.toString());
    }
}
