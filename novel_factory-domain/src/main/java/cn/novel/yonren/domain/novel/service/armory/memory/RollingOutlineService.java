package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.StoryCommandAssembler;
import cn.novel.yonren.domain.novel.service.armory.plan.StoryPacing;
import cn.novel.yonren.domain.novel.service.armory.quality.NarrativeProgressionPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.UsedPatternPolicy;
import cn.novel.yonren.types.utils.JsonParseFallback;
import com.alibaba.fastjson2.JSON;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 滚动大纲服务：阶段蓝图的触发判断/窗口计算/prompt 组装/解析规整，纯函数无状态——
 * LLM 调用与落盘由蓝图节点与仓储承担。
 * 治长线漂移：近程记忆只有 5 章摘要，阶段方向原先只存在于静态大纲；
 * 每跨过阶段边界生成一版阶段蓝图链式锚定，生成输入固定四件套：
 * 原始大纲（北极星）+ 上一版蓝图（强制结转审计）+ 近章摘要 + 待回收伏笔。
 * 窗口规则：新书第一阶段默认 1-10 章；后续阶段以自然弧线决定终点，默认窗长 30-80 章。
 * 作者章段、归属卷与全书硬上限可收窄阶段；续写批次只确定需覆盖哪些章，不限定蓝图终点。
 */
@Service
@Slf4j
public class RollingOutlineService {

    /** 首阶段默认窗长（章）：唯一写死处，仅故事起步的首版蓝图使用 */
    public static final int STAGE_LENGTH = 10;
    /** 后续阶段窗长下限（章，含）：30 */
    public static final int MIN_STAGE_LENGTH = 30;
    /** 后续阶段窗长上限（章，含）：80 */
    public static final int MAX_STAGE_LENGTH = 80;
    /** 里程碑任务条数上限 */
    public static final int MAX_TASKS = 6;

    /**
     * **章级主线推进的排期窗**（章）。
     *
     * 阶段可覆盖至多 80 章，一次产出等量章级推进容易截断。
     * 蓝图先给出首窗，规划接近缺口时再根据最新正文记忆逐窗补齐。
     * 取 15 = 3 个标准计划段（段长 5 章）。
     */
    public static final int MAINLINE_WINDOW = 15;
    /** 阶段进入护栏条数上限 */
    public static final int MAX_ENTRY_CONSTRAINTS = 6;
    /** 阶段退出条件条数上限 */
    public static final int MAX_EXIT_CONDITIONS = 8;
    /** 结转任务条数上限 */
    public static final int MAX_CARRIED_TASKS = 8;
    /** 收官节点上限，避免模型不断追加新终局 */
    public static final int MAX_FINALE_BEATS = 12;
    /** 完结预算前置提前量（章）：距硬性完结上限 ≤ 该值时蓝图进入收官收敛（不再开新线/逐步清空终局节点） */
    public static final int CONVERGENCE_LEAD = 60;
    /** 卷窗长下限（章，含）：一次剧情移动（承转合）的最小体量 */
    public static final int MIN_VOLUME_LENGTH = 300;
    /** 卷窗长上限（章，含）：单卷最大体量（超限由末卷收敛排布消化） */
    public static final int MAX_VOLUME_LENGTH = 800;
    /** 卷内"承转合"节拍条数上限 */
    public static final int MAX_VOLUME_BEATS = 4;
    /** 卷内弧清单条数上限 */
    public static final int MAX_VOLUME_ARC_PLAN = 8;
    /** 卷结束条件条数上限 */
    public static final int MAX_VOLUME_EXIT_CONDITIONS = 8;
    /** 卷级伏笔种子条数上限 */
    public static final int MAX_VOLUME_SEEDS = 8;
    /** 蓝图生成回看的近章摘要数 */
    public static final int BLUEPRINT_SUMMARY_COUNT = 10;

    private static final JsonMapper BLUEPRINT_MAPPER = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private String mainLineExample(int start, int end) {
        List<StageBlueprintEntity.MainLineBeat> example = new ArrayList<>();
        for (int no = start; no <= end; no++) {
            example.add(new StageBlueprintEntity.MainLineBeat(no,
                    "【从允许的剧情线中选一】第" + no + "章独有的具体选择、局面变化及后续影响（替换占位内容）"));
        }
        return JSON.toJSONString(example);
    }

    private String mainLineRequirements(int start, int end) {
        int count = Math.max(1, end - start + 1);
        StringBuilder sb = new StringBuilder();
        sb.append("\n【附近章节参考预排】\n")
                .append("1. 为第 ").append(start).append("–").append(end).append(" 章给出可调整的参考预排（共 ")
                .append(count).append(" 条，章号连续）；\n")
                .append("2. 每条用 1 句话写明人物选择、关键转折或新变化，相邻两章不雷同，不写成空洞套话；\n")
                .append("3. 可按需标注【主线】/【成长】/【暗线】/【关系】，不设固定配比或连排禁令，以故事自然推进为准；\n")
                .append("4. 预排仅作方向参考，后续规划可顺着已写正文实际结果自然调整；\n")
                .append("5. 不要输出 Markdown，不要输出解释文字。\n");
        return sb.toString();
    }

    /**
     * 触发判断：无蓝图，或最新蓝图的覆盖区间未及下一章（跨过阶段边界即生成新版）
     */
    public boolean needsGeneration(List<StageBlueprintEntity> blueprints, int nextChapterNo) {
        return stageAt(blueprints, nextChapterNo) == null;
    }

    public StageBlueprintEntity latestOf(List<StageBlueprintEntity> blueprints) {
        if (blueprints == null || blueprints.isEmpty()) {
            return null;
        }
        return blueprints.get(blueprints.size() - 1);
    }

    /**
     * 计算下一版蓝图的窗口：
     * ① 真正从第 1 章起步才使用固定首窗；老故事没有蓝图时从下一未写章开始。
     * ② 有前版时接续其终点，但不跨回已经写完的章段。
     */
    public StageWindow nextWindow(StageBlueprintEntity previous, int nextChapterNo) {
        if (previous == null) {
            return nextChapterNo == 1 ? StageWindow.fixed(1, 1) : StageWindow.adaptive(1, nextChapterNo);
        }
        int prevEnd = previous.getEndChapter() != null ? previous.getEndChapter() : nextChapterNo - 1;
        int stageNo = previous.getStageNo() == null ? 1 : previous.getStageNo() + 1;
        return StageWindow.adaptive(stageNo, Math.max(nextChapterNo, prevEnd + 1));
    }

    /**
     * 蓝图窗口：fixed 表示窗长由默认值写死；adaptive 表示终点由模型按弧线自定（30-80 章钳制）
     */
    public record StageWindow(int stageNo, int startChapter, boolean adaptive) {

        public static StageWindow fixed(int stageNo, int startChapter) {
            return new StageWindow(stageNo, startChapter, false);
        }

        public static StageWindow adaptive(int stageNo, int startChapter) {
            return new StageWindow(stageNo, startChapter, true);
        }
    }

    /**
     * 批次计划分段：一段 = 一批连续章节 + 归属的阶段蓝图（可为 null，无蓝图模式）
     */
    public record StageSegment(int startChapter, int endChapter, StageBlueprintEntity blueprint) {
    }

    /**
     * 批次分段严格裁剪到实际批次范围；缺口用上一版作软参考，不提前透出未来蓝图。
     * 无任何蓝图时返回整批单段（blueprint=null，走无蓝图模式）
     */
    public List<StageSegment> segmentBatch(List<StageBlueprintEntity> blueprints, int batchStart, int batchEnd) {
        if (batchEnd < batchStart) {
            return List.of();
        }
        List<StageSegment> segments = new ArrayList<>();
        int cursor = batchStart;
        while (cursor <= batchEnd) {
            StageBlueprintEntity covering = stageAt(blueprints, cursor);
            int end = covering == null ? (int) Math.min(batchEnd, nextStageStart(blueprints, cursor) - 1)
                    : Math.min(batchEnd, covering.getEndChapter());
            segments.add(new StageSegment(cursor, end,
                    covering == null ? stageBefore(blueprints, cursor) : covering));
            if (end == batchEnd) {
                break;
            }
            cursor = end + 1;
        }
        return segments;
    }

