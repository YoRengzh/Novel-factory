package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterIssueEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ConsistencyIndexEntity;
import cn.novel.yonren.domain.novel.model.entity.QualityDebtEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.LedgerEntry;
import cn.novel.yonren.domain.novel.service.armory.prompt.PromptBudgetGuard;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowIds;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowReplay;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 记忆组装服务：把章节摘要列表装配成本章生成的记忆前缀。
 * 分层思想：顶层设定（story-bible）由 BuildStoryContextNode 负责，此处只装配底层 ——
 * 近章摘要 + 角色/物品/势力三账本 + 伏笔账 + 上章偏差警示 + 上章质量债 + 上一章结尾。
 * 各账本均由摘要列表确定性重建，本服务无状态
 */

@Service
@Slf4j
public class ChapterMemoryService {

    /** 近程记忆保留的摘要章数 */
    public static final int RECENT_SUMMARY_COUNT = 5;
    public static final int WRITER_RECENT_SUMMARY_COUNT = 3;
    /**
     * 上一章结尾原文的近似字数：保留足够的连续原文，让模型承接前章的语感与节奏。
     * 尾段与其他记忆块共同受前缀总额预算约束。
     */
    public static final int DEFAULT_PREV_TAIL_LENGTH = 2000;
    /** 活跃窗口：最近 N 章内有状态更新的账本条目进入前缀，其余沉入沉淀名单 */
    public static final int ACTIVE_WINDOW = 10;
    /** 新埋区（上一章刚埋）带原文展示的条数上限 */
    public static final int MAX_FRESH_LINES = 3;
    /** 硬区（计划必须评估）带原文展示的条数上限 */
    public static final int MAX_HARD_LINES = 5;
    /** 软区（推荐顺手回收）带原文展示的条数上限 */
    public static final int MAX_SOFT_LINES = 5;
    /** 背景区内容行的条数上限：按分数取 top N，防前缀随账本线性膨胀 */
    public static final int MAX_FORESHADOW_BACKGROUND_LINES = 10;
    /** 沉寂名单展示的条目上限：按最近更新章号取前 N 个，其余封存（防百章后名单线性膨胀） */
    public static final int MAX_DORMANT_NAMES = 20;
    /** 伏笔上下文清单（摘要登记/审校比对）的条数上限：按埋设章号新→旧取前 N 条 */
    public static final int FORESHADOW_CONTEXT_LIMIT = 20;
    /** 质量债回灌的最近章数上限（1~2 章） */
    public static final int MAX_DEBT_CHAPTERS = 2;
    /** 质量债回灌的 issue 条数上限 */
    public static final int MAX_DEBT_ISSUES = 5;
    /** 蓝图生成的伏笔输入条数上限（硬区优先，其次软区，最后未填） */
    public static final int BLUEPRINT_FORESHADOW_LIMIT = 20;
    /** 阶段蓝图结转任务的渲染上限：只保留"进行中"的前 N 条（已完成/放弃不进写手前缀） */
    public static final int MAX_BLUEPRINT_CARRIED_TASKS = 6;
    /** 结转任务进展说明（note）的截断长度：note 常是规划层审计语言，写手只需知道缺口本身 */
    public static final int MAX_CARRIED_NOTE_CHARS = 60;

    /** 记忆子块间分隔符（与 PromptBudgetGuard 的块间分隔符同口径） */
    private static final String SECTION_SEPARATOR = "\n\n";

    /**
     * 时间欠账条目的来源前缀（与 {@code ChapterWorker#TIME_ARREARS_PREFIX} 同值）：
     * 偏差警示渲染层据此把时间欠账与账本冲突分开导语。字符串常量而非引用，
     * 避免跨服务形成编译期耦合——两处同值的约束由测试锁定。
     */
    static final String TIME_ARREARS_CONFLICT_PREFIX = "【时间欠账】";

    private final ForeshadowPriorityService priorityService;

    @Autowired(required = false)
    private StoryProperties storyProperties;

    public ChapterMemoryService(ForeshadowPriorityService priorityService) {
        this.priorityService = priorityService;
    }

    public void setStoryProperties(StoryProperties storyProperties) {
        this.storyProperties = storyProperties;
    }

    private boolean includeAutoForeshadow() {
        return storyProperties == null || storyProperties.isAutoExtractForeshadowEnabled();
    }

    /**
     * 待回收伏笔条目：content=伏笔描述，excerpt=埋设处原文引用（摘要种子，可为 null），
     * importance=埋设时评估的主线重要度 1-5（老数据为 null），
     * foreshadowId=机械层分配的稳定 ID（{@code F章号-序号}，老数据为 null）。
     *
     * ID 供 prompt 注入与回收回抄——模型在 {@code foreshadowingResolved} 里回抄 ID 远比
     * 复述措辞可靠，机械层据此做集合差集即可核销，不再依赖文本匹配（见 {@code SeedEntry#foreshadowId}）。
     */
    public record PendingForeshadow(int chapterNo, String content, String excerpt, Integer importance,
                                    String foreshadowId) {

        /** 兼容构造（无 ID）：老数据与测试用；下游按 ID 缺失回退文本匹配 */
        public PendingForeshadow(int chapterNo, String content, String excerpt, Integer importance) {
            this(chapterNo, content, excerpt, importance, null);
        }
    }

    /** 空禁泄清单（无未揭伏笔带谜底关键词/全豁免时共用） */
    public static final SecrecyGuard NO_SECRECY = new SecrecyGuard(List.of(), null);

    /**
     * 本章禁泄清单（伏笔保密边界）：keywords 供机械层逐字扫描（命中即 BLOCKING），
     * promptBlock 供正文/审校/修订 prompt 注入（LLM 判"变相泄露"）。三者同源同豁免口径
     */
    public record SecrecyGuard(List<String> keywords, String promptBlock) {

        public boolean isEmpty() {
            return keywords == null || keywords.isEmpty();
        }
    }

    private static final Pattern RECOVERY_DECLARATION = Pattern.compile("【本章回收\\h+([Ff]\\d+-\\d+)】");
    private static final Pattern LEGACY_RECOVERY_DECLARATION = Pattern.compile("回收第([1-9]\\d*)章埋设的(.+)");
    private static final Pattern FORESHADOW_ID_REFERENCE = Pattern.compile("(?<![A-Za-z0-9-])[Ff]\\d+-\\d+(?![A-Za-z0-9-])");
    private static final String REVEAL_ACTION = "(?:揭晓|揭示|揭开|揭秘|揭穿|揭底|揭露|透露|说破|回收|兑现|公布|公开|披露|确认|查明|查清|证实|坐实|得知)";
    private static final Pattern REVEAL_RESULT = Pattern.compile(
            "揭晓|揭示|揭开|揭秘|揭穿|揭底|揭露|说破|已回收|兑现|公布|公开|披露|确认|查明|查清|证实|坐实|得知|真相大白|原来|实为|其实是|坦白|承认|认出");
    private static final Pattern UNCONFIRMED_OUTCOME = Pattern.compile(
            "猜测|猜疑|推测|怀疑|误信|以为|可能|似乎|假设|如果|试图|打算|准备|计划|是否|能否|尚待|待查|下(?:一)?章|后续|以后|未来");
    private static final Pattern REVEAL_LIMIT = Pattern.compile(
            "(?:不能|不得|不可|不许|禁止|严禁|不要|暂不|尚未|仍未|还未|未能|未曾|没有|拒绝)[^，,。；！？]{0,8}" + REVEAL_ACTION
                    + "|(?:不|未)" + REVEAL_ACTION
                    + "|(?:只(?:能|许|允许|可|到|停留在)?|仅(?:能|可|限于)?|最多|至多|保持|停留在|止于)"
                    + "(?:是|在|到)?(?:察觉|怀疑|起疑|猜测|推测|待查|未知)"
                    + "|(?:下(?:一)?章|以后|后续|未来|第[一二三四五六七八九十百0-9]+章)[^，,。；！？]{0,8}"
                    + "(?:才|再|方可)[^，,。；！？]{0,6}" + REVEAL_ACTION);
    private static final String PLAN_CLAUSE_BOUNDARY = "[\\r\\n，,。；;！？!?]+";
    /** 提示与扫描共同使用此上限。 */
    private static final int SECRECY_KEYWORD_LIMIT = 12;
    /** 未标注的旧高位条目沿用原有相邻章豁免；明确核心秘密不因跨度短而豁免。 */
    private static final int LEGACY_SECRECY_MIN_SPAN = 2;

    private record LegacyRecovery(String chapter, String content) { }
    private record RecoveryPlan(Set<String> ids, Set<LegacyRecovery> legacy, List<String> limits) { }

    /**
     * 自动禁泄已退出主链路：模型猜测的 payoffHints 不再转化为写手或审校禁令。
     * 作者明确写下的保密/揭晓限制继续经 StoryAuthoringService / 故事设定原文传递。
     */
    public SecrecyGuard buildSecrecyGuard(List<ChapterSummaryEntity> summaries, ChapterPlanItemEntity item) {
        return NO_SECRECY;
    }

    private static final Pattern EXCERPT_SENTENCE_SPLIT = Pattern.compile("[。！？；!?;\\r\\n]+");
    private static final Pattern EXCERPT_UNCONFIRMED = Pattern.compile(
            "没有证据|无证据|尚未证实|未证实|真假难辨|不明|未知|不知|存疑");

