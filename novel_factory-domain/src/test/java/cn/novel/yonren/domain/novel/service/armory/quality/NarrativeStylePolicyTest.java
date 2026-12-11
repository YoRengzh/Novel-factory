package cn.novel.yonren.domain.novel.service.armory.quality;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NarrativeStylePolicyTest {
    @Test
    void findsCorrectionsWithDifferentPunctuationAndInterveningClause() {
        var observed = NarrativeStylePolicy.inspect("不是血，毕竟痂壳没裂，是汗。不是暗下去的。是灭的。"
                + "不是生气，也不是好奇，只是确认。“不是打量，是比对。”要不是下雨，船早到了。");
        assertEquals(3, observed.negativeTurns().size());
        assertTrue(observed.negativeTurns().contains("不是暗下去的。是灭的"));
    }

    @Test
    void excludesCommonLiteralUsesAndDialogue() {
        var observed = NarrativeStylePolicy.inspect("他画了幅画像。这里不像样子。柜角像一把锉刀。冷得像冰似的。"
                + "他只剩一息尚存。十来息过去，他又等了几息。「再等三息。」三样东西，一根线。他把这个方向记下了。他把这条线索记下了。");
        assertEquals(2, observed.similes().size());
        assertEquals(2, observed.breathTimings().size());
        assertEquals(3, observed.summaryCues().size());
    }

    @Test
    void flagsAClusterThatChapterAverageWouldHide() {
        String first = "水面像一块铜镜。";
        String second = "缆绳像墨线。";
        String third = "桨柄像秤杆。";
        String filler = "风从破帆边钻过去。".repeat(130);
        String dispersed = first + filler + second + filler + third;
        String clustered = first + second + third + filler + filler;
        assertTrue(NarrativeStylePolicy.inspect(dispersed).issues(2400).isEmpty());
        var issues = NarrativeStylePolicy.inspect(clustered).issues(2400);
        assertEquals(1, issues.size());
        assertTrue(issues.get(0).getDescription().contains("邻近"));
        assertTrue(NarrativeStylePolicy.regressionReason(dispersed, clustered).contains("明喻"));
    }

    @Test
    void comparisonKeepsExistingRepetitionAndIsolatedUsefulExpressions() {
        String before = "不是催促，是告别。不是打量，是比对。桌面像个棋盘。";
        assertNull(NarrativeStylePolicy.regressionReason(before, before + "木纹像潮水。"));
        assertNotNull(NarrativeStylePolicy.regressionReason(before, before + "不是许可，是试探。"));
        assertNull(NarrativeStylePolicy.regressionReason(before, before.replace("告别", "告辞")));
    }

    @Test
    void detectsAllNegativeTurnVariantsIncludingMultipleNegations() {
        var observed = NarrativeStylePolicy.inspect(
                "并非误入，而是早已布好的局。"
                        + "不再是朝着废墟深处，而是压向贫民棚区。"
                        + "问的不是伤，不是遭遇，是他这个人。");
        assertEquals(3, observed.negativeTurns().size());
    }

    @Test
    void keepsAdjacentTurnsSeparateAndDoesNotCrossUnrelatedClauses() {
        var observed = NarrativeStylePolicy.inspect("他要的不是钱，是船，怕的不是浪，是没路。"
                + "问的不是伤，不是遭遇，是他这个人。"
                + "他不是胆怯，是故意拖延。"
                + "这条路不是很宽，两旁挤着摊子，推车在巷口排成长龙，是以他改走河岸。"
                + "这人不是贩子，今天没出门，是家里有事。"
                + "这里不是休息的地方，是时候走了。"
                + "不是为了试探，是否还有后手他并不确定。"
                + "并非私怨，是非曲直自有人评。"
                + "门后不是库房，他绕开木箱，是墙角传来的响声又引他回头。");

        assertEquals(List.of("不是钱，是船", "不是浪，是没路", "不是伤，不是遭遇，是他这个人", "不是胆怯，是故意拖延"),
                observed.negativeTurns());
    }

    @Test
    void distinguishesResearchQuestionsFromNegativeCorrections() {
        String question = "他问的不是疼不疼，是为何不说。";
        String namedQuestion = "苏尘问的不是疼不疼，是为何不说。此刻林安关心的不是丢没丢，是谁拿的。";
        String alternatives = "她说的不是肯不肯，是愿不愿。他看的不是有没有，是多不多。";
        String research = "他们调查的不是货物丢没丢，是谁换过封条。";
        assertTrue(NarrativeStylePolicy.inspect(question + namedQuestion + research).negativeTurns().isEmpty());
        assertEquals(1, NarrativeStylePolicy.inspect(alternatives).negativeTurns().size(),
                "『肯不肯』属于研究对象问句；『有没有 / 多不多』仍是并列选项的否定转折");
        assertNull(NarrativeStylePolicy.regressionReason("", question + namedQuestion));

        assertEquals(1, NarrativeStylePolicy.inspect("他问的不是伤情，而是她为何隐瞒。").negativeTurns().size());
    }

    @Test
    void conditionalHypothesesDoNotCountAsNegativeTurns() {
        String hypotheses = "若并非账簿受潮，而是记录被抄错，查账就有了方向。"
                + "倘若并非来客迟到，而是时钟坏了，就得校准门房。"
                + "假如仔细核对后并非她发错地址，而是信差走反了，信还追得回来。"
                + "如果不是药剂失效，也不是容器漏气，而是标签印错，就该查验柜台。"
                + "万一那不是雾鼠，是高阶雾兽，就得先撤出巷口。"
                + "除非他不是自己人，是内层派来的，否则不会问起药印。"
                + "若不再是船工值班，而是长工守夜，就得重排分工。";
        assertTrue(NarrativeStylePolicy.inspect(hypotheses).negativeTurns().isEmpty());

        String independent = "并非借款，而是欠款。不是铜，是铁。不是风，是哨。不是旧账，是新规。不再是内院，而是东侧角门。";
        var mixed = NarrativeStylePolicy.inspect(hypotheses + independent);
        assertEquals(5, mixed.negativeTurns().size());
        assertTrue(mixed.issues(2000).stream().anyMatch(issue -> "BLOCKING".equals(issue.getSeverity())));
    }

    @Test
    void distinguishesCountingBreathsFromMeasuringElapsedTime() {
        String practice = "师父叫他盘膝数息。他依言闭目数息，借此调匀呼吸。"
                + "来人候在帘外，任他数息以止杂念。师父数息养神，听清了自己的呼吸。"
                + "徒弟静坐数息后才睁眼。师兄也学过数息，只是平时不爱练。";
        var observed = NarrativeStylePolicy.inspect(practice);
        assertTrue(observed.breathTimings().isEmpty());
        assertTrue(observed.issues(2000).isEmpty());

        String timing = "数息后他轻推木门。等了数息，停了半息，过了三息，又撑了两息。";
        var timed = NarrativeStylePolicy.inspect(practice + timing);
        assertEquals(5, timed.breathTimings().size());
        assertEquals("BLOCKING", timed.issues(2000).get(0).getSeverity());
    }

    @Test
    void excludesRemainingBreathsWhileKeepingExplicitTimeLimits() {
        String breathing = "他只剩最后一息。老仆仅存一息。伤者尚余一息。那人吊着一息。病人咽下最后一息后倒在床边。";
        assertTrue(NarrativeStylePolicy.inspect(breathing).breathTimings().isEmpty());

        String timing = "法阵只剩最后一息就要熄灭。最后一息内，守卫关上了门。离阵塌还剩三息时间，只剩两息工夫。";
        var observations = NarrativeStylePolicy.inspect(breathing + timing);
        assertEquals(List.of(
                "法阵只剩最后一息就要熄灭。",
                "最后一息内，守卫关上了门。",
                "离阵塌还剩三息时间，只剩两息工夫。",
                "离阵塌还剩三息时间，只剩两息工夫。"), observations.breathTimings());
    }

    @Test
    void promotesSevereNegativeTurnAndBreathTimingOverloadToBlocking() {
        String fourNeg = "不是铁，是铜。不是风，是哨。不是旧账，是新规。不是逃，是避。";
        var fourNegIssues = NarrativeStylePolicy.inspect(fourNeg).issues(2000);
        assertEquals(1, fourNegIssues.size());
        assertEquals("MINOR", fourNegIssues.get(0).getSeverity());

        String fiveNeg = fourNeg + "不是巧合，是圈套。";
        var fiveNegIssues = NarrativeStylePolicy.inspect(fiveNeg).issues(2000);
        assertEquals(1, fiveNegIssues.size());
        assertEquals("BLOCKING", fiveNegIssues.get(0).getSeverity());
        assertTrue(fiveNegIssues.get(0).getDescription().contains("否定转折"));

        String fourBreath = "等了一息，停了两息，过了三息，又熬了半息。";
        var fourBreathIssues = NarrativeStylePolicy.inspect(fourBreath).issues(2000);
        assertEquals(1, fourBreathIssues.size());
        assertEquals("MINOR", fourBreathIssues.get(0).getSeverity());

        String fiveBreath = fourBreath + "再数五息。";
        var fiveBreathIssues = NarrativeStylePolicy.inspect(fiveBreath).issues(2000);
        assertEquals(1, fiveBreathIssues.size());
        assertEquals("BLOCKING", fiveBreathIssues.get(0).getSeverity());
        assertTrue(fiveBreathIssues.get(0).getDescription().contains("按息计时"));
    }

    @Test
    void detectsNoImmediateTurnAndExpandedSummaryCues() {
        String text = "他没有立刻回答，而是先看了一眼门闩。"
                + "她并未急着收剑，而是顺手拨开灯芯。"
                + "如果他没有立刻反驳，而是先退半步，局面反而稳住。"
                + "“她没有立刻起身，而是继续翻书。”"
                + "这意味着事情还有余地。真正的问题在于旧账谁来签字。";
        var observed = NarrativeStylePolicy.inspect(text);
        assertEquals(List.of("没有立刻回答，而是先看了一眼门闩", "并未急着收剑，而是顺手拨开灯芯"),
                observed.negativeTurns());
        assertEquals(List.of("这意味着事情还有余地。", "真正的问题在于旧账谁来签字。"),
                observed.summaryCues());
    }

    @Test
    void inspectsStructureForLeadsShortSentencesAndNarrativeFragments() {
        String prose = """
                ## 场景一

                他推门进来。
                他把剑放下。
                他看了一眼灯。
                “你先坐。”
                他没有多说，只把药瓶推到桌角，顺便把窗口留出一道透气的细缝。
                风停了一瞬。
                风停了一瞬。
                风停了一瞬。
                夜色沉了下来。
                门闩轻轻响了。
                灯影晃动几下。
                """;
        var structure = NarrativeStylePolicy.inspectStructure(prose);
        assertEquals(11, structure.paragraphCount());
        assertEquals(10, structure.narrativeParagraphCount());
        assertTrue(structure.hasFragmentedNarration());
        assertTrue(structure.hasEditorialSignals());
        assertTrue(structure.longestShort15NarrativeRun() >= 3);
        assertTrue(structure.repeatedShortSentences().stream()
                .anyMatch(item -> "风停了一瞬。".equals(item.text()) && item.count() == 3));
        assertTrue(structure.repeatedParagraphLeads().stream()
                .anyMatch(item -> "风停了一".equals(item.text()) && item.count() == 3));

        // 确认结构节奏观测绝不污染 Observations.issues 阻断或 MINOR 计数
        assertTrue(NarrativeStylePolicy.inspect(prose).issues(2000).isEmpty());
    }

    @Test
    void detectsActionLeadDialogueStreakAndInlineAsideDashesForNextChapterHint() {
        String prose = """
                他挑眉看去：“怎么？”
                她低头拨弄茶杯：“账不对。”
                周贵手一顿：“哪笔？”
                他递过账本——那是上周才盘完的流水——手指点着末行。
                柜房里一静——没人敢在月初对这行数字提出异议——只有算盘珠响。
                账房先生抿嘴——这是他打算赖账时的惯动作——慢吞吞翻页。
                窗外风吹竹帘——这是西院巡夜要经过的信号——两人都没抬眼。
                """;
        assertEquals(3, NarrativeStylePolicy.countActionLeadDialogueStreak(prose));
        assertEquals(4, NarrativeStylePolicy.countInlineAsideDashes(prose));
        String hint = NarrativeStylePolicy.recentExpressionWarning(prose, "");
        assertTrue(hint.contains("以动作引导短句起手"));
        assertTrue(hint.contains("减少双破折号插入的旁白说明"));
        assertEquals("", NarrativeStylePolicy.recentExpressionWarning("“直接开说。”他放下碗。", ""),
                "未触发机械阈值时不得下发对白写法提示");
    }
}
