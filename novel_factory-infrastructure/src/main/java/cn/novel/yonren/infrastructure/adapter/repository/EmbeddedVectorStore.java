package cn.novel.yonren.infrastructure.adapter.repository;

import cn.novel.yonren.domain.novel.adapter.repository.VectorStore;
import cn.novel.yonren.domain.novel.model.valobj.ScoredVectorPoint;
import cn.novel.yonren.domain.novel.model.valobj.StoredPoint;
import cn.novel.yonren.domain.novel.model.valobj.VectorCollectionInfo;
import cn.novel.yonren.domain.novel.model.valobj.VectorPoint;
import cn.novel.yonren.domain.novel.model.valobj.VectorPointPage;
import cn.novel.yonren.domain.novel.model.valobj.VectorPointView;
import com.alibaba.fastjson2.JSON;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * VectorStore 的内置实现（进程内余弦索引 + 每集合独立二进制文件 .nvbin 落盘）。
 * 按集合分段加 ReentrantReadWriteLock，结合 mtime+size 缓存校验与最小堆 TopK 检索；
 * 二进制格式 NVTB v2 使用 4 字节长度前缀 UTF-8（消除 v1 writeUTF 64KB 限制并向下兼容 v1）。
 */
@Component
@ConditionalOnProperty(name = "story.vector-store.mode", havingValue = "embedded", matchIfMissing = true)
public class EmbeddedVectorStore implements VectorStore {

    private static final Logger log = LoggerFactory.getLogger(EmbeddedVectorStore.class);

    private static final int MAGIC = 0x4E565442; // "NVTB"
    private static final int FORMAT_VERSION_V1 = 1;
    private static final int FORMAT_VERSION = 2;
    private static final int MAX_STRING_BYTES = 16 * 1024 * 1024;
    private static final String SHARED_DIR = "vector-store";
    private static final String EXT = ".nvbin";
    private static final String CURSOR_PREFIX = "embedded-v1-";
    private static final int MAX_CURSOR_LENGTH = 180_000;
    private static final LinkOption[] NOFOLLOW = {LinkOption.NOFOLLOW_LINKS};

    private final Path rootDir;
    private final Path workspaceDir;
    private final String collectionPrefix;
    private final String worldCollectionPrefix;
    private final ConcurrentHashMap<String, CachedCollection> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantReadWriteLock> locks = new ConcurrentHashMap<>();

    @Autowired
    public EmbeddedVectorStore(@Value("${story.vector-store.root-dir:data/vector-store}") String rootDir,
                               @Value("${story.prompt.story-memory.collection-prefix:novel-memory}") String collectionPrefix,
                               @Value("${story.prompt.story-memory.world-collection-prefix:novel-world}") String worldCollectionPrefix) {
        this(Path.of(rootDir), Path.of(StorageKeys.WORKSPACE_DIR), collectionPrefix, worldCollectionPrefix);
    }

    EmbeddedVectorStore(Path rootDir, Path workspaceDir, String collectionPrefix) {
        this(rootDir, workspaceDir, collectionPrefix, "novel-world");
    }

    EmbeddedVectorStore(Path rootDir, Path workspaceDir, String collectionPrefix, String worldCollectionPrefix) {
        validateName(collectionPrefix);
        validateName(worldCollectionPrefix);
        this.rootDir = rootDir.toAbsolutePath().normalize();
        this.workspaceDir = workspaceDir.toAbsolutePath().normalize();
        this.collectionPrefix = collectionPrefix;
        this.worldCollectionPrefix = worldCollectionPrefix;
        log.info("内置向量库初始化：共享根 {}，故事根 {}（mode=embedded，零外部进程）",
                rootDir.toAbsolutePath(), workspaceDir.toAbsolutePath());
    }

