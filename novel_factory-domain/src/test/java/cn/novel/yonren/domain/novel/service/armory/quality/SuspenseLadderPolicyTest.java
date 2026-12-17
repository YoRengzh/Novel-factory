package cn.novel.yonren.domain.novel.service.armory.quality;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 悬念档位推进规则测试。
 *
 * 反例直接用真实病症：某批 6 章每章都是"发现线索 → 自我否定 → 回到原点"，
 * 档位始终趴在"一方起疑"上，而规划层还把它写成了要"确立"的叙事范式。
 * 档位表内容换成任何题材都不影响规则——这里用的是通用五档。
 */
class SuspenseLadderPolicyTest {

    private static final List<String> LADDER = List.of(
            "双方都还不知道对方身份",
            "一方起疑并留下物证",
            "双方各持证据但都未摊牌",
            "一方主动试探对方反应",
            "身份被公开摊牌");

    private static SuspenseLadderPolicy.Beat beat(int no, String raw, boolean transition) {
        return new SuspenseLadderPolicy.Beat(no, raw, transition);
    }

    @Test
    @DisplayName("逐级推进：无违规")
    void advancingLadderPasses() {
        List<SuspenseLadderPolicy.Beat> beats = List.of(
                beat(1, LADDER.get(0), false),
                beat(2, LADDER.get(1), false),
                beat(3, LADDER.get(2), false),
                beat(4, LADDER.get(3), false),
                beat(5, LADDER.get(4), false));

        assertTrue(SuspenseLadderPolicy.violations(beats, LADDER).isEmpty());
    }

    @Test
    @DisplayName("整批卡在同一档（真实病症复现）：判违规，且定位到首次达限的章")
    void stuckOnSameRungIsFlagged() {
        List<SuspenseLadderPolicy.Beat> beats = List.of(
                beat(1, LADDER.get(1), false),
                beat(2, LADDER.get(1), false),
                beat(3, LADDER.get(1), false),
                beat(4, LADDER.get(1), false),
                beat(5, LADDER.get(1), false),
                beat(6, LADDER.get(1), false));

        List<String> issues = SuspenseLadderPolicy.violations(beats, LADDER);

        assertEquals(1, issues.size(), "同一停留段只报一次，避免稀释回注信息");
        assertTrue(issues.get(0).contains("主线原地"));
        assertTrue(issues.get(0).contains("第 3 章"), "定位到首次达限的那一章");
    }

    @Test
    @DisplayName("档位倒退（自我否定圆回）：判违规并点明这不是推进")
    void regressIsFlagged() {
        List<SuspenseLadderPolicy.Beat> beats = List.of(
                beat(1, LADDER.get(0), false),
                beat(2, LADDER.get(1), false),
                beat(3, LADDER.get(0), false));

        List<String> issues = SuspenseLadderPolicy.violations(beats, LADDER);

        assertEquals(1, issues.size());
        assertTrue(issues.get(0).contains("档位倒退"));
        assertTrue(issues.get(0).contains("不是推进"));
    }

    @Test
    @DisplayName("停留段以过渡章收尾：不算违规（过渡章本就是蓄势）")
    void transitionTailRunIsExempt() {
        List<SuspenseLadderPolicy.Beat> beats = List.of(
                beat(1, LADDER.get(0), false),
                beat(2, LADDER.get(0), false),
                beat(3, LADDER.get(0), true));

        assertTrue(SuspenseLadderPolicy.violations(beats, LADDER).isEmpty());
    }

    @Test
    @DisplayName("过渡章也计入停留链：不能用 transition 洗掉停滞")
    void transitionCountsTowardRun() {
        List<SuspenseLadderPolicy.Beat> beats = List.of(
                beat(1, LADDER.get(0), false),
                beat(2, LADDER.get(0), true),
                beat(3, LADDER.get(0), false));

        List<String> issues = SuspenseLadderPolicy.violations(beats, LADDER);

        assertEquals(1, issues.size(), "中间夹一个过渡章不改变'三章没动'这个事实");
        assertTrue(issues.get(0).contains("主线原地"));
    }

    @Test
    @DisplayName("段末连续两章过渡不再豁免：那是停摆不是蓄势（第 14/15/16 章实测病症）")
    void consecutiveTransitionTailIsFlagged() {
        // 普通章后连续两章过渡且保持同档，不能借段尾过渡豁免掩盖停滞。
        // 旧规则因"以过渡章收尾"整段豁免，正是"三章讲同一件事"绕过校验的通道。
        // 豁免本意是单章过渡替下一章蓄势；连续两章过渡已经不是蓄势。
        List<SuspenseLadderPolicy.Beat> beats = List.of(
                beat(1, LADDER.get(0), false),
                beat(2, LADDER.get(0), true),
                beat(3, LADDER.get(0), true));

        List<String> issues = SuspenseLadderPolicy.violations(beats, LADDER);

        assertEquals(1, issues.size(), "连续两章过渡收尾的三连同档必须报出来");
        assertTrue(issues.get(0).contains("主线原地"));
        assertTrue(issues.get(0).contains("不是单章蓄势"),
                "违规描述要说明豁免为何不成立，否则规划模型不知道该改什么：" + issues.get(0));
    }

