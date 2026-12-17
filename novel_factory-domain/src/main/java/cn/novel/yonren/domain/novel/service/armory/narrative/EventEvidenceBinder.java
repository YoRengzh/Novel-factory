package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.config.StoryProperties.NarrativeProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect;
import cn.novel.yonren.domain.novel.model.valobj.narrative.*;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.plan.ContinuityRhythmPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.EvidenceMatch;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.*;
import java.util.regex.Pattern;

/** 只从本章正式稿签发事件变化，摘要模型只能引用本次提供的短编号。 */
@Slf4j
public final class EventEvidenceBinder {
    private EventEvidenceBinder() {}

    public record Catalog(Map<String,String> ids, String text) {}
    public record Bound(List<StoryEvent> definitions, List<EventChange> changes) {}
    public static final int PLANNING_CUE_LIMIT = 3;
    private static final int CATALOG_DEFAULT_LIMIT = 6;
    private static final int MAX_RESOLUTION_CRITERION_CHARS = 120;
    private static final Pattern SUBJECTIVE = Pattern.compile(
            "传言|据说|听说|传闻|相信|怀疑|猜测|误以为|以为|打算|准备要|计划要|假如|如果|也许|或许|可能|似乎|想象|梦见|尚未|并未|并没有");
    private static final Pattern ELLIPSIS_SPLIT = Pattern.compile("…+|\\.{3,}");
    private static final int MAX_ELLIPSIS_SEGMENTS = 3;
    private static final int MIN_ELLIPSIS_SEGMENT_CHARS = 5;
    private static final int MAX_ELLIPSIS_GAP_CHARS = 180;
    private static final int MAX_ELLIPSIS_GAP_NEWLINES = 4;
    private static final int MAX_CONTIGUOUS_NEWLINES = 4;
    private static final int MIN_INTERJECTION_PREFIX_CHARS = 3;
    private static final int MIN_INTERJECTION_SUFFIX_CHARS = 4;
    private static final int MAX_INTERJECTION_GAP_CHARS = 45;
    private static final int MAX_PRECEDING_CONTEXT_CHARS_NEAR = 120;
    private static final int MAX_PRECEDING_CONTEXT_CHARS_WIDE = 160;
    private static final Pattern SCENE_BREAK_LINE = Pattern.compile("^[\\s\\-*=_#·—~～]+$");
    private static final Pattern IDENTIFIER_TOKEN = Pattern.compile(
            "[A-Za-z][A-Za-z0-9_-]*|[0-9]+|[零〇一二两三四五六七八九十百千万亿]+");
    private static final Set<String> NON_NUMERIC_CHINESE_WORDS = Set.of(
            "一定", "一起", "一致", "一般", "一直", "一样", "一同", "一边", "一面",
            "一切", "一再", "一向", "一心", "一概", "一律", "一贯", "万一", "十分", "百姓");
    private static final Set<EventChange.Kind> ALLOWED = EnumSet.of(EventChange.Kind.OPEN, EventChange.Kind.ADVANCE,
            EventChange.Kind.TOUCH_NO_PROGRESS, EventChange.Kind.DEFER, EventChange.Kind.WAKE, EventChange.Kind.CLOSE,
            EventChange.Kind.CONSUME);

    public static Catalog catalog(List<ChapterSummaryEntity> history, int chapter, ChapterPlanItemEntity plan) {
        return catalog(history, chapter, plan, null);
    }

    public static Catalog catalog(List<ChapterSummaryEntity> history, int chapter, ChapterPlanItemEntity plan,
                                  String manuscript) {
        var prior = NarrativeReplay.through(history, chapter - 1);
        var ids = new LinkedHashMap<String,String>();
        var lines = new StringBuilder();
        var selectedEvents = selectedEventIds(plan);
        var selectedConsequences = selectedConsequenceRefs(plan);
        var cast = plan == null || plan.getCharacters() == null ? List.<String>of() : plan.getCharacters();
        var chosen = new LinkedHashMap<String, EventLifecyclePolicy.EventState>();

        // 1. 必选层：本章计划显式选中的事项（进行中前提、计划唤醒、计划承接后果），不受常规 6 条上限挤出
        for (String eventId : selectedEvents) {
            var state = prior.eventOf(eventId);
            if (isCatalogCandidate(prior, state)) {
                chosen.putIfAbsent(state.definition().eventId(), state);
            }
        }
        // 2. 受保护待办焦点层：与 planningCue / PlanPremises 同源
        for (var due : focusDueDormantEvents(prior, selectedEvents, PLANNING_CUE_LIMIT)) {
            if (isCatalogCandidate(prior, due)) {
                chosen.putIfAbsent(due.definition().eventId(), due);
            }
        }
        // 正文可以偏离计划。在已有额度内优先给逐字出现的后果编号，是否兑现仍需证据绑定。
        var mentioned = new HashSet<String>();
        if (StringUtils.isNotBlank(manuscript)) {
            for (String ref : prior.unconsumedConsequences()) {
                String text = consequenceDisplayText(ref);
                if (!text.isBlank() && manuscript.contains(text)) mentioned.add(ref);
            }
        }
        var preferred = mentioned.isEmpty() ? selectedConsequences : mentioned;
        for (String consequenceRef : focusConsequences(prior, preferred, PLANNING_CUE_LIMIT)) {
            String eventId = eventIdOfConsequence(consequenceRef);
            var state = prior.eventOf(eventId);
            if (isCatalogCandidate(prior, state) && (mentioned.contains(consequenceRef)
                    || matchesCastOrUnscoped(state, cast, selectedEvents))) {
                chosen.putIfAbsent(state.definition().eventId(), state);
            }
        }
        int targetLimit = Math.max(CATALOG_DEFAULT_LIMIT, chosen.size());
        // 3. 常规活跃补充层：按近期变化补足剩余槽位
        if (chosen.size() < targetLimit) {
            var remaining = prior.events().values().stream()
                    .filter(s -> isCatalogCandidate(prior, s))
                    .filter(s -> !chosen.containsKey(s.definition().eventId()))
                    .filter(s -> matchesCastOrUnscoped(s, cast, selectedEvents)
                            || prior.dueRecheckEventIds().contains(s.definition().eventId()))
                    .sorted(Comparator.comparingInt(EventLifecyclePolicy.EventState::lastChangedChapter).reversed()
                            .thenComparing(s -> s.definition().eventId()))
                    .limit(targetLimit - chosen.size())
                    .toList();
            for (var state : remaining) {
                chosen.putIfAbsent(state.definition().eventId(), state);
            }
        }

        int index = 0, consequence = 0;
        for (var state : chosen.values()) {
            String key = "E" + (++index);
            ids.put(key, state.definition().eventId());
            lines.append(key).append(' ').append(state.status()).append(' ')
                    .append(StringUtils.left(state.definition().question(), 80));
            if (StringUtils.isNotBlank(state.definition().resolutionCriterion())) {
                lines.append(" 完成标准 ").append(state.definition().resolutionCriterion());
            }
            if (state.wakeCondition() != null) lines.append(" 唤醒条件 ").append(state.wakeCondition());
            lines.append('\n');
            var pending = state.activeConsequences().stream()
                    .filter(prior.unconsumedConsequences()::contains)
                    .sorted(Comparator.comparing((String c) -> !selectedConsequences.contains(c)))
                    .toList();
            for (String c : pending) {
                String ref = "C" + (++consequence);
                ids.put(ref, c);
                lines.append(ref).append(" 待承接 ").append(StringUtils.left(consequenceDisplayText(c), 80)).append('\n');
            }
        }
        return new Catalog(Map.copyOf(ids), lines.toString());
    }

