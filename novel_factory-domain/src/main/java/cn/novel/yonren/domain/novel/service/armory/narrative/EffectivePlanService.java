package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier;
import java.util.function.Function;
import cn.novel.yonren.domain.novel.service.armory.plan.FactReferenceSource.HydratedFacts;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.narrative.PlanBinding;
import cn.novel.yonren.domain.novel.model.valobj.narrative.RoutePatch;
import cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.service.armory.memory.CharacterStateProjector;
import cn.novel.yonren.domain.novel.service.armory.plan.ScenePlanPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.DeliveryReviewPolicy;
import cn.novel.yonren.domain.novel.service.armory.rebase.ChapterRebaseService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 写前生效计划统一准备服务：
 * <ul>
 *     <li>先重放已确认事件视图与人物状态投影，再按 {@link PlanImpactPolicy} 分析当前候选章计划；</li>
 *     <li>在 {@code narrative.mode=APPLY} 下按 {@code max-auto-scope} 执行受控 L1（已核实动作防重演）
 *     或 L2（复用单章重排与止损），并在写手、检索、禁泄与交付契约之前冻结 {@link PlanBinding}；</li>
 *     <li>已知违反事实的旧计划绝不静默回退执行；{@code OFF} 与 {@code OBSERVE} 保持原始计划零变动。</li>
 * </ul>
 */
@Slf4j
@Service
public class EffectivePlanService {

    private static final int MAX_NOTICE_STALLED_EVENTS = 2;
    private static final int MAX_NOTICE_CONSEQUENCES = 3;

    public EffectivePlanService() {}

    /** 旧装配入口。提案只由 ChapterRebaseRunner 记录，不能在写前自动采纳。 */
    public EffectivePlanService(ChapterRebaseService ignored) {}

    public enum ResolutionStatus {
        UNCHANGED,
        PATCHED_L0,
        PATCHED_L1,
        REPLANNED_L2,
        BLOCKED
    }

    @FunctionalInterface
    public interface SingleChapterReplanner {
        ChapterPlanItemEntity replan(ChapterPlanItemEntity original, PlanImpactPolicy.ImpactReport report, String guidance) throws Exception;
    }

    public record PrepareRequest(
            StoryVO storyVO,
            StoryContextEntity storyContext,
            ChapterPlanItemEntity candidateItem,
            List<ChapterSummaryEntity> history,
            StageBlueprintEntity stageBlueprint,
            Path storyDir,
            Path runDir,
            StoryProperties.NarrativeProperties narrativeProperties,
            boolean rebaseLlmAllowed,
            Map<String, Integer> replanAttemptsByCause,
            SingleChapterReplanner singleChapterReplanner) {
    }

    public record PrepareResult(
            ResolutionStatus status,
            ChapterPlanItemEntity effectiveItem,
            PlanImpactPolicy.ImpactReport impactReport,
            RoutePatch appliedPatch,
            String eventStagnationNotice,
            String blockReason) {

        public boolean isBlocked() {
            return status == ResolutionStatus.BLOCKED;
        }
    }

    private static PlanImpactPolicy.ImpactReport analyze(ChapterPlanItemEntity item,
            NarrativeReplay.NarrativeView view, CharacterStateProjector.Snapshot snapshot,
            Function<ChapterPlanItemEntity, HydratedFacts> reviewer) {
        var facts = reviewer.apply(item);
        return PlanImpactPolicy.analyze(item, view, snapshot, facts.verifiedReferences(), facts.resolvedItem());
    }

    public PrepareResult prepare(PrepareRequest req) {
        return prepare(req, item -> new HydratedFacts(item, Set.of(), false));
    }

