package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.config.StoryMemoryProperties;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcPlannerService.Candidate;
import cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcPlannerService.CandidateVisibility;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MiniArcBm25Test {
    private static Candidate candidate(String id, String text, boolean semantic) {
        var passage = new HistoryManuscriptLookupService.Passage(1,0,text.length(),1,1,text,1);
        return new Candidate(id,"ORIGINAL",1,"此前正文",text,1,passage,semantic);
    }

    private static CandidateVisibility visible(String text) {
        return new CandidateVisibility(text,"");
    }

    @Test
    void optInUsesStoryMemoryBinding() {
        assertFalse(new StoryMemoryProperties().isMiniArcBm25Rerank());
        var env = new MapConfigurationPropertySource(Map.of("story.prompt.story-memory.mini-arc-bm25-rerank","true"));
        assertTrue(new Binder(env).bind("story.prompt.story-memory",StoryMemoryProperties.class).get().isMiniArcBm25Rerank());
    }

    @Test
    void vectorWindowsKeepOverlapAndOversizeBehavior() {
        String text="甲".repeat(209)+"\r\n\r\n"+"乙".repeat(210)+"\n丙\n"+"丁".repeat(620)+"\n末段";
        var windows=MiniArcSplitter.memoryWindows(text,MiniArcSplitter.paragraphs(text));
        // 原索引会单独保留超长段前的重叠段，不能删掉该窗口导致后续向量编号偏移。
        assertEquals(List.of("1-2","2-3","3-3","4-4","5-5"),windows.stream().map(w->w.first()+"-"+w.last()).toList());
        assertEquals("甲".repeat(209)+"\r\n\r\n"+"乙".repeat(210),windows.get(0).text());
        assertEquals("丁".repeat(597)+"...",windows.get(3).text());
    }

    @Test
    void sortOnlyVisiblePassagesAndPreserveIdentityAndTies() {
        var ranker=new MiniArcBm25();
        String body="炉火很暖。\n用湿布擦键盘。\n还要买书。";
        ranker.addChapter(body,MiniArcSplitter.paragraphs(body));
        var folded=candidate("C1","炉火很暖。键盘键盘键盘",false);
        var author=new Candidate("C2","AUTHOR",null,"作者","键盘键盘",1,null);
        var similar=candidate("C3","用湿布擦键盘。",true);
        var tie=candidate("C4","还要买书。",false);
        var items=List.of(folded,author,similar,tie);
        var views=Map.of("C1",new CandidateVisibility("炉火很暖。","键盘键盘键盘"),
                "C2",visible(author.text()),"C3",visible(similar.text()),"C4",visible(tie.text()));
        var sorted=ranker.order("键盘\n键盘",items,views);
        assertEquals(List.of(similar,author,folded,tie),sorted);
        assertSame(similar,sorted.get(0));
        assertEquals("C3",sorted.get(0).id());
        assertTrue(sorted.get(0).vectorOnly());
        assertEquals(folded,items.get(0));
        assertEquals(items,ranker.order("风",items,views));
        assertEquals(items,ranker.order("缺席",items,views));
        assertEquals(items,ranker.order("键盘",items,Map.of()));
    }

    @Test
    void lazyStatisticsFollowCommittedTextAcrossAppendEditAndRollback() throws Exception {
        var repo=mock(IStoryRepository.class);
        var book=Path.of("bm25-test");
        when(repo.readChapter(book,1)).thenReturn(new ChapterManuscript(1,"","铁盒").toChapter(),
                new ChapterManuscript(1,"","零钱").toChapter());
        when(repo.readChapter(book,2)).thenReturn(new ChapterManuscript(2,"","铁盒").toChapter());
        var cache=HistoryManuscriptLookupService.load(repo,book,2,null);
        var first=cache.bm25();
        var items=List.of(candidate("C1","铁盒",false),candidate("C2","零钱",false));
        var views=Map.of("C1",visible("铁盒"),"C2",visible("零钱"));
        String query="铁盒 零钱";
        assertEquals("C2",first.order(query,items,views).get(0).id());
        cache.appendCommitted(repo,book,2,2);
        assertSame(first,cache.bm25());
        cache.appendCommitted(repo,book,1,1,true);
        assertNotSame(first,cache.bm25());
        assertEquals(items,cache.bm25().order(query,items,views));
        cache.discardFrom(2);
        assertEquals("C1",cache.bm25().order(query,items,views).get(0).id());
    }
}
