package cn.novel.yonren.domain.novel.service.armory;

import cn.novel.yonren.api.dto.StoryGenerateRequestDTO;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.types.enums.ResponseCode;
import cn.novel.yonren.types.exception.AppException;
import cn.novel.yonren.types.utils.StoryBibleParser;
import org.apache.commons.lang3.StringUtils;

import java.util.regex.Pattern;

/**
 * DTO → 领域命令装配（trigger 层工具）：同步与异步两个 controller 共用，
 * storyVO 未显式传入时用 yml 默认配置补齐；worldId 在此做入口校验（集合名约束）
 *
 * 无状态、纯函数式（静态方法 + 私有构造），因此不做 Spring Bean，
 * 避免为一次字段搬运和格式校验引入容器生命周期。
 */
public final class StoryCommandAssembler {

    /** Qdrant 集合名保守白名单：字母数字开头，1-63 位，仅字母数字/下划线/连字符 */
    static final Pattern WORLD_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_-]{0,62}$");
    private static final Pattern INLINE_CHARACTER_PROFILES = Pattern.compile("(?:^|[\\r\\n。！？；;\\s])主要人物\\s*[:：]\\s*");

    /** 兼容把「主要人物：...」粘贴在「主人公」末尾的输入，拆出独立字段避免后续截断丢失配角与既定事实。 */
    public static String[] splitProtagonistAndCharacters(String protagonist, String characterProfiles) {
        if (StringUtils.isNotBlank(characterProfiles) || StringUtils.isBlank(protagonist)) {
            return new String[]{protagonist, characterProfiles};
        }
        var matcher = INLINE_CHARACTER_PROFILES.matcher(protagonist);
        if (!matcher.find()) {
            return new String[]{protagonist, characterProfiles};
        }
        int splitStart = matcher.start();
        // 保留前面的句末标点（如句号），仅从「主要人物」标签前切开
        int labelStart = protagonist.indexOf("主要人物", splitStart);
        String cleanProtagonist = labelStart > 0 ? protagonist.substring(0, labelStart).strip() : protagonist.strip();
        String extractedCharacters = protagonist.substring(matcher.end()).strip();
        if (extractedCharacters.isEmpty()) {
            return new String[]{protagonist, characterProfiles};
        }
        return new String[]{cleanProtagonist.isEmpty() ? protagonist.strip() : cleanProtagonist, extractedCharacters};
    }

    private StoryCommandAssembler() {
    }

    public static ArmoryCommandEntity toCommand(StoryGenerateRequestDTO request, StoryProperties storyProperties) {
        String worldId = validateWorldId(request.getWorldId());

        String[] splitCast = splitProtagonistAndCharacters(request.getProtagonist(), null);
        StoryContextEntity storyContextEntity = StoryContextEntity.builder()
                .novel_title(request.getNovel_title())
                .theme(request.getTheme())
                .style(request.getStyle())
                .worldSetting(request.getWorldSetting())
                .perspective(request.getPerspective())
                .targetAudience(request.getTargetAudience())
                .tone(request.getTone())
                .protagonist(splitCast[0])
                .characterProfiles(splitCast[1])
                .outline(request.getOutline())
                .chapterGoal(request.getChapterGoal())
                .chapterCount(request.getChapterCount())
                .worldId(worldId)
                .build();
        String depthMode = cn.novel.yonren.domain.novel.model.valobj.character.CharacterDepthSettings
                .normalizeMode(request.getCharacterDepthMode());
        // OFF保留缺席，与历史序列化及basis一致；显式非OFF只在启动时冻结。
        if (!"OFF".equals(depthMode)) storyContextEntity.setCharacterDepthMode(depthMode);

        ArmoryCommandEntity command = ArmoryCommandEntity.builder()
                .storyContextEntity(storyContextEntity)
                .resumeStoryDir(request.getResumeStoryDir())
                .maxChapterCount(request.getMaxChapterCount())
                .creativeNotes(request.getCreativeNotes())
                .openingNotes(request.getOpeningNotes())
                .planningMode(request.getPlanningMode())
                .build();

        // 默认模型配置装配上移至触发层：未显式传入 storyVO 时用 yml 配置补齐
        if (command.getStoryVO() == null) {
            command.setStoryVO(storyProperties.toStoryVO());
        }
        Boolean hasCheat = request.getHasCheatMechanism();
        String mechanismName = StringUtils.stripToNull(request.getCheatMechanismName());
        Integer usageInterval = request.getCheatUsageInterval();
        if (hasCheat != null || mechanismName != null || usageInterval != null) {
            StoryVO.StoryFeatures features = new StoryVO.StoryFeatures();
            features.setHasCheatMechanism(hasCheat);
            // 首发仍保留作者原文落盘；短锚与既有续写检测只取首行标识。
            features.setCheatMechanismName(mechanismName);
            // 不能在装配时把缺省变成 3，否则部分续写请求会遮住 bible 的间隔。
            features.setCheatUsageInterval(usageInterval == null ? null : effectiveCheatUsageInterval(usageInterval));
            command.getStoryVO().setFeatures(features);
        }
        return command;
    }

    /** 续写与编辑回流共用：请求显式字段优先，缺项只从同一声明的 bible 补齐。 */
    public static void restoreStoryFeatures(StoryVO story, StoryBibleParser.Snapshot bible) {
        if (story == null || bible == null) return;
        StoryVO.StoryFeatures requested = story.getFeatures();
        Boolean hasCheat = requested == null ? null : requested.getHasCheatMechanism();
        if (hasCheat == null) hasCheat = bible.hasCheatMechanism();
        if (hasCheat == null && requested == null) return; // 老书缺声明，不因名称或间隔推断存在。

        String name = requested == null ? null : mechanismIdentifier(requested.getCheatMechanismName());
        Integer interval = requested == null ? null : requested.getCheatUsageInterval();
        if (hasCheat != null && hasCheat.equals(bible.hasCheatMechanism())) {
            if (name == null) name = bible.mechanismIdentifier();
            if (interval == null) interval = bible.cheatUsageInterval();
        }
        StoryVO.StoryFeatures restored = new StoryVO.StoryFeatures();
        restored.setHasCheatMechanism(hasCheat);
        restored.setCheatMechanismName(name);
        restored.setCheatUsageInterval(interval == null ? null : effectiveCheatUsageInterval(interval));
        story.setFeatures(restored);
    }

    /** 与 story bible 一致，只取首行名称，不把多行机制说明作为标识。 */
    public static String mechanismIdentifier(String name) {
        String text = StringUtils.stripToNull(name);
        return text == null ? null : StringUtils.stripToNull(text.split("\\R", 2)[0]);
    }

    public static int effectiveCheatUsageInterval(Integer interval) {
        return interval == null ? 3 : Math.max(1, interval);
    }

    /** 使用频率只是创作偏好。未指定时不补默认间隔。 */
    public static String mechanismUsageHint(Integer interval) {
        if (interval == null) return "按剧情需要自然体现";
        return interval <= 1 ? "建议每章自然体现" : "建议每 " + interval + " 章左右自然体现一次";
    }

    static String validateWorldId(String worldId) {
        if (worldId == null || worldId.isBlank()) {
            return null;
        }
        String trimmed = worldId.trim();
        if (!WORLD_ID_PATTERN.matcher(trimmed).matches()) {
            throw new AppException(ResponseCode.ILLEGAL_PARAMETER.getCode(),
                    "worldId 格式非法：仅允许字母数字开头、1-63 位字母数字/下划线/连字符，收到：" + worldId);
        }
        return trimmed;
    }

}
