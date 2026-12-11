package cn.novel.yonren.domain.novel.service.armory.edit;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.SeedEntry;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity.ScheduleItem;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity.SettlementDecision;
import cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult;
import cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult.Decision;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowScheduleService;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowIds;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowReplay;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowSpanPolicy;
import com.alibaba.fastjson2.JSON;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

import static cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity.*;
import static cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity.DECISION_DONE;
import static cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity.DECISION_VOID;

/** 编辑期间的排期重放。只改工作副本，调用方在最后一章通过后才发布。 */
final class ChapterEditForeshadowState {
    private final ForeshadowScheduleService service;
    private final List<ForeshadowScheduleEntity> originalSchedules;
    private final List<ForeshadowScheduleEntity> schedules;
    private final List<ForeshadowScheduleEntity> compatibleSchedules;
    private final List<ForeshadowSettlementEntity> originalSettlements;
    private final List<ForeshadowSettlementEntity> settlements = new ArrayList<>();
    private final TreeMap<Integer, List<ForeshadowSettlementEntity>> laterSettlements = new TreeMap<>();
    private final Set<Integer> changed;
    private final int replayFrom;

    ChapterEditForeshadowState(ForeshadowScheduleService service, List<ForeshadowScheduleEntity> schedules,
                               List<ForeshadowSettlementEntity> settlements, Set<Integer> changed) {
        this.service = service;
        this.originalSchedules = schedules;
        this.originalSettlements = settlements;
        this.changed = changed;
        this.replayFrom = changed.stream().mapToInt(Integer::intValue).min().orElse(Integer.MAX_VALUE);
        if (changed.isEmpty()) {
            this.schedules = schedules;
            this.compatibleSchedules = schedules;
            this.settlements.addAll(settlements);
            return;
        }
        this.schedules = copy(schedules, ForeshadowScheduleEntity.class);
        for (var settlement : settlements) {
            if (settlement.getStageEndChapter() == null || settlement.getStageEndChapter() < replayFrom) {
                this.settlements.add(settlement);
            } else {
                laterSettlements.computeIfAbsent(settlement.getStageEndChapter(), ignored -> new ArrayList<>())
                        .add(settlement);
            }
        }
        Set<String> changedIds = schedules.stream().flatMap(s -> itemsOf(s).stream()).filter(Objects::nonNull)
                .filter(item -> changed.contains(item.getActualPlantChapter()) || changed.contains(item.getActualPayoffChapter()))
                .map(item -> ForeshadowIds.canonicalId(item.getForeshadowId())).filter(Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());
        this.compatibleSchedules = copy(schedules, ForeshadowScheduleEntity.class);
        for (var schedule : compatibleSchedules) {
            schedule.setItems(itemsOf(schedule).stream().filter(Objects::nonNull)
                    .filter(item -> !changedIds.contains(ForeshadowIds.canonicalId(item.getForeshadowId()))).toList());
        }
        for (var schedule : this.schedules) {
            for (var item : itemsOf(schedule)) if (item != null) rewind(item);
        }
    }

    List<ForeshadowScheduleEntity> schedules() { return schedules; }

    List<ForeshadowScheduleEntity> updatedSchedules() {
        return schedules.equals(originalSchedules) ? null : schedules;
    }

    List<ForeshadowSettlementEntity> updatedSettlements() {
        return settlements.equals(originalSettlements) ? null : settlements;
    }

    void restoreHistory(List<ChapterSummaryEntity> history) {
        ForeshadowReplay.restoreClosures(history, compatibleSchedules, settlements);
    }

    void keepForeshadows(ChapterSummaryEntity previous, ChapterSummaryEntity next, List<ChapterSummaryEntity> before) {
        next.setForeshadowingNew(previous.getForeshadowingNew());
        next.setForeshadowSeeds(copy(previous.getForeshadowSeeds(), SeedEntry.class));
        next.setForeshadowSequence(previous.getForeshadowSequence());
        next.setForeshadowingResolved(previous.getForeshadowingResolved());
        next.setForeshadowResolutionClaims(null);
        next.setForeshadowResult(previous.getForeshadowResult());
        if (next.getChapterNo() < replayFrom) return;
        var projection = ForeshadowReplay.replay(before);
        var result = next.getForeshadowResult();
        if (result == null) {
            removeLegacyStageMirrors(next, projection);
            return;
        }
        var resolutions = result.resolutions().stream().map(decision -> {
            if (!decision.confirmed()) return decision;
            var line = projection.find(decision.foreshadowId(), decision.plantChapter(), decision.legacyContent());
            return line != null && line.open() && Objects.equals(decision.plantChapter(), line.planting().chapterNo())
                    ? decision : unverified(decision, "编辑回流：前序伏笔已不存在或不再待回收");
        }).toList();
        if (!resolutions.equals(result.resolutions())) {
            next.setForeshadowResult(new ForeshadowChapterResult(result.version(), result.manuscriptHash(), result.plantings(), resolutions));
            next.setForeshadowingResolved(resolutions.stream().filter(Decision::confirmed)
                    .map(decision -> StringUtils.defaultIfBlank(decision.foreshadowId(), decision.legacyContent())).distinct().toList());
        }
    }