    @Test
    @DisplayName("maxHold 与 violations 同口径：连续过渡收尾的停留段照样计入")
    void maxHoldCountsConsecutiveTransitionTail() {
        List<SuspenseLadderPolicy.Beat> beats = List.of(
                beat(14, LADDER.get(2), false),
                beat(15, LADDER.get(2), true),
                beat(16, LADDER.get(2), true));

        SuspenseLadderPolicy.HoldRun hold = SuspenseLadderPolicy.maxHold(beats, LADDER);

        assertEquals(3, hold.length(), "旧实现只统计非过渡章收尾的段，这里会误报为 1");
        assertEquals(14, hold.startChapterNo());
        assertEquals(16, hold.endChapterNo());
        assertTrue(hold.violated());
    }

    @Test
    @DisplayName("档位表缺失或不足两档：跳过校验，不凭空判定")
    void unusableLadderSkips() {
        List<SuspenseLadderPolicy.Beat> beats = List.of(
                beat(1, "随手写的一句", false),
                beat(2, "随手写的一句", false),
                beat(3, "随手写的一句", false));

        assertTrue(SuspenseLadderPolicy.violations(beats, null).isEmpty());
        assertTrue(SuspenseLadderPolicy.violations(beats, List.of("唯一档位")).isEmpty());
        assertTrue(SuspenseLadderPolicy.violations(List.of(), LADDER).isEmpty());

        assertFalse(SuspenseLadderPolicy.usable(null));
        assertFalse(SuspenseLadderPolicy.usable(List.of("一档")));
        assertTrue(SuspenseLadderPolicy.usable(LADDER));
    }

    @Test
    @DisplayName("序号前缀与纯章号尾注属于格式噪声")
    void toleratesModelFormatting() {
        List<SuspenseLadderPolicy.Beat> beats = List.of(
                beat(1, "1. " + LADDER.get(0), false),
                beat(2, LADDER.get(1) + "（第2章）", false));

        assertTrue(SuspenseLadderPolicy.violations(beats, LADDER).isEmpty());
    }

    @Test
    void longerExactRungWinsOverEarlierPrefixAndRemainsDistinctForProgressChecks() {
        List<String> ladder = List.of("一方起疑", "一方起疑并留下物证", "公开摊牌");
        String later = ladder.get(1);
        assertEquals(1, SuspenseLadderPolicy.resolveIndex(later, ladder));
        assertEquals(later, SuspenseLadderPolicy.canonicalBeat(later, ladder));
        assertEquals(1, SuspenseLadderPolicy.resolveIndex("“一方 起疑并留下物证。”", ladder));
        assertNull(SuspenseLadderPolicy.canonicalBeat("一方起疑并留下", ladder));
        assertNull(SuspenseLadderPolicy.canonicalBeat("起疑并留下物证", ladder));
        assertNull(SuspenseLadderPolicy.canonicalBeat("一方起疑并留住物证", ladder));

        var beats = List.of(beat(1, later, false), beat(2, ladder.get(0), false));
        var issues = SuspenseLadderPolicy.violations(beats, ladder);
        assertEquals(1, issues.size());
        assertTrue(issues.get(0).contains("档位倒退"));
        assertEquals(1, SuspenseLadderPolicy.maxHold(beats, ladder).length());
        assertTrue(SuspenseLadderPolicy.duplicateBeatViolations(beats).isEmpty());
    }

    @Test
    void canonicalBeatReturnsOriginalRungForFormattingOnlyVariants() {
        String rung = "档位2：主角核对「账页 A」，认出旧印。";
        List<String> ladder = List.of("主角收到来信", rung);
        String formatted = "　（２） “主角核对 ＂账页　Ａ＂。\n认出旧印”［第１１—１５章］！";
        assertEquals(rung, SuspenseLadderPolicy.canonicalBeat(formatted, ladder));
        assertEquals(rung, SuspenseLadderPolicy.canonicalBeat("第 二 档：主角核对账页A认出旧印（第十一章至第十五章）", ladder));
        assertNull(SuspenseLadderPolicy.canonicalBeat("主角核对账页A（第11章）认出旧印", ladder));
    }

