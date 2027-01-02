package cn.novel.yonren.domain.novel.service.armory.character;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.character.*;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiPredicate;

/** 设计字段整体入选，不截断条件句；设计卡不进入事实账本。 */
@Service
public class CharacterContextAssembler {
    private static final Map<String, String> COMPACT_WRITER_LABELS = Map.of(
            "want", "诉求",
            "expressionBoundary", "外在表达与行动边界",
            "fearAndDefense", "忌惮与软肋",
            "boundaries", "底线",
            "independentConcerns", "眼下牵挂");

    public record Assembly(String text, List<String> visibleFieldIds, List<String> diagnostics, String miniArcText) {
        public Assembly(String text, List<String> visibleFieldIds, List<String> diagnostics) {
            this(text, visibleFieldIds, diagnostics, text);
        }
    }

    public Assembly assemble(StoryContextEntity story, Collection<String> characters, int chapterNo) {
        return assemble(story, characters, chapterNo, null);
    }

    public Assembly assemble(StoryContextEntity story, Collection<String> characters,
                             int chapterNo, List<ChapterSummaryEntity> summaries) {
        if (!CharacterDepthSettings.applies(story)) return new Assembly("", List.of(), List.of());
        var profiles = story.getCharacterDecisionProfiles();
        if (profiles == null || profiles.profiles().isEmpty()) return new Assembly("", List.of(), List.of("NO_PROFILES"));
        CharacterDecisionProfileService.validatePersisted(profiles);
        if (profiles.effectiveFromChapter() > chapterNo) return new Assembly("", List.of(), List.of("NOT_YET_EFFECTIVE"));
        String guidance = "\n使用卡字段时，scenes.causality.actors.profileRef 引用 characterId/revision/contentHash/fields；步骤的 action/because 写选择和理由，steps.choice 可补 valueConflict/foregoneOption/cost/expectedRelationshipImpact。不伪造历史 factId。\n";
        int limit = CharacterDepthSettings.contextLimit(story) - guidance.length();
        return assemble(story, characters, chapterNo, summaries, guidance, limit, false, false, null);
    }

    /**
     * 正文写手视图：保留已筛选的设计字段，去掉 characterId、版本、hash 和规划 schema 指引。
     * 决策卡帮助人物选择，不是人物已经知道或已经发生的事实。
     */
    public Assembly assembleForWriter(StoryContextEntity story, Collection<String> characters, int chapterNo) {
        return assembleForWriter(story, characters, chapterNo, null);
    }

    public Assembly assembleForWriter(StoryContextEntity story, Collection<String> characters,
                                      int chapterNo, List<ChapterSummaryEntity> summaries) {
        return assembleWriter(story, characters, chapterNo, summaries, false, null);
    }

    /** 轻装正文视图：只保留诉求、忌惮、底线与牵挂，跳过容易把人物写成冷静分析员的学术化决策字段。 */
    public Assembly assembleCompactForWriter(StoryContextEntity story, Collection<String> characters, int chapterNo) {
        return assembleCompactForWriter(story, characters, chapterNo, null);
    }

    public Assembly assembleCompactForWriter(StoryContextEntity story, Collection<String> characters,
                                             int chapterNo, List<ChapterSummaryEntity> summaries) {
        return assembleCompactForWriter(story, characters, chapterNo, summaries, null);
    }

    /** 小幕可按每张自动卡的生效章补充判断。其他入口继续沿用原有的漂移检查。 */
    public Assembly assembleCompactForWriter(StoryContextEntity story, Collection<String> characters,
                                             int chapterNo, List<ChapterSummaryEntity> summaries,
                                             BiPredicate<CharacterDecisionProfile, Integer> staleExpression) {
        return assembleWriter(story, characters, chapterNo, summaries, true, staleExpression);
    }

