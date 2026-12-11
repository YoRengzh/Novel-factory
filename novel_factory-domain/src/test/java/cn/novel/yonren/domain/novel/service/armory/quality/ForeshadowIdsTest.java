package cn.novel.yonren.domain.novel.service.armory.quality;

import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowIds.Reference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ForeshadowIdsTest {

    @Test
    @DisplayName("resolve：老数据无 ID 时支持唯一包含回退，多候选与短词一律拒收")
    void resolve_supportsUniqueLegacyContainsAndRejectsAmbiguousOrShort() {
        List<Reference> legacySingle = List.of(new Reference(null, "渡口的船何时返航"));
        assertEquals("渡口的船何时返航",
                Reference.parse("船何时返航").resolve(legacySingle, Function.identity()).text(),
                "老数据缺 ID 时，唯一子串应可正常销账");
        assertEquals("船何时返航",
                Reference.parse("渡口的船何时返航").resolve(List.of(new Reference(null, "船何时返航")), Function.identity()).text(),
                "反向包含（账本短、回收长）同样应可销账");

        List<Reference> legacyMulti = List.of(
                new Reference(null, "渡口的船何时返航"),
                new Reference(null, "南岸渡口的船何时返航"));
        assertNull(Reference.parse("船何时返航").resolve(legacyMulti, Function.identity()),
                "存在多个无 ID 候选时必须拒绝销账");

        List<Reference> shortCandidate = List.of(new Reference(null, "渡口的船何时返航"));
        assertNull(Reference.parse("返航船").resolve(shortCandidate, Function.identity()),
                "短于 4 字不得触发包含回退");
    }

    @Test
    @DisplayName("resolve：带 ID 条目不被无 ID 包含误关，带 ID 查询绝不降级文本")
    void resolve_respectsStableIdsStrictly() {
        List<Reference> withId = List.of(new Reference("F1-1", "渡口的船何时返航"));
        assertNull(Reference.parse("船何时返航").resolve(withId, Function.identity()),
                "已分配 ID 的条目不得被无 ID 包含匹配误关");
        assertNull(Reference.parse("[F9-9] 渡口的船何时返航").resolve(withId, Function.identity()),
                "携带不同 ID 时绝不降级为文本匹配");
    }

    @Test
    @DisplayName("resolve：拦截否定极性与相反动作冲突，放行对称否定与非否定词")
    void resolve_guardsAgainstSemanticConflicts() {
        assertNull(Reference.parse("备用钥匙未归还").resolve(
                List.of(new Reference(null, "备用钥匙归还")), Function.identity()));
        assertNull(Reference.parse("维修尚未完工").resolve(
                List.of(new Reference(null, "维修完工")), Function.identity()));
        assertNull(Reference.parse("乙方把绝密工程图纸还给甲方并销毁").resolve(
                List.of(new Reference(null, "甲方把绝密工程图纸交给乙方封存")), Function.identity()));

        assertEquals("未能离开渡口",
                Reference.parse("主角未能离开渡口").resolve(
                        List.of(new Reference(null, "未能离开渡口")), Function.identity()).text(),
                "双侧均为同类否定时可安全包含匹配");
        assertEquals("主角无意识写出未来年份的日期",
                Reference.parse("写出未来年份的日期").resolve(
                        List.of(new Reference(null, "主角无意识写出未来年份的日期")), Function.identity()).text(),
                "「无意识」「未来」不视为否定冲突");
    }

    @Test
    @DisplayName("matchPlantable：排期轻微改写可绑定，多候选或相反语义严禁绑定")
    void matchPlantable_handlesMinorRewritesAndRejectsConflicts() {
        List<Reference> singlePlan = List.of(new Reference(null, "渡口的船何时返航"));
        assertEquals("渡口的船何时返航",
                new Reference("F3-1", "船何时返航").matchPlantable(singlePlan, Function.identity()).text());
        assertEquals("渡口的船何时返航",
                new Reference("F3-1", "渡口老船何时返航").matchPlantable(singlePlan, Function.identity()).text());

        List<Reference> rephrasePlan = List.of(new Reference(null, "失踪的渡口账本藏在何处"));
        assertEquals("失踪的渡口账本藏在何处",
                new Reference("F4-1", "渡口账本究竟藏在何处").matchPlantable(rephrasePlan, Function.identity()).text());

        List<Reference> multiPlan = List.of(
                new Reference(null, "渡口的船何时返航"),
                new Reference(null, "南岸渡口的船何时返航"));
        assertNull(new Reference("F3-1", "船何时返航").matchPlantable(multiPlan, Function.identity()));

        assertNull(new Reference("F5-1", "北岸仓库的备用钥匙未归还").matchPlantable(
                List.of(new Reference(null, "北岸仓库的备用钥匙归还")), Function.identity()));
        assertNull(new Reference("F5-2", "守门人销毁了备用钥匙").matchPlantable(
                List.of(new Reference(null, "巡夜人将备用钥匙交给了守门人")), Function.identity()));
        assertNull(new Reference("F5-3", "乙方将图纸交还甲方随后销毁").matchPlantable(
                List.of(new Reference(null, "甲方把图纸交给乙方再封存")), Function.identity()));
    }

    @Test
    @DisplayName("normalizeScheduleId / extractScheduleId：识别 S 编号形态并与 F 编号严格隔离")
    void scheduleIdUtilities_parseStandardFormsAndIsolateForeshadowIds() {
        assertEquals("S1-2", ForeshadowIds.normalizeScheduleId("S1-2"));
        assertEquals("S1-2", ForeshadowIds.normalizeScheduleId("[s1-2]"));
        assertEquals("S1-2", ForeshadowIds.normalizeScheduleId("（S1-2）"));
        assertNull(ForeshadowIds.normalizeScheduleId("F1-2"));
        assertNull(ForeshadowIds.normalizeScheduleId("[S1-2] 排期描述"));

        assertEquals("S1-2", ForeshadowIds.extractScheduleId("s1-2"));
        assertEquals("S1-2", ForeshadowIds.extractScheduleId("[S1-2] 渡口的船何时返航"));
        assertEquals("S0-12-1", ForeshadowIds.extractScheduleId("S0-12-1"));
        assertNull(ForeshadowIds.extractScheduleId("[F1-2] 渡口的船何时返航"));
        assertNull(ForeshadowIds.extractScheduleId("渡口的船何时返航"));
    }
}
