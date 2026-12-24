package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.config.StoryProperties.NarrativeProperties;
import cn.novel.yonren.domain.novel.model.entity.*;
import cn.novel.yonren.domain.novel.model.valobj.narrative.*;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import cn.novel.yonren.domain.novel.service.armory.plan.ChapterPlanChecks;
import cn.novel.yonren.domain.novel.service.armory.quality.DeliveryReviewPolicy;
import com.alibaba.fastjson2.JSON;
import org.apache.commons.lang3.StringUtils;

import java.util.*;
import java.util.stream.Collectors;

/** 蓝图是缓存，正式前缀才是交接依据。只在相邻、同卷窗口内替换明确的章位。 */
public final class EffectiveRoutePolicy {
    private EffectiveRoutePolicy() {}

    public static String fingerprint(StageObjective o) {
        return ChapterManuscript.digest(JSON.toJSONString(o));
    }

    private static <T> List<T> list(List<T> values) { return values == null ? List.of() : values; }

    public static StageBlueprintEntity previous(List<StageBlueprintEntity> stages, StageBlueprintEntity target) {
        if (target == null || target.getStartChapter() == null) return null;
        return list(stages).stream().filter(Objects::nonNull)
                .filter(s -> Objects.equals(s.getEndChapter(), target.getStartChapter() - 1))
                .findFirst().orElse(null);
    }

    private static boolean eligible(StageBlueprintEntity source, StageBlueprintEntity target) {
        return StageDecisionSupport.hasExplicitRoutes(source) && target != null && source.getVolumeNo() != null
                && Objects.equals(source.getVolumeNo(), target.getVolumeNo())
                && Objects.equals(source.getStageObjective().parentVolumeNo(), source.getVolumeNo())
                && !Boolean.TRUE.equals(source.getFinalVolumeDeclared())
                && !Boolean.TRUE.equals(target.getFinalVolumeDeclared());
    }

    public static StageDecision decision(StageBlueprintEntity source, List<ChapterSummaryEntity> history, int through) {
        if (!StageDecisionSupport.authorized(source) || source.getEndChapter() == null
                || through < source.getEndChapter()) return null;
        var objective = source.getStageObjective();
        var view = NarrativeReplay.through(history, through);
        var d = view.decisionFor(StageDecision.Scope.STAGE, objective.objectiveId());
        if (d == null || !view.isObjectiveTrusted(objective.objectiveId(), through)
                || d.shadowOnly() || Boolean.FALSE.equals(d.executionAuthorized()) || d.dedupKey() == null
                || d.revision() == null || d.verdict() == null || d.chapterNo() == null
                || !Objects.equals(d.revision(), objective.revision())
                || !fingerprint(objective).equals(d.objectiveFingerprint())
                || d.chapterNo() < source.getEndChapter()
                || !Objects.equals(d.evidenceRangeFingerprint(),
                        NarrativeEvidenceRange.fingerprint(source.getStartChapter(), d.chapterNo(), history))
                || d.evidenceRangeFingerprint() == null) return null;
        if (d.verdict() == StageDecision.Verdict.ADVANCE) {
            if (!StageDecisionSupport.isRouteAuthorized(source, d.routeId())) {
                return null;
            }
        } else if (d.routeId() != null) {
            if (!StageDecisionSupport.isRouteAuthorized(source, d.routeId())) {
                return null;
            }
        } else if (StageDecisionSupport.hasUnauthorizedCompatibleRoutes(source)) {
            return null;
        }
        return d;
    }

