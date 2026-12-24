package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.service.armory.memory.FactAuthority;
import java.util.HashMap;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.plan.FactReference;
import cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.quality.EvidenceMatch;
import com.alibaba.fastjson2.JSON;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 有界正式事实引用供给；仅复制现有版本与证据，不调用模型生成依据。 */
@Slf4j
public final class FactReferenceSource {
    public static final int COMPACT_CATALOG_LIMIT = 10;
    private static final int MAX_SOURCE_CHAPTERS = 24;
    private static final Pattern FACT_SHORT_CODE = Pattern.compile("^[Ff]([1-9]\\d*)$");
    private static final Pattern TRAILING_CHAPTER_NOTE = Pattern.compile("[（(]\\s*第\\s*(\\d+)\\s*章\\s*[）)]\\s*$");
    private static final ThreadLocal<ActiveHydration> ACTIVE_HYDRATION = new ThreadLocal<>();

    private record ActiveHydration(ChapterPlanItemEntity originalItem, String prefixFingerprint, HydratedFacts facts) {
    }

    /** 绑定当前章节执行作用域内的已准入事实解析结果，使写手、审校与候选共享同一份准入集，前缀变化自动失效。 */
    public static AutoCloseable bindActive(ChapterPlanItemEntity originalItem, HydratedFacts facts) {
        ActiveHydration previous = ACTIVE_HYDRATION.get();
        if (originalItem != null && facts != null && facts.filteringActive() && StringUtils.isNotBlank(facts.prefixFingerprint())) {
            ACTIVE_HYDRATION.set(new ActiveHydration(originalItem, facts.prefixFingerprint(), facts));
        }
        return () -> {
            if (previous == null) {
                ACTIVE_HYDRATION.remove();
            } else {
                ACTIVE_HYDRATION.set(previous);
            }
        };
    }

    /** 查找当前作用域绑定且与计划及历史前缀指纹完全一致的准入解析结果；版本漂移时返回 null 强制重算。 */
    public static HydratedFacts lookupActive(ChapterPlanItemEntity item, List<ChapterSummaryEntity> history, int beforeChapter) {
        ActiveHydration active = ACTIVE_HYDRATION.get();
        if (active == null || item == null || active.facts() == null) {
            return null;
        }
        if (active.originalItem() != item && active.facts().resolvedItem() != item) {
            return null;
        }
        String currentPrefix = prefixFingerprint(history, beforeChapter);
        if (!Objects.equals(active.prefixFingerprint(), currentPrefix)) {
            return null;
        }
        return active.facts();
    }

    private FactReferenceSource() {}

    public static List<FactReference> select(List<ChapterSummaryEntity> history, int beforeChapter,
                                             IStoryRepository repository, Path storyDir, int maxEntries) {
        if (history == null || history.isEmpty() || repository == null || storyDir == null || maxEntries <= 0) {
            return List.of();
        }
        var cache = new VerificationCache();
        return readVerified(latestReferences(history, beforeChapter, cache).values(), repository, storyDir, maxEntries, cache);
    }

    /** 规划用的正文片段。旧摘要也按当前正式正文核验，不能用计划补足引文。 */
    static String renderProgressExcerpts(List<ChapterSummaryEntity> history, int start, int stageStart,
                                         IStoryRepository repository, Path storyDir) {
        StringBuilder excerpts = new StringBuilder();
        history.stream()
                .filter(Objects::nonNull)
                .filter(summary -> !summary.isPartial() && summary.getChapterNo() != null
                        && summary.getChapterNo() >= stageStart && summary.getChapterNo() < start
                        && summary.getVerifiableDetails() != null && !summary.getVerifiableDetails().isEmpty())
                .sorted(Comparator.comparing(ChapterSummaryEntity::getChapterNo).reversed())
                .limit(6)
                .forEach(summary -> {
                    int chapterNo = summary.getChapterNo();
                    var manuscript = readManuscript(repository, storyDir, chapterNo);
                    if (manuscript == null || manuscript.chapterNo() != chapterNo
                            || !manuscript.hash().equals(summary.getManuscriptHash())) return;
                    summary.getVerifiableDetails().stream()
                            .filter(StringUtils::isNotBlank)
                            .filter(manuscript.content()::contains)
                            .distinct().limit(3)
                            .forEach(quote -> excerpts.append("- 第").append(chapterNo).append("章「")
                                    .append(StringUtils.abbreviate(quote, 72)).append("」\n"));
                });
        return excerpts.toString();
    }

    /** 引用在场景计划中的角色：可选入场背景 vs 必要行动约束。 */
    public enum ReferenceRole {
        OPTIONAL_ENTRY,
        REQUIRED_CONSTRAINT
    }

    /** 逐项引用解析与正文核验结果状态。 */
    public enum ResolutionStatus {
        VERIFIED,
        VERIFIED_FORMAT_REBOUND,
        NOT_FOUND,
        STATUS_CHANGED,
        AMBIGUOUS,
        HASH_MISMATCH,
        EVIDENCE_MISMATCH,
        SOURCE_UNAVAILABLE,
        UNVERIFIABLE_PREFIX,
        INVALID_REQUEST;

        public boolean isVerified() {
            return this == VERIFIED || this == VERIFIED_FORMAT_REBOUND;
        }

        public boolean isTechnicalUnavailable() {
            return this == SOURCE_UNAVAILABLE;
        }

        public boolean isSubstantiveFailure() {
            return !isVerified() && !isTechnicalUnavailable();
        }
    }

    /** 单条计划引用的逐项解析诊断：保留原位置、角色、请求、解析结果、当前最新候选与具体原因。 */
    public record ResolutionEntry(
            String sceneId,
            int sceneIndex,
            String fieldPath,
            int index,
            ReferenceRole role,
            FactReference requested,
            FactReference resolved,
            FactReference currentCandidate,
            ResolutionStatus status,
            String reason) {

        public boolean isRequired() {
            return role == ReferenceRole.REQUIRED_CONSTRAINT;
        }

        public boolean isVerified() {
            return status != null && status.isVerified();
        }

        public boolean isTechnicalFailure() {
            return status != null && status.isTechnicalUnavailable();
        }

        public boolean isRequiredFailure() {
            return isRequired() && !isVerified();
        }
    }

    private enum LoadState {
        OK,
        NOT_FOUND,
        UNAVAILABLE,
        LIMIT_EXCEEDED
    }

    private record ManuscriptLoad(LoadState state, ChapterManuscript manuscript, String detail) {
        boolean isOk() {
            return state == LoadState.OK && manuscript != null;
        }
    }

    /** 每次物化同时保存原始账本条目，避免压成六字段引用后丢失归属。 */
    private static final class VerificationCache {
        final Map<FactReference, ChapterSummaryEntity.StateEntry> states = new HashMap<>();
        final Map<FactReference, VerificationOutcome> results = new HashMap<>();
    }