    public StageBlueprintEntity stageAt(List<StageBlueprintEntity> blueprints, int chapterNo) {
        if (blueprints != null) {
            for (StageBlueprintEntity stage : blueprints) {
                if (stage != null && stage.getStartChapter() != null && stage.getEndChapter() != null
                        && stage.getStartChapter() <= chapterNo && chapterNo <= stage.getEndChapter()) {
                    return stage;
                }
            }
        }
        return null;
    }

    /** 缺口仅允许以上一版作软参考，不能提前使用尚未开始的蓝图。 */
    public StageBlueprintEntity stageBefore(List<StageBlueprintEntity> blueprints, int chapterNo) {
        StageBlueprintEntity previous = null;
        if (blueprints != null) {
            for (StageBlueprintEntity stage : blueprints) {
                if (stage != null && stage.getEndChapter() != null && stage.getEndChapter() < chapterNo
                        && (previous == null || stage.getEndChapter() > previous.getEndChapter())) {
                    previous = stage;
                }
            }
        }
        return previous;
    }

    private long nextStageStart(List<StageBlueprintEntity> blueprints, int chapterNo) {
        long next = (long) Integer.MAX_VALUE + 1;
        if (blueprints != null) {
            for (StageBlueprintEntity stage : blueprints) {
                if (stage != null && stage.getStartChapter() != null && stage.getEndChapter() != null
                        && stage.getStartChapter() <= stage.getEndChapter() && stage.getStartChapter() > chapterNo) {
                    next = Math.min(next, stage.getStartChapter());
                }
            }
        }
        return next;
    }

    /** 批次不参与窗口预算。作者段、实际归属卷及全书上限优先于标准窗长。 */
    public record StageScope(StageWindow window, EndBounds bounds, Integer hardTotal,
                             OutlineSegmentParser.Outline outline, VolumeBlueprintEntity volume,
                             VolumeBlueprintEntity.ArcPlan arc) {
    }

    public record EndBounds(int min, int max) {
        int clamp(Integer proposed) {
            return proposed == null ? min : Math.max(min, Math.min(max, proposed));
        }
    }

    public StageScope stageScope(StageWindow window, Integer hardTotal,
                                 OutlineSegmentParser.Outline outline, VolumeBlueprintEntity volume) {
        int start = window.startChapter();
        if (!covers(volume, start)) {
            volume = null;
        }
        int ceiling = Math.min(bookEnd(hardTotal), outlineVolumeEnd(outline, start));
        if (volume != null) {
            ceiling = Math.min(ceiling, volume.getEndChapter());
        }
        OutlineSegmentParser.OutlineSegment segment = outline.segmentFor(start);
        if (segment != null) {
            ceiling = Math.min(ceiling, segment.endChapter());
        } else {
            for (var later : outline.segments()) {
                if (later.startChapter() > start) {
                    ceiling = Math.min(ceiling, later.startChapter() - 1);
                }
            }
        }
        // 卷弧是预计预算，只有完整且恰好铺满本卷时才有可信的章号映射。
        // 有明确作者段时优先跟随作者边界，不用模型估算再切碎该段。
        ArcWindow arc = arcAt(volume, start);
        if (arc != null && segment == null) {
            ceiling = Math.min(ceiling, arc.endChapter());
        }
        int maxEnd = Math.min(ceiling, addLength(start, window.adaptive() ? MAX_STAGE_LENGTH : STAGE_LENGTH));
        int minEnd = window.adaptive() ? Math.min(maxEnd, addLength(start, MIN_STAGE_LENGTH)) : maxEnd;
        if (arc != null && maxEnd > arc.endChapter()) {
            arc = null; // 作者段优先时，不能给跨弧的阶段硬绑起点的模型弧号。
        }
        return new StageScope(window, new EndBounds(minEnd, maxEnd), hardTotal, outline, volume,
                arc == null ? null : arc.plan());
    }

    private record ArcWindow(VolumeBlueprintEntity.ArcPlan plan, int endChapter) {}

    private ArcWindow arcAt(VolumeBlueprintEntity volume, int start) {
        if (volume == null || volume.getArcPlan() == null || volume.getArcPlan().isEmpty()) {
            return null;
        }
        long cursor = volume.getStartChapter();
        ArcWindow result = null;
        Integer previousNo = null;
        for (var arc : volume.getArcPlan()) {
            if (arc == null || arc.getArcNo() == null || arc.getArcNo() <= 0 || arc.getEstimatedChapters() == null
                    || arc.getEstimatedChapters() <= 0 || (previousNo != null && arc.getArcNo() <= previousNo)) {
                return null;
            }
            long end = cursor + arc.getEstimatedChapters() - 1;
            if (end > volume.getEndChapter()) {
                return null;
            }
            if (cursor <= start && start <= end) {
                result = new ArcWindow(arc, (int) end);
            }
            previousNo = arc.getArcNo();
            cursor = end + 1;
        }
        return cursor == (long) volume.getEndChapter() + 1 ? result : null;
    }

    private static int bookEnd(Integer hardTotal) {
        return hardTotal != null && hardTotal > 0 ? hardTotal : Integer.MAX_VALUE;
    }

    private static int addLength(int start, int length) {
        return (int) Math.min((long) start + length - 1, Integer.MAX_VALUE);
    }

    private static int outlineVolumeEnd(OutlineSegmentParser.Outline outline, int chapterNo) {
        var authorVolume = outline.volumeFor(chapterNo);
        if (authorVolume != null) {
            return authorVolume.endChapter();
        }
        int ceiling = Integer.MAX_VALUE;
        for (var later : outline.volumes()) {
            if (later.startChapter() > chapterNo) {
                ceiling = Math.min(ceiling, later.startChapter() - 1);
            }
        }
        return ceiling;
    }

    /**
     * 组装蓝图生成 prompt（无硬性完结上限）：委托 hardTotal=null
     */
    public String buildGenerationPrompt(StoryContextEntity storyContext,
                                        StageBlueprintEntity previous,
                                        List<ChapterSummaryEntity> summaries,
                                        List<String> foreshadowLines,
                                        StageWindow window,
                                        int batchEnd) {
        return buildGenerationPrompt(storyContext, previous, summaries, foreshadowLines, window, batchEnd, null);
    }

    /**
     * 组装蓝图生成 prompt：输入四件套 + 反配额约束 + 结转审计要求。
     * 旧签名保留 batchEnd 参数，但续写批末不再限制阶段终点。
     * hardTotal 为全书硬性完结上限（null=未强制）：非空时把上限注入完结契约，并在
     * ① 距上限 ≤ CONVERGENCE_LEAD 时进入收官收敛（不再开新线、逐步清空终局节点）；
     * ② 本阶段窗口直达上限时强制收官卷（finalVolumeDeclared=true + EPILOGUE + 终局节点全部完成）。
     */
    public String buildGenerationPrompt(StoryContextEntity storyContext,
                                        StageBlueprintEntity previous,
                                        List<ChapterSummaryEntity> summaries,
                                        List<String> foreshadowLines,
                                        StageWindow window,
                                        int batchEnd,
                                        Integer hardTotal) {
        // 无当前卷调用：退化两段式（存量故事/卷生成失败），不注入卷方向锚
        return buildGenerationPrompt(storyContext, previous, summaries, foreshadowLines,
                window, batchEnd, hardTotal, null);
    }

    /**
     * 组装弧（阶段蓝图）生成 prompt（八参：携带当前卷）。在【上一版阶段蓝图】前插入【所属卷方向锚】：
     * 卷是全书长期锚，弧在其窗口内行使阶段蓝图职责——把卷主旨/承转合/卷内弧清单注入，锚定本弧的全局位置；
     * prompt 末尾同时给出弧归属的 JSON 字段（volumeNo/volumeTitle/arcNo/arcGoal）供模型回填卷内序号。
     */
    public String buildGenerationPrompt(StoryContextEntity storyContext,
                                        StageBlueprintEntity previous,
                                        List<ChapterSummaryEntity> summaries,
                                        List<String> foreshadowLines,
                                        StageWindow window,
                                        int batchEnd,
                                        Integer hardTotal,
                                        VolumeBlueprintEntity volume) {
        var outline = OutlineSegmentParser.parse(storyContext == null ? null : storyContext.getChapterGoal());
        return buildGenerationPrompt(storyContext, previous, summaries, foreshadowLines,
                stageScope(window, hardTotal, outline, volume), null);
    }

