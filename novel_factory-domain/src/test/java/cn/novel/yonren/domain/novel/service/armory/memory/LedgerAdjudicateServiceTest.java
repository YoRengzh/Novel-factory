package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity.ScheduleItem;
import cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult.Decision;
import cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult.Source;
import cn.novel.yonren.domain.novel.model.valobj.ForeshadowChapterResult.Status;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.quality.EvidenceMatch;
import cn.novel.yonren.types.enums.ModelScene;
import com.alibaba.fastjson2.JSON;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 账本挂起裁决（L1 兜底通道）测试。
 *
 * 核心是两条：能救的救回来（按来源账本写回、留痕），以及
 * 救不回来的一条都不许混进账本——模型声称有据但引文过不了机械校验时必须按不支持处理。
 * 后者是本通道存在的安全前提：裁决层只能补全证据，不能凭空引入事实。
 */
class LedgerAdjudicateServiceTest {

    /** 议事厅里没人说话。周伯通负责协调灵石与人力，断臂绷带透着暗红血迹。他退到一旁。 */
    private static final String CONTENT =
            "议事厅里没人说话。周伯通负责协调灵石与人力，断臂绷带透着暗红血迹。他退到一旁。";

    private static final String SUPPORT = "\"evidenceSupport\":{\"version\":1,\"subject\":\"周伯通\","
            + "\"attribution\":\"EXPLICIT_NARRATION\",\"context\":\"" + CONTENT + "\"}";

    private LlmGateway llmGateway;
    private StoryProperties properties;
    private LedgerAdjudicateService service;

    @BeforeEach
    void setUp() {
        llmGateway = mock(LlmGateway.class);
        properties = new StoryProperties();
        StoryProperties.LedgerAdjudicateProperties props = new StoryProperties.LedgerAdjudicateProperties();
        props.setEnabled(true);
        props.setMaxItems(12);
        properties.setLedgerAdjudicate(props);
        service = new LedgerAdjudicateService(llmGateway, properties);
    }

    @Test
    @DisplayName("引文可机械校验 → 救回并按来源账本写回，留痕 adjudicated")
    void rescuesItemWhenQuoteVerifies() {
        ChapterSummaryEntity summary = summaryWithPendingState("character", "phrase-partial");
        stubModel("{\"verdicts\":[{\"index\":1,\"supported\":true,"
                + "\"quote\":\"断臂绷带透着暗红血迹\"," + SUPPORT + ",\"note\":null}]}");

        int rescued = service.adjudicate(storyVO(), summary, CONTENT);

        assertEquals(1, rescued);
        // 写回角色账本
        assertEquals(1, summary.getCharacterStates().size());
        ChapterSummaryEntity.StateEntry entry = summary.getCharacterStates().get(0);
        assertEquals("周伯通", entry.getName());
        // 证据被替换为可逐字核对的新引文
        assertEquals("断臂绷带透着暗红血迹", entry.getEvidence());
        assertTrue(EvidenceMatch.classify(entry.getEvidence(), CONTENT).isAccepted());
        // 留痕档位，供观测层统计「LLM 救回」占比
        assertEquals(LedgerAdjudicateService.ADJUDICATED_TIER, entry.getEvidenceTier());
        // 来源标记已消费
        assertNull(entry.getSourceAccount());
        // 挂起层清空（空列表写 null，保持原有落盘形态）
        assertNull(summary.getPendingFacts());
    }

    @Test
    @DisplayName("模型声称有据但引文过不了机械校验 → 按不支持处理，条目留在挂起层")
    void rejectsQuoteThatFailsMechanicalCheck() {
        ChapterSummaryEntity summary = summaryWithPendingState("character", "phrase-partial");
        // 模型编了一条正文里没有的引文——裁决层不许把它放进账本
        stubModel("{\"verdicts\":[{\"index\":1,\"supported\":true,"
                + "\"quote\":\"这句话在正文里根本不存在\",\"note\":null}]}");

        int rescued = service.adjudicate(storyVO(), summary, CONTENT);

        assertEquals(0, rescued);
        assertNull(summary.getCharacterStates());
        assertEquals(1, summary.getPendingFacts().size());
        // 原样保留：档位与来源都不被改写
        assertEquals("phrase-partial", summary.getPendingFacts().get(0).getEvidenceTier());
        assertEquals("character", summary.getPendingFacts().get(0).getSourceAccount());
    }

