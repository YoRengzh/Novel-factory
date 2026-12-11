package cn.novel.yonren.domain.novel.model.valobj.plan;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.apache.commons.lang3.StringUtils;

/**
 * 全题材通用叙事时钟：解耦“系统机械时钟”与“世界内展示历法”。
 *
 * <p>无论都市公历/农历、修仙太初历、西方圣历还是无限流副本天数，
 * 均统一映射为相对累计天数（{@code elapsedDays}）+ 有序时段（{@code dayPhase}）+
 * 气候/季节状态锚（{@code climateOrSeason}），支持跨题材算术单调校验。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StoryClock {

    /** 自全书开篇起累计相对天数（从 0 起步，单调不减） */
    private Integer elapsedDays;

    /** 章末所处的时段枚举 */
    private DayPhase dayPhase;

    /** 当前气候/季节状态锚（如“冬末寒意”“深秋霜降”“永冬冰原”“暴雨夜”） */
    private String climateOrSeason;

    /** 纯展示层世界内时间文本（如“2002年正月初八”“太初历370年秋”“副本第3夜”） */
    private String displayTime;

    public enum DayPhase {
        DAWN(0, "黎明/清晨"),
        MORNING(1, "上午"),
        NOON(2, "正午"),
        AFTERNOON(3, "午后"),
        EVENING(4, "傍晚"),
        NIGHT(5, "夜间/深夜"),
        UNSPECIFIED(-1, "未定");

        private final int order;
        private final String label;

        DayPhase(int order, String label) {
            this.order = order;
            this.label = label;
        }

        public int order() {
            return order;
        }

        public String label() {
            return label;
        }

        public boolean isSpecified() {
            return this != UNSPECIFIED && order >= 0;
        }
    }

    /** 兼容英文枚举名与中英文常见时段表达；无法识别时返回 UNSPECIFIED。 */
    public static DayPhase parsePhase(String raw) {
        if (StringUtils.isBlank(raw)) {
            return DayPhase.UNSPECIFIED;
        }
        String text = raw.trim();
        for (DayPhase phase : DayPhase.values()) {
            if (phase.name().equalsIgnoreCase(text)) {
                return phase;
            }
        }
        if (containsAny(text, "拂晓", "黎明", "清晨", "破晓", "鸡鸣", "天刚亮", "早起", "早朝", "寅时", "卯时", "晨雾", "晨光", "晨间", "早晨", "早点")) {
            return DayPhase.DAWN;
        }
        if (containsAny(text, "上午", "早间", "辰时", "巳时", "午前")) {
            return DayPhase.MORNING;
        }
        if (containsAny(text, "正午", "中午", "晌午", "午时", "日头正毒")) {
            return DayPhase.NOON;
        }
        if (containsAny(text, "午后", "下午", "未时", "申时", "日头偏西")) {
            return DayPhase.AFTERNOON;
        }
        if (containsAny(text, "傍晚", "黄昏", "日暮", "暮色", "酉时", "入暮", "落日", "夕阳")) {
            return DayPhase.EVENING;
        }
        if (containsAny(text, "夜间", "深夜", "夜里", "入夜", "夜晚", "夜色", "子时", "亥时", "戌时", "丑时", "半夜", "午夜", "三更", "凌晨", "月下", "摸黑", "灯下")) {
            return DayPhase.NIGHT;
        }
        if (text.contains("早")) {
            return DayPhase.DAWN;
        }
        if (text.contains("晚") || text.contains("夜")) {
            return DayPhase.NIGHT;
        }
        return DayPhase.UNSPECIFIED;
    }

    public boolean isBeforeInSameDay(StoryClock prev) {
        if (prev == null || dayPhase == null || prev.dayPhase == null) {
            return false;
        }
        if (!dayPhase.isSpecified() || !prev.dayPhase.isSpecified()) {
            return false;
        }
        return dayPhase.order() < prev.dayPhase.order();
    }

    /** 格式化渲染，供时序锚与提示词统一消费。 */
    public String renderLabel() {
        StringBuilder sb = new StringBuilder();
        int days = elapsedDays == null ? 0 : Math.max(0, elapsedDays);
        sb.append("第 ").append(days).append(" 天");
        if (dayPhase != null && dayPhase.isSpecified()) {
            sb.append(" · ").append(dayPhase.label());
        }
        if (StringUtils.isNotBlank(climateOrSeason)) {
            sb.append(" · ").append(climateOrSeason.trim());
        }
        if (StringUtils.isNotBlank(displayTime)) {
            sb.append("（").append(displayTime.trim()).append("）");
        }
        return sb.toString();
    }

    private static boolean containsAny(String text, String... tokens) {
        for (String token : tokens) {
            if (text.contains(token)) {
                return true;
            }
        }
        return false;
    }
}
