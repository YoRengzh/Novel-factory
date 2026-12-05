package cn.novel.yonren.domain.novel.service.armory.audit;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier;
import cn.novel.yonren.types.enums.ModelScene;
import cn.novel.yonren.types.utils.JsonParseFallback;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 段落信息增量审校：通读初稿并产出只读、可逐处对照的删改建议（不直接修改正文）。
 * fail-soft：未启用 / 无问题 / 调用或解析异常一律返回空表（取消/预算信号透传）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ParagraphDensityAuditService {

    private final LlmGateway llmGateway;
    private final StoryProperties storyProperties;

    public record Suggestion(String anchor, String replacement, String evidence, String reason) {}

    private record SuggestionCandidate(String action, String anchor, String replacement, String evidence, String reason) {
        private boolean hasValidEdit() {
            return switch (StringUtils.defaultString(action)) {
                case "DELETE" -> "".equals(replacement);
                case "REWRITE" -> StringUtils.isNotBlank(replacement) && !replacement.equals(anchor);
                default -> false;
            };
        }

        private Suggestion toSuggestion() {
            return new Suggestion(anchor, replacement, evidence, reason);
        }
    }

    private record Suggestions(List<SuggestionCandidate> suggestions) {}

    private static final JsonMapper SUGGESTION_JSON = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS).build();

    public List<Suggestion> suggest(StoryVO.Module module, String content, int chapterNo, int priorBreathTimings) {
        var props = storyProperties.getParagraphAudit();
        if (props == null || !props.isEnabled() || StringUtils.isBlank(content)) {
            return List.of();
        }
        int limit = Math.max(1, props.getMaxPatches());
        String prompt = """
                你是小说编辑。通读原稿，给作者少量可以逐处比较的段落建议。
                对旁白重复解释，逐字指出本段之前哪里已经交代同一层意思；引用不出来就留原句。
                发现新的推断、人物第一次知情、立场和语气变化、具体时限或有用意象时保留。需要保留的句子不要放入 suggestions 数组。
                对显眼的重复句式或比喻扎堆，也可引用前面另一处重复写法说明原因。句式和词频只用于定位。
                action 只能是 DELETE（整处删除，replacement 必须是空字符串）或 REWRITE（局部改写，replacement 必须是非空改句）。
                删一句就能读通时可以只删。改写时保留每个物件、位置、状态、证据和说话口气，不猜新增细节，
                不将后文的发现提前，也不把人物的怀疑改成事实。anchor 是逐字、唯一的原稿片段，evidence 是说明
                重复或扎堆的前文原句，reason 解释为什么对 anchor 执行 action。没有合适的建议就返回空数组。
                只返回 JSON：{"suggestions":[{"action":"REWRITE","anchor":"原句","replacement":"改句","evidence":"前文原句","reason":"改动依据"}]}
                """ + "最多 " + limit + " 条。近两章用“息”计时 " + priorBreathTimings
                + " 次，仅供通读时参考。\n【原稿】\n" + content;
        try {
            String raw = llmGateway.complete(module, LlmCall.builder().userPrompt(prompt)
                    .label("paragraph-suggestions-第" + chapterNo + "章").scene(ModelScene.PARAGRAPH_AUDIT).build());
            Suggestions parsed = JsonParseFallback.parse(raw, this::readSuggestions);
            if (parsed == null || parsed.suggestions() == null) {
                return List.of();
            }
            return parsed.suggestions().stream()
                    .filter(s -> s != null && s.hasValidEdit() && StringUtils.isNotBlank(s.anchor())
                            && StringUtils.isNotBlank(s.reason())
                            && StringUtils.isNotBlank(s.evidence()) && !s.anchor().contains(s.evidence())
                            && StringUtils.countMatches(content, s.anchor()) == 1
                            && precedes(content, s.evidence(), s.anchor()))
                    .limit(limit).map(SuggestionCandidate::toSuggestion).toList();
        } catch (Exception e) {
            LlmErrorClassifier.rethrowControlSignal(e);
            log.warn("第 {} 章段落建议未生成：{}", chapterNo, e.getMessage());
            return List.of();
        }
    }

    private Suggestions readSuggestions(String json) {
        try {
            return SUGGESTION_JSON.readValue(json, Suggestions.class);
        } catch (Exception invalid) {
            return null;
        }
    }

    private static boolean precedes(String content, String evidence, String anchor) {
        int at = content.indexOf(evidence);
        return at >= 0 && at + evidence.length() <= content.indexOf(anchor);
    }
}
