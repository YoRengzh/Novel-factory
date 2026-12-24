package cn.novel.yonren.domain.novel.service.armory.node;

import cn.novel.yonren.domain.novel.service.armory.narrative.EffectiveRoutePolicy;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.service.armory.narrative.StageDecisionSupport;
import cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeEvidenceRange;
import cn.novel.yonren.domain.framework.StrategyHandler;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.aggregate.StoryGenerateResultAggregate;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.AbstractArmorySupport;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmInvokeService;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowScheduleService;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowSettlementService;
import cn.novel.yonren.domain.novel.service.armory.memory.OutlineSegmentParser;
import cn.novel.yonren.domain.novel.service.armory.memory.RollingOutlineService;
import cn.novel.yonren.domain.novel.service.armory.memory.StageExitReviewService;
import cn.novel.yonren.domain.novel.service.armory.plan.StoryPacing;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.domain.novel.service.armory.quality.SuspenseLadderPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.NarrativeProgressionPolicy;
import cn.novel.yonren.domain.novel.service.job.GenerationJob;
import cn.novel.yonren.types.enums.PromptScene;
import com.alibaba.fastjson2.JSON;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

/**
 * 批次开始只准备当前阶段。跨阶段时由 ChapterWorker 在上一阶段末章提交后再次调用，
 * 使用实写摘要、退出核验和伏笔结算生成下一版。已有覆盖区间直接复用。
 * 生成失败时允许无蓝图规划。批内新增的蓝图和排期随下一章一起提交。
 */
@Service
@Slf4j
public class BuildStageBlueprintNode extends AbstractArmorySupport {

    @Resource
    private BuildChapterPlanPromptNode buildChapterPlanPromptNode;

    @Resource
    private StoryProperties storyProperties;

    @Resource
    private RollingOutlineService rollingOutlineService;

    @Resource
    private LlmInvokeService llmInvokeService;

    @Resource
    private ChapterMemoryService chapterMemoryService;

    @Resource
    private StageExitReviewService stageExitReviewService;

    @Resource
    private ForeshadowSettlementService foreshadowSettlementService;

    /** 阶段出口裁决判 DONE 的线要回写排期表（置 PAID），否则下一段仍会把它当欠账反复下令 */
    @Resource
    private ForeshadowScheduleService foreshadowScheduleService;

    @Resource
    private IStoryRepository storyRepository;

    @Autowired(required = false)
    @Qualifier("parallelLlmExecutor")
    private Executor parallelLlmExecutor;

    void setParallelLlmExecutor(Executor parallelLlmExecutor) {
        this.parallelLlmExecutor = parallelLlmExecutor;
    }

    @Override
    public StrategyHandler<ArmoryCommandEntity, DefaultArmoryFactory.DynamicContext, StoryGenerateResultAggregate> get(ArmoryCommandEntity requestParameter, DefaultArmoryFactory.DynamicContext dynamicContext) {
        return buildChapterPlanPromptNode;
    }

    @Override
    public StoryGenerateResultAggregate doApply(ArmoryCommandEntity requestParameter, DefaultArmoryFactory.DynamicContext dynamicContext) throws Exception {
        log.info("装配 BuildStageBlueprintNode - 阶段蓝图（滚动大纲）");
        prepareBlueprint(requestParameter, dynamicContext);
        return router(requestParameter, dynamicContext);
    }

    void prepareBlueprint(ArmoryCommandEntity requestParameter, DefaultArmoryFactory.DynamicContext dynamicContext) {
        prepareStageAt(requestParameter, dynamicContext, dynamicContext.getChapterOffset());
    }