    private Assembly assembleWriter(StoryContextEntity story, Collection<String> characters,
                                    int chapterNo, List<ChapterSummaryEntity> summaries, boolean compact,
                                    BiPredicate<CharacterDecisionProfile, Integer> staleExpression) {
        if (!CharacterDepthSettings.applies(story)) return new Assembly("", List.of(), List.of());
        var profiles = story.getCharacterDecisionProfiles();
        if (profiles == null || profiles.profiles().isEmpty()) return new Assembly("", List.of(), List.of("NO_PROFILES"));
        CharacterDecisionProfileService.validatePersisted(profiles);
        if (profiles.effectiveFromChapter() > chapterNo) return new Assembly("", List.of(), List.of("NOT_YET_EFFECTIVE"));
        int rawLimit = CharacterDepthSettings.contextLimit(story);
        int limit = compact ? Math.min(rawLimit, CharacterDepthSettings.DIRECT_WRITER_CONTEXT_CHARS) : rawLimit;
        return assemble(story, characters, chapterNo, summaries, "", limit, true, compact, staleExpression);
    }

    private Assembly assemble(StoryContextEntity story, Collection<String> characters,
                              int chapterNo, List<ChapterSummaryEntity> summaries,
                              String guidance, int limit, boolean writerView, boolean compact,
                              BiPredicate<CharacterDecisionProfile, Integer> staleExpression) {
        var profiles = story.getCharacterDecisionProfiles();
        boolean hasSummaries = summaries != null && !summaries.isEmpty();
        List<List<CharacterDecisionProfile>> profileGroups = writerView
                ? groupProfilesForWriter(profiles.profiles(), characters)
                : selectProfilesForPlanning(profiles.profiles(), characters);

        int minCardEffective = Integer.MAX_VALUE;
        int maxCardEffective = Integer.MIN_VALUE;
        for (var group : profileGroups) {
            for (var source : group) {
                int cardEffective = CharacterDecisionProfileService.effectiveChapterOf(source, profiles);
                if (cardEffective < minCardEffective) minCardEffective = cardEffective;
                if (cardEffective > maxCardEffective) maxCardEffective = cardEffective;
            }
        }
        if (minCardEffective == Integer.MAX_VALUE) {
            minCardEffective = profiles.effectiveFromChapter();
            maxCardEffective = profiles.effectiveFromChapter();
        }

        StringBuilder content = new StringBuilder(compact
                ? "\n\n【出场人物底色】仅拿捏当前阶段脾气、外在表达与行动边界及当下牵挂，不覆盖即时反应。"
                : "\n\n【人物决策卡·设计依据而非已发生事实】");
        if (!writerView) {
            content.append("档案版本：").append(profiles.revision()).append(" · hash：").append(profiles.hash());
        }
        if (!compact) {
            content.append("\n人物的欲望、价值、底线和决策习惯参与选择，不覆盖已有认知和能力；不要求全员成长、互动或付出代价。");
        }
        boolean dated = hasSummaries && minCardEffective < chapterNo;
        if (dated) {
            if (minCardEffective == maxCardEffective) {
                content.append("\n底色建档于第 ").append(minCardEffective)
                        .append(" 章；若人物年龄、境界或身份已随实写推进，外在表达与行动边界以当前时序与故事状态为准。");
            } else {
                content.append("\n相关人物底色最早建档于第 ").append(minCardEffective)
                        .append(" 章；若人物年龄、境界或身份已随实写推进，外在表达与行动边界以当前时序与故事状态为准。");
            }
        }
        int bodyStart = content.length();
        content.append('\n');
        List<String> visible = new ArrayList<>(), diagnostics = new ArrayList<>();
        Map<Integer, Boolean> staleSafetyValveCache = new HashMap<>();
        for (var group : profileGroups) {
            var profile = group.get(0);
            String displayName = writerView
                    ? CharacterProfilePlanningService.stripProtagonistPrefix(profile.displayName())
                    : profile.displayName();
            String heading = writerView ? "\n" + displayName + "\n"
                    : "\n" + profile.displayName() + " [" + profile.characterId() + "]\n";
            if (content.length() + heading.length() > limit) { diagnostics.add("PROFILE_OMITTED:" + profile.characterId()); continue; }
            content.append(heading);
            var chosenFields = new HashSet<String>();
            for (var source : group) {
                int cardEffective = CharacterDecisionProfileService.effectiveChapterOf(source, profiles);
                boolean suppressStaleExpression = cardEffective < chapterNo
                        && CharacterDecisionProfileService.isAutoRefreshable(source)
                        && ((staleExpression != null && staleExpression.test(source, cardEffective))
                            || (hasSummaries && staleSafetyValveCache.computeIfAbsent(cardEffective,
                                ch -> CharacterStageProfileService.detectDrift(summaries, ch).triggersStaleSafetyValve())));
                for (var field : CharacterDecisionProfileService.fieldEntries(source)) {
                    if ((compact && !COMPACT_WRITER_LABELS.containsKey(field.key())) || chosenFields.contains(field.key())) {
                        continue;
                    }
                    if (suppressStaleExpression && "expressionBoundary".equals(field.key())) {
                        chosenFields.add(field.key());
                        diagnostics.add("STALE_EXPRESSION_BOUNDARY_SUPPRESSED:" + source.characterId());
                        continue;
                    }
                    chosenFields.add(field.key());
                    String fieldId = source.characterId() + ":" + field.key();
                    String label = compact ? COMPACT_WRITER_LABELS.get(field.key()) : field.label();
                    String rendered = writerView ? label + "：" + field.value() + "\n"
                            : label + " [" + field.key() + "]：" + field.value() + "\n";
                    if (content.length() + rendered.length() > limit) {
                        diagnostics.add("FIELD_OMITTED:" + fieldId);
                        continue;
                    }
                    content.append(rendered);
                    visible.add(fieldId);
                }
            }
        }
        if (visible.isEmpty()) return new Assembly("", List.of(), diagnostics.isEmpty() ? List.of("NO_VISIBLE_FIELDS") : List.copyOf(diagnostics));
        content.append(guidance);
        String text = content.toString();
        if (!compact) return new Assembly(text, List.copyOf(visible), List.copyOf(diagnostics));
        // 保留原说明的预算成本。小幕只替换说明，同一份已筛选字段原样交付。
        String date = dated ? (minCardEffective == maxCardEffective ? "" : "最早")
                + "建档于第 " + minCardEffective + " 章，牵挂指建档时。" : "";
        String display = "【出场人物底色】" + date + "表达与行动以现状为准，不覆盖即时反应。" + text.substring(bodyStart);
        return new Assembly(text, List.copyOf(visible), List.copyOf(diagnostics), display);
    }

