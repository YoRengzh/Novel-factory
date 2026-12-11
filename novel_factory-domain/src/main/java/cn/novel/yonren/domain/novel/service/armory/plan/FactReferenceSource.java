package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.plan.FactReference;
import cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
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

/** 有界正式事实引用供给；仅复制现有版本与证据，不调用模型生成依据。 */
@Slf4j
public final class FactReferenceSource {
    private static final int MAX_SOURCE_CHAPTERS = 24;

    private FactReferenceSource() {}

    public static List<FactReference> select(List<ChapterSummaryEntity> history, int beforeChapter,
                                             IStoryRepository repository, Path storyDir, int maxEntries) {
        if (history == null || history.isEmpty() || repository == null || storyDir == null || maxEntries <= 0) {
            return List.of();
        }
        return readVerified(latestReferences(history, beforeChapter).values(), repository, storyDir, maxEntries);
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
        return hydrate(item, history, beforeChapter, repository, storyDir, true);
    }

    /**
     * 为计划因果核验确定性解析与剔除事实引用：采用与写作/审校完全一致的匹配和正文核验口径，
     * 仅校验并补全候选计划显式声明的 entryStates/constraints，不额外自动挂载未声明的在场人物状态。
     */
    public static HydratedFacts hydrateForPlanReview(ChapterPlanItemEntity item, List<ChapterSummaryEntity> history,
                                                   int beforeChapter, IStoryRepository repository, Path storyDir) {
        return hydrate(item, history, beforeChapter, repository, storyDir, false);
    }

    private static HydratedFacts hydrate(ChapterPlanItemEntity item, List<ChapterSummaryEntity> history,
                                         int beforeChapter, IStoryRepository repository, Path storyDir,
                                         boolean autoBindCast) {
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

        Map<Integer, ChapterManuscript> manuscriptCache = new LinkedHashMap<>();
        Map<FactReference, Boolean> verificationCache = new LinkedHashMap<>();
        Set<FactReference> verified = new LinkedHashSet<>();

        List<ScenePlan> resolvedScenes = new ArrayList<>(item.getScenes().size());
        boolean modified = false;
        for (ScenePlan scene : item.getScenes()) {
            if (scene == null) {
                resolvedScenes.add(null);
                continue;
            }
            List<FactReference> resolvedEntryStates = resolveFactList(
                    scene.entryStates(), allCandidates, repository, storyDir, manuscriptCache, verificationCache, verified);
            List<FactReference> resolvedConstraints = scene.causality() != null && scene.causality().constraints() != null
                    ? resolveFactList(scene.causality().constraints(), allCandidates, repository, storyDir,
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
                resolvedCausality = new SceneCausality(
                        resolvedCausality.actors(), resolvedCausality.steps(), resolvedCausality.terms(),
                        resolvedConstraints, resolvedCausality.verificationObligations());
                modified = true;
            }
            if (!resolvedEntryStates.equals(scene.entryStates()) || resolvedCausality != scene.causality()) {
                modified = true;
                resolvedScenes.add(new ScenePlan(scene.id(), scene.characters(), scene.intention(), scene.resistance(),
                        resolvedEntryStates, scene.outcome(), scene.function(), scene.milestoneRefs(),
                        scene.location(), scene.time(), resolvedCausality));
            } else {
                resolvedScenes.add(scene);
            }
        }
        ChapterPlanItemEntity resolvedItem = !modified ? item : ChapterPlanItemEntity.builder()
                .chapterNo(item.getChapterNo())
                .title(item.getTitle())
                .goal(item.getGoal())
                .characters(item.getCharacters())
                .keyEvents(item.getKeyEvents())
                .dialogueScenes(item.getDialogueScenes())
                .endingHook(item.getEndingHook())
                .timeAdvance(item.getTimeAdvance())
                .chapterType(item.getChapterType())
                .suspenseBeat(item.getSuspenseBeat())
                .mainLineAdvance(item.getMainLineAdvance())
                .schemaVersion(item.getSchemaVersion())
                .scenes(resolvedScenes)
                .build();
        return new HydratedFacts(resolvedItem, Set.copyOf(verified), true);
    }

    private static List<FactReference> resolveFactList(List<FactReference> requested,
                                                       List<FactReference> candidates,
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
                && StringUtils.isNotBlank(ref.evidence());
        if (hasFullIdentity) {
            return candidates.stream().filter(ref::equals).findFirst().orElse(null);
        }
        String reqSubject = semanticText(ref.subject());
        if (reqSubject.isEmpty()) {
            return null;
        }
        String reqLedger = StringUtils.trimToNull(ref.ledger());
        String reqStatus = semanticText(ref.status());
        List<FactReference> hits = new ArrayList<>();
        for (FactReference cand : candidates) {
            if (cand == null) continue;
            if (reqLedger != null && !reqLedger.equalsIgnoreCase(StringUtils.trimToEmpty(cand.ledger()))) {
                continue;
            }
            String candSubject = semanticText(cand.subject());
            if (!reqSubject.equals(candSubject)) {
                continue;
            }
            if (ref.chapterNo() != null && !Objects.equals(ref.chapterNo(), cand.chapterNo())) {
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
                && manuscript.content().contains(reference.evidence());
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
        List<FactReference> selected = new ArrayList<>();
        for (FactReference reference : references) {
            if (StringUtils.isBlank(reference.manuscriptHash()) || StringUtils.isBlank(reference.evidence())) continue;
            if (!manuscripts.containsKey(reference.chapterNo())) {
                if (manuscripts.size() >= MAX_SOURCE_CHAPTERS) continue;
                manuscripts.put(reference.chapterNo(), readManuscript(repository, storyDir, reference.chapterNo()));
            }
            var manuscript = manuscripts.get(reference.chapterNo());
            if (manuscript != null && manuscript.chapterNo() == reference.chapterNo()
                    && manuscript.hash().equals(reference.manuscriptHash())
                    && manuscript.content().contains(reference.evidence())) {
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

    /** 有界紧凑事实目录：只展示 ledger/subject/status/章号（不含 hash 与正文引文），供规划按需引用而无需编造哈希。 */
    public static String renderCompactCatalog(List<FactReference> references, int maxEntries) {
        if (references == null || references.isEmpty() || maxEntries <= 0) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        for (FactReference ref : references) {
            if (ref == null || StringUtils.isBlank(ref.subject()) || StringUtils.isBlank(ref.status())) {
                continue;
            }
            lines.add("- [" + StringUtils.defaultIfBlank(ref.ledger(), "FACT") + "] "
                    + ref.subject().trim() + "：" + ref.status().trim()
                    + (ref.chapterNo() == null ? "" : "（第" + ref.chapterNo() + "章）"));
            if (lines.size() >= maxEntries) {
                break;
            }
        }
        if (lines.isEmpty()) {
            return "";
        }
        return "【可引用事实目录】仅在场景需要时在 entryStates/constraints 填写 {\"ledger\",\"subject\",\"status\"}，程序将自动核验补全来源；无需引用的字段保持 []。\n"
                + String.join("\n", lines);
    }
}