    /** 只准备下一个实际要写的阶段。批内越界时，上一阶段已由 worker 核验、清账并提交。 */
    public StageBlueprintEntity prepareStageAt(ArmoryCommandEntity requestParameter,
                                               DefaultArmoryFactory.DynamicContext dynamicContext,
                                               int writtenThrough) {
        int cursor = writtenThrough + 1;
        StoryContextEntity storyContext = requestParameter.getStoryContextEntity();
        Integer hardTotal = dynamicContext.getMaxChapterCount();
        var outline = OutlineSegmentParser.parse(storyContext.getChapterGoal());
        List<ChapterSummaryEntity> written = throughChapter(dynamicContext.getChapterSummaries(), writtenThrough);
        List<StageBlueprintEntity> blueprints = reconcileStageCoverage(dynamicContext, outline, hardTotal, writtenThrough);
        int batchEnd = dynamicContext.getChapterOffset() + storyContext.getChapterCount();
        if (hardTotal != null && hardTotal > 0) {
            batchEnd = Math.min(batchEnd, hardTotal);
        }

        dynamicContext.setStageBlueprints(blueprints.isEmpty() ? null : blueprints);
        dynamicContext.setStageBlueprint(null);
        if (cursor > batchEnd) return null;
        StageBlueprintEntity blueprint = rollingOutlineService.stageAt(blueprints, cursor);
        if (blueprint == null) {
            GenerationJob planJob = dynamicContext.getJob();
            if (planJob != null) {
                planJob.checkActive();
            }
            StageBlueprintEntity previous = rollingOutlineService.latestOf(blueprints);
            var window = rollingOutlineService.nextWindow(previous, cursor);
            var scope = rollingOutlineService.stageScope(window, hardTotal, outline,
                    volumeAt(dynamicContext, window.startChapter()));
            if (scope.bounds().max() < window.startChapter()) {
                return null;
            }
            if (writtenThrough == dynamicContext.getChapterOffset() && stageEndWasWritten(previous, written)) {
                reviewCompletedStage(requestParameter, dynamicContext, previous, written);
            }
            for (int attempt = 1; attempt <= 2 && blueprint == null; attempt++) {
                if (planJob != null) {
                    planJob.checkActive();
                }
                if (attempt > 1) {
                    log.warn("阶段蓝图生成/解析失败，自动重试一次");
                }
                blueprint = generateForWindow(requestParameter, dynamicContext, previous, scope, written);
            }
            if (blueprint == null) {
                log.warn("第 {} 章起阶段蓝图生成失败（含重试），不阻断剩余章段规划", cursor);
                dynamicContext.setStageBlueprint(previous);
                return null;
            }
            blueprints.add(blueprint);
        } else {
            log.info("阶段蓝图复用：第{}阶段（第{}-{}章），下一章 {}", blueprint.getStageNo(),
                    blueprint.getStartChapter(), blueprint.getEndChapter(), cursor);
        }
        EffectiveRoutePolicy.project(blueprints, blueprint, written, writtenThrough, hardTotal,
                dynamicContext.getForeshadowSchedules(), storyProperties == null ? null : storyProperties.getNarrative());
        // 长阶段超出本批时，不把它的完整时间预算强行压进当前小批。
        if (blueprint.getEndChapter() <= batchEnd) {
            wirePacingFields(storyContext, written, blueprint);
        } else {
            clearPacingFields(blueprint);
        }
        dynamicContext.setStageBlueprints(blueprints);
        dynamicContext.setStageBlueprint(blueprint);
        return blueprint;
    }

    private void reviewCompletedStage(ArmoryCommandEntity requestParameter,
                                      DefaultArmoryFactory.DynamicContext dynamicContext,
                                      StageBlueprintEntity previous, List<ChapterSummaryEntity> written) {
        // 两个核验只看已写到上一阶段末章的证据；新阶段模型重试不重复核验/清账。
        List<ChapterSummaryEntity> evidence = throughChapter(written, previous.getEndChapter());
        if (parallelLlmExecutor != null) {
            CompletableFuture<BreakerReview> settlement = CompletableFuture.supplyAsync(
                    () -> reviewMissedBreakerForeshadows(requestParameter, dynamicContext, previous, evidence),
                    parallelLlmExecutor);
            try {
                reviewPreviousExitConditions(requestParameter, dynamicContext, previous, evidence);
                applyBreakerReview(dynamicContext, previous, awaitFuture(settlement), evidence);
            } finally {
                if (!settlement.isDone()) settlement.cancel(true);
                settlement.handle((unused, failure) -> null).join();
            }
        } else {
            reviewPreviousExitConditions(requestParameter, dynamicContext, previous, evidence);
            applyBreakerReview(dynamicContext, previous,
                    reviewMissedBreakerForeshadows(requestParameter, dynamicContext, previous, evidence), evidence);
        }
    }

