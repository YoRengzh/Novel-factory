package cn.novel.yonren.domain.novel.service.armory.quality;

import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlotStagnationPolicyTest {
    @Test
    void requiresSameConcreteUnresolvedActionAcrossThreeChapters() {
        for (String subject : List.of("退转让单", "护山阵盘", "药谷入门名额", "案发楼监控")) {
            var findings = PlotStagnationPolicy.checkStagnation(List.of(
                    written(2, "顾岩复核了同一张" + subject + "，仍未办妥。"),
                    written(1, "两人核对" + subject + "，尚无结果。")),
                    List.of(plan(3, "再次查验那份" + subject, "始终未办结")));
            assertEquals(1, findings.size(), subject);
            var finding = findings.get(0);
            assertEquals(2, finding.executedPredecessors());
            assertEquals(3, finding.chapterNo());
            assertEquals(subject, finding.object());
        }
    }

    @Test
    void sameSegmentUsesPriorPlansButDoesNotDescribeThemAsExecuted() {
        var plans = List.of(plan(2, "查验转让单", "尚未办结"), plan(3, "复核这张转让单", "仍没结果"));
        var mixed = PlotStagnationPolicy.checkStagnation(List.of(written(1, "两人核对转让单，没有结果。")), plans);
        assertEquals(1, mixed.size());
        assertEquals(1, mixed.get(0).executedPredecessors());

        var onlyPlan = PlotStagnationPolicy.checkStagnation(List.of(), List.of(
                plan(1, "确认转让单", "尚未敲定"), plans.get(0), plans.get(1)));
        assertEquals(1, onlyPlan.size());
        assertEquals(0, onlyPlan.get(0).executedPredecessors());
        assertTrue(onlyPlan.get(0).description().contains("尚未实写"));
    }

    @Test
    void samePlaceOrObjectWithARealResultOrDifferentActionIsNotStagnation() {
        var history = List.of(written(1, "甲核对退转让单，仍未办结。"), written(2, "乙复核退转让单，尚无结果。"));
        assertTrue(PlotStagnationPolicy.checkStagnation(history,
                List.of(plan(3, "再次核对退转让单", "退转让单盖章交付"))).isEmpty());
        assertTrue(PlotStagnationPolicy.checkStagnation(history,
                List.of(plan(3, "打听退转让单", "仍没结果"))).isEmpty());
        assertTrue(PlotStagnationPolicy.checkStagnation(history, List.of(
                ChapterPlanItemEntity.builder().chapterNo(3).schemaVersion(2).scenes(List.of(
                        scene("continued", "复核退转让单", "仍未办结"),
                        scene("new", "赶回同一家铺子", "发现伪造的印章"))).build())).isEmpty());
        assertTrue(PlotStagnationPolicy.checkStagnation(List.of(history.get(0),
                        written(2, "乙复核退转让单，虽未办结但查出了背后的假签名。")),
                List.of(plan(3, "复核退转让单", "仍未办结"))).isEmpty());
    }

    @Test
    void optionalCausalityWithoutStepsDoesNotBreakTheSoftCheck() {
        var chapter = ChapterPlanItemEntity.builder().chapterNo(3).schemaVersion(2)
                .scenes(List.of(new ScenePlan("sc3", List.of("顾岩"), "复核转让单", "材料不足", List.of(),
                        "仍未办结", "承接", List.of(), "老铺", "午后", new SceneCausality(null, null, null, null))))
                .build();
        assertEquals(1, PlotStagnationPolicy.checkStagnation(List.of(
                written(1, "甲核对转让单，仍未办结。"), written(2, "乙复核转让单，仍无结果。")), List.of(chapter)).size());
    }

    @Test
    void gapsConflictingCopiesPartialAndFutureSummariesDoNotProveThreeChapters() {
        var a = written(1, "甲核对转让单，仍未办结。");
        var b = written(2, "乙复核转让单，仍无结果。");
        var candidate = List.of(plan(3, "复核转让单", "没有进展"));
        assertTrue(PlotStagnationPolicy.checkStagnation(List.of(a, written(3, b.getSummary())), candidate).isEmpty());
        assertTrue(PlotStagnationPolicy.checkStagnation(List.of(a, b, written(2, b.getSummary())), candidate).isEmpty());
        b.setPartial(true);
        assertTrue(PlotStagnationPolicy.checkStagnation(List.of(a, b), candidate).isEmpty());
    }

    private static ChapterSummaryEntity written(int no, String summary) {
        return ChapterSummaryEntity.builder().chapterNo(no).summary(summary).placePoint("老铺").build();
    }

    private static ChapterPlanItemEntity plan(int no, String intention, String outcome) {
        return ChapterPlanItemEntity.builder().chapterNo(no).schemaVersion(2)
                .scenes(List.of(scene("sc" + no, intention, outcome))).build();
    }

    private static ScenePlan scene(String id, String intention, String outcome) {
        return new ScenePlan(id, List.of("顾岩"), intention, "眼下材料不足", List.of(), outcome,
                "承接", List.of(), "老铺", "午后");
    }
}
