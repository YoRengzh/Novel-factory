package cn.novel.yonren.domain.novel.model.valobj.plan;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StoryClockTest {

    @Test
    void parsePhase_supportsAllGenresAndTraditionalTimeTerms() {
        assertEquals(StoryClock.DayPhase.DAWN, StoryClock.parsePhase("2002年正月初八清晨"));
        assertEquals(StoryClock.DayPhase.DAWN, StoryClock.parsePhase("太初历370年卯时拂晓"));
        assertEquals(StoryClock.DayPhase.MORNING, StoryClock.parsePhase("圣历712年霜月辰时上午"));
        assertEquals(StoryClock.DayPhase.NOON, StoryClock.parsePhase("副本第3天正午"));
        assertEquals(StoryClock.DayPhase.AFTERNOON, StoryClock.parsePhase("申时午后"));
        assertEquals(StoryClock.DayPhase.EVENING, StoryClock.parsePhase("日暮傍晚"));
        assertEquals(StoryClock.DayPhase.NIGHT, StoryClock.parsePhase("子时深夜"));
        assertEquals(StoryClock.DayPhase.UNSPECIFIED, StoryClock.parsePhase("某年某月"));
    }

    @Test
    void isBeforeInSameDay_comparesOrderedDayPhases() {
        StoryClock morning = StoryClock.builder().elapsedDays(1).dayPhase(StoryClock.DayPhase.MORNING).build();
        StoryClock afternoon = StoryClock.builder().elapsedDays(1).dayPhase(StoryClock.DayPhase.AFTERNOON).build();
        StoryClock unspecified = StoryClock.builder().elapsedDays(1).dayPhase(StoryClock.DayPhase.UNSPECIFIED).build();

        assertTrue(morning.isBeforeInSameDay(afternoon));
        assertFalse(afternoon.isBeforeInSameDay(morning));
        assertFalse(unspecified.isBeforeInSameDay(afternoon));
    }

    @Test
    void renderLabel_formatsCrossGenreClocksCleanly() {
        StoryClock xianxia = StoryClock.builder()
                .elapsedDays(1080)
                .dayPhase(StoryClock.DayPhase.NIGHT)
                .climateOrSeason("深秋霜降")
                .displayTime("太初历370年秋")
                .build();
        assertEquals("第 1080 天 · 夜间/深夜 · 深秋霜降（太初历370年秋）", xianxia.renderLabel());

        StoryClock fantasy = StoryClock.builder()
                .elapsedDays(4)
                .dayPhase(StoryClock.DayPhase.DAWN)
                .climateOrSeason("永冬冰原")
                .displayTime("圣历712年霜月第4日")
                .build();
        assertEquals("第 4 天 · 黎明/清晨 · 永冬冰原（圣历712年霜月第4日）", fantasy.renderLabel());
    }
}
