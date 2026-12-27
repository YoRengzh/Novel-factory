package cn.novel.yonren.domain.novel.service.armory.node;

import cn.novel.yonren.domain.framework.StrategyHandler;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.aggregate.ChapterPlanAggregate;
import cn.novel.yonren.domain.novel.model.aggregate.StoryGenerateResultAggregate;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ConsistencyIndexEntity;
import cn.novel.yonren.domain.novel.model.entity.FinaleAuditEntity;
import cn.novel.yonren.domain.novel.model.entity.QualityDebtEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.entity.StyleStatEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.narrative.PlanBinding;
import cn.novel.yonren.domain.novel.model.valobj.quality.DeliveryReview;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate;
import cn.novel.yonren.domain.novel.model.valobj.prompt.ChapterWritingPrompt;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.domain.novel.model.valobj.quality.BatchHealthReport;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterCommitState;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.AbstractArmorySupport;
import cn.novel.yonren.domain.novel.service.armory.candidate.CandidateSampleService;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.memory.ConsistencyIndexService;
import cn.novel.yonren.domain.novel.service.armory.miniarc.ArcDeliveryContract;
import cn.novel.yonren.domain.novel.service.armory.miniarc.DynamicBible;
import cn.novel.yonren.domain.novel.service.armory.miniarc.HistoryManuscriptLookupService;
import cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcClock;
import cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcPlannerService;
import cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSplitter;
import cn.novel.yonren.domain.novel.service.armory.miniarc.MiniArcSummaryService;
import cn.novel.yonren.domain.novel.service.armory.quality.BatchHealthService;
import cn.novel.yonren.domain.novel.service.armory.quality.ChapterTextMetrics;
import cn.novel.yonren.domain.novel.service.armory.quality.DeliveryReviewPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.GeneratedProseGuard;
import cn.novel.yonren.domain.novel.service.armory.quality.ParagraphStructurePolicy;
import cn.novel.yonren.domain.novel.service.armory.worker.ChapterWorker;
import cn.novel.yonren.domain.novel.service.job.GenerationJob;
import cn.novel.yonren.types.enums.CheckpointType;
import cn.novel.yonren.types.enums.GenreType;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 小幕整幕生成节点：一批内逐幕执行「排戏 → 按需选材 → 一次连写 → 读实稿分章整理 → 按幕原子提交」。
 *
 * <p>只投影已交付章节的兼容计划条目，完成后交 {@link PersistChapterPlanNode} 收尾。
 * 取消、预算、显式交付、终审与检查点均按已提交章边界处理。
 */
@Service
@Slf4j
public class GenerateMiniArcNode extends AbstractArmorySupport {

    @Resource
    private MiniArcPlannerService miniArcPlannerService;

    @Resource
    private MiniArcSummaryService miniArcSummaryService;

    @Resource
    private ChapterWorker chapterWorker;

    @Resource
    private GenerateChapterContentNode generateChapterContentNode;

    @Resource
    private PersistChapterPlanNode persistChapterPlanNode;

    @Resource
    private IStoryRepository storyRepository;

    @Resource
    private ConsistencyIndexService consistencyIndexService;

    @Resource
    private BatchHealthService batchHealthService;

    @Autowired(required = false)
    private CandidateSampleService candidateSampleService;

    @Resource
    private StoryProperties storyProperties;

    @Override
    public StrategyHandler<ArmoryCommandEntity, DefaultArmoryFactory.DynamicContext, StoryGenerateResultAggregate> get(
            ArmoryCommandEntity requestParameter, DefaultArmoryFactory.DynamicContext dynamicContext) {
        return persistChapterPlanNode;
    }

