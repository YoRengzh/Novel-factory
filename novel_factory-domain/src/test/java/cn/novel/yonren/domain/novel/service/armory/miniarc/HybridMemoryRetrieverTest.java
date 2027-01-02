package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.adapter.llm.EmbeddingGateway;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.adapter.repository.VectorStore;
import cn.novel.yonren.domain.novel.config.StoryMemoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcFactChange;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcReview;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.BibleFact;
import cn.novel.yonren.domain.novel.model.valobj.ScoredVectorPoint;
import cn.novel.yonren.domain.novel.model.valobj.StoredPoint;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.VectorPoint;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 第三期契约测试：精确 + NVTB 向量 + 结构化事实三路混合召回、RRF 排序、正文核实与过期稿件哈希拒收。 */
class HybridMemoryRetrieverTest {

    @Test
    void threeChannelHybridRecallVerifiesVectorSynonymsAgainstManuscriptAndRanksMultiChannelFirst() throws Exception {
        var repo = mock(IStoryRepository.class);
        Path dir = Path.of("hybrid-story");

        String ch2Text = "老槐树下，陆建军把那辆掉漆的凤凰牌二八杠推去巷口修车摊，换了条内胎，补胎师傅收了两块钱。";
        String ch5Text = "汽配铺后院，林掌柜按合同约好留十块钱的轴承货，最迟下周五回话，逾期不留。\n陆瑾瑜把编号A-204记在牛皮本上。";
        String ch9Text = "期末考试前夜，陆瑾瑜在灯下刷完最后两道数论题。";

        ChapterContentEntity ch2 = ChapterContentEntity.builder().chapterNo(2).title("补胎").content(ch2Text).build();
        ChapterContentEntity ch5 = ChapterContentEntity.builder().chapterNo(5).title("留货").content(ch5Text).build();
        ChapterContentEntity ch9 = ChapterContentEntity.builder().chapterNo(9).title("刷题").content(ch9Text).build();
        when(repo.readChapter(dir, 2)).thenReturn(ch2);
        when(repo.readChapter(dir, 5)).thenReturn(ch5);
        when(repo.readChapter(dir, 9)).thenReturn(ch9);

        var lookup = HistoryManuscriptLookupService.load(repo, dir, 10, null);
        String hash2 = ChapterManuscript.of(ch2).hash();
        String hash5 = ChapterManuscript.of(ch5).hash();

        List<ChapterSummaryEntity> history = List.of(
                ChapterSummaryEntity.builder().chapterNo(2).title("补胎").manuscriptHash(hash2).build(),
                ChapterSummaryEntity.builder().chapterNo(5).title("留货").manuscriptHash(hash5)
                        .arcReview(ArcReview.builder().startChapter(4).brief("留货").build())
                        .factChanges(List.of(new ArcFactChange("林掌柜轴承留货约定", "AGREEMENT",
                                "留十块钱的轴承货，最迟下周五回话", "SET", "留十块钱的轴承货", 5, "5-1", null, 1, 1)))
                        .build(),
                ChapterSummaryEntity.builder().chapterNo(9).title("刷题")
                        .manuscriptHash(ChapterManuscript.of(ch9).hash())
                        .arcReview(ArcReview.builder().startChapter(8).brief("刷题").result("完成数论练习").build())
                        .build());

        List<BibleFact> activeFacts = DynamicBible.currentFacts(history, 10, null);
        // 构想与查询：
        // - 含精确编号 A-204 + 结构化约定“林掌柜” → 命中第 5 章（精确 + 结构化双路）
        // - 含同义表达“之前家里交通工具故障修理花了多少钱”（与第 2 章“二八杠/修车摊/内胎”几乎零词面重叠）→ 依赖向量通道召回并回正文核实
        var idea = new MiniArcPlannerService.ArcIdea("次日",
                "核对林掌柜轴承留货约定和编号A-204，同时回想之前家里交通工具故障修理花了多少钱。",
                List.of("A-204", "交通工具故障修理"));

        HybridMemoryRetriever.VectorPassageSearcher stubVector = (q, beforeCh, limit) -> List.of(
                // 命中第 5 章（与精确/结构化重叠 → 多路共中）
                new StoryMemoryService.MiniArcVectorHit(5, 1, 2, 0.88, hash5),
                // 命中第 2 章同义表达（纯向量通道）
                new StoryMemoryService.MiniArcVectorHit(2, 1, 1, 0.82, hash2),
                // 模拟第 2 章一条过期改稿哈希的陈旧向量点 → 必须被拒收
                new StoryMemoryService.MiniArcVectorHit(2, 1, 1, 0.99, "stale-old-hash-mismatch"));

        var pool = HybridMemoryRetriever.collectForSelection(history, lookup, idea,
                idea.conception() + "\n" + String.join("\n", idea.queries()), 10, activeFacts, stubVector);

        assertTrue(pool.stats().vectorVerifiedHits() >= 2, pool.stats().summary());
        assertTrue(pool.candidates().stream().anyMatch(c -> c.text().contains("凤凰牌二八杠")
                        && c.sourceLabel().contains("语义召回已核实")),
                "纯同义表达经向量召回并回正文核实后，即使字面重叠为0也必须入选");
        assertTrue(pool.candidates().stream().anyMatch(c -> c.text().contains("编号A-204")),
                "精确编号命中必须保留");

        // 多路融合排序验证：第 5 章（三路共中）在 ORIGINAL 候选中 RRF 分数应高于单路纯向量第 2 章
        List<MiniArcPlannerService.Candidate> originals = pool.candidates().stream()
                .filter(c -> "ORIGINAL".equals(c.kind()))
                .sorted(Comparator.comparingDouble(MiniArcPlannerService.Candidate::score).reversed())
                .toList();
        assertTrue(originals.size() >= 2);
        assertEquals(5, originals.get(0).chapterNo(), "三路共中的第 5 章应排在单路命中之前");

        // 排戏前远期语义线索召回：避开紧邻上幕 [8,9]，返回远期第 2 章核实正文
        String remotePlanHint = HybridMemoryRetriever.recallRemoteEvidenceForPlanning(
                history, lookup, "交通工具故障修理", 10, 8, stubVector, 420);
        assertTrue(remotePlanHint.contains("相关历史正文线索") && remotePlanHint.contains("第2章第1段")
                && remotePlanHint.contains("凤凰牌二八杠"), remotePlanHint);
    }

