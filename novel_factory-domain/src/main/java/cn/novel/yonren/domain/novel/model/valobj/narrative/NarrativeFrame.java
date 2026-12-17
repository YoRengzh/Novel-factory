package cn.novel.yonren.domain.novel.model.valobj.narrative;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 每章一份的确定性叙事增量帧：只保存本章首次出现的事件定义、核准事件变更与阶段/卷裁决，
 * 不复制全量事件表或正文；通过 {@code previousHash} 与 {@code manuscriptHash} 链接已提交历史。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record NarrativeFrame(
        Integer schemaVersion,
        Integer chapterNo,
        String manuscriptHash,
        String previousHash,
        String frameHash,
        Integer baseThroughChapter,
        String configVersion,
        List<StoryEvent> newDefinitions,
        List<EventChange> changes,
        List<StageDecision> stageDecisions,
        String nextDirective) {

    public static final int SCHEMA_VERSION = 1;
    public static final String GENESIS_HASH = "GENESIS";

    public NarrativeFrame {
        if (newDefinitions != null) {
            newDefinitions = Collections.unmodifiableList(new ArrayList<>(newDefinitions));
        }
        if (changes != null) {
            changes = Collections.unmodifiableList(new ArrayList<>(changes));
        }
        if (stageDecisions != null) {
            stageDecisions = Collections.unmodifiableList(new ArrayList<>(stageDecisions));
        }
    }
}
