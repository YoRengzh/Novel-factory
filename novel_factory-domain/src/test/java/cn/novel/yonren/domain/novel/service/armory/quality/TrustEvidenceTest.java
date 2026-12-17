package cn.novel.yonren.domain.novel.service.armory.quality;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TrustEvidenceTest {

    @Test
    void acceptsExactEvidenceInOriginalText() {
        String content = "她推开沉重的木门，门轴发出刺耳的声响。";
        assertTrue(EvidenceMatch.verify("推开沉重的木门", content));
    }

    @Test
    void acceptsNormalizedQuotationEvidence() {
        String content = "「你终于 来了。」她说，语气平静。";
        assertTrue(EvidenceMatch.verify("你终于来了", content));
    }

    @Test
    void acceptsEllipsisEvidenceWithOrderedFragments() {
        String content = "先有鸡鸣，后有犬吠，再闻钟声。";
        assertTrue(EvidenceMatch.verify("先有鸡鸣……再闻钟声", content));
    }

    @Test
    void rejectsReversedFragments() {
        String content = "先有鸡鸣，后有犬吠，再闻钟声。";
        assertFalse(EvidenceMatch.verify("再闻钟声……先有鸡鸣", content));
    }

    @Test
    void rejectsMissingFragment() {
        String content = "先有鸡鸣，后有犬吠，再闻钟声。";
        assertFalse(EvidenceMatch.verify("先有鸡鸣……此后无声", content));
    }

    @Test
    void rejectsPunctuationOnlyEvidence() {
        String content = "他点了点头，说好。";
        assertFalse(EvidenceMatch.verify("。", content));
    }

    @Test
    void rejectsWeakAnchor() {
        String content = "他点了点头，说好。";
        assertFalse(EvidenceMatch.verify("他点了点头……未发生", content));
        assertFalse(EvidenceMatch.verify("甲".repeat(50) + "乙", "甲".repeat(50)));
    }

    @Test
    void rejectsSpanBeyondLimit() {
        String content = "起点" + "乙".repeat(450) + "终点";
        assertFalse(EvidenceMatch.verify("起点……终点", content));
        assertTrue(EvidenceMatch.verify("起点……终点", content + "起点再次出现终点"));
    }
}
