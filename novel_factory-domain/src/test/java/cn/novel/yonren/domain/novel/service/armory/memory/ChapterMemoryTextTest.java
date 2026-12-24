package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 可核验文本测试。
 *
 * 阶段退出条件可能要求动作细节被明确描写，而 {@code summary} 只记录剧情主干。
 * 无来源绑定的旧细节不具备独立核验资格，带归属的原文线索仍可用于定位。
 */
class ChapterMemoryTextTest {

    @Test
    void includesAdmittedStatesAndExcludesUnboundDetails() {
        ChapterSummaryEntity summary = ChapterSummaryEntity.builder()
                .chapterNo(3).title("第三章").summary("角色壬在会上指出方案的可维护性风险。")
                .characterStates(List.of(FactAuthorityFixtures.observedState("角色壬", "拒绝拆组", "角色壬拒绝拆组")))
                .verifiableDetails(List.of("指尖在桌面上无意识地轻叩了两下"))
                .build();

        String text = ChapterMemoryText.of(summary);

        assertTrue(text.contains("角色壬在会上指出方案的可维护性风险"));
        assertTrue(text.contains("角色壬：拒绝拆组"));
        assertFalse(text.contains("【可核验细节】"));
        assertFalse(text.contains("指尖在桌面上无意识地轻叩了两下"),
                "无来源绑定的旧细节不能充当核验证据");
    }

    @Test
    void preservesLocatedRumorAsAttributedClue() {
        String context = "刘婶低声说：‘那箱东西值三十两。’";
        var candidate = new cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.EvidenceSupport(
                1, cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.Attribution.DIRECT_STATEMENT,
                "刘婶", context, null, null, null, null, null);
        String evidence = "那箱东西值三十两";
        var support = FactAuthority.bindState(candidate, evidence, context);
        var state = new ChapterSummaryEntity.StateEntry("木箱", "价值三十两", evidence, null, null, support);
        var summary = ChapterSummaryEntity.builder().chapterNo(1).summary("刘婶谈到木箱。").pendingFacts(List.of(state)).build();

        String text = ChapterMemoryText.of(summary);
        assertTrue(text.contains("说法（刘婶）原文：" + context));
        assertFalse(ChapterMemoryText.withoutClues(text).contains("三十两"));
    }
    @Test
    void handlesNullAndMissingDetailsGracefully() {
        assertEquals("", ChapterMemoryText.of(null));
        assertFalse(ChapterMemoryText.of(ChapterSummaryEntity.builder().chapterNo(1).build())
                .contains("【可核验细节】"), "没有细节时不输出空标题");
    }

    @Test
    void blankDetailsAreSkipped() {
        ChapterSummaryEntity summary = ChapterSummaryEntity.builder()
                .chapterNo(1).summary("正文")
                .verifiableDetails(Arrays.asList("  ", null, "有效细节"))
                .build();

        String text = ChapterMemoryText.of(summary);

        assertFalse(text.contains("有效细节"));
        assertFalse(text.contains("【可核验细节】"), "未绑定的细节不具备核验资格");
    }
}
