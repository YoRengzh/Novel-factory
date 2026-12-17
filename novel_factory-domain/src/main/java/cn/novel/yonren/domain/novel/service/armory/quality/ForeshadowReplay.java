package cn.novel.yonren.domain.novel.service.armory.quality;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.SeedEntry;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity.ScheduleItem;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity.SettlementDecision;
import cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult.Decision;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowIds.Reference;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

import static cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity.DECISION_DONE;
import static cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity.DECISION_PARKED;
import static cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity.DECISION_VOID;

/** 伏笔账的唯一重放口径：先定位身份，再投影状态；从不改写埋设或回收的原始摘要。 */
public final class ForeshadowReplay {
    private static final String LEGACY_PAID_REASON = "旧排期 PAID：F 与实际埋设、回收章唯一对齐";

    private ForeshadowReplay() {
    }

    public enum State { OPEN, PARKED, DONE, VOID }

    public record Planting(int chapterNo, String content, String foreshadowId, String excerpt, Integer importance,
                           boolean hasSeed, Boolean resolvable, Integer scheduledPayoffChapter, String scheduleId) {
        public boolean countedForSpan() {
            return Boolean.TRUE.equals(resolvable);
        }

        private Reference legacyReference() {
            return new Reference(foreshadowId, content);
        }
    }

    public record Line(Planting planting, State state, Integer payoffChapter, Integer parkedAtChapter) {
        public boolean open() {
            return state == State.OPEN || state == State.PARKED;
        }

        public boolean parked() {
            return state == State.PARKED;
        }

        public boolean overdueAt(int chapterNo) {
            return state == State.OPEN && planting.scheduledPayoffChapter() != null
                    && chapterNo > planting.scheduledPayoffChapter();
        }
    }

    public record UnverifiedResolution(int chapterNo, String lineKey, String reason) {
        public boolean disabledOrNoModel() {
            return "DISABLED".equals(reason) || "NO_MODEL".equals(reason);
        }
    }

    public record UnverifiedStats(int distinctLines, int totalCandidates, int disabledOrNoModelCount) {
        public boolean allDisabledOrNoModel() {
            return totalCandidates > 0 && disabledOrNoModelCount == totalCandidates;
        }
    }

    public record Projection(List<Line> lines, List<UnverifiedResolution> unverifiedResolutions) {
        public Projection {
            lines = List.copyOf(lines);
            unverifiedResolutions = unverifiedResolutions == null ? List.of() : List.copyOf(unverifiedResolutions);
        }

        public Projection(List<Line> lines) {
            this(lines, List.of());
        }

        public Line find(String id, Integer plantChapter, String content) {
            return unique(lines, line -> matches(line.planting(), id, plantChapter, content));
        }

        public Line find(ScheduleItem item) {
            return find(item.getForeshadowId(), item.getActualPlantChapter(), item.getIntent());
        }

        public Line find(SettlementDecision decision) {
            return find(decision.getForeshadowId(), decision.getChapterNo(), decision.getContent());
        }

        public Set<String> unverifiedOpenLineKeys() {
            if (unverifiedResolutions.isEmpty()) {
                return Set.of();
            }
            Set<String> openKeys = new HashSet<>();
            for (Line line : lines) {
                if (line.open()) {
                    openKeys.add(lineKey(line.planting()));
                }
            }
            Set<String> result = new HashSet<>();
            for (UnverifiedResolution item : unverifiedResolutions) {
                if (openKeys.contains(item.lineKey())) {
                    result.add(item.lineKey());
                }
            }
            return Set.copyOf(result);
        }

        public boolean hasUnverifiedResolution(Line line) {
            if (line == null || !line.open() || unverifiedResolutions.isEmpty()) {
                return false;
            }
            String key = lineKey(line.planting());
            return unverifiedResolutions.stream().anyMatch(item -> key.equals(item.lineKey()));
        }