    private static List<String> actions(StageObjective objective, StageDecision d) {
        if (d.verdict() == StageDecision.Verdict.ADVANCE) {
            if (!Objects.equals(d.effectiveFrom(), d.chapterNo() + 1)) return List.of();
            if (StringUtils.isBlank(objective.authorPolicyFingerprint()) || objective.authorizedRouteIds() == null) {
                return List.of();
            }
            return objective.routes().stream().filter(r -> r.compatibleWithAuthorLocks()
                    && r.routeId().equals(d.routeId()) && StringUtils.isNotBlank(r.nextTarget())
                    && objective.authorizedRouteIds().contains(r.routeId()))
                    .flatMap(r -> Arrays.stream(r.nextTarget().split("｜"))).map(String::trim)
                    .filter(StringUtils::isNotBlank).limit(2).toList();
        }
        var missing = new LinkedHashSet<>(list(d.blockers()));
        if (missing.remove("SUCCESSOR_ENTRY")) missing.addAll(list(objective.entryConditions()));
        var met = list(d.conditionResults()).stream().filter(c -> c.verdict() == ConditionVerdict.MET)
                .map(StageDecision.ConditionEvaluation::conditionId).collect(Collectors.toSet());
        var gaps = objective.conditions().stream().filter(c -> missing.contains(c.conditionId()) && !met.contains(c.conditionId()))
                .map(StageObjective.ConditionSpec::description).collect(Collectors.joining("、"));
        return switch (d.verdict()) {
            case WRAP -> gaps.isBlank() ? List.of() : List.of("只处理尚未兑现的后果或入口条件，" + gaps);
            case CONTINUE, VERIFY -> List.of("向当事人核实并准备备选行动，不能预设结果，" + objective.question());
            case REROUTE -> List.of("原路径已被推翻，只查证其余允许路径，" + objective.question());
            case READY_WAIT -> List.of("只处理已做选择的余波，不重复解决，" + objective.question());
            default -> List.of();
        };
    }

    public static String handoff(StageBlueprintEntity source, StageDecision decision) {
        return decision == null ? "" : "\n已写正文限定了下一阶段。不要补做其他路线的条件。"
                + String.join("；", actions(source.getStageObjective(), decision)) + remaining(decision);
    }

    public static void project(List<StageBlueprintEntity> stages, StageBlueprintEntity target,
                               List<ChapterSummaryEntity> history, int through, Integer hardTotal,
                               List<ForeshadowScheduleEntity> schedules, NarrativeProperties props) {
        if (!StageDecisionSupport.applying(props)) return;
        var source = previous(stages, target);
        if (!eligible(source, target) || target.getEndChapter() == null) return;
        var d = decision(source, history, through);
        if (d == null || through + 1 < target.getStartChapter()
                || through >= target.getEndChapter() || hardTotal != null && hardTotal > 0 && through >= hardTotal) return;
        // 两章交接中途重建蓝图时，按原裁决章定位剩余行动，不把第一步移到下一章。
        int completed = through - d.chapterNo();
        if (completed != 0 && d.verdict() != StageDecision.Verdict.ADVANCE) return;
        var revisions = new ArrayList<>(list(target.getRouteRevisions()));
        if (revisions.stream().anyMatch(r -> r.evidenceChapter() == d.chapterNo()
                && r.objectiveId().equals(d.objectiveId()) && r.revision() == d.revision()
                && r.dedupKey().equals(d.dedupKey()))) return;
        var objective = source.getStageObjective();
        var actions = actions(objective, d);
        if (completed >= actions.size() && d.verdict() != StageDecision.Verdict.BLOCKED) return;
        var beats = new ArrayList<>(list(target.getMainLineByChapter()));
        var changes = new ArrayList<RouteRevision.Change>();
        var locks = new LinkedHashSet<String>();
        addLocks(locks, objective);
        addLocks(locks, target.getStageObjective());
        for (int i = completed; i < actions.size(); i++) {
            int no = d.chapterNo() + 1 + i;
            if (no > target.getEndChapter() || hardTotal != null && hardTotal > 0 && no > hardTotal
                    || list(history).stream().anyMatch(s -> s != null && Objects.equals(s.getChapterNo(), no))) break;
            var old = beats.stream().filter(b -> b != null && Objects.equals(b.getChapterNo(), no)).toList();
            if (old.size() > 1) break;
            var refs = new ArrayList<String>();
            for (var schedule : list(schedules)) {
                if (schedule == null) continue;
                for (var item : list(schedule.getItems())) {
                    if (item == null || item.getActualPayoffChapter() != null || item.getParkedAtChapter() != null) continue;
                    boolean payoff = Objects.equals(item.getPayoffChapter(), no);
                    if (payoff || Objects.equals(item.getPlantChapter(), no) && item.getActualPlantChapter() == null) {
                        refs.add((payoff ? "回收" : "埋设") + " " + item.getScheduleId() + " " + item.getIntent());
                    }
                }
            }
            changes.add(new RouteRevision.Change(no, old.isEmpty() ? null : old.get(0).getAdvance(), actions.get(i), refs));
            if (!old.isEmpty()) beats.remove(old.get(0));
            beats.add(new StageBlueprintEntity.MainLineBeat(no, actions.get(i)));
        }
        if (changes.isEmpty() && d.verdict() != StageDecision.Verdict.BLOCKED) return;
        beats.sort(Comparator.nullsLast(Comparator.comparing(StageBlueprintEntity.MainLineBeat::getChapterNo,
                Comparator.nullsLast(Integer::compareTo))));
        revisions.add(new RouteRevision(d.objectiveId(), d.revision(), revisions.size() + 1, d.routeId(),
                d.dedupKey(), d.objectiveFingerprint(), d.evidenceRangeFingerprint(), d.chapterNo(), through + 1,
                d.verdict(), changes, eventRefs(history, d), List.copyOf(locks)));
        target.setRouteRevisions(List.copyOf(revisions));
        target.setMainLineByChapter(beats);
    }