    private static boolean isCatalogCandidate(NarrativeReplay.NarrativeView prior, EventLifecyclePolicy.EventState state) {
        if (prior == null || state == null || state.definition() == null) return false;
        String eventId = state.definition().eventId();
        if (!prior.isEventTrusted(eventId)) return false;
        return state.status() == StoryEvent.Status.OPEN
                || state.status() == StoryEvent.Status.DORMANT
                || state.activeConsequences().stream().anyMatch(prior.unconsumedConsequences()::contains);
    }

    private static boolean matchesCastOrUnscoped(EventLifecyclePolicy.EventState state,
                                                 List<String> cast,
                                                 Set<String> selectedEvents) {
        if (state == null || state.definition() == null) return false;
        if (selectedEvents.contains(state.definition().eventId())) return true;
        var owners = state.definition().ownerIds();
        return owners == null || owners.isEmpty() || cast == null || cast.isEmpty() || !Collections.disjoint(owners, cast);
    }

    public static Set<String> selectedEventIds(ChapterPlanItemEntity plan) {
        var result = new LinkedHashSet<String>();
        var binding = plan == null ? null : plan.getPlanBinding();
        if (binding == null) return result;
        if (binding.eventRefs() != null) {
            for (String id : binding.eventRefs()) {
                if (StringUtils.isNotBlank(id)) result.add(id.trim());
            }
        }
        if (binding.dependsOn() != null) {
            for (var dep : binding.dependsOn()) {
                if (dep == null || StringUtils.isBlank(dep.targetId())) continue;
                if (dep.kind() == PlanBinding.DependencyKind.REQUIRES_OPEN) {
                    result.add(dep.targetId().trim());
                } else if (dep.kind() == PlanBinding.DependencyKind.SOFT_MOTIVE) {
                    if ("CONSUME".equalsIgnoreCase(dep.expectedState())) {
                        String eventId = eventIdOfConsequence(dep.targetId());
                        if (StringUtils.isNotBlank(eventId)) result.add(eventId);
                    } else {
                        result.add(dep.targetId().trim());
                    }
                }
            }
        }
        return result;
    }

    public static Set<String> selectedConsequenceRefs(ChapterPlanItemEntity plan) {
        var result = new LinkedHashSet<String>();
        var binding = plan == null ? null : plan.getPlanBinding();
        if (binding == null || binding.dependsOn() == null) return result;
        for (var dep : binding.dependsOn()) {
            if (dep != null && dep.kind() == PlanBinding.DependencyKind.SOFT_MOTIVE
                    && "CONSUME".equalsIgnoreCase(dep.expectedState())
                    && StringUtils.isNotBlank(dep.targetId())) {
                result.add(dep.targetId().trim());
            }
        }
        return result;
    }

    public static String eventIdOfConsequence(String consequenceRef) {
        if (StringUtils.isBlank(consequenceRef)) return null;
        int colon = consequenceRef.indexOf(':');
        return colon > 0 ? consequenceRef.substring(0, colon).trim() : null;
    }

    public static String consequenceDisplayText(String consequenceRef) {
        if (StringUtils.isBlank(consequenceRef)) return "";
        int colon = consequenceRef.indexOf(':');
        return (colon >= 0 ? consequenceRef.substring(colon + 1) : consequenceRef).trim();
    }

    /** 统一规划与目录的待承接后果选择：优先显式偏好，其余按产生顺序（FIFO）稳定选取。 */
    public static List<String> focusConsequences(NarrativeReplay.NarrativeView view,
                                                 Collection<String> preferred,
                                                 int limit) {
        if (view == null || limit <= 0) return List.of();
        Set<String> pref = preferred == null || preferred.isEmpty() ? Set.of() : new LinkedHashSet<>(preferred);
        var pending = view.unconsumedConsequences().stream()
                .filter(ref -> view.isEventTrusted(eventIdOfConsequence(ref)));
        if (!pref.isEmpty()) {
            pending = pending.sorted(Comparator.comparing(ref ->
                    !pref.contains(ref) && !pref.contains(eventIdOfConsequence(ref))));
        }
        return pending.limit(limit).toList();
    }

    /** 统一规划与目录的到期休眠事件选择：优先显式偏好，其余按到期早晚与事件顺序稳定选取。 */
    public static List<EventLifecyclePolicy.EventState> focusDueDormantEvents(NarrativeReplay.NarrativeView view,
                                                                              Collection<String> preferred,
                                                                              int limit) {
        if (view == null || limit <= 0) return List.of();
        Set<String> pref = preferred == null || preferred.isEmpty() ? Set.of() : new LinkedHashSet<>(preferred);
        return view.dueRecheckEventIds().stream()
                .map(view::eventOf)
                .filter(Objects::nonNull)
                .filter(s -> s.definition() != null && view.isEventTrusted(s.definition().eventId()))
                .filter(s -> s.status() == StoryEvent.Status.DORMANT)
                .sorted(Comparator.comparing((EventLifecyclePolicy.EventState s) -> !pref.contains(s.definition().eventId()))
                        .thenComparing(s -> s.recheckAfterChapter() == null ? Integer.MAX_VALUE : s.recheckAfterChapter())
                        .thenComparing(s -> s.definition().eventId()))
                .limit(limit)
                .toList();
    }

    /** 统一规划与写前提醒的停滞事件选择。 */
    public static List<EventLifecyclePolicy.EventState> focusStalledEvents(NarrativeReplay.NarrativeView view,
                                                                           Collection<String> preferred,
                                                                           int limit) {
        if (view == null || limit <= 0) return List.of();
        Set<String> pref = preferred == null || preferred.isEmpty() ? Set.of() : new LinkedHashSet<>(preferred);
        return view.stallReviewEventIds().stream()
                .map(view::eventOf)
                .filter(Objects::nonNull)
                .filter(s -> s.definition() != null && view.isEventTrusted(s.definition().eventId()))
                .sorted(Comparator.comparing((EventLifecyclePolicy.EventState s) -> !pref.contains(s.definition().eventId())))
                .limit(limit)
                .toList();
    }

