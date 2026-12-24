package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity.ScheduleItem;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity;
import cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowIds;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowIds.Reference;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowSpanPolicy;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class ForeshadowScheduleService {

    public static final int PLANT_MATCH_WINDOW = 2;

    /** 跨阶段排期按来源编号去重。未实际埋设的构想不自动升级为读者承诺。 */
    public static List<String> outstandingAtFinale(List<ForeshadowScheduleEntity> schedules) {
        var gaps = new java.util.LinkedHashSet<String>();
        for (var line : scheduleLines(schedules)) {
            var item = line.latest();
            if (ForeshadowScheduleEntity.STATUS_DROPPED.equals(item.getStatus())) continue;
            if (line.consistent() && ForeshadowScheduleEntity.STATUS_PAID.equals(item.getStatus())
                    && item.getActualPayoffChapter() != null) continue;
            if (item.getActualPlantChapter() != null || StringUtils.isNotBlank(item.getForeshadowId())
                    || ForeshadowScheduleEntity.STATUS_PLANTED.equals(item.getStatus())) {
                gaps.add(line.scheduleId() + " " + item.getIntent());
            }
        }
        return List.copyOf(gaps);
    }

    record ScheduleLine(String scheduleId, List<ScheduleItem> copies) {
        ScheduleItem latest() { return copies.get(copies.size() - 1); }

        boolean consistent() {
            var last = latest();
            String intent = ForeshadowSpanPolicy.normalize(last.getIntent());
            return copies.stream().allMatch(copy -> Objects.equals(copy.getPlantChapter(), last.getPlantChapter())
                    && Objects.equals(copy.getPayoffChapter(), last.getPayoffChapter())
                    && intent.equals(ForeshadowSpanPolicy.normalize(copy.getIntent())));
        }

        Reference reference() {
            return new Reference(latest().getForeshadowId(), latest().getIntent());
        }

        int actualPlantChapter() {
            return Objects.requireNonNullElse(latest().getActualPlantChapter(),
                    Objects.requireNonNullElse(latest().getPlantChapter(), 0));
        }

        boolean plantable(int chapterNo) {
            ScheduleItem item = latest();
            return consistent() && ForeshadowScheduleEntity.STATUS_PLANNED.equals(item.getStatus())
                    && item.getPlantChapter() != null && item.getPayoffChapter() != null
                    && Math.abs((long) chapterNo - item.getPlantChapter()) <= PLANT_MATCH_WINDOW;
        }

        List<ScheduleItem> withStatus(String status) {
            Set<ScheduleItem> dedup = Collections.newSetFromMap(new IdentityHashMap<>());
            return copies.stream().filter(item -> status.equals(item.getStatus()) && dedup.add(item)).toList();
        }
    }

    /** 老排期按完整列表的初见顺序获得候选编号，未认领前只读；不随窗口和候选筛选重新编号。 */
    static List<ScheduleLine> scheduleLines(List<ForeshadowScheduleEntity> schedules) {
        if (schedules == null) return List.of();
        Map<String, List<ScheduleItem>> legacyGroups = new LinkedHashMap<>();
        Set<String> reserved = new HashSet<>();
        for (var schedule : schedules) {
            for (var item : ForeshadowScheduleEntity.itemsOf(schedule)) {
                if (item == null || StringUtils.isBlank(item.getIntent())) continue;
                String sid = ForeshadowIds.extractScheduleId(item.getScheduleId());
                String key = sid;
                if (sid != null) {
                    reserved.add(sid);
                } else {
                    key = item.getPlantChapter() + "/" + item.getPayoffChapter() + "/"
                            + new Reference(item.getForeshadowId(), item.getIntent()).key();
                }
                legacyGroups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(item);
            }
        }
        int ordinal = 0;
        List<ScheduleLine> lines = new ArrayList<>();
        for (var entry : legacyGroups.entrySet()) {
            ordinal++;
            String sid = entry.getKey();
            if (!reserved.contains(sid)) {
                int plantNo = Math.max(0, Objects.requireNonNullElse(entry.getValue().get(0).getPlantChapter(), 0));
                String base = "S0-" + plantNo + "-" + ordinal;
                sid = base;
                for (int collision = 1; !reserved.add(sid); collision++) {
                    sid = base + "-" + collision;
                }
            }
            lines.add(new ScheduleLine(sid, entry.getValue()));
        }
        return lines;
    }

    public String plantInstructions(List<ForeshadowScheduleEntity> schedules, int chapterNo) {
        return plantInstructions(schedules, chapterNo, 20);
    }

    public String plantInstructions(List<ForeshadowScheduleEntity> schedules, int chapterNo, int candidateLimit) {
        List<String> rendered = scheduleLines(schedules).stream().filter(line -> line.plantable(chapterNo))
                .limit(Math.max(1, candidateLimit))
                .map(line -> "[" + line.scheduleId() + "] " + line.latest().getIntent()).toList();
        return rendered.isEmpty() ? "" : "\n【待埋排期】只有本章正文确实埋下对应事件时，"
                + "才在对应 foreshadowSeeds 条目的 scheduleId 字段回抄排期编号（如 \"S1-1\"），"
                + "content 与 foreshadowingNew 保持一致，excerpt 必须引用支持该事件的连续正文。\n"
                + String.join("\n", rendered);
    }

    public StampResult stamp(ChapterSummaryEntity summary, List<ForeshadowScheduleEntity> schedules) {
        if (summary == null || summary.getChapterNo() == null) return StampResult.EMPTY;
        List<ScheduleLine> lines = scheduleLines(schedules);
        if (lines.isEmpty()) return StampResult.EMPTY;
        int chapterNo = summary.getChapterNo();
        var result = summary.getForeshadowResult();
        int planted;
        int paid;
        if (result == null) {
            planted = plantLegacy(summary, lines, chapterNo);
            paid = payLegacy(summary, lines, chapterNo);
        } else if (result.appliesTo(summary.getManuscriptHash())) {
            planted = plantConfirmed(summary, lines, chapterNo, result.plantings());
            paid = payConfirmed(lines, chapterNo, result.resolutions());
        } else {
            return StampResult.EMPTY;
        }
        int missed = 0;
        for (var line : lines) {
            var item = line.latest();
            if (line.consistent() && ForeshadowScheduleEntity.STATUS_PLANNED.equals(item.getStatus())
                    && item.getPlantChapter() != null && (long) chapterNo - item.getPlantChapter() > PLANT_MATCH_WINDOW) {
                line.withStatus(ForeshadowScheduleEntity.STATUS_PLANNED)
                        .forEach(copy -> copy.setStatus(ForeshadowScheduleEntity.STATUS_MISSED));
                missed++;
            }
        }
        return new StampResult(planted, paid, missed, lines.size());
    }

    private static int plantConfirmed(ChapterSummaryEntity summary, List<ScheduleLine> lines, int chapterNo,
                                       List<ForeshadowChapterResult.Decision> decisions) {
        if (summary.getForeshadowSeeds() == null || decisions.isEmpty()) return 0;
        Map<String, Integer> scheduleClaims = new HashMap<>();
        Map<String, Integer> seedClaims = new HashMap<>();
        for (var decision : decisions) {
            if (!decision.confirmed()) continue;
            scheduleClaims.merge(ForeshadowIds.normalizeScheduleId(decision.scheduleId()), 1, Integer::sum);
            seedClaims.merge(ForeshadowIds.canonicalId(decision.foreshadowId()), 1, Integer::sum);
        }
        int planted = 0;
        for (var decision : decisions) {
            if (!decision.confirmed() || !Integer.valueOf(chapterNo).equals(decision.plantChapter())
                    || StringUtils.isBlank(decision.quote())) continue;
            String sid = ForeshadowIds.normalizeScheduleId(decision.scheduleId());
            String fid = ForeshadowIds.canonicalId(decision.foreshadowId());
            if (sid == null || fid == null || scheduleClaims.get(sid) != 1 || seedClaims.get(fid) != 1) continue;
            var seeds = summary.getForeshadowSeeds().stream().filter(Objects::nonNull)
                    .filter(seed -> fid.equals(ForeshadowIds.canonicalId(seed.getForeshadowId()))).limit(2).toList();
            if (seeds.size() != 1) continue;
            var seed = seeds.get(0);
            var hit = lines.stream().filter(line -> sid.equals(line.scheduleId()) && line.plantable(chapterNo))
                    .findFirst().orElse(null);
            if (hit == null || Boolean.FALSE.equals(seed.getResolvable())
                    || !Objects.equals(decision.claim(), seed.getContent())) continue;
            seed.setExcerpt(decision.quote());
            bindPlanting(hit, seed, chapterNo);
            planted++;
        }
        return planted;
    }

    private static int payConfirmed(List<ScheduleLine> lines, int chapterNo,
                                     List<ForeshadowChapterResult.Decision> decisions) {
        int paid = 0;
        for (var decision : decisions) {
            if (!decision.confirmed() || decision.plantChapter() == null || decision.plantChapter() >= chapterNo
                    || StringUtils.isBlank(decision.quote())) continue;
            ScheduleLine hit = matchPlanted(lines, decision.foreshadowId(), decision.plantChapter(), decision.legacyContent());
            if (hit != null) {
                pay(hit, chapterNo);
                paid++;
            }
        }
        return paid;
    }

    private static int plantLegacy(ChapterSummaryEntity summary, List<ScheduleLine> lines, int chapterNo) {
        var plantable = lines.stream().filter(line -> line.plantable(chapterNo)).toList();
        int planted = 0;
        if (summary.getForeshadowSeeds() != null) {
            for (var seed : summary.getForeshadowSeeds()) {
                if (seed == null || StringUtils.isBlank(seed.getContent()) || seed.getScheduledPayoffChapter() != null) continue;
                var ref = new Reference(seed.getForeshadowId(), seed.getContent());
                String sid = ForeshadowIds.extractScheduleId(seed.getScheduleId());
                ScheduleLine hit = null;
                if (sid != null) {
                    hit = plantable.stream().filter(line -> sid.equals(line.scheduleId()) && line.plantable(chapterNo))
                            .findFirst().orElse(null);
                    if (hit == null) {
                        if (lines.stream().anyMatch(line -> sid.equals(line.scheduleId()))) continue;
                        seed.setScheduleId(null);
                    }
                }
                if (hit == null) hit = ref.matchPlantable(plantable, ScheduleLine::reference);
                if (hit == null || !hit.plantable(chapterNo)) continue;
                bindPlanting(hit, seed, chapterNo);
                planted++;
            }
        }
        return planted;
    }

    private static void bindPlanting(ScheduleLine line, ChapterSummaryEntity.SeedEntry seed, int chapterNo) {
        seed.setScheduledPayoffChapter(line.latest().getPayoffChapter());
        seed.setScheduleId(line.scheduleId());
        for (var copy : line.withStatus(ForeshadowScheduleEntity.STATUS_PLANNED)) {
            copy.setStatus(ForeshadowScheduleEntity.STATUS_PLANTED);
            copy.setActualPlantChapter(chapterNo);
            if (StringUtils.isNotBlank(seed.getForeshadowId())) copy.setForeshadowId(seed.getForeshadowId());
            copy.setScheduleId(line.scheduleId());
        }
    }

    private static int payLegacy(ChapterSummaryEntity summary, List<ScheduleLine> lines, int chapterNo) {
        var plantedLines = lines.stream().filter(line -> isPlanted(line)
                || Integer.valueOf(chapterNo).equals(line.latest().getActualPayoffChapter())).toList();
        int paid = 0;
        if (summary.getForeshadowingResolved() != null) {
            for (String resolved : summary.getForeshadowingResolved()) {
                var hit = Reference.parse(resolved).resolve(plantedLines, ScheduleLine::reference);
                if (hit == null || !isPlanted(hit) || hit.actualPlantChapter() >= chapterNo) continue;
                pay(hit, chapterNo);
                paid++;
            }
        }
        return paid;
    }

    private static void pay(ScheduleLine line, int chapterNo) {
        for (var copy : line.withStatus(ForeshadowScheduleEntity.STATUS_PLANTED)) {
            copy.setStatus(ForeshadowScheduleEntity.STATUS_PAID);
            copy.setActualPayoffChapter(chapterNo);
        }
    }

    private static boolean isPlanted(ScheduleLine line) {
        return line.consistent() && ForeshadowScheduleEntity.STATUS_PLANTED.equals(line.latest().getStatus());
    }

    private static ScheduleLine matchPlanted(List<ScheduleLine> lines, String id, Integer plantChapter, String legacyText) {
        String fid = ForeshadowIds.canonicalId(id);
        if (fid == null && (StringUtils.isNotBlank(id) || StringUtils.isBlank(legacyText))) return null;
        String normalized = ForeshadowSpanPolicy.normalize(legacyText);
        var matches = lines.stream().filter(ForeshadowScheduleService::isPlanted)
                .filter(line -> fid != null || plantChapter == null || plantChapter <= 0 || line.actualPlantChapter() == plantChapter)
                .filter(line -> fid == null ? normalized.equals(line.reference().text()) : fid.equals(line.reference().id()))
                .limit(2).toList();
        return matches.size() == 1 ? matches.get(0) : null;
    }

    /**
     * 把阶段出口裁决的结果回写到排期表：{@code DONE} → 置 PAID，{@code PARKED} → 记长线在养。
     *
     * 闭环的最后一段：裁决说"这条线已在第 X 章完成"，排期项就必须真的关掉。
     * 只把 DONE 写进结算文件而不回写排期表，它下一段仍会以「逾期补收」再被下令一次——
     * 章节摘要漏登已兑现的伏笔时，阶段结算可补写这次回收。
     *
     * PARKED 是另一半：有些线判 DONE 不对（它确实还没兑现），
     * 判 RECOVER 也不对（没有可指定的回收章，只会被每段催一遍）。它们在排期项上打
     * {@code parkedAtChapter} 标记——保留追踪、但不再进逾期补收/挂起，也不再被送回裁决。
     *
     * 与章节回收共用稳定 ID 或唯一原文的匹配口径。
     *
     * @param decidedAtChapter 本次裁决发生在哪一章的出口（记录进 {@code parkedAtChapter} 供复盘）
     * @return 实际回写条数（0 = 无 DONE/PARKED 或无命中）
     */
    public int applySettlementOutcomes(List<ForeshadowScheduleEntity> schedules,
                                       List<ForeshadowSettlementEntity.SettlementDecision> decisions,
                                       int decidedAtChapter) {
        if (schedules == null || schedules.isEmpty() || decisions == null || decisions.isEmpty()) {
            return 0;
        }
        List<ScheduleLine> plantedLines = scheduleLines(schedules).stream()
                .filter(ForeshadowScheduleService::isPlanted).toList();
        int written = 0;
        for (var decision : decisions) {
            if (decision == null) continue;
            var hit = matchPlanted(plantedLines, decision.getForeshadowId(), decision.getChapterNo(), decision.getContent());
            if (hit == null) continue;
            for (var copy : hit.withStatus(ForeshadowScheduleEntity.STATUS_PLANTED)) {
                if (ForeshadowSettlementEntity.DECISION_DONE.equals(decision.getDecision()) && decision.getActualPayoffChapter() != null) {
                    copy.setStatus(ForeshadowScheduleEntity.STATUS_PAID);
                    copy.setActualPayoffChapter(decision.getActualPayoffChapter());
                    written++;
                } else if (ForeshadowSettlementEntity.DECISION_VOID.equals(decision.getDecision())) {
                    copy.setStatus(ForeshadowScheduleEntity.STATUS_DROPPED);
                    written++;
                } else if (ForeshadowSettlementEntity.DECISION_PARKED.equals(decision.getDecision()) && !copy.parked()) {
                    copy.setParkedAtChapter(decidedAtChapter);
                    written++;
                }
            }
        }
        return written;
    }

    /**
     * 一次打标的统计（供日志与测试断言）。
     *
     * @param planted 本次新打标（PLANNED→PLANTED）的条数
     * @param paid    本次判为已兑现（PLANTED→PAID）的条数
     * @param missed  本次到期未埋（PLANNED→MISSED）的条数
     * @param total   排期表内条目总数
     */
    public record StampResult(int planted, int paid, int missed, int total) {
        public static final StampResult EMPTY = new StampResult(0, 0, 0, 0);

        /** 本次是否发生了任何状态变化 */
        public boolean changed() {
            return planted > 0 || paid > 0 || missed > 0;
        }
    }
}