    @Override
    public StoryGenerateResultAggregate doApply(ArmoryCommandEntity requestParameter,
                                                DefaultArmoryFactory.DynamicContext dynamicContext) throws Exception {
        log.info("装配 GenerateMiniArcNode - 小幕整幕连写与按章交付");
        StoryContextEntity story = requestParameter.getStoryContextEntity();
        GenerationJob job = dynamicContext.getJob();
        int offset = dynamicContext.getChapterOffset();
        int batchRequested = story.getChapterCount() == null ? 0 : story.getChapterCount();

        List<ChapterSummaryEntity> summaries = new ArrayList<>();
        if (dynamicContext.getChapterSummaries() != null) {
            summaries.addAll(dynamicContext.getChapterSummaries());
        }
        summaries.sort(Comparator.comparing(ChapterSummaryEntity::getChapterNo));

        List<ChapterContentEntity> batchContents = new ArrayList<>();
        List<ChapterPlanItemEntity> deliveredPlans = new ArrayList<>();
        ChapterPlanAggregate planAggregate = ChapterPlanAggregate.builder()
                .chapters(deliveredPlans).build();
        dynamicContext.setChapterPlanAggregate(planAggregate);
        dynamicContext.setChapterContents(new ArrayList<>());
        dynamicContext.setPlannedChapterCount(batchRequested);
        dynamicContext.setPlanSegments(null);
        dynamicContext.setPlanSegmentPrompts(null);

        // 复用现有检查点准备（目录、bible/meta、run 目录与 job 目录绑定），不预写虚构章节计划
        generateChapterContentNode.preparePlanCheckpoint(requestParameter, dynamicContext);
        Path storyDir = dynamicContext.getStoryDir();
        Path runDir = dynamicContext.getRunDir();
        if (storyDir != null) {
            // 正式入口开始前补完可能残留的上一批中断日志（含 ARC_COMMIT_V1），丢弃临时内存视图
            storyRepository.recoverChapterCommit(storyDir);
            summaries.clear();
            summaries.addAll(storyRepository.readChapterSummaries(storyDir));
            summaries.sort(Comparator.comparing(ChapterSummaryEntity::getChapterNo));
            dynamicContext.setChapterSummaries(new ArrayList<>(summaries));
        }

        StyleStatEntity styleStat = dynamicContext.getStyleStat() != null
                ? dynamicContext.getStyleStat() : new StyleStatEntity();
        List<QualityDebtEntity> qualityDebts = dynamicContext.getQualityDebts() != null
                ? new ArrayList<>(dynamicContext.getQualityDebts()) : new ArrayList<>();
        List<String> styleFingerprints = dynamicContext.getStyleFingerprints() != null
                ? new ArrayList<>(dynamicContext.getStyleFingerprints()) : new ArrayList<>();

        HistoryManuscriptLookupService lookup = null;
        boolean lookupReady = false;

        String prevTail = chapterTail(dynamicContext.getPrevChapterTail());
        String lastCompletion = null;
        while (true) {
            if (job != null && (job.isCancelRequested() || job.isBudgetExceeded())) {
                log.info("作业 {} {}，在幕边界停止，已完整提交 {} 章（本批）", job.getJobId(),
                        job.isCancelRequested() ? "取消已受理" : "预算熔断",
                        lastChapterNo(summaries, offset) - offset);
                break;
            }
            int startChapter = lastChapterNo(summaries, offset) + 1;
            int batchDelivered = startChapter - 1 - offset;
            if (batchDelivered >= batchRequested) {
                break;
            }
            int maxDeliverable = maxDeliverable(story, dynamicContext.getMaxChapterCount(),
                    offset + batchRequested, startChapter);

            Runnable checkWriting = () -> {
                if (job != null) {
                    job.checkActive();
                }
            };
            checkWriting.run();

            long arcStartMs = System.currentTimeMillis();
            String basisBeforeArc = storyDir != null ? storyRepository.chapterWorkBasis(storyDir) : null;
            Map<String, String> usedPrompts = dynamicContext.getUsedPromptMap() != null
                    ? new HashMap<>(dynamicContext.getUsedPromptMap()) : new HashMap<>();
            dynamicContext.setUsedPromptMap(usedPrompts);

            // 1. 作者底稿（可见片段缓存或首筛）、历史原文缓存与排戏
            MiniArcPlannerService.AuthorBible bible = miniArcPlannerService.prepareAuthorBible(
                    requestParameter, dynamicContext, summaries, startChapter, usedPrompts);
            if (miniArcPlannerService.memoryEnabled() && storyDir != null) {
                if (lookup == null) {
                    lookup = HistoryManuscriptLookupService.load(storyRepository, storyDir, startChapter, null);
                    lookupReady = true;
                } else if (!lookupReady) {
                    lookup.appendCommitted(storyRepository, storyDir, 1, startChapter - 1);
                    lookupReady = true;
                }
            }
            var activeFacts = DynamicBible.currentFacts(summaries, startChapter, story);
            String planPrompt = miniArcPlannerService.buildPlanPrompt(
                    requestParameter, dynamicContext, summaries, startChapter, maxDeliverable, bible, activeFacts, lookup);
            String outlineHint = MiniArcPlannerService.currentOutlineSegmentText(story, summaries, startChapter);
            ArcDeliveryContract frozen = ArcDeliveryContract.freeze(requestParameter, startChapter, outlineHint,
                    startChapter == offset + 1);
            String outlineRefFallback = StringUtils.defaultIfBlank(
                    StringUtils.abbreviate(outlineHint, 80),
                    MiniArcPlannerService.outlineSegmentRef(story, startChapter));
            MiniArcPlannerService.ArcIdea idea = miniArcPlannerService.planArc(
                    requestParameter, dynamicContext, planPrompt, startChapter, outlineRefFallback, bible);

            // 2. 构想后检索取证与选材（复用上方原稿缓存；检索关闭时不查原稿）
            MiniArcPlannerService.MaterialSelection selection = miniArcPlannerService.selectMaterials(
                    requestParameter, dynamicContext, summaries, lookup, idea, startChapter, activeFacts, bible, prevTail);

            // 3. 写手交接（选材局部纠偏核验与证据保送）与整幕连写
            MiniArcPlannerService.WriterHandover handover = miniArcPlannerService.prepareWriterHandover(
                    requestParameter, dynamicContext, summaries, startChapter, maxDeliverable,
                    bible, selection, idea, prevTail, activeFacts);
            String writerPromptText = handover.writerPrompt();
            PromptContext writerCtx = PromptContext.builder()
                    .theme(story.getTheme()).style(story.getStyle())
                    .chapterNo(startChapter).totalChapters(story.getChapterCount())
                    .directWriterMode(true).skipDynamicReferences(true).miniArcMode(true).build();
            String writeLabel = "mini-arc-write-第" + startChapter + "章";
            ChapterWorker.ArcProseDraft draft;
            String rawArcText;
            String prevTimeLabel = MiniArcClock.timeline(summaries, startChapter);
            MiniArcSummaryService.ArcReviewResult review;
            List<MiniArcSplitter.ChapterSlice> slices;
            StoryVO storyVO = requestParameter.getStoryVO();
            int minChapterChars = minChapterChars(requestParameter);
            // 4. 整理失败只重试整理。明确到期的机制缺少使用证据时才允许重写一次。
            for (int attempt = 0; ; attempt++) {
                checkWriting.run();
                try {
                    draft = chapterWorker.writeArcProse(requestParameter, story, writerCtx,
                            new ChapterWritingPrompt(writerPromptText, ""), writeLabel, usedPrompts, checkWriting);
                } catch (GeneratedProseGuard.Rejected rejected) {
                    saveDraftArtifact(runDir, startChapter, rejected.draft());
                    throw rejected;
                }
                rawArcText = draft.text();
                saveDraftArtifact(runDir, startChapter, rawArcText);
                dynamicContext.setPrompt(writerPromptText);
                dynamicContext.setRawResult(rawArcText);
                review = miniArcSummaryService.summarizeArc(storyVO, rawArcText, startChapter, prevTimeLabel,
                        outlineHint, activeFacts, usedPrompts, List.of());
                checkWriting.run();
                slices = MiniArcSplitter.split(rawArcText, review.output().getChapters(), maxDeliverable, startChapter, minChapterChars);
                String missing = MiniArcSummaryService.missingMechanism(storyVO, summaries, slices, review.output().getChapters());
                if (missing.isEmpty()) break;
                if (attempt > 0) throw new IllegalStateException(missing + "已重写一次，保留草稿，未发布本幕。");
                saveDraftArtifact(runDir, startChapter, rawArcText, "before-mechanism-retry");
                writerPromptText += "\n上份草稿未通过核对。" + missing
                        + "请重新写完整正文。让人物用设定中的原名指明这一机制，写清使用动作、结果及它如何改变当下选择。"
                        + "不得用别的物品代替或新增能力，仅提名称不算使用。";
                writeLabel += "-mechanism-retry";
            }

            List<ChapterContentEntity> chapters = toChapters(slices);
            List<ChapterPlanItemEntity> compatItems = toCompatItems(chapters);
            List<ChapterSummaryEntity> historyBeforeArc = List.copyOf(summaries);

            // 5. 已启用交付与显式审校（默认关闭则不追加）
            ChapterWorker.ArcDeliveryResult delivery = chapterWorker.auditArcChapters(
                    requestParameter, dynamicContext, chapters, compatItems, historyBeforeArc,
                    styleStat, qualityDebts, styleFingerprints, draft, frozen);
            if (delivery.blocked()) {
                log.warn("小幕整幕交付被阻止，整幕保留在工作区未发布：{}", delivery.reason());
                break;
            }

            // 校审若确实换稿：固定已审章界，以最终稿重算一次交接，不再反复改稿
            if (delivery.changed()) {
                log.info("第 {} 章起整幕经显式审校换稿，固定章界按最终稿重算交接", startChapter);
                String fixedRaw = chapters.stream().map(ChapterContentEntity::getContent)
                        .collect(Collectors.joining("\n\n"));
                rawArcText = fixedRaw;
                saveDraftArtifact(runDir, startChapter, rawArcText);
                review = miniArcSummaryService.summarizeArc(storyVO, rawArcText, startChapter,
                        prevTimeLabel, outlineHint, activeFacts, usedPrompts,
                        MiniArcSplitter.chapterEnds(chapters));
                slices = MiniArcSplitter.split(rawArcText, review.output().getChapters(), chapters.size(), startChapter);
                String missing = MiniArcSummaryService.missingMechanism(storyVO, summaries, slices, review.output().getChapters());
                if (!missing.isEmpty()) throw new IllegalStateException(missing + "审校换稿后未通过，未发布本幕。");
            }

            String conflict = miniArcPlannerService.checkProse(requestParameter, dynamicContext, bible, rawArcText, startChapter);
            if (StringUtils.isNotBlank(conflict)) {
                throw new IllegalStateException("第 " + startChapter + " 章起正文未通过设定核对，未发布本幕。" + conflict);
            }
            // 6. 按章追加时间节点，仅末章承载 arcReview / factChanges。
            StoryClock prevClock = MiniArcClock.latestWrittenClock(historyBeforeArc);
            StoryDate prevDate = MiniArcClock.latestExactDate(historyBeforeArc);
            MiniArcSummaryService.ArcDomainArtifacts artifacts = miniArcSummaryService.mapArtifacts(
                    review, rawArcText, slices, prevClock, prevDate, outlineRefFallback);

            List<ChapterSummaryEntity> candidateSummaries = new ArrayList<>(summaries);
            String genreCode = GenreType.match(story.getTheme(), story.getStyle()).getCode();
            ChapterTextMetrics metrics = new ChapterTextMetrics();
            for (int i = 0; i < slices.size(); i++) {
                MiniArcSplitter.ChapterSlice slice = slices.get(i);
                ChapterContentEntity chapter = chapters.get(i);
                ChapterSummaryEntity summary = ChapterSummaryEntity.builder()
                        .chapterNo(chapter.getChapterNo())
                        .title(chapter.getTitle())
                        .summary(slice.summary())
                        .manuscriptHash(ChapterManuscript.of(chapter).hash())
                        .contentLength(chapter.getContent().length())
                        .validChars(metrics.effectiveChars(chapter.getContent()))
                        .dialogueRatio(metrics.dialogueRatio(ParagraphStructurePolicy.reparagraph(chapter.getContent())))
                        .dialogueUtterances(metrics.utteranceCount(chapter.getContent()))
                        .storyGenre(genreCode)
                        .generationMode(cn.novel.yonren.domain.novel.model.valobj.contract.GenerationMode.FREE.getLabel())
                        .build();
                if (i < delivery.gateResults().size()) {
                    var gate = delivery.gateResults().get(i);
                    summary.setAuditVerifyDegraded(gate.auditVerifyDegraded()
                            || gate.deliveryReview().unknown() || delivery.arcReview().unknown());
                }
                if (i == slices.size() - 1) {
                    summary.setArcReview(MiniArcSummaryService.buildArcReview(
                            slices, artifacts, bible.visibleIds(), bible.sourceHash()));
                    summary.setFactChanges(artifacts.factChanges());
                }
                MiniArcSummaryService.bindMechanism(storyVO, summary, slice, review.output().getChapters());
                MiniArcClock.bindChapterTime(summary, slice, review.output().getChapters(), candidateSummaries,
                        i == slices.size() - 1 ? artifacts.arcTime() : null);
                candidateSummaries.add(summary);
            }

            candidateSummaries.sort(Comparator.comparing(ChapterSummaryEntity::getChapterNo));
            boolean finaleDue = isAuditEnabled() && dynamicContext.getMaxChapterCount() != null
                    && endChapterOf(chapters) >= dynamicContext.getMaxChapterCount();
            if (finaleDue) {
                // 与末幕同一次提交。补审只读这一版本，不再生成章节。
                candidateSummaries.get(candidateSummaries.size() - 1).setCompletionState("PENDING_FINALE_AUDIT");
            }
            ConsistencyIndexEntity consistencyIndex = consistencyIndexService != null
                    ? consistencyIndexService.rebuild(candidateSummaries, storyVO) : dynamicContext.getConsistencyIndex();

            if (storyDir != null) {
                // 整理只可重算交接。提交前仍按写前契约与全部最终章界复核报告身份。
                var arcReview = delivery.arcReview();
                if (arcReview.status() != DeliveryReview.Status.NOT_CHECKED) {
                    var bound = DeliveryReviewPolicy.ensureBound(arcReview, frozen.plan(), frozen.manuscript(chapters),
                            arcReview.enforced());
                    if (bound.blocksCommit()) throw new IllegalStateException("整幕验收已失效，拒绝提交。");
                    arcReview = bound;
                }
                List<ChapterCommitState.PlanArchive> archives = new ArrayList<>();
                for (int i = 0; i < chapters.size(); i++) {
                    Map<String, String> reviewsMeta = new HashMap<>();
                    reviewsMeta.put("strategy", "MINI_ARC_WHOLE");
                    if (!frozen.requirements().isEmpty()) {
                        reviewsMeta.put("arcPlanHash", DeliveryReviewPolicy.contract(frozen.plan()).planHash());
                        reviewsMeta.put("arcDeliveryStatus", arcReview.status().name());
                        if (arcReview.manuscriptHash() != null) reviewsMeta.put("arcManuscriptHash", arcReview.manuscriptHash());
                        if (i == 0) {
                            reviewsMeta.put("arcRequirements", com.alibaba.fastjson2.JSON.toJSONString(frozen.requirements()));
                            reviewsMeta.put("arcDelivery", com.alibaba.fastjson2.JSON.toJSONString(arcReview));
                        }
                    }
                    reviewsMeta.put("arcRange", startChapter + "-" + (startChapter + slices.size() - 1));
                    if (job != null && job.getJobId() != null) {
                        reviewsMeta.put("jobId", job.getJobId());
                    }
                    archives.add(new ChapterCommitState.PlanArchive(compatItems.get(i),
                            ChapterManuscript.of(chapters.get(i)).hash(), reviewsMeta));
                }
                ChapterCommitState commitState = new ChapterCommitState(candidateSummaries, consistencyIndex,
                        qualityDebts, styleStat, styleFingerprints, null, null, null, null, null);
                storyRepository.commitArc(storyDir, chapters, commitState, archives, basisBeforeArc, checkWriting);
                dynamicContext.setChapterStateCommitted(true);
            }

            // 7. 提交成功后才发布到上下文与任务进度
            summaries = candidateSummaries;
            dynamicContext.setChapterSummaries(new ArrayList<>(summaries));
            dynamicContext.setConsistencyIndex(consistencyIndex);
            dynamicContext.setQualityDebts(qualityDebts);
            dynamicContext.setStyleStat(styleStat);
            dynamicContext.setStyleFingerprints(styleFingerprints);
            batchContents.addAll(chapters);
            deliveredPlans.addAll(compatItems);
            dynamicContext.setChapterContents(new ArrayList<>(batchContents));
            saveArcRunRecord(runDir, startChapter, endChapterOf(chapters), idea, handover.decision(),
                    selection, usedPrompts, arcStartMs);

            ChapterContentEntity lastChapter = chapters.get(chapters.size() - 1);
            prevTail = chapterTail(lastChapter.getContent());
            dynamicContext.setPrevChapterTail(prevTail);

            int endChapter = lastChapter.getChapterNo();
            if (lookup != null && storyDir != null) {
                // 新章节已提交，仅增量追加这几章到原稿批内缓存；小幕模式依赖原稿缓存与动态设定，不再逐章写旧向量集合
                lookup.appendCommitted(storyRepository, storyDir, startChapter, endChapter);
            }

            long duration = System.currentTimeMillis() - arcStartMs;
            long perChapterMs = Math.max(1, duration / Math.max(1, chapters.size()));
            if (job != null) {
                for (ChapterContentEntity ch : chapters) {
                    job.recordChapterDuration(ch.getChapterNo(), perChapterMs);
                }
                job.updateProgress("CHAPTER_GENERATION", endChapter - offset, batchRequested,
                        storyDir == null ? null : storyDir.getFileName().toString());
                persistJobStatus(storyDir, job);
            }

            // 达到全书上限且显式开启终审时执行终审；自然幕末不触发完结宣告
            if (finaleDue) {
                String finaleBasis = storyDir == null ? null : storyRepository.chapterWorkBasis(storyDir);
                FinaleAuditEntity audit = null;
                if (job == null || (!job.isCancelRequested() && !job.isBudgetExceeded())) {
                    try {
                        audit = chapterWorker.reviewMiniArcFinale(
                                storyVO != null ? storyVO.getModule() : null, story, dynamicContext,
                                summaries, batchContents);
                    } catch (GenerationJob.BudgetExceededException exhausted) {
                        log.info("第 {} 章已提交，小幕终审预算不足", endChapter);
                    }
                }
                ChapterSummaryEntity endSummary = summaries.get(summaries.size() - 1);
                if (audit != null) {
                    endSummary.applyFinale(audit);
                    if (storyDir != null) storyRepository.commitFinale(storyDir, finaleBasis, summaries);
                }
                lastCompletion = endSummary.getCompletionState();
                dynamicContext.setChapterSummaries(new ArrayList<>(summaries));
            }
            // 快照包含终审结论，未完成时包含可重试的待核标记。
            if (storyDir != null) {
                try {
                    storyRepository.snapshotCheckpoint(storyDir, CheckpointType.AUTO, null);
                } catch (Exception cpFailure) {
                    log.warn("小幕末检查点创建失败（本幕已完整提交）：{}", cpFailure.getMessage());
                }
            }
            log.info("小幕整幕提交完成：第 {}-{} 章，共 {} 章，实际结果 {}", startChapter, endChapter, chapters.size(),
                    StringUtils.left(artifacts.result(), 80));
            if (lastCompletion != null) {
                if (job != null) {
                    job.setCompletionState(lastCompletion);
                    ChapterSummaryEntity endSummary = summaries.get(summaries.size() - 1);
                    FinaleAuditEntity audit = endSummary.getFinaleAudit();
                    job.setFinaleNote(audit == null ? "已达全书上限，终审待核"
                            : StringUtils.defaultString(audit.getNote()) + " "
                            + StringUtils.defaultString(StringUtils.join(audit.getReworkTasks(), "、")));
                }
                break;
            }
        }

        // 批末机械体检（零 LLM 成本）：按已提交章节数，同时落盘到 run 目录防重启丢失
        if (batchHealthService != null) {
            try {
                List<String> qualityTrend = readQualityTrendSafe(storyDir);
                var window = BatchHealthService.batchWindow(offset, offset + batchContents.size(), summaries, qualityDebts);
                BatchHealthReport health = batchHealthService.assessMiniArc(window.chapters(), window.debts(),
                        candidateSampleService != null ? candidateSampleService.readStats(storyDir) : null,
                        story.getChapterGoal(), qualityTrend);
                if (health != null) {
                    saveHealthReport(runDir, health);
                    if (job != null) {
                        job.setLastHealthReport(health);
                        persistJobStatus(storyDir, job);
                    }
                }
            } catch (Exception healthFailure) {
                log.warn("小幕批末体检失败（不影响已提交章节）：{}", healthFailure.getMessage());
            }
        }
        dynamicContext.setChapterContents(batchContents);
        dynamicContext.setChapterSummaries(summaries);
        return router(requestParameter, dynamicContext);
    }

