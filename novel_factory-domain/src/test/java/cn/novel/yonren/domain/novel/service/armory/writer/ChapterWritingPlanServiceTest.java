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
    void legacyProjectsOnlyBackedVisibleSubtextIntoItsOwnSectionAfterPreparation() {
        String visibleCue = "把药签反扣在桌面";
        String privateCue = "先试探沈砚是否知情";
        var causality = new SceneCausality(null, List.of(new SceneCausality.CausalStep(
                "周芸", "来借钥匙", "沈砚", visibleCue, null, null)), null, null);
        var first = new ScenePlan("s-1", List.of("周芸", "沈砚"), "借钥匙", "门已锁", List.of(),
                "借到钥匙", "交涉", List.of(), "仓库", null, causality,
                "内心｜周芸｜" + privateCue + "\n可见｜沈砚｜" + visibleCue);
        var second = new ScenePlan("s-2", List.of("沈砚"), "查看账本", "字迹模糊", List.of(),
                "看见账本", "核对", List.of(), "库房", null, null, "可见｜沈砚｜" + visibleCue);
        var item = ChapterPlanItemEntity.builder().schemaVersion(2).scenes(List.of(first, second)).build();
        var service = new ChapterWritingPlanService((module, call) -> {
            assertFalse(call.getUserPrompt().contains(privateCue), "未过滤私心不得发给整理模型");
            assertFalse(call.getUserPrompt().contains("台面下心思与信息差"));
            return """
                    {"sections":[{"viewpoint":"周芸","scenes":[{"number":1,"events":"借到钥匙"}]},
                    {"viewpoint":"沈砚","scenes":[{"number":2,"events":"看见账本"}]}]}
                    """;
        });

        var plan = service.prepare(new StoryVO(), item, 2, "", List.of());

        var firstSection = plan.sections().get(0);
        assertTrue(firstSection.render().contains("沈砚的可见反应：" + visibleCue));
        assertFalse(firstSection.render().contains(privateCue), "模型自行填写的 viewpoint 不授权私心");
        assertEquals("借到钥匙", firstSection.brief());
        assertEquals("借到钥匙", firstSection.scenes().get(0).events());
        assertFalse(plan.sections().get(1).render().contains(visibleCue), "不能借用其他场景的步骤");
    }

    @Test
    void legacyPayoffFollowsSupportingSectionWithoutChangingItsEventsOrBrief() {
        String label = "【本章读者回报】";
        String payoff = "周芸取回押金";
        var first = new ScenePlan("s-1", List.of("周芸"), "找收据", "柜门上锁", List.of(),
                "她拿到收据", "核对", List.of(), "仓库", null);
        var second = new ScenePlan("s-2", List.of("周芸"), "退押金", "账房须对账", List.of(),
                payoff + "，交割结束", "交涉", List.of(), "账房", null);
        var item = ChapterPlanItemEntity.builder().schemaVersion(2).scenes(List.of(first, second))
                .chapterPayoff(payoff).build();
        var service = new ChapterWritingPlanService((module, call) -> {
            assertFalse(call.getUserPrompt().contains(label), "先按原有场景与视角整理，再投影回报");
            return """
                    {"sections":[{"viewpoint":"周芸","scenes":[{"number":1,"events":"找到收据"}]},
                    {"viewpoint":"周芸","scenes":[{"number":2,"events":"周芸取回押金"}]}]}
                    """;
        });

        var sections = service.prepare(new StoryVO(), item, 2, "", List.of()).sections();

        assertFalse(sections.get(0).render().contains(label));
        assertTrue(sections.get(1).render().contains("【场景 2】" + payoff + "\n" + label));
        assertEquals(payoff, sections.get(1).scenes().get(0).events());
        assertEquals(payoff, sections.get(1).brief());
    }

    @Test
    void legacyDoesNotReintroduceAPayoffOmittedBySectionPreparation() {
        String hiddenPayoff = "铜钟被写成了密约的凭据";
        var scene = new ScenePlan("s-1", List.of("周芸"), "听柜房动静", "木门锁着", List.of(),
                hiddenPayoff, "追查", List.of(), "柜房", null);
        var item = ChapterPlanItemEntity.builder().schemaVersion(2).scenes(List.of(scene))
                .chapterPayoff(hiddenPayoff).build();
        var service = new ChapterWritingPlanService((module, call) -> """
                {"sections":[{"viewpoint":"周芸","scenes":[{"number":1,"events":"周芸只听见柜内一声撞响"}]}]}
                """);

        String rendered = service.prepare(new StoryVO(), item, 2, "", List.of()).sections().get(0).render();

        assertFalse(rendered.contains(hiddenPayoff));
        assertFalse(rendered.contains("【本章读者回报】"));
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