    public String buildGenerationPrompt(StoryContextEntity storyContext, StageBlueprintEntity previous,
                                        List<ChapterSummaryEntity> summaries, List<String> foreshadowLines,
                                        StageScope scope, StoryVO.StoryFeatures features) {
        StageWindow window = scope.window();
        Integer hardTotal = scope.hardTotal();
        VolumeBlueprintEntity volume = scope.volume();
        int minEnd = scope.bounds().min();
        int maxEnd = scope.bounds().max();
        int exampleEnd = scope.bounds().clamp(addLength(window.startChapter(), 45));
        StringBuilder sb = new StringBuilder();
        sb.append("你是一名资深小说主编，负责为长篇连载制定阶段蓝图（滚动大纲），保证长线剧情不偏离主线。\n\n");
        sb.append(NarrativeProgressionPolicy.guidance());
        appendCoreAdvantageDiscipline(sb, features);
        String usedPatterns = UsedPatternPolicy.render(summaries, window.startChapter(), UsedPatternPolicy.PLAN_LOOKBACK);
        if (StringUtils.isNotBlank(usedPatterns)) {
            sb.append(usedPatterns).append("\n");
        }

        sb.append("【故事大纲】\n").append(nullToBlank(storyContext == null ? null : storyContext.getOutline())).append("\n");
        sb.append("\n【主人公】\n").append(nullToBlank(storyContext == null ? null : storyContext.getProtagonist())).append("\n");

        // 时序锚：把主角当前年龄摆进蓝图决策视野。蓝图是"里程碑/悬念档位/退出条件"的
        // 源头——若蓝图自己就产出"婴儿完成数论验证"这类超龄里程碑，下游计划层无论怎样都会照抄。
        // 无年龄事实时不渲染（不编造）；新书首段还没有摘要，用设定兜底锚顶上（否则首个蓝图零年龄约束）。
        String timeAnchor = ConsistencyIndexService.renderTimeAnchor(summaries);
        if (StringUtils.isBlank(timeAnchor) && storyContext != null) {
            timeAnchor = ConsistencyIndexService.renderSettingsAgeAnchorIfNoSummaries(summaries,
                    storyContext.getWorldSetting(), storyContext.getProtagonist(), storyContext.getOutline());
        }
        if (StringUtils.isNotBlank(timeAnchor)) {
            sb.append("\n").append(timeAnchor).append("\n");
        }

        if (volume != null) {
            sb.append("\n【所属卷方向锚】（本弧所在的卷——全书长期锚，本弧必须在其框架内推进）\n");
            sb.append("当前所在第 ").append(volume.getVolumeNo()).append(" 卷《")
                    .append(nullToBlank(volume.getTitle())).append("》（第 ")
                    .append(volume.getStartChapter()).append("-")
                    .append(volume.getEndChapter()).append(" 章）。\n");
            sb.append("卷主旨：").append(nullToBlank(volume.getThemeShift())).append("\n");
            if (volume.getBeats() != null && !volume.getBeats().isEmpty()) {
                sb.append("卷承转合：").append(String.join("；", volume.getBeats())).append("\n");
            }
            if (volume.getSeeds() != null && !volume.getSeeds().isEmpty()) {
                sb.append("卷级伏笔（滚向卷尾回收）：").append(String.join("；", volume.getSeeds())).append("\n");
            }
            if (volume.getArcPlan() != null && !volume.getArcPlan().isEmpty()) {
                sb.append("卷内弧清单（含弧预算，规划阶段窗口时对齐）：");
                for (VolumeBlueprintEntity.ArcPlan arc : volume.getArcPlan()) {
                    if (arc != null && StringUtils.isNotBlank(arc.getOneLineGoal())) {
                        sb.append("【弧").append(arc.getArcNo()).append("】").append(arc.getOneLineGoal());
                        if (arc.getEstimatedChapters() != null) {
                            sb.append("（预计 ").append(arc.getEstimatedChapters()).append(" 章）");
                        }
                        if (StringUtils.isNotBlank(arc.getTurningPoint())) {
                            sb.append("〔转折：").append(arc.getTurningPoint()).append("〕");
                        }
                        sb.append("；");
                    }
                }
                sb.append("\n");
            }
            if (scope.arc() != null) {
                sb.append("阶段起点所在的卷内弧：第 ").append(scope.arc().getArcNo()).append(" 弧，")
                        .append(nullToBlank(scope.arc().getOneLineGoal())).append("。\n");
            }
            if (isFinalVolume(volume, hardTotal)) {
                sb.append("本弧位于全书末卷：较卷级粗收敛更细地清空终局——本弧内不得再开辟新的远期主线/势力/设定，")
                        .append("终局节点的推进应按弧内窗口逐步收窄，为到硬性完结上限自然收束留足窗口；严禁拖戏或注水。\n");
            }
        }

        // 进度对齐块：本阶段窗口覆盖的大纲段与里程碑——蓝图任务必须服务大纲路标。
        // 此前 chapterGoal（作者的分章预算）从不进蓝图 prompt，规划层在 4 岁旧城街区上写"9 岁华杯赛"路标而无人对表。
        // chapterGoal 无结构（散文大纲/解析失败）时豁免——与体检的进度对齐指标同源同容错。
        // 大纲重锚：正文实际时间与大纲预算不一致时，按正文锚点整体平移，
        // 学校线里程碑锚在年龄上，硬追日历等于永远执行"未到期"的路标）——大纲段的时间预算按正文
        // 实际锚点**整体平移**后作为本阶段执行时间线：学校线里程碑保留顺序随实际时间滑动；
        // 设定中锚定具体年代的真实历史事件不随平移（它们锚定真实年份，正文迟早会走到）。同一次生成内所有段
        // 共用同一个平移量（从段首所在段计算），段间距不得被压乱。
        OutlineSegmentParser.Outline outline = scope.outline();
        StoryPacing.OutlineAlignment alignment = StoryPacing.align(outline, window.startChapter(), summaries);
        OutlineSegmentParser.OutlineSegment segment = outline.segmentFor(window.startChapter());
        if (segment != null && maxEnd >= window.startChapter()) {
            if (alignment.isBehind()) {
                OutlineSegmentParser.OutlineSegment active = alignment.activeSegment();
                OutlineSegmentParser.OutlineSegment next = alignment.nextSegment() != null ? alignment.nextSegment() : segment;
                sb.append("\n【大纲当前章段路标·实写落后于大纲章号】\n");
                sb.append("当前实写所处段：第 ").append(active.startChapter()).append("-")
                        .append(active.endChapter()).append(" 章（已超出原章预算 ")
                        .append(alignment.overdueChapters()).append(" 章）");
                String activeTag = StringUtils.defaultIfBlank(active.timeLabel(), active.stageTag());
                if (StringUtils.isNotBlank(activeTag)) {
                    sb.append("〔").append(activeTag).append("〕");
                }
                sb.append("：").append(active.milestone()).append("\n");
                sb.append("待追齐的目标段：第 ").append(next.startChapter()).append("-")
                        .append(next.endChapter()).append(" 章");
                String nextTag = StringUtils.defaultIfBlank(next.timeLabel(), next.stageTag());
                if (StringUtils.isNotBlank(nextTag)) {
                    sb.append("〔").append(nextTag).append("〕");
                }
                sb.append("：").append(next.milestone()).append("\n");
                if (next.startChapter() != segment.startChapter() || next.endChapter() != segment.endChapter()) {
                    sb.append("按章号对应的目标段：第 ").append(segment.startChapter()).append("-")
                            .append(segment.endChapter()).append(" 章：").append(segment.milestone()).append("\n");
                }
                if (StringUtils.isNotBlank(alignment.basis())) {
                    sb.append("进度对齐依据：").append(alignment.basis()).append("\n");
                }
                if (StringUtils.isNotBlank(alignment.actualSnapshot())) {
                    sb.append("当前正文实写快照：").append(alignment.actualSnapshot()).append("\n");
                }
                sb.append("规划引导：新阶段蓝图须先安排当前实写所处段的收束与自然时间/阶段跳跃，再正式进入待追齐目标段；")
                        .append("在完成明确过渡前，不得将目标段中未到期的年代、年龄、境界或身份提前硬塞入当前阶段。\n");
            } else {
                Integer anchorYear = StoryPacing.latestAnchorYear(summaries);
                Integer anchorAge = StoryPacing.latestAnchorAge(summaries);
                sb.append("\n【大纲当前章段路标】第 ").append(segment.startChapter()).append("-")
                        .append(segment.endChapter()).append(" 章：").append(segment.milestone()).append("\n");
                if (StringUtils.isNotBlank(segment.timeLabel())) {
                    sb.append("作者原大纲时间范围：").append(segment.timeLabel()).append("\n");
                }
                if (anchorYear != null || anchorAge != null) {
                    sb.append("当前正文可信实际时点：")
                            .append(anchorYear == null ? "" : anchorYear + " 年")
                            .append(anchorYear != null && anchorAge != null ? " / " : "")
                            .append(anchorAge == null ? "" : anchorAge + " 岁")
                            .append("（供把握节奏参考，不强行平移作者原年份或按章数插值）。\n");
                }
            }
        }

        sb.append("\n【上一版阶段蓝图】\n");
        if (previous == null) {
            sb.append("（无——这是第一版阶段蓝图）\n");
        } else {
            sb.append("阶段目标：").append(nullToBlank(previous.getStageGoal())).append("\n");
            if (previous.getTasks() != null) {
                for (String task : previous.getTasks()) {
                    sb.append("- ").append(task).append("\n");
                }
            }
            if (previous.getCarriedTasks() != null && !previous.getCarriedTasks().isEmpty()) {
                sb.append("\n【上一版遗留参考】（仅延续仍与当前实写主线相关的事项，已随剧情转向失效的可自然淡出）\n");
                for (StageBlueprintEntity.CarriedTaskEntity task : previous.getCarriedTasks()) {
                    if (task == null || StringUtils.isBlank(task.getContent())) {
                        continue;
                    }
                    sb.append("- [").append(StringUtils.defaultIfBlank(task.getStatus(), "进行中")).append("] ")
                            .append(task.getContent().trim());
                    if (StringUtils.isNotBlank(task.getNote())) {
                        sb.append("（").append(task.getNote().trim()).append("）");
                    }
                    sb.append("\n");
                }
            }
            if (previous.getExitResults() != null && !previous.getExitResults().isEmpty()) {
                sb.append("\n【上一阶段退出条件核验】（供参考，与最新实写冲突或已失效的预期无需强行补做）\n");
                for (StageBlueprintEntity.ExitConditionResult result : previous.getExitResults()) {
                    if (Boolean.TRUE.equals(result.getMet())) {
                        sb.append("- 已达成：").append(nullToBlank(result.getCondition()))
                                .append("（证据：第").append(result.getChapterNo()).append("章「")
                                .append(nullToBlank(result.getEvidence())).append("」）\n");
                    } else if (result.getMet() == null) {
                        sb.append("- 待核，先查明实际进展，不重复兑现：").append(nullToBlank(result.getCondition())).append("\n");
                    } else {
                        sb.append("- 未达成：").append(nullToBlank(result.getCondition()))
                                .append("（缺口：").append(nullToBlank(result.getNote())).append("）\n");
                    }
                }
            }
            if (StringUtils.isNotBlank(previous.getStageReport())) {
                sb.append("\n【上一阶段节奏报告】（机械统计，供本阶段规划校准）\n")
                        .append(previous.getStageReport()).append("\n");
            }
        }

        sb.append("\n【近章剧情摘要】（截至当前进度的实际情况）\n");
        List<ChapterSummaryEntity> recent = recentSummaries(summaries);
        if (recent.isEmpty()) {
            sb.append("（尚无章节摘要——本蓝图完全依据故事大纲制定）\n");
        } else {
            for (ChapterSummaryEntity summary : recent) {
                sb.append("- 第").append(summary.getChapterNo()).append("章《").append(nullToBlank(summary.getTitle()))
                        .append("》：").append(nullToBlank(summary.getSummary())).append("\n");
            }
        }

        sb.append("\n【当前待回收伏笔】\n");
        if (foreshadowLines == null || foreshadowLines.isEmpty()) {
            sb.append("（暂无）\n");
        } else {
            for (String line : foreshadowLines) {
                sb.append("- ").append(line).append("\n");
            }
        }

        sb.append("\n【篇幅与完结契约】\n");
        if (previous == null) {
            sb.append("这是首版蓝图。请根据故事大纲给出 estimatedTotalChapters（预计总章数），它只是估算，不是硬性完结章号。\n");
        } else {
            sb.append("预计总章数：").append(previous.getEstimatedTotalChapters() == null ? "未设定" : previous.getEstimatedTotalChapters())
                    .append("；当前阶段：").append(StringUtils.defaultString(previous.getStoryPhase(), "NORMAL"))
                    .append("；已声明收官卷：").append(Boolean.TRUE.equals(previous.getFinalVolumeDeclared()) ? "是" : "否").append("\n");
            if (previous.getRemainingFinaleBeats() != null && !previous.getRemainingFinaleBeats().isEmpty()) {
                sb.append("尚未完成的终局节点：").append(String.join("、", previous.getRemainingFinaleBeats())).append("\n");
            }
        }
        sb.append("预计总章数必须给出合理整数；同时给出 estimatedRemainingChaptersMin/Max。只有所有终局节点完成后才允许 remainingFinaleBeats 为空，禁止仅因达到预计章数就完结。\n");

        if (hardTotal != null && hardTotal > 0) {
            sb.append("全书硬性完结上限：第 ").append(hardTotal).append(" 章。任何阶段的 endChapter 与章节规划都不得超出该章；")
                    .append("剧情必须在此上限前自然收束，禁止为逼近上限而开新的远期主线、新增主要反派或长期支线。\n");
        }
        {
            // 直达上限（本窗口终点被机械收束到硬上限）才算全书最后一阶段；收敛以距上限剩余预算判断
            boolean reachingCap = hardTotal != null && hardTotal > 0 && minEnd == hardTotal;
            boolean converging = hardTotal != null && hardTotal > 0
                    && hardTotal - window.startChapter() <= CONVERGENCE_LEAD;
            if (reachingCap) {
                sb.append("本阶段将直达完结上限第 ").append(hardTotal).append(" 章，是全书最后一个阶段：finalVolumeDeclared 必须为 true，")
                        .append("storyPhase 必须为 EPILOGUE，remainingFinaleBeats 必须安排在本阶段内全部完成并清空；")
                        .append("不得再新增任何终局节点、新角色或新设定。\n");
            } else if (converging) {
                sb.append("距硬性完结上限第 ").append(hardTotal).append(" 章已不足 ").append(CONVERGENCE_LEAD)
                        .append(" 章，本阶段起进入收官收敛：不再开启新的长距离主线/势力/设定，")
                        .append("冲突规模宜随剩余预算递减，remainingFinaleBeats 需逐步清空，为到限自然收束留出窗口，严禁拖戏或注水。\n");
            }
        }

        sb.append("\n【阶段窗口】\n");
        if (!window.adaptive()) {
            sb.append("本阶段窗口由系统默认值固定：第 ").append(window.startChapter())
                    .append("-").append(maxEnd)
                    .append(" 章（若遇作者段、卷末或全书上限，以实际硬边界为准）。\n");
        } else if (minEnd == maxEnd) {
            sb.append("本阶段起点为第 ").append(window.startChapter())
                    .append(" 章；受有效弧窗边界约束，endChapter 必须为 ").append(maxEnd).append("。\n");
        } else {
            sb.append("本阶段起点为第 ").append(window.startChapter()).append(" 章，终点请根据本阶段任务的自然弧线设定。")
                    .append("窗长约束 30-80 章，受有效弧窗边界约束：endChapter 必须落在 ")
                    .append(minEnd).append("~").append(maxEnd).append(" 之间。上一版遗留任务如仍在推进，窗口应为其预留空间。\n");
        }
        sb.append("续写批次长度不是阶段终点；不得因批次短就强行收束主线或回收待定伏笔。\n");

        sb.append("\n【任务】");
        if (window.adaptive()) {
            sb.append("为第 ").append(window.startChapter()).append(" 章起（第 ").append(window.stageNo())
                    .append(" 阶段）制定阶段蓝图，窗口终点按上方约束自行设定。\n");
        } else {
            sb.append("为第 ").append(window.startChapter()).append("-").append(maxEnd)
                    .append(" 章（第 ").append(window.stageNo()).append(" 阶段）制定阶段蓝图。\n");
        }
        sb.append("\n【要求】\n")
                .append("1. stageGoal：1-2 句，描述本阶段结束时故事希望抵达的自然状态，服务于作者故事大纲方向。\n")
                .append("2. tasks：若干条状态型里程碑（按实际内容增减，不设固定条数或活动配额），写清关系、认知或局面的实质变化，取词贴合题材。\n")
                .append("3. carriedTasks：仅在上一版仍有与当前主线相关的未完成事项时给出结转说明，已因剧情转向自然淡出可直接省略；无上一版填 []。\n")
                .append("4. 待回收伏笔仅在剧情自然契合时编入本阶段，不强行清账。\n")
                .append("5. entryConstraints：只列已由设定或实写前情确认的入场事实，无则 []；与旧蓝图冲突时以最新实写为准。\n")
                .append("6. exitConditions：可选，用简短句描述本阶段自然预期状态（不预设台词原文、精确次数或实现细节，不设固定条数）。\n")
                .append("7. storyPhase 填 NORMAL/PREPARATION/ESCALATION/WAR/RESOLUTION/EPILOGUE；")
                .append("finalVolumeDeclared 仅在进入收官卷时为 true；remainingFinaleBeats 列出收官前尚待解决的主要矛盾，无则 []。\n")
                .append("8. coreSuspense / suspenseLadder（均可选）：概括核心悬念与大致方向参考，不设固定档数，不作逐章机械比对。\n")
                .append("9. 里程碑与预排须尊重角色当前的年龄、生理、身份和既定能力边界，不凭空越级也不抹平设定已明确赋予的优势。\n")
                .append("10. stageEndYear / stageEndAge（可选）：仅当作品存在明确年代与年龄线时按自然剧情预估，无明确历法时省略。\n")
                .append("11. 不要输出 Markdown，不要输出解释文字。\n");

        int mainLineEnd = Math.min(exampleEnd, addLength(window.startChapter(), MAINLINE_WINDOW));
        sb.append("\nmainLineByChapter（可选附近参考预排）：与蓝图一次输出，覆盖实际 endChapter 内的前 ")
                .append(MAINLINE_WINDOW).append(" 章（较短阶段覆盖全部），供后续章节灵活参考与调整。\n")
                .append(mainLineRequirements(window.startChapter(), mainLineEnd));
        sb.append("\n请严格按照以下 JSON 格式输出：\n")
                .append("{\"stageNo\":").append(window.stageNo())
                .append(",\"startChapter\":").append(window.startChapter())
                .append(",\"endChapter\":").append(exampleEnd)
                .append(",\"storyPhase\":").append(hardTotal != null && hardTotal > 0 && exampleEnd == hardTotal
                        ? "\"RESOLUTION\",\"finalVolumeDeclared\":true" : "\"PREPARATION\",\"finalVolumeDeclared\":false")
                .append(",\"remainingFinaleBeats\":[],\"completedFinaleBeats\":[]")
                .append(",\"volumeNo\":").append(volume == null ? null : volume.getVolumeNo())
                .append(",\"volumeTitle\":").append(JSON.toJSONString(volume == null ? null : volume.getTitle()))
                .append(",\"arcNo\":").append(scope.arc() == null ? (volume == null ? null : 1) : scope.arc().getArcNo())
                .append(",\"arcGoal\":").append(JSON.toJSONString(scope.arc() == null
                        ? (volume == null ? null : "本弧一句话目标（对应卷内弧清单）") : scope.arc().getOneLineGoal()))
                .append(",\"stageGoal\":\"阶段目标\",\"tasks\":[\"里程碑1\"],")
                .append("\"coreSuspense\":\"本书核心悬念一句话\",")
                .append("\"suspenseLadder\":[\"档位1（完全不知）\",\"档位2（可观察的中间态）\",\"档位3（彻底摊牌）\"],")
                .append("\"entryConstraints\":[\"本阶段开始时应成立的局面1\"],")
                .append("\"exitConditions\":[\"可核对的达成谓词1\"],")
                .append("\"mainLineByChapter\":").append(mainLineExample(window.startChapter(), mainLineEnd)).append(",")
                .append("\"carriedTasks\":[{\"content\":\"上一版任务\",\"status\":\"完成\",\"note\":\"说明\"}]}");
        return sb.toString();
    }

