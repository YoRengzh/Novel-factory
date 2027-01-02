package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.config.PromptBudgetProperties;
import cn.novel.yonren.domain.novel.model.entity.*;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmInvokeService;
import cn.novel.yonren.types.utils.JsonParseFallback;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

import static cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Read-only replay. No model client or live story repository is used. */
@EnabledIfSystemProperty(named = "memory.replay.root", matches = ".+")
class MiniArcMemoryReplayTest {
    private final Path root = Path.of(System.getProperty("memory.replay.root"));
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private static Map<String,String> visibleItems(String prompt) {
        var items = new LinkedHashMap<String,String>();
        var m = Pattern.compile("(?ms)^\\[([BC]\\d+)](.*?)(?=^\\[[BC]\\d+]|\\z)").matcher(prompt);
        while (m.find()) {
            String body = m.group(2).strip();
            if (m.group(1).startsWith("C")) body = body.substring(body.indexOf('\n') + 1);
            items.put(m.group(1), body.strip());
        }
        return items;
    }

    // Numbers are local to each prompt. Don't let a reused C number silently address a different passage.
    private List<String> remap(Path dir, String prompt) throws Exception {
        String old = json.readTree(dir.resolve("io/select.request.json").toFile()).path("messages")
                .findValuesAsText("content").stream().reduce((a,b) -> b).orElseThrow();
        var oldItems = visibleItems(old);
        var now = visibleItems(prompt);
        var selected = new ArrayList<String>();
        for (var id : json.readTree(dir.resolve("io/select.txt").toFile()).path("ids")) {
            String text = oldItems.get(id.asText());
            assertNotNull(text);
            var same = now.entrySet().stream().filter(e -> e.getValue().equals(text)
                    && e.getKey().charAt(0) == id.asText().charAt(0)).toList();
            if (same.size() == 1) selected.add(same.get(0).getKey());
            else System.out.println("REPLAY incomparable " + dir.getFileName() + " " + id.asText());
        }
        return selected;
    }

    record Trace(String plan, String prompt, List<String> selection, String writer, String channels, String ledger) {}