    private boolean isAuditEnabled() {
        try {
            return storyProperties != null && storyProperties.getAudit() != null
                    && storyProperties.getAudit().isEnabled();
        } catch (Exception ignored) {
            return false;
        }
    }

    private void persistJobStatus(Path storyDir, GenerationJob job) {
        if (storyDir == null || storyRepository == null || job == null) return;
        try {
            storyRepository.writeJobStatus(storyDir, job);
        } catch (Exception e) {
            log.debug("作业状态落盘失败（忽略）：{}", e.getMessage());
        }
    }

    /** 软性短章合并下限（约单章目标字数的 55%，防整理模型把整幕切出几百字豆腐块碎章）。 */
    static int minChapterChars(ArmoryCommandEntity command) {
        StoryVO storyVO = command == null ? null : command.getStoryVO();
        Long perChapter = storyVO != null && storyVO.getDefaults() != null ? storyVO.getDefaults().getTotalCount() : null;
        long base = perChapter != null && perChapter > 0 ? perChapter : 2000L;
        return (int) Math.max(1L, Math.round(base * 0.55));
    }

    /** 每轮可交付上限：本批剩余、全书剩余、下一个作者条目生效章之前的章数（仅在确有新边界时生效）。 */
    public static int maxDeliverable(StoryContextEntity story, Integer maxChapterCount,
                              int batchTargetEnd, int startChapter) {
        int limit = Math.max(1, batchTargetEnd - startChapter + 1);
        if (maxChapterCount != null) {
            limit = Math.min(limit, Math.max(1, maxChapterCount - startChapter + 1));
        }
        var active = story == null ? null : story.getStoryAuthoring();
        if (active != null && active.entries() != null) {
            int nextBoundary = Integer.MAX_VALUE;
            for (var entry : active.entries()) {
                if (entry == null) continue;
                int from = Math.max(active.effectiveFromChapter(), entry.effectiveFromChapter());
                if (from > startChapter && from < nextBoundary) {
                    nextBoundary = from;
                }
            }
            if (nextBoundary != Integer.MAX_VALUE && nextBoundary - startChapter >= 1) {
                limit = Math.min(limit, nextBoundary - startChapter);
            }
        }
        return Math.max(1, limit);
    }

