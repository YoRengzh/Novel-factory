package cn.novel.yonren.domain.novel.service.armory.character;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.character.*;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmLocalRejectionException;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ConsistencyIndexService;
import cn.novel.yonren.types.enums.ModelScene;
import com.alibaba.fastjson2.JSON;
import jakarta.annotation.Resource;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** 显式APPLY的有界设计调用；模型输出只授予设计来源，不授予事实或锁定权。 */
@Service
public class CharacterDecisionDesignService {
    @Resource private LlmGateway gateway;
    public record Result(List<CharacterDecisionProfile> profiles, String diagnostic) { }

    public Result design(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext context, List<String> names) {
        if (names.isEmpty()) return new Result(List.of(), "NO_KNOWN_CORE");
        String prompt = "只针对人物在开篇与当前阶段的性格底色、私心、外在表达边界与眼下处境生成精简决策卡（每字段限 1 句、总计不超过 60 字），"
                + "严禁照搬全书终局身份、中后期尚未发生的跨年履历、远期成就或尚未登场的抽象宏大理念（如后期商业/权谋/终局口号），不能改写设定或把设计当成已发生事实。"
                + "【主线相容性硬约束】每张卡的 want、boundaries、decisionPattern 必须能自然驱动并兼容故事概述与第一卷开篇的核心矛盾："
                + "若大纲安排某角色在开篇会被熟人游说、动心、犹豫或险些踩坑，则绝不能给其写死与之矛盾的绝对底线（如“绝不碰投机”“从不轻信熟人”），应写出其真实软肋（如好面子、想替家里多挣钱、顾念老交情等）；"
                + "重要配角/青梅的 want 与 independentConcerns 应体现其当前家庭处境与真实情感羁绊，不要简化成单一吃喝玩乐琐事。"
                + "expressionBoundary 必须写清人物当前阶段受生理年龄、体能、社会身份或对外伪装约束的外在说话方式、词汇与条理上限及行为红线（内在认知可按设定成熟，但须与对外表达壳子分开写；若无特殊受限则写当前日常声口与举止底色）。"
                + "只输出JSON："
                + "{\"profiles\":[{\"displayName\":\"名单中的原名\",\"want\":\"当前阶段直接诉求\",\"need\":\"内在需要\","
                + "\"fearAndDefense\":\"忌惮与软肋\",\"valuePriorities\":\"价值排序\",\"boundaries\":\"当前阶段行为底线\","
                + "\"independentConcerns\":\"眼下牵挂\",\"decisionPattern\":\"当下行事习惯\","
                + "\"expressionBoundary\":\"当前年龄/身份/伪装下的外在说话方式、词汇条理上限与行动边界\"}]}。"
                + "不强制全员成长、代价、秘密或人际冲突。姓名名单：" + JSON.toJSONString(names)
                + "\n故事设定：" + context.getStoryContext();
        for (int attempt = 0; attempt < 2; attempt++) {
            ensureRunning(context);
            String raw;
            try {
                raw = gateway.complete(command.getStoryVO().getModule(), LlmCall.builder()
                        .systemPrompt("人物设计与历史事实分离。元数据由程序绑定，输出不提供source/adoption/locked。")
                        .userPrompt(prompt).scene(ModelScene.CHARACTER_DESIGN).label("character-design-" + (attempt + 1))
                        .build());
            } catch (RuntimeException failure) {
                LlmLocalRejectionException.rethrowIfPresent(failure);
                if (mustPropagate(failure)) throw failure;
                ensureRunning(context);
                return new Result(List.of(), "DESIGN_CALL_FAILED:" + failure.getClass().getSimpleName());
            }
            ensureRunning(context);
            try {
                var drafts = parseAndValidateDrafts(raw, names);
                return new Result(drafts, "DESIGNED");
            } catch (RuntimeException malformed) {
                if (attempt == 1) return new Result(List.of(), "DESIGN_FORMAT_FAILED");
                prompt += "\n上一输出格式不符合契约；只重输出所列姓名的profiles JSON，不增加其他人物或元数据。";
            }
        }
        return new Result(List.of(), "DESIGN_FALLBACK");
    }

