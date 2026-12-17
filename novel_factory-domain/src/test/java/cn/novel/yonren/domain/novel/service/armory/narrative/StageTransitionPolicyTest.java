package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.model.valobj.narrative.ConditionVerdict;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StageTransitionPolicyTest {

    private StageObjective twoRouteObjective(Integer earliest, Integer latest, boolean hardLatest) {
        return new StageObjective(
                "G7", 1, 1, "旧队长是否继续代表团队参赛",
                List.of(),
                List.of(
                        new StageObjective.ConditionSpec("C1", "队长留队", StageObjective.ConditionKind.REQUIRED_STATE,
                                StageObjective.ConditionSource.BLUEPRINT, "STAGE", 1),
                        new StageObjective.ConditionSpec("C2", "队长退出", StageObjective.ConditionKind.REQUIRED_STATE,
                                StageObjective.ConditionSource.BLUEPRINT, "STAGE", 1),
                        new StageObjective.ConditionSpec("C3", "替补获资", StageObjective.ConditionKind.REQUIRED_STATE,
                                StageObjective.ConditionSource.BLUEPRINT, "STAGE", 1),
                        new StageObjective.ConditionSpec("P1", "读者看到交接", StageObjective.ConditionKind.REQUIRED_PAYOFF,
                                StageObjective.ConditionSource.BLUEPRINT, "STAGE", 1),
                        new StageObjective.ConditionSpec("PREF", "雨天训练", StageObjective.ConditionKind.PREFERENCE,
                                StageObjective.ConditionSource.BLUEPRINT, "STAGE", 1),
                        new StageObjective.ConditionSpec("LOCK1", "保持参赛权", StageObjective.ConditionKind.AUTHOR_LOCK,
                                StageObjective.ConditionSource.AUTHOR, "STAGE", 1)
                ),
                List.of(
                        new StageObjective.RouteSpec("STAY", "原队备战", List.of("C1", "PREF"), "原队线", false, true),
                        new StageObjective.RouteSpec("HANDOVER", "新人磨合", List.of("C2", "C3"), "新队线", true, true)
                ),
                List.of("P1"),
                new StageObjective.Boundary(earliest, latest, hardLatest, 15, 24),
                List.of());
    }

    private StageDecision.ConditionEvaluation eval(String id, StageObjective.ConditionKind kind, ConditionVerdict verdict) {
        return new StageDecision.ConditionEvaluation(id, 1, id, kind, verdict, List.of(), "test", null, null);
    }

    @Test
    void unselectedRouteUnknownDoesNotBlockSatisfiedRoute_andRespectsPayoffAndEarliestLock() {
        StageObjective obj = twoRouteObjective(20, 24, true);

        // C2=MET, C3=MET, C1=UNKNOWN(未选路线未知不阻断), P1=MET, LOCK1=MET，但当前仅第 18 章 < earliest 20 → READY_WAIT
        List<StageDecision.ConditionEvaluation> evalsReady = List.of(
                eval("C1", StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.UNKNOWN),
                eval("C2", StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.MET),
                eval("C3", StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.MET),
                eval("P1", StageObjective.ConditionKind.REQUIRED_PAYOFF, ConditionVerdict.MET),
                eval("PREF", StageObjective.ConditionKind.PREFERENCE, ConditionVerdict.REFUTED),
                eval("LOCK1", StageObjective.ConditionKind.AUTHOR_LOCK, ConditionVerdict.MET));

        StageDecision wait = StageTransitionPolicy.evaluate(new StageTransitionPolicy.EvaluationContext(
                obj, evalsReady, null, 18, "mh", StageDecision.Scope.STAGE,
                false, true, false, true, Set.of()));
        assertEquals(StageDecision.Verdict.READY_WAIT, wait.verdict());
        assertEquals("HANDOVER", wait.routeId());

        // 到第 20 章但缺必要读者兑现 P1 → WRAP
        List<StageDecision.ConditionEvaluation> evalsWrap = List.of(
                eval("C1", StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.UNKNOWN),
                eval("C2", StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.MET),
                eval("C3", StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.MET),
                eval("P1", StageObjective.ConditionKind.REQUIRED_PAYOFF, ConditionVerdict.UNKNOWN),
                eval("LOCK1", StageObjective.ConditionKind.AUTHOR_LOCK, ConditionVerdict.MET));
        StageDecision wrap = StageTransitionPolicy.evaluate(new StageTransitionPolicy.EvaluationContext(
                obj, evalsWrap, null, 20, "mh", StageDecision.Scope.STAGE,
                false, true, false, true, Set.of()));
        assertEquals(StageDecision.Verdict.WRAP, wrap.verdict());
        assertEquals(List.of("P1"), wrap.blockers());

        // 到第 20 章且全部满足，即使偏好 PREF 未采用也 ADVANCE
        StageDecision advance = StageTransitionPolicy.evaluate(new StageTransitionPolicy.EvaluationContext(
                obj, evalsReady, null, 20, "mh", StageDecision.Scope.STAGE,
                false, true, false, true, Set.of()));
        assertEquals(StageDecision.Verdict.ADVANCE, advance.verdict());
        assertEquals(21, advance.effectiveFrom());
        var noEntry = StageTransitionPolicy.evaluate(new StageTransitionPolicy.EvaluationContext(
                obj, evalsReady, null, 20, "mh", StageDecision.Scope.STAGE,
                false, false, false, true, Set.of()));
        assertEquals(StageDecision.Verdict.WRAP, noEntry.verdict());
        assertEquals(List.of("SUCCESSOR_ENTRY"), noEntry.blockers());
    }

    @Test
    void primaryRouteRefutedTriggersRerouteAndConflictDeduplicatesToBlocked() {
        StageObjective obj = twoRouteObjective(null, 24, true);

        // 主路线 STAY 的 C1 被反证，存在失败/替代路线 HANDOVER → REROUTE
        List<StageDecision.ConditionEvaluation> refuted = List.of(
                eval("C1", StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.REFUTED),
                eval("C2", StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.MET),
                eval("C3", StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.UNKNOWN),
                eval("LOCK1", StageObjective.ConditionKind.AUTHOR_LOCK, ConditionVerdict.MET));
        StageDecision reroute = StageTransitionPolicy.evaluate(new StageTransitionPolicy.EvaluationContext(
                obj, refuted, null, 19, "mh", StageDecision.Scope.STAGE,
                false, true, false, true, Set.of()));
        assertEquals(StageDecision.Verdict.REROUTE, reroute.verdict());

        // 两条互斥路线同时成立 → 先 VERIFY，再次命中同 dedupKey → BLOCKED
        List<StageDecision.ConditionEvaluation> mutual = List.of(
                eval("C1", StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.MET),
                eval("C2", StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.MET),
                eval("C3", StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.MET),
                eval("LOCK1", StageObjective.ConditionKind.AUTHOR_LOCK, ConditionVerdict.MET));
        StageDecision verify = StageTransitionPolicy.evaluate(new StageTransitionPolicy.EvaluationContext(
                obj, mutual, null, 20, "mh", StageDecision.Scope.STAGE,
                false, true, false, true, Set.of()));
        assertEquals(StageDecision.Verdict.VERIFY, verify.verdict());

        StageDecision blocked = StageTransitionPolicy.evaluate(new StageTransitionPolicy.EvaluationContext(
                obj, mutual, null, 20, "mh", StageDecision.Scope.STAGE,
                false, true, false, true, Set.of(verify.dedupKey())));
        assertEquals(StageDecision.Verdict.BLOCKED, blocked.verdict());
    }

    @Test
    void hardLatestBoundaryEvidenceUnavailableFinaleWindowAndEmptyRoutesAreGuarded() {
        // 到达硬边界且存在 UNKNOWN 且服务不可用 → BLOCKED（不能靠服务故障通行）
        StageObjective hardObj = twoRouteObjective(null, 24, true);
        StageDecision hardBlocked = StageTransitionPolicy.evaluate(new StageTransitionPolicy.EvaluationContext(
                hardObj, List.of(eval("LOCK1", StageObjective.ConditionKind.AUTHOR_LOCK, ConditionVerdict.MET)),
                null, 24, "mh", StageDecision.Scope.STAGE,
                false, true, true, true, Set.of()));
        assertEquals(StageDecision.Verdict.BLOCKED, hardBlocked.verdict());
        assertEquals("EVIDENCE_UNAVAILABLE_AT_BOUNDARY", hardBlocked.reasonCode());

        // 软窗口末端未达成 → CONTINUE + CARRY_ACROSS_WINDOW
        StageObjective softObj = twoRouteObjective(null, 24, false);
        StageDecision carry = StageTransitionPolicy.evaluate(new StageTransitionPolicy.EvaluationContext(
                softObj, List.of(eval("LOCK1", StageObjective.ConditionKind.AUTHOR_LOCK, ConditionVerdict.MET)),
                null, 24, "mh", StageDecision.Scope.STAGE,
                false, true, false, true, Set.of()));
        assertEquals(StageDecision.Verdict.CONTINUE, carry.verdict());
        assertEquals("CARRY_ACROSS_WINDOW", carry.reasonCode());
        assertTrue(carry.carryRefs().contains("C1"));

        // 终局窗口受独立保护
        StageDecision finale = StageTransitionPolicy.evaluate(new StageTransitionPolicy.EvaluationContext(
                softObj, List.of(), null, 24, "mh", StageDecision.Scope.STAGE,
                true, true, false, true, Set.of()));
        assertEquals(StageDecision.Verdict.CONTINUE, finale.verdict());
        assertEquals("FINALE_PROTECTED", finale.reasonCode());

        // 空路线不得自动判 ADVANCE
        StageObjective emptyRoutes = new StageObjective("E", 1, 1, "空目标",
                List.of(), List.of(), List.of(), List.of(), null, List.of());
        StageDecision emptyDecision = StageTransitionPolicy.evaluate(new StageTransitionPolicy.EvaluationContext(
                emptyRoutes, List.of(), null, 10, "mh", StageDecision.Scope.STAGE,
                false, true, false, true, Set.of()));
        assertEquals(StageDecision.Verdict.CONTINUE, emptyDecision.verdict());
        assertEquals("NO_ROUTES_DEFINED", emptyDecision.reasonCode());
    }

    @Test
    void purePreferenceRouteCannotPassAsAdvance_andRerouteDeduplicatesToContinueOrBlocked() {
        // 1. 仅含 PREFERENCE 条件的路线不能视为有效路线自动通过
        StageObjective prefOnly = new StageObjective(
                "PREF-OBJ", 1, 1, "纯偏好测试", List.of(),
                List.of(new StageObjective.ConditionSpec("PREF1", "雨天训练",
                        StageObjective.ConditionKind.PREFERENCE, StageObjective.ConditionSource.BLUEPRINT, "STAGE", 1)),
                List.of(new StageObjective.RouteSpec("R_PREF", "纯偏好路线", List.of("PREF1"), "next", false, true)),
                List.of(), null, List.of());
        StageDecision prefDecision = StageTransitionPolicy.evaluate(new StageTransitionPolicy.EvaluationContext(
                prefOnly, List.of(eval("PREF1", StageObjective.ConditionKind.PREFERENCE, ConditionVerdict.MET)),
                null, 10, "mh", StageDecision.Scope.STAGE, false, true, false, true, Set.of()));
        assertEquals(StageDecision.Verdict.CONTINUE, prefDecision.verdict());

        // 2. 主路线 REFUTED + 有替代路线：首次 REROUTE，命中 dedupKey 后不再死循环 REROUTE，转为 CONTINUE
        StageObjective obj = twoRouteObjective(null, 24, true);
        List<StageDecision.ConditionEvaluation> refuted = List.of(
                eval("C1", StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.REFUTED),
                eval("C2", StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.MET),
                eval("C3", StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.UNKNOWN),
                eval("LOCK1", StageObjective.ConditionKind.AUTHOR_LOCK, ConditionVerdict.MET));
        StageDecision firstReroute = StageTransitionPolicy.evaluate(new StageTransitionPolicy.EvaluationContext(
                obj, refuted, null, 19, "mh", StageDecision.Scope.STAGE,
                false, true, false, true, Set.of()));
        assertEquals(StageDecision.Verdict.REROUTE, firstReroute.verdict());

        StageDecision afterDedup = StageTransitionPolicy.evaluate(new StageTransitionPolicy.EvaluationContext(
                obj, refuted, null, 20, "mh", StageDecision.Scope.STAGE,
                false, true, false, true, Set.of(firstReroute.dedupKey())));
        assertEquals(StageDecision.Verdict.CONTINUE, afterDedup.verdict());
        assertEquals("CONTINUING_ALTERNATE_ROUTE", afterDedup.reasonCode());

        // 3. 若替代路线也全部被 REFUTED 且已命中 dedupKey → BLOCKED
        List<StageDecision.ConditionEvaluation> allRefuted = List.of(
                eval("C1", StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.REFUTED),
                eval("C2", StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.REFUTED),
                eval("C3", StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.UNKNOWN),
                eval("LOCK1", StageObjective.ConditionKind.AUTHOR_LOCK, ConditionVerdict.MET));
        StageDecision firstNoRoute = StageTransitionPolicy.evaluate(new StageTransitionPolicy.EvaluationContext(
                obj, allRefuted, null, 19, "mh", StageDecision.Scope.STAGE,
                false, true, false, true, Set.of()));
        StageDecision secondBlocked = StageTransitionPolicy.evaluate(new StageTransitionPolicy.EvaluationContext(
                obj, allRefuted, null, 20, "mh", StageDecision.Scope.STAGE,
                false, true, false, true, Set.of(firstNoRoute.dedupKey())));
        assertEquals(StageDecision.Verdict.BLOCKED, secondBlocked.verdict());
        assertEquals("NO_VIABLE_ROUTE", secondBlocked.reasonCode());
    }
}
