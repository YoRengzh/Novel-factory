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
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate;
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
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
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

    private static final Pattern CHARACTER_NAME_SPLIT = Pattern.compile("[：:（(，,、\\s　—-]");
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

    public record MaterialSelection(List<Candidate> selectedPassages, List<BibleFact> selectedFacts,
                                    String finalConception, String finalWhen, boolean modelUsed) {
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SelectionOutput {
        private List<String> evidenceIds;
        private List<String> factRefs;
        private String revisedConception;
        private String revisedWhen;
    }

    private record BlockSpec(String label, int priority, String content, boolean essential) {
    }

    private record ReviewEntry(int start, int end, String brief, long words, String time) {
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
        String profiles = StringUtils.isNotBlank(story.getCharacterProfiles()) ? story.getCharacterProfiles() : cast[1];
        for (String entry : splitCharacterEntries(profiles)) {
            units.add(new BibleUnit("U" + (units.size() + 1), "CHARACTER", characterNameOf(entry), entry, units.size()));
        }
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

    private static List<String> splitCharacterEntries(String text) {
        if (StringUtils.isBlank(text)) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        for (String line : text.split("\\R")) {
            if (StringUtils.isNotBlank(line)) {
                lines.add(line.strip());
            }
        }
        if (lines.size() > 1) {
            List<String> result = new ArrayList<>();
            for (String line : lines) {
                if (line.length() > 160) {
                    result.addAll(splitAuthorUnits(line));
                } else {
                    result.add(line);
                }
            }
            return result;
        }
        return splitAuthorUnits(text);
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
        StringBuilder sb = new StringBuilder();
        for (BibleUnit u : units) {
            sb.append(u.id()).append('|').append(u.kind()).append('|').append(u.text()).append('\n');
        }
        return ChapterManuscript.digest(sb.toString());
    }

    /**
     * 开书或作者修改底稿后，让模型挑当前可见的片段编号，程序按作者顺序回取原文；
     * 未改动时复用上一幕已保存的可见编号。不把模型重写的一份世界观落盘。
     */
    public AuthorBible prepareAuthorBible(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                                          List<ChapterSummaryEntity> history, int startChapter,
                                          Map<String, String> usedPromptMap) {
        StoryContextEntity story = command.getStoryContextEntity();
        List<BibleUnit> all = bibleUnits(story);
        String hash = bibleSourceHash(all);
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
            return new AuthorBible(all, valid, hash);
        }
        StoryVO storyVO = command.getStoryVO() != null ? command.getStoryVO()
                : (storyProperties != null ? storyProperties.toStoryVO() : null);
        List<String> selectedIds = filterVisibleUnits(storyVO, story, all, startChapter, lastBrief(history), usedPromptMap);
        return new AuthorBible(all, selectedIds, hash);
    }

    private List<String> filterVisibleUnits(StoryVO storyVO, StoryContextEntity story, List<BibleUnit> all, int startChapter,
                                            String lastBrief, Map<String, String> usedPromptMap) {
        if (all.isEmpty()) {
            return List.of();
        }
        if (llmInvokeService != null && storyVO != null && story != null) {
            StringBuilder sb = new StringBuilder();
            sb.append("下面是作者提供的世界观、主角与人物资料，其中可能混有未来成长、未揭晓身份或结局安排。\n")
                    .append("请挑出对第 ").append(startChapter)
                    .append(" 章及当前阶段读者与写手已经可见、应当遵守的片段编号；未发生且会剧透的未来揭晓不要选入。")
                    .append("只按编号选择，不要改写原文。只输出 JSON：{\"visibleIds\":[\"U1\",\"U2\"]}\n\n");
            if (StringUtils.isNotBlank(lastBrief)) sb.append("上幕实写回顾：").append(lastBrief).append("\n\n");
            for (BibleUnit u : all) {
                String kindLabel = switch (u.kind()) {
                    case "WORLD" -> "世界规则";
                    case "PROTAGONIST" -> "主角";
                    default -> "人物";
                };
                sb.append('[').append(u.id()).append("]（").append(kindLabel).append("）").append(u.text()).append('\n');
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
        return ordered;
    }

    private static Map<String, Object> readStringMap(String raw) {
        try {
            return JSON.readValue(raw, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== 排戏 ====================

    /** 排戏提示词：作者当前要求、风格世界主角、大纲原文与时间参照、实写进展、近期回顾、相关人物处境。 */
    public String buildPlanPrompt(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                                  List<ChapterSummaryEntity> history, int startChapter, int maxDeliverable,
                                  String prevTail) {
        StoryContextEntity story = command.getStoryContextEntity();
        int budget = planInputBudget();
        List<BlockSpec> blocks = new ArrayList<>();

        String guidance = CreativeNotes.block(dynamicContext.getCreativeNotes())
                + StoryAuthoringService.renderGuidance(story, startChapter, startChapter, true);
        blocks.add(new BlockSpec("作者当前要求", 1, guidance, true));

        String outlineWindow = outlineWindowText(story, history, startChapter, maxDeliverable);
        String outlineHint = currentOutlineSegmentText(story, history, startChapter);
        String timeRef = MiniArcClock.latestTimeDisplay(history);
        StoryDate exact = MiniArcClock.latestExactDate(history);
        StringBuilder timeBlock = new StringBuilder();
        timeBlock.append("当前故事进度：下一章从第 ").append(startChapter).append(" 章写起");
        if (dynamicContext.getMaxChapterCount() != null) {
            timeBlock.append("，全书章数上限 ").append(dynamicContext.getMaxChapterCount()).append(" 章");
        }
        timeBlock.append("（章号只是交付计数，到达某章号不代表大纲某段剧情已完成）。\n");
        if (StringUtils.isNotBlank(timeRef)) {
            timeBlock.append("上次实际落点时间：").append(timeRef).append('\n');
        }
        if (exact != null) {
            timeBlock.append("上次可靠公历日期：").append(exact).append(' ').append(StoryDate.formatDayOfWeekCn(exact.dayOfWeek())).append('\n');
        }
        blocks.add(new BlockSpec("时间与篇幅参照", 2, timeBlock.toString().strip(), true));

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
        if (StringUtils.isNotBlank(story.getOutline())) {
            blocks.add(new BlockSpec("故事概述", 4, "【作者故事概述原文】\n" + story.getOutline().strip(), outlineBlock.isEmpty()));
        }

        StringBuilder base = new StringBuilder("类型：").append(StringUtils.defaultString(story.getTheme()))
                .append("。格调：").append(StringUtils.defaultString(story.getStyle()))
                .append("。语气：").append(StringUtils.defaultString(story.getTone())).append("。\n");
        if (StringUtils.isNotBlank(story.getPerspective())) {
            base.append("视角：").append(story.getPerspective().strip()).append("\n");
        }
        if (StringUtils.isNotBlank(story.getWorldSetting())) {
            base.append("【世界观原文】\n").append(story.getWorldSetting().strip()).append("\n");
        }
        if (StringUtils.isNotBlank(story.getProtagonist())) {
            base.append("【主角原文】\n").append(story.getProtagonist().strip()).append("\n");
        }
        String relevantCast = selectRelevantCharacterEntries(story.getCharacterProfiles(),
                StringUtils.defaultString(outlineWindow) + "\n" + StringUtils.defaultString(outlineHint) + "\n"
                        + StringUtils.defaultString(recentText(history, startChapter, 3)), 1800);
        blocks.add(new BlockSpec("风格世界与主角", 2, base.toString().strip(), true));
        if (StringUtils.isNotBlank(relevantCast)) {
            blocks.add(new BlockSpec("相关人物", 3, "【相关人物档案原文】\n" + relevantCast, false));
        }

        String progressText = renderProgressProjection(history, startChapter,
                StringUtils.defaultString(outlineWindow) + "\n" + StringUtils.defaultString(outlineHint)
                        + "\n" + StringUtils.defaultString(story.getOutline()), 4200);
        blocks.add(new BlockSpec("已经写过的重要经历", 3, progressText, false));

        String reminders = reminderBlock(history, story, startChapter, outlineWindow, 1800);
        blocks.add(new BlockSpec("相关人物处境与历史提醒", 4, reminders, false));

        String recent = recentReviewBlock(history, startChapter, 3600, prevTail);
        blocks.add(new BlockSpec("近期各幕回顾与实际篇幅", 2, recent, false));

        blocks.add(new BlockSpec("排戏任务", 1, planTaskInstruction(story), true));
        return packBlocks(budget, blocks, "小幕排戏输入", startChapter,
                dynamicContext.getUsedPromptMap(), "mini-arc-plan-第" + startChapter + "章:");
    }

    private static String planTaskInstruction(StoryContextEntity story) {
        return """
                翻看大纲和已经写过的故事，想想接下来一段经历里，哪些变化值得读者亲历，哪些过程可以顺带交代。选出眼下最值得写的一幕，告诉写手大致从何时写起和你想写出什么，具体写法留给他。
                要求：
                - 不排逐章戏，不预写场景清单、胜负或章节数；一幕是一段连贯经历。
                - 优先承接已经写过的重要结果与当前相关的大纲方向，不重复已经亲历过的关键第一次。
                - 章号、年份与大纲段对应关系只作参照；以实写进展和原话为准。
                - 确实拿不准、需要核实的关键往事，可在 queries 写少量短查询（具体人物+具体条件或原话主题）；不需要核实就留空。
                只输出 JSON：
                {"when":"大致从何时写起与大致时间跨度意图","conception":"给写手的眼前构想（一段完整叙述）","queries":[],"outlineRef":"关联的大纲原文短句或段引用"}
                """;
    }

    /** 执行排戏调用（CHAPTER_PLAN 路由），失败重试一次，不做 deterministicArc 兜底。 */
    public ArcIdea planArc(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                           String prompt, int startChapter, String outlineRefHint) {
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
                    return new ArcIdea(StringUtils.trimToEmpty(out.getWhen()),
                            out.getConception().strip(), List.copyOf(queries), ref);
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
     * 组合成带编号候选；有候选或查询时调用一次选材模型，可修正构想前提。命中为空不补满。
     */
    public MaterialSelection selectMaterials(ArmoryCommandEntity command,
                                             DefaultArmoryFactory.DynamicContext dynamicContext,
                                             List<ChapterSummaryEntity> history,
                                             HistoryManuscriptLookupService lookup,
                                             ArcIdea idea, int startChapter,
                                             List<BibleFact> activeFacts, AuthorBible bible) {
        String contextText = StringUtils.defaultString(idea.conception()) + "\n" + String.join("\n", idea.queries());
        List<Candidate> candidates = new ArrayList<>();
        if (memoryEnabled() && lookup != null && dynamicContext.getStoryDir() != null) {
            candidates = collectCandidates(history, lookup, idea, contextText);
        }
        List<BibleFact> factPool = selectRelevantFacts(activeFacts, contextText, 6000);
        String brief = lastBrief(history);
        // 开篇筛掉的段落只在后续相关时交给选材核对，不能由程序直接送入正文。
        if (bible != null && history != null && !history.isEmpty()) {
            for (BibleUnit unit : bible.allUnits()) {
                if (bible.visibleIds().contains(unit.id())) continue;
                double score = lexicalOverlap(unit.text(), contextText);
                if (score <= 0) continue;
                candidates.add(new Candidate("C" + (candidates.size() + 1), "AUTHOR", null,
                        "作者未公开资料，仅在已有实写证实时选入", unit.text(), score, null));
            }
        }
        if (candidates.isEmpty() && idea.queries().isEmpty()) {
            return new MaterialSelection(List.of(), factPool, idea.conception(), idea.when(), false);
        }
        if (llmInvokeService == null || command.getStoryVO() == null && storyProperties == null) {
            return programSelection(candidates, factPool, idea);
        }
        StoryVO storyVO = command.getStoryVO() != null ? command.getStoryVO() : storyProperties.toStoryVO();
        String timeLabel = MiniArcClock.latestTimeDisplay(history);
        String prefix = buildSelectionPrompt(idea, brief, timeLabel);
        int remaining = planInputBudget() - prefix.length();
        Map<String, BibleFact> factByRef = new LinkedHashMap<>();
        StringBuilder materials = new StringBuilder();
        for (BibleFact f : factPool) {
            String ref = "B" + (factByRef.size() + 1);
            String line = "[" + ref + "] " + f.getKey() + "（" + StringUtils.defaultIfBlank(f.getCategory(), "OTHER")
                    + "）：" + f.getValue() + (f.getChapterNo() == null ? "" : "（第" + f.getChapterNo() + "章）") + "\n";
            if (line.length() > remaining) continue;
            factByRef.put(ref, f);
            materials.append(line);
            remaining -= line.length();
        }
        List<Candidate> admittedCandidates = admitCandidatesByScore(candidates, remaining);
        if (admittedCandidates.isEmpty() && factByRef.isEmpty()) {
            return new MaterialSelection(List.of(), List.of(), idea.conception(), idea.when(), false);
        }
        for (Candidate c : admittedCandidates) materials.append(candidateLine(c));
        String prompt = prefix + materials;
        PromptContext ctx = PromptContext.builder()
                .theme(command.getStoryContextEntity().getTheme())
                .style(command.getStoryContextEntity().getStyle())
                .chapterNo(startChapter).miniArcMode(true).skipDynamicReferences(true).build();
        String label = "mini-arc-select-第" + startChapter + "章";
        StoryContextEntity story = command.getStoryContextEntity();
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                String raw = llmInvokeService.invokeWithScene(storyVO, PromptScene.CHAPTER_PLAN, ctx,
                        prompt, dynamicContext.getUsedPromptMap(), ModelScene.CHAPTER_PLAN, label, null);
                SelectionOutput out = JsonParseFallback.parseComplete(raw, MiniArcPlannerService::readSelection);
                if (out != null) {
                    List<Candidate> chosenPassages = resolveChosenCandidates(out.getEvidenceIds(), admittedCandidates);
                    List<BibleFact> chosenFacts = resolveChosenFacts(out.getFactRefs(), factByRef);
                    String finalConception = StringUtils.isNotBlank(out.getRevisedConception())
                            ? out.getRevisedConception().strip() : idea.conception();
                    String finalWhen = StringUtils.isNotBlank(out.getRevisedWhen())
                            ? out.getRevisedWhen().strip() : idea.when();
                    return new MaterialSelection(chosenPassages, chosenFacts, finalConception, finalWhen, true);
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
        log.warn("小幕选材两次解析失败，回退程序按相关度直选候选，chapterNo={}", startChapter);
        return programSelection(admittedCandidates, List.copyOf(factByRef.values()), idea);
    }

    private static SelectionOutput readSelection(String raw) {
        try {
            return JSON.readValue(raw, SelectionOutput.class);
        } catch (Exception invalid) {
            return null;
        }
    }

    private MaterialSelection programSelection(List<Candidate> candidates, List<BibleFact> factPool, ArcIdea idea) {
        List<Candidate> direct = candidates.stream()
                .filter(c -> c.passage() != null && lexicalOverlap(c.text(), idea.conception()) > 0)
                .toList();
        return new MaterialSelection(direct, selectRelevantFacts(factPool, idea.conception(), 1200),
                idea.conception(), idea.when(), false);
    }

    private static String candidateLine(Candidate c) {
        return "[" + c.id() + "]（" + c.sourceLabel() + "）\n" + c.text() + "\n\n";
    }

    private static String buildSelectionPrompt(ArcIdea idea, String lastBrief, String timeLabel) {
        StringBuilder sb = new StringBuilder();
        sb.append("挑出本幕必要的材料 C 与现状 B，可空选。作者未公开资料只在已写故事证实时选入。\n")
                .append("若旧事或时间与构想冲突，返回修正后的完整构想或时间，否则留空。\n")
                .append("只输出 JSON：{\"evidenceIds\":[\"C1\"],\"factRefs\":[\"B1\"],\"revisedConception\":null,\"revisedWhen\":null}\n\n")
                .append("【初步构想】\n").append(idea.conception()).append("\n");
        if (StringUtils.isNotBlank(idea.when())) {
            sb.append("【构想时间意图】").append(idea.when()).append("\n");
        }
        if (StringUtils.isNotBlank(lastBrief)) {
            sb.append("【上一幕落点】").append(lastBrief).append("\n");
        }
        if (StringUtils.isNotBlank(timeLabel)) {
            sb.append("【当前实际时间参照】").append(timeLabel).append("\n");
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
                                              ArcIdea idea, String contextText) {
        List<Candidate> raw = new ArrayList<>();
        Map<String, HistoryManuscriptLookupService.Passage> passageDedup = new LinkedHashMap<>();

        // 1. 已知实写进展出处直取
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
            for (var changes : byFact.values()) {
                ArcFactChange first = changes.get(0);
                ArcFactChange last = changes.get(changes.size() - 1);
                double rel = lexicalOverlap(first.getKey() + " " + StringUtils.defaultString(first.getValue())
                        + " " + StringUtils.defaultString(last.getEvidence()), contextText);
                if (rel <= 0) {
                    continue;
                }
                StringBuilder desc = new StringBuilder("历史事项「").append(first.getKey()).append("」最新记录：");
                if ("END".equalsIgnoreCase(last.getOperation())) {
                    desc.append("已结束");
                } else {
                    desc.append("当时记为「").append(last.getValue()).append("」");
                }
                desc.append("。");
                raw.add(new Candidate("", "FACT_HISTORY", last.getChapterNo(),
                        "事项演变及最新结果（注意区分已结清与仍有效）", desc.toString(), 4.0 + rel * 3, null));
                if (first.getChapterNo() != null) {
                    var p = lookup.sourceWindow(first.getChapterNo(), first.getEndChapterNo(),
                            first.getParagraphStart(), first.getParagraphEnd(), first.getEvidence());
                    if (p != null) passageDedup.putIfAbsent(p.sourceKey(), p);
                }
                if (last != first && last.getChapterNo() != null && StringUtils.isNotBlank(last.getEvidence())) {
                    var p = lookup.sourceWindow(last.getChapterNo(), last.getEndChapterNo(),
                            last.getParagraphStart(), last.getParagraphEnd(), last.getEvidence());
                    if (p != null) passageDedup.putIfAbsent(p.sourceKey(), p);
                }
            }
        }

        // 3. 按构想与短查询做原稿窗口检索（同一章不同段均可入选）
        Set<String> directSources = Set.copyOf(passageDedup.keySet());
        List<String> queries = new ArrayList<>(idea.queries());
        for (String clause : idea.conception().split("[，,；;。\\n]")) {
            if (clause.strip().length() >= 6 && queries.size() < 12) {
                queries.add(clause.strip());
            }
        }
        if (queries.isEmpty()) {
            queries.add(idea.conception());
        }
        Set<Integer> preferredChapters = new LinkedHashSet<>();
        for (Candidate c : raw) {
            if (c.chapterNo() != null) preferredChapters.add(c.chapterNo());
        }
        for (String q : queries) {
            var found = lookup.search(q, 24, 9000, preferredChapters.isEmpty() ? null : preferredChapters);
            for (var pass : found) {
                passageDedup.putIfAbsent(pass.sourceKey(), pass);
            }
        }
        for (var pass : passageDedup.values()) {
            double rel = lexicalOverlap(pass.text(), contextText);
            if (rel < 1 && !directSources.contains(pass.sourceKey())) {
                continue;
            }
            String range = pass.chapterNo() == pass.endChapterNo() ? String.valueOf(pass.chapterNo())
                    : pass.chapterNo() + "至" + pass.endChapterNo();
            raw.add(new Candidate("", "ORIGINAL", pass.chapterNo(),
                    "此前正文原文 · 第" + range + "章", pass.text(), pass.score() + rel, pass));
        }

        raw.sort(Comparator.comparingDouble(Candidate::score).reversed());
        List<Candidate> numbered = new ArrayList<>();
        for (Candidate c : raw) {
            numbered.add(new Candidate("C" + (numbered.size() + 1), c.kind(), c.chapterNo(),
                    c.sourceLabel(), c.text(), c.score(), c.passage()));
        }
        return numbered;
    }

    private static List<Candidate> admitCandidatesByScore(List<Candidate> candidates, int budget) {
        List<Candidate> sorted = new ArrayList<>(candidates);
        sorted.sort(Comparator.comparingDouble(Candidate::score).reversed());
        List<Candidate> admitted = new ArrayList<>();
        int used = 0;
        for (Candidate c : sorted) {
            int len = candidateLine(c).length();
            if (used + len > budget) {
                continue;
            }
            // 若新候选完全包含于已入选原文窗口中则跳过（写手与选材均不重复收同一原话）
            if (c.passage() != null && admitted.stream().anyMatch(a -> a.passage() != null
                    && a.passage().covers(c.passage()))) {
                continue;
            }
            admitted.add(c);
            used += len;
        }
        // 保持编号顺序呈现给模型
        admitted.sort(Comparator.comparingInt(c -> Integer.parseInt(c.id().substring(1))));
        return admitted;
    }

    // ==================== 正文材料装配 ====================

    /** 篇幅仅作软参考。输出 token 上限不代表整理模型的输入容量。 */
    public long softArcWordCount(ArmoryCommandEntity command, int maxDeliverable) {
        StoryVO storyVO = command.getStoryVO() != null ? command.getStoryVO()
                : (storyProperties != null ? storyProperties.toStoryVO() : null);
        Long perChapter = storyVO != null && storyVO.getDefaults() != null ? storyVO.getDefaults().getTotalCount() : null;
        long target = (perChapter != null && perChapter > 0 ? perChapter : 2000L) * Math.max(1, maxDeliverable);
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

    /** 组装整幕写手提示词：只交最终构想、筛后作者底稿原文、选中事实与原话、当前实际时间与上幕尾文。 */
    public String buildWriterPrompt(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                                    List<ChapterSummaryEntity> history, int startChapter, int maxDeliverable,
                                    AuthorBible bible, MaterialSelection selection, String prevTail) {
        StoryContextEntity story = command.getStoryContextEntity();
        int budget = writerInputBudget();
        List<BlockSpec> blocks = new ArrayList<>();

        StringBuilder style = new StringBuilder("类型：").append(StringUtils.defaultString(story.getTheme()))
                .append("。格调：").append(StringUtils.defaultString(story.getStyle()))
                .append("。语气：").append(StringUtils.defaultString(story.getTone())).append("。");
        if (StringUtils.isNotBlank(story.getPerspective())) {
            style.append(" 叙述视角：").append(story.getPerspective().strip()).append("。");
        }
        if (StringUtils.isNotBlank(dynamicContext.getCreativeNotes())) {
            style.append("\n").append(CreativeNotes.block(dynamicContext.getCreativeNotes()).strip());
        }
        String guidance = StoryAuthoringService.renderGuidance(story, startChapter, startChapter, false).strip();
        if (StringUtils.isNotBlank(guidance)) {
            style.append("\n").append(guidance);
        }
        blocks.add(new BlockSpec("风格视角与作者生效要求", 1, style.toString().strip(), true));

        // 构想上下文中涉及的人物（供筛选角色档案与设计卡）
        StringBuilder focusText = new StringBuilder(StringUtils.defaultString(selection.finalConception()));
        for (BibleFact f : selection.selectedFacts()) {
            focusText.append(' ').append(StringUtils.defaultString(f.getKey())).append(' ').append(StringUtils.defaultString(f.getValue()));
        }
        for (Candidate c : selection.selectedPassages()) {
            focusText.append(' ').append(c.text());
        }

        StringBuilder base = new StringBuilder();
        List<BibleUnit> visible = bible.visibleUnits();
        for (BibleUnit u : visible) {
            if (!"CHARACTER".equals(u.kind())) {
                base.append(u.text()).append('\n');
            }
        }
        blocks.add(new BlockSpec("世界与主角原文", 1, base.toString().strip(), true));
        Set<String> relevantNames = new LinkedHashSet<>();
        for (BibleUnit u : visible) {
            if ("CHARACTER".equals(u.kind()) && characterRelevant(u, focusText.toString())) {
                blocks.add(new BlockSpec("相关人物", 2, "【相关人物原文】" + u.text(), false));
                relevantNames.add(u.name());
            }
        }
        if (story.getCharacterDecisionProfiles() != null && story.getCharacterDecisionProfiles().profiles() != null) {
            for (var profile : story.getCharacterDecisionProfiles().profiles()) {
                if (profile != null && profile.displayName() != null
                        && focusText.toString().contains(profile.displayName())) {
                    relevantNames.add(profile.displayName());
                }
            }
        }
        if (CharacterDepthSettings.applies(story) && !relevantNames.isEmpty()) {
            String cards = new CharacterContextAssembler().assembleCompactForWriter(
                    story, relevantNames, startChapter, history).text();
            if (StringUtils.isNotBlank(cards)) {
                blocks.add(new BlockSpec("出场人物底色", 3, cards.strip(), false));
            }
        }

        StringBuilder ideaBlock = new StringBuilder("【眼前构想】\n").append(selection.finalConception());
        if (StringUtils.isNotBlank(selection.finalWhen())) {
            ideaBlock.append("\n【大致时间意图】").append(selection.finalWhen())
                    .append("（这是排戏的时间方向，正文可随情节自然伸缩；未写到的时刻不算已经发生）");
        }
        long softWords = softArcWordCount(command, maxDeliverable);
        ideaBlock.append("\n参考篇幅约 ").append(softWords)
                .append(" 字左右（软参考，顺着情节详略自然展开与收笔，不必凑字）。");
        blocks.add(new BlockSpec("最终构想", 1, ideaBlock.toString(), true));

        List<BibleFact> facts = nonInitialFacts(selection.selectedFacts());
        if (!facts.isEmpty()) {
            blocks.add(new BlockSpec("相关人物现状与有效约定",
                    2, DynamicBible.render(facts, 2600).strip(), false));
        }

        Set<String> includedKeys = new HashSet<>();
        for (Candidate c : selection.selectedPassages()) {
            String norm = c.text().strip().replaceAll("\\s+", "");
            if (!includedKeys.add(norm)) {
                continue;
            }
            if (StringUtils.isNotBlank(prevTail) && prevTail.contains(c.text().strip())) {
                continue;
            }
            if (c.passage() != null && selection.selectedPassages().stream().anyMatch(other -> other != c
                    && other.passage() != null
                    && other.passage().covers(c.passage()))) {
                continue;
            }
            String label = c.passage() != null ? c.sourceLabel()
                    : "AUTHOR".equals(c.kind()) ? "本幕相关作者原文" : "历史事项整理";
            blocks.add(new BlockSpec(label, 2, "【" + label + "】\n" + c.text().strip(), false));
        }

        StringBuilder state = new StringBuilder();
        String latestTime = MiniArcClock.latestTimeDisplay(history);
        if (StringUtils.isNotBlank(latestTime)) {
            state.append("上次故事落点时间：").append(latestTime).append('\n');
        }
        if (StringUtils.isNotBlank(prevTail) && startChapter > 1) {
            state.append("【上一章实际结尾（只用于承接，不要复述或另起开头）】\n")
                    .append(StringUtils.right(prevTail.strip(), 900));
        }
        blocks.add(new BlockSpec("当前实际时间与上幕结尾", 2, state.toString().strip(), true));

        blocks.add(new BlockSpec("写作任务", 1, """
                结合眼前处境和构想写出一段连贯的小说，场景、台词、详略与收笔由你决定。
                叙述用语贴合本书的时代、题材与视角，人物措辞与内心取自其经历与已知信息；对白使用中文引号。
                直接输出连续小说正文（纯文本，自然段之间换行），不要写标题或“第X章”，不要用 Markdown，不要输出 JSON 或解释说明。
                """, true));
        return packBlocks(budget, blocks, "小幕正文材料", startChapter,
                dynamicContext.getUsedPromptMap(), "mini-arc-write-第" + startChapter + "章:");
    }

    private static boolean characterRelevant(BibleUnit unit, String focusText) {
        if (unit.name() != null && unit.name().length() >= 2 && focusText.contains(unit.name())) {
            return true;
        }
        // 无明确名字栏时取句首 2-3 字称呼匹配
        String head = unit.text().replaceAll("^[^\\p{IsHan}]+", "");
        for (int len : new int[]{3, 2}) {
            if (head.length() >= len && focusText.contains(head.substring(0, len))) {
                return true;
            }
        }
        return false;
    }

    // ==================== 进展、近期回顾与提前提醒 ====================

    /** 从已提交幕末记录构建稀疏实写进展投影：按相关性与重要出处选入，同内容只展示一次，不按最后 N 条截断。 */
    static String renderProgressProjection(List<ChapterSummaryEntity> history, int startChapter,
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
                if (!seen.add((ref + "|" + result).replaceAll("\\s+", ""))) continue;
                int ch = progress.getChapterNo() == null ? s.getChapterNo() : progress.getChapterNo();
                String line = "- 第" + ch + "章 " + ref + "｜实际结果：" + result;
                if (StringUtils.isNotBlank(progress.getEvidence()) && progress.getEvidence().length() <= 100) {
                    line += "｜原话：" + progress.getEvidence();
                }
                entries.add(new Entry(ch, line, lexicalOverlap(ref + " " + result, outlineContext)));
            }
        }
        // 新式回顾只替代它覆盖的那些章节，旧章节继续参与同一次相关性选择。
        for (var s : history) {
            if (s == null || s.getChapterNo() == null || covered.contains(s.getChapterNo())
                    || StringUtils.isBlank(s.getSummary())) continue;
            double score = lexicalOverlap(s.getSummary(), outlineContext);
            if (score > 0) entries.add(new Entry(s.getChapterNo(), "- 第" + s.getChapterNo()
                    + "章旧摘要：" + s.getSummary().strip(), score));
        }
        entries.sort(Comparator.comparingDouble(Entry::score).reversed().thenComparingInt(Entry::chapter));
        StringBuilder sb = new StringBuilder("【已经写过的相关重要经历】");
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

    static String recentReviewBlock(List<ChapterSummaryEntity> history, int startChapter, int maxChars, String prevTail) {
        if (history == null || history.isEmpty()) {
            return StringUtils.isBlank(prevTail) ? "" : "【上一章实际结尾】\n" + StringUtils.right(prevTail, 600);
        }
        List<ChapterSummaryEntity> ordered = history.stream()
                .filter(s -> s != null && s.getChapterNo() != null && s.getChapterNo() < startChapter)
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo)).toList();
        List<ReviewEntry> reviews = new ArrayList<>();
        for (ChapterSummaryEntity s : ordered) {
            if (s.getArcReview() != null) {
                int start = s.getArcReview().getStartChapter() != null ? s.getArcReview().getStartChapter() : s.getChapterNo();
                long words = wordCountInRange(ordered, start, s.getChapterNo());
                String brief = StringUtils.defaultIfBlank(s.getArcReview().getBrief(), s.getSummary());
                String time = s.getTimePoint() != null ? s.getTimePoint()
                        : (s.getStoryClock() != null ? s.getStoryClock().getDisplayTime() : null);
                reviews.add(new ReviewEntry(start, s.getChapterNo(), StringUtils.trimToEmpty(brief), words, time));
            }
        }
        // 新式记录之前的旧摘要：按旧 ArcStart 段或近章拼回近幕回顾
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
                    String brief = slice.stream().map(s -> StringUtils.trimToEmpty(s.getSummary()))
                            .filter(StringUtils::isNotBlank).reduce((a, b) -> a + "；" + b).orElse("");
                    reviews.add(new ReviewEntry(groupStart, groupEnd, brief, words,
                            slice.get(slice.size() - 1).getTimePoint()));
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
                String brief = startSummary != null && StringUtils.isNotBlank(startSummary.getArcStart().getGoal())
                        ? "目标「" + startSummary.getArcStart().getGoal() + "」中：" : "";
                String joined = slice.stream().map(s -> StringUtils.trimToEmpty(s.getSummary()))
                        .filter(StringUtils::isNotBlank).reduce((a, b) -> a + "；" + b).orElse("");
                reviews.add(new ReviewEntry(startNo, end, brief + StringUtils.left(joined, 320), words,
                        slice.isEmpty() ? null : slice.get(slice.size() - 1).getTimePoint()));
                end = startNo - 1;
            }
        }

        // 优先上一幕，再向前取不同经历直到可用空间用尽；相邻同一记录内的完全重复复述不重复写
        reviews.sort(Comparator.comparingInt(ReviewEntry::start).reversed());
        List<ReviewEntry> picked = new ArrayList<>();
        int used = 0;
        String prevBriefNorm = null;
        for (ReviewEntry r : reviews) {
            String norm = r.brief().replaceAll("\\s+", "");
            String brief = r.brief();
            if (prevBriefNorm != null && prevBriefNorm.equals(norm)) {
                continue; // 完全相同的重复复述折叠一次，但保留不同幕的相似经历记录
            }
            String line = formatReviewLine(r);
            if (used + line.length() > maxChars && !picked.isEmpty()) {
                continue;
            }
            picked.add(r);
            used += line.length();
            prevBriefNorm = norm;
        }
        picked.sort(Comparator.comparingInt(ReviewEntry::start));
        StringBuilder sb = new StringBuilder("【近期各幕实际回顾（附实写篇幅与落点；相似经历重复出现属已写事实）】\n");
        for (ReviewEntry r : picked) {
            sb.append(formatReviewLine(r)).append('\n');
        }
        if (StringUtils.isNotBlank(prevTail) && startChapter > 1) {
            sb.append("上一章实际结尾：").append(StringUtils.right(prevTail.strip(), 500)).append('\n');
        }
        return sb.toString().strip();
    }

    private static String formatReviewLine(ReviewEntry r) {
        String range = r.start() == r.end() ? "第" + r.start() + "章" : "第" + r.start() + "-" + r.end() + "章";
        StringBuilder line = new StringBuilder("- ").append(range)
                .append("（实际约 ").append(r.words()).append(" 字");
        if (StringUtils.isNotBlank(r.time())) {
            line.append("，停在 ").append(r.time());
        }
        line.append("）：").append(r.brief());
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

    private static String reminderBlock(List<ChapterSummaryEntity> history, StoryContextEntity story,
                                        int startChapter, String outlineContext, int maxChars) {
        List<BibleFact> facts = DynamicBible.currentFacts(history, startChapter, story);
        String selected = DynamicBible.render(selectRelevantFacts(facts, outlineContext, maxChars), maxChars);
        // 已结束事项仅在相关时提醒。
        Map<String, ArcFactChange> latestByKey = new LinkedHashMap<>();
        if (history != null) {
            for (ChapterSummaryEntity s : history) {
                if (s == null || s.getFactChanges() == null) continue;
                for (ArcFactChange ch : s.getFactChanges()) {
                    if (ch != null && StringUtils.isNotBlank(ch.getKey())) {
                        String id = StringUtils.isNotBlank(ch.getFactId()) ? "F:" + ch.getFactId()
                                : "K:" + DynamicBible.factKey(ch.getKey(), ch.getCategory());
                        latestByKey.put(id, ch);
                    }
                }
            }
        }
        StringBuilder ended = new StringBuilder();
        int used = 0;
        List<ArcFactChange> endedItems = new ArrayList<>(latestByKey.values()).stream()
                .filter(c -> "END".equalsIgnoreCase(c.getOperation()))
                .sorted(Comparator.comparing(c -> c.getChapterNo() == null ? 0 : c.getChapterNo(), Comparator.reverseOrder()))
                .toList();
        for (ArcFactChange c : endedItems) {
            double rel = lexicalOverlap(c.getKey() + " " + StringUtils.defaultString(c.getEvidence()), outlineContext);
            if (rel <= 0) continue;
            String line = "- [已结清/退出] " + c.getKey()
                    + (c.getChapterNo() != null ? "（第" + c.getChapterNo() + "章）" : "")
                    + (StringUtils.isNotBlank(c.getEvidence()) ? "：" + StringUtils.abbreviate(c.getEvidence(), 50) : "") + "\n";
            if (selected.length() + used + line.length() > maxChars) continue;
            ended.append(line);
            used += line.length();
        }
        StringBuilder sb = new StringBuilder();
        if (StringUtils.isNotBlank(selected)) {
            sb.append(selected).append('\n');
        }
        if (ended.length() > 0) {
            sb.append("【已了结的相关旧事（不要当成仍欠义务重做）】\n").append(ended);
        }
        return sb.toString().strip();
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

    private static String selectRelevantCharacterEntries(String characterProfiles, String context, int maxChars) {
        List<String> entries = splitCharacterEntries(characterProfiles);
        if (entries.isEmpty()) return "";
        List<String> matched = new ArrayList<>();
        for (String e : entries) {
            String name = characterNameOf(e);
            if ((name != null && name.length() >= 2 && context.contains(name)) || characterRelevant(
                    new BibleUnit("", "CHARACTER", name, e, 0), context)) {
                matched.add(e);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String e : matched) {
            if (sb.length() + e.length() > maxChars) continue;
            sb.append(e).append('\n');
        }
        return sb.toString().strip();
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
        var alignment = StoryPacing.align(parsed, startChapter, history);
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

    static String outlineWindowText(StoryContextEntity story, List<ChapterSummaryEntity> history,
                                    int startChapter, int maxDeliverable) {
        if (story == null || StringUtils.isBlank(story.getChapterGoal())) return "";
        int end = startChapter + Math.max(1, maxDeliverable) - 1;
        var parsed = OutlineSegmentParser.parse(story.getChapterGoal());
        var alignment = StoryPacing.align(parsed, startChapter, history);
        return ChapterGoalWindowPolicy.window(story.getChapterGoal(), startChapter, end, alignment);
    }

    public static String outlineSegmentRef(StoryContextEntity story, int startChapter) {
        if (story == null || StringUtils.isBlank(story.getChapterGoal())) return "";
        var outline = OutlineSegmentParser.parse(story.getChapterGoal());
        var seg = outline.segmentFor(startChapter);
        return seg != null ? "第" + seg.startChapter() + "-" + seg.endChapter() + "章" : "";
    }

    private static String recentText(List<ChapterSummaryEntity> history, int startChapter, int count) {
        if (history == null) return "";
        return history.stream().filter(s -> s != null && s.getSummary() != null && s.getChapterNo() != null)
                .filter(s -> s.getChapterNo() < startChapter)
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo).reversed())
                .limit(count).map(ChapterSummaryEntity::getSummary)
                .reduce((a, b) -> b + "\n" + a).orElse("");
    }

    private static String lastBrief(List<ChapterSummaryEntity> history) {
        if (history == null || history.isEmpty()) return "";
        for (int i = history.size() - 1; i >= 0; i--) {
            ChapterSummaryEntity s = history.get(i);
            if (s.getArcReview() != null && StringUtils.isNotBlank(s.getArcReview().getBrief())) {
                return s.getArcReview().getBrief();
            }
            if (StringUtils.isNotBlank(s.getSummary())) {
                return s.getSummary();
            }
        }
        return "";
    }

    // ==================== 预算装配 ====================

    private int planInputBudget() {
        int base = promptBudgetProperties != null ? promptBudgetProperties.getPlanPrefixChars() : 20000;
        return base > 0 ? base : Integer.MAX_VALUE;
    }

    private int writerInputBudget() {
        int base = promptBudgetProperties != null ? promptBudgetProperties.getTotalPrefixChars() : 18000;
        return base > 0 ? base : Integer.MAX_VALUE;
    }

    /** 按优先级整块准入，保留原显示顺序；必要核心材料超限时明确指出材料名而不静默截残。 */
    private static String packBlocks(int budget, List<BlockSpec> blocks, String scene, int scopeNo,
                                     Map<String, String> usedPromptMap, String promptMapPrefix) {
        List<BlockSpec> present = new ArrayList<>();
        Set<String> labels = new LinkedHashSet<>();
        for (BlockSpec b : blocks) {
            if (b.content() == null || b.content().isBlank()) continue;
            String label = b.label();
            int suffix = 2;
            while (!labels.add(label)) {
                label = b.label() + "-" + (suffix++);
            }
            present.add(new BlockSpec(label, b.priority(), b.content(), b.essential()));
        }
        // 每块含两个分隔换行，第一块除外。给必选材料留足空间再选其余内容。
        int essentialTotal = present.stream().filter(BlockSpec::essential)
                .mapToInt(b -> b.content().length() + 2).sum() - 2;
        if (essentialTotal > budget) {
            String names = present.stream().filter(BlockSpec::essential)
                    .map(b -> b.label() + "(" + b.content().length() + "字)")
                    .reduce((a, b) -> a + "、" + b).orElse("");
            throw new AppException(ResponseCode.UN_ERROR.getCode(),
                    scene + "必要输入本身超出模型可用输入预算（" + essentialTotal + " > " + budget + " 字）：" + names
                            + "。请先精简上述材料，本次未截残或提交生成。");
        }
        Set<String> admitted = new LinkedHashSet<>();
        int used = essentialTotal;
        for (BlockSpec b : present.stream().sorted(Comparator.comparingInt(BlockSpec::priority)).toList()) {
            int cost = b.content().length() + 2;
            if (!b.essential() && used + cost > budget) continue;
            admitted.add(b.label());
            if (!b.essential()) used += cost;
        }
        StringBuilder sb = new StringBuilder();
        StringBuilder stats = new StringBuilder();
        for (BlockSpec b : present) {
            boolean in = admitted.contains(b.label());
            stats.append(b.label()).append('=').append(in ? b.content().length() : 0).append(' ');
            if (!in) continue;
            if (!sb.isEmpty()) sb.append("\n\n");
            sb.append(b.content());
        }
        log.info("{} 第{}章各块字符：{} 合计={}/{}", scene, scopeNo, stats.toString().strip(), sb.length(), budget);
        if (usedPromptMap != null) {
            usedPromptMap.put(promptMapPrefix + "blocks-chars", stats.toString().strip());
        }
        return sb.toString();
    }
}
