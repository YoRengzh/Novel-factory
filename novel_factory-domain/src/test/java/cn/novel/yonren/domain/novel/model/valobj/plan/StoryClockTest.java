package cn.novel.yonren.domain.novel.model.valobj.plan;

import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    @Test
    void storyDate_relativeWeekdayCalculationsAndGuards() {
        // 基准：2002-06-26 周三（该自然周周一为 2002-06-24）
        StoryDate wed = StoryDate.of(2002, 6, 26);
        assertEquals(DayOfWeek.WEDNESDAY, wed.dayOfWeek());

        // 裸星期、本周、下周、下下周、N周后+星期
        assertEquals(StoryDate.of(2002, 6, 28), StoryDate.advanceFromRelative("周五傍晚", wed));
        assertEquals(StoryDate.of(2002, 6, 28), StoryDate.advanceFromRelative("本周五傍晚", wed));
        assertEquals(StoryDate.of(2002, 7, 3), StoryDate.advanceFromRelative("下周三傍晚", wed));
        assertEquals(StoryDate.of(2002, 7, 3), StoryDate.advanceFromRelative("下个星期三清晨", wed));
        assertEquals(StoryDate.of(2002, 7, 10), StoryDate.advanceFromRelative("下下周三", wed));
        assertEquals(StoryDate.of(2002, 7, 10), StoryDate.advanceFromRelative("两周后周三傍晚", wed));
        assertEquals(StoryDate.of(2002, 7, 10), StoryDate.advanceFromRelative("两周后的周三傍晚", wed));
        assertEquals(StoryDate.of(2002, 7, 10), StoryDate.advanceFromRelative("2周后周三", wed));
        assertEquals(StoryDate.of(2002, 7, 10), StoryDate.advanceFromRelative("隔两周周三", wed));

        // 周日说下周一（跨 ISO 自然周：2002-06-30 周日 -> 2002-07-01 周一）
        StoryDate sun = StoryDate.of(2002, 6, 30);
        assertEquals(DayOfWeek.SUNDAY, sun.dayOfWeek());
        assertEquals(StoryDate.of(2002, 7, 1), StoryDate.advanceFromRelative("下周一清晨", sun));

        // 跨年相对周（2002-12-29 周日 -> 下周三 = 2003-01-01）
        StoryDate yearEndSun = StoryDate.of(2002, 12, 29);
        assertEquals(DayOfWeek.SUNDAY, yearEndSun.dayOfWeek());
        assertEquals(StoryDate.of(2003, 1, 1), StoryDate.advanceFromRelative("下周三清晨", yearEndSun));

        // 显式天数 + 星期：一致采纳，冲突拒绝返回 null
        assertEquals(StoryDate.of(2002, 6, 27), StoryDate.advanceFromRelative("次日周四清晨", wed));
        assertEquals(StoryDate.of(2002, 6, 29), StoryDate.advanceFromRelative("三天后周六傍晚", wed));
        assertNull(StoryDate.advanceFromRelative("三天后周二傍晚", wed), "天数推进结果与所写星期冲突时不得编造");
        assertNull(StoryDate.advanceFromRelative("次日周五清晨", wed), "次日与所写星期冲突时不得编造");
        assertNull(StoryDate.advanceFromRelative("本周一傍晚", wed), "本周早于基准日的回退视为非法，返回 null");

        // 约定/待办语境不把未来约定当成本章末落点
        assertEquals(wed, StoryDate.advanceFromRelative("当晚约好下周三去县城", wed), "当晚同日有效，约定的下周三不得推进");
        assertNull(StoryDate.advanceFromRelative("约好下周三去县城", wed));
        assertNull(StoryDate.advanceFromRelative("定于周五签约", wed));
        assertNull(StoryDate.advanceFromRelative("约定下周三见面", wed));
        assertNull(StoryDate.advanceFromRelative("打算周五出发", wed));
        assertNull(StoryDate.advanceFromRelative("计划下周三复查", wed));
        assertNull(StoryDate.advanceFromRelative("准备下周三进城", wed));

        // 计划 plannedDelta 优先对齐裸星期
        StoryDate.RelativeWeekdayResolution plannedRes = StoryDate.resolveRelativeWeekday("周三傍晚", wed, 7);
        assertNotNull(plannedRes);
        assertEquals(StoryDate.of(2002, 7, 3), plannedRes.resolvedDate());

        // 非公历/农历不受公历星期规则干扰
        assertNull(StoryDate.resolveRelativeWeekday("太初历370年周三傍晚", wed, 0));
        assertNull(StoryDate.resolveRelativeWeekday("正月初三周五", wed, 0));
    }
}
