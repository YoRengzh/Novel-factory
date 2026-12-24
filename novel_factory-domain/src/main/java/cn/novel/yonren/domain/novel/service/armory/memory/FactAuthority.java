package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ConsistencyFact;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.StateEntry;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.Attribution;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.EvidenceSupport;
import cn.novel.yonren.domain.novel.service.armory.quality.EvidenceMatch;
import org.apache.commons.lang3.StringUtils;

/** A located quotation grants only the authority of its narrative layer. */
public final class FactAuthority {
    private static final String VERIFIED_CONTEXT = "FACT_CONTEXT_V1";
    private static final int MAX_CONTEXT_LENGTH = 600;
    private static final String OPEN_QUOTES = "“‘「『\"";
    private static final String CLOSE_QUOTES = "”’」』\"";

    private FactAuthority() { }

    public static boolean isWorldFact(StateEntry entry) {
        return entry != null && StringUtils.isNoneBlank(entry.getName(), entry.getStatus(), entry.getEvidence())
                && isWorldFact(entry.getEvidenceSupport());
    }

    /** The caller checks the chapter and manuscript hash before passing the current source. */
    public static boolean isWorldFact(StateEntry entry, String manuscript) {
        return isWorldFact(entry) && entry.getEvidenceSupport()
                .equals(bind(entry.getEvidenceSupport(), entry.getEvidence(), manuscript));
    }

    static boolean hasUnquotedSource(String evidence, String manuscript) {
        String content = normalizeManuscript(manuscript);
        EvidenceMatch.Span quote = EvidenceMatch.uniqueSpan(evidence, content);
        if (quote == null) return false;
        int start = lineStart(content, quote.start());
        String context = content.substring(start, lineEnd(content, quote.end()));
        return !intersectsDialogue(context, quote.start() - start, quote.end() - start);
    }

    public static String sourceContext(String evidence, String manuscript) {
        String content = normalizeManuscript(manuscript);
        EvidenceMatch.Span quote = EvidenceMatch.uniqueSpan(evidence, content);
        return quote == null ? null : content.substring(lineStart(content, quote.start()), lineEnd(content, quote.end())).strip();
    }

    public static boolean isWorldFact(ConsistencyFact fact) {
        return fact != null && StringUtils.isNoneBlank(fact.getSubject(), fact.getValue(), fact.getEvidence())
                && isWorldFact(fact.getEvidenceSupport());
    }

    static EvidenceSupport bindState(EvidenceSupport support, String evidence, String manuscript) {
        return bind(support, evidence, manuscript);
    }

    static EvidenceSupport bindConsistency(ConsistencyFact fact, EvidenceSupport support, String evidence,
                                           String manuscript) {
        EvidenceSupport bound = bind(support, evidence, manuscript);
        if (isWorldFact(bound) && "NUMBER".equalsIgnoreCase(fact.getType())
                && !containsNumberValue(evidence, fact.getValue())) {
            return asClue(bound.context(), bound.order());
        }
        return bound;
    }

    static boolean isWorldFact(EvidenceSupport support) {
        return isBound(support) && support.attribution() == Attribution.EXPLICIT_NARRATION;
    }

    static boolean isAttributed(EvidenceSupport support) {
        return isBound(support) && switch (support.attribution()) {
            case DIRECT_STATEMENT, REPORTED, HYPOTHETICAL, INFERRED_ACTION -> true;
            default -> false;
        };
    }

    static boolean isBound(EvidenceSupport support) {
        return support != null && VERIFIED_CONTEXT.equals(support.verification())
                && Integer.valueOf(1).equals(support.version()) && support.attribution() != null
                && support.order() != null && StringUtils.isNotBlank(support.context());
    }

    private static boolean containsNumberValue(String evidence, String value) {
        EvidenceMatch.Span span = EvidenceMatch.uniqueSpan(value, evidence);
        return span != null && (span.start() == 0 || !numericCharacter(evidence.charAt(span.start() - 1)))
                && (span.end() == evidence.length() || !numericCharacter(evidence.charAt(span.end())));
    }

    private static boolean numericCharacter(char c) {
        return Character.isDigit(c) || "零〇一二两三四五六七八九十百千万亿".indexOf(c) >= 0;
    }

    private static EvidenceSupport bind(EvidenceSupport candidate, String evidence, String manuscript) {
        manuscript = normalizeManuscript(manuscript);
        EvidenceMatch.Span quote = EvidenceMatch.uniqueSpan(evidence, manuscript);
        if (quote == null) return null;
        int start = lineStart(manuscript, quote.start());
        int end = lineEnd(manuscript, quote.end());
        if (candidate != null && Integer.valueOf(1).equals(candidate.version()) && candidate.attribution() != null
                && StringUtils.isNotBlank(candidate.subject())) {
            EvidenceMatch.Span context = EvidenceMatch.uniqueSpan(candidate.context(), manuscript);
            if (context != null && coversLines(manuscript, context, start, end)
                    && context.end() - context.start() <= MAX_CONTEXT_LENGTH) {
                String original = manuscript.substring(context.start(), context.end());
                if (original.contains(candidate.subject())
                        && (candidate.attribution() != Attribution.EXPLICIT_NARRATION
                            || !intersectsDialogue(original, quote.start() - context.start(), quote.end() - context.start()))) {
                    return new EvidenceSupport(1, candidate.attribution(), candidate.subject(), original, quote.start(),
                            null, null, null, VERIFIED_CONTEXT);
                }
            }
        }
        return end - start <= MAX_CONTEXT_LENGTH ? asClue(manuscript.substring(start, end).strip(), quote.start()) : null;
    }

    private static boolean coversLines(String manuscript, EvidenceMatch.Span context, int start, int end) {
        return (context.start() <= start || context.start() <= end && manuscript.substring(start, context.start()).isBlank())
                && (context.end() >= end || context.end() >= start && manuscript.substring(context.end(), end).isBlank())
                && manuscript.substring(lineStart(manuscript, context.start()), context.start()).isBlank()
                && manuscript.substring(context.end(), lineEnd(manuscript, context.end())).isBlank();
    }

    private static EvidenceSupport asClue(String context, int offset) {
        return new EvidenceSupport(1, Attribution.AMBIGUOUS, null, context, offset,
                null, null, null, VERIFIED_CONTEXT);
    }

    private static int lineStart(String content, int offset) {
        return content.lastIndexOf('\n', offset - 1) + 1;
    }

    private static int lineEnd(String content, int offset) {
        int end = content.indexOf('\n', offset);
        return end < 0 ? content.length() : end;
    }

    private static String normalizeManuscript(String content) {
        return StringUtils.defaultString(content).replace("\\n", "\n").stripLeading();
    }

    /** Reject a passage inside quotation punctuation without trying to infer speech from its words. */
    private static boolean intersectsDialogue(String context, int from, int to) {
        if (context.stripLeading().startsWith("—")) return true;
        var open = new java.util.ArrayDeque<Character>();
        for (int i = 0; i < to; i++) {
            char c = context.charAt(i);
            if (i >= from && (!open.isEmpty() || OPEN_QUOTES.indexOf(c) >= 0 || CLOSE_QUOTES.indexOf(c) >= 0)) return true;
            if (!open.isEmpty() && c == open.peek()) {
                open.pop();
            } else if (OPEN_QUOTES.indexOf(c) >= 0) {
                open.push(CLOSE_QUOTES.charAt(OPEN_QUOTES.indexOf(c)));
            }
        }
        return false;
    }
}
