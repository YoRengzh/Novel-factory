package cn.novel.yonren.domain.novel.service.armory.prompt.reference;

import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.prompt.ReferenceIndexEntry;
import cn.novel.yonren.domain.novel.service.armory.prompt.PromptRuleFileLoader;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 索引加载测试：classpath 单层扫描、头部解析、缓存与 genres/styles 排除
 */
class ReferenceIndexLoaderTest {

    @TempDir
    Path temp;
    private final ReferenceIndexLoader loader = new ReferenceIndexLoader();

    @BeforeEach
    void isolateState() {
        loader.overrideUserReferencesDirForTest(temp.resolve("references"));
        loader.setSourcePolicy(new ReferenceSourcePolicy(temp.resolve("state.json")));
    }

    @Test
    void index_containsReferencesRootFiles() {
        List<String> fileNames = loader.getIndex().stream()
                .map(ReferenceIndexEntry::getFileName)
                .collect(Collectors.toList());
        // references 根下的写作资料入索引；ainovel-cli/Go 工程设计文档不属于 Java 运行时资料
        // 58 → 50 → 47 → 46：删旧世代资料、归档运营资料、删空转骨架与节拍层
        assertEquals(46, fileNames.size());
        assertTrue(fileNames.containsAll(List.of(
                "chapter-guide",
                "character-template", "content-expansion", "dialogue-writing",
                "differentiation", "longform-planning", "outline-template", "quality-checklist",
                "action-scenes", "emotion-curve", "foreshadowing", "genre-flow-tactics",
                "opening-design",
                "pacing-control", "restrained-emotion", "scene-writing",
                "transitions", "trope-usage",
                "transmigration-transition", "de-ai-principles",
                "cross-chapter-tables",
                "villain-design", "worldbuilding",
                "seed-atoms-fantasy", "seed-atoms-romance",
                "exemplar-battle", "exemplar-breakthrough", "exemplar-emotion",
                "human-texture-rhythm", "emotion-display-dialogue", "opening-hooks-goldfinger",
                "register-discipline",
                "plot-structure-three-act", "plot-structure-heros-journey", "plot-structure-mystery",
                "plot-structure-romance",
                "plot-structure-multiline", "plot-structure-short", "plot-structure-five-act",
                "plot-structure-kishotenketsu", "plot-structure-circular", "plot-structure-network",
                "plot-structure-fragmented", "plot-structure-frame", "plot-structure-seven-point",
                "plot-structure-story-circle")));
        assertTrue(fileNames.stream().noneMatch(n -> n.startsWith("design-")));
    }

    @Test
    void bundledCatalogBuildsBlockSnapshotAgainstShippedPolicy() {
        var files = mock(PromptRuleFileLoader.class);
        when(files.load(anyString())).thenAnswer(invocation ->
                new ClassPathResource("assets/" + invocation.getArgument(0, String.class))
                        .getContentAsString(StandardCharsets.UTF_8));
        var embedding = new ReferenceTestFixtures.Embedding();
        var store = new ReferenceTestFixtures.Store();
        var indexer = new ReferenceBlockIndexer(loader, files, new ReferenceAtomBuilder(), new ReferenceChunker(),
                embedding, store);

        var snapshot = indexer.loadSnapshot(embedding.session(new StoryVO.Module()));

        assertEquals(loader.getAllIndex().stream().map(ReferenceIndexEntry::getFileName).collect(Collectors.toSet()),
                snapshot.atoms().stream().map(ReferenceAtom::docId).collect(Collectors.toSet()));
        assertEquals(0, embedding.calls);
        assertEquals(0, store.writes);
    }

    @Test
    void index_excludesGenresAndStyles() {
        List<String> fileNames = loader.getIndex().stream()
                .map(ReferenceIndexEntry::getFileName)
                .collect(Collectors.toList());
        // 单层通配不扫入 genres 子目录、styles 目录与 rules 目录（确定性规则不走动态选择，防双路重复注入）
        assertTrue(fileNames.stream().noneMatch(n ->
                n.equals("arc-templates") || n.equals("style-references") || n.equals("default")
                        || n.equals("anti-ai-tone") || n.equals("plot-structures") || n.equals("hook-techniques")));
    }

    @Test
    void index_entryFieldsParsed() {
        ReferenceIndexEntry entry = byName("dialogue-writing");
        assertEquals("references/dialogue-writing.md", entry.getRelativePath());
        assertNotNull(entry.getTitle());
        assertTrue(entry.getDigest().contains("对话"));
    }

