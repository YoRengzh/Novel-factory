package cn.novel.yonren.domain.novel.service.armory.audit;

import cn.novel.yonren.domain.novel.service.armory.quality.EvidenceMatch;
import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** 完整事实来源与揭晓限制分开保存；提示词摘录和加审提示都不是证据池。 */
public record AuditEvidence(List<String> authorFacts, String timeAnchor, List<String> historyFacts,
                            String backstoryExcerpt, String secrecyPrompt, List<String> secrecyTerms,
                            List<String> supersededHistoryFacts) {
    private static final int AUTHOR_SOURCE_EXCERPT = 600;
    private static final int AUTHOR_EXCERPT_LIMIT = 2400;

    public AuditEvidence(List<String> authorFacts, String timeAnchor, List<String> historyFacts,
                         String backstoryExcerpt, String secrecyPrompt, List<String> secrecyTerms) {
        this(authorFacts, timeAnchor, historyFacts, backstoryExcerpt, secrecyPrompt, secrecyTerms, List.of());
    }

    public AuditEvidence {
        authorFacts = nonBlank(authorFacts);
        historyFacts = nonBlank(historyFacts);
        secrecyTerms = nonBlank(secrecyTerms);
        supersededHistoryFacts = nonBlank(supersededHistoryFacts);
    }

    boolean supersedes(String quote) {
        String normalized = EvidenceMatch.normalize(quote);
        return !normalized.isBlank() && supersededHistoryFacts.stream()
                .map(EvidenceMatch::normalize).anyMatch(normalized::equals);
    }

    static AuditEvidence legacy(String authorFacts, String ledger) {
        return new AuditEvidence(Stream.of(authorFacts).filter(StringUtils::isNotBlank).toList(), null,
                Stream.of(ledger).filter(StringUtils::isNotBlank).toList(), null, null, List.of());
    }

    Stream<String> factSources() {
        // 时序锚第二行起是写作说明，不是故事中的事实。
        return Stream.concat(Stream.concat(authorFacts.stream(), historyFacts.stream()),
                StringUtils.defaultString(timeAnchor).lines().limit(1).filter(StringUtils::isNotBlank));
    }

    public boolean hasContinuityEvidence() {
        return !authorFacts.isEmpty() || !historyFacts.isEmpty() || StringUtils.isNotBlank(timeAnchor)
                || !secrecyTerms.isEmpty();
    }

    public String authorExcerpt() {
        return StringUtils.abbreviate(authorFacts.stream()
                .map(fact -> StringUtils.abbreviate(fact, AUTHOR_SOURCE_EXCERPT))
                .collect(Collectors.joining("\n")), AUTHOR_EXCERPT_LIMIT);
    }

    private static List<String> nonBlank(List<String> values) {
        return values == null ? List.of() : values.stream().filter(StringUtils::isNotBlank).toList();
    }
}
