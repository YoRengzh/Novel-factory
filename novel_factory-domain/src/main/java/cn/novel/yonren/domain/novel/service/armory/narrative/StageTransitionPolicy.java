package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.model.valobj.narrative.ConditionVerdict;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 纯规则阶段多态裁决策略（按重构方案第 05 节 9 步顺序）：
 * <ul>
 *     <li>区分 {@code MET / REFUTED / UNKNOWN / CONFLICT}，绝不把缺失或未校验视为成功或失败；</li>
 *     <li>允许同一核心问题拥有多条合法路线，未选路线的 {@code UNKNOWN} 不阻止已成立的合法路线；</li>
 *     <li>严格保护作者边界、必需读者兑现、硬边界与终局独立门禁；</li>
 *     <li>通过 {@code dedupKey} 防止相同依据在无新事实时反复重算与空转。</li>
 * </ul>
 */
public final class StageTransitionPolicy {

    private StageTransitionPolicy() {
    }

    public record EvaluationContext(
            StageObjective objective,
            List<StageDecision.ConditionEvaluation> evaluations,
            NarrativeReplay.NarrativeView narrativeView,
            int currentChapter,
            String manuscriptHash,
            StageDecision.Scope scope,
            boolean finaleWindow,
            boolean hasSuccessorEntryReady,
            boolean evidenceServiceUnavailable,
            boolean shadowOnly,
            Set<String> seenDedupKeys) {

        public EvaluationContext {
            evaluations = evaluations == null ? List.of() : List.copyOf(evaluations);
            seenDedupKeys = seenDedupKeys == null ? Set.of() : Set.copyOf(seenDedupKeys);
        }
    }

