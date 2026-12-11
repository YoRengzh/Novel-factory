package cn.novel.yonren.domain.novel.service.armory.quality;

import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.Locale;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * **伏笔稳定 ID 的形态工具（唯一实现）**：识别 {@code F7-2} / {@code [F7-2]} / {@code （F7-2）}。
 *
 * ID 由 {@code ChapterSummaryService.assignForeshadowIds} 机械分配（{@code F{埋设章号}-{章内序号}}），
 * 由账本渲染（{@code ChapterMemoryService.buildForeshadowContextListWithIds}）带前缀摆给模型，
 * 模型在 {@code foreshadowingResolved} 里**回抄** ID 完成销账。
 *
 * 为什么单独成类：三处消费端（账本核销、摘要失配检测、体检在途核销）此前各自
 * 持有形态判断，稍有差异就会让"核销成功"与"仍在途"对同一条线给出相反结论——
 * 与 {@code ForeshadowSpanPolicy.normalize} 是文本比对唯一口径同一纪律。
 */
public final class ForeshadowIds {

    /** ID 本体形态：{@code F<埋设章号>-<章内序号>}（字母大小写不敏感） */
    private static final Pattern ID_PATTERN = Pattern.compile("[Ff]\\d+-\\d+");

    /** 排期稳定编号形态：{@code S<阶段号>-<序号>}（与 F{章号}-{序号} 前缀严格隔离） */
    private static final Pattern SCHEDULE_ID_PATTERN = Pattern.compile("[Ss]\\d+(?:-\\d+)+");

    /** 排期稳定编号前缀形态：支持 {@code S1-2} / {@code [s1-2]} / {@code [S1-2] 描述} */
    private static final Pattern SCHEDULE_ID_PREFIX_PATTERN =
            Pattern.compile("^\\[?([Ss]\\d+(?:-\\d+)+)\\]?(?:\\s+.*)?$");

    /** 包含匹配最短长度门槛：避免 2–3 字通用名词（如「暗号」「钥匙」）误销唯一候选 */
    private static final int MIN_CONTAINS_LEN = 4;

    /** 非包含近似匹配最短长度门槛 */
    private static final int MIN_APPROX_LEN = 6;

    /** 非包含近似匹配最长公共连续子串下限 */
    private static final int MIN_APPROX_LCS = 4;

    /** 非包含近似匹配最长公共子序列下限 */
    private static final int MIN_APPROX_LCSQ = 6;

    /** 非包含近似匹配较短文本覆盖率下限 */
    private static final double MIN_APPROX_SHORT_RATIO = 0.75;

    /** 非包含近似匹配较长文本覆盖率下限 */
    private static final double MIN_APPROX_LONG_RATIO = 0.60;

    /** 中性正反疑问前缀：检测否定极性前先剥离，避免把「是否归还」误判成否定句 */
    private static final Pattern NEUTRAL_QUESTION_PATTERN =
            Pattern.compile("是否|能否|有无|会不会|能不能|是不是|有没有");

    /** 否定极性词：排除「不过/未来/没想到/无意识」等常见非否定搭配 */
    private static final Pattern NEGATION_PATTERN = Pattern.compile(
            "尚未|并未|未曾|未能|未获|未归|未完|未成|没有|没能|不再|不会|不能|不得|不可|不曾|不是|并非|绝非"
                    + "|否认|拒绝|放弃|取消|失败|落空|作废|(?<![是能会])不(?![过仅但如])|未(?!来)|没(?!想到)|无(?!意识|意|论|怪)");

    /** 通用相反动作对（仅用于拦截明显语义对立的事件，不含具体小说特例） */
    private static final List<OppositePair> OPPOSITE_ACTION_PAIRS = List.of(
            new OppositePair(
                    Pattern.compile("交给|交出|交予|转交|交付|交与|送给|赠予|寄放|交.{0,6}给"),
                    Pattern.compile("交还|归还|退还|返还|还给|索回|讨回|收回|取回|夺回|还.{0,6}给")),
            new OppositePair(
                    Pattern.compile("封存|保存|收藏|保留|藏匿|藏起|收好|保管|留存"),
                    Pattern.compile("销毁|毁掉|烧毁|焚毁|撕毁|砸毁|摧毁|丢弃|扔掉")),
            new OppositePair(
                    Pattern.compile("打开|开启|解锁|解封|启封"),
                    Pattern.compile("关闭|封锁|上锁|封印|锁死")),
            new OppositePair(
                    Pattern.compile("信任|结盟|合作|联手"),
                    Pattern.compile("背叛|决裂|反目|出卖")));