    @Test
    @DisplayName("模型判不支持 → 条目原样留在挂起层（不静默删除）")
    void keepsPendingWhenModelSaysUnsupported() {
        ChapterSummaryEntity summary = summaryWithPendingState("character", "phrase-partial");
        stubModel("{\"verdicts\":[{\"index\":1,\"supported\":false,\"quote\":null,"
                + "\"note\":\"正文中无支撑该结论的原文\"}]}");

        assertEquals(0, service.adjudicate(storyVO(), summary, CONTENT));
        assertEquals(1, summary.getPendingFacts().size());
    }

    @Test
    @DisplayName("声称有据但漏写引文 → 按不支持处理，不得借空引文入账")
    void rejectsSupportedWithoutQuote() {
        ChapterSummaryEntity summary = summaryWithPendingState("character", "phrase-partial");
        // classify("") 的契约是“不判定”（返回 EXACT，由调用方先校验非空）：
        // 这里若不拦，模型只要回 {"index":1,"supported":true} 就能把编造事实救回账本
        stubModel("{\"verdicts\":[{\"index\":1,\"supported\":true}]}");

        assertEquals(0, service.adjudicate(storyVO(), summary, CONTENT));
        assertNull(summary.getCharacterStates());
        assertEquals(1, summary.getPendingFacts().size());
    }

    @Test
    @DisplayName("救回的条目按来源账本回写：物品 → itemStates（不写错账）")
    void routesRescuedItemBackToItsOwnAccount() {
        ChapterSummaryEntity summary = summaryWithPendingState("item", "phrase-partial");
        stubModel("{\"verdicts\":[{\"index\":1,\"supported\":true,"
                + "\"quote\":\"断臂绷带透着暗红血迹\"," + SUPPORT + ",\"note\":null}]}");

        assertEquals(1, service.adjudicate(storyVO(), summary, CONTENT));

        assertNull(summary.getCharacterStates(), "不应写到角色账本");
        assertNotNull(summary.getItemStates());
        assertEquals("周伯通", summary.getItemStates().get(0).getName());
    }

    @Test
    @DisplayName("NO_MATCH（全库无据）不进入裁决：不发起调用，保持逐出")
    void neverAdjudicatesNoMatchTier() {
        ChapterSummaryEntity summary = summaryWithPendingState("character", "no-match");

        assertEquals(0, service.adjudicate(storyVO(), summary, CONTENT));

        verify(llmGateway, never()).complete(any(), any());
        assertEquals(1, summary.getPendingFacts().size());
        assertEquals("no-match", summary.getPendingFacts().get(0).getEvidenceTier());
    }

    @Test
    @DisplayName("一致性事实完全未附证据（档位为空）→ 可裁决并写回 consistencyFacts")
    void rescuesConsistencyFactWithBlankEvidence() {
        ChapterSummaryEntity summary = new ChapterSummaryEntity();
        summary.setChapterNo(7);
        summary.setConsistencyFacts(new ArrayList<>());
        ChapterSummaryEntity.ConsistencyFact fact = new ChapterSummaryEntity.ConsistencyFact();
        fact.setType("INJURY");
        fact.setSubject("周伯通");
        fact.setValue("右臂重伤");
        summary.setPendingConsistencyFacts(new ArrayList<>(List.of(fact)));
        stubModel("{\"verdicts\":[{\"index\":1,\"supported\":true,"
                + "\"quote\":\"断臂绷带透着暗红血迹\"," + SUPPORT + ",\"note\":null}]}");

        assertEquals(1, service.adjudicate(storyVO(), summary, CONTENT));

        assertEquals(1, summary.getConsistencyFacts().size());
        assertEquals("断臂绷带透着暗红血迹", summary.getConsistencyFacts().get(0).getEvidence());
        assertEquals(LedgerAdjudicateService.ADJUDICATED_TIER,
                summary.getConsistencyFacts().get(0).getEvidenceTier());
        assertNull(summary.getPendingConsistencyFacts());
    }