    public static StageDecision evaluate(EvaluationContext ctx) {
        if (ctx == null || ctx.objective() == null) {
            return buildDecision(
                    ctx == null || ctx.scope() == null ? StageDecision.Scope.STAGE : ctx.scope(),
                    "unknown", 1, ctx == null ? 0 : ctx.currentChapter(),
                    ctx == null ? null : ctx.manuscriptHash(),
                    StageDecision.Verdict.CONTINUE, null, List.of(), List.of(), List.of(),
                    "NO_OBJECTIVE", null, ctx == null || ctx.shadowOnly());
        }
        StageObjective objective = ctx.objective();
        StageDecision.Scope scope = ctx.scope() == null ? StageDecision.Scope.STAGE : ctx.scope();
        int revision = objective.revision() == null ? 1 : objective.revision();

        Map<String, StageObjective.ConditionSpec> specMap = new LinkedHashMap<>();
        if (objective.conditions() != null) {
            for (StageObjective.ConditionSpec spec : objective.conditions()) {
                if (spec != null && spec.conditionId() != null) {
                    specMap.put(spec.conditionId(), spec);
                }
            }
        }
        Map<String, StageDecision.ConditionEvaluation> evalMap = new LinkedHashMap<>();
        for (StageDecision.ConditionEvaluation eval : ctx.evaluations()) {
            if (eval != null && eval.conditionId() != null) {
                evalMap.put(eval.conditionId(), eval);
            }
        }
        // 为所有定义在目标中的条件补齐缺失项为 UNKNOWN，防止缺条目被默认放行
        List<StageDecision.ConditionEvaluation> normalizedEvals = new ArrayList<>();
        for (StageObjective.ConditionSpec spec : specMap.values()) {
            StageDecision.ConditionEvaluation existing = evalMap.get(spec.conditionId());
            if (existing != null && existing.verdict() != null) {
                normalizedEvals.add(existing);
            } else {
                StageDecision.ConditionEvaluation fallback = new StageDecision.ConditionEvaluation(
                        spec.conditionId(), spec.revision(), spec.description(), spec.kind(),
                        ConditionVerdict.UNKNOWN, List.of(), "未提供核验结果，按 UNKNOWN 处理", null, null);
                evalMap.put(spec.conditionId(), fallback);
                normalizedEvals.add(fallback);
            }
        }
        for (StageDecision.ConditionEvaluation extra : ctx.evaluations()) {
            if (extra != null && extra.conditionId() != null && !specMap.containsKey(extra.conditionId())) {
                normalizedEvals.add(extra);
            }
        }

        // 1. 终局保护：普通阶段判定绝不能替代 FinaleReviewService
        if (ctx.finaleWindow()) {
            return buildDecision(scope, objective.objectiveId(), revision, ctx.currentChapter(),
                    ctx.manuscriptHash(), StageDecision.Verdict.CONTINUE, null, normalizedEvals,
                    List.of(), List.of(), "FINALE_PROTECTED", null, ctx.shadowOnly());
        }

        // 2. 空路线保护：无合法路线定义时不判成功
        List<StageObjective.RouteSpec> routes = objective.routes() == null ? List.of() : objective.routes();
        if (routes.isEmpty()) {
            return buildDecision(scope, objective.objectiveId(), revision, ctx.currentChapter(),
                    ctx.manuscriptHash(), StageDecision.Verdict.CONTINUE, null, normalizedEvals,
                    List.of(), List.of(), "NO_ROUTES_DEFINED", null, ctx.shadowOnly());
        }

        // 3. 收集全局作者锁与必须呈现（非偏好项才可阻断）
        List<StageObjective.ConditionSpec> authorLocks = new ArrayList<>();
        for (StageObjective.ConditionSpec spec : specMap.values()) {
            if (spec.kind() == StageObjective.ConditionKind.AUTHOR_LOCK) {
                authorLocks.add(spec);
            }
        }

        // 4. 冲突检测：任一非偏好条件为 CONFLICT
        List<String> conflictIds = new ArrayList<>();
        for (StageDecision.ConditionEvaluation eval : normalizedEvals) {
            if (eval.kind() != StageObjective.ConditionKind.PREFERENCE && eval.verdict() == ConditionVerdict.CONFLICT) {
                conflictIds.add(eval.conditionId());
            }
        }
        if (!conflictIds.isEmpty()) {
            return verifyOrBlock(ctx, scope, objective, revision, normalizedEvals, conflictIds,
                    "CONFLICT_REQUIRES_VERIFY", "UNRESOLVED_CONFLICT");
        }

        // 作者锁判定：任一 AUTHOR_LOCK 被 REFUTED 时直接阻断/重排冲突；为 UNKNOWN 时无法通行
        List<String> refutedLocks = new ArrayList<>();
        List<String> unknownLocks = new ArrayList<>();
        for (StageObjective.ConditionSpec lock : authorLocks) {
            ConditionVerdict v = verdictOf(evalMap, lock.conditionId());
            if (v == ConditionVerdict.REFUTED) {
                refutedLocks.add(lock.conditionId());
            } else if (v == ConditionVerdict.UNKNOWN) {
                unknownLocks.add(lock.conditionId());
            }
        }
        if (!refutedLocks.isEmpty()) {
            return buildDecision(scope, objective.objectiveId(), revision, ctx.currentChapter(),
                    ctx.manuscriptHash(), StageDecision.Verdict.BLOCKED, null, normalizedEvals,
                    refutedLocks, List.of(), "AUTHOR_LOCK_REFUTED", null, ctx.shadowOnly());
        }

        // 5. 筛选合法路线并识别已成立路线（要求路线至少含 1 条非偏好必需条件且全部 MET）
        List<StageObjective.RouteSpec> compatibleRoutes = new ArrayList<>();
        List<StageObjective.RouteSpec> satisfiedRoutes = new ArrayList<>();
        for (StageObjective.RouteSpec route : routes) {
            if (route == null || !route.compatibleWithAuthorLocks()) {
                continue;
            }
            List<String> reqIds = route.requiredConditionIds() == null ? List.of() : route.requiredConditionIds();
            if (reqIds.isEmpty()) {
                continue;
            }
            int requiredNonPrefCount = 0;
            boolean allMet = true;
            for (String cid : reqIds) {
                StageObjective.ConditionSpec spec = specMap.get(cid);
                if (spec != null && spec.kind() == StageObjective.ConditionKind.PREFERENCE) {
                    continue;
                }
                requiredNonPrefCount++;
                if (verdictOf(evalMap, cid) != ConditionVerdict.MET) {
                    allMet = false;
                }
            }
            if (requiredNonPrefCount == 0) {
                continue;
            }
            compatibleRoutes.add(route);
            if (allMet && unknownLocks.isEmpty()) {
                satisfiedRoutes.add(route);
            }
        }

        // 多条互斥路线同时成立 → VERIFY / BLOCKED
        if (satisfiedRoutes.size() > 1) {
            List<String> routeBlockers = satisfiedRoutes.stream().map(StageObjective.RouteSpec::routeId).toList();
            return verifyOrBlock(ctx, scope, objective, revision, normalizedEvals, routeBlockers,
                    "MUTUAL_ROUTES_CONFLICT", "UNRESOLVED_ROUTE_CONFLICT");
        }

        StageObjective.Boundary boundary = objective.boundary();
        if (satisfiedRoutes.size() == 1) {
            StageObjective.RouteSpec chosen = satisfiedRoutes.get(0);
            // 5a. 作者锁定最早切换点之前：READY_WAIT
            if (boundary != null && boundary.earliestTransition() != null
                    && ctx.currentChapter() < boundary.earliestTransition()) {
                return buildDecision(scope, objective.objectiveId(), revision, ctx.currentChapter(),
                        ctx.manuscriptHash(), StageDecision.Verdict.READY_WAIT, chosen.routeId(), normalizedEvals,
                        List.of(), List.of(), "BEFORE_EARLIEST_TRANSITION",
                        boundary.earliestTransition() + 1, ctx.shadowOnly());
            }
            // 5b. 必要读者兑现未完成：WRAP / REFUTED
            List<String> unmetPayoffs = new ArrayList<>();
            List<String> refutedPayoffs = new ArrayList<>();
            if (objective.requiredPayoffIds() != null) {
                for (String pid : objective.requiredPayoffIds()) {
                    ConditionVerdict pv = verdictOf(evalMap, pid);
                    if (pv == ConditionVerdict.REFUTED) {
                        refutedPayoffs.add(pid);
                    } else if (pv != ConditionVerdict.MET) {
                        unmetPayoffs.add(pid);
                    }
                }
            }
            if (!refutedPayoffs.isEmpty()) {
                return buildDecision(scope, objective.objectiveId(), revision, ctx.currentChapter(),
                        ctx.manuscriptHash(), StageDecision.Verdict.BLOCKED, chosen.routeId(), normalizedEvals,
                        refutedPayoffs, List.of(), "REQUIRED_PAYOFF_REFUTED", null, ctx.shadowOnly());
            }
            if (!unmetPayoffs.isEmpty()) {
                return buildDecision(scope, objective.objectiveId(), revision, ctx.currentChapter(),
                        ctx.manuscriptHash(), StageDecision.Verdict.WRAP, chosen.routeId(), normalizedEvals,
                        unmetPayoffs, List.of(), "MISSING_REQUIRED_PAYOFF", null, ctx.shadowOnly());
            }
            // 5c. 后继入口未就绪：WRAP
            if (!ctx.hasSuccessorEntryReady()) {
                return buildDecision(scope, objective.objectiveId(), revision, ctx.currentChapter(),
                        ctx.manuscriptHash(), StageDecision.Verdict.WRAP, chosen.routeId(), normalizedEvals,
                        List.of("SUCCESSOR_ENTRY"), List.of(), "SUCCESSOR_ENTRY_NOT_READY", null, ctx.shadowOnly());
            }
            // 全部成立：ADVANCE（最早下一章生效）
            return buildDecision(scope, objective.objectiveId(), revision, ctx.currentChapter(),
                    ctx.manuscriptHash(), StageDecision.Verdict.ADVANCE, chosen.routeId(), normalizedEvals,
                    List.of(), List.of(), "ROUTE_SATISFIED", ctx.currentChapter() + 1, ctx.shadowOnly());
        }

        // 6. 无成立路线：检查是否所有兼容的非失败主路线都因 REFUTED 而失效
        boolean atHardLatest = boundary != null && boundary.hardLatest()
                && boundary.latestTransition() != null && ctx.currentChapter() >= boundary.latestTransition();
        boolean hasPrimaryRoute = compatibleRoutes.stream().anyMatch(r -> !r.failureRoute());
        boolean allPrimaryRefuted = hasPrimaryRoute && compatibleRoutes.stream()
                .filter(r -> !r.failureRoute())
                .allMatch(r -> routeHasRefutedRequired(r, specMap, evalMap));
        List<String> unmetIds = collectUnmetRequiredIds(compatibleRoutes, specMap, evalMap, unknownLocks);
        if (allPrimaryRefuted) {
            boolean hasRemainingRoute = compatibleRoutes.stream().anyMatch(r -> !routeHasRefutedRequired(r, specMap, evalMap));
            String dedupKey = NarrativeHashSupport.decisionDedupKey(
                    objective.objectiveId(), revision, normalizedEvals, unmetIds, "PRIMARY_ROUTES_REFUTED");
            boolean alreadySeen = ctx.seenDedupKeys().contains(dedupKey);
            if (!alreadySeen) {
                return buildDecision(scope, objective.objectiveId(), revision, ctx.currentChapter(),
                        ctx.manuscriptHash(), StageDecision.Verdict.REROUTE, null, normalizedEvals,
                        unmetIds, List.of(), "PRIMARY_ROUTES_REFUTED", null, ctx.shadowOnly());
            }
            if (!hasRemainingRoute) {
                return buildDecision(scope, objective.objectiveId(), revision, ctx.currentChapter(),
                        ctx.manuscriptHash(), StageDecision.Verdict.BLOCKED, null, normalizedEvals,
                        unmetIds, List.of(), "NO_VIABLE_ROUTE", null, ctx.shadowOnly());
            }
            if (!atHardLatest) {
                return buildDecision(scope, objective.objectiveId(), revision, ctx.currentChapter(),
                        ctx.manuscriptHash(), StageDecision.Verdict.CONTINUE, null, normalizedEvals,
                        List.of(), unmetIds, "CONTINUING_ALTERNATE_ROUTE", null, ctx.shadowOnly());
            }
        }

        // 7. 到达作者硬边界：有未知项且证据服务可用时 VERIFY，否则 BLOCKED
        if (atHardLatest) {
            if (!ctx.evidenceServiceUnavailable() && hasUnknownRequired(unmetIds, evalMap)) {
                return verifyOrBlock(ctx, scope, objective, revision, normalizedEvals, unmetIds,
                        "HARD_BOUNDARY_VERIFY", "HARD_BOUNDARY_UNMET");
            }
            String reason = ctx.evidenceServiceUnavailable()
                    ? "EVIDENCE_UNAVAILABLE_AT_BOUNDARY" : "HARD_BOUNDARY_UNMET";
            return buildDecision(scope, objective.objectiveId(), revision, ctx.currentChapter(),
                    ctx.manuscriptHash(), StageDecision.Verdict.BLOCKED, null, normalizedEvals,
                    unmetIds, List.of(), reason, null, ctx.shadowOnly());
        }

        // 8. 非硬边界下证据服务不可用 → 保守 CONTINUE（不误切、不误阻塞）
        if (ctx.evidenceServiceUnavailable()) {
            return buildDecision(scope, objective.objectiveId(), revision, ctx.currentChapter(),
                    ctx.manuscriptHash(), StageDecision.Verdict.CONTINUE, null, normalizedEvals,
                    List.of(), unmetIds, "EVIDENCE_UNAVAILABLE_SOFT", null, ctx.shadowOnly());
        }

        // 9. 软窗口末端跨窗延续（不重置进度，携带未完成必需项）
        boolean atSoftWindowEnd = boundary != null && !boundary.hardLatest()
                && boundary.windowEndChapter() != null && ctx.currentChapter() >= boundary.windowEndChapter();
        if (atSoftWindowEnd) {
            return buildDecision(scope, objective.objectiveId(), revision, ctx.currentChapter(),
                    ctx.manuscriptHash(), StageDecision.Verdict.CONTINUE, null, normalizedEvals,
                    List.of(), unmetIds, "CARRY_ACROSS_WINDOW", null, ctx.shadowOnly());
        }

        return buildDecision(scope, objective.objectiveId(), revision, ctx.currentChapter(),
                ctx.manuscriptHash(), StageDecision.Verdict.CONTINUE, null, normalizedEvals,
                List.of(), unmetIds, "IN_PROGRESS", null, ctx.shadowOnly());
    }

