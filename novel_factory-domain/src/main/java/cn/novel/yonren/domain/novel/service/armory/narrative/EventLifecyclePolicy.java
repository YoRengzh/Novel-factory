package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 纯规则事件生命周期状态机：
 * <ul>
 *     <li>区分剧情状态（PROPOSED / OPEN / DORMANT / CLOSED / RETIRED）与证据有效性；</li>
 *     <li>同章同事件按 Java UTF-16 原文偏移排序，偏移缺失且操作互斥时标记歧义待核；</li>
 *     <li>按 {@code changeId} 严格幂等去重；</li>
 *     <li>停滞保护仅对实际选中却无进展（{@code TOUCH_NO_PROGRESS}）计数，绝不自动关闭事件。</li>
 * </ul>
 */
public final class EventLifecyclePolicy {

    private EventLifecyclePolicy() {
    }

    /** 确定性重放期间单个事件的当前投影状态。 */
    public record EventState(
            StoryEvent definition,
            StoryEvent.Status status,
            StoryEvent.Outcome outcome,
            Integer openedChapter,
            int lastChangedChapter,
            Integer closedChapter,
            int stalledTouches,
            String wakeCondition,
            Integer recheckAfterChapter,
            String mergedIntoEventId,
            List<String> activeConsequences,
            List<String> appliedChangeIds) {

        public EventState {
            activeConsequences = activeConsequences == null ? List.of() : List.copyOf(activeConsequences);
            appliedChangeIds = appliedChangeIds == null ? List.of() : List.copyOf(appliedChangeIds);
        }
    }

    public record Ambiguity(String eventId, String reason) {}

    public record OrderedChanges(List<EventChange> ordered, List<Ambiguity> ambiguities) {
        public OrderedChanges {
            ordered = ordered == null ? List.of() : List.copyOf(ordered);
            ambiguities = ambiguities == null ? List.of() : List.copyOf(ambiguities);
        }
    }

    public record ApplyOutcome(boolean applied, boolean duplicateIgnored, boolean rejected, String diagnostic) {
        public static ApplyOutcome ok() {
            return new ApplyOutcome(true, false, false, null);
        }

        public static ApplyOutcome duplicate() {
            return new ApplyOutcome(false, true, false, null);
        }

        public static ApplyOutcome reject(String diagnostic) {
            return new ApplyOutcome(false, false, true, diagnostic);
        }
    }

    /** 沿合并别名解析规范事件 ID，内置环路保护。 */
    public static String resolveCanonicalId(String eventId, Map<String, String> aliases) {
        if (eventId == null || aliases == null || aliases.isEmpty()) {
            return eventId;
        }
        String current = eventId;
        Set<String> visited = new HashSet<>();
        while (aliases.containsKey(current) && visited.add(current)) {
            String next = aliases.get(current);
            if (next == null || next.isBlank()) {
                break;
            }
            current = next;
        }
        return current;
    }

    /**
     * 对单章事件变化做同章排序与歧义识别：
     * 同一事件在同章有多条变更时，若均具备有效 UTF-16 偏移且偏移不等，按偏移升序排列；
     * 若存在无偏移项或同偏移冲突操作（如同时 OPEN/CLOSE 与 ADVANCE 不可比、或互相冲突的终态变更），
     * 不盲目取最后一项，而是拦截矛盾组进入 {@code ambiguities}。
     */
    public static OrderedChanges orderChapterChanges(List<EventChange> chapterChanges) {
        if (chapterChanges == null || chapterChanges.isEmpty()) {
            return new OrderedChanges(List.of(), List.of());
        }
        Map<String, List<EventChange>> byEvent = new LinkedHashMap<>();
        for (EventChange change : chapterChanges) {
            if (change == null || change.eventId() == null || change.kind() == null) {
                continue;
            }
            byEvent.computeIfAbsent(change.eventId(), k -> new ArrayList<>()).add(change);
        }
        List<EventChange> ordered = new ArrayList<>();
        List<Ambiguity> ambiguities = new ArrayList<>();
        for (Map.Entry<String, List<EventChange>> entry : byEvent.entrySet()) {
            List<EventChange> group = entry.getValue();
            if (group.size() == 1) {
                ordered.add(group.get(0));
                continue;
            }
            boolean allHaveOffset = group.stream().allMatch(c -> minOffset(c) != null);
            if (!allHaveOffset) {
                if (hasConflictingTransitions(group)) {
                    ambiguities.add(new Ambiguity(entry.getKey(), "事件[" + entry.getKey() + "]同章存在多条缺偏移的冲突状态变更，进入待核"));
                    continue;
                }
                ordered.addAll(group);
                continue;
            }
            List<EventChange> sorted = new ArrayList<>(group);
            sorted.sort(Comparator.comparingInt(c -> Objects.requireNonNull(minOffset(c))));
            if (hasSameOffsetConflict(sorted)) {
                ambiguities.add(new Ambiguity(entry.getKey(), "事件[" + entry.getKey() + "]在同章相同原文偏移处存在互斥变更，进入待核"));
                continue;
            }
            ordered.addAll(sorted);
        }
        return new OrderedChanges(ordered, ambiguities);
    }

