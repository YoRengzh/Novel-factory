package cn.novel.yonren.domain.novel.service.armory;

import cn.novel.yonren.domain.novel.service.armory.memory.ConsistencyIndexService;
import cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeEvidenceRange;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.aggregate.StoryGenerateResultAggregate;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowSettlementEntity;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.valobj.work.PlanningMode;
import cn.novel.yonren.domain.novel.service.armory.authoring.StoryAuthoringContext;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.edit.ChapterEditService;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowScheduleService;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowReplay;
import cn.novel.yonren.domain.novel.service.job.GenerationJob;
import cn.novel.yonren.types.enums.ResponseCode;
import cn.novel.yonren.types.exception.AppException;
import cn.novel.yonren.types.utils.StoryBibleParser;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;

/**
 * 故事生成领域服务：装配入参并执行规则树。
 * 续写感知收敛在此：目录解析/记忆预载/编号偏移/上章结尾全部就绪后塞入 DynamicContext，
 * 树内节点只消费预载结果，不感知 resumeStoryDir 概念
 */
@Service
@Slf4j
public class StoryGenerateService {

    @Resource
    private DefaultArmoryFactory armoryFactory;

    @Resource
    private IStoryRepository storyRepository;

    @Resource
    private ChapterMemoryService chapterMemoryService;

    @Resource
    private ConsistencyIndexService consistencyIndexService;

    @Resource
    private ChapterEditService chapterEditService;

    @Resource
    private ForeshadowScheduleService foreshadowScheduleService;

    @Resource
    private StoryProperties storyProperties;

    public StoryGenerateResultAggregate generate(ArmoryCommandEntity command) throws Exception {
        return generate(command, null);
    }

    /**
     * DTO 门面：同步调试端点的入口——装配在服务内完成
     * （未显式传 storyVO 时用 yml 默认补齐），trigger 层只拿 DTO。
     */
    public cn.novel.yonren.api.dto.StoryGenerateResponseDTO generateDto(
            cn.novel.yonren.api.dto.StoryGenerateRequestDTO request) throws Exception {
        StoryGenerateResultAggregate result = generate(StoryCommandAssembler.toCommand(request, storyProperties));
        cn.novel.yonren.api.dto.StoryGenerateResponseDTO response = new cn.novel.yonren.api.dto.StoryGenerateResponseDTO();
        response.setChapterPlan(result.getChapterPlanAggregate());
        response.setUsedPromptMap(result.getUsedPromptMap());
        response.setStoryDirName(result.getStoryDirName());
        return response;
    }

    /**
     * 异步作业入口：job 非空时注入 DynamicContext，节点树借其做取消检查/进度上报/run 目录合并；
     * 同步调试路径传 null，行为与历史完全一致
     */
    public StoryGenerateResultAggregate generate(ArmoryCommandEntity command, GenerationJob job) throws Exception {
        return generate(command, job, newDynamicContext(job));
    }

    /**
     * 复用外部持有的 DynamicContext 执行规则树。
     *
     * 注意：本重载**不重复**执行续写预载与完结上限收敛——这两步已在首次进入时作用于同一上下文，
     * 重跑会重复预载记忆并可能因目录已建而改变语义
     */
    public StoryGenerateResultAggregate generate(ArmoryCommandEntity command, GenerationJob job,
                                                 DefaultArmoryFactory.DynamicContext dynamicContext) throws Exception {
        if (storyProperties != null && storyProperties.getCausality() != null) {
            var cfg = storyProperties.getCausality();
            log.info("创作配置 strategy={}, rolling={}, narrative={}, planMode={}, actionDependencyMode={}, effectiveActionDependencyMode={}, auditMode={}",
                    storyProperties.getPlan().getStrategy(), storyProperties.getPlan().isRollingSingleChapter(),
                    storyProperties.getNarrative().getMode(), cfg.getPlanMode(), cfg.getActionDependencyMode(),
                    cfg.effectiveActionDependencyMode(), cfg.getAuditMode());
            storyProperties.validatePlanning();
        }
        // storyVO 的默认配置装配已上移至 trigger 层
        // 续写：解析原目录（缺失硬失败）并预载记忆，规划与正文由此无缝承接；首发：跳过
        if (StringUtils.isNotBlank(command.getResumeStoryDir())) {
            preloadResumeContext(command, command.getResumeStoryDir(), dynamicContext);
        }
        if (StringUtils.isBlank(dynamicContext.getPlanningMode())) {
            String requested = command.getPlanningMode();
            PlanningMode mode = StringUtils.isNotBlank(requested) ? PlanningMode.normalize(requested)
                    : storyProperties.newBookPlanningMode();
            dynamicContext.setPlanningMode(mode.name());
        }
        // 全书总章数上限（完结保护）：超出/已达上限则截断或拒绝
        enforceChapterLimit(command, dynamicContext);
        // 导演通道：作者创作要点带入上下文，供三个规划 prompt 注入
        dynamicContext.setCreativeNotes(command.getCreativeNotes());
        return armoryFactory.armoryStrategyHandler().apply(command, dynamicContext);
    }

