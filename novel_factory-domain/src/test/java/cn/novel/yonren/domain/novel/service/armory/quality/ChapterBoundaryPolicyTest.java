package cn.novel.yonren.domain.novel.service.armory.quality;

import cn.novel.yonren.domain.novel.model.entity.ChapterIssueEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StyleStatEntity;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ContinuityMode;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.OpeningMove;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChapterBoundaryPolicyTest {

    @Test
    void checkOpeningContinuity_blocksImmediateChapterThatRestartsNextMorning() {
        ChapterSummaryEntity prev = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .characterStates(List.of(new ChapterSummaryEntity.StateEntry("陆远山", "把传单抓在手里", "陆远山捏着传单")))
                .storyClock(StoryClock.builder().elapsedDays(0).dayPhase(StoryClock.DayPhase.MORNING).climateOrSeason("冬末严寒").build())
                .build();
        ChapterPlanItemEntity plan = ChapterPlanItemEntity.builder()
                .chapterNo(2)
                .characters(List.of("陆瑾瑜", "陆远山"))
                .continuity(ChapterContinuity.builder()
                        .mode(ContinuityMode.IMMEDIATE)
                        .deltaDays(0)
                        .climateOrSeason("冬末严寒")
                        .carryoverAnchor("陆远山捏着集资传单的决定")
                        .openingMove(OpeningMove.DIALOGUE_FIRST)
                        .build())
                .build();

        String badOpening = "晨光透过糊着报纸的窗棂，照在斑驳的水磨石地面上。煤球炉里的火刚通开，烟囱冒出青烟。\n\n"
                + "沈清欢在院子里跳绳，太阳暖洋洋地晒着。";

        List<ChapterIssueEntity> issues = ChapterBoundaryPolicy.checkOpeningContinuity(plan, badOpening, List.of(prev));
        assertTrue(issues.stream().anyMatch(i -> "BLOCKING".equals(i.getSeverity()) && i.getDescription().contains("无缝紧接")));
        assertTrue(issues.stream().anyMatch(i -> "BLOCKING".equals(i.getSeverity()) && i.getDescription().contains("前三段未承接")));

        String goodOpening = "“爸，这单子你到底签不签？”陆瑾瑜盯着陆远山捏在手里的集资传单，小声问了一句。\n\n"
                + "陆远山把传单折了两折塞回口袋：“不去，先去厂里问老赵。”";
        List<ChapterIssueEntity> clean = ChapterBoundaryPolicy.checkOpeningContinuity(plan, goodOpening, List.of(prev));
        assertTrue(clean.isEmpty());
    }

    @Test
    void checkOpeningContinuity_blocksWinterToSummerSeasonDrift() {
        ChapterSummaryEntity prev = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .storyClock(StoryClock.builder().elapsedDays(0).dayPhase(StoryClock.DayPhase.MORNING).climateOrSeason("冬末严寒").build())
                .build();
        ChapterPlanItemEntity plan = ChapterPlanItemEntity.builder()
                .chapterNo(2)
                .characters(List.of("陆瑾瑜"))
                .continuity(ChapterContinuity.builder()
                        .mode(ContinuityMode.SAME_DAY)
                        .deltaDays(0)
                        .climateOrSeason("冬末严寒")
                        .carryoverAnchor("陆瑾瑜出门")
                        .openingMove(OpeningMove.ACTION_IN_PROGRESS)
                        .build())
                .build();

        String summerDrift = "陆瑾瑜推开门走出院子。午后梧桐树下知了叫得正欢，初夏微风吹过他身上的单薄背心。";
        List<ChapterIssueEntity> issues = ChapterBoundaryPolicy.checkOpeningContinuity(plan, summerDrift, List.of(prev));
        assertTrue(issues.stream().anyMatch(i -> "BLOCKING".equals(i.getSeverity()) && "consistency".equals(i.getDimension())));
    }

    @Test
    void checkBoundaryRepetition_catchesMorningLightCoalStoveAndRadioAfterglowRegression() {
        String ch1 = """
                晨光透过糊着旧报纸的木格窗棂，在斑驳的水磨石地面上投下一块昏黄的光斑。空气里浮动着煤球炉刚生火时的硫磺味，混杂着隔夜潮湿的霉气。

                陆瑾瑜睁开眼，看着父亲陆远山。

                弄堂深处，传来谁家收音机里播放的《相约一九九八》，歌声悠扬，飘散在微风里。风穿过弄堂，吹动了墙上的日历，翻过了一页。
                """;
        String ch2 = """
                晨光透过糊着报纸的窗棂，把筒子楼狭窄的过道照得半明半暗。煤球炉里的火刚通开，烟囱里冒出一股青灰色的烟。

                陆远山坐在桌边看单子。

                窗外的风停了，弄堂里恢复了平静。只有收音机里正放着那首《流星雨》，歌声轻快，落在这一家三口的身上。
                """;

        StyleStatEntity stat = StyleStatEntity.builder()
                .recentOpenings(List.of(ChapterBoundaryPolicy.extractOpeningExcerpt(ch1)))
                .recentClosings(List.of(ChapterBoundaryPolicy.extractClosingExcerpt(ch1)))
                .build();

        List<ChapterIssueEntity> issues = ChapterBoundaryPolicy.checkBoundaryRepetition(ch2, stat);
        assertTrue(issues.stream().anyMatch(i -> "BLOCKING".equals(i.getSeverity()) && i.getDescription().contains("章首写法")));
        assertTrue(issues.stream().anyMatch(i -> "BLOCKING".equals(i.getSeverity()) && i.getDescription().contains("章尾收束")));
    }

    @Test
    void checkBoundaryRepetition_allowsDistinctDialogueAndActionBoundaries() {
        String ch1 = """
                晨光透过糊着旧报纸的木格窗棂，在斑驳的水磨石地面上投下一块昏黄的光斑。煤球炉刚生起火。

                陆瑾瑜和父亲吃早饭。

                收音机里播放着歌声，微风吹动了墙上的日历。
                """;
        String ch2Distinct = """
                “把这灵石收好，天黑前别露面。”林玄把玉匣推回柜台里侧，顺手扣上青铜暗锁。

                掌柜正要再劝，门外忽然传来三长两短的叩门声。

                “如果三天后丹炉还不开，这笔灵石我们自己垫。”苏星河说完直接合上账册，起身推门走进雨幕里。
                """;

        StyleStatEntity stat = StyleStatEntity.builder()
                .recentOpenings(List.of(ChapterBoundaryPolicy.extractOpeningExcerpt(ch1)))
                .recentClosings(List.of(ChapterBoundaryPolicy.extractClosingExcerpt(ch1)))
                .build();

        List<ChapterIssueEntity> issues = ChapterBoundaryPolicy.checkBoundaryRepetition(ch2Distinct, stat);
        assertFalse(issues.stream().anyMatch(i -> "BLOCKING".equals(i.getSeverity())));
    }

    @Test
    void checkBoundaryRepetition_doesNotFalsePositiveOnSharedCastAndLocationNames() {
        String ch1 = """
                陆瑾瑜蹲在弄堂石阶边把旧账本翻开，陆远山站在门槛外犹豫着没进来，沈清欢攥着糖纸低头不吭声。

                两人商量妥当后各自散去。

                陆远山拎起工具包出了弄堂，陆瑾瑜把账本压进抽屉，沈清欢挥挥手往回走。
                """;
        String ch2 = """
                陆瑾瑜抬眼看向站在弄堂口的陆远山和沈清欢，直接把那张新抄的清单递过去，语气平静得没有波澜。

                父亲接过清单仔细核对了半晌。

                沈清欢点点头把清单折好放进书包，陆远山转身走向公交站台，陆瑾瑜锁好门跟了上去。
                """;

        StyleStatEntity stat = StyleStatEntity.builder()
                .recentOpenings(List.of(ChapterBoundaryPolicy.extractOpeningExcerpt(ch1)))
                .recentClosings(List.of(ChapterBoundaryPolicy.extractClosingExcerpt(ch1)))
                .build();

        List<ChapterIssueEntity> issues = ChapterBoundaryPolicy.checkBoundaryRepetition(
                ch2, stat, List.of("陆瑾瑜", "陆远山", "沈清欢"));
        assertTrue(issues.isEmpty(), "同主角同配角但动作与叙事不同时不得误杀：" + issues);
    }

    @Test
    void checkBoundaryRepetition_doesNotDowngradeImmediateHitWhenEarlierChapterMatchesFullBlock() {
        String farChapterOpen = """
                夜幕垂落时分，西市铁匠铺的炉火正旺，青砖墙面映出一片明灭不定的橘红光影。
                铁砧敲击声和风箱呼呼声搅在一起，整条老街都浸在炭火和铁锈味道里。
                """;
        String prevChapterOpen = """
                晨光透过糊着旧报纸的木格窗棂，照在老旧写字台边缘那半杯凉掉的浓茶上。
                他起身披上外套，径直推门走出了小院。
                """;
        String currentChapter = """
                晨光透过糊着报纸的窗棂，夜幕垂落时分，西市铁匠铺的炉火正旺，青砖墙面映出一片明灭不定的橘红光影。
                铁砧敲击声和风箱呼呼声搅在一起，整条老街都浸在炭火和铁锈味道里。

                中间发生了一些完全不同的新推进。

                “既然谈妥了，明早便照旧章程办。”他收起文书，头也不回地离开。
                """;

        StyleStatEntity stat = StyleStatEntity.builder()
                .boundaryWindow(List.of(
                        StyleStatEntity.BoundaryEntry.builder().chapterNo(1).manuscriptHash("h1")
                                .opening(ChapterBoundaryPolicy.extractOpeningExcerpt(farChapterOpen)).closing("第1章尾段。").build(),
                        StyleStatEntity.BoundaryEntry.builder().chapterNo(2).manuscriptHash("h2")
                                .opening(ChapterBoundaryPolicy.extractOpeningExcerpt(prevChapterOpen)).closing("第2章尾段。").build()))
                .build();

        List<ChapterIssueEntity> issues = ChapterBoundaryPolicy.checkBoundaryRepetition(
                currentChapter, stat, List.of("陆瑾瑜"), 3);

        assertEquals(1, issues.size());
        assertEquals("BLOCKING", issues.get(0).getSeverity(), "紧邻上一章首分句命中不得被远章整段命中降级为 MINOR");
        assertTrue(issues.get(0).getDescription().contains("第 2 章"));
    }

    @Test
    void checkBoundaryRepetition_doesNotDowngradeImmediateAmbientTailWhenEarlierChapterMatchesFullTail() {
        String farTail = "众人散去之后，码头只剩海水拍打木桩的闷响，远处灯塔一圈圈扫过灰黑海面，长夜才刚漫开。";
        String prevTail = "窗外的风停了，弄堂里恢复平静。只有收音机里正放着那首《流星雨》，歌声轻快落在院子里。";
        String current = """
                “先把这批货入库。”掌柜说完直接合上账簿。

                院外雨停了。

                众人散去之后，码头只剩海水拍打木桩的闷响，远处灯塔一圈圈扫过灰黑海面，长夜才刚漫开。窗外微风吹过，收音机里放着歌声落在院子里。
                """;

        StyleStatEntity stat = StyleStatEntity.builder()
                .boundaryWindow(List.of(
                        StyleStatEntity.BoundaryEntry.builder().chapterNo(1).manuscriptHash("h1")
                                .opening("第1章开头。").closing(farTail).build(),
                        StyleStatEntity.BoundaryEntry.builder().chapterNo(2).manuscriptHash("h2")
                                .opening("第2章开头。").closing(prevTail).build()))
                .build();

        List<ChapterIssueEntity> issues = ChapterBoundaryPolicy.checkBoundaryRepetition(current, stat, null, 3);
        assertEquals(1, issues.size());
        assertEquals("BLOCKING", issues.get(0).getSeverity(), "紧邻上一章静态余韵命中不得被远章整尾命中降级");
        assertTrue(issues.get(0).getDescription().contains("第 2 章"));
    }

    @Test
    void checkBoundaryRepetition_reportsMinorOnlyForFarChapterAndRespectsChapterNumbers() {
        String farOpening = "晨光透过糊着旧报纸的木格窗棂，照在斑驳的水磨石地面上，煤球炉刚生火时的硫磺味浮动在屋里。";
        String prevOpening = "“把门闩上，外头风雪太大了。”父亲拎起茶壶往火炉边凑了凑。";
        String current = """
                晨光透过糊着报纸的窗棂，照在斑驳的水磨石地面上，煤球炉刚生火时的硫磺味浮动在屋里。

                两人低声商量好白天的去处。

                父亲收好车钥匙出门。
                """;

        StyleStatEntity stat = StyleStatEntity.builder()
                .boundaryWindow(List.of(
                        StyleStatEntity.BoundaryEntry.builder().chapterNo(1).manuscriptHash("h1")
                                .opening(farOpening).closing("第1章尾段。").build(),
                        StyleStatEntity.BoundaryEntry.builder().chapterNo(3).manuscriptHash("h3")
                                .opening(prevOpening).closing("第3章尾段。").build(),
                        StyleStatEntity.BoundaryEntry.builder().chapterNo(4).manuscriptHash("h4")
                                .opening("未来章或同章旧稿不应被自检").closing("未来尾段").build()))
                .build();

        List<ChapterIssueEntity> issues = ChapterBoundaryPolicy.checkBoundaryRepetition(current, stat, null, 4);
        assertEquals(1, issues.size());
        assertEquals("MINOR", issues.get(0).getSeverity());
        assertTrue(issues.get(0).getDescription().contains("第 1 章"));
    }
}