    private StageBlueprintEntity generateForWindow(ArmoryCommandEntity requestParameter,
                                                   DefaultArmoryFactory.DynamicContext dynamicContext,
                                                   StageBlueprintEntity previous,
                                                   RollingOutlineService.StageScope scope,
                                                   List<ChapterSummaryEntity> written) {
        int windowStart = scope.window().startChapter();
        StoryContextEntity storyContext = requestParameter.getStoryContextEntity();
        StoryVO.StoryFeatures features = requestParameter.getStoryVO() == null ? null : requestParameter.getStoryVO().getFeatures();
        List<String> blueprintForeshadows = (storyProperties != null && !storyProperties.isAutoExtractForeshadowEnabled())
                ? List.of()
                : chapterMemoryService.buildBlueprintForeshadowList(written);
        String prompt = cn.novel.yonren.domain.novel.service.armory.CreativeNotes
                .block(dynamicContext.getCreativeNotes())
                + rollingOutlineService.buildGenerationPrompt(storyContext, previous, written,
                blueprintForeshadows, scope, features);
        if (previous != null && !stageEndWasWritten(previous, written)) {
            prompt += "\n上一阶段仍含未写章节；其规划不是事实。未经已写摘要证实，不把任务或退出条件判为已完成。";
        }

        if (cn.novel.yonren.domain.novel.model.valobj.character.CharacterDepthSettings.applies(storyContext)) {
            prompt += "\n可选castFocus提供本阶段明确核心人物的原名数组，泛称不算姓名；没有明确名单就省略，不为补卡编造人物。";
        }
        var narrative = storyProperties == null ? null : storyProperties.getNarrative();
        if (narrative != null && narrative.getMode() == StoryProperties.NarrativeProperties.Mode.APPLY) {
            prompt += StageDecisionSupport.PROMPT;
        }
        var handoff = StageDecisionSupport.applying(narrative) && previous != null
                && !Boolean.TRUE.equals(previous.getFinalVolumeDeclared()) && scope.volume() != null
                && java.util.Objects.equals(previous.getVolumeNo(), scope.volume().getVolumeNo())
                ? EffectiveRoutePolicy.decision(previous, written, windowStart - 1) : null;
        prompt += EffectiveRoutePolicy.handoff(previous, handoff);
        VolumeBlueprintEntity volumeAnchor = scope.volume();
        String stageBrief = java.util.stream.Stream.of(
                        dynamicContext.getCreativeNotes(),
                        storyContext.getChapterGoal(),
                        volumeAnchor == null ? storyContext.getOutline() : volumeAnchor.getThemeShift())
                .filter(StringUtils::isNotBlank)
                .map(s -> StringUtils.left(s.strip(), 180))
                .collect(java.util.stream.Collectors.joining("\n"));
        PromptContext promptContext = PromptContext.builder()
                .theme(storyContext.getTheme())
                .style(storyContext.getStyle())
                .chapterNo(windowStart)
                .totalChapters(scope.hardTotal())
                .chapterBrief(StringUtils.trimToNull(stageBrief))
                .build();

        Map<String, String> blueprintPrompts = new HashMap<>();
        String raw = llmInvokeService.invoke(requestParameter.getStoryVO(), PromptScene.STAGE_BLUEPRINT,
                promptContext, prompt, blueprintPrompts);
        recordBlueprintPrompts(dynamicContext, blueprintPrompts);

        StageBlueprintEntity blueprint = rollingOutlineService.parse(raw, previous, scope, features);
        if (blueprint == null) {
            return null;
        }

        // 常规阶段交接允许人物随实写改变方向，不再强行把上一阶段未达成退出条件塞入新阶段；
        // 仅收官卷（finalVolumeDeclared=true）保留收官节点承接。
        if (Boolean.TRUE.equals(blueprint.getFinalVolumeDeclared())) {
            mergeUnmetExitConditions(previous, blueprint);
        }
        blueprint.setCompletionState(null);
        blueprint.setFinaleBasis(null);
        blueprint.setFinaleObligationHash(null);
        blueprint.setReworkRound(null);
        blueprint.setFinaleAudit(null);
        StageDecisionSupport.initialize(blueprint, narrative);
        StageDecisionSupport.restrictGeneratedRoutes(blueprint, storyContext.getChapterGoal(),
                storyContext.getOutline(), dynamicContext.getCreativeNotes());
        // 单轨精简：作者指定任务与大纲已由 StoryContext/CreativeNotes 保留，
        // 机器上一版建议允许随新阶段自然淡出，不再机械补回未提及的 carriedTasks，
        // 也不在缺少 mainLineByChapter 时自动发起二次付费补采（有阶段目标与任务即可规划）。
        capCarriedTasks(blueprint);
        warnFrozenLineViolations(previous, blueprint);

        log.info("阶段蓝图生成：第{}阶段（第{}-{}章），任务 {} 条，结转 {} 条",
                blueprint.getStageNo(), blueprint.getStartChapter(), blueprint.getEndChapter(),
                blueprint.getTasks() == null ? 0 : blueprint.getTasks().size(),
                blueprint.getCarriedTasks() == null ? 0 : blueprint.getCarriedTasks().size());
        // 不再按章号比例插值回填 stageEndYear/stageEndAge（避免覆盖作者目标或虚构历法）
        return blueprint;
    }

    private static List<ChapterSummaryEntity> throughChapter(List<ChapterSummaryEntity> summaries, int through) {
        return summaries == null ? List.of() : summaries.stream()
                .filter(s -> s != null && s.getChapterNo() != null && s.getChapterNo() <= through).toList();
    }

    private static boolean stageEndWasWritten(StageBlueprintEntity stage, List<ChapterSummaryEntity> written) {
        return stage != null && stage.getEndChapter() != null
                && written.stream().anyMatch(s -> stage.getEndChapter().equals(s.getChapterNo()));
    }

    private VolumeBlueprintEntity volumeAt(DefaultArmoryFactory.DynamicContext context, int chapterNo) {
        List<VolumeBlueprintEntity> volumes = context.getVolumes();
        // 兼容仅装配了单卷的调试路径；正式路径优先使用完整卷链。
        if (volumes == null && context.getCurrentVolume() != null) {
            volumes = List.of(context.getCurrentVolume());
        }
        return rollingOutlineService.volumeAt(volumes, chapterNo);
    }

