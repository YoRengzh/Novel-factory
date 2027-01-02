package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.adapter.llm.EmbeddingGateway;
import cn.novel.yonren.domain.novel.adapter.repository.VectorStore;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSplitter;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.LedgerEntry;
import cn.novel.yonren.domain.novel.model.valobj.ScoredVectorPoint;
import cn.novel.yonren.domain.novel.model.valobj.StoredPoint;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.VectorPoint;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.config.StoryMemoryProperties;
import cn.novel.yonren.types.enums.ResponseCode;
import cn.novel.yonren.types.exception.AppException;
import cn.novel.yonren.types.utils.StoryBibleParser;
import cn.novel.yonren.domain.novel.service.armory.LlmRuntimeConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 故事记忆层：二期（跨章剧情记忆）与三期（人物/世界观记忆）共用一套向量通道。
 * 每章检查点把本章摘要、最新三账本条目、story-bible 幂等写入集合 novel-memory-{故事目录名}；
 * 五期扩展：worldId 合法时 bible 点另写 novel-world-{worldId}（仅 bible 共享，chapter/ledger 故事私有）。
 * 写新章 / 规划批次前按相关性检索唤醒久远记忆，由 ChapterMemoryService 渲染进记忆前缀。
 * 相关性门控（minScore）+ 字符预算（maxRecallChars）贯彻反注水原则；
 * 检索链路失败语义：**瞬时失败先做有界重试**（限流/5xx/网络 IO/向量库调用异常，
 * 上限见 retrieve-max-attempts），重试耗尽或确定性失败（欠费/鉴权/参数/未配置）仍终止作业——
 * llm 降级与静默跳过的质量不可接受（静默跳过会让整批在无记忆前缀下跑完，产出上看不出来）；
 * 仅索引写入路径保持 fail-soft 告警（失败点可由下次幂等写入补齐）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StoryMemoryService {

    public static final String KIND_CHAPTER = "chapter";
    public static final String KIND_LEDGER = "ledger";
    public static final String KIND_BIBLE = "bible";
    public static final String KIND_VOLUME = "volume";
    /** 小幕正文段落级语义窗口点：供三路混合检索的向量通道按段号召回并回原文核实，与旧摘要/账本点隔离。 */
    public static final String KIND_MINIARC_PASSAGE = "miniarc_passage";

    /** 回滚对账只管这三类点；同集合里的卷方向点（volume）由卷生成路径维护，不参与对账也不被删 */
    private static final Set<String> MANAGED_KINDS = Set.of(KIND_CHAPTER, KIND_LEDGER, KIND_BIBLE);

    private static final int EMBED_BATCH = 10;
    private static final Pattern WORLD_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_-]{0,62}$");

    /**
     * 运行时嵌入覆盖（设置页「向量检索分区」）：索引签名必须按**生效配置**计算。
     * 若只读 yml 静态值，用户换 embedding 模型后签名不变 → 重建守卫静默失效：
     * 维度不同则每章先付费重嵌全量记忆再在 ensureCollection 失败（永久空召回），
     * 维度相同则把两套不可比的向量空间混进同一集合。
     * 字段注入而非构造器参数：不改变既有构造签名（大量单测直接 new）。
     */
    @Autowired(required = false)
    private LlmRuntimeConfig llmRuntimeConfig;

    @Autowired(required = false)
    private cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository storyRepository;

    /**
     * 检索查询串安全上限（字符）：查询只需主题相关性，不需要全文保真。
     * 无界查询（如规划查询拼入整个 storyContext）会被 embedding 供应商按参数错误拒绝
     * （智谱 400/1210），导致该路检索静默失效（fail-soft 跳过、唤醒恒为 0）——
     * 在网关入口统一截断兜底，任何查询构造方超长都不再致命
     */
    private static final int MAX_QUERY_CHARS = 1200;
    /** buildPlanQuery 内 storyContext 贡献段截断（预留任务/目标段预算） */
    private static final int PLAN_QUERY_CONTEXT_CHARS = 500;
    /** buildPlanQuery 内阶段任务拼接段截断 */
    private static final int PLAN_QUERY_TASKS_CHARS = 400;

    /**
     * 单个记忆点的目标字符数：按句边界切块，
     * 避免整章或整份设定占满召回预算，并减少无关内容一同进入前缀。
     */
    private static final int MEM_CHUNK_CHARS = 600;

    /** 切块标记：与"点边界"相关（只用于拼接时的自然断句），不计入语义 */
    private static final String CHUNK_SEPARATORS = "。！？；\n";

    /**
     * 记忆索引模式版本：**任何改变"点如何切分 / 键如何生成"的改动都必须递增**。
     * 递增后旧集合会被整集合重建——否则旧键的残留点与旧粒度的点会同时命中，前缀里出现重复内容。
     */
    private static final int MEMORY_SCHEMA_VERSION = 2;

    /** 索引元数据（记录集合里的向量出自哪个 embedding 模型 + 哪版切分方案） */
    private static final String INDEX_META_FILE = "embedding-index-meta.json";

    private final EmbeddingGateway embeddingGateway;
    private final VectorStore vectorStore;
    private final ChapterMemoryService chapterMemoryService;
    private final StoryMemoryProperties properties;
    private final java.util.concurrent.ConcurrentHashMap<String, Object> worldLocks = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 相关性唤醒命中条目：text 为注入原文（已过 minScore 门控与字符预算）。
     *
     * <p>source 记录这条记忆来自哪一类、哪一章（章节类才有），用于去重与归因：
     * 同一个旧事件的多个切块不应各占一份预算，排查"为什么召回了这条"时也不必再解析正文前缀。
     * 旧两参构造保留，source 为空表示来源未知。
     */
    public record RecallHit(String text, double score, String kind, Integer chapterNo) {
        public RecallHit(String text, double score) {
            this(text, score, null, null);
        }
    }

    /** 待写入点：stableKey 生成稳定点 id，text 用于向量化，payload 携带展示元数据 */
    private record MemText(String stableKey, String text, Map<String, String> payload) {
    }

    /** 集合维护的只读成本与来源版本，不暴露文本或向量。 */
    public record IndexPreview(String collection, int pointCount, long embeddingChars, int embeddingBatches,
                               String sourceVersion) {
    }

    public static final class CollectionPlan {
        private final IndexPreview preview;
        private final List<MemText> texts;
        private final EmbeddingGateway.EmbeddingSession session;
        private final Path storyDir;
        private final String indexSignature;
        private final String bibleHash;

        private CollectionPlan(IndexPreview preview, List<MemText> texts, EmbeddingGateway.EmbeddingSession session,
                               Path storyDir, String indexSignature, String bibleHash) {
            this.preview = preview;
            this.texts = List.copyOf(texts);
            this.session = session;
            this.storyDir = storyDir;
            this.indexSignature = indexSignature;
            this.bibleHash = bibleHash;
        }

        public IndexPreview preview() { return preview; }
    }

    public CollectionPlan prepareStoryCollection(StoryVO.Module module, Path storyDir,
                                                 List<ChapterSummaryEntity> summaries, List<VolumeBlueprintEntity> volumes) {
        return prepareStoryCollection(module, storyDir, summaries, volumes, null);
    }

    /** 只按正式摘要、设定和卷蓝图重建该书，不从旧向量 payload 恢复污染内容。 */
    public CollectionPlan prepareStoryCollection(StoryVO.Module module, Path storyDir,
                                                 List<ChapterSummaryEntity> summaries, List<VolumeBlueprintEntity> volumes,
                                                 EmbeddingGateway.EmbeddingSession frozenSession) {
        Objects.requireNonNull(storyDir, "story directory");
        List<MemText> texts = new ArrayList<>();
        for (ChapterSummaryEntity summary : Objects.requireNonNull(summaries, "chapter summaries")) {
            if (summary == null || summary.getChapterNo() == null || summary.getChapterNo() <= 0) {
                throw new IllegalStateException("正式章节摘要缺少有效章号，不能重建集合");
            }
            texts.addAll(chapterTexts(storyDir, summary));
        }
        appendLedgerTexts(storyDir, texts, summaries, null);
        String bible = readBibleForMaintenance(storyDir);
        texts.addAll(bibleTexts(storyDir, bible));
        for (VolumeBlueprintEntity volume : Objects.requireNonNull(volumes, "volume blueprints")) {
            if (volume == null || volume.getVolumeNo() == null || volume.getVolumeNo() <= 0) {
                throw new IllegalStateException("卷蓝图缺少有效卷号，不能重建集合");
            }
            texts.add(volumeText(storyDir, volume));
        }
        return collectionPlan(module, collectionOf(storyDir), texts, storyDir, bible, frozenSession);
    }

    public CollectionPlan prepareWorldCollection(StoryVO.Module module, String worldId, List<Path> storyDirs,
                                                 EmbeddingGateway.EmbeddingSession frozenSession) {
        if (!isValidWorldId(worldId)) throw new IllegalArgumentException("共享世界标识不合法");
        List<MemText> texts = new ArrayList<>();
        for (Path storyDir : Objects.requireNonNull(storyDirs, "world stories")) {
            texts.addAll(worldBibleTexts(storyDir, worldId, readBibleForMaintenance(storyDir)));
        }
        return collectionPlan(module, worldCollectionOf(module, worldId), texts, null, null, frozenSession);
    }

    private CollectionPlan collectionPlan(StoryVO.Module module, String collection, List<MemText> sourceTexts,
                                           Path storyDir, String bible, EmbeddingGateway.EmbeddingSession frozenSession) {
        Set<String> ids = new HashSet<>();
        List<MemText> texts = sourceTexts.stream().map(text -> {
            if (StringUtils.isBlank(text.text()) || !ids.add(stableId(text.stableKey()))) {
                throw new IllegalStateException("重建文本为空或集合点标识重复");
            }
            return new MemText(text.stableKey(), text.text(), Map.copyOf(text.payload()));
        }).toList();
        EmbeddingGateway.EmbeddingSession session = frozenSession;
        if (!texts.isEmpty() && session == null) session = embeddingGateway.session(module);
        if (!texts.isEmpty() && (session == null || StringUtils.isBlank(session.signature()))) {
            throw new IllegalStateException("无法冻结向量接入，不能重建集合");
        }
        StringBuilder source = new StringBuilder(collection).append('|').append(MEMORY_SCHEMA_VERSION);
        for (MemText text : texts) {
            source.append('|').append(text.stableKey()).append('|').append(text.text())
                    .append('|').append(new java.util.TreeMap<>(text.payload()));
        }
        source.append('|').append(session == null ? "" : session.signature())
                .append('|').append(session == null ? "" : session.dimensions());
        String version;
        try {
            version = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(source.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("缺少 SHA-256", e);
        }
        long chars = texts.stream().mapToLong(text -> text.text().length()).sum();
        return new CollectionPlan(new IndexPreview(collection, texts.size(), chars, (texts.size() + EMBED_BATCH - 1) / EMBED_BATCH,
                version), texts, session, storyDir, indexSignature(module), bibleHash(bible));
    }

    /** 管理专用严格写入：向量全部校验成功才替换目标集合，失败不吞掉，也不连带清共享世界。 */
    public void rebuildCollection(CollectionPlan plan) {
        Objects.requireNonNull(plan, "collection plan");
        String collection = plan.preview.collection();
        List<VectorPoint> points = new ArrayList<>();
        Integer dimensions = plan.session == null ? null : plan.session.dimensions();
        checkDimensions(collection, vectorStore.collectionDimensions(collection), dimensions);
        for (int start = 0; start < plan.texts.size(); start += EMBED_BATCH) {
            List<MemText> batch = plan.texts.subList(start, Math.min(start + EMBED_BATCH, plan.texts.size()));
            List<float[]> vectors = plan.session.embed(batch.stream().map(MemText::text).toList());
            if (vectors == null || vectors.size() != batch.size()) throw new IllegalStateException("向量数量与重建文本不匹配");
            for (int index = 0; index < batch.size(); index++) {
                float[] vector = vectors.get(index);
                if (vector == null || vector.length == 0) throw new IllegalStateException("重建返回空向量");
                if (dimensions == null) dimensions = vector.length;
                if (vector.length != dimensions) throw new IllegalStateException("重建返回向量维度不一致");
                for (float value : vector) if (!Float.isFinite(value)) throw new IllegalStateException("重建返回非法向量数值");
                MemText text = batch.get(index);
                points.add(VectorPoint.builder().id(stableId(text.stableKey())).vector(vector.clone()).payload(text.payload()).build());
            }
        }
        Integer existingDimensions = vectorStore.collectionDimensions(collection);
        checkDimensions(collection, existingDimensions, dimensions);
        vectorStore.dropCollection(collection);
        Integer verifiedDimensions = points.isEmpty() ? existingDimensions : dimensions;
        if (verifiedDimensions != null) {
            vectorStore.ensureCollection(collection, verifiedDimensions);
        }
        if (!points.isEmpty()) {
            vectorStore.upsert(collection, points);
        }
        List<StoredPoint> stored = vectorStore.listPoints(collection);
        Map<String, String> expected = new HashMap<>();
        for (VectorPoint point : points) expected.put(point.getId(), point.getPayload().get("text"));
        if (vectorStore.count(collection) != points.size() || stored.size() != points.size()
                || stored.stream().map(StoredPoint::getId).distinct().count() != points.size()
                || stored.stream().anyMatch(point -> !expected.containsKey(point.getId())
                    || !Objects.equals(expected.get(point.getId()), point.getText()))) {
            throw new IllegalStateException("集合重建后的点集对账失败");
        }
        if (plan.storyDir != null) writeMaintenanceMeta(plan);
    }

    /** 删除索引不删除原文；保留待补偿标记，后续章节写入需补齐历史而非只写最新章。 */
    public void markCollectionDeleted(StoryVO.Module module, Path storyDir) {
        CollectionPlan marker = new CollectionPlan(new IndexPreview(collectionOf(storyDir), 0, 0, 0, "deleted"),
                List.of(), null, storyDir, indexSignature(module), bibleHash(readBibleForMaintenance(storyDir)));
        writeMaintenanceMeta(marker, true);
    }

    private void writeMaintenanceMeta(CollectionPlan plan) {
        writeMaintenanceMeta(plan, false);
    }

    private void writeMaintenanceMeta(CollectionPlan plan, boolean dirty) {
        Path memory = plan.storyDir.resolve("memory");
        Path file = memory.resolve(INDEX_META_FILE);
        com.alibaba.fastjson2.JSONObject prev = readIndexMeta(plan.storyDir);
        Path temporary = null;
        try {
            if (Files.isSymbolicLink(memory) || Files.isSymbolicLink(file)) throw new IOException("索引元数据路径不能为符号链接");
            Files.createDirectories(memory);
            temporary = Files.createTempFile(memory, "embedding-index-", ".tmp");
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("signature", plan.indexSignature);
            meta.put("schemaVersion", MEMORY_SCHEMA_VERSION);
            meta.put("bibleHash", plan.bibleHash);
            meta.put("dirty", dirty);
            meta.put("sourceVersion", plan.preview.sourceVersion());
            if (prev != null && prev.getString("worldCollection") != null) {
                meta.put("worldCollection", prev.getString("worldCollection"));
            }
            Files.writeString(temporary, com.alibaba.fastjson2.JSON.toJSONString(meta), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException fallback) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IllegalStateException("集合已写入但索引元数据保存失败，请重新核对", e);
        } finally {
            if (temporary != null) {
                try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
            }
        }
    }

    private String readBibleForMaintenance(Path storyDir) {
        Path file = storyDir.resolve("story-bible.txt");
        if (Files.isSymbolicLink(file)) throw new IllegalStateException("设定来源不能为符号链接");
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            return Files.readString(file, StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            throw new IllegalStateException("设定来源读取失败，不能重建集合", e);
        }
    }

    /**
     * 每章检查点调用（便捷入口）：取 summaries 最后一章的 chapterNo 委托给 indexChapter。
     * worldId 从外部传入——null 或非法时跳过世界集合操作，行为与二期三期完全一致。
     */
    public void indexAfterChapter(StoryVO.Module module, Path storyDir,
                                  List<ChapterSummaryEntity> summaries, String worldId) {
        if (summaries == null || summaries.isEmpty()) {
            return;
        }
        indexChapter(module, storyDir, summaries, summaries.get(summaries.size() - 1).getChapterNo(), worldId);
    }

    /**
     * 核心索引方法：幂等写入指定章的摘要点 + **本章动过的**账本条目 + 设定点（bible 变更时才写）到故事集合；
     * worldId 合法时 bible 点另写世界集合（novel-world-{worldId}）。
     * 失败仅告警——向量通道不可用不影响章节生成与落盘。
     *
     * 为什么账本可以只写"本章动过的条目"（而非旧实现的每章全量重写）：账本合并语义保证
     * {@code lastChapterNo} 每次提及都刷新，所以任一时刻每个条目的点都恰好在它"最后一次被提及"
     * 的那一章被写过；而状态只会在被提及时变化，故"本章没提及"的条目其已存点仍是最新状态。
     * 这个增量把每章写入从"全量账本 + 设定（百章规模已 228 点）"降到"本章点 + 少数变动条目"。
     *
     * 安全性依赖两件事，都在下面显式处理：上次写入失败（脏标记）→ 对全部章节点、账本和设定
     * 做差异补偿，只重嵌缺失或文本变化的点；bible 被作者改过（指纹不符）→ 本次补写设定点。
     * 故事集合及适用的世界集合全部补写成功后才清除脏标记，读取现状失败则保留脏标记待下次重试。
     */
    /** 鉴权失败（401/403）熔断表：键为当前 embedding 端点+密钥哈希+模型签名，配置变更或手动重建时自动解除。 */
    private final java.util.concurrent.ConcurrentHashMap<String, Boolean> authBrokenSignatures =
            new java.util.concurrent.ConcurrentHashMap<>();

    public void indexChapter(StoryVO.Module module, Path storyDir,
                             List<ChapterSummaryEntity> summaries, int chapterNo, String worldId) {
        if (!enabled(module, storyDir) || summaries == null || summaries.isEmpty()) {
            return;
        }
        String normalizedWorldId = normalizeWorldId(worldId);
        StoryVO.Module resolved = effectiveEmbeddingModule(module);
        String authSig = embeddingAuthSignature(resolved);
        if (authBrokenSignatures.containsKey(authSig)) {
            markIndexDirtyKeepingSignature(storyDir);
            return;
        }
        try {
            String signature = resolvedIndexSignature(resolved);
            if (needsRebuild(signature, storyDir, summaries)) {
                if (!rebuildResolved(resolved, signature, storyDir, summaries, normalizedWorldId)) {
                    markIndexDirtyKeepingSignature(storyDir);
                }
                return;
            }

            ChapterSummaryEntity target = null;
            for (ChapterSummaryEntity s : summaries) {
                if (s.getChapterNo() == chapterNo) {
                    target = s;
                    break;
                }
            }
            if (target == null) {
                return;
            }

            boolean fullRepair = indexDirty(storyDir);
            boolean bibleChanged = fullRepair || bibleIndexOutdated(storyDir);
            String storyCollection = collectionOf(storyDir);
            List<StoredPoint> stored = bibleChanged || fullRepair ? vectorStore.listPoints(storyCollection) : List.of();
            String bibleContent = (bibleChanged || fullRepair) ? readBibleForMaintenance(storyDir) : null;
            List<MemText> currentBible = bibleChanged ? bibleTexts(storyDir, bibleContent) : List.of();
            List<MemText> storyTexts;
            if (fullRepair) {
                storyTexts = changedTexts(storyTexts(storyDir, summaries, bibleContent, true), stored);
            } else {
                storyTexts = new ArrayList<>(chapterTexts(storyDir, target));
                appendLedgerTexts(storyDir, storyTexts, summaries, chapterNo);
                storyTexts.addAll(bibleChanged ? changedTexts(currentBible, stored) : currentBible);
            }
            embedAndUpsert(resolved, storyTexts, storyCollection);
            if (bibleChanged) {
                deleteObsoleteBible(storyCollection, null, stored, currentBible);
            }

            String worldCollection = normalizedWorldId != null ? worldCollectionOfResolved(resolved, normalizedWorldId) : null;
            String prevWorldCollection = recordedWorldCollection(storyDir);
            if (prevWorldCollection != null && !isSameWorldIdCollection(prevWorldCollection, normalizedWorldId)) {
                cleanupPreviousWorldStoryPoints(prevWorldCollection, storyDir.getFileName().toString());
            }
            if (worldCollection != null && (bibleChanged || !worldCollection.equals(prevWorldCollection))) {
                reconcileWorld(resolved, storyDir, normalizedWorldId, worldCollection);
            }
            if (fullRepair) {
                log.info("故事记忆差异补偿完成（第 {} 章）", chapterNo);
            }
            writeMetaRecord(storyDir, signature, false, worldCollection);
        } catch (Exception e) {
            markIndexDirtyKeepingSignature(storyDir);
            if (e instanceof EmbeddingAuthFailure) {
                if (authBrokenSignatures.putIfAbsent(authSig, Boolean.TRUE) == null) {
                    log.warn("Embedding 鉴权失败（401/403），已熔断当前配置的自动向量索引，修复密钥或手动重建后自动恢复：{}",
                            e.getMessage());
                }
                return;
            }
            log.warn("故事记忆索引失败，已跳过（不阻塞生成；已标记待补偿）：{}", e.getMessage());
        }
    }

    public void rebuild(StoryVO.Module module, Path storyDir,
                        List<ChapterSummaryEntity> summaries, String worldId) {
        if (!enabled(module, storyDir) || summaries == null || summaries.isEmpty()) {
            return;
        }
        StoryVO.Module resolved = effectiveEmbeddingModule(module);
        authBrokenSignatures.remove(embeddingAuthSignature(resolved));
        rebuildResolved(resolved, resolvedIndexSignature(resolved), storyDir, summaries, normalizeWorldId(worldId));
    }

    private boolean rebuildResolved(StoryVO.Module resolved, String signature, Path storyDir,
                                    List<ChapterSummaryEntity> summaries, String normalizedWorldId) {
        try {
            String collection = collectionOf(storyDir);
            Integer existingDimensions = vectorStore.collectionDimensions(collection);
            checkDimensions(collection, existingDimensions, configuredDimensions(resolved));
            List<MemText> texts = new ArrayList<>();
            for (ChapterSummaryEntity summary : summaries) {
                if (summary == null || summary.getChapterNo() == null) {
                    continue;
                }
                texts.addAll(chapterTexts(storyDir, summary));
            }
            appendLedgerTexts(storyDir, texts, summaries, null);
            texts.addAll(bibleTexts(storyDir));
            appendVolumeTexts(storyDir, texts);
            List<VectorPoint> points = embedPoints(resolved, texts);
            existingDimensions = vectorStore.collectionDimensions(collection);
            checkDimensions(collection, existingDimensions, pointDimensions(points));
            vectorStore.clear(collection);
            if (points.isEmpty() && existingDimensions != null) {
                vectorStore.ensureCollection(collection, existingDimensions);
            }
            upsertPoints(collection, points);

            String worldCollection = normalizedWorldId != null ? worldCollectionOfResolved(resolved, normalizedWorldId) : null;
            String prevWorldCollection = recordedWorldCollection(storyDir);
            if (prevWorldCollection != null && !isSameWorldIdCollection(prevWorldCollection, normalizedWorldId)) {
                cleanupPreviousWorldStoryPoints(prevWorldCollection, storyDir.getFileName().toString());
            }
            try {
                if (worldCollection != null) {
                    reconcileWorld(resolved, storyDir, normalizedWorldId, worldCollection);
                }
                writeMetaRecord(storyDir, signature, false, worldCollection);
            } catch (Exception e) {
                // 本书集合已成功迁移至新签名，提交新签名+dirty=true；沿用原 worldCollection 以触发下章补偿。
                writeMetaRecord(storyDir, signature, true, prevWorldCollection);
                log.warn("共享世界索引迁移失败，下章补偿：{}", e.getMessage());
            }
            log.info("故事记忆整集合重建完成（embedding 模型或切分方案已变更）：{} 点 → {}",
                    texts.size(), collection);
            return true;
        } catch (Exception e) {
            if (e instanceof EmbeddingAuthFailure) {
                String authSig = embeddingAuthSignature(resolved);
                if (authBrokenSignatures.putIfAbsent(authSig, Boolean.TRUE) == null) {
                    log.warn("Embedding 鉴权失败（401/403），已熔断当前配置的自动向量索引，修复密钥或手动重建后自动恢复：{}",
                            e.getMessage());
                }
                return false;
            }
            log.warn("故事记忆整集合重建未完成：{}", e.getMessage());
            return false;
        }
    }

    private static String embeddingAuthSignature(StoryVO.Module resolved) {
        StoryVO.Module.EmbeddingApi api = resolved == null ? null : resolved.getEmbeddingApi();
        String baseUrl = api == null ? "" : StringUtils.trimToEmpty(api.getBaseUrl());
        String key = api == null ? "" : StringUtils.trimToEmpty(api.getApiKey());
        String model = api == null ? "" : StringUtils.trimToEmpty(api.getModel());
        return baseUrl + "|" + Integer.toHexString(key.hashCode()) + "|" + model;
    }

    // 只有嵌入请求本身的鉴权失败才能熔断该配置。向量库和本地校验也可能报 401/403。
    private List<float[]> embedForMemory(StoryVO.Module resolved, List<String> texts) {
        try {
            return embeddingGateway.embedResolved(resolved, texts);
        } catch (RuntimeException e) {
            if (isEmbeddingAuthFailure(e)) throw new EmbeddingAuthFailure(e);
            throw e;
        }
    }

    private static final class EmbeddingAuthFailure extends RuntimeException {
        EmbeddingAuthFailure(RuntimeException cause) {
            super(cause.getMessage(), cause);
        }
    }

    // Spring AI 有时只保留 “401 - ...” 等文本。集合名、请求编号和向量维度都可能包含相同数字。
    private static final Pattern EMBEDDING_AUTH_MESSAGE = Pattern.compile(
            "^\\s*(?:401|403)(?:\\s*$|\\s*[-:]|\\s+forbidden\\b)"
                    + "|\\b(?:http(?:/\\d(?:\\.\\d)?)?|status(?:\\s*code)?)\\s*[:=]?\\s*(?:401|403)\\b"
                    + "|\\b(?:invalid_api_key|incorrect api key|unauthorized|authentication[ _](?:failed|error|required))\\b",
            Pattern.CASE_INSENSITIVE);

    static boolean isEmbeddingAuthFailure(Throwable error) {
        boolean matched = false;
        int depth = 0;
        for (Throwable t = error; t != null && depth++ < 8; t = t.getCause()) {
            if (t instanceof RestClientResponseException response) {
                int status = response.getStatusCode().value();
                return status == 401 || status == 403;
            }
            String message = t.getMessage();
            if (message != null && EMBEDDING_AUTH_MESSAGE.matcher(message).find()) matched = true;
        }
        return matched;
    }

    private boolean needsRebuild(String actual, Path storyDir, List<ChapterSummaryEntity> summaries) {
        String recorded = readIndexSignature(storyDir);
        if (recorded == null) {
            if (summaries.isEmpty()) {
                return false;
            }
            if (summaries.size() > 1) {
                return true;
            }
            try {
                return vectorStore.count(collectionOf(storyDir)) > 0;
            } catch (Exception e) {
                return false;
            }
        }
        return !recorded.equals(actual);
    }

    /** 生效的嵌入配置：叠加设置页运行时覆盖；单测直构（未注入）时原样返回 */
    private StoryVO.Module effectiveEmbeddingModule(StoryVO.Module module) {
        return llmRuntimeConfig == null || module == null ? module : llmRuntimeConfig.applyEmbedding(module);
    }

    private static Integer configuredDimensions(StoryVO.Module resolved) {
        return resolved == null || resolved.getEmbeddingApi() == null ? null : resolved.getEmbeddingApi().getDimensions();
    }

    private static Integer pointDimensions(List<VectorPoint> points) {
        return points.isEmpty() ? null : points.get(0).getVector().length;
    }

    private static void checkDimensions(String collection, Integer existing, Integer incoming) {
        if (existing != null && incoming != null && !existing.equals(incoming)) {
            throw new IllegalStateException("向量集合 " + collection + " 已固定为 " + existing
                    + " 维，当前为 " + incoming + " 维。请恢复为 " + existing + " 维后重试");
        }
    }

    private static void checkEmbeddingOutput(Integer configured, int actual) {
        if (configured != null && actual != configured) {
            throw new IllegalStateException("当前 embedding 配置为 " + configured + " 维，实际返回 " + actual + " 维");
        }
    }

    /** 索引签名 = 切分方案版本 + 规范化端点/路径 + 生效模型 + 显式维度；任一变化都必须重嵌 */
    private String indexSignature(StoryVO.Module rawModule) {
        return resolvedIndexSignature(effectiveEmbeddingModule(rawModule));
    }

    private String resolvedIndexSignature(StoryVO.Module module) {
        StoryVO.Module.EmbeddingApi api = module == null ? null : module.getEmbeddingApi();
        return MEMORY_SCHEMA_VERSION + "|"
                + (api == null ? "" : normalizeBaseUrl(api.getBaseUrl())) + "|"
                + (api == null ? "" : nullToBlank(api.getEmbeddingsPath()).trim()) + "|"
                + (api == null ? "" : nullToBlank(api.getModel()).trim()) + "|"
                + (api == null || api.getDimensions() == null ? "" : api.getDimensions());
    }

    /** 索引元数据：签名 + 切分方案版本 + bible 指纹 + 脏标记；读不出按"缺失"处理（保守重建） */
    private com.alibaba.fastjson2.JSONObject readIndexMeta(Path storyDir) {
        Path file = storyDir.resolve("memory").resolve(INDEX_META_FILE);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return com.alibaba.fastjson2.JSON.parseObject(Files.readString(file));
        } catch (Exception e) {
            // 元数据坏了按"缺失"处理（保守重建），不让它成为阻断点
            return null;
        }
    }

    private String readIndexSignature(Path storyDir) {
        com.alibaba.fastjson2.JSONObject meta = readIndexMeta(storyDir);
        return meta == null ? null : meta.getString("signature");
    }

    /**
     * 增量维护的两个前置判断（读元数据，不做任何 IO 写）：
     *
     * bible 指纹不一致 = 作者改过设定（bible 是作者所有物，程序只在首建时写）→ 本次要补设定点；
     * 换模型/换切分由 {@link #needsRebuild} 单独负责。
     *
     * 脏标记 = 上次索引写入失败了。增量写入只写"本章动过的条目"，若把上次失败缺失的点留在那儿，
     * 没有任何后续动作会补它（旧实现每章全量重写，天然自愈）——所以这里必须显式记住失败，
     * 下一次写入退化为全量补偿。
     */
    private boolean bibleIndexOutdated(Path storyDir) {
        com.alibaba.fastjson2.JSONObject meta = readIndexMeta(storyDir);
        String recorded = meta == null ? null : meta.getString("bibleHash");
        return !Objects.equals(recorded, bibleHash(readBibleContent(storyDir)));
    }

    private boolean indexDirty(Path storyDir) {
        com.alibaba.fastjson2.JSONObject meta = readIndexMeta(storyDir);
        // 旧版仅索引卷时曾写入 dirty=false，未写 bibleHash。首次章节检查点仍应补齐历史。
        return meta != null && (meta.getBooleanValue("dirty")
                || (meta.getString("signature") != null && meta.getString("bibleHash") == null));
    }

    private String recordedWorldCollection(Path storyDir) {
        var meta = readIndexMeta(storyDir);
        return meta == null ? null : meta.getString("worldCollection");
    }

    /** bible 内容指纹：只用于判断设定点是否要重嵌，非安全用途；算法缺失时退化为长度+hashCode（只会多写不会少写） */
    static String bibleHash(String content) {
        if (StringUtils.isBlank(content)) {
            return "";
        }
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(content.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return content.length() + "-" + content.hashCode();
        }
    }

    /** 索引写入失败时仅置 dirty=true 并保留原有已确认签名，避免误提交未迁移的新签名导致永久死锁。 */
    private void markIndexDirtyKeepingSignature(Path storyDir) {
        com.alibaba.fastjson2.JSONObject prev = readIndexMeta(storyDir);
        String signature = prev == null ? null : prev.getString("signature");
        String worldCollection = prev == null ? null : prev.getString("worldCollection");
        writeMetaRecord(storyDir, signature, true, worldCollection);
    }

    /** 管理页删除活跃世界集合后清除关联小说上的旧世界指针（不动签名），使下次写作补建。 */
    public void markWorldCollectionDeleted(Path storyDir, String droppedWorldCollection) {
        if (storyDir == null) return;
        com.alibaba.fastjson2.JSONObject prev = readIndexMeta(storyDir);
        if (prev == null) return;
        String recorded = prev.getString("worldCollection");
        if (recorded != null && (droppedWorldCollection == null || droppedWorldCollection.equals(recorded))) {
            writeMetaRecord(storyDir, prev.getString("signature"), prev.getBooleanValue("dirty"), null);
        }
    }

    private void writeMetaRecord(Path storyDir, String signature, boolean dirty, String worldCollection) {
        writeMetaRecord(storyDir, signature, dirty, worldCollection, bibleHash(readBibleContent(storyDir)));
    }

    private void writeMetaRecord(Path storyDir, String signature, boolean dirty, String worldCollection, String bibleHash) {
        Path temporary = null;
        try {
            Path dir = storyDir.resolve("memory");
            Path file = dir.resolve(INDEX_META_FILE);
            Files.createDirectories(dir);
            Map<String, Object> meta = new LinkedHashMap<>();
            if (signature != null) meta.put("signature", signature);
            meta.put("schemaVersion", MEMORY_SCHEMA_VERSION);
            if (bibleHash != null) meta.put("bibleHash", bibleHash);
            meta.put("dirty", dirty);
            meta.put("worldCollection", worldCollection);
            temporary = Files.createTempFile(dir, "embedding-index-", ".tmp");
            Files.writeString(temporary, com.alibaba.fastjson2.JSON.toJSONString(meta), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException fallback) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            log.warn("索引元数据写入失败（下次可能触发一次多余的重建）：{}", e.getMessage());
        } finally {
            if (temporary != null) {
                try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
            }
        }
    }

    /**
     * 卷蓝图幂等索引入向量记忆（kind=VOLUME）：卷生成时调用一次，作全书长期锚的"方向增益"。
     * 文本 = 卷名/卷主旨/承转合/结束条件/卷级伏笔；供后续弧/卷生成按语义召回早期卷方向。
     * 与检查点索引同集合、同幂等语义（stableId = {storyId}-vol-{volumeNo}）。
     * 失败仅告警——方向是增益通道，不可用不影响生成
     */
    public void indexVolume(StoryVO.Module module, Path storyDir, VolumeBlueprintEntity volume) {
        if (!enabled(module, storyDir) || volume == null) {
            return;
        }
        try {
            String collection = collectionOf(storyDir);
            var meta = readIndexMeta(storyDir);
            StoryVO.Module resolved = effectiveEmbeddingModule(module);
            String signature = resolvedIndexSignature(resolved);
            String previousSignature = meta == null ? null : meta.getString("signature");
            if (previousSignature != null && !previousSignature.equals(signature)) {
                checkDimensions(collection, vectorStore.collectionDimensions(collection), configuredDimensions(resolved));
                // 卷蓝图随生成检查点持久化，迁移时会与章节一起重新向量化。
                return;
            }
            boolean wasEmpty = false;
            if (meta == null) {
                try {
                    wasEmpty = vectorStore.count(collection) == 0;
                } catch (Exception ignored) {
                    wasEmpty = false;
                }
            }
            embedAndUpsert(resolved, List.of(volumeText(storyDir, volume)), collection);
            if (wasEmpty && readIndexMeta(storyDir) == null) {
                // 签名只确认向量空间。章、账本和设定由下一次章节检查点差异补齐。
                writeMetaRecord(storyDir, signature, true, null, null);
            }
        } catch (Exception e) {
            log.warn("卷向量索引失败，已跳过（不阻塞生成）：{}", e.getMessage());
        }
    }

    private MemText volumeText(Path storyDir, VolumeBlueprintEntity volume) {
        String storyId = storyDir.getFileName().toString();
        StringBuilder text = new StringBuilder();
        text.append("第").append(volume.getVolumeNo()).append("卷《")
                .append(nullToBlank(volume.getTitle())).append("》：").append(nullToBlank(volume.getThemeShift()));
        if (volume.getBeats() != null && !volume.getBeats().isEmpty()) text.append("\n承转合：").append(String.join("；", volume.getBeats()));
        if (volume.getVolumeExitConditions() != null && !volume.getVolumeExitConditions().isEmpty()) {
            text.append("\n卷结束条件：").append(String.join("；", volume.getVolumeExitConditions()));
        }
        if (volume.getSeeds() != null && !volume.getSeeds().isEmpty()) text.append("\n卷级伏笔：").append(String.join("；", volume.getSeeds()));
        Map<String, String> payload = new HashMap<>();
        payload.put("kind", KIND_VOLUME);
        payload.put("storyId", storyId);
        payload.put("volumeNo", String.valueOf(volume.getVolumeNo()));
        payload.put("title", nullToBlank(volume.getTitle()));
        payload.put("text", text.toString());
        return new MemText(storyId + "#volume#" + volume.getVolumeNo(), text.toString(), payload);
    }

    /**
     * 回滚后的索引对账：让集合内容与回滚后的故事状态一致，**只动该动的点**。
     *
     * 退化路径两条，都保留旧语义：签名不符（换模型/换切分）走 {@link #rebuild} 整集合重建（含 world）；
     * 读不回现状（向量库抖动/集合结构异常）走整集合重写。world 集合多故事共享且 bible 不受回滚影响，刻意不动。
     *
     * 结果点集与"整集合重写"完全一致（同一批稳定 id + 同一批文本），差别只在省掉了没变的那些重嵌。
     * 写入后按集合实际点数做一次机械核对并留痕，避免"少写/漏删"静默通过。
     */
    public void rebuildIndex(StoryVO.Module module, Path storyDir,
                             List<ChapterSummaryEntity> summaries, String worldId) {
        if (enabled(module, storyDir)) {
            reconcileIndex(effectiveEmbeddingModule(module), storyDir, summaries, worldId);
        }
    }

    /** 编辑回流需要区分成功/未配置与真正的向量失败，以决定能否清待办。 */
    public boolean rebuildIndexForEdit(StoryVO.Module module, Path storyDir,
                                       List<ChapterSummaryEntity> summaries, String worldId) {
        if (!enabled(module, storyDir)) return true;
        try {
            StoryVO.Module resolved = effectiveEmbeddingModule(module);
            var api = resolved == null ? null : resolved.getEmbeddingApi();
            if (api == null || missingEmbeddingValue(api.getBaseUrl()) || missingEmbeddingValue(api.getModel())
                    || missingEmbeddingValue(api.getApiKey())) {
                return true;
            }
            return reconcileIndex(resolved, storyDir, summaries, worldId);
        } catch (RuntimeException e) {
            log.warn("编辑回流向量对账未完成：{}", e.getMessage());
            return false;
        }
    }

    private static boolean missingEmbeddingValue(String value) {
        return value == null || value.isBlank();
    }

    private boolean reconcileIndex(StoryVO.Module resolved, Path storyDir,
                                   List<ChapterSummaryEntity> summaries, String worldId) {
        String normalizedWorldId = normalizeWorldId(worldId);
        List<ChapterSummaryEntity> snapshot = summaries == null ? List.of() : summaries;
        String signature = resolvedIndexSignature(resolved);
        String storyCollection = collectionOf(storyDir);
        Integer existingDimensions;
        try {
            existingDimensions = vectorStore.collectionDimensions(storyCollection);
            checkDimensions(storyCollection, existingDimensions, configuredDimensions(resolved));
        } catch (Exception e) {
            log.warn("向量索引无法确认维度，保留原有集合：{}", e.getMessage());
            return false;
        }
        if (needsRebuild(signature, storyDir, snapshot)) {
            if (snapshot.isEmpty()) {
                return fullRewrite(resolved, signature, storyDir, storyCollection,
                        storyTexts(storyDir, snapshot, readBibleContent(storyDir), false), normalizedWorldId);
            }
            return rebuildResolved(resolved, signature, storyDir, snapshot, normalizedWorldId) && !indexDirty(storyDir);
        }
        String bibleContent = readBibleContent(storyDir);
        List<MemText> desired = storyTexts(storyDir, snapshot, bibleContent, false);
        List<StoredPoint> stored;
        try {
            stored = vectorStore.listPoints(storyCollection);
        } catch (Exception e) {
            log.warn("回滚索引对账失败（读不回集合现状），退化为整集合重写：{}", e.getMessage());
            return fullRewrite(resolved, signature, storyDir, storyCollection, desired, normalizedWorldId);
        }
        Set<String> storedIds = stored.stream().map(StoredPoint::getId).collect(Collectors.toSet());
        Set<String> desiredIds = desired.stream().map(t -> stableId(t.stableKey())).collect(Collectors.toSet());
        List<MemText> toWrite = changedTexts(desired, stored);
        List<String> toDelete = stored.stream()
                .filter(p -> MANAGED_KINDS.contains(p.getKind()) && !desiredIds.contains(p.getId()))
                .map(StoredPoint::getId)
                .toList();
        try {
            List<VectorPoint> points = embedPoints(resolved, toWrite);
            checkDimensions(storyCollection, existingDimensions, pointDimensions(points));
            if (!toDelete.isEmpty()) {
                vectorStore.delete(storyCollection, toDelete);
            }
            upsertPoints(storyCollection, points);
            String prevWorld = recordedWorldCollection(storyDir);
            String worldCollection = normalizedWorldId != null ? worldCollectionOfResolved(resolved, normalizedWorldId) : null;
            if (prevWorld != null && !isSameWorldIdCollection(prevWorld, normalizedWorldId)) {
                cleanupPreviousWorldStoryPoints(prevWorld, storyDir.getFileName().toString());
            }
            if (worldCollection != null && (bibleIndexOutdated(storyDir) || !worldCollection.equals(prevWorld))) {
                reconcileWorld(resolved, storyDir, normalizedWorldId, worldCollection);
            }
            writeMetaRecord(storyDir, signature, false, worldCollection);
            long managedStored = stored.stream()
                    .filter(p -> MANAGED_KINDS.contains(p.getKind()))
                    .count();
            long newlyInserted = toWrite.stream()
                    .filter(t -> !storedIds.contains(stableId(t.stableKey())))
                    .count();
            long actualManaged = managedStored - toDelete.size() + newlyInserted;
            long totalInCollection = vectorStore.count(storyCollection);
            log.info("回滚索引对账完成：{}（{} 章，应有受管点 {}，实际受管点 {}，集合总点数 {}，改写 {}，删除 {}）",
                    storyCollection, snapshot.size(), desiredIds.size(), actualManaged,
                    totalInCollection, toWrite.size(), toDelete.size());
            if (actualManaged != desiredIds.size()) {
                log.warn("回滚索引对账后受管点数不符（应 {} 实际 {}）：{} 可能有漏写/漏删，建议核对",
                        desiredIds.size(), actualManaged, storyCollection);
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("向量索引对账失败（集合可能仍含旧点，记忆召回暂不可信）：{}", e.getMessage());
            return false;
        }
    }

    /** 整集合重写：清空 + 全量写入 + 落元数据（对账不可用时的退化路径，语义与旧实现一致） */
    private boolean fullRewrite(StoryVO.Module resolved, String signature, Path storyDir, String collection,
                                List<MemText> texts, String normalizedWorldId) {
        try {
            List<VectorPoint> points = embedPoints(resolved, texts);
            Integer existingDimensions = vectorStore.collectionDimensions(collection);
            checkDimensions(collection, existingDimensions, configuredDimensions(resolved));
            checkDimensions(collection, existingDimensions, pointDimensions(points));
            vectorStore.clear(collection);
            if (points.isEmpty() && existingDimensions != null) {
                vectorStore.ensureCollection(collection, existingDimensions);
            }
            upsertPoints(collection, points);
            String worldCollection = normalizedWorldId != null ? worldCollectionOfResolved(resolved, normalizedWorldId) : null;
            if (worldCollection != null) {
                reconcileWorld(resolved, storyDir, normalizedWorldId, worldCollection);
            }
            writeMetaRecord(storyDir, signature, false, worldCollection);
            log.info("回滚向量整集合重写完成：{}（{} 点）", collection, texts.size());
            return true;
        } catch (Exception e) {
            log.warn("回滚向量整集合重写未完成：{}", e.getMessage());
            return false;
        }
    }

    /**
     * **删除该故事独占的记忆集合**（故事库删除操作的一部分）：{@code novel-memory-<故事目录名>}。
     *
     * 为什么必须删：向量集合不随故事目录一起消失——它是 Qdrant 里的独立存储。
     * 只删目录会留下孤儿集合长期占用向量库空间（每故事数百点），这是"删除故事释放内存"漏掉的一半。
     *
     * 为什么不删世界观集合：{@code novel-world-<worldId>} 是**同世界多故事共享**的
     * （同一世界观的设定点以 {@code worldId#storyId#bible} 为稳定键写入），整集合清空会误伤
     * 该世界观下其它故事的召回。清本故事的 bible 点需要按 payload 过滤删点，属另一件事。
     *
     * fail-soft：向量库不可用（Qdrant 未启动）/清理失败只 WARN 不抛出——删目录是主操作，
     * 向量残留不该阻断它（与 {@code CheckpointService} 回滚后重建索引的"不阻塞"约定一致）。
     * 集合不存在时 {@code clear} 是静默 no-op，重复删除安全。
     */
    public void deleteStoryMemory(Path storyDir) {
        if (storyDir == null) {
            return;
        }
        String collection = collectionOf(storyDir);
        try {
            vectorStore.clear(collection);
            log.info("故事记忆集合已删除：{}", collection);
        } catch (Exception e) {
            log.warn("故事记忆集合删除失败（已跳过，不影响目录删除；集合 {} 可能残留）：{}",
                    collection, e.getMessage());
        }
    }

    public void deleteStoryFromWorld(StoryVO.Module module, Path storyDir, String worldId) {
        String normalizedWorldId = normalizeWorldId(worldId);
        if (storyDir == null || normalizedWorldId == null) {
            return;
        }
        String storyId = storyDir.getFileName().toString();
        cleanupPreviousWorldStoryPoints(worldCollectionOf(module, normalizedWorldId), storyId);
    }

    private void cleanupPreviousWorldStoryPoints(String worldCollection, String storyId) {
        if (StringUtils.isBlank(worldCollection) || StringUtils.isBlank(storyId)) return;
        try {
            List<StoredPoint> stored = vectorStore.listPoints(worldCollection);
            deleteObsoleteBible(worldCollection, storyId, stored, List.of());
        } catch (Exception e) {
            log.warn("清理旧世界集合 {} 中故事 {} 的设定点失败（不影响主流程）：{}", worldCollection, storyId, e.getMessage());
        }
    }

    private boolean isSameWorldIdCollection(String collectionName, String worldId) {
        if (collectionName == null || worldId == null) return false;
        String prefix = properties.getWorldCollectionPrefix() + "-";
        if (!collectionName.startsWith(prefix)) return false;
        String rest = collectionName.substring(prefix.length());
        int spaceIdx = rest.indexOf(".e-");
        String existingWorldId = spaceIdx > 0 ? rest.substring(0, spaceIdx) : rest;
        return worldId.equals(existingWorldId);
    }

    /** 先补写新设定（含缺失的同世界其他成员），再删除同书过期点。新向量空间从成员的原始设定建立。 */
    private void reconcileWorld(StoryVO.Module module, Path storyDir, String worldId,
                                String collection) throws Exception {
        Object lock = worldLocks.computeIfAbsent(collection, ignored -> new Object());
        synchronized (lock) {
            List<StoredPoint> stored = vectorStore.listPoints(collection);
            String storyId = storyDir.getFileName().toString();
            Set<String> presentStories = stored.stream()
                    .map(StoredPoint::getStoryId)
                    .filter(StringUtils::isNotBlank)
                    .collect(Collectors.toSet());
            List<MemText> desired = new ArrayList<>(
                    worldBibleTexts(storyDir, worldId, readBibleForMaintenance(storyDir)));
            if (storyRepository != null) {
                for (var book : storyRepository.listStories()) {
                    if (book == null || storyId.equals(book.storyDirName())) continue;
                    if (!stored.isEmpty() && presentStories.contains(book.storyDirName())) continue;
                    try {
                        Path member = storyRepository.resolveStoryDirectoryReadOnly(book.storyDirName());
                        String bible = readBibleForMaintenance(member);
                        if (worldId.equals(normalizeWorldId(StoryBibleParser.parse(bible).worldId()))) {
                            desired.addAll(worldBibleTexts(member, worldId, bible));
                        }
                    } catch (Exception e) {
                        log.warn("读取同世界书 {} 设定失败，已隔离跳过：{}", book.storyDirName(), e.getMessage());
                    }
                }
            }
            embedAndUpsert(module, changedTexts(desired, stored), collection);
            deleteObsoleteBible(collection, storyId, stored, desired);
        }
    }

    private void deleteObsoleteBible(String collection, String storyId, List<StoredPoint> stored, List<MemText> desired) {
        if (stored.isEmpty()) return;
        Set<String> desiredIds = desired.stream().map(t -> stableId(t.stableKey())).collect(Collectors.toSet());
        List<String> obsolete = stored.stream()
                .filter(point -> KIND_BIBLE.equals(point.getKind())
                        && (storyId == null || storyId.equals(point.getStoryId())))
                .map(StoredPoint::getId)
                .filter(id -> !desiredIds.contains(id))
                .toList();
        if (!obsolete.isEmpty()) {
            vectorStore.delete(collection, obsolete);
        }
    }

    /** 回滚对账与失败补偿共用：只重嵌缺失或文本已变化的点，不删除集合中的其它点。 */
    private List<MemText> changedTexts(List<MemText> desired, List<StoredPoint> stored) {
        Map<String, String> storedText = new HashMap<>();
        for (StoredPoint point : stored) {
            storedText.put(point.getId(), point.getText());
        }
        return desired.stream()
                .filter(t -> !t.text().equals(storedText.get(stableId(t.stableKey()))))
                .toList();
    }

    private List<MemText> storyTexts(Path storyDir, List<ChapterSummaryEntity> summaries,
                                     String bibleContent, boolean includeVolumes) {
        List<MemText> texts = new ArrayList<>();
        for (ChapterSummaryEntity s : summaries) {
            if (s != null && s.getChapterNo() != null) {
                texts.addAll(chapterTexts(storyDir, s));
            }
        }
        appendLedgerTexts(storyDir, texts, summaries, null);
        texts.addAll(bibleTexts(storyDir, bibleContent));
        if (includeVolumes) {
            appendVolumeTexts(storyDir, texts);
        }
        return texts;
    }

    private void appendVolumeTexts(Path storyDir, List<MemText> texts) {
        if (storyRepository == null) return;
        try {
            List<VolumeBlueprintEntity> volumes = storyRepository.readVolumes(storyDir);
            if (volumes != null) {
                for (VolumeBlueprintEntity vol : volumes) {
                    if (vol != null && vol.getVolumeNo() != null) {
                        texts.add(volumeText(storyDir, vol));
                    }
                }
            }
        } catch (Exception e) {
            log.debug("读取卷蓝图失败，跳过：{}", e.getMessage());
        }
    }

    /**
     * 检索"卷方向增益"：专用入口，只召回 kind=VOLUME 的记忆点。
     * 用于弧/卷生成时按当前弧意图语义召回早期卷的卷主旨/承转合/承诺，补足长期方向
     */
    public List<RecallHit> retrieveDirections(StoryVO.Module module, Path storyDir,
                                              String queryText, String worldId) {
        return retrieveWithOutcome(module, storyDir, queryText, null, worldId, KIND_VOLUME).hits();
    }

    /**
     * 写新章 / 规划前调用：按相关性检索久远记忆。失败或关闭时返回空列表（调用方跳过渲染）。
     * worldId 合法时额外检索世界集合，两路合并按 score 降序 + text 去重，共用 maxRecallChars 预算。
     *
     * @param minChapterNo 章节类命中仅保留 chapterNo < minChapterNo 的点（近期窗口章节已在
     *                     【前章剧情摘要】直给，防重复注入）；null 或非章节类命中不过滤
     */
    public List<RecallHit> retrieve(StoryVO.Module module, Path storyDir,
                                    String queryText, Integer minChapterNo, String worldId) {
        return retrieveWithOutcome(module, storyDir, queryText, minChapterNo, worldId).hits();
    }

    /**
     * 带**降级状态**的检索重载
     *
     * 存在的理由：降级与"真无命中"返回的命中表**完全一样**（都是空表），调用方据此区分不了，
     * 于是"本批有几章是在无记忆前缀下裸跑的"只能靠人翻日志。调用方（ChapterWorker）把 degraded
     * 记到本章摘要的机械标记上，由体检汇总成指标——质量债是回灌给写手的"你上章犯的错"，
     * 基础设施抖动塞进去等于给模型下错误指令，故不走那条通道。
     */
    public RecallOutcome retrieveWithOutcome(StoryVO.Module module, Path storyDir,
                                             String queryText, Integer minChapterNo, String worldId) {
        return retrieveWithOutcome(module, storyDir, queryText, minChapterNo, worldId, null);
    }

    /** 检索结果 + 是否发生降级：{@code hits} 为空且 {@code degraded=true} 表示"这次没检索到"，而非"确实没有" */
    public record RecallOutcome(List<RecallHit> hits, boolean degraded) {
        /** 正常返回（含"关闭/空查询"与"确实无命中"）。工厂名不与组件访问器同名，避免与 {@code degraded()} 撞签名 */
        public static RecallOutcome of(List<RecallHit> hits) {
            return new RecallOutcome(hits, false);
        }

        /** 降级返回：链路失败，本次没有任何检索结果 */
        public static RecallOutcome degradedOutcome() {
            return new RecallOutcome(List.of(), true);
        }
    }

    /**
     * 检索（可指定 onlyKind 只召回某类记忆点：null=全部，VOLUME=卷方向）。
     * 其余语义与五参重载一致。
     *
     * 失败语义（ 统一为"降级留痕"）：瞬时失败先做有界重试（判定见
     * {@link #isRetryableRetrievalFailure}），
     * 重试耗尽或确定性失败（欠费/鉴权/参数/未配置）时**降级为空召回并 WARN 留痕**，不终止作业——
     * 记忆唤醒是增强件；主链路 LLM 调用的欠费/鉴权失败会自行暴露，检索层无需代劳终止。
     * 降级可 grep RECALL_DEGRADED 归因，与"降级必留痕"的既有口径一致（非静默）。
     * 作业取消（线程中断）不降级也不重试，立即上抛交由上层收敛
     */
    public RecallOutcome retrieveWithOutcome(StoryVO.Module module, Path storyDir,
                                             String queryText, Integer minChapterNo, String worldId, String onlyKind) {
        if (!enabled(module, storyDir) || StringUtils.isBlank(queryText)) {
            return RecallOutcome.of(List.of());
        }
        String normalizedWorldId = normalizeWorldId(worldId);
        String recordedSig = readIndexSignature(storyDir);
        StoryVO.Module resolved = effectiveEmbeddingModule(module);
        Integer configured = configuredDimensions(resolved);
        String actualSig = resolvedIndexSignature(resolved);
        if (recordedSig != null && !recordedSig.equals(actualSig)) {
            boolean migrated = false;
            if (storyRepository != null) {
                try {
                    List<ChapterSummaryEntity> existing = storyRepository.readChapterSummaries(storyDir);
                    if (existing != null && !existing.isEmpty()) {
                        migrated = rebuildResolved(resolved, actualSig, storyDir, existing, normalizedWorldId)
                                && actualSig.equals(readIndexSignature(storyDir));
                    }
                } catch (Exception e) {
                    log.warn("RECALL_DEGRADED 写前检测向量模型切换并重建失败：{}", e.getMessage());
                }
            }
            if (!migrated) {
                log.warn("RECALL_DEGRADED 向量签名已切换但尚未完成迁移（{} → {}），跳过跨空间检索",
                        recordedSig, actualSig);
                return RecallOutcome.degradedOutcome();
            }
        }
        java.util.Collection<String> kindFilter = onlyKind == null ? null : List.of(onlyKind);
        int searchLimit = minChapterNo == null ? properties.getTopK()
                : Math.min(properties.getTopK() * 3, Math.max(properties.getTopK(), 30));
        int attempts = Math.max(1, properties.getRetrieveMaxAttempts());
        Exception last = null;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                String boundedQuery = StringUtils.abbreviate(queryText.trim(), MAX_QUERY_CHARS);
                float[] queryVector = embeddingGateway.embedResolved(resolved, List.of(boundedQuery)).get(0);
                checkEmbeddingOutput(configured, queryVector.length);

                List<ScoredVectorPoint> storyHits = kindFilter == null
                        ? vectorStore.search(collectionOf(storyDir), queryVector, searchLimit)
                        : vectorStore.search(collectionOf(storyDir), queryVector, searchLimit, "kind", kindFilter);

                List<ScoredVectorPoint> worldHits = List.of();
                if (normalizedWorldId != null) {
                    try {
                        String worldCollection = worldCollectionOfResolved(resolved, normalizedWorldId);
                        worldHits = kindFilter == null
                                ? vectorStore.search(worldCollection, queryVector, searchLimit)
                                : vectorStore.search(worldCollection, queryVector, searchLimit,
                                        "kind", kindFilter);
                    } catch (Exception e) {
                        log.warn("世界集合检索失败，已跳过：{}", e.getMessage());
                    }
                }

                double effectiveWorldMinScore = properties.getWorldMinScore() != null
                        ? properties.getWorldMinScore() : properties.getMinScore();

                List<ScoredVectorPoint> merged = new ArrayList<>();
                for (ScoredVectorPoint hit : storyHits) {
                    if (hit.getScore() >= properties.getMinScore()) {
                        merged.add(hit);
                    }
                }
                for (ScoredVectorPoint hit : worldHits) {
                    if (hit.getScore() >= effectiveWorldMinScore) {
                        merged.add(hit);
                    }
                }
                merged.sort((a, b) -> Double.compare(b.getScore(), a.getScore()));

                List<RecallHit> result = new ArrayList<>();
                List<ChapterSummaryEntity> committed = storyRepository != null && merged.stream().anyMatch(hit ->
                        hit.getPayload() != null && isStoryFactHit(hit.getPayload().get("kind")))
                        ? committedSummaries(storyDir) : List.of();
                Map<Integer, ChapterManuscript> manuscripts = new HashMap<>();
                Set<String> seenTexts = new HashSet<>();
                // 同一章最多贡献两个切块：一章被切成多块时，高分块常是同一段剧情的不同片段，
                // 全收会让一章占满唤醒预算，把真正需要跨章召回的另一条挤掉。
                Map<Integer, Integer> chapterChunks = new HashMap<>();
                int maxChunksPerChapter = 2;
                int budget = 0;
                int maxChars = properties.getMaxRecallChars();
                // 单条上限 = 一个切块：正常记忆点本就 ≈MEM_CHUNK_CHARS 切块），
                // 只有非切块点（卷方向/存量点）会触发截断——防一条长命中独占整个唤醒预算
                int perHitChars = Math.min(MEM_CHUNK_CHARS, maxChars);
                for (ScoredVectorPoint hit : merged) {
                    Map<String, String> payload = hit.getPayload();
                    String text = payload == null ? null : payload.get("text");
                    if (StringUtils.isBlank(text)) {
                        continue;
                    }
                    if (onlyKind != null && !onlyKind.equals(payload.get("kind"))) {
                        continue;
                    }
                    if (minChapterNo != null && KIND_CHAPTER.equals(payload.get("kind"))
                            && isChapterNoAtLeast(payload, minChapterNo)) {
                        continue;
                    }
                    Integer chapterNo = chapterNoOf(payload);
                    // 单条封顶后再试入预算：因 perHitChars <= maxChars，最高分那条必然入选——
                    // 有命中时前缀不会为空 起首条不再"整条放行"，防长命中撑爆预算）
                    if (storyRepository != null && isStoryFactHit(payload.get("kind"))) {
                    var source = resolveRecallSource(storyDir, payload, committed, manuscripts);
                    if (source == null) continue;
                    text = source.text();
                    chapterNo = source.chapterNo();
                }
                if (chapterNo != null && chapterChunks.getOrDefault(chapterNo, 0) >= maxChunksPerChapter) {
                    continue;
                }
                String admitted = truncateTo(text, perHitChars);
                if (StringUtils.isBlank(admitted) || admitted.length() > perHitChars || !seenTexts.add(admitted)) {
                        continue;
                    }
                    if (budget + admitted.length() > maxChars) {
                        // 装不下：跳过本条继续看后续候选（贪心填满预算）。
                        // 旧实现在此处 break——一条大命中会把其后所有候选一并截断（尾部丢失）；
                        // 命中已按分数降序，跳过只是让位给"更小但仍在门控内"的高分候选
                        continue;
                    }
                    if (chapterNo != null) {
                        // 未入选的命中不能占用同章名额。
                        chapterChunks.merge(chapterNo, 1, Integer::sum);
                    }
                    budget += admitted.length();
                    result.add(new RecallHit(admitted, hit.getScore(),
                            payload.get("kind"), chapterNo));
                }
                if (result.isEmpty()) {
                    log.info("故事记忆检索无命中（topK={}, minScore={}）", properties.getTopK(), properties.getMinScore());
                } else {
                    double min = result.stream().mapToDouble(RecallHit::score).min().orElse(0);
                    double max = result.stream().mapToDouble(RecallHit::score).max().orElse(0);
                    log.info("故事记忆检索命中 {} 点（分数 {}~{}，共 {} 字{}）", result.size(),
                            String.format("%.3f", min), String.format("%.3f", max), budget,
                            worldHits.isEmpty() ? "" : "，含世界集合");
                }
                return RecallOutcome.of(result);
            } catch (Exception e) {
                last = e;
                // 作业取消（线程中断）不重试：break 后按取消信号上抛，交由上层收敛
                if (attempt >= attempts || !isRetryableRetrievalFailure(e)
                        || Thread.currentThread().isInterrupted()) {
                    break;
                }
                long backoff = RETRY_BACKOFF_MS * attempt;
                log.warn("故事记忆检索瞬时失败（第 {}/{} 次尝试），{}ms 后重试：{}",
                        attempt, attempts, backoff, e.getMessage());
                sleepBeforeRetry(backoff);
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
            }
        }
        // 取消信号：不降级继续生成——挂起的作业该停就停
        if (Thread.currentThread().isInterrupted()) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(),
                    "故事记忆检索被取消（作业中断，不降级继续）", last);
        }
        // 重试耗尽或确定性失败：降级留痕继续生成 统一，原语义为终止作业）。
        // 记忆唤醒是增强件——主链路（正文 LLM 调用）的欠费/鉴权失败会自行暴露，检索层代劳终止
        // 只会放大故障面；但降级必须可归因，grep RECALL_DEGRADED 即可定位本批哪些环节无检索
        log.warn("RECALL_DEGRADED 故事记忆检索失败，本批降级为无检索唤醒继续"
                        + "（瞬时重试 {} 次耗尽或确定性失败）：{}",
                attempts, last == null ? "未知原因" : last.getMessage(), last);
        // 降级状态随结果上抛，由调用方落到本章摘要的机械标记 → 体检汇总（见 RecallOutcome 说明）
        return RecallOutcome.degradedOutcome();
    }

    private static boolean isStoryFactHit(String kind) {
        return KIND_CHAPTER.equals(kind) || KIND_LEDGER.equals(kind);
    }

    private List<ChapterSummaryEntity> committedSummaries(Path storyDir) throws InterruptedException {
        try {
            List<ChapterSummaryEntity> summaries = storyRepository.readChapterSummaries(storyDir);
            return summaries == null ? List.of() : summaries;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (Exception unavailable) {
            log.warn("无法读取已提交摘要，跳过历史检索命中：{}", unavailable.getMessage());
            return List.of();
        }
    }

    private record RecallSource(int chapterNo, String text) {}

    private RecallSource resolveRecallSource(Path storyDir, Map<String, String> payload, List<ChapterSummaryEntity> history,
                                       Map<Integer, ChapterManuscript> manuscripts) throws InterruptedException {
        if (!storyDir.getFileName().toString().equals(payload.get("storyId"))) return null;
        boolean chapterHit = KIND_CHAPTER.equals(payload.get("kind"));
        LedgerEntry ledgerEntry = chapterHit ? null : currentLedgerEntry(payload, history);
        Integer chapterNo = chapterHit ? chapterNoOf(payload) : ledgerEntry == null ? null : ledgerEntry.getStateChapterNo();
        if (chapterNo == null || chapterNo <= 0) return null;
        ChapterSummaryEntity summary = history.stream().filter(Objects::nonNull)
                .filter(s -> chapterNo.equals(s.getChapterNo())).findFirst().orElse(null);
        if (summary == null || StringUtils.isBlank(summary.getManuscriptHash())) return null;
        if (chapterHit && !chapterTexts(storyDir, summary).stream().anyMatch(chunk -> chunk.text().equals(payload.get("text")))) {
            return null;
        }
        if (!manuscripts.containsKey(chapterNo)) {
            manuscripts.put(chapterNo, readRecallManuscript(storyDir, chapterNo));
        }
        ChapterManuscript manuscript = manuscripts.get(chapterNo);
        if (manuscript == null || !summary.getManuscriptHash().equals(manuscript.hash())
                || payload.get("manuscriptHash") != null && !manuscript.hash().equals(payload.get("manuscriptHash"))) return null;
        if (ledgerEntry != null) {
            String context = FactAuthority.sourceContext(ledgerEntry.getEvidence(), manuscript.content());
            return context == null ? null : new RecallSource(chapterNo, "第" + chapterNo + "章正文：" + context);
        }
        return new RecallSource(chapterNo, "第" + chapterNo + "章剧情回顾（待正文独立确认）：" + payload.get("text"));
    }

    private LedgerEntry currentLedgerEntry(Map<String, String> payload, List<ChapterSummaryEntity> history) {
        if (StringUtils.isAnyBlank(payload.get("ledgerType"), payload.get("name")) || history.isEmpty()) return null;
        var ledger = chapterMemoryService.ledgerBefore(history, Integer.MAX_VALUE);
        List<LedgerEntry> entries = switch (payload.get("ledgerType")) {
            case "角色" -> ledger.characters();
            case "物品" -> ledger.items();
            case "势力" -> ledger.factions();
            default -> List.of();
        };
        return entries.stream().filter(entry -> payload.get("name").equals(entry.getName())
                && ledgerText(payload.get("ledgerType"), entry).equals(payload.get("text"))).findFirst().orElse(null);
    }

    private ChapterManuscript readRecallManuscript(Path storyDir, int chapterNo) throws InterruptedException {
        try {
            var chapter = storyRepository.readChapter(storyDir, chapterNo);
            return chapter == null ? null : ChapterManuscript.of(chapter);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (Exception unavailable) {
            log.warn("无法读取第 {} 章已提交正文，跳过历史检索命中：{}", chapterNo, unavailable.getMessage());
            return null;
        }
    }

    /**
     * 可自愈失败判定：与 embedding 网关同一套瞬时语义（限流/5xx、网络 IO），
     * 外加向量库侧——Qdrant 适配把所有异步失败统一经 {@code .get()} 抛出，
     * 异常链上必然出现 {@link ExecutionException}。其中含"集合不存在"等确定性项，
     * 但重试次数有界、失败终态不变，多两次往返的代价可接受（包级可见供单测）
     */
    static boolean isRetryableRetrievalFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof IllegalArgumentException) {
                return false;
            }
            if (t instanceof TransientAiException || t instanceof ResourceAccessException
                    || t instanceof IOException) {
                return true;
            }
            if (t instanceof ExecutionException) {
                String msg = String.valueOf(t.getMessage());
                if (msg.contains("INVALID_ARGUMENT") || msg.contains("NOT_FOUND")) {
                    return false;
                }
                return true;
            }
        }
        return false;
    }

    /** 重试等待：退避基数 × 已尝试次数（包级可见供单测桩替换，避免测试真实睡眠） */
    void sleepBeforeRetry(long backoffMs) {
        try {
            Thread.sleep(backoffMs);
        } catch (InterruptedException ie) {
            // 中断（作业取消）只回填标志位：重试循环据此停止，不再发起调用
            Thread.currentThread().interrupt();
        }
    }

    /** 检索瞬时失败的重试退避基数：第 n 次失败后等待 n × 1s 再试（与 embedding 网关同节奏） */
    private static final long RETRY_BACKOFF_MS = 1000L;

    /** 正文查询串：题材/风格 + 本章计划（目标/关键事件/类型） */
    public String buildContentQuery(String theme, String style, ChapterPlanItemEntity item) {
        StringBuilder sb = new StringBuilder("写作场景：撰写章节正文");
        if (StringUtils.isNotBlank(theme)) {
            sb.append("；题材：").append(theme);
        }
        if (StringUtils.isNotBlank(style)) {
            sb.append("；风格：").append(style);
        }
        if (item != null) {
            sb.append("；本章目标：").append(nullToBlank(item.getGoal()));
            if (item.getKeyEvents() != null && !item.getKeyEvents().isEmpty()) {
                sb.append("；关键事件：").append(String.join("、", item.getKeyEvents()));
            }
            if (item.getChapterType() != null) {
                sb.append("；章节类型：").append(item.getChapterType().getDesc());
            }
        }
        return sb.toString();
    }

    /** 无场景的旧章纲沿用人物和目标查询。 */
    public String buildLegacyPlanQuery(ChapterPlanItemEntity item) {
        StringBuilder query = new StringBuilder();
        if (item.getCharacters() != null && !item.getCharacters().isEmpty()) {
            query.append("涉及人物：").append(String.join("、", item.getCharacters()));
        }
        if (StringUtils.isNotBlank(item.getGoal())) {
            if (!query.isEmpty()) query.append("；");
            query.append("本章要完成：").append(item.getGoal());
        }
        return query.toString();
    }

    /** 规划查询串：故事背景 + 阶段蓝图方向（各贡献段有界截断，防整段 storyContext 超出供应商输入上限） */
    public String buildPlanQuery(String storyContext, StageBlueprintEntity blueprint) {
        return buildPlanQuery(storyContext, blueprint, null);
    }

    /**
     * 规划查询串（优先实写动态）：先用上章结果、当前未决事项、出场人物与阶段方向构造查询，
     * 避免每章都用长设定开头主导召回；冷启动无历史时再回退 storyContext 开头。
     */
    public String buildPlanQuery(String storyContext, StageBlueprintEntity blueprint, List<ChapterSummaryEntity> history) {
        StringBuilder sb = new StringBuilder("写作场景：规划章节大纲");
        ChapterSummaryEntity latest = null;
        if (history != null && !history.isEmpty()) {
            for (ChapterSummaryEntity s : history) {
                if (s != null && s.getChapterNo() != null
                        && (latest == null || s.getChapterNo() > latest.getChapterNo())) {
                    latest = s;
                }
            }
        }
        boolean hasDynamicFocus = false;
        if (latest != null) {
            if (StringUtils.isNotBlank(latest.getSummary())) {
                sb.append("；上章结果：")
                        .append(StringUtils.abbreviate(latest.getSummary().replace('\n', '，').trim(), 240));
                hasDynamicFocus = true;
            }
            var snap = latest.getStateSnapshot();
            if (snap != null && snap.getOpenThreads() != null && !snap.getOpenThreads().isEmpty()) {
                String threads = snap.getOpenThreads().stream()
                        .filter(Objects::nonNull)
                        .map(t -> StringUtils.defaultString(t.getTitle())
                                + (StringUtils.isBlank(t.getStatus()) ? "" : "：" + t.getStatus()))
                        .filter(StringUtils::isNotBlank)
                        .limit(4)
                        .collect(Collectors.joining("；"));
                if (!threads.isEmpty()) {
                    sb.append("；当前未决：").append(StringUtils.abbreviate(threads, 240));
                    hasDynamicFocus = true;
                }
            }
        }
        if (blueprint != null) {
            if (StringUtils.isNotBlank(blueprint.getStageGoal())) {
                sb.append("；阶段目标：").append(nullToBlank(blueprint.getStageGoal()));
                hasDynamicFocus = true;
            }
            if (blueprint.getTasks() != null && !blueprint.getTasks().isEmpty()) {
                sb.append("；阶段任务：").append(StringUtils.abbreviate(
                        String.join("、", blueprint.getTasks()), PLAN_QUERY_TASKS_CHARS));
                hasDynamicFocus = true;
            }
        }
        if (!hasDynamicFocus && StringUtils.isNotBlank(storyContext)) {
            sb.append("；故事背景：")
                    .append(StringUtils.abbreviate(storyContext.replace('\n', '，').trim(), PLAN_QUERY_CONTEXT_CHARS));
        }
        return sb.toString();
    }

    private void embedAndUpsert(StoryVO.Module module, List<MemText> texts, String collection) {
        upsertPoints(collection, embedPoints(module, texts));
    }

    private void upsertPoints(String collection, List<VectorPoint> points) {
        if (points.isEmpty()) {
            return;
        }
        vectorStore.ensureCollection(collection, points.get(0).getVector().length);
        vectorStore.upsert(collection, points);
        log.info("故事记忆索引完成：{} 点 → {}（维度 {}）", points.size(), collection, points.get(0).getVector().length);
    }

    private List<VectorPoint> embedPoints(StoryVO.Module resolved, List<MemText> texts) {
        if (texts.isEmpty()) {
            return List.of();
        }
        Integer configured = configuredDimensions(resolved);
        List<float[]> vectors = new ArrayList<>(texts.size());
        for (int i = 0; i < texts.size(); i += EMBED_BATCH) {
            List<MemText> batch = texts.subList(i, Math.min(i + EMBED_BATCH, texts.size()));
            List<float[]> batchVectors = embedForMemory(resolved, batch.stream().map(MemText::text).toList());
            if (batchVectors == null || batchVectors.size() != batch.size()) {
                throw new IllegalStateException("向量数量与待索引文本不匹配");
            }
            vectors.addAll(batchVectors);
        }
        int expectedDim = -1;
        List<VectorPoint> points = new ArrayList<>(texts.size());
        for (int i = 0; i < texts.size(); i++) {
            float[] vector = vectors.get(i);
            if (vector == null || vector.length == 0) {
                throw new IllegalStateException("向量化返回空向量");
            }
            if (expectedDim < 0) {
                expectedDim = vector.length;
            } else if (vector.length != expectedDim) {
                throw new IllegalStateException("同批返回向量维度不一致");
            }
            for (float v : vector) {
                if (!Float.isFinite(v)) {
                    throw new IllegalStateException("向量包含非法数值");
                }
            }
            MemText text = texts.get(i);
            points.add(VectorPoint.builder()
                    .id(stableId(text.stableKey()))
                    .vector(vector)
                    .payload(text.payload())
                    .build());
        }
        checkEmbeddingOutput(configured, expectedDim);
        return points;
    }

    private List<MemText> chapterTexts(Path storyDir, ChapterSummaryEntity summary) {
        String storyId = storyDir.getFileName().toString();
        StringBuilder text = new StringBuilder();
        text.append("第").append(summary.getChapterNo()).append("章《").append(nullToBlank(summary.getTitle()))
                .append("》：").append(nullToBlank(summary.getSummary()));
        if (StringUtils.isNotBlank(summary.establishedTimePoint())) {
            text.append("\n时点：").append(summary.establishedTimePoint());
        }
        if (summary.getForeshadowSeeds() != null && !summary.getForeshadowSeeds().isEmpty()) {
            String seeds = summary.getForeshadowSeeds().stream()
                    .map(ChapterSummaryEntity.SeedEntry::getContent)
                    .filter(StringUtils::isNotBlank)
                    .collect(Collectors.joining("；"));
            if (StringUtils.isNotBlank(seeds)) {
                text.append("\n伏笔埋设：").append(seeds);
            }
        }
        text.append(ChapterMemoryText.attributedClues(summary));
        Map<String, String> payload = new HashMap<>();
        payload.put("kind", KIND_CHAPTER);
        payload.put("storyId", storyId);
        payload.put("chapterNo", String.valueOf(summary.getChapterNo()));
        payload.put("title", nullToBlank(summary.getTitle()));
        if (StringUtils.isNotBlank(summary.getManuscriptHash())) {
            payload.put("manuscriptHash", summary.getManuscriptHash());
        }
        return chunk(storyId + "#chapter#" + summary.getChapterNo(), text.toString(), payload);
    }

    /**
     * 把一段长文本按句边界切成多个记忆点；**不足一块时保持原键**——
     * 短文本不引入无谓的键变化，切块前后行为一致。
     * payload 的 text 逐块替换，其余字段（kind/storyId/chapterNo/...）原样复制，
     * 因此检索侧的去重（按 text）与近章窗口过滤（按 chapterNo）口径完全不变。
     */
    private List<MemText> chunk(String baseKey, String text, Map<String, String> basePayload) {
        List<String> pieces = splitByBoundary(text, MEM_CHUNK_CHARS);
        List<MemText> chunks = new ArrayList<>(Math.max(1, pieces.size()));
        for (int i = 0; i < pieces.size(); i++) {
            Map<String, String> payload = new HashMap<>(basePayload);
            payload.put("text", pieces.get(i));
            String key = pieces.size() == 1 ? baseKey : baseKey + "#" + i;
            chunks.add(new MemText(key, pieces.get(i), payload));
        }
        return chunks;
    }

    /**
     * 按句边界累积切分：尽量在 {@link #CHUNK_SEPARATORS} 处断开，单句超长时硬切。
     * 硬切兜底是必需的——没有它，遇到没有标点的长文本会退化成"一整块"，切块形同虚设。
     */
    static List<String> splitByBoundary(String text, int maxChars) {
        List<String> out = new ArrayList<>();
        if (StringUtils.isBlank(text)) {
            return out;
        }
        if (maxChars <= 0 || text.length() <= maxChars) {
            out.add(text);
            return out;
        }
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(text.length(), start + maxChars);
            if (end < text.length()) {
                for (int i = end; i > start; i--) {
                    if (CHUNK_SEPARATORS.indexOf(text.charAt(i - 1)) >= 0) {
                        end = i;
                        break;
                    }
                }
            }
            out.add(text.substring(start, end));
            start = end;
        }
        return out;
    }

    /**
     * @param onlyChapterNo 非空时只写 {@code lastChapterNo == 该章} 的条目（每章增量维护：本章新出现或
     *                      状态变更的条目必在其中）；null = 全量（整集合重建、回滚对账、失败后的补偿写入）
     */
    private void appendLedgerTexts(Path storyDir, List<MemText> texts, List<ChapterSummaryEntity> summaries,
                                   Integer onlyChapterNo) {
        String storyId = storyDir.getFileName().toString();
        appendLedgerKind(storyId, texts, "角色",
                touchedOnly(chapterMemoryService.buildCharacterLedger(summaries), onlyChapterNo));
        appendLedgerKind(storyId, texts, "物品",
                touchedOnly(chapterMemoryService.buildLedger(summaries, ChapterSummaryEntity::getItemStates), onlyChapterNo));
        appendLedgerKind(storyId, texts, "势力",
                touchedOnly(chapterMemoryService.buildLedger(summaries, ChapterSummaryEntity::getFactionStates), onlyChapterNo));
    }

    /**
     * "本章提及过的条目"过滤：{@code lastChapterNo} 每次提及都刷新，因此"状态在本章变过"必然是它的子集；
     * 多写的那部分（只提及、未变化）文本与已存点相同，纯粹是省事的余量，不会造成内容偏差。
     */
    private static List<LedgerEntry> touchedOnly(List<LedgerEntry> entries, Integer onlyChapterNo) {
        if (onlyChapterNo == null || entries == null || entries.isEmpty()) {
            return entries;
        }
        return entries.stream()
                .filter(e -> onlyChapterNo.equals(e.getLastChapterNo()))
                .toList();
    }

    private void appendLedgerKind(String storyId, List<MemText> texts, String ledgerType, List<LedgerEntry> entries) {
        for (LedgerEntry entry : entries) {
            if (StringUtils.isBlank(entry.getName())) {
                continue;
            }
            String text = ledgerText(ledgerType, entry);
            Map<String, String> payload = new HashMap<>();
            payload.put("kind", KIND_LEDGER);
            payload.put("storyId", storyId);
            payload.put("ledgerType", ledgerType);
            payload.put("name", entry.getName());
            payload.put("text", text);
            texts.add(new MemText(storyId + "#ledger#" + ledgerType + "#" + entry.getName(), text, payload));
        }
    }

    private static String ledgerText(String ledgerType, LedgerEntry entry) {
        return ledgerType + "：" + entry.getName() + "。状态：" + StringUtils.defaultString(entry.getStatus());
    }

    private List<MemText> bibleTexts(Path storyDir) {
        return bibleTexts(storyDir, readBibleContent(storyDir));
    }

    private List<MemText> bibleTexts(Path storyDir, String content) {
        if (StringUtils.isBlank(content)) {
            return List.of();
        }
        String storyId = storyDir.getFileName().toString();
        Map<String, String> payload = new HashMap<>();
        payload.put("kind", KIND_BIBLE);
        payload.put("storyId", storyId);
        return chunk(storyId + "#bible", content, payload);
    }

    private List<MemText> worldBibleTexts(Path storyDir, String worldId, String content) {
        String normalizedWorldId = normalizeWorldId(worldId);
        if (StringUtils.isBlank(content) || normalizedWorldId == null) {
            return List.of();
        }
        String storyId = storyDir.getFileName().toString();
        Map<String, String> payload = new HashMap<>();
        payload.put("kind", KIND_BIBLE);
        payload.put("storyId", storyId);
        payload.put("worldId", normalizedWorldId);
        return chunk(normalizedWorldId + "#" + storyId + "#bible", content, payload);
    }

    private String readBibleContent(Path storyDir) {
        Path bibleFile = storyDir.resolve("story-bible.txt");
        if (!Files.exists(bibleFile)) {
            return null;
        }
        try {
            String content = Files.readString(bibleFile).trim();
            return StringUtils.isBlank(content) ? null : content;
        } catch (Exception e) {
            log.warn("story-bible.txt 读取失败，跳过设定点：{}", e.getMessage());
            return null;
        }
    }

    private boolean isChapterNoAtLeast(Map<String, String> payload, int minChapterNo) {
        Integer chapterNo = chapterNoOf(payload);
        return chapterNo != null && chapterNo >= minChapterNo;
    }

    /** payload 里的章号；非章节类或解析失败返回 null（不是"第 0 章"）。 */
    private static Integer chapterNoOf(Map<String, String> payload) {
        String raw = payload == null ? null : payload.get("chapterNo");
        if (raw == null) {
            return null;
        }
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String collectionOf(Path storyDir) {
        return properties.getCollectionPrefix() + "-" + storyDir.getFileName();
    }

    public String worldCollectionOf(StoryVO.Module module, String worldId) {
        return worldCollectionOfResolved(effectiveEmbeddingModule(module), worldId);
    }

    private String worldCollectionOfResolved(StoryVO.Module resolved, String worldId) {
        String normalized = normalizeWorldId(worldId);
        if (normalized == null) {
            throw new IllegalArgumentException("共享世界标识不合法");
        }
        String base = properties.getWorldCollectionPrefix() + "-" + normalized;
        var api = resolved == null ? null : resolved.getEmbeddingApi();
        if (api == null) return base;
        String space = normalizeBaseUrl(api.getBaseUrl()) + "|" + nullToBlank(api.getEmbeddingsPath()).trim() + "|"
                + nullToBlank(api.getModel()).trim() + "|" + Objects.toString(api.getDimensions(), "");
        return "|||".equals(space) ? base : base + ".e-" + bibleHash(space);
    }

    static boolean isValidWorldId(String worldId) {
        return normalizeWorldId(worldId) != null;
    }

    static String normalizeWorldId(String worldId) {
        if (worldId == null || worldId.isBlank()) {
            return null;
        }
        String trimmed = worldId.trim();
        return WORLD_ID_PATTERN.matcher(trimmed).matches() ? trimmed : null;
    }

    private static String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return "";
        }
        String trimmed = baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    /** 小幕段落级向量语义命中（仅提供已提交章段坐标与分数，正文内容须经原稿缓存核实回取）。 */
    public record MiniArcVectorHit(int chapterNo, int paragraphStart, int paragraphEnd,
                                   double score, String manuscriptHash) {
    }

    /**
     * 小幕新提交章节的正文段落窗口增量写入内置 NVTB 向量库（fail-soft，未配置 embedding 或鉴权失败时静默跳过）：
     * 按真实非空段落组装 350~450 字相邻重叠窗口，携带精准章号、起止段号与稿件哈希，供混合检索向量通道使用。
     */
    public void indexMiniArcPassages(StoryVO.Module module, Path storyDir, List<ChapterContentEntity> chapters) {
        if (!enabled(module, storyDir) || chapters == null || chapters.isEmpty()) {
            return;
        }
        StoryVO.Module resolved = effectiveEmbeddingModule(module);
        if (!isEmbeddingConfigured(resolved)) {
            return;
        }
        String authSig = embeddingAuthSignature(resolved);
        if (authBrokenSignatures.containsKey(authSig)) {
            return;
        }
        try {
            String collection = collectionOf(storyDir);
            String storyId = storyDir.getFileName().toString();
            List<MemText> desired = new ArrayList<>();
            Set<Integer> targetChapters = new HashSet<>();
            for (ChapterContentEntity ch : chapters) {
                if (ch == null || ch.getChapterNo() == null || ch.getChapterNo() <= 0
                        || StringUtils.isBlank(ch.getContent())) {
                    continue;
                }
                targetChapters.add(ch.getChapterNo());
                desired.addAll(miniArcPassageTexts(storyId, ch));
            }
            if (desired.isEmpty()) {
                return;
            }
            Integer existingDim = vectorStore.collectionDimensions(collection);
            checkDimensions(collection, existingDim, configuredDimensions(resolved));
            List<VectorPoint> points = embedPoints(resolved, desired);
            checkDimensions(collection, existingDim, pointDimensions(points));
            upsertPoints(collection, points);
        } catch (Exception e) {
            if (e instanceof EmbeddingAuthFailure) {
                if (authBrokenSignatures.putIfAbsent(authSig, Boolean.TRUE) == null) {
                    log.warn("小幕段落向量索引鉴权失败（401/403），已熔断当前配置：{}", e.getMessage());
                }
                return;
            }
            log.warn("小幕正文段落向量索引跳过（不影响主流程与原文检索）：{}", e.getMessage());
        }
    }

    /**
     * 小幕三路混合检索的向量语义通道：仅查 {@link #KIND_MINIARC_PASSAGE} 段落窗口，
     * 返回章段坐标与相似度，由调用方回到已提交正文核实取文。未配置或不可用时安全返回空表。
     */
    public List<MiniArcVectorHit> searchMiniArcPassages(StoryVO.Module module, Path storyDir,
                                                        String queryText, int beforeChapter, int limit) {
        if (!enabled(module, storyDir) || StringUtils.isBlank(queryText) || limit <= 0 || beforeChapter <= 1) {
            return List.of();
        }
        StoryVO.Module resolved = effectiveEmbeddingModule(module);
        if (!isEmbeddingConfigured(resolved)) {
            return List.of();
        }
        String authSig = embeddingAuthSignature(resolved);
        if (authBrokenSignatures.containsKey(authSig)) {
            return List.of();
        }
        try {
            String collection = collectionOf(storyDir);
            if (vectorStore.count(collection) <= 0) {
                return List.of();
            }
            String boundedQuery = StringUtils.abbreviate(queryText.trim(), MAX_QUERY_CHARS);
            List<float[]> embedded = embedForMemory(resolved, List.of(boundedQuery));
            if (embedded == null || embedded.isEmpty() || embedded.get(0) == null || embedded.get(0).length == 0) {
                return List.of();
            }
            float[] queryVector = embedded.get(0);
            checkEmbeddingOutput(configuredDimensions(resolved), queryVector.length);
            int fetchLimit = Math.min(Math.max(limit * 3, 12), 40);
            List<ScoredVectorPoint> hits = vectorStore.search(collection, queryVector, fetchLimit,
                    "kind", List.of(KIND_MINIARC_PASSAGE));
            double minScore = properties.getMinScore();
            List<MiniArcVectorHit> out = new ArrayList<>();
            for (ScoredVectorPoint hit : hits) {
                if (hit == null || hit.getScore() < minScore || hit.getPayload() == null) continue;
                Map<String, String> p = hit.getPayload();
                Integer ch = chapterNoOf(p);
                Integer ps = parseIntSafe(p.get("paragraphStart"));
                Integer pe = parseIntSafe(p.get("paragraphEnd"));
                if (ch == null || ch < 1 || ch >= beforeChapter || ps == null || pe == null || ps < 1 || pe < ps) {
                    continue;
                }
                out.add(new MiniArcVectorHit(ch, ps, pe, hit.getScore(), p.get("manuscriptHash")));
                if (out.size() >= limit) {
                    break;
                }
            }
            return List.copyOf(out);
        } catch (Exception e) {
            if (e instanceof EmbeddingAuthFailure) {
                authBrokenSignatures.putIfAbsent(authSig, Boolean.TRUE);
            }
            log.warn("RECALL_DEGRADED 小幕段落向量检索失败，自动退回精确与结构化通道：{}", e.getMessage());
            return List.of();
        }
    }

    private static boolean isEmbeddingConfigured(StoryVO.Module resolved) {
        if (resolved == null || resolved.getEmbeddingApi() == null) {
            return false;
        }
        var api = resolved.getEmbeddingApi();
        return !missingEmbeddingValue(api.getBaseUrl())
                && !missingEmbeddingValue(api.getModel())
                && !missingEmbeddingValue(api.getApiKey());
    }

    private static Integer parseIntSafe(String raw) {
        if (StringUtils.isBlank(raw)) return null;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /** 按真实非空段落组装小幕语义窗口（每窗约 420 字，相邻窗重叠 1 段以保留跨段问答语境）。 */
    static List<MemText> miniArcPassageTexts(String storyId, ChapterContentEntity chapter) {
        List<MiniArcSplitter.ParagraphSpan> spans = MiniArcSplitter.paragraphs(chapter.getContent());
        if (spans.isEmpty()) {
            return List.of();
        }
        String hash = ChapterManuscript.of(chapter).hash();
        List<MemText> out = new ArrayList<>();
        int windowIndex = 0;
        for (var window : MiniArcSplitter.memoryWindows(chapter.getContent(), spans)) {
            int pStart = window.first();
            int pEnd = window.last();
            String text = window.text();
            Map<String, String> payload = new HashMap<>();
            payload.put("kind", KIND_MINIARC_PASSAGE);
            payload.put("storyId", storyId);
            payload.put("chapterNo", String.valueOf(chapter.getChapterNo()));
            payload.put("paragraphStart", String.valueOf(pStart));
            payload.put("paragraphEnd", String.valueOf(pEnd));
            payload.put("manuscriptHash", hash);
            payload.put("text", text);
            out.add(new MemText(storyId + "#miniarc#" + chapter.getChapterNo() + "#" + (windowIndex++), text, payload));
        }
        return out;
    }

    /**
     * 故事记忆开关是否显式关闭：关闭时调用方应同时跳过直接原文回查与向量检索。
     */
    public boolean isDisabled() {
        return properties != null && !properties.isEnabled();
    }

    private boolean enabled(StoryVO.Module module, Path storyDir) {
        return properties.isEnabled() && module != null && storyDir != null;
    }

    private String stableId(String stableKey) {
        // 显式 UTF-8：getBytes() 用平台默认字符集（Windows GBK / IDE UTF-8），
        // 跨运行环境会导致同键不同 UUID，幂等覆盖退化为重复入点
        return UUID.nameUUIDFromBytes(stableKey.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private String nullToBlank(String value) {
        return value == null ? "" : value;
    }

    /** 截断标记：既让读者知道被截过，也让前缀长度可预期 */
    private static final String TRUNCATE_MARK = "……（本条命中超唤醒预算，已截断）";

    /**
     * 按字符预算截断单条命中，**含标记在内的总长不超过 maxChars**。
     * 用于单条命中的预算收敛（单条上限/首条兜底）：截断点落在字符边界，不做语义切分——
     * 记忆点本身是句子级文本，硬切最多损失末句，远优于整条 3000 字灌进前缀。
     */
    private static String truncateTo(String text, int maxChars) {
        if (text == null || maxChars <= 0 || text.length() <= maxChars) {
            return text;
        }
        if (maxChars <= TRUNCATE_MARK.length()) {
            // 预算比标记本身还小（极端配置）：只截正文，不加标记，保证长度上界成立
            return text.substring(0, maxChars);
        }
        int keep = maxChars - TRUNCATE_MARK.length();
        return text.substring(0, keep) + TRUNCATE_MARK;
    }

}
