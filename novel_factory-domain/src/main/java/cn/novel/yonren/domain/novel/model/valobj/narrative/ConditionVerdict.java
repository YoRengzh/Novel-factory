package cn.novel.yonren.domain.novel.model.valobj.narrative;

/**
 * 阶段或事件条件的四态判据结果：区分已证实、有反证、未知与互斥冲突。
 * 绝不把未出现某句台词或服务降级默认为成功或失败。
 */
public enum ConditionVerdict {
    /** 已被有效正文或权威纠错证实 */
    MET,
    /** 已被有效正文反证（路线或前置条件失效） */
    REFUTED,
    /** 证据不足、过期、缺条目或服务降级，无法判定 */
    UNKNOWN,
    /** 有效证据之间相互排斥，需定向核实 */
    CONFLICT
}