    private static List<List<CharacterDecisionProfile>> selectProfilesForPlanning(List<CharacterDecisionProfile> profiles,
                                                                                  Collection<String> characters) {
        List<List<CharacterDecisionProfile>> selected = new ArrayList<>();
        for (var profile : profiles) {
            if (characters != null && !characters.isEmpty() && characters.stream().noneMatch(name ->
                    Objects.equals(name, profile.displayName()) || Objects.equals(name, profile.characterId()))) {
                continue;
            }
            selected.add(List.of(profile));
        }
        return selected;
    }

    private static List<List<CharacterDecisionProfile>> groupProfilesForWriter(List<CharacterDecisionProfile> profiles,
                                                                                Collection<String> characters) {
        Map<String, List<CharacterDecisionProfile>> groups = new LinkedHashMap<>();
        for (var profile : profiles) {
            String name = CharacterProfilePlanningService.stripProtagonistPrefix(profile.displayName());
            groups.computeIfAbsent(name, key -> new ArrayList<>()).add(profile);
        }
        List<List<CharacterDecisionProfile>> selected = new ArrayList<>();
        for (var entry : groups.entrySet()) {
            String name = entry.getKey();
            var group = entry.getValue();
            if (characters != null && !characters.isEmpty() && characters.stream().noneMatch(character ->
                    Objects.equals(CharacterProfilePlanningService.stripProtagonistPrefix(character), name)
                            || group.stream().anyMatch(profile -> Objects.equals(character, profile.characterId())))) {
                continue;
            }
            group.sort(Comparator.comparing((CharacterDecisionProfile profile) -> !Boolean.TRUE.equals(profile.locked()))
                    .thenComparing(profile -> profile.adoption() != CharacterDecisionProfile.Adoption.AUTHOR_CONFIRMED)
                    .thenComparing(profile -> !Objects.equals(profile.displayName(), name)));
            selected.add(group);
        }
        return selected;
    }
}
