package cn.novel.yonren.infrastructure.adapter.repository;

import java.time.format.DateTimeFormatter;

/**
 * 落盘布局常量：故事产物的目录结构与文件名契约。
 * 仓储私有细节，不下沉到共享层；包内可见，供仓储及后续导出/清理类工具复用
 */
class StorageKeys {

    static final String WORKSPACE_DIR = "docs/workspace/stories";
    static final String CHAPTER_DIR = "chapters";
    static final String RECORD = "generation-records";
    static final String MEMORY_DIR = "memory";
    static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd");

    static final String STORY_BIBLE_FILE = "story-bible.txt";
    static final String CHAPTER_PLAN_FILE = "chapter-plan.yml";
    static final String INPUT_FILE = "input.json";
    static final String OUTPUT_FILE_PREFIX = "output-";
    static final String OUTPUT_FILE_SUFFIX = ".json";
    static final String CHAPTER_FILE_PREFIX = "chapter-";
    static final String CHAPTER_FILE_SUFFIX = ".txt";
    static final String SUMMARIES_FILE = "summaries.json";
    /**
     * 章节提交恢复日志：正文、摘要与派生状态先写日志再落盘，中断后据此补完。
     * 位于故事根目录（不进 memory/），因为它是跨 chapters/ 与 memory/ 的事务凭据。
     */
    static final String CHAPTER_COMMIT_FILE = ".chapter-commit.json";
    /** 正式编辑待回流标记：正文已改，摘要与派生索引尚未跟上。 */
    static final String PENDING_CHAPTER_EDIT_FILE = "pending-chapter-edit.json";
    /** 各章接受记录（正文哈希、计划哈希与依据指纹），与正文版本一同校验。 */
    static final String CHAPTER_ACCEPTANCES_FILE = "chapter-acceptances.json";
    /** 编辑纪元：人工改动正式章节时推进，参与依据指纹，使旧稿不能跨编辑提交。 */
    static final String CHAPTER_WORK_EPOCH_FILE = "chapter-work-epoch";
    /**
     * 当前激活的书级维护版本（作者纠正与后续意图）。
     * 放在 memory/ 下与摘要同级：它是"这一稿写作依据"的一部分，须随检查点一起还原。
     */
    static final String AUTHORING_CONTEXT_FILE = "authoring-context.json";
    static final String CHARACTER_EXECUTION_FILE = "character-execution.json";
    static final String AUTHORING_COMMIT_FILE = ".authoring-commit.json";
    static final String CONSISTENCY_INDEX_FILE = "consistency-index.json";
    static final String QUALITY_DEBT_FILE = "quality-debts.json";
    static final String QUALITY_ISSUE_ACTIONS_FILE = "quality-issue-actions.json";
    static final String FORESHADOW_SETTLEMENT_FILE = "foreshadow-settlements.json";

    /**
     * 伏笔兑现排期表（P2b）：与结算台账同为**单开文件**，不动 summaries.json 的顶层数组格式。
     * ⚠️ 必须同时加入 {@code StoryRepository#collectSnapshotSources}——否则审批挂起/崩溃恢复后排期丢失。
     */
    static final String FORESHADOW_SCHEDULE_FILE = "foreshadow-schedule.json";
    static final String STYLE_STAT_FILE = "style-stats.json";
    static final String ROLLING_OUTLINE_FILE = "rolling-outline.json";
    static final String VOLUME_FILE = "volume-blueprint.json";
    static final String JOB_STATUS_FILE = "job-status.json";
    static final String CHECKPOINT_RESTORE_FILE = ".checkpoint-restore";
    static final String CHECKPOINT_DIR = "checkpoints";
    static final String CHECKPOINT_META_FILE = "meta.json";
    static final String CHECKPOINT_SNAPSHOT_DIR = "snapshot";
    static final String JOB_RUN_PREFIX = "run-job-";
    static final String AUDIT_SAMPLES_FILE = "audit-runtime-samples.jsonl";
    static final String CANDIDATE_SAMPLES_FILE = "candidate-samples.jsonl";

    /**
     * 写手训练样本（水龙头）：每章追加一行 {最终prompt, 最终采纳正文, 门禁结论}。
     * 供后训练自有写手模型用（SFT/DPO/GRPO 原料），见 WriterSampleService。
     */
    static final String WRITER_SAMPLES_FILE = "writer-samples.jsonl";

    /** 全书质量评分趋势（每 N 章追加一行 JSONL；rubric 版本号随行落盘，防止两把尺子的读数混成一条曲线） */
    static final String QUALITY_TREND_FILE = "quality-trend.jsonl";
    /** 机械校验事件流水（伏笔账本失配/种子补齐/降级解析等；单行 JSON、追加写） */
    static final String MECHANICAL_EVENTS_FILE = "mechanical-events.jsonl";
    static final String STYLE_FINGERPRINT_FILE = "style-fingerprints.json";
    /** 完结上限元数据（sticky cap）：首次确立后不可被后续请求抬高 */
    static final String STORY_META_FILE = "story-meta.json";

    private StorageKeys() {
    }

}
