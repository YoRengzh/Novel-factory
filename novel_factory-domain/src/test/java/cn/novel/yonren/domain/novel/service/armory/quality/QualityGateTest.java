package cn.novel.yonren.domain.novel.service.armory.quality;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterDecisionProfile;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterDecisionProfileSet;
import cn.novel.yonren.domain.novel.model.valobj.quality.GateResult;
import cn.novel.yonren.domain.novel.model.valobj.quality.DeliveryReview;
import cn.novel.yonren.domain.novel.model.valobj.quality.MechanismUsageReview;
import cn.novel.yonren.domain.novel.model.valobj.plan.CausalVerdict;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.config.StoryProperties.CausalityProperties.Mode;

import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.AuditResultEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterIssueEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.RevisionDecisionEntity;
import cn.novel.yonren.domain.novel.model.entity.StyleStatEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.service.armory.prompt.WritingContractPolicy;
import org.mockito.ArgumentCaptor;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.service.armory.audit.AuditEvidence;
import cn.novel.yonren.domain.novel.service.armory.audit.AuditSampleService;
import cn.novel.yonren.domain.novel.service.armory.audit.ChapterAuditService;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ConsistencyIndexService;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowPriorityService;
import cn.novel.yonren.domain.novel.service.armory.revise.ChapterReviseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 单章质量门测试（四期闭环自愈 + 六期扩展）：审校关闭/零问题/仅 MINOR 不修订；
 * BLOCKING 按修订开关、采纳闸门与修订稿复审结果决定返回；修订异常保留 BLOCKING 结论不抛出；
 * 未闭环路径落失败样本。六期：GateResult 通过质量分级（MINOR_RESIDUE/REVISED_PASS）；
 * 禁泄关键词机械兜底；低计划覆盖率注入审校加审预警
 */
class QualityGateTest {

    @Mock
    private ChapterAuditService chapterAuditService;

    @Mock
    private ChapterReviseService chapterReviseService;

    @Mock
    private ChapterMemoryService chapterMemoryService;

    @Mock
    private StoryProperties storyProperties;

    @Mock
    private AuditSampleService auditSampleService;

    @Mock
    private cn.novel.yonren.domain.novel.service.armory.memory.ConsistencyIndexService consistencyIndexService;

    /** 跨章对白查重：默认桩成"无重复"，既有用例行为不变；对白重复用例单独覆盖 */
    @Mock
    private cn.novel.yonren.domain.novel.service.armory.memory.StyleStatService styleStatService;

    @InjectMocks
    private QualityGate qualityGate;

