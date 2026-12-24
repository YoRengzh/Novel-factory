package cn.novel.yonren.domain.novel.service.armory.memory;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 大纲解析器测试：使用包含代表性 chapterGoal 格式的大纲夹具，
 * 覆盖全部格式变体——单值/区间年龄、单值/区间年份、季节与上下半年后缀、无年龄段、卷头。
 * 通用性验收：完全无结构的自由大纲解析为空（fail-soft），消费端自动豁免。
 */
class OutlineSegmentParserTest {

    /** 大纲夹具：覆盖卷头与全部时间标记变体 */
    private static final String REAL_CHAPTER_GOAL = """
            【卷一·巷子烟火与早慧神童】(1-90章)：1-10章 2002年（4岁） 宿醉醒来回到2002年，变成了4岁的幼童。借着孩童的身份撒泼打滚，拔掉钢笔巧妙阻止了父母签下导致前世破产的亲戚担保合同；11-20章 2003年（5岁） 充分利用幼年大脑发育的黄金时期汲取数理基础；31-40章 2005-2006年（7-8岁） 小学中年级，自学高中数学与算法基础；41-50章 2007年（9岁） 参加小学某数学竞赛，凭降维打击的思维夺冠，'巷子神童'名号打响；81-90章 2010年秋（12岁） 升入省重点初中，第一卷在初中蝉鸣中收尾。|| 【卷二·隐秘猎手与集训争锋】(91-180章)：141-150章 2015年（17岁） 出征国际奥林匹克（国际学科竞赛）斩获双料满分金牌；201-210章 2017年春 某量化基金在国内外证券与市场逆势暴赚；231-240章 2017年上半年 关键节点：以独立研究员身份参与到某研究机构的早期交流中。""";

    @Test
    @DisplayName("真实大纲：卷骨架 2 个、段全解析、时间标记逐项正确")
    void parse_realChapterGoal_fullyStructured() {
        OutlineSegmentParser.Outline outline = OutlineSegmentParser.parse(REAL_CHAPTER_GOAL);

        assertEquals(2, outline.volumes().size());
        assertEquals(1, outline.volumes().get(0).volumeNo());
        assertEquals(1, outline.volumes().get(0).startChapter());
        assertEquals(90, outline.volumes().get(0).endChapter());
        assertEquals(2, outline.volumes().get(1).volumeNo());
        assertEquals(91, outline.volumes().get(1).startChapter());

        // 段落齐全（夹具含 8 个章段）
        assertEquals(8, outline.segments().size());

        // 段 1-10：单值年份 + 单值年龄
        OutlineSegmentParser.OutlineSegment s1 = outline.segmentFor(5);
        assertEquals(1, s1.startChapter());
        assertEquals(10, s1.endChapter());
        assertEquals(2002, s1.yearStart());
        assertEquals(2002, s1.yearEnd());
        assertEquals(4, s1.ageStart());
        assertEquals(4, s1.ageEnd());
        assertTrue(s1.milestone().contains("担保合同"), s1.milestone());

        // 段 31-40：年份区间 + 年龄区间
        OutlineSegmentParser.OutlineSegment s3 = outline.segmentFor(35);
        assertEquals(2005, s3.yearStart());
        assertEquals(2006, s3.yearEnd());
        assertEquals(7, s3.ageStart());
        assertEquals(8, s3.ageEnd());
        assertTrue(s3.milestone().contains("高中数学"), s3.milestone());

        // 段 81-90：季节后缀进 label，年龄正常
        OutlineSegmentParser.OutlineSegment s8 = outline.segmentFor(85);
        assertEquals(2010, s8.yearStart());
        assertTrue(s8.timeLabel().contains("2010年"), s8.timeLabel());
        assertEquals(12, s8.ageStart());
        assertTrue(s8.milestone().contains("省重点初中"), s8.milestone());

        // 段 201-210：无年龄段——年龄为 null，里程碑保留
        OutlineSegmentParser.OutlineSegment noAge = outline.segmentFor(205);
        assertEquals(2017, noAge.yearStart());
        assertNull(noAge.ageStart());
        assertTrue(noAge.milestone().contains("逆势暴赚"), noAge.milestone());

        // 段 231-240：半年后缀 + 冒引导词的里程碑
        OutlineSegmentParser.OutlineSegment halfYear = outline.segmentFor(235);
        assertEquals(2017, halfYear.yearStart());
        assertTrue(halfYear.timeLabel().contains("2017年"), halfYear.timeLabel());
        assertTrue(halfYear.milestone().contains("早期交流"), halfYear.milestone());
    }

