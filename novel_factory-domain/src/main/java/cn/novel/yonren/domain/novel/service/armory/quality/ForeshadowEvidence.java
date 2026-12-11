package cn.novel.yonren.domain.novel.service.armory.quality;

import java.util.regex.Pattern;

/** 伏笔裁决只接受完整的连续正文，不用账本状态的分段/截断容错。 */
public final class ForeshadowEvidence {
    public static final int MAX_QUOTE_LENGTH = 80;
    private static final String SENTENCE_BOUNDARY = "。？！.!?；;\n\r";
    private static final Pattern TERMINAL = Pattern.compile("[。？！.!?；;]+$");
    private static final Pattern UNFULFILLED = Pattern.compile(
            "没有|未曾|尚未|并未|不曾|没能|如果|假如|是否|能否|何时|打算|计划|将要|希望|准备|答应|承诺|[？?]");

    private ForeshadowEvidence() { }

    public static String locatedQuote(String quote, String manuscript) {
        if (quote == null || manuscript == null) return null;
        String value = quote.strip();
        if (value.codePointCount(0, value.length()) > MAX_QUOTE_LENGTH
                || value.codePoints().filter(Character::isLetterOrDigit).limit(2).count() < 2
                || !manuscript.contains(value)) {
            return null;
        }
        return value;
    }

    /** 直通只认完整句与显式声明一致；句中子串、意向或否定不作为回收凭据。 */
    public static boolean quotesClaim(String quote, String claim, String manuscript, boolean fulfillment) {
        if (quote == null || manuscript == null || (fulfillment && UNFULFILLED.matcher(quote).find())) return false;
        String normalized = TERMINAL.matcher(ForeshadowSpanPolicy.normalize(claim)).replaceFirst("");
        if (normalized.codePoints().filter(Character::isLetterOrDigit).limit(4).count() < 4
                || !normalized.equals(TERMINAL.matcher(ForeshadowSpanPolicy.normalize(quote)).replaceFirst(""))) return false;
        for (int at = manuscript.indexOf(quote); at >= 0; at = manuscript.indexOf(quote, at + 1)) {
            int start = at - 1;
            while (start >= 0 && (manuscript.charAt(start) == ' ' || manuscript.charAt(start) == '\t')) start--;
            int end = at + quote.length();
            while (end < manuscript.length() && (manuscript.charAt(end) == ' ' || manuscript.charAt(end) == '\t')) end++;
            if ((start < 0 || SENTENCE_BOUNDARY.indexOf(manuscript.charAt(start)) >= 0)
                    && (end == manuscript.length() || SENTENCE_BOUNDARY.indexOf(manuscript.charAt(end)) >= 0
                            || SENTENCE_BOUNDARY.indexOf(quote.charAt(quote.length() - 1)) >= 0)) return true;
        }
        return false;
    }
}