    private static boolean isAlreadyDisclosedInExcerpt(String excerpt, String hint) {
        if (StringUtils.isBlank(excerpt) || StringUtils.isBlank(hint)) {
            return false;
        }
        String compactHint = hint.replaceAll("\\s+", "");
        if (compactHint.isEmpty()) {
            return false;
        }
        String normalized = excerpt.strip();
        if (!normalized.contains(hint) && !normalized.replaceAll("\\s+", "").contains(compactHint)) {
            return false;
        }
        // 只在肯定陈述的句子里剔除；带猜测/疑问/限制的片段仍属未证实秘密，不得提前放行。
        for (String sentence : EXCERPT_SENTENCE_SPLIT.split(normalized)) {
            String compactSentence = sentence.replaceAll("\\s+", "");
            if (!sentence.contains(hint) && !compactSentence.contains(compactHint)) {
                continue;
            }
            if (!sentence.contains("？") && !sentence.contains("?")
                    && !UNCONFIRMED_OUTCOME.matcher(sentence).find()
                    && !EXCERPT_UNCONFIRMED.matcher(sentence).find()
                    && revealLimits(sentence).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static ChapterSummaryEntity.SeedEntry findSecrecySeed(ForeshadowReplay.Planting planting,
            List<ChapterSummaryEntity.SeedEntry> sameChapter) {
        String id = planting.foreshadowId();
        var matches = sameChapter.stream().filter(Objects::nonNull).filter(seed -> id != null
                ? id.equals(ForeshadowIds.canonicalId(seed.getForeshadowId()))
                : planting.content().equals(StringUtils.strip(seed.getContent()))).limit(2).toList();
        if (matches.size() != 1) return null;
        var seed = matches.get(0);
        return id != null || StringUtils.isBlank(seed.getForeshadowId()) ? seed : null;
    }

    private static boolean isAuthorizedRecovery(ForeshadowReplay.Planting planting, RecoveryPlan plan, int currentNo) {
        if (currentNo <= planting.chapterNo()
                || (planting.scheduledPayoffChapter() != null && currentNo < planting.scheduledPayoffChapter())) return false;
        String id = planting.foreshadowId();
        boolean declared = id != null ? id.startsWith("F" + planting.chapterNo() + "-") && plan.ids().contains(id)
                : plan.legacy().contains(new LegacyRecovery(Integer.toString(planting.chapterNo()), planting.content()));
        return declared && plan.limits().stream().noneMatch(clause -> limitsReveal(clause, id));
    }

    private static RecoveryPlan recoveryPlan(ChapterPlanItemEntity item) {
        Set<String> ids = new LinkedHashSet<>();
        Set<LegacyRecovery> legacy = new LinkedHashSet<>();
        List<String> limits = new ArrayList<>();
        if (item == null) return new RecoveryPlan(ids, legacy, limits);
        limits.addAll(revealLimits(item.getGoal()));
        limits.addAll(revealLimits(item.getSuspenseBeat()));
        limits.addAll(revealLimits(item.getEndingHook()));
        if (Integer.valueOf(2).equals(item.getSchemaVersion())) {
            if (item.getScenes() == null) return new RecoveryPlan(ids, legacy, limits);
            for (var scene : item.getScenes()) {
                if (scene == null || StringUtils.isBlank(scene.outcome())) continue;
                var outcomeLimits = revealLimits(scene.outcome());
                outcomeLimits.stream().filter(clause -> clause.contains("本章") || clause.contains("此章")).forEach(limits::add);
                String previousResult = "";
                for (String result : scene.outcome().lines().map(String::strip).filter(StringUtils::isNotBlank).toList()) {
                    var marker = RECOVERY_DECLARATION.matcher(result);
                    if (marker.matches()) {
                        String id = ForeshadowIds.canonicalId(marker.group(1));
                        if (hasDefiniteReveal(previousResult) && outcomeLimits.stream().noneMatch(clause -> limitsReveal(clause, id))) {
                            ids.add(id);
                        }
                    } else {
                        previousResult = result;
                        addLegacyRecovery(legacy, result);
                    }
                }
            }
        } else if (item.getKeyEvents() != null) {
            // 旧计划只认完整的、同埋设章的明示回收；推测/引述/模糊交叠都不是授权。
            for (String event : item.getKeyEvents()) {
                addLegacyRecovery(legacy, event);
                limits.addAll(revealLimits(event));
            }
        }
        return new RecoveryPlan(ids, legacy, limits);
    }

    private static void addLegacyRecovery(Set<LegacyRecovery> legacy, String text) {
        if (StringUtils.isBlank(text)) return;
        var match = LEGACY_RECOVERY_DECLARATION.matcher(text.strip().replaceFirst("。$", ""));
        if (match.matches()) legacy.add(new LegacyRecovery(match.group(1), match.group(2)));
    }

    private static boolean hasDefiniteReveal(String result) {
        if (result.endsWith("？") || result.endsWith("?")) return false;
        for (String clause : result.split(PLAN_CLAUSE_BOUNDARY)) {
            var action = REVEAL_RESULT.matcher(clause);
            if (action.find() && revealLimits(clause).isEmpty()
                    && !UNCONFIRMED_OUTCOME.matcher(clause.substring(0, action.start())).find()
                    && !clause.substring(action.end()).stripLeading().matches("^(?:了|出)?(?:究竟|到底)?(?:是否|能否|会不会|有没有).*")) return true;
        }
        return false;
    }

    private static List<String> revealLimits(String text) {
        if (StringUtils.isBlank(text)) return List.of();
        return java.util.Arrays.stream(text.split(PLAN_CLAUSE_BOUNDARY))
                .filter(clause -> REVEAL_LIMIT.matcher(clause.replace("不得不", "必须")).find()).toList();
    }

    private static boolean limitsReveal(String clause, String id) {
        var references = FORESHADOW_ID_REFERENCE.matcher(clause);
        if (!references.find()) return true; // 无具体标识的揭示上限按本章整体保守处理。
        do {
            if (Objects.equals(id, ForeshadowIds.canonicalId(references.group()))) return true;
        } while (references.find());
        return false;
    }

    /** 关键事件与伏笔描述的最长公共子串只用于候选排序。 */
    private static int keyEventAffinity(List<String> normalizedKeyEvents, String foreshadowContent) {
        if (normalizedKeyEvents.isEmpty() || StringUtils.isBlank(foreshadowContent)) {
            return 0;
        }
        String foreshadow = foreshadowContent.replaceAll("[\\s“”\"「」『』]", "");
        int best = 0;
        for (String event : normalizedKeyEvents) {
            best = Math.max(best, cn.novel.yonren.domain.novel.service.armory.quality.PlanAdherencePolicy
                    .longestCommonSubstring(event, foreshadow));
        }
        return best;
    }

    /**
     * 组装本章生成的记忆前缀；无任何摘要时返回空串（第 1 章或摘要全部失败，退化为纯 bible+计划）
     *
     * @param summaries        此前各章摘要（含续写时预载的历史摘要，调用方按章序累积）
     * @param prevChapterTail  上一章正文结尾原文，可为 null（第 1 章）
     * @param pendingConflicts 上一章摘要发现的一致性偏差，可为 null（无则不渲染警示节）
     */
    public String buildMemoryPrefix(List<ChapterSummaryEntity> summaries, String prevChapterTail, List<String> pendingConflicts) {
        return buildMemoryPrefix(summaries, prevChapterTail, pendingConflicts, null);
    }

    /**
     * 带质量债的重载：qualityDebts 非空时渲染【上章质量债】节（位置与口吻同上章偏差警示）
     *
     * @param qualityDebts 质量债清单（含续写预载与批内滚动追加），可为 null
     */
    public String buildMemoryPrefix(List<ChapterSummaryEntity> summaries, String prevChapterTail,
                                    List<String> pendingConflicts, List<QualityDebtEntity> qualityDebts) {
        return buildMemoryPrefix(summaries, prevChapterTail, pendingConflicts, qualityDebts, null);
    }

    /**
     * 带阶段蓝图的重载：stageBlueprint 非空时在境界锁定与摘要之间渲染【阶段蓝图】节
     * （方向先于细节——规划层先看阶段方向再看局部连续性）
     *
     * @param stageBlueprint 当前生效的阶段蓝图（滚动大纲），可为 null（无蓝图模式）
     */
    public String buildMemoryPrefix(List<ChapterSummaryEntity> summaries, String prevChapterTail,
                                    List<String> pendingConflicts, List<QualityDebtEntity> qualityDebts,
                                    StageBlueprintEntity stageBlueprint) {
        return buildMemoryPrefix(summaries, prevChapterTail, pendingConflicts, qualityDebts, stageBlueprint, null);
    }

    /**
     * 带相关性唤醒的重载：recallHits 为故事记忆层（二期/三期）检索命中，
     * 非空时在摘要之后渲染【久远记忆·相关性唤醒】节（已过 minScore 门控与字符预算）。
     * 无卷调用：退化为不含卷方向锚的旧行为
     *
     * @param recallHits 久远记忆检索命中（分数降序），可为 null/空（无唤醒）
     */
    public String buildMemoryPrefix(List<ChapterSummaryEntity> summaries, String prevChapterTail,
                                    List<String> pendingConflicts, List<QualityDebtEntity> qualityDebts,
                                    StageBlueprintEntity stageBlueprint, List<StoryMemoryService.RecallHit> recallHits) {
        return buildMemoryPrefix(summaries, prevChapterTail, pendingConflicts, qualityDebts,
                stageBlueprint, null, recallHits);
    }

    /**
     * 整串视图（章节计划输入段等仍按单块消费）：等价于 {@link #buildMemoryBlocks} 以块间分隔符连接。
     * 正文路径应改用 buildMemoryBlocks 分块消费——单块交给总额守门只能整体截尾
     */
    public String buildMemoryPrefix(List<ChapterSummaryEntity> summaries, String prevChapterTail,
                                    List<String> pendingConflicts, List<QualityDebtEntity> qualityDebts,
                                    StageBlueprintEntity stageBlueprint, VolumeBlueprintEntity volume,
                                    List<StoryMemoryService.RecallHit> recallHits) {
        // 无单章计划（该重载供规划/复核路径使用）：timeAdvance 为 null——时序锚按锁定值渲染
        return joinMemoryBlocks(buildMemoryBlocks(summaries, prevChapterTail, pendingConflicts,
                qualityDebts, stageBlueprint, volume, recallHits, null));
    }

    /**
     * 记忆前缀的分块视图：各节独立成块交由 PromptBudgetGuard 装配，不再整块交给总额守门——
     * 单块只能"整体截尾"，而尾部恰是最近/纠错类内容（上章结尾 → 质量债 → 偏差警示 先被牺牲），
     * 中部三账本/唤醒却与末态红线部分重复地更早保住，牺牲顺序与价值顺序相反。
     * 拆分后牺牲顺序由 priority 决定（刻度见 PromptBudgetGuard 类注释），渲染顺序仍为旧版拼接顺序
     * （唯一例外：三账本/伏笔账在正文前缀中被 {@code ChapterWorker} 抽出挪至末尾，见其装配处注释）
     *
     * @param volume 当前章所属卷（调用方用 RollingOutlineService.volumeAt 按章号选取），可为 null
     */
    public List<PromptBudgetGuard.Block> buildMemoryBlocks(List<ChapterSummaryEntity> summaries,
                                                           String prevChapterTail,
                                                           List<String> pendingConflicts,
                                                           List<QualityDebtEntity> qualityDebts,
                                                           StageBlueprintEntity stageBlueprint,
                                                           VolumeBlueprintEntity volume,
                                                           List<StoryMemoryService.RecallHit> recallHits,
                                                           String timeAdvance) {
        return buildMemoryBlocks(summaries, prevChapterTail, pendingConflicts, qualityDebts, stageBlueprint,
                volume, recallHits, timeAdvance, null);
    }

    public List<PromptBudgetGuard.Block> buildMemoryBlocks(List<ChapterSummaryEntity> summaries,
                                                           String prevChapterTail,
                                                           List<String> pendingConflicts,
                                                           List<QualityDebtEntity> qualityDebts,
                                                           StageBlueprintEntity stageBlueprint,
                                                           VolumeBlueprintEntity volume,
                                                           List<StoryMemoryService.RecallHit> recallHits,
                                                           String timeAdvance, LedgerSnapshot ledgerSnapshot) {
        return buildMemoryBlocks(summaries, prevChapterTail, pendingConflicts, qualityDebts, stageBlueprint,
                volume, recallHits, timeAdvance, ledgerSnapshot, includeAutoForeshadow());
    }

    public List<PromptBudgetGuard.Block> buildMemoryBlocks(List<ChapterSummaryEntity> summaries,
                                                           String prevChapterTail,
                                                           List<String> pendingConflicts,
                                                           List<QualityDebtEntity> qualityDebts,
                                                           StageBlueprintEntity stageBlueprint,
                                                           VolumeBlueprintEntity volume,
                                                           List<StoryMemoryService.RecallHit> recallHits,
                                                           String timeAdvance, LedgerSnapshot ledgerSnapshot,
                                                           boolean includeAutoForeshadow) {
        LedgerSnapshot ledger = resolveLedger(summaries, ledgerSnapshot);
        List<ChapterSummaryEntity> ordered = ledger.history();
        if (ordered.isEmpty()) {
            // 摘要为空 = 新书首段：**不能整块清空**——方向类块不依赖摘要，仍须注入。
            // 首段没有历史摘要时仍须保留蓝图/卷方向，避免规划失去长期约束。
            // 年龄约束由调用方经 prependSettingsAnchorIfNoSummaries 追加（摘要锚此时无从产生）。
            List<PromptBudgetGuard.Block> blocks = new ArrayList<>();
            StringBuilder direction = new StringBuilder();
            renderVolumeDirection(direction, volume, stageBlueprint);
            if (direction.length() > 0) {
                blocks.add(section("卷方向锚", MEMORY_PRIORITY_DIRECTION, true, direction));
            }
            StringBuilder blueprintBody = new StringBuilder();
            renderStageBlueprint(blueprintBody, stageBlueprint);
            if (blueprintBody.length() > 0) {
                blocks.add(section("阶段蓝图", MEMORY_PRIORITY_DIRECTION, true, blueprintBody));
            }
            return blocks;
        }
        int latestNo = ordered.get(ordered.size() - 1).getChapterNo();

        List<PromptBudgetGuard.Block> blocks = new ArrayList<>();

        // 境界锁定+头部：账本驱动的数值连续性硬约束，置于最顶部；极小且截半即误导，故不可截断
        StringBuilder head = new StringBuilder("==== 以下为前情记忆，正文必须与其保持一致，不得出现与之矛盾的事实 ====\n");
        String realm = ledger.realmDisabled() ? null : latestCultivationRealm(ordered);
        if (realm != null) {
            head.append("【主角境界锁定】主角当前真实境界：").append(realm)
                    .append("。这是最近已确认的境界记录，后章未提及不表示其失效。")
                    .append("变化须有本章计划依据和实际过程；仅有未来目标不代表已经突破，代价按本书机制处理。\n\n");
        }
        blocks.add(section("境界锁定", MEMORY_PRIORITY_REALM_LOCK, false, head));

        // 时序锚：提供主角当前年龄与故事时间，避免未来目标被误当作当前事实。
        // 无年龄事实时整块不加入，不编造也不留空标签占位。
        String timeAnchor = ConsistencyIndexService.renderTimeAnchor(ordered);
        if (StringUtils.isNotBlank(timeAnchor)) {
            // 阶段学段是目标，不覆盖已有年龄事实；时间推进同样不是逐章配额。
            String locked = timeAnchor + "\n【时间锚·只防倒退】年龄/故事时间以上述已确认事实为准，"
                    + "阶段目标或长期规划中的预估时期不代表当前进度，不能据此改写时间事实。"
                    + "**禁止写回已确立时点之前**；向前推进随剧情自然发生，本章不跨时间也完全合法。\n"
                    + (StringUtils.isNotBlank(timeAdvance)
                            ? "【本章时间说明】本章时间跨到：" + timeAdvance
                                    + "。这是**背景说明**，不是配额——正文不需要专门写时间过渡，"
                                    + "情节走到哪里，时间就跟到哪里。"
                            : "【本章时间说明】本章未声明跨时间，故事时间可停留在上述时点；"
                                    + "若剧情自然跨到更晚，照常写即可，**不必**为“推进时间”而插入过夜/赶路等过渡。");
            blocks.add(section("时序锚", MEMORY_PRIORITY_REALM_LOCK, false, new StringBuilder(locked)));
        }

        // 卷方向锚：全书长期锚（卷主旨/承转合/卷级伏笔/卷内弧清单），渲染于阶段蓝图之前
        StringBuilder direction = new StringBuilder();
        renderVolumeDirection(direction, volume, stageBlueprint);
        blocks.add(section("卷方向锚", MEMORY_PRIORITY_DIRECTION, true, direction));

        // 阶段蓝图：滚动大纲的方向锚定（方向先于细节），渲染于摘要之前
        StringBuilder blueprintBody = new StringBuilder();
        renderStageBlueprint(blueprintBody, stageBlueprint);
        blocks.add(section("阶段蓝图", MEMORY_PRIORITY_DIRECTION, true, blueprintBody));

        // 近 N 章剧情摘要。**倒序渲染（最新在前）**：本块可截断，而 PromptBudgetGuard 的截断从
        // **尾部**切（truncate 取 substring(0, cut)）——旧→新渲染会让"最新一章的摘要"最先被切掉，
        // 而它恰是衔接本章最要紧的一条。与伏笔账"尾部放最低分条目抗截"是同一条纪律：
        // 块内条目按重要性降序排，截断只伤最不要紧的那端。
        StringBuilder recent = new StringBuilder("【前章剧情摘要】\n");
        // 最新时点紧随表头：它是本章时间连续性的硬锚（只一行），排尾会在截断时先丢
        if (ordered.get(ordered.size() - 1).establishedTimePoint() != null) {
            recent.append("最新时点：").append(ordered.get(ordered.size() - 1).establishedTimePoint()).append("\n");
        }
        List<ChapterSummaryEntity> recentWindow = ordered.subList(
                Math.max(0, ordered.size() - RECENT_SUMMARY_COUNT), ordered.size());
        for (int i = recentWindow.size() - 1; i >= 0; i--) {
            ChapterSummaryEntity s = recentWindow.get(i);
            recent.append("- 第").append(s.getChapterNo()).append("章《")
                    .append(nullToBlank(s.getTitle())).append("》：")
                    .append(nullToBlank(s.getSummary())).append("\n")
                    .append(ChapterMemoryText.attributedClues(s));
        }
        // 配角轨迹垫底：块内重要性最低，承担截断
        appendCharacterBeats(recent, ordered);
        blocks.add(section("近章摘要", MEMORY_PRIORITY_RECENT, true, recent));

        // 久远记忆·相关性唤醒：向量检索注入（窗口外章节 + 账本/设定），分数降序，尾部的命中最低分
        StringBuilder recall = new StringBuilder();
        renderRecallHits(recall, recallHits, ordered, includeAutoForeshadow);
        blocks.add(section("久远唤醒", MEMORY_PRIORITY_RECALL, true, recall));

        // 优先使用最新摘要内嵌的覆盖式状态快照（零过期待办、含客观跨度与硬事实）；老书无快照时回退三账本。
        // 覆盖式快照是下一章事实连续性的主锚，置于与近章摘要同级（priority=2），避免被长背景挤出预算。
        String snapshotText = renderCurrentStateSnapshot(ordered, null, true);
        if (StringUtils.isNotBlank(snapshotText)) {
            blocks.add(section(LEDGER_BLOCK_LABEL, MEMORY_PRIORITY_RECENT, true, new StringBuilder(snapshotText)));
        } else {
            // 三账本：角色 / 物品 / 势力（老数据兼容）
            StringBuilder ledgerText = new StringBuilder();
            appendLedger(ledgerText, "角色账本·当前状态", ledger.characters(), latestNo);
            appendLedger(ledgerText, "物品账本·当前状态", ledger.items(), latestNo);
            appendLedger(ledgerText, "势力账本·当前状态", ledger.factions(), latestNo);
            blocks.add(section(LEDGER_BLOCK_LABEL, MEMORY_PRIORITY_LEDGER, true, ledgerText));
        }

        // 伏笔账：仅在自动伏笔开关开启时渲染；关闭时旧自动伏笔账彻底退出记忆前缀，不生成该块。
        if (includeAutoForeshadow) {
            StringBuilder foreshadow = new StringBuilder();
            renderForeshadowing(foreshadow, ordered);
            int foreshadowPriority = StringUtils.isNotBlank(snapshotText) ? MEMORY_PRIORITY_RECALL : MEMORY_PRIORITY_LEDGER;
            blocks.add(section(FORESHADOW_BLOCK_LABEL, foreshadowPriority, true, foreshadow));
        }

        // 上一章一致性偏差警示（软校验结果回灌，本章以账本为准修正）。
        // 时间欠账条目（带【时间欠账】前缀，ChapterWorker 注入）单独成组：它的修正是
        // "推进到目标时间"而非"以账本为准"——两种语义混在同一导语下会互相打架。
        StringBuilder conflicts = new StringBuilder();
        if (pendingConflicts != null && !pendingConflicts.isEmpty()) {
            List<String> ledgerConflicts = new ArrayList<>();
            List<String> timeArrears = new ArrayList<>();
            for (String conflict : pendingConflicts) {
                if (conflict == null) {
                    continue;
                }
                if (conflict.startsWith(TIME_ARREARS_CONFLICT_PREFIX)) {
                    timeArrears.add(conflict.substring(TIME_ARREARS_CONFLICT_PREFIX.length()));
                } else {
                    ledgerConflicts.add(conflict);
                }
            }
            if (!ledgerConflicts.isEmpty()) {
                conflicts.append("【上章偏差警示】上一章正文存在与账本冲突的描述，本章必须以账本为准，不得延续错误：\n");
                for (String conflict : ledgerConflicts) {
                    conflicts.append("- ").append(conflict).append("\n");
                }
            }
            if (!timeArrears.isEmpty()) {
                // 与时间锚的"护栏"口径一致：此处只在**计划显式声明了绝对目标日期**
                // 且正文落后时才出现，属"计划与正文不一致"的提示，不是"每章必须推进"的配额。
                conflicts.append("【时间线提示】上一章计划写明了目标日期，正文实际停得更早：\n");
                for (String arrears : timeArrears) {
                    conflicts.append("- ").append(arrears).append("\n");
                }
                conflicts.append("时间的基准是【时序锚】与本章时间说明（不是账本）；"
                        + "若本章确实需要赶上该日期，可交代时间推移（融进场景转换即可，"
                        + "不必单写一段过夜/赶路的过渡）；若不需要，保持现状也合法——"
                        + "这只是计划与正文不一致的提示，不是每章的推进配额。\n");
            }
        }
        blocks.add(section("偏差警示", MEMORY_PRIORITY_RECENT, true, conflicts));

        // 上章质量债：审校确认未修复的 BLOCKING 问题，防同类问题复发
        StringBuilder debts = new StringBuilder();
        renderQualityDebts(debts, qualityDebts);
        blocks.add(section("质量债", MEMORY_PRIORITY_RECENT, true, debts));

        // 上一章结尾原文（衔接文风与悬念语气）——明确标注为禁止重复，防止LLM原样复述
        StringBuilder tail = new StringBuilder();
        if (StringUtils.isNotBlank(prevChapterTail)) {
            tail.append("【上一章结尾原文·禁止重复】以下内容用于核对事实、当前悬念与语气，不要求复用其章首格式或物品描写方式，严禁在本章正文中原样复述或大段重复（与上文文字重复不得超过30字）。从上文结束处直接承接后续结果/反应/下一句对话，允许原地续写，不专门交代时间；不得重复上文已写的动作/场景/对话：\n")
                    .append(prevChapterTail.trim()).append("\n");
        }
        blocks.add(section("上章结尾", MEMORY_PRIORITY_DIRECTION, true, tail));

        logMemorySections(latestNo, blocks);
        return blocks;
    }

    /**
     * 新书首段兜底：摘要为空时，把"设定兜底年龄锚"作为记忆首块（时序锚，priority 与境界锁定同级、
     * 不可截断）追加进记忆块列表。
     *
     * 为什么需要：{@link #buildMemoryBlocks} 以摘要为输入，无摘要时产不出年龄锚——
     * 首段计划与第一章没有历史锚，年龄从故事设定保守提取，命中从严（见
     * {@link ConsistencyIndexService#renderSettingsAgeAnchor}）。
     *
     * 有摘要时不追加：以摘要锚为准，防止把故事起始年龄钉死在中期。
     */
    public void prependSettingsAnchorIfNoSummaries(List<PromptBudgetGuard.Block> blocks,
                                                   List<ChapterSummaryEntity> summaries,
                                                   String worldSetting, String protagonist, String outline) {
        if (blocks == null || (summaries != null && !summaries.isEmpty())) {
            return;
        }
        String anchor = ConsistencyIndexService.renderSettingsAgeAnchor(worldSetting, protagonist, outline);
        if (StringUtils.isBlank(anchor)) {
            return;
        }
        blocks.add(0, section("时序锚", MEMORY_PRIORITY_REALM_LOCK, false, new StringBuilder(anchor)));
    }

    /** 记忆子块在正文前缀中的优先级（刻度见 PromptBudgetGuard 类注释：数值小者先保住） */
    private static final int MEMORY_PRIORITY_REALM_LOCK = 1;
    private static final int MEMORY_PRIORITY_RECENT = 2;
    private static final int MEMORY_PRIORITY_DIRECTION = 3;
    /**
     * 三账本/伏笔账的渲染优先级：它们是事实基准，不是背景补完。
     * 缺少角色、物品、势力状态与在途伏笔会使写手生成与既有事实冲突的内容，
     * 因此应优先于背景回唤保留。
     */
    private static final int MEMORY_PRIORITY_LEDGER = 3;

    /**
     * 两个账本块的 label（公开供 ChapterWorker 按 label 抽取）：正文前缀中这两个块被挪到
     * 门禁类块之后——它们是第 4 档的主要消耗方（常合计 5k+ 字），排末尾才能让同档的
     * 情节模式黑名单/审校反馈两个小纠正通道先入场、由账本承担截断（见 ChapterWorker 装配处注释）
     */
    public static final String LEDGER_BLOCK_LABEL = "三账本";
    public static final String FORESHADOW_BLOCK_LABEL = "伏笔账";

    /**
     * 久远回唤的优先级在近期事实与行为指导之后。
     * 三账本只覆盖最近 {@link #ACTIVE_WINDOW} 章的活跃窗口，窗口外历史依靠回唤。
     * 预算不足时优先保留每章执行的纠错约束，同时给远期记忆留出独立的受限通道。
     */
    private static final int MEMORY_PRIORITY_RECALL = 5;

    /** 记忆节 → 装配块：内容两端空白归一（块间距由装配器分隔符统一负责）；空白节由装配器过滤 */
    private static PromptBudgetGuard.Block section(String label, int priority, boolean truncatable, StringBuilder body) {
        return new PromptBudgetGuard.Block(label, priority, truncatable, body.toString().strip());
    }

    /** 实体档案封顶：单次最多唤醒的休眠实体数 */
    static final int DOSSIER_LIMIT = 3;
    /** 单个实体档案的字符封顶（超出截断，档案是增益件不挤占记忆预算） */
    static final int DOSSIER_CHARS = 260;

    /**
     * 实体档案块（docs/enhancement-plan.md E1）：休眠超过 {@link #ACTIVE_WINDOW} 章的实体，
     * 其早期设定与当前状态既不在近章摘要窗口内，语义检索也未必按名词精确命中——
     * 本块把休眠实体的 首见章/上次出现/当前状态/关联关系/早期事实 组装成档案注入。
     *
     * 两种模式：{@code item} 非空（正文路径）=只注入本章计划涉及的实体
     * （characters 精确命中 + goal/keyEvents/endingHook 文本包含 + 别名词典命中）；
     * {@code item} 为空（规划路径）=注入最久未见的休眠实体——规划层据此安排"谁重新出场"，
     * 避免配角蒸发。封顶 {@link #DOSSIER_LIMIT} 个，按最久未见优先。
     * 休眠判定复用 {@code buildLedger} 的 lastChapterNo 语义（每次提及刷新）。
     * 三账本为空或无休眠实体时返回空列表（首发/冷启动不注入）。
     */
    public List<PromptBudgetGuard.Block> buildEntityDossierBlocks(List<ChapterSummaryEntity> summaries,
                                                                  ChapterPlanItemEntity item,
                                                                  ConsistencyIndexEntity index) {
        return buildEntityDossierBlocks(summaries, item, index, null);
    }

    public List<PromptBudgetGuard.Block> buildEntityDossierBlocks(List<ChapterSummaryEntity> summaries,
                                                                 ChapterPlanItemEntity item,
                                                                 ConsistencyIndexEntity index,
                                                                 LedgerSnapshot ledgerSnapshot) {
        LedgerSnapshot ledger = resolveLedger(summaries, ledgerSnapshot);
        List<ChapterSummaryEntity> ordered = ledger.history();
        if (ordered.isEmpty()) {
            return List.of();
        }
        int latestNo = ordered.get(ordered.size() - 1).getChapterNo();
        List<LedgerEntry> entries = new ArrayList<>(ledger.characters());
        entries.addAll(ledger.items());
        entries.addAll(ledger.factions());
        List<LedgerEntry> dormant = entries.stream()
                .filter(e -> e != null && e.getName() != null && e.getLastChapterNo() != null
                        && e.getLastChapterNo() <= latestNo - ACTIVE_WINDOW)
                .sorted(Comparator.comparingInt(e -> e.getLastChapterNo()))
                .toList();
        if (dormant.isEmpty()) {
            return List.of();
        }
        String mentionText = item == null ? null : itemMentionText(item);
        // 所有实体合并进同一个「实体档案」块：预算守卫要求场景内 label 唯一，
        // 多实体拆多块会同 label 触发"前缀装配块 label 重复" 实测炸过规划路径）
        StringBuilder dossierBody = new StringBuilder();
        int injected = 0;
        for (LedgerEntry entry : dormant) {
            if (injected >= DOSSIER_LIMIT) {
                break;
            }
            if (item != null && !mentioned(entry.getName(), item, mentionText, index)) {
                continue;
            }
            if (injected > 0) {
                dossierBody.append("\n\n");
            }
            dossierBody.append(renderDossier(entry, ordered, index));
            injected++;
        }
        if (injected == 0) {
            return List.of();
        }
        return List.of(section("实体档案", MEMORY_PRIORITY_LEDGER, true, dossierBody));
    }

    /** 本章计划的提及文本：goal + keyEvents + endingHook 拼接（characters 走精确命中，不进文本匹配） */
    private String itemMentionText(ChapterPlanItemEntity item) {
        StringBuilder text = new StringBuilder();
        if (StringUtils.isNotBlank(item.getGoal())) {
            text.append(item.getGoal()).append('；');
        }
        if (item.getKeyEvents() != null) {
            text.append(String.join("；", item.getKeyEvents())).append('；');
        }
        if (StringUtils.isNotBlank(item.getEndingHook())) {
            text.append(item.getEndingHook());
        }
        return text.toString();
    }

    /**
     * 实体是否被本章计划提及：characters 精确命中 → 计划文本包含 → 别名词典命中
     * （TermEntry.canonical 的别名出现在计划文本里，档案按 canonical 出）
     */
    private boolean mentioned(String name, ChapterPlanItemEntity item, String mentionText,
                              ConsistencyIndexEntity index) {
        if (item.getCharacters() != null && item.getCharacters().contains(name)) {
            return true;
        }
        if (mentionText != null && mentionText.contains(name)) {
            return true;
        }
        if (index != null && index.getTerms() != null) {
            for (ConsistencyIndexEntity.TermEntry term : index.getTerms()) {
                if (term == null || !name.equals(term.getCanonical()) || term.getAliases() == null) {
                    continue;
                }
                for (String alias : term.getAliases()) {
                    if (StringUtils.isBlank(alias)) {
                        continue;
                    }
                    if ((mentionText != null && mentionText.contains(alias))
                            || (item.getCharacters() != null && item.getCharacters().contains(alias))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** 单实体档案：首见/上次出现/当前状态 + 机制 + 关联关系（最近 2 条）+ 最早 2 条原始事实 */
    private StringBuilder renderDossier(LedgerEntry entry, List<ChapterSummaryEntity> ordered,
                                        ConsistencyIndexEntity index) {
        StringBuilder sb = new StringBuilder("【实体档案·").append(entry.getName()).append("】")
                .append("首见第").append(entry.getFirstChapterNo()).append("章，上次出现第")
                .append(entry.getLastChapterNo()).append("章");
        if (StringUtils.isNotBlank(entry.getStatus())) {
            sb.append("；当前状态：").append(entry.getStatus());
        }
        if (entry.isReversalSuspect()) {
            sb.append("；【复活存疑·待人工确认】");
        }
        if (index != null) {
            if (index.getMechanisms() != null) {
                index.getMechanisms().stream()
                        .filter(m -> m != null && entry.getName().equals(m.getName()))
                        .findFirst()
                        .ifPresent(m -> sb.append("；机制：").append(m.getName())
                                .append(m.getUsageInterval() == null ? ""
                                        : "（建议使用间隔 " + m.getUsageInterval() + " 章）"));
            }
            if (index.getRelations() != null) {
                index.getRelations().stream()
                        .filter(r -> r != null && r.getPair() != null && r.getPair().contains(entry.getName()))
                        .sorted(Comparator.comparing(r -> r.getLastChapter() == null ? 0 : r.getLastChapter(),
                                Comparator.reverseOrder()))
                        .limit(2)
                        .forEach(r -> sb.append("；关系：").append(r.getPair()).append("——").append(r.getRelation())
                                .append(r.getLastChapter() == null ? "" : "（第" + r.getLastChapter() + "章）"));
            }
        }
        int earlyFacts = 0;
        for (ChapterSummaryEntity summary : ordered) {
            if (earlyFacts >= 2) {
                break;
            }
            if (summary.getConsistencyFacts() == null) {
                continue;
            }
            for (ChapterSummaryEntity.ConsistencyFact fact : summary.getConsistencyFacts()) {
                if (earlyFacts >= 2) {
                    break;
                }
                if (!FactAuthority.isWorldFact(fact) || "RELATION".equalsIgnoreCase(fact.getType())
                        || StringUtils.isBlank(fact.getValue())
                        || fact.getSubject() == null || !fact.getSubject().contains(entry.getName())) {
                    continue;
                }
                sb.append("；第").append(summary.getChapterNo()).append("章：")
                        .append(StringUtils.abbreviate(fact.getValue(), 60));
                earlyFacts++;
            }
        }
        if (sb.length() > DOSSIER_CHARS) {
            sb.setLength(DOSSIER_CHARS);
            sb.append("……");
        }
        return sb;
    }

    /** 分块视图回退为整串（章节计划输入段等仍按单块消费）：分隔符与装配器口径一致 */
    private static String joinMemoryBlocks(List<PromptBudgetGuard.Block> blocks) {
        StringBuilder sb = new StringBuilder();
        for (PromptBudgetGuard.Block block : blocks) {
            if (StringUtils.isBlank(block.content())) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(SECTION_SEPARATOR);
            }
            sb.append(block.content());
        }
        return sb.toString();
    }

    /**
     * 各节字数一行落盘（grep「前缀预算」得增长曲线）：分段取自块本身，不再维护平行长度变量——
     * 旧结构里头部分段在卷方向/蓝图渲染之后才取值，"头部/境界"实际含后两者（各段之和大于合计）
     */
    private static void logMemorySections(int latestNo, List<PromptBudgetGuard.Block> blocks) {
        StringBuilder detail = new StringBuilder();
        int total = 0;
        int shown = 0;
        for (PromptBudgetGuard.Block block : blocks) {
            if (StringUtils.isBlank(block.content())) {
                continue;
            }
            if (detail.length() > 0) {
                detail.append("｜");
            }
            detail.append(block.label()).append(block.content().length());
            total += block.content().length();
            shown++;
        }
        log.info("前缀预算[前情记忆] 第{}章 合计{}字 = {}",
                latestNo, total + Math.max(0, shown - 1) * SECTION_SEPARATOR.length(), detail);
    }

    private void appendCharacterBeats(StringBuilder sb, List<ChapterSummaryEntity> summaries) {
        List<String> lines = CharacterBeatEvidencePolicy.renderRecentBeatLines(summaries, 12);
        if (!lines.isEmpty()) {
            sb.append("\n【配角独立行动轨迹】\n");
            lines.forEach(line -> sb.append(line).append("\n"));
        }
    }

    private void renderRecallHits(StringBuilder sb, List<StoryMemoryService.RecallHit> recallHits,
                                  List<ChapterSummaryEntity> summaries, boolean includeAutoForeshadow) {
        if (recallHits == null || recallHits.isEmpty()) {
            return;
        }
        Set<Integer> settledForeshadowChapters = includeAutoForeshadow ? settledForeshadowChapters(summaries) : Set.of();
        List<String> lines = new ArrayList<>();
        for (StoryMemoryService.RecallHit hit : recallHits) {
            String rendered = sanitizeRecallHitText(hit, settledForeshadowChapters, includeAutoForeshadow);
            if (StringUtils.isNotBlank(rendered)) {
                lines.add(rendered);
            }
        }
        if (lines.isEmpty()) {
            return;
        }
        sb.append(includeAutoForeshadow
                ? "\n【久远记忆·相关性唤醒】（经相关性检索从较早章节/设定中唤醒，仅作历史经过参考；若其中提及的旧伏笔或事项已在最新状态/摘要中完结，切勿重新当作未决问题重启，无关可忽略）\n"
                : "\n【久远记忆·相关性唤醒】（经相关性检索从较早章节/设定中唤醒，仅作历史经过参考；若其中提及的事项已在最新状态/摘要中完结，切勿重新当作未决问题重启，无关可忽略）\n");
        for (String line : lines) {
            sb.append("- ").append(line).append("\n");
        }
    }

    /** 找出曾经埋设过伏笔、且当前所有伏笔均已收口的章节号集合，用于在召回展示时避免旧伏笔被当成未决问题催收。 */
    private static Set<Integer> settledForeshadowChapters(List<ChapterSummaryEntity> summaries) {
        if (summaries == null || summaries.isEmpty()) {
            return Set.of();
        }
        Set<Integer> planted = new LinkedHashSet<>();
        Set<Integer> stillOpen = new LinkedHashSet<>();
        for (ForeshadowReplay.Line line : ForeshadowReplay.replay(summaries).lines()) {
            int ch = line.planting().chapterNo();
            planted.add(ch);
            if (line.open()) {
                stillOpen.add(ch);
            }
        }
        planted.removeAll(stillOpen);
        return planted;
    }

    private static String sanitizeRecallHitText(StoryMemoryService.RecallHit hit,
                                                Set<Integer> settledForeshadowChapters,
                                                boolean includeAutoForeshadow) {
        if (hit == null || StringUtils.isBlank(hit.text())) {
            return "";
        }
        String raw = hit.text();
        if (!includeAutoForeshadow) {
            List<String> kept = new ArrayList<>();
            for (String line : raw.split("\\R")) {
                String trimmed = StringUtils.trimToEmpty(line);
                if (trimmed.isEmpty() || isLegacyAutoForeshadowRecallLine(trimmed)) {
                    continue;
                }
                kept.add(trimmed);
            }
            return String.join("；", kept);
        }
        boolean settledChapter = hit.chapterNo() != null && settledForeshadowChapters.contains(hit.chapterNo());
        if (!settledChapter) {
            return raw.replace('\n', '；');
        }
        List<String> kept = new ArrayList<>();
        boolean strippedForeshadow = false;
        for (String line : raw.split("\\R")) {
            String trimmed = StringUtils.trimToEmpty(line);
            if (trimmed.isEmpty()) {
                continue;
            }
            if (isLegacyAutoForeshadowRecallLine(trimmed)) {
                strippedForeshadow = true;
                continue;
            }
            kept.add(trimmed);
        }
        String joined = String.join("；", kept);
        if (strippedForeshadow) {
            return joined.isEmpty()
                    ? "第" + hit.chapterNo() + "章旧伏笔均已收口（历史经过）"
                    : joined + "（注：该章旧伏笔已收口，仅作历史经过）";
        }
        return joined;
    }

    private static boolean isLegacyAutoForeshadowRecallLine(String trimmed) {
        return trimmed.startsWith("伏笔埋设") || trimmed.startsWith("新埋伏笔") || trimmed.startsWith("新伏笔");
    }

    /**
     * 从摘要列表重建角色账本（保留方法名以示领域语义）。
     * 角色账本启用"死亡→复活反转"存疑标记（物品/势力无此语义）
     */
    public List<LedgerEntry> buildCharacterLedger(List<ChapterSummaryEntity> summaries) {
        return buildLedger(summaries, ChapterSummaryEntity::getCharacterStates, true);
    }

    /**
     * **角色名册（仅姓名）**：规划层「对话承载」机械校验的人名来源——
     * "事件里是否出现两个已知人物"的判定基准。只认账本里真实登场过的角色，
     * 不含物品/势力（同名条目在三类账本间互不混用）。空摘要（新书首段）安全返回空表，
     * 调用方据此降级为人名核验跳过（见 validateDialogueCarriage 的池不足口径）。
     */
    public List<String> characterRoster(List<ChapterSummaryEntity> summaries) {
        return (summaries == null ? List.<ChapterSummaryEntity>of() : summaries).stream()
                .filter(Objects::nonNull)
                .filter(summary -> summary.getCharacterStates() != null)
                .flatMap(summary -> summary.getCharacterStates().stream())
                .filter(Objects::nonNull)
                .map(ChapterSummaryEntity.StateEntry::getName)
                .filter(StringUtils::isNotBlank)
                .distinct()
                .toList();
    }

    /**
     * 渲染当前三账本（角色/物品/势力）文本，作为摘要一致性校验与审校账本比对基准。
     *
     * <p>三账本只记"当前状态"，回答不了"这个人是否知道某件事、答应过什么、打算做什么"。
     * 追加人物状态投影补上这一层：认知与承诺分开陈述，未解决条目明确标注不得当作确定知识。
     * 旧摘要没有人物增量时投影为空串，行为与引入前一致。
     */
    private static final int SUMMARY_ACTIVE_WINDOW = 6;

    public String renderLedgerPrompt(List<ChapterSummaryEntity> summaries) {
        return renderLedgerPrompt(summaries, null);
    }

    public String renderLedgerPrompt(List<ChapterSummaryEntity> summaries, LedgerSnapshot ledgerSnapshot) {
        LedgerSnapshot ledger = resolveLedger(summaries, ledgerSnapshot);
        StringBuilder sb = new StringBuilder();
        appendLedgerPromptLines(sb, "角色", ledger.characters());
        appendLedgerPromptLines(sb, "物品", ledger.items());
        appendLedgerPromptLines(sb, "势力", ledger.factions());
        sb.append(CharacterStateProjector.render(ledger.history(), null, null));
        return sb.length() == 0 ? null : sb.toString();
    }

    /** 摘要专用活跃账本：仅保留近 6 章活跃条目、角色首项（主角）以及本章正文或计划提及的实体。 */
    public String renderSummaryLedgerPrompt(List<ChapterSummaryEntity> summaries, ChapterPlanItemEntity item, String content) {
        return renderSummaryLedgerPrompt(summaries, item, content, null);
    }

    public String renderSummaryLedgerPrompt(List<ChapterSummaryEntity> summaries, ChapterPlanItemEntity item,
                                            String content, LedgerSnapshot ledgerSnapshot) {
        LedgerSnapshot ledger = resolveLedger(summaries, ledgerSnapshot);
        List<ChapterSummaryEntity> history = ledger.history();
        if (history.isEmpty()) {
            return null;
        }
        int latestNo = history.get(history.size() - 1).getChapterNo();
        String hay = buildMentionHaystack(item, content);
        List<LedgerEntry> characters = filterSummaryEntries(ledger.characters(), latestNo, hay, true);
        List<LedgerEntry> items = filterSummaryEntries(ledger.items(), latestNo, hay, false);
        List<LedgerEntry> factions = filterSummaryEntries(ledger.factions(), latestNo, hay, false);
        StringBuilder sb = new StringBuilder();
        appendLedgerPromptLines(sb, "角色", characters);
        appendLedgerPromptLines(sb, "物品", items);
        appendLedgerPromptLines(sb, "势力", factions);
        return sb.length() == 0 ? null : sb.toString();
    }

    private static String buildMentionHaystack(ChapterPlanItemEntity item, String content) {
        StringBuilder sb = new StringBuilder();
        if (StringUtils.isNotBlank(content)) {
            sb.append(content).append('\n');
        }
        if (item != null) {
            if (item.getCharacters() != null) {
                sb.append(String.join(" ", item.getCharacters())).append('\n');
            }
            if (StringUtils.isNotBlank(item.getGoal())) {
                sb.append(item.getGoal()).append('\n');
            }
            if (item.getKeyEvents() != null) {
                sb.append(String.join(" ", item.getKeyEvents()));
            }
        }
        return sb.toString();
    }

    private static List<LedgerEntry> filterSummaryEntries(List<LedgerEntry> entries, int latestNo,
                                                          String haystack, boolean keepFirstAsProtagonist) {
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }
        List<LedgerEntry> kept = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            LedgerEntry entry = entries.get(i);
            if (entry == null || StringUtils.isBlank(entry.getName())) {
                continue;
            }
            boolean recent = entry.getLastChapterNo() == null || entry.getLastChapterNo() > latestNo - SUMMARY_ACTIVE_WINDOW;
            boolean protagonist = keepFirstAsProtagonist && i == 0;
            boolean mentioned = !haystack.isEmpty() && haystack.contains(entry.getName());
            if (recent || protagonist || mentioned) {
                kept.add(entry);
            }
        }
        return kept;
    }

    /** 末态红线携带的持有物条数上限（按最近更新章号取最新） */
    private static final int EDGE_STATE_ITEM_LIMIT = 5;

    /**
     * 账本末态红线：从账本提炼"截至上一章结束时"的主角位置/境界/关键物现状，一行式硬约束。
     * 治"正文开头承接上一幕、账本记录章末状态"的衔接类矛盾——连续 9 章 consistency 债的
     * 复发根因是这三要素被几十行账本淹没，单独置顶让正文与修订都有明确的对齐锚点。
     * 无任何可提炼事实时返回空串（第 1 章前）
     */
    public String renderLedgerEdgeState(List<ChapterSummaryEntity> summaries) {
        return renderLedgerEdgeState(summaries, null);
    }

    public String renderLedgerEdgeState(List<ChapterSummaryEntity> summaries, LedgerSnapshot ledger) {
        String facts = renderLedgerEdgeFacts(summaries, ledger);
        return facts.isEmpty() ? "" :
                "==== 以下为账本末态红线（截至上一章结束时的既成事实），关键持有物、伤势与核心能力状态不可吃设定；常规换场允许利落镜头硬切，不必逐帧流水账 ====\n"
                        + facts;
    }

    /**
     * 取 {@code < beforeChapterNo} 中最大章号的完整确认状态快照摘要：
     * 跳过 {@code partial == true} 与 {@code carriedOnly == true} 及空壳快照，防止旧档或降级章复制快照冒充当前态。
     */
    public static ChapterSummaryEntity latestFullSnapshotSummary(List<ChapterSummaryEntity> summaries,
                                                                 Integer beforeChapterNo) {
        if (summaries == null || summaries.isEmpty()) {
            return null;
        }
        ChapterSummaryEntity best = null;
        int bestOrder = Integer.MIN_VALUE;
        for (int i = 0; i < summaries.size(); i++) {
            ChapterSummaryEntity s = summaries.get(i);
            if (s == null || s.isPartial() || s.getStateSnapshot() == null
                    || !s.getStateSnapshot().hasConfirmedFullSnapshot()) {
                continue;
            }
            Integer chNo = s.getChapterNo();
            if (beforeChapterNo != null && (chNo == null || chNo >= beforeChapterNo)) {
                continue;
            }
            int order = chNo != null ? chNo : i;
            if (best == null || order >= bestOrder) {
                best = s;
                bestOrder = order;
            }
        }
        return best;
    }

    /**
     * 取 {@code < beforeChapterNo} 中最近含非空有效 {@code durableFacts} 的摘要（包含 {@code carriedOnly} 或完整快照）。
     */
    public static ChapterSummaryEntity latestDurableFactsSource(List<ChapterSummaryEntity> summaries,
                                                                Integer beforeChapterNo) {
        if (summaries == null || summaries.isEmpty()) {
            return null;
        }
        ChapterSummaryEntity best = null;
        int bestOrder = Integer.MIN_VALUE;
        for (int i = 0; i < summaries.size(); i++) {
            ChapterSummaryEntity s = summaries.get(i);
            if (s == null || s.getStateSnapshot() == null
                    || !hasValidDurableFacts(s.getStateSnapshot().getDurableFacts())) {
                continue;
            }
            Integer chNo = s.getChapterNo();
            if (beforeChapterNo != null && (chNo == null || chNo >= beforeChapterNo)) {
                continue;
            }
            int order = chNo != null ? chNo : i;
            if (best == null || order >= bestOrder) {
                best = s;
                bestOrder = order;
            }
        }
        return best;
    }

    private static boolean hasValidDurableFacts(
            List<ChapterSummaryEntity.StoryStateSnapshot.DurableFact> facts) {
        if (facts == null || facts.isEmpty()) {
            return false;
        }
        for (var f : facts) {
            if (f != null && !Boolean.TRUE.equals(f.getObsolete())
                    && StringUtils.isNotBlank(f.getKey()) && StringUtils.isNotBlank(f.getValue())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 统一入口（兼容保留）：按 chapterNo（过滤 {@code < beforeChapterNo}）取最大章号且具备完整确认状态快照的摘要。
     * 跳过 {@code partial}、{@code carriedOnly} 与空壳快照，也不受输入列表乱序影响。
     */
    public static ChapterSummaryEntity latestStateSnapshotSummary(List<ChapterSummaryEntity> summaries,
                                                                  Integer beforeChapterNo) {
        return latestFullSnapshotSummary(summaries, beforeChapterNo);
    }

    /** 共用末态事实，不带面向具体提示词的标题或写作指令。 */
    /** 从最新有效摘要渲染覆盖式当前状态快照；老书无快照时返回空串以便回退旧账本。 */
    public static String renderCurrentStateSnapshot(List<ChapterSummaryEntity> summaries,
                                                    java.util.Collection<String> focusCast,
                                                    boolean includeSpan) {
        return renderCurrentStateSnapshot(summaries, focusCast, includeSpan, true);
    }

    public static String renderCurrentStateSnapshot(List<ChapterSummaryEntity> summaries,
                                                    java.util.Collection<String> focusCast,
                                                    boolean includeSpan,
                                                    boolean includeOffstageCast) {
        if (summaries == null || summaries.isEmpty()) {
            return "";
        }
        int latestNo = latestChapterNo(summaries);
        ChapterSummaryEntity latestFull = latestFullSnapshotSummary(summaries, null);
        ChapterSummaryEntity latestDurable = latestDurableFactsSource(summaries, null);
        if (latestFull == null && latestDurable == null) {
            return "";
        }
        // 正常无缺口：最新章本身就是完整确认快照
        if (latestFull != null && (latestFull.getChapterNo() == null || latestFull.getChapterNo() >= latestNo)) {
            int no = latestFull.getChapterNo() == null ? summaries.size() : latestFull.getChapterNo();
            return latestFull.getStateSnapshot().render(no, focusCast, includeSpan, includeOffstageCast);
        }
        // 仅有已确认长期档案、无完整快照
        if (latestFull == null) {
            int displayLatest = latestNo > 0 ? latestNo
                    : (latestDurable.getChapterNo() == null ? summaries.size() : latestDurable.getChapterNo());
            StringBuilder sb = new StringBuilder();
            sb.append("【当前故事状态（截至第 ").append(displayLatest)
                    .append(" 章；尚无完整状态快照，仅保留已确认长期档案）】\n");
            appendReliableTimePlaceLine(sb, summaries, null);
            appendDurableFactsSection(sb, latestDurable.getStateSnapshot().getDurableFacts(), focusCast);
            List<ChapterSummaryEntity> recentSummaries = recentGapSummaries(summaries, 0, displayLatest, 3);
            if (!recentSummaries.isEmpty()) {
                sb.append("【近期已发生剧情（以此处最新结果为准）】\n");
                appendGapSummaryLines(sb, recentSummaries);
            }
            return sb.toString().trim();
        }
        // 存在缺口（latestFull.chapterNo < latestChapterNo）：渲染降级安全视图，隐藏未确认旧动作/旧待办/旧知情
        int sourceNo = latestFull.getChapterNo();
        String gapRange = formatChapterRange(sourceNo + 1, latestNo);
        StringBuilder sb = new StringBuilder();
        sb.append("【当前故事状态（最近完整状态截至第 ").append(sourceNo).append(" 章；")
                .append(gapRange).append("摘要不完整，未确认旧动作已隐藏）】\n");
        appendReliableTimePlaceLine(sb, summaries, latestFull);
        List<ChapterSummaryEntity.StoryStateSnapshot.DurableFact> durableFacts =
                latestDurable != null && latestDurable.getStateSnapshot() != null
                        ? latestDurable.getStateSnapshot().getDurableFacts()
                        : latestFull.getStateSnapshot().getDurableFacts();
        appendDurableFactsSection(sb, durableFacts, focusCast);
        List<ChapterSummaryEntity> gapSummaries = recentGapSummaries(summaries, sourceNo, latestNo, 3);
        if (!gapSummaries.isEmpty()) {
            sb.append("【").append(gapRange).append("已发生剧情（以此处最新结果为准）】\n");
            appendGapSummaryLines(sb, gapSummaries);
        }
        return sb.toString().trim();
    }

    /**
     * 摘要提取专用状态快照渲染（供 {@link ChapterSummaryService} 生成下一章摘要时对账使用）：
     * - 无缺口：渲染上一章快照，若存在被渲染预算（单类 4 / 总量 12）隐藏的已登记长期档案键，追加全量键清单供回抄；
     * - 有缺口：渲染最近完整快照作核销底板 + 附缺口章可用剧情梗概与对账提醒，防止恢复正常后既不复活已办旧动作、也不丢弃未涉及的长线约定。
     */
    public static String renderStateSnapshotForSummary(List<ChapterSummaryEntity> summaries) {
        if (summaries == null || summaries.isEmpty()) {
            return "";
        }
        int latestNo = latestChapterNo(summaries);
        ChapterSummaryEntity latestFull = latestFullSnapshotSummary(summaries, null);
        ChapterSummaryEntity latestDurable = latestDurableFactsSource(summaries, null);
        if (latestFull == null && latestDurable == null) {
            return "";
        }
        if (latestFull != null && (latestFull.getChapterNo() == null || latestFull.getChapterNo() >= latestNo)) {
            int no = latestFull.getChapterNo() == null ? summaries.size() : latestFull.getChapterNo();
            StringBuilder sb = new StringBuilder(latestFull.getStateSnapshot().render(no, null, false, true));
            appendAllDurableFactKeysIfOverflow(sb, latestFull.getStateSnapshot().getDurableFacts(), null);
            return sb.toString().trim();
        }
        if (latestFull == null) {
            StringBuilder sb = new StringBuilder(renderCurrentStateSnapshot(summaries, null, false, true));
            appendAllDurableFactKeysIfOverflow(sb, latestDurable.getStateSnapshot().getDurableFacts(), null);
            return sb.toString().trim();
        }
        int sourceNo = latestFull.getChapterNo();
        String gapRange = formatChapterRange(sourceNo + 1, latestNo);
        String spanToCurrent = "第 " + (sourceNo + 1) + "–" + (latestNo + 1) + " 章";
        StringBuilder sb = new StringBuilder();
        sb.append("（以下为截至第 ").append(sourceNo).append(" 章的上一份完整快照，供核销对账；")
                .append(gapRange).append("未产出完整状态快照，请结合下方")
                .append(gapRange).append("剧情与本章正文，将").append(spanToCurrent)
                .append("已办结的事项移出 openThreads、更新人物近况，切勿把")
                .append(gapRange).append("未涉及的旧约定凭空当作已兑现丢弃，也切勿把")
                .append(gapRange).append("已办结的动作复活。）\n");
        sb.append(latestFull.getStateSnapshot().render(sourceNo, null, false, true));
        List<ChapterSummaryEntity.StoryStateSnapshot.DurableFact> durableFacts =
                latestDurable != null && latestDurable.getStateSnapshot() != null
                        ? latestDurable.getStateSnapshot().getDurableFacts()
                        : latestFull.getStateSnapshot().getDurableFacts();
        appendAllDurableFactKeysIfOverflow(sb, durableFacts, null);
        List<ChapterSummaryEntity> gapSummaries = recentGapSummaries(summaries, sourceNo, latestNo, 3);
        if (!gapSummaries.isEmpty()) {
            sb.append("\n【").append(gapRange).append("已发生剧情（以此处最新结果核销旧待办）】\n");
            appendGapSummaryLines(sb, gapSummaries);
        }
        return sb.toString().trim();
    }

    private static String formatChapterRange(int from, int to) {
        return from >= to ? ("第 " + to + " 章") : ("第 " + from + ".." + to + " 章");
    }

    private static void appendDurableFactsSection(
            StringBuilder sb,
            List<ChapterSummaryEntity.StoryStateSnapshot.DurableFact> facts,
            java.util.Collection<String> focusCast) {
        if (facts == null || facts.isEmpty()) {
            return;
        }
        List<ChapterSummaryEntity.StoryStateSnapshot.DurableFact> rendered =
                ChapterSummaryEntity.StoryStateSnapshot.selectDurableFactsForRender(facts, focusCast);
        if (rendered.isEmpty()) {
            return;
        }
        sb.append("【长期核心档案】\n");
        for (var df : rendered) {
            sb.append("- [").append(df.getCategory()).append("] ")
                    .append(df.getKey().trim()).append("：")
                    .append(df.getValue().trim()).append('\n');
        }
    }

    private static void appendAllDurableFactKeysIfOverflow(
            StringBuilder sb,
            List<ChapterSummaryEntity.StoryStateSnapshot.DurableFact> facts,
            java.util.Collection<String> focusCast) {
        if (facts == null || facts.isEmpty()) {
            return;
        }
        List<String> allKeys = new ArrayList<>();
        for (var f : facts) {
            if (f == null || Boolean.TRUE.equals(f.getObsolete())
                    || StringUtils.isBlank(f.getKey()) || StringUtils.isBlank(f.getValue())) {
                continue;
            }
            String cat = StringUtils.trimToEmpty(f.getCategory()).toUpperCase(java.util.Locale.ROOT);
            if (!ChapterSummaryEntity.StoryStateSnapshot.DURABLE_CATEGORIES.contains(cat)) {
                cat = "IDENTITY";
            }
            allKeys.add("[" + cat + "] " + f.getKey().trim());
        }
        if (allKeys.isEmpty()) {
            return;
        }
        int renderedCount = ChapterSummaryEntity.StoryStateSnapshot.selectDurableFactsForRender(facts, focusCast).size();
        if (allKeys.size() > renderedCount) {
            sb.append("\n【全部已登记长期档案键（更新或注销请原样回抄 [类别] key）】")
                    .append(String.join("、", allKeys));
        }
    }

    private static void appendReliableTimePlaceLine(StringBuilder sb,
                                                    List<ChapterSummaryEntity> summaries,
                                                    ChapterSummaryEntity latestFull) {
        List<ChapterSummaryEntity> sortedDesc = summaries.stream()
                .filter(Objects::nonNull)
                .sorted(Comparator.comparing(ChapterSummaryEntity::getChapterNo,
                        Comparator.nullsFirst(Comparator.naturalOrder())).reversed())
                .toList();

        String timeText = null;
        Integer timeChapter = null;
        // 1. 优先非 partial 章的已确认主叙事时间，或降级章自身独立解析出（不同于旧完整快照）的明确时间
        String fullSnapTime = latestFull != null && latestFull.getStateSnapshot() != null
                ? StringUtils.trimToNull(latestFull.getStateSnapshot().getCurrentTime()) : null;
        for (ChapterSummaryEntity s : sortedDesc) {
            String t = StringUtils.trimToNull(s.establishedTimePoint());
            if (t == null) continue;
            if (!s.isPartial() || !Objects.equals(t, fullSnapTime)) {
                timeText = t;
                timeChapter = s.getChapterNo();
                break;
            }
        }
        if (timeText == null && latestFull != null && latestFull.getStateSnapshot() != null
                && StringUtils.isNotBlank(latestFull.getStateSnapshot().getCurrentTime())) {
            timeText = latestFull.getStateSnapshot().getCurrentTime().trim();
            timeChapter = latestFull.getChapterNo();
        }
        if (timeText == null) {
            for (ChapterSummaryEntity s : sortedDesc) {
                if (s.getStoryClock() != null && StringUtils.isNotBlank(s.getStoryClock().getDisplayTime())
                        && !s.isPartial()) {
                    timeText = s.getStoryClock().getDisplayTime().trim();
                    timeChapter = s.getChapterNo();
                    break;
                }
            }
        }

        String placeText = null;
        Integer placeChapter = null;
        String fullSnapPlace = latestFull != null && latestFull.getStateSnapshot() != null
                ? StringUtils.trimToNull(latestFull.getStateSnapshot().getCurrentPlace()) : null;
        for (ChapterSummaryEntity s : sortedDesc) {
            String p = StringUtils.trimToNull(s.getPlacePoint());
            if (p == null) continue;
            if (!s.isPartial() || !Objects.equals(p, fullSnapPlace)) {
                placeText = p;
                placeChapter = s.getChapterNo();
                break;
            }
        }
        if (placeText == null && latestFull != null && latestFull.getStateSnapshot() != null
                && StringUtils.isNotBlank(latestFull.getStateSnapshot().getCurrentPlace())) {
            placeText = latestFull.getStateSnapshot().getCurrentPlace().trim();
            placeChapter = latestFull.getChapterNo();
        }

        if (timeText != null || placeText != null) {
            sb.append("- 最近确认时地：");
            if (timeText != null) {
                sb.append(timeText);
                if (timeChapter != null) {
                    sb.append("（第").append(timeChapter).append("章确认）");
                }
            } else {
                sb.append("未确认");
            }
            sb.append("｜");
            if (placeText != null) {
                sb.append(placeText);
                if (placeChapter != null) {
                    sb.append("（第").append(placeChapter).append("章确认）");
                }
            } else {
                sb.append("未确认");
            }
            sb.append('\n');
        }
    }

    private static List<ChapterSummaryEntity> recentGapSummaries(List<ChapterSummaryEntity> summaries,
                                                                 int afterChapterNo,
                                                                 int throughChapterNo,
                                                                 int limit) {
        List<ChapterSummaryEntity> gaps = summaries.stream()
                .filter(s -> s != null && s.getChapterNo() != null
                        && s.getChapterNo() > afterChapterNo
                        && s.getChapterNo() <= throughChapterNo
                        && StringUtils.isNotBlank(s.getSummary()))
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();
        if (gaps.size() <= limit) {
            return gaps;
        }
        return gaps.subList(gaps.size() - limit, gaps.size());
    }

    private static void appendGapSummaryLines(StringBuilder sb, List<ChapterSummaryEntity> gapSummaries) {
        for (ChapterSummaryEntity gap : gapSummaries) {
            sb.append("- 第").append(gap.getChapterNo()).append("章");
            if (StringUtils.isNotBlank(gap.getTitle())) {
                sb.append("《").append(gap.getTitle().trim()).append("》");
            }
            sb.append("：").append(gap.getSummary().trim()).append('\n');
        }
    }

    public String renderLedgerEdgeFacts(List<ChapterSummaryEntity> summaries) {
        return renderLedgerEdgeFacts(summaries, null);
    }

    public String renderLedgerEdgeFacts(List<ChapterSummaryEntity> summaries, LedgerSnapshot ledgerSnapshot) {
        LedgerSnapshot ledger = resolveLedger(summaries, ledgerSnapshot);
        List<ChapterSummaryEntity> ordered = ledger.history();
        if (ordered.isEmpty()) {
            return "";
        }
        ChapterSummaryEntity latest = ordered.get(ordered.size() - 1);
        StringBuilder sb = new StringBuilder();
        if (StringUtils.isNotBlank(latest.establishedTimePoint())) {
            sb.append("- 时间与地点：").append(latest.establishedTimePoint()).append("\n");
        }
        String realm = ledger.realmDisabled() ? null : latestCultivationRealm(ordered);
        if (StringUtils.isNotBlank(realm)) {
            sb.append("- 主角境界：").append(realm).append("\n");
        }
        List<LedgerEntry> items = new ArrayList<>(ledger.items());
        items.sort(Comparator.comparing(LedgerEntry::getLastChapterNo,
                Comparator.nullsLast(Comparator.reverseOrder())));
        List<LedgerEntry> topItems = items.subList(0, Math.min(EDGE_STATE_ITEM_LIMIT, items.size()));
        if (!topItems.isEmpty()) {
            sb.append("- 关键物现状：");
            for (LedgerEntry item : topItems) {
                sb.append(item.getName()).append("（").append(item.getStatus()).append("）");
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    private void appendLedgerPromptLines(StringBuilder sb, String kind, List<LedgerEntry> entries) {
        if (entries.isEmpty()) {
            return;
        }
        sb.append("【").append(kind).append("账本】\n");
        for (LedgerEntry entry : entries) {
            sb.append("- ").append(renderLedgerEntry(entry)).append("\n");
        }
    }

    /** 渲染不带列表前缀的完整账本行；用作可信事实的调用方须先排除存疑条目。 */
    public static String renderLedgerEntry(LedgerEntry entry) {
        StringBuilder line = new StringBuilder().append(entry.getName()).append("：");
        if (entry.isReversalSuspect()) {
            line.append("【复活存疑·待人工确认】");
        }
        String trajectory = trajectorySuffix(entry);
        line.append(entry.getStatus()).append(trajectory);
        // 变化条目的章号已在轨迹后缀中；稳定条目另标来源章。
        if (trajectory.isEmpty() && entry.getStateChapterNo() != null) {
            line.append("（来源：第").append(entry.getStateChapterNo()).append("章）");
        }
        if (entry.isReversalSuspect() && StringUtils.isNotBlank(entry.getEvidence())) {
            line.append("〔证据：").append(entry.getEvidence()).append("〕");
        }
        return line.toString();
    }

    /**
     * 通用账本合并：按章序滚动，后章覆盖同名条目状态，记录首现章与最近更新章；
     * 仅在状态真正变化时记录前一状态（prevStatus），供渲染"旧 → 新"变化轨迹
     *
     * @param extractor 从摘要提取对应状态条目列表的字段访问器
     */
    public List<LedgerEntry> buildLedger(List<ChapterSummaryEntity> summaries,
                                         Function<ChapterSummaryEntity, List<ChapterSummaryEntity.StateEntry>> extractor) {
        return buildLedger(summaries, extractor, false);
    }

    /**
     * @param deathReversalCheck 启用"死亡→非死亡且无明确复活描写"反转存疑标记（角色账本语义）
     */
    public List<LedgerEntry> buildLedger(List<ChapterSummaryEntity> summaries,
                                         Function<ChapterSummaryEntity, List<ChapterSummaryEntity.StateEntry>> extractor,
                                         boolean deathReversalCheck) {
        if (summaries == null || summaries.isEmpty()) {
            return List.of();
        }
        return mergeLedger(ordered(summaries), extractor, deathReversalCheck);
    }

    /** 仅保留当前章之前的已提交事实，各环节自行筛选要使用的条目。 */
    public LedgerSnapshot ledgerBefore(List<ChapterSummaryEntity> summaries, int chapterNo) {
        return buildLedgerSnapshot(summaries, chapterNo);
    }

    private LedgerSnapshot resolveLedger(List<ChapterSummaryEntity> summaries, LedgerSnapshot ledger) {
        return ledger == null ? buildLedgerSnapshot(summaries, null) : ledger;
    }

    private LedgerSnapshot buildLedgerSnapshot(List<ChapterSummaryEntity> summaries, Integer beforeChapter) {
        List<ChapterSummaryEntity> history = summaries == null ? List.of() : summaries.stream()
                .filter(summary -> summary != null && summary.getChapterNo() != null
                        && (beforeChapter == null || summary.getChapterNo() < beforeChapter))
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();
        List<LedgerEntry> items = mergeLedger(history, ChapterSummaryEntity::getItemStates, false);
        items = isolateItemBreakpoints(history, items);
        return new LedgerSnapshot(history, mergeLedger(history, ChapterSummaryEntity::getCharacterStates, true),
                items,
                mergeLedger(history, ChapterSummaryEntity::getFactionStates, false), false);
    }

    /**
     * 阻止旧物品账本穿透 v2 事实断点（END/SUSPEND）：
     * 若某物品已有试点属性处于断点待核或明确终止状态，禁止旧账继续把过时状态作为当前可断言事实灌入规划或写手。
     */
    private static List<LedgerEntry> isolateItemBreakpoints(List<ChapterSummaryEntity> history,
                                                            List<LedgerEntry> rawItems) {
        if (history == null || history.isEmpty() || rawItems == null || rawItems.isEmpty()) {
            return rawItems;
        }
        int through = history.get(history.size() - 1).getChapterNo();
        var view = cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay.through(history, through);
        if (view.factStates().isEmpty()) {
            return rawItems;
        }
        List<LedgerEntry> filtered = new ArrayList<>(rawItems.size());
        for (LedgerEntry entry : rawItems) {
            if (entry != null && view.isObjectBlockedByBreakpoint(entry.getName())) {
                // 仅保留断点状态提示，剥离已失效旧状态与旧引文，阻断通过旧账绕回写手
                filtered.add(new LedgerEntry(entry.getName(), "【当前属性已终止或待核，禁止沿用旧状态】",
                        entry.getFirstChapterNo(), entry.getLastChapterNo(), null,
                        null, false, through));
            } else {
                filtered.add(entry);
            }
        }
        return filtered;
    }

    /** 由 {@link #ledgerBefore} 从同一段已提交历史生成渲染用摘要和三本账。 */
    @lombok.Getter
    @lombok.experimental.Accessors(fluent = true)
    public static final class LedgerSnapshot {
        private final boolean realmDisabled;
        private final List<ChapterSummaryEntity> history;
        private final List<LedgerEntry> characters;
        private final List<LedgerEntry> items;
        private final List<LedgerEntry> factions;

        private LedgerSnapshot(List<ChapterSummaryEntity> history, List<LedgerEntry> characters,
                               List<LedgerEntry> items, List<LedgerEntry> factions, boolean realmDisabled) {
            this.realmDisabled = realmDisabled;
            this.history = history;
            this.characters = List.copyOf(characters);
            this.items = List.copyOf(items);
            this.factions = List.copyOf(factions);
        }

        public LedgerSnapshot forStory(StoryContextEntity story) {
            if (story == null || realmDisabled) return this;
            boolean disabled = excludesRealmSystem(story.getWorldSetting());
            var authoring = story.getStoryAuthoring();
            if (!disabled && authoring != null && authoring.settingsOverrides() != null) {
                disabled = authoring.settingsOverrides().values().stream().anyMatch(ChapterMemoryService::excludesRealmSystem);
            }
            return disabled ? new LedgerSnapshot(history, characters, items, factions, true) : this;
        }
    }

    private List<LedgerEntry> mergeLedger(List<ChapterSummaryEntity> history,
                                         Function<ChapterSummaryEntity, List<ChapterSummaryEntity.StateEntry>> extractor,
                                         boolean deathReversalCheck) {
        Map<String, LedgerState> ledger = new LinkedHashMap<>();
        for (ChapterSummaryEntity summary : history) {
            List<ChapterSummaryEntity.StateEntry> states = extractor.apply(summary);
            if (states == null) {
                continue;
            }
            for (ChapterSummaryEntity.StateEntry state : states) {
                if (!FactAuthority.isWorldFact(state)) {
                    continue;
                }
                String name = state.getName().trim();
                String newStatus = state.getStatus().trim();
                String evidence = StringUtils.trimToNull(state.getEvidence());
                LedgerState existing = ledger.get(name);
                if (existing == null) {
                    ledger.put(name, new LedgerState(newStatus, evidence, summary.getChapterNo()));
                } else {
                    existing.mention(newStatus, evidence, summary.getChapterNo(), deathReversalCheck);
                }
            }
        }
        List<LedgerEntry> entries = new ArrayList<>(ledger.size());
        ledger.forEach((name, state) -> entries.add(new LedgerEntry(name, state.status,
                state.firstChapter, state.lastChapter, state.previousStatus, state.evidence, state.reversalSuspect,
                state.stateChapter)));
        return entries;
    }

    private static final class LedgerState {
        private final Integer firstChapter;
        private Integer lastChapter;
        private Integer stateChapter;
        private String status;
        private String previousStatus;
        private String evidence;
        private boolean reversalSuspect;

        private LedgerState(String status, String evidence, Integer chapter) {
            this.status = status;
            this.evidence = evidence;
            firstChapter = chapter;
            lastChapter = chapter;
            stateChapter = chapter;
        }

        private void mention(String newStatus, String newEvidence, Integer chapter, boolean deathReversalCheck) {
            lastChapter = chapter;
            // 稳定条目以最新提及为来源。已有变化轨迹时，保留发生变化那一章的引文。
            boolean changed = !status.equals(newStatus);
            if (previousStatus == null || changed) {
                stateChapter = chapter;
                evidence = newEvidence;
            }
            if (changed) {
                previousStatus = status;
                status = newStatus;
                reversalSuspect |= deathReversalCheck && isSuspiciousDeathReversal(previousStatus, status);
            }
        }
    }

    /** 死亡标记词表：上一状态命中即视为"曾死亡" */
    private static final List<String> DEATH_MARKERS =
            List.of("死亡", "陨落", "身亡", "毙命", "战死", "殒命", "尸");
    /** 明确复活描写词表：新状态命中则视为合法反转剧情，不标记存疑 */
    private static final List<String> RESURRECTION_MARKERS =
            List.of("复活", "还魂", "起死回生", "重生归来");

    /**
     * 死亡→复活反转存疑规则（事实变更规则表之一）：上一状态含死亡标记、新状态不含死亡标记
     * 且无明确复活描写 → 存疑（账本渲染强制人工确认标记）。有明确复活描写的合法反转不标记
     */
    static boolean isSuspiciousDeathReversal(String prevStatus, String newStatus) {
        if (StringUtils.isBlank(prevStatus) || StringUtils.isBlank(newStatus)) {
            return false;
        }
        boolean wasDead = DEATH_MARKERS.stream().anyMatch(prevStatus::contains);
        boolean stillDead = DEATH_MARKERS.stream().anyMatch(newStatus::contains);
        boolean explicitlyResurrected = RESURRECTION_MARKERS.stream().anyMatch(newStatus::contains);
        return wasDead && !stillDead && !explicitlyResurrected;
    }

    /**
     * as-of 事实快照：仅用 chapterNo 之前的摘要重建账本，把账本的时序语义显式成 API。
     * 逐章循环中审校与摘要比对天然消费 as-of(当前章-1) 状态（当章摘要尚未入账）；
     * 未来如需任意章号回溯（回忆章/多视角比对），复用此入口，无须独立事实存储——
     * 摘要列表本身就是时间线
     */
    public List<LedgerEntry> factsAsOf(List<ChapterSummaryEntity> summaries, int chapterNo,
                                       Function<ChapterSummaryEntity, List<ChapterSummaryEntity.StateEntry>> extractor) {
        List<ChapterSummaryEntity> truncated = summaries.stream()
                .filter(s -> s.getChapterNo() != null && s.getChapterNo() < chapterNo)
                .toList();
        return buildLedger(truncated, extractor);
    }

    /**
     * 状态变化轨迹后缀：仅最近一次真实状态变化才产生轨迹（同值重复更新不算变化）。
     * 供记忆前缀与审校账本基准共用——让"位置瞬移/死者复活/伤势无端消失"类跳变
     * 在渲染层显形，审校据此要求变化过程必须在正文中有描写
     */
    public static String trajectorySuffix(LedgerEntry entry) {
        if (entry.getPrevStatus() == null || entry.getPrevStatus().equals(entry.getStatus())) {
            return "";
        }
        return "（第" + entry.getStateChapterNo() + "章变化：" + entry.getPrevStatus()
                + " → " + entry.getStatus() + "）";
    }

    /**
     * 伏笔账：全部新埋伏笔减去已回收项，按埋设顺序
     */
    public List<String> buildPendingForeshadowing(List<ChapterSummaryEntity> summaries) {
        return buildPendingForeshadowDetailed(summaries).stream()
                .map(PendingForeshadow::content)
                .toList();
    }

    /**
     * 待回收伏笔登记清单：**逾期项优先占位**，其余按埋设章号新→旧填满，总量封顶 limit。
     * 供摘要登记使用——未填（冻结）条目保留在内，剧情自然触达时仍可逐字登记核销出账；
     * 全量清单随章节数线性膨胀，此处统一封顶。
     *
     * 只保留最新条目会使较早埋设的伏笔不可见，而摘要需沿用登记原文核销。
     * 为逾期项留位，使已自然兑现的旧线仍能被定位和关闭。
     *
     * 逾期 = 已过计划回收章（{@code scheduledPayoffChapter}），与"漏收伏笔数"指标同一口径——
     * 那个指标度量的问题，这里正是它的成因之一。
     */
    public List<String> buildForeshadowContextList(List<ChapterSummaryEntity> summaries, int limit) {
        return foreshadowContext(summaries, limit).stream().map(PendingForeshadow::content).toList();
    }

    /**
     * 带 **ID 前缀**的待回收清单：供**摘要模型**消费，格式 {@code [F7-2] 伏笔描述}。
     *
     * 与 {@link #buildForeshadowContextList} 的区别：那个返回纯文本描述（供文本匹配与既有 prompt
     * 路径使用，保持零改动），本方法额外附上机械层分配的稳定 ID，让模型能**回抄 ID** 而不是复述措辞。
     *
     * 排序口径与纯文本版一致（逾期项先占位、滞留最久靠前，再按最新填充），
     * 保证两个口径的清单在"哪些条目可见"上完全对齐——否则模型看得到的 ID 与实际账本对不上。
     * 无 ID 的老数据不带前缀，行为与纯文本版逐字相同。
     */
    public List<String> buildForeshadowContextListWithIds(List<ChapterSummaryEntity> summaries, int limit) {
        return foreshadowContext(summaries, limit).stream().map(ChapterMemoryService::renderWithId).toList();
    }

    public List<PendingForeshadow> foreshadowContext(List<ChapterSummaryEntity> summaries, int limit) {
        if (limit <= 0 || summaries == null || summaries.isEmpty()) return List.of();
        int latestNo = latestChapterNo(summaries);
        Comparator<ForeshadowReplay.Line> order = Comparator
                .comparing((ForeshadowReplay.Line line) -> !overdue(line, latestNo))
                .thenComparingInt(line -> overdue(line, latestNo)
                        ? line.planting().chapterNo() : -line.planting().chapterNo());
        return ForeshadowReplay.replay(summaries).lines().stream()
                .filter(ForeshadowReplay.Line::open).sorted(order).limit(limit)
                .map(line -> pending(line.planting())).toList();
    }

    private static boolean overdue(ForeshadowReplay.Line line, int latestNo) {
        return line.planting().countedForSpan() && line.overdueAt(latestNo);
    }

    /** 渲染为 {@code [F7-2] 描述}；无 ID 时退化为纯描述（老数据） */
    public static String renderWithId(PendingForeshadow pending) {
        return StringUtils.isBlank(pending.foreshadowId())
                ? pending.content()
                : "[" + pending.foreshadowId() + "] " + pending.content();
    }

    // ==================== 伏笔 ID 形态工具（委托唯一实现 {@link ForeshadowIds}） ====================
    //
    // 形态定义由 quality 包的 ForeshadowIds 统一维护，供多个消费端共用——
    // 本类的账本核销、ChapterSummaryService 的失配检测、ForeshadowSpanPolicy 的寿命/在途配对——
    // 三份实现稍有差异就会让"核销成功"与"仍在途"对同一条线给出相反结论。
    // 这里保留同名静态方法仅为兼容既有调用点，逻辑一律委托。

    /** 归一化 ID 形态：{@code [F7-2]} / {@code F7-2} / {@code （F7-2）} → {@code F7-2}；非 ID 返回 null */
    static String normalizeForeshadowIdForm(String value) {
        return ForeshadowIds.normalize(value);
    }

    /** 提取账本行的 ID 前缀（{@code [F7-2] 描述} → {@code F7-2}）；无前缀返回 null */
    static String extractForeshadowIdPrefix(String pendingLine) {
        return ForeshadowIds.extractPrefix(pendingLine);
    }

    /** 剥离账本行的 ID 前缀（{@code [F7-2] 描述} → {@code 描述}）；无前缀原样返回 */
    static String stripForeshadowIdPrefix(String pendingLine) {
        return ForeshadowIds.stripPrefix(pendingLine);
    }

    /**
     * 审校比对清单：登记清单剔除未填后的版本——未填已冻结、不再构成审校的回收义务，
     * 避免熔断条目被审校反复标记"未回收"造成 severity 回潮
     */
    public List<String> buildAuditForeshadowList(List<ChapterSummaryEntity> summaries) {
        return scoredForeshadows(summaries).stream()
                .filter(s -> s.tier() != ForeshadowPriorityService.Tier.BREAKER)
                .map(s -> s.item().content())
                .limit(FORESHADOW_CONTEXT_LIMIT)
                .toList();
    }

    /**
     * 阶段蓝图生成的伏笔输入：硬/软/未填三档逐条带分级标记（背景与新埋条目不构成阶段级编排压力）。
     * 未填保留在内——蓝图是阶段级编排者，冻结条目仅在能被剧情自然触达时可编排兑现，严禁为清账强行回收
     */
    public List<String> buildBlueprintForeshadowList(List<ChapterSummaryEntity> summaries) {
        var scored = scoredForeshadows(summaries);
        List<String> lines = new ArrayList<>();
        appendBlueprintTier(lines, scored, ForeshadowPriorityService.Tier.HARD, "【硬】");
        appendBlueprintTier(lines, scored, ForeshadowPriorityService.Tier.SOFT, "【软】");
        appendBlueprintTier(lines, scored, ForeshadowPriorityService.Tier.BREAKER, "【未填·冻结】");
        return lines.size() > BLUEPRINT_FORESHADOW_LIMIT ? lines.subList(0, BLUEPRINT_FORESHADOW_LIMIT) : lines;
    }

    private List<ForeshadowPriorityService.ScoredForeshadow> scoredForeshadows(List<ChapterSummaryEntity> summaries) {
        if (summaries == null || summaries.isEmpty()) return List.of();
        return priorityService.score(buildPendingForeshadowDetailed(summaries), latestChapterNo(summaries));
    }

    private static int latestChapterNo(List<ChapterSummaryEntity> summaries) {
        return summaries.stream().filter(Objects::nonNull).map(ChapterSummaryEntity::getChapterNo)
                .filter(Objects::nonNull).max(Integer::compareTo).orElse(0);
    }

    private void appendBlueprintTier(List<String> lines, List<ForeshadowPriorityService.ScoredForeshadow> scored,
                                     ForeshadowPriorityService.Tier tier, String tag) {
        for (ForeshadowPriorityService.ScoredForeshadow s : scored) {
            if (s.tier() != tier) {
                continue;
            }
            lines.add(tag + s.item().content() + "（第" + s.item().chapterNo() + "章埋）");
        }
    }

    /**
     * 长期未填伏笔清单（冻结档）：待回收伏笔打分后过滤熔断档（带埋设章号/重要度/原文引用），
     * 供阶段出口卷末清账裁决使用；latestNo 由调用方给定（阶段末章）
     */
    public List<ForeshadowPriorityService.ScoredForeshadow> buildBreakerForeshadows(List<ChapterSummaryEntity> summaries, int latestNo) {
        if (summaries == null || summaries.isEmpty()) {
            return List.of();
        }
        var candidates = ForeshadowReplay.through(summaries, null, latestNo).lines().stream()
                .filter(line -> line.open() && !line.parked())
                .map(line -> pending(line.planting())).toList();
        return priorityService.score(candidates, latestNo).stream()
                .filter(s -> s.tier() == ForeshadowPriorityService.Tier.BREAKER)
                .toList();
    }

    /** 待回收伏笔明细（包括在养项）：共享重放决定身份和状态，记忆层只负责渲染。 */
    public List<PendingForeshadow> buildPendingForeshadowDetailed(List<ChapterSummaryEntity> summaries) {
        return ForeshadowReplay.replay(summaries).lines().stream()
                .filter(ForeshadowReplay.Line::open)
                .map(line -> pending(line.planting())).toList();
    }

    private static PendingForeshadow pending(ForeshadowReplay.Planting planting) {
        return new PendingForeshadow(planting.chapterNo(), planting.content(), planting.excerpt(),
                planting.importance(), planting.foreshadowId());
    }

    /**
     * 截取正文结尾约 maxChars 字，起点对齐段落边界（避免半句开头）
     */
    public String tailByParagraph(String content, int maxChars) {
        if (StringUtils.isBlank(content)) {
            return null;
        }
        // 正文实体中的换行可能残留 JSON 转义形态，统一归一（与落盘处理一致）
        String normalized = content.replace("\\n", "\n").trim();
        if (normalized.length() <= maxChars) {
            return normalized;
        }
        String tail = normalized.substring(normalized.length() - maxChars);
        int firstBreak = tail.indexOf('\n');
        if (firstBreak >= 0 && firstBreak < tail.length() - 1) {
            tail = tail.substring(firstBreak + 1);
        }
        return tail.trim();
    }

    /** 统一判断历史摘要中是否存在可用的覆盖式状态快照（含降级后仅保留长期档案的快照，避免回退到陈旧三账本）。 */
    public static boolean hasStateSnapshot(List<ChapterSummaryEntity> summaries) {
        return latestFullSnapshotSummary(summaries, null) != null
                || latestDurableFactsSource(summaries, null) != null;
    }

    /**
     * 渲染卷方向锚节：仅保留当前卷标题/区间、卷主旨与当前弧目标，
     * 不再每章铺出本卷全部后续弧、整卷伏笔和“禁止提前消费后弧”统一禁令（完整卷结构只给阶段蓝图使用）。
     */
    private void renderVolumeDirection(StringBuilder sb, VolumeBlueprintEntity volume, StageBlueprintEntity blueprint) {
        if (volume == null) {
            return;
        }
        sb.append("\n【当前卷方向锚】第").append(volume.getVolumeNo()).append("卷《")
                .append(nullToBlank(volume.getTitle())).append("》（第")
                .append(volume.getStartChapter()).append("-").append(volume.getEndChapter()).append("章）\n");
        if (StringUtils.isNotBlank(volume.getThemeShift())) {
            sb.append("卷主旨：").append(volume.getThemeShift()).append("\n");
        }
        if (volume.getArcPlan() != null && !volume.getArcPlan().isEmpty()) {
            Integer currentArcNo = blueprint == null ? null : blueprint.getArcNo();
            for (VolumeBlueprintEntity.ArcPlan arc : volume.getArcPlan()) {
                if (arc == null || StringUtils.isBlank(arc.getOneLineGoal())) {
                    continue;
                }
                if (currentArcNo == null || Objects.equals(currentArcNo, arc.getArcNo())) {
                    sb.append("当前弧【").append(arc.getArcNo()).append("】：").append(arc.getOneLineGoal()).append("\n");
                    break;
                }
            }
        }
    }

    /**
     * 始终保留同一份精简阶段方向（不再因某章有/无附近预排而突然隐藏或恢复全部阶段任务，
     * 避免预排结束时规划输入结构突变）。附近预排只作补充，不取代阶段目标与任务。
     */
    public static StageBlueprintEntity chapterDirection(StageBlueprintEntity stage, int chapter) {
        if (stage == null) {
            return null;
        }
        var direction = StageBlueprintEntity.builder()
                .stageNo(stage.getStageNo())
                .arcNo(stage.getArcNo())
                .startChapter(stage.getStartChapter())
                .endChapter(stage.getEndChapter())
                .stageGoal(stage.getStageGoal())
                .tasks(stage.getTasks());
        if (stage.getCarriedTasks() != null) {
            direction.carriedTasks(stage.getCarriedTasks().stream().filter(java.util.Objects::nonNull)
                    .map(t -> new StageBlueprintEntity.CarriedTaskEntity(t.getContent(), t.getStatus(), null)).toList());
        }
        return direction.build();
    }

    /**
     * 渲染阶段蓝图节：滚动大纲的方向锚定（仅当前版入前缀，历史链只落盘供审计）。
     * 里程碑任务明确"方向语境"定位——规划层按剧情自然推进，严禁为凑任务注水
     *
     * 结转任务裁剪：①已完成/放弃的结转不再渲染——它们没有可执行动作
     * （已完成项的事实由三账本承载，放弃裁决属规划层）；②"进行中"条目封顶
     * {@link #MAX_BLUEPRINT_CARRIED_TASKS} 条；③note 截断到 {@link #MAX_CARRIED_NOTE_CHARS}。
     * 规划/核验层的审计说明不应扩大写手前缀；只渲染可执行缺口。
     * 这与 {@link #renderForeshadowing} 的"写手视图无元信息"是同一条纪律。
     */
    private void renderStageBlueprint(StringBuilder sb, StageBlueprintEntity blueprint) {
        if (blueprint == null) {
            return;
        }
        sb.append("\n【阶段蓝图】第").append(blueprint.getStageNo()).append("阶段（第")
                .append(blueprint.getStartChapter()).append("-").append(blueprint.getEndChapter()).append("章）\n");
        if (StringUtils.isNotBlank(blueprint.getStageGoal())) {
            sb.append("阶段目标：").append(blueprint.getStageGoal()).append("\n");
        }
        if (blueprint.getTasks() != null && !blueprint.getTasks().isEmpty()) {
            sb.append("阶段任务（里程碑，按剧情自然推进，无需每章推进，严禁为凑任务注水）：\n");
            for (String task : blueprint.getTasks()) {
                sb.append("- ").append(task).append("\n");
            }
        }
        if (blueprint.getCarriedTasks() != null && !blueprint.getCarriedTasks().isEmpty()) {
            List<StageBlueprintEntity.CarriedTaskEntity> carried = new ArrayList<>();
            for (StageBlueprintEntity.CarriedTaskEntity task : blueprint.getCarriedTasks()) {
                if (task == null || StringUtils.isBlank(task.getContent())) {
                    continue;
                }
                // status 为空的老数据保守保留（无法判定已完成/放弃）
                if (StringUtils.isNotBlank(task.getStatus()) && !"进行中".equals(task.getStatus().trim())) {
                    continue;
                }
                carried.add(task);
            }
            if (!carried.isEmpty()) {
                sb.append("上一阶段遗留（旧规划，须核对实写进度）：\n");
                carried.stream().limit(MAX_BLUEPRINT_CARRIED_TASKS).forEach(task -> {
                    sb.append("- ").append(task.getContent()).append("（")
                            .append(nullToBlank(task.getStatus()).trim());
                    if (StringUtils.isNotBlank(task.getNote())) {
                        String note = task.getNote().trim();
                        sb.append("，").append(note.length() > MAX_CARRIED_NOTE_CHARS
                                ? note.substring(0, MAX_CARRIED_NOTE_CHARS) + "…" : note);
                    }
                    sb.append("）\n");
                });
            }
        }
    }

    /**
     * 渲染伏笔账节：按动态权重分级——
     * 新埋区（上一章刚埋，始终带原文保衔接）→ 硬区（优先承接）→ 软区（推荐顺手回收）
     * → 内容行池（硬/软溢出+背景，共用封顶）→ 未填计数（冻结）。回收决策归规划层按剧情相关性安排，
     * 写手仅在自然触及时兑现——为清账强行回收会导致章节注水
     *
     * 写手视图无元信息：章号、滞留和评估指令只属于规划层视图，
     * 不能被抄入正文或误当作立即回收的行动授权。
     */
    private void renderForeshadowing(StringBuilder sb, List<ChapterSummaryEntity> ordered) {
        List<PendingForeshadow> pending = buildPendingForeshadowDetailed(ordered);
        sb.append("\n【伏笔账·待回收】\n");
        if (pending.isEmpty()) {
            sb.append("（暂无）\n");
            return;
        }
        int latestNo = ordered.get(ordered.size() - 1).getChapterNo() == null
                ? 0 : ordered.get(ordered.size() - 1).getChapterNo();
        List<ForeshadowPriorityService.ScoredForeshadow> scored = priorityService.score(pending, latestNo);

        List<ForeshadowPriorityService.ScoredForeshadow> fresh = new ArrayList<>();
        List<ForeshadowPriorityService.ScoredForeshadow> hard = new ArrayList<>();
        List<ForeshadowPriorityService.ScoredForeshadow> soft = new ArrayList<>();
        List<ForeshadowPriorityService.ScoredForeshadow> background = new ArrayList<>();
        int breaker = 0;
        for (ForeshadowPriorityService.ScoredForeshadow s : scored) {
            switch (s.tier()) {
                case HARD -> hard.add(s);
                case SOFT -> soft.add(s);
                case BREAKER -> breaker++;
                case BACKGROUND -> {
                    // 上一章刚埋的条目进入新埋区（分数必然低于软阈值，不会与硬/软重复）
                    if (s.item().chapterNo() == latestNo) {
                        fresh.add(s);
                    } else {
                        background.add(s);
                    }
                }
            }
        }

        int freshShown = Math.min(MAX_FRESH_LINES, fresh.size());
        for (int i = 0; i < freshShown; i++) {
            appendForeshadowLine(sb, fresh.get(i), true, "（上章新埋）", null);
        }
        for (int i = freshShown; i < fresh.size(); i++) {
            appendForeshadowLine(sb, fresh.get(i), false, "（上章新埋）", null);
        }

        int hardShown = Math.min(MAX_HARD_LINES, hard.size());
        for (int i = 0; i < hardShown; i++) {
            ForeshadowPriorityService.ScoredForeshadow s = hard.get(i);
            appendForeshadowLine(sb, s, true, "（待回应线索）", null);
        }

        int softShown = Math.min(MAX_SOFT_LINES, soft.size());
        for (int i = 0; i < softShown; i++) {
            ForeshadowPriorityService.ScoredForeshadow s = soft.get(i);
            appendForeshadowLine(sb, s, true, "（待回应线索）", null);
        }

        // 超限的溢出条目回落到内容行池（保持可见，仅省去原文与说明），与背景共用一个封顶
        List<ForeshadowPriorityService.ScoredForeshadow> contentLines = new ArrayList<>();
        for (int i = hardShown; i < hard.size(); i++) {
            contentLines.add(hard.get(i));
        }
        for (int i = softShown; i < soft.size(); i++) {
            contentLines.add(soft.get(i));
        }
        contentLines.addAll(background);

        int bgShown = Math.min(MAX_FORESHADOW_BACKGROUND_LINES, contentLines.size());
        for (int i = 0; i < bgShown; i++) {
            appendForeshadowLine(sb, contentLines.get(i), false, "（更早埋设）", null);
        }
        int bgSunk = contentLines.size() - bgShown;
        if (bgSunk > 0) {
            sb.append("- 另有 ").append(bgSunk).append(" 条较早线索未逐条展开\n");
        }
        if (breaker > 0) {
            sb.append("- 另有 ").append(breaker).append(" 条长期未触及的旧线索已暂存\n");
        }
        sb.append("（以上为尚未回答的旧线索，仅在与当前情节自然相关时顺势承接，不要求清账或逐条回应）\n");
        log.info("第{}章伏笔分级: 新埋{} 硬{} 软{} 背景{} 未填{}",
                latestNo, fresh.size(), hard.size(), soft.size(), background.size(), breaker);
    }

    /**
     * 单条伏笔渲染：content 必带，prefix 携带分级与埋设章号，note 为分级语义说明；
     * excerpt 仅新埋/硬/软区携带
     */
    private void appendForeshadowLine(StringBuilder sb, ForeshadowPriorityService.ScoredForeshadow s,
                                      boolean withExcerpt, String prefix, String note) {
        sb.append("- ").append(prefix).append(s.item().content());
        if (note != null) {
            sb.append("（").append(note).append("）");
        }
        sb.append("\n");
        if (withExcerpt && StringUtils.isNotBlank(s.item().excerpt())) {
            sb.append("  原文引用：").append(s.item().excerpt()).append("\n");
        }
    }

    /**
     * 渲染质量债节：只回灌最近 1~2 章的未修复债、最多 5 条，防前缀膨胀。
     * 槽位优先给 BLOCKING，剩余才给降档的 MINOR（见方法内说明）。
     */
    private void renderQualityDebts(StringBuilder sb, List<QualityDebtEntity> debts) {
        if (debts == null || debts.isEmpty()) {
            return;
        }
        List<QualityDebtEntity> unresolved = debts.stream()
                .filter(d -> d.getChapterNo() != null && !d.isResolved())
                .sorted(Comparator.comparing(QualityDebtEntity::getChapterNo).reversed())
                .toList();
        if (unresolved.isEmpty()) {
            return;
        }
        int boundary = unresolved.stream()
                .map(QualityDebtEntity::getChapterNo)
                .distinct()
                .limit(MAX_DEBT_CHAPTERS)
                .min(Integer::compareTo)
                .orElse(Integer.MIN_VALUE);

        StringBuilder body = new StringBuilder();
        int count = 0;
        // 槽位分配：BLOCKING 先占满，再填降档的 MINOR 提示（严重度分层须在消费端也生效）。
        // 前缀只回灌 MAX_DEBT_ISSUES 条，若按章节顺序混排，机械文风 MINOR 会把真硬伤挤出前缀——
        // 那正是「降档改革」最容易踩的意外副作用
        for (boolean blockingPass : new boolean[]{true, false}) {
            for (QualityDebtEntity debt : unresolved) {
                if (debt.getChapterNo() < boundary || count >= MAX_DEBT_ISSUES) {
                    break;
                }
                if (debt.getIssues() == null) {
                    continue;
                }
                for (ChapterIssueEntity issue : debt.getIssues()) {
                    if (count >= MAX_DEBT_ISSUES) {
                        break;
                    }
                    if ("BLOCKING".equalsIgnoreCase(issue.getSeverity()) != blockingPass) {
                        continue;
                    }
                    body.append("- 第").append(debt.getChapterNo()).append("章");
                    if (StringUtils.isNotBlank(issue.getDimension())) {
                        body.append("【").append(issue.getDimension()).append("】");
                    }
                    body.append(nullToBlank(issue.getDescription()));
                    if (StringUtils.isNotBlank(issue.getSuggestion())) {
                        body.append("（建议：").append(issue.getSuggestion()).append("）");
                    }
                    body.append("\n");
                    count++;
                }
            }
        }
        if (count > 0) {
            sb.append("\n【上章质量债】以下问题审校已确认，本章写作避免同类问题：\n").append(body);
        }
    }

    /**
     * 渲染单个账本节：活跃窗口内的条目逐条列出，沉寂条目并入沉淀名单只留名字。
     * deathReversalCheck 启用时（角色账本），死亡→非死亡反转条目渲染存疑标记与证据引用
     */
    /**
     * 是否只被提到过一次：{@code buildLedger} 合并时 lastChapterNo **每次提及都会刷新**（不限于状态变化），
     * 因此"首现章 == 最近提及章"等价于该条目全篇只在一章里出现过。
     * 空值视为"无法判定"，按"曾多次出现"处理（宁可多渲染，不可误降级）。
     */
    private static boolean mentionedOnce(LedgerEntry entry, int latestNo) {
        return entry.getFirstChapterNo() != null
                && entry.getFirstChapterNo().equals(entry.getLastChapterNo())
                && entry.getLastChapterNo() < latestNo;
    }

    private void appendLedger(StringBuilder sb, String title, List<LedgerEntry> entries, int latestNo) {
        if (entries.isEmpty()) {
            return;
        }
        int activeFrom = latestNo - ACTIVE_WINDOW + 1;
        List<LedgerEntry> active = new ArrayList<>();
        List<LedgerEntry> dormant = new ArrayList<>();
        for (LedgerEntry entry : entries) {
            if (entry.getLastChapterNo() != null && entry.getLastChapterNo() >= activeFrom) {
                active.add(entry);
            } else {
                dormant.add(entry);
            }
        }
        sb.append("\n【").append(title).append("】\n");
        // 只出现一次的条目只列名、不带状态。
        // 判定依据：合并时 lastChapterNo **每次提及都会刷新**（见 buildLedger），
        // 故"首现章 == 最近提及章" ⟺ 只出现过一次。
        // 一次性条目只留名可控制预算；条目再次被引用后恢复完整状态。
        // 保留名词仍能避免后续生成冲突的同名物。
        // **该降级是自愈的**：条目一旦被再次提及，lastChapterNo 即刷新、与首现章不再相等，
        // 下一章自动恢复完整状态渲染——所以"先一次性登场、后变成关键物"的条目不会永久丢失状态，
        // 这也是本规则可以放心使用的前提。
        List<LedgerEntry> oneOff = new ArrayList<>();
        List<LedgerEntry> recurring = new ArrayList<>();
        for (LedgerEntry entry : active) {
            if (mentionedOnce(entry, latestNo)) {
                oneOff.add(entry);
            } else {
                recurring.add(entry);
            }
        }
        for (LedgerEntry entry : recurring) {
            String trajectory = trajectorySuffix(entry);
            String status = entry.isReversalSuspect()
                    ? "【复活存疑·待人工确认】" + nullToBlank(entry.getStatus()) : nullToBlank(entry.getStatus());
            sb.append("- ").append(entry.getName())
                    .append("（第").append(entry.getFirstChapterNo()).append("章登场）：")
                    .append(status)
                    .append(trajectory);
            // 来源章追溯：变化条目的章号已在轨迹后缀中，稳定条目在此标明状态出自哪一章
            if (trajectory.isEmpty() && entry.getStateChapterNo() != null) {
                sb.append("（来源：第").append(entry.getStateChapterNo()).append("章）");
            }
            // 存疑条目附证据原文供人工核对（正常条目不渲染，控制前缀体积）
            if (entry.isReversalSuspect() && StringUtils.isNotBlank(entry.getEvidence())) {
                sb.append("〔证据：").append(entry.getEvidence()).append("〕");
            }
            sb.append("\n");
        }
        if (!oneOff.isEmpty()) {
            // 与沉寂名单同为"降级展示"，但语义不同：沉寂是"很久没动"，这里是"只动过一次"
            sb.append("- 仅出现过一次的条目（低相关，仅列名）：");
            for (LedgerEntry entry : oneOff) {
                sb.append(entry.getName()).append(" ");
            }
            sb.append("\n");
        }
        if (!dormant.isEmpty()) {
            // 沉寂名单封顶：按最近更新章号取前 N 个，其余封存——防百章后名单线性膨胀成纯噪声
            List<LedgerEntry> listed = dormant.stream()
                    .sorted(Comparator.comparing(LedgerEntry::getLastChapterNo,
                            Comparator.nullsLast(Comparator.reverseOrder())))
                    .limit(MAX_DORMANT_NAMES)
                    .toList();
            sb.append("- 早期沉寂条目：");
            for (LedgerEntry entry : listed) {
                sb.append(entry.getName()).append("(第").append(entry.getFirstChapterNo()).append("章) ");
            }
            int sealed = dormant.size() - listed.size();
            if (sealed > 0) {
                sb.append("…（另有 ").append(sealed).append(" 个更早条目已封存，复现时依前情摘要）");
            }
            sb.append("——如需再次登场，遵循其此前设定，状态按剧情合理推进\n");
        }
    }

    private List<ChapterSummaryEntity> ordered(List<ChapterSummaryEntity> summaries) {
        List<ChapterSummaryEntity> ordered = new ArrayList<>(summaries);
        ordered.sort(Comparator.comparing(ChapterSummaryEntity::getChapterNo));
        return ordered;
    }

    /**
     * 明确的未记录占位可附说明，也能是“境界未知”“本章未提及境界”这类复合形态；
     * 不能用含有“未知”的任意字符串覆盖真实境界。
     */
    private static final java.util.regex.Pattern UNKNOWN_REALM = java.util.regex.Pattern.compile(
            "(?i)^(?:(?:主角)?(?:当前)?(?:真实)?(?:境界|cultivation\\s*realm)\\s*[：:]?\\s*)?"
                    + "(?:本章|该章|此章)?(?:正文)?(?:未|没有|未予|未作)?(?:提及|说明|明示|记录|交代|给出|明确)"
                    + "(?:到|过)?(?:主角)?(?:的)?(?:当前)?(?:真实)?(?:境界|修为)?"
                    + "(?:\\s*[（(][^）)]*[）)])?[。.!！]?"
                    + "|^(?:(?:主角)?(?:当前)?(?:真实)?的?(?:境界|修为)\\s*[：:]?\\s*)?"
                    + "(?:未知|未明|未提及|未说明|未明示|未记录|不详|不明确|不清楚|unknown|unspecified|not\\s+(?:mentioned|specified)|n/?a|null)"
                    + "(?:\\s*[（(][^）)]*[）)])?[。.!！]?$"
    );

    /** 主角境界沿最近确认值继承；缺省和未知不表示境界变化。 */
    private static final java.util.regex.Pattern NO_REALM_SYSTEM = java.util.regex.Pattern.compile(
            "(?:^|[，。；：、,;:\\s])(?:本书|本作|世界观|设定中)?(?:设定)?(?:明确)?(?:无|没有|不存在|不设|不设置|不采用)"
                    + "(?:设定)?(?:任何|明确的)?(?:升级|修炼|境界|等级)(?:体系|系统)");

    private static boolean excludesRealmSystem(String setting) {
        return setting != null && NO_REALM_SYSTEM.matcher(setting).find();
    }

    public static String confirmedRealm(String value) {
        String realm = StringUtils.trimToNull(value);
        return realm == null || "无".equals(realm) || UNKNOWN_REALM.matcher(realm).matches() ? null : realm;
    }

    private String latestCultivationRealm(List<ChapterSummaryEntity> ordered) {
        for (int i = ordered.size() - 1; i >= 0; i--) {
            String raw = ordered.get(i).getCultivationRealm();
            if ("无".equals(StringUtils.trim(raw))) return null;
            String realm = confirmedRealm(raw);
            if (realm != null) return realm;
        }
        return null;
    }

    private String nullToBlank(String value) {
        return value == null ? "" : value;
    }

}
