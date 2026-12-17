package cn.novel.yonren.domain.novel.service.armory.character;

import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.character.*;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 设计字段整体入选，不截断条件句；设计卡不进入事实账本。 */
@Service
public class CharacterContextAssembler {
    private static final Map<String, String> COMPACT_WRITER_LABELS = Map.of(
            "want", "诉求",
            "expressionBoundary", "外在表达与行动边界",
            "fearAndDefense", "忌惮与软肋",
            "boundaries", "底线",
            "independentConcerns", "眼下牵挂");

    public record Assembly(String text, List<String> visibleFieldIds, List<String> diagnostics) { }

    public Assembly assemble(StoryContextEntity story, Collection<String> characters, int chapterNo) {
        if (!CharacterDepthSettings.applies(story)) return new Assembly("", List.of(), List.of());
        var profiles = story.getCharacterDecisionProfiles();
        if (profiles == null || profiles.profiles().isEmpty()) return new Assembly("", List.of(), List.of("NO_PROFILES"));
        CharacterDecisionProfileService.validatePersisted(profiles);
        if (profiles.effectiveFromChapter() > chapterNo) return new Assembly("", List.of(), List.of("NOT_YET_EFFECTIVE"));
        String guidance = "\n使用卡字段时，scenes.causality.actors.profileRef 引用 characterId/revision/contentHash/fields；步骤的 action/because 写选择和理由，steps.choice 可补 valueConflict/foregoneOption/cost/expectedRelationshipImpact。不伪造历史 factId。\n";
        int limit = CharacterDepthSettings.contextLimit(story) - guidance.length();
        return assemble(story, characters, guidance, limit, false, false);
    }

    /**
     * 正文写手视图：保留已筛选的设计字段，去掉 characterId、版本、hash 和规划 schema 指引。
     * 决策卡帮助人物选择，不是人物已经知道或已经发生的事实。
     */
    public Assembly assembleForWriter(StoryContextEntity story, Collection<String> characters, int chapterNo) {
        return assembleWriter(story, characters, chapterNo, false);
    }

    /** 轻装正文视图：只保留诉求、忌惮、底线与牵挂，跳过容易把人物写成冷静分析员的学术化决策字段。 */
    public Assembly assembleCompactForWriter(StoryContextEntity story, Collection<String> characters, int chapterNo) {
        return assembleWriter(story, characters, chapterNo, true);
    }

    private Assembly assembleWriter(StoryContextEntity story, Collection<String> characters, int chapterNo, boolean compact) {
        if (!CharacterDepthSettings.applies(story)) return new Assembly("", List.of(), List.of());
        var profiles = story.getCharacterDecisionProfiles();
        if (profiles == null || profiles.profiles().isEmpty()) return new Assembly("", List.of(), List.of("NO_PROFILES"));
        CharacterDecisionProfileService.validatePersisted(profiles);
        if (profiles.effectiveFromChapter() > chapterNo) return new Assembly("", List.of(), List.of("NOT_YET_EFFECTIVE"));
        int rawLimit = CharacterDepthSettings.contextLimit(story);
        int limit = compact ? Math.min(rawLimit, CharacterDepthSettings.DIRECT_WRITER_CONTEXT_CHARS) : rawLimit;
        return assemble(story, characters, "", limit, true, compact);
    }

    private Assembly assemble(StoryContextEntity story, Collection<String> characters,
                              String guidance, int limit, boolean writerView, boolean compact) {
        var profiles = story.getCharacterDecisionProfiles();
        StringBuilder content = new StringBuilder(compact
                ? "\n\n【出场人物底色】仅拿捏当前阶段脾气、外在表达与行动边界及当下牵挂，不覆盖即时反应。"
                : "\n\n【人物决策卡·设计依据而非已发生事实】");
        if (!writerView) {
            content.append("档案版本：").append(profiles.revision()).append(" · hash：").append(profiles.hash());
        }
        if (!compact) {
            content.append("\n人物的欲望、价值、底线和决策习惯参与选择，不覆盖已有认知和能力；不要求全员成长、互动或付出代价。");
        }
        content.append('\n');
        List<String> visible = new ArrayList<>(), diagnostics = new ArrayList<>();
        List<List<CharacterDecisionProfile>> profileGroups = writerView
                ? groupProfilesForWriter(profiles.profiles(), characters)
                : profiles.profiles().stream().map(List::of).toList();
        for (var group : profileGroups) {
            var profile = group.get(0);
            if (!writerView && characters != null && !characters.isEmpty() && characters.stream().noneMatch(name ->
                    Objects.equals(name, profile.displayName()) || Objects.equals(name, profile.characterId()))) continue;
            String displayName = writerView
                    ? CharacterProfilePlanningService.stripProtagonistPrefix(profile.displayName())
                    : profile.displayName();
            String heading = writerView ? "\n" + displayName + "\n"
                    : "\n" + profile.displayName() + " [" + profile.characterId() + "]\n";
            if (content.length() + heading.length() > limit) { diagnostics.add("PROFILE_OMITTED:" + profile.characterId()); continue; }
            content.append(heading);
            var chosenFields = new HashSet<String>();
            for (var source : group) {
                for (var field : CharacterDecisionProfileService.fieldEntries(source)) {
                    if ((compact && !COMPACT_WRITER_LABELS.containsKey(field.key())) || !chosenFields.add(field.key())) {
                        continue;
                    }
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
        return new Assembly(content.toString(), List.copyOf(visible), List.copyOf(diagnostics));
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
