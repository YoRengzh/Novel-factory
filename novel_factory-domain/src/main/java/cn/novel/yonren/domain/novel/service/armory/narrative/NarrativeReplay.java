package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange;
import cn.novel.yonren.domain.novel.model.valobj.narrative.FactChange;
import cn.novel.yonren.domain.novel.model.valobj.narrative.FactEventLink;
import cn.novel.yonren.domain.novel.model.valobj.narrative.NarrativeDiagnostic;
import cn.novel.yonren.domain.novel.model.valobj.narrative.NarrativeFrame;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 确定性叙事帧重放引擎：
 * <p>从已提交摘要前缀按章重建当前活跃事件、暂放事件、已关闭事件、未消费后果、停滞复查列表与阶段裁决；
 * 严格校验证文稿件哈希与前帧链哈希，绝不因缺帧把旧书误判为已完成。
 */
public final class NarrativeReplay {

    private static final int DEFAULT_STALL_THRESHOLD = 2;
    /** 仅对已知旧版候选拒收格式做限定映射，不能明确分类的历史异常一律保守处理。 */
    private static final Pattern LEGACY_CANDIDATE_REJECTED = Pattern.compile(
            "^候选(\\d+)(?:缺少唯一、明确的本章原文|仅有主观证据|缺少独立问题或父事件|事件编号或状态无效|缺少有效后果引用"
                    + "|引文为空或过短|引文未在正文连续命中|引文在正文出现多次，无法唯一定位|稿件版本不匹配"
                    + "|归因非EXPLICIT_NARRATION|事件类型不支持|所在句命中主观或未发生词.*)$");

    private NarrativeReplay() {
    }

    /** 对象+属性唯一键：已接管试点属性按该粒度隔离读写，绝不因单属性接管丢掉整本旧账。 */
    public record FactPropertyKey(String objectKey, FactChange.Attribute attribute) {
    }

    /** 属性在当前截点的投影状态：区分已确认、明确终止与挂起待核，均不得向前查找复活旧值。 */
    public enum FactStatus {
        CONFIRMED,
        ENDED,
        SUSPENDED
    }

    public record FactProjection(
            String objectKey,
            FactChange.Attribute attribute,
            FactStatus status,
            String value,
            String relatedEntity,
            String versionId,
            int chapterNo,
            cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef evidenceRef,
            String reason,
            List<String> historyVersionIds) {
        public FactProjection {
            historyVersionIds = historyVersionIds == null ? List.of() : List.copyOf(historyVersionIds);
        }

        public boolean isConfirmed() {
            return status == FactStatus.CONFIRMED;
        }
    }

