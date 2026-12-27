package cn.novel.yonren.domain.novel.service.job;

import cn.novel.yonren.api.dto.JobStatusResponseDTO;
import cn.novel.yonren.api.dto.StoryGenerateRequestDTO;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.aggregate.StoryGenerateResultAggregate;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory.DynamicContext;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.service.armory.StoryGenerateService;
import cn.novel.yonren.domain.novel.service.armory.plan.ChapterPlanChecks;
import cn.novel.yonren.domain.novel.model.valobj.quality.BatchHealthReport;
import cn.novel.yonren.domain.novel.service.armory.quality.BatchHealthService;
import cn.novel.yonren.types.enums.ResponseCode;
import cn.novel.yonren.types.exception.AppException;
import cn.novel.yonren.types.utils.SnowflakeIdWorker;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import cn.novel.yonren.types.enums.JobStatus;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 作业编排服务：异步提交 → 单线程 worker 执行 → 进度/取消/终态。
 * D9 个人用范围：只做触发/进度/取消/裁决，无列表/详情/导出；job-status.json 仅供崩溃后人工查看。
 * MDC trace-id 与 jobId 同源，生成期间全部日志与 LLM usage 记账按 job 归因
 */
@Service
@Slf4j
public class StoryJobService {

    /** workerId=2：storyId 已占用 workerId=1（PersistChapterPlanNode），双实例同 workerId 同毫秒会碰撞 */
    private static final SnowflakeIdWorker JOB_ID_WORKER = new SnowflakeIdWorker(2);

    private final StoryGenerateService storyGenerateService;
    private final JobRegistry jobRegistry;
    private final IStoryRepository storyRepository;
    private final ThreadPoolExecutor jobExecutor;
    private final RunPlanService runPlanService;
    private final BatchHealthService batchHealthService;
    private final StoryProperties storyProperties;

    public StoryJobService(StoryGenerateService storyGenerateService,
                           JobRegistry jobRegistry,
                           IStoryRepository storyRepository,
                           @Qualifier("jobExecutor") ThreadPoolExecutor jobExecutor,
                           RunPlanService runPlanService,
                           BatchHealthService batchHealthService,
                           StoryProperties storyProperties) {
        this.storyGenerateService = storyGenerateService;
        this.jobRegistry = jobRegistry;
        this.storyRepository = storyRepository;
        this.jobExecutor = jobExecutor;
        this.runPlanService = runPlanService;
        this.batchHealthService = batchHealthService;
        this.storyProperties = storyProperties;
    }

    /**
     * 异步提交：注册作业并投递到 jobExecutor 后立即返回。
     * 队列满（AbortPolicy 拒绝）时作业置 FAILED 并抛 AppException，由 trigger 层转 503
     */
    public GenerationJob submit(ArmoryCommandEntity command) {
        return submit(command, 1);
    }

    /**
     * 异步提交（指定批序号）。自动续批走这里：批序号决定 run-plan.max-batches 是否已达上限，
     * 也让作业状态能读出"这是第几批"，日志与归因不必再去数批次区间。
     */
    public GenerationJob submit(ArmoryCommandEntity command, int batchRound) {
        return submit(command, batchRound, 0L);
    }

    private GenerationJob submit(ArmoryCommandEntity command, int batchRound, long priorBatchTokens) {
        GenerationJob job = new GenerationJob("job-" + JOB_ID_WORKER.nextId());
        job.setBatchRound(Math.max(1, batchRound));
        job.setPriorBatchTokens(priorBatchTokens);
        // 续写作业提交即知故事目录，先落内存保证崩溃可见性最好
        if (StringUtils.isNotBlank(command.getResumeStoryDir())) {
            job.setStoryDirName(command.getResumeStoryDir());
        }
        if (!jobRegistry.tryRegister(job)) {
            throw new AppException(ResponseCode.ACTIVE_JOB_CONFLICT.getCode(),
                    "该故事或资料索引有运行中的作业／维护操作，请稍后再提交");
        }
        try {
            jobExecutor.execute(() -> runJob(command, job));
        } catch (RejectedExecutionException e) {
            job.markFailed("作业队列已满，请稍后重试");
            log.warn("作业 {} 投递被拒：队列已满", job.getJobId());
            throw new AppException(ResponseCode.JOB_QUEUE_FULL.getCode(), "作业队列已满，请稍后重试");
        }
        return job;
    }

    public GenerationJob get(String jobId) {
        return jobRegistry.get(jobId);
    }

