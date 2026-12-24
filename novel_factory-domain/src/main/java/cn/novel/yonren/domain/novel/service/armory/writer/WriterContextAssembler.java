package cn.novel.yonren.domain.novel.service.armory.writer;

import cn.novel.yonren.domain.novel.service.armory.narrative.EffectiveRoutePolicy;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.plan.FactReference;
import cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.service.armory.memory.CharacterStateProjector;
import cn.novel.yonren.domain.novel.service.armory.plan.ScenePlanPolicy;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 确定性正文材料组装：保留当前场景的叙事事实，不经过中间模型改写。
 *
 * <p>宏观蓝图、后续章节、完整账本和审计字段不进入正文；但已经核验的入场事实、人物决策依据、
 * 物理末态、相关旧记忆与上一章结尾不能被一起裁掉。LEGACY 与 DIRECT 的差别应是"如何筛选和投影"，
 * 不是后者少知道半本书。
 */
public final class WriterContextAssembler {

    private static final int SECTION_STATE_CHARS = 450;
    public static final int DEFAULT_SECTION_CHARS = 6000;

    private WriterContextAssembler() {
    }

    public static ChapterWritingPlan assemble(ChapterPlanItemEntity item, List<ChapterSummaryEntity> summaries) {
        return assemble(item, summaries, WriterChapterContext.empty(), DEFAULT_SECTION_CHARS);
    }

    public static ChapterWritingPlan assemble(ChapterPlanItemEntity item, List<ChapterSummaryEntity> summaries,
                                              int maxSectionChars) {
        return assemble(item, summaries, WriterChapterContext.empty(), maxSectionChars);
    }

    public static ChapterWritingPlan assemble(ChapterPlanItemEntity item, List<ChapterSummaryEntity> summaries,
                                              WriterChapterContext context, int maxSectionChars) {
        if (item == null) {
            return new ChapterWritingPlan(List.of());
        }
        WriterChapterContext safe = context == null ? WriterChapterContext.empty() : context;
        List<ScenePlan> scenes = usableScenes(item);
        if (scenes.isEmpty()) {
            return legacySections(item, summaries, safe);
        }
        var payoff = ScenePlanPolicy.projectWriterPayoff(item, safe.unrevealedKeywords());
        List<List<ScenePlan>> groups = packByBudget(groupByContinuity(scenes), item, summaries, safe, payoff, maxSectionChars);
        List<ChapterWritingPlan.Section> sections = new ArrayList<>(groups.size());
        int precedingScenes = 0;
        for (int i = 0; i < groups.size(); i++) {
            List<ScenePlan> group = groups.get(i);
            sections.add(new ChapterWritingPlan.Section(
                    renderSection(item, summaries, safe, group, payoff, precedingScenes,
                            i + 1, groups.size(), i + 1 == groups.size()),
                    brief(group)));
            precedingScenes += group.size();
        }
        boolean knowledgeSupplied = sections.stream().anyMatch(section ->
                section.render().contains("【当前故事状态")
                        || section.render().contains("【本章开始前的人物状态·场内新证据可以更新它】"));
        return new ChapterWritingPlan(List.copyOf(sections), knowledgeSupplied);
    }

    private static List<ScenePlan> usableScenes(ChapterPlanItemEntity item) {
        if (!Integer.valueOf(2).equals(item.getSchemaVersion()) || item.getScenes() == null) {
            return List.of();
        }
        return item.getScenes().stream().filter(Objects::nonNull).toList();
    }

    /** 同地连续场景优先合并；预算只决定是否在天然换场处断开，不截断场景文本。 */
    private static List<List<ScenePlan>> groupByContinuity(List<ScenePlan> scenes) {
        List<List<ScenePlan>> groups = new ArrayList<>();
        List<ScenePlan> current = new ArrayList<>();
        String currentPlace = null;
        for (ScenePlan scene : scenes) {
            String place = StringUtils.trimToNull(scene.location());
            if (!current.isEmpty() && !Objects.equals(currentPlace, place)) {
                groups.add(List.copyOf(current));
                current = new ArrayList<>();
            }
            if (current.isEmpty()) {
                currentPlace = place;
            }
            current.add(scene);
        }
        if (!current.isEmpty()) {
            groups.add(List.copyOf(current));
        }
        return groups;
    }