    /** 将单条核准变化应用到事件表。 */
    public static ApplyOutcome applyChange(Map<String, EventState> states,
                                           Map<String, String> aliases,
                                           Set<String> seenChangeIds,
                                           EventChange change,
                                           String expectedManuscriptHash) {
        if (change == null || change.eventId() == null || change.kind() == null) {
            return ApplyOutcome.reject("变更记录缺少 eventId 或 kind");
        }
        if (change.changeId() != null && seenChangeIds.contains(change.changeId())) {
            return ApplyOutcome.duplicate();
        }
        String canonicalId = resolveCanonicalId(change.eventId(), aliases);
        EventState current = states.get(canonicalId);
        int chapterNo = change.chapterNo() == null ? 0 : change.chapterNo();

        switch (change.kind()) {
            case PROPOSE -> {
                if (current != null) {
                    return ApplyOutcome.reject("事件[" + canonicalId + "]已存在，不能重复 PROPOSE");
                }
                StoryEvent def = minimalDef(canonicalId);
                states.put(canonicalId, recordApplied(new EventState(
                        def, StoryEvent.Status.PROPOSED, null, null, chapterNo, null,
                        0, null, null, null, List.of(), List.of()), change, seenChangeIds));
                return ApplyOutcome.ok();
            }
            case OPEN -> {
                if (!hasValidEvidence(change.evidenceRefs(), expectedManuscriptHash)) {
                    return ApplyOutcome.reject("事件[" + canonicalId + "] OPEN 缺少匹配的正式正文证据");
                }
                if (current != null && current.status() != StoryEvent.Status.PROPOSED) {
                    return ApplyOutcome.reject("事件[" + canonicalId + "]当前状态为 " + current.status() + "，不可 OPEN");
                }
                StoryEvent def = current == null ? minimalDef(canonicalId) : current.definition();
                states.put(canonicalId, recordApplied(new EventState(
                        def, StoryEvent.Status.OPEN, null, chapterNo, chapterNo, null,
                        0, null, null, null,
                        current == null ? List.of() : current.activeConsequences(),
                        current == null ? List.of() : current.appliedChangeIds()), change, seenChangeIds));
                return ApplyOutcome.ok();
            }
            case CONSUME -> {
                if (current == null || current.status() != StoryEvent.Status.CLOSED
                        || change.causeIds() == null || change.causeIds().stream().noneMatch(current.activeConsequences()::contains)
                        || !hasValidEvidence(change.evidenceRefs(), expectedManuscriptHash)) {
                    return ApplyOutcome.reject("未绑定已关闭事件的后果或正文依据");
                }
                if (change.changeId() != null) seenChangeIds.add(change.changeId());
                return ApplyOutcome.ok();
            }
            case ADVANCE -> {
                if (current == null || current.status() != StoryEvent.Status.OPEN) {
                    return ApplyOutcome.reject("事件[" + canonicalId + "]非 OPEN 状态，不可 ADVANCE");
                }
                states.put(canonicalId, recordApplied(new EventState(
                        current.definition(), StoryEvent.Status.OPEN, null,
                        current.openedChapter(), chapterNo, null, 0,
                        null, null, null, current.activeConsequences(), current.appliedChangeIds()), change, seenChangeIds));
                return ApplyOutcome.ok();
            }
            case TOUCH_NO_PROGRESS -> {
                if (current == null || current.status() != StoryEvent.Status.OPEN) {
                    return ApplyOutcome.reject("事件[" + canonicalId + "]非 OPEN 状态，不可累计停滞触达");
                }
                states.put(canonicalId, recordApplied(new EventState(
                        current.definition(), StoryEvent.Status.OPEN, null,
                        current.openedChapter(), chapterNo, null, current.stalledTouches() + 1,
                        null, null, null, current.activeConsequences(), current.appliedChangeIds()), change, seenChangeIds));
                return ApplyOutcome.ok();
            }
            case DEFER -> {
                if (current == null || current.status() != StoryEvent.Status.OPEN) {
                    return ApplyOutcome.reject("事件[" + canonicalId + "]非 OPEN 状态，不可 DEFER");
                }
                states.put(canonicalId, recordApplied(new EventState(
                        current.definition(), StoryEvent.Status.DORMANT, null,
                        current.openedChapter(), chapterNo, null, current.stalledTouches(),
                        change.wakeCondition(), change.recheckAfterChapter(), null,
                        current.activeConsequences(), current.appliedChangeIds()), change, seenChangeIds));
                return ApplyOutcome.ok();
            }
            case WAKE -> {
                if (current == null || current.status() != StoryEvent.Status.DORMANT) {
                    return ApplyOutcome.reject("事件[" + canonicalId + "]非 DORMANT 状态，不可 WAKE");
                }
                states.put(canonicalId, recordApplied(new EventState(
                        current.definition(), StoryEvent.Status.OPEN, null,
                        current.openedChapter(), chapterNo, null, 0,
                        null, null, null, current.activeConsequences(), current.appliedChangeIds()), change, seenChangeIds));
                return ApplyOutcome.ok();
            }
            case CLOSE -> {
                if (current == null) {
                    return ApplyOutcome.reject("事件[" + canonicalId + "]尚未立项，不可直接 CLOSE");
                }
                if (current.status() == StoryEvent.Status.CLOSED) {
                    if (change.changeId() != null) {
                        seenChangeIds.add(change.changeId());
                    }
                    return ApplyOutcome.duplicate();
                }
                if (current.status() != StoryEvent.Status.OPEN && current.status() != StoryEvent.Status.DORMANT) {
                    return ApplyOutcome.reject("事件[" + canonicalId + "]状态为 " + current.status() + "，不可 CLOSE");
                }
                if (change.outcome() == null) {
                    return ApplyOutcome.reject("事件[" + canonicalId + "] CLOSE 必须给出明确结局类型 outcome");
                }
                if (!hasValidEvidence(change.evidenceRefs(), expectedManuscriptHash)) {
                    return ApplyOutcome.reject("事件[" + canonicalId + "] CLOSE 缺少有效世界证据");
                }
                List<String> mergedConsequences = appendUnique(current.activeConsequences(), change.consequenceRefs());
                states.put(canonicalId, recordApplied(new EventState(
                        current.definition(), StoryEvent.Status.CLOSED, change.outcome(),
                        current.openedChapter(), chapterNo, chapterNo, current.stalledTouches(),
                        null, null, null, mergedConsequences, current.appliedChangeIds()), change, seenChangeIds));
                return ApplyOutcome.ok();
            }
            case RETIRE -> {
                if (current == null || current.status() != StoryEvent.Status.PROPOSED) {
                    return ApplyOutcome.reject("禁止对已发生或已关闭事件[" + canonicalId + "]执行 RETIRE");
                }
                states.put(canonicalId, recordApplied(new EventState(
                        current.definition(), StoryEvent.Status.RETIRED, StoryEvent.Outcome.ABANDONED,
                        current.openedChapter(), chapterNo, chapterNo, 0,
                        null, null, null, List.of(), current.appliedChangeIds()), change, seenChangeIds));
                return ApplyOutcome.ok();
            }
            case MERGE -> {
                String targetRaw = change.mergedIntoEventId();
                if (targetRaw == null || targetRaw.isBlank()) {
                    return ApplyOutcome.reject("事件[" + canonicalId + "] MERGE 缺少目标事件");
                }
                String targetCanonical = resolveCanonicalId(targetRaw, aliases);
                if (canonicalId.equals(targetCanonical)) {
                    return ApplyOutcome.reject("禁止自合并或循环合并事件[" + canonicalId + "]");
                }
                EventState targetState = states.get(targetCanonical);
                if (targetState == null) {
                    return ApplyOutcome.reject("合并目标事件[" + targetCanonical + "]不存在");
                }
                aliases.put(canonicalId, targetCanonical);
                if (current != null && !current.activeConsequences().isEmpty()) {
                    List<String> transferred = appendUnique(targetState.activeConsequences(), current.activeConsequences());
                    states.put(targetCanonical, new EventState(
                            targetState.definition(), targetState.status(), targetState.outcome(),
                            targetState.openedChapter(), targetState.lastChangedChapter(), targetState.closedChapter(),
                            targetState.stalledTouches(), targetState.wakeCondition(), targetState.recheckAfterChapter(),
                            targetState.mergedIntoEventId(), transferred, targetState.appliedChangeIds()));
                }
                if (current != null) {
                    states.put(canonicalId, recordApplied(new EventState(
                            current.definition(), StoryEvent.Status.RETIRED, StoryEvent.Outcome.SUPERSEDED,
                            current.openedChapter(), chapterNo, chapterNo, 0,
                            null, null, targetCanonical, List.of(), current.appliedChangeIds()), change, seenChangeIds));
                }
                return ApplyOutcome.ok();
            }
            case CORRECT -> {
                if (current == null || current.status() != StoryEvent.Status.CLOSED) {
                    return ApplyOutcome.reject("仅允许对已 CLOSED 事件[" + canonicalId + "]执行更正重开");
                }
                boolean hasAuthorCorrection = change.evidenceRefs() != null && change.evidenceRefs().stream()
                        .anyMatch(ref -> ref != null && ref.sourceType() == EvidenceRef.SourceType.AUTHOR_CORRECTION
                                && ref.quote() != null && !ref.quote().isBlank());
                if (!hasAuthorCorrection) {
                    return ApplyOutcome.reject("事件[" + canonicalId + "] CORRECT 必须附带有效的作者提取纠错证据");
                }
                states.put(canonicalId, recordApplied(new EventState(
                        current.definition(), StoryEvent.Status.OPEN, null,
                        current.openedChapter(), chapterNo, null, 0,
                        null, null, null, current.activeConsequences(), current.appliedChangeIds()), change, seenChangeIds));
                return ApplyOutcome.ok();
            }
        }
        return ApplyOutcome.reject("未知事件操作：" + change.kind());
    }