    @Test
    void storyMemoryServiceIndexesAndSearchesMiniArcPassagesIsolatedByKind(@TempDir Path tempDir) {
        Path storyDir = tempDir.resolve("story-miniarc-vec");
        InMemoryVectorStore store = new InMemoryVectorStore();
        // 简易确定性双维向量映射：维度 0 表“修车/交通工具”，维度 1 表“数学竞赛/做题”
        EmbeddingGateway gateway = new EmbeddingGateway() {
            @Override
            public List<float[]> embed(StoryVO.Module module, List<String> texts) {
                return embedResolved(module, texts);
            }

            @Override
            public List<float[]> embedResolved(StoryVO.Module module, List<String> texts) {
                List<float[]> out = new ArrayList<>();
                for (String t : texts) {
                    float bike = (t.contains("单车") || t.contains("补胎") || t.contains("交通工具") || t.contains("修理")) ? 1.0f : 0.05f;
                    float math = (t.contains("数学") || t.contains("奥数") || t.contains("题目")) ? 1.0f : 0.05f;
                    out.add(new float[]{bike, math});
                }
                return out;
            }
        };
        StoryMemoryProperties props = new StoryMemoryProperties();
        props.setEnabled(true);
        props.setMinScore(0.5);
        StoryMemoryService svc = new StoryMemoryService(gateway, store, mock(ChapterMemoryService.class), props);

        StoryVO.Module module = new StoryVO.Module();
        StoryVO.Module.EmbeddingApi api = new StoryVO.Module.EmbeddingApi();
        api.setBaseUrl("http://local-mock");
        api.setModel("mock-emb");
        api.setApiKey("mock-key");
        api.setDimensions(2);
        module.setEmbeddingApi(api);

        ChapterContentEntity ch1 = ChapterContentEntity.builder().chapterNo(1).title("修车")
                .content("巷口修车摊帮他给旧单车补胎，花了两块钱。").build();
        ChapterContentEntity ch2 = ChapterContentEntity.builder().chapterNo(2).title("做题")
                .content("晚自习时他解完了五道奥数题目。").build();
        svc.indexMiniArcPassages(module, storyDir, List.of(ch1, ch2));

        // 查询使用完全不同的同义词“交通工具修理”
        List<StoryMemoryService.MiniArcVectorHit> hits = svc.searchMiniArcPassages(module, storyDir, "交通工具修理", 3, 5);
        assertFalse(hits.isEmpty());
        assertEquals(1, hits.get(0).chapterNo());
        assertEquals(1, hits.get(0).paragraphStart());
        assertEquals(ChapterManuscript.of(ch1).hash(), hits.get(0).manuscriptHash());

        // 未到第 2 章时（beforeChapter=2），只允许查第 1 章，绝不泄露第 2 章
        List<StoryMemoryService.MiniArcVectorHit> scopedHits = svc.searchMiniArcPassages(module, storyDir, "数学竞赛", 2, 5);
        assertTrue(scopedHits.stream().allMatch(h -> h.chapterNo() < 2));
    }