    private record VerificationOutcome(ResolutionStatus status, String reason) {
        boolean isVerified() {
            return status != null && status.isVerified();
        }
    }

    private record MatchOutcome(FactReference matched, FactReference currentCandidate,
                                ResolutionStatus status, String reason) {
    }

    private record ShortCodeCatalog(Map<String, FactReference> index, boolean sawUnavailable) {
    }

    /** 写作与审校确定性装配结果：resolvedItem 仅为内存渲染副本，严禁回写替换原始计划条目（以免改动 planHash）。 */
    public record HydratedFacts(ChapterPlanItemEntity resolvedItem, Set<FactReference> verifiedReferences,
                                boolean filteringActive, List<ResolutionEntry> entries, String prefixFingerprint,
                                Map<FactReference, String> evidenceWindows) {
        public HydratedFacts(ChapterPlanItemEntity item, Set<FactReference> verified, boolean filtering,
                             List<ResolutionEntry> entries, String prefix) {
            this(item, verified, filtering, entries, prefix, Map.of());
        }

        public String evidenceWindow(FactReference ref) {
            return evidenceWindows.get(ref);
        }

        public HydratedFacts {
            verifiedReferences = verifiedReferences == null ? Set.of() : Set.copyOf(verifiedReferences);
            entries = entries == null ? List.of() : List.copyOf(entries);
            evidenceWindows = evidenceWindows == null ? Map.of() : Map.copyOf(evidenceWindows);
        }

        public HydratedFacts(ChapterPlanItemEntity resolvedItem, Set<FactReference> verifiedReferences) {
            this(resolvedItem, verifiedReferences, true, List.of(), null);
        }

        public HydratedFacts(ChapterPlanItemEntity resolvedItem, Set<FactReference> verifiedReferences,
                             boolean filteringActive) {
            this(resolvedItem, verifiedReferences, filteringActive, List.of(), null);
        }

        public List<ResolutionEntry> requiredFailures() {
            return entries.stream().filter(ResolutionEntry::isRequiredFailure).toList();
        }

        public List<ResolutionEntry> substantiveRequiredFailures() {
            return entries.stream()
                    .filter(e -> e.isRequired() && e.status() != null && e.status().isSubstantiveFailure())
                    .toList();
        }

        public List<ResolutionEntry> technicalRequiredFailures() {
            return entries.stream()
                    .filter(e -> e.isRequired() && e.isTechnicalFailure())
                    .toList();
        }

        public List<ResolutionEntry> optionalFailures() {
            return entries.stream()
                    .filter(e -> e.role() == ReferenceRole.OPTIONAL_ENTRY && !e.isVerified())
                    .toList();
        }

        public List<ResolutionEntry> formatReboundEntries() {
            return entries.stream()
                    .filter(e -> e.status() == ResolutionStatus.VERIFIED_FORMAT_REBOUND)
                    .toList();
        }
    }

    /**
     * 为写作及审校/修订阶段确定性解析与补全事实引用（不要求规划模型猜 hash/evidence）：
     * 1) 已完整 6 字段且回查正文成立的直接保留；
     * 2) 仅填了 subject（及可选 ledger/status）且与最新正文事实无冲突时，自动补全 6 字段；
     * 3) 若某场 entryStates 仍为空且存在在场人物，按场景 characters 自动挂载经正文核验的在场人物最新状态。
     */
    public static HydratedFacts hydrateForWriting(ChapterPlanItemEntity item, List<ChapterSummaryEntity> history,
                                                int beforeChapter, IStoryRepository repository, Path storyDir) {
        return hydrate(item, history, beforeChapter, repository, storyDir, true, new LinkedHashMap<>(), new VerificationCache());
    }

    /**
     * 为写作阶段装配事实引用，并允许显式控制是否自动补全空入场状态的人物背书（DIRECT 去重用）。
     */
    public static HydratedFacts hydrateForWriting(ChapterPlanItemEntity item, List<ChapterSummaryEntity> history,
                                                int beforeChapter, IStoryRepository repository, Path storyDir,
                                                boolean autoBindCast) {
        return hydrate(item, history, beforeChapter, repository, storyDir, autoBindCast, new LinkedHashMap<>(), new VerificationCache());
    }

    /**
     * 为计划因果核验确定性解析与剔除事实引用：采用与写作/审校完全一致的匹配和正文核验口径，
     * 仅校验并补全候选计划显式声明的 entryStates/constraints，不额外自动挂载未声明的在场人物状态。
     */
    public static HydratedFacts hydrateForPlanReview(ChapterPlanItemEntity item, List<ChapterSummaryEntity> history,
                                                   int beforeChapter, IStoryRepository repository, Path storyDir) {
        return planReviewer(history, beforeChapter, repository, storyDir).apply(item);
    }

    /** 每章独立缓存原文和单条核验结果。每个候选重新解析自己的引用。 */
    public static java.util.function.Function<ChapterPlanItemEntity, HydratedFacts> planReviewer(
            List<ChapterSummaryEntity> history, int beforeChapter, IStoryRepository repository, Path storyDir) {
        Map<Integer, ManuscriptLoad> manuscripts = new LinkedHashMap<>();
        var verified = new VerificationCache();
        return item -> hydrate(item, history, beforeChapter, repository, storyDir, false, manuscripts, verified);
    }

    /** 结构化检查计划集合中的必要前情失败项，供规划、写前与因果审核共用同一解析结果。 */
    public static List<ResolutionEntry> inspectUnsupportedPremises(
            List<ChapterPlanItemEntity> items,
            java.util.function.Function<ChapterPlanItemEntity, HydratedFacts> reviewer) {
        if (items == null || items.isEmpty() || reviewer == null) {
            return List.of();
        }
        List<ResolutionEntry> failures = new ArrayList<>();
        for (var item : items) {
            if (item == null || item.getScenes() == null) continue;
            if (!hasRequiredConstraints(item)) continue;
            HydratedFacts checked = reviewer.apply(item);
            if (checked == null || !checked.filteringActive()) continue;
            failures.addAll(checked.requiredFailures());
        }
        return List.copyOf(failures);
    }