    /** 根据事件状态给出规划参考动作（不擅自强制结束事件）。 */
    public static StoryEvent.Action recommendAction(EventState state,
                                                    boolean hasUnconsumedConsequence,
                                                    boolean plannedReenactment) {
        if (state == null) {
            return StoryEvent.Action.CONTINUE;
        }
        if (plannedReenactment && state.status() == StoryEvent.Status.CLOSED) {
            return StoryEvent.Action.REPLAN;
        }
        if (state.status() == StoryEvent.Status.CLOSED) {
            return hasUnconsumedConsequence ? StoryEvent.Action.FOLLOW_CONSEQUENCE : StoryEvent.Action.AFTERMATH;
        }
        if (state.status() == StoryEvent.Status.DORMANT) {
            return StoryEvent.Action.SWITCH_LINE;
        }
        return StoryEvent.Action.CONTINUE;
    }

    /** 是否触发停滞复查（只触发复查，绝不自动结案）。 */
    public static boolean needsStallReview(EventState state, int stallReviewThreshold) {
        if (state == null || state.status() != StoryEvent.Status.OPEN) {
            return false;
        }
        return state.stalledTouches() >= Math.max(1, stallReviewThreshold);
    }

    /** 暂放事件是否到达最晚复查章（只触发复查，禁止按沉默章数自动结束）。 */
    public static boolean needsDormantRecheck(EventState state, int currentChapter) {
        if (state == null || state.status() != StoryEvent.Status.DORMANT || state.recheckAfterChapter() == null) {
            return false;
        }
        return currentChapter >= state.recheckAfterChapter();
    }

