package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef;
import cn.novel.yonren.domain.novel.model.valobj.narrative.FactChange;
import cn.novel.yonren.domain.novel.model.valobj.narrative.NarrativeFrame;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.quality.EvidenceMatch;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 窄范围事实变更准入纯策略（无外部模型调用）：
 * <ul>
 *     <li>只准入具有明确已定位正文观察或作者更正的试点属性（HOLDING / LOCATION / AVAILABILITY）；</li>
 *     <li>严格拦截对白转述、猜测、假设、计划、回忆或无法唯一定位原文的候选，转入线索/待核，不产生 SET/END/SUSPEND；</li>
 *     <li>已确认历史绝不因一次失败草案推演被清空；仅在正式提交且有真实依据时写入断点；</li>
 *     <li>支持同章多变化顺序确认（非确认顺序或倒叙转待核），支持断点后独立新证据恢复而不回填历史。</li>
 * </ul>
 */
public final class FactTransitionPolicy {

    private static final Pattern SUBJECTIVE_OR_UNCONFIRMED = Pattern.compile(
            "听说|据说|传言|传闻|怀疑|猜测|以为|误以为|打算|准备要|计划要|如果|假如|或许|也许|可能|似乎|梦见|回忆|想起|声称|自称|口称|扬言");
    private static final Pattern QUOTE_WRAPPED = Pattern.compile("^[「『“\"].*[」』”\"]$");

    private FactTransitionPolicy() {
    }

    /** 候选事实变化输入（可来自结构化提取、测试夹具或作者明确更正）。 */
    public record CandidateChange(
            String objectKey,
            String priorName,
            FactChange.Attribute attribute,
            FactChange.Operation operation,
            String value,
            String relatedEntity,
            String evidenceQuote,
            String attribution,
            List<String> directDependencyVersionIds,
            boolean authorCorrection,
            boolean orderConfirmed,
            String note) {

        public static CandidateChange observation(String objectKey, FactChange.Attribute attribute,
                                                  FactChange.Operation operation, String value,
                                                  String relatedEntity, String evidenceQuote) {
            return new CandidateChange(objectKey, null, attribute, operation, value, relatedEntity,
                    evidenceQuote, "EXPLICIT_NARRATION", List.of(), false, true, null);
        }

        public static CandidateChange authorCorrection(String objectKey, FactChange.Attribute attribute,
                                                       FactChange.Operation operation, String value,
                                                       String relatedEntity, String note) {
            return new CandidateChange(objectKey, null, attribute, operation, value, relatedEntity,
                    note, "AUTHOR_CORRECTION", List.of(), true, true, note);
        }
    }

    public record PendingChange(CandidateChange candidate, String code, String reason) {
    }

    public record AdmissionResult(
            List<FactChange> admitted,
            List<PendingChange> pending,
            Map<NarrativeReplay.FactPropertyKey, NarrativeReplay.FactProjection> previewProjection,
            boolean draftOnly) {
        public AdmissionResult {
            admitted = admitted == null ? List.of() : List.copyOf(admitted);
            pending = pending == null ? List.of() : List.copyOf(pending);
            previewProjection = previewProjection == null ? Map.of() : Map.copyOf(previewProjection);
        }
    }

    /** 正式准入评估：基于已提交前序视图与本章正式稿，返回已准入的事实增量与被隔离的待核线索。 */
    public static AdmissionResult evaluate(NarrativeReplay.NarrativeView priorView,
                                           ChapterManuscript manuscript,
                                           List<CandidateChange> candidates) {
        return evaluate(priorView, manuscript, candidates, false);
    }

