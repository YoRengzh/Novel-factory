package cn.novel.yonren.domain.novel.model.valobj.plan;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 章节内的权威场景计划；事实引用不是未来结果，里程碑引用不是完成证明。
 * resistance 可声明外部阻力、内在犹疑或认知不确定性；function 可用过渡/消化/余韵等前缀带说明。
 * causality 是可选补充，不提升 v2 版本，也不把角色相信的内容当作世界事实。
 * subtext 是可选写手戏底，须经按场的视角和禁泄投影，不是事实、任务或检索材料。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ScenePlan(String id, List<String> characters, String intention, String resistance,
                        List<FactReference> entryStates, String outcome, String function,
                        List<String> milestoneRefs, String location, String time,
                        @JsonInclude(JsonInclude.Include.NON_NULL) SceneCausality causality,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String subtext,
                        @JsonInclude(JsonInclude.Include.NON_NULL) SceneRecall recall) {

    public ScenePlan(String id, List<String> characters, String intention, String resistance,
                     List<FactReference> entryStates, String outcome, String function,
                     List<String> milestoneRefs, String location, String time, SceneCausality causality, String subtext) {
        this(id, characters, intention, resistance, entryStates, outcome, function,
                milestoneRefs, location, time, causality, subtext, null);
    }

    public ScenePlan withRecall(SceneRecall source) {
        return new ScenePlan(id, characters, intention, resistance, entryStates, outcome, function,
                milestoneRefs, location, time, causality, subtext, source);
    }

    /** 保留旧十参、十一参入口；缺省可选字段为 null，不改变旧 JSON/hash。 */
    public ScenePlan(String id, List<String> characters, String intention, String resistance,
                     List<FactReference> entryStates, String outcome, String function,
                     List<String> milestoneRefs, String location, String time) {
        this(id, characters, intention, resistance, entryStates, outcome, function,
                milestoneRefs, location, time, null, null);
    }

    public ScenePlan(String id, List<String> characters, String intention, String resistance,
                     List<FactReference> entryStates, String outcome, String function,
                     List<String> milestoneRefs, String location, String time, SceneCausality causality) {
        this(id, characters, intention, resistance, entryStates, outcome, function,
                milestoneRefs, location, time, causality, null);
    }

    public ScenePlan {
        characters = safeList(characters);
        entryStates = safeList(entryStates);
        milestoneRefs = safeList(milestoneRefs);
    }

    private static <T> List<T> safeList(List<T> values) {
        // 保留非法 null 元素给 policy 精确报错，不在 JSON 读取时绕过校验。
        // 各字段持有独立列表，兼容序列化器的引用检测不能把两个空数组写成共享对象引用。
        return Collections.unmodifiableList(values == null ? new ArrayList<>() : new ArrayList<>(values));
    }
}
