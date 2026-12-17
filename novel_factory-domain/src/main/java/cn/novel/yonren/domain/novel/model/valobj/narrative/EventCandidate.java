package cn.novel.yonren.domain.novel.model.valobj.narrative;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** 摘要模型的短引用候选。身份、章号、稿件哈希均由正式稿绑定器生成。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record EventCandidate(String ref, EventChange.Kind kind, String question, String quote,
                             String attribution, String fact, StoryEvent.Outcome outcome, String consequence,
                             String consumeRef, String parentRef, String wakeCondition, Integer recheckAfterChapter,
                             String resolutionCriterion) {

    /** 兼容历史 12 参构造：未显式指定完成标准时置为 null。 */
    public EventCandidate(String ref, EventChange.Kind kind, String question, String quote,
                          String attribution, String fact, StoryEvent.Outcome outcome, String consequence,
                          String consumeRef, String parentRef, String wakeCondition, Integer recheckAfterChapter) {
        this(ref, kind, question, quote, attribution, fact, outcome, consequence,
                consumeRef, parentRef, wakeCondition, recheckAfterChapter, null);
    }
}