    private record OppositePair(Pattern forward, Pattern backward) {
        boolean conflicts(String a, String b) {
            boolean af = forward.matcher(a).find();
            boolean ab = backward.matcher(a).find();
            boolean bf = forward.matcher(b).find();
            boolean bb = backward.matcher(b).find();
            return (af && !ab && bb && !bf) || (ab && !af && bf && !bb);
        }
    }

    private ForeshadowIds() {
    }

    /**
     * 归一化 ID 形态：{@code [F7-2]} / {@code F7-2} / {@code （F7-2）} → {@code F7-2}；非 ID 返回 null。
     */
    public static String normalize(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim();
        if (v.startsWith("[") && v.endsWith("]") && v.length() > 2) {
            v = v.substring(1, v.length() - 1).trim();
        } else if (v.startsWith("（") && v.endsWith("）") && v.length() > 2) {
            v = v.substring(1, v.length() - 1).trim();
        }
        return ID_PATTERN.matcher(v).matches() ? v : null;
    }

    public static String canonicalId(String value) {
        return StringUtils.upperCase(normalize(value), Locale.ROOT);
    }

    /** 提取账本行的 ID 前缀（{@code [F7-2] 描述} → {@code F7-2}）；无前缀返回 null */
    public static String extractPrefix(String pendingLine) {
        if (StringUtils.isBlank(pendingLine) || !pendingLine.startsWith("[")) {
            return null;
        }
        int close = pendingLine.indexOf(']');
        if (close <= 1) {
            return null;
        }
        String candidate = pendingLine.substring(1, close).trim();
        return ID_PATTERN.matcher(candidate).matches() ? candidate : null;
    }

    /** 剥离账本行的 ID 前缀（{@code [F7-2] 描述} → {@code 描述}）；无前缀原样返回 */
    public static String stripPrefix(String pendingLine) {
        return extractPrefix(pendingLine) == null ? pendingLine
                : pendingLine.substring(pendingLine.indexOf(']') + 1).trim();
    }

    /**
     * 归一化排期编号：{@code [S1-2]} / {@code S1-2} / {@code （s1-2）} → {@code S1-2}；非排期编号返回 null。
     */
    public static String normalizeScheduleId(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim();
        if (v.startsWith("[") && v.endsWith("]") && v.length() > 2) {
            v = v.substring(1, v.length() - 1).trim();
        } else if (v.startsWith("（") && v.endsWith("）") && v.length() > 2) {
            v = v.substring(1, v.length() - 1).trim();
        }
        return SCHEDULE_ID_PATTERN.matcher(v).matches() ? v.toUpperCase(Locale.ROOT) : null;
    }

    /** 提取排期编号：兼容 {@code S1-2}、{@code [s1-2]} 或 {@code [S1-2] 排期描述} */
    public static String extractScheduleId(String raw) {
        String normalized = normalizeScheduleId(raw);
        if (normalized != null) {
            return normalized;
        }
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        var matcher = SCHEDULE_ID_PREFIX_PATTERN.matcher(raw.trim());
        return matcher.matches() ? matcher.group(1).toUpperCase(Locale.ROOT) : null;
    }

    private static boolean hasNegation(String text) {
        if (StringUtils.isEmpty(text)) {
            return false;
        }
        String stripped = NEUTRAL_QUESTION_PATTERN.matcher(text).replaceAll("");
        return NEGATION_PATTERN.matcher(stripped).find();
    }

