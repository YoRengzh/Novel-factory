package cn.novel.yonren.domain.novel.service.armory.audit;

import cn.novel.yonren.domain.novel.model.valobj.plan.FactReference;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.service.armory.plan.FactReferenceSource;
import cn.novel.yonren.domain.novel.service.armory.quality.EvidenceMatch;
import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** 完整事实来源与揭晓限制分开保存；提示词摘录和加审提示都不是证据池。 */
public record AuditEvidence(List<String> authorFacts, String timeAnchor, List<String> historyFacts,
                            String backstoryExcerpt, String secrecyPrompt, List<String> secrecyTerms,
                            List<String> supersededHistoryFacts, String mechanismDefinition,
                            Set<FactReference> verifiedPlanFacts, List<ScenePlan> verifiedScenes, String writerEnding) {
    private static final int AUTHOR_SOURCE_EXCERPT = 600;
    private static final int AUTHOR_EXCERPT_LIMIT = 2400;

    public AuditEvidence(List<String> authorFacts, String timeAnchor, List<String> historyFacts,
                         String backstoryExcerpt, String secrecyPrompt, List<String> secrecyTerms,
                         List<String> supersededHistoryFacts, String mechanismDefinition,
                         Set<FactReference> verifiedPlanFacts, List<ScenePlan> verifiedScenes) {
        this(authorFacts, timeAnchor, historyFacts, backstoryExcerpt, secrecyPrompt, secrecyTerms,
                supersededHistoryFacts, mechanismDefinition, verifiedPlanFacts, verifiedScenes, null);
    }

    public AuditEvidence(List<String> authorFacts, String timeAnchor, List<String> historyFacts,
                         String backstoryExcerpt, String secrecyPrompt, List<String> secrecyTerms,
                         List<String> supersededHistoryFacts, String mechanismDefinition,
                         Set<FactReference> verifiedPlanFacts) {
        this(authorFacts, timeAnchor, historyFacts, backstoryExcerpt, secrecyPrompt, secrecyTerms,
                supersededHistoryFacts, mechanismDefinition, verifiedPlanFacts, null);
    }

    public AuditEvidence(List<String> authorFacts, String timeAnchor, List<String> historyFacts,
                         String backstoryExcerpt, String secrecyPrompt, List<String> secrecyTerms,
                         List<String> supersededHistoryFacts, String mechanismDefinition) {
        this(authorFacts, timeAnchor, historyFacts, backstoryExcerpt, secrecyPrompt, secrecyTerms,
                supersededHistoryFacts, mechanismDefinition, null, null);
    }

    public AuditEvidence(List<String> authorFacts, String timeAnchor, List<String> historyFacts,
                         String backstoryExcerpt, String secrecyPrompt, List<String> secrecyTerms,
                         List<String> supersededHistoryFacts) {
        this(authorFacts, timeAnchor, historyFacts, backstoryExcerpt, secrecyPrompt, secrecyTerms,
                supersededHistoryFacts, null, null, null);
    }

    public AuditEvidence(List<String> authorFacts, String timeAnchor, List<String> historyFacts,
                         String backstoryExcerpt, String secrecyPrompt, List<String> secrecyTerms) {
        this(authorFacts, timeAnchor, historyFacts, backstoryExcerpt, secrecyPrompt, secrecyTerms, List.of());
    }

    public AuditEvidence {
        authorFacts = nonBlank(authorFacts);
        historyFacts = nonBlank(historyFacts);
        secrecyTerms = nonBlank(secrecyTerms);
        supersededHistoryFacts = nonBlank(supersededHistoryFacts);
        verifiedPlanFacts = verifiedPlanFacts == null ? null : Set.copyOf(verifiedPlanFacts);
        verifiedScenes = verifiedScenes == null ? null : List.copyOf(verifiedScenes);
    }

    public AuditEvidence withVerifiedPlanFacts(Set<FactReference> verified) {
        return new AuditEvidence(authorFacts, timeAnchor, historyFacts, backstoryExcerpt, secrecyPrompt,
                secrecyTerms, supersededHistoryFacts, mechanismDefinition, verified, verifiedScenes, writerEnding);
    }

    /** 仅透传已核验的事实集合与展示用场景，不改动版本绑定所使用的原始计划身份。 */
    public AuditEvidence withVerifiedPlan(FactReferenceSource.HydratedFacts hydrated) {
        if (hydrated == null || !hydrated.filteringActive()) {
            return this;
        }
        List<ScenePlan> scenes = hydrated.resolvedItem() == null ? null : hydrated.resolvedItem().getScenes();
        return new AuditEvidence(authorFacts, timeAnchor, historyFacts, backstoryExcerpt, secrecyPrompt,
                secrecyTerms, supersededHistoryFacts, mechanismDefinition, hydrated.verifiedReferences(), scenes, writerEnding);
    }

    public AuditEvidence withWriterEnding(String ending) {
        return new AuditEvidence(authorFacts, timeAnchor, historyFacts, backstoryExcerpt, secrecyPrompt,
                secrecyTerms, supersededHistoryFacts, mechanismDefinition, verifiedPlanFacts, verifiedScenes,
                StringUtils.defaultString(ending));
    }

    String endingForAudit(String original) {
        return writerEnding == null ? original : writerEnding;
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

    public boolean checksMechanismUsage() {
        return StringUtils.isNotBlank(mechanismDefinition);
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