    private static StageDecision verifyOrBlock(EvaluationContext ctx,
                                               StageDecision.Scope scope,
                                               StageObjective objective,
                                               int revision,
                                               List<StageDecision.ConditionEvaluation> evals,
                                               List<String> blockers,
                                               String verifyReason,
                                               String blockReason) {
        String key = NarrativeHashSupport.decisionDedupKey(
                objective.objectiveId(), revision, evals, blockers, verifyReason);
        if (ctx.seenDedupKeys().contains(key)) {
            return buildDecision(scope, objective.objectiveId(), revision, ctx.currentChapter(),
                    ctx.manuscriptHash(), StageDecision.Verdict.BLOCKED, null, evals,
                    blockers, List.of(), blockReason, null, ctx.shadowOnly());
        }
        return buildDecision(scope, objective.objectiveId(), revision, ctx.currentChapter(),
                ctx.manuscriptHash(), StageDecision.Verdict.VERIFY, null, evals,
                blockers, List.of(), verifyReason, null, ctx.shadowOnly());
    }

    private static ConditionVerdict verdictOf(Map<String, StageDecision.ConditionEvaluation> evalMap, String cid) {
        StageDecision.ConditionEvaluation eval = evalMap.get(cid);
        return eval == null || eval.verdict() == null ? ConditionVerdict.UNKNOWN : eval.verdict();
    }

