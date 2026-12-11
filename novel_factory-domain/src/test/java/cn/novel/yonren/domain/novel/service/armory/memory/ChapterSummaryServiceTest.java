package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.types.exception.AppException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
        assertTrue(prompt.contains("每章评 5 分至多 1 条"));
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

    private ChapterPlanItemEntity planItem(int chapterNo) {
        ChapterPlanItemEntity item = new ChapterPlanItemEntity();
        item.setChapterNo(chapterNo);
        item.setTitle(chapterNo == 2 ? "古物奇谈" : "比试前夜");
        return item;
    }

}
