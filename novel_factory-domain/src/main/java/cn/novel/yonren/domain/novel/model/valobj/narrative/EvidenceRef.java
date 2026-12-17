package cn.novel.yonren.domain.novel.model.valobj.narrative;

import com.alibaba.fastjson2.annotation.JSONField;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 可定位的正文或权威记忆证据引用；偏移采用 Java UTF-16 左闭右开区间 {@code [start, end)}。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record EvidenceRef(
        Integer chapterNo,
        String manuscriptHash,
        SourceType sourceType,
        String sourceId,
        Integer start,
        Integer end,
        String quote,
        String attribution,
        String scope) {

    public enum SourceType {
        MANUSCRIPT,
        CHARACTER_EFFECT,
        CHARACTER_BEAT,
        AUTHOR_CORRECTION,
        SUMMARY_MEMORY
    }

    /** 是否具备合法的 Java UTF-16 原文切片区间。 */
    @JsonIgnore
    @JSONField(serialize = false, deserialize = false)
    public boolean hasValidSpan() {
        return start != null && end != null && start >= 0 && end > start;
    }

    /** 是否为可支持世界状态变更的强证据（排除假设、转述与歧义片段）。 */
    @JsonIgnore
    @JSONField(serialize = false, deserialize = false)
    public boolean isStrongWorldEvidence() {
        if (sourceType == SourceType.AUTHOR_CORRECTION) {
            return quote != null && !quote.isBlank();
        }
        if (sourceType != SourceType.MANUSCRIPT && sourceType != SourceType.CHARACTER_EFFECT) {
            return false;
        }
        if (quote == null || quote.isBlank()) {
            return false;
        }
        if (attribution == null) {
            return true;
        }
        return !"HYPOTHETICAL".equals(attribution)
                && !"REPORTED".equals(attribution)
                && !"AMBIGUOUS".equals(attribution);
    }
}
