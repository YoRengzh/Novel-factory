package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.aggregate.ChapterPlanAggregate;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmInvokeService;
import cn.novel.yonren.domain.novel.service.armory.llm.PlanBranchService;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowLedgerPressurePolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowReplay;
import cn.novel.yonren.domain.novel.service.armory.quality.PlotStagnationPolicy;
import cn.novel.yonren.domain.novel.service.job.GenerationJob;
import cn.novel.yonren.types.enums.PromptScene;
import cn.novel.yonren.types.enums.ResponseCode;
import cn.novel.yonren.types.exception.AppException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 段计划规划器：一次规划一段（startChapter..endChapter）的章节计划，是惰性分段规划的执行体。
 *
 * 为什么分段规划：批次开头一次性规划整批会让后段计划基于过旧的记忆——
 * 写手已经写出了新的事实，而计划还停在批次开始时的设想。改为推进到段边界时用**最新记忆**
 * 规划下一段（见 {@code ChapterWorker#planNextSegment}），后段计划才不陈旧。
 *
 * 全流程（{@link #planSegment}）：
 *
 *   · 调用与降级：{@link #invokeWithFallback} 解析失败重试至 {@link #MAX_ATTEMPTS} 次；
 *       分支推演（{@code plan.branches>1}）时多版生成、自评风险后择优；全败抛 AppException
 *       （计划是整批的地基，缺失无法继续——与蓝图/卷的 fail-soft 不同）。
 *   · 编号校正与结构校验：模型输出段内编号（从 1 起）时平移为全局编号；
 *       {@code validateSegmentStructure} 校验条数、连续性、标题齐备。
 *   · 前情来源、时间和内容检查共用一次带反馈重规划。明确依赖的前情仍不可核验时停止，
 *       普通内容问题通过 {@link PlannedSegment#residualGateIssues} 交给下游。
 *
 * 失败哲学：结构问题（条数/编号）硬失败——半张计划比没有更危险，会让逐章循环取到错位条目；
 * 内容问题（推进弱、对白少）软处理——宁可这一段推进弱一点，也不要因规划僵持让整批失败。
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class ChapterPlanSegmentPlanner {

    /**
     * 计划输出 schema 复杂（嵌套数组+枚举），格式抖动概率高于正文/摘要，重试上限 2 次
     */
    static final int MAX_ATTEMPTS = 2;

    private final LlmInvokeService llmInvokeService;

    private final PlanBranchService planBranchService;

    /**
     * 场景因果核验（可选）。为 null 或模式为 OFF 时完全不调用，规划行为与引入前一致。
     * 可选注入，单测可直接构造。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PlanCausalityReviewService planCausalityReviewService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private StoryProperties storyProperties;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private IStoryRepository storyRepository;

    /** 规划结果。旧闸门残余与写手安全的逐章停滞提示分开，不能把规划重试指令当作正文要求。 */
    public record PlannedSegment(String raw, ChapterPlanAggregate plan, String residualGateIssues,
                                 Map<Integer, String> plotStagnationNotices) {
        public PlannedSegment {
            plotStagnationNotices = plotStagnationNotices == null ? Map.of() : Map.copyOf(plotStagnationNotices);
        }

        public PlannedSegment(String raw, ChapterPlanAggregate plan, String residualGateIssues) {
            this(raw, plan, residualGateIssues, Map.of());
        }
    }

    /**
     * 规划一段（startChapter..endChapter）：全流程见类注释。全败抛 AppException。
     *
     * @param blueprint   该段生效的阶段蓝图（可为 null=无蓝图模式，闸门按"无档位表"口径跳过）
     * @param rosterNames 角色名册（角色账本姓名，调用方由摘要构建；可空）——
     *                    对话承载闸门"事件里是否出现两个已知人物"的人名来源；
     *                    空名册时降级为仅按本章 characters 判定，池仍不足则人名/占比两条跳过
     */
    public PlannedSegment planSegment(StoryVO storyVO, PromptContext ctx, String prompt,
                                      int startChapter, int endChapter,
                                      StageBlueprintEntity blueprint,
                                      List<String> rosterNames,
                                      Map<String, String> usedPromptMap) {
        return planSegment(storyVO, ctx, prompt, startChapter, endChapter, blueprint, rosterNames,
                usedPromptMap, null, null, null);
    }

    /**
     * 带伏笔账数据的重载：伏笔净增闸门（高压期）需要历史摘要与结算台账来判定在途水位。
     *
     * 与 {@code rosterNames} 同款——都由调用方从上下文提取后显式传入，规划器不依赖上下文对象，
     * 便于单测直接构造。两个参数可为 null（无数据时该闸门按"非高压期"跳过，行为与引入前一致）。
     */
    public PlannedSegment planSegment(StoryVO storyVO, PromptContext ctx, String prompt,
                                      int startChapter, int endChapter,
                                      StageBlueprintEntity blueprint,
                                      List<String> rosterNames,
                                      Map<String, String> usedPromptMap,
                                      List<ChapterSummaryEntity> summariesForPressure,
                                      List<ForeshadowSettlementEntity> settlementsForPressure) {
        return planSegment(storyVO, ctx, prompt, startChapter, endChapter, blueprint, rosterNames,
                usedPromptMap, summariesForPressure, settlementsForPressure, null);
    }

    /**
     * 带作业载体的重载：规划期每两次模型调用之间检查取消/熔断信号。
     *
     * 为什么需要：本方法一次调用最多串起 9 次 LLM 请求（分支推演 3 次 + 按方向生成 2 次 +
     * 单稿降级重试 2 次 + 带反馈重规划 2 次），单次请求可达数分钟。入口处的一次检查
     * （{@code CallChapterPlanLlmNode}）挡不住这条内部链路——实测用户点取消后仍等了约 8 分钟才停。
     * {@code job} 为 null（同步调试路径）时全部检查跳过，行为与引入前一致。
     */
    public PlannedSegment planSegment(StoryVO storyVO, PromptContext ctx, String prompt,
                                      int startChapter, int endChapter,
                                      StageBlueprintEntity blueprint,
                                      List<String> rosterNames,
                                      Map<String, String> usedPromptMap,
                                      List<ChapterSummaryEntity> summariesForPressure,
                                      List<ForeshadowSettlementEntity> settlementsForPressure,
                                      GenerationJob job) {
        return planSegment(storyVO, ctx, prompt, startChapter, endChapter, blueprint, rosterNames,
                usedPromptMap, summariesForPressure, settlementsForPressure, job, null);
    }

    /** 正式调用传入历史与故事目录，核验器据此读取与规划 prompt 同源的事实。旧重载不改默认行为。 */
    public PlannedSegment planSegment(StoryVO storyVO, PromptContext ctx, String prompt,
                                      int startChapter, int endChapter,
                                      StageBlueprintEntity blueprint,
                                      List<String> rosterNames,
                                      Map<String, String> usedPromptMap,
                                      List<ChapterSummaryEntity> summariesForPressure,
                                      List<ForeshadowSettlementEntity> settlementsForPressure,
                                      GenerationJob job, Path storyDir) {
        return planSegment(storyVO, ctx, prompt, startChapter, endChapter, blueprint, rosterNames,
                usedPromptMap, summariesForPressure, settlementsForPressure, job, storyDir,
                storyProperties == null ? null : storyProperties.getNarrative(), List.of(), null);
    }

    /** 支持透传章级叙事配置快照、重排优先保留前提与阶段蓝图上下文，避免生成中改配置或撤销授权撕裂。 */
    public PlannedSegment planSegment(StoryVO storyVO, PromptContext ctx, String prompt,
                                      int startChapter, int endChapter,
                                      StageBlueprintEntity blueprint,
                                      List<String> rosterNames,
                                      Map<String, String> usedPromptMap,
                                      List<ChapterSummaryEntity> summariesForPressure,
                                      List<ForeshadowSettlementEntity> settlementsForPressure,
                                      GenerationJob job, Path storyDir,
                                      StoryProperties.NarrativeProperties narrativeOverride,
                                      Collection<String> preferredPremiseIds,
                                      List<StageBlueprintEntity> stageBlueprints) {
        throwIfCancelled(job, "段计划", 1, MAX_ATTEMPTS);
        int expected = endChapter - startChapter + 1;
        String label = "第" + startChapter + "-" + endChapter + "章段";

        ctx = ChapterPlanPromptService.referenceContext(ctx, blueprint, summariesForPressure, startChapter, endChapter);
        var premises = PlanPremises.from(summariesForPressure, startChapter, narrativeOverride, preferredPremiseIds);
        prompt += premises.prompt();
        PlannedSegment parsed = invokeWithFallback(storyVO, ctx, prompt, label, expected, usedPromptMap, true, job);
        // 段内编号校正：模型输出段内编号（从 1 起）时平移为全局编号
        prepareSegment(parsed.plan(), expected, startChapter);

        // 主线推进闸门 + 一次带反馈重规划：把违规原文回注给规划模型让它自己修，
        // 而不是直接抛异常（那等于把整批交给下一次随机采样），也不静默放行（那等于没有闸门）。
        // 粗档保持序比较；独有的章级细推进通过蓝图对表后，同档不再被直接当成停滞。
        List<String> suspenseLadder = blueprint == null ? null : blueprint.getSuspenseLadder();
        ChapterPlanChecks.canonicalizeSuspenseBeats(parsed.plan().getChapters(), suspenseLadder);
        if (!ChapterPlanChecks.hasUsableLadder(blueprint)) {
            // 留痕：静默跳过与"跑了但没触发"事后无法区分（无蓝图模式/老故事属已知降级）
            // 注意：档位表不可用只跳过**档位序比较**；档位描述去重不依赖档位表，仍会执行（见 validateSuspenseAdvance）
            log.info("{}主线推进闸门：无可用档位表，跳过档位序比较（档位描述去重仍然执行）", label);
        } else {
            log.info("{}主线推进闸门启用：档位表 {} 档，校验 {} 章", label, suspenseLadder.size(), expected);
        }
        // 章级主线推进：与档位是两个维度——档位答"走到第几格"（纵向），
        // 本项答"这一章主线做了什么"（横向）。档位只有 3-6 档覆盖整个阶段，
        // 多章共用同一档是常态，故横向维度必须独立校验。
        List<StageBlueprintEntity.MainLineBeat> mainLine =
                blueprint == null ? null : blueprint.getMainLineByChapter();
        if (mainLine == null || mainLine.isEmpty()) {
            log.info("{}章级主线推进闸门跳过：蓝图未给出 mainLineByChapter"
                    + "（老数据或补采失败，属已知降级而非静默）", label);
        }
        Integer pacingBudgetYear = blueprint == null ? null : blueprint.getPacingBudgetStartYear();
        Integer latestAnchorYear = StoryPacing.latestAnchorYear(summariesForPressure);
        boolean pacingCaughtUp = pacingBudgetYear != null && latestAnchorYear != null && latestAnchorYear >= pacingBudgetYear;
        boolean jumpRequired = !pacingCaughtUp && pacingBudgetYear != null
                && blueprint.getPacingLagYears() != null
                && blueprint.getPacingLagYears() >= cn.novel.yonren.domain.novel.service.armory.node.BuildStageBlueprintNode.PACING_HARD_JUMP_YEARS;
        log.info("{}对话承载闸门启用：校验 {} 章（non-transition ≥{} / transition ≥{}；账本名册 {} 名）",
                label, expected, ChapterPlanChecks.DIALOGUE_SCENES_MIN,
                ChapterPlanChecks.DIALOGUE_SCENES_MIN_TRANSITION,
                rosterNames == null ? 0 : rosterNames.size());
        int asOfChapter = startChapter - 1;
        var foreshadows = ForeshadowReplay.through(summariesForPressure, settlementsForPressure, asOfChapter);
        List<String> openThreads = openThreadsOf(foreshadows);
        var reviewer = FactReferenceSource.planReviewer(summariesForPressure, startChapter, storyRepository, storyDir);
        GateIssues firstIssues = evaluateGates(parsed.plan().getChapters(), blueprint, summariesForPressure,
                mainLine, suspenseLadder, rosterNames, foreshadows, asOfChapter, openThreads,
                jumpRequired, pacingBudgetYear, FactReferenceSource.unsupportedPremise(parsed.plan().getChapters(), reviewer));
        if (firstIssues.netGrowthIssue() != null) {
            log.warn("{}伏笔净增闸门未通过（高压期）：{}", label, firstIssues.netGrowthIssue());
        }
        if (firstIssues.jumpSwallowIssue() != null) {
            log.warn("{}跳月吞线闸门未通过：{}", label, firstIssues.jumpSwallowIssue());
        }
        if (!firstIssues.hasAny()) {
            log.info("{}主线/章级推进闸门通过（档位表{}；章级推进 {} 条{}）", label,
                    ChapterPlanChecks.hasUsableLadder(blueprint) ? " " + suspenseLadder.size() + " 档" : "不可用",
                    mainLine == null ? 0 : mainLine.size(),
                    jumpRequired ? "；追进度跳接校验通过" : "");
            return withCausality(parsed, storyVO, blueprint, stageBlueprints, summariesForPressure,
                    startChapter, endChapter, job, usedPromptMap, storyDir, premises);
        }
        StringBuilder feedback = buildGateFeedback(firstIssues, pacingBudgetYear)
                .append(ChapterPlanChecks.plotStagnationFeedback(firstIssues.plotStagnation()))
                .append(ChapterPlanChecks.administrativeHookFeedback(firstIssues.administrativeHooks()));
        boolean canKeepFirst = firstIssues.hasSoftPacingIssue() && firstIssues.canUseAsSoftFallback();
        log.warn("{}推进校验未通过，带违规信息重新规划一次：{}", label, firstIssues.summary());
        PlannedSegment retry;
        try {
            PlannedSegment candidate = invokeWithFallback(storyVO, ctx,
                    prompt + feedback, label, expected, usedPromptMap, false, job);
            prepareSegment(candidate.plan(), expected, startChapter);
            ChapterPlanChecks.canonicalizeSuspenseBeats(candidate.plan().getChapters(), suspenseLadder);
            retry = candidate;
        } catch (RuntimeException failure) {
            if (!canKeepFirst) {
                throw failure;
            }
            LlmErrorClassifier.rethrowControlSignal(failure);
            throwIfCancelled(job, label, 1, MAX_ATTEMPTS);
            log.warn("{}软纠偏稿不可用（{}），保留结构和硬时间合规的首稿", label, failure.getClass().getSimpleName());
            retry = null;
        }
        if (retry != null) {
            throwIfCancelled(job, label, 1, MAX_ATTEMPTS);
            GateIssues retryIssues = evaluateGates(retry.plan().getChapters(), blueprint, summariesForPressure,
                    mainLine, suspenseLadder, rosterNames, foreshadows, asOfChapter, openThreads,
                    jumpRequired, pacingBudgetYear, FactReferenceSource.unsupportedPremise(retry.plan().getChapters(), reviewer));
            if (canKeepFirst && (!retryIssues.canUseAsSoftFallback() || retryIssues.hasSoftPacingIssue()
                    || retryIssues.introducesLegacyIssue(firstIssues))) {
                log.warn("{}软纠偏未解决节奏/落点或引入新违规，保留结构和硬时间合规的首稿：{}", label, retryIssues.summary());
            } else {
                if (retryIssues.premiseIssue() != null) {
                    throw new AppException(ResponseCode.UN_ERROR.getCode(),
                            label + "重规划后" + retryIssues.premiseIssue() + "，未进入正文生成");
                }
                if (jumpRequired && retryIssues.hasHardTimeIssue()) {
                    throw new AppException(ResponseCode.UN_ERROR.getCode(),
                            label + "追进度跳接两次重规划仍未通过时间校验（大纲预算 " + pacingBudgetYear
                                    + " 年，滞后 " + blueprint.getPacingLagYears() + " 年）。"
                                    + "为防止整批在旧时间线空转，本批终止：请在大纲中显式声明时间跳跃，"
                                    + "或调整段时间标记后重试");
                }
                if (retryIssues.hasAnyNonPacing() || retryIssues.hasSoftPacingIssue()) {
                    log.warn("{}推进校验二次未通过，放行本次计划（已重规划一次）：{}", label, retryIssues.summary());
                    retry = withResidual(retry, retryIssues, pacingBudgetYear);
                } else {
                    log.info("{}推进校验：重规划后通过", label);
                }
                return withCausality(retry, storyVO, blueprint, stageBlueprints, summariesForPressure,
                        startChapter, endChapter, job, usedPromptMap, storyDir, premises);
            }
        }
        // 首稿已经通过结构与硬时间检查；仍须经过既有因果核验，不能借软项绕过它。
        return withCausality(withResidual(parsed, firstIssues, pacingBudgetYear), storyVO, blueprint, stageBlueprints,
                summariesForPressure, startChapter, endChapter, job, usedPromptMap, storyDir, premises);
    }

    private record GateIssues(String premiseIssue, String ladderIssue, String mainLineIssue, String timeOrderIssue,
                              String pacingIssue, String sceneReplayIssue, String dialogueIssue,
                              String netGrowthIssue, String jumpSwallowIssue, String continuityIssue,
                              List<PlotStagnationPolicy.Finding> plotStagnation, List<Integer> administrativeHooks) {
        boolean hasAny() {
            return hasAnyNonPacing() || pacingIssue != null || hasSoftPacingIssue();
        }

        boolean hasSoftPacingIssue() {
            return !plotStagnation.isEmpty() || !administrativeHooks.isEmpty();
        }

        boolean hasHardTimeIssue() {
            return timeOrderIssue != null || pacingIssue != null;
        }

        boolean canUseAsSoftFallback() {
            // 承接校验也包含同日/章内倒流、跨日偏移等硬约束；软项兜底不能吞掉这些结果。
            return !hasHardTimeIssue() && continuityIssue == null && premiseIssue == null;
        }

        boolean introducesLegacyIssue(GateIssues first) {
            return (ladderIssue != null && first.ladderIssue == null)
                    || (mainLineIssue != null && first.mainLineIssue == null)
                    || (sceneReplayIssue != null && first.sceneReplayIssue == null)
                    || (dialogueIssue != null && first.dialogueIssue == null)
                    || (netGrowthIssue != null && first.netGrowthIssue == null)
                    || (jumpSwallowIssue != null && first.jumpSwallowIssue == null);
        }

        boolean hasAnyNonPacing() {
            return premiseIssue != null || ladderIssue != null || mainLineIssue != null || timeOrderIssue != null
                    || sceneReplayIssue != null || dialogueIssue != null
                    || netGrowthIssue != null || jumpSwallowIssue != null
                    || continuityIssue != null;
        }

        String summary() {
            return String.join("｜",
                    orDash(premiseIssue), orDash(ladderIssue), orDash(mainLineIssue), orDash(timeOrderIssue),
                    orDash(pacingIssue), orDash(sceneReplayIssue), orDash(dialogueIssue),
                    orDash(netGrowthIssue), orDash(jumpSwallowIssue), orDash(continuityIssue))
                    + (plotStagnation.isEmpty() ? "" : "｜停滞候选章=" + plotStagnation.stream()
                            .map(PlotStagnationPolicy.Finding::chapterNo).toList())
                    + (administrativeHooks.isEmpty() ? "" : "｜纯日程落点章=" + administrativeHooks);
        }

        private static String orDash(String s) {
            return s == null ? "-" : s;
        }
    }

    private static GateIssues evaluateGates(List<ChapterPlanItemEntity> chapters,
                                            StageBlueprintEntity blueprint,
                                            List<ChapterSummaryEntity> summariesForPressure,
                                            List<StageBlueprintEntity.MainLineBeat> mainLine,
                                            List<String> suspenseLadder,
                                            List<String> rosterNames,
                                            ForeshadowReplay.Projection foreshadows,
                                            int asOfChapter,
                                            List<String> openThreads,
                                            boolean jumpRequired,
                                            Integer pacingBudgetYear, String premiseIssue) {
        return new GateIssues(premiseIssue,
                ChapterPlanChecks.validateSuspenseAdvance(chapters, blueprint, summariesForPressure),
                ChapterPlanChecks.validateMainLineAdvance(chapters, mainLine),
                TimeAdvanceChecks.validateMonotonic(chapters),
                jumpRequired ? ChapterPlanChecks.validateTimeAdvancePacing(chapters, pacingBudgetYear) : null,
                ChapterPlanChecks.validateSceneReplay(chapters, suspenseLadder, summariesForPressure),
                ChapterPlanChecks.validateDialogueCarriage(chapters, rosterNames),
                ForeshadowLedgerPressurePolicy.validatePlanNetGrowth(chapters, foreshadows, asOfChapter),
                ChapterPlanChecks.validateJumpDoesNotSwallowThreads(chapters, openThreads),
                ContinuityRhythmPolicy.validate(chapters, summariesForPressure, jumpRequired),
                ChapterPlanChecks.validatePlotStagnation(chapters, summariesForPressure),
                ChapterPlanChecks.administrativeHooks(chapters));
    }

    private static PlannedSegment withResidual(PlannedSegment segment, GateIssues issues, Integer pacingBudgetYear) {
        String oldGateFeedback = issues.hasAnyNonPacing() ? buildGateFeedback(issues, pacingBudgetYear).toString() : null;
        Map<Integer, String> notices = new LinkedHashMap<>();
        for (var finding : issues.plotStagnation()) {
            notices.put(finding.chapterNo(), finding.writingNotice());
        }
        for (Integer chapterNo : issues.administrativeHooks()) {
            notices.merge(chapterNo, "章末从既有场景中落下可感知的决定、关系余波或局面变化，不用日程待办作钩子。",
                    (earlier, later) -> earlier + "\n" + later);
        }
        return new PlannedSegment(segment.raw(), segment.plan(), oldGateFeedback, notices);
    }

    private static StringBuilder buildGateFeedback(GateIssues issues, Integer pacingBudgetYear) {
        StringBuilder feedback = new StringBuilder();
        if (issues.premiseIssue() != null) {
            feedback.append("\n").append(issues.premiseIssue())
                    .append("。按目录核对 causality.constraints 的来源，若无依据须改写依赖该结论的行动，不能仅删除引用。\n");
        }
        if (issues.ladderIssue() != null) {
            feedback.append(ChapterPlanChecks.suspenseFeedback(issues.ladderIssue()));
        }
        if (issues.mainLineIssue() != null) {
            feedback.append(ChapterPlanChecks.mainLineFeedback(issues.mainLineIssue()));
        }
        if (issues.timeOrderIssue() != null) {
            feedback.append(TimeAdvanceChecks.monotonicFeedback(issues.timeOrderIssue()));
        }
        if (issues.pacingIssue() != null) {
            feedback.append(ChapterPlanChecks.timeAdvancePacingFeedback(pacingBudgetYear));
        }
        if (issues.sceneReplayIssue() != null) {
            feedback.append(ChapterPlanChecks.sceneReplayFeedback(issues.sceneReplayIssue()));
        }
        if (issues.dialogueIssue() != null) {
            feedback.append(ChapterPlanChecks.dialogueCarriageFeedback(issues.dialogueIssue()));
        }
        if (issues.netGrowthIssue() != null) {
            feedback.append(ForeshadowLedgerPressurePolicy.netGrowthFeedback(issues.netGrowthIssue()));
        }
        if (issues.jumpSwallowIssue() != null) {
            feedback.append(ChapterPlanChecks.jumpSwallowFeedback(issues.jumpSwallowIssue()));
        }
        if (issues.continuityIssue() != null) {
            feedback.append(ContinuityRhythmPolicy.feedback(issues.continuityIssue()));
        }
        return feedback;
    }

    /**
     * 场景因果核验（可选）：默认 OFF 时直接返回本地结论，不新增任何模型调用。
     *
     * <p>OBSERVE 只把结论写进运行记录，不回灌写手——观察态诊断一旦变成写作指令，
     * 等于用未验证的判断改变剧情。ENFORCE 才把结论并入阻断项；其中"核验没跑成"
     * 单列 {@code CAUSALITY_UNVERIFIED} 前缀，供调用方区分"确认冲突"与"无法核验"。
     */
    private PlannedSegment withCausality(PlannedSegment segment, StoryVO storyVO,
                                         StageBlueprintEntity blueprint,
                                         List<StageBlueprintEntity> stageBlueprints,
                                         List<ChapterSummaryEntity> history,
                                         int start, int end, GenerationJob job,
                                         Map<String, String> record, Path storyDir, PlanPremises premises) {
        throwIfCancelled(job, "段计划完成", 1, MAX_ATTEMPTS);
        FactReferenceSource.expandShortCodes(segment.plan().getChapters(), history, start, storyRepository, storyDir);
        for (var item : segment.plan().getChapters()) {
            premises.bind(stageBlueprints, blueprint, history, item);
        }
        if (planCausalityReviewService == null
                || planCausalityReviewService.getMode()
                    == cn.novel.yonren.domain.novel.config.StoryProperties.CausalityProperties.Mode.OFF) {
            return segment;
        }
        try {
            var result = planCausalityReviewService.check(storyVO, segment.plan(), blueprint, history,
                    start, end, job, record, storyDir);
            if (!result.acceptable()) {
                throw new cn.novel.yonren.types.exception.AppException(
                        cn.novel.yonren.types.enums.ResponseCode.UN_ERROR.getCode(),
                        "计划因果核验未通过：" + String.join("；", result.blocking()));
            }
            if (!result.warnings().isEmpty()) {
                log.info("计划因果核验提示（{}）：{}", start + "-" + end, result.warnings());
            }
        } catch (cn.novel.yonren.types.exception.AppException e) {
            throw e;
        } catch (RuntimeException e) {
            cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier.rethrowControlSignal(e);
            throw new cn.novel.yonren.types.exception.AppException(
                    cn.novel.yonren.types.enums.ResponseCode.UN_ERROR.getCode(),
                    "计划因果核验异常：" + e.getMessage(), e);
        } catch (Exception e) {
            throw new cn.novel.yonren.types.exception.AppException(
                    cn.novel.yonren.types.enums.ResponseCode.UN_ERROR.getCode(),
                    "计划因果核验异常：" + e.getMessage(), e);
        }
        return segment;
    }

    /**
     * 单段调用 + 三级降级闭环：分支推演（若启用）→ 稳健/进取两版出方向建议 → 评审择优方向 →
     * 按方向生成正式计划；分支/按方向生成全败时静默回退单稿重试路径
     */
    private PlannedSegment invokeWithFallback(StoryVO storyVO, PromptContext ctx,
                                              String prompt, String label, int expectedChapterCount,
                                              Map<String, String> usedPromptMap, boolean branchExploration,
                                              GenerationJob job) {
        if (branchExploration && planBranchService.enabled()) {
            String branched = planBranchService.exploreAndPick(storyVO, ctx, prompt, label, usedPromptMap, job);
            if (branched != null) {
                String directionPrompt = prompt + "\n\n【已选规划方向】严格按此方向细化制定本段章节计划（保持原有 JSON schema 与输出格式不变）：\n"
                        + branched;
                PlannedSegment branchedPlan = tryPlan(storyVO, ctx, directionPrompt, "按方向生成",
                        expectedChapterCount, usedPromptMap, job);
                if (branchedPlan != null) {
                    return branchedPlan;
                }
            }
            log.warn("{}分支推演未产出可用计划，回退单稿规划", label);
        }
        PlannedSegment plan = tryPlan(storyVO, ctx, prompt, label, expectedChapterCount, usedPromptMap, job);
        if (plan != null) return plan;
        throw new AppException(ResponseCode.UN_ERROR.getCode(),
                label + "计划生成与解析彻底失败（含修复后重解与一次重试），本批终止。"
                        + "原始输出已记录于日志，可调整章节数量或重试");
    }

    private PlannedSegment tryPlan(StoryVO storyVO, PromptContext ctx, String prompt, String label,
                                   int expectedChapterCount, Map<String, String> usedPromptMap, GenerationJob job) {
        Integer lastActual = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            throwIfCancelled(job, label, attempt, MAX_ATTEMPTS);
            String callPrompt = lastActual == null ? prompt
                    : (lastActual < 0 ? prompt + jsonRepairCorrection(expectedChapterCount)
                    : prompt + countCorrection(lastActual, expectedChapterCount));
            String raw = llmInvokeService.invoke(storyVO, PromptScene.CHAPTER_PLAN, ctx, callPrompt, usedPromptMap);
            PlanAttempt parsed = parsePlanExpecting(raw, expectedChapterCount, label);
            if (parsed.plan() != null) {
                return new PlannedSegment(raw, parsed.plan(), null);
            }
            lastActual = parsed.actual();
            log.warn("{}计划第 {}/{} 次输出无法通过解析或章数校验{}", label, attempt, MAX_ATTEMPTS,
                    attempt < MAX_ATTEMPTS ? "，将重试" : "");
        }
        return null;
    }

    /**
     * 规划期协作取消/熔断检查：置位即抛异常，由作业层 catch 按 CANCELLED 收敛终态
     * （与 {@code CallChapterPlanLlmNode} / {@code planNextSegment} 同款语义）。
     *
     * 抛在重试轮次**头部**而非请求之后：已发出的一次请求无法撤回，但下一轮不再发。
     * 这不是"当前章做完再停"，规划期尚未产出任何章节，停下就是零损失。
     */
    private static void throwIfCancelled(GenerationJob job, String label, int attempt, int maxAttempts) {
        if (job == null) {
            return;
        }
        if (job.isCancelRequested()) {
            log.info("{}规划第 {}/{} 次调用前检测到取消请求，停止规划（已完成章节均已落盘，可 resume 续写）",
                    label, attempt, maxAttempts);
            String msg = "作业在规划期已请求取消，停止规划（已完成章节不受影响，可 resume 续写）";
            throw new AppException(ResponseCode.UN_ERROR.getCode(), msg,
                    new java.util.concurrent.CancellationException(msg));
        }
        if (job.isBudgetExceeded()) {
            log.info("{}规划第 {}/{} 次调用前检测到预算熔断，停止规划（已完成章节均已落盘，可 resume 续写）",
                    label, attempt, maxAttempts);
            throw new GenerationJob.BudgetExceededException();
        }
    }

    /**
     * 解析并按预期章数校验：JSON 可解析但 chapters 数量与预期不符时视为本轮失败（不进入既有
     * 修复分支，WARN 后留给下一轮重试）。模型常把"整段章号"（长区间心智）与"本批章数"
     * 混算，或被剧情中的'本批收束章'语义带偏提前截止，少章/多章是可自愈的高频故障，
     * 重试成本远低于整批终止。返回实际章数供下一轮注入纠错
     */
    private static PlanAttempt parsePlanExpecting(String raw, int expectedChapterCount, String scene) {
        ChapterPlanAggregate plan = ChapterPlanChecks.parseLenient(raw);
        if (plan == null) {
            return new PlanAttempt(null, -1);
        }
        int actual = plan.getChapters() == null ? 0 : plan.getChapters().size();
        if (actual != expectedChapterCount) {
            log.warn("{}计划输出可解析但章数不符（预期 {} 章，实际 {} 章），按本轮失败计入重试",
                    scene, expectedChapterCount, actual);
            return new PlanAttempt(null, actual);
        }
        return new PlanAttempt(plan, actual);
    }

    private static void prepareSegment(ChapterPlanAggregate plan, int expected, int startChapter) {
        ChapterPlanChecks.normalizeChapterNumbers(plan, startChapter - 1);
        ChapterPlanChecks.projectScenePlans(plan);
        ChapterPlanChecks.validateSegmentStructure(plan.getChapters(), expected, startChapter);
    }

    /** 章数不符重试时的纠错指令：按少章与多章区分要求 */
    private static String countCorrection(int lastActual, int expected) {
        String issue = lastActual < expected
                ? "你上一次输出的章节计划只有 " + lastActual + " 章，少了 " + (expected - lastActual) + " 章，"
                : "你上一次输出的章节计划有 " + lastActual + " 章，超出了 " + (lastActual - expected) + " 章，";
        return "\n\n【上轮数量纠错，必须遵守】" + issue
                + "本批必须规划完整 " + expected + " 章（chapterNo 连续递增），请严格按预期章数补齐或精简后重新输出完整 JSON，"
                + "严禁再次少章或多章——即使剧情已被编排为提前收束，也要规划满 " + expected + " 章。";
    }

    /** JSON 结构解析失败重试时的纠错指令 */
    private static String jsonRepairCorrection(int expected) {
        return "\n\n【上轮格式纠错，必须遵守】你上一次输出的章节计划未能解析为合法 JSON（可能被截断或混入非 JSON 文本），"
                + "请严格仅输出合法且闭合的完整 JSON 对象，包含完整 " + expected + " 章（chapterNo 连续递增）。";
    }

    /** 解析尝试结果：plan=null 时 actual 携带实际章数（-1=不可解析）供下一轮纠错 */
    private record PlanAttempt(ChapterPlanAggregate plan, int actual) {
    }

    /**
     * **上一段遗留的待收线索**：截止 {@code beforeChapter} 之前已埋、尚未回收的伏笔内容。
     *
     * 供跳月闸门使用，按埋设章倒序取最近 {@value #OPEN_THREADS_LOOKBACK} 项；
     * 不把已经出账的线或开始章之后的结果带进来。
     */
    static List<String> openThreadsOf(ForeshadowReplay.Projection projection) {
        return projection.lines().stream().filter(ForeshadowReplay.Line::open)
                .sorted(Comparator.comparingInt((ForeshadowReplay.Line line) -> line.planting().chapterNo())
                        .reversed())
                .map(line -> line.planting().content()).distinct().limit(OPEN_THREADS_LOOKBACK).toList();
    }

    /** 跳月闸门考察的待收线索条数上限：太多会让闸门永远过不了 */
    private static final int OPEN_THREADS_LOOKBACK = 5;

}
