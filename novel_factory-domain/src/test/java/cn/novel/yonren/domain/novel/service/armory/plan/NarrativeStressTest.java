package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.config.StoryProperties.NarrativeProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect;
import cn.novel.yonren.domain.novel.model.valobj.narrative.*;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterSummaryService;
import cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder;
import cn.novel.yonren.domain.novel.service.armory.memory.CharacterStateProjector;
import cn.novel.yonren.domain.novel.service.armory.narrative.*;
import com.alibaba.fastjson2.JSON;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.regex.Pattern;

import static cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class NarrativeStressTest {
    private List<ChapterSummaryEntity> history = new ArrayList<>();
    private final NarrativeProperties props = new NarrativeProperties();
    private final StageBlueprintEntity stage = StageBlueprintEntity.builder().stageNo(1).build();

    NarrativeStressTest() {
        props.setMode(NarrativeProperties.Mode.APPLY);
        props.setMaxAutoScope(NarrativeProperties.AutoScope.L2);
    }

    private NarrativeReplay.NarrativeView view() {
        return NarrativeReplay.through(history, history.size());
    }

    private EventEvidenceBinder.Catalog catalog() {
        return EventEvidenceBinder.catalog(history, history.size() + 1, null);
    }

    private String ref(String id) {
        return catalog().ids().entrySet().stream().filter(e -> e.getValue().equals(id))
                .map(Map.Entry::getKey).findFirst().orElseThrow();
    }

    private void append(String body, CharacterEffect effect, EventCandidate... candidates) {
        int no = history.size() + 1;
        var ms = new ChapterManuscript(no, "章" + no, body);
        var summary = ChapterSummaryEntity.builder().chapterNo(no).manuscriptHash(ms.hash())
                .eventReferenceTable(candidates.length == 0 ? null : catalog().ids())
                .eventCandidates(List.of(candidates)).build();
        if (effect != null) {
            summary.setCharacterEffects(List.of(effect));
            assertEquals(1, CharacterEvidenceBinder.bind(summary, ms, history, false).effectsAccepted());
        }
        var prior = view();
        var bound = EventEvidenceBinder.bind(history, prior, summary, ms);
        summary.setNarrativeFrame(NarrativeFrameBuilder.build(prior, summary, ms,
                bound.definitions(), bound.changes(), List.of(), props.getPolicyVersion()));
        history.add(summary);
    }

    private void restart() {
        var before = view();
        history = JSON.parseArray(JSON.toJSONString(history), ChapterSummaryEntity.class);
        assertEquals(before, view());
    }

    private String open(String question) {
        var quote = "开始核查" + question;
        append(quote + "。", null, new EventCandidate(null, OPEN, question, quote,
                "EXPLICIT_NARRATION", null, null, null, null, null, null, null));
        return history.get(history.size() - 1).getNarrativeFrame().newDefinitions().get(0).eventId();
    }

    private EventCandidate close(String id, String fact, String consequence) {
        return new EventCandidate(ref(id), CLOSE, null, fact + "，须" + consequence, "EXPLICIT_NARRATION",
                fact, StoryEvent.Outcome.RESOLVED, consequence, null, null, null, null);
    }

    private void settle(String id, String consequence) {
        var candidate = close(id, view().eventOf(id).definition().question() + "已有结论", consequence);
        append(candidate.quote() + "。", null, candidate);
        assertTrue(view().isClosed(id));
    }

    private EventCandidate consume(String id, String consequence, String quote) {
        return new EventCandidate(ref(id), CONSUME, null, quote, "EXPLICIT_NARRATION",
                null, null, null, ref(id + ":" + consequence), null, null, null);
    }

    private boolean accepted(String id, EventChange.Kind kind, String quote, String... names) {
        var ms = new ChapterManuscript(history.size() + 1, "核验", quote);
        var people = Arrays.stream(names).map(name -> {
            var person = new ChapterSummaryEntity.StateEntry();
            person.setName(name);
            return person;
        }).toList();
        var candidate = new EventCandidate(ref(id), kind, null, quote, "EXPLICIT_NARRATION",
                quote, StoryEvent.Outcome.RESOLVED, null, null, null, null, null);
        var summary = ChapterSummaryEntity.builder().chapterNo(ms.chapterNo()).manuscriptHash(ms.hash())
                .characterStates(people).eventReferenceTable(catalog().ids())
                .eventCandidates(List.of(candidate)).build();
        return !EventEvidenceBinder.bind(history, view(), summary, ms).changes().isEmpty();
    }

    @Test
    void closingEvidenceMustSupportTheResultNotJustThePersonOrTopic() {
        String id = open("林安能否签署协议");
        String text = "林安没有签署协议，收起纸笔。";
        for (String fact : List.of("林安当场签署协议", "林安领取证书", "签署协议")) {
            append(text, null, new EventCandidate(ref(id), CLOSE, null, text, "EXPLICIT_NARRATION",
                    fact, StoryEvent.Outcome.RESOLVED, "收起纸笔", null, null, null, null));
            assertTrue(view().openEventIds().contains(id), fact);
            assertTrue(view().unconsumedConsequences().isEmpty());
        }
        // 省略部分不能隐藏否定或主观语境，即使两端和结果本身都能逐字定位。
        append("林安签署协议。这只是他的想象。笔还搁在桌上。", null,
                new EventCandidate(ref(id), CLOSE, null, "林安签署协议…笔还搁在桌上",
                        "EXPLICIT_NARRATION", "签署协议", StoryEvent.Outcome.RESOLVED,
                        null, null, null, null, null));
        assertTrue(view().openEventIds().contains(id));
        append("林安当着众人的面签署了协议。", null,
                new EventCandidate(ref(id), CLOSE, null, "林安当着众人的面签署了协议",
                        "EXPLICIT_NARRATION", "林安签署协议", StoryEvent.Outcome.RESOLVED,
                        null, null, null, null, null));
        restart();
        assertTrue(view().isClosed(id));
        assertTrue(view().isEventTrusted(id));
    }

    @Test
    void shortenedNamesAreNotIssueEvidenceButShortIssueTermsStillCount() {
        String id = open("维尔纳如何在残卷被暂管的情况下完成旧矿外侧任务并应对裂隙异常？");
        String name = "维尔纳·阿什福德";
        for (var kind : List.of(TOUCH_NO_PROGRESS, ADVANCE, CLOSE)) {
            assertTrue(accepted(id, kind, "维尔纳交回了残卷。", name));
            assertFalse(accepted(id, kind, "维尔纳把副本塞回内袋，指尖碰到回执背面那道仅存的刻痕", name));
        }
    }

    @Test
    void sharedLocationCannotAssignEvidenceToEitherIssue() {
        String a = open("旧矿外侧的裂隙异常与家族残卷有何具体关联？");
        String b = open("如何在残卷被暂管的情况下完成旧矿外侧任务并应对裂隙异常？");
        String shared = "你的编队位置我保住了。明晨第一批，旧矿外侧。";
        String specific = "旧矿外侧任务已经完成。";
        for (var kind : List.of(TOUCH_NO_PROGRESS, ADVANCE, CLOSE)) {
            assertTrue(accepted(b, kind, specific, "维尔纳"));
            assertFalse(accepted(a, kind, specific, "维尔纳"));
            assertFalse(accepted(a, kind, shared, "维尔纳"));
            assertFalse(accepted(b, kind, shared, "维尔纳"));
        }
    }

    @Test
    void missedAnswersCanCloseWithContinuousEvidenceAndBadQuoteIsTraceable() {
        String advice = open("街道司法科如何认定无书面保本承诺的集资单据效力？");
        String stop = open("陆远山与周秀兰能否及时赶到厂区阻止老周补交工本费或挽回已交款项？");
        String answer = "一、传单无保本条款；二、口头承诺难认定，须有书面编号公章";
        String result = "老周那两百，今天没交";
        var bad = new EventCandidate(ref(stop), CLOSE, null, "老周那两百……今天没交", "EXPLICIT_NARRATION",
                "今天没交", StoryEvent.Outcome.RESOLVED, null, null, null, null, null);
        append(answer + "。" + result + "。", null, bad,
                new EventCandidate(ref(advice), CLOSE, null, answer, "EXPLICIT_NARRATION",
                        "口头承诺难认定", StoryEvent.Outcome.RESOLVED, null, null, null, null, null),
                new EventCandidate(ref(stop), CLOSE, null, result, "EXPLICIT_NARRATION",
                        "今天没交", StoryEvent.Outcome.RESOLVED, null, null, null, null, null));
        restart();
        assertTrue(view().isClosed(advice) && view().isClosed(stop));
        assertFalse(view().hasPendingVerifications());
        var rejection = view().diagnosticsOf(NarrativeDiagnostic.Category.CANDIDATE_REJECTED).get(0);
        assertEquals(stop, rejection.eventId());
        assertTrue(rejection.reason().contains("CLOSE"));
        assertTrue(rejection.reason().contains("引文未在正文连续命中"));
    }

    @Test
    void peopleCanDisambiguateTheSameIssueButCannotProveItByThemselves() {
        String a = open("周岚是否签约");
        String b = open("林安是否签约");
        assertTrue(accepted(a, CLOSE, "周岚已签约。", "周岚", "林安"));
        assertFalse(accepted(b, CLOSE, "周岚已签约。", "周岚", "林安"));
        assertFalse(accepted(a, CLOSE, "两人已经签约。", "周岚", "林安"));
        assertFalse(accepted(a, CLOSE, "周岚出门了。", "周岚", "林安"));
    }

    @Test
    void sameOffsetConflictDoesNotQuarantineIndependentConclusionOrItsConsequence() {
        String a = open("交付争议");
        String b = open("费用争议");
        var disputed = close(a, "交付争议已解决", "归还样品");
        var advance = new EventCandidate(ref(a), ADVANCE, null, disputed.quote(), "EXPLICIT_NARRATION",
                "交付争议已解决", null, null, null, null, null, null);
        var independent = close(b, "费用争议已解决", "退还押金");
        append(disputed.quote() + "。" + independent.quote() + "。", null, advance, independent, disputed);
        restart();
        assertTrue(view().hasPendingVerifications());
        assertFalse(view().hasHistoryCorruption());
        assertEquals(Set.of(a), view().untrustedEventIds());
        assertTrue(view().isClosed(b));
        append("已经退还押金。", null, consume(b, "退还押金", "已经退还押金"));
        assertTrue(view().unconsumedConsequences().isEmpty());
    }

    @Test
    void rejectedEvidenceCannotReserveConsequenceBeforeValidEvidence() {
        var id = open("费用争议");
        settle(id, "补付第7笔费用");
        var wrong = consume(id, "补付第7笔费用", "已补付第8笔费用");
        var right = consume(id, "补付第7笔费用", "已补付第7笔费用");
        append(wrong.quote() + "。" + right.quote() + "。", null, wrong, right, right);
        restart();
        var changes = history.get(2).getNarrativeFrame().changes();
        assertEquals(1, changes.size());
        assertEquals(right.quote(), changes.get(0).evidenceRefs().get(0).quote());
        assertTrue(view().unconsumedConsequences().isEmpty());
        assertFalse(view().hasPendingVerifications());
    }

    @Test
    void crossingThreadsQueueByConsequenceCreationAndPromoteNextAfterConsumption() {
        var ids = List.of(open("甲案"), open("乙案"), open("丙案"), open("丁案"));
        List<String> fifo = new ArrayList<>();
        for (int i : List.of(3, 1, 2, 0)) {
            String cost = "缴纳第" + (i + 1) + "笔费用";
            settle(ids.get(i), cost);
            fifo.add(ids.get(i) + ":" + cost);
        }
        restart();
        assertEquals(fifo, view().unconsumedConsequences());
        for (int i = 0; i < fifo.size(); i++) {
            var choices = PlanPremises.from(history, history.size() + 1, props).choices();
            assertEquals(fifo.get(i), choices.get("C1").targetId());
            String cost = EventEvidenceBinder.consequenceDisplayText(fifo.get(i));
            String id = EventEvidenceBinder.eventIdOfConsequence(fifo.get(i));
            append("已经" + cost + "。", null, consume(id, cost, "已经" + cost));
            assertEquals(fifo.subList(i + 1, fifo.size()), view().unconsumedConsequences());
        }
    }

    private ChapterPlanItemEntity plan(int no, String action, String... refs) {
        var scene = new ScenePlan("s1", List.of("苏青"), action, "时间紧迫", List.of(),
                "完成" + action, "推进", List.of(), "大厅", "午后");
        var item = ChapterPlanItemEntity.builder().chapterNo(no).schemaVersion(2).scenes(List.of(scene))
                .characters(List.of("苏青")).premiseRefs(List.of(refs)).build();
        ScenePlanPolicy.normalize(item);
        PlanPremises.from(history, history.size() + 1, props).bind(stage, item);
        assertEquals(refs.length, item.getPlanBinding().dependsOn().size());
        return JSON.parseObject(JSON.toJSONString(item), ChapterPlanItemEntity.class);
    }

    private EffectivePlanService.PrepareResult prepare(ChapterPlanItemEntity item,
                                                        EffectivePlanService.SingleChapterReplanner planner) {
        return new EffectivePlanService().prepare(new EffectivePlanService.PrepareRequest(null, null,
                item, history, stage, null, null, props, false, new HashMap<>(), planner));
    }

    @Test
    void earlyClosureInvalidatesOnlyDependentPlanAndAllowsAftermath() {
        var id = open("费用争议");
        var pending = plan(3, "参与争议仲裁", "E1");
        var unrelated = plan(3, "整理档案");
        settle(id, "退回押金");
        restart();
        assertFalse(prepare(unrelated, null).isBlocked());
        assertTrue(prepare(pending, null).isBlocked());
        var result = prepare(pending, (original, report, guidance) -> {
            assertTrue(guidance.contains("退回押金"));
            return plan(3, "退回押金", "C1");
        });
        assertEquals(EffectivePlanService.ResolutionStatus.REPLANNED_L2, result.status(), result.blockReason());
        assertEquals(Set.of(id + ":退回押金"), EventEvidenceBinder.selectedConsequenceRefs(result.effectiveItem()));
    }

    private void decide(String value, String prior) {
        String body = "苏青决定" + value + "。";
        append(body, new CharacterEffect("苏青", CharacterEffect.Kind.DECISION, "行程",
                CharacterEffect.State.ESTABLISHED, value, body, "叙述", prior));
    }

    @Test
    void editedPrefixWithoutOriginalPremisesCannotAuthorizeCachedPlan() {
        open("费用争议");
        decide("明日出发", null);
        var byEvent = plan(3, "参与仲裁", "E1");
        var byDecision = plan(3, "购买车票", "P1");
        assertFalse(prepare(byEvent, null).isBlocked());
        assertFalse(prepare(byDecision, null).isBlocked());
        history.clear();
        append("大雨。", null);
        append("放晴。", null);
        restart();
        assertFalse(view().hasHistoryCorruption());
        assertAll(() -> assertTrue(prepare(byEvent, null).isBlocked(), "旧事件消失"),
                () -> assertTrue(prepare(byDecision, null).isBlocked(), "旧决定消失"));
    }

    @Test
    void unscheduledPaymentInMiddleOfBacklogCanBeIdentifiedFromSummaryPrompt() {
        List<String> ids = new ArrayList<>();
        for (int i = 1; i <= 15; i++) {
            String id = open("第" + i + "号申请");
            ids.add(id);
            settle(id, "缴付第" + i + "笔费用");
        }
        restart();
        String cost = "缴付第8笔费用";
        String ref = ids.get(7) + ":" + cost;
        assertFalse(catalog().ids().containsValue(ref));
        String body = "苏青已" + cost + "。";
        var service = new ChapterSummaryService((module, call) -> {
            // 摘要响应只使用实际提示里同一项的编号，不直接注入事件身份。
            var match = Pattern.compile("(?m)^(E[0-9]+) CLOSED 第8号申请\\R(C[0-9]+) 待承接\\h+" + cost)
                    .matcher(call.getUserPrompt());
            assertTrue(match.find(), "未计划的后果已在正文兑现，摘要目录却没有对应编号");
            return JSON.toJSONString(Map.of("summary", body, "eventCandidates", List.of(
                    Map.of("kind", "CONSUME", "ref", match.group(1), "consumeRef", match.group(2),
                            "quote", body, "attribution", "EXPLICIT_NARRATION"))));
        });
        var config = new StoryProperties();
        config.setNarrative(props);
        service.setStoryProperties(config);
        var item = ChapterPlanItemEntity.builder().chapterNo(31).title("来件").build();
        var ms = new ChapterManuscript(31, item.getTitle(), body);
        var summary = service.summarize(new StoryVO(), item, body, 31, null, List.of(), history);
        summary.setManuscriptHash(ms.hash());
        assertEquals(12, summary.getEventReferenceTable().size());
        var before = view();
        var bound = EventEvidenceBinder.bind(history, before, summary, ms);
        summary.setNarrativeFrame(NarrativeFrameBuilder.build(before, summary, ms,
                bound.definitions(), bound.changes(), List.of(), props.getPolicyVersion()));
        history.add(summary);
        assertEquals(before.unconsumedConsequences().stream().filter(c -> !ref.equals(c)).toList(),
                view().unconsumedConsequences());
    }

    @Test
    void growingBacklogKeepsHistoryButBoundsProjectionsAndDetectsMissingFrame() {
        for (int i = 1; i <= 150; i++) {
            String question = "第" + i + "号申请";
            String quote = "苏青决定复核" + question;
            append(quote + "。", new CharacterEffect("苏青", CharacterEffect.Kind.DECISION, question,
                    CharacterEffect.State.ESTABLISHED, "复核" + question, quote, "叙述", null),
                    new EventCandidate(null, OPEN, question, quote, "EXPLICIT_NARRATION",
                            null, null, null, null, null, null, null));
            var event = history.get(history.size() - 1).getNarrativeFrame().newDefinitions().get(0);
            assertEquals(StoryEvent.Origin.CHARACTER_CHOICE, event.origin());
            settle(event.eventId(), "缴付第" + i + "笔费用");
            if (i != 15 && i != 75 && i != 150) continue;
            restart();
            int next = history.size() + 1;
            var pending = view().unconsumedConsequences();
            assertEquals(i, pending.size());
            assertEquals(i, CharacterStateProjector.project(history, next).facts().size());
            var memory = CharacterStateProjector.render(history, next, List.of("苏青"));
            assertFalse(memory.isBlank());
            assertTrue(memory.length() <= CharacterStateProjector.DEFAULT_MAX_CHARS);
            var premises = PlanPremises.from(history, next, props);
            assertEquals(9, premises.choices().size());
            assertEquals(12, catalog().ids().size());
            String tail = pending.get(i - 1);
            var preferred = PlanPremises.from(history, next, props, List.of(tail));
            assertEquals(tail, preferred.choices().get("C1").targetId());
            var item = ChapterPlanItemEntity.builder().chapterNo(next).premiseRefs(List.of("C1")).build();
            preferred.bind(stage, item);
            assertTrue(EventEvidenceBinder.catalog(history, next, item).ids().containsValue(tail));
            System.out.printf("stress chapters=%d historyBytes=%d memoryChars=%d premiseChars=%d catalogChars=%d%n",
                    next - 1, JSON.toJSONBytes(history).length, memory.length(), premises.prompt().length(), catalog().text().length());
        }
        var expected = view();
        var selected = plan(301, "缴付第1笔费用", "C1");
        assertNotNull(prepare(selected, null).eventStagnationNotice());
        var missing = history.remove(149);
        var broken = NarrativeReplay.through(history, 300);
        assertEquals(149, broken.recoverableThroughChapter());
        assertTrue(EventEvidenceBinder.catalog(history, 301, null).ids().isEmpty());
        assertNull(prepare(selected, null).eventStagnationNotice(), "断链后不可沿用缓存计划的后果提醒");
        history.add(149, missing);
        restart();
        assertEquals(expected, view());
    }

    @Test
    void reaffirmedDecisionDoesNotInvalidatePlanAndOlderBindingsRemainReadable() {
        decide("明日出发", null);
        var original = plan(3, "购买车票", "P1");
        var factId = history.get(0).getCharacterEffects().get(0).factId();
        decide("明日出发", factId);
        restart();
        assertFalse(prepare(original, null).isBlocked());
        var legacy = JSON.parseObject("""
                {"kind":"REQUIRES_STATE","targetId":"%s","expectedState":"ESTABLISHED","scope":"CHAPTER"}
                """.formatted(factId), PlanBinding.Dependency.class);
        assertNull(legacy.expectedValue());
        assertEquals(factId, legacy.targetId());
    }

    @Test
    void changedDecisionWithSameFactIdAndStateRequiresNewPlan() {
        decide("明日出发", null);
        var original = plan(3, "购买车票", "P1");
        var factId = history.get(0).getCharacterEffects().get(0).factId();
        decide("留在原地", factId);
        restart();
        assertEquals(factId, history.get(1).getCharacterEffects().get(0).factId());
        assertTrue(prepare(original, null).isBlocked());
        var result = prepare(original, (old, report, guidance) -> plan(3, "续订客房", "P1"));
        assertEquals(EffectivePlanService.ResolutionStatus.REPLANNED_L2, result.status(), result.blockReason());
        assertFalse(prepare(result.effectiveItem(), null).isBlocked());
    }
}
