package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.config.PromptBudgetProperties;
import cn.novel.yonren.domain.novel.config.StoryMemoryProperties;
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
import cn.novel.yonren.domain.novel.service.armory.character.CharacterProfilePlanningService;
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
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.json.JsonMapper;
import jakarta.annotation.Resource;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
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
    private StoryMemoryProperties storyMemoryProperties;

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
        @JsonDeserialize(contentUsing = QueryTextDeserializer.class)
        private List<String> queries;
    }

    // 兼容两种实际出现过的对象写法。无法还原时让整份排戏按原逻辑重试。
    private static final class QueryTextDeserializer extends JsonDeserializer<String> {
        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.isExpectedStartObjectToken()) {
                return context.readValue(parser, String.class);
            }
            JsonNode item = context.readTree(parser);
            if (item.size() == 1 && !item.has("character") && !item.has("item") && !item.has("purpose")) {
                String subject = item.fieldNames().next();
                String question = item.get(subject).textValue();
                if (StringUtils.isNoneBlank(subject, question)) return subject + " " + question;
            } else if (item.size() == 3) {
                String subject = item.path("character").textValue();
                String question = item.path("item").textValue();
                String purpose = item.path("purpose").textValue();
                if (StringUtils.isNoneBlank(subject, question, purpose)) {
                    return String.join(" ", subject, question, purpose);
                }
            }
            return context.reportInputMismatch(String.class, "无法还原排戏查询项");
        }
    }

    public record ArcIdea(String when, String conception, List<String> queries) {
    }

    public record Candidate(String id, String kind, Integer chapterNo, String sourceLabel,
                            String text, double score, HistoryManuscriptLookupService.Passage passage,
                            @com.fasterxml.jackson.annotation.JsonIgnore boolean vectorOnly) {
        public Candidate(String id, String kind, Integer chapterNo, String sourceLabel,
                         String text, double score, HistoryManuscriptLookupService.Passage passage) {
            this(id, kind, chapterNo, sourceLabel, text, score, passage, false);
        }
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

    private record ReviewEntry(int start, String line) {
    }

    private static final String RECENT_LENGTH = "近期各幕篇幅与章名";
    private static final int RECENT_ARCS_TO_SHOW = 3;
    private record RecentReviews(String full, String latest, List<String> newestFirst) {
        static final RecentReviews EMPTY = new RecentReviews("", "", List.of());
        static final String HEADER = "【" + RECENT_LENGTH + "】\n";

        String display(int room, boolean latestOnly) {
            List<String> lines = new ArrayList<>();
            int used = HEADER.length();
            for (String line : newestFirst) {
                if (used + line.length() > room) break;
                lines.add(line);
                if (latestOnly) break;
                used += line.length() + 1;
            }
            Collections.reverse(lines);
            return lines.isEmpty() ? "" : HEADER + String.join("\n", lines);
        }
    }
    private enum PlanHistory { OPENING, WITH_LENGTH, WITHOUT_LENGTH }

    record PrevArcBounds(int startChapter, int endChapter, String result, List<ArcFactChange> changes) {
        boolean hasResult() {
            return StringUtils.isNotBlank(result);
        }
    }

    private record ParaKey(int chapterNo, int paragraphNo) implements Comparable<ParaKey> {
        @Override
        public int compareTo(ParaKey other) {
            int c = Integer.compare(this.chapterNo, other.chapterNo);
            return c != 0 ? c : Integer.compare(this.paragraphNo, other.paragraphNo);
        }
    }

    private record PackResult(List<BlockSpec> present, Map<String, String> admitted, int renderedLength) {
        PackResult(List<BlockSpec> present, Map<String, String> admitted) {
            this(present, admitted, admitted.values().stream().mapToInt(String::length).sum()
                    + 2 * Math.max(0, admitted.size() - 1));
        }

        // 仅用原样交付的实写材料判重。章名、作者设定或后段目标同句，均不能证明已经发生。
        java.util.stream.Stream<String> planEvidence() {
            return admitted.entrySet().stream().filter(e -> switch (e.getKey()) {
                case "上一幕实际结果", "已经写过的重要经历", "相关历史正文线索", "当前人物与成长现状", "历史学校出处" -> true;
                default -> e.getKey().startsWith("相关既有事实与约定");
            }).map(Map.Entry::getValue);
        }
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

    /** 近期年份锚有效窗口（章）：防止近百章无时间记录的孤立开篇年份永久锁死远期大纲，同时覆盖正常数幕内的无年份区间。 */
    private static final int RECENT_YEAR_ANCHOR_WINDOW = 25;
    /** 实写学段有效窗口（章）：当年份长久未重申但近期仍有明确在读学段时，按成长阶段识别大纲滞后。 */
    private static final int RECENT_GRADE_ANCHOR_WINDOW = 35;

    /**
     * 按实际剧情进度对齐大纲段：
     * 1. 优先采信近期（{@code <=25} 章内）经正文支持的最新年份锚；
     * 2. 年份锚缺失或久未重申时，以人物实写成长阶段（在读学段等级）比对目标大纲段要求，防止人物仍在小学低年级却按章号硬套未来年份剧情；
     * 3. 远古孤立年份（断更超窗口且无学段支撑）不锁死大纲。
     */
    static StoryPacing.OutlineAlignment alignment(OutlineSegmentParser.Outline outline, int startChapter,
                                                  List<ChapterSummaryEntity> history) {
        return alignment(outline, startChapter, history, null, null);
    }

    static StoryPacing.OutlineAlignment alignment(OutlineSegmentParser.Outline outline, int startChapter,
                                                  List<ChapterSummaryEntity> history,
                                                  List<BibleFact> activeFacts, String protagonistName) {
        return alignStage(outline, startChapter, history, MiniArcClock.resolveWorldTimeState(
                history, activeFacts, protagonistName, startChapter, null));
    }

    private static StoryPacing.OutlineAlignment alignStage(OutlineSegmentParser.Outline outline, int startChapter,
                                                            List<ChapterSummaryEntity> history, MiniArcClock.WorldTimeState timeState) {
        if (outline == null || outline.isEmpty()) return null;
        var target = outline.segmentFor(startChapter);
        if (target == null || history == null || history.isEmpty()) return StoryPacing.align(outline, startChapter, history);
        if (target.yearStart() != null) {
            // 1. 近期可信年份锚存在：以该可信年份构造有效锚点做确定性年份对齐（不要求紧邻 startChapter-1 必含年份）
            if (timeState.trustedYear() != null && timeState.trustedYearChapter() != null
                    && (startChapter - 1) - timeState.trustedYearChapter() <= RECENT_YEAR_ANCHOR_WINDOW) {
                ChapterSummaryEntity syntheticAnchor = ChapterSummaryEntity.builder()
                        .chapterNo(timeState.trustedYearChapter())
                        .timePoint(timeState.trustedYear() + "年")
                        .timePointScope("CURRENT")
                        .build();
                StoryPacing.OutlineAlignment yearAligned = StoryPacing.align(outline, startChapter, List.of(syntheticAnchor));
                // 保留原有选段顺序。旧年份可用于比较，不能据此断言当前仍停在当年。
                if (yearAligned != null && yearAligned.isBehind()) {
                    return new StoryPacing.OutlineAlignment(yearAligned.status(), yearAligned.chapterSegment(),
                            yearAligned.activeSegment(), yearAligned.nextSegment(), yearAligned.overdueChapters(),
                            "公历年份轴：最后明确年份 " + timeState.trustedYear() + " 年早于目标段起始 "
                                    + target.yearStart() + " 年", yearAligned.actualSnapshot());
                }
                StoryPacing.OutlineAlignment gradeCheck = alignByGrowthGrade(outline, target, startChapter, timeState);
                return gradeCheck != null ? gradeCheck : yearAligned;
            }
            // 2. 年份锚已超出近期窗口或缺失：检查近期人物成长状态（在读学段）是否明显落后于目标大纲段
            StoryPacing.OutlineAlignment gradeAligned = alignByGrowthGrade(outline, target, startChapter, timeState);
            if (gradeAligned != null) {
                return gradeAligned;
            }
            return null;
        }
        return StoryPacing.align(outline, startChapter, history);
    }

    private static StoryPacing.OutlineAlignment alignByGrowthGrade(OutlineSegmentParser.Outline outline,
                                                                   OutlineSegmentParser.OutlineSegment target,
                                                                   int startChapter,
                                                                   MiniArcClock.WorldTimeState timeState) {
        if (timeState.growthGradeLevel() == null || timeState.growthEffectiveChapter() == null
                || (startChapter - 1) - timeState.growthEffectiveChapter() > RECENT_GRADE_ANCHOR_WINDOW) {
            return null;
        }
        Integer targetMinGrade = inferSegmentMinGradeLevel(target);
        if (targetMinGrade == null || timeState.growthGradeLevel() >= targetMinGrade) {
            return null;
        }
        List<OutlineSegmentParser.OutlineSegment> segments = outline.segments();
        int targetIdx = -1;
        for (int i = 0; i < segments.size(); i++) {
            if (segments.get(i).startChapter() == target.startChapter()
                    && segments.get(i).endChapter() == target.endChapter()) {
                targetIdx = i;
                break;
            }
        }
        if (targetIdx <= 0) {
            return null;
        }
        OutlineSegmentParser.OutlineSegment active = segments.get(targetIdx - 1);
        for (int i = targetIdx - 1; i >= 0; i--) {
            Integer segMin = inferSegmentMinGradeLevel(segments.get(i));
            if (segMin == null || timeState.growthGradeLevel() >= segMin) {
                active = segments.get(i);
                break;
            }
        }
        OutlineSegmentParser.OutlineSegment next = null;
        for (int i = 0; i < segments.size() - 1; i++) {
            if (segments.get(i).startChapter() == active.startChapter()
                    && segments.get(i).endChapter() == active.endChapter()) {
                next = segments.get(i + 1);
                break;
            }
        }
        int overdue = Math.max(0, startChapter - active.endChapter());
        String basis = "最近确认的学段尚未达到第"
                + target.startChapter() + "-" + target.endChapter() + "章段起点（"
                + StringUtils.defaultIfBlank(target.stageTag(), target.timeLabel()) + "）";
        return new StoryPacing.OutlineAlignment(StoryPacing.AlignmentStatus.BEHIND, target, active, next,
                overdue, basis, StringUtils.defaultString(timeState.growthState()));
    }

    /** 从大纲段标签推断进入该阶段的最低学段等级（无学段语义时返回 null，绝不误判非校园题材）。 */
    static Integer inferSegmentMinGradeLevel(OutlineSegmentParser.OutlineSegment seg) {
        if (seg == null) return null;
        String tag = (StringUtils.defaultString(seg.stageTag()) + "｜" + StringUtils.defaultString(seg.timeLabel())).strip();
        if (tag.isEmpty()) return null;
        // 先按竖线/斜杠/逗号拆开年份与阶段子标签，再取每段左端（“至/到/—/-”之前）作为进入门槛，防止年份破折号截断后方的学段词
        for (String part : tag.split("[｜|/,，；;]+")) {
            String trimmed = part.strip();
            if (trimmed.isEmpty()) continue;
            String head = trimmed.split("[至到—\\-~～]")[0].strip();
            Integer level = matchStageGradeLevel(head);
            if (level != null) return level;
        }
        if (seg.ageStart() != null) {
            if (seg.ageStart() <= 5) return 0;
            if (seg.ageStart() >= 18) return 13;
            if (seg.ageStart() >= 15) return 10;
            if (seg.ageStart() >= 12) return 7;
        }
        return null;
    }

    private static Integer matchStageGradeLevel(String head) {
        if (StringUtils.isBlank(head)) return null;
        Integer explicit = MiniArcClock.parseSchoolGradeLevel(head);
        if (explicit != null) return explicit;
        if (head.contains("博士") || head.contains("研究生") || head.contains("硕士")) return 17;
        if (head.contains("大学") || head.contains("本科") || head.contains("大一")) return 13;
        if (head.contains("高中") || head.contains("高一")) return 10;
        if (head.contains("初中") || head.contains("中学") || head.contains("初一")) return 7;
        if (head.contains("小学高年级")) return 5;
        if (head.contains("小学中期") || head.contains("小学中年级")) return 3;
        if (head.contains("小学")) return 1;
        return null;
    }

    /** 同一幕只有一个历史截止点。阶段、可见底稿与整理目标均从此处取得。 */
    public record ArcContext(List<BibleFact> activeFacts, List<BibleFact> effectiveFacts,
                             MiniArcClock.WorldTimeState clock, MiniArcClock.CharacterStatusSnapshot characters,
                             StoryPacing.OutlineAlignment alignment, StageProgressTracker.StageSnapshot stage,
                             List<StageProgressTracker.IndexedGoal> pendingGoals, String stageKey, String outlineHint,
                             String schoolHistory, boolean outlineReferenceOnly) {}

    public static ArcContext arcContext(StoryContextEntity story, List<ChapterSummaryEntity> history, int start) {
        return arcContext(story, history, start, null);
    }

    static ArcContext arcContext(StoryContextEntity story, List<ChapterSummaryEntity> history, int start, List<BibleFact> facts) {
        var ledger = DynamicBible.replayLifecycle(history, start);
        if (facts == null) facts = DynamicBible.withAuthoring(List.copyOf(ledger.active().values()), story, start);
        String name = protagonistCanonicalName(story);
        PrevArcBounds prev = immediatePrevArc(history, start);
        var clock = MiniArcClock.resolveWorldTimeState(history, facts, name, start, prev == null ? null : prev.startChapter());
        var effective = filterSupersededGrowthFacts(facts, name, clock.growthEffectiveChapter());
        var characters = MiniArcClock.characterStatus(history, effective, ledger.pendingReview(),
                name, start, clock);
        var outline = OutlineSegmentParser.parse(story == null ? null : story.getChapterGoal());
        var align = alignStage(outline, start, history, clock);
        var segment = align != null && align.activeSegment() != null ? align.activeSegment() : outline.segmentFor(start);
        var stage = StageProgressTracker.evaluate(outline, align, history, start);
        boolean outlineReferenceOnly = !StageProgressTracker.hasExplicitAlignmentBasis(align);
        return new ArcContext(facts, effective, clock, characters, align, stage,
                StageProgressTracker.pendingGoals(outline, align, stage, start), StageProgressTracker.stageKeyOf(segment),
                segmentText(story, segment), characters.school() == null && clock.growthEffectiveChapter() == null
                        && characters.growthBasis().classSource() == null
                        ? schoolHistory(history, start, name) : "", outlineReferenceOnly);
    }

    // 旧稿可能只在幕结果中留下就读线索。仅引用当时的原句，不写回当前学籍或用来判断阶段。
    private static String schoolHistory(List<ChapterSummaryEntity> history, int start, String name) {
        if (StringUtils.isBlank(name) || history == null) return "";
        var school = Pattern.compile(Pattern.quote(name)
                + "(?:已|现|正在)?(?:在|就读于?|转入|升入|进入)[\\p{IsHan}]{1,10}?(?:小学|中学|初中|高中|大学)(?!生|期)");
        for (int i = history.size() - 1; i >= 0; i--) {
            var ch = history.get(i);
            if (ch == null || ch.getChapterNo() == null || ch.getChapterNo() >= start || ch.getArcReview() == null) continue;
            var hit = school.matcher(StringUtils.defaultString(ch.getArcReview().getResult()));
            if (hit.find()) return "【第" + ch.getChapterNo() + "章幕末记录，仅供回查当时学校】" + hit.group();
        }
        return "";
    }

    /**
     * 开书、作者修改底稿或推进至新大纲阶段时，让模型挑当前可见的片段编号，程序按作者顺序回取原文；
     * 同阶段且底稿未改动时复用上一幕已保存的可见编号。不把模型重写的一份世界观落盘。
     */
    public AuthorBible prepareAuthorBible(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                                          List<ChapterSummaryEntity> history, int startChapter,
                                          Map<String, String> usedPromptMap) {
        return prepareAuthorBible(command, dynamicContext, history, startChapter, usedPromptMap,
                arcContext(command.getStoryContextEntity(), history, startChapter));
    }

    public AuthorBible prepareAuthorBible(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                                          List<ChapterSummaryEntity> history, int startChapter,
                                          Map<String, String> usedPromptMap, ArcContext arc) {
        StoryContextEntity story = command.getStoryContextEntity();
        List<BibleUnit> all = bibleUnits(story);
        String stageOutline = StringUtils.defaultIfBlank(arc.outlineHint(),
                StringUtils.defaultIfBlank(story.getChapterGoal(), StringUtils.defaultString(story.getOutline())));
        String stageKey = arc.stageKey() + "\n" + stageOutline;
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
                previousArcResult(history, startChapter), stageOutline, usedPromptMap, arc.outlineReferenceOnly());
        return new AuthorBible(all, selectedIds, hash);
    }

    private List<String> filterVisibleUnits(StoryVO storyVO, StoryContextEntity story, List<BibleUnit> all, int startChapter,
                                            String lastResult, String stageOutline, Map<String, String> usedPromptMap,
                                            boolean outlineReferenceOnly) {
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
            if (StringUtils.isNotBlank(stageOutline)) {
                sb.append(outlineReferenceOnly ? "作者大纲参考段：" : "当前大纲阶段：")
                        .append(stageOutline).append("\n\n");
            }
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
        return planForArc(command, dynamicContext, history, startChapter, maxDeliverable, bible,
                arcContext(command.getStoryContextEntity(), history, startChapter, activeFacts), lookup);
    }

    public String planForArc(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                                  List<ChapterSummaryEntity> history, int startChapter, int maxDeliverable,
                                  AuthorBible bible, ArcContext arc,
                                  HistoryManuscriptLookupService lookup) {
        int budget = planInputBudget();
        PrevArcBounds prevArc = immediatePrevArc(history, startChapter);
        String origTimeRef = MiniArcClock.timeline(history, startChapter);
        String promptPrefix = "mini-arc-plan-第" + startChapter + "章:";
        // 原文节选仍只在上幕有交接结果时启用，保持原检索范围与预算边界。
        PrevArcBounds excerptBounds = (lookup != null && memoryEnabled() && prevArc != null && prevArc.hasResult())
                ? prevArc : null;
        Map<ParaKey, String> excerptCandidates = excerptBounds == null ? Map.of()
                : collectPrevArcExcerptCandidates(lookup, excerptBounds);
        // 沿用原时间线下的准入结果。节省的空间只给节选，避免长经历重新入选后挤掉身份。
        RecentReviews recent = recentReviews(history, startChapter, 900);
        PlanBlocks plan = buildPlanBlocks(command, dynamicContext, history, startChapter, maxDeliverable,
                bible, arc, origTimeRef, recent.full(),
                prevArc != null && prevArc.hasResult() ? prevArc.startChapter() : null, lookup);
        BlockSpec compact = excerptCandidates.isEmpty() ? null : planTimeBlock(command, dynamicContext,
                startChapter, maxDeliverable, MiniArcClock.planTimeline(history, startChapter, excerptBounds.startChapter()),
                arc);
        PackResult packed = packPlanBlocks(budget, plan.blocks(), compact, recent);
        BlockSpec growth = startChapter > 1 ? growthReference(arc, packed, budget, true) : null;
        int spare = budget - packed.renderedLength() - (growth == null ? 0 : growth.content().length() + 2);
        int allowance = Math.min(PREV_ARC_EXCERPT_MAX_CHARS, Math.max(0, spare - 2));
        String excerpt = renderPrevArcExcerpt(excerptCandidates, startChapter - 1, allowance);
        BlockSpec extra = StringUtils.isBlank(excerpt) ? openingBlock(command, startChapter, packed, budget)
                : new BlockSpec("上一幕正文节选", 5, excerpt, false);
        int remaining = spare - (extra == null ? 0 : extra.content().length() + 2);
        BlockSpec agreement = agreementContext(history, prevArc, arc.effectiveFacts(), packed, remaining,
                protagonistCanonicalName(command.getStoryContextEntity()));
        int unspent = remaining - (agreement == null ? 0 : agreement.content().length() + 2);
        return renderPackedBlocks(plan.forDisplay(packed, recent, unspent), budget, "小幕排戏输入", startChapter,
                dynamicContext.getUsedPromptMap(), promptPrefix, "排戏任务", growth, agreement, extra);
    }

    // 上幕可能只写了后果。回看再前一幕，给旧约定补一条实际结果，词面相关不能判定履约。
    private static BlockSpec agreementContext(List<ChapterSummaryEntity> history, PrevArcBounds prev,
                                              List<BibleFact> facts, PackResult packed, int remaining, String protagonist) {
        if (prev == null || !prev.hasResult() || remaining <= 2) return null;
        PrevArcBounds earlier = immediatePrevArc(history, prev.startChapter());
        if (earlier == null || !earlier.hasResult()) return null;
        List<String> keys = new ArrayList<>();
        for (ArcFactChange change : earlier.changes()) {
            if (change != null && "END".equalsIgnoreCase(change.getOperation())
                    && "AGREEMENT".equalsIgnoreCase(change.getCategory())) keys.add(change.getKey());
        }
        for (BibleFact f : facts) {
            if (!"AGREEMENT".equalsIgnoreCase(f.getCategory()) || f.getChapterNo() == null
                    || f.getChapterNo() >= earlier.startChapter()) continue;
            String line = factLine(f);
            if (packed.planEvidence().anyMatch(s -> s.endsWith(line))) keys.add(f.getKey());
        }
        String best = null;
        int bestHits = 2; // 三个不同双字词，避免只命中一个三字人名
        for (String sentence : splitAuthorUnits(earlier.result())) {
            if (packed.planEvidence().anyMatch(s -> s.contains(sentence))) continue;
            for (String key : keys) {
                int hits = lexicalTokenHits(StringUtils.remove(key, protagonist), sentence);
                if (hits > bestHits) {
                    best = sentence;
                    bestHits = hits;
                }
            }
        }
        if (best == null) return null;
        String text = "【第" + earlier.endChapter() + "章幕末结果，核对旧约定是否已办结】\n" + best;
        return text.length() + 2 <= remaining ? new BlockSpec("旧约定后续", 6, text, false) : null;
    }

    /** 仅重排已取得的材料。优先留最近一幕的完整记录，再不够就一并去掉篇幅问题。 */
    private static PackResult packPlanBlocks(int budget, List<BlockSpec> blocks, BlockSpec compact, RecentReviews recent) {
        PlanHistory mode = recent.full().isEmpty() ? PlanHistory.OPENING : PlanHistory.WITH_LENGTH;
        blocks.add(new BlockSpec("排戏任务", 1, planTaskInstruction(mode), true));
        PackResult packed = packBlockSpecs(budget, blocks, "小幕排戏输入", compact);
        if (mode == PlanHistory.OPENING || packed.admitted().containsKey(RECENT_LENGTH)) return packed;
        if (!recent.latest().equals(recent.full())) {
            blocks.replaceAll(b -> RECENT_LENGTH.equals(b.label())
                    ? new BlockSpec(RECENT_LENGTH, b.priority(), recent.latest(), false) : b);
            packed = packBlockSpecs(budget, blocks, "小幕排戏输入", compact);
            if (packed.admitted().containsKey(RECENT_LENGTH)) return packed;
        }
        blocks.removeIf(b -> RECENT_LENGTH.equals(b.label()) || "排戏任务".equals(b.label()));
        blocks.add(new BlockSpec("排戏任务", 1, planTaskInstruction(PlanHistory.WITHOUT_LENGTH), true));
        return packBlockSpecs(budget, blocks, "小幕排戏输入", compact);
    }

    /** 人物、事实、原文及收官材料全部按原输入准入后，才合并模型可见的方向区。 */
    private record PlanBlocks(List<BlockSpec> blocks, String outline, String style) {
        PackResult forDisplay(PackResult packed, RecentReviews recent, int unspent) {
            Map<String, String> admitted = new HashMap<>(packed.admitted());
            String reserved = admitted.get(RECENT_LENGTH);
            if (reserved != null) {
                // 旧档真实分幕可能比计费分组长。先保住其余材料，再从最近一幕开始整条放入。
                String display = recent.display(reserved.length() + unspent, !reserved.equals(recent.full()));
                if (display.isEmpty()) {
                    admitted.remove(RECENT_LENGTH);
                    admitted.put("排戏任务", planTaskInstruction(PlanHistory.WITHOUT_LENGTH));
                } else {
                    admitted.put(RECENT_LENGTH, display);
                }
            }
            String direction = java.util.stream.Stream.of(admitted.remove("时间与篇幅参照"),
                            admitted.remove("全书篇幅安排"), outline, style)
                    .filter(StringUtils::isNotBlank).collect(java.util.stream.Collectors.joining("\n"));
            admitted.remove("相关大纲原文");
            admitted.remove("风格世界与主角");
            admitted.put("排戏方向", direction);
            List<BlockSpec> present = new ArrayList<>();
            for (BlockSpec b : packed.present()) {
                switch (b.label()) {
                    case "时间与篇幅参照" -> present.add(new BlockSpec("排戏方向", 2, direction, true));
                    case "全书篇幅安排", "相关大纲原文", "风格世界与主角" -> { }
                    default -> present.add(b);
                }
            }
            return new PackResult(present, admitted);
        }
    }

    private PlanBlocks buildPlanBlocks(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                                            List<ChapterSummaryEntity> history, int startChapter, int maxDeliverable,
                                            AuthorBible bible, ArcContext arc, String timeRef, String recent, Integer prevArcStart,
                                            HistoryManuscriptLookupService lookup) {
        StoryContextEntity story = command.getStoryContextEntity();
        String protagonistName = protagonistCanonicalName(story);
        List<BibleFact> activeFacts = arc.effectiveFacts();
        List<BlockSpec> blocks = new ArrayList<>();

        String guidance = authorRequirements(command, history, startChapter)
                + CreativeNotes.block(dynamicContext.getCreativeNotes())
                + StoryAuthoringService.renderGuidance(story, startChapter, startChapter, true);
        blocks.add(new BlockSpec("作者当前要求", 1, guidance, true));

        String outlineWindow = outlineWindowText(story, history, startChapter, arc.alignment());
        String outlineHint = arc.outlineHint();
        blocks.add(planTimeBlock(command, dynamicContext, startChapter, maxDeliverable, timeRef, arc));

        var charStatus = arc.characters();
        Set<String> topCoveredFactKeys = charStatus.coveredFactKeys();
        blocks.add(new BlockSpec("当前人物与成长现状", 4, charStatus.renderForPlan(), false));

        if (!arc.schoolHistory().isEmpty()) {
            blocks.add(new BlockSpec("历史学校出处", 4, arc.schoolHistory(), false));
        }
        String chapterGoal = story == null ? "" : StringUtils.stripToEmpty(story.getChapterGoal());
        String heading = arc.outlineReferenceOnly() ? "【作者大纲参考段原文】\n"
                : outlineWindow.isBlank() ? "【作者章节目标原文】\n" : "【相关大纲原文】\n";
        String window = StringUtils.defaultIfBlank(outlineWindow, chapterGoal);
        String hint = "";
        if (StringUtils.isNotBlank(outlineHint) && !outlineWindow.contains(outlineHint)) {
            hint = (arc.outlineReferenceOnly() ? "【作者大纲参考段原文】\n" : "【相关大纲段原文】\n")
                    + outlineHint + "\n";
        }
        String stageStatus = StageProgressTracker.renderForPlanPrompt(arc.stage(), startChapter, outlineHint);
        String status = StringUtils.isBlank(stageStatus) ? "" : stageStatus + "\n";
        String outlineBlock = (window.isBlank() ? "" : heading + window + "\n") + hint + status;
        blocks.add(new BlockSpec("相关大纲原文", 1, outlineBlock.strip(), true));
        // 单独按预算准入，不将远段混进人物、事实检索的焦点或写手的当前大纲。
        var finale = MiniArcFinalePlan.forPlanning(story == null ? null : story.getChapterGoal(),
                dynamicContext.getMaxChapterCount(), startChapter, arc.stage(), outlineBlock);
        if (!finale.guidance().isBlank()) {
            blocks.add(new BlockSpec("全书篇幅安排", 1, finale.guidance(), false));
        }
        if (!finale.source().isBlank()) {
            blocks.add(new BlockSpec("收官参考", 1, "【作者收官原文，仅供排戏对照】\n" + finale.source(), false));
        }
        if (story != null && StringUtils.isNotBlank(story.getOutline()) && outlineBlock.isEmpty()) {
            // 整书故事概述只在缺少有效大纲时作为方向来源，不再每幕自动重复加入
            blocks.add(new BlockSpec("故事概述", 4, "【作者故事概述原文】\n" + story.getOutline().strip(), true));
        }

        String theme = story == null ? "" : StringUtils.defaultString(story.getTheme());
        String style = story == null ? "" : StringUtils.defaultString(story.getStyle());
        String tone = story == null ? "" : StringUtils.defaultString(story.getTone());
        String originalStyle = "类型：" + theme + "。格调：" + style + "。语气：" + tone + "。\n";
        StringBuilder base = new StringBuilder();
        if (story != null && StringUtils.isNotBlank(story.getPerspective())) {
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
        blocks.add(new BlockSpec("风格世界与主角", 2, (originalStyle + base).strip(), true));
        String focus = guidance + "\n" + outlineBlock + "\n" + lastResult;
        addRelevantCast(blocks, visible, focus, true);

        String progressText = renderProgressProjection(history, lastResult,
                StringUtils.defaultString(outlineWindow) + "\n" + StringUtils.defaultString(outlineHint)
                        + "\n" + (story == null ? "" : StringUtils.defaultString(story.getOutline())), 3200);
        blocks.add(new BlockSpec("已经写过的重要经历", 3, progressText, false));

        blocks.add(new BlockSpec(RECENT_LENGTH, 2, recent, false));

        if (!lastResult.isBlank()) {
            blocks.add(new BlockSpec("上一幕实际结果", 2, "【上一幕实际结果】\n" + lastResult, true));
        }

        // 预算去重：剔除已在顶部【当前人物与成长现状】完整呈现的住址与职业事实，避免同条状态重复占用排戏预算
        List<BibleFact> planSelectedFacts = selectFactsForPlanning(story, activeFacts, focus,
                protagonistName, startChapter, 1200, topCoveredFactKeys);
        addFactBlocks(blocks, planSelectedFacts, activeFacts, focus, 4, topCoveredFactKeys);

        // 排戏前轻量远期语义召回（仅在 NVTB 向量通道可用且有远期高置信正文命中时加入，priority=5 不挤占任何核心块）
        if (memoryEnabled() && lookup != null && dynamicContext.getStoryDir() != null) {
            HybridMemoryRetriever.VectorPassageSearcher vecSearcher = vectorSearcherFor(command, dynamicContext);
            if (vecSearcher != null) {
                String remoteQuery = StringUtils.defaultString(lastResult) + "\n" + StringUtils.defaultString(outlineHint);
                String remoteEvidence = HybridMemoryRetriever.recallRemoteEvidenceForPlanning(
                        history, lookup, remoteQuery, startChapter, prevArcStart, vecSearcher, 420);
                if (StringUtils.isNotBlank(remoteEvidence)) {
                    blocks.add(new BlockSpec("相关历史正文线索", 5, remoteEvidence, false));
                }
            }
        }
        // 同一行可能同时含阶段事件和跨段要求，窗口内的段落整段保留。
        // 同一作者段在窗口中可能已去掉段间分号。只消除完整重复，不改参与检索的原文。
        if (!hint.isEmpty() && window.contains(StringUtils.stripEnd(outlineHint, "；;"))) hint = "";
        String displayOutline = (window.isBlank() ? "" : heading + window + "\n") + hint + status;
        return new PlanBlocks(blocks, displayOutline.strip(),
                styleDisplay(theme.strip(), style.strip(), tone.strip(), base.toString().strip()));
    }

    private static String styleDisplay(String theme, String style, String tone, String base) {
        List<String> fields = new ArrayList<>();
        if (!theme.isEmpty()) fields.add("类型：" + theme);
        if (!style.isEmpty()) fields.add((style.equals(tone) ? "格调与语气：" : "格调：") + style);
        if (!tone.isEmpty() && !tone.equals(style)) fields.add("语气：" + tone);
        // 视角和放行的世界、主角原文完整保留。
        if (!base.isEmpty()) fields.add(base);
        return String.join("\n", fields);
    }

    private BlockSpec planTimeBlock(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                                    int startChapter, int maxDeliverable, String timeRef,
                                    ArcContext arc) {
        var clockState = arc.clock();
        StringBuilder timeBlock = new StringBuilder();
        timeBlock.append("当前故事进度：下一章从第 ").append(startChapter).append(" 章写起");
        Integer cap = dynamicContext.getMaxChapterCount();
        int remaining = cap == null ? 0 : cap - startChapter + 1;
        if (remaining > 0) {
            timeBlock.append("，全书上限 ").append(cap).append(" 章，含本章还可写 ").append(remaining).append(" 章");
        }
        timeBlock.append("（章号只计交付，不代表剧情已完成）。\n");
        long softWords = softArcWordCount(command, maxDeliverable);
        timeBlock.append("本幕参考篇幅约 ").append(softWords).append(" 字，");
        if (remaining == 1) {
            timeBlock.append("本章到达全书上限，安排自然收笔，避免罗列补账。");
        } else if (mayReachBookEnd(command, remaining, maxDeliverable, softWords)) {
            timeBlock.append("本幕可能到达全书上限，优先收束已有冲突与关系，若关键后果已落定就自然收笔。");
        } else if (remaining > 1 && remaining <= MAX_CHAPTERS_PER_ARC) {
            timeBlock.append("接近全书上限，集中收束已有冲突与关系。");
        } else {
            timeBlock.append("按此取舍重点，重复过程可以跳过。");
        }
        if (StringUtils.isNotBlank(timeRef)) {
            timeBlock.append("\n【已写时间线】").append(timeRef);
        }
        if (clockState != null && clockState.hasAnySignal()) {
            StringBuilder panel = new StringBuilder();
            if (StringUtils.isNotBlank(clockState.trustedAnchor())) {
                panel.append("可信时间锚：").append(clockState.trustedAnchor()).append("；");
            }
            if (StringUtils.isNotBlank(clockState.currentSceneTime())) {
                panel.append("当前场景时间：").append(clockState.currentSceneTime()).append("；");
            }
            if (StringUtils.isNotBlank(clockState.elapsedTime())) {
                panel.append("累计经过：").append(clockState.elapsedTime()).append("；");
            }
            var status = arc.characters();
            if (StringUtils.isNotBlank(status.growthStage())) {
                panel.append("成长阶段：").append(status.growthStage()).append("；");
                if (status.ageCaveat() != null) panel.append(status.ageCaveat()).append("；");
            }
            if (!panel.isEmpty()) {
                timeBlock.append("\n【当前时间与成长状态】").append(StringUtils.removeEnd(panel.toString(), "；"));
            }
        }
        return new BlockSpec("时间与篇幅参照", 2, timeBlock.toString().strip(), true);
    }

    /**
     * 紧邻上幕的起止章只取决于已提交的幕末记录与合法范围，不依赖交接文字是否为空。
     * 末章缺失、起章非法或历史缺口处直接返回空，不跨缺口借用更早一幕。
     */
    static PrevArcBounds immediatePrevArc(List<ChapterSummaryEntity> history, int startChapter) {
        ChapterSummaryEntity end = adjacentArcEnd(history, startChapter);
        if (end == null || end.getArcReview() == null) return null;
        ArcReview review = end.getArcReview();
        return new PrevArcBounds(review.getStartChapter(), end.getChapterNo(),
                StringUtils.trimToEmpty(review.getResult()),
                end.getFactChanges() == null ? List.of() : end.getFactChanges());
    }

    /** 时钟与交接文字共用同一段连续历史。旧式单章没有幕记录，仍允许读取紧邻章摘要。 */
    private static ChapterSummaryEntity adjacentArcEnd(List<ChapterSummaryEntity> history, int startChapter) {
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
        if (end == null || end.getArcReview() == null) return end;
        Integer arcStart = end.getArcReview().getStartChapter();
        if (arcStart == null || arcStart < 1 || arcStart > expectedEnd) {
            return null;
        }
        if (arcStart == expectedEnd) return end;
        // 允许历史乱序，重复章号不能填补缺失章。
        Set<Integer> covered = new HashSet<>();
        for (ChapterSummaryEntity s : history) {
            Integer chapter = s == null ? null : s.getChapterNo();
            if (chapter != null && chapter >= arcStart && chapter <= expectedEnd) covered.add(chapter);
        }
        return covered.size() == startChapter - arcStart ? end : null;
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
        ChapterSummaryEntity end = adjacentArcEnd(history, startChapter);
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
        sb.append(StoryCommandAssembler.mechanismUsageHint(features.getCheatUsageInterval()));
        int last = history == null ? 0 : history.stream()
                .filter(s -> s != null && s.getChapterNo() != null && s.getChapterNo() < startChapter
                        && Boolean.TRUE.equals(s.getCheatMechanismUsed()))
                .mapToInt(ChapterSummaryEntity::getChapterNo).max().orElse(0);
        if (last > 0) sb.append("。上次确认在第 ").append(last).append(" 章");
        return sb.append("。结合剧情让能力影响判断、选择或结果，避免刻意展示和反复解释原理。\n").toString();
    }

    private static String planTaskInstruction(PlanHistory mode) {
        String opening = mode == PlanHistory.OPENING
                ? "翻看大纲和已经写过的故事，想想接下来一段经历里，哪些变化值得读者亲历，哪些过程可以顺带交代。选出眼下最值得写的一幕，告诉写手大致从何时写起和你想写出什么，具体写法留给他。"
                : (mode == PlanHistory.WITH_LENGTH ? "前几幕花了多少篇幅，" : "") + "人物的处境有了什么不同？若把眼前的事一句带过，读者会错过什么？对照大纲，选最值得亲历的一幕，告诉写手从何时写起、想写出什么，具体写法留给他。";
        return opening + "\n" + """
                要求：
                - 不排逐章戏，不预写场景清单、胜负或章节数；一幕是一段连贯经历。
                - 大纲只用于把握方向，给写手的构想不得夹带未揭晓的身份、暗号、远期结局。严格遵守已给人物的称谓和行为禁忌，不能用破例制造戏剧转折。
                - 优先承接已经写过的重要结果与当前相关的大纲方向，不重复已经亲历过的关键第一次。
                - 结合时间线、大纲跨度%s安排进展。已充分表现的过程可以跨过，章号和大纲年份只作参照。
                - 确实拿不准、需要核实的关键往事，可在 queries 写少量短查询（具体人物+具体条件或原话主题）；不需要核实就留空。
                只输出 JSON：
                {"when":"大致从何时写起与大致时间跨度意图","conception":"给写手的眼前构想（一段完整叙述）","queries":[]}
                """.formatted(mode == PlanHistory.WITHOUT_LENGTH ? "" : "和已用篇幅");
    }

    /** 执行排戏调用（CHAPTER_PLAN 路由），失败重试一次，不做 deterministicArc 兜底。 */
    public ArcIdea planArc(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                           String prompt, int startChapter, AuthorBible bible) {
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
                    ArcIdea idea = new ArcIdea(StringUtils.trimToEmpty(out.getWhen()),
                            out.getConception().strip(), List.copyOf(queries));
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
        return selectForArc(command, dynamicContext, history, lookup, idea, startChapter,
                arcContext(command.getStoryContextEntity(), history, startChapter, activeFacts), bible, prevTail);
    }

    public MaterialSelection selectForArc(ArmoryCommandEntity command,
                                             DefaultArmoryFactory.DynamicContext dynamicContext,
                                             List<ChapterSummaryEntity> history,
                                             HistoryManuscriptLookupService lookup,
                                             ArcIdea idea, int startChapter,
                                             ArcContext arc, AuthorBible bible,
                                             String prevTail) {
        List<BibleFact> effectiveFacts = arc.effectiveFacts();
        String contextText = StringUtils.defaultString(idea.conception()) + "\n" + String.join("\n", idea.queries());
        List<Candidate> candidates = new ArrayList<>();
        List<BibleFact> factPool;
        List<String> tail = StringUtils.isNotBlank(prevTail) ? tailParagraphs(prevTail) : List.of();
        if (memoryEnabled() && lookup != null && dynamicContext.getStoryDir() != null) {
            HybridMemoryRetriever.VectorPassageSearcher vecSearcher = vectorSearcherFor(command, dynamicContext);
            HybridMemoryRetriever.HybridSelectionPool hybrid = HybridMemoryRetriever.collectForSelection(
                    history, lookup, idea, contextText, startChapter, effectiveFacts, vecSearcher);
            candidates = new ArrayList<>(hybrid.candidates());
            factPool = hybrid.structuredFacts();
            if (dynamicContext.getUsedPromptMap() != null) {
                dynamicContext.getUsedPromptMap().put(
                        "mini-arc-select-第" + startChapter + "章:hybrid-stats", hybrid.stats().summary());
            }
            if (!tail.isEmpty()) {
                // 尾文已在选材提示中。整段覆盖直接移除；部分覆盖在渲染阶段仅对大段重复折叠，短问答保留完整。
                candidates.removeIf(c -> c.passage() != null && c.passage().endChapterNo() == startChapter - 1
                        && withoutTailOverlap(c.text(), tail).isEmpty());
            }
        } else {
            factPool = HybridMemoryRetriever.selectStructuredFacts(effectiveFacts, contextText, 6000);
        }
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
                            c.kind(), c.chapterNo(), c.sourceLabel(), c.text(), c.score(), c.passage(), c.vectorOnly());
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
            // 无模型路径只能从已准入材料中按相关度或已核实向量语义选择，不能直接放行未公开作者原文
            List<Candidate> direct = admittedCandidates.stream()
                    .filter(c -> !"AUTHOR".equals(c.kind())
                            && (lexicalOverlap(c.text(), contextText) > 0
                            || c.vectorOnly()))
                    .toList();
            return new MaterialSelection(direct,
                    HybridMemoryRetriever.selectStructuredFacts(admittedFacts, contextText, 1200), false);
        }
        StringBuilder materials = new StringBuilder();
        for (var entry : factByRef.entrySet()) {
            materials.append(factLine(entry.getKey(), entry.getValue()));
        }
        // 只移动最终请求里的完整 C 块。编号随原文移动，解析、纠偏与程序降级仍使用原始准入集合。
        List<Candidate> displayOrder = admittedCandidates;
        if (storyMemoryProperties != null && storyMemoryProperties.isMiniArcBm25Rerank()
                && lookup != null && memoryEnabled() && admittedCandidates.size() > 1) {
            displayOrder = lookup.bm25().order(contextText, admittedCandidates, visibilities);
        }
        for (Candidate c : displayOrder) materials.append(displayLines.get(c.id()));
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

    private HybridMemoryRetriever.VectorPassageSearcher vectorSearcherFor(ArmoryCommandEntity command,
                                                                          DefaultArmoryFactory.DynamicContext dynamicContext) {
        if (storyMemoryService == null || storyMemoryService.isDisabled()
                || dynamicContext == null || dynamicContext.getStoryDir() == null) {
            return null;
        }
        StoryVO storyVO = command != null && command.getStoryVO() != null ? command.getStoryVO()
                : (storyProperties != null ? storyProperties.toStoryVO() : null);
        StoryVO.Module module = storyVO == null ? null : storyVO.getModule();
        if (module == null) {
            return null;
        }
        java.nio.file.Path dir = dynamicContext.getStoryDir();
        return (query, beforeChapter, limit) ->
                storyMemoryService.searchMiniArcPassages(module, dir, query, beforeChapter, limit);
    }

    private MaterialSelection programSelection(List<Candidate> candidates, List<BibleFact> factPool, ArcIdea idea) {
        List<Candidate> direct = candidates.stream()
                .filter(c -> !"AUTHOR".equals(c.kind()))
                .filter(c -> c.passage() != null
                        && (lexicalOverlap(c.text(), idea.conception()) > 0
                        || c.vectorOnly()))
                .toList();
        return new MaterialSelection(direct, HybridMemoryRetriever.selectStructuredFacts(factPool, idea.conception(), 1200), false);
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
                        + prefixOnly + "\n（后续 " + overlapChars + " 字已见上方上章结尾）\n\n";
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

    private static boolean isDuplicateCandidate(Candidate c, List<Candidate> admitted) {
        if (c.passage() == null) {
            String norm = c.text().strip().replaceAll("\\s+", "");
            return admitted.stream().anyMatch(a -> a.text().strip().replaceAll("\\s+", "").equals(norm));
        }
        return admitted.stream().anyMatch(a -> a.passage() != null
                && (a.passage().overlaps(c.passage())));
    }

    // ==================== 正文材料装配 ====================

    // 分章在写完后进行。向上取整给实际篇幅留出不足一章的浮动，批次和作者修订边界仍优先。
    private static boolean mayReachBookEnd(ArmoryCommandEntity command, int remaining, int maxDeliverable,
                                           long softWords) {
        return remaining > 1 && remaining <= maxDeliverable
                && (long) (remaining - 1) * MiniArcSplitter.minChapterChars(command) < softWords;
    }

    /** 最多用 3 章估算参考篇幅，不限制实际分章数。 */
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
        return writerForArc(command, dynamicContext, history, startChapter, maxDeliverable, bible, selection, idea,
                prevTail, arcContext(command.getStoryContextEntity(), history, startChapter, activeFacts));
    }

    private String writerForArc(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext,
                                    List<ChapterSummaryEntity> history, int startChapter, int maxDeliverable,
                                    AuthorBible bible, MaterialSelection selection, ArcIdea idea, String prevTail,
                                    ArcContext arc) {
        int budget = writerInputBudget();
        WriterAssembly assembly = assembleWriterBlocks(command, dynamicContext, history, startChapter, maxDeliverable,
                bible, selection, idea, prevTail, arc, Set.of());
        PackResult packed = packBlockSpecs(budget, assembly.blocks(), "小幕正文材料");
        return renderWriterPrompt(command, dynamicContext, startChapter, assembly, packed, budget, arc);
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
                                             int startChapter, WriterAssembly assembly, PackResult packed, int budget, ArcContext arc) {
        return renderPackedBlocks(assembly.forDisplay(packed), budget, "小幕正文材料", startChapter, ctx.getUsedPromptMap(),
                "mini-arc-write-第" + startChapter + "章:", "眼前构想", openingBlock(command, startChapter, packed, budget),
                startChapter > 1 ? growthReference(arc, packed, budget, false) : null);
    }

    // 只按实际装入的材料去重。补短出处不挤占身份、作者约束和尾文，也不影响旧卡的判断。
    private static BlockSpec growthReference(ArcContext arc, PackResult packed, int budget, boolean planning) {
        var status = arc.characters();
        var historical = status.growthBasis().classSource();
        boolean missingPanel = !packed.admitted().containsKey("当前人物与成长现状");
        String source = "";
        if (historical != null) {
            String line = factLine(historical.fact());
            var evidence = planning ? packed.planEvidence() : packed.admitted().values().stream();
            if (evidence.noneMatch(t -> t.contains(historical.quote()) || t.contains(line))) {
                source = "【第" + historical.fact().getChapterNo() + "章班级原文，仅供回查】" + historical.quote();
            }
        } else if (!planning && missingPanel && StringUtils.isNotBlank(status.growthStage())
                && packed.admitted().values().stream().noneMatch(t -> t.contains(status.growthStage()))) {
            source = "【成长阶段】" + status.growthStage();
        }
        String age = missingPanel || status.ageWithClassSource()
                ? StringUtils.defaultString(status.ageAfterTimeBlock(planning)) : "";
        String text = (source + "\n" + age).strip();
        if (text.isEmpty()) return null;
        int room = Math.max(0, budget - packed.renderedLength() - 2);
        if (text.length() > room) {
            log.info("小幕成长出处未能完整装入，剩余{}字，需{}字", room, text.length());
            if (source.isEmpty() || source.length() > room) return null;
            text = source;
        }
        return new BlockSpec("成长出处", 2, text, false);
    }

    /** 选材建议只影响反证原文的优先顺序，写手始终接收排戏原构想和时间意图。 */
    public WriterHandover prepareWriterHandover(ArmoryCommandEntity command,
                                                DefaultArmoryFactory.DynamicContext dynamicContext,
                                                List<ChapterSummaryEntity> history, int startChapter, int maxDeliverable,
                                                AuthorBible bible, MaterialSelection selection, ArcIdea rawIdea,
                                                String prevTail, List<BibleFact> activeFacts) {
        return handoverForArc(command, dynamicContext, history, startChapter, maxDeliverable, bible, selection, rawIdea,
                prevTail, arcContext(command.getStoryContextEntity(), history, startChapter, activeFacts));
    }

    public WriterHandover handoverForArc(ArmoryCommandEntity command,
                                                DefaultArmoryFactory.DynamicContext dynamicContext,
                                                List<ChapterSummaryEntity> history, int startChapter, int maxDeliverable,
                                                AuthorBible bible, MaterialSelection selection, ArcIdea rawIdea,
                                                String prevTail, ArcContext arc) {
        CorrectionDecision decision = evaluateCorrections(rawIdea, selection, prevTail, startChapter);
        if (!decision.evidence().isEmpty()) {
            Set<String> priorityIds = decision.evidence().stream().map(CorrectionEvidence::sourceId)
                    .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
            int budget = writerInputBudget();
            WriterAssembly assembly = assembleWriterBlocks(command, dynamicContext, history, startChapter, maxDeliverable,
                    bible, selection, rawIdea, prevTail, arc, priorityIds);
            PackResult packed = packBlockSpecs(budget, assembly.blocks(), "小幕正文材料");
            if (allCorrectionEvidenceDelivered(decision.evidence(), assembly, packed)) {
                return new WriterHandover(renderWriterPrompt(command, dynamicContext, startChapter, assembly, packed, budget, arc), decision);
            }
            List<RejectedCorrection> rejected = new ArrayList<>(decision.rejected());
            for (CorrectionEvidence item : decision.evidence()) {
                rejected.add(new RejectedCorrection(item.field(), item.original(), item.replacement(),
                        item.sourceId(), item.quote(), "反证未能在预算内完整送达，沿用普通选材顺序"));
            }
            decision = new CorrectionDecision(rawIdea, List.of(), List.copyOf(rejected));
        }
        String prompt = writerForArc(command, dynamicContext, history, startChapter, maxDeliverable,
                bible, selection, rawIdea, prevTail, arc);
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
                                  Map<String, String> foldedTailByCandidateId, String tail,
                                  String authorDisplay, String cardDisplay) {
        // 原块顺序和预算用于纠偏证据、开篇与成长出处。只在交付时合并，底色不能借现状的优先级入选。
        PackResult forDisplay(PackResult packed) {
            Map<String, String> admitted = new HashMap<>(packed.admitted());
            admitted.remove("风格视角与作者生效要求");
            admitted.remove("世界与主角原文");
            List<BlockSpec> present = new ArrayList<>();
            if (!authorDisplay.isBlank()) {
                admitted.put("叙述与设定", authorDisplay);
                present.add(new BlockSpec("叙述与设定", 1, authorDisplay, true));
            }
            admitted.replace("出场人物底色", cardDisplay);
            boolean together = admitted.containsKey("出场人物底色") && admitted.containsKey("当前人物与成长现状");
            for (BlockSpec b : packed.present()) {
                if ("风格视角与作者生效要求".equals(b.label()) || "世界与主角原文".equals(b.label())) continue;
                if (together && "出场人物底色".equals(b.label())) continue;
                if (together && "当前人物与成长现状".equals(b.label())) {
                    String people = admitted.remove(b.label()) + "\n" + admitted.remove("出场人物底色");
                    admitted.put("人物现状与底色", people);
                    present.add(new BlockSpec("人物现状与底色", b.priority(), people, false));
                } else {
                    present.add(b);
                }
            }
            return new PackResult(present, admitted);
        }
    }

    private WriterAssembly assembleWriterBlocks(ArmoryCommandEntity command,
                                                DefaultArmoryFactory.DynamicContext dynamicContext,
                                                List<ChapterSummaryEntity> history, int startChapter, int maxDeliverable,
                                                AuthorBible bible, MaterialSelection selection, ArcIdea idea,
                                                String prevTail, ArcContext arc,
                                                Set<String> priorityCandidateIds) {
        StoryContextEntity story = command.getStoryContextEntity();
        List<BlockSpec> blocks = new ArrayList<>();
        if (disclosesHidden(bible, idea.conception()) || disclosesHidden(bible, idea.when())) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(), "构想含未放行作者资料，已阻止交给写手。");
        }

        String theme = StringUtils.defaultString(story.getTheme());
        String style = StringUtils.defaultString(story.getStyle());
        String tone = StringUtils.defaultString(story.getTone());
        String perspective = StringUtils.isBlank(story.getPerspective()) ? "" : "叙述视角：" + story.getPerspective().strip();
        String originalStyle = "类型：" + theme + "。格调：" + style + "。语气：" + tone + "。"
                + (perspective.isEmpty() ? "" : " " + perspective + "。");
        StringBuilder notes = new StringBuilder();
        String requirements = authorRequirements(command, history, startChapter);
        if (!requirements.isBlank()) notes.append('\n').append(requirements.strip());
        if (StringUtils.isNotBlank(dynamicContext.getCreativeNotes())) {
            notes.append("\n").append(CreativeNotes.block(dynamicContext.getCreativeNotes()).strip());
        }
        String guidance = StoryAuthoringService.renderGuidance(story, startChapter, startChapter, false).strip();
        if (StringUtils.isNotBlank(guidance)) {
            notes.append("\n").append(guidance);
        }
        blocks.add(new BlockSpec("风格视角与作者生效要求", 1, (originalStyle + notes).strip(), true));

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
        String setting = java.util.stream.Stream.of(perspective, notes.toString().strip(), base.toString().strip())
                .filter(StringUtils::isNotBlank).collect(java.util.stream.Collectors.joining("\n"));
        String authorDisplay = styleDisplay(theme.strip(), style.strip(), tone.strip(), setting);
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
        String cardDisplay = "";
        if (CharacterDepthSettings.applies(story) && !relevantNames.isEmpty()) {
            String protagonist = protagonistCanonicalName(story);
            var cards = new CharacterContextAssembler().assembleCompactForWriter(
                    story, relevantNames, startChapter, history, (profile, from) ->
                            !protagonist.isBlank() && protagonist.equals(CharacterProfilePlanningService.stripProtagonistPrefix(profile.displayName()))
                                    && arc.characters().growthBasis().outdatedVoice(profile.expressionBoundary(), from));
            if (StringUtils.isNotBlank(cards.text()) && !disclosesHidden(bible, cards.text())) {
                blocks.add(new BlockSpec("出场人物底色", 4, cards.text().strip(), false));
                cardDisplay = cards.miniArcText().strip();
            }
        }

        StringBuilder ideaBlock = new StringBuilder("【眼前构想】\n").append(idea.conception());
        if (StringUtils.isNotBlank(idea.when())) {
            ideaBlock.append("\n【大致时间意图】").append(idea.when())
                    .append("（这是排戏的时间方向，正文可随情节自然伸缩；未写到的时刻不算已经发生）");
        }
        long softWords = softArcWordCount(command, maxDeliverable);
        Integer cap = dynamicContext.getMaxChapterCount();
        int remaining = cap == null ? 0 : cap - startChapter + 1;
        ideaBlock.append("\n参考篇幅约 ").append(softWords);
        if (remaining == 1) {
            ideaBlock.append(" 字左右。本章是全书最后一章，顺着已写结果自然收笔，不必凑字。");
        } else if (mayReachBookEnd(command, remaining, maxDeliverable, softWords)) {
            ideaBlock.append(" 字左右。本幕可能到达全书上限，若关键后果已落定就自然收笔，不必凑字或强行补账。");
        } else {
            ideaBlock.append(" 字左右（软参考，顺着情节详略自然展开与收笔，不必凑字）。");
        }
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

        var effectiveSelectedFacts = filterSupersededGrowthFacts(selection.selectedFacts(),
                protagonistCanonicalName(story), arc.clock().growthEffectiveChapter());
        addFactBlocks(blocks, effectiveSelectedFacts, arc.effectiveFacts(), idea.conception(), 1);
        String status = arc.characters().render(false);
        if (!status.isBlank()) blocks.add(new BlockSpec("当前人物与成长现状", 2, status, false));

        if (!arc.schoolHistory().isEmpty()) {
            blocks.add(new BlockSpec("历史学校出处", 2, arc.schoolHistory(), false));
        }
        // 旧稿常只在重要经历中保留家人的名字。仅补一条历史记录，不从同姓或同场推断关系。
        String family = familyReference(history, startChapter, protagonistCanonicalName(story), idea.conception());
        if (!family.isBlank()) blocks.add(new BlockSpec("称谓出处", 3, family, false));

        blocks.add(new BlockSpec("写作任务", 1, """
                结合眼前处境和构想写出一段连贯的小说，场景、台词、详略与收笔由你决定。
                人物称谓、代词和明确禁忌优先于构想，遇到冲突改写行动，保留人物底线并写出选择的代价。
                叙述用语贴合本书的时代、题材与视角，人物措辞与内心取自其经历与已知信息；对白使用中文引号。
                直接输出连续小说正文（纯文本，自然段之间换行），不要写标题、章号或结构标签，不要用 Markdown，不要输出 JSON 或解释说明。
                """, true));
        return new WriterAssembly(blocks, candidateIdByBlockIndex, foldedTailByCandidateId, tail, authorDisplay, cardDisplay);
    }

    /** 称谓只回引一条既有经历，不据此推断亲属身份。 */
    private static String familyReference(List<ChapterSummaryEntity> history, int start, String name, String focus) {
        if (history == null || StringUtils.isBlank(name)) return "";
        for (String role : List.of("父亲", "母亲")) {
            if (!StringUtils.contains(focus, role)) continue;
            for (var chapter : history) {
                if (chapter == null || chapter.getChapterNo() == null ||
                        chapter.getChapterNo() >= start || chapter.getArcReview() == null) continue;
                for (var progress : chapter.getArcReview().progressOrEmpty()) {
                    if (progress == null) continue;
                    String text = progress.getOutcome();
                    if (StringUtils.contains(text, role) && text.contains(name) && text.length() <= 150) {
                        return "【称谓参考·第" + (progress.getChapterNo() == null ? chapter.getChapterNo() : progress.getChapterNo()) + "章当时的经历】" + text;
                    }
                }
            }
        }
        return "";
    }

    /** 只按本次输入中的人物补身份，不从补入的事实或旧文继续扩展；支持跳过已在顶部现状面板完整展示的条目。 */
    private static void addFactBlocks(List<BlockSpec> blocks, List<BibleFact> selected, List<BibleFact> active,
                                      String focus, int priority) {
        addFactBlocks(blocks, selected, active, focus, priority, Set.of());
    }

    private static void addFactBlocks(List<BlockSpec> blocks, List<BibleFact> selected, List<BibleFact> active,
                                      String focus, int priority, Set<String> excludeIdentityKeys) {
        Set<String> excluded = excludeIdentityKeys == null ? Set.of() : excludeIdentityKeys;
        Map<String, BibleFact> facts = new LinkedHashMap<>();
        for (BibleFact fact : nonInitialFacts(selected)) {
            if (!fact.isActive()) continue;
            String idKey = DynamicBible.identityKey(fact);
            if (!excluded.contains(idKey)) {
                facts.put(idKey, fact);
            }
        }
        for (BibleFact fact : nonInitialFacts(active)) {
            if (!fact.isActive()) continue;
            if (!"IDENTITY".equalsIgnoreCase(fact.getCategory()) || !fact.getKey().endsWith("身份")) continue;
            // 兼容“姓名身份”和“姓名的…身份”。班级、年龄差等旧键仍由选材决定。
            String name = StringUtils.substringBefore(StringUtils.removeEnd(fact.getKey(), "身份"), "的").strip();
            String idKey = DynamicBible.identityKey(fact);
            if (!name.isEmpty() && StringUtils.contains(focus, name) && !excluded.contains(idKey)) {
                facts.putIfAbsent(idKey, fact);
            }
        }
        for (BibleFact fact : facts.values()) {
            blocks.add(new BlockSpec("相关既有事实与约定", priority, factLine(fact), false,
                    "【相关既有事实与约定】年龄和年级属于来源章当时，相对期限从当时约定算起。后续有变以较新的实际结果为准。\n"));
        }
    }

    private static String factLine(BibleFact fact) {
        return "- " + fact.getKey() + "：" + fact.getValue()
                + (fact.getChapterNo() != null && fact.getChapterNo() > 0 ? "（第" + fact.getChapterNo() + "章）" : "");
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

    /** 只展示最近至多三幕的完整篇幅与章名，按时间顺序呈现。 */
    static String recentReviewBlock(List<ChapterSummaryEntity> history, int startChapter, int maxChars) {
        return recentReviews(history, startChapter, maxChars).display(Integer.MAX_VALUE, false);
    }

    private static RecentReviews recentReviews(List<ChapterSummaryEntity> history, int startChapter, int maxChars) {
        if (history == null || history.isEmpty()) {
            return RecentReviews.EMPTY;
        }
        List<ChapterSummaryEntity> ordered = history.stream()
                .filter(s -> s != null && s.getChapterNo() != null && s.getChapterNo() < startChapter)
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo)).toList();
        if (ordered.isEmpty()) return RecentReviews.EMPTY;
        List<ReviewEntry> reviews = new ArrayList<>();
        for (ChapterSummaryEntity s : ordered) {
            if (s.getArcReview() != null) {
                int start = s.getArcReview().getStartChapter() != null ? s.getArcReview().getStartChapter() : s.getChapterNo();
                reviews.add(reviewEntry(ordered, start, s.getChapterNo(), null));
            }
        }
        reviews.sort(Comparator.comparingInt(ReviewEntry::start).reversed());
        boolean oldOnly = reviews.isEmpty();
        int legacyEnd = (oldOnly ? startChapter : reviews.get(reviews.size() - 1).start()) - 1;
        // 准入沿用缩短展示前的成本。纯旧档从首个幕首计一组，混合档的旧部分按四章计。
        List<ReviewEntry> charged = new ArrayList<>(reviews);
        int end = legacyEnd;
        if (oldOnly) {
            for (var s : ordered) {
                if (s.getArcStart() == null) continue;
                charged.add(reviewEntry(ordered, s.getChapterNo(), end, s.getArcStart().getGoal()));
                end = s.getChapterNo() - 1;
                break;
            }
        }
        addFourChapterGroups(charged, ordered, end, oldOnly, Integer.MAX_VALUE);

        // 展示按真实幕首倒推，空档不虚构条目。
        for (int i = ordered.size() - 1; i >= 0 && legacyEnd > 0 && reviews.size() < RECENT_ARCS_TO_SHOW; i--) {
            ChapterSummaryEntity s = ordered.get(i);
            if (s.getChapterNo() > legacyEnd || s.getArcStart() == null) continue;
            reviews.add(reviewEntry(ordered, s.getChapterNo(), legacyEnd, s.getArcStart().getGoal()));
            legacyEnd = s.getChapterNo() - 1;
        }
        addFourChapterGroups(reviews, ordered, legacyEnd, false, RECENT_ARCS_TO_SHOW);
        List<String> picked = new ArrayList<>();
        int used = 0;
        for (ReviewEntry entry : charged) {
            String line = entry.line();
            if (used + line.length() > maxChars && !picked.isEmpty()) continue;
            picked.add(line);
            used += line.length();
        }
        if (picked.isEmpty()) return RecentReviews.EMPTY;
        String latest = RecentReviews.HEADER + picked.get(0);
        Collections.reverse(picked);
        String full = RecentReviews.HEADER + String.join("\n", picked);
        List<String> visible = new ArrayList<>();
        int left = maxChars;
        for (ReviewEntry entry : reviews) {
            if (visible.size() == RECENT_ARCS_TO_SHOW || (!visible.isEmpty() && entry.line().length() > left)) break;
            visible.add(entry.line());
            left -= entry.line().length();
        }
        return new RecentReviews(full, latest, visible);
    }

    private static void addFourChapterGroups(List<ReviewEntry> entries, List<ChapterSummaryEntity> ordered,
                                              int end, boolean chargeGaps, int limit) {
        for (; end >= 1 && entries.size() < limit; end -= 4) {
            int start = Math.max(1, end - 3);
            int groupEnd = end;
            if (chargeGaps || ordered.stream().anyMatch(s -> s.getChapterNo() >= start && s.getChapterNo() <= groupEnd)) {
                entries.add(reviewEntry(ordered, start, end, null));
            }
        }
    }

    private static ReviewEntry reviewEntry(List<ChapterSummaryEntity> ordered, int start, int end, String legacyGoal) {
        List<String> titles = new ArrayList<>();
        long valid = 0, raw = 0;
        int validCount = 0, rawCount = 0;
        for (ChapterSummaryEntity s : ordered) {
            if (s.getChapterNo() < start || s.getChapterNo() > end) continue;
            if (s.getValidChars() != null) {
                valid += s.getValidChars();
                validCount++;
            }
            if (s.getContentLength() != null) {
                raw += s.getContentLength();
                rawCount++;
            }
            if (StringUtils.isNotBlank(s.getTitle()) && !titles.contains(s.getTitle().strip())) {
                titles.add(s.getTitle().strip());
            }
        }
        if (titles.isEmpty() && StringUtils.isNotBlank(legacyGoal)) {
            titles.add("目标「" + StringUtils.left(legacyGoal, 40) + "」");
        }
        // 旧档只能按整幕回退到正文长度，不能混加两种口径或把缺章当成零字。
        int chapters = end - start + 1;
        String length = validCount == chapters ? "共 " + valid + " 有效字"
                : rawCount == chapters ? "正文 " + raw + " 字符" : "篇幅未知";
        String range = start == end ? "第" + start + "章" : "第" + start + "-" + end + "章";
        String title = titles.isEmpty() ? "" : "，" + String.join("／", titles);
        return new ReviewEntry(start, "- " + range + "（" + length + title + "）");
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

    static double lexicalOverlap(String a, String b) {
        Set<String> tokensA = HistoryManuscriptLookupService.tokens(a);
        if (tokensA.isEmpty() || StringUtils.isBlank(b)) return 0;
        double hit = 0;
        for (String t : tokensA) {
            if (b.contains(t)) hit++;
        }
        return hit;
    }

    /** 提取设定集中的主角标准姓名（未配置时返回空串）。 */
    public static String protagonistCanonicalName(StoryContextEntity story) {
        if (story == null || StringUtils.isBlank(story.getProtagonist())) {
            return "";
        }
        String name = characterNameOf(story.getProtagonist());
        return name.length() >= 2 && name.length() <= 10 ? name : "";
    }

    /** 当时间线或后续事实已确立更高章号的主角在读学段时，自动屏蔽更早章号的旧学段事实，防止旧年级回流。 */
    static List<BibleFact> filterSupersededGrowthFacts(List<BibleFact> facts, String protagonistName,
                                                       Integer effectiveGrowthChapter) {
        if (facts == null || facts.isEmpty() || effectiveGrowthChapter == null) {
            return facts == null ? List.of() : facts;
        }
        List<BibleFact> kept = new ArrayList<>(facts.size());
        for (BibleFact f : facts) {
            if (f == null) continue;
            if (MiniArcClock.isProtagonistGrowthFact(f, protagonistName)
                    && f.getChapterNo() != null && f.getChapterNo() < effectiveGrowthChapter) {
                continue;
            }
            kept.add(f);
        }
        return List.copyOf(kept);
    }

    private static final int PLAN_FACTS_MAX_ITEMS = 12;

    /**
     * 排戏前相关动态事实分层准入（控制在 maxChars 与 {@value #PLAN_FACTS_MAX_ITEMS} 条内，抑制中后期低噪旧规矩堆积）：
     * 1. 固定提供：主角本人及家庭核心现状（当前在读阶段/身份/学校/职业、最近 2 条常驻地点 HOME）；
     * 2. 按重要性与相关性提供：尚未兑现的重要承诺（AGREEMENT 优先，含近两幕新立未结承诺）与当前焦点强相关的人物关系、资产现状（非约定类要求净命中 >= 2 词或命中完整 key，防单泛词刷屏）。
     */
    static List<BibleFact> selectFactsForPlanning(StoryContextEntity story, List<BibleFact> activeFacts,
                                                  String focus, String protagonistName,
                                                  int startChapter, int maxChars) {
        return selectFactsForPlanning(story, activeFacts, focus, protagonistName, startChapter, maxChars, Set.of());
    }

    static List<BibleFact> selectFactsForPlanning(StoryContextEntity story, List<BibleFact> activeFacts,
                                                  String focus, String protagonistName,
                                                  int startChapter, int maxChars,
                                                  Set<String> excludeIdentityKeys) {
        List<BibleFact> pool = nonInitialFacts(activeFacts);
        if (pool.isEmpty() || maxChars <= 0) {
            return List.of();
        }
        Set<String> excluded = excludeIdentityKeys == null ? Set.of() : excludeIdentityKeys;
        Map<String, BibleFact> fixed = new LinkedHashMap<>();
        List<BibleFact> homeFacts = new ArrayList<>();
        for (BibleFact f : pool) {
            if (!f.isActive()) continue;
            String idKey = DynamicBible.identityKey(f);
            if (excluded.contains(idKey)) continue;
            String cat = StringUtils.defaultIfBlank(f.getCategory(), "OTHER").trim().toUpperCase(Locale.ROOT);
            String key = f.getKey().trim();
            if ("HOME".equals(cat) && StringUtils.isNotBlank(protagonistName)) {
                homeFacts.add(f);
                continue;
            }
            if ("IDENTITY".equals(cat) && StringUtils.isNotBlank(protagonistName)
                    && isCoreProtagonistOrHouseholdStatus(key, protagonistName)) {
                fixed.put(idKey, f);
            }
        }
        homeFacts.sort(Comparator.comparing(BibleFact::getChapterNo, Comparator.nullsLast(Comparator.reverseOrder())));
        for (int i = 0; i < Math.min(2, homeFacts.size()); i++) {
            BibleFact h = homeFacts.get(i);
            fixed.putIfAbsent(DynamicBible.identityKey(h), h);
        }

        // 剥离高频主角名后计算与当前排戏焦点（大纲段 + 上幕结果 + 作者要求）的净事项相关性，防止仅因主角名刷屏而全量涌入
        String netFocus = StringUtils.isNotBlank(protagonistName)
                ? StringUtils.defaultString(focus).replace(protagonistName, " ")
                : StringUtils.defaultString(focus);

        record ScoredFact(BibleFact fact, int tier, int score) {
        }
        List<ScoredFact> candidates = new ArrayList<>();
        for (BibleFact f : pool) {
            if (!f.isActive()) continue;
            String idKey = DynamicBible.identityKey(f);
            if (fixed.containsKey(idKey) || excluded.contains(idKey)) continue;
            String cat = StringUtils.defaultIfBlank(f.getCategory(), "OTHER").trim().toUpperCase(Locale.ROOT);
            // OTHER 与未命中身份规则的配角班级键不走泛词排戏注入，防止推测语或过期配角班级混入前提
            if ("OTHER".equals(cat)) continue;
            if ("IDENTITY".equals(cat) && keyLooksLikeNonProtagonistClass(f.getKey(), protagonistName)) continue;

            String factNetText = (f.getKey() + " " + f.getValue());
            if (StringUtils.isNotBlank(protagonistName)) {
                factNetText = factNetText.replace(protagonistName, " ");
            }
            int netScore = lexicalTokenHits(factNetText, netFocus);
            boolean exactKeyHit = netFocus.contains(f.getKey().trim());
            if (exactKeyHit) {
                netScore += 6;
            }
            boolean recentAgreement = "AGREEMENT".equals(cat) && f.getChapterNo() != null
                    && f.getChapterNo() > 0 && (startChapter - f.getChapterNo()) <= 6
                    && StringUtils.isNotBlank(protagonistName);
            boolean isAgreement = "AGREEMENT".equals(cat);
            // 非约定类事实要求更强净相关（>=2 命中或精确键命中），过滤早期陈旧低噪经营琐事
            int minRequiredScore = isAgreement ? 1 : 2;
            if (netScore < minRequiredScore && !recentAgreement) {
                continue;
            }
            int tier = isAgreement ? 1 : ("IDENTITY".equals(cat) || "HOME".equals(cat) ? 2 : 3);
            int recencyBonus = (f.getChapterNo() != null && startChapter - f.getChapterNo() <= 10) ? 2 : 0;
            int totalScore = netScore + (isAgreement ? 4 : 0) + (recentAgreement ? 2 : 0) + recencyBonus;
            candidates.add(new ScoredFact(f, tier, totalScore));
        }

        candidates.sort((a, b) -> {
            if (a.tier() != b.tier()) return Integer.compare(a.tier(), b.tier());
            if (a.score() != b.score()) return Integer.compare(b.score(), a.score());
            return Comparator.comparing((ScoredFact s) -> s.fact().getChapterNo(),
                    Comparator.nullsLast(Comparator.reverseOrder())).compare(a, b);
        });

        List<BibleFact> result = new ArrayList<>();
        int used = 0;
        for (BibleFact f : fixed.values()) {
            if (result.size() >= PLAN_FACTS_MAX_ITEMS) break;
            int len = f.getKey().length() + f.getValue().length() + 18;
            if (used + len > maxChars) continue;
            result.add(f.copy());
            used += len;
        }
        for (ScoredFact sf : candidates) {
            if (result.size() >= PLAN_FACTS_MAX_ITEMS) break;
            BibleFact f = sf.fact();
            int len = f.getKey().length() + f.getValue().length() + 18;
            if (used + len > maxChars) continue;
            result.add(f.copy());
            used += len;
        }
        return result;
    }

    private static boolean isCoreProtagonistOrHouseholdStatus(String key, String protagonistName) {
        if (StringUtils.isBlank(key)) return false;
        if (StringUtils.isNotBlank(protagonistName) && key.contains(protagonistName)) {
            return true;
        }
        if (key.contains("主角") || key.contains("主人公")) {
            return true;
        }
        return StringUtils.containsAny(key, "就业状态", "职业", "家庭", "一家")
                && (StringUtils.isBlank(protagonistName) || key.startsWith(protagonistName.substring(0, 1)));
    }

    private static boolean keyLooksLikeNonProtagonistClass(String key, String protagonistName) {
        if (StringUtils.isBlank(key) || !key.contains("班级")) return false;
        return StringUtils.isBlank(protagonistName) || !key.contains(protagonistName);
    }

    private static int lexicalTokenHits(String text, String context) {
        if (StringUtils.isBlank(text) || StringUtils.isBlank(context)) return 0;
        int hits = 0;
        for (String token : HistoryManuscriptLookupService.tokens(text)) {
            if (context.contains(token)) hits++;
        }
        return hits;
    }

    public static String currentOutlineSegmentText(StoryContextEntity story, List<ChapterSummaryEntity> history, int startChapter) {
        return arcContext(story, history, startChapter).outlineHint();
    }

    private static String segmentText(StoryContextEntity story, OutlineSegmentParser.OutlineSegment segment) {
        if (story == null || segment == null) return "";
        var spans = OutlineSegmentParser.parseRawSpans(story.getChapterGoal());
        for (var raw : spans.segments()) {
            if (raw.startChapter() == segment.startChapter() && raw.endChapter() == segment.endChapter()) {
                return story.getChapterGoal().substring(raw.startPos(), raw.endPos()).strip();
            }
        }
        return "";
    }

    static String outlineWindowText(StoryContextEntity story, List<ChapterSummaryEntity> history, int startChapter) {
        if (story == null || StringUtils.isBlank(story.getChapterGoal())) return "";
        return outlineWindowText(story, history, startChapter, arcContext(story, history, startChapter).alignment());
    }

    private static String outlineWindowText(StoryContextEntity story, List<ChapterSummaryEntity> history,
                                            int startChapter, StoryPacing.OutlineAlignment alignment) {
        if (story == null || StringUtils.isBlank(story.getChapterGoal())) return "";
        // 批次剩余章数可能远超这一幕，只取当前目标，窗口自身会带相邻段。
        var parsed = OutlineSegmentParser.parse(story.getChapterGoal());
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
                                             String insertBeforeLabel, BlockSpec... extras) {
        StringBuilder sb = new StringBuilder();
        StringBuilder stats = new StringBuilder();
        boolean extraInserted = false;
        for (BlockSpec b : packed.present()) {
            if (!extraInserted && b.label().equals(insertBeforeLabel)) {
                for (BlockSpec extra : extras) {
                    if (extra != null) appendRenderedBlock(sb, stats, extra.label(), extra.content());
                }
                extraInserted = true;
            }
            String content = packed.admitted().get(b.label());
            stats.append(b.label()).append('=').append(StringUtils.length(content)).append(' ');
            if (content == null) continue;
            if (!sb.isEmpty()) sb.append("\n\n");
            sb.append(content);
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
