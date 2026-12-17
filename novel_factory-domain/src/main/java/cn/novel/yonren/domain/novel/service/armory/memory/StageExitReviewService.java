package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.narrative.ConditionVerdict;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier;
import cn.novel.yonren.domain.novel.service.armory.quality.EvidenceMatch;
import cn.novel.yonren.domain.novel.service.armory.quality.ExitConditionPolicy;
import cn.novel.yonren.types.enums.ModelScene;
import cn.novel.yonren.types.utils.JsonParseFallback;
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
import java.util.List;
import java.util.Map;


@Slf4j
@Service
@RequiredArgsConstructor
public class StageExitReviewService {

    private static final BeanOutputConverter<ExitReviewOutput> CONVERTER = new BeanOutputConverter<>(
            ExitReviewOutput.class,
            JsonMapper.builder()
                    .enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
                    .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .build());

    /** 二阶段正文复核的最大字符预算，防止长阶段整批原文直接打穿上下文上限 */
    static final int MAX_RECHECK_PROSE_CHARS = 12_000;

    private static final String REVIEW_SYSTEM_PROMPT = """
            你是小说流水线的质量审计员，负责对照章节记忆核验阶段退出条件是否达成。
            你是外部审计，不是创作者：只依据给定的章节记忆判定，不脑补剧情外的可能性。
            判定宁严勿松：存疑一律视为未达成。""";

    /** 证据原文引用上限字数（与 prompt 约束一致，超长截断保住子串有效性） */
    private static final int REVIEW_EVIDENCE_MAX_LENGTH = 80;

    private final LlmGateway llmGateway;

    public List<StageBlueprintEntity.ExitConditionResult> review(StoryVO.Module module,
                                                                 StageBlueprintEntity stage,
                                                                 List<ChapterSummaryEntity> summaries,
                                                                 Map<String, String> promptSink) {
        if (module == null || stage == null || stage.getExitConditions() == null || stage.getExitConditions().isEmpty()) {
            return null;
        }
        List<ChapterSummaryEntity> stageSummaries = stageSummaries(stage, summaries);
        if (stageSummaries.isEmpty()) {
            log.warn("阶段退出条件核验跳过：阶段区间内无章节摘要，stage: {}", stage.getStageNo());
            return null;
        }
        AtomPlan plan = planAtoms(stage.getExitConditions());

        // 可核验文本 = 剧情摘要 + 三账本状态串（模型引用与机械校验使用同一文本源）
        Map<Integer, String> textByChapter = new HashMap<>();
        for (ChapterSummaryEntity summary : stageSummaries) {
            textByChapter.put(summary.getChapterNo(), chapterMemoryText(summary));
        }

        try {
            String userPrompt = buildUserPrompt(stage, stageSummaries, plan);
            if (promptSink != null) {
                promptSink.put("system", REVIEW_SYSTEM_PROMPT);
                promptSink.put("user", userPrompt);
            }
            // maxTokens/temperature 不再硬编码，由 scene-models 的 exit-review 场景配置驱动
            String raw = llmGateway.complete(module, LlmCall.builder()
                    .systemPrompt(REVIEW_SYSTEM_PROMPT)
                    .userPrompt(userPrompt)
                    .label("exit-review-第" + stage.getStageNo() + "阶段")
                    .scene(ModelScene.STAGE_EXIT_REVIEW)
                    .build());

            ExitReviewOutput output = JsonParseFallback.parse(raw, this::readOutput);
            if (output == null || output.getResults() == null
                    || output.getResults().size() != plan.atoms.size()) {
                log.warn("阶段退出条件核验输出无法解析或条数不齐（期望原子数 {}），回退模型自评结转",
                        plan.atoms.size());
                return null;
            }
            List<StageBlueprintEntity.ExitConditionResult> results =
                    alignAndValidate(stage.getExitConditions(), plan, output.getResults(), textByChapter);
            long metCount = results.stream().filter(r -> Boolean.TRUE.equals(r.getMet())).count();
            log.info("阶段退出条件核验完成：第{}阶段，条件达成 {}/{}（原子 {} 个）",
                    stage.getStageNo(), metCount, results.size(), plan.atoms.size());
            return results;
        } catch (Exception e) {
            LlmErrorClassifier.rethrowControlSignal(e);
            log.warn("阶段退出条件核验异常，回退模型自评结转（fail-soft），stage: {}", stage.getStageNo(), e);
            return null;
        }
    }

    /** 原子展开表：按条件顺序把各条件的原子子句拼成一张扁平表，并记录每个条件占用的下标区间 */
    private AtomPlan planAtoms(List<String> conditions) {
        AtomPlan plan = new AtomPlan();
        for (String condition : conditions) {
            List<String> atoms = ExitConditionPolicy.splitAtoms(condition);
            if (atoms.isEmpty()) {
                // 拆不出原子的（空条件）也要占一个槽位，否则下标聚合会错位
                atoms = List.of(StringUtils.defaultString(condition));
            }
            int start = plan.atoms.size();
            plan.atoms.addAll(atoms);
            plan.ranges.add(new int[]{start, plan.atoms.size() - 1});
        }
        return plan;
    }

    /** 阶段区间内的摘要，按章号排序 */
    private List<ChapterSummaryEntity> stageSummaries(StageBlueprintEntity stage, List<ChapterSummaryEntity> summaries) {
        if (summaries == null) {
            return List.of();
        }
        return summaries.stream()
                .filter(s -> s.getChapterNo() != null && s.getChapterNo() >= stage.getStartChapter()
                        && s.getChapterNo() <= stage.getEndChapter())
                .sorted(Comparator.comparing(ChapterSummaryEntity::getChapterNo))
                .toList();
    }

    /**
     * 单章可核验文本：剧情摘要 + 三账本状态串 + **可核验细节**。
     * 实现已收编到 {@link ChapterMemoryText}（此前与 {@code FinaleReviewService} 各持一份逐字相同的副本）。
     */
    private String chapterMemoryText(ChapterSummaryEntity summary) {
        return ChapterMemoryText.of(summary);
    }

