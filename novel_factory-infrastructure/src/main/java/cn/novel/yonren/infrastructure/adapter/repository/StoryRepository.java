package cn.novel.yonren.infrastructure.adapter.repository;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.aggregate.ChapterPlanAggregate;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ConsistencyIndexEntity;
import cn.novel.yonren.domain.novel.model.entity.CheckpointEntity;
import cn.novel.yonren.types.enums.CheckpointType;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity;
import cn.novel.yonren.domain.novel.model.entity.StyleStatEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.QualityDebtEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.quality.GateResult;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterAcceptance;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterCommitState;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.job.GenerationJob;
import cn.novel.yonren.types.enums.ResponseCode;
import cn.novel.yonren.types.exception.AppException;
import cn.novel.yonren.types.utils.StoryBibleParser;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Repository;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Stream;


/**
 * 故事持久化仓储实现。
 * 落盘约定：所有写操作先写同目录临时文件再原子替换（崩溃不会留下半截文件）；
 * 同一故事目录的写操作由每故事锁串行化；记忆类 JSON 读取损坏时硬失败
 */
@Repository
@Slf4j
public class StoryRepository implements IStoryRepository {

    // 故事目录名契约：yyyyMMdd-story-XXXX（createStoryDirectory 生成、续写请求回传）
    private static final Pattern STORY_DIR_PATTERN = Pattern.compile("\\d{8}-story-\\d{4}");
    /** 检查点目录名：cp-<epochMillis>-<versionNo>（版本号 %04d，超过 9999 会自然变长） */
    private static final Pattern CHECKPOINT_ID_PATTERN = Pattern.compile("cp-\\d{1,20}-\\d{1,8}");
    private static final Pattern CHAPTER_HEADER_PATTERN = Pattern.compile("^第(\\d+)章\\s?(.*)$");

    /** 序号竞争重试上限：连续被抢占 50 次视为异常（单机单用户场景几乎不可能触发） */
    private static final int MAX_SEQUENCE_ATTEMPTS = 50;
    /** run 记录目录保留上限（环形回收；每个 job 一个目录、含全量 prompt 与逐章原始返回） */
    private static final int RUN_RETENTION = 20;

    /** 每故事写锁：并发批次写同一故事目录时串行化落盘，配合原子替换保证文件永远是完整快照 */
    private final ConcurrentHashMap<String, ReentrantLock> storyLocks = STORY_LOCKS;

    /** 检查点环形保留上限：仅保留最近 N 个，更旧的自动回收 */
    private static final int CHECKPOINT_RETENTION = 8;

    @Override
    public Path createStoryDirectory() throws IOException {
        return createStoryDirectory(Paths.get(StorageKeys.WORKSPACE_DIR));
    }

    /**
     * 包级可见供单测注入临时 workspace。序号分配用 CREATE_NEW 语义（Files.createDirectory）：
     * 并发下仅一方创建成功，失败方重扫重试，杜绝两个批次共用同一故事目录
     */
    static Path createStoryDirectory(Path workspace) throws IOException {
        String date = LocalDate.now().format(StorageKeys.DATE_FORMATTER);
        Files.createDirectories(workspace);

        for (int attempt = 0; ; attempt++) {
            Path storyDir = workspace.resolve(String.format("%s-story-%04d", date, nextSequence(workspace, date)));
            try {
                Files.createDirectory(storyDir);
            } catch (FileAlreadyExistsException e) {
                if (attempt >= MAX_SEQUENCE_ATTEMPTS) {
                    throw new IOException("创建故事目录失败：序号连续被并发抢占 " + MAX_SEQUENCE_ATTEMPTS + " 次", e);
                }
                continue;
            }
            Files.createDirectories(storyDir.resolve(StorageKeys.CHAPTER_DIR));
            Files.createDirectories(storyDir.resolve(StorageKeys.RECORD));
            return storyDir;
        }
    }

    private static int nextSequence(Path workspace, String date) throws IOException {
        String prefix = date + "-story-";
        int maxSeq;
        try (Stream<Path> stream = Files.list(workspace)) {
            maxSeq = stream.filter(Files::isDirectory)
                    .map(path -> path.getFileName().toString())
                    .filter(name -> name.startsWith(prefix))
                    .mapToInt(name -> {
                        try {
                            return Integer.parseInt(name.substring(prefix.length()));
                        } catch (NumberFormatException e) {
                            return 0;
                        }
                    })
                    .max()
                    .orElse(0);
        }
        return maxSeq + 1;
    }

    @Override
    public void writeStoryBible(Path storyDir, ArmoryCommandEntity command) throws IOException {
        Path file = storyDir.resolve(StorageKeys.STORY_BIBLE_FILE);
        withStoryLock(storyDir, () -> {
            if (Files.exists(file)) {
                log.info("story-bible.txt 已存在，续写不覆盖基础信息");
                return;
            }
            writeStringAtomic(file, buildBibleContent(command));
        });
    }

    @Override
    public String readStoryBible(Path storyDir) throws IOException {
        Path file = storyDir.resolve(StorageKeys.STORY_BIBLE_FILE);
        return Files.exists(file) ? Files.readString(file) : "";
    }

    private String buildBibleContent(ArmoryCommandEntity command) {
        StringBuilder sb = new StringBuilder();
        StoryContextEntity ctx = command.getStoryContextEntity();
        if (ctx != null) {
            appendBibleLine(sb, StoryBibleParser.LABEL_NOVEL_TITLE, ctx.getNovel_title());
            appendBibleLine(sb, StoryBibleParser.LABEL_THEME, ctx.getTheme());
            appendBibleLine(sb, StoryBibleParser.LABEL_STYLE, ctx.getStyle());
            appendBibleLine(sb, StoryBibleParser.LABEL_WORLD_SETTING, ctx.getWorldSetting());
            appendBibleLine(sb, StoryBibleParser.LABEL_PERSPECTIVE, ctx.getPerspective());
            appendBibleLine(sb, StoryBibleParser.LABEL_TARGET_AUDIENCE, ctx.getTargetAudience());
            appendBibleLine(sb, StoryBibleParser.LABEL_TONE, ctx.getTone());
            appendBibleLine(sb, StoryBibleParser.LABEL_PROTAGONIST, ctx.getProtagonist());
            // 人物档案紧跟主人公：两者同属"跨章不变的设定"。值为空时 appendBibleLine 跳过，
            // 老故事（无该字段）的 bible 格式不变
            appendBibleLine(sb, StoryBibleParser.LABEL_CHARACTERS, ctx.getCharacterProfiles());
            appendBibleLine(sb, StoryBibleParser.LABEL_OUTLINE, ctx.getOutline());
            appendBibleLine(sb, StoryBibleParser.LABEL_CHAPTER_COUNT, ctx.getChapterCount());
            appendBibleLine(sb, StoryBibleParser.LABEL_CHAPTER_GOAL, ctx.getChapterGoal());
            if (ctx.getWorldId() != null && !ctx.getWorldId().isBlank()) {
                appendBibleLine(sb, StoryBibleParser.LABEL_WORLD_ID, ctx.getWorldId());
            }
        }

        StoryVO storyVO = command.getStoryVO();
        if (storyVO != null && storyVO.getDefaults() != null) {
            StoryVO.Defaults defaults = storyVO.getDefaults();
            appendBibleLine(sb, StoryBibleParser.LABEL_LANGUAGE, defaults.getLanguage());
            appendBibleLine(sb, StoryBibleParser.LABEL_TOTAL_COUNT, defaults.getTotalCount());
        }
        if (storyVO != null && storyVO.getFeatures() != null
                && storyVO.getFeatures().getHasCheatMechanism() != null) {
            StoryVO.StoryFeatures features = storyVO.getFeatures();
            appendBibleLine(sb, StoryBibleParser.LABEL_HAS_CHEAT,
                    Boolean.TRUE.equals(features.getHasCheatMechanism()));
            if (features.getCheatMechanismName() != null && !features.getCheatMechanismName().isBlank()) {
                appendBibleLine(sb, StoryBibleParser.LABEL_CHEAT_NAME, features.getCheatMechanismName());
            }
            appendBibleLine(sb, StoryBibleParser.LABEL_CHEAT_INTERVAL,
                    features.getCheatUsageInterval() == null ? 3 : features.getCheatUsageInterval());
        }
        return sb.toString();
    }

    /**
     * 写一行「标签: 值」。标签统一取自 {@link StoryBibleParser} 的常量——写入与读取共用一份，
     * 避免"改了写入、忘了读取"造成的静默失配（值读不出来不会报错，只会在续写时表现为设定莫名丢失）
     */
    private static void appendBibleLine(StringBuilder sb, String label, Object value) {
        sb.append(label).append(": ").append(value).append(System.lineSeparator());
    }

    @Override
    public Path createRunDirectory(Path storyDir) throws IOException {
        return createRunDirectory(storyDir, null);
    }

    @Override
    public Path createRunDirectory(Path storyDir, String jobId) throws IOException {
        Path recordRoot = storyDir.resolve(StorageKeys.RECORD);
        Files.createDirectories(recordRoot);
        // 环形回收：每个 job 一个 run 目录、内含完整 input.json（全量 prompt）
        // 与逐章原始返回，若不清理会随续写线性累积，且 readChapterPlanItem 每次都要全扫这些目录。
        // 挂在创建点触发，无需额外调度。
        pruneRunDirectories(recordRoot);
        if (jobId != null && !jobId.isEmpty()) {
            // runId 与 jobId 同源：冲突即异常不重试（jobId 全局唯一，冲突说明状态已异常）
            return Files.createDirectory(recordRoot.resolve(StorageKeys.JOB_RUN_PREFIX + jobId));
        }
        for (int attempt = 0; ; attempt++) {
            Path runDir = recordRoot.resolve(String.format("run-%04d", nextRunNumber(recordRoot)));
            try {
                Files.createDirectory(runDir);
                return runDir;
            } catch (FileAlreadyExistsException e) {
                if (attempt >= MAX_SEQUENCE_ATTEMPTS) {
                    throw new IOException("创建 run 目录失败：序号连续被并发抢占 " + MAX_SEQUENCE_ATTEMPTS + " 次", e);
                }
            }
        }
    }

    @Override
    public void ensureGenerationCheckpoint(Path storyDir, Path runDir, ArmoryCommandEntity command,
                                           IStoryRepository.StoryMeta meta) throws IOException {
        if (storyDir == null || runDir == null || command == null) {
            throw new IllegalArgumentException("严格生成检查点缺少故事目录、run 或请求");
        }
        withStoryLock(storyDir, () -> {
            Path checkedRun = requireGenerationRun(storyDir, runDir);
            Path bible = storyDir.resolve(StorageKeys.STORY_BIBLE_FILE);
            Path metaFile = storyDir.resolve(StorageKeys.STORY_META_FILE);
            // 在任何写入前检查既有文件与临时文件，拒绝重定向；不碰作者维护工作副本/执行引用。
            assertCheckpointAtomicFile(bible);
            assertCheckpointAtomicFile(metaFile);
            assertCheckpointAtomicFile(checkedRun.resolve(StorageKeys.CHAPTER_PLAN_FILE));
            writeStoryBible(storyDir, command);
            writeStoryMeta(storyDir, meta);
            // 存在但为空/损坏不能冒充恢复检查点，也不能用本批请求覆盖修复作者的原文件。
            if (readStoryBible(storyDir).isBlank()) {
                throw new IOException("严格生成检查点的 story-bible.txt 为空：" + bible.toAbsolutePath());
            }
            if (readStoryMeta(storyDir) == null && meta != null) {
                throw new IOException("严格生成检查点缺少 story-meta.json：" + metaFile.toAbsolutePath());
            }
        });
    }

