package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate;

import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 时间排期验收测试：日期解析、相对链式推算、欠账计算、单调性校验。
 *
 * 夹具取自**生产实测**：238-242 章的计划合计推进 59 天，而摘要记录的时点只走 16 天，
 * 缺口 73%。此前三道关全部失效（单调性只写在提示词、审计只记 MINOR、写手看到的是"允许推进"），
 * 所以这个缺口从未被发现。
 */
class TimeAdvanceChecksTest {

    private static ChapterSummaryEntity summary(int chapterNo, String timePoint) {
        ChapterSummaryEntity s = new ChapterSummaryEntity();
        s.setChapterNo(chapterNo);
        s.setTimePoint(timePoint);
        return s;
    }

    private static ChapterPlanItemEntity plan(int chapterNo, String timeAdvance) {
        return ChapterPlanItemEntity.builder().chapterNo(chapterNo).timeAdvance(timeAdvance).build();
    }

    // ===== StoryDate：绝对日期解析 =====

    @Test
    void parseAbsolute_fullYmd() {
        StoryDate d = StoryDate.parseAbsolute("推进4天，至2012年7月7日晚上", null);

        assertEquals(2012, d.year());
        assertEquals(7, d.month());
        assertEquals(7, d.day());
    }

    @Test
    void yearMonthAloneCannotEstablishACalendarDay() {
        assertNull(StoryDate.parseAbsolute("2012年8月", null));
        assertNull(StoryDate.parseAbsolute("2012年8月下旬", StoryDate.of(2012, 7, 4)));
    }

    @Test
    void parseAbsolute_monthDayUsesBaseYear() {
        StoryDate base = StoryDate.of(2012, 7, 4);

        StoryDate d = StoryDate.parseAbsolute("7月20日清晨", base);

        assertEquals(2012, d.year(), "月日写法用基准年份补全");
        assertEquals(7, d.month());
        assertEquals(20, d.day());
    }

    @Test
    void parseAbsolute_returnsNullWhenNoDate() {
        assertNull(StoryDate.parseAbsolute("当日傍晚六点过后", null));
        assertNull(StoryDate.parseAbsolute("", null));
        assertNull(StoryDate.parseAbsolute(null, null));
    }

    // ===== 模糊日期一律拒绝（评审修正：此前会编造假日期）=====

    /**
     * 模糊日期不应从基准拼造具体时点；宁可跳过验收，也不使用假值判违规。
     */
    @Test
    void parseAbsolute_rejectsFuzzyDates() {
        StoryDate base = StoryDate.of(2002, 7, 17);

        assertNull(StoryDate.parseAbsolute("七月某日清晨", base), "'某日'不可定位");
        assertNull(StoryDate.parseAbsolute("某月中旬", base));
        assertNull(StoryDate.parseAbsolute("次年春天", base), "'次年'是相对年，本类不解析跨年相对");
        assertNull(StoryDate.parseAbsolute("2002年7月某日", base), "含'某日'整条拒绝，即使带了年份");
    }

    /** "第N天"是序数（事件后的第几天），不是从基准推进的增量——当成 +N 会编造推进 */
    @Test
    void relative_ordinalDayIsNotAdvance() {
        StoryDate base = StoryDate.of(2002, 7, 17);

        assertNull(advance(base, "第三天阻拦后约六点半"), "'第三天'是序数指示，不推进");
        assertNull(advance(base, "调离获批后第3天下午"));
        assertEquals(base, advance(base, "搬家当天上午"), "'当天' = 同日沿用");
    }

    /** 模糊词出现在相对推算里同样拒绝（评审补：相对路径与绝对路径必须同一套模糊黑名单） */
    @Test
    void relative_rejectsFuzzy() {
        StoryDate base = StoryDate.of(2002, 7, 17);
        assertEquals(StoryDate.of(2002, 7, 18), advance(base, "次日清晨"), "正常相对推算不受影响");
        assertNull(advance(base, "某日之后"), "相对路径同样拒绝模糊日期");
    }

