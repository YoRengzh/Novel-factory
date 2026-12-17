package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.config.StoryProperties.NarrativeProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect;
import cn.novel.yonren.domain.novel.model.valobj.narrative.PlanBinding;
import cn.novel.yonren.domain.novel.model.valobj.narrative.PlanBinding.Dependency;
import cn.novel.yonren.domain.novel.model.valobj.narrative.PlanBinding.DependencyKind;
import cn.novel.yonren.domain.novel.service.armory.memory.CharacterStateProjector;
import cn.novel.yonren.domain.novel.service.armory.narrative.EffectiveRoutePolicy;
import cn.novel.yonren.domain.novel.service.armory.narrative.EventEvidenceBinder;
import cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay;
import cn.novel.yonren.domain.novel.service.armory.narrative.EventLifecyclePolicy.EventState;
import org.apache.commons.lang3.StringUtils;

import java.util.*;

/** 同一段的初排和重试共用目录。模型只选短编号，事实状态和正式 ID 由服务端确定。 */
record PlanPremises(NarrativeProperties config, Map<String, Dependency> choices, String prompt) {
    private static boolean enabled(NarrativeProperties config) {
        return config != null && config.getMode() == NarrativeProperties.Mode.APPLY
                && config.getMaxAutoScope() != NarrativeProperties.AutoScope.NONE;
    }

    static PlanPremises from(List<ChapterSummaryEntity> history, int start, NarrativeProperties config) {
        return from(history, start, config, List.of());
    }

