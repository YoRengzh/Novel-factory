package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.service.armory.miniarc.HistoryManuscriptLookupService.Passage;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Development probes only. No extra call, ledger update or production prompt change. */
class MemoryPilotTest {
    record Pair(Passage early, Passage later, String reason) {
        String render(String original, int limit) {
            String header = "【上一幕实际结果】";
            if (later == null || !original.contains(header)) return original;
            String material = "【上幕回顾，摘要可能只记下早段，按原文先后核对，勿重复已做的事】\n"
                    + "先 " + early.sourceKey() + " " + early.text() + "\n"
                    + "后 " + later.sourceKey() + " " + later.text() + "\n上幕概括：";
            String next = original.replace(header, material);
            return next.length() <= limit ? next : original;
        }
    }

    static Pair find(List<ChapterSummaryEntity> history, int start, HistoryManuscriptLookupService lookup) {
        var arc = MiniArcPlannerService.immediatePrevArc(history, start);
        if (arc == null || lookup == null) return new Pair(null, null, "缺完整上幕");
        var review = history.stream().filter(c -> c.getChapterNo() == start - 1).reduce((a,b) -> b).orElseThrow().getArcReview();
        if (review.getNearSources() == null) return new Pair(null, null, "无近源");
        List<Pair> matches = new ArrayList<>();
        for (var n : review.getNearSources()) {
            if (n.getChapterNo() == null || n.getParagraphStart() == null || n.getParagraphEnd() == null
                    || n.getChapterNo() < arc.startChapter() || n.getChapterNo() >= start
                    || n.getEndChapterNo() != null && !n.getEndChapterNo().equals(n.getChapterNo())) continue;
            var a = lookup.passagesForParagraphs(n.getChapterNo(), n.getParagraphStart(), n.getParagraphEnd());
            if (a == null) continue;
            for (int ch = a.chapterNo(); ch < start; ch++) {
                for (var span : lookup.chapterParagraphs(ch)) {
                    if (ch == a.chapterNo() && span.number() <= a.paragraphEnd()) continue;
                    String why = related(a.text(), span.text());
                    if (why != null) matches.add(new Pair(a, lookup.passagesForParagraphs(ch, span.number(), span.number()), why));
                }
            }
        }
        return matches.size() == 1 ? matches.get(0) : new Pair(null, null, matches.isEmpty() ? "无可核对后段" : "多个可能后段");
    }

    // Deliberately narrow probe: explicit speaker, shared action, at least one common three-character term.
    static String related(String a, String b) {
        if (b.matches("(?s).*(没有|没能|并未|还没|回忆|想起|当年|又坏|再一次|打算|准备|下次|换件).*")
                || !b.matches("(?s).*(完成|干净|恢复|修好|结清|交到|买下|修完).*")) return null;
        var m = Pattern.compile("(?:^|[。！？”，])([\\p{IsHan}]{2,3})说：[“「]([^”」]+)").matcher(a);
        while (m.find()) {
            String name = m.group(1), words = m.group(2);
            if (!words.matches(".*(等|明天|下次|答应|回头).*") || !b.contains(name + "说")) continue;
            for (String action : List.of("拆","修","交","买","还")) {
                if (!words.contains(action) || !b.contains(action)) continue;
                String left = a.replaceAll("[\\p{IsHan}]{2,3}说：", "");
                var speakers = Pattern.compile("(?:^|[。！？”，])([\\p{IsHan}]{2,3})(?:说|问|答)").matcher(a);
                while (speakers.find()) left = left.replace(speakers.group(1), " ");
                for (int i=0; i+3<=left.length(); i++) {
                    String term = left.substring(i,i+3);
                    if (term.matches("[\\p{IsHan}]{3}") && b.contains(term) && !name.contains(term))
                        return name + "/" + action + "/" + term;
                }
            }
        }
        return null;
    }

    @Test
    void neverInferClosureFromLaterMention() {
        String a = "林叔说：“明天修收音机。”";
        assertNotNull(related(a,"林叔说：“收音机修好了。”"));
        for (String b : List.of("林叔说：“收音机还没修好。”","林叔说：“想起收音机修好了。”",
                "林叔说：“收音机修好又坏了。”","林叔说：“收音机换件完成。”","张叔说：“收音机修好了。”",
                "林叔说：“钢笔修好了。”")) assertNull(related(a,b), b);
    }

