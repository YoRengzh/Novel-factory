package cn.novel.yonren.domain.novel.service.armory.writer;

import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.service.armory.plan.ScenePlanPolicy;
import cn.novel.yonren.types.exception.AppException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ChapterWritingPlanServiceTest {
    @Test
    void retriesWithoutFallingBackToTheFullPlan() {
        var calls = new AtomicInteger();
        var item = ChapterPlanItemEntity.builder().keyEvents(List.of("借钥匙", "看见账本")).build();
        var service = new ChapterWritingPlanService((module, call) -> switch (calls.incrementAndGet()) {
            case 1 -> """
                    {"sections":[{"viewpoint":"周芸","entry":"本卷答案是红匣密约",
                    "scenes":[{"number":1,"events":"借钥匙"},{"number":2,"events":"看见账本"}]}]}
                    """;
            default -> """
                    {"sections":[{"viewpoint":"周芸","entry":"来借钥匙",
                    "scenes":[{"number":1,"events":"借钥匙"},{"number":2,"events":"看见账本"}]}]}
                    """;
        });

        var plan = service.prepare(new StoryVO(), item, 2, "本卷答案是红匣密约", List.of("红匣密约"));

        assertEquals(2, calls.get());
        assertFalse(plan.sections().get(0).render().contains("红匣密约"));
        assertEquals(List.of(1, 2), plan.sections().get(0).scenes().stream().map(ChapterWritingPlan.Scene::number).toList());
    }

    @Test
    void legacyWritingPreparationHidesWithheldAndForbiddenActorCues() {
        var actor = new SceneCausality.ActorInput("周芸", null, null, List.of(), List.of(), null,
                null, "听见脚步就把账本合上", "在门口提起红匣密约", "她已经调包账本");
        var causality = new SceneCausality(List.of(actor), List.of(), null, List.of());
        var scene = new ScenePlan("s-1", List.of("周芸"), "借钥匙", "门已锁",
                List.of(), "借到钥匙", "交涉", List.of(), "仓库", null, causality);
        var item = ChapterPlanItemEntity.builder().schemaVersion(2).scenes(List.of(scene)).build();
        var service = new ChapterWritingPlanService((module, call) -> {
            String prompt = call.getUserPrompt();
            assertTrue(prompt.contains("听见脚步就把账本合上"));
            assertTrue(prompt.contains("借到钥匙"));
            assertFalse(prompt.contains("withheld"));
            assertFalse(prompt.contains("她已经调包账本"));
            assertFalse(prompt.contains("红匣密约"));
            return """
                    {"sections":[{"viewpoint":"周芸","scenes":[{"number":1,"events":"借到钥匙"}]}]}
                    """;
        });

        var plan = service.prepare(new StoryVO(), item, 2, "", List.of("红匣密约"));

        assertFalse(plan.sections().get(0).render().contains("她已经调包账本"));
        assertTrue(ScenePlanPolicy.render(item.getScenes()).contains("她已经调包账本"));
    }

    @Test
    void omittedScenePreventsDraftingFromIncompleteMaterial() {
        var item = ChapterPlanItemEntity.builder().keyEvents(List.of("借钥匙", "看见账本")).build();
        var service = new ChapterWritingPlanService((module, call) -> """
                {"sections":[{"viewpoint":"周芸","scenes":[{"number":1,"events":"借钥匙"}]}]}
                """);

        assertThrows(AppException.class, () -> service.prepare(new StoryVO(), item, 2, "完整计划", List.of()));
    }
}
