package cn.novel.yonren.domain.novel.model.valobj.character;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/** 决策设计不是历史事实；身份、来源和采纳状态由服务端绑定。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record CharacterDecisionProfile(String characterId, String displayName, Boolean locked,
                                       String want, String need, String fearAndDefense,
                                       String valuePriorities, String boundaries, String independentConcerns,
                                       String decisionPattern, String expressionBoundary,
                                       Source source, Adoption adoption, Integer effectiveFromChapter) {
    public enum Source { AUTHOR, MODEL_DESIGN }
    public enum Adoption { AUTHOR_CONFIRMED, AUTO_APPLIED, DRAFT }

    public CharacterDecisionProfile(String characterId, String displayName, Boolean locked,
                                    String want, String need, String fearAndDefense,
                                    String valuePriorities, String boundaries, String independentConcerns,
                                    String decisionPattern, String expressionBoundary,
                                    Source source, Adoption adoption) {
        this(characterId, displayName, locked, want, need, fearAndDefense, valuePriorities, boundaries,
                independentConcerns, decisionPattern, expressionBoundary, source, adoption, null);
    }

    public CharacterDecisionProfile(String characterId, String displayName, Boolean locked,
                                    String want, String need, String fearAndDefense,
                                    String valuePriorities, String boundaries, String independentConcerns,
                                    String decisionPattern, Source source, Adoption adoption) {
        this(characterId, displayName, locked, want, need, fearAndDefense, valuePriorities, boundaries,
                independentConcerns, decisionPattern, null, source, adoption, null);
    }

    public CharacterDecisionProfile(String displayName, Boolean locked, String want, String need,
                                    String fearAndDefense, String valuePriorities, String boundaries,
                                    String independentConcerns, String decisionPattern) {
        this(null, displayName, locked, want, need, fearAndDefense, valuePriorities, boundaries,
                independentConcerns, decisionPattern, null, null, null, null);
    }

    public CharacterDecisionProfile(String displayName, Boolean locked, String want, String need,
                                    String fearAndDefense, String valuePriorities, String boundaries,
                                    String independentConcerns, String decisionPattern, String expressionBoundary) {
        this(null, displayName, locked, want, need, fearAndDefense, valuePriorities, boundaries,
                independentConcerns, decisionPattern, expressionBoundary, null, null, null);
    }
}