    private List<StageBlueprintEntity> reconcileStageCoverage(DefaultArmoryFactory.DynamicContext context,
                                                              OutlineSegmentParser.Outline outline,
                                                              Integer hardTotal, int writtenThrough) {
        List<StageBlueprintEntity> stages = new ArrayList<>();
        List<StageBlueprintEntity> stored = context.getStageBlueprints();
        if (stored == null) {
            return stages;
        }
        int coveredThrough = writtenThrough;
        var droppedFuture = new java.util.HashSet<Integer>();
        for (StageBlueprintEntity stage : stored) {
            if (stage == null || stage.getStartChapter() == null || stage.getEndChapter() == null) {
                continue;
            }
            int start = stage.getStartChapter();
            int end = stage.getEndChapter();
            var scope = rollingOutlineService.stageScope(RollingOutlineService.StageWindow.adaptive(
                    stage.getStageNo() == null ? 1 : stage.getStageNo(), start), hardTotal, outline, volumeAt(context, start));
            Integer owningVolumeNo = scope.volume() == null ? null : scope.volume().getVolumeNo();
            boolean staleVolume = stage.getVolumeNo() != null && !stage.getVolumeNo().equals(owningVolumeNo);
            int bounded = RollingOutlineService.endWithHistory(end, scope.bounds().max(), writtenThrough);
            if (bounded < start || (start > writtenThrough && (staleVolume || start != (long) coveredThrough + 1))) {
                if (start > writtenThrough) {
                    droppedFuture.add(stage.getStageNo());
                }
                continue;
            }
            if (bounded < end) {
                log.info("阶段蓝图第{}阶段更新未写预算：终点 {} → {}（已写至 {}）", stage.getStageNo(), end, bounded, writtenThrough);
                stage.setEndChapter(bounded);
                if (stage.getMainLineByChapter() != null) {
                    stage.setMainLineByChapter(stage.getMainLineByChapter().stream().filter(beat -> beat != null
                            && beat.getChapterNo() != null && beat.getChapterNo() <= bounded).toList());
                }
            }
            if (end > writtenThrough) {
                // 旧版预排未来阶段可能留下无末章事实的假核验，不能挡住真正的末章核验。
                stage.setExitResults(null);
                stage.setStageReport(null);
                rollingOutlineService.markFinalStageAtBookEnd(stage, hardTotal);
            }
            stages.add(stage);
            coveredThrough = Math.max(coveredThrough, bounded);
        }
        if (!droppedFuture.isEmpty() && context.getForeshadowSchedules() != null) {
            // 仅丢弃已失去阶段归属且尚未开写的排期副本；历史排期及其结算保持原状。
            context.setForeshadowSchedules(new ArrayList<>(context.getForeshadowSchedules().stream()
                    .filter(schedule -> schedule == null || schedule.getStartChapter() == null
                            || schedule.getStartChapter() <= writtenThrough
                            || !droppedFuture.contains(schedule.getStageNo())).toList()));
        }
        return stages;
    }

    private static void clearPacingFields(StageBlueprintEntity blueprint) {
        blueprint.setPacingAnchorYear(null);
        blueprint.setPacingBudgetStartYear(null);
        blueprint.setPacingLagYears(null);
    }

    /** 强制跳接的滞后阈值（年）：只有 ≥ 此值才触发段计划的 fail-closed 强制跳接 */
    public static final int PACING_HARD_JUMP_YEARS = 2;

    /**
     * 计算并写入追进度字段（transient，不落盘，每批重建）。
     *
     * 滞后口径：{@code 本阶段窗口自身要走的时间} − {@code 正文实际已走的时间}。
     * 前项走 {@link StoryPacing#pacedBudget} 的同一把尺子（只看窗口增量，不继承段末），
     * 后项取"阶段起点之前的年份锚"与"当前锚"之差。两者相减得年数，≥{@link #PACING_HARD_JUMP_YEARS}
     * 才置 {@code jumpRequired}——一年以内的滞后交给章后欠账回灌逐章追讨，
     * 不必动用 fail-closed 的强制跳接（那会卡批）。
     *
     * 任一侧取不到数值（无锚点/大纲无年份/境界纪年）时全部置 null，消费端自然休眠，
     * 与引入前行为一致——不臆造滞后。
     */
    private void wirePacingFields(StoryContextEntity storyContext,
                                  List<ChapterSummaryEntity> summaries,
                                  StageBlueprintEntity blueprint) {
        if (blueprint == null || storyContext == null
                || StringUtils.isBlank(storyContext.getChapterGoal())) {
            return;
        }
        OutlineSegmentParser.Outline outline = OutlineSegmentParser.parse(storyContext.getChapterGoal());
        if (outline.isEmpty() || blueprint.getStartChapter() == null || blueprint.getEndChapter() == null
                || outline.segmentFor(blueprint.getStartChapter()) == null
                || outline.segmentFor(blueprint.getEndChapter()) == null) {
            return;
        }
        Integer anchorYear = StoryPacing.latestAnchorYear(summaries);
        if (anchorYear == null) {
            return;
        }
        Integer budgetYear = StoryPacing.pacedBudget(outline, blueprint.getStartChapter(),
                blueprint.getEndChapter(), anchorYear, false);
        if (budgetYear == null) {
            return;
        }
        // 本阶段窗口自身要走多少年：从窗口起点处的大纲时间到窗口终点处的大纲时间
        Integer atStart = StoryPacing.outlineTimeAt(outline,
                blueprint.getStartChapter() == null ? 0 : blueprint.getStartChapter(), false);
        Integer atEnd = StoryPacing.outlineTimeAt(outline,
                blueprint.getEndChapter() == null ? 0 : blueprint.getEndChapter(), false);
        int windowYears = (atStart == null || atEnd == null) ? 0 : Math.max(0, atEnd - atStart);

        // 滞后 = 本阶段应走的年数 − 正文在本阶段**实际已走**的年数。
        // 已走年数取"阶段起点处的年份锚"与"当前锚"之差：阶段尚未开始时已走 = 0（本批要从头走完整个窗口）。
        // 不能用 stageEndYear 反推（那是计划值，会自我印证——计划写多少就认为走了多少，滞后永远为 0）。
        Integer yearAtStart = latestYearBefore(summaries, blueprint.getStartChapter());
        int walkedYears = yearAtStart == null ? 0 : Math.max(0, anchorYear - yearAtStart);
        int lag = Math.max(0, windowYears - walkedYears);

        blueprint.setPacingAnchorYear(anchorYear);
        blueprint.setPacingBudgetStartYear(budgetYear);
        blueprint.setPacingLagYears(lag);
        if (lag >= PACING_HARD_JUMP_YEARS) {
            log.info("阶段蓝图追进度：第{}阶段窗口应走 {} 年、正文已走 {} 年 → 滞后 {} 年，"
                            + "触发强制跳接校验（锚点 {}，预算 {}）",
                    blueprint.getStageNo(), windowYears, walkedYears, lag, anchorYear, budgetYear);
        } else if (lag > 0) {
            log.info("阶段蓝图追进度：第{}阶段滞后 {} 年（< 硬跳阈值 {}），交由章后欠账回灌逐章追讨",
                    blueprint.getStageNo(), lag, PACING_HARD_JUMP_YEARS);
        }
    }