    public static Bound bind(List<ChapterSummaryEntity> history, NarrativeReplay.NarrativeView prior,
                             ChapterSummaryEntity summary, ChapterManuscript manuscript) {
        var definitions = new ArrayList<StoryEvent>();
        var changes = new ArrayList<EventChange>();
        var candidates = summary.getEventCandidates();
        if (candidates == null || candidates.isEmpty()) {
            long notableEffects = countNotableCharacterEffects(summary, manuscript);
            if (notableEffects > 0) {
                log.info("事件候选复核提示：chapterNo={} 本章已有 {} 条关键人物变化（撤回/承诺/决策）但 eventCandidates 为空，可按需定向复核（不自动补造事件）",
                        manuscript.chapterNo(), notableEffects);
            }
            return new Bound(List.of(), List.of());
        }
        var table = summary.getEventReferenceTable() == null ? Map.<String,String>of() : summary.getEventReferenceTable();
        var rejectedDiagnostics = new ArrayList<NarrativeDiagnostic>();
        String prefix = history == null ? manuscript.hash() : history.stream().filter(Objects::nonNull)
                .filter(s -> s.getChapterNo() != null && s.getChapterNo() < manuscript.chapterNo())
                .min(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .map(ChapterSummaryEntity::getManuscriptHash).orElse(manuscript.hash());
        int ordinal = 0;
        var seen = new HashSet<String>();
        for (var candidate : candidates) {
            ordinal++;
            String rawQuote = candidate.quote();
            String body = manuscript.content();
            int no = manuscript.chapterNo();
            var kind = candidate.kind();
            String preReject = preCheckRejectReason(summary, manuscript, candidate, no);
            if (preReject != null) {
                rejectedDiagnostics.add(rejected(summary, ordinal, preReject));
                continue;
            }
            LocatedQuote located = locateEvidenceSpans(body, rawQuote);
            if (located.rejectReason() != null) {
                rejectedDiagnostics.add(rejected(summary, ordinal, located.rejectReason()));
                continue;
            }
            String subjectiveReject = subjectiveRejectReason(body, located.spans());
            if (subjectiveReject != null) {
                rejectedDiagnostics.add(rejected(summary, ordinal, subjectiveReject));
                continue;
            }
            int at = located.firstStart();
            String quote = located.matchedText();
            var effects = summary.getCharacterEffects() == null ? List.<CharacterEffect>of() : summary.getCharacterEffects();
            List<String> causes = new ArrayList<>();
            List<String> owners = new ArrayList<>();
            boolean subjective = false;
            for (var effect : effects) {
                if (effect == null || !manuscript.hash().equals(effect.manuscriptHash())
                        || StringUtils.isBlank(effect.evidence()) || !quote.contains(effect.evidence())) continue;
                if (effect.kind() == CharacterEffect.Kind.BELIEF || effect.kind() == CharacterEffect.Kind.INTENT
                        || effect.state() == CharacterEffect.State.SUSPECTED || effect.state() == CharacterEffect.State.INTENDED
                        || effect.state() == CharacterEffect.State.REQUESTED) {
                    subjective = true;
                    continue;
                }
                if (effect.effectId() != null) causes.add(effect.effectId());
                if (effect.character() != null) owners.add(effect.character());
            }
            if (subjective && causes.isEmpty()) {
                rejectedDiagnostics.add(rejected(summary, ordinal, "仅有主观证据"));
                continue;
            }
            var id = StringUtils.isBlank(candidate.ref()) ? null : table.get(candidate.ref());
            var state = id == null ? null : prior.eventOf(id);
            var parent = StringUtils.isBlank(candidate.parentRef()) ? null : table.get(candidate.parentRef());
            var consumed = StringUtils.isBlank(candidate.consumeRef()) ? null : table.get(candidate.consumeRef());
            if (kind == EventChange.Kind.OPEN && id == null && StringUtils.isBlank(candidate.ref())) {
                if (StringUtils.isBlank(candidate.question()) || StringUtils.isNotBlank(candidate.parentRef())
                        && (parent == null || !prior.isClosed(parent) || !prior.isEventTrusted(parent))
                        || !seen.add("open:" + at + ":" + candidate.question())) {
                    rejectedDiagnostics.add(rejected(summary, ordinal, "缺少独立问题或父事件"));
                    continue;
                }
                id = NarrativeHashSupport.allocateEventId(prefix, no, at, ordinal);
                definitions.add(new StoryEvent(id, null, owners, candidate.question(), null, List.of(),
                        parent != null ? StoryEvent.Origin.DERIVED_CONSEQUENCE :
                                causes.isEmpty() ? StoryEvent.Origin.WORLD_EVENT : StoryEvent.Origin.CHARACTER_CHOICE,
                        parent == null ? List.of() : List.of(parent), List.of(),
                        sanitizeResolutionCriterion(candidate.resolutionCriterion())));
            } else if (state == null || !prior.isEventTrusted(id) || !allowed(state, candidate, quote, no)) {
                rejectedDiagnostics.add(rejected(summary, ordinal, "事件编号或状态无效"));
                continue;
            }
            String fact = supportedFact(candidate, body, located, state == null ? null : state.definition(), summary);
            if (kind == EventChange.Kind.TOUCH_NO_PROGRESS || kind == EventChange.Kind.ADVANCE
                    || kind == EventChange.Kind.CLOSE) {
                String issue = issueRejection(state.definition(), body, located, summary, prior);
                if (issue != null) {
                    rejectedDiagnostics.add(rejected(summary, ordinal, candidate.ref() + " " + issue));
                    continue;
                }
                if (kind == EventChange.Kind.CLOSE && fact == null) {
                    rejectedDiagnostics.add(rejected(summary, ordinal,
                            candidate.ref() + " 结局缺少引文中的结果事实"));
                    continue;
                }
            }
            if (kind == EventChange.Kind.DEFER) {
                boolean hasWakeCue = StringUtils.isNotBlank(candidate.wakeCondition())
                        && sharesBigram(stripKnownNames(candidate.wakeCondition(), state.definition(), summary), quote);
                if (!hasWakeCue && issueRejection(state.definition(), body, located, summary, prior) != null) {
                    rejectedDiagnostics.add(rejected(summary, ordinal,
                            candidate.ref() + " 延期引文缺少对应事项或唤醒条件线索"));
                    continue;
                }
            }
            if (kind == EventChange.Kind.CONSUME) {
                if (consumed == null || !prior.unconsumedConsequences().contains(consumed)
                        || !state.activeConsequences().contains(consumed)) {
                    rejectedDiagnostics.add(rejected(summary, ordinal, "缺少有效后果引用"));
                    continue;
                }
                if (!supportsConsequence(consumed, state, quote, summary, prior)) {
                    rejectedDiagnostics.add(rejected(summary, ordinal,
                            candidate.consumeRef() + " 引文缺少足以唯一兑现该后果的原文证据"));
                    continue;
                }
                causes.add(consumed);
            }
            // 拒收的证据不能抢占后续有效候选的去重键。
            String key = kind == EventChange.Kind.CONSUME ? "consume:" + consumed : id + "|" + kind + "|" + at;
            if (!seen.add(key)) {
                rejectedDiagnostics.add(rejected(summary, ordinal, "重复事件变化"));
                continue;
            }
            if (kind == EventChange.Kind.ADVANCE && (fact == null || repeated(history, id, fact, quote))) {
                kind = EventChange.Kind.TOUCH_NO_PROGRESS;
            }
            List<EvidenceRef> evidenceRefs = located.spans().stream()
                    .map(sp -> new EvidenceRef(no, manuscript.hash(), EvidenceRef.SourceType.MANUSCRIPT, "event",
                            sp.start(), sp.end(), sp.text(), candidate.attribution(), null))
                    .toList();
            List<String> consequences = List.of();
            if (kind == EventChange.Kind.CLOSE && StringUtils.isNotBlank(candidate.consequence())) {
                if (quote.contains(candidate.consequence())) {
                    consequences = List.of(id + ":" + candidate.consequence());
                } else {
                    rejectedDiagnostics.add(rejected(summary, ordinal,
                            candidate.ref() + " 结局已入账，仅忽略引文未支持的后果"));
                }
            }
            changes.add(new EventChange(null, id, kind, kind == EventChange.Kind.CLOSE ? candidate.outcome() : null,
                    no, evidenceRefs, causes, fact != null && kind != EventChange.Kind.TOUCH_NO_PROGRESS ? List.of(fact) : List.of(),
                    consequences, candidate.wakeCondition(), candidate.recheckAfterChapter(), null, null));
        }
        if (!rejectedDiagnostics.isEmpty()) {
            mergeDiagnostics(summary, rejectedDiagnostics);
        }
        log.info("事件证据绑定完成：chapterNo={}, candidates={}, definitions={}, changes={}, rejected={}",
                manuscript.chapterNo(), candidates.size(), definitions.size(), changes.size(), rejectedDiagnostics.size());
        return new Bound(List.copyOf(definitions), List.copyOf(changes));
    }

    /**
     * 规范化新立事件的完成标准：压平空白后在上限（120 字）内完整保留；
     * 超过上限时整条省略返回 null，不截断半句话以免丢失结尾排除条件。
     */
    private static String sanitizeResolutionCriterion(String raw) {
        if (StringUtils.isBlank(raw)) return null;
        String compact = raw.replaceAll("\\s+", " ").trim();
        if (compact.isEmpty() || compact.length() > MAX_RESOLUTION_CRITERION_CHARS) {
            return null;
        }
        return compact;
    }

    private static String eventCueText(StoryEvent event) {
        if (event == null) return "";
        String q = StringUtils.defaultString(event.question());
        String rc = StringUtils.trimToNull(event.resolutionCriterion());
        return rc == null ? q : (q.isEmpty() ? rc : q + " " + rc);
    }

    // 短事项可以只有两个字。先要求事项本身有依据，再允许姓名区分不同人物的同类事项。
    // 若答句本身不含前句问话中的事项词，则按近邻优先逐层回溯同场景紧邻前 1–2 个非空段做事项定位与多事件消歧；
    // fact 仍严格限定在 quote 自身，不借前句补结果字词。
    private static String issueRejection(StoryEvent event, String body, LocatedQuote located,
                                         ChapterSummaryEntity summary, NarrativeReplay.NarrativeView prior) {
        String quote = located.matchedText();
        String text = eventCueText(event);
        String stripped = stripKnownNames(text, event, summary);
        if (sharesBigram(stripped, quote)) {
            return disambiguateIssue(event, text, quote, summary, prior);
        }
        int anchor = located.firstStart();
        String nearWindow = precedingContextWindow(body, anchor, 1, MAX_PRECEDING_CONTEXT_CHARS_NEAR);
        if (!nearWindow.isEmpty()) {
            String combined = nearWindow + "\n" + quote;
            if (sharesBigram(stripped, combined)) {
                return disambiguateIssue(event, text, combined, summary, prior);
            }
        }
        String wideWindow = precedingContextWindow(body, anchor, 2, MAX_PRECEDING_CONTEXT_CHARS_WIDE);
        if (wideWindow.length() > nearWindow.length()) {
            String combined = wideWindow + "\n" + quote;
            if (sharesBigram(stripped, combined)) {
                return disambiguateIssue(event, text, combined, summary, prior);
            }
        }
        return "引文缺少对应事项的原文线索";
    }

    private static String disambiguateIssue(StoryEvent event, String cueText, String window,
                                            ChapterSummaryEntity summary, NarrativeReplay.NarrativeView prior) {
        Set<String> hits = new HashSet<>();
        for (int i = 1; i < cueText.length(); i++) {
            if (Character.isLetterOrDigit(cueText.charAt(i - 1)) && Character.isLetterOrDigit(cueText.charAt(i))) {
                String pair = cueText.substring(i - 1, i + 1);
                if (window.contains(pair)) hits.add(pair);
            }
        }
        // 只比较本次提供的事件，避免扫描全书或让已关闭的后果来源参与竞争。
        for (String otherId : summary.getEventReferenceTable().values()) {
            if (event.eventId().equals(otherId)) continue;
            var other = prior.eventOf(otherId);
            if (other == null || !prior.isEventTrusted(otherId)
                    || (other.status() != StoryEvent.Status.OPEN && other.status() != StoryEvent.Status.DORMANT)) continue;
            String rival = eventCueText(other.definition());
            if (!rival.isEmpty() && hits.stream().allMatch(rival::contains)) return "引文线索无法区分本次目录中的多个事项";
        }
        return null;
    }

    /**
     * 提取位于 anchor 之前的同场景紧邻上下文（同段前缀 + 至多 maxPrecedingParagraphs 个非空前段，总长不超过 maxChars）。
     * 遇到场景分隔线或连续空行（>=2 个空行）即停止，避免跨场景误拉无关事项。
     */
    private static String precedingContextWindow(String body, int anchor, int maxPrecedingParagraphs, int maxChars) {
        if (StringUtils.isBlank(body) || anchor <= 0 || maxPrecedingParagraphs <= 0 || maxChars <= 0) {
            return "";
        }
        int safeAnchor = Math.min(anchor, body.length());
        int lineStart = body.lastIndexOf('\n', safeAnchor - 1) + 1;
        String sameParaPrefix = body.substring(lineStart, safeAnchor).stripLeading();
        if (sameParaPrefix.length() >= maxChars) {
            return sameParaPrefix.substring(sameParaPrefix.length() - maxChars);
        }
        List<String> segments = new ArrayList<>();
        int usedChars = 0;
        if (!sameParaPrefix.isEmpty()) {
            segments.add(sameParaPrefix);
            usedChars += sameParaPrefix.length();
        }
        int lineEndExclusive = lineStart;
        int blankLines = 0;
        int takenParagraphs = 0;
        while (lineEndExclusive > 0 && takenParagraphs < maxPrecedingParagraphs && usedChars < maxChars) {
            int nl = lineEndExclusive - 1;
            int prevNl = nl > 0 ? body.lastIndexOf('\n', nl - 1) : -1;
            String line = body.substring(prevNl + 1, nl).trim();
            lineEndExclusive = prevNl + 1;
            if (line.isEmpty()) {
                blankLines++;
                if (blankLines >= 2) {
                    break;
                }
                continue;
            }
            blankLines = 0;
            if (SCENE_BREAK_LINE.matcher(line).matches()) {
                break;
            }
            int remain = maxChars - usedChars;
            String slice = line.length() <= remain ? line : line.substring(line.length() - remain);
            segments.add(slice);
            usedChars += slice.length();
            takenParagraphs++;
        }
        if (segments.isEmpty()) {
            return "";
        }
        Collections.reverse(segments);
        return String.join("\n", segments);
    }

    private static NarrativeDiagnostic rejected(ChapterSummaryEntity summary, int ordinal, String reason) {
        var candidate = summary.getEventCandidates().get(ordinal - 1);
        var refs = summary.getEventReferenceTable();
        String id = refs == null || StringUtils.isBlank(candidate.ref()) ? null : refs.get(candidate.ref());
        return new NarrativeDiagnostic(NarrativeDiagnostic.Category.CANDIDATE_REJECTED, summary.getChapterNo(),
                ordinal, id, null, null, null, null, candidate.kind() + " " + reason);
    }

    private static String stripKnownNames(String source, StoryEvent event, ChapterSummaryEntity summary) {
        String text = StringUtils.defaultString(source);
        if (event != null && event.ownerIds() != null) {
            for (String owner : event.ownerIds()) {
                for (String name : ContinuityRhythmPolicy.expandNameAliases(owner)) text = text.replace(name, " ");
            }
        }
        if (summary != null && summary.getCharacterStates() != null) {
            for (var person : summary.getCharacterStates()) {
                if (person == null) continue;
                for (String name : ContinuityRhythmPolicy.expandNameAliases(person.getName())) {
                    text = text.replace(name, " ");
                }
            }
        }
        return text;
    }

    /**
     * 后果兑现证据校验（全题材通用）：
     * 1. 必须直接命中后果本身（不接受仅提及原议题的兜底），并满足核心内容覆盖门槛；
     * 2. 后果中的数量、序号、字母编号令牌须与引文一致，避免错号或含混描述清除错误后果；
     * 3. 面对同账本中的相似待承接后果，若引文更贴合另一条后果或未命中目标后果的差异部分，则保守拒收。
     */
    private static boolean supportsConsequence(String consumedRef,
                                               EventLifecyclePolicy.EventState state,
                                               String quote,
                                               ChapterSummaryEntity summary,
                                               NarrativeReplay.NarrativeView prior) {
        String consequenceText = consequenceDisplayText(consumedRef);
        if (StringUtils.isBlank(consequenceText) || StringUtils.isBlank(quote)) {
            return false;
        }
        // 防线 1：数量 / 序号 / 编号令牌严格一致
        Set<String> requiredTokens = extractIdentifierTokens(consequenceText);
        Set<String> quoteTokens = extractIdentifierTokens(quote);
        if (!requiredTokens.isEmpty() && !quoteTokens.containsAll(requiredTokens)) {
            return false;
        }
        // 防线 2：去除已知人物名后的独立内容覆盖度
        String cleaned = stripKnownNames(consequenceText, state == null ? null : state.definition(), summary);
        String effectiveSource = cleaned;
        Coverage cleanedCov = measureCoverage(cleaned, quote);
        if (cleanedCov.total() == 0) {
            effectiveSource = consequenceText;
            cleanedCov = measureCoverage(consequenceText, quote);
        }
        if (!meetsCoverageThreshold(cleanedCov, effectiveSource, quote)) {
            return false;
        }
        // 防线 3：同账本相似待承接后果竞争与差异校验（基于原始后果文本，保留不同人物/地点/编号区分）
        if (prior != null && prior.unconsumedConsequences() != null && prior.unconsumedConsequences().size() > 1) {
            Coverage rawTargetCov = measureCoverage(consequenceText, quote);
            for (String otherRef : prior.unconsumedConsequences()) {
                if (consumedRef.equals(otherRef)) continue;
                String otherText = consequenceDisplayText(otherRef);
                if (StringUtils.isBlank(otherText) || otherText.equals(consequenceText)) continue;
                Set<String> otherTokens = extractIdentifierTokens(otherText);
                boolean otherTokensMatch = otherTokens.isEmpty() || quoteTokens.containsAll(otherTokens);
                Coverage otherCov = measureCoverage(otherText, quote);
                if (otherTokensMatch && (otherCov.covered() > rawTargetCov.covered()
                        || (otherCov.covered() == rawTargetCov.covered() && otherCov.ratio() > rawTargetCov.ratio() + 0.05))) {
                    return false;
                }
                if (sharesBigram(consequenceText, otherText) && !hitsDistinctivePart(consequenceText, otherText, quote)) {
                    return false;
                }
            }
        }
        return true;
    }

    private record Coverage(int covered, int total) {
        double ratio() {
            return total == 0 ? 0.0 : (double) covered / total;
        }
    }

    private static Coverage measureCoverage(String source, String quote) {
        if (StringUtils.isBlank(source) || StringUtils.isBlank(quote)) {
            return new Coverage(0, 0);
        }
        int len = source.length();
        boolean[] valid = new boolean[len];
        boolean[] hit = new boolean[len];
        int total = 0;
        for (int i = 0; i < len; i++) {
            if (Character.isLetterOrDigit(source.charAt(i))) {
                valid[i] = true;
                total++;
            }
        }
        for (int i = 1; i < len; i++) {
            if (valid[i - 1] && valid[i] && quote.contains(source.substring(i - 1, i + 1))) {
                hit[i - 1] = true;
                hit[i] = true;
            }
        }
        int covered = 0;
        for (int i = 0; i < len; i++) {
            if (hit[i]) covered++;
        }
        return new Coverage(covered, total);
    }

    private static boolean meetsCoverageThreshold(Coverage cov, String source, String quote) {
        if (cov.total() == 0) return false;
        if (cov.total() == 1) {
            for (int i = 0; i < source.length(); i++) {
                char c = source.charAt(i);
                if (Character.isLetterOrDigit(c)) {
                    return quote.indexOf(c) >= 0;
                }
            }
            return false;
        }
        if (cov.total() <= 3) {
            return cov.covered() == cov.total();
        }
        return cov.covered() >= 3 && cov.covered() * 5 >= cov.total() * 3;
    }

    private static boolean sharesBigram(String a, String b) {
        if (StringUtils.isBlank(a) || StringUtils.isBlank(b)) return false;
        for (int i = 1; i < a.length(); i++) {
            if (Character.isLetterOrDigit(a.charAt(i - 1)) && Character.isLetterOrDigit(a.charAt(i))
                    && b.contains(a.substring(i - 1, i + 1))) {
                return true;
            }
        }
        return false;
    }

    /** 若 target 相对 rival 存在差异字符，则 quote 必须命中至少一个包含差异字符的 2 字及以上连续片段。 */
    private static boolean hitsDistinctivePart(String target, String rival, String quote) {
        int len = target.length();
        boolean[] shared = new boolean[len];
        for (int i = 1; i < len; i++) {
            if (Character.isLetterOrDigit(target.charAt(i - 1)) && Character.isLetterOrDigit(target.charAt(i))
                    && rival.contains(target.substring(i - 1, i + 1))) {
                shared[i - 1] = true;
                shared[i] = true;
            }
        }
        boolean hasDistinctive = false;
        for (int i = 0; i < len; i++) {
            if (!Character.isLetterOrDigit(target.charAt(i)) || shared[i]) continue;
            hasDistinctive = true;
            if (i > 0 && Character.isLetterOrDigit(target.charAt(i - 1))
                    && quote.contains(target.substring(i - 1, i + 1))) {
                return true;
            }
            if (i + 1 < len && Character.isLetterOrDigit(target.charAt(i + 1))
                    && quote.contains(target.substring(i, i + 2))) {
                return true;
            }
        }
        return !hasDistinctive;
    }

    private static Set<String> extractIdentifierTokens(String text) {
        if (StringUtils.isBlank(text)) return Set.of();
        Set<String> tokens = new LinkedHashSet<>();
        var matcher = IDENTIFIER_TOKEN.matcher(text);
        while (matcher.find()) {
            String raw = matcher.group();
            char first = raw.charAt(0);
            if ((first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z')) {
                tokens.add("id:" + raw.toLowerCase(Locale.ROOT));
            } else if (first >= '0' && first <= '9') {
                tokens.add(normalizeArabicNumber(raw));
            } else {
                if (isNonNumericChineseContext(text, matcher.start(), matcher.end())) {
                    continue;
                }
                Long value = parseChineseNumber(raw);
                if (value != null) {
                    tokens.add("#" + value);
                } else {
                    tokens.add("cn:" + raw);
                }
            }
        }
        return tokens;
    }

    private static boolean isNonNumericChineseContext(String text, int start, int end) {
        if (end < text.length()) {
            String withNext = text.substring(start, Math.min(text.length(), end + 1));
            if (NON_NUMERIC_CHINESE_WORDS.contains(withNext)) return true;
        }
        if (start > 0) {
            String withPrev = text.substring(Math.max(0, start - 1), end);
            if (NON_NUMERIC_CHINESE_WORDS.contains(withPrev)) return true;
        }
        return NON_NUMERIC_CHINESE_WORDS.contains(text.substring(start, end));
    }

    private static String normalizeArabicNumber(String digits) {
        try {
            return "#" + Long.parseLong(digits);
        } catch (NumberFormatException ignored) {
            return "#" + digits;
        }
    }

    private static Long parseChineseNumber(String raw) {
        if (StringUtils.isBlank(raw)) return null;
        long total = 0;
        long section = 0;
        long number = 0;
        boolean hasDigit = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            int digit = chineseDigit(c);
            if (digit >= 0) {
                number = digit;
                hasDigit = true;
            } else {
                long unit = chineseUnit(c);
                if (unit <= 0) return null;
                if (unit == 10000L || unit == 100000000L) {
                    section = (section + (hasDigit ? number : 0)) * unit;
                    if (section == 0) section = unit;
                    total += section;
                    section = 0;
                    number = 0;
                    hasDigit = false;
                } else {
                    long base = hasDigit ? number : (unit == 10L && i == 0 ? 1L : 0L);
                    if (base == 0L && unit != 10L) return null;
                    section += (base == 0L ? 1L : base) * unit;
                    number = 0;
                    hasDigit = false;
                }
            }
        }
        return total + section + number;
    }

    private static int chineseDigit(char c) {
        return switch (c) {
            case '零', '〇' -> 0;
            case '一' -> 1;
            case '二', '两' -> 2;
            case '三' -> 3;
            case '四' -> 4;
            case '五' -> 5;
            case '六' -> 6;
            case '七' -> 7;
            case '八' -> 8;
            case '九' -> 9;
            default -> -1;
        };
    }

    private static long chineseUnit(char c) {
        return switch (c) {
            case '十' -> 10L;
            case '百' -> 100L;
            case '千' -> 1000L;
            case '万' -> 10000L;
            case '亿' -> 100000000L;
            default -> -1L;
        };
    }

    private record LocatedSpan(int start, int end, String text) {}
    private record LocatedQuote(List<LocatedSpan> spans, String rejectReason) {
        int firstStart() {
            return spans.isEmpty() ? -1 : spans.get(0).start();
        }
        String matchedText() {
            if (spans.isEmpty()) return "";
            if (spans.size() == 1) return spans.get(0).text();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < spans.size(); i++) {
                if (i > 0) sb.append('\n');
                sb.append(spans.get(i).text());
            }
            return sb.toString();
        }
    }

