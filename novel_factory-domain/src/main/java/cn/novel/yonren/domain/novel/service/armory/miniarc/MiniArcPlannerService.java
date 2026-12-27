package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.config.PromptBudgetProperties;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcFactChange;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcProgress;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcReview;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.BibleFact;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterDepthSettings;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.CreativeNotes;
import cn.novel.yonren.domain.novel.service.armory.StoryCommandAssembler;
import cn.novel.yonren.domain.novel.service.armory.authoring.StoryAuthoringService;
import cn.novel.yonren.domain.novel.service.armory.character.CharacterContextAssembler;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.LlmRuntimeConfig;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmInvokeService;
import cn.novel.yonren.domain.novel.service.armory.memory.OutlineSegmentParser;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import cn.novel.yonren.domain.novel.service.armory.plan.StoryPacing;
import cn.novel.yonren.domain.novel.service.armory.prompt.ChapterGoalWindowPolicy;
import cn.novel.yonren.types.enums.ModelScene;
import cn.novel.yonren.types.enums.PromptScene;
import cn.novel.yonren.types.enums.ResponseCode;
import cn.novel.yonren.types.exception.AppException;
import cn.novel.yonren.types.utils.JsonParseFallback;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonMerge;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import jakarta.annotation.Resource;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 小幕整幕规划与材料装配：作者底稿筛选、排戏、按构想检索取证与选材、正文材料装配。
 *
 * <p>排戏与选材使用 CHAPTER_PLAN 路由并带独立调用标签；不写逐章计划，不做场景自动补满，
 * 不保留 keepKeys / 预计跨度 / 收束信号。旧格式只读兼容逻辑位于 {@link DynamicBible} 等读取处。
 */
