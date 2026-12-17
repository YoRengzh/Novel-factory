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

    @Test
    void bindsConfirmedIdentityBeforeLedgerEvidenceAndDoesNotPromoteConflicts() {
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(1).itemStates(List.of(
                new ChapterSummaryEntity.StateEntry("行囊", "由甲保管", "甲接过行囊"),
                new ChapterSummaryEntity.StateEntry("账册", "由乙保管", "乙收好账册"))).build());
        stubModel("""
                {"summary":"交接","itemStates":[
                {"name":"旧行囊","priorName":"行囊","transition":"CHANGED","status":"交给乙","evidence":"甲将行囊交给乙"},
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
        assertTrue(prompt.length() < 3200, "瘦身后摘要模板不得再塞13k实体Schema或characterBeats长协议，实际=" + prompt.length());
        assertFalse(prompt.contains("characterDepthReview"));
        assertFalse(prompt.contains("auditVerifyDegraded"));
        assertFalse(prompt.contains("\"characterBeats\""));
    }

    @Test
    void summarize_parsesStructuredOutputAndBackfills() {
        String json = "{\"summary\":\"小陈被废去丹田后，古物吞噬灵气为他重塑经脉。\","
                + "\"characterStates\":[{\"name\":\"小陈\",\"status\":\"炼气一层，藏身石缝\",\"evidence\":\"正文\"},"
                + "{\"name\":\"赵阔\",\"status\":\"派人监视小陈\",\"evidence\":\"正文\"}],"
                + "\"itemStates\":[{\"name\":\"古物\",\"status\":\"异动显威\",\"evidence\":\"正文\"}],"
                + "\"factionStates\":[],"
                + "\"foreshadowingNew\":[\"体内雷纹的来历\"],"
                + "\"foreshadowingResolved\":[],"
                + "\"timePoint\":\"被废当夜，外门石缝角落\","
                + "\"continuityConflicts\":[\"正文写小陈后腰被踹，账本无此情节\"]}";
        stubModel(json);

        ChapterSummaryEntity summary = service.summarize(storyVO(), planItem(2), "第2章正文……", 7, "【角色账本】\n- 小陈：重伤");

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
                + "{\"type\":\"NUMBER\",\"subject\":\"北境守军\",\"value\":\"三千人\",\"scope\":\"北境\",\"evidence\":\"三千守军列阵关前\"},"
                + "{\"type\":\"TERM\",\"subject\":\"天门关\",\"value\":\"天门城\",\"evidence\":\"正文里不存在的证据\"}]}";
        stubModel(json);

        ChapterSummaryEntity summary = service.summarize(
                storyVO(), planItem(2), "三千守军列阵关前。", 2, null);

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
        assertEquals(List.of(), summary.getForeshadowingResolved());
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
                + "\"evidence\":\"小陈咬破舌尖，强行催动古物\"}],"
                + "\"itemStates\":[{\"name\":\"古物\",\"status\":\"镜面裂开细纹\","
                + "\"evidence\":\"镜面裂开一道细纹\"}],"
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
                  {"name":"周管事","status":"【腔调：说话尖刻伤人，开口先摇头】进院","evidence":"周管事走进院里"},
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
                + "{\"name\":\"小陈\",\"status\":\"重伤\",\"evidence\":\"小陈咬破舌尖，强行催动古物\"},"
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
        String json = "{\"summary\":\"剧情。\",\"characterStates\":[],\"timePoint\":\"当夜\"}";
        stubModel(json);

        service.summarize(storyVO(), planItem(2), "正文", 2, null,
                List.of("[F1-1] 洛恩腕侧旧伤疤与旧库残页上的半枚印记相似"));

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.contains("【此前埋设、尚未回收的伏笔账】"));
        assertTrue(prompt.contains("[F1-1] 洛恩腕侧旧伤疤与旧库残页上的半枚印记相似"));
        assertTrue(prompt.contains("foreshadowResolutionClaims"));
        assertTrue(prompt.contains("foreshadowId"));
        assertTrue(prompt.contains("importance"));
        assertTrue(prompt.contains("普通章自由新增至多 2 条，其中 4–5 分至多 1 条"));
        assertTrue(prompt.contains("不限制正文确实落地的排期线"));
        assertTrue(prompt.contains("evidence"));
        assertTrue(prompt.contains("严禁改写、拼接或概括"));
    }

    @Test
    void summarize_promptDistinguishesResolutionClaimsFromAuthoritativeMetadata() {
        stubModel("{\"summary\":\"剧情。\",\"characterStates\":[],\"timePoint\":\"当夜\"}");

        service.summarize(storyVO(), planItem(2), "正文", 2, null,
                List.of("洛恩腕侧旧伤疤与旧库残页上的半枚印记相似"));

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.contains("{\"foreshadowId\":\"F7-2\",\"content\":\"原描述\",\"quote\":\"本章支持实际兑现的逐字连续原文(≤80字)\"}"), prompt);
        assertTrue(prompt.contains("计划、承诺将来完成、再次提及、本章新埋和猜测均不算"), prompt);
        assertTrue(prompt.contains("无兑现则填 []"), prompt);
        assertTrue(prompt.contains("foreshadowingResolved 留空数组"), prompt);
        assertTrue(prompt.contains("伏笔种子编号、排期回收章、裁决结果与稿件身份由程序填写"), prompt);
    }

    /**
     * 回收清单的机械兜底：去空、去重，但**刻意不丢弃**未匹配账本的条目。
     *
     * 真实兑现的措辞可能与账本不完全一致，误删等于永久丢掉一次回收——而回收一旦丢失，
     * 该线就再也不会关账。未命中只作观测信号（WARN），与体检的「清账静默兑现」同源。
     */
    @Test
    void summarize_sanitizesResolvedWithoutDroppingUnmatched() {
        stubModel("{\"summary\":\"剧情。\",\"characterStates\":[],\"timePoint\":\"当夜\","
                + "\"foreshadowingResolved\":[\" 旧笔记本里的借书卡 \",\"旧笔记本里的借书卡\",\"  \","
                + "\"用自己话写的另一条\"]}");

        ChapterSummaryEntity result = service.summarize(storyVO(), planItem(3), "正文", 3, null,
                List.of("旧笔记本里的借书卡"));

        List<String> resolved = result.getForeshadowingResolved();
        assertEquals(2, resolved.size(), "去空白、去重后应剩两条：" + resolved);
        assertTrue(resolved.contains("旧笔记本里的借书卡"), "应保留匹配账本的那条：" + resolved);
        assertTrue(resolved.contains("用自己话写的另一条"),
                "未匹配账本的条目不丢弃——误删会永久丢掉一次回收：" + resolved);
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
    void distinguishesDurationFromMoneyInTheSameSentence() {
        stubModel("{\"summary\":\"双方另约日期。\",\"cultivationRealm\":\"无\"}");
        var money = service.summarize(storyVO(), planItem(1), "再等一两天，就能还上一两银子。", 1, null);
        assertEquals(List.of("一两银子"), money.getConsistencyFacts().stream()
                .map(ChapterSummaryEntity.ConsistencyFact::getValue).toList());
        assertNull(money.getCultivationRealm());
        var delay = service.summarize(storyVO(), planItem(2), "他还要等一两年才能结清欠款。", 2, null);
        assertTrue(delay.getConsistencyFacts() == null || delay.getConsistencyFacts().isEmpty());
    }

    @Test
    void summarize_backfillsCrossGenreNumericFactsAndIgnoresAnonymizedPlaceholder() {
        stubModel("{\"summary\":\"交易完成。\",\"characterStates\":[],\"timePoint\":\"当日\"}");
        String body = "掌柜打开木箱点验后笑道，这趟押镖辛苦，按约当场付清赏银三百两。"
                + "另一侧星港报价两千信用点，总算是把这一单落定了。";

        ChapterSummaryEntity result = service.summarize(storyVO(), planItem(4), body, 4, null);

        List<String> values = result.getConsistencyFacts().stream()
                .map(ChapterSummaryEntity.ConsistencyFact::getValue)
                .toList();
        assertTrue(values.contains("三百两"), "应识别古风银两数值事实: " + values);
        assertTrue(values.contains("两千信用点"), "应识别科幻信用点数值事实: " + values);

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
                .characterStates(List.of(new ChapterSummaryEntity.StateEntry("陆远山", "决定去厂里询问财务", "陆远山拿起外套出门。")))
                .itemStates(List.of(new ChapterSummaryEntity.StateEntry("旧日历", "停在初八", "旧日历挂在墙上。")))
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
        assertNotNull(salvaged.getCharacterStates());
        assertEquals("陆远山", salvaged.getCharacterStates().get(0).getName());
        assertNotNull(salvaged.getItemStates());
        assertEquals("旧日历", salvaged.getItemStates().get(0).getName());
    }

    private static void assertSeparateStateSources(String prompt) {
        assertTrue(prompt.contains("物品所在和归属只记入 itemStates"));
        assertTrue(prompt.contains("章末人物自身状态或已作出的决定"));
        assertTrue(prompt.contains("章末物品状态、所在或归属"));
        assertFalse(prompt.contains("位置/持有物结论"));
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
                  "characterStates": [{"name":"沈砚","status":"拒交密钥","evidence":"周贵要求沈砚立刻交出密钥"}],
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
    void observeCharacterEvidenceRunsOnIsolatedCopyWithoutMutatingFormalSummary() {
        String text = "沈砚决定连夜查清账本去向。";
        ChapterManuscript manuscript = new ChapterManuscript(1, "夜查", text);
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {
                  "characterEffects": [
                    {
                      "character": "沈砚",
                      "kind": "DECISION",
                      "key": "夜查账本",
                      "state": "ESTABLISHED",
                      "value": "连夜查清账本去向",
                      "evidence": "沈砚决定连夜查清账本去向。",
                      "acquisition": "正文描写"
                    }
                  ],
                  "characterBeats": []
                }""");

        var formalSummary = ChapterSummaryEntity.builder().chapterNo(1).summary("原正式摘要").build();
        var obs = service.observeCharacterEvidence(storyVO(), planItem(1), manuscript, List.of());

        assertNotNull(obs);
        assertEquals(1, obs.binding().effectsAccepted());
        assertEquals(1, obs.acceptedEffects().size());
        assertNull(formalSummary.getCharacterEffects(), "OBSERVE 旁路观测绝不能修改正式摘要");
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

}