    /** 协作取消：CREATED 直接置 CANCELLED；RUNNING 置 CANCELLING（当前章完成后停）；终态幂等。未知返回 null */
    public GenerationJob cancel(String jobId) {
        GenerationJob job = jobRegistry.cancel(jobId);
        if (job != null && job.getStatus() == JobStatus.CANCELLING) {
            // 故事目录已知（续写/首章后）时立即把取消受理态写盘；未知则等 worker 终态落盘
            persistJobStatusIfPossible(null, job);
        }
        return job;
    }


    /**
     * worker 线程执行体（jobExecutor 单线程串行，符合 质量 > token > 速度 的优先级）
     */
    private void runJob(ArmoryCommandEntity command, GenerationJob job) {
        MDC.put("trace-id", job.getJobId());
        DynamicContext dynamicContext = storyGenerateService.newDynamicContext(job);
        boolean persistedInFinish = false;
        try {
            // 排队期已取消：registry 已置 CANCELLED（markRunning 对终态拒绝）或取消信号已置位——
            // 跳过整棵规则树，不烧 token
            if (!job.markRunning() || job.isCancelRequested()) {
                job.markCancelled();
                return;
            }
            persistJobStatusIfPossible(command, job);
            StoryGenerateResultAggregate result = storyGenerateService.generate(command, job, dynamicContext);
            persistedInFinish = finishJob(command, job, result, dynamicContext);
        } catch (Throwable e) {
            boolean hasBudgetSignal = ExceptionUtils.indexOfType(
                    e, GenerationJob.BudgetExceededException.class) >= 0;
            boolean hasCancelSignal = !hasBudgetSignal && (ExceptionUtils.indexOfType(
                    e, java.util.concurrent.CancellationException.class) >= 0
                    || ExceptionUtils.indexOfType(e, InterruptedException.class) >= 0);
            if (hasCancelSignal) {
                job.markCancelled();
                job.setCurrentStage("CANCELLED_DURING_RUN");
                log.info("作业 {} 在取消请求后终止：{}", job.getJobId(), extractMessage(e));
            } else if (hasBudgetSignal) {
                String storyDirName = dynamicContext.getStoryDir() == null
                        ? null : dynamicContext.getStoryDir().getFileName().toString();
                job.setCurrentStage("BUDGET_EXCEEDED");
                job.markCompleted(storyDirName);
                log.warn("作业 {} 因触发预算硬上限停止（已完成章节已落盘）：累计 token {}",
                        job.getJobId(), job.getPlanTokensUsed());
            } else {
                job.markFailed(extractMessage(e));
                log.error("作业 {} 执行失败：{}", job.getJobId(), job.getErrorMessage(), e);
            }
        } finally {
            // 终态落盘（fail-soft）+ 线程复用前清理 MDC
            if (!persistedInFinish) {
                persistJobStatusIfPossible(command, job);
            }
            MDC.remove("trace-id");
        }
    }

    /**
     * 正常路径收尾（终态 + 自动续批）。
     * 自动续批只在"正常完成"分支尝试：失败/取消/熔断都不续——失败续批只会把同一个错误再犯一遍，且更贵
     */
    private boolean finishJob(ArmoryCommandEntity command, GenerationJob job, StoryGenerateResultAggregate result, DynamicContext context) {
        if (GenerationJob.PLAN_ADJUSTMENT_REQUIRED.equals(job.getCurrentStage())) {
            job.markCompleted(result == null ? null : result.getStoryDirName());
            log.warn("作业 {} 等待调整计划：{}", job.getJobId(), job.getErrorMessage());
            return false;
        } else if (job.isCancelRequested()) {
            job.markCancelled();
            return false;
        } else if (job.isBudgetExceeded()) {
            // 预算停止保留已落盘章，允许另开作业继续。
            job.setCurrentStage("BUDGET_EXCEEDED");
            job.markCompleted(result == null ? null : result.getStoryDirName());
            log.warn("作业 {} 因预算熔断停止：累计 token {}，已完成章节均已落盘，可携带 resumeStoryDir 续写补齐",
                    job.getJobId(), job.getPlanTokensUsed());
            return false;
        } else {
            ArmoryCommandEntity next = job.getCompletionState() == null
                    ? prepareNextBatch(command, job, result, context) : null;
            job.markCompleted(result == null ? null : result.getStoryDirName());
            persistJobStatusIfPossible(command, job);
            if (next != null && !job.isCancelRequested() && job.getStatus() == cn.novel.yonren.types.enums.JobStatus.COMPLETED) {
                try {
                    GenerationJob child = submit(next, job.getBatchRound() + 1, job.getPlanTokensUsed());
                    log.info("作业 {} 已提交子作业 {}（第 {} 批）", job.getJobId(), child.getJobId(), child.getBatchRound());
                } catch (Exception e) {
                    job.setAutoContinueReason("投递下一批失败，已停止自动续批。");
                    log.warn("作业 {} 自动续批投递失败", job.getJobId(), e);
                }
            }
            return true;
        }
    }

