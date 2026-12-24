package cn.novel.yonren.domain.novel.service.armory.prompt;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.service.armory.memory.OutlineSegmentParser;
import cn.novel.yonren.domain.novel.service.armory.plan.StoryPacing;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 章节带目标窗口化：只裁远章带，绝不改写带内文字；解析异常 fail-soft 返回原文。
 */
class ChapterGoalWindowPolicyTest {

    private static final String GOAL =
            "【卷一·巷子烟火与垂髫早慧】(1-90章)：1-10章 胎穿2002年；11-20章 学龄前日常；"
                    + "21-30章 拜师启蒙；31-40章 世界杯之夜；41-50章 某数学竞赛；"
                    + "51-60章 置产；61-70章 某世家变故；71-80章 越级联赛；81-90章 升入初中。"
                    + "|| 【卷二·鲜衣怒马与集训争锋】(91-180章)：91-100章 初中日常；101-110章 越级联赛；"
                    + "111-120章 冬令营；121-130章 集训队群像；"
                    + "|| 【卷三·象牙塔暗涌与量化江湖】(181-270章)：181-190章 宿舍日常；191-200章 量化系统。";

    @Test
    void windowKeepsCurrentAndUpcomingBandsDropsDistantVolumes() {
        String windowed = ChapterGoalWindowPolicy.window(GOAL, 26);

        assertTrue(windowed.contains("21-30章 拜师启蒙"), "当前带必须保留");
        assertTrue(windowed.contains("31-40章 世界杯之夜"), "前瞻窗口内的带必须保留");
        assertTrue(windowed.contains("【卷一"), "本段所属卷的卷头必须保留");
        assertFalse(windowed.contains("71-80章"), "窗口外的远带应被裁掉");
        assertFalse(windowed.contains("【卷三"), "不重叠的远卷整体裁掉");
        assertTrue(windowed.contains("窗口化"), "追加窗口化说明，避免模型误以为全书只有这些带");
    }

    @Test
    void windowKeepsOnlyOverlappingVolumeAtVolumeBoundary() {
        String windowed = ChapterGoalWindowPolicy.window(GOAL, 95);

        assertTrue(windowed.contains("【卷二"), "进入第二卷后只保留第二卷");
        assertFalse(windowed.contains("【卷一"), "已走过的卷不再注入");
    }

    @Test
    void windowKeepsTheBookWideExperienceAfterDroppingTheFirstVolume() {
        String experience = "与主角一起从零散线索中拼出真相。";
        String windowed = ChapterGoalWindowPolicy.window(experience + GOAL, 95);

        assertTrue(windowed.startsWith(experience + "\n"));
        assertTrue(windowed.contains("【卷二"));
        assertFalse(windowed.contains("【卷一"));
    }

    @Test
    void windowReturnsOriginalWhenStructureUnrecognized() {
        String plain = "这本书讲一个孩子的成长，没有章节带结构。";
        assertEquals(plain, ChapterGoalWindowPolicy.window(plain, 26));

        assertEquals(GOAL, ChapterGoalWindowPolicy.window(GOAL, 0), "章号非法时不裁剪");
        assertNull(ChapterGoalWindowPolicy.window(null, 26));
    }

    @Test
    void windowSupportsMultiLineMultiVolumeWithVariedDashesAndPreservesPreface() {
        String multiLine = "核心基调：时代烟火里的少年成长。\n"
                + "【第一卷·弄堂岁月】（1–45章）\n"
                + "1–15章（2002年）：立足旧弄堂。\n"
                + "16~30章（2003年）：搬家与起步。\n"
                + "31—45章（2005年）：转学进阶。\n"
                + "【第二卷·大潮奔涌】（46－120章）\n"
                + "46－80章：远期商战风云。\n";

        String at20 = ChapterGoalWindowPolicy.window(multiLine, 20, 20);
        assertTrue(at20.startsWith("核心基调：时代烟火里的少年成长。\n"), at20);
        assertTrue(at20.contains("【第一卷·弄堂岁月】"), at20);
        assertTrue(at20.contains("16~30章（2003年）：搬家与起步。"), at20);
        assertTrue(at20.contains("31—45章（2005年）：转学进阶。"), "保留同卷紧邻下一段供过渡：" + at20);
        assertFalse(at20.contains("1–15章"), "已过旧段裁掉：" + at20);
        assertFalse(at20.contains("【第二卷"), "远卷必须裁掉：" + at20);
        assertFalse(at20.contains("远期商战风云"), at20);

        String at60 = ChapterGoalWindowPolicy.window(multiLine, 60, 60);
        assertTrue(at60.startsWith("核心基调：时代烟火里的少年成长。\n"), at60);
        assertTrue(at60.contains("【第二卷·大潮奔涌】"), at60);
        assertTrue(at60.contains("46－80章：远期商战风云。"), at60);
        assertFalse(at60.contains("【第一卷"), at60);
    }

