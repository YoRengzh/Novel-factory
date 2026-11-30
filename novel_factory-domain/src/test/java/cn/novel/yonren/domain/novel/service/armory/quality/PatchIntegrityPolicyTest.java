package cn.novel.yonren.domain.novel.service.armory.quality;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 补丁语义完整性判据测试：补丁只许改写表达，**不许丢骨架**。
 *
 * 背景：两条补丁路径（修订链路、段落密度挤水）的 replacement 都是模型自由生成的，
 * 而段落密度那条此前只查"机械文风违规不增加"——一次套用就能把只出现一次的实体或数字删掉，
 * 且不会在任何指标上现形。
 */
class PatchIntegrityPolicyTest {

    @Test
    @DisplayName("关键事件：原稿覆盖、补丁后不覆盖 → 计损失")
    void lostEvents_countsOnlyEventsCoveredBeforeButNotAfter() {
        String event = "角色己的名字出现在补充名单上";
        String original = "马老师把那张补充名单压在笔记本底下，角色己的名字在第二个。";
        String patched = "马老师把笔记本合上，屋里很静。";

        assertEquals(List.of(event), PatchIntegrityPolicy.lostEvents(original, patched, List.of(event)));
    }

    @Test
    @DisplayName("关键事件：补丁删掉原稿整条命中的短事件 → 零损失闸门拒绝")
    void check_rejectsLossOfExactShortEvent() {
        String event = "他把门关了";
        PatchIntegrityPolicy.Verdict verdict = PatchIntegrityPolicy.check(
                "风停了。他把门关了。", "风停了。", List.of(event), List.of(), 0, 0);

        assertFalse(verdict.acceptable());
        assertEquals(List.of(event), verdict.lostEvents());
    }

    @Test
    @DisplayName("关键事件：两处低信息重合保留，但补丁删掉了真正命中的短片段 → 计损失")
    void lostEvents_countsLossOfMeaningfulOverlapDespiteTwoLongerNoiseMatches() {
        String event = "他和她一起查获密信就把它藏好";
        String patched = "他和她一起来到驿站。伙计找到匣子就把它藏好了。";
        String original = patched + "掌柜当场查获密信，随手塞进柜里。";

        assertEquals(List.of(event), PatchIntegrityPolicy.lostEvents(original, patched, List.of(event)));
    }

    /**
     * 夹具须避开偶然重合：例如原稿和补丁稿若都含“角色乙把”，这 4 个字中有 3 个实义字，仍算覆盖。
     */
    @Test
    @DisplayName("关键事件：原稿本就没覆盖 → 不算损失（修订无从恢复从未存在的内容）")
    void lostEvents_ignoresEventsNeverCovered() {
        String event = "角色庚在校门口宣布报考一班";

        assertTrue(PatchIntegrityPolicy.lostEvents("完全不相干的正文", "另一段不相干的正文", List.of(event)).isEmpty());
    }

    @Test
    @DisplayName("关键锚：原本只出现一次的实体整段消失才算损失；仍有一处保留则放行")
    void lostAnchors_requiresTotalDisappearance() {
        List<String> anchors = List.of("角色己");

        assertEquals(List.of("角色己"),
                PatchIntegrityPolicy.lostAnchors("角色己站在窗边，手插在校服兜里", "角色丙站在窗边，手插在校服兜里", anchors),
                "全章再无该名 → 真损失");
        assertTrue(PatchIntegrityPolicy.lostAnchors(
                        "角色己站在窗边。后来角色己没说话", "角色己站在窗边", anchors).isEmpty(),
                "还剩一处提及 → 不是损失（刻意不比出现次数：挤水的正当目的就是删段落）");
    }

    @Test
    @DisplayName("数字锚：只认两位以上数字串，且只提取不判断")
    void numberAnchors_extractsOnlyMultiDigitRuns() {
        List<String> anchors = PatchIntegrityPolicy.numberAnchors("第三考场17号座，1987年的单子，票面八十分，1 张。");

        assertTrue(anchors.contains("17"), anchors.toString());
        assertTrue(anchors.contains("1987"), anchors.toString());
        assertFalse(anchors.contains("1"), "单字符数字噪声大，不作锚：" + anchors);
    }

    @Test
    @DisplayName("综合校验：事件额度再宽也吞不掉锚损失——两个额度必须分开计")
    void check_keepsEventAndAnchorBudgetsSeparate() {
        String original = "角色丙在17号座交卷，角色己在16号座交卷。";
        String patched = "角色丙交了卷。";
        List<String> anchors = List.of("角色己", "17", "16");

        // 事件额度放到 5 条（远超需要），锚额度 0：仍必须拒绝——否则等于把事件额度当万能额度用
        PatchIntegrityPolicy.Verdict byEventBudget = PatchIntegrityPolicy.check(
                original, patched, List.of(), anchors, 5, 0);
        assertFalse(byEventBudget.acceptable(), "事件额度不得吞掉锚损失");
        assertEquals(3, byEventBudget.lostAnchors().size(), byEventBudget.toString());

        assertTrue(PatchIntegrityPolicy.check(original, patched, List.of(), anchors, 5, 3).acceptable(),
                "锚额度给足时才接受");
        assertTrue(PatchIntegrityPolicy.check(original, patched, List.of(), anchors, 5, 3)
                .reason().isEmpty(), "通过时不应给出拒绝理由");
    }

    @Test
    @DisplayName("残段锁：删句后留下逗号收尾或缺句末标点时拦截，整句删除或冒号引对白放行")
    void introducesDanglingParagraph_detectsBrokenSplitAndAllowsWholeSentenceOrDialogueIntro() {
        assertFalse(PatchIntegrityPolicy.introducesDanglingParagraph("She stopped!", "She stopped."));
        assertTrue(PatchIntegrityPolicy.introducesDanglingParagraph("She stopped.", "She stopped,"));
        assertTrue(PatchIntegrityPolicy.introducesDanglingParagraph(
                "他看不太清表情，但声音发尖。\n\n下一段。",
                "他看不太清表情，\n\n下一段。"), "删后留逗号收尾必须判定为引入残段");

        assertTrue(PatchIntegrityPolicy.introducesDanglingParagraph(
                "他点头算作应下。\n\n下一段。",
                "他点头算作应下\n\n下一段。"), "删掉句末句号必须判定为引入残段");

        assertFalse(PatchIntegrityPolicy.introducesDanglingParagraph(
                "第一句。第二句。\n\n下一段。",
                "第一句。\n\n下一段。"), "连同句末标点一起删整句应放行");

        assertFalse(PatchIntegrityPolicy.introducesDanglingParagraph(
                "周管事放下茶碗，冷笑了一声。\n\n“滚回去干活。”",
                "周管事放下茶碗：\n\n“滚回去干活。”"), "以冒号收尾并转下一段对白不算残段");
    }
}