        public boolean hasUnverifiedResolution(ForeshadowSpanPolicy.Pending pending) {
            if (pending == null || unverifiedResolutions.isEmpty()) {
                return false;
            }
            Set<String> openUnverified = unverifiedOpenLineKeys();
            if (openUnverified.isEmpty()) {
                return false;
            }
            for (Line line : lines) {
                if (!line.open()) {
                    continue;
                }
                Planting p = line.planting();
                if (p.chapterNo() == pending.plantChapterNo()
                        && Objects.equals(p.content(), pending.content())
                        && openUnverified.contains(lineKey(p))) {
                    return true;
                }
            }
            return false;
        }

        public UnverifiedStats unverifiedInRange(int startChapter, int endChapter) {
            if (unverifiedResolutions.isEmpty()) {
                return new UnverifiedStats(0, 0, 0);
            }
            Set<String> openKeys = unverifiedOpenLineKeys();
            Set<String> distinct = new HashSet<>();
            int total = 0;
            int disabledCount = 0;
            for (UnverifiedResolution item : unverifiedResolutions) {
                if (item.chapterNo() < startChapter || item.chapterNo() > endChapter) {
                    continue;
                }
                if (!openKeys.contains(item.lineKey())) {
                    continue;
                }
                distinct.add(item.lineKey());
                total++;
                if (item.disabledOrNoModel()) {
                    disabledCount++;
                }
            }
            return new UnverifiedStats(distinct.size(), total, disabledCount);
        }

        /** 旧调用方只提供原文时，歧义宁可不排除；新的结算一律传结构化身份。 */
        Projection excludingLegacyVoids(Collection<String> voided) {
            if (voided == null || voided.isEmpty()) return this;
            Set<Line> excluded = new HashSet<>();
            for (String raw : voided) {
                Reference ref = Reference.parse(raw);
                if (ref.id() == null && ref.text().isEmpty()) continue;
                Line hit = unique(lines, line -> ref.id() != null ? ref.id().equals(line.planting().foreshadowId())
                        : ref.text().equals(line.planting().legacyReference().text()));
                if (hit != null) excluded.add(hit);
            }
            return new Projection(lines.stream()
                    .map(line -> excluded.contains(line) ? new Line(line.planting(), State.VOID, null, null) : line)
                    .toList(), unverifiedResolutions);
        }
    }

    public static Projection replay(List<ChapterSummaryEntity> summaries) {
        return replay(summaries, null);
    }

    public static Projection replay(List<ChapterSummaryEntity> summaries, List<ForeshadowSettlementEntity> settlements) {
        return through(summaries, settlements, Integer.MAX_VALUE);
    }

    public static Projection through(List<ChapterSummaryEntity> summaries, List<ForeshadowSettlementEntity> settlements,
                                     int throughChapter) {
        var chapters = chaptersThrough(summaries, throughChapter);
        Map<Integer, List<SettlementDecision>> closures = stageClosures(settlements);
        chapters.forEach((no, group) -> {
            for (var summary : group) {
                for (var decision : list(summary.getForeshadowClosures())) {
                    if (isClosure(decision) && (isLegacyPaid(decision)
                            ? summary.getForeshadowResult() == null : settlements == null)) {
                        closures.computeIfAbsent(no, ignored -> new ArrayList<>()).add(decision);
                    }
                }
            }
        });
        return replay(chapters, closures);
    }

    /** 在内存中覆盖章末镜像，以阶段文件为准；旧 PAID 只补有实际章号且唯一对齐的无版本回收章。 */
    public static void restoreClosures(List<ChapterSummaryEntity> summaries, List<ForeshadowScheduleEntity> schedules,
                                       List<ForeshadowSettlementEntity> settlements) {
        var chapters = chaptersThrough(summaries, Integer.MAX_VALUE);
        Map<Integer, List<SettlementDecision>> closures = stageClosures(settlements);
        if (!chapters.isEmpty() && schedules != null && !schedules.isEmpty()) {
            Projection authoritative = replay(chapters, closures);
            restoreLegacyPaid(chapters, schedules, authoritative, closures);
        }
        for (var group : chapters.values()) {
            for (var summary : group) replaceMirrors(summary, closures.get(summary.getChapterNo()));
        }
    }

