package cn.novel.yonren.domain.novel.service.armory.plan;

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

    private FactReferenceSource() {}

    public static List<FactReference> select(List<ChapterSummaryEntity> history, int beforeChapter,
                                             IStoryRepository repository, Path storyDir, int maxEntries) {
        if (history == null || history.isEmpty() || repository == null || storyDir == null || maxEntries <= 0) {
            return List.of();
        }
        return readVerified(latestReferences(history, beforeChapter).values(), repository, storyDir, maxEntries);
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

    /** 写作与审校确定性装配结果：resolvedItem 仅为内存渲染副本，严禁回写替换原始计划条目（以免改动 planHash）。 */
    public record HydratedFacts(ChapterPlanItemEntity resolvedItem, Set<FactReference> verifiedReferences,
                                boolean filteringActive) {
        public HydratedFacts(ChapterPlanItemEntity resolvedItem, Set<FactReference> verifiedReferences) {
            this(resolvedItem, verifiedReferences, true);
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
        return hydrate(item, history, beforeChapter, repository, storyDir, true, new LinkedHashMap<>(), new LinkedHashMap<>());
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
        Map<Integer, ChapterManuscript> manuscripts = new LinkedHashMap<>();
        Map<FactReference, Boolean> verified = new LinkedHashMap<>();
        return item -> hydrate(item, history, beforeChapter, repository, storyDir, false, manuscripts, verified);
    }

    /** 只检查场景明确依赖的前情。可选入场状态缺失仍按原流程剔除。 */
    static String unsupportedPremise(List<ChapterPlanItemEntity> items,
                                     java.util.function.Function<ChapterPlanItemEntity, HydratedFacts> reviewer) {
        for (var item : items) {
            if (item.getScenes() == null) continue;
            HydratedFacts checked = null;
            for (int i = 0; i < item.getScenes().size(); i++) {
                var scene = item.getScenes().get(i);
                if (scene == null || scene.causality() == null) continue;
                var required = scene.causality().constraints();
                if (required == null || required.isEmpty()) continue;
                if (checked == null) checked = reviewer.apply(item);
                if (!checked.filteringActive()) break;
                var verified = checked.resolvedItem().getScenes().get(i).causality().constraints();
                if (verified.size() != required.size()) {
                    return "第" + item.getChapterNo() + "章场景" + scene.id()
                            + "的必要前情引用无法从已提交正文核实";
                }
            }
        }
        return null;
    }

    private static HydratedFacts hydrate(ChapterPlanItemEntity item, List<ChapterSummaryEntity> history,
                                         int beforeChapter, IStoryRepository repository, Path storyDir,
                                         boolean autoBindCast,
                                          Map<Integer, ChapterManuscript> manuscriptCache,
                                          Map<FactReference, Boolean> verificationCache) {
        if (item == null || !Integer.valueOf(2).equals(item.getSchemaVersion()) || item.getScenes() == null
                || repository == null || storyDir == null) {
            return new HydratedFacts(item, Set.of(), false);
        }
        List<ChapterSummaryEntity> safeHistory = history == null ? List.of() : history;
        Map<String, FactReference> latestLedger = latestReferences(safeHistory, beforeChapter);
        List<FactReference> characterRefs = CharacterFactReferences.from(safeHistory, beforeChapter);
        List<FactReference> allCandidates = new ArrayList<>(latestLedger.values().size() + characterRefs.size());
        allCandidates.addAll(latestLedger.values());
        allCandidates.addAll(characterRefs);

        Set<FactReference> verified = new LinkedHashSet<>();
        Map<String, FactReference> shortCodeIndex = null;

        List<ScenePlan> resolvedScenes = new ArrayList<>(item.getScenes().size());
        boolean modified = false;
        for (ScenePlan scene : item.getScenes()) {
            if (scene == null) {
                resolvedScenes.add(null);
                continue;
            }
            if (shortCodeIndex == null && hasShortCodeRequest(scene)) {
                shortCodeIndex = buildShortCodeIndex(
                        latestLedger, repository, storyDir, manuscriptCache, verificationCache);
            }
            List<FactReference> resolvedEntryStates = resolveFactList(
                    scene.entryStates(), allCandidates, shortCodeIndex, repository, storyDir,
                    manuscriptCache, verificationCache, verified);
            List<FactReference> resolvedConstraints = scene.causality() != null && scene.causality().constraints() != null
                    ? resolveFactList(scene.causality().constraints(), allCandidates, shortCodeIndex, repository, storyDir,
                            manuscriptCache, verificationCache, verified)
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
                        scene.location(), scene.time(), resolvedCausality, scene.subtext()));
            } else {
                resolvedScenes.add(scene);
            }
        }
        ChapterPlanItemEntity resolvedItem = !modified ? item : ScenePlanPolicy.copyWithScenes(item, resolvedScenes);
        return new HydratedFacts(resolvedItem, Set.copyOf(verified), true);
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
        Map<String, FactReference> latestLedger = latestReferences(safeHistory, beforeChapter);
        Map<String, FactReference> shortCodeIndex = buildShortCodeIndex(
                latestLedger, repository, storyDir, new LinkedHashMap<>(), new LinkedHashMap<>());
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
                            scene.milestoneRefs(), scene.location(), scene.time(), expandedCausality, scene.subtext()));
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
    private static Map<String, FactReference> buildShortCodeIndex(Map<String, FactReference> latestLedger,
                                                                  IStoryRepository repository, Path storyDir,
                                                                  Map<Integer, ChapterManuscript> manuscriptCache,
                                                                  Map<FactReference, Boolean> verificationCache) {
        Map<String, FactReference> index = new LinkedHashMap<>();
        if (latestLedger == null || latestLedger.isEmpty()) {
            return index;
        }
        for (FactReference cand : latestLedger.values()) {
            if (cand == null || StringUtils.isBlank(cand.subject()) || StringUtils.isBlank(cand.status())) {
                continue;
            }
            if (verifyCandidate(cand, repository, storyDir, manuscriptCache, verificationCache)) {
                index.put("F" + (index.size() + 1), cand);
                if (index.size() >= COMPACT_CATALOG_LIMIT) {
                    break;
                }
            }
        }
        return index;
    }

    private static List<FactReference> resolveFactList(List<FactReference> requested,
                                                       List<FactReference> candidates,
                                                       Map<String, FactReference> shortCodeIndex,
                                                       IStoryRepository repository, Path storyDir,
                                                       Map<Integer, ChapterManuscript> manuscriptCache,
                                                       Map<FactReference, Boolean> verificationCache,
                                                       Set<FactReference> verified) {
        if (requested == null || requested.isEmpty()) {
            return List.of();
        }
        List<FactReference> resolved = new ArrayList<>();
        for (FactReference ref : requested) {
            if (ref == null || StringUtils.isBlank(ref.subject())) {
                continue;
            }
            if (isShortCodeRequest(ref)) {
                FactReference byCode = shortCodeIndex == null ? null : shortCodeIndex.get(normalizeShortCode(ref.subject()));
                if (byCode != null) {
                    resolved.add(byCode);
                    verified.add(byCode);
                }
                continue;
            }
            FactReference matched = matchUniqueCandidate(ref, candidates);
            if (matched != null && verifyCandidate(matched, repository, storyDir, manuscriptCache, verificationCache)) {
                resolved.add(matched);
                verified.add(matched);
            }
        }
        return resolved;
    }

    private static FactReference matchUniqueCandidate(FactReference ref, List<FactReference> candidates) {
        boolean hasFullIdentity = ref.chapterNo() != null
                && StringUtils.isNotBlank(ref.manuscriptHash())
                && StringUtils.isBlank(ref.evidence()) == false;
        if (hasFullIdentity) {
            return candidates.stream().filter(ref::equals).findFirst().orElse(null);
        }
        FactReference direct = findUniqueByFields(ref.ledger(), ref.chapterNo(), ref.subject(), ref.status(), candidates);
        if (direct != null) {
            return direct;
        }
        // 兼容规划模型把来源章号写在 status 末尾（如「……（第5章）」）而未填 chapterNo 的旧格式：
        // 提取尾注章号并剥离括号后缀，再严格做唯一精确匹配，仍须通过后续正文证据核验。
        if (ref.chapterNo() == null && StringUtils.isNotBlank(ref.status())) {
            Matcher m = TRAILING_CHAPTER_NOTE.matcher(ref.status());
            if (m.find()) {
                try {
                    int parsedChapter = Integer.parseInt(m.group(1));
                    if (parsedChapter > 0) {
                        String strippedStatus = ref.status().substring(0, m.start()).trim();
                        return findUniqueByFields(ref.ledger(), parsedChapter, ref.subject(), strippedStatus, candidates);
                    }
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static FactReference findUniqueByFields(String ledger, Integer chapterNo,
                                                    String subject, String status,
                                                    List<FactReference> candidates) {
        String reqSubject = semanticText(subject);
        if (reqSubject.isEmpty()) {
            return null;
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
            if (hits.size() > 1) {
                return null; // 多个候选歧义时不猜
            }
        }
        return hits.size() == 1 ? hits.get(0) : null;
    }

    private static List<FactReference> autoBindCastReferences(List<String> characters,
                                                              Map<String, FactReference> latestLedger,
                                                              IStoryRepository repository, Path storyDir,
                                                              Map<Integer, ChapterManuscript> manuscriptCache,
                                                              Map<FactReference, Boolean> verificationCache,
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
            if (ledgerChar != null && verifyCandidate(ledgerChar, repository, storyDir, manuscriptCache, verificationCache)) {
                bound.add(ledgerChar);
                verified.add(ledgerChar);
            }
        }
        return bound;
    }

    private static boolean verifyCandidate(FactReference reference, IStoryRepository repository, Path storyDir,
                                           Map<Integer, ChapterManuscript> manuscripts,
                                           Map<FactReference, Boolean> verificationCache) {
        Boolean cached = verificationCache.get(reference);
        if (cached != null) {
            return cached;
        }
        if (reference.chapterNo() == null || StringUtils.isBlank(reference.manuscriptHash())
                || StringUtils.isBlank(reference.evidence())) {
            verificationCache.put(reference, false);
            return false;
        }
        if (!manuscripts.containsKey(reference.chapterNo())) {
            if (manuscripts.size() >= MAX_SOURCE_CHAPTERS) {
                return false;
            }
            manuscripts.put(reference.chapterNo(), readManuscript(repository, storyDir, reference.chapterNo()));
        }
        var manuscript = manuscripts.get(reference.chapterNo());
        boolean ok = manuscript != null && manuscript.chapterNo() == reference.chapterNo()
                && manuscript.hash().equals(reference.manuscriptHash())
                && EvidenceMatch.verify(reference.evidence(), manuscript.content());
        verificationCache.put(reference, ok);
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
        List<FactReference> candidates = latestReferences(history, beforeChapter).values().stream()
                .filter(requested::contains)
                .toList();
        return Set.copyOf(readVerified(candidates, repository, storyDir, candidates.size()));
    }

    private static Map<String, FactReference> latestReferences(List<ChapterSummaryEntity> history, int beforeChapter) {
        Map<String, FactReference> latest = new LinkedHashMap<>();
        history.stream().filter(summary -> summary != null && summary.getChapterNo() != null
                        && summary.getChapterNo() > 0 && summary.getChapterNo() < beforeChapter)
                .sorted(Comparator.comparing(ChapterSummaryEntity::getChapterNo).reversed())
                .forEach(summary -> {
                    add(latest, summary, "CHARACTER", summary.getCharacterStates());
                    add(latest, summary, "ITEM", summary.getItemStates());
                    add(latest, summary, "FACTION", summary.getFactionStates());
                });
        return latest;
    }

    private static List<FactReference> readVerified(Iterable<FactReference> references, IStoryRepository repository,
                                                    Path storyDir, int maxEntries) {
        Map<Integer, ChapterManuscript> manuscripts = new LinkedHashMap<>();
        Map<FactReference, Boolean> verificationCache = new LinkedHashMap<>();
        List<FactReference> selected = new ArrayList<>();
        for (FactReference reference : references) {
            if (verifyCandidate(reference, repository, storyDir, manuscripts, verificationCache)) {
                selected.add(reference);
                if (selected.size() >= maxEntries) break;
            }
        }
        return List.copyOf(selected);
    }

    private static ChapterManuscript readManuscript(IStoryRepository repository, Path storyDir, int chapterNo) {
        try {
            var chapter = repository.readChapter(storyDir, chapterNo);
            return chapter == null ? null : ChapterManuscript.of(chapter);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("读取事实引用来源时中断");
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception unavailable) {
            log.warn("第 {} 章事实引用来源读取失败，跳过该章引用", chapterNo, unavailable);
            return null;
        }
    }

    private static void add(Map<String, FactReference> latest, ChapterSummaryEntity summary, String ledger,
                            List<ChapterSummaryEntity.StateEntry> states) {
        if (states == null) return;
        for (var state : states) {
            if (state == null || StringUtils.isBlank(state.getName()) || StringUtils.isBlank(state.getStatus())) continue;
            // 最新记录即使缺 hash/证据也占据该主体，不能回退旧状态冒充当前状态。
            latest.putIfAbsent(ledger + ":" + semanticText(state.getName()),
                    new FactReference(ledger, summary.getChapterNo(), summary.getManuscriptHash(),
                            state.getName(), state.getStatus(), state.getEvidence()));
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