    private static List<List<ScenePlan>> packByBudget(List<List<ScenePlan>> groups, ChapterPlanItemEntity item,
                                                      List<ChapterSummaryEntity> summaries, WriterChapterContext context,
                                                      ScenePlanPolicy.WriterPayoff payoff, int maxSectionChars) {
        if (maxSectionChars <= 0) {
            return List.of(groups.stream().flatMap(List::stream).toList());
        }
        if (groups.size() <= 1) {
            return groups;
        }
        List<List<ScenePlan>> packed = new ArrayList<>();
        List<ScenePlan> current = new ArrayList<>();
        int currentChars = 0;
        int precedingScenes = 0;
        for (List<ScenePlan> group : groups) {
            int groupChars = renderSection(item, summaries, context, group, payoff, precedingScenes, 1, 1, true).length();
            precedingScenes += group.size();
            if (!current.isEmpty() && currentChars + groupChars > maxSectionChars) {
                packed.add(List.copyOf(current));
                current = new ArrayList<>();
                currentChars = 0;
            }
            current.addAll(group);
            currentChars += groupChars;
        }
        if (!current.isEmpty()) {
            packed.add(List.copyOf(current));
        }
        return packed;
    }

    private static String renderSection(ChapterPlanItemEntity item, List<ChapterSummaryEntity> summaries,
                                        WriterChapterContext context, List<ScenePlan> group,
                                        ScenePlanPolicy.WriterPayoff payoff, int precedingScenes,
                                        int index, int total, boolean includeEnding) {
        Set<String> cast = new LinkedHashSet<>();
        for (ScenePlan scene : group) {
            scene.characters().stream().filter(StringUtils::isNotBlank).forEach(cast::add);
        }
        StringBuilder text = new StringBuilder();
        if (total > 1) {
            text.append("【本段是第 ").append(index).append(" / ").append(total).append(" 段】\n");
        }
        text.append("涉及已发生的事以实写前情为准，计划中的推测、转述和未履行决定不能当作既成结果。\n");
        if (index == 1) {
            // 1. 写作任务：标题、本章方向、作者明确要求、必要交付、世界与时间基准
            appendTitleGuidance(text, item, summaries);
        }
        String guidance = ScenePlanPolicy.deliveryGuidance(item);
        appendLine(text, "本章拟议方向", item.getGoal());
        if (index == 1) {
            appendBlock(text, context.authorGuidance());
            appendBlock(text, guidance);
        }
        if (EffectiveRoutePolicy.hasRoute(item)) appendLine(text, "选择带来的行动", item.getMainLineAdvance());
        // 全书层面的入场材料只给第一段；后续段以实际写出来的前文为准，避免旧状态覆盖场内变化。
        if (index == 1) {
            appendBlock(text, context.initialStoryFacts());
            appendBlock(text, renderContinuityContract(item));
            // 2. 最近发生了什么（近三章简短经过，从早到晚）
            appendBlock(text, context.recentSynopsis());
            // 3. 现在是什么情况（人物底色、当前状态快照、与本章相关的未收线索与提醒）
            appendBlock(text, context.characterGuidance());
            appendBlock(text, context.edgeState());
            appendBlock(text, context.continuityGuidance());
            appendBlock(text, context.characterFeedback());
            // 仅无场景级原文映射时兼容回退章级旧事
            if (context.sceneRecalls().isEmpty()) {
                appendBlock(text, context.recalledMemories());
            }
        }
        boolean hasSnapshotState = context.hasStateSnapshot();
        String state = hasSnapshotState ? ""
                : CharacterStateProjector.renderForWriterTolerant(summaries, item.getChapterNo(), cast,
                        SECTION_STATE_CHARS, requiredReferences(group));
        if (StringUtils.isNotBlank(state)) {
            text.append(state.replace("【人物当前状态·只写他确实知道的】",
                    "【本章开始前的人物状态·场内新证据可以更新它】")).append('\n');
        }
        // 4. 从哪里接笔：上一章实际结尾紧邻首场，中间不插旧事清单
        if (index == 1 && StringUtils.isNotBlank(context.previousChapterTail())) {
            text.append("【上一章实际结尾·只用于承接，不要复述】\n")
                    .append(context.previousChapterTail().strip()).append('\n');
        }
        String openingCastContext = (index == 1 ? StringUtils.defaultString(context.edgeState()) : "")
                + "\n" + StringUtils.defaultString(state);
        int sceneNumber = precedingScenes;
        for (ScenePlan scene : group) {
            sceneNumber++;
            String sceneRecall = context.sceneRecalls().get(WriterContextSupport.sceneKey(scene, sceneNumber - 1));
            renderScene(text, scene, context, openingCastContext, sceneRecall);
            if (payoff != null && payoff.sceneNumber() == sceneNumber) {
                appendBlock(text, payoff.guidance());
            }
        }
        if (includeEnding) {
            appendIfAddsDetail(text, "本章结尾备选落点（仅交付作者视角允许呈现的部分）",
                    item.getEndingHook(), sceneOutcome(group.get(group.size() - 1)));
        }
        return text.toString();
    }

