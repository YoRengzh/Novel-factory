package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcFactChange;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcProgress;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcReview;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.BibleFact;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 小幕三路混合记忆召回器（精确检索 + NVTB 向量检索 + 结构化事实检索）：
 * <ol>
 *   <li><b>精确检索</b>：保留原有 {@link HistoryManuscriptLookupService}，负责姓名、地点、编号、专有名词与连续问答；</li>
 *   <li><b>向量检索</b>：接入仓库内置 NVTB 向量能力（{@link VectorPassageSearcher}），负责同义表达、隐含关系与相似事件，
 *       每条命中均强制回到已提交正文段落与稿件哈希核实；</li>
 *   <li><b>结构化事实检索</b>：基于 {@link DynamicBible} 与 {@link FactLifecyclePolicy}，负责身份、状态、承诺和资产及其首末原文出处；</li>
 *   <li>三路结果按章段重叠去重合并，采用 RRF（Reciprocal Rank Fusion）重排，多路共中优先，最终以核实正文交选材与写手。</li>
 * </ol>
 */
public final class HybridMemoryRetriever {

    private static final double RRF_K = 60.0;
    private static final double WEIGHT_EXACT = 1.00;
    private static final double WEIGHT_VECTOR = 1.05;
    private static final double WEIGHT_STRUCTURED = 1.15;
    private static final double MULTI_CHANNEL_BONUS = 0.015;
    private static final double PLAN_VECTOR_MIN_SCORE = 0.55;

    /** 向量通道解耦接口：生产绑定 StoryMemoryService(NVTB)，离线/单测可自由注入或置空。 */
    @FunctionalInterface
    public interface VectorPassageSearcher {
        List<StoryMemoryService.MiniArcVectorHit> search(String query, int beforeChapter, int limit);
    }

    public enum Channel {
        EXACT,
        VECTOR,
        STRUCTURED_FACT
    }

    /** 三路召回可观测统计，用于日志与实验回放归因。 */
    public record ChannelStats(int nearHits, int queryExactHits, int exactLexicalHits,
                               int vectorRawHits, int vectorVerifiedHits,
                               int structuredFactSources, int fusedPassages) {
        public String summary() {
            return "near=" + nearHits + " query=" + queryExactHits + " exact=" + exactLexicalHits
                    + " vec=" + vectorVerifiedHits + "/" + vectorRawHits
                    + " factSrc=" + structuredFactSources + " fused=" + fusedPassages;
        }
    }

    public record HybridSelectionPool(List<MiniArcPlannerService.Candidate> candidates,
                                      List<BibleFact> structuredFacts,
                                      ChannelStats stats) {
    }

    private record RankedPassage(HistoryManuscriptLookupService.Passage passage,
                                 EnumSet<Channel> channels,
                                 double rrfScore) {
    }

    private HybridMemoryRetriever() {
    }