    /** 在提交与改稿回流共用的边界隔离弱证据，阻止旧物品账本重新发布被拒绝的声明。 */
    public static AdmissionResult evaluateSummary(NarrativeReplay.NarrativeView priorView,
                                                  ChapterManuscript manuscript,
                                                  List<CandidateChange> candidates,
                                                  cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity summary) {
        var result = evaluate(priorView, manuscript, candidates);
        if (result.pending().isEmpty()) return result;
        List<String> pending = new ArrayList<>();
        if (summary.getNarrativePending() != null) pending.addAll(summary.getNarrativePending());
        for (var rejected : result.pending()) {
            String key = rejected.candidate().objectKey();
            pending.add("FACT:" + rejected.code() + " " + key);
        }
        summary.setNarrativePending(pending);
        if (summary.getItemStates() != null) {
            summary.setItemStates(summary.getItemStates().stream()
                    .filter(entry -> entry != null && result.pending().stream().noneMatch(rejected ->
                            Objects.equals(rejected.candidate().objectKey(), entry.getName())
                                    && Objects.equals(rejected.candidate().evidenceQuote(), entry.getEvidence())))
                    .toList());
        }
        return result;
    }

    /** 草案推演入口：只在隔离副本上试算，无论成败绝不改变或清空已提交历史投影。 */
    public static AdmissionResult evaluateDraft(NarrativeReplay.NarrativeView priorView,
                                                ChapterManuscript manuscript,
                                                List<CandidateChange> candidates) {
        return evaluate(priorView, manuscript, candidates, true);
    }