    /** 向写手传递章纲建议标题与近期实际标题，避免不知道计划标题而与前章撞名。 */
    private static void appendTitleGuidance(StringBuilder text, ChapterPlanItemEntity item,
                                            List<ChapterSummaryEntity> summaries) {
        if (item != null && StringUtils.isNotBlank(item.getTitle())) {
            String suggested = item.getTitle().trim().replaceFirst("^第[0-9零一二三四五六七八九十百千万两]+章[\\s\\u3000:：\\-—·、]+", "");
            if (StringUtils.isNotBlank(suggested)) {
                text.append("- 本章建议标题：").append(suggested).append("（可沿用或另拟更贴合正文的标题）\n");
            }
        }
        if (summaries != null && !summaries.isEmpty()) {
            int currentNo = item != null && item.getChapterNo() != null ? item.getChapterNo() : Integer.MAX_VALUE;
            List<String> recentTitles = summaries.stream()
                    .filter(s -> s != null && s.getChapterNo() != null && s.getChapterNo() < currentNo
                            && StringUtils.isNotBlank(s.getTitle()))
                    .sorted(java.util.Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                    .map(s -> "《" + s.getTitle().trim() + "》")
                    .toList();
            if (!recentTitles.isEmpty()) {
                int from = Math.max(0, recentTitles.size() - 6);
                text.append("- 近期已用标题：").append(String.join("、", recentTitles.subList(from, recentTitles.size())))
                        .append("（本章标题请勿重名）\n");
            }
        }
    }

    /** 仅保留客观参考时间与气候信息，不再对写手下达相互冲突的同日/首尾手法/首句咬合硬命令。 */
    private static String renderContinuityContract(ChapterPlanItemEntity item) {
        if (item == null || item.getContinuity() == null) {
            return "";
        }
        var c = item.getContinuity();
        if (StringUtils.isBlank(c.getClimateOrSeason()) && StringUtils.isBlank(c.getDisplayTime())) {
            return "";
        }
        StringBuilder sb = new StringBuilder("【本章参考时间与气候】");
        sb.append("\n- ")
                .append(StringUtils.defaultIfBlank(c.getClimateOrSeason(), "沿用上章气候"))
                .append(StringUtils.isBlank(c.getDisplayTime()) ? "" : "｜" + c.getDisplayTime().trim());
        return sb.toString();
    }

    private static java.util.Map<String, List<String>> requiredReferences(List<ScenePlan> scenes) {
        java.util.Map<String, List<String>> references = new java.util.LinkedHashMap<>();
        for (ScenePlan scene : scenes) {
            var causality = scene.causality();
            if (causality == null) continue;
            if (causality.actors() != null) {
                for (var actor : causality.actors()) {
                    if (actor != null && actor.knowledgeRefs() != null) {
                        references.computeIfAbsent(actor.character(), key -> new ArrayList<>()).addAll(actor.knowledgeRefs());
                    }
                }
            }
            if (causality.steps() != null) {
                for (var step : causality.steps()) {
                    if (step != null && step.requires() != null) {
                        references.computeIfAbsent(step.actor(), key -> new ArrayList<>()).addAll(step.requires());
                    }
                }
            }
        }
        return references;
    }

    private static void renderScene(StringBuilder text, ScenePlan scene, WriterChapterContext context,
                                    String openingCastContext, String sceneRecall) {
        text.append("【场景】");
        String where = StringUtils.trimToNull(scene.location());
        String when = StringUtils.trimToNull(scene.time());
        if (where != null || when != null) {
            text.append(StringUtils.join(new String[]{when, where}, " · ")).append("　");
        }
        text.append("在场：").append(String.join("、", scene.characters())).append('\n');
        appendLine(text, "局面与意图", scene.intention());
        appendLine(text, "核心阻碍", scene.resistance());
        if (StringUtils.isNotBlank(sceneRecall)) {
            text.append(sceneRecall.strip()).append('\n');
        }
        List<FactReference> requiredConstraints = scene.causality() == null || scene.causality().constraints() == null
                ? List.of() : scene.causality().constraints();
        List<FactReference> dedupedEntryStates = deduplicateOpeningCharacterBackings(
                scene.entryStates(), requiredConstraints, openingCastContext);
        appendFacts(text, "已核实入场事实", dedupedEntryStates, context.verifiedReferences());
        appendCausality(text, scene, context.verifiedReferences());
        appendBlock(text, ScenePlanPolicy.projectWriterSubtext(scene, context.povCharacter(), context.unrevealedKeywords()));
        if (StringUtils.isBlank(ScenePlanPolicy.writerOutcome(scene))) {
            appendLine(text, "本场作用（结果开放）", scene.function());
        } else {
            appendLine(text, "预期落点（可按人物实际反应调整）", sceneOutcome(scene));
        }
    }

    /**
     * DIRECT 去重：仅当本段开章材料已包含同人物同名同状态背书且该条目非显式必要约束时，
     * 去除重复的场景入场人物行；保留所有物品/势力、显式约束、知识边界与防重演限制。
     */
    private static List<FactReference> deduplicateOpeningCharacterBackings(List<FactReference> entryStates,
                                                                           List<FactReference> constraints,
                                                                           String openingCastContext) {
        if (entryStates == null || entryStates.isEmpty() || StringUtils.isBlank(openingCastContext)) {
            return entryStates;
        }
        List<FactReference> filtered = new ArrayList<>(entryStates.size());
        for (FactReference ref : entryStates) {
            if (ref == null) continue;
            boolean isCharacterEntry = "CHARACTER".equalsIgnoreCase(StringUtils.trimToEmpty(ref.ledger()));
            boolean isRequired = constraints != null && constraints.contains(ref);
            if (isCharacterEntry && !isRequired && alreadyCoveredByOpeningCast(openingCastContext, ref)) {
                continue;
            }
            filtered.add(ref);
        }
        return filtered;
    }

    private static boolean alreadyCoveredByOpeningCast(String openingCastContext, FactReference ref) {
        String subject = StringUtils.trimToEmpty(ref.subject());
        String status = StringUtils.trimToEmpty(ref.status());
        if (subject.isEmpty() || status.isEmpty()) {
            return false;
        }
        for (String line : openingCastContext.split("\\R")) {
            if (line.contains(subject) && line.contains(status)) {
                return true;
            }
        }
        return false;
    }

    private static String sceneOutcome(ScenePlan scene) {
        return ScenePlanPolicy.writerOutcome(scene);
    }

    /** 只投影已回查正式正文的事实；未核验引用和 hash/evidence 不进写手材料。 */
    private static void appendFacts(StringBuilder text, String label, List<FactReference> requested,
                                    Set<FactReference> verified) {
        if (requested == null || verified == null || verified.isEmpty()) {
            return;
        }
        String facts = requested.stream().filter(Objects::nonNull).filter(verified::contains)
                .map(f -> f.subject().trim() + "：" + f.status().trim()).distinct().reduce((a, b) -> a + "；" + b)
                .orElse("");
        appendLine(text, label, facts);
    }

    /**
     * 写手剧本骨架仅投影事件因果（关键推进、约定条件、待证实要点与行动限制），
     * 彻底剥离 ActorInput 微操字段（腔调小动作/说话方式/人物主观臆测等），把表演还给写手。
     */
    private static void appendCausality(StringBuilder text, ScenePlan scene, Set<FactReference> verified) {
        SceneCausality causality = scene.causality();
        if (causality == null) {
            return;
        }
        List<SceneCausality.CausalStep> steps = ScenePlanPolicy.projectWriterSteps(scene, verified);
        for (var step : steps) {
            if (step == null || StringUtils.isBlank(step.action())) continue;
            String actor = StringUtils.defaultIfBlank(step.actor(), "人物");
            StringBuilder line = new StringBuilder(actor).append("：").append(step.action().trim());
            if (StringUtils.isNotBlank(step.response())) {
                String responder = StringUtils.defaultIfBlank(step.responder(), "对方");
                line.append(" → ").append(responder).append("：").append(step.response().trim());
            }
            appendLine(text, "关键推进", line.toString());
        }
        List<String> forbidden = ScenePlanPolicy.projectWriterForbiddenActions(scene, verified);
        if (!forbidden.isEmpty()) {
            appendLine(text, "不可重演限制", String.join("；", forbidden));
        }
        var terms = causality.terms();
        if (terms != null) {
            appendLine(text, "【约定条件】" + StringUtils.trimToEmpty(terms.offerer()) + "向"
                    + StringUtils.trimToEmpty(terms.receiver()) + "提供", terms.consideration());
            appendLine(text, "承诺回报", terms.payment());
            appendLine(text, "确认方式", terms.verificationBy());
            appendLine(text, "约定节点", terms.deadline());
            appendLine(text, "违约后果", terms.onFailure());
        }
        if (causality.verificationObligations() != null) {
            for (var obligation : causality.verificationObligations()) {
                if (obligation == null) continue;
                appendLine(text, "【场内待证实要点】求证人", obligation.verifier());
                appendLine(text, "求证对象", obligation.subject());
                appendLine(text, "需查实事项", obligation.item());
                appendLine(text, "凭据/判断依据", obligation.criterion());
                appendLine(text, "查实后影响", obligation.resultUse());
                appendLine(text, "允许的变通条件", obligation.allowedAlternative());
            }
        }
        appendFacts(text, "已核实的行动限制",
                causality.constraints() == null ? null : causality.constraints().stream()
                        .filter(fact -> !scene.entryStates().contains(fact)).toList(), verified);
    }

    /** 资料检索只需任务语义，不包含人物秘密、审计信息和衔接原文。 */
    private static String brief(List<ScenePlan> scenes) {
        return scenes.stream().map(scene -> {
            StringBuilder line = new StringBuilder(StringUtils.defaultString(scene.intention()));
            if (StringUtils.isNotBlank(scene.resistance())) line.append("；阻碍：").append(scene.resistance());
            String outcome = ScenePlanPolicy.writerOutcome(scene);
            if (StringUtils.isNotBlank(outcome)) {
                line.append("；落点：").append(outcome);
            } else if (StringUtils.isNotBlank(scene.function())) {
                line.append("；问题：").append(scene.function());
            }
            return line.toString();
        }).reduce((a, b) -> a + "\n" + b).orElse("");
    }

    private static ChapterWritingPlan legacySections(ChapterPlanItemEntity item, List<ChapterSummaryEntity> summaries,
                                                      WriterChapterContext context) {
        List<String> events = item.getKeyEvents() == null ? List.of() : item.getKeyEvents().stream()
                .filter(StringUtils::isNotBlank).toList();
        if (events.isEmpty() && StringUtils.isBlank(item.getGoal()) && StringUtils.isBlank(item.getTitle())) {
            return new ChapterWritingPlan(List.of());
        }
        StringBuilder text = new StringBuilder();
        appendTitleGuidance(text, item, summaries);
        appendLine(text, "本章拟议方向", item.getGoal());
        if (EffectiveRoutePolicy.hasRoute(item)) appendLine(text, "选择带来的行动", item.getMainLineAdvance());
        appendBlock(text, context.initialStoryFacts());
        appendBlock(text, renderContinuityContract(item));
        appendBlock(text, context.recentSynopsis());
        appendBlock(text, context.characterGuidance());
        appendBlock(text, context.edgeState());
        appendBlock(text, context.continuityGuidance());
        appendBlock(text, context.characterFeedback());
        appendBlock(text, context.authorGuidance());
        appendBlock(text, context.recalledMemories());
        boolean hasSnapshotState = context.hasStateSnapshot();
        String state = hasSnapshotState ? ""
                : CharacterStateProjector.renderForWriter(summaries, item.getChapterNo(),
                        item.getCharacters(), SECTION_STATE_CHARS);
        appendBlock(text, state);
        if (!events.isEmpty()) {
            text.append("【本章参考要点】可按人物处境自然展开或调整：\n");
            int index = 1;
            for (String event : events) {
                text.append("- ").append(index++).append("、").append(event.trim()).append('\n');
            }
        }
        appendLine(text, "本章结尾备选落点（仅交付作者视角允许呈现的部分）", item.getEndingHook());
        if (StringUtils.isNotBlank(context.previousChapterTail())) {
            text.append("【上一章实际结尾·只用于承接，不要复述】\n")
                    .append(context.previousChapterTail().strip()).append('\n');
        }
        String sectionBrief = events.isEmpty() ? StringUtils.defaultString(item.getGoal()) : String.join("\n", events);
        return new ChapterWritingPlan(List.of(new ChapterWritingPlan.Section(text.toString(),
                sectionBrief)), hasSnapshotState || StringUtils.isNotBlank(state));
    }

    private static void appendLine(StringBuilder text, String label, String value) {
        if (StringUtils.isNotBlank(value)) {
            text.append("- ").append(label).append("：").append(value.trim()).append('\n');
        }
    }

    private static void appendIfAddsDetail(StringBuilder text, String label, String value, String earlier) {
        if (StringUtils.isNotBlank(value) && !value.trim().equals(StringUtils.trimToEmpty(earlier))) {
            appendLine(text, label, value);
        }
    }

    private static void appendBlock(StringBuilder text, String value) {
        if (StringUtils.isNotBlank(value)) {
            text.append(value.strip()).append("\n\n");
        }
    }
}
