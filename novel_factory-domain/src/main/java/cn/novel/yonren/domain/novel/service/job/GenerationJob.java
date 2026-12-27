package cn.novel.yonren.domain.novel.service.job;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import cn.novel.yonren.domain.novel.model.valobj.quality.BatchHealthReport;
import cn.novel.yonren.types.enums.JobStatus;
import org.apache.commons.lang3.StringUtils;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 一次异步生成作业的可变记录：registry / DynamicContext / worker 三方共享同一实例。
 * 状态迁移全部 synchronized，终态不可再迁移；cancelRequested 为协作取消的 volatile 信号，
 * 随状态一起序列化进 job-status.json（崩溃后人工排查 CANCELLING 卡住时可见信号是否送达）
 */
@Getter
@Setter
@NoArgsConstructor
public class GenerationJob {
    private volatile String completionState;
    private volatile String finaleNote;

    public static final class BudgetExceededException extends java.util.concurrent.CancellationException {
        public BudgetExceededException() {
            super("作业已触发预算硬上限");
        }
    }

    public void checkActive() {
        if (cancelRequested || Thread.currentThread().isInterrupted()) {
            throw new java.util.concurrent.CancellationException("生成请求已取消或中断");
        }
        if (budgetExceeded) {
            throw new BudgetExceededException();
        }
    }

    public static final String PLAN_ADJUSTMENT_REQUIRED = "PLAN_ADJUSTMENT_REQUIRED";
    public static final String FACT_CONFLICT_UNRESOLVED = "FACT_CONFLICT_UNRESOLVED";
    public static final String DELIVERY_REVIEW_FAILED = "DELIVERY_REVIEW_FAILED";
    public static final String DELIVERY_REVIEW_UNAVAILABLE = "DELIVERY_REVIEW_UNAVAILABLE";

    private String jobId;

    private volatile JobStatus status;

    /** 故事目录名（resume 时提交即知；首发由 worker 首章进度回填） */
    private volatile String storyDirName;

    /** 本批 run 目录名（run-job-<jobId>，树尾持久化时回填） */
    private String runDirName;

    /** 当前阶段（如 CHAPTER_GENERATION），观测用自由文本 */
    private String currentStage;

    private Integer currentChapter;

    private Integer totalChapters;

    /** epoch 毫秒，fastjson2 序列化形态稳定 */
    private Long startedAtMs;

    private Long finishedAtMs;

    private String errorMessage;

    private Map<String, Long> chapterDurations;

    /** 按「章号:硬冲突原因哈希」记录已消耗的 L2 单章重排次数，随 job-status.json 落盘防恢复后重复重排 */
    private Map<String, Integer> replanAttemptsByCause;

    public synchronized Map<String, Integer> snapshotReplanAttempts() {
        return replanAttemptsByCause == null || replanAttemptsByCause.isEmpty()
                ? new HashMap<>() : new HashMap<>(replanAttemptsByCause);
    }

    public synchronized void recordReplanAttempts(Map<String, Integer> attempts) {
        if (attempts == null || attempts.isEmpty()) {
            return;
        }
        if (replanAttemptsByCause == null) {
            replanAttemptsByCause = new HashMap<>();
        }
        replanAttemptsByCause.putAll(attempts);
    }

    /** 协作取消信号：worker 每章迭代开头检查，当前章完成后停 */
    private volatile boolean cancelRequested;

    /** 预算熔断信号：累计 token 达硬上限后由 LlmBudgetFuse 置位，worker 当前章完成即停（与协作取消同通道） */
    private volatile boolean budgetExceeded;

    /** 本作业累计 token 用量（网关逐调用累加，观测用，随 job-status.json 落盘） */
    private volatile long tokensUsed;
    /** 本次手动提交以来，已完成的前序自动批次总用量。 */
    private long priorBatchTokens;
    private volatile String autoContinueReason;

