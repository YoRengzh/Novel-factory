package cn.novel.yonren.domain.novel.model.valobj.quality;

import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;

/** 到期核验的结论，只能用于实际核验的那一版稿件。 */
public record MechanismUsageReview(String manuscriptHash, Status status) {

    public enum Status { USED, MISSING, UNKNOWN }

    public static MechanismUsageReview bind(ChapterManuscript manuscript, Status status) {
        return new MechanismUsageReview(manuscript.hash(), status == null ? Status.UNKNOWN : status);
    }

    public Boolean usedFor(ChapterManuscript manuscript) {
        if (!manuscript.hash().equals(manuscriptHash) || status == null) return null;
        return switch (status) {
            case USED -> true;
            case MISSING -> false;
            case UNKNOWN -> null;
        };
    }
}