    public PrepareResult prepare(PrepareRequest req, Function<ChapterPlanItemEntity, HydratedFacts> reviewer) {
        if (req == null || req.candidateItem() == null) {
            return new PrepareResult(ResolutionStatus.UNCHANGED, req == null ? null : req.candidateItem(),
                    PlanImpactPolicy.ImpactReport.empty(), null, null, null);
        }
        ChapterPlanItemEntity original = req.candidateItem();
        StoryProperties.NarrativeProperties props = req.narrativeProperties();
        if (props == null || props.getMode() != StoryProperties.NarrativeProperties.Mode.APPLY) {
            return new PrepareResult(ResolutionStatus.UNCHANGED, original,
                    PlanImpactPolicy.ImpactReport.empty(), null, null, null);
        }

        String routeIssue = EffectiveRoutePolicy.issue(req.stageBlueprint(), original, req.history());
        if (routeIssue != null) {
            return new PrepareResult(ResolutionStatus.BLOCKED, original, PlanImpactPolicy.ImpactReport.empty(),
                    null, null, "第 " + original.getChapterNo() + " 章 " + routeIssue);
        }
        original = withAuthorBasis(original, req.storyContext());
        int chapterNo = original.getChapterNo() == null ? 0 : original.getChapterNo();
        int stallThreshold = Math.max(1, props.getStallReviewAfterTouches());
        NarrativeReplay.NarrativeView priorView = NarrativeReplay.through(req.history(), chapterNo - 1, stallThreshold);
        CharacterStateProjector.Snapshot charSnapshot = CharacterStateProjector.project(req.history(), chapterNo);

        PlanImpactPolicy.ImpactReport initialReport = analyze(original, priorView, charSnapshot, reviewer);
        String stagnationNotice = buildEventStagnationNotice(original, priorView, initialReport);
        StoryProperties.NarrativeProperties.AutoScope maxScope = props.getMaxAutoScope() == null
                ? StoryProperties.NarrativeProperties.AutoScope.NONE
                : props.getMaxAutoScope();

        // 无硬冲突（NONE 或 L0）：冻结绑定直接放行
        if (!initialReport.hasHardConflict()) {
            ResolutionStatus status = initialReport.maxScope() == RoutePatch.Scope.L0
                    ? ResolutionStatus.PATCHED_L0
                    : ResolutionStatus.UNCHANGED;
            ChapterPlanItemEntity frozen = freezeBinding(original, priorView, charSnapshot, req.stageBlueprint(), null, props);
            return new PrepareResult(status, frozen, initialReport, null, stagnationNotice, null);
        }

        // APPLY + NONE：只冻结并告警，不自动修改也不阻断
        if (maxScope == StoryProperties.NarrativeProperties.AutoScope.NONE) {
            log.info("第 {} 章命中计划影响（{}），当前 max-auto-scope=NONE 仅观测不自动修改",
                    chapterNo, initialReport.maxScope());
            ChapterPlanItemEntity frozen = freezeBinding(original, priorView, charSnapshot, req.stageBlueprint(), null, props);
            return new PrepareResult(ResolutionStatus.UNCHANGED, frozen, initialReport, null, stagnationNotice, null);
        }

        // L1 只允许确定性防重演修补。
        if (initialReport.maxScope() == RoutePatch.Scope.L1) {
            ChapterPlanItemEntity patched = tryDeterministicL1Patch(original, initialReport);
            if (patched != null) {
                List<String> violations = validateL1Candidate(original, patched);
                PlanImpactPolicy.ImpactReport afterPatch = violations.isEmpty()
                        ? analyze(patched, priorView, charSnapshot, reviewer)
                        : initialReport;
                if (violations.isEmpty() && !afterPatch.hasHardConflict()) {
                    RoutePatch patch = buildAppliedPatch("P" + chapterNo + "-L1", chapterNo, RoutePatch.Scope.L1,
                            initialReport, RoutePatch.OperationKind.ADD_FORBIDDEN_ACTION, "确定性防重演场景补丁");
                    ChapterPlanItemEntity frozen = freezeBinding(patched, priorView, charSnapshot,
                            req.stageBlueprint(), patch.patchId(), props);
                    return new PrepareResult(ResolutionStatus.PATCHED_L1, frozen, afterPatch, patch, stagnationNotice, null);
                }
            }
        }

        // L2（或 L1 补丁未能消解硬冲突升级）：需要 maxAutoScope >= L2
        if (maxScope.ordinal() < StoryProperties.NarrativeProperties.AutoScope.L2.ordinal()) {
            String reason = "第 " + chapterNo + " 章计划存在未解决硬冲突（需 "
                    + initialReport.maxScope() + "，当前上限 " + maxScope + "）：" + summarizeFindings(initialReport);
            return new PrepareResult(ResolutionStatus.BLOCKED, original, initialReport, null, stagnationNotice, reason);
        }

        Map<String, Integer> attemptsMap = req.replanAttemptsByCause() != null ? req.replanAttemptsByCause() : new HashMap<>();
        String causeKey = chapterNo + ":" + initialReport.causeHash();
        int maxReplans = Math.max(0, props.getMaxReplansPerCause());
        int usedAttempts = attemptsMap.getOrDefault(causeKey, 0);
        if (usedAttempts >= maxReplans || req.singleChapterReplanner() == null) {
            String reason = "第 " + chapterNo + " 章因同一原因触发重排已达上限或重排器不可用：" + summarizeFindings(initialReport);
            return new PrepareResult(ResolutionStatus.BLOCKED, original, initialReport, null, stagnationNotice, reason);
        }

        attemptsMap.put(causeKey, usedAttempts + 1);
        String guidance = buildReplanGuidance(initialReport, priorView, original);
        try {
            ChapterPlanItemEntity replanned = req.singleChapterReplanner().replan(ScenePlanPolicy.copyWithScenes(original, original.getScenes()), initialReport, guidance);
            if (replanned == null || !Objects.equals(replanned.getChapterNo(), original.getChapterNo())) {
                String reason = "第 " + chapterNo + " 章 L2 单章重排未返回有效同章计划";
                return new PrepareResult(ResolutionStatus.BLOCKED, original, initialReport, null, stagnationNotice, reason);
            }
            // 不允许回调借用同一对象抹去旧约束。必须看到行动真正改变。
            if (!safeReplacement(original, replanned, initialReport, priorView, charSnapshot)
                    || EffectiveRoutePolicy.issue(req.stageBlueprint(), replanned, req.history()) != null) {
                return new PrepareResult(ResolutionStatus.BLOCKED, original, initialReport, null, stagnationNotice,
                        "单章重排未替换失效行动，或遗漏原计划的依赖、路线和作者约束");
            }
            ScenePlanPolicy.normalize(replanned);
            PlanImpactPolicy.ImpactReport afterReplan = analyze(replanned, priorView, charSnapshot, reviewer);
            if (afterReplan.hasHardConflict()) {
                String reason = "第 " + chapterNo + " 章 L2 重排后仍存在事实冲突：" + summarizeFindings(afterReplan);
                return new PrepareResult(ResolutionStatus.BLOCKED, original, afterReplan, null, stagnationNotice, reason);
            }
            RoutePatch patch = buildAppliedPatch("P" + chapterNo + "-L2", chapterNo, RoutePatch.Scope.L2,
                    initialReport, RoutePatch.OperationKind.REPLACE_BEAT, "受控单章 L2 重排");
            ChapterPlanItemEntity frozen = freezeBinding(replanned, priorView, charSnapshot,
                    req.stageBlueprint(), patch.patchId(), props);
            String effectiveNotice = buildEventStagnationNotice(frozen, priorView, afterReplan);
            return new PrepareResult(ResolutionStatus.REPLANNED_L2, frozen, afterReplan, patch, effectiveNotice, null);
        } catch (Exception e) {
            LlmErrorClassifier.rethrowControlSignal(e);
            String reason = "第 " + chapterNo + " 章 L2 单章重排失败：" + e.getMessage();
            return new PrepareResult(ResolutionStatus.BLOCKED, original, initialReport, null, stagnationNotice, reason);
        }
    }