    private static boolean routeHasRefutedRequired(StageObjective.RouteSpec route,
                                                   Map<String, StageObjective.ConditionSpec> specMap,
                                                   Map<String, StageDecision.ConditionEvaluation> evalMap) {
        if (route.requiredConditionIds() == null) {
            return false;
        }
        for (String cid : route.requiredConditionIds()) {
            StageObjective.ConditionSpec spec = specMap.get(cid);
            if (spec != null && spec.kind() == StageObjective.ConditionKind.PREFERENCE) {
                continue;
            }
            if (verdictOf(evalMap, cid) == ConditionVerdict.REFUTED) {
                return true;
            }
        }
        return false;
    }

    private static List<String> collectUnmetRequiredIds(List<StageObjective.RouteSpec> compatibleRoutes,
                                                        Map<String, StageObjective.ConditionSpec> specMap,
                                                        Map<String, StageDecision.ConditionEvaluation> evalMap,
                                                        List<String> unknownLocks) {
        LinkedHashSet<String> unmet = new LinkedHashSet<>(unknownLocks);
        for (StageObjective.RouteSpec route : compatibleRoutes) {
            if (route.requiredConditionIds() == null) {
                continue;
            }
            for (String cid : route.requiredConditionIds()) {
                StageObjective.ConditionSpec spec = specMap.get(cid);
                if (spec != null && spec.kind() == StageObjective.ConditionKind.PREFERENCE) {
                    continue;
                }
                if (verdictOf(evalMap, cid) != ConditionVerdict.MET) {
                    unmet.add(cid);
                }
            }
        }
        return List.copyOf(unmet);
    }

    private static boolean hasUnknownRequired(List<String> ids, Map<String, StageDecision.ConditionEvaluation> evalMap) {
        for (String id : ids) {
            if (verdictOf(evalMap, id) == ConditionVerdict.UNKNOWN) {
                return true;
            }
        }
        return false;
    }

    private static StageDecision buildDecision(StageDecision.Scope scope,
                                               String objectiveId,
                                               int revision,
                                               int chapterNo,
                                               String manuscriptHash,
                                               StageDecision.Verdict verdict,
                                               String routeId,
                                               List<StageDecision.ConditionEvaluation> evals,
                                               List<String> blockers,
                                               List<String> carryRefs,
                                               String reasonCode,
                                               Integer effectiveFrom,
                                               boolean shadowOnly) {
        String dedupKey = NarrativeHashSupport.decisionDedupKey(objectiveId, revision, evals, blockers, reasonCode);
        return new StageDecision(
                scope, objectiveId, revision, chapterNo, manuscriptHash,
                verdict, routeId, evals, blockers, carryRefs, reasonCode, effectiveFrom, dedupKey, shadowOnly);
    }
}