    /**
     * 题材无关的阶段跃迁刷新：保留人物长期性格底色与内核，严格依据最新实写时序、状态快照、
     * 境界/身份变化与阶段目标重写阶段性字段，解除已过期的早期阶段限制。失败 fail-soft 返回空表。
     */
    public Result refresh(StoryVO.Module module,
                          StoryContextEntity story,
                          List<ChapterSummaryEntity> summaries,
                          StageBlueprintEntity stage,
                          List<CharacterDecisionProfile> existingTargets,
                          int chapterNo) {
        if (existingTargets == null || existingTargets.isEmpty()) {
            return new Result(List.of(), "NO_REFRESH_TARGETS");
        }
        List<String> names = existingTargets.stream()
                .filter(Objects::nonNull)
                .map(CharacterDecisionProfile::displayName)
                .filter(StringUtils::isNotBlank)
                .distinct()
                .toList();
        if (names.isEmpty()) {
            return new Result(List.of(), "NO_REFRESH_TARGETS");
        }
        String prompt = buildRefreshPrompt(story, summaries, stage, existingTargets, names, chapterNo);
        for (int attempt = 0; attempt < 2; attempt++) {
            ensureNotInterrupted();
            String raw;
            try {
                raw = gateway.complete(module, LlmCall.builder()
                        .systemPrompt("人物阶段卡刷新：保留性格底色与长期内核，仅按最新实写处境更新阶段性字段；不把设计当已发生事实，不输出source/adoption/locked。")
                        .userPrompt(prompt)
                        .scene(ModelScene.CHARACTER_DESIGN)
                        .label("character-refresh-" + chapterNo + "-" + (attempt + 1))
                        .build());
            } catch (RuntimeException failure) {
                LlmLocalRejectionException.rethrowIfPresent(failure);
                if (mustPropagate(failure)) throw failure;
                ensureNotInterrupted();
                return new Result(List.of(), "REFRESH_CALL_FAILED:" + failure.getClass().getSimpleName());
            }
            ensureNotInterrupted();
            try {
                var drafts = parseAndValidateDrafts(raw, names);
                return new Result(drafts, "REFRESHED");
            } catch (RuntimeException malformed) {
                if (attempt == 1) return new Result(List.of(), "REFRESH_FORMAT_FAILED");
                prompt += "\n上一输出格式不符合契约；只重输出所列姓名的profiles JSON，不增加其他人物或元数据。";
            }
        }
        return new Result(List.of(), "REFRESH_FALLBACK");
    }

    private static List<CharacterDecisionProfile> parseAndValidateDrafts(String raw, List<String> allowedNames) {
        String content = raw == null ? "" : raw.strip();
        if (content.startsWith("```")) {
            content = content.replaceFirst("^```(?:json)?\\s*", "").replaceFirst("\\s*```$", "");
        }
        if (content.length() > 32768) throw new IllegalArgumentException("设计输出过长");
        var object = JSON.parseObject(content);
        var profiles = object == null ? null : object.getList("profiles", CharacterDecisionProfile.class);
        if (profiles == null) throw new IllegalArgumentException("缺少profiles数组");
        var drafts = CharacterDecisionProfileService.draft(profiles);
        if (drafts.isEmpty() || drafts.stream().anyMatch(profile -> !allowedNames.contains(profile.displayName())
                || CharacterDecisionProfileService.fieldEntries(profile).isEmpty())) {
            throw new IllegalArgumentException("未生成授权人物的有效设计字段");
        }
        return drafts;
    }

    private static String buildRefreshPrompt(StoryContextEntity story,
                                             List<ChapterSummaryEntity> summaries,
                                             StageBlueprintEntity stage,
                                             List<CharacterDecisionProfile> existingTargets,
                                             List<String> names,
                                             int chapterNo) {
        StringBuilder sb = new StringBuilder();
        sb.append("故事已推进至第 ").append(chapterNo).append(" 章，请依据最新实写进展刷新指定人物的阶段决策卡（每字段限 1 句、精炼克制）。\n")
                .append("【核心要求】\n")
                .append("1. 保留人物原有的性格底色与长期内核（如内在需要 need、价值优先序 valuePriorities 的基本底色不无故推翻）。\n")
                .append("2. 严格依据当前最新实写年龄、能力/境界层次、社会身份与最新处境，重写阶段性字段"
                        + "（尤其是 expressionBoundary、want、independentConcerns、boundaries、fearAndDefense、decisionPattern），"
                        + "明确解除已过期的早期阶段限制；不得沿用与当前阶段脱节的旧限制。\n")
                .append("3. expressionBoundary 必须反映人物此刻所处阶段的外在说话方式、词汇条理、话语权与行动边界；"
                        + "严禁照搬尚未发生的未来身份或远期成就，不能把设计当成已发生事实。\n")
                .append("只输出 JSON：{\"profiles\":[{\"displayName\":\"名单中的原名\",\"want\":\"当前阶段直接诉求\","
                        + "\"fearAndDefense\":\"当下忌惮与软肋\",\"boundaries\":\"当前阶段行为底线\","
                        + "\"independentConcerns\":\"眼下牵挂\",\"decisionPattern\":\"当下行事习惯\","
                        + "\"expressionBoundary\":\"当前最新年龄/境界/身份/处境下的外在说话方式、词汇条理与行动边界\"}]}。\n")
                .append("待刷新姓名名单：").append(JSON.toJSONString(names)).append('\n');

        if (story != null && (StringUtils.isNotBlank(story.getTheme()) || StringUtils.isNotBlank(story.getStyle()))) {
            sb.append("作品类型/格调：").append(StringUtils.defaultString(story.getTheme()))
                    .append(" / ").append(StringUtils.defaultString(story.getStyle())).append('\n');
        }

        String timeAnchor = ConsistencyIndexService.renderTimeAnchor(summaries);
        if (StringUtils.isNotBlank(timeAnchor)) {
            sb.append('\n').append(timeAnchor.strip()).append('\n');
        }

        String latestRealm = latestConfirmedRealm(summaries);
        if (StringUtils.isNotBlank(latestRealm)) {
            sb.append("【当前最新境界/层级】").append(latestRealm).append('\n');
        }

        if (stage != null) {
            sb.append("\n【当前阶段目标】");
            if (stage.getStartChapter() != null && stage.getEndChapter() != null) {
                sb.append("第 ").append(stage.getStartChapter()).append("-").append(stage.getEndChapter()).append(" 章：");
            }
            if (StringUtils.isNotBlank(stage.getStageGoal())) {
                sb.append(stage.getStageGoal().strip());
            }
            if (StringUtils.isNotBlank(stage.getStageEndYear())) {
                sb.append("；阶段末时间参考：").append(stage.getStageEndYear().strip());
            }
            if (StringUtils.isNotBlank(stage.getStageEndAge())) {
                sb.append("；阶段末年龄参考：").append(stage.getStageEndAge().strip());
            }
            sb.append('\n');
        }

        String snapshot = ChapterMemoryService.renderCurrentStateSnapshot(summaries, names, true, true);
        if (StringUtils.isNotBlank(snapshot)) {
            sb.append('\n').append(snapshot).append('\n');
        }

        String recentSummaries = renderRecentSummaries(summaries, 5);
        if (StringUtils.isNotBlank(recentSummaries)) {
            sb.append("\n【近章实写摘要】\n").append(recentSummaries);
        }

        sb.append("\n【待刷新人物的旧阶段卡】\n");
        for (CharacterDecisionProfile target : existingTargets) {
            if (target == null || StringUtils.isBlank(target.displayName())) continue;
            sb.append("- ").append(target.displayName()).append('\n');
            for (var field : CharacterDecisionProfileService.fieldEntries(target)) {
                sb.append("  ").append(field.key()).append("（").append(field.label()).append("）：")
                        .append(field.value()).append('\n');
            }
        }
        return sb.toString();
    }