    /** 仅同步本次阶段出口；保留同章已有其他伏笔的结案决定和已经恢复的旧排期镜像，按稳定 ID / 旧账逐条合并。 */
    public static void mirrorStageClosure(List<ChapterSummaryEntity> summaries, ForeshadowSettlementEntity settlement) {
        if (settlement == null || settlement.getStageEndChapter() == null) return;
        for (var summary : list(summaries)) {
            if (summary == null || !settlement.getStageEndChapter().equals(summary.getChapterNo())) continue;
            Map<String, SettlementDecision> merged = new LinkedHashMap<>();
            List<SettlementDecision> legacyPaid = new ArrayList<>();
            for (var existing : list(summary.getForeshadowClosures())) {
                if (isLegacyPaid(existing)) {
                    legacyPaid.add(existing);
                } else if (isClosure(existing)) {
                    merged.put(decisionMergeKey(existing), existing);
                }
            }
            for (var decision : list(settlement.getDecisions())) {
                if (isClosure(decision)) {
                    merged.put(decisionMergeKey(decision), decision);
                }
            }
            List<SettlementDecision> decisions = new ArrayList<>(merged.values());
            for (var legacy : legacyPaid) {
                if (!merged.containsKey(decisionMergeKey(legacy))) {
                    decisions.add(legacy);
                }
            }
            replaceMirrors(summary, decisions);
        }
    }

    private static void replaceMirrors(ChapterSummaryEntity summary, List<SettlementDecision> decisions) {
        summary.setForeshadowClosures(decisions == null || decisions.isEmpty() ? null : List.copyOf(decisions));
    }

    private static Map<Integer, List<SettlementDecision>> stageClosures(List<ForeshadowSettlementEntity> settlements) {
        Map<Integer, Map<String, SettlementDecision>> mergedByChapter = new HashMap<>();
        for (var settlement : list(settlements)) {
            if (settlement == null || settlement.getStageEndChapter() == null || settlement.getStageEndChapter() <= 0) continue;
            // 同章多份结算按稳定 F ID（旧账按埋设章+归一化原文）逐条合并，后者覆盖同键，绝不整组抹除其他条目。
            var chapterMap = mergedByChapter.computeIfAbsent(
                    settlement.getStageEndChapter(), ignored -> new LinkedHashMap<>());
            for (var decision : list(settlement.getDecisions())) {
                if (isClosure(decision)) {
                    chapterMap.put(decisionMergeKey(decision), decision);
                }
            }
        }
        Map<Integer, List<SettlementDecision>> result = new HashMap<>(mergedByChapter.size());
        mergedByChapter.forEach((chapterNo, decisions) -> result.put(chapterNo, new ArrayList<>(decisions.values())));
        return result;
    }

    private static String decisionMergeKey(SettlementDecision decision) {
        String canonicalId = ForeshadowIds.canonicalId(decision.getForeshadowId());
        if (canonicalId != null) {
            return "id:" + canonicalId;
        }
        return "legacy:" + Objects.toString(decision.getChapterNo(), "") + "|"
                + ForeshadowSpanPolicy.normalize(decision.getContent());
    }

    private static boolean isClosure(SettlementDecision decision) {
        return decision != null && (DECISION_DONE.equals(decision.getDecision())
                || DECISION_VOID.equals(decision.getDecision()) || DECISION_PARKED.equals(decision.getDecision()));
    }

    private static boolean isLegacyPaid(SettlementDecision decision) {
        return decision != null && DECISION_DONE.equals(decision.getDecision())
                && LEGACY_PAID_REASON.equals(decision.getReason());
    }

    private static TreeMap<Integer, List<ChapterSummaryEntity>> chaptersThrough(List<ChapterSummaryEntity> summaries,
                                                                                 int throughChapter) {
        TreeMap<Integer, List<ChapterSummaryEntity>> chapters = new TreeMap<>();
        for (var summary : list(summaries)) {
            if (summary == null || summary.getChapterNo() == null || summary.getChapterNo() <= 0
                    || summary.getChapterNo() > throughChapter) continue;
            chapters.computeIfAbsent(summary.getChapterNo(), ignored -> new ArrayList<>()).add(summary);
        }
        return chapters;
    }

