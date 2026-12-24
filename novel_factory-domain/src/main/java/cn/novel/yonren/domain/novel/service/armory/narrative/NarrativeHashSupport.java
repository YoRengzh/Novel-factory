package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef;
import cn.novel.yonren.domain.novel.model.valobj.narrative.FactChange;
import cn.novel.yonren.domain.novel.model.valobj.narrative.FactEventLink;
import cn.novel.yonren.domain.novel.model.valobj.narrative.NarrativeFrame;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * 叙事帧与事件的确定性身份与哈希工具：
 * <ul>
 *     <li>稳定事件 ID 由首次证据确定，绝不因标题改写或撤销回收而复用编号；</li>
 *     <li>变更键 {@code changeId} 基于前帧哈希、稿件哈希、事件 ID、操作、证据位置与序号生成，天然跨分支隔离且同章重试幂等；</li>
 *     <li>帧哈希排除 {@code frameHash} 自身且按确定性键排序内部集合。</li>
 * </ul>
 */
public final class NarrativeHashSupport {

    private NarrativeHashSupport() {}

    /** 身份不依赖问题措辞、批次或模型自编编号。偏移为 Java UTF-16 位置。 */
    public static String allocateEventId(String storyPrefix, int chapter, int offset, int ordinal) {
        return "evt-" + ChapterManuscript.digest(storyPrefix + "|" + chapter + "|" + offset + "|" + ordinal)
                .substring(0, 24);
    }

    /** 计算确定性变更键：H(previousHash, manuscriptHash, eventId, kind, evidenceOffset, seq)。 */
    public static String changeId(String previousHash, String manuscriptHash, String eventId,
                                  EventChange.Kind kind, Integer evidenceOffset, int seq) {
        String raw = Objects.toString(previousHash, NarrativeFrame.GENESIS_HASH)
                + "|" + Objects.toString(manuscriptHash, "")
                + "|" + Objects.toString(eventId, "")
                + "|" + (kind == null ? "" : kind.name())
                + "|" + (evidenceOffset == null ? -1 : evidenceOffset)
                + "|" + seq;
        return "chg-" + ChapterManuscript.digest(raw).substring(0, 16);
    }

    /** 计算确定性事实版本键：H(previousHash, manuscriptHash, objectKey, attribute, evidenceOffset, seq)。 */
    public static String factVersionId(String previousHash, String manuscriptHash, String objectKey,
                                       FactChange.Attribute attribute, Integer evidenceOffset, int seq) {
        String raw = Objects.toString(previousHash, NarrativeFrame.GENESIS_HASH)
                + "|" + Objects.toString(manuscriptHash, "")
                + "|" + Objects.toString(objectKey, "")
                + "|" + (attribute == null ? "" : attribute.name())
                + "|" + (evidenceOffset == null ? -1 : evidenceOffset)
                + "|" + seq;
        return "fv-" + ChapterManuscript.digest(raw).substring(0, 16);
    }

