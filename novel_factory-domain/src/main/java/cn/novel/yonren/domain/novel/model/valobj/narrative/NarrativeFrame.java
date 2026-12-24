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
        String nextDirective,
        List<FactChange> factChanges,
        List<FactEventLink> factEventLinks) {

    public static final int SCHEMA_VERSION = 1;
    public static final int SCHEMA_VERSION_V2 = 2;
    public static final String GENESIS_HASH = "GENESIS";

    /** 兼容既有 v1 构造器：不写入 v2 可选事实增量字段，保证旧测试与 v1 帧零改动。 */
    public NarrativeFrame(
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
        this(schemaVersion, chapterNo, manuscriptHash, previousHash, frameHash, baseThroughChapter,
                configVersion, newDefinitions, changes, stageDecisions, nextDirective, null, null);
    }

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
        if (factChanges != null) {
            factChanges = Collections.unmodifiableList(new ArrayList<>(factChanges));
        }
        if (factEventLinks != null) {
            factEventLinks = Collections.unmodifiableList(new ArrayList<>(factEventLinks));
        }
    }
}