    /**
     * 独立 L1 补丁不变量校验（T11）：拒绝改章号/标题/主线推进/章型、拒绝新增场外人物、拒绝修改场数或 sceneId，
     * 拒绝未通过 {@link ScenePlanPolicy#violations} 的越权补丁。
     */
    public static List<String> validateL1Candidate(ChapterPlanItemEntity original, ChapterPlanItemEntity candidate) {
        List<String> violations = new ArrayList<>();
        if (original == null || candidate == null) {
            violations.add("L1_NULL_PLAN");
            return violations;
        }
        if (!Objects.equals(original.getChapterNo(), candidate.getChapterNo())) {
            violations.add("L1_LOCKED_CHAPTER_NO");
        }
        if (!Objects.equals(original.getTitle(), candidate.getTitle())) {
            violations.add("L1_LOCKED_TITLE");
        }
        if (!Objects.equals(original.getMainLineAdvance(), candidate.getMainLineAdvance())) {
            violations.add("L1_LOCKED_MAINLINE_ADVANCE");
        }
        if (!Objects.equals(original.getChapterType(), candidate.getChapterType())) {
            violations.add("L1_LOCKED_CHAPTER_TYPE");
        }
        List<ScenePlan> origScenes = original.getScenes() == null ? List.of() : original.getScenes();
        List<ScenePlan> candScenes = candidate.getScenes() == null ? List.of() : candidate.getScenes();
        if (origScenes.size() != candScenes.size()) {
            violations.add("L1_SCENE_COUNT_CHANGED");
            return violations;
        }
        Set<String> originalCast = new HashSet<>();
        if (original.getCharacters() != null) {
            originalCast.addAll(original.getCharacters());
        }
        for (int i = 0; i < origScenes.size(); i++) {
            ScenePlan oScene = origScenes.get(i);
            ScenePlan cScene = candScenes.get(i);
            if (oScene == null || cScene == null || !Objects.equals(oScene.id(), cScene.id())) {
                violations.add("L1_SCENE_ID_CHANGED:" + i);
                continue;
            }
            if (cScene.characters() != null) {
                for (String c : cScene.characters()) {
                    if (StringUtils.isNotBlank(c) && !originalCast.contains(c) && !oScene.characters().contains(c)) {
                        violations.add("L1_NEW_CHARACTER:" + c);
                    }
                }
            }
            if (cScene.causality() != null && cScene.causality().actors() != null) {
                for (SceneCausality.ActorInput actor : cScene.causality().actors()) {
                    if (actor != null && StringUtils.isNotBlank(actor.character())
                            && !originalCast.contains(actor.character())
                            && (oScene.characters() == null || !oScene.characters().contains(actor.character()))) {
                        violations.add("L1_NEW_ACTOR:" + actor.character());
                    }
                }
            }
        }
        violations.addAll(ScenePlanPolicy.violations(candidate));
        return violations;
    }

