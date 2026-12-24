package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ConsistencyFact;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.StateEntry;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.Attribution;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.EvidenceSupport;
import org.apache.commons.lang3.StringUtils;

/** Synthetic committed observations for tests of downstream projections. */
public final class FactAuthorityFixtures {
    private FactAuthorityFixtures() { }

    public static StateEntry observedState(String name, String status, String evidence) {
        if (StringUtils.isAnyBlank(name, status)) return new StateEntry(name, status, evidence);
        String quote = StringUtils.defaultIfBlank(evidence, status);
        String context = name + "，" + quote;
        return new StateEntry(name, status, quote, null, null, FactAuthority.bindState(candidate(name, context), quote, context));
    }

    public static StateEntry observedState(String name, String status, String evidence, String manuscript) {
        var support = FactAuthority.bindState(candidate(name, manuscript), evidence, manuscript);
        return new StateEntry(name, status, evidence, null, null, support);
    }

    public static ConsistencyFact observedFact(String type, String subject, String value, String scope, String evidence) {
        String quote = StringUtils.defaultIfBlank(evidence, value);
        if (!quote.contains(value)) quote += "，" + value;
        String context = subject + "，" + quote;
        var fact = new ConsistencyFact(type, subject, value, scope, quote);
        fact.setEvidenceSupport(FactAuthority.bindConsistency(fact, candidate(subject, context), quote, context));
        return fact;
    }

    private static EvidenceSupport candidate(String subject, String context) {
        return new EvidenceSupport(1, Attribution.EXPLICIT_NARRATION, subject, context, null, null, null, null, null);
    }
}
