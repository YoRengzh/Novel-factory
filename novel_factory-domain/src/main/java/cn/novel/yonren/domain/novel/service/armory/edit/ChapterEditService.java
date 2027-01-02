package cn.novel.yonren.domain.novel.service.armory.edit;

import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.service.armory.miniarc.DynamicBible;
import cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcClock;
import cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcPlannerService;
import cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSplitter;
import cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService;
import org.apache.commons.lang3.StringUtils;
import cn.novel.yonren.domain.novel.service.armory.quality.ChapterTextMetrics;
import cn.novel.yonren.domain.novel.service.armory.narrative.FactTransitionPolicy;
import cn.novel.yonren.domain.novel.service.armory.narrative.EventEvidenceBinder;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.StoryCommandAssembler;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterSummaryService;
import cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder;
import cn.novel.yonren.domain.novel.service.armory.memory.ConsistencyIndexService;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowScheduleService;
import cn.novel.yonren.domain.novel.service.armory.memory.LedgerAdjudicateService;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeFrameBuilder;
import cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay;
import cn.novel.yonren.domain.novel.service.armory.quality.ChapterLengthPolicy;
import cn.novel.yonren.types.enums.ResponseCode;
import cn.novel.yonren.types.exception.AppException;
import cn.novel.yonren.types.utils.StoryBibleParser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 人工编辑回流：按受影响的正式历史顺序重建，磁盘包可重放，向量另行对账。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChapterEditService {

    private static final String INDEX_WARNING = "摘要和伏笔排期已保存，但向量对账未完成，保留待办供重试";

    private final IStoryRepository storyRepository;
    private final ChapterSummaryService chapterSummaryService;
    private final ChapterMemoryService chapterMemoryService;
    private final StoryMemoryService storyMemoryService;
    private final StoryProperties storyProperties;
    private final ConsistencyIndexService consistencyIndexService;
    private final ForeshadowScheduleService foreshadowScheduleService;
    private final LedgerAdjudicateService ledgerAdjudicateService;

    /** 小幕模式改稿回流：轻量摘要 + 确定性时钟；未启用小幕时为 null。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService miniArcSummaryService;

    /** 续写前补齐正式记忆。向量故障仅降级召回，磁盘回流故障仍阻止续写。 */
    public void reflowPending(Path storyDir, IStoryRepository.PendingChapterEdit pending,
                              List<ChapterSummaryEntity> summaries, StoryVO storyVO, String worldId) throws Exception {
        StoryVO effectiveStory = storyVO == null ? storyProperties.toStoryVO() : storyVO;
        if (!rebuildRange(storyDir, pending, summaries, effectiveStory, worldId, null)) {
            log.warn("{}：{}", storyDir.getFileName(), INDEX_WARNING);
        }
    }

    public record ReflowResult(boolean summaryUpdated, boolean partial, String warning) {
    }

    /** 显式回流始终以正式落盘稿为准；残缺摘要不发布，不清待办。 */
    public ReflowResult reflow(Path storyDir, int chapterNo, String newContent) {
        try {
            storyRepository.recoverChapterCommit(storyDir);
            List<ChapterSummaryEntity> summaries = storyRepository.readChapterSummaries(storyDir);
            if (chapterNo < 1 || chapterNo > summaries.size()) {
                return new ReflowResult(false, false,
                        "章节号 " + chapterNo + " 越界（共 " + summaries.size() + " 章）");
            }
            if (!ChapterLengthPolicy.meetsEditMinimum(newContent)) {
                return new ReflowResult(false, false, "正文为空，跳过回流");
            }
            ChapterManuscript manuscript = readManuscript(storyDir, chapterNo);
            if (!manuscript.equals(new ChapterManuscript(chapterNo, manuscript.title(), newContent))) {
                return new ReflowResult(false, false, "正文版本已变化，请重新读取后重试");
            }
            IStoryRepository.PendingChapterEdit pending = storyRepository.readPendingChapterEdit(storyDir);
            if (pending == null || pending.fromChapter() > chapterNo) {
                pending = new IStoryRepository.PendingChapterEdit(chapterNo, false);
                storyRepository.writePendingChapterEdit(storyDir, pending);
            }
            StoryVO storyVO = storyProperties.toStoryVO();
            var settings = StoryBibleParser.parse(storyRepository.readStoryBible(storyDir));
            StoryCommandAssembler.restoreStoryFeatures(storyVO, settings);
            boolean indexed = rebuildRange(storyDir, pending, summaries, storyVO, settings.worldId(), manuscript);
            return new ReflowResult(true, false, indexed ? null : INDEX_WARNING);
        } catch (PartialSummary e) {
            return new ReflowResult(false, true, e.getMessage());
        } catch (Exception e) {
            log.warn("章节编辑回流失败（第{}章）：{}", chapterNo, e.getMessage());
            return new ReflowResult(false, false, "回流失败：" + e.getMessage());
        }
    }

    /** 先捕获磁盘依据与逐章稿件，再运行模型；正式提交前仓储重新校验，绝不以新哈希绑定旧稿摘要。 */
    private boolean rebuildRange(Path storyDir, IStoryRepository.PendingChapterEdit pending,
                                 List<ChapterSummaryEntity> summaries, StoryVO storyVO, String worldId,
                                 ChapterManuscript requested) throws Exception {
        int fromChapter = pending.fromChapter();
        if (fromChapter < 1 || fromChapter > summaries.size()) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(), "待回流起始章超出正式历史：" + fromChapter);
        }
        String basis = storyRepository.chapterWorkBasis(storyDir);
        if (!summaries.equals(storyRepository.readChapterSummaries(storyDir))) {
            throw new IllegalStateException("正式摘要在回流前已变化，请重新读取后重试");
        }
        for (int i = 0; i < summaries.size(); i++) {
            if (!Integer.valueOf(i + 1).equals(summaries.get(i).getChapterNo())) {
                throw new IllegalStateException("正式摘要编号不连续，无法按章回流");
            }
        }
        Map<Integer, ChapterManuscript> manuscripts = new LinkedHashMap<>();
        Map<Integer, String> hashes = new LinkedHashMap<>();
        Set<Integer> changed = new LinkedHashSet<>();
        for (int no = fromChapter; no <= summaries.size(); no++) {
            ChapterManuscript manuscript = readManuscript(storyDir, no);
            if (requested != null && requested.chapterNo() == no && !requested.equals(manuscript)) {
                throw new IllegalStateException("正式正文在回流前发生变化：第 " + no + " 章");
            }
            ChapterSummaryEntity previous = summaries.get(no - 1);
            String hash = manuscript.hash();
            if (previous.isPartial() || !hash.equals(previous.getManuscriptHash()) || previous.getForeshadowResult() != null
                    && !previous.getForeshadowResult().appliesTo(hash)) {
                changed.add(no);
            }
            manuscripts.put(no, manuscript);
            hashes.put(no, hash);
        }
        if (pending.summariesReady() && changed.isEmpty()
                && summaries.subList(fromChapter - 1, summaries.size()).stream().noneMatch(ChapterSummaryEntity::isPartial)) {
            refreshStyleStatBoundaryWindow(storyDir, summaries);
            return finishIndex(storyDir, basis, pending, summaries, storyVO, worldId);
        }

        var editMeta = storyRepository.readStoryMeta(storyDir);
        boolean miniArcEdit = editMeta != null
                && cn.novel.yonren.domain.novel.model.valobj.work.PlanningMode.isMiniArc(editMeta.planningMode());
        if (miniArcEdit) {
            return finishMiniArcReflow(storyDir, pending, fromChapter, basis, summaries, requested, storyVO, worldId, changed);
        }
        var foreshadows = new ChapterEditForeshadowState(foreshadowScheduleService,
                storyRepository.readForeshadowSchedule(storyDir), storyRepository.readForeshadowSettlements(storyDir), changed);
        var editContext = StoryContextEntity.builder().build();
        List<ChapterSummaryEntity> rebuilt = new ArrayList<>(summaries.subList(0, fromChapter - 1));
        var foreshadowConfig = storyProperties.getForeshadowAdjudicate();
        int candidateLimit = foreshadowConfig == null ? ChapterMemoryService.FORESHADOW_CONTEXT_LIMIT
                : Math.max(1, foreshadowConfig.getCandidateLimit());
        for (var manuscript : manuscripts.values()) {
            int no = manuscript.chapterNo();
            var previous = summaries.get(no - 1);
            var narrativeProps = storyProperties == null ? null : storyProperties.getNarrative();
            foreshadows.restoreHistory(rebuilt);
            boolean autoExtractForeshadow = storyProperties != null && storyProperties.isAutoExtractForeshadowEnabled();
            List<ChapterMemoryService.PendingForeshadow> choices = autoExtractForeshadow
                    ? chapterMemoryService.foreshadowContext(rebuilt, candidateLimit)
                    : List.of();
            var pendingText = choices.stream().map(ChapterMemoryService::renderWithId).toList();
            // 对账/后继回流需要看到新前缀；人工请求也只使用这一版已落盘稿，并与本章签帧共用同一配置快照。
            var extraction = summarizeEdit(storyDir, manuscript, storyVO, rebuilt, pendingText,
                    foreshadows, changed.contains(no), candidateLimit, narrativeProps);
            var summary = extraction.summary();
            if (summary.isPartial()) {
                throw new PartialSummary("第 " + no + " 章回流只生成了残缺摘要，原记忆未覆盖，请重试");
            }
            summary.setChapterNo(no);
            summary.setTitle(manuscript.title());
            summary.setManuscriptHash(hashes.get(no));
            summary.setContentLength(manuscript.content() == null ? 0 : manuscript.content().length());
            boolean strictCharacterSupport = narrativeProps != null && narrativeProps.isStrictCharacterSupport();
            CharacterEvidenceBinder.bind(summary, manuscript, rebuilt, strictCharacterSupport);
            // 回流只按当前正式前缀重签本章增量帧，硬禁止在回流期间改写阶段或卷蓝图
            var previousFrame = previous.getNarrativeFrame();
            // 降级时不销毁历史，旧稿件由 replay 拒绝，不把它伪装成新稿证据。
            summary.setNarrativeFrame(previousFrame);
            boolean wasPausedFrame = previousFrame != null && "PAUSED".equals(previousFrame.nextDirective());
            if (narrativeProps != null
                    && narrativeProps.getMode() == StoryProperties.NarrativeProperties.Mode.APPLY) {
                int stallThreshold = Math.max(1, narrativeProps.getStallReviewAfterTouches());
                NarrativeReplay.NarrativeView priorView = NarrativeReplay.through(rebuilt, no - 1, stallThreshold);
                // 暂停章（PAUSED）此前跳过了事件抽取，在 APPLY 下正式回流必须走 EventEvidenceBinder.bind 补提取并签正式帧；
                // 仅未改稿的非暂停正式帧复用原事件并顺延哈希链。
                boolean keepPreviousEvents = !changed.contains(no)
                        && !wasPausedFrame
                        && previousFrame != null
                        && hashes.get(no).equals(previousFrame.manuscriptHash());
                var bound = keepPreviousEvents
                        ? EventEvidenceBinder.reusable(rebuilt, priorView, previousFrame, summary)
                        : EventEvidenceBinder.bind(rebuilt, priorView, summary, manuscript);
                String version = narrativeProps.getPolicyVersion();
                boolean keepPreviousFacts = !storyProperties.adaptivePlanning() && keepPreviousEvents
                        && Integer.valueOf(cn.novel.yonren.domain.novel.model.valobj.narrative.NarrativeFrame.SCHEMA_VERSION_V2)
                                .equals(previousFrame.schemaVersion());
                summary.setNarrativeFrame(keepPreviousFacts
                        ? NarrativeFrameBuilder.buildWithFacts(priorView, summary, manuscript,
                                bound.definitions(), bound.changes(), List.of(),
                                previousFrame.factChanges(), previousFrame.factEventLinks(), version)
                        : NarrativeFrameBuilder.buildWithFacts(priorView, summary, manuscript,
                                bound.definitions(), bound.changes(), List.of(),
                                FactTransitionPolicy.evaluateSummary(priorView, manuscript, extraction.factCandidates(), summary).admitted(),
                                List.of(), version));
            } else if (wasPausedFrame) {
                // 非 APPLY 模式下编辑/回流暂停章：原 PAUSED 帧不含事件证据，按新稿件哈希重签 PAUSED 帧，避免后续断链。
                int stallThreshold = narrativeProps == null ? 2 : Math.max(1, narrativeProps.getStallReviewAfterTouches());
                NarrativeReplay.NarrativeView priorView = NarrativeReplay.through(rebuilt, no - 1, stallThreshold);
                if (!priorView.hasHistoryCorruption()
                        && !cn.novel.yonren.domain.novel.model.valobj.narrative.NarrativeFrame.GENESIS_HASH.equals(priorView.lastFrameHash())) {
                    String version = narrativeProps == null ? "narrative-v1" : narrativeProps.getPolicyVersion();
                    summary.setNarrativeFrame(NarrativeFrameBuilder.paused(priorView.lastFrameHash(), manuscript, version));
                }
            }
            if (changed.contains(no)) {
                summary.setForeshadowResult(null);
                ChapterSummaryService.preserveForeshadowIds(previous, summary);
                // 仅当显式开启独立伏笔裁决时才执行二次裁决；默认单轨下直接沿用同一次摘要输出的 foreshadowingResolved，与主生成口径一致。
                boolean adjudicateEnabled = storyProperties != null
                        && storyProperties.getForeshadowAdjudicate() != null
                        && storyProperties.getForeshadowAdjudicate().isEnabled();
                if (adjudicateEnabled) {
                    ledgerAdjudicateService.adjudicateForeshadows(storyVO, summary, manuscript,
                            choices, foreshadows.schedules(), true);
                    if (summary.getForeshadowResult() == null || !summary.getForeshadowResult().appliesTo(hashes.get(no))) {
                        throw new IllegalStateException("伏笔裁决未绑定正式稿件：第 " + no + " 章");
                    }
                }
            } else {
                foreshadows.keepForeshadows(previous, summary, rebuilt);
            }
            foreshadows.afterChapter(summary, rebuilt);
            rebuilt.add(summary);
        }
        foreshadows.restoreHistory(rebuilt);
        var ready = new IStoryRepository.PendingChapterEdit(fromChapter, true);
        var stages = storyRepository.readStageBlueprints(storyDir);
        cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeEvidenceRange.invalidateStale(stages, null, rebuilt);
        storyRepository.commitChapterReflow(storyDir, basis, pending, new IStoryRepository.ChapterReflowState(
                ready, hashes, rebuilt, consistencyIndexService.rebuild(rebuilt, storyVO),
                foreshadows.updatedSchedules(), foreshadows.updatedSettlements(), stages));
        refreshStyleStatBoundaryWindow(storyDir, rebuilt);
        return finishIndex(storyDir, storyRepository.chapterWorkBasis(storyDir), ready, rebuilt, storyVO, worldId);
    }

    /** 改稿摘要回流后按近章正式稿刷新首尾查重窗口，避免旧段落残留误拦新稿或漏检新增重复。 */
    private void refreshStyleStatBoundaryWindow(Path storyDir, List<ChapterSummaryEntity> summaries) {
        try {
            var stat = storyRepository.readStyleStat(storyDir);
            if (stat == null) {
                stat = new cn.novel.yonren.domain.novel.model.entity.StyleStatEntity();
            }
            if (cn.novel.yonren.domain.novel.service.armory.memory.StyleStatService.syncBoundaryWindow(
                    stat, storyRepository, storyDir, summaries, null)) {
                storyRepository.writeStyleStat(storyDir, stat);
            }
        } catch (Exception e) {
            log.warn("摘要回流刷新首尾查重窗口失败（将在下章生成/质检前按正式稿自动重建）：{}", e.getMessage());
        }
    }

    private boolean finishIndex(Path storyDir, String basis, IStoryRepository.PendingChapterEdit ready,
                                List<ChapterSummaryEntity> summaries, StoryVO storyVO, String worldId) throws Exception {
        if (!storyMemoryService.rebuildIndexForEdit(storyVO.getModule(), storyDir, summaries, worldId)) {
            return false;
        }
        storyRepository.completeChapterReflow(storyDir, basis, ready);
        return true;
    }

    private ChapterManuscript readManuscript(Path storyDir, int chapterNo) throws Exception {
        var chapter = storyRepository.readChapter(storyDir, chapterNo);
        if (chapter == null || !ChapterLengthPolicy.meetsEditMinimum(chapter.getContent())) {
            throw new AppException(ResponseCode.UN_ERROR.getCode(), "待回流正文缺失或为空：第 " + chapterNo + " 章");
        }
        return ChapterManuscript.of(chapter);
    }

    /**
     * 小幕模式改稿回流：从当前正式前缀重算当前小幕视图与确定性时钟。
     * 改稿章走轻量摘要（重新提取 brief/factUpdates/收束与时间依据）；未改稿章保留原事实、
     * 收束与幕首契约，只按新前缀重算时钟，不重写用户正文。
     */
    private ChapterSummaryEntity rebuildMiniArcSummary(Path storyDir, ChapterManuscript manuscript, StoryVO storyVO,
                                                       List<ChapterSummaryEntity> history,
                                                       ChapterSummaryEntity previous, boolean changed,
                                                       StoryContextEntity story,
                                                       cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock originalBase) {
        int chapterNo = manuscript.chapterNo();
        ChapterPlanItemEntity plan = null;
        try {
            plan = storyRepository.readChapterPlanItem(storyDir, chapterNo);
        } catch (Exception ignored) {
            // 旧章纲只供追溯，读取失败时不影响摘要回流。
        }
        if (plan == null) {
            plan = ChapterPlanItemEntity.builder().chapterNo(chapterNo).title("第" + chapterNo + "章").build();
        }
        var chapterArcStart = previous.getArcStart();
        if (chapterArcStart != null && !history.isEmpty()) {
            // 幕首沿用选键，值取自改稿后的正式前缀。已经结束的键不再复活。
            var keys = chapterArcStart.bibleOrEmpty().stream().map(ChapterSummaryEntity.BibleFact::getKey).toList();
            var facts = DynamicBible.selectBible(DynamicBible.factsBefore(history, chapterNo), keys);
            chapterArcStart = chapterArcStart.toBuilder().bible(facts).build();
        }
        var arcView = DynamicBible.current(history, chapterNo, chapterArcStart, story);
        var prevClock = MiniArcClock.previousClock(history);
        var prevDate = MiniArcClock.previousDate(history);
        var candidateClock = MiniArcClock.resolve(
                prevClock, prevDate, plan.getContinuity(), plan.getTimeAdvance(), chapterArcStart);

        ChapterSummaryEntity summary;
        if (changed) {
            var result = miniArcSummaryService.summarize(storyVO, plan, manuscript.content(), chapterNo,
                    arcView, candidateClock.end());
            summary = result.summary();
            summary.setValidChars(new ChapterTextMetrics().effectiveChars(manuscript.content()));
            summary.setTimePointEvidence(result.timePointEvidence());
            summary.setArcOutcome(result.arcOutcome());
            summary.setArcOutcomeEvidence(result.arcOutcomeEvidence());
        } else {
            summary = previous.toBuilder().build();
        }
        summary.setArcStart(chapterArcStart);
        // 旧存档未单存校时引文。若正文与上章末均未变，沿用已确认的章末，避免被旧章纲覆盖。
        if (!changed && previous.getStoryClock() != null && java.util.Objects.equals(prevClock, originalBase)) {
            MiniArcClock.bindSummaryClock(summary, previous.getStoryClock());
        } else {
            var corrected = MiniArcClock.applyEvidence(prevClock, prevDate, candidateClock, summary.getTimePointEvidence());
            MiniArcClock.bindSummaryClock(summary, corrected.end());
        }
        summary.setChapterNo(chapterNo);
        summary.setTitle(manuscript.title());
        summary.setManuscriptHash(manuscript.hash());
        summary.setContentLength(manuscript.content() == null ? 0 : manuscript.content().length());
        summary.setPlannedTitle(previous.getPlannedTitle());
        return summary;
    }

    /**
     * 小幕改稿回流：编辑新幕中任意一章时，从该幕幕首开始，按原章节组（不切正文、不改标题/章号/分章）
     * 重算受影响各幕的摘要、事实变更、进展、主线时钟与来源；新幕之前的旧段沿用旧单章回流，跨界后接新整幕回流。
     * 任一目标幕只得到残缺摘要时抛出 PartialSummary，保留原完整交接与待处理标记。
     */
    private boolean finishMiniArcReflow(Path storyDir, IStoryRepository.PendingChapterEdit pending, int fromChapter,
                                        String basis, List<ChapterSummaryEntity> summaries, ChapterManuscript requested,
                                        StoryVO storyVO, String worldId, Set<Integer> changed) throws Exception {
        List<int[]> arcGroups = new ArrayList<>();
        int prevEnd = 0;
        for (ChapterSummaryEntity s : summaries) {
            if (s.getArcReview() != null) {
                int end = s.getChapterNo();
                int start = s.getArcReview().getStartChapter() != null ? s.getArcReview().getStartChapter() : end;
                start = Math.max(start, prevEnd + 1);
                start = Math.min(start, end);
                if (start >= 1 && end >= start) {
                    arcGroups.add(new int[]{start, end});
                    prevEnd = end;
                }
            }
        }

        int rebuildFrom = fromChapter;
        for (int[] group : arcGroups) {
            if (fromChapter >= group[0] && fromChapter <= group[1]) {
                rebuildFrom = Math.min(rebuildFrom, group[0]);
            }
        }
        Map<Integer, ChapterManuscript> manuscripts = new LinkedHashMap<>();
        Map<Integer, String> hashes = new LinkedHashMap<>();
        for (int no = fromChapter; no <= summaries.size(); no++) {
            ChapterManuscript m = readManuscript(storyDir, no);
            if (requested != null && requested.chapterNo() == no && !requested.equals(m)) {
                throw new IllegalStateException("正式正文在回流前发生变化：第 " + no + " 章");
            }
            manuscripts.put(no, m);
            hashes.put(no, m.hash());
        }

        var bibleSettings = StoryBibleParser.parse(storyRepository.readStoryBible(storyDir));
        var editContext = StoryContextEntity.builder()
                .theme(bibleSettings.theme()).style(bibleSettings.style())
                .worldSetting(bibleSettings.worldSetting()).protagonist(bibleSettings.protagonist())
                .characterProfiles(bibleSettings.characters())
                .outline(bibleSettings.outline()).chapterGoal(bibleSettings.chapterGoal())
                .storyAuthoring(storyRepository.readActiveStoryAuthoring(storyDir)).build();

        List<ChapterSummaryEntity> rebuilt = new ArrayList<>(summaries.subList(0, rebuildFrom - 1));
        int cursor = rebuildFrom;
        int lastChapter = summaries.size();
        while (cursor <= lastChapter) {
            int[] containing = null;
            int[] nextGroup = null;
            for (int[] g : arcGroups) {
                if (g[1] < cursor) continue;
                if (g[0] <= cursor && cursor <= g[1]) {
                    containing = g;
                    break;
                }
                if (g[0] > cursor) {
                    nextGroup = g;
                    break;
                }
            }
            if (containing != null) {
                int groupStart = containing[0];
                int groupEnd = Math.min(containing[1], lastChapter);
                rebuildNewArcGroup(storyDir, groupStart, groupEnd, summaries, rebuilt, manuscripts,
                        changed, storyVO, editContext, !changed.isEmpty());
                cursor = groupEnd + 1;
            } else {
                int segmentEnd = nextGroup != null ? Math.min(lastChapter, nextGroup[0] - 1) : lastChapter;
                for (int no = cursor; no <= segmentEnd; no++) {
                    ChapterManuscript m = manuscripts.get(no);
                    if (m == null) {
                        m = readManuscript(storyDir, no);
                    }
                    var previous = summaries.get(no - 1);
                    var summary = rebuildMiniArcSummary(storyDir, m, storyVO, rebuilt, previous,
                            changed.contains(no), editContext, no == 1 ? null : summaries.get(no - 2).getStoryClock());
                    if (summary.isPartial()) {
                        throw new PartialSummary("第 " + no + " 章回流只生成了残缺摘要，原记忆未覆盖，请重试");
                    }
                    if (!changed.isEmpty()) {
                        summary.setCompletionState(null);
                        summary.setFinaleAudit(null);
                    }
                    rebuilt.add(summary);
                }
                cursor = segmentEnd + 1;
            }
        }
        if (rebuilt.size() != summaries.size()) {
            throw new IllegalStateException("小幕回流摘要数量与正式历史不一致");
        }
        var ready = new IStoryRepository.PendingChapterEdit(fromChapter, true);
        storyRepository.commitChapterReflow(storyDir, basis, pending, new IStoryRepository.ChapterReflowState(
                ready, hashes, rebuilt, consistencyIndexService.rebuild(rebuilt, storyVO), null, null, null));
        refreshStyleStatBoundaryWindow(storyDir, rebuilt);
        return finishIndex(storyDir, storyRepository.chapterWorkBasis(storyDir), ready, rebuilt, storyVO, worldId);
    }

    private void rebuildNewArcGroup(Path storyDir, int groupStart, int groupEnd,
                                    List<ChapterSummaryEntity> oldSummaries,
                                    List<ChapterSummaryEntity> rebuiltPrefix,
                                    Map<Integer, ChapterManuscript> manuscripts,
                                    Set<Integer> changed, StoryVO storyVO, StoryContextEntity editContext,
                                    boolean clearFinale) throws Exception {
        // 从受影响幕首起的每个后续新幕组都需按当前正文与重建前缀重算交接（事实/时钟/来源可能已变）
        List<ChapterSummaryEntity> previousGroup = new ArrayList<>();
        List<ChapterManuscript> groupManuscripts = new ArrayList<>();
        for (int no = groupStart; no <= groupEnd; no++) {
            ChapterSummaryEntity prev = oldSummaries.get(no - 1);
            ChapterManuscript m = manuscripts.get(no);
            if (m == null) {
                m = readManuscript(storyDir, no);
            }
            manuscripts.put(no, m);
            previousGroup.add(prev);
            groupManuscripts.add(m);
        }

        List<ChapterContentEntity> groupChapters = new ArrayList<>();
        for (ChapterManuscript m : groupManuscripts) {
            groupChapters.add(ChapterContentEntity.builder().chapterNo(m.chapterNo())
                    .title(m.title()).content(m.content()).build());
        }
        String groupRaw = groupChapters.stream().map(ChapterContentEntity::getContent)
                .collect(java.util.stream.Collectors.joining("\n\n"));
        String prevTimeLabel = MiniArcClock.timeline(rebuiltPrefix, groupStart);
        var arc = MiniArcPlannerService.arcContext(editContext, rebuiltPrefix, groupStart);
        String outlineHint = arc.outlineHint();
        var activeFacts = arc.activeFacts();
        var pendingStageGoals = arc.pendingGoals();
        var review = miniArcSummaryService.summarizeArc(storyVO, groupRaw, groupStart,
                prevTimeLabel, outlineHint, activeFacts, new LinkedHashMap<>(), MiniArcSplitter.chapterEnds(groupChapters),
                pendingStageGoals, arc.outlineReferenceOnly());
        var fixedSlices = MiniArcSplitter.split(groupRaw, review.output().getChapters(), groupChapters.size(), groupStart);

        StoryClock prevClock = MiniArcClock.latestWrittenClock(rebuiltPrefix);
        var prevDate = MiniArcClock.latestExactDate(rebuiltPrefix);
        String outlineRef = StringUtils.defaultIfBlank(StringUtils.abbreviate(outlineHint, 80),
                MiniArcPlannerService.outlineSegmentRef(editContext, groupStart));
        var artifacts = miniArcSummaryService.mapArtifacts(review, groupRaw, fixedSlices, prevClock, prevDate, outlineRef);

        ChapterSummaryEntity prevReviewHolder = previousGroup.get(previousGroup.size() - 1);
        ChapterSummaryEntity.ArcReview prevReview = prevReviewHolder.getArcReview();
        ChapterTextMetrics metrics = new ChapterTextMetrics();
        for (int i = 0; i < groupChapters.size(); i++) {
            ChapterManuscript m = groupManuscripts.get(i);
            var slice = fixedSlices.get(i);
            String brief = slice.summary();
            ChapterSummaryEntity summary = ChapterSummaryEntity.builder()
                    .chapterNo(m.chapterNo())
                    .title(m.title())
                    .summary(brief)
                    .manuscriptHash(m.hash())
                    .contentLength(m.content().length())
                    .validChars(metrics.effectiveChars(m.content()))
                    .build();
            if (i == groupChapters.size() - 1) {
                summary.setArcReview(MiniArcSummaryService.buildArcReview(
                        fixedSlices, artifacts,
                        prevReview != null ? prevReview.getBibleUnitIds() : null,
                        prevReview != null ? prevReview.getBibleSourceHash() : null));
                summary.setFactChanges(artifacts.factChanges());
            }
            MiniArcSummaryService.bindMechanism(storyVO, summary, slice, review.output().getChapters());
            MiniArcClock.bindChapterTime(summary, slice, review.output().getChapters(), rebuiltPrefix,
                    i == groupChapters.size() - 1 ? artifacts.arcTime() : null);
            if (clearFinale) {
                summary.setCompletionState(null);
                summary.setFinaleAudit(null);
            }
            if (summary.isPartial() || StringUtils.isBlank(summary.getSummary())) {
                throw new PartialSummary("第 " + m.chapterNo() + " 章回流只生成了残缺摘要，原记忆未覆盖，请重试");
            }
            rebuiltPrefix.add(summary);
        }
        if (storyMemoryService != null && storyVO != null) {
            storyMemoryService.indexMiniArcPassages(storyVO.getModule(), storyDir, groupChapters);
        }
    }

    private ChapterSummaryService.SummaryResult summarizeEdit(Path storyDir, ChapterManuscript manuscript, StoryVO storyVO,
                                               List<ChapterSummaryEntity> history, List<String> pendingForeshadowing,
                                               ChapterEditForeshadowState foreshadows, boolean checkForeshadows,
                                               int candidateLimit,
                                               StoryProperties.NarrativeProperties narrativeProps) throws Exception {
        int chapterNo = manuscript.chapterNo();
        var plan = storyRepository.readChapterPlanItem(storyDir, chapterNo);
        if (plan == null) {
            plan = ChapterPlanItemEntity.builder().chapterNo(chapterNo).title("第" + chapterNo + "章").build();
        }
        String ledger = ChapterMemoryService.hasStateSnapshot(history)
                ? "" : chapterMemoryService.renderLedgerPrompt(history);
        if (checkForeshadows) {
            String planting = foreshadowScheduleService.plantInstructions(foreshadows.schedules(), chapterNo, candidateLimit);
            if (!planting.isBlank()) ledger = (ledger == null ? "" : ledger) + planting;
        }
        var result = chapterSummaryService.summarizeWithDiagnostics(storyVO, plan, manuscript.content(), chapterNo,
                ledger, pendingForeshadowing, List.copyOf(history), narrativeProps);
        if (result != null && result.summary() != null) {
            return result;
        }
        return new ChapterSummaryService.SummaryResult(chapterSummaryService.summarize(storyVO, plan, manuscript.content(), chapterNo, ledger,
                pendingForeshadowing, List.copyOf(history)), null, null);
    }

    private static class PartialSummary extends Exception {
        PartialSummary(String message) {
            super(message);
        }
    }
}
