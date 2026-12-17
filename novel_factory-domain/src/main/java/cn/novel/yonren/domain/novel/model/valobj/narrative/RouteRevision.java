package cn.novel.yonren.domain.novel.model.valobj.narrative;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/** 一次物理交接，保留原行动以便复核。决策证据仍以正式帧为准。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RouteRevision(String objectiveId, int revision, int routeRevision, String routeId,
                            String dedupKey, String objectiveFingerprint, String evidenceRangeFingerprint,
                            int evidenceChapter, int effectiveFrom, StageDecision.Verdict verdict,
                            List<Change> changes, List<String> eventRefs, List<String> locks) {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Change(int chapterNo, String original, String action, List<String> scheduleRefs) {
        public Change { scheduleRefs = List.copyOf(scheduleRefs); }
    }
    public RouteRevision {
        changes = List.copyOf(changes);
        eventRefs = List.copyOf(eventRefs);
        locks = List.copyOf(locks);
    }
}