    private static Projection replay(TreeMap<Integer, List<ChapterSummaryEntity>> chapters,
                                     Map<Integer, List<SettlementDecision>> closures) {
        if (chapters.isEmpty()) return new Projection(List.of());
        TreeMap<Integer, List<ChapterSummaryEntity>> timeline = new TreeMap<>(chapters);
        for (int stageEnd : closures.keySet()) {
            if (stageEnd <= chapters.lastKey()) timeline.putIfAbsent(stageEnd, List.of());
        }
        List<MutableLine> lines = new ArrayList<>();
        List<UnverifiedResolution> unverified = new ArrayList<>();
        // 记录阶段旧写入的 DONE 别名，不能在同一章被当作无身份的普通回收再关一次。
        timeline.forEach((no, group) -> {
            List<SettlementDecision> atEnd = closures.getOrDefault(no, List.of());
            Set<MutableLine> resolved = new HashSet<>();
            for (var summary : group) {
                collectResolutions(summary, lines, atEnd, resolved);
                collectUnverifiedResolutions(summary, no, lines, unverified);
            }
            resolved.forEach(line -> line.pay(no));
            for (var summary : group) {
                for (var planting : plantings(summary)) lines.add(new MutableLine(planting));
            }
            for (var decision : atEnd) applyClosure(decision, no, lines);
        });
        return new Projection(lines.stream().map(MutableLine::snapshot).toList(), unverified);
    }

    private static List<Planting> plantings(ChapterSummaryEntity summary) {
        var result = summary.getForeshadowResult();
        if (result != null && !result.appliesTo(summary.getManuscriptHash())) return List.of();
        List<SeedEntry> seeds = list(summary.getForeshadowSeeds()).stream()
                .filter(seed -> seed != null && StringUtils.isNotBlank(seed.getContent())).toList();
        List<String> registrations = summary.getForeshadowingNew();
        List<Planting> planted = new ArrayList<>();
        if (registrations == null && result == null) {
            // 早期归档可能只有 seeds；显式清单中已删除的旧种子则不复活。
            for (var seed : seeds) planted.add(planting(summary, seed.getContent().trim(), seed));
            return planted;
        }
        Set<Integer> seen = new HashSet<>();
        for (String raw : list(registrations)) {
            if (StringUtils.isBlank(raw)) continue;
            String content = raw.trim();
            String norm = ForeshadowSpanPolicy.normalize(content);
            boolean matched = false;
            for (int i = 0; i < seeds.size(); i++) {
                SeedEntry seed = seeds.get(i);
                if (!norm.equals(ForeshadowSpanPolicy.normalize(seed.getContent()))) continue;
                matched = true;
                if (!seen.add(i)) continue;
                Planting planting = planting(summary, content, seed);
                if (planting != null) planted.add(planting);
            }
            if (!matched && result == null) planted.add(planting(summary, content, null));
        }
        return planted;
    }

    private static Planting planting(ChapterSummaryEntity summary, String content, SeedEntry seed) {
        String id = seed == null ? null : ForeshadowIds.canonicalId(seed.getForeshadowId());
        String excerpt = seed == null ? null : seed.getExcerpt();
        String sid = seed == null ? null : ForeshadowIds.normalizeScheduleId(seed.getScheduleId());
        Integer payoff = seed == null ? null : seed.getScheduledPayoffChapter();
        var result = summary.getForeshadowResult();
        if (result != null) {
            // 章级 plantings 是 S 的绑定裁决，不是自由钩子的名单。
            String seedScheduleId = sid;
            Decision binding = id == null || sid == null ? null : unique(result.plantings(), decision ->
                    decision.confirmed() && id.equals(ForeshadowIds.canonicalId(decision.foreshadowId()))
                            && seedScheduleId.equals(ForeshadowIds.normalizeScheduleId(decision.scheduleId())));
            if (binding == null) {
                sid = null;
                payoff = null;
            } else if (StringUtils.isBlank(excerpt)) {
                excerpt = binding.quote();
            }
            if (StringUtils.isBlank(excerpt)) return null;
        }
        return new Planting(summary.getChapterNo(), content, id, excerpt, seed == null ? null : seed.getImportance(),
                seed != null, seed == null ? null : seed.getResolvable(), payoff, sid);
    }