    /** 确定性重放产出的内存只读叙事视图；缓存失效时可随时丢弃重算。 */
    public record NarrativeView(
            int throughChapter,
            String lastFrameHash,
            int baseThroughChapter,
            Map<String, EventLifecyclePolicy.EventState> events,
            Map<String, String> eventAliases,
            List<String> openEventIds,
            List<String> dormantEventIds,
            List<String> closedEventIds,
            List<String> unconsumedConsequences,
            List<String> stallReviewEventIds,
            List<String> dueRecheckEventIds,
            List<String> pendingVerifications,
            Map<String, StageDecision> latestDecisions,
            String viewHash,
            List<NarrativeDiagnostic> diagnostics,
            Set<String> untrustedEventIds,
            Set<String> staleObjectiveIds,
            Integer firstCorruptedChapter,
            Map<FactPropertyKey, FactProjection> factStates,
            Map<String, FactChange> factVersions,
            List<FactEventLink> factEventLinks,
            String factPrefixFingerprint) {

        public NarrativeView(
                int throughChapter,
                String lastFrameHash,
                int baseThroughChapter,
                Map<String, EventLifecyclePolicy.EventState> events,
                Map<String, String> eventAliases,
                List<String> openEventIds,
                List<String> dormantEventIds,
                List<String> closedEventIds,
                List<String> unconsumedConsequences,
                List<String> stallReviewEventIds,
                List<String> dueRecheckEventIds,
                List<String> pendingVerifications,
                Map<String, StageDecision> latestDecisions,
                String viewHash) {
            this(throughChapter, lastFrameHash, baseThroughChapter, events, eventAliases,
                    openEventIds, dormantEventIds, closedEventIds, unconsumedConsequences,
                    stallReviewEventIds, dueRecheckEventIds, pendingVerifications, latestDecisions,
                    viewHash, List.of(), Set.of(), Set.of(), null,
                    Map.of(), Map.of(), List.of(), null);
        }

        public NarrativeView(
                int throughChapter,
                String lastFrameHash,
                int baseThroughChapter,
                Map<String, EventLifecyclePolicy.EventState> events,
                Map<String, String> eventAliases,
                List<String> openEventIds,
                List<String> dormantEventIds,
                List<String> closedEventIds,
                List<String> unconsumedConsequences,
                List<String> stallReviewEventIds,
                List<String> dueRecheckEventIds,
                List<String> pendingVerifications,
                Map<String, StageDecision> latestDecisions,
                String viewHash,
                List<NarrativeDiagnostic> diagnostics,
                Set<String> untrustedEventIds,
                Set<String> staleObjectiveIds,
                Integer firstCorruptedChapter) {
            this(throughChapter, lastFrameHash, baseThroughChapter, events, eventAliases,
                    openEventIds, dormantEventIds, closedEventIds, unconsumedConsequences,
                    stallReviewEventIds, dueRecheckEventIds, pendingVerifications, latestDecisions,
                    viewHash, diagnostics, untrustedEventIds, staleObjectiveIds, firstCorruptedChapter,
                    Map.of(), Map.of(), List.of(), null);
        }

        public NarrativeView {
            events = events == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(events));
            eventAliases = eventAliases == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(eventAliases));
            openEventIds = openEventIds == null ? List.of() : List.copyOf(openEventIds);
            dormantEventIds = dormantEventIds == null ? List.of() : List.copyOf(dormantEventIds);
            closedEventIds = closedEventIds == null ? List.of() : List.copyOf(closedEventIds);
            unconsumedConsequences = unconsumedConsequences == null ? List.of() : List.copyOf(unconsumedConsequences);
            stallReviewEventIds = stallReviewEventIds == null ? List.of() : List.copyOf(stallReviewEventIds);
            dueRecheckEventIds = dueRecheckEventIds == null ? List.of() : List.copyOf(dueRecheckEventIds);
            pendingVerifications = pendingVerifications == null ? List.of() : List.copyOf(pendingVerifications);
            latestDecisions = latestDecisions == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(latestDecisions));
            diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
            untrustedEventIds = untrustedEventIds == null ? Set.of() : Collections.unmodifiableSet(new LinkedHashSet<>(untrustedEventIds));
            staleObjectiveIds = staleObjectiveIds == null ? Set.of() : Collections.unmodifiableSet(new LinkedHashSet<>(staleObjectiveIds));
            factStates = factStates == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(factStates));
            factVersions = factVersions == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(factVersions));
            factEventLinks = factEventLinks == null ? List.of() : List.copyOf(factEventLinks);
        }

        public FactProjection factOf(String objectKey, FactChange.Attribute attribute) {
            if (objectKey == null || attribute == null) {
                return null;
            }
            return factStates.get(new FactPropertyKey(objectKey.trim(), attribute));
        }

        public boolean isFactManaged(String objectKey, FactChange.Attribute attribute) {
            return factOf(objectKey, attribute) != null;
        }

        public boolean hasManagedFactForObject(String objectKey) {
            if (objectKey == null || objectKey.isBlank() || factStates.isEmpty()) {
                return false;
            }
            String key = objectKey.trim();
            return factStates.keySet().stream().anyMatch(k -> key.equals(k.objectKey()));
        }

        public boolean isObjectBlockedByBreakpoint(String objectKey) {
            if (objectKey == null || objectKey.isBlank() || factStates.isEmpty()) {
                return false;
            }
            String key = objectKey.trim();
            return factStates.values().stream()
                    .anyMatch(p -> key.equals(p.objectKey()) && !p.isConfirmed());
        }

        public List<FactProjection> factStatesOfObject(String objectKey) {
            if (objectKey == null || objectKey.isBlank() || factStates.isEmpty()) {
                return List.of();
            }
            String key = objectKey.trim();
            return factStates.values().stream().filter(p -> key.equals(p.objectKey())).toList();
        }

        public boolean isFactVersionConfirmed(String versionId) {
            if (versionId == null || versionId.isBlank()) {
                return false;
            }
            return factVersions.containsKey(versionId);
        }

        public EventLifecyclePolicy.EventState eventOf(String eventId) {
            String canonical = EventLifecyclePolicy.resolveCanonicalId(eventId, eventAliases);
            return events.get(canonical);
        }

        public boolean isClosed(String eventId) {
            EventLifecyclePolicy.EventState state = eventOf(eventId);
            return state != null && state.status() == StoryEvent.Status.CLOSED;
        }

        public boolean isDormant(String eventId) {
            EventLifecyclePolicy.EventState state = eventOf(eventId);
            return state != null && state.status() == StoryEvent.Status.DORMANT;
        }

        /** 是否存在真正影响正式历史的待核异常（已排除普通候选拒收 CANDIDATE_REJECTED）。 */
        public boolean hasPendingVerifications() {
            return !pendingVerifications.isEmpty();
        }

        public boolean hasHistoryCorruption() {
            return firstCorruptedChapter != null;
        }

        /** 历史损坏时给出可恢复的最后可信章号；无损坏返回 throughChapter。 */
        public int recoverableThroughChapter() {
            return firstCorruptedChapter == null ? throughChapter : Math.max(0, firstCorruptedChapter - 1);
        }

        /** 指定章区间 [1..chapterNo] 是否未发生历史帧损坏/断链/哈希冲突。 */
        public boolean isHistoryTrustedThrough(Integer chapterNo) {
            if (firstCorruptedChapter == null) {
                return true;
            }
            int limit = chapterNo == null ? throughChapter : chapterNo;
            return limit < firstCorruptedChapter;
        }

        /** 指定事件在当前视图中是否可信（未因事件依赖失效或历史损坏区间受影响）。 */
        public boolean isEventTrusted(String eventId) {
            if (eventId == null || eventId.isBlank()) {
                return false;
            }
            if (firstCorruptedChapter != null) {
                return false;
            }
            String canonical = EventLifecyclePolicy.resolveCanonicalId(eventId, eventAliases);
            return !untrustedEventIds.contains(canonical);
        }

        /** 指定阶段/卷目标在给定证据截点前是否可信（区间未损坏且目标证据未过期）。 */
        public boolean isObjectiveTrusted(String objectiveId, Integer through) {
            if (objectiveId == null || objectiveId.isBlank()) {
                return false;
            }
            return isHistoryTrustedThrough(through) && !staleObjectiveIds.contains(objectiveId);
        }

        public List<NarrativeDiagnostic> diagnosticsOf(NarrativeDiagnostic.Category category) {
            if (category == null || diagnostics.isEmpty()) {
                return List.of();
            }
            return diagnostics.stream().filter(d -> d != null && d.category() == category).toList();
        }

        public List<EventLifecyclePolicy.EventState> openEvents() {
            List<EventLifecyclePolicy.EventState> list = new ArrayList<>(openEventIds.size());
            for (String id : openEventIds) {
                EventLifecyclePolicy.EventState s = events.get(id);
                if (s != null) {
                    list.add(s);
                }
            }
            return Collections.unmodifiableList(list);
        }

        public StageDecision decisionFor(StageDecision.Scope scope, String objectiveId) {
            if (scope == null || objectiveId == null) {
                return null;
            }
            return latestDecisions.get(decisionKey(scope, objectiveId));
        }
    }

    public static NarrativeView through(List<ChapterSummaryEntity> summaries, int throughChapter) {
        return through(summaries, throughChapter, DEFAULT_STALL_THRESHOLD);
    }

    public static NarrativeView through(List<ChapterSummaryEntity> summaries, int throughChapter, int stallReviewAfterTouches) {
        Map<Integer, ChapterSummaryEntity> byChapter = new TreeMap<>();
        List<String> pendingVerifications = new ArrayList<>();
        List<NarrativeDiagnostic> diagnostics = new ArrayList<>();
        Set<String> untrustedEventIds = new LinkedHashSet<>();
        Set<String> staleObjectiveIds = new LinkedHashSet<>();
        Integer firstCorruptedChapter = null;

        if (summaries != null && throughChapter > 0) {
            for (ChapterSummaryEntity summary : summaries) {
                if (summary == null || summary.getChapterNo() == null) {
                    continue;
                }
                int chNo = summary.getChapterNo();
                if (chNo <= 0 || chNo > throughChapter) {
                    continue;
                }
                if (byChapter.containsKey(chNo)) {
                    String msg = "第" + chNo + "章摘要重复，重放已取后者";
                    pendingVerifications.add(msg);
                    diagnostics.add(NarrativeDiagnostic.historyCorrupted(chNo, null, msg));
                    firstCorruptedChapter = firstCorruptedChapter == null ? chNo : Math.min(firstCorruptedChapter, chNo);
                }
                byChapter.put(chNo, summary);
            }
        }

        Map<String, EventLifecyclePolicy.EventState> events = new LinkedHashMap<>();
        Map<String, String> aliases = new LinkedHashMap<>();
        Set<String> seenChangeIds = new HashSet<>();
        Set<String> consumedConsequences = new HashSet<>();
        Map<String, StageDecision> latestDecisions = new LinkedHashMap<>();
        Map<FactPropertyKey, FactProjection> factStates = new LinkedHashMap<>();
        Map<String, FactChange> factVersions = new LinkedHashMap<>();
        Set<String> brokenFactVersionIds = new HashSet<>();
        List<FactEventLink> factEventLinks = new ArrayList<>();
        String lastFrameHash = NarrativeFrame.GENESIS_HASH;
        int baseThroughChapter = 0;
        boolean sawValidFrame = false;
        int lastValidChapter = 0;

        for (Map.Entry<Integer, ChapterSummaryEntity> entry : byChapter.entrySet()) {
            int chNo = entry.getKey();
            ChapterSummaryEntity summary = entry.getValue();
            if (summary.getNarrativeDiagnostics() != null) {
                for (NarrativeDiagnostic diag : summary.getNarrativeDiagnostics()) {
                    if (diag == null || diag.category() == null) continue;
                    diagnostics.add(diag);
                    switch (diag.category()) {
                        case CANDIDATE_REJECTED -> {
                            // 普通未入库候选拒收仅记诊断，不污染正式历史 pendingVerifications
                        }
                        case EVENT_DEPENDENCY_INVALID -> {
                            if (diag.eventId() != null && !diag.eventId().isBlank()) {
                                untrustedEventIds.add(diag.eventId());
                            }
                            if (diag.dependencyId() != null && !diag.dependencyId().isBlank()) {
                                untrustedEventIds.add(diag.dependencyId());
                            }
                            pendingVerifications.add("第" + chNo + "章" + (diag.reason() == null ? "事件依赖失效" : diag.reason()));
                        }
                        case STAGE_EVIDENCE_STALE -> {
                            if (diag.objectiveId() != null && !diag.objectiveId().isBlank()) {
                                staleObjectiveIds.add(diag.objectiveId());
                            }
                            pendingVerifications.add("第" + chNo + "章" + (diag.reason() == null ? "阶段证据已变动" : diag.reason()));
                        }
                        case HISTORY_CORRUPTED -> {
                            int corruptCh = diag.chapterNo() == null ? chNo : diag.chapterNo();
                            firstCorruptedChapter = firstCorruptedChapter == null ? corruptCh : Math.min(firstCorruptedChapter, corruptCh);
                            pendingVerifications.add("第" + chNo + "章" + (diag.reason() == null ? "历史帧损坏" : diag.reason()));
                        }
                    }
                }
            }
            if (summary.getNarrativePending() != null) {
                for (String reason : summary.getNarrativePending()) {
                    if (reason == null || reason.isBlank()) continue;
                    Matcher legacyRejected = LEGACY_CANDIDATE_REJECTED.matcher(reason.trim());
                    if (legacyRejected.matches()) {
                        diagnostics.add(NarrativeDiagnostic.candidateRejected(chNo, Integer.parseInt(legacyRejected.group(1)), reason));
                    } else {
                        String msg = "第" + chNo + "章" + reason;
                        pendingVerifications.add(msg);
                        diagnostics.add(NarrativeDiagnostic.historyCorrupted(chNo, null, "历史待核异常：" + reason));
                        firstCorruptedChapter = firstCorruptedChapter == null ? chNo : Math.min(firstCorruptedChapter, chNo);
                    }
                }
            }
            NarrativeFrame frame = summary.getNarrativeFrame();
            if (frame == null) {
                continue;
            }
            if (frame.schemaVersion() != null
                    && (frame.schemaVersion() < NarrativeFrame.SCHEMA_VERSION
                    || frame.schemaVersion() > NarrativeFrame.SCHEMA_VERSION_V2)) {
                String msg = "第" + chNo + "章帧版本 v" + frame.schemaVersion() + " 不受当前程序支持，请升级后再读写";
                pendingVerifications.add(msg);
                diagnostics.add(NarrativeDiagnostic.historyCorrupted(chNo, null, msg));
                firstCorruptedChapter = firstCorruptedChapter == null ? chNo : Math.min(firstCorruptedChapter, chNo);
                continue;
            }
            if (!Objects.equals(frame.chapterNo(), chNo)) {
                String msg = "第" + chNo + "章帧章号不匹配：" + frame.chapterNo();
                pendingVerifications.add(msg);
                diagnostics.add(NarrativeDiagnostic.historyCorrupted(chNo, null, msg));
                firstCorruptedChapter = firstCorruptedChapter == null ? chNo : Math.min(firstCorruptedChapter, chNo);
                continue;
            }
            if (summary.getManuscriptHash() == null || summary.getManuscriptHash().isBlank()
                    || !summary.getManuscriptHash().equals(frame.manuscriptHash())) {
                String msg = "第" + chNo + "章帧与正文稿件哈希不匹配，已拒绝旧帧";
                pendingVerifications.add(msg);
                diagnostics.add(NarrativeDiagnostic.historyCorrupted(chNo, null, msg));
                firstCorruptedChapter = firstCorruptedChapter == null ? chNo : Math.min(firstCorruptedChapter, chNo);
                continue;
            }
            String computedHash = NarrativeHashSupport.frameHash(frame);
            if (frame.frameHash() != null && !frame.frameHash().equals(computedHash)) {
                String msg = "第" + chNo + "章帧完整性哈希校验失败，疑似损坏";
                pendingVerifications.add(msg);
                diagnostics.add(NarrativeDiagnostic.historyCorrupted(chNo, null, msg));
                firstCorruptedChapter = firstCorruptedChapter == null ? chNo : Math.min(firstCorruptedChapter, chNo);
                continue;
            }
            if (sawValidFrame && chNo > lastValidChapter + 1) {
                int gapStart = lastValidChapter + 1;
                String msg = "帧缺口 " + gapStart + "-" + (chNo - 1);
                pendingVerifications.add(msg);
                diagnostics.add(NarrativeDiagnostic.historyCorrupted(gapStart, gapStart + "-" + (chNo - 1), msg));
                firstCorruptedChapter = firstCorruptedChapter == null ? gapStart : Math.min(firstCorruptedChapter, gapStart);
            }
            if (sawValidFrame) {
                if (!Objects.equals(frame.previousHash(), lastFrameHash)) {
                    String msg = "第" + chNo + "章前帧哈希断链（FRAME_CHAIN_BROKEN），拒绝异分支帧";
                    pendingVerifications.add(msg);
                    diagnostics.add(NarrativeDiagnostic.historyCorrupted(chNo, null, msg));
                    firstCorruptedChapter = firstCorruptedChapter == null ? chNo : Math.min(firstCorruptedChapter, chNo);
                    continue;
                }
            } else {
                if (frame.previousHash() != null && !NarrativeFrame.GENESIS_HASH.equals(frame.previousHash())) {
                    String msg = "首个有效帧（第" + chNo + "章）previousHash 非 GENESIS";
                    pendingVerifications.add(msg);
                    diagnostics.add(NarrativeDiagnostic.historyCorrupted(chNo, null, msg));
                    firstCorruptedChapter = firstCorruptedChapter == null ? chNo : Math.min(firstCorruptedChapter, chNo);
                    continue;
                }
                if (frame.baseThroughChapter() != null) {
                    baseThroughChapter = frame.baseThroughChapter();
                } else {
                    baseThroughChapter = Math.max(0, chNo - 1);
                }
                sawValidFrame = true;
            }

            if (frame.newDefinitions() != null) {
                for (StoryEvent def : frame.newDefinitions()) {
                    if (def == null || def.eventId() == null || def.eventId().isBlank()) {
                        continue;
                    }
                    String canonical = EventLifecyclePolicy.resolveCanonicalId(def.eventId(), aliases);
                    if (!events.containsKey(canonical)) {
                        events.put(canonical, new EventLifecyclePolicy.EventState(
                                def, StoryEvent.Status.PROPOSED, null,
                                null, chNo, null, 0,
                                null, null, null, List.of(), List.of()));
                    }
                }
            }

            EventLifecyclePolicy.OrderedChanges ordered = EventLifecyclePolicy.orderChapterChanges(frame.changes());
            for (var amb : ordered.ambiguities()) {
                String id = EventLifecyclePolicy.resolveCanonicalId(amb.eventId(), aliases);
                untrustedEventIds.add(id);
                pendingVerifications.add(amb.reason());
                diagnostics.add(NarrativeDiagnostic.eventDependencyInvalid(chNo, id, null, amb.reason()));
            }
            for (EventChange chg : ordered.ordered()) {
                EventChange normalized = chg.chapterNo() != null ? chg : new EventChange(
                        chg.changeId(), chg.eventId(), chg.kind(), chg.outcome(), chNo,
                        chg.evidenceRefs(), chg.causeIds(), chg.changedFacts(), chg.consequenceRefs(),
                        chg.wakeCondition(), chg.recheckAfterChapter(), chg.mergedIntoEventId(), chg.note());
                EventLifecyclePolicy.ApplyOutcome outcome = EventLifecyclePolicy.applyChange(
                        events, aliases, seenChangeIds, normalized, frame.manuscriptHash());
                if (outcome.rejected() && outcome.diagnostic() != null) {
                    pendingVerifications.add(outcome.diagnostic());
                    String badId = normalized.eventId() == null ? null
                            : EventLifecyclePolicy.resolveCanonicalId(normalized.eventId(), aliases);
                    if (badId != null) {
                        untrustedEventIds.add(badId);
                    }
                    diagnostics.add(NarrativeDiagnostic.eventDependencyInvalid(chNo, badId, null, outcome.diagnostic()));
                } else if (outcome.applied() && normalized.causeIds() != null) {
                    consumedConsequences.addAll(normalized.causeIds());
                }
            }

            if (frame.factChanges() != null && !frame.factChanges().isEmpty()) {
                replayChapterFactChanges(chNo, frame, factStates, factVersions, brokenFactVersionIds,
                        diagnostics, pendingVerifications);
            }
            if (frame.factEventLinks() != null && !frame.factEventLinks().isEmpty()) {
                for (FactEventLink link : frame.factEventLinks()) {
                    if (link != null) {
                        factEventLinks.add(link);
                    }
                }
            }

            if (frame.stageDecisions() != null) {
                for (StageDecision decision : frame.stageDecisions()) {
                    if (decision != null && decision.scope() != null && decision.objectiveId() != null) {
                        if (!Objects.equals(decision.chapterNo(), chNo)
                                || !Objects.equals(decision.manuscriptHash(), frame.manuscriptHash())
                                || decision.evidenceRangeFingerprint() != null
                                && !NarrativeEvidenceRange.matches(decision.evidenceRangeFingerprint(), byChapter.values())) {
                            String msg = "第" + chNo + "章裁决依据已变动";
                            pendingVerifications.add(msg);
                            staleObjectiveIds.add(decision.objectiveId());
                            diagnostics.add(NarrativeDiagnostic.stageEvidenceStale(chNo, decision.objectiveId(),
                                    decision.revision(), decision.evidenceRangeFingerprint(), msg));
                            continue;
                        }
                        latestDecisions.put(decisionKey(decision.scope(), decision.objectiveId()), decision);
                    }
                }
            }
            lastValidChapter = chNo;
            lastFrameHash = frame.frameHash() != null ? frame.frameHash() : computedHash;
        }

        if (sawValidFrame && lastValidChapter < throughChapter) {
            int gapStart = lastValidChapter + 1;
            String msg = "帧缺口 " + gapStart + "-" + throughChapter;
            pendingVerifications.add(msg);
            diagnostics.add(NarrativeDiagnostic.historyCorrupted(gapStart, gapStart + "-" + throughChapter, msg));
            firstCorruptedChapter = firstCorruptedChapter == null ? gapStart : Math.min(firstCorruptedChapter, gapStart);
        }

        // 跨层稀疏关联检查：仅将依赖已失效/断点事实版本的关联事件标为不可信，独立事件不受影响
        for (FactEventLink link : factEventLinks) {
            if (link == null || link.eventId() == null || link.eventId().isBlank()) continue;
            String canonicalEvt = EventLifecyclePolicy.resolveCanonicalId(link.eventId(), aliases);
            boolean versionBroken = link.factVersionId() != null && !link.factVersionId().isBlank()
                    && (!factVersions.containsKey(link.factVersionId()) || brokenFactVersionIds.contains(link.factVersionId()));
            FactProjection currentProp = (link.objectKey() != null && link.attribute() != null)
                    ? factStates.get(new FactPropertyKey(link.objectKey().trim(), link.attribute())) : null;
            boolean propBroken = currentProp != null && !currentProp.isConfirmed()
                    && (link.factVersionId() == null || Objects.equals(link.factVersionId(), currentProp.versionId())
                    || currentProp.historyVersionIds().contains(link.factVersionId()));
            if (versionBroken || propBroken) {
                untrustedEventIds.add(canonicalEvt);
                String reason = "事件[" + canonicalEvt + "]所依赖的事实属性[" + link.objectKey() + ":" + link.attribute()
                        + "]版本已失效或处于断点待核";
                diagnostics.add(NarrativeDiagnostic.eventDependencyInvalid(throughChapter, canonicalEvt, link.factVersionId(), reason));
            }
        }

        // 依赖传递：父事件不可信时，衍生子事件同步标为不可信；独立事件不受影响
        propagateUntrustedEvents(events, aliases, untrustedEventIds);

        List<String> openIds = new ArrayList<>();
        List<String> dormantIds = new ArrayList<>();
        List<String> closedIds = new ArrayList<>();
        List<String> stallReviewIds = new ArrayList<>();
        List<String> dueRecheckIds = new ArrayList<>();
        LinkedHashSet<String> unconsumed = new LinkedHashSet<>();

        for (Map.Entry<String, EventLifecyclePolicy.EventState> entry : events.entrySet()) {
            String id = entry.getKey();
            EventLifecyclePolicy.EventState state = entry.getValue();
            switch (state.status()) {
                case OPEN -> {
                    openIds.add(id);
                    if (EventLifecyclePolicy.needsStallReview(state, stallReviewAfterTouches)) {
                        stallReviewIds.add(id);
                    }
                }
                case DORMANT -> {
                    dormantIds.add(id);
                    if (EventLifecyclePolicy.needsDormantRecheck(state, throughChapter)) {
                        dueRecheckIds.add(id);
                    }
                }
                case CLOSED -> closedIds.add(id);
                default -> {
                }
            }
        }

        // 交叉事件按结案章排队，同章保持稳定顺序。
        closedIds.sort(Comparator.comparingInt(id -> events.get(id).closedChapter()));
        for (String id : closedIds) {
            for (String ref : events.get(id).activeConsequences()) {
                if (!consumedConsequences.contains(ref)) unconsumed.add(ref);
            }
        }
        List<String> unconsumedList = List.copyOf(unconsumed);
        String factFingerprint = computeFactPrefixFingerprint(factStates, factEventLinks);
        String viewHash = computeViewHash(throughChapter, lastFrameHash, events, aliases,
                unconsumedList, stallReviewIds, dueRecheckIds, pendingVerifications, latestDecisions,
                factStates, factEventLinks);
        return new NarrativeView(
                throughChapter,
                lastFrameHash,
                baseThroughChapter,
                events,
                aliases,
                openIds,
                dormantIds,
                closedIds,
                unconsumedList,
                stallReviewIds,
                dueRecheckIds,
                pendingVerifications,
                latestDecisions,
                viewHash,
                diagnostics,
                untrustedEventIds,
                staleObjectiveIds,
                firstCorruptedChapter,
                factStates,
                factVersions,
                factEventLinks,
                factFingerprint);
    }

    private static void replayChapterFactChanges(int chNo,
                                                 NarrativeFrame frame,
                                                 Map<FactPropertyKey, FactProjection> factStates,
                                                 Map<String, FactChange> factVersions,
                                                 Set<String> brokenFactVersionIds,
                                                 List<NarrativeDiagnostic> diagnostics,
                                                 List<String> pendingVerifications) {
        List<FactChange> ordered = frame.factChanges().stream()
                .filter(Objects::nonNull)
                .sorted(Comparator
                        .comparingInt((FactChange fc) -> fc.sequenceInChapter() == null ? Integer.MAX_VALUE : fc.sequenceInChapter())
                        .thenComparingInt(fc -> fc.evidenceRef() != null && fc.evidenceRef().start() != null
                                ? fc.evidenceRef().start() : Integer.MAX_VALUE)
                        .thenComparing(fc -> Objects.toString(fc.versionId(), "")))
                .toList();

        for (FactChange fc : ordered) {
            if (fc.objectKey() == null || fc.objectKey().isBlank() || fc.attribute() == null || fc.operation() == null) {
                continue;
            }
            if (fc.chapterNo() != null && fc.chapterNo() > chNo) {
                String msg = "第" + chNo + "章事实变化引用未来章号：" + fc.chapterNo();
                pendingVerifications.add(msg);
                diagnostics.add(NarrativeDiagnostic.historyCorrupted(chNo, null, msg));
                continue;
            }
            String versionId = fc.versionId();
            if (versionId != null && !versionId.isBlank() && factVersions.containsKey(versionId)) {
                String msg = "第" + chNo + "章事实版本键重复：" + versionId;
                pendingVerifications.add(msg);
                diagnostics.add(NarrativeDiagnostic.historyCorrupted(chNo, null, msg));
                continue;
            }

            FactPropertyKey key = new FactPropertyKey(fc.objectKey().trim(), fc.attribute());
            FactProjection prev = factStates.get(key);
            List<String> history = new ArrayList<>();
            if (prev != null) {
                history.addAll(prev.historyVersionIds());
                if (prev.versionId() != null && !history.contains(prev.versionId())) {
                    history.add(prev.versionId());
                }
            }

            // 检查直接依赖版本：若依赖了已被撤销、不存在或已断点的前置版本，仅冻结受影响的当前属性（SUSPENDED），绝不沿用同值旧记录
            String brokenDep = null;
            if (fc.directDependencyVersionIds() != null) {
                for (String depId : fc.directDependencyVersionIds()) {
                    if (depId == null || depId.isBlank()) continue;
                    if (!factVersions.containsKey(depId) || brokenFactVersionIds.contains(depId)) {
                        brokenDep = depId;
                        break;
                    }
                }
            }
            if (brokenDep != null) {
                if (versionId != null && !versionId.isBlank()) {
                    brokenFactVersionIds.add(versionId);
                }
                String reason = "直接依赖事实版本[" + brokenDep + "]已失效，当前属性挂起待核";
                factStates.put(key, new FactProjection(key.objectKey(), key.attribute(), FactStatus.SUSPENDED,
                        null, null, versionId, chNo, fc.evidenceRef(), reason, history));
                diagnostics.add(NarrativeDiagnostic.eventDependencyInvalid(chNo, key.objectKey() + ":" + key.attribute(),
                        brokenDep, reason));
                continue;
            }

            switch (fc.operation()) {
                case SET -> {
                    if (versionId != null && !versionId.isBlank()) {
                        factVersions.put(versionId, fc);
                    }
                    factStates.put(key, new FactProjection(key.objectKey(), key.attribute(), FactStatus.CONFIRMED,
                            fc.value(), fc.relatedEntity(), versionId, chNo, fc.evidenceRef(), fc.note(), history));
                }
                case END -> {
                    if (versionId != null && !versionId.isBlank()) {
                        factVersions.put(versionId, fc);
                        brokenFactVersionIds.add(versionId);
                    }
                    factStates.put(key, new FactProjection(key.objectKey(), key.attribute(), FactStatus.ENDED,
                            null, null, versionId, chNo, fc.evidenceRef(),
                            fc.note() != null ? fc.note() : "属性已明确终止", history));
                }
                case SUSPEND -> {
                    if (versionId != null && !versionId.isBlank()) {
                        factVersions.put(versionId, fc);
                        brokenFactVersionIds.add(versionId);
                    }
                    factStates.put(key, new FactProjection(key.objectKey(), key.attribute(), FactStatus.SUSPENDED,
                            null, null, versionId, chNo, fc.evidenceRef(),
                            fc.note() != null ? fc.note() : "原值已不可靠，属性挂起待核", history));
                }
            }
        }
    }

    private static String computeFactPrefixFingerprint(Map<FactPropertyKey, FactProjection> factStates,
                                                       List<FactEventLink> factEventLinks) {
        if ((factStates == null || factStates.isEmpty()) && (factEventLinks == null || factEventLinks.isEmpty())) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        if (factStates != null) {
            factStates.entrySet().stream()
                    .sorted(Comparator.comparing((Map.Entry<FactPropertyKey, FactProjection> e) -> e.getKey().objectKey())
                            .thenComparing(e -> e.getKey().attribute().name()))
                    .forEach(e -> {
                        FactProjection p = e.getValue();
                        sb.append("|F:").append(p.objectKey()).append(':').append(p.attribute().name())
                                .append('=').append(p.status().name())
                                .append('/').append(Objects.toString(p.value(), ""))
                                .append('/').append(Objects.toString(p.relatedEntity(), ""))
                                .append('@').append(Objects.toString(p.versionId(), ""))
                                .append('#').append(p.chapterNo());
                    });
        }
        if (factEventLinks != null) {
            factEventLinks.stream()
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparing((FactEventLink l) -> Objects.toString(l.eventId(), ""))
                            .thenComparing(l -> Objects.toString(l.factVersionId(), "")))
                    .forEach(l -> sb.append("|FL:").append(Objects.toString(l.eventId(), ""))
                            .append("->").append(Objects.toString(l.factVersionId(), "")));
        }
        return ChapterManuscript.digest(sb.toString());
    }

    private static void propagateUntrustedEvents(Map<String, EventLifecyclePolicy.EventState> events,
                                                 Map<String, String> aliases,
                                                 Set<String> untrustedEventIds) {
        if (untrustedEventIds.isEmpty() || events.isEmpty()) {
            return;
        }
        boolean changed;
        do {
            changed = false;
            for (var entry : events.entrySet()) {
                String id = entry.getKey();
                if (untrustedEventIds.contains(id)) continue;
                var def = entry.getValue().definition();
                if (def != null && def.parentIds() != null) {
                    for (String pid : def.parentIds()) {
                        String canonicalParent = EventLifecyclePolicy.resolveCanonicalId(pid, aliases);
                        if (untrustedEventIds.contains(pid) || untrustedEventIds.contains(canonicalParent)) {
                            untrustedEventIds.add(id);
                            changed = true;
                            break;
                        }
                    }
                }
            }
        } while (changed);
    }

    private static String decisionKey(StageDecision.Scope scope, String objectiveId) {
        return scope.name() + ":" + objectiveId;
    }

    private static String computeViewHash(int throughChapter,
                                          String lastFrameHash,
                                          Map<String, EventLifecyclePolicy.EventState> events,
                                          Map<String, String> aliases,
                                          List<String> unconsumed,
                                          List<String> stallReviewIds,
                                          List<String> dueRecheckIds,
                                          List<String> pendingVerifications,
                                          Map<String, StageDecision> latestDecisions,
                                          Map<FactPropertyKey, FactProjection> factStates,
                                          List<FactEventLink> factEventLinks) {
        StringBuilder sb = new StringBuilder();
        sb.append("through=").append(throughChapter)
                .append("|last=").append(lastFrameHash);
        events.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> sb.append("|E:").append(e.getKey()).append('=')
                        .append(e.getValue().status()).append('/')
                        .append(e.getValue().outcome()).append('/')
                        .append(e.getValue().stalledTouches()).append('/')
                        .append(e.getValue().lastChangedChapter()));
        aliases.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(a -> sb.append("|A:").append(a.getKey()).append("->").append(a.getValue()));
        sb.append("|UNC:").append(String.join(",", unconsumed))
                .append("|STALL:").append(String.join(",", stallReviewIds))
                .append("|DUE:").append(String.join(",", dueRecheckIds))
                .append("|PEND:").append(String.join(",", pendingVerifications));
        latestDecisions.entrySet().stream()
                .sorted(Comparator.comparing(Map.Entry::getKey))
                .forEach(d -> sb.append("|D:").append(d.getKey()).append('=')
                        .append(d.getValue().verdict()).append(':')
                        .append(d.getValue().dedupKey()));
        // 仅当存在 v2 事实状态或稀疏关联时追加，确保 v1 视图哈希 100% 字节级兼容。
        String factFp = computeFactPrefixFingerprint(factStates, factEventLinks);
        if (factFp != null) {
            sb.append("|FACTFP:").append(factFp);
        }
        return ChapterManuscript.digest(sb.toString());
    }
}