    private ChapterPlanItemEntity tryDeterministicL1Patch(ChapterPlanItemEntity original, PlanImpactPolicy.ImpactReport report) {
        if (original.getScenes() == null || original.getScenes().isEmpty()) {
            return null;
        }
        var conflicts = report.findings().stream().filter(PlanImpactPolicy.ImpactFinding::hardConflict)
                .map(PlanImpactPolicy.ImpactFinding::conflict).filter(Objects::nonNull).toList();
        if (conflicts.isEmpty()) return null;
        List<ScenePlan> updatedScenes = new ArrayList<>();
        boolean changed = false;
        for (ScenePlan scene : original.getScenes()) {
            SceneCausality causality = scene == null ? null : scene.causality();
            if (causality == null || causality.steps() == null) {
                updatedScenes.add(scene);
                continue;
            }
            List<SceneCausality.CausalStep> filteredSteps = new ArrayList<>();
            LinkedHashSet<String> forbidden = new LinkedHashSet<>();
            if (causality.forbiddenActions() != null) forbidden.addAll(causality.forbiddenActions());
            for (int i = 0; i < causality.steps().size(); i++) {
                var step = causality.steps().get(i);
                int index = i;
                var hit = conflicts.stream().filter(c -> c.matches(scene, index, step)).findFirst();
                if (hit.isEmpty()) {
                    filteredSteps.add(step);
                } else {
                    var conflict = hit.get();
                    forbidden.add("「" + conflict.subject() + "」已处于「" + conflict.verifiedStatus()
                            + "」，不得重演：" + conflict.conflictingStepAction());
                }
            }
            if (filteredSteps.size() == causality.steps().size()) {
                updatedScenes.add(scene);
                continue;
            }
            if (filteredSteps.isEmpty()) return null;
            changed = true;
            var next = new SceneCausality(causality.actors(), filteredSteps, causality.terms(),
                    causality.constraints(), causality.verificationObligations(), List.copyOf(forbidden));
            updatedScenes.add(new ScenePlan(scene.id(), scene.characters(), scene.intention(), scene.resistance(),
                    scene.entryStates(), scene.outcome(), scene.function(), scene.milestoneRefs(),
                    scene.location(), scene.time(), next, scene.subtext()));
        }
        if (!changed) {
            return null;
        }
        ChapterPlanItemEntity copy = ScenePlanPolicy.copyWithScenes(original, updatedScenes);
        ScenePlanPolicy.normalize(copy);
        return copy;
    }