    private StoryDate advance(StoryDate base, String text) {
        try {
            java.lang.reflect.Method m = StoryDate.class.getDeclaredMethod(
                    "advanceFromRelative", String.class, StoryDate.class);
            m.setAccessible(true);
            return (StoryDate) m.invoke(null, text, base);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // ===== StoryDate：相对表述沿链推算 =====

    /**
     * 生产实测：242 章摘要里 127 章不含年份（"次日""承接上章同日""搬家当日傍晚"）。
     * 单独看无法定位，但它们的语义恰好是"相对上一章的增量"，沿链滚就能还原成绝对日期。
     */
    @Test
    void resolveChain_reconstructsRelativeTimePoints() {
        List<ChapterSummaryEntity> summaries = List.of(
                summary(1, "2012年7月4日下午"),
                summary(2, "次日清晨"),
                summary(3, "当晚"),
                summary(4, "推进6天，至7月13日下午"),
                summary(5, "承接上章同日"));

        List<StoryDate> chain = StoryDate.resolveChain(summaries);

        assertEquals(StoryDate.of(2012, 7, 4), chain.get(0), "绝对日期是链锚点");
        assertEquals(StoryDate.of(2012, 7, 5), chain.get(1), "次日 = +1 天");
        assertEquals(StoryDate.of(2012, 7, 5), chain.get(2), "当晚 = 同日，不推进");
        // "推进6天，至7月13日下午"：既有推进量、又有明确目标日 → 目标日优先（13 日），
        // 而不是拿 7/5 再推 6 天（那会得出 7/11，与声明矛盾）
        assertEquals(StoryDate.of(2012, 7, 13), chain.get(3), "月日写法按目标日定位");
        assertEquals(StoryDate.of(2012, 7, 13), chain.get(4), "承接同日 = 沿用");
    }

    /** 无法定位的位次保留 null，不填假值——调用方据此跳过该章验收，避免拿编造日期判违规 */
    @Test
    void resolveChain_keepsNullWhenNoAnchorYet() {
        List<ChapterSummaryEntity> summaries = List.of(
                summary(1, "晚饭后，次日签合同前夜"),
                summary(2, "2012年7月4日"));

        List<StoryDate> chain = StoryDate.resolveChain(summaries);

        assertNull(chain.get(0), "链首无锚点时无法推算，保持 null");
        assertEquals(StoryDate.of(2012, 7, 4), chain.get(1));
    }

    @Test
    void plusDays_rollsOverMonthsAndYears() {
        assertEquals(StoryDate.of(2012, 8, 1), StoryDate.of(2012, 7, 30).plusDays(2));
        assertEquals(StoryDate.of(2013, 1, 1), StoryDate.of(2012, 12, 30).plusDays(2));
        // 真实历法：7 月有 31 天，不能按"每月 30 天"近似（否则 7/31 会被静默改写）
        assertEquals(StoryDate.of(2012, 8, 1), StoryDate.of(2012, 7, 31).plusDays(1));
    }

    @Test
    void daysUntil_measuresGap() {
        assertEquals(24, StoryDate.of(2012, 7, 20).daysUntil(StoryDate.of(2012, 8, 13)));
        assertEquals(-9, StoryDate.of(2012, 7, 4).daysUntil(StoryDate.of(2012, 7, 13)) * -1);
    }

    // ===== TimeAdvanceChecks：计划目标解析 =====

    @Test
    void planTarget_prefersTargetDate() {
        StoryDate d = TimeAdvanceChecks.planTarget("推进4天，至2012年7月7日晚上", null);

        assertEquals(StoryDate.of(2012, 7, 7), d);
    }

    @Test
    void planTarget_fallsBackToAnyAbsoluteDate() {
        StoryDate d = TimeAdvanceChecks.planTarget("跨月推进，2012年8月13日傍晚", null);

        assertEquals(StoryDate.of(2012, 8, 13), d);
    }

    // ===== TimeAdvanceChecks：欠账计算（生产同构）=====

    /** 生产实测 238-242：计划 59 天、正文 16 天，四章连续欠账共 87 天 */
    @Test
    void findArrears_detectsProductionGap() {
        List<ChapterSummaryEntity> summaries = new ArrayList<>(List.of(
                summary(237, "2012年7月3日晚上九点多"),
                summary(238, "2012年7月4日下午"),
                summary(239, "2012年7月4日下午（承接上章同日）"),
                summary(240, "2012年7月15日下午"),
                summary(241, "2012年7月15日下午（承接上章同日）"),
                summary(242, "2012年7月16日傍晚")));
        List<ChapterPlanItemEntity> plan = List.of(
                plan(238, "推进4天，至2012年7月7日晚上"),
                plan(239, "推进6天，至2012年7月13日下午"),
                plan(240, "推进7天，至2012年7月20日清晨"),
                plan(241, "推进24天，至2012年8月13日傍晚"),
                plan(242, "推进18天，至2012年8月31日上午"));

        List<TimeAdvanceChecks.Arrears> arrears = TimeAdvanceChecks.findArrears(plan, summaries);

        // 238：计划从 7/3 推进 4 天（tolerance=min(3, 4/2)=2），实际只到 7/4 欠 3 天 > 2 天 → 同样检出
        assertEquals(5, arrears.size(), "五章均超过各自收敛容差（min(3, declared/2)）");
        assertEquals(238, arrears.get(0).chapterNo());
        assertEquals(3, arrears.get(0).behindDays());
        assertEquals(239, arrears.get(1).chapterNo());
        assertEquals(9, arrears.get(1).behindDays());
        assertEquals(240, arrears.get(2).chapterNo());
        assertEquals(5, arrears.get(2).behindDays());
        assertEquals(241, arrears.get(3).chapterNo());
        assertEquals(29, arrears.get(3).behindDays(), "第241章计划推进24天、实际0天（7/15 → 8/13 共 29 天）");
        assertEquals(242, arrears.get(4).chapterNo());
        assertEquals(46, arrears.get(4).behindDays(), "7/16 → 8/31 共 46 天");
    }

    /** 声明推进量较小时容差随之收敛：推进4天实过1天(欠3天)必报，实过3天(欠1天)不报。 */
    @Test
    void findArrears_scalesToleranceAndResolvesRelativeMonthAdvance() {
        List<ChapterSummaryEntity> shortGapFail = List.of(
                summary(1, "2012年7月3日"),
                summary(2, "2012年7月4日"));
        List<TimeAdvanceChecks.Arrears> gapArrears = TimeAdvanceChecks.findArrears(
                List.of(plan(2, "推进4天")), shortGapFail);
        assertEquals(1, gapArrears.size(), "声明推进4天实际只过1天（欠3天 > tolerance 2）必须记账");
        assertEquals(3, gapArrears.get(0).behindDays());

        List<ChapterSummaryEntity> shortGapOk = List.of(
                summary(1, "2012年7月3日"),
                summary(2, "2012年7月6日"));
        assertTrue(TimeAdvanceChecks.findArrears(List.of(plan(2, "推进4天")), shortGapOk).isEmpty(),
                "声明推进4天实际过3天（欠1天 <= tolerance 2）不误报");

        List<ChapterSummaryEntity> monthShortfall = List.of(
                summary(1, "2012年7月1日"),
                summary(2, "2012年7月6日"));
        List<TimeAdvanceChecks.Arrears> monthArrears = TimeAdvanceChecks.findArrears(
                List.of(plan(2, "推进一个月")), monthShortfall);
        assertEquals(1, monthArrears.size(), "无绝对日期的“推进一个月”必须按上章基准解析出欠账");
        assertEquals(26, monthArrears.get(0).behindDays());

        List<ChapterSummaryEntity> monthOk = List.of(
                summary(1, "2012年7月1日"),
                summary(2, "2012年7月30日"));
        assertTrue(TimeAdvanceChecks.findArrears(List.of(plan(2, "推进一个月")), monthOk).isEmpty(),
                "推进一个月实际推进29天（差2天 <= 容差3天）不误报");
    }

    /** 欠账在容差内不报：正常创作波动（一两天）不该回灌 */
    @Test
    void findArrears_ignoresSmallDrift() {
        List<ChapterSummaryEntity> summaries = List.of(
                summary(1, "2012年7月4日"),
                summary(2, "2012年7月8日"));
        List<ChapterPlanItemEntity> plan = List.of(plan(2, "推进5天，至2012年7月9日"));

        assertTrue(TimeAdvanceChecks.findArrears(plan, summaries).isEmpty(), "欠 1 天属正常波动");
    }

    /** 正文比计划**超前**不算欠账 */
    @Test
    void findArrears_ignoresBeingAhead() {
        List<ChapterSummaryEntity> summaries = List.of(
                summary(1, "2012年7月4日"),
                summary(2, "2012年7月20日"));
        List<ChapterPlanItemEntity> plan = List.of(plan(2, "推进5天，至2012年7月9日"));

        assertTrue(TimeAdvanceChecks.findArrears(plan, summaries).isEmpty());
    }

    /** 任一侧日期无法定位时跳过，不臆造违规 */
    @Test
    void findArrears_skipsWhenUnresolvable() {
        List<ChapterSummaryEntity> summaries = List.of(summary(1, "当日傍晚"));
        List<ChapterPlanItemEntity> plan = List.of(plan(1, "推进5天，至2012年7月9日"));

        assertTrue(TimeAdvanceChecks.findArrears(plan, summaries).isEmpty());
    }

    // ===== TimeAdvanceChecks：单调性机械校验 =====


    @Test
    void validateMonotonic_detectsBackwardJump() {
        List<ChapterPlanItemEntity> plan = List.of(
                plan(1, "推进5天，至2012年7月9日"),
                plan(2, "推进3天，至2012年7月12日"),
                plan(3, "推进2天，至2012年7月8日"));

        String issue = TimeAdvanceChecks.validateMonotonic(plan);

        assertTrue(issue != null && issue.contains("第3章"), issue);
        assertTrue(issue.contains("时间线倒退"), issue);
    }

    @Test
    void validateMonotonic_allowsFlashbackWithinSameDay() {
        // 倒叙合法：第3章时间早于第2章，但只要不早于已确立时点就不算违规
        List<ChapterPlanItemEntity> plan = List.of(
                plan(1, "推进5天，至2012年7月9日"),
                plan(2, "推进3天，至2012年7月12日"),
                plan(3, "同日傍晚"));

        assertNull(TimeAdvanceChecks.validateMonotonic(plan), "同日与倒叙都合法");
    }

    @Test
    void validateMonotonic_acceptsSameDayAndForward() {
        List<ChapterPlanItemEntity> plan = List.of(
                plan(1, "推进5天，至2012年7月9日"),
                plan(2, "同日夜间"),
                plan(3, "推进3天，至2012年7月12日"));

        assertNull(TimeAdvanceChecks.validateMonotonic(plan), "同日与前进都合法");
    }

    @Test
    void validateMonotonic_skipsUnparseable() {
        List<ChapterPlanItemEntity> plan = List.of(
                plan(1, "推进5天，至2012年7月9日"),
                plan(2, "第二天清晨"),
                plan(3, "推进3天，至2012年7月12日"));

        assertNull(TimeAdvanceChecks.validateMonotonic(plan), "解析不出的章跳过，不误伤");
    }

    // ===== 回灌文案 =====

    @Test
    void arrearsNotice_namesChapterTargetAndGap() {
        List<TimeAdvanceChecks.Arrears> arrears = List.of(
                new TimeAdvanceChecks.Arrears(241, StoryDate.of(2012, 8, 13), StoryDate.of(2012, 7, 15),
                        28, "推进24天，至2012年8月13日傍晚"));

        String notice = TimeAdvanceChecks.arrearsNotice(arrears);

        assertTrue(notice.contains("第241章"), notice);
        assertTrue(notice.contains("2012年8月13日"), notice);
        assertTrue(notice.contains("欠 28 天"), notice);
    }

    @Test
    void arrearsNotice_returnsNullForEmpty() {
        assertNull(TimeAdvanceChecks.arrearsNotice(List.of()));
        assertNull(TimeAdvanceChecks.arrearsNotice(null));
    }

    @Test
    void planTarget_resolvesFromStartDateWithRelativeAdvanceAndSupportsShortTargetDate() {
        StoryDate base = StoryDate.of(2012, 7, 1);

        assertEquals(StoryDate.of(2012, 7, 7),
                TimeAdvanceChecks.planTarget("从 7 月 3 日推进 4 天", base),
                "必须以起点 7 月 3 日推进 4 天得出 7 月 7 日，不得把起点误当目标");
        assertEquals(StoryDate.of(2012, 8, 3),
                TimeAdvanceChecks.planTarget("从2012年7月3日推进1个月", base));
        assertEquals(StoryDate.of(2012, 7, 9),
                TimeAdvanceChecks.planTarget("从7月3日至7月9日", base),
                "含明确目标日至7月9日时应优先取目标日");
        assertNull(TimeAdvanceChecks.planTarget("从7月3日起", base),
                "仅有起点标记且无目标或推进增量时返回 null，不能把起点当目标");
    }

    @Test
    void overnightRangeSummaryMatchesPlanTargetEndWithoutFalseArrears() {
        ChapterSummaryEntity ch4 = new ChapterSummaryEntity();
        ch4.setChapterNo(4);
        ch4.setTimePoint("2002年5月18日深夜");

        ChapterSummaryEntity ch5 = new ChapterSummaryEntity();
        ch5.setChapterNo(5);
        ch5.setTimePoint("2002年5月18日深夜至2002年5月19日清晨");

        ChapterSummaryEntity ch6 = new ChapterSummaryEntity();
        ch6.setChapterNo(6);
        ch6.setTimePoint("2002年5月19日深夜至次日清晨");

        List<StoryDate> chain = StoryDate.resolveChain(List.of(ch4, ch5, ch6));
        assertEquals(StoryDate.of(2002, 5, 18), chain.get(0));
        assertEquals(StoryDate.of(2002, 5, 19), chain.get(1), "跨夜摘要应取结束端日期 5 月 19 日");
        assertEquals(StoryDate.of(2002, 5, 20), chain.get(2), "含相对终点『至次日清晨』应推进至 5 月 20 日");

        ChapterPlanItemEntity plan5 = new ChapterPlanItemEntity();
        plan5.setChapterNo(5);
        plan5.setTimeAdvance("2002年5月18日深夜至5月19日清晨");
        assertTrue(TimeAdvanceChecks.findArrears(List.of(plan5), List.of(ch4, ch5)).isEmpty(),
                "跨夜章计划与摘要均到达 5 月 19 日，不应误判欠 1 天");
    }

    @Test
    void unifiedDateParserHandlesAuditCounterexamplesCorrectly() {
        StoryDate anchor2002 = StoryDate.of(2002, 5, 18);

        // 1. 省略年月的日历终点 "19日" 不能被当成 "+19天" 算成 6 月 6 日
        assertEquals(StoryDate.of(2002, 5, 19),
                StoryDate.parseRangeEnd("2002年5月18日晚至19日清晨", null));
        assertEquals(StoryDate.of(2002, 5, 19),
                TimeAdvanceChecks.planTarget("2002年5月18日晚至19日清晨", null));

        // 2. 相对终点 "到次日清晨" / "至次晨" 有年份锚时计划和摘要均落 5 月 19 日
        assertEquals(StoryDate.of(2002, 5, 19),
                StoryDate.parseRangeEnd("5月18日晚到次日清晨", anchor2002));
        assertEquals(StoryDate.of(2002, 5, 19),
                TimeAdvanceChecks.planTarget("5月18日晚至次晨", anchor2002));

        // 3. 跨年区间终点 "2002年12月31日晚至1月1日" -> 2003年1月1日
        assertEquals(StoryDate.of(2003, 1, 1),
                StoryDate.parseRangeEnd("2002年12月31日晚至1月1日", null));
        assertEquals(StoryDate.of(2003, 1, 1),
                TimeAdvanceChecks.planTarget("2002年12月31日晚至1月1日", null));

        // 4. 非法历法日期 & 架空历法 & 无年份锚不强造公历日期
        assertNull(StoryDate.parseRangeEnd("2002年4月31日", null), "4月31日非法，不能静默纠偏成4月30日");
        assertNull(StoryDate.parseRangeEnd("2002年2月29日", null), "平年2月29日非法，不能静默纠偏成2月28日");
        assertNull(StoryDate.parseRangeEnd("霜月初六", null), "架空历法不能强造公历日期");
        assertNull(StoryDate.parseAbsolute("5月18日", null), "无年份锚时不能硬造2000年");
    }

    @Test
    void parseAbsolute_supportsChineseGregorianAndRejectsLunarFictionalOrFuzzy() {
        StoryDate base = StoryDate.of(2002, 6, 20);

        // 标准中文数字公历年月日与月日
        assertEquals(StoryDate.of(2002, 6, 24), StoryDate.parseAbsolute("二零零二年六月二十四日傍晚", null));
        assertEquals(StoryDate.of(2002, 6, 24), StoryDate.parseAbsolute("六月二十四日傍晚六点", base));
        assertEquals(StoryDate.of(2002, 11, 30), StoryDate.parseAbsolute("十一月三十日清晨", base));
        assertEquals(StoryDate.of(2002, 6, 24), StoryDate.parseAbsolute("公历2002年6月24日", null));
        assertNull(StoryDate.parseAbsolute("六月二十四日", null), "无年份锚时不编造年份");

        // 农历特征词、架空历法/星历与模糊词一律拒绝
        assertNull(StoryDate.parseAbsolute("正月初八清晨", base), "农历正月不可当公历");
        assertNull(StoryDate.parseAbsolute("贞观三年三月初三傍晚", base), "含初三的古风农历不可当公历");
        assertNull(StoryDate.parseAbsolute("腊月廿三夜", base), "腊月/廿不可当公历");
        assertNull(StoryDate.parseAbsolute("闰四月十二日", base), "闰月不可当公历");
        assertNull(StoryDate.parseAbsolute("星历2145年3月5日", null), "星历非公历，不得误当公历");
        assertNull(StoryDate.parseAbsolute("大衍历三百零五年春", base));
        assertNull(StoryDate.parseAbsolute("七月某日", base));
        assertNull(StoryDate.parseAbsolute("某月中旬", base));
        assertNull(StoryDate.parseAbsolute("次年春天", base));
    }

    @Test
    void parseDayOfWeek_parsesChineseWeekdays() {
        assertEquals(java.time.DayOfWeek.MONDAY, StoryDate.parseDayOfWeek("周一清晨"));
        assertEquals(java.time.DayOfWeek.WEDNESDAY, StoryDate.parseDayOfWeek("周三傍晚"));
        assertEquals(java.time.DayOfWeek.FRIDAY, StoryDate.parseDayOfWeek("星期五深夜"));
        assertEquals(java.time.DayOfWeek.SUNDAY, StoryDate.parseDayOfWeek("周日午后"));
        assertEquals(java.time.DayOfWeek.SUNDAY, StoryDate.parseDayOfWeek("星期天早上"));
        assertNull(StoryDate.parseDayOfWeek("傍晚六点"));
        assertNull(StoryDate.parseDayOfWeek(null));
    }
}
