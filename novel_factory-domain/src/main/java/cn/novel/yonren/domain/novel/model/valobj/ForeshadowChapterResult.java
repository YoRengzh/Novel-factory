package cn.novel.yonren.domain.novel.model.valobj;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Objects;

/** 本章伏笔裁决的落盘结果。存在但无确认项时，不再回退到摘要模型的旧文本字段。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ForeshadowChapterResult(int version, String manuscriptHash, List<Decision> plantings,
                                       List<Decision> resolutions) {
    public static final int CURRENT_VERSION = 1;

    public ForeshadowChapterResult {
        plantings = plantings == null ? List.of() : List.copyOf(plantings);
        resolutions = resolutions == null ? List.of() : List.copyOf(resolutions);
    }

    public boolean appliesTo(String hash) {
        return version == CURRENT_VERSION && manuscriptHash != null && !manuscriptHash.isBlank()
                && Objects.equals(manuscriptHash, hash);
    }

    public enum Status { CONFIRMED, REJECTED, UNVERIFIED }

    public enum Source { LOCAL, MODEL, LEGACY, NONE }

    /** 旧账没有 F 时，以埋设章和原登记文本定位，不凭相似文字识别。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Decision(String claim, String foreshadowId, String scheduleId, Integer plantChapter,
                           String legacyContent, Status status, Source source, String quote, String reason) {
        public boolean confirmed() {
            return status == Status.CONFIRMED;
        }
    }
}