    /**
     * 取指定章号**之前**（不含）最近一章的年份锚。
     *
     * 用于计算"本阶段已经走了多久"：阶段起点之前的最后一章，其年份就是阶段开始时的故事时间。
     * 阶段尚未开始（起点之前没有章节）时返回 null，调用方按"已走 0 年"处理。
     */
    private static Integer latestYearBefore(List<ChapterSummaryEntity> summaries, Integer chapterNo) {
        if (summaries == null || chapterNo == null) {
            return null;
        }
        for (int i = summaries.size() - 1; i >= 0; i--) {
            ChapterSummaryEntity s = summaries.get(i);
            if (s == null || s.getChapterNo() == null || s.getChapterNo() >= chapterNo) {
                continue;
            }
            Integer year = StoryPacing.parseYear(s.establishedTimePoint());
            if (year != null) {
                return year;
            }
        }
        return null;
    }

    /** 结转债务硬上限：跨段滚动的未完成任务超过硬上限的部分降级为背景清偿，不再逼规划层专门造场景 */
    private static final int CARRIED_HARD_CAP = 8;

    private void capCarriedTasks(StageBlueprintEntity blueprint) {
        List<StageBlueprintEntity.CarriedTaskEntity> carried = blueprint.getCarriedTasks();
        if (carried == null || carried.size() <= CARRIED_HARD_CAP) {
            return;
        }
        int downgraded = 0;
        for (int i = CARRIED_HARD_CAP; i < carried.size(); i++) {
            StageBlueprintEntity.CarriedTaskEntity t = carried.get(i);
            if (t == null || t.getContent() == null || t.getContent().startsWith("【背景清偿")) {
                continue;
            }
            t.setContent("【背景清偿·一句带过】" + t.getContent());
            downgraded++;
        }
        if (downgraded > 0) {
            log.info("结转债务上限：{} 条超出硬上限 {}，降级为背景清偿（正文一句带过即可）",
                    downgraded, CARRIED_HARD_CAP);
        }
    }

    /**
     * 上一阶段退出条件核验（外部审计）：仅在上一版蓝图声明了退出条件且尚未核验时执行一次，
     * 结果写回蓝图的 exitResults（随 rolling-outline.json 落盘），供生成 prompt 结转指令使用。
     * 核验失败返回 null → 不写结果，链式生成回退模型自评结转（fail-soft）
     */
    private void reviewPreviousExitConditions(ArmoryCommandEntity requestParameter,
                                              DefaultArmoryFactory.DynamicContext dynamicContext,
                                              StageBlueprintEntity previous,
                                              List<ChapterSummaryEntity> evidence) {
        if (previous == null || previous.getExitConditions() == null
                || previous.getExitConditions().isEmpty() || previous.getExitResults() != null) {
            return;
        }
        // 单轨精简：审校开关关闭（默认）时跨阶段不再自动发起外部退出条件审计，避免额外 2 次慢调用。
        if (storyProperties != null && (storyProperties.getAudit() == null || !storyProperties.getAudit().isEnabled())) {
            log.info("上一阶段退出条件核验已跳过（audit.enabled=false，交由新阶段蓝图自然承接）");
            return;
        }
        if (dynamicContext.getJob() != null) dynamicContext.getJob().checkActive();
        Map<String, String> reviewPrompts = new HashMap<>();
        // storyVO/module 理论上必有（触发层装配），防御性兜底：缺模型配置时核验跳过走 fail-soft
        StoryVO.Module module = requestParameter.getStoryVO() == null
                ? null : requestParameter.getStoryVO().getModule();
        List<StageBlueprintEntity.ExitConditionResult> results = stageExitReviewService.review(
                module, previous, evidence, reviewPrompts);
        if (results != null) {
            var texts = NarrativeEvidenceRange.collectChapterTexts(storyRepository, previous.getStartChapter(),
                    previous.getEndChapter(), evidence, dynamicContext.getChapterContents(), dynamicContext.getStoryDir());
            results = stageExitReviewService.recheckAgainstChapterText(module, previous, results, texts, reviewPrompts);
        }
        if (results != null) {
            previous.setEvidenceRangeFingerprint(NarrativeEvidenceRange.fingerprint(
                    previous.getStartChapter(), previous.getEndChapter(), evidence));
            previous.setExitResults(results);
            log.info("上一阶段退出条件核验完成：第{}阶段，条件 {} 条", previous.getStageNo(), results.size());
        } else {
            log.warn("上一阶段退出条件核验失败，回退模型自评结转（fail-soft）");
        }
        if (!reviewPrompts.isEmpty()) {
            recordReviewPrompts(dynamicContext, reviewPrompts);
        }
    }

