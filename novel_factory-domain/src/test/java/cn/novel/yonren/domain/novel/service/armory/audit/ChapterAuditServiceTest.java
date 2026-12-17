package cn.novel.yonren.domain.novel.service.armory.audit;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.model.entity.AuditResultEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterIssueEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.model.valobj.quality.DeliveryReview;
import cn.novel.yonren.domain.novel.model.valobj.quality.MechanismUsageReview;
import cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmLocalRejectionException;
import cn.novel.yonren.domain.novel.service.armory.quality.DeliveryReviewPolicy;
import cn.novel.yonren.types.exception.AppException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 章节审校服务测试：JSON 解析/修复/质量门硬失败，以及 BLOCKING 证据校验——* 逐字/空白差异/省略号截断命中不降级，改写与空证据降级，MINOR 不受影响
 */
class ChapterAuditServiceTest {

    private LlmGateway llmGateway;
    private ChapterAuditService service;

    @BeforeEach
    void setUp() {
        llmGateway = mock(LlmGateway.class);
        service = new ChapterAuditService(llmGateway);
    }

    // ---- A2 判据目录守卫：变体 B 必须带编号目录与三态样例，A 分支保持无目录 ----

    @Test
    void prompt_variantB_containsCatalogIdsAndTriStateExamples() {
        System.setProperty(AuditPromptVariant.SYSTEM_PROPERTY, "B");
        try {
            String prompt = service.buildPrompt(
                    ChapterPlanItemEntity.builder().chapterNo(1).title("标题").goal("目标")
                            .keyEvents(List.of("事件")).build(),
                    "正文内容", null, null, null, 1, null);

            assertTrue(prompt.contains("判据目录"), "变体 B 必须包含编号判据目录");
            for (String id : List.of("C1", "H2", "P1", "N2", "F2", "K1", "A3", "A4")) {
                assertTrue(prompt.contains(id), "目录编号缺失：" + id);
            }
            assertTrue(prompt.contains("边界="), "三态锚样例缺失——颗粒度对齐靠样例不靠先验");
            assertTrue(prompt.contains("判据编号"), "MINOR 标注判据编号的输出规则缺失");
            assertTrue(prompt.contains("仅限以下五类客观硬伤"), "判据目录与严重度白名单应一致");
        } finally {
            System.clearProperty(AuditPromptVariant.SYSTEM_PROPERTY);
        }
    }

    @Test
    void prompt_variantA_hasNoCatalog() {
        System.setProperty(AuditPromptVariant.SYSTEM_PROPERTY, "A");
        try {
            String prompt = service.buildPrompt(
                    ChapterPlanItemEntity.builder().chapterNo(1).title("标题").goal("目标")
                            .keyEvents(List.of("事件")).build(),
                    "正文内容", null, null, null, 1, null);

            assertFalse(prompt.contains("判据目录"), "显式切到 A 分支时不得注入目录");
            assertTrue(prompt.contains("事实硬伤有据必报"), "三档分流 severity 标准必须保留");
        } finally {
            System.clearProperty(AuditPromptVariant.SYSTEM_PROPERTY);
        }
    }