    @Test
    @DisplayName("单章裁决有条数上限：超出部分本章不裁、仍留在挂起层")
    void capsItemsPerCallWithoutLosingTheRest() {
        properties.getLedgerAdjudicate().setMaxItems(1);
        ChapterSummaryEntity summary = new ChapterSummaryEntity();
        summary.setChapterNo(3);
        summary.setPendingFacts(new ArrayList<>(List.of(
                pendingState("周伯通"), pendingState("陆沉"))));
        stubModel("{\"verdicts\":[{\"index\":1,\"supported\":true,"
                + "\"quote\":\"断臂绷带透着暗红血迹\"," + SUPPORT + ",\"note\":null}]}");

        int rescued = service.adjudicate(storyVO(), summary, CONTENT);

        assertEquals(1, rescued, "上限为 1 时只裁一条");
        // 未被裁决的那条必须原样保留，不得因超限而丢失
        assertEquals(1, summary.getPendingFacts().size());
        assertEquals("陆沉", summary.getPendingFacts().get(0).getName());
    }

    @Test
    @DisplayName("调用异常 → fail-soft：挂起层原样保留，不反噬生成流程")
    void keepsPendingLayerIntactOnException() {
        ChapterSummaryEntity summary = summaryWithPendingState("character", "phrase-partial");
        when(llmGateway.complete(any(), any())).thenThrow(new RuntimeException("boom"));

        assertEquals(0, service.adjudicate(storyVO(), summary, CONTENT));
        assertEquals(1, summary.getPendingFacts().size());
        assertNull(summary.getCharacterStates());
    }

    @Test
    @DisplayName("输出无判定列表 → 挂起层原样保留")
    void keepsPendingLayerIntactOnEmptyOutput() {
        ChapterSummaryEntity summary = summaryWithPendingState("character", "phrase-partial");
        stubModel("{\"verdicts\":null}");

        assertEquals(0, service.adjudicate(storyVO(), summary, CONTENT));
        assertEquals(1, summary.getPendingFacts().size());
    }

    @Test
    @DisplayName("开关关闭 → 零调用（零 LLM 成本模式）")
    void disabledMakesNoCall() {
        properties.getLedgerAdjudicate().setEnabled(false);
        ChapterSummaryEntity summary = summaryWithPendingState("character", "phrase-partial");

        assertEquals(0, service.adjudicate(storyVO(), summary, CONTENT));

        verify(llmGateway, never()).complete(any(), any());
        assertEquals(1, summary.getPendingFacts().size());
    }

    @Test
    @DisplayName("无挂起项 → 零调用")
    void noPendingItemsMakesNoCall() {
        ChapterSummaryEntity summary = new ChapterSummaryEntity();
        summary.setChapterNo(1);

        assertEquals(0, service.adjudicate(storyVO(), summary, CONTENT));
        verify(llmGateway, never()).complete(any(), any());
    }

    // ------------------------------------------------------------ 素材

    private ChapterSummaryEntity.StateEntry pendingState(String name) {
        ChapterSummaryEntity.StateEntry entry = new ChapterSummaryEntity.StateEntry();
        entry.setName(name);
        entry.setStatus("右臂缠绷带；负责协调灵石与人力");
        // 真实形态：模型改写了措辞，导致第二个短语无法逐字定位 → PHRASE_PARTIAL
        entry.setEvidence("周伯通负责协调灵石与人力，断臂绷带渗出暗红血迹");
        entry.setEvidenceTier(EvidenceMatch.Tier.PHRASE_PARTIAL.getCode());
        entry.setSourceAccount("character");
        return entry;
    }

    private ChapterSummaryEntity summaryWithPendingState(String account, String tier) {
        ChapterSummaryEntity summary = new ChapterSummaryEntity();
        summary.setChapterNo(42);
        summary.setTitle("议事厅");
        ChapterSummaryEntity.StateEntry entry = pendingState("周伯通");
        entry.setSourceAccount(account);
        entry.setEvidenceTier(tier);
        summary.setPendingFacts(new ArrayList<>(List.of(entry)));
        return summary;
    }

    private void stubModel(String json) {
        when(llmGateway.complete(any(), any())).thenReturn(json);
    }