    @Test
    @DisplayName("segmentFor：段内命中、超出大纲覆盖返回 null（不冒充）")
    void segmentFor_hitsAndMisses() {
        OutlineSegmentParser.Outline outline = OutlineSegmentParser.parse(REAL_CHAPTER_GOAL);

        assertEquals(41, outline.segmentFor(45).startChapter());
        assertNull(outline.segmentFor(400), "超出大纲覆盖不得拿别的段冒充——进度对齐据此判'超出'");
        assertNull(outline.segmentFor(0));
    }

    @Test
    @DisplayName("无结构自由大纲：解析为空，消费端 fail-soft 豁免")
    void parse_freeFormOutline_returnsEmpty() {
        assertTrue(OutlineSegmentParser.parse("主角在巷子里慢慢长大，经历了许多温情的日常，最终成长为顶天立地的人。").isEmpty());
        assertTrue(OutlineSegmentParser.parse("").isEmpty());
        assertTrue(OutlineSegmentParser.parse(null).isEmpty());
    }

    @Test
    @DisplayName("部分可解析：有章号的段照常提取，其余跳过")
    void parse_partialStructure_keepsParseableSegments() {
        String mixed = "第一部分：主角觉醒。之后 5-8章 学院试炼，主角崭露头角。尾声：归乡。";
        OutlineSegmentParser.Outline outline = OutlineSegmentParser.parse(mixed);

        assertEquals(1, outline.segments().size());
        assertEquals(5, outline.segments().get(0).startChapter());
        assertEquals(8, outline.segments().get(0).endChapter());
        assertNull(outline.segments().get(0).ageStart(), "无年龄标记时为 null（不编造）");
        assertTrue(outline.segments().get(0).milestone().contains("学院试炼"));
    }

    @Test
    void parsesNumberOrdersAndCompositeTimeWithoutPhantomVolumeSegments() {
        String goal = """
                【第一卷·院子里的秘密】（1—210章｜2002年—2016年夏）
                第1-45章（2002年—2008年｜4岁至小学中期）：在老街取得第一份证据。
                46–210章 2008年秋至2016年夏（十岁至十八岁）：归家。
                【第2卷：新邻居】(第211-250章，少年篇)：211-250章 初见新邻居。
                【卷3 新门派】（251-300章）：第251-300章 进入宗门。
                【卷十一・远航】（301-350章）：301-350章 启程。
                """;
        var outline = OutlineSegmentParser.parse(goal);

        assertEquals(List.of(1, 2, 3, 11), outline.volumes().stream()
                .map(OutlineSegmentParser.OutlineVolumeSkeleton::volumeNo).toList());
        assertEquals(210, outline.volumeFor(210).endChapter());
        assertEquals("新邻居", outline.volumeFor(211).title());
        assertEquals(5, outline.segments().size(), "卷头备注不能产生幻影章段");
        var first = outline.segmentFor(1);
        assertEquals(1, first.volumeNo());
        assertEquals(45, first.endChapter());
        assertEquals(2002, first.yearStart());
        assertEquals(2008, first.yearEnd());
        assertEquals(4, first.ageStart());
        assertNull(first.ageEnd(), "小学中期不是已知岁数");
        assertEquals("（2002年—2008年｜4岁至小学中期）", first.timeLabel());
        assertEquals("在老街取得第一份证据。", first.milestone());
        var second = outline.segmentFor(46);
        assertEquals(2016, second.yearEnd());
        assertEquals(10, second.ageStart());
        assertEquals(18, second.ageEnd());
        assertTrue(second.timeLabel().contains("2016年夏"));
        assertNull(outline.volumeFor(351));
    }

    @Test
    void ignoresInvalidNumbersAndDoesNotStealDatesFromMilestoneProse() {
        var outline = OutlineSegmentParser.parse("""
                【第999999999999卷·错误】（1-10章｜说明）
                第1-10章 2002年（4岁）：整理一份2006年—2008年的旧报纸。
                【卷二·不在前卷】（11-20章）
                第21-30章 由一张2012年—2013年的病历破案（17岁时的记录）。
                """);
        assertEquals(1, outline.volumes().size());
        assertEquals(2, outline.segments().size());
        assertEquals(2002, outline.segmentFor(1).yearEnd());
        assertEquals(0, outline.segmentFor(21).volumeNo());
        assertNull(outline.segmentFor(21).yearStart());
        assertNull(outline.segmentFor(21).ageStart());
        assertTrue(outline.segmentFor(21).milestone().contains("2012年—2013年"));
    }