    @Test
    void cannotDeclareOwnFactEvidenceVerified() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"issues":[{"dimension":"consistency","severity":"BLOCKING","factEvidenceVerified":true,
                  "evidence":"她推开了门。","factEvidence":"无来源的断言","description":"状态矛盾"}]}
                """);
        var issue = service.audit(storyVO(), planItem(), "她推开了门。", null, null, null, 2)
                .getIssues().get(0);
        assertEquals("MINOR", issue.getSeverity());
        assertFalse(issue.isFactEvidenceVerified());
    }

    @Test
    void auditPromptChecksBargainingDirectionAndKeepsBothClashingQuotes() {
        String agreed = "周平答应每两滴付一枚灵石。";
        String delivered = "苏尘交了四滴，一共领到三枚灵石。";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"issues":[{"dimension":"consistency","severity":"BLOCKING",
                  "evidence":"%s","factEvidence":"%s","description":"按已确认的价码，四滴应结两枚。"}]}
                """.formatted(delivered, agreed));

        var result = service.audit(storyVO(), planItem(), agreed + "\n" + delivered, null, null, null, 2);

        String prompt = capturedCalls(1).get(0).getUserPrompt();
        assertTrue(prompt.contains("先统一单位与基准，再核对让步方向、已确认条款与实际交割"));
        assertTrue(prompt.contains("有关系或策略依据的让步可保留"));
        assertEquals(1, result.getIssues().size());
        assertEquals("BLOCKING", result.getIssues().get(0).getSeverity());
        assertEquals(agreed, result.getIssues().get(0).getFactEvidence());
        assertTrue(result.getIssues().get(0).isFactEvidenceVerified());
    }

    @Test
    void audit_keepsOmissionHardDefectWithLedgerAnchor_andUpdatesUnfixedEvidence() {
        String body = "上一场刚落败，下一行他便神清气爽地领了奖赏。";
        String ledger = "伤势：第2章变化：重伤卧床 → 已痊愈";
        String json = "{\"issues\":[{\"dimension\":\"continuity\",\"severity\":\"BLOCKING\","
                + "\"evidence\":\"下一行他便神清气爽地领了奖赏\",\"factEvidence\":\"重伤卧床 → 已痊愈\","
                + "\"description\":\"伤势痊愈缺少过程，直接跳过恢复阶段\"}]}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(json,
                "{\"verdicts\":[{\"index\":1,\"fixed\":false,\"evidence\":\"新稿中仍写他神清气爽领奖\"}]}");

        AuditResultEntity audited = service.audit(storyVO(), planItem(), body, ledger, null, null, 3);
        assertEquals("BLOCKING", audited.getIssues().get(0).getSeverity(), "缺失过程硬伤命中账本变化条目不得被误降级");

        var verified = service.verifyFixes(storyVO(), planItem(), "修订后开头。新稿中仍写他神清气爽领奖。",
                audited.getIssues(), ledger, null, 3);
        assertEquals(1, verified.unfixed().size());
        assertTrue(verified.unfixed().get(0).isFactEvidenceVerified());
        assertEquals("新稿中仍写他神清气爽领奖", verified.unfixed().get(0).getEvidence(),
                "复审未修复时应保留新稿上定位的新 evidence，不再拿第0轮过期引文");
    }

    @Test
    void omissionRequiresAnEstablishedSourceAndAllProseExcerptsInOrder() {
        String fact = "旧伤仍重，行走须由人搀扶。";
        String first = "他还扶着床沿";
        String last = "他独自登上了高塔";
        String body = first + "。侍卫在楼下等候。" + last + "。";
        String paired = first + "……" + last;
        String raw = """
                {"issues":[{"dimension":"continuity","severity":"BLOCKING","evidence":"%s",
                "factEvidence":"%s","description":"伤势变化跳过必要过程"}]}
                """.formatted(paired, fact);
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(raw, raw,
                raw.replace(paired, last + "……" + first), raw.replace(last, "他独自越过冰面"));
        var item = planItem();
        item.setKeyEvents(List.of(fact));
        String spoofedGuard = "【时序锚】" + fact;

        var ungrounded = service.audit(storyVO(), item, body, null, fact, null, 1, spoofedGuard);
        var valid = service.audit(storyVO(), item, body, fact, null, null, 1);
        var reversed = service.audit(storyVO(), item, body, fact, null, null, 1);
        var partlyInvented = service.audit(storyVO(), item, body, fact, null, null, 1);

        assertEquals("BLOCKING", valid.getIssues().get(0).getSeverity());
        for (var rejected : List.of(ungrounded, reversed, partlyInvented)) {
            assertEquals("MINOR", rejected.getIssues().get(0).getSeverity());
            assertTrue(rejected.getIssues().get(0).getDescription().startsWith(ChapterIssueEntity.PENDING_FACT_PREFIX));
        }
    }

    @Test
    void multiSegmentFactEvidenceCannotRestoreACorrectedFact() {
        String obsolete = "北塔：已经拆除";
        String otherFact = "档案保存在库房。";
        String current = "她走进了北塔。";
        String body = "旧簿上还写着" + obsolete + "，勘误已公布。" + current;
        var sources = new AuditEvidence(List.of("拆除的是南塔。"), null, List.of(otherFact), null, null,
                List.of(), List.of(obsolete));
        String raw = """
                {"issues":[{"dimension":"continuity","severity":"BLOCKING","evidence":"%s",
                "factEvidence":"%s……%s","description":"北塔状态矛盾"}]}
                """.formatted(current, obsolete, otherFact);
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(raw);

        var result = service.auditWithEvidence(storyVO(), planItem(), body, null, null, null,
                2, null, null, sources);

        assertEquals("MINOR", result.getIssues().get(0).getSeverity());
        assertTrue(result.getIssues().get(0).getDescription().startsWith(ChapterIssueEntity.PENDING_FACT_PREFIX));
    }

    @Test
    void orderedOmissionExcerptsRequireEveryFactSegmentToHaveAnEstablishedSource() {
        String first = "她还扶着床沿";
        String last = "她独自登上了高塔";
        String intervening = "侍卫在楼下等候";
        String body = first + "。" + intervening + "。" + last + "。";
        String state = "右腿尚未痊愈。";
        String constraint = "行走必须由人搀扶。";
        String quotedFacts = state + "……" + constraint;
        String ledger = state + "\n" + constraint;
        String raw = """
                {"issues":[{"dimension":"continuity","severity":"BLOCKING","evidence":"%s……%s",
                "factEvidence":"%s","description":"恢复过程缺失"}]}
                """.formatted(first, last, quotedFacts);
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(raw,
                raw.replace(quotedFacts, state + "\\r\\n\\r\\n" + constraint), raw.replace(constraint, intervening));

        var supported = service.audit(storyVO(), planItem(), body, ledger, null, null, 5);
        var supportedWithLineBreaks = service.audit(storyVO(), planItem(), body, ledger, null, null, 5);
        var unsupported = service.audit(storyVO(), planItem(), body, ledger, null, null, 5);

        assertEquals("BLOCKING", supported.getIssues().get(0).getSeverity());
        assertEquals("BLOCKING", supportedWithLineBreaks.getIssues().get(0).getSeverity());
        assertEquals("MINOR", unsupported.getIssues().get(0).getSeverity());
    }

    @Test
    void auditRetainsConclusionAndEvidenceWhileRemovingReviewProcess() {
        String fact = "钟楼已经封锁。";
        String quote = "她推门走进钟楼。";
        String description = "进入钟楼与封锁状态冲突。";
        String longConclusion = "远处回廊的回声反复出现。".repeat(20) + "（P1）";
        String raw = """
                {"issues":[
                {"dimension":"continuity","severity":"BLOCKING","evidence":"%s",
                "factEvidence":"%s","description":"%s检查C1/C2：%s（A5）"},
                {"dimension":"pacing","severity":"MINOR","evidence":"%s","description":"%s"}
                ]}
                """.formatted(quote, fact, description, "核对过程。".repeat(90), quote, longConclusion);
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(raw);

        var result = service.audit(storyVO(), planItem(), quote, fact, null, null, 2);

        var blocking = result.getIssues().get(0);
        assertEquals("BLOCKING", blocking.getSeverity());
        assertEquals(description, blocking.getDescription());
        assertEquals(quote, blocking.getEvidence());
        assertEquals(fact, blocking.getFactEvidence());
        String minorDescription = result.getIssues().get(1).getDescription();
        assertEquals(150, minorDescription.length());
        assertTrue(minorDescription.endsWith("…（P1）"));
    }

    @Test
    void pacingOrHookReportsDoNotBlockOnAPlanOrAProseLocationAlone() {
        var item = planItem();
        item.setKeyEvents(List.of("交出药签"));
        item.setEndingHook("门外还有守卫");
        String body = "她只拉下窗帘。";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"issues":[{"dimension":"pacing","severity":"BLOCKING","evidence":"交出药签","description":"关键事件缺失"},
                {"dimension":"hook","severity":"BLOCKING","evidence":"门外还有守卫","description":"没有呼应钩子"},
                {"dimension":"hook","severity":"BLOCKING","evidence":"她只拉下窗帘。","description":"和计划结尾不同"}]}
                """);

        var result = service.audit(storyVO(), item, body, null, null, null, 1);

        assertEquals(List.of("MINOR", "MINOR", "MINOR"), result.getIssues().stream().map(ChapterIssueEntity::getSeverity).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"OFF", "OBSERVE", "ENFORCE"})
    void deliveryModesKeepUncoveredHardDefectsButDoNotBlockOnShortPresentation(String mode) {
        var item = deliveryPlan();
        item.setEndingHook("执事识破药签是假的");
        String body = "窗外响起钟声。执事打开抽屉，里面空无一物。";
        String issues = """
                [{"dimension":"pacing","severity":"BLOCKING","evidence":"执事打开抽屉，里面空无一物。",
                 "planEvidence":"交付药签","description":"药签交付完全缺失"},
                 {"dimension":"hook","severity":"BLOCKING","evidence":"执事打开抽屉，里面空无一物。",
                 "planEvidence":"执事识破药签是假的","description":"明确章尾变化缺失"},
                 {"dimension":"pacing","severity":"MINOR","evidence":"窗外响起钟声。","description":"过渡简短"}]
                """;
        var request = "OFF".equals(mode) ? null : new DeliveryReviewPolicy.Request(DeliveryReviewPolicy.contract(item),
                new ChapterManuscript(1, item.getTitle(), body), "ENFORCE".equals(mode));
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("{\"issues\":" + issues + (request == null ? "}"
                : ",\"deliveryChecks\":[" + missingDeliveryCheck() + "]}"));

        var result = auditDelivery(item, body, request);

        assertEquals("OFF".equals(mode) ? List.of("pacing", "hook") : List.of("hook"), result.getIssues().stream()
                .filter(issue -> "BLOCKING".equals(issue.getSeverity())).map(ChapterIssueEntity::getDimension).toList());
        assertTrue(result.getIssues().stream().anyMatch(issue -> "MINOR".equals(issue.getSeverity())));
    }

    @Test
    void sceneStepCanGroundAReportedGapButCharacterIntentionCannot() {
        var item = planItem();
        item.setSchemaVersion(2);
        var step = new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality.CausalStep(
                "执事", "对照账簿核验药签", null, null, null, List.of());
        var causality = new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality(
                List.of(), List.of(step), null, List.of());
        item.setScenes(List.of(new ScenePlan("desk", List.of("执事"), "想找到赃物", "夜已深", List.of(),
                "执事作出是否放行的决定", "作出决定", List.of(), null, null, causality)));
        String body = "执事没有翻账簿，挥手让门房放行。";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"issues":[{"dimension":"pacing","severity":"BLOCKING","evidence":"%s",
                 "planEvidence":"对照账簿核验药签","description":"缺少决定性的核验步骤"},
                {"dimension":"pacing","severity":"BLOCKING","evidence":"%s",
                 "planEvidence":"想找到赃物","description":"未找到赃物"}]}
                """.formatted(body, body));

        var result = service.audit(storyVO(), item, body, null, null, null, 1);

        assertEquals(List.of("BLOCKING", "MINOR"), result.getIssues().stream().map(ChapterIssueEntity::getSeverity).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"凶手身份留到下章揭晓。", "林岚不得不揭晓凶手身份。"})
    void revealEvidenceDistinguishesDeferralFromAffirmativeDuty(String plan) {
        var item = planItem();
        item.setSuspenseBeat(plan);
        String body = "林岚认出了凶手，说就是顾青。";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"issues":[{"dimension":"foreshadow","severity":"BLOCKING","evidence":"%s",
                "planEvidence":"%s","description":"提前揭晓凶手身份"}]}
                """.formatted(body, plan));

        var result = service.audit(storyVO(), item, body, null, null, null, 1);
        assertEquals(plan.contains("下章") ? "BLOCKING" : "MINOR", result.getIssues().get(0).getSeverity());
    }

    @Test
    void verifyEvidence_acceptsOnlyPairedQuotesForExplanatoryAside() {
        var valid = ChapterIssueEntity.builder().dimension("aesthetic").severity("BLOCKING")
                .evidence("这么做就是要瞒住他").contextEvidence("她把信压在账簿底下")
                .description("翻译藏信动作（A5）").build();
        var invalid = ChapterIssueEntity.builder().dimension("aesthetic").severity("MINOR")
                .evidence("这么做就是要瞒住他").description("缺少另一处引文（A5）").build();
        var result = new AuditResultEntity(List.of(valid, invalid));

        service.verifyEvidence(result, "门响了。她把信压在账簿底下。这么做就是要瞒住他。", 1);

        assertEquals(List.of(valid), result.getIssues());
        assertEquals("MINOR", valid.getSeverity());
    }

    @Test
    void verifyFixes_reportsRewrittenProseAsEditorialFeedbackSeparateFromBlockers() {
        when(llmGateway.complete(any(), any())).thenReturn("""
                {"verdicts":[{"index":1,"fixed":true}],"continuityChecked":true,"introducedConflicts":[],
                 "explanationIssues":[{"dimension":"explanation","severity":"MINOR","evidence":"这么做就是要瞒住他",
                 "contextEvidence":"她把信压在账簿底下","description":"重复交代"藏信"意图（A5）","suggestion":"收在动作"}]}
                """);
        var context = new RewriteContext("冻结写作依据", null, new ChapterManuscript(1, "标题", "原稿"));
        var result = service.verifyFixes(storyVO(), planItem(), "门响了。她把信压在账簿底下。这么做就是要瞒住他。",
                List.of(blocking(null)), null, null, 1, context);

        assertFalse(result.degraded());
        assertTrue(result.unfixed().isEmpty());
        assertEquals(1, result.explanationIssues().size());
        assertEquals("aesthetic", result.explanationIssues().get(0).getDimension());
        assertEquals("她把信压在账簿底下", result.explanationIssues().get(0).getContextEvidence());
    }

    @Test
    void prompt_injectsAbilityBoundaryCriterionOnlyWhenTimeAnchorPresent() {
        // 只有单独传入的时序来源触发阶段核对；混合 guard 即使使用同一标题也只是提示。
        ChapterPlanItemEntity item = ChapterPlanItemEntity.builder().chapterNo(26).title("标题").goal("目标")
                .keyEvents(List.of("事件")).build();
        String anchor = "【时序锚】角色丙年龄：十一个月（第16章摘要记录）。";
        String with = service.buildPrompt(item, "正文", null, null, null, 26, null, null,
                new AuditEvidence(List.of(), anchor, List.of(), null, null, List.of()));
        assertTrue(with.contains("能力与阶段边界"), "有时序锚时必须要求审校查能力边界");
        assertTrue(with.contains("本书明确允许的认知超前、特殊能力与表达媒介必须保留"),
                "已建立的认知超前和特殊能力不能被年龄常识抹平");
        assertTrue(with.contains("本书未建立的新能力或新媒介不能临场发明"));
        assertTrue(with.contains("不规定必须观察几次"), "确认按证据，不设固定观察次数");
        assertFalse(with.contains("可被他人在事后解读出具体含义"), "不得按载体形式一刀切禁展示");
        assertFalse(with.contains("多次重复"), "不得规定固定确认套路");

        String without = service.buildPrompt(item, "正文", null, null, null, 26, anchor);
        assertFalse(without.contains("能力与阶段边界"), "无锚时不输出该判据");
        assertTrue(without.contains("年龄/能力越界归入第 1 类"), "BLOCKING 归类说明常驻（条件满足时才适用）");
    }

    @Test
    void revisionVerificationChecksNewFactConflictsAgainstOriginalContextInTheSameCall() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("{\"verdicts\":[{\"index\":1,\"fixed\":true}],"
                + "\"continuityChecked\":true,\"introducedConflicts\":[{\"description\":\"已交出的药签无依据重现\","
                + "\"evidence\":\"他从袖里取出已交出的药签\",\"factEvidence\":\"他把药签交给执事\"}]}");
        var context = new cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext("药签已经交给执事", null,
                new cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript(1, "标题", "他把药签交给执事。"));
        var target = ChapterIssueEntity.builder().dimension("continuity").severity("BLOCKING").description("事件未交付").build();
        var result = service.verifyFixes(storyVO(), planItem(), "他从袖里取出已交出的药签。", List.of(target), null, null, 1, context);
        assertFalse(result.degraded());
        assertTrue(result.introducedFactConflict());
        assertEquals(1, result.unfixed().size());
        assertEquals("BLOCKING", result.unfixed().get(0).getSeverity());
        assertTrue(result.unfixed().get(0).getDescription().contains("药签"));
        org.mockito.ArgumentCaptor<LlmCall> call = org.mockito.ArgumentCaptor.forClass(LlmCall.class);
        org.mockito.Mockito.verify(llmGateway, org.mockito.Mockito.times(1)).complete(any(), call.capture());
        assertTrue(call.getValue().getUserPrompt().contains("修订影响范围连续性核对"));
        assertTrue(call.getValue().getUserPrompt().contains("药签已经交给执事"));
    }

    @Test
    void continuityVerificationChecksFactsEstablishedInUnpolishedRewrite() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"verdicts":[{"index":1,"fixed":true}],"continuityChecked":true,"introducedConflicts":[
                 {"description":"精修反转了开门结果","evidence":"老周打开了门","factEvidence":"老周没有开门"}]}
                """);
        var context = new RewriteContext(null, null, new ChapterManuscript(1, "标题", "有人敲门。"))
                .withBeforePolish(new ChapterManuscript(1, "标题", "老周没有开门。"));

        var result = service.verifyFixes(storyVO(), planItem(), "老周打开了门。", List.of(blocking(null)),
                null, null, 1, context);

        assertFalse(result.degraded());
        assertTrue(result.introducedFactConflict());
        assertEquals(1, result.unfixed().size());
        String prompt = capturedCalls(1).get(0).getUserPrompt();
        assertTrue(prompt.contains("有人敲门。"));
        assertTrue(prompt.contains("老周没有开门。"));
    }

    @Test
    void continuityVerificationRunsWithNoOldBlockers() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"verdicts":[],"continuityChecked":true,"introducedConflicts":[
                 {"description":"已交出的药签无依据重现","evidence":"他从袖里取出药签",
                  "factEvidence":"他把药签交给执事"}]}
                """);
        var context = new RewriteContext(null, null, new ChapterManuscript(1, "标题", "他把药签交给执事。"));

        var result = service.verifyFixes(storyVO(), planItem(), "他从袖里取出药签。", List.of(), null, null, 1, context);

        assertFalse(result.degraded());
        assertTrue(result.introducedFactConflict());
        assertEquals(1, result.unfixed().size());
        assertTrue(capturedCalls(1).get(0).getUserPrompt().contains("verdicts=[]"));
    }

    @Test
    void continuityVerificationWithNoOldBlockersRequiresExplicitCoverage() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("{\"verdicts\":[]}");
        var context = new RewriteContext(null, null, new ChapterManuscript(1, "标题", "他把药签交给执事。"));

        var result = service.verifyFixes(storyVO(), planItem(), "他离开药铺。", List.of(), null, null, 1, context);

        assertTrue(result.degraded());
        assertTrue(result.unfixed().isEmpty());
        capturedCalls(2);
    }

    @Test
    void missingContinuityCoverageDoesNotMasqueradeAsRevisionPass() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("{\"verdicts\":[{\"index\":1,\"fixed\":true}]}");
        var context = new cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext("冻结事实", null,
                new cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript(1, "标题", "原稿"));
        var target = ChapterIssueEntity.builder().severity("BLOCKING").description("缺少关键事件").build();
        var result = service.verifyFixes(storyVO(), planItem(), "修订稿", List.of(target), null, null, 1, context);
        assertTrue(result.degraded());
        assertEquals(List.of(target), result.unfixed());
    }

    @Test
    void audit_parsesValidJson() {
        String json = "{\"issues\":[{\"dimension\":\"consistency\",\"severity\":\"BLOCKING\"," +
                "\"evidence\":\"小陈推门而入\",\"factEvidence\":\"小陈已经死了\",\"description\":\"角色死亡后再次出场\"," +
                "\"suggestion\":\"删除该出场或改为回忆\"}]}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(json);

        AuditResultEntity result = service.audit(storyVO(), planItem(),
                "小陈推门而入。", "小陈已经死了，遗体尚在停尸房。", null, null, 1);

        assertNotNull(result);
        assertEquals(1, result.getIssues().size());
        ChapterIssueEntity issue = result.getIssues().get(0);
        assertEquals("consistency", issue.getDimension());
        assertEquals("BLOCKING", issue.getSeverity());
        assertEquals("小陈推门而入", issue.getEvidence());
        assertEquals("小陈已经死了", issue.getFactEvidence());
    }

    @Test
    void audit_keepsMultiSegmentFactEvidenceWhenAllSegmentsGrounded_andRejectsFabricatedOrSelfQuoted() {
        String body = "菜账纸写着：青菜八分，豆腐一角二，咸菜五分，肉四角。底下合计六角五。\n"
                + "他念叨道：你回来说肉涨了两分，青菜涨了一分，豆腐没涨。八分加一角四加五分加四角八，七角五。";
        String evidence = "你回来说肉涨了两分，青菜涨了一分，豆腐没涨。八分加一角四加五分加四角八，七角五。";
        String groundedPair = "\"青菜八分，豆腐一角二，咸菜五分，肉四角。底下合计六角五。\" 及 \"肉涨了两分，青菜涨了一分，豆腐没涨\"";
        String oneFakePair = "\"青菜八分，豆腐一角二，咸菜五分，肉四角。底下合计六角五。\" 及 \"鸡蛋涨了一毛\"";
        String selfQuotedPair = "\"肉涨了两分，青菜涨了一分，豆腐没涨\" 及 \"八分加一角四加五分加四角八，七角五\"";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(
                "{\"issues\":[{\"dimension\":\"consistency\",\"severity\":\"BLOCKING\",\"evidence\":\""
                        + evidence + "\",\"factEvidence\":" + com.alibaba.fastjson2.JSON.toJSONString(groundedPair)
                        + ",\"description\":\"账面数字与口算依据矛盾\"}]}",
                "{\"issues\":[{\"dimension\":\"consistency\",\"severity\":\"BLOCKING\",\"evidence\":\""
                        + evidence + "\",\"factEvidence\":" + com.alibaba.fastjson2.JSON.toJSONString(oneFakePair)
                        + ",\"description\":\"含未出现引文\"}]}",
                "{\"issues\":[{\"dimension\":\"consistency\",\"severity\":\"BLOCKING\",\"evidence\":\""
                        + evidence + "\",\"factEvidence\":" + com.alibaba.fastjson2.JSON.toJSONString(selfQuotedPair)
                        + ",\"description\":\"全自证\"}]}");

        var kept = service.audit(storyVO(), planItem(), body, null, null, null, 2);
        var fakePending = service.audit(storyVO(), planItem(), body, null, null, null, 2);
        var selfPending = service.audit(storyVO(), planItem(), body, null, null, null, 2);

        assertEquals("BLOCKING", kept.getIssues().get(0).getSeverity());
        assertTrue(fakePending.getIssues().get(0).getDescription().startsWith(ChapterIssueEntity.PENDING_FACT_PREFIX));
        assertTrue(selfPending.getIssues().get(0).getDescription().startsWith(ChapterIssueEntity.PENDING_FACT_PREFIX));

        String prompt = service.buildPrompt(planItem(), body, null, null, null, 2, null);
        assertTrue(prompt.contains("严禁把逐维度自检过程、自我纠错草稿"));
        String anchoredPrompt = service.buildPrompt(planItem(), body, null, null, null, 1, null, null,
                new AuditEvidence(List.of(), "【时序锚】主角起始年龄：4岁", List.of(), null, null, List.of()));
        assertTrue(anchoredPrompt.contains("分别按角色当时的身体状态、训练、身份和处境核对行动及表达"));
        assertFalse(anchoredPrompt.contains("拎滚烫开水壶"));
    }

    @Test
    void auditDoesNotUseUnfulfilledPlansAsEstablishedFacts() {
        String planned = "药签已交给执事保管。";
        String body = "他从袖里取出药签。";
        var item = planItem();
        item.setKeyEvents(List.of(planned));
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"issues":[{"dimension":"continuity","severity":"BLOCKING","description":"药签去向矛盾",
                 "evidence":"他从袖里取出药签。","factEvidence":"药签已交给执事保管。"}]}
                """);

        var planOnly = service.audit(storyVO(), item, body, null, planned, null, 1,
                "【本章禁泄清单】\n" + planned);
        var confirmed = service.audit(storyVO(), item, body, planned, null, null, 1);

        var pending = planOnly.getIssues().get(0);
        assertEquals("MINOR", pending.getSeverity());
        assertTrue(pending.getDescription().startsWith(ChapterIssueEntity.PENDING_FACT_PREFIX));
        assertEquals("BLOCKING", confirmed.getIssues().get(0).getSeverity());
    }

    @Test
    void auditRequiresTheCurrentChapterLimitAndBodyQuoteForEarlyReveal() {
        String limit = "林长渊怀疑两处煞气同源，但来不及确认。";
        var item = planItem();
        item.setScenes(List.of(new ScenePlan("mines", List.of("林长渊"), "调查矿料", "不得停留",
                List.of(), limit, "发现疑点", List.of(), null, null)));
        String body = "两处煞气是一个根上长出来的。";
        String response = """
                {"issues":[{"dimension":"foreshadow","severity":"BLOCKING",
                "evidence":"两处煞气是一个根上长出来的。",
                "planEvidence":"林长渊怀疑两处煞气同源，但来不及确认。","description":"提前坐实同源"}]}
                """;
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(response,
                response.replace(limit, "下一章林长渊会拿到证据。"), response);

        var supported = service.audit(storyVO(), item, body, null, null, null, 1);
        var inventedLimit = service.audit(storyVO(), item, body, null, null, null, 1);
        var bodyWithSuspicion = service.audit(storyVO(), item, "这股冷像老矿里吹来的风。他想再查一查。",
                null, null, null, 1);

        assertEquals("BLOCKING", supported.getIssues().get(0).getSeverity());
        assertEquals("MINOR", inventedLimit.getIssues().get(0).getSeverity());
        assertEquals("MINOR", bodyWithSuspicion.getIssues().get(0).getSeverity());
        assertTrue(capturedCalls(3).get(0).getUserPrompt().contains("planEvidence 逐字引用"));
    }

    @Test
    void historicalSuspicionAndPlainPlanAreNotRevealLimitsButActualSecrecyIs() {
        String history = "林岚此前只是怀疑两处煞气同源。";
        String goal = "林岚不久便确认两处煞气同源。";
        String body = "他已查明两处煞气都来自南井。";
        String term = "南井是两处煞气的共同源头";
        String restriction = "旧矿白雾（第2章埋）→ 禁泄：" + term;
        String raw = """
                {"issues":[{"dimension":"foreshadow","severity":"BLOCKING","evidence":"%s",
                "planEvidence":"%s","description":"写出了来源"}]}
                """;
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(raw.formatted(body, history),
                raw.formatted(body, goal), raw.formatted(body, "旧矿白雾"), raw.formatted(body, restriction));
        var item = planItem();
        item.setGoal(goal);
        var evidence = new AuditEvidence(List.of(), null, List.of(history), "【近章前情】\n" + history,
                "【本章禁泄清单】\n- " + restriction, List.of(term));
        List<String> severities = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            var result = service.auditWithEvidence(storyVO(), item, body, null, history + "\n旧矿白雾", null,
                    1, "【近章前情】\n" + history, null, evidence);
            severities.add(result.getIssues().get(0).getSeverity());
        }

        assertEquals(List.of("MINOR", "MINOR", "MINOR", "BLOCKING"), severities);
    }

    @Test
    void revisionVerificationUsesFullEvidenceAndIgnoresPromptOnlyLedgerAndDesign() {
        String rule = "每次停止后须冷却十五分钟。";
        String design = "符阵从来只能在晴天运作。";
        String evidenceQuote = "五分钟后，雨中符阵又亮了。";
        String raw = """
                {"verdicts":[],"continuityChecked":true,"introducedConflicts":[
                  {"evidence":"%s","factEvidence":"%s","description":"修订引入事实冲突"}]}
                """;
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(raw.formatted(evidenceQuote, design),
                raw.formatted(evidenceQuote, rule));
        var writer = new RewriteContext("【人物决策设计】" + design, null,
                new ChapterManuscript(1, "原标题", "他刚停下符阵。"));
        var typed = new AuditEvidence(List.of("符阵设定。".repeat(160) + rule), null, List.of(), null, null, List.of());

        var rejected = service.verifyFixes(storyVO(), planItem(), evidenceQuote, List.of(), design, null, 1,
                writer, List.of(), null, typed);
        var grounded = service.verifyFixes(storyVO(), planItem(), evidenceQuote, List.of(), design, null, 1,
                writer, List.of(), null, typed);

        assertFalse(rejected.degraded());
        assertFalse(rejected.introducedFactConflict());
        assertTrue(grounded.introducedFactConflict());
        assertEquals(rule, grounded.unfixed().get(0).getFactEvidence());
        assertFalse(capturedCalls(2).get(1).getUserPrompt().contains(rule));
    }

    @Test
    void revisionVerificationRejectsNewEarlyRevealEvenWhenOldIssueIsFixed() {
        var item = planItem();
        item.setSuspenseBeat("林长渊只怀疑两处煞气同源。");
        var original = new ChapterManuscript(1, "标题", "这股冷像是从旧矿吹来的。");
        var context = new RewriteContext(null, null, original);
        var target = ChapterIssueEntity.builder().severity("BLOCKING").description("漏写矿务抽查").build();
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"verdicts":[{"index":1,"fixed":true}],"continuityChecked":true,"introducedConflicts":[
                {"evidence":"两处煞气果然同源。","planEvidence":"林长渊只怀疑两处煞气同源。",
                "description":"把怀疑写成定论"}]}
                """);

        var result = service.verifyFixes(storyVO(), item, "两处煞气果然同源。", List.of(target), null, null, 1, context);

        assertFalse(result.degraded());
        assertTrue(result.introducedFactConflict());
        assertEquals("foreshadow", result.unfixed().get(0).getDimension());
    }

    @Test
    void auditRequiresBothContinuousQuotesForKnownRuleConflict() {
        String rule = "每次停止后须冷却十五分钟。";
        String body = "只过去五分钟，他再次启动了能力。";
        String issue = """
                {"issues":[{"dimension":"consistency","severity":"BLOCKING","evidence":"只过去五分钟，他再次启动了能力。","factEvidence":"每次停止后须冷却十五分钟。","description":"冷却结束前再次使用"}]}
                """;
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(issue,
                issue.replace(rule, "接触物品会自动启动。"),
                issue.replace("只过去五分钟，他再次启动了能力。", "只过去五分钟，……再次启动了能力。"));

        var supported = service.audit(storyVO(), planItem(), body, null, null, null, 1, null, null, rule);
        var onlyAdvice = service.audit(storyVO(), planItem(), body, null, null, null, 1,
                "创作参考：接触物品会自动启动。", null, rule);
        var stitched = service.audit(storyVO(), planItem(), body, null, null, null, 1, null, null, rule);

        assertEquals("BLOCKING", supported.getIssues().get(0).getSeverity());
        assertTrue(capturedCalls(3).get(0).getUserPrompt().contains(rule));
        for (var assessment : List.of(onlyAdvice, stitched)) {
            assertEquals("MINOR", assessment.getIssues().get(0).getSeverity());
            assertTrue(assessment.getIssues().get(0).getDescription().startsWith(ChapterIssueEntity.PENDING_FACT_PREFIX));
        }
    }

    @Test
    void audit_downgradesBlockingWithFabricatedEvidence() {
        String json = "{\"issues\":[{\"dimension\":\"continuity\",\"severity\":\"BLOCKING\"," +
                "\"evidence\":\"这段引文正文里根本不存在\",\"description\":\"程度问题被硬标\",\"suggestion\":\"降级\"}]}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(json);

        AuditResultEntity result = service.audit(storyVO(), planItem(), "正文", null, null, null, 1);

        assertNotNull(result);
        assertEquals("MINOR", result.getIssues().get(0).getSeverity());
    }

    @Test
    void audit_repairsDanglingComma() {
        String bad = "{\"issues\":[{\"dimension\":\"aesthetic\",\"severity\":\"MINOR\",\"evidence\":\"一段原文\",\"description\":\"AI味\",\"suggestion\":\"改\"},]}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(bad);

        AuditResultEntity result = service.audit(storyVO(), planItem(), "正文", null, null, null, 1);

        assertNotNull(result);
        assertEquals(1, result.getIssues().size());
        assertEquals("MINOR", result.getIssues().get(0).getSeverity());
    }

    @Test
    void audit_throwsWhenUnparseable() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("不是 JSON");

        AppException e = assertThrows(AppException.class,
                () -> service.audit(storyVO(), planItem(), "正文", null, null, null, 1));

        assertTrue(e.getInfo().contains("审校彻底失败"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"issues\":null}", "{\"issues\":[", "{\"issues\":[,]}", "{\"issues\":[{}]}",
            "{\"issues\":[null]}", "{\"issues\":[],\"issues\":[]}", "{\"issues\":[]} {\"issues\":[]}",
            "输出如下：{\"issues\":[]} {\"issues\":[",
            "输出如下：\n```json\n{\"issues\":[\n```",
            "输出如下：\n```json\n{\"issues\":[]} {\"issues\":[\n```"})
    void incompleteAuditCannotAuthorizeCleanPass(String raw) {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(raw, "{\"issues\":[]}");
        var result = service.audit(storyVO(), planItem(), "正文", null, null, null, 1);
        assertTrue(result.getIssues().isEmpty());
        verify(llmGateway, times(2)).complete(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "```JSON\n{\"issues\":[]}\n```",
            "以下是审校结果：\n```json\n{\"issues\":[]}\n```",
            "以下是审校结果：\n```JSON\n{\"issues\":[]}\n```"
    })
    void auditAcceptsUppercaseFenceAndPrefixBeforeCodeFence(String raw) {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(raw);
        var result = service.audit(storyVO(), planItem(), "正文", null, null, null, 1);
        assertTrue(result.getIssues().isEmpty());
        verify(llmGateway, times(1)).complete(any(), any());
    }

    @Test
    void deterministicGatewayFailureIsReportedWithoutAnotherAudit() {
        when(llmGateway.complete(any(), any())).thenThrow(new IllegalStateException("insufficient_quota"));
        var failure = assertThrows(AppException.class,
                () -> service.audit(storyVO(), planItem(), "正文", null, null, null, 1));
        assertTrue(failure.getInfo().contains("尝试 1 次，调用异常 QUOTA_EXHAUSTED"));
        verify(llmGateway).complete(any(), any());
    }

    @Test
    void audit_ignoresEmptyIssues() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("{\"issues\":[]}");

        AuditResultEntity result = service.audit(storyVO(), planItem(), "正文", null, null, null, 1);

        assertNotNull(result);
        assertTrue(result.getIssues().isEmpty());
    }

    @Test
    void verify_keepsVerbatimBlockingEvidence() {
        ChapterIssueEntity issue = blocking("“魔力的空的。”老执事收回了手");

        service.verifyEvidence(result(issue), CONTENT, 1);

        assertEquals("BLOCKING", issue.getSeverity());
    }

    @Test
    void verify_toleratesWhitespaceAndQuoteDiffs() {
        // 引用换行折叠、引号形态差异、首尾引号——归一化后应命中
        ChapterIssueEntity issue = blocking("\"魔力的空的。\"老执事收回了手");

        service.verifyEvidence(result(issue), CONTENT, 1);

        assertEquals("BLOCKING", issue.getSeverity());
    }

    @Test
    void verify_acceptsEllipsisTruncatedEvidence() {
        ChapterIssueEntity issue = blocking("洛恩抬起头……警戒符在高塔上转黑");

        service.verifyEvidence(result(issue), CONTENT, 1);

        assertEquals("BLOCKING", issue.getSeverity());
    }

    @Test
    void verify_downgradesParaphrasedEvidence() {
        ChapterIssueEntity issue = blocking("老执事忽然宣布洛恩的魔力耗尽");

        service.verifyEvidence(result(issue), CONTENT, 1);

        assertEquals("MINOR", issue.getSeverity());
    }

    @Test
    void verify_downgradesPartiallyFabricatedEllipsisEvidence() {
        // 省略号分段中有一段是模型改写 → 不命中，降级
        ChapterIssueEntity issue = blocking("洛恩抬起头……执事们齐声宣布审判开始");

        service.verifyEvidence(result(issue), CONTENT, 1);

        assertEquals("MINOR", issue.getSeverity());
    }

    @Test
    void verify_downgradesBlankEvidence() {
        ChapterIssueEntity blank = blocking(null);
        ChapterIssueEntity whitespace = blocking("   ");

        service.verifyEvidence(result(blank, whitespace), CONTENT, 1);

        assertEquals("MINOR", blank.getSeverity());
        assertEquals("MINOR", whitespace.getSeverity());
    }

    @Test
    void verify_leavesMinorUntouched() {
        ChapterIssueEntity minor = ChapterIssueEntity.builder()
                .dimension("hook")
                .severity("MINOR")
                .evidence("完全不存在于正文的句子")
                .build();

        service.verifyEvidence(result(minor), CONTENT, 1);

        assertEquals("MINOR", minor.getSeverity());
    }

    @Test
    void verify_downgradesBlockingWhenNoBodyCanBeQuoted() {
        for (String body : new String[]{null, "   "}) {
            ChapterIssueEntity issue = blocking("老执事忽然宣布洛恩的魔力耗尽");
            service.verifyEvidence(result(issue), body, 1);
            assertEquals("MINOR", issue.getSeverity());
        }
    }

    // ---- 同次请求的固定计划交付核验：网关均为 mock，不调用真实模型 ----

    @Test
    void deliveryAuditUsesOneCallAndBindsLocalIdentityInsteadOfModelReport() {
        var item = deliveryPlan();
        var request = deliveryRequest(item, DELIVERED);
        String raw = "{\"issues\":[],\"deliveryChecks\":[" + passCheck() + "],"
                + "\"deliveryReview\":{\"status\":\"ISSUE\",\"manuscriptHash\":\"forged\"},"
                + "\"auditUnavailable\":true}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(raw);

        var result = auditDelivery(item, DELIVERED, request);

        assertTrue(result.getDeliveryReview().passed());
        assertFalse(result.isAuditUnavailable());
        assertTrue(result.getIssues().isEmpty());
        assertEquals(request.manuscript().hash(), result.getDeliveryReview().manuscriptHash());
        assertEquals(request.contract().planHash(), result.getDeliveryReview().planHash());
        assertEquals(DeliveryReview.Scope.EVENTS, result.getDeliveryReview().scope());
        assertEquals(request.manuscript().hash(), result.getDeliveryReview().checks().get(0).manuscriptHash());
        var call = capturedCalls(1).get(0);
        assertTrue(call.getUserPrompt().contains("计划交付逐项验收"));
        assertTrue(call.getUserPrompt().contains("event:1"));
        assertTrue(call.getUserPrompt().contains("issues 与 deliveryChecks 必须分别显式提供数组"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void deliveryIssueWithEmptyIssuesIsARealConclusionNotEvidenceDowngraded(boolean enforced) {
        var item = deliveryPlan();
        var request = new DeliveryReviewPolicy.Request(DeliveryReviewPolicy.contract(item),
                new ChapterManuscript(1, item.getTitle(), "他在窗下静坐。"), enforced);
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(auditJson(missingDeliveryCheck()));

        var result = auditDelivery(item, request.manuscript().content(), request);

        assertEquals(DeliveryReview.Status.ISSUE, result.getDeliveryReview().status());
        assertEquals(enforced, result.getDeliveryReview().blocksCommit());
        assertTrue(result.getIssues().isEmpty(), "无正文引文的计划缺席不能塞入旧七维并降为 MINOR");
        assertFalse(result.isAuditUnavailable());
        capturedCalls(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"omitted", "empty", "duplicate-target", "unknown-target", "null-check",
            "fabricated-content", "fabricated-plan", "missing-reason", "model-unknown", "unknown-enum", "numeric-enum"})
    void incompleteOrInvalidDeliveryChecksStayUnknownAfterAtMostTwoCalls(String failure) {
        String check = switch (failure) {
            case "empty" -> "";
            case "duplicate-target" -> passCheck() + "," + passCheck();
            case "unknown-target" -> passCheck().replace("event:1", "event:99");
            case "null-check" -> "null";
            case "fabricated-content" -> passCheck().replace(DELIVERED_QUOTE, "他已经把银票交给陌生人");
            case "fabricated-plan" -> passCheck().replace("交付药签", "焚毁银票");
            case "missing-reason" -> passCheck().replace("接收动作已交付", "");
            case "model-unknown" -> passCheck().replace("PASS", "UNKNOWN");
            case "unknown-enum" -> passCheck().replace("PASS", "APPROVED");
            case "numeric-enum" -> passCheck().replace("\"PASS\"", "0");
            default -> passCheck();
        };
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(
                "omitted".equals(failure) ? "{\"issues\":[]}" : auditJson(check));
        var item = deliveryPlan();

        var result = auditDelivery(item, DELIVERED, deliveryRequest(item, DELIVERED));

        assertTrue(result.getDeliveryReview().unknown());
        assertTrue(result.getDeliveryReview().blocksCommit());
        assertFalse(result.isAuditUnavailable(), "完整有效 issues 应在交付协议失败时保全");
        assertFalse(result.getDeliveryReview().diagnostics().isEmpty());
        var calls = capturedCalls(2);
        assertTrue(calls.get(1).getUserPrompt().contains("上次核验未完成"));
        assertTrue(calls.get(1).getUserPrompt().contains(result.getDeliveryReview().diagnostics().get(0)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"duplicate-root", "duplicate-check", "truncated", "trailing-json", "dangling-comma",
            "incomplete-fence", "missing-issues", "null-issues"})
    void strictDeliveryJsonCannotBeRepairedIntoPass(String failure) {
        String valid = auditJson(passCheck());
        String raw = switch (failure) {
            case "duplicate-root" -> valid.replace("\"issues\":[]", "\"issues\":[],\"issues\":[]");
            case "duplicate-check" -> valid.replace("\"verdict\":\"PASS\"", "\"verdict\":\"ISSUE\",\"verdict\":\"PASS\"");
            case "truncated" -> valid.substring(0, valid.length() - 2);
            case "trailing-json" -> valid + "{}";
            case "dangling-comma" -> valid.replace("\"issues\":[]", "\"issues\":[,]");
            case "incomplete-fence" -> "```json\n" + valid;
            case "missing-issues" -> valid.replace("\"issues\":[],", "");
            case "null-issues" -> valid.replace("\"issues\":[]", "\"issues\":null");
            default -> throw new AssertionError(failure);
        };
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(raw);
        var item = deliveryPlan();

        var result = auditDelivery(item, DELIVERED, deliveryRequest(item, DELIVERED));

        assertTrue(result.getDeliveryReview().unknown());
        assertTrue(result.isAuditUnavailable(), "整体协议或首审字段无效不能假装零问题");
        capturedCalls(2);
    }

    @Test
    void deliveryAuditAllowsOnlyCompleteMarkdownFenceAndRetriesWithSpecificDiagnostics() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(
                auditJson(passCheck().replace(DELIVERED_QUOTE, "原文并未出现的药签转手")),
                "```json\n" + auditJson(passCheck()) + "\n```");
        var item = deliveryPlan();

        var result = auditDelivery(item, DELIVERED, deliveryRequest(item, DELIVERED));

        assertTrue(result.getDeliveryReview().passed());
        var calls = capturedCalls(2);
        assertTrue(calls.get(1).getUserPrompt().contains("DELIVERY_CONTENT_EVIDENCE"));
        assertTrue(calls.get(1).getUserPrompt().contains("[event:1]"));
    }

    @Test
    void deliveryAuditPreservesLatestValidIssuesWhenRetryFailsEntirely() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(
                "{\"issues\":[{\"dimension\":\"hook\",\"severity\":\"BLOCKING\","
                        + "\"description\":\"保全问题\",\"evidence\":\"虚构的正文引文\"}],\"deliveryChecks\":[]}")
                .thenThrow(new IllegalStateException("gateway unavailable"));
        var item = deliveryPlan();

        var result = auditDelivery(item, DELIVERED, deliveryRequest(item, DELIVERED));

        assertFalse(result.isAuditUnavailable());
        assertEquals(ChapterIssueEntity.PENDING_FACT_PREFIX + "保全问题", result.getIssues().get(0).getDescription());
        assertEquals("MINOR", result.getIssues().get(0).getSeverity(), "无证据的钩子争议保全为待核实，不阻塞");
        assertTrue(result.getDeliveryReview().unknown());
        capturedCalls(2);
    }

    @Test
    void deliveryAuditTotalGatewayFailureIsUnavailableNotEmptyPass() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenThrow(new IllegalStateException("offline"));
        var item = deliveryPlan();

        var result = auditDelivery(item, DELIVERED, deliveryRequest(item, DELIVERED));

        assertTrue(result.isAuditUnavailable());
        assertTrue(result.getDeliveryReview().unknown());
        capturedCalls(2);
    }

    @Test
    void revisionNeedsCurrentDeliveryPassEvenWhenOldFixedIsTrue() {
        var item = deliveryPlan();
        var oldIssue = ChapterIssueEntity.builder().dimension("plan-delivery").severity("BLOCKING")
                .description("交付药签缺失").build();
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(
                fixJson("[{\"index\":1,\"fixed\":true}]", missingDeliveryCheck()));
        String revised = "他在窗下静坐。";

        var result = service.verifyFixes(storyVO(), item, revised, List.of(oldIssue), null, null, 1,
                null, List.of(), deliveryRequest(item, revised));

        assertFalse(result.degraded(), "有效交付 ISSUE 不是核验降级");
        assertTrue(result.unfixed().isEmpty(), "旧 fixed 索引语义保留，但不能据此代替交付报告");
        assertEquals(DeliveryReview.Status.ISSUE, result.deliveryReview().status());
        assertTrue(result.deliveryReview().blocksCommit());
        String prompt = capturedCalls(1).get(0).getUserPrompt();
        assertTrue(prompt.contains("不能用无证据 fixed=true 作为交付证明"));
        assertTrue(prompt.contains("不得捏造不存在的正文"));
    }

    @Test
    void revisionDeliveryPassAndOrdinaryFixedTrueNeedOnlyOneCall() {
        var item = deliveryPlan();
        var original = new ChapterManuscript(1, item.getTitle(), "他一直攥着药签。");
        var context = new RewriteContext("冻结事实：药签唯一", "只写既定视角", original);
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(
                fixJson("[{\"index\":1,\"fixed\":true}]", passCheck()));

        var result = service.verifyFixes(storyVO(), item, DELIVERED, List.of(blocking(null)), null, null, 1,
                context, List.of(), deliveryRequest(item, DELIVERED));

        assertFalse(result.degraded());
        assertTrue(result.unfixed().isEmpty(), "普通问题 fixed=true 保留无需缺席证据的旧规则");
        assertTrue(result.deliveryReview().passed());
        assertEquals(new ChapterManuscript(1, item.getTitle(), DELIVERED).hash(), result.deliveryReview().manuscriptHash());
        String prompt = capturedCalls(1).get(0).getUserPrompt();
        assertTrue(prompt.contains(original.content()));
        assertTrue(prompt.contains("冻结事实：药签唯一"));
        assertTrue(prompt.contains("只写既定视角"));
    }

    @Test
    void revisionRunsDeliveryWithNoOldBlockingAndRendersScenesWithoutWriterPrompt() {
        var item = deliveryPlan();
        item.setSchemaVersion(2);
        item.setScenes(List.of(new ScenePlan("handover", List.of("他", "执事"), "交付药签", "接收待确认",
                List.of(), "执事接过药签", "交付确认", List.of(), "窗口", "清晨")));
        String sceneCheck = passCheck().replace("\"targetId\":\"event:1\"", "\"targetId\":\"scene:handover\",\"sceneId\":\"handover\"")
                .replace("keyEvents[0]", "outcome").replace("交付药签", "执事接过药签");
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(fixJson("[]", sceneCheck));
        var context = new RewriteContext(null, null, new ChapterManuscript(1, item.getTitle(), "他握着药签。"));

        var result = service.verifyFixes(storyVO(), item, DELIVERED, List.of(), null, null, 1,
                context, List.of(), deliveryRequest(item, DELIVERED));

        assertFalse(result.degraded());
        assertTrue(result.deliveryReview().passed());
        assertEquals(DeliveryReview.Scope.SCENES, result.deliveryReview().scope());
        String prompt = capturedCalls(1).get(0).getUserPrompt();
        assertTrue(prompt.contains("权威场景契约"));
        assertTrue(prompt.contains("id：handover"));
        assertTrue(prompt.contains("最终结果(outcome)：执事接过药签"));
        assertTrue(prompt.contains("修订前版本"));
        assertTrue(prompt.contains("他握着药签。"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-delivery", "old-quote", "duplicate-key", "truncated", "missing-verdict",
            "duplicate-index", "unknown-index", "missing-fixed", "missing-continuity", "invented-conflict"})
    void revisionProtocolOrEvidenceFailuresRetryAndStayDegradedUnknown(String failure) {
        String raw = fixJson("[{\"index\":1,\"fixed\":true}]", passCheck());
        raw = switch (failure) {
            case "missing-delivery" -> "{\"verdicts\":[{\"index\":1,\"fixed\":true}],\"continuityChecked\":true,\"introducedConflicts\":[]}";
            case "old-quote" -> raw.replace(DELIVERED_QUOTE, "修订前药签仍在他的手里");
            case "duplicate-key" -> raw.replace("\"fixed\":true", "\"fixed\":false,\"fixed\":true");
            case "truncated" -> raw.substring(0, raw.length() - 2);
            case "missing-verdict" -> raw.replace("[{\"index\":1,\"fixed\":true}]", "[]");
            case "duplicate-index" -> raw.replace("[{\"index\":1,\"fixed\":true}]",
                    "[{\"index\":1,\"fixed\":true},{\"index\":1,\"fixed\":true}]");
            case "unknown-index" -> raw.replace("\"index\":1", "\"index\":2");
            case "missing-fixed" -> raw.replace(",\"fixed\":true", "");
            case "missing-continuity" -> raw.replace("\"continuityChecked\":true,", "");
            case "invented-conflict" -> raw.replace("\"introducedConflicts\":[]",
                    "\"introducedConflicts\":[{\"description\":\"凭空出现\",\"evidence\":\"原文不存在的银票\"}]");
            default -> throw new AssertionError(failure);
        };
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(raw);
        var item = deliveryPlan();
        var issue = blocking(null);
        var context = new RewriteContext(null, null,
                new ChapterManuscript(1, item.getTitle(), "修订前药签仍在他的手里。"));

        var result = service.verifyFixes(storyVO(), item, DELIVERED, List.of(issue), null, null, 1,
                context, List.of(), deliveryRequest(item, DELIVERED));

        assertTrue(result.degraded());
        assertEquals(List.of(issue), result.unfixed());
        assertTrue(result.deliveryReview().unknown());
        assertTrue(capturedCalls(2).get(1).getUserPrompt().contains("上次核验未完成"));
    }

    @Test
    void revisionKeepsPlanIntegrityIndicesAndNewContinuityChecksAlongsideDelivery() {
        String conflict = "他又从袖中取出已经交走的药签";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(
                fixJson("[{\"index\":1,\"fixed\":true},{\"index\":2,\"fixed\":false}]", passCheck())
                        .replace("\"introducedConflicts\":[]", "\"introducedConflicts\":[{\"description\":\"药签重复出现\","
                                + "\"factEvidence\":\"他把药签交给执事\",\"evidence\":\"" + conflict + "\"}]"));
        var item = deliveryPlan();
        String revised = DELIVERED + conflict + "。";

        var result = service.verifyFixes(storyVO(), item, revised, List.of(blocking(null)), "他把药签交给执事。", null, 1,
                null, List.of("保留来访登记"), deliveryRequest(item, revised));

        assertFalse(result.degraded());
        assertTrue(result.deliveryReview().passed());
        assertEquals(2, result.unfixed().size());
        assertEquals(ChapterAuditService.PLAN_INTEGRITY_DIMENSION, result.unfixed().get(0).getDimension());
        assertEquals("continuity", result.unfixed().get(1).getDimension());
        assertEquals("BLOCKING", result.unfixed().get(1).getSeverity());
        assertTrue(capturedCalls(1).get(0).getUserPrompt().contains("2. 【plan-integrity】"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"content", "plan", "chapter"})
    void mismatchedDeliveryRequestIsUnknownWithoutAnyModelCall(String mismatch) {
        var item = deliveryPlan();
        var request = deliveryRequest(item, DELIVERED);
        String content = DELIVERED;
        int chapterNo = 1;
        if ("content".equals(mismatch)) content = "完全不同的修订稿。";
        if ("plan".equals(mismatch)) item.setKeyEvents(List.of("保留药签，不交出"));
        if ("chapter".equals(mismatch)) chapterNo = 2;

        var audit = service.audit(storyVO(), item, content, null, null, null, chapterNo, null, request);
        var revision = service.verifyFixes(storyVO(), item, content, List.of(), null, null, chapterNo,
                null, List.of(), request);

        assertTrue(audit.isAuditUnavailable());
        assertTrue(audit.getDeliveryReview().unknown());
        assertTrue(revision.degraded());
        assertTrue(revision.deliveryReview().unknown());
        verifyNoInteractions(llmGateway);
    }

    @ParameterizedTest
    @ValueSource(strings = {"A", "B"})
    void deliveryPromptKeepsStrictMissingProcessBoundaryOutsideSevenDimensionAudit(String variant) {
        System.setProperty(AuditPromptVariant.SYSTEM_PROPERTY, variant);
        try {
            var item = deliveryPlan();
            String on = service.buildPrompt(item, DELIVERED, null, null, null, 1, null, deliveryRequest(item, DELIVERED));
            String off = service.buildPrompt(item, DELIVERED, null, null, null, 1, null);
            assertTrue(on.contains("严格验收清单已覆盖的同一交付缺失只填 deliveryChecks"));
            assertTrue(on.contains("清单未覆盖的明确结尾落点仍由 hook 核对"));
            assertTrue(off.contains("有据的必要交付缺失在七维 issues 中报告"));
            assertTrue(off.contains("已用简写、讲述、静场、心理或等效描写交付的"));
            for (String prompt : List.of(on, off)) {
                assertTrue(prompt.contains("节奏或结尾与计划不同本身不构成 BLOCKING"));
                assertFalse(prompt.contains("钩子有呼应但力度偏弱 = MINOR，完全未触及或冲突 = BLOCKING"));
            }
            assertFalse(off.contains("deliveryChecks"), "OFF 不暗中请求新核验清单");
        } finally {
            System.clearProperty(AuditPromptVariant.SYSTEM_PROPERTY);
        }
    }

    @Test
    void offVerificationRetainsEmptyFastPathMissingIndexAndFixedWithoutEvidenceRules() {
        var empty = service.verifyFixes(storyVO(), planItem(), "正文", List.of(), null, null, 1);
        assertTrue(empty.unfixed().isEmpty());
        assertFalse(empty.degraded());
        assertNull(empty.deliveryReview());
        verifyNoInteractions(llmGateway);
        when(llmGateway.complete(any(), any(LlmCall.class)))
                .thenReturn("{\"verdicts\":[{\"index\":1,\"fixed\":true}]}");
        var first = blocking(null);
        var second = blocking("缺少条目");

        var result = service.verifyFixes(storyVO(), planItem(), "正文", List.of(first, second), null, null, 1);

        assertFalse(result.degraded());
        assertEquals(List.of(second), result.unfixed());
        assertNull(result.deliveryReview());
        assertFalse(capturedCalls(1).get(0).getUserPrompt().contains("deliveryChecks"));
        assertEquals(List.of(first), new ChapterAuditService.FixVerification(List.of(first), true).unfixed());
        assertFalse(ChapterAuditService.FixVerification.verified(List.of()).degraded());
    }

    @ParameterizedTest
    @ValueSource(strings = {"audit-on", "audit-off", "fix-on", "fix-off"})
    void localRejectionIsNeverRetriedOrConvertedToUnknown(String entry) {
        var rejection = new LlmLocalRejectionException("local limit");
        when(llmGateway.complete(any(), any(LlmCall.class))).thenThrow(new IllegalStateException("wrapped", rejection));
        var item = deliveryPlan();
        var request = entry.endsWith("on") ? deliveryRequest(item, DELIVERED) : null;

        LlmLocalRejectionException thrown = assertThrows(LlmLocalRejectionException.class, () -> {
            if (entry.startsWith("audit")) auditDelivery(item, DELIVERED, request);
            else service.verifyFixes(storyVO(), item, DELIVERED, List.of(blocking(null)), null, null, 1,
                    null, List.of(), request);
        });

        assertSame(rejection, thrown);
        capturedCalls(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"audit-before", "audit-after", "audit-catch", "fix-before", "fix-after", "fix-catch"})
    void requestCancellationPropagatesBeforeAfterAndDuringFailure(String phase) {
        var cancelled = new AtomicBoolean(phase.endsWith("before"));
        var signal = new CancellationException("cancel request");
        var item = deliveryPlan();
        var request = new DeliveryReviewPolicy.Request(DeliveryReviewPolicy.contract(item),
                new ChapterManuscript(1, item.getTitle(), DELIVERED), true, () -> {
                    if (cancelled.get()) throw signal;
                });
        when(llmGateway.complete(any(), any(LlmCall.class))).thenAnswer(invocation -> {
            cancelled.set(true);
            if (phase.endsWith("catch")) throw new IllegalStateException("gateway failure");
            return phase.startsWith("audit") ? auditJson(passCheck()) : fixJson("[]", passCheck());
        });

        var thrown = assertThrows(CancellationException.class, () -> {
            if (phase.startsWith("audit")) auditDelivery(item, DELIVERED, request);
            else service.verifyFixes(storyVO(), item, DELIVERED, List.of(), null, null, 1, null, List.of(), request);
        });

        assertSame(signal, thrown);
        capturedCalls(phase.endsWith("before") ? 0 : 1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void budgetSignalAfterModelCallIsNotSwallowedByProtocolCatch(boolean audit) {
        var exhausted = new AtomicBoolean();
        var signal = new AppException("budget", "预算熔断");
        var item = deliveryPlan();
        var request = new DeliveryReviewPolicy.Request(DeliveryReviewPolicy.contract(item),
                new ChapterManuscript(1, item.getTitle(), DELIVERED), true, () -> {
                    if (exhausted.getAndSet(false)) throw signal;
                });
        when(llmGateway.complete(any(), any(LlmCall.class))).thenAnswer(invocation -> {
            exhausted.set(true);
            return audit ? auditJson(passCheck()) : fixJson("[]", passCheck());
        });

        var thrown = assertThrows(AppException.class, () -> {
            if (audit) auditDelivery(item, DELIVERED, request);
            else service.verifyFixes(storyVO(), item, DELIVERED, List.of(), null, null, 1, null, List.of(), request);
        });

        assertSame(signal, thrown, "一次性预算回调也必须传播，不能再次检查后吞掉");
        capturedCalls(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"A", "B"})
    void legacyAndDeliveryAuditShareActualSpeechAndOriginalVerificationReviewWithoutMoralRewrite(String variant) {
        System.setProperty(AuditPromptVariant.SYSTEM_PROPERTY, variant);
        try {
            var item = deliveryPlan();
            String off = service.buildPrompt(item, "他说出了暗号，后来却说自己守口如瓶。", null, null, null, 1, null);
            String on = service.buildPrompt(item, DELIVERED, null, null, null, 1, null, deliveryRequest(item, DELIVERED));
            for (String prompt : List.of(off, on)) {
                for (String required : List.of("事后自述不能撤销已经发生的发言", "不能把失言当作从未说过",
                        "有情节支撑的失言和明确改变策略可保留", "谎言或自欺", "说话者、接收者、被透露事项和先后关系",
                        "不按通用道德把人物改成诚实、善良或永不失误", "查出对手的问题不能代替证明主角达标",
                        "allowedAlternative 缺席不授权新增替代规则")) {
                    assertTrue(prompt.contains(required), required);
                }
            }
            assertFalse(off.contains("deliveryChecks"));
            assertTrue(on.contains("deliveryChecks"));
        } finally {
            System.clearProperty(AuditPromptVariant.SYSTEM_PROPERTY);
        }
    }

    @Test
    void actualDisclosureVersusNarrativeDenialUsesPairedCurrentBodyQuotesNotInventedSpeech() {
        String speech = "她对林岚说，暗号是青灯。";
        String denial = "她直到离开也未向林岚说出暗号。";
        String response = """
                {"issues":[{"dimension":"continuity","severity":"BLOCKING",
                 "evidence":"她直到离开也未向林岚说出暗号。","factEvidence":"她对林岚说，暗号是青灯。",
                 "description":"把已经发生的透露抹回未透露","suggestion":"保留失言，纠正事后客观陈述"}]}
                """;
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(response, response.replace(speech, "她当场透露了密令。"));
        var supported = service.audit(storyVO(), planItem(), speech + denial, null, null, null, 1);
        var invented = service.audit(storyVO(), planItem(), speech + denial, null, null, null, 1);
        assertEquals("BLOCKING", supported.getIssues().get(0).getSeverity());
        assertEquals("MINOR", invented.getIssues().get(0).getSeverity());
        assertTrue(invented.getIssues().get(0).getDescription().startsWith(ChapterIssueEntity.PENDING_FACT_PREFIX));
    }

    @Test
    void supportedSlipChangedStrategyAndCharactersFalseSelfReportRemainAllowed() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("{\"issues\":[]}");
        for (String body : List.of("她一时口误说出暗号，立即改口，知道林岚已听见。",
                "她决定不再隐瞒，把暗号告诉林岚。", "她已经告诉林岚暗号，却骗同伴说自己从未开口。")) {
            assertTrue(service.audit(storyVO(), planItem(), body, null, null, null, 1).getIssues().isEmpty());
        }
        for (LlmCall call : capturedCalls(3)) {
            assertTrue(call.getUserPrompt().contains("人物对自己的否认可以是谎言或自欺"));
            assertTrue(call.getUserPrompt().contains("有情节支撑的失言和明确改变策略可保留"));
        }
    }

    @Test
    void revisionDisclosureReviewPreservesSlipAndRejectsNewObjectiveDenialAgainstOriginal() {
        String original = "她对林岚说，暗号是青灯。";
        String revised = "她对林岚说，暗号是青灯。她始终未向林岚说出暗号。";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"verdicts":[{"index":1,"fixed":true}],"continuityChecked":true,"introducedConflicts":[
                 {"evidence":"她始终未向林岚说出暗号。","factEvidence":"她对林岚说，暗号是青灯。",
                  "description":"新增客观叙述否认已透露的暗号"}]}
                """);
        var context = new RewriteContext(null, null, new ChapterManuscript(1, "标题", original));
        var result = service.verifyFixes(storyVO(), planItem(), revised, List.of(blocking(null)), null, null, 1, context);
        assertFalse(result.degraded());
        assertTrue(result.introducedFactConflict());
        assertEquals("BLOCKING", result.unfixed().get(0).getSeverity());
        String prompt = capturedCalls(1).get(0).getUserPrompt();
        assertTrue(prompt.contains("不能把失言当作从未说过"));
        assertTrue(prompt.contains("有情节支撑的失言和明确改变策略可保留"));
        assertTrue(prompt.contains("仅按此次待复核条目与修订影响范围核验"));
    }

    @Test
    void auditConsumesVerificationTargetsAndPreservesTheirMissingDeliveryOutsideSevenDimensionDowngrade() {
        var item = deliveryPlan();
        item.setSchemaVersion(2);
        var obligation = new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality.VerificationObligation(
                "执事", "林岚", "药材成色", "与样品同等成色", "决定通行资格", null);
        item.setScenes(List.of(new ScenePlan("exam", List.of("执事", "林岚", "对手"), "验药", "成色待查", null,
                "决定通行资格", "核验", null, null, null,
                new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality(null, null, null, null, List.of(obligation)))));
        String body = "执事只验出对手掺假，让林岚继续等待。";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"issues":[],"deliveryChecks":[
                 {"targetId":"scene:exam","sceneId":"exam","verdict":"PASS","planField":"outcome",
                  "planEvidence":"决定通行资格","evidence":"让林岚继续等待","reason":"本场暂缓通行决定"},
                 {"targetId":"scene:exam/verification:1","sceneId":"exam","verdict":"ISSUE",
                  "planField":"causality.verificationObligations[0].criterion","planEvidence":"与样品同等成色",
                  "reason":"核对全文，仅检查对手，未按标准检查林岚的药材成色","repair":"补原主体核验，不新增免验规则",
                  "failureType":"MISSING_DELIVERY"}]}
                """);
        var result = auditDelivery(item, body, deliveryRequest(item, body));
        assertTrue(result.getIssues().isEmpty());
        assertEquals(DeliveryReview.Status.ISSUE, result.getDeliveryReview().status());
        assertTrue(result.getDeliveryReview().blocksCommit());
        assertEquals(2, result.getDeliveryReview().checks().size());
        assertEquals(1, DeliveryReviewPolicy.blockingIssues(result.getDeliveryReview()).size());
        assertTrue(capturedCalls(1).get(0).getUserPrompt().contains("scene:exam/verification:1"));
    }

    @Test
    void deliveryAndMechanismChecksShareEachCallAndBindEvidenceToTheReviewedBody() {
        var item = deliveryPlan();
        String quote = "她贴着石壁听了片刻，循着空洞的回音找到了出口";
        String body = DELIVERED + quote + "。";
        var evidence = new AuditEvidence(List.of(), null, List.of(), null, null, List.of(), List.of(), "回声寻路");
        String usage = ",\"mechanismUsage\":{\"status\":\"USED\",\"evidence\":\"" + quote + "\"}}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(
                "{\"issues\":[],\"deliveryChecks\":[" + passCheck() + "]" + usage,
                "{\"verdicts\":[],\"deliveryChecks\":[" + passCheck() + "]" + usage,
                "{\"verdicts\":[],\"deliveryChecks\":[" + passCheck() + "]" + usage);

        var audit = service.auditWithEvidence(storyVO(), item, body, null, null, null, 1,
                null, deliveryRequest(item, body), evidence);
        var validRevision = service.verifyFixes(storyVO(), item, body, List.of(), null, null, 1,
                null, List.of(), deliveryRequest(item, body), evidence);
        var revised = service.verifyFixes(storyVO(), item, DELIVERED, List.of(), null, null, 1,
                null, List.of(), deliveryRequest(item, DELIVERED), evidence);

        assertEquals(DeliveryReview.Status.PASS, audit.getDeliveryReview().status());
        assertEquals(MechanismUsageReview.Status.USED, audit.getMechanismUsage());
        assertEquals(quote, audit.getMechanismUsageEvidence());
        assertEquals(MechanismUsageReview.Status.USED, validRevision.mechanismUsage());
        assertEquals(quote, validRevision.mechanismUsageEvidence());
        assertEquals(DeliveryReview.Status.PASS, revised.deliveryReview().status());
        assertEquals(MechanismUsageReview.Status.UNKNOWN, revised.mechanismUsage());
        assertNull(revised.mechanismUsageEvidence());
        var calls = capturedCalls(3);
        assertTrue(calls.get(0).getUserPrompt().contains("读完【本章正文】"));
        assertTrue(calls.get(1).getUserPrompt().contains("读完【修订稿】"));
    }

    private static final String DELIVERED_QUOTE = "执事接过药签，核对编号后收进匣子";
    private static final String DELIVERED = "他递出药签。" + DELIVERED_QUOTE + "。";

    private ChapterPlanItemEntity deliveryPlan() {
        var item = planItem();
        item.setKeyEvents(List.of("交付药签"));
        return item;
    }

    private DeliveryReviewPolicy.Request deliveryRequest(ChapterPlanItemEntity item, String content) {
        return new DeliveryReviewPolicy.Request(DeliveryReviewPolicy.contract(item),
                new ChapterManuscript(1, item.getTitle(), content), true);
    }

    private AuditResultEntity auditDelivery(ChapterPlanItemEntity item, String content, DeliveryReviewPolicy.Request request) {
        return service.audit(storyVO(), item, content, null, null, null, 1, null, request);
    }

    private String passCheck() {
        return "{\"targetId\":\"event:1\",\"verdict\":\"PASS\",\"planField\":\"keyEvents[0]\","
                + "\"planEvidence\":\"交付药签\",\"evidence\":\"" + DELIVERED_QUOTE + "\",\"reason\":\"接收动作已交付\"}";
    }

    private String missingDeliveryCheck() {
        return "{\"targetId\":\"event:1\",\"verdict\":\"ISSUE\",\"planField\":\"keyEvents[0]\","
                + "\"planEvidence\":\"交付药签\",\"reason\":\"核对全文，未发生计划要求的药签交付\","
                + "\"repair\":\"补足该交付\",\"failureType\":\"MISSING_DELIVERY\"}";
    }

    private String auditJson(String checks) {
        return "{\"issues\":[],\"deliveryChecks\":[" + checks + "]}";
    }

    private String fixJson(String verdicts, String checks) {
        return "{\"verdicts\":" + verdicts + ",\"continuityChecked\":true,\"introducedConflicts\":[],"
                + "\"deliveryChecks\":[" + checks + "]}";
    }

    private List<LlmCall> capturedCalls(int expected) {
        var captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway, times(expected)).complete(any(), captor.capture());
        return captor.getAllValues();
    }

    private static final String CONTENT = "洛恩抬起头，\n“魔力的空的。”老执事收回了手。\n  他退回阴影里，警戒符在高塔上转黑。";

    private ChapterIssueEntity blocking(String evidence) {
        return ChapterIssueEntity.builder()
                .dimension("aesthetic")
                .severity("BLOCKING")
                .evidence(evidence)
                .build();
    }

    private AuditResultEntity result(ChapterIssueEntity... issues) {
        return AuditResultEntity.builder()
                .issues(new ArrayList<>(List.of(issues)))
                .build();
    }

    private StoryVO storyVO() {
        return new StoryVO();
    }

    @Test
    void auditPromptIncludesActionFeasibilityAndHolderCheck() {
        String prompt = service.buildPrompt(planItem(), "正文内容", null, null, null, 1, null);
        assertTrue(prompt.contains("动作可行性与持有人核对"));
        assertTrue(prompt.contains("谁使什么、以何种方式、到哪里"));
        assertTrue(prompt.contains("跨楼层/跨房间物理隔离"));
        assertTrue(prompt.contains("无人介绍却直呼陌生人姓名"));
    }

    @Test
    void compactWriterReference_stripsReferenceTailAndBoundsLength() {
        String core = "核心任务上下文：护送药签至北门。";
        String withSuffix = core + "\n\n==== 交付与事实约束优先；技法、风格和参考资料按场景取用，不新增剧情任务或数量配额 ====\n【ref-guide】\n很长的参考教材";
        assertEquals(core, ChapterAuditService.compactWriterReference(withSuffix));

        String withPrefix = "==== 交付与事实约束优先；技法、风格和参考资料按场景取用，不新增剧情任务或数量配额 ====\n【anti-ai】\n静态规则\n\n类型：玄幻。格调：正剧。\n\n" + core;
        String compactedPrefix = ChapterAuditService.compactWriterReference(withPrefix);
        assertTrue(compactedPrefix.contains(core));
        assertFalse(compactedPrefix.contains("静态规则"));

        String huge = "核心行\n".repeat(1600);
        String bounded = ChapterAuditService.compactWriterReference(huge);
        assertTrue(bounded.contains("[冻结写作依据已按预算裁剪]"));
        assertTrue(bounded.length() <= 6050);
    }

    @Test
    void renderCompactBeforeVersion_foldsUnchangedParagraphsOnLongTextAndKeepsShortText() {
        String shortText = "短稿两句，不超过阈值。";
        assertEquals(shortText, ChapterAuditService.renderCompactBeforeVersion(shortText, "改后短稿"));

        String unchanged1 = "清晨山风吹过青石台阶，苏尘把药篮背上肩头，沿着湿滑的石径一步步朝北屋走去，沿途只见几盏长明灯微微晃动。".repeat(10);
        String changed = "原本写错的一句：他在第2章见过这张字条。";
        String unchanged2 = "药园门口的旧铜铃忽然响了三下，执事掀帘走出，目光扫过人群后把登记簿摊在青木案台上。".repeat(10);
        String before = unchanged1 + "\n\n" + changed + "\n\n" + unchanged2;
        String revised = unchanged1 + "\n\n" + "修改后的正确描述：他早已记下字条纹路。" + "\n\n" + unchanged2;

        String compacted = ChapterAuditService.renderCompactBeforeVersion(before, revised);
        assertTrue(compacted.contains(changed), "改动段必须完整保留原文");
        assertTrue(compacted.contains("[未改动段落共 1 段"), "未改动长段应折叠");
        assertTrue(compacted.length() < before.length() / 2);
    }

    @Test
    void verifyFixesInternal_rejectsTruncatedJsonAndIncludesRetryDiagnostic() {
        when(llmGateway.complete(any(), any(LlmCall.class)))
                .thenReturn("{\"verdicts\":[{\"index\":1,\"fixed\":true",
                        "{\"verdicts\":[{\"index\":1,\"fixed\":true}],\"continuityChecked\":true,\"introducedConflicts\":[]}");
        var item = planItem();
        var ctx = new RewriteContext(null, null, new ChapterManuscript(1, item.getTitle(), "原稿"));

        var verification = service.verifyFixes(storyVO(), item, "修订稿", List.of(blocking("原证据")),
                null, null, 1, ctx);

        assertFalse(verification.degraded());
        assertTrue(verification.unfixed().isEmpty());
        assertTrue(capturedCalls(2).get(1).getUserPrompt().contains("上次核验未完成"));
    }

    @Test
    void renderCompactBeforeVersion_handlesSingleNewlineDupDeletionAndReordering() {
        String pA = "清晨雾色漫过石阶，苏尘把药篮放上石台，推开北屋木门看着屋内灯影。".repeat(15);
        String pB = "执事站在廊檐底下清点竹签，脸色冷峻却并未立即开口喝止门外的人。".repeat(15);
        String target = "苏尘抬头看了一眼悬在梁上的旧铁牌，想起师父临走前的叮嘱。";

        // 单换行分段局部修订：不得将中段 target 误折叠或省略
        String singleLineBefore = pA + "\n" + target + "\n" + pB;
        String singleLineRevised = pA + "\n" + "苏尘低下头摩挲袖口布纹，没有说话。" + "\n" + pB;
        String singleCompacted = ChapterAuditService.renderCompactBeforeVersion(singleLineBefore, singleLineRevised);
        assertTrue(singleCompacted.contains(target), "单换行局部修订必须完整保留改动原句");
        assertTrue(singleCompacted.contains("[未改动段落共 1 段"), "未改单换行段落应按段折叠");

        // 删除重复段落：不得因无序 Set 判等而宣称与下方修订稿完全一致
        String dupBefore = pA + "\n\n" + pA + "\n\n" + pB;
        String dupAfter = pA + "\n\n" + pB;
        String dupCompacted = ChapterAuditService.renderCompactBeforeVersion(dupBefore, dupAfter);
        assertTrue(dupCompacted.contains(pA), "删除重复段时必须保留被删除的原段落");

        // 段落调序：不得因无序 Set 全部命中而误报完全一致
        String reorderBefore = pA + "\n\n" + pB + "\n\n" + pA;
        String reorderAfter = pB + "\n\n" + pA;
        String reorderCompacted = ChapterAuditService.renderCompactBeforeVersion(reorderBefore, reorderAfter);
        assertFalse(reorderCompacted.startsWith("[未改动段落共 3 段"), "段落调序不得伪报全一致");
    }

    @Test
    void verifyFixesInternal_rejectsDuplicateKeysAndTrailingGarbage() {
        when(llmGateway.complete(any(), any(LlmCall.class)))
                .thenReturn("{\"verdicts\":[{\"index\":1,\"fixed\":false,\"fixed\":true}],\"continuityChecked\":true,\"introducedConflicts\":[]}",
                        "{\"verdicts\":[{\"index\":1,\"fixed\":true}],\"continuityChecked\":true,\"introducedConflicts\":[]} {\"extra\":1}");
        var item = planItem();
        var ctx = new RewriteContext(null, null, new ChapterManuscript(1, item.getTitle(), "原稿"));

        var verification = service.verifyFixes(storyVO(), item, "修订稿", List.of(blocking("原证据")),
                null, null, 1, ctx);

        assertTrue(verification.degraded(), "重复键与尾随垃圾 token 均不得放行");
    }

    @Test
    void buildPrompt_variantBAndSeverityStandardsCoverArithmeticAndReturnContinuity() {
        String aPrompt = service.buildPrompt(planItem(), "正文", null, null, null, 2, null);
        assertTrue(aPrompt.contains("正文内部给出完整算式的金额合计、单价计算或找零差额自相矛盾"), aPrompt);
        assertTrue(aPrompt.contains("前场已明确外出未交代何时返回却直接现身室内原处"), aPrompt);

        System.setProperty(AuditPromptVariant.SYSTEM_PROPERTY, "B");
        try {
            String bPrompt = service.buildPrompt(planItem(), "正文", null, null, null, 2, null);
            assertTrue(bPrompt.contains("价格/数量加减与找零算术"), bPrompt);
            assertTrue(bPrompt.contains("前场已明确外出的人物未交代归来直接现身原处"), bPrompt);
        } finally {
            System.clearProperty(AuditPromptVariant.SYSTEM_PROPERTY);
        }
    }

    @Test
    void mechanismPromptExposesMechanismUsageSchemaWhenDueAndRejectsWeakOrArrayEvidence() {
        var item = deliveryPlan();
        String body = DELIVERED + "她贴着石壁听了片刻，循着空洞的回音找到了出口。";
        var evidence = new AuditEvidence(List.of(), null, List.of(), null, null, List.of(), List.of(), "回声寻路");

        // 1. 到期核验时首审与复审 JSON Schema 均须包含 mechanismUsage（OFF 与 ON 两模式）
        String auditLegacy = service.buildPrompt(item, body, null, null, null, 1, null, null, evidence);
        String auditDelivery = service.buildPrompt(item, body, null, null, null, 1, null, deliveryRequest(item, body), evidence);
        String verifyLegacy = service.buildFixVerifyPrompt(List.of(), body, null, item, null, null, evidence);
        String verifyDelivery = service.buildFixVerifyPrompt(List.of(), body, null, item, null, deliveryRequest(item, body), evidence);
        for (String prompt : List.of(auditLegacy, auditDelivery, verifyLegacy, verifyDelivery)) {
            assertTrue(prompt.contains("\"mechanismUsage\""), "到期核验 Schema 必须允许输出 mechanismUsage: " + prompt);
            assertTrue(prompt.contains("\"evidence\"") && prompt.contains("\"reason\""), prompt);
            assertTrue(prompt.contains("连续原文（≤40字）；不得改写或拼接"), prompt);
        }

        // 未到期时不注入 mechanismUsage
        String ordinary = service.buildPrompt(item, body, null, null, null, 1, null, null, AuditEvidence.legacy(null, null));
        assertFalse(ordinary.contains("mechanismUsage"));

        // 2. 单字、仅点名、拼接或超长引文，以及 MISSING 配合数组引文均不得过检或触发返工。
        String tooLong = "她在矿井分辨回声的来源".repeat(4);
        String evidenceBody = "她翻到旧书里写着回声寻路的一页，的字模糊不清。"
                + "她贴着石壁辨明回声，喝住了想前进的同伴，领人绕到了安全出口。" + tooLong;
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(
                "{\"issues\":[],\"mechanismUsage\":{\"status\":\"USED\",\"evidence\":\"的\"}}",
                "{\"issues\":[],\"mechanismUsage\":{\"status\":\"USED\",\"evidence\":\"旧书里写着回声寻路的一页\"}}",
                "{\"issues\":[],\"mechanismUsage\":{\"status\":\"USED\",\"evidence\":\"她贴着石壁辨明回声…领人绕到了安全出口\"}}",
                "{\"issues\":[],\"mechanismUsage\":{\"status\":\"USED\",\"evidence\":\"" + tooLong + "\"}}",
                "{\"issues\":[],\"mechanismUsage\":{\"status\":\"MISSING\",\"evidence\":[\"某条引文\"],\"reason\":\"未用\"}}",
                "{\"issues\":[],\"mechanismUsage\":{\"status\":\"MISSING\",\"evidence\":[],\"reason\":\"未用\"}}");

        for (int i = 0; i < 6; i++) {
            var res = service.auditWithEvidence(storyVO(), item, evidenceBody, null, null, null, 1, null, null, evidence);
            assertEquals(MechanismUsageReview.Status.UNKNOWN, res.getMechanismUsage());
            assertNull(res.getMechanismUsageEvidence());
        }
    }

    @Test
    void auditAndVerifyPromptsIncludeDeclaredTimeAdvanceAndPermissiveTimelineRule() {
        ChapterPlanItemEntity item = planItem();
        item.setTimeAdvance("次日清晨");
        var evidence = new AuditEvidence(List.of(), "【时序锚】第2章结束于：前一天夜里。", List.of(), null, null, List.of());
        String auditPrompt = service.buildPrompt(item, "次日一早她出门采购。", null, null, null, 3,
                null, null, evidence);
        assertTrue(auditPrompt.contains("时间推进：次日清晨"));
        assertTrue(auditPrompt.contains("若【本章计划】声明了「时间推进」"));

        String verifyPrompt = service.buildFixVerifyPrompt(List.of(), "次日一早她出门采购。", null, item, null, null,
                AuditEvidence.legacy(null, null));
        assertTrue(verifyPrompt.contains("时间推进：次日清晨"));
    }

    @Test
    void verifyEvidence_keepsSameSentenceArithmeticSelfContradictionAsBlocking() {
        String body = "柜台上的账本写着，这笔货一共一万块，先付了一万八，还剩三千未结。";
        ChapterIssueEntity arithmetic = ChapterIssueEntity.builder()
                .dimension("consistency")
                .severity("BLOCKING")
                .evidence("一共一万块，先付了一万八，还剩三千未结")
                .factEvidence("一共一万块，先付了一万八，还剩三千未结")
                .description("同句金额算术自相矛盾：总价一万却先付一万八又剩三千")
                .build();
        AuditResultEntity result = new AuditResultEntity();
        result.setIssues(List.of(arithmetic));

        service.verifyEvidence(result, body, AuditEvidence.legacy(null, null), planItem(), 2, null);

        assertEquals(1, result.getIssues().size());
        assertEquals("BLOCKING", result.getIssues().get(0).getSeverity());
    }

    @Test
    void verifyEvidence_keepsEmptyBodySceneDeliveryGapWhenCitingV2SceneOutcome() {
        var scene = new ScenePlan("ch-2-scene-2", List.of("陈老板"), "核算周转资金", "供货商催款",
                List.of(), "陈老板拍板先垫付五千货款并签下借据", "交易落定", List.of(), "柜台", null, null);
        ChapterPlanItemEntity item = ChapterPlanItemEntity.builder()
                .chapterNo(2).title("筹款").goal("谈妥货款")
                .scenes(List.of(scene))
                .endingHook("门外响起三声敲门声")
                .build();
        ChapterIssueEntity omitted = ChapterIssueEntity.builder()
                .dimension("pacing")
                .severity("BLOCKING")
                .planEvidence("陈老板拍板先垫付五千货款")
                .evidence("")
                .description("整场漏写：第2场签约垫款情节完全缺失未交付")
                .build();
        AuditResultEntity result = new AuditResultEntity();
        result.setIssues(List.of(omitted));

        service.verifyEvidence(result, "她独自在家收拾了一整夜旧书。",
                AuditEvidence.legacy(null, null), item, 2, null);

        assertEquals(1, result.getIssues().size());
        assertEquals("BLOCKING", result.getIssues().get(0).getSeverity());
    }

    @Test
    void verifyFixes_ignoresNoisyIntroducedConflictWithoutDegradingWhileKeepingSupportedConflict() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"verdicts":[{"index":1,"fixed":true}],
                 "continuityChecked":true,
                 "introducedConflicts":[
                   {"description":"无效幻觉冲突","evidence":"原文根本不存在的翡翠簪子"},
                   {"description":"已交出的药签重现","evidence":"他从袖里取出药签","factEvidence":"他把药签交给执事"}
                 ]}
                """);
        var context = new RewriteContext(null, null, new ChapterManuscript(1, "标题", "他把药签交给执事。"));

        var result = service.verifyFixes(storyVO(), planItem(), "他从袖里取出药签。", List.of(blocking(null)),
                null, null, 1, context);

        assertFalse(result.degraded(), "单条噪音不应导致整轮复核降级");
        assertTrue(result.introducedFactConflict());
        assertEquals(1, result.unfixed().size());
        assertEquals("已交出的药签重现", result.unfixed().get(0).getDescription());
    }

    @Test
    void verifyEvidence_deduplicatesCoveredObserveDeliveryButPreservesOffAndEnforcesRealArithmeticOnly() {
        var plan = deliveryPlan();
        var verdict = new cn.novel.yonren.domain.novel.model.valobj.plan.CausalVerdict(
                null, cn.novel.yonren.domain.novel.model.valobj.plan.CausalVerdict.Status.ISSUE,
                "", null, "未交付", "补足",
                cn.novel.yonren.domain.novel.model.valobj.plan.CausalVerdict.FailureType.MISSING_DELIVERY,
                null, null, null, null, "event:1", "keyEvents[0]", "交付药签");
        var observeReview = new DeliveryReview(DeliveryReview.Status.ISSUE, false, DeliveryReview.Scope.EVENTS,
                "mh", "ph", List.of(verdict), List.of());

        ChapterIssueEntity pacingDuplicate = ChapterIssueEntity.builder()
                .dimension("pacing").severity("BLOCKING").planEvidence("交付药签")
                .evidence("").description("计划交付缺失：未发生药签交付").build();
        AuditResultEntity observeResult = new AuditResultEntity();
        observeResult.setIssues(List.of(pacingDuplicate));
        service.verifyEvidence(observeResult, "正文无药签。", AuditEvidence.legacy(null, null), plan, 1, observeReview);
        assertTrue(observeResult.getIssues().isEmpty(), "OBSERVE 模式同引文已有非 UNKNOWN 交付结论时，七维 pacing/BLOCKING 必须去重");

        AuditResultEntity offResult = new AuditResultEntity();
        offResult.setIssues(List.of(ChapterIssueEntity.builder()
                .dimension("pacing").severity("BLOCKING").planEvidence("交付药签")
                .evidence("").description("计划交付缺失：未发生药签交付").build()));
        service.verifyEvidence(offResult, "正文无药签。", AuditEvidence.legacy(null, null), plan, 1, DeliveryReview.notChecked());
        assertEquals(1, offResult.getIssues().size(), "OFF（NOT_CHECKED）下独立七维逻辑应保留");

        // 算术校验收紧：真实算术矛盾放行，无关数字+泛词矛盾 / 算术正确必转待核实
        String calcBody = "兜里揣着五百块，付了三百块押金，低头一看只剩一百块。"
                + "甲分了三两、乙分了五两，账本合计十两。"
                + "三天后他走上二楼，手里五百块付三百块还剩两百块。";
        ChapterIssueEntity subErr = ChapterIssueEntity.builder().dimension("consistency").severity("BLOCKING")
                .evidence("兜里揣着五百块，付了三百块押金，低头一看只剩一百块")
                .description("余额计算错误：500减300只剩100").build();
        ChapterIssueEntity addErr = ChapterIssueEntity.builder().dimension("consistency").severity("BLOCKING")
                .evidence("甲分了三两、乙分了五两，账本合计十两")
                .description("账目合计错误：3加5不应等于10").build();
        ChapterIssueEntity genericWords = ChapterIssueEntity.builder().dimension("consistency").severity("BLOCKING")
                .evidence("三天后他走上二楼")
                .description("前后矛盾对不上，数量异常").build();
        ChapterIssueEntity correctCalc = ChapterIssueEntity.builder().dimension("consistency").severity("BLOCKING")
                .evidence("手里五百块付三百块还剩两百块")
                .description("余额计算错误").build();

        AuditResultEntity arithResult = new AuditResultEntity();
        arithResult.setIssues(List.of(subErr, addErr, genericWords, correctCalc));
        service.verifyEvidence(arithResult, calcBody, AuditEvidence.legacy(null, null), plan, 1, null);

        assertEquals("BLOCKING", arithResult.getIssues().get(0).getSeverity());
        assertEquals("BLOCKING", arithResult.getIssues().get(1).getSeverity());
        assertEquals("MINOR", arithResult.getIssues().get(2).getSeverity(), "无关数字+泛词矛盾必须降级转待核实");
        assertTrue(arithResult.getIssues().get(2).getDescription().startsWith(ChapterIssueEntity.PENDING_FACT_PREFIX));
        assertEquals("MINOR", arithResult.getIssues().get(3).getSeverity(), "算术实际正确时必须降级转待核实");
        assertTrue(arithResult.getIssues().get(3).getDescription().startsWith(ChapterIssueEntity.PENDING_FACT_PREFIX));
    }

    @Test
    void verifyEvidence_deduplicatesObserveDeliveryByTargetAndFieldRegardlessOfQuoteSubstring() {
        ChapterPlanItemEntity plan = ChapterPlanItemEntity.builder()
                .chapterNo(1)
                .title("归还钥匙")
                .goal("小李归还房间钥匙")
                .keyEvents(List.of("小李把钥匙交给房东"))
                .endingHook("楼梯口响起急促脚步声")
                .build();
        var verdict = new cn.novel.yonren.domain.novel.model.valobj.plan.CausalVerdict(
                null, cn.novel.yonren.domain.novel.model.valobj.plan.CausalVerdict.Status.ISSUE,
                "", null, "未交付", "补足",
                cn.novel.yonren.domain.novel.model.valobj.plan.CausalVerdict.FailureType.MISSING_DELIVERY,
                null, null, null, null, "event:1", "keyEvents[0]", "小李把钥匙交给房东");
        var observeReview = new DeliveryReview(DeliveryReview.Status.ISSUE, false, DeliveryReview.Scope.EVENTS,
                "mh", "ph", List.of(verdict), List.of());

        ChapterIssueEntity differentSubstringPacing = ChapterIssueEntity.builder()
                .dimension("pacing").severity("BLOCKING").planEvidence("把钥匙交给房东")
                .evidence("").description("未写入钥匙交付过程").build();
        ChapterIssueEntity hookIssue = ChapterIssueEntity.builder()
                .dimension("hook").severity("BLOCKING").planEvidence("楼梯口响起急促脚步声")
                .evidence("").description("结尾未出现脚步声落点").build();

        AuditResultEntity observeResult = new AuditResultEntity();
        observeResult.setIssues(List.of(differentSubstringPacing, hookIssue));
        service.verifyEvidence(observeResult, "走廊静悄悄的，没有任何钥匙或脚步。", AuditEvidence.legacy(null, null),
                plan, 1, observeReview);

        assertEquals(1, observeResult.getIssues().size(), "同目标字段的不同引文子串（把钥匙交给房东 vs 小李把钥匙交给房东）必须按结构归属去重，仅保留独立的 hook");
        assertEquals("hook", observeResult.getIssues().get(0).getDimension());
    }

    private ChapterPlanItemEntity planItem() {
        ChapterPlanItemEntity item = new ChapterPlanItemEntity();
        item.setChapterNo(1);
        item.setTitle("测试章");
        item.setGoal("测试目标");
        item.setKeyEvents(List.of("事件A", "事件B"));
        item.setEndingHook("测试钩子");
        return item;
    }

}
