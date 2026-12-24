package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 自动禁泄退出契约测试：无论历史摘要是否携带模型生成的 payoffHints 或 importance，
 * buildSecrecyGuard 均不再向写手或审校注入自动禁泄清单，避免模型自造禁令卡死剧情推进。
 */
class ChapterMemoryServiceSecrecyTest {

    private final ChapterMemoryService service = new ChapterMemoryService(new ForeshadowPriorityService());

    private ChapterSummaryEntity summary(int chapterNo, String newForeshadow, String payoffHint) {
        ChapterSummaryEntity.SeedEntry seed = new ChapterSummaryEntity.SeedEntry();
        seed.setForeshadowId("F" + chapterNo + "-1");
        seed.setContent(newForeshadow);
        seed.setExcerpt(null);
        seed.setImportance(4);
        seed.setResolvable(true);
        seed.setPayoffHints(payoffHint == null ? null : List.of(payoffHint));
        return ChapterSummaryEntity.builder()
                .chapterNo(chapterNo)
                .foreshadowingNew(newForeshadow == null ? null : List.of(newForeshadow))
                .foreshadowSeeds(List.of(seed))
                .build();
    }

    @Test
    void legacyPayoffHintsNeverGenerateAutomaticSecrecyGuard() {
        ChapterSummaryEntity s = summary(3, "主角乙发现封存处出现异动", "封印之下是上古剑灵");

        ChapterMemoryService.SecrecyGuard guard = service.buildSecrecyGuard(List.of(s), new ChapterPlanItemEntity());

        assertTrue(guard.isEmpty(), "模型猜测的 payoffHints 不得再转化为自动禁泄清单");
        assertTrue(guard.keywords().isEmpty());
        assertNull(guard.promptBlock());
    }
}