    @Override
    public Path saveUncommittedChapter(Path storyDir, Path runDir, ChapterManuscript manuscript,
                                      ChapterPlanItemEntity plan, GateResult gateResult, String reason) throws IOException {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("未提交草稿必须保留拒绝原因");
        }
        return writeDeliveryRecord(storyDir, runDir, manuscript, plan, gateResult, reason,
                "uncommitted", "UNCOMMITTED_CHAPTER_V1");
    }

    @Override
    public void recordDeliveryReview(Path storyDir, Path runDir, ChapterManuscript manuscript,
                                     ChapterPlanItemEntity plan, GateResult gateResult) throws IOException {
        writeDeliveryRecord(storyDir, runDir, manuscript, plan, gateResult, null,
                "delivery-reviews", "DELIVERY_REVIEW_V1");
    }

    /** 两类旁路记录共用原子写，但目录与 schema 分离，均不创建/重放章节提交日志。 */
    private Path writeDeliveryRecord(Path storyDir, Path runDir, ChapterManuscript manuscript,
                                     ChapterPlanItemEntity plan, GateResult gateResult, String reason,
                                     String directory, String schema) throws IOException {
        if (storyDir == null || runDir == null || manuscript == null || plan == null || gateResult == null
                || manuscript.chapterNo() <= 0 || !Objects.equals(plan.getChapterNo(), manuscript.chapterNo())) {
            throw new IllegalArgumentException("交付记录缺少目录、稿件、同章计划或门禁结果");
        }
        final Path[] saved = new Path[1];
        withStoryLock(storyDir, () -> {
            Path checkedRun = requireGenerationRun(storyDir, runDir);
            Path records = checkedRun.resolve(directory);
            if (Files.notExists(records, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(records);
            }
            assertCheckpointPath(records, true, true);
            Path file = uniqueDeliveryFile(records, manuscript);
            Map<String, Object> record = new LinkedHashMap<>();
            record.put("schema", schema);
            record.put("committed", false);
            record.put("diagnosticOnly", true);
            record.put("createdAtMs", System.currentTimeMillis());
            record.put("chapterNo", manuscript.chapterNo());
            record.put("manuscriptHash", manuscript.hash());
            record.put("manuscript", manuscript);
            // 完整对象序列化，不能复用逐字段手写的计划 YAML（会丢失 scenes/causality 等字段）。
            record.put("plan", plan);
            record.put("deliveryReview", gateResult.deliveryReview());
            record.put("gateResult", gateResult);
            record.put("reason", reason);
            writeStringAtomic(file, JSON.toJSONString(record));
            saved[0] = file;
        });
        return saved[0];
    }

    /** 稿件 hash 便于定位；唯一后缀保留同稿多次失败的不同诊断，绝不覆盖历史记录。 */
    private static Path uniqueDeliveryFile(Path directory, ChapterManuscript manuscript) throws IOException {
        String prefix = String.format("chapter-%04d-%s-", manuscript.chapterNo(), manuscript.hash());
        for (int attempt = 0; attempt < MAX_SEQUENCE_ATTEMPTS; attempt++) {
            Path file = directory.resolve(prefix + UUID.randomUUID() + ".json");
            Path temporary = file.resolveSibling("." + file.getFileName() + ".tmp");
            if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)
                    && Files.notExists(temporary, LinkOption.NOFOLLOW_LINKS)) {
                return file;
            }
        }
        throw new IOException("交付记录无法分配独立文件：" + directory);
    }

    /** 调用方已解析故事目录；这里再约束既有 run 为本故事 generation-records 的直接子目录。 */
    private static Path requireGenerationRun(Path storyDir, Path runDir) throws IOException {
        Path story = storyDir.toAbsolutePath().normalize();
        Path records = story.resolve(StorageKeys.RECORD);
        Path run = runDir.toAbsolutePath().normalize();
        if (story.getFileName() == null || !STORY_DIR_PATTERN.matcher(story.getFileName().toString()).matches()
                || !Objects.equals(run.getParent(), records) || run.getFileName() == null
                || !run.getFileName().toString().matches("run-(?:\\d{4,}|job-[A-Za-z0-9][A-Za-z0-9_-]*)")) {
            throw new IOException("交付记录路径必须是既有故事下的独立 run，禁止越界：" + run);
        }
        assertCheckpointPath(story, true, true);
        assertCheckpointPath(records, true, true);
        assertCheckpointPath(run, true, true);
        return run;
    }

    private static void assertCheckpointAtomicFile(Path file) throws IOException {
        assertCheckpointPath(file, false, false);
        assertCheckpointPath(file.resolveSibling("." + file.getFileName() + ".tmp"), false, false);
    }

    /** 与相邻维护仓储同口径：拒绝符号链接、junction、重定向与非普通文件，不替换已有目录。 */
    private static void assertCheckpointPath(Path path, boolean directory, boolean required) throws IOException {
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (required) throw new IOException("交付检查点目录不存在：" + path);
            return;
        }
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attributes.isSymbolicLink() || attributes.isOther()
                || (directory ? !attributes.isDirectory() : !attributes.isRegularFile())
                || !path.toRealPath().equals(path.toAbsolutePath().normalize())) {
            throw new IOException("交付检查点不允许符号链接、重定向或非普通路径：" + path);
        }
    }

    /**
     * 回收超出保留上限的 run 目录（按最后修改时间保留最新 {@value #RUN_RETENTION} 个）。
     *
     * 与检查点清理同款环形回收：保留量足以回看近期批次即可，
     * 失败仅告警——观测产物清理不该反噬生成主流程。
     */
    private void pruneRunDirectories(Path recordRoot) {
        try (Stream<Path> stream = Files.list(recordRoot)) {
            List<Path> dirs = stream.filter(Files::isDirectory).toList();
            if (dirs.size() <= RUN_RETENTION) {
                return;
            }
            List<Path> byTime = new ArrayList<>(dirs);
            byTime.sort(Comparator.comparingLong(p -> {
                try {
                    return Files.getLastModifiedTime(p).toMillis();
                } catch (IOException e) {
                    return 0L;
                }
            }));
            for (int i = 0; i + RUN_RETENTION < byTime.size(); i++) {
                Path oldest = byTime.get(i);
                deleteRecursively(oldest);
                log.info("run 记录目录超过保留上限（{}），回收最旧：{}", RUN_RETENTION, oldest.getFileName());
            }
        } catch (Exception e) {
            log.warn("run 记录目录回收失败，已跳过：{}", e.getMessage());
        }
    }

    private static int nextRunNumber(Path recordRoot) throws IOException {        int max;
        try (Stream<Path> stream = Files.list(recordRoot)) {
            max = stream.filter(Files::isDirectory)
                    .map(path -> path.getFileName().toString())
                    // 只统计顺序编号的 run-XXXX，run-job-* 目录不参与 max+1
                    .filter(name -> name.matches("run-\\d{4}"))
                    .mapToInt(name -> Integer.parseInt(name.substring("run-".length())))
                    .max()
                    .orElse(0);
        }
        return max + 1;
    }

    /**
     * 写章节计划到 runDir/chapter-plan.yml（供人工审阅/裁决）。
     *
     * ⚠️ 这里是**逐字段手写**的 YAML，不是对象序列化——**新增计划字段时必须同步加进来**，
     * 否则该字段在留档里静默消失，留档与实际计划将无法对照。
     */
    /**
     * 观察式重基候选：写 runDir/rebase/ 下独立文件，永不覆盖原计划、不参与正文生成。
     * 唯一文件名保留多份候选与历史诊断，便于人工对照。
     */
    @Override
    public Path writeRebaseRecord(Path storyDir, Path runDir, String chapterNo, String status, String content)
            throws IOException {
        if (storyDir == null || runDir == null || chapterNo == null || content == null) {
            throw new IllegalArgumentException("重基候选缺少目录、章号或内容");
        }
        final Path[] saved = new Path[1];
        withStoryLock(storyDir, () -> {
            Path checkedRun = requireGenerationRun(storyDir, runDir);
            Path directory = checkedRun.resolve("rebase");
            if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(directory);
            }
            assertCheckpointPath(directory, true, true);
            String safeStatus = (status == null || status.isBlank() ? "UNKNOWN" : status)
                    .replaceAll("[^A-Za-z_]", "");
            Path file = directory.resolve(String.format("chapter-%s-%s-%s.json",
                    chapterNo, safeStatus, UUID.randomUUID()));
            writeStringAtomic(file, content);
            saved[0] = file;
        });
        return saved[0];
    }

    @Override
    public void recordPlanCausalityAttempt(Path storyDir, String jobId, String attemptId, String phase,
                                           String content) throws IOException {
        if (storyDir == null || jobId != null && !jobId.matches("[A-Za-z0-9][A-Za-z0-9_-]*")
                || attemptId == null || !attemptId.matches("[A-Za-z0-9_-]+")
                || !Set.of("request", "response", "diagnostics").contains(phase) || content == null) {
            throw new IllegalArgumentException("因果审核记录缺少有效的作业、尝试或阶段身份");
        }
        withStoryLock(storyDir, () -> {
            Path story = storyDir.toAbsolutePath().normalize();
            Path records = story.resolve(StorageKeys.RECORD);
            Path early = records.resolve("plan-causality-reviews");
            Path run = jobId == null ? null : records.resolve(StorageKeys.JOB_RUN_PREFIX + jobId);
            Path directory;
            if (run != null && Files.exists(run, LinkOption.NOFOLLOW_LINKS)
                    && Files.notExists(early.resolve(attemptId + "-request.json"), LinkOption.NOFOLLOW_LINKS)) {
                directory = requireGenerationRun(storyDir, run).resolve("plan-causality-reviews");
            } else {
                // 规划期可能尚未分配 run，且匿名同步规划没有 jobId。提前分配 run 会令后续检查点冲突。
                // 独立目录仍位于 generation-records 下，按原有 run 保留策略回收，不进入故事记忆。
                if (!STORY_DIR_PATTERN.matcher(story.getFileName().toString()).matches()) {
                    throw new IOException("因果审核记录必须位于已存在的故事目录");
                }
                assertCheckpointPath(story, true, true);
                assertCheckpointPath(records, true, true);
                directory = early;
            }
            if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(directory);
            }
            assertCheckpointPath(directory, true, true);
            Path file = directory.resolve(attemptId + "-" + phase + ".json");
            assertCheckpointAtomicFile(file);
            writeStringAtomic(file, content);
        });
    }

    @Override
    public void writeChapterPlan(Path runDir, ChapterPlanAggregate chapterPlan) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("storyId: ").append(quote(chapterPlan.getStoryId())).append(System.lineSeparator());
        sb.append("chapters:").append(System.lineSeparator());

        for (ChapterPlanItemEntity item : chapterPlan.getChapters()) {
            sb.append("  - chapterNo: ").append(item.getChapterNo()).append(System.lineSeparator());
            sb.append("    title: ").append(quote(item.getTitle())).append(System.lineSeparator());
            sb.append("    goal: ").append(quote(item.getGoal())).append(System.lineSeparator());
            writeStringList(sb, "characters", item.getCharacters());
            writeStringList(sb, "keyEvents", item.getKeyEvents());
            // 对话承载声明（逐字取自 keyEvents 的子集）：核对"本章有没有戏"就看这几条
            writeStringList(sb, "dialogueScenes", item.getDialogueScenes());
            sb.append("    endingHook: ").append(quote(item.getEndingHook())).append(System.lineSeparator());
            sb.append("    chapterType: ").append(item.getChapterType() == null ? "normal" : item.getChapterType().getCode()).append(System.lineSeparator());
            // 悬念档位（主线推进标尺）：它直接反映主线有没有在往前走
            sb.append("    suspenseBeat: ").append(quote(item.getSuspenseBeat())).append(System.lineSeparator());
            if (item.getContinuity() != null) {
                var c = item.getContinuity();
                sb.append("    continuity:").append(System.lineSeparator());
                if (c.getMode() != null) {
                    sb.append("      mode: ").append(c.getMode().name()).append(System.lineSeparator());
                }
                if (c.getDeltaDays() != null) {
                    sb.append("      deltaDays: ").append(c.getDeltaDays()).append(System.lineSeparator());
                }
                if (c.getStartOffsetDays() != null) {
                    sb.append("      startOffsetDays: ").append(c.getStartOffsetDays()).append(System.lineSeparator());
                }
                if (c.getSpanDays() != null) {
                    sb.append("      spanDays: ").append(c.getSpanDays()).append(System.lineSeparator());
                }
                if (c.getStartPhase() != null) {
                    sb.append("      startPhase: ").append(c.getStartPhase().name()).append(System.lineSeparator());
                }
                if (c.getEndPhase() != null) {
                    sb.append("      endPhase: ").append(c.getEndPhase().name()).append(System.lineSeparator());
                }
                if (c.getClimateOrSeason() != null) {
                    sb.append("      climateOrSeason: ").append(quote(c.getClimateOrSeason())).append(System.lineSeparator());
                }
                if (c.getDisplayTime() != null) {
                    sb.append("      displayTime: ").append(quote(c.getDisplayTime())).append(System.lineSeparator());
                }
                if (c.getCarryoverAnchor() != null) {
                    sb.append("      carryoverAnchor: ").append(quote(c.getCarryoverAnchor())).append(System.lineSeparator());
                }
                if (c.getOpeningMove() != null) {
                    sb.append("      openingMove: ").append(c.getOpeningMove().name()).append(System.lineSeparator());
                }
                if (c.getClosingMove() != null) {
                    sb.append("      closingMove: ").append(c.getClosingMove().name()).append(System.lineSeparator());
                }
            }
        }

        withStoryLock(runDir, () -> writeStringAtomic(runDir.resolve(StorageKeys.CHAPTER_PLAN_FILE), sb.toString()));
    }

    private void writeStringList(StringBuilder sb, String name, List<String> values) {
        sb.append("    ").append(name).append(":").append(System.lineSeparator());
        if (values == null || values.isEmpty()) {
            sb.setLength(sb.length() - System.lineSeparator().length());
            sb.append(" []").append(System.lineSeparator());
            return;
        }
        for (String value : values) {
            sb.append("      - ").append(quote(value)).append(System.lineSeparator());
        }
    }

    @Override
    public void writeChapters(Path storyDir, List<ChapterContentEntity> chapterContents) throws IOException {
        if (chapterContents == null) return;
        Path chapterDir = storyDir.resolve(StorageKeys.CHAPTER_DIR);
        withStoryLock(storyDir, () -> {
            for (ChapterContentEntity chapter : chapterContents) {
                StringBuilder sb = new StringBuilder();
                // 标题可能为空（抢救稿/外部写入）：直接 append(null) 会把字面量 "null" 写进正文首行
                sb.append("第").append(chapter.getChapterNo()).append("章 ")
                        .append(chapter.getTitle() == null ? "" : chapter.getTitle())
                        .append(System.lineSeparator());
                sb.append(System.lineSeparator());
                sb.append(chapter.getContent() == null ? "" : chapter.getContent().replace("\\n", "\n"));
                String fileName = String.format("%s%04d%s", StorageKeys.CHAPTER_FILE_PREFIX, chapter.getChapterNo(), StorageKeys.CHAPTER_FILE_SUFFIX);
                writeStringAtomic(chapterDir.resolve(fileName), sb.toString());
            }
        });
    }

    @Override
    public void writeChapterSummaries(Path storyDir, List<ChapterSummaryEntity> summaries) throws IOException {
        if (summaries == null || summaries.isEmpty()) return;
        Path file = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.SUMMARIES_FILE);
        withStoryLock(storyDir, () -> writeStringAtomic(file, JSON.toJSONString(summaries)));
    }

    @Override
    public void commitChapter(Path storyDir, ChapterContentEntity chapter, List<ChapterSummaryEntity> summaries,
                              List<StageBlueprintEntity> updatedBlueprints) throws IOException {
        ChapterCommit commit = new ChapterCommit(chapter, summaries, updatedBlueprints, null, null, null, null);
        if (!commit.hasMatchingSummary()) {
            throw new IllegalArgumentException("章节提交缺少同章正文或摘要");
        }
        withStoryLock(storyDir, () -> {
            recoverChapterCommitLocked(storyDir);
            Path journal = storyDir.resolve(StorageKeys.CHAPTER_COMMIT_FILE);
            ChapterCommit guarded = guardCommit(storyDir, commit);
            writeStringAtomic(journal, chapterCommitJson(guarded));
            applyChapterCommit(storyDir, journal, guarded, false);
        });
    }

    @Override
    public void commitChapter(Path storyDir, ChapterContentEntity chapter, ChapterCommitState state) throws IOException {
        ChapterCommit commit = new ChapterCommit(chapter, null, null, state, null, null, null);
        if (!commit.hasMatchingSummary()) {
            throw new IllegalArgumentException("章节提交缺少同章正文或摘要");
        }
        if (state != null && state.summaries() != null) {
            for (int index = 0; index < state.summaries().size(); index++) {
                ChapterSummaryEntity summary = state.summaries().get(index);
                if (summary == null || !Objects.equals(summary.getChapterNo(), index + 1)) {
                    throw new IllegalArgumentException("正式摘要编号不连续");
                }
            }
        }
        withStoryLock(storyDir, () -> {
            recoverChapterCommitLocked(storyDir);
            Path journal = storyDir.resolve(StorageKeys.CHAPTER_COMMIT_FILE);
            ChapterCommit guarded = guardCommit(storyDir, commit);
            writeStringAtomic(journal, chapterCommitJson(guarded));
            applyChapterCommit(storyDir, journal, guarded, false);
        });
    }

    @Override
    public void commitArc(Path storyDir, List<ChapterContentEntity> chapters,
                          ChapterCommitState state,
                          List<ChapterCommitState.PlanArchive> archives,
                          String expectedBasis, Runnable beforeJournal) throws IOException {
        ChapterCommitState arcState = state != null && state.archive() != null
                ? new ChapterCommitState(state.summaries(), state.consistency(), state.debts(), state.style(),
                        state.fingerprints(), state.schedules(), state.settlements(), state.stages(), state.volumes(), null)
                : state;
        ArcCommit commit = new ArcCommit(chapters == null ? List.of() : List.copyOf(chapters),
                arcState, archives == null ? List.of() : List.copyOf(archives), null);
        withStoryLock(storyDir, () -> {
            recoverChapterCommitLocked(storyDir);
            validateArcCommitPayload(commit);
            List<Integer> existingNumbers = readChapterNumbers(storyDir);
            int maxExisting = existingNumbers.stream().mapToInt(Integer::intValue).max().orElse(0);
            int firstNo = commit.chapters().get(0).getChapterNo();
            if (firstNo != maxExisting + 1) {
                throw new IllegalArgumentException("整幕提交必须从正式下一章连续追加：期望第 "
                        + (maxExisting + 1) + " 章起，实际第 " + firstNo + " 章");
            }
            if (expectedBasis != null && !expectedBasis.equals(
                    chapterWorkBasisLocked(storyDir, existingNumbers))) {
                throw new IllegalStateException("整幕生成依据已变化（存在作者改稿或设定调整），拒绝发布本幕");
            }
            Path journal = storyDir.resolve(StorageKeys.CHAPTER_COMMIT_FILE);
            ArcCommit guarded = guardArcCommit(storyDir, commit);
            JSONObject json = (JSONObject) JSON.toJSON(guarded);
            json.put("schema", "ARC_COMMIT_V1");
            String payload = json.toJSONString();
            beforeJournal.run();
            writeStringAtomic(journal, payload);
            applyArcCommit(storyDir, journal, guarded, false);
        });
    }

    @Override
    public void recoverChapterCommit(Path storyDir) throws IOException {
        withStoryLock(storyDir, () -> recoverChapterCommitLocked(storyDir));
    }

    /**
     * 补完未完成的章节提交。没有日志说明上一次提交已完成，直接返回。
     *
     * <p>未知 schema 一律拒绝：把未来版本或损坏的日志当成当前格式重放，
     * 会用错误的字段组合覆盖正文与账本，比停下来更贵。
     */
    private void recoverChapterCommitLocked(Path storyDir) throws IOException {
        assertNoPendingCheckpointRestore(storyDir);
        Path journal = storyDir.resolve(StorageKeys.CHAPTER_COMMIT_FILE);
        if (Files.notExists(journal)) {
            return;
        }
        JSONObject json;
        ChapterCommit commit;
        ChapterReflowCommit reflow = null;
        ArcCommit arcCommit = null;
        try {
            json = JSON.parseObject(Files.readString(journal, StandardCharsets.UTF_8));
            if (json == null) {
                throw new IllegalArgumentException("章节提交日志为空");
            }
            String schema = json.getString("schema");
            if ("CHAPTER_REFLOW_V1".equals(schema)) {
                reflow = JSON.parseObject(json.toJSONString(), ChapterReflowCommit.class);
                if (reflow == null || reflow.state() == null || reflow.sourceHashes() == null) {
                    throw new IllegalArgumentException("章节回流日志缺少恢复状态");
                }
                commit = null;
            } else if ("ARC_COMMIT_V1".equals(schema)) {
                arcCommit = JSON.parseObject(json.toJSONString(), ArcCommit.class);
                commit = null;
            } else {
                if (schema != null && !"CHAPTER_COMMIT_V1".equals(schema)) {
                    throw new IllegalArgumentException("未知章节日志类型：" + schema);
                }
                commit = JSON.parseObject(json.toJSONString(), ChapterCommit.class);
            }
        } catch (RuntimeException e) {
            throw new IOException("章节提交日志无法读取：" + journal, e);
        }
        if (arcCommit != null) {
            validateArcCommitPayload(arcCommit);
            if (arcCommit.guard() == null) {
                throw new IllegalArgumentException("整幕提交日志缺少恢复守卫");
            }
            applyArcCommit(storyDir, journal, arcCommit, true);
            log.info("已恢复未完成的整幕提交：{} 共 {} 章（末章第 {} 章）", storyDir.getFileName(),
                    arcCommit.chapters().size(), arcCommit.chapters().get(arcCommit.chapters().size() - 1).getChapterNo());
            return;
        }
        if (reflow != null) {
            validateReflowCommit(storyDir, reflow);
            applyChapterReflow(storyDir, journal, reflow.state());
            return;
        }
        if (commit == null || !commit.hasMatchingSummary()) {
            throw new IOException("章节提交日志缺少同章正文或摘要：" + journal);
        }
        applyChapterCommit(storyDir, journal, commit, true);
        log.info("已恢复未完成的章节提交：{} 第 {} 章", storyDir.getFileName(), commit.chapter().getChapterNo());
    }

    private void applyChapterCommit(Path storyDir, Path journal, ChapterCommit commit, boolean verifyGuard) throws IOException {
        if (verifyGuard) {
            validateCommitGuard(storyDir, commit);
        }
        validateCommitAcceptance(commit);
        if (commit.edit() != null) {
            // 待回流标记必须先于正文替换写入：同一日志重放时，任何中间态都带着"摘要待重建"的凭据。
            writePendingChapterEditLocked(storyDir, commit.edit());
        }
        var physicalChapter = readChapter(storyDir, commit.chapter().getChapterNo());
        if (physicalChapter == null || !ChapterManuscript.of(commit.chapter()).equals(ChapterManuscript.of(physicalChapter))) {
            writeChapters(storyDir, List.of(commit.chapter()));
        }
        if (commit.state() != null) {
            applyChapterState(storyDir, commit.state());
        } else {
            writeChapterSummaries(storyDir, commit.summaries());
            if (commit.updatedBlueprints() != null) {
                writeStageBlueprints(storyDir, commit.updatedBlueprints());
            }
        }
        if (commit.acceptance() != null) {
            writeChapterAcceptance(storyDir, commit.chapter().getChapterNo(), commit.acceptance());
        }
        if (commit.advancesEpoch()) {
            writeStringAtomic(workFile(storyDir, StorageKeys.CHAPTER_WORK_EPOCH_FILE), commit.epoch());
        }
        Files.delete(journal);
    }

    /**
     * 章节提交日志。旧调用（只有正文与摘要）与新调用（整包记忆状态）共用同一格式，
     * 未使用的字段为 null，读取侧按原语义分支。
     */
    private record ChapterCommit(ChapterContentEntity chapter, List<ChapterSummaryEntity> summaries,
                                 List<StageBlueprintEntity> updatedBlueprints, ChapterCommitState state,
                                 ChapterAcceptance acceptance, PendingChapterEdit edit, String epoch,
                                 CommitGuard guard) {
        private ChapterCommit(ChapterContentEntity chapter, List<ChapterSummaryEntity> summaries,
                              List<StageBlueprintEntity> updatedBlueprints, ChapterCommitState state,
                              ChapterAcceptance acceptance, PendingChapterEdit edit, String epoch) {
            this(chapter, summaries, updatedBlueprints, state, acceptance, edit, epoch, null);
        }

        private boolean hasMatchingSummary() {
            if (chapter == null || chapter.getChapterNo() == null) {
                return false;
            }
            if (advancesEpoch()) {
                return acceptance != null && epoch != null
                        && ChapterManuscript.of(chapter).hash().equals(acceptance.manuscriptHash());
            }
            List<ChapterSummaryEntity> entries = state == null ? summaries : state.summaries();
            if (entries == null || entries.isEmpty()) {
                return false;
            }
            ChapterSummaryEntity latest = entries.get(entries.size() - 1);
            return latest != null && chapter.getChapterNo().equals(latest.getChapterNo())
                    && (acceptance == null || !latest.isPartial()
                        && latest.getSummary() != null && !latest.getSummary().isBlank()
                        && chapter.getContent() != null && !chapter.getContent().isBlank()
                        && ChapterManuscript.of(chapter).hash().equals(acceptance.manuscriptHash()));
        }

        /**
         * 是否推进编辑纪元。判据是「这是一次人工编辑」，不是「有没有待回流标记」——
         * 改文风保存不写标记，但旧稿同样必须失效，否则编辑前生成的稿还能提交回来。
         */
        private boolean advancesEpoch() {
            return edit != null || acceptance != null && acceptance.method() == ChapterAcceptance.Method.HUMAN_EDIT;
        }
    }

    /** 提交前的磁盘快照：重放时据此判断正文、章号与依据文件是否被外部改动。 */
    private record CommitGuard(String oldBodyHash, List<Integer> physicalNumbers, Map<String, String> sourceHashes) {
    }

    private static String chapterCommitJson(ChapterCommit commit) {
        JSONObject json = (JSONObject) JSON.toJSON(commit);
        json.put("schema", "CHAPTER_COMMIT_V1");
        return json.toJSONString();
    }

    private ChapterCommit guardCommit(Path storyDir, ChapterCommit commit) throws IOException {
        var disk = readChapter(storyDir, commit.chapter().getChapterNo());
        Map<String, String> sources = new java.util.LinkedHashMap<>();
        var guardedSources = new ArrayList<>(basisSources(storyDir));
        if (commit.state() != null) {
            var archive = commit.state().archive();
            if (archive != null) {
                if (archive.plan() == null || !Objects.equals(archive.plan().getChapterNo(), commit.chapter().getChapterNo())
                        || !ChapterManuscript.of(commit.chapter()).hash().equals(archive.manuscriptHash())) {
                    throw new IllegalStateException("计划归档与提交稿件不匹配");
                }
                guardedSources.add(workFile(storyDir, archiveName(archive.plan().getChapterNo())));
            }
            guardedSources.addAll(List.of(
                    workFile(storyDir, StorageKeys.CONSISTENCY_INDEX_FILE),
                    workFile(storyDir, StorageKeys.QUALITY_DEBT_FILE),
                    workFile(storyDir, StorageKeys.STYLE_STAT_FILE),
                    workFile(storyDir, StorageKeys.STYLE_FINGERPRINT_FILE)));
        }
        for (Path source : guardedSources) {
            sources.put(relativeKey(storyDir, source),
                    Files.notExists(source) ? "-" : ChapterManuscript.digest(Files.readString(source, StandardCharsets.UTF_8)));
        }
        List<Integer> physicalNumbers = readChapterNumbers(storyDir);
        for (int chapterNo : physicalNumbers) {
            if (chapterNo == commit.chapter().getChapterNo()) continue;
            String file = String.format("%s%04d%s", StorageKeys.CHAPTER_FILE_PREFIX, chapterNo, StorageKeys.CHAPTER_FILE_SUFFIX);
            sources.put(StorageKeys.CHAPTER_DIR + "/" + file,
                    ChapterManuscript.digest(Files.readString(storyDir.resolve(StorageKeys.CHAPTER_DIR).resolve(file),
                            StandardCharsets.UTF_8)));
        }
        var guard = new CommitGuard(disk == null ? null : ChapterManuscript.of(disk).hash(),
                physicalNumbers, sources);
        return new ChapterCommit(commit.chapter(), commit.summaries(), commit.updatedBlueprints(), commit.state(),
                commit.acceptance(), commit.edit(), commit.epoch(), guard);
    }

    private void validateCommitGuard(Path storyDir, ChapterCommit commit) throws IOException {
        var guard = commit.guard();
        if (guard == null) {
            return; // 旧日志没有守卫字段，按原契约恢复
        }
        var disk = readChapter(storyDir, commit.chapter().getChapterNo());
        String hash = disk == null ? null : ChapterManuscript.of(disk).hash();
        if (!Objects.equals(hash, guard.oldBodyHash())
                && !Objects.equals(hash, ChapterManuscript.of(commit.chapter()).hash())) {
            throw new IllegalStateException("正式提交正文被外部修改，拒绝覆盖");
        }
        var physical = readChapterNumbers(storyDir);
        var after = new ArrayList<>(guard.physicalNumbers());
        if (!after.contains(commit.chapter().getChapterNo())) {
            after.add(commit.chapter().getChapterNo());
            after.sort(Integer::compareTo);
        }
        if (!physical.equals(guard.physicalNumbers()) && !physical.equals(after)) {
            throw new IllegalStateException("正式提交历史章号已变化，拒绝重放");
        }
        Map<String, String> targets = new HashMap<>();
        ChapterCommitState state = commit.state();
        putCommitTarget(targets, StorageKeys.SUMMARIES_FILE,
                state == null ? commit.summaries() : state.summaries(), true);
        putCommitTarget(targets, StorageKeys.ROLLING_OUTLINE_FILE,
                state == null ? commit.updatedBlueprints() : state.stages(), true);
        if (state != null) {
            if (state.archive() != null) {
                putCommitTarget(targets, archiveName(commit.chapter().getChapterNo()), state.archive());
            }
            putCommitTarget(targets, StorageKeys.CONSISTENCY_INDEX_FILE, state.consistency());
            putClearableCommitTarget(targets, storyDir, StorageKeys.QUALITY_DEBT_FILE, state.debts());
            putCommitTarget(targets, StorageKeys.STYLE_STAT_FILE, state.style());
            putCommitTarget(targets, StorageKeys.STYLE_FINGERPRINT_FILE, state.fingerprints(), true);
            putCommitTarget(targets, StorageKeys.VOLUME_FILE, state.volumes(), true);
            putClearableCommitTarget(targets, storyDir, StorageKeys.FORESHADOW_SCHEDULE_FILE, state.schedules());
            putClearableCommitTarget(targets, storyDir, StorageKeys.FORESHADOW_SETTLEMENT_FILE, state.settlements());
        }
        if (commit.advancesEpoch()) {
            targets.put(StorageKeys.MEMORY_DIR + "/" + StorageKeys.CHAPTER_WORK_EPOCH_FILE,
                    ChapterManuscript.digest(commit.epoch()));
        }
        for (var entry : guard.sourceHashes().entrySet()) {
            Path source = storyDir.resolve(entry.getKey());
            String actual = Files.notExists(source) ? "-"
                    : ChapterManuscript.digest(Files.readString(source, StandardCharsets.UTF_8));
            if (!actual.equals(entry.getValue()) && !actual.equals(targets.get(entry.getKey()))) {
                throw new IllegalStateException("正式提交依据文件被外部修改，拒绝重放：" + entry.getKey());
            }
        }
    }

    private static void putClearableCommitTarget(Map<String, String> targets, Path storyDir, String file, List<?> value) {
        if (value != null && (!value.isEmpty() || Files.exists(workFile(storyDir, file)))) {
            putCommitTarget(targets, file, value);
        }
    }

    private static void putCommitTarget(Map<String, String> targets, String file, List<?> value, boolean skipEmpty) {
        if (value != null && (!skipEmpty || !value.isEmpty())) {
            putCommitTarget(targets, file, value);
        }
    }

    private static void putCommitTarget(Map<String, String> targets, String file, Object value) {
        if (value != null) {
            targets.put(StorageKeys.MEMORY_DIR + "/" + file, ChapterManuscript.digest(JSON.toJSONString(value)));
        }
    }

    /** 接受记录只对它所记录的稿件版本有效；换稿或改标题都必须重新接受。 */
    private static void validateCommitAcceptance(ChapterCommit commit) {
        var acceptance = commit.acceptance();
        if (acceptance == null) {
            return;
        }
        if (acceptance.method() == null) {
            throw new IllegalStateException("正式提交接受方式缺失");
        }
        if (acceptance.manuscriptHash() == null
                || !acceptance.manuscriptHash().equals(ChapterManuscript.of(commit.chapter()).hash())) {
            throw new IllegalStateException("正式提交接受记录与正文版本不一致");
        }
        if (acceptance.planHash() != null && commit.state() == null && commit.summaries() == null) {
            throw new IllegalStateException("正式提交接受记录缺少对应的计划与摘要");
        }
    }

    private void applyChapterState(Path storyDir, ChapterCommitState state) throws IOException {
        writeChapterSummaries(storyDir, state.summaries());
        writeConsistencyIndex(storyDir, state.consistency());
        writeQualityDebts(storyDir, state.debts());
        writeStyleStat(storyDir, state.style());
        writeStyleFingerprints(storyDir, state.fingerprints());
        writeForeshadowSchedule(storyDir, state.schedules());
        writeForeshadowSettlements(storyDir, state.settlements());
        writeStageBlueprints(storyDir, state.stages());
        writeVolumes(storyDir, state.volumes());
        if (state.archive() != null) {
            writeStringAtomic(workFile(storyDir, archiveName(state.archive().plan().getChapterNo())),
                    JSON.toJSONString(state.archive()));
        }
    }

    private static String archiveName(int chapterNo) {
        return "committed-plan-" + chapterNo + ".json";
    }

    // ==================== 整幕提交与恢复（ARC_COMMIT_V1） ====================

    private record ArcCommit(List<ChapterContentEntity> chapters, ChapterCommitState state,
                             List<ChapterCommitState.PlanArchive> archives, ArcGuard guard) {
    }

    private record ArcGuard(List<Integer> physicalNumbers, Map<String, String> oldSourceHashes,
                            Map<String, String> targetHashes, Map<Integer, String> newBodyHashes) {
    }

    private static void validateArcCommitPayload(ArcCommit commit) {
        if (commit == null || commit.chapters() == null || commit.chapters().isEmpty() || commit.state() == null) {
            throw new IllegalArgumentException("整幕提交缺少正文或末态");
        }
        List<ChapterContentEntity> chapters = commit.chapters();
        Integer firstNo = chapters.get(0).getChapterNo();
        if (firstNo == null || firstNo < 1) {
            throw new IllegalArgumentException("整幕提交首章号无效");
        }
        int lastNo = firstNo + chapters.size() - 1;
        for (int i = 0; i < chapters.size(); i++) {
            ChapterContentEntity chapter = chapters.get(i);
            if (chapter == null || !Integer.valueOf(firstNo + i).equals(chapter.getChapterNo())
                    || StringUtils.isBlank(chapter.getContent())) {
                throw new IllegalArgumentException("整幕章节必须连续且正文非空：偏移 " + i);
            }
        }
        List<ChapterSummaryEntity> summaries = commit.state().summaries();
        if (summaries == null || summaries.size() != lastNo) {
            throw new IllegalArgumentException("整幕提交摘要必须覆盖 1.." + lastNo + " 章");
        }
        for (int i = 0; i < summaries.size(); i++) {
            ChapterSummaryEntity summary = summaries.get(i);
            if (summary == null || !Integer.valueOf(i + 1).equals(summary.getChapterNo())) {
                throw new IllegalArgumentException("整幕提交正式摘要编号不连续");
            }
            if (i + 1 >= firstNo && (summary.isPartial() || StringUtils.isBlank(summary.getSummary()))) {
                throw new IllegalArgumentException("整幕提交拒绝残缺摘要：第 " + (i + 1) + " 章");
            }
        }
        if (commit.archives() != null && !commit.archives().isEmpty()) {
            if (commit.archives().size() != chapters.size()) {
                throw new IllegalArgumentException("整幕归档数量必须与章节数一致");
            }
            for (int i = 0; i < chapters.size(); i++) {
                ChapterCommitState.PlanArchive archive = commit.archives().get(i);
                if (archive == null || archive.plan() == null
                        || !Objects.equals(archive.plan().getChapterNo(), chapters.get(i).getChapterNo())
                        || !Objects.equals(ChapterManuscript.of(chapters.get(i)).hash(), archive.manuscriptHash())) {
                    throw new IllegalArgumentException("整幕归档与提交稿件不匹配：第 " + chapters.get(i).getChapterNo() + " 章");
                }
            }
        }
    }

    private ArcCommit guardArcCommit(Path storyDir, ArcCommit commit) throws IOException {
        ChapterCommitState state = commit.state();
        List<Integer> physicalNumbers = readChapterNumbers(storyDir);
        Map<String, String> oldHashes = new LinkedHashMap<>();
        Map<String, String> targetHashes = new HashMap<>();
        Map<Integer, String> newBodyHashes = new LinkedHashMap<>();

        List<Path> guardedFiles = new ArrayList<>(basisSources(storyDir));
        guardedFiles.addAll(List.of(
                workFile(storyDir, StorageKeys.CONSISTENCY_INDEX_FILE),
                workFile(storyDir, StorageKeys.QUALITY_DEBT_FILE),
                workFile(storyDir, StorageKeys.STYLE_STAT_FILE),
                workFile(storyDir, StorageKeys.STYLE_FINGERPRINT_FILE)));
        for (ChapterCommitState.PlanArchive archive : commit.archives()) {
            guardedFiles.add(workFile(storyDir, archiveName(archive.plan().getChapterNo())));
        }
        for (Integer no : physicalNumbers) {
            Path chapterFile = storyDir.resolve(StorageKeys.CHAPTER_DIR)
                    .resolve(String.format("%s%04d%s", StorageKeys.CHAPTER_FILE_PREFIX, no, StorageKeys.CHAPTER_FILE_SUFFIX));
            guardedFiles.add(chapterFile);
        }
        for (Path file : guardedFiles) {
            oldHashes.put(relativeKey(storyDir, file), reflowFileHash(file));
        }

        Map<String, String> targetContents = new LinkedHashMap<>();
        putStateContent(targetContents, storyDir, StorageKeys.SUMMARIES_FILE,
                state.summaries() != null && !state.summaries().isEmpty() ? JSON.toJSONString(state.summaries()) : null);
        putStateContent(targetContents, storyDir, StorageKeys.CONSISTENCY_INDEX_FILE,
                state.consistency() != null ? JSON.toJSONString(state.consistency()) : null);
        if (state.debts() != null && (!state.debts().isEmpty()
                || Files.exists(workFile(storyDir, StorageKeys.QUALITY_DEBT_FILE)))) {
            putStateContent(targetContents, storyDir, StorageKeys.QUALITY_DEBT_FILE, JSON.toJSONString(state.debts()));
        }
        putStateContent(targetContents, storyDir, StorageKeys.STYLE_STAT_FILE,
                state.style() != null ? JSON.toJSONString(state.style()) : null);
        putStateContent(targetContents, storyDir, StorageKeys.STYLE_FINGERPRINT_FILE,
                state.fingerprints() != null && !state.fingerprints().isEmpty()
                        ? JSON.toJSONString(state.fingerprints()) : null);
        if (state.schedules() != null && (!state.schedules().isEmpty()
                || Files.exists(workFile(storyDir, StorageKeys.FORESHADOW_SCHEDULE_FILE)))) {
            putStateContent(targetContents, storyDir, StorageKeys.FORESHADOW_SCHEDULE_FILE, JSON.toJSONString(state.schedules()));
        }
        if (state.settlements() != null && (!state.settlements().isEmpty()
                || Files.exists(workFile(storyDir, StorageKeys.FORESHADOW_SETTLEMENT_FILE)))) {
            putStateContent(targetContents, storyDir, StorageKeys.FORESHADOW_SETTLEMENT_FILE, JSON.toJSONString(state.settlements()));
        }
        if (state.stages() != null && !state.stages().isEmpty()) {
            putStateContent(targetContents, storyDir, StorageKeys.ROLLING_OUTLINE_FILE, JSON.toJSONString(state.stages()));
        }
        if (state.volumes() != null && !state.volumes().isEmpty()) {
            putStateContent(targetContents, storyDir, StorageKeys.VOLUME_FILE, JSON.toJSONString(state.volumes()));
        }
        for (ChapterCommitState.PlanArchive archive : commit.archives()) {
            String key = relativeKey(storyDir, workFile(storyDir, archiveName(archive.plan().getChapterNo())));
            targetContents.put(key, JSON.toJSONString(archive));
            targetHashes.put(key, ChapterManuscript.digest(targetContents.get(key)));
        }
        for (var entry : targetContents.entrySet()) {
            targetHashes.put(entry.getKey(), ChapterManuscript.digest(entry.getValue()));
        }
        for (ChapterContentEntity chapter : commit.chapters()) {
            newBodyHashes.put(chapter.getChapterNo(), ChapterManuscript.of(chapter).hash());
        }
        return new ArcCommit(commit.chapters(), commit.state(), commit.archives(),
                new ArcGuard(physicalNumbers, oldHashes, targetHashes, newBodyHashes));
    }

    private static void putStateContent(Map<String, String> targetContents, Path storyDir,
                                        String fileName, String json) {
        if (json != null) {
            targetContents.put(StorageKeys.MEMORY_DIR + "/" + fileName, json);
        }
    }

    private void validateArcGuard(Path storyDir, ArcCommit commit) throws IOException {
        ArcGuard guard = commit.guard();
        if (guard == null) {
            return;
        }
        int lastNo = commit.chapters().get(commit.chapters().size() - 1).getChapterNo();
        List<Integer> currentNumbers = readChapterNumbers(storyDir);
        for (Integer beforeNo : guard.physicalNumbers()) {
            if (!currentNumbers.contains(beforeNo)) {
                throw new IllegalStateException("整幕提交前序章节缺失，拒绝重放：第 " + beforeNo + " 章");
            }
        }
        for (Integer currentNo : currentNumbers) {
            if (currentNo < 1 || currentNo > lastNo) {
                throw new IllegalStateException("整幕提交历史章号出现外部新增，拒绝重放：第 " + currentNo + " 章");
            }
        }
        for (ChapterContentEntity chapter : commit.chapters()) {
            ChapterContentEntity disk = readChapter(storyDir, chapter.getChapterNo());
            String actual = disk == null ? null : ChapterManuscript.of(disk).hash();
            String expectedNew = guard.newBodyHashes().get(chapter.getChapterNo());
            if (actual != null && !Objects.equals(actual, expectedNew)) {
                throw new IllegalStateException("正式提交正文被外部修改，拒绝覆盖：第 " + chapter.getChapterNo() + " 章");
            }
        }
        for (var entry : guard.oldSourceHashes().entrySet()) {
            String key = entry.getKey();
            Path source = storyDir.resolve(key);
            String actual = reflowFileHash(source);
            String target = guard.targetHashes().get(key);
            if (!actual.equals(entry.getValue()) && (target == null || !actual.equals(target))) {
                throw new IllegalStateException("正式提交依据文件被外部修改，拒绝重放：" + key);
            }
        }
    }

    private void applyArcCommit(Path storyDir, Path journal, ArcCommit commit, boolean verifyGuard) throws IOException {
        if (verifyGuard) {
            validateArcGuard(storyDir, commit);
        }
        validateArcCommitPayload(commit);
        // 先写目标正文与兼容归档，再一次性发布连号摘要和末态派生数据，最后清日志。
        for (ChapterContentEntity chapter : commit.chapters()) {
            ChapterContentEntity disk = readChapter(storyDir, chapter.getChapterNo());
            if (disk == null || !ChapterManuscript.of(chapter).equals(ChapterManuscript.of(disk))) {
                writeChapters(storyDir, List.of(chapter));
            }
        }
        for (ChapterCommitState.PlanArchive archive : commit.archives()) {
            writeStringAtomic(workFile(storyDir, archiveName(archive.plan().getChapterNo())),
                    JSON.toJSONString(archive));
        }
        applyChapterState(storyDir, commit.state());
        Files.delete(journal);
    }

    private static String relativeKey(Path storyDir, Path source) {
        return storyDir.relativize(source).toString().replace('\\', '/');
    }

    private static Path workFile(Path storyDir, String file) {
        return storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(file);
    }

    /** 依据来源：设定、作者约束快照、编辑纪元、摘要、蓝图、伏笔账与正式章号共同决定"这一稿是否还能提交"。 */
    private static List<Path> basisSources(Path storyDir) {
        return List.of(storyDir.resolve(StorageKeys.STORY_BIBLE_FILE),
                workFile(storyDir, StorageKeys.AUTHORING_CONTEXT_FILE),
                workFile(storyDir, StorageKeys.CHAPTER_WORK_EPOCH_FILE),
                workFile(storyDir, StorageKeys.SUMMARIES_FILE),
                workFile(storyDir, StorageKeys.ROLLING_OUTLINE_FILE),
                workFile(storyDir, StorageKeys.VOLUME_FILE),
                workFile(storyDir, StorageKeys.FORESHADOW_SCHEDULE_FILE),
                workFile(storyDir, StorageKeys.FORESHADOW_SETTLEMENT_FILE));
    }

    @Override
    public String chapterWorkBasis(Path storyDir) throws IOException {
        final String[] result = new String[1];
        withStoryLock(storyDir, () -> result[0] = chapterWorkBasisLocked(storyDir, readChapterNumbers(storyDir)));
        return result[0];
    }

    private String chapterWorkBasisLocked(Path storyDir, List<Integer> formalNumbers) throws IOException {
        assertNoPendingAuthoringCommit(storyDir);
        StringBuilder input = new StringBuilder();
        for (Path path : basisSources(storyDir)) {
            input.append(Files.notExists(path) ? "-"
                    : ChapterManuscript.digest(Files.readString(path, StandardCharsets.UTF_8))).append('\n');
        }
        input.append(formalNumbers);
        Path characters = workFile(storyDir, StorageKeys.CHARACTER_EXECUTION_FILE);
        if (Files.exists(characters)) input.append("\ncharacter-execution:").append(
                ChapterManuscript.digest(Files.readString(characters, StandardCharsets.UTF_8)));
        return ChapterManuscript.digest(input.toString());
    }

    private record AcceptedChapter(ChapterAcceptance acceptance) {
    }

    private Map<Integer, AcceptedChapter> chapterAcceptances(Path storyDir) throws IOException {
        Path file = workFile(storyDir, StorageKeys.CHAPTER_ACCEPTANCES_FILE);
        if (Files.notExists(file)) {
            return new LinkedHashMap<>();
        }
        try {
            var records = JSON.parseObject(Files.readString(file, StandardCharsets.UTF_8),
                    new com.alibaba.fastjson2.TypeReference<LinkedHashMap<Integer, AcceptedChapter>>() { });
            return records == null ? new LinkedHashMap<>() : records;
        } catch (RuntimeException e) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(), "章节接受记录损坏：" + file);
        }
    }

    @Override
    public ChapterAcceptance readChapterAcceptance(Path storyDir, int chapterNo) throws IOException {
        final ChapterAcceptance[] result = new ChapterAcceptance[1];
        withStoryLock(storyDir, () -> {
            var records = chapterAcceptances(storyDir);
            AcceptedChapter record = records.get(chapterNo);
            if (record == null) {
                return;
            }
            var acceptance = record.acceptance();
            if (acceptance == null) {
                return; // 记录结构不完整：按"无验收"处理，不伪造依据状态
            }
            // 更晚的人工编辑发生在更靠前的章节，说明该章依据已漂移：记录仍有效，但不能当作当前结论。
            boolean historyChanged = records.entrySet().stream()
                    .filter(entry -> entry.getKey() < chapterNo)
                    .map(entry -> entry.getValue().acceptance())
                    .filter(Objects::nonNull)
                    .anyMatch(previous -> previous.method() == ChapterAcceptance.Method.HUMAN_EDIT
                            && previous.acceptedAtMs() >= acceptance.acceptedAtMs());
            result[0] = historyChanged ? acceptance.withBasisChanged() : acceptance;
        });
        return result[0];
    }

    private void writeChapterAcceptance(Path storyDir, int chapterNo, ChapterAcceptance acceptance) throws IOException {
        var records = chapterAcceptances(storyDir);
        AcceptedChapter previous = records.get(chapterNo);
        if (previous != null && !Objects.equals(previous.acceptance(), acceptance)) {
            writeStringAtomic(workFile(storyDir, "chapter-work-history/acceptance-" + chapterNo + "-"
                    + ChapterManuscript.digest(JSON.toJSONString(previous)) + ".json"), JSON.toJSONString(previous));
        }
        records.put(chapterNo, new AcceptedChapter(acceptance));
        writeStringAtomic(workFile(storyDir, StorageKeys.CHAPTER_ACCEPTANCES_FILE), JSON.toJSONString(records));
    }

    @Override
    public PendingChapterEdit readPendingChapterEdit(Path storyDir) throws IOException {
        final PendingChapterEdit[] result = new PendingChapterEdit[1];
        withStoryLock(storyDir, () -> result[0] = readPendingChapterEditLocked(storyDir));
        return result[0];
    }

    private PendingChapterEdit readPendingChapterEditLocked(Path storyDir) throws IOException {
        Path file = pendingChapterEditFile(storyDir);
        if (Files.notExists(file)) {
            return null;
        }
        PendingChapterEdit pending;
        try {
            pending = JSON.parseObject(Files.readString(file, StandardCharsets.UTF_8), PendingChapterEdit.class);
        } catch (RuntimeException e) {
            throw new IOException("章节回流标记无法读取：" + file, e);
        }
        if (pending == null || pending.fromChapter() < 1) {
            throw new IOException("章节回流标记无效：" + file);
        }
        return pending;
    }

    @Override
    public void writePendingChapterEdit(Path storyDir, PendingChapterEdit pending) throws IOException {
        withStoryLock(storyDir, () -> writePendingChapterEditLocked(storyDir, pending));
    }

    private void writePendingChapterEditLocked(Path storyDir, PendingChapterEdit pending) throws IOException {
        Path file = pendingChapterEditFile(storyDir);
        if (pending == null) {
            Files.deleteIfExists(file);
        } else {
            writeStringAtomic(file, JSON.toJSONString(pending));
        }
    }

    private Path pendingChapterEditFile(Path storyDir) {
        return storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.PENDING_CHAPTER_EDIT_FILE);
    }

    private record ChapterReflowCommit(ChapterReflowState state, PendingChapterEdit previousPending,
                                       Map<String, String> sourceHashes) {
    }

    @Override
    public void commitChapterReflow(Path storyDir, String expectedBasis, PendingChapterEdit expectedPending,
                                    ChapterReflowState state) throws IOException {
        withStoryLock(storyDir, () -> {
            recoverChapterCommitLocked(storyDir);
            if (expectedBasis == null || !expectedBasis.equals(chapterWorkBasisLocked(storyDir, readChapterNumbers(storyDir)))
                    || !Objects.equals(expectedPending, readPendingChapterEditLocked(storyDir))) {
                throw new IllegalStateException("章节回流依据已变化，请重新读取正文后重试");
            }
            if (state == null || state.pending() == null || expectedPending != null
                    && state.pending().fromChapter() > expectedPending.fromChapter()) {
                throw new IllegalArgumentException("章节回流不能缩短已有待办范围");
            }
            var sources = new ArrayList<>(basisSources(storyDir));
            sources.add(workFile(storyDir, StorageKeys.CONSISTENCY_INDEX_FILE));
            Map<String, String> hashes = new LinkedHashMap<>();
            for (Path source : sources) hashes.put(relativeKey(storyDir, source), reflowFileHash(source));
            var commit = new ChapterReflowCommit(state, expectedPending, hashes);
            validateReflowCommit(storyDir, commit);
            Path journal = storyDir.resolve(StorageKeys.CHAPTER_COMMIT_FILE);
            JSONObject json = (JSONObject) JSON.toJSON(commit);
            json.put("schema", "CHAPTER_REFLOW_V1");
            writeStringAtomic(journal, json.toJSONString());
            applyChapterReflow(storyDir, journal, state);
        });
    }

    @Override
    public void completeChapterReflow(Path storyDir, String expectedBasis, PendingChapterEdit ready) throws IOException {
        withStoryLock(storyDir, () -> {
            recoverChapterCommitLocked(storyDir);
            if (ready == null || !ready.summariesReady() || !ready.equals(readPendingChapterEditLocked(storyDir))
                    || expectedBasis == null || !expectedBasis.equals(chapterWorkBasisLocked(storyDir, readChapterNumbers(storyDir)))) {
                throw new IllegalStateException("向量对账完成前回流依据已变化，保留待回流标记");
            }
            for (var summary : readChapterSummaries(storyDir)) {
                if (summary.getChapterNo() >= ready.fromChapter()) {
                    verifyReflowManuscript(storyDir, summary.getChapterNo(), summary.getManuscriptHash());
                }
            }
            writePendingChapterEditLocked(storyDir, null);
        });
    }

    /** 重放允许目标文件已写或仍为旧值，不覆盖外部改动，不触碰正文。 */
    private void validateReflowCommit(Path storyDir, ChapterReflowCommit commit) throws IOException {
        var state = commit.state();
        var numbers = readChapterNumbers(storyDir);
        var pending = readPendingChapterEditLocked(storyDir);
        if (state.pending() == null || state.pending().fromChapter() < 1
                || state.summaries() == null || state.summaries().size() != numbers.size()
                || state.pending().fromChapter() > numbers.size() || state.consistency() == null
                || state.manuscriptHashes() == null || state.manuscriptHashes().isEmpty()
                || !Objects.equals(pending, commit.previousPending()) && !Objects.equals(pending, state.pending())) {
            throw new IllegalStateException("章节回流日志与正式历史不一致");
        }
        for (int i = 0; i < numbers.size(); i++) {
            var summary = state.summaries().get(i);
            int no = i + 1;
            if (numbers.get(i) != no || summary == null || !Objects.equals(summary.getChapterNo(), no)
                    || state.pending().summariesReady() && no >= state.pending().fromChapter()
                    && (summary.isPartial() || summary.getManuscriptHash() == null
                    || !summary.getManuscriptHash().equals(state.manuscriptHashes().get(no)))) {
                throw new IllegalStateException("回流摘要与正式章号/正文版本不一致：第 " + no + " 章");
            }
        }
        for (var entry : state.manuscriptHashes().entrySet()) {
            verifyReflowManuscript(storyDir, entry.getKey(), entry.getValue());
        }
        Map<String, String> targets = new HashMap<>();
        putCommitTarget(targets, StorageKeys.SUMMARIES_FILE, state.summaries());
        putCommitTarget(targets, StorageKeys.ROLLING_OUTLINE_FILE, state.stages(), true);
        putCommitTarget(targets, StorageKeys.CONSISTENCY_INDEX_FILE, state.consistency());
        putClearableCommitTarget(targets, storyDir, StorageKeys.FORESHADOW_SCHEDULE_FILE, state.schedules());
        putClearableCommitTarget(targets, storyDir, StorageKeys.FORESHADOW_SETTLEMENT_FILE, state.settlements());
        var sources = new ArrayList<>(basisSources(storyDir));
        sources.add(workFile(storyDir, StorageKeys.CONSISTENCY_INDEX_FILE));
        for (Path source : sources) {
            String key = relativeKey(storyDir, source);
            String before = commit.sourceHashes().get(key);
            String actual = reflowFileHash(source);
            if (before == null || !actual.equals(before) && !actual.equals(targets.get(key))) {
                throw new IllegalStateException("章节回流依据文件已变化，拒绝覆盖：" + key);
            }
        }
    }

    private void verifyReflowManuscript(Path storyDir, int chapterNo, String expected) throws IOException {
        var chapter = readChapter(storyDir, chapterNo);
        if (chapter == null || expected == null || !expected.equals(ChapterManuscript.of(chapter).hash())) {
            throw new IllegalStateException("章节回流时正文已变化，拒绝覆盖记忆：第 " + chapterNo + " 章");
        }
    }

    private static String reflowFileHash(Path file) throws IOException {
        return Files.notExists(file) ? "-" : ChapterManuscript.digest(Files.readString(file, StandardCharsets.UTF_8));
    }

    private void applyChapterReflow(Path storyDir, Path journal, ChapterReflowState state) throws IOException {
        writeChapterSummaries(storyDir, state.summaries());
        writeForeshadowSchedule(storyDir, state.schedules());
        writeForeshadowSettlements(storyDir, state.settlements());
        writeConsistencyIndex(storyDir, state.consistency());
        writeStageBlueprints(storyDir, state.stages());
        writePendingChapterEditLocked(storyDir, state.pending());
        Files.delete(journal);
    }

    @Override
    public void saveHumanEdit(Path storyDir, ChapterContentEntity chapter, PendingChapterEdit pending) throws IOException {
        withStoryLock(storyDir, () -> {
            recoverChapterCommitLocked(storyDir);
            if (chapter == null || chapter.getChapterNo() == null
                    || pending != null && (pending.fromChapter() < 1 || pending.fromChapter() > chapter.getChapterNo())) {
                throw new IllegalArgumentException("正式编辑缺少有效正文或待回流范围");
            }
            ChapterManuscript manuscript = ChapterManuscript.of(chapter);
            // pending == null 表示本次只改正文、不新增待办（改文风等）。
            // 不触碰既有标记，否则另一次普通保存会把尚未补算的待办静默抹掉。
            PendingChapterEdit edit = null;
            if (pending != null) {
                PendingChapterEdit previous = readPendingChapterEditLocked(storyDir);
                // 多次编辑取最早受影响章：后面的章节都建立在它之上，摘要必须从那里重建。
                edit = new PendingChapterEdit(previous == null ? pending.fromChapter()
                        : Math.min(previous.fromChapter(), pending.fromChapter()), false);
            }
            ChapterAcceptance acceptance = new ChapterAcceptance(ChapterAcceptance.Method.HUMAN_EDIT,
                    manuscript.hash(), chapterWorkBasisLocked(storyDir, readChapterNumbers(storyDir)), null, null,
                    "local-author", "正式章节手工保存", System.currentTimeMillis());
            ChapterCommit commit = new ChapterCommit(manuscript.toChapter(), null, null, null, acceptance, edit,
                    UUID.randomUUID().toString());
            if (!commit.hasMatchingSummary()) {
                throw new IllegalArgumentException("正式编辑缺少正文与接受记录");
            }
            Path journal = storyDir.resolve(StorageKeys.CHAPTER_COMMIT_FILE);
            ChapterCommit guarded = guardCommit(storyDir, commit);
            writeStringAtomic(journal, chapterCommitJson(guarded));
            applyChapterCommit(storyDir, journal, guarded, false);
        });
    }

    @Override
    public List<ChapterSummaryEntity> readChapterSummaries(Path storyDir) {
        return readJsonArrayIfExists(storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.SUMMARIES_FILE),
                ChapterSummaryEntity.class, "章节摘要记忆");
    }

    @Override
    public void writeConsistencyIndex(Path storyDir, ConsistencyIndexEntity index) throws IOException {
        if (index == null) return;
        Path file = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.CONSISTENCY_INDEX_FILE);
        withStoryLock(storyDir, () -> writeStringAtomic(file, JSON.toJSONString(index)));
    }

    @Override
    public ConsistencyIndexEntity readConsistencyIndex(Path storyDir) {
        Path file = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.CONSISTENCY_INDEX_FILE);
        if (!Files.exists(file)) return ConsistencyIndexEntity.builder().build();
        try {
            return JSON.parseObject(Files.readString(file, StandardCharsets.UTF_8), ConsistencyIndexEntity.class);
        } catch (Exception e) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(), "一致性索引读取失败：" + e.getMessage());
        }
    }

    @Override
    public void writeQualityDebts(Path storyDir, List<QualityDebtEntity> debts) throws IOException {
        writeClearableJsonList(storyDir, StorageKeys.QUALITY_DEBT_FILE, debts);
    }

    @Override
    public List<QualityDebtEntity> readQualityDebts(Path storyDir) {
        return readJsonArrayIfExists(storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.QUALITY_DEBT_FILE),
                QualityDebtEntity.class, "质量债清单");
    }

    @Override
    public void writeForeshadowSettlements(Path storyDir, List<ForeshadowSettlementEntity> settlements) throws IOException {
        writeClearableJsonList(storyDir, StorageKeys.FORESHADOW_SETTLEMENT_FILE, settlements);
    }

    @Override
    public List<ForeshadowSettlementEntity> readForeshadowSettlements(Path storyDir) {
        return readJsonArrayIfExists(storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.FORESHADOW_SETTLEMENT_FILE),
                ForeshadowSettlementEntity.class, "伏笔清账结算");
    }

    @Override
    public void writeForeshadowSchedule(Path storyDir, List<ForeshadowScheduleEntity> schedules) throws IOException {
        writeClearableJsonList(storyDir, StorageKeys.FORESHADOW_SCHEDULE_FILE, schedules);
    }

    private void writeClearableJsonList(Path storyDir, String fileName, List<?> items) throws IOException {
        if (items == null) return;
        Path file = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(fileName);
        withStoryLock(storyDir, () -> {
            if (items.isEmpty() && !Files.exists(file)) {
                return;
            }
            writeStringAtomic(file, JSON.toJSONString(items));
        });
    }

    @Override
    public List<ForeshadowScheduleEntity> readForeshadowSchedule(Path storyDir) {
        return readJsonArrayIfExists(storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.FORESHADOW_SCHEDULE_FILE),
                ForeshadowScheduleEntity.class, "伏笔兑现排期");
    }

    @Override
    public void writeStyleStat(Path storyDir, StyleStatEntity styleStat) throws IOException {
        if (styleStat == null) return;
        Path file = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.STYLE_STAT_FILE);
        withStoryLock(storyDir, () -> writeStringAtomic(file, JSON.toJSONString(styleStat)));
    }

    @Override
    public StyleStatEntity readStyleStat(Path storyDir) {
        Path file = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.STYLE_STAT_FILE);
        if (!Files.exists(file)) {
            return null;
        }
        String json = readFileOrThrow(file, "风格统计");
        StyleStatEntity stat;
        try {
            stat = JSON.parseObject(json, StyleStatEntity.class);
        } catch (RuntimeException e) {
            throw corruptMemory(file, "风格统计", e);
        }
        if (stat == null) {
            throw corruptMemory(file, "风格统计", null);
        }
        return stat;
    }

    @Override
    public void writeStageBlueprints(Path storyDir, List<StageBlueprintEntity> blueprints) throws IOException {
        if (blueprints == null || blueprints.isEmpty()) return;
        Path file = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.ROLLING_OUTLINE_FILE);
        withStoryLock(storyDir, () -> writeStringAtomic(file, JSON.toJSONString(blueprints)));
    }

    @Override
    public void appendAuditSample(Path storyDir, String jsonlLine) throws IOException {
        Path memoryDir = storyDir.resolve(StorageKeys.MEMORY_DIR);
        Path file = memoryDir.resolve(StorageKeys.AUDIT_SAMPLES_FILE);
        withStoryLock(storyDir, () -> {
            Files.createDirectories(memoryDir);
            // 观测文件走追加语义：单行 JSON，崩溃最多丢半行，无需原子替换
            Files.writeString(file, jsonlLine + System.lineSeparator(),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        });
    }

    @Override
    public void appendCandidateSample(Path storyDir, String jsonlLine) throws IOException {
        Path memoryDir = storyDir.resolve(StorageKeys.MEMORY_DIR);
        Path file = memoryDir.resolve(StorageKeys.CANDIDATE_SAMPLES_FILE);
        withStoryLock(storyDir, () -> {
            Files.createDirectories(memoryDir);
            // 观测文件走追加语义：单行 JSON，崩溃最多丢半行，无需原子替换
            Files.writeString(file, jsonlLine + System.lineSeparator(),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        });
    }

    @Override
    public void appendWriterSample(Path storyDir, String jsonlLine) throws IOException {
        Path memoryDir = storyDir.resolve(StorageKeys.MEMORY_DIR);
        Path file = memoryDir.resolve(StorageKeys.WRITER_SAMPLES_FILE);
        withStoryLock(storyDir, () -> {
            Files.createDirectories(memoryDir);
            // 观测文件走追加语义：单行 JSON，崩溃最多丢半行，无需原子替换
            Files.writeString(file, jsonlLine + System.lineSeparator(),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        });
    }

    @Override
    public void appendDraftReview(Path storyDir, String jsonlLine) throws IOException {
        Path memoryDir = storyDir.resolve(StorageKeys.MEMORY_DIR);
        withStoryLock(storyDir, () -> {
            Files.createDirectories(memoryDir);
            Files.writeString(memoryDir.resolve("draft-reviews.jsonl"), jsonlLine + System.lineSeparator(),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        });
    }

    @Override
    public void appendQualityTrend(Path storyDir, String jsonlLine) throws IOException {
        Path memoryDir = storyDir.resolve(StorageKeys.MEMORY_DIR);
        Path file = memoryDir.resolve(StorageKeys.QUALITY_TREND_FILE);
        withStoryLock(storyDir, () -> {
            Files.createDirectories(memoryDir);
            // 与候选样本同语义：观测文件、追加写，崩溃最多丢半行
            Files.writeString(file, jsonlLine + System.lineSeparator(),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        });
    }

    @Override
    public void appendMechanicalEvent(Path storyDir, String jsonlLine) throws IOException {
        Path memoryDir = storyDir.resolve(StorageKeys.MEMORY_DIR);
        Path file = memoryDir.resolve(StorageKeys.MECHANICAL_EVENTS_FILE);
        withStoryLock(storyDir, () -> {
            Files.createDirectories(memoryDir);
            // 与其它观测文件同语义：单行 JSON、追加写，崩溃最多丢半行
            Files.writeString(file, jsonlLine + System.lineSeparator(),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        });
    }

    @Override
    public List<String> readQualityTrend(Path storyDir) throws IOException {
        Path file = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.QUALITY_TREND_FILE);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        return Files.readAllLines(file).stream()
                .filter(line -> line != null && !line.isBlank())
                .toList();
    }

    @Override
    public List<String> readCandidateOutcomes(Path storyDir) {
        Path file = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.CANDIDATE_SAMPLES_FILE);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        List<String> outcomes = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line == null || line.isBlank()) continue;
                try {
                    String outcome = JSON.parseObject(line).getString("outcome");
                    if (outcome != null) outcomes.add(outcome);
                } catch (RuntimeException ignored) {
                    // 允许尾部半行/旧格式，不影响其余统计
                }
            }
        } catch (IOException e) {
            return List.of();
        }
        return outcomes;
    }

    @Override
    public List<String> readCandidateSampleLines(Path storyDir) {
        Path file = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.CANDIDATE_SAMPLES_FILE);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            List<String> lines = new ArrayList<>();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line == null || line.isBlank()) continue;
                lines.add(line);
            }
            return lines;
        } catch (IOException e) {
            return List.of();
        }
    }

    @Override
    public void writeStyleFingerprints(Path storyDir, List<String> sentences) throws IOException {
        if (sentences == null || sentences.isEmpty()) return;
        Path file = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.STYLE_FINGERPRINT_FILE);
        withStoryLock(storyDir, () -> writeStringAtomic(file, JSON.toJSONString(sentences)));
    }

    @Override
    public List<String> readStyleFingerprints(Path storyDir) {
        Path file = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.STYLE_FINGERPRINT_FILE);
        if (!Files.exists(file)) {
            return null;
        }
        String json = readFileOrThrow(file, "文风指纹库");
        try {
            return JSON.parseArray(json, String.class);
        } catch (RuntimeException e) {
            throw corruptMemory(file, "文风指纹库", e);
        }
    }

    @Override
    public List<StageBlueprintEntity> readStageBlueprints(Path storyDir) {
        return readJsonArrayIfExists(storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.ROLLING_OUTLINE_FILE),
                StageBlueprintEntity.class, "阶段蓝图");
    }

    @Override
    public void writeVolumes(Path storyDir, List<VolumeBlueprintEntity> volumes) throws IOException {
        if (volumes == null || volumes.isEmpty()) return;
        Path file = storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.VOLUME_FILE);
        withStoryLock(storyDir, () -> writeStringAtomic(file, JSON.toJSONString(volumes)));
    }

    @Override
    public List<VolumeBlueprintEntity> readVolumes(Path storyDir) {
        return readJsonArrayIfExists(storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.VOLUME_FILE),
                VolumeBlueprintEntity.class, "卷蓝图");
    }

    @Override
    public void writeStoryMeta(Path storyDir, IStoryRepository.StoryMeta meta) throws IOException {
        if (meta == null) {
            return;
        }
        Path file = storyDir.resolve(StorageKeys.STORY_META_FILE);
        withStoryLock(storyDir, () -> {
            // sticky cap：首次确立后永不覆盖（续写不可抬高完结上限）；
            // 但若文件已存在且缺少 planningMode（旧格式/首次确立上限时未带模式），补写一次模式，不改动上限。
            // 若既有上限为 0/负数（未固化）且本次给出了正数上限，允许确立上限，同时保留已有模式。
            if (Files.exists(file)) {
                IStoryRepository.StoryMeta existing = readStoryMeta(storyDir);
                if (existing == null) {
                    return;
                }
                String mode = StringUtils.isNotBlank(existing.planningMode())
                        ? existing.planningMode() : meta.planningMode();
                int cap = existing.maxChapterCount();
                if (cap <= 0 && meta.maxChapterCount() > 0) {
                    cap = meta.maxChapterCount();
                }
                if (!Objects.equals(cap, existing.maxChapterCount())
                        || !Objects.equals(mode, existing.planningMode())) {
                    writeStringAtomic(file, JSON.toJSONString(new IStoryRepository.StoryMeta(cap, mode)));
                }
                return;
            }
            writeStringAtomic(file, JSON.toJSONString(meta));
        });
    }

    @Override
    public IStoryRepository.StoryMeta readStoryMeta(Path storyDir) {
        Path file = storyDir.resolve(StorageKeys.STORY_META_FILE);
        if (!Files.exists(file)) {
            return null;
        }
        String json = readFileOrThrow(file, "完结上限元数据");
        IStoryRepository.StoryMeta meta;
        try {
            meta = JSON.parseObject(json, IStoryRepository.StoryMeta.class);
        } catch (RuntimeException e) {
            throw corruptMemory(file, "完结上限元数据", e);
        }
        if (meta == null) {
            throw corruptMemory(file, "完结上限元数据", null);
        }
        return meta;
    }

    @Override
    public cn.novel.yonren.domain.novel.model.valobj.character.CharacterExecutionContext readActiveCharacterExecution(Path storyDir)
            throws IOException {
        final cn.novel.yonren.domain.novel.model.valobj.character.CharacterExecutionContext[] result =
                new cn.novel.yonren.domain.novel.model.valobj.character.CharacterExecutionContext[1];
        withStoryLock(storyDir, () -> {
            if (Files.exists(storyDir.resolve(StorageKeys.AUTHORING_COMMIT_FILE))) {
                throw new IllegalStateException("作者维护提交待恢复，不能读取半提交的执行引用");
            }
            Path file = workFile(storyDir, StorageKeys.CHARACTER_EXECUTION_FILE);
            if (Files.notExists(file)) return;
            try {
                result[0] = JSON.parseObject(Files.readString(file, StandardCharsets.UTF_8),
                        cn.novel.yonren.domain.novel.model.valobj.character.CharacterExecutionContext.class);
                if (result[0] == null) throw new IllegalArgumentException("人物执行引用为空");
                if (result[0].profiles() != null) cn.novel.yonren.domain.novel.service.armory.character.CharacterDecisionProfileService
                        .validatePersisted(result[0].profiles());
            } catch (RuntimeException invalid) {
                throw corruptMemory(file, "人物执行引用", invalid);
            }
        });
        return result[0];
    }

    @Override
    public void writeActiveCharacterExecution(Path storyDir,
            cn.novel.yonren.domain.novel.model.valobj.character.CharacterExecutionContext execution) throws IOException {
        if (execution == null) throw new IllegalArgumentException("人物执行引用不能为空");
        withStoryLock(storyDir, () -> {
            recoverStoryAuthoringCommitLocked(storyDir);
            Path file = workFile(storyDir, StorageKeys.CHARACTER_EXECUTION_FILE);
            writeStringAtomic(file, JSON.toJSONString(execution));
        });
    }

    @Override
    public cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot readActiveStoryAuthoring(Path storyDir)
            throws IOException {
        final cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot[] result =
                new cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot[1];
        withStoryLock(storyDir, () -> {
            assertNoPendingAuthoringCommit(storyDir);
            Path file = workFile(storyDir, StorageKeys.AUTHORING_CONTEXT_FILE);
            if (Files.notExists(file)) {
                return;
            }
            cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot snapshot;
            try {
                snapshot = JSON.parseObject(Files.readString(file, StandardCharsets.UTF_8),
                        cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot.class);
                cn.novel.yonren.domain.novel.service.armory.authoring.StoryAuthoringService.validatePersisted(snapshot);
            } catch (RuntimeException e) {
                throw corruptMemory(file, "作者维护快照", e);
            }
            validateAuthoringSources(storyDir, snapshot);
            result[0] = snapshot;
        });
        return result[0];
    }

    /**
     * 作者纠正必须仍能对上来源正文：正文被改过或引文不在其中时拒绝使用，
     * 否则会把与当前正文不符的纠正当作事实注入后续章节。
     */
    private void validateAuthoringSources(Path storyDir,
            cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot snapshot) throws IOException {
        if (snapshot == null || snapshot.entries() == null) {
            return;
        }
        for (var entry : snapshot.entries()) {
            if (entry == null
                    || entry.operation() != cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot.Operation.EXTRACTION_CORRECTION) {
                continue;
            }
            if (entry.sourceChapter() == null) {
                throw new IllegalStateException("激活的作者纠正缺少来源章号");
            }
            var manuscript = readChapter(storyDir, entry.sourceChapter());
            if (manuscript == null) {
                throw new IllegalStateException("激活的作者纠正来源正文缺失");
            }
            var current = ChapterManuscript.of(manuscript);
            if (!Objects.equals(entry.sourceHash(), current.hash())
                    || entry.evidence() == null || !current.content().contains(entry.evidence())) {
                throw new IllegalStateException("激活的作者纠正来源正文已变化，请重新核对维护版本");
            }
        }
    }

    /** 作者维护工作副本文件名（故事根目录，与 bible 同级）。 */
    private static final String AUTHORING_ROOT_FILE = "story-authoring.json";

    /** 作者维护历史目录（memory/ 下，按 revision 归档）。 */
    private static final String AUTHORING_HISTORY_DIR = "authoring-history";

    @Override
    public cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringView readStoryAuthoringView(Path storyDir)
            throws IOException {
        final cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringView[] result =
                new cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringView[1];
        withStoryLock(storyDir, () -> {
            var state = readAuthoringStateLocked(storyDir);
            result[0] = state.view();
        });
        return result[0];
    }

    @Override
    public cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot readStoryAuthoring(Path storyDir)
            throws IOException {
        final cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot[] result =
                new cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot[1];
        withStoryLock(storyDir, () -> {
            Path file = storyDir.resolve(AUTHORING_ROOT_FILE);
            result[0] = readAuthoringFile(storyDir, file);
        });
        return result[0];
    }

    @Override
    public cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot readStoryAuthoringHistory(
            Path storyDir, String revision) throws IOException {
        if (revision == null || !revision.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw new IllegalArgumentException("维护历史 revision 非法");
        }
        final cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot[] result =
                new cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot[1];
        withStoryLock(storyDir, () -> {
            Path file = workFile(storyDir, AUTHORING_HISTORY_DIR).resolve(revision + ".json");
            if (Files.notExists(file)) {
                return;
            }
            result[0] = readAuthoringFile(storyDir, file);
            if (result[0] != null && !revision.equals(result[0].revision())) {
                throw corruptMemory(file, "作者维护历史", null);
            }
        });
        return result[0];
    }

    @Override
    public cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringPreview previewStoryAuthoring(
            Path storyDir, cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringPatch patch) throws IOException {
        final cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringPreview[] result =
                new cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringPreview[1];
        withStoryLock(storyDir, () -> {
            var state = readAuthoringStateLocked(storyDir);
            result[0] = cn.novel.yonren.domain.novel.service.armory.authoring.StoryAuthoringService
                    .preview(state.view(), patch, state.bible(), state.chapters(), state.freezeHash());
        });
        return result[0];
    }

    @Override
    public cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringView safeApplyStoryAuthoringPreview(
            Path storyDir, cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringPatch patch,
            String expectedPreviewHash) throws IOException {
        if (expectedPreviewHash == null || !expectedPreviewHash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("保存必须提供有效 previewHash");
        }
        final cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringView[] result =
                new cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringView[1];
        withStoryLock(storyDir, () -> {
            recoverStoryAuthoringCommitLocked(storyDir);
            AuthoringReadState state = readAuthoringStateLocked(storyDir);
            var preview = cn.novel.yonren.domain.novel.service.armory.authoring.StoryAuthoringService
                    .preview(state.view(), patch, state.bible(), state.chapters(), state.freezeHash());
            if (!expectedPreviewHash.equals(preview.previewHash())) {
                throw new IllegalStateException("预览已过期或变更内容不同，请重新预览后保存");
            }
            cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot next = preview.candidate();
            Path root = storyDir.resolve(AUTHORING_ROOT_FILE);
            Path active = workFile(storyDir, StorageKeys.AUTHORING_CONTEXT_FILE);
            // 历史先于工作副本/执行引用落盘；没有被引用的历史是安全残留。
            if (state.view().snapshot() != null) {
                archiveAuthoring(storyDir, state.view().snapshot());
            }
            if (state.view().activeSnapshot() != null) {
                archiveAuthoring(storyDir, state.view().activeSnapshot());
            }
            archiveAuthoring(storyDir, next);
            // 提交指针前再次核对冻结状态：桌面手改不持 Java 锁，绝不悄悄重基。
            AuthoringReadState beforeCommit = readAuthoringStateLocked(storyDir);
            if (!state.freezeHash().equals(beforeCommit.freezeHash())
                    || !state.view().basis().equals(beforeCommit.view().basis())) {
                throw new IllegalStateException("保存期间工作副本或正文依据变化，请重新读取和预览");
            }
            String encoded = JSON.toJSONString(next);
            Path journal = storyDir.resolve(StorageKeys.AUTHORING_COMMIT_FILE);
            var commit = new AuthoringCommit(1, state.view().snapshot() == null ? null : state.view().snapshot().hash(),
                    state.view().activeSnapshot() == null ? null : state.view().activeSnapshot().hash(), next);
            writeStringAtomic(journal, JSON.toJSONString(commit));
            recoverStoryAuthoringCommitLocked(storyDir);
            result[0] = new cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringView(
                    cn.novel.yonren.domain.novel.service.armory.authoring.StoryAuthoringService
                            .mergedSettings(state.bible(), next),
                    next.revision(), chapterWorkBasisLocked(storyDir, readChapterNumbers(storyDir)), next, next,
                    state.view().sources(), state.view().effectiveFromChapter());
        });
        return result[0];
    }

    private void assertNoPendingAuthoringCommit(Path storyDir) {
        if (Files.exists(storyDir.resolve(StorageKeys.AUTHORING_COMMIT_FILE))) {
            throw new IllegalStateException("作者维护提交待恢复，不能读取或保存半提交版本");
        }
    }

    private record AuthoringCommit(int schemaVersion, String previousRootHash, String previousActiveHash,
                                   cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot candidate) { }

    @Override
    public void recoverStoryAuthoringCommit(Path storyDir) throws IOException {
        withStoryLock(storyDir, () -> recoverStoryAuthoringCommitLocked(storyDir));
    }

    private void recoverStoryAuthoringCommitLocked(Path storyDir) throws IOException {
        Path journal = storyDir.resolve(StorageKeys.AUTHORING_COMMIT_FILE);
        if (Files.notExists(journal)) return;
        AuthoringCommit commit;
        try {
            commit = JSON.parseObject(Files.readString(journal, StandardCharsets.UTF_8), AuthoringCommit.class);
            if (commit == null || commit.schemaVersion() != 1) throw new IllegalArgumentException("维护提交格式非法");
            cn.novel.yonren.domain.novel.service.armory.authoring.StoryAuthoringService.validatePersisted(commit.candidate());
        } catch (RuntimeException invalid) {
            throw corruptMemory(journal, "作者维护提交", invalid);
        }
        Path root = storyDir.resolve(AUTHORING_ROOT_FILE);
        Path active = workFile(storyDir, StorageKeys.AUTHORING_CONTEXT_FILE);
        var currentRoot = readAuthoringFile(storyDir, root);
        var currentActive = readAuthoringFile(storyDir, active);
        String nextHash = commit.candidate().hash();
        String rootHash = currentRoot == null ? null : currentRoot.hash();
        String activeHash = currentActive == null ? null : currentActive.hash();
        if ((!Objects.equals(rootHash, commit.previousRootHash()) && !Objects.equals(rootHash, nextHash))
                || (!Objects.equals(activeHash, commit.previousActiveHash()) && !Objects.equals(activeHash, nextHash))) {
            throw new IllegalStateException("维护提交来源已变化，拒绝用恢复日志覆盖其他版本");
        }
        validateAuthoringSources(storyDir, commit.candidate());
        archiveAuthoring(storyDir, commit.candidate());
        String encoded = JSON.toJSONString(commit.candidate());
        writeStringAtomic(root, encoded);
        writeStringAtomic(active, encoded);
        if (commit.candidate().characterExecution() != null) writeStringAtomic(
                workFile(storyDir, StorageKeys.CHARACTER_EXECUTION_FILE), JSON.toJSONString(commit.candidate().characterExecution()));
        Files.delete(journal);
    }

    /** 作者维护只读状态：工作副本、执行引用、设定、正文与冻结哈希在同一锁内快照。 */
    private record AuthoringReadState(
            cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringView view,
            String bible, Map<Integer, ChapterManuscript> chapters, String freezeHash) {

        static AuthoringReadState of(cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringView view,
                                     String bible, Map<Integer, ChapterManuscript> chapters, String freezeHash) {
            return new AuthoringReadState(view, bible, chapters, freezeHash);
        }
    }

    private AuthoringReadState readAuthoringStateLocked(Path storyDir) throws IOException {
        if (Files.exists(storyDir.resolve(StorageKeys.AUTHORING_COMMIT_FILE))) {
            throw new IllegalStateException("作者维护提交待恢复，预览不可读取半提交版本");
        }
        cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot root =
                readAuthoringFile(storyDir, storyDir.resolve(AUTHORING_ROOT_FILE));
        cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot active =
                readAuthoringFile(storyDir, workFile(storyDir, StorageKeys.AUTHORING_CONTEXT_FILE));
        String rootText = root == null ? null
                : Files.readString(storyDir.resolve(AUTHORING_ROOT_FILE), StandardCharsets.UTF_8);
        String activeText = active == null ? null
                : Files.readString(workFile(storyDir, StorageKeys.AUTHORING_CONTEXT_FILE), StandardCharsets.UTF_8);
        String bible = readStoryBible(storyDir);
        List<Integer> formal = readChapterNumbers(storyDir);
        Map<Integer, ChapterManuscript> chapters = new java.util.TreeMap<>();
        StringBuilder frozen = new StringBuilder("authoring-freeze-v1\n")
                .append(rootText == null ? "-" : ChapterManuscript.digest(rootText)).append('\n')
                .append(activeText == null ? "-" : ChapterManuscript.digest(activeText)).append('\n');
        for (int i = 0; i < formal.size(); i++) {
            int chapterNo = formal.get(i);
            if (chapterNo != i + 1) {
                throw new IllegalStateException("正式章节必须连续，作者维护不能绕过缺章状态");
            }
            Path path = storyDir.resolve(StorageKeys.CHAPTER_DIR).resolve(String.format("%s%04d%s",
                    StorageKeys.CHAPTER_FILE_PREFIX, chapterNo, StorageKeys.CHAPTER_FILE_SUFFIX));
            if (!Files.isRegularFile(path)) {
                throw new IllegalStateException("作者维护来源正文缺失");
            }
            frozen.append(chapterNo).append(':')
                    .append(ChapterManuscript.digest(Files.readString(path, StandardCharsets.UTF_8))).append('\n');
            chapters.put(chapterNo, ChapterManuscript.of(readChapter(storyDir, chapterNo)));
        }
        List<ChapterSummaryEntity> summaries = readChapterSummaries(storyDir);
        List<cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSource> sources =
                cn.novel.yonren.domain.novel.service.armory.authoring.StoryAuthoringService.sources(summaries, chapters);
        cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringView view =
                new cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringView(
                        cn.novel.yonren.domain.novel.service.armory.authoring.StoryAuthoringService
                                .mergedSettings(bible, root),
                        root == null ? null : root.revision(),
                        chapterWorkBasis(storyDir),
                        root, active, sources, formal.size() + 1, readActiveCharacterExecution(storyDir));
        return AuthoringReadState.of(view, bible, Map.copyOf(chapters),
                ChapterManuscript.digest(frozen.toString()));
    }

    private void archiveAuthoring(Path storyDir,
                                  cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot snapshot)
            throws IOException {
        if (snapshot == null || snapshot.revision() == null) {
            return;
        }
        if (!snapshot.revision().matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw new IllegalArgumentException("作者维护历史 revision 非法");
        }
        Path file = workFile(storyDir, AUTHORING_HISTORY_DIR).resolve(snapshot.revision() + ".json");
        cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot existing =
                readAuthoringFile(storyDir, file);
        if (existing != null) {
            if (!existing.equals(snapshot)) {
                throw new IllegalStateException("作者维护历史 revision 不可覆盖");
            }
            return;
        }
        writeStringAtomic(file, JSON.toJSONString(snapshot));
    }

    private cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot readAuthoringFile(
            Path storyDir, Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot snapshot;
        try {
            snapshot = JSON.parseObject(Files.readString(file, StandardCharsets.UTF_8),
                    cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot.class);
            cn.novel.yonren.domain.novel.service.armory.authoring.StoryAuthoringService.validatePersisted(snapshot);
        } catch (RuntimeException e) {
            throw corruptMemory(file, "作者维护快照", e);
        }
        return snapshot;
    }

    @Override
    public void assertStoryMaintenanceWriteBoundary(Path storyDir) throws IOException {
        // 维护写入只检查未完成提交与待回流标记；不恢复、不消费任何待办。
        // 调用方另持 JobRegistry 维护许可，仓储层看不到作业状态。
        withStoryLock(storyDir, () -> {
            if (Files.exists(storyDir.resolve(StorageKeys.CHAPTER_COMMIT_FILE))
                    || readPendingChapterEditLocked(storyDir) != null) {
                throw new IllegalStateException("存在未完成提交或待回流编辑，作者维护不可进行");
            }
        });
    }

    @Override
    public String readStoryMaintenanceBasis(Path storyDir) throws IOException {
        final String[] result = new String[1];
        withStoryLock(storyDir, () -> result[0] = chapterWorkBasis(storyDir));
        return result[0];
    }

    @Override
    public void writeJobStatus(Path storyDir, GenerationJob job) throws IOException {
        if (job == null) {
            return;
        }
        Path file = storyDir.resolve(StorageKeys.JOB_STATUS_FILE);
        // 先在同一把对象锁内取快照再写盘：chapterDurations 等由 worker 与 HTTP 线程并发改动，
        // fastjson 直接遍历可变 HashMap 会撞 ConcurrentModificationException，
        // 而调用方把写盘失败当 fail-soft 吞掉 → 终态/取消态静默丢失
        String json;
        synchronized (job) {
            json = JSON.toJSONString(job);
        }
        withStoryLock(storyDir, () -> writeStringAtomic(file, json));
    }

    @Override
    public GenerationJob readJobStatus(Path storyDir) {
        Path file = storyDir.resolve(StorageKeys.JOB_STATUS_FILE);
        if (!Files.exists(file)) {
            return null;
        }
        try {
            return JSON.parseObject(readFileOrThrow(file, "作业状态"), GenerationJob.class);
        } catch (Exception e) {
            // 观测性文件而非记忆文件：损坏不阻断续写（记忆类文件的 D4 硬失败不适用）
            log.warn("job-status.json 读取失败，忽略（该文件仅供人工查看崩溃前进度）", e);
            return null;
        }
    }

    @Override
    public Path resolveStoryDirectory(String storyDirName) throws IOException {
        return resolveStoryDirectory(storyDirName, false);
    }

    @Override
    public Path resolveStoryDirectoryForCheckpoint(String storyDirName) throws IOException {
        return resolveStoryDirectory(storyDirName, true);
    }

    private Path resolveStoryDirectory(String storyDirName, boolean allowPendingRestore) throws IOException {
        Path storyDir = resolveValidatedStoryDirectory(Paths.get(StorageKeys.WORKSPACE_DIR), storyDirName);
        if (!allowPendingRestore) {
            assertNoPendingCheckpointRestore(storyDir);
        }
        return storyDir;
    }

    /**
     * 校验并解析续写目录（包级可见供单测注入临时 workspace）：
     * 1) 目录名仅接受 yyyyMMdd-story-XXXX 单层格式（免疫 ../ 与绝对路径）；
     * 2) 目录必须存在；
     * 3) 真实路径（解析符号链接）必须仍位于 workspace 根下且为其直接子目录。
     * 校验通过后返回该 Path 对象，仓储所有读写都使用它
     */
    static Path resolveValidatedStoryDirectory(Path workspace, String storyDirName) throws IOException {
        if (storyDirName == null || storyDirName.isBlank()) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(), "续写失败：resumeStoryDir 为空");
        }
        if (!STORY_DIR_PATTERN.matcher(storyDirName).matches()) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(),
                    "续写失败：resumeStoryDir 格式非法（应为 yyyyMMdd-story-XXXX，如 20260902-story-0001）：" + storyDirName);
        }
        Path storyDir = workspace.resolve(storyDirName).normalize();
        if (!Files.isDirectory(storyDir)) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(),
                    "续写失败：故事目录不存在 " + storyDir.toAbsolutePath() + "，请检查 resumeStoryDir");
        }
        Path workspaceRoot = workspace.toRealPath();
        Path realStoryDir = storyDir.toRealPath();
        if (!realStoryDir.startsWith(workspaceRoot) || !realStoryDir.getParent().equals(workspaceRoot)) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(),
                    "续写失败：故事目录真实路径越出 workspace 边界（疑似符号链接）：" + storyDirName);
        }
        Files.createDirectories(storyDir.resolve(StorageKeys.MEMORY_DIR));
        return storyDir;
    }

    /**
     * 只读解析：与 {@link #resolveStoryDirectory} 同一套格式与越界校验，但不创建 memory 目录。
     * 维护类只读入口不应因为"看一眼"而在用户目录里留下空目录。
     */
    @Override
    public Path resolveStoryDirectoryReadOnly(String storyDirName) throws IOException {
        if (storyDirName == null || storyDirName.isBlank()) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(), "故事目录名为空");
        }
        if (!STORY_DIR_PATTERN.matcher(storyDirName).matches()) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(),
                    "故事目录名格式非法（应为 yyyyMMdd-story-XXXX）：" + storyDirName);
        }
        Path workspace = Paths.get(StorageKeys.WORKSPACE_DIR);
        Path storyDir = workspace.resolve(storyDirName).normalize();
        if (!Files.isDirectory(storyDir)) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(),
                    "故事目录不存在 " + storyDir.toAbsolutePath());
        }
        Path workspaceRoot = workspace.toRealPath();
        Path realStoryDir = storyDir.toRealPath();
        if (!realStoryDir.startsWith(workspaceRoot) || !realStoryDir.getParent().equals(workspaceRoot)) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(),
                    "故事目录真实路径越出 workspace 边界（疑似符号链接）：" + storyDirName);
        }
        assertNoPendingCheckpointRestore(storyDir);
        return storyDir;
    }

    @Override
    public String readLatestChapterContent(Path storyDir) throws IOException {
        Path chapterDir = storyDir.resolve(StorageKeys.CHAPTER_DIR);
        if (!Files.isDirectory(chapterDir)) {
            return null;
        }
        Path latestFile = null;
        int latestNo = 0;
        try (Stream<Path> stream = Files.list(chapterDir)) {
            for (Path file : stream.filter(Files::isRegularFile).toList()) {
                String name = file.getFileName().toString();
                if (!name.startsWith(StorageKeys.CHAPTER_FILE_PREFIX) || !name.endsWith(StorageKeys.CHAPTER_FILE_SUFFIX)) {
                    continue;
                }
                String noPart = name.substring(StorageKeys.CHAPTER_FILE_PREFIX.length(),
                        name.length() - StorageKeys.CHAPTER_FILE_SUFFIX.length());
                try {
                    int no = Integer.parseInt(noPart);
                    if (no > latestNo) {
                        latestNo = no;
                        latestFile = file;
                    }
                } catch (NumberFormatException ignored) {

                }
            }
        }
        return latestFile == null ? null : Files.readString(latestFile);
    }

    @Override
    public List<Integer> readChapterNumbers(Path storyDir) throws IOException {
        Path chapterDir = storyDir.resolve(StorageKeys.CHAPTER_DIR);
        if (!Files.isDirectory(chapterDir)) {
            return List.of();
        }
        List<Integer> numbers = new ArrayList<>();
        try (Stream<Path> stream = Files.list(chapterDir)) {
            for (Path file : stream.filter(Files::isRegularFile).toList()) {
                String name = file.getFileName().toString();
                if (!name.startsWith(StorageKeys.CHAPTER_FILE_PREFIX) || !name.endsWith(StorageKeys.CHAPTER_FILE_SUFFIX)) {
                    continue;
                }
                try {
                    numbers.add(Integer.parseInt(name.substring(StorageKeys.CHAPTER_FILE_PREFIX.length(),
                            name.length() - StorageKeys.CHAPTER_FILE_SUFFIX.length())));
                } catch (NumberFormatException ignored) {

                }
            }
        }
        numbers.sort(Integer::compareTo);
        return numbers;
    }

    @Override
    public void writeGenerationRecord(Path runDir, ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext) throws IOException {
        // input.json：整体原始数据（输入 + 模型原始返回），供复盘
        JSONObject input = new JSONObject();
        input.put("storyContextEntity", command.getStoryContextEntity());
        input.put("storyVO", command.getStoryVO());
        input.put("prompt", dynamicContext.getPrompt());
        input.put("rawResult", dynamicContext.getRawResult());

        // output-XXXX.json：每章拆开
        ChapterPlanAggregate chapterPlan = dynamicContext.getChapterPlanAggregate();
        withStoryLock(runDir, () -> {
            writeStringAtomic(runDir.resolve(StorageKeys.INPUT_FILE), input.toJSONString());
            if (chapterPlan != null && chapterPlan.getChapters() != null) {
                for (ChapterPlanItemEntity item : chapterPlan.getChapters()) {
                    String fileName = String.format("%s%04d%s", StorageKeys.OUTPUT_FILE_PREFIX, item.getChapterNo(), StorageKeys.OUTPUT_FILE_SUFFIX);
                    writeStringAtomic(runDir.resolve(fileName), JSON.toJSONString(item));
                }
            }
        });
    }

    @Override
    public List<StorySummary> listStories() throws IOException {
        return listStories(Paths.get(StorageKeys.WORKSPACE_DIR));
    }

    static List<StorySummary> listStories(Path workspace) throws IOException {
        if (!Files.isDirectory(workspace)) {
            return List.of();
        }
        List<StorySummary> result = new ArrayList<>();
        try (Stream<Path> stream = Files.list(workspace)) {
            for (Path dir : stream.filter(Files::isDirectory).toList()) {
                String name = dir.getFileName().toString();
                if (!STORY_DIR_PATTERN.matcher(name).matches()) {
                    continue;
                }
                String title = readBibleTitle(dir);
                int chapterCount = countChapterFiles(dir);
                long lastModified = readLastModifiedMs(dir);
                result.add(new StorySummary(name, title, chapterCount, lastModified));
            }
        }
        result.sort((a, b) -> b.storyDirName().compareTo(a.storyDirName()));
        return result;
    }

    private static String readBibleTitle(Path storyDir) {
        Path bible = storyDir.resolve(StorageKeys.STORY_BIBLE_FILE);
        if (!Files.exists(bible)) {
            return storyDir.getFileName().toString();
        }
        try {
            String firstLine = Files.readString(bible).lines().findFirst().orElse("");
            if (firstLine.startsWith("小说名称:")) {
                String title = firstLine.substring("小说名称:".length()).trim();
                return title.isEmpty() ? storyDir.getFileName().toString() : title;
            }
            if (firstLine.startsWith("小说名称：")) {
                String title = firstLine.substring("小说名称：".length()).trim();
                return title.isEmpty() ? storyDir.getFileName().toString() : title;
            }
            return storyDir.getFileName().toString();
        } catch (IOException e) {
            log.warn("story-bible.txt 读取失败，使用目录名作为标题：{}", e.getMessage());
            return storyDir.getFileName().toString();
        }
    }

    private static int countChapterFiles(Path storyDir) {
        Path chapterDir = storyDir.resolve(StorageKeys.CHAPTER_DIR);
        if (!Files.isDirectory(chapterDir)) {
            return 0;
        }
        try (Stream<Path> stream = Files.list(chapterDir)) {
            return (int) stream.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(n -> n.startsWith(StorageKeys.CHAPTER_FILE_PREFIX) && n.endsWith(StorageKeys.CHAPTER_FILE_SUFFIX))
                    .count();
        } catch (IOException e) {
            log.warn("章节目录读取失败：{}", e.getMessage());
            return 0;
        }
    }

    private static long readLastModifiedMs(Path storyDir) {
        try {
            long latest = Files.getLastModifiedTime(storyDir).toMillis();
            try (Stream<Path> stream = Files.walk(storyDir, 3)) {
                for (Path f : stream.filter(Files::isRegularFile).toList()) {
                    long m = Files.getLastModifiedTime(f).toMillis();
                    if (m > latest) {
                        latest = m;
                    }
                }
            }
            return latest;
        } catch (IOException e) {
            return 0;
        }
    }

    @Override
    public ChapterContentEntity readChapter(Path storyDir, int chapterNo) throws IOException {
        String fileName = String.format("%s%04d%s", StorageKeys.CHAPTER_FILE_PREFIX, chapterNo, StorageKeys.CHAPTER_FILE_SUFFIX);
        Path file = storyDir.resolve(StorageKeys.CHAPTER_DIR).resolve(fileName);
        if (!Files.exists(file)) {
            return null;
        }
        String raw = Files.readString(file);
        String[] lines = raw.split("\n", 2);
        String firstLine = lines[0].trim();
        java.util.regex.Matcher matcher = CHAPTER_HEADER_PATTERN.matcher(firstLine);
        String title = "";
        String content = raw;
        if (matcher.matches()) {
            title = matcher.group(2) == null ? "" : matcher.group(2).trim();
            // 存量文件兼容：标题若以与章节号重复的"第N章"开头则剥除（模型输出标题自带前缀，落盘时又拼了一次）
            title = cn.novel.yonren.types.utils.ChapterTitleNormalizer.stripDuplicatePrefix(title, chapterNo);
            content = lines.length > 1 ? lines[1].stripLeading() : "";
        }
        ChapterContentEntity entity = new ChapterContentEntity();
        entity.setChapterNo(chapterNo);
        entity.setTitle(title);
        entity.setContent(content);
        return entity;
    }

    @Override
    public ChapterPlanItemEntity readChapterPlanItem(Path storyDir, int chapterNo) throws IOException {
        Path archive = workFile(storyDir, archiveName(chapterNo));
        if (Files.exists(archive)) {
            var saved = JSON.parseObject(Files.readString(archive), ChapterCommitState.PlanArchive.class);
            if (saved == null || saved.plan() == null || !Objects.equals(saved.plan().getChapterNo(), chapterNo)) {
                throw new IOException("已提交计划归档损坏，第 " + chapterNo + " 章");
            }
            return saved.plan();
        }
        Path recordRoot = storyDir.resolve(StorageKeys.RECORD);
        if (!Files.isDirectory(recordRoot)) {
            return null;
        }
        String targetFileName = String.format("%s%04d%s", StorageKeys.OUTPUT_FILE_PREFIX, chapterNo, StorageKeys.OUTPUT_FILE_SUFFIX);
        Path bestMatch = null;
        String bestDirName = null;
        try (Stream<Path> stream = Files.list(recordRoot)) {
            List<Path> runDirs = stream.filter(Files::isDirectory).sorted().toList();
            for (Path runDir : runDirs) {
                Path candidate = runDir.resolve(targetFileName);
                if (Files.exists(candidate)) {
                    String dirName = runDir.getFileName().toString();
                    if (bestDirName == null || dirName.compareTo(bestDirName) > 0) {
                        bestDirName = dirName;
                        bestMatch = candidate;
                    }
                }
            }
        }
        if (bestMatch == null) {
            return null;
        }
        String json = Files.readString(bestMatch);
        return JSON.parseObject(json, ChapterPlanItemEntity.class);
    }

    /**
     * 读 JSON 数组记忆文件：不存在返回空列表；存在但读取/解析失败抛 AppException 硬失败。
     * 记忆是续写的唯一依据，静默降级为空等于整体丢失账本与伏笔账
     */
    private <T> List<T> readJsonArrayIfExists(Path file, Class<T> elementType, String label) {
        if (!Files.exists(file)) {
            return List.of();
        }
        String json = readFileOrThrow(file, label);
        List<T> parsed;
        try {
            parsed = JSON.parseArray(json, elementType);
        } catch (RuntimeException e) {
            throw corruptMemory(file, label, e);
        }
        if (parsed == null || parsed.stream().anyMatch(Objects::isNull)) {
            throw corruptMemory(file, label, null);
        }
        return parsed;
    }

    private String readFileOrThrow(Path file, String label) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(),
                    label + "文件读取失败（磁盘/权限问题）：" + file, e);
        }
    }

    private static AppException corruptMemory(Path file, String label, Throwable cause) {
        String msg = label + "文件损坏（JSON 解析失败）：" + file + "。请从备份恢复或人工修复后重试，禁止静默丢弃历史记忆";
        return cause == null
                ? new AppException(ResponseCode.UN_ERROR.getCode(), msg)
                : new AppException(ResponseCode.UN_ERROR.getCode(), msg, cause);
    }

    /**
     * 原子写：先写同目录隐藏临时文件再原子替换目标。中途崩溃只会留下可被下次写入覆盖的 .tmp 残片，
     * 目标文件永远不会处于半截状态；文件系统不支持原子移动时降级为普通替换移动
     */
    private void writeStringAtomic(Path file, String content) throws IOException {
        writeBytesAtomic(file, content.getBytes(StandardCharsets.UTF_8));
    }

    private void writeBytesAtomic(Path file, byte[] bytes) throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = file.getParent().resolve("." + file.getFileName().toString() + ".tmp");
        try {
            // 写完先 force 再 rename：否则掉电时可能“rename 已持久、数据页未落盘”，
            // 目标文件变成 0 字节——比半截 JSON 更难人工修复（读侧会硬失败阻断续写）
            try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                    tmp,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.WRITE,
                    java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {
                java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private void withStoryLock(Path storyDir, IoCheckedRunnable action) throws IOException {
        ReentrantLock lock = storyLocks.computeIfAbsent(
                storyDir.toAbsolutePath().normalize().toString(), key -> new ReentrantLock());
        lock.lock();
        try {
            action.run();
        } finally {
            lock.unlock();
        }
    }

    @FunctionalInterface
    private interface IoCheckedRunnable {
        void run() throws IOException;
    }

    /**
     * 共享故事锁：供同包的侧车仓储（品质问题、作者维护）复用同一把锁。
     *
     * <p>侧车与正文写入必须串行：两边各自持有一份陈旧依据写回同一目录时，
     * 后写者会静默覆盖前者的状态。锁按故事目录归一化路径登记，跨仓储实例一致。
     */
    static <T> T withSharedStoryLock(Path storyDir, CheckedSupplier<T> action) throws Exception {
        ReentrantLock lock = STORY_LOCKS.computeIfAbsent(
                storyDir.toAbsolutePath().normalize().toString(), key -> new ReentrantLock());
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    /** 共享锁的静态表：实例方法 {@link #withStoryLock} 与本方法必须命中同一把锁。 */
    private static final ConcurrentHashMap<String, ReentrantLock> STORY_LOCKS = new ConcurrentHashMap<>();

    @FunctionalInterface
    interface CheckedSupplier<T> {
        T get() throws Exception;
    }

    private String quote(String value) {
        if (value == null) {
            return "\"\"";
        }
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "").replace("\n", "\\n") + "\"";
    }

    @Override
    public List<CheckpointEntity> listCheckpoints(Path storyDir) throws IOException {
        Path dir = checkpointRoot(storyDir);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        List<CheckpointEntity> result = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            for (Path cp : stream.filter(Files::isDirectory).toList()) {
                Path meta = cp.resolve(StorageKeys.CHECKPOINT_META_FILE);
                if (!Files.exists(meta)) {
                    continue; // 半成品目录（创建未完成的检查点），跳过而非硬失败
                }
                CheckpointEntity entity = readCheckpointObject(meta);
                if (entity != null) {
                    result.add(entity);
                }
            }
        }
        result.sort((a, b) -> Integer.compare(a.getVersionNo(), b.getVersionNo()));
        return result;
    }

    @Override
    public CheckpointEntity readCheckpoint(Path storyDir, String checkpointId) throws IOException {
        Path meta = checkpointDirOf(storyDir, checkpointId).resolve(StorageKeys.CHECKPOINT_META_FILE);
        if (!Files.exists(meta)) {
            return null;
        }
        return readCheckpointObject(meta);
    }

    @Override
    public String snapshotCheckpoint(Path storyDir, CheckpointType type, String name) throws IOException {
        if (type == CheckpointType.MANUAL && (name == null || name.isBlank())) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(), "手动快照必须提供命名词（name）");
        }
        final String[] idHolder = new String[1];
        final int[] countHolder = new int[1];
        withStoryLock(storyDir, () -> {
            recoverChapterCommitLocked(storyDir);
            assertNoPendingAuthoringCommit(storyDir);
            List<Integer> chapterNumbers = readChapterNumbers(storyDir);
            int chapterCount = chapterNumbers.isEmpty() ? 0 : chapterNumbers.get(chapterNumbers.size() - 1);
            List<Path> sources = collectSnapshotSources(storyDir, chapterCount);
            List<String> manifest = sources.stream()
                    .map(p -> storyDir.relativize(p).toString().replace('\\', '/'))
                    .sorted().toList();

            int versionNo = nextVersionNo(storyDir);
            String id = "cp-" + System.currentTimeMillis() + "-" + String.format("%04d", versionNo);
            Path cpDir = checkpointDirOf(storyDir, id);
            Path snapshotDir = cpDir.resolve(StorageKeys.CHECKPOINT_SNAPSHOT_DIR);

            CheckpointEntity meta = CheckpointEntity.builder()
                    .checkpointId(id)
                    .versionNo(versionNo)
                    .name(type == CheckpointType.MANUAL ? name : "auto-" + versionNo)
                    .type(type)
                    .chapterCount(chapterCount)
                    .filesManifest(manifest)
                    .createdAtMs(System.currentTimeMillis())
                    .isCurrent(false)
                    .build();

            // 静态拷贝（非原子替换）：快照是独立副本，目录新建无并发覆盖
            Files.createDirectories(snapshotDir);
            for (Path source : sources) {
                Path dst = snapshotDir.resolve(storyDir.relativize(source));
                Files.createDirectories(dst.getParent());
                Files.copy(source, dst, StandardCopyOption.REPLACE_EXISTING);
            }
            writeStringAtomic(cpDir.resolve(StorageKeys.CHECKPOINT_META_FILE), JSON.toJSONString(meta));

            pruneCheckpointsLocked(storyDir);
            idHolder[0] = id;
            countHolder[0] = chapterCount;
        });
        log.info("已创建检查点 {}（{}，至第 {} 章）", idHolder[0], type, countHolder[0]);
        return idHolder[0];
    }

    @Override
    public void restoreCheckpoint(Path storyDir, String checkpointId) throws IOException {
        withStoryLock(storyDir, () -> {
            Path journal = storyDir.resolve(StorageKeys.CHECKPOINT_RESTORE_FILE);
            String pending = readPendingCheckpointRestore(storyDir);
            boolean retry = pending != null;
            if (retry && !pending.equals(checkpointId)) {
                throw new AppException(ResponseCode.ACTIVE_JOB_CONFLICT.getCode(),
                        "上一次回滚尚未完成，请重试同一个检查点");
            }
            Path story = storyDir.toRealPath();
            Path checkpoint = checkpointDirOf(story, checkpointId);
            Path metaPath = checkpoint.resolve(StorageKeys.CHECKPOINT_META_FILE);
            CheckpointEntity meta = Files.isRegularFile(metaPath) ? readCheckpointObject(metaPath) : null;
            if (meta == null) {
                throw new AppException(ResponseCode.UN_ERROR.getCode(), "检查点不存在或元数据损坏：" + checkpointId);
            }
            Path snapshot = checkpoint.resolve(StorageKeys.CHECKPOINT_SNAPSHOT_DIR);
            Set<Path> manifest = validateRestoreManifest(story, snapshot, meta);
            if (!retry) {
                recoverChapterCommitLocked(storyDir);
                recoverStoryAuthoringCommitLocked(storyDir);
            }
            // 旧提交的恢复可能增加正文，以恢复后的目录为准执行清理。
            List<Path> toRemove = new ArrayList<>(checkpointMemoryFiles(story));
            toRemove.addAll(checkpointChapters(story));
            for (Path file : toRemove) {
                assertCheckpointPath(story, file);
                if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(file)) {
                    throw new IOException("回滚目标不是普通文件：" + file);
                }
            }
            if (!retry) {
                // 失败时可用同一检查点重放，期间暂停故事正文的读写。
                writeStringAtomic(journal, checkpointId);
            }
            for (Path relative : manifest) {
                writeBytesAtomic(story.resolve(relative), Files.readAllBytes(snapshot.resolve(relative)));
            }
            for (Path existing : toRemove) {
                if (!manifest.contains(story.relativize(existing))) {
                    Files.deleteIfExists(existing);
                }
            }
            markCurrentCheckpoint(storyDir, checkpointId);
            Files.delete(journal);
            log.info("已回滚到检查点：{}（至第 {} 章）", checkpointId, meta.getChapterCount());
        });
    }

    @Override
    public String pendingCheckpointRestore(Path storyDir) throws IOException {
        return readPendingCheckpointRestore(storyDir);
    }

    private static String readPendingCheckpointRestore(Path storyDir) throws IOException {
        Path journal = storyDir.resolve(StorageKeys.CHECKPOINT_RESTORE_FILE);
        try {
            return Files.readString(journal);
        } catch (java.nio.file.NoSuchFileException e) {
            return null;
        }
    }

    private static void assertNoPendingCheckpointRestore(Path storyDir) throws IOException {
        String pending = readPendingCheckpointRestore(storyDir);
        if (pending != null) {
            throw new AppException(ResponseCode.CHECKPOINT_RESTORE_PENDING.getCode(),
                    "上一次回滚尚未完成，请在运行记录中重试检查点 " + pending);
        }
    }

    private Set<Path> validateRestoreManifest(Path story, Path snapshot, CheckpointEntity meta) throws IOException {
        if (meta.getFilesManifest() == null || !Files.isDirectory(snapshot)) {
            throw new IOException("检查点缺少清单或快照目录：" + meta.getCheckpointId());
        }
        Set<Path> managed = new java.util.HashSet<>(checkpointMemoryFiles(story));
        Set<Path> manifest = new java.util.LinkedHashSet<>();
        Path chapterDir = Path.of(StorageKeys.CHAPTER_DIR);
        assertCheckpointPath(story, story.resolve(chapterDir));
        assertCheckpointPath(story, story.resolve(StorageKeys.MEMORY_DIR));
        assertCheckpointPath(story, snapshot);
        int lastChapter = 0;
        for (String entry : meta.getFilesManifest()) {
            if (entry == null || entry.isBlank()) {
                throw new IOException("检查点清单包含空文件名");
            }
            Path relative = Path.of(entry);
            Path dst = story.resolve(relative);
            boolean chapter = chapterDir.equals(relative.getParent()) && checkpointChapterNumber(relative) > 0;
            boolean archive = Path.of(StorageKeys.MEMORY_DIR).equals(relative.getParent())
                    && ARCHIVE_FILE.matcher(relative.getFileName().toString()).matches();
            if (relative.isAbsolute() || !relative.equals(relative.normalize())
                    || (!chapter && !archive && !managed.contains(dst)) || !manifest.add(relative)) {
                throw new IOException("检查点清单包含不支持或重复的文件：" + entry);
            }
            if (chapter) {
                lastChapter = Math.max(lastChapter, checkpointChapterNumber(relative));
            }
            Path src = snapshot.resolve(relative);
            assertCheckpointPath(story, src);
            assertCheckpointPath(story, dst);
            if (!Files.isRegularFile(src, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(src)
                    || Files.exists(dst, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(dst)) {
                throw new IOException("检查点文件缺失、无法读取或目标无效：" + entry);
            }
        }
        if (lastChapter != meta.getChapterCount()) {
            throw new IOException("检查点的最后章号与文件清单不一致：" + meta.getCheckpointId());
        }
        assertCheckpointPath(story, snapshot.resolve(chapterDir));
        assertCheckpointPath(story, snapshot.resolve(StorageKeys.MEMORY_DIR));
        Set<Path> snapshotFiles = new java.util.HashSet<>();
        checkpointChapters(snapshot).forEach(path -> snapshotFiles.add(snapshot.relativize(path)));
        checkpointMemoryFiles(snapshot).stream()
                .filter(path -> Files.exists(path, LinkOption.NOFOLLOW_LINKS))
                .forEach(path -> snapshotFiles.add(snapshot.relativize(path)));
        if (!manifest.equals(snapshotFiles)) {
            throw new IOException("检查点清单与快照文件不一致：" + meta.getCheckpointId());
        }
        return manifest;
    }

    private static void assertCheckpointPath(Path story, Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        Path root = story.toAbsolutePath().normalize();
        if (!absolute.startsWith(root)) {
            throw new IOException("检查点文件越出故事目录：" + path);
        }
        for (Path candidate = absolute; !candidate.equals(root); candidate = candidate.getParent()) {
            if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS) && !candidate.toRealPath().equals(candidate)) {
                throw new IOException("检查点文件路径包含重定向：" + path);
            }
        }
    }

    @Override
    public void pruneCheckpoints(Path storyDir) throws IOException {
        withStoryLock(storyDir, () -> pruneCheckpointsLocked(storyDir));
    }

    private void pruneCheckpointsLocked(Path storyDir) throws IOException {
        List<CheckpointEntity> all = listCheckpoints(storyDir);
        if (all.size() <= CHECKPOINT_RETENTION) {
            return;
        }
        for (int i = 0; i + CHECKPOINT_RETENTION < all.size(); i++) {
            CheckpointEntity oldest = all.get(i);
            deleteRecursively(checkpointDirOf(storyDir, oldest.getCheckpointId()));
            log.info("检查点超过保留上限，回收最旧：{}（至第 {} 章）", oldest.getCheckpointId(), oldest.getChapterCount());
        }
    }

    private Path checkpointRoot(Path storyDir) {
        return storyDir.resolve(StorageKeys.MEMORY_DIR).resolve(StorageKeys.CHECKPOINT_DIR);
    }

    private Path checkpointDirOf(Path storyDir, String checkpointId) {
        // 与故事目录同款路径安全：checkpointId 直接来自 URL path，不校验就能用 ../ 越出检查点根，
        // 再借 manifest 的 Files.copy 控制落点。格式白名单已排除分隔符与点号，
        // 再做一次 normalize+startsWith 断言防御未来的格式变更
        if (checkpointId == null || !CHECKPOINT_ID_PATTERN.matcher(checkpointId).matches()) {
            throw new AppException(ResponseCode.ILLEGAL_PARAMETER.getCode(),
                    "检查点 ID 格式非法：" + checkpointId);
        }
        Path root = checkpointRoot(storyDir).toAbsolutePath().normalize();
        Path dir = root.resolve(checkpointId).normalize();
        if (!dir.startsWith(root)) {
            throw new AppException(ResponseCode.ILLEGAL_PARAMETER.getCode(),
                    "检查点 ID 越界：" + checkpointId);
        }
        return dir;
    }

    private int nextVersionNo(Path storyDir) throws IOException {
        int max = 0;
        Path root = checkpointRoot(storyDir);
        if (Files.isDirectory(root)) {
            try (Stream<Path> stream = Files.list(root)) {
                for (Path cp : stream.filter(Files::isDirectory).toList()) {
                    Path metaPath = cp.resolve(StorageKeys.CHECKPOINT_META_FILE);
                    if (Files.exists(metaPath)) {
                        CheckpointEntity entity = readCheckpointObject(metaPath);
                        if (entity != null && entity.getVersionNo() > max) {
                            max = entity.getVersionNo();
                        }
                    }
                }
            }
        }
        return max + 1;
    }

    private CheckpointEntity readCheckpointObject(Path metaPath) {
        String json = readFileOrThrow(metaPath, "检查点元数据");
        try {
            return JSON.parseObject(json, CheckpointEntity.class);
        } catch (RuntimeException e) {
            throw corruptMemory(metaPath, "检查点元数据", e);
        }
    }

    /** 快照与回滚共用文件清单。快照中缺席的受管理文件在回滚时移除。 */
    private static final Pattern ARCHIVE_FILE = Pattern.compile("committed-plan-[1-9][0-9]*[.]json");

    private List<Path> checkpointMemoryFiles(Path storyDir) throws IOException {
        Path memory = storyDir.resolve(StorageKeys.MEMORY_DIR);
        var files = new ArrayList<>(List.of(memory.resolve(StorageKeys.SUMMARIES_FILE),
                memory.resolve(StorageKeys.AUTHORING_CONTEXT_FILE),
                memory.resolve(StorageKeys.CHARACTER_EXECUTION_FILE),
                pendingChapterEditFile(storyDir),
                workFile(storyDir, StorageKeys.CHAPTER_WORK_EPOCH_FILE),
                workFile(storyDir, StorageKeys.CHAPTER_ACCEPTANCES_FILE),
                memory.resolve(StorageKeys.CONSISTENCY_INDEX_FILE),
                memory.resolve(StorageKeys.ROLLING_OUTLINE_FILE),
                memory.resolve(StorageKeys.VOLUME_FILE),
                memory.resolve(StorageKeys.QUALITY_DEBT_FILE),
                memory.resolve(StorageKeys.QUALITY_ISSUE_ACTIONS_FILE),
                memory.resolve(StorageKeys.FORESHADOW_SETTLEMENT_FILE),
                memory.resolve(StorageKeys.FORESHADOW_SCHEDULE_FILE),
                memory.resolve(StorageKeys.STYLE_STAT_FILE),
                memory.resolve(StorageKeys.STYLE_FINGERPRINT_FILE),
                storyDir.resolve(StorageKeys.STORY_BIBLE_FILE)));
        if (Files.isDirectory(memory, LinkOption.NOFOLLOW_LINKS)) {
            try (var entries = Files.list(memory)) {
                entries.filter(p -> ARCHIVE_FILE.matcher(p.getFileName().toString()).matches())
                        .sorted().forEach(files::add);
            }
        }
        return files;
    }

    private List<Path> checkpointChapters(Path storyDir) throws IOException {
        Path chapterDir = storyDir.resolve(StorageKeys.CHAPTER_DIR);
        if (!Files.isDirectory(chapterDir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(chapterDir)) {
            return stream.filter(path -> checkpointChapterNumber(path) > 0).toList();
        }
    }

    private static int checkpointChapterNumber(Path path) {
        String name = path.getFileName().toString();
        if (!name.startsWith(StorageKeys.CHAPTER_FILE_PREFIX) || !name.endsWith(StorageKeys.CHAPTER_FILE_SUFFIX)) {
            return -1;
        }
        String number = name.substring(StorageKeys.CHAPTER_FILE_PREFIX.length(),
                name.length() - StorageKeys.CHAPTER_FILE_SUFFIX.length());
        try {
            return Integer.parseInt(number);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private List<Path> collectSnapshotSources(Path storyDir, int chapterCount) throws IOException {
        List<Path> sources = new ArrayList<>();
        for (Path chapter : checkpointChapters(storyDir)) {
            if (checkpointChapterNumber(chapter) <= chapterCount && Files.isRegularFile(chapter)) {
                sources.add(chapter);
            }
        }
        checkpointMemoryFiles(storyDir).stream().filter(Files::isRegularFile).forEach(sources::add);
        return sources;
    }

    private void markCurrentCheckpoint(Path storyDir, String currentId) throws IOException {
        List<CheckpointEntity> all = listCheckpoints(storyDir);
        for (CheckpointEntity cp : all) {
            boolean current = currentId.equals(cp.getCheckpointId());
            if (cp.isCurrent() == current) {
                continue;
            }
            cp.setCurrent(current);
            Path metaPath = checkpointDirOf(storyDir, cp.getCheckpointId()).resolve(StorageKeys.CHECKPOINT_META_FILE);
            writeStringAtomic(metaPath, JSON.toJSONString(cp));
        }
    }

    private void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(dir)) {
            for (Path p : stream.sorted((a, b) -> -a.compareTo(b)).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    @Override
    public void deleteStory(Path storyDir) throws IOException {
        // 持每故事锁：删除与逐章落盘是互斥的，不持锁会删到一半时写操作又建出新文件
        withStoryLock(storyDir, () -> deleteRecursively(storyDir));
        log.info("故事目录已删除：{}", storyDir.getFileName());
    }
}
