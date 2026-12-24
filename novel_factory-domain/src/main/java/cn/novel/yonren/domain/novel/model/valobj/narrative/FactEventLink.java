package cn.novel.yonren.domain.novel.model.valobj.narrative;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * v2 叙事帧中的稀疏跨层关联：仅对确有依赖关系的事件变化与事实版本登记关联，
 * 不把物品版本混入已有语义的 causeIds、character factId 或事件 ID 字段。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record FactEventLink(
        String eventId,
        String eventChangeId,
        String factVersionId,
        String objectKey,
        FactChange.Attribute attribute) {
}
