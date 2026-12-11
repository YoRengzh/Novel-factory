package cn.novel.yonren.domain.novel.service.armory.quality;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChapterTextMetricsTest {
    @Test
    void nullAndBlankTextHaveEmptyMetricsAndAreNotCollapsed() {
        var metrics = new ChapterTextMetrics();
        for (String text : new String[]{null, "", " \n\t"}) {
            assertEquals(0, metrics.effectiveChars(text));
            assertEquals(0, metrics.utteranceCount(text));
            assertEquals(0.0, metrics.dialogueRatio(text));
            assertFalse(metrics.isCollapsed(text));
            assertTrue(metrics.narrative(text).breathTimings().isEmpty());
        }
    }

    @Test
    void collapseUsesTheEffectiveLengthBoundaryAndCacheUsesExactText() {
        var metrics = new ChapterTextMetrics();
        String shortBody = "文".repeat(799) + "。";
        String longBody = shortBody + "字";
        assertEquals(799, metrics.effectiveChars(shortBody));
        assertEquals(800, metrics.effectiveChars(longBody));
        assertTrue(metrics.isCollapsed(shortBody));
        assertFalse(metrics.isCollapsed(longBody));
        assertSame(metrics.narrative(shortBody), metrics.narrative(new String(shortBody)));
        assertNotSame(metrics.narrative(shortBody), metrics.narrative(longBody));
    }
}