    private StoryVO storyVO() {
        StoryVO vo = new StoryVO();
        vo.setModule(new StoryVO.Module());
        return vo;
    }

    @Test
    @DisplayName("混合裁决时保留不可裁决的 NO_MATCH 反编造留痕，不得静默抹除")
    void preservesNoMatchEntriesWhenAdjudicatingPartialItems() {
        ChapterSummaryEntity summary = new ChapterSummaryEntity();
        summary.setChapterNo(12);
        ChapterSummaryEntity.StateEntry partial = pendingState("周伯通");
        ChapterSummaryEntity.StateEntry fabricated = pendingState("幽冥使");
        fabricated.setEvidenceTier(EvidenceMatch.Tier.NO_MATCH.getCode());
        summary.setPendingFacts(new ArrayList<>(List.of(partial, fabricated)));

        ChapterSummaryEntity.ConsistencyFact partialFact = new ChapterSummaryEntity.ConsistencyFact();
        partialFact.setType("TIME");
        partialFact.setSubject("主角");
        partialFact.setValue("三更");
        partialFact.setEvidence("夜半时分");
        partialFact.setEvidenceTier(EvidenceMatch.Tier.PHRASE_PARTIAL.getCode());
        ChapterSummaryEntity.ConsistencyFact fabricatedFact = new ChapterSummaryEntity.ConsistencyFact();
        fabricatedFact.setType("TIME");
        fabricatedFact.setSubject("配角");
        fabricatedFact.setValue("五更");
        fabricatedFact.setEvidence("编造原文");
        fabricatedFact.setEvidenceTier(EvidenceMatch.Tier.NO_MATCH.getCode());
        summary.setPendingConsistencyFacts(new ArrayList<>(List.of(partialFact, fabricatedFact)));

        stubModel("{\"verdicts\":[{\"index\":1,\"supported\":true,\"quote\":\"断臂绷带透着暗红血迹\"," + SUPPORT + "},"
                + "{\"index\":2,\"supported\":true,\"quote\":\"夜半时分\"}]}");
        // CONTENT 里没有 "夜半时分"，因此第 2 条走未通过留在挂起层
        int rescued = service.adjudicate(storyVO(), summary, CONTENT);

        assertEquals(1, rescued);
        assertNotNull(summary.getPendingFacts());
        assertEquals(1, summary.getPendingFacts().size());
        assertEquals("幽冥使", summary.getPendingFacts().get(0).getName(), "NO_MATCH 状态挂起项必须保留");
        assertEquals(2, summary.getPendingConsistencyFacts().size(), "NO_MATCH 一致性事实挂起项必须保留");
    }