    /** 计算不包含 frameHash 自身的确定性帧摘要。 */
    public static String frameHash(NarrativeFrame frame) {
        if (frame == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("v=").append(frame.schemaVersion())
                .append("|ch=").append(frame.chapterNo())
                .append("|mh=").append(Objects.toString(frame.manuscriptHash(), ""))
                .append("|prev=").append(Objects.toString(frame.previousHash(), ""))
                .append("|base=").append(frame.baseThroughChapter())
                .append("|cfg=").append(Objects.toString(frame.configVersion(), ""))
                .append("|dir=").append(Objects.toString(frame.nextDirective(), ""));

        if (frame.newDefinitions() != null && !frame.newDefinitions().isEmpty()) {
            frame.newDefinitions().stream()
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparing(e -> Objects.toString(e.eventId(), "")))
                    .forEach(def -> {
                        sb.append("\nDEF:")
                                .append(Objects.toString(def.eventId(), "")).append('|')
                                .append(Objects.toString(def.lineId(), "")).append('|')
                                .append(Objects.toString(def.question(), "")).append('|')
                                .append(Objects.toString(def.stake(), "")).append('|')
                                .append(def.origin()).append('|')
                                .append(joinSorted(def.ownerIds())).append('|')
                                .append(joinSorted(def.closeRoutes())).append('|')
                                .append(joinSorted(def.parentIds())).append('|')
                                .append(joinSorted(def.aliases()));
                        // 仅当存在立项完成标准时条件追加，保证不含该字段的历史叙事帧哈希字节级兼容。
                        if (def.resolutionCriterion() != null && !def.resolutionCriterion().isBlank()) {
                            sb.append("|RC:").append(def.resolutionCriterion().strip());
                        }
                    });
        }

        if (frame.changes() != null && !frame.changes().isEmpty()) {
            frame.changes().stream()
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparing(c -> Objects.toString(c.changeId(), "")))
                    .forEach(chg -> {
                        sb.append("\nCHG:")
                                .append(Objects.toString(chg.changeId(), "")).append('|')
                                .append(Objects.toString(chg.eventId(), "")).append('|')
                                .append(chg.kind()).append('|')
                                .append(chg.outcome()).append('|')
                                .append(chg.chapterNo()).append('|')
                                .append(joinSorted(chg.causeIds())).append('|')
                                .append(joinSorted(chg.changedFacts())).append('|')
                                .append(joinSorted(chg.consequenceRefs())).append('|')
                                .append(Objects.toString(chg.wakeCondition(), "")).append('|')
                                .append(chg.recheckAfterChapter()).append('|')
                                .append(Objects.toString(chg.mergedIntoEventId(), "")).append('|')
                                .append(Objects.toString(chg.note(), ""));
                        if (chg.evidenceRefs() != null) {
                            chg.evidenceRefs().stream()
                                    .filter(Objects::nonNull)
                                    .sorted(Comparator
                                            .comparing((EvidenceRef r) -> Objects.toString(r.manuscriptHash(), ""))
                                            .thenComparing(r -> r.start() == null ? Integer.MAX_VALUE : r.start())
                                            .thenComparing(r -> Objects.toString(r.quote(), "")))
                                    .forEach(ref -> sb.append(";EV:")
                                            .append(ref.chapterNo()).append(',')
                                            .append(Objects.toString(ref.manuscriptHash(), "")).append(',')
                                            .append(ref.sourceType()).append(',')
                                            .append(Objects.toString(ref.sourceId(), "")).append(',')
                                            .append(ref.start()).append(',')
                                            .append(ref.end()).append(',')
                                            .append(Objects.toString(ref.quote(), "")).append(',')
                                            .append(Objects.toString(ref.attribution(), "")).append(',')
                                            .append(Objects.toString(ref.scope(), "")));
                        }
                    });
        }

        if (frame.stageDecisions() != null && !frame.stageDecisions().isEmpty()) {
            frame.stageDecisions().stream()
                    .filter(Objects::nonNull)
                    .sorted(Comparator
                            .comparing((StageDecision d) -> d.scope() == null ? "" : d.scope().name())
                            .thenComparing(d -> Objects.toString(d.objectiveId(), "")))
                    .forEach(dec -> {
                        sb.append("\nDEC:")
                                .append(dec.scope()).append('|')
                                .append(Objects.toString(dec.objectiveId(), "")).append('|')
                                .append(dec.revision()).append('|')
                                .append(dec.chapterNo()).append('|')
                                .append(Objects.toString(dec.manuscriptHash(), "")).append('|')
                                .append(dec.verdict()).append('|')
                                .append(Objects.toString(dec.routeId(), "")).append('|')
                                .append(Objects.toString(dec.reasonCode(), "")).append('|')
                                .append(dec.effectiveFrom()).append('|')
                                .append(dec.shadowOnly()).append('|')
                                .append(joinSorted(dec.blockers())).append('|')
                                .append(joinSorted(dec.carryRefs()));
                        if (dec.evidenceRangeFingerprint() != null) sb.append("|RANGE:").append(dec.evidenceRangeFingerprint());
                        if (dec.objectiveFingerprint() != null) {
                            sb.append("|OBJECTIVE:").append(dec.objectiveFingerprint()).append('|').append(dec.dedupKey())
                                    .append('|').append(com.alibaba.fastjson2.JSON.toJSONString(dec.conditionResults()));
                        }
                        if (dec.conditionResults() != null) {
                            dec.conditionResults().stream()
                                    .filter(Objects::nonNull)
                                    .sorted(Comparator.comparing(c -> Objects.toString(c.conditionId(), "")))
                                    .forEach(cond -> sb.append(";COND:")
                                            .append(Objects.toString(cond.conditionId(), "")).append('=')
                                            .append(cond.verdict()).append(':')
                                            .append(cond.metAtoms()).append('/')
                                            .append(cond.totalAtoms()));
                        }
                    });
        }

