package cn.novel.yonren.domain.novel.model.valobj.narrative;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 按章落盘的事件变化增量记录；只保存已核准变化与证据引用，禁止由模型自填权威变更键或章号。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record EventChange(
        String changeId,
        String eventId,
        Kind kind,
        StoryEvent.Outcome outcome,
        Integer chapterNo,
        List<EvidenceRef> evidenceRefs,
        List<String> causeIds,
        List<String> changedFacts,
        List<String> consequenceRefs,
        String wakeCondition,
        Integer recheckAfterChapter,
        String mergedIntoEventId,
        String note) {

    public enum Kind {
        PROPOSE,
        OPEN,
        ADVANCE,
        TOUCH_NO_PROGRESS,
        CONSUME,
        DEFER,
        WAKE,
        CLOSE,
        RETIRE,
        MERGE,
        CORRECT
    }

    public EventChange {
        if (evidenceRefs != null) {
            evidenceRefs = Collections.unmodifiableList(new ArrayList<>(evidenceRefs));
        }
        if (causeIds != null) {
            causeIds = Collections.unmodifiableList(new ArrayList<>(causeIds));
        }
        if (changedFacts != null) {
            changedFacts = Collections.unmodifiableList(new ArrayList<>(changedFacts));
        }
        if (consequenceRefs != null) {
            consequenceRefs = Collections.unmodifiableList(new ArrayList<>(consequenceRefs));
        }
    }
}
