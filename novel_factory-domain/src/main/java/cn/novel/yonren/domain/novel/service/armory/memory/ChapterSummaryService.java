package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.service.armory.narrative.EventEvidenceBinder;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EventCandidate;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange;
import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect;
import cn.novel.yonren.domain.novel.model.valobj.quality.MechanismUsageReview;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier;
import cn.novel.yonren.domain.novel.service.armory.quality.EvidenceMatch;
import cn.novel.yonren.types.enums.ModelScene;
import cn.novel.yonren.types.enums.ResponseCode;
import cn.novel.yonren.types.exception.AppException;
import cn.novel.yonren.types.utils.JsonParseFallback;
import cn.novel.yonren.types.utils.JsonRepair;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowEvidence;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowIds;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowSpanPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowIds.Reference;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 章节摘要服务：把刚生成的几千字正文压缩成结构化记忆
 * （剧情摘要 + 角色/物品/势力状态 + 伏笔新埋/回收 + 时点），
 * 同时对照当前账本做一致性软校验（continuityConflicts）。
 * 在逐章循环内每章生成后立即调用，供下一章组装记忆前缀。
 * 摘要是压缩任务，不走 PromptBuilder——风格资料/去AI味等创作规则对压缩有害无益
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChapterSummaryService {

    /** 专用摘要提取映射器：仅绑定 ChapterSummaryExtractDTO，不再暴露持久化实体上 27 个内部字段给模型。 */
    private static final ObjectMapper EXTRACT_MAPPER = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
            .enable(com.fasterxml.jackson.databind.MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
            .enable(DeserializationFeature.ACCEPT_SINGLE_VALUE_AS_ARRAY)
            .enable(DeserializationFeature.ACCEPT_EMPTY_STRING_AS_NULL_OBJECT)
            .enable(DeserializationFeature.READ_UNKNOWN_ENUM_VALUES_AS_NULL)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    // 模型只知道事件枚举名称，不能把数字按 Java 声明顺序解释为事件变化或结局。
    private static final ObjectReader EVENT_CANDIDATE_READER = EXTRACT_MAPPER.readerFor(EventCandidate.class)
            .with(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS);

    /** 容错解析用：把 foreshadowingNew 误输出的对象数组转回字符串数组（详见 tryConvertWithForeshadowFix） */
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 重述判定最短字数：双方至少达到该长度才参与包含判定，防短关键词误杀正常新伏笔 */
    private static final int RESTATED_MIN_CHARS = 8;
    private static final Pattern CHARACTER_VOICE_PREFIX =
            Pattern.compile("^[\\s\\p{Z}]*【腔调[：:][^】]*】[\\s\\p{Z}、，,；;]*");
    private static final Pattern MANUSCRIPT_FIRST_LINE_TITLE =
            Pattern.compile("^第[0-9零一二三四五六七八九十百千万两]+章[\\s\\u3000:：\\-—·、]+(.+)$");
    // 状态证据的字数上限与命中判定统一由 EvidenceMatch 提供（三处反编造门共用同一口径）

    private final LlmGateway llmGateway;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private StoryProperties storyProperties;

    public void setStoryProperties(StoryProperties storyProperties) {
        this.storyProperties = storyProperties;
    }

    private boolean strictCharacterSupport() {
        return storyProperties != null && storyProperties.getNarrative() != null
                && storyProperties.getNarrative().isStrictCharacterSupport();
    }

    private int maxCharacterEffects(StoryProperties.NarrativeProperties narrative) {
        if (narrative == null) {
            return 6;
        }
        return Math.max(1, narrative.getMaxCharacterEffects());
    }

    private int maxCharacterBeats(StoryProperties.NarrativeProperties narrative) {
        if (narrative == null) {
            return 4;
        }
        return Math.max(1, narrative.getMaxCharacterBeats());
    }

    /**
     * 生成章节摘要，三级降级保证记忆尽可能入账：
     * ① 原文解析；② 失败则正则修复常见 JSON 病（悬空逗号/markdown 包裹）后重解；
     * ③ 仍失败重试一次 LLM 调用（格式抖动是概率性的）；全败则抢救 summary 字段单独入账（partial 标记）。
     * 抢救也失败时抛 AppException（记忆是续写唯一依据，质量门硬失败，绝不静默跳过）。
     *
     * @param globalNo     全局章节号（续写时带偏移，账本/落盘以此为准）
     * @param ledgerPrompt 当前账本文本（角色/物品/势力），作为一致性校验的比对基准，可为 null
     */
    public ChapterSummaryEntity summarize(StoryVO storyVO, ChapterPlanItemEntity item, String content,
                                          int globalNo, String ledgerPrompt) {
        return summarize(storyVO, item, content, globalNo, ledgerPrompt, null);
    }

    /**
     * 带待回收伏笔账的重载：摘要模型据此逐字沿用原文登记回收，保证账本核销匹配可靠
     *
     * @param pendingForeshadowing 此前埋设、尚未回收的伏笔内容清单，可为 null
     */
    public ChapterSummaryEntity summarize(StoryVO storyVO, ChapterPlanItemEntity item, String content,
                                          int globalNo, String ledgerPrompt, List<String> pendingForeshadowing) {
        return summarize(storyVO, item, content, globalNo, ledgerPrompt, pendingForeshadowing, null);
    }

    /**
     * 带时间锚的重载：timePoint 要求写出年份后，模型必须知道**当前故事年份**。
     *
     * 正文可能只写月日，缺少历史锚时模型容易猜错年份并使错误沿摘要链固化。
     * 锚由调用方用历史摘要渲染（{@code ConsistencyIndexService.renderTimeAnchor}），
     * 与规划/正文/审校用的是同一根锚，三处同源。
     *
     * @param historyForAnchor 历史摘要（不含本章），用于渲染时序锚；可为 null（老调用/新书首章）
     */
    public ChapterSummaryEntity summarize(StoryVO storyVO, ChapterPlanItemEntity item, String content,
                                          int globalNo, String ledgerPrompt, List<String> pendingForeshadowing,
                                          List<ChapterSummaryEntity> historyForAnchor) {
        return summarizeWithDiagnostics(storyVO, item, content, globalNo, ledgerPrompt,
                pendingForeshadowing, historyForAnchor).summary();
    }

    public SummaryResult summarizeWithDiagnostics(StoryVO storyVO, ChapterPlanItemEntity item, String content,
                                                   int globalNo, String ledgerPrompt, List<String> pendingForeshadowing,
                                                   List<ChapterSummaryEntity> historyForAnchor) {
        return summarizeWithDiagnostics(storyVO, item, content, globalNo, ledgerPrompt, pendingForeshadowing,
                historyForAnchor, storyProperties == null ? null : storyProperties.getNarrative());
    }

    public SummaryResult summarizeWithDiagnostics(StoryVO storyVO, ChapterPlanItemEntity item, String content,
                                                   int globalNo, String ledgerPrompt, List<String> pendingForeshadowing,
                                                   List<ChapterSummaryEntity> historyForAnchor,
                                                   StoryProperties.NarrativeProperties narrative) {
        String lastRaw = null;
        var features = storyVO == null ? null : storyVO.getFeatures();
        Boolean mechanismDeclared = features == null ? null : features.getHasCheatMechanism();
        String mechanismName = ConsistencyIndexService.mechanismName(storyVO);
        boolean extractCharacters = narrative != null && narrative.getMode() == StoryProperties.NarrativeProperties.Mode.APPLY;
        var catalog = extractCharacters ? EventEvidenceBinder.catalog(historyForAnchor, globalNo, item, content) : null;
        String prompt = buildPrompt(item, content, globalNo, ledgerPrompt, pendingForeshadowing, historyForAnchor,
                mechanismDeclared, mechanismName, catalog, narrative != null && narrative.isStrictCharacterSupport(),
                narrative);
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                // maxTokens/temperature 不再硬编码，由 scene-models 的 summary 场景配置驱动
                String raw = llmGateway.complete(storyVO.getModule(), LlmCall.builder()
                        .userPrompt(prompt)
                        .label("summary-第" + globalNo + "章")
                        .scene(ModelScene.CHAPTER_SUMMARY)
                        .build());
                lastRaw = raw;

                ParsedSummary parsed = parseSummarySafely(raw, extractCharacters, narrative, historyForAnchor, globalNo);
                ChapterSummaryEntity summary = parsed == null ? null : parsed.entity();
                if (summary != null) {
                    if (catalog != null) {
                        summary.setEventReferenceTable(catalog.ids());
                    }
                    CharacterExtractionDiagnostics diagnostics = parsed.diagnostics();
                    if (diagnostics.extractionPrompted() || diagnostics.effectsParseFailed() > 0
                            || diagnostics.beatsParseFailed() > 0 || diagnostics.effectsRawCount() > 0
                            || diagnostics.beatsRawCount() > 0 || diagnostics.eventsFieldPresent()
                            || diagnostics.eventsRawCount() > 0 || diagnostics.eventsParseFailed() > 0) {
                        int eventsTruncated = Math.max(0, diagnostics.eventsRawCount()
                                - diagnostics.eventsParseFailed()
                                - (summary.getEventCandidates() == null ? 0 : summary.getEventCandidates().size()));
                        log.info("章节人物与事件证据抽取诊断：chapterNo={}, prompted={}, effectsField={}, rawEffects={}, failedEffects={}, beatsField={}, rawBeats={}, failedBeats={}, eventsField={}, rawEvents={}, failedEvents={}, truncatedEvents={}",
                                globalNo, diagnostics.extractionPrompted(), diagnostics.effectsFieldPresent(),
                                diagnostics.effectsRawCount(), diagnostics.effectsParseFailed(),
                                diagnostics.beatsFieldPresent(), diagnostics.beatsRawCount(), diagnostics.beatsParseFailed(),
                                diagnostics.eventsFieldPresent(), diagnostics.eventsRawCount(), diagnostics.eventsParseFailed(),
                                eventsTruncated);
                    }
                    String plannedTitle = item == null ? null : StringUtils.trimToNull(item.getTitle());
                    String resolvedTitle = resolveManuscriptTitle(content, plannedTitle);
                    summary.setChapterNo(globalNo);
                    summary.setTitle(resolvedTitle);
                    summary.setPlannedTitle(plannedTitle);
                    // 章型来自已确定计划；伏笔裁决先于 worker 的其余机械指标入账。
                    summary.setChapterType(item.getChapterType() == null ? null : item.getChapterType().getCode());
                    summary.setManuscriptHash(null);
                    if (Boolean.FALSE.equals(mechanismDeclared)) summary.setCheatMechanismUsed(false);
                    validateMechanismUsage(summary, content, mechanismName);
                    summary.setCultivationRealm(ChapterMemoryService.confirmedRealm(summary.getCultivationRealm()));
                    if (summary.getVerifiableDetails() != null) {
                        summary.setVerifiableDetails(summary.getVerifiableDetails().stream()
                                .filter(StringUtils::isNotBlank).map(String::strip)
                                .filter(content::contains).distinct().limit(3).toList());
                    }
                    validateForeshadowSeeds(summary, content);
                    filterRestatedForeshadows(summary, pendingForeshadowing);
                    // 顺序有讲究：补齐必须在重述过滤**之后**——过滤会把被判重述的条目
                    // 从 new 与 seeds 双向剔除，补齐若在前，会把刚剔掉的种子又补回 new。
                    // 补齐自身也要过一遍重述闸（模型可能把账本旧线只填进 seeds 没填 new），
                    // 否则重述条目借补齐通道绕过过滤重新入账。只补 resolvable=TRUE 且 new 缺失的种子
                    SeedNewSync seedNewSync = syncSeedsIntoNew(summary, pendingForeshadowing, globalNo);
                    List<String> resolved = sanitizeResolved(summary.getForeshadowingResolved());
                    summary.setForeshadowingResolved(resolved);
                    LedgerMismatch ledgerMismatch = detectLedgerMismatch(resolved, pendingForeshadowing);
                    validateStateEvidence(summary, content);
                    // 数值事实兜底：必须在一致性证据校验**之前**——回填的事实取正文原句作证据，
                    // 走同一道 EvidenceMatch 校验，才能与模型输出的事实同等待遇
                    backfillNumericFacts(summary, content);
                    validateConsistencyEvidence(summary, content);
                    CharacterEvidenceBinder.sanitizeModelSuppliedCharacterFields(summary);
                    CharacterBeatEvidencePolicy.sanitizeNewObservations(summary,
                            new ChapterManuscript(globalNo, resolvedTitle, content));
                    cn.novel.yonren.domain.novel.service.armory.plan.ContinuityRhythmPolicy
                            .bindSummaryClockAndMoves(summary, item, historyForAnchor);
                    log.info("章节摘要生成完成，chapterNo: {}, 一致性偏差 {} 条", globalNo,
                            summary.getContinuityConflicts() == null ? 0 : summary.getContinuityConflicts().size());
                    return new SummaryResult(summary, ledgerMismatch, seedNewSync, diagnostics);
                }
                log.warn("章节摘要第 {}/2 次输出无法解析，chapterNo: {}", attempt, globalNo);
            } catch (Exception e) {
                LlmErrorClassifier.rethrowControlSignal(e);
                log.warn("章节摘要第 {}/2 次尝试异常，chapterNo: {}", attempt, globalNo, e);
                if (!LlmErrorClassifier.classify(e).isRetryable()) break;
            }
        }

        String plannedTitle = item == null ? null : StringUtils.trimToNull(item.getTitle());
        ChapterSummaryEntity salvaged = salvageSummary(lastRaw, globalNo,
                resolveManuscriptTitle(content, plannedTitle), item, historyForAnchor);
        if (salvaged != null) {
            salvaged.setPlannedTitle(plannedTitle);
            // 抢救成功：仅剧情摘要入账，账本状态/伏笔账缺失，打残缺标记供复盘与后续决策
            salvaged.setPartial(true);
            log.warn("章节摘要解析失败，已降级为仅剧情摘要入账（保留叙事时钟与基线状态防回档，partial 标记），chapterNo: {}", globalNo);
            return new SummaryResult(salvaged, null, null,
                    new CharacterExtractionDiagnostics(extractCharacters, false, 0, 0, false, 0, 0));
        }
        throw new AppException(ResponseCode.UN_ERROR.getCode(),
                "第 " + globalNo + " 章摘要彻底失败，记忆无法入账，本批终止；"
                        + "此前章节已通过逐章检查点落盘，可在请求中携带 resumeStoryDir 续写补齐后续章节");
    }

    /**
     * 仅用于待提交的新摘要：同版到期首审/复审优先，不拿旧稿或摘要猜测填补 UNKNOWN。
     * 没有到期核验时，保留摘要的结果，但引文仍须在最终稿原样可定位。
     */
    public static void finalizeMechanismUsage(ChapterSummaryEntity summary, ChapterManuscript manuscript,
                                              MechanismUsageReview review) {
        if (review == null) {
            validateMechanismUsage(summary, manuscript.content(), null);
            return;
        }
        String quote = review.evidenceFor(manuscript);
        Boolean used = switch (review.statusFor(manuscript)) {
            case USED -> quote == null ? null : Boolean.TRUE;
            case MISSING -> Boolean.FALSE;
            case UNKNOWN -> null;
        };
        summary.setCheatMechanismUsed(used);
        summary.setCheatMechanismEvidence(quote);
    }

    private static void validateMechanismUsage(ChapterSummaryEntity summary, String content, String mechanismName) {
        String quote = null;
        if (Boolean.TRUE.equals(summary.getCheatMechanismUsed())) {
            quote = ConsistencyIndexService.locateMechanismUsageEvidence(summary.getCheatMechanismEvidence(),
                    content, mechanismName);
            if (quote == null) summary.setCheatMechanismUsed(false);
        }
        summary.setCheatMechanismEvidence(quote);
    }

    private record ParsedSummary(ChapterSummaryEntity entity, CharacterExtractionDiagnostics diagnostics) {
    }

    private ParsedSummary parseSummarySafely(String raw, boolean extractionPrompted,
                                             StoryProperties.NarrativeProperties narrative,
                                             List<ChapterSummaryEntity> history, int chapterNo) {
        return JsonParseFallback.parse(raw, text -> parseSummaryNode(text, extractionPrompted, narrative, history, chapterNo));
    }

    private ParsedSummary parseSummaryNode(String text, boolean extractionPrompted,
                                           StoryProperties.NarrativeProperties narrative,
                                           List<ChapterSummaryEntity> history, int chapterNo) {
        if (StringUtils.isBlank(text)) {
            return null;
        }
        try {
            JsonNode rootNode = EXTRACT_MAPPER.readTree(text);
            if (!(rootNode instanceof ObjectNode root)) {
                return null;
            }
            normalizeForeshadowingNewNode(root);

            boolean eventsFieldPresent = root.has("eventCandidates") && !root.get("eventCandidates").isNull();
            boolean effectsFieldPresent = root.has("characterEffects") && !root.get("characterEffects").isNull();
            boolean beatsFieldPresent = root.has("characterBeats") && !root.get("characterBeats").isNull();
            JsonNode eventsNode = root.remove("eventCandidates");
            JsonNode effectsNode = root.remove("characterEffects");
            JsonNode beatsNode = root.remove("characterBeats");

            ChapterSummaryExtractDTO dto = EXTRACT_MAPPER.treeToValue(root, ChapterSummaryExtractDTO.class);
            if (dto == null) {
                return null;
            }
            ChapterSummaryEntity entity = dto.toEntity(history, chapterNo);
            int eventsRawCount = 0;
            int eventsFailed = 0;
            if (extractionPrompted && eventsFieldPresent) {
                List<EventCandidate> events = new ArrayList<>();
                if (eventsNode.isArray()) {
                    eventsRawCount = eventsNode.size();
                    for (JsonNode node : eventsNode) {
                        if (events.size() == 3) break;
                        try {
                            var sanitized = node != null && node.isObject()
                                    ? sanitizeEventCandidateNode((ObjectNode) node) : null;
                            EventCandidate c = sanitized != null ? EVENT_CANDIDATE_READER.readValue(sanitized) : null;
                            if (c == null || c.kind() == null || StringUtils.isBlank(c.quote())) eventsFailed++;
                            else events.add(c);
                        } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException invalid) {
                            eventsFailed++;
                        }
                    }
                } else {
                    eventsRawCount = 1;
                    eventsFailed = 1;
                }
                if (eventsFailed > 0) log.warn("忽略 {} 个非法事件候选，保留基础摘要", eventsFailed);
                entity.setEventCandidates(events);
            }

            int effectsRawCount = 0;
            int effectsFailed = 0;
            if (effectsFieldPresent) {
                if (effectsNode.isArray()) {
                    effectsRawCount = effectsNode.size();
                    List<CharacterEffect> parsedEffects = new ArrayList<>(effectsRawCount);
                    int limit = extractionPrompted ? maxCharacterEffects(narrative) : Integer.MAX_VALUE;
                    for (JsonNode itemNode : effectsNode) {
                        if (itemNode == null || itemNode.isNull()) {
                            continue;
                        }
                        if (!itemNode.isObject()) {
                            effectsFailed++;
                            continue;
                        }
                        try {
                            CharacterEffect effect = EXTRACT_MAPPER.treeToValue(itemNode, CharacterEffect.class);
                            if (effect != null) {
                                if (parsedEffects.size() < limit) {
                                    parsedEffects.add(CharacterEvidenceBinder.stripModelSuppliedIds(effect));
                                }
                            } else {
                                effectsFailed++;
                            }
                        } catch (Exception ignored) {
                            effectsFailed++;
                        }
                    }
                    entity.setCharacterEffects(parsedEffects);
                } else {
                    effectsRawCount = 1;
                    effectsFailed = 1;
                }
            }

            int beatsRawCount = 0;
            int beatsFailed = 0;
            if (beatsFieldPresent) {
                if (beatsNode.isArray()) {
                    beatsRawCount = beatsNode.size();
                    List<ChapterSummaryEntity.CharacterBeat> parsedBeats = new ArrayList<>(beatsRawCount);
                    int limit = extractionPrompted ? maxCharacterBeats(narrative) : Integer.MAX_VALUE;
                    for (JsonNode itemNode : beatsNode) {
                        if (itemNode == null || itemNode.isNull()) {
                            continue;
                        }
                        if (!itemNode.isObject()) {
                            beatsFailed++;
                            continue;
                        }
                        try {
                            ChapterSummaryEntity.CharacterBeat beat = EXTRACT_MAPPER.treeToValue(
                                    itemNode, ChapterSummaryEntity.CharacterBeat.class);
                            if (beat != null) {
                                if (parsedBeats.size() < limit) {
                                    parsedBeats.add(beat);
                                }
                            } else {
                                beatsFailed++;
                            }
                        } catch (Exception ignored) {
                            beatsFailed++;
                        }
                    }
                    entity.setCharacterBeats(parsedBeats);
                } else {
                    beatsRawCount = 1;
                    beatsFailed = 1;
                }
            }

            return new ParsedSummary(entity, new CharacterExtractionDiagnostics(
                    extractionPrompted, effectsFieldPresent, effectsRawCount, effectsFailed,
                    beatsFieldPresent, beatsRawCount, beatsFailed,
                    eventsFieldPresent, eventsRawCount, eventsFailed));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 隔离可选字段 {@code resolutionCriterion} 的解析错误：
     * 仅保留 {@code OPEN} 候选的文本值，其余类型（数组/对象/布尔/数字/空值）与非 {@code OPEN} 候选上的多余字段一律移除，
     * 避免单个可选字段异常连带丢弃有效事件候选或将非文本值隐式转成字符串；原有必填与枚举校验保持不变。
     */
    private static ObjectNode sanitizeEventCandidateNode(ObjectNode raw) {
        if (!raw.has("resolutionCriterion")) {
            return raw;
        }
        JsonNode kindNode = raw.get("kind");
        JsonNode criterionNode = raw.get("resolutionCriterion");
        boolean keep = kindNode != null && kindNode.isTextual()
                && EventChange.Kind.OPEN.name().equalsIgnoreCase(kindNode.asText().trim())
                && criterionNode != null && criterionNode.isTextual();
        if (keep) {
            return raw;
        }
        ObjectNode copy = raw.deepCopy();
        copy.remove("resolutionCriterion");
        return copy;
    }

    private static void normalizeForeshadowingNewNode(ObjectNode root) {
        JsonNode foreshadowing = root.get("foreshadowingNew");
        if (foreshadowing == null || !foreshadowing.isArray()) {
            return;
        }
        boolean anyObject = false;
        for (JsonNode item : foreshadowing) {
            if (item != null && item.isObject()) {
                anyObject = true;
                break;
            }
        }
        if (!anyObject) {
            return;
        }
        ArrayNode fixed = JSON.createArrayNode();
        for (JsonNode item : foreshadowing) {
            if (item == null) {
                continue;
            }
            if (item.isObject()) {
                JsonNode content = item.get("content");
                if (content != null && content.isTextual()) {
                    fixed.add(content.asText());
                }
            } else if (item.isTextual()) {
                fixed.add(item.asText());
            }
        }
        root.set("foreshadowingNew", fixed);
    }

    /**
     * 最后兜底：从坏 JSON 中抢救 summary/timePoint/placePoint 字段，并从计划与上章确定性继承
     * 叙事时钟及上章基线状态，防止一章降级导致后续章节时间线与人物/物品状态回档。
     */
    private ChapterSummaryEntity salvageSummary(String raw, int globalNo, String title,
                                                ChapterPlanItemEntity item,
                                                List<ChapterSummaryEntity> history) {
        // 取首个非空 summary——重复键时 JSON 库会取到后一个空串，按出现顺序扫才能拿回真正文
        String summary = JsonRepair.extractStringField(raw, "summary", true);
        if (StringUtils.isBlank(summary)) {
            return null;
        }
        String timePoint = JsonRepair.extractStringField(raw, "timePoint", true);
        String placePoint = JsonRepair.extractStringField(raw, "placePoint", true);
        ChapterSummaryEntity prev = latestHistoryBefore(history, globalNo);
        if (StringUtils.isBlank(placePoint)) {
            placePoint = fallbackPlacePoint(item, prev);
        }
        ChapterSummaryEntity salvaged = ChapterSummaryEntity.builder()
                .chapterNo(globalNo)
                .title(title)
                .summary(summary)
                .timePoint(StringUtils.trimToNull(timePoint))
                .placePoint(StringUtils.trimToNull(placePoint))
                .characterStates(prev == null ? null : copyStateEntries(prev.getCharacterStates()))
                .itemStates(prev == null ? null : copyStateEntries(prev.getItemStates()))
                .build();
        cn.novel.yonren.domain.novel.service.armory.plan.ContinuityRhythmPolicy
                .bindSummaryClockAndMoves(salvaged, item, history);
        return salvaged;
    }

    private static ChapterSummaryEntity latestHistoryBefore(List<ChapterSummaryEntity> history, int globalNo) {
        if (history == null || history.isEmpty()) {
            return null;
        }
        ChapterSummaryEntity latest = null;
        for (ChapterSummaryEntity s : history) {
            if (s != null && s.getChapterNo() != null && s.getChapterNo() < globalNo) {
                if (latest == null || s.getChapterNo() > latest.getChapterNo()) {
                    latest = s;
                }
            }
        }
        return latest;
    }

    private static String fallbackPlacePoint(ChapterPlanItemEntity item, ChapterSummaryEntity prev) {
        if (item != null && item.getScenes() != null) {
            for (int i = item.getScenes().size() - 1; i >= 0; i--) {
                var scene = item.getScenes().get(i);
                if (scene != null && StringUtils.isNotBlank(scene.location())) {
                    return scene.location().trim();
                }
            }
        }
        return prev == null ? null : prev.getPlacePoint();
    }

    private static List<ChapterSummaryEntity.StateEntry> copyStateEntries(List<ChapterSummaryEntity.StateEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return null;
        }
        List<ChapterSummaryEntity.StateEntry> copy = new ArrayList<>(entries.size());
        for (ChapterSummaryEntity.StateEntry e : entries) {
            if (e == null) {
                continue;
            }
            copy.add(new ChapterSummaryEntity.StateEntry(
                    e.getName(), e.getStatus(), e.getEvidence(), e.getEvidenceTier(), e.getSourceAccount()));
        }
        return copy.isEmpty() ? null : copy;
    }

    private static final String SUMMARY_JSON_EXAMPLE = """
            {
              "summary": "150~200字剧情推进与章末角色去向",
              "verifiableDetails": ["正文逐字关键动作或物证片段(<=50字,至多3条)"],
              "characterStates": [{"name":"角色名","status":"章末人物自身状态或已作出的决定","evidence":"正文连续原句(<=50字)"}],
              "itemStates": [{"name":"关键物品","priorName":"既有物品账本原名或空","transition":"CONTINUED|CHANGED|CONFLICT 或空","status":"章末物品状态、所在或归属","evidence":"正文连续原句(<=50字)"}],
              "factionStates": [{"name":"势力名","status":"当前动向","evidence":"正文连续原句(<=50字)"}],
              "foreshadowSeeds": [{"content":"新埋伏笔描述","excerpt":"埋设处正文连续原文(<=80字)","importance":3,"resolvable":true,"payoffHints":[],"scheduleId":null}],
              "foreshadowResolutionClaims": [{"foreshadowId":"F1-1","content":"原登记描述","quote":"本章兑现连续原文(<=80字)"}],
              "timePoint": "YYYY年X月X日时段（如 2002年3月3日傍晚 或 第三日深夜）",
              "placePoint": "2~12字稳定地名",
              "cultivationRealm": null,
              "cheatMechanismUsed": false,
              "cheatMechanismEvidence": null,
              "consistencyFacts": [{"type":"TIMELINE|INJURY|TERM|NUMBER|RELATION","subject":"主语/人物+年龄/关系A与B","value":"数值/别名/关系态","scope":"所属对象","evidence":"正文连续原句(<=50字)"}],
              "continuityConflicts": []
            }""";

    private static final String SUMMARY_JSON_EXAMPLE_WITH_CHARACTERS = """
            {
              "summary": "150~200字剧情推进与章末角色去向",
              "verifiableDetails": ["正文逐字关键动作或物证片段(<=50字,至多3条)"],
              "characterStates": [{"name":"角色名","status":"章末人物自身状态或已作出的决定","evidence":"正文连续原句(<=50字)"}],
              "itemStates": [{"name":"关键物品","priorName":"既有物品账本原名或空","transition":"CONTINUED|CHANGED|CONFLICT 或空","status":"章末物品状态、所在或归属","evidence":"正文连续原句(<=50字)"}],
              "factionStates": [{"name":"势力名","status":"当前动向","evidence":"正文连续原句(<=50字)"}],
              "foreshadowSeeds": [{"content":"新埋伏笔描述","excerpt":"埋设处正文连续原文(<=80字)","importance":3,"resolvable":true,"payoffHints":[],"scheduleId":null}],
              "foreshadowResolutionClaims": [{"foreshadowId":"F1-1","content":"原登记描述","quote":"本章兑现连续原文(<=80字)"}],
              "timePoint": "YYYY年X月X日时段（如 2002年3月3日傍晚 或 第三日深夜）",
              "placePoint": "2~12字稳定地名",
              "cultivationRealm": null,
              "cheatMechanismUsed": false,
              "cheatMechanismEvidence": null,
              "consistencyFacts": [{"type":"TIMELINE|INJURY|TERM|NUMBER|RELATION","subject":"主语/人物+年龄/关系A与B","value":"数值/别名/关系态","scope":"所属对象","evidence":"正文连续原句(<=50字)"}],
              "continuityConflicts": [],
              "characterEffects": [{"character":"人物名","kind":"DECISION|ACTION|COMMITMENT|GOAL|KNOWLEDGE|BELIEF|INTENT|ALIAS","key":"事项短键","state":"按kind合法状态填写","value":"结论","evidence":"正文逐字连续原句(严禁省略号/补引号/改人名)","acquisition":"获知或形成方式(知识/信念必填)","referenceId":null}],
              "characterBeats": [{"name":"人物名","decision":"概括性观察","support":{"decision":{"attribution":"INTERPRETATION","quote":"正文逐字连续原句","context":"含quote的完整连续原句"}}}],
              "eventCandidates": []
            }""";

    private String buildPrompt(ChapterPlanItemEntity item, String content, int globalNo,
                               String ledgerPrompt, List<String> pendingForeshadowing,
                               List<ChapterSummaryEntity> historyForAnchor, Boolean mechanismDeclared,
                               String mechanismName, EventEvidenceBinder.Catalog catalog, boolean strictSupport,
                               StoryProperties.NarrativeProperties narrative) {
        boolean extractCharacters = catalog != null;
        StringBuilder sb = new StringBuilder();
        sb.append("你是小说记忆管理员。阅读本章正文，提取供后续章节使用的简洁结构化记忆。")
                .append("\n要求：")
                .append("\n1. summary：150-200 字概括核心推进、公开地名、传闻及章末去向；只记状态变化、决策与新信息，区分线索/猜测/转述的认知归属。")
                .append("\n2. verifiableDetails：逐字摘录正文明确描写的关键动作或物证（≤50 字，至多 3 条，无则 []），禁记情绪与概括。")
                .append("\n3. 状态三账本（characterStates≤6、itemStates≤5、factionStates≤3）：记录本章变化或首登场的实体。物品所在和归属只记入 itemStates，区分章末现状与过去、预期的状态。既有物品即使改称也须填 priorName 对应账本原名，勿合并近名异物。延续填 CONTINUED，发生变化填 CHANGED 并引用变化过程，与原状态冲突且缺少过渡填 CONFLICT。新物品两字段留空。characterStates 保留人物自身变化与决定。status 只写同一条引文能支持的结论，不附带其他推断（禁写腔调与推测心理；若与账本相反且无过渡描写则记入 continuityConflicts）。每条必须附逐字连续原文 evidence（≤50 字），严禁改写、拼接或概括；无证据不输出。")
                .append("\n4. foreshadowSeeds：登记本章新埋、需要后续交代的伏笔。禁重复旧线、纯氛围、显式日常安排、次日待办或普通约定/家规。")
                .append("content 写悬念而非谜底，excerpt 给正文逐字连续原文 ≤80 字；resolvable 表示是否承担兑现义务，不由重要度决定。")
                .append("importance 1–3 为一般线索，payoffHints 必须为 []（仍可 resolvable=true）；4–5 仅用于关键反转、隐藏身份或跨阶段核心悬念。")
                .append("只有 4–5 且承担兑现义务的真实秘密才填 payoffHints（3–20 字的专指谜底词，不填主体称谓、日常词、正文中已经明确公开的答案）。")
                .append("普通章自由新增至多 2 条，其中 4–5 分至多 1 条；不限制正文确实落地的排期线。scheduleId 留空，排期与正文证据由后续裁决对照。")
                .append("\n5. foreshadowResolutionClaims：从【此前埋设、尚未回收的伏笔账】选出本章正文**已实际兑现**的条目，填 {\"foreshadowId\":\"F7-2\",\"content\":\"原描述\",\"quote\":\"本章支持实际兑现的逐字连续原文(≤80字)\"}；计划、承诺将来完成、再次提及、本章新埋和猜测均不算，无兑现则填 []。foreshadowingResolved 留空数组，伏笔种子编号、排期回收章、裁决结果与稿件身份由程序填写。")
                .append("\n6. timePoint：只写时间不写地点；真实年代必须带年份（YYYY年X月X日时段），禁止「某日」「某月」等含糊写法；同日亦写具体月日。")
                .append("\n7. placePoint：只写 2-12 字稳定地名；若仍在下方【已有地点名】中，请原样复用，写法不得漂移。")
                .append("\n8. continuityConflicts：对照下方账本，列出正文中无法自圆其说的矛盾（无则 []）。")
                .append("\n9. cultivationRealm：无升级体系填 null，有体系且确有突破需对应过程。")
                .append("\n10. cheatMechanismUsed / cheatMechanismEvidence：")
                .append(Boolean.TRUE.equals(mechanismDeclared)
                        ? "本书声明机制：「" + StringUtils.defaultIfBlank(StringUtils.abbreviate(mechanismName, 80), "未命名核心机制") + "」。"
                        : Boolean.FALSE.equals(mechanismDeclared) ? "本书明确无核心机制，填 false。"
                        : "未提供机制声明，不得从常规行为臆定机制。")
                .append("仅当既有机制（如前世记忆、系统或特殊能力）或其既有限制实际影响信息、判断、选择或结果时填 true。")
                .append("外在受年龄或身份伪装限制，不等于内在不能运用已确立的优势。单纯提及、转述或常规动作填 false。")
                .append("为 true 必须附本章正文逐字连续原文（≤").append(MechanismUsageReview.MAX_EVIDENCE_CHARS)
                .append("字），不得改写、拼接或引计划/旧稿，无引文填 false 和 null。")
                .append("\n11. consistencyFacts：仅提取 TIMELINE / INJURY / TERM / NUMBER / RELATION（年龄/月龄务必提为 NUMBER、subject 写成「人物名+年龄/月龄」、scope 写人物名；RELATION 仅在关系变化或首立时提取「A与B」），每条附 ≤50 字原文 evidence。");
        if (extractCharacters) {
            appendCharacterExtractionRules(sb, strictSupport, narrative);
            sb.append("""

                    14. eventCandidates 必填，最多 3 项，按已有事件结案、推进、新立问题的顺序填写。只记正文已发生且影响后续选择的变化，无则 []。
                    - 先核对下方【事件目录】中 E 编号对应的具体问题及其完成标准（若有）。ref 只能填写该目录里的 E 编号（OPEN 填 null），严禁把【可引用历史人物事项】的 character-fact-... 填入 eventCandidates.ref；E 编号不得填入 foreshadowResolutionClaims，伏笔回收只从伏笔账选择。若正文已满足完成标准并给出明确答案，除写入 summary 外，还要为该问题单列结案，相关大事可继续。
                    - 结案格式：{"ref":"E1","kind":"CLOSE","outcome":"RESOLVED","quote":"同时指明事项与结果的连续原文","fact":"从quote逐字截取的结果","attribution":"EXPLICIT_NARRATION"}。ref 回抄实际编号，outcome 按结局选 RESOLVED/FAILED/ABANDONED/SUPERSEDED/DISSOLVED。consequence 只填同一 quote 明示且待承担的后果。
                    - 只解决一部分沿用原 ref，kind 填 ADVANCE，fact 填 quote 中的新事实，outcome 留空。重谈无进展用 TOUCH_NO_PROGRESS。仅背景提及、同一人出场、传闻、猜测、计划都不记。
                    - 新立事件（OPEN，首章也可）：{"ref":null,"kind":"OPEN","question":"沿用正文事项原词的独立问题","resolutionCriterion":"客观可观察的结案标准(涵盖成败/取消等双向落点、不含事后追责，<=80字)","quote":"正文连续原文","attribution":"EXPLICIT_NARRATION"}。question 只写单一、有明确可观察落点的具体近景问题，不把眼下行动与长远追责拼成复合问句；resolutionCriterion 写明“出现何种客观结果即算该问题了结”，避免仅凭线索误结案或被余波拖住；跨阶段宏观悬念走伏笔账，不建普通事件。由已结事件衍生时 parentRef 填原 E 编号。
                    - DEFER 填 wakeCondition 和 recheckAfterChapter，条件已发生才 WAKE。兑现后果用 CONSUME，consumeRef 填 C 编号。
                    - 每项 attribution 固定为 EXPLICIT_NARRATION。quote 逐字复制【本章正文】中的连续原文（宁短勿用省略号拼凑），fact 从同一 quote 中逐字截取。
                    """);
        }
        sb.append("\n只输出一个 JSON 对象，不要输出 Markdown 或多余解释，格式示例：\n")
                .append(extractCharacters ? SUMMARY_JSON_EXAMPLE_WITH_CHARACTERS : SUMMARY_JSON_EXAMPLE);
        if (StringUtils.isNotBlank(ledgerPrompt)) {
            sb.append("\n\n【当前账本（正文创作前的事实基准）】\n").append(ledgerPrompt);
        }
        if (pendingForeshadowing != null && !pendingForeshadowing.isEmpty()) {
            sb.append("\n\n【此前埋设、尚未回收的伏笔账】\n");
            for (String foreshadow : pendingForeshadowing) {
                sb.append("- ").append(foreshadow).append("\n");
            }
        }
        sb.append("\n\n只记录本章正文实际呈现的变化，禁止引用计划内容作正文证据。历史资料仅供核对，未证实的推测须保留其归属和不确定性。");
        // 时间锚：timePoint 带年份时须使用当前故事年份，
        // 避免仅凭正文零散月日猜测并将错误固化到下一章的时序锚。
        if (historyForAnchor != null && !historyForAnchor.isEmpty()) {
            String anchor = ConsistencyIndexService.renderTimeAnchor(historyForAnchor);
            if (StringUtils.isNotBlank(anchor)) {
                sb.append("\n\n").append(anchor);
            }
            String knownPlaces = renderKnownPlaces(historyForAnchor);
            if (StringUtils.isNotBlank(knownPlaces)) {
                sb.append("\n\n").append(knownPlaces);
            }
            if (extractCharacters) {
                String activeFacts = renderCharacterReferenceTable(historyForAnchor, globalNo);
                if (StringUtils.isNotBlank(activeFacts)) {
                    sb.append("\n\n").append(activeFacts);
                }
            }
        }
        if (catalog != null && StringUtils.isNotBlank(catalog.text())) {
            sb.append("\n\n【事件目录（仅供 eventCandidates 引用）】\n").append(catalog.text());
        }
        sb.append("\n\n【本章正文】")
                .append("\n").append(nullToBlank(content));
        return sb.toString();
    }

    private void appendCharacterExtractionRules(StringBuilder sb, boolean strictSupport,
                                                StoryProperties.NarrativeProperties narrative) {
        sb.append("\n12. characterEffects（至多 ").append(maxCharacterEffects(narrative))
                .append(" 条，无人物决定/承诺/认知/关键行动变化的安静章节直接填 []）：")
                .append("仅提取影响后续选择的人物变化。evidence 必须原样逐字连续摘录【本章正文】（禁止引用计划文本，严禁加省略号拼接、严禁擅自补引号、严禁把原文代词改写成人名；错例：\"前句……后句\" 或 \"他答：没交\"；正例：只截同一处连续单句原文，宁短勿省）。")
                .append("合法 kind→state 搭配：DECISION(ESTABLISHED/WITHDRAWN)、ACTION(ATTEMPTED/COMPLETED/FAILED)、COMMITMENT(REQUESTED/ACCEPTED/COMPLETED/FAILED/WITHDRAWN)、GOAL(ESTABLISHED/COMPLETED/FAILED/WITHDRAWN)、KNOWLEDGE(ESTABLISHED/FORGOTTEN)、BELIEF(ESTABLISHED/SUSPECTED/WITHDRAWN)、INTENT(INTENDED/WITHDRAWN)、ALIAS(ESTABLISHED)。")
                .append("KNOWLEDGE 与 BELIEF 的 evidence 必须包含该人物名（须从含该人物名的叙述前缀起连续截取，不得只截不含人名的纯台词）且填明 acquisition（区分亲见/转述/猜测）；")
                .append("未验证的怀疑或错信写 BELIEF/SUSPECTED，严禁写成 KNOWLEDGE；未获本人答应的请求写 COMMITMENT/REQUESTED，严禁写成 ACCEPTED 或 COMPLETED；")
                .append("历史事项状态改变须从【可引用历史人物事项】回抄 referenceId 且保持原 key 一致，新增事项填 null，禁止自编 characterId/factId/effectId/manuscriptHash。");
        if (strictSupport) {
            sb.append("对于明确陈述的人物变化，请附 evidenceSupport：{\"version\":1,\"attribution\":\"EXPLICIT_NARRATION\",\"subject\":\"人物名\",\"context\":\"含evidence的完整连续单句\"}。");
        }
        sb.append("\n13. characterBeats（至多 ").append(maxCharacterBeats(narrative))
                .append(" 条，无则填 []）：仅记 characterEffects 未覆盖、且有独立正文证据的关键观察（goal/decision/consequence/relationshipChange/nextIntent）；没有独立证据的可选字段一律省略，不得强行重复 characterEffects 已有内容。")
                .append("每个非空观察字段都必须在 support 中逐一提供对应的 attribution 与逐字连续 quote（quote/context 均严禁加省略号拼接或自补引号，宁短勿省）：若观察值是概括/归纳表述而非原文逐字直述，attribution 必须填 INTERPRETATION 且同时提供包含 quote 的完整连续单句 context；仅当观察值贴近原文逐字动作或明言时才填 OBSERVABLE 或 DIRECT_STATEMENT。");
    }

    private String renderCharacterReferenceTable(List<ChapterSummaryEntity> history, int globalNo) {
        CharacterStateProjector.Snapshot snapshot = CharacterStateProjector.project(history, globalNo);
        if (snapshot == null || snapshot.facts().isEmpty()) {
            return "";
        }
        List<CharacterEffect> confirmed = snapshot.facts().values().stream()
                .filter(f -> f != null && !snapshot.unresolvedIds().contains(f.factId()))
                .filter(f -> f.state() != CharacterEffect.State.COMPLETED
                        && f.state() != CharacterEffect.State.FAILED
                        && f.state() != CharacterEffect.State.WITHDRAWN
                        && f.state() != CharacterEffect.State.FORGOTTEN)
                .limit(15)
                .toList();
        if (confirmed.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("【可引用历史人物事项（状态改变或撤回时回抄 referenceId）】\n");
        for (CharacterEffect fact : confirmed) {
            sb.append("- referenceId=").append(fact.factId())
                    .append("｜").append(fact.character())
                    .append("｜").append(fact.kind()).append("/").append(fact.state())
                    .append("｜").append(fact.key()).append("：").append(fact.value()).append('\n');
        }
        return sb.toString().stripTrailing();
    }

    private String renderKnownPlaces(List<ChapterSummaryEntity> history) {
        java.util.Set<String> places = new java.util.LinkedHashSet<>();
        for (int i = history.size() - 1; i >= 0 && places.size() < 12; i--) {
            ChapterSummaryEntity item = history.get(i);
            if (item == null || StringUtils.isBlank(item.getPlacePoint())) {
                continue;
            }
            places.add(item.getPlacePoint().trim());
        }
        if (places.isEmpty()) {
            return "";
        }
        return "【已有地点名（同一地点请原样复用）】\n" + String.join("、", places);
    }

    /** 谜底关键词单条长度上限（超出视为整句而非关键词，剔除防机械误杀） */
    private static final int PAYOFF_HINT_MAX_LENGTH = 20;
    /** 谜底关键词单条最短长度（过短词会大面积误伤正常叙事） */
    private static final int PAYOFF_HINT_MIN_LENGTH = 3;
    /** 谜底关键词条数上限 */
    private static final int PAYOFF_HINT_MAX_COUNT = 8;

    /** 仅保留完整可定位的种子引文；编号与回收章不接受模型自报。 */
    private void validateForeshadowSeeds(ChapterSummaryEntity summary, String content) {
        summary.setForeshadowResult(null);
        summary.setForeshadowClosures(null);
        summary.setForeshadowSequence(null);
        if (summary.getForeshadowSeeds() == null) return;
        String manuscript = new cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript(
                summary.getChapterNo(), summary.getTitle(), content).content();
        var seeds = summary.getForeshadowSeeds().stream()
                .filter(seed -> seed != null && StringUtils.isNotBlank(seed.getContent())).toList();
        summary.setForeshadowSeeds(seeds);
        long sequence = 0;
        for (var seed : seeds) {
            seed.setExcerpt(ForeshadowEvidence.locatedQuote(seed.getExcerpt(), manuscript));
            seed.setForeshadowId("F" + summary.getChapterNo() + "-" + ++sequence);
            seed.setScheduledPayoffChapter(null);
            sanitizePayoffHints(seed);
        }
        if (sequence > 0) summary.setForeshadowSequence(sequence);
    }

    /** 编辑回流只继承能唯一对齐描述和连续引文的旧身份；释放的编号不复用。 */
    public static void preserveForeshadowIds(ChapterSummaryEntity previous, ChapterSummaryEntity proposed) {
        if (previous == null || proposed == null || proposed.getChapterNo() == null
                || !Objects.equals(previous.getChapterNo(), proposed.getChapterNo())) return;
        int chapter = proposed.getChapterNo();
        String prefix = "F" + chapter + "-";
        long sequence = Objects.requireNonNullElse(previous.getForeshadowSequence(), 0L);
        List<ChapterSummaryEntity.SeedEntry> prior = previous.getForeshadowSeeds() == null
                ? List.of() : previous.getForeshadowSeeds().stream().filter(Objects::nonNull).toList();
        var priorIds = new HashMap<String, Integer>();
        for (var seed : prior) {
            String fid = ForeshadowIds.canonicalId(seed.getForeshadowId());
            if (fid == null || !fid.startsWith(prefix)) continue;
            priorIds.merge(fid, 1, Integer::sum);
            try {
                sequence = Math.max(sequence, Long.parseLong(fid.substring(prefix.length())));
            } catch (NumberFormatException invalid) {
                priorIds.remove(fid);
            }
        }
        if (proposed.getForeshadowSeeds() != null) {
            var seeds = proposed.getForeshadowSeeds().stream().filter(Objects::nonNull).toList();
            Set<String> used = new HashSet<>();
            for (var seed : seeds) {
                var matches = prior.stream().filter(old -> sameSeed(old, seed)).limit(2).toList();
                boolean unique = seeds.stream().filter(other -> sameSeed(other, seed)).limit(2).count() == 1;
                String fid = matches.size() == 1 && unique
                        ? ForeshadowIds.canonicalId(matches.get(0).getForeshadowId()) : null;
                seed.setForeshadowId(fid != null && priorIds.getOrDefault(fid, 0) == 1 && used.add(fid)
                        ? fid : prefix + ++sequence);
            }
        }
        if (sequence > 0) proposed.setForeshadowSequence(sequence);
    }

    private static boolean sameSeed(ChapterSummaryEntity.SeedEntry a, ChapterSummaryEntity.SeedEntry b) {
        return StringUtils.isNotBlank(b.getExcerpt()) && Objects.equals(a.getExcerpt(), b.getExcerpt())
                && ForeshadowSpanPolicy.normalize(a.getContent()).equals(ForeshadowSpanPolicy.normalize(b.getContent()));
    }

    private static final Pattern GENERIC_PAYOFF_HINT = Pattern.compile(
            "(?:[今明昨次翌](?:天|日|早|晚)(?:清晨|早上|上午|中午|下午|傍晚|晚上)?"
                    + "|(?:周|星期)[一二三四五六日天](?:早|晚|上午|下午|晚上)?"
                    + "|[0-9一二三四五六七八九十两]{1,3}点(?:钟)?"
                    + "|(?:吃饭|上学|放学|回家|出门|起床|睡觉)(?:前|后|再说)"
                    + "|明天见|再等等|去看看|回到家|放学回家|回家吃饭)");

    static boolean isCoreForeshadow(Integer importance) {
        return importance != null && importance >= 4 && importance <= 5;
    }

    static boolean isSpecificPayoffHint(String hint) {
        return hint != null && hint.length() >= PAYOFF_HINT_MIN_LENGTH && hint.length() <= PAYOFF_HINT_MAX_LENGTH
                && hint.lines().count() == 1 && !GENERIC_PAYOFF_HINT.matcher(hint).matches();
    }

    /** 清理本次摘要的保密词，不改变是否承担兑现义务。 */
    private void sanitizePayoffHints(ChapterSummaryEntity.SeedEntry seed) {
        if (!isCoreForeshadow(seed.getImportance()) || !Boolean.TRUE.equals(seed.getResolvable())) {
            seed.setPayoffHints(List.of());
            return;
        }
        if (seed.getPayoffHints() == null || seed.getPayoffHints().isEmpty()) return;
        String content = StringUtils.trimToEmpty(seed.getContent());
        List<String> cleaned = seed.getPayoffHints().stream()
                .filter(StringUtils::isNotBlank)
                .map(String::strip)
                .filter(ChapterSummaryService::isSpecificPayoffHint)
                .filter(h -> content.isEmpty() || (!content.contains(h) && !h.contains(content)))
                .distinct()
                .limit(PAYOFF_HINT_MAX_COUNT)
                .toList();
        seed.setPayoffHints(cleaned);
    }

    /**
     * 回收清单的机械兜底：去空白、去重，并统计有多少条**在待收账本里找不到**（措辞漂移）。
     *
     * 刻意不丢弃未命中条目：真实兑现的措辞可能与账本不完全一致（账本核销用的是
     * "互相包含"口径，见 {@code ChapterMemoryService.buildPendingForeshadowDetailed}），
     * 误删等于永久丢掉一次回收——而回收一旦丢失，该线就再也不会关账。
     * 未命中只作**观测信号**：它是"摘要把事件经过写成了自己的话、而不是逐字沿用账中描述"的
     * 早期迹象，与体检的「清账静默兑现」同源（那边度量的是同一问题的存量）。
     */
    private List<String> sanitizeResolved(List<String> resolved) {
        return resolved == null ? List.of() : resolved.stream()
                .filter(StringUtils::isNotBlank)
                .map(String::trim)
                .distinct()
                .toList();
    }

    /**
     * 对外复核入口：供灰区逻辑裁决回写后重新检验是否仍存在整章回收失配。
     */
    public LedgerMismatch checkLedgerMismatch(List<String> resolved, List<String> pending) {
        if (resolved == null || resolved.isEmpty() || pending == null || pending.isEmpty()
                || resolved.stream().anyMatch(entry -> matchesLedger(entry, pending))) {
            return null;
        }
        return new LedgerMismatch(resolved.size(), pending.size(), resolved);
    }

    private LedgerMismatch detectLedgerMismatch(List<String> resolved, List<String> pending) {
        LedgerMismatch mismatch = checkLedgerMismatch(resolved, pending);
        if (mismatch != null) {
            log.warn("本章回收清单 {} 条在待收账本里一条都没匹配上（措辞漂移？）——账本按文本核销，"
                    + "对不上就不会关账，该线会被反复要求回收：{}", resolved.size(), resolved);
        }
        return mismatch;
    }

    /** 账本失配事实：登记回收条数 + 当时账本待收条数 + 登记的原文清单 */
    public record LedgerMismatch(int resolvedCount, int pendingCount, List<String> resolved) {
    }

    /** 人物与事件证据抽取诊断计数：区分未返回、显式空数组、解析失败与原始候选条数。 */
    public record CharacterExtractionDiagnostics(
            boolean extractionPrompted,
            boolean effectsFieldPresent,
            int effectsRawCount,
            int effectsParseFailed,
            boolean beatsFieldPresent,
            int beatsRawCount,
            int beatsParseFailed,
            boolean eventsFieldPresent,
            int eventsRawCount,
            int eventsParseFailed) {
        public CharacterExtractionDiagnostics(
                boolean extractionPrompted,
                boolean effectsFieldPresent,
                int effectsRawCount,
                int effectsParseFailed,
                boolean beatsFieldPresent,
                int beatsRawCount,
                int beatsParseFailed) {
            this(extractionPrompted, effectsFieldPresent, effectsRawCount, effectsParseFailed,
                    beatsFieldPresent, beatsRawCount, beatsParseFailed, false, 0, 0);
        }

        public static final CharacterExtractionDiagnostics DISABLED =
                new CharacterExtractionDiagnostics(false, false, 0, 0, false, 0, 0, false, 0, 0);
    }

    /** 旁路人物证据观测结果（OBSERVE 模式专用，不修改正式摘要）。 */
    public record CharacterObservationResult(
            CharacterExtractionDiagnostics extraction,
            CharacterEvidenceBinder.BindingResult binding,
            List<CharacterEffect> acceptedEffects,
            List<CharacterEffect> pendingEffects) {
    }

    public record SummaryResult(
            ChapterSummaryEntity summary,
            LedgerMismatch ledgerMismatch,
            SeedNewSync seedNewSync,
            CharacterExtractionDiagnostics characterDiagnostics) {
        public SummaryResult(ChapterSummaryEntity summary, LedgerMismatch ledgerMismatch, SeedNewSync seedNewSync) {
            this(summary, ledgerMismatch, seedNewSync, CharacterExtractionDiagnostics.DISABLED);
        }
    }

    /**
     * 旁路人物证据观测（OBSERVE 模式）：在临时隔离的摘要副本上提取并绑定人物变化与观察，
     * 绝不修改正式摘要或历史记录；模型异常只告警降级返回 null（控制信号如取消/预算熔断继续上抛）。
     */
    public CharacterObservationResult observeCharacterEvidence(StoryVO storyVO,
                                                               ChapterPlanItemEntity item,
                                                               ChapterManuscript manuscript,
                                                               List<ChapterSummaryEntity> history) {
        if (storyVO == null || manuscript == null) {
            return null;
        }
        var narrative = storyProperties == null ? null : storyProperties.getNarrative();
        boolean strictSupport = narrative != null && narrative.isStrictCharacterSupport();
        String prompt = buildCharacterObservePrompt(manuscript, history, narrative, strictSupport);
        try {
            String raw = llmGateway.complete(storyVO.getModule(), LlmCall.builder()
                    .userPrompt(prompt)
                    .label("character-observe-第" + manuscript.chapterNo() + "章")
                    .scene(ModelScene.CHAPTER_SUMMARY)
                    .build());
            ParsedSummary parsed = parseSummarySafely(raw, true, narrative, history, manuscript.chapterNo());
            if (parsed == null || parsed.entity() == null) {
                log.warn("旁路人物证据观测输出无法解析，chapterNo={}", manuscript.chapterNo());
                return null;
            }
            ChapterSummaryEntity shadow = parsed.entity();
            shadow.setChapterNo(manuscript.chapterNo());
            shadow.setTitle(manuscript.title());
            shadow.setManuscriptHash(manuscript.hash());
            CharacterEvidenceBinder.sanitizeModelSuppliedCharacterFields(shadow);
            CharacterBeatEvidencePolicy.sanitizeNewObservations(shadow, manuscript);
            CharacterEvidenceBinder.BindingResult binding = CharacterEvidenceBinder.bind(
                    shadow, manuscript, history, strictSupport);
            List<CharacterEffect> accepted = shadow.getCharacterEffects() == null
                    ? List.of() : List.copyOf(shadow.getCharacterEffects());
            List<CharacterEffect> pending = shadow.getPendingCharacterEffects() == null
                    ? List.of() : List.copyOf(shadow.getPendingCharacterEffects());
            return new CharacterObservationResult(parsed.diagnostics(), binding, accepted, pending);
        } catch (Exception e) {
            LlmErrorClassifier.rethrowControlSignal(e);
            log.warn("旁路人物证据观测失败，跳过不阻断主流程：chapterNo={}, error={}",
                    manuscript.chapterNo(), e.getMessage());
            return null;
        }
    }

    private String buildCharacterObservePrompt(ChapterManuscript manuscript,
                                               List<ChapterSummaryEntity> history,
                                               StoryProperties.NarrativeProperties narrative,
                                               boolean strictSupport) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是小说人物变化审计员。只从【本章正文】提取真实发生且影响后续剧情的人物变化与观察。");
        appendCharacterExtractionRules(sb, strictSupport, narrative);
        sb.append("\n只输出一个 JSON 对象，不要输出 Markdown 或解释，格式示例：\n")
                .append("""
                        {
                          "characterEffects": [{"character":"人物名","kind":"DECISION|ACTION|COMMITMENT|GOAL|KNOWLEDGE|BELIEF|INTENT|ALIAS","key":"事项短键","state":"按kind合法状态填写","value":"结论","evidence":"正文逐字连续原句","acquisition":"获知或形成方式(知识/信念必填)","referenceId":null}],
                          "characterBeats": [{"name":"人物名","decision":"概括性观察","support":{"decision":{"attribution":"INTERPRETATION","quote":"正文逐字连续原句","context":"含quote的完整连续原句"}}}]
                        }""");
        if (history != null && !history.isEmpty()) {
            String activeFacts = renderCharacterReferenceTable(history, manuscript.chapterNo());
            if (StringUtils.isNotBlank(activeFacts)) {
                sb.append("\n\n").append(activeFacts);
            }
        }
        sb.append("\n\n【本章正文】\n").append(nullToBlank(manuscript.content()));
        return sb.toString();
    }

    private static boolean matchesLedger(String resolved, List<String> pendingForeshadowing) {
        return Reference.parse(resolved).resolve(pendingForeshadowing, Reference::parse) != null;
    }

    /**
     * 重述防膨胀：与【待回收伏笔账】实质重复（任一方向包含且双方达最短字数）的新登记条目剔除——
     * 账本按内容精确匹配，同一悬念的换句重述会反复入账、未填池虚胖。
     * 机械包含匹配是兜底，主要防线是登记纪律（prompt 严禁重述登记）；宁少记不重记
     */
    private void filterRestatedForeshadows(ChapterSummaryEntity summary, List<String> pendingForeshadowing) {
        if (summary.getForeshadowingNew() == null || summary.getForeshadowingNew().isEmpty()
                || pendingForeshadowing == null || pendingForeshadowing.isEmpty()) {
            return;
        }
        List<String> kept = new ArrayList<>();
        List<String> dropped = new ArrayList<>();
        // 账本行可能带 [F7-2] ID 前缀：比对前剥离，否则包含匹配恒不成立，
        // 重述过滤会静默失效（换句重述的伏笔将反复入账、未填池虚胖）
        List<String> pendingTrimmed = pendingForeshadowing.stream()
                .filter(StringUtils::isNotBlank)
                .map(String::trim)
                .map(ChapterMemoryService::stripForeshadowIdPrefix)
                .filter(StringUtils::isNotBlank)
                .toList();
        for (String item : summary.getForeshadowingNew()) {
            if (StringUtils.isBlank(item)) {
                continue;
            }
            String candidate = item.trim();
            boolean restated = pendingTrimmed.stream().anyMatch(pending ->
                    Math.min(pending.length(), candidate.length()) >= RESTATED_MIN_CHARS
                            && (pending.contains(candidate) || candidate.contains(pending)));
            if (restated) {
                dropped.add(candidate);
            } else {
                kept.add(item);
            }
        }
        if (dropped.isEmpty()) {
            return;
        }
        summary.setForeshadowingNew(kept);
        // 种子按**剔除后**的 new 同步收缩——否则种子里留着已被判为重述的条目，
        // 而 new 里没有它，两个字段对同一条线给出相反结论（种子侧还以为它是本章新埋）
        if (summary.getForeshadowSeeds() != null) {
            Set<String> keptContents = kept.stream().map(String::trim).collect(Collectors.toSet());
            summary.setForeshadowSeeds(summary.getForeshadowSeeds().stream()
                    .filter(seed -> seed == null || seed.getContent() == null
                            || keptContents.contains(seed.getContent().trim()))
                    .collect(Collectors.toList()));
        }
        log.info("章节摘要剔除重述伏笔 {} 条（与待回收账实质重复），chapterNo: {}",
                dropped.size(), summary.getChapterNo());
    }

    /**
     * **种子 → 新埋清单的无条件补齐**：把种子里声明了兑现义务
     * （{@code resolvable=TRUE}）而 {@code foreshadowingNew} 里缺失的条目补进 new。
     * 补齐前先过重述闸：与待回收账（剥离 ID 前缀后）实质重复的种子不补——
     * 那是模型换句重述的账本旧线，{@code filterRestatedForeshadows} 只挡 new 侧，
     * 不挡的话重述会借补齐通道绕过过滤重新入账。
     *
     * 为什么必须补：下游账本（{@code ChapterMemoryService.buildPendingForeshadowDetailed}）
     * **只读 {@code foreshadowingNew}**，种子读得再多也只服务于原文引用/重要度/ID。
     * 模型可能只填 seeds 而漏填 new，使真实伏笔对待回收账不可见。
     * 本方法补齐登记遗漏，但不根据数量差臆造新的埋设证据。
     *
     * 为什么不反向做（把 new 里缺失的条目补进 seeds）：seed 携带 excerpt/importance/
     * resolvable 等**埋设现场事实**，机械层凭空造不出来；补出的种子只有 content，
     * 反而会污染后续校验。缺 new 是"登记遗漏"，缺 seed 是"证据不足"，两者不对称。
     *
     * 为什么只补 resolvable=TRUE：prompt 明确要求 {@code resolvable=false} 的条目
     * **不应出现在 new 里**（那是氛围/状态，不承担兑现义务）；补进去会直接违反不变式。
     * {@code resolvable=null}（老数据/模型漏标）同样不补——"宁可漏判不要误判"，
     * 且未标注占比已有专门指标盯着（{@code ForeshadowSpanPolicy.unlabeledRate}）。
     *
     * 为什么不去重种子与 new 的数量差：VOID 出账只清 new、不清 seeds
     * （见 {@code stripVoidedForeshadows} 的契约——种子保留埋设痕迹供复盘）。
     * 故"seeds 多于 new"是**设计内的常态**，本方法只按内容做集合补齐，不推断缺口来源。
     */
    private SeedNewSync syncSeedsIntoNew(ChapterSummaryEntity summary, List<String> pendingForeshadowing, int chapterNo) {
        if (summary.getForeshadowSeeds() == null || summary.getForeshadowSeeds().isEmpty()) {
            return null;
        }
        List<String> newList = summary.getForeshadowingNew() == null
                ? new ArrayList<>() : new ArrayList<>(summary.getForeshadowingNew());
        Set<String> present = newList.stream()
                .filter(StringUtils::isNotBlank)
                .map(String::trim)
                .collect(Collectors.toSet());
        // 与 filterRestatedForeshadows 同款预处理：账本行可能带 [F7-2] ID 前缀，
        // 不剥离的话包含匹配恒不成立，重述种子会借补齐通道入账
        List<String> pendingTrimmed = pendingForeshadowing == null ? List.of()
                : pendingForeshadowing.stream()
                        .filter(StringUtils::isNotBlank)
                        .map(String::trim)
                        .map(ChapterMemoryService::stripForeshadowIdPrefix)
                        .filter(StringUtils::isNotBlank)
                        .toList();
        List<String> added = new ArrayList<>();
        for (ChapterSummaryEntity.SeedEntry seed : summary.getForeshadowSeeds()) {
            if (seed == null || StringUtils.isBlank(seed.getContent())
                    || !Boolean.TRUE.equals(seed.getResolvable())) {
                continue;
            }
            String content = seed.getContent().trim();
            // 与待回收账实质重复 = 重述，直接丢弃（不补、也不留痕——重述不该有兑现义务）
            boolean restated = pendingTrimmed.stream().anyMatch(pending ->
                    Math.min(pending.length(), content.length()) >= RESTATED_MIN_CHARS
                            && (pending.contains(content) || content.contains(pending)));
            if (restated) {
                continue;
            }
            // 双向包含判重（与账本口径一致）：同一悬念的措辞微差不应被当成两条登记。
            // 包含只在较短一侧 ≥ RESTATED_MIN_CHARS 时生效——纯精确相等恒判重；
            // 否则账本里一个四五字的短条目会把含它的完整种子线误判为"已存在"而整条丢掉
            boolean exists = present.stream().anyMatch(p -> p.equals(content)
                    || (Math.min(p.length(), content.length()) >= RESTATED_MIN_CHARS
                            && (p.contains(content) || content.contains(p))));
            if (exists) {
                continue;
            }
            present.add(content);
            added.add(content);
        }
        if (added.isEmpty()) {
            return null;
        }
        newList.addAll(added);
        summary.setForeshadowingNew(newList);
        log.info("章节摘要补齐种子到新埋清单 {} 条（模型只填了 foreshadowSeeds），chapterNo: {}，新增：{}",
                added.size(), chapterNo, added);
        return new SeedNewSync(chapterNo, added.size(), List.copyOf(added));
    }

    /** 种子补 new 的补齐事实：章号 + 补齐条数 + 补齐内容 */
    public record SeedNewSync(int chapterNo, int addedCount, List<String> added) {
    }

    /**
     * 状态事实防编造校验（证据驱动账本的第一道门）：evidence 必须能在当章正文中被定位。
     * 判定走 EvidenceMatch 统一分档（逐字 → 归一化 → 省略号分段 → 短语覆盖），
     * 用于吸收模型惯用的「...」压缩引用与引号/空白差异；完全定位不到的仍移出三账本状态、
     * 转入 pendingFacts（待裁决，不入账本前缀，随 summaries 落盘）。
     * 未填 evidence（降级路径/模型未遵从）→ 同样转入 pendingFacts 待裁决，
     * 不能用缺引文绕过校验；sourceAccount 保留原账本归属，避免裁决回写时错账。
     * 本方法只作用于本章新生成的摘要，不回溯历史数据，
     * 故不存在"旧摘要被二次过滤"的兼容问题
     * 宁可少记一条存疑事实，不可让编造事实污染账本
     */
    private void validateStateEvidence(ChapterSummaryEntity summary, String content) {
        List<ChapterSummaryEntity.StateEntry> pending = new ArrayList<>();
        Map<String, Integer> tierCounts = new LinkedHashMap<>();
        int missing = 0;
        missing += filterVerifiedStates(summary.getCharacterStates(), content, pending, tierCounts,
                ChapterSummaryEntity.AccountKind.CHARACTER);
        missing += filterVerifiedStates(summary.getItemStates(), content, pending, tierCounts,
                ChapterSummaryEntity.AccountKind.ITEM);
        missing += filterVerifiedStates(summary.getFactionStates(), content, pending, tierCounts,
                ChapterSummaryEntity.AccountKind.FACTION);
        summary.setPendingFacts(pending.isEmpty() ? null : pending);
        if (missing > 0) {
            log.warn("章节摘要存在未附证据的状态 {} 条（已转入挂起层待裁决，不入账本），chapterNo: {}",
                    missing, summary.getChapterNo());
        }
        if (!tierCounts.isEmpty()) {
            log.info("章节摘要状态证据分档，chapterNo: {}，入账/隔离档位分布 {}", summary.getChapterNo(), tierCounts);
        }
    }

    /**
     * 逐条校验并就地分割：evidence 可在正文定位的保留在原列表，无法定位的移入 pending，返回未附证据条数。
     * tierCounts 累计全部条目的命中档位（含入账档），供观测与复盘；accountKind 记入隔离条目的来源账本，
     * 供裁决层把救回的事实写回原账本（挂起层是三账本混合的扁平列表，不记来源就会写错账）
     */
    private int filterVerifiedStates(List<ChapterSummaryEntity.StateEntry> entries, String content,
                                     List<ChapterSummaryEntity.StateEntry> pending,
                                     Map<String, Integer> tierCounts,
                                     ChapterSummaryEntity.AccountKind accountKind) {
        if (entries == null || entries.isEmpty()) {
            return 0;
        }
        List<ChapterSummaryEntity.StateEntry> kept = new ArrayList<>();
        int missing = 0;
        for (ChapterSummaryEntity.StateEntry entry : entries) {
            if (entry == null) {
                continue;
            }
            if (accountKind == ChapterSummaryEntity.AccountKind.CHARACTER && entry.getStatus() != null) {
                // 旧提示曾要求在状态前缀拼接腔调。模型沿用该格式时，只去掉腔调并保留其余状态。
                var voicePrefix = CHARACTER_VOICE_PREFIX.matcher(entry.getStatus());
                if (voicePrefix.find()) {
                    String status = entry.getStatus().substring(voicePrefix.end()).strip();
                    if (status.isEmpty()) {
                        continue;
                    }
                    entry.setStatus(status);
                }
            }
            if (StringUtils.isBlank(entry.getEvidence())) {
                missing++;
                // 未附证据**不再直接入账** 修正）：原实现沿用旧规则直接 kept，
                // 等于留了一条后门——模型只要不写引文，角色/物品/势力状态就全部绕过反编造门，
                // 且裁决层永远看不到它们。现转入挂起层待 L1 裁决：
                //  · sourceAccount 必须记——挂起层是三账本混合的扁平列表，不记来源，
                //    裁决回写会按 CHARACTER 兜底，物品/势力状态会被错写到角色账本
                //  · evidenceTier 刻意留空——adjudicable 对空档位放行，裁决层会拟稿并经
                //    EvidenceMatch 复核，救回的仍是"可机械定位"的事实，而不是无条件放行
                // 这与"宁可少记一条存疑事实，不可让编造事实污染账本"一致：
                // 裁决关闭时它们留在挂起层（账本完整度指标会如实反映），而不是混进账本
                entry.setSourceAccount(accountKind.getCode());
                pending.add(entry);
                continue;
            }
            entry.setEvidence(EvidenceMatch.truncate(entry.getEvidence(), EvidenceMatch.STATE_EVIDENCE_MAX_LENGTH));
            EvidenceMatch.Tier tier = EvidenceMatch.classify(entry.getEvidence(), content);
            tierCounts.merge(tier.getCode(), 1, Integer::sum);
            if (tier.isAccepted()) {
                if (tier.isLoose()) {
                    // 放宽留痕档（跨章引用 / 单条短语锚定）虽入账，仍写回档位供观测层统计占比
                    entry.setEvidenceTier(tier.getCode());
                }
                kept.add(entry);
            } else {
                // 引用无法在当章正文定位 → 隔离待裁决，不入账本；档位留痕供裁决层分流
                entry.setEvidenceTier(tier.getCode());
                entry.setSourceAccount(accountKind.getCode());
                pending.add(entry);
            }
        }
        entries.clear();
        entries.addAll(kept);
        return missing;
    }

    /**
     * 一致性事实防编造校验：与状态账本同一套 EvidenceMatch 分档口径（历史上此处用裸 contains，
     * 与状态账本的 indexOf 各自为政，现统一）。空证据直接隔离——一致性事实无证据即不可采信
     */
    private void validateConsistencyEvidence(ChapterSummaryEntity summary, String content) {
        List<ChapterSummaryEntity.ConsistencyFact> facts = summary.getConsistencyFacts();
        if (facts == null || facts.isEmpty()) return;
        List<ChapterSummaryEntity.ConsistencyFact> kept = new ArrayList<>();
        List<ChapterSummaryEntity.ConsistencyFact> pending = new ArrayList<>();
        Map<String, Integer> tierCounts = new LinkedHashMap<>();
        for (ChapterSummaryEntity.ConsistencyFact fact : facts) {
            if (fact == null || StringUtils.isBlank(fact.getEvidence())) {
                pending.add(fact);
                continue;
            }
            fact.setEvidence(EvidenceMatch.truncate(fact.getEvidence(), EvidenceMatch.STATE_EVIDENCE_MAX_LENGTH));
            EvidenceMatch.Tier tier = EvidenceMatch.classify(fact.getEvidence(), content);
            tierCounts.merge(tier.getCode(), 1, Integer::sum);
            if (tier.isAccepted()) {
                if (tier.isLoose()) {
                    fact.setEvidenceTier(tier.getCode());
                }
                kept.add(fact);
            } else {
                fact.setEvidenceTier(tier.getCode());
                pending.add(fact);
            }
        }
        summary.setConsistencyFacts(kept);
        summary.setPendingConsistencyFacts(pending.isEmpty() ? null : pending);
        if (!pending.isEmpty()) {
            log.info("章节摘要一致性事实证据校验未通过 {} 条，已隔离待裁决，chapterNo: {}，档位分布 {}",
                    pending.size(), summary.getChapterNo(), tierCounts);
        }
    }

    /**
     * **数值型事实的机械兜底**：正文里出现了带经济/计量单位的数字，而本章一致性事实里
     * 没有任何 NUMBER 条目覆盖它时，按正文原句回填一条。
     *
     * 模型漏填 consistencyFacts 时，缺失数值锚会使后续章节无法对照既有数量或价格。
     * 回填只依据正文原句，不凭空补出数值。
     *
     * 为什么只兜底"经济/计量"类数字：普通叙述里的数字（年份、年龄、楼层、页码）
     * 本就大量出现，全量回填会把账本灌满噪声。限定在带单位且单位属于价格/数量/金额这一族，
     * 才能既覆盖"资产价格/持仓/金额"这类真正需要跨章一致的事实，又不误伤日常叙述。
     *
     * 为什么回填而不只是告警：告警只在日志里，下一章照样看不到；回填后它会进入
     * 一致性索引与三账本，真正参与后续章节的生成。证据取正文原句，天然通过 EvidenceMatch。
     *
     * 只补"未覆盖"的：本章已有 NUMBER 事实时，说明模型已做登记，机械层不重复也不改写
     * （改写会覆盖模型更准确的语义归类，比如它可能已把该数字归到更贴切的 subject 下）。
     */
    private void backfillNumericFacts(ChapterSummaryEntity summary, String content) {
        if (StringUtils.isBlank(content)) {
            return;
        }
        List<ChapterSummaryEntity.ConsistencyFact> facts = summary.getConsistencyFacts() == null
                ? new ArrayList<>() : new ArrayList<>(summary.getConsistencyFacts());
        boolean hasNumberFact = facts.stream().anyMatch(f -> f != null
                && "NUMBER".equalsIgnoreCase(nullToBlank(f.getType()).trim()));
        if (hasNumberFact) {
            return;
        }
        List<String> sentences = splitSentences(content);
        List<ChapterSummaryEntity.ConsistencyFact> added = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < sentences.size(); i++) {
            String sentence = sentences.get(i).trim();
            if (sentence.length() < MIN_NUMERIC_FACT_SENTENCE) {
                continue;
            }
            // matcher 每次调用都是新对象：必须持有同一个 matcher 才能 find() 后取 group()
            java.util.regex.Matcher numeric = NUMERIC_WITH_UNIT.matcher(sentence);
            if (!numeric.find()) {
                continue;
            }
            // 经济语境允许出现在**本句或相邻句**：真实对话里价格常与"这是什么"分开说
            // 语义主体和具体数值可能在相邻对白中分别交代。
            // 窗口取 ±1 句，既能覆盖"上一句交代行情、下一句报数字"的常见写法，又不至于把整章都算进来。
            if (!hasEconomicContextNear(sentences, i)) {
                continue;
            }
            String value = numeric.group();
            if (!seen.add(value)) {
                continue;
            }
            ChapterSummaryEntity.ConsistencyFact fact = new ChapterSummaryEntity.ConsistencyFact();
            fact.setType("NUMBER");
            fact.setSubject(economicSubjectNear(sentences, i));
            fact.setValue(value);
            fact.setScope("本章");
            fact.setEvidence(sentence.length() > EvidenceMatch.STATE_EVIDENCE_MAX_LENGTH
                    ? sentence.substring(0, EvidenceMatch.STATE_EVIDENCE_MAX_LENGTH) : sentence);
            added.add(fact);
            if (added.size() >= MAX_NUMERIC_FACTS_PER_CHAPTER) {
                break;
            }
        }
        if (added.isEmpty()) {
            return;
        }
        facts.addAll(added);
        summary.setConsistencyFacts(facts);
        log.info("章节摘要数值事实兜底回填 {} 条（模型未登记任何 NUMBER 事实，按正文原句补齐），chapterNo: {}，新增：{}",
                added.size(), summary.getChapterNo(),
                added.stream().map(f -> f.getSubject() + "=" + f.getValue()).toList());
    }

    /** 数值兜底：句长下限（太短的句子容易只有数字没有语义主体） */
    private static final int MIN_NUMERIC_FACT_SENTENCE = 8;
    /** 单章最多回填条数：防止一段行情罗列刷满账本 */
    private static final int MAX_NUMERIC_FACTS_PER_CHAPTER = 5;

    /**
     * 带单位的数字：价格/数量/金额。刻意只认这些单位——年份、年龄、楼层等日常数字不进账本。
     *
     * 覆盖两种口语形态：① {@code 17块 / 3.5元 / 两百枚}；② {@code 七块二 / 三块出头}
     * （中文价格常用"块"后接角位或模糊后缀），两类写法均需覆盖。
     */
    private static final java.util.regex.Pattern NUMERIC_WITH_UNIT = java.util.regex.Pattern.compile(
            "(?:[0-9]+(?:\\.[0-9]+)?|[一二三四五六七八九十百千两几]+(?:十|百|千)?)\\s*(?:块|元|美元|枚|股|万|亿|两(?:银子|白银|黄金)?(?!\\s*[天日夜周月年岁时分秒刻个名位次遍回步种件本页家人半])|文|贯|钱|斤|石|信用点|灵石|金币|银币|铜币)"
                    + "(?:[一二三四五六七八九]|出头|多|左右|上下)?");

    /**
     * 经济语义上下文：句子必须同时出现这些词之一，才认定为"需要跨章一致的数值事实"。
     * 与 {@link #NUMERIC_WITH_UNIT} 是**与**关系——单有数字（"走了三里路"）或单有经济词
     * （"他说起行情"）都不够，避免把无关叙述写进账本。
     *
     * 判定窗口见 {@link #hasEconomicContextNear}：允许落在相邻句，因为真实对话里
     * 价格数字与"这是什么"常常分属两句。
     */
    private static final java.util.regex.Pattern ECONOMIC_CONTEXT = java.util.regex.Pattern.compile(
            "行情|价格|币价|股价|仓位|持仓|补仓|建仓|清仓|割肉|亏损|盈利|本金|市值|估值|融资|报价|跌到|涨到"
                    + "|售价|单价|总价|合计|账本|债务|欠款|借款|赊账|报酬|酬金|赏银|定金|押金|租金|工钱|月钱|薪水|费用|成本|利润|收入|支出|预算|银子|白银|黄金");

    /** 数值句的经济语境判定窗口：本句与前后各一句 */
    private static final int ECONOMIC_CONTEXT_WINDOW = 1;

    /** 在 {@code index} 的 ±{@link #ECONOMIC_CONTEXT_WINDOW} 句范围内找经济语境 */
    private static boolean hasEconomicContextNear(List<String> sentences, int index) {
        int from = Math.max(0, index - ECONOMIC_CONTEXT_WINDOW);
        int to = Math.min(sentences.size() - 1, index + ECONOMIC_CONTEXT_WINDOW);
        for (int i = from; i <= to; i++) {
            if (ECONOMIC_CONTEXT.matcher(sentences.get(i)).find()) {
                return true;
            }
        }
        return false;
    }

    /** 取窗口内首个经济语境词作为 subject；取不到时用通用标签（已通过语境判定，必有） */
    private static String economicSubjectNear(List<String> sentences, int index) {
        int from = Math.max(0, index - ECONOMIC_CONTEXT_WINDOW);
        int to = Math.min(sentences.size() - 1, index + ECONOMIC_CONTEXT_WINDOW);
        for (int i = from; i <= to; i++) {
            java.util.regex.Matcher m = ECONOMIC_CONTEXT.matcher(sentences.get(i));
            if (m.find()) {
                return m.group();
            }
        }
        return "数值";
    }

    /** 按句末符与换行切句（与 StyleStatService 同口径，供数值兜底逐句扫描） */
    private static List<String> splitSentences(String text) {
        return java.util.Arrays.stream(text.split("[。！？…\\n]+"))
                .map(String::trim)
                .filter(StringUtils::isNotEmpty)
                .toList();
    }

    /**
     * 优先从正式稿首行提取实际章节标题，无首行标题时回退计划标题。
     */
    static String resolveManuscriptTitle(String content, String fallbackTitle) {
        if (StringUtils.isNotBlank(content)) {
            for (String line : content.split("\\R")) {
                String trimmed = line == null ? "" : line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                var matcher = MANUSCRIPT_FIRST_LINE_TITLE.matcher(trimmed);
                if (matcher.matches()) {
                    String extracted = cn.novel.yonren.types.utils.ChapterTitleNormalizer.normalize(matcher.group(1));
                    if (StringUtils.isNotBlank(extracted)) {
                        return extracted;
                    }
                }
                break;
            }
        }
        return fallbackTitle;
    }

    private String nullToBlank(String value) {
        return value == null ? "" : value;
    }

}