    @Test
    @DisplayName("灰区裁决镜像标准 F 或唯一旧描述，只有打标才绑定 S 与推进排期")
    void adjudicateForeshadows_resolvesRephrasedResolutionAndPlantingWithEvidenceGate() {
        String plantingQuote = "守夜人抄下火情卷宗上一枚从未见过的印章，把图样藏进衣襟。";
        String chapterText = "暮色沉落渡口，江面雾气散开，老船夫终于摇着桨把失踪三年的货船划回码头。"
                + "街尾钟楼下，守夜人翻出当年的火情卷宗，确认是供台烛台倾倒引燃了陈年木梁。" + plantingQuote;
        var seed = seed("F8-1", "守夜人记下火情卷宗里那枚陌生印章", null);
        var summary = foreshadows(8, seed);
        summary.setForeshadowingResolved(List.of("老船夫终于把货船划回码头", "查清钟楼当年是烛台倾倒起火"));

        var pending = List.of(
                new ChapterMemoryService.PendingForeshadow(2, "渡口的船何时返航", null, 4, "F2-1"),
                new ChapterMemoryService.PendingForeshadow(3, "旧钟楼失火的真正原因", null, 3, null));
        var returnPlan = schedule("S1-1", pending.get(0).content(), 2, 8);
        returnPlan.setStatus(ForeshadowScheduleEntity.STATUS_PLANTED);
        returnPlan.setForeshadowId("F2-1");
        var legacyPlan = schedule("S1-2", pending.get(1).content(), 3, 8);
        legacyPlan.setStatus(ForeshadowScheduleEntity.STATUS_PLANTED);
        var newPlan = schedule("S1-3", "旧钟楼火情卷宗上陌生印章的来历", 8, 20);
        var schedules = schedules(returnPlan, legacyPlan, newPlan);

        stubForeshadowModel("""
                {
                  "resolutions": [
                    {"index": 1, "candidateKey": "C1", "status": "CONFIRMED", "quote": "老船夫终于摇着桨把失踪三年的货船划回码头。"},
                    {"index": 2, "candidateKey": "C2", "status": "CONFIRMED", "quote": "确认是供台烛台倾倒引燃了陈年木梁。"}
                  ],
                  "plantings": [
                    {"index": 1, "planKey": "P1", "status": "CONFIRMED", "quote": "%s"}
                  ]
                }
                """.formatted(plantingQuote));

        var result = service.adjudicateForeshadows(storyVO(), summary, chapterText, pending, schedules);

        assertEquals(2, result.resolvedMatched());
        assertEquals(1, result.scheduleMatched());
        assertEquals(List.of("F2-1", "旧钟楼失火的真正原因"), summary.getForeshadowingResolved());
        var planting = summary.getForeshadowResult().plantings().get(0);
        assertEquals(Status.CONFIRMED, planting.status());
        assertEquals(Source.MODEL, planting.source());
        assertEquals("S1-3", planting.scheduleId());
        assertEquals(plantingQuote, planting.quote());
        assertNull(seed.getScheduleId());
        assertNull(seed.getScheduledPayoffChapter());
        assertNull(seed.getExcerpt());
        assertEquals(ForeshadowScheduleEntity.STATUS_PLANNED, newPlan.getStatus());
        assertEquals(ForeshadowScheduleEntity.STATUS_PLANTED, returnPlan.getStatus());

        var stamp = new ForeshadowScheduleService().stamp(summary, schedules);
        assertEquals(1, stamp.planted());
        assertEquals(2, stamp.paid());
        assertEquals(ForeshadowScheduleEntity.STATUS_PLANTED, newPlan.getStatus());
        assertEquals("F8-1", newPlan.getForeshadowId());
        assertEquals(8, returnPlan.getActualPayoffChapter());
        assertEquals(8, legacyPlan.getActualPayoffChapter());
        assertEquals("S1-3", seed.getScheduleId());
        assertEquals(20, seed.getScheduledPayoffChapter());
        assertEquals(plantingQuote, seed.getExcerpt());
    }

    @Test
    @DisplayName("空引文、全伪引文和 50 字真前缀加伪后缀都不能入账，未核验状态可回读")
    void adjudicateForeshadows_rejectsInvalidQuotesWithoutLosingUnverifiedDecisions() {
        String chapterText = "守夜人把被雨水浸透的旧巡防卷宗摊在桌上，又挪来一盏灯。"
                + "他反复翻检每一页，直到烛蜡滴进墨迹，也始终辨不清卷宗上盖着的是什么。";
        String forgedQuote = chapterText.substring(0, 50) + "终于辨出纵火者的名字。";
        var seed = seed("F5-1", "巡防卷宗上陌生印章的来历", null);
        var summary = foreshadows(5, seed);
        summary.setForeshadowingResolved(List.of("老船夫归来", "查明巡防卷宗记载的纵火者"));
        var pending = List.of(
                new ChapterMemoryService.PendingForeshadow(1, "渡口的船何时返航", null, 4, "F1-1"),
                new ChapterMemoryService.PendingForeshadow(2, "谁纵火烧了北城门", null, 4, "F2-1"));
        var plan = schedule("S1-1", seed.getContent(), 5, 15);
        var schedules = schedules(plan);
        stubForeshadowModel("""
                {
                  "resolutions": [
                    {"index": 1, "candidateKey": "C1", "status": "CONFIRMED", "quote": "老船夫领着满船伙计回到渡口。"},
                    {"index": 2, "candidateKey": "C2", "status": "CONFIRMED", "quote": "%s"}
                  ],
                  "plantings": [{"index": 1, "planKey": "P1", "status": "CONFIRMED", "quote": ""}]
                }
                """.formatted(forgedQuote));

        var result = service.adjudicateForeshadows(storyVO(), summary, chapterText, pending, schedules);

        verify(llmGateway).complete(any(), any());
        assertFalse(result.changed());
        assertEquals(List.of(), summary.getForeshadowingResolved());
        assertNull(seed.getScheduleId());
        var restored = JSON.parseArray(JSON.toJSONString(List.of(summary)), ChapterSummaryEntity.class).get(0);
        assertEquals(List.of(), restored.getForeshadowingResolved());
        assertTrue(restored.getForeshadowResult().appliesTo(restored.getManuscriptHash()));
        assertEquals(List.of(Status.UNVERIFIED, Status.UNVERIFIED),
                restored.getForeshadowResult().resolutions().stream().map(Decision::status).toList());
        assertEquals(Status.UNVERIFIED, restored.getForeshadowResult().plantings().get(0).status());
        assertEquals(0, new ForeshadowScheduleService().stamp(restored, schedules).planted());
        assertEquals(ForeshadowScheduleEntity.STATUS_PLANNED, plan.getStatus());
    }