    @Test
    @DisplayName("卷号支持二十一至九十九，非法三字卷号安全跳过不抛 NPE")
    void parse_threeCharVolumeNumeralsAndSafeFallback() {
        String goal = "【卷二十一·新篇】（201-210章）\n201-210章（30岁）破局出关。\n"
                + "【卷十十一·错】（211-220章）\n211-220章（31岁）继续前行。";
        OutlineSegmentParser.Outline outline = OutlineSegmentParser.parse(goal);

        assertEquals(21, OutlineSegmentParser.chineseNumeral("二十一"));
        assertEquals(99, OutlineSegmentParser.chineseNumeral("九十九"));
        assertNull(OutlineSegmentParser.chineseNumeral("十十一"));
        assertEquals(1, outline.volumes().size());
        assertEquals(21, outline.volumes().get(0).volumeNo());
        assertEquals(2, outline.segments().size());
    }

    @Test
    @DisplayName("全题材元数据增强：公历无年字区间、玄幻阶段标签与自定义纪年解析，且原 9 参构造器兼容")
    void parse_extractsStageTagAndCustomEraWithoutBreakingLegacy() {
        String goal = """
                1-45章（2002年—2008年｜4岁至小学中期）：在老街安稳成长。
                46-95章（2009-2013｜小学高年级）：进入省城参加竞赛。
                96-140章（炼气期/外门）：外门打杂与初入修行。
                141-190章（筑基期/内门）：内门大比崭露头角。
                191-230章（天启元年—三年）：潜伏京城查案。
                231-280章（天启五年—十年）：入朝主政变法。
                281-320章（大衍历100年—120年）：边关历练。
                321-360章（贞观元年—五年｜长安）：初入太学。
                361-400章（小学三年级）：日常校园片段。
                """;
        OutlineSegmentParser.Outline outline = OutlineSegmentParser.parse(goal);

        var calendar1 = outline.segmentFor(10);
        assertEquals(2002, calendar1.yearStart());
        assertEquals(2008, calendar1.yearEnd());
        assertEquals(4, calendar1.ageStart());
        assertEquals("（2002年—2008年｜4岁至小学中期）", calendar1.timeLabel());
        assertEquals("2002年—2008年｜4岁至小学中期", calendar1.stageTag());

        var calendar2 = outline.segmentFor(46);
        assertEquals(2009, calendar2.yearStart());
        assertEquals(2013, calendar2.yearEnd());
        assertEquals("（2009-2013｜小学高年级）", calendar2.timeLabel());
        assertEquals("2009-2013｜小学高年级", calendar2.stageTag());

        var fantasy1 = outline.segmentFor(100);
        assertEquals("", fantasy1.timeLabel(), "无公历年/年龄时保持 timeLabel 为空以兼容旧契约");
        assertNull(fantasy1.yearStart());
        assertNull(fantasy1.ageStart());
        assertEquals("炼气期/外门", fantasy1.stageTag());
        assertNull(fantasy1.eraPrefix());

        var fantasy2 = outline.segmentFor(150);
        assertEquals("", fantasy2.timeLabel());
        assertEquals("筑基期/内门", fantasy2.stageTag());

        var era1 = outline.segmentFor(200);
        assertEquals("", era1.timeLabel());
        assertEquals("天启元年—三年", era1.stageTag());
        assertEquals("天启", era1.eraPrefix());
        assertEquals(1, era1.eraYearStart());
        assertEquals(3, era1.eraYearEnd());

        var era2 = outline.segmentFor(240);
        assertEquals("天启", era2.eraPrefix());
        assertEquals(5, era2.eraYearStart());
        assertEquals(10, era2.eraYearEnd());

        var era3 = outline.segmentFor(300);
        assertEquals("大衍历", era3.eraPrefix());
        assertEquals(100, era3.eraYearStart());
        assertEquals(120, era3.eraYearEnd());

        var era4 = outline.segmentFor(330);
        assertEquals("贞观", era4.eraPrefix());
        assertEquals(1, era4.eraYearStart());
        assertEquals(5, era4.eraYearEnd());

        var grade = outline.segmentFor(370);
        assertEquals("小学三年级", grade.stageTag());
        assertNull(grade.eraPrefix(), "「小学三年级」不得误判为自定义纪年");

        // 原 9 参构造器向后兼容
        var legacy = new OutlineSegmentParser.OutlineSegment(1, 10, 1, "2002年", 2002, 2002, 4, 4, "开局");
        assertEquals("", legacy.stageTag());
        assertNull(legacy.eraPrefix());
    }
}
