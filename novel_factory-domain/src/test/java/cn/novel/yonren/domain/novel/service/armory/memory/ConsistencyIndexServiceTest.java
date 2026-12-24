package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ConsistencyIndexEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConsistencyIndexServiceTest {
    private final ConsistencyIndexService service = new ConsistencyIndexService();

    @Test
    void rebuildProjectsTimelineInjuryAndMechanismWithoutChangingThreeLedgers() {
        StoryVO story = new StoryVO();
        StoryVO.StoryFeatures features = new StoryVO.StoryFeatures();
        features.setHasCheatMechanism(true);
        features.setCheatMechanismName("法则解析仪");
        story.setFeatures(features);
        ChapterSummaryEntity summary = ChapterSummaryEntity.builder()
                .chapterNo(3).summary("夜探废矿").timePoint("寒潮第三日")
                .characterStates(List.of(FactAuthorityFixtures.observedState("林越", "左肩重伤，包扎后行动受限", "正文证据")))
                .itemStates(List.of(FactAuthorityFixtures.observedState("法则解析仪", "冷却中", "系统提示")))
                .cheatMechanismUsed(true)
                .build();

        ConsistencyIndexEntity index = service.rebuild(List.of(summary), story);

        assertEquals(1, index.getTimeline().size());
        assertEquals("寒潮第三日", index.getTimeline().get(0).getStoryTime());
        assertEquals(1, index.getInjuries().size());
        assertEquals("重", index.getInjuries().get(0).getSeverity());
        assertEquals(1, index.getMechanisms().size());
        assertTrue(service.cheatRuleEnabled(story));
    }

    @Test
    void cheatRuleIsDisabledWhenFeatureMissing() {
        StoryVO story = new StoryVO();
        assertFalse(service.cheatRuleEnabled(story));
        assertTrue(service.rebuild(List.of(), story).getMechanisms().isEmpty());
    }

    @Test
    void renderPromptIncludesConfirmedIndexesOnly() {
        ConsistencyIndexEntity index = ConsistencyIndexEntity.builder()
                .timeline(List.of(new ConsistencyIndexEntity.TimelineEntry("进入北境", 4, "寒潮第三日", null)))
                .build();
        assertTrue(service.renderPrompt(index).contains("寒潮第三日"));
        assertEquals("", service.renderPrompt(ConsistencyIndexEntity.builder().build()));
    }

    @Test
    void mechanismIntervalOnlyAppliesWhenExplicitlyEnabled() {
        StoryVO disabled = new StoryVO();
        assertTrue(service.mechanismUsageIssues(List.of(), disabled, 3).isEmpty());

        StoryVO enabled = new StoryVO();
        StoryVO.StoryFeatures features = new StoryVO.StoryFeatures();
        features.setHasCheatMechanism(true);
        features.setCheatMechanismName("法则解析仪");
        features.setCheatUsageInterval(3);
        enabled.setFeatures(features);
        assertEquals(1, service.mechanismUsageIssues(List.of(), enabled, 3).size());
        assertTrue(service.mechanismUsageIssues(List.of(), enabled, 4).isEmpty());
    }

    @Test
    void mechanismUseResetsThreeChapterInterval() {
        StoryVO story = new StoryVO();
        StoryVO.StoryFeatures features = new StoryVO.StoryFeatures();
        features.setHasCheatMechanism(true);
        story.setFeatures(features);
        List<ChapterSummaryEntity> summaries = List.of(
                ChapterSummaryEntity.builder().chapterNo(2).cheatMechanismUsed(true).build());
        assertTrue(service.mechanismUsageIssues(summaries, story, 4).isEmpty());
        assertEquals(1, service.mechanismUsageIssues(summaries, story, 5).size());
    }

    @Test
    void legacyUseWithoutQuoteStillCountsButMissingAndUnknownDoNotResetTheInterval() {
        var legacy = com.alibaba.fastjson2.JSON.parseObject(
                "{\"chapterNo\":2,\"cheatMechanismUsed\":true}", ChapterSummaryEntity.class);
        var history = List.of(legacy, ChapterSummaryEntity.builder().chapterNo(3).build(),
                ChapterSummaryEntity.builder().chapterNo(4).cheatMechanismUsed(false).build());
        var story = mechanismStory("回声寻路", 3);

        assertTrue(service.mechanismUsageIssues(history, story, 4).isEmpty());
        assertEquals(1, service.mechanismUsageIssues(history, story, 5).size());
        assertEquals(Boolean.TRUE, legacy.getCheatMechanismUsed());
        assertNull(legacy.getCheatMechanismEvidence());
    }

    @Test
    void mechanismIntervalOne_disablesCheckInsteadOfFlaggingEveryChapter() {
        // 间隔 1 表达规划层要求每章使用，不应由机械门禁逐字兜底，
        // 否则 gap % 1 恒为 0 会令未使用章后逐章命中，并与使用额度约束冲突。
        StoryVO story = new StoryVO();
        StoryVO.StoryFeatures features = new StoryVO.StoryFeatures();
        features.setHasCheatMechanism(true);
        features.setCheatMechanismName("签到系统");
        features.setCheatUsageInterval(1);
        story.setFeatures(features);

        assertTrue(service.mechanismUsageIssues(List.of(), story, 1).isEmpty());
        assertTrue(service.mechanismUsageIssues(List.of(), story, 2).isEmpty());
        assertTrue(service.mechanismUsageIssues(List.of(), story, 5).isEmpty());
        assertTrue(service.mechanismUsageIssues(null, story, 5).isEmpty());
    }

    // ---------- 机制门禁：改为真 BLOCKING 前的两处判据修正 ----------

    @Test
    void mechanismUsageIssueWaivedWhenChapterItselfMentionsIt() {
        // 检查已上移到质量门内、摘要落盘之前 ⇒ 必须回读正文，否则"本章用了但摘要还没生成"会误判超期
        StoryVO story = mechanismStory("法则解析仪", 3);
        String used = "他催动法则解析仪，把残片里的法则纹理一寸寸拓印出来。";
        String unused = "他只是静静地站着，看着窗外的雪。";

        assertTrue(service.mechanismUsageIssues(List.of(), story, 3, used).isEmpty(),
                "本章正文已提及机制，不应判超期未使用");
        assertEquals(1, service.mechanismUsageIssues(List.of(), story, 3, unused).size(),
                "本章确实没用，才该报");
    }

    @Test
    void longConfiguredMechanismNameAcceptsConservativeAliasMention() {
        StoryVO story = mechanismStory("前世记忆与幼儿大脑黄金期", 1);

        assertTrue(service.mentionsMechanism("凭着前世记忆，他提前避开了那场争执。", story),
                "长机制名应允许由连接词拆出的四字以上语义片段命中");
        assertTrue(service.mechanismUsageIssues(List.of(), story, 1,
                "幼儿大脑黄金期让他学得比同龄人更快。").isEmpty());
        assertFalse(service.mentionsMechanism("他回忆起昨天在幼儿园见过的老师。", story),
                "不得退化成任意二字或普通词命中");
    }

    @Test
    void mechanismNameWithChinesePunctuationAndConnectorDoesNotLoop() {
        StoryVO story = mechanismStory("潮汐感知，危险预警及地底盐脉的回声定位带来的路径判断。", 3);

        assertTrue(service.mentionsMechanism("潮汐感知让她找到最近的出口。", story));
        assertTrue(service.mentionsMechanism("她靠地底盐脉的回声定位找到了出口。", story));
        assertTrue(service.mechanismUsageIssues(List.of(), story, 3,
                "潮汐感知让她找到最近的出口。").isEmpty());
        assertFalse(service.mentionsMechanism("演练的危险预警结束了。", story));
        assertEquals(1, service.mechanismUsageIssues(List.of(), story, 3, "演练的危险预警结束了。").size());
    }

    @Test
    void mechanismMentionsRespectQualifyingPrefixesWithoutSpecialCasing() {
        StoryVO story = mechanismStory("风息感知与前世残魂印记共鸣", 3);

        assertTrue(service.mentionsMechanism("她催动风息感知探查山谷动静。", story));
        assertFalse(service.mentionsMechanism("她感应到残魂印记共鸣的波动。", story),
                "不得擅自剥离限定词‘前世’以致通用词段越界命中");
        assertFalse(service.mentionsMechanism("孩子需要良好的思维方式来学习拼音。", story));
    }

    @Test
    void explicitlyListedNamesAndShortNamesWithTrailingPunctuationStillMatch() {
        assertTrue(service.mentionsMechanism("她启用了光谱回溯。", mechanismStory("潮汐感知 / 光谱回溯", 3)));
        assertTrue(service.mentionsMechanism("她取出星钥。", mechanismStory("《星钥》。", 3)));
    }

    @Test
    void describesMechanismNeedsLongParagraphWithPrincipleKeyword() {
        StoryVO story = mechanismStory("法则解析仪", 3);
        String withPrinciple = "法则解析仪的运作原理是把复杂纹路拆成可储存的片段，" + "字".repeat(40);
        String nameOnly = "他拿出法则解析仪看了一眼。" + "字".repeat(60);

        assertTrue(service.describesMechanism(withPrinciple, story));
        assertFalse(service.describesMechanism(nameOnly, story), "只提名字、不讲原理不算描述");
        assertFalse(service.describesMechanism("", story));
    }

    @Test
    void mechanismDescriptionIsInertBeforeQuotaFilled() {
        // 额度 = MAX_MECHANISM_DESCRIPTIONS(2)：此前只描述过 1 次时，本章再描述仍合法
        StoryVO story = mechanismStory("法则解析仪", 3);
        List<ChapterSummaryEntity> onePrior = List.of(described(22));
        List<ChapterSummaryEntity> twoPrior = List.of(described(22), described(26));

        assertTrue(service.mechanismDescriptionIssues(onePrior, story, 26, true).isEmpty(),
                "此前只描述过 1 次 → 本章是第 2 次，仍在『首次建立 + 关键升级』额度内");
        assertEquals(1, service.mechanismDescriptionIssues(twoPrior, story, 28, true).size(),
                "此前已描述 2 次 → 本章第 3 次描述即违规");
    }

    @Test
    void mechanismDescriptionFiresOnlyOnTheChapterThatExceedsQuota() {
        // 回归：累计额度已满后，只应报告本章新引入的描述，不得连坐后续未描述的章节。
        StoryVO story = mechanismStory("法则解析仪", 3);
        List<ChapterSummaryEntity> beforeThird = List.of(described(22), described(26));

        assertEquals(1, service.mechanismDescriptionIssues(beforeThird, story, 28, true).size(),
                "第 3 个描述章（额度已满 + 本章新描述）应报");
        assertTrue(service.mechanismDescriptionIssues(beforeThird, story, 29, false).isEmpty(),
                "第 29 章若自身没有描述段落，不得因累计值 > 2 而连坐——这正是原实现的缺陷");

        List<ChapterSummaryEntity> afterThird = List.of(described(22), described(26), described(28));
        assertEquals(1, service.mechanismDescriptionIssues(afterThird, story, 29, true).size(),
                "第 29 章自己又描述了一次，应报");
    }

    @Test
    void mechanismDescriptionIsInertWhenCheatRuleDisabled() {
        StoryVO disabled = new StoryVO();
        List<ChapterSummaryEntity> summaries = List.of(described(1), described(2));
        assertTrue(service.mechanismDescriptionIssues(summaries, disabled, 3, true).isEmpty());
        assertTrue(service.mechanismIssues(disabled, summaries, 3, "代码视界").isEmpty());
    }

    @Test
    void multilineMechanismNameUsesOnlyFirstLineAsIdentifier() {
        StoryVO story = mechanismStory("回声之钥\n每夜仅能启用一次", 3);
        String usage = "角色甲转动回声之钥，锁舌弹开。";
        String explanation = "回声之钥的原理依靠既有结构传递信号并留下痕迹。"
                + "装置记录每次启用。".repeat(5);

        assertTrue(service.mentionsMechanism(usage, story));
        assertTrue(service.describesMechanism(explanation, story));
        assertTrue(service.mechanismUsageIssues(List.of(), story, 3, usage).isEmpty(),
                "后续说明不能让实际使用被误报为超期");
    }

    private StoryVO mechanismStory(String name, int interval) {
        StoryVO story = new StoryVO();
        StoryVO.StoryFeatures features = new StoryVO.StoryFeatures();
        features.setHasCheatMechanism(true);
        features.setCheatMechanismName(name);
        features.setCheatUsageInterval(interval);
        story.setFeatures(features);
        return story;
    }

    private ChapterSummaryEntity described(int chapterNo) {
        return ChapterSummaryEntity.builder()
                .chapterNo(chapterNo).mechanismDescribed(true)
                .cheatMechanismUsed(true)
                .build();
    }

    @Test
    void rebuildProjectsVerifiedTermAndNumberFacts() {
        ChapterSummaryEntity summary = ChapterSummaryEntity.builder().chapterNo(8)
                .consistencyFacts(List.of(
                        FactAuthorityFixtures.observedFact("TERM", "天门关", "天门城", null, "证据"),
                        FactAuthorityFixtures.observedFact("NUMBER", "北境守军", "三千人", "北境", "证据")))
                .build();
        ConsistencyIndexEntity index = service.rebuild(List.of(summary), new StoryVO());
        assertEquals("天门关", index.getTerms().get(0).getCanonical());
        assertEquals("三千人", index.getNumbers().get(0).getValue());
        assertTrue(service.renderPrompt(index).contains("关键数字"));
    }

    @Test
    void renderTimeAnchor_rendersLatestStoryTimeAndAgeWithSource() {
        // 时序锚像境界约束一样进入每路 prompt，避免能力与表达媒介提前升级。
        ChapterSummaryEntity ch16 = ChapterSummaryEntity.builder().chapterNo(16).timePoint("正月十六上午")
                .consistencyFacts(List.of(FactAuthorityFixtures.observedFact(
                        "NUMBER", "某角色月龄", "十一个月", "角色丙", "证据")))
                .build();
        ChapterSummaryEntity ch25 = ChapterSummaryEntity.builder().chapterNo(25).timePoint("正月某日下午").build();

        String anchor = ConsistencyIndexService.renderTimeAnchor(List.of(ch16, ch25));

        assertTrue(anchor.contains("【时序锚】"));
        assertTrue(anchor.contains("正月某日下午"), "取最新时间点");
        assertTrue(anchor.contains("角色丙年龄：十一个月"));
        assertTrue(anchor.contains("第16章摘要记录"), "必须标注年龄来源章，供按故事时间推算");
        assertTrue(anchor.contains("本书明确允许的认知超前"), "设定允许的认知超前必须保留");
        assertTrue(anchor.contains("特殊能力与表达媒介必须保留"));
        assertTrue(anchor.contains("本书未建立的新能力、新媒介不能临场发明"));
        assertTrue(anchor.contains("外在行动与表达须符合已确立的生理能力、身份伪装和处境"));
        assertTrue(anchor.contains("口语词汇、句式条理与社交话语权"));
        assertTrue(anchor.contains("旁人面对超出该外壳的言行须给出合乎人设与已知信息的真实反应"));
        assertTrue(anchor.contains("不因外在限制降低内在已确立的认知优势"));
        String writerAnchor = ConsistencyIndexService.renderWriterTimeAnchor(List.of(ch16, ch25));
        assertTrue(writerAnchor.contains("外在体能言行遵守生理与身份边界"));
        assertTrue(writerAnchor.contains("内在认知保留设定已确立的优势"));
        assertTrue(anchor.contains("不规定必须观察几次"), "确认不设固定观察次数");
        assertFalse(anchor.contains("可被他人在事后解读出具体含义"), "不得按载体形式一刀切禁展示");
        assertFalse(anchor.contains("多次重复"), "不得规定固定确认套路");
    }

    @Test
    void renderTimeAnchor_returnsEmptyWithoutAgeFact() {
        // 无年龄事实时绝不编造一个年龄塞进 prompt；由装配器整块过滤
        ChapterSummaryEntity onlyTime = ChapterSummaryEntity.builder().chapterNo(3).timePoint("寒潮第三日").build();
        String anchor = ConsistencyIndexService.renderTimeAnchor(List.of(onlyTime));
        assertTrue(anchor.contains("【时序锚】"));
        assertTrue(anchor.contains("寒潮第三日"));
        assertFalse(anchor.contains("岁"));
        assertEquals("", ConsistencyIndexService.renderTimeAnchor(null));
        assertEquals("", ConsistencyIndexService.renderTimeAnchor(List.of()));
    }

    @Test
    void renderSettingsAgeAnchor_extractsChildAgeBoundToStageWord() {
        // 新书首段无摘要 → 摘要锚为空，需用设定兜底锚顶上（否则第一章/首段计划零年龄约束）
        String anchor = ConsistencyIndexService.renderSettingsAgeAnchor(
                "2002年的平行现实世界。主角角色丙在2002年以4岁幼童的身份苏醒。",
                "角色丙，灵魂是前世科技公司创始人",
                "化作江南旧巷子里一个4岁幼童。");

        assertTrue(anchor.contains("【时序锚】"));
        assertTrue(anchor.contains("角色丙起始年龄：4岁"), "人名取自主人公字段头部");
        assertTrue(anchor.contains("来自故事设定"));
        assertTrue(anchor.contains("本书明确允许的认知超前"), "必须共用摘要锚的硬约束正文");
        assertTrue(anchor.contains("特殊能力与表达媒介必须保留"));
    }

    @Test
    void renderSettingsAgeAnchor_ignoresAdultAges() {
        // 命中从严：成人年龄（前世38岁/38岁时）不得误锚成当前年龄
        assertEquals("", ConsistencyIndexService.renderSettingsAgeAnchor(
                "主角前世是38岁的创始人", "他38岁时公司上市", "中年重生"));
        assertEquals("", ConsistencyIndexService.renderSettingsAgeAnchor(null, null, null));
        assertEquals("", ConsistencyIndexService.renderSettingsAgeAnchor("", "", ""));
    }

    @Test
    void renderSettingsAgeAnchor_supportsChineseNumeralAndRejectsOutOfRange() {
        assertTrue(ConsistencyIndexService.renderSettingsAgeAnchor("以一个四岁孩童的身份回到过去", null, null)
                .contains("起始年龄：4岁"));
        assertTrue(ConsistencyIndexService.renderSettingsAgeAnchor("以年仅十二岁少年的身份", null, null)
                .contains("起始年龄：12岁"));
        assertEquals("", ConsistencyIndexService.renderSettingsAgeAnchor("年方四十岁的中年人", null, null),
                "超出入锚区间（1-18）不锚");
    }

    @Test
    void renderSettingsAgeAnchorIfNoSummaries_onlyWhenNoSummaries() {
        assertEquals("", ConsistencyIndexService.renderSettingsAgeAnchorIfNoSummaries(
                List.of(ChapterSummaryEntity.builder().chapterNo(1).build()),
                "以4岁幼童的身份苏醒", null, null), "有摘要时不得回退设定锚（防起始年龄钉死中期）");
        assertTrue(ConsistencyIndexService.renderSettingsAgeAnchorIfNoSummaries(
                List.of(), "以4岁幼童的身份苏醒", null, null).contains("起始年龄：4岁"));
        assertTrue(ConsistencyIndexService.renderSettingsAgeAnchorIfNoSummaries(
                null, "以4岁幼童的身份苏醒", null, null).contains("起始年龄：4岁"));
        String anchor = ConsistencyIndexService.renderSettingsAgeAnchor("以4岁幼童的身份苏醒", null, null);
        assertTrue(anchor.contains("外在行动与表达须符合已确立的生理能力、身份伪装和处境"));
        assertTrue(anchor.contains("口语词汇、句式条理与社交话语权"));
        assertTrue(anchor.contains("旁人面对超出该外壳的言行须给出合乎人设与已知信息的真实反应"));
        assertTrue(anchor.contains("不因外在限制降低内在已确立的认知优势"));
    }

    @Test
    void adultAgeAnchorUsesOnlyRulesApplicableToTheCurrentStory() {
        var age = FactAuthorityFixtures.observedFact("NUMBER", "角色年龄", "42岁", "工程师", "现年42岁");
        var summary = ChapterSummaryEntity.builder().chapterNo(1).consistencyFacts(List.of(age)).build();

        String anchor = ConsistencyIndexService.renderTimeAnchor(List.of(summary));

        assertTrue(anchor.contains("工程师年龄：42岁"));
        assertTrue(anchor.contains("同一角色在本书中的事实"));
        assertFalse(anchor.contains("童言"));
        assertFalse(anchor.contains("煤炉"));
        assertFalse(anchor.contains("暖瓶"));
    }

    @Test
    void renderAuditSettingsAgeAnchor_readsAnAgeBoundToTheOpeningProtagonist() {
        String anchor = ConsistencyIndexService.renderAuditSettingsAgeAnchor(List.of(),
                "邻居是个4岁的孩子。故事从林岚年仅6岁时开始。十年后，林岚年方十六岁。", "林岚");

        assertTrue(anchor.contains("林岚起始年龄：6岁"));
        assertTrue(ConsistencyIndexService.renderAuditSettingsAgeAnchor(null, "主角年仅六岁。", null)
                .contains("主角起始年龄：6岁"));
    }

    @Test
    void renderAuditSettingsAgeAnchor_readsOnlyABasicAgeAtStartOfProfile() {
        assertTrue(ConsistencyIndexService.renderAuditSettingsAgeAnchor(List.of(), null, "林岚，年仅六岁")
                .contains("林岚起始年龄：6岁"));
        assertTrue(ConsistencyIndexService.renderAuditSettingsAgeAnchor(null, null, "年龄：28岁，成年医师")
                .contains("主角起始年龄：28岁"));
        String sister = "陆远，成年医师，照顾年仅四岁的妹妹";
        assertEquals("", ConsistencyIndexService.renderAuditSettingsAgeAnchor(List.of(), null, sister));
        assertEquals("", ConsistencyIndexService.renderAuditSettingsAgeAnchor(List.of(), sister, "陆远"));
        assertEquals("", ConsistencyIndexService.renderAuditSettingsAgeAnchor(List.of(), "主角的妹妹年仅四岁。", "陆远"));
    }

    @Test
    void renderAuditSettingsAgeAnchor_ignoresFutureAgesAndStopsAfterOpening() {
        assertEquals("", ConsistencyIndexService.renderAuditSettingsAgeAnchor(List.of(),
                "十年后，林岚年方十六岁。林岚将在十七岁时离开故乡。", "林岚"));
        assertEquals("", ConsistencyIndexService.renderAuditSettingsAgeAnchor(List.of(), null,
                "林岚十年后，年方十六岁"));
        assertEquals("", ConsistencyIndexService.renderAuditSettingsAgeAnchor(List.of(), null,
                "林岚将满6岁。"));
        assertEquals("", ConsistencyIndexService.renderAuditSettingsAgeAnchor(List.of(),
                "未来设定：\r\n主角年方十六岁。", "林岚"));
        assertEquals("", ConsistencyIndexService.renderAuditSettingsAgeAnchor(
                List.of(ChapterSummaryEntity.builder().chapterNo(1).build()),
                "故事从林岚年仅6岁时开始。", "林岚，年仅六岁"));
    }

    @Test
    void renderTimeAnchor_picksLatestAgeFactAndFallsBackToSubjectName() {
        ChapterSummaryEntity ch10 = ChapterSummaryEntity.builder().chapterNo(10)
                .consistencyFacts(List.of(FactAuthorityFixtures.observedFact(
                        "NUMBER", "某角色月龄", "十个月", "角色丙", "证据")))
                .build();
        // scope 缺失：人物名从 subject 去掉年龄后缀兜底（"角色丙年龄"→"某角色"）
        ChapterSummaryEntity ch16 = ChapterSummaryEntity.builder().chapterNo(16)
                .consistencyFacts(List.of(FactAuthorityFixtures.observedFact(
                        "NUMBER", "角色丙年龄", "十一个月", null, "证据")))
                .build();

        String anchor = ConsistencyIndexService.renderTimeAnchor(List.of(ch16, ch10));

        assertTrue(anchor.contains("十一个月"), "取章号最大的年龄事实");
        assertFalse(anchor.contains("十个月"));
        assertTrue(anchor.contains("角色丙年龄："), "scope 缺失时用 subject 去后缀兜底");
    }

    @Test
    void pendingTimePointDoesNotBecomeAnIndexOrWriterAnchor() {
        var chapter = ChapterSummaryEntity.builder()
                .chapterNo(1).summary("传闻会在九月开工。")
                .timePoint("九月").timePointScope("PENDING").build();

        assertTrue(new ConsistencyIndexService().rebuild(List.of(chapter), null).getTimeline().isEmpty());
        assertEquals("", ConsistencyIndexService.renderTimeAnchor(List.of(chapter)));
        var baseline = ChapterSummaryEntity.builder().chapterNo(1).build();
        assertEquals(ConsistencyIndexService.renderWriterTimeAnchor(List.of(baseline)),
                ConsistencyIndexService.renderWriterTimeAnchor(List.of(chapter)));
    }
    @Test
    void renderTimeAnchor_ignoresNonNumberFacts() {
        // 只有 NUMBER 类型的年龄事实才算锚点：TERM 里出现"月龄"字样不应被误采
        ChapterSummaryEntity summary = ChapterSummaryEntity.builder().chapterNo(5)
                .consistencyFacts(List.of(FactAuthorityFixtures.observedFact(
                        "TERM", "月龄", "十个月", "角色丙", "证据")))
                .build();
        assertEquals("", ConsistencyIndexService.renderTimeAnchor(List.of(summary)));
    }

    @Test
    void rebuildProjectsRelationFactsWithUpsertSemantics() {
        // #8 第一步：RELATION 事实进入关系台账——同 pair 覆盖旧值（台账回答"现在什么关系"），
        // 首见章号保留在 firstChapter，lastChapter 随更新推进
        ChapterSummaryEntity first = ChapterSummaryEntity.builder().chapterNo(10)
                .consistencyFacts(List.of(FactAuthorityFixtures.observedFact(
                        "RELATION", "陆沉与墨璇玑", "结盟", null, "正文证据一")))
                .build();
        ChapterSummaryEntity second = ChapterSummaryEntity.builder().chapterNo(20)
                .consistencyFacts(List.of(FactAuthorityFixtures.observedFact(
                        "RELATION", "陆沉与墨璇玑", "决裂", null, "正文证据二")))
                .build();

        ConsistencyIndexEntity index = service.rebuild(List.of(first, second), new StoryVO());

        assertEquals(1, index.getRelations().size(), "同 pair 只保留一条（当前态）");
        ConsistencyIndexEntity.RelationEntry r = index.getRelations().get(0);
        assertEquals("陆沉与墨璇玑", r.getPair());
        assertEquals("决裂", r.getRelation(), "应为最近一次的关系态");
        assertEquals(10, r.getFirstChapter());
        assertEquals(20, r.getLastChapter());
        assertTrue(service.renderPrompt(index).contains("关系台账"));
    }


    // ==================== 移植自旧系统的闸门用例 ====================

    /** 分节条数上限：术语积到 20 条时只渲染最近 12 条，老术语让位（视图截取，不删数据） */
    @Test
    void renderPrompt_sectionCapKeepsLatestEntries() {
        List<ChapterSummaryEntity> summaries = new java.util.ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            summaries.add(ChapterSummaryEntity.builder().chapterNo(i)
                    .consistencyFacts(List.of(FactAuthorityFixtures.observedFact(
                            "TERM", "术语" + String.format("%02d", i), "别名" + i, null, "证据")))
                    .build());
        }
        ConsistencyIndexEntity index = service.rebuild(summaries, new StoryVO());
        assertEquals(20, index.getTerms().size(), "底层索引保留全量");

        String rendered = service.renderPrompt(index);
        assertTrue(rendered.contains("术语20"), "最新术语必须渲染");
        assertTrue(rendered.contains("术语09"), "窗口内沿必须渲染");
        assertFalse(rendered.contains("术语01"), "最老术语不再渲染");
        assertFalse(rendered.contains("术语08"), "上限外的条目不再渲染");
    }

    /**
     * 时间线按章号窗口：只渲染最近 W 章。时间线是"每章一条"的心跳数据，
     * 老条目与近章摘要、三账本重复，并随连载线性膨胀；按窗口渲染可控制前缀预算。
     */
    @Test
    void renderPrompt_timelineWindowedByChapterNumber() {
        List<ChapterSummaryEntity> summaries = new java.util.ArrayList<>();
        for (int i = 1; i <= 30; i++) {
            summaries.add(ChapterSummaryEntity.builder()
                    .chapterNo(i)
                    .summary("故事推进到新地点" + i + "号")
                    .timePoint("T" + String.format("%02d", i))
                    .build());
        }
        ConsistencyIndexEntity index = service.rebuild(summaries, new StoryVO());
        assertEquals(30, index.getTimeline().size(), "底层索引保留全量，窗口只作用于渲染视图");

        String rendered = service.renderPrompt(index);
        assertTrue(rendered.contains("T30"), "最新章必须渲染");
        assertTrue(rendered.contains("T19"), "窗口下沿（30-12+1=19）必须渲染");
        assertFalse(rendered.contains("T18"), "窗口外的老条目不再渲染");
        assertFalse(rendered.contains("T01"), "开篇条目不再渲染");
    }

    @Test
    void rebuildAndDescribeMechanismRespectConfiguredNameWithoutHardcodedSpecialCases() {
        StoryVO story = mechanismStory("星图罗盘", 3);
        ChapterSummaryEntity summary = ChapterSummaryEntity.builder()
                .chapterNo(4).summary("航道观测")
                .itemStates(List.of(FactAuthorityFixtures.observedState("星图罗盘", "校准完毕", "正文")))
                .build();

        ConsistencyIndexEntity index = service.rebuild(List.of(summary), story);
        assertEquals(1, index.getMechanisms().size(), "应按故事配置识别自定义机制条目，而非依赖硬编码名字");
        assertEquals("星图罗盘", index.getMechanisms().get(0).getName());

        String techNarration = "他用星图罗盘记录了航线的空间拓扑与底层逻辑路径变化，并未解释其来历。"
                + "这段纯粹是常规航行观测，没有任何理论科普。".repeat(3);
        assertFalse(service.describesMechanism(techNarration, story),
                "去掉单本修仙词后，常规提及‘拓扑/底层逻辑’不得误判为机制原理解释");
    }
}
