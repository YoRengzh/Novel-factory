package cn.novel.yonren.domain.novel.service.armory.miniarc;
import org.junit.jupiter.api.Test;
import java.util.List;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.*;
import static cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.*;
import static org.junit.jupiter.api.Assertions.*;

class MiniArcProgressBudgetTest {
    private List<ArcProgress> collect(String raw, int first, List<MiniArcSplitter.CutItem> cuts, ProgressItem... items) {
        var o=new ArcReviewOutput();
        o.setChapters(cuts);
        o.setProgress(List.of(items));
        var slices=MiniArcSplitter.split(raw,cuts,cuts.size(),first,0);
        return new MiniArcSummaryService(null).mapArtifacts(new ArcReviewResult(o,List.of()),raw,slices,null,null,"").progress();
    }
    private List<ArcProgress> one(String raw, ProgressItem... items) {
        return collect(raw,1,List.of(new MiniArcSplitter.CutItem(MiniArcSplitter.paragraphs(raw).size())),items);
    }
    @Test void largeFirstSpanCannotSuppressSecondResult() {
        var p=one("甲".repeat(2100)+"\n\n"+"乙".repeat(310)+"\n\n丙",
                new ProgressItem("甲","一",1,2),new ProgressItem("丙","二",3,null));
        assertEquals(2,p.size());
        assertNull(p.get(0).getEvidence());
        assertEquals("丙",p.get(1).getEvidence());
        assertEquals(3,p.get(1).getParagraphEnd());
    }
    @Test void exactWindowWithDistinctSpans() {
        for(int n:new int[]{899,900,901}) {
            String s="甲".repeat(n-3)+"\n\n乙";
            var p=one(s,new ProgressItem("a","b",1,2)).get(0);
            assertEquals(n<=900?s:null,p.getEvidence());
        }
    }
    @Test void exactResultBudgetDoesNotCountEvidence() {
        var p=one("甲\n\n乙",new ProgressItem("甲","一".repeat(2378),1,1),
                new ProgressItem("乙","二",2,2));
        assertEquals(1,p.size());
        var v=one("甲\n\n乙",new ProgressItem("甲","一".repeat(2357),1,1),
                new ProgressItem("乙","二",2,2));
        assertEquals(2,v.size());
    }
    @Test void invalidAndRepeatedItemsDoNotConsumeSlots() {
        var p=one("甲\n\n乙",new ProgressItem("甲","一",0,1),new ProgressItem("乙","二",2,1),
                new ProgressItem("乙","二",1,3),new ProgressItem("甲","一",1,1),new ProgressItem("甲"," 一 ",2,2));
        assertEquals(1,p.size());assertEquals("甲",p.get(0).getEvidence());
    }
    @Test void crossChapterSameLocalNumberIsNotSingleParagraph() {
        var p=collect("甲".repeat(850)+"\n\n"+"乙".repeat(60),8,List.of(
                new MiniArcSplitter.CutItem(1),new MiniArcSplitter.CutItem(2)),
                new ProgressItem("甲","一",1,2)).get(0);
        assertEquals(8,p.getChapterNo());assertEquals(9,p.getEndChapterNo());
        assertEquals(1,p.getParagraphStart());assertEquals(1,p.getParagraphEnd());
        assertNull(p.getEvidence());
    }
    @Test void preserveVerbatimEvidenceWhenChapterBreaksShrinkToTheRetrievalWindow() {
        var cuts = List.of(new MiniArcSplitter.CutItem(1), new MiniArcSplitter.CutItem(2));
        for (String gap : List.of("\r\n\r\n", "\n\n  ", "\n\n\n", "\n\n　　")) {
            String raw = "甲".repeat(450) + gap + "乙".repeat(448);
            var item = new ProgressItem("甲", "一", 1, 2);
            assertEquals(raw, collect(raw, 1, cuts, item).get(0).getEvidence());
            assertNull(collect(raw + "乙", 1, cuts, item).get(0).getEvidence());
            assertNull(one(raw, item).get(0).getEvidence());
        }
    }

    @Test void countOnlyChapterBreaksInsideTheProgressRange() {
        var cuts = List.of(new MiniArcSplitter.CutItem(1), new MiniArcSplitter.CutItem(2),
                new MiniArcSplitter.CutItem(3), new MiniArcSplitter.CutItem(4));
        String excerpt = "甲".repeat(300) + "\r\n\r\n" + "乙".repeat(300) + "\n\n  " + "丙".repeat(296);
        String raw = "前文\n\n    " + excerpt;
        var item = new ProgressItem("甲", "一", 2, 4);
        assertEquals(excerpt, collect(raw, 8, cuts, item).get(0).getEvidence());
        assertNull(collect(raw + "丙", 8, cuts, item).get(0).getEvidence());
    }

    @Test void singleParagraphRemainsAvailableForClassSource() {
        String quote="“三（1）班，陆瑾瑜。”";
        String raw="甲".repeat(930)+"。"+quote;
        var p=collect(raw,68,List.of(new MiniArcSplitter.CutItem(1)),
                new ProgressItem("报名","陆瑾瑜报名",1,1));
        assertEquals(raw,p.get(0).getEvidence());
        String name="陆瑾瑜、沈清欢的班级",value="开学后陆瑾瑜进西街小学三（1）班";
        var change=new ArcFactChange(name,"IDENTITY",value,"SET",null,68,"35-2",null,1,1);
        var h=ChapterSummaryEntity.builder().chapterNo(68).factChanges(List.of(change))
                .arcReview(ArcReview.builder().startChapter(68).result("").progress(p).build()).build();
        var fact=new BibleFact(name,"IDENTITY",value,68,null,"MODEL");
        fact.setFactId("35-2");
        var status=MiniArcClock.resolveCharacterStatus(List.of(h),List.of(fact),List.of(),"陆瑾瑜",100,null);
        assertEquals(quote,status.growthBasis().classSource().quote());
    }
}