    private static String latestConfirmedRealm(List<ChapterSummaryEntity> summaries) {
        if (summaries == null || summaries.isEmpty()) return null;
        List<ChapterSummaryEntity> ordered = summaries.stream()
                .filter(s -> s != null && s.getChapterNo() != null)
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();
        for (int i = ordered.size() - 1; i >= 0; i--) {
            String raw = ordered.get(i).getCultivationRealm();
            if ("无".equals(StringUtils.trim(raw))) return null;
            String realm = ChapterMemoryService.confirmedRealm(raw);
            if (realm != null) return realm;
        }
        return null;
    }

    private static String renderRecentSummaries(List<ChapterSummaryEntity> summaries, int limit) {
        if (summaries == null || summaries.isEmpty()) return "";
        List<ChapterSummaryEntity> ordered = summaries.stream()
                .filter(s -> s != null && s.getChapterNo() != null && StringUtils.isNotBlank(s.getSummary()))
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();
        if (ordered.isEmpty()) return "";
        int from = Math.max(0, ordered.size() - limit);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < ordered.size(); i++) {
            ChapterSummaryEntity s = ordered.get(i);
            sb.append("- 第").append(s.getChapterNo()).append("章");
            if (StringUtils.isNotBlank(s.getTitle())) {
                sb.append("《").append(s.getTitle().strip()).append("》");
            }
            sb.append("：").append(StringUtils.left(s.getSummary().strip(), 220)).append('\n');
        }
        return sb.toString();
    }

    private static void ensureNotInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new java.util.concurrent.CancellationException("人物阶段刷新已中断");
        }
    }

    private static boolean mustPropagate(Throwable failure) {
        java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Throwable cause = failure; cause != null && seen.size() < 32 && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof java.util.concurrent.CancellationException) return true;
            if (cause instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                return true;
            }
            if (cause instanceof org.springframework.web.client.RestClientResponseException http
                    && (http.getStatusCode().value() == 401 || http.getStatusCode().value() == 403)) return true;
            String message = java.util.Objects.toString(cause.getMessage(), "").toLowerCase(java.util.Locale.ROOT);
            if (message.matches("(?s).*\\b(?:401|403)\\b.*") || message.contains("unauthorized")
                    || message.contains("forbidden") || message.contains("invalid_api_key")
                    || message.contains("认证失败") || message.contains("鉴权")) return true;
        }
        return Thread.currentThread().isInterrupted();
    }

    static void ensureRunning(DefaultArmoryFactory.DynamicContext context) {
        var job = context.getJob();
        if (job != null) {
            job.checkActive();
        } else if (Thread.currentThread().isInterrupted()) {
            throw new java.util.concurrent.CancellationException("人物设计已中断");
        }
    }
}
