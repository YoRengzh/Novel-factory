package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity;
import cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult;
import cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult.Decision;
import cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult.Source;
import cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult.Status;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowEvidence;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowIds;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowSpanPolicy;
import cn.novel.yonren.domain.novel.service.job.GenerationJob;
import cn.novel.yonren.types.enums.ModelScene;
import cn.novel.yonren.types.utils.JsonParseFallback;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 冻结选项、核验正文，再产出唯一可驱动状态变更的章内结果。 */
@Slf4j
final class ForeshadowAdjudicator {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final int PROMPT_TEXT_LIMIT = 240;
    private static final String SYSTEM_PROMPT = """
            你是伏笔账本审计员。只在给定选项内选择，身份、主客体、动作方向、肯定/否定和事件必须一致。
            回收须已在本章兑现，提及、打算、假设或再次埋设不算。埋设须在本章实际出现对应悬念或承诺。
            不得把仅共享人物、地点、道具的不同事件配对；一个排期只能绑定一条种子。
            匹配时引用本章逐字连续的支撑原文（最多80字）；不存在、语义不符为 REJECTED，拿不准为 UNVERIFIED。
            只输出一个 JSON 对象，格式：
            {"resolutions":[{"index":1,"candidateKey":"C1","status":"CONFIRMED","quote":"连续原句"}],
             "plantings":[{"index":1,"planKey":null,"status":"REJECTED","quote":null}]}
            index 必须对应待核验行；未用任务返回空数组。REJECTED 和 UNVERIFIED 都用 null 选项。""";

    private final LlmGateway gateway;
    private final StoryProperties properties;

    ForeshadowAdjudicator(LlmGateway gateway, StoryProperties properties) {
        this.gateway = gateway;
        this.properties = properties;
    }

    ForeshadowChapterResult adjudicate(StoryVO story, ChapterSummaryEntity summary, ChapterManuscript manuscript,
                                       List<ChapterMemoryService.PendingForeshadow> pending,
                                       List<ForeshadowScheduleEntity> schedules, boolean allowModel) {
        var config = properties.getForeshadowAdjudicate();
        int candidateLimit = config == null ? 20 : Math.max(1, config.getCandidateLimit());
        int maxItems = config == null ? 8 : Math.max(1, config.getMaxItems());
        Batch resolutions = prepare(false, resolutionQueries(summary), pendingOptions(pending, manuscript.chapterNo(), candidateLimit), manuscript);
        Batch plantings = prepare(true, plantingQueries(summary), scheduleOptions(schedules, manuscript.chapterNo(), candidateLimit), manuscript);
        int resolutionCount = Math.min(maxItems, resolutions.pending().size());
        var resolutionBatch = resolutions.pending().subList(0, resolutionCount);
        var plantingBatch = plantings.pending().subList(0, Math.min(maxItems - resolutionCount, plantings.pending().size()));
        String reason = config == null || !config.isEnabled() ? "DISABLED" : !allowModel ? "BUDGET" : null;
        JsonNode output = null;
        if ((!resolutionBatch.isEmpty() || !plantingBatch.isEmpty()) && reason == null) {
            try {
                if (story == null || !gateway.supportsDedicatedScene(story.getModule(), ModelScene.FORESHADOW_ADJUDICATE)) {
                    reason = "NO_MODEL";
                } else {
                    String raw = gateway.complete(story.getModule(), LlmCall.builder()
                            .systemPrompt(SYSTEM_PROMPT)
                            .userPrompt(prompt(manuscript, resolutions, resolutionBatch, plantings, plantingBatch))
                            .label("foreshadow-adjudicate-第" + manuscript.chapterNo() + "章")
                            .scene(ModelScene.FORESHADOW_ADJUDICATE).build());
                    output = JsonParseFallback.parseComplete(raw, ForeshadowAdjudicator::parseOutput);
                    if (output == null || !output.isObject()) reason = "INVALID_OUTPUT";
                }
            } catch (Exception failure) {
                try {
                    LlmErrorClassifier.rethrowControlSignal(failure);
                    reason = "MODEL_UNAVAILABLE";
                    log.warn("第 {} 章伏笔灰区裁决不可用，候选保持未核验：{}", manuscript.chapterNo(), failure.toString());
                } catch (GenerationJob.BudgetExceededException budget) {
                    reason = "BUDGET";
                }
            }
        }
        apply(resolutions, resolutionBatch, output == null ? null : output.get("resolutions"), "candidateKey", reason, manuscript);
        apply(plantings, plantingBatch, output == null ? null : output.get("plantings"), "planKey", reason, manuscript);
        return new ForeshadowChapterResult(ForeshadowChapterResult.CURRENT_VERSION, manuscript.hash(),
                plantings.results(), resolutions.results());
    }

