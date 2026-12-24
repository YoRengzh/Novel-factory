package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.EvidenceSupport;
import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;


public final class ChapterMemoryText {
    private static final String CLUE_SECTION = "\n【原文线索·内容待独立确认】\n";

    private ChapterMemoryText() {
    }

    /** 剧情回顾、准入状态和原文线索。回顾本身不能作为结算依据。 */
    public static String of(ChapterSummaryEntity summary) {
        if (summary == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(StringUtils.defaultString(summary.getSummary()));
        appendStates(sb, summary.getCharacterStates());
        appendStates(sb, summary.getItemStates());
        appendStates(sb, summary.getFactionStates());
        sb.append(attributedClues(summary));
        return sb.toString();
    }

    private static void appendStates(StringBuilder sb, List<ChapterSummaryEntity.StateEntry> states) {
        if (states == null) {
            return;
        }
        for (ChapterSummaryEntity.StateEntry state : states) {
            if (FactAuthority.isWorldFact(state)) {
                sb.append("（").append(state.getName()).append("：")
                        .append(StringUtils.defaultString(state.getStatus())).append("）");
            }
        }
    }

    static String attributedClues(ChapterSummaryEntity summary) {
        Set<String> clues = new LinkedHashSet<>();
        if (summary.getPendingFacts() != null) {
            summary.getPendingFacts().stream().filter(java.util.Objects::nonNull)
                    .map(ChapterSummaryEntity.StateEntry::getEvidenceSupport).forEach(support -> addClue(clues, support));
        }
        if (summary.getPendingConsistencyFacts() != null) {
            summary.getPendingConsistencyFacts().stream().filter(java.util.Objects::nonNull)
                    .map(ChapterSummaryEntity.ConsistencyFact::getEvidenceSupport).forEach(support -> addClue(clues, support));
        }
        if (clues.isEmpty()) return "";
        return CLUE_SECTION + String.join("\n", clues.stream().limit(3).toList()) + "\n";
    }

    static String withoutClues(String text) {
        return StringUtils.substringBefore(text, CLUE_SECTION);
    }

    private static void addClue(Set<String> clues, EvidenceSupport support) {
        if (!FactAuthority.isBound(support) || FactAuthority.isWorldFact(support)) return;
        String label = switch (support.attribution()) {
            case DIRECT_STATEMENT -> "说法";
            case REPORTED -> "转述";
            case HYPOTHETICAL -> "假设";
            case INFERRED_ACTION -> "推断";
            default -> "归属待核";
        };
        String subject = StringUtils.defaultIfBlank(support.subject(), "归属未明");
        clues.add("- " + label + "（" + subject + "）原文：" + support.context());
    }
}