    private static String preCheckRejectReason(ChapterSummaryEntity summary, ChapterManuscript manuscript,
                                               EventCandidate candidate, int no) {
        String quote = candidate.quote();
        if (StringUtils.isBlank(quote) || quote.length() < 3) return "引文为空或过短";
        if (!Objects.equals(summary.getChapterNo(), no) || !manuscript.hash().equals(summary.getManuscriptHash()))
            return "稿件版本不匹配";
        if (!"EXPLICIT_NARRATION".equals(candidate.attribution())) return "归因非EXPLICIT_NARRATION";
        if (!ALLOWED.contains(candidate.kind())) return "事件类型不支持";
        return null;
    }

    /**
     * 定位引文到真实正文精确 UTF-16 偏移：
     * 1. 优先精确逐字单次唯一命中；
     * 2. 容忍跨相邻段缺失换行/空白及截半句对话末尾多补的孤立闭合引号，并精确映射回原文起止偏移；
     * 3. 含省略号时仅放行 2–3 段较长（≥5字）且在相邻 1–2 段内按序各自精确唯一命中的真实原文段，拆为多条真实 EvidenceRef。
     */
    private static LocatedQuote locateEvidenceSpans(String body, String rawQuote) {
        if (StringUtils.isBlank(body) || StringUtils.isBlank(rawQuote)) {
            return new LocatedQuote(List.of(), "引文未在正文连续命中");
        }
        LocatedQuote single = locateSingleSpan(body, rawQuote);
        if (single.rejectReason() == null) {
            return single;
        }
        if ("引文在正文出现多次，无法唯一定位".equals(single.rejectReason())) {
            return single;
        }
        if (ELLIPSIS_SPLIT.matcher(rawQuote).find()) {
            return locateEllipsisSpans(body, rawQuote);
        }
        LocatedQuote dialogueSplit = locateDialogueInterjectionSpans(body, rawQuote);
        if (dialogueSplit.rejectReason() == null) {
            return dialogueSplit;
        }
        return single;
    }

