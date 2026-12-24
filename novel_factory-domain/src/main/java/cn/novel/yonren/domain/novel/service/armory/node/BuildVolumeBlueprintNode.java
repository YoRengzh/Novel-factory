package cn.novel.yonren.domain.novel.service.armory.node;

import cn.novel.yonren.domain.framework.StrategyHandler;
import cn.novel.yonren.domain.novel.model.aggregate.StoryGenerateResultAggregate;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.AbstractArmorySupport;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmInvokeService;
import cn.novel.yonren.domain.novel.service.armory.memory.OutlineSegmentParser;
import cn.novel.yonren.domain.novel.service.armory.memory.RollingOutlineService;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import cn.novel.yonren.domain.novel.service.job.GenerationJob;
import org.apache.commons.lang3.StringUtils;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.types.enums.PromptScene;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 卷蓝图节点：全书长期锚（顶部一次性规划）。
 * 批次内逐章窗检查实际卷覆盖；有未覆盖的范围才补卷，卷窗独立于批次末章。
 * 卷是长期锚——仅在卷边界生成、落盘后不随进度滚动微调；生成在阶段蓝图节点之前执行，供弧锚定全局位置。
 * 卷同样按 fail-soft 处理：生成/解析失败或未配置向量记忆时，剩余章段以无卷（两段式）模式继续，不阻断生成。
 * 生成结果写入 DynamicContext，随 PersistChapterPlanNode 统一落盘 volume-blueprint.json，并幂等索引入向量记忆
 */
@Service
@Slf4j
public class BuildVolumeBlueprintNode extends AbstractArmorySupport {

    @Resource
    private BuildStageBlueprintNode buildStageBlueprintNode;

    @Resource
    private GenerateMiniArcNode generateMiniArcNode;

    @Resource
    private RollingOutlineService rollingOutlineService;

    @Resource
    private LlmInvokeService llmInvokeService;

    @Resource
    private StoryMemoryService storyMemoryService;

    @Override
    public StrategyHandler<ArmoryCommandEntity, DefaultArmoryFactory.DynamicContext, StoryGenerateResultAggregate> get(ArmoryCommandEntity requestParameter, DefaultArmoryFactory.DynamicContext dynamicContext) {
        if (cn.novel.yonren.domain.novel.model.valobj.work.PlanningMode.isMiniArc(dynamicContext.getPlanningMode())) {
            return generateMiniArcNode;
        }
        return buildStageBlueprintNode;
    }

    @Override
    public StoryGenerateResultAggregate doApply(ArmoryCommandEntity requestParameter, DefaultArmoryFactory.DynamicContext dynamicContext) throws Exception {
        log.info("装配 BuildVolumeBlueprintNode - 卷蓝图（全书长期锚）");
        prepareVolume(requestParameter, dynamicContext);
        return router(requestParameter, dynamicContext);
    }

    /**
     * 触发判断 + 逐卷链式生成 + 写入上下文（包级可见供单测绕过树路由）。
     * 判断基准是本批末章：批次跨越多卷边界时循环生成，直至卷链覆盖批次末章
     */
    void prepareVolume(ArmoryCommandEntity requestParameter, DefaultArmoryFactory.DynamicContext dynamicContext) {
        int chapterOffset = dynamicContext.getChapterOffset();
        Integer hardTotal = dynamicContext.getMaxChapterCount();
        var outline = OutlineSegmentParser.parse(requestParameter.getStoryContextEntity().getChapterGoal());
        List<VolumeBlueprintEntity> volumes = rollingOutlineService.reconcileVolumes(
                dynamicContext.getVolumes(), chapterOffset, hardTotal, outline);
        int batchEnd = chapterOffset + requestParameter.getStoryContextEntity().getChapterCount();
        if (hardTotal != null && hardTotal > 0) {
            batchEnd = Math.min(batchEnd, hardTotal);
        }
        for (int cursor = chapterOffset + 1; cursor <= batchEnd; ) {
            VolumeBlueprintEntity volume = rollingOutlineService.volumeAt(volumes, cursor);
            if (volume == null) {
                GenerationJob planJob = dynamicContext.getJob();
                if (planJob != null) {
                    planJob.checkActive();
                }
                VolumeBlueprintEntity previous = rollingOutlineService.latestVolumeOf(volumes);
                var scope = rollingOutlineService.nextVolumeScope(previous, cursor, hardTotal, outline);
                if (scope.bounds().max() < cursor) {
                    break;
                }
                volume = generateForWindow(requestParameter, dynamicContext, previous, scope);
                if (volume == null) {
                    log.warn("第 {} 章起卷蓝图生成失败，剩余章段以无卷模式继续（fail-soft）", cursor);
                    break;
                }
                volumes.add(volume);
            } else {
                log.info("卷蓝图复用：第{}卷（第{}-{}章），下一章 {}", volume.getVolumeNo(),
                        volume.getStartChapter(), volume.getEndChapter(), cursor);
            }
            if (volume.getEndChapter() >= batchEnd) {
                break;
            }
            cursor = volume.getEndChapter() + 1;
        }

        dynamicContext.setVolumes(volumes.isEmpty() ? null : volumes);
        VolumeBlueprintEntity current = rollingOutlineService.volumeAt(volumes, chapterOffset + 1);
        dynamicContext.setCurrentVolume(current);
        dynamicContext.setVolumeBlueprint(current);
    }