    private static AdmissionResult evaluate(NarrativeReplay.NarrativeView priorView,
                                            ChapterManuscript manuscript,
                                            List<CandidateChange> candidates,
                                            boolean draftOnly) {
        Map<NarrativeReplay.FactPropertyKey, NarrativeReplay.FactProjection> working = new LinkedHashMap<>();
        Set<String> validVersions = new HashSet<>();
        if (priorView != null) {
            working.putAll(priorView.factStates());
            for (var entry : priorView.factStates().entrySet()) {
                if (entry.getValue().isConfirmed() && entry.getValue().versionId() != null) {
                    validVersions.add(entry.getValue().versionId());
                }
            }
            validVersions.addAll(priorView.factVersions().keySet());
        }
        if (candidates == null || candidates.isEmpty()) {
            return new AdmissionResult(List.of(), List.of(), working, draftOnly);
        }
        if (manuscript == null || manuscript.content() == null) {
            List<PendingChange> pending = candidates.stream()
                    .filter(Objects::nonNull)
                    .map(c -> new PendingChange(c, "MISSING_MANUSCRIPT", "缺少正式稿件，无法定位证据"))
                    .toList();
            return new AdmissionResult(List.of(), pending, working, draftOnly);
        }

        // 校验同章同一属性是否存在多个候选：仅当全部确认顺序且正文区间可唯一递增定位时才允许顺序推演
        Map<NarrativeReplay.FactPropertyKey, List<CandidateChange>> byProp = new LinkedHashMap<>();
        List<PendingChange> pending = new ArrayList<>();
        List<LocatedCandidate> located = new ArrayList<>();

        Set<String> knownObjects = new HashSet<>();
        for (var key : working.keySet()) {
            knownObjects.add(key.objectKey());
        }

        for (int idx = 0; idx < candidates.size(); idx++) {
            CandidateChange cand = candidates.get(idx);
            if (cand == null) continue;
            if (StringUtils.isBlank(cand.objectKey()) || cand.attribute() == null || cand.operation() == null) {
                pending.add(new PendingChange(cand, "INVALID_SCHEMA", "缺少对象键、属性键或操作类型"));
                continue;
            }
            String canonicalKey = resolveCanonicalObjectKey(cand, knownObjects, pending);
            if (canonicalKey == null) {
                continue;
            }
            if (cand.operation() == FactChange.Operation.SET && StringUtils.isBlank(cand.value())) {
                pending.add(new PendingChange(cand, "MISSING_VALUE", "SET 操作缺少明确取值"));
                continue;
            }
            EvidenceRef evidenceRef = bindAndVerifyEvidence(cand, manuscript, pending);
            if (evidenceRef == null) {
                continue;
            }
            byProp.computeIfAbsent(new NarrativeReplay.FactPropertyKey(canonicalKey, cand.attribute()),
                    k -> new ArrayList<>()).add(cand);
            located.add(new LocatedCandidate(idx, canonicalKey, cand, evidenceRef));
        }

        // 检查同章同属性多变化的顺序明确性
        Set<NarrativeReplay.FactPropertyKey> ambiguousOrderKeys = new HashSet<>();
        for (var entry : byProp.entrySet()) {
            if (entry.getValue().size() > 1) {
                List<LocatedCandidate> group = located.stream()
                        .filter(lc -> lc.canonicalKey().equals(entry.getKey().objectKey())
                                && lc.candidate().attribute() == entry.getKey().attribute())
                        .toList();
                boolean allConfirmed = group.stream().allMatch(lc -> lc.candidate().orderConfirmed());
                boolean allSpanned = group.stream().allMatch(lc -> lc.evidenceRef().hasValidSpan());
                boolean strictlyDistinctOffsets = allSpanned
                        && group.stream().map(lc -> lc.evidenceRef().start()).distinct().count() == group.size();
                if (!allConfirmed || !strictlyDistinctOffsets) {
                    ambiguousOrderKeys.add(entry.getKey());
                }
            }
        }

        located.sort(Comparator
                .comparingInt((LocatedCandidate lc) -> lc.evidenceRef().hasValidSpan()
                        ? lc.evidenceRef().start() : Integer.MAX_VALUE)
                .thenComparingInt(LocatedCandidate::originalIndex));

        List<FactChange> admitted = new ArrayList<>();
        String previousHash = priorView == null || priorView.lastFrameHash() == null
                ? NarrativeFrame.GENESIS_HASH : priorView.lastFrameHash();
        int seq = 0;

        for (LocatedCandidate lc : located) {
            NarrativeReplay.FactPropertyKey key = new NarrativeReplay.FactPropertyKey(
                    lc.canonicalKey(), lc.candidate().attribute());
            if (ambiguousOrderKeys.contains(key)) {
                pending.add(new PendingChange(lc.candidate(), "AMBIGUOUS_INTRA_CHAPTER_ORDER",
                        "同章同一属性存在多处变化且先后顺序未确认，转入待核"));
                continue;
            }
            // 检查直接依赖版本是否存在且未失效（注意：对不存在/已撤销版本的依赖不得准入为新有效状态）
            if (lc.candidate().directDependencyVersionIds() != null) {
                String missingDep = null;
                for (String depId : lc.candidate().directDependencyVersionIds()) {
                    if (StringUtils.isBlank(depId)) continue;
                    if (!validVersions.contains(depId)) {
                        missingDep = depId;
                        break;
                    }
                }
                if (missingDep != null) {
                    pending.add(new PendingChange(lc.candidate(), "DEPENDENCY_UNCONFIRMED",
                            "直接依赖版本[" + missingDep + "]未确认或已失效，拒绝基于失效链写入"));
                    continue;
                }
            }

            NarrativeReplay.FactProjection prev = working.get(key);
            // 仅当原值已确认且候选 SET 值和关联实体完全一致时，视为无变化（保留原来源与原版本，不伪造新版本）
            if (lc.candidate().operation() == FactChange.Operation.SET
                    && prev != null && prev.isConfirmed()
                    && Objects.equals(StringUtils.trimToNull(prev.value()), StringUtils.trimToNull(lc.candidate().value()))
                    && Objects.equals(StringUtils.trimToNull(prev.relatedEntity()), StringUtils.trimToNull(lc.candidate().relatedEntity()))) {
                continue;
            }

            Integer start = lc.evidenceRef().hasValidSpan() ? lc.evidenceRef().start() : null;
            String versionId = NarrativeHashSupport.factVersionId(
                    previousHash, manuscript.hash(), lc.canonicalKey(), lc.candidate().attribute(), start, seq);
            String replaces = prev == null ? null : prev.versionId();

            FactChange fc = new FactChange(
                    versionId,
                    lc.canonicalKey(),
                    lc.candidate().attribute(),
                    lc.candidate().operation(),
                    lc.candidate().operation() == FactChange.Operation.SET ? lc.candidate().value().trim() : null,
                    StringUtils.trimToNull(lc.candidate().relatedEntity()),
                    replaces,
                    lc.evidenceRef(),
                    lc.candidate().directDependencyVersionIds(),
                    manuscript.chapterNo(),
                    seq,
                    StringUtils.trimToNull(lc.candidate().note()));
            seq++;
            admitted.add(fc);

            List<String> history = new ArrayList<>();
            if (prev != null) {
                history.addAll(prev.historyVersionIds());
                if (prev.versionId() != null && !history.contains(prev.versionId())) {
                    history.add(prev.versionId());
                }
            }
            switch (fc.operation()) {
                case SET -> {
                    validVersions.add(versionId);
                    working.put(key, new NarrativeReplay.FactProjection(
                            key.objectKey(), key.attribute(), NarrativeReplay.FactStatus.CONFIRMED,
                            fc.value(), fc.relatedEntity(), versionId, manuscript.chapterNo(),
                            fc.evidenceRef(), fc.note(), history));
                }
                case END -> working.put(key, new NarrativeReplay.FactProjection(
                        key.objectKey(), key.attribute(), NarrativeReplay.FactStatus.ENDED,
                        null, null, versionId, manuscript.chapterNo(),
                        fc.evidenceRef(), fc.note() != null ? fc.note() : "属性已明确终止", history));
                case SUSPEND -> working.put(key, new NarrativeReplay.FactProjection(
                        key.objectKey(), key.attribute(), NarrativeReplay.FactStatus.SUSPENDED,
                        null, null, versionId, manuscript.chapterNo(),
                        fc.evidenceRef(), fc.note() != null ? fc.note() : "原值不可靠，属性挂起待核", history));
            }
        }

        // 草案推演模式绝不返回对正式帧的可写变更，只保留预览投影与诊断
        return new AdmissionResult(draftOnly ? List.of() : admitted, pending, working, draftOnly);
    }

