package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.*;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.narrative.*;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterSummaryService;
import cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder;
import com.alibaba.fastjson2.JSON;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class NarrativeContinuityTest {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Test
    void twelveChaptersOfThreeGenresReplayAcrossBatchSizesAndRestarts() throws Exception {
        for (String question : List.of("双方是否签约", "能否排除收信人嫌疑", "两人能否重新和解")) {
            var full = run(question, 12);
            var view = NarrativeReplay.through(full, 12);
            for (int batch : List.of(1, 3)) {
                assertEquals(full.stream().map(ChapterSummaryEntity::getNarrativeFrame).toList(),
                        run(question, batch).stream().map(ChapterSummaryEntity::getNarrativeFrame).toList());
            }
            assertTrue(full.get(11).getNarrativeFrame().changes().isEmpty());
            assertTrue(NarrativeReplay.through(full, 5).closedEventIds().isEmpty());
            assertEquals(view, NarrativeReplay.through(run(question, 3), 12));
            assertEquals(view, NarrativeReplay.through(run(question, 1), 12));
            var cfg = new StoryProperties.NarrativeProperties();
            assertEquals("", EventEvidenceBinder.planningCue(full, 11, cfg));
            cfg.setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
            cfg.setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L2);
            assertTrue(EventEvidenceBinder.planningCue(full, 11, cfg).contains(question));
            assertTrue(EventEvidenceBinder.planningCue(full, 12, cfg).isBlank());
            assertEquals(1, view.closedEventIds().size());
            assertTrue(view.pendingVerifications().isEmpty(), view.pendingVerifications().toString());
            assertTrue(view.unconsumedConsequences().isEmpty());
            assertEquals(1, NarrativeReplay.through(full, 6).stallReviewEventIds().size());
            assertEquals(1, NarrativeReplay.through(full, 8).dueRecheckEventIds().size());
            assertEquals(1, NarrativeReplay.through(full, 10).unconsumedConsequences().size());
            String cached = NarrativeEvidenceRange.fingerprint(1, 8, full);
            var stage = StageBlueprintEntity.builder().stageNo(1).startChapter(1).endChapter(8)
                    .exitResults(List.of()).evidenceRangeFingerprint(cached).build();
            var volume = VolumeBlueprintEntity.builder().volumeNo(1).startChapter(1).endChapter(8)
                    .volumeExitResults(List.of()).evidenceRangeFingerprint(cached).build();
            for (var sample : List.of(stage, volume, full.get(7).getNarrativeFrame().stageDecisions().get(0))) {
                var type = sample.getClass();
                assertEquals(sample, JSON.parseObject(JSON.toJSONString(sample), type));
                assertEquals(sample, MAPPER.readValue(MAPPER.writeValueAsString(sample), type));
            }
            assertFalse(JSON.toJSONString(stage).contains("eventCandidates"));
            full.get(2).setManuscriptHash("edited");
            NarrativeEvidenceRange.invalidateStale(List.of(stage), List.of(volume), full);
            assertNull(stage.getExitResults());
            assertNull(volume.getVolumeExitResults());
            var stale = NarrativeReplay.through(full, 12);
            assertTrue(stale.hasPendingVerifications());
            assertTrue(stale.latestDecisions().isEmpty());
        }
    }

    private List<ChapterSummaryEntity> run(String question, int batch) throws Exception {
        var cfg = new StoryProperties();
        cfg.getNarrative().setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        List<ChapterSummaryEntity> history = new ArrayList<>();
        for (int no = 1; no <= 12; no++) {
            String kind = switch (no) {
                case 3 -> "OPEN";
                case 4, 6 -> "TOUCH_NO_PROGRESS";
                case 7 -> "DEFER";
                case 9 -> "WAKE";
                case 10 -> "CLOSE";
                case 11 -> "CONSUME";
                default -> null;
            };
            boolean mystery = question.contains("嫌疑");
            boolean reunion = question.contains("和解");
            String body = switch (no) {
                case 3 -> mystery ? "调查组决定核对收信人当天的行程。" : reunion ? "兄妹约定周末面谈。" : "双方承诺周末商议签约。";
                case 5 -> mystery ? "小林相信收信人无辜。" : reunion ? "哥哥单方面表示愿意和解。" : "听说对方不肯签字。";
                case 4, 6 -> "众人又谈起" + question + "的事。";
                case 7 -> "双方同意等来信后再议。";
                case 9 -> "来信送到了柜台上。";
                case 10 -> mystery ? "车站原始录像和进站记录排除了收信人的嫌疑。"
                        : reunion ? "兄妹当面接纳彼此的道歉，一同修好院门。" : "乙当面拒绝签约，合伙谈判正式终止。";
                case 11 -> mystery ? "调查组撤回了对收信人的指控。" : reunion ? "兄妹轮班照料父亲。" : "甲独自承担了订金损失。";
                default -> "天亮了，屋檐还在滴水。";
            };
            if (no == 3) body = question + "。" + body;
            String result = body;
            if (no == 10) body += mystery ? "下一步须撤回指控。" : reunion ? "和解后要照料父亲。" : "甲须承担订金损失。";
            var input = new EventCandidate(no == 3 ? null : "E1", kind == null ? null : EventChange.Kind.valueOf(kind),
                    no == 3 ? question : null, body, "EXPLICIT_NARRATION", no == 10 ? result : null, no == 10 ? (mystery || reunion ? StoryEvent.Outcome.RESOLVED : StoryEvent.Outcome.FAILED) : null,
                    no == 10 ? (mystery ? "撤回指控" : reunion ? "照料父亲" : "承担订金损失") : null, no == 11 ? "C1" : null, null,
                    no == 7 ? "来信送到" : null, no == 7 ? 8 : null);
            String raw = JSON.toJSONString(Map.of("summary", body, "eventCandidates",
                    kind == null ? List.of() : List.of(input)));
            var service = new ChapterSummaryService((module, call) -> raw);
            service.setStoryProperties(cfg);
            var ms = new ChapterManuscript(no, "标题", body);
            var item = ChapterPlanItemEntity.builder().chapterNo(no).title("标题").build();
            var s = service.summarize(new StoryVO(), item, body, no, null, List.of(), history);
            s.setManuscriptHash(ms.hash());
            CharacterEvidenceBinder.bind(s, ms, history, false);
            var prior = NarrativeReplay.through(history, no - 1);
            var delta = EventEvidenceBinder.bind(history, prior, s, ms);
            history.add(s);
            List<StageDecision> decisions = no == 8 ? List.of(new StageDecision(StageDecision.Scope.STAGE, "s", 1,
                    no, ms.hash(), StageDecision.Verdict.CONTINUE, null, List.of(), List.of(), List.of(), "reason",
                    null, "key", true, NarrativeEvidenceRange.fingerprint(1, no, history))) : List.of();
            s.setNarrativeFrame(NarrativeFrameBuilder.build(prior, s, ms, delta.definitions(), delta.changes(), decisions, "v1"));
            if (no % batch == 0) {
                history = new ArrayList<>(JSON.parseArray(JSON.toJSONString(history), ChapterSummaryEntity.class));
                history = new ArrayList<>(Arrays.asList(MAPPER.readValue(MAPPER.writeValueAsString(history),
                        ChapterSummaryEntity[].class)));
            }
        }
        return history;
    }

    @Test
    void routeDecisionRequiresManuscriptEvidenceAndExplicitAuthorization() throws Exception {
        var props = new StoryProperties.NarrativeProperties();
        props.setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        props.setStageTransition(StoryProperties.NarrativeProperties.StageTransitionMode.APPLY);
        assertFalse(StageDecisionSupport.applying(props));
        props.setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L3);
        assertTrue(StageDecisionSupport.applying(props));
        var stage = StageBlueprintEntity.builder().stageNo(8).volumeNo(1).startChapter(20).endChapter(25).build();
        var spec = new StageObjective.ConditionSpec("C", "签约", StageObjective.ConditionKind.REQUIRED_STATE,
                StageObjective.ConditionSource.BLUEPRINT, "STAGE", 1);
        var route = new StageObjective.RouteSpec("R", "共营", List.of("C"), "清点首笔支出", false, true);
        stage.setStageObjective(new StageObjective("invented", 99, 8, "是否签约", List.of("C"), List.of(spec),
                List.of(route), List.of(), null, List.of()));
        StageDecisionSupport.initialize(stage, props);
        var objective = stage.getStageObjective();
        assertEquals("stage-8", objective.objectiveId());
        assertEquals(1, objective.revision());
        assertEquals(stage, JSON.parseObject(JSON.toJSONString(stage), StageBlueprintEntity.class));
        assertEquals(stage, MAPPER.readValue(MAPPER.writeValueAsString(stage), StageBlueprintEntity.class));
        var rumor = new EvidenceRef(25, "hash", EvidenceRef.SourceType.MANUSCRIPT, "source", 2, 6, "双方签约",
                "EXPLICIT_NARRATION", null);
        var eval = new StageDecision.ConditionEvaluation("C", 1, "签约", spec.kind(), ConditionVerdict.MET,
                List.of(rumor), "result", 1, 1);
        assertFalse(StageDecisionSupport.entryReady(objective,
                StageDecisionSupport.verified(List.of(eval), Map.of(25, "传言双方签约。"))));
        assertTrue(StageDecisionSupport.entryReady(objective,
                StageDecisionSupport.verified(List.of(eval), Map.of(25, "当天双方签约。"))));
    }

    @Test
    void stageObjectivePromptExposesTopLevelFieldAndReportsSpecificInvalidReasons() {
        assertTrue(StageDecisionSupport.PROMPT.contains("\"stageObjective\":{"),
                "阶段目标提示词必须明确给出顶层字段 stageObjective");
        var spec = new StageObjective.ConditionSpec("A", "条件A", StageObjective.ConditionKind.REQUIRED_STATE,
                StageObjective.ConditionSource.BLUEPRINT, "STAGE", 1);
        var badRoute = new StageObjective.RouteSpec("R1", "路线1", List.of("UNKNOWN"), "下章行动", false, true);
        var invalid = new StageObjective("s", 1, 1, "核心问题", List.of(), List.of(spec),
                List.of(badRoute), List.of(), null, List.of());
        String reason = StageDecisionSupport.invalidReason(invalid);
        assertNotNull(reason);
        assertTrue(reason.contains("未声明的conditionId"), "应明确指出 route 引用了未声明的 conditionId，实际: " + reason);
    }

    @Test
    void rejectedBadCandidateDoesNotBlockValidEventStallCueAcrossChapters() {
        var props = new StoryProperties.NarrativeProperties();
        props.setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        props.setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L2);
        props.setStallReviewAfterTouches(2);

        List<ChapterSummaryEntity> cleanHistory = buildFourChapterStallHistory(false);
        List<ChapterSummaryEntity> mixedHistory = buildFourChapterStallHistory(true);

        var cleanView = NarrativeReplay.through(cleanHistory, 4, 2);
        var mixedView = NarrativeReplay.through(mixedHistory, 4, 2);
        assertFalse(mixedView.hasPendingVerifications(), "单条候选拒收不得触发全局 pendingVerifications");
        assertEquals(1, mixedView.diagnosticsOf(NarrativeDiagnostic.Category.CANDIDATE_REJECTED).size());
        assertEquals(cleanView.stallReviewEventIds(), mixedView.stallReviewEventIds());
        assertEquals(cleanView.viewHash(), mixedView.viewHash(), "坏候选不得改变正式叙事视图哈希");

        String cleanCue = EventEvidenceBinder.planningCue(cleanHistory, 5, props);
        String mixedCue = EventEvidenceBinder.planningCue(mixedHistory, 5, props);
        assertFalse(cleanCue.isBlank(), "干净组第 5 章应收到停滞提示");
        assertEquals(cleanCue, mixedCue, "混合坏候选组与干净组第 5 章必须收到完全相同的停滞提示");

        // 校验旧 narrativePending 有限映射：已知候选拒收不污染，未知历史异常保守阻断
        ChapterSummaryEntity legacyBad = ChapterSummaryEntity.builder()
                .chapterNo(1).manuscriptHash("h1")
                .narrativePending(List.of("候选1缺少唯一、明确的本章原文")).build();
        assertFalse(NarrativeReplay.through(List.of(legacyBad), 1).hasPendingVerifications());

        ChapterSummaryEntity legacyUnknown = ChapterSummaryEntity.builder()
                .chapterNo(1).manuscriptHash("h1")
                .narrativePending(List.of("未知的历史同步异常")).build();
        var unknownView = NarrativeReplay.through(List.of(legacyUnknown), 1);
        assertTrue(unknownView.hasPendingVerifications());
        assertTrue(unknownView.hasHistoryCorruption());
        assertEquals(1, unknownView.firstCorruptedChapter());
        assertEquals(0, unknownView.recoverableThroughChapter());

        // 依赖失效事件：PlanImpactPolicy 显式阻断依赖它的计划，而独立事件照常出提示
        String badEventId = "ev-broken";
        String goodEventId = cleanView.openEventIds().get(0);
        var ms5 = new ChapterManuscript(5, "第5章", "第5章独立情节正常推进。");
        ChapterSummaryEntity brokenDep = ChapterSummaryEntity.builder()
                .chapterNo(5).title("第5章").manuscriptHash(ms5.hash())
                .narrativeDiagnostics(List.of(NarrativeDiagnostic.eventDependencyInvalid(5, badEventId, "parent-x", "父依赖失效")))
                .build();
        brokenDep.setNarrativeFrame(NarrativeFrameBuilder.build(
                cleanView, brokenDep, ms5, List.of(), List.of(), List.of(), "narrative-v1"));
        List<ChapterSummaryEntity> withBrokenDep = new ArrayList<>(cleanHistory);
        withBrokenDep.add(brokenDep);
        var partialView = NarrativeReplay.through(withBrokenDep, 5, 2);
        assertFalse(partialView.isEventTrusted(badEventId));
        assertTrue(partialView.isEventTrusted(goodEventId), "独立事件 Y 不应受无关事件 X 依赖失效波及");
        var planDependsOnBroken = ChapterPlanItemEntity.builder()
                .chapterNo(6)
                .planBinding(new PlanBinding(1, null, null, 1, "stage-1", null, List.of(badEventId),
                        List.of(new PlanBinding.Dependency(PlanBinding.DependencyKind.REQUIRES_OPEN, badEventId, null, null)),
                        List.of(), null, null))
                .build();
        var impact = PlanImpactPolicy.analyze(planDependsOnBroken, partialView, null, Set.of());
        assertTrue(impact.findings().stream().anyMatch(f -> "EVENT_DEPENDENCY_UNTRUSTED".equals(f.code())),
                "依赖失效事件的计划必须显式阻断，不能因跳过检查误放行");
        assertTrue(EventEvidenceBinder.planningCue(withBrokenDep, 6, props).contains("账本是否作假"),
                "独立事件应继续正常产出停滞提示");
    }

    private List<ChapterSummaryEntity> buildFourChapterStallHistory(boolean includeBadCandidateInCh1) {
        List<ChapterSummaryEntity> history = new ArrayList<>();
        String body1 = "林默当众摊开账本，要求明日查清账本是否作假。";
        var ms1 = new ChapterManuscript(1, "第1章", body1);
        List<EventCandidate> ch1Candidates = new ArrayList<>();
        ch1Candidates.add(new EventCandidate(null, EventChange.Kind.OPEN, "账本是否作假", body1,
                "EXPLICIT_NARRATION", "要求明日查清账本是否作假", null, null, null, null, null, null));
        if (includeBadCandidateInCh1) {
            ch1Candidates.add(new EventCandidate(null, EventChange.Kind.OPEN, "不存在的线索", "原文里压根没有这句话",
                    "EXPLICIT_NARRATION", "编造事实", null, null, null, null, null, null));
        }
        ChapterSummaryEntity s1 = ChapterSummaryEntity.builder()
                .chapterNo(1).title("第1章").manuscriptHash(ms1.hash())
                .eventCandidates(ch1Candidates).build();
        var prior1 = NarrativeReplay.through(history, 0, 2);
        var bound1 = EventEvidenceBinder.bind(history, prior1, s1, ms1);
        s1.setNarrativeFrame(NarrativeFrameBuilder.build(prior1, s1, ms1, bound1.definitions(), bound1.changes(), List.of(), "narrative-v1"));
        history.add(s1);

        for (int ch = 2; ch <= 4; ch++) {
            String body = "第" + ch + "章众人再次提起账本是否作假，却仍无新证据。";
            var ms = new ChapterManuscript(ch, "第" + ch + "章", body);
            var catalog = EventEvidenceBinder.catalog(history, ch, null);
            String ref = catalog.ids().keySet().iterator().next();
            ChapterSummaryEntity s = ChapterSummaryEntity.builder()
                    .chapterNo(ch).title("第" + ch + "章").manuscriptHash(ms.hash())
                    .eventReferenceTable(catalog.ids())
                    .eventCandidates(List.of(new EventCandidate(ref, EventChange.Kind.TOUCH_NO_PROGRESS, null, body,
                            "EXPLICIT_NARRATION", null, null, null, null, null, null, null)))
                    .build();
            var prior = NarrativeReplay.through(history, ch - 1, 2);
            var bound = EventEvidenceBinder.bind(history, prior, s, ms);
            s.setNarrativeFrame(NarrativeFrameBuilder.build(prior, s, ms, bound.definitions(), bound.changes(), List.of(), "narrative-v1"));
            history.add(s);
        }
        return history;
    }


    @Test void unrelatedTextCannotAdvanceOrCloseAndConsequencesNeedTheirOwnEvidence() {
        var first = new ChapterManuscript(1, "约定", "老周决定去交钱。");
        var opening = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(first.hash())
                .eventCandidates(List.of(new EventCandidate(null, EventChange.Kind.OPEN, "老周是否交钱",
                        first.content(), "EXPLICIT_NARRATION", null, null, null, null, null, null, null))).build();
        var empty = NarrativeReplay.through(List.of(), 0);
        var opened = EventEvidenceBinder.bind(List.of(), empty, opening, first);
        opening.setNarrativeFrame(NarrativeFrameBuilder.build(empty, opening, first,
                opened.definitions(), opened.changes(), List.of(), "v1"));
        var history = List.of(opening);
        var prior = NarrativeReplay.through(history, 1);
        for (var kind : List.of(EventChange.Kind.TOUCH_NO_PROGRESS, EventChange.Kind.ADVANCE, EventChange.Kind.CLOSE)) {
            var text = new ChapterManuscript(2, "次日", "窗台上摆了一只花瓶。");
            var s = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(text.hash())
                    .eventReferenceTable(EventEvidenceBinder.catalog(history, 2, null).ids())
                    .eventCandidates(List.of(new EventCandidate("E1", kind, null, text.content(), "EXPLICIT_NARRATION",
                            "一只花瓶", StoryEvent.Outcome.RESOLVED, "拿回了存款", null, null, null, null))).build();
            assertTrue(EventEvidenceBinder.bind(history, prior, s, text).changes().isEmpty(), kind.name());
            assertEquals(NarrativeDiagnostic.Category.CANDIDATE_REJECTED, s.getNarrativeDiagnostics().get(0).category());
        }
        var text = new ChapterManuscript(2, "次日", "老周交钱了，柜台给了收据。");
        for (String cost : List.of("拿回了存款", "柜台给了收据")) {
            var s = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(text.hash())
                    .eventReferenceTable(EventEvidenceBinder.catalog(history, 2, null).ids())
                    .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.CLOSE, null,
                            text.content(), "EXPLICIT_NARRATION", "老周交钱了", StoryEvent.Outcome.RESOLVED, cost,
                            null, null, null, null))).build();
            var result = EventEvidenceBinder.bind(history, prior, s, text).changes().get(0);
            assertEquals(EventChange.Kind.CLOSE, result.kind());
            assertEquals(text.content().contains(cost) ? 1 : 0, result.consequenceRefs().size());
        }
    }

    @Test
    void structuralEventGuardsBlockSameOwnerUnrelatedQuoteDeferConsumeAndTrailingNegation() {
        // 1. ownerIds 中的姓名即便未出现在本章 characterStates 中，也必须被剔除，防止同人不同事错挂
        var ms1 = new ChapterManuscript(1, "约定", "老周承诺去交钱。");
        var s1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ms1.hash())
                .characterEffects(List.of(new cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect(
                        "老周", cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.Kind.COMMITMENT,
                        "交钱", cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.State.ACCEPTED,
                        "去交钱", "老周承诺去交钱。", "叙述", null)))
                .eventCandidates(List.of(new EventCandidate(null, EventChange.Kind.OPEN, "老周是否交钱",
                        ms1.content(), "EXPLICIT_NARRATION", null, null, null, null, null, null, null))).build();
        CharacterEvidenceBinder.bind(s1, ms1, List.of(), false);
        var empty = NarrativeReplay.through(List.of(), 0);
        var opened = EventEvidenceBinder.bind(List.of(), empty, s1, ms1);
        assertEquals(List.of("老周"), opened.definitions().get(0).ownerIds());
        s1.setNarrativeFrame(NarrativeFrameBuilder.build(empty, s1, ms1, opened.definitions(), opened.changes(), List.of(), "v1"));

        var history = List.of(s1);
        var prior = NarrativeReplay.through(history, 1);
        var ms2SameOwner = new ChapterManuscript(2, "日常", "老周去院子里浇花。");
        var s2SameOwner = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(ms2SameOwner.hash())
                .eventReferenceTable(EventEvidenceBinder.catalog(history, 2, null).ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.TOUCH_NO_PROGRESS, null,
                        ms2SameOwner.content(), "EXPLICIT_NARRATION", null, null, null, null, null, null, null))).build();
        assertTrue(EventEvidenceBinder.bind(history, prior, s2SameOwner, ms2SameOwner).changes().isEmpty(),
                "老周未出现在 characterStates 中时，仍须剔除 event.ownerIds 阻止同人不同事错挂");

        // 2. DEFER 不得被完全无关的正文引文触发
        var ms2Unrelated = new ChapterManuscript(2, "闲景", "窗台上摆了一只花瓶。");
        var s2Defer = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(ms2Unrelated.hash())
                .eventReferenceTable(EventEvidenceBinder.catalog(history, 2, null).ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.DEFER, null,
                        ms2Unrelated.content(), "EXPLICIT_NARRATION", null, null, null, null, null, "等下月发薪", 5))).build();
        assertTrue(EventEvidenceBinder.bind(history, prior, s2Defer, ms2Unrelated).changes().isEmpty(),
                "DEFER 必须有事项或唤醒条件原文线索，无关句不得冻结开放事件");

        // 3. 截同分句前半段不得绕过同分句后半段的「尚未」等未发生词
        var ms2Trailing = new ChapterManuscript(2, "柜台", "老周把交钱的单子按在柜台上却尚未签字确认。");
        var s2Trailing = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(ms2Trailing.hash())
                .eventReferenceTable(EventEvidenceBinder.catalog(history, 2, null).ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.CLOSE, null,
                        "老周把交钱的单子按在柜台上", "EXPLICIT_NARRATION", "老周把交钱的单子按在柜台上",
                        StoryEvent.Outcome.RESOLVED, null, null, null, null, null))).build();
        assertTrue(EventEvidenceBinder.bind(history, prior, s2Trailing, ms2Trailing).changes().isEmpty(),
                "sentence 须扫到当前分句尾，截前半段不得绕过同分句后半段的未发生词");

        // 4. CONSUME 不得被完全无关的正文引文吞掉待承接后果
        var ms2Close = new ChapterManuscript(2, "结清", "老周交钱了，柜台给了收据。");
        var s2Close = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(ms2Close.hash())
                .eventReferenceTable(EventEvidenceBinder.catalog(history, 2, null).ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.CLOSE, null,
                        ms2Close.content(), "EXPLICIT_NARRATION", "老周交钱了", StoryEvent.Outcome.RESOLVED, "柜台给了收据",
                        null, null, null, null))).build();
        var closed = EventEvidenceBinder.bind(history, prior, s2Close, ms2Close);
        s2Close.setNarrativeFrame(NarrativeFrameBuilder.build(prior, s2Close, ms2Close, closed.definitions(), closed.changes(), List.of(), "v1"));
        var history2 = List.of(s1, s2Close);
        var prior2 = NarrativeReplay.through(history2, 2);
        var ms3Unrelated = new ChapterManuscript(3, "闲景", "窗台上摆了一只花瓶。");
        var s3Consume = ChapterSummaryEntity.builder().chapterNo(3).manuscriptHash(ms3Unrelated.hash())
                .eventReferenceTable(EventEvidenceBinder.catalog(history2, 3, null).ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.CONSUME, null,
                        ms3Unrelated.content(), "EXPLICIT_NARRATION", null, null, null, "C1", null, null, null))).build();
        assertTrue(EventEvidenceBinder.bind(history2, prior2, s3Consume, ms3Unrelated).changes().isEmpty(),
                "CONSUME 遇无关引文不得吞掉待承接后果");
    }

    @Test
    void consumeEvidenceRequiresConsequenceProofAndRejectsOldIssueWrongRefAmbiguousAndUnrelated() {
        // 场景 A：只提原议题 vs 真实承接 vs 完全无关
        List<ChapterSummaryEntity> history = new ArrayList<>();
        var ms1 = new ChapterManuscript(1, "争议", "工会当场立案核查印章归属争议。");
        var s1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ms1.hash())
                .eventCandidates(List.of(new EventCandidate(null, EventChange.Kind.OPEN, "印章归属争议",
                        ms1.content(), "EXPLICIT_NARRATION", null, null, null, null, null, null, null))).build();
        commitChapter(history, s1, ms1);

        var ms2 = new ChapterManuscript(2, "裁决", "工会裁定印章归属争议结案，商会须缴纳三百银元。");
        var cat2 = EventEvidenceBinder.catalog(history, 2, null);
        var s2 = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(ms2.hash())
                .eventReferenceTable(cat2.ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.CLOSE, null,
                        ms2.content(), "EXPLICIT_NARRATION", "印章归属争议结案", StoryEvent.Outcome.RESOLVED,
                        "缴纳三百银元", null, null, null, null))).build();
        commitChapter(history, s2, ms2);
        var prior2 = NarrativeReplay.through(history, 2);
        assertEquals(1, prior2.unconsumedConsequences().size());

        // 对照 1：只提旧事（原议题），无后果兑现证据 → 必须拒绝，待承接保持 1
        var msMentionOnly = new ChapterManuscript(3, "旧事", "工会把印章归属争议的卷宗封面挂在墙上。");
        var cat3 = EventEvidenceBinder.catalog(history, 3, null);
        var sMentionOnly = ChapterSummaryEntity.builder().chapterNo(3).manuscriptHash(msMentionOnly.hash())
                .eventReferenceTable(cat3.ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.CONSUME, null,
                        msMentionOnly.content(), "EXPLICIT_NARRATION", null, null, null, "C1", null, null, null))).build();
        var boundMention = EventEvidenceBinder.bind(history, prior2, sMentionOnly, msMentionOnly);
        assertTrue(boundMention.changes().isEmpty(), "只提原议题而无后果证据时不得清除待承接后果");
        assertEquals(NarrativeDiagnostic.Category.CANDIDATE_REJECTED, sMentionOnly.getNarrativeDiagnostics().get(0).category());

        // 对照 2：完全无关引文 → 必须拒绝
        var msUnrelated = new ChapterManuscript(3, "离岸", "船长驾船离岸驶向外海。");
        var sUnrelated = ChapterSummaryEntity.builder().chapterNo(3).manuscriptHash(msUnrelated.hash())
                .eventReferenceTable(cat3.ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.CONSUME, null,
                        msUnrelated.content(), "EXPLICIT_NARRATION", null, null, null, "C1", null, null, null))).build();
        assertTrue(EventEvidenceBinder.bind(history, prior2, sUnrelated, msUnrelated).changes().isEmpty());

        // 对照 3：真实承接（含等价数字表达 300 银元）→ 接受，待承接归零
        var msReal = new ChapterManuscript(3, "缴款", "商会按期缴纳了300银元，柜台当场销账。");
        var sReal = ChapterSummaryEntity.builder().chapterNo(3).manuscriptHash(msReal.hash())
                .eventReferenceTable(cat3.ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.CONSUME, null,
                        msReal.content(), "EXPLICIT_NARRATION", null, null, null, "C1", null, null, null))).build();
        var boundReal = EventEvidenceBinder.bind(history, prior2, sReal, msReal);
        assertEquals(1, boundReal.changes().size());
        assertEquals(EventChange.Kind.CONSUME, boundReal.changes().get(0).kind());

        // 场景 B：相似事件错号（第 1 笔费用 vs 第 2 笔费用）
        List<ChapterSummaryEntity> simHistory = new ArrayList<>();
        openAndCloseWithConsequence(simHistory, 1, 2, "审核第一阶段账目", "承担第1笔费用");
        openAndCloseWithConsequence(simHistory, 3, 4, "审核第二阶段账目", "承担第2笔费用");
        var simPrior = NarrativeReplay.through(simHistory, 4);
        assertEquals(2, simPrior.unconsumedConsequences().size());
        var simCat = EventEvidenceBinder.catalog(simHistory, 5, null);
        String c1Ref = findKeyByValueContains(simCat.ids(), "承担第1笔费用");
        String e1Ref = findKeyByValue(simCat.ids(), EventEvidenceBinder.eventIdOfConsequence(simCat.ids().get(c1Ref)));
        String c2Ref = findKeyByValueContains(simCat.ids(), "承担第2笔费用");
        String e2Ref = findKeyByValue(simCat.ids(), EventEvidenceBinder.eventIdOfConsequence(simCat.ids().get(c2Ref)));

        var msPayFirst = new ChapterManuscript(5, "付款", "林默当众签字承担第1笔费用。");
        // 故意提交指向第 2 笔的合法短编号 → 必须拒绝
        var sWrongRef = ChapterSummaryEntity.builder().chapterNo(5).manuscriptHash(msPayFirst.hash())
                .eventReferenceTable(simCat.ids())
                .eventCandidates(List.of(new EventCandidate(e2Ref, EventChange.Kind.CONSUME, null,
                        msPayFirst.content(), "EXPLICIT_NARRATION", null, null, null, c2Ref, null, null, null))).build();
        assertTrue(EventEvidenceBinder.bind(simHistory, simPrior, sWrongRef, msPayFirst).changes().isEmpty(),
                "正文写承担第1笔费用，指向第2笔的错号必须被拒绝");

        // 含混证据（未指明第几笔）→ 必须保留待承接
        var msAmbiguous = new ChapterManuscript(5, "含混", "林默今日承担了那笔费用。");
        var sAmbiguous = ChapterSummaryEntity.builder().chapterNo(5).manuscriptHash(msAmbiguous.hash())
                .eventReferenceTable(simCat.ids())
                .eventCandidates(List.of(new EventCandidate(e1Ref, EventChange.Kind.CONSUME, null,
                        msAmbiguous.content(), "EXPLICIT_NARRATION", null, null, null, c1Ref, null, null, null))).build();
        assertTrue(EventEvidenceBinder.bind(simHistory, simPrior, sAmbiguous, msAmbiguous).changes().isEmpty(),
                "含混证据不得清除带区分序号的待承接后果");

        // 提交指向第 1 笔的正确短编号 → 仅清除第 1 笔，第 2 笔仍挂账
        var sRightRef = ChapterSummaryEntity.builder().chapterNo(5).manuscriptHash(msPayFirst.hash())
                .eventReferenceTable(simCat.ids())
                .eventCandidates(List.of(new EventCandidate(e1Ref, EventChange.Kind.CONSUME, null,
                        msPayFirst.content(), "EXPLICIT_NARRATION", null, null, null, c1Ref, null, null, null))).build();
        commitChapter(simHistory, sRightRef, msPayFirst);
        var afterPayFirst = NarrativeReplay.through(simHistory, 5);
        assertEquals(1, afterPayFirst.unconsumedConsequences().size());
        assertTrue(afterPayFirst.unconsumedConsequences().get(0).contains("承担第2笔费用"));

        // 场景 C：非数字区分的相似后果（北门商户 vs 南门商户）错号与含混拦截
        List<ChapterSummaryEntity> locHistory = new ArrayList<>();
        openAndCloseWithConsequence(locHistory, 1, 2, "北门失火追责", "赔偿北门商户损失");
        openAndCloseWithConsequence(locHistory, 3, 4, "南门失火追责", "赔偿南门商户损失");
        var locPrior = NarrativeReplay.through(locHistory, 4);
        var locCat = EventEvidenceBinder.catalog(locHistory, 5, null);
        String southC = findKeyByValueContains(locCat.ids(), "赔偿南门商户损失");
        String southE = findKeyByValue(locCat.ids(), EventEvidenceBinder.eventIdOfConsequence(locCat.ids().get(southC)));
        String northC = findKeyByValueContains(locCat.ids(), "赔偿北门商户损失");
        String northE = findKeyByValue(locCat.ids(), EventEvidenceBinder.eventIdOfConsequence(locCat.ids().get(northC)));

        var msNorth = new ChapterManuscript(5, "北门赔偿", "林默当街赔偿北门商户损失。");
        var sSouthWrong = ChapterSummaryEntity.builder().chapterNo(5).manuscriptHash(msNorth.hash())
                .eventReferenceTable(locCat.ids())
                .eventCandidates(List.of(new EventCandidate(southE, EventChange.Kind.CONSUME, null,
                        msNorth.content(), "EXPLICIT_NARRATION", null, null, null, southC, null, null, null))).build();
        assertTrue(EventEvidenceBinder.bind(locHistory, locPrior, sSouthWrong, msNorth).changes().isEmpty(),
                "正文写赔偿北门商户损失，错填南门后果编号必须被拒绝");

        var msGeneric = new ChapterManuscript(5, "笼统赔偿", "林默今日赔偿了商户损失。");
        var sGeneric = ChapterSummaryEntity.builder().chapterNo(5).manuscriptHash(msGeneric.hash())
                .eventReferenceTable(locCat.ids())
                .eventCandidates(List.of(new EventCandidate(northE, EventChange.Kind.CONSUME, null,
                        msGeneric.content(), "EXPLICIT_NARRATION", null, null, null, northC, null, null, null))).build();
        assertTrue(EventEvidenceBinder.bind(locHistory, locPrior, sGeneric, msGeneric).changes().isEmpty(),
                "含混表述未命中北门/南门差异部分时应保留待承接");

        var sNorthRight = ChapterSummaryEntity.builder().chapterNo(5).manuscriptHash(msNorth.hash())
                .eventReferenceTable(locCat.ids())
                .eventCandidates(List.of(new EventCandidate(northE, EventChange.Kind.CONSUME, null,
                        msNorth.content(), "EXPLICIT_NARRATION", null, null, null, northC, null, null, null))).build();
        assertEquals(1, EventEvidenceBinder.bind(locHistory, locPrior, sNorthRight, msNorth).changes().size());
    }

    @Test
    void catalogAndPlanningShareDueDormantAndBackloggedConsequencesAcrossLongRun() {
        var props = new StoryProperties.NarrativeProperties();
        props.setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        props.setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L2);

        // 场景 1（300 章压测复现）：前 299 章 59 个进行中 + 1 个到期休眠 + 1 个已关闭留后果，默认目录不得遗漏
        List<ChapterSummaryEntity> longHistory = new ArrayList<>();
        // 第 1-2 章：开案并休眠（到期复查章 290）
        var msDormantOpen = new ChapterManuscript(1, "第1章", "议会立案核查港口听证议题。");
        commitChapter(longHistory, ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(msDormantOpen.hash())
                .eventCandidates(List.of(new EventCandidate(null, EventChange.Kind.OPEN, "港口听证议题",
                        msDormantOpen.content(), "EXPLICIT_NARRATION", null, null, null, null, null, null, null))).build(), msDormantOpen);
        var msDefer = new ChapterManuscript(2, "第2章", "议会决定暂停港口听证议题，等听证重启通知后再议。");
        commitChapter(longHistory, ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(msDefer.hash())
                .eventReferenceTable(EventEvidenceBinder.catalog(longHistory, 2, null).ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.DEFER, null,
                        msDefer.content(), "EXPLICIT_NARRATION", null, null, null, null, null, "听证重启通知", 290))).build(), msDefer);
        // 第 3-4 章：开案并结案留后果
        openAndCloseWithConsequence(longHistory, 3, 4, "旧债裁决纠纷", "缴纳三百银元");
        // 第 5..63 章：59 个进行中事件
        for (int i = 0; i < 59; i++) {
            int ch = 5 + i;
            String q = "支线事务编号" + (i + 1) + "是否落地";
            var ms = new ChapterManuscript(ch, "第" + ch + "章", "议事厅开始讨论" + q + "。");
            commitChapter(longHistory, ChapterSummaryEntity.builder().chapterNo(ch).manuscriptHash(ms.hash())
                    .eventCandidates(List.of(new EventCandidate(null, EventChange.Kind.OPEN, q,
                            ms.content(), "EXPLICIT_NARRATION", null, null, null, null, null, null, null))).build(), ms);
        }
        // 第 64..299 章：连续日常章帧，形成完整的 299 章无缺口历史
        for (int ch = 64; ch <= 299; ch++) {
            var ms = new ChapterManuscript(ch, "第" + ch + "章", "第" + ch + "章风平浪静。");
            commitChapter(longHistory, ChapterSummaryEntity.builder().chapterNo(ch).manuscriptHash(ms.hash()).build(), ms);
        }
        var prior299 = NarrativeReplay.through(longHistory, 299);
        assertFalse(prior299.hasHistoryCorruption());
        assertEquals(59, prior299.openEventIds().size());
        assertEquals(1, prior299.dueRecheckEventIds().size());
        assertEquals(1, prior299.unconsumedConsequences().size());

        // 默认目录（未手工指定 plan）必须同时列出到期休眠和待承接后果，并能支撑第 300 章 2/2 入账
        var cat300 = EventEvidenceBinder.catalog(longHistory, 300, null);
        String dormantEventId = prior299.dueRecheckEventIds().get(0);
        String consequenceRef = prior299.unconsumedConsequences().get(0);
        String closedEventId = EventEvidenceBinder.eventIdOfConsequence(consequenceRef);
        String wakeE = findKeyByValue(cat300.ids(), dormantEventId);
        String closeE = findKeyByValue(cat300.ids(), closedEventId);
        String consumeC = findKeyByValue(cat300.ids(), consequenceRef);
        assertNotNull(wakeE, "默认摘要目录必须包含到期休眠事件");
        assertNotNull(closeE, "默认摘要目录必须包含带未承接后果的已关闭事件");
        assertNotNull(consumeC, "默认摘要目录必须包含待承接后果短编号");

        var ms300 = new ChapterManuscript(300, "第300章", "大厅贴出听证重启通知。商会随后当众缴纳三百银元。");
        var s300 = ChapterSummaryEntity.builder().chapterNo(300).manuscriptHash(ms300.hash())
                .eventReferenceTable(cat300.ids())
                .eventCandidates(List.of(
                        new EventCandidate(wakeE, EventChange.Kind.WAKE, null, "大厅贴出听证重启通知。",
                                "EXPLICIT_NARRATION", null, null, null, null, null, null, null),
                        new EventCandidate(closeE, EventChange.Kind.CONSUME, null, "商会随后当众缴纳三百银元。",
                                "EXPLICIT_NARRATION", null, null, null, consumeC, null, null, null)))
                .build();
        var bound300 = EventEvidenceBinder.bind(longHistory, prior299, s300, ms300);
        assertEquals(2, bound300.changes().size(), "第300章重启听证与缴款两条候选应 2/2 被接受");

        // 场景 2（积压 6 / 7 / 15 条后果）：规划提醒与摘要目录始终共享第 1-3 条，交集不为零
        List<ChapterSummaryEntity> backlogHistory = new ArrayList<>();
        for (int n = 1; n <= 15; n++) {
            int openCh = (n - 1) * 2 + 1;
            int closeCh = openCh + 1;
            openAndCloseWithConsequence(backlogHistory, openCh, closeCh, "第" + n + "号合约争端", "支付第" + n + "笔违约金");
            if (n == 6 || n == 7 || n == 15) {
                int nextCh = closeCh + 1;
                var cat = EventEvidenceBinder.catalog(backlogHistory, nextCh, null);
                assertNotNull(findKeyByValueContains(cat.ids(), "支付第1笔违约金"),
                        "积压 " + n + " 条时第 1 条后果必须在默认目录可选");
                if (n == 15) {
                    String cue = EventEvidenceBinder.planningCue(backlogHistory, nextCh, props);
                    for (int k = 1; k <= 3; k++) {
                        String expected = "支付第" + k + "笔违约金";
                        assertTrue(cue.contains(expected), "planningCue 应列出第 " + k + " 条后果");
                        assertNotNull(findKeyByValueContains(cat.ids(), expected),
                                "摘要目录必须与 planningCue 对齐，包含第 " + k + " 条后果短编号");
                    }
                }
            }
        }
    }

    private void openAndCloseWithConsequence(List<ChapterSummaryEntity> history, int openCh, int closeCh,
                                             String question, String consequence) {
        var msOpen = new ChapterManuscript(openCh, "第" + openCh + "章", "议事厅核查" + question + "。");
        commitChapter(history, ChapterSummaryEntity.builder().chapterNo(openCh).manuscriptHash(msOpen.hash())
                .eventCandidates(List.of(new EventCandidate(null, EventChange.Kind.OPEN, question,
                        msOpen.content(), "EXPLICIT_NARRATION", null, null, null, null, null, null, null))).build(), msOpen);
        var cat = EventEvidenceBinder.catalog(history, closeCh, null);
        String eventId = history.get(history.size() - 1).getNarrativeFrame().newDefinitions().get(0).eventId();
        String ref = findKeyByValue(cat.ids(), eventId);
        var msClose = new ChapterManuscript(closeCh, "第" + closeCh + "章", question + "已有定论，须" + consequence + "。");
        commitChapter(history, ChapterSummaryEntity.builder().chapterNo(closeCh).manuscriptHash(msClose.hash())
                .eventReferenceTable(cat.ids())
                .eventCandidates(List.of(new EventCandidate(ref, EventChange.Kind.CLOSE, null,
                        msClose.content(), "EXPLICIT_NARRATION", question + "已有定论",
                        StoryEvent.Outcome.RESOLVED, consequence, null, null, null, null))).build(), msClose);
    }

    private void commitChapter(List<ChapterSummaryEntity> history, ChapterSummaryEntity summary, ChapterManuscript ms) {
        var prior = NarrativeReplay.through(history, ms.chapterNo() - 1);
        var bound = EventEvidenceBinder.bind(history, prior, summary, ms);
        summary.setNarrativeFrame(NarrativeFrameBuilder.build(prior, summary, ms,
                bound.definitions(), bound.changes(), List.of(), "narrative-v1"));
        history.add(summary);
    }

    private static String findKeyByValue(Map<String, String> ids, String value) {
        if (value == null) return null;
        return ids.entrySet().stream().filter(e -> value.equals(e.getValue()))
                .map(Map.Entry::getKey).findFirst().orElse(null);
    }

    private static String findKeyByValueContains(Map<String, String> ids, String fragment) {
        return ids.entrySet().stream().filter(e -> e.getValue() != null && e.getValue().contains(fragment))
                .map(Map.Entry::getKey).findFirst().orElse(null);
    }

    @Test
    void toleratesNewlineDanglingQuoteAndAdjacentEllipsisWithSummarizedFactWhileBlockingFabrication() {
        List<ChapterSummaryEntity> history = new ArrayList<>();
        // 1. 跨相邻段缺少换行符 \n → 应精确还原全文偏移并正常 OPEN
        String body1 = "他翻了个身。\n他得想个办法阻止父亲集资。\n光靠做梦肯定不行。\n他得找证据。";
        var ms1 = new ChapterManuscript(1, "第1章", body1);
        var s1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ms1.hash())
                .eventCandidates(List.of(new EventCandidate(null, EventChange.Kind.OPEN,
                        "周秀兰能否阻止当场交钱？",
                        "他得想个办法阻止父亲集资。光靠做梦肯定不行。他得找证据。",
                        "EXPLICIT_NARRATION", null, null, null, null, null, null, null)))
                .build();
        var emptyPrior = NarrativeReplay.through(history, 0);
        var bound1 = EventEvidenceBinder.bind(history, emptyPrior, s1, ms1);
        assertEquals(1, bound1.definitions().size(), "跨相邻段仅少换行符的真实原文应正常入账");
        var ref1 = bound1.changes().get(0).evidenceRefs().get(0);
        assertEquals(ref1.quote(), body1.substring(ref1.start(), ref1.end()), "还原偏移必须与正文逐字一致");
        s1.setNarrativeFrame(NarrativeFrameBuilder.build(emptyPrior, s1, ms1, bound1.definitions(), bound1.changes(), List.of(), "narrative-v1"));
        history.add(s1);

        // 2. 截半句对话多补末尾右引号 ” + 客观概括 fact → 应保持 ADVANCE（不再被拒收或误降级 TOUCH_NO_PROGRESS）
        String body2 = "“老陈，”周秀兰终于开口了，声音稳了些，“没见合同，这钱我眼下真动不了。房租要留。”";
        var ms2 = new ChapterManuscript(2, "第2章", body2);
        var cat2 = EventEvidenceBinder.catalog(history, 2, null, body2);
        var s2 = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(ms2.hash())
                .eventReferenceTable(cat2.ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.ADVANCE, null,
                        "周秀兰终于开口了，声音稳了些，“没见合同，这钱我眼下真动不了。”",
                        "EXPLICIT_NARRATION", "周秀兰以未见合同为由拒绝眼下交钱", null, null, null, null, null, null)))
                .build();
        var prior1 = NarrativeReplay.through(history, 1);
        var bound2 = EventEvidenceBinder.bind(history, prior1, s2, ms2);
        assertEquals(1, bound2.changes().size());
        assertEquals(EventChange.Kind.ADVANCE, bound2.changes().get(0).kind(), "带有效客观概括 fact 的推进不应被降级");
        var ref2 = bound2.changes().get(0).evidenceRefs().get(0);
        assertEquals(ref2.quote(), body2.substring(ref2.start(), ref2.end()));
        s2.setNarrativeFrame(NarrativeFrameBuilder.build(prior1, s2, ms2, bound2.definitions(), bound2.changes(), List.of(), "narrative-v1"));
        history.add(s2);

        // 3. 相邻段省略号拆段双定位 + 客观概括 fact → CLOSE 应正常入账并签发两条精确 EvidenceRef
        String body3 = "“没见厂办公章和财务章，我不交钱。”周秀兰把布包往肩上一挎。\n她拉着陆瑾瑜转身就走。";
        var ms3 = new ChapterManuscript(3, "第3章", body3);
        var cat3 = EventEvidenceBinder.catalog(history, 3, null, body3);
        var prior2 = NarrativeReplay.through(history, 2);

        // 反例 A：碎词省略号（第二段不足 5 字）必须拒收
        var sShortEllipsis = ChapterSummaryEntity.builder().chapterNo(3).manuscriptHash(ms3.hash())
                .eventReferenceTable(cat3.ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.CLOSE, null,
                        "没见厂办公章和财务章，我不交钱...就走",
                        "EXPLICIT_NARRATION", "周秀兰成功阻止当场交钱", StoryEvent.Outcome.RESOLVED, null, null, null, null, null)))
                .build();
        assertTrue(EventEvidenceBinder.bind(history, prior2, sShortEllipsis, ms3).changes().isEmpty(), "碎词省略号必须拒收");

        // 反例 B：主观意向、相同人名、相反动作、只复述目标而无结果依据均不能结案。
        for (String badFact : List.of("船长驾船离岸远航", "周秀兰打算不交钱", "陆瑾瑜已办理退学",
                "周秀兰已当场交钱", "周秀兰成功阻止当场交钱")) {
            var sBadFact = ChapterSummaryEntity.builder().chapterNo(3).manuscriptHash(ms3.hash())
                    .eventReferenceTable(cat3.ids())
                    .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.CLOSE, null,
                            "没见厂办公章和财务章，我不交钱...她拉着陆瑾瑜转身就走",
                            "EXPLICIT_NARRATION", badFact, StoryEvent.Outcome.RESOLVED, null, null, null, null, null)))
                    .build();
            assertTrue(EventEvidenceBinder.bind(history, prior2, sBadFact, ms3).changes().isEmpty(), "非法 fact 必须拒收：" + badFact);
        }

        // 反例 C：跨远距离段落拼凑（超过间隔上限或行数上限）→ 必须拒收
        String bodyFar = "“没见厂办公章和财务章，我不交钱。”\n" + "无关背景铺垫句子。\n".repeat(12) + "她拉着陆瑾瑜转身就走。";
        var msFar = new ChapterManuscript(3, "第3章远距", bodyFar);
        var sFar = ChapterSummaryEntity.builder().chapterNo(3).manuscriptHash(msFar.hash())
                .eventReferenceTable(cat3.ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.CLOSE, null,
                        "没见厂办公章和财务章，我不交钱...她拉着陆瑾瑜转身就走",
                        "EXPLICIT_NARRATION", "周秀兰成功阻止当场交钱", StoryEvent.Outcome.RESOLVED, null, null, null, null, null)))
                .build();
        assertTrue(EventEvidenceBinder.bind(history, prior2, sFar, msFar).changes().isEmpty(), "跨远距段落省略号拼凑必须拒收");

        // 反例 D：省略号第二段命中主观/未发生词（“尚未”）→ 必须拒收
        String bodySubj = "“没见厂办公章和财务章，我不交钱。”\n但她尚未离开大门。";
        var msSubj = new ChapterManuscript(3, "第3章未发生", bodySubj);
        var sSubj = ChapterSummaryEntity.builder().chapterNo(3).manuscriptHash(msSubj.hash())
                .eventReferenceTable(cat3.ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.CLOSE, null,
                        "没见厂办公章和财务章，我不交钱...但她尚未离开大门",
                        "EXPLICIT_NARRATION", "周秀兰成功阻止当场交钱", StoryEvent.Outcome.RESOLVED, null, null, null, null, null)))
                .build();
        assertTrue(EventEvidenceBinder.bind(history, prior2, sSubj, msSubj).changes().isEmpty(), "任一段命中主观未发生词必须拒收");

        // 正例：同一引文可省略修饰语，但保留“不交钱”的原始方向。两处引文仍按独立偏移签发。
        var s3Close = ChapterSummaryEntity.builder().chapterNo(3).manuscriptHash(ms3.hash())
                .eventReferenceTable(cat3.ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.CLOSE, null,
                        "没见厂办公章和财务章，我不交钱...她拉着陆瑾瑜转身就走",
                        "EXPLICIT_NARRATION", "没见公章，我不交钱", StoryEvent.Outcome.RESOLVED, null, null, null, null, null)))
                .build();
        var bound3 = EventEvidenceBinder.bind(history, prior2, s3Close, ms3);
        assertEquals(1, bound3.changes().size(), "相邻段双定位 CLOSE 应正常入账");
        assertEquals(EventChange.Kind.CLOSE, bound3.changes().get(0).kind());
        assertEquals(2, bound3.changes().get(0).evidenceRefs().size(), "省略号拆段应签发两条精确 EvidenceRef");
        for (EvidenceRef r : bound3.changes().get(0).evidenceRefs()) {
            assertEquals(r.quote(), body3.substring(r.start(), r.end()));
        }
    }

    @Test
    void resolutionCriterionPreservesLegacyFrameHashAndProtectsNewFrames() throws Exception {
        // 1. 不含 resolutionCriterion 的历史 9 参定义：哈希必须与历史版本明文拼接算法字节级一致
        var legacyDef = new StoryEvent("evt-legacy-1", "line-a", List.of("周秀兰"),
                "周秀兰明日能否阻止交钱？", "家庭存款", List.of("阻止", "失败"),
                StoryEvent.Origin.CHARACTER_CHOICE, List.of(), List.of("交钱"));
        assertNull(legacyDef.resolutionCriterion());
        var legacyUnsigned = new NarrativeFrame(1, 1, "mh-1", NarrativeFrame.GENESIS_HASH, null, 0,
                "narrative-v1", List.of(legacyDef), List.of(), List.of(), null);
        String expectedLegacyPayload = "v=1|ch=1|mh=mh-1|prev=" + NarrativeFrame.GENESIS_HASH
                + "|base=0|cfg=narrative-v1|dir="
                + "\nDEF:evt-legacy-1|line-a|周秀兰明日能否阻止交钱？|家庭存款|CHARACTER_CHOICE|周秀兰|失败,阻止||交钱";
        String expectedLegacyHash = ChapterManuscript.digest(expectedLegacyPayload);
        assertEquals(expectedLegacyHash, NarrativeHashSupport.frameHash(legacyUnsigned),
                "不含 resolutionCriterion 的旧帧必须与既有哈希算法字节级兼容");

        // 2. 传入空白 resolutionCriterion 等价于 null，不污染旧帧哈希
        var blankDef = new StoryEvent("evt-legacy-1", "line-a", List.of("周秀兰"),
                "周秀兰明日能否阻止交钱？", "家庭存款", List.of("阻止", "失败"),
                StoryEvent.Origin.CHARACTER_CHOICE, List.of(), List.of("交钱"), "  \n\t ");
        assertNull(blankDef.resolutionCriterion());
        var blankUnsigned = new NarrativeFrame(1, 1, "mh-1", NarrativeFrame.GENESIS_HASH, null, 0,
                "narrative-v1", List.of(blankDef), List.of(), List.of(), null);
        assertEquals(expectedLegacyHash, NarrativeHashSupport.frameHash(blankUnsigned));

        // 3. 历史 JSON（无 resolutionCriterion 字段）经 Jackson 与 Fastjson2 往返反序列化后，哈希与回放均完全兼容
        var signedLegacy = new NarrativeFrame(1, 1, "mh-1", NarrativeFrame.GENESIS_HASH, expectedLegacyHash, 0,
                "narrative-v1", List.of(legacyDef), List.of(), List.of(), null);
        String jacksonJson = MAPPER.writeValueAsString(signedLegacy);
        assertFalse(jacksonJson.contains("resolutionCriterion"), "@JsonInclude(NON_NULL) 下老事件不应写出 null 字段");
        NarrativeFrame viaJackson = MAPPER.readValue(jacksonJson, NarrativeFrame.class);
        NarrativeFrame viaFastjson = JSON.parseObject(jacksonJson, NarrativeFrame.class);
        assertEquals(expectedLegacyHash, NarrativeHashSupport.frameHash(viaJackson));
        assertEquals(expectedLegacyHash, NarrativeHashSupport.frameHash(viaFastjson));
        var legacySummary = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash("mh-1")
                .narrativeFrame(viaJackson).build();
        var legacyView = NarrativeReplay.through(List.of(legacySummary), 1);
        assertTrue(legacyView.diagnostics().stream()
                .noneMatch(d -> d.category() == NarrativeDiagnostic.Category.HISTORY_CORRUPTED));

        // 4. 带非空 resolutionCriterion 的新帧纳入防篡改保护：篡改该字段后必须被 NarrativeReplay 拦截
        var criterionDef = new StoryEvent("evt-new-1", null, List.of("周秀兰"),
                "街道司法科如何认定单据效力？", null, List.of(),
                StoryEvent.Origin.CHARACTER_CHOICE, List.of(), List.of(),
                "司法科工作人员就该单据给出明确效力认定或拒绝受理结论");
        var newUnsigned = new NarrativeFrame(1, 1, "mh-2", NarrativeFrame.GENESIS_HASH, null, 0,
                "narrative-v1", List.of(criterionDef), List.of(), List.of(), null);
        String newHash = NarrativeHashSupport.frameHash(newUnsigned);
        var noCriterionSameEvent = new StoryEvent("evt-new-1", null, List.of("周秀兰"),
                "街道司法科如何认定单据效力？", null, List.of(),
                StoryEvent.Origin.CHARACTER_CHOICE, List.of(), List.of(), null);
        assertNotEquals(newHash, NarrativeHashSupport.frameHash(new NarrativeFrame(1, 1, "mh-2",
                NarrativeFrame.GENESIS_HASH, null, 0, "narrative-v1",
                List.of(noCriterionSameEvent), List.of(), List.of(), null)));

        var tamperedDef = new StoryEvent("evt-new-1", null, List.of("周秀兰"),
                "街道司法科如何认定单据效力？", null, List.of(),
                StoryEvent.Origin.CHARACTER_CHOICE, List.of(), List.of(),
                "被篡改的完成标准");
        var tamperedFrame = new NarrativeFrame(1, 1, "mh-2", NarrativeFrame.GENESIS_HASH, newHash, 0,
                "narrative-v1", List.of(tamperedDef), List.of(), List.of(), null);
        var tamperedSummary = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash("mh-2")
                .narrativeFrame(tamperedFrame).build();
        var tamperedView = NarrativeReplay.through(List.of(tamperedSummary), 1);
        assertTrue(tamperedView.diagnostics().stream()
                .anyMatch(d -> d.category() == NarrativeDiagnostic.Category.HISTORY_CORRUPTED),
                "篡改 resolutionCriterion 必须触发 HISTORY_CORRUPTED");
    }

    @Test
    void resolutionCriterionBindsOnOpenAndRendersInCatalogForSubsequentChapters() throws Exception {
        // 1. 覆盖 79 / 80 / 81 / 94 / 112 / 120 / 121 字边界、空白与换行：<=120 字完整落帧并完整展示（不截断结尾限定语），>120 字整条省略
        String tailClause = "仅口头敷衍或推迟不算完成";
        for (int len : List.of(79, 80, 81, 94, 112, 120, 121)) {
            String criterion = "标".repeat(len - tailClause.length()) + tailClause;
            assertEquals(len, criterion.length());
            // 穿插换行与前后空白以同时验证空白压平后按实际字符数判定边界
            String rawInput = "  \n" + criterion.substring(0, 10) + "\n\t" + criterion.substring(10) + "  ";
            String expectedNormalized = criterion.substring(0, 10) + " " + criterion.substring(10);
            // 压平后多了一个空格，因此当 len==120 时不插入额外中间换行，改为仅首尾空白，精确测 120 与 121
            String candidateText = (len == 120 || len == 121) ? "  " + criterion + "\n" : rawInput;
            String expectedStored = (len == 120 || len == 121) ? criterion : expectedNormalized;

            String body1 = "周秀兰把集资传单叠进兜里，说明早去街道司法科问清楚。";
            var ms1 = new ChapterManuscript(1, "第1章", body1);
            var s1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ms1.hash())
                    .eventCandidates(List.of(new EventCandidate(null, EventChange.Kind.OPEN,
                            "街道司法科如何认定集资传单效力？", body1,
                            "EXPLICIT_NARRATION", null, null, null, null, null, null, null, candidateText)))
                    .build();
            var emptyPrior = NarrativeReplay.through(List.of(), 0);
            var bound1 = EventEvidenceBinder.bind(List.of(), emptyPrior, s1, ms1);
            assertEquals(1, bound1.definitions().size(), "无论标准是否超限，事件都必须正常立项 len=" + len);
            StoryEvent def = bound1.definitions().get(0);
            s1.setNarrativeFrame(NarrativeFrameBuilder.build(emptyPrior, s1, ms1,
                    bound1.definitions(), bound1.changes(), List.of(), "narrative-v1"));

            var cat2 = EventEvidenceBinder.catalog(List.of(s1), 2, null, "次日清晨。");
            if (expectedStored.length() <= 120) {
                assertEquals(expectedStored, def.resolutionCriterion(), "上限内应原样压平存储 len=" + len);
                assertTrue(cat2.text().contains(" 完成标准 " + expectedStored + "\n"),
                        "目录必须完整展示结尾限定语而非二次截断 len=" + len + " actual=" + cat2.text());
                assertTrue(cat2.text().contains(tailClause), "结尾限定语不得丢失 len=" + len);
            } else {
                assertNull(def.resolutionCriterion(), "超过 120 字上限应整条省略而不截断半句 len=" + len);
                assertFalse(cat2.text().contains("完成标准"), "超限省略后目录不得出现残句 len=" + len);
            }
        }

        // 2. 连续执行与中途序列化恢复后的目录、事件状态与帧哈希完全一致（含带标准与无标准双事件）
        String criterion94 = "周秀兰就刘婶这笔高息集资做出明确的最终取舍并落地：明确拒绝或打消参与刘婶集资的念头（如正式回绝或转作他用确认不再参与），或已经实际交钱参与刘婶集资；仅口头敷衍、暂时观望或推迟决定不算完成。";
        assertEquals(94, criterion94.length());
        String body1 = "周秀兰把集资传单叠进兜里，说明早去街道司法科问清楚。\n老周也在院门口问明天要不要去厂里。";
        var ms1 = new ChapterManuscript(1, "第1章", body1);
        var s1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ms1.hash())
                .eventCandidates(List.of(
                        new EventCandidate(null, EventChange.Kind.OPEN,
                                "周秀兰是否参与高息集资？",
                                "周秀兰把集资传单叠进兜里，说明早去街道司法科问清楚。",
                                "EXPLICIT_NARRATION", null, null, null, null, null, null, null, criterion94),
                        new EventCandidate(null, EventChange.Kind.OPEN,
                                "老周明天是否去厂里？",
                                "老周也在院门口问明天要不要去厂里。",
                                "EXPLICIT_NARRATION", null, null, null, null, null, null, null)
                ))
                .build();
        var emptyPrior = NarrativeReplay.through(List.of(), 0);
        var bound1 = EventEvidenceBinder.bind(List.of(), emptyPrior, s1, ms1);
        s1.setNarrativeFrame(NarrativeFrameBuilder.build(emptyPrior, s1, ms1,
                bound1.definitions(), bound1.changes(), List.of(), "narrative-v1"));

        var directCat2 = EventEvidenceBinder.catalog(List.of(s1), 2, null, "次日清晨。");
        String[] lines = directCat2.text().split("\n");
        String withLine = Arrays.stream(lines).filter(l -> l.contains("周秀兰是否参与高息集资")).findFirst().orElseThrow();
        String withoutLine = Arrays.stream(lines).filter(l -> l.contains("老周明天是否去厂里")).findFirst().orElseThrow();
        assertTrue(withLine.endsWith(" 完成标准 " + criterion94), "目录应完整展示 80+ 字完成标准：" + withLine);
        assertFalse(withoutLine.contains("完成标准"), "无完成标准的事件目录格式不应变化：" + withoutLine);

        // 模拟落盘后进程重启（Jackson 往返反序列化），验证目录、状态与帧哈希完全一致
        ChapterSummaryEntity restoredS1 = MAPPER.readValue(MAPPER.writeValueAsString(s1), ChapterSummaryEntity.class);
        var restoredView1 = NarrativeReplay.through(List.of(restoredS1), 1);
        assertFalse(restoredView1.hasHistoryCorruption());
        assertEquals(s1.getNarrativeFrame().frameHash(), restoredView1.lastFrameHash());
        assertEquals(directCat2, EventEvidenceBinder.catalog(List.of(restoredS1), 2, null, "次日清晨。"));
        assertEquals(NarrativeReplay.through(List.of(s1), 1), restoredView1);
    }

    @Test
    void toleratesInlineDialogueInterjectionAndUsesResolutionCriterionForIssueCue() {
        List<ChapterSummaryEntity> history = new ArrayList<>();
        String body1 = "周秀兰把协议压在玻璃板下，让陆远山中午去说明会问清楚再说交钱。";
        var ms1 = new ChapterManuscript(1, "第1章", body1);
        var s1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ms1.hash())
                .eventCandidates(List.of(new EventCandidate(null, EventChange.Kind.OPEN,
                        "陆远山能否在中午的说明会上识破骗局并拒绝当场交钱？", body1,
                        "EXPLICIT_NARRATION", null, null, null, null, null, null, null,
                        "陆远山回家时未携带交款收据，或明确表示拒绝参与集资")))
                .build();
        var prior0 = NarrativeReplay.through(history, 0);
        var bound1 = EventEvidenceBinder.bind(history, prior0, s1, ms1);
        assertEquals(1, bound1.definitions().size());
        s1.setNarrativeFrame(NarrativeFrameBuilder.build(prior0, s1, ms1,
                bound1.definitions(), bound1.changes(), List.of(), "narrative-v1"));
        history.add(s1);

        // 1. 同段对话说话人插叙省略（原文含 ”陆远山终于说，声音闷闷的，“，模型抠掉后拼成连续台词）-> 精确拆为 2 条真实 EvidenceRef
        String body2 = "“我明天去找老赵问问。”陆远山终于说，声音闷闷的，“问清楚联数，问清楚分红怎么写。问清楚了再说交不交钱。”";
        var ms2 = new ChapterManuscript(2, "第2章", body2);
        var cat2 = EventEvidenceBinder.catalog(history, 2, null, body2);
        var s2 = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(ms2.hash())
                .eventReferenceTable(cat2.ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.ADVANCE, null,
                        "我明天去找老赵问问。问清楚联数，问清楚分红怎么写。问清楚了再说交不交钱。",
                        "EXPLICIT_NARRATION", "明天去找老赵问问，问清楚了再说交不交钱", null, null, null, null, null, null)))
                .build();
        var prior1 = NarrativeReplay.through(history, 1);
        var bound2 = EventEvidenceBinder.bind(history, prior1, s2, ms2);
        assertEquals(1, bound2.changes().size(), "同段对话插叙省略应精确还原双段定位");
        assertEquals(EventChange.Kind.ADVANCE, bound2.changes().get(0).kind());
        assertEquals(2, bound2.changes().get(0).evidenceRefs().size());
        for (EvidenceRef r : bound2.changes().get(0).evidenceRefs()) {
            assertEquals(r.quote(), body2.substring(r.start(), r.end()));
        }

        // 反例安全门：插叙含否定词、插叙含主观词、跨段落换行、或超长插叙(>45字) 均必须拒收
        for (String badBody : List.of(
                "“我明天去找老赵问问。”他并不是真的说，“问清楚联数，问清楚分红怎么写。问清楚了再说交不交钱。”",
                "“我明天去找老赵问问。”他怀疑地说，“问清楚联数，问清楚分红怎么写。问清楚了再说交不交钱。”",
                "“我明天去找老赵问问。”\n他说，“问清楚联数，问清楚分红怎么写。问清楚了再说交不交钱。”",
                "“我明天去找老赵问问。”陆远山站起身把椅子往后一推走到窗边点上一根烟又抬头望了望弄堂口的天色这才转身走回桌边慢慢地说道，“问清楚联数，问清楚分红怎么写。问清楚了再说交不交钱。”")) {
            var badMs = new ChapterManuscript(2, "反例", badBody);
            var badSummary = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(badMs.hash())
                    .eventReferenceTable(cat2.ids())
                    .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.ADVANCE, null,
                            "我明天去找老赵问问。问清楚联数，问清楚分红怎么写。问清楚了再说交不交钱。",
                            "EXPLICIT_NARRATION", "陆远山决定次日核实条款，暂未交钱", null, null, null, null, null, null)))
                    .build();
            assertTrue(EventEvidenceBinder.bind(history, prior1, badSummary, badMs).changes().isEmpty(),
                    "危险夹叙必须拒收：" + badBody);
        }

        s2.setNarrativeFrame(NarrativeFrameBuilder.build(prior1, s2, ms2,
                bound2.definitions(), bound2.changes(), List.of(), "narrative-v1"));
        history.add(s2);

        // 2. 引文未命中 question 的 2 字 bigram，但命中 resolutionCriterion 的「集资」且无同目录歧义 -> CLOSE 正常入账
        String body3 = "“集资那个尾款，”陆远山把本子推回桌子中间，“先不交了。老赵那边我去说，就说家里这个月紧，往后挪。”";
        var ms3 = new ChapterManuscript(3, "第3章", body3);
        var cat3 = EventEvidenceBinder.catalog(history, 3, null, body3);
        var s3 = ChapterSummaryEntity.builder().chapterNo(3).manuscriptHash(ms3.hash())
                .eventReferenceTable(cat3.ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.CLOSE, null,
                        "“集资那个尾款，”陆远山把本子推回桌子中间，“先不交了。老赵那边我去说，就说家里这个月紧，往后挪。”",
                        "EXPLICIT_NARRATION", "先不交了", StoryEvent.Outcome.RESOLVED, null, null, null, null, null)))
                .build();
        var prior2 = NarrativeReplay.through(history, 2);
        var bound3 = EventEvidenceBinder.bind(history, prior2, s3, ms3);
        assertEquals(1, bound3.changes().size(), "命中 resolutionCriterion 中的事项词应允许 CLOSE 绑定");
        assertEquals(EventChange.Kind.CLOSE, bound3.changes().get(0).kind());

        // 3. 多事件消歧守卫仍生效：若同目录存在另一条开放事件也含「集资」，仅命中共享词「集资」的引文必须拒收
        String bodyExtra = "隔壁王家也凑钱去交厂里那笔集资款。";
        var msExtra = new ChapterManuscript(3, "并发事件", bodyExtra);
        var sExtraOpen = ChapterSummaryEntity.builder().chapterNo(3).manuscriptHash(msExtra.hash())
                .eventCandidates(List.of(new EventCandidate(null, EventChange.Kind.OPEN,
                        "王家是否追回那笔集资款？", bodyExtra,
                        "EXPLICIT_NARRATION", null, null, null, null, null, null, null,
                        "王家明确拿回集资款或放弃追讨")))
                .build();
        var boundExtra = EventEvidenceBinder.bind(history, prior2, sExtraOpen, msExtra);
        sExtraOpen.setNarrativeFrame(NarrativeFrameBuilder.build(prior2, sExtraOpen, msExtra,
                boundExtra.definitions(), boundExtra.changes(), List.of(), "narrative-v1"));
        List<ChapterSummaryEntity> historyWithRival = new ArrayList<>(history);
        historyWithRival.add(sExtraOpen);
        var prior3 = NarrativeReplay.through(historyWithRival, 3);
        String ambiguousBody = "“集资那个尾款，”桌边传来一声低语，“先不交了。”";
        var cat4 = EventEvidenceBinder.catalog(historyWithRival, 4, null, ambiguousBody);
        String e1Key = cat4.ids().entrySet().stream()
                .filter(e -> e.getValue().equals(bound1.definitions().get(0).eventId()))
                .map(Map.Entry::getKey).findFirst().orElseThrow();
        var ms4 = new ChapterManuscript(4, "歧义章", ambiguousBody);
        var sAmbiguous = ChapterSummaryEntity.builder().chapterNo(4).manuscriptHash(ms4.hash())
                .eventReferenceTable(cat4.ids())
                .eventCandidates(List.of(new EventCandidate(e1Key, EventChange.Kind.CLOSE, null,
                        ambiguousBody, "EXPLICIT_NARRATION", "先不交了", StoryEvent.Outcome.RESOLVED, null, null, null, null, null)))
                .build();
        var boundAmbiguous = EventEvidenceBinder.bind(historyWithRival, prior3, sAmbiguous, ms4);
        assertTrue(boundAmbiguous.changes().isEmpty(), "仅命中与竞品共享的「集资」词必须被多事件消歧拦截");
        assertTrue(sAmbiguous.getNarrativeDiagnostics().stream()
                .anyMatch(d -> d.reason().contains("无法区分本次目录中的多个事项")));
    }

    @Test
    void precedingDialogueContextResolvesShortAnswerWithoutRelaxingFactOrSceneBoundary() {
        String body1 = "她问老周这笔集资款到底交不交钱。";
        var ms1 = new ChapterManuscript(1, "第1章", body1);
        var s1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ms1.hash())
                .eventCandidates(List.of(new EventCandidate(null, EventChange.Kind.OPEN,
                        "老周是否交钱参加集资？", body1,
                        "EXPLICIT_NARRATION", null, null, null, null, null, null, null,
                        "明确答复交钱或不交钱")))
                .build();
        var prior0 = NarrativeReplay.through(List.of(), 0);
        var bound1 = EventEvidenceBinder.bind(List.of(), prior0, s1, ms1);
        assertEquals(1, bound1.definitions().size());
        s1.setNarrativeFrame(NarrativeFrameBuilder.build(prior0, s1, ms1,
                bound1.definitions(), bound1.changes(), List.of(), "narrative-v1"));
        var history = new ArrayList<ChapterSummaryEntity>(List.of(s1));
        var prior1 = NarrativeReplay.through(history, 1);

        // 1. 紧邻前一段问句含「交钱」，本段答句「没交」仅引答句即可通过事项定位并 CLOSE，且 EvidenceRef 仍只定位答句
        String body2 = "她把水泼到院外，回头盯着他：“你交钱了没有？”\n\n“没交。”他把毛巾搭在绳上。";
        var ms2 = new ChapterManuscript(2, "第2章", body2);
        var cat2 = EventEvidenceBinder.catalog(history, 2, null, body2);
        var s2 = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(ms2.hash())
                .eventReferenceTable(cat2.ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.CLOSE, null,
                        "“没交。”他把毛巾搭在绳上。", "EXPLICIT_NARRATION", "没交",
                        StoryEvent.Outcome.RESOLVED, null, null, null, null, null)))
                .build();
        var bound2 = EventEvidenceBinder.bind(history, prior1, s2, ms2);
        assertEquals(1, bound2.changes().size(), "紧邻前句问话应帮助答句通过事项线索校验");
        assertEquals(EventChange.Kind.CLOSE, bound2.changes().get(0).kind());
        assertEquals("“没交。”他把毛巾搭在绳上。", bound2.changes().get(0).evidenceRefs().get(0).quote());

        // 2. fact 仍严禁从前句借字：答句本身不包含「你交钱了没有」，必须拒收
        var sBorrowFact = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(ms2.hash())
                .eventReferenceTable(cat2.ids())
                .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.CLOSE, null,
                        "“没交。”他把毛巾搭在绳上。", "EXPLICIT_NARRATION", "你交钱了没有",
                        StoryEvent.Outcome.RESOLVED, null, null, null, null, null)))
                .build();
        assertTrue(EventEvidenceBinder.bind(history, prior1, sBorrowFact, ms2).changes().isEmpty(),
                "fact 只能出自答句 quote 本身，绝不能从前句借字");

        // 3. 场景分隔线、连续两空行、或相隔超过两段时，不得跨场景/跨远段拉取前文
        for (String separatedBody : List.of(
                "“你交钱了没有？”\n\n---\n\n“没交。”他把毛巾搭在绳上。",
                "“你交钱了没有？”\n\n\n“没交。”他把毛巾搭在绳上。",
                "“你交钱了没有？”\n\n屋外起了风。\n\n檐角滴下两滴雨水。\n\n远巷传来自行车铃声。\n\n“没交。”他把毛巾搭在绳上。")) {
            var sepMs = new ChapterManuscript(2, "隔断", separatedBody);
            var sepSummary = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(sepMs.hash())
                    .eventReferenceTable(cat2.ids())
                    .eventCandidates(List.of(new EventCandidate("E1", EventChange.Kind.CLOSE, null,
                            "“没交。”他把毛巾搭在绳上。", "EXPLICIT_NARRATION", "没交",
                            StoryEvent.Outcome.RESOLVED, null, null, null, null, null)))
                    .build();
            assertTrue(EventEvidenceBinder.bind(history, prior1, sepSummary, sepMs).changes().isEmpty(),
                    "跨场景或远距前文不得放行：" + separatedBody);
        }

        // 4. 同目录多事件消歧守卫：前句仅命中两个开放事件共享词「集资」，仍须按歧义拒收
        String bodyRival = "隔壁李家也在商量集资的事。";
        var msRival = new ChapterManuscript(2, "竞品", bodyRival);
        var sRival = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(msRival.hash())
                .eventCandidates(List.of(new EventCandidate(null, EventChange.Kind.OPEN,
                        "李家是否退出集资？", bodyRival,
                        "EXPLICIT_NARRATION", null, null, null, null, null, null, null,
                        "李家明确表态退出或继续集资")))
                .build();
        var boundRival = EventEvidenceBinder.bind(history, prior1, sRival, msRival);
        sRival.setNarrativeFrame(NarrativeFrameBuilder.build(prior1, sRival, msRival,
                boundRival.definitions(), boundRival.changes(), List.of(), "narrative-v1"));
        var historyWithRival = new ArrayList<ChapterSummaryEntity>(history);
        historyWithRival.add(sRival);
        var prior2 = NarrativeReplay.through(historyWithRival, 2);

        String ambigBody = "“那桩集资的事到底定没定？”\n\n“没定。”他合上本子。";
        var msAmbig = new ChapterManuscript(3, "歧义", ambigBody);
        var cat3 = EventEvidenceBinder.catalog(historyWithRival, 3, null, ambigBody);
        String e1Key = cat3.ids().entrySet().stream()
                .filter(e -> e.getValue().equals(bound1.definitions().get(0).eventId()))
                .map(Map.Entry::getKey).findFirst().orElseThrow();
        var sAmbig = ChapterSummaryEntity.builder().chapterNo(3).manuscriptHash(msAmbig.hash())
                .eventReferenceTable(cat3.ids())
                .eventCandidates(List.of(new EventCandidate(e1Key, EventChange.Kind.CLOSE, null,
                        "“没定。”他合上本子。", "EXPLICIT_NARRATION", "没定",
                        StoryEvent.Outcome.RESOLVED, null, null, null, null, null)))
                .build();
        var boundAmbig = EventEvidenceBinder.bind(historyWithRival, prior2, sAmbig, msAmbig);
        assertTrue(boundAmbig.changes().isEmpty(), "前句仅命中共享词「集资」必须被多事件消歧拦截");
        assertTrue(sAmbig.getNarrativeDiagnostics().stream()
                .anyMatch(d -> d.reason().contains("无法区分本次目录中的多个事项")));
    }

}
