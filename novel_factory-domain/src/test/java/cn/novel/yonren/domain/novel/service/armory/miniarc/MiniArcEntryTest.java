package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.framework.StrategyHandler;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.aggregate.StoryGenerateResultAggregate;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.entity.StyleStatEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot;
import cn.novel.yonren.domain.novel.model.valobj.work.PlanningMode;
import cn.novel.yonren.domain.novel.service.armory.StoryGenerateService;
import cn.novel.yonren.domain.novel.service.armory.character.CharacterProfilePlanningService;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ConsistencyIndexService;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowScheduleService;
import cn.novel.yonren.domain.novel.service.armory.node.BuildChapterPlanPromptNode;
import cn.novel.yonren.domain.novel.service.armory.node.BuildStageBlueprintNode;
import cn.novel.yonren.domain.novel.service.armory.node.BuildVolumeBlueprintNode;
import cn.novel.yonren.domain.novel.service.armory.node.CallChapterPlanLlmNode;
import cn.novel.yonren.domain.novel.service.armory.node.EnsureCharacterDecisionProfilesNode;
import cn.novel.yonren.domain.novel.service.armory.node.GenerateMiniArcNode;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 小幕入口与模式固化契约：未调用单章计划节点、默认新书/显式 LEGACY、缺元数据回落、续写忽略外部切换、上限剩一章。 */
class MiniArcEntryTest {

    @Test
    void newBooksDefaultToMiniArcAndCanExplicitlyUseLegacy() {
        StoryProperties props = new StoryProperties();
        assertEquals(PlanningMode.MINI_ARC, props.newBookPlanningMode());
        props.setNewBookPlanningMode("legacy");
        assertEquals(PlanningMode.LEGACY, props.newBookPlanningMode());
        props.setNewBookPlanningMode("unknown-mode");
        assertEquals(PlanningMode.LEGACY, props.newBookPlanningMode());
        assertTrue(PlanningMode.isMiniArc("MINI_ARC"));
        assertFalse(PlanningMode.isMiniArc(null));
        assertEquals(PlanningMode.LEGACY, PlanningMode.normalize(null));
    }

    @Test
    void miniArcRoutesFromContextPreparationDirectlyToGenerateMiniArcNodeWithoutChapterPlanNodes() throws Exception {
        var profiles = mock(CharacterProfilePlanningService.class);
        var node = new EnsureCharacterDecisionProfilesNode();
        ReflectionTestUtils.setField(node, "profiles", profiles);
        var volume = mock(BuildVolumeBlueprintNode.class);
        var miniArcNode = mock(GenerateMiniArcNode.class);
        ReflectionTestUtils.setField(node, "next", volume);
        ReflectionTestUtils.setField(node, "generateMiniArcNode", miniArcNode);
        when(miniArcNode.apply(any(), any())).thenReturn(StoryGenerateResultAggregate.builder().build());

        var command = ArmoryCommandEntity.builder()
                .storyContextEntity(StoryContextEntity.builder().theme("都市").chapterCount(3).build())
                .storyVO(new StoryVO()).build();
        var miniCtx = DefaultArmoryFactory.DynamicContext.builder()
                .planningMode(PlanningMode.MINI_ARC.name()).chapterOffset(0).build();
        node.doApply(command, miniCtx);

        verify(miniArcNode).apply(eq(command), eq(miniCtx));
        verify(volume, never()).apply(any(), any());
        var callNode = mock(CallChapterPlanLlmNode.class);
        verify(callNode, never()).apply(any(), any());

        var legacyCtx = DefaultArmoryFactory.DynamicContext.builder()
                .planningMode(PlanningMode.LEGACY.name()).chapterOffset(0).build();
        assertEquals(volume, node.get(command, legacyCtx));
        var stage = new BuildStageBlueprintNode();
        var volumeNode = new BuildVolumeBlueprintNode();
        ReflectionTestUtils.setField(volumeNode, "generateMiniArcNode", miniArcNode);
        ReflectionTestUtils.setField(volumeNode, "buildStageBlueprintNode", stage);
        assertEquals(miniArcNode, volumeNode.get(command, miniCtx));
        assertEquals(stage, volumeNode.get(command, legacyCtx));
    }

