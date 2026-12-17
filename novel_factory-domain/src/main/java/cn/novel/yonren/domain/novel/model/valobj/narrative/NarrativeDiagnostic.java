package cn.novel.yonren.domain.novel.model.valobj.narrative;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 分级叙事诊断项：把普通候选拒收、已提交事件依赖失效、阶段证据过期与历史帧链损坏明确分层，
 * 避免单条无关坏候选污染全书重放与后续章节反馈。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record NarrativeDiagnostic(
        Category category,
        Integer chapterNo,
        Integer candidateOrdinal,
        String eventId,
        String dependencyId,
        String objectiveId,
        Integer objectiveRevision,
        String evidenceRange,
        String reason) {

    public enum Category {
        /** 未入库的模型候选被拒收（引文不唯一/缺字段/主观推测等），仅作诊断不污染正式历史。 */
        CANDIDATE_REJECTED,
        /** 已提交事件的证据或上游父事件/因果依赖失效，只暂停该事件及其衍生依赖。 */
        EVENT_DEPENDENCY_INVALID,
        /** 阶段/卷裁决所依赖的证据区间已变动，只使对应目标结论与未写投影失效。 */
        STAGE_EVIDENCE_STALE,
        /** 正文与帧哈希不符、帧完整性失败、断链、重复章号或帧缺口，保留可信前缀并阻断受损区间自动执行。 */
        HISTORY_CORRUPTED
    }

    public static NarrativeDiagnostic candidateRejected(Integer chapterNo, Integer ordinal, String reason) {
        return new NarrativeDiagnostic(Category.CANDIDATE_REJECTED, chapterNo, ordinal,
                null, null, null, null, null, reason);
    }

    public static NarrativeDiagnostic eventDependencyInvalid(Integer chapterNo, String eventId,
                                                             String dependencyId, String reason) {
        return new NarrativeDiagnostic(Category.EVENT_DEPENDENCY_INVALID, chapterNo, null,
                eventId, dependencyId, null, null, null, reason);
    }

    public static NarrativeDiagnostic stageEvidenceStale(Integer chapterNo, String objectiveId,
                                                         Integer objectiveRevision, String evidenceRange,
                                                         String reason) {
        return new NarrativeDiagnostic(Category.STAGE_EVIDENCE_STALE, chapterNo, null,
                null, null, objectiveId, objectiveRevision, evidenceRange, reason);
    }

    public static NarrativeDiagnostic historyCorrupted(Integer chapterNo, String evidenceRange, String reason) {
        return new NarrativeDiagnostic(Category.HISTORY_CORRUPTED, chapterNo, null,
                null, null, null, null, evidenceRange, reason);
    }
}
