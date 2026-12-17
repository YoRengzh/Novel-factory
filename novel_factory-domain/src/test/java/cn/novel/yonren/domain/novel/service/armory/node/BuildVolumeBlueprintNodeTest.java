package cn.novel.yonren.domain.novel.service.armory.node;

import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmInvokeService;
import cn.novel.yonren.domain.novel.service.armory.memory.RollingOutlineService;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import cn.novel.yonren.types.enums.PromptScene;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.mockito.Spy;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BuildVolumeBlueprintNodeTest {
    private static final String GOAL = """
            【第一卷·旧城】（1—210章｜2002年—2016年夏）
            第1–45章（2002年—2008年｜4岁至小学中期）：留下第一份证据。
            第46–210章（2009年—2016年）：重访旧城。
            【第2卷：远行】(第211–420章，成年篇)
            第211–420章 2017年：来到新城。
            """;

    @Mock private LlmInvokeService llmInvokeService;
    @Mock private StoryMemoryService storyMemoryService;
    @Spy private RollingOutlineService rollingOutlineService = new RollingOutlineService();
    @InjectMocks private BuildVolumeBlueprintNode node;

    @BeforeEach
    void setup() {
        MockitoAnnotations.openMocks(this);
    }

    @Test
    void authoredVolumeIsLockedAt210EvenForOneChapterBatch() {
        mockVolume();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().chapterOffset(0).build();
        node.prepareVolume(command(1), ctx);

        var volume = ctx.getCurrentVolume();
        assertEquals(1, volume.getStartChapter());
        assertEquals(210, volume.getEndChapter());
        assertEquals("旧城", volume.getTitle());
        String prompt = capturedPrompt();
        assertTrue(prompt.contains("有效章区间固定为第 1-210 章"));
        assertTrue(prompt.contains("\"endChapter\":210"));
        assertTrue(prompt.contains("第 1-45 章（45 章）"));
        assertTrue(prompt.contains("2002年—2008年｜4岁至小学中期"));
        assertFalse(prompt.contains("来到新城"));
    }

    @Test
    void fullBookCapWinsInPromptAndPersistableBlueprint() {
        mockVolume();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().chapterOffset(0).maxChapterCount(180).build();
        node.prepareVolume(command(1), ctx);

        assertEquals(180, ctx.getCurrentVolume().getEndChapter());
        String prompt = capturedPrompt();
        assertTrue(prompt.contains("第 46-180 章（135 章）"));
        assertTrue(prompt.contains("\"endChapter\":180"));
        assertTrue(prompt.contains("本卷即全书末卷"));
        assertFalse(prompt.contains("endChapter 固定为 210"));
    }

    @Test
    void reusesCorrectedExistingVolumeBeforeItsRealEnd() {
        var old = oldVolume();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().chapterOffset(100).volumes(List.of(old)).build();
        node.prepareVolume(command(1), ctx);

        assertSame(old, ctx.getCurrentVolume());
        assertEquals(1, old.getStartChapter());
        assertEquals(210, old.getEndChapter());
        assertNull(rollingOutlineService.volumeAt(ctx.getVolumes(), 211));
        verifyNoInteractions(llmInvokeService);
    }

    @Test
    void crossVolumePreservesAlreadyWrittenChaptersDespiteOldWrongBoundary() {
        mockVolume();
        var old = oldVolume();
        var obsolete = VolumeBlueprintEntity.builder().volumeNo(2).startChapter(301).endChapter(600).build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().chapterOffset(240).volumes(List.of(old, obsolete)).build();
        node.prepareVolume(command(1), ctx);

        assertEquals(2, ctx.getVolumes().size());
        assertSame(old, rollingOutlineService.volumeAt(ctx.getVolumes(), 240));
        assertEquals(240, old.getEndChapter());
        assertEquals(1, old.getStartChapter());
        assertEquals(2, ctx.getCurrentVolume().getVolumeNo());
        assertEquals(241, ctx.getCurrentVolume().getStartChapter());
        assertEquals(420, ctx.getCurrentVolume().getEndChapter());
        assertTrue(capturedPrompt().contains("有效章区间固定为第 241-420 章"));
    }

    @Test
    void crossVolumeBatchStillAnchorsItsFirstChapterInTheFirstVolume() {
        mockVolume();
        var old = oldVolume();
        var ctx = DefaultArmoryFactory.DynamicContext.builder().chapterOffset(208).volumes(List.of(old)).build();
        node.prepareVolume(command(5), ctx);

        assertEquals(2, ctx.getVolumes().size());
        assertSame(old, ctx.getCurrentVolume());
        assertEquals(210, old.getEndChapter());
        assertEquals(211, ctx.getVolumes().get(1).getStartChapter());
    }

    private void mockVolume() {
        when(llmInvokeService.invoke(any(), eq(PromptScene.VOLUME_BLUEPRINT), any(), anyString(), any()))
                .thenReturn("{\"volumeNo\":9,\"startChapter\":99,\"endChapter\":300,\"title\":\"模型卷名\"}");
    }

    private String capturedPrompt() {
        var captor = ArgumentCaptor.forClass(String.class);
        verify(llmInvokeService).invoke(any(), eq(PromptScene.VOLUME_BLUEPRINT), any(), captor.capture(), any());
        return captor.getValue();
    }

    private static VolumeBlueprintEntity oldVolume() {
        return VolumeBlueprintEntity.builder().volumeNo(1).title("旧版卷").startChapter(1).endChapter(300).build();
    }

    private static ArmoryCommandEntity command(int count) {
        return ArmoryCommandEntity.builder().storyContextEntity(StoryContextEntity.builder()
                .chapterGoal(GOAL).outline("主角验证证据并找回故人。 ").chapterCount(count).build()).build();
    }
}