    /**
     * 解析模型输出并规整（无硬性完结上限）：委托 hardTotal=null
     */
    public StageBlueprintEntity parse(String raw, StageBlueprintEntity previous, int nextChapterNo, int batchEnd) {
        return parse(raw, previous, nextChapterNo, batchEnd, null);
    }

    /** 批末参数仅保留调用兼容，不参与窗口钳制。 */
    public StageBlueprintEntity parse(String raw, StageBlueprintEntity previous, int nextChapterNo, int batchEnd,
                                      Integer hardTotal) {
        return parse(raw, previous, stageScope(nextWindow(previous, nextChapterNo), hardTotal,
                OutlineSegmentParser.Outline.EMPTY, null), null);
    }

    public StageBlueprintEntity parse(String raw, StageBlueprintEntity previous, StageScope scope,
                                      StoryVO.StoryFeatures features) {
        StageBlueprintEntity blueprint = normalize(
                JsonParseFallback.parse(raw, this::readBlueprint), previous, scope);
        for (String condition : absoluteAdvantageBans(blueprint, features)) {
            log.warn("阶段蓝图第{}阶段生成了疑似全程禁用核心优势的退出条件（仅告警，保留原条件）：{}",
                    blueprint.getStageNo(), condition);
        }
        return blueprint;
    }

