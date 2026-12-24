package cn.novel.yonren.domain.novel.model.valobj.plan;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 章间承接与开尾姿态契约（全题材通用）。
 *
 * <p>用于在规划期显式约定本章与上一章的时间关系、承接锚点以及开篇/收尾手法，
 * 避免长文陷入“每章次日清晨重启 + 景物白描开头 + 余韵套话收尾”的碎片化循环。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChapterContinuity {

    public enum ContinuityMode {
        /** 无缝紧接上章最后一刻或同一动作/对话的延续 */
        IMMEDIATE,
        /** 同一天内顺延到下一时段或下一件事 */
        SAME_DAY,
        /** 跨日/跨月/跨年跳接（必须配合 deltaDays >= 1） */
        TIME_SKIP
    }

    public enum OpeningMove {
        /** 动作或事件中段直接切入 */
        ACTION_IN_PROGRESS,
        /** 直接对白或即时回应切入 */
        DIALOGUE_FIRST,
        /** 紧承上章结果的即时反应或处置 */
        REACTION_CONSEQUENCE,
        /** 环境/氛围白描起手（禁止连续使用） */
        SCENE_ATMOSPHERE,
        /** 仅 TIME_SKIP 可用：极简交代时间跨度后直落行动 */
        TIME_BRIDGE
    }

    public enum ClosingMove {
        /** 动作或危机截断（强锁下章 IMMEDIATE） */
        CLIFFHANGER_ACTION,
        /** 未完话头或抛出质疑/条件（强锁下章 IMMEDIATE） */
        UNRESOLVED_DIALOGUE,
        /** 当场落定新行动、交易或出发 */
        CONCRETE_DECISION,
        /** 局势异变或新线索露头 */
        REVEAL_OR_SHIFT,
        /** 景物/声音/情绪余韵收尾（禁止连续使用） */
        AMBIENT_AFTERGLOW
    }

    /** 本章与上一章的时间承接方式 */
    private ContinuityMode mode;

    /** 相对上一章跨过的天数（IMMEDIATE/SAME_DAY 为 0，TIME_SKIP >= 1）；旧链路兼容派生值 */
    private Integer deltaDays;

    /**
     * 小幕模式的确定性时钟字段：本章开场距上章末的天数偏移（0 表示紧接/同日）。
     * 与 {@link #spanDays} 同时出现时由程序直接累加，不再叠加 deltaDays。
     */
    private Integer startOffsetDays;

    /** 小幕模式：本章内部跨过的天数（0 表示章内不跨日）。 */
    private Integer spanDays;

    /** 本章起始时段 */
    private StoryClock.DayPhase startPhase;

    /** 本章结束时段 */
    private StoryClock.DayPhase endPhase;

    /** 当前气候或季节锚（可继承上章） */
    private String climateOrSeason;

    /** 世界内展示时间文本（历法自定） */
    private String displayTime;

    /** 明确声明跨地域迁徙、阵法换境或季节剧变时为 true，豁免短期气候突变校验 */
    private Boolean climateShiftDeclared;

    /** 第 2 章起必填：从上章结尾直接承接的具体人/物/动作/未完局势 */
    private String carryoverAnchor;

    /** 本章开篇手法 */
    private OpeningMove openingMove;

    /** 本章收尾手法 */
    private ClosingMove closingMove;
}