    private static boolean hasValidEvidence(List<EvidenceRef> refs, String expectedManuscriptHash) {
        if (refs == null || refs.isEmpty()) {
            return false;
        }
        for (EvidenceRef ref : refs) {
            if (ref == null || !ref.isStrongWorldEvidence()) {
                continue;
            }
            if (ref.sourceType() == EvidenceRef.SourceType.AUTHOR_CORRECTION) {
                return true;
            }
            if (expectedManuscriptHash == null || expectedManuscriptHash.equals(ref.manuscriptHash())) {
                return true;
            }
        }
        return false;
    }

    private static Integer minOffset(EventChange change) {
        if (change.evidenceRefs() == null || change.evidenceRefs().isEmpty()) {
            return null;
        }
        Integer min = null;
        for (EvidenceRef ref : change.evidenceRefs()) {
            if (ref != null && ref.hasValidSpan()) {
                if (min == null || ref.start() < min) {
                    min = ref.start();
                }
            }
        }
        return min;
    }

    private static boolean hasConflictingTransitions(List<EventChange> group) {
        Set<EventChange.Kind> kinds = new HashSet<>();
        for (EventChange c : group) {
            kinds.add(c.kind());
        }
        if (kinds.contains(EventChange.Kind.CLOSE) && kinds.size() > 1) {
            return true;
        }
        if (kinds.contains(EventChange.Kind.DEFER) && kinds.contains(EventChange.Kind.WAKE)) {
            return true;
        }
        return kinds.contains(EventChange.Kind.RETIRE) && kinds.contains(EventChange.Kind.OPEN);
    }

