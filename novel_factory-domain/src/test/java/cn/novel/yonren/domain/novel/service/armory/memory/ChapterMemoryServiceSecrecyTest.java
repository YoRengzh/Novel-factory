package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 本章禁泄清单构建测试：登记 payoffHints 的未揭伏笔进清单；揭示章（计划带回收/揭示意图）
 * 豁免；未登记/已回收/存量老数据自动跳过
 */
class ChapterMemoryServiceSecrecyTest {

    private final ChapterMemoryService service = new ChapterMemoryService(new ForeshadowPriorityService());

    private ChapterSummaryEntity summary(int chapterNo, String newForeshadow, String payoffHint) {
        ChapterSummaryEntity.SeedEntry seed = new ChapterSummaryEntity.SeedEntry();
        seed.setContent(newForeshadow);
        seed.setExcerpt(null);
        seed.setImportance(4);
        seed.setPayoffHints(payoffHint == null ? null : List.of(payoffHint));
        return ChapterSummaryEntity.builder()
                .chapterNo(chapterNo)
                .foreshadowingNew(newForeshadow == null ? null : List.of(newForeshadow))
                .foreshadowSeeds(seed == null ? null : List.of(seed))
                .build();
    }

    @Test
    void plantedForeshadowWithHints_inGuard() {
        ChapterSummaryEntity s = summary(3, "主角乙发现封存处出现异动", "封印之下是上古剑灵");

        ChapterMemoryService.SecrecyGuard guard = service.buildSecrecyGuard(List.of(s), new ChapterPlanItemEntity());

        assertFalse(guard.isEmpty());
        assertTrue(guard.keywords().contains("封印之下是上古剑灵"));
        assertTrue(guard.promptBlock().contains("【本章禁泄清单】"));
        assertTrue(guard.promptBlock().contains("主角乙发现封存处出现异动"));
    }

    @Test
    void revealChapter_exempted() {
        ChapterSummaryEntity s = summary(3, "主角乙发现封存处出现异动", "封印之下是上古剑灵");
        ChapterPlanItemEntity revealPlan = ChapterPlanItemEntity.builder().chapterNo(5)
                .keyEvents(List.of("回收第3章埋设的主角乙发现封存处出现异动"))
                .build();

        assertTrue(service.buildSecrecyGuard(List.of(s), revealPlan).isEmpty(), "无 ID 老条目允许同章唯一精确回收");
        revealPlan.setKeyEvents(List.of("回收第3章埋设的封存处出现异动"));
        assertFalse(service.buildSecrecyGuard(List.of(s), revealPlan).isEmpty(), "不能仅用部分描述授权");
    }

    @Test
    void markedOutcomeProtectsAnotherSameNamedPlantingAndSharedKeyword() {
        var earlier = secret(3, "F3-1", "守门人的真正身份", "先帝遗孤");
        earlier.getForeshadowSeeds().get(0).setPayoffHints(List.of("先帝遗孤", "旧朝暗印"));
        var later = secret(7, "F7-2", "守门人的真正身份", "北境细作");
        later.getForeshadowSeeds().get(0).setPayoffHints(List.of("北境细作", "旧朝暗印"));
        var plan = scenePlan(8, "她当众证实守门人是北境细作。\n【本章回收 F7-2】");
        var guard = service.buildSecrecyGuard(List.of(earlier, later), plan);

        assertEquals(List.of("先帝遗孤", "旧朝暗印"), guard.keywords());
        assertTrue(guard.promptBlock().contains("[F3-1]"));
        assertFalse(guard.promptBlock().contains("F7-2"));
        assertEquals(List.of("北境细作", "旧朝暗印"), later.getForeshadowSeeds().get(0).getPayoffHints());
    }

    @Test
    void hintsAndRecoveryWordsOutsideADefiniteMarkedOutcomeNeverAuthorize() {
        var planted = secret(7, "F7-2", "守门人的真正身份", "北境细作");
        planted.getForeshadowSeeds().get(0).setExcerpt("她猜测守门人是北境细作，却没有证据。");
        for (String outcome : List.of("她继续与守门人对质，得到新线索。\n【本章回收 F7-2】",
                "她猜测守门人是北境细作。\n【本章回收 F7-2】", "【本章回收 F7-2】",
                "她当场证实真相。【本章回收 F7-2】", "她当场证实真相。\n【本章回收 F7-20】",
                "她可能证实守门人的身份。\n【本章回收 F7-2】", "她准备下章证实守门人的身份。\n【本章回收 F7-2】")) {
            var plan = scenePlan(8, outcome);
            plan.setGoal("提到北境细作\n【本章回收 F7-2】");
            plan.setKeyEvents(List.of("揭晓守门人的真正身份", "【本章回收 F7-2】"));
            assertEquals(List.of("北境细作"), service.buildSecrecyGuard(List.of(planted), plan).keywords(), outcome);
        }
    }

    @Test
    void hardPayoffAndChapterRevealLimitOutrankTheMarker() {
        var planted = secret(7, "F7-2", "守门人的真正身份", "北境细作");
        planted.getForeshadowSeeds().get(0).setScheduledPayoffChapter(10);
        var plan = scenePlan(8, "她核对军籍后证实守门人是北境细作。\n【本章回收 F7-2】");
        assertEquals(List.of("北境细作"), service.buildSecrecyGuard(List.of(planted), plan).keywords());

        plan.setChapterNo(10);
        plan.setSuspenseBeat("本章只停留在怀疑，不得揭晓 F7-2 的真相");
        assertEquals(List.of("北境细作"), service.buildSecrecyGuard(List.of(planted), plan).keywords());
        plan.setSuspenseBeat("本章不得揭晓 F7-1 的真相");
        assertTrue(service.buildSecrecyGuard(List.of(planted), plan).isEmpty());
    }