    private static int lastChapterNo(List<ChapterSummaryEntity> summaries, int offset) {
        return summaries.stream().filter(s -> s != null && s.getChapterNo() != null)
                .mapToInt(ChapterSummaryEntity::getChapterNo).max().orElse(offset);
    }

    private static List<ChapterContentEntity> toChapters(List<MiniArcSplitter.ChapterSlice> slices) {
        List<ChapterContentEntity> chapters = new ArrayList<>();
        for (MiniArcSplitter.ChapterSlice slice : slices) {
            chapters.add(ChapterContentEntity.builder()
                    .chapterNo(slice.chapterNo())
                    .title(slice.title())
                    .content(slice.content())
                    .build());
        }
        return chapters;
    }

    /** 小幕没有逐章预排事件。空的到期清单明确跳过逐章交付，摘要只用于交接。 */
    private static List<ChapterPlanItemEntity> toCompatItems(List<ChapterContentEntity> chapters) {
        List<ChapterPlanItemEntity> items = new ArrayList<>();
        for (ChapterContentEntity chapter : chapters) {
            items.add(ChapterPlanItemEntity.builder()
                    .chapterNo(chapter.getChapterNo())
                    .title(chapter.getTitle())
                    .keyEvents(List.of())
                    .planBinding(new PlanBinding(chapter.getChapterNo(), null, null, null, null, null,
                            List.of(), List.of(), List.of(), null, "MINI_ARC_WHOLE", List.of()))
                    .build());
        }
        return items;
    }