    private static JsonNode parseOutput(String raw) {
        try {
            return JSON.readTree(raw);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return null;
        }
    }

    private static List<Query> resolutionQueries(ChapterSummaryEntity summary) {
        Map<String, Query> queries = new LinkedHashMap<>();
        if (summary.getForeshadowResolutionClaims() != null) {
            for (var claim : summary.getForeshadowResolutionClaims()) {
                if (claim == null || StringUtils.isAllBlank(claim.foreshadowId(), claim.content())) continue;
                String id = StringUtils.isBlank(claim.foreshadowId()) ? null : ForeshadowIds.canonicalId(claim.foreshadowId());
                String text = StringUtils.defaultIfBlank(claim.content(), claim.foreshadowId());
                if (id == null && StringUtils.isNotBlank(claim.foreshadowId())) id = claim.foreshadowId();
                addResolution(queries, text, id, claim.quote());
            }
        }
        if (summary.getForeshadowingResolved() != null) {
            for (String raw : summary.getForeshadowingResolved()) {
                if (StringUtils.isBlank(raw)) continue;
                String id = ForeshadowIds.Reference.parse(raw).id();
                addResolution(queries, raw, id, null);
            }
        }
        return List.copyOf(queries.values());
    }

    private static void addResolution(Map<String, Query> queries, String text, String id, String quote) {
        String key = id == null ? "text:" + ForeshadowSpanPolicy.normalize(text) : "id:" + id;
        queries.computeIfAbsent(key, ignored -> new Query(queries.size() + 1, text, id, null, quote));
    }

    private static List<Query> plantingQueries(ChapterSummaryEntity summary) {
        List<Query> queries = new ArrayList<>();
        if (summary.getForeshadowSeeds() == null) return queries;
        Set<String> registered = new HashSet<>();
        if (summary.getForeshadowingNew() != null) {
            summary.getForeshadowingNew().stream().map(ForeshadowSpanPolicy::normalize).forEach(registered::add);
        }
        for (var seed : summary.getForeshadowSeeds()) {
            if (seed == null) continue;
            String requested = seed.getScheduleId();
            seed.setScheduleId(null);
            seed.setScheduledPayoffChapter(null);
            String fid = ForeshadowIds.canonicalId(seed.getForeshadowId());
            if (fid == null || Boolean.FALSE.equals(seed.getResolvable()) || StringUtils.isBlank(seed.getContent())
                    || !registered.contains(ForeshadowSpanPolicy.normalize(seed.getContent()))) continue;
            String sid = ForeshadowIds.extractScheduleId(requested);
            queries.add(new Query(queries.size() + 1, seed.getContent(), sid == null ? requested : sid, fid, seed.getExcerpt()));
        }
        return queries;
    }

    private static List<Option> pendingOptions(List<ChapterMemoryService.PendingForeshadow> pending, int chapterNo, int limit) {
        List<Option> options = new ArrayList<>();
        if (pending == null) return options;
        for (var item : pending) {
            if (item == null || item.chapterNo() >= chapterNo || StringUtils.isBlank(item.content())) continue;
            String fid = ForeshadowIds.canonicalId(item.foreshadowId());
            options.add(new Option("C" + (options.size() + 1), fid, item.chapterNo(), item.content()));
            if (options.size() >= limit) break;
        }
        return options;
    }