    private static void addLocks(Set<String> locks, StageObjective o) {
        if (o != null) for (var c : list(o.conditions())) {
            if (c != null && c.kind() == StageObjective.ConditionKind.AUTHOR_LOCK)
                locks.add(o.objectiveId() + "/" + c.conditionId() + " " + c.description());
        }
    }

    private static List<String> eventRefs(List<ChapterSummaryEntity> history, StageDecision d) {
        var evidence = list(d.conditionResults()).stream().flatMap(c -> list(c.evidenceRefs()).stream()).toList();
        var refs = new LinkedHashSet<String>();
        for (var s : list(history)) {
            if (s == null || s.getNarrativeFrame() == null || s.getChapterNo() > d.chapterNo()) continue;
            for (var change : list(s.getNarrativeFrame().changes())) {
                if (change != null && change.eventId() != null && list(change.evidenceRefs()).stream().anyMatch(e ->
                        e != null && e.hasValidSpan() && evidence.stream().anyMatch(ref -> ref != null && ref.hasValidSpan()
                                && Objects.equals(ref.manuscriptHash(), e.manuscriptHash())
                                && ref.start() < e.end() && ref.end() > e.start()))) refs.add(change.eventId());
            }
        }
        return List.copyOf(refs);
    }

    public static RouteRevision at(StageBlueprintEntity stage, Integer chapter) {
        if (stage == null || chapter == null) return null;
        for (var r : list(stage.getRouteRevisions())) {
            if (r.effectiveFrom() <= chapter && (r.verdict() == StageDecision.Verdict.BLOCKED
                    || r.changes().stream().anyMatch(c -> c.chapterNo() == chapter))) return r;
        }
        return null;
    }

    /** 仅返回在当前源阶段授权与正式前缀下仍然有效的路线修订，避免撤销授权后僵尸修订继续污染规划。 */
    public static RouteRevision activeAt(List<StageBlueprintEntity> stages, StageBlueprintEntity stage,
                                         Integer chapter, List<ChapterSummaryEntity> history) {
        var revision = at(stage, chapter);
        return isRevisionActive(stages, stage, revision, history) ? revision : null;
    }

    public static boolean isRevisionActive(List<StageBlueprintEntity> stages, StageBlueprintEntity stage,
                                           RouteRevision revision, List<ChapterSummaryEntity> history) {
        if (revision == null) return false;
        if (stages == null || stages.isEmpty()) return true;
        var source = previous(stages, stage);
        if (source == null) return false;
        var d = eligible(source, stage) ? decision(source, history, revision.evidenceChapter()) : null;
        return d != null && Objects.equals(d.dedupKey(), revision.dedupKey())
                && Objects.equals(d.objectiveFingerprint(), revision.objectiveFingerprint());
    }

    private static PlanBinding.Dependency dependency(RouteRevision r) {
        return new PlanBinding.Dependency(PlanBinding.DependencyKind.REQUIRES_ROUTE,
                r.objectiveId(), Objects.toString(r.routeId(), r.verdict().name()),
                r.revision() + "/" + r.dedupKey() + "/" + r.evidenceRangeFingerprint());
    }

    public static void bind(StageBlueprintEntity stage, ChapterPlanItemEntity item, NarrativeProperties props) {
        bind(null, stage, null, item, props);
    }