    private ChapterPlanItemEntity freezeBinding(ChapterPlanItemEntity item,
                                                NarrativeReplay.NarrativeView priorView,
                                                CharacterStateProjector.Snapshot charSnapshot,
                                                StageBlueprintEntity stageBlueprint,
                                                String appliedPatchId,
                                                StoryProperties.NarrativeProperties props) {
        ChapterPlanItemEntity copy = ScenePlanPolicy.copyWithScenes(item, item.getScenes());
        copy.setPlanBinding(null);
        String basePlanHash = DeliveryReviewPolicy.contract(copy).planHash();

        PlanBinding existing = item.getPlanBinding();
        String objectiveId = existing != null && existing.objectiveId() != null
                ? existing.objectiveId()
                : (stageBlueprint == null || stageBlueprint.getStageNo() == null
                ? null : "stage-" + stageBlueprint.getStageNo());
        Integer routeRevision = existing != null && existing.routeRevision() != null ? existing.routeRevision() : 1;

        LinkedHashSet<String> eventRefs = new LinkedHashSet<>();
        if (existing != null && existing.eventRefs() != null) {
            eventRefs.addAll(existing.eventRefs());
        }
        PlanBinding binding = new PlanBinding(
                copy.getChapterNo(),
                basePlanHash,
                objectiveId,
                routeRevision,
                priorView == null ? null : priorView.viewHash(),
                charSnapshot == null ? null : charSnapshot.hash(),
                eventRefs.isEmpty() ? List.of() : List.copyOf(eventRefs),
                existing == null ? List.of() : existing.dependsOn(),
                existing == null ? List.of() : existing.lockedRefs(),
                appliedPatchId,
                props == null ? "narrative-v1" : props.getPolicyVersion());
        copy.setPlanBinding(binding);
        return copy;
    }

    private static RoutePatch buildAppliedPatch(String patchId,
                                                int chapterNo,
                                                RoutePatch.Scope scope,
                                                PlanImpactPolicy.ImpactReport report,
                                                RoutePatch.OperationKind opKind,
                                                String detail) {
        List<String> causes = report.findings().stream()
                .filter(PlanImpactPolicy.ImpactFinding::hardConflict)
                .map(f -> Objects.toString(f.causeRef(), f.code()))
                .distinct()
                .toList();
        List<RoutePatch.Operation> ops = List.of(new RoutePatch.Operation(
                opKind, "chapter-" + chapterNo, detail, summarizeFindings(report)));
        return new RoutePatch(
                patchId, chapterNo, scope, causes, List.of(),
                report.invalidatedSceneIds(), ops, RoutePatch.Status.APPLIED, null);
    }