    /**
     * 上一阶段出口清账补办：上一阶段已完结（末章号 ≤ 续写偏移）但结算台账无对应记录时，
     * 补一次未填伏笔裁决——VOID 出账（剥离随 DynamicContext 流转，落盘结算文件）、
     * RECOVER 由规划 prompt 按段起点注入限期回收。批次开头已清账/无遗漏/裁决失败均静默跳过（fail-soft）
     */
    private record BreakerReview(List<ForeshadowSettlementEntity.SettlementDecision> decisions,
                                 Map<String, String> prompts) {}

    private BreakerReview reviewMissedBreakerForeshadows(ArmoryCommandEntity requestParameter,
                                                         DefaultArmoryFactory.DynamicContext dynamicContext,
                                                         StageBlueprintEntity previous,
                                                         List<ChapterSummaryEntity> evidence) {
        if (storyProperties != null && !storyProperties.isAutoExtractForeshadowEnabled()) {
            log.info("上一阶段伏笔清账已跳过（summary.auto-extract-foreshadow=false，旧自动伏笔账不参与阶段清账）");
            return null;
        }
        if (storyProperties != null && (storyProperties.getAudit() == null || !storyProperties.getAudit().isEnabled())) {
            log.info("上一阶段伏笔清账已跳过（audit.enabled=false，交由主线自然承接）");
            return null;
        }
        if (!stageEndWasWritten(previous, evidence)) {
            return null;
        }
        var settlements = dynamicContext.getForeshadowSettlements();
        if (settlements != null && settlements.stream().anyMatch(s -> s != null
                && previous.getEndChapter().equals(s.getStageEndChapter()))) {
            return null;
        }
        if (dynamicContext.getJob() != null) dynamicContext.getJob().checkActive();
        Map<String, String> settlementPrompts = new HashMap<>();
        // storyVO/module 理论上必有（触发层装配），防御性兜底：缺模型配置时补办跳过走 fail-soft
        StoryVO.Module module = requestParameter.getStoryVO() == null
                ? null : requestParameter.getStoryVO().getModule();
        List<ForeshadowSettlementEntity.SettlementDecision> decisions = foreshadowSettlementService.reviewStageBreakers(
                module, previous, requestParameter.getStoryContextEntity().getChapterGoal(), evidence, settlementPrompts,
                // 逾期排期线必须并入清账候选（否则"欠账"通道永不触发，见 settleStageBreakers 注释）
                dynamicContext.getForeshadowSchedules());
        return new BreakerReview(decisions, settlementPrompts);
    }

    private void applyBreakerReview(DefaultArmoryFactory.DynamicContext dynamicContext,
                                    StageBlueprintEntity previous, BreakerReview review,
                                    List<ChapterSummaryEntity> evidence) {
        if (dynamicContext.getJob() != null) dynamicContext.getJob().checkActive();
        if (review == null) return;
        if (!review.prompts().isEmpty()) {
            mergeUsedPrompts(dynamicContext, "settlement:", review.prompts());
        }
        var decisions = review.decisions();
        if (decisions == null) {
            log.warn("阶段出口清账补办失败，未填伏笔保持冻结（fail-soft），stage: {}", previous.getStageNo());
            return;
        }
        if (decisions.isEmpty()) {
            log.info("阶段出口清账补办：第{}阶段出口无长期未填伏笔，跳过", previous.getStageNo());
            return;
        }
        var existing = dynamicContext.getForeshadowSettlements();
        List<ForeshadowSettlementEntity> settlements = existing == null ? new ArrayList<>() : new ArrayList<>(existing);
        foreshadowSettlementService.applyStageDecisions(previous, evidence, settlements, decisions);
        dynamicContext.setForeshadowSettlements(settlements);
        // 回写排期表：判 DONE 的线必须真的关账（置 PAID）、判 PARKED 的线要记长线在养——
        // 否则下一段仍会以「逾期补收」再下一次令
        int updated = foreshadowScheduleService.applySettlementOutcomes(
                dynamicContext.getForeshadowSchedules(), decisions,
                previous.getEndChapter() == null ? 0 : previous.getEndChapter());
        Path storyDir = dynamicContext.getStoryDir();
        if (storyDir != null) {
            try {
                // 结算文件是恢复依据；排期写入失败时，续写按同一批裁决重放。
                storyRepository.writeForeshadowSettlements(storyDir, settlements);
                if (updated > 0) {
                    storyRepository.writeForeshadowSchedule(storyDir, dynamicContext.getForeshadowSchedules());
                }
            } catch (Exception e) {
                log.error("阶段出口清账补办结算落盘失败，本轮仅内存生效", e);
            }
        }
        long recoverCount = decisions.stream()
                .filter(d -> ForeshadowSettlementEntity.DECISION_RECOVER.equals(d.getDecision())).count();
        long doneCount = decisions.stream()
                .filter(d -> ForeshadowSettlementEntity.DECISION_DONE.equals(d.getDecision())).count();
        long parkedCount = decisions.stream()
                .filter(d -> ForeshadowSettlementEntity.DECISION_PARKED.equals(d.getDecision())).count();
        log.info("阶段出口清账补办完成：第{}阶段，未填 {} 条 = 已完成 {} + 长线在养 {} + 弃置 {} + 限期回收 {}"
                        + "（已完成项已置 PAID；在养项不再催收；回收项将注入本批规划）",
                previous.getStageNo(), decisions.size(), doneCount, parkedCount,
                decisions.size() - recoverCount - doneCount - parkedCount, recoverCount);
    }