    @Test
    void onlyCoreAndSpecificHintsSurviveAndRenderedTermsExactlyMatchTheScanner() {
        var old = summary(4, "旧案复核", "红衣御医"); // 兼容：旧高位 null 不回写
        var low = secret(6, "F6-1", "钥匙损坏的缘由", "府库早已失窃");
        low.getForeshadowSeeds().get(0).setImportance(3);
        var falseFlag = secret(6, "F6-2", "窗外红点", "岗哨伪装");
        falseFlag.getForeshadowSeeds().get(0).setResolvable(false);
        var recent = secret(7, "F7-2", "队长私下投靠谁", "旧朝暗哨");
        var specific = java.util.stream.IntStream.range(0, 12).mapToObj(n -> "王印来源密令" + n + "号").toList();
        var recentHints = new java.util.ArrayList<>(List.of("周二晚", "去看看", "王印", "旧朝暗哨"));
        recentHints.addAll(specific);
        recent.getForeshadowSeeds().get(0).setPayoffHints(recentHints);
        var plan = scenePlan(8, "她继续搜查队长的物证。");
        var guard = service.buildSecrecyGuard(List.of(old, low, falseFlag, recent), plan);
        assertEquals(12, guard.keywords().size());
        assertEquals("旧朝暗哨", guard.keywords().get(0), "明确核心秘密次章仍禁");
        var rendered = guard.promptBlock().lines().filter(line -> line.contains("→ 禁泄："))
                .flatMap(line -> java.util.Arrays.stream(line.split("→ 禁泄：", 2)[1].split("、"))).toList();
        assertEquals(guard.keywords(), rendered);
        assertFalse(guard.promptBlock().contains(specific.get(11)));
        assertEquals(List.of("红衣御医"), service.buildSecrecyGuard(List.of(old, low, falseFlag), plan).keywords());
    }

    @Test
    void legacyDuplicateDescriptionsInOneChapterCannotBorrowAnotherSeedsKeywords() {
        var first = summary(3, "密匣来处", "失落国玺");
        var secondSeed = summary(3, "密匣来处", "双生密契").getForeshadowSeeds().get(0);
        first.setForeshadowSeeds(List.of(first.getForeshadowSeeds().get(0), secondSeed));
        assertTrue(service.buildSecrecyGuard(List.of(first), scenePlan(8, "她继续追查密匣。")).isEmpty());
    }

    private ChapterSummaryEntity secret(int chapter, String id, String content, String hint) {
        var summary = summary(chapter, content, hint);
        var seed = summary.getForeshadowSeeds().get(0);
        seed.setForeshadowId(id);
        seed.setResolvable(true);
        return summary;
    }

    private ChapterPlanItemEntity scenePlan(int chapter, String outcome) {
        return ChapterPlanItemEntity.builder().chapterNo(chapter).schemaVersion(2).scenes(List.of(
                new ScenePlan("s1", List.of("林青"), "搜查守门人", "线索有限", List.of(), outcome,
                        "推进", List.of(), "城门", null))).build();
    }

    @Test
    void advancingWithoutReveal_notExempted() {
        // 计划只推进伏笔（调查）而未到揭示，禁泄清单仍生效
        ChapterSummaryEntity s = summary(3, "主角乙发现封存处出现异动", "封印之下是上古剑灵");
        ChapterPlanItemEntity advancePlan = ChapterPlanItemEntity.builder()
                .keyEvents(List.of("主角乙继续调查封存处出现异动的缘由"))
                .build();

        assertFalse(service.buildSecrecyGuard(List.of(s), advancePlan).isEmpty());
    }

    @Test
    void resolvedForeshadow_outOfGuard() {
        ChapterSummaryEntity planted = summary(3, "主角乙发现封存处出现异动", "封印之下是上古剑灵");
        ChapterSummaryEntity resolved = ChapterSummaryEntity.builder()
                .chapterNo(5)
                .foreshadowingResolved(List.of("主角乙发现封存处出现异动"))
                .build();

        assertTrue(service.buildSecrecyGuard(List.of(planted, resolved), new ChapterPlanItemEntity()).isEmpty(),
                "已回收伏笔不再是秘密");
    }

    @Test
    void legacySeedWithoutHints_skipped() {
        // 存量数据（无 payoffHints）不误伤：不进清单，仅靠审校兜底
        ChapterSummaryEntity legacy = ChapterSummaryEntity.builder()
                .chapterNo(3)
                .foreshadowingNew(List.of("主角乙发现封存处出现异动"))
                .build();

        assertTrue(service.buildSecrecyGuard(List.of(legacy), new ChapterPlanItemEntity()).isEmpty());
    }

    @Test
    void disclosedHintInPlantingExcerpt_excludedFromGuard() {
        ChapterSummaryEntity s = secret(3, "F3-2", "城门暗格藏物", "玄铁令牌");
        var seed = s.getForeshadowSeeds().get(0);
        seed.setExcerpt("他顺手掀开暗格木板，里头赫然压着一块玄铁令牌。");
        seed.setPayoffHints(List.of("玄铁令牌", "先帝密诏"));

        ChapterMemoryService.SecrecyGuard guard = service.buildSecrecyGuard(List.of(s), scenePlan(5, "继续追查线索。"));

        assertFalse(guard.isEmpty());
        assertFalse(guard.keywords().contains("玄铁令牌"), "埋设原文已明写的词不应进禁泄表");
        assertTrue(guard.keywords().contains("先帝密诏"), "未公开的真实谜底词仍须保留");
    }

    @Test
    void emptySummaries_safe() {
        assertTrue(service.buildSecrecyGuard(null, null).isEmpty());
        assertTrue(service.buildSecrecyGuard(List.of(), null).isEmpty());
    }
}