    @Test
    void index_everyEntryHasUsableTitleAndDigest() {
        // 回归守卫：动态索引是 LLM 选资料的唯一依据。标题是占位符、或摘要为空/以代码块开头，
        // 都会让选择器拿到无意义信号。此前对"哪些文件能被选准"没有任何断言，问题长期未被发现
        List<ReferenceIndexEntry> entries = loader.getIndex();
        assertTrue(entries.size() > 40);
        for (ReferenceIndexEntry entry : entries) {
            assertTrue(entry.getTitle() != null && !entry.getTitle().isBlank()
                            && !entry.getTitle().contains("[X]"),
                    entry.getFileName() + " 的标题是占位符或为空：" + entry.getTitle());
            assertTrue(entry.getDigest() != null && !entry.getDigest().isBlank(),
                    entry.getFileName() + " 缺少首段简介（一级标题后直接是子标题），选择器拿不到用途信号");
            assertFalse(entry.getDigest().startsWith("```"),
                    entry.getFileName() + " 的摘要以代码块开头，不是用途说明：" + entry.getDigest());
        }
    }

    @Test
    void index_sortedByFileName() {
        List<String> fileNames = loader.getIndex().stream()
                .map(ReferenceIndexEntry::getFileName)
                .collect(Collectors.toList());
        assertEquals(fileNames.stream().sorted().collect(Collectors.toList()), fileNames);
    }

    @Test
    void index_cachedAcrossCalls() {
        assertSame(loader.getIndex(), loader.getIndex());
    }

    @Test
    void indexSnapshotsCannotBeMutatedThroughListOrEntrySetters() {
        assertThrows(UnsupportedOperationException.class, () -> loader.getIndex().clear());
        assertThrows(UnsupportedOperationException.class, () -> loader.getAllIndex().clear());
        ReferenceIndexEntry entry = byName("dialogue-writing");
        assertThrows(UnsupportedOperationException.class, () -> entry.setTitle("污染标题"));
        assertThrows(UnsupportedOperationException.class, () -> entry.setFileName("wrong"));
        assertEquals("dialogue-writing", byName("dialogue-writing").getFileName());
    }

    @Test
    void fullBodyChangeInvalidatesVersionWithoutMetadataChange() throws Exception {
        Path dir = temp.resolve("references");
        Files.createDirectories(dir);
        Path file = dir.resolve("my-source.md");
        Files.writeString(file, "# 同一标题\n\n同一简介\n\n## 内容\n旧正文");
        loader.refresh();
        String firstVersion = loader.corpusVersion();
        ReferenceIndexEntry original = byName("my-source");

        Files.writeString(file, "# 同一标题\n\n同一简介\n\n## 内容\n新正文");
        loader.refresh();
        assertEquals(original, byName("my-source"));
        assertNotEquals(firstVersion, loader.corpusVersion());
    }

    @Test
    void disabledFileStaysInAllIndexAndDisabledAfterEditDeleteAndRestart() throws Exception {
        Path dir = temp.resolve("references");
        Files.createDirectories(dir);
        Path file = dir.resolve("my-source.md");
        Files.writeString(file, "# 标题\n\n简介\n\n## 内容\n正文");
        loader.refresh();
        String enabledVersion = loader.corpusVersion();
        loader.sourcePolicy().setEnabled("my-source", false);
        assertFalse(loader.getIndex().stream().anyMatch(e -> e.getFileName().equals("my-source")));
        assertTrue(loader.getAllIndex().stream().anyMatch(e -> e.getFileName().equals("my-source")));
        assertNotEquals(enabledVersion, loader.corpusVersion());

        Files.writeString(file, "# 标题\n\n简介\n\n## 内容\n改写后仍停用");
        loader.refresh();
        assertFalse(loader.sourcePolicy().isEnabled("my-source"));
        Files.delete(file);
        loader.refresh();
        assertFalse(loader.getAllIndex().stream().anyMatch(e -> e.getFileName().equals("my-source")));

        var restarted = new ReferenceIndexLoader();
        restarted.overrideUserReferencesDirForTest(dir);
        restarted.setSourcePolicy(new ReferenceSourcePolicy(temp.resolve("state.json")));
        assertFalse(restarted.sourcePolicy().isEnabled("my-source"));
        assertEquals(loader.corpusVersion(), restarted.corpusVersion());
        Files.writeString(file, "# 重新导入\n\n正文");
        restarted.refresh();
        assertFalse(restarted.getIndex().stream().anyMatch(e -> e.getFileName().equals("my-source")));
    }

    private ReferenceIndexEntry byName(String fileName) {
        return loader.getIndex().stream()
                .filter(e -> e.getFileName().equals(fileName))
                .findFirst()
                .orElseThrow(() -> new AssertionError("索引中不存在: " + fileName));
    }

}