@Service
@Slf4j
public class MiniArcPlannerService {

    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(com.fasterxml.jackson.core.json.JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
            .enable(com.fasterxml.jackson.databind.MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    /** 单幕自然章数参考上限：对齐大模型单次高质量长文本甜区（约 2-3 章 / 4000-6000 字），避免大批量请求把单幕拉成走马灯。 */
    public static final int MAX_CHAPTERS_PER_ARC = 3;
    /** 选材候选与上章尾文重叠超过该字数时，在选材展示侧折叠重合后缀以省出候选预算，短问答仍保持完整。 */
    private static final int SELECTION_TAIL_FOLD_THRESHOLD = 200;
    private static final String PREV_ARC_TIME_QUERY = "上一幕写到了什么时候，现在是几月、什么学期？";
    private static final String PREV_ARC_EXCERPT_HEADING = "【上一幕正文节选，按原章段顺序】";
    private static final int PREV_ARC_EXCERPT_MAX_CHARS = 800;
    private static final int PREV_ARC_SEARCH_MAX_WINDOWS = 8;
    private static final int PREV_ARC_SEARCH_MAX_CHARS = 4000;
    private static final int CORRECTION_MAX_ORIGINAL_CHARS = 80;
    private static final int CORRECTION_MAX_GROWTH_CHARS = 15;
    private static final double CORRECTION_CONCEPTION_MAX_RATIO = 0.45;

    private static final Pattern CHARACTER_NAME_SPLIT = Pattern.compile("[：:（(，,、\\s　—-]");
    private static final Pattern CHARACTER_HEADER = Pattern.compile(
            "^(?:[-*\\d.、\\s]+)?(?:主要人物|配角|角色|人物)?[\\p{IsHan}A-Za-z·]{1,20}\\s*[:：()（—-]");
    private static final Pattern CHARACTER_LIMIT = Pattern.compile("绝不|从不|决不|永不|严禁|不得|不能|禁止|必须|只许|滴酒不沾");
    private static final Pattern SECRET = Pattern.compile("幕后黑手|真凶|真名|真身|隐藏身份|真实身份|真正身份|谜底|暗号|密语|内鬼|结局|最终|将来|未来|揭晓|揭露|秘密");
    private static final Set<String> LEGACY_INITIAL_KEYS = Set.of("主人公", "主要人物", "世界观与处境");

    @Resource
    private LlmInvokeService llmInvokeService;

    @Autowired(required = false)
    private StoryMemoryService storyMemoryService;

    @Autowired(required = false)
    private StoryProperties storyProperties;

    @Autowired(required = false)
    private PromptBudgetProperties promptBudgetProperties;

    @Autowired(required = false)
    private LlmRuntimeConfig llmRuntimeConfig;

    // ==================== 输入输出类型 ====================

    public record BibleUnit(String id, String kind, String name, String text, int order) {
    }

    public record AuthorBible(List<BibleUnit> allUnits, List<String> visibleIds, String sourceHash) {
        public List<BibleUnit> visibleUnits() {
            Set<String> ids = new LinkedHashSet<>(visibleIds == null ? List.of() : visibleIds);
            return allUnits.stream().filter(u -> ids.contains(u.id())).sorted(Comparator.comparingInt(BibleUnit::order)).toList();
        }
    }

    @Data
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public static class ArcIdeaOutput {
        private String when;
        private String conception;
        private List<String> queries;
        private String outlineRef;
    }

    public record ArcIdea(String when, String conception, List<String> queries, String outlineRef) {
    }

    public record Candidate(String id, String kind, Integer chapterNo, String sourceLabel,
                            String text, double score, HistoryManuscriptLookupService.Passage passage) {
    }

    public record CorrectionItem(String field, String original, String replacement, String sourceId, String quote) {
    }

    public record CandidateVisibility(String visiblePrefix, String foldedSuffix) {
    }

    public record CorrectionEvidence(String field, String original, String replacement, String sourceId,
                                    String sourceLabel, String sourceKey, String quote) {
    }

    public record RejectedCorrection(String field, String original, String replacement, String sourceId,
                                     String quote, String reason) {
    }

    public record CorrectionDecision(ArcIdea effectiveIdea, List<CorrectionEvidence> evidence,
                                     List<RejectedCorrection> rejected) {
    }

    public record WriterHandover(String writerPrompt, CorrectionDecision decision) {
        public ArcIdea effectiveIdea() {
            return decision != null ? decision.effectiveIdea() : null;
        }
    }

    public record MaterialSelection(List<Candidate> selectedPassages, List<BibleFact> selectedFacts,
                                    boolean modelUsed, List<CorrectionItem> corrections,
                                    List<RejectedCorrection> malformedCorrections,
                                    Map<String, CandidateVisibility> candidateVisibilities) {
        public MaterialSelection {
            selectedPassages = selectedPassages == null ? List.of() : List.copyOf(selectedPassages);
            selectedFacts = selectedFacts == null ? List.of() : List.copyOf(selectedFacts);
            corrections = corrections == null ? List.of() : List.copyOf(corrections);
            malformedCorrections = malformedCorrections == null ? List.of() : List.copyOf(malformedCorrections);
            candidateVisibilities = candidateVisibilities == null ? Map.of() : Map.copyOf(candidateVisibilities);
        }

        public MaterialSelection(List<Candidate> selectedPassages, List<BibleFact> selectedFacts,
                                 boolean modelUsed) {
            this(selectedPassages, selectedFacts, modelUsed, List.of(), List.of(), Map.of());
        }
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SelectionOutput {
        // 旧响应的两组编号也合并读取，材料类型由编号决定。
        @JsonAlias({"evidenceIds", "factRefs"})
        @JsonMerge
        private List<String> ids;
        private List<CorrectionItem> corrections;
        private List<RejectedCorrection> malformedCorrections;
    }

    private record CandidateDisplay(String renderedLine, String visiblePrefix, String foldedSuffix) {
    }

    private record BlockSpec(String label, int priority, String content, boolean essential, String heading) {
        BlockSpec(String label, int priority, String content, boolean essential) {
            this(label, priority, content, essential, "");
        }
    }

    private record ReviewEntry(int start, int end, String brief, long words, String time) {
    }

    private record PrevArcBounds(int startChapter, int endChapter, String result) {
    }

    private record ParaKey(int chapterNo, int paragraphNo) implements Comparable<ParaKey> {
        @Override
        public int compareTo(ParaKey other) {
            int c = Integer.compare(this.chapterNo, other.chapterNo);
            return c != 0 ? c : Integer.compare(this.paragraphNo, other.paragraphNo);
        }
    }

    private record PackResult(List<BlockSpec> present, Map<String, String> admitted, int renderedLength) {
    }

    // ==================== 作者底稿 ====================

    /** 将作者底稿按完整句/条目编号；世界规则与主角经历不跨句截残。 */
    public static List<BibleUnit> bibleUnits(StoryContextEntity story) {
        if (story == null) {
            return List.of();
        }
        List<BibleUnit> units = new ArrayList<>();
        String[] cast = StoryCommandAssembler.splitProtagonistAndCharacters(
                story.getProtagonist(), story.getCharacterProfiles());
        for (String piece : splitAuthorUnits(story.getWorldSetting())) {
            units.add(new BibleUnit("U" + (units.size() + 1), "WORLD", null, piece, units.size()));
        }
        for (String piece : splitAuthorUnits(cast[0])) {
            units.add(new BibleUnit("U" + (units.size() + 1), "PROTAGONIST", null, piece, units.size()));
        }
        addCharacters(units, cast[1]);
        return List.copyOf(units);
    }

    private static List<String> splitAuthorUnits(String text) {
        if (StringUtils.isBlank(text)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (String line : text.split("\\R")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            // 按句末标点或分号切分完整句，不拆逗号相连的否定/条件分句
            String[] sentences = trimmed.split("(?<=[。！？!?])|(?<=；)");
            for (String sentence : sentences) {
                if (StringUtils.isNotBlank(sentence)) result.add(sentence.strip());
            }
        }
        return result;
    }

    /** 先确定人物归属，再独立编号。续句不另造人物，后续身份也不随姓名自动公开。 */
    private static void addCharacters(List<BibleUnit> units, String text) {
        if (StringUtils.isBlank(text)) return;
        String owner = null;
        for (String line : text.split("\\R")) {
            boolean first = true;
            for (String piece : splitAuthorUnits(line)) {
                // 兼容一行一人的“人名，说明”格式。句内逗号不是换人标记。
                boolean commaEntry = first && piece.matches("^[\\p{IsHan}A-Za-z·]{2,6}[，,].*")
                        && !CHARACTER_LIMIT.matcher(piece).lookingAt();
                if (owner == null || CHARACTER_HEADER.matcher(piece).find() || commaEntry) {
                    owner = characterNameOf(piece);
                }
                units.add(new BibleUnit("U" + (units.size() + 1), "CHARACTER", owner, piece, units.size()));
                first = false;
            }
        }
    }

    private static String namedText(BibleUnit unit) {
        if (StringUtils.isBlank(unit.name()) || unit.text().startsWith(unit.name())) return unit.text();
        return unit.name() + "：" + unit.text();
    }

    private static String characterNameOf(String entry) {
        String head = entry.strip().replaceAll("^[-*\\d.、\\s]+", "");
        var m = CHARACTER_NAME_SPLIT.matcher(head);
        if (m.find()) {
            head = head.substring(0, m.start()).strip();
        }
        head = head.replaceFirst("^(主要人物|配角|角色|人物)[:：]?", "").strip();
        if (head.length() <= 20 && !head.isEmpty()) {
            return head;
        }
        return head.substring(0, Math.min(6, head.length()));
    }

    public static String bibleSourceHash(List<BibleUnit> units) {
        return bibleSourceHash(units, null);
    }

    /** 筛选规则、人物归属或当前大纲段原文变化均须重筛。 */
    public static String bibleSourceHash(List<BibleUnit> units, String stageKey) {
        StringBuilder sb = new StringBuilder("VISIBLE_V2\n");
        for (BibleUnit u : units) {
            sb.append(u.id()).append('|').append(u.kind()).append('|')
                    .append(StringUtils.defaultString(u.name())).append('|').append(u.text()).append('\n');
        }
        if (StringUtils.isNotBlank(stageKey)) {
            sb.append("STAGE|").append(stageKey.strip()).append('\n');
        }
        return ChapterManuscript.digest(sb.toString());
    }

    // 时间线是稀疏历史。当前没有年份时，不让更早的年份替本章决定所处阶段。
    private static StoryPacing.OutlineAlignment alignment(OutlineSegmentParser.Outline outline, int startChapter,
                                                         List<ChapterSummaryEntity> history) {
        var target = outline.segmentFor(startChapter);
        if (target != null && target.yearStart() != null && history != null && !history.isEmpty()) {
            var latest = history.get(history.size() - 1);
            if (!Objects.equals(latest.getChapterNo(), startChapter - 1)
                    || StoryPacing.parseYear(MiniArcClock.timelinePoint(latest)) == null) return null;
            return StoryPacing.align(outline, startChapter, List.of(latest));
        }
        return StoryPacing.align(outline, startChapter, history);
    }

    static String outlineSegmentKey(StoryContextEntity story, List<ChapterSummaryEntity> history, int startChapter) {
        if (story == null || StringUtils.isBlank(story.getChapterGoal())) {
            return "";
        }
        var parsed = OutlineSegmentParser.parse(story.getChapterGoal());
        var alignment = alignment(parsed, startChapter, history);
        var segment = alignment != null && alignment.activeSegment() != null
                ? alignment.activeSegment() : parsed.segmentFor(startChapter);
        return segment == null ? "" : segment.startChapter() + "-" + segment.endChapter();
    }

    /**
     * 开书、作者修改底稿或推进至新大纲阶段时，让模型挑当前可见的片段编号，程序按作者顺序回取原文；
     * 同阶段且底稿未改动时复用上一幕已保存的可见编号。不把模型重写的一份世界观落盘。
     */
    public AuthorBible prepareAuthorBible(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                                          List<ChapterSummaryEntity> history, int startChapter,
                                          Map<String, String> usedPromptMap) {
        StoryContextEntity story = command.getStoryContextEntity();
        List<BibleUnit> all = bibleUnits(story);
        String stageOutline = StringUtils.defaultIfBlank(currentOutlineSegmentText(story, history, startChapter),
                StringUtils.defaultIfBlank(story.getChapterGoal(), StringUtils.defaultString(story.getOutline())));
        String stageKey = outlineSegmentKey(story, history, startChapter) + "\n" + stageOutline;
        String hash = bibleSourceHash(all, stageKey);
        ArcReview latestWithBible = null;
        if (history != null) {
            for (int i = history.size() - 1; i >= 0; i--) {
                ArcReview review = history.get(i).getArcReview();
                if (review != null && review.getBibleSourceHash() != null) {
                    latestWithBible = review;
                    break;
                }
            }
        }
        if (latestWithBible != null && hash.equals(latestWithBible.getBibleSourceHash())
                && latestWithBible.getBibleUnitIds() != null) {
            Set<String> ids = new LinkedHashSet<>(latestWithBible.getBibleUnitIds());
            List<String> valid = all.stream().filter(u -> ids.contains(u.id())).map(BibleUnit::id).toList();
            if (valid.size() == ids.size()) return new AuthorBible(all, valid, hash);
        }
        StoryVO storyVO = command.getStoryVO() != null ? command.getStoryVO()
                : (storyProperties != null ? storyProperties.toStoryVO() : null);
        List<String> selectedIds = filterVisibleUnits(storyVO, story, all, startChapter,
                previousArcResult(history, startChapter), stageOutline, usedPromptMap);
        return new AuthorBible(all, selectedIds, hash);
    }

    private List<String> filterVisibleUnits(StoryVO storyVO, StoryContextEntity story, List<BibleUnit> all, int startChapter,
                                            String lastResult, String stageOutline, Map<String, String> usedPromptMap) {
        if (all.isEmpty()) {
            return List.of();
        }
        if (llmInvokeService != null && storyVO != null && story != null) {
            StringBuilder sb = new StringBuilder();
            sb.append("下面是作者提供的世界观、主角与人物资料，其中可能混有未来成长、未揭晓身份或结局安排。\n")
                    .append("请挑出对第 ").append(startChapter)
                    .append(" 章及当前阶段读者与写手已经可见、应当遵守的片段编号；保留当前阶段会登场人物的姓名和基础关系，未到阶段的人物、未揭晓的身份和远期结局不要选入。")
                    .append("同一人物可能有多条，须同时保留其当前已生效的代词、行为禁忌和承诺，不要只选姓名。")
                    .append("只按编号选择，不要改写原文。只输出 JSON：{\"visibleIds\":[\"U1\",\"U2\"]}\n\n");
            if (StringUtils.isNotBlank(stageOutline)) sb.append("当前大纲阶段：").append(stageOutline).append("\n\n");
            if (StringUtils.isNotBlank(lastResult)) sb.append("上幕实际结果：").append(lastResult).append("\n\n");
            for (BibleUnit u : all) {
                String kindLabel = switch (u.kind()) {
                    case "WORLD" -> "世界规则";
                    case "PROTAGONIST" -> "主角";
                    default -> "人物";
                };
                sb.append('[').append(u.id()).append("]（").append(kindLabel).append("）").append(namedText(u)).append('\n');
            }
            PromptContext ctx = PromptContext.builder().theme(story.getTheme()).style(story.getStyle())
                    .chapterNo(startChapter).miniArcMode(true).skipDynamicReferences(true).build();
            for (int attempt = 1; attempt <= 2; attempt++) {
                try {
                    String raw = llmInvokeService.invokeWithScene(storyVO, PromptScene.CHAPTER_PLAN, ctx,
                            sb.toString(), usedPromptMap, ModelScene.CHAPTER_PLAN,
                            "mini-arc-bible-filter-第" + startChapter + "章", null);
                    List<String> ids = parseVisibleIds(raw, all);
                    if (ids != null) {
                        return ids;
                    }
                } catch (Exception failure) {
                    LlmErrorClassifier.rethrowControlSignal(failure);
                    if (!LlmErrorClassifier.classify(failure).isRetryable()) {
                        break;
                    }
                }
            }
        }
        throw new AppException(ResponseCode.UN_ERROR.getCode(), "作者底稿筛选失败，未将未筛资料交给写手，请重试。");
    }

    static List<String> parseVisibleIds(String raw, List<BibleUnit> all) {
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        Map<String, Object> node = JsonParseFallback.parseComplete(raw, MiniArcPlannerService::readStringMap);
        if (node == null || !(node.get("visibleIds") instanceof List<?> list)) {
            return null;
        }
        Set<String> chosen = new LinkedHashSet<>();
        for (Object item : list) {
            if (item != null) {
                chosen.add(item.toString().trim().toUpperCase(Locale.ROOT));
            }
        }
        List<String> ordered = new ArrayList<>();
        for (BibleUnit u : all) {
            if (chosen.contains(u.id())) {
                ordered.add(u.id());
            }
        }
        // 显式空选合法。杜绝错编号导致整阶段误用空底稿，或丢失关键约束。
        return chosen.size() == ordered.size() && (!ordered.isEmpty() || list.isEmpty()) ? ordered : null;
    }

    private static Map<String, Object> readStringMap(String raw) {
        try {
            return JSON.readValue(raw, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== 排戏 ====================

    /** 排戏提示词：作者当前要求、风格世界主角、大纲原文与时间参照、实写进展、上幕结果、近期篇幅与章名、相关人物。 */
    public String buildPlanPrompt(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                                  List<ChapterSummaryEntity> history, int startChapter, int maxDeliverable) {
        return buildPlanPrompt(command, dynamicContext, history, startChapter, maxDeliverable, null);
    }

    public String buildPlanPrompt(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                                  List<ChapterSummaryEntity> history, int startChapter, int maxDeliverable,
                                  AuthorBible bible) {
        return buildPlanPrompt(command, dynamicContext, history, startChapter, maxDeliverable, bible,
                DynamicBible.currentFacts(history, startChapter, command.getStoryContextEntity()));
    }

    public String buildPlanPrompt(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                                  List<ChapterSummaryEntity> history, int startChapter, int maxDeliverable,
                                  AuthorBible bible, List<BibleFact> activeFacts) {
        return buildPlanPrompt(command, dynamicContext, history, startChapter, maxDeliverable, bible, activeFacts, null);
    }

    public String buildPlanPrompt(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                                  List<ChapterSummaryEntity> history, int startChapter, int maxDeliverable,
                                  AuthorBible bible, List<BibleFact> activeFacts,
                                  HistoryManuscriptLookupService lookup) {
        int budget = planInputBudget();
        String origTimeRef = MiniArcClock.timeline(history, startChapter);
        String promptPrefix = "mini-arc-plan-第" + startChapter + "章:";
        PrevArcBounds prevArc = (lookup != null && memoryEnabled()) ? immediatePrevArc(history, startChapter) : null;
        Map<ParaKey, String> excerptCandidates = prevArc == null ? Map.of() : collectPrevArcExcerptCandidates(lookup, prevArc);
        // 沿用原时间线下的准入结果。节省的空间只给节选，避免长经历重新入选后挤掉身份。
        List<BlockSpec> blocks = buildPlanBlocks(command, dynamicContext, history, startChapter, maxDeliverable,
                bible, activeFacts, origTimeRef);
        BlockSpec compact = excerptCandidates.isEmpty() ? null : planTimeBlock(command, dynamicContext,
                startChapter, maxDeliverable, MiniArcClock.planTimeline(history, startChapter, prevArc.startChapter()));
        PackResult packed = packBlockSpecs(budget, blocks, "小幕排戏输入", compact);
        int allowance = Math.min(PREV_ARC_EXCERPT_MAX_CHARS, Math.max(0, budget - packed.renderedLength() - 2));
        String excerpt = renderPrevArcExcerpt(excerptCandidates, startChapter - 1, allowance);
        return renderPackedBlocks(packed, budget, "小幕排戏输入", startChapter,
                dynamicContext.getUsedPromptMap(), promptPrefix,
                StringUtils.isBlank(excerpt) ? openingBlock(command, startChapter, packed, budget)
                        : new BlockSpec("上一幕正文节选", 5, excerpt, false),
                "排戏任务");
    }

    private List<BlockSpec> buildPlanBlocks(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                                            List<ChapterSummaryEntity> history, int startChapter, int maxDeliverable,
                                            AuthorBible bible, List<BibleFact> activeFacts, String timeRef) {
        StoryContextEntity story = command.getStoryContextEntity();
        List<BlockSpec> blocks = new ArrayList<>();

        String guidance = authorRequirements(command, history, startChapter)
                + CreativeNotes.block(dynamicContext.getCreativeNotes())
                + StoryAuthoringService.renderGuidance(story, startChapter, startChapter, true);
        blocks.add(new BlockSpec("作者当前要求", 1, guidance, true));

        String outlineWindow = outlineWindowText(story, history, startChapter);
        String outlineHint = currentOutlineSegmentText(story, history, startChapter);
        blocks.add(planTimeBlock(command, dynamicContext, startChapter, maxDeliverable, timeRef));

        StringBuilder outlineBlock = new StringBuilder();
        if (StringUtils.isNotBlank(outlineWindow)) {
            outlineBlock.append("【相关大纲原文】\n").append(outlineWindow).append("\n");
        } else if (StringUtils.isNotBlank(story.getChapterGoal())) {
            outlineBlock.append("【作者章节目标原文】\n").append(story.getChapterGoal().strip()).append("\n");
        }
        if (StringUtils.isNotBlank(outlineHint) && !outlineWindow.contains(outlineHint)) {
            outlineBlock.append("【相关大纲段原文】\n").append(outlineHint).append("\n");
        }
        blocks.add(new BlockSpec("相关大纲原文", 1, outlineBlock.toString().strip(), true));
        if (StringUtils.isNotBlank(story.getOutline()) && outlineBlock.isEmpty()) {
            // 整书故事概述只在缺少有效大纲时作为方向来源，不再每幕自动重复加入
            blocks.add(new BlockSpec("故事概述", 4, "【作者故事概述原文】\n" + story.getOutline().strip(), true));
        }

        StringBuilder base = new StringBuilder("类型：").append(StringUtils.defaultString(story.getTheme()))
                .append("。格调：").append(StringUtils.defaultString(story.getStyle()))
                .append("。语气：").append(StringUtils.defaultString(story.getTone())).append("。\n");
        if (StringUtils.isNotBlank(story.getPerspective())) {
            base.append("视角：").append(story.getPerspective().strip()).append("\n");
        }
        List<BibleUnit> visible = bible == null ? bibleUnits(story) : bible.visibleUnits();
        for (String kind : List.of("WORLD", "PROTAGONIST")) {
            String text = visible.stream().filter(u -> kind.equals(u.kind())).map(BibleUnit::text)
                    .collect(java.util.stream.Collectors.joining("\n"));
            if (!text.isBlank()) base.append("WORLD".equals(kind) ? "【世界观原文】\n" : "【主角原文】\n")
                    .append(text).append('\n');
        }
        String lastResult = previousArcResult(history, startChapter);
        blocks.add(new BlockSpec("风格世界与主角", 2, base.toString().strip(), true));
        String focus = guidance + "\n" + outlineBlock + "\n" + lastResult;
        addRelevantCast(blocks, visible, focus, true);

        String progressText = renderProgressProjection(history, lastResult,
                StringUtils.defaultString(outlineWindow) + "\n" + StringUtils.defaultString(outlineHint)
                        + "\n" + StringUtils.defaultString(story.getOutline()), 4200);
        blocks.add(new BlockSpec("已经写过的重要经历", 3, progressText, false));

        String recent = recentReviewBlock(history, startChapter, 3600);
        blocks.add(new BlockSpec("近期各幕篇幅与章名", 2, recent, false));

        if (!lastResult.isBlank()) {
            blocks.add(new BlockSpec("上一幕实际结果", 2, "【上一幕实际结果】\n" + lastResult, true));
        }

        addFactBlocks(blocks, List.of(), activeFacts, focus, 4);
        blocks.add(new BlockSpec("排戏任务", 1, planTaskInstruction(story), true));
        return blocks;
    }

    private BlockSpec planTimeBlock(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                                    int startChapter, int maxDeliverable, String timeRef) {
        StringBuilder timeBlock = new StringBuilder();
        timeBlock.append("当前故事进度：下一章从第 ").append(startChapter).append(" 章写起");
        if (dynamicContext.getMaxChapterCount() != null) {
            timeBlock.append("，全书章数上限 ").append(dynamicContext.getMaxChapterCount()).append(" 章");
        }
        timeBlock.append("（章号只是交付计数，到达某章号不代表大纲某段剧情已完成）。\n");
        timeBlock.append("本幕参考篇幅约 ").append(softArcWordCount(command, maxDeliverable)).append(" 字，按此取舍重点，重复过程可以跳过。");
        if (StringUtils.isNotBlank(timeRef)) {
            timeBlock.append("\n【已写时间线】").append(timeRef);
        }
        return new BlockSpec("时间与篇幅参照", 2, timeBlock.toString().strip(), true);
    }

    /** 仅接受历史末章号恰为 startChapter - 1、有合法 arcReview 边界且 result 非空的紧邻上幕。 */
    private static PrevArcBounds immediatePrevArc(List<ChapterSummaryEntity> history, int startChapter) {
        if (startChapter <= 1 || history == null || history.isEmpty()) {
            return null;
        }
        int expectedEnd = startChapter - 1;
        ChapterSummaryEntity end = null;
        for (ChapterSummaryEntity s : history) {
            if (s != null && Integer.valueOf(expectedEnd).equals(s.getChapterNo())) {
                end = s;
            }
        }
        if (end == null || end.getArcReview() == null) {
            return null;
        }
        Integer arcStart = end.getArcReview().getStartChapter();
        if (arcStart == null || arcStart < 1 || arcStart > expectedEnd) {
            return null;
        }
        String directResult = StringUtils.trimToEmpty(end.getArcReview().getResult());
        if (directResult.isEmpty()) {
            return null;
        }
        return new PrevArcBounds(arcStart, expectedEnd, directResult);
    }

    /** 复现第 23、24 项上幕限量取证：限定上幕区间检索，本地按分数稳定重排，取真实非空叙述段。 */
    private static Map<ParaKey, String> collectPrevArcExcerptCandidates(HistoryManuscriptLookupService lookup,
                                                                        PrevArcBounds prevArc) {
        String query = prevArc.result() + "\n" + PREV_ARC_TIME_QUERY;
        List<HistoryManuscriptLookupService.Passage> found = lookup.searchInChapterRange(
                query, PREV_ARC_SEARCH_MAX_WINDOWS, PREV_ARC_SEARCH_MAX_CHARS,
                prevArc.startChapter(), prevArc.endChapter());
        if (found.isEmpty()) {
            return Map.of();
        }
        List<HistoryManuscriptLookupService.Passage> ranked = new ArrayList<>(found);
        ranked.sort(Comparator.comparingDouble(HistoryManuscriptLookupService.Passage::score).reversed()
                .thenComparingInt(HistoryManuscriptLookupService.Passage::chapterNo)
                .thenComparingInt(HistoryManuscriptLookupService.Passage::startOffset));

        Map<ParaKey, String> items = new LinkedHashMap<>();
        Set<Integer> earlierPickedChapters = new HashSet<>();
        Map<Integer, List<MiniArcSplitter.ParagraphSpan>> paraCache = new HashMap<>();
        for (HistoryManuscriptLookupService.Passage w : ranked) {
            int ch = w.chapterNo();
            if (ch < prevArc.startChapter() || ch > prevArc.endChapter()) {
                continue;
            }
            if (ch < prevArc.endChapter() && earlierPickedChapters.contains(ch)) {
                continue;
            }
            List<MiniArcSplitter.ParagraphSpan> spans = paraCache.computeIfAbsent(ch, lookup::chapterParagraphs);
            if (spans.isEmpty()) {
                continue;
            }
            int from = Math.max(1, w.paragraphStart());
            int to = Math.min(spans.size(), w.paragraphEnd());
            for (int p = from; p <= to; p++) {
                String text = spans.get(p - 1).text().strip();
                if (text.isEmpty() || startsWithDialogue(text)) {
                    continue;
                }
                if (ch < prevArc.endChapter()) {
                    if (earlierPickedChapters.contains(ch)) {
                        break;
                    }
                    items.put(new ParaKey(ch, p), text);
                    earlierPickedChapters.add(ch);
                    break;
                } else {
                    items.putIfAbsent(new ParaKey(ch, p), text);
                }
            }
        }
        return items;
    }

    /** 按第 24 项容量分配顺序组装上幕节选：较早章在前、组内段号倒序尝试，末段先试全文，最终按章段升序展示。 */
    static String renderPrevArcExcerpt(Map<ParaKey, String> items, int lastChapterNo, int allowance) {
        if (items == null || items.isEmpty() || allowance <= PREV_ARC_EXCERPT_HEADING.length()) {
            return "";
        }
        List<ParaKey> order = new ArrayList<>(items.keySet());
        order.sort(Comparator.comparing((ParaKey k) -> k.chapterNo() == lastChapterNo)
                .thenComparing(Comparator.comparingInt(ParaKey::paragraphNo).reversed())
                .thenComparingInt(ParaKey::chapterNo));
        ParaKey lastKey = Collections.max(items.keySet());

        java.util.TreeMap<ParaKey, String> chosen = new java.util.TreeMap<>();
        for (ParaKey key : order) {
            String raw = items.get(key);
            String firstSentence = firstNarrativeSentence(raw);
            List<String> options = key.equals(lastKey) && !raw.equals(firstSentence)
                    ? List.of(raw, firstSentence) : List.of(firstSentence);
            for (String candidateText : options) {
                java.util.TreeMap<ParaKey, String> trial = new java.util.TreeMap<>(chosen);
                trial.put(key, candidateText);
                String rendered = formatExcerptBlock(trial);
                if (rendered.length() <= allowance) {
                    chosen = trial;
                    break;
                }
            }
        }
        return chosen.isEmpty() ? "" : formatExcerptBlock(chosen);
    }

    private static String formatExcerptBlock(java.util.TreeMap<ParaKey, String> entries) {
        StringBuilder sb = new StringBuilder(PREV_ARC_EXCERPT_HEADING);
        for (var entry : entries.entrySet()) {
            sb.append('\n').append(entry.getKey().chapterNo()).append('.')
                    .append(entry.getKey().paragraphNo()).append(' ').append(entry.getValue());
        }
        return sb.toString();
    }

    private static boolean startsWithDialogue(String text) {
        if (StringUtils.isEmpty(text)) return false;
        char first = text.charAt(0);
        return first == '“' || first == '「' || first == '"';
    }

    /** 取叙述首句，忽略成对中英文引号与直角引号内的句末标点。 */
    static String firstNarrativeSentence(String text) {
        if (StringUtils.isEmpty(text)) return "";
        int cnDepth = 0;
        int cornerDepth = 0;
        boolean straightOpen = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '“') {
                cnDepth++;
            } else if (c == '”' && cnDepth > 0) {
                cnDepth--;
            } else if (c == '「') {
                cornerDepth++;
            } else if (c == '」' && cornerDepth > 0) {
                cornerDepth--;
            } else if (c == '"') {
                straightOpen = !straightOpen;
            } else if ((c == '。' || c == '！' || c == '？')
                    && cnDepth == 0 && cornerDepth == 0 && !straightOpen) {
                return text.substring(0, i + 1);
            }
        }
        return text;
    }

    /** 上一幕交接结果：只取紧邻的已提交上幕；result 缺失时退回 progress.outcome、brief 或末章摘要，空字符串不回填。 */
    static String previousArcResult(List<ChapterSummaryEntity> history, int startChapter) {
        if (history == null || history.isEmpty()) return "";
        ChapterSummaryEntity end = history.stream()
                .filter(s -> s != null && s.getChapterNo() != null && s.getChapterNo() < startChapter)
                .max(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo)).orElse(null);
        if (end == null) return "";
        ArcReview review = end.getArcReview();
        if (review == null) return StringUtils.stripToEmpty(end.getSummary());
        if (review.getResult() != null) {
            return review.getResult().strip();
        }
        String fromProgress = review.progressOrEmpty().stream()
                .filter(p -> p != null && StringUtils.isNotBlank(p.getOutcome()))
                .map(p -> p.getOutcome().strip())
                .reduce((a, b) -> a + "；" + b).orElse("");
        if (StringUtils.isNotBlank(fromProgress)) return fromProgress;
        if (StringUtils.isNotBlank(review.getBrief())) return review.getBrief().strip();
        if (StringUtils.isNotBlank(end.getSummary())) return end.getSummary().strip();
        return "";
    }

    private static String authorRequirements(ArmoryCommandEntity command, List<ChapterSummaryEntity> history,
                                             int startChapter) {
        StringBuilder sb = new StringBuilder();
        String audience = command.getStoryContextEntity().getTargetAudience();
        if (StringUtils.isNotBlank(audience)) sb.append("目标读者：").append(audience.strip()).append('\n');
        var features = command.getStoryVO() == null ? null : command.getStoryVO().getFeatures();
        if (features == null || !Boolean.TRUE.equals(features.getHasCheatMechanism())) return sb.toString();
        String name = StringUtils.defaultIfBlank(
                StoryCommandAssembler.mechanismIdentifier(features.getCheatMechanismName()), "未命名金手指");
        sb.append("核心机制「").append(name).append("」：");
        Integer interval = StoryCommandAssembler.explicitCheatUsageInterval(features.getCheatUsageInterval());
        if (interval == null) {
            sb.append("按剧情需要自然体现");
        } else if (interval == 1) {
            sb.append("每章至少有一次有意义的使用");
        } else {
            int last = history == null ? 0 : history.stream()
                    .filter(s -> s != null && s.getChapterNo() != null && s.getChapterNo() < startChapter
                            && Boolean.TRUE.equals(s.getCheatMechanismUsed()))
                    .mapToInt(ChapterSummaryEntity::getChapterNo).max().orElse(0);
            sb.append("连续 ").append(interval).append(" 章内至少有一次有意义的使用。")
                    .append(last == 0 ? "尚无确认使用记录" : "上次确认在第 " + last + " 章")
                    .append(last + interval <= startChapter ? "，本幕开篇即须体现"
                            : "，最迟第 " + (last + interval) + " 章再次体现");
        }
        return sb.append("。普通提及不计，避免反复介绍原理。\n").toString();
    }

    private static String planTaskInstruction(StoryContextEntity story) {
        return """
                翻看大纲和已经写过的故事，想想接下来一段经历里，哪些变化值得读者亲历，哪些过程可以顺带交代。选出眼下最值得写的一幕，告诉写手大致从何时写起和你想写出什么，具体写法留给他。
                要求：
                - 不排逐章戏，不预写场景清单、胜负或章节数；一幕是一段连贯经历。
                - 大纲只用于把握方向，给写手的构想不得夹带未揭晓的身份、暗号、远期结局。严格遵守已给人物的称谓和行为禁忌，不能用破例制造戏剧转折。
                - 优先承接已经写过的重要结果与当前相关的大纲方向，不重复已经亲历过的关键第一次。
                - 结合时间线、大纲跨度和已用篇幅安排进展。已充分表现的过程可以跨过，章号和大纲年份只作参照。
                - 确实拿不准、需要核实的关键往事，可在 queries 写少量短查询（具体人物+具体条件或原话主题）；不需要核实就留空。
                只输出 JSON：
                {"when":"大致从何时写起与大致时间跨度意图","conception":"给写手的眼前构想（一段完整叙述）","queries":[],"outlineRef":"关联的大纲原文短句或段引用"}
                """;
    }

    /** 执行排戏调用（CHAPTER_PLAN 路由），失败重试一次，不做 deterministicArc 兜底。 */
    public ArcIdea planArc(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                           String prompt, int startChapter, String outlineRefHint) {
        return planArc(command, dynamicContext, prompt, startChapter, outlineRefHint, null);
    }

    public ArcIdea planArc(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                           String prompt, int startChapter, String outlineRefHint, AuthorBible bible) {
        StoryContextEntity story = command.getStoryContextEntity();
        StoryVO storyVO = command.getStoryVO() != null ? command.getStoryVO()
                : (storyProperties != null ? storyProperties.toStoryVO() : null);
        if (storyVO == null || llmInvokeService == null) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(), "小幕排戏缺少模型配置");
        }
        PromptContext ctx = PromptContext.builder()
                .theme(story.getTheme()).style(story.getStyle())
                .chapterNo(startChapter).totalChapters(story.getChapterCount())
                .miniArcMode(true).skipDynamicReferences(true).build();
        String label = "mini-arc-plan-第" + startChapter + "章";
        String lastRaw = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                String raw = llmInvokeService.invokeWithScene(storyVO, PromptScene.CHAPTER_PLAN, ctx,
                        prompt,
                        dynamicContext.getUsedPromptMap(), ModelScene.CHAPTER_PLAN, label, null);
                lastRaw = raw;
                ArcIdeaOutput out = JsonParseFallback.parseComplete(raw, MiniArcPlannerService::readIdea);
                if (out != null && StringUtils.isNotBlank(out.getConception())) {
                    if (disclosesHidden(bible, out.getConception()) || disclosesHidden(bible, out.getWhen())) {
                        lastRaw = null;
                        log.warn("第 {} 章构想包含尚未放行的作者资料，第 {}/2 次拒收", startChapter, attempt);
                        prompt += "\n上次构想夹带了未放行的设定。仅写当下可观察的行动，去掉未揭晓的身份、暗号与结局。";
                        continue;
                    }
                    List<String> queries = new ArrayList<>();
                    if (out.getQueries() != null) {
                        for (String q : out.getQueries()) {
                            if (StringUtils.isNotBlank(q) && queries.size() < 20) {
                                String clean = q.strip();
                                if (!queries.contains(clean)) {
                                    queries.add(clean);
                                }
                            }
                        }
                    }
                    String ref = StringUtils.isNotBlank(out.getOutlineRef())
                            ? StringUtils.left(out.getOutlineRef().strip(), 200) : outlineRefHint;
                    ArcIdea idea = new ArcIdea(StringUtils.trimToEmpty(out.getWhen()),
                            out.getConception().strip(), List.copyOf(queries), ref);
                    String violation = bible == null ? ""
                            : ArcConstraintGuard.check(llmInvokeService, command, dynamicContext, bible, idea, startChapter);
                    if (StringUtils.isNotBlank(violation)) {
                        lastRaw = "构想未通过人物约束核验：" + violation;
                        prompt += "\n上次" + lastRaw + "\n请按已给人物约束重新排戏，保留冲突但改用符合约束的选择。";
                        continue;
                    }
                    return idea;
                }
                log.warn("小幕排戏第 {}/2 次输出缺少构想，chapterNo={}", attempt, startChapter);
            } catch (Exception failure) {
                LlmErrorClassifier.rethrowControlSignal(failure);
                log.warn("小幕排戏第 {}/2 次调用异常，chapterNo={}: {}", attempt, startChapter, failure.getMessage());
                if (!LlmErrorClassifier.classify(failure).isRetryable()) {
                    break;
                }
            }
        }
        throw new AppException(ResponseCode.UN_ERROR.getCode(),
                "第 " + startChapter + " 章起小幕排戏失败（已尝试 2 次），本批终止；已提交章节均保留，可续写重试。"
                        + (StringUtils.isBlank(lastRaw) ? "" : " 原始输出：" + StringUtils.left(lastRaw, 200)));
    }

