package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay;
import cn.novel.yonren.domain.novel.service.armory.narrative.EventEvidenceBinder;
import cn.novel.yonren.domain.novel.service.armory.quality.MechanicalEventRecorder;
import cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeFrameBuilder;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent;
import cn.novel.yonren.domain.novel.model.valobj.quality.MechanismUsageReview;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.types.exception.AppException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 章节摘要服务测试：结构化解析回填、模型异常/解析失败质量门硬失败、抢救残缺记忆
 */
class ChapterSummaryServiceTest {

    private LlmGateway llmGateway;
    private ChapterSummaryService service;

    @BeforeEach
    void setUp() {
        llmGateway = mock(LlmGateway.class);
        service = new ChapterSummaryService(llmGateway);
    }

    private void enableAutoExtractForeshadow() {
        StoryProperties props = new StoryProperties();
        props.getSummary().setAutoExtractForeshadow(true);
        service.setStoryProperties(props);
    }

    @Test
    void bindsConfirmedIdentityBeforeLedgerEvidenceAndDoesNotPromoteConflicts() {
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(1).itemStates(List.of(
                new ChapterSummaryEntity.StateEntry("行囊", "由甲保管", "甲接过行囊"),
                new ChapterSummaryEntity.StateEntry("账册", "由乙保管", "乙收好账册"))).build());
        stubModel("""
                {"summary":"交接","itemStates":[
                {"name":"旧行囊","priorName":"行囊","transition":"CHANGED","status":"交给乙","evidence":"甲将行囊交给乙","evidenceSupport":{"version":1,"attribution":"EXPLICIT_NARRATION","subject":"行囊","context":"甲将行囊交给乙。甲翻着蓝账册。"}},
                {"name":"蓝账册","priorName":"账册","transition":"CONFLICT","status":"在甲处","evidence":"甲翻着蓝账册"}]}
                """);
        var summary = service.summarize(storyVO(), planItem(2), "甲将行囊交给乙。甲翻着蓝账册。", 2,
                "行囊由甲保管，账册由乙保管", List.of(), history);
        assertEquals(1, summary.getItemStates().size());
        assertEquals("行囊", summary.getItemStates().get(0).getName());
        assertTrue(summary.getPendingFacts() == null || summary.getPendingFacts().isEmpty());
        assertEquals(1, summary.getContinuityConflicts().size());
        verify(llmGateway, times(1)).complete(any(), any(LlmCall.class));
    }

    @Test
    void retainsAttributedClaimsWithoutTurningThemIntoFactionOrNumberFacts() {
        String rumor = "小何问：“后勤组要并入材料处，你信吗？”";
        String money = "父亲转述小徐自报已付两千元。";
        String meeting = "阿周转来一张写着处长明晚会面的纸条。";
        String receipt = "出纳清点现金，柜面实际收了三百元。";
        stubModel("""
                {"summary":"小何提到合并传闻，父亲转述小徐自报的付款金额，阿周转达会面通知。",
                 "factionStates":[
                   {"name":"后勤组","status":"已经决定合并","evidence":"后勤组要并入材料处","evidenceSupport":{"version":1,"subject":"小何","attribution":"EXPLICIT_NARRATION","context":"%s"}},
                   {"name":"材料处","status":"处长确认会面","evidence":"处长明晚会面","evidenceSupport":{"version":1,"subject":"阿周","attribution":"REPORTED","context":"%s"}}],
                 "consistencyFacts":[
                   {"type":"NUMBER","subject":"小徐实付","value":"两千元","scope":"账款","evidence":"小徐自报已付两千元","evidenceSupport":{"version":1,"subject":"父亲","attribution":"REPORTED","context":"%s"}},
                   {"type":"NUMBER","subject":"柜面实收","value":"三百元","scope":"账款","evidence":"柜面实际收了三百元","evidenceSupport":{"version":1,"subject":"柜面","attribution":"EXPLICIT_NARRATION","context":"%s"}}]}
                """.formatted(rumor, meeting, money, receipt));
        String body = String.join("\n", rumor, money, meeting, receipt);

        var summary = service.summarize(storyVO(), planItem(1), body, 1, null);

        // 单轨精简：解除 FactAuthority 机械引号/归属拦截，原文存在即可入账，避免 0% 入账死锁。
        assertEquals(2, summary.getFactionStates().size());
        assertEquals(2, summary.getConsistencyFacts().size());
        assertTrue(summary.getPendingFacts() == null || summary.getPendingFacts().isEmpty());
        assertTrue(summary.getConsistencyFacts().stream().anyMatch(n -> "三百元".equals(n.getValue())));
    }

    @Test
    void doesNotReuseBoundNarrationWhenTheSourceContextChanged() {
        String evidence = "甲交出纸条";
        String original = "乙亲眼看见甲交出纸条。";
        var entry = new ChapterSummaryEntity.StateEntry("甲", "交出纸条", evidence);
        entry.setEvidenceSupport(FactAuthority.bindState(
                new cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.EvidenceSupport(
                        1, cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.Attribution.EXPLICIT_NARRATION,
                        "甲", original, null, null, null, null, null), evidence, original));

        assertTrue(FactAuthority.isWorldFact(entry, original));
        assertFalse(FactAuthority.isWorldFact(entry, "有人传言甲交出纸条。"));
    }
    @Test
    void summarizeKeepsLiteralMechanismEvidenceEvenWhenTheCapabilityIsNotNamedInTheBody() {
        String quote = "她听出回声只从左侧传来，便带人绕过了塌方。";
        String body = "她贴紧矿壁。" + quote;
        stubModel("""
                {"summary":"她绕开塌方。","cheatMechanismUsed":true,"cheatMechanismEvidence":"%s"}
                """.formatted(quote));
        var summary = service.summarize(mechanismStory(true), planItem(1), body, 1, null);

        assertEquals(Boolean.TRUE, summary.getCheatMechanismUsed());
        assertEquals(quote, summary.getCheatMechanismEvidence());
        var captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertSeparateStateSources(prompt);
        assertTrue(prompt.contains("本书声明机制：「回声寻路」"));
        assertTrue(prompt.contains("单纯提及、转述或常规动作填 false"));
        assertTrue(prompt.contains("逐字连续原文（≤40字）"));

        var manuscript = new ChapterManuscript(1, summary.getTitle(), body);
        ChapterSummaryService.finalizeMechanismUsage(summary, manuscript, null);
        assertEquals(Boolean.TRUE, summary.getCheatMechanismUsed());
        assertEquals(quote, summary.getCheatMechanismEvidence());
        ChapterSummaryService.finalizeMechanismUsage(summary, new ChapterManuscript(1, summary.getTitle(), "她改走右侧。"), null);
        assertEquals(Boolean.FALSE, summary.getCheatMechanismUsed());
        assertNull(summary.getCheatMechanismEvidence());
    }

    @Test
    void summarizeRejectsMissingSplicedOversizedOrNameOnlyMechanismEvidence() {
        String tooLong = "她在矿井分辨回声的来源".repeat(4);
        String body = "旧书上写着回声寻路。她贴壁听了片刻，窄路发出水声，众人绕过塌方。" + tooLong;
        var story = mechanismStory(true);
        for (String field : List.of("", ",\"cheatMechanismEvidence\":null",
                ",\"cheatMechanismEvidence\":[\"众人绕过塌方\"]",
                ",\"cheatMechanismEvidence\":\"旧书上写着回声寻路\"",
                ",\"cheatMechanismEvidence\":\"她贴壁听了片刻…众人绕过塌方\"",
                ",\"cheatMechanismEvidence\":\"她凭空带人渡海。\"",
                ",\"cheatMechanismEvidence\":\"" + tooLong + "\"")) {
            stubModel("{\"summary\":\"众人绕开塌方。\",\"cheatMechanismUsed\":true" + field + "}");
            var summary = service.summarize(story, planItem(1), body, 1, null);
            assertEquals(Boolean.FALSE, summary.getCheatMechanismUsed(), field);
            assertNull(summary.getCheatMechanismEvidence(), field);
        }

        stubModel("{\"summary\":\"众人绕开塌方。\",\"cheatMechanismUsed\":true,\"cheatMechanismEvidence\":\"众人绕过塌方\"}");
        var noMechanism = service.summarize(mechanismStory(false), planItem(1), body, 1, null);
        assertEquals(Boolean.FALSE, noMechanism.getCheatMechanismUsed());
        assertNull(noMechanism.getCheatMechanismEvidence());
    }

    @Test
    void finalMechanismUsagePrefersOnlyEvidenceFromTheReviewedManuscript() {
        String auditQuote = "她循着回声找到侧门。";
        String summaryQuote = "众人绕过塌方。";
        var manuscript = new ChapterManuscript(3, "矿井", auditQuote + summaryQuote);
        var summary = ChapterSummaryEntity.builder().chapterNo(3).cheatMechanismUsed(true)
                .cheatMechanismEvidence(summaryQuote).build();
        var used = MechanismUsageReview.bind(manuscript, MechanismUsageReview.Status.USED, auditQuote);

        ChapterSummaryService.finalizeMechanismUsage(summary, manuscript, used);
        assertEquals(Boolean.TRUE, summary.getCheatMechanismUsed());
        assertEquals(auditQuote, summary.getCheatMechanismEvidence());

        var sameBodyDifferentTitle = new ChapterManuscript(3, "新标题", manuscript.content());
        ChapterSummaryService.finalizeMechanismUsage(summary, sameBodyDifferentTitle, used);
        assertNull(summary.getCheatMechanismUsed());
        assertNull(summary.getCheatMechanismEvidence());

        ChapterSummaryService.finalizeMechanismUsage(summary, manuscript, used);
        ChapterSummaryService.finalizeMechanismUsage(summary, manuscript,
                MechanismUsageReview.bind(manuscript, MechanismUsageReview.Status.MISSING, null));
        assertEquals(Boolean.FALSE, summary.getCheatMechanismUsed());
        assertNull(summary.getCheatMechanismEvidence());

        ChapterSummaryService.finalizeMechanismUsage(summary, manuscript, used);
        ChapterSummaryService.finalizeMechanismUsage(summary, manuscript,
                MechanismUsageReview.bind(manuscript, MechanismUsageReview.Status.UNKNOWN, auditQuote));
        assertNull(summary.getCheatMechanismUsed());
        assertNull(summary.getCheatMechanismEvidence());

        ChapterSummaryService.finalizeMechanismUsage(summary, manuscript,
                MechanismUsageReview.bind(manuscript, MechanismUsageReview.Status.USED));
        assertNull(summary.getCheatMechanismUsed(), "旧式无引文核验不得作为新摘要证据");
    }

    private StoryVO mechanismStory(boolean declared) {
        StoryVO story = storyVO();
        var features = new StoryVO.StoryFeatures();
        features.setHasCheatMechanism(declared);
        features.setCheatMechanismName("回声寻路\n旧矿限制说明");
        story.setFeatures(features);
        return story;
    }

    private static String narration(String subject, String context) {
        return "\"evidenceSupport\":{\"version\":1,\"attribution\":\"EXPLICIT_NARRATION\",\"subject\":\""
                + subject + "\",\"context\":\"" + context + "\"}";
    }

    @Test
    void exhaustedQuotaDoesNotRepeatSummaryCall() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenThrow(new IllegalStateException("insufficient_quota"));
        assertThrows(AppException.class, () -> service.summarize(storyVO(), planItem(1), "正文", 1, null));
        verify(llmGateway).complete(any(), any(LlmCall.class));
    }

    @Test
    void summarizeNewBeatsDoNotRequireFiveFieldsAndIsolateUnsupportedConsequence() {
        stubModel("""
                {"summary":"苏青捏碎玉简。","characterBeats":[
                  {"name":"苏青","decision":"捏碎玉简","consequence":"赵衡已收到消息",
                   "support":{"decision":{"attribution":"OBSERVABLE","quote":"苏青捏碎玉简。"}}}
                ]}
                """);
        var summary = service.summarize(storyVO(), planItem(1), "苏青捏碎玉简。", 1, null);
        var beat = summary.getCharacterBeats().get(0);
        assertEquals(1, beat.getSchemaVersion());
        assertEquals("捏碎玉简", beat.getDecision());
        assertNull(beat.getGoal());
        assertNull(beat.getConsequence());
        assertNull(beat.getRelationshipChange());
        assertNull(beat.getNextIntent());
        assertEquals("赵衡已收到消息", beat.getPendingFields().get(ChapterSummaryEntity.BeatField.consequence).value());
        verify(llmGateway, times(1)).complete(any(), any(LlmCall.class));
    }

    @Test
    void summarizeMarksNewLegacyShapedBeatPendingAndPromptExplainsOptionalSupport() {
        stubModel("""
                {"summary":"苏青捏碎玉简。","characterBeats":[
                  {"name":"苏青","decision":"捏碎玉简","evidence":"苏青捏碎玉简。"}
                ]}
                """);
        var summary = service.summarize(storyVO(), planItem(1), "苏青捏碎玉简。", 1, null);
        var beat = summary.getCharacterBeats().get(0);
        assertEquals(1, beat.getSchemaVersion());
        assertNull(beat.getDecision());
        assertNotNull(beat.getPendingFields());
        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.length() < 3400, "瘦身后摘要模板不得再塞13k实体Schema或characterBeats长协议，实际=" + prompt.length());
        assertFalse(prompt.contains("characterDepthReview"));
        assertFalse(prompt.contains("auditVerifyDegraded"));
        assertFalse(prompt.contains("\"characterBeats\""));
    }

    @Test
    void summarize_parsesStructuredOutputAndBindsAttributedNarration() {
        enableAutoExtractForeshadow();
        String json = "{\"summary\":\"小陈被废去丹田后，古物吞噬灵气为他重塑经脉。\","
                + "\"characterStates\":[{\"name\":\"小陈\",\"status\":\"炼气一层，藏身石缝\",\"evidence\":\"小陈藏入石缝\"," + narration("小陈", "炼气一层的小陈藏入石缝。") + "},"
                + "{\"name\":\"赵阔\",\"status\":\"派人监视小陈\",\"evidence\":\"赵阔派人监视小陈\"," + narration("赵阔", "赵阔派人监视小陈。") + "}],"
                + "\"itemStates\":[{\"name\":\"古物\",\"status\":\"异动显威\",\"evidence\":\"古物吞噬灵气\"," + narration("古物", "古物吞噬灵气。") + "}],"
                + "\"factionStates\":[],"
                + "\"foreshadowingNew\":[\"体内雷纹的来历\"],"
                + "\"foreshadowingResolved\":[],"
                + "\"timePoint\":\"被废当夜，外门石缝角落\","
                + "\"continuityConflicts\":[\"正文写小陈后腰被踹，账本无此情节\"]}";
        stubModel(json);

        ChapterSummaryEntity summary = service.summarize(storyVO(), planItem(2),
                "炼气一层的小陈藏入石缝。\n赵阔派人监视小陈。\n古物吞噬灵气。", 7, "【角色账本】\n- 小陈：重伤");

        assertNotNull(summary);
        assertEquals(7, summary.getChapterNo());
        assertEquals("古物奇谈", summary.getTitle());
        assertEquals(2, summary.getCharacterStates().size());
        assertEquals("炼气一层，藏身石缝", summary.getCharacterStates().get(0).getStatus());
        assertEquals(1, summary.getItemStates().size());
        assertEquals(List.of("体内雷纹的来历"), summary.getForeshadowingNew());
        assertEquals("被废当夜，外门石缝角落", summary.getTimePoint());
        assertEquals(List.of("正文写小陈后腰被踹，账本无此情节"), summary.getContinuityConflicts());
    }

    @Test
    void summarize_modelErrorThrowsQualityGate() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenThrow(new RuntimeException("timeout"));

        AppException e = assertThrows(AppException.class,
                () -> service.summarize(storyVO(), planItem(3), "第3章正文……", 3, null));

        assertTrue(e.getInfo().contains("摘要彻底失败"));
    }

    @Test
    void summarizeSeparatesUnverifiedConsistencyFacts() {
        String json = "{\"summary\":\"守军抵达北境。\",\"characterStates\":[],"
                + "\"consistencyFacts\":["
                + "{\"type\":\"NUMBER\",\"subject\":\"北境守军\",\"value\":\"三千人\",\"scope\":\"北境\",\"evidence\":\"北境守军共三千人\"," + narration("北境守军", "北境守军共三千人，已列阵关前。") + "},"
                + "{\"type\":\"TERM\",\"subject\":\"天门关\",\"value\":\"天门城\",\"evidence\":\"正文里不存在的证据\"}]}";
        stubModel(json);

        ChapterSummaryEntity summary = service.summarize(
                storyVO(), planItem(2), "北境守军共三千人，已列阵关前。", 2, null);

        assertEquals(1, summary.getConsistencyFacts().size());
        assertEquals("NUMBER", summary.getConsistencyFacts().get(0).getType());
        assertEquals(1, summary.getPendingConsistencyFacts().size());
        assertEquals("TERM", summary.getPendingConsistencyFacts().get(0).getType());
    }

    @Test
    void summarize_invalidJsonThrowsQualityGate() {
        stubModel("抱歉，我无法按要求输出。");

        AppException e = assertThrows(AppException.class,
                () -> service.summarize(storyVO(), planItem(3), "第3章正文……", 3, null));

        assertTrue(e.getInfo().contains("摘要彻底失败"));
    }

    @Test
    void summarize_repairsDanglingCommaWithoutRetry() {
        // 对象内悬空逗号 ",}" 应在文本修复后直接解析
        String bad = "{\"summary\":\"小陈夜探废矿。\",\"characterStates\":[{\"name\":\"小陈\",\"status\":\"重伤，藏身石缝\",\"evidence\":\"正文\",}],\"timePoint\":\"当夜废矿\"}";
        stubModel(bad);

        ChapterSummaryEntity summary = service.summarize(storyVO(), planItem(2), "正文", 2, null);

        // 文本修复后一次解析成功，无需重试 LLM
        assertNotNull(summary);
        assertEquals(2, summary.getChapterNo());
        assertEquals(1, summary.getCharacterStates().size());
        assertEquals("小陈", summary.getCharacterStates().get(0).getName());
        assertEquals("当夜废矿", summary.getTimePoint());
        verify(llmGateway, times(1)).complete(any(), any(LlmCall.class));
    }

    @Test
    void summarize_salvagesSummaryFromMalformedOutput() {
        // 数组未闭合、timePoint/continuityConflicts 以 {name,status} 对象错位塞进数组时应降级抢救
        String bad = "{\"summary\":\"小陈深入废矿，遭遇巡山弟子搜捕。\","
                + "\"characterStates\":[{\"name\":\"小陈\",\"status\":\"重伤\"}],"
                + "\"foreshadowingNew\":[\"矿洞深处雷鸣\"],"
                + "\"foreshadowingResolved\":[\"古物可稳伤\"],"
                + "{\"name\":\"timePoint\",\"status\":\"当夜废矿\"},{\"name\":\"continuityConflicts\",\"status\":\"[]\"}]}";
        stubModel(bad);

        ChapterSummaryEntity summary = service.summarize(storyVO(), planItem(9), "正文", 9, null);

        // 结构错乱无法修复 → 两次尝试后降级抢救 summary，剧情事实至少入账，且带 partial 残缺标记
        assertNotNull(summary);
        assertEquals(9, summary.getChapterNo());
        assertEquals("比试前夜", summary.getTitle());
        assertEquals("小陈深入废矿，遭遇巡山弟子搜捕。", summary.getSummary());
        assertNull(summary.getCharacterStates());
        assertTrue(summary.isPartial());
        verify(llmGateway, times(2)).complete(any(), any(LlmCall.class));
    }

    @Test
    void summarize_retriesAndRecoversOnSecondCall() {
        // 第一次为修复也救不回的结构错乱（对象混入字符串数组且数组未闭合），重试后恢复正常
        String bad = "{\"summary\":\"第一次输出错乱。\",\"characterStates\":[{\"name\":\"小陈\",\"status\":\"重伤\"}],"
                + "\"foreshadowingResolved\":[\"伏笔A\"],{\"name\":\"timePoint\",\"status\":\"当夜\"}]}";
        String good = "{\"summary\":\"剧情完整版。\",\"characterStates\":[],\"timePoint\":\"当夜\"}";
        stubModelSequence(bad, good);

        ChapterSummaryEntity summary = service.summarize(storyVO(), planItem(5), "正文", 5, null);

        assertNotNull(summary);
        assertEquals("剧情完整版。", summary.getSummary());
        assertEquals(5, summary.getChapterNo());
        verify(llmGateway, times(2)).complete(any(), any(LlmCall.class));
    }

    @Test
    void summarize_stripsMarkdownFence() {
        stubModel("```json\n{\"summary\":\"剧情。\",\"characterStates\":[],\"timePoint\":\"当夜\"}\n```");

        ChapterSummaryEntity summary = service.summarize(storyVO(), planItem(3), "正文", 3, null);

        assertNotNull(summary);
        assertEquals("剧情。", summary.getSummary());
    }

    @Test
    void summaryClearsNonSecretHintsWithoutRemovingLowPriorityObligations() {
        enableAutoExtractForeshadow();
        stubModel("""
                {"summary":"守门人露出事端。","foreshadowSeeds":[
                  {"content":"谁留下半枚铜扣","excerpt":"她捡起半枚铜扣。","importance":2,"resolvable":true,"payoffHints":["官仓旧账"]},
                  {"content":"避难所守门人的来历","excerpt":"守门人急忙将印章收好。","importance":5,"resolvable":true,
                   "payoffHints":["周二晚","去看看","吃饭后","官","  封存军籍  ","封存军籍"]},
                  {"content":"夜间指印的来历","excerpt":"窗扇留下一枚指印。","importance":4,"payoffHints":["旧主复生"]},
                  {"content":"暗河来处","excerpt":"夜半听得水响。","importance":5,"resolvable":false,"payoffHints":["秘密引水渠"]}
                ]}
                """);
        var item = planItem(1);
        item.setChapterType(cn.novel.yonren.types.enums.ChapterType.NORMAL);
        var summary = service.summarize(storyVO(), item, "她捡起半枚铜扣。守门人急忙将印章收好。窗扇留下一枚指印。夜半听得水响。", 1, null);
        assertEquals("normal", summary.getChapterType());
        var seeds = summary.getForeshadowSeeds();
        assertEquals(List.of(), seeds.get(0).getPayoffHints());
        assertEquals(Boolean.TRUE, seeds.get(0).getResolvable());
        assertEquals(List.of("封存军籍"), seeds.get(1).getPayoffHints());
        assertEquals(List.of(), seeds.get(2).getPayoffHints());
        assertNull(seeds.get(2).getResolvable());
        assertEquals(List.of(), seeds.get(3).getPayoffHints());
        assertEquals(Boolean.FALSE, seeds.get(3).getResolvable());
        assertEquals(List.of("谁留下半枚铜扣", "避难所守门人的来历"), summary.getForeshadowingNew());
    }

    @Test
    void summarize_validatesForeshadowSeedExcerptAgainstContent() {
        enableAutoExtractForeshadow();
        // excerpt 必须是当章正文连续子串：编造引用置空，真实引用保留，超长截断
        String json = "{\"summary\":\"剧情。\",\"characterStates\":[],"
                + "\"foreshadowingNew\":[\"体内雷纹的来历\"],"
                + "\"foreshadowSeeds\":["
                + "{\"content\":\"体内雷纹的来历\",\"excerpt\":\"雷纹在他丹田碎裂时烫了一下\",\"importance\":4},"
                + "{\"content\":\"编造的伏笔\",\"excerpt\":\"这句正文里根本没有\"}],"
                + "\"timePoint\":\"当夜\"}";
        stubModel(json);

        ChapterSummaryEntity summary = service.summarize(storyVO(), planItem(2),
                "小陈跌坐石缝，怀中古物发烫，雷纹在他丹田碎裂时烫了一下。", 2, null);

        assertNotNull(summary);
        assertEquals(2, summary.getForeshadowSeeds().size());
        assertEquals("雷纹在他丹田碎裂时烫了一下", summary.getForeshadowSeeds().get(0).getExcerpt());
        assertEquals(4, summary.getForeshadowSeeds().get(0).getImportance());
        assertNull(summary.getForeshadowSeeds().get(1).getExcerpt());
        assertNull(summary.getForeshadowSeeds().get(1).getImportance());
        assertEquals("编造的伏笔", summary.getForeshadowSeeds().get(1).getContent());
    }

    @Test
    void summarizeDiscardsModelSuppliedForeshadowMetadataButKeepsClaims() {
        enableAutoExtractForeshadow();
        stubModel("""
                {"summary":"沈砚归还北门钥匙后，在窗下拾到一枚陌生铜钱。",
                 "chapterNo":99,"manuscriptHash":"model-hash","foreshadowSequence":999,
                 "foreshadowResult":{"version":1,"manuscriptHash":"model-hash","plantings":[],"resolutions":[
                   {"foreshadowId":"F1-1","status":"CONFIRMED","source":"MODEL","quote":"沈砚归还北门钥匙。"}]},
                 "foreshadowClosures":[{"foreshadowId":"F1-1","decision":"DONE","actualPayoffChapter":2}],
                 "foreshadowingNew":["陌生铜钱的来历"],
                 "foreshadowSeeds":[{"content":"陌生铜钱的来历","excerpt":"沈砚在窗下拾到一枚陌生铜钱。",
                   "foreshadowId":"F99-99","scheduleId":"S1-1","scheduledPayoffChapter":99}],
                 "foreshadowResolutionClaims":[{"foreshadowId":"F1-1","content":"沈砚归还北门钥匙","quote":"沈砚归还北门钥匙。"}]}
                """);

        var summary = service.summarize(storyVO(), planItem(2), "沈砚归还北门钥匙。沈砚在窗下拾到一枚陌生铜钱。", 2, null,
                List.of("[F1-1] 沈砚归还北门钥匙"));

        assertEquals(2, summary.getChapterNo());
        assertEquals(1L, summary.getForeshadowSequence());
        assertNull(summary.getManuscriptHash());
        assertNull(summary.getForeshadowResult());
        assertNull(summary.getForeshadowClosures());
        assertEquals(List.of("F1-1"), summary.getForeshadowingResolved(),
                "单次摘要应直接将白名单内有效回收编号写入 foreshadowingResolved，不再依赖二次裁决");
        var seed = summary.getForeshadowSeeds().get(0);
        assertEquals("F2-1", seed.getForeshadowId());
        assertEquals("S1-1", seed.getScheduleId(), "回抄 S 只是供裁决用的候选");
        assertNull(seed.getScheduledPayoffChapter());
        assertEquals(List.of(new ChapterSummaryEntity.ForeshadowResolutionClaim(
                "F1-1", "沈砚归还北门钥匙", "沈砚归还北门钥匙。")), summary.getForeshadowResolutionClaims());
    }

    @Test
    void editedForeshadowIdsPreserveOnlyUnchangedSeedsAndNeverReusePastSequence() {
        var oldKept = new ChapterSummaryEntity.SeedEntry("银铃的来历", "沈砚捡到一枚银铃。", 3);
        oldKept.setForeshadowId("F8-1");
        var oldChanged = new ChapterSummaryEntity.SeedEntry("铜铃的来历", "沈砚在门前捡到一枚铜铃。", 3);
        oldChanged.setForeshadowId("F8-2");
        var previous = ChapterSummaryEntity.builder().chapterNo(8).foreshadowSequence(5L)
                .foreshadowSeeds(List.of(oldKept, oldChanged)).build();
        var changed = new ChapterSummaryEntity.SeedEntry("铜铃的来历", "沈砚在井底捡到一枚铜铃。", 3);
        var kept = new ChapterSummaryEntity.SeedEntry("银铃的来历", "沈砚捡到一枚银铃。", 3);
        var edited = ChapterSummaryEntity.builder().chapterNo(8).foreshadowSeeds(List.of(changed, kept)).build();

        ChapterSummaryService.preserveForeshadowIds(previous, edited);

        assertEquals("F8-1", kept.getForeshadowId());
        assertEquals("F8-6", changed.getForeshadowId(), "引文发生变化，应从既有水位向上分配");
        assertEquals(6L, edited.getForeshadowSequence());

        var cleared = ChapterSummaryEntity.builder().chapterNo(8).build();
        ChapterSummaryService.preserveForeshadowIds(edited, cleared);
        assertEquals(6L, cleared.getForeshadowSequence(), "删空本章伏笔也不得丢失水位");
        var added = new ChapterSummaryEntity.SeedEntry("暗门来历", "柜子背后露出一道暗门。", 3);
        var laterEdit = ChapterSummaryEntity.builder().chapterNo(8).foreshadowSeeds(List.of(added)).build();
        ChapterSummaryService.preserveForeshadowIds(cleared, laterEdit);
        assertEquals("F8-7", added.getForeshadowId());
    }

    @Test
    void diagnosticsBelongToTheSummaryReturnedByThatCall() {
        enableAutoExtractForeshadow();
        stubModel("""
                {"summary":"他拾起铜钥匙。","foreshadowSeeds":[
                  {"content":"铜钥匙能打开哪扇门","excerpt":"他拾起铜钥匙","resolvable":true}
                ],"foreshadowingResolved":["意外找到灯油"]}
                """);
        var first = service.summarizeWithDiagnostics(storyVO(), planItem(2), "他拾起铜钥匙。", 2, null,
                List.of("[F1-1] 渡口的船何时返航"), List.of());
        assertEquals(List.of("意外找到灯油"), first.ledgerMismatch().resolved());
        assertEquals(List.of("铜钥匙能打开哪扇门"), first.seedNewSync().added());
        assertEquals(first.seedNewSync().added(), first.summary().getForeshadowingNew());

        stubModel("""
                {"summary":"渡船返航。","foreshadowingResolved":["F1-1"]}
                """);
        var second = service.summarizeWithDiagnostics(storyVO(), planItem(3), "渡船返航。", 3, null,
                List.of("[F1-1] 渡口的船何时返航"), List.of());
        assertNull(second.ledgerMismatch());
        assertNull(second.seedNewSync());
    }

    @Test
    void summarize_verifiedEvidenceKeepsEntryInLedger() {
        // evidence 是当章正文连续子串：状态留在账本，pendingFacts 为空
        String json = "{\"summary\":\"剧情。\","
                + "\"characterStates\":[{\"name\":\"小陈\",\"status\":\"重伤\","
                + "\"evidence\":\"小陈咬破舌尖，强行催动古物\"," + narration("小陈", "小陈咬破舌尖，强行催动古物。镜面裂开一道细纹。") + "}],"
                + "\"itemStates\":[{\"name\":\"古物\",\"status\":\"镜面裂开细纹\","
                + "\"evidence\":\"镜面裂开一道细纹\"," + narration("古物", "小陈咬破舌尖，强行催动古物。镜面裂开一道细纹。") + "}],"
                + "\"timePoint\":\"当夜\"}";
        stubModel(json);

        ChapterSummaryEntity summary = service.summarize(storyVO(), planItem(2),
                "小陈咬破舌尖，强行催动古物。镜面裂开一道细纹。", 2, null);

        assertEquals(1, summary.getCharacterStates().size());
        assertEquals(1, summary.getItemStates().size());
        assertNull(summary.getPendingFacts());
    }

    @Test
    void summarizeDoesNotStoreVoiceAsCharacterState() {
        stubModel("""
                {"summary":"周管事走进院里。","characterStates":[
                  {"name":"周管事","status":"【腔调：说话尖刻伤人，开口先摇头】进院","evidence":"周管事走进院里","evidenceSupport":{"version":1,"attribution":"EXPLICIT_NARRATION","subject":"周管事","context":"周管事走进院里。赵岩没开口。"}},
                  {"name":"赵岩","status":"【腔调：惜字如金】","evidence":"赵岩没开口"}
                ]}
                """);
        var summary = service.summarize(storyVO(), planItem(2), "周管事走进院里。赵岩没开口。", 2, null);
        assertEquals(1, summary.getCharacterStates().size());
        assertEquals("进院", summary.getCharacterStates().get(0).getStatus());
        assertTrue(new ConsistencyIndexService().rebuild(List.of(summary), null).getInjuries().isEmpty());

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        assertTrue(captor.getValue().getUserPrompt().contains("禁写腔调与推测心理"));
    }

    @Test
    void summarize_fabricatedEvidenceQuarantinesEntry() {
        // evidence 非当章正文子串（编造/漂移）：该条移出三账本，隔离至待人工确认
        String json = "{\"summary\":\"剧情。\","
                + "\"characterStates\":["
                + "{\"name\":\"小陈\",\"status\":\"重伤\",\"evidence\":\"小陈咬破舌尖，强行催动古物\"," + narration("小陈", "小陈咬破舌尖，强行催动古物。镜面裂开一道细纹。") + "},"
                + "{\"name\":\"赵阔\",\"status\":\"已飞升\",\"evidence\":\"正文里根本没有这句话\"}],"
                + "\"itemStates\":[{\"name\":\"古物\",\"status\":\"碎裂\",\"evidence\":\"碎成了八瓣\"}],"
                + "\"timePoint\":\"当夜\"}";
        stubModel(json);

        ChapterSummaryEntity summary = service.summarize(storyVO(), planItem(2),
                "小陈咬破舌尖，强行催动古物。镜面裂开一道细纹。", 2, null);

        // 可验证的入账本，编造的隔离待人工确认（不入账本前缀）
        assertEquals(1, summary.getCharacterStates().size());
        assertEquals("小陈", summary.getCharacterStates().get(0).getName());
        assertEquals(0, summary.getItemStates().size());
        assertNotNull(summary.getPendingFacts());
        assertEquals(2, summary.getPendingFacts().size());
        assertEquals("赵阔", summary.getPendingFacts().get(0).getName());
        assertEquals("古物", summary.getPendingFacts().get(1).getName());
    }

    @Test
    void summarize_missingEvidenceGoesToPendingForAdjudication() {
        // 修正：未附 evidence（降级路径/模型未遵从）**不再直接入账**。
        // 原实现是后门——模型只要不写引文，状态就全部绕过反编造门进账本，
        // 且裁决层永远看不到它们。现转入挂起层：
        //  · 必须带 sourceAccount（否则裁决回写按 CHARACTER 兜底，物品/势力会被写错账）
        //  · evidenceTier 留空（adjudicable 对空档位放行 → 走 L1 裁决拟稿并经 EvidenceMatch 复核）
        String json = "{\"summary\":\"剧情。\","
                + "\"characterStates\":[{\"name\":\"小陈\",\"status\":\"重伤\"}],"
                + "\"timePoint\":\"当夜\"}";
        stubModel(json);

        ChapterSummaryEntity summary = service.summarize(storyVO(), planItem(2), "第2章正文……", 2, null);

        assertTrue(summary.getCharacterStates() == null || summary.getCharacterStates().isEmpty(),
                "未附证据的状态不得直接入账本");
        assertNotNull(summary.getPendingFacts());
        assertEquals(1, summary.getPendingFacts().size());
        ChapterSummaryEntity.StateEntry pending = summary.getPendingFacts().get(0);
        assertEquals("小陈", pending.getName());
        assertEquals(ChapterSummaryEntity.AccountKind.CHARACTER.getCode(), pending.getSourceAccount(),
                "挂起条目必须记录来源账本，裁决回写才不会错账");
        assertTrue(pending.getEvidenceTier() == null || pending.getEvidenceTier().isBlank(),
                "档位留空才可进入裁决（adjudicable 对空档位放行）");
    }

    @Test
    void summarize_promptCarriesPendingForeshadowLedgerForResolutionClaims() {
        enableAutoExtractForeshadow();
        String json = "{\"summary\":\"剧情。\",\"characterStates\":[],\"timePoint\":\"当夜\"}";
        stubModel(json);

        service.summarize(storyVO(), planItem(2), "正文", 2, null,
                List.of("[F1-1] 洛恩腕侧旧伤疤与旧库残页上的半枚印记相似"));

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.contains("【此前埋设、尚未回收的伏笔账】"));
        assertTrue(prompt.contains("[F1-1] 洛恩腕侧旧伤疤与旧库残页上的半枚印记相似"));
        assertTrue(prompt.contains("foreshadowingResolved"));
        assertTrue(prompt.contains("无需填写 payoffHints"));
        assertTrue(prompt.contains("evidence"));
        assertTrue(prompt.contains("严禁改写、拼接或概括"));
    }

    @Test
    void summarize_promptDistinguishesResolutionClaimsFromAuthoritativeMetadata() {
        enableAutoExtractForeshadow();
        stubModel("{\"summary\":\"剧情。\",\"characterStates\":[],\"timePoint\":\"当夜\"}");

        service.summarize(storyVO(), planItem(2), "正文", 2, null,
                List.of("[F1-1] 洛恩腕侧旧伤疤与旧库残页上的半枚印记相似"));

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.contains("foreshadowingResolved"), prompt);
        assertTrue(prompt.contains("仅承诺、打算、尝试、猜测或再次提及均不算"), prompt);
        assertTrue(prompt.contains("无实际兑现一律填 []"), prompt);
        assertFalse(prompt.contains("foreshadowingResolved 留空数组"), prompt);
    }

    /**
     * 回收清单的机械兜底：去空、去重，但**刻意不丢弃**未匹配账本的条目。
     *
     * 真实兑现的措辞可能与账本不完全一致，误删等于永久丢掉一次回收——而回收一旦丢失，
     * 该线就再也不会关账。未命中只作观测信号（WARN），与体检的「清账静默兑现」同源。
     */
    @Test
    void summarize_filtersUnmatchedAndRejectsResolvedWhenPendingEmpty() {
        enableAutoExtractForeshadow();
        stubModel("{\"summary\":\"剧情。\",\"characterStates\":[],\"timePoint\":\"当夜\","
                + "\"foreshadowingResolved\":[\" 旧笔记本里的借书卡 \",\"旧笔记本里的借书卡\",\"  \","
                + "\"用自己话写的另一条\"]}");

        ChapterSummaryEntity result = service.summarize(storyVO(), planItem(3), "正文", 3, null,
                List.of("旧笔记本里的借书卡"));

        List<String> resolved = result.getForeshadowingResolved();
        assertEquals(List.of("旧笔记本里的借书卡"), resolved, "只保留匹配候选账本的条目：" + resolved);

        // 无在途候选时绝不新增任何核销（防止模型凭空编造旧编号或把普通剧情标为回收）
        stubModel("{\"summary\":\"剧情。\",\"characterStates\":[],\"timePoint\":\"当夜\","
                + "\"foreshadowingResolved\":[\"F1-1\",\"意外找到灯油\"]}");
        ChapterSummaryEntity emptyPending = service.summarize(storyVO(), planItem(4), "正文", 4, null, List.of());
        assertTrue(emptyPending.getForeshadowingResolved().isEmpty(),
                "候选为空时不得新增核销：" + emptyPending.getForeshadowingResolved());
    }

    private void stubModel(String content) {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(content);
    }

    private void stubModelSequence(String first, String second) {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(first, second);
    }

    private StoryVO storyVO() {
        return new StoryVO();
    }

    @Test
    void summarize_promptInjectsRecentDeduplicatedKnownPlacesAtMost12() {
        stubModel("{\"summary\":\"剧情。\",\"characterStates\":[],\"timePoint\":\"当夜\",\"placePoint\":\"旧巷杂货铺\"}");
        List<ChapterSummaryEntity> history = new java.util.ArrayList<>();
        for (int i = 1; i <= 14; i++) {
            String place = i <= 2 ? "重复地点一" : (i == 13 ? "  " : "地点-" + i);
            history.add(ChapterSummaryEntity.builder()
                    .chapterNo(i)
                    .timePoint("1999年3月" + i + "日")
                    .placePoint(place)
                    .build());
        }
        // 第14章与第12章同地点，验证去重并按最近顺序保留
        history.get(13).setPlacePoint("地点-12");

        service.summarize(storyVO(), planItem(15), "正文", 15, null, null, history);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.contains("若仍在下方【已有地点名】中，请原样复用"), prompt);
        assertTrue(prompt.contains("【已有地点名（同一地点请原样复用）】"), prompt);
        int blockStart = prompt.indexOf("【已有地点名（同一地点请原样复用）】\n") + "【已有地点名（同一地点请原样复用）】\n".length();
        int blockEnd = prompt.indexOf("\n\n【本章正文】", blockStart);
        String placeLine = prompt.substring(blockStart, blockEnd);
        String[] places = placeLine.split("、");
        assertEquals(11, places.length, "去重且跳过空白后应含 地点-12..地点-3 及 重复地点一：" + placeLine);
        assertEquals("地点-12", places[0]);
        assertEquals("重复地点一", places[places.length - 1]);
    }

    @Test
    void doesNotBackfillPromisedMoneyFromAMixedSentence() {
        stubModel("{\"summary\":\"双方另约日期。\",\"cultivationRealm\":\"无\"}");
        var money = service.summarize(storyVO(), planItem(1), "再等一两天，就能还上一两银子。", 1, null);
        assertTrue(money.getConsistencyFacts() == null || money.getConsistencyFacts().isEmpty());
        assertNull(money.getCultivationRealm());
        var delay = service.summarize(storyVO(), planItem(2), "他还要等一两年才能结清欠款。", 2, null);
        assertTrue(delay.getConsistencyFacts() == null || delay.getConsistencyFacts().isEmpty());
    }

    @Test
    void summarize_doesNotTreatQuotedOrUnattributedNumbersAsHardFacts() {
        stubModel("{\"summary\":\"交易完成。\",\"characterStates\":[],\"timePoint\":\"当日\"}");
        String body = "掌柜打开木箱点验后笑道，这趟押镖辛苦，按约当场付清赏银三百两。"
                + "另一侧星港报价两千信用点，总算是把这一单落定了。";

        ChapterSummaryEntity result = service.summarize(storyVO(), planItem(4), body, 4, null);

        assertTrue(result.getConsistencyFacts() == null || result.getConsistencyFacts().isEmpty());

        ChapterSummaryEntity isolated = service.summarize(
                storyVO(), planItem(5), "街口有人提起某资产三百块，却谁也说不清是何物。", 5, null);
        assertTrue(isolated.getConsistencyFacts() == null || isolated.getConsistencyFacts().isEmpty(),
                "已移除脱敏占位词某资产，孤立提及不得触发经济数值回填: " + isolated.getConsistencyFacts());
    }

    @Test
    void summarize_partialSalvagePreservesClockPlaceAndPriorStatesWithoutRollback() {
        String brokenJson = "{\"summary\":\"陆远山前往厂里询问老赵，带回资金被冻结的实情。\",\"timePoint\":\"2002年2月20日上午\",\"characterStates\":123}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(brokenJson, brokenJson);

        ChapterSummaryEntity ch1 = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .placePoint("陆家弄堂")
                .timePoint("2002年2月19日清晨")
                .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder()
                        .elapsedDays(0)
                        .dayPhase(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.DayPhase.MORNING)
                        .climateOrSeason("冬末寒意")
                        .displayTime("2002年2月19日清晨")
                        .build())
                .characterStates(List.of(FactAuthorityFixtures.observedState("陆远山", "决定去厂里询问财务", "他拿起外套出门。")))
                .itemStates(List.of(FactAuthorityFixtures.observedState("旧日历", "停在初八", "日历挂在墙上。")))
                .build();

        ChapterPlanItemEntity ch2Plan = planItem(2);
        ch2Plan.setContinuity(cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.builder()
                .mode(cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ContinuityMode.TIME_SKIP)
                .deltaDays(1)
                .startPhase(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.DayPhase.DAWN)
                .endPhase(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.DayPhase.MORNING)
                .climateOrSeason("冬末寒意")
                .displayTime("2002年2月20日上午")
                .openingMove(cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.OpeningMove.TIME_BRIDGE)
                .closingMove(cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ClosingMove.CONCRETE_DECISION)
                .build());

        ChapterSummaryEntity salvaged = service.summarize(
                storyVO(), ch2Plan, "正文内容", 2, null, null, List.of(ch1));

        assertTrue(salvaged.isPartial());
        assertNotNull(salvaged.getStoryClock());
        assertEquals(1, salvaged.getStoryClock().getElapsedDays(), "partial 降级不得把天数回滚回第1章的 0");
        assertEquals("冬末寒意", salvaged.getStoryClock().getClimateOrSeason());
        assertEquals("2002年2月20日上午", salvaged.getTimePoint());
        assertEquals("陆家弄堂", salvaged.getPlacePoint());
        assertNull(salvaged.getCharacterStates(), "降级章不得复制前章人物状态伪装成本章新观察");
        assertNull(salvaged.getItemStates(), "降级章不得复制前章物品状态伪装成本章新观察");
        // 读取端自动带原来源章（第1章）继承前章有效状态，不回滚也不丢原来源
        var ledgerAfterSalvage = new ChapterMemoryService(new ForeshadowPriorityService())
                .ledgerBefore(List.of(ch1, salvaged), 3);
        assertEquals(1, ledgerAfterSalvage.characters().size());
        assertEquals("陆远山", ledgerAfterSalvage.characters().get(0).getName());
        assertEquals(1, ledgerAfterSalvage.characters().get(0).getStateChapterNo());
        assertEquals(1, ledgerAfterSalvage.items().size());
        assertEquals("旧日历", ledgerAfterSalvage.items().get(0).getName());
        assertEquals(1, ledgerAfterSalvage.items().get(0).getStateChapterNo());
    }

    private static void assertSeparateStateSources(String prompt) {
        assertTrue(prompt.contains("stateSnapshot"));
        assertTrue(prompt.contains("characterStates"));
        assertTrue(prompt.contains("itemStates"));
        assertFalse(prompt.contains("evidenceSupport"));
    }

    private ChapterPlanItemEntity planItem(int chapterNo) {
        ChapterPlanItemEntity item = new ChapterPlanItemEntity();
        item.setChapterNo(chapterNo);
        item.setTitle(chapterNo == 2 ? "古物奇谈" : "比试前夜");
        return item;
    }

    @Test
    void applyModeExtractsCharacterEffectsWithFaultToleranceAndFeedsNextChapterProjection() {
        var props = new cn.novel.yonren.domain.novel.config.StoryProperties();
        props.getNarrative().setMode(cn.novel.yonren.domain.novel.config.StoryProperties.NarrativeProperties.Mode.APPLY);
        service.setStoryProperties(props);

        String ch1Text = "沈砚当众撤回协助调查的承诺。林青怀疑周贵暗中调换了账册。周贵要求沈砚立刻交出密钥，沈砚没有答应。";
        String responseJson = """
                {
                  "summary": "沈砚拒交密钥并观察周贵动向。",
                  "verifiableDetails": ["沈砚没有答应", "计划里写的交付钥匙", "周贵要求……没有答应", " "],
                  "characterStates": [{"name":"沈砚","status":"拒交密钥","evidence":"沈砚没有答应","evidenceSupport":{"version":1,"attribution":"EXPLICIT_NARRATION","subject":"沈砚","context":"沈砚当众撤回协助调查的承诺。林青怀疑周贵暗中调换了账册。周贵要求沈砚立刻交出密钥，沈砚没有答应。"}}],
                  "characterEffects": [
                    {
                      "character": "林青",
                      "kind": "BELIEF",
                      "key": "账册调换",
                      "state": "SUSPECTED",
                      "value": "周贵暗中调换了账册",
                      "evidence": "林青怀疑周贵暗中调换了账册。",
                      "acquisition": "观察推断",
                      "characterId": "spoof-char",
                      "factId": "spoof-fact",
                      "effectId": "spoof-effect",
                      "chapterNo": 99,
                      "manuscriptHash": "spoof-hash"
                    },
                    {
                      "character": "沈砚",
                      "kind": "COMMITMENT",
                      "key": "交出密钥",
                      "state": "REQUESTED",
                      "value": "周贵要求交出密钥",
                      "evidence": "周贵要求沈砚立刻交出密钥，沈砚没有答应。",
                      "acquisition": "当面请求"
                    },
                    {
                      "character": "沈砚",
                      "kind": "DECISION",
                      "key": "只存在于计划",
                      "state": "ESTABLISHED",
                      "value": "计划文本不能作证",
                      "evidence": "计划里写的交付钥匙"
                    },
                    "corrupt-item-not-an-object"
                  ],
                  "characterBeats": [
                    "bad-beat-string"
                  ]
                }""";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(responseJson);

        ChapterPlanItemEntity plan = planItem(1);
        plan.setGoal("计划里写的交付钥匙");
        var result = service.summarizeWithDiagnostics(storyVO(), plan, ch1Text, 1, null, null, List.of());

        var captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String sentPrompt = captor.getValue().getUserPrompt();
        assertTrue(sentPrompt.contains("characterEffects"));
        assertSeparateStateSources(sentPrompt);
        assertTrue(sentPrompt.contains("禁止引用计划内容作正文证据"));
        assertFalse(sentPrompt.contains(plan.getGoal()));
        assertFalse(sentPrompt.contains("【本章计划"));
        assertEquals(List.of("沈砚没有答应"), result.summary().getVerifiableDetails());

        ChapterSummaryEntity summary = result.summary();
        assertFalse(summary.isPartial(), "人物数组存在坏元素不得导致主摘要降级为 partial");
        assertEquals(1, summary.getCharacterStates().size());
        assertTrue(result.characterDiagnostics().extractionPrompted());
        assertTrue(result.characterDiagnostics().effectsFieldPresent());
        assertEquals(4, result.characterDiagnostics().effectsRawCount());
        assertEquals(1, result.characterDiagnostics().effectsParseFailed());
        assertEquals(1, result.characterDiagnostics().beatsParseFailed());

        ChapterManuscript manuscript = new ChapterManuscript(1, summary.getTitle(), ch1Text);
        summary.setManuscriptHash(manuscript.hash());
        var bindResult = CharacterEvidenceBinder.bind(summary, manuscript, List.of(), false);
        assertEquals(2, bindResult.effectsAccepted());
        assertEquals(1, bindResult.effectsPending(), "计划里的假证据应被隔离至 pending");
        assertNotEquals("spoof-fact", summary.getCharacterEffects().get(0).factId());
        assertEquals(manuscript.hash(), summary.getCharacterEffects().get(0).manuscriptHash());

        var snapshot = CharacterStateProjector.project(List.of(summary), 2);
        assertEquals(2, snapshot.facts().size());
        String planPromptBlock = CharacterStateProjector.render(List.of(summary), 2, List.of("林青", "沈砚"));
        assertTrue(planPromptBlock.contains("BELIEF/SUSPECTED"));
        assertTrue(planPromptBlock.contains("COMMITMENT/REQUESTED"));

        // 安静章节返回显式空数组
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"summary":"众人在院中喝茶歇息，无新决定。","characterEffects":[],"characterBeats":[]}
                """);
        var quiet = service.summarizeWithDiagnostics(storyVO(), planItem(2), "众人在院中喝茶歇息。", 2, null, null, List.of(summary));
        assertTrue(quiet.characterDiagnostics().effectsFieldPresent());
        assertEquals(0, quiet.characterDiagnostics().effectsRawCount());
        assertEquals(0, quiet.summary().getCharacterEffects().size());
        // 下一章摘要提示应注入第1章可引用的活跃事项
        verify(llmGateway, times(2)).complete(any(), captor.capture());
        assertTrue(captor.getValue().getUserPrompt().contains("可引用历史人物事项"));
        assertTrue(captor.getValue().getUserPrompt().contains("referenceId="));
    }

    @Test
    void malformedEventsAreIsolatedAndSubjectiveOrInventedEvidenceDoesNotOpen() {
        var props = new cn.novel.yonren.domain.novel.config.StoryProperties();
        props.getNarrative().setMode(cn.novel.yonren.domain.novel.config.StoryProperties.NarrativeProperties.Mode.APPLY);
        service.setStoryProperties(props);
        String body = "据说他已经签字。林默当场接下委托。";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"summary":"林默接下委托","eventCandidates":[false,{"kind":"BAD"},
                {"kind":"OPEN","question":"签约","quote":"他已经签字","attribution":"EXPLICIT_NARRATION"},
                {"kind":"OPEN","question":"付款","quote":"已付定金","attribution":"EXPLICIT_NARRATION"},
                {"kind":"OPEN","question":"能否履约","quote":"林默当场接下委托","attribution":"EXPLICIT_NARRATION"}]}
                """);
        var summary = service.summarize(storyVO(), planItem(1), body, 1, null);
        assertFalse(summary.isPartial());
        var ms = new cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript(1, summary.getTitle(), body);
        summary.setManuscriptHash(ms.hash());
        var bound = EventEvidenceBinder.bind(List.of(), NarrativeReplay.through(List.of(), 0), summary, ms);
        assertEquals(1, bound.definitions().size());
        assertEquals("能否履约", bound.definitions().get(0).question());
        assertNotNull(summary.getNarrativeDiagnostics());
        assertEquals(2, summary.getNarrativeDiagnostics().size());
        assertTrue(summary.getNarrativeDiagnostics().stream().allMatch(
                d -> d.category() == cn.novel.yonren.domain.novel.model.valobj.narrative.NarrativeDiagnostic.Category.CANDIDATE_REJECTED));
        assertTrue(summary.getNarrativeDiagnostics().stream().anyMatch(d -> d.reason().contains("主观或未发生词")));
        assertTrue(summary.getNarrativeDiagnostics().stream().anyMatch(d -> d.reason().contains("未在正文连续命中")));
        assertNull(summary.getNarrativePending(), "未入库候选拒收不应写入污染全局历史的 narrativePending");
        verify(llmGateway).complete(any(), any(LlmCall.class));
    }

    @Test
    void existingQuestionUsesCloseOutcomeAndSeparateForeshadowLedger() {
        var props = new cn.novel.yonren.domain.novel.config.StoryProperties();
        props.getNarrative().setMode(cn.novel.yonren.domain.novel.config.StoryProperties.NarrativeProperties.Mode.APPLY);
        props.getSummary().setAutoExtractForeshadow(true);
        service.setStoryProperties(props);
        var opening = new ChapterManuscript(1, "登记", "她要核对登记簿。");
        String body = "登记簿已核对，末页少一行。";
        stubModelSequence("""
                {"summary":"等待核对","eventCandidates":[{"kind":"OPEN","question":"登记簿是否核对完毕",
                 "quote":"她要核对登记簿","attribution":"EXPLICIT_NARRATION"}]}
                """, """
                {"summary":"她核对完登记簿，发现缺行。","eventCandidates":[
                  {"ref":"E1","kind":"CLOSE","outcome":"RESOLVED","fact":"已核对",
                   "quote":"登记簿已核对","attribution":"EXPLICIT_NARRATION"},
                  {"kind":"OPEN","question":"末页为何缺行","quote":"末页少一行","attribution":"EXPLICIT_NARRATION"}]}
                """);
        var history = new java.util.ArrayList<ChapterSummaryEntity>();
        for (var ms : List.of(opening, new ChapterManuscript(2, "核对", body))) {
            var prior = NarrativeReplay.through(history, ms.chapterNo()-1);
            var s = service.summarizeWithDiagnostics(storyVO(), planItem(ms.chapterNo()), ms.content(),
                    ms.chapterNo(), null, List.of("[F1-1] 未知的去向"), history).summary();
            s.setManuscriptHash(ms.hash());
            var bound = EventEvidenceBinder.bind(history, prior, s, ms);
            s.setNarrativeFrame(NarrativeFrameBuilder.build(
                    prior, s, ms, bound.definitions(), bound.changes(), List.of(), "v1"));
            history.add(s);
        }
        var view = NarrativeReplay.through(history, 2);
        assertTrue(view.isClosed(history.get(0).getNarrativeFrame().newDefinitions().get(0).eventId()));
        assertEquals(1, view.openEventIds().size());
        var calls = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway, times(2)).complete(any(), calls.capture());
        String prompt = calls.getAllValues().get(1).getUserPrompt();
        assertTrue(prompt.contains("E1 OPEN 登记簿是否核对完毕"));
        assertTrue(prompt.contains("\"kind\":\"CLOSE\"") && prompt.contains("\"outcome\":\"RESOLVED\""));
        assertTrue(prompt.contains("E 编号不得填入 foreshadowResolutionClaims"));
        assertTrue(prompt.endsWith(body));
    }

    @Test
    void rejectedQuoteIsRecoverableOutsideStoryMemoryEvenWhenAnEarlierCandidateFailedToParse() {
        var props = new StoryProperties();
        props.getNarrative().setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        service.setStoryProperties(props);
        stubModel("""
                {"summary":"签约完毕","eventCandidates":[{"kind":"BAD"},
                  {"ref":"E1","kind":"CLOSE","quote":"甲说：签约了","fact":"签约了","outcome":"RESOLVED","attribution":"EXPLICIT_NARRATION"},
                  {"kind":"OPEN","question":"何时交付","quote":"交付日期待定","attribution":"EXPLICIT_NARRATION"}]}
                """);
        var ms = new ChapterManuscript(2, "签约", "签约了。交付日期待定。");
        var result = service.summarizeWithDiagnostics(storyVO(), planItem(2), ms.content(), 2, null, null, List.of());
        var s = result.summary();
        s.setManuscriptHash(ms.hash());
        s.setEventReferenceTable(java.util.Map.of("E1", "evt-one"));
        var bound = EventEvidenceBinder.bind(List.of(), NarrativeReplay.through(List.of(), 0), s, ms);
        assertEquals(1, bound.changes().size());
        var captured = new java.util.HashMap<String,Object>();
        var recorder = new MechanicalEventRecorder() {
            @Override public void record(java.nio.file.Path dir, String type, java.util.Map<String,Object> fields) {
                assertEquals(TYPE_EVENT_EXTRACTION, type);
                captured.putAll(fields);
            }
        };
        recorder.recordEventExtraction(java.nio.file.Path.of("."), result);
        var trace = com.alibaba.fastjson2.JSON.parseObject(com.alibaba.fastjson2.JSON.toJSONString(captured));
        assertEquals(3, trace.getIntValue("raw"));
        assertEquals(1, trace.getIntValue("parseFailed"));
        assertEquals(2, trace.getIntValue("parsed"));
        assertEquals(ms.hash(), trace.getString("manuscriptHash"));
        assertEquals("evt-one", trace.getJSONObject("refs").getString("E1"));
        var rejected = trace.getJSONObject("rejected");
        assertEquals(1, rejected.size());
        assertEquals("甲说：签约了", rejected.getJSONObject("1").getString("quote"));
        assertFalse(com.alibaba.fastjson2.JSON.toJSONString(s).contains("甲说：签约了"));
    }

    @Test
    void applyPromptIncludesEventCandidatesExampleAndRecordsEventDiagnosticsAndManuscriptTitle() {
        var props = new cn.novel.yonren.domain.novel.config.StoryProperties();
        props.getNarrative().setMode(cn.novel.yonren.domain.novel.config.StoryProperties.NarrativeProperties.Mode.APPLY);
        service.setStoryProperties(props);
        String body = "第5章 传单背面没有编号\n\n周秀兰把传单翻过来，明确定下明天先去核实再谈交钱。";
        var promptCaptor = org.mockito.ArgumentCaptor.forClass(LlmCall.class);
        when(llmGateway.complete(any(), promptCaptor.capture())).thenReturn("""
                {
                  "summary": "周秀兰核对传单背面无编号，定下明日先查问。",
                  "eventCandidates": [
                    {"ref": null, "kind": "OPEN", "question": "传单是否正规", "quote": "周秀兰把传单翻过来，明确定下明天先去核实再谈交钱。", "attribution": "EXPLICIT_NARRATION", "fact": "明天先去核实再谈交钱"}
                  ],
                  "characterEffects": [],
                  "characterBeats": []
                }
                """);
        var item = planItem(5);
        item.setTitle("两句家规");

        var result = service.summarizeWithDiagnostics(storyVO(), item, body, 5, null, null, List.of());
        String sentPrompt = promptCaptor.getValue().getUserPrompt();
        assertTrue(sentPrompt.contains("\"eventCandidates\""), "APPLY 提示词示例必须包含 eventCandidates 字段");
        assertTrue(sentPrompt.contains("新立事件（OPEN"), "APPLY 提示词必须包含首章 OPEN 示例");
        assertTrue(sentPrompt.contains("INTERPRETATION"), "APPLY 提示词必须讲清概括观察使用 INTERPRETATION");
        assertTrue(sentPrompt.contains("宁短勿用省略号") && sentPrompt.contains("宁短勿省"),
                "APPLY 提示词必须给出禁省略号拼接正反例");
        assertTrue(result.characterDiagnostics().eventsFieldPresent());
        assertEquals(1, result.characterDiagnostics().eventsRawCount());
        assertEquals(0, result.characterDiagnostics().eventsParseFailed());
        assertEquals("传单背面没有编号", result.summary().getTitle(), "摘要标题应优先采用正式稿首行实际标题");
        assertEquals("两句家规", result.summary().getPlannedTitle(), "摘要应保留计划原标题作溯源");
    }

    @Test
    void applyPromptGuidesResolutionCriterionAndParsesOptionalField() {
        var props = new cn.novel.yonren.domain.novel.config.StoryProperties();
        props.getNarrative().setMode(cn.novel.yonren.domain.novel.config.StoryProperties.NarrativeProperties.Mode.APPLY);
        service.setStoryProperties(props);
        String body = "第2章 查验单据\n\n周秀兰决定明早去街道司法科核验传单。\n老周也在盘算要不要补交工本费。";
        var promptCaptor = org.mockito.ArgumentCaptor.forClass(LlmCall.class);
        when(llmGateway.complete(any(), promptCaptor.capture())).thenReturn("""
                {
                  "summary": "周秀兰定下明早去司法科核验传单，老周犹豫是否补交工本费。",
                  "eventCandidates": [
                    {
                      "ref": null,
                      "kind": "OPEN",
                      "question": "街道司法科如何认定传单效力？",
                      "resolutionCriterion": "司法科工作人员对传单效力给出明确认定或不予认定结论",
                      "quote": "周秀兰决定明早去街道司法科核验传单。",
                      "attribution": "EXPLICIT_NARRATION"
                    },
                    {
                      "ref": null,
                      "kind": "OPEN",
                      "question": "老周是否补交工本费？",
                      "quote": "老周也在盘算要不要补交工本费。",
                      "attribution": "EXPLICIT_NARRATION"
                    }
                  ],
                  "characterEffects": [],
                  "characterBeats": []
                }
                """);
        var result = service.summarizeWithDiagnostics(storyVO(), planItem(2), body, 2, null, null, List.of());
        String sentPrompt = promptCaptor.getValue().getUserPrompt();
        assertTrue(sentPrompt.contains("\"resolutionCriterion\""), "APPLY 提示词必须引导 OPEN 填写 resolutionCriterion");
        assertTrue(sentPrompt.contains("完成标准"), "APPLY 提示词必须提示核对事件目录中的完成标准");
        assertTrue(sentPrompt.contains("character-fact-"), "APPLY 提示词必须禁止将 character-fact- 填入 eventCandidates.ref");
        assertTrue(sentPrompt.contains("fact 从同一 quote 中逐字截取"), "APPLY 提示词必须保持简洁并要求 fact 逐字出自 quote");
        assertEquals(2, result.summary().getEventCandidates().size());
        assertEquals("司法科工作人员对传单效力给出明确认定或不予认定结论",
                result.summary().getEventCandidates().get(0).resolutionCriterion());
        assertNull(result.summary().getEventCandidates().get(1).resolutionCriterion(),
                "未输出 resolutionCriterion 的兼容候选应解析为 null");
    }

    @Test
    void eventEnumsRejectOrdinalsWithoutLosingOtherCandidates() {
        var props = new StoryProperties();
        props.getNarrative().setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        service.setStoryProperties(props);
        String opening = "双方约好明天决定是否签约。";
        var ms1 = new ChapterManuscript(1, "约定", opening);
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"summary":"双方待签约。","eventCandidates":[
                  {"kind":"open","question":"双方是否签约？","quote":"双方约好明天决定是否签约。",
                   "attribution":"EXPLICIT_NARRATION"}]}
                """);
        var first = service.summarize(storyVO(), planItem(1), opening, 1, null, null, List.of());
        first.setManuscriptHash(ms1.hash());
        var empty = NarrativeReplay.through(List.of(), 0);
        var opened = EventEvidenceBinder.bind(List.of(), empty, first, ms1);
        assertEquals(1, opened.definitions().size());
        first.setNarrativeFrame(NarrativeFrameBuilder.build(empty, first, ms1,
                opened.definitions(), opened.changes(), List.of(), "narrative-v1"));
        var history = List.of(first);
        var prior = NarrativeReplay.through(history, 1);
        String body = "双方已经签约。明天是否交货仍未确定。";
        var ms2 = new ChapterManuscript(2, "签约", body);
        String valid = "\"kind\":\"close\",\"outcome\":\"resolved\"";
        for (String fields : List.of(valid, "\"kind\":7,\"outcome\":\"RESOLVED\"",
                "\"kind\":\"7\",\"outcome\":\"RESOLVED\"", "\"kind\":\"CLOSE\",\"outcome\":0",
                "\"kind\":\"CLOSE\",\"outcome\":\"1\"")) {
            when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                    {"summary":"双方已经签约。","eventCandidates":[
                      {"ref":"E1",%s,"quote":"双方已经签约。","fact":"双方已经签约",
                       "resolutionCriterion":{},"attribution":"EXPLICIT_NARRATION"},
                      {"kind":"OPEN","question":"明天是否交货？","quote":"明天是否交货仍未确定。",
                       "attribution":"EXPLICIT_NARRATION"}]}
                    """.formatted(fields));
            var summary = service.summarize(storyVO(), planItem(2), body, 2, null, null, history);
            summary.setManuscriptHash(ms2.hash());
            var bound = EventEvidenceBinder.bind(history, prior, summary, ms2);
            assertEquals(valid.equals(fields) ? List.of(EventChange.Kind.CLOSE, EventChange.Kind.OPEN)
                            : List.of(EventChange.Kind.OPEN),
                    bound.changes().stream().map(EventChange::kind).toList(), fields);
            if (valid.equals(fields)) assertEquals(StoryEvent.Outcome.RESOLVED, bound.changes().get(0).outcome());
        }
    }

    @Test
    void isolatesMalformedOptionalResolutionCriterionWithoutRelaxingCoreCandidateChecks() {
        var props = new cn.novel.yonren.domain.novel.config.StoryProperties();
        props.getNarrative().setMode(cn.novel.yonren.domain.novel.config.StoryProperties.NarrativeProperties.Mode.APPLY);
        service.setStoryProperties(props);

        // 1. OPEN 候选：正常文本保留标准；缺失/null/空白/数组/对象/布尔/数字均不丢弃有效候选且落帧标准为 null
        String body1 = "第1章 立项\n\n周秀兰决定明早去街道司法科核验传单。";
        var ms1 = new ChapterManuscript(1, "立项", body1);
        var emptyPrior = NarrativeReplay.through(List.of(), 0);

        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {
                  "summary": "周秀兰定下明早去核验传单。",
                  "eventCandidates": [
                    {"ref": null, "kind": "OPEN", "question": "街道司法科如何认定传单效力？",
                     "resolutionCriterion": "司法科工作人员明确答复有效或无效",
                     "quote": "周秀兰决定明早去街道司法科核验传单。", "attribution": "EXPLICIT_NARRATION"}
                  ],
                  "characterEffects": [], "characterBeats": []
                }
                """);
        var normalRes = service.summarizeWithDiagnostics(storyVO(), planItem(1), body1, 1, null, null, List.of());
        assertEquals(0, normalRes.characterDiagnostics().eventsParseFailed());
        normalRes.summary().setManuscriptHash(ms1.hash());
        var normalBound = EventEvidenceBinder.bind(List.of(), emptyPrior, normalRes.summary(), ms1);
        assertEquals(1, normalBound.definitions().size());
        assertEquals("司法科工作人员明确答复有效或无效", normalBound.definitions().get(0).resolutionCriterion());

        // 以完全省略字段作为对照组，逐一核对非文本与空值变体
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {
                  "summary": "周秀兰定下明早去核验传单。",
                  "eventCandidates": [
                    {"ref": null, "kind": "OPEN", "question": "街道司法科如何认定传单效力？",
                     "quote": "周秀兰决定明早去街道司法科核验传单。", "attribution": "EXPLICIT_NARRATION"}
                  ],
                  "characterEffects": [], "characterBeats": []
                }
                """);
        var baselineRes = service.summarizeWithDiagnostics(storyVO(), planItem(1), body1, 1, null, null, List.of());
        baselineRes.summary().setManuscriptHash(ms1.hash());
        var baselineBound = EventEvidenceBinder.bind(List.of(), emptyPrior, baselineRes.summary(), ms1);
        assertEquals(1, baselineBound.definitions().size());
        assertNull(baselineBound.definitions().get(0).resolutionCriterion());

        for (String extraField : List.of(
                ", \"resolutionCriterion\": null",
                ", \"resolutionCriterion\": \"   \\n  \"",
                ", \"resolutionCriterion\": [\"有效\", \"无效\"]",
                ", \"resolutionCriterion\": {\"success\": \"有效\", \"fail\": \"无效\"}",
                ", \"resolutionCriterion\": true",
                ", \"resolutionCriterion\": 123")) {
            when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                    {
                      "summary": "周秀兰定下明早去核验传单。",
                      "eventCandidates": [
                        {"ref": null, "kind": "OPEN", "question": "街道司法科如何认定传单效力？"%s,
                         "quote": "周秀兰决定明早去街道司法科核验传单。", "attribution": "EXPLICIT_NARRATION"}
                      ],
                      "characterEffects": [], "characterBeats": []
                    }
                    """.formatted(extraField));
            var variantRes = service.summarizeWithDiagnostics(storyVO(), planItem(1), body1, 1, null, null, List.of());
            assertEquals(0, variantRes.characterDiagnostics().eventsParseFailed(), "非法可选字段不应导致候选解析失败：" + extraField);
            assertEquals(1, variantRes.summary().getEventCandidates().size(), extraField);
            variantRes.summary().setManuscriptHash(ms1.hash());
            var variantBound = EventEvidenceBinder.bind(List.of(), emptyPrior, variantRes.summary(), ms1);
            assertEquals(baselineBound.definitions(), variantBound.definitions(), "定义应与省略字段时一致：" + extraField);
            assertEquals(baselineBound.changes(), variantBound.changes(), "变化应与省略字段时一致：" + extraField);
            assertEquals(baselineRes.summary().getNarrativeDiagnostics(), variantRes.summary().getNarrativeDiagnostics(), extraField);
        }

        // 2. CLOSE / ADVANCE 上附带多余或畸形 resolutionCriterion：结果与未携带该字段完全一致
        var ch1Summary = baselineRes.summary();
        ch1Summary.setNarrativeFrame(NarrativeFrameBuilder.build(emptyPrior, ch1Summary, ms1,
                baselineBound.definitions(), baselineBound.changes(), List.of(), "narrative-v1"));
        List<ChapterSummaryEntity> history = List.of(ch1Summary);
        String body2 = "第2章 答复\n\n街道司法科干事明确答复传单没有保本条款。";
        var ms2 = new ChapterManuscript(2, "答复", body2);
        var prior1 = NarrativeReplay.through(history, 1);

        for (String kind : List.of("ADVANCE", "CLOSE")) {
            String outcomePart = "CLOSE".equals(kind) ? ", \"outcome\": \"RESOLVED\"" : "";
            String baseJson = """
                    {
                      "summary": "司法科给出明确答复。",
                      "eventCandidates": [
                        {"ref": "E1", "kind": "%s"%s, "fact": "传单没有保本条款",
                         "quote": "街道司法科干事明确答复传单没有保本条款。", "attribution": "EXPLICIT_NARRATION"}
                      ],
                      "characterEffects": [], "characterBeats": []
                    }
                    """.formatted(kind, outcomePart);
            when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(baseJson);
            var baseFollow = service.summarizeWithDiagnostics(storyVO(), planItem(2), body2, 2, null, null, history);
            baseFollow.summary().setManuscriptHash(ms2.hash());
            var baseFollowBound = EventEvidenceBinder.bind(history, prior1, baseFollow.summary(), ms2);
            assertEquals(1, baseFollowBound.changes().size(), "对照组应成功绑定 " + kind);

            for (String extra : List.of(
                    ", \"resolutionCriterion\": \"多余文本\"",
                    ", \"resolutionCriterion\": [\"数组\"]",
                    ", \"resolutionCriterion\": {\"k\": \"v\"}",
                    ", \"resolutionCriterion\": false")) {
                String variantJson = """
                        {
                          "summary": "司法科给出明确答复。",
                          "eventCandidates": [
                            {"ref": "E1", "kind": "%s"%s%s, "fact": "传单没有保本条款",
                             "quote": "街道司法科干事明确答复传单没有保本条款。", "attribution": "EXPLICIT_NARRATION"}
                          ],
                          "characterEffects": [], "characterBeats": []
                        }
                        """.formatted(kind, outcomePart, extra);
                when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(variantJson);
                var varFollow = service.summarizeWithDiagnostics(storyVO(), planItem(2), body2, 2, null, null, history);
                assertEquals(0, varFollow.characterDiagnostics().eventsParseFailed(), kind + extra);
                assertNull(varFollow.summary().getEventCandidates().get(0).resolutionCriterion(), "非 OPEN 候选不应保留标准");
                varFollow.summary().setManuscriptHash(ms2.hash());
                var varFollowBound = EventEvidenceBinder.bind(history, prior1, varFollow.summary(), ms2);
                assertEquals(baseFollowBound.changes(), varFollowBound.changes(), kind + extra);
                assertEquals(baseFollow.summary().getNarrativeDiagnostics(), varFollow.summary().getNarrativeDiagnostics(), kind + extra);
            }
        }

        // 3. 核心必填/枚举约束不得放松：非法 kind、空 quote 在解析阶段拒绝；非法 outcome 经 READ_UNKNOWN_ENUM_VALUES_AS_NULL 置空后在绑定阶段拒绝
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {
                  "summary": "包含非法候选。",
                  "eventCandidates": [
                    {"ref": null, "kind": "BAD_KIND", "question": "问题", "resolutionCriterion": ["数组"],
                     "quote": "街道司法科干事明确答复传单没有保本条款。", "attribution": "EXPLICIT_NARRATION"},
                    {"ref": null, "kind": "OPEN", "question": "问题", "resolutionCriterion": "正常标准",
                     "quote": "   ", "attribution": "EXPLICIT_NARRATION"},
                    {"ref": "E1", "kind": "CLOSE", "outcome": "SUCCESS", "fact": "传单没有保本条款",
                     "resolutionCriterion": {"a": 1},
                     "quote": "街道司法科干事明确答复传单没有保本条款。", "attribution": "EXPLICIT_NARRATION"}
                  ],
                  "characterEffects": [], "characterBeats": []
                }
                """);
        var invalidRes = service.summarizeWithDiagnostics(storyVO(), planItem(2), body2, 2, null, null, history);
        assertEquals(3, invalidRes.characterDiagnostics().eventsRawCount());
        assertEquals(2, invalidRes.characterDiagnostics().eventsParseFailed(), "非法 kind 与空 quote 应在解析阶段拒收");
        assertEquals(1, invalidRes.summary().getEventCandidates().size());
        assertNull(invalidRes.summary().getEventCandidates().get(0).outcome(), "非法 outcome 应被置空");
        assertNull(invalidRes.summary().getEventCandidates().get(0).resolutionCriterion());
        invalidRes.summary().setManuscriptHash(ms2.hash());
        var invalidBound = EventEvidenceBinder.bind(history, prior1, invalidRes.summary(), ms2);
        assertTrue(invalidBound.changes().isEmpty(), "非法 outcome 的 CLOSE 候选不得因清理可选字段而被放行");
        assertFalse(invalidRes.summary().getNarrativeDiagnostics().isEmpty());

        // 4. 混合响应：保留有效候选原顺序与基础摘要，错误计数仅统计真正非法的候选
        String mixedBody = "第1章 混合\n\n周秀兰决定去核验传单。\n老周决定去厂里问清合同。";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {
                  "summary": "周秀兰核验传单，老周询问合同。",
                  "eventCandidates": [
                    {"ref": null, "kind": "OPEN", "question": "传单是否有效？",
                     "resolutionCriterion": ["有效", "无效"],
                     "quote": "周秀兰决定去核验传单。", "attribution": "EXPLICIT_NARRATION"},
                    {"ref": null, "kind": "UNKNOWN", "question": "非法项",
                     "quote": "周秀兰决定去核验传单。", "attribution": "EXPLICIT_NARRATION"},
                    {"ref": null, "kind": "OPEN", "question": "合同能否拿到？",
                     "resolutionCriterion": "拿到正式合同或明确遭拒",
                     "quote": "老周决定去厂里问清合同。", "attribution": "EXPLICIT_NARRATION"}
                  ],
                  "characterEffects": [], "characterBeats": []
                }
                """);
        var mixedRes = service.summarizeWithDiagnostics(storyVO(), planItem(1), mixedBody, 1, null, null, List.of());
        assertEquals("周秀兰核验传单，老周询问合同。", mixedRes.summary().getSummary());
        assertEquals(3, mixedRes.characterDiagnostics().eventsRawCount());
        assertEquals(1, mixedRes.characterDiagnostics().eventsParseFailed());
        assertEquals(2, mixedRes.summary().getEventCandidates().size());
        assertEquals("传单是否有效？", mixedRes.summary().getEventCandidates().get(0).question());
        assertNull(mixedRes.summary().getEventCandidates().get(0).resolutionCriterion());
        assertEquals("合同能否拿到？", mixedRes.summary().getEventCandidates().get(1).question());
        assertEquals("拿到正式合同或明确遭拒", mixedRes.summary().getEventCandidates().get(1).resolutionCriterion());
    }


    @Test
    void structuredObservationRequiresIdentityAndSurvivesSummaryExtraction() {
        var p = new cn.novel.yonren.domain.novel.config.StoryProperties();
        p.getPlan().setStrategy(cn.novel.yonren.domain.novel.config.StoryProperties.PlanProperties.Strategy.ADAPTIVE);
        p.getNarrative().setMode(cn.novel.yonren.domain.novel.config.StoryProperties.NarrativeProperties.Mode.APPLY);
        service.setStoryProperties(p);
        stubModel("""
                {"summary":"收起物品","itemStates":[
                  {"name":"手册","status":"在柜内","evidence":"手册放入柜内","attribute":"LOCATION",
                   "operation":"SET","attributeValue":"柜内","attribution":"EXPLICIT_NARRATION",
                   "evidenceSupport":{"version":1,"attribution":"EXPLICIT_NARRATION","subject":"手册","context":"手册放入柜内。另一册放入柜内。"}},
                  {"name":"另一册","status":"在柜内","priorName":"副本","transition":"CONFLICT",
                   "evidence":"另一册放入柜内","attribute":"LOCATION","operation":"SET",
                   "attributeValue":"柜内","attribution":"EXPLICIT_NARRATION"}]}
                """);
        var text = "手册放入柜内。另一册放入柜内。";
        var result = service.summarizeWithDiagnostics(storyVO(), planItem(1), text, 1, null, List.of(), List.of());
        assertFalse(result.summary().getItemStates().isEmpty());
        verify(llmGateway, times(1)).complete(any(), any(LlmCall.class));
    }

    @Test
    void defaultAutoExtractForeshadowOffRetiresLegacyLedgerAndPreservesHistoryWhenReenabled() {
        var oldSeed = new ChapterSummaryEntity.SeedEntry("账房旧印去向", "账房抽屉里的旧印不见了。", 4);
        oldSeed.setForeshadowId("F1-1");
        var historical = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .title("失印")
                .summary("账房旧印失踪。")
                .foreshadowSeeds(List.of(oldSeed))
                .foreshadowingNew(List.of("账房旧印去向"))
                .build();

        stubModel("""
                {
                  "summary": "林舟查明旧账并顺手记下新线索。",
                  "timePoint": "2002年6月24日傍晚",
                  "placePoint": "账房",
                  "foreshadowSeeds": [{"content": "新出现的匿名信", "excerpt": "桌上留着一封匿名信", "resolvable": true}],
                  "foreshadowingNew": ["新出现的匿名信"],
                  "foreshadowingResolved": ["F1-1", "F9-9"],
                  "foreshadowResolutionClaims": [{"foreshadowId": "F1-1", "content": "账房旧印去向", "quote": "旧账已经核销。"}]
                }
                """);
        var res = service.summarizeWithDiagnostics(storyVO(), planItem(3),
                "桌上留着一封匿名信，旧账已经核销。", 3, null,
                List.of("[F1-1] 账房旧印去向"), List.of(historical));

        assertTrue(res.summary().getForeshadowSeeds().isEmpty(), "默认关闭时应清空 foreshadowSeeds");
        assertTrue(res.summary().getForeshadowingNew().isEmpty(), "默认关闭时应清空 foreshadowingNew");
        assertTrue(res.summary().getForeshadowingResolved().isEmpty(), "默认关闭时应清空 foreshadowingResolved，不核销旧账");
        assertTrue(res.summary().getForeshadowResolutionClaims().isEmpty(), "默认关闭时应清空 foreshadowResolutionClaims");
        assertNull(res.summary().getForeshadowResult());
        assertNull(res.summary().getForeshadowClosures());
        assertNull(res.summary().getForeshadowSequence());
        assertNull(res.seedNewSync());
        assertNull(res.ledgerMismatch(), "默认关闭时应跳过伏笔账对账检测");

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String promptOff = captor.getValue().getUserPrompt();
        assertFalse(promptOff.contains("\"foreshadowSeeds\""), "关闭态 JSON 示例不应要求输出 foreshadowSeeds");
        assertFalse(promptOff.contains("\"foreshadowingResolved\""), "关闭态 JSON 示例不应要求输出 foreshadowingResolved");
        assertFalse(promptOff.contains("\"foreshadowResolutionClaims\""), "关闭态 JSON 示例不应要求输出 foreshadowResolutionClaims");
        assertFalse(promptOff.contains("【此前埋设、尚未回收的伏笔账】"), "即使传入非空候选，关闭态也不得注入旧伏笔账");
        assertFalse(promptOff.contains("foreshadowingResolved："), "关闭态不得输出伏笔核销指令");
        assertFalse(promptOff.contains("统一放入 stateSnapshot.openThreads"), "openThreads 说明应已精简");
        assertTrue(promptOff.contains("仅收会影响后续行动、截至本章末仍未解决的事项"), promptOff);
        assertTrue(promptOff.contains("稳定事实进 durableFacts，普通细节留在正文"), promptOff);

        // 历史章节中的旧自动伏笔数据原封不动；显式重新开启后完整恢复提取与核销流程
        assertEquals(1, historical.getForeshadowSeeds().size());
        assertEquals("F1-1", historical.getForeshadowSeeds().get(0).getForeshadowId());
        enableAutoExtractForeshadow();
        var reopened = service.summarizeWithDiagnostics(storyVO(), planItem(3),
                "桌上留着一封匿名信，旧账已经核销。", 3, null,
                List.of("[F1-1] 账房旧印去向"), List.of(historical));
        assertEquals(List.of("F1-1"), reopened.summary().getForeshadowingResolved(), "显式开启后应恢复历史伏笔核销");
        assertEquals(1, reopened.summary().getForeshadowSeeds().size(), "显式开启后应恢复自动伏笔种子提取");
        verify(llmGateway, times(2)).complete(any(), captor.capture());
        String promptOn = captor.getValue().getUserPrompt();
        assertTrue(promptOn.contains("【此前埋设、尚未回收的伏笔账】"));
        assertTrue(promptOn.contains("[F1-1] 账房旧印去向"));
        assertTrue(promptOn.contains("\"foreshadowSeeds\""));
        assertTrue(promptOn.contains("\"foreshadowingResolved\""));
    }

    @Test
    void shellSnapshotAndSalvageKeepOnlyDurableFactsAndLatestSkipsCarriedAndPartial() {
        var ch1 = ChapterSummaryEntity.builder()
                .chapterNo(1).timePoint("2002年6月20日傍晚").placePoint("老弄堂")
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .currentTime("2002年6月20日傍晚").currentPlace("老弄堂")
                        .durableFacts(List.of(ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                .category("RESOURCE").key("家庭存款").value("五千元").updatedChapter(1).build()))
                        .openThreads(List.of(ChapterSummaryEntity.StoryStateSnapshot.OpenThread.builder()
                                .title("核验厂里欠薪").status("待周一去问").startedChapter(1).build()))
                        .knownFacts(List.of("房租每月两百三十元"))
                        .characterSnapshots(List.of(ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder()
                                .name("陆远山").state("在家整理单据").knows("知晓欠薪数额").build()))
                        .build())
                .build();

        // 1. 模型返回仅有 currentTime/currentPlace 的空壳快照 -> 标记 carriedOnly=true，只继承长期档案，严禁复制旧待办/旧动作
        stubModel("""
                {"summary":"傍晚散步归来。","timePoint":"2002年6月21日傍晚","placePoint":"老弄堂",
                 "stateSnapshot":{"currentTime":"2002年6月21日傍晚","currentPlace":"老弄堂"}}
                """);
        var ch2 = service.summarize(storyVO(), planItem(2), "傍晚散步归来。", 2, null, List.of(), List.of(ch1));
        assertNotNull(ch2.getStateSnapshot());
        assertTrue(ch2.getStateSnapshot().isCarriedOnly(), "空壳快照必须标记 carriedOnly=true");
        assertFalse(ch2.getStateSnapshot().hasConfirmedFullSnapshot(), "carriedOnly 快照不得被视为完整确认快照");
        assertEquals(1, ch2.getStateSnapshot().getSnapshotSourceChapter());
        assertEquals("2002年6月21日傍晚", ch2.getStateSnapshot().getCurrentTime());
        assertEquals(1, ch2.getStateSnapshot().getDurableFacts().size());
        assertEquals("五千元", ch2.getStateSnapshot().getDurableFacts().get(0).getValue());
        assertNull(ch2.getStateSnapshot().getOpenThreads(), "空壳快照严禁复制上章未决待办为本章末态");
        assertNull(ch2.getStateSnapshot().getKnownFacts(), "空壳快照严禁复制上章已知事实为本章末态");
        assertNull(ch2.getStateSnapshot().getCharacterSnapshots(), "空壳快照严禁复制上章人物动作为本章末态");
        assertNull(ch2.getStateSnapshot().getResolvedMilestones());

        // 2. 坏 JSON 走 salvageSummary 降级抢救 -> 仅继承长期档案与可靠时钟，严禁复制旧待办/旧动作
        String broken = "{\"summary\":\"雨夜商量搬家。\",\"timePoint\":\"2002年6月22日夜\",\"characterStates\":123}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(broken, broken);
        var ch3 = service.summarize(storyVO(), planItem(3), "雨夜商量搬家。", 3, null, List.of(), List.of(ch1, ch2));
        assertTrue(ch3.isPartial());
        assertNotNull(ch3.getStateSnapshot(), "历史存在有效快照底板时降级章必须保留长期档案底板");
        assertTrue(ch3.getStateSnapshot().isCarriedOnly());
        assertEquals(1, ch3.getStateSnapshot().getSnapshotSourceChapter());
        assertEquals("2002年6月22日夜", ch3.getStateSnapshot().getCurrentTime());
        assertEquals("五千元", ch3.getStateSnapshot().getDurableFacts().get(0).getValue());
        assertNull(ch3.getStateSnapshot().getOpenThreads(), "降级章严禁复制上章未决待办");
        assertNull(ch3.getStateSnapshot().getCharacterSnapshots(), "降级章严禁复制上章人物动作");

        // 3. latestStateSnapshotSummary 跳过空壳、partial 与 carriedOnly 快照并按 chapterNo 选中最大完整确认章
        var shellOnly = ChapterSummaryEntity.builder().chapterNo(5)
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .currentTime("2002年6月24日").currentPlace("老弄堂").build())
                .build();
        assertFalse(shellOnly.getStateSnapshot().hasSubstantiveContent());
        var picked = ChapterMemoryService.latestStateSnapshotSummary(List.of(shellOnly, ch3, ch2, ch1), null);
        assertEquals(1, picked.getChapterNo(), "应跳过空壳/partial/carriedOnly 并选中最大完整确认第1章");
    }

    @Test
    void durableFactsSurviveLongKnownFactsChurnNormalizeAliasesUseExactKeyAndSupportObsolete() {
        var ch1 = ChapterSummaryEntity.builder()
                .chapterNo(1).timePoint("太初历370年春").placePoint("青云宗外门")
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .currentTime("太初历370年春").currentPlace("青云宗外门")
                        .durableFacts(List.of(
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("身份").key("林玄宗门身份").value("外门杂役").updatedChapter(1).build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("资源").key("灵石存款").value("十二块下品灵石").updatedChapter(1).build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("BASE").key("落脚洞府").value("西坡简陋石屋").updatedChapter(1).build()))
                        .knownFacts(List.of("初入宗门"))
                        .build())
                .build();

        // 第2章：灌入 20 条新 knownFacts 琐事；严格精确键更新“林玄宗门身份”“灵石存款”，注销“落脚洞府”，新增“主修功法”与“灵石月俸”
        var newKnownFacts = new java.util.ArrayList<String>();
        for (int i = 1; i <= 20; i++) {
            newKnownFacts.add("第2章日常琐事" + i);
        }
        var ch2 = ChapterSummaryEntity.builder()
                .chapterNo(2).timePoint("太初历370年春").placePoint("内门灵峰")
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .durableFacts(List.of(
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("IDENTITY").key(" 林玄宗门身份 ").value("内门弟子").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("核心资产").key("灵石存款").value("八十块中品灵石").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("洞府").key("落脚洞府").obsolete(true).build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("功法").key("主修功法").value("青元剑诀第三层").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("RESOURCE").key("灵石月俸").value("每月十块下品灵石").build()))
                        .knownFacts(newKnownFacts)
                        .build())
                .build();

        ChapterSummaryService.mergeStateSnapshot(ch2, List.of(ch1), 2);
        var durable = ch2.getStateSnapshot().getDurableFacts();
        assertEquals(4, durable.size(), "精确更新+注销剔除后应剩4条长期档案：" + durable);
        assertTrue(durable.stream().anyMatch(f -> "IDENTITY".equals(f.getCategory())
                && "林玄宗门身份".equals(f.getKey()) && "内门弟子".equals(f.getValue()) && Integer.valueOf(2).equals(f.getUpdatedChapter())),
                "去空白后的精确键应原地更新旧 key：" + durable);
        assertTrue(durable.stream().anyMatch(f -> "RESOURCE".equals(f.getCategory())
                && "灵石存款".equals(f.getKey()) && "八十块中品灵石".equals(f.getValue())),
                "中文类别别名+精确键应原地更新旧 key：" + durable);
        assertTrue(durable.stream().anyMatch(f -> "RESOURCE".equals(f.getCategory()) && "灵石月俸".equals(f.getKey())),
                "同前缀不同属性不得误合并：" + durable);
        assertTrue(durable.stream().anyMatch(f -> "CAPABILITY".equals(f.getCategory()) && "主修功法".equals(f.getKey())),
                "中文别名应归一为受控5类目：" + durable);
        assertFalse(durable.stream().anyMatch(f -> "落脚洞府".equals(f.getKey())), "obsolete=true 必须剔除");

        // 渲染验证：长期核心档案置顶于当前时地之后、所有列表之前，完全不受 20 条 knownFacts 挤出影响
        String rendered = ch2.getStateSnapshot().render(2, null, false);
        assertTrue(rendered.contains("【长期核心档案】"));
        assertTrue(rendered.indexOf("【长期核心档案】") < rendered.indexOf("【已知事实"));
        assertTrue(rendered.contains("[RESOURCE] 灵石存款：八十块中品灵石"));
    }

    @Test
    void durableFactsStrictKeyMatchingIsolatesSimilarKeysAndHandlesMissingCategory() {
        var ch1 = ChapterSummaryEntity.builder()
                .chapterNo(1).timePoint("2002年6月1日").placePoint("老城")
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .durableFacts(List.of(
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("RESOURCE").key("存款").value("五千元").updatedChapter(1).build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("RESOURCE").key("贷款").value("两万元").updatedChapter(1).build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("RESOURCE").key("存款利息").value("每月八十元").updatedChapter(1).build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("IDENTITY").key("本人单位").value("红星机械厂").updatedChapter(1).build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("IDENTITY").key("配偶单位").value("市一纺织厂").updatedChapter(1).build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("BASE").key("老宅").value("西街3号").updatedChapter(1).build(),
                                // 跨类别同名键：用于测试缺类别歧义保护
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("BASE").key("祖屋").value("南巷9号").updatedChapter(1).build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("RESOURCE").key("祖屋").value("估价三万元").updatedChapter(1).build()))
                        .knownFacts(List.of("初始状态"))
                        .build())
                .build();

        var ch2 = ChapterSummaryEntity.builder()
                .chapterNo(2).timePoint("2002年6月2日").placePoint("老城")
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .durableFacts(List.of(
                                // 更新存款与贷款、作废存款利息，验证互不影响
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("RESOURCE").key("存款").value("六千元").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("RESOURCE").key("贷款").obsolete(true).build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("RESOURCE").key("存款利息").value("每月九十五元").build(),
                                // 更新本人单位、作废配偶单位，验证高字符重合不误合并
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("IDENTITY").key("本人单位").value("新星电子厂").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("IDENTITY").key("配偶单位").obsolete(true).build(),
                                // 缺类别且唯一命中 BASE 的“老宅” -> 沿用旧类别 BASE 原地更新
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category(null).key(" 老宅 ").value("西街5号").build(),
                                // 缺类别且跨类别命中 BASE/RESOURCE 的“祖屋” -> 歧义跳过，既不覆盖也不作废
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("  ").key("祖屋").value("错误覆盖值").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("").key("祖屋").obsolete(true).build(),
                                // 缺类别命中 0 条：obsolete=true 忽略；非作废按旧别名归类新增
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category(null).key("不存在的旧键").obsolete(true).build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category(null).key("临时落脚据点").value("城东仓库").build()))
                        .knownFacts(List.of("更新完成"))
                        .build())
                .build();

        ChapterSummaryService.mergeStateSnapshot(ch2, List.of(ch1), 2);
        var durable = ch2.getStateSnapshot().getDurableFacts();

        assertEquals(7, durable.size(), "精确更新/作废+缺类别唯一命中+歧义跳过+新增后应为7条：" + durable);
        assertTrue(durable.stream().anyMatch(f -> "RESOURCE".equals(f.getCategory()) && "存款".equals(f.getKey())
                && "六千元".equals(f.getValue()) && Integer.valueOf(2).equals(f.getUpdatedChapter())));
        assertFalse(durable.stream().anyMatch(f -> "贷款".equals(f.getKey())), "贷款作废不得影响存款");
        assertTrue(durable.stream().anyMatch(f -> "RESOURCE".equals(f.getCategory()) && "存款利息".equals(f.getKey())
                && "每月九十五元".equals(f.getValue())), "存款与存款利息不得互相覆盖");
        assertTrue(durable.stream().anyMatch(f -> "IDENTITY".equals(f.getCategory()) && "本人单位".equals(f.getKey())
                && "新星电子厂".equals(f.getValue())));
        assertFalse(durable.stream().anyMatch(f -> "配偶单位".equals(f.getKey())), "配偶单位作废不得影响本人单位");
        assertTrue(durable.stream().anyMatch(f -> "BASE".equals(f.getCategory()) && "老宅".equals(f.getKey())
                && "西街5号".equals(f.getValue()) && Integer.valueOf(2).equals(f.getUpdatedChapter())),
                "缺类别唯一命中时必须沿用旧条目类别 BASE 原地更新：" + durable);
        assertTrue(durable.stream().anyMatch(f -> "BASE".equals(f.getCategory()) && "祖屋".equals(f.getKey())
                && "南巷9号".equals(f.getValue())), "跨类别同名键歧义不得覆盖或作废 BASE 祖屋");
        assertTrue(durable.stream().anyMatch(f -> "RESOURCE".equals(f.getCategory()) && "祖屋".equals(f.getKey())
                && "估价三万元".equals(f.getValue())), "跨类别同名键歧义不得覆盖或作废 RESOURCE 祖屋");
        assertTrue(durable.stream().anyMatch(f -> "BASE".equals(f.getCategory()) && "临时落脚据点".equals(f.getKey())
                && "城东仓库".equals(f.getValue())), "缺类别纯新增应回退别名归类");
        assertFalse(durable.stream().anyMatch(f -> "不存在的旧键".equals(f.getKey())));

        // 缺类别唯一命中也能正常作废
        var ch3 = ChapterSummaryEntity.builder()
                .chapterNo(3).timePoint("2002年6月3日").placePoint("老城")
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .durableFacts(List.of(ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                .category("UNKNOWN_CAT").key("老宅").obsolete(true).build()))
                        .knownFacts(List.of("老宅拆迁"))
                        .build())
                .build();
        ChapterSummaryService.mergeStateSnapshot(ch3, List.of(ch1, ch2), 3);
        assertFalse(ch3.getStateSnapshot().getDurableFacts().stream().anyMatch(f -> "老宅".equals(f.getKey())),
                "缺/未知类别唯一命中时应沿用旧类别完成作废");
    }

    @Test
    void durableFactsPersistBeyondBudgetSelectByFocusAndExposeAllKeysInSummaryPrompt() throws Exception {
        // 第 10 章先写入早期条目（updatedChapter=10），含沈清欢与陆远山相关条目
        var ch10 = ChapterSummaryEntity.builder()
                .chapterNo(10).timePoint("2002年3月1日").placePoint("老城")
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .durableFacts(List.of(
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("RESOURCE").key("资产1").value("沈清欢保管的旧存折").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("RESOURCE").key("资产2").value("普通旧存款").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("BOND").key("羁绊1").value("与陆远山结盟").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("BOND").key("羁绊2").value("与周叔约定").build()))
                        .knownFacts(List.of("早期积累"))
                        .build())
                .build();
        ChapterSummaryService.mergeStateSnapshot(ch10, List.of(), 10);

        // 第 40 章继续新增 11 条（合计 15 条：RESOURCE 5 条 + IDENTITY 3 条 + BASE 3 条 + CAPABILITY 2 条 + BOND 2 条）
        var laterFacts = new java.util.ArrayList<ChapterSummaryEntity.StoryStateSnapshot.DurableFact>();
        for (int i = 3; i <= 5; i++) {
            laterFacts.add(ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                    .category("RESOURCE").key("资产" + i).value("资产值" + i).build());
        }
        for (int i = 1; i <= 3; i++) {
            laterFacts.add(ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                    .category("IDENTITY").key("身份" + i).value("身份值" + i).build());
        }
        for (int i = 1; i <= 3; i++) {
            laterFacts.add(ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                    .category("BASE").key("据点" + i).value("据点值" + i).build());
        }
        for (int i = 1; i <= 2; i++) {
            laterFacts.add(ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                    .category("CAPABILITY").key("能力" + i).value("能力值" + i).build());
        }
        var ch40 = ChapterSummaryEntity.builder()
                .chapterNo(40).timePoint("2003年1月1日").placePoint("老城")
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .durableFacts(laterFacts)
                        .knownFacts(List.of("长期积累"))
                        .build())
                .build();
        ChapterSummaryService.mergeStateSnapshot(ch40, List.of(ch10), 40);

        // 1. 取消写入侧 4/12 淘汰：落盘及序列化重读保留全部 15 条（含第 5 条同类与第 13~15 条总量）
        assertEquals(15, ch40.getStateSnapshot().getDurableFacts().size(), "写入侧不得按 4/12 淘汰长期事实");
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        String serialized = mapper.writeValueAsString(ch40);
        ChapterSummaryEntity reloaded = mapper.readValue(serialized, ChapterSummaryEntity.class);
        assertEquals(15, reloaded.getStateSnapshot().getDurableFacts().size(), "落盘重读后第5条同类及第13~15条总量必须完整存在");

        // 旧书缺新元数据字段（无 snapshotSourceChapter / carriedOnly）反序列化兼容
        String legacyJson = """
                {"chapterNo":10,"summary":"旧书摘要","stateSnapshot":{
                  "currentTime":"1998年春","currentPlace":"县城",
                  "durableFacts":[{"category":"RESOURCE","key":"存款","value":"三百元","updatedChapter":10}],
                  "openThreads":[{"title":"进城赶考","status":"筹备中","startedChapter":8}]
                }}""";
        ChapterSummaryEntity legacy = mapper.readValue(legacyJson, ChapterSummaryEntity.class);
        assertNotNull(legacy.getStateSnapshot());
        assertFalse(legacy.getStateSnapshot().isCarriedOnly());
        assertTrue(legacy.getStateSnapshot().hasConfirmedFullSnapshot());
        assertNull(legacy.getStateSnapshot().getSnapshotSourceChapter());

        // 2. 渲染侧按出场人物优先 + updatedChapter 降序 + 4/12 限额挑选
        // 注：资产1（第10章）与 羁绊1（第10章）匹配 focusCast 后必须优先于第40章无关条目被选入；
        //    而无关的早期条目（资产2、羁绊2，第10章）在无 focus 命中时落后于第40章条目
        var selected = ChapterSummaryEntity.StoryStateSnapshot.selectDurableFactsForRender(
                reloaded.getStateSnapshot().getDurableFacts(), List.of("沈清欢", "陆远山"));
        assertEquals(ChapterSummaryEntity.StoryStateSnapshot.MAX_DURABLE_TOTAL, selected.size(), "渲染总量封顶 12");
        long resourceCount = selected.stream().filter(f -> "RESOURCE".equals(f.getCategory())).count();
        assertTrue(resourceCount <= ChapterSummaryEntity.StoryStateSnapshot.MAX_DURABLE_PER_CATEGORY, "单类渲染封顶 4");
        assertTrue(selected.stream().anyMatch(f -> "资产1".equals(f.getKey())),
                "出场人物沈清欢相关的第10章资产1必须优先于无关条目被选中：" + selected);
        assertTrue(selected.stream().anyMatch(f -> "羁绊1".equals(f.getKey())),
                "出场人物陆远山相关的第10章羁绊1必须优先被选中：" + selected);
        assertFalse(selected.stream().anyMatch(f -> "资产2".equals(f.getKey())),
                "无关且更新更早的第10章资产2应在单类4/总量12限额下让位：" + selected);

        // 3. 摘要提取 Prompt 存在隐藏键时必须附带全部已登记键清单，确保模型可原样回抄更新/注销第 5/13 条
        stubModel("{\"summary\":\"核对旧账。\",\"timePoint\":\"2003年1月2日\",\"placePoint\":\"老城\"}");
        service.summarize(storyVO(), planItem(41), "核对旧账。", 41, null, List.of(), List.of(reloaded));
        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.contains("【全部已登记长期档案键（更新或注销请原样回抄 [类别] key）】"), prompt);
        assertTrue(prompt.contains("[RESOURCE] 资产1"), prompt);
        assertTrue(prompt.contains("[RESOURCE] 资产2"), prompt);
        assertTrue(prompt.contains("[RESOURCE] 资产5"), prompt);
        assertTrue(prompt.contains("[BOND] 羁绊1"), prompt);
        assertTrue(prompt.contains("[BOND] 羁绊2"), prompt);
    }

    @Test
    void degradedChapter79To80RecoveryPreservesDurableFactsHidesStaleTodoAndReconcilesOnRecovery() {
        // 第 78 章完整确认状态快照
        var ch78 = ChapterSummaryEntity.builder()
                .chapterNo(78).title("备齐材料").summary("陆远山整理好行车本，打算明早去车管所办年检。")
                .timePoint("2002年6月24日傍晚").placePoint("老弄堂")
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .currentTime("2002年6月24日傍晚").currentPlace("老弄堂")
                        .durableFacts(List.of(
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("RESOURCE").key("家庭存款").value("五千元").updatedChapter(70).build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("BASE").key("现住址").value("老弄堂3号").updatedChapter(12).build()))
                        .openThreads(List.of(
                                ChapterSummaryEntity.StoryStateSnapshot.OpenThread.builder()
                                        .title("明天去办车辆年检").status("已备齐行车本，明早出发").startedChapter(78).build(),
                                ChapterSummaryEntity.StoryStateSnapshot.OpenThread.builder()
                                        .title("月底向房东续签合同").status("尚未到月底").startedChapter(75).build()))
                        .knownFacts(List.of("行车本已放进帆布包"))
                        .characterSnapshots(List.of(
                                ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder()
                                        .name("陆远山").state("准备明早去车管所办年检").knows("知晓年检窗口八点开门").build()))
                        .build())
                .build();

        // 第 79 章已办完年检但摘要 JSON 损坏降级（且未解析出 timePoint）
        String broken79 = "{\"summary\":\"陆远山一早赶到车管所顺利办妥车辆年检，拿到合格贴纸后回家。\",\"characterStates\":123}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(broken79, broken79);
        var ch79 = service.summarize(storyVO(), planItem(79),
                "陆远山一早办妥年检，把合格贴纸贴在挡风玻璃上。", 79, null, List.of(), List.of(ch78));

        assertTrue(ch79.isPartial());
        assertNull(ch79.getTimePoint(), "降级章未解析出新时间时不得把第78章旧时间反写进 summary.timePoint 伪装新确认");
        assertNotNull(ch79.getStateSnapshot());
        assertTrue(ch79.getStateSnapshot().isCarriedOnly());
        assertEquals(78, ch79.getStateSnapshot().getSnapshotSourceChapter());
        assertEquals(2, ch79.getStateSnapshot().getDurableFacts().size(), "长期核心档案必须完整继承");
        assertNull(ch79.getStateSnapshot().getOpenThreads(), "严禁把第78章‘明天去办车辆年检’复制到第79章");
        assertNull(ch79.getStateSnapshot().getCharacterSnapshots(), "严禁把第78章旧人物动作复制到第79章");
        assertNull(ch79.getStateSnapshot().getKnownFacts());

        // 第 80 章规划/写手读取视图：绝不把“明天去办车辆年检”标为当前待办，但保留长期档案与第 79 章梗概
        List<ChapterSummaryEntity> after79 = List.of(ch78, ch79);
        assertTrue(ChapterMemoryService.hasStateSnapshot(after79), "降级后仍应视为有快照，防止回退更陈旧的三账本");
        String writerView80 = ChapterMemoryService.renderCurrentStateSnapshot(after79, List.of("陆远山"), true, false);
        assertTrue(writerView80.contains("最近完整状态截至第 78 章"), writerView80);
        assertTrue(writerView80.contains("第 79 章摘要不完整"), writerView80);
        assertTrue(writerView80.contains("【长期核心档案】"), writerView80);
        assertTrue(writerView80.contains("[RESOURCE] 家庭存款：五千元"), writerView80);
        assertTrue(writerView80.contains("顺利办妥车辆年检"), writerView80);
        assertFalse(writerView80.contains("明天去办车辆年检"), "降级安全视图严禁暴露已过期的第78章待办：" + writerView80);
        assertFalse(writerView80.contains("准备明早去车管所办年检"), "降级安全视图严禁暴露第78章旧动作：" + writerView80);

        // 第 80 章恢复正常摘要：Prompt 必须可见第 78 章核销底板 + 第 79 章剧情梗概
        stubModel("""
                {
                  "summary": "陆远山与家人商量月底续签房租合同的预算，把年检单据归档收好。",
                  "timePoint": "2002年6月26日傍晚",
                  "placePoint": "老弄堂",
                  "stateSnapshot": {
                    "openThreads": [{"title": "月底向房东续签合同", "status": "已备好押金，待月底签约"}],
                    "resolvedMilestones": ["车辆年检已于第79章办妥归档"],
                    "knownFacts": ["年检合格贴纸已贴好，续签合同预算已备妥"],
                    "characterSnapshots": [{"name": "陆远山", "state": "在家归档单据并筹备续签合同", "knows": "年检已办妥，知晓续签预算"}]
                  }
                }
                """);
        var ch80 = service.summarize(storyVO(), planItem(80),
                "陆远山收好年检单据，盘算月底向房东续签合同。", 80, null, List.of(), after79);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway, times(3)).complete(any(), captor.capture());
        String summaryPrompt80 = captor.getValue().getUserPrompt();
        assertTrue(summaryPrompt80.contains("截至第 78 章的上一份完整快照，供核销对账"), summaryPrompt80);
        assertTrue(summaryPrompt80.contains("顺利办妥车辆年检"), summaryPrompt80);
        assertTrue(summaryPrompt80.contains("月底向房东续签合同"), summaryPrompt80);
        assertTrue(summaryPrompt80.contains("切勿把第 79 章未涉及的旧约定凭空当作已兑现丢弃"), summaryPrompt80);

        // 第 80 章落盘结果：不复活第 78 章旧动作/旧待办，保留未涉及长线约定（startedChapter=75）与长期档案
        assertFalse(ch80.isPartial());
        assertTrue(ch80.getStateSnapshot().hasConfirmedFullSnapshot());
        assertFalse(ch80.getStateSnapshot().isCarriedOnly());
        assertNull(ch80.getStateSnapshot().getSnapshotSourceChapter());
        assertEquals(2, ch80.getStateSnapshot().getDurableFacts().size());
        assertEquals(1, ch80.getStateSnapshot().getOpenThreads().size());
        assertEquals("月底向房东续签合同", ch80.getStateSnapshot().getOpenThreads().get(0).getTitle());
        assertEquals(75, ch80.getStateSnapshot().getOpenThreads().get(0).getStartedChapter(),
                "恢复正常后必须继承第78章长线约定的原始起始章号");
        String normalView81 = ChapterMemoryService.renderCurrentStateSnapshot(List.of(ch78, ch79, ch80), List.of("陆远山"), true, false);
        assertTrue(normalView81.contains("【当前故事状态（截至第 80 章）】"), normalView81);
        assertFalse(normalView81.contains("明天去办车辆年检"), normalView81);
        assertTrue(normalView81.contains("月底向房东续签合同"), normalView81);
    }

    @Test
    void consecutiveDegradedChapters79And80MaintainSourceChapter78AndSafeView() {
        var ch78 = ChapterSummaryEntity.builder()
                .chapterNo(78).timePoint("2002年6月24日").placePoint("老城")
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .currentTime("2002年6月24日").currentPlace("老城")
                        .durableFacts(List.of(ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                .category("RESOURCE").key("家庭存款").value("五千元").updatedChapter(78).build()))
                        .openThreads(List.of(ChapterSummaryEntity.StoryStateSnapshot.OpenThread.builder()
                                .title("次日去邮局取汇款").status("待办").startedChapter(78).build()))
                        .knownFacts(List.of("汇款单号已记下"))
                        .characterSnapshots(List.of(ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder()
                                .name("陆远山").state("准备次日去邮局").knows("知晓单号").build()))
                        .build())
                .build();

        // 第 79 章坏 JSON 降级
        String broken79 = "{\"summary\":\"第79章已去邮局取回汇款。\",\"characterStates\":123}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(broken79, broken79);
        var ch79 = service.summarize(storyVO(), planItem(79), "取回汇款。", 79, null, List.of(), List.of(ch78));

        // 第 80 章模型仅返回空壳快照（连续第二次降级）
        stubModel("{\"summary\":\"第80章用汇款添置了机床配件。\",\"timePoint\":\"2002年6月26日\",\"placePoint\":\"车间\",\"stateSnapshot\":{\"currentTime\":\"2002年6月26日\"}}");
        var ch80 = service.summarize(storyVO(), planItem(80), "添置配件。", 80, null, List.of(), List.of(ch78, ch79));

        assertTrue(ch79.getStateSnapshot().isCarriedOnly());
        assertEquals(78, ch79.getStateSnapshot().getSnapshotSourceChapter());
        assertTrue(ch80.getStateSnapshot().isCarriedOnly());
        assertEquals(78, ch80.getStateSnapshot().getSnapshotSourceChapter(), "连续降级必须保持真实来源章78，不得漂移成79");
        assertEquals(1, ch80.getStateSnapshot().getDurableFacts().size());
        assertNull(ch80.getStateSnapshot().getOpenThreads());

        String safeView = ChapterMemoryService.renderCurrentStateSnapshot(List.of(ch78, ch79, ch80), null, true, true);
        assertTrue(safeView.contains("最近完整状态截至第 78 章；第 79..80 章摘要不完整"), safeView);
        assertTrue(safeView.contains("[RESOURCE] 家庭存款：五千元"), safeView);
        assertTrue(safeView.contains("第79章已去邮局取回汇款"), safeView);
        assertTrue(safeView.contains("第80章用汇款添置了机床配件"), safeView);
        assertFalse(safeView.contains("次日去邮局取汇款"), safeView);
        assertFalse(safeView.contains("准备次日去邮局"), safeView);
    }

    @Test
    void majorTimeOrStageJumpCleansStaleShortTermThreadsButPreservesLongTermOnes() {
        var ch5 = ChapterSummaryEntity.builder()
                .chapterNo(5).timePoint("2002年6月24日傍晚").placePoint("老城")
                .cultivationRealm("炼气三层")
                .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder()
                        .elapsedDays(10).dayPhase(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.DayPhase.EVENING)
                        .displayTime("2002年6月24日傍晚").build())
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .currentTime("2002年6月24日傍晚").currentPlace("老城")
                        .openThreads(List.of(
                                ChapterSummaryEntity.StoryStateSnapshot.OpenThread.builder()
                                        .title("明早去街道盖章").status("约定次日一早办理").startedChapter(5).build(),
                                ChapterSummaryEntity.StoryStateSnapshot.OpenThread.builder()
                                        .title("周末看房").status("房东约本周日看房").startedChapter(4).build(),
                                ChapterSummaryEntity.StoryStateSnapshot.OpenThread.builder()
                                        .title("追查失踪祖传玉佩").status("尚无线索，需长期暗访").startedChapter(2).build()))
                        .knownFacts(List.of("老城房产证已办妥"))
                        .build())
                .build();

        // 1. 常规隔日（+1天，无大跳）：短期待办完整保留
        var ch6Normal = ChapterSummaryEntity.builder()
                .chapterNo(6).timePoint("2002年6月25日上午")
                .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder()
                        .elapsedDays(11).displayTime("2002年6月25日上午").build())
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder().knownFacts(List.of("准备出门")).build())
                .build();
        ChapterSummaryService.mergeStateSnapshot(ch6Normal, List.of(ch5), 6);
        assertEquals(3, ch6Normal.getStateSnapshot().getOpenThreads().size(), "常规推进不清理短期待办");

        // 2. 大跨度跳跃（+20天 >= 14天）：清理旧短期待办，保留长期未决事项与本章新立待办
        var ch6Jump = ChapterSummaryEntity.builder()
                .chapterNo(6).timePoint("2002年7月14日上午")
                .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder()
                        .elapsedDays(30).displayTime("2002年7月14日上午").build())
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .openThreads(List.of(
                                ChapterSummaryEntity.StoryStateSnapshot.OpenThread.builder()
                                        .title("明早去街道盖章").status("约定次日一早办理").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.OpenThread.builder()
                                        .title("周末看房").status("房东约本周日看房").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.OpenThread.builder()
                                        .title("追查失踪祖传玉佩").status("尚无线索，需长期暗访").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.OpenThread.builder()
                                        .title("今晚清点新货").status("本章新约定今晚核对").build()))
                        .knownFacts(List.of("进入盛夏"))
                        .build())
                .build();
        ChapterSummaryService.mergeStateSnapshot(ch6Jump, List.of(ch5), 6);
        List<String> remaining = ch6Jump.getStateSnapshot().getOpenThreads().stream()
                .map(ChapterSummaryEntity.StoryStateSnapshot.OpenThread::getTitle).toList();
        assertEquals(List.of("追查失踪祖传玉佩", "今晚清点新货"), remaining,
                "大跨度跳跃应清理旧短期隔日待办，保留长期未决事项与本章新立待办：" + remaining);

        // 3. 境界突破（炼气三层 -> 筑基初期）：同样触发清理旧短期隔日待办
        var ch6Realm = ChapterSummaryEntity.builder()
                .chapterNo(6).timePoint("2002年6月26日清晨")
                .cultivationRealm("筑基初期")
                .storyClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder()
                        .elapsedDays(12).displayTime("2002年6月26日清晨").build())
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder().knownFacts(List.of("闭关突破")).build())
                .build();
        ChapterSummaryService.mergeStateSnapshot(ch6Realm, List.of(ch5), 6);
        List<String> realmRemaining = ch6Realm.getStateSnapshot().getOpenThreads().stream()
                .map(ChapterSummaryEntity.StoryStateSnapshot.OpenThread::getTitle).toList();
        assertEquals(List.of("追查失踪祖传玉佩"), realmRemaining, "境界跃迁应清理过时短期隔日待办并保留长期线");
    }
}