    @Test
    void windowPreservesActiveSegmentAndIsolatesNextWhenBehindInCalendarAndFantasy() {
        String calendarGoal = """
                【第一卷·旧街岁月】（1-95章）
                1-45章（2002年—2008年｜4岁至小学中期）：在旧巷稳住家业。
                46-95章（2009-2013｜小学高年级）：省城奥数夺魁。
                """;
        ChapterSummaryEntity ch45 = ChapterSummaryEntity.builder()
                .chapterNo(45).timePoint("2002年冬").build();
        StoryPacing.OutlineAlignment behind = StoryPacing.align(
                OutlineSegmentParser.parse(calendarGoal), 46, List.of(ch45));

        String rendered = ChapterGoalWindowPolicy.window(calendarGoal, 46, 46, behind);

        assertTrue(rendered.contains("【当前实写所处大纲段（第1-45章）】"), rendered);
        assertTrue(rendered.contains("1-45章（2002年—2008年｜4岁至小学中期）：在旧巷稳住家业。"), rendered);
        assertTrue(rendered.contains("【后续待跃迁目标段（第46-95章，尚未进入）】"), rendered);
        assertTrue(rendered.contains("46-95章（2009-2013｜小学高年级）：省城奥数夺魁。"), rendered);
        assertTrue(rendered.indexOf("在旧巷稳住家业") < rendered.indexOf("省城奥数夺魁"), rendered);
        assertFalse(rendered.contains("已超出原章预算"), "超期章数与偏差说明统一收口到规划大纲刻度，避免重复：" + rendered);
        assertFalse(rendered.contains("优先收束并安排自然时间/阶段推进"), "段标识不附带多余行动口号：" + rendered);
        assertFalse(rendered.contains("不得将其中未到期的"), "禁塞提示统一收口到规划大纲刻度，避免重复：" + rendered);

        // 正常对齐（2009 年）与原 3 参行为完全一致
        StoryPacing.OutlineAlignment aligned = StoryPacing.align(
                OutlineSegmentParser.parse(calendarGoal), 46,
                List.of(ChapterSummaryEntity.builder().chapterNo(45).timePoint("2009年秋").build()));
        assertEquals(ChapterGoalWindowPolicy.window(calendarGoal, 46, 46),
                ChapterGoalWindowPolicy.window(calendarGoal, 46, 46, aligned));

        // 玄幻无历法阶段脱节同样保留前序段并隔离后续段
        String fantasyGoal = """
                1-45章（炼气期/外门）：外门积蓄灵石。
                46-95章（筑基期/内门）：内门秘境试炼。
                """;
        StoryPacing.OutlineAlignment fantasyBehind = StoryPacing.align(
                OutlineSegmentParser.parse(fantasyGoal), 46,
                List.of(ChapterSummaryEntity.builder().chapterNo(45).cultivationRealm("炼气六层").placePoint("外门").build()));
        String fantasyRendered = ChapterGoalWindowPolicy.window(fantasyGoal, 46, 46, fantasyBehind);
        assertTrue(fantasyRendered.contains("1-45章（炼气期/外门）：外门积蓄灵石。"), fantasyRendered);
        assertTrue(fantasyRendered.contains("【后续待跃迁目标段"), fantasyRendered);
        assertTrue(fantasyRendered.contains("46-95章（筑基期/内门）：内门秘境试炼。"), fantasyRendered);
    }
}
