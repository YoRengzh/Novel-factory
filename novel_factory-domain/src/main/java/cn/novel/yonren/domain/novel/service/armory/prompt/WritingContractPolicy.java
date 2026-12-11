package cn.novel.yonren.domain.novel.service.armory.prompt;

import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.types.enums.GenreType;

import java.util.regex.Pattern;

/** 正文、审校与修订共用的作者契约，不由辅助环节追加创作任务。 */
public final class WritingContractPolicy {

    /** 权威视角分类：写手、视角渲染与审校共享同一口径。 */
    public enum PerspectiveMode {
        FIRST_PERSON,
        FIXED_LIMITED,
        MULTI_POV,
        FLEXIBLE_THIRD
    }

    private static final String NON_FIXED_POV = "(?:全知(?:视角)?|上帝视角|多视[角点]|群像(?:视角)?|双视角|(?:切换|转换)(?:叙述)?视角|穿插[^，。；]{0,20}视角)";
    private static final Pattern NON_FIXED_POV_PATTERN = Pattern.compile(NON_FIXED_POV);
    private static final Pattern NEGATED_NON_FIXED_PATTERN = Pattern.compile(
            "(?<!不)(?:严禁|禁止|禁用|不得|不能|不可|避免|不要|不许|不|非)\\s*"
                    + "(?:(?:允许|采用|使用|切换到|切换为|改用|随意|是)\\s*)*" + NON_FIXED_POV
                    + "(?:\\s*(?:或|、|和|及|与)\\s*" + NON_FIXED_POV + ")*");

    public static final String PERSPECTIVE_RULE = "按作者指定的叙述视角写作与编辑。"
            + "只有作者明确允许视角轮换，或在本场明确指定另一位视角人物，才可在独立场景切换。"
            + "固定第一人称或单一限知视角沿用当前视角人物；另起一段、章末落点和配角动作都不能单独授权切换。"
            + "切换获准时清楚标明新视角，区分读者已知与各人物所知。"
            + "其他人物私下获得的线索，若本场没有安排当前视角人物获知，只写他当下能感知的动静，"
            + "也不要临时安排回头或偷听，让他提前获知。";

    private WritingContractPolicy() { }

    public static PerspectiveMode resolvePerspectiveMode(String rawPerspective) {
        if (rawPerspective == null || rawPerspective.isBlank()) {
            return PerspectiveMode.FLEXIBLE_THIRD;
        }
        String text = rawPerspective.strip();
        if (text.contains("第一人称")) {
            return PerspectiveMode.FIRST_PERSON;
        }
        var negated = NEGATED_NON_FIXED_PATTERN.matcher(text);
        boolean prohibitsSwitching = negated.results().anyMatch(m ->
                m.group().contains("多视") || m.group().contains("切换") || m.group().contains("转换"));
        String cleaned = negated.reset().replaceAll("");
        if (NON_FIXED_POV_PATTERN.matcher(cleaned).find()) {
            return PerspectiveMode.MULTI_POV;
        }
        if (prohibitsSwitching
                || cleaned.contains("限知")
                || cleaned.contains("单视角")
                || cleaned.contains("单一视角")
                || cleaned.contains("主角视角")
                || cleaned.contains("主跟")
                || cleaned.contains("紧密视角")) {
            return PerspectiveMode.FIXED_LIMITED;
        }
        return PerspectiveMode.FLEXIBLE_THIRD;
    }

    /** 提炼 ≤ 70 字的一句清晰视角要求给写手，避免将跨卷长篇宣传文案塞进每章提示。 */
    public static String renderCompactPerspective(String rawPerspective) {
        PerspectiveMode mode = resolvePerspectiveMode(rawPerspective);
        return switch (mode) {
            case FIRST_PERSON -> "严守第一人称“我”的所见所感，只写当前经历而不越界写旁人私下内心。";
            case FIXED_LIMITED -> "严守单一主角限知视角，贴合主角情绪与感知写，旁人打算借言行流露。";
            case MULTI_POV -> "采用第三人称多视点：每场主视角清晰集中，转入他人视角时自然过渡，不写成零散流水账。";
            case FLEXIBLE_THIRD -> "采用自然流畅的第三人称叙事，场景焦点集中，不生硬跳跃全知点评。";
        };
    }