    private StoryProperties.AuditProperties audit;
    private StoryProperties.ReviseProperties revise;
    private ArmoryCommandEntity command;
    private ChapterPlanItemEntity item;
    private ChapterContentEntity chapterContent;
    private StyleStatEntity styleStat;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        audit = new StoryProperties.AuditProperties();
        audit.setEnforceMinimumChapterLength(false);
        // 篇幅坍缩底线与 1500 参考线告警是独立开关：本类多数用例用极短占位正文（"原文"）
        // 驱动审校/修订分支，故默认关掉坍缩底线；坍缩相关用例自行打开
        audit.setEnforceCollapseFloor(false);
        revise = new StoryProperties.ReviseProperties();
        when(storyProperties.getAudit()).thenReturn(audit);
        when(storyProperties.getRevise()).thenReturn(revise);
        when(chapterMemoryService.buildSecrecyGuard(anyList(), any()))
                .thenReturn(ChapterMemoryService.NO_SECRECY);
        var memory = new ChapterMemoryService(new ForeshadowPriorityService());
        when(chapterMemoryService.ledgerBefore(anyList(), anyInt()))
                .thenAnswer(call -> memory.ledgerBefore(call.getArgument(0), call.getArgument(1)));
        command = ArmoryCommandEntity.builder().build();
        item = new ChapterPlanItemEntity();
        chapterContent = ChapterContentEntity.builder().chapterNo(1).title("原标题").content("原文").build();
        styleStat = StyleStatEntity.builder().build();
    }

    private AuditResultEntity blockingResult() {
        return AuditResultEntity.builder()
                .issues(List.of(ChapterIssueEntity.builder().severity("BLOCKING").description("连续性断裂").build()))
                .build();
    }

    @Test
    void auditRebuildsAnOutOfScopeLedgerAndAcceptsMissingTextMetrics() {
        audit.setEnabled(true);
        var memory = new ChapterMemoryService(new cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowPriorityService());
        var prior = ChapterSummaryEntity.builder().chapterNo(1).build();
        var current = ChapterSummaryEntity.builder().chapterNo(2).build();
        List<ChapterSummaryEntity> all = List.of(current, prior);
        var stale = memory.ledgerBefore(all, 3);
        var expected = memory.ledgerBefore(all, 2);
        when(chapterMemoryService.ledgerBefore(List.of(prior), 2)).thenReturn(expected);
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder().issues(List.of()).build());

        var result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, all, styleStat, 2,
                null, null, stale, null);

        assertEquals(GateResult.PassGrade.CLEAN_PASS, result.grade());
        verify(chapterMemoryService).renderLedgerPrompt(eq(List.of(prior)), org.mockito.ArgumentMatchers.same(expected));
    }

    @Test
    void enforcedDeliveryIssueWithFullLexicalCoverageCannotUseEmptyIssuesAsPass() {
        enableDelivery(Mode.ENFORCE);
        revise.setEnabled(false);
        item.setKeyEvents(List.of("交付药签"));
        chapterContent.setContent("交付药签已经完成。");
        stubDeliveryAudit(CausalVerdict.Status.ISSUE);

        GateResult result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals(1.0, PlanAdherencePolicy.coverage(item.getKeyEvents(), chapterContent.getContent()));
        assertEquals(GateResult.PassGrade.DEBT, result.grade());
        assertTrue(result.deliveryReview().blocksCommit());
        assertTrue(result.unresolvedBlocking().stream().anyMatch(DeliveryReviewPolicy::isDeliveryIssue));
    }

    @Test
    void unknownDeliveryDoesNotTriggerBlindRevisionEvenWithOtherBlocking() {
        enableDelivery(Mode.ENFORCE);
        item.setKeyEvents(List.of("交付药签"));
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenAnswer(inv -> {
                    var result = blockingResult();
                    result.setDeliveryReview(DeliveryReviewPolicy.unavailable(inv.getArgument(8), "核验结果漏项"));
                    return result;
                });
        GateResult result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals(GateResult.PassGrade.UNVERIFIED, result.grade());
        assertTrue(result.deliveryReview().blocksCommit());
        verify(chapterReviseService, never()).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    @Test
    void observedDeliveryIssueIsRetainedWithoutDrivingRewrite() {
        enableDelivery(Mode.OBSERVE);
        item.setKeyEvents(List.of("交付药签"));
        chapterContent.setContent("交付药签已经完成。");
        stubDeliveryAudit(CausalVerdict.Status.ISSUE);

        GateResult result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals(DeliveryReview.Status.ISSUE, result.deliveryReview().status());
        assertFalse(result.deliveryReview().blocksCommit());
        assertTrue(result.unresolvedBlocking().isEmpty());
        verify(chapterReviseService, never()).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    @Test
    void deliveryIsRecheckedOnRevisedVersionRatherThanClearedByFixedTrue() {
        enableDelivery(Mode.ENFORCE);
        revise.setMaxAttempts(1);
        item.setKeyEvents(List.of("交付药签"));
        chapterContent.setContent("交付药签已经完成。");
        stubDeliveryAudit(CausalVerdict.Status.ISSUE);
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(RevisionDecisionEntity.builder().accepted(true)
                        .reason("修好").build(), ChapterContentEntity.builder().chapterNo(1).title("修订标题")
                        .content("交付药签已经顺利完成。").build()));
        when(chapterAuditService.verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt(), any(), anyList(), any()))
                .thenAnswer(inv -> new ChapterAuditService.FixVerification(List.of(), false,
                        deliveryReport(inv.getArgument(9), CausalVerdict.Status.ISSUE)));

        GateResult result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals(GateResult.PassGrade.DEBT, result.grade());
        assertTrue(result.deliveryReview().blocksCommit());
        assertEquals(ChapterManuscript.of(chapterContent).hash(),
                result.deliveryReview().manuscriptHash());
        assertTrue(result.unresolvedBlocking().stream().anyMatch(DeliveryReviewPolicy::isDeliveryIssue));
    }

    @Test
    void deliveryRepairPassClosesWithoutASecondFullAudit() {
        enableDelivery(Mode.ENFORCE);
        item.setKeyEvents(List.of("交付药签"));
        chapterContent.setContent("交付药签已经完成。");
        stubDeliveryAudit(CausalVerdict.Status.ISSUE);
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(RevisionDecisionEntity.builder().accepted(true)
                        .reason("补齐交接").build(), ChapterContentEntity.builder().chapterNo(1).title("回执")
                        .content("凭条递过柜台，药师验过印鉴，将回执交回。").build()));
        when(chapterAuditService.verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt(), any(), anyList(), any()))
                .thenAnswer(inv -> new ChapterAuditService.FixVerification(List.of(), false,
                        deliveryReport(inv.getArgument(9), CausalVerdict.Status.PASS)));

        GateResult result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals(GateResult.PassGrade.REVISED_PASS, result.grade());
        assertTrue(result.deliveryReview().passed());
        assertTrue(result.unresolvedBlocking().isEmpty());
        verify(chapterAuditService, times(1)).auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
        verify(chapterAuditService, times(1)).verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt(), any(), anyList(), any());
    }

    @Test
    void deliveryVerificationUnknownStopsRetryAndCannotMasqueradeAsRevisedPass() {
        enableDelivery(Mode.ENFORCE);
        revise.setMaxAttempts(3);
        item.setKeyEvents(List.of("交付药签"));
        chapterContent.setContent("交付药签已经完成。");
        stubDeliveryAudit(CausalVerdict.Status.ISSUE);
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(RevisionDecisionEntity.builder().accepted(true)
                        .reason("补齐交接").build(), ChapterContentEntity.builder().chapterNo(1).title("回执")
                        .content("药师验过印鉴，递回凭条。").build()));
        when(chapterAuditService.verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt(), any(), anyList(), any()))
                .thenAnswer(inv -> new ChapterAuditService.FixVerification(List.of(), true,
                        DeliveryReviewPolicy.unavailable(inv.getArgument(9), "核验不可用")));

        GateResult result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals(GateResult.PassGrade.UNVERIFIED, result.grade());
        assertTrue(result.auditVerifyDegraded());
        assertEquals(1, result.reviseRounds());
        verify(chapterReviseService, times(1)).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
        assertEquals(ChapterManuscript.of(chapterContent).hash(),
                result.deliveryReview().manuscriptHash());
    }

    @Test
    void candidateRollbackRestoresOriginalDeliveryReportAndMechanicalState() {
        enableDelivery(Mode.ENFORCE);
        item.setKeyEvents(List.of("交付药签"));
        chapterContent.setContent("交付药签，拿到回执。");
        var original = ChapterManuscript.of(chapterContent);
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenAnswer(inv -> {
                    var result = blockingResult();
                    result.setDeliveryReview(deliveryReport(inv.getArgument(8),
                            CausalVerdict.Status.PASS));
                    return result;
                });
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(RevisionDecisionEntity.builder().accepted(true)
                        .reason("修改").reviewCandidates(List.of("交付药签")).build(),
                        ChapterContentEntity.builder().chapterNo(1).title("新标题").content("只剩几句结果。").build()));
        when(chapterAuditService.verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt(),
                any(), anyList(), any(), any(AuditEvidence.class)))
                .thenAnswer(inv -> new ChapterAuditService.FixVerification(List.of(ChapterIssueEntity.builder()
                        .dimension(ChapterAuditService.PLAN_INTEGRITY_DIMENSION).severity("BLOCKING").build()), false,
                        deliveryReport(inv.getArgument(9), CausalVerdict.Status.ISSUE)));

        GateResult result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals(original, ChapterManuscript.of(chapterContent));
        assertTrue(result.deliveryReview().passed());
        assertEquals(original.hash(), result.deliveryReview().manuscriptHash());
        assertTrue(result.mechanicalMinor().isEmpty());
    }

    @Test
    void deliveryPlanConflictCannotReusePreviousPassOrBecomeFailureTrainingSample() {
        enableDelivery(Mode.ENFORCE);
        item.setKeyEvents(List.of("交付药签"));
        chapterContent.setContent("交付药签，拿到回执。");
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenAnswer(inv -> {
                    var result = blockingResult();
                    result.setDeliveryReview(deliveryReport(inv.getArgument(8), CausalVerdict.Status.PASS));
                    return result;
                });
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(RevisionDecisionEntity.builder().accepted(false)
                        .planAdjustmentRequired(true).reason("药签属于另一人，计划与冻结事实冲突").build(), null));

        GateResult result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertTrue(result.planAdjustmentRequired());
        assertEquals(GateResult.PassGrade.UNVERIFIED, result.grade());
        assertTrue(result.deliveryReview().blocksCommit());
        verify(auditSampleService, never()).record(any(), anyInt(), any(), anyString(), anyList(), anyInt(), any(), anyString());
    }

    private void enableDelivery(Mode mode) {
        var causality = new StoryProperties.CausalityProperties();
        causality.setAuditMode(mode);
        when(storyProperties.getCausality()).thenReturn(causality);
    }

    private void stubDeliveryAudit(CausalVerdict.Status status) {
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenAnswer(inv -> AuditResultEntity.builder().issues(List.of())
                        .deliveryReview(deliveryReport(inv.getArgument(8), status)).build());
    }

    private DeliveryReview deliveryReport(
            DeliveryReviewPolicy.Request request, CausalVerdict.Status status) {
        var failure = status == CausalVerdict.Status.ISSUE
                ? CausalVerdict.FailureType.RESULT_WITHOUT_CAUSE : null;
        var check = new CausalVerdict(null, status,
                request.manuscript().content(), null, "核对交接行动与回执结果", status ==
                CausalVerdict.Status.ISSUE ? "补齐必要交接" : null,
                failure, null, null, null, null, "event:1", "keyEvents[0]", "交付药签");
        return DeliveryReviewPolicy.consume(request, List.of(check));
    }

    @Test
    void auditDisabled_returnsEmpty_withoutCallingAudit() {
        audit.setEnabled(false);

        assertTrue(qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null)
                .unresolvedBlocking().isEmpty());
        verify(chapterAuditService, never()).auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
    }

    @Test
    void chapterBelow1500Characters_noLongerBlocking_proceedsToAudit() {
        // 字数不足改为仅告警（拒收只会逼模型注水，密度信号改由摘要回灌规划层治本）
        audit.setEnforceMinimumChapterLength(true);
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder().build());

        GateResult result = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 1, null);

        assertTrue(result.unresolvedBlocking().isEmpty(), "短章不再是 BLOCKING");
        verify(chapterAuditService).auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
    }

    @Test
    void chapterAt1500Characters_continuesToAudit() {
        audit.setEnforceMinimumChapterLength(true);
        chapterContent.setContent("字".repeat(1500));
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder().build());

        assertTrue(qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null)
                .unresolvedBlocking().isEmpty());
        verify(chapterAuditService).auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
    }

    @Test
    void shortChapter_doesNotTriggerRevise() {
        // 短章不再触发修订：字数供给问题由规划层的密度反馈解决，不靠正文层注水式返工
        audit.setEnabled(false);
        audit.setEnforceMinimumChapterLength(true);
        revise.setEnabled(true);

        GateResult result = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 1, null);

        assertTrue(result.unresolvedBlocking().isEmpty());
        assertEquals("原文", chapterContent.getContent(), "短章保留原稿");
        verify(chapterReviseService, never()).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
        verify(chapterAuditService, never()).auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
    }

    @Test
    void auditNoIssues_returnsCleanPass() {
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder().build());

        GateResult result = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 1, null);

        assertTrue(result.unresolvedBlocking().isEmpty());
        assertEquals(GateResult.PassGrade.CLEAN_PASS, result.grade());
        verify(chapterReviseService, never()).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    @Test
    void onlyMinorIssues_returnsMinorResidue_withoutRevise() {
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder()
                        .issues(List.of(ChapterIssueEntity.builder().severity("MINOR").description("小瑕疵").build()))
                        .build());

        GateResult result = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 1, null);

        assertTrue(result.unresolvedBlocking().isEmpty());
        assertEquals(GateResult.PassGrade.MINOR_RESIDUE, result.grade(), "MINOR 残留 = 低置信通过");
        assertEquals(1, result.minorCount());
        assertTrue(result.isLowConfidencePass());
        verify(chapterReviseService, never()).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    @Test
    void blocking_withReviseDisabled_returnsBlockingAndRecordsSample() {
        revise.setEnabled(false);
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any())).thenReturn(blockingResult());

        GateResult result =
                qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals(1, result.unresolvedBlocking().size());
        assertEquals(GateResult.PassGrade.DEBT, result.grade());
        verify(chapterReviseService, never()).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
        verify(auditSampleService).record(any(), anyInt(), any(), anyString(), anyList(), anyInt(), any(), anyString());
    }

    @Test
    void debt_isLowConfidencePass_soCandidateIsTriggered() {
        // DEBT 此前被 isLowConfidencePass 排除，导致"修订两轮仍不收敛"的章
        // 恰恰是候选选优**唯一没轮到**的一类——而它最需要换一个写法。
        // 这里钉住语义：DEBT 虽不是"通过"，但必须被认作"低置信"，否则候选永远不介入。
        GateResult debt = GateResult.of(blockingResult().getIssues(), 0, 2);

        assertEquals(GateResult.PassGrade.DEBT, debt.grade());
        assertTrue(debt.isLowConfidencePass(), "DEBT 必须触发候选选优");
        assertFalse(debt.unresolvedBlocking().isEmpty(), "但账要照记：DEBT 仍携带未修复 BLOCKING");
    }

    @Test
    void cleanPass_isNotLowConfidence_soCandidateIsSkipped() {
        GateResult clean = GateResult.of(List.of(), 0, 0);

        assertEquals(GateResult.PassGrade.CLEAN_PASS, clean.grade());
        assertFalse(clean.isLowConfidencePass(), "全票通过不必起候选（那是纯成本）");
    }

    /**
     * 跨章完整台词重复必须产生 BLOCKING 并进入定向修订，不能仅留后续软警示。
     */
    @Test
    void crossChapterDialogueRepeat_isBlocking_andDrivesRevision() {
        revise.setEnabled(true);
        when(styleStatService.crossChapterDialogueRepeats(any(), any()))
                .thenReturn(List.of("「那句话还会不会兑现？」"));
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder().issues(List.of()).build());
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new cn.novel.yonren.domain.novel.service.armory.revise.ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(false).reason("修订未通过采纳闸门").build(),
                        null));

        GateResult result =
                qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 102, null);

        assertTrue(result.unresolvedBlocking().stream()
                        .anyMatch(i -> i.getEvidence() != null && i.getEvidence().contains("那句话还会不会兑现")),
                "跨章对白重复应记 BLOCKING：" + result.unresolvedBlocking());
        verify(chapterReviseService, atLeastOnce()).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    @Test
    void planIntegrityCandidateUnfixed_rollsBackAcceptedRevisionAndStopsRetry() {
        revise.setMaxAttempts(3);
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(blockingResult());
        when(chapterAuditService.verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt(),
                any(), anyList(), any(), any(AuditEvidence.class)))
                .thenAnswer(inv -> {
                    // 真实服务会把候选合成 plan-integrity 条目再送复核；mock 直接返回未修复结论。
                    List<ChapterIssueEntity> unfixed = new java.util.ArrayList<>();
                    for (String candidate : (List<String>) inv.getArgument(8)) {
                        unfixed.add(ChapterIssueEntity.builder()
                                .dimension(ChapterAuditService.PLAN_INTEGRITY_DIMENSION)
                                .severity("BLOCKING").evidence(candidate).build());
                    }
                    return new ChapterAuditService.FixVerification(unfixed, false);
                });
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().attempted(true).accepted(true)
                                .reason("修订完成")
                                .reviewCandidates(List.of("主角交出药签"))
                                .build(),
                        ChapterContentEntity.builder().chapterNo(1).title("删改章").content("修订正文").build()));

        GateResult result =
                qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals("原文", chapterContent.getContent(), "计划事件未获复核时不得保留修订稿");
        assertTrue(!result.unresolvedBlocking().isEmpty());
        assertEquals(3, result.reviseRounds());
        ArgumentCaptor<String> feedbackCaptor = ArgumentCaptor.forClass(String.class);
        verify(chapterReviseService, times(3)).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), feedbackCaptor.capture());
        assertTrue(feedbackCaptor.getAllValues().get(1).contains("破坏关键计划事件被撤回"));
    }

    @Test
    void planAdjustmentRequired_keepsOriginalAndDoesNotRetry() {
        revise.setMaxAttempts(3);
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(blockingResult());
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().attempted(true).accepted(false)
                                .planAdjustmentRequired(true)
                                .reason("冻结事实中没有取回药签，计划需调整")
                                .build(), null));

        GateResult result =
                qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals("原文", chapterContent.getContent());
        assertTrue(result.planAdjustmentRequired());
        assertTrue(result.planAdjustmentReason().contains("计划需调整"));
        assertEquals(1, result.reviseRounds(), "计划冲突不应伪装成多轮普通失败");
        verify(chapterReviseService, times(1)).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    @Test
    void blocking_reviseAccepted_reAuditClean_replacesContent_returnsRevisedPass() {
        // A3 复审验证化：复审=verifyFixes 逐条验证（空列表=全部已修复），不再是第二次全章 audit
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(blockingResult());
        when(chapterAuditService.verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt()))
                .thenReturn(new ChapterAuditService.FixVerification(List.of(), false));
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).reason("修订质量更高").build(),
                        ChapterContentEntity.builder().chapterNo(1).title("修订标题").content("修订正文").build()));

        GateResult result =
                qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertTrue(result.unresolvedBlocking().isEmpty());
        assertEquals(GateResult.PassGrade.REVISED_PASS, result.grade(), "经修订闭环 = 低置信通过");
        assertEquals(1, result.reviseRounds());
        assertTrue(result.isLowConfidencePass());
        assertEquals("修订标题", chapterContent.getTitle());
        assertEquals("修订正文", chapterContent.getContent());
        verify(chapterAuditService, times(1)).auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
        verify(chapterAuditService, times(1)).verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt());
        verify(auditSampleService, never()).record(any(), anyInt(), any(), anyString(), anyList(), anyInt(), any(), anyString());
    }

    @Test
    void missingPlannedEndingReachesRevisionWithDeliveryOff() {
        item.setEndingHook("执事认出药签是假货");
        chapterContent.setContent("执事看也不看，把药签收进抽屉。");
        String revised = "执事端起油灯照过药签，当场认出它是假货。";
        LlmGateway llm = installRealAudit("""
                {"issues":[{"dimension":"hook","severity":"BLOCKING","evidence":"执事看也不看，把药签收进抽屉。",
                "planEvidence":"执事认出药签是假货","description":"章末落点未兑现"}]}
                """);
        when(llm.complete(any(), any(LlmCall.class))).thenReturn("""
                {"issues":[{"dimension":"hook","severity":"BLOCKING","evidence":"执事看也不看，把药签收进抽屉。",
                "planEvidence":"执事认出药签是假货","description":"章末落点未兑现"}]}
                """, "{\"verdicts\":[{\"index\":1,\"fixed\":true,\"evidence\":\"当场认出它是假货\"}]}");
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(RevisionDecisionEntity.builder().accepted(true).build(),
                        new ChapterContentEntity(1, "修订标题", revised)));

        var result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals(DeliveryReview.Status.NOT_CHECKED, result.deliveryReview().status());
        assertEquals(GateResult.PassGrade.REVISED_PASS, result.grade());
        assertEquals(revised, chapterContent.getContent());
    }

    @Test
    void scopedRevisionRedactsNewSecretsButKeepsOriginalAuditEvidence() {
        String hidden = "红色石匣";
        when(chapterMemoryService.buildSecrecyGuard(anyList(), any())).thenReturn(new ChapterMemoryService.SecrecyGuard(
                List.of(hidden), "【本章禁泄清单】" + hidden));
        when(chapterMemoryService.buildAuditForeshadowList(anyList())).thenReturn(List.of("伏笔答案是" + hidden));
        when(chapterMemoryService.renderLedgerEdgeState(anyList(), any())).thenReturn("柜里放着" + hidden);
        var issue = ChapterIssueEntity.builder().severity("BLOCKING").dimension("foreshadow")
                .evidence("原文").planEvidence(hidden).description("不要公开" + hidden).suggestion("移除" + hidden).build();
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(new AuditResultEntity(List.of(issue)));
        var context = cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext.scoped(
                "只可写柜门；远期参考：" + hidden, null, ChapterManuscript.of(chapterContent), null, false);
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any(), any()))
                .thenAnswer(call -> {
                    List<ChapterIssueEntity> issues = call.getArgument(3);
                    assertFalse(issues.get(0).toString().contains(hidden));
                    assertFalse(java.util.Objects.toString(call.getArgument(4), "").contains(hidden));
                    assertFalse(java.util.Objects.toString(call.getArgument(5), "").contains(hidden));
                    cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext scoped = call.getArgument(9);
                    assertTrue(scoped.writerUserPrompt().contains("只可写柜门"));
                    assertFalse(scoped.writerUserPrompt().contains(hidden));
                    return new ChapterReviseService.ReviseResult(RevisionDecisionEntity.builder().accepted(false).build(), null);
                });
        revise.setMaxAttempts(1);

        var result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null, context);

        assertEquals(List.of(issue), result.unresolvedBlocking());
        assertEquals(hidden, issue.getPlanEvidence(), "传给修订的是副本，不修改内部原始证据");
        verify(chapterReviseService).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any(), any());
    }

    @Test
    void revisionWithConfirmedNewConflictRestoresOriginalAndItsOwnIssues() {
        String rule = "能力停止后须冷却十五分钟。";
        command.setStoryContextEntity(StoryContextEntity.builder().worldSetting(rule).build());
        var original = ChapterManuscript.of(chapterContent);
        var initial = blockingResult();
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(),
                any(AuditEvidence.class))).thenReturn(initial);
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).build(),
                        new ChapterContentEntity(1, "修订标题", "五分钟后再次启动能力。")));
        var introduced = ChapterIssueEntity.builder().severity("BLOCKING").dimension("continuity")
                .evidence("五分钟后再次启动能力。").factEvidence(rule).description("冷却期内再次启动").build();
        when(chapterAuditService.verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt(),
                any(cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext.class), anyList(), any(), any(AuditEvidence.class)))
                .thenAnswer(inv -> {
                    cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext verificationContext = inv.getArgument(7);
                    AuditEvidence evidence = inv.getArgument(10);
                    assertTrue(evidence.authorFacts().stream().anyMatch(source -> source.contains(rule)));
                    assertEquals(original, verificationContext.original());
                    return new ChapterAuditService.FixVerification(List.of(introduced), false, null, true);
                });

        GateResult result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals(original, ChapterManuscript.of(chapterContent));
        assertEquals(initial.getIssues(), result.unresolvedBlocking());
        assertEquals(1, result.reviseRounds());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"OBSERVE", "APPLY", "future APPLY"})
    void auditUsesFullEstablishedSourcesButNeverTreatsPlansOrDesignAsFacts(String mode) {
        revise.setEnabled(false);
        String body = "林岚说：五分钟后又启动了符阵，契书一直留在北室。";
        String authorRule = "符阵每次停止后必须冷却十五分钟。";
        String backstory = "契书昨夜被送到南室。";
        String correction = "签押人是顾青。";
        String age = "林岚年龄：九岁";
        String design = "林岚决不向执事透露暗号。";
        String outline = "卷末林岚成为北城城主。";
        String future = "林岚将在城外获得石印。";
        String laterSummary = "林岚第二次接过铜钥。";
        String uncertain = "林岚似乎已经见过长老。";
        String ledger = "药签始终由药师保管。";
        String ledgerWarning = "某物疑似从未交割。";
        var profile = new CharacterDecisionProfile("lan", "林岚", false, null, null, null, null, design, null,
                null, CharacterDecisionProfile.Source.MODEL_DESIGN, mode.equals("OBSERVE")
                        ? CharacterDecisionProfile.Adoption.DRAFT : CharacterDecisionProfile.Adoption.AUTO_APPLIED);
        var cards = new CharacterDecisionProfileSet(1, "rev", "hash", mode.startsWith("future") ? 9 : 1, List.of(profile));
        var authoring = new StoryAuthoringSnapshot(2, "rev", "hash", 2, java.util.Map.of(), List.of(
                new StoryAuthoringSnapshot.Entry("correction", StoryAuthoringSnapshot.Kind.CHARACTER, "顾青",
                        StoryAuthoringSnapshot.Operation.EXTRACTION_CORRECTION, null, correction, "更正签押人", 1, "h",
                        "顾青在契书末页签字。", 2, StoryAuthoringSnapshot.Status.AUTHOR_CORRECTED),
                new StoryAuthoringSnapshot.Entry("intent", StoryAuthoringSnapshot.Kind.ITEM, "石印",
                        StoryAuthoringSnapshot.Operation.FUTURE_INTENT, null, future, null, null, null, null, 2,
                        StoryAuthoringSnapshot.Status.INTENT)), null);
        command.setStoryContextEntity(StoryContextEntity.builder()
                .worldSetting("山外有旧渡口。".repeat(100) + authorRule).outline(outline)
                .characterDepthMode(mode.replace("future ", "")).characterDecisionProfiles(cards).storyAuthoring(authoring).build());
        chapterContent.setChapterNo(4);
        chapterContent.setContent(body);
        var history = ChapterSummaryEntity.builder().chapterNo(1)
                .summary("旧市逐渐平静。".repeat(70) + backstory + "油灯一夜没熄。".repeat(70))
                .consistencyFacts(List.of(new ChapterSummaryEntity.ConsistencyFact("NUMBER", "林岚年龄", "九岁", "林岚", null)))
                .pendingConsistencyFacts(List.of(new ChapterSummaryEntity.ConsistencyFact("TERM", "长老", uncertain, null, null)))
                .characterStates(List.of(new ChapterSummaryEntity.StateEntry("药签", ledger, null)))
                .build();
        var committed = List.of(history);
        when(chapterMemoryService.renderLedgerPrompt(eq(committed), any())).thenReturn(ledgerWarning);
        List<String> supported = List.of(authorRule, backstory, correction, age, ledger);
        List<String> unsupported = List.of(design, outline, future, laterSummary, uncertain, ledgerWarning);
        String json = java.util.stream.Stream.concat(supported.stream(), unsupported.stream())
                .map(fact -> auditConflict(body, fact)).collect(java.util.stream.Collectors.joining(",", "{\"issues\":[", "]}"));
        LlmGateway llm = installRealAudit(json);

        GateResult result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent,
                List.of(history, ChapterSummaryEntity.builder().chapterNo(4).summary(laterSummary).build()), styleStat, 4, null);

        assertEquals(supported, result.unresolvedBlocking().stream().map(ChapterIssueEntity::getFactEvidence).toList());
        assertEquals(unsupported, GateFeedbackPolicy.pendingVerificationOf(result, ChapterManuscript.of(chapterContent))
                .stream().map(ChapterIssueEntity::getFactEvidence).toList());
        ArgumentCaptor<LlmCall> call = ArgumentCaptor.forClass(LlmCall.class);
        verify(llm).complete(any(), call.capture());
        String prompt = call.getValue().getUserPrompt();
        for (String notRendered : List.of(authorRule, backstory, design, outline, future, laterSummary)) {
            assertFalse(prompt.contains(notRendered), notRendered);
        }
        assertTrue(prompt.contains(correction));
        assertTrue(prompt.contains(age));
    }

    @Test
    void currentAuthorCorrectionSupersedesOnlyItsBoundLedgerEntry() {
        revise.setEnabled(false);
        String stale = "钥匙：锁在密室（来源：第1章）";
        String established = "账簿：锁在密室（来源：第1章）";
        String correction = "钥匙交由管家保管";
        var authoring = new StoryAuthoringSnapshot(2, "rev", "hash", 2, java.util.Map.of(), List.of(
                new StoryAuthoringSnapshot.Entry("correction", StoryAuthoringSnapshot.Kind.ITEM, "钥匙",
                        StoryAuthoringSnapshot.Operation.EXTRACTION_CORRECTION, "锁在密室", correction, null, 1, "source-hash",
                        "钥匙交由管家保管，到账房登记。", 2, StoryAuthoringSnapshot.Status.AUTHOR_CORRECTED)), null);
        command.setStoryContextEntity(StoryContextEntity.builder().storyAuthoring(authoring)
                .worldSetting("世界设定。".repeat(200)).protagonist("主人公简介。".repeat(200))
                .characterProfiles("人物档案。".repeat(200)).perspective("视角要求。".repeat(200)).build());
        var prior = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash("source-hash").summary(stale).itemStates(List.of(
                new ChapterSummaryEntity.StateEntry("钥匙", "锁在密室", null),
                new ChapterSummaryEntity.StateEntry("账簿", "锁在密室", null))).build();
        org.springframework.test.util.ReflectionTestUtils.setField(qualityGate, "chapterMemoryService",
                new ChapterMemoryService(new cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowPriorityService()));
        chapterContent.setChapterNo(2);
        String body = "钥匙和账簿都被搬去了码头。";
        chapterContent.setContent(body);
        LlmGateway llm = installRealAudit("{\"issues\":[" + auditConflict(body, stale) + ","
                + auditConflict(body, established) + "," + auditConflict(body, correction) + "]}");

        var result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(prior), styleStat, 2, null);

        assertEquals(List.of(established, correction), result.unresolvedBlocking().stream()
                .map(ChapterIssueEntity::getFactEvidence).toList());
        var call = ArgumentCaptor.forClass(LlmCall.class);
        verify(llm).complete(any(), call.capture());
        String prompt = call.getValue().getUserPrompt();
        assertTrue(prompt.contains(correction));
        assertTrue(prompt.contains("- " + established));
        assertFalse(prompt.contains("- " + stale));
    }

    @Test
    void openingAgeAnchorReadsEstablishedSettingNotTheFutureOutline() {
        revise.setEnabled(false);
        chapterContent.setContent("林岚今年八岁。 ");
        String fabricatedAge = "主角起始年龄：4岁";
        String establishedAge = "林岚起始年龄：6岁";
        command.setStoryContextEntity(StoryContextEntity.builder().outline("终卷回忆一个4岁的孩子。")
                .worldSetting("故事从林岚年仅6岁时开始。 ").protagonist("林岚").build());
        LlmGateway llm = installRealAudit("{\"issues\":[" + auditConflict("林岚今年八岁。", fabricatedAge) + ","
                + auditConflict("林岚今年八岁。", establishedAge) + "]}");

        var result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals(List.of(establishedAge), result.unresolvedBlocking().stream().map(ChapterIssueEntity::getFactEvidence).toList());
        assertEquals(fabricatedAge, result.semanticMinors().get(0).getFactEvidence());
        ArgumentCaptor<LlmCall> call = ArgumentCaptor.forClass(LlmCall.class);
        verify(llm).complete(any(), call.capture());
        assertFalse(call.getValue().getUserPrompt().contains("4岁的孩子"));
    }

    private LlmGateway installRealAudit(String response) {
        LlmGateway llm = org.mockito.Mockito.mock(LlmGateway.class);
        when(llm.complete(any(), any(LlmCall.class))).thenReturn(response);
        command.setStoryVO(new StoryVO());
        org.springframework.test.util.ReflectionTestUtils.setField(qualityGate, "chapterAuditService", new ChapterAuditService(llm));
        return llm;
    }

    private static String auditConflict(String body, String fact) {
        return """
                {"dimension":"continuity","severity":"BLOCKING","evidence":"%s","factEvidence":"%s","description":"正文与资料冲突"}
                """.formatted(body, fact);
    }

    @Test
    void revisionKeepsInitialMinorStatisticsButInvalidatesItsWritingFeedback() {
        var minor = ChapterIssueEntity.builder().severity("MINOR").dimension("aesthetic")
                .description("原文在此重复说明同一事实").evidence("原文").build();
        var original = ChapterManuscript.of(chapterContent);
        var issues = new java.util.ArrayList<>(blockingResult().getIssues());
        issues.add(minor);
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder().issues(issues).build());
        when(chapterAuditService.verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt()))
                .thenReturn(new ChapterAuditService.FixVerification(List.of(), false));
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).reason("补齐对白").build(),
                        ChapterContentEntity.builder().chapterNo(1).title("原标题")
                                .content("“问清楚。”\n“我答应。”\n".repeat(21)).build()));
        GateResult result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);
        assertEquals(original.hash(), result.semanticFeedbackHash());
        assertEquals(1, result.minorCount());
        assertEquals(List.of(minor), result.semanticMinors());
        assertTrue(GateFeedbackPolicy.feedbackMinorsFor(result,
                ChapterManuscript.of(chapterContent)).isEmpty());
        assertEquals(1, GateFeedbackPolicy.feedbackMinorsFor(result, original).size());
        verify(chapterAuditService, times(1)).auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
        verify(chapterAuditService, times(1)).verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt());
    }

    @Test
    void verifyDegraded_isFlaggedSeparatelyFromUnfixed_andStaysConservative() {
        // 验证"没跑成"必须与"确认未修复"分开——原先两者都走"未修复"，
        // 于是一次网关抖动会被记成质量债，再回灌给写手当作"你上一章犯的错"。
        // 本用例锁定两件事：①标记透出；②内容侧偏向不变（仍算未通过、不放行未验证的稿）
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(blockingResult());
        when(chapterAuditService.verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt()))
                .thenAnswer(inv -> new ChapterAuditService.FixVerification(
                        new java.util.ArrayList<>(inv.getArgument(3)), true));
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).reason("修订质量更高").build(),
                        ChapterContentEntity.builder().chapterNo(1).title("修订标题").content("修订正文").build()));

        GateResult result =
                qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertTrue(result.auditVerifyDegraded(), "验证未跑成必须透出标记，否则上层无从区分【未验证】与【未修复】");
        assertTrue(!result.unresolvedBlocking().isEmpty(), "内容侧仍保守：不放行未验证的稿");
        assertEquals(GateResult.PassGrade.DEBT, result.grade(), "未验证仍算未通过（偏向不变，只是不落债）");
    }

    @Test
    void blocking_reviseAccepted_reAuditStillBlocking_maxAttemptsExhausted_returnsBlockingAndRecordsSample() {
        revise.setMaxAttempts(2);
        // 首审 BLOCKING；两轮复核均确认未修复（verifyFixes 原样回传入参=全部未修复）；两轮修订均被采纳
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(blockingResult());
        when(chapterAuditService.verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt()))
                .thenAnswer(inv -> new ChapterAuditService.FixVerification(
                        new java.util.ArrayList<>(inv.getArgument(3)), false));
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).reason("尽力修订").build(),
                        ChapterContentEntity.builder().chapterNo(1).title("修订标题").content("修订正文").build()));

        GateResult result =
                qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals(1, result.unresolvedBlocking().size());
        assertEquals("修订正文", chapterContent.getContent(), "轮次耗尽后保留最后一版采纳稿");
        verify(chapterAuditService, times(1)).auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
        verify(chapterAuditService, times(2)).verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt());
        verify(chapterReviseService, times(2)).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
        verify(auditSampleService).record(any(), anyInt(), any(), anyString(), anyList(), anyInt(), any(), anyString());
    }

    @Test
    void blocking_reviseAccepted_thenSecondRoundClean_returnsEmpty() {
        revise.setMaxAttempts(2);
        // 第一轮复核确认未修复（回传入参），第二轮复核全部已修复（空列表）
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(blockingResult());
        when(chapterAuditService.verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt()))
                .thenAnswer(inv -> new ChapterAuditService.FixVerification(
                        new java.util.ArrayList<>(inv.getArgument(3)), false))
                .thenReturn(new ChapterAuditService.FixVerification(List.of(), false));
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).reason("修订质量更高").build(),
                        ChapterContentEntity.builder().chapterNo(1).title("修订标题").content("修订正文").build()));

        GateResult result =
                qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertTrue(result.unresolvedBlocking().isEmpty());
        verify(chapterAuditService, times(1)).auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
        verify(chapterAuditService, times(2)).verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt());
        verify(chapterReviseService, times(2)).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
        verify(auditSampleService, never()).record(any(), anyInt(), any(), anyString(), anyList(), anyInt(), any(), anyString());
    }

    @Test
    void blocking_reviseRejected_keepsOriginal_returnsBlockingAndRecordsSample() {
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any())).thenReturn(blockingResult());
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(false).reason("修订不如原稿").build(),
                        ChapterContentEntity.builder().chapterNo(1).title("修订标题").content("修订正文").build()));

        GateResult result =
                qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals(1, result.unresolvedBlocking().size());
        assertEquals("原文", chapterContent.getContent());
        verify(auditSampleService).record(any(), anyInt(), any(), anyString(), anyList(), anyInt(), any(), anyString());
    }

    @Test
    void mechanicalBlocking_triggersReviseWithoutCallingLlmAudit() {
        // 机械门禁的 BLOCKING 档（章节编号元信息泄露）：审校关闭时依然触发修订
        audit.setEnabled(false);
        chapterContent.setContent("他在第一章里写下了那段推导，随后便把它忘了。");
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).reason("定点清除元信息").build(),
                        ChapterContentEntity.builder().chapterNo(1).title("修订标题")
                                .content("他写下那段推导，随后便把它忘了。").build()));

        GateResult result = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 1, null);

        assertTrue(result.unresolvedBlocking().isEmpty(), "修订稿清除违规后应闭环");
        assertEquals("他写下那段推导，随后便把它忘了。", chapterContent.getContent());
        verify(chapterAuditService, never()).auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
        verify(chapterReviseService).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"pass", "conflict", "degraded"})
    void mechanicalOnlyRevisionNeedsContinuityVerification(String outcome) {
        chapterContent.setContent("他在第一章里把药签交给执事。");
        var original = ChapterManuscript.of(chapterContent);
        String revised = "pass".equals(outcome) ? "他把药签交给执事。" : "他把药签收入了袖中。";
        var context = cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext.scoped(
                "写作依据", null, original, null, false);
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder().issues(List.of()).build());
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).build(), new ChapterContentEntity(1, "修订标题", revised)));
        when(chapterAuditService.verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt(),
                any(cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext.class), anyList(), any(), any(AuditEvidence.class)))
                .thenAnswer(inv -> {
                    assertEquals(List.of(), inv.getArgument(3));
                    cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext verification = inv.getArgument(7);
                    assertEquals(original, verification.original());
                    return new ChapterAuditService.FixVerification(List.of(), "degraded".equals(outcome), null,
                            "conflict".equals(outcome));
                });

        GateResult result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null, context);

        assertFalse(result.auditVerifyDegraded(), "被丢弃的尝试不能把保留稿的已确认问题标成未验证");
        if ("pass".equals(outcome)) {
            assertEquals(revised, chapterContent.getContent());
            assertEquals(GateResult.PassGrade.REVISED_PASS, result.grade());
        } else {
            assertEquals(original, ChapterManuscript.of(chapterContent));
            assertFalse(result.unresolvedBlocking().isEmpty());
            assertEquals(GateResult.PassGrade.DEBT, result.grade());
        }
        verify(chapterAuditService).verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt(),
                any(cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext.class), anyList(), any(), any(AuditEvidence.class));
    }

    @Test
    void mechanicalBlocking_rescanStillViolating_notClosed() {
        // 修订稿仍带元信息：复审重扫机械门禁，轮次耗尽后记为质量债
        audit.setEnabled(false);
        revise.setMaxAttempts(1);
        chapterContent.setContent("他在第一章里写下了那段推导，随后便把它忘了。");
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).reason("试图修订").build(),
                        ChapterContentEntity.builder().chapterNo(1).title("修订标题")
                                .content("他翻回第一章，又把那段推导抄了一遍。").build()));

        GateResult result = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals(1, result.unresolvedBlocking().size());
        assertEquals("aesthetic", result.unresolvedBlocking().get(0).getDimension());
        assertTrue(result.unresolvedBlocking().get(0).getEvidence().contains("第一章"));
        verify(auditSampleService).record(any(), anyInt(), any(), anyString(), anyList(), anyInt(), any(), anyString());
    }

    @Test
    void repeatedMechanismExplanation_triggersRevise_andClosesOnRescan() {
        audit.setEnabled(false);
        chapterContent.setContent("他只是静静地站着，看着窗外的雪。");
        when(consistencyIndexService.mechanismDescriptionIssues(anyList(), any(), anyInt(), eq(false)))
                .thenReturn(List.of(mechanismIssue()), List.of());
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).reason("补上金手指运用").build(),
                        ChapterContentEntity.builder().chapterNo(1).title("修订标题")
                                .content("他催动法则解析仪，把残片里的铭文拓印出来。").build()));

        GateResult result = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 1, null);

        assertTrue(result.unresolvedBlocking().isEmpty(), "修订后机制问题清掉即闭环");
        assertEquals(GateResult.PassGrade.REVISED_PASS, result.grade());
        verify(chapterReviseService).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    @Test
    void repeatedMechanismExplanation_reviseExhausted_recordsBlockingDebt() {
        // 修订两轮仍未清掉：按真 BLOCKING 记为质量债（severity 与实际行为一致，不再"伪阻塞"）
        audit.setEnabled(false);
        revise.setMaxAttempts(1);
        chapterContent.setContent("他只是静静地站着，看着窗外的雪。");
        when(consistencyIndexService.mechanismDescriptionIssues(anyList(), any(), anyInt(), eq(false)))
                .thenReturn(List.of(mechanismIssue()));
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).reason("试图修订").build(),
                        ChapterContentEntity.builder().chapterNo(1).title("修订标题")
                                .content("雪还在下，他一动不动。").build()));

        GateResult result = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals(1, result.unresolvedBlocking().size());
        assertEquals("mechanism", result.unresolvedBlocking().get(0).getDimension());
        assertEquals("BLOCKING", result.unresolvedBlocking().get(0).getSeverity());
        verify(auditSampleService).record(any(), anyInt(), any(), anyString(), anyList(), anyInt(), any(), anyString());
    }

    private ChapterIssueEntity mechanismIssue() {
        return ChapterIssueEntity.builder()
                .dimension("mechanism").severity("BLOCKING")
                .description("机制原理跨章重复描述")
                .suggestion("保留角色行动，删去重复的解释")
                .build();
    }

    private static final String USED_WITHOUT_NAME = "她把耳朵贴在石板上，听出下面的回声只从左边传来，便领着矿工绕到了西门。";

    @Test
    void dueMechanismAcceptsGroundedActionWithoutNamingTheAbility() {
        var gateway = setUpMechanismAudit();
        chapterContent.setContent(USED_WITHOUT_NAME);
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"issues":[],"mechanismUsage":{"status":"USED","evidence":"听出下面的回声只从左边传来，便领着矿工绕到了西门"}}
                """);

        var result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 3, null);

        assertEquals(GateResult.PassGrade.CLEAN_PASS, result.grade());
        var reviewed = ChapterManuscript.of(chapterContent);
        assertEquals(Boolean.TRUE, result.mechanismUsageReview().usedFor(reviewed));
        assertEquals("听出下面的回声只从左边传来，便领着矿工绕到了西门", result.mechanismUsageReview().evidenceFor(reviewed));
        assertNull(result.mechanismUsageReview().evidenceFor(new ChapterManuscript(3, "另一稿标题", reviewed.content())));
        verify(gateway).complete(any(), any(LlmCall.class));
        verify(chapterReviseService, never()).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    @Test
    void confirmedMissingMechanismTriggersOneRepairAndUsesTheRevisedEvidence() {
        var gateway = setUpMechanismAudit();
        chapterContent.setContent("她坐在矿井门口等人回来。");
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"issues":[],"mechanismUsage":{"status":"MISSING","reason":"通读后只见等候，未体现借回声辨路。"}}
                """, """
                {"verdicts":[],"continuityChecked":true,"introducedConflicts":[],
                 "mechanismUsage":{"status":"USED","evidence":"听出下面的回声只从左边传来，便领着矿工绕到了西门"}}
                """);
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).build(),
                        new ChapterContentEntity(3, "修订标题", USED_WITHOUT_NAME)));

        var result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 3, null);

        assertEquals(GateResult.PassGrade.REVISED_PASS, result.grade());
        var revised = ChapterManuscript.of(chapterContent);
        assertEquals(Boolean.TRUE, result.mechanismUsageReview().usedFor(revised));
        assertEquals(revised.hash(), result.mechanismUsageReview().manuscriptHash());
        assertEquals("听出下面的回声只从左边传来，便领着矿工绕到了西门", result.mechanismUsageReview().evidenceFor(revised));
        assertNull(result.mechanismUsageReview().evidenceFor(new ChapterManuscript(3, "原标题", "她坐在矿井门口等人回来。")));
        verify(gateway, times(2)).complete(any(), any(LlmCall.class));
        verify(chapterReviseService).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    @Test
    void revisionRemovingUsageCannotReuseTheFirstDraftVerdict() {
        var gateway = setUpMechanismAudit();
        chapterContent.setContent(USED_WITHOUT_NAME);
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"issues":[{"dimension":"aesthetic","severity":"BLOCKING","evidence":"她把耳朵贴在石板上","description":"重写此段"}],
                 "mechanismUsage":{"status":"USED","evidence":"听出下面的回声只从左边传来，便领着矿工绕到了西门"}}
                """, """
                {"verdicts":[{"index":1,"fixed":true}],"continuityChecked":true,"introducedConflicts":[],
                 "mechanismUsage":{"status":"MISSING","reason":"修订稿只留等候，删掉了辨路过程。"}}
                """);
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).build(),
                        new ChapterContentEntity(3, "修订标题", "她坐在矿井门口等人回来。")));

        var result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 3, null);

        assertEquals(List.of("mechanism"), result.unresolvedBlocking().stream().map(ChapterIssueEntity::getDimension).toList());
        assertEquals(Boolean.FALSE, result.mechanismUsageReview().usedFor(ChapterManuscript.of(chapterContent)));
        assertNull(result.mechanismUsageReview().usedFor(new ChapterManuscript(3, "原标题", USED_WITHOUT_NAME)));
        verify(gateway, times(2)).complete(any(), any(LlmCall.class));
    }

    @Test
    void aShortActionCanConfirmTheAbilityForTheFinalManuscript() {
        var gateway = setUpMechanismAudit();
        command.getStoryVO().getFeatures().setCheatMechanismName("隔空取物");
        chapterContent.setContent("她隔空取物夺下钥匙。");
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"issues":[],"mechanismUsage":{"status":"USED","evidence":"她隔空取物夺下钥匙。"}}
                """);
        var result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 3, null);
        assertEquals(Boolean.TRUE, result.mechanismUsageReview().usedFor(ChapterManuscript.of(chapterContent)));
    }

    @Test
    void dueMechanismWithoutSupportedEvidenceDoesNotTriggerRepair() {
        var gateway = setUpMechanismAudit();
        chapterContent.setContent("她翻到旧书里写着回声寻路的一页，合上书等人回来。");
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"issues":[],"mechanismUsage":{"status":"USED","evidence":"回声寻路"}}
                """);

        var result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 3, null);

        assertEquals(MechanismUsageReview.Status.UNKNOWN, result.mechanismUsageReview().status());
        assertTrue(result.unresolvedBlocking().isEmpty());
        assertNull(result.mechanismUsageReview().usedFor(ChapterManuscript.of(chapterContent)));
        verify(gateway).complete(any(), any(LlmCall.class));
        verify(chapterReviseService, never()).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    @Test
    void recentMechanismUseKeepsTheOrdinaryAuditPrompt() {
        var gateway = setUpMechanismAudit();
        chapterContent.setContent("她在矿井门口等人回来。");
        var history = List.of(ChapterSummaryEntity.builder().chapterNo(2).cheatMechanismUsed(true).build());
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn("{\"issues\":[]}");

        var result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, history, styleStat, 3, null);

        assertNull(result.mechanismUsageReview());
        var call = ArgumentCaptor.forClass(LlmCall.class);
        verify(gateway).complete(any(), call.capture());
        assertFalse(call.getValue().getUserPrompt().contains("mechanismUsage"));
    }

    private LlmGateway setUpMechanismAudit() {
        var gateway = mock(LlmGateway.class);
        ReflectionTestUtils.setField(qualityGate, "chapterAuditService", new ChapterAuditService(gateway));
        ReflectionTestUtils.setField(qualityGate, "consistencyIndexService", new ConsistencyIndexService());
        var story = new StoryVO();
        var features = new StoryVO.StoryFeatures();
        features.setHasCheatMechanism(true);
        features.setCheatMechanismName("回声寻路");
        story.setFeatures(features);
        command.setStoryVO(story);
        item.setChapterNo(3);
        chapterContent.setChapterNo(3);
        audit.setEnabled(true);
        revise.setMaxAttempts(1);
        return gateway;
    }

    @Test
    void styleMinorAlone_doesNotRevise_butIsReportedAsMinor() {
        // 严重度分层：纯程度性文风问题（身体套话复读）已降为 MINOR——// 既不触发修订，也不计入 grade（不触发候选选优），但必须随结果返回供上层记债
        audit.setEnabled(false);
        chapterContent.setContent("他喉结滚动，没接话。她转身要走，他又喉结滚动了一下。");

        GateResult result = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 1, null);

        assertTrue(result.unresolvedBlocking().isEmpty(), "程度问题不再进 BLOCKING 清单");
        assertEquals(GateResult.PassGrade.CLEAN_PASS, result.grade(),
                "文风 MINOR 不参与 grade 推导，不应变成低置信通过");
        assertEquals(1, result.mechanicalMinor().size(), "降档项须随结果返回供记债/观测");
        assertEquals("MINOR", result.mechanicalMinor().get(0).getSeverity());
        assertTrue(result.mechanicalMinor().get(0).getEvidence().contains("喉结滚动×2"));
        verify(chapterReviseService, never()).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    @Test
    void styleClean_noLlmAuditIssues_returnsEmpty() {
        // 干净正文：机械门禁与 LLM 审校均零命中，不触发修订
        chapterContent.setContent("他推开门，看见桌上的信。信封没有落款，只有一枚烧焦的蜡印。");
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder().build());

        assertTrue(qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null)
                .unresolvedBlocking().isEmpty());
        verify(chapterReviseService, never()).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    @Test
    void blocking_reviseThrows_keepsOriginal_returnsBlockingAndRecordsSample() {
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any())).thenReturn(blockingResult());
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenThrow(new RuntimeException("修订服务爆炸"));

        GateResult result =
                qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals(1, result.unresolvedBlocking().size());
        assertEquals("原文", chapterContent.getContent());
        verify(auditSampleService).record(any(), anyInt(), any(), anyString(), anyList(), anyInt(), any(), anyString());
    }

    @Test
    void secrecyKeywordLeak_isBlocking_evenWhenAuditClean() {
        // 伏笔保密边界：已埋未揭伏笔的谜底关键词逐字命中即 BLOCKING（修订关闭时直接成质量债）
        chapterContent.setContent("他握紧怀中的旧玉佩，忽然想起古书上的话——那枚玉佩实为关键凭证。");
        when(chapterMemoryService.buildSecrecyGuard(anyList(), any())).thenReturn(new ChapterMemoryService.SecrecyGuard(
                List.of("那枚玉佩实为关键凭证"), "【本章禁泄清单】……"));
        audit.setEnabled(false);
        revise.setEnabled(false);

        GateResult result = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 1, null);

        assertEquals(1, result.unresolvedBlocking().size());
        assertEquals("foreshadow", result.unresolvedBlocking().get(0).getDimension());
        assertTrue(result.unresolvedBlocking().get(0).getEvidence().contains("那枚玉佩实为关键凭证×1"));
        verify(chapterAuditService, never()).auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
    }

    @Test
    void secrecyGuard_promptBlock_passedToAuditAndRevise() {
        // 禁泄 prompt 块要同时注入审校（判变相泄露）与修订（防修订引入泄露）
        when(chapterMemoryService.buildSecrecyGuard(anyList(), any())).thenReturn(new ChapterMemoryService.SecrecyGuard(
                List.of("事故背后另有主使"), "【本章禁泄清单】事故背后另有主使"));
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), anyString(), any(), any()))
                .thenReturn(AuditResultEntity.builder().build());
        audit.setEnabled(true);

        qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        ArgumentCaptor<AuditEvidence> evidence = ArgumentCaptor.forClass(AuditEvidence.class);
        ArgumentCaptor<String> guard = ArgumentCaptor.forClass(String.class);
        verify(chapterAuditService).auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(),
                guard.capture(), any(), evidence.capture());
        assertTrue(evidence.getValue().secrecyPrompt().contains("【本章禁泄清单】"));
        assertEquals(List.of("事故背后另有主使"), evidence.getValue().secrecyTerms());
        assertFalse(guard.getValue().contains("【本章禁泄清单】"));
    }

    @Test
    void registerContract_sharedWithWriter_andPreservesAuthorScopeInAuditAndRevision() {
        StoryContextEntity context = StoryContextEntity.builder().theme("玄幻")
                .style("细腻思辨，允许完整内心讲述").perspective("第三人称限知")
                .tone("沉静克制").build();
        command.setStoryContextEntity(context);
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(blockingResult());
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(false).reason("待核实事实").build(), null));
        revise.setMaxAttempts(1);

        qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        ArgumentCaptor<String> auditGuard = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> revisionContext = ArgumentCaptor.forClass(String.class);
        verify(chapterAuditService).auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), auditGuard.capture(), any(), any());
        verify(chapterReviseService).revise(any(), any(), any(), anyList(), any(), revisionContext.capture(), any(), anyInt(), any());
        for (String prompt : List.of(auditGuard.getValue(), revisionContext.getValue())) {
            assertTrue(prompt.contains("【语言与时代语域检查】"), "保留旧标题兼容");
            assertTrue(prompt.contains(WritingContractPolicy.renderRegister(context)));
            assertTrue(prompt.contains(WritingContractPolicy.renderEditorialScope()));
            assertFalse(prompt.contains("修订时必须改写为角色可观察的动作、物件、生活经验和口语"));
        }
    }

    @Test
    void lowPlanCoverage_injectsAdherenceHintIntoAuditGuard() {
        // 大纲偏离检测：覆盖率 < 60% 时给审校注入加审预警（不直接 BLOCKING）
        item.setKeyEvents(List.of("小陈在藏经阁偶得上古残卷", "陆瑶察觉宗门长老的异动"));
        chapterContent.setContent("他推开门，看见桌上的信。信封没有落款，只有一枚烧焦的蜡印。");
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder().build());
        audit.setEnabled(true);

        qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        verify(chapterAuditService).auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(),
                contains("【计划覆盖预警】"), any(), any());
    }

    @Test
    void goodPlanCoverage_noAdherenceHint() {
        // 覆盖率达标（含 4 字以上公共片段视为覆盖）不注入预警
        item.setKeyEvents(List.of("小陈在藏经阁偶得上古残卷"));
        chapterContent.setContent("小陈在藏经阁偶得上古残卷，指尖抚过封皮上斑驳的纹路。");
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder().build());
        audit.setEnabled(true);

        qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        verify(chapterAuditService).auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(),
                org.mockito.AdditionalMatchers.not(contains("【计划覆盖预警】")), any(), any());
    }

    @Test
    void noKeyEvents_noAdherenceHint() {
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder().build());
        audit.setEnabled(true);

        qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        // guard 可能合法携带其它预警（如密度预警），只断言不含计划覆盖预警
        verify(chapterAuditService).auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(),
                org.mockito.AdditionalMatchers.not(contains("【计划覆盖预警】")), any(), any());
    }

    @Test
    void chapterSummaryEntityNullContent_safeReturn() {
        // 正文为 null 的防御路径：机械门禁全跳过，审校调用携带 null 内容
        ChapterContentEntity empty = ChapterContentEntity.builder().chapterNo(1).title("t").content(null).build();
        audit.setEnabled(false);

        GateResult result = qualityGate.auditAndReviseIfEnabled(command, item, empty, List.of(), styleStat, 1, null);

        assertTrue(result.unresolvedBlocking().isEmpty());
    }

    /** 无声明的低对白只是观测，不据此新增对白任务或判断不成戏。 */
    @Test
    void dialogueDensityCollapse_isObservationWithoutQuotaOrDramaticVerdict() {
        audit.setEnabled(false);
        // 有效字只数中文/字母/数字（不含标点），故这里堆够 800 才能进入坍缩判定
        StringBuilder longText = new StringBuilder("他把信纸摊开，折好，塞进信封，指腹把折痕压平。");
        for (int i = 0; i < 50; i++) {
            // 句中加入序号：只为凑足密度判定所需篇幅，不得整句重复（否则会撞章内重复检测）
            longText.append("桌面上只剩算术本和一张报名表复印件，红章露出半截，页角写着第").append(i).append("行批注。");
        }
        longText.append("「明天寄。」");
        chapterContent.setContent(longText.toString());

        GateResult result = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 96, null);

        assertTrue(result.unresolvedBlocking().isEmpty());
        ChapterIssueEntity observation = result.mechanicalMinor().stream()
                .filter(i -> i.getDescription() != null && i.getDescription().contains("对白轮次观测"))
                .findFirst().orElseThrow();
        assertEquals("MINOR", observation.getSeverity());
        assertTrue(observation.getSuggestion().contains("不要求补量"));
        assertFalse(observation.getSuggestion().contains("≥2"));
        assertFalse(observation.getSuggestion().contains("交锋"));
        assertFalse(observation.getDescription().contains("不是戏"));
        verify(chapterReviseService, never()).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    /** 反向：对白密度正常时不得误报（宁可漏报不误伤，与 DialogueRatioPolicy 其它检测同款） */
    @Test
    void healthyDialogueDensity_isNotRecordedAsDebt() {
        audit.setEnabled(false);
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            text.append("「你明天去邮局吗。」「去。」「那我也去。」「行。」");
        }
        chapterContent.setContent(text.toString());

        GateResult result = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 96, null);

        assertTrue(result.mechanicalMinor().stream()
                        .noneMatch(i -> i.getDescription() != null
                                && i.getDescription().contains("对白轮次观测")),
                "对白密度正常时不应记债：" + result.mechanicalMinor());
    }

    /** 词面缺失只能提示语义核验，不是场景遗漏的事实裁决。 */
    @Test
    void declaredDialogueScenes_lexicalMissing_doesNotBecomeBlocking() {
        audit.setEnabled(false);
        revise.setEnabled(false);
        item.setDialogueScenes(List.of(
                "角色甲：「既然记着，这个也记上。」",
                "角色乙：「嗯。」"));
        StringBuilder longText = new StringBuilder("他把信纸摊开，折好，塞进信封，指腹把折痕压平。");
        for (int i = 0; i < 50; i++) {
            // 句中加入序号：只为凑足密度判定所需篇幅，不得整句重复（否则会撞章内重复检测）
            longText.append("桌面上只剩算术本和一张报名表复印件，红章露出半截，页角写着第").append(i).append("行批注。");
        }
        longText.append("「既然记着，这个也记上。」");
        chapterContent.setContent(longText.toString());

        GateResult result = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 110, null);

        assertTrue(result.unresolvedBlocking().isEmpty(), "低密度加词面未命中也不能证明场景缺失");
        ChapterIssueEntity observation = result.mechanicalMinor().stream()
                .filter(i -> i.getDescription() != null && i.getDescription().contains("对白轮次观测"))
                .findFirst().orElseThrow();
        assertTrue(observation.getEvidence().contains("词面未匹配 1 条"));
        assertTrue(observation.getSuggestion().contains("语义核验"));
        assertFalse(observation.getSuggestion().contains("必须补回"));
        verify(chapterReviseService, never()).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    /** 已兑现的短对白不能只因轮次少而被强制扩写。 */
    @Test
    void declaredDialogueScenes_allDelivered_lowDensity_doesNotRequireExtending() {
        audit.setEnabled(false);
        revise.setEnabled(false);
        item.setDialogueScenes(List.of(
                "角色甲：「既然记着，这个也记上。」",
                "角色乙：「嗯。」"));
        StringBuilder longText = new StringBuilder("他把信纸摊开，折好，塞进信封，指腹把折痕压平。");
        for (int i = 0; i < 50; i++) {
            // 句中加入序号：只为凑足密度判定所需篇幅，不得整句重复（否则会撞章内重复检测）
            longText.append("桌面上只剩算术本和一张报名表复印件，红章露出半截，页角写着第").append(i).append("行批注。");
        }
        longText.append("「既然记着，这个也记上。」").append("「嗯。」");
        chapterContent.setContent(longText.toString());

        GateResult result = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 110, null);

        assertTrue(result.unresolvedBlocking().isEmpty());
        assertTrue(result.mechanicalMinor().stream().noneMatch(i -> i.getSuggestion() != null
                && (i.getSuggestion().contains("扩写成有来有回") || i.getSuggestion().contains("必须补回"))));
        verify(chapterReviseService, never()).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    @Test
    void dialogueLexicalMismatch_canBeEquivalentWithoutBlocking() {
        audit.setEnabled(true);
        item.setDialogueScenes(List.of("甲：“今日在此等候，勿去别处。”"));
        StringBuilder content = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            content.append("天边的暮色沿墙缓慢落下，屋里的人想起旧日来信，重新读到第")
                    .append(i).append("行便停住。\n");
        }
        content.append("甲说：“这一天都别离开这里。”");
        chapterContent.setContent(content.toString());
        assertEquals(1, DialoguePresencePolicy.missingScenes(item.getDialogueScenes(), content.toString()).size(),
                "等价改写刻意不命中词面规则");
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder().issues(List.of()).build());

        GateResult result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);
        assertTrue(result.unresolvedBlocking().isEmpty());
        verify(chapterAuditService).auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
        verify(chapterReviseService, never()).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    /** 声明了对话场景、密度也健康（写手等价改写/加戏）→ 不得误报：密度不作事件裁决 */
    @Test
    void declaredDialogueScenes_healthyDensity_noDebt() {
        audit.setEnabled(false);
        item.setDialogueScenes(List.of("角色己：「这题我一个人做不完，你来补后半段。」"));
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 70; i++) {
            text.append("「你明天去邮局吗。」「去。」「那我也去。」「行。」");
        }
        chapterContent.setContent(text.toString());

        GateResult result = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 108, null);

        assertTrue(result.unresolvedBlocking().isEmpty(),
                "密度健康时台词改写不应升级：" + result.unresolvedBlocking());
        assertTrue(result.mechanicalMinor().stream()
                        .noneMatch(i -> i.getDescription() != null
                                && i.getDescription().contains("对白轮次观测")));
    }

    /** 过渡章豁免对声明场景同样生效：过渡章本就该短，不因声明了对话而升级 */
    @Test
    void transitionChapter_withDeclaredScenes_stillExempt() {
        audit.setEnabled(false);
        item.setChapterType(cn.novel.yonren.types.enums.ChapterType.TRANSITION);
        item.setDialogueScenes(List.of("角色乙：「嗯。」"));
        StringBuilder longText = new StringBuilder("他把信纸摊开，折好，塞进信封，指腹把折痕压平。");
        for (int i = 0; i < 50; i++) {
            // 句中加入序号：只为凑足密度判定所需篇幅，不得整句重复（否则会撞章内重复检测）
            longText.append("桌面上只剩算术本和一张报名表复印件，红章露出半截，页角写着第").append(i).append("行批注。");
        }
        chapterContent.setContent(longText.toString());

        GateResult result = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 109, null);

        assertTrue(result.unresolvedBlocking().isEmpty());
        assertTrue(result.mechanicalMinor().stream()
                        .noneMatch(i -> i.getDescription() != null
                                && i.getDescription().contains("对白轮次观测")),
                "过渡章豁免优先于声明升级：" + result.mechanicalMinor());
    }

    /** 真正缺失由已有语义审校确认；修订兑现后，低轮次观测不能阻止闭环。 */
    @Test
    void semanticallyMissingDialogue_repairClosesLoopDespiteLowDensity() {
        audit.setEnabled(true);
        revise.setEnabled(true);
        revise.setMaxAttempts(1);
        item.setDialogueScenes(List.of("角色乙：「嗯。」"));
        StringBuilder original = new StringBuilder();
        for (int i = 0; i < 50; i++) {
            original.append("桌面上只剩习题册和一张报名表复印件，红章露出半截，页角写着第")
                    .append(i).append("行批注。\n");
        }
        original.append("「既然记着，这个也记上。」");
        chapterContent.setContent(original.toString());
        String repaired = original + "\n「嗯。」";
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder().issues(List.of(ChapterIssueEntity.builder()
                        .dimension("plan-adherence").severity("BLOCKING")
                        .description("场景要求乙明确接受任务，但正文没有其回应或接受结果")
                        .evidence("甲提出任务后直接离开，乙未回应").build())).build());
        when(chapterAuditService.verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt()))
                .thenReturn(new ChapterAuditService.FixVerification(List.of(), false));
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).reason("补回任务接受结果").build(),
                        ChapterContentEntity.builder().chapterNo(1).content(repaired).build()));

        GateResult result = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 110, null);

        assertTrue(result.unresolvedBlocking().isEmpty());
        assertEquals(repaired, chapterContent.getContent());
        assertEquals("原标题", chapterContent.getTitle());
        verify(chapterAuditService).verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt());
        verify(chapterReviseService).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
        verify(auditSampleService, never()).record(any(), anyInt(), any(), anyString(), anyList(), anyInt(), any(), anyString());
    }


    // ==================== 移植自旧系统的闸门用例 ====================

    /** 坍缩底线的边界：800 字正好达标（不小于），799 低于底线必判（修订关闭时记债） */
    @Test
    void collapseFloor_boundaryIsInclusive() {
        audit.setEnabled(false);
        audit.setEnforceMinimumChapterLength(true);
        // 验证坍缩底线本身，须显式打开（setUp 默认关闭以驱动其它分支）
        audit.setEnforceCollapseFloor(true);
        revise.setEnabled(false);

        chapterContent.setContent("字".repeat(800));
        assertTrue(qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null)
                .unresolvedBlocking().isEmpty(), "800 字正好达标，不得判坍缩");

        chapterContent.setContent("字".repeat(799));
        assertFalse(qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null)
                .unresolvedBlocking().isEmpty(), "799 字低于底线，必须判坍缩");
    }

    /**
     * 篇幅坍缩硬底线：有效字低于 800 时记 BLOCKING 并进入修订，不能只看旧问题已修复。
     */
    @Test
    void collapsedChapter_isBlocking_andDrivesRevision() {
        audit.setEnforceMinimumChapterLength(true);
        // 坍缩底线是独立开关：本用例专门验证它，须显式打开（setUp 默认关闭以驱动其它分支）
        audit.setEnforceCollapseFloor(true);
        revise.setEnabled(true);
        chapterContent.setContent("字".repeat(674));
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder().issues(List.of()).build());
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(false).reason("修订未通过采纳闸门").build(),
                        null));

        GateResult result =
                qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 136, null);

        assertTrue(result.unresolvedBlocking().stream()
                        .anyMatch(i -> i.getDescription() != null && i.getDescription().contains("篇幅坍缩")),
                "674 字必须记篇幅坍缩 BLOCKING：" + result.unresolvedBlocking());
        verify(chapterReviseService, atLeastOnce()).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    /**
     * 修订后仍坍缩的稿件不能因旧 BLOCKING 已修复而闭环放行。
     */
    @Test
    void collapsedRevision_isNotAcceptedAsClosed() {
        audit.setEnforceMinimumChapterLength(true);
        // 复测的是“坍缩硬底线”，必须按它自己的开关（与 1500 参考线告警是两个独立开关）
        audit.setEnforceCollapseFloor(true);
        revise.setMaxAttempts(1);
        revise.setEnabled(true);
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(blockingResult());
        when(chapterAuditService.verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt()))
                .thenReturn(new ChapterAuditService.FixVerification(List.of(), false));
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).reason("修订稿通过采纳闸门").build(),
                        ChapterContentEntity.builder().chapterNo(1).title("修订标题")
                                .content("字".repeat(674)).build()));

        GateResult result =
                qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 136, null);

        assertFalse(result.unresolvedBlocking().isEmpty(),
                "修订稿 674 字仍坍缩，不得当作闭环放行");
        assertTrue(result.unresolvedBlocking().stream()
                        .anyMatch(i -> i.getDescription() != null && i.getDescription().contains("篇幅坍缩")),
                "必须带篇幅坍缩 BLOCKING：" + result.unresolvedBlocking());
    }

    @Test
    void directModeFullRewriteRunsSingleVerifyWithoutSecondScalpelPass() {
        when(storyProperties.getWriterContextMode()).thenReturn(StoryProperties.WriterContextMode.DIRECT);
        revise.setMaxAttempts(1);
        revise.setEnabled(true);
        command.setStoryVO(new StoryVO());

        String rewritten = "他转身合上木门。" + distinctNarration(46);
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(blockingResult());
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).fullRewrite(true).reason("完整重写").build(),
                        ChapterContentEntity.builder().chapterNo(1).title("新标题").content(rewritten).build()));
        when(chapterAuditService.verifyFixes(any(), any(), eq(rewritten), anyList(), any(), any(), anyInt()))
                .thenReturn(new ChapterAuditService.FixVerification(List.of(), false));

        GateResult result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);

        assertTrue(result.unresolvedBlocking().isEmpty());
        assertEquals(rewritten, chapterContent.getContent());
        verify(chapterAuditService, times(1)).verifyFixes(any(), any(), eq(rewritten), anyList(), any(), any(), anyInt());
    }

    private static String distinctNarration(int sentences) {
        StringBuilder text = new StringBuilder();
        for (int i = 1; i <= sentences; i++) {
            text.append("第").append(i).append("块石板被雨水打湿，巷口铁牌跟着晃了一声。");
        }
        return text.toString();
    }

    @Test
    void monotonicGuard_rollsBackWhenRevisionCollapsesOrLeaksChapterRef() {
        revise.setMaxAttempts(1);
        audit.setEnforceCollapseFloor(true);
        String healthyOriginal = ParagraphStructurePolicy.reparagraph(distinctNarration(45));
        chapterContent.setContent(healthyOriginal);

        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(blockingResult());
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).reason("误删正文").build(),
                        ChapterContentEntity.builder().chapterNo(1).title("新标题").content("太短了。").build()));
        when(chapterAuditService.verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt()))
                .thenReturn(new ChapterAuditService.FixVerification(List.of(), false));

        GateResult collapsedResult = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 1, null);
        assertEquals(healthyOriginal, chapterContent.getContent(), "原本未坍缩的原稿被改坍缩后应撤回保留原稿");
        assertFalse(collapsedResult.unresolvedBlocking().isEmpty());

        // 新增章节编号泄露同样撤回
        String leakedRevision = healthyOriginal + "他在第一章的记录里见过这名号。";
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).reason("改写").build(),
                        ChapterContentEntity.builder().chapterNo(1).title("新标题").content(leakedRevision).build()));
        qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);
        assertEquals(healthyOriginal, chapterContent.getContent(), "修订新引入章节编号泄露应撤回保留原稿");
    }

    @Test
    void scopedMechanicalPatchThatIntroducesAFactConflictKeepsOriginal() {
        revise.setMaxAttempts(1);
        audit.setEnforceCollapseFloor(true);
        String body = ParagraphStructurePolicy.reparagraph(distinctNarration(45));
        String polluted = body + "他想起第12章的事，药方一直在自己手里。";
        String patched = body + "他想起当时的事，药方早已交给师兄。";
        chapterContent.setContent(polluted);
        var original = new ChapterManuscript(1, chapterContent.getTitle(), polluted);
        var context = new cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext(null, null, original);
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder().issues(List.of()).build());
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).fullRewrite(false).build(),
                        ChapterContentEntity.builder().chapterNo(1).title("第1章").content(patched).build()));
        when(chapterAuditService.verifyFixes(any(), any(), eq(patched), anyList(), any(), any(), anyInt(),
                any(), anyList(), any(), any(AuditEvidence.class)))
                .thenReturn(new ChapterAuditService.FixVerification(List.of(), false, null, true));

        qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null, context);

        verify(chapterAuditService).verifyFixes(any(), any(), eq(patched), anyList(), any(), any(), anyInt(),
                any(), anyList(), any(), any(AuditEvidence.class));
        assertEquals(polluted, chapterContent.getContent());
    }

    @Test
    void pureMechanicalPatchClearedSkipsLlmVerifyFixes() {
        revise.setMaxAttempts(1);
        audit.setEnforceCollapseFloor(true);
        String polluted = ParagraphStructurePolicy.reparagraph(distinctNarration(45)) + "他想起第12章的事。";
        String cleaned = ParagraphStructurePolicy.reparagraph(distinctNarration(45)) + "他想起十二天前的事。";
        chapterContent.setContent(polluted);

        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder().issues(List.of()).build());
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).fullRewrite(false).reason("清理章节号").build(),
                        ChapterContentEntity.builder().chapterNo(1).title("第1章").content(cleaned).build()));

        GateResult result = qualityGate.auditAndReviseIfEnabled(
                command, item, chapterContent, List.of(), styleStat, 1, null);

        assertTrue(result.unresolvedBlocking().isEmpty());
        assertEquals(cleaned, chapterContent.getContent());
        verify(chapterAuditService, org.mockito.Mockito.never())
                .verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt());
    }

    @Test
    void scopedVerifyFixesStillReceivesFullLedgerPrompt_notScopedExcerpt() {
        revise.setMaxAttempts(1);
        audit.setEnforceCollapseFloor(true);
        String body = ParagraphStructurePolicy.reparagraph(distinctNarration(45));
        String polluted = body + "他在药园拾起黑玉牌。";
        String patched = body + "他在药园拾起青玉牌。";
        chapterContent.setContent(polluted);
        var original = new ChapterManuscript(1, chapterContent.getTitle(), polluted);
        var context = new cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext(null, null, original);
        when(chapterMemoryService.renderLedgerPrompt(anyList(), any())).thenReturn("- 角色甲：从未交出未涉事账本项X。");
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(blockingResult());
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).fullRewrite(false).build(),
                        ChapterContentEntity.builder().chapterNo(1).title("第1章").content(patched).build()));
        when(chapterAuditService.verifyFixes(any(), any(), eq(patched), anyList(), anyString(), any(), anyInt(),
                any(), anyList(), any(), any(AuditEvidence.class)))
                .thenReturn(new ChapterAuditService.FixVerification(List.of(), false));

        qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null, context);

        var ledgerCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(chapterAuditService).verifyFixes(any(), any(), eq(patched), anyList(), ledgerCaptor.capture(), any(), anyInt(),
                any(), anyList(), any(), any(AuditEvidence.class));
        assertTrue(ledgerCaptor.getValue().contains("从未交出未涉事账本项X"), "修订复核必须拿到完整账本，不能盲区漏检");
    }

    @Test
    void fullRewriteWithoutWriterContextStillRunsVerifyFixes_andMonotonicGuardShortCircuitsBeforeVerify() {
        revise.setMaxAttempts(1);
        audit.setEnforceCollapseFloor(true);
        String healthyOriginal = ParagraphStructurePolicy.reparagraph(distinctNarration(45));
        chapterContent.setContent(healthyOriginal);

        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(blockingResult());
        // 场景 A：整章重写 (fullRewrite=true) 即使无 writerContext 也必走复核
        String rewritten = ParagraphStructurePolicy.reparagraph(distinctNarration(45)) + "尾声收拢。";
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).fullRewrite(true).reason("重写").build(),
                        ChapterContentEntity.builder().chapterNo(1).title("第1章").content(rewritten).build()));
        when(chapterAuditService.verifyFixes(any(), any(), eq(rewritten), anyList(), any(), any(), anyInt()))
                .thenReturn(new ChapterAuditService.FixVerification(List.of(), false));

        qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);
        verify(chapterAuditService).verifyFixes(any(), any(), eq(rewritten), anyList(), any(), any(), anyInt());

        // 场景 B：前置单调守卫直接拦截坍缩稿，一次也不调 verifyFixes
        org.mockito.Mockito.clearInvocations(chapterAuditService);
        chapterContent.setContent(healthyOriginal);
        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(blockingResult());
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).fullRewrite(true).reason("误删").build(),
                        ChapterContentEntity.builder().chapterNo(1).title("第1章").content("过短。").build()));

        qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 1, null);
        assertEquals(healthyOriginal, chapterContent.getContent());
        verify(chapterAuditService, org.mockito.Mockito.never())
                .verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt());
    }

    @Test
    void dueMechanismRejectsSingleFillerOrArrayMissingEvidenceWithoutDeferringOrRewriting() {
        var gateway = setUpMechanismAudit();
        command.getStoryVO().getFeatures().setCheatMechanismName("回声寻路\n每夜仅可用一次");
        chapterContent.setContent("她翻到旧书里写的字迹，却没动用能力，只是静等天亮。");
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn(
                """
                {"issues":[],"mechanismUsage":{"status":"USED","evidence":"的"}}
                """,
                """
                {"issues":[],"mechanismUsage":{"status":"MISSING","evidence":["她翻到旧书里写的字迹"],"reason":"未使用能力"}}
                """);

        var first = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 3, null);
        assertEquals(MechanismUsageReview.Status.UNKNOWN, first.mechanismUsageReview().status());
        assertNull(first.mechanismUsageReview().usedFor(ChapterManuscript.of(chapterContent)));
        assertTrue(first.unresolvedBlocking().isEmpty());

        var second = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(), styleStat, 3, null);
        assertEquals(MechanismUsageReview.Status.UNKNOWN, second.mechanismUsageReview().status());
        assertTrue(second.unresolvedBlocking().isEmpty());
        verify(chapterReviseService, never()).revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any());
    }

    @Test
    void mainstreamCurlyQuotes_honorsAuthorExplicitPreferencesAndHistoryBaseline() {
        List<String> curlyLines = java.util.Collections.nCopies(12, "“先看清单。”");
        List<String> cornerLines = java.util.Collections.nCopies(12, "「先看清单。」");
        StyleStatEntity curlyHistory = StyleStatEntity.builder().usedDialogueLines(curlyLines).build();
        StyleStatEntity cornerHistory = StyleStatEntity.builder().usedDialogueLines(cornerLines).build();

        // 1. 作者显式约定直角引号，即使无历史或历史为弯引号也返回 FALSE
        StoryContextEntity preferCorner = StoryContextEntity.builder().style("使用直角引号「」").build();
        assertEquals(Boolean.FALSE, QualityGate.mainstreamCurlyQuotes(preferCorner, curlyHistory));
        assertEquals(Boolean.FALSE, QualityGate.mainstreamCurlyQuotes(preferCorner, null));

        assertEquals(Boolean.TRUE, QualityGate.mainstreamCurlyQuotes(
                StoryContextEntity.builder().style("对白不得使用直角引号").build(), cornerHistory));
        assertEquals(Boolean.FALSE, QualityGate.mainstreamCurlyQuotes(
                StoryContextEntity.builder().style("不要用中文双引号，改用直角引号").build(), curlyHistory));
        assertEquals(Boolean.FALSE, QualityGate.mainstreamCurlyQuotes(
                StoryContextEntity.builder().style("讨论过直角引号和弯引号的区别").build(), cornerHistory));

        // 2. 作者显式约定弯引号，即使历史为直角引号也返回 TRUE
        StoryContextEntity preferCurly = StoryContextEntity.builder().style("改用中文双引号“”").build();
        assertEquals(Boolean.TRUE, QualityGate.mainstreamCurlyQuotes(preferCurly, cornerHistory));

        StoryContextEntity overrideToCurly = StoryContextEntity.builder()
                .storyAuthoring(new StoryAuthoringSnapshot(
                        StoryAuthoringSnapshot.SCHEMA_VERSION, "r1", "h1", 1,
                        java.util.Map.of("排版规则", "后续章节不用直角引号"), List.of(), null))
                .build();
        assertEquals(Boolean.TRUE, QualityGate.mainstreamCurlyQuotes(overrideToCurly, cornerHistory));

        // 3. 作者未指定：稳定直角引号历史基线（>= 80%）返回 FALSE；混合过渡历史或无历史回落 TRUE
        assertEquals(Boolean.FALSE, QualityGate.mainstreamCurlyQuotes(new StoryContextEntity(), cornerHistory));
        List<String> mixedLines = new java.util.ArrayList<>();
        mixedLines.addAll(java.util.Collections.nCopies(5, "「走吧。」"));
        mixedLines.addAll(java.util.Collections.nCopies(5, "“走吧。”"));
        StyleStatEntity mixedHistory = StyleStatEntity.builder().usedDialogueLines(mixedLines).build();
        assertEquals(Boolean.TRUE, QualityGate.mainstreamCurlyQuotes(new StoryContextEntity(), mixedHistory));
        assertEquals(Boolean.TRUE, QualityGate.mainstreamCurlyQuotes(null, null));
    }

    @Test
    void quoteStyleDrift_acceptsCornerQuotesWhenAuthorExplicitlyConfigured() {
        StoryContextEntity cornerRule = StoryContextEntity.builder().style("采用「」引号").build();
        Boolean mainstreamCurly = QualityGate.mainstreamCurlyQuotes(cornerRule, null);
        assertEquals(Boolean.FALSE, mainstreamCurly);

        String cornerProse = ("他推开档案室木门，低声道：「先把去年的台账找出来，我们再核对一遍数字。」\n").repeat(30);
        assertTrue(DialogueRatioPolicy.checkQuoteStyleDrift(cornerProse, "normal", mainstreamCurly).isEmpty(),
                "作者约定直角引号时，全篇使用「」不得误报漂移");

        String curlyProse = ("他推开档案室木门，低声道：“先把去年的台账找出来，我们再核对一遍数字。”\n").repeat(30);
        List<ChapterIssueEntity> driftIssues = DialogueRatioPolicy.checkQuoteStyleDrift(
                curlyProse, "normal", mainstreamCurly);
        assertEquals(1, driftIssues.size());
        assertTrue(driftIssues.get(0).getDescription().contains("引号风格漂移"));
        assertTrue(driftIssues.get(0).getSuggestion().contains("「」"));
    }

    @Test
    void auditAndReviseHydrateValidShortFactsAndHideStaleFactsWhilePreservingPlanHash(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        enableDelivery(Mode.OBSERVE);
        revise.setEnabled(false);
        var repo = mock(cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(qualityGate, "storyRepository", repo);
        ChapterContentEntity ch1 = ChapterContentEntity.builder().chapterNo(1).title("前夜")
                .content("沈砚在药铺柜台收到一枚铜牌。").build();
        String ch1Hash = ChapterManuscript.of(ch1).hash();
        when(repo.readChapter(tmp, 1)).thenReturn(ch1);

        ChapterSummaryEntity summary1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ch1Hash)
                .summary("沈砚拿到铜牌。")
                .itemStates(List.of(new ChapterSummaryEntity.StateEntry("铜牌", "在沈砚手中", "沈砚在药铺柜台收到一枚铜牌。")))
                .build();
        cn.novel.yonren.domain.novel.model.valobj.plan.FactReference shortValid =
                new cn.novel.yonren.domain.novel.model.valobj.plan.FactReference("ITEM", null, null, "铜牌", "在沈砚手中", null);
        cn.novel.yonren.domain.novel.model.valobj.plan.FactReference staleRef =
                new cn.novel.yonren.domain.novel.model.valobj.plan.FactReference("ITEM", 1, "expired-hash", "旧玉佩", "在库房", "沈砚锁起旧玉佩");

        ChapterPlanItemEntity v2Item = ChapterPlanItemEntity.builder()
                .chapterNo(2)
                .schemaVersion(2)
                .title("第二日")
                .goal("带铜牌离开")
                .endingHook("巷口马车停稳")
                .scenes(List.of(new cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan(
                        "s1", List.of("沈砚"), "验证铜牌", "街口有人盘查",
                        List.of(shortValid, staleRef), "通过盘查", "推进", List.of(), "街口", "清晨")))
                .build();
        String expectedRawPlanHash = DeliveryReviewPolicy.contract(v2Item).planHash();

        chapterContent.setChapterNo(2);
        chapterContent.setTitle("第二日");
        chapterContent.setContent("沈砚掏出铜牌通过街口盘查，来到巷口看见一辆马车稳稳停在青石板旁。");
        String deliveryAuditJson = """
                {"issues":[],"deliveryChecks":[
                  {"targetId":"scene:s1","sceneId":"s1","verdict":"PASS","planField":"outcome","planEvidence":"通过盘查",
                   "evidence":"沈砚掏出铜牌通过街口盘查","reason":"已通过盘查","repair":null,"failureType":null}
                ]}
                """;
        LlmGateway llm = installRealAudit(deliveryAuditJson);

        GateResult result = qualityGate.auditAndReviseIfEnabled(command, v2Item, chapterContent,
                List.of(summary1), styleStat, 2, tmp);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llm).complete(any(), captor.capture());
        String auditPrompt = captor.getValue().getUserPrompt();
        assertTrue(auditPrompt.contains("铜牌：在沈砚手中（沈砚在药铺柜台收到一枚铜牌。）"), "有效简写引用应补全并与写手同口径渲染：" + auditPrompt);
        assertFalse(auditPrompt.contains("旧玉佩"), "被写手剔除的过期前提绝不能被审校渲染为入场前提：" + auditPrompt);
        assertEquals(2, v2Item.getScenes().get(0).entryStates().size(), "原始计划不得被原地改写");
        assertTrue(result.deliveryReview().passed());
        assertEquals(expectedRawPlanHash, result.deliveryReview().planHash(), "交付验收 planHash 必须严格绑定原始计划");
    }

    @Test
    void auditAndRevise_blocksImmediateMorningRestartAndBoundaryClashThenAcceptsFixedOpening() {
        audit.setEnabled(true);
        revise.setEnabled(true);
        revise.setMaxAttempts(1);

        ChapterSummaryEntity prev = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .characterStates(List.of(new ChapterSummaryEntity.StateEntry("陆远山", "捏着集资传单", "陆远山捏着集资传单")))
                .build();
        item.setChapterNo(2);
        item.setCharacters(List.of("陆瑾瑜", "陆远山"));
        item.setContinuity(cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.builder()
                .mode(cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ContinuityMode.IMMEDIATE)
                .deltaDays(0)
                .carryoverAnchor("陆远山捏着集资传单")
                .openingMove(cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.OpeningMove.DIALOGUE_FIRST)
                .build());

        styleStat.setRecentOpenings(List.of("晨光透过糊着旧报纸的木格窗棂，煤球炉刚生火时的硫磺味浮动在屋里。"));
        chapterContent.setChapterNo(2);
        chapterContent.setTitle("再议单子");
        chapterContent.setContent("晨光透过糊着报纸的窗棂，煤球炉刚生起火，空气里浮动着硫磺味。\n\n院子里传来扫帚声，没人提起昨晚的事。");

        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder().issues(List.of()).build());
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).reason("改为紧承上章对白开篇").build(),
                        ChapterContentEntity.builder().chapterNo(2).title("再议单子")
                                .content("“爸，这单子你真打算明天交上去？”陆瑾瑜盯着陆远山捏在指间的集资传单。\n\n陆远山把传单折好：“先去厂里问清楚再说。”")
                                .build()));
        when(chapterAuditService.verifyFixes(any(), any(), any(), anyList(), any(), any(), anyInt(), any(), anyList(), any(), any()))
                .thenReturn(new ChapterAuditService.FixVerification(List.of(), false, null));

        GateResult result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(prev), styleStat, 2, null);

        assertEquals(GateResult.PassGrade.REVISED_PASS, result.grade());
        assertTrue(result.unresolvedBlocking().isEmpty());
        assertTrue(chapterContent.getContent().startsWith("“爸，这单子你真打算明天交上去？”"));
    }

    @Test
    void auditAndRevise_monotonicGuardRejectsRevisionThatIntroducesImmediateBreak() {
        audit.setEnabled(true);
        revise.setEnabled(true);
        revise.setMaxAttempts(1);

        ChapterSummaryEntity prev = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .characterStates(List.of(new ChapterSummaryEntity.StateEntry("陆远山", "捏着集资传单", "陆远山捏着集资传单")))
                .build();
        item.setChapterNo(2);
        item.setCharacters(List.of("陆瑾瑜", "陆远山"));
        item.setContinuity(cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.builder()
                .mode(cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ContinuityMode.IMMEDIATE)
                .deltaDays(0)
                .carryoverAnchor("陆远山捏着集资传单")
                .openingMove(cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.OpeningMove.DIALOGUE_FIRST)
                .build());

        String validOriginal = "“爸，这单子你别急着签。”陆瑾瑜拉住陆远山攥着集资传单的手腕。";
        chapterContent.setChapterNo(2);
        chapterContent.setTitle("第二章");
        chapterContent.setContent(validOriginal);

        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(blockingResult());
        when(chapterReviseService.revise(any(), any(), any(), anyList(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new ChapterReviseService.ReviseResult(
                        RevisionDecisionEntity.builder().accepted(true).reason("改写开头").build(),
                        ChapterContentEntity.builder().chapterNo(2).title("第二章")
                                .content("次日清晨，阳光照进屋子，沈清欢在门口喊了一声。")
                                .build()));

        GateResult result = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(prev), styleStat, 2, null);

        assertFalse(result.unresolvedBlocking().isEmpty());
        assertEquals(validOriginal, chapterContent.getContent(), "单调守卫必须撤回破坏无缝承接的修订稿");
    }

    @Test
    void auditAndRevise_refreshesStaleBoundaryWindowFromDiskBeforeChecking(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        audit.setEnabled(true);
        revise.setEnabled(false);
        var repo = mock(cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.class);
        ReflectionTestUtils.setField(qualityGate, "storyRepository", repo);

        // 缓存中还留着“改稿前已被删除的晨光煤球炉开头”，但磁盘第 1 章已被人工改为“茶馆对白开头”
        ChapterContentEntity editedCh1 = ChapterContentEntity.builder().chapterNo(1).title("茶馆")
                .content("“今天茶钱我来结。”陈远把两张旧钞拍在八仙桌上，指节敲了两下木面。\n\n掌柜点头。\n\n两人先后走出茶馆。").build();
        when(repo.readChapter(tmp, 1)).thenReturn(editedCh1);
        styleStat.setBoundaryWindow(new java.util.ArrayList<>(List.of(
                StyleStatEntity.BoundaryEntry.builder()
                        .chapterNo(1)
                        .manuscriptHash("stale-old-hash")
                        .opening("晨光透过糊着旧报纸的木格窗棂，煤球炉刚生起火，空气里浮动着硫磺味。")
                        .closing("旧尾段")
                        .build())));

        ChapterSummaryEntity s1 = ChapterSummaryEntity.builder().chapterNo(1).build();
        // 第 2 章写成“晨光透过报纸窗棂+煤球炉”（已从第1章删掉的开头），重建后不得拿已删段落误拦第2章
        item.setChapterNo(2);
        chapterContent.setChapterNo(2);
        chapterContent.setTitle("第二章");
        chapterContent.setContent("晨光透过糊着报纸的窗棂，煤球炉刚生起火，空气里浮动着硫磺味。\n\n“爸，出门啦。”\n\n他背上书包走出弄堂。");

        when(chapterAuditService.auditWithEvidence(any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(AuditResultEntity.builder().issues(List.of()).build());

        GateResult noFalseBlock = qualityGate.auditAndReviseIfEnabled(command, item, chapterContent, List.of(s1), styleStat, 2, tmp);
        assertEquals(GateResult.PassGrade.CLEAN_PASS, noFalseBlock.grade(), "已删旧开头不得误拦新稿");

        // 反之，若第 2 章写成与第 1 章改稿后新开头撞车，则必须被精准拦截为 BLOCKING
        ChapterContentEntity duplicateToEdited = ChapterContentEntity.builder().chapterNo(2).title("第二章")
                .content("“今天茶钱我来结。”陈远把两张旧钞拍在八仙桌上，指节敲了两下木面。\n\n掌柜笑道。\n\n他转身走进巷口。").build();
        GateResult caughtEditedRepeat = qualityGate.auditAndReviseIfEnabled(
                command, item, duplicateToEdited, List.of(s1), styleStat, 2, tmp);
        assertEquals(GateResult.PassGrade.DEBT, caughtEditedRepeat.grade());
        assertTrue(caughtEditedRepeat.unresolvedBlocking().stream()
                .anyMatch(i -> i.getDescription().contains("章首写法") && i.getDescription().contains("第 1 章")));
    }

    @Test
    void renderCharacterExpressionBoundariesFiltersActiveCastAndRespectsSettings() {
        var protagonist = new cn.novel.yonren.domain.novel.model.valobj.character.CharacterDecisionProfile(
                "主角沈舟", false, "保命脱身", null, null, null, null, null, null,
                "对外伪装成目不识丁的哑巴杂役，仅靠手势和眼神沟通，不可突然出口成章或越级发号施令");
        var absent = new cn.novel.yonren.domain.novel.model.valobj.character.CharacterDecisionProfile(
                "谢大人", false, "查清账目", null, null, null, null, null, null,
                "官场老辣，惯用反问试探");
        var plain = new cn.novel.yonren.domain.novel.model.valobj.character.CharacterDecisionProfile(
                "阿福", false, "守住门房", null, null, null, null, null, null, null);
        var set = cn.novel.yonren.domain.novel.service.armory.character.CharacterDecisionProfileService
                .adoptAuthor(null, List.of(protagonist, absent, plain), 2);

        StoryContextEntity story = StoryContextEntity.builder()
                .characterDepthSettings(cn.novel.yonren.domain.novel.model.valobj.character.CharacterDepthSettings.defaults("APPLY"))
                .characterDecisionProfiles(set)
                .build();
        ChapterPlanItemEntity plan = ChapterPlanItemEntity.builder()
                .chapterNo(2)
                .characters(List.of("沈舟", "阿福"))
                .build();

        assertEquals("", QualityGate.renderCharacterExpressionBoundaries(story, plan, 1), "未到生效章不注入");
        String rendered = QualityGate.renderCharacterExpressionBoundaries(story, plan, 2);
        assertTrue(rendered.contains("【出场人物外在表达与行动边界·审校对照】"));
        assertTrue(rendered.contains("- 沈舟：对外伪装成目不识丁的哑巴杂役"));
        assertFalse(rendered.contains("谢大人"), "未出场人物不注入");
        assertFalse(rendered.contains("阿福"), "未声明外在边界的人物不输出空条目");

        StoryContextEntity offStory = StoryContextEntity.builder()
                .characterDepthMode("OFF")
                .characterDecisionProfiles(set)
                .build();
        assertEquals("", QualityGate.renderCharacterExpressionBoundaries(offStory, plan, 2));
    }

    @Test
    void renderFallbackAgeBoundaryForAuditUsesHistoryOrOutlineWhenDepthModeOff() {
        StoryContextEntity childOutlineStory = StoryContextEntity.builder()
                .characterDepthMode("OFF")
                .protagonist("林小安，重生归来")
                .outline("主角重生回到 2002 年旧弄堂，变成4岁幼童，靠细微观察帮家里避坑。")
                .build();
        String ch1Fallback = QualityGate.renderFallbackAgeBoundaryForAudit(childOutlineStory, List.of());
        assertTrue(ch1Fallback.contains("【出场人物年龄与外在表达边界·审校对照】"));
        assertTrue(ch1Fallback.contains("起始年龄=4岁"));
        assertTrue(ch1Fallback.contains("旁人面对明显超常言行"));

        ChapterSummaryEntity ch1Summary = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .timePoint("2002年春末")
                .consistencyFacts(List.of(new ChapterSummaryEntity.ConsistencyFact(
                        "NUMBER", "林小安年龄", "4岁", "林小安", "四岁幼童")))
                .build();
        String ch2Fallback = QualityGate.renderFallbackAgeBoundaryForAudit(childOutlineStory, List.of(ch1Summary));
        assertTrue(ch2Fallback.contains("【出场人物年龄与外在表达边界·审校对照】"));
        assertTrue(ch2Fallback.contains("林小安年龄=4岁"));

        StoryContextEntity adultStory = StoryContextEntity.builder()
                .characterDepthMode("OFF")
                .protagonist("顾长风，三十岁老刑警")
                .outline("追查一桩十年前的旧案。")
                .build();
        assertEquals("", QualityGate.renderFallbackAgeBoundaryForAudit(adultStory, List.of()),
                "无年龄边界约束的成人题材不应强行注入年龄兜底块");
    }
}