    public static void bind(List<StageBlueprintEntity> stages, StageBlueprintEntity stage,
                            List<ChapterSummaryEntity> history, ChapterPlanItemEntity item, NarrativeProperties props) {
        var required = item.getPlanBinding() == null ? null : item.getPlanBinding().requiredDeliveries();
        var route = activeAt(stages, stage, item.getChapterNo(), history);
        if (route == null) {
            if (hasRoute(item)) item.setPlanBinding(null);
            if (StageDecisionSupport.applying(props) && StageDecisionSupport.authorized(stage)) {
                var o = stage.getStageObjective();
                var locks = new LinkedHashSet<String>();
                addLocks(locks, o);
                item.setPlanBinding(null);
                item.setPlanBinding(new PlanBinding(item.getChapterNo(), DeliveryReviewPolicy.contract(item).planHash(),
                        o.objectiveId(), o.revision(), null, null, List.of(), List.of(), List.copyOf(locks),
                        null, props.getPolicyVersion(), required));
            }
            return;
        }
        item.setPlanBinding(null);
        var locks = new ArrayList<>(route.locks());
        route.changes().stream().filter(c -> c.chapterNo() == item.getChapterNo()).forEach(c -> locks.addAll(c.scheduleRefs()));
        item.setPlanBinding(new PlanBinding(item.getChapterNo(), DeliveryReviewPolicy.contract(item).planHash(),
                route.objectiveId(), route.routeRevision(), null, null, route.eventRefs(), List.of(dependency(route)),
                locks, null, null, required));
    }

    public static String issue(StageBlueprintEntity stage, ChapterPlanItemEntity item, List<ChapterSummaryEntity> history) {
        var route = at(stage, item.getChapterNo());
        var binding = item.getPlanBinding();
        if (route == null) return hasRoute(item) ? "计划引用的路线已失效" : null;
        var d = NarrativeReplay.through(history, route.evidenceChapter()).decisionFor(StageDecision.Scope.STAGE, route.objectiveId());
        if (d == null || d.shadowOnly() || !Objects.equals(d.revision(), route.revision())
                || !Objects.equals(d.chapterNo(), route.evidenceChapter()) || !route.dedupKey().equals(d.dedupKey())
                || !route.objectiveFingerprint().equals(d.objectiveFingerprint())
                || !Objects.equals(route.routeId(), d.routeId()) || route.verdict() != d.verdict()
                || !route.evidenceRangeFingerprint().equals(d.evidenceRangeFingerprint())
                || !NarrativeEvidenceRange.matches(route.evidenceRangeFingerprint(), history))
            return "路线依据已失效，请复核第 " + route.evidenceChapter() + " 章及之前的正式稿";
        if (d.verdict() == StageDecision.Verdict.BLOCKED) return d.reasonCode() + " " + d.blockers();
        var change = route.changes().stream().filter(c -> c.chapterNo() == item.getChapterNo()).findFirst().orElse(null);
        if (change == null || !Objects.equals(item.getMainLineAdvance(), change.action())) return "行动与路线修订记录不符";
        if (binding == null || !route.objectiveId().equals(binding.objectiveId())
                || !list(binding.lockedRefs()).containsAll(change.scheduleRefs())
                || !list(binding.eventRefs()).containsAll(route.eventRefs())
                || !Objects.equals(binding.routeRevision(), route.routeRevision())
                || !list(binding.lockedRefs()).containsAll(route.locks())
                || !list(binding.dependsOn()).contains(dependency(route))) return "计划未绑定当前生效路线";
        return ChapterPlanChecks.validateMainLineAdvance(List.of(item), stage.getMainLineByChapter());
    }

    public static boolean hasRoute(ChapterPlanItemEntity item) {
        return item != null && item.getPlanBinding() != null && list(item.getPlanBinding().dependsOn()).stream()
                .anyMatch(dep -> dep != null && dep.kind() == PlanBinding.DependencyKind.REQUIRES_ROUTE
                        && dep.scope() != null && dep.scope().contains("/"));
    }

