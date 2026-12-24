package cn.novel.yonren.domain.novel.service.armory.audit;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.model.entity.AuditResultEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterIssueEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.valobj.contract.ChapterContract;
import cn.novel.yonren.domain.novel.model.entity.StyleStatEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.plan.CausalVerdict;
import cn.novel.yonren.domain.novel.model.valobj.quality.DeliveryReview;
import cn.novel.yonren.domain.novel.model.valobj.quality.MechanismUsageReview;
import cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import static cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier.rethrowControlSignal;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier;
import cn.novel.yonren.domain.novel.service.armory.memory.ConsistencyIndexService;
import cn.novel.yonren.domain.novel.service.armory.plan.ScenePlanPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.DeliveryReviewPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.EvidenceMatch;
import cn.novel.yonren.types.enums.ModelScene;
import cn.novel.yonren.types.enums.ResponseCode;
import cn.novel.yonren.types.exception.AppException;
import cn.novel.yonren.types.utils.JsonParseFallback;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 章节审校服务：对单章正文做七维度审校，输出结构化 issue 列表。
 * 直连 LlmGateway 小参数调用，刻意不走 PromptBuilder/动态选择器——
 * 创作规则（反 AI 味、钩子技巧）对审校模型有害无益。
 * 审校是质量门：OFF 解析/修复均失败时抛 AppException；启用交付核验则返回 UNKNOWN 与可保全的七维结论，
 * 整体首审不可用显式标记 auditUnavailable（绝不把失败当成零问题通过）。
 * BLOCKING 仅限五类硬伤；事实矛盾还须核对正文与既定事实两处引文。证据不足降级 MINOR——
 * 防 severity 通胀稀释修订与质量债治理链路（程度问题混入 BLOCKING 的典型症状：
 * 修订反复不达标、债务同维度每章复发且永不核销）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChapterAuditService {

    /** 修订后计划事件完整性的复核维度；与旧 BLOCKING 分开，避免位置错配和误归因。 */
    public static final String PLAN_INTEGRITY_DIMENSION = "plan-integrity";
    private static final String EXPLANATION_CRITERION = "A5";
    private static final String DISCLOSURE_REVIEW =
            "\n【保密与实际发言核对】核对人物当场实际说出、写出或交给谁的内容，与事后‘我没有透露’‘始终守口如瓶’等自述分别记清。"
                    + "事后自述不能撤销已经发生的发言，不能把失言当作从未说过；是否听清、误解或只获部分信息要依据正文，不自行保证无人知晓。"
                    + "先区分口误/合法失言、明确改变策略、撒谎、自欺与客观叙述：有情节支撑的失言和明确改变策略可保留，"
                    + "人物对自己的否认可以是谎言或自欺，不因它不真实就删掉人物声口；只有叙述把已透露内容无依据抹回未透露，才报事实/连续性矛盾。"
                    + "报告须同时逐字引用实际发言与相冲突的事后客观陈述，明确说话者、接收者、被透露事项和先后关系；证据不足待核实。"
                    + "不按通用道德把人物改成诚实、善良或永不失误，不为保密强制新增惩罚或反应。";
    private static final String EXPLANATION_REVIEW =
            "A5 仅记录替读者抢先说破策略、或事后翻译已能读懂的动作、对白和结尾。"
                    + "evidence 引用多余解释，contextEvidence 引用同一稿件中交付同一信息的另一处短句。"
                    + "两处各逐字复制一段连续文字；对白中间插有叙述时，只取足以作证的一小段，不能跳过叙述拼接台词。"
                    + "若直述提供新取舍、推断、角色自欺、情绪余波或独特声口，保留。"
                    + "仅以 aesthetic/MINOR 报告，description 末尾标（A5）；删改须保住因果、视角和作者风格。";
    private static final String DIALOGUE_REVIEW =
            "\n【对白与交割核对】只在对白涉及具体请求、条件或交接时检查。核对谁在对谁说、接了前一句的哪项条件、谁付出什么、谁得到什么。"
                    + "涉及报价，先统一单位与基准，再核对让步方向、已确认条款与实际交割。把试探、拒绝和承诺按各自状态理解。"
                    + "例如收购方每付一枚，要求的件数从三件降为两件，是给供货方加价。若供货方争取更多报酬时反要求交两件半，且无合理动机，按 character/MINOR 记录让步方向异常，引用相邻两轮原话。"
                    + "成交条款与实际交割冲突时，按事实矛盾引用两处连续原句；有关系或策略依据的让步可保留。";
    private static final String ACTION_FEASIBILITY_REVIEW =
            "\n【动作可行性与持有人核对】涉及打斗、物件交接、位移或精细操作时，按「谁使什么、以何种方式、到哪里」复述核对。"
                    + "排查施事与受事错位、身体部位无因独立移动、双手已占满却凭空换手、跨越不存在距离、跨楼层/跨房间物理隔离却直接视觉细节描写或伸手交互（如人已上楼顶却直接递物给楼下桌边），"
                    + "以及限知视角下无人介绍却直呼陌生人姓名等字面或视角不成立问题；"
                    + "偶发修辞笔误或轻度顺滑问题记 continuity/MINOR，明确破坏持有人、空间隔离或因果连续性的物理矛盾再按事实/连续性硬伤引用原文双证报告。";

    private static final BeanOutputConverter<AuditResultEntity> CONVERTER =
            new BeanOutputConverter<>(AuditResultEntity.class,
                    JsonMapper.builder().enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS).build());

    /** 交付核验是授权协议：禁止重复键、尾随 JSON、类型强转及修复截断后补出的 PASS。 */
    private static final JsonMapper DELIVERY_MAPPER = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();

    // OFF 不在原协议里暗中要求新清单；本地 report 与 unavailable 也不属于模型输出。
    private record AuditIssuesOutput(List<ChapterIssueEntity> issues) { }
    private record MechanismUsageOutput(String status, String evidence, String reason) { }
    private record AuditIssuesWithMechanismOutput(List<ChapterIssueEntity> issues,
                                                  MechanismUsageOutput mechanismUsage) { }
    private record DeliveryAuditWithMechanismOutput(List<ChapterIssueEntity> issues,
                                                    List<CausalVerdict> deliveryChecks,
                                                    MechanismUsageOutput mechanismUsage) { }
    private static final JsonMapper ISSUE_MAPPER = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
            .enable(JsonReadFeature.ALLOW_TRAILING_COMMA)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();
    private static final String LEGACY_AUDIT_FORMAT = new BeanOutputConverter<>(AuditIssuesOutput.class).getFormat();
    private static final String LEGACY_AUDIT_WITH_MECHANISM_FORMAT =
            new BeanOutputConverter<>(AuditIssuesWithMechanismOutput.class).getFormat();
    private static final String DELIVERY_AUDIT_WITH_MECHANISM_FORMAT =
            new BeanOutputConverter<>(DeliveryAuditWithMechanismOutput.class).getFormat();

    private final LlmGateway llmGateway;

    /**
     * 对单章正文进行审校。
     *
     * @param storyVO      模型配置
     * @param item         本章计划
     * @param content      本章正文
     * @param ledgerPrompt 三账本渲染文本（可为 null）
     * @param foreshadowing 伏笔账文本（可为 null）
     * @param styleStat    当前风格统计（可为 null）
     * @param globalNo     全局章节号（仅用于日志）
     * @return 审校结果；解析/修复均失败时抛 AppException（质量门硬失败）
     */
    public AuditResultEntity audit(StoryVO storyVO,
                                   ChapterPlanItemEntity item,
                                   String content,
                                   String ledgerPrompt,
                                   String foreshadowing,
                                   StyleStatEntity styleStat,
                                   int globalNo) {
        return audit(storyVO, item, content, ledgerPrompt, foreshadowing, styleStat, globalNo, null);
    }

    /**
     * 带机械预警 guard 的重载：guard 为质量门机械层产出的加审提示块
     * （本章禁泄清单——LLM 判变相泄露；计划覆盖预警——低覆盖事件的加审线索），可为 null
     */
    public AuditResultEntity audit(StoryVO storyVO,
                                   ChapterPlanItemEntity item,
                                   String content,
                                   String ledgerPrompt,
                                   String foreshadowing,
                                   StyleStatEntity styleStat,
                                   int globalNo,
                                   String guard) {
        return audit(storyVO, item, content, ledgerPrompt, foreshadowing, styleStat, globalNo, guard, null);
    }

    /** 同一次七维首审附带固定计划交付清单；OFF 仍保持原解析与 AppException 语义。 */
    public AuditResultEntity audit(StoryVO storyVO,
                                   ChapterPlanItemEntity item,
                                   String content,
                                   String ledgerPrompt,
                                   String foreshadowing,
                                   StyleStatEntity styleStat,
                                   int globalNo,
                                   String guard,
                                   DeliveryReviewPolicy.Request deliveryRequest) {
        return audit(storyVO, item, content, ledgerPrompt, foreshadowing, styleStat, globalNo, guard,
                deliveryRequest, null);
    }

    public AuditResultEntity audit(StoryVO storyVO, ChapterPlanItemEntity item, String content,
                                   String ledgerPrompt, String foreshadowing, StyleStatEntity styleStat,
                                   int globalNo, String guard, DeliveryReviewPolicy.Request deliveryRequest,
                                   String authorFacts) {
        return auditWithEvidence(storyVO, item, content, ledgerPrompt, foreshadowing, styleStat, globalNo, guard,
                deliveryRequest, AuditEvidence.legacy(authorFacts, ledgerPrompt));
    }

    public AuditResultEntity auditWithEvidence(StoryVO storyVO, ChapterPlanItemEntity item, String content,
                                               String ledgerPrompt, String foreshadowing, StyleStatEntity styleStat,
                                               int globalNo, String guard, DeliveryReviewPolicy.Request deliveryRequest,
                                               AuditEvidence evidence) {
        if (deliveryRequest != null) {
            return auditWithDelivery(storyVO, item, content, ledgerPrompt, foreshadowing, styleStat,
                    globalNo, guard, deliveryRequest, evidence);
        }
        String prompt = buildPrompt(item, content, ledgerPrompt, foreshadowing, styleStat, globalNo, guard, null, evidence);
        String diagnostic = "";
        int attempts = 0;
        for (int attempt = 1; attempt <= 2; attempt++) {
            attempts = attempt;
            checkCancellation(null, null);
            try {
                // maxTokens/temperature 不再硬编码，由 scene-models 的 audit 场景配置驱动
                String raw = llmGateway.complete(storyVO.getModule(), LlmCall.builder()
                        .userPrompt(prompt)
                        .label("audit-第" + globalNo + "章")
                        .scene(ModelScene.CHAPTER_AUDIT)
                        .build());
                checkCancellation(null, null);

                AuditResultEntity result = JsonParseFallback.parseComplete(raw, json -> tryConvert(json, content, evidence));
                if (result != null) {
                    int issueCount = result.getIssues() == null ? 0 : result.getIssues().size();
                    log.info("章节审校完成，chapterNo: {}, issues: {}", globalNo, issueCount);
                    verifyEvidence(result, content, evidence, item, globalNo, null);
                    return result;
                }
                log.warn("章节审校第 {}/2 次输出无法解析，chapterNo: {}", attempt, globalNo);
                diagnostic = StringUtils.isBlank(raw) ? "模型返回空内容" : "缺少完整有效的 issues 数组";
                prompt += "\n上次输出未完成。请返回带有显式 issues 数组的完整 JSON 对象，每项给出严重度，没有问题时写空数组。";
            } catch (Exception e) {
                rethrowControlSignal(e);
                checkCancellation(null, null);
                log.warn("章节审校第 {}/2 次尝试异常，chapterNo: {}", attempt, globalNo, e);
                var kind = LlmErrorClassifier.classify(e);
                diagnostic = "调用异常 " + kind.name();
                if (!kind.isRetryable()) break;
            }
        }

        log.warn("章节审校彻底失败，chapterNo: {}", globalNo);
        throw new AuditUnavailable("第 " + globalNo + " 章审校彻底失败（尝试 " + attempts + " 次，" + diagnostic + "）");
    }

    /** 只标记首审调用或解析耗尽，供质量门区分技术不可用与真实冲突。 */
    public static final class AuditUnavailable extends AppException {
        public AuditUnavailable(String message) {
            super(ResponseCode.UN_ERROR.getCode(), message);
        }
    }

    private AuditResultEntity auditWithDelivery(StoryVO storyVO, ChapterPlanItemEntity item, String content,
                                                String ledgerPrompt, String foreshadowing, StyleStatEntity styleStat,
                                                int globalNo, String guard, DeliveryReviewPolicy.Request request,
                                                AuditEvidence evidence) {
        checkCancellation(request, null);
        if (!requestMatches(request, item, content, globalNo)) {
            AuditResultEntity unavailable = new AuditResultEntity();
            unavailable.setAuditUnavailable(true);
            unavailable.setDeliveryReview(DeliveryReviewPolicy.unavailable(request,
                    "DELIVERY_VERSION_MISMATCH: 首审正文或计划与冻结核验请求不一致"));
            return unavailable;
        }
        AuditResultEntity latestAudit = null;
        DeliveryReview review = DeliveryReviewPolicy.unavailable(request, "DELIVERY_UNAVAILABLE: 首审尚未完成");
        String diagnostic = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            // 取消/预算检查放在宽 catch 之外：一次性的取消回调也不能被降级吞掉。
            checkCancellation(request, null);
            String raw;
            try {
                raw = llmGateway.complete(storyVO.getModule(), LlmCall.builder()
                        .userPrompt(withRetryDiagnostic(buildPrompt(item, content, ledgerPrompt, foreshadowing,
                                styleStat, globalNo, guard, request, evidence), diagnostic))
                        .label("audit-第" + globalNo + "章")
                        .scene(ModelScene.CHAPTER_AUDIT)
                        .build());
            } catch (Exception failure) {
                rethrowControlSignal(failure);
                checkCancellation(request, null);
                diagnostic = failureDiagnostic("DELIVERY_AUDIT_UNAVAILABLE", failure);
                review = DeliveryReviewPolicy.unavailable(request, diagnostic);
                log.warn("交付首审第 {}/2 次调用异常，chapterNo: {}", attempt, globalNo, failure);
                if (!LlmErrorClassifier.classify(failure).isRetryable()) break;
                continue;
            }
            checkCancellation(request, null);
            try {
                JsonNode root = readStrictObject(raw);
                // 只有完整 JSON 内显式且有效的 issues 才是可保全的首审结果；缺字段不能默认 []。
                latestAudit = new AuditResultEntity(readIssues(root, "issues"));
                applyMechanismUsage(latestAudit, evidence, root.get("mechanismUsage"), content);
                List<CausalVerdict> checks = readDeliveryChecks(root);
                latestAudit.setDeliveryChecks(checks);
                review = DeliveryReviewPolicy.consume(request, checks);
                diagnostic = reviewDiagnostic(review);
            } catch (Exception invalid) {
                rethrowControlSignal(invalid);
                checkCancellation(request, null);
                diagnostic = failureDiagnostic("DELIVERY_AUDIT_PROTOCOL", invalid);
                review = DeliveryReviewPolicy.unavailable(request, diagnostic);
            }
            checkCancellation(request, null);
            if (!review.unknown()) {
                verifyEvidence(latestAudit, content, evidence, item, globalNo, review);
                latestAudit.setDeliveryReview(review);
                log.info("章节审校及交付核验完成，chapterNo: {}, issues: {}, delivery: {}",
                        globalNo, latestAudit.getIssues().size(), review.status());
                return latestAudit;
            }
            log.warn("交付首审第 {}/2 次未完成，chapterNo: {}，{}", attempt, globalNo, diagnostic);
        }
        checkCancellation(request, null);
        if (latestAudit == null) {
            latestAudit = new AuditResultEntity();
            latestAudit.setAuditUnavailable(true);
        } else {
            verifyEvidence(latestAudit, content, evidence, item, globalNo, review);
        }
        // UNKNOWN 不是空问题，更不是内容缺陷；保全最近有效七维结论，不借 JSON repair 授权通过。
        latestAudit.setDeliveryReview(review);
        return latestAudit;
    }

    private static boolean requestMatches(DeliveryReviewPolicy.Request request, ChapterPlanItemEntity item,
                                          String content, int globalNo) {
        // 稿件标题由调用方冻结，不从计划标题反推；正文按稿件落盘口径比较，不做宽松证据归一化。
        return request.manuscript().chapterNo() == globalNo
                && request.manuscript().content().equals(new ChapterManuscript(globalNo,
                        request.manuscript().title(), content).content())
                && request.contract().planHash().equals(DeliveryReviewPolicy.contract(item).planHash());
    }

    private static JsonNode readStrictObject(String raw) throws JsonProcessingException {
        JsonNode root = DELIVERY_MAPPER.readTree(unwrapFence(raw));
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("核验输出必须是一个完整 JSON 对象");
        }
        return root;
    }

    private static JsonNode requireArray(JsonNode root, String field) {
        JsonNode value = root.get(field);
        if (value == null || !value.isArray()) {
            throw new IllegalArgumentException("必须显式提供 " + field + " 数组；没有条目也必须输出 []");
        }
        return value;
    }

    private static List<ChapterIssueEntity> readIssues(JsonNode root, String field) throws JsonProcessingException {
        JsonNode values = requireArray(root, field);
        for (JsonNode value : values) {
            if (!value.isObject()) throw new IllegalArgumentException(field + " 不能包含空条目或非对象");
        }
        return new ArrayList<>(Arrays.asList(DELIVERY_MAPPER.treeToValue(values, ChapterIssueEntity[].class)));
    }

    private static List<CausalVerdict> readDeliveryChecks(JsonNode root) throws JsonProcessingException {
        // null 条目交给策略判 UNKNOWN；未知枚举/错误类型由严格读取拒绝，不能变成默认 PASS。
        return Arrays.asList(DELIVERY_MAPPER.treeToValue(requireArray(root, "deliveryChecks"), CausalVerdict[].class));
    }

    private static String unwrapFence(String raw) {
        String value = StringUtils.defaultString(raw).trim();
        if (value.startsWith("```") && value.endsWith("```")) {
            int firstLine = value.indexOf('\n');
            int lastLine = value.lastIndexOf('\n');
            if (firstLine >= 0 && lastLine > firstLine) {
                String header = value.substring(0, firstLine).trim();
                if (("```".equals(header) || "```json".equalsIgnoreCase(header))
                        && "```".equals(value.substring(lastLine + 1).trim())) {
                    return value.substring(firstLine + 1, lastLine).trim();
                }
            }
        }
        return value;
    }

    private static String withRetryDiagnostic(String prompt, String diagnostic) {
        if (StringUtils.isBlank(diagnostic)) return prompt;
        return prompt + "\n\n【上次核验未完成：请修正协议或证据】\n" + diagnostic
                + "\n请重新输出全部字段和完整固定清单，不得只补单条。不能编造引文或把拿不准改成 PASS；"
                + "仍无法判断时显式返回 UNKNOWN。";
    }

    private static String reviewDiagnostic(DeliveryReview review) {
        return review.diagnostics().isEmpty() ? null : String.join("\n", review.diagnostics());
    }

    private static String failureDiagnostic(String code, Exception failure) {
        String message = failure instanceof JsonProcessingException json ? json.getOriginalMessage() : failure.getMessage();
        return code + ": " + StringUtils.abbreviate(
                StringUtils.defaultIfBlank(message, failure.getClass().getSimpleName()), 500);
    }

    private static void checkCancellation(DeliveryReviewPolicy.Request request, RewriteContext writerContext) {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException("章节审校已取消");
        if (request != null) request.checkCancellation();
        if (writerContext != null) writerContext.checkCancellation();
    }

    private AuditResultEntity tryConvert(String raw, String content, AuditEvidence evidence) {
        try {
            JsonNode root = evidence.checksMechanismUsage() ? ISSUE_MAPPER.readTree(raw) : null;
            var output = root == null ? ISSUE_MAPPER.readValue(raw, AuditIssuesOutput.class)
                    : ISSUE_MAPPER.treeToValue(root, AuditIssuesOutput.class);
            var issues = output.issues();
            if (issues == null || issues.stream().anyMatch(issue -> issue == null
                    || !("BLOCKING".equalsIgnoreCase(issue.getSeverity()) || "MINOR".equalsIgnoreCase(issue.getSeverity())))) {
                return null;
            }
            var result = new AuditResultEntity(issues);
            if (root != null) applyMechanismUsage(result, evidence, root.get("mechanismUsage"), content);
            return result;
        } catch (Exception e) {
            return null;
        }
    }

    private record MechanismUsageCheck(MechanismUsageReview.Status status, String evidence) { }

    private static void applyMechanismUsage(AuditResultEntity result, AuditEvidence evidence, JsonNode check,
                                            String content) {
        var usage = readMechanismUsage(evidence, check, content);
        result.setMechanismUsage(usage.status());
        result.setMechanismUsageEvidence(usage.evidence());
    }

    private static MechanismUsageCheck readMechanismUsage(AuditEvidence evidence, JsonNode check, String content) {
        if (!evidence.checksMechanismUsage()) return new MechanismUsageCheck(null, null);
        if (check != null && check.isObject()) {
            JsonNode statusNode = check.get("status");
            JsonNode evidenceNode = check.get("evidence");
            JsonNode reasonNode = check.get("reason");
            String status = statusNode != null && statusNode.isTextual() ? statusNode.textValue() : null;
            if ("USED".equals(status) && evidenceNode != null && evidenceNode.isTextual()) {
                String quote = ConsistencyIndexService.locateMechanismUsageEvidence(evidenceNode.textValue(),
                        content, evidence.mechanismDefinition());
                if (quote != null) return new MechanismUsageCheck(MechanismUsageReview.Status.USED, quote);
            }
            boolean blankOrAbsentEvidence = evidenceNode == null || evidenceNode.isNull()
                    || (evidenceNode.isTextual() && evidenceNode.textValue().isBlank());
            if ("MISSING".equals(status) && blankOrAbsentEvidence
                    && reasonNode != null && reasonNode.isTextual() && StringUtils.isNotBlank(reasonNode.textValue())) {
                return new MechanismUsageCheck(MechanismUsageReview.Status.MISSING, null);
            }
        }
        return new MechanismUsageCheck(MechanismUsageReview.Status.UNKNOWN, null);
    }

    private static void appendMechanismUsageCheck(StringBuilder sb, AuditEvidence evidence, String manuscriptLabel) {
        if (!evidence.checksMechanismUsage()) return;
        sb.append("\n\n【到期能力使用核验】本书设定：").append(evidence.mechanismDefinition())
                .append("\n读完").append(manuscriptLabel).append("，按上述 JSON 格式填写 mechanismUsage，勿另列为 issue 或旧问题 verdict。")
                .append("格式：{\"status\":\"USED|MISSING|UNKNOWN\",\"evidence\":\"\",\"reason\":\"\"}。")
                .append("只有既有能力或其既有限制实际影响了信息获得、判断、选择或结果，才填 USED。")
                .append("外在言行可服从生理或身份伪装限制；内在可以运用已确立的认知优势，不必点名。")
                .append("evidence 逐字引用当前稿中体现这种作用的一段连续原文（≤")
                .append(MechanismUsageReview.MAX_EVIDENCE_CHARS)
                .append("字）；不得改写或拼接。名称、转述、常规动作或口头解释不可用均不算；章纲、历史和旧稿均不能作证。")
                .append("通读后明确没有体现才填 MISSING，reason 简述核对结论，evidence 留空。")
                .append("含糊或无法确认时填 UNKNOWN；不要求复述设定或特意补解释。");
    }

    String buildPrompt(ChapterPlanItemEntity item,
                       String content,
                       String ledgerPrompt,
                       String foreshadowing,
                       StyleStatEntity styleStat,
                       int globalNo,
                       String guard) {
        return buildPrompt(item, content, ledgerPrompt, foreshadowing, styleStat, globalNo, guard, null);
    }

    String buildPrompt(ChapterPlanItemEntity item,
                       String content,
                       String ledgerPrompt,
                       String foreshadowing,
                       StyleStatEntity styleStat,
                       int globalNo,
                       String guard,
                       DeliveryReviewPolicy.Request deliveryRequest) {
        return buildPrompt(item, content, ledgerPrompt, foreshadowing, styleStat, globalNo, guard,
                deliveryRequest, AuditEvidence.legacy(null, ledgerPrompt));
    }

    String buildPrompt(ChapterPlanItemEntity item, String content, String ledgerPrompt, String foreshadowing,
                       StyleStatEntity styleStat, int globalNo, String guard,
                       DeliveryReviewPolicy.Request deliveryRequest, AuditEvidence evidence) {
        StringBuilder sb = new StringBuilder();
        sb.append(deliveryRequest == null
                        ? "你是小说流水线审校员。阅读本章正文，从以下七个维度发现问题，只输出结构化 issue 列表。"
                        : "你是小说流水线审校员。阅读本章正文，同一次审校返回七维 issues 和固定计划交付 deliveryChecks。")
                .append("\n七维度：consistency（设定一致性）、character（人设一致性）、pacing（节奏平衡）、")
                .append("continuity（叙事连贯）、foreshadow（伏笔健康）、hook（钩子质量）、aesthetic（审美品质）。")
                .append("\n\n").append(cn.novel.yonren.domain.novel.service.armory.prompt.WritingContractPolicy.renderEditorialScope())
                .append("\n- character：配角是否只作信息转述工具、没有可信诉求；判断依据是其立场、信息与行动是否自洽，")
                .append("不是要求每章必须出现合作、被说服或救助局面。")
                .append("\n- character/pacing：人物选择是否有已知动机与后果支撑；代价类型按本书事件实际发生，")
                .append("不要求每章出现多种代价，也不把顺利成功判为缺陷。")
                .append("\n- aesthetic：心理、讲述与互动是否服务当前场景；不规定独白句数或必须以决策收尾。")
                .append("\n- pacing：暴露、揭示和悬念密度是否服务作者计划；不设每章暴露点数量上限。")
                .append("\n- character：主角是否与既定目标一致地行动；允许被动观察、等待与消化，")
                .append("只在人物无理由地失去既有目标或判断时才记问题。");
        boolean hasTimeAnchor = StringUtils.isNotBlank(evidence.timeAnchor());
        if (hasTimeAnchor || !evidence.authorFacts().isEmpty()) {
            sb.append("\n- character【能力与阶段边界·必查】：动作、语言、书写、专注时长与精细操作")
                    .append("须符合本书已建立的年龄、伤势、训练与特殊能力。")
                    .append("本书明确允许的认知超前、特殊能力与表达媒介必须保留，不用年龄常识抹平；")
                    .append("本书未建立的新能力或新媒介不能临场发明来解题。")
                    .append("设定明确区分认知与身体能力时，分别按角色当时的身体状态、训练、身份和处境核对行动及表达。")
                    .append("正文与本书已确立的角色边界直接冲突时，按 character 维度 BLOCKING 报告，")
                    .append("factEvidence 引用确立该边界的原文。")
                    .append("他人从行动、物证或交流中得出结论需要足够证据，但不规定必须观察几次，")
                    .append("也不要求固定的“留意→起疑→试探”顺序。");
            if (hasTimeAnchor) {
                // 时序锚是年龄数值的唯一依据：判罚必须逐字引用锚原文，
                // 不得推算或使用锚中未记录的年龄，以免把合法行为误判为违规。
                sb.append("**年龄数值的唯一依据是下方【时序锚】原文**：判罚涉及年龄时必须逐字引用锚中写明的数字，")
                        .append("严禁推算、改写或使用锚中不存在的年龄值（例如锚记某明确岁数时，不得擅自改写为其他未记载的年龄数值）；")
                        .append("若认为锚本身与近章剧情/账本冲突，按 MINOR 提示核对，不得按臆测的年龄记 BLOCKING；")
                        .append("同理，时间点判定也只以时序锚与近章剧情摘要记载的时点为准，禁止臆造未记载的时间。");
            }
            sb.append("时间线一致性口径：**不再验收“时间是否推进到位”**——")
                    .append("若【本章计划】声明了「时间推进」（如次日、三日后、下月），正文按计划推进属于合法承接，**不得**以与上一章末时点不同为由判矛盾；")
                    .append("本章不跨时间、全程同一天，或连续多章同一天，也属正常，**不得**以")
                    .append("“无时间流逝痕迹”“未写过渡”记违规；")
                    .append("只查**时间线是否自相矛盾**：正文若出现与已确立时点")
                    .append("相冲突的表述（如主角已上高中却写“小学三年级”、已入秋却写“盛夏蝉鸣”），")
                    .append("按事实矛盾记 BLOCKING；未声明推进时正文出现大于 1 个月的时间跳跃且无任何过渡，")
                    .append("同样按事实矛盾记 BLOCKING（防的是“无声跳月吞线”，不是“跳月本身”）。");
        }
        // 判据段走变体开关（A/B 校准骨架）
        sb.append(AuditPromptVariant.isB() ? criteriaVariantB(deliveryRequest != null)
                : criteriaVariantA(deliveryRequest != null));
        sb.append("\n\n【意图复述核对 A5】").append(EXPLANATION_REVIEW);
        sb.append(DISCLOSURE_REVIEW);
        sb.append(DIALOGUE_REVIEW);
        sb.append(ACTION_FEASIBILITY_REVIEW);
        if (deliveryRequest == null) {
            sb.append(DeliveryReviewPolicy.verificationReviewInstructions())
                    .append("\n未启用逐项交付核验：不输出额外清单；有据的必要交付缺失在七维 issues 中报告。");
        } else if (deliveryRequest.enforced()) {
            sb.append("\n严格验收清单已覆盖的同一交付缺失只填 deliveryChecks；清单未覆盖的明确结尾落点仍由 hook 核对。");
        } else {
            sb.append("\n交付清单已覆盖的同一交付缺失只填 deliveryChecks（观察记录，不重复填入七维 pacing）；清单未覆盖的明确结尾落点仍由 hook 核对。");
        }
        boolean checkMechanism = evidence.checksMechanismUsage();
        String formatSpec = deliveryRequest == null
                ? (checkMechanism ? LEGACY_AUDIT_WITH_MECHANISM_FORMAT : LEGACY_AUDIT_FORMAT)
                : (checkMechanism ? DELIVERY_AUDIT_WITH_MECHANISM_FORMAT : CONVERTER.getFormat());
        sb.append("\n\n请严格按照以下 JSON 格式输出：\n")
                .append(formatSpec);
        if (deliveryRequest != null) {
            sb.append(checkMechanism
                            ? "\n只返回一个完整 JSON 对象，issues、deliveryChecks 与 mechanismUsage 必须显式提供，不能省略或用 null。"
                            : "\n只返回一个完整 JSON 对象，issues 与 deliveryChecks 必须分别显式提供数组，不能省略或用 null。")
                    .append("issues=[] 只表示七维没有问题，不能代替固定清单的 PASS；")
                    .append("清单结论不受七维证据降级或 BLOCKING 数量锚点限制。")
                    .append("deliveryReview、auditUnavailable、核验状态及版本 hash 由本地决定，不要输出或自报。")
                    .append("禁止重复键、尾随说明或截断 JSON。");
        }

        appendMechanismUsageCheck(sb, evidence, "【本章正文】");
        boolean hasScenes = item.getScenes() != null && !item.getScenes().isEmpty();
        sb.append("\n\n【本章计划】")
                .append("\n标题：").append(nullToBlank(item.getTitle()))
                .append("\n目标：").append(nullToBlank(item.getGoal()));
        if (StringUtils.isNotBlank(item.getTimeAdvance())) {
            sb.append("\n时间推进：").append(item.getTimeAdvance().strip());
        }
        if (!hasScenes && item.getKeyEvents() != null && !item.getKeyEvents().isEmpty()) {
            sb.append("\n关键事件：").append(joinList(item.getKeyEvents()));
        }
        sb.append("\n结尾悬念：").append(nullToBlank(evidence.endingForAudit(item.getEndingHook())))
                .append("\n章节类型：").append(item.getChapterType() == null ? "normal" : item.getChapterType().getCode());
        if (evidence.writerEnding() != null) appendActionReviewBoundary(sb);
        if (hasScenes) {
            var displayScenes = evidence.verifiedScenes() != null ? evidence.verifiedScenes() : item.getScenes();
            sb.append("\n\n").append(
                    cn.novel.yonren.domain.novel.service.armory.plan.ScenePlanPolicy.renderCompact(
                            displayScenes, evidence.verifiedPlanFacts()));
        }
        appendKnowledgeReview(sb, item);
        appendEvidenceExcerpts(sb, ledgerPrompt, evidence);
        if (StringUtils.isNotBlank(foreshadowing)) {
            sb.append("\n\n【待回收伏笔】\n").append(foreshadowing);
        }

        String styleStatText = renderStyleStat(styleStat);
        if (StringUtils.isNotBlank(styleStatText)) {
            sb.append("\n\n【风格统计警示】\n").append(styleStatText);
        }

        if (StringUtils.isNotBlank(guard)) {
            sb.append("\n\n").append(guard);
        }

        if (deliveryRequest != null) {
            sb.append(DeliveryReviewPolicy.prompt(deliveryRequest));
        }
        sb.append("\n\n【本章正文】\n").append(content);

        return sb.toString();
    }

    /**
     * 现行判据段（变体 A，默认）：severity 标准 + 输出要求
     */
    private String criteriaVariantA(boolean deliveryEnabled) {
        StringBuilder sb = new StringBuilder();
        sb.append("\n\nseverity 判定标准（事实硬伤有据必报，主观程度问题一律归 MINOR）：");
        appendSeverityStandards(sb, deliveryEnabled);
        sb.append("\n\n输出要求：");
        appendOutputRequirements(sb, false);
        return sb.toString();
    }

    /**
     * 实验判据段（变体 B，{@code -Daudit.prompt.variant=B}，A2 目录化）：
     * 在 A 的 severity 标准之上，把七维度从"抽象名词"升级为编号判据目录 + 三态锚样例——
     * 把模型从"自由裁量"变成"对号入座"：MINOR 必须标注触发的判据编号，颗粒度才可对齐、
     * 噪声（AuditEvalHarnessTest 的 flip rate）才可按编号归因。样例全部一句话、borderline 钉死 MINOR。
     * 判据语义与 severity 白名单严格对齐：BLOCKING 仍仅限五类硬伤，目录不新增 BLOCKING 通道。
     */
    private String criteriaVariantB(boolean deliveryEnabled) {
        StringBuilder sb = new StringBuilder();
        sb.append("\n\n七维度判据目录（逐维度对照编号扫描；MINOR 的 description 末尾必须标注触发的判据编号，")
                .append("如（C1）；无法归入任何编号的问题标（其他），默认 MINOR）：");
        sb.append("\nconsistency（设定一致性）")
                .append("\n- C1 与账本直接冲突：正文陈述与【当前账本】条目矛盾（位置/持有物/伤势/境界/生死/在场）")
                .append("\n- C2 变化无过程：账本标注了\"第N章变化：旧→新\"的状态，正文缺少对应的过程描写")
                .append("\n- C3 口径漂移：数字、价格/数量加减与找零算术、单位、成交条款、称谓或地名自相矛盾或与已确立的口径不一致")
                .append("\n  样例：通过=正文\"他把断刀插回鞘中\"且账本\"断刀：随身携带\"；")
                .append("边界=正文\"旧伤隐隐作痛\"而账本\"已痊愈\"，但同段有\"伤未真正愈合\"的铺垫 → MINOR(C1)；")
                .append("不合格=正文\"她第一次踏入北境\"而前文已两次写她驻守北境 → BLOCKING(C1)");
        sb.append("\ncharacter（人设一致性）")
                .append("\n- H1 人设越线：角色言行与既定身份/性格/年龄或外在表达边界冲突且无情节支撑（含对外说出口的词汇、条理或话语权明显越界，或旁人面对明显超常言行毫无合理反应地顺从配合）")
                .append("\n- H2 工具人：有名字的配角只作信息转述，没有可信的自身立场、反应或判断")
                .append("\n- H3 主角单机：不成立。允许独立解决、顺利成功或整章独处；只查是否有事实/因果依据")
                .append("\n- H4 被动主角：主角无理由地失去既有目标或判断；单纯的观察、等待、消化不算")
                .append("\n  样例：通过=配角为自身立场主动隐瞒关键情报；")
                .append("边界=配角仅露面一次、反应符合立场但无主动动作 → MINOR(H2)；")
                .append("不合格=主角无任何依据地放弃既定目标并原地等待 → MINOR(H4)（强）；")
                .append("外在受年龄、体能或身份伪装限制的角色在公开场合直接说出明显超格的专业术语/书面长句、展示超出外壳的读写能力或越级主导议事，且旁人毫无起疑地顺从配合 → BLOCKING(H1)");
        sb.append("\npacing（节奏平衡）")
                .append("\n- P1 过渡/缓冲缺失：只有紧接上一章生死危机、本章确有需要整理或消化时才核查；")
                .append("计划本身要求持续行动、或已有对白/内省消化时不算缺失")
                .append("\n- P2 暴露点密度：仅记录，不设每章次数上限；是否服务作者计划由场景功能判断")
                .append("\n- P3 代价分布：仅记录；不要求每章出现多种代价，也不把顺利成功判为缺陷")
                .append("\n  样例：通过=危机后有一段整理线索的静场；")
                .append("边界=计划明确连续行动、但段间有短暂反应 → 不记 P1；")
                .append("不合格=连续多章以死战开篇且没有任何消化，也与计划功能不符 → MINOR(P1)");
        sb.append("\ncontinuity（叙事连贯）")
                .append("\n- N1 场景跳变：时间/地点切换无过渡句、前场已明确外出的人物未交代归来直接现身原处，或相邻段落无法建立时空连续性")
                .append("\n- N2 衔接偏快：必要过程已兑现但表达简短属于程度问题；确有矛盾的事实断档须核对正文与既成事实")
                .append("\n- N3 指代悬空：代词/称谓的所指需要读者回翻两段以上才能确定")
                .append("\n  样例：通过=\"翌日清晨，他推开宗门大门\"衔接新场景；")
                .append("边界=场景切换只有半句过渡、需读者猜测时序 → MINOR(N1)；")
                .append(deliveryEnabled
                        ? "仅报胜负而计划要求的决定性过程缺席 → 独立交付核验。"
                        : "只在计划列到的过程未出现，不当成既定事实断档。 ");
        sb.append("\nforeshadow（伏笔健康）")
                .append("\n- F1 违背作者明示保密：仅当作者明确指定某秘密在本章前不得揭露，而正文直接提前写穿时记提醒（不对普通悬念或角色误导自动判错）")
                .append("\n- F2 回收缺过程：正文回收旧线时直接抛出答案而完全缺乏衔接铺垫")
                .append("\n- F3 新钩无锚：结尾抛出新谜团，但正文没有任何建立该谜团的细节")
                .append("\n  样例：通过=回收伏笔时先重现当年物证再揭谜底；")
                .append(deliveryEnabled
                        ? "边界=必要回收环节已交付，仅表达简短 → 至多 MINOR(F2)；若计划要求的必要环节缺席，不以此样例豁免 deliveryChecks；"
                        : "边界=回收过程压缩到一句带过但因果可循 → MINOR(F2)；")
                .append("不合格=第N章伏笔在本章对话中被一句闲谈无意揭穿 → MINOR(F1)（强）");
        sb.append("\nhook（钩子质量）")
                .append("\n- K1 结尾冲突/未触及：只有明确要交付的章末变化缺席或被写成相反结果，才构成缺口；呈现方式不同不算")
                .append("\n- K2 总结式收尾：结尾只重复已知结论或空泛拔高，且与计划落点无关；")
                .append("计划本就要求闭合、感悟或余韵时不因此记问题")
                .append("\n- K3 钩子弱化：计划要求未决点，但正文没有把它交付清楚；落在心理活动本身不算弱化")
                .append("\n  样例：通过=结尾停在\"信使的手按上了城门的铁环\"；")
                .append("边界=计划要求未决、正文以心理疑问收束且信息完整 → 不记 K3；")
                .append("不合格=结尾\"从此，他踏上了新的旅程\"式空泛总结，且计划要求具体落点 → MINOR(K2)（强）");
        sb.append("\naesthetic（审美品质）")
                .append("\n- A1 定义旁白：\"这不是X，而是Y\"式定义句及其排比")
                .append("\n- A2 情绪标签空转：只反复命名情绪、不提供人物处境或判断的段落；")
                .append("有场景依据的情绪直述、内心判断和讲述可以保留")
                .append("\n- A3 独白挤压：连续独白只重复已知结论且不服务当前场景；不按句数或是否产生决策定罪")
                .append("\n- A4 术语/说教密度：与当前场景无关的设定原理复述、现代术语堆砌或说明书口吻；")
                .append("读者首次理解所需、或人物当下正在教学/解释时不算命中")
                .append("\n  样例：通过=\"他攥紧刀柄，指节泛白\"以动作呈现愤怒；")
                .append("边界=1-2 句情绪命名但有处境支撑 → 不记 A2；")
                .append("不合格=连续 5 句\"他感到恐惧，恐惧中带着愤怒，愤怒之下是委屈\" → MINOR(A3)；")
                .append("与当前场景无关的机制说明书腔 → MINOR(A4)（强）");
        sb.append("\n扫描纪律：逐维度对照编号检查后再输出；同一现象命中多条编号时取最具体的一条；客观硬伤有几条报几条，程度性瑕疵一律归 MINOR 不触发修订。");
        sb.append("\n\nseverity 判定标准（事实硬伤有据必报，主观程度问题一律归 MINOR）：");
        appendSeverityStandards(sb, deliveryEnabled);
        sb.append("\n\n输出要求：");
        appendOutputRequirements(sb, true);
        return sb.toString();
    }

    /** severity 标准（A/B 共享）：BLOCKING 五类白名单 + 三档分流（硬伤必拦 / 程度问题归 MINOR / 待核实留痕） */
    private void appendSeverityStandards(StringBuilder sb, boolean deliveryEnabled) {
        sb.append("\n- BLOCKING（触发局部修订）：仅限以下五类客观硬伤——")
                .append("\n  1) 事实矛盾（dimension 用 consistency、character 或 continuity）：正文与确立的设定、时序、实际前情、账本或正文另一处直接冲突。")
                .append("evidence 引用一处连续原句，factEvidence 优先引用一处连续原句；作者有据纠错优先于旧账本。")
                .append("出处彼此冲突或证据未齐时记 MINOR，描述以「待核实：」开头。")
                .append("写作建议、大纲、人物决策设计、未来计划和人物的猜测或撒谎不能证明已发生的事实。")
                .append("对照上章末态，核对关键行动的主体、对象和方向。区分提出要求与实际完成，检查变化是否有成立依据。")
                .append("人物有依据地改变选择不算事实冲突。间隔不明或身份存疑只记待核实。")
                .append("正文内部给出完整算式的金额合计、单价计算或找零差额自相矛盾（如两笔明细之和与所报总额明显不平）同样归入事实矛盾；")
                .append("\n  2) 既成状态的过程断档（continuity）：例如伤势无端消失、人物已离场却无依据又出现在同一连续场景，或前场已明确外出未交代何时返回却直接现身室内原处。")
                .append("evidence 引用实际跳过处的正文原句（允许省略号连接有序的连续原句），factEvidence 引用确立的状态或时点。")
                .append("常规剪接或时序已自洽的简写不是断档；计划与普通伏笔清单不证明应有的事实变化。")
                .append("\n  3) 明确提前揭晓（foreshadow）：须有正文定论与本章明确的揭晓上限或登记的禁泄限制；分别填 evidence、planEvidence。")
                .append("\n  4) 严重视角越界（aesthetic）：严格限知/第一人称下整段钻入非视角人物内心或暴露其秘密，引用正文。")
                .append("\n  5) 必要交付缺失：计划明确要求的关键事件、决定性过程或章末变化完全未写，或写成相反结果。")
                .append("用 pacing 报关键事件/过程，用 hook 报章末落点；planEvidence 逐字引用具体义务，")
                .append("evidence 引用呈现相反结果或缺口附近的正文原句；不能引用不存在的文字。")
                .append("已用简写、讲述、静场、心理或等效描写交付的，不为凑篇幅或更换结尾形式而修订。")
                .append("\n- MINOR：程度性与文风问题——铺垫略短、钩子力度偏弱、衔接偏快但过程已交付、顺手成功、")
                .append("带外部观察锚点的轻度神态揣测、表述不够精准、AI 解释腔与疲劳词等。只记录，不为这些问题强行升格。")
                .append("\n- 节奏或结尾与计划不同本身不构成 BLOCKING。")
                .append("结尾该有的变化已经写进场景时，不要求人物或旁白再总结一次意义。")
                .append("\n- 判定纪律：只报告真实存在的问题；客观硬伤有几条如实报几条（不人为限制上限，也不把程度问题凑数成 BLOCKING）。")
                .append("\n- 年龄/能力越界归入第 1 类：只有已确立的年龄、伤势、训练、身份或外在表达边界与正文直接冲突，才记 BLOCKING；")
                .append("本书明确允许的认知超前、特殊能力与表达媒介必须保留，但内在成熟不得直接表现为无铺垫地突破当前年龄/生理/身份/伪装外壳的公开台词、条理汇报、专业术语输出或旁人无波澜平等配合。 ");
        if (deliveryEnabled) {
            sb.append("\n固定清单逐项核验实际义务，不因七维结论省略。交付证据不足用 UNKNOWN，不能因 issues=[] 改成 PASS。 ");
        }
    }

    /**
     * 输出要求（A/B 共享骨架）：catalogMode 时追加判据编号标注规则——
     * 没有编号归因的 MINOR 无法跨次对齐（A1 噪声报告按编号归因的前提）
     */
    private void appendOutputRequirements(StringBuilder sb, boolean catalogMode) {
        sb.append("\n1. 只输出 JSON，不要 Markdown，不要解释。")
                .append("\n2. 每条 issue 必须包含：dimension、severity、evidence（逐字摘自本章正文的原文引用，")
                .append("≤80 字，事实矛盾以外可用……省略）、description、suggestion。")
                .append("事实矛盾还须返回 factEvidence；正文自相矛盾时引用前一处对照原句。")
                .append("确需两到三处事实共同作证时，用省略号分隔，每段逐字引用，并有独立对照来源。提前揭晓返回 planEvidence（计划原句）。")
                .append("\n3. description 须简明直述单条问题结论（最多 150 字），严禁把逐维度自检过程、自我纠错草稿或“检查C1/C2…”写入 description；发现多条独立问题须拆成多个 issues 对象。")
                .append("\n4. 如果没有问题，issues 为空数组。")
                .append("\n5. 禁止捏造问题；给不出原文证据的问题要么不报，要么标为 MINOR。");
        if (catalogMode) {
            sb.append("\n6. MINOR 的 description 末尾必须标注触发的判据编号（如\"……（P1）\"）；")
                    .append("无法归入目录的问题标（其他），默认 MINOR。");
        }
    }

    void verifyEvidence(AuditResultEntity result, String content, int globalNo) {
        verifyEvidence(result, content, AuditEvidence.legacy(null, null), null, globalNo, null);
    }

    void verifyEvidence(AuditResultEntity result, String content, AuditEvidence evidence,
                        ChapterPlanItemEntity item, int globalNo, DeliveryReview deliveryReview) {
        if (result == null || result.getIssues() == null) return;
        String normalizedContent = EvidenceMatch.normalize(content);
        List<String> facts = evidence.factSources().map(EvidenceMatch::normalize).toList();
        result.setIssues(result.getIssues().stream().filter(Objects::nonNull)
                .filter(issue -> !evidence.checksMechanismUsage() || !"mechanism".equalsIgnoreCase(issue.getDimension()))
                .map(ChapterAuditService::cleanIssueDescription)
                .filter(issue -> !isExplanationIssue(issue) || acceptExplanation(issue, normalizedContent))
                .filter(issue -> !duplicatesCoveredDelivery(issue, item, deliveryReview))
                .toList());
        for (ChapterIssueEntity issue : result.getIssues()) {
            issue.setFactEvidenceVerified(false);
            if (!"BLOCKING".equalsIgnoreCase(issue.getSeverity())) continue;
            if (isDeliveryDimension(issue)) {
                if (!hasDeliveryGapEvidence(issue, normalizedContent, item, evidence)) {
                    markPending(issue, "节奏或结尾待核对", "只修正有据的交付缺口；已兑现内容不要求改写法或补篇幅。");
                }
                continue;
            }
            if (issue.getPlanEvidence() != null || "foreshadow".equalsIgnoreCase(issue.getDimension())) {
                if (!"foreshadow".equalsIgnoreCase(issue.getDimension())
                        || !hasKnowledgeProgressEvidence(issue, normalizedContent, item, evidence)) {
                    markPending(issue, "涉嫌提前揭晓", "核对正文原句和本章明确的揭晓上限。");
                }
                continue;
            }
            if (isFactIssue(issue)) {
                boolean pending = StringUtils.defaultString(issue.getDescription()).stripLeading()
                        .startsWith(ChapterIssueEntity.PENDING_FACT_PREFIX);
                if (!pending && hasFactEvidence(issue, normalizedContent, facts, evidence)) {
                    issue.setFactEvidenceVerified(true);
                    continue;
                }
                markPending(issue, "涉嫌与既定事实冲突", "先核对正文和既定事实的原句，再决定是否修改。");
                log.info("第 {} 章事实矛盾证据不足，转待核实（{}）", globalNo, issue.getDimension());
                continue;
            }
            if (EvidenceMatch.segmentsContained(issue.getEvidence(), normalizedContent)) continue;
            issue.setSeverity("MINOR");
            log.info("第 {} 章 BLOCKING 证据校验未通过，已降级 MINOR（{}）：{}",
                    globalNo, issue.getDimension(), StringUtils.abbreviate(issue.getEvidence(), 200));
        }
    }

    private static boolean isDeliveryDimension(ChapterIssueEntity issue) {
        return "pacing".equalsIgnoreCase(issue.getDimension()) || "hook".equalsIgnoreCase(issue.getDimension());
    }

    private static boolean duplicatesCoveredDelivery(ChapterIssueEntity issue, ChapterPlanItemEntity item,
                                                     DeliveryReview review) {
        if (review == null || review.status() == DeliveryReview.Status.NOT_CHECKED || review.unknown()
                || !"pacing".equalsIgnoreCase(issue.getDimension())
                || !"BLOCKING".equalsIgnoreCase(issue.getSeverity())) return false;
        String quote = EvidenceMatch.normalize(issue.getPlanEvidence());
        // 独立章末落点(hook)不是现有清单的验收对象；无论 ENFORCE 还是 OBSERVE，按交付目标和字段结构归属去重，OFF 保留七维。
        return hasSubstantiveText(quote) && DeliveryReviewPolicy.coversPlanEvidence(item, review, quote);
    }

    private static boolean hasDeliveryGapEvidence(ChapterIssueEntity issue, String content, ChapterPlanItemEntity item,
                                                  AuditEvidence evidence) {
        if (item == null || StringUtils.isNotBlank(issue.getFactEvidence())
                || StringUtils.isBlank(issue.getDescription())
                || issue.getDescription().stripLeading().startsWith(ChapterIssueEntity.PENDING_FACT_PREFIX)) return false;
        String plan = EvidenceMatch.normalize(issue.getPlanEvidence());
        String body = EvidenceMatch.normalize(issue.getEvidence());
        if (!hasSubstantiveText(plan) || plan.equals(body)) return false;
        boolean gapBodyValid = isOmissionGapBody(issue, body)
                ? (body.isEmpty() || hasOrderedBodyExcerpts(body, content))
                : hasOrderedBodyExcerpts(body, content);
        if (!gapBodyValid) return false;
        if ("hook".equalsIgnoreCase(issue.getDimension())) {
            if (evidence.writerEnding() != null) return DeliveryReviewPolicy.citesGapObligation(item, plan);
            return continuousQuote(plan, EvidenceMatch.normalize(evidence.endingForAudit(item.getEndingHook())));
        }
        return DeliveryReviewPolicy.citesGapObligation(item, plan);
    }

    private static boolean isOmissionGapBody(ChapterIssueEntity issue, String normalizedBody) {
        if (!isOmissionIssue(issue) && !StringUtils.defaultString(issue.getDescription()).contains("未交付")
                && !StringUtils.defaultString(issue.getDescription()).contains("漏写")
                && !StringUtils.defaultString(issue.getDescription()).contains("缺场")) {
            return false;
        }
        return normalizedBody.isEmpty()
                || Set.of("无", "无正文", "缺失", "未出现", "未写出", "未交付", "漏写", "无对应段落").contains(normalizedBody);
    }

    private static void markPending(ChapterIssueEntity issue, String fallback, String suggestion) {
        issue.setSeverity("MINOR");
        String description = StringUtils.defaultIfBlank(issue.getDescription(), fallback).stripLeading();
        if (!description.startsWith(ChapterIssueEntity.PENDING_FACT_PREFIX)) {
            issue.setDescription(ChapterIssueEntity.PENDING_FACT_PREFIX + description);
            cleanIssueDescription(issue);
        }
        issue.setSuggestion(suggestion);
    }

    private static final int MAX_DESCRIPTION_LENGTH = 150;
    private static final Pattern REVIEW_PROCESS = Pattern.compile(
            "(?i)<(?:think|reasoning)\\b|逐维度\\s*(?:自检|检查|核对)|自我纠错草稿"
                    + "|(?:检查|核对)\\s*[a-z]\\d+(?:\\s*[/、,，]\\s*[a-z]\\d+)+"
                    + "|(?:^|\\R)\\h*(?:思考过程|推理过程|分析过程|自检过程)\\h*[：:]");
    private static final Pattern CRITERION_SUFFIX = Pattern.compile(
            "(?:（(?:[A-Z]\\d+|其他)）|\\((?:[A-Z]\\d+|其他)\\))$");

    private static ChapterIssueEntity cleanIssueDescription(ChapterIssueEntity issue) {
        String description = StringUtils.stripToNull(issue.getDescription());
        if (description == null) return issue;

        String conclusion = description;
        var process = REVIEW_PROCESS.matcher(conclusion);
        if (process.find()) {
            conclusion = conclusion.substring(0, process.start()).stripTrailing();
            if (conclusion.isEmpty() || conclusion.equals(ChapterIssueEntity.PENDING_FACT_PREFIX)) {
                conclusion += "请根据引文核对审校问题。";
            }
        }
        var criterion = CRITERION_SUFFIX.matcher(conclusion);
        String suffix = criterion.find() ? criterion.group() : "";
        conclusion = conclusion.substring(0, conclusion.length() - suffix.length()).stripTrailing();
        int limit = MAX_DESCRIPTION_LENGTH - suffix.length();
        if (conclusion.codePointCount(0, conclusion.length()) > limit) {
            conclusion = conclusion.substring(0, conclusion.offsetByCodePoints(0, limit - 1)) + "…";
        }
        issue.setDescription(conclusion + suffix);
        return issue;
    }

    private static boolean isExplanationIssue(ChapterIssueEntity issue) {
        String description = StringUtils.defaultString(issue.getDescription()).stripTrailing();
        return (issue.getContextEvidence() != null && "aesthetic".equalsIgnoreCase(issue.getDimension()))
                || description.endsWith("（" + EXPLANATION_CRITERION + "）")
                || description.endsWith("(" + EXPLANATION_CRITERION + ")");
    }

    private static boolean acceptExplanation(ChapterIssueEntity issue, String content) {
        if (issue.getFactEvidence() != null || issue.getPlanEvidence() != null) {
            return false;
        }
        String explanation = EvidenceMatch.normalize(issue.getEvidence());
        String context = EvidenceMatch.normalize(issue.getContextEvidence());
        if (!continuousQuote(explanation, content) || !continuousQuote(context, content)
                || explanation.equals(context)) {
            return false;
        }
        boolean separatePassages = content.indexOf(explanation) + explanation.length() <= content.lastIndexOf(context)
                || content.indexOf(context) + context.length() <= content.lastIndexOf(explanation);
        if (!separatePassages) return false;
        issue.setDimension("aesthetic");
        issue.setSeverity("MINOR");
        return true;
    }

    private static List<ChapterIssueEntity> checkedExplanationIssues(FixCheckOutput output, String revisedContent) {
        if (output.getExplanationIssues() == null) {
            return List.of();
        }
        String content = EvidenceMatch.normalize(revisedContent);
        return output.getExplanationIssues().stream()
                .filter(Objects::nonNull)
                .map(ChapterAuditService::cleanIssueDescription)
                .filter(issue -> acceptExplanation(issue, content))
                .toList();
    }

    private static boolean isFactIssue(ChapterIssueEntity issue) {
        return issue.getFactEvidence() != null || "consistency".equalsIgnoreCase(issue.getDimension())
                || "character".equalsIgnoreCase(issue.getDimension()) || "continuity".equalsIgnoreCase(issue.getDimension());
    }

    private static final Pattern MULTI_FACT_QUOTE_PAIR = Pattern.compile(
            "^\\h*[\"“「]([^\"”」]+)[\"”」]\\h*(?:以及|及|和|与|、|;|；)\\h*[\"“「]([^\"”」]+)[\"”」]\\h*$");
    private static final Pattern MULTI_FACT_SEPARATOR = Pattern.compile(
            "(?:\\R+|…+|\\.{3,}|[\"”」]\\h*(?:以及|及|和|与|、|;|；)\\h*[\"“「])");
    private static final String QUOTE_WRAPPER_REGEX = "^[\"“「'‘\\s]+|[\"”」'’\\s]+$";

    private static final Pattern NUMBER_TOKEN = Pattern.compile("(?:\\d+(?:\\.\\d+)?|[零一二两三四五六七八九十百千万亿]+)");

    private static boolean hasFactEvidence(ChapterIssueEntity issue, String content, List<String> facts,
                                           AuditEvidence evidence) {
        String bodyQuote = EvidenceMatch.normalize(issue.getEvidence());
        String sourceQuote = EvidenceMatch.normalize(issue.getFactEvidence());
        boolean continuousBody = continuousQuote(bodyQuote, content);
        if (hasArithmeticSelfContradictionEvidence(issue, bodyQuote, sourceQuote, content, continuousBody)) {
            return true;
        }
        if (bodyQuote.equals(sourceQuote) || evidence.supersedes(sourceQuote)
                || (!continuousBody && !(isOmissionIssue(issue) && hasOrderedBodyExcerpts(bodyQuote, content)))) {
            return false;
        }
        List<String> segments = splitFactEvidenceSegments(issue.getFactEvidence());
        if (segments.stream().anyMatch(evidence::supersedes)) return false;

        if (quotesFact(sourceQuote, facts)) return true;
        if (continuousBody && continuousQuote(sourceQuote, content)
                && nonOverlappingQuote(bodyQuote, sourceQuote, content)) return true;
        if (segments.size() < 2 || segments.size() > 3) {
            return false;
        }
        boolean hasIndependentSource = false;
        for (String seg : segments) {
            if (!hasSubstantiveText(seg)) {
                return false;
            }
            if (quotesFact(seg, facts)) {
                hasIndependentSource = true;
                continue;
            }
            // 有序断点只定位缺失的过程。每段事实须来自已经确立的状态或时点。
            if (!continuousBody || !continuousQuote(seg, content)) {
                return false;
            }
            if (nonOverlappingQuote(bodyQuote, seg, content)) {
                hasIndependentSource = true;
            }
        }
        return hasIndependentSource;
    }

    private static boolean nonOverlappingQuote(String bodyQuote, String sourceQuote, String content) {
        return !bodyQuote.equals(sourceQuote)
                && (content.indexOf(bodyQuote) + bodyQuote.length() <= content.lastIndexOf(sourceQuote)
                || content.indexOf(sourceQuote) + sourceQuote.length() <= content.lastIndexOf(bodyQuote));
    }

    private static final String ARITH_NUM = "(?:\\d+(?:\\.\\d+)?(?:[万千百])?(?:\\d+)?|[零〇一二两三四五六七八九十百千万亿]+)";
    private static final Pattern SUBTRACTION_ARITH = Pattern.compile(
            "(?:一共|总共|总计|原有?|原本|带有?|揣着?|拿着?|手里有?|总共只有?)[^，,；;。！？!?\r\n]{0,12}?(" + ARITH_NUM + ")"
                    + "[^。！？!?\r\n]{0,16}?(?:付了?|花了?|扣了?|减去了?|减了?|给了?|借出|拿走了?|用掉了?|赔了?|交了?|退了?|支出)[^，,；;。！？!?\r\n]{0,10}?(" + ARITH_NUM + ")"
                    + "[^。！？!?\r\n]{0,20}?(?:还剩|只剩|结余|实得|剩下|余下|剩|余)[^，,；;。！？!?\r\n]{0,8}?(" + ARITH_NUM + ")");
    private static final Pattern ADDITION_TOTAL_ARITH = Pattern.compile(
            "([^。！？!?\r\n]{2,60}?)[，,；;]\\s*(?:账本|总计|共计|合计|一共|总共|共得)(?:[写算记为是了]|为)?[^，,；;。！？!?\r\n]{0,6}?(" + ARITH_NUM + ")");
    private static final Pattern ADDEND_ITEM = Pattern.compile(
            "(?:分了|加|添|补|另给|收了|交了|给了|各|甲|乙|丙|[和与及、，,])[^0-9零〇一二两三四五六七八九十百千万亿]{0,8}?(" + ARITH_NUM + ")");
    private static final Pattern DIFF_ARITH = Pattern.compile(
            "(" + ARITH_NUM + ")[^。！？!?\r\n]{1,18}?(" + ARITH_NUM + ")[^。！？!?\r\n]{0,16}?(?:相差|差了|足足差了|大了|小了)[^，,；;。！？!?\r\n]{0,6}?(" + ARITH_NUM + ")");

    /** 同句算术自相矛盾：仅在解析出确定性数值加减/差额关系且程序验算确实不等时才放行，拒绝泛词绕过。 */
    private static boolean hasArithmeticSelfContradictionEvidence(ChapterIssueEntity issue, String bodyQuote,
                                                                   String sourceQuote, String content, boolean continuousBody) {
        if (!continuousBody || !hasSubstantiveText(bodyQuote)) {
            return false;
        }
        String desc = StringUtils.defaultString(issue.getDescription());
        boolean arithmeticDesc = desc.contains("算术") || desc.contains("计算") || desc.contains("差额")
                || desc.contains("余额") || desc.contains("总数") || desc.contains("合计")
                || desc.contains("账目") || desc.contains("年龄") || desc.contains("相差")
                || desc.contains("金额") || desc.contains("算错");
        if (!arithmeticDesc) {
            return false;
        }
        if (StringUtils.isNotBlank(sourceQuote) && !sourceQuote.equals(bodyQuote)
                && !continuousQuote(sourceQuote, content) && !hasOrderedBodyExcerpts(sourceQuote, content)) {
            return false;
        }
        return hasVerifiedArithmeticContradiction(bodyQuote);
    }

    static boolean hasVerifiedArithmeticContradiction(String text) {
        if (StringUtils.isBlank(text)) {
            return false;
        }
        var sub = SUBTRACTION_ARITH.matcher(text);
        while (sub.find()) {
            Double a = parseChineseOrArabicNumber(sub.group(1));
            Double b = parseChineseOrArabicNumber(sub.group(2));
            Double c = parseChineseOrArabicNumber(sub.group(3));
            if (a != null && b != null && c != null && Math.abs((a - b) - c) > 1e-6) {
                return true;
            }
        }
        var add = ADDITION_TOTAL_ARITH.matcher(text);
        while (add.find()) {
            String left = add.group(1);
            Double declaredTotal = parseChineseOrArabicNumber(add.group(2));
            if (declaredTotal == null) continue;
            var itemMatcher = ADDEND_ITEM.matcher(left);
            double sum = 0.0;
            int parts = 0;
            while (itemMatcher.find()) {
                Double v = parseChineseOrArabicNumber(itemMatcher.group(1));
                if (v != null) {
                    sum += v;
                    parts++;
                }
            }
            if (parts >= 2 && Math.abs(sum - declaredTotal) > 1e-6) {
                return true;
            }
        }
        var diff = DIFF_ARITH.matcher(text);
        while (diff.find()) {
            Double a = parseChineseOrArabicNumber(diff.group(1));
            Double b = parseChineseOrArabicNumber(diff.group(2));
            Double d = parseChineseOrArabicNumber(diff.group(3));
            if (a != null && b != null && d != null && Math.abs(Math.abs(a - b) - d) > 1e-6) {
                return true;
            }
        }
        return false;
    }

    static Double parseChineseOrArabicNumber(String raw) {
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        String s = raw.strip().replace(",", "");
        if (s.matches("\\d+(?:\\.\\d+)?")) {
            return Double.parseDouble(s);
        }
        if (s.matches("\\d+(?:\\.\\d+)?[万千百]")) {
            char unitChar = s.charAt(s.length() - 1);
            double base = Double.parseDouble(s.substring(0, s.length() - 1));
            double mult = unitChar == '万' ? 10000d : unitChar == '千' ? 1000d : 100d;
            return base * mult;
        }
        return parsePureChineseNumber(s);
    }

    private static Double parsePureChineseNumber(String s) {
        double total = 0.0;
        double section = 0.0;
        double currentDigit = 0.0;
        boolean hasDigit = false;
        double lastScale = 0.0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            int d = cnDigit(ch);
            if (d >= 0) {
                currentDigit = d;
                hasDigit = true;
                continue;
            }
            double unit = switch (ch) {
                case '十' -> 10.0;
                case '百' -> 100.0;
                case '千' -> 1000.0;
                default -> 0.0;
            };
            if (unit > 0) {
                double factor = hasDigit ? currentDigit : (ch == '十' ? 1.0 : 0.0);
                if (factor == 0.0 && !hasDigit) return null;
                section += factor * unit;
                currentDigit = 0.0;
                hasDigit = false;
                lastScale = unit;
            } else if (ch == '万' || ch == '亿') {
                double big = ch == '万' ? 10000.0 : 100000000.0;
                section += hasDigit ? currentDigit : 0.0;
                if (section == 0.0) return null;
                total += section * big;
                section = 0.0;
                currentDigit = 0.0;
                hasDigit = false;
                lastScale = big;
            } else {
                return null;
            }
        }
        if (hasDigit) {
            // 口语“一万八”“三百五”“两千五”：末位无小单位时按上一大单位的 1/10 计算
            if (lastScale >= 100.0 && currentDigit > 0) {
                if (lastScale >= 10000.0) {
                    return total + section + currentDigit * (lastScale / 10.0);
                }
                section += currentDigit * (lastScale / 10.0);
            } else {
                section += currentDigit;
            }
        }
        return total + section;
    }

    private static int cnDigit(char ch) {
        return switch (ch) {
            case '零', '〇' -> 0;
            case '一' -> 1;
            case '二', '两' -> 2;
            case '三' -> 3;
            case '四' -> 4;
            case '五' -> 5;
            case '六' -> 6;
            case '七' -> 7;
            case '八' -> 8;
            case '九' -> 9;
            default -> -1;
        };
    }

    private static List<String> splitFactEvidenceSegments(String rawFactEvidence) {
        if (StringUtils.isBlank(rawFactEvidence)) {
            return List.of();
        }
        String trimmed = rawFactEvidence.strip();
        var pair = MULTI_FACT_QUOTE_PAIR.matcher(trimmed);
        if (pair.matches()) {
            return List.of(
                    EvidenceMatch.normalize(pair.group(1)),
                    EvidenceMatch.normalize(pair.group(2)));
        }
        String[] parts = MULTI_FACT_SEPARATOR.split(trimmed, -1);
        if (parts.length < 2) {
            return List.of();
        }
        List<String> normalized = new ArrayList<>(parts.length);
        for (String part : parts) {
            String stripped = part.replaceAll(QUOTE_WRAPPER_REGEX, "").strip();
            normalized.add(EvidenceMatch.normalize(stripped));
        }
        return normalized;
    }

    private static boolean isOmissionIssue(ChapterIssueEntity issue) {
        String desc = StringUtils.defaultString(issue.getDescription());
        return desc.contains("缺失") || desc.contains("缺少过程") || desc.contains("未出现")
                || desc.contains("未交代") || desc.contains("跳过") || desc.contains("跳月") || desc.contains("过渡");
    }

    private static boolean hasOrderedBodyExcerpts(String quote, String content) {
        if (continuousQuote(quote, content)) return true;
        String[] excerpts = quote.split("…+|\\.{3,}", -1);
        if (excerpts.length < 2) return false;
        int from = 0;
        for (String excerpt : excerpts) {
            if (excerpt.codePoints().noneMatch(Character::isLetterOrDigit)) return false;
            int position = content.indexOf(excerpt, from);
            if (position < 0) return false;
            from = position + excerpt.length();
        }
        return true;
    }

    private static boolean quotesFact(String quote, List<String> facts) {
        return hasSubstantiveText(quote) && facts.stream().anyMatch(source -> source.contains(quote));
    }

    private static boolean continuousQuote(String quote, String source) {
        return hasSubstantiveText(quote) && source.contains(quote);
    }

    private static boolean hasSubstantiveText(String quote) {
        return quote.codePoints().anyMatch(Character::isLetterOrDigit);
    }

    // 机械层只确认引文出处及明确的限制措辞；人物、事项及是否越界仍由语义审校判断。
    private static final String REVEAL_ACTION =
            "(?:揭[晓示开露穿]|泄[露底]|确认|查明|坐实|知道|知晓|知情|得知|认出|识破|点破|说破|明说|说出|明言|亮明)";
    private static final String LATER_CHAPTER = "(?:下(?:一)?章|后续章节?|本章之后|第[0-9一二三四五六七八九十百]+章)";
    private static final Pattern AFFIRMATIVE_REVEAL = Pattern.compile(
            "并不是不|并非不|不是不|不得不|不能不|不可不|未尝不");
    private static final Pattern REVEAL_LIMIT = Pattern.compile(
            "(?:只(?:能|可|许|允许|到|停留在)?|仅(?:能|可|限于)?|最多|至多|仍(?:然)?|暂(?:时)?只?|保持|停留在|止于)"
                    + "(?:是|在|在于)?(?:察觉|怀疑|猜测|推测|起疑|待查|未知|疑点|不确定)"
                    + "|(?:(?:不得|不能|不可|不准|不许|不允许|不应|禁止|严禁|不要|暂不|尚未|仍未|未能|没有|来不及|并未|避免)"
                    + "(?!阻止|拦住|妨碍|阻拦|避免|禁止)[^。；！？、，,;.!?]{0,12}|不(?:作|予|再)?|未|尚不)" + REVEAL_ACTION
                    + "|(?:(?:留到|留待|留至|延至|推迟到|等到)" + LATER_CHAPTER + "(?:才|再|方可)?|"
                    + LATER_CHAPTER + "(?:才|再|方可))[^。；！？、，,;.!?]{0,8}" + REVEAL_ACTION);

    private static boolean hasKnowledgeProgressEvidence(ChapterIssueEntity issue, String content,
                                                        ChapterPlanItemEntity item, AuditEvidence evidence) {
        String body = EvidenceMatch.normalize(issue.getEvidence());
        String plan = EvidenceMatch.normalize(issue.getPlanEvidence());
        if (StringUtils.isNotBlank(issue.getFactEvidence()) || body.equals(plan) || !continuousQuote(body, content)
                || !hasSubstantiveText(plan)) return false;
        if (hasSecrecyRestriction(plan, evidence)) return true;
        if (item == null || !isRevealLimit(plan)) return false;
        Stream<String> limits = Stream.of(item.getSuspenseBeat(), item.getGoal(), item.getEndingHook());
        if (item.getKeyEvents() != null) limits = Stream.concat(limits, item.getKeyEvents().stream());
        if (item.getScenes() != null) {
            limits = Stream.concat(limits, item.getScenes().stream().filter(Objects::nonNull).map(scene -> scene.outcome()));
        }
        String quote = plan.replaceFirst("[。；！？、，,;.!?]+$", "");
        return hasSubstantiveText(quote) && limits.map(EvidenceMatch::normalize)
                .filter(field -> continuousQuote(plan, field))
                .flatMap(field -> Arrays.stream(field.split("[。；！？;.!?]+")))
                .anyMatch(clause -> clause.contains(quote) && isRevealLimit(clause));
    }

    private static boolean isRevealLimit(String text) {
        // 「不得不揭晓」是要求揭晓，不允许其中第二个“不”被识别为禁止。
        return REVEAL_LIMIT.matcher(AFFIRMATIVE_REVEAL.matcher(text).replaceAll("须")).find();
    }

    private static boolean hasSecrecyRestriction(String quote, AuditEvidence evidence) {
        List<String> terms = evidence.secrecyTerms().stream().map(EvidenceMatch::normalize).toList();
        if (terms.contains(quote)) return true;
        // 允许整行禁泄条目，但不允许引用表头、历史线索描述或解释性文字冒充限制。
        return quote.contains("禁泄：") && terms.stream().anyMatch(quote::contains)
                && StringUtils.defaultString(evidence.secrecyPrompt()).lines()
                .filter(line -> line.contains("→ 禁泄："))
                .anyMatch(line -> continuousQuote(quote, EvidenceMatch.normalize(line)));
    }

    private static void appendKnowledgeReview(StringBuilder sb, ChapterPlanItemEntity item) {
        sb.append(ChapterContract.renderKnowledgeProgress(item))
                .append("\n【知情程度核对】逐条核对计划明确要求暂留在怀疑、待查或未知的线索。")
                .append("只有同一人物、同一事项在正文中被当作已经坐实，且超过本章明确上限，")
                .append("才以 foreshadow/BLOCKING 报告提前揭晓。evidence 引用正文定论原句，")
                .append("planEvidence 逐字引用本章悬念进度、关键事件或场景结果中明确限制揭晓的原句，或【本章禁泄清单】中登记的限制或谜底词。")
                .append("不能引用上章的怀疑、普通待回收伏笔、当前计划中的叙事目标或写作提示来代替本章限制。")
                .append("planEvidence 只用于这类问题，不作为已发生事实的 factEvidence。")
                .append("也检查内心叙述的确定程度：‘特征相似，得再查’是推测；")
                .append("只有相似特征却无保留地断言‘两件东西出自同一个人’，并把共同来源作为已知前提，是确认。")
                .append("同章稍后才出现的证据也不能授权较早的定论。发现越界时指出哪一句提前、谁最早能从哪一场获知；")
                .append("同时核对作者是否允许读者先知，读者知情不能算作人物知情。")
                .append("限知视角若直接写到旁人的内心，逐字引用越界句并说明当前视角能看到的依据：")
                .append("严格限知/第一人称下整段直接描写配角内心独白或暴露非视角人物隐藏秘密的，按 aesthetic/BLOCKING 报告；")
                .append("带有外部观察锚点的揣测或偶发半句轻微滑坡按 MINOR 记录；影响揭晓程度时仍按本章揭晓上限核对。")
                .append("推测、误信、谎言和计划允许且有新依据的确认不报；摘要、待核记录与未来计划不能当成获知依据。");
    }

    private static void appendEvidenceExcerpts(StringBuilder sb, String ledgerPrompt, AuditEvidence evidence) {
        if (StringUtils.isNotBlank(ledgerPrompt)) {
            sb.append("\n\n【当前账本】\n").append(StringUtils.abbreviate(ledgerPrompt, 3000));
        }
        if (!evidence.authorFacts().isEmpty()) {
            sb.append("\n\n【已确认设定与作者纠错】\n").append(evidence.authorExcerpt());
        }
        if (StringUtils.isNotBlank(evidence.timeAnchor())) {
            sb.append("\n\n").append(evidence.timeAnchor());
        }
        if (StringUtils.isNotBlank(evidence.backstoryExcerpt())) {
            sb.append("\n\n").append(evidence.backstoryExcerpt());
        }
        if (StringUtils.isNotBlank(evidence.secrecyPrompt())) {
            sb.append("\n\n").append(evidence.secrecyPrompt());
        }
    }

    /** 修订验证输出：verdicts 与传入的 BLOCKING 列表按 index（1 起）对齐，deliveryChecks 按固定 targetId 独立对齐。 */
    public static class FixCheckOutput {
        private List<FixVerdict> verdicts;
        private Boolean continuityChecked;
        private List<ChapterIssueEntity> introducedConflicts;
        private List<ChapterIssueEntity> explanationIssues;
        private List<CausalVerdict> deliveryChecks;
        private JsonNode mechanismUsage;

        public List<ChapterIssueEntity> getExplanationIssues() { return explanationIssues; }
        public void setExplanationIssues(List<ChapterIssueEntity> value) { explanationIssues = value; }

        public List<CausalVerdict> getDeliveryChecks() { return deliveryChecks; }
        public void setDeliveryChecks(List<CausalVerdict> value) { deliveryChecks = value; }

        public Boolean getContinuityChecked() { return continuityChecked; }
        public void setContinuityChecked(Boolean value) { continuityChecked = value; }
        public List<ChapterIssueEntity> getIntroducedConflicts() { return introducedConflicts; }
        public void setIntroducedConflicts(List<ChapterIssueEntity> value) { introducedConflicts = value; }

        public List<FixVerdict> getVerdicts() {
            return verdicts;
        }

        public void setVerdicts(List<FixVerdict> verdicts) {
            this.verdicts = verdicts;
        }

        /** 普通问题 fixed 无需缺席证据；交付结论必须另外核对 deliveryChecks，不能以 fixed=true 代替。 */
        public record FixVerdict(int index, boolean fixed, String evidence) {
        }
    }

    /**
     * 修订验证结果：{@code unfixed} 是"仍未修复"的子集，{@code degraded} 表示**这次验证根本没跑成**。
     *
     * 两者必须区分：基础设施抖动（网关异常/超时）不代表稿件存在内容缺陷，
     * 不应记成质量债并回灌给写手；验证未完成与确认问题仍未修复是不同结论。
     *
     * 保守偏向不变：{@code degraded=true} 时 {@code unfixed} 仍原样带回上一轮全部 BLOCKING
     * （不放行未验证的稿），差别只在于调用方**不得把它记成质量债**。
     */
    public record FixVerification(List<ChapterIssueEntity> unfixed, boolean degraded, DeliveryReview deliveryReview,
                                  boolean introducedFactConflict, List<ChapterIssueEntity> explanationIssues,
                                  MechanismUsageReview.Status mechanismUsage, String mechanismUsageEvidence) {
        public FixVerification(List<ChapterIssueEntity> unfixed, boolean degraded, DeliveryReview deliveryReview,
                               boolean introducedFactConflict, List<ChapterIssueEntity> explanationIssues,
                               MechanismUsageReview.Status mechanismUsage) {
            this(unfixed, degraded, deliveryReview, introducedFactConflict, explanationIssues, mechanismUsage, null);
        }

        public FixVerification(List<ChapterIssueEntity> unfixed, boolean degraded, DeliveryReview deliveryReview,
                               boolean introducedFactConflict, List<ChapterIssueEntity> explanationIssues) {
            this(unfixed, degraded, deliveryReview, introducedFactConflict, explanationIssues, null, null);
        }

        public FixVerification(List<ChapterIssueEntity> unfixed, boolean degraded) {
            this(unfixed, degraded, null);
        }

        public FixVerification(List<ChapterIssueEntity> unfixed, boolean degraded, DeliveryReview deliveryReview) {
            this(unfixed, degraded, deliveryReview, false);
        }

        public FixVerification(List<ChapterIssueEntity> unfixed, boolean degraded, DeliveryReview deliveryReview,
                               boolean introducedFactConflict) {
            this(unfixed, degraded, deliveryReview, introducedFactConflict, List.of());
        }

        static FixVerification verified(List<ChapterIssueEntity> unfixed) {
            return new FixVerification(unfixed, false);
        }
    }

    private static final JsonMapper STRICT_FIX_MAPPER = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();
    private static final BeanOutputConverter<FixCheckOutput> FIX_CONVERTER =
            new BeanOutputConverter<>(FixCheckOutput.class,
                    JsonMapper.builder().enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS).build());
    private record LegacyFixOutput(List<FixCheckOutput.FixVerdict> verdicts, Boolean continuityChecked,
                                   List<ChapterIssueEntity> introducedConflicts,
                                   List<ChapterIssueEntity> explanationIssues) { }
    private record LegacyFixWithMechanismOutput(List<FixCheckOutput.FixVerdict> verdicts, Boolean continuityChecked,
                                                List<ChapterIssueEntity> introducedConflicts,
                                                List<ChapterIssueEntity> explanationIssues,
                                                MechanismUsageOutput mechanismUsage) { }
    private record DeliveryFixWithMechanismOutput(List<FixCheckOutput.FixVerdict> verdicts, Boolean continuityChecked,
                                                  List<ChapterIssueEntity> introducedConflicts,
                                                  List<ChapterIssueEntity> explanationIssues,
                                                  List<CausalVerdict> deliveryChecks,
                                                  MechanismUsageOutput mechanismUsage) { }
    private static final String LEGACY_FIX_FORMAT = new BeanOutputConverter<>(LegacyFixOutput.class).getFormat();
    private static final String LEGACY_FIX_WITH_MECHANISM_FORMAT =
            new BeanOutputConverter<>(LegacyFixWithMechanismOutput.class).getFormat();
    private static final String DELIVERY_FIX_WITH_MECHANISM_FORMAT =
            new BeanOutputConverter<>(DeliveryFixWithMechanismOutput.class).getFormat();

    /**
     * 修订稿复审（A3 验证化，docs/enhancement-plan.md）：不再全章重审——开放任务方差大，
     * 二轮翻案即"修订拉锯"。改为逐条验证上一轮 BLOCKING 是否已修复：任务窄、判据明，
     * 判定稳定性远高于开放式重审。
     *
     * 保守语义：未确认已修复 = 仍未修复——模型输出缺条目、验证调用解析失败
     * 均按 UNFIXED 处理并留痕（复核的失败模式应偏向"多修一轮"而非"漏放 BLOCKING"，
     * 与审校侧"宁可漏报不可错报"是同一条保守哲学在复核层的镜像）。
     * 返回仍未修复的子集（原 issue 对象原样返回）；全部修复返回空列表。
     *
     * 失败语义：**不抛异常**。两次尝试均无法解析、
     * 或调用本身异常时，返回 {@code degraded=true} 并原样带回全部 BLOCKING——内容侧仍按
     * "视为未修复"保守处理（不放行未验证的稿），但调用方必须把"未验证"与"确认未修复"分开，
     * **不得记入质量债**（记债会把基础设施抖动写成内容缺陷，再回灌给写手）。
     * 此前这里写着"与 {@link #audit} 一致抛 AppException 终止本批"，与实现不符，已按实现改正。
     */
    public FixVerification verifyFixes(StoryVO storyVO,
                                       ChapterPlanItemEntity item,
                                       String revisedContent,
                                       List<ChapterIssueEntity> blocking,
                                       String ledgerPrompt,
                                       StyleStatEntity styleStat,
                                       int globalNo) {
        return verifyFixes(storyVO, item, revisedContent, blocking, ledgerPrompt, styleStat, globalNo, null, List.of());
    }

    public FixVerification verifyFixes(StoryVO storyVO, ChapterPlanItemEntity item, String revisedContent,
                                       List<ChapterIssueEntity> blocking, String ledgerPrompt, StyleStatEntity styleStat,
                                       int globalNo, cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext writerContext) {
        return verifyFixes(storyVO, item, revisedContent, blocking, ledgerPrompt, styleStat, globalNo, writerContext, List.of());
    }

    public FixVerification verifyFixes(StoryVO storyVO, ChapterPlanItemEntity item, String revisedContent,
                                       List<ChapterIssueEntity> blocking, String ledgerPrompt, StyleStatEntity styleStat,
                                       int globalNo, cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext writerContext,
                                       List<String> reviewCandidates) {
        return verifyFixes(storyVO, item, revisedContent, blocking, ledgerPrompt, styleStat, globalNo,
                writerContext, reviewCandidates, null);
    }

    public FixVerification verifyFixes(StoryVO storyVO, ChapterPlanItemEntity item, String revisedContent,
                                       List<ChapterIssueEntity> blocking, String ledgerPrompt, StyleStatEntity styleStat,
                                       int globalNo, RewriteContext writerContext, List<String> reviewCandidates,
                                       DeliveryReviewPolicy.Request request) {
        return verifyFixes(storyVO, item, revisedContent, blocking, ledgerPrompt, styleStat, globalNo,
                writerContext, reviewCandidates, request,
                AuditEvidence.legacy(writerContext == null ? null : writerContext.authorFacts(), ledgerPrompt));
    }

    public FixVerification verifyFixes(StoryVO storyVO, ChapterPlanItemEntity item, String revisedContent,
                                       List<ChapterIssueEntity> blocking, String ledgerPrompt, StyleStatEntity styleStat,
                                       int globalNo, RewriteContext writerContext, List<String> reviewCandidates,
                                       DeliveryReviewPolicy.Request request, AuditEvidence evidence) {
        List<String> candidates = reviewCandidates == null
                ? List.of() : reviewCandidates.stream().filter(StringUtils::isNotBlank).toList();
        List<ChapterIssueEntity> checks = new ArrayList<>(blocking == null ? List.of() : blocking);
        for (String event : candidates) {
            checks.add(ChapterIssueEntity.builder().dimension(PLAN_INTEGRITY_DIMENSION).severity("BLOCKING")
                    .description("修订后计划事件完整性：该事件被保留，或有事实依据地修正而不是被直接删除：" + event)
                    .evidence(event).build());
        }
        RewriteContext verificationContext = writerContext == null && !candidates.isEmpty()
                ? new RewriteContext(null, null, null) : writerContext;
        return request == null
                ? verifyFixesInternal(storyVO, item, revisedContent, checks, ledgerPrompt, globalNo,
                        verificationContext, evidence)
                : verifyFixesWithDelivery(storyVO, item, revisedContent, checks, ledgerPrompt, globalNo,
                        verificationContext, request, evidence);
    }

    private FixVerification verifyFixesWithDelivery(StoryVO storyVO, ChapterPlanItemEntity item, String revisedContent,
                                                    List<ChapterIssueEntity> checks, String ledgerPrompt, int globalNo,
                                                    RewriteContext writerContext, DeliveryReviewPolicy.Request request,
                                                    AuditEvidence evidence) {
        checkCancellation(request, writerContext);
        if (!requestMatches(request, item, revisedContent, globalNo)) {
            return new FixVerification(checks, true, DeliveryReviewPolicy.unavailable(request,
                    "DELIVERY_VERSION_MISMATCH: 修订稿或计划与冻结核验请求不一致"));
        }
        DeliveryReview review = DeliveryReviewPolicy.unavailable(request, "DELIVERY_UNAVAILABLE: 修订核验尚未完成");
        String diagnostic = null;
        // 即使 checks=[] 也必须核验当前修订稿的完整交付清单，不能沿用旧稿 PASS。
        for (int attempt = 1; attempt <= 2; attempt++) {
            checkCancellation(request, writerContext);
            String raw;
            try {
                raw = llmGateway.complete(storyVO.getModule(), LlmCall.builder()
                        .userPrompt(withRetryDiagnostic(buildFixVerifyPrompt(checks, revisedContent, ledgerPrompt,
                                item, writerContext, request, evidence), diagnostic))
                        .label("audit-verify-第" + globalNo + "章")
                        .scene(ModelScene.CHAPTER_AUDIT)
                        .build());
            } catch (Exception failure) {
                rethrowControlSignal(failure);
                checkCancellation(request, writerContext);
                diagnostic = failureDiagnostic("DELIVERY_VERIFY_UNAVAILABLE", failure);
                review = DeliveryReviewPolicy.unavailable(request, diagnostic);
                log.warn("交付复验第 {}/2 次调用异常，chapterNo: {}", attempt, globalNo, failure);
                if (!LlmErrorClassifier.classify(failure).isRetryable()) break;
                continue;
            }
            checkCancellation(request, writerContext);
            List<ChapterIssueEntity> unfixed = null;
            boolean introducedFactConflict = false;
            List<ChapterIssueEntity> explanationIssues = List.of();
            MechanismUsageCheck mechanismUsage = new MechanismUsageCheck(null, null);
            try {
                FixCheckOutput output = readStrictFixOutput(readStrictObject(raw), checks.size(), writerContext != null);
                mechanismUsage = readMechanismUsage(evidence, output.mechanismUsage, revisedContent);
                unfixed = resolveUnfixed(checks, output.getVerdicts(), revisedContent, globalNo);
                if (writerContext != null) {
                    introducedFactConflict = addIntroducedConflicts(unfixed, output.getIntroducedConflicts(),
                            revisedContent, writerContext, item, evidence, globalNo, true);
                    explanationIssues = checkedExplanationIssues(output, revisedContent);
                }
                review = DeliveryReviewPolicy.consume(request, output.getDeliveryChecks());
                diagnostic = reviewDiagnostic(review);
            } catch (Exception invalid) {
                rethrowControlSignal(invalid);
                checkCancellation(request, writerContext);
                diagnostic = failureDiagnostic("DELIVERY_VERIFY_PROTOCOL", invalid);
                review = DeliveryReviewPolicy.unavailable(request, diagnostic);
            }
            checkCancellation(request, writerContext);
            if (!review.unknown()) {
                log.info("修订验证及交付核验完成，chapterNo: {}, 未修复: {}, delivery: {}",
                        globalNo, unfixed.size(), review.status());
                // ISSUE 是有效内容结论，不是基础设施降级；旧 fixed 不为交付 PASS 提供授权。
                return new FixVerification(unfixed, false, review, introducedFactConflict, explanationIssues,
                        mechanismUsage.status(), mechanismUsage.evidence());
            }
            log.warn("交付复验第 {}/2 次未完成，chapterNo: {}，{}", attempt, globalNo, diagnostic);
        }
        checkCancellation(request, writerContext);
        return new FixVerification(checks, true, review);
    }

    private static FixCheckOutput readStrictFixOutput(JsonNode root, int checkCount, boolean continuityRequired)
            throws JsonProcessingException {
        JsonNode verdicts = requireArray(root, "verdicts");
        Set<Integer> indices = new HashSet<>();
        for (JsonNode verdict : verdicts) {
            JsonNode index = verdict.get("index"), fixed = verdict.get("fixed");
            if (!verdict.isObject() || index == null || !index.isIntegralNumber() || !index.canConvertToInt()
                    || index.intValue() < 1 || index.intValue() > checkCount || !indices.add(index.intValue())
                    || fixed == null || !fixed.isBoolean()) {
                throw new IllegalArgumentException("verdicts 必须逐项包含唯一合法 index 与布尔 fixed，不可省略/重复/增添索引");
            }
        }
        if (indices.size() != checkCount) {
            throw new IllegalArgumentException("verdicts 覆盖不完整：需要 " + checkCount + " 条，实际 " + indices.size());
        }
        FixCheckOutput output = new FixCheckOutput();
        output.mechanismUsage = root.get("mechanismUsage");
        output.setVerdicts(Arrays.asList(DELIVERY_MAPPER.treeToValue(verdicts, FixCheckOutput.FixVerdict[].class)));
        if (continuityRequired) {
            JsonNode checked = root.get("continuityChecked");
            if (checked == null || !checked.isBoolean() || !checked.booleanValue()) {
                throw new IllegalArgumentException("必须显式返回 continuityChecked=true 并完成修订连续性核对");
            }
            output.setContinuityChecked(true);
            output.setIntroducedConflicts(readIssues(root, "introducedConflicts"));
            if (root.path("explanationIssues").isArray()) {
                try {
                    output.setExplanationIssues(readIssues(root, "explanationIssues"));
                } catch (IllegalArgumentException | JsonProcessingException ignored) {
                    // 编辑意见无效不影响交付或事实复核。
                }
            }
        }
        output.setDeliveryChecks(readDeliveryChecks(root));
        return output;
    }

    private FixVerification verifyFixesInternal(StoryVO storyVO, ChapterPlanItemEntity item, String revisedContent,
                                                List<ChapterIssueEntity> checks, String ledgerPrompt, int globalNo,
                                                RewriteContext writerContext, AuditEvidence evidence) {
        if (checks.isEmpty() && writerContext == null && !evidence.checksMechanismUsage()) {
            return FixVerification.verified(List.of());
        }
        String diagnostic = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            checkCancellation(null, writerContext);
            try {
                String verifyPrompt = withRetryDiagnostic(
                        buildFixVerifyPrompt(checks, revisedContent, ledgerPrompt, item, writerContext, null, evidence),
                        diagnostic);
                String raw = llmGateway.complete(storyVO.getModule(), LlmCall.builder()
                        .userPrompt(verifyPrompt)
                        .label("audit-verify-第" + globalNo + "章")
                        .scene(ModelScene.CHAPTER_AUDIT)
                        .build());
                FixCheckOutput output = JsonParseFallback.parseComplete(raw,
                        json -> tryConvertStrictFix(json, evidence.checksMechanismUsage()));
                checkCancellation(null, writerContext);
                if (output != null && output.getVerdicts() != null) {
                    List<ChapterIssueEntity> unfixed = resolveUnfixed(checks, output.getVerdicts(), revisedContent, globalNo);
                    boolean introducedFactConflict = false;
                    if (writerContext != null) {
                        if (!Boolean.TRUE.equals(output.getContinuityChecked()) || output.getIntroducedConflicts() == null) {
                            log.warn("第 {} 章修订新增连续性核对缺失，不当作验证通过", globalNo);
                            diagnostic = "必须显式返回 continuityChecked=true 与 introducedConflicts 数组";
                            continue;
                        }
                        introducedFactConflict = addIntroducedConflicts(unfixed, output.getIntroducedConflicts(),
                                revisedContent, writerContext, item, evidence, globalNo, false);
                    }
                    log.info("修订验证完成，chapterNo: {}, 待验证 {} 条，未修复 {} 条",
                            globalNo, checks.size(), unfixed.size());
                    var mechanismUsage = readMechanismUsage(evidence, output.mechanismUsage, revisedContent);
                    return new FixVerification(unfixed, false, null, introducedFactConflict,
                            writerContext == null ? List.of() : checkedExplanationIssues(output, revisedContent),
                            mechanismUsage.status(), mechanismUsage.evidence());
                }
                diagnostic = StringUtils.isBlank(raw) ? "模型返回空内容" : "输出 JSON 未闭合或缺少完整 verdicts 数组";
                log.warn("修订验证第 {}/2 次输出无法解析，chapterNo: {}", attempt, globalNo);
            } catch (Exception e) {
                rethrowControlSignal(e);
                checkCancellation(null, writerContext);
                diagnostic = failureDiagnostic("VERIFY_UNAVAILABLE", e);
                log.warn("修订验证第 {}/2 次尝试异常，chapterNo: {}", attempt, globalNo, e);
                if (!LlmErrorClassifier.classify(e).isRetryable()) break;
            }
        }
        // 验证没跑成 ≠ 没修好：内容侧仍保守（把上一轮 BLOCKING 原样带回、不放行未验证稿），
        // 但以 degraded 标记与"确认未修复"区分开，调用方据此不落质量债。
        // 可 grep AUDIT_VERIFY_DEGRADED 定位本批哪些章是"未验证"而非"未修复"
        log.warn("AUDIT_VERIFY_DEGRADED 修订验证彻底失败，chapterNo: {}，"
                + "按保守处理带回 {} 条 BLOCKING（标记为【未验证】，不得记入质量债）",
                globalNo, checks.size());
        return new FixVerification(new ArrayList<>(checks), true);
    }

    private boolean addIntroducedConflicts(List<ChapterIssueEntity> unfixed, List<ChapterIssueEntity> conflicts,
                                           String revisedContent, RewriteContext writerContext, ChapterPlanItemEntity item,
                                           AuditEvidence evidence, int globalNo, boolean strictDelivery) {
        String content = EvidenceMatch.normalize(revisedContent);
        List<String> facts = Stream.concat(evidence.factSources(),
                        Stream.of(writerContext.original(), writerContext.beforePolish())
                                .filter(java.util.Objects::nonNull).map(ChapterManuscript::content))
                .map(EvidenceMatch::normalize).toList();
        int before = unfixed.size();
        for (ChapterIssueEntity conflict : conflicts) {
            if (conflict == null || StringUtils.isBlank(conflict.getDescription())) {
                if (strictDelivery) {
                    throw new IllegalArgumentException("introducedConflicts 缺少描述或正文证据");
                }
                log.warn("第 {} 章修订复核跳过缺少描述的 introducedConflicts 条目", globalNo);
                continue;
            }
            cleanIssueDescription(conflict);
            String quote = EvidenceMatch.normalize(conflict.getEvidence());
            boolean knowledgeProgress = conflict.getPlanEvidence() != null;
            if (!continuousQuote(quote, content)
                    && (knowledgeProgress || !isOmissionIssue(conflict) || !hasOrderedBodyExcerpts(quote, content))) {
                if (strictDelivery) {
                    throw new IllegalArgumentException("introducedConflicts 原文证据未命中修订稿");
                }
                log.warn("第 {} 章修订复核忽略未命中修订稿的 introducedConflicts 噪音（evidence={}）",
                        globalNo, StringUtils.abbreviate(conflict.getEvidence(), 80));
                continue;
            }
            boolean supported = knowledgeProgress ? hasKnowledgeProgressEvidence(conflict, content, item, evidence)
                    : hasFactEvidence(conflict, content, facts, evidence);
            if (!supported) {
                log.info("第 {} 章修订新增冲突待核实，未命中既定事实的连续原句", globalNo);
                continue;
            }
            conflict.setDimension(knowledgeProgress ? "foreshadow" : "continuity");
            conflict.setSeverity("BLOCKING");
            unfixed.add(conflict);
        }
        return unfixed.size() > before;
    }

    /** 未确认已修复 = 仍未修复：缺条目按 UNFIXED；UNFIXED 证据校验失败不降级（会漏放 BLOCKING），仅留痕 */
    private List<ChapterIssueEntity> resolveUnfixed(List<ChapterIssueEntity> blocking,
                                                    List<FixCheckOutput.FixVerdict> verdicts,
                                                    String revisedContent, int globalNo) {
        Map<Integer, FixCheckOutput.FixVerdict> byIndex = new java.util.HashMap<>();
        for (FixCheckOutput.FixVerdict verdict : verdicts) {
            if (verdict != null && verdict.index() > 0) {
                byIndex.put(verdict.index(), verdict);
            }
        }
        List<ChapterIssueEntity> unfixed = new ArrayList<>();
        for (int i = 0; i < blocking.size(); i++) {
            ChapterIssueEntity issue = blocking.get(i);
            FixCheckOutput.FixVerdict verdict = byIndex.get(i + 1);
            if (verdict != null && verdict.fixed()) {
                log.info("第 {} 章复核确认已修复（{}）：{}", globalNo,
                        nullToBlank(issue.getDimension()),
                        StringUtils.abbreviate(StringUtils.defaultString(issue.getDescription()), 60));
                continue;
            }
            if (verdict != null && StringUtils.isNotBlank(verdict.evidence())) {
                String normalizedContent = EvidenceMatch.normalize(revisedContent);
                if (!EvidenceMatch.segmentsContained(verdict.evidence(), normalizedContent)) {
                    log.info("第 {} 章复核 UNFIXED 证据未命中修订稿（按仍未修复处理，留痕）：{}",
                            globalNo, StringUtils.abbreviate(verdict.evidence(), 100));
                } else {
                    unfixed.add(ChapterIssueEntity.builder()
                            .dimension(issue.getDimension())
                            .severity(issue.getSeverity())
                            .evidence(verdict.evidence())
                            .factEvidence(issue.getFactEvidence())
                            .planEvidence(issue.getPlanEvidence())
                            .contextEvidence(issue.getContextEvidence())
                            .description(issue.getDescription())
                            .suggestion(issue.getSuggestion())
                            .factEvidenceVerified(issue.isFactEvidenceVerified())
                            .build());
                    continue;
                }
            }
            unfixed.add(issue);
        }
        return unfixed;
    }

    String buildFixVerifyPrompt(List<ChapterIssueEntity> blocking, String revisedContent,
                                String ledgerPrompt, ChapterPlanItemEntity item,
                                RewriteContext writerContext, DeliveryReviewPolicy.Request request,
                                AuditEvidence evidence) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是审校复核员。对照【判定口径】与【输出格式】，逐条核对修订稿是否修复待验证问题，并完成连续性或交付核验。")
                .append("\n\n判定口径：")
                .append(request == null
                        ? "\n- fixed=true：修订稿中该问题已不再成立（事实已改正/关键事件已补足/结尾悬念已呼应/视角已收拢）。修复不需要证据；拿不准一律 false。"
                        : "\n- fixed=true：普通七维问题已不再成立，不要求为问题缺席另举证；拿不准一律 false。"
                                + "plan-delivery 的修复只由当前修订稿的 deliveryChecks 判断，不能用无证据 fixed=true 作为交付证明。")
                .append(request == null
                        ? "\n- fixed=false：问题仍然成立或只被部分修复。此时 evidence 必须逐字摘自修订稿中问题仍然存在的位置（≤80 字，中间省略用……）。"
                        : "\n- fixed=false：问题仍然成立或只被部分修复，evidence 引用当前修订稿的问题位置。"
                                + "若 plan-delivery 事件完全缺席，旧条目可不填正文引文；在 deliveryChecks 用 MISSING_DELIVERY 提供计划锚、全文核对理由和修复目标，不得捏造不存在的正文。")
                .append(writerContext == null
                        ? "\n- 只验证列出的条目，不新增问题，不改变条目顺序。"
                        : "\n- 列出条目逐项验证。修订直接引入的连续性冲突放在 introducedConflicts，不改原条目顺序。");
        if (writerContext != null) {
            sb.append("\n【修订影响范围连续性核对】只核对修订涉及的时间、位置、物品身份与去向、承诺履行和保密状态，")
                    .append("成交条款的单位、收付方向和实际交割，能力的启动、停止及冷却条件，人物当时掌握的信息，")
                    .append("以及这些改动前后的直接衔接。不以引文存在证明因果成立。")
                    .append("只有修订直接引入的明确矛盾才报告。evidence 引用修订稿连续原句；确有过程断档，可用省略号连接有序原句。")
                    .append("factEvidence 逐字引用已确认设定、时序、实际前情、当前账本、修订稿另一处事实或修订前已成立且应保留的事实。")
                    .append("确需两到三处共同作证时，用省略号分隔。description 只写单条结论，最多 150 字。")
                    .append("冻结写作依据中的大纲、设计卡、未兑现计划和资料建议不可作为出处。")
                    .append("修订明确新引入的提前揭晓也放入 introducedConflicts，改用 planEvidence。")
                    .append("正常解决旧问题、人物猜测、间隔不明或仅仅写得简短都不是新增矛盾。")
                    .append("\n【计划完整性核验】标记为“修订后计划事件完整性”的条目，只有事件仍以不同措辞交付、")
                    .append("或依据冻结事实作了合法修正才可判 fixed；直接删除、只留片段或拿不准均判 false。")
                    .append("\n输出 continuityChecked=true，并提供 introducedConflicts 数组；没有新增冲突显式输出[]，不能省略。")
                    .append("\n【修订稿意图复述 A5】只用当前修订稿核对这一项，")
                    .append("结果单列 explanationIssues 数组。").append(EXPLANATION_REVIEW);
        }
        sb.append(DISCLOSURE_REVIEW);
        if (request == null) {
            sb.append(DeliveryReviewPolicy.verificationReviewInstructions())
                    .append("\n仅按此次待复核条目与修订影响范围核验上述问题，不扩成全章新审。");
        } else {
            sb.append("\n交付核验只引用下方【修订稿】，冻结依据与修订前版本仅作连续性对照，不是当前交付证据。")
                    .append("必要过程与结果已兑现但简短仍属程度问题；计划承诺的必要过程未兑现不能以展开不足豁免，")
                    .append("也不强制对白、动作展示或扩写。");
        }
        boolean checkMechanism = evidence.checksMechanismUsage();
        String fixFormatSpec = request == null
                ? (checkMechanism ? LEGACY_FIX_WITH_MECHANISM_FORMAT : LEGACY_FIX_FORMAT)
                : (checkMechanism ? DELIVERY_FIX_WITH_MECHANISM_FORMAT : FIX_CONVERTER.getFormat());
        sb.append("\n\n请严格按照以下 JSON 格式输出：\n")
                .append(fixFormatSpec);
        if (request != null) {
            sb.append(checkMechanism
                            ? "\n同一个完整 JSON 对象显式提供 verdicts、deliveryChecks 数组与 mechanismUsage 对象（无旧问题则 verdicts=[]）。"
                            : "\n同一个完整 JSON 对象显式提供 verdicts 与 deliveryChecks 数组（无旧问题则 verdicts=[]）。")
                    .append("旧条目按原 index 返回，不得与 targetId 混用；不能因 fixed=true 省略固定清单。")
                    .append("只报告模型核验字段，不自报 deliveryReview/最终状态/hash；禁止重复键、截断或尾随说明。");
        }

        appendMechanismUsageCheck(sb, evidence, "【修订稿】");
        if (blocking.isEmpty()) {
            sb.append("\n\n【待复核问题】本轮没有旧 BLOCKING 条目，输出 verdicts=[]，仍须完成连续性或交付核验。");
        } else {
            sb.append("\n\n【待复核问题】修订稿声称已修复以下 ").append(blocking.size()).append(" 条 BLOCKING 问题：");
        }
        for (int i = 0; i < blocking.size(); i++) {
            ChapterIssueEntity issue = blocking.get(i);
            sb.append("\n").append(i + 1).append(". 【").append(nullToBlank(issue.getDimension()))
                    .append("】").append(nullToBlank(issue.getDescription()));
            if (StringUtils.isNotBlank(issue.getEvidence())) {
                sb.append("\n   原问题证据：").append(issue.getEvidence());
            }
            if (StringUtils.isNotBlank(issue.getFactEvidence())) {
                sb.append("\n   既定事实原句：").append(issue.getFactEvidence());
            }
            if (StringUtils.isNotBlank(issue.getPlanEvidence())) {
                sb.append("foreshadow".equalsIgnoreCase(issue.getDimension()) ? "\n   本章揭晓上限原句：" : "\n   本章交付义务原句：")
                        .append(issue.getPlanEvidence());
            }
        }
        boolean hasScenes = (request != null || writerContext != null)
                && item.getScenes() != null && !item.getScenes().isEmpty();
        sb.append("\n\n【本章计划】")
                .append("\n目标：").append(nullToBlank(item.getGoal()));
        if (StringUtils.isNotBlank(item.getTimeAdvance())) {
            sb.append("\n时间推进：").append(item.getTimeAdvance().strip());
        }
        if (!hasScenes && item.getKeyEvents() != null && !item.getKeyEvents().isEmpty()) {
            sb.append("\n关键事件：").append(joinList(item.getKeyEvents()));
        }
        sb.append("\n结尾悬念：").append(nullToBlank(evidence.endingForAudit(item.getEndingHook())));
        if (evidence.writerEnding() != null) appendActionReviewBoundary(sb);
        if (hasScenes) {
            var displayScenes = evidence.verifiedScenes() != null ? evidence.verifiedScenes() : item.getScenes();
            sb.append("\n\n").append(ScenePlanPolicy.renderCompact(displayScenes, evidence.verifiedPlanFacts()));
        }
        appendEvidenceExcerpts(sb, ledgerPrompt, evidence);
        if (writerContext != null) {
            appendKnowledgeReview(sb, item);
            String compactedWriterPrompt = compactWriterReference(writerContext.writerUserPrompt());
            if (StringUtils.isNotBlank(compactedWriterPrompt)) {
                sb.append("\n【冻结写作依据】\n").append(compactedWriterPrompt);
            }
            if (request != null && StringUtils.isNotBlank(writerContext.writerSystemPrompt())) {
                sb.append("\n【冻结写作约束】\n").append(writerContext.writerSystemPrompt());
            }
            if (writerContext.original() != null) {
                sb.append("\n【修订前版本】\n")
                        .append(renderCompactBeforeVersion(writerContext.original().content(), revisedContent));
            }
            if (writerContext.beforePolish() != null) {
                sb.append("\n【同轮整章重写·精修前版本】\n")
                        .append(renderCompactBeforeVersion(writerContext.beforePolish().content(), revisedContent))
                        .append("\n用修订前版本和冻结事实核对旧问题。另将精修稿与本轮精修前版本对照，")
                        .append("核对精修有没有改变本轮已写清的行动、因果、关键状态或交付。")
                        .append("精修前稿中的说法仍受作者设定和既定事实约束。")
                        .append("精修改变或删掉应保留的事实时，放入 introducedConflicts，factEvidence 引用精修前稿的连续原句。");
            }
        }
        if (request != null) {
            sb.append(DeliveryReviewPolicy.prompt(request));
        }
        sb.append("\n\n【修订稿】\n").append(revisedContent);
        return sb.toString();
    }

    private static void appendActionReviewBoundary(StringBuilder sb) {
        sb.append("\n章末提示可以调整表达；固定交付义务仍按独立清单核对。")
                .append("以当前正文判断行动实际发生的条件、回应和结果。允许角色有依据地改变决定；")
                .append("若后续行动仍依赖正文已经取消或未取得的结果，引用实际前后相关原句判断。\n");
    }

    private static final int MAX_WRITER_REF_CHARS = 2_000;
    private static final int DIFF_FOLD_THRESHOLD_CHARS = 800;
    private static final int MAX_FULL_REWRITE_BEFORE_CHARS = 4_000;
    private static final Pattern PARAGRAPH_SPLIT = Pattern.compile("\\r?\\n\\s*\\r?\\n");
    private static final Pattern RULE_BANNER_PATTERN = Pattern.compile(
            "(?:====\\s*交付与事实约束优先[^\\r\\n]*====|【语感与对白节奏示范[^\\r\\n]*】)\\r?\\n");

    /** 剥离冻结依据中重复注入的技法/动态资料块，并收敛总长度以防复审 Prompt 膨胀。 */
    static String compactWriterReference(String writerUserPrompt) {
        if (StringUtils.isBlank(writerUserPrompt)) {
            return writerUserPrompt;
        }
        String trimmed = writerUserPrompt.strip();
        String stripped = trimmed;
        var matcher = RULE_BANNER_PATTERN.matcher(trimmed);
        if (matcher.find()) {
            int bannerStart = matcher.start();
            // 前缀模式恒从开头注入；bannerStart > 0 说明前面是核心业务上下文，按后缀模式直接截去规则块。
            if (bannerStart == 0) {
                int bodyIdx = Math.max(-1, trimmed.indexOf("\n\n类型："));
                int reqIdx = trimmed.indexOf("\n\n请按下面的材料");
                int cut = bodyIdx >= 0 && reqIdx >= 0 ? Math.min(bodyIdx, reqIdx) : Math.max(bodyIdx, reqIdx);
                if (cut < 0) {
                    int ruleEnd = trimmed.lastIndexOf("\n\n---\n\n");
                    if (ruleEnd > bannerStart) {
                        int afterLastRule = trimmed.indexOf("\n\n", ruleEnd + 7);
                        if (afterLastRule > 0) {
                            cut = afterLastRule;
                        }
                    }
                }
                if (cut > 0) {
                    stripped = trimmed.substring(cut).strip();
                }
            } else {
                stripped = trimmed.substring(0, bannerStart).strip();
            }
            if (stripped.isBlank()) {
                stripped = trimmed;
            }
        }
        if (stripped.length() <= MAX_WRITER_REF_CHARS) {
            return stripped;
        }
        int cut = stripped.lastIndexOf('\n', MAX_WRITER_REF_CHARS);
        if (cut < MAX_WRITER_REF_CHARS / 2) {
            cut = MAX_WRITER_REF_CHARS;
        }
        return stripped.substring(0, cut).stripTrailing() + "\n[冻结写作依据已按预算裁剪]";
    }

    private FixCheckOutput tryConvertStrictFix(String raw, boolean checkMechanismUsage) {
        try {
            if (!checkMechanismUsage) return STRICT_FIX_MAPPER.readValue(raw, FixCheckOutput.class);
            JsonNode root = STRICT_FIX_MAPPER.readTree(raw);
            var output = STRICT_FIX_MAPPER.treeToValue(root, FixCheckOutput.class);
            if (output != null) output.mechanismUsage = root.get("mechanismUsage");
            return output;
        } catch (Exception e) {
            return null;
        }
    }

    private static final Pattern LINE_SPLIT = Pattern.compile("\\r?\\n");

    /** 长稿局部修订时按有序段 LCS 折叠未改动段落；整章大改时保留首尾锚点窗口。 */
    static String renderCompactBeforeVersion(String before, String revised) {
        if (before == null || before.length() <= DIFF_FOLD_THRESHOLD_CHARS || StringUtils.isBlank(revised)) {
            return before;
        }
        String strippedBefore = before.strip();
        String strippedRevised = revised.strip();
        Pattern splitPattern = PARAGRAPH_SPLIT;
        String[] rawBefore = splitPattern.split(strippedBefore);
        if (rawBefore.length <= 1 && strippedBefore.indexOf('\n') >= 0) {
            splitPattern = LINE_SPLIT;
            rawBefore = splitPattern.split(strippedBefore);
        }
        List<String> bList = new ArrayList<>();
        for (String p : rawBefore) {
            String norm = p.strip();
            if (!norm.isEmpty()) bList.add(norm);
        }
        List<String> rList = new ArrayList<>();
        for (String p : splitPattern.split(strippedRevised)) {
            String norm = p.strip();
            if (!norm.isEmpty()) rList.add(norm);
        }
        int m = bList.size(), n = rList.size();
        int unchangedChars = 0;
        int totalChars = 0;
        for (String p : bList) totalChars += p.length();
        boolean[] unchanged = new boolean[m];
        if (m > 0 && n > 0 && (long) m * n <= 250_000L) {
            int[][] dp = new int[m + 1][n + 1];
            for (int i = m - 1; i >= 0; i--) {
                String bp = bList.get(i);
                for (int j = n - 1; j >= 0; j--) {
                    if (bp.equals(rList.get(j))) {
                        dp[i][j] = dp[i + 1][j + 1] + 1;
                    } else {
                        dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
                    }
                }
            }
            int i = 0, j = 0;
            while (i < m && j < n) {
                if (bList.get(i).equals(rList.get(j))) {
                    unchanged[i] = true;
                    unchangedChars += bList.get(i).length();
                    i++;
                    j++;
                } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                    i++;
                } else {
                    j++;
                }
            }
        }
        if (totalChars > 0 && unchangedChars * 100 / totalChars >= 30) {
            StringBuilder out = new StringBuilder();
            int runCount = 0;
            int runChars = 0;
            for (int i = 0; i < m; i++) {
                String para = bList.get(i);
                if (unchanged[i]) {
                    runCount++;
                    runChars += para.length();
                    continue;
                }
                if (runCount > 0) {
                    if (!out.isEmpty()) out.append("\n\n");
                    out.append("[未改动段落共 ").append(runCount).append(" 段约 ").append(runChars).append(" 字，与下方修订稿完全一致]");
                    runCount = 0;
                    runChars = 0;
                }
                if (!out.isEmpty()) out.append("\n\n");
                out.append(para);
            }
            if (runCount > 0) {
                if (!out.isEmpty()) out.append("\n\n");
                out.append("[未改动段落共 ").append(runCount).append(" 段约 ").append(runChars).append(" 字，与下方修订稿完全一致]");
            }
            return out.toString();
        }
        if (before.length() <= MAX_FULL_REWRITE_BEFORE_CHARS) {
            return before;
        }
        String head = before.substring(0, 2500).stripTrailing();
        String tail = before.substring(before.length() - 1500).stripLeading();
        return head + "\n\n[修订前整章重写中段共省略 " + (before.length() - 4000) + " 字]\n\n" + tail;
    }

    private String renderStyleStat(StyleStatEntity styleStat) {
        if (styleStat == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        List<String> repeated = styleStat.getRepeatedSentences();
        if (repeated != null && !repeated.isEmpty()) {
            sb.append("跨章重复句（严禁本章再次逐字使用）：\n");
            repeated.stream()
                    .skip(Math.max(0, repeated.size() - 10))
                    .forEach(s -> sb.append("- ").append(s).append("\n"));
        }
        if (styleStat.getFatigueWords() != null && !styleStat.getFatigueWords().isEmpty()) {
            List<Map.Entry<String, Integer>> overused = styleStat.getFatigueWords().entrySet().stream()
                    .filter(e -> e.getValue() >= 5)
                    .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                    .collect(Collectors.toList());
            if (!overused.isEmpty()) {
                sb.append("疲劳词超频（本章禁用或至多出现一次）：\n");
                overused.forEach(e -> sb.append("- ").append(e.getKey()).append("(").append(e.getValue()).append("次)\n"));
            }
        }
        return sb.length() == 0 ? "" : sb.toString().trim();
    }

    private String joinList(List<String> list) {
        if (list == null || list.isEmpty()) {
            return "";
        }
        return String.join("、", list);
    }

    private String nullToBlank(String value) {
        return value == null ? "" : value;
    }

}