    private static void appendCoreAdvantageDiscipline(StringBuilder prompt, StoryVO.StoryFeatures features) {
        if (features == null || !Boolean.TRUE.equals(features.getHasCheatMechanism())) {
            return;
        }
        String name = StoryCommandAssembler.mechanismIdentifier(features.getCheatMechanismName());
        prompt.append("\n【核心优势纪律】主角具备作者已明确的核心优势")
                .append(name == null ? "" : "（" + name + "）")
                .append("。可隐藏来源、以符合外在年龄和身份的方式行动；认知/信息差与当场破局不必公开机制。")
                .append("除非作者已明确封印、失效或限定使用情境，不要新增要求全阶段完全禁用该优势的退出条件；")
                .append("不要改写已存在的作者条件，也不要为体现优势而增加配额或提前揭示秘密。\n");
    }

    /** 只识别无条件、明确禁用优势的完整谓词；限场/隐藏来源/引用他人说法均不作判定。 */
    static List<String> absoluteAdvantageBans(StageBlueprintEntity blueprint, StoryVO.StoryFeatures features) {
        if (blueprint == null || blueprint.getExitConditions() == null
                || features == null || !Boolean.TRUE.equals(features.getHasCheatMechanism())) {
            return List.of();
        }
        String name = StoryCommandAssembler.mechanismIdentifier(features.getCheatMechanismName());
        String ability = "(?:未来信息|前世记忆|重生记忆|金手指|核心能力|核心优势|系统能力"
                + (name == null ? "" : "|" + java.util.regex.Pattern.quote(name)) + ")";
        String subject = "(?:(?:主角|主人公|本阶段|此阶段|整个阶段|本卷)\\s*){0,2}";
        String total = "(?:全程|完全|一律|绝对|永远|永久|始终|任何时候都)";
        String deny = "(?:不得|禁止|不许|不能)\\s*(?:依赖|借用|利用|使用|运用|凭借|动用|调用)\\s*";
        String any = "(?:任何|一切|所有)";
        var pattern = java.util.regex.Pattern.compile("^" + subject + "(?:" + total + "\\s*" + deny
                + "(?:" + any + ")?\\s*|" + deny + any + "\\s*)" + ability + "[。！!；;]?$" );
        return blueprint.getExitConditions().stream().filter(StringUtils::isNotBlank)
                .filter(condition -> pattern.matcher(condition.strip()).matches()).toList();
    }

    private StageBlueprintEntity readBlueprint(String raw) {
        try {
            return BLUEPRINT_MAPPER.readValue(raw, StageBlueprintEntity.class);
        } catch (Exception e) {
            // 抛非受检异常交给 JsonParseFallback 按"解析失败"语义降级（JsonRepair 后重解）
            throw new IllegalArgumentException(e);
        }
    }

    /**
     * 规整：首窗固定，后续自适应，均受有效窗约束；漏报终点时取区间下限。
     * 真实硬上限优先于模型的终局自评。
     */
    public StageBlueprintEntity normalize(StageBlueprintEntity blueprint, StageBlueprintEntity previous,
                                          int nextChapterNo, int batchEnd) {
        return normalize(blueprint, previous, nextChapterNo, batchEnd, null);
    }

