package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcFactChange;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcProgress;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.BibleFact;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier;
import cn.novel.yonren.types.enums.ModelScene;
import cn.novel.yonren.types.enums.ResponseCode;
import cn.novel.yonren.types.exception.AppException;
import cn.novel.yonren.types.utils.JsonParseFallback;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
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

/**
 * 小幕记忆整理：
 * <ul>
 *   <li>新整幕流程：整幕写完后一次读实稿，返回整幕回顾、自然切点、必要事实变更、稀疏进展与主线时间；
 *       不在中途写逐章摘要，不判定收束，也不把仅抢救 brief 的残缺结果当成完整幕发布。</li>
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
                                     MiniArcClock.ArcTime arcTime) {
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ArcReviewOutput {
        private String brief;
        private List<MiniArcSplitter.CutItem> chapters;
        private List<FactUpdateItem> factUpdates;
        private List<ProgressItem> progress;
        private String timePoint;
        private String timePointEvidence;
        private Integer deltaDays;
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

    /** 整幕整理一次调用：返回完整幕回顾与切点/变更/进展/时间。解析失败重试一次，不做仅抢救 brief 发布。 */
    public ArcReviewResult summarizeArc(StoryVO storyVO, String rawArcText, int startChapter,
                                        String prevTimeLabel, String expectedWhen, String outlineHint,
                                        List<BibleFact> activeFacts, Map<String, String> usedPromptMap,
                                        List<Integer> fixedEnds) {
        List<MiniArcSplitter.ParagraphSpan> spans = MiniArcSplitter.paragraphs(rawArcText);
        if (spans.isEmpty()) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(), "第 " + startChapter + " 章起整幕正文为空，无法整理");
        }
        List<BibleFact> promptFacts = selectSummaryFacts(activeFacts, rawArcText, outlineHint, 6000);
        List<OldFactRef> refs = new ArrayList<>();
        StringBuilder factBlock = new StringBuilder("【旧动态设定项（ref 只引用下列 B 编号）】\n");
        for (int i = 0; i < promptFacts.size(); i++) {
            BibleFact f = promptFacts.get(i);
            String ref = "B" + (i + 1);
            refs.add(new OldFactRef(ref, f));
            factBlock.append('[').append(ref).append("] ").append(f.getKey())
                    .append("（").append(StringUtils.defaultIfBlank(f.getCategory(), "OTHER")).append("）：")
                    .append(f.getValue());
            if (f.getChapterNo() != null && f.getChapterNo() > 0) {
                factBlock.append("｜来源第").append(f.getChapterNo()).append("章");
            }
            if (StringUtils.isNotBlank(f.getEvidence())) {
                factBlock.append("｜依据：").append(StringUtils.abbreviate(f.getEvidence(), 80));
            }
            factBlock.append('\n');
        }

        String numbered = numberParagraphs(spans);
        String prompt = buildArcReviewPrompt(prevTimeLabel, expectedWhen, outlineHint, factBlock.toString(), numbered, fixedEnds);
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
                        .userPrompt(attempt == 1 ? prompt : prompt + "\n\n请补全回顾与各章概述，按顺序覆盖到第" + spans.size() + "段。")
                        .label(label)
                        .scene(ModelScene.CHAPTER_SUMMARY)
                        .jsonMode(true)
                        .build());
                lastRaw = raw;
                ArcReviewOutput out = JsonParseFallback.parseComplete(raw, MiniArcSummaryService::readArcReview);
                if (completeReview(out, spans.size(), fixedEnds)) {
                    return new ArcReviewResult(out, refs);
                }
                log.warn("小幕整幕整理第 {}/2 次回顾、章界或章概述不完整，chapterNo={}", attempt, startChapter);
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

    private static boolean completeReview(ArcReviewOutput out, int last, List<Integer> fixedEnds) {
        if (out == null || StringUtils.isBlank(out.getBrief()) || out.getChapters() == null) return false;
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
        Map<String, BibleFact> oldByRef = new HashMap<>();
        Map<String, BibleFact> active = new LinkedHashMap<>();
        Set<String> usedIds = new LinkedHashSet<>();
        for (OldFactRef item : result.oldFactRefs()) {
            oldByRef.put(item.ref(), item.fact());
            oldByRef.putIfAbsent(item.ref().toUpperCase(Locale.ROOT), item.fact());
            active.put(DynamicBible.identityKey(item.fact()), item.fact().copy());
            if (StringUtils.isNotBlank(item.fact().getFactId())) {
                usedIds.add(item.fact().getFactId());
            }
        }
        Map<Integer, Integer> seqByChapter = new HashMap<>();
        List<ArcFactChange> factChanges = new ArrayList<>();
        if (out.getFactUpdates() != null) {
            for (FactUpdateItem u : out.getFactUpdates()) {
                if (u == null) continue;
                String op = StringUtils.defaultIfBlank(u.getOperation(), "SET").trim().toUpperCase(Locale.ROOT);
                boolean end = "END".equals(op);
                String ref = StringUtils.trimToNull(u.getRef());
                BibleFact target = ref != null ? oldByRef.get(ref) : null;
                if (ref != null && target == null) {
                    target = oldByRef.get(ref.toUpperCase(Locale.ROOT));
                }
                if (target == null && end) {
                    // 引用不存在的旧编号不执行破坏性 END
                    log.warn("整幕整理引用了不存在的旧编号 {}，已忽略 END", ref);
                    continue;
                }
                if (!end && StringUtils.isBlank(u.getValue())) {
                    continue;
                }

                Locator loc = locateSource(rawArcText, spans, slices, u.getParagraphStart(), u.getParagraphEnd(), u.getEvidence());
                if (loc == null) {
                    log.warn("整幕整理事实更新无法在本幕定稿定位来源（key={}），已丢弃", u.getKey());
                    continue;
                }

                String factId;
                String key;
                String category = StringUtils.defaultIfBlank(u.getCategory(), target != null ? target.getCategory() : "OTHER");
                if (target != null) {
                    factId = target.getFactId();
                    key = StringUtils.isBlank(factId) ? target.getKey() : StringUtils.defaultIfBlank(u.getKey(), target.getKey());
                } else {
                    if (StringUtils.isBlank(u.getKey())) continue;
                    key = DynamicBible.factKey(u.getKey(), category);
                    if (StringUtils.isBlank(key)) {
                        continue;
                    }
                    factId = allocateFactId(loc.chapterNo(), usedIds, seqByChapter);
                    // 相同来源完全重复的同一事项复用，不重复建项；同名但证据/来源不同不覆盖
                    final String k = key;
                    final String v = u.getValue().trim();
                    boolean duplicateOfExisting = active.values().stream().anyMatch(existing ->
                            Objects.equals(existing.getKey(), k)
                                    && Objects.equals(existing.getValue(), v)
                                    && Objects.equals(existing.getChapterNo(), loc.chapterNo())
                                    && Objects.equals(existing.getEvidence(), loc.quote()));
                    if (duplicateOfExisting) {
                        continue;
                    }
                }
                if (StringUtils.isBlank(key)) {
                    continue;
                }
                ArcFactChange change = new ArcFactChange(key.trim(), category,
                        end ? null : u.getValue().trim(), end ? "END" : "SET", loc.quote(), loc.chapterNo(),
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
                int cost = outlineRef.length() + outcome.length() + loc.quote().length() + 20;
                if (progressChars + cost > 2400 && !progress.isEmpty()) continue;
                progress.add(ArcProgress.builder()
                        .outlineRef(outlineRef)
                        .outcome(outcome)
                        .chapterNo(loc.chapterNo())
                        .endChapterNo(loc.endChapterNo())
                        .paragraphStart(loc.localStart())
                        .paragraphEnd(loc.localEnd())
                        .evidence(loc.quote())
                        .build());
                progressChars += cost;
            }
        }

        MiniArcClock.ArcTime arcTime = MiniArcClock.resolveArcTime(prevClock, prevDate,
                out.getTimePoint(), out.getTimePointEvidence(), out.getDeltaDays(), rawArcText);
        return new ArcDomainArtifacts(factChanges.isEmpty() ? null : factChanges,
                progress.isEmpty() ? null : progress, arcTime);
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
        String range = MiniArcSplitter.rangeText(rawArcText, spans, ps, pe);
        String quote = StringUtils.trimToNull(evidence);
        // 跨章保留完整问答。两端段号分别相对各自来源章。
        if (endChapter != null || quote == null || !range.contains(quote)) quote = range;
        return new Locator(quote, startSlice.chapterNo(), endChapter,
                ps - startSlice.startParagraph() + 1, pe - endSlice.startParagraph() + 1);
    }

    private static List<BibleFact> selectSummaryFacts(List<BibleFact> activeFacts, String rawArcText,
                                                      String outlineHint, int maxChars) {
        if (activeFacts == null || activeFacts.isEmpty()) {
            return List.of();
        }
        String context = StringUtils.defaultString(rawArcText) + "\n" + StringUtils.defaultString(outlineHint);
        return MiniArcPlannerService.selectRelevantFacts(activeFacts, context, maxChars);
    }

    public static String numberParagraphs(List<MiniArcSplitter.ParagraphSpan> spans) {
        StringBuilder sb = new StringBuilder();
        for (MiniArcSplitter.ParagraphSpan span : spans) {
            sb.append('[').append(span.number()).append("] ").append(span.text()).append('\n');
        }
        return sb.toString().strip();
    }

    private static String arcReviewSystemPrompt() {
        return "你是小说整幕整理助手。只依据定稿正文与给出的背景参照提取回顾、自然切点、必要事实变更与时间，严格输出合法 JSON。";
    }

    String buildArcReviewPrompt(String prevTimeLabel, String expectedWhen, String outlineHint,
                                String factBlock, String numberedManuscript, List<Integer> fixedEnds) {
        StringBuilder sb = new StringBuilder();
        sb.append("帮下一位作者记起这幕发生了什么、人物有何变化、故事停在哪里。对照实写，只更新影响后续的事实，保留约定原意和时间能确定的精度。\n");
        sb.append("要求：\n")
                .append("1. brief：整幕故事回顾（关键经历、人物变化与最后停在哪里），只写本幕实写发生的事。\n")
                .append("2. chapters：").append(fixedEnds.isEmpty()
                        ? "按情节自然分章，最后一章覆盖到正文末段。"
                        : "按现有章界逐章整理，end 依次为 " + fixedEnds + "。")
                .append("按顺序给出每章末段号 end、标题 title 和本章一句实写概述 summary。\n")
                .append("3. factUpdates：只记影响后续行动与选择的持久变化（身份/住所/能力/关系/关键资源）和重要承诺约束（AGREEMENT）。")
                .append("保留约定原话中的条件、数量、期限和对方原意，不改写成自己的义务概括；同一人物的不同约定分开记录。\n")
                .append("   - 修改或结束旧项时在 ref 填上方 B 编号；全新事项 ref 填 null。SET 写当前有效值，明确履行、撤销或被新约定替代才 END；正文没提到的旧项不要重抄，更不得 END。\n")
                .append("   - 一次性安排、生活琐事、未来猜测、角色计划或还没发生的安排不要写成当前状态。涉及协议时以当事人的实际答复为准。\n")
                .append("   - paragraphStart/paragraphEnd 填该变更依据所在的方括号段号区间（闭区间），evidence 可摘录其中连续原句；段落区间必须能在正文中找到。\n")
                .append("4. progress：可空。只有重要选择、关系转折、关键第一次或目标已通过另一途径实现且影响大纲后续走向时才写，")
                .append("outcome 写实际结果，outlineRef 引用上方相关大纲原文短句或段引用；普通过程与小事留空数组 []。paragraphStart/End 填对应段号。\n")
                .append("5. timePoint / timePointEvidence：只填本幕主线叙事最后到达的时间及正文连续逐字原句（回忆、预告、角色设想与约定日期不算主线时间）。")
                .append("上次时间与正文有出入时以正文为准。能确定年月日就写年月日；只能确定次日、下旬、天亮或某纪年就如实写该精度，不要编造成具体日；完全无法确认填 null。")
                .append("deltaDays 仅在正文明确给出经过天数（如“过了三天”）且无法用日期直接推算时填整数天数，否则 null。\n\n")
                .append("只输出 JSON：{\"brief\":\"整幕回顾\",\"chapters\":[{\"end\":10,\"title\":\"章标题\",\"summary\":\"本章实写概述\"}],")
                .append("\"factUpdates\":[{\"ref\":\"B1或null\",\"key\":\"事项名称\",\"category\":\"IDENTITY|HOME|ASSET|RELATION|AGREEMENT|OTHER\",\"value\":\"当前值\",\"operation\":\"SET|END\",\"paragraphStart\":3,\"paragraphEnd\":4,\"evidence\":\"正文原句\"}],")
                .append("\"progress\":[],\"timePoint\":\"末幕主线时间或null\",\"timePointEvidence\":\"正文逐字原句或null\",\"deltaDays\":null}\n\n");

        StringBuilder context = new StringBuilder();
        if (StringUtils.isNotBlank(prevTimeLabel)) {
            context.append("【上次实际时钟】").append(prevTimeLabel).append('\n');
        }
        if (StringUtils.isNotBlank(expectedWhen)) {
            context.append("【排戏预期时间跨度（仅作对照，正文未写到就不算已过）】").append(expectedWhen).append('\n');
        }
        if (StringUtils.isNotBlank(outlineHint)) {
            context.append("【当前相关大纲原文短段（仅供判断进展关联性，不是本幕已发生事实）】\n").append(outlineHint).append('\n');
        }
        context.append('\n').append(factBlock);
        sb.append(context).append("\n【本幕定稿正文（方括号内为自然段号）】\n").append(numberedManuscript).append("\n");
        return sb.toString();
    }

    private static ArcReviewOutput readArcReview(String raw) {
        try {
            return JSON.readValue(raw, ArcReviewOutput.class);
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