    @Test
    void explicitlyRejectedPlantingCannotBindByTextAtStamp() {
        String chapterText = "守夜人摊开巡防卷宗，纸上是他亲手盖的官印。";
        var seed = seed("F5-1", "旧巡防卷宗里有一枚陌生印章", "守夜人摊开巡防卷宗");
        var summary = foreshadows(5, seed);
        var plan = schedule("S1-1", seed.getContent(), 5, 15);
        var schedules = schedules(plan);
        stubForeshadowModel("""
                {"resolutions":[],"plantings":[{"index":1,"planKey":null,"status":"REJECTED","quote":null}]}
                """);

        var result = service.adjudicateForeshadows(storyVO(), summary, chapterText, List.of(), schedules);

        assertFalse(result.changed());
        var decision = summary.getForeshadowResult().plantings().get(0);
        assertEquals(Status.REJECTED, decision.status());
        assertEquals(Source.MODEL, decision.source());
        // 与排期描述逐字相同，但不能由 stamp 退回文本认领。
        assertEquals(0, new ForeshadowScheduleService().stamp(summary, schedules).planted());
        assertEquals(ForeshadowScheduleEntity.STATUS_PLANNED, plan.getStatus());
        assertNull(seed.getScheduleId());
        assertNull(seed.getScheduledPayoffChapter());
    }

    @Test
    void earlierSimilarSeedCannotTakeLaterSupportedScheduleClaim() {
        String intent = "旧仓铁门上留有三道刻痕";
        String nearbyQuote = "他从包中取出一张旧仓铁门的拓片，没人说得出它的来历。";
        String supportedQuote = intent + "。";
        var earlier = seed("F5-1", intent + "的拓片来历不明", nearbyQuote);
        var later = seed("F5-2", intent, supportedQuote);
        later.setScheduleId("S1-1");
        var summary = foreshadows(5, earlier, later);
        var plan = schedule("S1-1", intent, 5, 15);
        var schedules = schedules(plan);
        properties.getForeshadowAdjudicate().setEnabled(true);

        var result = service.adjudicateForeshadows(storyVO(), summary, nearbyQuote + supportedQuote, List.of(), schedules);

        assertEquals(1, result.scheduleMatched());
        verifyNoInteractions(llmGateway);
        assertEquals(List.of(Status.UNVERIFIED, Status.CONFIRMED),
                summary.getForeshadowResult().plantings().stream().map(Decision::status).toList());
        assertNull(later.getScheduleId());
        assertEquals(1, new ForeshadowScheduleService().stamp(summary, schedules).planted());
        assertNull(earlier.getScheduleId());
        assertNull(earlier.getScheduledPayoffChapter());
        assertEquals("F5-2", plan.getForeshadowId());
        assertEquals("S1-1", later.getScheduleId());
        assertEquals(15, later.getScheduledPayoffChapter());
    }