    private static LocatedQuote locateSingleSpan(String body, String rawQuote) {
        int exact = body.indexOf(rawQuote);
        if (exact >= 0) {
            if (exact != body.lastIndexOf(rawQuote)) {
                return new LocatedQuote(List.of(), "引文在正文出现多次，无法唯一定位");
            }
            return new LocatedQuote(List.of(new LocatedSpan(exact, exact + rawQuote.length(), rawQuote)), null);
        }
        LocatedQuote compactHit = locateIgnoringWhitespace(body, rawQuote);
        if (compactHit.rejectReason() == null || "引文在正文出现多次，无法唯一定位".equals(compactHit.rejectReason())) {
            return compactHit;
        }
        String strippedQuote = stripTrailingDanglingQuote(rawQuote);
        if (!strippedQuote.equals(rawQuote) && strippedQuote.length() >= 3) {
            int exactStripped = body.indexOf(strippedQuote);
            if (exactStripped >= 0) {
                if (exactStripped != body.lastIndexOf(strippedQuote)) {
                    return new LocatedQuote(List.of(), "引文在正文出现多次，无法唯一定位");
                }
                return new LocatedQuote(List.of(new LocatedSpan(exactStripped, exactStripped + strippedQuote.length(), strippedQuote)), null);
            }
            return locateIgnoringWhitespace(body, strippedQuote);
        }
        return new LocatedQuote(List.of(), "引文未在正文连续命中");
    }

