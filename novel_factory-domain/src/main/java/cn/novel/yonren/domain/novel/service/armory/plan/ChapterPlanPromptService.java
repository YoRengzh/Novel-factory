package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay;
import cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeEvidenceRange;
import cn.novel.yonren.domain.novel.service.armory.narrative.EventEvidenceBinder;
import cn.novel.yonren.domain.novel.service.armory.narrative.EffectiveRoutePolicy;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect;
import cn.novel.yonren.domain.novel.model.valobj.plan.FactReference;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.domain.novel.service.armory.authoring.StoryAuthoringService;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.memory.FactAuthority;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.CharacterStateProjector;
import cn.novel.yonren.domain.novel.service.armory.memory.OutlineSegmentParser;
import cn.novel.yonren.domain.novel.service.armory.memory.QualityReviewService;
import cn.novel.yonren.domain.novel.service.armory.memory.RollingOutlineService;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import cn.novel.yonren.domain.novel.service.armory.prompt.PromptBudgetGuard;
import cn.novel.yonren.domain.novel.service.armory.quality.ChapterLengthPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.ChapterTitlePolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.DialogueRatioPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowSpanPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.PlaceTrajectoryPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.UsedPatternPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.RelationTrajectoryPolicy;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.types.enums.ChapterType;
import cn.novel.yonren.types.enums.GenreType;
import cn.novel.yonren.types.enums.PromptScene;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 章节计划 prompt 装配服务（自 BuildChapterPlanPromptNode 拆出）：
 * 基于故事上下文 + 记忆前缀 + 阶段蓝图组装规划 prompt。
 * 拆出原因：ChapterWorker 的惰性分段规划也需要同一份 prompt 装配——
 * 此前经 ObjectProvider 借用节点实例，worker→node 依赖方向反了；
 * 现在节点与 worker 都依赖本服务，依赖图无环。
 */
@Service
@Slf4j
public class ChapterPlanPromptService {

    @Resource
    private ChapterMemoryService chapterMemoryService;

    @Resource
    private RollingOutlineService rollingOutlineService;

    @Resource
    private StoryMemoryService storyMemoryService;

    @Autowired(required = false)
    private QualityReviewService qualityReviewService;

    @Resource
    private IStoryRepository storyRepository;

    /** 输入段总量守门（故事设定 + 记忆前缀）：固定要求与 schema 段不参与裁剪 */
    @Resource
    private PromptBudgetGuard promptBudgetGuard;

    @Autowired(required = false)
    private StoryProperties storyProperties;

    /** 规划 prompt 尾部章节 schema 指令块的起始标记：分支推演须自此处剥离，避免与"只输出方向"指令打架 */
    public static final String PLAN_SCHEMA_MARKER = "请严格按照以下 JSON 格式输出";


    public static final String MAINLINE_BLOCK_MARKER = "【章级主线推进】";

    /** 8.2 要求行的前缀标记（与 {@link #MAINLINE_BLOCK_MARKER} 一同剥离，避免留下悬空的"见下方"引用） */
    public static final String MAINLINE_REQUIREMENT_MARKER = "8.2 ⚠️ mainLineAdvance";

    private static final int FACT_REFERENCE_LIMIT = 12;
    private static final int FACT_REFERENCE_PRIORITY = 3;
    private static final String CHARACTER_FACT_MARKER = "【人物状态】";
    private static final int CORE_PREMISE_MAX_CHARS = 500;
    /** 摘要 timePoint 的完整日期；不从只有年份、年月、相对表述或假想历法中补造日历日。 */
    private static final Pattern EXECUTED_DATE = Pattern.compile(
            "(?:([0-9]{4})\\s*年\\s*([0-9]{1,2})\\s*月\\s*([0-9]{1,2})\\s*[日号]"
                    + "|([0-9]{4})-([0-9]{2})-([0-9]{2}))"
                    + "(?:\\s*(?:凌晨|黎明|清晨|早晨|上午|正午|中午|午后|下午|傍晚|黄昏|晚间|入夜|夜间|深夜|午夜|"
                    + "[子丑寅卯辰巳午未申酉戌亥]时))?");

    /** 低密度判定：有效字符低于该值视为"计划供给不足"（与全局 1500 参考线一致） */
    private static final int LOW_DENSITY_CHARS = 1500;
    /** 密度反馈回看窗口：只看最近 N 章，早期章节已不可改不回溯 */
    private static final int DENSITY_LOOKBACK = 5;
    /** 对白坍缩反馈回看窗口：与密度反馈同窗口，同样只看最近 N 章 */
    private static final int DIALOGUE_LOOKBACK = 5;
    /** 伏笔账压力块的净增统计窗口：与密度/对白反馈同窗口 */
    private static final int LEDGER_PRESSURE_LOOKBACK = 5;

    /**
     * 组装规划 prompt（整批单段、沿用上下文默认蓝图与起始章号；包级可见供单测）
     */
    String buildPlanPrompt(DefaultArmoryFactory.DynamicContext dynamicContext) {
        int startNo = dynamicContext.getChapterOffset() + 1;
        return buildPlanPrompt(dynamicContext, startNo, null, dynamicContext.getStageBlueprint(), true, null, null);
    }

    /**
     * 组装规划 prompt：startNo 起、endNo 止（null=整批原文案），blueprint 为该段生效的阶段蓝图，
     * lastSegment 决定是否要求末章标 finale（仅批次末段有此要求）
     */
    public String buildPlanPrompt(DefaultArmoryFactory.DynamicContext dynamicContext, int startNo, Integer endNo,
                           StageBlueprintEntity blueprint, boolean lastSegment, StoryVO.Module module,
                           String worldId) {
        return buildPlanPrompt(dynamicContext, startNo, endNo, blueprint, lastSegment, module, worldId,
                storyProperties == null ? null : storyProperties.getNarrative());
    }