    record Check(String id, String past, String action) {}
    record Proof(String id, String sourceId, String quote) {}
    record Source(String visible, Passage passage, String hash) {}

    static List<Check> checks(String json) throws Exception {
        var parser = new ObjectMapper();
        var array = parser.readTree(json).path("checks");
        if (!array.isArray() || array.size() > 2) return List.of();
        var result = new ArrayList<Check>();
        for (var item : array) {
            if (!item.path("id").asText().equals("Q" + (result.size()+1))
                    || !item.path("past").isTextual() || !item.path("action").isTextual()
                    || item.path("past").asText().isBlank() || item.path("action").asText().isBlank()) return List.of();
            result.add(new Check(item.path("id").asText(),item.path("past").asText(),item.path("action").asText()));
        }
        return result;
    }

    // Exact provenance only. A real quote can still be insufficient to prove what the author meant.
    static String deliver(String main, int budget, Check check, Proof proof, Map<String,Source> selected,
                          HistoryManuscriptLookupService lookup, boolean fallback) {
        if (fallback || proof == null || lookup == null || !check.id().equals(proof.id())
                || proof.sourceId() == null || !proof.sourceId().matches("C[1-9][0-9]*")
                || proof.quote() == null || proof.quote().isBlank() || proof.quote().length() > 120) return main;
        var source = selected.get(proof.sourceId());
        if (source == null || source.hash() == null || !source.visible().contains(proof.quote())) return main;
        var p = source.passage();
        if (p == null || p.chapterNo() != p.endChapterNo() || !source.hash().equals(lookup.manuscriptHash(p.chapterNo()))) return main;
        var actual = lookup.passagesForParagraphs(p.chapterNo(), p.paragraphStart(), p.paragraphEnd());
        if (actual == null || !actual.text().equals(p.text()) || !actual.text().contains(proof.quote())) return main;
        String out = main + "\n【可选动作，先核对下列原文】" + check.action() + "\n" + p.sourceKey() + " " + proof.quote();
        return out.length() <= budget ? out : main;
    }

    @Test
    void optionalCheckNeverBecomesUnconditionalFromMissingEvidence() throws Exception {
        assertTrue(checks("{\"queries\":[\"旧事\"]}").isEmpty());
        assertTrue(checks("{\"checks\":[{}, {}, {}]}").isEmpty());
        var check = checks("{\"checks\":[{\"id\":\"Q1\",\"past\":\"书已借出\",\"action\":\"还书\"}]}").get(0);
        String main = "父子挑书，读懂再买。";
        var repo = org.mockito.Mockito.mock(cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.class);
        var dir = java.nio.file.Path.of("probe");
        var chapter = new cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript(1,"","上周借走了书。\n约好一起读。");
        org.mockito.Mockito.when(repo.readChapter(dir,1)).thenReturn(chapter.toChapter());
        var lookup = HistoryManuscriptLookupService.load(repo,dir,2,null);
        var p = lookup.passagesForParagraphs(1,1,2);
        var proof = new Proof("Q1","C1","上周借走了书");
        var selected = Map.of("C1",new Source(p.text(),p,chapter.hash()));
        assertTrue(deliver(main,200,check,proof,selected,lookup,false).contains("还书"));
        for (var bad : List.of(new Proof("Q1","C2",proof.quote()),new Proof("Q1","B1",proof.quote()),
                new Proof("Q1","C1","上周一起读"),new Proof("Q2","C1",proof.quote()))) {
            assertEquals(main,deliver(main,200,check,bad,selected,lookup,false));
        }
        assertEquals(main, deliver(main,200,check,proof,selected,lookup,true));
        assertEquals(main, deliver(main,main.length(),check,proof,selected,lookup,false));
        assertEquals(main, deliver(main,200,check,proof,Map.of(),lookup,false));
        assertEquals(main, deliver(main,200,check,proof,Map.of("C1",new Source("约好一起读。",p,chapter.hash())),lookup,false));
        assertEquals(main, deliver(main,200,check,proof,Map.of("C1",new Source(p.text(),p,"old")),lookup,false));
        assertEquals(main, deliver(main,200,check,proof,selected,null,false));
    }
}