    private record LocatedCandidate(int originalIndex, String canonicalKey, CandidateChange candidate,
                                    EvidenceRef evidenceRef) {
    }

    private static String resolveCanonicalObjectKey(CandidateChange cand, Set<String> knownObjects,
                                                    List<PendingChange> pending) {
        String key = cand.objectKey().trim();
        String prior = StringUtils.trimToNull(cand.priorName());
        if (prior == null) {
            return key;
        }
        if (!knownObjects.contains(prior)) {
            pending.add(new PendingChange(cand, "UNKNOWN_PRIOR_OBJECT",
                    "声明的前序对象[" + prior + "]不存在于已确认历史中，拒绝跨实体绑定"));
            return null;
        }
        if (!key.equals(prior) && knownObjects.contains(key)) {
            pending.add(new PendingChange(cand, "IDENTITY_COLLISION",
                    "对象[" + key + "]与已有历史对象[" + prior + "]存在身份冲突，拒绝合并"));
            return null;
        }
        return prior;
    }

    private static EvidenceRef bindAndVerifyEvidence(CandidateChange cand, ChapterManuscript manuscript,
                                                     List<PendingChange> pending) {
        if (cand.authorCorrection()) {
            return new EvidenceRef(manuscript.chapterNo(), manuscript.hash(),
                    EvidenceRef.SourceType.AUTHOR_CORRECTION, "author-correction",
                    null, null, StringUtils.defaultIfBlank(cand.evidenceQuote(), cand.note()),
                    "AUTHOR_CORRECTION", "FACT");
        }
        String quote = StringUtils.trimToNull(cand.evidenceQuote());
        if (quote == null) {
            pending.add(new PendingChange(cand, "MISSING_EVIDENCE", "缺少正文引文，无法核验事实变化"));
            return null;
        }
        String attribution = StringUtils.trimToEmpty(cand.attribution());
        if (!attribution.isEmpty() && !"EXPLICIT_NARRATION".equalsIgnoreCase(attribution)) {
            pending.add(new PendingChange(cand, "NON_EXPLICIT_ATTRIBUTION",
                    "证据归因为[" + attribution + "]（对白/信念/计划/回忆不能直接改变客观世界属性）"));
            return null;
        }
        if (QUOTE_WRAPPED.matcher(quote).matches()) {
            pending.add(new PendingChange(cand, "DIALOGUE_ONLY", "纯对白自述不能单独改写客观物品状态"));
            return null;
        }
        String content = manuscript.content();
        int firstIdx = content.indexOf(quote);
        if (firstIdx < 0) {
            if (!EvidenceMatch.verify(quote, content)) {
                pending.add(new PendingChange(cand, "EVIDENCE_NOT_FOUND", "引文无法在正式正文中核实"));
                return null;
            }
            pending.add(new PendingChange(cand, "EVIDENCE_SPAN_UNLOCATED", "引文无法在正文中唯一定位 UTF-16 区间"));
            return null;
        }
        int secondIdx = content.indexOf(quote, firstIdx + 1);
        if (secondIdx >= 0) {
            pending.add(new PendingChange(cand, "EVIDENCE_AMBIGUOUS_SPAN", "引文在正文中出现多次，无法唯一定位"));
            return null;
        }
        if (isInsideDialogueQuotes(content, firstIdx, firstIdx + quote.length())) {
            pending.add(new PendingChange(cand, "DIALOGUE_ONLY", "引文位于人物对白引号内，不能单独改写客观世界属性"));
            return null;
        }
        // 检查引文所在句是否包含主观猜测、转述、假设、计划或回忆词
        String sentence = surroundingSentence(content, firstIdx, firstIdx + quote.length());
        if (SUBJECTIVE_OR_UNCONFIRMED.matcher(sentence).find()) {
            pending.add(new PendingChange(cand, "SUBJECTIVE_OR_HYPOTHETICAL_CONTEXT",
                    "引文所在语境包含主观猜测、转述、假设或未发生计划，仅保留为线索"));
            return null;
        }
        return new EvidenceRef(manuscript.chapterNo(), manuscript.hash(),
                EvidenceRef.SourceType.MANUSCRIPT, "fact",
                firstIdx, firstIdx + quote.length(), quote, "EXPLICIT_NARRATION", "FACT");
    }