    public String buildPlanPrompt(DefaultArmoryFactory.DynamicContext dynamicContext, int startNo, Integer endNo,
                           StageBlueprintEntity blueprint, boolean lastSegment, StoryVO.Module module,
                           String worldId, StoryProperties.NarrativeProperties narrativeOverride) {
        boolean rolling = endNo != null && endNo == startNo;
        StringBuilder mainLineBlock = new StringBuilder();
        appendMainLineBlock(mainLineBlock, blueprint, startNo, endNo == null ? startNo : endNo);
        var direction = rolling ? ChapterMemoryService.chapterDirection(blueprint, startNo) : blueprint;
        String tail = dynamicContext.getPrevChapterTail();
        var history = dynamicContext.getChapterSummaries();
        String advance = plannedAdvance(blueprint, startNo, endNo == null ? startNo : endNo);
        String planQuery = StringUtils.defaultString(storyMemoryService.buildPlanQuery(
                dynamicContext.getStoryContext(), direction, history));
        if (!advance.isBlank()) planQuery = advance + "\n" + planQuery;
        boolean memoryEnabled = !storyMemoryService.isDisabled();
        // 规划看到的近章比写手多。只排除写手已看到的部分，保留其余章节的原文入口。
        List<StoryMemoryService.RecallHit> recallHits = memoryEnabled
                ? storyMemoryService.retrieve(module, dynamicContext.getStoryDir(), planQuery,
                        Math.max(1, startNo - ChapterMemoryService.WRITER_RECENT_SUMMARY_COUNT), worldId)
                : List.of();
        String handoff = EffectiveRoutePolicy.prompt(dynamicContext.getStageBlueprints(), blueprint,
                dynamicContext.getChapterSummaries(), startNo, endNo);
        var route = EffectiveRoutePolicy.activeAt(dynamicContext.getStageBlueprints(), blueprint, startNo,
                dynamicContext.getChapterSummaries());
        if (route != null && route.verdict() == cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision.Verdict.CONTINUE) {
            var view = NarrativeReplay.through(dynamicContext.getChapterSummaries(), route.evidenceChapter());
            if (view.isObjectiveTrusted(route.objectiveId(), route.evidenceChapter())) handoff += EffectiveRoutePolicy.remaining(view.decisionFor(
                    cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision.Scope.STAGE, route.objectiveId()));
        }
        recallHits = EffectiveRoutePolicy.recall(recallHits, !handoff.isBlank());
        boolean autoExtractForeshadow = storyProperties != null && storyProperties.isAutoExtractForeshadowEnabled();
        var recallCatalog = !memoryEnabled || history == null || history.isEmpty()
                ? new SceneRecallCatalog("", Map.of())
                : SceneRecallCatalog.select(history, startNo, mainLineBlock + "\n" + planQuery, recallHits,
                        autoExtractForeshadow);
        recallHits = recallHits.stream().filter(hit -> !StoryMemoryService.KIND_CHAPTER.equals(hit.kind())
                && !StoryMemoryService.KIND_LEDGER.equals(hit.kind())).toList();
        // 上章质量债与正文层同源注入：规划层必须看到审校确认的问题，
        // 才能在"编排那一刻"绕开已被标记的劣质模式
        // 防御性拷贝：档案块要追加进列表，不依赖 buildMemoryBlocks 返回可变集合
        List<PromptBudgetGuard.Block> memoryBlocks = new ArrayList<>(chapterMemoryService.buildMemoryBlocks(
                dynamicContext.getChapterSummaries(),
                rolling ? "" : tail,
                dynamicContext.getPendingConflicts(),
                dynamicContext.getQualityDebts(),
                direction,
                // 卷方向锚：按段起点取所属卷（批次跨卷边界时不泄下一卷方向），卷 > 弧 > 章
                rollingOutlineService.volumeAt(dynamicContext.getVolumes(), startNo),
                recallHits,
                // 段计划一次性覆盖多章：无单章推进额度——时序锚按锁定值渲染（各章 timeAdvance 由正文层的章计划声明）
                null));
        if (!autoExtractForeshadow) {
            memoryBlocks.removeIf(b -> b != null && ChapterMemoryService.FORESHADOW_BLOCK_LABEL.equals(b.label()));
        }
        // 新书首段（无摘要）：追加设定兜底年龄锚——否则首段计划在零年龄约束下生成，
        // 计划层会写下主角当前阶段做不到的事件（实测：幼龄主角"翻账本对数目"这类跨阶段行为）
        StoryContextEntity planStoryContext = dynamicContext.getStoryContextEntity();
        if (planStoryContext != null) {
            chapterMemoryService.prependSettingsAnchorIfNoSummaries(memoryBlocks,
                    dynamicContext.getChapterSummaries(),
                    planStoryContext.getWorldSetting(), planStoryContext.getProtagonist(),
                    planStoryContext.getOutline());
        }
        // 实体档案（E1）：仅在无覆盖式 stateSnapshot 的老书路径才追加最久未见休眠实体，
        // 避免有快照时每章拼进预算末尾再被裁掉。
        if (!ChapterMemoryService.hasStateSnapshot(dynamicContext.getChapterSummaries())) {
            memoryBlocks.addAll(chapterMemoryService.buildEntityDossierBlocks(
                    dynamicContext.getChapterSummaries(), null, dynamicContext.getConsistencyIndex()));
        }

        StringBuilder sb = new StringBuilder();
        // 导演通道：作者创作要点置于 prompt 最顶部（不可裁剪，优先级高于一切规划约束）
        sb.append(cn.novel.yonren.domain.novel.service.armory.CreativeNotes
                .block(dynamicContext.getCreativeNotes()));
        // 稳定设定是固定契约，而非可整块淘汰的输入（即使标成不可截断，预算不足也会整块丢弃）。
        String corePremise = boundedContractText(dynamicContext.getCorePremiseAnchor(), CORE_PREMISE_MAX_CHARS);
        if (!corePremise.isEmpty()) {
            sb.append("【核心立意与主角优势锚】\n").append(corePremise).append("\n\n");
        }
        if (qualityReviewService != null && dynamicContext.getStoryDir() != null) {
            String feedback = qualityReviewService.planningFeedback(dynamicContext.getStoryDir(), startNo);
            if (StringUtils.isNotBlank(feedback)) {
                sb.append("【盲评反馈·规划参考，不是既成事实】\n").append(feedback).append("\n\n");
            }
        }
        // 输入段总量守门：故事设定 + 记忆前缀随连载增长，固定要求与 schema 段不裁——那是规划契约。
        List<PromptBudgetGuard.Block> planBlocks = new ArrayList<>();
        if (rolling && startNo > 1) {
            String continuation = continuationBlock(startNo, tail,
                    dynamicContext.getChapterSummaries(), chapterMemoryService);
            if (!continuation.isEmpty()) {
                planBlocks.add(new PromptBudgetGuard.Block("上一章实际落点", 1, false, continuation));
            }
        }
        // 按实际规划章区间 [startNo, endNo] 动态拆分核心设定与长背景：
        // - 核心设定与当前章段（priority=3）体积紧凑，与状态快照（priority=2）、阶段蓝图（priority=3）同场共存；
        // - 世界观与全书概述（priority=4）独立承担可裁剪长背景，不把快照挤出 8,000 字预算；
        // - 仅有纯字符串 storyContext（无 entity 的老路径/单测）保持 priority=5。
        int effectiveEndNo = endNo == null ? startNo : endNo;
        String coreSetting = planStoryContext == null ? ""
                : cn.novel.yonren.domain.novel.service.armory.node.BuildStoryContextNode
                .renderPlanCoreSetting(planStoryContext, startNo, effectiveEndNo, dynamicContext.getChapterSummaries());
        String extendedBackground = planStoryContext == null ? ""
                : cn.novel.yonren.domain.novel.service.armory.node.BuildStoryContextNode
                .renderPlanBackground(planStoryContext);
        if (!coreSetting.isEmpty()) {
            planBlocks.add(new PromptBudgetGuard.Block("核心设定与当前章段", 3, true, coreSetting));
            if (!extendedBackground.isEmpty()) {
                planBlocks.add(new PromptBudgetGuard.Block("故事背景与概述", 4, true, extendedBackground));
            }
        } else {
            planBlocks.add(new PromptBudgetGuard.Block("故事设定", 5, true, dynamicContext.getStoryContext()));
        }
        if (storyRepository != null && dynamicContext.getStoryDir() != null
                && dynamicContext.getChapterSummaries() != null && !dynamicContext.getChapterSummaries().isEmpty()) {
            List<FactReference> compactFacts = FactReferenceSource.select(
                    dynamicContext.getChapterSummaries(), startNo, storyRepository, dynamicContext.getStoryDir(),
                    FactReferenceSource.COMPACT_CATALOG_LIMIT);
            int stageStart = blueprint == null || blueprint.getStartChapter() == null
                    ? 1 : Math.max(1, blueprint.getStartChapter() - 1);
            String progress = FactReferenceSource.renderProgressExcerpts(dynamicContext.getChapterSummaries(),
                    startNo, stageStart, storyRepository, dynamicContext.getStoryDir());
            if (!progress.isBlank()) {
                planBlocks.add(new PromptBudgetGuard.Block("里程碑正文依据", FACT_REFERENCE_PRIORITY, true,
                        "【里程碑正文依据】下列是前序章实写片段，逐条区分已经完成、仅有线索、尚未发生。\n" + progress));
            }
            String catalog = FactReferenceSource.renderCompactCatalog(compactFacts, FactReferenceSource.COMPACT_CATALOG_LIMIT);
            if (!catalog.isEmpty()) {
                planBlocks.add(new PromptBudgetGuard.Block("可引用事实目录", FACT_REFERENCE_PRIORITY, true, catalog));
            }
        }
        if (!recallCatalog.text().isEmpty()) {
            planBlocks.add(new PromptBudgetGuard.Block("可选旧事", 4, false, recallCatalog.text()));
        }
        planBlocks.addAll(memoryBlocks);
        String planInput = promptBudgetGuard.assemblePlanInput(startNo, planBlocks);
        dynamicContext.setSceneRecallSources(!recallCatalog.sources().isEmpty() && planInput.contains(recallCatalog.text())
                ? recallCatalog.sources() : Map.of());
        sb.append(planInput);
        sb.append(StoryAuthoringService.renderGuidance(planStoryContext, startNo,
                endNo == null ? startNo : endNo));
        if (cn.novel.yonren.domain.novel.model.valobj.character.CharacterDepthSettings.applies(planStoryContext)) {
            java.util.Collection<String> focusCharacters = extractPlanFocusCharacters(dynamicContext, blueprint);
            sb.append(new cn.novel.yonren.domain.novel.service.armory.character.CharacterContextAssembler()
                    .assembleCompactForWriter(planStoryContext, focusCharacters.isEmpty() ? null : focusCharacters,
                            startNo, dynamicContext.getChapterSummaries()).text());
        }
        boolean singleChapter = endNo != null && endNo == startNo;
        sb.append("\n\n请先规划完整章节计划，不要生成正文。")
                .append("\n要求：");
        if (singleChapter) {
            sb.append("\n1. 本次仅规划第 ").append(startNo).append(" 章（共 1 章），严禁超出此范围。");
            sb.append("\n【人物驱动构思】结合作者要求、卷与阶段方向，参考已写结果与附近预排，")
                    .append("从人物眼下处境和已知信息出发安排本章方向（可承接上一刻，也可略过已知过程从后果写起）。")
                    .append("只定事件因果、冲突与落点，不替写手预写台词原文或固定小动作。");
        } else {
            sb.append("\n0. 【数量锚定·最高优先级，先于一切剧情】本章节数量是硬性契约：")
                    .append("即使剧情在中间某章已被编排为'收束/收尾/本批末章'，也必须规划满全部章节——严禁中途截止输出。");
            if (endNo == null) {
                sb.append("\n1. 章节数量必须等于输入的章节数量。");
            } else {
                sb.append("\n1. 本段只规划第 ").append(startNo).append(" 章至第 ").append(endNo)
                        .append(" 章（共 ").append(endNo - startNo + 1)
                        .append(" 章），严禁超出此范围；且必须输出 ").append(endNo - startNo + 1)
                        .append(" 章一个不少。");
            }
        }
        sb.append("\n2. chapterNo 从 ").append(startNo).append(" 开始连续递增。")
                .append("\n3. 输出 schemaVersion=2，给出 title、goal 与有帮助的轻量 scenes 构思（按实际情节自由决定场数与展开方式，不设固定场数或对白配额）；endingHook 仅在作者明确指定结尾要求时填写，普通章节省略。")
                .append(renderWorldLanguageRule(dynamicContext))
                .append("\n5. 前情中的未决线索仅在与本章情节自然相关时顺势承接，不要求逐条回应或规定回收数量。")
                .append("\n6. 【阶段蓝图】与附近预排仅作方向参考；若已写正文提前兑现、延后或人物选择走向新路径，直接顺着真实前情发展，不要重演已发生过的戏。")
                .append("\n7. chapterType：normal=推进章，transition=过渡/日常/消化章，climax=高潮章，finale=全书最终收束章。")
                .append(lastSegment && blueprint != null && Boolean.TRUE.equals(blueprint.getFinalVolumeDeclared())
                        && ("RESOLUTION".equalsIgnoreCase(blueprint.getStoryPhase())
                        || "EPILOGUE".equalsIgnoreCase(blueprint.getStoryPhase()))
                        ? "仅收官卷末章可标 finale。"
                        : "本段末章不得因批次结束而标 finale。")
                .append("\n8. 既成事实与人物的年龄、身份、已知信息边界高于预想情节；不让角色越过当前外在边界强行主导，也不抹平设定已确立的核心优势。")
                .append("\n9. 标题贴合本章具体事件，避免与近期已用标题重名；不要输出 Markdown，不要输出解释文字。");
        if (!mainLineBlock.isEmpty()) {
            sb.append("\n").append(MAINLINE_REQUIREMENT_MARKER).append("（可选参考）：")
                    .append("下方【章级主线推进】供把握阶段方向；若前文已自然推进或路径变化，直接顺着真实前情写即可，无需硬凑原条目。");
        }
        // 阶段进入护栏只在刚进入本阶段时参考（前 2 章），进入后以实写变化和当前状态为准，不再每章重复贴出
        boolean enteringStage = blueprint != null && (blueprint.getStartChapter() == null
                || startNo <= blueprint.getStartChapter() + 1);
        if (enteringStage && blueprint.getEntryConstraints() != null && !blueprint.getEntryConstraints().isEmpty()) {
            sb.append("\n\n【阶段进入护栏】以下为蓝图预期，须与实写前情核对：");
            for (String constraint : blueprint.getEntryConstraints()) {
                sb.append("\n- ").append(constraint);
            }
            sb.append("\n必要且仍可达成的前提可在场内用过渡补齐。若人物选择已改变路径，沿实际结果调整目标，禁止倒填历史。");
        }
        appendConfirmedHandoff(sb, dynamicContext, blueprint, startNo);
        // 单轨软引导：附近蓝图预排仅作方向参考，不封锁后段、不强绑静态档位或伏笔排期禁令。
        sb.append(mainLineBlock);
        var summaries = dynamicContext.getChapterSummaries();
        appendOutlinePacing(sb, planStoryContext, startNo, endNo, blueprint, summaries);
        String usedTitles = ChapterTitlePolicy.renderUsedTitles(summaries);
        if (usedTitles != null) {
            sb.append(usedTitles);
        }
        if (dynamicContext.getChapterOffset() > 0) {
            sb.append("\n9. 这是续写批次，承接已写正文中的人物状态与未决事项，严禁另起炉灶或重讲已有剧情。");
        }
        sb.append("\n\n【场景构思】scenes 按实际情节自由决定场数与展开方式（谁在场、意图、阻力或转折、叙事作用 function、地点与时间）；普通场景不预设死板 outcome，留给写手按人物反应自然落笔，仅在作者要求、后场依赖或确需交代关键变化时再填 outcome，不替写手写死台词或动作微操。");
        sb.append("\n\ntimeAdvance 与 continuity.displayTime 仅在确实跨时间或交代气候时按实际填写，可留空，不得与已确立时间线矛盾。");
        sb.append(EventEvidenceBinder.planningCue(dynamicContext.getChapterSummaries(), startNo, narrativeOverride));
        sb.append(handoff);
        sb.append(ContinuityRhythmPolicy.renderPlanningGuidance(dynamicContext.getChapterSummaries(), false));
        sb.append("\n\n").append(PLAN_SCHEMA_MARKER).append(":")
                .append("\n{\"chapters\":[{\"chapterNo\":").append(startNo)
                .append(",\"schemaVersion\":2,\"title\":\"建议章节标题\",\"goal\":\"本章核心方向\",")
                .append("\"scenes\":[{\"id\":\"ch-").append(startNo).append("-scene-1\",\"characters\":[\"角色A\"],")
                .append("\"intention\":\"人物此刻要做什么\",\"resistance\":\"实际阻力或内心顾虑\",")
                .append("\"function\":\"本场叙事作用（结果开放；仅必要时补 outcome）\",\"location\":\"\",\"time\":\"\"}],")
                .append("\"continuity\":{\"mode\":\"IMMEDIATE|SAME_DAY|TIME_SKIP\",\"deltaDays\":0,\"climateOrSeason\":\"当前气候或季节\",\"displayTime\":\"世界内展示时间\"},")
                .append("\"timeAdvance\":\"\",\"chapterType\":\"normal\"");
        if (!mainLineBlock.isEmpty()) {
            sb.append(",\"mainLineAdvance\":\"可选：参考的主线方向\"");
        }
        sb.append("}]}");
        return sb.toString();
    }

