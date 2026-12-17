package cn.novel.yonren.domain.novel.model.valobj.narrative;

import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 叙事阶段（或卷级观察）多路线目标定义：允许同一个核心问题存在多条合法结束路径，
 * 将“作者边界”“后续必要前提”“明确读者兑现”与“软偏好”显式分层。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record StageObjective(
        String objectiveId,
        Integer revision,
        Integer parentVolumeNo,
        String question,
        List<String> entryConditions,
        List<ConditionSpec> conditions,
        List<RouteSpec> routes,
        List<String> requiredPayoffIds,
        Boundary boundary,
        List<String> anchorRefs,
        List<String> authorizedRouteIds,
        String authorPolicyFingerprint) {

    public StageObjective(
            String objectiveId,
            Integer revision,
            Integer parentVolumeNo,
            String question,
            List<String> entryConditions,
            List<ConditionSpec> conditions,
            List<RouteSpec> routes,
            List<String> requiredPayoffIds,
            Boundary boundary,
            List<String> anchorRefs) {
        this(objectiveId, revision, parentVolumeNo, question, entryConditions, conditions,
                routes, requiredPayoffIds, boundary, anchorRefs, null, null);
    }

    public enum ConditionKind {
        AUTHOR_LOCK,
        REQUIRED_STATE,
        REQUIRED_PAYOFF,
        PREFERENCE
    }

    public enum ConditionSource {
        AUTHOR,
        BLUEPRINT,
        DERIVED
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ConditionSpec(
            String conditionId,
            String description,
            ConditionKind kind,
            ConditionSource source,
            String scope,
            Integer revision) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RouteSpec(
            String routeId,
            String label,
            List<String> requiredConditionIds,
            String nextTarget,
            boolean failureRoute,
            boolean compatibleWithAuthorLocks) {

        public RouteSpec {
            if (requiredConditionIds != null) {
                requiredConditionIds = Collections.unmodifiableList(new ArrayList<>(requiredConditionIds));
            }
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Boundary(
            Integer earliestTransition,
            Integer latestTransition,
            boolean hardLatest,
            Integer windowStartChapter,
            Integer windowEndChapter) {
    }

    public StageObjective {
        if (entryConditions != null) {
            entryConditions = Collections.unmodifiableList(new ArrayList<>(entryConditions));
        }
        if (conditions != null) {
            conditions = Collections.unmodifiableList(new ArrayList<>(conditions));
        }
        if (routes != null) {
            routes = Collections.unmodifiableList(new ArrayList<>(routes));
        }
        if (requiredPayoffIds != null) {
            requiredPayoffIds = Collections.unmodifiableList(new ArrayList<>(requiredPayoffIds));
        }
        if (anchorRefs != null) {
            anchorRefs = Collections.unmodifiableList(new ArrayList<>(anchorRefs));
        }
        if (authorizedRouteIds != null) {
            authorizedRouteIds = Collections.unmodifiableList(new ArrayList<>(authorizedRouteIds));
        }
    }

    /** 从现有阶段蓝图派生兼容目标（每条退出条件映射为一条 REQUIRED_STATE）。 */
    public static StageObjective fromLegacyStage(StageBlueprintEntity stage) {
        if (stage == null) {
            return null;
        }
        String objectiveId = "stage-" + (stage.getStageNo() == null ? "0" : stage.getStageNo());
        List<ConditionSpec> conditionSpecs = new ArrayList<>();
        List<String> requiredIds = new ArrayList<>();
        if (stage.getExitConditions() != null) {
            int idx = 1;
            for (String condition : stage.getExitConditions()) {
                if (condition == null || condition.isBlank()) {
                    continue;
                }
                String cid = "C" + idx++;
                conditionSpecs.add(new ConditionSpec(
                        cid, condition.trim(), ConditionKind.REQUIRED_STATE,
                        ConditionSource.BLUEPRINT, "STAGE", 1));
                requiredIds.add(cid);
            }
        }
        List<RouteSpec> routes = requiredIds.isEmpty()
                ? List.of()
                : List.of(new RouteSpec("DEFAULT", "阶段默认出口路线", requiredIds, null, false, true));
        return new StageObjective(
                objectiveId,
                1,
                stage.getVolumeNo(),
                stage.getStageGoal(),
                stage.getEntryConstraints(),
                conditionSpecs,
                routes,
                List.of(),
                new Boundary(null, stage.getEndChapter(), false, stage.getStartChapter(), stage.getEndChapter()),
                List.of());
    }

    /** 从现有卷蓝图派生卷级观察目标（映射 volumeExitConditions）。 */
    public static StageObjective fromLegacyVolume(VolumeBlueprintEntity volume) {
        if (volume == null) {
            return null;
        }
        String objectiveId = "volume-" + (volume.getVolumeNo() == null ? "0" : volume.getVolumeNo());
        List<ConditionSpec> conditionSpecs = new ArrayList<>();
        List<String> requiredIds = new ArrayList<>();
        if (volume.getVolumeExitConditions() != null) {
            int idx = 1;
            for (String condition : volume.getVolumeExitConditions()) {
                if (condition == null || condition.isBlank()) {
                    continue;
                }
                String cid = "VC" + idx++;
                conditionSpecs.add(new ConditionSpec(
                        cid, condition.trim(), ConditionKind.REQUIRED_STATE,
                        ConditionSource.BLUEPRINT, "VOLUME", 1));
                requiredIds.add(cid);
            }
        }
        List<RouteSpec> routes = requiredIds.isEmpty()
                ? List.of()
                : List.of(new RouteSpec("VOLUME_COMPLETE", "卷目标默认出口路线", requiredIds, volume.getThemeShift(), false, true));
        return new StageObjective(
                objectiveId,
                1,
                volume.getVolumeNo(),
                volume.getThemeShift(),
                null,
                conditionSpecs,
                routes,
                List.of(),
                new Boundary(null, volume.getEndChapter(), false, volume.getStartChapter(), volume.getEndChapter()),
                List.of());
    }
}