    /**
     * 构想后三路混合取证：合并精确检索、NVTB 向量语义检索与结构化事实检索，去重、RRF 排序并回正文核实。
     */
    public static HybridSelectionPool collectForSelection(List<ChapterSummaryEntity> history,
                                                          HistoryManuscriptLookupService lookup,
                                                          MiniArcPlannerService.ArcIdea idea,
                                                          String contextText,
                                                          int startChapter,
                                                          List<BibleFact> activeFacts,
                                                          VectorPassageSearcher vectorSearcher) {
        List<MiniArcPlannerService.Candidate> raw = new ArrayList<>();
        Map<String, BibleFact> activeByIdentity = new LinkedHashMap<>();
        if (activeFacts != null) {
            for (BibleFact f : activeFacts) {
                if (f != null && f.isActive()) {
                    activeByIdentity.put(DynamicBible.identityKey(f), f);
                }
            }
        }
        Map<Integer, String> committedHashes = committedManuscriptHashes(history, startChapter);

        // 0. 紧邻上幕 nearSources 原话直取（保持最高优先级 NEAR）
        List<HistoryManuscriptLookupService.Passage> nearList = new ArrayList<>();
        if (history != null && lookup != null) {
            ChapterSummaryEntity prev = null;
            for (ChapterSummaryEntity s : history) {
                if (s != null && Integer.valueOf(startChapter - 1).equals(s.getChapterNo())
                        && s.getArcReview() != null) {
                    prev = s;
                }
            }
            if (prev != null) {
                for (var near : prev.getArcReview().nearSourcesOrEmpty()) {
                    if (near == null || near.getChapterNo() == null || near.getParagraphStart() == null
                            || near.getParagraphEnd() == null) continue;
                    var pass = lookup.passagesForRange(near.getChapterNo(), near.getEndChapterNo(),
                            near.getParagraphStart(), near.getParagraphEnd());
                    if (pass != null) {
                        nearList.add(pass);
                    }
                }
            }
        }

        // 1. 结构化事实通道（STRUCTURED_FACT）：主体/事项/承诺匹配 + 进展出处 + 事实首末正文出处核实
        List<BibleFact> structuredFacts = selectStructuredFacts(activeFacts, contextText, 6000);
        List<HistoryManuscriptLookupService.Passage> structuredPassages = new ArrayList<>();
        Set<Integer> preferredChapters = new LinkedHashSet<>();

        if (history != null && lookup != null) {
            for (int i = history.size() - 1; i >= 0; i--) {
                ArcReview review = history.get(i).getArcReview();
                if (review == null) continue;
                for (ArcProgress p : review.progressOrEmpty()) {
                    if (p.getChapterNo() == null || StringUtils.isBlank(p.getEvidence())) continue;
                    double relevance = lexicalOverlap(p.getOutcome() + " " + p.getOutlineRef(), contextText);
                    if (relevance <= 0) continue;
                    var pass = lookup.sourceWindow(p.getChapterNo(), p.getEndChapterNo(),
                            p.getParagraphStart(), p.getParagraphEnd(), p.getEvidence());
                    if (pass != null) {
                        structuredPassages.add(pass);
                        preferredChapters.add(pass.chapterNo());
                    }
                }
            }

            Map<String, List<ArcFactChange>> byFact = new LinkedHashMap<>();
            for (ChapterSummaryEntity s : history) {
                if (s == null || s.getFactChanges() == null) continue;
                for (ArcFactChange ch : s.getFactChanges()) {
                    if (ch == null || StringUtils.isBlank(ch.getKey())) continue;
                    if (BibleFact.STATUS_PENDING_REVIEW.equalsIgnoreCase(ch.getStatus())) continue;
                    String groupKey = StringUtils.isNotBlank(ch.getFactId())
                            ? "F:" + ch.getFactId() : "K:" + DynamicBible.factKey(ch.getKey(), ch.getCategory());
                    byFact.computeIfAbsent(groupKey, k -> new ArrayList<>()).add(ch);
                }
            }
            for (var entry : byFact.entrySet()) {
                var changes = entry.getValue();
                ArcFactChange first = changes.get(0);
                ArcFactChange last = changes.get(changes.size() - 1);
                BibleFact current = activeByIdentity.get(entry.getKey());
                boolean ended = "END".equalsIgnoreCase(last.getOperation());
                boolean stillActive = !ended && current != null && StringUtils.isNotBlank(current.getValue());
                String value = stillActive ? current.getValue() : StringUtils.defaultIfBlank(last.getValue(), first.getValue());
                double rel = structuredFactRelevance(first.getKey(), first.getSubject(), first.getTopic(),
                        value, first.getCategory(), contextText);
                if (rel <= 0) continue;
                if (!stillActive) {
                    String result = ended ? "已结束" : "当时记为「" + last.getValue() + "」";
                    raw.add(new MiniArcPlannerService.Candidate("", "FACT_HISTORY", last.getChapterNo(),
                            "事项演变及最新结果（注意区分已结清与仍有效）",
                            "历史事项「" + first.getKey() + "」最新记录：" + result + "。", 4.0 + rel * 3, null));
                    if (last.getChapterNo() != null) preferredChapters.add(last.getChapterNo());
                }
                for (ArcFactChange change : first == last ? List.of(first) : List.of(first, last)) {
                    if (change.getChapterNo() == null) continue;
                    var pass = lookup.sourceWindow(change.getChapterNo(), change.getEndChapterNo(),
                            change.getParagraphStart(), change.getParagraphEnd(), change.getEvidence());
                    if (pass != null) {
                        structuredPassages.add(pass);
                        preferredChapters.add(pass.chapterNo());
                    }
                }
            }
        }

        // 2. 精确检索通道（EXACT）：排戏显式 queries 保底 + 构想子句稀疏词权检索
        List<HistoryManuscriptLookupService.Passage> queryPassages = new ArrayList<>();
        List<HistoryManuscriptLookupService.Passage> exactPassages = new ArrayList<>();
        if (lookup != null) {
            Set<Integer> pref = preferredChapters.isEmpty() ? null : preferredChapters;
            for (String q : idea.queries()) {
                if (StringUtils.isBlank(q)) continue;
                var found = lookup.search(q, 8, 4000, pref);
                List<HistoryManuscriptLookupService.Passage> sorted = new ArrayList<>(found);
                sorted.sort(Comparator.comparingDouble(HistoryManuscriptLookupService.Passage::score).reversed()
                        .thenComparingInt(HistoryManuscriptLookupService.Passage::chapterNo));
                Set<Integer> seenChaptersForQuery = new LinkedHashSet<>();
                int picked = 0;
                for (var pass : sorted) {
                    if (seenChaptersForQuery.add(pass.chapterNo()) && picked < 2) {
                        queryPassages.add(pass);
                        picked++;
                    }
                }
                for (var pass : found) {
                    if (lexicalOverlap(pass.text(), contextText) < 1) continue;
                    exactPassages.add(pass);
                }
            }

            List<String> conceptionQueries = new ArrayList<>();
            for (String clause : idea.conception().split("[，,；;。\\n]")) {
                if (clause.strip().length() >= 6 && conceptionQueries.size() < 12) {
                    conceptionQueries.add(clause.strip());
                }
            }
            if (conceptionQueries.isEmpty() && idea.queries().isEmpty()) {
                conceptionQueries.add(idea.conception());
            }
            for (String q : conceptionQueries) {
                var found = lookup.search(q, 24, 9000, pref);
                for (var pass : found) {
                    if (lexicalOverlap(pass.text(), contextText) < 1) continue;
                    exactPassages.add(pass);
                }
            }
        }

        // 3. NVTB 向量语义通道（VECTOR）：检索同义表达/相似事件，并强制回到已提交正文与哈希核实
        int vectorRawCount = 0;
        List<HistoryManuscriptLookupService.Passage> vectorVerified = new ArrayList<>();
        if (lookup != null && vectorSearcher != null && startChapter > 1) {
            List<String> vectorQueries = new ArrayList<>();
            if (StringUtils.isNotBlank(idea.conception())) {
                vectorQueries.add(idea.conception().strip());
            }
            for (String q : idea.queries()) {
                if (StringUtils.isNotBlank(q) && vectorQueries.size() < 4) {
                    vectorQueries.add(q.strip());
                }
            }
            Map<String, HistoryManuscriptLookupService.Passage> verifiedByKey = new LinkedHashMap<>();
            for (String vq : vectorQueries) {
                List<StoryMemoryService.MiniArcVectorHit> hits = vectorSearcher.search(vq, startChapter, 8);
                if (hits == null) continue;
                vectorRawCount += hits.size();
                for (StoryMemoryService.MiniArcVectorHit hit : hits) {
                    var verified = verifyVector(hit, startChapter, lookup, committedHashes);
                    if (verified == null) continue;
                    HistoryManuscriptLookupService.Passage scored = new HistoryManuscriptLookupService.Passage(
                            verified.chapterNo(), verified.startOffset(), verified.endOffset(),
                            verified.paragraphStart(), verified.paragraphEnd(), verified.text(),
                            hit.score(), verified.endChapterNo());
                    verifiedByKey.merge(scored.sourceKey(), scored,
                            (a, b) -> a.score() >= b.score() ? a : b);
                }
            }
            vectorVerified.addAll(verifiedByKey.values());
            vectorVerified.sort(Comparator.comparingDouble(HistoryManuscriptLookupService.Passage::score).reversed());
        }

        // 4. 三路合并、去重与 RRF 融合排序
        List<HistoryManuscriptLookupService.Passage> dedupNear = lookup == null ? List.of() : lookup.deduplicatePassages(nearList);
        List<HistoryManuscriptLookupService.Passage> dedupQuery = lookup == null ? List.of() : lookup.deduplicatePassages(queryPassages);
        for (var pass : dedupNear) {
            raw.add(originalCandidate("NEAR", pass, pass.score() + lexicalOverlap(pass.text(), contextText)));
        }
        for (var pass : dedupQuery) {
            raw.add(queryHitCandidate(pass));
        }

        List<RankedPassage> fused = fuseChannelsWithRrf(lookup, structuredPassages, exactPassages, vectorVerified, contextText);
        for (RankedPassage rp : fused) {
            // 放缩 RRF 分数以便与既有排序量纲协调，同时反映多路融合排序
            double displayScore = rp.rrfScore() * 100.0 + lexicalOverlap(rp.passage().text(), contextText) * 0.25;
            String label = channelSourceLabel(rp.passage(), rp.channels());
            raw.add(new MiniArcPlannerService.Candidate("", "ORIGINAL", rp.passage().chapterNo(),
                    label, rp.passage().text(), displayScore, rp.passage(),
                    rp.channels().size() == 1 && rp.channels().contains(Channel.VECTOR)));
        }

        ChannelStats stats = new ChannelStats(dedupNear.size(), dedupQuery.size(), exactPassages.size(),
                vectorRawCount, vectorVerified.size(), structuredPassages.size(), fused.size());
        return new HybridSelectionPool(raw, structuredFacts, stats);
    }