    /**
     * 自动续批：本批正常完成后，若 RunPlan 判定该继续（未达标 / 未超批数上限 / 批末体检未达停线），
     * 克隆命令再投一个子作业接着写。
     *
     * 放在终态之后：当前作业的 COMPLETED 已经落定，续批只是"再开一个作业"，
     * 与当前作业的成败解耦——续批失败不会把一批成功的成果标成失败。
     *
     * fail-soft：读盘/体检/投递的任何异常都只告警。续批是增强件，
     * 绝不能反噬已完成批次的终态（与预算熔断、检查点落盘同一原则）。
     */
    private ArmoryCommandEntity prepareNextBatch(ArmoryCommandEntity command, GenerationJob job,
                                           StoryGenerateResultAggregate result, DynamicContext context) {
        if (runPlanService == null || !runPlanService.enabled()) {
            return null;
        }
        try {
            if (result != null && StringUtils.isNotBlank(result.getPendingChapterReason())) {
                return stopContinuation(job, result.getPendingChapterReason());
            }
            String storyDirName = result == null ? null : result.getStoryDirName();
            if (StringUtils.isBlank(storyDirName)) {
                storyDirName = job.getStoryDirName();
            }
            if (StringUtils.isBlank(storyDirName)) {
                return stopContinuation(job, "故事目录未知，无法定位进度");
            }
            Path dir = storyRepository.resolveStoryDirectory(storyDirName);
            List<Integer> numbers = storyRepository.readChapterNumbers(dir);
            int chaptersDone = numbers == null ? 0 : numbers.size();
            int offset = context.getChapterOffset();
            if (chaptersDone <= offset) {
                return stopContinuation(job, "未新增正式章节，停止自动续批");
            }
            if (context.getMaxChapterCount() != null && chaptersDone >= context.getMaxChapterCount()) {
                return stopContinuation(job, "已达本书上限 " + context.getMaxChapterCount() + " 章");
            }
            var budget = storyProperties == null ? null : storyProperties.getBudget();
            if (budget != null && budget.getHardTotalTokens() != null
                    && job.getPlanTokensUsed() >= budget.getHardTotalTokens()) {
                return stopContinuation(job, "自动续批累计用量已达上限，停止投递");
            }
            var meta = storyRepository.readStoryMeta(dir);
            boolean miniArc = meta != null && cn.novel.yonren.domain.novel.model.valobj.work.PlanningMode.isMiniArc(meta.planningMode());
            var history = storyRepository.readChapterSummaries(dir);
            // 优先使用生成端实际展示和落盘的同一份报告，保留候选统计和质量趋势。
            BatchHealthReport health = job.getLastHealthReport();
            if (health == null) {
                health = assessHealth(dir, history, miniArc, offset, chaptersDone);
                job.setLastHealthReport(health);
            }
            String completion = miniArc ? ChapterSummaryEntity.completionOf(history)
                    : cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity.completionOf(storyRepository.readStageBlueprints(dir));
            RunPlanService.Decision decision = completion == null
                    ? runPlanService.decide(chaptersDone, job.getBatchRound(), health)
                    : runPlanService.decide(chaptersDone, job.getBatchRound(), health, completion);
            if (!decision.continueNext()) {
                return stopContinuation(job, decision.reason());
            }
            ArmoryCommandEntity next = runPlanService.nextBatchCommand(command, storyDirName, chaptersDone);
            if (next == null) {
                return stopContinuation(job, "无法构造下一批命令");
            }
            job.setAutoContinueReason(decision.reason());
            return next;
        } catch (Exception e) {
            log.warn("作业 {} 自动续批异常，已跳过（fail-soft，不影响本批已完成的结果）", job.getJobId(), e);
            return stopContinuation(job, "无法确认续批条件，已停止自动续批");
        }
    }

    private ArmoryCommandEntity stopContinuation(GenerationJob job, String reason) {
        job.setAutoContinueReason(reason);
        log.info("作业 {} 停止自动续批：{}", job.getJobId(), reason);
        return null;
    }