    public long getPlanTokensUsed() {
        return priorBatchTokens + Math.min(tokensUsed, Long.MAX_VALUE - priorBatchTokens);
    }
    @Getter(lombok.AccessLevel.NONE)
    @Setter(lombok.AccessLevel.NONE)
    private transient boolean budgetWarningLogged;

    synchronized long addTokens(long count) {
        if (count <= 0 || isTerminal()) {
            return getPlanTokensUsed();
        }
        tokensUsed += Math.min(count, Long.MAX_VALUE - tokensUsed);
        return getPlanTokensUsed();
    }

    synchronized boolean markBudgetWarning() {
        if (budgetWarningLogged) return false;
        budgetWarningLogged = true;
        return true;
    }

    @Getter(lombok.AccessLevel.NONE)
    @Setter(lombok.AccessLevel.NONE)
    private transient String lastSignificantDisabledThinkingRoute;
    @Getter(lombok.AccessLevel.NONE)
    @Setter(lombok.AccessLevel.NONE)
    private transient boolean disabledThinkingWarningLogged;

    /** 连续两次可比的显著推理才提示；不可用/失败的观察以 null 传入并断开连续性。 */
    public synchronized boolean observeDisabledThinking(String routeKey, Boolean enableThinking,
                                                        Long reasoningTokens, Long completionTokens) {
        if (disabledThinkingWarningLogged || isTerminal()) {
            return false;
        }
        if (routeKey == null || !Boolean.FALSE.equals(enableThinking)
                || reasoningTokens == null || completionTokens == null || reasoningTokens < 128
                || reasoningTokens > completionTokens || reasoningTokens < completionTokens - reasoningTokens) {
            lastSignificantDisabledThinkingRoute = null;
            return false;
        }
        if (routeKey.equals(lastSignificantDisabledThinkingRoute)) {
            lastSignificantDisabledThinkingRoute = null;
            disabledThinkingWarningLogged = true;
            return true;
        }
        lastSignificantDisabledThinkingRoute = routeKey;
        return false;
    }

    /**
     * 本作业内已「思考烧穿输出预算」的模型名黑名单（key = 场景 configKey + "|" + 模型名）。
     * 同一场景重复调用已烧穿模型可能继续产生空输出，应在本作业内避开该失败目标。
     * 网关降级换站前查询本表，命中即跳过该站；作业结束随实例一起被 GC，不跨作业持久化——
     * 下个作业仍给模型一次机会（供应商侧可能已修复/限流态已变）。
     * transient：不进 job-status.json——该文件是观测快照，崩溃恢复不回填执行态（黑名单同理）
     */
    private final transient Set<String> burnedModels = ConcurrentHashMap.newKeySet();

    /**
     * 最近一次批末体检报告（每批结束在 worker 覆盖，随作业状态轮询透出给前端）。
     * transient：不进 job-status.json——体检是批末快照而非进度，落盘会让崩溃恢复读到过期结论
     */
    private volatile transient BatchHealthReport lastHealthReport;

    /**
     * 批序号（1 起）。外部首发 = 1；自动续批时父作业 +1
     * 用途：run-plan.max-batches 的上限判定，以及让作业状态直接展示批次位置。
     */
    private volatile int batchRound = 1;

    public GenerationJob(String jobId) {
        this.jobId = jobId;
        this.status = JobStatus.CREATED;
        this.startedAtMs = System.currentTimeMillis();
        this.chapterDurations = new HashMap<>();
    }

    /** 仅 CREATED 可进入 RUNNING ; 终态（含排队期已取消）拒绝，防止排队期取消被覆盖 */
    public synchronized boolean markRunning() {
        if (status != JobStatus.CREATED) {
            return false;
        }
        status = JobStatus.RUNNING;
        return true;
    }

    public synchronized void updateProgress(String stage, int currentChapter, int totalChapters, String storyDirName) {
        this.currentStage = stage;
        this.currentChapter = currentChapter;
        this.totalChapters = totalChapters;
        if (storyDirName != null) {
            this.storyDirName = storyDirName;
        }
    }