    void afterChapter(ChapterSummaryEntity summary, List<ChapterSummaryEntity> before) {
        int no = summary.getChapterNo();
        if (no < replayFrom) return;
        if (summary.getForeshadowResult() != null) {
            for (var seed : list(summary.getForeshadowSeeds())) {
                if (seed == null) continue;
                seed.setScheduleId(null);
                seed.setScheduledPayoffChapter(null);
            }
            service.stamp(summary, schedules);
            // 后继稿未变也可能失去原排期：较早的新埋设已占用同一个 S。
            var result = summary.getForeshadowResult();
            var plantings = result.plantings().stream().map(decision -> !decision.confirmed()
                    || list(summary.getForeshadowSeeds()).stream().filter(Objects::nonNull)
                    .anyMatch(seed -> sameId(decision.foreshadowId(), seed.getForeshadowId())
                            && StringUtils.isNotBlank(seed.getScheduleId())
                            && Objects.equals(ForeshadowIds.normalizeScheduleId(decision.scheduleId()),
                            ForeshadowIds.normalizeScheduleId(seed.getScheduleId())))
                    ? decision : unverified(decision, "编辑回流：原排期已无法绑定")).toList();
            if (!plantings.equals(result.plantings())) {
                summary.setForeshadowResult(new ForeshadowChapterResult(result.version(), result.manuscriptHash(), plantings, result.resolutions()));
            }
        } else {
            // 无版本旧稿只重放已有正式排期状态，不以旧摘要裸字符串创建新的 PAID。
            restoreLegacyPlanting(summary);
            service.stamp(ChapterSummaryEntity.builder().chapterNo(no).build(), schedules);
        }
        List<ChapterSummaryEntity> through = new ArrayList<>(before);
        through.add(summary);
        restoreHistory(through);
        var projection = ForeshadowReplay.replay(through);
        if (summary.getForeshadowResult() == null) {
            for (var item : compatibleSchedules.stream().flatMap(s -> itemsOf(s).stream()).toList()) {
                if (!STATUS_PAID.equals(item.getStatus()) || !Objects.equals(item.getActualPayoffChapter(), no)) continue;
                var line = projection.find(item);
                if (line != null && Objects.equals(line.payoffChapter(), no)) {
                    service.applySettlementOutcomes(schedules, List.of(SettlementDecision.builder()
                            .decision(DECISION_DONE).foreshadowId(line.planting().foreshadowId())
                            .chapterNo(line.planting().chapterNo()).content(line.planting().content())
                            .actualPayoffChapter(no).build()), no);
                }
            }
        }
        var stageSettlements = laterSettlements.remove(no);
        if (stageSettlements != null) {
            for (var settlement : stageSettlements) {
                var retained = list(settlement.getDecisions()).stream().filter(d -> validSettlement(d, projection, no)).toList();
                settlements.add(ForeshadowSettlementEntity.builder().stageNo(settlement.getStageNo()).stageEndChapter(no)
                        .decisions(retained).build());
                service.applySettlementOutcomes(schedules, retained, no);
            }
        }
    }

    private boolean validSettlement(SettlementDecision decision, ForeshadowReplay.Projection projection, int stageEnd) {
        if (decision == null || changed.contains(decision.getActualPayoffChapter())) return false;
        var target = projection.find(decision);
        if (target == null || changed.contains(target.planting().chapterNo())
                || decision.getChapterNo() != null && decision.getChapterNo() != target.planting().chapterNo()) return false;
        Integer payoff = decision.getActualPayoffChapter();
        return !DECISION_DONE.equals(decision.getDecision())
                || payoff != null && payoff > target.planting().chapterNo() && payoff <= stageEnd;
    }