    private static LocatedQuote locateIgnoringWhitespace(String body, String rawQuote) {
        StringBuilder compactQuery = new StringBuilder(rawQuote.length());
        for (int i = 0; i < rawQuote.length(); i++) {
            char c = rawQuote.charAt(i);
            if (!Character.isWhitespace(c)) compactQuery.append(c);
        }
        if (compactQuery.length() < 3) {
            return new LocatedQuote(List.of(), "引文未在正文连续命中");
        }
        StringBuilder compactBody = new StringBuilder(body.length());
        int[] origPos = new int[body.length()];
        int len = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (!Character.isWhitespace(c)) {
                compactBody.append(c);
                origPos[len++] = i;
            }
        }
        String q = compactQuery.toString();
        String cb = compactBody.toString();
        int first = cb.indexOf(q);
        if (first < 0) {
            return new LocatedQuote(List.of(), "引文未在正文连续命中");
        }
        if (first != cb.lastIndexOf(q)) {
            return new LocatedQuote(List.of(), "引文在正文出现多次，无法唯一定位");
        }
        int start = origPos[first];
        int end = origPos[first + q.length() - 1] + 1;
        String exactText = body.substring(start, end);
        if (countNewlines(exactText) > MAX_CONTIGUOUS_NEWLINES) {
            return new LocatedQuote(List.of(), "引文未在正文连续命中");
        }
        return new LocatedQuote(List.of(new LocatedSpan(start, end, exactText)), null);
    }

    private static LocatedQuote locateEllipsisSpans(String body, String rawQuote) {
        String[] rawParts = ELLIPSIS_SPLIT.split(rawQuote);
        List<String> parts = new ArrayList<>();
        for (String p : rawParts) {
            String trimmed = StringUtils.trimToNull(p);
            if (trimmed != null) parts.add(trimmed);
        }
        if (parts.size() < 2 || parts.size() > MAX_ELLIPSIS_SEGMENTS) {
            return new LocatedQuote(List.of(), "引文未在正文连续命中");
        }
        List<LocatedSpan> spans = new ArrayList<>(parts.size());
        for (String part : parts) {
            int compactLen = 0;
            for (int i = 0; i < part.length(); i++) {
                if (!Character.isWhitespace(part.charAt(i))) compactLen++;
            }
            if (compactLen < MIN_ELLIPSIS_SEGMENT_CHARS) {
                return new LocatedQuote(List.of(), "引文未在正文连续命中");
            }
            LocatedQuote hit = locateSingleSpan(body, part);
            if (hit.rejectReason() != null || hit.spans().size() != 1) {
                return new LocatedQuote(List.of(), "引文未在正文连续命中");
            }
            LocatedSpan cur = hit.spans().get(0);
            if (!spans.isEmpty()) {
                LocatedSpan prev = spans.get(spans.size() - 1);
                int gap = cur.start() - prev.end();
                if (gap < 0 || gap > MAX_ELLIPSIS_GAP_CHARS) {
                    return new LocatedQuote(List.of(), "引文未在正文连续命中");
                }
                if (countNewlines(body.substring(prev.end(), cur.start())) > MAX_ELLIPSIS_GAP_NEWLINES) {
                    return new LocatedQuote(List.of(), "引文未在正文连续命中");
                }
            }
            spans.add(cur);
        }
        return new LocatedQuote(List.copyOf(spans), null);
    }

    /**
     * 容忍同段内单处对话说话人/动作插叙省略（例如原文为「“那就不交。”他说，“老赵再催……”」，
     * 摘要模型省略中间「”他说，“」写为连续台词）：仅当拆出的前后两段均在正文唯一精确命中、
     * 位于同一段落内、中间夹叙严格以闭合引号起且以开启引号止（长度<=45字）、且夹叙不含主观或否定词时放行，
     * 仍按两段真实原文偏移分别签发 EvidenceRef。
     */
    private static LocatedQuote locateDialogueInterjectionSpans(String body, String rawQuote) {
        String trimmed = rawQuote.trim();
        if (trimmed.length() < MIN_INTERJECTION_PREFIX_CHARS + MIN_INTERJECTION_SUFFIX_CHARS) {
            return new LocatedQuote(List.of(), "引文未在正文连续命中");
        }
        LocatedSpan bestPrefix = null;
        LocatedSpan bestSuffix = null;
        int bestGap = Integer.MAX_VALUE;
        for (int i = 1; i < trimmed.length() - 1; i++) {
            char c = trimmed.charAt(i - 1);
            if (!isDialogueBreakChar(c) || isDialogueBreakChar(trimmed.charAt(i))) {
                continue;
            }
            String prefix = trimmed.substring(0, i).trim();
            String suffix = trimmed.substring(i).trim();
            int prefixWords = countWordChars(prefix);
            int suffixWords = countWordChars(suffix);
            if (prefixWords < MIN_INTERJECTION_PREFIX_CHARS || suffixWords < MIN_INTERJECTION_SUFFIX_CHARS
                    || prefixWords + suffixWords < 8) {
                continue;
            }
            LocatedQuote pHit = locateSingleSpan(body, prefix);
            if (pHit.rejectReason() != null || pHit.spans().size() != 1) continue;
            LocatedQuote sHit = locateSingleSpan(body, suffix);
            if (sHit.rejectReason() != null || sHit.spans().size() != 1) continue;
            LocatedSpan pSpan = pHit.spans().get(0);
            LocatedSpan sSpan = sHit.spans().get(0);
            int gapLen = sSpan.start() - pSpan.end();
            if (gapLen < 2 || gapLen > MAX_INTERJECTION_GAP_CHARS || gapLen >= bestGap) {
                continue;
            }
            String gap = body.substring(pSpan.end(), sSpan.start());
            if (gap.indexOf('\n') >= 0) continue;
            if (!isClosingQuote(gap.charAt(0)) || !isOpeningQuote(gap.charAt(gap.length() - 1))) {
                continue;
            }
            if (SUBJECTIVE.matcher(gap).find() || EvidenceMatch.hasNegation(gap)) {
                continue;
            }
            bestPrefix = pSpan;
            bestSuffix = sSpan;
            bestGap = gapLen;
        }
        if (bestPrefix != null && bestSuffix != null) {
            return new LocatedQuote(List.of(bestPrefix, bestSuffix), null);
        }
        return new LocatedQuote(List.of(), "引文未在正文连续命中");
    }

    private static boolean isDialogueBreakChar(char c) {
        return "。！？；，,：:——…".indexOf(c) >= 0;
    }

    private static boolean isClosingQuote(char c) {
        return c == '”' || c == '」' || c == '"' || c == '’';
    }

    private static boolean isOpeningQuote(char c) {
        return c == '“' || c == '「' || c == '"' || c == '‘';
    }

    private static int countWordChars(String text) {
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            if (Character.isLetterOrDigit(text.charAt(i))) count++;
        }
        return count;
    }

    private static String stripTrailingDanglingQuote(String quote) {
        String trimmed = quote.trim();
        if (trimmed.isEmpty()) return quote;
        char last = trimmed.charAt(trimmed.length() - 1);
        if (last == '”' || last == '」' || last == '"' || last == '\'') {
            return trimmed.substring(0, trimmed.length() - 1);
        }
        return quote;
    }

    private static int countNewlines(String text) {
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') count++;
        }
        return count;
    }

    private static String subjectiveRejectReason(String body, List<LocatedSpan> spans) {
        // 分段只影响引文偏移，省略的上下文仍可能改变整段的叙述性质。
        var subjective = SUBJECTIVE.matcher(sentence(body, spans.get(0).start(), spans.get(spans.size() - 1).end()));
        return subjective.find() ? "所在句命中主观或未发生词「" + subjective.group() + "」" : null;
    }

    /** 结果可以省略修饰语，但必须在同一段真实引文中成立。邻句和问题本身不能替结果补字。 */
    private static String supportedFact(EventCandidate candidate, String body, LocatedQuote located,
                                        StoryEvent event, ChapterSummaryEntity summary) {
        String fact = StringUtils.trimToNull(candidate.fact());
        if (fact == null || SUBJECTIVE.matcher(fact).find()) return null;
        String content = stripKnownNames(fact, event, summary);
        if (content.isBlank()) return null;
        for (var span : located.spans()) {
            if (supportsExtract(body, span, fact)) return fact;
        }
        // 推进允许概括。多处内容吻合时保留可回查的原文，不把模型概括升级成结果事实。
        String quote = located.matchedText();
        if (candidate.kind() == EventChange.Kind.ADVANCE && measureCoverage(content, quote).covered() >= 4
                && EvidenceMatch.hasNegation(fact) == EvidenceMatch.hasNegation(quote)) {
            return quote;
        }
        return null;
    }

    private static boolean supportsExtract(String body, LocatedSpan span, String fact) {
        String text = span.text();
        int start = text.indexOf(fact);
        int end = start + fact.length();
        if (start < 0) {
            // 缩写须保留同一句内的词组和次序，不能从散字或省略号两端拼结论。
            fact = EvidenceMatch.normalize(fact);
            if (fact.isBlank() || !meetsCoverageThreshold(measureCoverage(fact, text), fact, text)) return false;
            start = text.indexOf(fact.charAt(0));
            if (start < 0) return false;
            end = start + 1;
            for (int i = 1; i < fact.length(); i++) {
                int next = text.indexOf(fact.charAt(i), end);
                if (next < 0) return false;
                if (next > end) {
                    String skipped = text.substring(end, next);
                    if (StringUtils.containsAny(skipped, "。！？；") || EvidenceMatch.hasNegation(skipped)) return false;
                }
                end = next + 1;
            }
        }
        // 检查原稿中结果所在分句的前缀，避免从否定句中单独截取肯定动作。
        int from = span.start() + start;
        while (from > 0 && "，,；;。！？\n".indexOf(body.charAt(from - 1)) < 0) from--;
        return EvidenceMatch.hasNegation(body.substring(from, span.start() + end)) == EvidenceMatch.hasNegation(fact);
    }

    private static long countNotableCharacterEffects(ChapterSummaryEntity summary, ChapterManuscript manuscript) {
        if (summary == null || summary.getCharacterEffects() == null) return 0;
        return summary.getCharacterEffects().stream()
                .filter(Objects::nonNull)
                .filter(e -> manuscript.hash().equals(e.manuscriptHash()))
                .filter(e -> e.state() == CharacterEffect.State.WITHDRAWN
                        || (e.kind() == CharacterEffect.Kind.COMMITMENT && e.state() == CharacterEffect.State.ACCEPTED)
                        || (e.kind() == CharacterEffect.Kind.DECISION && e.state() == CharacterEffect.State.ESTABLISHED))
                .count();
    }

    private static String sentence(String text, int start, int end) {
        while (start > 0 && "。！？\n".indexOf(text.charAt(start - 1)) < 0) start--;
        while (end < text.length() && "，,；;。！？\n".indexOf(text.charAt(end)) < 0) end++;
        return text.substring(start, end);
    }

    private static boolean allowed(EventLifecyclePolicy.EventState s, EventCandidate c, String matchedQuote, int no) {
        return switch (c.kind()) {
            case OPEN -> s.status() == StoryEvent.Status.PROPOSED;
            case WAKE -> s.status() == StoryEvent.Status.DORMANT && StringUtils.isNotBlank(s.wakeCondition())
                    && matchedQuote.contains(s.wakeCondition());
            case DEFER -> s.status() == StoryEvent.Status.OPEN && StringUtils.isNotBlank(c.wakeCondition())
                    && c.recheckAfterChapter() != null && c.recheckAfterChapter() > no;
            case CLOSE -> c.outcome() != null && (s.status() == StoryEvent.Status.OPEN || s.status() == StoryEvent.Status.DORMANT);
            case CONSUME -> s.status() == StoryEvent.Status.CLOSED;
            default -> s.status() == StoryEvent.Status.OPEN;
        };
    }

    private static boolean repeated(List<ChapterSummaryEntity> history, String id, String fact, String quote) {
        if (history == null) return false;
        for (var s : history) {
            var frame = s == null ? null : s.getNarrativeFrame();
            if (frame == null || frame.changes() == null) continue;
            for (var change : frame.changes()) {
                if (change == null || !id.equals(change.eventId())) continue;
                if (change.changedFacts() != null && change.changedFacts().contains(fact)
                        || change.evidenceRefs() != null && change.evidenceRefs().stream()
                        .anyMatch(ref -> ref != null && quote.equals(ref.quote()))) return true;
            }
        }
        return false;
    }

    /** 后缀帧只有在定义、原因与人物证据仍存在时才能重签；失效项按事件级或历史级记入分级诊断。 */
    public static Bound reusable(List<ChapterSummaryEntity> history, NarrativeReplay.NarrativeView prior,
                                 NarrativeFrame old, ChapterSummaryEntity summary) {
        var ids = new HashSet<String>();
        for (var eventId : prior.events().keySet()) {
            if (prior.isEventTrusted(eventId)) {
                ids.add(eventId);
            }
        }
        var causes = new HashSet<>(prior.unconsumedConsequences());
        for (var event : prior.events().values()) {
            if (prior.isEventTrusted(event.definition().eventId())) {
                causes.addAll(event.appliedChangeIds());
            }
        }
        for (var s : history) addEffectIds(causes, s);
        addEffectIds(causes, summary);
        var defs = new ArrayList<StoryEvent>();
        var changes = new ArrayList<EventChange>();
        var diagnostics = new ArrayList<NarrativeDiagnostic>();
        Integer chNo = summary.getChapterNo();
        summary.setNarrativePending(null);
        summary.setNarrativeDiagnostics(null);
        if (old.frameHash() == null || !old.frameHash().equals(NarrativeHashSupport.frameHash(old))
                || !Objects.equals(old.chapterNo(), chNo)) {
            diagnostics.add(NarrativeDiagnostic.historyCorrupted(chNo, null, "旧事件帧未通过完整性校验"));
            summary.setNarrativeDiagnostics(List.copyOf(diagnostics));
            return new Bound(List.of(), List.of());
        }
        if (old.newDefinitions() != null) for (var d : old.newDefinitions()) {
            String missingParent = d == null || d.parentIds() == null ? null
                    : d.parentIds().stream().filter(pid -> !ids.contains(pid)).findFirst().orElse(null);
            if (d == null || missingParent != null || !ids.add(d.eventId())) {
                diagnostics.add(NarrativeDiagnostic.eventDependencyInvalid(chNo,
                        d == null ? null : d.eventId(), missingParent, "原事件定义依赖失效"));
            } else defs.add(d);
        }
        if (old.changes() != null) for (var c : old.changes()) {
            String missingCause = c == null || c.causeIds() == null ? null
                    : c.causeIds().stream().filter(cid -> !causes.contains(cid)).findFirst().orElse(null);
            boolean badRef = c != null && c.evidenceRefs() != null && c.evidenceRefs().stream()
                    .anyMatch(ref -> ref == null || !Objects.equals(ref.manuscriptHash(), summary.getManuscriptHash()));
            if (c == null || !ids.contains(c.eventId()) || missingCause != null || badRef) {
                String dep = missingCause != null ? missingCause : (c == null ? null : c.eventId());
                diagnostics.add(NarrativeDiagnostic.eventDependencyInvalid(chNo,
                        c == null ? null : c.eventId(), dep, "原事件变化的引用已失效"));
            } else changes.add(c);
        }
        if (!diagnostics.isEmpty()) summary.setNarrativeDiagnostics(List.copyOf(diagnostics));
        return new Bound(defs, changes);
    }

    private static void mergeDiagnostics(ChapterSummaryEntity summary, List<NarrativeDiagnostic> additions) {
        if (summary == null || additions == null || additions.isEmpty()) return;
        List<NarrativeDiagnostic> merged = new ArrayList<>();
        if (summary.getNarrativeDiagnostics() != null) {
            merged.addAll(summary.getNarrativeDiagnostics());
        }
        for (var item : additions) {
            if (item != null && !merged.contains(item)) {
                merged.add(item);
            }
        }
        summary.setNarrativeDiagnostics(List.copyOf(merged));
    }

    private static void addEffectIds(Set<String> causes, ChapterSummaryEntity s) {
        if (s.getCharacterEffects() == null) return;
        for (var effect : s.getCharacterEffects()) {
            if (effect != null && effect.effectId() != null && Objects.equals(effect.manuscriptHash(), s.getManuscriptHash()))
                causes.add(effect.effectId());
        }
    }


    /** 提供可选行动依据。只列可信事件中与下段有关的后果、停滞或到期线索，与目录和规划前提同源。 */
    public static String planningCue(List<ChapterSummaryEntity> history, int chapter, NarrativeProperties props) {
        if (props == null || props.getMode() != NarrativeProperties.Mode.APPLY
                || props.getMaxAutoScope() == null || props.getMaxAutoScope() == NarrativeProperties.AutoScope.NONE
                || history == null || history.isEmpty()) return "";
        var view = NarrativeReplay.through(history, chapter - 1, Math.max(1, props.getStallReviewAfterTouches()));
        List<String> cues = new ArrayList<>();
        for (String ref : focusConsequences(view, List.of(), PLANNING_CUE_LIMIT)) {
            var state = view.eventOf(eventIdOfConsequence(ref));
            String question = state == null || state.definition() == null
                    ? "" : StringUtils.left(state.definition().question(), 60);
            cues.add(question + " 已有结论，只承接后果 " + StringUtils.left(consequenceDisplayText(ref), 72));
        }
        if (cues.size() < PLANNING_CUE_LIMIT) {
            for (var state : focusDueDormantEvents(view, List.of(), PLANNING_CUE_LIMIT - cues.size())) {
                String question = StringUtils.left(state.definition().question(), 60);
                cues.add(question + " 等待 " + StringUtils.left(state.wakeCondition(), 60) + "，未发生就继续搁置");
            }
        }
        if (cues.size() < PLANNING_CUE_LIMIT) {
            for (var state : focusStalledEvents(view, List.of(), PLANNING_CUE_LIMIT - cues.size())) {
                String question = StringUtils.left(state.definition().question(), 60);
                cues.add(question + " 已多次谈及，等有新信息或新选择时再推进");
            }
        }
        return cues.isEmpty() ? "" : "\n与本章相关时再安排，允许只写余波或日常。\n"
                + String.join("\n", cues.stream().limit(PLANNING_CUE_LIMIT).toList());
    }

}
