package cn.novel.yonren.domain.novel.service.armory.plan;

import static cn.novel.yonren.domain.novel.service.armory.memory.FactAuthorityFixtures.observedState;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.plan.FactReference;
import cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FactReferenceSourceTest {
    @Test
    void evidenceWindowRequiresUniqueQuoteAndStaysWithinTheParagraph() {
        assertEquals("她收起纸条，说好明日再来。", FactReferenceSource.uniqueWindow(
                "昨天的事。\n她收起纸条，说好明日再来。\n第二天。", "明日再来"));
        assertNull(FactReferenceSource.uniqueWindow("她答应了。\n她答应了。", "她答应了"));
        assertNull(FactReferenceSource.uniqueWindow("她没答应。", "她已答应"));
        assertEquals("她听见“咔嗒”一声。", FactReferenceSource.uniqueWindow(
                "前文。\n她听见“咔嗒”一声。\n后文。", "听见‘咔嗒’一声"));
        assertEquals("“……稍后再来。”", FactReferenceSource.uniqueWindow("“……稍后再来。”", "“稍后再来。”"));
        assertNull(FactReferenceSource.uniqueWindow("她有两件。", "她有三件。"));
        assertNull(FactReferenceSource.uniqueWindow("她有两件。", "。"));
        assertNull(FactReferenceSource.uniqueWindow("她的声音忽然停下。", "她的……停下。"));
        assertNull(FactReferenceSource.uniqueWindow("“说 过”。\n“说  过”。", "‘说过’"));
    }

    private final Path story = Path.of("synthetic-story");

    private ChapterSummaryEntity summary(int no, String hash, String state, String evidence) {
        return ChapterSummaryEntity.builder().chapterNo(no).manuscriptHash(hash)
                .characterStates(List.of(observedState("甲", state, evidence, evidence + "。"))).build();
    }

    @Test
    void legacySummaryCannotPromoteANarratorsReportEvenWithUniqueUnquotedEvidence() throws Exception {
        var repository = mock(IStoryRepository.class);
        var chapter = new ChapterContentEntity(1, "来信", "甲听说乙已交款。");
        when(repository.readChapter(story, 1)).thenReturn(chapter);
        var old = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ChapterManuscript.of(chapter).hash())
                .characterStates(List.of(new ChapterSummaryEntity.StateEntry("乙", "交款完成", "乙已交款"))).build();
        assertTrue(FactReferenceSource.select(List.of(old), 2, repository, story, 12).isEmpty());
    }

    @Test
    void suppliesExactFormalReferenceWithoutModelOrFutureFacts() throws Exception {
        var repository = mock(IStoryRepository.class);
        var chapter = ChapterContentEntity.builder().chapterNo(1).title("信件").content("甲收到旧信。").build();
        var hash = ChapterManuscript.of(chapter).hash();
        when(repository.readChapter(story, 1)).thenReturn(chapter);
        var references = FactReferenceSource.select(List.of(summary(1, hash, "已收信", "甲收到旧信"),
                summary(3, "future", "已毁信", "甲毁信")), 3, repository, story, 12);
        assertEquals(1, references.size());
        assertEquals(hash, references.get(0).manuscriptHash());
        assertEquals("已收信", references.get(0).status());
        assertTrue(FactReferenceSource.render(references).contains(hash));
        verify(repository, never()).readChapter(story, 3);
    }

    @Test
    void latestUnknownVersionDoesNotFallBackToObsoleteState() throws Exception {
        var repository = mock(IStoryRepository.class);
        var chapter = ChapterContentEntity.builder().chapterNo(1).title("信件").content("甲收到旧信。").build();
        var references = FactReferenceSource.select(List.of(
                summary(1, ChapterManuscript.of(chapter).hash(), "已收信", "甲收到旧信"),
                summary(2, null, "已毁信", "甲毁信")), 3, repository, story, 12);
        assertTrue(references.isEmpty());
        verifyNoInteractions(repository);
    }

    @Test
    void rejectsChangedBodyOrInventedEvidenceAndRespectsBudgetCount() throws Exception {
        var repository = mock(IStoryRepository.class);
        var chapter = ChapterContentEntity.builder().chapterNo(1).title("信件").content("甲收到旧信。").build();
        when(repository.readChapter(story, 1)).thenReturn(chapter);
        assertTrue(FactReferenceSource.select(List.of(summary(1, "old-hash", "已收信", "甲收到旧信")),
                2, repository, story, 12).isEmpty());
        assertTrue(FactReferenceSource.select(List.of(summary(1, ChapterManuscript.of(chapter).hash(),
                "已收信", "正文无此引文")), 2, repository, story, 12).isEmpty());
        assertTrue(FactReferenceSource.select(List.of(summary(1, "h", "状态", "依据")),
                2, repository, story, 0).isEmpty());
    }

    @Test
    void writerVerificationRequiresExactCurrentLedgerAndManuscriptAndReadsOnlyLinkedChapters() throws Exception {
        var repository = mock(IStoryRepository.class);
        var chapter = ChapterContentEntity.builder().chapterNo(1).title("信件").content("甲收到旧信。").build();
        var hash = ChapterManuscript.of(chapter).hash();
        when(repository.readChapter(story, 1)).thenReturn(chapter);
        FactReference exact = new FactReference("CHARACTER", 1, hash, "甲", "已收信", "甲收到旧信");
        FactReference mismatch = new FactReference("CHARACTER", 1, hash, "甲", "已读过旧信", "甲收到旧信");
        FactReference bare = FactReference.fromText("甲读过旧信");
        var scene = new ScenePlan("1", List.of("甲"), "查看旧信", null, List.of(mismatch, bare), "辨识旧信",
                "静场", null, null, null, new SceneCausality(null, null, null, List.of(exact)));
        var plan = ChapterPlanItemEntity.builder().schemaVersion(2).scenes(List.of(scene)).build();
        var unrelated = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(hash)
                .itemStates(List.of(new ChapterSummaryEntity.StateEntry("钱袋", "已封存", "封存钱袋"))).build();

        assertEquals(Set.of(exact), FactReferenceSource.verifyForWriting(plan,
                List.of(summary(1, hash, "已收信", "甲收到旧信"), unrelated), 3, repository, story));
        verify(repository).readChapter(story, 1);
        verifyNoMoreInteractions(repository);
        clearInvocations(repository);

        assertTrue(FactReferenceSource.verifyForWriting(plan, List.of(summary(1, hash, "已收信", "甲收到旧信"),
                summary(2, null, "已毁信", "甲毁信")), 3, repository, story).isEmpty(),
                "最新账本版本仍待核验，不能回退到已过时的状态");
        verifyNoInteractions(repository);
    }

    @Test
    void hydrateForWritingCompletesShortRefsAndAutoBindsCastWithoutMutatingOriginalPlan() throws Exception {
        var repository = mock(IStoryRepository.class);
        var chapter = ChapterContentEntity.builder().chapterNo(1).title("信件").content("甲收到旧信。甲攥着木牌。旧木牌的边角还在滴水。").build();
        var hash = ChapterManuscript.of(chapter).hash();
        when(repository.readChapter(story, 1)).thenReturn(chapter);

        var summary1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(hash)
                .characterStates(List.of(observedState("甲", "已收信", "甲收到旧信", chapter.getContent())))
                .itemStates(List.of(observedState("旧木牌", "在甲手中", "甲攥着木牌", chapter.getContent())))
                .build();
        // 简写引用（仅填 ledger/subject/status，无 hash/evidence）+ 伪造状态引用
        FactReference shortValidItem = new FactReference("ITEM", null, null, "旧木牌", "在甲手中", null);
        FactReference inventedItem = new FactReference("ITEM", null, null, "旧木牌", "已烧毁", null);
        String subtext = "内心｜甲｜先核对刻痕，再决定是否开口";
        var sceneWithShortConstraint = new ScenePlan("s-1", List.of("甲"), "检查木牌", null, List.of(),
                "核对无误", "检查", null, null, null,
                new SceneCausality(null, null, null, List.of(shortValidItem, inventedItem)), subtext);
        var plan = ChapterPlanItemEntity.builder().chapterNo(2).schemaVersion(2)
                .scenes(List.of(sceneWithShortConstraint)).chapterPayoff("核对无误").build();

        var hydrated = FactReferenceSource.hydrateForWriting(plan, List.of(summary1), 2, repository, story);

        assertNotSame(plan, hydrated.resolvedItem());
        assertEquals("核对无误", hydrated.resolvedItem().getChapterPayoff());
        // 原始 plan 保持不变，不破坏 planHash
        assertTrue(plan.getScenes().get(0).entryStates().isEmpty(), "原计划 entryStates 不得被原地修改");
        assertEquals(2, plan.getScenes().get(0).causality().constraints().size());

        // 简写有效引用被确定性补全 6 字段，伪造状态被剔除，且在场人物“甲”自动绑定进 entryStates
        var resolvedScene = hydrated.resolvedItem().getScenes().get(0);
        assertNotSame(sceneWithShortConstraint, resolvedScene);
        assertEquals(subtext, resolvedScene.subtext(), "水化重建场景不能丢失戏底");
        assertEquals(1, resolvedScene.entryStates().size());
        assertEquals("甲", resolvedScene.entryStates().get(0).subject());
        assertEquals(hash, resolvedScene.entryStates().get(0).manuscriptHash());
        assertEquals(1, resolvedScene.causality().constraints().size());
        assertEquals("旧木牌", resolvedScene.causality().constraints().get(0).subject());
        assertEquals(hash, resolvedScene.causality().constraints().get(0).manuscriptHash());
        assertEquals(2, hydrated.verifiedReferences().size());

        var reviewer = FactReferenceSource.planReviewer(List.of(summary1), 2, repository, story);
        assertTrue(FactReferenceSource.unsupportedPremise(List.of(plan), reviewer).contains("s-1"));
        var byChapter = new FactReference("ITEM", 1, null, "旧木牌", null, null);
        var scene = new ScenePlan("s-2", List.of("甲"), "核查来源", null, List.of(inventedItem),
                "确认来历", "核对", null, null, null,
                new SceneCausality(null, null, null, List.of(byChapter)), null);
        var candidate = ChapterPlanItemEntity.builder().chapterNo(2).schemaVersion(2).scenes(List.of(scene)).build();
        assertNull(FactReferenceSource.unsupportedPremise(List.of(candidate), reviewer),
                "目录章号能定位原文，选填入场状态不可核实不应阻塞");
        assertTrue(FactReferenceSource.unsupportedPremise(List.of(candidate),
                FactReferenceSource.planReviewer(List.of(summary1), 1, repository, story)).contains("s-2"));
        String catalog = FactReferenceSource.renderCompactCatalog(
                FactReferenceSource.select(List.of(summary1), 2, repository, story, 10), 10);
        assertTrue(catalog.contains("【可引用事实目录】"));
        assertTrue(catalog.contains("[CHARACTER] 甲：已收信（第1章）"));
        assertFalse(catalog.contains(hash), "紧凑目录不应泄露完整 hash");
    }

    @Test
    void parsesTrailingChapterNoteInEntryStateStatusWithoutRelaxingVerification() throws Exception {
        var repository = mock(IStoryRepository.class);
        var story = Path.of("story");
        var ch1 = ChapterContentEntity.builder().chapterNo(1).title("立账").content("工资信封未拆封，被收回抽屉。").build();
        var hash1 = ChapterManuscript.of(ch1).hash();
        when(repository.readChapter(story, 1)).thenReturn(ch1);

        var summary1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(hash1)
                .itemStates(List.of(observedState("工资信封", "未拆封，被收回抽屉", "工资信封未拆封，被收回抽屉。", ch1.getContent())))
                .build();

        FactReference withTrailingChapter = new FactReference("ITEM", null, null, "工资信封", "未拆封，被收回抽屉（第1章）", null);
        FactReference wrongChapter = new FactReference("ITEM", null, null, "工资信封", "未拆封，被收回抽屉（第2章）", null);
        var scene = new ScenePlan("s-1", List.of(), "核对信封", null,
                List.of(withTrailingChapter, wrongChapter), "确认状态", "核对", null, null, null, null, null);
        var plan = ChapterPlanItemEntity.builder().chapterNo(2).schemaVersion(2).scenes(List.of(scene)).build();

        var hydrated = FactReferenceSource.planReviewer(List.of(summary1), 2, repository, story).apply(plan);
        assertEquals(1, hydrated.verifiedReferences().size(), "合法的（第1章）尾注应提取章号并核验通过，伪造（第2章）必须拦截");
        FactReference verified = hydrated.verifiedReferences().iterator().next();
        assertEquals(1, verified.chapterNo());
        assertEquals(hash1, verified.manuscriptHash());
        assertEquals("未拆封，被收回抽屉", verified.status());
    }

    @Test
    void shortCodeCatalogSelectionResolvesAndExpandsWithoutDrift() throws Exception {
        var repository = mock(IStoryRepository.class);
        var ch1 = ChapterContentEntity.builder().chapterNo(1).title("立账")
                .content("甲收到旧信。乙将铜钥匙锁进抽屉。").build();
        var hash1 = ChapterManuscript.of(ch1).hash();
        when(repository.readChapter(story, 1)).thenReturn(ch1);

        var summary1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(hash1)
                .characterStates(List.of(observedState("甲", "已收信", "甲收到旧信", ch1.getContent())))
                .itemStates(List.of(observedState("铜钥匙", "锁进抽屉", "乙将铜钥匙锁进抽屉", ch1.getContent())))
                .build();
        var selected = FactReferenceSource.select(List.of(summary1), 2, repository, story, FactReferenceSource.COMPACT_CATALOG_LIMIT);
        String catalog = FactReferenceSource.renderCompactCatalog(selected, FactReferenceSource.COMPACT_CATALOG_LIMIT);
        assertTrue(catalog.contains("- F1 [CHARACTER] 甲：已收信（第1章）"));
        assertTrue(catalog.contains("- F2 [ITEM] 铜钥匙：锁进抽屉（第1章）"));

        String rawPlanJson = """
                {"chapters":[
                  {"chapterNo":2,"schemaVersion":2,"title":"第二章","goal":"核对","endingHook":"余波","chapterType":"normal",
                   "scenes":[{"id":"s-2-1","characters":["甲"],"intention":"查看抽屉","resistance":"上锁",
                              "entryStates":["F1","F99",{"subject":"F1","status":"伪造状态"}],
                              "outcome":"确认钥匙在","function":"推进","milestoneRefs":[],
                              "causality":{"constraints":["F2"],"steps":[{"actor":"甲","action":"试钥匙"}]}}]},
                  {"chapterNo":3,"schemaVersion":2,"title":"第三章","goal":"取件","endingHook":"转折","chapterType":"normal",
                   "scenes":[{"id":"s-3-1","characters":["甲"],"intention":"凭信行事","resistance":"疑虑",
                              "entryStates":["f1"],"outcome":"动身","function":"推进","milestoneRefs":[],
                              "causality":{"constraints":["F2"],"steps":[{"actor":"甲","action":"带走信件"}]}}]}
                ]}
                """;
        var parsed = ChapterPlanChecks.parseLenient(rawPlanJson);
        assertNotNull(parsed);
        var chapters = parsed.getChapters();

        var reviewer = FactReferenceSource.planReviewer(List.of(summary1), 2, repository, story);
        assertNull(FactReferenceSource.unsupportedPremise(chapters, reviewer), "合法短号约束 F2 应通过前情校验");
        var hydratedCh2 = reviewer.apply(chapters.get(0));
        assertEquals(2, hydratedCh2.verifiedReferences().size(), "仅 F1 与 F2 合法，F99 和伪造状态必须拦截");
        assertEquals(1, hydratedCh2.resolvedItem().getScenes().get(0).entryStates().size());
        assertEquals("甲", hydratedCh2.resolvedItem().getScenes().get(0).entryStates().get(0).subject());
        assertEquals(hash1, hydratedCh2.resolvedItem().getScenes().get(0).entryStates().get(0).manuscriptHash());

        // 落盘前按起点快照展开短号，消除跨章漂移
        FactReferenceSource.expandShortCodes(chapters, List.of(summary1), 2, repository, story);
        var ch2Scene = chapters.get(0).getScenes().get(0);
        assertEquals(2, ch2Scene.entryStates().size(), "越界短号 F99 应从 entryStates 剔除，非短号对象原样保留");
        assertEquals("CHARACTER", ch2Scene.entryStates().get(0).ledger());
        assertEquals(hash1, ch2Scene.entryStates().get(0).manuscriptHash());
        assertEquals("ITEM", ch2Scene.causality().constraints().get(0).ledger());
        assertEquals("铜钥匙", ch2Scene.causality().constraints().get(0).subject());

        // 新增第 2 章把新状态顶到目录 F1 后，第 3 章已展开的引用仍精准对应第 1 章的甲与铜钥匙
        var ch2 = ChapterContentEntity.builder().chapterNo(2).title("插曲")
                .content("丙赶到镇口。").build();
        var hash2 = ChapterManuscript.of(ch2).hash();
        when(repository.readChapter(story, 2)).thenReturn(ch2);
        var summary2 = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(hash2)
                .characterStates(List.of(observedState("丙", "已到镇口", "丙赶到镇口", ch2.getContent())))
                .build();
        var ch3Hydrated = FactReferenceSource.hydrateForWriting(
                chapters.get(1), List.of(summary1, summary2), 3, repository, story);
        var ch3Scene = ch3Hydrated.resolvedItem().getScenes().get(0);
        assertEquals("甲", ch3Scene.entryStates().get(0).subject(), "已展开短号不应因新增第2章而漂移到丙");
        assertEquals("铜钥匙", ch3Scene.causality().constraints().get(0).subject());
    }
}
