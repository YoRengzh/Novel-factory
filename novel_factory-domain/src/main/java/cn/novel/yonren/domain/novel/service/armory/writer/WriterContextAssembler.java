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
import java.util.regex.Pattern;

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
    private static final Pattern TERSE_VOICE_DIRECTIVE = Pattern.compile(
            "说话短|短句|少说话|少话|惜字如金|动作短促|短促命令|短促下令|极简短句|少言寡语|咬牙不出声|尽量少说");
    private static final Pattern NEGATED_DIRECTIVE_PREFIX = Pattern.compile(
            "(?:从不|绝不|并不算|并不是|不算|并非|不爱|不是|别写成|不要|别|没|不)(?:用|说|爱|算|是|会|再|太)?$");
    private static final Pattern REPORT_VOICE_DIRECTIVE = Pattern.compile(
            "(?:尽量|务必|必须|应当|只需)?\\h*(?:只说关键处|只说重点|只挑重点|简短交代|只答要点|能省则省)"
                    + "(?:即可|就好|就行)?[！!]?");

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
                section.render().contains("【本章开始前的人物状态·场内新证据可以更新它】"));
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
        appendLine(text, "本章要完成的事", item.getGoal());
        if (EffectiveRoutePolicy.hasRoute(item)) appendLine(text, "选择带来的行动", item.getMainLineAdvance());
        // 全书层面的入场材料只给第一段；后续段以实际写出来的前文为准，避免旧状态覆盖场内变化。
        if (index == 1) {
            appendBlock(text, context.initialStoryFacts());
            appendBlock(text, context.edgeState());
            appendBlock(text, renderContinuityContract(item));
            appendBlock(text, context.continuityGuidance());
            appendBlock(text, context.characterGuidance());
            appendBlock(text, context.characterFeedback());
            appendBlock(text, context.authorGuidance());
            appendBlock(text, context.recalledMemories());
            if (StringUtils.isNotBlank(context.previousChapterTail())) {
                text.append("【上一章实际结尾·只用于承接，不要复述】\n")
                        .append(context.previousChapterTail().strip()).append('\n');
            }
        }
        String state = CharacterStateProjector.renderForWriterTolerant(summaries, item.getChapterNo(), cast,
                SECTION_STATE_CHARS, requiredReferences(group));
        if (StringUtils.isNotBlank(state)) {
            text.append(state.replace("【人物当前状态·只写他确实知道的】",
                    "【本章开始前的人物状态·场内新证据可以更新它】")).append('\n');
        }
        int sceneNumber = precedingScenes;
        for (ScenePlan scene : group) {
            sceneNumber++;
            renderScene(text, scene, context);
            if (payoff != null && payoff.sceneNumber() == sceneNumber) {
                appendBlock(text, payoff.guidance());
            }
        }
        // 禁泄是每一段都必须遵守的边界，不因第一段已经知道而省略。
        appendBlock(text, context.secrecyGuidance());
        if (includeEnding) {
            appendIfAddsDetail(text, "本章结尾备选落点（仅交付作者视角允许呈现的部分）",
                    item.getEndingHook(), sceneOutcome(group.get(group.size() - 1)));
        }
        return text.toString();
    }

    private static String renderContinuityContract(ChapterPlanItemEntity item) {
        if (item == null || item.getContinuity() == null) {
            return "";
        }
        var c = item.getContinuity();
        StringBuilder sb = new StringBuilder("【本章衔接与节奏契约】");
        if (c.getMode() != null) {
            sb.append("\n- 承接方式：").append(c.getMode().name());
            if (c.getMode() == cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ContinuityMode.IMMEDIATE) {
                sb.append("（正文第一句必须直接紧接上章最后一刻，严禁另起晨光/次日/换场空镜）");
            } else if (c.getMode() == cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ContinuityMode.SAME_DAY) {
                sb.append("（同日顺延，严禁写成次日重启）");
            } else if (c.getDeltaDays() != null && c.getDeltaDays() > 0) {
                sb.append("（跨 ").append(c.getDeltaDays()).append(" 天）");
            }
        }
        if (c.getStartPhase() != null && c.getStartPhase().isSpecified()) {
            sb.append("\n- 时段推进：").append(c.getStartPhase().label());
            if (c.getEndPhase() != null && c.getEndPhase().isSpecified()) {
                sb.append(" → ").append(c.getEndPhase().label());
            }
        }
        if (StringUtils.isNotBlank(c.getClimateOrSeason()) || StringUtils.isNotBlank(c.getDisplayTime())) {
            sb.append("\n- 气候与时间基准：")
                    .append(StringUtils.defaultIfBlank(c.getClimateOrSeason(), "沿用上章"))
                    .append(StringUtils.isBlank(c.getDisplayTime()) ? "" : "｜" + c.getDisplayTime().trim());
        }
        if (StringUtils.isNotBlank(c.getCarryoverAnchor())) {
            sb.append("\n- 开篇必咬合锚：").append(c.getCarryoverAnchor().trim());
        }
        if (c.getOpeningMove() != null) {
            sb.append("\n- 开篇手法：").append(c.getOpeningMove().name());
        }
        if (c.getClosingMove() != null) {
            sb.append("｜收尾手法：").append(c.getClosingMove().name());
        }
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

    private static void renderScene(StringBuilder text, ScenePlan scene, WriterChapterContext context) {
        text.append("【场景】");
        String where = StringUtils.trimToNull(scene.location());
        String when = StringUtils.trimToNull(scene.time());
        if (where != null || when != null) {
            text.append(StringUtils.join(new String[]{when, where}, " · ")).append("　");
        }
        text.append("在场：").append(String.join("、", scene.characters())).append('\n');
        appendLine(text, "局面与意图", scene.intention());
        appendLine(text, "核心阻碍", scene.resistance());
        appendFacts(text, "已核实入场事实", scene.entryStates(), context.verifiedReferences());
        appendCausality(text, scene, context.verifiedReferences());
        appendBlock(text, ScenePlanPolicy.projectWriterSubtext(scene, context.povCharacter(), context.unrevealedKeywords()));
        appendLine(text, "本场落点", sceneOutcome(scene));
    }

    private static String sceneOutcome(ScenePlan scene) {
        return StringUtils.defaultIfBlank(ScenePlanPolicy.writerOutcome(scene), scene.function());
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
            if (StringUtils.isNotBlank(outcome)) line.append("；落点：").append(outcome);
            return line.toString();
        }).reduce((a, b) -> a + "\n" + b).orElse("");
    }

    private static ChapterWritingPlan legacySections(ChapterPlanItemEntity item, List<ChapterSummaryEntity> summaries,
                                                      WriterChapterContext context) {
        List<String> events = item.getKeyEvents() == null ? List.of() : item.getKeyEvents().stream()
                .filter(StringUtils::isNotBlank).toList();
        if (events.isEmpty()) {
            return new ChapterWritingPlan(List.of());
        }
        StringBuilder text = new StringBuilder();
        appendLine(text, "本章要完成的事", item.getGoal());
        if (EffectiveRoutePolicy.hasRoute(item)) appendLine(text, "选择带来的行动", item.getMainLineAdvance());
        appendBlock(text, context.initialStoryFacts());
        appendBlock(text, context.edgeState());
        appendBlock(text, context.continuityGuidance());
        appendBlock(text, context.characterGuidance());
        appendBlock(text, context.characterFeedback());
        appendBlock(text, context.authorGuidance());
        appendBlock(text, context.recalledMemories());
        String state = CharacterStateProjector.renderForWriter(summaries, item.getChapterNo(),
                item.getCharacters(), SECTION_STATE_CHARS);
        appendBlock(text, state);
        text.append("【本章要发生的事】按顺序写出人物行动、回应和结果：\n");
        int index = 1;
        for (String event : events) {
            text.append("- ").append(index++).append("、").append(event.trim()).append('\n');
        }
        appendBlock(text, context.secrecyGuidance());
        appendLine(text, "本章结尾备选落点（仅交付作者视角允许呈现的部分）", item.getEndingHook());
        if (StringUtils.isNotBlank(context.previousChapterTail())) {
            text.append("【上一章实际结尾·只用于承接，不要复述】\n")
                    .append(context.previousChapterTail().strip()).append('\n');
        }
        return new ChapterWritingPlan(List.of(new ChapterWritingPlan.Section(text.toString(),
                String.join("\n", events))), StringUtils.isNotBlank(state));
    }

    /** 过滤掉会诱发“电报体”或压低对白的短句指令，保留真实反映说话口吻或态度基调的条目。 */
    static String sanitizeVoiceAndTics(String raw) {
        if (StringUtils.isBlank(raw)) {
            return "";
        }
        List<String> kept = new ArrayList<>();
        for (String part : raw.split("[，,、；;。]")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty() || isTerseVoiceDirective(trimmed)
                    || REPORT_VOICE_DIRECTIVE.matcher(trimmed).matches()) {
                continue;
            }
            kept.add(trimmed);
        }
        return String.join("，", kept);
    }

    private static boolean isTerseVoiceDirective(String trimmed) {
        java.util.regex.Matcher matcher = TERSE_VOICE_DIRECTIVE.matcher(trimmed);
        while (matcher.find()) {
            String prefix = trimmed.substring(0, matcher.start());
            if (!NEGATED_DIRECTIVE_PREFIX.matcher(prefix).find()) {
                return true;
            }
        }
        return false;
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
