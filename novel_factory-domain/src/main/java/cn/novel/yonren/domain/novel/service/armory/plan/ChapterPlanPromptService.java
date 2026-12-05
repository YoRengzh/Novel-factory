package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.domain.novel.service.armory.authoring.StoryAuthoringService;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.CharacterStateProjector;
import cn.novel.yonren.domain.novel.service.armory.memory.RollingOutlineService;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import cn.novel.yonren.domain.novel.service.armory.prompt.PromptBudgetGuard;
import cn.novel.yonren.domain.novel.service.armory.quality.ChapterLengthPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.ChapterTitlePolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.DialogueRatioPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowLedgerPressurePolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowSpanPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.PlaceTrajectoryPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.UsedPatternPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.RelationTrajectoryPolicy;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.types.enums.ChapterType;
import cn.novel.yonren.types.enums.GenreType;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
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
        boolean rolling = endNo != null && endNo == startNo;
        String tail = dynamicContext.getPrevChapterTail();
        // 二期/三期/五期：相关性检索唤醒久远记忆（窗口外章节摘要 + 账本/设定 + 世界集合 bible）。
        // 失败语义：瞬时失败在服务内已有界重试，重试耗尽/确定性失败降级为空召回并 WARN 留痕
        //（RECALL_DEGRADED），不终止作业
        List<StoryMemoryService.RecallHit> recallHits = storyMemoryService.retrieve(
                module, dynamicContext.getStoryDir(),
                storyMemoryService.buildPlanQuery(dynamicContext.getStoryContext(), blueprint),
                recallMinChapterNo(dynamicContext.getChapterSummaries()),
                worldId);
        // 上章质量债与正文层同源注入：规划层必须看到审校确认的问题，
        // 才能在"编排那一刻"绕开已被标记的劣质模式
        // 防御性拷贝：档案块要追加进列表，不依赖 buildMemoryBlocks 返回可变集合
        List<PromptBudgetGuard.Block> memoryBlocks = new ArrayList<>(chapterMemoryService.buildMemoryBlocks(
                dynamicContext.getChapterSummaries(),
                rolling ? "" : tail,
                dynamicContext.getPendingConflicts(),
                dynamicContext.getQualityDebts(),
                blueprint,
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
        // 输入段总量守门：故事设定 + 记忆前缀随连载增长，固定要求与 schema 段不裁——那是规划契约。
        // 记忆子块直入：超限时牺牲顺序由 priority 决定（尾部"上章结尾/质量债"类纠错内容不再最先被截）。
        // 故事设定取 5：沿用"前情记忆整体优先于设定段保留"的既有约定（记忆子块为 1~4，均高于它）。
        // 渲染顺序仍为"设定在前、记忆在后"（渲染按入参顺序，与淘汰次序解耦）
        var factReferences = FactReferenceSource.select(dynamicContext.getChapterSummaries(), startNo,
                storyRepository, dynamicContext.getStoryDir(), FACT_REFERENCE_LIMIT);
        List<PromptBudgetGuard.Block> planBlocks = new ArrayList<>();
        if (rolling && startNo > 1) {
            String continuation = continuationBlock(startNo, tail, factReferences,
                    dynamicContext.getChapterSummaries());
            if (!continuation.isEmpty()) {
                planBlocks.add(new PromptBudgetGuard.Block("上一章实际落点", 1, false, continuation));
            }
        }
        planBlocks.add(new PromptBudgetGuard.Block("故事设定", 5, true, dynamicContext.getStoryContext()));
        planBlocks.addAll(memoryBlocks);
        if (!factReferences.isEmpty()) {
            // 引用必须逐字段复制，预算不足时整块省略，避免截断 JSON 或原文证据。
            planBlocks.add(new PromptBudgetGuard.Block("可引用的正式事实", FACT_REFERENCE_PRIORITY, false,
                    FactReferenceSource.render(factReferences)));
        }
        String characterFacts = renderCharacterFacts(dynamicContext.getChapterSummaries(), startNo);
        if (!characterFacts.isEmpty()) {
            planBlocks.add(new PromptBudgetGuard.Block("可引用人物状态", FACT_REFERENCE_PRIORITY, false, characterFacts));
        }
        String planInput = promptBudgetGuard.assemblePlanInput(startNo, planBlocks);
        boolean characterFactsVisible = !characterFacts.isEmpty() && planInput.endsWith(characterFacts);
        if (!characterFacts.isEmpty() && !characterFactsVisible) {
            // 极小预算下，守门器可能强制截断唯一可用的块；不把半个表头或编号交给模型。
            String firstLine = StringUtils.substringBefore(planInput, "\n");
            if (firstLine.startsWith(CHARACTER_FACT_MARKER) || CHARACTER_FACT_MARKER.startsWith(firstLine)) {
                planBlocks.remove(planBlocks.size() - 1);
                planInput = promptBudgetGuard.assemblePlanInput(startNo, planBlocks);
            }
        }
        sb.append(planInput);
        sb.append(StoryAuthoringService.renderGuidance(planStoryContext, startNo,
                endNo == null ? startNo : endNo));
        if (cn.novel.yonren.domain.novel.model.valobj.character.CharacterDepthSettings.applies(planStoryContext)) {
            sb.append(new cn.novel.yonren.domain.novel.service.armory.character.CharacterContextAssembler()
                    .assemble(planStoryContext, null, startNo).text());
        }
        sb.append("\n\n请先规划完整章节计划，不要生成正文。")
                .append("\n要求：")
                .append("\n0. 【数量锚定·最高优先级，先于一切剧情】本章节数量是硬性契约：")
                .append("即使剧情在中间某章已被编排为'收束/收尾/本批末章'（如剧情设定里的'本批收束章'，但其编号远小于批次末章），")
                .append("也必须规划满全部章节——收束章之后的章节用于收束余韵、人物沉淀与下批引子，严禁中途截止输出。");
        if (endNo == null) {
            sb.append("\n1. 章节数量必须等于输入的章节数量。");
        } else {
            sb.append("\n1. 本段只规划第 ").append(startNo).append(" 章至第 ").append(endNo)
                    .append(" 章（共 ").append(endNo - startNo + 1)
                    .append(" 章），严禁超出此范围；且必须输出 ").append(endNo - startNo + 1)
                    .append(" 章一个不少，未排满即输出不完整，宁可把'收束章'提前也要把批次排满。");
            if (endNo == startNo) {
                sb.append("\n【逐章人物驱动推演】从上章结果出发，先确定谁眼下最急、想保护什么、凭已知信息会先做哪一步。")
                        .append("有人因自己的处境改变了行动顺序时，写清对方如何回应、哪项条件或关系因此变化。")
                        .append("把它写进现有 intention/resistance/outcome，落到可写的行动与结果。")
                        .append("严禁连续多章死守同一地点重复同类小动作（如连章重复相同排查动作），严禁把冲突写成机械背诵条文与审批流程；每章须推进实质性局面变化（换场、矛盾升级、利益真交割或新危机爆发），不要把一场能演完的冲突硬拆成多章挤牙膏。")
                        .append("若上一章实际正文已提前演完原蓝图里的部分步骤，本章须紧接上章结尾实际握在手里的物件与新局面往下推进新矛盾或新突破，严禁把上章刚做完的操作换个物品名再演一遍，也不得将上章结尾手持物件中途改名换种；")
                        .append("若本书格调明确强调爽文、节奏明快或奇遇爽点密集，须按格调兑现实质性能力跃升、以弱胜强或实在收益，不要连章停在憋屈忍让或琐碎杂务；")
                        .append("时间间隔、人物往返路程与“昨夜/今日”称呼必须与上一章末尾严格自洽；")
                        .append("物品名称使用自然称呼，不要把成色、品相或状态修饰词生拼成专有名词；")
                        .append("关键物件与伏笔须通过人物当下的实际需要、交易分歧或顺手阻碍自然带出，不要安排脱离当下事务的停步逐项验物证或打卡留伏笔动作，也不要在纸条、铭牌或台词中直印大纲术语；")
                        .append("单章通常 2~3 场，每场聚焦 1~2 个核心冲突或情绪变化，严禁在一场对话里塞进 4 条以上物证盘点、规则解释与战略表态；前章已演过的战斗过程或物证细节，后章至多一两句带过，绝不安排角色向他人完整复述；")
                        .append("不该直说破的担忧、试探或底牌可写入 actors[].withheld，仅供规划和审校；要表现潜台词时，在 voiceAndTics 或 tactic 只写当前视角看得到、且本场允许呈现的反应，如听到药签时转去问价。不要在那里复述隐情、禁泄词或未到时机的线索，也不要在 outcome/steps 中写“甲向乙逐项说明 A/B/C/D 并确认 E”；")
                        .append("场景动作与人物转述必须写清具体人名，避免“让他去看”这类模糊代词导致正文错配主语。");
            }
        }
        sb.append("\n2. chapterNo 从 ").append(startNo).append(" 开始连续递增")
                .append("\n3. 每章输出 schemaVersion=2 的 scenes 场景计划，并保留章级 goal 与 endingHook；")
                .append("endingHook 必须写读者在章末现场能经历的具体变化（一个动作、一句回应、一个未解异象或一个人物当场做出的具体决定），")
                .append("可为未决、闭合或余韵；严禁写成主题总结或意义点题（如“他意识到追查已迈出第一步”“从此踏上新征程”）。")
                .append("固定视角时，结尾按当前人物可感知的部分规划。其他人物私下发现的内容留到有权呈现它的场景，不安排主角临时回头或偷听来完成落点。")
                .append("场景已经通过行动或对白交付的结果，不得在 endingHook 里换句话再总结一遍。")
                .append("若落点是人物的新认识或情绪转变，写明他此刻认识到什么、由什么触发、线索确认到哪一步。")
                .append(renderWorldLanguageRule(dynamicContext))
                .append("\n5. 若前情记忆带有【伏笔账·待回收】:标【硬】的条目，本章计划必须逐条显式评估——")
                .append("若本章场景/人物/地点与该伏笔相关，必须把回收列入该章关键事件并注明来源（如\"回收第N章埋设的XX\"）:")
                .append("若确实无关，在该章 goal 末尾用括号注明（第N章XX与本章场景无关：一句理由）:")
                .append("标【软】的条目，仅当某章关键事件自然涉及某条伏笔相关的人物/物品/地点/势力时,")
                .append("才把该伏笔的回收列入该章关键事件，并注明来源;")
                .append("无关伏笔严禁强行安排——宁可不回收也不注水，每章合计至多安排 1 条回收。")
                .append("\n6. 若前情记忆带有【阶段蓝图】:阶段任务仅是本阶段的方向语境（里程碑）,")
                .append("某章剧情自然推进某任务时，可体现在该章 goal/keyEvents 中;")
                .append("无需每章都推进任务，严禁为凑任务强行编造事件或提前透支后段高潮")
                .append("\n7. chapterType 标记章节类型：normal=普通推进章，transition=过渡章（蓄势/整理/关系推进），")
                .append("climax=高潮章（重大冲突/转折）,finale=全书最终收束章;")
                .append("transition 是过渡、消化或关系沉淀，不设占比或连续章数；章节类型按实际内容标记。")
                .append(lastSegment && blueprint != null && Boolean.TRUE.equals(blueprint.getFinalVolumeDeclared())
                        && ("RESOLUTION".equalsIgnoreCase(blueprint.getStoryPhase())
                        || "EPILOGUE".equalsIgnoreCase(blueprint.getStoryPhase()))
                        ? "只有收官卷的最后一章才标 finale；remainingFinaleBeats 必须在正文中全部完成"
                        : "本段末章不得因批次结束而标 finale；全书至少一个 climax")
                .append("\n8. 人物行动从已知信息、目标、关系与资源出发，独处、合作、对峙与静场均可成立；")
                .append("对白和主导角色按实际场景决定，不设句数、句长、轮换或互动配额。")
                .append("成功的后果按世界规则和准备程度呈现，不为制造代价临时增加伤害、援救或误会。");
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
        if (blueprint != null && blueprint.getMainLineByChapter() != null
                && !blueprint.getMainLineByChapter().isEmpty()) {
            sb.append("\n").append(MAINLINE_REQUIREMENT_MARKER).append("——**蓝图原文追溯**：")
                    .append("**逐字取自**下方【章级主线推进】块中对应章号的原文。")
                    .append("不得改写、替换或追加解释；去掉章号/线名/档位等标签后，各章不得重复——")
                    .append("缺章或雷同会被机械驳回并要求重新规划。")
                    .append(ChapterPlanChecks.MAIN_LINE_SCENE_GUIDANCE);
        }
        sb.append("\n9. 不要输出 Markdown，不要输出解释文字");
        if (blueprint != null && blueprint.getEntryConstraints() != null && !blueprint.getEntryConstraints().isEmpty()) {
            // 阶段进入护栏：本阶段开始时应已成立的局面约束，规划必须先补齐过渡再推进后续剧情
            sb.append("\n\n【阶段进入护栏】本阶段开始时应已成立以下局面（事实性约束）:");
            for (String constraint : blueprint.getEntryConstraints()) {
                sb.append("\n- ").append(constraint);
            }
            sb.append("\n若当前前情尚未满足某条护栏,本段最前 1-2 章必须先安排过渡补齐,")
                    .append("严禁无视护栏直接跳进后续剧情。");
        }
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
        if (endNo != null) {
            appendMainLineBlock(sb, blueprint, startNo, endNo);
        }
        // 卷末清账·限期回收：上一阶段出口裁决为"可自然兑现"的未填伏笔，规划必须安排回收路径
        //（以结算台账为准——裁决阶段末章 == 本段起点-1 才生效，首发/段中起点无结算不注入）
        appendSettlementRecovery(sb, dynamicContext.getForeshadowSettlements(), startNo);
        // 伏笔排期块：把"本段必须埋什么、必须收什么、哪些逾期了"摆到规划那一刻。
        // 这是 P2 唯一真正把"兑现时机"交给长视野的地方——没有它，段计划仍只能本段内自产自销。
        if (endNo != null) {
            // 与上一块去重：同一批条目可能同时挂在结算台账与排期表上（实测同一条线被两块各说一遍，
            // 措辞还不同）——规划层会收到两条"必须收"的命令却只有一条线。结算块带连接点信息、
            // 对规划更有用，故保留结算块那条，排期块让位。
            appendForeshadowScheduleBlock(sb, dynamicContext.getForeshadowSchedules(), startNo, endNo,
                    settlementListedIntents(dynamicContext.getForeshadowSettlements(), startNo));
        }
        // 移除先报统计又自我否定的 density / dialogueCollapse 冗余观测块，减轻 25K~42K 规划噪声
        // 伏笔长度反馈：伏笔"埋了就收"是长篇读起来浅的直接原因；
        // 埋多长由计划决定，所以必须在规划层治，写手无权改
        appendForeshadowSpanFeedback(sb, dynamicContext.getChapterSummaries());
        // 伏笔账压力：把"账已经太满"摆到规划那一刻。规划层能看到的只有"欠着哪些线"与
        // "收得太快"，没有一条说"账本身太满"——批末体检里的 DEGRADED 到不了规划层
        //（那是给"要不要续批"用的），于是规划层在盲区里继续铺线（实测 146-150 章净增 +7）。
        String ledgerPressure = ForeshadowLedgerPressurePolicy.render(
                dynamicContext.getChapterSummaries(),
                ForeshadowLedgerPressurePolicy.voidedOf(dynamicContext.getForeshadowSettlements()),
                LEDGER_PRESSURE_LOOKBACK);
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
            sb.append("\n9. 这是续写批次;以上前情记忆即为已有剧情，新章必须无缝承接其人物状态与悬念,严禁另起炉灶或重讲已有剧情");
        }
        // 事件密度：场景是写手的供给清单。此前按 keyEvents 条数要求，是因为事件就是计划本体；
        // v2 改为场景后，条数配额会与「不设固定场数」直接冲突，因此只保留"每场必须写到场面级"。
        // 供给不足的后果仍然成立：场景写薄了，正文里只会被展开成一句过渡叙述。
        sb.append("\n\n【场景完整性】按场景的重要性展开起因、行动、回应和结果，让读者能够理解关键因果。")
                .append("对白、动作、心理和讲述按需要选用，不为场景数量、轮次或通用字数目标制造内容。");
        sb.append("\n\n【场景编排】scenes 是唯一生成源，不设固定场数、事件条数、对白场数或危机缓冲比例。")
                .append("一个完整的独处事件或一场长交流都可以承载本章。")
                .append("每场提供稳定且章内唯一的 id、characters、intention、resistance、entryStates、outcome、function、milestoneRefs、location、time。")
                .append("intention 写人物此刻要做什么，resistance 写实际阻力或明确无外部阻力，")
                .append("outcome 写场景结束的具体状态，function 写该场的叙事作用。")
                .append("承接、留白可以作为叙事作用；静场 function 使用过渡/消化/余韵/静场或 TRANSITION/DIGESTION/AFTERGLOW/QUIET 原词。")
                .append("这些静场可无外部阻力，其他推进场景 resistance 写实际阻力或人物内心的不确定性；")
                .append("outcome 可以是承接或安静闭合的状态，不要求每场新增冲突或转折。")
                .append("location/time 是选填背景，无事实引用时 entryStates=[]，无里程碑推进时 milestoneRefs=[]；")
                .append("不为填写字段编造事实、地点或日期。")
                .append("同一建筑内换楼层或换房间时须在 location 写明具体子空间（如“望湖楼一楼大堂”与“望湖楼顶层阁楼”），")
                .append("characters 仅列实际跟进当前子空间的在场人物，留在原处未随行者不得列入本场 characters。")
                .append("goal/endingHook 保留章级，不用它们替代 scenes。characters/keyEvents/dialogueScenes 由系统从 scenes 派生，")
                .append("禁止双份独立生成；下文提到关键事件、goal/keyEvents 或 dialogueScenes 的兼容规则均落实在 scenes 内，")
                .append("不再另写事件数组。dialogueScenes 可为空且只作 derived 兼容视图。")
                .append("多方冲突的出场顺序、信息差与时间差按情境决定，不强制非对称。")
                .append("人物按眼下需求和关系安排先后，回应取决于对方刚提出的请求、条件或行动。既成事实与能力限制高于预想情节。")
                .append("可选 causality 提供 actors（character/want/pressure/knowledgeRefs/resources/belief/voiceAndTics/tactic/withheld）、")
                .append("steps（actor/action/responder/response/because/requires）、terms、constraints 与 verificationObligations。")
                .append("voiceAndTics 与 tactic 均可省略。voiceAndTics 是本场说话腔调或态度基调的参考（≤25字），写成人物的口吻、用词习惯或态度转变，不写成需要每次出场都重复的固定动作，禁止给同一人物跨场/跨章反复贴同一个机械小动作标签（如场场敲桌沿、不抬眼），也禁止写成“说话短/短句/少话/惜字如金/动作短促”这类压缩句长或压低对白的指令；多人同场时应区分各角色的表达脾气、话术与立场摩擦，避免写成“压低声音、只说关键处”的同质汇报腔；")
                .append("tactic 仅在当场的说话或应对方式会影响交锋时填写，坦白、认错、直接请求和迂回试探都可以，按人物处境决定。")
                .append("withheld 选填，仅供规划和审校。voiceAndTics 与 tactic 只提供当前视角可见且本场允许呈现的表现，不能转述 withheld 的隐情或未到揭晓时机的事实。")
                .append(characterFactsVisible
                        ? "knowledgeRefs 与 steps.requires 只接受字符串数组：仅填本次输入【人物状态】中实际列出的 character-fact- 编号；核对编号归属，不把一人的认知交给另一人，没有适用编号就填 []；"
                        : "本次输入没有可引用的人物事实编号，knowledgeRefs 与 steps.requires 如需填写，一律填 []；")
                .append("禁止填裸人名、物品名或正式事实的对象/键；belief 可以错误而不改变世界事实。")
                .append("正式事实引用放在 entryStates 或 constraints；constraints 用真实 FactReference 描述物品/世界能力前提。")
                .append("entryStates 与 constraints 的**每个元素都必须是 FactReference 对象**，")
                .append("必须包含完整六字段 ledger/chapterNo/manuscriptHash/subject/status/evidence，元素形状见下方单列示例。")
                .append("实际引用必须从本次输入提供的真实来源逐字段原样复制；没有完整可核验来源时 entryStates=[]、constraints=[]，普通场景无需强依赖历史事实时也留空，不要花精力抄长哈希。")
                .append("**禁止写成裸字符串**（如仅写一句约束文本），")
                .append("禁止为凑字段编造章号、manuscriptHash、状态或正文引文；拟发生的场景结果不能充当历史来源。")
                .append("steps 只写决定性行动及回应，because 说明为什么改变决定；")
                .append("无必要因果说明时可省略，不填配额。")
                .append("仅有正式交易或赌约时才填 terms：offerer/receiver/consideration/payment（普通互动直接省略）；")
                .append("写清谁给谁、单位与数量，区分开价、成交、交付三个阶段。延续旧约时按双方最后确认的条件，未被接受的报价只留作谈判经过。无偿可明确写无偿，不擅自补出承诺。")
                .append("仅在确有考核/验伪/查证剧情时才声明 verificationObligations（日常或战斗场景留空），每项明确 verifier（查验者）、subject（对象）、")
                .append("item（待证实事项）、criterion（凭据依据）、resultUse（影响后续决定）；双方须在场。")
                .append("核验必须绑定原主体、项目与标准，查出对手的问题不能代替证明主角达标；")
                .append("对手心虚、退让、认可、围观喝彩或人物自述均不能自动兑现核验。")
                .append("allowedAlternative 选填，只复制作者指令或既定规则明确授权的替代和适用条件；")
                .append("没有授权就省略，不能临时新增‘验倒对手即可过关’等替代规则。")
                .append("核验失败、待验或暂缓也可作为合法落点，resultUse 不保证成功；非核验场景省略整个字段，不为填表新增任务。")
                .append("计划不能把不可读改成数据不完整来授予读取能力；能力转变必须先有合理操作与结果，尚未发生的改变不入历史状态。")
                .append("outcome 写本场实际交付的选择、后果、感受或有依据的新认识，不写“意味着什么”“相当于迈出第一步”等作者评语；")
                .append("伏笔映射和策划理由统一放到 function/milestoneRefs，不要混进 outcome。")
                .append("若同一人物已经确认某条线索，只有本场增加证据、改变风险或影响其他人物时，才把后续核对当成新的场景结果。")
                .append("独处、犹疑、等待、静场可成立，不要求每场转折或付出代价。")
                .append("同一线索在目标、场景结果、章末和 suspenseBeat 中的知情程度须一致；阶段要到达的结论可留到后章。")
                .append("有知情变化时，写明谁在本场通过什么第一次获知，读者此时能看到哪条证据。")
                .append("本章中途揭晓的答案只放到揭晓场的 outcome，较早场景只记录可观察线索和当时能作出的判断。")
                .append("筹划只表达人物的主观判断和待验证前提，不在事前保证对手反应或风险已消失；")
                .append("重复确认条款只有新增信息或关系作用时保留，资源、期限和责任交代清楚后不再重复结算。")
                .append("任务失败与后续成果之间须有可理解的补救或转变，不跳过寻找材料未果却直接完成救药这类必要接续。")
                .append("场景只写交锋内容与落点，不写引号台词原话；纸条/回执这类书面物件上的字除外。");
        Integer latestAnchorYear = StoryPacing.latestAnchorYear(dynamicContext.getChapterSummaries());
        boolean pacingCaughtUp = blueprint != null && blueprint.getPacingBudgetStartYear() != null
                && latestAnchorYear != null && latestAnchorYear >= blueprint.getPacingBudgetStartYear();
        boolean hardJump = !pacingCaughtUp && blueprint != null
                && blueprint.getPacingBudgetStartYear() != null
                && blueprint.getPacingLagYears() != null
                && blueprint.getPacingLagYears() >= cn.novel.yonren.domain.novel.service.armory.node.BuildStageBlueprintNode.PACING_HARD_JUMP_YEARS;
        if (hardJump) {
            sb.append("\n\n【本段强制时间跳接】本段处于追进度跳接段，末章 timeAdvance **必填**并显式包含目标年份「")
                    .append(blueprint.getPacingBudgetStartYear())
                    .append(" 年」（不得留空）；不得与已确立的时间线矛盾。");
        } else {
            sb.append("\n\ntimeAdvance 是**选填**的背景说明：本章若都在同一天，留空即可，不必为凑数编日期。")
                    .append("需要跨时间时再写（如“次日清晨”“三日后”），写到哪天就是哪天。")
                    .append("**时间是情节的背景，不是每章的任务**——一个下午能写完的章，就让它停在那天；")
                    .append("不要为了“推进时间”而插入过夜/赶路/季节更替等无信息过渡。")
                    .append("唯一的硬约束：不得与已确立的时间线矛盾（例如主角已上高中，就不能写“小学三年级”）。");
        }
        // 可选核验形状单列；不把总体普通场景示例改成每场必须核验的模板。
        sb.append("\n\n【VerificationObligation 元素形状】仅在确有核验任务时放入 causality.verificationObligations 数组；")
                .append("以下为字段占位说明，不是替代规则的授权。allowedAlternative 没有明确授权时省略。")
                .append("\n{\"verifier\":\"在场核验者\",\"subject\":\"在场被验主体\",\"item\":\"被验项目\",")
                .append("\"criterion\":\"原定判定标准\",\"resultUse\":\"结果如何影响本场决定\",")
                .append("\"allowedAlternative\":\"仅填写已授权的替代和适用条件\"}");
        // 字段形状单列，不向总体示例填入虚构历史。
        sb.append("\n\n【FactReference 元素形状】仅展示六字段形状，占位文字不是事实，不能作为引用；")
                .append("chapterNo 实际应复制来源中的整数章号，其余字段照抄来源值。")
                .append("\n{\"ledger\":\"来源中的 ledger\",\"chapterNo\":\"来源章号（实际为整数）\",")
                .append("\"manuscriptHash\":\"来源中的 manuscriptHash\",\"subject\":\"来源中的 subject\",")
                .append("\"status\":\"来源中的 status\",\"evidence\":\"来源中的正文原文\"}");
        sb.append("\n\n").append(PLAN_SCHEMA_MARKER).append(":")
                .append("\n{\"chapters\":[{\"chapterNo\":").append(startNo)
                .append(",\"schemaVersion\":2,\"title\":\"章节标题\",\"goal\":\"本章目标\",")
                .append("\"scenes\":[{\"id\":\"ch-").append(startNo).append("-scene-1\",\"characters\":[\"角色A\"],")
                .append("\"intention\":\"人物此刻要做什么\",\"resistance\":\"实际阻力或人物内心的不确定性\",")
                .append("\"entryStates\":[],\"outcome\":\"场景结束的具体状态\",\"function\":\"该场的叙事作用\",")
                .append("\"milestoneRefs\":[],\"location\":\"\",\"time\":\"\",")
                // causality 示例给一个最小可用的“人物已有认知 + 一次行动及回应”，不设交易、配额或每场必填：
                // 示例留空会让模型永远不填；示例写满交易模板又会变成新八股。
                .append("\"causality\":{\"actors\":[{\"character\":\"角色A\",\"want\":\"本章要做的事\",")
                .append("\"pressure\":\"推动或阻碍这件事的压力\",\"knowledgeRefs\":[],\"resources\":[],")
                .append("\"belief\":\"角色A主观相信但未必为真的内容\",")
                .append("\"voiceAndTics\":\"本场说话腔调与态度变化（选填，不填重复动作癖）\",\"tactic\":\"当场说话或应对方式（选填）\",")
                .append("\"withheld\":\"角色有意藏住的隐情（选填，仅供规划和审校）\"}],")
                .append("\"steps\":[{\"actor\":\"角色A\",\"action\":\"决定性行动\",")
                .append("\"because\":\"为什么这样决定\",\"requires\":[]}],")
                .append("\"constraints\":[]}}],")
                // 示例留空：timeAdvance 是选填，示例给值模型就会每章都填，又变回任务。
                .append("\"timeAdvance\":\"\",\"endingHook\":\"结尾悬念\",")
                .append("\"chapterType\":\"normal\",\"suspenseBeat\":\"档位表原文之一\"");
        if (blueprint != null && blueprint.getMainLineByChapter() != null
                && !blueprint.getMainLineByChapter().isEmpty()) {
            sb.append(",\"mainLineAdvance\":\"【章级主线推进】块中本章的原文\"");
        }
        sb.append("}]}");
        return sb.toString();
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
                brief.append("当前待推进：").append(StringUtils.left(goal.strip(), 320));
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
                                            List<cn.novel.yonren.domain.novel.model.valobj.plan.FactReference> facts,
                                            List<ChapterSummaryEntity> history) {
        var previous = previousSummary(history, start);
        if (previous == null && StringUtils.isBlank(tail)) return "";
        StringBuilder block = new StringBuilder("【上一章实际落点】以下以正式正文为准。先辨认上章已经兑现的行动、交割和决定，再从后果起笔。"
                + "已谈妥的常规工作可以带过。若再次展开验证、谈判或尝试，写清新增的条件或人的反应如何改变下一步。"
                + "章级目标和场景结果应写本章新增的变化。请求、猜测和承诺的内容仍按各自状态处理。\n");
        if (StringUtils.isNotBlank(tail)) {
            block.append("章末原文：\n").append(tail.strip()).append('\n');
        }
        facts.stream().filter(fact -> fact.chapterNo() == start - 1).limit(4)
                .forEach(fact -> block.append("- 已记录的章末状态：").append(fact.subject())
                        .append("｜").append(fact.status()).append('\n'));
        if (previous != null) {
            CharacterStateProjector.projection(history, start, null, 0, 0).confirmedFacts().values().stream()
                    .filter(fact -> fact.chapterNo() == start - 1 && fact.kind() == CharacterEffect.Kind.COMMITMENT)
                    .filter(fact -> fact.state() == CharacterEffect.State.ACCEPTED)
                    .limit(3).forEach(fact -> block.append("- 尚待履行的承诺：").append(fact.character())
                            .append("｜").append(fact.value()).append('\n'));
        }
        return block.toString();
    }

    /** 仅列已提交、非待核且落在本段起点之前的人物事实；保持与因果预检同一投影口径。 */
    private static String renderCharacterFacts(List<ChapterSummaryEntity> history, int beforeChapter) {
        if (history == null || history.isEmpty()) return "";
        var projection = CharacterStateProjector.projection(history, beforeChapter, null,
                CharacterStateProjector.DEFAULT_MAX_FACTS, CharacterStateProjector.DEFAULT_MAX_CHARS);
        String facts = CharacterFactReferences.from(projection, beforeChapter).stream()
                .map(reference -> projection.confirmedFacts().get(reference.subject()))
                .filter(fact -> fact.state() != CharacterEffect.State.FORGOTTEN
                        && fact.state() != CharacterEffect.State.WITHDRAWN)
                .map(fact -> "- " + fact.factId() + "｜" + fact.character() + "｜" + fact.kind() + "/" + fact.state()
                        + "｜" + fact.key() + "：" + fact.value())
                .collect(Collectors.joining("\n"));
        return facts.isEmpty() ? "" : CHARACTER_FACT_MARKER
                + "只代表该人物已确认的状态；BELIEF 是信念，不等于事实，意图或请求不等于承诺。\n" + facts;
    }

    /** 按题材生成世界语言约束；只有玄幻题材才出现仙侠词表，其他题材保持中性。 */
    private String renderWorldLanguageRule(DefaultArmoryFactory.DynamicContext dynamicContext) {
        StoryContextEntity context = dynamicContext.getStoryContextEntity();
        GenreType genre = GenreType.match(context == null ? null : context.getTheme(),
                context == null ? null : context.getStyle());
        StringBuilder rule = new StringBuilder("\n4. 关键事件、目标、结尾悬念必须使用与故事题材、时代、人物身份一致的世界内语言，")
                .append("不得把作者分析语、学术报告腔或时代之外的技术黑话直接当作剧情事实；")
                .append("人物用词与判断必须符合其年龄、教育、职业和当前认知边界。");
        rule.append("年龄、能力、表达媒介与行动边界以明确设定和已发生事实为依据，不用学段推算固定年龄覆盖事实。")
                .append("认知超前和特殊训练由本书设定决定，已明确允许时不得抹平。")
                .append("阶段目标和伏笔排期不能临时赋予尚未具备的能力；冲突时说明可行表达与调整原因。")
                .append("对白、心理、独处与互动按人物处境和作者视角选择，不规定展示次数或逐章轮换。")
                .append("时间安排不能与已确立时间线矛盾，确实跨时间时交代衔接，不要求为了推进时间增加事件。");
        if (genre == GenreType.FANTASY) {
            rule.append("玄幻/仙侠题材可使用灵气、阵纹、符箓、灵脉、宗门、长老、法宝等既有设定词，")
                    .append("保持世界观语汇纯粹，严禁混入现代计算机网络、工程调度或工业技术黑话充当世界内概念；")
                    .append("若主角设定允许，此类术语只可作为短促的心理类比出现在正文，不进入计划事件名词。");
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
        if (!ForeshadowSpanPolicy.shouldAdvise(summaries)) {
            return;
        }
        // 与 shouldAdvise 同口径（feedbackSpans）：否则会出现"触发了反馈却举不出例子"
        // 或"举例数与触发数对不上"的矛盾
        List<ForeshadowSpanPolicy.Span> all = ForeshadowSpanPolicy.feedbackSpans(summaries);
        int shortCount = ForeshadowSpanPolicy.shortest(summaries, Integer.MAX_VALUE).size();
        int total = all.size();
        double avg = all.stream().mapToInt(ForeshadowSpanPolicy.Span::chapters).average().orElse(0.0);
        String avgText = String.format("%.1f", avg);
        List<String> samples = ForeshadowSpanPolicy.shortest(summaries, 3).stream()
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
                .append(" 章——每章必须回填 mainLineAdvance，**逐字取自下表**）：");
        for (String line : lines) {
            sb.append("\n").append(line);
        }
        sb.append("\n规则：**逐字照抄**，不得改写、替换或追加解释；去掉章号/线名/档位等标签后各章不得雷同——")
                .append("违反会被机械驳回并要求重新规划。");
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
        Set<String> alreadyListed = alreadyListedIntents == null ? Set.of() : alreadyListedIntents;
        List<ForeshadowScheduleEntity.ScheduleItem> live = items.stream()
                .filter(item -> item != null && !ForeshadowScheduleEntity.STATUS_MISSED.equals(item.getStatus()))
                .filter(item -> !alreadyListed.contains(ForeshadowSpanPolicy.normalize(item.getIntent())))
                .toList();
        for (ForeshadowScheduleEntity.ScheduleItem item : live) {
            if (item.getPlantChapter() == null || item.getPayoffChapter() == null
                    || StringUtils.isBlank(item.getIntent())) {
                continue;
            }
            if (item.parked()) {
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
                if (item.getPayoffChapter() >= startNo && item.getPayoffChapter() <= endNo) {
                    mustPay.add("  - 《" + brief(item.getIntent()) + "》（第" + item.getActualPlantChapter()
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
                        overdue.add("  - 《" + brief(item.getIntent()) + "》（原计划第" + item.getPayoffChapter()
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
     * 按归一化 intent 去重，**保留最后一条**（同键时位置取首次出现处，结果确定）。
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
        LinkedHashMap<String, ForeshadowScheduleEntity.ScheduleItem> byIntent = new LinkedHashMap<>();
        for (ForeshadowScheduleEntity.ScheduleItem item : items) {
            String key = ForeshadowSpanPolicy.normalize(item.getIntent());
            if (key.isEmpty()) {
                // 无 intent 的条目本就在分桶时被跳过（无法渲染），此处一并丢弃以免互相覆盖
                continue;
            }
            byIntent.put(key, item);
        }
        return new ArrayList<>(byIntent.values());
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
        List<ForeshadowSettlementEntity.SettlementDecision> targets =
                ForeshadowSettlementEntity.recoverTargets(settlements, startNo);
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
        }
        if (sorted.size() > injected.size()) {
            sb.append("\n- 另有 ").append(sorted.size() - injected.size())
                    .append(" 条经裁决可自然兑现的未填伏笔本段暂不安排，留待后续阶段出口继续裁决");
        }
        sb.append("\n把上述伏笔的回收列入本段最前 1/3 章的关键事件，并注明来源（如\"回收第N章埋设的XX\"）；")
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