    @Test
    void normalChapterCapsOnlyFreePlantingsAfterTheScheduleWasVerified() {
        String intent = "旧仓铁门上留有三道刻痕";
        var high = seed("F5-1", "面具的来历", "木盒里躺着半张面具。");
        high.setImportance(5);
        var surplusHigh = seed("F5-2", "假钤记来源", "账页夹着一枚假钤记。");
        surplusHigh.setImportance(4);
        var low = seed("F5-3", "是谁留下绒布", "桌边垂着一条绒布。");
        var unsupported = seed("F5-4", "门边白线的起因", "门边多出一道白线。");
        unsupported.setImportance(2);
        unsupported.setScheduleId("S9-9");
        var verified = seed("F5-5", intent, intent + "。");
        verified.setScheduleId("S1-1");
        var summary = foreshadows(5, high, surplusHigh, low, unsupported, verified);
        summary.getForeshadowSeeds().forEach(seed -> seed.setResolvable(true));
        summary.setChapterType("normal");
        summary.setForeshadowSequence(5L);
        var plans = schedules(schedule("S1-1", intent, 5, 15));
        var body = String.join("", summary.getForeshadowSeeds().stream().map(ChapterSummaryEntity.SeedEntry::getExcerpt).toList());

        var result = service.adjudicateForeshadows(storyVO(), summary,
                new cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript(5, summary.getTitle(), body),
                List.of(), plans, false);

        assertEquals(1, result.scheduleMatched());
        assertEquals(List.of("F5-1", "F5-3", "F5-5"),
                summary.getForeshadowSeeds().stream().map(ChapterSummaryEntity.SeedEntry::getForeshadowId).toList());
        assertEquals(List.of(high.getContent(), low.getContent(), intent), summary.getForeshadowingNew());
        assertEquals(Boolean.TRUE, low.getResolvable());
        assertEquals(5L, summary.getForeshadowSequence());
        assertEquals(1, new ForeshadowScheduleService().stamp(summary, plans).planted());
        assertEquals("S1-1", verified.getScheduleId());
        verifyNoInteractions(llmGateway);
    }

    @Test
    void exactDescriptionAndCompleteSupportingSentenceResolveToFWithoutModel() {
        String description = "沈砚归还了北门钥匙";
        String quote = description + "。";
        var summary = foreshadows(5);
        summary.setForeshadowResolutionClaims(List.of(new ChapterSummaryEntity.ForeshadowResolutionClaim(null, description, quote)));
        var pending = List.of(new ChapterMemoryService.PendingForeshadow(1, description, null, 4, "F1-1"));
        properties.getForeshadowAdjudicate().setEnabled(true);

        var result = service.adjudicateForeshadows(storyVO(), summary, "守卫让出门道。" + quote, pending, List.of());

        assertEquals(1, result.resolvedMatched());
        assertEquals(List.of("F1-1"), summary.getForeshadowingResolved());
        assertNull(summary.getForeshadowResolutionClaims());
        var decision = summary.getForeshadowResult().resolutions().get(0);
        assertEquals(Status.CONFIRMED, decision.status());
        assertEquals(Source.LOCAL, decision.source());
        assertEquals(quote, decision.quote());
        verifyNoInteractions(llmGateway);
    }

    @Test
    void disabledForeshadowModelLeavesGreyClaimUnverifiedWithoutCallingGateway() {
        var summary = foreshadows(5);
        summary.setForeshadowingResolved(List.of("沈砚把钥匙交还给守门人"));
        var pending = List.of(new ChapterMemoryService.PendingForeshadow(1, "北门钥匙的下落", null, 4, "F1-1"));
        properties.getForeshadowAdjudicate().setEnabled(false);

        var result = service.adjudicateForeshadows(storyVO(), summary, "沈砚把北门钥匙交还给守门人。", pending, List.of());

        assertFalse(result.changed());
        assertEquals(List.of(), summary.getForeshadowingResolved());
        assertEquals(Status.UNVERIFIED, summary.getForeshadowResult().resolutions().get(0).status());
        verifyNoInteractions(llmGateway);
    }