    private static void collectResolutions(ChapterSummaryEntity summary, List<MutableLine> lines,
                                           List<SettlementDecision> atEnd, Set<MutableLine> resolved) {
        var result = summary.getForeshadowResult();
        if (result != null) {
            if (!result.appliesTo(summary.getManuscriptHash())) return;
            for (var decision : result.resolutions()) {
                if (!decision.confirmed()) continue;
                MutableLine hit = unique(lines, line -> matches(line.planting, decision.foreshadowId(),
                        decision.plantChapter(), decision.legacyContent()));
                if (hit != null && hit.open()) resolved.add(hit);
            }
            return;
        }
        List<MutableLine> open = null;
        for (String raw : list(summary.getForeshadowingResolved())) {
            if (StringUtils.isBlank(raw)) continue;
            Reference ref = Reference.parse(raw);
            if (atEnd.stream().anyMatch(d -> DECISION_DONE.equals(d.getDecision()) && !isLegacyPaid(d)
                    && ref.key().equals(Reference.parse(StringUtils.defaultIfBlank(d.getForeshadowId(), d.getContent())).key()))) {
                continue;
            }
            MutableLine hit;
            if (ref.id() != null) {
                hit = unique(lines, line -> ref.id().equals(line.planting.foreshadowId()));
            } else {
                if (open == null) open = lines.stream().filter(MutableLine::open).toList();
                hit = ref.resolve(open, line -> line.planting.legacyReference());
            }
            if (hit != null && hit.open()) resolved.add(hit);
        }
    }

    private static void collectUnverifiedResolutions(ChapterSummaryEntity summary, int chapterNo,
                                                     List<MutableLine> lines,
                                                     List<UnverifiedResolution> unverified) {
        var result = summary.getForeshadowResult();
        if (result == null || !result.appliesTo(summary.getManuscriptHash())) {
            return;
        }
        List<MutableLine> open = null;
        for (Decision decision : result.resolutions()) {
            if (decision == null || decision.status() != cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult.Status.UNVERIFIED) {
                continue;
            }
            MutableLine hit = unique(lines, line -> matches(line.planting, decision.foreshadowId(),
                    decision.plantChapter(), decision.legacyContent()));
            if (hit == null && StringUtils.isNotBlank(decision.claim())) {
                Reference ref = Reference.parse(decision.claim());
                if (ref.id() != null) {
                    hit = unique(lines, line -> ref.id().equals(line.planting.foreshadowId()));
                } else {
                    if (open == null) {
                        open = lines.stream().filter(MutableLine::open).toList();
                    }
                    hit = ref.resolve(open, line -> line.planting.legacyReference());
                }
            }
            if (hit != null && hit.open()) {
                unverified.add(new UnverifiedResolution(chapterNo, lineKey(hit.planting), decision.reason()));
            }
        }
    }

    private static String lineKey(Planting planting) {
        String id = ForeshadowIds.canonicalId(planting.foreshadowId());
        if (id != null) {
            return "id:" + id;
        }
        return "legacy:" + planting.chapterNo() + "|" + ForeshadowSpanPolicy.normalize(planting.content());
    }

    private static void applyClosure(SettlementDecision decision, int chapterNo, List<MutableLine> lines) {
        MutableLine line = unique(lines, candidate -> matches(candidate.planting, decision.getForeshadowId(),
                decision.getChapterNo(), decision.getContent()));
        if (line == null || !line.open()) return;
        switch (decision.getDecision()) {
            case DECISION_VOID -> line.state = State.VOID;
            case DECISION_PARKED -> {
                if (line.state != State.PARKED) line.parkedAt = chapterNo;
                line.state = State.PARKED;
            }
            case DECISION_DONE -> {
                Integer payoff = decision.getActualPayoffChapter();
                if (payoff != null && payoff > line.planting.chapterNo() && payoff <= chapterNo) line.pay(payoff);
            }
            default -> { }
        }
    }