    private String buildUserPrompt(StageBlueprintEntity stage, List<ChapterSummaryEntity> stageSummaries,
                                   AtomPlan plan) {
        StringBuilder sb = new StringBuilder();
        sb.append("对照以下章节记忆，逐条核验上一阶段（第 ")
                .append(stage.getStartChapter()).append("-").append(stage.getEndChapter())
                .append(" 章，阶段目标：").append(StringUtils.defaultString(stage.getStageGoal()))
                .append("）的退出条件是否达成。")
                .append("\n规则：")
                .append("\n1. results 数组与下方【待核验条目】逐条一一对应，逐条输出，条数必须等于 ")
                .append(plan.atoms.size()).append("；")
                .append("\n2. met=true 必须给出证据：chapterNo 为该事实发生/确立的章节号，")
                .append("evidence 为**该章记忆文本内的一段连续原文**（≤80 字，逐字摘录，严禁改写；引号与标点允许与原文不同）；")
                .append("\n3. 证据必须能在**你所填章号那一章**的记忆文本中逐字找到，找不到视为未达成；")
                .append("\n4. 若支撑事实分散在多章：**只引用最主要的那一章的连续原文**，其余证据所在章节写进 note")
                .append("（note 不参与机械校验，仅作人工复核线索）；")
                .append("**严禁把不同章节、或同章内相距较远的句子用省略号拼成一条 evidence**——")
                .append("拼接出来的引文无法在任何单章内定位，会与「编造引用」一样被判为未达成；")
                .append("\n5. 判定存疑时一律 met=false，宁严勿松；")
                .append("\n6. 复合条件已拆成多个原子分句，请**逐分句独立判定**，不要把整条条件一起判——")
                .append("某分句已落地就照实判 met=true 并给出该分句的证据，系统会自行聚合（全部原子达成才算整条达成）；")
                .append("\n7. 不要输出 Markdown，不要输出解释；")
                .append("\n8. 示例仅为 JSON 格式示范，其内容与条件无关，不代表真实判定。")
                .append("\n\n【待核验条目】（共 ").append(plan.atoms.size()).append(" 条）");
        int no = 0;
        for (int ci = 0; ci < stage.getExitConditions().size(); ci++) {
            String condition = stage.getExitConditions().get(ci);
            int[] range = plan.ranges.get(ci);
            int total = range[1] - range[0] + 1;
            for (int i = range[0]; i <= range[1]; i++) {
                no++;
                sb.append("\n").append(no).append(". ").append(plan.atoms.get(i));
                if (total > 1) {
                    sb.append("　←　任务「").append(condition).append("」的第 ")
                            .append(i - range[0] + 1).append("/").append(total).append(" 个分句");
                }
            }
        }
        sb.append("\n\n【章节记忆（第 ").append(stage.getStartChapter()).append("-")
                .append(stage.getEndChapter()).append(" 章）】\n");
        for (ChapterSummaryEntity summary : stageSummaries) {
            sb.append("- 第").append(summary.getChapterNo()).append("章《").append(StringUtils.defaultString(summary.getTitle()))
                    .append("》：").append(chapterMemoryText(summary)).append("\n");
        }
        // 示例数据（确保模型照数据输出，不复读格式模板）
        sb.append("\n请严格按照以下 JSON 格式输出：\n").append(CONVERTER.getFormat());
        sb.append("\n\n【输出示例】\n")
                .append("{\"results\":[")
                .append("{\"chapterNo\":3,\"condition\":\"示例条件一\",\"evidence\":\"角色甲在现场逐步梳理线索脉络\",\"met\":true,\"note\":null},")
                .append("{\"chapterNo\":10,\"condition\":\"示例条件二\",\"evidence\":null,\"met\":false,\"note\":\"对应章节记忆中没有支撑该结论的原文\"}")
                .append("]}");
        return sb.toString();
    }

    /**
     * 对齐与机械校验（**原子粒度**）：先逐原子校验证据（条件原文机械回填；证据章节号越界/
     * 该章摘要缺失/引用非该章记忆原文一律判未达成并注记，宁严勿松），
     * 再把原子结果**聚合回整条条件**——全部原子达成才算整条达成，并记录 metAtoms/totalAtoms
     * 与"还差哪些分句"的注记。
     */
    private List<StageBlueprintEntity.ExitConditionResult> alignAndValidate(
            List<String> conditions, AtomPlan plan,
            List<StageBlueprintEntity.ExitConditionResult> modelResults,
            Map<Integer, String> textByChapter) {

        int atomCount = plan.atoms.size();
        boolean[] atomMet = new boolean[atomCount];
        Integer[] atomChapter = new Integer[atomCount];
        String[] atomEvidence = new String[atomCount];
        String[] atomNote = new String[atomCount];

        // 校验用文本预先归一化一次（引号统一为半角双引号 + 去空白）；
        // ⚠️ 只用于校验——喂给模型的 prompt 仍是原文（见 buildUserPrompt），模型必须看到真实形态。
        Map<Integer, String> normalizedByChapter = new HashMap<>();
        for (Map.Entry<Integer, String> entry : textByChapter.entrySet()) {
            normalizedByChapter.put(entry.getKey(), EvidenceMatch.normalize(entry.getValue()));
        }

        for (int i = 0; i < atomCount; i++) {
            StageBlueprintEntity.ExitConditionResult model = modelResults.get(i);
            boolean met = model != null && Boolean.TRUE.equals(model.getMet());
            Integer chapterNo = model == null ? null : model.getChapterNo();
            String evidence = model == null ? null : model.getEvidence();
            String note = model == null ? "模型未输出该条判定" : model.getNote();
            if (met) {
                if (chapterNo == null || !textByChapter.containsKey(chapterNo)) {
                    met = false;
                    note = "证据校验失败：章节号越界或该章摘要缺失";
                } else {
                    // 截断到 prompt 约束的字数上限，保住"前缀仍是原文子串"的有效性
                    evidence = EvidenceMatch.truncate(StringUtils.trimToEmpty(evidence),
                            REVIEW_EVIDENCE_MAX_LENGTH);
                    // 统一走 EvidenceMatch 收编，此前是裸 indexOf）：
                    // 归一化后整串包含，或按省略号分段后**各段全命中**。
                    // 治的是"模型引文与原文只差标点/空白/引号形态"，以及"同章内相距较远的两段被拼成一条"；
                    // 且**不放宽"证据必须能定位"**——跨章拼接的引文仍会被逐段校验挡住。
                    if (evidence.isEmpty()
                            || !EvidenceMatch.contained(evidence, normalizedByChapter.get(chapterNo))) {
                        met = false;
                        evidence = null;
                        note = "证据校验失败：引用非该章记忆原文";
                    }
                }
            }
            if (!met && StringUtils.isBlank(note)) {
                note = "未达成";
            }
            atomMet[i] = met;
            atomChapter[i] = chapterNo;
            atomEvidence[i] = met ? evidence : null;
            atomNote[i] = note;
        }

        List<StageBlueprintEntity.ExitConditionResult> results = new ArrayList<>();
        for (int ci = 0; ci < conditions.size(); ci++) {
            int[] range = plan.ranges.get(ci);
            int total = range[1] - range[0] + 1;
            int metCount = 0;
            Integer chapterNo = null;
            String evidence = null;
            String firstFailureNote = null;
            List<String> unmetAtoms = new ArrayList<>();
            for (int i = range[0]; i <= range[1]; i++) {
                if (atomMet[i]) {
                    metCount++;
                    if (chapterNo == null) {
                        chapterNo = atomChapter[i];
                        evidence = atomEvidence[i];
                    }
                } else {
                    unmetAtoms.add(plan.atoms.get(i));
                    if (firstFailureNote == null) {
                        firstFailureNote = atomNote[i];
                    }
                }
            }
            StageBlueprintEntity.ExitConditionResult result = new StageBlueprintEntity.ExitConditionResult();
            result.setCondition(conditions.get(ci));
            result.setMetAtoms(metCount);
            result.setTotalAtoms(total);
            result.setMet(metCount == total);
            if (metCount == total) {
                result.setChapterNo(chapterNo);
                result.setEvidence(evidence);
                result.setNote(null);
            } else {
                // 未达成的整条不保留引用（证据不完整即不足以支撑整条结论），只保留缺口注记
                result.setChapterNo(null);
                result.setEvidence(null);
                String gapNote = total == 1
                        ? firstFailureNote
                        : "复合条件 " + total + " 个分句中有 " + unmetAtoms.size() + " 个未达成："
                                + ExitConditionPolicy.renderAtoms(unmetAtoms)
                                + "（原因：" + firstFailureNote + "）";
                result.setNote(withMultiPointHint(conditions.get(ci), gapNote));
            }
            results.add(result);
        }
        return results;
    }