        // 仅 v2 帧编码 factChanges 与 factEventLinks，确保 v1 历史帧哈希字节级兼容。
        if (Integer.valueOf(NarrativeFrame.SCHEMA_VERSION_V2).equals(frame.schemaVersion())) {
            if (frame.factChanges() != null && !frame.factChanges().isEmpty()) {
                frame.factChanges().stream()
                        .filter(Objects::nonNull)
                        .sorted(Comparator.comparing(fc -> Objects.toString(fc.versionId(), "")))
                        .forEach(fc -> {
                            sb.append("\nFC:")
                                    .append(Objects.toString(fc.versionId(), "")).append('|')
                                    .append(Objects.toString(fc.objectKey(), "")).append('|')
                                    .append(fc.attribute()).append('|')
                                    .append(fc.operation()).append('|')
                                    .append(Objects.toString(fc.value(), "")).append('|')
                                    .append(Objects.toString(fc.relatedEntity(), "")).append('|')
                                    .append(Objects.toString(fc.replacesVersionId(), "")).append('|')
                                    .append(joinSorted(fc.directDependencyVersionIds())).append('|')
                                    .append(fc.chapterNo()).append('|')
                                    .append(fc.sequenceInChapter()).append('|')
                                    .append(Objects.toString(fc.note(), ""));
                            EvidenceRef ref = fc.evidenceRef();
                            if (ref != null) {
                                sb.append(";EV:")
                                        .append(ref.chapterNo()).append(',')
                                        .append(Objects.toString(ref.manuscriptHash(), "")).append(',')
                                        .append(ref.sourceType()).append(',')
                                        .append(Objects.toString(ref.sourceId(), "")).append(',')
                                        .append(ref.start()).append(',')
                                        .append(ref.end()).append(',')
                                        .append(Objects.toString(ref.quote(), "")).append(',')
                                        .append(Objects.toString(ref.attribution(), "")).append(',')
                                        .append(Objects.toString(ref.scope(), ""));
                            }
                        });
            }
            if (frame.factEventLinks() != null && !frame.factEventLinks().isEmpty()) {
                frame.factEventLinks().stream()
                        .filter(Objects::nonNull)
                        .sorted(Comparator
                                .comparing((FactEventLink l) -> Objects.toString(l.eventId(), ""))
                                .thenComparing(l -> Objects.toString(l.eventChangeId(), ""))
                                .thenComparing(l -> Objects.toString(l.factVersionId(), "")))
                        .forEach(l -> sb.append("\nFEL:")
                                .append(Objects.toString(l.eventId(), "")).append('|')
                                .append(Objects.toString(l.eventChangeId(), "")).append('|')
                                .append(Objects.toString(l.factVersionId(), "")).append('|')
                                .append(Objects.toString(l.objectKey(), "")).append('|')
                                .append(l.attribute()));
            }
        }

        return ChapterManuscript.digest(sb.toString());
    }

    /** 生成并填充 frameHash。 */
    public static NarrativeFrame withComputedFrameHash(NarrativeFrame raw) {
        if (raw == null) {
            return null;
        }
        String hash = frameHash(raw);
        return new NarrativeFrame(
                raw.schemaVersion(),
                raw.chapterNo(),
                raw.manuscriptHash(),
                raw.previousHash(),
                hash,
                raw.baseThroughChapter(),
                raw.configVersion(),
                raw.newDefinitions(),
                raw.changes(),
                raw.stageDecisions(),
                raw.nextDirective(),
                raw.factChanges(),
                raw.factEventLinks());
    }

    /** 阶段防循环去重键：H(目标版本 + 条件评估集合 + 阻断原因)。 */
    public static String decisionDedupKey(String objectiveId, Integer revision,
                                          List<StageDecision.ConditionEvaluation> evals,
                                          List<String> blockers, String reasonCode) {
        StringBuilder sb = new StringBuilder();
        sb.append(Objects.toString(objectiveId, "")).append('#').append(revision).append('|')
                .append(Objects.toString(reasonCode, "")).append('|')
                .append(joinSorted(blockers));
        if (evals != null) {
            evals.stream()
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparing(e -> Objects.toString(e.conditionId(), "")))
                    .forEach(e -> sb.append(';').append(Objects.toString(e.conditionId(), ""))
                            .append('=').append(e.verdict())
                            .append('|').append(e.evidenceRefs() == null ? "" : e.evidenceRefs().stream()
                                    .filter(Objects::nonNull)
                                    .map(ref -> ref.manuscriptHash() + "/" + ref.start() + "/" + ref.end())
                                    .sorted().toList()));
        }
        return ChapterManuscript.digest(sb.toString()).substring(0, 16);
    }

    private static String joinSorted(List<String> values) {
        if (values == null || values.isEmpty()) {
            return "";
        }
        return values.stream()
                .filter(Objects::nonNull)
                .sorted()
                .reduce((a, b) -> a + "," + b)
                .orElse("");
    }
}