    private static boolean hasSemanticConflict(String a, String b) {
        if (hasNegation(a) != hasNegation(b)) {
            return true;
        }
        for (OppositePair pair : OPPOSITE_ACTION_PAIRS) {
            if (pair.conflicts(a, b)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSafeContainsMatch(String a, String b) {
        if (a.isEmpty() || b.isEmpty() || Math.min(a.length(), b.length()) < MIN_CONTAINS_LEN) {
            return false;
        }
        if (!a.contains(b) && !b.contains(a)) {
            return false;
        }
        return !hasSemanticConflict(a, b);
    }

    private static int longestCommonSubsequence(String a, String b) {
        int m = a.length();
        int n = b.length();
        int[] prev = new int[n + 1];
        int[] curr = new int[n + 1];
        for (int i = 1; i <= m; i++) {
            char ca = a.charAt(i - 1);
            for (int j = 1; j <= n; j++) {
                curr[j] = ca == b.charAt(j - 1)
                        ? prev[j - 1] + 1
                        : Math.max(prev[j], curr[j - 1]);
            }
            int[] tmp = prev;
            prev = curr;
            curr = tmp;
        }
        return prev[n];
    }

    private static boolean isSafeApproximateMatch(String a, String b) {
        if (isSafeContainsMatch(a, b)) {
            return true;
        }
        if (a.isEmpty() || b.isEmpty()) {
            return false;
        }
        int minLen = Math.min(a.length(), b.length());
        int maxLen = Math.max(a.length(), b.length());
        if (minLen < MIN_APPROX_LEN || hasSemanticConflict(a, b)) {
            return false;
        }
        int lcs = ForeshadowSpanPolicy.longestCommonSubstring(a, b);
        if (lcs < MIN_APPROX_LCS) {
            return false;
        }
        int lcsq = longestCommonSubsequence(a, b);
        return lcsq >= MIN_APPROX_LCSQ
                && (double) lcsq / minLen >= MIN_APPROX_SHORT_RATIO
                && (double) lcsq / maxLen >= MIN_APPROX_LONG_RATIO;
    }

    /** ID 优先；缺少 ID 时优先完整描述唯一匹配，无命中时按保守护栏回退到无 ID 近似唯一匹配。 */
    public record Reference(String id, String text) {
        public Reference {
            id = StringUtils.upperCase(StringUtils.trimToNull(id), Locale.ROOT);
            text = ForeshadowSpanPolicy.normalize(text);
        }

        public static Reference parse(String raw) {
            String line = StringUtils.trimToEmpty(raw);
            String id = normalize(line);
            return id == null ? new Reference(extractPrefix(line), stripPrefix(line))
                    : new Reference(id, null);
        }

        public String key() {
            return id == null ? "text:" + text : "id:" + id;
        }

        /**
         * 核销/结算定位：带 ID 时严格只认同 ID；无 ID 时先找完整描述唯一命中，
         * 未命中再回退到无 ID 老条目的唯一安全包含匹配。
         */
        public <T> T resolve(Iterable<T> entries, Function<T, Reference> referenceOf) {
            if (id != null) {
                return new Reference(id, null).uniqueMatch(entries, referenceOf);
            }
            return matchWithFallback(entries, referenceOf, ForeshadowIds::isSafeContainsMatch);
        }

        /** 排期埋设绑定：精确层优先，未命中时允许无 ID 排期项通过保守近似唯一匹配认领。 */
        public <T> T matchPlantable(Iterable<T> entries, Function<T, Reference> referenceOf) {
            return matchWithFallback(entries, referenceOf, ForeshadowIds::isSafeApproximateMatch);
        }

        public <T> T uniqueMatch(Iterable<T> entries, Function<T, Reference> referenceOf) {
            T textMatch = null;
            boolean ambiguous = false;
            for (T entry : entries) {
                Reference other = referenceOf.apply(entry);
                if (id != null && other.id != null) {
                    if (id.equals(other.id)) return entry;
                } else if (!text.isEmpty() && text.equals(other.text)) {
                    ambiguous |= textMatch != null;
                    textMatch = entry;
                }
            }
            return ambiguous ? null : textMatch;
        }

        private <T> T matchWithFallback(Iterable<T> entries, Function<T, Reference> referenceOf,
                                        BiPredicate<String, String> fallbackMatcher) {
            T exactMatch = null;
            int exactCount = 0;
            for (T entry : entries) {
                Reference other = referenceOf.apply(entry);
                if (id != null && other.id != null) {
                    if (id.equals(other.id)) {
                        return entry;
                    }
                } else if (!text.isEmpty() && text.equals(other.text)) {
                    exactMatch = entry;
                    exactCount++;
                }
            }
            if (exactCount == 1) {
                return exactMatch;
            }
            if (exactCount > 1 || text.isEmpty()) {
                return null;
            }
            return uniqueUnidentifiedFallback(entries, referenceOf, fallbackMatcher);
        }

        private <T> T uniqueUnidentifiedFallback(Iterable<T> entries, Function<T, Reference> referenceOf,
                                                   BiPredicate<String, String> fallbackMatcher) {
            T fallbackMatch = null;
            for (T entry : entries) {
                Reference other = referenceOf.apply(entry);
                if (other.id == null && fallbackMatcher.test(text, other.text)) {
                    if (fallbackMatch != null) {
                        return null;
                    }
                    fallbackMatch = entry;
                }
            }
            return fallbackMatch;
        }
    }
}