    private static String buildEventStagnationNotice(ChapterPlanItemEntity item,
                                                     NarrativeReplay.NarrativeView priorView,
                                                     PlanImpactPolicy.ImpactReport report) {
        if (report == null) return null;
        List<String> stalledLabels = selectRelevantStalledLabels(item, priorView, report.stalledEventIds());
        List<String> selectedConsequences = selectRelevantConsequences(item, priorView, report.unconsumedConsequences());
        if (stalledLabels.isEmpty() && selectedConsequences.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        if (!stalledLabels.isEmpty()) {
            sb.append("在途事项[").append(String.join("、", stalledLabels))
                    .append("]已连续触达却未形成新进展：请在既有场景范围内写入真实的新选择、关系/认知变化或后果，或压缩机械等待。");
        }
        if (!selectedConsequences.isEmpty()) {
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            List<String> displays = selectedConsequences.stream()
                    .map(ref -> StringUtils.left(EventEvidenceBinder.consequenceDisplayText(ref), 60))
                    .filter(StringUtils::isNotBlank)
                    .toList();
            if (!displays.isEmpty()) {
                sb.append("与本章相关的待承接余波：").append(String.join("、", displays)).append("。");
                int remaining = Math.max(0, report.unconsumedConsequences().size() - selectedConsequences.size());
                if (remaining > 0) {
                    sb.append("（其余 ").append(remaining).append(" 项留在账本中，相关时再承接）");
                }
            }
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    private static List<String> selectRelevantStalledLabels(ChapterPlanItemEntity item,
                                                            NarrativeReplay.NarrativeView priorView,
                                                            List<String> stalledIds) {
        if (stalledIds == null || stalledIds.isEmpty() || priorView == null) return List.of();
        Set<String> selectedEvents = EventEvidenceBinder.selectedEventIds(item);
        List<String> cast = item == null || item.getCharacters() == null ? List.of() : item.getCharacters();
        List<String> direct = new ArrayList<>();
        List<String> fallback = new ArrayList<>();
        for (String id : stalledIds) {
            var state = priorView.eventOf(id);
            if (state == null || state.definition() == null || !priorView.isEventTrusted(state.definition().eventId())) {
                continue;
            }
            String label = StringUtils.left(StringUtils.trimToEmpty(state.definition().question()), 48);
            if (StringUtils.isBlank(label)) continue;
            var owners = state.definition().ownerIds();
            boolean explicit = selectedEvents.contains(state.definition().eventId());
            boolean castHit = !cast.isEmpty() && owners != null && !owners.isEmpty()
                    && !java.util.Collections.disjoint(owners, cast);
            if (explicit || castHit) {
                if (!direct.contains(label)) direct.add(label);
            } else if (cast.isEmpty() || owners == null || owners.isEmpty()) {
                if (!fallback.contains(label)) fallback.add(label);
            }
        }
        List<String> merged = new ArrayList<>(MAX_NOTICE_STALLED_EVENTS);
        for (String l : direct) {
            if (merged.size() >= MAX_NOTICE_STALLED_EVENTS) break;
            merged.add(l);
        }
        for (String l : fallback) {
            if (merged.size() >= MAX_NOTICE_STALLED_EVENTS) break;
            if (!merged.contains(l)) merged.add(l);
        }
        return merged;
    }

    private static List<String> selectRelevantConsequences(ChapterPlanItemEntity item,
                                                           NarrativeReplay.NarrativeView priorView,
                                                           List<String> allUnconsumed) {
        if (allUnconsumed == null || allUnconsumed.isEmpty()) return List.of();
        Set<String> selectedConsequences = EventEvidenceBinder.selectedConsequenceRefs(item);
        Set<String> selectedEvents = EventEvidenceBinder.selectedEventIds(item);
        List<String> cast = item == null || item.getCharacters() == null ? List.of() : item.getCharacters();
        LinkedHashSet<String> chosen = new LinkedHashSet<>();

        // 1. 缓存计划只能提高优先级，不能让失效的证据重新进入写前提醒。
        for (String ref : selectedConsequences) {
            if (allUnconsumed.contains(ref) && (priorView == null
                    || priorView.isEventTrusted(EventEvidenceBinder.eventIdOfConsequence(ref)))) {
                chosen.add(ref);
                if (chosen.size() >= MAX_NOTICE_CONSEQUENCES) return List.copyOf(chosen);
            }
        }
        // 2. 本章选中事件或出场人物相关的待承接后果（按 FIFO 顺序）
        for (String ref : allUnconsumed) {
            if (chosen.contains(ref)) continue;
            String eventId = EventEvidenceBinder.eventIdOfConsequence(ref);
            var state = priorView == null || eventId == null ? null : priorView.eventOf(eventId);
            if (state != null && state.definition() != null && !priorView.isEventTrusted(state.definition().eventId())) {
                continue;
            }
            var owners = state == null || state.definition() == null ? List.<String>of() : state.definition().ownerIds();
            boolean explicitEvent = eventId != null && selectedEvents.contains(eventId);
            boolean castHit = !cast.isEmpty() && owners != null && !owners.isEmpty()
                    && !java.util.Collections.disjoint(owners, cast);
            if (explicitEvent || castHit) {
                chosen.add(ref);
                if (chosen.size() >= MAX_NOTICE_CONSEQUENCES) return List.copyOf(chosen);
            }
        }
        // 3. 若仍未满且存在无人物归属/无人物过滤的规划焦点后果，按同源焦点最多补齐到上限
        List<String> focus = priorView == null
                ? allUnconsumed.stream().limit(MAX_NOTICE_CONSEQUENCES).toList()
                : EventEvidenceBinder.focusConsequences(priorView, selectedConsequences, MAX_NOTICE_CONSEQUENCES);
        for (String ref : focus) {
            if (chosen.contains(ref) || !allUnconsumed.contains(ref)) continue;
            String eventId = EventEvidenceBinder.eventIdOfConsequence(ref);
            var state = priorView == null || eventId == null ? null : priorView.eventOf(eventId);
            var owners = state == null || state.definition() == null ? List.<String>of() : state.definition().ownerIds();
            if (cast.isEmpty() || owners == null || owners.isEmpty()) {
                chosen.add(ref);
                if (chosen.size() >= MAX_NOTICE_CONSEQUENCES) break;
            }
        }
        return List.copyOf(chosen);
    }

    private static String buildReplanGuidance(PlanImpactPolicy.ImpactReport report,
                                              NarrativeReplay.NarrativeView priorView,
                                              ChapterPlanItemEntity item) {
        StringBuilder sb = new StringBuilder("【写前冲突重排约束】原章计划因已确认前情失效，请避开以下过期前提并给出合理新推进：");
        for (PlanImpactPolicy.ImpactFinding finding : report.findings()) {
            if (finding.hardConflict()) {
                sb.append("\n- ").append(finding.detail());
            }
        }
        List<String> relevantConsequences = selectRelevantConsequences(item, priorView, report.unconsumedConsequences());
        if (!relevantConsequences.isEmpty()) {
            List<String> displays = relevantConsequences.stream()
                    .map(ref -> StringUtils.left(EventEvidenceBinder.consequenceDisplayText(ref), 60))
                    .filter(StringUtils::isNotBlank)
                    .toList();
            if (!displays.isEmpty()) {
                sb.append("\n- 可顺势承接的已关闭事件后果：").append(String.join("、", displays));
            }
        }
        return sb.toString();
    }

    private static String summarizeFindings(PlanImpactPolicy.ImpactReport report) {
        return report.findings().stream()
                .filter(PlanImpactPolicy.ImpactFinding::hardConflict)
                .map(PlanImpactPolicy.ImpactFinding::detail)
                .findFirst()
                .orElse("计划前提与已确认前情存在冲突");
    }

    public static ChapterPlanItemEntity withAuthorBasis(ChapterPlanItemEntity original, StoryContextEntity context) {
        var author = context == null ? null : context.getStoryAuthoring();
        if (author == null || original.getChapterNo() == null
                || original.getChapterNo() < author.effectiveFromChapter() || StringUtils.isBlank(author.hash())) return original;
        var b = original.getPlanBinding();
        var locks = new LinkedHashSet<String>();
        if (b != null && b.lockedRefs() != null) locks.addAll(b.lockedRefs());
        locks.add("author:" + author.hash());
        var item = ScenePlanPolicy.copyWithScenes(original, original.getScenes());
        item.setPlanBinding(new PlanBinding(original.getChapterNo(), null, b == null ? null : b.objectiveId(),
                b == null ? null : b.routeRevision(), null, null, b == null ? null : b.eventRefs(),
                b == null ? null : b.dependsOn(), List.copyOf(locks), null, null));
        return item;
    }

    private static boolean safeReplacement(ChapterPlanItemEntity before, ChapterPlanItemEntity after,
                                           PlanImpactPolicy.ImpactReport report,
                                           NarrativeReplay.NarrativeView priorView,
                                           CharacterStateProjector.Snapshot charSnapshot) {
        var old = before.getPlanBinding();
        var next = after.getPlanBinding();
        if (old != null) {
            if (next == null || !Objects.equals(old.objectiveId(), next.objectiveId())
                    || !Objects.equals(old.routeRevision(), next.routeRevision())
                    || !safe(next.lockedRefs()).containsAll(safe(old.lockedRefs()))) return false;
            for (var dep : safe(old.dependsOn())) {
                if (dep == null) continue;
                boolean chapterScopedPremise = (dep.kind() == PlanBinding.DependencyKind.REQUIRES_OPEN
                        || dep.kind() == PlanBinding.DependencyKind.REQUIRES_STATE
                        || dep.kind() == PlanBinding.DependencyKind.SOFT_MOTIVE)
                        && "CHAPTER".equalsIgnoreCase(dep.scope());
                boolean invalid = (dep.kind() == PlanBinding.DependencyKind.REQUIRES_OPEN
                        || dep.kind() == PlanBinding.DependencyKind.REQUIRES_STATE)
                        && report.findings().stream().anyMatch(hit -> hit.hardConflict()
                        && dep.targetId() != null && dep.targetId().equals(hit.targetId()));
                // 章内可选前提允许重排改道后不再引用，但绝不能把已失效前提带回；路线/阶段/作者硬依赖必须原样保留。
                if (invalid) {
                    if (safe(next.dependsOn()).contains(dep)) return false;
                    continue;
                }
                if (!chapterScopedPremise && !safe(next.dependsOn()).contains(dep)) return false;
            }
        }
        if (safe(after.getScenes()).isEmpty() || !ScenePlanPolicy.violations(after).isEmpty()) return false;
        for (var hit : report.findings()) {
            if (!hit.hardConflict()) continue;
            List<ScenePlan> scopeScenes = affectedScenes(before, hit, priorView, charSnapshot);
            boolean changed = false;
            for (var scene : scopeScenes) {
                if (scene == null) continue;
                if (hit.conflict() != null && safe(after.getScenes()).stream().filter(Objects::nonNull)
                        .anyMatch(s -> s.causality() != null && safe(s.causality().steps()).stream()
                                .anyMatch(step -> step != null && hit.conflict().conflictingStepAction().equals(step.action()))))
                    return false;
                boolean unchanged = safe(after.getScenes()).stream().filter(Objects::nonNull).anyMatch(s ->
                        Objects.equals(s.intention(), scene.intention()) && Objects.equals(s.outcome(), scene.outcome())
                        || scene.causality() != null && !safe(scene.causality().steps()).isEmpty() && s.causality() != null
                        && Objects.equals(scene.causality().steps(), s.causality().steps()));
                if (!unchanged) changed = true;
                else if (hit.sceneId() != null) return false;
            }
            if (!changed) return false;
        }
        return true;
    }

    /** 定位受硬冲突影响的场景集合：有明确 sceneId 时限定该场；章级前提冲突按结构化人物/引用字段缩小到相关场。 */
    private static List<ScenePlan> affectedScenes(ChapterPlanItemEntity before,
                                                  PlanImpactPolicy.ImpactFinding hit,
                                                  NarrativeReplay.NarrativeView priorView,
                                                  CharacterStateProjector.Snapshot charSnapshot) {
        List<ScenePlan> all = safe(before.getScenes()).stream().filter(Objects::nonNull).toList();
        if (hit.sceneId() != null) {
            return all.stream().filter(s -> hit.sceneId().equals(s.id())).toList();
        }
        String targetId = hit.targetId();
        if (StringUtils.isBlank(targetId)) {
            return all;
        }
        Set<String> relatedChars = new LinkedHashSet<>();
        String subjectChar = resolveTargetCharacter(charSnapshot, targetId);
        if (subjectChar != null) {
            relatedChars.add(subjectChar);
        }
        if (priorView != null) {
            var eventState = priorView.eventOf(targetId);
            if (eventState != null && eventState.definition() != null && eventState.definition().ownerIds() != null) {
                for (String owner : eventState.definition().ownerIds()) {
                    if (StringUtils.isNotBlank(owner)) relatedChars.add(owner.trim());
                }
            }
        }
        List<ScenePlan> matched = new ArrayList<>();
        for (ScenePlan scene : all) {
            boolean refsTarget = safe(scene.milestoneRefs()).contains(targetId)
                    || safe(scene.entryStates()).stream().filter(Objects::nonNull)
                    .anyMatch(e -> targetId.equals(e.subject())
                            || (!relatedChars.isEmpty() && e.subject() != null
                            && relatedChars.stream().anyMatch(e.subject()::contains)));
            boolean involvesChar = !relatedChars.isEmpty() && (
                    safe(scene.characters()).stream().anyMatch(relatedChars::contains)
                    || (scene.causality() != null && safe(scene.causality().actors()).stream()
                    .anyMatch(a -> a != null && relatedChars.contains(a.character()))));
            if (refsTarget || involvesChar) {
                matched.add(scene);
            }
        }
        return matched.isEmpty() ? all : matched;
    }

    private static String resolveTargetCharacter(CharacterStateProjector.Snapshot snapshot, String targetId) {
        if (snapshot == null || snapshot.facts() == null || StringUtils.isBlank(targetId)) {
            return null;
        }
        var direct = snapshot.facts().get(targetId);
        if (direct != null && StringUtils.isNotBlank(direct.character())) {
            return direct.character().trim();
        }
        for (var effect : snapshot.facts().values()) {
            if (effect != null && StringUtils.isNotBlank(effect.character())
                    && (targetId.equals(effect.factId()) || targetId.equals(effect.effectId())
                    || targetId.equals(effect.character() + ":" + effect.key()))) {
                return effect.character().trim();
            }
        }
        return null;
    }

    private static <T> List<T> safe(List<T> values) { return values == null ? List.of() : values; }

}