    public synchronized void recordChapterDuration(int chapterNo, long durationMs) {
        // 键转字符串：保证 job-status.json 是合法 JSON（见字段注释）
        chapterDurations.put(String.valueOf(chapterNo), durationMs);
    }

    private boolean isTerminal() {
        return status != null && status.terminal();
    }

    /** 置位取消信号；终态返回 false（取消不再受理） */
    public synchronized boolean requestCancel() {
        if (isTerminal()) {
            return false;
        }
        cancelRequested = true;
        return true;
    }

    /** 置位预算熔断信号；终态或已熔断返回 false */
    public synchronized boolean requestBudgetExceeded() {
        if (isTerminal() || budgetExceeded) {
            return false;
        }
        budgetExceeded = true;
        return true;
    }

    /** 原子协作取消：排队中直接转 CANCELLED，运行中转 CANCELLING，终态拒绝并返回 false */
    public synchronized boolean cancelNow() {
        if (isTerminal()) {
            return false;
        }
        cancelRequested = true;
        if (status == JobStatus.CREATED) {
            finishedAtMs = System.currentTimeMillis();
            status = JobStatus.CANCELLED;
        } else if (status == JobStatus.RUNNING) {
            status = JobStatus.CANCELLING;
        }
        return true;
    }

    /** 仅 RUNNING 可进入 CANCELLING */
    public synchronized boolean markCancelling() {
        if (status != JobStatus.RUNNING) {
            return false;
        }
        status = JobStatus.CANCELLING;
        return true;
    }

    public synchronized void markCancelled() {
        if (isTerminal()) {
            return;
        }
        finishedAtMs = System.currentTimeMillis();
        status = JobStatus.CANCELLED;
    }

    public synchronized void markCompleted(String storyDirName) {
        if (isTerminal()) {
            return;
        }
        if (storyDirName != null) {
            this.storyDirName = storyDirName;
        }
        finishedAtMs = System.currentTimeMillis();
        if (PLAN_ADJUSTMENT_REQUIRED.equals(currentStage)) {
            status = JobStatus.PLAN_ADJUSTMENT_REQUIRED;
        } else if ("PENDING_FINALE_AUDIT".equals(completionState)) {
            status = JobStatus.PENDING_FINALE_AUDIT;
        } else if (budgetExceeded || "BUDGET_EXCEEDED".equals(currentStage)) {
            status = JobStatus.BUDGET_EXCEEDED;
        } else {
            status = JobStatus.COMPLETED;
        }
    }

    /** 记录章节循环暂停原因，作业终态由编排层在落盘后设置。 */
    public synchronized void requirePlanAdjustment(int chapterNo, int plannedTotal, String storyDirName, String reason) {
        updateProgress(PLAN_ADJUSTMENT_REQUIRED, chapterNo, plannedTotal, storyDirName);
        this.errorMessage = "第 " + chapterNo + " 章计划需调整：" + reason;
    }

    public synchronized void markFailed(String errorMessage) {
        if (isTerminal()) {
            return;
        }
        this.errorMessage = errorMessage;
        finishedAtMs = System.currentTimeMillis();
        status = JobStatus.FAILED;
    }

    public boolean isCancelRequested() {
        return cancelRequested;
    }

    public boolean isBudgetExceeded() {
        return budgetExceeded;
    }

    /** 记一次模型烧穿（网关在换站降级前调用）；sceneKey/model 任一为空不记 */
    public void recordBurnedModel(String sceneKey, String model) {
        if (StringUtils.isNotBlank(sceneKey) && StringUtils.isNotBlank(model)) {
            burnedModels.add(sceneKey + "|" + model);
        }
    }

    /** 该模型在该场景下本作业内是否已烧穿过（网关选站时查询） */
    public boolean isModelBurned(String sceneKey, String model) {
        return StringUtils.isNotBlank(sceneKey) && StringUtils.isNotBlank(model)
                && burnedModels.contains(sceneKey + "|" + model);
    }
}