    /** 启动续写与批内续写统一口径：只保留最后 800 字；上游更短时原样使用，不补齐。 */
    private static String chapterTail(String content) {
        String text = StringUtils.defaultString(content).strip();
        if (text.isEmpty()) return "";
        return text.length() <= 800 ? text : text.substring(text.length() - 800);
    }

    private static int endChapterOf(List<ChapterContentEntity> chapters) {
        return chapters.get(chapters.size() - 1).getChapterNo();
    }

    /** 每幕一份复盘记录：构想、最终构想、选材来源、纠偏审计与各职责实际提示词，仅供复盘，不回灌正文也不作事实。 */
    private static void saveArcRunRecord(Path runDir, int startChapter, int endChapter,
                                         MiniArcPlannerService.ArcIdea idea,
                                         MiniArcPlannerService.CorrectionDecision correctionDecision,
                                         MiniArcPlannerService.MaterialSelection selection,
                                         Map<String, String> usedPrompts, long arcStartMs) {
        if (runDir == null) return;
        try {
            MiniArcPlannerService.ArcIdea finalIdea = correctionDecision != null && correctionDecision.effectiveIdea() != null
                    ? correctionDecision.effectiveIdea() : idea;
            Map<String, Object> record = new HashMap<>();
            record.put("startChapter", startChapter);
            record.put("endChapter", endChapter);
            record.put("idea", idea);
            record.put("finalConception", finalIdea.conception());
            record.put("finalWhen", finalIdea.when());
            if (correctionDecision != null && (!correctionDecision.evidence().isEmpty()
                    || !correctionDecision.rejected().isEmpty())) {
                Map<String, Object> corr = new HashMap<>();
                corr.put("evidence", correctionDecision.evidence());
                corr.put("applied", List.of());
                corr.put("rejected", correctionDecision.rejected());
                corr.put("reverted", false);
                record.put("corrections", corr);
            }
            record.put("selectedSources", selection.selectedPassages().stream()
                    .map(c -> c.sourceLabel()).collect(Collectors.toList()));
            Map<String, String> prompts = new java.util.TreeMap<>();
            String marker = "第" + startChapter + "章";
            for (var entry : usedPrompts.entrySet()) {
                if (entry.getKey().startsWith("mini-arc-") && entry.getKey().contains(marker)
                        && !entry.getKey().contains("blocks-chars")) {
                    prompts.put(entry.getKey(), entry.getValue());
                }
            }
            Map<String, String> blockChars = new java.util.TreeMap<>();
            for (var entry : usedPrompts.entrySet()) {
                if (entry.getKey().contains(marker) && entry.getKey().endsWith("blocks-chars")) {
                    blockChars.put(entry.getKey(), entry.getValue());
                }
            }
            record.put("blockChars", blockChars);
            record.put("prompts", prompts);
            record.put("elapsedMs", System.currentTimeMillis() - arcStartMs);
            Files.writeString(runDir.resolve("mini-arc-" + startChapter + "-record.json"),
                    com.alibaba.fastjson2.JSON.toJSONString(record), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("小幕运行复盘记录写入失败（不影响已提交正文）：{}", e.getMessage());
        }
    }

    private List<String> readQualityTrendSafe(Path storyDir) {
        if (storyDir == null || storyRepository == null) return List.of();
        try {
            List<String> lines = storyRepository.readQualityTrend(storyDir);
            return lines == null ? List.of() : lines;
        } catch (Exception e) {
            log.debug("读取质量评分趋势失败（忽略）：{}", e.getMessage());
            return List.of();
        }
    }

    private static void saveHealthReport(Path runDir, BatchHealthReport health) {
        if (runDir == null || health == null) return;
        try {
            Files.createDirectories(runDir);
            Files.writeString(runDir.resolve("health-report.json"),
                    com.alibaba.fastjson2.JSON.toJSONString(health), StandardCharsets.UTF_8);
            Files.writeString(runDir.resolve("health-report.txt"),
                    health.render(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("小幕批末体检报告落盘失败（不影响已提交正文）：{}", e.getMessage());
        }
    }

    private static void saveDraftArtifact(Path runDir, int startChapter, String rawArcText) {
        saveDraftArtifact(runDir, startChapter, rawArcText, "draft");
    }

    private static void saveDraftArtifact(Path runDir, int startChapter, String rawArcText, String suffix) {
        if (runDir == null) return;
        try {
            Files.createDirectories(runDir);
            Files.writeString(runDir.resolve("mini-arc-" + startChapter + "-" + suffix + ".txt"),
                    StringUtils.defaultString(rawArcText), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("整幕草稿留档失败（不影响内存分章）：{}", e.getMessage());
        }
    }
}