    private BatchHealthReport assessHealth(Path storyDir, List<ChapterSummaryEntity> summaries, boolean miniArc,
                                           int offset, int batchEnd) {
        try {
            var window = BatchHealthService.batchWindow(offset, batchEnd, summaries, storyRepository.readQualityDebts(storyDir));
            if (miniArc) {
                String goal = cn.novel.yonren.domain.novel.service.armory.authoring.StoryAuthoringContext
                        .chapterGoal(storyRepository, storyDir);
                return batchHealthService.assessMiniArc(window.chapters(), window.debts(), null, goal, List.of());
            }
            var settlements = storyRepository.readForeshadowSettlements(storyDir);
            cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowReplay.restoreClosures(summaries,
                    storyRepository.readForeshadowSchedule(storyDir), settlements);
            return batchHealthService.assessWindow(window.chapters(), window.debts(), storyRepository.readStageBlueprints(storyDir),
                    null, settlements, summaries);
        } catch (Exception e) {
            log.warn("作业批末体检读取失败，跳过健康判停：{}", storyDir, e);
            return null;
        }
    }

    /**
     * 状态快照落盘：观测性文件，任何失败仅告警，绝不反噬生成流程。
     * 首发作业首章前故事目录未知（为空）时跳过
     */
    private void persistJobStatusIfPossible(ArmoryCommandEntity command, GenerationJob job) {
        Path storyDir = null;
        try {
            if (command != null && StringUtils.isNotBlank(command.getResumeStoryDir())) {
                storyDir = storyRepository.resolveStoryDirectory(command.getResumeStoryDir());
            } else if (StringUtils.isNotBlank(job.getStoryDirName())) {
                storyDir = storyRepository.resolveStoryDirectory(job.getStoryDirName());
            }
        } catch (Exception e) {
            log.warn("作业 {} 故事目录解析失败，跳过状态落盘", job.getJobId(), e);
            return;
        }
        if (storyDir == null) {
            return;
        }
        try {
            storyRepository.writeJobStatus(storyDir, job);
        } catch (Exception e) {
            log.warn("作业 {} 状态落盘失败，忽略", job.getJobId(), e);
        }
    }

    private String extractMessage(Throwable e) {
        String msg = e instanceof AppException ? ((AppException) e).getInfo() : null;
        if (StringUtils.isBlank(msg)) {
            msg = e.getMessage();
        }
        if (StringUtils.isBlank(msg)) {
            msg = e.getClass().getName();
        }
        return msg.length() > 1000 ? msg.substring(0, 1000) : msg;
    }

    // ------------------------------------------------DTO 门面（trigger 层专用入口）

    /**
     * DTO 门面：trigger 层不触碰实体/聚合，
     * 装配（StoryCommandAssembler）与状态 DTO 化都在本服务内完成。
     * 既有实体签名方法保留——自动续批等 domain 内部路径仍走实体。
     */

    public JobStatusResponseDTO submitDto(StoryGenerateRequestDTO request) {
        GenerationJob job = submit(cn.novel.yonren.domain.novel.service.armory.StoryCommandAssembler
                .toCommand(request, storyProperties));
        return toJobStatusDTO(job);
    }

    /** 作业状态查询；作业不存在返回 null（由 trigger 层映射 404） */
    public JobStatusResponseDTO statusDto(String jobId) {
        GenerationJob job = get(jobId);
        return job == null ? null : toJobStatusDTO(job);
    }

    /** 协作取消；未知作业返回 null（由 trigger 层映射 404） */
    public JobStatusResponseDTO cancelDto(String jobId) {
        GenerationJob job = cancel(jobId);
        return job == null ? null : toJobStatusDTO(job);
    }

    /** 作业状态 → DTO 拆装（持作业锁拍摄不可变快照，防轮询序列化并发修改与撕裂读） */
    private JobStatusResponseDTO toJobStatusDTO(GenerationJob job) {
        JobStatusResponseDTO dto = new JobStatusResponseDTO();
        synchronized (job) {
            dto.setJobId(job.getJobId());
            dto.setStatus(job.getStatus() == null ? null : job.getStatus().name());
            dto.setStoryDirName(job.getStoryDirName());
            dto.setRunDirName(job.getRunDirName());
            dto.setCurrentStage(job.getCurrentStage());
            dto.setCurrentChapter(job.getCurrentChapter());
            dto.setTotalChapters(job.getTotalChapters());
            dto.setStartedAtMs(job.getStartedAtMs());
            dto.setFinishedAtMs(job.getFinishedAtMs());
            dto.setErrorMessage(job.getErrorMessage());
            dto.setChapterDurations(job.getChapterDurations() == null
                    ? java.util.Map.of() : new java.util.LinkedHashMap<>(job.getChapterDurations()));
            dto.setHealthReport(job.getLastHealthReport());
            dto.setBudgetExceeded(job.isBudgetExceeded());
            dto.setTokensUsed(job.getTokensUsed());
            dto.setPlanTokensUsed(job.getPlanTokensUsed());
            dto.setCompletionState(job.getCompletionState());
            dto.setFinaleNote(job.getFinaleNote());
        }
        return dto;
    }
}
