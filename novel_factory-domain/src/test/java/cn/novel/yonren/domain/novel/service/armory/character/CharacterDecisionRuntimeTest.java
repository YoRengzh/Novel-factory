package cn.novel.yonren.domain.novel.service.armory.character;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.*;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.character.*;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CharacterDecisionRuntimeTest {
    private CharacterDecisionProfile card(String want) {
        return new CharacterDecisionProfile("林安", false, want, "接受帮助", null, null, null, null, null);
    }
    @Test
    void offAndObserveDoNotCallDesignerOrWriteExecution() throws Exception {
        for (String mode : List.of("OFF", "OBSERVE")) {
            var service = new CharacterProfilePlanningService();
            var repository = mock(IStoryRepository.class);
            var designer = mock(CharacterDecisionDesignService.class);
            ReflectionTestUtils.setField(service, "repository", repository);
            ReflectionTestUtils.setField(service, "designer", designer);
            var story = StoryContextEntity.builder().protagonist("林安").characterDepthMode(mode).build();
            service.ensure(ArmoryCommandEntity.builder().storyContextEntity(story).build(), DefaultArmoryFactory.DynamicContext.builder().build());
            verifyNoInteractions(designer);
            verify(repository, never()).writeActiveCharacterExecution(any(), any());
        }
    }
    @Test
    void applyDesignsBeforePlanningAndPersistsItsVersion() throws Exception {
        var service = new CharacterProfilePlanningService();
        var repository = mock(IStoryRepository.class);
        var designer = mock(CharacterDecisionDesignService.class);
        ReflectionTestUtils.setField(service, "repository", repository);
        ReflectionTestUtils.setField(service, "designer", designer);
        when(repository.createStoryDirectory()).thenReturn(Path.of("synthetic-story"));
        when(designer.design(any(), any(), eq(List.of("林安")))).thenReturn(new CharacterDecisionDesignService.Result(List.of(card("找药")), "DESIGNED"));
        var story = StoryContextEntity.builder().protagonist("林安").characterDepthMode("APPLY").build();
        var command = ArmoryCommandEntity.builder().storyContextEntity(story).build();
        var context = DefaultArmoryFactory.DynamicContext.builder().storyContext("主人公：林安").build();
        service.ensure(command, context);
        assertEquals("找药", story.getCharacterDecisionProfiles().profiles().get(0).want());
        verify(repository).writeActiveCharacterExecution(eq(Path.of("synthetic-story")), any());
        verify(repository).writeStoryBible(eq(Path.of("synthetic-story")), same(command));
        String text = new CharacterContextAssembler().assemble(story, List.of("林安"), 1).text();
        assertTrue(text.contains("找药"));
        assertTrue(text.contains(story.getCharacterDecisionProfiles().revision()));
    }
    @Test
    void savedExecutionIsInheritedWithoutRedesign() throws Exception {
        var service = new CharacterProfilePlanningService();
        var repository = mock(IStoryRepository.class);
        var designer = mock(CharacterDecisionDesignService.class);
        ReflectionTestUtils.setField(service, "repository", repository);
        ReflectionTestUtils.setField(service, "designer", designer);
        var set = CharacterDecisionProfileService.adoptAuthor(null, List.of(card("找药")), 1);
        var execution = new CharacterExecutionContext(2, CharacterDepthSettings.defaults("APPLY"), set);
        when(repository.readActiveCharacterExecution(any())).thenReturn(execution);
        var story = StoryContextEntity.builder().protagonist("林安").build();
        service.ensure(ArmoryCommandEntity.builder().storyContextEntity(story).build(),
                DefaultArmoryFactory.DynamicContext.builder().storyDir(Path.of("synthetic-story")).chapterOffset(2).build());
        assertEquals(set, story.getCharacterDecisionProfiles());
        verifyNoInteractions(designer);
        verify(repository, never()).writeActiveCharacterExecution(any(), any());
    }
    @Test
    void boundedContextNeverCutsAConditionInHalf() {
        var set = CharacterDecisionProfileService.adoptAuthor(null, List.of(card("条件前提。".repeat(200))), 1);
        var settings = new CharacterDepthSettings("APPLY", 800, 600, 4, CharacterDepthSettings.POLICY_VERSION);
        var story = StoryContextEntity.builder().characterDepthSettings(settings).characterDecisionProfiles(set).build();
        var assembly = new CharacterContextAssembler().assemble(story, List.of("林安"), 1);
        assertTrue(assembly.text().length() <= 800);
        assertFalse(assembly.text().contains("条件前提"));
        assertTrue(assembly.diagnostics().stream().anyMatch(value -> value.contains("FIELD_OMITTED")));
    }
    @Test
    void explicitOutlineProtagonistResolvesIdentityOnlySettingsWithoutGuessing() throws Exception {
        for (String outline : List.of("主角苏尘是青云宗外门弟子。", "主角：苏尘，是青云宗外门弟子。")) {
            var repository = mock(IStoryRepository.class);
            var gateway = mock(LlmGateway.class);
            when(repository.createStoryDirectory()).thenReturn(Path.of("synthetic-story"));
            when(gateway.complete(any(), any())).thenReturn("{\"profiles\":[{\"displayName\":\"苏尘\",\"want\":\"取得入门资格\"}]}");
            var designer = new CharacterDecisionDesignService();
            ReflectionTestUtils.setField(designer, "gateway", gateway);
            var service = planning(repository, designer);
            var config = new StoryVO(); config.setModule(new StoryVO.Module());
            var story = StoryContextEntity.builder().protagonist("身份：青云宗外门弟子")
                    .outline(outline).characterDepthMode("APPLY").build();
            service.ensure(ArmoryCommandEntity.builder().storyVO(config).storyContextEntity(story).build(),
                    DefaultArmoryFactory.DynamicContext.builder().storyContext(outline).build());
            var adopted = story.getCharacterDecisionProfiles().profiles().get(0);
            assertEquals("苏尘", adopted.displayName());
            assertEquals(CharacterDecisionProfile.Source.MODEL_DESIGN, adopted.source());
            assertEquals(CharacterDecisionProfile.Adoption.AUTO_APPLIED, adopted.adoption());
            verify(gateway, times(1)).complete(any(), any());
        }
        assertEquals(List.of("Alex Stone"), CharacterProfilePlanningService.coreNames("Identity: an apprentice", null,
                "The protagonist Alex Stone is an apprentice.", 4));
        assertEquals(List.of("Alex Stone"), CharacterProfilePlanningService.coreNames("Identity: an apprentice", null,
                "Protagonist: Alex Stone, an apprentice.", 4));
    }

    @Test
    void newApplyRejectsMissingAndConflictingProtagonistsBeforeDesignOrPersistence() {
        for (String outline : List.of("苏尘加入青云宗，林舟帮助他。", "主角：苏尘。主角：林舟。", "主角苏尘是弟子。主角林舟是医师。")) {
            var repository = mock(IStoryRepository.class);
            var designer = mock(CharacterDecisionDesignService.class);
            var story = StoryContextEntity.builder().protagonist("身份：青云宗外门弟子")
                    .outline(outline).characterProfiles("林舟：医师").characterDepthMode("APPLY").build();
            var failure = assertThrows(IllegalArgumentException.class, () -> planning(repository, designer).ensure(
                    ArmoryCommandEntity.builder().storyContextEntity(story).build(),
                    DefaultArmoryFactory.DynamicContext.builder().build()));
            assertTrue(failure.getMessage().contains("主角"));
            verifyNoInteractions(designer, repository);
        }
        assertThrows(IllegalArgumentException.class, () -> CharacterProfilePlanningService.coreNames(
                "姓名：苏尘", null, "主角：林舟。", 1));
        assertThrows(IllegalArgumentException.class, () -> CharacterProfilePlanningService.coreNames(
                "姓名：苏尘；姓名：林舟", null, null, 1));
    }

    @Test
    void newApplyCannotContinueWithEmptyOrBlankDesignedCards() {
        for (List<CharacterDecisionProfile> cards : List.<List<CharacterDecisionProfile>>of(List.of(),
                List.of(new CharacterDecisionProfile("林安", null, " \t", null, "", null, null, null, null)))) {
            var repository = mock(IStoryRepository.class);
            var designer = mock(CharacterDecisionDesignService.class);
            when(designer.design(any(), any(), anyList())).thenReturn(new CharacterDecisionDesignService.Result(cards, "DESIGN_EMPTY"));
            var story = StoryContextEntity.builder().protagonist("姓名：林安").characterDepthMode("APPLY").build();
            var failure = assertThrows(IllegalStateException.class, () -> planning(repository, designer).ensure(
                    ArmoryCommandEntity.builder().storyContextEntity(story).build(),
                    DefaultArmoryFactory.DynamicContext.builder().build()));
            assertTrue(failure.getMessage().contains("APPLY"));
            assertNull(story.getCharacterDecisionProfiles());
            verifyNoInteractions(repository);
        }
    }

    @Test
    void newApplyRejectsEmptyBlankDraftAndWrongIdentitySnapshotsWithoutRedesign() {
        var blank = CharacterDecisionProfileService.adoptAuthor(null,
                List.of(new CharacterDecisionProfile("林安", false, " ", null, null, null, null, null, null)), 1);
        var empty = CharacterDecisionProfileService.adoptAuthor(null, List.of(), 1);
        var drafts = CharacterDecisionProfileService.draft(List.of(card("找药")));
        var unsigned = new CharacterDecisionProfileSet(CharacterDecisionProfileSet.SCHEMA_VERSION,
                blank.revision(), null, 1, drafts);
        var draft = new CharacterDecisionProfileSet(unsigned.schemaVersion(), unsigned.revision(),
                CharacterDecisionProfileService.contentHash(unsigned), 1, drafts);
        var wrong = new CharacterDecisionProfile("forged-id", "林安", null, "找药", null, null, null,
                null, null, null, CharacterDecisionProfile.Source.AUTHOR, CharacterDecisionProfile.Adoption.AUTHOR_CONFIRMED);
        var wrongUnsigned = new CharacterDecisionProfileSet(unsigned.schemaVersion(), unsigned.revision(), null, 1, List.of(wrong));
        var wrongIdentity = new CharacterDecisionProfileSet(unsigned.schemaVersion(), unsigned.revision(),
                CharacterDecisionProfileService.contentHash(wrongUnsigned), 1, List.of(wrong));
        for (var set : List.of(blank, empty, draft, wrongIdentity)) {
            var repository = mock(IStoryRepository.class);
            var designer = mock(CharacterDecisionDesignService.class);
            var story = StoryContextEntity.builder().protagonist("林安").characterDepthMode("APPLY")
                    .characterDecisionProfiles(set).build();
            assertThrows(RuntimeException.class, () -> planning(repository, designer).ensure(
                    ArmoryCommandEntity.builder().storyContextEntity(story).build(),
                    DefaultArmoryFactory.DynamicContext.builder().build()));
            assertSame(set, story.getCharacterDecisionProfiles());
            verifyNoInteractions(designer, repository);
        }
    }

    @Test
    void inheritedFrozenApplyWithNoCardsOrBlankCardsDoesNotRebuild() throws Exception {
        for (var profiles : java.util.Arrays.asList(null, CharacterDecisionProfileService.adoptAuthor(null,
                List.of(new CharacterDecisionProfile("林安", false, "", null, null, null, null, null, null)), 1))) {
            var repository = mock(IStoryRepository.class);
            var designer = mock(CharacterDecisionDesignService.class);
            var execution = new CharacterExecutionContext(2, CharacterDepthSettings.defaults("APPLY"), profiles);
            when(repository.readActiveCharacterExecution(any())).thenReturn(execution);
            var story = StoryContextEntity.builder().protagonist("身份：旧档案").build();
            planning(repository, designer).ensure(ArmoryCommandEntity.builder().storyContextEntity(story).build(),
                    DefaultArmoryFactory.DynamicContext.builder().storyDir(Path.of("synthetic-story")).chapterOffset(2).build());
            assertSame(profiles, story.getCharacterDecisionProfiles());
            verifyNoInteractions(designer);
            verify(repository, never()).writeActiveCharacterExecution(any(), any());
            verify(repository, never()).writeStoryBible(any(), any());
        }
    }

    @Test
    void designerRejectsEmptyAndBlankOutputWithAtMostOneRepairButAcceptsOneField() {
        for (String output : List.of("{\"profiles\":[]}", "{\"profiles\":[{\"displayName\":\"林安\",\"want\":\"  \"}]}")) {
            var gateway = mock(LlmGateway.class);
            when(gateway.complete(any(), any())).thenReturn(output);
            var designer = new CharacterDecisionDesignService();
            ReflectionTestUtils.setField(designer, "gateway", gateway);
            var config = new StoryVO(); config.setModule(new StoryVO.Module());
            var result = designer.design(ArmoryCommandEntity.builder().storyVO(config).build(),
                    DefaultArmoryFactory.DynamicContext.builder().build(), List.of("林安"));
            assertTrue(result.profiles().isEmpty());
            assertNotEquals("DESIGNED", result.diagnostic());
            verify(gateway, times(2)).complete(any(), any());
        }
    }

    @Test
    void designerNeverDowngradesWrappedCancellationBudgetOrAuthentication() {
        for (RuntimeException failure : List.of(new java.util.concurrent.CancellationException("cancel"),
                new RuntimeException("wrapped", new java.util.concurrent.CancellationException("cancel")),
                new RuntimeException("wrapped", new cn.novel.yonren.domain.novel.service.armory.llm.LlmLocalRejectionException("budget")),
                new RuntimeException("wrapped", new IllegalStateException("403 forbidden")),
                new IllegalStateException("invalid_api_key"))) {
            var gateway = mock(LlmGateway.class);
            when(gateway.complete(any(), any())).thenThrow(failure);
            var designer = new CharacterDecisionDesignService();
            ReflectionTestUtils.setField(designer, "gateway", gateway);
            var config = new StoryVO(); config.setModule(new StoryVO.Module());
            assertThrows(RuntimeException.class, () -> designer.design(ArmoryCommandEntity.builder().storyVO(config).build(),
                    DefaultArmoryFactory.DynamicContext.builder().build(), List.of("林安")));
            verify(gateway, times(1)).complete(any(), any());
        }
    }

    private static CharacterProfilePlanningService planning(IStoryRepository repository, CharacterDecisionDesignService designer) {
        var service = new CharacterProfilePlanningService();
        ReflectionTestUtils.setField(service, "repository", repository);
        ReflectionTestUtils.setField(service, "designer", designer);
        return service;
    }

    @Test
    void designerDoesAtMostOneFormatRepairAndRejectsUnauthorizedNames() {
        var gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn("{bad", "{\"profiles\":[{\"displayName\":\"旁人\",\"want\":\"找药\"}]}");
        var designer = new CharacterDecisionDesignService();
        ReflectionTestUtils.setField(designer, "gateway", gateway);
        var story = new StoryVO(); story.setModule(new StoryVO.Module());
        var result = designer.design(ArmoryCommandEntity.builder().storyVO(story).build(),
                DefaultArmoryFactory.DynamicContext.builder().storyContext("林安").build(), List.of("林安"));
        assertTrue(result.profiles().isEmpty());
        assertEquals("DESIGN_FORMAT_FAILED", result.diagnostic());
        verify(gateway, times(2)).complete(any(), any());
    }

    @Test
    void coreNamesAndStripProtagonistPrefixRemoveBareRoleLabels() {
        assertEquals(List.of("黎恩"), CharacterProfilePlanningService.coreNames(
                "主角黎恩，底层高塔外城区的一名边缘猎雾者。", null, "黎恩在废墟狩猎。", 4));
        assertEquals("黎恩", CharacterProfilePlanningService.stripProtagonistPrefix("主角黎恩"));
        assertEquals("苏尘", CharacterProfilePlanningService.stripProtagonistPrefix("主人公：苏尘"));
        assertEquals("苏尘", CharacterProfilePlanningService.stripProtagonistPrefix("苏尘"));
    }

    @Test
    void distinguishesProtagonistNameDeclarationsFromDescriptions() {
        assertEquals(List.of("林安"), CharacterProfilePlanningService.coreNames(
                "主角叫林安", null, "主角：林安。", 4));
        assertEquals(List.of("林安"), CharacterProfilePlanningService.coreNames(
                "主角叫林安是个孤儿。", null, null, 4));
        assertEquals(List.of("林安"), CharacterProfilePlanningService.coreNames(
                "主角：林安是外门弟子。", null, null, 4));
        assertEquals(List.of("林安"), CharacterProfilePlanningService.coreNames(
                "姓名：“林安”为青云宗外门弟子。", null, null, 4));
        assertEquals(List.of("欧阳明月"), CharacterProfilePlanningService.coreNames(
                "女主角名叫欧阳明月，经营一家茶铺。", null, null, 4));
        assertEquals(List.of("林安"), CharacterProfilePlanningService.coreNames(
                "主角是外门弟子。", null, "主角：林安。", 4));
        assertEquals(List.of("林安"), CharacterProfilePlanningService.coreNames(
                "身份：外城猎手", null, "主角叫林安，在废墟狩猎。", 4));
        assertEquals(List.of("林安"), CharacterProfilePlanningService.coreNames(
                "身份：外城猎手", null, "主角叫林安是个孤儿。", 4));
        assertThrows(IllegalArgumentException.class, () -> CharacterProfilePlanningService.coreNames(
                "主角叫林安", null, "主角：林舟。", 4));
    }

    @Test
    void outlineUsesDelimitedNameBeforeInterpretingCopulas() {
        assertEquals(List.of("张若为"), CharacterProfilePlanningService.coreNames(
                "姓名：张若为", null, "主角名叫张若为，经营客栈。", 4));
        assertEquals(List.of("欧阳为民"), CharacterProfilePlanningService.coreNames(
                null, null, "主角：欧阳为民，经营客栈。", 4));
        assertEquals(List.of("欧阳为民"), CharacterProfilePlanningService.coreNames(
                null, null, "主角名叫欧阳为民。", 4));
        assertEquals(List.of("欧阳为民"), CharacterProfilePlanningService.coreNames(
                null, null, "主角名叫欧阳为民是客栈掌柜。", 4));
        assertEquals(List.of("苏尘"), CharacterProfilePlanningService.coreNames(
                "姓名：苏尘", null, "主角：苏尘是弟子，住在北院。", 4));
        assertEquals(List.of("张若为"), CharacterProfilePlanningService.coreNames(
                "姓名：“张若为”", null, "主角名为「张若为」是客栈掌柜。", 4));
        assertEquals(List.of("张若为"), CharacterProfilePlanningService.coreNames(
                "姓名：张若为", null, "主角名叫张若为是个掌柜。", 4));
        assertThrows(IllegalArgumentException.class, () -> CharacterProfilePlanningService.coreNames(
                "姓名：张若", null, "主角名叫张若为，经营客栈。", 4));
    }

    @Test
    void newApplyAcceptsFrozenCardWithLegacyRolePrefix() throws Exception {
        var repository = mock(IStoryRepository.class);
        var designer = mock(CharacterDecisionDesignService.class);
        var profiles = CharacterDecisionProfileService.adoptAuthor(null, List.of(
                new CharacterDecisionProfile("主角黎恩", true, "寻找妹妹", null, null, null, null, null, null)), 1);
        var story = StoryContextEntity.builder().protagonist("主角黎恩，外城区猎人。")
                .characterDepthMode("APPLY").characterDecisionProfiles(profiles).build();

        planning(repository, designer).ensure(ArmoryCommandEntity.builder().storyContextEntity(story).build(),
                DefaultArmoryFactory.DynamicContext.builder().build());

        assertSame(profiles, story.getCharacterDecisionProfiles());
        verifyNoInteractions(repository, designer);
    }

    @Test
    void coreNamesPrioritizesOpeningMentionedAndCloseFamilyCharactersOverLateCast() {
        String protagonist = "陆瑾瑜，重回2002年四岁身体。";
        String facts = "陆瑾瑜（男）；沈清欢（女，青梅）；苏星河（女，省城天才少女）；钟离（女，华尔街风投女王）；"
                + "陆远山（男，父亲）；周秀兰（女，母亲）";
        String outline = "第一卷开篇：2002年江南弄堂，陆瑾瑜4岁醒来，首要任务是劝住父母避开下岗潮投资骗局，并与青梅沈清欢成为玩伴。";

        List<String> selected = CharacterProfilePlanningService.coreNames(protagonist, facts, outline, 4);
        assertEquals(List.of("陆瑾瑜", "沈清欢", "陆远山", "周秀兰"), selected);
    }

    @Test
    void refreshAutoUpdatesOnlyUnlockedModelStageFieldsAndPreservesAuthorAndCoreFields() {
        var authorCard = new CharacterDecisionProfile("陆远山", false, "保住厂里岗位", "养家糊口",
                "怕家里断炊", "家人＞面子", "不借高利贷", "改制风声", "稳健行事", "老实厚道少言");
        var lockedModelLike = new CharacterDecisionProfile("周秀兰", true, "操持家务", "子女平安",
                "怕亲戚占便宜", "家庭和睦", "不欠外债", "学费开销", "精打细算", "刀子嘴豆腐心");
        var authorSet = CharacterDecisionProfileService.adoptAuthor(null, List.of(authorCard, lockedModelLike), 1);
        var modelProtagonist = new CharacterDecisionProfile("陆瑾瑜", false, "劝父母避坑", "护住前世亏欠的家人",
                "怕暴露重生秘密", "亲情＞财富", "不让幼童身份穿帮", "家里存单到期", "借孩子话语点拨",
                "4岁幼童外壳：只能零碎短句");
        var current = CharacterDecisionProfileService.adoptAuto(authorSet, List.of(modelProtagonist), 1);

        var refreshed = CharacterDecisionProfileService.refreshAuto(current, List.of(
                new CharacterDecisionProfile("陆瑾瑜", false, "在中学竞赛崭露头角", "试图改写长期内在需要",
                        "怕锋芒太露惹猜忌", "试图改写长期价值排序", null, "家里店铺扩张资金", "提前布局筹码",
                        "14岁初中生口吻，吐字清晰、可自如表达逻辑"),
                new CharacterDecisionProfile("陆远山", false, "试图覆盖作者卡", null, null, null, null, null, null, "试图覆盖作者边界"),
                new CharacterDecisionProfile("周秀兰", false, "试图覆盖锁定卡", null, null, null, null, null, null, "试图覆盖锁定边界"),
                new CharacterDecisionProfile("未建档路人", false, "不应由refreshAuto插入", null, null, null, null, null, null, null)
        ), 46);

        assertEquals(1, refreshed.effectiveFromChapter(), "整组基线保持原值，单卡独立推进");
        assertNotEquals(current.revision(), refreshed.revision());
        assertNotEquals(current.hash(), refreshed.hash());
        assertDoesNotThrow(() -> CharacterDecisionProfileService.validatePersisted(refreshed));
        assertEquals(3, refreshed.profiles().size(), "refreshAuto 不应越权新增未在 current 中的条目");

        var lu = refreshed.profiles().stream().filter(p -> "陆瑾瑜".equals(p.displayName())).findFirst().orElseThrow();
        assertEquals(46, lu.effectiveFromChapter(), "实际刷新的单卡应更新生效章为 46");
        assertEquals("在中学竞赛崭露头角", lu.want());
        assertEquals("护住前世亏欠的家人", lu.need(), "长期内核 need 应保留");
        assertEquals("亲情＞财富", lu.valuePriorities(), "长期内核 valuePriorities 应保留");
        assertEquals("不让幼童身份穿帮", lu.boundaries(), "未提供的阶段字段应保留原值");
        assertEquals("14岁初中生口吻，吐字清晰、可自如表达逻辑", lu.expressionBoundary());

        var father = refreshed.profiles().stream().filter(p -> "陆远山".equals(p.displayName())).findFirst().orElseThrow();
        var mother = refreshed.profiles().stream().filter(p -> "周秀兰".equals(p.displayName())).findFirst().orElseThrow();
        assertEquals(1, CharacterDecisionProfileService.effectiveChapterOf(father, refreshed));
        assertEquals(1, CharacterDecisionProfileService.effectiveChapterOf(mother, refreshed));
        assertEquals("保住厂里岗位", father.want(), "Source.AUTHOR 条目绝不覆盖");
        assertEquals("老实厚道少言", father.expressionBoundary());
        assertEquals("操持家务", mother.want(), "locked=true 条目绝不覆盖");
        assertEquals("刀子嘴豆腐心", mother.expressionBoundary());

        // 仅尝试刷新受保护条目或空列表时返回原对象不变
        var untouched = CharacterDecisionProfileService.refreshAuto(refreshed, List.of(
                new CharacterDecisionProfile("陆远山", false, "再次尝试覆盖", null, null, null, null, null, null, null)), 50);
        assertSame(refreshed, untouched);
        assertSame(refreshed, CharacterDecisionProfileService.refreshAuto(refreshed, List.of(), 50));
        assertSame(refreshed, CharacterDecisionProfileService.refreshAuto(refreshed, null, 50));
    }

    @Test
    void adoptAutoSetsNewCardBaselineWithoutResettingExistingCards() {
        var initial = CharacterDecisionProfileService.adoptAuto(null, List.of(
                new CharacterDecisionProfile("陆瑾瑜", false, "劝父母避坑", null, null, null, null, null, null, "4岁幼童外壳")), 1);
        var supplemented = CharacterDecisionProfileService.adoptAuto(initial, List.of(
                new CharacterDecisionProfile("周成", false, "追回欠款", null, null, null, null, null, null, "商行掌柜口吻")), 20);

        assertEquals(1, supplemented.effectiveFromChapter(), "补新人不得推高整组生效章");
        var oldCard = supplemented.profiles().stream().filter(p -> "陆瑾瑜".equals(p.displayName())).findFirst().orElseThrow();
        var newCard = supplemented.profiles().stream().filter(p -> "周成".equals(p.displayName())).findFirst().orElseThrow();
        assertEquals(1, oldCard.effectiveFromChapter(), "旧卡必须保留原基线 1");
        assertEquals(20, newCard.effectiveFromChapter(), "新补卡应记录生效章 20");
        assertDoesNotThrow(() -> CharacterDecisionProfileService.validatePersisted(supplemented));
    }

    @Test
    void legacyJsonWithoutPerCardEffectiveFromChapterPassesJacksonRoundTripAndHashValidation() throws Exception {
        // 模拟历史已落盘旧档：单卡 effectiveFromChapter 为 null，仅整组有 effectiveFromChapter=3
        var legacyCard = new CharacterDecisionProfile(
                CharacterDecisionProfileService.characterId("陆瑾瑜"), "陆瑾瑜", false,
                "护住家里安稳", "弥补遗憾", "怕露馅", "亲情第一", "不伤至亲", "存单到期", "借势观察",
                "4岁幼童外壳", CharacterDecisionProfile.Source.MODEL_DESIGN, CharacterDecisionProfile.Adoption.AUTO_APPLIED);
        assertNull(legacyCard.effectiveFromChapter());
        var unsigned = new CharacterDecisionProfileSet(CharacterDecisionProfileSet.SCHEMA_VERSION,
                "11111111-1111-1111-1111-111111111111", null, 3, List.of(legacyCard));
        String legacyHash = CharacterDecisionProfileService.contentHash(unsigned);
        var legacySet = new CharacterDecisionProfileSet(CharacterDecisionProfileSet.SCHEMA_VERSION,
                unsigned.revision(), legacyHash, 3, List.of(legacyCard));

        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        String json = mapper.writeValueAsString(legacySet);
        // 确认旧单卡 JSON 中不含单卡 effectiveFromChapter（仅顶层出现一次）
        int firstIdx = json.indexOf("effectiveFromChapter");
        assertTrue(firstIdx >= 0);
        assertEquals(-1, json.indexOf("effectiveFromChapter", firstIdx + 1),
                "旧卡 effectiveFromChapter 为 null 时不应序列化到单卡 JSON");

        var reloaded = mapper.readValue(json, CharacterDecisionProfileSet.class);
        assertDoesNotThrow(() -> CharacterDecisionProfileService.validatePersisted(reloaded));
        assertEquals(legacyHash, CharacterDecisionProfileService.contentHash(reloaded));
        assertNull(reloaded.profiles().get(0).effectiveFromChapter());
        assertEquals(3, CharacterDecisionProfileService.effectiveChapterOf(reloaded.profiles().get(0), reloaded),
                "旧卡缺省单卡生效章时应回退整组 effectiveFromChapter");

        // 随后在旧档上补入新人：旧卡应固化为原基线 3，新卡记录 12
        var afterSupplement = CharacterDecisionProfileService.adoptAuto(reloaded, List.of(
                new CharacterDecisionProfile("沈清欢", false, "找伴玩耍", null, null, null, null, null, null)), 12);
        assertEquals(3, afterSupplement.effectiveFromChapter());
        assertEquals(3, afterSupplement.profiles().stream().filter(p -> "陆瑾瑜".equals(p.displayName())).findFirst().orElseThrow().effectiveFromChapter());
        assertEquals(12, afterSupplement.profiles().stream().filter(p -> "沈清欢".equals(p.displayName())).findFirst().orElseThrow().effectiveFromChapter());

        // 非法单卡 effectiveFromChapter <= 0 必须被 validatePersisted 拦截
        var badCard = new CharacterDecisionProfile(
                CharacterDecisionProfileService.characterId("陆瑾瑜"), "陆瑾瑜", false,
                "护住家里安稳", null, null, null, null, null, null, null,
                CharacterDecisionProfile.Source.MODEL_DESIGN, CharacterDecisionProfile.Adoption.AUTO_APPLIED, 0);
        var badUnsigned = new CharacterDecisionProfileSet(CharacterDecisionProfileSet.SCHEMA_VERSION,
                "11111111-1111-1111-1111-111111111111", null, 3, List.of(badCard));
        var badSet = new CharacterDecisionProfileSet(CharacterDecisionProfileSet.SCHEMA_VERSION,
                badUnsigned.revision(), CharacterDecisionProfileService.contentHash(badUnsigned), 3, List.of(badCard));
        assertThrows(IllegalArgumentException.class, () -> CharacterDecisionProfileService.validatePersisted(badSet));
    }

    @Test
    void designServiceRefreshBuildsRichContextPromptAndFailSoftsOnRuntimeError() {
        var gateway = mock(LlmGateway.class);
        var callCaptor = org.mockito.ArgumentCaptor.forClass(cn.novel.yonren.domain.novel.model.valobj.LlmCall.class);
        when(gateway.complete(any(), callCaptor.capture()))
                .thenReturn("{\"profiles\":[{\"displayName\":\"苏尘\",\"want\":\"争夺内门名额\",\"expressionBoundary\":\"筑基初期修士言行沉稳\"}]}");
        var designer = new CharacterDecisionDesignService();
        ReflectionTestUtils.setField(designer, "gateway", gateway);

        var story = StoryContextEntity.builder().theme("玄幻修真").style("冷峻克制").protagonist("苏尘").build();
        var stage = StageBlueprintEntity.builder().stageNo(2).startChapter(21).endChapter(50)
                .stageGoal("筑基后闯入内门秘境").build();
        var summaries = List.of(
                ChapterSummaryEntity.builder().chapterNo(19).title("引气")
                        .timePoint("太初历371年秋").cultivationRealm("炼气圆满")
                        .summary("苏尘集齐筑基丹药材。").build(),
                ChapterSummaryEntity.builder().chapterNo(20).title("破境")
                        .timePoint("太初历371年冬").cultivationRealm("筑基初期")
                        .summary("苏尘于洞府成功筑基，气海化液。")
                        .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                                .currentTime("太初历371年冬").currentPlace("青云宗后山洞府")
                                .characterSnapshots(List.of(ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder()
                                        .name("苏尘").state("初入筑基初期，灵压稳固").build()))
                                .build())
                        .build());
        var oldTarget = CharacterDecisionProfileService.adoptAuto(null, List.of(
                new CharacterDecisionProfile("苏尘", false, "攒灵石买筑基丹", "求长生", "怕外门打压", "安全第一",
                        "不与筑基冲突", "资质差", "隐忍", "炼气三层低阶外门弟子，对高阶修士低眉顺眼")), 1).profiles();

        var result = designer.refresh(new StoryVO.Module(), story, summaries, stage, oldTarget, 21);
        assertEquals("REFRESHED", result.diagnostic());
        assertEquals(1, result.profiles().size());
        assertEquals("筑基初期修士言行沉稳", result.profiles().get(0).expressionBoundary());
        String sentPrompt = callCaptor.getValue().getUserPrompt();
        assertTrue(sentPrompt.contains("太初历371年冬"), "刷新提示词应包含最新时序锚");
        assertTrue(sentPrompt.contains("筑基初期"), "刷新提示词应包含最新境界");
        assertTrue(sentPrompt.contains("青云宗后山洞府"), "刷新提示词应包含最新状态快照");
        assertTrue(sentPrompt.contains("筑基后闯入内门秘境"), "刷新提示词应包含当前阶段目标");
        assertTrue(sentPrompt.contains("炼气三层低阶外门弟子"), "刷新提示词应包含旧阶段卡内容");

        // 普通运行时异常 fail-soft 返回空列表，不阻断主流程
        var failingGateway = mock(LlmGateway.class);
        when(failingGateway.complete(any(), any())).thenThrow(new IllegalStateException("timeout"));
        ReflectionTestUtils.setField(designer, "gateway", failingGateway);
        var failed = designer.refresh(new StoryVO.Module(), story, summaries, stage, oldTarget, 21);
        assertTrue(failed.profiles().isEmpty());
        assertTrue(failed.diagnostic().startsWith("REFRESH_CALL_FAILED:"));
    }
}
