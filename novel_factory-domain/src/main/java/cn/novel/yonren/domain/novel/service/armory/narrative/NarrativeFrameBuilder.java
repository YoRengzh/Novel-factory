package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef;
import cn.novel.yonren.domain.novel.model.valobj.narrative.FactChange;
import cn.novel.yonren.domain.novel.model.valobj.narrative.FactEventLink;
import cn.novel.yonren.domain.novel.model.valobj.narrative.NarrativeFrame;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 服务端增量叙事帧签发器：
 * 只负责以程序权威口径组装 {@link NarrativeFrame}，重算变更键、绑定稿件哈希与前置帧链哈希，
 * 并在已绑定权威 {@link CharacterEffect} 显式引用在途 {@code OPEN} 事件时自动桥接证据，
 * 绝不让模型或调用方自填帧哈希，也不凭主观信念或模糊文本乱建事件。
 */
public final class NarrativeFrameBuilder {

    private NarrativeFrameBuilder() {
    }

    public static NarrativeFrame build(NarrativeReplay.NarrativeView priorView,
                                       ChapterSummaryEntity summary,
                                       ChapterManuscript manuscript,
                                       List<StoryEvent> newDefinitions,
                                       List<EventChange> candidateChanges,
                                       List<StageDecision> stageDecisions,
                                       String policyVersion) {
        return buildWithFacts(priorView, summary, manuscript, newDefinitions, candidateChanges,
                stageDecisions, null, null, policyVersion);
    }

    /**
     * 支持可选 v2 窄范围事实增量与稀疏事件关联的签发入口：
     * 当 factChanges 与 factEventLinks 均为空时保持 v1 格式以兼容历史金样；
     * 存在已准入事实时签发 schemaVersion=2，由程序重算确定性 versionId 并绑定本章稿件哈希。
     */
    public static NarrativeFrame buildWithFacts(NarrativeReplay.NarrativeView priorView,
                                                ChapterSummaryEntity summary,
                                                ChapterManuscript manuscript,
                                                List<StoryEvent> newDefinitions,
                                                List<EventChange> candidateChanges,
                                                List<StageDecision> stageDecisions,
                                                List<FactChange> candidateFactChanges,
                                                List<FactEventLink> candidateFactEventLinks,
                                                String policyVersion) {
        Objects.requireNonNull(manuscript, "manuscript");
        int chapterNo = manuscript.chapterNo();
        String manuscriptHash = manuscript.hash();
        String previousHash = priorView == null || priorView.lastFrameHash() == null
                ? NarrativeFrame.GENESIS_HASH
                : priorView.lastFrameHash();
        Integer baseThrough = (NarrativeFrame.GENESIS_HASH.equals(previousHash) && chapterNo > 1)
                ? chapterNo - 1
                : null;

        List<EventChange> mergedCandidates = new ArrayList<>();
        if (candidateChanges != null) {
            for (EventChange change : candidateChanges) if (change != null) mergedCandidates.add(change);
        }

        List<EventChange> normalizedChanges = new ArrayList<>();
        int seq = 0;
        for (EventChange candidate : mergedCandidates) {
            List<EvidenceRef> boundRefs = bindEvidenceRefs(candidate.evidenceRefs(), chapterNo, manuscriptHash);
            Integer minStart = boundRefs.stream()
                    .filter(EvidenceRef::hasValidSpan)
                    .map(EvidenceRef::start)
                    .min(Integer::compareTo)
                    .orElse(null);
            String changeId = NarrativeHashSupport.changeId(
                    previousHash, manuscriptHash, candidate.eventId(), candidate.kind(), minStart, seq++);
            normalizedChanges.add(new EventChange(
                    changeId,
                    candidate.eventId(),
                    candidate.kind(),
                    candidate.outcome(),
                    chapterNo,
                    boundRefs,
                    candidate.causeIds(),
                    candidate.changedFacts(),
                    candidate.consequenceRefs(),
                    candidate.wakeCondition(),
                    candidate.recheckAfterChapter(),
                    candidate.mergedIntoEventId(),
                    candidate.note()));
        }

        boolean hasFactChanges = candidateFactChanges != null && candidateFactChanges.stream().anyMatch(Objects::nonNull);
        boolean hasFactLinks = candidateFactEventLinks != null && candidateFactEventLinks.stream().anyMatch(Objects::nonNull);
        List<FactChange> normalizedFacts = null;
        List<FactEventLink> normalizedLinks = null;
        int schemaVersion = NarrativeFrame.SCHEMA_VERSION;
        if (hasFactChanges || hasFactLinks) {
            schemaVersion = NarrativeFrame.SCHEMA_VERSION_V2;
            normalizedFacts = new ArrayList<>();
            int factSeq = 0;
            if (candidateFactChanges != null) {
                for (FactChange fc : candidateFactChanges) {
                    if (fc == null) continue;
                    EvidenceRef boundEv = fc.evidenceRef() == null ? null
                            : bindEvidenceRefs(List.of(fc.evidenceRef()), chapterNo, manuscriptHash).get(0);
                    Integer start = boundEv != null && boundEv.hasValidSpan() ? boundEv.start() : null;
                    int order = fc.sequenceInChapter() != null ? fc.sequenceInChapter() : factSeq;
                    String versionId = NarrativeHashSupport.factVersionId(
                            previousHash, manuscriptHash, fc.objectKey(), fc.attribute(), start, factSeq++);
                    normalizedFacts.add(new FactChange(
                            versionId,
                            fc.objectKey(),
                            fc.attribute(),
                            fc.operation(),
                            fc.value(),
                            fc.relatedEntity(),
                            fc.replacesVersionId(),
                            boundEv,
                            fc.directDependencyVersionIds(),
                            chapterNo,
                            order,
                            fc.note()));
                }
            }
            normalizedLinks = candidateFactEventLinks == null ? List.of()
                    : candidateFactEventLinks.stream().filter(Objects::nonNull).toList();
        }

        String nextDirective = resolveDirective(priorView, stageDecisions);
        NarrativeFrame raw = new NarrativeFrame(
                schemaVersion,
                chapterNo,
                manuscriptHash,
                previousHash,
                null,
                baseThrough,
                policyVersion == null || policyVersion.isBlank() ? "narrative-v1" : policyVersion,
                newDefinitions == null ? List.of() : List.copyOf(newDefinitions),
                normalizedChanges,
                stageDecisions == null ? List.of() : List.copyOf(stageDecisions),
                nextDirective,
                normalizedFacts,
                normalizedLinks);
        return NarrativeHashSupport.withComputedFrameHash(raw);
    }

