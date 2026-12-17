package cn.novel.yonren.domain.novel.service.armory.character;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.character.*;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmLocalRejectionException;
import cn.novel.yonren.types.enums.ModelScene;
import com.alibaba.fastjson2.JSON;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.List;

/** 显式APPLY的有界设计调用；模型输出只授予设计来源，不授予事实或锁定权。 */
@Service
public class CharacterDecisionDesignService {
    @Resource private LlmGateway gateway;
    public record Result(List<CharacterDecisionProfile> profiles, String diagnostic) { }

    public Result design(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext context, List<String> names) {
        if (names.isEmpty()) return new Result(List.of(), "NO_KNOWN_CORE");
        String prompt = "只针对人物在开篇与当前阶段的性格底色、私心、外在表达边界与眼下处境生成精简决策卡（每字段限 1 句、总计不超过 60 字），"
                + "严禁照搬全书终局身份、中后期尚未发生的跨年履历、远期成就或尚未登场的抽象宏大理念（如后期商业/权谋/终局口号），不能改写设定或把设计当成已发生事实。"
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
                        .userPrompt(prompt).scene(ModelScene.CHAPTER_BEATS).label("character-design-" + (attempt + 1))
                        .build());
            } catch (RuntimeException failure) {
                LlmLocalRejectionException.rethrowIfPresent(failure);
                if (mustPropagate(failure)) throw failure;
                ensureRunning(context);
                return new Result(List.of(), "DESIGN_CALL_FAILED:" + failure.getClass().getSimpleName());
            }
            ensureRunning(context);
            try {
                String content = raw == null ? "" : raw.strip();
                if (content.startsWith("```")) content = content.replaceFirst("^```(?:json)?\\s*", "").replaceFirst("\\s*```$", "");
                if (content.length() > 32768) throw new IllegalArgumentException("设计输出过长");
                var object = JSON.parseObject(content);
                var profiles = object == null ? null : object.getList("profiles", CharacterDecisionProfile.class);
                if (profiles == null) throw new IllegalArgumentException("缺少profiles数组");
                var drafts = CharacterDecisionProfileService.draft(profiles);
                if (drafts.isEmpty() || drafts.stream().anyMatch(profile -> !names.contains(profile.displayName())
                        || CharacterDecisionProfileService.fieldEntries(profile).isEmpty())) {
                    throw new IllegalArgumentException("未生成授权人物的有效设计字段");
                }
                return new Result(drafts, "DESIGNED");
            } catch (RuntimeException malformed) {
                if (attempt == 1) return new Result(List.of(), "DESIGN_FORMAT_FAILED");
                prompt += "\n上一输出格式不符合契约；只重输出所列姓名的profiles JSON，不增加其他人物或元数据。";
            }
        }
        return new Result(List.of(), "DESIGN_FALLBACK");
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