    /**
     * 规整（携带硬性完结上限）：见四参重载；hardTotal 非空且终点直达上限时机械强制收官
     */
    public StageBlueprintEntity normalize(StageBlueprintEntity blueprint, StageBlueprintEntity previous,
                                          int nextChapterNo, int batchEnd, Integer hardTotal) {
        return normalize(blueprint, previous, stageScope(nextWindow(previous, nextChapterNo), hardTotal,
                OutlineSegmentParser.Outline.EMPTY, null));
    }

    private StageBlueprintEntity normalize(StageBlueprintEntity blueprint, StageBlueprintEntity previous,
                                           StageScope scope) {
        StageWindow window = scope.window();
        Integer hardTotal = scope.hardTotal();
        if (blueprint == null || scope.bounds().max() < window.startChapter()) {
            return null;
        }
        blueprint.setStageNo(window.stageNo());
        blueprint.setStartChapter(window.startChapter());
        blueprint.setStoryPhase(StringUtils.defaultIfBlank(blueprint.getStoryPhase(),
                previous == null ? "NORMAL" : StringUtils.defaultIfBlank(previous.getStoryPhase(), "NORMAL")));
        if (previous != null && phaseRank(blueprint.getStoryPhase()) < phaseRank(previous.getStoryPhase())) {
            blueprint.setStoryPhase(previous.getStoryPhase());
        }
        if (previous != null && Boolean.TRUE.equals(previous.getFinalVolumeDeclared())) {
            blueprint.setFinalVolumeDeclared(true);
        } else if (blueprint.getFinalVolumeDeclared() == null) {
            blueprint.setFinalVolumeDeclared(false);
        }
        if (blueprint.getEstimatedTotalChapters() == null && previous != null) {
            blueprint.setEstimatedTotalChapters(previous.getEstimatedTotalChapters());
        }
        if (blueprint.getEstimatedRemainingChaptersMin() == null && previous != null) {
            blueprint.setEstimatedRemainingChaptersMin(previous.getEstimatedRemainingChaptersMin());
        }
        if (blueprint.getEstimatedRemainingChaptersMax() == null && previous != null) {
            blueprint.setEstimatedRemainingChaptersMax(previous.getEstimatedRemainingChaptersMax());
        }
        if (blueprint.getEstimatedTotalChapters() != null && blueprint.getEstimatedTotalChapters() > 0) {
            int remaining = Math.max(0, blueprint.getEstimatedTotalChapters() - (window.startChapter() - 1));
            int fallbackMin = Math.max(0, (int) Math.floor(remaining * 0.85));
            int fallbackMax = (int) Math.ceil(remaining * 1.15);
            if (blueprint.getEstimatedRemainingChaptersMin() == null) {
                blueprint.setEstimatedRemainingChaptersMin(fallbackMin);
            }
            if (blueprint.getEstimatedRemainingChaptersMax() == null) {
                blueprint.setEstimatedRemainingChaptersMax(fallbackMax);
            }
            if (blueprint.getEstimatedRemainingChaptersMin() < 0) {
                blueprint.setEstimatedRemainingChaptersMin(0);
            }
            if (blueprint.getEstimatedRemainingChaptersMax() < blueprint.getEstimatedRemainingChaptersMin()) {
                blueprint.setEstimatedRemainingChaptersMax(blueprint.getEstimatedRemainingChaptersMin());
            }
        }
        if (blueprint.getRemainingFinaleBeats() == null && previous != null) {
            blueprint.setRemainingFinaleBeats(previous.getRemainingFinaleBeats());
        }
        if (blueprint.getCompletedFinaleBeats() == null && previous != null) {
            blueprint.setCompletedFinaleBeats(previous.getCompletedFinaleBeats());
        }
        blueprint.setRemainingFinaleBeats(capStrings(blueprint.getRemainingFinaleBeats(), MAX_FINALE_BEATS));
        blueprint.setCompletedFinaleBeats(capStrings(blueprint.getCompletedFinaleBeats(), MAX_FINALE_BEATS));
        blueprint.setEndChapter(scope.bounds().clamp(blueprint.getEndChapter()));
        VolumeBlueprintEntity volume = scope.volume();
        blueprint.setVolumeNo(volume == null ? null : volume.getVolumeNo());
        blueprint.setVolumeTitle(volume == null ? null : StringUtils.trimToNull(volume.getTitle()));
        if (scope.arc() != null) {
            blueprint.setArcNo(scope.arc().getArcNo());
            blueprint.setArcGoal(scope.arc().getOneLineGoal());
        }
        // 退出结果、报告只能由写完后的核验生成，不从模型蓝图接受。
        blueprint.setExitResults(null);
        blueprint.setStageReport(null);
        markFinalStageAtBookEnd(blueprint, hardTotal);
        blueprint.setStageGoal(StringUtils.trimToNull(blueprint.getStageGoal()));
        blueprint.setTasks(capStrings(blueprint.getTasks(), MAX_TASKS));
        blueprint.setEntryConstraints(capStrings(blueprint.getEntryConstraints(), MAX_ENTRY_CONSTRAINTS));
        blueprint.setExitConditions(capStrings(blueprint.getExitConditions(), MAX_EXIT_CONDITIONS));
        blueprint.setCarriedTasks(capCarriedTasks(blueprint.getCarriedTasks(), MAX_CARRIED_TASKS));
        return blueprint;
    }

    /** 新生成或未写完的复用阶段到达真正硬上限时均须收官。 */
    public void markFinalStageAtBookEnd(StageBlueprintEntity stage, Integer hardTotal) {
        if (hardTotal != null && hardTotal > 0 && hardTotal.equals(stage.getEndChapter())) {
            stage.setFinalVolumeDeclared(true);
            if (phaseRank(stage.getStoryPhase()) < phaseRank("RESOLUTION")) {
                stage.setStoryPhase("RESOLUTION");
            }
        }
    }

    /**
     * 卷窗口：起点以未写章为下限，并承接上一卷。作者明确卷段优先，否则使用标准卷窗。
     */
    public record VolumeWindow(int volumeNo, int startChapter) {
    }

    /**
     * 卷触发判断：无卷，或最新卷的覆盖区间未及下一章（跨过卷边界即生成新卷）
     */
    public boolean needsVolumeGeneration(List<VolumeBlueprintEntity> volumes, int nextChapterNo) {
        return volumeAt(volumes, nextChapterNo) == null;
    }

    public VolumeBlueprintEntity latestVolumeOf(List<VolumeBlueprintEntity> volumes) {
        if (volumes == null || volumes.isEmpty()) {
            return null;
        }
        return volumes.get(volumes.size() - 1);
    }

    /** 章号所属卷。未被实际范围覆盖时不外推，避免把上一卷或下一卷的方向错交给缺口。 */
    public VolumeBlueprintEntity volumeAt(List<VolumeBlueprintEntity> volumes, int chapterNo) {
        VolumeBlueprintEntity found = null;
        if (volumes != null) {
            for (VolumeBlueprintEntity volume : volumes) {
                if (covers(volume, chapterNo) && (found == null || volume.getStartChapter() > found.getStartChapter())) {
                    found = volume;
                }
            }
        }
        return found;
    }

    private static boolean covers(VolumeBlueprintEntity volume, int chapterNo) {
        return volume != null && volume.getStartChapter() != null && volume.getEndChapter() != null
                && volume.getStartChapter() <= chapterNo && chapterNo <= volume.getEndChapter();
    }

    /**
     * 是否全书末卷：卷的覆盖区间越到硬性完结上限（endChapter 达到/越过 hardTotal），
     * 或已无硬上限但该卷覆盖当前进度且其终点不低于 hardTotal 兜底。用于给弧注入"末卷细收敛"框架
     */
    public boolean isFinalVolume(VolumeBlueprintEntity volume, Integer hardTotal) {
        if (volume == null || volume.getEndChapter() == null) {
            return false;
        }
        if (hardTotal != null && hardTotal > 0) {
            return volume.getEndChapter() >= hardTotal;
        }
        return false;
    }

    /**
     * 下一卷起点：无卷则连载起点，有卷则上一卷终点 + 1（卷与卷连续覆盖，不留缺口）
     */
    public int nextVolumeStart(List<VolumeBlueprintEntity> volumes, int nextChapterNo) {
        VolumeBlueprintEntity latest = latestVolumeOf(volumes);
        if (latest == null || latest.getEndChapter() == null) {
            return nextChapterNo;
        }
        return latest.getEndChapter() + 1;
    }

