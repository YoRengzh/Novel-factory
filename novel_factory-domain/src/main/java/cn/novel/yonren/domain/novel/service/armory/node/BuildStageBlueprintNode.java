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
        String prompt = cn.novel.yonren.domain.novel.service.armory.CreativeNotes
                .block(dynamicContext.getCreativeNotes())
                + rollingOutlineService.buildGenerationPrompt(storyContext, previous, written,
                chapterMemoryService.buildBlueprintForeshadowList(written), scope, features);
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

        // 未达成的退出条件机械化结转：不信任模型自评，结转清单缺失即补
        if (handoff == null || Boolean.TRUE.equals(blueprint.getFinalVolumeDeclared())) {
            mergeUnmetExitConditions(previous, blueprint);
        }
        StageDecisionSupport.initialize(blueprint, narrative);
        StageDecisionSupport.restrictGeneratedRoutes(blueprint, storyContext.getChapterGoal(),
                storyContext.getOutline(), dynamicContext.getCreativeNotes());
        // 结转任务机械兜底：模型漏掉的"进行中"任务原样补回（与上一条同款思路——
        // 提示词已渲染上一版结转清单，但仍不把可靠性押在一次服从上）。
        if (handoff == null || Boolean.TRUE.equals(blueprint.getFinalVolumeDeclared())) {
            mergeMissingCarriedTasks(previous, blueprint);
        }
        // 结转债务上限：跨段滚动的未完成任务超过硬上限的部分降级为背景清偿
        capCarriedTasks(blueprint);
        // 冻结线越权机械观测：prompt 已加"冻结线红线"（见
        // RollingOutlineService 第 3.1 条），此处兜底观测模型是否仍把冻结线排进了 tasks/exitConditions。
        warnFrozenLineViolations(previous, blueprint);

        // 排期表补采与悬念档位/章级推进补采互无数据依赖，并发执行；档位补采先于章级推进。
        // 后台只计算不修改共享上下文也不写盘，主线程在确认蓝图有效且未取消后统一提交。
        CompletableFuture<PreparedSchedule> scheduleFuture = parallelLlmExecutor == null ? null : CompletableFuture.supplyAsync(
                () -> prepareForeshadowSchedule(requestParameter, dynamicContext, storyContext, promptContext, blueprint),
                parallelLlmExecutor);
        PreparedSchedule preparedSchedule = null;
        try {
            if (!SuspenseLadderPolicy.usable(blueprint.getSuspenseLadder())) {
                repairSuspenseLadder(requestParameter, dynamicContext, storyContext, promptContext, blueprint);
            }
            repairMainLine(requestParameter, dynamicContext, storyContext, promptContext, blueprint);
            enforceMainLineDiscipline(requestParameter, dynamicContext, storyContext, promptContext, blueprint);
            preparedSchedule = scheduleFuture != null
                    ? awaitFuture(scheduleFuture)
                    : prepareForeshadowSchedule(requestParameter, dynamicContext, storyContext, promptContext, blueprint);
        } finally {
            if (scheduleFuture != null) {
                if (!scheduleFuture.isDone()) scheduleFuture.cancel(true);
                scheduleFuture.handle((unused, failure) -> null).join();
            }
        }
        if (blueprint.getEndChapter() != null && blueprint.getEndChapter() >= windowStart) {
            applyPreparedSchedule(dynamicContext, preparedSchedule);
        }

        log.info("阶段蓝图生成：第{}阶段（第{}-{}章），任务 {} 条，结转 {} 条",
                blueprint.getStageNo(), blueprint.getStartChapter(), blueprint.getEndChapter(),
                blueprint.getTasks() == null ? 0 : blueprint.getTasks().size(),
                blueprint.getCarriedTasks() == null ? 0 : blueprint.getCarriedTasks().size());
        // stageEnd 机械校验+回填
        // 声明 stageEndYear/Age，但实测会胡写（写出早于故事开局的年份）——
        // 不信任声明，以重锚预算为准校验回填（零成本、确定性，与卷区间的机械钳制同款思路）
        repairStageEndFromOutline(requestParameter, storyContext, written, blueprint, previous);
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
            Integer year = StoryPacing.parseYear(s.getTimePoint());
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
     * stageEnd 机械校验与回填：声明必须满足重锚预算，不能早于正文事实锚。
     * 大纲时间预算按正文实际锚点平移后取窗口自身增量，见 {@link StoryPacing#pacedBudget}。
     * 不继承下一段的完整段末预算，避免快进段被提前计入当前阶段。
     *
     * 单调下限优先取摘要 timePoint 的事实锚，而不是未实现的计划终点。
     * 无事实锚时才回退上一阶段声明；无锚点或大纲数值标记时保持原声明，不编造。
     * 年份与年龄不合格时按重锚预算回填；正文超过计划预算仍照常放行。
     */
    private void repairStageEndFromOutline(ArmoryCommandEntity requestParameter,
                                           StoryContextEntity storyContext,
                                           List<ChapterSummaryEntity> summaries,
                                           StageBlueprintEntity blueprint,
                                           StageBlueprintEntity previous) {
        if (blueprint == null || storyContext == null
                || StringUtils.isBlank(storyContext.getChapterGoal())) {
            return;
        }
        OutlineSegmentParser.Outline outline = OutlineSegmentParser.parse(storyContext.getChapterGoal());
        if (outline.isEmpty()) {
            return;
        }
        // 重锚平移量从段首所在段计算（与蓝图 prompt 的进度对齐块同口径）；无锚点时 shift=null → 不平移
        OutlineSegmentParser.OutlineSegment primary = outline.segmentFor(
                blueprint.getStartChapter() == null ? 0 : blueprint.getStartChapter());
        Integer anchorYear = StoryPacing.latestAnchorYear(summaries);
        Integer shiftYears = StoryPacing.calendarShiftYears(primary, anchorYear);
        Integer anchorAge = StoryPacing.latestAnchorAge(summaries);
        Integer shiftAges = (primary != null && primary.ageStart() != null && anchorAge != null)
                ? primary.ageStart() - anchorAge : null;

        int stageEndNo = blueprint.getEndChapter() == null ? 0 : blueprint.getEndChapter();
        OutlineSegmentParser.OutlineSegment seg = outline.segmentFor(stageEndNo);
        if (seg == null || (seg.yearStart() == null && seg.ageStart() == null)) {
            return; // 大纲段无数值时间标记（境界纪年等）——不编造，保持模型声明
        }
        // 计价基准段：下限（floor）取**起点段**的平移后起始年；无起点段时退回终点段。
        // 注意预算末年不取段末，而是由 pacedBudget 按本阶段自身窗口的增量计价——
        // 跨进快进段不等于本阶段该跳到段末，跳跃必须由段计划的 timeAdvance 显式安排。
        OutlineSegmentParser.OutlineSegment budgetSeg =
                primary != null && (primary.yearStart() != null || primary.ageStart() != null) ? primary : seg;
        StoryPacing.SlidBudget slid = StoryPacing.slideSegment(budgetSeg, shiftYears, shiftAges);
        Integer declaredYear = extractYear(blueprint.getStageEndYear());
        int floorYear = slid.yearStart() == null ? 0 : slid.yearStart();
        // 声明是计划、不是事实：下限取正文实际锚点，而非上一阶段声明（理由见方法注释）
        if (anchorYear != null && anchorYear > floorYear) {
            floorYear = anchorYear;
        } else if (anchorYear == null) {
            Integer prevYear = previous == null || StringUtils.isBlank(previous.getStageEndYear())
                    ? null : extractYear(previous.getStageEndYear());
            if (prevYear != null && prevYear > floorYear) {
                floorYear = prevYear;
            }
        }
        if (declaredYear != null && previous != null && anchorYear != null) {
            Integer prevYear = StringUtils.isBlank(previous.getStageEndYear())
                    ? null : extractYear(previous.getStageEndYear());
            if (prevYear != null && declaredYear < prevYear) {
                // 不再强制回填（那正是棘轮的来源），但必须留痕：时间账出现"计划高于正文"的缺口时，
                // 观测层要看得见，否则只能靠批末体检的进度对齐指标事后发现
                log.warn("阶段蓝图 stageEndYear 低于上一阶段声明（{} < {}），按正文实际锚点 {} 与重锚预算取值——"
                        + "上一阶段声明未由正文兑现，不作为本阶段下限", declaredYear, prevYear, anchorYear);
            }
        }
        if (floorYear > 0 && (declaredYear == null || declaredYear < floorYear)) {
            // 预算按**本阶段自己的章号区间在大纲里跨过的时间增量**计价，加在正文锚点上——
            // 不继承任何一段的绝对日历，故快进段的段末不会被提前记进本阶段
            Integer budgetYear = pacedBudget(outline, blueprint.getStartChapter(), blueprint.getEndChapter(),
                    anchorYear, false);
            int backfilledYear = Math.max(budgetYear == null ? floorYear : budgetYear, floorYear);
            String backfill = backfilledYear + "年";
            log.info("阶段蓝图 stageEndYear 不合格（声明 {}，重锚下限 {}），已按重锚预算回填为 {}",
                    declaredYear, floorYear, backfill);
            blueprint.setStageEndYear(backfill);
        }
        if (slid.ageStart() != null) {
            Integer declaredAge = extractAge(blueprint.getStageEndAge());
            int floorAge = slid.ageStart();
            // 年龄同款：下限取正文实际年龄锚点，而非上一阶段声明（理由同年份）
            if (anchorAge != null && anchorAge > floorAge) {
                floorAge = anchorAge;
            } else if (anchorAge == null) {
                Integer prevAge = previous == null || StringUtils.isBlank(previous.getStageEndAge())
                        ? null : extractAge(previous.getStageEndAge());
                if (prevAge != null && prevAge > floorAge) {
                    floorAge = prevAge;
                }
            }
            if (declaredAge == null || declaredAge < floorAge) {
                Integer budgetAge = pacedBudget(outline, blueprint.getStartChapter(), blueprint.getEndChapter(),
                        anchorAge, true);
                int backfilledAge = Math.max(budgetAge == null ? floorAge : budgetAge, floorAge);
                String backfill = backfilledAge + "岁";
                log.info("阶段蓝图 stageEndAge 不合格（声明 {}，重锚下限 {}），已按重锚预算回填为 {}",
                        declaredAge, floorAge, backfill);
                blueprint.setStageEndAge(backfill);
            }
        }
    }

    /**
     * 阶段时间预算：委托 {@link StoryPacing#pacedBudget}——蓝图 prompt 的【进度对齐】块
     * 与回填校验必须共用同一把尺子，否则 prompt 报"预算某年"、校验算"另一年"，
     * 模型照着 prompt 声明就能绕过下限（口径分裂）。
     */
    private static Integer pacedBudget(OutlineSegmentParser.Outline outline, Integer stageStart,
                                       Integer stageEnd, Integer anchor, boolean ageDimension) {
        return StoryPacing.pacedBudget(outline, stageStart, stageEnd, anchor, ageDimension);
    }

    private static Integer extractYear(String text) {
        return StoryPacing.parseYear(text);
    }

    /**
     * 从模型声明里取年龄。先走 {@link StoryPacing#parseAge} 整串口径（与体检的
     * stageEndAge 读取同源，"十三岁"这类中文声明也认、裸"4"也认）；整串不匹配时
     * 退回搜索串内第一个"数字+岁"（声明常带附加语境，如"13岁（初三）"）。
     * 早先只搜索阿拉伯数字+岁：模型写"十三岁"会被判"声明无效"而白白覆写掉有效值。
     */
    private static Integer extractAge(String text) {
        if (StringUtils.isBlank(text)) {
            return null;
        }
        Integer whole = StoryPacing.parseAge(text);
        if (whole != null) {
            return whole;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(\\d{1,3}|[一二三四五六七八九十]{1,3})\\s*岁").matcher(text);
        return m.find() ? StoryPacing.parseAge(m.group(1)) : null;
    }

    /**
     * **伏笔兑现排期表补采**：主 prompt 遗漏时补问一次，只问这一项。
     *
     * 三步：①聚焦补采拿到本阶段新排期 → ②与上一版结转的活线条目**机械合并去重**
     * （模型看不见上一版全貌，必然重复排）→ ③追加进 {@code dynamicContext.foreshadowSchedules} 并落盘。
     *
     * 质量校验（"至少 1 条跨阶段"）在这里判定，不在 parse 里——
     * 它是补采质量问题而非格式问题：格式不合格整表退回，质量问题**重问一次**，
     * 仍不满足则**告警放行**（排期质量差不该让整批失败）。
     *
     * fail-soft：拿不到排期表时不阻断规划——此时全链路行为与引入 P2b 前完全一致
     * （种子的 {@code scheduledPayoffChapter} 保持 null，清账过滤与漏收指标都不触发）。
     */
    private record PreparedSchedule(int stageNo, int startChapter, int endChapter,
                                    List<ForeshadowScheduleEntity.ScheduleItem> items,
                                    int freshCount, int carriedCount, long crossStage) {}

    private PreparedSchedule prepareForeshadowSchedule(ArmoryCommandEntity requestParameter,
                                                       DefaultArmoryFactory.DynamicContext dynamicContext,
                                                       StoryContextEntity storyContext,
                                                       PromptContext promptContext,
                                                       StageBlueprintEntity blueprint) {
        if (blueprint == null || blueprint.getStartChapter() == null || blueprint.getEndChapter() == null) {
            return null;
        }
        if (dynamicContext.getJob() != null) dynamicContext.getJob().checkActive();
        Integer bookCap = dynamicContext.getMaxChapterCount();
        int hardTotal = bookCap == null ? blueprint.getEndChapter() : bookCap;
        List<ForeshadowScheduleEntity> schedules = dynamicContext.getForeshadowSchedules() != null
                ? List.copyOf(dynamicContext.getForeshadowSchedules()) : List.of();
        if (schedules.stream().anyMatch(x -> x != null
                && java.util.Objects.equals(x.getStageNo(), blueprint.getStageNo()))) {
            log.info("伏笔兑现排期表：第{}阶段已有排期，跳过补采（幂等）", blueprint.getStageNo());
            return null;
        }
        List<ForeshadowScheduleEntity.ScheduleItem> carried =
                ForeshadowScheduleEntity.carriableItems(ForeshadowScheduleEntity.latestOf(schedules));
        if (bookCap != null && bookCap <= blueprint.getEndChapter()
                && carried.stream().anyMatch(item -> canPayOffInFinalStage(item, blueprint.getStartChapter(), bookCap))) {
            log.info("伏笔兑现排期表：第{}阶段已近全书末章且有可兑现的结转排期，跳过冗余补采",
                    blueprint.getStageNo());
            return null;
        }

        List<ForeshadowScheduleEntity.ScheduleItem> fresh =
                askSchedule(requestParameter, dynamicContext, storyContext, promptContext, blueprint, hardTotal, carried);
        if (fresh == null) {
            log.warn("伏笔兑现排期补采未取得可用结果（第{}阶段）——本阶段不产生新排期，"
                    + "已有结转 {} 条继续生效；属已知降级而非静默", blueprint.getStageNo(), carried.size());
            return null;
        }
        boolean crossStagePossible = hardTotal > blueprint.getEndChapter();
        if (crossStagePossible && fresh.stream().noneMatch(i -> i.getPayoffChapter() != null
                && i.getPayoffChapter() > blueprint.getEndChapter())) {
            log.warn("伏笔排期补采质量不合格（第{}阶段）：没有任何一条跨阶段（payoffChapter 全部 ≤ {}），重问一次",
                    blueprint.getStageNo(), blueprint.getEndChapter());
            if (dynamicContext.getJob() != null) dynamicContext.getJob().checkActive();
            fresh = askSchedule(requestParameter, dynamicContext, storyContext, promptContext, blueprint, hardTotal, carried);
            if (fresh == null || fresh.stream().noneMatch(i -> i.getPayoffChapter() != null
                    && i.getPayoffChapter() > blueprint.getEndChapter())) {
                log.warn("伏笔排期补采二次仍无跨阶段条目（第{}阶段）——放行本次排期，"
                        + "该情形会让「本段内埋本段内收」继续存在，可经体检的伏笔跨度指标观测",
                        blueprint.getStageNo());
                if (fresh == null) {
                    return null;
                }
            }
        }
        if (dynamicContext.getJob() != null) dynamicContext.getJob().checkActive();
        List<ForeshadowScheduleEntity.ScheduleItem> merged =
                rollingOutlineService.mergeScheduleItems(carried, fresh);
        long crossStage = merged.stream().filter(i -> i.getPayoffChapter() != null
                && i.getPayoffChapter() > blueprint.getEndChapter()).count();
        return new PreparedSchedule(blueprint.getStageNo(), blueprint.getStartChapter(),
                blueprint.getEndChapter(), merged, fresh.size(), carried.size(), crossStage);
    }

    private void applyPreparedSchedule(DefaultArmoryFactory.DynamicContext dynamicContext, PreparedSchedule prepared) {
        if (prepared == null) {
            return;
        }
        if (dynamicContext.getJob() != null) dynamicContext.getJob().checkActive();
        List<ForeshadowScheduleEntity> schedules = dynamicContext.getForeshadowSchedules() != null
                ? new ArrayList<>(dynamicContext.getForeshadowSchedules()) : new ArrayList<>();
        if (schedules.stream().anyMatch(x -> x != null
                && java.util.Objects.equals(x.getStageNo(), prepared.stageNo()))) {
            return;
        }
        schedules.add(ForeshadowScheduleEntity.builder()
                .stageNo(prepared.stageNo())
                .startChapter(prepared.startChapter())
                .endChapter(prepared.endChapter())
                .items(prepared.items())
                .build());
        dynamicContext.setForeshadowSchedules(schedules);
        Path storyDir = dynamicContext.getStoryDir();
        // 批内新增的排期随下一章和蓝图原子提交，取消时不留下孤立排期。
        if (storyDir != null && !dynamicContext.isChapterStateCommitted()) {
            try {
                storyRepository.writeForeshadowSchedule(storyDir, schedules);
            } catch (Exception e) {
                log.error("伏笔排期表落盘失败，本轮仅内存生效", e);
            }
        }
        log.info("伏笔兑现排期表（第{}阶段）：新增 {} 条 + 结转 {} 条 = {} 条，其中跨阶段 {} 条",
                prepared.stageNo(), prepared.freshCount(), prepared.carriedCount(),
                prepared.items().size(), prepared.crossStage());
    }

    private static boolean canPayOffInFinalStage(ForeshadowScheduleEntity.ScheduleItem item, int start, int end) {
        Integer plant = item.getPlantChapter();
        Integer payoff = item.getPayoffChapter();
        if (item.parked() || StringUtils.isBlank(item.getIntent()) || plant == null || payoff == null
                || payoff <= plant || payoff < start || payoff > end) {
            return false;
        }
        return ForeshadowScheduleEntity.STATUS_PLANTED.equals(item.getStatus())
                || (ForeshadowScheduleEntity.STATUS_PLANNED.equals(item.getStatus()) && plant >= start);
    }

    /** 单次排期补采调用（含解析）——供"质量不合格重问一次"复用 */
    private List<ForeshadowScheduleEntity.ScheduleItem> askSchedule(
            ArmoryCommandEntity requestParameter, DefaultArmoryFactory.DynamicContext dynamicContext,
            StoryContextEntity storyContext, PromptContext promptContext, StageBlueprintEntity blueprint,
            int hardTotal, List<ForeshadowScheduleEntity.ScheduleItem> carried) {
        String repairPrompt = rollingOutlineService.buildForeshadowScheduleRepairPrompt(
                storyContext, blueprint, hardTotal, carried, dynamicContext.getChapterSummaries());
        Map<String, String> repairPrompts = new HashMap<>();
        String raw;
        try {
            raw = llmInvokeService.invoke(requestParameter.getStoryVO(), PromptScene.STAGE_BLUEPRINT,
                    repairPromptContext(promptContext), repairPrompt, repairPrompts);
        } catch (Exception e) {
            LlmErrorClassifier.rethrowControlSignal(e);
            log.warn("伏笔排期补采调用失败：{}", e.getMessage());
            return null;
        }
        recordBlueprintPrompts(dynamicContext, repairPrompts);
        RollingOutlineService.ForeshadowSchedulePatch patch =
                rollingOutlineService.parseForeshadowSchedulePatch(raw, blueprint, hardTotal);
        return patch == null ? null : patch.foreshadowSchedule();
    }

    /**
     * **章级主线推进补采**：主 prompt 遗漏 {@code mainLineByChapter} 时补问一次，且只问这一项。
     *
     * 与 {@link #repairSuspenseLadder} 同一套理由与形态：长 prompt 里的逐章数组会被静默省略，
     * 短聚焦 prompt 服从率高得多。**缺了两者的后果不同但同样静默**——
     * 缺档位表 ⇒ 纵向校验空转；缺章级推进 ⇒ 横向校验空转、段计划继续多章复用同一句描述。
     *
     * 补采仍拿不到时**必须告警**：否则"跑了但没生效"与"没跑"事后无法区分。
     * 不阻断规划——本字段缺失只降级"章级推进校验"，不该让整批失败（fail-soft）。
     */
    private void repairMainLine(ArmoryCommandEntity requestParameter,
                                DefaultArmoryFactory.DynamicContext dynamicContext,
                                StoryContextEntity storyContext, PromptContext promptContext,
                                StageBlueprintEntity blueprint) {
        if (blueprint == null || blueprint.getStartChapter() == null) {
            return;
        }
        int end = RollingOutlineService.mainLineWindowEnd(blueprint);
        int expected = Math.max(1, end - blueprint.getStartChapter() + 1);
        // 触发口径取**宽松**（有内容就不补问），与档位表的 usable(ladder) 同款：
        // 补采只负责"把缺的字段问出来"，**覆盖是否完整交给下游校验**
        // （validateMainLineAdvance 会逐章报"未声明"，不会静默放过）。
        // 若这里改判"必须恰好覆盖排期窗"，同一份夹具在不同窗口的用例会反复触发补采，
        // 而补采本身是额外一次 LLM 调用——用严格口径换来的收益不抵成本。
        if (blueprint.getMainLineByChapter() != null && !blueprint.getMainLineByChapter().isEmpty()) {
            return;
        }
        log.warn("阶段蓝图未给出章级主线推进（第{}阶段，应覆盖第{}-{}章共 {} 条），触发聚焦补采",
                blueprint.getStageNo(), blueprint.getStartChapter(), end, expected);
        String repairPrompt = rollingOutlineService.buildMainLineRepairPrompt(storyContext, blueprint,
                dynamicContext.getChapterSummaries());
        Map<String, String> repairPrompts = new HashMap<>();
        String raw;
        try {
            raw = llmInvokeService.invoke(requestParameter.getStoryVO(), PromptScene.STAGE_BLUEPRINT,
                    repairPromptContext(promptContext), repairPrompt, repairPrompts);
        } catch (Exception e) {
            LlmErrorClassifier.rethrowControlSignal(e);
            log.warn("章级主线推进补采调用失败，第{}阶段的章级推进校验将跳过：{}",
                    blueprint.getStageNo(), e.getMessage());
            return;
        }
        recordBlueprintPrompts(dynamicContext, repairPrompts);
        RollingOutlineService.MainLinePatch patch =
                rollingOutlineService.parseMainLinePatch(raw, blueprint);
        if (patch == null || patch.mainLineByChapter() == null || patch.mainLineByChapter().isEmpty()) {
            log.warn("章级主线推进补采仍未取得可用结果（第{}阶段）——本阶段的「章级主线推进」注入与校验"
                    + "将跳过，段计划的多章雷同问题暂不受约束，属已知降级而非静默", blueprint.getStageNo());
            return;
        }
        blueprint.setMainLineByChapter(patch.mainLineByChapter());
        log.info("章级主线推进补采成功（第{}阶段）：第 {}-{} 章共 {} 条",
                blueprint.getStageNo(), blueprint.getStartChapter(), end,
                patch.mainLineByChapter().size());
    }

    /**
     * **章级推进线别纪律** ：对补采产出的章级主线推进做机械校验——
     * 每条须带剧情线标签、悬疑暗线不得超半数/连续两章，并检查明确的复述与解题喝彩循环。
     * 配比与重复风险共用一次返修额度，不叠加额外的模型调用循环。
     * 违规走聚焦补采同款"带反馈重问一次"：按原补采 prompt 追加驳回反馈重取，
     * 补丁可用则替换；仍违规则 WARN 留痕放行——蓝图层没有重试循环，
     * 下游还有段计划的对话承载闸门作第二道兜底。
     */
    private void enforceMainLineDiscipline(ArmoryCommandEntity requestParameter,
                                           DefaultArmoryFactory.DynamicContext dynamicContext,
                                           StoryContextEntity storyContext, PromptContext promptContext,
                                           StageBlueprintEntity blueprint) {
        List<String> issues = mainLineReviewIssues(blueprint, dynamicContext.getChapterSummaries());
        if (issues.isEmpty()) {
            log.info("阶段蓝图第{}阶段章级推进线别分布: {}", blueprint.getStageNo(),
                    RollingOutlineService.mainLineDistribution(blueprint));
            return;
        }
        log.warn("阶段蓝图第{}阶段的章级推进存在配比/重复风险，共用一次反馈返修：{}",
                blueprint.getStageNo(), String.join("；", issues));
        String retryPrompt = rollingOutlineService.buildMainLineRepairPrompt(storyContext, blueprint,
                dynamicContext.getChapterSummaries())
                + "\n【待修改的上一版章级推进】（不是合格示例）\n"
                + JSON.toJSONString(blueprint.getMainLineByChapter())
                + RollingOutlineService.mainLineDisciplineFeedback(issues);
        Map<String, String> retryPrompts = new HashMap<>();
        String raw;
        try {
            raw = llmInvokeService.invoke(requestParameter.getStoryVO(), PromptScene.STAGE_BLUEPRINT,
                    repairPromptContext(promptContext), retryPrompt, retryPrompts);
        } catch (Exception e) {
            LlmErrorClassifier.rethrowControlSignal(e);
            log.warn("第{}阶段章级推进线别纪律重问调用失败，按现状放行：{}",
                    blueprint.getStageNo(), e.getMessage());
            return;
        }
        recordBlueprintPrompts(dynamicContext, retryPrompts);
        RollingOutlineService.MainLinePatch patch = rollingOutlineService.parseMainLinePatch(raw, blueprint);
        if (patch == null || patch.mainLineByChapter() == null || patch.mainLineByChapter().isEmpty()) {
            log.warn("章级推进线别纪律重问未取得可用补丁，按现状放行（第{}阶段）", blueprint.getStageNo());
            return;
        }
        blueprint.setMainLineByChapter(patch.mainLineByChapter());
        List<String> stillBad = mainLineReviewIssues(blueprint, dynamicContext.getChapterSummaries());
        if (stillBad.isEmpty()) {
            log.info("章级推进线别纪律：重问后通过（第{}阶段）——线别分布: {}", blueprint.getStageNo(),
                    RollingOutlineService.mainLineDistribution(blueprint));
        } else {
            log.warn("章级推进线别纪律重问后仍未通过，放行本次蓝图（第{}阶段）：{}",
                    blueprint.getStageNo(), String.join("；", stillBad));
        }
    }

    private List<String> mainLineReviewIssues(StageBlueprintEntity blueprint, List<ChapterSummaryEntity> summaries) {
        List<String> issues = new ArrayList<>(RollingOutlineService.mainLineDisciplineIssues(blueprint));
        issues.addAll(NarrativeProgressionPolicy.issues(blueprint, summaries));
        return issues;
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
        if (dynamicContext.getJob() != null) dynamicContext.getJob().checkActive();
        Map<String, String> reviewPrompts = new HashMap<>();
        // storyVO/module 理论上必有（触发层装配），防御性兜底：缺模型配置时核验跳过走 fail-soft
        StoryVO.Module module = requestParameter.getStoryVO() == null
                ? null : requestParameter.getStoryVO().getModule();
        List<StageBlueprintEntity.ExitConditionResult> results = stageExitReviewService.review(
                module, previous, evidence, reviewPrompts);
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
            if (Boolean.TRUE.equals(result.getMet()) || StringUtils.isBlank(result.getCondition())) {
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

    /**
     * 结转任务机械兜底：上一版标记为"进行中"的任务，若模型输出的 carriedTasks 里既没有
     * 同名条目、也没有判为完成/放弃的记录，则原样补回（不信任模型的一次服从）。
     *
     * 上一版进行中任务需显式作为输入，并用机械兜底补回遗漏处置的条目。
     * 与 {@link #mergeUnmetExitConditions} 同款，不把可靠性押在模型一次服从上。
     *
     * 补回条目一律标"进行中"并注明来源，供阶段末复核与人工复盘；
     * 与已有条目按内容双向包含去重，避免与模型自己写的措辞略异版本重复登记。
     */
    private void mergeMissingCarriedTasks(StageBlueprintEntity previous, StageBlueprintEntity blueprint) {
        if (previous == null || previous.getCarriedTasks() == null || previous.getCarriedTasks().isEmpty()
                || blueprint == null) {
            return;
        }
        List<StageBlueprintEntity.CarriedTaskEntity> carried = blueprint.getCarriedTasks() != null
                ? new ArrayList<>(blueprint.getCarriedTasks()) : new ArrayList<>();
        boolean changed = false;
        for (StageBlueprintEntity.CarriedTaskEntity task : previous.getCarriedTasks()) {
            if (task == null || StringUtils.isBlank(task.getContent())) {
                continue;
            }
            // 只兜底"进行中"：完成/放弃是模型对上一版的显式处置，不该被复活
            String status = StringUtils.defaultIfBlank(task.getStatus(), "进行中").trim();
            if (!"进行中".equals(status)) {
                continue;
            }
            String content = task.getContent().trim();
            if (containsCondition(carried, content)) {
                continue;
            }
            carried.add(new StageBlueprintEntity.CarriedTaskEntity(content, "进行中",
                    "机械结转兜底：上一版标记进行中，模型本次未登记处置（原 note："
                            + StringUtils.abbreviate(StringUtils.defaultString(task.getNote(), "无"), 120) + "）"));
            changed = true;
        }
        if (changed) {
            blueprint.setCarriedTasks(carried);
            log.info("结转任务机械兜底：补回模型漏登记的进行中任务，第{}阶段结转 {} 条",
                    blueprint.getStageNo(), carried.size());
        }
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

    /**
     * 蓝图 prompt 以 blueprint: 前缀并入 usedPromptMap（计划节点复用该 map，不再覆盖），
     * 供生成记录复盘
     */
    /**
     * 蓝图 prompt 并入 usedPromptMap 供复盘（blueprint: 前缀，合并式写入——
     * 链式生成多版/退出条件核验的 prompt 记录互相保留，不互相覆盖）
     */
    /**
     * 悬念档位表**聚焦补采**：主 prompt 遗漏这两项时再问一次，且**只问这两个字段**。
     *
     * 设计依据来自实测：同一条要求放在完整蓝图 prompt（十几个要求 + 长 schema）里会被静默省略，
     * 而单独用短 prompt 问则 100% 给出且质量合格（5 档、可观察表述）。
     * 所以可靠性靠"缺了就补问"，不靠"要求写得够醒目"——后者对长 prompt 无效。
     *
     * 补采也拿不到时**必须告警**：此时推进闸门与 suspenseHold 指标都会静默失效，
     * 而日志若不留痕，事后无从判断"到底跑了没跑"。
     */
    private void repairSuspenseLadder(ArmoryCommandEntity requestParameter,
                                      DefaultArmoryFactory.DynamicContext dynamicContext,
                                      StoryContextEntity storyContext, PromptContext promptContext,
                                      StageBlueprintEntity blueprint) {
        log.warn("阶段蓝图未给出悬念档位表（第{}阶段），触发聚焦补采", blueprint.getStageNo());
        String repairPrompt = rollingOutlineService.buildSuspenseLadderRepairPrompt(storyContext, blueprint,
                dynamicContext.getChapterSummaries());
        Map<String, String> repairPrompts = new HashMap<>();
        String raw;
        try {
            raw = llmInvokeService.invoke(requestParameter.getStoryVO(), PromptScene.STAGE_BLUEPRINT,
                    repairPromptContext(promptContext), repairPrompt, repairPrompts);
        } catch (Exception e) {
            LlmErrorClassifier.rethrowControlSignal(e);
            log.warn("悬念档位补采调用失败，第{}阶段的主线推进闸门将跳过：{}",
                    blueprint.getStageNo(), e.getMessage());
            return;
        }
        recordBlueprintPrompts(dynamicContext, repairPrompts);
        RollingOutlineService.SuspenseLadderPatch patch = rollingOutlineService.parseSuspenseLadderPatch(raw);
        if (patch == null || !SuspenseLadderPolicy.usable(patch.suspenseLadder())) {
            log.warn("悬念档位补采仍未取得可用档位表（第{}阶段）——本阶段的「主线推进」闸门与 suspenseHold "
                    + "指标将跳过，属已知降级而非静默", blueprint.getStageNo());
            return;
        }
        if (StringUtils.isBlank(blueprint.getCoreSuspense())) {
            blueprint.setCoreSuspense(patch.coreSuspense());
        }
        blueprint.setSuspenseLadder(patch.suspenseLadder());
        log.info("悬念档位补采成功（第{}阶段）：{} 档", blueprint.getStageNo(), patch.suspenseLadder().size());
    }

    /** 蓝图聚焦补采只补单个 JSON 字段，跳过 12K 动态教材保持短聚焦输入。 */
    private static PromptContext repairPromptContext(PromptContext base) {
        if (base == null) {
            return PromptContext.builder().skipDynamicReferences(true).build();
        }
        return PromptContext.builder()
                .theme(base.getTheme())
                .style(base.getStyle())
                .chapterType(base.getChapterType())
                .chapterNo(base.getChapterNo())
                .totalChapters(base.getTotalChapters())
                .chapterBrief(base.getChapterBrief())
                .targetFields(base.getTargetFields())
                .directWriterMode(base.isDirectWriterMode())
                .skipDynamicReferences(true)
                .build();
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