    /** 同一有效卷窗同时用于提示、模型结果规整和后续覆盖判断。 */
    private VolumeBlueprintEntity generateForWindow(ArmoryCommandEntity requestParameter,
                                                    DefaultArmoryFactory.DynamicContext dynamicContext,
                                                    VolumeBlueprintEntity previous,
                                                    RollingOutlineService.VolumeScope scope) {
        String prompt = cn.novel.yonren.domain.novel.service.armory.CreativeNotes
                .block(dynamicContext.getCreativeNotes())
                + rollingOutlineService.buildVolumePrompt(
                requestParameter.getStoryContextEntity(), previous, dynamicContext.getChapterSummaries(), scope);

        // Phase 4 向量方向层：按当前弧意图语义召回历史卷方向（kind=VOLUME），补足超越"直接上一卷"的远期承诺。
        // 检索失败/未配置记忆时为空，不改变 prompt 语义（fail-soft，纯增益）
        try {
            List<StoryMemoryService.RecallHit> directions = storyMemoryService.retrieveDirections(
                    requestParameter.getStoryVO() == null ? null : requestParameter.getStoryVO().getModule(),
                    dynamicContext.getStoryDir(),
                    requestParameter.getStoryContextEntity().getOutline(),
                    requestParameter.getStoryContextEntity().getWorldId());
            if (directions != null && !directions.isEmpty()) {
                StringBuilder sb = new StringBuilder(prompt);
                sb.append("\n【历史卷方向参考】（向量召回，供传承早期卷主旨/承转合承诺）\n");
                for (StoryMemoryService.RecallHit hit : directions) {
                    sb.append("- ").append(hit.text()).append("\n");
                }
                prompt = sb.toString();
            }
        } catch (Exception e) {
            log.warn("卷向量方向召回失败，已跳过（不阻断生成）：{}", e.getMessage());
        }

        StoryContextEntity storyContext = requestParameter.getStoryContextEntity();
        String volumeBrief = java.util.stream.Stream.of(
                        dynamicContext == null ? null : dynamicContext.getCreativeNotes(),
                        storyContext.getChapterGoal(),
                        storyContext.getOutline())
                .filter(StringUtils::isNotBlank)
                .map(s -> StringUtils.left(s.strip(), 180))
                .collect(java.util.stream.Collectors.joining("\n"));
        PromptContext promptContext = PromptContext.builder()
                .theme(storyContext.getTheme())
                .style(storyContext.getStyle())
                .chapterNo(scope.window().startChapter())
                .totalChapters(scope.hardTotal())
                .chapterBrief(StringUtils.trimToNull(volumeBrief))
                .build();

        Map<String, String> volumePrompts = new HashMap<>();
        String raw = llmInvokeService.invoke(requestParameter.getStoryVO(), PromptScene.VOLUME_BLUEPRINT,
                promptContext, prompt, volumePrompts);
        recordVolumePrompts(dynamicContext, volumePrompts);

        VolumeBlueprintEntity volume = rollingOutlineService.parseVolume(raw, scope);
        if (volume == null) {
            return null;
        }

        // 卷蓝图幂等索引入向量记忆（kind=VOLUME），供后续弧/卷生成检索"方向增益"
        try {
            StoryVO.Module module = requestParameter.getStoryVO() == null
                    ? null : requestParameter.getStoryVO().getModule();
            storyMemoryService.indexVolume(module, dynamicContext.getStoryDir(), volume);
        } catch (Exception e) {
            log.warn("卷向量索引失败，已跳过（不阻塞生成）：{}", e.getMessage());
        }

        log.info("卷蓝图生成：第{}卷（第{}-{}章），卷主旨：{}，弧 {} 条",
                volume.getVolumeNo(), volume.getStartChapter(), volume.getEndChapter(),
                volume.getThemeShift(), volume.getArcPlan() == null ? 0 : volume.getArcPlan().size());
        return volume;
    }

    /**
     * 卷 prompt 并入 usedPromptMap 供复盘（volume: 前缀，合并式写入——不覆盖 blueprint: 记录）
     */
    private void recordVolumePrompts(DefaultArmoryFactory.DynamicContext dynamicContext, Map<String, String> volumePrompts) {
        Map<String, String> used = dynamicContext.getUsedPromptMap() != null
                ? new HashMap<>(dynamicContext.getUsedPromptMap()) : new HashMap<>();
        volumePrompts.forEach((key, value) -> used.put("volume:" + key, value));
        dynamicContext.setUsedPromptMap(used);
    }

}