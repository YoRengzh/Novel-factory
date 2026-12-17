package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EventCandidate;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange;
import cn.novel.yonren.domain.novel.model.valobj.narrative.PlanBinding;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.narrative.EventEvidenceBinder;
import cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeFrameBuilder;
import cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay;
import cn.novel.yonren.domain.novel.service.armory.narrative.PlanImpactPolicy;
import cn.novel.yonren.domain.novel.service.armory.memory.CharacterStateProjector;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlanPremisesTest {

    @Test
    void planningOffersDormantWakeAndConsequenceRefsAndSharesStableIdentityWithSummaryCatalog() {
        var cfg = new StoryProperties.NarrativeProperties();
        cfg.setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        cfg.setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L2);

        List<ChapterSummaryEntity> history = new ArrayList<>();
        // 第 1-2 章：到期休眠事件
        var ms1 = new ChapterManuscript(1, "第1章", "议事厅立案审查港口听证。");
        commit(history, ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ms1.hash())
                .eventCandidates(List.of(new EventCandidate(null, EventChange.Kind.OPEN, "港口听证审查",
                        ms1.content(), "EXPLICIT_NARRATION", null, null, null, null, null, null, null))).build(), ms1);
        var ms2 = new ChapterManuscript(2, "第2章", "港口听证审查延期，等听证重启令下达。");
        commit(history, ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(ms2.hash())
                .eventReferenceTable(EventEvidenceBinder.catalog(history, 2, null).ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.DEFER, null,
                        ms2.content(), "EXPLICIT_NARRATION", null, null, null, null, null, "听证重启令", 10))).build(), ms2);

        // 第 3-4 章：已关闭事件并留未承接后果
        var ms3 = new ChapterManuscript(3, "第3章", "公会受理印章罚金争议。");
        commit(history, ChapterSummaryEntity.builder().chapterNo(3).manuscriptHash(ms3.hash())
                .eventCandidates(List.of(new EventCandidate(null, EventChange.Kind.OPEN, "印章罚金争议",
                        ms3.content(), "EXPLICIT_NARRATION", null, null, null, null, null, null, null))).build(), ms3);
        var cat4 = EventEvidenceBinder.catalog(history, 4, null);
        String openId3 = history.get(2).getNarrativeFrame().newDefinitions().get(0).eventId();
        String eRef4 = cat4.ids().entrySet().stream().filter(e -> openId3.equals(e.getValue()))
                .map(java.util.Map.Entry::getKey).findFirst().orElseThrow();
        var ms4 = new ChapterManuscript(4, "第4章", "印章罚金争议裁决落定，须缴纳三百银元。");
        commit(history, ChapterSummaryEntity.builder().chapterNo(4).manuscriptHash(ms4.hash())
                .eventReferenceTable(cat4.ids())
                .eventCandidates(List.of(new EventCandidate(eRef4, EventChange.Kind.CLOSE, null,
                        ms4.content(), "EXPLICIT_NARRATION", "印章罚金争议裁决落定",
                        StoryEvent.Outcome.RESOLVED, "缴纳三百银元", null, null, null, null))).build(), ms4);

        // 第 5..16 章：新增 12 个进行中事件模拟高频活跃事件挤压
        for (int i = 0; i < 12; i++) {
            int ch = 5 + i;
            var ms = new ChapterManuscript(ch, "第" + ch + "章", "城防司立案核查巡逻事务" + (i + 1) + "。");
            commit(history, ChapterSummaryEntity.builder().chapterNo(ch).manuscriptHash(ms.hash())
                    .eventCandidates(List.of(new EventCandidate(null, EventChange.Kind.OPEN, "巡逻事务" + (i + 1),
                            ms.content(), "EXPLICIT_NARRATION", null, null, null, null, null, null, null))).build(), ms);
        }

        // 1. 规划前提必须列出 W1（到期休眠）与 C1（待承接后果）
        var premises = PlanPremises.from(history, 17, cfg);
        assertTrue(premises.choices().containsKey("W1"), "规划前提应提供到期休眠事件短编号 W1");
        assertTrue(premises.choices().containsKey("C1"), "规划前提应提供待承接后果短编号 C1");
        assertTrue(premises.prompt().contains("听证重启令"));
        assertTrue(premises.prompt().contains("缴纳三百银元"));

        // 2. 规划模型选中 W1 与 C1 后绑定进 PlanBinding，且不触发休眠硬冲突
        ChapterPlanItemEntity item = ChapterPlanItemEntity.builder()
                .chapterNo(17).title("第17章").premiseRefs(List.of("W1", "C1")).build();
        premises.bind(StageBlueprintEntity.builder().stageNo(1).build(), item);
        PlanBinding binding = item.getPlanBinding();
        assertNotNull(binding);
        assertEquals(2, binding.eventRefs().size());
        assertTrue(binding.dependsOn().stream().noneMatch(d -> d.kind() == PlanBinding.DependencyKind.REQUIRES_OPEN));
        assertTrue(binding.dependsOn().stream().anyMatch(d -> d.kind() == PlanBinding.DependencyKind.SOFT_MOTIVE
                && "WAKE".equals(d.expectedState())));
        assertTrue(binding.dependsOn().stream().anyMatch(d -> d.kind() == PlanBinding.DependencyKind.SOFT_MOTIVE
                && "CONSUME".equals(d.expectedState())));

        var view16 = NarrativeReplay.through(history, 16);
        assertFalse(PlanImpactPolicy.analyze(item, view16, CharacterStateProjector.project(history, 17), Set.of()).hasHardConflict(),
                "选中 W1/C1 的计划在写前检查中应正常放行");

        // 3. 摘要目录共享本章选中身份，为 W1 与 C1 分配合法短编号
        var summaryCatalog = EventEvidenceBinder.catalog(history, 17, item);
        String dormantEventId = premises.choices().get("W1").targetId();
        String consequenceRef = premises.choices().get("C1").targetId();
        assertTrue(summaryCatalog.ids().containsValue(dormantEventId), "摘要目录必须包含规划选中的休眠事件");
        assertTrue(summaryCatalog.ids().containsValue(consequenceRef), "摘要目录必须包含规划选中的待承接后果");
    }

    private static void commit(List<ChapterSummaryEntity> history, ChapterSummaryEntity summary, ChapterManuscript ms) {
        var prior = NarrativeReplay.through(history, ms.chapterNo() - 1);
        var bound = EventEvidenceBinder.bind(history, prior, summary, ms);
        summary.setNarrativeFrame(NarrativeFrameBuilder.build(prior, summary, ms,
                bound.definitions(), bound.changes(), List.of(), "narrative-v1"));
        history.add(summary);
    }
}
