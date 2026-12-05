package cn.novel.yonren.types.utils;

import java.util.function.Function;

/**
 * 模型结构化输出解析降级工具：①直接解析；②JsonRepair 修复常见 JSON 病后重解；
 * ③在前者基础上转义字符串值内裸引号后重解；④再叠加键名吞逗号修复后重解。
 * 全败返回 null，由调用方决定后续动作（重试 LLM / 抢救字段 / 抛异常 / fail-soft）。
 * 与 JsonRepair 配套：JsonRepair 负责"修复文本"，本类负责"解析降级的使用模式"
 */
public final class JsonParseFallback {

    private JsonParseFallback() {
    }

    /**
     * 四级解析降级；raw 为 null/blank 或四轮均失败时返回 null（不抛出）
     *
     * @param raw    模型原始输出
     * @param parser 解析函数（如 BeanOutputConverter::convert），异常视为解析失败
     */
    public static <T> T parse(String raw, Function<String, T> parser) {
        return parse(raw, parser, JsonRepair::repair);
    }

    /** 审校结论必须显式写完，只修格式，不补被截断的数组或对象。 */
    public static <T> T parseComplete(String raw, Function<String, T> parser) {
        return parse(raw, parser, text -> JsonRepair.cleanEnvelope(text, false));
    }

    private static <T> T parse(String raw, Function<String, T> parser, Function<String, String> repair) {
        if (raw == null || raw.isBlank() || parser == null) return null;
        T result = safely(raw, parser);
        if (result != null) return result;
        String repaired = repair.apply(raw);
        if (!repaired.equals(raw)) result = safely(repaired, parser);
        if (result != null) return result;
        String escaped = JsonRepair.escapeInteriorQuotes(repaired);
        if (!escaped.equals(repaired)) result = safely(escaped, parser);
        if (result != null) return result;
        String fixedKey = JsonRepair.fixCommaInKey(repaired);
        return fixedKey.equals(repaired) ? null : safely(JsonRepair.escapeInteriorQuotes(fixedKey), parser);
    }

    private static <T> T safely(String raw, Function<String, T> parser) {
        try {
            return parser.apply(raw);
        } catch (Exception e) {
            return null;
        }
    }

}