    private record Stored(float[] vector, Map<String, String> payload) {
        private Stored {
            vector = vector.clone();
            payload = payload == null ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(payload));
        }
    }

    private record FileStamp(java.time.Instant lastModified, long size) {
        static FileStamp of(BasicFileAttributes attrs) {
            return new FileStamp(attrs.lastModifiedTime().toInstant(), attrs.size());
        }
    }

    private record CachedCollection(int vectorSize, Map<String, Stored> points, FileStamp stamp) {
        private static final CachedCollection EMPTY = new CachedCollection(0, Map.of(), null);
    }

    private ReentrantReadWriteLock lockOf(String collection) {
        return locks.computeIfAbsent(collection, ignored -> new ReentrantReadWriteLock());
    }

    // ==================== 管理只读视图与删除 ====================

    @Override
    public String backendName() {
        return "embedded";
    }

    @Override
    public List<VectorCollectionInfo> listCollections() {
        Map<String, VectorCollectionInfo> result = new TreeMap<>();
        Path shared = checkedPath(rootDir, rootDir.resolve(SHARED_DIR));
        try {
            if (Files.isDirectory(shared, NOFOLLOW)) {
                try (var files = Files.list(shared)) {
                    for (Path file : files.toList()) {
                        String name = collectionNameOf(file);
                        if (name == null || !isManagedCollection(name) || name.startsWith(collectionPrefix + "-")) {
                            continue;
                        }
                        result.put(name, infoOf(name));
                    }
                }
            }
            checkedPath(workspaceDir, workspaceDir);
            if (Files.isDirectory(workspaceDir, NOFOLLOW)) {
                try (var stories = Files.list(workspaceDir)) {
                    for (Path story : stories.toList()) {
                        if (!Files.isDirectory(story, NOFOLLOW)) {
                            continue;
                        }
                        String name = collectionPrefix + "-" + story.getFileName();
                        try {
                            Path file = fileOf(name);
                            if (Files.exists(file, NOFOLLOW)) {
                                result.put(name, infoOf(name));
                            }
                        } catch (IllegalArgumentException e) {
                            if (isValidName(name) && isValidName(story.getFileName().toString())) {
                                result.put(name, errorInfo(name, e));
                            }
                        } catch (IllegalStateException e) {
                            result.put(name, errorInfo(name, e));
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("向量集合列举失败: " + e.getMessage(), e);
        }
        return List.copyOf(result.values());
    }

    @Override
    public VectorPointPage pagePoints(String collection, String cursor, int limit) {
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("向量分页 limit 必须为 1..100");
        }
        fileOf(collection);
        String afterId = cursor == null ? null : decodeCursor(collection, cursor);
        ReentrantReadWriteLock.ReadLock readLock = lockOf(collection).readLock();
        readLock.lock();
        try {
            CachedCollection state = readFromDisk(collection);
            List<VectorPointView> points = state.points().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .filter(e -> afterId == null || e.getKey().compareTo(afterId) > 0)
                    .limit(limit + 1L)
                    .map(e -> new VectorPointView(e.getKey(), e.getValue().payload()))
                    .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
            String nextCursor = null;
            if (points.size() > limit) {
                points.remove(points.size() - 1);
                nextCursor = encodeCursor(collection, points.get(points.size() - 1).id());
            }
            return new VectorPointPage(points, nextCursor);
        } finally {
            readLock.unlock();
        }
    }

    @Override
    public void dropCollection(String collection) {
        fileOf(collection);
        ReentrantReadWriteLock.WriteLock writeLock = lockOf(collection).writeLock();
        writeLock.lock();
        try {
            removeCollection(collection, "删除");
        } finally {
            writeLock.unlock();
        }
    }

    private VectorCollectionInfo infoOf(String name) {
        ReentrantReadWriteLock.ReadLock readLock = lockOf(name).readLock();
        readLock.lock();
        try {
            // 管理摘要读取磁盘快照，确保磁盘文件损坏可被直接观测
            CachedCollection state = readFromDisk(name);
            return new VectorCollectionInfo(name, state.vectorSize() > 0 ? state.vectorSize() : null,
                    state.points().size(), "ready", null);
        } catch (RuntimeException e) {
            return errorInfo(name, e);
        } finally {
            readLock.unlock();
        }
    }

    private VectorCollectionInfo errorInfo(String name, RuntimeException e) {
        return new VectorCollectionInfo(name, null, -1, "error", e.getMessage());
    }

    // ==================== 既有业务端口方法 ====================

    @Override
    public void ensureCollection(String collection, int vectorSize) {
        if (vectorSize <= 0) {
            throw new IllegalStateException("向量集合 " + collection + " 的声明维度非法：" + vectorSize);
        }
        fileOf(collection);
        ReentrantReadWriteLock.WriteLock writeLock = lockOf(collection).writeLock();
        writeLock.lock();
        try {
            Path file = fileOf(collection);
            if (Files.exists(file, NOFOLLOW)) {
                CachedCollection state = loadUnderWriteLock(collection);
                if (state.vectorSize() > 0 && state.vectorSize() != vectorSize) {
                    throw new IllegalStateException("向量集合 " + collection + " 的维度是 " + state.vectorSize()
                            + "，与当前 embedding 模型的输出 " + vectorSize + " 维不一致。"
                            + "请恢复为 " + state.vectorSize() + " 维后重试");
                }
                if (state.vectorSize() <= 0) {
                    persist(collection, vectorSize, state.points());
                }
                return;
            }
            persist(collection, vectorSize, Map.of());
            log.info("向量集合已创建：{}（{} 维，Cosine，内置文件 {}）", collection, vectorSize, file);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public void upsert(String collection, List<VectorPoint> points) {
        fileOf(collection);
        if (points == null || points.isEmpty()) {
            return;
        }
        ReentrantReadWriteLock.WriteLock writeLock = lockOf(collection).writeLock();
        writeLock.lock();
        try {
            CachedCollection state = loadUnderWriteLock(collection);
            for (VectorPoint p : points) {
                if (p.getVector() == null || p.getVector().length != state.vectorSize()) {
                    throw new IllegalStateException("向量写入维度不符：集合 " + collection + " 声明 "
                            + state.vectorSize() + " 维，收到 " + (p.getVector() == null ? 0 : p.getVector().length)
                            + " 维（点 id=" + p.getId() + "）。不同 embedding 模型的向量不可混用");
                }
            }
            Map<String, Stored> next = new LinkedHashMap<>(state.points());
            for (VectorPoint p : points) {
                next.put(p.getId(), new Stored(normalize(p.getVector()), p.getPayload()));
            }
            persist(collection, state.vectorSize(), next);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public List<ScoredVectorPoint> search(String collection, float[] queryVector, int limit) {
        return search(collection, queryVector, limit, null, null);
    }

    @Override
    public List<ScoredVectorPoint> search(String collection, float[] queryVector, int limit,
                                          String field, Collection<String> fieldValues) {
        fileOf(collection);
        if (fieldValues != null && fieldValues.isEmpty()) {
            return List.of();
        }
        if (fieldValues != null && (field == null || field.isBlank())) {
            throw new IllegalArgumentException("白名单检索必须指定 payload 字段");
        }
        if (limit <= 0) {
            return List.of();
        }
        CachedCollection state = loadForRead(collection);
        if (state.points().isEmpty() || queryVector == null || queryVector.length == 0) {
            return List.of();
        }
        if (queryVector.length != state.vectorSize()) {
            throw new IllegalStateException("检索向量维度不符：集合 " + collection + " 为 "
                    + state.vectorSize() + " 维，查询为 " + queryVector.length + " 维");
        }
        float[] unit = normalize(queryVector);
        Set<String> allowedValues = fieldValues == null ? null
                : (fieldValues instanceof Set<String> set ? set : new HashSet<>(fieldValues));

        int k = Math.min(limit, state.points().size());
        PriorityQueue<ScoredVectorPoint> minHeap = new PriorityQueue<>(k,
                Comparator.comparingDouble(ScoredVectorPoint::getScore));
        for (Map.Entry<String, Stored> e : state.points().entrySet()) {
            Map<String, String> payload = e.getValue().payload();
            if (allowedValues != null && (payload == null || !allowedValues.contains(payload.get(field)))) {
                continue;
            }
            float dot = 0f;
            float[] v = e.getValue().vector();
            for (int i = 0; i < unit.length; i++) {
                dot += unit[i] * v[i];
            }
            if (minHeap.size() < k) {
                minHeap.offer(ScoredVectorPoint.builder()
                        .id(e.getKey())
                        .score(dot)
                        .payload(payload == null ? Map.of() : payload)
                        .build());
            } else if (dot > minHeap.peek().getScore()) {
                minHeap.poll();
                minHeap.offer(ScoredVectorPoint.builder()
                        .id(e.getKey())
                        .score(dot)
                        .payload(payload == null ? Map.of() : payload)
                        .build());
            }
        }
        if (minHeap.isEmpty()) {
            return List.of();
        }
        List<ScoredVectorPoint> result = new ArrayList<>(minHeap.size());
        while (!minHeap.isEmpty()) {
            result.add(minHeap.poll());
        }
        Collections.reverse(result);
        return result;
    }

    @Override
    public void clear(String collection) {
        fileOf(collection);
        ReentrantReadWriteLock.WriteLock writeLock = lockOf(collection).writeLock();
        writeLock.lock();
        try {
            removeCollection(collection, "清空");
        } finally {
            writeLock.unlock();
        }
    }

    private void removeCollection(String collection, String action) {
        Path file = fileOf(collection);
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new IllegalStateException("向量集合" + action + "失败: " + e.getMessage(), e);
        }
        cache.remove(collection);
        log.info("向量集合已{}（删除文件，下次 ensureCollection 可重建）：{}", action, collection);
    }

    @Override
    public List<StoredPoint> listPoints(String collection) {
        fileOf(collection);
        CachedCollection state = loadForRead(collection);
        if (state.points().isEmpty()) {
            return List.of();
        }
        List<StoredPoint> points = new ArrayList<>(state.points().size());
        for (Map.Entry<String, Stored> e : state.points().entrySet()) {
            Map<String, String> payload = e.getValue().payload();
            points.add(StoredPoint.builder()
                    .id(e.getKey())
                    .kind(payload == null ? null : payload.get("kind"))
                    .storyId(payload == null ? null : payload.get("storyId"))
                    .text(payload == null ? null : payload.get("text"))
                    .build());
        }
        return points;
    }

    @Override
    public void delete(String collection, List<String> ids) {
        fileOf(collection);
        if (ids == null || ids.isEmpty()) {
            return;
        }
        ReentrantReadWriteLock.WriteLock writeLock = lockOf(collection).writeLock();
        writeLock.lock();
        try {
            CachedCollection state = loadUnderWriteLock(collection);
            Map<String, Stored> next = new LinkedHashMap<>(state.points());
            boolean removed = false;
            for (String id : ids) {
                removed |= next.remove(id) != null;
            }
            if (removed) {
                persist(collection, state.vectorSize(), next);
            }
            log.info("向量按 id 删除完成：{} 个请求 ← {}（实际移除 {}）", ids.size(), collection, removed ? "有" : "无");
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Integer collectionDimensions(String collection) {
        fileOf(collection);
        int dimensions = loadForRead(collection).vectorSize();
        return dimensions > 0 ? dimensions : null;
    }

    @Override
    public long count(String collection) {
        fileOf(collection);
        return loadForRead(collection).points().size();
    }

    // ==================== 落盘与缓存校验 ====================

    private CachedCollection loadForRead(String collection) {
        ReentrantReadWriteLock lock = lockOf(collection);
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        readLock.lock();
        try {
            Path file = fileOf(collection);
            FileStamp diskStamp = readStamp(file);
            if (diskStamp == null) {
                if (cache.containsKey(collection)) {
                    readLock.unlock();
                    return invalidateUnderWriteLock(collection);
                }
                return CachedCollection.EMPTY;
            }
            CachedCollection cached = cache.get(collection);
            if (cached != null && diskStamp.equals(cached.stamp())) {
                return cached;
            }
        } finally {
            // 若上面提前释放则 getReadHoldCount 为 0，避免 IllegalMonitorStateException
            if (lock.getReadHoldCount() > 0) {
                readLock.unlock();
            }
        }

        ReentrantReadWriteLock.WriteLock writeLock = lock.writeLock();
        writeLock.lock();
        try {
            return loadUnderWriteLock(collection);
        } finally {
            writeLock.unlock();
        }
    }

    private CachedCollection invalidateUnderWriteLock(String collection) {
        ReentrantReadWriteLock.WriteLock writeLock = lockOf(collection).writeLock();
        writeLock.lock();
        try {
            Path file = fileOf(collection);
            FileStamp diskStamp = readStamp(file);
            if (diskStamp == null) {
                if (cache.remove(collection) != null) {
                    log.info("向量集合 {} 的磁盘文件已不存在（故事目录被删除），缓存已失效", collection);
                }
                return CachedCollection.EMPTY;
            }
            return loadUnderWriteLock(collection);
        } finally {
            writeLock.unlock();
        }
    }

    private CachedCollection loadUnderWriteLock(String collection) {
        Path file = fileOf(collection);
        FileStamp diskStamp = readStamp(file);
        if (diskStamp == null) {
            if (cache.remove(collection) != null) {
                log.info("向量集合 {} 的磁盘文件已不存在（故事目录被删除），缓存已失效", collection);
            }
            return CachedCollection.EMPTY;
        }
        CachedCollection cached = cache.get(collection);
        if (cached != null && diskStamp.equals(cached.stamp())) {
            return cached;
        }
        CachedCollection loaded = readFromDisk(collection);
        cache.put(collection, loaded);
        return loaded;
    }

    private FileStamp readStamp(Path file) {
        if (!Files.exists(file, NOFOLLOW)) {
            return null;
        }
        try {
            return FileStamp.of(Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW));
        } catch (IOException e) {
            throw new IllegalStateException("读取向量文件属性失败（" + file + "）：" + e.getMessage(), e);
        }
    }

    private CachedCollection readFromDisk(String collection) {
        Path file = fileOf(collection);
        if (!Files.exists(file, NOFOLLOW)) {
            return CachedCollection.EMPTY;
        }
        try {
            FileStamp stamp = FileStamp.of(Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW));
            try (InputStream in = new BufferedInputStream(
                    Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                DataInputStream dis = new DataInputStream(in);
                int magic = dis.readInt();
                if (magic != MAGIC) {
                    throw new IllegalStateException("向量文件格式不符（非本实现产物）：" + file);
                }
                int version = dis.readInt();
                if (version != FORMAT_VERSION_V1 && version != FORMAT_VERSION) {
                    throw new IllegalStateException("向量文件版本不支持：" + version + "（当前 " + FORMAT_VERSION + "）：" + file);
                }
                int dim = dis.readInt();
                int count = dis.readInt();
                long bytes = stamp.size();
                long minimumPointBytes = (version == FORMAT_VERSION_V1 ? 4L : 8L) + 4L * dim;
                if (dim <= 0 || count < 0 || (count > 0 && minimumPointBytes > (bytes - 16) / count)) {
                    throw new IllegalStateException("向量文件头部非法（维度/点数越界）：" + file);
                }
                int initialCap = (int) Math.min(Math.max(16L, (long) count * 2L), 1_000_000L);
                Map<String, Stored> points = new LinkedHashMap<>(initialCap);
                for (int i = 0; i < count; i++) {
                    String id = version == FORMAT_VERSION_V1 ? dis.readUTF() : readLengthPrefixedUtf8(dis, file);
                    float[] vector = new float[dim];
                    for (int d = 0; d < dim; d++) {
                        vector[d] = dis.readFloat();
                    }
                    String payloadJson = version == FORMAT_VERSION_V1 ? dis.readUTF() : readLengthPrefixedUtf8(dis, file);
                    Map<String, String> payload = payloadJson.isEmpty()
                            ? null : JSON.<Map<String, String>>parseObject(payloadJson, mapType());
                    if (points.put(id, new Stored(vector, payload)) != null) {
                        throw new IllegalStateException("向量文件包含重复点 id：" + file);
                    }
                }
                if (dis.read() != -1) {
                    throw new IllegalStateException("向量文件含多余尾部数据：" + file);
                }
                return new CachedCollection(dim, Collections.unmodifiableMap(points), stamp);
            }
        } catch (IOException e) {
            throw new IllegalStateException("向量文件读取失败（" + file + "）：" + e.getMessage(), e);
        }
    }

    private static String readLengthPrefixedUtf8(DataInputStream dis, Path file) throws IOException {
        int len = dis.readInt();
        if (len < 0 || len > MAX_STRING_BYTES) {
            throw new IllegalStateException("向量文件字段长度越界（" + len + "）：" + file);
        }
        if (len == 0) {
            return "";
        }
        byte[] bytes = dis.readNBytes(len);
        if (bytes.length != len) {
            throw new IllegalStateException("向量文件截断（期望 " + len + " 字节）：" + file);
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void writeLengthPrefixedUtf8(DataOutputStream dos, String value) throws IOException {
        if (value == null || value.isEmpty()) {
            dos.writeInt(0);
            return;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_STRING_BYTES) {
            throw new IllegalStateException("向量字段 UTF-8 长度超过上限：" + bytes.length);
        }
        dos.writeInt(bytes.length);
        dos.write(bytes);
    }

    private void persist(String collection, int vectorSize, Map<String, Stored> points) {
        Path file = fileOf(collection);
        Path tmp = null;
        try {
            Files.createDirectories(file.getParent());
            file = fileOf(collection);
            tmp = Files.createTempFile(file.getParent(), file.getFileName() + ".tmp-", "");
            try (OutputStream out = new BufferedOutputStream(
                    Files.newOutputStream(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING,
                            LinkOption.NOFOLLOW_LINKS))) {
                DataOutputStream dos = new DataOutputStream(out);
                dos.writeInt(MAGIC);
                dos.writeInt(FORMAT_VERSION);
                dos.writeInt(vectorSize);
                dos.writeInt(points.size());
                for (Map.Entry<String, Stored> e : points.entrySet()) {
                    writeLengthPrefixedUtf8(dos, e.getKey());
                    float[] v = e.getValue().vector();
                    for (float f : v) {
                        dos.writeFloat(f);
                    }
                    Map<String, String> payload = e.getValue().payload();
                    writeLengthPrefixedUtf8(dos, payload == null || payload.isEmpty()
                            ? "" : JSON.toJSONString(payload));
                }
            }
            file = fileOf(collection);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            FileStamp stamp = readStamp(file);
            Map<String, Stored> snapshot = Collections.unmodifiableMap(new LinkedHashMap<>(points));
            cache.put(collection, new CachedCollection(vectorSize, snapshot, stamp));
        } catch (IOException e) {
            throw new IllegalStateException("向量写入失败（" + file + "）：" + e.getMessage(), e);
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException e) {
                    log.warn("向量临时文件清理失败（{}）：{}", tmp, e.getMessage());
                }
            }
        }
    }

    // ==================== 命名与路由 ====================

    private Path fileOf(String collection) {
        validateName(collection);
        String prefix = collectionPrefix + "-";
        if (collection.startsWith(prefix)) {
            String storyDir = collection.substring(prefix.length());
            validateName(storyDir);
            Path file = workspaceDir.resolve(storyDir)
                    .resolve(StorageKeys.MEMORY_DIR).resolve("vectors")
                    .resolve(collection + EXT);
            return checkedPath(workspaceDir, file);
        }
        return checkedPath(rootDir, rootDir.resolve(SHARED_DIR).resolve(collection + EXT));
    }

    private static void validateName(String name) {
        if (name == null || name.isBlank() || name.contains("..") || name.endsWith(".")) {
            throw new IllegalArgumentException("向量集合名/故事目录名非法");
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '-' && c != '_' && c != '.') {
                throw new IllegalArgumentException("向量集合名/故事目录名含非法字符");
            }
        }
        String stem = name.split("\\.", 2)[0].toUpperCase(Locale.ROOT);
        if (stem.matches("CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³]")) {
            throw new IllegalArgumentException("向量集合名/故事目录名为 Windows 保留名称");
        }
    }

    private static boolean isValidName(String name) {
        try {
            validateName(name);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private boolean isManagedCollection(String name) {
        return isValidName(name) && (matchesPrefix(name, "novel-references")
                || matchesPrefix(name, "novel-reference-blocks")
                || matchesPrefix(name, worldCollectionPrefix)
                || (name.startsWith(collectionPrefix + "-")
                    && isValidName(name.substring(collectionPrefix.length() + 1))));
    }

    private static boolean matchesPrefix(String name, String prefix) {
        return name.equals(prefix) || (name.startsWith(prefix + "-") && name.length() > prefix.length() + 1);
    }

    private static String collectionNameOf(Path file) {
        String filename = file.getFileName().toString();
        return filename.endsWith(EXT) ? filename.substring(0, filename.length() - EXT.length()) : null;
    }

    /** 校验每个已存在的路径组件，不跟随符号链接/Windows junction，防范别名碰撞。 */
    private static Path checkedPath(Path root, Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        if (!absolute.startsWith(root)) {
            throw new IllegalArgumentException("向量文件路径越出配置根目录");
        }
        Path current = absolute.getRoot();
        try {
            for (Path part : absolute) {
                current = current.resolve(part);
                if (!Files.exists(current, NOFOLLOW)) {
                    break;
                }
                BasicFileAttributes attrs = Files.readAttributes(current, BasicFileAttributes.class, NOFOLLOW);
                Path real = current.toRealPath();
                if (attrs.isSymbolicLink() || attrs.isOther() || !real.equals(current.toRealPath(NOFOLLOW))) {
                    throw new IllegalArgumentException("向量文件路径包含符号链接或重解析路径");
                }
                if (current.startsWith(root) && !current.equals(root)
                        && !current.getFileName().toString().equals(real.getFileName().toString())) {
                    throw new IllegalArgumentException("向量文件路径与既有名称发生别名碰撞");
                }
            }
            if (Files.exists(root, NOFOLLOW) && Files.exists(absolute, NOFOLLOW)
                    && !absolute.toRealPath().startsWith(root.toRealPath())) {
                throw new IllegalArgumentException("向量文件真实路径越出配置根目录");
            }
        } catch (IOException e) {
            throw new IllegalStateException("向量文件路径校验失败: " + e.getMessage(), e);
        }
        return absolute;
    }

    private static String encodeCursor(String collection, String id) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                out.writeUTF(collection);
                out.writeUTF(id);
            }
            return CURSOR_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.toByteArray());
        } catch (IOException e) {
            throw new IllegalStateException("向量分页游标编码失败", e);
        }
    }

    private static String decodeCursor(String collection, String cursor) {
        if (!cursor.startsWith(CURSOR_PREFIX) || cursor.length() > MAX_CURSOR_LENGTH) {
            throw new IllegalArgumentException("向量分页游标非法");
        }
        try {
            String token = cursor.substring(CURSOR_PREFIX.length());
            byte[] bytes = Base64.getUrlDecoder().decode(token);
            if (!Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(token)) {
                throw new IllegalArgumentException("向量分页游标编码非法");
            }
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
                String encodedCollection = in.readUTF();
                String id = in.readUTF();
                if (!collection.equals(encodedCollection) || in.read() != -1) {
                    throw new IllegalArgumentException("向量分页游标不属于本集合");
                }
                return id;
            }
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalArgumentException("向量分页游标非法", e);
        }
    }

    // ==================== 数学 ====================

    private static float[] normalize(float[] v) {
        double sum = 0;
        for (float f : v) {
            sum += (double) f * f;
        }
        double norm = Math.sqrt(sum);
        if (norm == 0 || norm == 1.0) {
            return v;
        }
        float[] unit = new float[v.length];
        for (int i = 0; i < v.length; i++) {
            unit[i] = (float) (v[i] / norm);
        }
        return unit;
    }

    @SuppressWarnings("unchecked")
    private static Class<Map<String, String>> mapType() {
        return (Class<Map<String, String>>) (Class<?>) Map.class;
    }
}
