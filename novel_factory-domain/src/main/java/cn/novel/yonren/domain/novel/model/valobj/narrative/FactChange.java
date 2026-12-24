package cn.novel.yonren.domain.novel.model.valobj.narrative;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 窄范围可回放事实增量（v2 叙事帧可选扩展）：
 * 首期仅覆盖已绑定物品的持有（HOLDING）、位置（LOCATION）、可用性（AVAILABILITY）三项属性。
 * 版本号与正文证据区间一律由服务端程序确定性签发，不信任模型自填 ID、章号或哈希。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record FactChange(
        String versionId,
        String objectKey,
        Attribute attribute,
        Operation operation,
        String value,
        String relatedEntity,
        String replacesVersionId,
        EvidenceRef evidenceRef,
        List<String> directDependencyVersionIds,
        Integer chapterNo,
        Integer sequenceInChapter,
        String note) {

    public enum Attribute {
        HOLDING,
        LOCATION,
        AVAILABILITY
    }

    public enum Operation {
        /** 明确观察确立属性或替换原值；断点后由独立新证据重新确立。 */
        SET,
        /** 明确终止该属性适用性且无新值，绝不向前查找复活旧值。 */
        END,
        /** 存在可信依据表明原值不可靠但新值未定，仅该属性待核且不给旧值背书。 */
        SUSPEND
    }

    public FactChange {
        if (directDependencyVersionIds != null) {
            directDependencyVersionIds = Collections.unmodifiableList(new ArrayList<>(directDependencyVersionIds));
        }
    }
}