    private static List<Option> scheduleOptions(List<ForeshadowScheduleEntity> schedules, int chapterNo, int limit) {
        List<Option> options = new ArrayList<>();
        for (var line : ForeshadowScheduleService.scheduleLines(schedules)) {
            if (!line.plantable(chapterNo)) continue;
            options.add(new Option("P" + (options.size() + 1), line.scheduleId(), line.latest().getPlantChapter(), line.latest().getIntent()));
            if (options.size() >= limit) break;
        }
        return options;
    }

    private static Batch prepare(boolean planting, List<Query> queries, List<Option> options, ChapterManuscript manuscript) {
        Map<Integer, Option> targets = new HashMap<>();
        Map<Option, Integer> explicitCounts = new HashMap<>();
        Map<Option, Integer> textCounts = new HashMap<>();
        for (Query query : queries) {
            var matches = options.stream().filter(option -> query.requested() == null
                    ? sameText(query.text(), option.content()) : query.requested().equals(option.id())).limit(2).toList();
            if (matches.size() != 1) continue;
            Option option = matches.get(0);
            targets.put(query.index(), option);
            (query.requested() == null ? textCounts : explicitCounts).merge(option, 1, Integer::sum);
        }
        Map<Integer, Decision> decisions = new LinkedHashMap<>();
        Set<Option> taken = new HashSet<>();
        List<Query> grey = new ArrayList<>();
        for (Query query : queries) {
            Option target = targets.get(query.index());
            String quote = ForeshadowEvidence.locatedQuote(query.quote(), manuscript.content());
            boolean uniqueClaim = target != null && (query.requested() == null
                    ? explicitCounts.getOrDefault(target, 0) == 0 && textCounts.getOrDefault(target, 0) == 1
                    : explicitCounts.getOrDefault(target, 0) == 1);
            if (uniqueClaim && sameText(query.text(), target.content())
                    && ForeshadowEvidence.quotesClaim(quote, target.content(), manuscript.content(), !planting)) {
                decisions.put(query.index(), confirm(planting, query, target, quote, Source.LOCAL, manuscript.chapterNo()));
                taken.add(target);
            } else if (query.requested() != null && target == null) {
                decisions.put(query.index(), unanswered(query, Status.UNVERIFIED, Source.NONE, "INVALID_SELECTION"));
            } else {
                grey.add(query);
            }
        }
        List<Option> available = options.stream().filter(option -> !taken.contains(option)).toList();
        grey.removeIf(query -> {
            if (available.stream().anyMatch(option -> query.requested() == null || query.requested().equals(option.id()))) return false;
            decisions.put(query.index(), unanswered(query, Status.UNVERIFIED, Source.NONE, "NO_CANDIDATE"));
            return true;
        });
        return new Batch(planting, queries, grey, available, decisions);
    }

    private static void apply(Batch batch, List<Query> selected, JsonNode verdicts, String keyField,
                              String reason, ChapterManuscript manuscript) {
        Map<Integer, JsonNode> byIndex = new HashMap<>();
        Set<Integer> duplicates = new HashSet<>();
        if (verdicts != null && verdicts.isArray()) {
            for (JsonNode row : verdicts) {
                JsonNode index = row.path("index");
                if (index.isIntegralNumber() && index.canConvertToInt() && byIndex.putIfAbsent(index.intValue(), row) != null) {
                    duplicates.add(index.intValue());
                }
            }
        }
        Map<Option, Integer> claims = new HashMap<>();
        Map<Integer, Option> confirmed = new HashMap<>();
        Map<Integer, String> quotes = new HashMap<>();
        Set<Integer> sent = selected.stream().map(Query::index).collect(java.util.stream.Collectors.toSet());
        for (Query query : selected) {
            JsonNode item = byIndex.get(query.index());
            if (reason != null || item == null || duplicates.contains(query.index())) continue;
            JsonNode key = item.get(keyField);
            JsonNode statusNode = item.get("status");
            if (statusNode != null && !statusNode.isTextual()) continue;
            String status = statusNode == null ? "" : statusNode.textValue();
            if (key != null && key.isNull() && (status.isEmpty() || "REJECTED".equals(status))) {
                batch.decisions().put(query.index(), unanswered(query, Status.REJECTED, Source.MODEL, "NOT_MATCHED"));
                continue;
            }
            if (key == null || !key.isTextual() || (!status.isEmpty() && !"CONFIRMED".equals(status))) continue;
            var target = batch.options().stream().filter(option -> option.key().equalsIgnoreCase(key.asText().trim())
                    && (query.requested() == null || query.requested().equals(option.id()))).findFirst().orElse(null);
            String quote = ForeshadowEvidence.locatedQuote(item.path("quote").textValue(), manuscript.content());
            if (target == null || quote == null) continue;
            confirmed.put(query.index(), target);
            quotes.put(query.index(), quote);
            claims.merge(target, 1, Integer::sum);
        }
        for (Query query : batch.pending()) {
            if (batch.decisions().containsKey(query.index())) continue;
            Option target = confirmed.get(query.index());
            if (target != null && claims.get(target) == 1 && !omittedClaim(batch.pending(), sent, target)) {
                batch.decisions().put(query.index(), confirm(batch.planting(), query, target, quotes.get(query.index()),
                        Source.MODEL, manuscript.chapterNo()));
            } else {
                String cause = target != null ? "CONFLICT" : !sent.contains(query.index()) ? "ITEM_LIMIT"
                        : reason != null ? reason : "NOT_VERIFIED";
                batch.decisions().put(query.index(), unanswered(query, Status.UNVERIFIED, Source.NONE, cause));
            }
        }
    }

