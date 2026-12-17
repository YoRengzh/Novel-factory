package cn.novel.yonren.domain.novel.model.valobj.quality;

import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import com.fasterxml.jackson.annotation.JsonInclude;

/** 到期核验的结论和连续引文，只能用于实际核验的那一版稿件。 */
public record MechanismUsageReview(String manuscriptHash, Status status,
                                   @JsonInclude(JsonInclude.Include.NON_NULL) String evidence) {

    public static final int MAX_EVIDENCE_CHARS = 40;

    public enum Status { USED, MISSING, UNKNOWN }

    public MechanismUsageReview {
        status = status == null ? Status.UNKNOWN : status;
        if (status != Status.USED) evidence = null;
    }

    public MechanismUsageReview(String manuscriptHash, Status status) {
        this(manuscriptHash, status, null);
    }

    /** 兼容只有结论的旧调用；其 USED 不具备写入新摘要所需的引文。 */
    public static MechanismUsageReview bind(ChapterManuscript manuscript, Status status) {
        return new MechanismUsageReview(manuscript.hash(), status);
    }

    public static MechanismUsageReview bind(ChapterManuscript manuscript, Status status, String evidence) {
        String quote = status == Status.USED ? locatedQuote(evidence, manuscript.content()) : null;
        return new MechanismUsageReview(manuscript.hash(),
                status == Status.USED && quote == null ? Status.UNKNOWN : status, quote);
    }

    public Status statusFor(ChapterManuscript manuscript) {
        return manuscript != null && manuscript.hash().equals(manuscriptHash) ? status : Status.UNKNOWN;
    }

    public Boolean usedFor(ChapterManuscript manuscript) {
        return switch (statusFor(manuscript)) {
            case USED -> true;
            case MISSING -> false;
            case UNKNOWN -> null;
        };
    }

    public String evidenceFor(ChapterManuscript manuscript) {
        return statusFor(manuscript) == Status.USED ? locatedQuote(evidence, manuscript.content()) : null;
    }

    /** 必须是一段短的逐字原文，不按省略号拼接或归一化标点放宽。 */
    public static String locatedQuote(String evidence, String content) {
        if (evidence == null || content == null) return null;
        String quote = evidence.strip();
        if (quote.codePointCount(0, quote.length()) > MAX_EVIDENCE_CHARS
                || quote.codePoints().filter(Character::isLetterOrDigit).limit(2).count() < 2) return null;
        return content.contains(quote) ? quote : null;
    }
}