    public String checkProse(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext context,
                             AuthorBible bible, String text, int start) {
        if (disclosesHidden(bible, text, true)) return "正文含未放行的身份、暗号或秘密。";
        return ArcConstraintGuard.checkProse(llmInvokeService, command, context, bible, text, start);
    }

    private static ArcIdeaOutput readIdea(String raw) {
        try {
            return JSON.readValue(raw, ArcIdeaOutput.class);
        } catch (Exception invalid) {
            return null;
        }
    }

    // ==================== 构想后检索取证与选材 ====================

    public boolean memoryEnabled() {
        return storyMemoryService == null || !storyMemoryService.isDisabled();
    }

    /**
     * 构想之后查旧事：从已知事实/进展出处直取 + 历史变更与 END 最新结果 + 原稿语义窗口，
     * 组合成带编号候选；有候选或相关现状时调用一次选材模型，只返回选中的编号，不改写构想。
     * 没有 B 和 C 可选时直接空返回；空选不补满；故事记忆检索关闭时不读原稿。
     */
    public MaterialSelection selectMaterials(ArmoryCommandEntity command,
                                             DefaultArmoryFactory.DynamicContext dynamicContext,
                                             List<ChapterSummaryEntity> history,
                                             HistoryManuscriptLookupService lookup,
                                             ArcIdea idea, int startChapter,
                                             List<BibleFact> activeFacts, AuthorBible bible) {
        return selectMaterials(command, dynamicContext, history, lookup, idea, startChapter, activeFacts, bible, null);
    }