    @Test
    void uniqueLiteralMatchWinsOverFormatCollisionButNeitherKindOfTieIsGuessed() {
        List<String> ladder = List.of("证物入账", "证物入账！");
        assertEquals(1, SuspenseLadderPolicy.resolveIndex("证物入账！", ladder));
        assertEquals("证物入账！", SuspenseLadderPolicy.canonicalBeat("证物入账！", ladder));
        assertNull(SuspenseLadderPolicy.canonicalBeat("“证物 入账”", ladder));
        assertEquals(-1, SuspenseLadderPolicy.resolveIndex("证物入账", List.of("证物入账", "证物入账")));
        assertNull(SuspenseLadderPolicy.canonicalBeat("\n　", ladder));
        assertNull(SuspenseLadderPolicy.canonicalBeat("证物入账", null));
    }

    @Test
    void preservesLeadingStoryNumbersAndNumericSeparators() {
        List<String> ladder = List.of("1999年案卷入库", "2000年案卷入库", "案卷入库", "1.5万元入账");
        assertEquals(ladder.get(0), SuspenseLadderPolicy.canonicalBeat("２． １９９９ 年案卷入库", ladder));
        assertEquals(ladder.get(0), SuspenseLadderPolicy.canonicalBeat("２、１９９９年案卷入库", ladder));
        assertEquals(ladder.get(1), SuspenseLadderPolicy.canonicalBeat("２０００年，案卷入库", ladder));
        assertNull(SuspenseLadderPolicy.canonicalBeat("1999. 案卷入库", ladder));
        assertNull(SuspenseLadderPolicy.canonicalBeat("15万元入账", ladder));
        assertTrue(SuspenseLadderPolicy.duplicateBeatViolations(List.of(
                beat(1, "1999. 案卷入库", false), beat(2, "2000. 案卷入库", false))).isEmpty());
    }

    @Test
    @DisplayName("填了档位表外的内容：报'未声明/非原文'，供回注重规划")
    void unknownBeatIsReported() {
        List<String> issues = SuspenseLadderPolicy.violations(
                List.of(beat(1, "完全不在档位表里的一句话", false)), LADDER);

        assertEquals(1, issues.size());
        assertTrue(issues.get(0).contains("suspenseBeat"));
        assertTrue(issues.get(0).contains("第 1 章"));
    }

    @Test
    @DisplayName("maxHold：返回最长停留段（含起止章号）")
    void maxHoldReportsLongestRun() {
        List<SuspenseLadderPolicy.Beat> beats = List.of(
                beat(1, LADDER.get(0), false),
                beat(2, LADDER.get(0), false),
                beat(3, LADDER.get(0), false),
                beat(4, LADDER.get(1), false),
                beat(5, LADDER.get(1), false));

        SuspenseLadderPolicy.HoldRun run = SuspenseLadderPolicy.maxHold(beats, LADDER);

        assertEquals(3, run.length());
        assertEquals(1, run.startChapterNo());
        assertEquals(3, run.endChapterNo());
        assertTrue(run.violated());
    }

    @Test
    @DisplayName("maxHold：无数据返回 0 且不算违规")
    void maxHoldWithoutData() {
        SuspenseLadderPolicy.HoldRun empty = SuspenseLadderPolicy.maxHold(List.of(), LADDER);

        assertEquals(0, empty.length());
        assertFalse(empty.violated());
        assertFalse(SuspenseLadderPolicy.maxHold(
                List.of(beat(1, LADDER.get(0), false)), LADDER).violated());
    }

    @Test
    @DisplayName("三章同粗档有已核验细推进：不判停滞或粗档重复，maxHold 仍保留观测")
    void verifiedFineProgressAllowsSameRungWithoutHidingHoldObservation() {
        List<SuspenseLadderPolicy.Beat> beats = List.of(
                new SuspenseLadderPolicy.Beat(1, LADDER.get(1), false, true),
                new SuspenseLadderPolicy.Beat(2, LADDER.get(1), false, true),
                new SuspenseLadderPolicy.Beat(3, LADDER.get(1), false, true));

        assertTrue(SuspenseLadderPolicy.violations(beats, LADDER).isEmpty());
        assertTrue(SuspenseLadderPolicy.duplicateBeatViolations(beats).isEmpty());
        assertEquals(3, SuspenseLadderPolicy.maxHold(beats, LADDER).length());
    }

    @Test
    void verifiedProgressNeverExemptsMissingRungOrRegression() {
        List<SuspenseLadderPolicy.Beat> beats = List.of(
                new SuspenseLadderPolicy.Beat(1, LADDER.get(1), false, true),
                new SuspenseLadderPolicy.Beat(2, null, false, true),
                new SuspenseLadderPolicy.Beat(3, LADDER.get(0), false, true));

        List<String> issues = SuspenseLadderPolicy.violations(beats, LADDER);

        assertEquals(2, issues.size());
        assertTrue(issues.stream().anyMatch(issue -> issue.contains("未声明 suspenseBeat")));
        assertTrue(issues.stream().anyMatch(issue -> issue.contains("档位倒退")));
    }

