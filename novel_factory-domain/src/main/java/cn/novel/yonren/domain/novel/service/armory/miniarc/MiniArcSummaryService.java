package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcFactChange;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcNearSource;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcProgress;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.BibleFact;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.quality.MechanismUsageReview;
import cn.novel.yonren.domain.novel.service.armory.StoryCommandAssembler;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier;
import cn.novel.yonren.domain.novel.service.armory.quality.EvidenceMatch;
import cn.novel.yonren.types.enums.ModelScene;
import cn.novel.yonren.types.enums.ResponseCode;
import cn.novel.yonren.types.exception.AppException;
import cn.novel.yonren.types.utils.JsonParseFallback;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 小幕记忆整理：
 * <ul>
 *   <li>新整幕流程：整幕写完后一次读实稿，返回分章概述、自然切点、必要事实变更、稀疏进展与主线时间；
 *       按最终章界拼接幕回顾。</li>
 *   <li>旧格式兼容：保留旧章编辑回流所需的单章轻量摘要解析。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MiniArcSummaryService {

    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(com.fasterxml.jackson.core.json.JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
            .enable(com.fasterxml.jackson.databind.MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private final LlmGateway llmGateway;

    // ==================== 新整幕流程 ====================

    public record OldFactRef(String ref, BibleFact fact) {
    }

    public record ArcReviewResult(ArcReviewOutput output, List<OldFactRef> oldFactRefs) {
    }

    public record ArcDomainArtifacts(List<ArcFactChange> factChanges, List<ArcProgress> progress,
                                     MiniArcClock.ArcTime arcTime, String result,
                                     List<ArcNearSource> nearSources) {
        public ArcDomainArtifacts(List<ArcFactChange> factChanges, List<ArcProgress> progress,
                                  MiniArcClock.ArcTime arcTime) {
            this(factChanges, progress, arcTime, null, null);
        }
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ArcReviewOutput {
        private String result;
        private List<NearSourceItem> nearSources;
        private List<MiniArcSplitter.CutItem> chapters;
        private List<FactUpdateItem> factUpdates;
        private List<ProgressItem> progress;
        private String timePoint;
        private String timePointEvidence;
        private Integer timeParagraph;
        private Integer deltaDays;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class NearSourceItem {
        private Integer paragraphStart;
        private Integer paragraphEnd;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FactUpdateItem {
        private String ref;
        private String key;
        private String category;
        private String value;
        private String operation;
        private Integer paragraphStart;
        private Integer paragraphEnd;
        private String evidence;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ProgressItem {
        private String outlineRef;
        private String outcome;
        private Integer paragraphStart;
        private Integer paragraphEnd;
    }

    private record Locator(String quote, int chapterNo, Integer endChapterNo, int localStart, int localEnd) {
    }

    private record FactSourceResult(Locator locator, String rejectReason) {
        static FactSourceResult ok(Locator locator) {
            return new FactSourceResult(locator, null);
        }

        static FactSourceResult reject(String reason) {
            return new FactSourceResult(null, reason);
        }
    }

    /** 整幕整理一次调用：返回分章概述、变更、进展与时间。解析失败重试一次。 */
    public ArcReviewResult summarizeArc(StoryVO storyVO, String rawArcText, int startChapter,
                                        String prevTimeLabel, String outlineHint,
                                        List<BibleFact> activeFacts, Map<String, String> usedPromptMap,
                                        List<Integer> fixedEnds) {
        List<MiniArcSplitter.ParagraphSpan> spans = MiniArcSplitter.paragraphs(rawArcText);
        if (spans.isEmpty()) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(), "第 " + startChapter + " 章起整幕正文为空，无法整理");
        }
        List<BibleFact> promptFacts = selectSummaryFacts(activeFacts, rawArcText, 6000);
        List<OldFactRef> refs = new ArrayList<>();
        for (int i = 0; i < promptFacts.size(); i++) {
            refs.add(new OldFactRef("B" + (i + 1), promptFacts.get(i)));
        }
        String factBlock = renderOldFactBlock(refs);

        long targetChapterChars = storyVO != null && storyVO.getDefaults() != null
                && storyVO.getDefaults().getTotalCount() != null && storyVO.getDefaults().getTotalCount() > 0
                ? storyVO.getDefaults().getTotalCount() : 2000L;
        String numbered = numberParagraphs(spans);
        String prompt = buildArcReviewPrompt(prevTimeLabel, outlineHint, factBlock, numbered, fixedEnds,
                targetChapterChars);
        if (mechanismEnabled(storyVO)) {
            prompt += "\n每个 chapters 元素另加 cheatMechanismEvidence。只有实际运用「"
                    + StringUtils.defaultIfBlank(storyVO.getFeatures().getCheatMechanismName(), "主角的特殊能力")
                    + "」并影响行动或结果时，填本章含使用动作的连续正文短引文（不含段号，最多"
                    + MechanismUsageReview.MAX_EVIDENCE_CHARS + "字，逐字复制一个短句，不要用省略号拼接），仅提及、设想或未使用填 null。";
        }
        String label = "mini-arc-summary-第" + startChapter + "章";
        if (usedPromptMap != null) {
            usedPromptMap.put(label + ":system", arcReviewSystemPrompt());
            usedPromptMap.put(label + ":user", prompt);
        }
        String lastRaw = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                String raw = llmGateway.complete(storyVO == null ? null : storyVO.getModule(), LlmCall.builder()
                        .systemPrompt(arcReviewSystemPrompt())
                        .userPrompt(attempt == 1 ? prompt : prompt + (fixedEnds.isEmpty()
                                ? "\n\n请补全章界与各章概述，按顺序覆盖到第" + spans.size() + "段。"
                                : "\n\n章界已固定。chapters 只能有 " + fixedEnds.size()
                                + " 项，end 必须依次为 " + fixedEnds + "，禁止另行拆章。"))
                        .label(label)
                        .scene(ModelScene.CHAPTER_SUMMARY)
                        .jsonMode(true)
                        .build());
                lastRaw = raw;
                ArcReviewOutput out = JsonParseFallback.parseComplete(raw, MiniArcSummaryService::readArcReview);
                if (completeReview(out, spans.size(), fixedEnds)) {
                    if (attempt == 1 && mechanismEnabled(storyVO) && out.getChapters().stream()
                            .map(MiniArcSplitter.CutItem::getCheatMechanismEvidence).filter(StringUtils::isNotBlank)
                            .anyMatch(quote -> !rawArcText.contains(quote.strip()))) {
                        prompt += "\n上次的机制引文无法逐字定位。请只复制原文中的连续短句，不得改写或拼接，找不到则填 null。";
                        if (usedPromptMap != null) usedPromptMap.put(label + ":evidence-retry", prompt);
                        continue;
                    }
                    return new ArcReviewResult(out, refs);
                }
                log.warn("小幕整幕整理第 {}/2 次章界或章概述不完整，chapterNo={}", attempt, startChapter);
            } catch (Exception e) {
                LlmErrorClassifier.rethrowControlSignal(e);
                log.warn("小幕整幕整理第 {}/2 次调用异常，chapterNo={}: {}", attempt, startChapter, e.getMessage());
                if (!LlmErrorClassifier.classify(e).isRetryable()) {
                    break;
                }
            }
        }
        throw new AppException(ResponseCode.UN_ERROR.getCode(),
                "第 " + startChapter + " 章起整幕整理彻底失败（草稿已保留在 run 目录，未发布），本批终止可续写重试。"
                        + (StringUtils.isBlank(lastRaw) ? "" : " 原始输出：" + StringUtils.left(lastRaw, 200)));
    }

    private static boolean mechanismEnabled(StoryVO vo) {
        return vo != null && vo.getFeatures() != null && Boolean.TRUE.equals(vo.getFeatures().getHasCheatMechanism());
    }

    /** 原始切点可能被合并，按最终分章界限与定稿原文核验，不能把后一章的使用计到前一章。 */
    public static void bindMechanism(StoryVO vo, ChapterSummaryEntity summary, MiniArcSplitter.ChapterSlice slice,
                                     List<MiniArcSplitter.CutItem> cuts) {
        String quote = mechanismEvidence(vo, slice, cuts);
        if (quote != null) {
            summary.setCheatMechanismUsed(true);
            summary.setCheatMechanismEvidence(quote);
        }
    }

    private static String mechanismEvidence(StoryVO vo, MiniArcSplitter.ChapterSlice slice,
                                            List<MiniArcSplitter.CutItem> cuts) {
        if (!mechanismEnabled(vo)) return null;
        for (var cut : cuts) {
            if (cut.getEnd() < slice.startParagraph() || cut.getEnd() > slice.endParagraph()
                    || StringUtils.isBlank(cut.getCheatMechanismEvidence())) continue;
            String evidence = cut.getCheatMechanismEvidence().strip();
            // 整段引文必须先逐字定位，不能截掉模型编造的后半段而误认命中。
            if (!slice.content().contains(evidence)) continue;
            int limit = MechanismUsageReview.MAX_EVIDENCE_CHARS;
            if (evidence.codePointCount(0, evidence.length()) > limit) {
                int end = evidence.offsetByCodePoints(0, limit);
                int sentence = evidence.lastIndexOf('。', end - 1);
                evidence = evidence.substring(0, sentence >= 8 ? sentence + 1 : end);
            }
            String quote = cn.novel.yonren.domain.novel.service.armory.memory.ConsistencyIndexService
                    .locateMechanismUsageEvidence(evidence, slice.content(),
                            StringUtils.defaultString(vo.getFeatures().getCheatMechanismName()));
            if (quote != null) return quote;
        }
        return null;
    }

    /** 仅执行作者明确指定名称与频次的机制。按最终章界滚动核算，合并的小节共用一次使用证据。 */
    public static String missingMechanism(StoryVO vo, List<ChapterSummaryEntity> history,
                                          List<MiniArcSplitter.ChapterSlice> slices, List<MiniArcSplitter.CutItem> cuts) {
        if (!mechanismEnabled(vo) || slices.isEmpty()) return "";
        var name = StoryCommandAssembler.mechanismIdentifier(vo.getFeatures().getCheatMechanismName());
        var interval = StoryCommandAssembler.explicitCheatUsageInterval(vo.getFeatures().getCheatUsageInterval());
        if (name == null || interval == null) return "";
        int last = history.stream().filter(s -> s.getChapterNo() != null && s.getChapterNo() < slices.get(0).chapterNo()
                && Boolean.TRUE.equals(s.getCheatMechanismUsed())).mapToInt(ChapterSummaryEntity::getChapterNo).max().orElse(0);
        for (var slice : slices) {
            if (mechanismEvidence(vo, slice, cuts) != null) last = slice.chapterNo();
            if (slice.chapterNo() - last >= interval) {
                return "截至第 " + slice.chapterNo() + " 章，未找到「" + name + "」在最近 " + interval + " 章实际使用的正文引文。";
            }
        }
        return "";
    }

    private static boolean completeReview(ArcReviewOutput out, int last, List<Integer> fixedEnds) {
        if (out == null || out.getChapters() == null) return false;
        int previous = 0;
        for (var cut : out.getChapters()) {
            if (cut == null || cut.getEnd() == null || cut.getEnd() <= previous
                    || StringUtils.isBlank(cut.getSummary())) return false;
            previous = cut.getEnd();
        }
        return previous == last && (fixedEnds.isEmpty() || fixedEnds.equals(
                out.getChapters().stream().map(MiniArcSplitter.CutItem::getEnd).toList()));
    }

    /** 将模型输出绑定到实际分章与定稿原文：切点映射、来源段转实际章号、逐字证据核对、分配 factId 与末时钟。 */
    public ArcDomainArtifacts mapArtifacts(ArcReviewResult result, String rawArcText,
                                           List<MiniArcSplitter.ChapterSlice> slices,
                                           StoryClock prevClock, StoryDate prevDate,
                                           String fallbackOutlineRef) {
        ArcReviewOutput out = result.output();
        List<MiniArcSplitter.ParagraphSpan> spans = MiniArcSplitter.paragraphs(rawArcText);
        Map<String, String> identityByRef = new HashMap<>();
        Map<String, BibleFact> active = new LinkedHashMap<>();
        Set<String> usedIds = new LinkedHashSet<>();
        for (OldFactRef item : result.oldFactRefs()) {
            String identity = DynamicBible.identityKey(item.fact());
            identityByRef.put(item.ref().toUpperCase(Locale.ROOT), identity);
            active.put(identity, item.fact().copy());
            if (StringUtils.isNotBlank(item.fact().getFactId())) {
                usedIds.add(item.fact().getFactId());
            }
        }
        int arcStartChapter = (slices != null && !slices.isEmpty()) ? slices.get(0).chapterNo() : 0;
        Map<Integer, Integer> seqByChapter = new HashMap<>();
        List<ArcFactChange> factChanges = new ArrayList<>();
        if (out.getFactUpdates() != null) {
            for (FactUpdateItem u : out.getFactUpdates()) {
                if (u == null) continue;
                String op = StringUtils.defaultIfBlank(u.getOperation(), "SET").trim().toUpperCase(Locale.ROOT);
                boolean end = "END".equals(op);
                String ref = StringUtils.trimToNull(u.getRef());
                if ("SET".equals(op) && "null".equalsIgnoreCase(ref)) ref = null;
                // 编号指向稳定身份，同幕后续更新与已重放的最新值比较。
                BibleFact target = ref == null ? null : active.get(identityByRef.get(ref.toUpperCase(Locale.ROOT)));
                if (target == null && (end || ref != null)) {
                    log.warn("整幕整理拒绝事实变更：arcStart={}, op={}, ref={}, key={}, reason=未命中有效旧项",
                            arcStartChapter, op, ref, u.getKey());
                    continue;
                }
                if (target != null && !Objects.equals(target.getKey(), StringUtils.trimToNull(u.getKey()))) {
                    log.warn("整幕整理拒绝事实变更：arcStart={}, op={}, ref={}, key={}, reason=事项名不符(保留「{}」)",
                            arcStartChapter, op, ref, u.getKey(), target.getKey());
                    continue;
                }
                String value = end ? null : StringUtils.trimToNull(u.getValue());
                if (!end && (value == null || target != null && value.equals(target.getValue()))) continue;

                FactSourceResult source = locateFactSource(rawArcText, spans, slices,
                        u.getParagraphStart(), u.getParagraphEnd(), u.getEvidence(), target != null);
                if (source.locator() == null) {
                    log.warn("整幕整理拒绝事实变更：arcStart={}, op={}, ref={}, key={}, reason={}",
                            arcStartChapter, op, ref, u.getKey(), source.rejectReason());
                    continue;
                }
                Locator loc = source.locator();

                String factId;
                String key;
                String category;
                if (target != null) {
                    factId = target.getFactId();
                    key = target.getKey();
                    category = target.getCategory();
                } else {
                    if (StringUtils.isBlank(u.getKey())) continue;
                    category = StringUtils.defaultIfBlank(u.getCategory(), "OTHER");
                    key = DynamicBible.factKey(u.getKey(), category);
                    if (StringUtils.isBlank(key)) {
                        continue;
                    }
                    // 引文可空。只去掉同一出处的重复提交，不按名称合并不同来源的往来。
                    if (factChanges.stream().anyMatch(c -> key.equals(c.getKey()) && value.equals(c.getValue())
                            && c.getChapterNo() == loc.chapterNo() && Objects.equals(c.getEndChapterNo(), loc.endChapterNo())
                            && c.getParagraphStart() == loc.localStart() && c.getParagraphEnd() == loc.localEnd()
                            && Objects.equals(c.getEvidence(), loc.quote()))) continue;
                    factId = allocateFactId(loc.chapterNo(), usedIds, seqByChapter);
                }
                ArcFactChange change = new ArcFactChange(key, category, value, end ? "END" : "SET", loc.quote(), loc.chapterNo(),
                        factId, loc.endChapterNo(), loc.localStart(), loc.localEnd());
                factChanges.add(change);
                DynamicBible.applyReplayChange(active, change, loc.chapterNo());
            }
        }

        List<ArcProgress> progress = new ArrayList<>();
        Set<String> progressKeys = new LinkedHashSet<>();
        int progressChars = 0;
        if (out.getProgress() != null) {
            for (ProgressItem p : out.getProgress()) {
                if (p == null || StringUtils.isBlank(p.getOutcome())) continue;
                Locator loc = locateSource(rawArcText, spans, slices, p.getParagraphStart(), p.getParagraphEnd(), null);
                if (loc == null) {
                    log.warn("整幕整理进展来源无法在本幕定稿定位，已忽略：{}", StringUtils.left(p.getOutcome(), 40));
                    continue;
                }
                String outlineRef = StringUtils.isNotBlank(p.getOutlineRef())
                        ? StringUtils.left(p.getOutlineRef().strip(), 120) : StringUtils.defaultString(fallbackOutlineRef);
                String outcome = p.getOutcome().strip();
                String dedupKey = outlineRef.replaceAll("\\s+", "") + "|" + outcome.replaceAll("\\s+", "");
                if (!progressKeys.add(dedupKey)) continue;
                String excerpt = MiniArcSplitter.rangeText(rawArcText, spans, p.getParagraphStart(),
                        p.getParagraphEnd() == null ? p.getParagraphStart() : p.getParagraphEnd());
                int cost = outlineRef.length() + outcome.length() + excerpt.length() + 20;
                if (progressChars + cost > 2400 && !progress.isEmpty()) continue;
                progress.add(ArcProgress.builder()
                        .outlineRef(outlineRef)
                        .outcome(outcome)
                        .chapterNo(loc.chapterNo())
                        .endChapterNo(loc.endChapterNo())
                        .paragraphStart(loc.localStart())
                        .paragraphEnd(loc.localEnd())
                        .evidence(excerpt)
                        .build());
                progressChars += cost;
            }
        }

        List<ArcNearSource> nearSources = new ArrayList<>();
        Set<String> nearKeys = new LinkedHashSet<>();
        if (out.getNearSources() != null) {
            for (NearSourceItem item : out.getNearSources()) {
                if (item == null) continue;
                Locator loc = locateSource(rawArcText, spans, slices,
                        item.getParagraphStart(), item.getParagraphEnd(), null);
                if (loc == null) continue;
                String key = loc.chapterNo() + ":" + loc.localStart() + "-"
                        + (loc.endChapterNo() == null ? loc.chapterNo() : loc.endChapterNo()) + ":" + loc.localEnd();
                if (!nearKeys.add(key)) continue;
                nearSources.add(ArcNearSource.builder()
                        .chapterNo(loc.chapterNo())
                        .endChapterNo(loc.endChapterNo())
                        .paragraphStart(loc.localStart())
                        .paragraphEnd(loc.localEnd())
                        .build());
            }
        }
        String resultText = out.getResult() == null ? null : out.getResult().strip();
        String resolvedTimePoint = out.getTimePoint();
        String resolvedTimeEvidence = out.getTimePointEvidence();
        Integer timeParagraph = out.getTimeParagraph();
        if (timeParagraph != null && timeParagraph >= 1 && timeParagraph <= spans.size()) {
            String paragraphText = spans.get(timeParagraph - 1).text();
            // 优先用指向段内更窄的逐字原句；缺段号或原句不在段内时才用整段
            if (StringUtils.isBlank(resolvedTimeEvidence)
                    || !StringUtils.defaultString(paragraphText).contains(resolvedTimeEvidence)) {
                resolvedTimeEvidence = paragraphText;
            }
        }
        MiniArcClock.ArcTime arcTime = MiniArcClock.resolveArcTime(prevClock, prevDate,
                resolvedTimePoint, resolvedTimeEvidence, out.getDeltaDays(), rawArcText);
        return new ArcDomainArtifacts(factChanges.isEmpty() ? null : factChanges,
                progress.isEmpty() ? null : progress, arcTime, resultText,
                nearSources.isEmpty() ? null : nearSources);
    }

    /** 由最终稿整理输出组装末章 ArcReview；正常生成与编辑回流共用。 */
    public static ChapterSummaryEntity.ArcReview buildArcReview(List<MiniArcSplitter.ChapterSlice> slices,
                                                               ArcDomainArtifacts artifacts,
                                                               List<String> bibleUnitIds, String bibleSourceHash) {
        return ChapterSummaryEntity.ArcReview.builder()
                .startChapter(slices.get(0).chapterNo())
                .brief(slices.stream().map(s -> "第" + s.chapterNo() + "章：" + s.summary())
                        .collect(Collectors.joining("\n")))
                .result(artifacts.result())
                .nearSources(artifacts.nearSources())
                .progress(artifacts.progress())
                .bibleUnitIds(bibleUnitIds)
                .bibleSourceHash(bibleSourceHash)
                .build();
    }

    private static String allocateFactId(int chapterNo, Set<String> usedIds, Map<Integer, Integer> seqByChapter) {
        int seq = seqByChapter.getOrDefault(chapterNo, 0);
        String candidate;
        do {
            seq++;
            candidate = chapterNo + "-" + seq;
        } while (usedIds.contains(candidate));
        seqByChapter.put(chapterNo, seq);
        usedIds.add(candidate);
        return candidate;
    }

    private static FactSourceResult locateFactSource(String rawArcText, List<MiniArcSplitter.ParagraphSpan> spans,
                                                     List<MiniArcSplitter.ChapterSlice> slices,
                                                     Integer paragraphStart, Integer paragraphEnd,
                                                     String rawEvidenceInput, boolean existingFact) {
        String ev = StringUtils.trimToNull(rawEvidenceInput);
        boolean hasPosition = paragraphStart != null || paragraphEnd != null;
        if (!hasPosition) {
            if (existingFact) {
                return FactSourceResult.reject("旧项变更缺少有效段号");
            }
            if (ev == null) {
                return FactSourceResult.reject("新增项缺少段号与引文");
            }
            if (ev.length() > EvidenceMatch.STATE_EVIDENCE_MAX_LENGTH) {
                return FactSourceResult.reject("引文超长(" + ev.length() + "字)");
            }
            EvidenceMatch.Span span = EvidenceMatch.uniqueSpan(ev, rawArcText);
            if (span == null) {
                return FactSourceResult.reject("无段号时无法在正文唯一定位引文");
            }
            String matched = rawArcText.substring(span.start(), span.end());
            if (matched.length() > EvidenceMatch.STATE_EVIDENCE_MAX_LENGTH) {
                return FactSourceResult.reject("原稿回取引文超长(" + matched.length() + "字)");
            }
            int ps = -1;
            int pe = -1;
            for (MiniArcSplitter.ParagraphSpan p : spans) {
                if (ps < 0 && p.end() > span.start()) {
                    ps = p.number();
                }
                if (p.start() < span.end()) {
                    pe = p.number();
                }
            }
            if (ps < 1 || pe < ps) {
                return FactSourceResult.reject("无段号原句无法映射到段落");
            }
            Locator loc = toLocator(slices, ps, pe, matched);
            return loc == null ? FactSourceResult.reject("段号无法映射到分章切片") : FactSourceResult.ok(loc);
        }

        int ps = paragraphStart != null ? paragraphStart : -1;
        int pe = paragraphEnd != null ? paragraphEnd : ps;
        if (ps < 1 || pe < ps || pe > spans.size()) {
            return FactSourceResult.reject("段号越界或非法(" + paragraphStart + "-" + paragraphEnd + ")");
        }
        String range = MiniArcSplitter.rangeText(rawArcText, spans, ps, pe);
        if (range == null) {
            return FactSourceResult.reject("所标段号范围无效");
        }
        // 新项可只存章段位置。覆盖或结束旧项仍须核实引文。
        String quote = null;
        if (ev == null) {
            if (existingFact) return FactSourceResult.reject("旧项变更缺少引文");
        } else if (ev.length() > EvidenceMatch.STATE_EVIDENCE_MAX_LENGTH) {
            if (existingFact) return FactSourceResult.reject("引文超长(" + ev.length() + "字)");
        } else if (!EvidenceMatch.verify(ev, range)) {
            if (existingFact) return FactSourceResult.reject("引文未在所标段范围内核实");
        } else if (range.contains(ev)) {
            quote = ev;
        } else {
            EvidenceMatch.Span span = EvidenceMatch.uniqueSpan(ev, range);
            if (span != null && span.end() - span.start() <= EvidenceMatch.STATE_EVIDENCE_MAX_LENGTH) {
                quote = range.substring(span.start(), span.end());
            }
        }
        Locator loc = toLocator(slices, ps, pe, quote);
        return loc == null ? FactSourceResult.reject("段号无法映射到分章切片") : FactSourceResult.ok(loc);
    }

    private static Locator toLocator(List<MiniArcSplitter.ChapterSlice> slices, int ps, int pe, String quote) {
        MiniArcSplitter.ChapterSlice startSlice = MiniArcSplitter.locate(slices, ps);
        MiniArcSplitter.ChapterSlice endSlice = MiniArcSplitter.locate(slices, pe);
        if (startSlice == null || endSlice == null) {
            return null;
        }
        Integer endChapter = startSlice == endSlice ? null : endSlice.chapterNo();
        return new Locator(quote, startSlice.chapterNo(), endChapter,
                ps - startSlice.startParagraph() + 1, pe - endSlice.startParagraph() + 1);
    }

    private static Locator locateSource(String rawArcText, List<MiniArcSplitter.ParagraphSpan> spans,
                                        List<MiniArcSplitter.ChapterSlice> slices,
                                        Integer paragraphStart, Integer paragraphEnd, String evidence) {
        int ps = paragraphStart != null ? paragraphStart : -1;
        int pe = paragraphEnd != null ? paragraphEnd : ps;
        if (ps < 1 || pe < ps || pe > spans.size()) {
            ps = -1;
            String ev = StringUtils.trimToNull(evidence);
            if (ev == null) {
                return null;
            }
            int idx = rawArcText.indexOf(ev);
            if (idx < 0) {
                return null;
            }
            int endAt = idx + ev.length();
            for (MiniArcSplitter.ParagraphSpan span : spans) {
                if (ps < 0 && span.end() > idx) {
                    ps = span.number();
                }
                if (span.start() < endAt) {
                    pe = span.number();
                }
            }
            if (ps < 1) {
                return null;
            }
        }

        MiniArcSplitter.ChapterSlice startSlice = MiniArcSplitter.locate(slices, ps);
        if (startSlice == null) {
            return null;
        }
        var endSlice = MiniArcSplitter.locate(slices, pe);
        Integer endChapter = startSlice == endSlice ? null : endSlice.chapterNo();
        String quote = StringUtils.trimToNull(evidence);
        // 段号是出处。引文只保留范围内的逐字短句，不截断，也不回填整段。
        if (quote != null) {
            int at = rawArcText.indexOf(quote, spans.get(ps - 1).start());
            if (quote.length() > EvidenceMatch.STATE_EVIDENCE_MAX_LENGTH
                    || at < 0 || at + quote.length() > spans.get(pe - 1).end()) quote = null;
        }
        return new Locator(quote, startSlice.chapterNo(), endChapter,
                ps - startSlice.startParagraph() + 1, pe - endSlice.startParagraph() + 1);
    }

    private static List<BibleFact> selectSummaryFacts(List<BibleFact> activeFacts, String rawArcText, int maxChars) {
        if (activeFacts == null || activeFacts.isEmpty()) {
            return List.of();
        }
        String context = StringUtils.defaultString(rawArcText);
        return MiniArcPlannerService.selectRelevantFacts(activeFacts, context, maxChars);
    }

    /** 分行展示整理旧项，分离 ref、key、类别、来源与现状；来源章缺失或小于 1 时整行省略。 */
    static String renderOldFactBlock(List<OldFactRef> refs) {
        StringBuilder factBlock = new StringBuilder("【旧动态设定项（ref 只引用下列 B 编号）】\n");
        if (refs == null || refs.isEmpty()) {
            return factBlock.toString();
        }
        for (int i = 0; i < refs.size(); i++) {
            OldFactRef item = refs.get(i);
            BibleFact f = item.fact();
            if (i > 0) {
                factBlock.append('\n');
            }
            factBlock.append('[').append(item.ref()).append("]\n")
                    .append("key：").append(f.getKey()).append('\n')
                    .append("类别：").append(StringUtils.defaultIfBlank(f.getCategory(), "OTHER")).append('\n');
            if (f.getChapterNo() != null && f.getChapterNo() > 0) {
                factBlock.append("来源：第").append(f.getChapterNo()).append("章\n");
            }
            factBlock.append("现状：").append(f.getValue()).append('\n');
        }
        return factBlock.toString();
    }

    public static String numberParagraphs(List<MiniArcSplitter.ParagraphSpan> spans) {
        StringBuilder sb = new StringBuilder();
        for (MiniArcSplitter.ParagraphSpan span : spans) {
            sb.append('[').append(span.number()).append("] ").append(span.text()).append('\n');
        }
        return sb.toString().strip();
    }

    private static String arcReviewSystemPrompt() {
        return "你是小说整幕整理助手。只依据定稿正文与给出的背景参照分章并提取实际结果、必要事实变更与时间，严格输出合法 JSON。";
    }

    String buildArcReviewPrompt(String prevTimeLabel, String outlineHint,
                                String factBlock, String numberedManuscript, List<Integer> fixedEnds) {
        return buildArcReviewPrompt(prevTimeLabel, outlineHint, factBlock, numberedManuscript, fixedEnds, 2000L);
    }

    String buildArcReviewPrompt(String prevTimeLabel, String outlineHint,
                                String factBlock, String numberedManuscript, List<Integer> fixedEnds,
                                long targetChapterChars) {
        long chapterChars = targetChapterChars > 0 ? targetChapterChars : 2000L;
        long shortFloor = Math.max(500L, Math.round(chapterChars * 0.55));
        StringBuilder sb = new StringBuilder();
        if (StringUtils.isNotBlank(prevTimeLabel)) {
            sb.append("【已写时间线，仅供衔接】").append(prevTimeLabel).append('\n');
        }
        if (StringUtils.isNotBlank(outlineHint)) {
            sb.append("【当前相关大纲原文短段（仅供判断进展关联性，不是本幕已发生事实）】\n").append(outlineHint).append('\n');
        }
        sb.append("\n【本幕定稿正文（方括号内为自然段号）】\n").append(numberedManuscript).append("\n\n")
                .append(factBlock).append('\n');
        sb.append("只依据定稿。整幕只输出一个对象，逐章整理 chapters，其余字段与 chapters 平级。\n")
                .append("1. chapters：").append(fixedEnds.isEmpty()
                        ? "按单章约 " + chapterChars + " 字的阅读体量在情节转换处自然分章，不足 " + shortFloor
                        + " 字的短过场并入相邻章、不要切出碎章，最后一章覆盖到正文末段。"
                        : "按现有章界逐章整理，end 依次为 " + fixedEnds + "。")
                .append("逐章给出末段号 end、标题 title 和一句概述 summary。只概括本章段落实际发生的事，回忆、预告和别章事件不算本章发生。\n")
                .append("   - 时间线默认留空。逐章看主线是否进入新的年份、季节、年龄、学段或有明显时间跳跃，优先记成长阶段。仅在有变化的章填 timePoint 和 timeParagraph。\n")
                .append("     timePoint 只摘本章原文中最短的连续时间词组（如“三年级下学期”），去掉事件、账目和景物。timeParagraph 是该词组所在的整幕段号。日常早晚、星期、几天后、回忆和计划都跳过，不推算、不补年份。\n")
                .append("2. result：一两句写下幕要承接的处境，沿用原文动作，核对行动者和承诺人，意向不写成行动，拿出或转借不写成已归还结清。progress 已交代的变化不重复，无补充填空字符串。\n")
                .append("3. factUpdates 默认 []。只写幕末仍有效、后文写错会造成矛盾的变化。经历和赛果进 progress，眼前待办进 nearSources。当前年龄、临时安排、日常物件和一次性收支不新建。\n")
                .append("   - 先查旧项。确实改变才提交，更新或结束旧项时，ref 填方括号内编号，key 原样复制对应旧项 key：后的名称，旧名过时也不改。明确兑现、结清或失效用 END。部分完成用 SET 留下余项。更新用 SET 保留仍有效的条件、数额和相对期限。\n")
                .append("   - 再查是否漏了首次明确的常驻人物姓名、基础关系与年龄差，重要归属和常驻地点、经营定价、借还与持续规矩。新项 SET，ref 为 null。能分别改变就分条，身份单列 IDENTITY。新 key 写稳定主体和具体事项，value 只写现值。数额和单位照录原文，不换算；借还写清方向，期限从当时说话算起。\n")
                .append("   - 标最小完整段落范围，evidence 连续摘录直接证明这次变化的原文短句（≤50字）。旧项和大纲不能作证。原文有冲突不补造过渡，无法确认的变更不提交。\n")
                .append("4. nearSources：眼前小事和下一步待办只放 nearSources。只标需要紧接的原文段号，没有就填 []。\n")
                .append("5. progress：可空。只有重要选择、关系转折、关键第一次或目标已通过另一途径实现且影响大纲后续走向时才写，")
                .append("outcome 写实际结果，outlineRef 只引相关大纲短语；普通过程与小事留空数组 []。paragraphStart/End 填对应段号。\n\n")
                .append("只输出 JSON：{\"chapters\":[{\"end\":10,\"title\":\"章标题\",\"summary\":\"本章实写概述\",\"timePoint\":null,\"timeParagraph\":null}],")
                .append("\"result\":\"写完这一幕后的处境变化\",")
                .append("\"factUpdates\":[{\"ref\":null,\"key\":\"主体的单项属性或约定\",\"category\":\"IDENTITY|HOME|ASSET|RELATION|AGREEMENT|OTHER\",\"value\":\"简短完整的现值，保留有效数额和期限参照\",\"operation\":\"SET\",\"paragraphStart\":3,\"paragraphEnd\":4,\"evidence\":\"直接证明变化的原文短句\"}],")
                .append("\"nearSources\":[{\"paragraphStart\":1,\"paragraphEnd\":2}],")
                .append("\"progress\":[]}\n\n");

        return sb.toString();
    }

    private static ArcReviewOutput readArcReview(String raw) {
        try {
            if (!(JSON.readTree(raw) instanceof ObjectNode root)) return null;
            // 幕级变更放进单章会被当作未知字段静默丢弃，按整幕格式错误重试。
            for (JsonNode chapter : root.path("chapters")) {
                if (chapter.has("result") || chapter.has("factUpdates")) return null;
                if (chapter instanceof ObjectNode item) {
                    if (!item.path("timePoint").isTextual()) item.remove("timePoint");
                    if (item.hasNonNull("timeParagraph")) {
                        item.put("timeParagraph", NumberUtils.toInt(item.path("timeParagraph").asText()));
                    }
                }
            }
            // 可选段号单独读取，坏位置只丢本条，章界与摘要仍按原契约解析。
            JsonNode sources = root.remove("nearSources");
            int time = NumberUtils.toInt(root.path("timeParagraph").asText());
            root.remove("timeParagraph");
            ArcReviewOutput output = JSON.treeToValue(root, ArcReviewOutput.class);
            if (time > 0) output.setTimeParagraph(time);
            if (sources != null && sources.isArray()) {
                List<NearSourceItem> valid = new ArrayList<>();
                for (JsonNode source : sources) {
                    int start = NumberUtils.toInt(source.path("paragraphStart").asText());
                    int end = source.hasNonNull("paragraphEnd")
                            ? NumberUtils.toInt(source.get("paragraphEnd").asText()) : start;
                    if (start > 0 && end >= start) valid.add(new NearSourceItem(start, end));
                }
                output.setNearSources(valid);
            }
            return output;
        } catch (Exception invalid) {
            return null;
        }
    }

    // ==================== 旧格式单章编辑回流兼容（只读保留） ====================

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ArcSummaryOutput {
        private String brief;
        private List<FactUpdate> factUpdates;
        private String arcOutcome;
        private String arcOutcomeEvidence;
        private String timePoint;
        private String timePointEvidence;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FactUpdate {
        private String key;
        private String category;
        private String value;
        /** SET / END */
        private String operation;
        private String evidence;
    }

    public record ArcSummaryResult(ChapterSummaryEntity summary, String arcOutcome,
                                   String arcOutcomeEvidence, String timePoint, String timePointEvidence) {
    }

    /** 旧格式编辑回流兼容入口。 */
    public ArcSummaryResult summarize(StoryVO storyVO, ChapterPlanItemEntity item, String content,
                                      int chapterNo, DynamicBible.ArcView arcView, StoryClock candidateClock) {
        String prompt = buildLegacyPrompt(item, content, chapterNo, arcView, candidateClock);
        String lastRaw = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                String raw = llmGateway.complete(storyVO == null ? null : storyVO.getModule(), LlmCall.builder()
                        .userPrompt(prompt)
                        .label("summary-第" + chapterNo + "章")
                        .scene(ModelScene.CHAPTER_SUMMARY)
                        .build());
                lastRaw = raw;
                ArcSummaryOutput output = JsonParseFallback.parse(raw, MiniArcSummaryService::readLegacyOutput);
                if (output != null && StringUtils.isNotBlank(output.getBrief())) {
                    return toLegacyResult(output, content, chapterNo, arcView);
                }
                log.warn("旧小幕摘要第 {}/2 次输出无法解析，chapterNo={}", attempt, chapterNo);
            } catch (Exception e) {
                LlmErrorClassifier.rethrowControlSignal(e);
                log.warn("旧小幕摘要第 {}/2 次调用异常，chapterNo={}: {}", attempt, chapterNo, e.getMessage());
                if (!LlmErrorClassifier.classify(e).isRetryable()) {
                    break;
                }
            }
        }
        ChapterSummaryEntity salvaged = salvageLegacy(lastRaw, chapterNo);
        if (salvaged != null) {
            salvaged.setPartial(true);
            log.warn("旧小幕摘要解析失败，已降级为仅剧情摘要入账（仅旧格式兼容路径），chapterNo={}", chapterNo);
            return new ArcSummaryResult(salvaged, null, null, null, null);
        }
        throw new AppException(ResponseCode.UN_ERROR.getCode(),
                "第 " + chapterNo + " 章旧格式摘要彻底失败，记忆无法入账；请重试回流");
    }

    private static ArcSummaryOutput readLegacyOutput(String raw) {
        try {
            return JSON.readValue(raw, ArcSummaryOutput.class);
        } catch (Exception invalid) {
            return null;
        }
    }

    private ArcSummaryResult toLegacyResult(ArcSummaryOutput output, String content, int chapterNo,
                                            DynamicBible.ArcView arcView) {
        ChapterSummaryEntity summary = ChapterSummaryEntity.builder()
                .chapterNo(chapterNo)
                .summary(output.getBrief().trim())
                .build();
        List<ArcFactChange> changes = new ArrayList<>();
        if (output.getFactUpdates() != null) {
            for (FactUpdate update : output.getFactUpdates()) {
                if (update == null || StringUtils.isBlank(update.getKey())) {
                    continue;
                }
                String operation = StringUtils.defaultIfBlank(update.getOperation(), "SET")
                        .trim().toUpperCase(Locale.ROOT);
                boolean end = "END".equals(operation);
                if (!end && StringUtils.isBlank(update.getValue())) {
                    continue;
                }
                String evidence = StringUtils.trimToNull(update.getEvidence());
                if (evidence == null || content == null || !content.contains(evidence)) {
                    log.warn("第 {} 章事实更新引文无法在定稿定位，已丢弃：{}", chapterNo, update.getKey());
                    continue;
                }
                String key = DynamicBible.factKey(update.getKey(), update.getCategory());
                if (key.isEmpty()) continue;
                changes.add(new ArcFactChange(key,
                        StringUtils.defaultIfBlank(update.getCategory(), "OTHER"),
                        end ? null : update.getValue().trim(), end ? "END" : "SET", evidence, chapterNo));
            }
        }
        summary.setFactChanges(changes.isEmpty() ? null : changes);

        String outcome = StringUtils.trimToNull(output.getArcOutcome());
        String outcomeEvidence = StringUtils.trimToNull(output.getArcOutcomeEvidence());
        if (outcome != null) {
            if (outcomeEvidence == null || content == null || !content.contains(outcomeEvidence)
                    || arcView == null || !arcView.hasArc()) {
                outcome = null;
                outcomeEvidence = null;
            }
        }
        String timePoint = StringUtils.trimToNull(output.getTimePoint());
        String timeEvidence = StringUtils.trimToNull(output.getTimePointEvidence());
        if (timePoint == null || timeEvidence == null || content == null || !content.contains(timeEvidence)) {
            timePoint = null;
            timeEvidence = null;
        }
        summary.setTimePointEvidence(timeEvidence);
        return new ArcSummaryResult(summary, outcome, outcomeEvidence, timePoint, timeEvidence);
    }

    private ChapterSummaryEntity salvageLegacy(String raw, int chapterNo) {
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        String brief = cn.novel.yonren.types.utils.JsonRepair.extractStringField(raw, "brief", true);
        if (StringUtils.isBlank(brief)) {
            return null;
        }
        return ChapterSummaryEntity.builder()
                .chapterNo(chapterNo)
                .summary(StringUtils.abbreviate(brief.trim(), 400))
                .build();
    }

    String buildLegacyPrompt(ChapterPlanItemEntity item, String content, int chapterNo,
                             DynamicBible.ArcView arcView, StoryClock candidateClock) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是小说记忆管理员。只根据【本章正文】提取供后续章节使用的最少记忆，只输出一个 JSON 对象。\n");
        sb.append("要求：\n")
                .append("1. brief：100-140 字概括章末实际结果、人物决定和新信息。区分打算、约定和已经完成的事，后文有变化以最后结果为准。\n")
                .append("2. factUpdates：只记影响后续选择的稳定变化和明确约定，无变化填 []。")
                .append("同一事项从待定到确定沿用动态设定里的原键，新事项用主体与事项命名。")
                .append("SET 写章末有效值，已兑现或失效用 END，未提及的保留。")
                .append("evidence 连续摘录能证明该结果的正文原句（≤50字）。\n")
                .append("3. arcOutcome/arcOutcomeEvidence：仅当本章正文已写出足以结束当前小幕的结果时填写；")
                .append("arcOutcome 写具体结果，arcOutcomeEvidence 给正文逐字连续原句；未收束填 null；\n")
                .append("4. timePoint/timePointEvidence：仅当正文明确另有交代的章末主叙事时间与候选时间不同时填写，")
                .append("timePoint 写正文能确定的日期或相对时间，timePointEvidence 给含时间的正文逐字原句；无差异填 null。\n");
        sb.append("\n只输出 JSON：\n{\"brief\":\"本章结果摘要\",\"factUpdates\":[{\"key\":\"原键或新事项\",\"category\":\"IDENTITY|HOME|ASSET|RELATION|AGREEMENT|OTHER\",\"value\":\"新值\",\"operation\":\"SET|END\",\"evidence\":\"正文逐字原句\"}],\"arcOutcome\":null,\"arcOutcomeEvidence\":null,\"timePoint\":null,\"timePointEvidence\":null}\n");
        if (arcView != null && arcView.hasArc()) {
            sb.append("\n【当前小幕目标】").append(StringUtils.left(StringUtils.defaultString(arcView.goal()), 300)).append("\n");
            sb.append("【结束信号】").append(StringUtils.left(StringUtils.defaultString(arcView.resultCriteria()), 200)).append("\n");
        }
        if (candidateClock != null && StringUtils.isNotBlank(candidateClock.getDisplayTime())) {
            sb.append("\n【候选章末时间】").append(candidateClock.getDisplayTime()).append("\n");
        }
        List<BibleFact> facts = arcView == null ? List.of() : arcView.facts();
        sb.append("\n").append(DynamicBible.render(facts, 800));
        sb.append("\n【本章正文】\n").append(StringUtils.defaultString(content));
        return sb.toString();
    }

    public static void mergeInto(ChapterSummaryEntity target, ArcSummaryResult result) {
        if (target == null || result == null || result.summary() == null) {
            return;
        }
        target.setSummary(result.summary().getSummary());
        target.setFactChanges(result.summary().getFactChanges());
        target.setPartial(result.summary().isPartial());
    }
}