    private void mergeUnmetExitConditions(StageBlueprintEntity previous, StageBlueprintEntity blueprint) {
        if (previous == null || previous.getExitResults() == null || blueprint == null) {
            return;
        }
        List<String> inheritedBefore = previous.getInheritedExitConditions() != null
                ? previous.getInheritedExitConditions() : List.of();
        List<StageBlueprintEntity.CarriedTaskEntity> carried = blueprint.getCarriedTasks() != null
                ? new ArrayList<>(blueprint.getCarriedTasks()) : new ArrayList<>();
        List<String> conditions = blueprint.getExitConditions() != null
                ? new ArrayList<>(blueprint.getExitConditions()) : new ArrayList<>();
        List<String> inherited = new ArrayList<>();
        boolean changed = false;

        for (StageBlueprintEntity.ExitConditionResult result : previous.getExitResults()) {
            if (!Boolean.FALSE.equals(result.getMet()) || StringUtils.isBlank(result.getCondition())) {
                continue;
            }
            String condition = result.getCondition();
            // 章号引用重定基：结转到本阶段后，"第76-80章中至少有一章…"这类条件必须改为
            // 引用**本阶段**的章号，否则校验侧只看本批记忆，结构上永远判定为未达成——
            // 条件会无限结转并形成不可验证的坏账，因此章号引用须与当前核验窗口对齐。
            String rebased = rebaseConditionChapterRefs(condition, blueprint.getStartChapter(), blueprint.getEndChapter());
            if (inheritedBefore.stream().anyMatch(c -> StringUtils.equals(c, condition)
                    || StringUtils.equals(c, rebased))) {
                // 已重验一次仍不达成 → 强制出账，不再结转
                if (!containsCondition(carried, rebased)) {
                    carried.add(new StageBlueprintEntity.CarriedTaskEntity(
                            "【未达成退出条件·出账】" + rebased, "放弃",
                            "连续两阶段核验未达成，机械出账（不再结转，避免单调累积）；缺口："
                                    + StringUtils.defaultString(result.getNote(), "未达成")));
                    changed = true;
                }
                continue;
            }
            if (conditions.stream().noneMatch(c -> StringUtils.equals(c, rebased))) {
                conditions.add(rebased);
                changed = true;
            }
            inherited.add(rebased);
            if (!containsCondition(carried, rebased)) {
                carried.add(new StageBlueprintEntity.CarriedTaskEntity(
                        "【未达成退出条件】" + rebased, "进行中",
                        "机械结转并已注入本阶段退出条件（阶段末重验一次）："
                                + StringUtils.defaultString(result.getNote(), "未达成")));
                changed = true;
            }
        }
        if (changed) {
            blueprint.setExitConditions(conditions);
            blueprint.setCarriedTasks(carried);
            blueprint.setInheritedExitConditions(inherited);
        }
    }

    /** 结转清单里是否已登记该条件（原文双向包含去重，比较前剥离引号类包裹字符） */
    private static boolean containsCondition(List<StageBlueprintEntity.CarriedTaskEntity> carried, String condition) {
        String target = normalizeForDedupe(condition);
        return carried.stream().anyMatch(task -> task != null && task.getContent() != null
                && (normalizeForDedupe(task.getContent()).contains(target)
                        || target.contains(normalizeForDedupe(task.getContent()))));
    }

    /**
     * 去重比较用的归一化：剥离引号/书名号类包裹字符并去掉空白。
     *
     * 治什么：同一条约束的两份文本仅差一对引号——
     * 模型写了「…必须是已封存状态余波…」，机械兜底的原文本是「…必须是『已封存』状态余波…」，
     * 双向包含在引号处断开 ⇒ 同一约束被登记两次（静默期条目在 stage16 就重复了一对）。
     * 引号是模型对同一概念的排版噪声，不承载语义差异，比较前剥离即可；
     * 刻意只剥离引号类字符，不做同义改写（那会放大误判，把"改述"当成"同一事项"）。
     */
    private static String normalizeForDedupe(String text) {
        if (text == null) {
            return "";
        }
        return text.replaceAll("[「」『』“”\"'‘’《》\\s]", "");
    }

    /** 冻结线关键词（自由文本措辞的机械识别口径）：命中即视为"该线处于冻结/静默期" */
    private static final List<String> FROZEN_LINE_MARKERS = List.of("静默期", "冻结", "禁止", "不得推进");