    /** 新建动态上下文并注入作业载体（同步调试路径 job 为 null） */
    public DefaultArmoryFactory.DynamicContext newDynamicContext(GenerationJob job) {
        DefaultArmoryFactory.DynamicContext dynamicContext = new DefaultArmoryFactory.DynamicContext();
        dynamicContext.setJob(job);
        return dynamicContext;
    }

    private void enforceChapterLimit(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext) throws Exception {
        String completion = PlanningMode.isMiniArc(dynamicContext.getPlanningMode())
                ? ChapterSummaryEntity.completionOf(dynamicContext.getChapterSummaries())
                : cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity.completionOf(dynamicContext.getStageBlueprints());
        if (completion != null) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(), "全书状态 " + completion + "，不能直接继续生成章节");
        }
        Integer effective = resolveEffectiveMax(command, dynamicContext);
        dynamicContext.setMaxChapterCount(effective);
        if (effective == null) {
            return;
        }
        int offset = dynamicContext.getChapterOffset();
        StoryContextEntity ctx = command.getStoryContextEntity();
        int chapterCount = ctx == null || ctx.getChapterCount() == null ? 0 : ctx.getChapterCount();
        if (offset >= effective) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(),
                    "故事已达总章数上限 " + effective + " 章（当前已 " + offset + " 章），不可继续生成，是否完结以终审为准。");
        }
        int allowed = Math.min(chapterCount, effective - offset);
        if (allowed < chapterCount) {
            log.info("总章数上限 {}，本批请求 {} 章，截断为 {} 章（已生成 {} 章）", effective, chapterCount, allowed, offset);
            // 契约性截断（见 DynamicContext 字段不变式表）：下游规划 prompt/worker 的批次章数
            // 都从 storyContextEntity.chapterCount 读取，原地改写是完结保护的落地方式，非脏写
            ctx.setChapterCount(allowed);
        }
    }


    private Integer resolveEffectiveMax(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext dynamicContext) throws Exception {
        // 只有"请求里显式给出"的上限才有资格参与 min 比较
        Integer requestedMax = command.getMaxChapterCount() != null && command.getMaxChapterCount() > 0
                ? command.getMaxChapterCount() : null;
        Integer configuredMax = configuredMax();

        boolean firstGeneration = dynamicContext.getStoryDir() == null;
        if (firstGeneration) {
            // 首发：目录由树内创建，正文生成前的检查点固化上限与小幕模式。
            return requestedMax != null ? requestedMax : configuredMax;
        }

        IStoryRepository.StoryMeta persisted = storyRepository.readStoryMeta(dynamicContext.getStoryDir());
        if (persisted != null) {
            int cap = persisted.maxChapterCount();
            // 0/负数 = 未固化（手工改过的 story-meta、旧格式或半截写入）：不能当成真实上限，
            // 否则 enforceChapterLimit 会以“已达总章数上限 0 章，已完结”永久拒写续写
            if (cap <= 0) {
                log.debug("story-meta 未固化完结上限（{}），按请求值或 yml 兜底", cap);
                Integer established = requestedMax != null ? requestedMax : configuredMax;
                if (established != null) {
                    storyRepository.writeStoryMeta(dynamicContext.getStoryDir(),
                            new IStoryRepository.StoryMeta(established, persisted.planningMode()));
                }
                return established;
            }
            if (requestedMax != null && requestedMax < cap) {
                log.info("请求完结上限 {} 低于本书已固化上限 {}，本批按 {} 执行（固化值不可下调其语义不退让）", requestedMax, cap, requestedMax);
                return requestedMax;
            }
            if (requestedMax != null && requestedMax > cap) {
                log.warn("请求完结上限 {} 高于本书已固化上限 {}，按 {} 执行，不再接受提高上限", requestedMax, cap, cap);
            }
            return cap;
        }

        // 老故事首次接入完结保护：以请求值优先、否则 yml 兜底确立并固化
        Integer established = requestedMax != null ? requestedMax : configuredMax;
        if (established != null) {
            storyRepository.writeStoryMeta(dynamicContext.getStoryDir(),
                    new IStoryRepository.StoryMeta(established, dynamicContext.getPlanningMode()));
        }
        return established;
    }

    /** yml 的全局默认完结上限（仅当完结保护开启且值 > 0 时有效），无则 null */
    private Integer configuredMax() {
        if (storyProperties == null || storyProperties.getConstraints() == null
                || !Boolean.TRUE.equals(storyProperties.getConstraints().getEnforceChapterLimit())) {
            return null;
        }
        Integer configured = storyProperties.getConstraints().getMaxChapterCount();
        return configured != null && configured > 0 ? configured : null;
    }

    private void preloadResumeContext(ArmoryCommandEntity command, String resumeStoryDir, DefaultArmoryFactory.DynamicContext dynamicContext) throws Exception {
        // 目录不存在直接硬失败：绝不在错误目录上重起炉灶
        Path storyDir = storyRepository.resolveStoryDirectory(resumeStoryDir);
        dynamicContext.setStoryDir(storyDir);
        String bible = storyRepository.readStoryBible(storyDir);
        // 生成入口也必须拒绝歧义，不能把重复字段当作老数据缺失后继续生成。
        StoryBibleParser.ParseResult parsed = StoryBibleParser.parseDiagnostic(bible);
        if (parsed.hasAmbiguities()) {
            throw new AppException(ResponseCode.ILLEGAL_PARAMETER.getCode(),
                    "STORY_BIBLE_AMBIGUOUS: 设定字段边界存在歧义 " + parsed.diagnostics());
        }
        StoryBibleParser.Snapshot settings = parsed.snapshot();
        StoryCommandAssembler.restoreStoryFeatures(command.getStoryVO(), settings);
        restoreCharacterProfiles(command, settings);

        storyRepository.recoverChapterCommit(storyDir);
        storyRepository.recoverStoryAuthoringCommit(storyDir);
        StoryAuthoringContext.prepare(command.getStoryContextEntity(), storyRepository, storyDir, null);
        List<ChapterSummaryEntity> history = storyRepository.readChapterSummaries(storyDir);
        validateResumeLockStep(resumeStoryDir, history, storyRepository.readChapterNumbers(storyDir));
        // 早期无上限小幕书首批中断后可能仅有已提交幕末记录。只修复缺模式且有明确落盘证据的书。
        var persistedMeta = storyRepository.readStoryMeta(storyDir);
        String storedMode = persistedMeta == null ? null : persistedMeta.planningMode();
        if (StringUtils.isBlank(storedMode) && history.stream()
                .anyMatch(ch -> ch.getChapterNo() != null && ch.getArcReview() != null && ch.getArcReview().getStartChapter() != null
                        && ch.getArcReview().getStartChapter() > 0 && ch.getArcReview().getStartChapter() <= ch.getChapterNo())) {
            storedMode = PlanningMode.MINI_ARC.name();
            storyRepository.writeStoryMeta(storyDir, new IStoryRepository.StoryMeta(
                    persistedMeta == null ? 0 : persistedMeta.maxChapterCount(), storedMode));
            log.info("从已提交小幕记录恢复书籍规划模式：{}", resumeStoryDir);
        }
        PlanningMode persistedMode = PlanningMode.normalize(storedMode);
        dynamicContext.setPlanningMode(persistedMode.name());
        boolean miniArc = persistedMode == PlanningMode.MINI_ARC;
        var pending = storyRepository.readPendingChapterEdit(storyDir);
        if (pending != null) {
            String worldId = command.getStoryContextEntity() == null
                    ? settings.worldId() : command.getStoryContextEntity().getWorldId();
            chapterEditService.reflowPending(storyDir, pending, history, command.getStoryVO(), worldId);
            history = storyRepository.readChapterSummaries(storyDir);
        }
        // 旧索引可能把人物说法降维成硬数值。续写按已提交摘要的当前权限重新投影。
        dynamicContext.setConsistencyIndex(consistencyIndexService.rebuild(history, command.getStoryVO()));
        var loadedStyleStat = storyRepository.readStyleStat(storyDir);
        if (loadedStyleStat == null) {
            loadedStyleStat = new cn.novel.yonren.domain.novel.model.entity.StyleStatEntity();
        }
        if (cn.novel.yonren.domain.novel.service.armory.memory.StyleStatService.syncBoundaryWindow(
                loadedStyleStat, storyRepository, storyDir, history, null)) {
            try {
                storyRepository.writeStyleStat(storyDir, loadedStyleStat);
            } catch (Exception e) {
                log.warn("续写重建首尾查重窗口后写回 style-stats 失败（保留内存快照）：{}", e.getMessage());
            }
        }
        dynamicContext.setStyleStat(loadedStyleStat);
        dynamicContext.setQualityDebts(new ArrayList<>(storyRepository.readQualityDebts(storyDir)));
        if (miniArc) {
            // 小幕书不生成也不读回旧卷/阶段蓝图、旧排期与结算。
            dynamicContext.setStageBlueprints(new ArrayList<>());
            dynamicContext.setVolumes(new ArrayList<>());
            dynamicContext.setForeshadowSettlements(new ArrayList<>());
            dynamicContext.setForeshadowSchedules(new ArrayList<>());
        } else {
            dynamicContext.setStageBlueprints(new ArrayList<>(storyRepository.readStageBlueprints(storyDir)));
            dynamicContext.setVolumes(new ArrayList<>(storyRepository.readVolumes(storyDir)));

            var schedules = new ArrayList<>(storyRepository.readForeshadowSchedule(storyDir));
            // 读取恢复后的正式排期；历史 PAID 由重放视图解释，不回填旧摘要的正文裁决。
            List<ForeshadowSettlementEntity> settlements = new ArrayList<>(storyRepository.readForeshadowSettlements(storyDir));
            // 阶段文件可能在上次中断前先于排期落盘，按出口顺序补齐，仅更新本批内存。
            var stagesByEnd = new TreeMap<Integer, ForeshadowSettlementEntity>();
            for (var settlement : settlements) {
                if (settlement.getStageEndChapter() != null && settlement.getStageEndChapter() > 0
                        && settlement.getStageEndChapter() <= history.size()) {
                    stagesByEnd.put(settlement.getStageEndChapter(), settlement);
                }
            }
            stagesByEnd.forEach((no, settlement) -> foreshadowScheduleService.applySettlementOutcomes(
                    schedules, settlement.getDecisions(), no));
            ForeshadowReplay.restoreClosures(history, schedules, settlements);
            dynamicContext.setForeshadowSettlements(settlements);
            dynamicContext.setForeshadowSchedules(schedules);
            NarrativeEvidenceRange.invalidateStale(dynamicContext.getStageBlueprints(), dynamicContext.getVolumes(), history);
        }
        dynamicContext.setChapterSummaries(new ArrayList<>(history));
        int chapterOffset = history.stream()
                .mapToInt(s -> s.getChapterNo() == null ? 0 : s.getChapterNo())
                .max().orElse(0);
        dynamicContext.setChapterOffset(chapterOffset);

        // 上一章结尾原文：规划 prompt 与跨批首章正文共用（衔接硬性要求）
        String latestContent = storyRepository.readLatestChapterContent(storyDir);
        dynamicContext.setPrevChapterTail(chapterMemoryService.tailByParagraph(
                latestContent, ChapterMemoryService.DEFAULT_PREV_TAIL_LENGTH));

        // 历史末章的一致性偏差警示，随记忆前缀回灌
        history.stream()
                .filter(s -> s.getChapterNo() != null)
                .max(Comparator.comparing(ChapterSummaryEntity::getChapterNo))
                .ifPresent(latest -> dynamicContext.setPendingConflicts(latest.getContinuityConflicts()));

        log.info("续写模式：目录 {}（原目录追加），历史 {} 章，新章从 {} 开始",
                resumeStoryDir, history.size(), chapterOffset + 1);
    }

    /**
     * 续写时从 bible **强制回填**人物档案。
     *
     * 为什么必须由后端回填、而不是依赖前端把该字段原样带回来：漏带不会报错，只会表现为
     * "人物代词与既定事实悄悄消失"——而它正是防代词/班级写错的那道锚。
     * bible 没有这一行（老故事）时不动作，保持既有行为。
     */
    private void restoreCharacterProfiles(ArmoryCommandEntity command, StoryBibleParser.Snapshot settings) {
        if (command == null || command.getStoryContextEntity() == null || settings == null) {
            return;
        }
        String profiles = settings.characters();
        if (profiles != null && !profiles.isBlank()) {
            command.getStoryContextEntity().setCharacterProfiles(profiles);
        }
    }

    /**
     * 续写锁步校验（包级可见供单测）：正文文件与记忆摘要必须严格对齐——
     * 最大编号一致、编号从 1 起连续无缺口（重复即产生缺口）。
     * 任一不一致说明目录被外部改动/损坏，硬失败避免在错误偏移上续写
     */
    static void validateResumeLockStep(String resumeStoryDir, List<ChapterSummaryEntity> history, List<Integer> chapterNumbers) {
        int chapterMax = chapterNumbers == null ? 0
                : chapterNumbers.stream().mapToInt(Integer::intValue).max().orElse(0);
        int summaryMax = history == null ? 0 : history.stream()
                .mapToInt(s -> s.getChapterNo() == null ? 0 : s.getChapterNo()).max().orElse(0);

        if (chapterMax != summaryMax) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(),
                    "续写失败：正文最大章节号(" + chapterMax + ")与记忆摘要最大章节号(" + summaryMax
                            + ")不一致，故事目录 " + resumeStoryDir + " 可能被外部改动或损坏，请检查后重试");
        }
        if (chapterMax == 0) {
            return;
        }
        Set<Integer> chapterNoSet = new HashSet<>(chapterNumbers);
        for (int i = 1; i <= chapterMax; i++) {
            if (!chapterNoSet.contains(i)) {
                throw new AppException(ResponseCode.UN_ERROR.getCode(),
                        "续写失败：第 " + i + " 章正文文件缺失或重复（编号应连续 1~" + chapterMax + "），故事目录 "
                                + resumeStoryDir + " 可能被外部改动或损坏，请检查后重试");
            }
        }
        Set<Integer> summaryNumbers = new HashSet<>();
        for (ChapterSummaryEntity s : history) {
            if (s != null && s.getChapterNo() != null) {
                summaryNumbers.add(s.getChapterNo());
            }
        }
        for (int i = 1; i <= summaryMax; i++) {
            if (!summaryNumbers.contains(i)) {
                throw new AppException(ResponseCode.UN_ERROR.getCode(),
                        "续写失败：第 " + i + " 章记忆摘要缺失或重复（编号应连续 1~" + summaryMax + "），故事目录 "
                                + resumeStoryDir + " 可能被外部改动或损坏，请检查后重试");
            }
        }
    }
}