    /**
     * 排戏前远期语义记忆轻量召回（仅当 NVTB 向量通道可用且命中高置信远期原文时返回，≤ 2 条 / ≤ 420 字）：
     * 避开紧邻上幕（已由上幕正文节选直供），仅补充跨度更早、与本幕大纲/上幕结果高度相关的已核实正文证据。
     */
    public static String recallRemoteEvidenceForPlanning(List<ChapterSummaryEntity> history,
                                                         HistoryManuscriptLookupService lookup,
                                                         String focusQuery,
                                                         int startChapter,
                                                         Integer prevArcStartChapter,
                                                         VectorPassageSearcher vectorSearcher,
                                                         int maxChars) {
        if (lookup == null || vectorSearcher == null || StringUtils.isBlank(focusQuery)
                || startChapter <= 2 || maxChars < 80) {
            return "";
        }
        int remoteCeiling = prevArcStartChapter == null ? startChapter - 1
                : Math.min(prevArcStartChapter, startChapter - 1);
        if (remoteCeiling <= 1) {
            return "";
        }
        Map<Integer, String> committedHashes = committedManuscriptHashes(history, startChapter);
        List<StoryMemoryService.MiniArcVectorHit> hits = vectorSearcher.search(focusQuery.strip(), remoteCeiling, 6);
        if (hits == null || hits.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("【相关历史正文线索（向量召回并经正文核实）】");
        int baseLen = sb.length();
        int count = 0;
        Set<Integer> usedChapters = new LinkedHashSet<>();
        for (StoryMemoryService.MiniArcVectorHit hit : hits) {
            if (count >= 2) break;
            if (hit == null || hit.score() < PLAN_VECTOR_MIN_SCORE || usedChapters.contains(hit.chapterNo())) continue;
            var verified = verifyVector(hit, remoteCeiling, lookup, committedHashes);
            if (verified == null) continue;
            String snippet = StringUtils.abbreviate(verified.text().replace('\n', ' ').strip(), 160);
            String line = "\n- 第" + verified.chapterNo() + "章第" + verified.paragraphStart() + "段：" + snippet;
            if (sb.length() + line.length() > maxChars) continue;
            usedChapters.add(hit.chapterNo());
            sb.append(line);
            count++;
        }
        return sb.length() > baseLen ? sb.toString() : "";
    }

    /** 结构化事实检索：除词面重合外，支持主体 subject、规范事项 topic 与未兑现承诺加成。 */
    public static List<BibleFact> selectStructuredFacts(List<BibleFact> facts, String context, int maxChars) {
        if (facts == null || facts.isEmpty()) {
            return List.of();
        }
        record Scored(BibleFact fact, double score) {
        }
        List<Scored> ranked = new ArrayList<>();
        for (BibleFact f : facts) {
            if (f == null || !f.isActive() || StringUtils.isBlank(f.getKey()) || StringUtils.isBlank(f.getValue())) {
                continue;
            }
            if (Integer.valueOf(0).equals(f.getChapterNo())
                    && Set.of("主人公", "主要人物", "世界观与处境").contains(f.getKey())) {
                continue;
            }
            var binding = FactLifecyclePolicy.resolve(f);
            double score = structuredFactRelevance(f.getKey(), binding.subject(), binding.topic(),
                    f.getValue(), f.getCategory(), context);
            if ("AUTHOR".equalsIgnoreCase(f.getSource()) && score > 0) {
                score += 2.0;
            }
            if (score > 0) {
                ranked.add(new Scored(f, score));
            }
        }
        ranked.sort((a, b) -> {
            int cmp = Double.compare(b.score(), a.score());
            if (cmp != 0) return cmp;
            return Comparator.comparing((Scored s) -> s.fact().getChapterNo(),
                    Comparator.nullsLast(Comparator.reverseOrder())).compare(a, b);
        });
        List<BibleFact> chosen = new ArrayList<>();
        int used = 0;
        for (Scored s : ranked) {
            BibleFact f = s.fact();
            int len = f.getKey().length() + f.getValue().length() + 24;
            if (used + len > maxChars) continue;
            chosen.add(f.copy());
            used += len;
        }
        return chosen;
    }

    private static double structuredFactRelevance(String key, String subject, String topic,
                                                  String value, String category, String context) {
        if (StringUtils.isBlank(context)) {
            return 0;
        }
        double score = 0;
        if (StringUtils.isNotBlank(key) && context.contains(key)) {
            score += 8.0;
        }
        if (StringUtils.isNotBlank(subject) && subject.length() >= 2 && context.contains(subject)) {
            score += 2.5;
        }
        if (StringUtils.isNotBlank(topic) && topic.length() >= 2 && context.contains(topic)) {
            score += 3.0;
        }
        Set<String> tokens = HistoryManuscriptLookupService.tokens(
                StringUtils.defaultString(key) + " " + StringUtils.defaultString(value));
        for (String t : tokens) {
            if (context.contains(t)) {
                score += 1.0;
            }
        }
        if (score > 0 && "AGREEMENT".equalsIgnoreCase(category)) {
            score += 2.0;
        }
        return score;
    }

    private static List<RankedPassage> fuseChannelsWithRrf(HistoryManuscriptLookupService lookup,
                                                           List<HistoryManuscriptLookupService.Passage> structured,
                                                           List<HistoryManuscriptLookupService.Passage> exact,
                                                           List<HistoryManuscriptLookupService.Passage> vector,
                                                           String contextText) {
        if (lookup == null) {
            return List.of();
        }
        List<HistoryManuscriptLookupService.Passage> dedupStruct = sortForRank(lookup.deduplicatePassages(structured), contextText);
        List<HistoryManuscriptLookupService.Passage> dedupExact = sortForRank(lookup.deduplicatePassages(exact), contextText);
        List<HistoryManuscriptLookupService.Passage> dedupVector = new ArrayList<>(lookup.deduplicatePassages(vector));
        dedupVector.sort(Comparator.comparingDouble(HistoryManuscriptLookupService.Passage::score).reversed());

        List<HistoryManuscriptLookupService.Passage> all = new ArrayList<>();
        all.addAll(dedupStruct);
        all.addAll(dedupExact);
        all.addAll(dedupVector);
        List<HistoryManuscriptLookupService.Passage> unified = lookup.deduplicatePassages(all);

        List<RankedPassage> out = new ArrayList<>(unified.size());
        for (HistoryManuscriptLookupService.Passage p : unified) {
            EnumSet<Channel> channels = EnumSet.noneOf(Channel.class);
            double rrf = 0.0;
            int rankS = findOverlappingRank(p, dedupStruct);
            if (rankS >= 0) {
                channels.add(Channel.STRUCTURED_FACT);
                rrf += WEIGHT_STRUCTURED / (RRF_K + rankS + 1);
            }
            int rankE = findOverlappingRank(p, dedupExact);
            if (rankE >= 0) {
                channels.add(Channel.EXACT);
                rrf += WEIGHT_EXACT / (RRF_K + rankE + 1);
            }
            int rankV = findOverlappingRank(p, dedupVector);
            if (rankV >= 0) {
                channels.add(Channel.VECTOR);
                rrf += WEIGHT_VECTOR / (RRF_K + rankV + 1);
            }
            if (channels.size() >= 2) {
                rrf += MULTI_CHANNEL_BONUS * (channels.size() - 1);
            }
            if (!channels.isEmpty()) {
                out.add(new RankedPassage(p, channels, rrf));
            }
        }
        out.sort(Comparator.comparingDouble(RankedPassage::rrfScore).reversed()
                .thenComparingInt(rp -> rp.passage().chapterNo()));
        return out;
    }

    private static List<HistoryManuscriptLookupService.Passage> sortForRank(List<HistoryManuscriptLookupService.Passage> list,
                                                                            String contextText) {
        List<HistoryManuscriptLookupService.Passage> sorted = new ArrayList<>(list);
        sorted.sort(Comparator.comparingDouble(
                (HistoryManuscriptLookupService.Passage p) -> p.score() + lexicalOverlap(p.text(), contextText)).reversed());
        return sorted;
    }

    private static int findOverlappingRank(HistoryManuscriptLookupService.Passage target,
                                           List<HistoryManuscriptLookupService.Passage> channelList) {
        for (int i = 0; i < channelList.size(); i++) {
            if (target.overlaps(channelList.get(i))) {
                return i;
            }
        }
        return -1;
    }

    // 旧摘要可缺哈希，但必须有提交记录，且向量点和本次实际读到的稿件必须同版。
    private static HistoryManuscriptLookupService.Passage verifyVector(
            StoryMemoryService.MiniArcVectorHit hit, int beforeChapter, HistoryManuscriptLookupService lookup,
            Map<Integer, String> committed) {
        if (hit == null || !Double.isFinite(hit.score()) || hit.chapterNo() <= 0 || hit.chapterNo() >= beforeChapter
                || hit.paragraphStart() < 1 || hit.paragraphEnd() < hit.paragraphStart()) return null;
        int n = hit.chapterNo();
        String hash = hit.manuscriptHash();
        String expected = committed.get(n);
        if (!committed.containsKey(n) || StringUtils.isBlank(hash) || !hash.equals(lookup.manuscriptHash(n))
                || StringUtils.isNotBlank(expected) && !hash.equals(expected)) {
            org.slf4j.LoggerFactory.getLogger(HybridMemoryRetriever.class).debug(
                    "跳过向量 chapter={} reason={}", n, !committed.containsKey(n) ? "未确认提交"
                            : StringUtils.isBlank(hash) ? "点缺少版本，需重建" : "稿件版本不符");
            return null;
        }
        return lookup.passagesForParagraphs(n, hit.paragraphStart(), hit.paragraphEnd());
    }

    private static Map<Integer, String> committedManuscriptHashes(List<ChapterSummaryEntity> history, int beforeChapter) {
        Map<Integer, String> map = new HashMap<>();
        if (history == null) return map;
        for (ChapterSummaryEntity s : history) {
            if (s != null && s.getChapterNo() != null && s.getChapterNo() < beforeChapter) {
                if (StringUtils.isNotBlank(s.getManuscriptHash())) map.put(s.getChapterNo(), s.getManuscriptHash());
                else map.putIfAbsent(s.getChapterNo(), "");
            }
        }
        return map;
    }

    private static String channelSourceLabel(HistoryManuscriptLookupService.Passage pass, EnumSet<Channel> channels) {
        String range = pass.chapterNo() == pass.endChapterNo() ? String.valueOf(pass.chapterNo())
                : pass.chapterNo() + "至" + pass.endChapterNo();
        if (channels.size() == 1 && channels.contains(Channel.VECTOR)) {
            return "此前正文原文（语义召回已核实） · 第" + range + "章";
        }
        return "此前正文原文 · 第" + range + "章";
    }

    private static MiniArcPlannerService.Candidate queryHitCandidate(HistoryManuscriptLookupService.Passage pass) {
        String range = pass.chapterNo() == pass.endChapterNo() ? String.valueOf(pass.chapterNo())
                : pass.chapterNo() + "至" + pass.endChapterNo();
        return new MiniArcPlannerService.Candidate("", "QUERY_HIT", pass.chapterNo(),
                "此前正文原文 · 第" + range + "章", pass.text(), pass.score(), pass);
    }

    private static MiniArcPlannerService.Candidate originalCandidate(String kind,
                                                                     HistoryManuscriptLookupService.Passage pass,
                                                                     double score) {
        String range = pass.chapterNo() == pass.endChapterNo() ? String.valueOf(pass.chapterNo())
                : pass.chapterNo() + "至" + pass.endChapterNo();
        return new MiniArcPlannerService.Candidate("", kind, pass.chapterNo(),
                "此前正文原文 · 第" + range + "章", pass.text(), score, pass);
    }

    private static double lexicalOverlap(String a, String b) {
        Set<String> tokensA = HistoryManuscriptLookupService.tokens(a);
        if (tokensA.isEmpty() || StringUtils.isBlank(b)) return 0;
        double hit = 0;
        for (String t : tokensA) {
            if (b.contains(t)) hit++;
        }
        return hit;
    }
}
