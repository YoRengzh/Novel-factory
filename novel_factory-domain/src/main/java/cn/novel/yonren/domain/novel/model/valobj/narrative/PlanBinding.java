package cn.novel.yonren.domain.novel.model.valobj.narrative;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 写前冻结的生效计划外层绑定：记录基线计划哈希、关联目标版本、叙事与人物投影指纹、
 * 显式事件引用与依赖前提。旧计划与 OFF 模式缺省为 null，保持既有序列与哈希不变。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record PlanBinding(
        Integer chapterNo,
        String basePlanHash,
        String objectiveId,
        Integer routeRevision,
        String narrativeViewHash,
        String characterProjectionHash,
        List<String> eventRefs,
        List<Dependency> dependsOn,
        List<String> lockedRefs,
        String appliedPatchId,
        String policyVersion,
        List<String> requiredDeliveries) {

    public PlanBinding(Integer chapterNo, String basePlanHash, String objectiveId, Integer routeRevision,
                       String narrativeViewHash, String characterProjectionHash, List<String> eventRefs,
                       List<Dependency> dependsOn, List<String> lockedRefs, String appliedPatchId,
                       String policyVersion) {
        this(chapterNo, basePlanHash, objectiveId, routeRevision, narrativeViewHash, characterProjectionHash,
                eventRefs, dependsOn, lockedRefs, appliedPatchId, policyVersion, null);
    }

    /** null 表示历史逐场契约，空列表表示已计算且本章无到期义务。 */
    public PlanBinding withDeliveries(List<String> required) {
        return new PlanBinding(chapterNo, basePlanHash, objectiveId, routeRevision, narrativeViewHash,
                characterProjectionHash, eventRefs, dependsOn, lockedRefs, appliedPatchId, policyVersion, required);
    }

    public enum DependencyKind {
        REQUIRES_STATE,
        REQUIRES_OPEN,
        KNOWS,
        BELIEVES,
        REQUIRES_ROUTE,
        LOCK,
        NOT_BEFORE,
        SOFT_MOTIVE
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Dependency(
            DependencyKind kind,
            String targetId,
            String expectedState,
            String scope,
            String expectedValue,
            String expectedEffectId) {
        public Dependency(DependencyKind kind, String targetId, String expectedState, String scope) {
            this(kind, targetId, expectedState, scope, null, null);
        }

        public Dependency(DependencyKind kind, String targetId, String expectedState, String scope, String expectedValue) {
            this(kind, targetId, expectedState, scope, expectedValue, null);
        }
    }

    public PlanBinding {
        if (eventRefs != null) {
            eventRefs = Collections.unmodifiableList(new ArrayList<>(eventRefs));
        }
        if (dependsOn != null) {
            dependsOn = Collections.unmodifiableList(new ArrayList<>(dependsOn));
        }
        if (lockedRefs != null) {
            lockedRefs = Collections.unmodifiableList(new ArrayList<>(lockedRefs));
        }
        if (requiredDeliveries != null) {
            requiredDeliveries = Collections.unmodifiableList(new ArrayList<>(requiredDeliveries));
        }
    }
}