    /** 轻量内存余弦 VectorStore（仅测试用，完整实现 kind 白名单过滤）。 */
    private static final class InMemoryVectorStore implements VectorStore {
        private final Map<String, Integer> dims = new LinkedHashMap<>();
        private final Map<String, Map<String, VectorPoint>> cols = new LinkedHashMap<>();

        @Override
        public Integer collectionDimensions(String collection) {
            return dims.get(collection);
        }

        @Override
        public void ensureCollection(String collection, int vectorSize) {
            dims.putIfAbsent(collection, vectorSize);
            cols.computeIfAbsent(collection, k -> new LinkedHashMap<>());
        }

        @Override
        public void upsert(String collection, List<VectorPoint> points) {
            var map = cols.computeIfAbsent(collection, k -> new LinkedHashMap<>());
            for (VectorPoint p : points) {
                map.put(p.getId(), p);
            }
        }

        @Override
        public List<ScoredVectorPoint> search(String collection, float[] queryVector, int limit) {
            return search(collection, queryVector, limit, null, null);
        }

        @Override
        public List<ScoredVectorPoint> search(String collection, float[] queryVector, int limit,
                                              String field, Collection<String> fieldValues) {
            var map = cols.getOrDefault(collection, Map.of());
            List<ScoredVectorPoint> scored = new ArrayList<>();
            for (VectorPoint p : map.values()) {
                if (fieldValues != null && (p.getPayload() == null || !fieldValues.contains(p.getPayload().get(field)))) {
                    continue;
                }
                double cos = cosine(queryVector, p.getVector());
                scored.add(ScoredVectorPoint.builder().id(p.getId()).score(cos).payload(p.getPayload()).build());
            }
            scored.sort(Comparator.comparingDouble(ScoredVectorPoint::getScore).reversed());
            return scored.subList(0, Math.min(limit, scored.size()));
        }

        @Override
        public void clear(String collection) {
            cols.remove(collection);
            dims.remove(collection);
        }

        @Override
        public List<StoredPoint> listPoints(String collection) {
            List<StoredPoint> out = new ArrayList<>();
            for (VectorPoint p : cols.getOrDefault(collection, Map.of()).values()) {
                Map<String, String> pl = p.getPayload() == null ? Map.of() : p.getPayload();
                out.add(StoredPoint.builder().id(p.getId()).kind(pl.get("kind")).storyId(pl.get("storyId"))
                        .text(pl.get("text")).build());
            }
            return out;
        }

        @Override
        public void delete(String collection, List<String> ids) {
            var map = cols.get(collection);
            if (map != null && ids != null) {
                ids.forEach(map::remove);
            }
        }

        @Override
        public long count(String collection) {
            return cols.getOrDefault(collection, Map.of()).size();
        }

        private static double cosine(float[] a, float[] b) {
            double dot = 0, na = 0, nb = 0;
            for (int i = 0; i < Math.min(a.length, b.length); i++) {
                dot += a[i] * b[i];
                na += a[i] * a[i];
                nb += b[i] * b[i];
            }
            return (na == 0 || nb == 0) ? 0 : dot / (Math.sqrt(na) * Math.sqrt(nb));
        }
    }
}
