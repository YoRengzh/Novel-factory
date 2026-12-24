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
        plan.setPlanBinding(new cn.novel.yonren.domain.novel.model.valobj.narrative.PlanBinding(
                2, null, null, null, null, null, null, null, null, null, null, List.of()));
        var observed = ChapterBoundaryPolicy.checkOpeningContinuity(plan, badOpening, List.of(prev));
        assertTrue(observed.stream().anyMatch(i -> "MINOR".equals(i.getSeverity()) && i.getDescription().contains("承接词")));
        assertTrue(observed.stream().anyMatch(i -> "BLOCKING".equals(i.getSeverity()) && i.getDescription().contains("跨日")));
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

    @Test
    void checkOpeningContinuity_acceptsNaturalParaphraseOfLongAnchorsAndDotSeparatedNames() {
        ChapterSummaryEntity prev = ChapterSummaryEntity.builder()
                .chapterNo(5)
                .characterStates(List.of(new ChapterSummaryEntity.StateEntry("维尔纳·阿什福德", "掌心残留记录晶灰白粉末", "粉末")))
                .storyClock(StoryClock.builder().elapsedDays(245).dayPhase(StoryClock.DayPhase.DAWN).climateOrSeason("春末，清晨偏凉").build())
                .build();

        // 1. 长无标点/逗号锚点自然改写（CH6 实测场景）：不得误判未承接
        ChapterPlanItemEntity ch6 = ChapterPlanItemEntity.builder()
                .chapterNo(6)
                .characters(List.of("维尔纳·阿什福德", "埃蒙·凯恩"))
                .continuity(ChapterContinuity.builder()
                        .mode(ContinuityMode.IMMEDIATE).deltaDays(0).climateOrSeason("春末，清晨偏凉")
                        .carryoverAnchor("维尔纳攥拳走出任务厅，掌心残留记录晶灰白粉末")
                        .openingMove(OpeningMove.ACTION_IN_PROGRESS)
                        .build())
                .build();
        String ch6Natural = "维尔纳攥着拳走下任务厅的石阶，指缝里那层灰白粉末被汗浸得发黏。";
        assertTrue(ChapterBoundaryPolicy.checkOpeningContinuity(ch6, ch6Natural, List.of(prev)).isEmpty(),
                "自然承接任务厅与灰白粉末不得误判 BLOCKING");

        // 2. 仅出现主角名但完全切到无关场景（防放水）：必须依然拦截
        String ch6OffTopic = "维尔纳坐在学院后山的长椅上晒着太阳，慢慢喝完了一整杯薄荷茶。";
        List<ChapterIssueEntity> offTopicIssues = ChapterBoundaryPolicy.checkOpeningContinuity(ch6, ch6OffTopic, List.of(prev));
        assertTrue(offTopicIssues.stream().anyMatch(i -> "BLOCKING".equals(i.getSeverity()) && i.getDescription().contains("前三段未承接")),
                "仅含主角名但脱离动作与物件仍应拦截：" + offTopicIssues);

        // 3. 19 字无标点长锚点 + 西幻简称首段（CH8 实测场景）：既不误判空镜，也不误判未承接
        ChapterPlanItemEntity ch8 = ChapterPlanItemEntity.builder()
                .chapterNo(8)
                .characters(List.of("维尔纳·阿什福德", "埃蒙·凯恩"))
                .continuity(ChapterContinuity.builder()
                        .mode(ContinuityMode.IMMEDIATE).deltaDays(0).climateOrSeason("春末，清晨偏凉")
                        .carryoverAnchor("维尔纳往北门走的脚步和第一下午时集合钟")
                        .openingMove(OpeningMove.ACTION_IN_PROGRESS)
                        .build())
                .build();
        String ch8DraftWithShortName = "档案区的门轴发出一声干涩的摩擦，维尔纳侧身挤进去时，带起一阵陈年纸张与灰尘混杂的气味，顺手把门掩回半寸。";
        List<ChapterIssueEntity> ch8DraftIssues = ChapterBoundaryPolicy.checkOpeningContinuity(ch8, ch8DraftWithShortName, List.of(prev));
        assertFalse(ch8DraftIssues.stream().anyMatch(i -> i.getDescription().contains("纯环境空镜")),
                "首段已出现西幻人物简称“维尔纳”，不得误判纯环境空镜：" + ch8DraftIssues);
        assertTrue(ch8DraftIssues.stream().anyMatch(i -> i.getDescription().contains("前三段未承接")),
                "首三段未提北门脚步或午时集合钟，应准确拦截未承接");

        String ch8Patched = "维尔纳往北门走的脚步还没有走出中庭，午时集合的第一下钟声仍在石墙间撞，第二下已经从钟楼方向滚了过来。";
        assertTrue(ChapterBoundaryPolicy.checkOpeningContinuity(ch8, ch8Patched, List.of(prev)).isEmpty(),
                "19字无标点锚点在自然改写承接后应通过验收");

        // 4. 8 字动作物件锚点（CH9 实测场景）与真正漏接锚点（CH7 实测场景）
        ChapterPlanItemEntity ch9 = ChapterPlanItemEntity.builder()
                .chapterNo(9)
                .characters(List.of("维尔纳·阿什福德", "派驻员"))
                .continuity(ChapterContinuity.builder()
                        .mode(ContinuityMode.IMMEDIATE).deltaDays(0).climateOrSeason("春末")
                        .carryoverAnchor("维尔纳递出入列牌")
                        .openingMove(OpeningMove.ACTION_IN_PROGRESS)
                        .build())
                .build();
        String ch9Natural = "派驻员接过入列牌，拇指在牌面边缘刮了一下，抬头确认了编号。";
        assertTrue(ChapterBoundaryPolicy.checkOpeningContinuity(ch9, ch9Natural, List.of(prev)).isEmpty(),
                "紧承物件“入列牌”的动作不得误报");

        ChapterPlanItemEntity ch7 = ChapterPlanItemEntity.builder()
                .chapterNo(7)
                .characters(List.of("维尔纳·阿什福德", "莫尔管事"))
                .continuity(ChapterContinuity.builder()
                        .mode(ContinuityMode.IMMEDIATE).deltaDays(0).climateOrSeason("春末")
                        .carryoverAnchor("测绘副本候补签与午时归队")
                        .openingMove(OpeningMove.ACTION_IN_PROGRESS)
                        .build())
                .build();
        String ch7MissingAnchor = "莫尔管事站在林荫道中央，手里攥着一封盖着黑蜡印的家族信函，拦住了维尔纳的去路。";
        List<ChapterIssueEntity> ch7Issues = ChapterBoundaryPolicy.checkOpeningContinuity(ch7, ch7MissingAnchor, List.of(prev));
        assertTrue(ch7Issues.stream().anyMatch(i -> "BLOCKING".equals(i.getSeverity()) && i.getDescription().contains("前三段未承接")),
                "真正漏接锚点仍须严格拦截");
    }
}