    public static String renderRegister(StoryContextEntity context) {
        GenreType genre = GenreType.match(context == null ? null : context.getTheme(),
                context == null ? null : context.getStyle());
        StringBuilder rule = new StringBuilder("【语言与语域契约】客观叙述、人物对话和内心判断须符合故事时代与世界设定；")
                .append("人物措辞符合身份、已知信息与作者风格；明确的认知超前、特殊训练或世界设定不能被年龄常识抹平。")
                .append("但内在认知超前不等于突破身体与身份边界：对外话术深度、体能动作、手部精细操作与危险物接触须贴合角色当前生理年龄与社会身份。")
                .append("复杂判断可用内心、对白、讲述或行动表达，不统一改成物件与短促口语。");
        if (context != null) {
            append(rule, "作者风格", context.getStyle());
            append(rule, "叙述视角", context.getPerspective());
            append(rule, "语气基调", context.getTone());
        }
        if (genre == GenreType.FANTASY) {
            rule.append("玄幻/仙侠题材优先使用设定内已有词汇（如灵气、阵纹、符箓、灵脉、宗门、长老、法宝）；")
                    .append("保持世界观语汇纯粹，严禁混入现代计算机网络、工程调度或工业技术术语充当客观世界名词，")
                    .append("除非本书设定明确支持；角色的现代类比也须符合已知经历与作者语域。");
        } else if (genre == GenreType.WUXIA || genre == GenreType.HISTORY || genre == GenreType.MAGIC) {
            rule.append("非现代/架空题材须保持世界观语汇纯粹，优先使用当前题材与时代设定的自有词汇，")
                    .append("严禁混入现代计算机网络、工程调度或工业技术术语充当客观世界名词，")
                    .append("除非本书设定明确支持；角色的现代类比也须符合已知经历与作者语域。");
        }
        return rule.toString();
    }

    public static String renderEditorialScope() {
        return "【编辑范围】已确认事实与作者明确设定优先，场景计划决定本次交付，通用技法不新增任务。"
                + "独处、心理、讲述、等待、环境与后果消化可以承担阅读功能；不要求固定对白、事件、代价、合作或近暴露次数。"
                + "判断依据是具体内容是否重复、矛盾或妨碍本场阅读功能，不是表达形式本身。"
                + "确认取决于角色已有信息和现场证据，不规定观察次数；结尾可未决、闭合或留有余韵。"
                + "若计划与可信事实不能同时满足，指出冲突及依据，不编造能力、材料或已发生事件来强行完成计划。";
    }

    public static String renderPerspective(String perspective) {
        StringBuilder rule = new StringBuilder(PERSPECTIVE_RULE);
        append(rule, "作者指定的叙述视角", perspective);
        return rule.toString();
    }

    /** 场景规划交给写手后，按读者已经知道的信息选择交代方式。 */
    public static String renderIntentGuidance() {
        return "【留白与克制】用场景计划组织事件，按视角人物所知交代读者还需要知道的事。"
                + "动作或对白已让读者理解人物的意图时，不必抢先报出完整计策，也不必事后再解释一遍。"
                + "可以直写有新信息的内心判断、推理、取舍、情绪变化或首次需要交代的规则。"
                + "揭晓以本章允许的程度为准，阶段目标与前情摘要不能代替当下的证据。"
                + "结尾交付了行动、结果、感受或新认识之后收住，让读者自己理解它的意义。";
    }

    private static void append(StringBuilder rule, String label, String value) {
        if (value != null && !value.isBlank()) {
            rule.append('\n').append(label).append('：').append(value);
        }
    }
}