    public MaterialSelection selectMaterials(ArmoryCommandEntity command,
                                             DefaultArmoryFactory.DynamicContext dynamicContext,
                                             List<ChapterSummaryEntity> history,
                                             HistoryManuscriptLookupService lookup,
                                             ArcIdea idea, int startChapter,
                                             List<BibleFact> activeFacts, AuthorBible bible,
                                             String prevTail) {
        String contextText = StringUtils.defaultString(idea.conception()) + "\n" + String.join("\n", idea.queries());
        List<Candidate> candidates = new ArrayList<>();
        List<String> tail = StringUtils.isNotBlank(prevTail) ? tailParagraphs(prevTail) : List.of();
        if (memoryEnabled() && lookup != null && dynamicContext.getStoryDir() != null) {
            candidates = collectCandidates(history, lookup, idea, contextText, startChapter, activeFacts);
            if (!tail.isEmpty()) {
                // 尾文已在选材提示中。整段覆盖直接移除；部分覆盖在渲染阶段仅对大段重复折叠，短问答保留完整。
                candidates.removeIf(c -> c.passage() != null && c.passage().endChapterNo() == startChapter - 1
                        && withoutTailOverlap(c.text(), tail).isEmpty());
            }
        }
        List<BibleFact> factPool = selectRelevantFacts(activeFacts, contextText, 6000);
        // 未放行的句子不能仅因构想中提及同一角色就进入候选。只有已写明的内容可供选材复核。
        if (bible != null && history != null && !history.isEmpty()) {
            String disclosed = previousArcResult(history, startChapter) + "\n" + StringUtils.defaultString(prevTail);
            for (BibleUnit unit : bible.allUnits()) {
                if (bible.visibleIds().contains(unit.id())) continue;
                if (!alreadyDisclosedText(namedText(unit), disclosed)) continue;
                double score = lexicalOverlap(unit.text(), contextText);
                if (score <= 0) continue;
                candidates.add(new Candidate("", "AUTHOR", null,
                        "已写内容涉及的作者资料（仅在已写证实且本幕相关时选入）",
                        namedText(unit), score, null));
            }
        }
        if (candidates.isEmpty() && factPool.isEmpty()) {
            return new MaterialSelection(List.of(), List.of(), false);
        }
        StoryVO storyVO = command.getStoryVO() != null ? command.getStoryVO()
                : (storyProperties != null ? storyProperties.toStoryVO() : null);
        String timeLabel = MiniArcClock.timeline(history, startChapter);
        String prefix = buildSelectionPrompt(idea, previousArcResult(history, startChapter), timeLabel, prevTail);
        int remaining = selectionInputBudget() - prefix.length();
        if (remaining <= 0) {
            return new MaterialSelection(List.of(), List.of(), false);
        }
        // B 与 C 交替取完整条目；C 按「上幕标记原话 > 排戏显式查询保底命中 > 其余候选」分层，同类按相关性排序。
        List<BibleFact> admittedFacts = new ArrayList<>();
        List<Candidate> admittedCandidates = new ArrayList<>();
        Map<String, String> displayLines = new LinkedHashMap<>();
        Map<String, CandidateVisibility> visibilities = new LinkedHashMap<>();
        int factIndex = 0;
        int candidateIndex = 0;
        int used = 0;
        boolean factTurn = true;
        candidates.sort(Comparator.comparingInt((Candidate c) -> candidatePriorityTier(c.kind()))
                .thenComparing(Comparator.comparingDouble(Candidate::score).reversed()));
        while (factIndex < factPool.size() || candidateIndex < candidates.size()) {
            if (factTurn) {
                while (factIndex < factPool.size()) {
                    BibleFact f = factPool.get(factIndex++);
                    String line = factLine("B" + (admittedFacts.size() + 1), f);
                    if (used + line.length() > remaining) continue;
                    admittedFacts.add(f.copy());
                    used += line.length();
                    break;
                }
            } else {
                while (candidateIndex < candidates.size()) {
                    Candidate c = candidates.get(candidateIndex++);
                    if (isDuplicateCandidate(c, admittedCandidates)) continue;
                    Candidate numbered = new Candidate("C" + (admittedCandidates.size() + 1),
                            c.kind(), c.chapterNo(), c.sourceLabel(), c.text(), c.score(), c.passage());
                    CandidateDisplay display = selectionCandidateDisplay(numbered, startChapter, tail);
                    String line = display.renderedLine();
                    if (used + line.length() > remaining) continue;
                    admittedCandidates.add(numbered);
                    displayLines.put(numbered.id(), line);
                    visibilities.put(numbered.id(), new CandidateVisibility(display.visiblePrefix(), display.foldedSuffix()));
                    used += line.length();
                    break;
                }
            }
            factTurn = !factTurn;
        }
        if (admittedCandidates.isEmpty() && admittedFacts.isEmpty()) {
            return new MaterialSelection(List.of(), List.of(), false);
        }
        Map<String, BibleFact> factByRef = new LinkedHashMap<>();
        for (int i = 0; i < admittedFacts.size(); i++) {
            factByRef.put("B" + (i + 1), admittedFacts.get(i));
        }
        if (llmInvokeService == null || storyVO == null) {
            // 无模型路径只能从已准入材料中按相关度选择，不能直接放行未公开作者原文
            List<Candidate> direct = admittedCandidates.stream()
                    .filter(c -> !"AUTHOR".equals(c.kind())
                            && lexicalOverlap(c.text(), contextText) > 0)
                    .toList();
            return new MaterialSelection(direct,
                    selectRelevantFacts(admittedFacts, contextText, 1200), false);
        }
        StringBuilder materials = new StringBuilder();
        for (var entry : factByRef.entrySet()) {
            materials.append(factLine(entry.getKey(), entry.getValue()));
        }
        for (Candidate c : admittedCandidates) materials.append(displayLines.getOrDefault(c.id(), candidateLine(c)));
        String prompt = prefix + materials;
        PromptContext ctx = PromptContext.builder()
                .theme(command.getStoryContextEntity().getTheme())
                .style(command.getStoryContextEntity().getStyle())
                .chapterNo(startChapter).miniArcMode(true).skipDynamicReferences(true).build();
        String label = "mini-arc-select-第" + startChapter + "章";
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                String raw = llmInvokeService.invokeWithScene(storyVO, PromptScene.CHAPTER_PLAN, ctx,
                        prompt, dynamicContext.getUsedPromptMap(), ModelScene.CHAPTER_PLAN, label, null);
                SelectionOutput out = JsonParseFallback.parseComplete(raw, MiniArcPlannerService::readSelection);
                if (out != null && out.getIds() != null) {
                    List<Candidate> chosenPassages = resolveChosenCandidates(out.getIds(), admittedCandidates);
                    List<BibleFact> chosenFacts = resolveChosenFacts(out.getIds(), factByRef);
                    Map<String, CandidateVisibility> chosenVis = new LinkedHashMap<>();
                    for (Candidate chosen : chosenPassages) {
                        CandidateVisibility v = visibilities.get(chosen.id());
                        if (v != null) chosenVis.put(chosen.id(), v);
                    }
                    return new MaterialSelection(chosenPassages, chosenFacts, true,
                            out.getCorrections(), out.getMalformedCorrections(), chosenVis);
                }
                log.warn("小幕选材第 {}/2 次输出无法解析，chapterNo={}", attempt, startChapter);
            } catch (Exception failure) {
                LlmErrorClassifier.rethrowControlSignal(failure);
                if (!LlmErrorClassifier.classify(failure).isRetryable()) {
                    throw failure instanceof RuntimeException re ? re : new AppException(ResponseCode.UN_ERROR.getCode(),
                            "小幕选材调用失败：" + failure.getMessage(), failure);
                }
            }
        }
        log.warn("小幕选材两次解析失败，回退程序按相关度直选已准入候选，chapterNo={}", startChapter);
        return programSelection(admittedCandidates, admittedFacts, idea);
    }

    private static String factLine(String ref, BibleFact f) {
        return "[" + ref + "] " + f.getKey() + "（" + StringUtils.defaultIfBlank(f.getCategory(), "OTHER")
                + "）：" + f.getValue() + (f.getChapterNo() == null ? "" : "（第" + f.getChapterNo() + "章）") + "\n";
    }

    static SelectionOutput readSelection(String raw) {
        try {
            var tree = JSON.readTree(raw);
            if (!(tree instanceof com.fasterxml.jackson.databind.node.ObjectNode root)) {
                return null;
            }
            var corrNode = root.remove("corrections");
            SelectionOutput out = JSON.treeToValue(root, SelectionOutput.class);
            if (out == null) {
                return null;
            }
            List<CorrectionItem> parsed = new ArrayList<>();
            List<RejectedCorrection> malformed = new ArrayList<>();
            if (corrNode != null && !corrNode.isNull()) {
                if (!corrNode.isArray()) {
                    malformed.add(new RejectedCorrection(null, null, null, null, null, "corrections 不是数组"));
                } else {
                    for (var item : corrNode) {
                        if (item == null || !item.isObject()) {
                            malformed.add(new RejectedCorrection(null, null, null, null, null, "correction 条目不是对象"));
                            continue;
                        }
                        var fieldNode = item.get("field");
                        var origNode = item.get("original");
                        var replNode = item.get("replacement");
                        var srcNode = item.get("sourceId");
                        var quoteNode = item.get("quote");
                        if (fieldNode == null || !fieldNode.isTextual()
                                || origNode == null || !origNode.isTextual()
                                || replNode == null || !replNode.isTextual()
                                || srcNode == null || !srcNode.isTextual()
                                || quoteNode == null || !quoteNode.isTextual()) {
                            malformed.add(new RejectedCorrection(
                                    fieldNode != null && fieldNode.isTextual() ? fieldNode.asText() : null,
                                    origNode != null && origNode.isTextual() ? origNode.asText() : null,
                                    replNode != null && replNode.isTextual() ? replNode.asText() : null,
                                    srcNode != null && srcNode.isTextual() ? srcNode.asText() : null,
                                    quoteNode != null && quoteNode.isTextual() ? quoteNode.asText() : null,
                                    "correction 字段缺失或类型非法"));
                            continue;
                        }
                        parsed.add(new CorrectionItem(fieldNode.asText(), origNode.asText(),
                                replNode.asText(), srcNode.asText(), quoteNode.asText()));
                    }
                }
            }
            out.setCorrections(parsed);
            out.setMalformedCorrections(malformed);
            return out;
        } catch (Exception invalid) {
            return null;
        }
    }

    private MaterialSelection programSelection(List<Candidate> candidates, List<BibleFact> factPool, ArcIdea idea) {
        List<Candidate> direct = candidates.stream()
                .filter(c -> !"AUTHOR".equals(c.kind()))
                .filter(c -> c.passage() != null && lexicalOverlap(c.text(), idea.conception()) > 0)
                .toList();
        return new MaterialSelection(direct, selectRelevantFacts(factPool, idea.conception(), 1200), false);
    }

    private static int candidatePriorityTier(String kind) {
        if ("NEAR".equals(kind)) return 0;
        if ("QUERY_HIT".equals(kind)) return 1;
        return 2;
    }

    private static CandidateDisplay selectionCandidateDisplay(Candidate c, int startChapter, List<String> tail) {
        if (tail != null && !tail.isEmpty() && c.passage() != null && c.passage().endChapterNo() == startChapter - 1) {
            String prefixOnly = withoutTailOverlap(c.text(), tail);
            int overlapChars = c.text().length() - prefixOnly.length();
            if (!prefixOnly.isEmpty() && overlapChars > SELECTION_TAIL_FOLD_THRESHOLD) {
                String rendered = "[" + c.id() + "]（" + c.sourceLabel() + "）\n"
                        + prefixOnly + "\n（后续 " + overlapChars + " 字已见下方上章结尾）\n\n";
                return new CandidateDisplay(rendered, prefixOnly, c.text().substring(prefixOnly.length()));
            }
        }
        return new CandidateDisplay(candidateLine(c), c.text(), "");
    }

    private static String candidateLine(Candidate c) {
        return "[" + c.id() + "]（" + c.sourceLabel() + "）\n" + c.text() + "\n\n";
    }

    private static String buildSelectionPrompt(ArcIdea idea, String lastResult, String timeLabel, String prevTail) {
        StringBuilder sb = new StringBuilder();
        sb.append("只挑本幕需要的现状与原文。优先核对出场人物身份和关系，构想与既有事实冲突时选出反证。过往年龄、已兑现的旧约和重复材料不用选，可以空选。\n")
                .append("仅在已写故事证实后选入相关作者资料，远期剧透和未揭晓谜底不要选。\n")
                .append("仅在已写原文直接否定构想或时间意图中的既有事实时才用 corrections 局部纠偏。新行动、计划、未提及不算冲突。只引同时选入 ids 的正文 C，逐字摘录。存疑留空。\n")
                .append("只输出 JSON：{\"ids\":[\"C1\",\"C2\",\"B1\",\"B2\"],\"corrections\":[{\"field\":\"conception\",\"original\":\"原构想中的冲突短片段\",\"replacement\":\"去掉冲突后的替代表述\",\"sourceId\":\"C1\",\"quote\":\"对应原文里的逐字依据\"}]}\n\n")
                .append("【初步构想】\n").append(idea.conception()).append("\n");
        if (StringUtils.isNotBlank(idea.when())) {
            sb.append("【构想时间意图】").append(idea.when()).append("\n");
        }
        if (StringUtils.isNotBlank(lastResult)) {
            sb.append("【上一幕实际结果】").append(lastResult).append("\n");
        }
        if (StringUtils.isNotBlank(timeLabel)) {
            sb.append("【已写时间线】").append(timeLabel).append("\n");
        }
        if (StringUtils.isNotBlank(prevTail)) {
            sb.append("【上一章实际结尾（只用于承接，不要复述）】\n").append(prevTail.strip()).append("\n");
        }
        return sb.toString();
    }

    private static List<Candidate> resolveChosenCandidates(List<String> ids, List<Candidate> pool) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        Map<String, Candidate> byId = new HashMap<>();
        for (Candidate c : pool) {
            byId.put(c.id(), c);
        }
        Set<String> seen = new LinkedHashSet<>();
        List<Candidate> result = new ArrayList<>();
        for (String id : ids) {
            if (id == null || !seen.add(id.trim().toUpperCase(Locale.ROOT))) {
                continue;
            }
            Candidate c = byId.get(id.trim().toUpperCase(Locale.ROOT));
            if (c != null) {
                result.add(c);
            }
        }
        return result;
    }

    private static List<BibleFact> resolveChosenFacts(List<String> refs, Map<String, BibleFact> factByRef) {
        if (refs == null || refs.isEmpty()) {
            return List.of();
        }
        Set<String> seen = new LinkedHashSet<>();
        List<BibleFact> result = new ArrayList<>();
        for (String ref : refs) {
            if (ref == null) {
                continue;
            }
            String normalized = ref.trim().toUpperCase(Locale.ROOT);
            if (!seen.add(normalized)) {
                continue;
            }
            BibleFact fact = factByRef.get(normalized);
            if (fact != null) {
                result.add(fact.copy());
            }
        }
        return result;
    }

    private List<Candidate> collectCandidates(List<ChapterSummaryEntity> history,
                                              HistoryManuscriptLookupService lookup,
                                              ArcIdea idea, String contextText, int startChapter,
                                              List<BibleFact> activeFacts) {
        List<Candidate> raw = new ArrayList<>();
        Map<String, HistoryManuscriptLookupService.Passage> passageDedup = new LinkedHashMap<>();
        Map<String, BibleFact> activeByIdentity = new LinkedHashMap<>();
        if (activeFacts != null) {
            for (BibleFact f : activeFacts) {
                if (f != null) activeByIdentity.put(DynamicBible.identityKey(f), f);
            }
        }

        // 上幕问答单独合并，优先进入选材，避免检索扩窗截掉答复。入选时统一去重。
        List<HistoryManuscriptLookupService.Passage> recent = new ArrayList<>();
        if (history != null) {
            ChapterSummaryEntity prev = null;
            for (ChapterSummaryEntity s : history) {
                if (s != null && Integer.valueOf(startChapter - 1).equals(s.getChapterNo())
                        && s.getArcReview() != null) {
                    prev = s;
                }
            }
            if (prev != null) {
                for (var near : prev.getArcReview().nearSourcesOrEmpty()) {
                    if (near == null || near.getChapterNo() == null || near.getParagraphStart() == null
                            || near.getParagraphEnd() == null) continue;
                    var pass = lookup.passagesForRange(near.getChapterNo(), near.getEndChapterNo(),
                            near.getParagraphStart(), near.getParagraphEnd());
                    if (pass != null) {
                        recent.add(pass);
                    }
                }
            }
        }

        // 1. 已知实写进展出处直取（不按上幕进展补写近期原文，避免多处重复）
        if (history != null) {
            for (int i = history.size() - 1; i >= 0; i--) {
                ArcReview review = history.get(i).getArcReview();
                if (review == null) continue;
                for (ArcProgress p : review.progressOrEmpty()) {
                    if (p.getChapterNo() == null || StringUtils.isBlank(p.getEvidence())) continue;
                    double relevance = lexicalOverlap(p.getOutcome() + " " + p.getOutlineRef(), contextText);
                    if (relevance <= 0) continue;
                    var pass = lookup.sourceWindow(p.getChapterNo(), p.getEndChapterNo(),
                            p.getParagraphStart(), p.getParagraphEnd(), p.getEvidence());
                    if (pass != null) {
                        passageDedup.putIfAbsent(pass.sourceKey(), pass);
                    }
                }
            }

            // 2. 历史变更（含 SET 与 END）分组找同一事项最新结果与出处
            Map<String, List<ChapterSummaryEntity.ArcFactChange>> byFact = new LinkedHashMap<>();
            for (ChapterSummaryEntity s : history) {
                if (s == null || s.getFactChanges() == null) continue;
                for (ArcFactChange ch : s.getFactChanges()) {
                    if (ch == null || StringUtils.isBlank(ch.getKey())) continue;
                    String groupKey = StringUtils.isNotBlank(ch.getFactId())
                            ? "F:" + ch.getFactId() : "K:" + DynamicBible.factKey(ch.getKey(), ch.getCategory());
                    byFact.computeIfAbsent(groupKey, k -> new ArrayList<>()).add(ch);
                }
            }
            for (var entry : byFact.entrySet()) {
                var changes = entry.getValue();
                ArcFactChange first = changes.get(0);
                ArcFactChange last = changes.get(changes.size() - 1);
                BibleFact current = activeByIdentity.get(entry.getKey());
                boolean ended = "END".equalsIgnoreCase(last.getOperation());
                boolean stillActive = !ended && current != null && StringUtils.isNotBlank(current.getValue());
                String value = stillActive ? current.getValue() : StringUtils.defaultIfBlank(last.getValue(), first.getValue());
                double rel = lexicalOverlap(first.getKey() + " " + StringUtils.defaultString(value), contextText);
                if (rel <= 0) continue;
                // 活动事项已有 B 项。无论是否结束，首末出处都可以仅凭位置回取。
                if (!stillActive) {
                    String result = ended ? "已结束" : "当时记为「" + last.getValue() + "」";
                    raw.add(new Candidate("", "FACT_HISTORY", last.getChapterNo(),
                            "事项演变及最新结果（注意区分已结清与仍有效）",
                            "历史事项「" + first.getKey() + "」最新记录：" + result + "。", 4.0 + rel * 3, null));
                }
                for (ArcFactChange change : first == last ? List.of(first) : List.of(first, last)) {
                    if (change.getChapterNo() == null) continue;
                    var pass = lookup.sourceWindow(change.getChapterNo(), change.getEndChapterNo(),
                            change.getParagraphStart(), change.getParagraphEnd(), change.getEvidence());
                    if (pass != null) passageDedup.putIfAbsent(pass.sourceKey(), pass);
                }
            }
        }

        // 3. 排戏显式 queries 专查保底：按单条 query 自身匹配分录取不同章 Top-2，不与泛构想长段落混排竞争
        Set<Integer> preferredChapters = new LinkedHashSet<>();
        for (Candidate c : raw) {
            if (c.chapterNo() != null) preferredChapters.add(c.chapterNo());
        }
        List<HistoryManuscriptLookupService.Passage> queryPassages = new ArrayList<>();
        for (String q : idea.queries()) {
            if (StringUtils.isBlank(q)) continue;
            var found = lookup.search(q, 8, 4000, preferredChapters.isEmpty() ? null : preferredChapters);
            List<HistoryManuscriptLookupService.Passage> sorted = new ArrayList<>(found);
            sorted.sort(Comparator.comparingDouble(HistoryManuscriptLookupService.Passage::score).reversed()
                    .thenComparingInt(HistoryManuscriptLookupService.Passage::chapterNo));
            Set<Integer> seenChaptersForQuery = new LinkedHashSet<>();
            int picked = 0;
            for (var pass : sorted) {
                if (seenChaptersForQuery.add(pass.chapterNo()) && picked < 2) {
                    queryPassages.add(pass);
                    picked++;
                }
            }
            for (var pass : found) {
                if (lexicalOverlap(pass.text(), contextText) < 1) continue;
                passageDedup.putIfAbsent(pass.sourceKey(), pass);
            }
        }

        // 4. 按构想子句做原稿窗口检索（同一章不同段均可入选）
        List<String> conceptionQueries = new ArrayList<>();
        for (String clause : idea.conception().split("[，,；;。\\n]")) {
            if (clause.strip().length() >= 6 && conceptionQueries.size() < 12) {
                conceptionQueries.add(clause.strip());
            }
        }
        if (conceptionQueries.isEmpty() && idea.queries().isEmpty()) {
            conceptionQueries.add(idea.conception());
        }
        for (String q : conceptionQueries) {
            var found = lookup.search(q, 24, 9000, preferredChapters.isEmpty() ? null : preferredChapters);
            for (var pass : found) {
                // 仅筛查询命中，避免合并改变来源范围后误删直取的上幕原话。
                if (lexicalOverlap(pass.text(), contextText) < 1) continue;
                passageDedup.putIfAbsent(pass.sourceKey(), pass);
            }
        }
        for (var pass : lookup.deduplicatePassages(recent)) {
            raw.add(originalCandidate("NEAR", pass, contextText));
        }
        for (var pass : lookup.deduplicatePassages(queryPassages)) {
            raw.add(queryHitCandidate(pass));
        }
        for (var pass : lookup.deduplicatePassages(new ArrayList<>(passageDedup.values()))) {
            raw.add(originalCandidate("ORIGINAL", pass, contextText));
        }
        return raw;
    }

    private static Candidate queryHitCandidate(HistoryManuscriptLookupService.Passage pass) {
        String range = pass.chapterNo() == pass.endChapterNo() ? String.valueOf(pass.chapterNo())
                : pass.chapterNo() + "至" + pass.endChapterNo();
        return new Candidate("", "QUERY_HIT", pass.chapterNo(), "此前正文原文 · 第" + range + "章",
                pass.text(), pass.score(), pass);
    }

    private static Candidate originalCandidate(String kind, HistoryManuscriptLookupService.Passage pass, String contextText) {
        String range = pass.chapterNo() == pass.endChapterNo() ? String.valueOf(pass.chapterNo())
                : pass.chapterNo() + "至" + pass.endChapterNo();
        return new Candidate("", kind, pass.chapterNo(), "此前正文原文 · 第" + range + "章",
                pass.text(), pass.score() + lexicalOverlap(pass.text(), contextText), pass);
    }

    private static boolean isDuplicateCandidate(Candidate c, List<Candidate> admitted) {
        if (c.passage() == null) {
            String norm = c.text().strip().replaceAll("\\s+", "");
            return admitted.stream().anyMatch(a -> a.text().strip().replaceAll("\\s+", "").equals(norm));
        }
        return admitted.stream().anyMatch(a -> a.passage() != null
                && (a.passage().overlaps(c.passage())));
    }

    // ==================== 正文材料装配 ====================

    /** 篇幅仅作软参考：按单幕自然章数上限（最多 3 章）与单章目标估算，受正文输出上限约束。 */
    public long softArcWordCount(ArmoryCommandEntity command, int maxDeliverable) {
        StoryVO storyVO = command.getStoryVO() != null ? command.getStoryVO()
                : (storyProperties != null ? storyProperties.toStoryVO() : null);
        Long perChapter = storyVO != null && storyVO.getDefaults() != null ? storyVO.getDefaults().getTotalCount() : null;
        int arcChapters = Math.min(Math.max(1, maxDeliverable), MAX_CHAPTERS_PER_ARC);
        long target = (perChapter != null && perChapter > 0 ? perChapter : 2000L) * arcChapters;
        Long writerLimit = writerMaxTokens(storyVO);
        return writerLimit != null && writerLimit > 0 ? Math.min(target, writerLimit) : target;
    }

    private Long writerMaxTokens(StoryVO storyVO) {
        StoryVO.Module module = storyVO == null ? null : storyVO.getModule();
        if (module == null) return null;
        var model = module.getChatModel();
        if (Boolean.FALSE.equals(module.getUnifiedModelEnabled()) && module.getSceneModels() != null) {
            var writer = module.getSceneModels().get(ModelScene.CHAPTER_CONTENT.getConfigKey());
            if (writer != null && writer.getMaxTokens() != null) model = writer;
        }
        if (model == null) return null;
        if (llmRuntimeConfig != null) model = llmRuntimeConfig.applyModel(ModelScene.CHAPTER_CONTENT, model);
        return model.getMaxTokens();
    }

    /** 组装整幕写手提示词：作者要求与可见底稿、相关人物、原始构想与时间、入选事实与原文、实际时间与上幕尾文。 */
    public String buildWriterPrompt(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                                    List<ChapterSummaryEntity> history, int startChapter, int maxDeliverable,
                                    AuthorBible bible, MaterialSelection selection, ArcIdea idea, String prevTail) {
        return buildWriterPrompt(command, dynamicContext, history, startChapter, maxDeliverable, bible, selection,
                idea, prevTail, DynamicBible.currentFacts(history, startChapter, command.getStoryContextEntity()));
    }

    public String buildWriterPrompt(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                                    List<ChapterSummaryEntity> history, int startChapter, int maxDeliverable,
                                    AuthorBible bible, MaterialSelection selection, ArcIdea idea, String prevTail,
                                    List<BibleFact> activeFacts) {
        int budget = writerInputBudget();
        WriterAssembly assembly = assembleWriterBlocks(command, dynamicContext, history, startChapter, maxDeliverable,
                bible, selection, idea, prevTail, activeFacts, Set.of());
        PackResult packed = packBlockSpecs(budget, assembly.blocks(), "小幕正文材料");
        return renderWriterPrompt(command, dynamicContext, startChapter, packed, budget);
    }

    private static BlockSpec openingBlock(ArmoryCommandEntity command, int startChapter, PackResult packed, int budget) {
        if (startChapter != 1 || StringUtils.isBlank(command.getOpeningNotes())) return null;
        String content = "【开篇设定】\n" + command.getOpeningNotes().strip();
        if (content.length() + 2 > budget - packed.renderedLength()) {
            log.info("首幕原有材料准入后预算不足，跳过开篇设定，设定字符={}", content.length());
            return null;
        }
        return new BlockSpec("开篇设定", 5, content, false);
    }

    private static String renderWriterPrompt(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext ctx,
                                             int startChapter, PackResult packed, int budget) {
        return renderPackedBlocks(packed, budget, "小幕正文材料", startChapter, ctx.getUsedPromptMap(),
                "mini-arc-write-第" + startChapter + "章:", openingBlock(command, startChapter, packed, budget), "眼前构想");
    }

    /** 选材建议只影响反证原文的优先顺序，写手始终接收排戏原构想和时间意图。 */
    public WriterHandover prepareWriterHandover(ArmoryCommandEntity command,
                                                DefaultArmoryFactory.DynamicContext dynamicContext,
                                                List<ChapterSummaryEntity> history, int startChapter, int maxDeliverable,
                                                AuthorBible bible, MaterialSelection selection, ArcIdea rawIdea,
                                                String prevTail, List<BibleFact> activeFacts) {
        CorrectionDecision decision = evaluateCorrections(rawIdea, selection, prevTail, startChapter);
        if (!decision.evidence().isEmpty()) {
            Set<String> priorityIds = decision.evidence().stream().map(CorrectionEvidence::sourceId)
                    .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
            int budget = writerInputBudget();
            WriterAssembly assembly = assembleWriterBlocks(command, dynamicContext, history, startChapter, maxDeliverable,
                    bible, selection, rawIdea, prevTail, activeFacts, priorityIds);
            PackResult packed = packBlockSpecs(budget, assembly.blocks(), "小幕正文材料");
            if (allCorrectionEvidenceDelivered(decision.evidence(), assembly, packed)) {
                return new WriterHandover(renderWriterPrompt(command, dynamicContext, startChapter, packed, budget), decision);
            }
            List<RejectedCorrection> rejected = new ArrayList<>(decision.rejected());
            for (CorrectionEvidence item : decision.evidence()) {
                rejected.add(new RejectedCorrection(item.field(), item.original(), item.replacement(),
                        item.sourceId(), item.quote(), "反证未能在预算内完整送达，沿用普通选材顺序"));
            }
            decision = new CorrectionDecision(rawIdea, List.of(), List.copyOf(rejected));
        }
        String prompt = buildWriterPrompt(command, dynamicContext, history, startChapter, maxDeliverable,
                bible, selection, rawIdea, prevTail, activeFacts);
        return new WriterHandover(prompt, decision);
    }

    private static boolean allCorrectionEvidenceDelivered(List<CorrectionEvidence> evidence,
                                                          WriterAssembly assembly, PackResult packed) {
        Map<String, String> admittedByCandidateId = new HashMap<>();
        int presentIdx = 0;
        for (int i = 0; i < assembly.blocks().size(); i++) {
            BlockSpec raw = assembly.blocks().get(i);
            if (raw.content() == null || raw.content().isBlank()) continue;
            BlockSpec spec = packed.present().get(presentIdx++);
            String candId = assembly.candidateIdByBlockIndex().get(i);
            if (candId != null) {
                String admittedContent = packed.admitted().get(spec.label());
                if (admittedContent != null) {
                    admittedByCandidateId.put(candId, admittedContent);
                }
            }
        }
        String admittedTailBlock = packed.admitted().get("当前实际时间与上幕结尾");
        String deliveredTail = (admittedTailBlock != null && !assembly.tail().isEmpty()
                && admittedTailBlock.contains(assembly.tail())) ? assembly.tail() : "";
        for (CorrectionEvidence item : evidence) {
            String blockText = admittedByCandidateId.get(item.sourceId());
            if (blockText != null) {
                int bodyStart = blockText.indexOf('\n');
                String body = bodyStart >= 0 ? blockText.substring(bodyStart + 1) : blockText;
                if (body.contains(item.quote())) {
                    continue;
                }
            }
            String foldedTail = assembly.foldedTailByCandidateId().get(item.sourceId());
            if (foldedTail != null && foldedTail.contains(item.quote()) && deliveredTail.contains(item.quote())) {
                continue;
            }
            return false;
        }
        return true;
    }

    /** 校验选材返回的局部纠偏：核实入选 C 项、可见逐字引文、原句唯一、无交叠及短片段长度上限。 */
    public static CorrectionDecision evaluateCorrections(ArcIdea rawIdea, MaterialSelection selection,
                                                         String prevTail, int startChapter) {
        List<RejectedCorrection> rejected = new ArrayList<>();
        if (selection != null && selection.malformedCorrections() != null) {
            rejected.addAll(selection.malformedCorrections());
        }
        if (rawIdea == null || selection == null || !selection.modelUsed() || selection.corrections().isEmpty()) {
            return new CorrectionDecision(rawIdea, List.of(), List.copyOf(rejected));
        }
        Map<String, Candidate> chosenById = new LinkedHashMap<>();
        for (Candidate c : selection.selectedPassages()) {
            if (c != null && StringUtils.isNotBlank(c.id())) {
                chosenById.put(c.id().trim().toUpperCase(Locale.ROOT), c);
            }
        }
        String tail = startChapter > 1 ? StringUtils.stripToEmpty(prevTail) : "";

        record ValidPatch(String field, String original, String replacement, int start, int end,
                          Candidate source, String quote) {
        }
        Map<String, List<ValidPatch>> validByField = new LinkedHashMap<>();
        validByField.put("conception", new ArrayList<>());
        validByField.put("when", new ArrayList<>());

        for (CorrectionItem item : selection.corrections()) {
            if (item == null) continue;
            String field = StringUtils.trimToEmpty(item.field()).toLowerCase(Locale.ROOT);
            if (!"conception".equals(field) && !"when".equals(field)) {
                rejected.add(new RejectedCorrection(item.field(), item.original(), item.replacement(),
                        item.sourceId(), item.quote(), "仅允许修正 conception 或 when"));
                continue;
            }
            String baseText = "conception".equals(field) ? rawIdea.conception() : rawIdea.when();
            if (StringUtils.isBlank(baseText)) {
                rejected.add(new RejectedCorrection(field, item.original(), item.replacement(),
                        item.sourceId(), item.quote(), "目标原字段为空"));
                continue;
            }
            String srcId = StringUtils.trimToEmpty(item.sourceId()).toUpperCase(Locale.ROOT);
            Candidate source = chosenById.get(srcId);
            if (source == null || source.passage() == null || !srcId.startsWith("C")) {
                rejected.add(new RejectedCorrection(field, item.original(), item.replacement(),
                        item.sourceId(), item.quote(), "sourceId 非已入选的正文 C 项"));
                continue;
            }
            String quote = StringUtils.trimToEmpty(item.quote());
            if (quote.isEmpty()) {
                rejected.add(new RejectedCorrection(field, item.original(), item.replacement(),
                        srcId, item.quote(), "quote 为空"));
                continue;
            }
            if (!isQuoteVisibleInCandidate(source, quote, selection.candidateVisibilities().get(source.id()), tail, startChapter)) {
                rejected.add(new RejectedCorrection(field, item.original(), item.replacement(),
                        srcId, quote, "quote 非对应 C 项实际可见的连续正文子串"));
                continue;
            }
            String original = item.original();
            String replacement = item.replacement();
            if (StringUtils.isBlank(original)) {
                rejected.add(new RejectedCorrection(field, original, replacement, srcId, quote, "original 为空"));
                continue;
            }
            if (original.equals(replacement)) {
                rejected.add(new RejectedCorrection(field, original, replacement, srcId, quote, "替换前后文本相同"));
                continue;
            }
            int first = baseText.indexOf(original);
            if (first < 0) {
                rejected.add(new RejectedCorrection(field, original, replacement, srcId, quote, "original 未在原字段命中"));
                continue;
            }
            if (baseText.indexOf(original, first + 1) >= 0) {
                rejected.add(new RejectedCorrection(field, original, replacement, srcId, quote, "original 在原字段命中不唯一"));
                continue;
            }
            if (original.length() > CORRECTION_MAX_ORIGINAL_CHARS) {
                rejected.add(new RejectedCorrection(field, original, replacement, srcId, quote,
                        "单条 original 超过上限(" + original.length() + ">" + CORRECTION_MAX_ORIGINAL_CHARS + ")"));
                continue;
            }
            int growth = replacement.length() - original.length();
            if (growth > CORRECTION_MAX_GROWTH_CHARS) {
                rejected.add(new RejectedCorrection(field, original, replacement, srcId, quote,
                        "单条替换净增长超过上限(" + growth + ">" + CORRECTION_MAX_GROWTH_CHARS + ")"));
                continue;
            }
            validByField.get(field).add(new ValidPatch(field, original, replacement,
                    first, first + original.length(), source, quote));
        }

        List<CorrectionEvidence> evidence = new ArrayList<>();
        for (var entry : validByField.entrySet()) {
            String field = entry.getKey();
            List<ValidPatch> patches = entry.getValue();
            if (patches.isEmpty()) continue;
            String baseText = "conception".equals(field) ? rawIdea.conception() : rawIdea.when();

            // 原文上存在交叠的补丁一起弃用
            boolean[] overlapping = new boolean[patches.size()];
            for (int i = 0; i < patches.size(); i++) {
                for (int j = i + 1; j < patches.size(); j++) {
                    ValidPatch a = patches.get(i);
                    ValidPatch b = patches.get(j);
                    if (a.start() < b.end() && b.start() < a.end()) {
                        overlapping[i] = true;
                        overlapping[j] = true;
                    }
                }
            }
            List<ValidPatch> nonOverlapping = new ArrayList<>();
            for (int i = 0; i < patches.size(); i++) {
                ValidPatch p = patches.get(i);
                if (overlapping[i]) {
                    rejected.add(new RejectedCorrection(field, p.original(), p.replacement(),
                            p.source().id(), p.quote(), "同字段修改片段交叠"));
                } else {
                    nonOverlapping.add(p);
                }
            }
            if (nonOverlapping.isEmpty()) continue;

            int totalOriginalChars = nonOverlapping.stream().mapToInt(p -> p.original().length()).sum();
            int totalNetGrowth = nonOverlapping.stream().mapToInt(p -> p.replacement().length() - p.original().length()).sum();
            boolean overRatio = "conception".equals(field)
                    && totalOriginalChars > (int) Math.floor(baseText.length() * CORRECTION_CONCEPTION_MAX_RATIO);
            boolean overGrowth = totalNetGrowth > CORRECTION_MAX_GROWTH_CHARS;
            if (overRatio || overGrowth) {
                String reason = overRatio
                        ? "conception 累计原片段占比超过 45%(" + totalOriginalChars + "/" + baseText.length() + ")"
                        : field + " 累计替换净增长超过上限(" + totalNetGrowth + ">" + CORRECTION_MAX_GROWTH_CHARS + ")";
                for (ValidPatch p : nonOverlapping) {
                    rejected.add(new RejectedCorrection(field, p.original(), p.replacement(),
                            p.source().id(), p.quote(), reason));
                }
                continue;
            }

            for (ValidPatch p : nonOverlapping) {
                evidence.add(new CorrectionEvidence(field, p.original(), p.replacement(), p.source().id(),
                        p.source().sourceLabel(), p.source().passage().sourceKey(), p.quote()));
            }
        }

        return new CorrectionDecision(rawIdea, List.copyOf(evidence), List.copyOf(rejected));
    }

    private static boolean isQuoteVisibleInCandidate(Candidate source, String quote, CandidateVisibility visibility,
                                                     String prevTail, int startChapter) {
        if (source == null || source.text() == null || !source.text().contains(quote)) {
            return false;
        }
        if (visibility == null) {
            return true;
        }
        if (visibility.visiblePrefix() != null && visibility.visiblePrefix().contains(quote)) {
            return true;
        }
        return source.passage() != null
                && source.passage().endChapterNo() == startChapter - 1
                && StringUtils.isNotEmpty(visibility.foldedSuffix())
                && visibility.foldedSuffix().contains(quote)
                && StringUtils.contains(prevTail, quote);
    }

    private record WriterAssembly(List<BlockSpec> blocks, Map<Integer, String> candidateIdByBlockIndex,
                                  Map<String, String> foldedTailByCandidateId, String tail) {
    }

    private WriterAssembly assembleWriterBlocks(ArmoryCommandEntity command,
                                                DefaultArmoryFactory.DynamicContext dynamicContext,
                                                List<ChapterSummaryEntity> history, int startChapter, int maxDeliverable,
                                                AuthorBible bible, MaterialSelection selection, ArcIdea idea,
                                                String prevTail, List<BibleFact> activeFacts,
                                                Set<String> priorityCandidateIds) {
        StoryContextEntity story = command.getStoryContextEntity();
        List<BlockSpec> blocks = new ArrayList<>();
        if (disclosesHidden(bible, idea.conception()) || disclosesHidden(bible, idea.when())) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(), "构想含未放行作者资料，已阻止交给写手。");
        }

        StringBuilder style = new StringBuilder("类型：").append(StringUtils.defaultString(story.getTheme()))
                .append("。格调：").append(StringUtils.defaultString(story.getStyle()))
                .append("。语气：").append(StringUtils.defaultString(story.getTone())).append("。");
        if (StringUtils.isNotBlank(story.getPerspective())) {
            style.append(" 叙述视角：").append(story.getPerspective().strip()).append("。");
        }
        String requirements = authorRequirements(command, history, startChapter);
        if (!requirements.isBlank()) style.append('\n').append(requirements.strip());
        if (StringUtils.isNotBlank(dynamicContext.getCreativeNotes())) {
            style.append("\n").append(CreativeNotes.block(dynamicContext.getCreativeNotes()).strip());
        }
        String guidance = StoryAuthoringService.renderGuidance(story, startChapter, startChapter, false).strip();
        if (StringUtils.isNotBlank(guidance)) {
            style.append("\n").append(guidance);
        }
        blocks.add(new BlockSpec("风格视角与作者生效要求", 1, style.toString().strip(), true));

        // 构想与已选当前人物状态触发角色档案与设计卡；旧文里偶然提及的第三人不再自动带出整套档案
        StringBuilder focusText = new StringBuilder(StringUtils.defaultString(idea.conception()));
        for (BibleFact f : selection.selectedFacts()) {
            focusText.append(' ').append(StringUtils.defaultString(f.getKey())).append(' ').append(StringUtils.defaultString(f.getValue()));
        }

        StringBuilder base = new StringBuilder();
        List<BibleUnit> visible = bible.visibleUnits();
        for (BibleUnit u : visible) {
            if (!"CHARACTER".equals(u.kind())) {
                base.append(u.text()).append('\n');
            }
        }
        blocks.add(new BlockSpec("世界与主角原文", 1, base.toString().strip(), true));
        String focus = focusText.toString();
        Set<String> relevantNames = addRelevantCast(blocks, visible, focus, false);
        if (story.getCharacterDecisionProfiles() != null && story.getCharacterDecisionProfiles().profiles() != null) {
            for (var profile : story.getCharacterDecisionProfiles().profiles()) {
                if (profile != null && profile.displayName() != null
                        && focus.contains(profile.displayName())) {
                    relevantNames.add(profile.displayName());
                }
            }
        }
        if (CharacterDepthSettings.applies(story) && !relevantNames.isEmpty()) {
            String cards = new CharacterContextAssembler().assembleCompactForWriter(
                    story, relevantNames, startChapter, history).text();
            if (StringUtils.isNotBlank(cards) && !disclosesHidden(bible, cards)) {
                blocks.add(new BlockSpec("出场人物底色", 4, cards.strip(), false));
            }
        }

        StringBuilder ideaBlock = new StringBuilder("【眼前构想】\n").append(idea.conception());
        if (StringUtils.isNotBlank(idea.when())) {
            ideaBlock.append("\n【大致时间意图】").append(idea.when())
                    .append("（这是排戏的时间方向，正文可随情节自然伸缩；未写到的时刻不算已经发生）");
        }
        long softWords = softArcWordCount(command, maxDeliverable);
        ideaBlock.append("\n参考篇幅约 ").append(softWords)
                .append(" 字左右（软参考，顺着情节详略自然展开与收笔，不必凑字）。");
        blocks.add(new BlockSpec("眼前构想", 1, ideaBlock.toString(), true));

        String tail = startChapter > 1 ? StringUtils.stripToEmpty(prevTail) : "";
        var tailParagraphs = tailParagraphs(tail);
        Set<String> includedKeys = new HashSet<>();
        List<Candidate> kept = new ArrayList<>();
        Map<Integer, String> candidateIdByBlockIndex = new HashMap<>();
        Map<String, String> foldedTailByCandidateId = new HashMap<>();

        List<Candidate> orderedPassages = new ArrayList<>(selection.selectedPassages());
        if (priorityCandidateIds != null && !priorityCandidateIds.isEmpty()) {
            orderedPassages.sort(Comparator.comparing((Candidate c) -> !priorityCandidateIds.contains(c.id())));
        }
        for (Candidate c : orderedPassages) {
            String originalText = c.text().strip();
            String text = originalText;
            if ("AUTHOR".equals(c.kind()) && disclosesHidden(bible, text)
                    && !alreadyDisclosedText(text, previousArcResult(history, startChapter) + "\n" + tail)) continue;
            if (c.passage() != null && c.passage().endChapterNo() == startChapter - 1 && !tail.isEmpty()) {
                text = withoutTailOverlap(text, tailParagraphs);
                if (text.length() < originalText.length()) {
                    foldedTailByCandidateId.put(c.id(), originalText.substring(text.length()));
                }
            }
            if (text.isEmpty() || !includedKeys.add(text.replaceAll("\\s+", ""))) continue;
            if (c.passage() != null) {
                // 按确定顺序保留一个代表，再与已保留窗口比较；部分重叠保留先到且含关键问答的窗口
                boolean covered = kept.stream().anyMatch(other -> other.passage() != null
                        && other.passage().overlaps(c.passage()));
                if (covered) continue;
            }
            kept.add(c);
            String label = c.passage() != null ? c.sourceLabel()
                    : "AUTHOR".equals(c.kind()) ? "本幕相关作者原文" : "历史事项整理";
            candidateIdByBlockIndex.put(blocks.size(), c.id());
            blocks.add(new BlockSpec(label, 2, "【" + label + "】\n" + text, false));
        }

        StringBuilder state = new StringBuilder();
        String latestTime = MiniArcClock.timeline(history, startChapter);
        if (StringUtils.isNotBlank(latestTime)) {
            state.append("【已写时间线】").append(latestTime).append('\n');
        }
        if (!tail.isEmpty()) {
            state.append("【上一章实际结尾（以下已经发生，承接其后果，可直接推进到新的场景或时间）】\n")
                    .append(tail);
        }
        blocks.add(new BlockSpec("当前实际时间与上幕结尾", 2, state.toString().strip(), true));

        addFactBlocks(blocks, selection.selectedFacts(), activeFacts, idea.conception(), 1);

        blocks.add(new BlockSpec("写作任务", 1, """
                结合眼前处境和构想写出一段连贯的小说，场景、台词、详略与收笔由你决定。
                人物称谓、代词和明确禁忌优先于构想，遇到冲突改写行动，保留人物底线并写出选择的代价。
                叙述用语贴合本书的时代、题材与视角，人物措辞与内心取自其经历与已知信息；对白使用中文引号。
                直接输出连续小说正文（纯文本，自然段之间换行），不要写标题、章号或结构标签，不要用 Markdown，不要输出 JSON 或解释说明。
                """, true));
        return new WriterAssembly(blocks, candidateIdByBlockIndex, foldedTailByCandidateId, tail);
    }

    /** 只按本次输入中的人物补身份，不从补入的事实或旧文继续扩展。 */
    private static void addFactBlocks(List<BlockSpec> blocks, List<BibleFact> selected, List<BibleFact> active,
                                      String focus, int priority) {
        Map<String, BibleFact> facts = new LinkedHashMap<>();
        for (BibleFact fact : nonInitialFacts(selected)) {
            facts.put(DynamicBible.identityKey(fact), fact);
        }
        for (BibleFact fact : nonInitialFacts(active)) {
            if (!"IDENTITY".equalsIgnoreCase(fact.getCategory()) || !fact.getKey().endsWith("身份")) continue;
            // 兼容“姓名身份”和“姓名的…身份”。班级、年龄差等旧键仍由选材决定。
            String name = StringUtils.substringBefore(StringUtils.removeEnd(fact.getKey(), "身份"), "的").strip();
            if (!name.isEmpty() && StringUtils.contains(focus, name)) {
                facts.putIfAbsent(DynamicBible.identityKey(fact), fact);
            }
        }
        for (BibleFact fact : facts.values()) {
            blocks.add(new BlockSpec("相关既有事实与约定", priority,
                    "- " + fact.getKey() + "：" + fact.getValue()
                            + (fact.getChapterNo() != null && fact.getChapterNo() > 0
                            ? "（第" + fact.getChapterNo() + "章）" : ""), false,
                    "【相关既有事实与约定】年龄和年级属于来源章当时，相对期限从当时约定算起。后续有变以较新的实际结果为准。\n"));
        }
    }

    private static List<String> tailParagraphs(String tail) {
        return MiniArcSplitter.paragraphs(tail).stream().map(MiniArcSplitter.ParagraphSpan::text).toList();
    }

    /** 只去掉尾文已覆盖的完整后缀段落，保留窗口开头的问题和条件。 */
    private static String withoutTailOverlap(String text, List<String> tail) {
        var spans = MiniArcSplitter.paragraphs(text);
        var lines = spans.stream().map(MiniArcSplitter.ParagraphSpan::text).toList();
        for (int i = Math.max(0, lines.size() - tail.size()); i < lines.size(); i++) {
            if (Collections.indexOfSubList(tail, lines.subList(i, lines.size())) >= 0) {
                return text.substring(0, spans.get(i).start()).stripTrailing();
            }
        }
        return text;
    }

    private static Set<String> relevantNames(List<BibleUnit> visible, String focus) {
        Set<String> names = new LinkedHashSet<>();
        for (BibleUnit unit : visible) {
            if (!"CHARACTER".equals(unit.kind()) || StringUtils.isBlank(unit.name())) continue;
            String role = StringUtils.substringAfterLast(unit.text(), "的").split("[。；，,！!？?]", 2)[0].strip();
            if (focus.contains(unit.name()) || (role.length() >= 2 && focus.contains(role))) {
                names.add(unit.name());
            }
        }
        return names;
    }

    /** 供写前核验读取同一批已放行的主角和出场人物信息。 */
    public static String characterConstraints(AuthorBible bible, String focus) {
        if (bible == null) return "";
        var visible = bible.visibleUnits();
        var names = relevantNames(visible, StringUtils.defaultString(focus));
        return visible.stream().filter(u -> "PROTAGONIST".equals(u.kind())
                        || ("CHARACTER".equals(u.kind()) && names.contains(u.name())))
                .map(MiniArcPlannerService::namedText).collect(java.util.stream.Collectors.joining("\n"));
    }

    private static Set<String> addRelevantCast(List<BlockSpec> blocks, List<BibleUnit> visible,
                                                String focus, boolean planning) {
        var names = relevantNames(visible, focus);
        for (var u : visible) {
            if (!"CHARACTER".equals(u.kind()) || !names.contains(u.name())) continue;
            boolean limit = CHARACTER_LIMIT.matcher(u.text()).find();
            String label = limit ? "人物行为约束" : planning ? "相关人物档案原文" : "相关人物原文";
            blocks.add(new BlockSpec(label, limit || !planning ? 1 : 3,
                    "【" + label + "】" + namedText(u), limit));
        }
        return names;
    }

    private static boolean alreadyDisclosedText(String text, String disclosed) {
        String clause = StringUtils.stripEnd(text, "。！？；");
        // 兼容“守塔人已经承认自己是前任领航员”这类上幕交接。不能只命中姓名或局部身份词。
        return disclosed.contains(clause) || disclosed.replace("已经承认自己是", "是").contains(clause);
    }

    /** 明确泄露的保底检查。只比对未准入原句及标明的身份/暗号，不因公开人物姓名重合触发。 */
    public static boolean disclosesHidden(AuthorBible bible, String text) {
        return disclosesHidden(bible, text, false);
    }

    private static boolean disclosesHidden(AuthorBible bible, String text, boolean secretsOnly) {
        if (bible == null || StringUtils.isBlank(text)) return false;
        Set<String> ids = new HashSet<>(bible.visibleIds());
        String visible = bible.visibleUnits().stream().map(MiniArcPlannerService::namedText)
                .collect(java.util.stream.Collectors.joining("\n"));
        String compact = text.replaceAll("[\\s，,。；：“”「」]", "");
        for (var unit : bible.allUnits()) {
            if (ids.contains(unit.id())) continue;
            if (secretsOnly && !SECRET.matcher(unit.text()).find()) continue;
            String raw = unit.text().replaceAll("[\\s，,。；：“”「」]", "");
            if (raw.length() >= 4 && compact.contains(raw) && !visible.contains(unit.text())) return true;
            if (!SECRET.matcher(unit.text()).find()) continue;
            for (String clause : unit.text().split("[，,。；！？]")) {
                if (!SECRET.matcher(clause).find()) continue;
                String value = StringUtils.strip(clause.replaceFirst(
                        "^.*?(?:是|为|叫|[:：])(?:.*?的(?:师父|师傅|师兄|师弟|父亲|母亲|兄长|妹妹|姐姐))?", ""), " “”“「」");
                if (value.length() >= 2 && !value.equals(clause) && compact.contains(value) && !visible.contains(value)) {
                    return true;
                }
            }
        }
        return false;
    }

    // ==================== 进展、近期回顾与提前提醒 ====================

    /** 从已提交幕末记录构建稀疏实写进展投影：按相关性与重要出处选入，同内容只展示一次，不按最后 N 条截断。 */
    static String renderProgressProjection(List<ChapterSummaryEntity> history, String lastResult,
                                           String outlineContext, int maxChars) {
        if (history == null || history.isEmpty()) return "";
        record Entry(int chapter, String line, double score) {}
        List<Entry> entries = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Set<Integer> covered = new HashSet<>();
        for (var s : history) {
            if (s == null || s.getArcReview() == null || s.getChapterNo() == null) continue;
            var review = s.getArcReview();
            int first = review.getStartChapter() == null ? s.getChapterNo() : review.getStartChapter();
            for (int ch = first; ch <= s.getChapterNo(); ch++) covered.add(ch);
            for (var progress : review.progressOrEmpty()) {
                if (progress == null || StringUtils.isBlank(progress.getOutcome())) continue;
                String ref = StringUtils.trimToEmpty(progress.getOutlineRef());
                String result = progress.getOutcome().strip();
                if (result.equals(lastResult)) continue;
                if (!seen.add(result.replaceAll("\\s+", ""))) continue;
                int ch = progress.getChapterNo() == null ? s.getChapterNo() : progress.getChapterNo();
                String line = "- 第" + ch + "章｜实际结果：" + result;
                entries.add(new Entry(ch, line, lexicalOverlap(ref + " " + result, outlineContext)));
            }
        }
        // 新式回顾只替代它覆盖的那些章节，旧章节继续参与同一次相关性选择。
        for (var s : history) {
            if (s == null || s.getChapterNo() == null || covered.contains(s.getChapterNo())
                    || StringUtils.isBlank(s.getSummary()) || s.getSummary().strip().equals(lastResult)) continue;
            double score = lexicalOverlap(s.getSummary(), outlineContext);
            if (score > 0) entries.add(new Entry(s.getChapterNo(), "- 第" + s.getChapterNo()
                    + "章旧摘要：" + s.getSummary().strip(), score));
        }
        entries.sort(Comparator.comparingDouble(Entry::score).reversed().thenComparingInt(Entry::chapter));
        StringBuilder sb = new StringBuilder("【已经写过的相关重要经历（各条为当时实写，其中的相对日期属于当时，不是当前）】");
        List<Entry> chosen = new ArrayList<>();
        int used = sb.length();
        for (Entry entry : entries) {
            int size = entry.line().length() + 1;
            if (used + size > maxChars) continue;
            chosen.add(entry);
            used += size;
        }
        if (chosen.isEmpty()) return "";
        chosen.sort(Comparator.comparingInt(Entry::chapter));
        for (Entry entry : chosen) sb.append('\n').append(entry.line());
        return sb.toString();
    }

    /** 近期只展现章名与篇幅，按预算从近到远收取后按时间顺序呈现。 */
    static String recentReviewBlock(List<ChapterSummaryEntity> history, int startChapter, int maxChars) {
        if (history == null || history.isEmpty()) {
            return "";
        }
        List<ChapterSummaryEntity> ordered = history.stream()
                .filter(s -> s != null && s.getChapterNo() != null && s.getChapterNo() < startChapter)
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo)).toList();
        List<ReviewEntry> reviews = new ArrayList<>();
        for (ChapterSummaryEntity s : ordered) {
            if (s.getArcReview() != null) {
                int start = s.getArcReview().getStartChapter() != null ? s.getArcReview().getStartChapter() : s.getChapterNo();
                long words = wordCountInRange(ordered, start, s.getChapterNo());
                String title = arcTitle(ordered, start, s.getChapterNo());
                reviews.add(new ReviewEntry(start, s.getChapterNo(), title, words, null));
            }
        }
        // 新式记录之前的旧摘要：按旧 ArcStart 段或近章拼回近幕篇幅与章名
        if (!reviews.isEmpty()) {
            int firstNewStart = reviews.stream().mapToInt(ReviewEntry::start).min().orElse(startChapter);
            int legacyFrom = firstNewStart - 1;
            int groupEnd = legacyFrom;
            while (groupEnd >= 1) {
                int groupStart = Math.max(1, groupEnd - 3);
                final int groupEndNo = groupEnd;
                List<ChapterSummaryEntity> slice = ordered.stream()
                        .filter(s -> s.getChapterNo() >= groupStart && s.getChapterNo() <= groupEndNo).toList();
                if (!slice.isEmpty() && slice.get(slice.size() - 1).getArcReview() == null) {
                    long words = wordCountInRange(ordered, groupStart, groupEnd);
                    String title = arcTitle(ordered, groupStart, groupEnd);
                    reviews.add(new ReviewEntry(groupStart, groupEnd, title, words, null));
                }
                groupEnd = groupStart - 1;
            }
        } else {
            // 纯旧格式小幕书：按 ArcStart 分段，否则按自然近章组
            int end = startChapter - 1;
            while (end >= 1) {
                ChapterSummaryEntity startSummary = null;
                int startNo = end;
                for (ChapterSummaryEntity s : ordered) {
                    if (s.getChapterNo() <= end && s.getArcStart() != null) {
                        startSummary = s;
                        startNo = s.getChapterNo();
                        break;
                    }
                }
                if (startSummary == null) {
                    startNo = Math.max(1, end - 3);
                }
                int finalStart = startNo;
                final int endNo = end;
                List<ChapterSummaryEntity> slice = ordered.stream()
                        .filter(s -> s.getChapterNo() >= finalStart && s.getChapterNo() <= endNo).toList();
                long words = wordCountInRange(ordered, startNo, end);
                String title = arcTitle(ordered, startNo, end);
                if (title.isBlank() && startSummary != null && StringUtils.isNotBlank(startSummary.getArcStart().getGoal())) {
                    title = "目标「" + StringUtils.left(startSummary.getArcStart().getGoal(), 40) + "」";
                }
                reviews.add(new ReviewEntry(startNo, end, title, words, null));
                end = startNo - 1;
            }
        }

        // 从近到远按预算收取完整条目，最后按时间顺序呈现
        reviews.sort(Comparator.comparingInt(ReviewEntry::start).reversed());
        List<ReviewEntry> picked = new ArrayList<>();
        int used = 0;
        for (ReviewEntry r : reviews) {
            String line = formatReviewLine(r);
            if (used + line.length() > maxChars && !picked.isEmpty()) {
                continue;
            }
            picked.add(r);
            used += line.length();
        }
        if (picked.isEmpty()) return "";
        picked.sort(Comparator.comparingInt(ReviewEntry::start));
        StringBuilder sb = new StringBuilder("【近期各幕篇幅与章名】\n");
        for (ReviewEntry r : picked) {
            sb.append(formatReviewLine(r)).append('\n');
        }
        return sb.toString().strip();
    }

    private static String arcTitle(List<ChapterSummaryEntity> ordered, int start, int end) {
        List<String> titles = new ArrayList<>();
        for (ChapterSummaryEntity s : ordered) {
            if (s.getChapterNo() >= start && s.getChapterNo() <= end
                    && StringUtils.isNotBlank(s.getTitle()) && !titles.contains(s.getTitle().strip())) {
                titles.add(s.getTitle().strip());
            }
        }
        return String.join("／", titles);
    }

    private static String formatReviewLine(ReviewEntry r) {
        String range = r.start() == r.end() ? "第" + r.start() + "章" : "第" + r.start() + "-" + r.end() + "章";
        StringBuilder line = new StringBuilder("- ").append(range)
                .append("（实际约 ").append(r.words()).append(" 字");
        if (StringUtils.isNotBlank(r.brief())) {
            line.append("，").append(r.brief());
        }
        line.append("）");
        return line.toString();
    }

    private static long wordCountInRange(List<ChapterSummaryEntity> ordered, int start, int end) {
        long total = 0;
        for (ChapterSummaryEntity s : ordered) {
            if (s.getChapterNo() >= start && s.getChapterNo() <= end) {
                if (s.getContentLength() != null) total += s.getContentLength();
                else if (s.getValidChars() != null) total += s.getValidChars();
            }
        }
        return total;
    }

    static List<BibleFact> selectRelevantFacts(List<BibleFact> facts, String context, int maxChars) {
        if (facts == null || facts.isEmpty()) {
            return List.of();
        }
        List<BibleFact> nonInitial = nonInitialFacts(facts);
        List<BibleFact> ranked = new ArrayList<>(nonInitial);
        ranked.removeIf(f -> factRelevanceScore(f, context) == 0);
        ranked.sort((a, b) -> {
            int scoreA = factRelevanceScore(a, context);
            int scoreB = factRelevanceScore(b, context);
            if (scoreA != scoreB) return Integer.compare(scoreB, scoreA);
            return Comparator.comparing(BibleFact::getChapterNo, Comparator.nullsLast(Comparator.reverseOrder()))
                    .compare(a, b);
        });
        List<BibleFact> chosen = new ArrayList<>();
        int used = 0;
        for (BibleFact f : ranked) {
            int len = f.getKey().length() + f.getValue().length() + 24;
            if (used + len > maxChars) continue;
            chosen.add(f.copy());
            used += len;
        }
        return chosen;
    }

    private static int factRelevanceScore(BibleFact f, String context) {
        int score = 0;
        if (StringUtils.isNotBlank(context)) {
            if (context.contains(f.getKey())) score += 8;
            Set<String> tokens = HistoryManuscriptLookupService.tokens(f.getKey() + " " + f.getValue());
            for (String t : tokens) {
                if (context.contains(t)) score++;
            }
        }
        if (score > 0 && ("AGREEMENT".equalsIgnoreCase(f.getCategory())
                || "AUTHOR".equalsIgnoreCase(f.getSource()))) score += 2;
        return score;
    }

    private static List<BibleFact> nonInitialFacts(List<BibleFact> facts) {
        if (facts == null) return List.of();
        return facts.stream().filter(Objects::nonNull)
                .filter(f -> StringUtils.isNotBlank(f.getKey()) && StringUtils.isNotBlank(f.getValue()))
                .filter(f -> !(Integer.valueOf(0).equals(f.getChapterNo()) && LEGACY_INITIAL_KEYS.contains(f.getKey())))
                .toList();
    }

    private static double lexicalOverlap(String a, String b) {
        Set<String> tokensA = HistoryManuscriptLookupService.tokens(a);
        if (tokensA.isEmpty() || StringUtils.isBlank(b)) return 0;
        double hit = 0;
        for (String t : tokensA) {
            if (b.contains(t)) hit++;
        }
        return hit;
    }

    public static String currentOutlineSegmentText(StoryContextEntity story, List<ChapterSummaryEntity> history, int startChapter) {
        if (story == null || StringUtils.isBlank(story.getChapterGoal())) return "";
        var parsed = OutlineSegmentParser.parse(story.getChapterGoal());
        var alignment = alignment(parsed, startChapter, history);
        var segment = alignment != null && alignment.activeSegment() != null
                ? alignment.activeSegment() : parsed.segmentFor(startChapter);
        var spans = OutlineSegmentParser.parseRawSpans(story.getChapterGoal());
        if (segment != null) {
            for (var raw : spans.segments()) {
                if (raw.startChapter() == segment.startChapter() && raw.endChapter() == segment.endChapter()) {
                    return story.getChapterGoal().substring(raw.startPos(), raw.endPos()).strip();
                }
            }
        }
        return "";
    }

    static String outlineWindowText(StoryContextEntity story, List<ChapterSummaryEntity> history, int startChapter) {
        if (story == null || StringUtils.isBlank(story.getChapterGoal())) return "";
        // 批次剩余章数可能远超这一幕，只取当前目标，窗口自身会带相邻段。
        var parsed = OutlineSegmentParser.parse(story.getChapterGoal());
        var alignment = alignment(parsed, startChapter, history);
        int from = startChapter;
        if (alignment == null) {
            var target = parsed.segmentFor(startChapter);
            if (target != null) from = Math.max(1, target.startChapter() - 1);
        }
        return ChapterGoalWindowPolicy.window(story.getChapterGoal(), from, startChapter, alignment);
    }

    public static String outlineSegmentRef(StoryContextEntity story, int startChapter) {
        if (story == null || StringUtils.isBlank(story.getChapterGoal())) return "";
        var outline = OutlineSegmentParser.parse(story.getChapterGoal());
        var seg = outline.segmentFor(startChapter);
        return seg != null ? "第" + seg.startChapter() + "-" + seg.endChapter() + "章" : "";
    }

    // ==================== 预算装配 ====================

    private int planInputBudget() {
        int base = promptBudgetProperties != null ? promptBudgetProperties.getPlanPrefixChars() : 20000;
        return base > 0 ? base : Integer.MAX_VALUE;
    }

    /** 选材仅输出几十 token 编号 JSON，输入预算与正文前缀对齐，避免被排戏 8000 字预算卡死候选视野。 */
    private int selectionInputBudget() {
        int plan = planInputBudget();
        int writer = writerInputBudget();
        if (plan == Integer.MAX_VALUE || writer == Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return Math.max(plan, writer);
    }

    private int writerInputBudget() {
        int base = promptBudgetProperties != null ? promptBudgetProperties.getTotalPrefixChars() : 18000;
        return base > 0 ? base : Integer.MAX_VALUE;
    }

    /** 按优先级整块准入，保留原显示顺序；必要核心材料超限时明确指出材料名而不静默截残。 */
    private static PackResult packBlockSpecs(int budget, List<BlockSpec> blocks, String scene) {
        return packBlockSpecs(budget, blocks, scene, null);
    }

    private static PackResult packBlockSpecs(int budget, List<BlockSpec> blocks, String scene,
                                             BlockSpec alternativeEssential) {
        List<BlockSpec> present = new ArrayList<>();
        Set<String> labels = new LinkedHashSet<>();
        for (BlockSpec b : blocks) {
            if (b.content() == null || b.content().isBlank()) continue;
            String label = b.label();
            int suffix = 2;
            while (!labels.add(label)) {
                label = b.label() + "-" + (suffix++);
            }
            present.add(new BlockSpec(label, b.priority(), b.content(), b.essential(), b.heading()));
        }
        // 每块含两个分隔换行，第一块除外。给必选材料留足空间再选其余内容。
        int essentialTotal = present.stream().filter(BlockSpec::essential)
                .mapToInt(b -> b.content().length() + 2).sum() - 2;
        Map<String, String> admitted = new HashMap<>();
        Set<String> headings = new HashSet<>();
        int used = essentialTotal;
        for (BlockSpec b : present.stream().sorted(Comparator.comparingInt(BlockSpec::priority)).toList()) {
            // 共用说明随第一条实际入选的材料计入预算。
            String content = headings.contains(b.heading()) ? b.content() : b.heading() + b.content();
            int cost = content.length() + 2;
            if (!b.essential() && used + cost > budget) continue;
            headings.add(b.heading());
            admitted.put(b.label(), content);
            if (!b.essential()) used += cost;
        }
        // 先固定已入选的块，再尝试替换必要块。原必要块超限但精简后能放下时仍可排戏。
        if (alternativeEssential != null) {
            String label = alternativeEssential.label();
            int delta = alternativeEssential.content().length() - admitted.get(label).length();
            if (delta <= budget - used) {
                admitted.put(label, alternativeEssential.content());
                essentialTotal += delta;
            }
        }
        if (essentialTotal > budget) {
            String names = present.stream().filter(BlockSpec::essential)
                    .map(b -> b.label() + "(" + b.content().length() + "字)")
                    .reduce((a, b) -> a + "、" + b).orElse("");
            throw new AppException(ResponseCode.UN_ERROR.getCode(),
                    scene + "必要输入本身超出模型可用输入预算（" + essentialTotal + " > " + budget + " 字）：" + names
                            + "。请先精简上述材料，本次未截残或提交生成。");
        }
        int renderedLength = 0;
        int admittedCount = 0;
        for (BlockSpec b : present) {
            String content = admitted.get(b.label());
            if (content == null) continue;
            if (admittedCount > 0) renderedLength += 2;
            renderedLength += content.length();
            admittedCount++;
        }
        return new PackResult(present, admitted, renderedLength);
    }

    private static String renderPackedBlocks(PackResult packed, int budget, String scene, int scopeNo,
                                             Map<String, String> usedPromptMap, String promptMapPrefix,
                                             BlockSpec extraBlock, String insertBeforeLabel) {
        StringBuilder sb = new StringBuilder();
        StringBuilder stats = new StringBuilder();
        boolean extraInserted = false;
        for (BlockSpec b : packed.present()) {
            if (extraBlock != null && !extraInserted && b.label().equals(insertBeforeLabel)) {
                appendRenderedBlock(sb, stats, extraBlock.label(), extraBlock.content());
                extraInserted = true;
            }
            String content = packed.admitted().get(b.label());
            stats.append(b.label()).append('=').append(StringUtils.length(content)).append(' ');
            if (content == null) continue;
            if (!sb.isEmpty()) sb.append("\n\n");
            sb.append(content);
        }
        if (extraBlock != null && !extraInserted) {
            appendRenderedBlock(sb, stats, extraBlock.label(), extraBlock.content());
        }
        log.info("{} 第{}章各块字符：{} 合计={}/{}", scene, scopeNo, stats.toString().strip(), sb.length(), budget);
        if (usedPromptMap != null) {
            usedPromptMap.put(promptMapPrefix + "blocks-chars", stats.toString().strip());
        }
        return sb.toString();
    }

    private static void appendRenderedBlock(StringBuilder sb, StringBuilder stats, String label, String content) {
        stats.append(label).append('=').append(StringUtils.length(content)).append(' ');
        if (StringUtils.isBlank(content)) return;
        if (!sb.isEmpty()) sb.append("\n\n");
        sb.append(content);
    }
}
