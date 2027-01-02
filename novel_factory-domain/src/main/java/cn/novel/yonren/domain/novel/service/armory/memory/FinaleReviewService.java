package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.FinaleAuditEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.quality.EvidenceMatch;
import cn.novel.yonren.types.enums.ModelScene;
import cn.novel.yonren.types.utils.JsonParseFallback;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;


@Slf4j
@Service
@RequiredArgsConstructor
public class FinaleReviewService {

    public static final String DIM_COMMITMENTS = "FINALE_COMMITMENTS";
    public static final String DIM_FORESHADOW = "FORESHADOW";
    public static final String DIM_CHARACTER_FATE = "CHARACTER_FATE";
    public static final String DIM_WORLD_STATE = "WORLD_STATE";
    private static final List<String> EXPECTED_DIMENSIONS = List.of(
            DIM_COMMITMENTS, DIM_FORESHADOW, DIM_CHARACTER_FATE, DIM_WORLD_STATE);

    private static final BeanOutputConverter<FinaleAuditOutput> CONVERTER = new BeanOutputConverter<>(
            FinaleAuditOutput.class,
            JsonMapper.builder().enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS).disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build());

    private static final String REVIEW_SYSTEM_PROMPT = """
            你是小说流水线的终局审查员，负责在故事收官前对照全书级资产生成完结质量审计结论。
            你是外部审计，不是创作者：只依据给定的章节记忆判定，不脑补剧情外的可能性。
            判定宁严勿松：存疑一律视为不通过。""";
    private static final String MINI_ARC_SYSTEM_PROMPT =
            "按提供的正文审查全书结局。证据不足时保留待核，明确缺口才判不通过。";

    /** 小幕要求整条引文符合上限。旧逐章审查保留原截短规则。 */
    private static final int REVIEW_EVIDENCE_MAX_LENGTH = 80;

    private final LlmGateway llmGateway;

    /**
     * 收官终局审查；四维逐一核验并产出通过的证据 / 不通过的缺口（reworkTasks）。
     * @param finalStage 收官阶段蓝图（仅当满足完结门禁时调用，exitResults 已就绪）
     * @param openForeshadows 收官区间仍未填的伏笔（buildBreakerForeshadows 结果）
     * @param summaries 全书章节摘要
     * @param chapterTextByNo 收官区间各章已确认版本正文
     * @param promptSink 实际使用的 system/user prompt 回写容器（供复盘），可为 null
     * @return 审计实体；非收官/区间无摘要/解析失败/四维不齐/异常时返回 null（fail-soft）
     */
    public FinaleAuditEntity review(StoryVO.Module module,
                                    StageBlueprintEntity finalStage,
                                    List<ForeshadowPriorityService.ScoredForeshadow> openForeshadows,
                                    List<ChapterSummaryEntity> summaries,
                                    Map<Integer, String> chapterTextByNo,
                                    Map<String, String> promptSink) {
        if (finalStage == null || chapterTextByNo == null || chapterTextByNo.isEmpty()) {
            return null;
        }
        List<ChapterSummaryEntity> stageSummaries = stageSummaries(finalStage, summaries);
        if (stageSummaries.isEmpty()) {
            log.warn("终局审查跳过：收官阶段区间内无章节摘要，stage: {}", finalStage.getStageNo());
            return null;
        }

        // 正式终审使用对应章的正文作为唯一机械校验来源。
        Map<Integer, String> textByChapter = new HashMap<>();
        for (ChapterSummaryEntity summary : stageSummaries) {
            String source = chapterTextByNo.get(summary.getChapterNo());
            if (StringUtils.isNotBlank(source)) textByChapter.put(summary.getChapterNo(), source);
        }

        if (textByChapter.size() != stageSummaries.size()) return null;
        String userPrompt = buildUserPrompt(finalStage, openForeshadows, stageSummaries, chapterTextByNo);
        return reviewText(module, false, userPrompt, textByChapter, promptSink);
    }

    /** 末幕只消费作者终局方向、当前事实与已提交正文，不依赖阶段蓝图。 */
    public FinaleAuditEntity reviewMiniArc(StoryVO.Module module, String direction, String facts,
                                            List<ChapterSummaryEntity> summaries, Map<Integer, String> texts,
                                            Map<String, String> promptSink) {
        return reviewMiniArc(module, direction, facts, summaries, texts, Map.of(), promptSink);
    }

    public FinaleAuditEntity reviewMiniArc(StoryVO.Module module, String direction, String facts,
                                            List<ChapterSummaryEntity> summaries, Map<Integer, String> texts,
                                            Map<Integer, String> earlier, Map<String, String> promptSink) {
        if (summaries.isEmpty() || summaries.stream().anyMatch(s -> !texts.containsKey(s.getChapterNo()))) {
            return null;
        }
        StringBuilder sb = new StringBuilder("【作者大纲末段参考】\n").append(direction)
                .append("\n").append(facts).append("\n只审查全书结局，小幕目标达成不等于全书完结。");
        appendReviewRules(sb);
        // 校验范围严格等于实际展示的正文，不能把同章未展示的其他句子用于通过审查。
        Map<Integer, String> visible = new LinkedHashMap<>();
        if (!earlier.isEmpty()) {
            sb.append("\n【早幕正文节选】只证明当时发生的事，后续变化以较晚正文为准。未摘录不代表未发生。\n");
            earlier.forEach((no, text) -> {
                sb.append("【第").append(no).append("章正文节选】\n").append(text).append("\n");
                visible.put(no, text);
            });
        }
        sb.append("\n【末幕已提交结果】\n");
        for (var s : summaries) visible.put(s.getChapterNo(), texts.get(s.getChapterNo()));
        return reviewText(module, true, appendChapters(sb, summaries, texts), visible, promptSink);
    }

    private FinaleAuditEntity reviewText(StoryVO.Module module, boolean miniArc, String userPrompt, Map<Integer, String> textByChapter,
                                          Map<String, String> promptSink) {
        String systemPrompt = miniArc ? MINI_ARC_SYSTEM_PROMPT : REVIEW_SYSTEM_PROMPT;
        try {
            if (promptSink != null) {
                promptSink.put("system", systemPrompt);
                promptSink.put("user", userPrompt);
            }
            String raw = llmGateway.complete(module, LlmCall.builder()
                    .systemPrompt(systemPrompt)
                    .userPrompt(userPrompt)
                    .label("finale-audit")
                    .scene(ModelScene.FINALE_REVIEW)
                    .build());

            FinaleAuditOutput output = JsonParseFallback.parse(raw, this::readOutput);
            if (output == null || output.getDimensions() == null
                    || !containsAllDimensions(output.getDimensions())) {
                log.warn("终局审查输出无法解析或四维不齐，保留终审待核");
                return null;
            }
            return alignAndValidate(output, textByChapter, miniArc);
        } catch (Exception e) {
            LlmErrorClassifier.rethrowControlSignal(e);
            log.warn("终局审查异常，保留终审待核", e);
            return null;
        }
    }

    /** 收官阶段（finalVolume）区间内的摘要，按章号排序 */
    private List<ChapterSummaryEntity> stageSummaries(StageBlueprintEntity stage, List<ChapterSummaryEntity> summaries) {
        if (summaries == null) {
            return List.of();
        }
        int start = stage.getStartChapter() == null ? Integer.MIN_VALUE : stage.getStartChapter();
        int end = stage.getEndChapter() == null ? Integer.MAX_VALUE : stage.getEndChapter();
        return summaries.stream()
                .filter(s -> s.getChapterNo() != null && s.getChapterNo() >= start && s.getChapterNo() <= end)
                .sorted(Comparator.comparing(ChapterSummaryEntity::getChapterNo))
                .toList();
    }

    /**
     * 单章可核验文本：剧情摘要 + 三账本状态串 + **可核验细节**。
     * 实现已收编到 {@link ChapterMemoryText}（此前与 {@code StageExitReviewService} 各持一份逐字相同的副本）。
     */
    private String chapterMemoryText(ChapterSummaryEntity summary) {
        return ChapterMemoryText.of(summary);
    }

    private String buildUserPrompt(StageBlueprintEntity stage,
                                   List<ForeshadowPriorityService.ScoredForeshadow> openForeshadows,
                                   List<ChapterSummaryEntity> stageSummaries,
                                   Map<Integer, String> chapterTextByNo) {
        StringBuilder sb = new StringBuilder();
        sb.append("这是收官阶段（第 ").append(stage.getStartChapter()).append("-").append(stage.getEndChapter())
                .append(" 章，阶段目标：").append(StringUtils.defaultString(stage.getStageGoal())).append("）。");
        appendReviewRules(sb);
        sb.append("\n\n【终局承诺】")
                .append("\n- 已兑现终局节点 completedFinaleBeats：").append(list(stage.getCompletedFinaleBeats()))
                .append("；未兑现 remainingFinaleBeats：").append(list(stage.getRemainingFinaleBeats()))
                .append("\n- 阶段性要求 exitConditions：").append(list(stage.getExitConditions()));
        if (stage.getExitResults() != null) {
            sb.append("\n- 已达成的退出条件核验结果 exitResults：");
            for (StageBlueprintEntity.ExitConditionResult r : stage.getExitResults()) {
                sb.append("\n    · ").append(r == null ? "" : StringUtils.defaultString(r.getCondition()))
                        .append(r != null && Boolean.TRUE.equals(r.getMet()) ? "（达成）" : "（未达成:" + (r == null ? "" : StringUtils.defaultString(r.getNote())) + "）");
            }
        }
        sb.append("\n\n【未回收伏笔】");
        if (openForeshadows == null || openForeshadows.isEmpty()) {
            sb.append("\n（无长期未填伏笔）");
        } else {
            for (ForeshadowPriorityService.ScoredForeshadow s : openForeshadows) {
                if (s != null && s.item() != null) {
                    sb.append("\n- 第").append(s.item().chapterNo()).append("章原文「")
                            .append(StringUtils.defaultString(s.item().content()))
                            .append("」").append(StringUtils.isBlank(s.item().excerpt()) ? "" : "（" + s.item().excerpt() + "）");
                }
            }
        }
        sb.append("\n\n【章节记忆（第 ").append(stage.getStartChapter()).append("-")
                .append(stage.getEndChapter()).append(" 章）】\n");
        return appendChapters(sb, stageSummaries, chapterTextByNo);
    }

    private void appendReviewRules(StringBuilder sb) {
        sb.append("\n请对照给定章节记忆，对下列 4 个维度逐项给出通过与否，维度标识固定为：")
                .append("\n  FINALE_COMMITMENTS 终局承诺 / FORESHADOW 未回收伏笔 / CHARACTER_FATE 主要角色命运 / WORLD_STATE 终局世界与局面状态")
                .append("\n规则：")
                .append("\n1. 4 个维度必须全部输出，dimension 用上述固定标识，顺序不限；")
                .append("\n2. met=true 必须给出证据：chapterNo 为该事实发生/确立的章节号，")
                .append("evidence 为该章正文中支持该结论的连续原文引用（≤80 字，逐字摘录，严禁改写拼接）；")
                .append("有归属的说法和转述只能证明该角色如此说或如此获知。要核实其内容、正式效力与后续结果，需要独立依据。")
                .append("\n3. 只能引用对应章节正文；找不到时保持终审待核；")
                .append("\n4. 判定存疑时 met=null，宁严勿松；明确缺口才判 met=false；")
                .append("\n5. 不通过时在 reworkTasks 中列出具体缺口处置项（可直接作为后续返工续写的任务）；")
                .append("\n6. 全局 overall 字段：四维全部通过才为 true；")
                .append("\n7. 不要输出 Markdown，不要输出解释。");
    }

    private String appendChapters(StringBuilder sb, List<ChapterSummaryEntity> stageSummaries,
                                  Map<Integer, String> chapterTextByNo) {
        for (ChapterSummaryEntity summary : stageSummaries) {
            sb.append("- 第").append(summary.getChapterNo()).append("章《").append(StringUtils.defaultString(summary.getTitle()))
                    .append("》：").append(chapterMemoryText(summary)).append("\n");
            sb.append("【第").append(summary.getChapterNo()).append("章正文】\n")
                    .append(chapterTextByNo.get(summary.getChapterNo())).append("\n");
        }
        sb.append("\n请严格按照以下 JSON 格式输出：\n").append(CONVERTER.getFormat());
        return sb.toString();
    }

    private String list(List<String> values) {
        if (values == null || values.isEmpty()) {
            return "（无）";
        }
        return String.join(" / ", values);
    }

    private boolean containsAllDimensions(List<FinaleAuditEntity.DimensionResult> dimensions) {
        long distinct = dimensions.stream()
                .filter(d -> d != null && d.getDimension() != null && EXPECTED_DIMENSIONS.contains(d.getDimension()))
                .map(FinaleAuditEntity.DimensionResult::getDimension)
                .distinct().count();
        return distinct == EXPECTED_DIMENSIONS.size() && dimensions.size() == distinct
                && dimensions.stream().allMatch(d -> d.getMet() != null);
    }

    /**
     * 按 dimension 标识对齐 + 机械校验证据（声称通过但无法核实引用，终审保持待核）；
     * 四维全通过 → overallPass=true；否则按不通过维 + 未处置伏笔拼装 reworkTasks。
     */
    private FinaleAuditEntity alignAndValidate(FinaleAuditOutput output,
                                               Map<Integer, String> textByChapter, boolean miniArc) {
        Map<Integer, String> sources = textByChapter;
        if (!miniArc) {
            sources = new HashMap<>();
            for (var entry : textByChapter.entrySet()) {
                sources.put(entry.getKey(), EvidenceMatch.normalize(entry.getValue()));
            }
        }
        Map<String, FinaleAuditEntity.DimensionResult> byDim = new LinkedHashMap<>();
        for (FinaleAuditEntity.DimensionResult model : output.getDimensions()) {
            FinaleAuditEntity.DimensionResult dimension = validateDimension(model, sources, miniArc);
            if (Boolean.TRUE.equals(model.getMet()) && !Boolean.TRUE.equals(dimension.getMet())) {
                return null;
            }
            byDim.put(model.getDimension(), dimension);
        }

        boolean allPass = true;
        List<String> reworkTasks = new ArrayList<>();
        for (String dim : EXPECTED_DIMENSIONS) {
            FinaleAuditEntity.DimensionResult r = byDim.get(dim);
            if (r == null || !Boolean.TRUE.equals(r.getMet())) {
                allPass = false;
                reworkTasks.add(reworkTask(dim, r));
            }
        }

        List<String> openForeshadows = output.getOpenForeshadows() == null
                ? List.of() : new ArrayList<>(output.getOpenForeshadows());
        if (!allPass) {
            Boolean fsMet = byDim.get(DIM_FORESHADOW) == null ? null : byDim.get(DIM_FORESHADOW).getMet();
            if (!Boolean.TRUE.equals(fsMet)) {
                for (String fs : openForeshadows) {
                    reworkTasks.add("回收伏笔：" + fs);
                }
            }
        }

        FinaleAuditEntity audit = FinaleAuditEntity.builder()
                .overallPass(allPass)
                .forcedClose(false)
                .dimensions(new ArrayList<>(byDim.values()))
                .openForeshadows(openForeshadows)
                .reworkTasks(reworkTasks)
                .note(buildNote(allPass, byDim))
                .build();
        long met = byDim.values().stream().filter(r -> Boolean.TRUE.equals(r.getMet())).count();
        log.info("终局审查完成：四维通过 {}/4，overallPass={}", met, allPass);
        return audit;
    }

    private FinaleAuditEntity.DimensionResult validateDimension(FinaleAuditEntity.DimensionResult model,
                                                                Map<Integer, String> textByChapter,
                                                                boolean miniArc) {
        FinaleAuditEntity.DimensionResult result = FinaleAuditEntity.DimensionResult.builder()
                .dimension(model.getDimension()).build();
        boolean met = Boolean.TRUE.equals(model.getMet());
        Integer chapterNo = model.getChapterNo();
        String evidence = model.getEvidence();
        if (met) {
            if (chapterNo == null || textByChapter.get(chapterNo) == null) {
                met = false;
                result.setNote("证据校验失败：章节号越界或该章来源缺失");
            } else {
                String source = textByChapter.get(chapterNo);
                // 小幕按展示正文逐字核实，省略号也须原样出现，不能截掉未命中的后缀。
                evidence = miniArc ? StringUtils.stripToEmpty(evidence)
                        : EvidenceMatch.truncate(evidence, REVIEW_EVIDENCE_MAX_LENGTH);
                boolean matched = miniArc
                        ? evidence.codePointCount(0, evidence.length()) <= REVIEW_EVIDENCE_MAX_LENGTH
                            && evidence.codePoints().anyMatch(Character::isLetterOrDigit) && source.contains(evidence)
                        : EvidenceMatch.contained(evidence, source);
                if (!matched) {
                    met = false;
                    evidence = null;
                    result.setNote("证据校验失败：引用非该章允许的证据原文");
                }
            }
        } else {
            result.setNote(StringUtils.defaultIfBlank(model.getNote(), "该维度未通过"));
        }
        result.setMet(met);
        result.setChapterNo(chapterNo);
        result.setEvidence(met ? evidence : null);
        return result;
    }

    private String reworkTask(String dimension, FinaleAuditEntity.DimensionResult r) {
        String gap = r == null ? "" : StringUtils.defaultString(r.getNote());
        return switch (dimension) {
            case DIM_COMMITMENTS -> "兑现终局承诺缺口：" + gap;
            case DIM_FORESHADOW -> "收束剩余伏笔：" + gap;
            case DIM_CHARACTER_FATE -> "交代主要角色命运：" + gap;
            case DIM_WORLD_STATE -> "收束终局世界与局面状态：" + gap;
            default -> "收官缺口：" + gap;
        };
    }

    private String buildNote(boolean allPass, Map<String, FinaleAuditEntity.DimensionResult> byDim) {
        if (allPass) {
            return "四维终局审查全部通过";
        }
        StringBuilder sb = new StringBuilder("终局审查未通过：");
        for (Map.Entry<String, FinaleAuditEntity.DimensionResult> e : byDim.entrySet()) {
            if (!Boolean.TRUE.equals(e.getValue().getMet())) {
                sb.append(e.getKey()).append("=").append(StringUtils.defaultString(e.getValue().getNote(), "未通过")).append("；");
            }
        }
        return sb.toString();
    }

    private FinaleAuditOutput readOutput(String raw) {
        try {
            return CONVERTER.convert(raw);
        } catch (Exception e) {
            LlmErrorClassifier.rethrowControlSignal(e);
            throw new IllegalArgumentException(e);
        }
    }

    /** 终局审查输出载体 */
    @Data
    public static class FinaleAuditOutput {
        private Boolean overall;
        private List<FinaleAuditEntity.DimensionResult> dimensions;
        private List<String> openForeshadows;
        private List<String> reworkTasks;
        private String note;
    }
}
