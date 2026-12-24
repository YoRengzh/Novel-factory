package cn.novel.yonren.domain.novel.model.valobj.plan;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

/** 规划时只读本次目录编号，绑定后只保存来源章和原始引文。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SceneRecall(Integer chapterNo, String evidence, String id) {
    public SceneRecall(int chapterNo, String evidence) {
        this(chapterNo, evidence, null);
    }

    public static SceneRecall fromSelection(JsonNode value) {
        String id = value.asText("").strip();
        return id.isEmpty() ? null : new SceneRecall(null, null, id);
    }
}