    private static boolean hasSameOffsetConflict(List<EventChange> sorted) {
        for (int i = 1; i < sorted.size(); i++) {
            EventChange prev = sorted.get(i - 1);
            EventChange curr = sorted.get(i);
            if (Objects.equals(minOffset(prev), minOffset(curr)) && prev.kind() != curr.kind()) {
                if (hasConflictingTransitions(List.of(prev, curr))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static StoryEvent minimalDef(String eventId) {
        return new StoryEvent(eventId, null, List.of(), null, null, List.of(),
                StoryEvent.Origin.WORLD_EVENT, List.of(), List.of());
    }

    private static EventState recordApplied(EventState state, EventChange change, Set<String> seenChangeIds) {
        if (change.changeId() != null) {
            seenChangeIds.add(change.changeId());
        }
        List<String> updatedIds = new ArrayList<>(state.appliedChangeIds());
        if (change.changeId() != null && !updatedIds.contains(change.changeId())) {
            updatedIds.add(change.changeId());
        }
        return new EventState(
                state.definition(), state.status(), state.outcome(),
                state.openedChapter(), state.lastChangedChapter(), state.closedChapter(),
                state.stalledTouches(), state.wakeCondition(), state.recheckAfterChapter(),
                state.mergedIntoEventId(), state.activeConsequences(), updatedIds);
    }

    private static List<String> appendUnique(List<String> base, List<String> extra) {
        if (extra == null || extra.isEmpty()) {
            return base;
        }
        LinkedHashSet<String> set = new LinkedHashSet<>(base == null ? List.of() : base);
        for (String item : extra) {
            if (item != null && !item.isBlank()) {
                set.add(item);
            }
        }
        return Collections.unmodifiableList(new ArrayList<>(set));
    }
}
