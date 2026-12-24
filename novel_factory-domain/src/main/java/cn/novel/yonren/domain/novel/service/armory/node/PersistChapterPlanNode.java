package cn.novel.yonren.domain.novel.service.armory.node;

import cn.novel.yonren.domain.framework.StrategyHandler;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.aggregate.ChapterPlanAggregate;
import cn.novel.yonren.domain.novel.model.aggregate.StoryGenerateResultAggregate;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.service.armory.AbstractArmorySupport;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.file.Path;

import cn.novel.yonren.types.utils.SnowflakeIdWorker;

/**
 * 保存批次最终计划和生成记录，补写逐章事务未保存的状态。
 */
@Service
@Slf4j
public class PersistChapterPlanNode extends AbstractArmorySupport {

    /**
     * 单机部署 workerId 固定为 1；storyId 由系统雪花算法生成，模型输出中已无该字段
     */
    private static final SnowflakeIdWorker SNOWFLAKE_ID_WORKER = new SnowflakeIdWorker(1);

    /**
     * storyId 兜底分配：缺失或格式非法时用雪花算法补齐。
     * 计划提前落盘检查点与树尾持久化共用，幂等（已合法则跳过）
     */
    static void ensureStoryId(ChapterPlanAggregate chapterPlanAggregate) {
        // 避免极端情况下生成位数小于最低位数13位，改最低限制为10位
        String storyId = chapterPlanAggregate.getStoryId();
        if (storyId == null || !storyId.matches("^story-\\d{10,19}$")) {
            chapterPlanAggregate.setStoryId("story-" + SNOWFLAKE_ID_WORKER.nextId());
        }
    }

    @Resource
    private IStoryRepository storyRepository;

    @Override
    protected StoryGenerateResultAggregate doApply(ArmoryCommandEntity requestParameter, DefaultArmoryFactory.DynamicContext dynamicContext) throws Exception {
        log.info("装配 PersistChapterPlanNode - 保存批次计划、生成记录及待写状态");

        ChapterPlanAggregate chapterPlanAggregate = dynamicContext.getChapterPlanAggregate();
        if (dynamicContext.getPendingChapterReason() != null
                || dynamicContext.getChapterContents() != null && dynamicContext.getChapterContents().isEmpty()
                && dynamicContext.getJob() != null
                && cn.novel.yonren.domain.novel.service.job.GenerationJob.PLAN_ADJUSTMENT_REQUIRED
                .equals(dynamicContext.getJob().getCurrentStage())) {
            // 滚动规划可能在初始检查点之后才追加本章。只补写运行计划，不发布未提交章节。
            if (dynamicContext.getRunDir() != null && chapterPlanAggregate != null) {
                storyRepository.writeChapterPlan(dynamicContext.getRunDir(), chapterPlanAggregate);
            }
            Path existing = dynamicContext.getStoryDir();
            return StoryGenerateResultAggregate.builder().chapterPlanAggregate(chapterPlanAggregate)
                    .pendingChapterReason(dynamicContext.getPendingChapterReason())
                    .storyDirName(existing == null ? null : existing.getFileName().toString()).build();
        }
        boolean miniArc = cn.novel.yonren.domain.novel.model.valobj.work.PlanningMode.isMiniArc(
                dynamicContext.getPlanningMode());
        if (chapterPlanAggregate == null) {
            chapterPlanAggregate = ChapterPlanAggregate.builder().chapters(new java.util.ArrayList<>()).build();
            dynamicContext.setChapterPlanAggregate(chapterPlanAggregate);
        }
        ensureStoryId(chapterPlanAggregate);
        if (chapterPlanAggregate.getChapters() == null) {
            chapterPlanAggregate.setChapters(new java.util.ArrayList<>());
        }

        // 逐章检查点已创建并写过的目录直接复用（幂等覆盖写），未创建时（目录早期失败）兜底新建
        Path storyDir = dynamicContext.getStoryDir() != null
                ? dynamicContext.getStoryDir() : storyRepository.createStoryDirectory();
        storyRepository.writeStoryBible(storyDir, requestParameter);
        // 首次确立完结上限/规划模式：sticky cap 幂等落盘（文件已存在时不覆盖上限，后续请求不可抬高）
        if (dynamicContext.getMaxChapterCount() != null || miniArc) {
            storyRepository.writeStoryMeta(storyDir, new IStoryRepository.StoryMeta(
                    dynamicContext.getMaxChapterCount() == null ? 0 : dynamicContext.getMaxChapterCount(),
                    dynamicContext.getPlanningMode()));
        }
        Path runDir = dynamicContext.getRunDir() != null
                ? dynamicContext.getRunDir()
                : storyRepository.createRunDirectory(storyDir,
                        dynamicContext.getJob() == null ? null : dynamicContext.getJob().getJobId());
        dynamicContext.setRunDir(runDir);
        if (dynamicContext.getJob() != null) {
            dynamicContext.getJob().setRunDirName(runDir.getFileName().toString());
        }
        storyRepository.writeChapterPlan(runDir, chapterPlanAggregate);
        if (miniArc) {
            // 小幕各幕已通过 commitArc 原子提交；树尾只保存已交付兼容记录与运行记录，
            // 不二次发布正文、不覆盖旧模式蓝图/伏笔文件，即使中途停止也不造未提交状态。
            storyRepository.writeGenerationRecord(runDir, requestParameter, dynamicContext);
            return StoryGenerateResultAggregate.builder()
                    .chapterPlanAggregate(chapterPlanAggregate)
                    .usedPromptMap(dynamicContext.getUsedPromptMap())
                    .pendingChapterReason(dynamicContext.getPendingChapterReason())
                    .storyDirName(storyDir.getFileName().toString())
                    .build();
        }
        if (!dynamicContext.isChapterStateCommitted()) {
            storyRepository.writeChapters(storyDir, dynamicContext.getChapterContents());
            storyRepository.writeChapterSummaries(storyDir, dynamicContext.getChapterSummaries());
            storyRepository.writeVolumes(storyDir, dynamicContext.getVolumes());
            storyRepository.writeQualityDebts(storyDir, dynamicContext.getQualityDebts());
            storyRepository.writeStyleStat(storyDir, dynamicContext.getStyleStat());
            storyRepository.writeStyleFingerprints(storyDir, dynamicContext.getStyleFingerprints());
            storyRepository.writeConsistencyIndex(storyDir, dynamicContext.getConsistencyIndex());
            storyRepository.writeForeshadowSchedule(storyDir, dynamicContext.getForeshadowSchedules());
        }
        if (!dynamicContext.isChapterStateCommitted() || dynamicContext.isStageBlueprintsChangedAfterCommit()) {
            storyRepository.writeStageBlueprints(storyDir, dynamicContext.getStageBlueprints());
        }
        storyRepository.writeGenerationRecord(runDir, requestParameter, dynamicContext);

        log.info("持久化完成，storyId: {}, path: {}", chapterPlanAggregate.getStoryId(), storyDir.toAbsolutePath());

        return StoryGenerateResultAggregate.builder()
                .chapterPlanAggregate(chapterPlanAggregate)
                .usedPromptMap(dynamicContext.getUsedPromptMap())
                .storyDirName(storyDir.getFileName().toString())
                .build();
    }

    @Override
    public StrategyHandler<ArmoryCommandEntity, DefaultArmoryFactory.DynamicContext, StoryGenerateResultAggregate> get(ArmoryCommandEntity requestParameter, DefaultArmoryFactory.DynamicContext dynamicContext) throws Exception {
        return defaultStrategyHandler;
    }
}