    public record VolumeScope(VolumeWindow window, EndBounds bounds, Integer hardTotal,
                              OutlineSegmentParser.OutlineVolumeSkeleton authorVolume,
                              List<OutlineSegmentParser.OutlineSegment> segments) {
    }

    public VolumeScope volumeScope(VolumeWindow window, Integer hardTotal, OutlineSegmentParser.Outline outline) {
        int start = window.startChapter();
        var authorVolume = outline.volumeFor(start);
        int maxEnd = Math.min(bookEnd(hardTotal), outlineVolumeEnd(outline, start));
        if (authorVolume == null) {
            maxEnd = Math.min(maxEnd, addLength(start, MAX_VOLUME_LENGTH));
        }
        int minEnd = authorVolume == null ? Math.min(maxEnd, addLength(start, MIN_VOLUME_LENGTH)) : maxEnd;
        int end = maxEnd;
        var segments = outline.segments().stream()
                .filter(seg -> seg.endChapter() >= start && seg.startChapter() <= end)
                .filter(seg -> authorVolume == null || seg.volumeNo() == 0 || seg.volumeNo() == authorVolume.volumeNo())
                .sorted(Comparator.comparingInt(OutlineSegmentParser.OutlineSegment::startChapter)).toList();
        return new VolumeScope(window, new EndBounds(minEnd, maxEnd), hardTotal, authorVolume, segments);
    }

    public VolumeScope nextVolumeScope(VolumeBlueprintEntity previous, int nextChapterNo, Integer hardTotal,
                                       OutlineSegmentParser.Outline outline) {
        int start = previous == null || previous.getEndChapter() == null ? nextChapterNo
                : Math.max(nextChapterNo, previous.getEndChapter() + 1);
        int priorNo = previous == null || previous.getVolumeNo() == null ? 0 : previous.getVolumeNo();
        var authorVolume = outline.volumeFor(start);
        int volumeNo = authorVolume != null && authorVolume.volumeNo() > priorNo ? authorVolume.volumeNo() : priorNo + 1;
        return volumeScope(new VolumeWindow(volumeNo, start), hardTotal, outline);
    }

    /**
     * 修复旧的宽卷预算：只缩短未写尾部、不改历史起点/卷号。
     * 缩短后不连贯的未开写预案不再复用，由真实覆盖链按需生成。
     */
    public List<VolumeBlueprintEntity> reconcileVolumes(List<VolumeBlueprintEntity> stored, int writtenThrough,
                                                        Integer hardTotal, OutlineSegmentParser.Outline outline) {
        List<VolumeBlueprintEntity> volumes = new ArrayList<>();
        int coveredThrough = writtenThrough;
        if (stored == null) {
            return volumes;
        }
        for (VolumeBlueprintEntity volume : stored) {
            if (volume == null || volume.getStartChapter() == null || volume.getEndChapter() == null) {
                continue;
            }
            int start = volume.getStartChapter();
            int end = volume.getEndChapter();
            if (end < start || (start > writtenThrough && start != (long) coveredThrough + 1)) {
                continue;
            }
            int limit = Math.min(bookEnd(hardTotal), outlineVolumeEnd(outline, start));
            int bounded = endWithHistory(end, limit, writtenThrough);
            if (bounded < start) {
                continue;
            }
            if (bounded < end) {
                log.info("卷蓝图第{}卷更新未写预算：终点 {} → {}（已写至 {}）", volume.getVolumeNo(), end, bounded, writtenThrough);
                volume.setEndChapter(bounded);
                volume.setVolumeExitResults(null);
            }
            volumes.add(volume);
            coveredThrough = Math.max(coveredThrough, bounded);
        }
        return volumes;
    }

    public static int endWithHistory(int originalEnd, int effectiveLimit, int writtenThrough) {
        return Math.min(originalEnd, Math.max(effectiveLimit, writtenThrough));
    }

    /**
     * 组装卷蓝图生成 prompt：原始大纲 + 上一卷 + 近章摘要，锚定一层剧情移动（承转合）。
     * hardTotal 非空时钳制本卷终点到上限，并声明"本卷为全书末卷"的收敛排布要求
     */
    public String buildVolumePrompt(StoryContextEntity storyContext,
                                    VolumeBlueprintEntity previous,
                                    List<ChapterSummaryEntity> summaries,
                                    VolumeWindow window,
                                    Integer hardTotal) {
        var outline = OutlineSegmentParser.parse(storyContext == null ? null : storyContext.getChapterGoal());
        return buildVolumePrompt(storyContext, previous, summaries, volumeScope(window, hardTotal, outline));
    }

    public String buildVolumePrompt(StoryContextEntity storyContext, VolumeBlueprintEntity previous,
                                    List<ChapterSummaryEntity> summaries, VolumeScope scope) {
        VolumeWindow window = scope.window();
        Integer hardTotal = scope.hardTotal();
        EndBounds bounds = scope.bounds();
        StringBuilder sb = new StringBuilder();
        sb.append("你是一名资深小说总编，负责为长篇连载制定\"卷\"蓝图（全书长期锚）：一卷 = 一次剧情移动（承转合），由若干弧组成。\n\n");
        sb.append(NarrativeProgressionPolicy.guidance());

        sb.append("【故事大纲】\n").append(nullToBlank(storyContext == null ? null : storyContext.getOutline())).append("\n");
        sb.append("\n【主人公】\n").append(nullToBlank(storyContext == null ? null : storyContext.getProtagonist())).append("\n");

        sb.append("\n【上一卷】\n");
        if (previous == null) {
            sb.append("（无——这是第一卷）\n");
        } else {
            sb.append("上一卷终点：第").append(previous.getEndChapter()).append("章\n");
            sb.append("卷主旨：").append(nullToBlank(previous.getThemeShift())).append("\n");
            if (previous.getBeats() != null) {
                for (String beat : previous.getBeats()) {
                    sb.append("- ").append(beat).append("\n");
                }
            }
        }

        sb.append("\n【近章剧情摘要】（截至当前进度的实际推进）\n");
        List<ChapterSummaryEntity> recent = recentSummaries(summaries);
        if (recent.isEmpty()) {
            sb.append("（尚无章节摘要——本卷完全依据故事大纲制定）\n");
        } else {
            for (ChapterSummaryEntity summary : recent) {
                sb.append("- 第").append(summary.getChapterNo()).append("章《").append(nullToBlank(summary.getTitle()))
                        .append("》：").append(nullToBlank(summary.getSummary())).append("\n");
            }
        }

        sb.append("\n【篇幅契约】\n");
        sb.append("请给出本卷的预计总章数（endChapter - startChapter + 1 的合理整数），")
                .append("并保持与全书长期推进节奏一致——不得为凑体量注水，也不得让卷体量过小而把剧情移动切碎。\n");
        if (hardTotal != null && hardTotal > 0) {
            sb.append("全书硬性完结上限：第 ").append(hardTotal).append(" 章。本卷 endChapter 不得超出该章。\n");
            if (bounds.min() == hardTotal) {
                sb.append("本卷即全书末卷：themeShift 必须指向最终状态转变，beats 按终局收敛，")
                        .append("卷内弧必须全部安排终局推进，禁止为凑体量新增长期主线或新势力。\n");
            }
        }
        if (scope.authorVolume() != null) {
            sb.append("\n【卷预算钳制·硬约束】作者大纲第 ").append(scope.authorVolume().volumeNo())
                    .append(" 卷《").append(scope.authorVolume().title()).append("》，有效章区间固定为第 ")
                    .append(window.startChapter()).append("-").append(bounds.max()).append(" 章。\n");
        }
        if (!scope.segments().isEmpty()) {
            sb.append("\n【卷内弧线预算】弧线按下列大纲段的顺序与章数分配推进；部分覆盖时不提前兑现段末。\n");
            for (var segment : scope.segments()) {
                int from = Math.max(window.startChapter(), segment.startChapter());
                int to = Math.min(bounds.max(), segment.endChapter());
                sb.append("- 第 ").append(from).append("-").append(to).append(" 章（").append(to - from + 1).append(" 章）");
                if (StringUtils.isNotBlank(segment.timeLabel())) {
                    sb.append("【原段时间：").append(segment.timeLabel()).append("】");
                }
                sb.append("：").append(segment.milestone()).append("\n");
            }
        }

        sb.append("\n【任务】为第 ").append(window.startChapter()).append(" 章起（第 ")
                .append(window.volumeNo()).append(" 卷）制定一卷长期锚定蓝图，本卷起点为第 ")
                .append(window.startChapter()).append(" 章，列出一段独立且完整的剧情移动。\n");

        sb.append("\n【要求】\n")
                .append("1. themeShift：1-2 句，描述本卷结束时主角/世界应到达的状态转变，必须服务故事大纲方向。\n")
                .append("2. beats：2-4 步\"承转合\"节拍，每步一句，标识本卷内部的剧情推进骨架。\n")
                .append("3. arcPlan：按有效卷长给出至多 8 条卷内弧，每条 {arcNo, oneLineGoal, estimatedChapters, turningPoint}。")
                .append("estimatedChapters 为预计章数，各弧之和应约等于本卷章数；有作者段预算时优先对齐，可将过长段分成几弧。")
                .append("turningPoint 用一句话写该弧的转折点（可空）。\n")
                .append("4. volumeExitConditions：3-6 条可核对的达成谓词（可观察、有终止性），卷末机械核验。\n")
                .append("5. seeds：卷级长线伏笔种子，供后续各弧埋设、卷尾统一回收。\n")
                .append("6. endChapter ").append(bounds.min() == bounds.max()
                        ? "固定为 " + bounds.max() : "按剧情移动自然收束，须落在 " + bounds.min() + "~" + bounds.max())
                .append("；不得超出完结上限或作者卷边界。\n")
                .append("7. 不要输出 Markdown，不要输出解释文字。\n");

        int exampleEnd = bounds.clamp(addLength(window.startChapter(), 480));
        int exampleArcChapters = Math.max(1, Math.min(12, exampleEnd - window.startChapter() + 1));
        sb.append("\n请严格按照以下 JSON 格式输出：\n")
                .append("{\"volumeNo\":").append(window.volumeNo())
                .append(",\"startChapter\":").append(window.startChapter())
                .append(",\"endChapter\":").append(exampleEnd)
                .append(",\"title\":\"卷名\",\"themeShift\":\"本卷结束时的状态转变\",")
                .append("\"beats\":[\"承：...\",\"转：...\"],")
                .append("\"arcPlan\":[{\"arcNo\":1,\"oneLineGoal\":\"本弧一句话目标\",\"estimatedChapters\":")
                .append(exampleArcChapters).append(",\"turningPoint\":\"该弧转折点\"}],")
                .append("\"volumeExitConditions\":[\"可核对的达成谓词1\"],")
                .append("\"seeds\":[\"卷级长线伏笔种子1\"]}");
        return sb.toString();
    }