    private static String boundedContractText(String text, int maxChars) {
        if (StringUtils.isBlank(text)) {
            return "";
        }
        String value = text.strip();
        if (value.length() <= maxChars) {
            return value;
        }
        int end = maxChars - 1;
        if (Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(0, end) + "…";
    }

    private static void appendOutlinePacing(StringBuilder sb, StoryContextEntity story,
                                            int startNo, Integer endNo, StageBlueprintEntity blueprint,
                                            List<ChapterSummaryEntity> summaries) {
        sb.append("\n\n【大纲节奏刻度】\n本次规划从第 ").append(startNo).append(" 章起");
        if (endNo != null && endNo != startNo) {
            sb.append("，止于第 ").append(endNo).append(" 章");
        }
        sb.append('。');
        if (blueprint != null && blueprint.getStartChapter() != null && blueprint.getEndChapter() != null
                && blueprint.getStartChapter() <= startNo && startNo <= blueprint.getEndChapter()) {
            int stageRemaining = blueprint.getEndChapter() - startNo + 1;
            sb.append(" 阶段窗口：第 ").append(blueprint.getStartChapter()).append('–')
                    .append(blueprint.getEndChapter()).append(" 章（含本章余 ").append(stageRemaining).append(" 章）");
            String goal = boundedContractText(StringUtils.normalizeSpace(blueprint.getStageGoal()), 100);
            if (!goal.isEmpty()) {
                sb.append("｜阶段目标：").append(goal);
            }
            sb.append('。');
        }
        OutlineSegmentParser.Outline outline = story == null
                ? OutlineSegmentParser.Outline.EMPTY
                : OutlineSegmentParser.parse(story.getChapterGoal());
        StoryPacing.OutlineAlignment alignment = StoryPacing.align(outline, startNo, summaries);
        var segment = outline.segmentFor(startNo);
        if (alignment.isBehind()) {
            OutlineSegmentParser.OutlineSegment active = alignment.activeSegment();
            OutlineSegmentParser.OutlineSegment target = alignment.chapterSegment() != null
                    ? alignment.chapterSegment() : segment;
            OutlineSegmentParser.OutlineSegment next = alignment.nextSegment();
            sb.append("\n当前实写所处段：第 ").append(active.startChapter()).append('–')
                    .append(active.endChapter()).append(" 章（已超出原章预算 ")
                    .append(alignment.overdueChapters()).append(" 章）");
            String activeTag = boundedContractText(StringUtils.normalizeSpace(
                    StringUtils.defaultIfBlank(active.timeLabel(), active.stageTag())), 80);
            if (!activeTag.isEmpty()) {
                sb.append("｜").append(activeTag);
            }
            if (target != null) {
                sb.append("；按章号对应的目标段：第 ").append(target.startChapter()).append('–')
                        .append(target.endChapter()).append(" 章");
                String targetTag = boundedContractText(StringUtils.normalizeSpace(
                        StringUtils.defaultIfBlank(target.timeLabel(), target.stageTag())), 80);
                if (!targetTag.isEmpty()) {
                    sb.append("｜").append(targetTag);
                }
            }
            if (next != null && target != null
                    && (next.startChapter() != target.startChapter() || next.endChapter() != target.endChapter())) {
                sb.append("；下一待跃迁段：第 ").append(next.startChapter()).append('–')
                        .append(next.endChapter()).append(" 章");
                String nextTag = boundedContractText(StringUtils.normalizeSpace(
                        StringUtils.defaultIfBlank(next.timeLabel(), next.stageTag())), 80);
                if (!nextTag.isEmpty()) {
                    sb.append("｜").append(nextTag);
                }
            }
            sb.append('。');
            if (StringUtils.isNotBlank(alignment.basis())) {
                sb.append("\n进度对齐依据：").append(alignment.basis()).append('。');
            }
            sb.append("\n进度提示：当前实写进度落后于大纲章号位置；请顺着既有实写自然承接推进，")
                    .append("避免提前引入未到期的年代、年龄、境界或身份设定，也不要把前序段已完成事件再次分配。");
        } else if (segment != null && segment.startChapter() > 0 && segment.endChapter() >= segment.startChapter()) {
            int segRemaining = segment.endChapter() - startNo + 1;
            sb.append("\n作者大纲段：第 ").append(segment.startChapter()).append('–')
                    .append(segment.endChapter()).append(" 章（含本章余 ").append(segRemaining).append(" 章）");
            String timeLabel = boundedContractText(StringUtils.normalizeSpace(segment.timeLabel()), 80);
            if (!timeLabel.isEmpty()) {
                sb.append("｜大纲时间范围：").append(timeLabel);
            }
            String milestone = boundedContractText(StringUtils.normalizeSpace(segment.milestone()), 120);
            if (!milestone.isEmpty()) {
                sb.append("｜原段目标：").append(milestone);
            }
            TreeMap<Integer, ChapterSummaryEntity> executed = new TreeMap<>();
            if (summaries != null) {
                for (ChapterSummaryEntity summary : summaries) {
                    Integer no = summary == null ? null : summary.getChapterNo();
                    if (no != null && no >= segment.startChapter() && no < startNo) {
                        executed.put(no, executed.containsKey(no) ? null : summary);
                    }
                }
            }
            int total = segment.endChapter() - segment.startChapter() + 1;
            sb.append("；段内已写 ").append(executed.size()).append('/').append(total).append(" 章。");
            Long days = elapsedExecutedDays(executed, segment.startChapter(), startNo - 1);
            if (days != null) {
                sb.append(" 第 ").append(executed.firstKey()).append(" 章末至第 ")
                        .append(executed.lastKey()).append(" 章末可信跨度 ").append(days).append(" 天。");
            }
        }
        sb.append("\n结合本段方向和已经发生的变化，选择这次最值得展开的部分。可以停留在重要的一刻，也可以略过已知过程，直接从后果写起。\n");
    }

    private static Long elapsedExecutedDays(TreeMap<Integer, ChapterSummaryEntity> executed, int first, int last) {
        if (last <= first || executed.size() != last - first + 1) {
            return null;
        }
        LocalDate start = executedDate(executed.get(first));
        LocalDate end = executedDate(executed.get(last));
        if (start == null || end == null) {
            return null;
        }
        LocalDate previous = start;
        for (ChapterSummaryEntity summary : executed.values()) {
            if (summary == null) {
                return null; // 同一章存在多个摘要版本，无法确认这段时间证据。
            }
            LocalDate date = executedDate(summary);
            if (date != null) {
                if (date.isBefore(previous)) {
                    return null;
                }
                previous = date;
            }
        }
        return ChronoUnit.DAYS.between(start, end);
    }

    /**
     * 规划侧人物焦点提取：优先从最新状态快照出场人物、近 3 章人物账本中提取当前活跃人物；
     * 若无历史（如首章）返回空集合，交由调用方回退全量底色。
     */
    private static java.util.Collection<String> extractPlanFocusCharacters(DefaultArmoryFactory.DynamicContext dynamicContext,
                                                                           StageBlueprintEntity blueprint) {
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        List<ChapterSummaryEntity> summaries = dynamicContext == null ? null : dynamicContext.getChapterSummaries();
        if (summaries != null && !summaries.isEmpty()) {
            List<ChapterSummaryEntity> ordered = summaries.stream()
                    .filter(s -> s != null && s.getChapterNo() != null)
                    .sorted(java.util.Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                    .toList();
            for (int i = ordered.size() - 1; i >= 0 && i >= ordered.size() - 3; i--) {
                ChapterSummaryEntity s = ordered.get(i);
                var snap = s.getStateSnapshot();
                if (snap != null && snap.getCharacterSnapshots() != null) {
                    for (var cs : snap.getCharacterSnapshots()) {
                        if (cs != null && StringUtils.isNotBlank(cs.getName())) {
                            names.add(cs.getName().trim());
                        }
                    }
                }
                if (s.getCharacterStates() != null) {
                    for (var st : s.getCharacterStates()) {
                        if (st != null && StringUtils.isNotBlank(st.getName())) {
                            names.add(st.getName().trim());
                        }
                    }
                }
            }
        }
        return names;
    }

    private static LocalDate executedDate(ChapterSummaryEntity summary) {
        if (summary == null || summary.isPartial() || StringUtils.isBlank(summary.establishedTimePoint())) {
            return null;
        }
        var date = EXECUTED_DATE.matcher(summary.establishedTimePoint().strip());
        if (!date.matches()) {
            return null;
        }
        int group = date.group(1) == null ? 4 : 1;
        int year = Integer.parseInt(date.group(group));
        if (year == 0) {
            return null;
        }
        try {
            return LocalDate.of(year, Integer.parseInt(date.group(group + 1)), Integer.parseInt(date.group(group + 2)));
        } catch (DateTimeException invalidDate) {
            return null;
        }
    }

    /** 只展示相邻、实写且证据仍有效的结果，兼容已持久化的旧预排。 */
    static void appendConfirmedHandoff(StringBuilder sb, DefaultArmoryFactory.DynamicContext context,
                                       StageBlueprintEntity stage, int start) {
        var prior = EffectiveRoutePolicy.previous(context.getStageBlueprints(), stage);
        if (prior == null || prior.getEndChapter() >= start || prior.getExitResults() == null
                || prior.getEvidenceRangeFingerprint() == null
                || !prior.getEvidenceRangeFingerprint().equals(NarrativeEvidenceRange.fingerprint(
                        prior.getStartChapter(), prior.getEndChapter(), context.getChapterSummaries()))) return;
        boolean header = false;
        for (var result : prior.getExitResults()) {
            if (result == null || !Boolean.TRUE.equals(result.getMet()) || StringUtils.isBlank(result.getEvidence())
                    || result.getChapterNo() == null || result.getChapterNo() < prior.getStartChapter()
                    || result.getChapterNo() > prior.getEndChapter()) continue;
            if (!header) {
                sb.append("\n【上阶段已核验结果】若旧排期或结转仍要求完成同一行动，承接其后果，不重演。后续变化以最新实写为准。\n");
                header = true;
            }
            sb.append("- 第").append(result.getChapterNo()).append("章：").append(result.getCondition())
                    .append("「").append(result.getEvidence()).append("」\n");
        }
    }

    static PromptContext referenceContext(PromptContext context, StageBlueprintEntity blueprint,
                                          List<ChapterSummaryEntity> history, int start, int end) {
        if (context == null) return null;
        var previous = previousSummary(history, start);
        StringBuilder brief = new StringBuilder();
        if (StringUtils.isNotBlank(context.getChapterBrief())) {
            brief.append(StringUtils.left(context.getChapterBrief().strip(), 200));
        }
        if (previous != null && StringUtils.isNotBlank(previous.getSummary())) {
            String summary = previous.getSummary().strip();
            if (!brief.isEmpty()) brief.append('\n');
            brief.append("上章结果：").append(StringUtils.right(summary, 180));
        }
        if (blueprint != null) {
            String direction = plannedAdvance(blueprint, start, end);
            String goal = StringUtils.defaultIfBlank(direction, blueprint.getStageGoal());
            if (StringUtils.isNotBlank(goal)) {
                if (!brief.isEmpty()) brief.append('\n');
                brief.append("本段蓝图拟议方向：").append(StringUtils.left(goal.strip(), 320));
            }
        }
        return context.toBuilder().chapterNo(start)
                .skipDynamicReferences(true)
                .chapterBrief(StringUtils.defaultIfBlank(brief.toString(), context.getChapterBrief())).build();
    }

    private static ChapterSummaryEntity previousSummary(List<ChapterSummaryEntity> history, int start) {
        if (history == null) return null;
        return history.stream().filter(java.util.Objects::nonNull)
                .filter(summary -> Integer.valueOf(start - 1).equals(summary.getChapterNo()))
                .findFirst().orElse(null);
    }

    private static String continuationBlock(int start, String tail,
                                            List<ChapterSummaryEntity> history,
                                            ChapterMemoryService chapterMemoryService) {
        var previous = previousSummary(history, start);
        if (previous == null && StringUtils.isBlank(tail)) return "";
        StringBuilder block = new StringBuilder("【上一章实际落点】以正式正文为准：先辨认上章已经兑现的行动、交割和决定，再紧接往下推进新变化，不重演已做完的操作。\n");
        if (StringUtils.isNotBlank(tail)) {
            String trimmedTail = StringUtils.defaultIfBlank(
                    chapterMemoryService == null ? null : chapterMemoryService.tailByParagraph(tail, 600),
                    clipTail(tail, 600));
            block.append("章末原文：\n").append(trimmedTail).append('\n');
        }
        if (previous != null) {
            if (previous.getItemStates() != null) {
                previous.getItemStates().stream().filter(FactAuthority::isWorldFact)
                        .limit(4)
                        .forEach(e -> block.append("- 章末物品状态：").append(e.getName().strip())
                                .append("｜").append(e.getStatus().strip()).append('\n'));
            }
            if (previous.getCharacterStates() != null) {
                previous.getCharacterStates().stream().filter(FactAuthority::isWorldFact)
                        .limit(4)
                        .forEach(e -> block.append("- 章末人物状态：").append(e.getName().strip())
                                .append("｜").append(e.getStatus().strip()).append('\n'));
            }
            CharacterStateProjector.projection(history, start, null, 0, 0).confirmedFacts().values().stream()
                    .filter(fact -> fact.chapterNo() == start - 1 && fact.kind() == CharacterEffect.Kind.COMMITMENT)
                    .filter(fact -> fact.state() == CharacterEffect.State.ACCEPTED)
                    .limit(3).forEach(fact -> block.append("- 尚待履行的承诺：").append(fact.character())
                            .append("｜").append(fact.value()).append('\n'));
        }
        return block.toString();
    }

    private static String clipTail(String tail, int maxChars) {
        String clean = tail.strip();
        if (clean.length() <= maxChars) {
            return clean;
        }
        return clean.substring(clean.length() - maxChars);
    }

    /** 按题材生成世界语言约束；只有玄幻题材才出现仙侠词表，其他题材保持中性。 */
    private String renderWorldLanguageRule(DefaultArmoryFactory.DynamicContext dynamicContext) {
        StoryContextEntity context = dynamicContext.getStoryContextEntity();
        GenreType genre = GenreType.match(context == null ? null : context.getTheme(),
                context == null ? null : context.getStyle());
        StringBuilder rule = new StringBuilder("\n4. 关键事件、目标、结尾悬念必须使用与故事题材、时代、人物身份一致的世界内语言，")
                .append("不写入作者分析语或时代外技术黑话；设定允许的认知超前与特殊能力必须保留，身体与外部处境仍受既有约束。");
        if (genre == GenreType.FANTASY) {
            rule.append("玄幻/仙侠优先使用灵气、阵纹、符箓、灵脉、宗门、法宝等既有设定词，禁把现代工程或网络黑话当成世界内概念（至多作心理类比，不进入计划事件名词）。");
        } else if (genre == GenreType.WUXIA || genre == GenreType.HISTORY || genre == GenreType.MAGIC) {
            rule.append("非现代/架空题材保持语汇纯粹，禁把现代工程或网络黑话当成世界内概念（不进入计划事件名词）。");
        }
        return rule.toString();
    }

    static void appendDensityFeedback(StringBuilder sb, List<ChapterSummaryEntity> summaries) {
        appendDensityFeedback(sb, summaries, false);
    }

    static void appendDensityFeedback(StringBuilder sb, List<ChapterSummaryEntity> summaries, boolean directMode) {
        if (summaries == null || summaries.isEmpty()) {
            return;
        }
        List<ChapterSummaryEntity> recent = summaries.subList(
                Math.max(0, summaries.size() - DENSITY_LOOKBACK), summaries.size());
        List<String> lowDensity = recent.stream()
                .filter(s -> s != null && s.getValidChars() != null && s.getValidChars() < LOW_DENSITY_CHARS)
                .filter(s -> !ChapterType.of(s.getChapterType()).isTransition())
                .map(s -> "第" + s.getChapterNo() + "章（实际 " + s.getValidChars() + " 有效字 / "
                        + (s.getKeyEventCount() == null ? "?" : s.getKeyEventCount()) + " 个关键事件）")
                .toList();
        if (!lowDensity.isEmpty()) {
            sb.append("\n\n【篇幅观测】以下章节低于历史篇幅参考线：")
                    .append(String.join("、", lowDensity))
                    .append("。仅凭字数不能判定供给不足；核对原有场景的关键过程与结果是否完整。")
                    .append("若内容已完整，保留其篇幅和静场功能；若确有缺口，补足该缺口，不增加固定事件数、对白或冲突。");
        }

        // 对称的另一侧：篇幅超标。判定用参考上沿，且**不豁免过渡章**（理由见方法注释）
        int maxRef = ChapterLengthPolicy.maxReference(directMode);
        List<String> bloated = recent.stream()
                .filter(s -> s != null && s.getValidChars() != null
                        && s.getValidChars() > maxRef)
                .map(s -> "第" + s.getChapterNo() + "章（" + s.getValidChars() + " 有效字"
                        + (s.getChapterType() == null ? "" : " / " + s.getChapterType())
                        + "，仅 " + (s.getKeyEventCount() == null ? "?" : s.getKeyEventCount()) + " 个关键事件）")
                .toList();
        if (!bloated.isEmpty()) {
            sb.append("\n\n【篇幅观测】以下章节超出历史篇幅参考区间：")
                    .append(String.join("、", bloated))
                    .append("。字数和事件条数只供观察，不能据此认定注水。")
                    .append("核对是否有无新阅读功能的复述；必要的长交流、心理、环境和后果消化应保留，")
                    .append("不为收紧篇幅删掉有效内容，也不靠增加事件满足统计。");
        }
    }

    /** 对白轮次仅作观测，交付与表达方式由具体场景决定。 */
    static void appendDialogueCollapseFeedback(StringBuilder sb, List<ChapterSummaryEntity> summaries) {
        if (summaries == null || summaries.isEmpty()) {
            return;
        }
        String genre = summaries.stream()
                .filter(java.util.Objects::nonNull)
                .map(ChapterSummaryEntity::getStoryGenre)
                .filter(java.util.Objects::nonNull)
                .findFirst().orElse(null);
        double line = DialogueRatioPolicy.densityDegraded(genre);
        List<ChapterSummaryEntity> recent = summaries.subList(
                Math.max(0, summaries.size() - DIALOGUE_LOOKBACK), summaries.size());
        List<String> collapsed = recent.stream()
                .filter(s -> s != null && s.getDialogueUtterances() != null && s.getValidChars() != null
                        && s.getValidChars() > 0)
                .filter(s -> !ChapterType.of(s.getChapterType()).isTransition())
                .filter(s -> DialogueRatioPolicy.utteranceDensity(
                        s.getDialogueUtterances(), s.getValidChars()) < line)
                .map(s -> "第" + s.getChapterNo() + "章（" + String.format("%.1f",
                        DialogueRatioPolicy.utteranceDensity(s.getDialogueUtterances(), s.getValidChars()))
                        + " 次/千字）")
                .toList();
        if (collapsed.isEmpty()) {
            return;
        }
        sb.append("\n\n【对白轮次观测】以下章节的对白轮次较少：")
                .append(String.join("、", collapsed))
                .append("（历史参考线 ").append(String.format("%.1f", line)).append(" 次/千字）。")
                .append("此统计不能判定场景无效，不据此增加对白、交锋或人物。")
                .append("只核对计划承诺的交流是否实际完成；独处、动作、内心推演与静场可以保持少言，")
                .append("必要交流应交代双方的意图和回应，而非填满轮次。");
    }

    static void appendForeshadowSpanFeedback(StringBuilder sb, List<ChapterSummaryEntity> summaries) {
        appendForeshadowSpanFeedbackFromSamples(sb, ForeshadowSpanPolicy.feedbackSpans(summaries));
    }

    private static void appendForeshadowSpanFeedbackFromSamples(StringBuilder sb, List<ForeshadowSpanPolicy.Span> all) {
        int total = all.size();
        if (total < ForeshadowSpanPolicy.MIN_SAMPLES_FOR_FEEDBACK) return;
        var shortest = all.stream().filter(ForeshadowSpanPolicy.Span::shortLived)
                .sorted(Comparator.comparingInt(ForeshadowSpanPolicy.Span::chapters)).toList();
        int shortCount = shortest.size();
        if ((double) shortCount / total <= ForeshadowSpanPolicy.SHORT_SPAN_RATE_LINE) return;
        double avg = all.stream().mapToInt(ForeshadowSpanPolicy.Span::chapters).average().orElse(0.0);
        String avgText = String.format("%.1f", avg);
        List<String> samples = shortest.stream().limit(3)
                .map(s -> "第" + s.plantChapterNo() + "章埋 → 第" + s.resolveChapterNo() + "章收（"
                        + s.chapters() + " 章）")
                .toList();

        sb.append("\n\n【伏笔长度反馈】已回收的 ").append(total).append(" 条伏笔中，")
                .append(shortCount).append(" 条在 ").append(ForeshadowSpanPolicy.SHORT_SPAN_CHAPTERS)
                .append(" 章内就兑现（平均跨度仅 ").append(avgText).append(" 章）：")
                .append(String.join("；", samples)).append("。")
                .append("\n**这不叫伏笔，叫待办事项**——埋下去立刻收，读者来不及惦记，悬念就没有重量。")
                .append("\n本段计划必须拉开跨度，具体做法：")
                .append("\n1. **分层**：每段至少安排 1 条**长线**伏笔（跨度 ≥")
                .append(ForeshadowSpanPolicy.SHORT_SPAN_CHAPTERS * 3)
                .append(" 章，本段只做铺垫与强化，明确不兑现），与短平快的支线包袱并存；")
                .append("\n2. **禁止约定式伏笔**：不要把兑现日写进埋设章的计划里（如'后天带合同登门'）。")
                .append("改为只埋**信息缺口**（一句反常的话、一个未解释的物件），让读者自己去猜，")
                .append("兑现时机由后续段落的规划决定，而不是埋设时就定死；")
                .append("\n3. **自然延迟满足**：若某条伏笔本可立即兑现，优先让它**先沉淀一到两章**——")
                .append("通过人物处境变化或实质性的新线索/新阻力拉出悬念张力，暂不展开时保持克制，绝不强行编造廉价“被打断”戏注水。");
    }

    static void appendMainLineBlock(StringBuilder sb, StageBlueprintEntity blueprint,
                                    int startNo, int endNo) {
        if (blueprint == null || blueprint.getMainLineByChapter() == null
                || blueprint.getMainLineByChapter().isEmpty() || endNo < startNo) {
            return;
        }
        int windowFrom = Math.max(1, startNo - 1);
        int windowTo = endNo + 2;
        List<String> lines = new ArrayList<>();
        for (StageBlueprintEntity.MainLineBeat beat : blueprint.getMainLineByChapter()) {
            if (beat == null || beat.getChapterNo() == null || StringUtils.isBlank(beat.getAdvance())) {
                continue;
            }
            if (beat.getChapterNo() < windowFrom || beat.getChapterNo() > windowTo) {
                continue;
            }
            lines.add("  参考第" + beat.getChapterNo() + "章：" + beat.getAdvance());
        }
        if (lines.isEmpty()) {
            return;
        }
        sb.append("\n\n【蓝图附近预排（仅供参考与启发，不要求逐字照抄）】");
        for (String line : lines) {
            sb.append("\n").append(line);
        }
        sb.append("\n说明：以上预排仅用于把握阶段方向，若已写正文提前兑现、延后或人物选择走向新路径，请顺着实际前情自然编排，不必硬掰回旧排期。");
    }

    private static void appendReservedMilestones(StringBuilder sb, StageBlueprintEntity blueprint, int endNo) {
        if (blueprint == null || blueprint.getMainLineByChapter() == null) return;
        var reserved = blueprint.getMainLineByChapter().stream()
                .filter(java.util.Objects::nonNull)
                .filter(beat -> beat.getChapterNo() != null && beat.getChapterNo() > endNo
                        && StringUtils.isNotBlank(beat.getAdvance()))
                .sorted(Comparator.comparing(StageBlueprintEntity.MainLineBeat::getChapterNo))
                .limit(6).toList();
        if (reserved.isEmpty()) return;

        sb.append("\n\n【后段里程碑】以下是本次范围之后的安排。当前章可以建立条件、呈现已经发生的线索及其影响，")
                .append("尚未交付的核心行动和结论留到各自的规划窗口。不要将下列内容写进本段的场景结果或章末悬念。");
        for (var beat : reserved) {
            sb.append("\n- 第").append(beat.getChapterNo()).append("章：")
                    .append(boundedContractText(beat.getAdvance(), 120));
        }
    }

    private static String plannedAdvance(StageBlueprintEntity blueprint, int start, int end) {
        if (blueprint == null) return "";
        var beats = blueprint.getMainLineByChapter();
        return beats == null ? "" : beats.stream().filter(java.util.Objects::nonNull)
                .filter(beat -> beat.getChapterNo() != null && beat.getChapterNo() >= start && beat.getChapterNo() <= end)
                .map(StageBlueprintEntity.MainLineBeat::getAdvance)
                .filter(StringUtils::isNotBlank)
                .collect(Collectors.joining("；"));
    }
}