    private static boolean hasRequiredConstraints(ChapterPlanItemEntity item) {
        if (item == null || item.getScenes() == null) {
            return false;
        }
        for (ScenePlan scene : item.getScenes()) {
            if (scene != null && scene.causality() != null
                    && scene.causality().constraints() != null && !scene.causality().constraints().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** 只检查场景明确依赖的前情。可选入场状态缺失仍按原流程剔除。 */
    static String unsupportedPremise(List<ChapterPlanItemEntity> items,
                                     java.util.function.Function<ChapterPlanItemEntity, HydratedFacts> reviewer) {
        if (items == null || items.isEmpty() || reviewer == null) {
            return null;
        }
        for (var item : items) {
            if (item == null || item.getScenes() == null || !hasRequiredConstraints(item)) continue;
            HydratedFacts checked = reviewer.apply(item);
            if (checked == null || !checked.filteringActive()) continue;
            List<ResolutionEntry> failures = checked.requiredFailures();
            if (!failures.isEmpty()) {
                ResolutionEntry first = failures.get(0);
                return formatPremiseFailure(item.getChapterNo(), first);
            }
        }
        return null;
    }

    public static String formatPremiseFailure(Integer chapterNo, ResolutionEntry failure) {
        if (failure == null) {
            return null;
        }
        String chLabel = chapterNo == null ? "" : "第" + chapterNo + "章";
        String sceneLabel = StringUtils.defaultIfBlank(failure.sceneId(), "scene-" + (failure.sceneIndex() + 1));
        String detail = StringUtils.isNotBlank(failure.reason()) ? "（" + failure.reason() + "）" : "";
        return chLabel + "场景" + sceneLabel + "的必要前情引用无法从已提交正文核实" + detail;
    }

    public static String prefixFingerprint(List<ChapterSummaryEntity> history, int beforeChapter) {
        StringBuilder sb = new StringBuilder("before=").append(beforeChapter);
        if (history != null && !history.isEmpty()) {
            history.stream()
                    .filter(s -> s != null && s.getChapterNo() != null
                            && s.getChapterNo() > 0 && s.getChapterNo() < beforeChapter)
                    .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                    .forEach(s -> sb.append('|')
                            .append(s.getChapterNo()).append(':')
                            .append(Objects.toString(s.getManuscriptHash(), ""))
                            .append(':')
                            .append(s.getNarrativeFrame() == null ? "" : Objects.toString(s.getNarrativeFrame().frameHash(), "")));
        }
        return ChapterManuscript.digest(sb.toString());
    }

    private static HydratedFacts hydrate(ChapterPlanItemEntity item, List<ChapterSummaryEntity> history,
                                         int beforeChapter, IStoryRepository repository, Path storyDir,
                                         boolean autoBindCast,
                                         Map<Integer, ManuscriptLoad> manuscriptCache,
                                         VerificationCache verificationCache) {
        String fingerprint = prefixFingerprint(history, beforeChapter);
        if (item == null || !Integer.valueOf(2).equals(item.getSchemaVersion()) || item.getScenes() == null) {
            return new HydratedFacts(item, Set.of(), false, List.of(), fingerprint);
        }
        if (repository == null || storyDir == null) {
            List<ResolutionEntry> unavailableEntries = buildUnavailableEntries(item, "缺少仓储或故事目录，无法核验引用来源");
            return new HydratedFacts(item, Set.of(), false, unavailableEntries, fingerprint);
        }
        List<ChapterSummaryEntity> safeHistory = history == null ? List.of() : history;
        Map<String, FactReference> latestLedger = latestReferences(safeHistory, beforeChapter, verificationCache);
        List<FactReference> characterRefs = CharacterFactReferences.from(safeHistory, beforeChapter);
        List<FactReference> allCandidates = new ArrayList<>(latestLedger.values().size() + characterRefs.size());
        allCandidates.addAll(latestLedger.values());
        allCandidates.addAll(characterRefs);

        Set<FactReference> verified = new LinkedHashSet<>();
        List<ResolutionEntry> resolutionEntries = new ArrayList<>();
        Set<String> requiredCharacterFacts = new LinkedHashSet<>();
        ShortCodeCatalog shortCodeCatalog = null;

        List<ScenePlan> resolvedScenes = new ArrayList<>(item.getScenes().size());
        boolean modified = false;
        for (int sceneIdx = 0; sceneIdx < item.getScenes().size(); sceneIdx++) {
            ScenePlan scene = item.getScenes().get(sceneIdx);
            if (scene == null) {
                resolvedScenes.add(null);
                continue;
            }
            String sceneId = StringUtils.defaultIfBlank(scene.id(), "scene-" + (sceneIdx + 1));
            if (!autoBindCast && scene.causality() != null && scene.causality().steps() != null) {
                for (var step : scene.causality().steps()) {
                    if (step != null && step.requires() != null) requiredCharacterFacts.addAll(step.requires());
                }
            }
            if (shortCodeCatalog == null && hasShortCodeRequest(scene)) {
                shortCodeCatalog = buildShortCodeCatalog(
                        latestLedger, repository, storyDir, manuscriptCache, verificationCache);
            }
            List<FactReference> resolvedEntryStates = resolveFactList(
                    sceneId, sceneIdx, "entryStates", ReferenceRole.OPTIONAL_ENTRY,
                    scene.entryStates(), allCandidates, shortCodeCatalog, repository, storyDir,
                    manuscriptCache, verificationCache, verified, resolutionEntries);
            List<FactReference> resolvedConstraints = scene.causality() != null && scene.causality().constraints() != null
                    ? resolveFactList(sceneId, sceneIdx, "causality.constraints", ReferenceRole.REQUIRED_CONSTRAINT,
                            scene.causality().constraints(), allCandidates, shortCodeCatalog, repository, storyDir,
                            manuscriptCache, verificationCache, verified, resolutionEntries)
                    : null;

            if (autoBindCast && resolvedEntryStates.isEmpty() && scene.characters() != null && !scene.characters().isEmpty()) {
                resolvedEntryStates = autoBindCastReferences(
                        scene.characters(), latestLedger,
                        repository, storyDir, manuscriptCache, verificationCache, verified);
            }

            SceneCausality resolvedCausality = scene.causality();
            if (resolvedCausality != null && resolvedConstraints != null
                    && !resolvedConstraints.equals(resolvedCausality.constraints())) {
                resolvedCausality = resolvedCausality.withConstraints(resolvedConstraints);
                modified = true;
            }
            if (!resolvedEntryStates.equals(scene.entryStates()) || resolvedCausality != scene.causality()) {
                modified = true;
                resolvedScenes.add(new ScenePlan(scene.id(), scene.characters(), scene.intention(), scene.resistance(),
                        resolvedEntryStates, scene.outcome(), scene.function(), scene.milestoneRefs(),
                        scene.location(), scene.time(), resolvedCausality, scene.subtext(), scene.recall()));
            } else {
                resolvedScenes.add(scene);
            }
        }
        // requires 可以单独绑定已投影的人物事实。核实后只提供来源，不改场景的入场状态或约束。
        for (FactReference ref : characterRefs) {
            if ("CHARACTER".equals(ref.ledger()) && requiredCharacterFacts.contains(ref.subject())
                    && !StringUtils.startsWith(ref.status(), "LEGACY/")
                    && verifyCandidateDetailed(ref, repository, storyDir, manuscriptCache, verificationCache).isVerified()) {
                verified.add(ref);
            }
        }
        ChapterPlanItemEntity resolvedItem = !modified ? item : ScenePlanPolicy.copyWithScenes(item, resolvedScenes);
        Map<FactReference, String> windows = new LinkedHashMap<>();
        for (var ref : verified) {
            var load = manuscriptCache.get(ref.chapterNo());
            if (load == null || !load.isOk()) continue;
            String window = uniqueWindow(load.manuscript().content(), ref.evidence());
            if (window != null) windows.put(ref, window);
        }
        return new HydratedFacts(resolvedItem, verified, true, resolutionEntries, fingerprint, windows);
    }

    /** 仅扩展同版原文中唯一的引文，边界止于同段。模糊命中不能代替确切定位。 */
    static String uniqueWindow(String content, String quote) {
        var span = EvidenceMatch.uniqueSpan(quote, content);
        if (span == null) return null;
        int start = span.start(), end = span.end();
        int left = Math.max(content.lastIndexOf('\n', start - 1) + 1, start - 160);
        int next = content.indexOf('\n', end);
        return content.substring(left, Math.min(next < 0 ? content.length() : next, end + 160)).strip();
    }

    private static List<ResolutionEntry> buildUnavailableEntries(ChapterPlanItemEntity item, String reason) {
        List<ResolutionEntry> entries = new ArrayList<>();
        List<ScenePlan> scenes = item.getScenes();
        if (scenes == null) {
            return entries;
        }
        for (int sceneIdx = 0; sceneIdx < scenes.size(); sceneIdx++) {
            ScenePlan scene = scenes.get(sceneIdx);
            if (scene == null) continue;
            String sceneId = StringUtils.defaultIfBlank(scene.id(), "scene-" + (sceneIdx + 1));
            if (scene.entryStates() != null) {
                for (int i = 0; i < scene.entryStates().size(); i++) {
                    entries.add(new ResolutionEntry(sceneId, sceneIdx, "entryStates", i,
                            ReferenceRole.OPTIONAL_ENTRY, scene.entryStates().get(i), null, null,
                            ResolutionStatus.SOURCE_UNAVAILABLE, reason));
                }
            }
            if (scene.causality() != null && scene.causality().constraints() != null) {
                List<FactReference> constraints = scene.causality().constraints();
                for (int i = 0; i < constraints.size(); i++) {
                    entries.add(new ResolutionEntry(sceneId, sceneIdx, "causality.constraints", i,
                            ReferenceRole.REQUIRED_CONSTRAINT, constraints.get(i), null, null,
                            ResolutionStatus.SOURCE_UNAVAILABLE, reason));
                }
            }
        }
        return entries;
    }

    /**
     * 在段计划落盘前将模型选填的目录短编号（如 F1/F2）按本次规划起点快照确定性展开为完整 6 字段正式引用，
     * 防止后续跨章新增摘要导致短编号序号漂移；不触碰无短编号的计划，也不为越界/伪造引用补造来源。
     */
    static void expandShortCodes(List<ChapterPlanItemEntity> chapters, List<ChapterSummaryEntity> history,
                                 int beforeChapter, IStoryRepository repository, Path storyDir) {
        if (chapters == null || chapters.isEmpty() || repository == null || storyDir == null) {
            return;
        }
        boolean anyShortCode = false;
        for (ChapterPlanItemEntity item : chapters) {
            if (item == null || !Integer.valueOf(2).equals(item.getSchemaVersion()) || item.getScenes() == null) {
                continue;
            }
            for (ScenePlan scene : item.getScenes()) {
                if (hasShortCodeRequest(scene)) {
                    anyShortCode = true;
                    break;
                }
            }
            if (anyShortCode) break;
        }
        if (!anyShortCode) {
            return;
        }
        List<ChapterSummaryEntity> safeHistory = history == null ? List.of() : history;
        var verificationCache = new VerificationCache();
        Map<String, FactReference> latestLedger = latestReferences(safeHistory, beforeChapter, verificationCache);
        Map<String, FactReference> shortCodeIndex = buildShortCodeCatalog(
                latestLedger, repository, storyDir, new LinkedHashMap<>(), verificationCache).index();
        for (ChapterPlanItemEntity item : chapters) {
            if (item == null || !Integer.valueOf(2).equals(item.getSchemaVersion()) || item.getScenes() == null) {
                continue;
            }
            boolean itemModified = false;
            List<ScenePlan> expandedScenes = new ArrayList<>(item.getScenes().size());
            for (ScenePlan scene : item.getScenes()) {
                if (scene == null || !hasShortCodeRequest(scene)) {
                    expandedScenes.add(scene);
                    continue;
                }
                List<FactReference> expandedEntryStates = expandFactListShortCodes(
                        scene.entryStates(), shortCodeIndex, true);
                SceneCausality causality = scene.causality();
                SceneCausality expandedCausality = causality;
                if (causality != null && causality.constraints() != null) {
                    List<FactReference> expandedConstraints = expandFactListShortCodes(
                            causality.constraints(), shortCodeIndex, false);
                    if (!expandedConstraints.equals(causality.constraints())) {
                        expandedCausality = causality.withConstraints(expandedConstraints);
                    }
                }
                if (!expandedEntryStates.equals(scene.entryStates()) || expandedCausality != causality) {
                    itemModified = true;
                    expandedScenes.add(new ScenePlan(scene.id(), scene.characters(), scene.intention(),
                            scene.resistance(), expandedEntryStates, scene.outcome(), scene.function(),
                            scene.milestoneRefs(), scene.location(), scene.time(), expandedCausality, scene.subtext(), scene.recall()));
                } else {
                    expandedScenes.add(scene);
                }
            }
            if (itemModified) {
                item.setScenes(expandedScenes);
            }
        }
    }

    private static List<FactReference> expandFactListShortCodes(List<FactReference> refs,
                                                                Map<String, FactReference> shortCodeIndex,
                                                                boolean dropUnmatchedShortCode) {
        if (refs == null || refs.isEmpty()) {
            return refs == null ? List.of() : refs;
        }
        List<FactReference> result = new ArrayList<>(refs.size());
        for (FactReference ref : refs) {
            if (isShortCodeRequest(ref)) {
                String code = normalizeShortCode(ref.subject());
                FactReference matched = shortCodeIndex.get(code);
                if (matched != null) {
                    result.add(matched);
                } else if (!dropUnmatchedShortCode) {
                    result.add(ref);
                }
            } else {
                result.add(ref);
            }
        }
        return result;
    }

    private static boolean hasShortCodeRequest(ScenePlan scene) {
        if (scene == null) {
            return false;
        }
        if (scene.entryStates() != null) {
            for (FactReference ref : scene.entryStates()) {
                if (isShortCodeRequest(ref)) return true;
            }
        }
        if (scene.causality() != null && scene.causality().constraints() != null) {
            for (FactReference ref : scene.causality().constraints()) {
                if (isShortCodeRequest(ref)) return true;
            }
        }
        return false;
    }

    static boolean isShortCodeRequest(FactReference ref) {
        if (ref == null || ref.chapterNo() != null
                || StringUtils.isNotBlank(ref.ledger())
                || StringUtils.isNotBlank(ref.status())
                || StringUtils.isNotBlank(ref.manuscriptHash())) {
            return false;
        }
        String subject = StringUtils.trimToEmpty(ref.subject());
        if (!FACT_SHORT_CODE.matcher(subject).matches()) {
            return false;
        }
        return StringUtils.isBlank(ref.evidence()) || ref.evidence().trim().equalsIgnoreCase(subject);
    }

    private static String normalizeShortCode(String subject) {
        return StringUtils.trimToEmpty(subject).toUpperCase(java.util.Locale.ROOT);
    }

    /** 与 select + renderCompactCatalog 完全同源构建短编号索引（F1..F10），保证所见即所选。 */
    private static ShortCodeCatalog buildShortCodeCatalog(Map<String, FactReference> latestLedger,
                                                          IStoryRepository repository, Path storyDir,
                                                          Map<Integer, ManuscriptLoad> manuscriptCache,
                                                          VerificationCache verificationCache) {
        Map<String, FactReference> index = new LinkedHashMap<>();
        boolean sawUnavailable = false;
        if (latestLedger == null || latestLedger.isEmpty()) {
            return new ShortCodeCatalog(index, false);
        }
        for (FactReference cand : latestLedger.values()) {
            if (cand == null || StringUtils.isBlank(cand.subject()) || StringUtils.isBlank(cand.status())) {
                continue;
            }
            VerificationOutcome outcome = verifyCandidateDetailed(
                    cand, repository, storyDir, manuscriptCache, verificationCache);
            if (outcome.isVerified()) {
                index.put("F" + (index.size() + 1), cand);
                if (index.size() >= COMPACT_CATALOG_LIMIT) {
                    break;
                }
            } else if (outcome.status() == ResolutionStatus.SOURCE_UNAVAILABLE) {
                sawUnavailable = true;
            }
        }
        return new ShortCodeCatalog(index, sawUnavailable);
    }

    private static List<FactReference> resolveFactList(String sceneId,
                                                       int sceneIndex,
                                                       String fieldPath,
                                                       ReferenceRole role,
                                                       List<FactReference> requested,
                                                       List<FactReference> candidates,
                                                       ShortCodeCatalog shortCodeCatalog,
                                                       IStoryRepository repository, Path storyDir,
                                                       Map<Integer, ManuscriptLoad> manuscriptCache,
                                                       VerificationCache verificationCache,
                                                       Set<FactReference> verified,
                                                       List<ResolutionEntry> entries) {
        if (requested == null || requested.isEmpty()) {
            return List.of();
        }
        List<FactReference> resolved = new ArrayList<>();
        for (int idx = 0; idx < requested.size(); idx++) {
            FactReference ref = requested.get(idx);
            if (ref == null || StringUtils.isBlank(ref.subject())) {
                entries.add(new ResolutionEntry(sceneId, sceneIndex, fieldPath, idx, role,
                        ref, null, null, ResolutionStatus.INVALID_REQUEST, "引用缺少主体"));
                continue;
            }
            if (isShortCodeRequest(ref)) {
                String code = normalizeShortCode(ref.subject());
                FactReference byCode = shortCodeCatalog == null ? null : shortCodeCatalog.index().get(code);
                if (byCode != null) {
                    resolved.add(byCode);
                    verified.add(byCode);
                    entries.add(new ResolutionEntry(sceneId, sceneIndex, fieldPath, idx, role,
                            ref, byCode, byCode, ResolutionStatus.VERIFIED, "短编号已核验"));
                } else {
                    boolean unavailable = shortCodeCatalog != null && shortCodeCatalog.sawUnavailable();
                    entries.add(new ResolutionEntry(sceneId, sceneIndex, fieldPath, idx, role,
                            ref, null, null,
                            unavailable ? ResolutionStatus.SOURCE_UNAVAILABLE : ResolutionStatus.NOT_FOUND,
                            unavailable ? "构建短编号目录时存在正文不可读" : "短编号" + code + "不在当前有效事实目录中"));
                }
                continue;
            }
            MatchOutcome match = matchCandidateDetailed(ref, candidates);
            if (match.matched() == null) {
                entries.add(new ResolutionEntry(sceneId, sceneIndex, fieldPath, idx, role,
                        ref, null, match.currentCandidate(), match.status(), match.reason()));
                continue;
            }
            VerificationOutcome outcome = verifyCandidateDetailed(
                    match.matched(), repository, storyDir, manuscriptCache, verificationCache);
            if (outcome.isVerified()) {
                ResolutionStatus finalStatus = match.status() == ResolutionStatus.VERIFIED_FORMAT_REBOUND
                        ? ResolutionStatus.VERIFIED_FORMAT_REBOUND
                        : ResolutionStatus.VERIFIED;
                String finalReason = finalStatus == ResolutionStatus.VERIFIED_FORMAT_REBOUND
                        ? match.reason() : "已通过正文核验";
                resolved.add(match.matched());
                verified.add(match.matched());
                entries.add(new ResolutionEntry(sceneId, sceneIndex, fieldPath, idx, role,
                        ref, match.matched(), match.matched(), finalStatus, finalReason));
            } else {
                entries.add(new ResolutionEntry(sceneId, sceneIndex, fieldPath, idx, role,
                        ref, null, match.matched(), outcome.status(), outcome.reason()));
            }
        }
        return resolved;
    }

    private static MatchOutcome matchCandidateDetailed(FactReference ref, List<FactReference> candidates) {
        boolean hasFullIdentity = ref.chapterNo() != null
                && StringUtils.isNotBlank(ref.manuscriptHash())
                && StringUtils.isNotBlank(ref.evidence());
        if (hasFullIdentity) {
            for (FactReference cand : candidates) {
                if (ref.equals(cand)) {
                    return new MatchOutcome(cand, cand, ResolutionStatus.VERIFIED, "精确匹配当前来源");
                }
            }
            // 来源身份（账本、章号、稿件哈希、主体、规范化引文）一致时，检查是否仅展示格式差异。
            List<FactReference> sameSource = new ArrayList<>();
            String reqSubject = semanticText(ref.subject());
            String reqLedger = StringUtils.trimToNull(ref.ledger());
            String reqEvidence = EvidenceMatch.normalize(ref.evidence());
            boolean reqLegacyProjection = StringUtils.startsWith(ref.status(), "LEGACY/");
            for (FactReference cand : candidates) {
                if (cand == null) continue;
                if (!reqLegacyProjection && StringUtils.startsWith(cand.status(), "LEGACY/")) continue;
                if (reqLedger != null && !reqLedger.equalsIgnoreCase(StringUtils.trimToEmpty(cand.ledger()))) {
                    continue;
                }
                if (!Objects.equals(ref.chapterNo(), cand.chapterNo())) continue;
                if (!Objects.equals(ref.manuscriptHash(), cand.manuscriptHash())) continue;
                if (!reqSubject.equals(semanticText(cand.subject()))) continue;
                if (!reqEvidence.isEmpty() && !reqEvidence.equals(EvidenceMatch.normalize(cand.evidence()))) continue;
                sameSource.add(cand);
            }
            if (sameSource.size() > 1) {
                return new MatchOutcome(null, null, ResolutionStatus.AMBIGUOUS, "同源存在多条候选，无法唯一分辨");
            }
            if (sameSource.size() == 1) {
                FactReference cand = sameSource.get(0);
                if (semanticText(ref.status()).equals(semanticText(cand.status()))) {
                    return new MatchOutcome(cand, cand, ResolutionStatus.VERIFIED, "同源状态一致");
                }
                if (isSafeFormattingVariation(ref.status(), cand.status())) {
                    return new MatchOutcome(cand, cand, ResolutionStatus.VERIFIED_FORMAT_REBOUND,
                            "来源与引文一致，仅展示格式存在安全版式差异，已重绑至规范版本");
                }
                return new MatchOutcome(null, cand, ResolutionStatus.STATUS_CHANGED,
                        "同源状态已实质变更：原要求「" + StringUtils.defaultString(ref.status())
                                + "」，当前为「" + StringUtils.defaultString(cand.status()) + "」");
            }
            // 同源不存在：查同主体最新记录，区分前缀不可核验、状态变更与来源版本被撤回/替代。
            List<FactReference> subjectLatest = findCandidatesByFields(ref.ledger(), null, ref.subject(), null, candidates);
            if (subjectLatest.size() > 1) {
                return new MatchOutcome(null, null, ResolutionStatus.AMBIGUOUS, "主体存在多条候选且原来源已失效");
            }
            if (subjectLatest.size() == 1) {
                FactReference latest = subjectLatest.get(0);
                if (latest.chapterNo() == null || StringUtils.isBlank(latest.manuscriptHash())
                        || StringUtils.isBlank(latest.evidence())) {
                    return new MatchOutcome(null, latest, ResolutionStatus.UNVERIFIABLE_PREFIX,
                            "主体最新记录缺少章号、稿件哈希或引文，无法核验原来源");
                }
                if (!semanticText(ref.status()).equals(semanticText(latest.status()))
                        && !isSafeFormattingVariation(ref.status(), latest.status())) {
                    return new MatchOutcome(null, latest, ResolutionStatus.STATUS_CHANGED,
                            "主体「" + ref.subject() + "」最新状态已变更为第" + latest.chapterNo()
                                    + "章「" + latest.status() + "」");
                }
                return new MatchOutcome(null, latest, ResolutionStatus.NOT_FOUND,
                        "原引用来源（第" + ref.chapterNo() + "章）已被撤销或替换");
            }
            return new MatchOutcome(null, null, ResolutionStatus.NOT_FOUND,
                    "在当前历史前缀中找不到主体「" + ref.subject() + "」的有效来源");
        }

        MatchOutcome direct = matchByFields(ref.ledger(), ref.chapterNo(), ref.subject(), ref.status(), candidates);
        if (direct.matched() != null || direct.status() == ResolutionStatus.AMBIGUOUS) {
            return direct;
        }
        // 兼容规划模型把来源章号写在 status 末尾（如「……（第5章）」）而未填 chapterNo 的旧格式：
        // 提取尾注章号并剥离括号后缀，再严格做唯一匹配，仍须通过后续正文证据核验。
        if (ref.chapterNo() == null && StringUtils.isNotBlank(ref.status())) {
            Matcher m = TRAILING_CHAPTER_NOTE.matcher(ref.status());
            if (m.find()) {
                try {
                    int parsedChapter = Integer.parseInt(m.group(1));
                    if (parsedChapter > 0) {
                        String strippedStatus = ref.status().substring(0, m.start()).trim();
                        return matchByFields(ref.ledger(), parsedChapter, ref.subject(), strippedStatus, candidates);
                    }
                } catch (NumberFormatException ignored) {
                    return direct;
                }
            }
        }
        return direct;
    }

    private static MatchOutcome matchByFields(String ledger, Integer chapterNo,
                                              String subject, String status,
                                              List<FactReference> candidates) {
        String reqSubject = semanticText(subject);
        if (reqSubject.isEmpty()) {
            return new MatchOutcome(null, null, ResolutionStatus.INVALID_REQUEST, "引用缺少主体");
        }
        String reqStatus = semanticText(status);
        List<FactReference> exactHits = findCandidatesByFields(ledger, chapterNo, subject, status, candidates);
        if (exactHits.size() == 1) {
            return new MatchOutcome(exactHits.get(0), exactHits.get(0), ResolutionStatus.VERIFIED, "按字段唯一匹配");
        }
        if (exactHits.size() > 1) {
            return new MatchOutcome(null, null, ResolutionStatus.AMBIGUOUS, "匹配到多条候选，无法唯一分辨");
        }
        if (!reqStatus.isEmpty()) {
            List<FactReference> sameSubjectHits = findCandidatesByFields(ledger, chapterNo, subject, null, candidates);
            if (sameSubjectHits.size() == 1) {
                FactReference cand = sameSubjectHits.get(0);
                if (isSafeFormattingVariation(status, cand.status())) {
                    return new MatchOutcome(cand, cand, ResolutionStatus.VERIFIED_FORMAT_REBOUND,
                            "仅展示格式存在安全版式差异，已重绑至规范版本");
                }
                if (cand.chapterNo() == null || StringUtils.isBlank(cand.manuscriptHash())
                        || StringUtils.isBlank(cand.evidence())) {
                    return new MatchOutcome(null, cand, ResolutionStatus.UNVERIFIABLE_PREFIX,
                            "主体最新记录缺少核验来源");
                }
                return new MatchOutcome(null, cand, ResolutionStatus.STATUS_CHANGED,
                        "主体「" + subject + "」状态不匹配：要求「" + status + "」，当前为「" + cand.status() + "」");
            }
            if (sameSubjectHits.size() > 1) {
                List<FactReference> formatHits = sameSubjectHits.stream()
                        .filter(c -> isSafeFormattingVariation(status, c.status()))
                        .toList();
                if (formatHits.size() == 1) {
                    return new MatchOutcome(formatHits.get(0), formatHits.get(0),
                            ResolutionStatus.VERIFIED_FORMAT_REBOUND, "仅展示格式存在安全版式差异，已重绑至规范版本");
                }
                return new MatchOutcome(null, null, ResolutionStatus.AMBIGUOUS, "存在多条同主体候选，无法唯一分辨");
            }
        }
        return new MatchOutcome(null, null, ResolutionStatus.NOT_FOUND,
                "当前历史中找不到主体「" + subject + "」的对应来源");
    }

    private static List<FactReference> findCandidatesByFields(String ledger, Integer chapterNo,
                                                            String subject, String status,
                                                            List<FactReference> candidates) {
        String reqSubject = semanticText(subject);
        if (reqSubject.isEmpty()) {
            return List.of();
        }
        String reqLedger = StringUtils.trimToNull(ledger);
        String reqStatus = semanticText(status);
        List<FactReference> hits = new ArrayList<>();
        for (FactReference cand : candidates) {
            if (cand == null) continue;
            if (reqLedger != null && !reqLedger.equalsIgnoreCase(StringUtils.trimToEmpty(cand.ledger()))) {
                continue;
            }
            // 人物投影会再展示一份带 LEGACY/ 前缀的三账本记录。按目录定位时只取原始账本，
            // 不把同一来源误判为两条候选，也不能借投影回退到已过期版本。
            if (reqStatus.isEmpty() && StringUtils.startsWith(cand.status(), "LEGACY/")) continue;
            String candSubject = semanticText(cand.subject());
            if (!reqSubject.equals(candSubject)) {
                continue;
            }
            if (chapterNo != null && !Objects.equals(chapterNo, cand.chapterNo())) {
                continue;
            }
            if (!reqStatus.isEmpty() && !reqStatus.equals(semanticText(cand.status()))) {
                continue;
            }
            hits.add(cand);
        }
        return hits;
    }

    /**
     * 安全版式差异判定：仅允许空白、全半角等 NFKC 版式归一及末尾句号/分号差异。
     * 严禁剥离句中标点、问号/叹号、否定词、数值、条件、人物或方向变化。
     */
    static boolean isSafeFormattingVariation(String requestedStatus, String canonicalStatus) {
        if (StringUtils.isBlank(requestedStatus) || StringUtils.isBlank(canonicalStatus)) {
            return false;
        }
        if (EvidenceMatch.hasNegation(requestedStatus) != EvidenceMatch.hasNegation(canonicalStatus)) {
            return false;
        }
        String normA = normalizeFormattingOnly(requestedStatus);
        String normB = normalizeFormattingOnly(canonicalStatus);
        return !normA.isEmpty() && normA.equals(normB);
    }

    private static String normalizeFormattingOnly(String text) {
        String nfkc = java.text.Normalizer.normalize(StringUtils.defaultString(text), java.text.Normalizer.Form.NFKC)
                .replaceAll("[\\s\\p{Z}]+", "").trim();
        int end = nfkc.length();
        while (end > 0) {
            char c = nfkc.charAt(end - 1);
            if (c == '。' || c == '.' || c == ';' || c == '；') {
                end--;
            } else {
                break;
            }
        }
        return nfkc.substring(0, end);
    }

    private static List<FactReference> autoBindCastReferences(List<String> characters,
                                                              Map<String, FactReference> latestLedger,
                                                              IStoryRepository repository, Path storyDir,
                                                              Map<Integer, ManuscriptLoad> manuscriptCache,
                                                              VerificationCache verificationCache,
                                                              Set<FactReference> verified) {
        Set<String> castKeys = new LinkedHashSet<>();
        for (String c : characters) {
            String key = semanticText(c);
            if (!key.isEmpty()) {
                castKeys.add(key);
            }
        }
        if (castKeys.isEmpty()) {
            return List.of();
        }
        List<FactReference> bound = new ArrayList<>();
        for (String castKey : castKeys) {
            FactReference ledgerChar = latestLedger.get("CHARACTER:" + castKey);
            if (ledgerChar != null && verifyCandidateDetailed(ledgerChar, repository, storyDir,
                    manuscriptCache, verificationCache).isVerified()) {
                bound.add(ledgerChar);
                verified.add(ledgerChar);
            }
        }
        return bound;
    }

    private static VerificationOutcome verifyCandidateDetailed(FactReference reference, IStoryRepository repository,
                                                               Path storyDir,
                                                               Map<Integer, ManuscriptLoad> manuscripts,
                                                               VerificationCache verificationCache) {
        VerificationOutcome cached = verificationCache.results.get(reference);
        if (cached != null) {
            return cached;
        }
        if (reference.chapterNo() == null || StringUtils.isBlank(reference.manuscriptHash())
                || StringUtils.isBlank(reference.evidence())) {
            VerificationOutcome outcome = new VerificationOutcome(
                    ResolutionStatus.UNVERIFIABLE_PREFIX, "来源记录缺少章号、稿件哈希或引文");
            verificationCache.results.put(reference, outcome);
            return outcome;
        }
        if (!manuscripts.containsKey(reference.chapterNo())) {
            if (manuscripts.size() >= MAX_SOURCE_CHAPTERS) {
                return new VerificationOutcome(ResolutionStatus.SOURCE_UNAVAILABLE,
                        "超出单次正文核验章数上限（" + MAX_SOURCE_CHAPTERS + "）");
            }
            manuscripts.put(reference.chapterNo(), readManuscriptWithStatus(repository, storyDir, reference.chapterNo()));
        }
        ManuscriptLoad load = manuscripts.get(reference.chapterNo());
        if (load == null || !load.isOk()) {
            VerificationOutcome outcome = new VerificationOutcome(
                    ResolutionStatus.SOURCE_UNAVAILABLE,
                    load == null ? "第" + reference.chapterNo() + "章正文不可读" : load.detail());
            verificationCache.results.put(reference, outcome);
            return outcome;
        }
        ChapterManuscript manuscript = load.manuscript();
        if (manuscript.chapterNo() != reference.chapterNo() || !manuscript.hash().equals(reference.manuscriptHash())) {
            VerificationOutcome outcome = new VerificationOutcome(
                    ResolutionStatus.HASH_MISMATCH, "第" + reference.chapterNo() + "章正文稿件哈希已变化");
            verificationCache.results.put(reference, outcome);
            return outcome;
        }
        var state = verificationCache.states.get(reference);
        if (state != null && !FactAuthority.isWorldFact(state, manuscript.content())) {
            var rejected = new VerificationOutcome(ResolutionStatus.EVIDENCE_MISMATCH, "原文只能作为线索，不能确立客观前提");
            verificationCache.results.put(reference, rejected);
            return rejected;
        }
        if (state == null && !EvidenceMatch.verify(reference.evidence(), manuscript.content())) {
            VerificationOutcome outcome = new VerificationOutcome(
                    ResolutionStatus.EVIDENCE_MISMATCH, "第" + reference.chapterNo() + "章正文无法核实引文");
            verificationCache.results.put(reference, outcome);
            return outcome;
        }
        VerificationOutcome ok = new VerificationOutcome(ResolutionStatus.VERIFIED, "已通过正文核验");
        verificationCache.results.put(reference, ok);
        return ok;
    }

    /** 写作只核验当前场景引用到的事实。旧引用、裸描述或无可信来源的内容不能成为写作事实。 */
    public static Set<FactReference> verifyForWriting(ChapterPlanItemEntity item, List<ChapterSummaryEntity> history,
                                                      int beforeChapter, IStoryRepository repository, Path storyDir) {
        if (item == null || !Integer.valueOf(2).equals(item.getSchemaVersion()) || item.getScenes() == null
                || history == null || history.isEmpty() || repository == null || storyDir == null) {
            return Set.of();
        }
        Set<FactReference> requested = new LinkedHashSet<>();
        for (var scene : item.getScenes()) {
            if (scene == null) continue;
            requested.addAll(scene.entryStates());
            if (scene.causality() != null && scene.causality().constraints() != null) {
                requested.addAll(scene.causality().constraints());
            }
        }
        if (requested.isEmpty()) return Set.of();
        var cache = new VerificationCache();
        List<FactReference> candidates = latestReferences(history, beforeChapter, cache).values().stream()
                .filter(requested::contains)
                .toList();
        return Set.copyOf(readVerified(candidates, repository, storyDir, candidates.size(), cache));
    }

    private static Map<String, FactReference> latestReferences(List<ChapterSummaryEntity> history, int beforeChapter, VerificationCache cache) {
        Map<String, FactReference> latest = new LinkedHashMap<>();
        // 尊重 v2 叙事帧中已接管物品属性的 END/SUSPEND 断点：绝不向旧 itemStates 回溯复活旧值。
        if (history != null && !history.isEmpty() && beforeChapter > 1) {
            var view = cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay
                    .through(history, beforeChapter - 1);
            if (!view.factStates().isEmpty()) {
                for (var proj : view.factStates().values()) {
                    if (proj != null && !proj.isConfirmed() && StringUtils.isNotBlank(proj.objectKey())) {
                        String key = "ITEM:" + semanticText(proj.objectKey());
                        latest.putIfAbsent(key, new FactReference("ITEM", proj.chapterNo(), null,
                                proj.objectKey(),
                                proj.status() == cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay.FactStatus.ENDED
                                        ? "已终止" : "待核",
                                null));
                    }
                }
            }
        }
        history.stream().filter(summary -> summary != null && summary.getChapterNo() != null
                        && summary.getChapterNo() > 0 && summary.getChapterNo() < beforeChapter)
                .sorted(Comparator.comparing(ChapterSummaryEntity::getChapterNo).reversed())
                .forEach(summary -> {
                    add(latest, cache, summary, "CHARACTER", summary.getCharacterStates());
                    add(latest, cache, summary, "ITEM", summary.getItemStates());
                    add(latest, cache, summary, "FACTION", summary.getFactionStates());
                });
        return latest;
    }

    private static List<FactReference> readVerified(Iterable<FactReference> references, IStoryRepository repository,
                                                    Path storyDir, int maxEntries, VerificationCache verificationCache) {
        Map<Integer, ManuscriptLoad> manuscripts = new LinkedHashMap<>();
        List<FactReference> selected = new ArrayList<>();
        for (FactReference reference : references) {
            if (verifyCandidateDetailed(reference, repository, storyDir, manuscripts, verificationCache).isVerified()) {
                selected.add(reference);
                if (selected.size() >= maxEntries) break;
            }
        }
        return List.copyOf(selected);
    }

    private static ManuscriptLoad readManuscriptWithStatus(IStoryRepository repository, Path storyDir, int chapterNo) {
        try {
            var chapter = repository.readChapter(storyDir, chapterNo);
            if (chapter == null) {
                return new ManuscriptLoad(LoadState.NOT_FOUND, null, "第" + chapterNo + "章正文文件缺失");
            }
            return new ManuscriptLoad(LoadState.OK, ChapterManuscript.of(chapter), null);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("读取事实引用来源时中断");
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception unavailable) {
            log.warn("第 {} 章事实引用来源读取失败，跳过该章引用", chapterNo, unavailable);
            return new ManuscriptLoad(LoadState.UNAVAILABLE, null,
                    "第" + chapterNo + "章正文读取异常：" + unavailable.getMessage());
        }
    }

    private static ChapterManuscript readManuscript(IStoryRepository repository, Path storyDir, int chapterNo) {
        ManuscriptLoad load = readManuscriptWithStatus(repository, storyDir, chapterNo);
        return load.isOk() ? load.manuscript() : null;
    }

    private static void add(Map<String, FactReference> latest, VerificationCache cache, ChapterSummaryEntity summary, String ledger,
                            List<ChapterSummaryEntity.StateEntry> states) {
        if (states == null) return;
        for (var state : states) {
            if (state == null || StringUtils.isBlank(state.getName()) || StringUtils.isBlank(state.getStatus())) continue;
            // 最新记录即使缺 hash/证据也占据该主体，不能回退旧状态冒充当前状态。
            FactReference ref = new FactReference(ledger, summary.getChapterNo(), summary.getManuscriptHash(),
                    state.getName(), state.getStatus(), state.getEvidence());
            if (latest.putIfAbsent(ledger + ":" + semanticText(state.getName()), ref) == null) {
                cache.states.put(ref, state);
            }
        }
    }

    /** 只消除排版噪声（全角半角与空白），不做同义改写或包含匹配。 */
    private static String semanticText(String text) {
        return java.text.Normalizer.normalize(StringUtils.defaultString(text), java.text.Normalizer.Form.NFKC)
                .replaceAll("[\\s\\p{Z}]+", "").trim();
    }

    public static String render(List<FactReference> references) {
        if (references == null || references.isEmpty()) return "";
        List<FactReference> rendered = references.stream().filter(Objects::nonNull).toList();
        if (rendered.isEmpty()) return "";
        return "【可引用的正式事实】仅在当前场景需要时，将下方对象的六个字段原样复制到 entryStates 或 constraints。"
                + "这些是已有来源，可以不引用。\n"
                + JSON.toJSONString(rendered);
    }

    /** 有界紧凑事实目录：只展示短编号及 ledger/subject/status/章号（不含 hash 与正文引文），供规划按号选择而无需手抄状态或编造哈希。 */
    public static String renderCompactCatalog(List<FactReference> references, int maxEntries) {
        if (references == null || references.isEmpty() || maxEntries <= 0) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        for (FactReference ref : references) {
            if (ref == null || StringUtils.isBlank(ref.subject()) || StringUtils.isBlank(ref.status())) {
                continue;
            }
            lines.add("- F" + (lines.size() + 1) + " [" + StringUtils.defaultIfBlank(ref.ledger(), "FACT") + "] "
                    + ref.subject().trim() + "：" + ref.status().trim()
                    + (ref.chapterNo() == null ? "" : "（第" + ref.chapterNo() + "章）"));
            if (lines.size() >= maxEntries) {
                break;
            }
        }
        if (lines.isEmpty()) {
            return "";
        }
        return "【可引用事实目录】仅在场景需要时在 entryStates/constraints 填写短编号（如 [\"F1\",\"F3\"]，也兼容 {\"ledger\",\"subject\",\"chapterNo\"}），程序将自动核验并展开来源；无需引用的字段保持 []。\n"
                + String.join("\n", lines);
    }
}