    static PlanPremises from(List<ChapterSummaryEntity> history, int start, NarrativeProperties config,
                             Collection<String> preferredTargetIds) {
        if (!enabled(config) || history == null || history.isEmpty()) {
            return new PlanPremises(config, Map.of(), "");
        }
        Set<String> preferred = preferredTargetIds == null || preferredTargetIds.isEmpty()
                ? Set.of() : new LinkedHashSet<>(preferredTargetIds);
        var choices = new LinkedHashMap<String, Dependency>();
        var lines = new StringBuilder();
        var view = NarrativeReplay.through(history, start - 1);
        int i = 0;
        var events = view.openEvents().stream()
                .filter(e -> view.isEventTrusted(e.definition().eventId()))
                .sorted(Comparator.comparing((EventState e) -> !preferred.contains(e.definition().eventId()))
                        .thenComparing(Comparator.comparingInt(EventState::lastChangedChapter).reversed())
                        .thenComparing(e -> e.definition().eventId()))
                .limit(6).toList();
        for (var event : events) {
            var def = event.definition();
            String key = "E" + (++i);
            choices.put(key, new Dependency(DependencyKind.REQUIRES_OPEN, def.eventId(), "OPEN", "CHAPTER"));
            lines.append(key).append(" 第").append(event.lastChangedChapter()).append("章在册 ")
                    .append(StringUtils.left(def.question(), 80)).append('\n');
        }
        // 到期休眠事件（与摘要目录同源）：若本章安排唤醒，选 W 编号写入追踪而不作 REQUIRES_OPEN 硬前提
        var wakeEvents = new LinkedHashMap<String, EventState>();
        for (var due : EventEvidenceBinder.focusDueDormantEvents(view, preferred, EventEvidenceBinder.PLANNING_CUE_LIMIT)) {
            wakeEvents.putIfAbsent(due.definition().eventId(), due);
        }
        for (String prefId : preferred) {
            var state = view.eventOf(prefId);
            if (state != null && state.definition() != null
                    && view.isEventTrusted(state.definition().eventId())
                    && state.status() == cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent.Status.DORMANT) {
                wakeEvents.putIfAbsent(state.definition().eventId(), state);
            }
        }
        int w = 0;
        for (var dormant : wakeEvents.values()) {
            var def = dormant.definition();
            String key = "W" + (++w);
            choices.put(key, new Dependency(DependencyKind.SOFT_MOTIVE, def.eventId(), "WAKE", "CHAPTER"));
            lines.append(key).append(" 休眠待唤醒 ").append(StringUtils.left(def.question(), 60));
            if (StringUtils.isNotBlank(dormant.wakeCondition())) {
                lines.append("（唤醒条件：").append(StringUtils.left(dormant.wakeCondition(), 40)).append('）');
            }
            lines.append('\n');
        }
        // 待承接后果（与规划提示及摘要目录同源）：若本章安排实际承接，选 C 编号共享稳定身份
        var consequences = EventEvidenceBinder.focusConsequences(view, preferred, EventEvidenceBinder.PLANNING_CUE_LIMIT);
        int c = 0;
        for (String ref : consequences) {
            String key = "C" + (++c);
            choices.put(key, new Dependency(DependencyKind.SOFT_MOTIVE, ref, "CONSUME", "CHAPTER"));
            String eventId = EventEvidenceBinder.eventIdOfConsequence(ref);
            var state = eventId == null ? null : view.eventOf(eventId);
            lines.append(key).append(" 待承接后果 ");
            if (state != null && state.definition() != null && StringUtils.isNotBlank(state.definition().question())) {
                lines.append('[').append(StringUtils.left(state.definition().question(), 36)).append("] ");
            }
            lines.append(StringUtils.left(EventEvidenceBinder.consequenceDisplayText(ref), 72)).append('\n');
        }
        var cast = CharacterStateProjector.project(history, start);
        var facts = cast.facts().values().stream()
                .filter(Objects::nonNull)
                .filter(f -> f.factId() != null && !cast.unresolvedIds().contains(f.factId()))
                .filter(f -> f.kind() == CharacterEffect.Kind.COMMITMENT && f.state() == CharacterEffect.State.ACCEPTED
                        || f.kind() == CharacterEffect.Kind.DECISION && f.state() == CharacterEffect.State.ESTABLISHED)
                .sorted(Comparator.comparing((CharacterEffect f) -> !preferred.contains(f.factId()))
                        .thenComparing(CharacterEffect::chapterNo, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(CharacterEffect::factId))
                .limit(6).toList();
        i = 0;
        for (var fact : facts) {
            String key = "P" + (++i);
            // 同一人物可以保留决定的身份和状态、改变决定的内容；附带 expectedEffectId 以区分未变更的同一事实与新版本覆盖。
            choices.put(key, new Dependency(DependencyKind.REQUIRES_STATE, fact.factId(), fact.state().name(),
                    "CHAPTER", fact.value(), fact.effectId()));
            lines.append(key).append(" 第").append(fact.chapterNo()).append("章 ").append(fact.character()).append(' ')
                    .append(StringUtils.left(fact.value(), 80)).append('\n');
        }
        String prompt = choices.isEmpty() ? "" : """

                【可选前提与本章承接项】在对应章 JSON 的 premiseRefs 数组中填对应编号（无则填 []，不要输出 planBinding）：
                - E 编号（进行中事件前提）：仅当该事件一旦结案或休眠就会使本章行动无法成立时填写；仅提及、回忆或写余波不填 E 编号。
                - W 编号（休眠待唤醒事件）：若本章安排触发唤醒条件并重启该事项时填写。
                - C 编号（已关闭事件的待承接后果）：若本章安排实际承接该后果时填写。
                - P 编号（人物承诺/决定前提）：若人物撤回该承诺或决定会使本章行动无法成立时填写。
                E 只表示事件仍在跟踪，P 不代表已经履行。相对时间按原章理解。以最新正文为准，已经解决的事不要重演。
                """ + lines;
        return new PlanPremises(config, choices, prompt);
    }

    void bind(StageBlueprintEntity stage, ChapterPlanItemEntity item) {
        bind(null, stage, null, item);
    }

    void bind(List<StageBlueprintEntity> stages, StageBlueprintEntity stage,
              List<ChapterSummaryEntity> history, ChapterPlanItemEntity item) {
        var refs = item.getPremiseRefs();
        item.setPremiseRefs(null);
        item.setPlanBinding(null);
        EffectiveRoutePolicy.bind(stages, stage, history, item, config);
        if (!enabled(config)) return;
        // 重排后最后一个前提可能刚好失效，仍保留同一阶段的身份以便比较新旧计划。
        var route = item.getPlanBinding();
        var deps = new LinkedHashSet<Dependency>();
        var events = new LinkedHashSet<String>();
        if (route != null) {
            deps.addAll(route.dependsOn());
            events.addAll(route.eventRefs());
        }
        for (String ref : refs == null ? List.<String>of() : refs) {
            if (ref == null) continue;
            var dep = choices.get(ref.trim());
            if (dep == null) continue;
            deps.add(dep);
            if (dep.kind() == DependencyKind.REQUIRES_OPEN) {
                events.add(dep.targetId());
            } else if (dep.kind() == DependencyKind.SOFT_MOTIVE && StringUtils.isNotBlank(dep.targetId())) {
                String eventId = "CONSUME".equalsIgnoreCase(dep.expectedState())
                        ? EventEvidenceBinder.eventIdOfConsequence(dep.targetId())
                        : dep.targetId();
                if (StringUtils.isNotBlank(eventId)) events.add(eventId);
            }
        }
        String objective = stage == null || stage.getStageNo() == null ? null : "stage-" + stage.getStageNo();
        item.setPlanBinding(new PlanBinding(item.getChapterNo(), route == null ? null : route.basePlanHash(),
                route == null ? objective : route.objectiveId(), route == null ? 1 : route.routeRevision(),
                null, null, List.copyOf(events), List.copyOf(deps), route == null ? List.of() : route.lockedRefs(),
                null, config.getPolicyVersion()));
    }
}