    @Test
    void laterUnverifiedChapterRestoresHoldAndDuplicateGates() {
        List<SuspenseLadderPolicy.Beat> beats = List.of(
                new SuspenseLadderPolicy.Beat(1, LADDER.get(1), false, true),
                new SuspenseLadderPolicy.Beat(2, LADDER.get(1), false, true),
                new SuspenseLadderPolicy.Beat(3, LADDER.get(1), false, true),
                beat(4, LADDER.get(1), false),
                beat(5, LADDER.get(1), false));

        List<String> holds = SuspenseLadderPolicy.violations(beats, LADDER);
        List<String> duplicates = SuspenseLadderPolicy.duplicateBeatViolations(beats);

        assertEquals(1, holds.size());
        assertTrue(holds.get(0).contains("第 4 章"));
        assertEquals(1, duplicates.size(), "前两章已豁免不能吞掉后续缺证据的重复告警");
        assertTrue(duplicates.get(0).contains("–4 章"));
    }

    @Test
    void appendedSubstantiveBeatTextIsNeitherAValidRungNorFineProgress() {
        List<SuspenseLadderPolicy.Beat> beats = List.of(
                beat(1, LADDER.get(1) + "（本章补充一句甲）", false),
                beat(2, LADDER.get(1) + "（本章补充一句乙）", false),
                beat(3, LADDER.get(1) + "（本章补充一句丙）", false));

        List<String> issues = SuspenseLadderPolicy.violations(beats, LADDER);
        assertEquals(3, issues.size());
        assertTrue(issues.stream().allMatch(issue -> issue.contains("不是档位表原文")));
    }

    // ==================== 相邻章档位描述去重 ====================

    /**
     * 回归：第 11–15 章真实病症——五章 suspenseBeat 逐字相同，连"（第11-15章）"的括注都一样。
     * 旧判据只比档位下标，报一次后便因去重而沉默；这里要求它被明确点名。
     */
    @Test
    @DisplayName("duplicateBeat：五章逐字相同必须报违规")
    void duplicateBeat_realCase() {
        String same = "档位2：角色丙以「早慧幼儿」身份首次展示识字能力（第11-15章）";
        List<SuspenseLadderPolicy.Beat> beats = List.of(
                beat(11, same, false), beat(12, same, false), beat(13, same, false),
                beat(14, same, false), beat(15, same, false));

        List<String> issues = SuspenseLadderPolicy.duplicateBeatViolations(beats);

        // 同一重复段只报一次（回注信息要可读）
        assertEquals(1, issues.size(), "重复段应只报一次，实际：" + issues);
        assertTrue(issues.get(0).contains("逐字相同"), "违规描述须点明「逐字相同」：" + issues.get(0));
    }

    /** 定档与相邻去重使用同一格式口径，不能通过改标点、序号或章号尾注绕过。 */
    @Test
    void duplicateBeatAndHoldChecksShareFormattingEquality() {
        List<SuspenseLadderPolicy.Beat> beats = List.of(
                beat(11, "1. 一方起疑并留下物证（第11-15章）", false),
                beat(12, "档位２：『一方起疑\n并留下物证！』", false),
                beat(13, LADDER.get(1) + "【第十三章】", false));

        assertEquals(1, SuspenseLadderPolicy.duplicateBeatViolations(beats).size());
        var issues = SuspenseLadderPolicy.violations(beats, LADDER);
        assertEquals(1, issues.size());
        assertTrue(issues.get(0).contains("主线原地"));
    }

    @Test
    void duplicateBeatKeepsSubstantiveNotesEvenIfTheyEndInChapterCharacter() {
        List<SuspenseLadderPolicy.Beat> beats = List.of(
                beat(11, LADDER.get(1) + "（记号指向末章）", false),
                beat(12, LADDER.get(1) + "（存证补录于序章）", false));

        assertTrue(SuspenseLadderPolicy.duplicateBeatViolations(beats).isEmpty());
    }

    /** 空数组/单章/全空描述不得抛异常 */
    @Test
    @DisplayName("duplicateBeat：边界输入不抛异常")
    void duplicateBeat_boundarySafe() {
        assertTrue(SuspenseLadderPolicy.duplicateBeatViolations(List.of()).isEmpty());
        assertTrue(SuspenseLadderPolicy.duplicateBeatViolations(
                List.of(beat(1, LADDER.get(0), false))).isEmpty());
        assertTrue(SuspenseLadderPolicy.duplicateBeatViolations(
                List.of(beat(1, "", false), beat(2, "  ", false))).isEmpty(),
                "空白描述由既有规则报「未声明」，不在此处重复报");
    }
}