    private void removeLegacyStageMirrors(ChapterSummaryEntity summary, ForeshadowReplay.Projection projection) {
        var stages = laterSettlements.get(summary.getChapterNo());
        if (stages == null || stages.isEmpty() || summary.getForeshadowingResolved() == null) return;
        var invalid = stages.stream()
                .flatMap(stage -> list(stage.getDecisions()).stream())
                .filter(Objects::nonNull)
                .filter(d -> DECISION_DONE.equals(d.getDecision()) && !validSettlement(d, projection, summary.getChapterNo())).toList();
        if (!invalid.isEmpty()) {
            summary.setForeshadowingResolved(summary.getForeshadowingResolved().stream().filter(raw -> invalid.stream()
                    .noneMatch(d -> sameId(ForeshadowIds.Reference.parse(raw).id(), d.getForeshadowId())
                            || ForeshadowSpanPolicy.normalize(raw).equals(ForeshadowSpanPolicy.normalize(d.getContent())))).toList());
        }
    }

    private void rewind(ScheduleItem item) {
        if (atOrAfter(item.getParkedAtChapter())) item.setParkedAtChapter(null);
        if (atOrAfter(item.getActualPlantChapter())) {
            item.setStatus(STATUS_PLANNED);
            item.setForeshadowId(null);
            item.setActualPlantChapter(null);
            item.setActualPayoffChapter(null);
            item.setParkedAtChapter(null);
        } else if (atOrAfter(item.getActualPayoffChapter())
                || STATUS_DROPPED.equals(item.getStatus()) && laterSettlements.values().stream()
                .flatMap(List::stream)
                .flatMap(s -> list(s.getDecisions()).stream()).filter(Objects::nonNull)
                .anyMatch(d -> DECISION_VOID.equals(d.getDecision()) && matches(item, d))) {
            item.setStatus(item.getActualPlantChapter() == null ? STATUS_PLANNED : STATUS_PLANTED);
            item.setActualPayoffChapter(null);
        } else if (STATUS_MISSED.equals(item.getStatus()) && item.getPlantChapter() != null
                && (long) item.getPlantChapter() + ForeshadowScheduleService.PLANT_MATCH_WINDOW + 1 >= replayFrom) {
            item.setStatus(STATUS_PLANNED);
        }
    }

    private void restoreLegacyPlanting(ChapterSummaryEntity summary) {
        // 遍历原版与副本的同一位置，仅恢复能以本章旧稳定 F 定位、且未被新历史抢占的原事件。
        for (int i = 0; i < schedules.size(); i++) {
            var old = itemsOf(originalSchedules.get(i));
            var current = itemsOf(schedules.get(i));
            for (int j = 0; j < old.size(); j++) {
                var item = old.get(j);
                var target = current.get(j);
                if (item == null || target == null || !Objects.equals(item.getActualPlantChapter(), summary.getChapterNo())
                        || !STATUS_PLANNED.equals(target.getStatus())) continue;
                var seeds = list(summary.getForeshadowSeeds()).stream().filter(Objects::nonNull)
                        .filter(seed -> sameId(seed.getForeshadowId(), item.getForeshadowId())).limit(2).toList();
                if (seeds.size() != 1) continue;
                target.setStatus(STATUS_PLANTED);
                target.setActualPlantChapter(item.getActualPlantChapter());
                target.setForeshadowId(item.getForeshadowId());
            }
        }
    }

    private static Decision unverified(Decision decision, String reason) {
        return new Decision(decision.claim(), decision.foreshadowId(), decision.scheduleId(), decision.plantChapter(),
                decision.legacyContent(), ForeshadowChapterResult.Status.UNVERIFIED, ForeshadowChapterResult.Source.NONE, null, reason);
    }

    private boolean atOrAfter(Integer chapterNo) { return chapterNo != null && chapterNo >= replayFrom; }

    private static boolean matches(ScheduleItem item, SettlementDecision decision) {
        if (StringUtils.isNotBlank(decision.getForeshadowId())) return sameId(item.getForeshadowId(), decision.getForeshadowId());
        return Objects.equals(item.getActualPlantChapter(), decision.getChapterNo()) && StringUtils.isNotBlank(decision.getContent())
                && ForeshadowSpanPolicy.normalize(item.getIntent()).equals(ForeshadowSpanPolicy.normalize(decision.getContent()));
    }

    private static boolean sameId(String a, String b) {
        String id = ForeshadowIds.canonicalId(a);
        return id != null && id.equals(ForeshadowIds.canonicalId(b));
    }

    private static <T> List<T> copy(List<T> items, Class<T> type) {
        return items == null ? null : JSON.parseArray(JSON.toJSONString(items), type);
    }

    private static <T> List<T> list(List<T> items) { return items == null ? List.of() : items; }
}
