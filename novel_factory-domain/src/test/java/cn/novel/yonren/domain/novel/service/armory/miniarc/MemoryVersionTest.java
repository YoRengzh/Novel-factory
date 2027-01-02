package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService.MiniArcVectorHit;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MemoryVersionTest {
    private final Path book = Path.of("branch");
    private final ChapterManuscript original = new ChapterManuscript(1, "甲", "旧约已履行。\n\n有效材料。");
    private final IStoryRepository repo = mock(IStoryRepository.class);

    private void checkBoth(HistoryManuscriptLookupService lookup, List<ChapterSummaryEntity> history,
                           List<MiniArcVectorHit> hits, boolean allow) {
        HybridMemoryRetriever.VectorPassageSearcher search = hits == null ? null : (q, n, k) -> hits;
        var idea = new MiniArcPlannerService.ArcIdea("", "远古往事", List.of());
        var pool = HybridMemoryRetriever.collectForSelection(history, lookup, idea, idea.conception(),
                8, List.of(), search);
        String plan = HybridMemoryRetriever.recallRemoteEvidenceForPlanning(history, lookup,
                idea.conception(), 8, 6, search, 420);
        assertEquals(allow ? 1 : 0, pool.stats().vectorVerifiedHits());
        assertEquals(allow, pool.candidates().stream().anyMatch(c -> c.vectorOnly() && c.text().contains("有效材料")));
        assertEquals(allow, plan.contains("有效材料"));
        assertFalse(plan.contains("旧约"));
    }

    @Test
    void checkActualDraftBeforeDedupAndRereadOnEdit() throws Exception {
        when(repo.readChapter(book, 1)).thenReturn(original.toChapter(),
                new ChapterManuscript(1,"乙",original.content()).toChapter(),
                new ChapterManuscript(1,"甲","同一段号。\n内容改变。").toChapter());
        when(repo.readChapter(book, 8)).thenReturn(new ChapterManuscript(8,"后","未来").toChapter());
        var lookup = HistoryManuscriptLookupService.load(repo, book, 9, null);
        var summary = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(original.hash()).build();
        var history = List.of(summary);
        var stale = List.of(new MiniArcVectorHit(1,1,1,1,null), new MiniArcVectorHit(1,1,1,1," "),
                new MiniArcVectorHit(1,1,1,1,"old"), new MiniArcVectorHit(1,0,2,1,original.hash()),
                new MiniArcVectorHit(1,2,1,1,original.hash()), new MiniArcVectorHit(1,1,4,1,original.hash()),
                new MiniArcVectorHit(1,1,1,Double.NaN,original.hash()),
                new MiniArcVectorHit(8,1,1,1,lookup.manuscriptHash(8)));
        checkBoth(lookup, history, stale, false);
        var mixed = new java.util.ArrayList<>(stale);
        mixed.add(new MiniArcVectorHit(1,2,2,.8,original.hash()));
        checkBoth(lookup, history, mixed, true);
        checkBoth(lookup, history, null, false);
        checkBoth(lookup, List.of(), mixed, false);
        summary.setManuscriptHash("conflict");
        checkBoth(lookup, history, mixed, false);
        summary.setManuscriptHash(null);
        checkBoth(lookup, history, mixed, true);
        summary.setManuscriptHash(original.hash());
        for (int edit=0; edit<2; edit++) {
            lookup.appendCommitted(repo, book, 1, 1, true);
            checkBoth(lookup, history, mixed, false);
        }
    }

    @Test
    void refreshFailureDeletionRollbackAndBranchIsolation() throws Exception {
        when(repo.readChapter(book, 1)).thenReturn(original.toChapter()).thenThrow(new IllegalStateException())
                .thenReturn(original.toChapter()).thenReturn(null);
        when(repo.readChapter(book, 2)).thenReturn(new ChapterManuscript(2,"后","后文").toChapter());
        var lookup = HistoryManuscriptLookupService.load(repo, book, 3, null);
        assertThrows(IllegalArgumentException.class, () -> lookup.appendCommitted(repo, Path.of("other"),1,2,true));
        lookup.discardFrom(2);
        assertEquals(1, lookup.cachedMaxChapter());
        assertNull(lookup.manuscriptHash(2));
        assertTrue(lookup.search("后文", 5, 500).isEmpty());
        for (int i=0; i<2; i++) {
            lookup.appendCommitted(repo, book, 1, 1);
            assertFalse(lookup.search("旧约",5,500).isEmpty());
            lookup.appendCommitted(repo, book, 1, 1, true);
            assertNull(lookup.manuscriptHash(1));
            assertTrue(lookup.chapterParagraphs(1).isEmpty());
            assertTrue(lookup.search("旧约",5,500).isEmpty());
        }
    }

    @Test
    void preserveEmptyCenterBetweenDistantTermsAndIdentifierBoundaries() throws Exception {
        String body = "“先谈条款。”\r\n\r\n他拿出米袋。\n风吹进来。\n我点点头。\n“最迟周五交货。”\nXA-20";
        when(repo.readChapter(book, 1)).thenReturn(new ChapterManuscript(1,"",body).toChapter());
        when(repo.readChapter(book, 2)).thenReturn(new ChapterManuscript(2,"","条款编号 A-20。").toChapter());
        var lookup = HistoryManuscriptLookupService.load(repo, book, 3, null);
        var found = lookup.searchInChapterRange("条款 交货", 3, 500, 1, 1).get(0);
        assertEquals(body.substring(0, body.indexOf("\nX")), found.text());
        assertEquals(found.text(), body.substring(found.startOffset(), found.endOffset()));
        assertEquals(1.8 + 0.15 * 2 - 1 + 0.2, found.score(), 1e-9);
        assertEquals(2, lookup.search("A-20",1,500, Set.of(1)).get(0).chapterNo());
        assertTrue(lookup.searchInChapterRange("A-20",1,500,1,1).isEmpty());
        assertTrue(lookup.search("条款 交货",3,1).isEmpty());
    }

    @Test
    void fallbackUsesChannelNotDisplayLabel() {
        var p = new HistoryManuscriptLookupService.Passage(1,0,2,1,1,"无关",1);
        var literal = new MiniArcPlannerService.Candidate("C1","ORIGINAL",1,"语义召回已核实","无关",1,p);
        var semantic = new MiniArcPlannerService.Candidate("C2","ORIGINAL",1,"历史第1章","无关",1,p,true);
        MiniArcPlannerService.MaterialSelection selected = ReflectionTestUtils.invokeMethod(
                new MiniArcPlannerService(), "programSelection", List.of(literal,semantic), List.of(),
                new MiniArcPlannerService.ArcIdea("", "买书", List.of()));
        assertEquals(List.of(semantic), selected.selectedPassages());
    }
}