    @Test
    void conflictingModelClaimsCannotCloseTheSameCandidate() {
        String chapterText = "沈砚把北门钥匙交还给守门人。";
        var summary = foreshadows(5);
        summary.setForeshadowingResolved(List.of("沈砚当面交回钥匙", "北门失物终于物归原主"));
        var pending = List.of(new ChapterMemoryService.PendingForeshadow(1, "北门钥匙的下落", null, 4, "F1-1"));
        var oldPlan = schedule("S1-1", pending.get(0).content(), 1, 5);
        oldPlan.setStatus(ForeshadowScheduleEntity.STATUS_PLANTED);
        oldPlan.setForeshadowId("F1-1");
        var schedules = schedules(oldPlan);
        stubForeshadowModel("""
                {"resolutions":[
                   {"index":1,"candidateKey":"C1","status":"CONFIRMED","quote":"%1$s"},
                   {"index":2,"candidateKey":"C1","status":"CONFIRMED","quote":"%1$s"}
                 ],"plantings":[]}
                """.formatted(chapterText));

        var result = service.adjudicateForeshadows(storyVO(), summary, chapterText, pending, schedules);

        assertFalse(result.changed());
        assertEquals(List.of(), summary.getForeshadowingResolved());
        var decisions = summary.getForeshadowResult().resolutions();
        assertEquals(List.of(Status.UNVERIFIED, Status.UNVERIFIED), decisions.stream().map(Decision::status).toList());
        assertEquals(List.of("CONFLICT", "CONFLICT"), decisions.stream().map(Decision::reason).toList());
        assertEquals(0, new ForeshadowScheduleService().stamp(summary, schedules).paid());
        assertEquals(ForeshadowScheduleEntity.STATUS_PLANTED, oldPlan.getStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"S1-1", "P99", "P2"})
    void modelCannotBypassFrozenOptionsOrSwitchAnExplicitSchedule(String invalidKey) {
        String intent = "巡防卷宗上盖着一枚陌生印章";
        String quote = intent + "。";
        var seed = seed("F5-1", intent, null);
        seed.setScheduleId("S1-1");
        var summary = foreshadows(5, seed);
        var requested = schedule("S1-1", intent, 5, 15);
        var other = schedule("S1-2", "巡防卷宗里夹着一张外城通行证", 5, 16);
        var schedules = schedules(requested, other);
        stubForeshadowModel("""
                {"resolutions":[],"plantings":[{"index":1,"planKey":"%s","status":"CONFIRMED","quote":"%s"}]}
                """.formatted(invalidKey, quote));

        var result = service.adjudicateForeshadows(storyVO(), summary, quote, List.of(), schedules);

        verify(llmGateway).complete(any(), any());
        assertFalse(result.changed());
        assertEquals(Status.UNVERIFIED, summary.getForeshadowResult().plantings().get(0).status());
        assertEquals(0, new ForeshadowScheduleService().stamp(summary, schedules).planted());
        assertNull(seed.getScheduleId());
        assertNull(seed.getScheduledPayoffChapter());
        assertEquals(ForeshadowScheduleEntity.STATUS_PLANNED, requested.getStatus());
        assertEquals(ForeshadowScheduleEntity.STATUS_PLANNED, other.getStatus());
    }

    private void stubForeshadowModel(String json) {
        properties.getForeshadowAdjudicate().setEnabled(true);
        when(llmGateway.supportsDedicatedScene(any(), eq(ModelScene.FORESHADOW_ADJUDICATE))).thenReturn(true);
        stubModel(json);
    }

    private static ChapterSummaryEntity foreshadows(int chapterNo, ChapterSummaryEntity.SeedEntry... seeds) {
        return ChapterSummaryEntity.builder().chapterNo(chapterNo).title("夜泊")
                .foreshadowSeeds(List.of(seeds))
                .foreshadowingNew(Arrays.stream(seeds).map(ChapterSummaryEntity.SeedEntry::getContent).toList()).build();
    }

    private static ChapterSummaryEntity.SeedEntry seed(String id, String content, String excerpt) {
        var seed = new ChapterSummaryEntity.SeedEntry(content, excerpt, 3);
        seed.setForeshadowId(id);
        return seed;
    }

    private static ScheduleItem schedule(String id, String intent, int plantChapter, int payoffChapter) {
        return ScheduleItem.builder().scheduleId(id).intent(intent).plantChapter(plantChapter).payoffChapter(payoffChapter)
                .status(ForeshadowScheduleEntity.STATUS_PLANNED).build();
    }

    private static List<ForeshadowScheduleEntity> schedules(ScheduleItem... items) {
        return List.of(ForeshadowScheduleEntity.builder().items(List.of(items)).build());
    }
}