    /**
     * 未达成注记补一句「结构性提示」：若该条件属多点取证形态
     * （对比/并列、二选一、跨章演化），其证据天然分散在多章，而核验只接受「单章一段连续原文」
     * ——失败与写作质量无关，属条件的**写法**问题。
     *
     * ⚠️ 只对"引文校验失败"追加（即模型给了 {@code met=true} 却被机械拒收）。
     * 模型**自评 false** 时说明它确实没在给定文本里找到，那是内容或摘要粒度的问题，
     * 打上"结构缺口"标签属于**误报**（实测：某条"通关已达成、仅未确认长期组队"的部分达成条件，
     * 被错标成"二选一型需多点取证"）。
     *
     * 判据是**判定路径之外**的归因辅助，不影响任何达成结论。
     */
    private String withMultiPointHint(String condition, String note) {
        if (note == null || !note.contains("证据校验失败")) {
            return note;
        }
        String form = ExitConditionPolicy.multiPointForm(condition);
        if (form == null) {
            return note;
        }
        return note + "【疑似结构性缺口：" + form + "条件需多点取证，而核验只接受单章内一段连续原文；"
                + "建议下一阶段把它拆成若干单要素条件】";
    }

    /** 原子展开表：atoms 为按条件顺序拼接的扁平原子表，ranges[i] 为条件 i 占用的下标区间（闭区间） */
    private static final class AtomPlan {
        private final List<String> atoms = new ArrayList<>();
        private final List<int[]> ranges = new ArrayList<>();
    }

    private static final String RECHECK_SYSTEM_PROMPT = """
            你是小说流水线的质量审计员，负责**二次核验**阶段退出条件。
            本次给你的是**正文**——第一次核验只给了章节摘要，而摘要只记主干、可能遗漏正文里的细节描写。
            你是外部审计，不是创作者：只依据给定的正文判定，不脑补剧情外的可能性。
            引用必须是正文中逐字存在的连续原文；找不到就判未达成，严禁编造或用自己的话概括。""";

    /**
     * 二阶段：对**未达成**的条件用**正文**复核。
     *
     * 一阶段只见剧情摘要与三账本状态，可能遗漏动作细节；
     * 二阶段直接回查正文，使已发生细节仍有机会提供可定位证据。
     *
     * 门槛不变：evidence 仍必须是所填章号那一章的正文中逐字存在的连续原文，
     * 用的是同一套 {@link EvidenceMatch} 归一化比对。放宽的只是"去哪找证据"，不是"要不要证据"。
     *
     * 只对未达成的条件复核（达成的无需重验），一次批量调用。
     * 任何异常/输出不齐一律保留一阶段结论（fail-soft）。
     *
     * @param chapterTextByNo 章号 → 正文（复核文本源）
     * @param promptSink      实际使用的 prompt 回写容器（供复盘），可为 null
     * @return 原地更新后的结果列表（未改判时与入参相同）
     */
    public List<StageBlueprintEntity.ExitConditionResult> recheckAgainstChapterText(
            StoryVO.Module module,
            StageBlueprintEntity stage,
            List<StageBlueprintEntity.ExitConditionResult> firstPass,
            Map<Integer, String> chapterTextByNo,
            Map<String, String> promptSink) {
        if (firstPass == null || firstPass.isEmpty()
                || chapterTextByNo == null || chapterTextByNo.isEmpty() || stage == null) {
            return firstPass;
        }
        List<StageBlueprintEntity.ExitConditionResult> unmet = new ArrayList<>();
        for (StageBlueprintEntity.ExitConditionResult result : firstPass) {
            if (result != null && !Boolean.TRUE.equals(result.getMet())) {
                unmet.add(result);
            }
        }
        if (unmet.isEmpty()) {
            return firstPass;
        }
        try {
            String userPrompt = buildRecheckPrompt(unmet, chapterTextByNo);
            if (promptSink != null) {
                promptSink.put("recheck-system", RECHECK_SYSTEM_PROMPT);
                promptSink.put("recheck-user", userPrompt);
            }
            String raw = llmGateway.complete(module, LlmCall.builder()
                    .systemPrompt(RECHECK_SYSTEM_PROMPT)
                    .userPrompt(userPrompt)
                    .label("exit-recheck-第" + stage.getStageNo() + "阶段")
                    .scene(ModelScene.STAGE_EXIT_REVIEW)
                    .build());
            ExitReviewOutput output = JsonParseFallback.parse(raw, this::readOutput);
            if (output == null || output.getResults() == null
                    || output.getResults().size() != unmet.size()) {
                log.warn("阶段{}正文复核输出无法解析或条数不齐（期望 {} 条），保留一阶段结论",
                        stage.getStageNo(), unmet.size());
                return firstPass;
            }
            // 正文按章预归一化一次，与一阶段同口径（单章内连续原文）
            Map<Integer, String> normalizedByChapter = new HashMap<>();
            for (Map.Entry<Integer, String> entry : chapterTextByNo.entrySet()) {
                normalizedByChapter.put(entry.getKey(), EvidenceMatch.normalize(entry.getValue()));
            }
            int recovered = 0;
            for (int i = 0; i < unmet.size(); i++) {
                StageBlueprintEntity.ExitConditionResult model = output.getResults().get(i);
                if (model == null || !Boolean.TRUE.equals(model.getMet())) {
                    continue;
                }
                Integer chapterNo = model.getChapterNo();
                if (chapterNo == null || !normalizedByChapter.containsKey(chapterNo)) {
                    continue;
                }
                String evidence = EvidenceMatch.truncate(
                        StringUtils.trimToEmpty(model.getEvidence()), REVIEW_EVIDENCE_MAX_LENGTH);
                if (evidence.isEmpty()
                        || !EvidenceMatch.contained(evidence, normalizedByChapter.get(chapterNo))) {
                    continue;
                }
                // 改判：条件原文以机械回填的为准（不信任模型回显），只取它的判定与证据
                StageBlueprintEntity.ExitConditionResult target = unmet.get(i);
                target.setMet(true);
                target.setChapterNo(chapterNo);
                target.setEvidence(evidence);
                target.setNote("一阶段（摘要）判未达成，**正文复核通过**："
                        + "摘要是正文的压缩，未覆盖该细节，证据在正文中");
                target.setMetAtoms(target.getTotalAtoms());
                recovered++;
            }
            if (recovered > 0) {
                log.info("阶段{}正文复核：{} / {} 条从「未达成」改判为达成（摘要粒度不足，证据在正文）",
                        stage.getStageNo(), recovered, unmet.size());
            } else {
                log.info("阶段{}正文复核：{} 条仍全部未达成（内容确实没写到，非核验口径问题）",
                        stage.getStageNo(), unmet.size());
            }
            return firstPass;
        } catch (Exception e) {
            LlmErrorClassifier.rethrowControlSignal(e);
            log.warn("阶段{}正文复核异常，保留一阶段结论：{}", stage.getStageNo(), e.getMessage());
            return firstPass;
        }
    }

