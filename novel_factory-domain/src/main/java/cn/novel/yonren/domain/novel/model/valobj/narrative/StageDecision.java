package cn.novel.yonren.domain.novel.model.valobj.narrative;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 阶段或卷的过渡裁决：保留每条条件的多态证据评估、命中路线、阻断原因与生效章节。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record StageDecision(
        Scope scope,
        String objectiveId,
        Integer revision,
        Integer chapterNo,
        String manuscriptHash,
        Verdict verdict,
        String routeId,
        List<ConditionEvaluation> conditionResults,
        List<String> blockers,
        List<String> carryRefs,
        String reasonCode,
        Integer effectiveFrom,
        String dedupKey,
        boolean shadowOnly,
        String evidenceRangeFingerprint,
        String objectiveFingerprint,
        Boolean executionAuthorized,
        String executionBlockedReason,
        String factPrefixFingerprint,
        String policyVersion) {

    public StageDecision(Scope scope, String objectiveId, Integer revision, Integer chapterNo,
                         String manuscriptHash, Verdict verdict, String routeId, List<ConditionEvaluation> results,
                         List<String> blockers, List<String> carryRefs, String reasonCode, Integer effectiveFrom,
                         String dedupKey, boolean shadowOnly, String range, String objectiveFingerprint,
                         Boolean executionAuthorized, String executionBlockedReason) {
        this(scope, objectiveId, revision, chapterNo, manuscriptHash, verdict, routeId, results,
                blockers, carryRefs, reasonCode, effectiveFrom, dedupKey, shadowOnly, range, objectiveFingerprint,
                executionAuthorized, executionBlockedReason, null, null);
    }

    public StageDecision(Scope scope, String objectiveId, Integer revision, Integer chapterNo,
                         String manuscriptHash, Verdict verdict, String routeId, List<ConditionEvaluation> results,
                         List<String> blockers, List<String> carryRefs, String reasonCode, Integer effectiveFrom,
                         String dedupKey, boolean shadowOnly, String range, String objectiveFingerprint) {
        this(scope, objectiveId, revision, chapterNo, manuscriptHash, verdict, routeId, results,
                blockers, carryRefs, reasonCode, effectiveFrom, dedupKey, shadowOnly, range, objectiveFingerprint,
                null, null, null, null);
    }

    public StageDecision(Scope scope, String objectiveId, Integer revision, Integer chapterNo,
                         String manuscriptHash, Verdict verdict, String routeId, List<ConditionEvaluation> results,
                         List<String> blockers, List<String> carryRefs, String reasonCode, Integer effectiveFrom,
                         String dedupKey, boolean shadowOnly, String range) {
        this(scope, objectiveId, revision, chapterNo, manuscriptHash, verdict, routeId, results,
                blockers, carryRefs, reasonCode, effectiveFrom, dedupKey, shadowOnly, range, null, null, null, null, null);
    }

    public StageDecision withObjectiveFingerprint(String fingerprint) {
        return new StageDecision(scope, objectiveId, revision, chapterNo, manuscriptHash, verdict, routeId,
                conditionResults, blockers, carryRefs, reasonCode, effectiveFrom, dedupKey, shadowOnly,
                evidenceRangeFingerprint, fingerprint, executionAuthorized, executionBlockedReason,
                factPrefixFingerprint, policyVersion);
    }

    public StageDecision(Scope scope, String objectiveId, Integer revision, Integer chapterNo,
                         String manuscriptHash, Verdict verdict, String routeId, List<ConditionEvaluation> results,
                         List<String> blockers, List<String> carryRefs, String reasonCode, Integer effectiveFrom,
                         String dedupKey, boolean shadowOnly) {
        this(scope, objectiveId, revision, chapterNo, manuscriptHash, verdict, routeId, results,
                blockers, carryRefs, reasonCode, effectiveFrom, dedupKey, shadowOnly, null, null, null, null, null, null);
    }

    public StageDecision withEvidenceRange(String fingerprint) {
        return new StageDecision(scope, objectiveId, revision, chapterNo, manuscriptHash, verdict, routeId,
                conditionResults, blockers, carryRefs, reasonCode, effectiveFrom, dedupKey, shadowOnly,
                fingerprint, objectiveFingerprint, executionAuthorized, executionBlockedReason,
                factPrefixFingerprint, policyVersion);
    }

    public StageDecision withExecutionControl(boolean shadow, boolean authorized, String blockedReason) {
        return new StageDecision(scope, objectiveId, revision, chapterNo, manuscriptHash, verdict, routeId,
                conditionResults, blockers, carryRefs, reasonCode, effectiveFrom, dedupKey, shadow,
                evidenceRangeFingerprint, objectiveFingerprint, authorized, blockedReason,
                factPrefixFingerprint, policyVersion);
    }

    public StageDecision withFactBasis(String factPrefixFingerprint, String policyVersion) {
        return new StageDecision(scope, objectiveId, revision, chapterNo, manuscriptHash, verdict, routeId,
                conditionResults, blockers, carryRefs, reasonCode, effectiveFrom, dedupKey, shadowOnly,
                evidenceRangeFingerprint, objectiveFingerprint, executionAuthorized, executionBlockedReason,
                factPrefixFingerprint, policyVersion);
    }

    public enum Verdict {
        CONTINUE,
        WRAP,
        ADVANCE,
        READY_WAIT,
        REROUTE,
        VERIFY,
        BLOCKED
    }

    public enum Scope {
        STAGE,
        VOLUME
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ConditionEvaluation(
            String conditionId,
            Integer revision,
            String description,
            StageObjective.ConditionKind kind,
            ConditionVerdict verdict,
            List<EvidenceRef> evidenceRefs,
            String reason,
            Integer metAtoms,
            Integer totalAtoms) {

        public ConditionEvaluation {
            if (evidenceRefs != null) {
                evidenceRefs = Collections.unmodifiableList(new ArrayList<>(evidenceRefs));
            }
        }
    }

    public StageDecision {
        if (conditionResults != null) {
            conditionResults = Collections.unmodifiableList(new ArrayList<>(conditionResults));
        }
        if (blockers != null) {
            blockers = Collections.unmodifiableList(new ArrayList<>(blockers));
        }
        if (carryRefs != null) {
            carryRefs = Collections.unmodifiableList(new ArrayList<>(carryRefs));
        }
    }
}