    private static List<EvidenceRef> bindEvidenceRefs(List<EvidenceRef> refs, int chapterNo, String manuscriptHash) {
        if (refs == null || refs.isEmpty()) {
            return List.of();
        }
        List<EvidenceRef> bound = new ArrayList<>(refs.size());
        for (EvidenceRef ref : refs) {
            if (ref == null) {
                continue;
            }
            if (ref.sourceType() == EvidenceRef.SourceType.AUTHOR_CORRECTION) {
                bound.add(ref);
                continue;
            }
            Integer boundChapter = ref.chapterNo() != null ? ref.chapterNo() : chapterNo;
            String boundHash = Objects.equals(boundChapter, chapterNo) ? manuscriptHash : ref.manuscriptHash();
            bound.add(new EvidenceRef(
                    boundChapter,
                    boundHash,
                    ref.sourceType() == null ? EvidenceRef.SourceType.MANUSCRIPT : ref.sourceType(),
                    ref.sourceId(),
                    ref.start(),
                    ref.end(),
                    ref.quote(),
                    ref.attribution(),
                    ref.scope()));
        }
        return bound;
    }

    private static String resolveDirective(NarrativeReplay.NarrativeView priorView, List<StageDecision> stageDecisions) {
        if (stageDecisions != null) {
            for (StageDecision d : stageDecisions) {
                if (d != null && d.scope() == StageDecision.Scope.STAGE && d.verdict() != null) {
                    return d.verdict().name();
                }
            }
        }
        if (priorView != null && !priorView.stallReviewEventIds().isEmpty()) {
            return "STALL_REVIEW";
        }
        return "CONTINUE";
    }

    public static NarrativeFrame paused(String previousHash, ChapterManuscript manuscript, String version) {
        return NarrativeHashSupport.withComputedFrameHash(new NarrativeFrame(
                NarrativeFrame.SCHEMA_VERSION, manuscript.chapterNo(), manuscript.hash(), previousHash,
                null, null, version, List.of(), List.of(), List.of(), "PAUSED"));
    }
}
