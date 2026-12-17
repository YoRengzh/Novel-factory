package cn.novel.yonren.domain.novel.model.valobj.narrative;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 故事内事件定义：谁面临什么仍可改变的局面、哪种结果会改变下一步。
 * 原始身份 {@code eventId} 独立于章节标题与章号。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record StoryEvent(
        String eventId,
        String lineId,
        List<String> ownerIds,
        String question,
        String stake,
        List<String> closeRoutes,
        Origin origin,
        List<String> parentIds,
        List<String> aliases,
        String resolutionCriterion) {

    /** 兼容历史 9 参构造：未显式指定完成标准时置为 null，保持既有叙事帧哈希不变。 */
    public StoryEvent(String eventId,
                      String lineId,
                      List<String> ownerIds,
                      String question,
                      String stake,
                      List<String> closeRoutes,
                      Origin origin,
                      List<String> parentIds,
                      List<String> aliases) {
        this(eventId, lineId, ownerIds, question, stake, closeRoutes, origin, parentIds, aliases, null);
    }

    public enum Status {
        /** 蓝图预期或人物选择可能引起的新问题（仅用于提案，不可作为前情） */
        PROPOSED,
        /** 正文已触发且仍有可改变的结果 */
        OPEN,
        /** 当前缺少继续条件，暂放等待唤醒或到期复查 */
        DORMANT,
        /** 一条合法结局路线已有证据（允许留存后果供后续承接） */
        CLOSED,
        /** 从未在正文启动，预案撤回或已被合并 */
        RETIRED
    }

    public enum Origin {
        BLUEPRINT,
        CHARACTER_CHOICE,
        WORLD_EVENT,
        DERIVED_CONSEQUENCE,
        AUTHOR_LOCK
    }

    public enum Outcome {
        RESOLVED,
        FAILED,
        ABANDONED,
        SUPERSEDED,
        DISSOLVED
    }

    public enum Action {
        CONTINUE,
        FOLLOW_CONSEQUENCE,
        AFTERMATH,
        COMPRESS,
        TIME_SKIP,
        SWITCH_LINE,
        REPLAN
    }

    public StoryEvent {
        if (ownerIds != null) {
            ownerIds = Collections.unmodifiableList(new ArrayList<>(ownerIds));
        }
        if (closeRoutes != null) {
            closeRoutes = Collections.unmodifiableList(new ArrayList<>(closeRoutes));
        }
        if (parentIds != null) {
            parentIds = Collections.unmodifiableList(new ArrayList<>(parentIds));
        }
        if (aliases != null) {
            aliases = Collections.unmodifiableList(new ArrayList<>(aliases));
        }
        if (resolutionCriterion != null) {
            resolutionCriterion = resolutionCriterion.isBlank() ? null : resolutionCriterion.strip();
        }
    }
}