    /**
     * 冻结线越权观测
     *
     * prompt 第 3.1 条已明令"含静默/冻结字样的结转条目不得排进 tasks/exitConditions/档位/章级推进"，
     * 此处机械兜底观测模型是否仍越权。判定口径刻意宽松（关键词命中即报），因为它的产物是
     * 一条 WARN 日志、不是拦截动作——宁可多报几条供人工扫一眼，也不要漏掉真越权。
     *
     * 为什么不拦截：冻结线措辞是自由文本，"哪个 task 越了哪条线"的机械判定必然误伤
     * （如"冻结"可能出现在与冻结线无关的技术描述里）；而该情形的后果在正文侧可见
     * （新事实凭空出现 → 与既有定案冲突 → 一致性指标与人工复盘能抓到）。
     * 冻结期条目不能因蓝图换版被安排新推进；这里保留观测而不替代事实核验。
     */
    private void warnFrozenLineViolations(StageBlueprintEntity previous, StageBlueprintEntity blueprint) {
        if (previous == null || blueprint == null
                || previous.getCarriedTasks() == null || previous.getCarriedTasks().isEmpty()) {
            return;
        }
        List<String> frozen = previous.getCarriedTasks().stream()
                .filter(t -> t != null && StringUtils.isNotBlank(t.getContent()))
                .map(StageBlueprintEntity.CarriedTaskEntity::getContent)
                .filter(c -> FROZEN_LINE_MARKERS.stream().anyMatch(c::contains))
                .toList();
        if (frozen.isEmpty()) {
            return;
        }
        List<String> planned = new ArrayList<>();
        if (blueprint.getTasks() != null) {
            planned.addAll(blueprint.getTasks());
        }
        if (blueprint.getExitConditions() != null) {
            planned.addAll(blueprint.getExitConditions());
        }
        if (planned.isEmpty()) {
            return;
        }
        for (String frozenLine : frozen) {
            for (String item : planned) {
                if (StringUtils.isBlank(item) || item.contains("静默") || item.contains("冻结")
                        || item.contains("禁止") || item.contains("不得")) {
                    // 新条目自身带冻结措辞 = 模型在复述约束，不是越权
                    continue;
                }
                if (sharesTopicWith(frozenLine, item)) {
                    log.warn("第{}阶段疑似冻结线越权（观测项，未拦截）：结转条目「{}」处于冻结期，"
                                    + "但本阶段 tasks/exitConditions 出现「{}」——请人工核对是否安排了新推进",
                            blueprint.getStageNo(), StringUtils.abbreviate(frozenLine, 50),
                            StringUtils.abbreviate(item, 60));
                }
            }
        }
    }

    /**
     * 粗粒度主题重合：冻结线文本里的中文实词（≥2 字）是否出现在候选条目里。
     * 只用于上面那条观测日志的降噪（避免把完全无关的任务也报出来）。
     */
    private static boolean sharesTopicWith(String frozenLine, String candidate) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[\\u4e00-\\u9fff]{2,}")
                .matcher(frozenLine);
        java.util.Set<String> topics = new java.util.HashSet<>();
        while (m.find()) {
            topics.add(m.group());
        }
        // 去掉冻结约束自身的高频通用词，剩下的才是"线名"
        topics.removeIf(t -> List.of("严禁", "禁止", "不得", "必须", "允许", "应当", "避免",
                "不可", "不要", "相关", "状态", "动作", "出现", "继续", "下一段", "本阶段").contains(t));
        return topics.stream().anyMatch(candidate::contains);
    }

    /** 条件文本里的章号区间引用（"第76-80章"/"第 76-80 章"），用于结转时的重定基 */
    private static final java.util.regex.Pattern CONDITION_CHAPTER_RANGE =
            java.util.regex.Pattern.compile("第\\s*\\d+\\s*[-–—~]\\s*\\d+\\s*章");

    /**
     * 结转条件重定基：把条件里引用的**旧章号区间**改写为本阶段区间。
     */
    private static String rebaseConditionChapterRefs(String condition, Integer startChapter, Integer endChapter) {
        if (StringUtils.isBlank(condition) || startChapter == null || endChapter == null) {
            return condition;
        }
        String replacement = "第" + startChapter + "-" + endChapter + "章";
        String rebased = CONDITION_CHAPTER_RANGE.matcher(condition).replaceAll(replacement);
        return StringUtils.equals(rebased, condition) ? condition : rebased;
    }

    /**
     * 核验 prompt 并入 usedPromptMap 供复盘（exit-review: 前缀，合并式写入不覆盖 blueprint: 记录）
     */
    private void recordReviewPrompts(DefaultArmoryFactory.DynamicContext dynamicContext, Map<String, String> reviewPrompts) {
        mergeUsedPrompts(dynamicContext, "exit-review:", reviewPrompts);
    }

    private static <T> T awaitFuture(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException ce) {
            Throwable cause = ce.getCause();
            if (cause instanceof Exception ex) {
                LlmErrorClassifier.rethrowControlSignal(ex);
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw ce;
        }
    }

    private static void mergeUsedPrompts(DefaultArmoryFactory.DynamicContext dynamicContext, String prefix,
                                         Map<String, String> entries) {
        if (dynamicContext == null || entries == null || entries.isEmpty()) {
            return;
        }
        synchronized (dynamicContext) {
            Map<String, String> used = dynamicContext.getUsedPromptMap() != null
                    ? new HashMap<>(dynamicContext.getUsedPromptMap()) : new HashMap<>();
            entries.forEach((key, value) -> used.put(prefix + key, value));
            dynamicContext.setUsedPromptMap(used);
        }
    }

    private void recordBlueprintPrompts(DefaultArmoryFactory.DynamicContext dynamicContext, Map<String, String> blueprintPrompts) {
        mergeUsedPrompts(dynamicContext, "blueprint:", blueprintPrompts);
    }

}