    /**
     * 解析模型输出并规整卷蓝图；两轮降级全败返回 null（卷是增强件，调用方 fail-soft 继续）
     */
    public VolumeBlueprintEntity parseVolume(String raw, VolumeBlueprintEntity previous,
                                             int nextChapterNo, int batchEnd, Integer hardTotal) {
        return parseVolume(raw, nextVolumeScope(previous, nextChapterNo, hardTotal, OutlineSegmentParser.Outline.EMPTY));
    }

    public VolumeBlueprintEntity parseVolume(String raw, VolumeScope scope) {
        return normalizeVolume(JsonParseFallback.parse(raw, this::readVolume), scope);
    }

    private VolumeBlueprintEntity readVolume(String raw) {
        try {
            return BLUEPRINT_MAPPER.readValue(raw, VolumeBlueprintEntity.class);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    /**
     * 规整卷蓝图：起止、编号遵循统一有效卷窗，列表封顶去空。批次末章不收缩长期蓝图。
     */
    public VolumeBlueprintEntity normalizeVolume(VolumeBlueprintEntity volume, VolumeBlueprintEntity previous,
                                                 int nextChapterNo, int batchEnd, Integer hardTotal) {
        return normalizeVolume(volume, nextVolumeScope(previous, nextChapterNo, hardTotal, OutlineSegmentParser.Outline.EMPTY));
    }

    private VolumeBlueprintEntity normalizeVolume(VolumeBlueprintEntity volume, VolumeScope scope) {
        VolumeWindow window = scope.window();
        if (volume == null || scope.bounds().max() < window.startChapter()) {
            return null;
        }
        volume.setVolumeNo(window.volumeNo());
        volume.setStartChapter(window.startChapter());
        volume.setEndChapter(scope.bounds().clamp(volume.getEndChapter()));
        volume.setVolumeExitResults(null);
        String authorTitle = scope.authorVolume() == null ? null : scope.authorVolume().title();
        volume.setTitle(StringUtils.defaultIfBlank(authorTitle, StringUtils.trimToNull(volume.getTitle())));
        volume.setThemeShift(StringUtils.trimToNull(volume.getThemeShift()));
        volume.setBeats(capStrings(volume.getBeats(), MAX_VOLUME_BEATS));
        volume.setArcPlan(capArcPlan(volume.getArcPlan(), MAX_VOLUME_ARC_PLAN));
        volume.setVolumeExitConditions(capStrings(volume.getVolumeExitConditions(), MAX_VOLUME_EXIT_CONDITIONS));
        volume.setSeeds(capStrings(volume.getSeeds(), MAX_VOLUME_SEEDS));
        return volume;
    }

    private List<VolumeBlueprintEntity.ArcPlan> capArcPlan(List<VolumeBlueprintEntity.ArcPlan> plans, int limit) {
        if (plans == null) {
            return List.of();
        }
        List<VolumeBlueprintEntity.ArcPlan> capped = new ArrayList<>();
        for (VolumeBlueprintEntity.ArcPlan plan : plans) {
            if (capped.size() >= limit) {
                break;
            }
            if (plan == null || StringUtils.isBlank(plan.getOneLineGoal())) {
                continue;
            }
            capped.add(VolumeBlueprintEntity.ArcPlan.builder()
                    .arcNo(plan.getArcNo() == null ? capped.size() + 1 : plan.getArcNo())
                    .oneLineGoal(plan.getOneLineGoal().trim())
                    .estimatedChapters(plan.getEstimatedChapters() == null ? null
                            : Math.max(1, Math.min(80, plan.getEstimatedChapters())))
                    .turningPoint(StringUtils.trimToNull(plan.getTurningPoint()))
                    .build());
        }
        return capped;
    }

    private List<ChapterSummaryEntity> recentSummaries(List<ChapterSummaryEntity> summaries) {
        if (summaries == null || summaries.isEmpty()) {
            return List.of();
        }
        List<ChapterSummaryEntity> ordered = new ArrayList<>(summaries);
        ordered.sort(Comparator.comparing(ChapterSummaryEntity::getChapterNo));
        int from = Math.max(0, ordered.size() - BLUEPRINT_SUMMARY_COUNT);
        return ordered.subList(from, ordered.size());
    }

    private List<String> capStrings(List<String> values, int limit) {
        if (values == null) {
            return List.of();
        }
        List<String> capped = new ArrayList<>();
        for (String value : values) {
            if (capped.size() >= limit) {
                break;
            }
            if (StringUtils.isNotBlank(value)) {
                capped.add(value.trim());
            }
        }
        return capped;
    }

    private List<StageBlueprintEntity.CarriedTaskEntity> capCarriedTasks(List<StageBlueprintEntity.CarriedTaskEntity> carried, int limit) {
        if (carried == null) {
            return List.of();
        }
        List<StageBlueprintEntity.CarriedTaskEntity> capped = new ArrayList<>();
        for (StageBlueprintEntity.CarriedTaskEntity task : carried) {
            if (capped.size() >= limit) {
                break;
            }
            if (task == null || StringUtils.isBlank(task.getContent())) {
                continue;
            }
            String status = StringUtils.defaultIfBlank(task.getStatus(), "进行中");
            capped.add(new StageBlueprintEntity.CarriedTaskEntity(task.getContent().trim(), status.trim(),
                    StringUtils.trimToNull(task.getNote())));
        }
        return capped;
    }

    private int phaseRank(String phase) {
        if (phase == null) return 0;
        return switch (phase.toUpperCase()) {
            case "PREPARATION" -> 1;
            case "ESCALATION" -> 2;
            case "WAR" -> 3;
            case "RESOLUTION" -> 4;
            case "EPILOGUE" -> 5;
            default -> 0;
        };
    }

    private String nullToBlank(String value) {
        return value == null ? "" : value;
    }

}