    private static String surroundingSentence(String content, int start, int end) {
        int left = start;
        while (left > 0) {
            char c = content.charAt(left - 1);
            if (c == '。' || c == '！' || c == '？' || c == '\n' || c == '\r') break;
            left--;
        }
        int right = end;
        boolean alreadyEndedSentence = end > start && isSentenceEnd(content.charAt(end - 1));
        if (!alreadyEndedSentence) {
            while (right < content.length()) {
                char c = content.charAt(right);
                right++;
                if (isSentenceEnd(c) || c == '\n' || c == '\r') {
                    break;
                }
            }
        }
        return content.substring(left, right);
    }

    private static boolean isSentenceEnd(char c) {
        return c == '。' || c == '！' || c == '？';
    }

    private static boolean isInsideDialogueQuotes(String content, int start, int end) {
        if (start > 0 && end < content.length()) {
            char before = content.charAt(start - 1);
            char after = content.charAt(end);
            if ((before == '“' && after == '”') || (before == '「' && after == '」')
                    || (before == '『' && after == '』') || (before == '"' && after == '"')) {
                return true;
            }
        }
        // 引文为更长对白片段内部子串时，检测同段落中左侧是否存在未闭合的开引号且右侧存在对应闭引号
        int paraStart = Math.max(0, content.lastIndexOf('\n', Math.max(0, start - 1)) + 1);
        int paraEnd = content.indexOf('\n', end);
        if (paraEnd < 0) paraEnd = content.length();
        String leftPart = content.substring(paraStart, start);
        String rightPart = content.substring(end, paraEnd);
        return hasUnclosedQuote(leftPart, '“', '”') && rightPart.indexOf('”') >= 0
                || hasUnclosedQuote(leftPart, '「', '」') && rightPart.indexOf('」') >= 0
                || hasUnclosedQuote(leftPart, '『', '』') && rightPart.indexOf('』') >= 0;
    }

    private static boolean hasUnclosedQuote(String segment, char open, char close) {
        int depth = 0;
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c == open) depth++;
            else if (c == close && depth > 0) depth--;
        }
        return depth > 0;
    }
}