    private static boolean matches(Planting planting, String id, Integer plantChapter, String content) {
        if (StringUtils.isNotBlank(id)) {
            String canonical = ForeshadowIds.canonicalId(id);
            return canonical != null && canonical.equals(planting.foreshadowId());
        }
        return plantChapter != null && plantChapter == planting.chapterNo() && planting.content().equals(content);
    }

    private static void restoreLegacyPaid(Map<Integer, List<ChapterSummaryEntity>> chapters,
                                          List<ForeshadowScheduleEntity> schedules, Projection authoritative,
                                          Map<Integer, List<SettlementDecision>> closures) {
        Map<String, List<ScheduleItem>> byId = new LinkedHashMap<>();
        Set<String> ambiguous = new HashSet<>();
        for (var schedule : schedules) {
            Set<String> inVersion = new HashSet<>();
            for (var item : ForeshadowScheduleEntity.itemsOf(schedule)) {
                if (item == null) continue;
                String id = ForeshadowIds.canonicalId(item.getForeshadowId());
                if (id == null) continue;
                if (!inVersion.add(id)) ambiguous.add(id);
                byId.computeIfAbsent(id, ignored -> new ArrayList<>()).add(item);
            }
        }
        byId.forEach((id, copies) -> {
            ScheduleItem item = copies.get(copies.size() - 1);
            Integer plant = item.getActualPlantChapter();
            Integer payoff = item.getActualPayoffChapter();
            if (ambiguous.contains(id) || !ForeshadowScheduleEntity.STATUS_PAID.equals(item.getStatus())
                    || plant == null || payoff == null || payoff <= plant) return;
            String sid = ForeshadowIds.normalizeScheduleId(item.getScheduleId());
            if (copies.stream().map(ScheduleItem::getScheduleId).map(ForeshadowIds::normalizeScheduleId)
                    .filter(Objects::nonNull).distinct().limit(2).count() > 1
                    || copies.stream().filter(copy -> ForeshadowScheduleEntity.STATUS_PAID.equals(copy.getStatus()))
                    .anyMatch(copy -> !plant.equals(copy.getActualPlantChapter()) || !payoff.equals(copy.getActualPayoffChapter()))) return;
            List<ChapterSummaryEntity> payoffChapters = chapters.getOrDefault(payoff, List.of());
            if (payoffChapters.size() != 1 || payoffChapters.get(0).getForeshadowResult() != null) return;
            Line line = authoritative.find(id, plant, null);
            if (line == null || !line.open() || line.planting().chapterNo() != plant
                    || (line.parked() && line.parkedAtChapter() > payoff)) return;
            String plantedSid = line.planting().scheduleId();
            if (sid != null && plantedSid != null && !sid.equals(plantedSid)) return;
            closures.computeIfAbsent(payoff, ignored -> new ArrayList<>()).add(SettlementDecision.builder()
                    .foreshadowId(id).chapterNo(plant).content(line.planting().content()).decision(DECISION_DONE)
                    .actualPayoffChapter(payoff).reason(LEGACY_PAID_REASON).build());
        });
    }

    private static final class MutableLine {
        private final Planting planting;
        private State state = State.OPEN;
        private Integer payoff;
        private Integer parkedAt;

        private MutableLine(Planting planting) {
            this.planting = planting;
        }

        private boolean open() {
            return state == State.OPEN || state == State.PARKED;
        }

        private void pay(int chapter) {
            state = State.DONE;
            payoff = chapter;
        }

        private Line snapshot() {
            return new Line(planting, state, payoff, parkedAt);
        }
    }

    private static <T> T unique(Iterable<T> entries, Predicate<T> matches) {
        T hit = null;
        for (T entry : entries) {
            if (!matches.test(entry)) continue;
            if (hit != null) return null;
            hit = entry;
        }
        return hit;
    }

    private static <T> List<T> list(List<T> values) {
        return values == null ? List.of() : values;
    }
}