    private String buildRecheckPrompt(List<StageBlueprintEntity.ExitConditionResult> unmet,
                                      Map<Integer, String> chapterTextByNo) {
        StringBuilder sb = new StringBuilder();
        sb.append("以下条件在第一次核验（依据**章节摘要**）中被判为未达成。")
                .append("但摘要只记录剧情主干、可能遗漏正文里的细节描写，所以现在给你**正文**重新判定。")
                .append("\n\n【待复核条件】");
        for (int i = 0; i < unmet.size(); i++) {
            sb.append("\n").append(i + 1).append(". ").append(unmet.get(i).getCondition());
        }
        sb.append("\n\n【判定要求】")
                .append("\n1. 逐条判定，**顺序与上面完全一致**，条数必须等于 ").append(unmet.size()).append("；")
                .append("\n2. met=true 时必须给出证据：chapterNo 填证据所在章号，")
                .append("evidence 为该章**正文中逐字存在的一段连续原文**（≤80 字；引号与标点允许与原文不同）；")
                .append("\n3. **找不到逐字证据就如实判 met=false**——严禁编造引文，")
                .append("严禁用自己的话概括正文（概括出来的文字在正文里找不到，会被机械校验拒收）；")
                .append("\n4. note 简述判定依据；")
                .append("\n5. 只依据下方正文判定，不要依据常识或推测补足情节。")
                .append("\n\n【正文】");
        long totalChars = 0;
        for (String text : chapterTextByNo.values()) {
            if (text != null) {
                totalChars += text.length();
            }
        }
        if (totalChars <= MAX_RECHECK_PROSE_CHARS) {
            chapterTextByNo.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> sb.append("\n\n=== 第 ").append(entry.getKey()).append(" 章 ===\n")
                            .append(entry.getValue()));
        } else {
            sb.append(selectRelevantProse(unmet, chapterTextByNo, MAX_RECHECK_PROSE_CHARS));
        }
        sb.append("\n\n请严格按照以下 JSON 格式输出：\n").append(CONVERTER.getFormat());
        return sb.toString();
    }

    /**
     * 超长阶段的正文片段召回：按未达成条件提取关键词，对段落打分并保留命中段落及其前后 1 段上下文，
     * 按章号与段落顺序截断到预算内（至少优先保留阶段末章高分片段）。
     */
    static String selectRelevantProse(List<StageBlueprintEntity.ExitConditionResult> unmet,
                                      Map<Integer, String> chapterTextByNo,
                                      int maxChars) {
        java.util.LinkedHashSet<String> keywords = extractKeywords(unmet);
        List<Map.Entry<Integer, String>> sortedChapters = chapterTextByNo.entrySet().stream()
                .filter(e -> e.getKey() != null && StringUtils.isNotBlank(e.getValue()))
                .sorted(Map.Entry.comparingByKey())
                .toList();
        if (sortedChapters.isEmpty()) {
            return "";
        }
        int lastChapterNo = sortedChapters.get(sortedChapters.size() - 1).getKey();

        record ParaSlice(int chapterNo, int paraIdx, int score, String text) { }
        record ChapterBlocks(int chapterNo, String[] paras, java.util.TreeSet<Integer> keptIndices) { }

        List<ParaSlice> candidates = new ArrayList<>();
        Map<Integer, ChapterBlocks> byChapter = new java.util.LinkedHashMap<>();
        for (Map.Entry<Integer, String> entry : sortedChapters) {
            int chNo = entry.getKey();
            String[] paras = entry.getValue().split("\\R+");
            byChapter.put(chNo, new ChapterBlocks(chNo, paras, new java.util.TreeSet<>()));
            for (int i = 0; i < paras.length; i++) {
                String p = paras[i].trim();
                if (p.isEmpty()) {
                    continue;
                }
                int score = scoreParagraph(p, keywords);
                if (chNo == lastChapterNo) {
                    score = score * 2 + 1;
                }
                candidates.add(new ParaSlice(chNo, i, score, p));
            }
        }
        candidates.sort((a, b) -> {
            int cmp = Integer.compare(b.score(), a.score());
            if (cmp != 0) return cmp;
            return Integer.compare(b.chapterNo(), a.chapterNo());
        });

        int remaining = Math.max(200, maxChars);
        for (ParaSlice slice : candidates) {
            ChapterBlocks blocks = byChapter.get(slice.chapterNo());
            int from = Math.max(0, slice.paraIdx() - 1);
            int to = Math.min(blocks.paras().length - 1, slice.paraIdx() + 1);
            for (int idx = from; idx <= to; idx++) {
                String para = blocks.paras()[idx].trim();
                if (para.isEmpty() || blocks.keptIndices().contains(idx)) {
                    continue;
                }
                int cost = para.length() + 12;
                if (cost > remaining) {
                    continue;
                }
                blocks.keptIndices().add(idx);
                remaining -= cost;
            }
            if (remaining <= 80) {
                break;
            }
        }

        StringBuilder out = new StringBuilder();
        for (ChapterBlocks blocks : byChapter.values()) {
            if (blocks.keptIndices().isEmpty()) {
                continue;
            }
            StringBuilder chSb = new StringBuilder();
            chSb.append("\n\n=== 第 ").append(blocks.chapterNo()).append(" 章 ===\n");
            int prevIdx = -1;
            for (int idx : blocks.keptIndices()) {
                if (prevIdx >= 0 && idx > prevIdx + 1) {
                    chSb.append("\n……\n");
                }
                chSb.append(blocks.paras()[idx].trim()).append("\n");
                prevIdx = idx;
            }
            if (out.length() + chSb.length() <= maxChars) {
                out.append(chSb);
            } else {
                int avail = maxChars - out.length();
                if (avail > 40) {
                    out.append(chSb, 0, avail);
                }
                break;
            }
        }
        return out.toString();
    }

    private static java.util.LinkedHashSet<String> extractKeywords(
            List<StageBlueprintEntity.ExitConditionResult> unmet) {
        java.util.LinkedHashSet<String> tokens = new java.util.LinkedHashSet<>();
        for (StageBlueprintEntity.ExitConditionResult result : unmet) {
            if (result == null || StringUtils.isBlank(result.getCondition())) {
                continue;
            }
            String norm = EvidenceMatch.normalize(result.getCondition());
            if (norm.length() <= 2) {
                if (!norm.isEmpty()) tokens.add(norm);
                continue;
            }
            for (int i = 0; i + 2 <= norm.length(); i++) {
                tokens.add(norm.substring(i, i + 2));
                if (i + 3 <= norm.length()) {
                    tokens.add(norm.substring(i, i + 3));
                }
            }
        }
        return tokens;
    }

    private static int scoreParagraph(String para, java.util.Set<String> keywords) {
        if (keywords.isEmpty()) {
            return 0;
        }
        String norm = EvidenceMatch.normalize(para);
        int hits = 0;
        for (String kw : keywords) {
            if (norm.contains(kw)) {
                hits++;
            }
        }
        return hits;
    }

    private ExitReviewOutput readOutput(String raw) {
        try {
            return CONVERTER.convert(raw);
        } catch (Exception e) {
            // 抛非受检异常交给 JsonParseFallback 按"解析失败"语义降级（JsonRepair 后重解）
            throw new IllegalArgumentException(e);
        }
    }

    /** 多态核验输出载体：区分 MET / REFUTED / UNKNOWN / CONFLICT */
    public record PolymorphicReviewResult(
            List<StageDecision.ConditionEvaluation> evaluations,
            List<StageBlueprintEntity.ExitConditionResult> legacyResults,
            boolean serviceUnavailable) {
    }

    /** 卷出口观察核验结果 */
    public record VolumeReviewResult(
            List<VolumeBlueprintEntity.ExitConditionResult> legacyResults,
            List<StageDecision.ConditionEvaluation> evaluations,
            boolean serviceUnavailable) {
    }

    private static final BeanOutputConverter<PolymorphicReviewOutput> POLY_CONVERTER = new BeanOutputConverter<>(
            PolymorphicReviewOutput.class,
            JsonMapper.builder()
                    .enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
                    .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS)
                    .enable(JsonReadFeature.ALLOW_TRAILING_COMMA)
                    .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .build());

    private static final String POLYMORPHIC_SYSTEM_PROMPT = """
            你是小说流水线的多态证据审计员，负责核验目标条件当前属于 MET（已证实）、REFUTED（有明确反证）、UNKNOWN（证据不足/未提及）或 CONFLICT（正反证据冲突）。
            1. 未出现某句预期台词或章节未提及该事，一律判 UNKNOWN，绝不能因此判为 REFUTED。
            2. 判 MET 时必须给出正文中逐字存在的支持引文 evidence（≤80字）。
            3. 判 REFUTED 时必须给出正文中明确否定原前提的反证引文 counterEvidence（≤80字）。
            4. 判 CONFLICT 时必须同时给出支持引文与反证引文。
            5. 逐项按输入顺序返回相同的 conditionId，复合条件的各分句重复该编号。信念、传言和单方意愿不能替代客观结果。
            6. 宁严勿松，只依据给定文本判定，禁止编造。""";

    /**
     * 多态核验目标条件：复用 STAGE_EXIT_REVIEW 路由与独立解析器，按原子分句校验证据与 UTF-16 偏移，
     * 绝不因异常或条数不齐默认为 MET 或 REFUTED。
     */
    public PolymorphicReviewResult reviewPolymorphic(StoryVO.Module module,
                                                     StageObjective objective,
                                                     List<ChapterSummaryEntity> summaries,
                                                     Map<Integer, String> chapterTextByNo,
                                                     Map<String, String> promptSink) {
        if (objective == null || objective.conditions() == null || objective.conditions().isEmpty()) {
            return new PolymorphicReviewResult(List.of(), List.of(), false);
        }
        List<StageObjective.ConditionSpec> specs = objective.conditions();
        List<String> descriptions = specs.stream()
                .map(s -> StringUtils.defaultString(s.description()))
                .toList();
        AtomPlan plan = planAtoms(descriptions);

        Map<Integer, ChapterSummaryEntity> summaryMap = indexSummariesByChapter(summaries, objective);
        Map<Integer, String> rawSourceByChapter = new java.util.TreeMap<>();
        Map<Integer, EvidenceRef.SourceType> sourceTypeByChapter = new HashMap<>();
        if (chapterTextByNo != null) {
            for (Map.Entry<Integer, String> entry : chapterTextByNo.entrySet()) {
                if (entry.getKey() != null && StringUtils.isNotBlank(entry.getValue())
                        && inObjectiveWindow(entry.getKey(), objective)) {
                    rawSourceByChapter.put(entry.getKey(), entry.getValue());
                    sourceTypeByChapter.put(entry.getKey(), EvidenceRef.SourceType.MANUSCRIPT);
                }
            }
        }
        for (Map.Entry<Integer, ChapterSummaryEntity> entry : summaryMap.entrySet()) {
            if (!rawSourceByChapter.containsKey(entry.getKey())) {
                String mem = chapterMemoryText(entry.getValue());
                if (StringUtils.isNotBlank(mem)) {
                    rawSourceByChapter.put(entry.getKey(), mem);
                    sourceTypeByChapter.put(entry.getKey(), EvidenceRef.SourceType.SUMMARY_MEMORY);
                }
            }
        }

        if (module == null || rawSourceByChapter.isEmpty()) {
            return unavailablePolymorphicResult(specs, "证据核验跳过：缺少模型配置或章节文本");
        }

        try {
            String baseUserPrompt = buildPolymorphicPrompt(objective, specs, plan, rawSourceByChapter);
            if (promptSink != null) {
                promptSink.put("poly-system", POLYMORPHIC_SYSTEM_PROMPT);
                promptSink.put("poly-user", baseUserPrompt);
            }
            String failureReason = "核验输出无法解析或条数不齐";
            String retryHint = null;
            for (int attempt = 1; attempt <= 2; attempt++) {
                String prompt = retryHint == null ? baseUserPrompt : baseUserPrompt + "\n\n【格式纠偏重试】\n" + retryHint;
                String raw = llmGateway.complete(module, LlmCall.builder()
                        .systemPrompt(POLYMORPHIC_SYSTEM_PROMPT)
                        .userPrompt(prompt)
                        .label("poly-exit-review-" + StringUtils.defaultString(objective.objectiveId())
                                + (attempt > 1 ? "-retry" : ""))
                        .scene(ModelScene.STAGE_EXIT_REVIEW)
                        .build());
                PolymorphicReviewOutput output = JsonParseFallback.parse(raw, this::readPolymorphicOutput);
                if (output == null || output.getResults() == null || output.getResults().size() != plan.atoms.size()) {
                    String actualDesc = output == null ? "JSON解析返回null"
                            : (output.getResults() == null ? "results字段为null" : "实际返回" + output.getResults().size() + "条");
                    log.warn("多态条件核验第 {}/2 次输出格式/条数不齐（期望 {} 条，{}，rawLen={}，preview={}）",
                            attempt, plan.atoms.size(), actualDesc,
                            raw == null ? 0 : raw.length(), previewForLog(raw));
                    failureReason = "核验输出无法解析或条数不齐";
                    retryHint = "你上一次输出不合要求（" + actualDesc + "，期望严格 " + plan.atoms.size()
                            + " 条）。严禁按 conditionId 合并多个分句，请严格按编号 1.." + plan.atoms.size()
                            + " 逐条输出 JSON 对象，chapterNo/counterChapterNo 必须为纯整数或 null，不要输出 Markdown。";
                    continue;
                }
                String idMismatch = findConditionIdMismatch(specs, plan, output.getResults());
                if (idMismatch != null) {
                    log.warn("多态条件核验第 {}/2 次条件编号不匹配（{}，rawLen={}，preview={}）",
                            attempt, idMismatch, raw == null ? 0 : raw.length(), previewForLog(raw));
                    failureReason = "核验条件编号与输入顺序不匹配";
                    retryHint = "你上一次输出的 conditionId 与输入顺序不一致（" + idMismatch
                            + "）。请严格按【待核验条目】顺序逐条返回不含方括号的原始 conditionId，共 " + plan.atoms.size() + " 条。";
                    continue;
                }
                return alignPolymorphic(specs, plan, output.getResults(), rawSourceByChapter, sourceTypeByChapter, summaryMap);
            }
            log.warn("多态条件核验 2 次尝试均未通过结构校验（期望 {} 条），降级为 UNKNOWN：{}",
                    plan.atoms.size(), failureReason);
            return unavailablePolymorphicResult(specs, failureReason);
        } catch (Exception e) {
            LlmErrorClassifier.rethrowControlSignal(e);
            log.warn("多态条件核验异常（fail-soft 记 UNKNOWN），objective={}: {}",
                    objective.objectiveId(), e.getMessage());
            return unavailablePolymorphicResult(specs, "核验服务异常：" + e.getMessage());
        }
    }

    /**
     * 零额外调用把既有 StageExitReview 布尔结果确定性转为多态评估：
     * {@code met=true} → {@code MET}（带 EvidenceRef），{@code met=false} 或 null → {@code UNKNOWN}（绝不误判为 REFUTED）。
     */
    public static List<StageDecision.ConditionEvaluation> fromLegacyResults(
            StageObjective objective,
            List<StageBlueprintEntity.ExitConditionResult> legacyResults,
            List<ChapterSummaryEntity> summaries) {
        if (objective == null || objective.conditions() == null || objective.conditions().isEmpty()) {
            return List.of();
        }
        Map<Integer, ChapterSummaryEntity> summaryByChapter = new HashMap<>();
        if (summaries != null) {
            for (ChapterSummaryEntity s : summaries) {
                if (s != null && s.getChapterNo() != null) {
                    summaryByChapter.put(s.getChapterNo(), s);
                }
            }
        }
        List<StageDecision.ConditionEvaluation> evals = new ArrayList<>(objective.conditions().size());
        int legacySize = legacyResults == null ? 0 : legacyResults.size();
        boolean[] used = new boolean[legacySize];
        for (int i = 0; i < objective.conditions().size(); i++) {
            StageObjective.ConditionSpec spec = objective.conditions().get(i);
            StageBlueprintEntity.ExitConditionResult legacy = matchLegacyResult(spec, i, legacyResults, used);
            if (legacy != null && Boolean.TRUE.equals(legacy.getMet())) {
                List<EvidenceRef> refs = List.of();
                if (legacy.getChapterNo() != null && StringUtils.isNotBlank(legacy.getEvidence())) {
                    ChapterSummaryEntity s = summaryByChapter.get(legacy.getChapterNo());
                    refs = List.of(new EvidenceRef(
                            legacy.getChapterNo(),
                            s == null ? null : s.getManuscriptHash(),
                            EvidenceRef.SourceType.SUMMARY_MEMORY,
                            "legacy-exit-review",
                            null,
                            null,
                            legacy.getEvidence(),
                            "EXPLICIT_NARRATION",
                            spec.scope()));
                }
                evals.add(new StageDecision.ConditionEvaluation(
                        spec.conditionId(), spec.revision(), spec.description(), spec.kind(),
                        ConditionVerdict.MET, refs, legacy.getNote(),
                        legacy.getMetAtoms(), legacy.getTotalAtoms()));
            } else {
                String reason = legacy == null ? "尚未核验" : StringUtils.defaultIfBlank(legacy.getNote(), "未提供充分支持证据");
                evals.add(new StageDecision.ConditionEvaluation(
                        spec.conditionId(), spec.revision(), spec.description(), spec.kind(),
                        ConditionVerdict.UNKNOWN, List.of(), reason,
                        legacy == null ? null : legacy.getMetAtoms(),
                        legacy == null ? null : legacy.getTotalAtoms()));
            }
        }
        return evals;
    }

    private static StageBlueprintEntity.ExitConditionResult matchLegacyResult(
            StageObjective.ConditionSpec spec,
            int index,
            List<StageBlueprintEntity.ExitConditionResult> legacyResults,
            boolean[] used) {
        if (legacyResults == null || legacyResults.isEmpty()) {
            return null;
        }
        String targetDesc = spec == null || spec.description() == null ? null : spec.description().trim();
        if (StringUtils.isNotBlank(targetDesc)) {
            for (int j = 0; j < legacyResults.size(); j++) {
                if (used[j]) {
                    continue;
                }
                StageBlueprintEntity.ExitConditionResult candidate = legacyResults.get(j);
                if (candidate != null && candidate.getCondition() != null
                        && candidate.getCondition().trim().equals(targetDesc)) {
                    used[j] = true;
                    return candidate;
                }
            }
        }
        if (index < legacyResults.size() && !used[index]) {
            used[index] = true;
            return legacyResults.get(index);
        }
        return null;
    }

    /** 卷末出口观察核验：复用多态核验管道，产出现有 VolumeBlueprintEntity.ExitConditionResult 与多态评估。 */
    public VolumeReviewResult reviewVolumeExitConditions(StoryVO.Module module,
                                                           VolumeBlueprintEntity volume,
                                                           List<ChapterSummaryEntity> summaries,
                                                           Map<Integer, String> chapterTextByNo,
                                                           Map<String, String> promptSink) {
        if (volume == null || volume.getVolumeExitConditions() == null || volume.getVolumeExitConditions().isEmpty()) {
            return new VolumeReviewResult(List.of(), List.of(), false);
        }
        StageObjective objective = StageObjective.fromLegacyVolume(volume);
        PolymorphicReviewResult poly = reviewPolymorphic(module, objective, summaries, chapterTextByNo, promptSink);
        List<VolumeBlueprintEntity.ExitConditionResult> volumeResults = new ArrayList<>();
        for (StageBlueprintEntity.ExitConditionResult item : poly.legacyResults()) {
            volumeResults.add(VolumeBlueprintEntity.ExitConditionResult.builder()
                    .condition(item.getCondition())
                    .met(item.getMet())
                    .evidence(item.getEvidence())
                    .note(item.getNote())
                    .build());
        }
        return new VolumeReviewResult(volumeResults, poly.evaluations(), poly.serviceUnavailable());
    }

    private PolymorphicReviewResult alignPolymorphic(
            List<StageObjective.ConditionSpec> specs,
            AtomPlan plan,
            List<PolymorphicAtomItem> items,
            Map<Integer, String> rawSourceByChapter,
            Map<Integer, EvidenceRef.SourceType> sourceTypeByChapter,
            Map<Integer, ChapterSummaryEntity> summaryMap) {
        int atomCount = plan.atoms.size();
        ConditionVerdict[] atomVerdicts = new ConditionVerdict[atomCount];
        List<List<EvidenceRef>> atomRefs = new ArrayList<>(atomCount);
        String[] atomNotes = new String[atomCount];

        Map<Integer, String> normalizedByChapter = new HashMap<>();
        for (Map.Entry<Integer, String> entry : rawSourceByChapter.entrySet()) {
            normalizedByChapter.put(entry.getKey(), EvidenceMatch.normalize(entry.getValue()));
        }

        for (int i = 0; i < atomCount; i++) {
            PolymorphicAtomItem item = items.get(i);
            ConditionVerdict rawVerdict = parseVerdict(item == null ? null : item.getVerdict());
            String note = item == null ? "模型未返回该条判定" : item.getReason();

            EvidenceRef supportRef = null;
            EvidenceRef counterRef = null;
            if (item != null && StringUtils.isNotBlank(item.getEvidence())) {
                supportRef = verifyAndLocateEvidence(
                        item.getChapterNo(), item.getEvidence(), "SUPPORT",
                        rawSourceByChapter, normalizedByChapter, sourceTypeByChapter, summaryMap);
            }
            if (item != null && StringUtils.isNotBlank(item.getCounterEvidence())) {
                Integer counterChapter = item.getCounterChapterNo() != null ? item.getCounterChapterNo() : item.getChapterNo();
                counterRef = verifyAndLocateEvidence(
                        counterChapter, item.getCounterEvidence(), "COUNTER",
                        rawSourceByChapter, normalizedByChapter, sourceTypeByChapter, summaryMap);
            }
            boolean hasValidSupport = supportRef != null;
            boolean hasValidCounter = counterRef != null;

            ConditionVerdict verified;
            List<EvidenceRef> selectedRefs;
            if (rawVerdict == ConditionVerdict.MET) {
                if (hasValidSupport) {
                    verified = ConditionVerdict.MET;
                    selectedRefs = List.of(supportRef);
                } else {
                    verified = ConditionVerdict.UNKNOWN;
                    selectedRefs = List.of();
                    note = "支持证据校验失败（非正文逐字子串），降级 UNKNOWN";
                }
            } else if (rawVerdict == ConditionVerdict.REFUTED) {
                if (hasValidCounter) {
                    verified = ConditionVerdict.REFUTED;
                    selectedRefs = List.of(counterRef);
                } else {
                    verified = ConditionVerdict.UNKNOWN;
                    selectedRefs = List.of();
                    note = "反证引文校验失败（非正文逐字子串），降级 UNKNOWN";
                }
            } else if (rawVerdict == ConditionVerdict.CONFLICT) {
                if (hasValidSupport && hasValidCounter) {
                    verified = ConditionVerdict.CONFLICT;
                    selectedRefs = List.of(supportRef, counterRef);
                } else if (hasValidSupport) {
                    verified = ConditionVerdict.MET;
                    selectedRefs = List.of(supportRef);
                } else if (hasValidCounter) {
                    verified = ConditionVerdict.REFUTED;
                    selectedRefs = List.of(counterRef);
                } else {
                    verified = ConditionVerdict.UNKNOWN;
                    selectedRefs = List.of();
                    note = "正反引文均校验失败，降级 UNKNOWN";
                }
            } else {
                verified = ConditionVerdict.UNKNOWN;
                selectedRefs = List.of();
            }
            atomVerdicts[i] = verified;
            atomRefs.add(selectedRefs);
            atomNotes[i] = note;
        }

        List<StageDecision.ConditionEvaluation> evals = new ArrayList<>(specs.size());
        List<StageBlueprintEntity.ExitConditionResult> legacy = new ArrayList<>(specs.size());
        for (int ci = 0; ci < specs.size(); ci++) {
            StageObjective.ConditionSpec spec = specs.get(ci);
            int[] range = plan.ranges.get(ci);
            int total = range[1] - range[0] + 1;
            int metCount = 0;
            boolean hasConflict = false;
            boolean hasRefuted = false;
            List<EvidenceRef> combinedRefs = new ArrayList<>();
            String firstGapNote = null;
            for (int i = range[0]; i <= range[1]; i++) {
                combinedRefs.addAll(atomRefs.get(i));
                if (atomVerdicts[i] == ConditionVerdict.MET) {
                    metCount++;
                } else if (atomVerdicts[i] == ConditionVerdict.CONFLICT) {
                    hasConflict = true;
                    if (firstGapNote == null) firstGapNote = atomNotes[i];
                } else if (atomVerdicts[i] == ConditionVerdict.REFUTED) {
                    hasRefuted = true;
                    if (firstGapNote == null) firstGapNote = atomNotes[i];
                } else if (firstGapNote == null) {
                    firstGapNote = atomNotes[i];
                }
            }
            ConditionVerdict aggregated = hasConflict ? ConditionVerdict.CONFLICT
                    : (hasRefuted ? ConditionVerdict.REFUTED
                    : (metCount == total ? ConditionVerdict.MET : ConditionVerdict.UNKNOWN));
            String note = aggregated == ConditionVerdict.MET ? null : firstGapNote;
            evals.add(new StageDecision.ConditionEvaluation(
                    spec.conditionId(), spec.revision(), spec.description(), spec.kind(),
                    aggregated, combinedRefs, note, metCount, total));

            boolean metBool = aggregated == ConditionVerdict.MET;
            EvidenceRef firstRef = combinedRefs.isEmpty() ? null : combinedRefs.get(0);
            legacy.add(new StageBlueprintEntity.ExitConditionResult(
                    spec.description(),
                    metBool,
                    metBool && firstRef != null ? firstRef.chapterNo() : null,
                    metBool && firstRef != null ? firstRef.quote() : null,
                    note,
                    metCount,
                    total));
        }
        return new PolymorphicReviewResult(evals, legacy, false);
    }

    private EvidenceRef verifyAndLocateEvidence(Integer chapterNo,
                                                String rawEvidence,
                                                String scopeTag,
                                                Map<Integer, String> rawSourceByChapter,
                                                Map<Integer, String> normalizedByChapter,
                                                Map<Integer, EvidenceRef.SourceType> sourceTypeByChapter,
                                                Map<Integer, ChapterSummaryEntity> summaryMap) {
        if (chapterNo == null || !normalizedByChapter.containsKey(chapterNo)) {
            return null;
        }
        String evidence = EvidenceMatch.truncate(StringUtils.trimToEmpty(rawEvidence), REVIEW_EVIDENCE_MAX_LENGTH);
        if (evidence.isEmpty() || !EvidenceMatch.contained(evidence, normalizedByChapter.get(chapterNo))) {
            return null;
        }
        String rawText = rawSourceByChapter.get(chapterNo);
        int start = rawText == null ? -1 : rawText.indexOf(evidence);
        Integer startObj = start >= 0 ? start : null;
        Integer endObj = start >= 0 ? start + evidence.length() : null;
        ChapterSummaryEntity summary = summaryMap.get(chapterNo);
        return new EvidenceRef(
                chapterNo,
                summary == null ? null : summary.getManuscriptHash(),
                sourceTypeByChapter.getOrDefault(chapterNo, EvidenceRef.SourceType.SUMMARY_MEMORY),
                "poly-exit-review",
                startObj,
                endObj,
                evidence,
                "EXPLICIT_NARRATION",
                scopeTag);
    }

    private String buildPolymorphicPrompt(StageObjective objective,
                                          List<StageObjective.ConditionSpec> specs,
                                          AtomPlan plan,
                                          Map<Integer, String> rawSourceByChapter) {
        StringBuilder sb = new StringBuilder();
        sb.append("请对照以下章节内容，以四态结论（MET / REFUTED / UNKNOWN / CONFLICT）核验目标（")
                .append(StringUtils.defaultString(objective.objectiveId()))
                .append("，核心问题：").append(StringUtils.defaultString(objective.question()))
                .append("）的各条条件。")
                .append("\n规则：")
                .append("\n1. results 数组必须与下方【待核验条目】按编号 1..").append(plan.atoms.size())
                .append(" 逐条一一对应，条数必须严格等于 ").append(plan.atoms.size())
                .append("；复合条件已拆成多个同 conditionId 的原子分句，每个分句必须单独输出一条对象，严禁合并相同 conditionId；")
                .append("\n2. conditionId 填下方方括号内的原始编号（不含方括号，如 C1），verdict 只能为 MET / REFUTED / UNKNOWN / CONFLICT；")
                .append("\n3. chapterNo 与 counterChapterNo 必须填纯阿拉伯整数或 null（严禁写“第5章”等字符串）；")
                .append("\n4. evidence / counterEvidence 必须为对应章节文本内的连续逐字原文（≤80 字），找不到则判 UNKNOWN 并填 null；")
                .append("\n5. 不要输出 Markdown 代码块，不要输出额外解释；示例仅为 JSON 格式示范。")
                .append("\n\n【待核验条目】（共 ").append(plan.atoms.size()).append(" 条）");
        int no = 0;
        for (int ci = 0; ci < specs.size(); ci++) {
            int[] range = plan.ranges.get(ci);
            int total = range[1] - range[0] + 1;
            for (int i = range[0]; i <= range[1]; i++) {
                no++;
                sb.append("\n").append(no).append(". [")
                        .append(specs.get(ci).conditionId()).append("] ")
                        .append(plan.atoms.get(i));
                if (total > 1) {
                    sb.append("　←　原条件「").append(StringUtils.defaultString(specs.get(ci).description()))
                            .append("」的第 ").append(i - range[0] + 1).append("/").append(total).append(" 个分句");
                }
            }
        }
        sb.append("\n\n【可核验章节文本】");
        var ordered = new java.util.TreeMap<>(rawSourceByChapter);
        long size = ordered.values().stream().mapToLong(text -> text.length() + 32L).sum();
        if (size <= MAX_RECHECK_PROSE_CHARS) {
            ordered.forEach((chapter, text) -> sb.append("\n\n=== 第 ").append(chapter).append(" 章 ===\n").append(text));
        } else {
            // 先为最新一章的结尾预留空间，其余预算按条件召回早章证据，不能从开篇顺序截断。
            var last = ordered.pollLastEntry();
            String tail = StringUtils.right(last.getValue(), MAX_RECHECK_PROSE_CHARS / 3);
            if (last.getValue().length() > tail.length()) {
                ordered.put(last.getKey(), last.getValue().substring(0, last.getValue().length() - tail.length()));
            }
            var clues = specs.stream().map(s -> new StageBlueprintEntity.ExitConditionResult(
                    s.description(), false, null, null, null)).toList();
            int budget = MAX_RECHECK_PROSE_CHARS - tail.length() - 48;
            sb.append(StringUtils.left(selectRelevantProse(clues, ordered, budget), budget))
                    .append("\n\n=== 第 ").append(last.getKey()).append(" 章末尾 ===\n").append(tail);
        }
        sb.append("\n\n请严格按照以下 JSON 格式输出（results 必须严格包含 ").append(plan.atoms.size()).append(" 条）：\n")
                .append(POLY_CONVERTER.getFormat());
        sb.append("\n\n【输出示例】\n")
                .append("{\"results\":[")
                .append("{\"conditionId\":\"C1\",\"verdict\":\"MET\",\"chapterNo\":5,\"evidence\":\"示例连续原文\",\"counterChapterNo\":null,\"counterEvidence\":null,\"reason\":\"命中原文\"},")
                .append("{\"conditionId\":\"C2\",\"verdict\":\"UNKNOWN\",\"chapterNo\":null,\"evidence\":null,\"counterChapterNo\":null,\"counterEvidence\":null,\"reason\":\"章节文本未提及\"}")
                .append("]}");
        return sb.toString();
    }

    private PolymorphicReviewResult unavailablePolymorphicResult(List<StageObjective.ConditionSpec> specs, String reason) {
        List<StageDecision.ConditionEvaluation> evals = new ArrayList<>(specs.size());
        List<StageBlueprintEntity.ExitConditionResult> legacy = new ArrayList<>(specs.size());
        for (StageObjective.ConditionSpec spec : specs) {
            evals.add(new StageDecision.ConditionEvaluation(
                    spec.conditionId(), spec.revision(), spec.description(), spec.kind(),
                    ConditionVerdict.UNKNOWN, List.of(), reason, 0, 1));
            legacy.add(new StageBlueprintEntity.ExitConditionResult(
                    spec.description(), false, null, null, reason, 0, 1));
        }
        return new PolymorphicReviewResult(evals, legacy, true);
    }

    private static Map<Integer, ChapterSummaryEntity> indexSummariesByChapter(
            List<ChapterSummaryEntity> summaries, StageObjective objective) {
        Map<Integer, ChapterSummaryEntity> map = new java.util.TreeMap<>();
        if (summaries == null) {
            return map;
        }
        for (ChapterSummaryEntity s : summaries) {
            if (s != null && s.getChapterNo() != null && inObjectiveWindow(s.getChapterNo(), objective)) {
                map.put(s.getChapterNo(), s);
            }
        }
        return map;
    }

    private static boolean inObjectiveWindow(int chapterNo, StageObjective objective) {
        if (objective == null || objective.boundary() == null) {
            return true;
        }
        Integer start = objective.boundary().windowStartChapter();
        Integer end = objective.boundary().windowEndChapter();
        if (start != null && chapterNo < start) {
            return false;
        }
        return end == null || chapterNo <= end;
    }

    private static ConditionVerdict parseVerdict(String raw) {
        if (StringUtils.isBlank(raw)) {
            return ConditionVerdict.UNKNOWN;
        }
        try {
            return ConditionVerdict.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return ConditionVerdict.UNKNOWN;
        }
    }

    private PolymorphicReviewOutput readPolymorphicOutput(String raw) {
        String trimmed = StringUtils.trimToEmpty(raw);
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            try {
                return POLY_CONVERTER.convert("{\"results\":" + trimmed + "}");
            } catch (Exception ignored) {
                // 回退标准转换路径
            }
        }
        try {
            return POLY_CONVERTER.convert(raw);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static String findConditionIdMismatch(List<StageObjective.ConditionSpec> specs,
                                                  AtomPlan plan,
                                                  List<PolymorphicAtomItem> items) {
        for (int ci = 0; ci < specs.size(); ci++) {
            String expected = normalizeConditionId(specs.get(ci).conditionId());
            int[] range = plan.ranges.get(ci);
            for (int i = range[0]; i <= range[1]; i++) {
                var atom = items.get(i);
                String actual = atom == null ? null : normalizeConditionId(atom.getConditionId());
                if (!java.util.Objects.equals(actual, expected)) {
                    return "index=" + i + ", expected=" + expected + ", actual=" + actual;
                }
            }
        }
        return null;
    }

    private static String normalizeConditionId(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        }
        return trimmed;
    }

    private static String previewForLog(String raw) {
        if (StringUtils.isBlank(raw)) {
            return "<empty>";
        }
        String compact = raw.replace('\r', ' ').replace('\n', ' ').trim();
        return compact.length() <= 200 ? compact : compact.substring(0, 200) + "...";
    }

    /** 核验输出载体：results 与退出条件逐一下标对齐 */
    @Data
    public static class ExitReviewOutput {
        private List<StageBlueprintEntity.ExitConditionResult> results;
    }

    @Data
    public static class PolymorphicReviewOutput {
        private List<PolymorphicAtomItem> results;
    }

    @Data
    public static class PolymorphicAtomItem {
        private String conditionId;
        private String verdict;
        private Integer chapterNo;
        private String evidence;
        private Integer counterChapterNo;
        private String counterEvidence;
        private String reason;
    }
}