    private Trace replay(String label, boolean rerank) throws Exception {
        var dir = root.resolve("65排戏前阅读与分工").resolve(label);
        var book = dir.resolve("docs/workspace/stories/20261225-story-0001");
        int start = label.equals("K") ? 100 : 101;
        var history = Arrays.asList(json.readValue(book.resolve("memory/summaries.json").toFile(), ChapterSummaryEntity[].class));
        assertEquals(start - 1, history.size());
        assertNotNull(history.get(start - 2).getArcReview());
        var repo = mock(IStoryRepository.class);
        when(repo.readChapter(eq(book), anyInt())).thenAnswer(call -> {
            int n = call.getArgument(1);
            var parts = Files.readString(book.resolve("chapters/chapter-%04d.txt".formatted(n))).split("\n", 2);
            assertEquals(n, history.get(n-1).getChapterNo());
            return new ChapterManuscript(n, parts[0], parts[1]).toChapter();
        });
        var lookup = HistoryManuscriptLookupService.load(repo, book, start, null);
        var bible = Files.readString(book.resolve("story-bible.txt")).replace("\r", "");
        var story = StoryContextEntity.builder().protagonist(bible.split("主人公: ")[1].split("\n主要人物:")[0])
                .chapterGoal(bible.split("章节目标: ")[1].split("\n语言:")[0]).build();
        var arc = MiniArcPlannerService.arcContext(story, history, start);
        var idea = json.readValue(dir.resolve(label.equals("K") ? "io/plan.txt" : "adapted.json").toFile(),
                MiniArcPlannerService.ArcIdea.class);
        var planner = new MiniArcPlannerService();
        var budget = new PromptBudgetProperties();
        budget.setPlanPrefixChars(8000);
        ReflectionTestUtils.setField(planner, "promptBudgetProperties", budget);
        if (rerank) {
            var properties = new cn.novel.yonren.domain.novel.config.StoryMemoryProperties();
            properties.setMiniArcBm25Rerank(true);
            ReflectionTestUtils.setField(planner,"storyMemoryProperties",properties);
        }
        var invoke = mock(LlmInvokeService.class);
        var prompts = new ArrayList<String>();
        when(invoke.invokeWithScene(any(), any(), any(), anyString(), any(), any(), anyString(), isNull()))
                .thenAnswer(call -> {
                    String request = call.getArgument(3);
                    prompts.add(request);
                    return json.writeValueAsString(Map.of("ids", remap(dir, request)));
                });
        ReflectionTestUtils.setField(planner, "llmInvokeService", invoke);
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).storyVO(new StoryVO()).build();
        var ctx = new DefaultArmoryFactory.DynamicContext();
        ctx.setUsedPromptMap(new HashMap<>());
        ctx.setStoryDir(book);
        var visible = new MiniArcPlannerService.AuthorBible(List.of(), List.of(), "");
        String end = repo.readChapter(book, start-1).getContent().strip();
        String tail = end.substring(Math.max(0, end.length()-800));
        String plan = planner.planForArc(cmd, ctx, history, start, 2, visible, arc, lookup);
        long t = System.nanoTime();
        var picked = planner.selectForArc(cmd, ctx, history, lookup, idea, start, arc, visible, tail);
        long elapsed = (System.nanoTime()-t)/1_000_000;
        assertEquals(1, prompts.size());
        String writer = planner.handoverForArc(cmd, ctx, history, start, 2, visible, picked, idea, tail, arc).writerPrompt();
        var keys = new ArrayList<String>();
        picked.selectedPassages().forEach(c -> keys.add(c.passage() == null ? c.kind() : c.passage().sourceKey()));
        picked.selectedFacts().forEach(f -> keys.add(DynamicBible.identityKey(f)));
        var trace = new Trace(plan, prompts.get(0), keys, writer, ctx.getUsedPromptMap().get(
                "mini-arc-select-第" + start + "章:hybrid-stats"), json.writeValueAsString(arc.activeFacts()));
        assertTrue(plan.length() <= 8000 && writer.length() <= 18000 && trace.prompt().length() <= 18000);
        System.out.printf("REPLAY %s %s chosen=%s visible=%d elapsedMs=%d digest=%s%n", label, trace.channels(), keys,
                visibleItems(trace.prompt()).size(), elapsed, ChapterManuscript.digest(json.writeValueAsString(trace)));
        for (String word : List.of("等天暖和点", "空格键果然", "挑得懂就买", "拿磁带给你听", "磁带借去后")) {
            System.out.printf("REPLAY %s %s plan=%s idea=%s select=%s writer=%s%n", label, word,
                    plan.contains(word), idea.conception().contains(word), trace.prompt().contains(word), writer.contains(word));
        }
        if (label.equals("R")) {
            var c = picked.selectedPassages().stream().filter(item -> item.text().contains("拿磁带给你听")).findFirst().orElseThrow();
            var source = new MemoryPilotTest.Source(visibleItems(trace.prompt()).get(c.id()), c.passage(),
                    lookup.manuscriptHash(c.chapterNo()));
            String main = "父子挑书，读懂才买。";
            var q = new MemoryPilotTest.Check("Q1","朋友已借走磁带","归还磁带");
            assertEquals(main, MemoryPilotTest.deliver(main, 500, q, null, Map.of(c.id(),source), lookup, false));
            // Negative control: the quote exists, yet it proves a promise only. Do not ship this protocol.
            var proof = new MemoryPilotTest.Proof("Q1", c.id(), "拿磁带给你听");
            assertTrue(MemoryPilotTest.deliver(main,500,q,proof,Map.of(c.id(),source),lookup,false).contains("归还磁带"));
        }
        var pair = MemoryPilotTest.find(history, start, lookup);
        String paired = pair.render(plan, 8000);
        String pairedSelect = pair.render(trace.prompt(), 18000);
        System.out.printf("REPLAY PAIR %s reason=%s plan=%d->%d select=%d->%d%n", label, pair.reason(),
                plan.length(), paired.length(), trace.prompt().length(), pairedSelect.length());
        if (label.equals("K")) {
            assertTrue(paired.contains("98:5-98:5") && paired.contains("99:14-99:14"), pair.reason());
            assertTrue(paired.contains("空格键果然"));
            assertEquals(plan, pair.render(plan, plan.length()));
        } else {
            assertEquals(plan, paired);
            assertEquals(trace.prompt(), pairedSelect);
        }
        if (!rerank && System.getProperty("memory.replay.results") != null) {
            var output = Path.of(System.getProperty("memory.replay.results"));
            Files.writeString(output.resolve(label + "-plan.txt"), plan);
            Files.writeString(output.resolve(label + "-pair.txt"), paired);
            Files.writeString(output.resolve(label + "-select.txt"), trace.prompt());
            Files.writeString(output.resolve(label + "-writer.txt"), writer);
        }
        budget.setPlanPrefixChars(5000);
        String tight = planner.planForArc(cmd, ctx, history, start, 2, visible, arc, lookup);
        String tightPair = pair.render(tight,5000);
        assertTrue(tightPair.length() <= 5000);
        assertTrue(tight.equals(tightPair) || tightPair.contains("空格键果然") && tightPair.contains("等天暖和点"));
        var memory = mock(cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService.class);
        when(memory.isDisabled()).thenReturn(true);
        ReflectionTestUtils.setField(planner,"storyMemoryService",memory);
        var noMemory = planner.planForArc(cmd, ctx, history, start, 2, visible, arc, lookup);
        assertEquals(noMemory, planner.planForArc(cmd, ctx, history, start, 2, visible, arc, null));
        System.out.printf("REPLAY budget %s tight=%d paired=%d disabled=%d%n",label,tight.length(),tightPair.length(),noMemory.length());
        return trace;
    }

    @Test
    void traceHistoricalSelectionsWithoutBorrowingAnotherBranch() throws Exception {
        for (String label : List.of("K", "R")) {
            Trace first = replay(label, false);
            assertEquals(first, replay(label, false));
            Trace sorted = replay(label, true);
            assertNotEquals(first.prompt(), sorted.prompt());
            assertEquals(first.prompt().length(), sorted.prompt().length());
            assertEquals(visibleItems(first.prompt()), visibleItems(sorted.prompt()));
            assertEquals(first.selection(), sorted.selection());
            assertEquals(first.writer(), sorted.writer());
            assertEquals(first.plan(), sorted.plan());
            assertEquals(first.ledger(), sorted.ledger());
            assertTrue(first.ledger().contains("80-2"));
            if (label.equals("K")) {
                assertTrue(first.prompt().contains("等天暖和点"));
                assertTrue(first.plan().contains("答应天暖后拆键盘"));
                assertFalse(first.plan().contains("空格键果然"));
                assertFalse(first.prompt().contains("空格键果然"));
                assertFalse(first.writer().contains("空格键果然"));
            } else {
                assertFalse(first.plan().contains("磁带借去后"));
                assertTrue(first.prompt().contains("磁带借去后"));
                assertTrue(first.writer().contains("磁带借去后"));
                assertTrue(first.ledger().contains("100-1"));
                assertTrue(first.prompt().contains("挑得懂就买"));
                assertTrue(first.writer().contains("拿磁带给你听"));
            }
        }
    }

    @Test
    void replayFrozenProposalsAndNextLedger() throws Exception {
        for (String source : List.of("63对象经历与旧记忆维护", "64独立记忆维护")) {
            Path folder = root.resolve(source);
            for (String name : List.of("A101", "B100", "B103", "H03")) {
                if (source.startsWith("63") && name.equals("H03")) continue;
                for (String group : List.of("C", source.startsWith("63") ? "M" : "I")) {
                    var input = json.readTree(folder.resolve("case/" + name + ".json").toFile());
                    var raw = json.readTree(folder.resolve("raw/" + name + "-" + group + ".json").toFile())
                            .at("/choices/0/message/content").asText();
                    var tag = source.substring(0,2) + name + group;
                    assertEquals(map(tag, input, raw), map(tag, input, raw));
                }
            }
        }
    }

    @Test
    void continuousEvidenceCanEndTheOldDealAndKeepTheBook() throws Exception {
        var folder = root.resolve("63对象经历与旧记忆维护");
        var input = json.readTree(folder.resolve("case/A101.json").toFile());
        var original = json.readTree(folder.resolve("raw/A101-C.json").toFile()).at("/choices/0/message/content").asText();
        var answer = json.readTree(original);
        var update = (com.fasterxml.jackson.databind.node.ObjectNode) answer.at("/factUpdates/0");
        assertEquals("B2", update.required("ref").asText());
        update.put("evidence", "陆远山从自己裤兜里摸出几张皱巴巴的票子，补上。");
        map("positive", input, answer.toString());
    }

    @Test
    @EnabledIfSystemProperty(named = "memory.replay.results", matches = ".+")
    void replayPilotRepliesWithFrozenChapters() throws Exception {
        var input = json.readTree(root.resolve("63对象经历与旧记忆维护/case/A101.json").toFile());
        for (String group : List.of("A","B")) {
            var path = Path.of(System.getProperty("memory.replay.results"), "A3-A101-" + group + "-1.json");
            var answer = json.readTree(path.toFile()).at("/choices/0/message/content").asText();
            assertEquals(map("pilot" + group, input, answer), map("pilot" + group, input, answer));
        }
    }

    @Test
    void replayNameAndMoveFromOriginalFinalDrafts() throws Exception {
        for (var source : List.of("57开书构思跨幕取用","58Pro开书构思跨幕取用")) {
            boolean name = source.startsWith("57");
            int first = name ? 6 : 3;
            Path dir = root.resolve(source);
            Path book = dir.resolve("A/docs/workspace/stories/20261228-story-0001");
            String rawPrefix = "raw/" + (name ? "19" : "12") + "-A-";
            var request = json.readTree(dir.resolve(rawPrefix + "request.json").toFile()).required("messages");
            String prompt = request.get(request.size()-1).required("content").asText();
            var input = json.createObjectNode().put("first",first);
            var history = input.putArray("history");
            for (var chapter : json.readTree(book.resolve("memory/summaries.json").toFile())) {
                if (chapter.required("chapterNo").asInt() < first) history.add(chapter);
            }
            assertEquals(first-1,history.size());
            var refs = input.putArray("refs");
            var ref = Pattern.compile("(?m)^\\[(B\\d+)]\\Rkey：(.+)\\R类别：.+\\R来源：第(\\d+)章\\R现状：(.+)").matcher(prompt);
            while (ref.find()) refs.addObject().put("ref",ref.group(1)).put("key",ref.group(2))
                    .put("chapter",Integer.parseInt(ref.group(3))).put("value",ref.group(4));
            assertEquals(name ? 2 : 3, refs.size());
            var paras = input.putArray("paras");
            int number=0;
            for (int n=first;n<=first+1;n++) {
                var lines = paras.addArray();
                var text = Files.readAllLines(book.resolve("chapters/chapter-%04d.txt".formatted(n)));
                for (String p : text.subList(1,text.size())) {
                    if (p.isBlank()) continue;
                    assertTrue(prompt.contains("[" + (++number) + "] " + p.strip()), source + "/" + number);
                    lines.add(p.strip());
                }
            }
            String raw = Files.readString(dir.resolve(rawPrefix + "content.txt"));
            String label = source.substring(0,2);
            assertEquals(map(label,input,raw), map(label,input,raw));
            var positive = json.readTree(raw);
            var change = (com.fasterxml.jackson.databind.node.ObjectNode) positive.at("/factUpdates/1");
            change.put("evidence",name ? "陆瑾瑜接过铅笔，在她名字格里重新写了一遍。" : "这里没墙了。");
            map(label+"short",input,positive.toString());
        }
    }

    private String map(String tag, JsonNode input, String raw) throws Exception {
        int first = input.required("first").asInt();
        var history = new ArrayList<>(Arrays.asList(json.treeToValue(input.required("history"), ChapterSummaryEntity[].class)));
        var active = new ArrayList<>(DynamicBible.replayFactMap(history, first).values());
        var refs = new ArrayList<OldFactRef>();
        for (var r : input.required("refs")) {
            var hits = active.stream().filter(f -> r.path("key").asText().equals(f.getKey())
                    && r.path("value").asText().equals(f.getValue()) && r.path("chapter").asInt() == f.getChapterNo()).toList();
            assertEquals(1, hits.size(), tag);
            refs.add(new OldFactRef(r.path("ref").asText(), hits.get(0)));
        }
        var lines = new ArrayList<String>();
        var cuts = new ArrayList<MiniArcSplitter.CutItem>();
        for (var chapter : input.required("paras")) {
            chapter.forEach(p -> lines.add(p.asText()));
            cuts.add(new MiniArcSplitter.CutItem(lines.size(), "title", "summary"));
        }
        var body = String.join("\n\n", lines);
        var slices = MiniArcSplitter.split(body, cuts, cuts.size(), first);
        assertEquals(cuts.size(), slices.size());
        ArcReviewOutput answer = JsonParseFallback.parseComplete(raw, s ->
                ReflectionTestUtils.invokeMethod(MiniArcSummaryService.class, "readArcReview", s));
        assertNotNull(answer);
        assertNotNull(answer.getFactUpdates());
        var result = new MiniArcSummaryService(null).mapArtifacts(new ArcReviewResult(answer, refs, List.of(), active),
                body, slices, null, null, "");
        var last = ChapterSummaryEntity.builder().chapterNo(first+cuts.size()-1)
                .arcReview(MiniArcSummaryService.buildArcReview(slices, result, List.of(), null))
                .factChanges(result.factChanges()).build();
        history.add(last);
        var ledger = DynamicBible.replayLifecycle(history, first+cuts.size());
        var decisions = result.factProposalReview().entries().stream().map(e ->
                Objects.toString(e.targetFactId(), "-") + "/" + e.outcome()).toList();
        if (tag.equals("positive") || tag.equals("63A101C")) {
            assertTrue(decisions.contains(tag.equals("positive") ? "100-1/ENDED" : "100-1/REJECTED"));
            assertTrue(decisions.contains("101-1/ADDED"));
            assertTrue(json.writeValueAsString(ledger.active()).contains("书脊微松"));
        }
        if (tag.startsWith("57") || tag.startsWith("58")) {
            String expected = tag.startsWith("57") ? "3-1/" : "2-2/";
            String outcome = !tag.endsWith("short") ? "REJECTED" : tag.startsWith("57") ? "ENDED" : "UPDATED";
            assertEquals(expected + outcome, decisions.get(1), tag + decisions);
        }
        if (tag.equals("63B100M")) assertTrue(decisions.contains("55-1/UPDATED"));
        String snapshot = json.writeValueAsString(List.of(result.factProposalReview(),ledger));
        System.out.printf("REPLAY %s proposals=%s active=%d pending=%d digest=%s%n", tag, decisions,
                ledger.active().size(), ledger.pendingReview().size(), ChapterManuscript.digest(snapshot));
        return snapshot;
    }
}
