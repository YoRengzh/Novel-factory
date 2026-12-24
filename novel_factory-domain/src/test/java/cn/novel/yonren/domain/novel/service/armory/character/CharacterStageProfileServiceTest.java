package cn.novel.yonren.domain.novel.service.armory.character;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.*;
import cn.novel.yonren.domain.novel.model.valobj.character.*;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CharacterStageProfileServiceTest {
    private CharacterDecisionProfile card(String name, String want, boolean locked) {
        return new CharacterDecisionProfile(name, locked, want, null, null, null, null, null, null);
    }

    @Test
    void newStageAddsOnlyExplicitMissingNamesAndKeepsLockedAuthorCard() throws Exception {
        var current = CharacterDecisionProfileService.adoptAuthor(null, List.of(card("林安", "找药", true)), 1);
        var story = StoryContextEntity.builder().characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(current).build();
        var stage = StageBlueprintEntity.builder().castFocus(List.of("林安", "主角", "周成", "周成", "陈苗", "未知/条目")).build();
        var designer = mock(CharacterDecisionDesignService.class);
        var repository = mock(IStoryRepository.class);
        when(designer.design(any(), any(), eq(List.of("周成", "陈苗")))).thenReturn(new CharacterDecisionDesignService.Result(
                List.of(card("周成", "补账", false), card("陈苗", "保住差事", false)), "DESIGNED"));
        var service = new CharacterStageProfileService();
        ReflectionTestUtils.setField(service, "designer", designer);
        ReflectionTestUtils.setField(service, "repository", repository);
        service.ensure(ArmoryCommandEntity.builder().storyContextEntity(story).build(),
                DefaultArmoryFactory.DynamicContext.builder().storyDir(Path.of("synthetic-story")).build(), stage, 6);
        assertEquals(3, story.getCharacterDecisionProfiles().profiles().size());
        assertEquals(current.profiles().get(0), story.getCharacterDecisionProfiles().profiles().get(0));
        assertEquals(1, story.getCharacterDecisionProfiles().effectiveFromChapter(),
                "补入新人不应推高整组基线或重置旧卡生效章");
        assertEquals(1, CharacterDecisionProfileService.effectiveChapterOf(
                story.getCharacterDecisionProfiles().profiles().get(0), story.getCharacterDecisionProfiles()));
        assertEquals(6, story.getCharacterDecisionProfiles().profiles().stream()
                .filter(p -> "周成".equals(p.displayName())).findFirst().orElseThrow().effectiveFromChapter());
        assertEquals(6, story.getCharacterDecisionProfiles().profiles().stream()
                .filter(p -> "陈苗".equals(p.displayName())).findFirst().orElseThrow().effectiveFromChapter());
        verify(repository).writeActiveCharacterExecution(eq(Path.of("synthetic-story")), any());
    }

    @Test
    void offObserveAndLegacyApplyDoNotTriggerStageCalls() throws Exception {
        var designer = mock(CharacterDecisionDesignService.class);
        var repository = mock(IStoryRepository.class);
        var service = new CharacterStageProfileService();
        ReflectionTestUtils.setField(service, "designer", designer);
        ReflectionTestUtils.setField(service, "repository", repository);
        var stage = StageBlueprintEntity.builder().castFocus(List.of("周成")).build();
        for (String mode : List.of("OFF", "OBSERVE", "APPLY")) {
            var story = StoryContextEntity.builder().characterDepthMode(mode).build();
            service.ensure(ArmoryCommandEntity.builder().storyContextEntity(story).build(),
                    DefaultArmoryFactory.DynamicContext.builder().build(), stage, 6);
        }
        verifyNoInteractions(designer, repository);
    }

    @Test
    void failedSupplementKeepsOriginalVersionAndDoesNotOverwriteExecution() throws Exception {
        var current = CharacterDecisionProfileService.adoptAuthor(null, List.of(card("林安", "找药", false)), 1);
        var story = StoryContextEntity.builder().characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(current).build();
        var designer = mock(CharacterDecisionDesignService.class);
        when(designer.design(any(), any(), anyList())).thenReturn(new CharacterDecisionDesignService.Result(List.of(), "DESIGN_FORMAT_FAILED"));
        var repository = mock(IStoryRepository.class);
        var service = new CharacterStageProfileService();
        ReflectionTestUtils.setField(service, "designer", designer);
        ReflectionTestUtils.setField(service, "repository", repository);
        service.ensure(ArmoryCommandEntity.builder().storyContextEntity(story).build(),
                DefaultArmoryFactory.DynamicContext.builder().build(), StageBlueprintEntity.builder().castFocus(List.of("周成")).build(), 6);
        assertSame(current, story.getCharacterDecisionProfiles());
        verifyNoInteractions(repository);
    }

    @Test
    void urbanGrowthAndStageTransitionRefreshesModelCardsProtectsLockedAuthorCardAndDebouncesWithinSameStage() throws Exception {
        var authorLockedFather = new CharacterDecisionProfile("陆远山", true, "稳住厂里工龄", "撑起一家老小",
                "怕家人受委屈", "家人＞面子", "不借高利贷", "厂区改制风声", "先打听再拍板", "沉稳少言，习惯用老厂工口吻说话");
        var initialAuthor = CharacterDecisionProfileService.adoptAuthor(null, List.of(authorLockedFather), 1);
        var modelProtagonist = new CharacterDecisionProfile("陆瑾瑜", false, "劝住父母避开骗局", "护住家人安稳",
                "怕暴露异常引起怀疑", "家人＞一切", "不以幼童身份强出头", "家中存单快到期", "借势点拨不抢话",
                "受4岁幼童外壳约束：只能用零碎短句与日常具象词，不可分条分析");
        var modelFriend = new CharacterDecisionProfile("沈清欢", false, "在弄堂里找伴玩耍", "渴望被认真对待",
                "怕父母吵架", "体面与陪伴", "不欺负弱小", "家里刚搬来新院", "嘴硬心软",
                "4岁孩童口吻，表达零散直白");
        var current = CharacterDecisionProfileService.adoptAuto(initialAuthor, List.of(modelProtagonist, modelFriend), 1);

        var ch1 = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .timePoint("2002年正月初八")
                .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder().elapsedDays(0).build())
                .consistencyFacts(List.of(new ChapterSummaryEntity.ConsistencyFact("NUMBER", "主角年龄", "4岁", "陆瑾瑜", "四岁")))
                .build();
        var ch45 = ChapterSummaryEntity.builder()
                .chapterNo(45)
                .timePoint("2008年九月初三")
                .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder().elapsedDays(2430).build())
                .consistencyFacts(List.of(new ChapterSummaryEntity.ConsistencyFact("NUMBER", "主角年龄", "10岁", "陆瑾瑜", "十岁")))
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .characterSnapshots(List.of(
                                ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder().name("陆瑾瑜").state("小学高年级，已能独立整理账本").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder().name("沈清欢").state("同班学委，心思渐密").build()))
                        .build())
                .build();
        var summaries = List.of(ch1, ch45);

        var story = StoryContextEntity.builder()
                .protagonist("姓名：陆瑾瑜")
                .characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(current)
                .build();
        var stage2 = StageBlueprintEntity.builder()
                .stageNo(2).startChapter(46).endChapter(80)
                .stageGoal("2008年小学高年级起步，组建小范围信息网并护住家业")
                .castFocus(List.of("陆瑾瑜", "沈清欢", "陆远山"))
                .build();

        var designer = mock(CharacterDecisionDesignService.class);
        var repository = mock(IStoryRepository.class);
        when(designer.refresh(any(), same(story), eq(summaries), same(stage2), anyList(), eq(46)))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    List<CharacterDecisionProfile> targets = inv.getArgument(4, List.class);
                    assertEquals(List.of("陆瑾瑜", "沈清欢"), targets.stream().map(CharacterDecisionProfile::displayName).toList(),
                            "锁定作者卡不应进入自动刷新目标，且主角应排首位");
                    return new CharacterDecisionDesignService.Result(List.of(
                            new CharacterDecisionProfile("陆瑾瑜", false, "借校园与街坊渠道摸清行业动向", "篡改后的内在需要不应覆盖旧值",
                                    "怕锋芒过露引来猜忌", "篡改后的价值排序不应覆盖旧值", "不越过少年身份强行发号施令", "家里门面扩租资金吃紧", "借讨论作业与聊天自然抛出关键线索",
                                    "10岁少年口吻，表达清晰有条理，可自然使用小学高年级常识与日常词汇，不再受幼童零碎短句限制"),
                            new CharacterDecisionProfile("沈清欢", false, "在学业与家事间站稳脚跟", null,
                                    "怕再次被同学议论家境", null, "不背着陆瑾瑜独自冒险", "母亲换工作后的生计", "先观察再直说",
                                    "10岁早熟少女口吻，条理清楚、善察言观色"),
                            new CharacterDecisionProfile("陆远山", false, "试图覆盖锁定作者卡", null, null, null, null, null, null, "试图篡改锁定卡边界")
                    ), "REFRESHED");
                });

        var service = new CharacterStageProfileService();
        ReflectionTestUtils.setField(service, "designer", designer);
        ReflectionTestUtils.setField(service, "repository", repository);
        var command = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyDir(Path.of("urban-story"))
                .chapterSummaries(summaries)
                .build();

        service.ensure(command, ctx, stage2, 46);

        var updated = story.getCharacterDecisionProfiles();
        assertEquals(1, updated.effectiveFromChapter(), "整组基线维持原值，按单卡记录最新生效章");
        assertNotEquals(current.revision(), updated.revision());
        assertNotEquals(current.hash(), updated.hash());
        var refreshedProtagonist = updated.profiles().stream().filter(p -> "陆瑾瑜".equals(p.displayName())).findFirst().orElseThrow();
        assertEquals(46, refreshedProtagonist.effectiveFromChapter());
        assertTrue(refreshedProtagonist.expressionBoundary().contains("不再受幼童零碎短句限制"));
        assertEquals("护住家人安稳", refreshedProtagonist.need(), "非阶段长期内核字段应保留");
        assertEquals("家人＞一切", refreshedProtagonist.valuePriorities(), "价值优先序长期底色应保留");
        var refreshedFriend = updated.profiles().stream().filter(p -> "沈清欢".equals(p.displayName())).findFirst().orElseThrow();
        assertEquals(46, refreshedFriend.effectiveFromChapter());
        var preservedFather = updated.profiles().stream().filter(p -> "陆远山".equals(p.displayName())).findFirst().orElseThrow();
        assertEquals(initialAuthor.profiles().get(0), preservedFather, "锁定作者卡必须原样保护不被覆盖");
        assertEquals(1, CharacterDecisionProfileService.effectiveChapterOf(preservedFather, updated));
        verify(designer, times(1)).refresh(any(), any(), anyList(), any(), anyList(), eq(46));
        verify(repository, times(1)).writeActiveCharacterExecution(eq(Path.of("urban-story")), any());

        // 同阶段无新跃迁时再次 ensure：天然防抖，不重复调用模型刷新
        service.ensure(command, ctx, stage2, 48);
        verify(designer, times(1)).refresh(any(), any(), anyList(), any(), anyList(), anyInt());
    }

    @Test
    void cultivationRealmBreakthroughTriggersRefreshAndFailSoftKeepsOldVersion() throws Exception {
        var qiCard = new CharacterDecisionProfile("苏尘", false, "攒灵石冲击筑基", "求长生大道",
                "怕外门长老压榨", "性命＞资源", "不与筑基修士正面冲突", "灵根资质平庸", "隐忍试探",
                "炼气三层低阶弟子：对高阶修士必须卑微谨慎，不可外露锋芒或御剑远行");
        var current = CharacterDecisionProfileService.adoptAuto(null, List.of(qiCard), 1);

        var ch1 = ChapterSummaryEntity.builder().chapterNo(1).cultivationRealm("炼气三层").build();
        var ch20 = ChapterSummaryEntity.builder().chapterNo(20).cultivationRealm("筑基初期").build();
        var summaries = List.of(ch1, ch20);

        var story = StoryContextEntity.builder()
                .protagonist("姓名：苏尘")
                .characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(current)
                .build();
        // 即使仍处于同一阶段蓝图内，只要突破境界也应触发刷新
        var sameStage = StageBlueprintEntity.builder().stageNo(1).startChapter(1).endChapter(40)
                .castFocus(List.of("苏尘")).build();

        var designer = mock(CharacterDecisionDesignService.class);
        var repository = mock(IStoryRepository.class);
        when(designer.refresh(any(), same(story), eq(summaries), same(sameStage), anyList(), eq(21)))
                .thenReturn(new CharacterDecisionDesignService.Result(List.of(), "REFRESH_CALL_FAILED:RuntimeException"))
                .thenReturn(new CharacterDecisionDesignService.Result(List.of(
                        new CharacterDecisionProfile("苏尘", false, "稳固筑基修为并争夺内门真传名额", null,
                                "忌惮金丹老祖窥探底牌", null, "不轻信宗门派系拉拢", "丹炉灵火尚缺主药", "借阵法与筹码对等谈判",
                                "筑基初期内门修士：可与同阶执事平起平坐、御器而行，言辞沉静有威压，不再作外门杂役卑微姿态")
                ), "REFRESHED"));

        var service = new CharacterStageProfileService();
        ReflectionTestUtils.setField(service, "designer", designer);
        ReflectionTestUtils.setField(service, "repository", repository);
        var command = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyDir(Path.of("xianxia-story"))
                .chapterSummaries(summaries)
                .build();

        // 首次刷新失败：fail-soft 保留旧版本，不写盘
        service.ensure(command, ctx, sameStage, 21);
        assertSame(current, story.getCharacterDecisionProfiles());
        verifyNoInteractions(repository);

        // 再次触发刷新成功：解除炼气期限制并推进单卡 effectiveFromChapter 至 21
        service.ensure(command, ctx, sameStage, 21);
        assertEquals(1, story.getCharacterDecisionProfiles().effectiveFromChapter());
        assertEquals(21, story.getCharacterDecisionProfiles().profiles().get(0).effectiveFromChapter());
        assertEquals(21, CharacterDecisionProfileService.effectiveChapterOf(
                story.getCharacterDecisionProfiles().profiles().get(0), story.getCharacterDecisionProfiles()));
        assertTrue(story.getCharacterDecisionProfiles().profiles().get(0).expressionBoundary().contains("筑基初期内门修士"));
        verify(repository, times(1)).writeActiveCharacterExecution(eq(Path.of("xianxia-story")), any());

        // 同境界写到第 22 章再次 ensure：不再重复刷新
        var summariesAfter = List.of(ch1, ch20, ChapterSummaryEntity.builder().chapterNo(21).cultivationRealm("筑基初期").build());
        ctx.setChapterSummaries(summariesAfter);
        service.ensure(command, ctx, sameStage, 22);
        verify(designer, times(2)).refresh(any(), any(), anyList(), any(), anyList(), anyInt());
    }

    @Test
    void shortDayAdvanceWithinSameStageAndRealmDoesNotTriggerRefresh() throws Exception {
        var modelCard = new CharacterDecisionProfile("苏尘", false, "完成药园杂役", "求稳长生",
                "怕受罚", "安全＞机缘", "不露底牌", "灵草欠收", "先观察", "外门低阶弟子言行谨慎");
        var current = CharacterDecisionProfileService.adoptAuto(null, List.of(modelCard), 1);
        var ch1 = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .timePoint("2002年正月初八")
                .cultivationRealm("炼气三层")
                .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder().elapsedDays(0).build())
                .consistencyFacts(List.of(new ChapterSummaryEntity.ConsistencyFact("NUMBER", "主角年龄", "16岁", "苏尘", "十六岁")))
                .build();
        var ch4 = ChapterSummaryEntity.builder()
                .chapterNo(4)
                .timePoint("2002年正月十一")
                .cultivationRealm("炼气三层")
                .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder().elapsedDays(3).build())
                .consistencyFacts(List.of(new ChapterSummaryEntity.ConsistencyFact("NUMBER", "主角年龄", "16岁", "苏尘", "十六岁")))
                .build();

        var story = StoryContextEntity.builder()
                .protagonist("姓名：苏尘")
                .characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(current)
                .build();
        var sameStage = StageBlueprintEntity.builder().stageNo(1).startChapter(1).endChapter(30)
                .castFocus(List.of("苏尘")).build();

        var designer = mock(CharacterDecisionDesignService.class);
        var repository = mock(IStoryRepository.class);
        var service = new CharacterStageProfileService();
        ReflectionTestUtils.setField(service, "designer", designer);
        ReflectionTestUtils.setField(service, "repository", repository);

        service.ensure(ArmoryCommandEntity.builder().storyContextEntity(story).build(),
                DefaultArmoryFactory.DynamicContext.builder()
                        .storyDir(Path.of("no-drift-story"))
                        .chapterSummaries(List.of(ch1, ch4))
                        .build(),
                sameStage, 5);

        assertSame(current, story.getCharacterDecisionProfiles());
        verifyNoInteractions(designer, repository);
    }

    @Test
    void longElapsedDaysTriggersGenreAgnosticRefreshWithoutCalendarYearOrRealm() throws Exception {
        var modelCard = new CharacterDecisionProfile("黎恩", false, "活过外城冬夜", "护住妹妹",
                "怕雾潮失控", "家人＞命令", "不抛弃同伴", "燃料配额告急", "先探路", "底层见习猎手，对外城执政官保持沉默回避");
        var current = CharacterDecisionProfileService.adoptAuto(null, List.of(modelCard), 1);
        var ch1 = ChapterSummaryEntity.builder().chapterNo(1)
                .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder().elapsedDays(0).build()).build();
        var ch25 = ChapterSummaryEntity.builder().chapterNo(25)
                .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder().elapsedDays(200).build()).build();
        var story = StoryContextEntity.builder()
                .protagonist("姓名：黎恩")
                .characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(current)
                .build();
        var stage = StageBlueprintEntity.builder().stageNo(1).startChapter(1).endChapter(40).castFocus(List.of("黎恩")).build();

        var designer = mock(CharacterDecisionDesignService.class);
        var repository = mock(IStoryRepository.class);
        when(designer.refresh(any(), any(), anyList(), any(), anyList(), eq(26)))
                .thenReturn(new CharacterDecisionDesignService.Result(List.of(
                        new CharacterDecisionProfile("黎恩", false, "带队争夺内层通行名额", null, null, null, null, null, null,
                                "外城老练小队长，面对执政官已能据理力争")
                ), "REFRESHED"));
        var service = new CharacterStageProfileService();
        ReflectionTestUtils.setField(service, "designer", designer);
        ReflectionTestUtils.setField(service, "repository", repository);

        service.ensure(ArmoryCommandEntity.builder().storyContextEntity(story).build(),
                DefaultArmoryFactory.DynamicContext.builder().chapterSummaries(List.of(ch1, ch25)).build(),
                stage, 26);

        assertEquals(1, story.getCharacterDecisionProfiles().effectiveFromChapter());
        assertEquals(26, story.getCharacterDecisionProfiles().profiles().get(0).effectiveFromChapter());
        assertTrue(story.getCharacterDecisionProfiles().profiles().get(0).expressionBoundary().contains("老练小队长"));
    }

    @Test
    void partialBatchRefreshOfSixCardsUpdatesOnlyRefreshedFourKeepsOtherTwoStaleAndDebouncesSameChapter() throws Exception {
        var cards = List.of(
                new CharacterDecisionProfile("陆瑾瑜", false, "护住家里", "守住家人", "怕露馅", "亲情第一", "不伤至亲", "存单到期", "借势观察", "4岁幼童外壳：只能零碎短句"),
                new CharacterDecisionProfile("沈清欢", false, "找伴玩耍", "被认真对待", "怕父母争吵", "体面", "不欺弱小", "搬来新院", "嘴硬心软", "4岁孩童口吻"),
                new CharacterDecisionProfile("周明远", false, "攒钱买车", "出人头地", "怕欠债", "信誉第一", "不坑熟人", "工厂裁员", "稳扎稳打", "2002年学徒拘谨口吻"),
                new CharacterDecisionProfile("许知夏", false, "考进市重点", "证明自己", "怕落榜", "学业优先", "不抄近道", "家里拮据", "埋头苦读", "小学低年级稚嫩表达"),
                new CharacterDecisionProfile("陈伯安", false, "保住铺面", "守住老手艺", "怕失传", "手艺传承", "不掺假料", "老街拆迁风声", "看人下菜碟", "老街坊保守口吻"),
                new CharacterDecisionProfile("林书瑶", false, "学好琴艺", "赢得认可", "怕出错", "规矩体面", "不失礼数", "家教严苛", "察言观色", "怯生生幼童腔调")
        );
        var current = CharacterDecisionProfileService.adoptAuto(null, cards, 1);

        var ch1 = ChapterSummaryEntity.builder().chapterNo(1).timePoint("2002年正月初八")
                .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder().elapsedDays(0).build())
                .consistencyFacts(List.of(new ChapterSummaryEntity.ConsistencyFact("NUMBER", "主角年龄", "4岁", "陆瑾瑜", "四岁")))
                .build();
        var ch45 = ChapterSummaryEntity.builder().chapterNo(45).timePoint("2008年九月初三")
                .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder().elapsedDays(2430).build())
                .consistencyFacts(List.of(new ChapterSummaryEntity.ConsistencyFact("NUMBER", "主角年龄", "10岁", "陆瑾瑜", "十岁")))
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .characterSnapshots(List.of(
                                ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder().name("陆瑾瑜").state("10岁少年").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder().name("沈清欢").state("同班学委").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder().name("周明远").state("汽修店老板").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder().name("许知夏").state("初中生").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder().name("陈伯安").state("老街掌柜").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder().name("林书瑶").state("少年琴手").build()))
                        .build())
                .build();
        var summaries = List.of(ch1, ch45);

        var settings = new CharacterDepthSettings("APPLY", 4800, 1200, 4, CharacterDepthSettings.POLICY_VERSION);
        var story = StoryContextEntity.builder()
                .protagonist("姓名：陆瑾瑜")
                .characterDepthSettings(settings)
                .characterDecisionProfiles(current)
                .build();
        var stage2 = StageBlueprintEntity.builder().stageNo(2).startChapter(46).endChapter(80)
                .castFocus(List.of("陆瑾瑜", "沈清欢", "周明远", "许知夏", "陈伯安", "林书瑶"))
                .build();

        var designer = mock(CharacterDecisionDesignService.class);
        var repository = mock(IStoryRepository.class);
        when(designer.refresh(any(), same(story), eq(summaries), same(stage2), anyList(), eq(46)))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    List<CharacterDecisionProfile> targets = inv.getArgument(4, List.class);
                    assertEquals(4, targets.size(), "批次上限必须限制为 maxNewProfilesPerPass=4");
                    return new CharacterDecisionDesignService.Result(
                            targets.stream().map(t -> new CharacterDecisionProfile(
                                    t.displayName(), false, t.want() + "（2008阶段）", null, null, null, null, null, null,
                                    "2008年新阶段清晰表达：" + t.displayName())).toList(),
                            "REFRESHED");
                });

        var service = new CharacterStageProfileService();
        ReflectionTestUtils.setField(service, "designer", designer);
        ReflectionTestUtils.setField(service, "repository", repository);
        var command = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyDir(Path.of("six-card-story"))
                .chapterSummaries(summaries)
                .build();

        service.ensure(command, ctx, stage2, 46);

        var updated = story.getCharacterDecisionProfiles();
        assertEquals(1, updated.effectiveFromChapter(), "仅刷部分卡时整组基线不得被推高到46");
        for (String refreshedName : List.of("陆瑾瑜", "沈清欢", "周明远", "许知夏")) {
            var p = updated.profiles().stream().filter(c -> refreshedName.equals(c.displayName())).findFirst().orElseThrow();
            assertEquals(46, p.effectiveFromChapter(), refreshedName + " 应更新到第 46 章");
        }
        for (String untouchedName : List.of("陈伯安", "林书瑶")) {
            var p = updated.profiles().stream().filter(c -> untouchedName.equals(c.displayName())).findFirst().orElseThrow();
            assertEquals(1, p.effectiveFromChapter(), untouchedName + " 未被刷新，必须保留旧基线 1");
            assertFalse(p.expressionBoundary().contains("2008年新阶段"));
        }

        // 同章再次 ensure（如写手阶段复用）：不得同章重复刷新
        service.ensure(command, ctx, stage2, 46);
        verify(designer, times(1)).refresh(any(), any(), anyList(), any(), anyList(), anyInt());

        // 装配时：已刷新 4 张正常渲染新边界，未刷新 2 张仍触发过期安全阀
        var assembler = new CharacterContextAssembler();
        var assembly = assembler.assembleForWriter(story,
                List.of("陆瑾瑜", "沈清欢", "周明远", "许知夏", "陈伯安", "林书瑶"), 46, summaries);
        for (String refreshedName : List.of("陆瑾瑜", "沈清欢", "周明远", "许知夏")) {
            assertTrue(assembly.text().contains("2008年新阶段清晰表达：" + refreshedName));
            assertFalse(assembly.diagnostics().contains("STALE_EXPRESSION_BOUNDARY_SUPPRESSED:"
                    + CharacterDecisionProfileService.characterId(refreshedName)));
        }
        for (String untouchedName : List.of("陈伯安", "林书瑶")) {
            assertTrue(assembly.diagnostics().contains("STALE_EXPRESSION_BOUNDARY_SUPPRESSED:"
                    + CharacterDecisionProfileService.characterId(untouchedName)));
        }
        assertTrue(assembly.text().contains("保住铺面"), "未刷新旧卡的非边界字段仍应保留");
        assertTrue(assembly.text().contains("学好琴艺"), "未刷新旧卡的非边界字段仍应保留");
        assertFalse(assembly.text().contains("老街坊保守口吻"));
        assertFalse(assembly.text().contains("怯生生幼童腔调"));

        // 轻装写手视图下同样按单卡基线分别处理已刷新卡与未刷新卡
        var compactAssembly = assembler.assembleCompactForWriter(story, List.of("陆瑾瑜", "陈伯安"), 46, summaries);
        assertTrue(compactAssembly.text().contains("2008年新阶段清晰表达：陆瑾瑜"));
        assertFalse(compactAssembly.text().contains("老街坊保守口吻"));
        assertEquals(List.of("STALE_EXPRESSION_BOUNDARY_SUPPRESSED:" + CharacterDecisionProfileService.characterId("陈伯安")),
                compactAssembly.diagnostics());
    }

    @Test
    void partialModelReturnUpdatesOnlyReturnedTwoAndSkipsInactiveBystanders() throws Exception {
        var cards = List.of(
                new CharacterDecisionProfile("陆瑾瑜", false, "护住家里", null, null, null, null, null, null, "4岁幼童外壳"),
                new CharacterDecisionProfile("沈清欢", false, "找伴玩耍", null, null, null, null, null, null, "4岁孩童口吻"),
                new CharacterDecisionProfile("周明远", false, "攒钱买车", null, null, null, null, null, null, "2002年学徒口吻"),
                new CharacterDecisionProfile("许知夏", false, "考进市重点", null, null, null, null, null, null, "小学低年级口吻"),
                new CharacterDecisionProfile("早年路人甲", false, "卖早点", null, null, null, null, null, null, "早年路人口吻"),
                new CharacterDecisionProfile("早年路人乙", false, "修自行车", null, null, null, null, null, null, "早年路人口吻")
        );
        var current = CharacterDecisionProfileService.adoptAuto(null, cards, 1);

        var ch1 = ChapterSummaryEntity.builder().chapterNo(1).timePoint("2002年正月初八")
                .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder().elapsedDays(0).build())
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .characterSnapshots(List.of(
                                ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder().name("早年路人甲").state("摆摊").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder().name("早年路人乙").state("修车").build()))
                        .build())
                .build();
        var ch43 = ChapterSummaryEntity.builder().chapterNo(43).summary("陆瑾瑜和沈清欢商量买书。").build();
        var ch44 = ChapterSummaryEntity.builder().chapterNo(44).summary("周明远来家里帮忙搬货。").build();
        var ch45 = ChapterSummaryEntity.builder().chapterNo(45).timePoint("2008年九月初三")
                .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder().elapsedDays(2430).build())
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .characterSnapshots(List.of(
                                ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder().name("陆瑾瑜").state("10岁").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder().name("许知夏").state("同桌").build()))
                        .build())
                .build();
        var summaries = List.of(ch1, ch43, ch44, ch45);

        // 仅验证活跃过滤：当仅 2 个活跃角色时绝不拉早年路人凑满 4 张
        var narrowStage = StageBlueprintEntity.builder().stageNo(2).startChapter(46).endChapter(80)
                .castFocus(List.of("陆瑾瑜")).build();
        var narrowStory = StoryContextEntity.builder().protagonist("姓名：陆瑾瑜")
                .characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(current).build();
        var activeOnly = CharacterStageProfileService.selectRefreshTargets(
                narrowStory, current.profiles(), narrowStage, List.of(ch1, ch45), 4);
        assertEquals(List.of("陆瑾瑜", "许知夏"),
                activeOnly.stream().map(CharacterDecisionProfile::displayName).toList(),
                "绝不能把长期未出场的冷门路人拉来凑满批次上限");

        // 请求 4 张，但模型仅返回 2 张（部分成功）
        var story = StoryContextEntity.builder()
                .protagonist("姓名：陆瑾瑜")
                .characterDepthSettings(new CharacterDepthSettings("APPLY", 2400, 1200, 4, CharacterDepthSettings.POLICY_VERSION))
                .characterDecisionProfiles(current)
                .build();
        var stage2 = StageBlueprintEntity.builder().stageNo(2).startChapter(46).endChapter(80)
                .castFocus(List.of("陆瑾瑜", "沈清欢", "周明远", "许知夏"))
                .build();

        var designer = mock(CharacterDecisionDesignService.class);
        var repository = mock(IStoryRepository.class);
        when(designer.refresh(any(), same(story), eq(summaries), same(stage2), anyList(), eq(46)))
                .thenReturn(new CharacterDecisionDesignService.Result(List.of(
                        new CharacterDecisionProfile("陆瑾瑜", false, "新阶段主角诉求", null, null, null, null, null, null, "10岁清晰表达"),
                        new CharacterDecisionProfile("沈清欢", false, "新阶段青梅诉求", null, null, null, null, null, null, "10岁早熟表达")
                ), "REFRESHED"));

        var service = new CharacterStageProfileService();
        ReflectionTestUtils.setField(service, "designer", designer);
        ReflectionTestUtils.setField(service, "repository", repository);
        service.ensure(ArmoryCommandEntity.builder().storyContextEntity(story).build(),
                DefaultArmoryFactory.DynamicContext.builder().storyDir(Path.of("partial-story")).chapterSummaries(summaries).build(),
                stage2, 46);

        var updated = story.getCharacterDecisionProfiles();
        assertEquals(46, updated.profiles().stream().filter(p -> "陆瑾瑜".equals(p.displayName())).findFirst().orElseThrow().effectiveFromChapter());
        assertEquals(46, updated.profiles().stream().filter(p -> "沈清欢".equals(p.displayName())).findFirst().orElseThrow().effectiveFromChapter());
        for (String stillOld : List.of("周明远", "许知夏", "早年路人甲", "早年路人乙")) {
            assertEquals(1, updated.profiles().stream().filter(p -> stillOld.equals(p.displayName())).findFirst().orElseThrow().effectiveFromChapter(),
                    stillOld + " 未在模型返回中成功更新，必须保留原基线 1");
        }
        verify(designer, times(1)).refresh(any(), any(), anyList(), any(), anyList(), eq(46));
    }

    @Test
    void refreshReturningNullOrEmptyKeepsAllCardBaselinesUnchanged() throws Exception {
        var current = CharacterDecisionProfileService.adoptAuto(null, List.of(
                new CharacterDecisionProfile("苏尘", false, "攒灵石", null, null, null, null, null, null, "炼气三层口吻")), 1);
        var ch1 = ChapterSummaryEntity.builder().chapterNo(1).cultivationRealm("炼气三层").build();
        var ch20 = ChapterSummaryEntity.builder().chapterNo(20).cultivationRealm("筑基初期").build();
        var summaries = List.of(ch1, ch20);
        var story = StoryContextEntity.builder().protagonist("姓名：苏尘")
                .characterDepthSettings(CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(current).build();
        var stage = StageBlueprintEntity.builder().stageNo(1).startChapter(1).endChapter(40).castFocus(List.of("苏尘")).build();

        var designer = mock(CharacterDecisionDesignService.class);
        var repository = mock(IStoryRepository.class);
        when(designer.refresh(any(), any(), anyList(), any(), anyList(), eq(21))).thenReturn(null);

        var service = new CharacterStageProfileService();
        ReflectionTestUtils.setField(service, "designer", designer);
        ReflectionTestUtils.setField(service, "repository", repository);
        service.ensure(ArmoryCommandEntity.builder().storyContextEntity(story).build(),
                DefaultArmoryFactory.DynamicContext.builder().storyDir(Path.of("null-refresh")).chapterSummaries(summaries).build(),
                stage, 21);

        assertSame(current, story.getCharacterDecisionProfiles());
        assertEquals(1, story.getCharacterDecisionProfiles().profiles().get(0).effectiveFromChapter());
        verifyNoInteractions(repository);
    }
}