    /** 剥离已因撤销授权或源裁决失效而作废的路线绑定，保留章内其他有效前提。 */
    public static void pruneInactiveRouteBindings(List<StageBlueprintEntity> stages,
                                                  StageBlueprintEntity stage,
                                                  List<ChapterSummaryEntity> history,
                                                  List<ChapterPlanItemEntity> chapters,
                                                  NarrativeProperties props) {
        if (stages == null || stages.isEmpty() || stage == null || chapters == null) return;
        for (ChapterPlanItemEntity item : chapters) {
            if (item == null || !hasRoute(item)) continue;
            if (activeAt(stages, stage, item.getChapterNo(), history) != null) continue;
            PlanBinding old = item.getPlanBinding();
            List<PlanBinding.Dependency> remainingDeps = list(old.dependsOn()).stream()
                    .filter(dep -> dep != null && dep.kind() != PlanBinding.DependencyKind.REQUIRES_ROUTE)
                    .toList();
            List<String> remainingEvents = remainingDeps.stream()
                    .filter(dep -> (dep.kind() == PlanBinding.DependencyKind.REQUIRES_OPEN
                            || dep.kind() == PlanBinding.DependencyKind.SOFT_MOTIVE)
                            && StringUtils.isNotBlank(dep.targetId()))
                    .map(dep -> dep.kind() == PlanBinding.DependencyKind.SOFT_MOTIVE
                            && "CONSUME".equalsIgnoreCase(dep.expectedState())
                            ? EventEvidenceBinder.eventIdOfConsequence(dep.targetId())
                            : dep.targetId())
                    .filter(StringUtils::isNotBlank)
                    .distinct().toList();
            String objectiveId = stage.getStageNo() == null ? null : "stage-" + stage.getStageNo();
            item.setPlanBinding(new PlanBinding(item.getChapterNo(), null, objectiveId, 1,
                    null, null, remainingEvents, remainingDeps, List.of(),
                    null, props == null ? old.policyVersion() : props.getPolicyVersion(), old.requiredDeliveries()));
        }
    }

    public static String prompt(StageBlueprintEntity stage, int start, Integer end) {
        return prompt(null, stage, null, start, end);
    }

    public static String prompt(List<StageBlueprintEntity> stages, StageBlueprintEntity stage,
                                List<ChapterSummaryEntity> history, int start, Integer end) {
        if (stage == null) return "";
        StringBuilder out = new StringBuilder();
        for (var r : list(stage.getRouteRevisions())) {
            if (!isRevisionActive(stages, stage, r, history)) continue;
            for (var c : r.changes()) {
                if (c.chapterNo() < start || end != null && c.chapterNo() > end) continue;
                out.append("\n以第").append(r.evidenceChapter()).append("章正式稿为据，第").append(c.chapterNo())
                        .append("章场景必须实际完成：").append(c.action()).append("。保留无关支线，历史规划不作为行动指令。");
                if (!r.locks().isEmpty()) out.append("作者限制 ").append(r.locks());
                if (!c.scheduleRefs().isEmpty()) out.append("核对以下伏笔，冲突时不可强行兑现 ").append(c.scheduleRefs());
            }
        }
        return out.toString();
    }

    public static List<StoryMemoryService.RecallHit> recall(List<StoryMemoryService.RecallHit> hits, boolean revised) {
        if (!revised || hits == null) return hits;
        return hits.stream().filter(Objects::nonNull).filter(h -> !StoryMemoryService.KIND_VOLUME.equals(h.kind())
                && !"stage".equals(h.kind()) && !"blueprint".equals(h.kind())).toList();
    }

    /** 续写时再从正式前缀推导行动，避免改稿、改授权或改蓝图后照用旧缓存。 */
    public static String verifySource(List<StageBlueprintEntity> stages, StageBlueprintEntity stage,
                                      int chapter, List<ChapterSummaryEntity> history) {
        var revision = at(stage, chapter);
        if (revision == null) return null;
        var source = previous(stages, stage);
        var d = eligible(source, stage) ? decision(source, history, revision.evidenceChapter()) : null;
        if (d == null || !Objects.equals(d.dedupKey(), revision.dedupKey())
                || !Objects.equals(d.objectiveFingerprint(), revision.objectiveFingerprint())) {
            return "目标、授权或正式稿已变更，请复核第 " + revision.evidenceChapter() + " 章的裁决";
        }
        if (d.verdict() == StageDecision.Verdict.BLOCKED) return d.reasonCode() + " " + d.blockers();
        var expected = actions(source.getStageObjective(), d);
        int index = chapter - d.chapterNo() - 1;
        if (index < 0 || index >= expected.size() || revision.changes().stream().noneMatch(c ->
                c.chapterNo() == chapter && Objects.equals(c.action(), expected.get(index)))) {
            return "第 " + chapter + " 章不符合已批准的交接行动";
        }
        return null;
    }


    public static String remaining(StageDecision d) {
        if (d == null || d.shadowOnly() || d.verdict() != StageDecision.Verdict.CONTINUE) return "";
        var open = list(d.conditionResults()).stream().filter(c -> c != null && c.verdict() == ConditionVerdict.UNKNOWN
                && list(d.carryRefs()).contains(c.conditionId())).map(StageDecision.ConditionEvaluation::description)
                .filter(StringUtils::isNotBlank).toList();
        return open.isEmpty() ? "" : "\n仅保留尚待核实的条件，互斥选项不得同时兑现 " + open;
    }

}