    /** 输入预算截断后仍有明确争用时，不能用只看过一半候选的结论抢占。 */
    private static boolean omittedClaim(List<Query> pending, Set<Integer> sent, Option target) {
        return pending.stream().anyMatch(query -> !sent.contains(query.index()) && (query.requested() == null
                ? sameText(query.text(), target.content()) : query.requested().equals(target.id())));
    }

    private static boolean sameText(String a, String b) {
        return ForeshadowSpanPolicy.normalize(a).equals(ForeshadowSpanPolicy.normalize(b));
    }

    private static Decision confirm(boolean planting, Query query, Option target, String quote, Source source, int chapterNo) {
        return new Decision(query.text(), planting ? query.seedId() : target.id(), planting ? target.id() : null,
                planting ? chapterNo : target.plantChapter(), target.id() == null ? target.content() : null,
                Status.CONFIRMED, source, quote, null);
    }

    private static Decision unanswered(Query query, Status status, Source source, String reason) {
        return new Decision(query.text(), query.seedId(), null, null, null, status, source, null, reason);
    }

    private static String prompt(ChapterManuscript manuscript, Batch resolutions, List<Query> resolutionBatch,
                                 Batch plantings, List<Query> plantingBatch) {
        StringBuilder sb = new StringBuilder("第 ").append(manuscript.chapterNo()).append(" 章");
        appendBatch(sb, "待核验回收", resolutions, resolutionBatch);
        appendBatch(sb, "待核验埋设", plantings, plantingBatch);
        return sb.append("\n\n【本章正文】\n").append(manuscript.content()).toString();
    }

    private static void appendBatch(StringBuilder sb, String label, Batch batch, List<Query> selected) {
        if (selected.isEmpty()) return;
        sb.append("\n\n【").append(label).append("】");
        for (Query q : selected) {
            sb.append('\n').append(q.index()).append(". ").append(StringUtils.abbreviate(q.text(), PROMPT_TEXT_LIMIT));
            if (q.requested() != null) sb.append("（摘要认领：").append(q.requested()).append("）");
        }
        sb.append("\n选项：");
        for (Option option : batch.options()) {
            sb.append('\n').append(option.key()).append("（第").append(option.plantChapter()).append("章");
            if (option.id() != null) sb.append(" / ").append(option.id());
            sb.append("）：").append(StringUtils.abbreviate(option.content(), PROMPT_TEXT_LIMIT));
        }
    }

    private record Query(int index, String text, String requested, String seedId, String quote) { }
    private record Option(String key, String id, int plantChapter, String content) { }
    private record Batch(boolean planting, List<Query> queries, List<Query> pending, List<Option> options,
                         Map<Integer, Decision> decisions) {
        List<Decision> results() {
            return queries.stream().map(query -> decisions.get(query.index())).toList();
        }
    }
}
