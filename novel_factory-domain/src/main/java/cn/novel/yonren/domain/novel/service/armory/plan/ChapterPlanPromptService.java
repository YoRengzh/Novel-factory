package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay;
import cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeEvidenceRange;
import cn.novel.yonren.domain.novel.service.armory.narrative.EventEvidenceBinder;
import cn.novel.yonren.domain.novel.service.armory.narrative.EffectiveRoutePolicy;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect;
import cn.novel.yonren.domain.novel.model.valobj.plan.FactReference;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.domain.novel.service.armory.authoring.StoryAuthoringService;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmInvokeService;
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
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowIds;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowLedgerPressurePolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowReplay;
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
    private LlmInvokeService llmInvokeService;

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

    /** 单段规划注入的限期回收条数上限：超出部分留在账本，下次阶段出口重新裁决（自愈，不丢线索） */
    private static final int SETTLEMENT_INJECTION_LIMIT = 12;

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

    /** 只在规划触及缺口时续排，保留已经确定的章号（含路线修订）。空表沿用旧书无排期模式。 */
    public void ensureMainLineWindow(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext context,
                                     RollingOutlineService.StageSegment segment) {
        var stage = segment.blueprint();
        if (stage == null || stage.getEndChapter() == null
                || stage.getMainLineByChapter() == null || stage.getMainLineByChapter().isEmpty()) return;

        var scheduled = new TreeSet<Integer>();
        for (var beat : stage.getMainLineByChapter()) {
            if (beat != null && beat.getChapterNo() != null && StringUtils.isNotBlank(beat.getAdvance())) {
                scheduled.add(beat.getChapterNo());
            }
        }
        int cursor = Math.max(segment.startChapter(), context.getMainLineSkippedThrough() + 1);
        int stageEnd = stage.getEndChapter();
        while (cursor <= Math.min(segment.endChapter(), stageEnd)) {
            if (scheduled.contains(cursor)) {
                cursor++;
                continue;
            }
            int end = RollingOutlineService.mainLineWindowEnd(stage, cursor);
            Integer next = scheduled.higher(cursor);
            if (next != null) end = Math.min(end, next - 1);
            if (context.getJob() != null) context.getJob().checkActive();
            var patch = requestMainLineWindow(command, context, stage, cursor, end);
            if (patch == null) {
                context.setMainLineSkippedThrough(end);
                log.warn("第 {}–{} 章主线续排不可用，本批该区间沿用阶段目标和场景校验", cursor, end);
            } else {
                var beats = new ArrayList<>(stage.getMainLineByChapter());
                beats.removeIf(b -> b == null || b.getChapterNo() == null || StringUtils.isBlank(b.getAdvance()));
                beats.addAll(patch.mainLineByChapter());
                beats.sort(Comparator.comparingInt(StageBlueprintEntity.MainLineBeat::getChapterNo));
                stage.setMainLineByChapter(beats);
                log.info("第 {} 阶段主线续排完成，第 {}–{} 章", stage.getStageNo(), cursor, end);
            }
            cursor = end + 1;
        }
    }

    private RollingOutlineService.MainLinePatch requestMainLineWindow(ArmoryCommandEntity command,
            DefaultArmoryFactory.DynamicContext context, StageBlueprintEntity stage, int start, int end) {
        var story = command.getStoryContextEntity();
        String prompt = rollingOutlineService.buildMainLineWindowPrompt(story, stage,
                context.getChapterSummaries(), start, end);
        var ctx = PromptContext.builder().theme(story.getTheme()).style(story.getStyle())
                .chapterNo(start).skipDynamicReferences(true).build();
        var prompts = new LinkedHashMap<String, String>();
        String raw;
        try {
            raw = llmInvokeService.invoke(command.getStoryVO(), PromptScene.STAGE_BLUEPRINT, ctx, prompt, prompts);
        } catch (RuntimeException failure) {
            LlmErrorClassifier.rethrowControlSignal(failure);
            log.warn("主线续排调用失败，第 {}–{} 章：{}", start, end, failure.getMessage());
            return null;
        }
        if (context.getUsedPromptMap() != null) {
            prompts.forEach((key, value) -> context.getUsedPromptMap().put("mainline:" + start + "-" + end + ":" + key, value));
        }
        return rollingOutlineService.parseMainLinePatch(raw, start, end);
    }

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
        // 二期/三期/五期：相关性检索唤醒久远记忆（窗口外章节摘要 + 账本/设定 + 世界集合 bible）。
        // 失败语义：瞬时失败在服务内已有界重试，重试耗尽/确定性失败降级为空召回并 WARN 留痕
        //（RECALL_DEGRADED），不终止作业
        List<StoryMemoryService.RecallHit> recallHits = storyMemoryService.retrieve(
                module, dynamicContext.getStoryDir(),
                storyMemoryService.buildPlanQuery(dynamicContext.getStoryContext(), direction),
                recallMinChapterNo(dynamicContext.getChapterSummaries()),
                worldId);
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
        // 新书首段（无摘要）：追加设定兜底年龄锚——否则首段计划在零年龄约束下生成，
        // 计划层会写下主角当前阶段做不到的事件（实测：幼龄主角"翻账本对数目"这类跨阶段行为）
        StoryContextEntity planStoryContext = dynamicContext.getStoryContextEntity();
        if (planStoryContext != null) {
            chapterMemoryService.prependSettingsAnchorIfNoSummaries(memoryBlocks,
                    dynamicContext.getChapterSummaries(),
                    planStoryContext.getWorldSetting(), planStoryContext.getProtagonist(),
                    planStoryContext.getOutline());
        }
        // 实体档案（E1）：规划路径（item=null）注入最久未见的休眠实体——
        // 规划层据此安排"谁重新出场"，避免配角蒸发（正文路径的按章提及过滤见 ChapterWorker）
        memoryBlocks.addAll(chapterMemoryService.buildEntityDossierBlocks(
                dynamicContext.getChapterSummaries(), null, dynamicContext.getConsistencyIndex()));

        StringBuilder sb = new StringBuilder();
        // 导演通道：作者创作要点置于 prompt 最顶部（不可裁剪，优先级高于一切规划约束）
        sb.append(cn.novel.yonren.domain.novel.service.armory.CreativeNotes
                .block(dynamicContext.getCreativeNotes()));
        // 稳定设定是固定契约，而非可整块淘汰的输入（即使标成不可截断，预算不足也会整块丢弃）。
        String corePremise = boundedContractText(dynamicContext.getCorePremiseAnchor(), CORE_PREMISE_MAX_CHARS);
        if (!corePremise.isEmpty()) {
            sb.append("【核心立意与主角优势锚】\n").append(corePremise).append("\n\n");
        }
        appendOpeningContract(sb, startNo, endNo);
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
        planBlocks.add(new PromptBudgetGuard.Block("故事设定", 5, true, dynamicContext.getStoryContext()));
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
        planBlocks.addAll(memoryBlocks);
        String planInput = promptBudgetGuard.assemblePlanInput(startNo, planBlocks);
        sb.append(planInput);
        sb.append(StoryAuthoringService.renderGuidance(planStoryContext, startNo,
                endNo == null ? startNo : endNo));
        if (cn.novel.yonren.domain.novel.model.valobj.character.CharacterDepthSettings.applies(planStoryContext)) {
            sb.append(new cn.novel.yonren.domain.novel.service.armory.character.CharacterContextAssembler()
                    .assembleCompactForWriter(planStoryContext, null, startNo).text());
        }
        sb.append("\n\n请先规划完整章节计划，不要生成正文。")
                .append("\n要求：")
                .append("\n0. 【数量锚定·最高优先级，先于一切剧情】本章节数量是硬性契约：")
                .append("即使剧情在中间某章已被编排为'收束/收尾/本批末章'，也必须规划满全部章节——收束章之后的章节用于收束余韵与下批引子，严禁中途截止输出。");
        if (endNo == null) {
            sb.append("\n1. 章节数量必须等于输入的章节数量。");
        } else {
            sb.append("\n1. 本段只规划第 ").append(startNo).append(" 章至第 ").append(endNo)
                    .append(" 章（共 ").append(endNo - startNo + 1)
                    .append(" 章），严禁超出此范围；且必须输出 ").append(endNo - startNo + 1)
                    .append(" 章一个不少。");
            if (endNo == startNo) {
                sb.append("\n【逐章人物驱动推演】从上章实际结尾出发，先确定谁眼下最急、凭已知信息先做哪一步，写进 intention/resistance/outcome。")
                        .append("按事件需要安排场次，必须推动实质性局面变化（换场、矛盾升级、利益交割或新危机），严禁多章死守同地重复同类排查动作，或把一场能演完的冲突拆章挤牙膏。")
                        .append("只定事件因果、冲突转折与本场落点，禁止替写手预写比喻台词、固定小动作（如搓手/敲桌/蹭脚尖）或角色自我解释话术；")
                        .append("关键物件与伏笔随实际需要自然带出，不安排脱离当下事务的逐项验物证或打卡留伏笔，且动作写清具体人名。");
            }
        }
        sb.append("\n2. chapterNo 从 ").append(startNo).append(" 开始连续递增")
                .append("\n3. 每章输出 schemaVersion=2 的 scenes 场景计划，并保留章级 goal 与 endingHook；")
                .append("endingHook 写读者在章末现场能经历的具体变化（行动、回应、未解异象或当场决定，可为未决或余韵），严禁写成“从此踏上新征程”类空泛点题，也不得复述场内已交付结果。固定视角下不安排主角临时回头或偷听。")
                .append(renderWorldLanguageRule(dynamicContext))
                .append("\n5. 若前情记忆带有【伏笔账·待回收】:标【硬】的条目，本章计划必须逐条显式评估——")
                .append("若场景相关，列入回收并注明来源（如\"回收第N章埋设的XX\"）；")
                .append("无关则在 goal 末尾括号注明（第N章XX与本章场景无关：一句理由）。")
                .append("标【软】的条目仅在剧情自然触及时回收，严禁强行注水，每章合计至多安排 1 条回收。")
                .append("\n6. 【阶段蓝图】任务仅作方向语境，无需每章都推进任务，严禁为凑任务强行编造事件或透支后段高潮。")
                .append("\n7. chapterType 标记：normal=推进章，transition=过渡/蓄势/消化章，climax=高潮章，finale=全书最终收束章。")
                .append(lastSegment && blueprint != null && Boolean.TRUE.equals(blueprint.getFinalVolumeDeclared())
                        && ("RESOLUTION".equalsIgnoreCase(blueprint.getStoryPhase())
                        || "EPILOGUE".equalsIgnoreCase(blueprint.getStoryPhase()))
                        ? "只有收官卷的最后一章才标 finale；remainingFinaleBeats 必须在正文中全部完成"
                        : "本段末章不得因批次结束而标 finale；全书至少一个 climax")
                .append("\n8. 既成事实与能力限制高于预想情节；人物行动从已知信息、目标与关系出发，不要求每场转折或付出代价，也不设句长或互动配额。")
                .append("人物在场景中的对外发言、体能行动与话语权不得越过当前阶段已确立的外在表达与行动边界；")
                .append("若角色受年龄、生理、身份或伪装约束，须安排符合其当前外壳的迂回推进方式（如借势他人、物证契机或私下行动），")
                .append("并将核心优势优先落在内心判断、信息差选点与合乎外壳的行动上，不得强行指派超格发言、越级主导议事或让旁人无波澜配合。");
        if (ChapterPlanChecks.hasUsableLadder(blueprint)) {
            sb.append("\n8.1 ⚠️ suspenseBeat——**粗档位校验字段**：每章必须回填")
                    .append("「本章结束时核心悬念所处的档位」的**原文**，逐字取自下方【悬念推进锚】的档位表。")
                    .append("规范：不得缺失、索引不得倒退。粗档位不是逐章节拍，允许多章同档；")
                    .append("但只有每章 mainLineAdvance 已与蓝图逐字对表，且去掉章号/线名/档位等标签后仍非空、非重复，")
                    .append("才能豁免同档停留及 suspenseBeat 重复门禁。实际推进以 scenes 为准，")
                    .append("不要给 suspenseBeat 追加文字制造差异。无蓝图或缺少可核验细推进时保留原门禁：")
                    .append("相邻 suspenseBeat 不得重复，非 transition 章不得连续 3 章停在同一档。")
                    .append("**严禁把'产生怀疑 → 自我否定 → 回到原点'当成推进**；")
                    .append("不要为了机械换档提前揭谜，也不要原地循环。");
        }
        // 粗档位用于排序，章级主线原文用于追溯；两者均不替代场景的实际行动和结果。
        if (!mainLineBlock.isEmpty()) {
            sb.append("\n").append(MAINLINE_REQUIREMENT_MARKER).append("——**蓝图原文追溯**：")
                    .append("**逐字取自**下方【章级主线推进】块中对应章号的原文。未列章号省略此字段。")
                    .append("不得改写、替换或追加解释；去掉章号/线名/档位等标签后，各章不得重复——")
                    .append("漏填已列章号或推进雷同会被驳回并要求重新规划。")
                    .append(ChapterPlanChecks.MAIN_LINE_SCENE_GUIDANCE);
        }
        sb.append("\n9. 不要输出 Markdown，不要输出解释文字");
        if (blueprint != null && blueprint.getEntryConstraints() != null && !blueprint.getEntryConstraints().isEmpty()) {
            sb.append("\n\n【阶段进入护栏】以下为蓝图预期，须与实写前情核对：");
            for (String constraint : blueprint.getEntryConstraints()) {
                sb.append("\n- ").append(constraint);
            }
            sb.append("\n必要且仍可达成的前提可在场内用过渡补齐。若人物选择已改变路径，沿实际结果调整目标，禁止倒填历史。");
        }
        appendConfirmedHandoff(sb, dynamicContext, blueprint, startNo);
        if (ChapterPlanChecks.hasUsableLadder(blueprint)) {
            sb.append("\n\n【悬念推进锚】本书核心悬念：")
                    .append(blueprint.getCoreSuspense() == null ? "（蓝图未给出）" : blueprint.getCoreSuspense());
            sb.append("\n该悬念的推进档位表（每章必须回填 suspenseBeat，**逐字取自下表**）：");
            List<String> ladder = blueprint.getSuspenseLadder();
            for (int i = 0; i < ladder.size(); i++) {
                sb.append("\n  ").append(i + 1).append(". ").append(ladder.get(i));
            }
            sb.append("\n规则：档位不得缺失、索引**不得倒退**；")
                    .append("逐章的实际变化写在 scenes，不给 suspenseBeat 堆字，也不改写 mainLineAdvance。")
                    .append("只有蓝图逐字对表且去标签后非空、非重复的细推进，才能允许连续同档并复用档位原文；")
                    .append("缺少上述证据时保留原重复/同档门禁。同粗档本身不等于语义停滞，也不要求提前揭谜。")
                    .append("注意'产生怀疑又被自我否定圆回'**不算推进**。");
        }
        // 章级主线推进块：与档位锚并列。档位锚给"纵向的格子"，本块给"横向的动作"。
        // 只渲染本段用得到的那几章——蓝图可能覆盖 15 章而本段只有 5 章，多渲染纯占预算。
        sb.append(mainLineBlock);
        if (rolling && !mainLineBlock.isEmpty()) {
            sb.append("\n只安排本章范围内的变化，不用后续安排反推过去发生了什么，也不提前兑现后段里程碑。");
        } else if (endNo != null) {
            appendReservedMilestones(sb, blueprint, endNo);
        }
        var summaries = dynamicContext.getChapterSummaries();
        appendOutlinePacing(sb, planStoryContext, startNo, endNo, blueprint, summaries);
        var settlements = dynamicContext.getForeshadowSettlements();
        var foreshadows = ForeshadowReplay.through(summaries, settlements, startNo - 1);
        // 结算只催仍在途且未在养的同一条线；排期块按身份让位，不吞同名的另一条线。
        var recoveries = linkedRecoveries(settlements, startNo, foreshadows);
        appendSettlementRecoveryTargets(sb, recoveries, startNo);
        if (endNo != null) {
            Set<ForeshadowReplay.Line> listed = recoveries.stream().limit(SETTLEMENT_INJECTION_LIMIT)
                    .map(foreshadows::find).collect(Collectors.toSet());
            appendForeshadowScheduleBlock(sb, dynamicContext.getForeshadowSchedules(), startNo, endNo,
                    Set.of(), foreshadows, listed);
        }
        appendCoreForeshadowIds(sb, foreshadows);
        // 伏笔寿命和账本压力消费相同的投影，不再读取摘要的候选回收字符串。
        appendForeshadowSpanFeedbackFromSamples(sb, ForeshadowSpanPolicy.feedbackSpansFromProjection(foreshadows));
        String ledgerPressure = ForeshadowLedgerPressurePolicy.renderFromProjection(
                summaries, foreshadows, startNo - 1, LEDGER_PRESSURE_LOOKBACK);
        if (ledgerPressure != null) {
            sb.append(ledgerPressure);
        }
        // 地点轨迹：把"最近都在哪儿、哪些地点已建立"摆给规划层——观测不到就不会被修
        String placeBlock = PlaceTrajectoryPolicy.renderTrajectory(dynamicContext.getChapterSummaries());
        if (placeBlock != null) {
            sb.append(placeBlock);
        }
        // 已用章节标题：把清单摆到"起名那一刻"才是治本——检测只能事后记 MINOR 债
        String usedTitles = ChapterTitlePolicy.renderUsedTitles(dynamicContext.getChapterSummaries());
        if (usedTitles != null) {
            sb.append(usedTitles);
        }
        // 关系轨迹：把 RELATION 事实聚合的"当前关系态"摆到规划那一刻
        String relationBlock = RelationTrajectoryPolicy.renderTrajectory(dynamicContext.getChapterSummaries());
        if (relationBlock != null) {
            sb.append(relationBlock);
        }
        // 已用情节模式：重复的源头在规划层，上移到编排这一刻
        String usedPatterns = UsedPatternPolicy.render(
                dynamicContext.getChapterSummaries(), startNo, UsedPatternPolicy.PLAN_LOOKBACK);
        if (usedPatterns != null) {
            sb.append(usedPatterns);
        }
        if (dynamicContext.getChapterOffset() > 0) {
            sb.append("\n9. 这是续写批次，承接已写正文中的人物状态与悬念，严禁另起炉灶或重讲已有剧情。");
        }
        sb.append("\n\n【场景编排】scenes 是唯一生成源，禁止双份独立生成，不设固定场数、事件条数或对白配额；多方冲突的出场顺序、信息差与时间差按情境决定。")
                .append("按场景重要性展开起因、行动、回应和结果，不为场景数量、轮次或通用字数目标制造内容。")
                .append("每场提供 id、characters、intention（人物依据当时所知想达成什么）、resistance（实际阻力，静场可用过渡/消化/余韵/静场或 TRANSITION/DIGESTION/AFTERGLOW/QUIET 标注在 function）、")
                .append("outcome（本场实际改变的处境、认识或后续选择）、function（叙事作用）、location/time（同建筑换房间或楼层时写清子空间，characters 只列实际在场人），")
                .append("以及精简 causality.steps（只写决定性行动 actor/action 与回应 responder/response）。")
                .append("人物的选择应有当时可知的依据，必要时交代取舍。按发生顺序区分入场事实与场内新知，同一事实的时点、数量和归属在各字段保持一致。")
                .append("\n若场景必须依赖前章已经发生的变化，在 causality.constraints 中直接填【可引用事实目录】短编号（如 [\"F1\"]，也兼容 ledger/subject/chapterNo），不改写状态。无目录依据时不要编造引用。")
                .append("核对隐含前提，区分已作决定与实际履行、人物说法与客观结果。无依据时保留未知、改从现状行动或在场内取得证据，不能只删引用却沿用结论。")
                .append("\n确实揭晓已埋、未结案的伏笔时，先在该场 outcome 写可观察的兑现结果，")
                .append("再另起一行标记【本章回收 F7-2】（示例，换成该线的真实 F 编号）。每行一个，")
                .append("标记不进正文。同章提及、猜测、否定或仅推进不加标记，不提前兑现有章号上限的伏笔。")
                .append("\n可选 subtext：最多两行，用全角｜分隔。内心｜在场原名｜角色此刻已知信息上的盘算，")
                .append("只给当前视角；可见｜在场原名｜与该角色本场 action 或 response 逐字相同的当场反应。")
                .append("没有合适内容则省略，不填秘密答案、未来知识、新事实或可直接复述的台词。")
                .append("\nnormal / climax 章给出可选 chapterPayoff：直接摘用本章某个场景 outcome 中读者可感知的一小段结果，")
                .append("可以是实得收益、破局、认知变化或关系推进，不新添事件或提前开谜底。endingHook 单独描述收束落点，")
                .append("容许安静余波，收束点不另造事件。")
                .append("\n铁律：只定事件因果、冲突转折与落点，禁止替写手预写比喻台词、固定小动作或大段自我解释说辞；")
                .append("承接已完成的变化，避免重复演绎同一过程，引用事实时直接填【可引用事实目录】短编号（如 [\"F1\"]）或 ledger/subject/chapterNo（禁止手编 hash/evidence），无实际引用或核验任务时 entryStates=[]、milestoneRefs=[]。");
        Integer latestAnchorYear = StoryPacing.latestAnchorYear(dynamicContext.getChapterSummaries());
        boolean pacingCaughtUp = blueprint != null && blueprint.getPacingBudgetStartYear() != null
                && latestAnchorYear != null && latestAnchorYear >= blueprint.getPacingBudgetStartYear();
        boolean hardJump = !pacingCaughtUp && blueprint != null
                && blueprint.getPacingBudgetStartYear() != null
                && blueprint.getPacingLagYears() != null
                && blueprint.getPacingLagYears() >= cn.novel.yonren.domain.novel.service.armory.node.BuildStageBlueprintNode.PACING_HARD_JUMP_YEARS;
        if (hardJump) {
            sb.append("\n\n【本段强制时间跳接】本段处于追进度跳接段，末章 continuity.mode 需为 TIME_SKIP（timeAdvance 选填），并显式包含目标年份「")
                    .append(blueprint.getPacingBudgetStartYear())
                    .append(" 年」（不得留空）；不得与已确立的时间线矛盾。");
        } else {
            sb.append("\n\ntimeAdvance 仅作兼容字段（以 continuity 为准）：同日可留空；跨时间再填展示时间，不得与已确立时间线矛盾。");
        }
        sb.append(EventEvidenceBinder.planningCue(dynamicContext.getChapterSummaries(), startNo, narrativeOverride));
        sb.append(handoff);
        sb.append(ContinuityRhythmPolicy.renderPlanningGuidance(dynamicContext.getChapterSummaries(), hardJump));
        sb.append("\n\n【章间承接与开尾规范（全题材通用）】")
                .append("\n- 每章必填 continuity 对象：")
                .append("\n  * mode：IMMEDIATE（无缝紧接上章最后一刻）/ SAME_DAY（同日顺延下一时段）/ TIME_SKIP（跨日跨月跨年跳接，deltaDays>=1）；")
                .append("\n  * startPhase/endPhase：DAWN|MORNING|NOON|AFTERNOON|EVENING|NIGHT|UNSPECIFIED（同日内不得倒流）；")
                .append("\n  * climateOrSeason：当前气候/季节状态锚（短期无迁徙或换境时保持连贯）；displayTime：世界内展示时间（历法不限）；")
                .append("\n  * carryoverAnchor：第1章留空，第2章起必填（至少4字），指明本章开头直接咬住上章结尾的哪个人/物/未完动作；")
                .append("\n  * openingMove：ACTION_IN_PROGRESS|DIALOGUE_FIRST|REACTION_CONSEQUENCE|SCENE_ATMOSPHERE|TIME_BRIDGE（IMMEDIATE 严禁 SCENE_ATMOSPHERE/TIME_BRIDGE，且禁止连续多章用 SCENE_ATMOSPHERE）；")
                .append("\n  * closingMove：CLIFFHANGER_ACTION|UNRESOLVED_DIALOGUE|CONCRETE_DECISION|REVEAL_OR_SHIFT|AMBIENT_AFTERGLOW（禁止连续多章用 AMBIENT_AFTERGLOW）。");
        sb.append("\n\n").append(PLAN_SCHEMA_MARKER).append(":")
                .append("\n{\"chapters\":[{\"chapterNo\":").append(startNo)
                .append(",\"schemaVersion\":2,\"title\":\"章节标题\",\"goal\":\"本章目标\",")
                .append("\"scenes\":[{\"id\":\"ch-").append(startNo).append("-scene-1\",\"characters\":[\"角色A\"],")
                .append("\"intention\":\"人物此刻要做什么\",\"resistance\":\"实际阻力或人物内心的不确定性\",")
                .append("\"entryStates\":[],\"outcome\":\"场景结束的具体状态\",\"function\":\"该场的叙事作用\",")
                .append("\"milestoneRefs\":[],\"location\":\"\",\"time\":\"\",\"subtext\":\"内心｜角色A｜先听对方怎么解释，不急着表态\",")
                .append("\"causality\":{\"constraints\":[],\"steps\":[{\"actor\":\"角色A\",\"action\":\"决定性行动\",\"responder\":\"角色B\",\"response\":\"当场回应\"}]}}],")
                .append("\"continuity\":{\"mode\":\"IMMEDIATE|SAME_DAY|TIME_SKIP\",\"deltaDays\":0,\"startPhase\":\"DAWN|MORNING|NOON|AFTERNOON|EVENING|NIGHT|UNSPECIFIED\",\"endPhase\":\"DAWN|MORNING|NOON|AFTERNOON|EVENING|NIGHT|UNSPECIFIED\",\"climateOrSeason\":\"当前气候或季节锚\",\"displayTime\":\"世界内展示时间\",\"carryoverAnchor\":\"直接承接上章结尾的人/物/未完动作\",\"openingMove\":\"ACTION_IN_PROGRESS|DIALOGUE_FIRST|REACTION_CONSEQUENCE|SCENE_ATMOSPHERE|TIME_BRIDGE\",\"closingMove\":\"CLIFFHANGER_ACTION|UNRESOLVED_DIALOGUE|CONCRETE_DECISION|REVEAL_OR_SHIFT|AMBIENT_AFTERGLOW\"},")
                .append("\"timeAdvance\":\"\",\"chapterPayoff\":\"场景结束的具体状态\",\"endingHook\":\"结尾悬念\",")
                .append("\"chapterType\":\"normal\",\"suspenseBeat\":\"档位表原文之一\"");
        if (!mainLineBlock.isEmpty()) {
            sb.append(",\"mainLineAdvance\":\"【章级主线推进】块中本章的原文\"");
        }
        sb.append("}]}");
        return sb.toString();
    }

    private static void appendOpeningContract(StringBuilder sb, int startNo, Integer endNo) {
        int openingEnd = endNo == null ? 3 : Math.min(endNo, 3);
        if (startNo < 1 || startNo > openingEnd) return;
        sb.append("【开篇黄金三章契约】仅适用本段的第 ").append(startNo);
        if (openingEnd > startNo) sb.append('–').append(openingEnd);
        sb.append(" 章。\n");
        if (startNo == 1) {
            sb.append("- 第 1 章：围绕本书核心设定与主角已具备的优势，建立关系到切身命运、生计或尊严的反差与第一轮破局。")
                    .append("不要把微末琐事当开篇主冲突，不临场发明优势。\n");
        }
        if (openingEnd >= 2) {
            sb.append("- 第 2–3 章：最迟第 3 章交付首章承诺的第一份实质回报（收益、破局、认知或关系变化），")
                    .append("再打开更高一层的局面；已经兑现的部分只写新后果，不反复确认同一件事。\n");
        }
        sb.append('\n');
    }

    private static void appendCoreForeshadowIds(StringBuilder sb, ForeshadowReplay.Projection foreshadows) {
        var active = foreshadows.lines().stream()
                .filter(line -> line.open() && !line.parked())
                .map(ForeshadowReplay.Line::planting)
                .filter(p -> ForeshadowIds.canonicalId(p.foreshadowId()) != null
                        && p.importance() != null && p.importance() >= 4 && !Boolean.FALSE.equals(p.resolvable()))
                .sorted(Comparator.comparingInt(ForeshadowReplay.Planting::chapterNo).reversed())
                .limit(8).toList();
        if (active.isEmpty()) return;
        sb.append("\n\n【核心伏笔编号】仅供指向同一条已埋伏笔，列出不代表本段可揭晓。\n");
        for (var planting : active) {
            sb.append("- ").append(ForeshadowIds.canonicalId(planting.foreshadowId())).append("：")
                    .append(brief(planting.content())).append("（第 ").append(planting.chapterNo()).append(" 章埋");
            if (planting.scheduledPayoffChapter() != null) {
                sb.append("，不可早于第 ").append(planting.scheduledPayoffChapter()).append(" 章兑现");
            }
            sb.append("）\n");
        }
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
        if (endNo != null) {
            sb.append("，止于第 ").append(endNo).append(" 章");
        }
        sb.append('。');
        if (blueprint != null && blueprint.getStartChapter() != null && blueprint.getEndChapter() != null
                && blueprint.getStartChapter() <= startNo && startNo <= blueprint.getEndChapter()) {
            sb.append(" 当前阶段蓝图覆盖第 ").append(blueprint.getStartChapter()).append('–')
                    .append(blueprint.getEndChapter()).append(" 章。");
            String goal = boundedContractText(StringUtils.normalizeSpace(blueprint.getStageGoal()), 100);
            if (!goal.isEmpty()) {
                sb.append("阶段目标：").append(goal).append('\n');
            }
        }
        var segment = story == null ? null : OutlineSegmentParser.parse(story.getChapterGoal()).segmentFor(startNo);
        if (segment != null && segment.startChapter() > 0 && segment.endChapter() >= segment.startChapter()) {
            sb.append("\n起章所在大纲段：第 ").append(segment.startChapter()).append('–')
                    .append(segment.endChapter()).append(" 章");
            String timeLabel = boundedContractText(StringUtils.normalizeSpace(segment.timeLabel()), 80);
            if (!timeLabel.isEmpty()) {
                sb.append("（大纲时间标记：").append(timeLabel).append('）');
            }
            TreeMap<Integer, ChapterSummaryEntity> executed = new TreeMap<>();
            if (summaries != null) {
                for (ChapterSummaryEntity summary : summaries) {
                    Integer no = summary == null ? null : summary.getChapterNo();
                    if (no != null && no >= segment.startChapter() && no < startNo) {
                        // 同章多版本只算一章，其日期来源不唯一，不用作时间证据。
                        executed.put(no, executed.containsKey(no) ? null : summary);
                    }
                }
            }
            int total = segment.endChapter() - segment.startChapter() + 1;
            sb.append("；已有实写摘要 ").append(executed.size()).append('/').append(total)
                    .append(" 章（").append(Math.round(executed.size() * 100.0 / total)).append("%）。");
            Long days = elapsedExecutedDays(executed, segment.startChapter(), startNo - 1);
            if (days != null) {
                sb.append(" 第 ").append(executed.firstKey()).append(" 章末至第 ")
                        .append(executed.lastKey()).append(" 章末实推 ").append(days).append(" 天。");
            }
        }
        sb.append("\n刻度只用来对照本段里程碑，不按章数线性分摊故事时间，不要求跳日或硬换场。")
                .append("同一日、同一地点可以连续写；若连续两章只围绕同一未决小事反复筹备或等候，优先承接实际落点，")
                .append("让场内发生可见的结果、判断改变或实质新冲突，不把能完成的一件小事继续拆章等待。\n");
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

    private static LocalDate executedDate(ChapterSummaryEntity summary) {
        if (summary == null || summary.isPartial() || StringUtils.isBlank(summary.getTimePoint())) {
            return null;
        }
        var date = EXECUTED_DATE.matcher(summary.getTimePoint().strip());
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
            var beats = blueprint.getMainLineByChapter();
            String direction = beats == null ? "" : beats.stream().filter(java.util.Objects::nonNull)
                    .filter(beat -> beat.getChapterNo() != null && beat.getChapterNo() >= start && beat.getChapterNo() <= end)
                    .map(StageBlueprintEntity.MainLineBeat::getAdvance)
                    .filter(StringUtils::isNotBlank)
                    .collect(java.util.stream.Collectors.joining("；"));
            String goal = StringUtils.defaultIfBlank(direction, blueprint.getStageGoal());
            if (StringUtils.isNotBlank(goal)) {
                if (!brief.isEmpty()) brief.append('\n');
                brief.append("本段蓝图拟议方向：").append(StringUtils.left(goal.strip(), 320));
            }
        }
        return context.toBuilder().chapterNo(start)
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
                previous.getItemStates().stream().filter(java.util.Objects::nonNull)
                        .filter(e -> StringUtils.isNotBlank(e.getName()) && StringUtils.isNotBlank(e.getStatus()))
                        .limit(4)
                        .forEach(e -> block.append("- 章末物品状态：").append(e.getName().strip())
                                .append("｜").append(e.getStatus().strip()).append('\n'));
            }
            if (previous.getCharacterStates() != null) {
                previous.getCharacterStates().stream().filter(java.util.Objects::nonNull)
                        .filter(e -> StringUtils.isNotBlank(e.getName()) && StringUtils.isNotBlank(e.getStatus()))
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
        List<String> lines = new ArrayList<>();
        for (StageBlueprintEntity.MainLineBeat beat : blueprint.getMainLineByChapter()) {
            if (beat == null || beat.getChapterNo() == null || StringUtils.isBlank(beat.getAdvance())) {
                continue;
            }
            if (beat.getChapterNo() < startNo || beat.getChapterNo() > endNo) {
                continue;
            }
            lines.add("  第" + beat.getChapterNo() + "章：" + beat.getAdvance());
        }
        if (lines.isEmpty()) {
            return;
        }
        sb.append("\n\n【章级主线推进】（第 ").append(startNo).append("-").append(endNo)
                .append(" 章——表内章号必须回填 mainLineAdvance，**逐字取自下表**）：");
        for (String line : lines) {
            sb.append("\n").append(line);
        }
        sb.append("\n规则：**逐字照抄**，不得改写、替换或追加解释；去掉章号/线名/档位等标签后各章不得雷同——")
                .append("违反会被机械驳回并要求重新规划。");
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

    /** 排期块注入条数上限（与限期回收同款：超出部分留在排期表，后续段各自注入，避免吃掉前缀预算） */
    private static final int SCHEDULE_INJECTION_LIMIT = 8;

    /**
     * 逾期挂起阈值（章）：逾期 ≥ 该值仍未收回的线**停止自动补收**，改入「逾期挂起·待人工裁定」。
     *
     * 标定依据（实测逾期分布正好两簇）：仍在推进的条目逾期 11-22 章，
     * 真正卡死的几条逾期 48-74 章——30 落在两簇之间。
     *
     * 为什么必须有个停手点：卡死的线跨多个排期块被反复结转、每段都带着
     * 「本段必须补收，不要再往后拖」，规划层于是每段都把它们安排一遍——这就是
     * "伏笔重复拖沓"的机制。而它们关不掉的原因多半是**已经写了、账本没认出来**，
     * 继续下令不会让它变得更真，只会让同一件事被重写。
     */
    static final int OVERDUE_SUSPEND_CHAPTERS = 30;

    /** 挂起块注入条数上限：每次只摆 3 条，避免挂起清单自己膨胀成新的噪声源 */
    private static final int SUSPEND_INJECTION_LIMIT = 3;

    /** 「长线在养」注入条数上限：只给条目名，仍然限量——它不该成为新的前缀负担 */
    private static final int PARKED_INJECTION_LIMIT = 5;

    /**
     * **伏笔排期块**：五块——必须埋 / 必须兑现 / **逾期补收** / **逾期挂起·待人工裁定** /
     * **长线在养·本段不主动安排**。
     *
     * 「本段不得兑现」这半句是把"不要埋了就收"的抽象要求
     * 落成了可执行的单条约束——否则段计划看到"本段要埋 X"的第一反应就是顺手把它收掉。
     *
     * 为什么必须有"逾期补收"块：只注入"payoff 落在本段内"的条目时，
     * 逾期未收的线会彻底消失——它既不在本段要收的窗口里，又没人提醒它欠着账，
     * 而阶段可长达 30-80 章。故逾期项**每段持续注入**，直到收掉或被清账裁决。
     *
     * 无排期表时整块不出现（老故事/未启用），与引入前行为完全一致。
     *
     * 注入前必须去重：同一条线在多个阶段块里各存一份，各桶上限又按条数截断，
     * 不去重就会把名额全花在少数几条上、并让规划层反复安排同样的事。见 {@link #dedupeByIntent}。
     */
    static void appendForeshadowScheduleBlock(StringBuilder sb,
                                              List<ForeshadowScheduleEntity> schedules,
                                              int startNo, int endNo) {
        appendForeshadowScheduleBlock(sb, schedules, startNo, endNo, Set.of());
    }

    /**
     * 注入排期块，并跳过已在其它块列出过的条目（{@code alreadyListedIntents} 存归一化文本）。
     *
     * 去重与"谁让位"的取舍见 {@link #dedupeByIntent} 与方法注释。
     */
    static void appendForeshadowScheduleBlock(StringBuilder sb,
                                              List<ForeshadowScheduleEntity> schedules,
                                              int startNo, int endNo,
                                              Set<String> alreadyListedIntents) {
        appendForeshadowScheduleBlock(sb, schedules, startNo, endNo, alreadyListedIntents, null, Set.of());
    }

    static void appendForeshadowScheduleBlock(StringBuilder sb, List<ForeshadowScheduleEntity> schedules,
                                              int startNo, int endNo, Set<String> legacyListedIntents,
                                              ForeshadowReplay.Projection projection, Set<ForeshadowReplay.Line> listed) {
        List<ForeshadowScheduleEntity.ScheduleItem> items = schedules == null || schedules.isEmpty()
                ? List.of()
                : schedules.stream()
                        .filter(java.util.Objects::nonNull)
                        .flatMap(sc -> ForeshadowScheduleEntity.itemsOf(sc).stream())
                        .filter(java.util.Objects::nonNull)
                        .toList();
        items = dedupeByIntent(items);
        if (items.isEmpty()) {
            return;
        }

        List<String> mustPlant = new ArrayList<>();
        List<String> mustPay = new ArrayList<>();
        List<String> overdue = new ArrayList<>();
        List<String> suspended = new ArrayList<>();
        List<String> parked = new ArrayList<>();
        // MISSED 过滤：已判"到期未埋"的线不再注入【必须埋设】——判死条目重复注入
        // 会让规划层反复安排同一条线（实测会连续多段 MISSED）
        // 已列过滤：同一条线在【卷末清账·限期回收】里已说过就不再重复下令
        Set<String> alreadyListed = legacyListedIntents == null ? Set.of() : legacyListedIntents;
        for (ForeshadowScheduleEntity.ScheduleItem item : items) {
            if (!item.active() || alreadyListed.contains(ForeshadowSpanPolicy.normalize(item.getIntent()))) continue;
            ForeshadowReplay.Line line = projection == null ? null : projection.find(item);
            if (projection != null && ForeshadowScheduleEntity.STATUS_PLANTED.equals(item.getStatus())
                    && (line == null || !line.open() || listed.contains(line))) continue;
            if (item.getPlantChapter() == null || item.getPayoffChapter() == null
                    || StringUtils.isBlank(item.getIntent())) {
                continue;
            }
            if (item.parked() || (line != null && line.parked())) {
                // 长线在养（阶段出口裁定，见 ForeshadowSettlementEntity.DECISION_PARKED）：
                // 不再要求回收，但必须**明说这是有意为之**——否则模型会"好心"自己把它安排上，
                // 而实测那正是伏笔被反复重写的通道
                parked.add("  - 《" + brief(item.getIntent()) + "》");
                continue;
            }
            if (ForeshadowScheduleEntity.STATUS_PLANNED.equals(item.getStatus())
                    && item.getPlantChapter() >= startNo && item.getPlantChapter() <= endNo) {
                mustPlant.add("  - 《" + brief(item.getIntent()) + "》（计划第" + item.getPlantChapter()
                        + "章埋 → 第" + item.getPayoffChapter() + "章收）：本段第 " + item.getPlantChapter()
                        + " 章必须埋下，" + (item.getPayoffChapter() > endNo
                        ? "**本段不得兑现**" : "按明确排期在第 " + item.getPayoffChapter() + " 章兑现"));
            } else if (ForeshadowScheduleEntity.STATUS_PLANTED.equals(item.getStatus())) {
                String id = ForeshadowIds.canonicalId(line == null ? item.getForeshadowId() : line.planting().foreshadowId());
                String reference = "  - 《" + brief(item.getIntent()) + "》" + (id == null ? "" : "[" + id + "]");
                if (item.getPayoffChapter() >= startNo && item.getPayoffChapter() <= endNo) {
                    mustPay.add(reference + "（第" + item.getActualPlantChapter()
                            + "章埋 → 计划第" + item.getPayoffChapter() + "章收）：本段第 "
                            + item.getPayoffChapter() + " 章必须安排回收");
                } else if (item.getPayoffChapter() < startNo) {
                    int overdueBy = startNo - item.getPayoffChapter();
                    if (overdueBy >= OVERDUE_SUSPEND_CHAPTERS) {
                        // 逾期过久：继续每段下令实测毫无效果（同一条线跨多个排期块被反复结转，
                        // 规划层只好反复安排同一件事），停止自动补收，改交人工裁定
                        suspended.add("  - 《" + brief(item.getIntent()) + "》（原计划第"
                                + item.getPayoffChapter() + "章收，**已逾期 " + overdueBy + " 章**）");
                    } else {
                        overdue.add(reference + "（原计划第" + item.getPayoffChapter()
                                + "章收，**已逾期**）：本段必须补收，不要再往后拖");
                    }
                }
            }
        }
        if (mustPlant.isEmpty() && mustPay.isEmpty() && overdue.isEmpty()
                && suspended.isEmpty() && parked.isEmpty()) {
            return;
        }

        sb.append("\n\n【伏笔兑现排期】以下安排来自阶段蓝图的长视野排期，必须落地：");
        if (!mustPlant.isEmpty()) {
            sb.append("\n■ 本段内**必须埋设**：");
            mustPlant.stream().limit(SCHEDULE_INJECTION_LIMIT).forEach(sb::append);
            sb.append("\n  按各条目的具体回收章执行：本段内到期可兑现，跨段条目本段只埋设。");
        }
        if (!mustPay.isEmpty()) {
            sb.append("\n■ 本段内**必须兑现**：");
            mustPay.stream().limit(SCHEDULE_INJECTION_LIMIT).forEach(sb::append);
        }
        if (!overdue.isEmpty()) {
            sb.append("\n■ **逾期补收**（计划回收章已过，属欠账而非闲笔）：");
            overdue.stream().limit(SCHEDULE_INJECTION_LIMIT).forEach(sb::append);
        }
        if (!suspended.isEmpty()) {
            // 停手块：逾期过久的线不再自动下令。继续下令的实测后果是规划层每段都把它安排一遍，
            // 而它之所以关不掉，多半是**已经写了、账本没认出来**
            // ——回收匹配只比对摘要短句与伏笔的抽象措辞。故出口有两个：本段显式声明已完成，
            // 或留待阶段出口裁决判 DONE（见 ForeshadowSettlementEntity.DECISION_DONE）
            sb.append("\n■ **逾期挂起·待人工裁定**（已逾期 ≥ ").append(OVERDUE_SUSPEND_CHAPTERS)
                    .append(" 章仍没收，**本段不再自动安排**——继续每段下令只会让同一件事被反复重写）：");
            suspended.stream().limit(SUSPEND_INJECTION_LIMIT).forEach(sb::append);
            sb.append("\n  处理方式（二选一）：")
                    .append("\n  ① 若本段剧情**确已自然完成**该线，在该段末章 goal 末尾注明"
                            + "「已完成：第N章已兑现」并说清兑现的是什么——阶段出口会据此关账；")
                    .append("\n  ② 否则保持不动，交人工复盘裁定兑现或弃置——"
                            + "**严禁为清账强行编排无关剧情**。");
            if (suspended.size() > SUSPEND_INJECTION_LIMIT) {
                sb.append("\n  （另有 ").append(suspended.size() - SUSPEND_INJECTION_LIMIT)
                        .append(" 条同样挂起，未在此展开）");
            }
        }
        if (!parked.isEmpty()) {
            // 在养块：唯一的作用是**明确说"这条线我们是有意不动的"**。不说的话，规划层会把它
            // 当成"被忘了的线"自发安排回收——实测老长线就是这样被反复重写的。
            sb.append("\n■ **长线在养·本段不主动安排**（以下几条是设计上就要长跑的线，"
                    + "已由阶段出口裁定不再催收——**不要**为清账给它们安排回收，除非剧情自然触及）：");
            parked.stream().limit(PARKED_INJECTION_LIMIT).forEach(sb::append);
            if (parked.size() > PARKED_INJECTION_LIMIT) {
                sb.append("\n  （另有 ").append(parked.size() - PARKED_INJECTION_LIMIT)
                        .append(" 条同样在养，未在此展开）");
            }
        }
        sb.append("\n排期是长视野决策，单段无权改写——确需调整请在计划里说明原因，不要静默忽略"
                + "（「逾期挂起」与「长线在养」那几条除外：前者已交人工裁定、后者是刻意不动的，"
                + "都不要自行安排）。");
    }

    /**
     * 按稳定 S/F（旧档按埋设章和原意图）去重，保留最后一条（位置保持首次出现处）。
     *
     * 为什么必须去重：排期表按阶段分块落盘，同一条线会在
     * "历史块 + 各阶段结转块"里各存一份，而各桶的注入上限是**按条数**截断的。
     * 实测一批 8 条逾期命令里 5 条逐字是同一条线——8 个名额被花光，规划层于是被反复
     * 命令去收同几样东西，这正是"伏笔重复拖沓"的直接来源。
     *
     * 保留最后一条与 {@code ForeshadowScheduleService} 的跨版本口径一致（那边同样是"保留最后一个"），
     * 两处若不一致，同一份数据在打标与注入上会给出相反结论。
     */
    static List<ForeshadowScheduleEntity.ScheduleItem> dedupeByIntent(
            List<ForeshadowScheduleEntity.ScheduleItem> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        LinkedHashMap<String, ForeshadowScheduleEntity.ScheduleItem> byIdentity = new LinkedHashMap<>();
        for (ForeshadowScheduleEntity.ScheduleItem item : items) {
            if (item == null || StringUtils.isBlank(item.getIntent())) continue;
            String sid = ForeshadowIds.normalizeScheduleId(item.getScheduleId());
            String fid = ForeshadowIds.canonicalId(item.getForeshadowId());
            Integer plant = item.getActualPlantChapter() == null ? item.getPlantChapter() : item.getActualPlantChapter();
            String key = sid != null ? "S:" + sid : fid != null ? "F:" + fid : "legacy:" + plant + "/" + item.getIntent();
            byIdentity.put(key, item);
        }
        return new ArrayList<>(byIdentity.values());
    }

    /**
     * 【卷末清账·限期回收】块实际会列出的伏笔（归一化文本），供排期块去重。
     *
     * 口径取"精确相等"而非模糊匹配：结算台账的 {@code content} 是伏笔登记原文，
     * 排期项的 {@code intent} 是蓝图意图——两者在实测中逐字相同，但**不保证**总是相同。
     * 不相等时退化为旧行为（两块各列一遍），不会漏注入；反过来用模糊匹配则可能把
     * 本段真正该收的线误吞掉，代价不对等。
     */
    static Set<String> settlementListedIntents(List<ForeshadowSettlementEntity> settlements, int startNo) {
        return ForeshadowSettlementEntity.recoverTargets(settlements, startNo).stream()
                .filter(java.util.Objects::nonNull)
                .map(ForeshadowSettlementEntity.SettlementDecision::getContent)
                .filter(StringUtils::isNotBlank)
                .map(ForeshadowSpanPolicy::normalize)
                .collect(Collectors.toSet());
    }

    /** 注入用短文本（intent 可能较长） */
    private static String brief(String text) {
        return text == null ? "" : (text.length() <= 24 ? text : text.substring(0, 24) + "…");
    }

    /**
     * 卷末清账·限期回收块：上一阶段出口清账裁决为 RECOVER 的未填伏笔，注入本段规划 prompt。
     * 整段规划与惰性分段规划共用此入口——结算文件是唯一裁决依据，蓝图自评不参与。
     * 注入按滞留最久（埋设章号最小）优先、封顶 SETTLEMENT_INJECTION_LIMIT 条：
     * 超出部分留在池里自然发酵，下次阶段出口重新裁决（RECOVER 不出账，循环自愈）
     */
    static void appendSettlementRecovery(StringBuilder sb, List<ForeshadowSettlementEntity> settlements, int startNo) {
        appendSettlementRecoveryTargets(sb, ForeshadowSettlementEntity.recoverTargets(settlements, startNo), startNo);
    }

    private static List<ForeshadowSettlementEntity.SettlementDecision> linkedRecoveries(
            List<ForeshadowSettlementEntity> settlements, int startNo, ForeshadowReplay.Projection projection) {
        if (settlements == null) return List.of();
        var last = settlements.stream()
                .filter(s -> s != null && Integer.valueOf(startNo - 1).equals(s.getStageEndChapter()))
                .reduce((previous, current) -> current).orElse(null);
        if (last == null) return List.of();
        var targets = new LinkedHashMap<ForeshadowReplay.Line, ForeshadowSettlementEntity.SettlementDecision>();
        for (var decision : ForeshadowSettlementEntity.recoverTargets(List.of(last), startNo)) {
            var line = projection.find(decision);
            if (line == null || !line.open() || line.parked()) continue;
            var planting = line.planting();
            targets.putIfAbsent(line, ForeshadowSettlementEntity.SettlementDecision.builder()
                    .foreshadowId(planting.foreshadowId()).chapterNo(planting.chapterNo()).content(planting.content())
                    .decision(decision.getDecision()).reason(decision.getReason()).build());
        }
        return targets.values().stream()
                .sorted(Comparator.comparingInt(ForeshadowSettlementEntity.SettlementDecision::getChapterNo)).toList();
    }

    private static void appendSettlementRecoveryTargets(StringBuilder sb,
            List<ForeshadowSettlementEntity.SettlementDecision> targets, int startNo) {
        if (targets.isEmpty()) {
            return;
        }
        List<ForeshadowSettlementEntity.SettlementDecision> sorted = new ArrayList<>(targets);
        sorted.sort(Comparator.comparingInt(ForeshadowSettlementEntity.SettlementDecision::getChapterNo));
        List<ForeshadowSettlementEntity.SettlementDecision> injected =
                sorted.subList(0, Math.min(SETTLEMENT_INJECTION_LIMIT, sorted.size()));

        sb.append("\n\n【卷末清账·限期回收】以下伏笔已经上一阶段（结束于第 ").append(startNo - 1)
                .append(" 章）出口清账裁决为可自然兑现，本段规划必须为其安排回收：");
        for (ForeshadowSettlementEntity.SettlementDecision decision : injected) {
            sb.append("\n- ").append(decision.getContent())
                    .append("（第").append(decision.getChapterNo()).append("章埋设");
            if (StringUtils.isNotBlank(decision.getReason())) {
                sb.append("；连接点：").append(decision.getReason());
            }
            sb.append("）");
            String id = ForeshadowIds.canonicalId(decision.getForeshadowId());
            if (id != null) {
                sb.append(" [").append(id).append("]");
            }
        }
        if (sorted.size() > injected.size()) {
            sb.append("\n- 另有 ").append(sorted.size() - injected.size())
                    .append(" 条经裁决可自然兑现的未填伏笔本段暂不安排，留待后续阶段出口继续裁决");
        }
        sb.append("\n优先在本段最前 1/3 章安排上述伏笔的实际兑现，并按场景 outcome 契约登记真实 F 编号；")
                .append("无编号旧项注明来源（如\"回收第N章埋设的XX\"）。")
                .append("严禁为清账强行编排无关剧情——个别确实无法自然融入的，在该段末章 goal 末尾注明")
                .append("（无法自然回收：一句理由），由后续阶段继续承接。");
    }

    /** 故事记忆检索的下界：近 N 章窗口内章节已在摘要节直给，检索仅唤醒更早章节（账本/设定点不受限） */
    private static Integer recallMinChapterNo(List<ChapterSummaryEntity> summaries) {
        if (summaries == null || summaries.isEmpty()) {
            return null;
        }
        int latest = summaries.get(summaries.size() - 1).getChapterNo();
        return latest - ChapterMemoryService.RECENT_SUMMARY_COUNT + 1;
    }
}