    @Test
    void storyGenerateServiceResolvesDefaultExplicitMissingMetaAndResumeOverride() throws Exception {
        // 1. 新书默认 MINI_ARC，显式 LEGACY 用 LEGACY
        StoryGenerateService service = new StoryGenerateService();
        var factory = mock(DefaultArmoryFactory.class);
        var repo = mock(IStoryRepository.class);
        ReflectionTestUtils.setField(service, "armoryFactory", factory);
        ReflectionTestUtils.setField(service, "storyRepository", repo);
        ReflectionTestUtils.setField(service, "chapterMemoryService", mock(ChapterMemoryService.class));
        ReflectionTestUtils.setField(service, "consistencyIndexService", new ConsistencyIndexService());
        ReflectionTestUtils.setField(service, "foreshadowScheduleService", new ForeshadowScheduleService());
        var props = new StoryProperties();
        ReflectionTestUtils.setField(service, "storyProperties", props);
        ReflectionTestUtils.setField(service, "chapterEditService",
                mock(cn.novel.yonren.domain.novel.service.armory.edit.ChapterEditService.class));

        StrategyHandler<ArmoryCommandEntity, DefaultArmoryFactory.DynamicContext, StoryGenerateResultAggregate> handler =
                mock(StrategyHandler.class);
        when(factory.armoryStrategyHandler()).thenReturn(handler);
        ArgumentCaptor<DefaultArmoryFactory.DynamicContext> captor =
                ArgumentCaptor.forClass(DefaultArmoryFactory.DynamicContext.class);
        when(handler.apply(any(), captor.capture())).thenReturn(StoryGenerateResultAggregate.builder().build());

        service.generate(command("legacy", 3), null);
        assertEquals("LEGACY", captor.getValue().getPlanningMode());

        service.generate(command(null, 3), null);
        assertEquals("MINI_ARC", captor.getAllValues().get(1).getPlanningMode());

        // 2. 续写缺 story-meta（无模式元数据）回落 LEGACY；即使请求外部指定 MINI_ARC 也按书籍已存模式
        String dirName = "20261223-story-0001";
        Path dir = Path.of("workspace", dirName);
        when(repo.resolveStoryDirectory(dirName)).thenReturn(dir);
        when(repo.readStoryMeta(dir)).thenReturn(null);
        when(repo.readStoryBible(dir)).thenReturn("");
        when(repo.readChapterSummaries(dir)).thenReturn(List.of(ChapterSummaryEntity.builder().chapterNo(1).build()));
        when(repo.readChapterNumbers(dir)).thenReturn(List.of(1));
        when(repo.readStyleStat(dir)).thenReturn(new StyleStatEntity());

        var resumeLegacy = command("MINI_ARC", 2);
        resumeLegacy.setResumeStoryDir(dirName);
        service.generate(resumeLegacy, null);
        assertEquals("LEGACY", captor.getAllValues().get(2).getPlanningMode());

        // 3. 已固化 MINI_ARC 续写忽略外部请求切 LEGACY
        when(repo.readStoryMeta(dir)).thenReturn(new IStoryRepository.StoryMeta(0, "MINI_ARC"));
        when(repo.readChapterSummaries(dir)).thenReturn(List.of(ChapterSummaryEntity.builder().chapterNo(1).build(),
                ChapterSummaryEntity.builder().chapterNo(2).build()));
        when(repo.readChapterNumbers(dir)).thenReturn(List.of(1, 2));
        var resumeMini = command("LEGACY", 5);
        resumeMini.setResumeStoryDir(dirName);
        resumeMini.setMaxChapterCount(3);
        service.generate(resumeMini, null);
        DefaultArmoryFactory.DynamicContext last = captor.getAllValues().get(3);
        assertEquals("MINI_ARC", last.getPlanningMode(), "续写必须使用书籍固化模式，忽略外部模式切换");
        assertEquals(1, resumeMini.getStoryContextEntity().getChapterCount(), "上限只剩一章时本批截断为一章");
        assertEquals(1, GenerateMiniArcNode.maxDeliverable(resumeMini.getStoryContextEntity(),
                last.getMaxChapterCount(), last.getChapterOffset() + resumeMini.getStoryContextEntity().getChapterCount(),
                3));
    }

    @Test
    void maxDeliverableStopsBeforeNextAuthorEffectiveBoundaryOnlyWhenBoundaryExists() {
        var entry = new StoryAuthoringSnapshot.Entry("e1", StoryAuthoringSnapshot.Kind.FACT, "身份",
                StoryAuthoringSnapshot.Operation.FUTURE_INTENT, null, "成为掌柜", "未来安排",
                null, null, null, 5, StoryAuthoringSnapshot.Status.INTENT);
        var story = StoryContextEntity.builder().chapterCount(10)
                .storyAuthoring(new StoryAuthoringSnapshot(3, "r", "h", 3, Map.of(), List.of(entry), "OFF", null))
                .build();
        // 第 2 章起写，下一作者条目第 5 章生效 → 本幕最多交付 3 章（第 2、3、4 章）
        assertEquals(3, GenerateMiniArcNode.maxDeliverable(story, null, 11, 2));
        // 第 5 章起写时该条目已生效，不再构成新的边界
        assertEquals(7, GenerateMiniArcNode.maxDeliverable(story, null, 11, 5));
        // 全书上限更紧时取全书剩余
        assertEquals(2, GenerateMiniArcNode.maxDeliverable(story, 6, 11, 5));
    }

    private static ArmoryCommandEntity command(String planningMode, int chapterCount) {
        return ArmoryCommandEntity.builder()
                .planningMode(planningMode)
                .storyContextEntity(StoryContextEntity.builder().theme("都市").style("写实")
                        .chapterCount(chapterCount).build())
                .storyVO(new StoryVO())
                .build();
    }
}
