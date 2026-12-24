package cn.novel.yonren.infrastructure.adapter.repository;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 小幕书 story-meta.json：模式固化、无上限可保存、旧格式补写一次模式且不改上限。 */
class StoryMetaModeRepositoryTest {

    @TempDir
    Path workspace;

    private final StoryRepository repository = new StoryRepository();

    @Test
    void miniArcModeIsPersistedWithoutChapterCapAndLaterCapCanBeEstablished() throws Exception {
        Path storyDir = workspace.resolve("20261222-story-0001");
        Files.createDirectories(storyDir);
        repository.writeStoryMeta(storyDir,
                new IStoryRepository.StoryMeta(0, "MINI_ARC"));

        var meta = repository.readStoryMeta(storyDir);
        assertEquals("MINI_ARC", meta.planningMode());
        assertEquals(0, meta.maxChapterCount());

        // 之后首次确立上限：保留已有模式，写入新上限
        repository.writeStoryMeta(storyDir,
                new IStoryRepository.StoryMeta(120, "LEGACY"));
        meta = repository.readStoryMeta(storyDir);
        assertEquals("MINI_ARC", meta.planningMode(), "模式固化后后续请求不得切换");
        assertEquals(120, meta.maxChapterCount());

        // 已有正上限后再次调用保持 sticky cap
        repository.writeStoryMeta(storyDir,
                new IStoryRepository.StoryMeta(300, "LEGACY"));
        meta = repository.readStoryMeta(storyDir);
        assertEquals("MINI_ARC", meta.planningMode());
        assertEquals(120, meta.maxChapterCount());
    }

    @Test
    void legacyMetaWithoutModeClampsLegacyAndGetsModeBackfilledOnce() throws Exception {
        Path storyDir = workspace.resolve("20261222-story-0002");
        Files.createDirectories(storyDir);
        Path metaFile = storyDir.resolve(StorageKeys.STORY_META_FILE);
        Files.writeString(metaFile, "{\"maxChapterCount\":80}");

        var meta = repository.readStoryMeta(storyDir);
        assertEquals(80, meta.maxChapterCount());
        assertEquals(null, meta.planningMode());

        // 旧书 payload 缺模式，按 LEGACY 执行；若显式写入模式则仅补模式、不给旧书升级
        repository.writeStoryMeta(storyDir, new IStoryRepository.StoryMeta(0, "LEGACY"));
        meta = repository.readStoryMeta(storyDir);
        assertEquals("LEGACY", meta.planningMode());
        assertEquals(80, meta.maxChapterCount());
        assertTrue(Files.readString(metaFile).contains("LEGACY"));
    }
}
