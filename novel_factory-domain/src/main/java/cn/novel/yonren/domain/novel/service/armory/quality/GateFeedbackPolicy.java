package cn.novel.yonren.domain.novel.service.armory.quality;

import cn.novel.yonren.domain.novel.model.entity.ChapterIssueEntity;
import cn.novel.yonren.domain.novel.model.valobj.quality.GateResult;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;

import java.util.List;


public final class GateFeedbackPolicy {

    private GateFeedbackPolicy() {
    }

    /** 首审统计保留；只有同版稿件且原文证据可核对的意见可作为后续写作参考。 */
    public static List<ChapterIssueEntity> feedbackMinorsFor(GateResult result, ChapterManuscript manuscript) {
        if (result == null || manuscript == null || result.semanticFeedbackHash() == null
                || !result.semanticFeedbackHash().equals(manuscript.hash()) || result.semanticMinors() == null) {
            return List.of();
        }
        String content = EvidenceMatch.normalize(manuscript.content());
        return result.semanticMinors().stream()
                .filter(issue -> issue != null && "MINOR".equalsIgnoreCase(issue.getSeverity())
                        && issue.getDescription() != null && !issue.getDescription().isBlank()
                        && !issue.getDescription().stripLeading().startsWith(ChapterIssueEntity.PENDING_FACT_PREFIX)
                        && EvidenceMatch.contained(issue.getEvidence(), content))
                .toList();
    }

    /**
     * T3 待核实疑点分流：因原句引用未完全对齐而被降级标记为「待核实：」的条目。
     * 不触发本轮修订（零额外 token），也不当作确定事实写进写作禁忌，
     * 而是保留给观测日志、批次体检报告与可选的跨章核对提示，避免问题彻底蒸发。
     */
    public static List<ChapterIssueEntity> pendingVerificationOf(GateResult result, ChapterManuscript manuscript) {
        if (result == null || manuscript == null || result.semanticFeedbackHash() == null
                || !result.semanticFeedbackHash().equals(manuscript.hash()) || result.semanticMinors() == null) {
            return List.of();
        }
        return result.semanticMinors().stream()
                .filter(issue -> issue != null && "MINOR".equalsIgnoreCase(issue.getSeverity())
                        && issue.getDescription() != null
                        && issue.getDescription().stripLeading().startsWith(ChapterIssueEntity.PENDING_FACT_PREFIX))
                .toList();
    }
}
