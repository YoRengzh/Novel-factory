package cn.novel.yonren.domain.novel.service.armory.character;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.*;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.character.*;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.plan.ContinuityRhythmPolicy;
import cn.novel.yonren.domain.novel.service.armory.plan.StoryPacing;
import jakarta.annotation.Resource;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 阶段新增明确人物时有界补卡，并在客观阶段跃迁时自动刷新模型卡；已有作者卡和锁字段严格保留。 */
@Service
public class CharacterStageProfileService {
    static final int REFRESH_ELAPSED_DAYS_THRESHOLD = 180;
    static final int REFRESH_YEAR_DELTA_THRESHOLD = 1;
    static final int REFRESH_AGE_DELTA_THRESHOLD = 1;
    static final int SAFETY_VALVE_ELAPSED_DAYS_THRESHOLD = 365;
    static final int SAFETY_VALVE_YEAR_DELTA_THRESHOLD = 2;
    static final int SAFETY_VALVE_AGE_DELTA_THRESHOLD = 2;
    static final int RECENT_SUMMARY_WINDOW = 3;

    @Resource private CharacterDecisionDesignService designer;
    @Resource private IStoryRepository repository;

    /** 同章防重复刷新标记（revision -> 已执行过刷新的章号），避免规划与写手同章重复调模型。 */
    private final Map<String, Integer> refreshedRevisionChapter = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
                    return size() > 256;
                }
            });

    /** 跨章客观代差快照：全题材通用，供阶段自动刷新与装配安全阀共享同一口径。 */
    record StageDrift(int latestChapterNo,
                      Integer elapsedDaysDelta,
                      Integer yearDelta,
                      Integer ageDelta,
                      boolean realmChanged) {
        static final StageDrift NONE = new StageDrift(0, null, null, null, false);

        boolean triggersAutoRefresh(StageBlueprintEntity stage, int effectiveFromChapter) {
            if (latestChapterNo <= 0) return false;
            boolean stageTransition = stage != null
                    && stage.getStartChapter() != null
                    && stage.getStartChapter() > effectiveFromChapter
                    && latestChapterNo >= effectiveFromChapter;
            boolean largeTimeAdvance = (elapsedDaysDelta != null && elapsedDaysDelta >= REFRESH_ELAPSED_DAYS_THRESHOLD)
                    || (yearDelta != null && yearDelta >= REFRESH_YEAR_DELTA_THRESHOLD)
                    || (ageDelta != null && ageDelta >= REFRESH_AGE_DELTA_THRESHOLD);
            return stageTransition || largeTimeAdvance || realmChanged;
        }

        boolean triggersStaleSafetyValve() {
            return (ageDelta != null && ageDelta >= SAFETY_VALVE_AGE_DELTA_THRESHOLD)
                    || (yearDelta != null && yearDelta >= SAFETY_VALVE_YEAR_DELTA_THRESHOLD)
                    || (elapsedDaysDelta != null && elapsedDaysDelta >= SAFETY_VALVE_ELAPSED_DAYS_THRESHOLD)
                    || realmChanged;
        }
    }

    public void ensure(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext context, StageBlueprintEntity stage, int start) throws Exception {
        var story = command.getStoryContextEntity();
        if (!CharacterDepthSettings.applies(story) || story.getCharacterDepthSettings() == null || stage == null) return;
        var current = story.getCharacterDecisionProfiles();
        boolean changed = false;
        boolean refreshedInThisCall = false;

        // 1. 逐卡按单卡生效基线判定过期，仅刷新与当前阶段/近期情节相关的活跃未锁定模型卡（单次有界，不循环补刷）
        List<ChapterSummaryEntity> summaries = context == null || context.getChapterSummaries() == null
                ? List.of() : context.getChapterSummaries();
        if (current != null && !current.profiles().isEmpty() && !summaries.isEmpty()
                && !alreadyRefreshedInChapter(current, start)) {
            List<CharacterDecisionProfile> staleProfiles = selectStaleRefreshableProfiles(current, stage, summaries, start);
            if (!staleProfiles.isEmpty()) {
                List<CharacterDecisionProfile> refreshTargets = selectRefreshTargets(
                        story, staleProfiles, stage, summaries,
                        story.getCharacterDepthSettings().maxNewProfilesPerPass());
                if (!refreshTargets.isEmpty()) {
                    StoryVO.Module module = command.getStoryVO() == null ? null : command.getStoryVO().getModule();
                    var refreshed = designer.refresh(module, story, summaries, stage, refreshTargets, start);
                    if (context != null) CharacterDecisionDesignService.ensureRunning(context);
                    if (refreshed != null && !refreshed.profiles().isEmpty()) {
                        var updated = CharacterDecisionProfileService.refreshAuto(current, refreshed.profiles(), start);
                        if (updated != current) {
                            current = updated;
                            changed = true;
                            refreshedInThisCall = true;
                            markRefreshedInChapter(current, start);
                        }
                    }
                }
            }
        }

        // 2. 为 castFocus 新出场明确人物补卡（只填空不覆盖，且绝不重置已有旧卡基线）
        var known = current == null ? List.<String>of()
                : current.profiles().stream().map(CharacterDecisionProfile::displayName).toList();
        List<String> targets = stage.getCastFocus() == null ? List.of() : stage.getCastFocus().stream()
                .filter(Objects::nonNull).map(String::strip)
                .filter(name -> name.matches("[\\p{L}][\\p{L}\\p{M} .·’'-]{0,79}"))
                .filter(name -> !List.of("主角", "主人公", "配角", "众人", "反派").contains(name) && !known.contains(name))
                .distinct().limit(story.getCharacterDepthSettings().maxNewProfilesPerPass()).toList();
        if (!targets.isEmpty()) {
            var designed = designer.design(command, context, targets);
            if (context != null) CharacterDecisionDesignService.ensureRunning(context);
            if (designed != null && !designed.profiles().isEmpty()) {
                var adopted = CharacterDecisionProfileService.adoptAuto(current, designed.profiles(), start);
                if (adopted != current) {
                    current = adopted;
                    changed = true;
                    if (refreshedInThisCall) {
                        markRefreshedInChapter(current, start);
                    }
                }
            }
        }

        if (changed) {
            story.setCharacterDecisionProfiles(current);
            if (context != null && context.getStoryDir() != null) {
                repository.writeActiveCharacterExecution(context.getStoryDir(), CharacterExecutionContext.from(story));
            }
        }
    }

    private boolean alreadyRefreshedInChapter(CharacterDecisionProfileSet current, int start) {
        if (current == null || current.revision() == null) return false;
        Integer markedChapter = refreshedRevisionChapter.get(current.revision());
        return markedChapter != null && markedChapter == start;
    }

    private void markRefreshedInChapter(CharacterDecisionProfileSet current, int start) {
        if (current != null && current.revision() != null) {
            refreshedRevisionChapter.put(current.revision(), start);
        }
    }

    /** 逐卡按各自 effectiveFromChapter 判定是否需要刷新；跳过受保护卡与本章已生效卡，更旧基线优先。 */
    static List<CharacterDecisionProfile> selectStaleRefreshableProfiles(CharacterDecisionProfileSet current,
                                                                         StageBlueprintEntity stage,
                                                                         List<ChapterSummaryEntity> summaries,
                                                                         int startChapter) {
        if (current == null || current.profiles().isEmpty() || summaries == null || summaries.isEmpty()) {
            return List.of();
        }
        Map<Integer, StageDrift> driftByEffective = new HashMap<>();
        List<CharacterDecisionProfile> stale = new ArrayList<>();
        for (CharacterDecisionProfile profile : current.profiles()) {
            if (!CharacterDecisionProfileService.isAutoRefreshable(profile)) continue;
            int cardEffective = CharacterDecisionProfileService.effectiveChapterOf(profile, current);
            if (cardEffective >= startChapter) continue;
            StageDrift drift = driftByEffective.computeIfAbsent(cardEffective,
                    ch -> detectDrift(summaries, ch));
            if (drift.triggersAutoRefresh(stage, cardEffective)) {
                stale.add(profile);
            }
        }
        stale.sort(Comparator.comparingInt(p -> CharacterDecisionProfileService.effectiveChapterOf(p, current)));
        return List.copyOf(stale);
    }

    /** 对比 effectiveFromChapter 时的历史基线与最新摘要，产出客观代差。 */
    static StageDrift detectDrift(List<ChapterSummaryEntity> summaries, int effectiveFromChapter) {
        if (summaries == null || summaries.isEmpty()) return StageDrift.NONE;
        List<ChapterSummaryEntity> ordered = summaries.stream()
                .filter(s -> s != null && s.getChapterNo() != null)
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();
        if (ordered.isEmpty()) return StageDrift.NONE;

        int latestChapterNo = ordered.get(ordered.size() - 1).getChapterNo();
        // E <= 1 为开篇首建，取第 1 章实写为初始基线；E > 1 为第 E 章开始前基于 < E 摘要完成的刷新，基线取 < E（避免把第 E 章新发生的跃迁算进旧基线）
        List<ChapterSummaryEntity> baseline = ordered.stream()
                .filter(s -> effectiveFromChapter <= 1
                        ? s.getChapterNo() <= 1
                        : s.getChapterNo() < effectiveFromChapter)
                .toList();

        Integer elapsedDaysDelta = computeElapsedDaysDelta(ordered, baseline, effectiveFromChapter);
        Integer yearDelta = computeYearDelta(ordered, baseline, effectiveFromChapter);
        Integer ageDelta = computeAgeDelta(ordered, baseline, effectiveFromChapter);
        boolean realmChanged = detectRealmChange(ordered, baseline);
        return new StageDrift(latestChapterNo, elapsedDaysDelta, yearDelta, ageDelta, realmChanged);
    }

    private static Integer computeElapsedDaysDelta(List<ChapterSummaryEntity> ordered,
                                                   List<ChapterSummaryEntity> baseline,
                                                   int effectiveFromChapter) {
        StoryClock latestClock = ContinuityRhythmPolicy.latestClock(ordered, null);
        if (latestClock == null || latestClock.getElapsedDays() == null) return null;
        StoryClock baseClock = ContinuityRhythmPolicy.latestClock(baseline, null);
        Integer baseDays = baseClock != null && baseClock.getElapsedDays() != null
                ? baseClock.getElapsedDays()
                : (effectiveFromChapter <= 1 ? 0 : null);
        return baseDays == null ? null : latestClock.getElapsedDays() - baseDays;
    }

    private static Integer computeYearDelta(List<ChapterSummaryEntity> ordered,
                                            List<ChapterSummaryEntity> baseline,
                                            int effectiveFromChapter) {
        Integer latestYear = StoryPacing.latestAnchorYear(ordered);
        if (latestYear == null) return null;
        Integer baseYear = StoryPacing.latestAnchorYear(baseline);
        if (baseYear == null && effectiveFromChapter <= 1) {
            baseYear = earliestAnchorYear(ordered);
        }
        return baseYear == null ? null : latestYear - baseYear;
    }

    private static Integer computeAgeDelta(List<ChapterSummaryEntity> ordered,
                                           List<ChapterSummaryEntity> baseline,
                                           int effectiveFromChapter) {
        Integer latestAge = StoryPacing.latestAnchorAge(ordered);
        if (latestAge == null) return null;
        Integer baseAge = StoryPacing.latestAnchorAge(baseline);
        if (baseAge == null && effectiveFromChapter <= 1) {
            baseAge = earliestAnchorAge(ordered);
        }
        return baseAge == null ? null : latestAge - baseAge;
    }

    private static boolean detectRealmChange(List<ChapterSummaryEntity> ordered,
                                             List<ChapterSummaryEntity> baseline) {
        String latestRealm = latestConfirmedRealm(ordered);
        if (latestRealm == null) return false;
        String baseRealm = latestConfirmedRealm(baseline);
        return baseRealm == null || !baseRealm.equals(latestRealm);
    }

    private static Integer earliestAnchorYear(List<ChapterSummaryEntity> ordered) {
        for (ChapterSummaryEntity s : ordered) {
            if (s == null || StringUtils.isBlank(s.establishedTimePoint())) continue;
            Integer year = StoryPacing.parseYear(s.establishedTimePoint());
            if (year != null) return year;
        }
        return null;
    }

    private static Integer earliestAnchorAge(List<ChapterSummaryEntity> ordered) {
        for (ChapterSummaryEntity s : ordered) {
            if (s == null || s.getConsistencyFacts() == null) continue;
            for (ChapterSummaryEntity.ConsistencyFact f : s.getConsistencyFacts()) {
                if (f == null || f.getType() == null || !"NUMBER".equalsIgnoreCase(f.getType().trim())) continue;
                if (!StoryPacing.isAgeSubject(f.getSubject())) continue;
                Integer age = StoryPacing.parseAge(f.getValue());
                if (age != null) return age;
            }
        }
        return null;
    }

    private static String latestConfirmedRealm(List<ChapterSummaryEntity> ordered) {
        for (int i = ordered.size() - 1; i >= 0; i--) {
            String raw = ordered.get(i).getCultivationRealm();
            if ("无".equals(StringUtils.trim(raw))) return null;
            String realm = ChapterMemoryService.confirmedRealm(raw);
            if (realm != null) return realm;
        }
        return null;
    }

    /**
     * 筛选待刷新的活跃核心人物：仅从可自动刷新候选中挑选与当前阶段或近期情节相关的角色
     * （优先级：1. 主角 / 本阶段 castFocus；2. 近 3 章摘要与状态快照实际出场人物），
     * 绝不拉入长期未出场的冷门路人凑满批次上限。
     */
    static List<CharacterDecisionProfile> selectRefreshTargets(StoryContextEntity story,
                                                               List<CharacterDecisionProfile> profiles,
                                                               StageBlueprintEntity stage,
                                                               List<ChapterSummaryEntity> summaries,
                                                               int maxProfiles) {
        List<CharacterDecisionProfile> refreshable = profiles.stream()
                .filter(CharacterDecisionProfileService::isAutoRefreshable)
                .toList();
        if (refreshable.isEmpty()) return List.of();
        int limit = Math.max(1, maxProfiles);

        String protagonist = resolveProtagonistName(story);
        Set<String> stageCast = new LinkedHashSet<>();
        if (stage != null && stage.getCastFocus() != null) {
            for (String raw : stage.getCastFocus()) {
                if (StringUtils.isNotBlank(raw)) {
                    stageCast.add(CharacterProfilePlanningService.stripProtagonistPrefix(raw));
                }
            }
        }
        List<ChapterSummaryEntity> recent = recentSummaries(summaries, RECENT_SUMMARY_WINDOW);
        Set<String> recentCast = recentActiveCast(recent);

        List<CharacterDecisionProfile> active = new ArrayList<>();
        for (CharacterDecisionProfile profile : refreshable) {
            int priority = refreshPriority(profile, protagonist, stageCast, recentCast, recent);
            if (priority >= 0) {
                active.add(profile);
            }
        }
        if (active.isEmpty()) return List.of();

        active.sort(Comparator.comparingInt(profile ->
                refreshPriority(profile, protagonist, stageCast, recentCast, recent)));
        return active.size() <= limit ? List.copyOf(active) : List.copyOf(active.subList(0, limit));
    }

    private static int refreshPriority(CharacterDecisionProfile profile,
                                       String protagonist,
                                       Set<String> stageCast,
                                       Set<String> recentCast,
                                       List<ChapterSummaryEntity> recentSummaries) {
        String normalized = CharacterProfilePlanningService.stripProtagonistPrefix(profile.displayName());
        if (protagonist != null && protagonist.equals(normalized)) return 0;
        if (stageCast.contains(normalized)) return 1;
        if (recentCast.contains(normalized) || mentionedInRecentSummaries(recentSummaries, normalized)) return 2;
        return -1;
    }

    private static List<ChapterSummaryEntity> recentSummaries(List<ChapterSummaryEntity> summaries, int window) {
        if (summaries == null || summaries.isEmpty()) return List.of();
        List<ChapterSummaryEntity> ordered = summaries.stream()
                .filter(s -> s != null && s.getChapterNo() != null)
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();
        if (ordered.isEmpty()) return List.of();
        int latestChapterNo = ordered.get(ordered.size() - 1).getChapterNo();
        int minChapterNo = latestChapterNo - Math.max(1, window) + 1;
        return ordered.stream()
                .filter(s -> s.getChapterNo() >= minChapterNo)
                .toList();
    }

    private static Set<String> recentActiveCast(List<ChapterSummaryEntity> recent) {
        Set<String> cast = new LinkedHashSet<>();
        if (recent == null || recent.isEmpty()) return cast;
        for (int i = recent.size() - 1; i >= 0; i--) {
            ChapterSummaryEntity summary = recent.get(i);
            var snapshot = summary.getStateSnapshot();
            if (snapshot != null && snapshot.getCharacterSnapshots() != null) {
                for (var entry : snapshot.getCharacterSnapshots()) {
                    if (entry != null && StringUtils.isNotBlank(entry.getName())) {
                        cast.add(CharacterProfilePlanningService.stripProtagonistPrefix(entry.getName()));
                    }
                }
            }
            if (summary.getCharacterStates() != null) {
                for (var state : summary.getCharacterStates()) {
                    if (state != null && StringUtils.isNotBlank(state.getName())) {
                        cast.add(CharacterProfilePlanningService.stripProtagonistPrefix(state.getName()));
                    }
                }
            }
            if (summary.getCharacterBeats() != null) {
                for (var beat : summary.getCharacterBeats()) {
                    if (beat != null && StringUtils.isNotBlank(beat.getName())) {
                        cast.add(CharacterProfilePlanningService.stripProtagonistPrefix(beat.getName()));
                    }
                }
            }
        }
        return cast;
    }

    private static boolean mentionedInRecentSummaries(List<ChapterSummaryEntity> recent, String normalizedName) {
        if (recent == null || recent.isEmpty() || StringUtils.isBlank(normalizedName) || normalizedName.length() < 2) {
            return false;
        }
        for (ChapterSummaryEntity summary : recent) {
            if (summary != null && StringUtils.isNotBlank(summary.getSummary())
                    && summary.getSummary().contains(normalizedName)) {
                return true;
            }
        }
        return false;
    }

    private static String resolveProtagonistName(StoryContextEntity story) {
        if (story == null) return null;
        try {
            List<String> core = CharacterProfilePlanningService.coreNames(
                    story.getProtagonist(), null, story.getOutline(), 1);
            if (!core.isEmpty()) {
                return CharacterProfilePlanningService.stripProtagonistPrefix(core.get(0));
            }
        } catch (IllegalArgumentException ignored) {
            // 兼容旧设定中主角名声明不规范的情况，回退保守提取
        }
        if (StringUtils.isNotBlank(story.getProtagonist())) {
            String first = story.getProtagonist().split("[，,。；;、\\s（(：:]", 2)[0].strip();
            if (!first.isEmpty()) {
                return CharacterProfilePlanningService.stripProtagonistPrefix(first);
            }
        }
        return null;
    }
}
