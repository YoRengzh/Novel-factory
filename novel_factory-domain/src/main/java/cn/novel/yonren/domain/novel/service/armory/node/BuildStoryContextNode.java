package cn.novel.yonren.domain.novel.service.armory.node;

import cn.novel.yonren.domain.framework.StrategyHandler;
import cn.novel.yonren.domain.novel.model.aggregate.StoryGenerateResultAggregate;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.AbstractArmorySupport;
import cn.novel.yonren.domain.novel.service.armory.StoryCommandAssembler;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.prompt.ChapterGoalWindowPolicy;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.regex.Pattern;

/**
 * 构建故事上下文节点：将用户输入 + yml 配置拼装成故事上下文
 */
@Service
@Slf4j
public class BuildStoryContextNode extends AbstractArmorySupport {

    @Resource
    private EnsureCharacterDecisionProfilesNode ensureCharacterDecisionProfilesNode;

    @Override
    public StrategyHandler<ArmoryCommandEntity, DefaultArmoryFactory.DynamicContext, StoryGenerateResultAggregate> get(ArmoryCommandEntity requestParameter, DefaultArmoryFactory.DynamicContext dynamicContext) {
        return ensureCharacterDecisionProfilesNode;
    }

    @Override
    public StoryGenerateResultAggregate doApply(ArmoryCommandEntity requestParameter, DefaultArmoryFactory.DynamicContext dynamicContext) throws Exception {
        log.info("装配 BuildStoryContextNode - 构建上下文");

        StoryContextEntity storyContextEntity = requestParameter.getStoryContextEntity();
        StoryVO storyVO = requestParameter.getStoryVO();
        StoryVO.Defaults defaults = (storyVO != null ? storyVO.getDefaults() : null);

        // 续写批次渲染全局总章数（历史 + 本批），避免 bible 误导
        int chapterOffset = dynamicContext.getChapterOffset();
        String chapterCountDisplay = chapterOffset > 0
                ? String.valueOf(chapterOffset + storyContextEntity.getChapterCount())
                : String.valueOf(storyContextEntity.getChapterCount());

        StringBuilder sb = new StringBuilder();

        sb.append("你是一名资深网络小说作家，请根据以下信息创作小说章节。\n")
          .append("小说名称：").append(storyContextEntity.getNovel_title()).append("\n")
          .append("小说类型：").append(storyContextEntity.getTheme()).append("\n")
          .append("小说格调：").append(storyContextEntity.getStyle()).append("\n")
          .append("世界观：").append(storyContextEntity.getWorldSetting()).append("\n")
          .append("叙述视角：").append(storyContextEntity.getPerspective()).append("\n")
          .append("目标读者：").append(storyContextEntity.getTargetAudience()).append("\n")
          .append("语气基调：").append(storyContextEntity.getTone()).append("\n")
          .append("主人公：").append(storyContextEntity.getProtagonist()).append("\n");
        // 人物档案（代词与既定事实）：规划与正文两个场景都吃这份「故事设定」，故此处渲染一次即可覆盖两处。
        // 值缺失（老故事/未声明）时整行不出现——不能给模型一个空的"主要人物"栏去猜。
        if (StringUtils.isNotBlank(storyContextEntity.getCharacterProfiles())) {
            sb.append("主要人物（代词与既定事实，全书必须一致，不得改变）\n")
              .append(storyContextEntity.getCharacterProfiles()).append("\n");
        }
        sb.append("故事概述：").append(storyContextEntity.getOutline()).append("\n")
          .append("章节数量：").append(chapterCountDisplay).append("\n")
          .append("章节总体目标：").append(ChapterGoalWindowPolicy.window(
                  storyContextEntity.getChapterGoal(), chapterOffset + 1)).append("\n");

        // 仅渲染明确声明的优势；长设定仍供旧写手路径使用，规划另有独立的短锚。
        StoryVO.StoryFeatures features = storyVO == null ? null : storyVO.getFeatures();
        String mechanismName = features != null && Boolean.TRUE.equals(features.getHasCheatMechanism())
                ? compact(StringUtils.defaultIfBlank(StoryCommandAssembler.mechanismIdentifier(
                        features.getCheatMechanismName()), "未命名金手指"), 40) : "";
        int interval = StoryCommandAssembler.effectiveCheatUsageInterval(
                features == null ? null : features.getCheatUsageInterval());
        String usage = interval == 1 ? "每章至少有一次有意义的使用"
                : "连续 " + interval + " 章内至少有一次有意义的使用";
        if (!mechanismName.isEmpty()) {
            sb.append("核心机制：故事存在金手指/系统「").append(mechanismName).append("」。\n")
              .append("写作纪律：").append(usage).append("；普通提及不计。")
              .append("外在生理和身份限制约束行动及公开表达，不抹平设定允许的内在优势。")
              .append("机制按读者理解和实际操作需要说明，既有原理不作无效复述，不限定全书解释次数。\n");
        }

        if (defaults != null) {
            sb.append("语言：").append(defaults.getLanguage()).append("\n");
        }

        dynamicContext.setStoryContextEntity(storyContextEntity);
        dynamicContext.setStoryContext(sb.toString());
        dynamicContext.setCorePremiseAnchor(corePremiseAnchor(storyContextEntity, mechanismName, usage));
        return router(requestParameter, dynamicContext);
    }

    private static String corePremiseAnchor(StoryContextEntity story, String mechanismName, String usage) {
        StringBuilder anchor = new StringBuilder();
        appendFact(anchor, "题材", story.getTheme(), 32);
        appendFact(anchor, "基调", StringUtils.defaultIfBlank(story.getTone(), story.getStyle()), 36);
        appendFact(anchor, "主人公与处境", story.getProtagonist(), 94);
        if (!mechanismName.isEmpty()) {
            anchor.append("主角核心优势：").append(mechanismName).append("；").append(usage)
                    .append("。以判断、信息差或行动影响局面，普通提及不计；不越过外在身份与身体边界。\n");
        }
        appendFact(anchor, "主线与终局方向", premisePlot(story.getOutline()), 142);
        return anchor.toString().stripTrailing();
    }

    private static final Pattern PLOT_POINT = Pattern.compile(
            "(?m)(?:^|[；;])[ \\t]*(?:[-*#]+[ \\t]*)?【?(核心矛盾|主线(?:矛盾|目标)?|终局(?:目标)?|最终目标)】?[ \\t]*[：:][ \\t]*([^\\r\\n；;]+)");

    private static String premisePlot(String outline) {
        if (StringUtils.isBlank(outline)) return "";
        String conflict = null;
        String ending = null;
        var points = PLOT_POINT.matcher(outline);
        while ((conflict == null || ending == null) && points.find()) {
            String label = points.group(1);
            String point = compact(points.group(2), 62);
            if (point.isEmpty()) continue;
            if (label.startsWith("终局") || label.equals("最终目标")) {
                if (ending == null) ending = label + "：" + point;
            } else if (conflict == null) {
                conflict = label + "：" + point;
            }
        }
        if (conflict != null && ending != null) return conflict + "；" + ending;
        if (conflict != null) return conflict;
        if (ending != null) return compact(outline, 68) + "；" + ending;
        return outline;
    }

    private static void appendFact(StringBuilder anchor, String label, String value, int maxChars) {
        String text = compact(value, maxChars);
        if (!text.isEmpty()) anchor.append(label).append('：').append(text).append('\n');
    }

    private static String compact(String text, int maxChars) {
        return StringUtils.abbreviate(StringUtils.normalizeSpace(StringUtils.defaultString(text)), maxChars);
    }
}
