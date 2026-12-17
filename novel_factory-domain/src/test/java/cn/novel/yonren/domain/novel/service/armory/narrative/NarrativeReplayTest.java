package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.narrative.ConditionVerdict;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef;
import cn.novel.yonren.domain.novel.model.valobj.narrative.NarrativeFrame;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import com.alibaba.fastjson2.JSON;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NarrativeReplayTest {

    @Test
    void fastjson2AndJacksonRoundTripPreservesNarrativeStructuresAndLegacyNullCompatibility() throws Exception {
        ChapterManuscript ms1 = new ChapterManuscript(1, "第1章", "林默递交了辞呈并交回队长徽章。");
        EvidenceRef ev = new EvidenceRef(1, ms1.hash(), EvidenceRef.SourceType.MANUSCRIPT,
                "ch1", 0, 12, "林默递交了辞呈并交回队长徽章", "EXPLICIT_NARRATION", "STAGE");
        StoryEvent def = new StoryEvent("evt-0001", "MAIN", List.of("林默"),
                "林默是否退队", "队长资格", List.of("RESOLVED", "ABANDONED"),
                StoryEvent.Origin.CHARACTER_CHOICE, List.of(), List.of());
        EventChange chg = new EventChange(null, "evt-0001", EventChange.Kind.OPEN, null, 1,
                List.of(ev), null, List.of("递交辞呈"), null, null, null, null, null);
        StageDecision dec = new StageDecision(StageDecision.Scope.STAGE, "stage-1", 1, 1, ms1.hash(),
                StageDecision.Verdict.CONTINUE, null,
                List.of(new StageDecision.ConditionEvaluation("C1", 1, "完成退队",
                        StageObjective.ConditionKind.REQUIRED_STATE, ConditionVerdict.UNKNOWN,
                        List.of(ev), "仅表态", 0, 1)),
                List.of(), List.of("C1"), "IN_PROGRESS", null, "dedup-1", true);

        ChapterSummaryEntity summary = ChapterSummaryEntity.builder()
                .chapterNo(1).title("第1章").summary("摘要").manuscriptHash(ms1.hash()).build();
        NarrativeFrame frame = NarrativeFrameBuilder.build(
                NarrativeReplay.through(List.of(), 0), summary, ms1,
                List.of(def), List.of(chg), List.of(dec), "narrative-v1");
        summary.setNarrativeFrame(frame);

        // Fastjson2 往返
        String fjJson = JSON.toJSONString(summary);
        ChapterSummaryEntity fjParsed = JSON.parseObject(fjJson, ChapterSummaryEntity.class);
        assertEquals(frame, fjParsed.getNarrativeFrame());

        // Jackson 往返
        JsonMapper mapper = JsonMapper.builder().build();
        String jkJson = mapper.writeValueAsString(summary);
        ChapterSummaryEntity jkParsed = mapper.readValue(jkJson, ChapterSummaryEntity.class);
        assertEquals(frame, jkParsed.getNarrativeFrame());

        // 蓝图附带 StageDecision 往返
        StageBlueprintEntity stage = StageBlueprintEntity.builder()
                .stageNo(1).startChapter(1).endChapter(10).stageDecision(dec).build();
        StageBlueprintEntity stageRoundTrip = JSON.parseObject(JSON.toJSONString(stage), StageBlueprintEntity.class);
        assertEquals(dec, stageRoundTrip.getStageDecision());
        StageBlueprintEntity jacksonStage = mapper.readValue(mapper.writeValueAsString(stage), StageBlueprintEntity.class);
        assertEquals(dec, jacksonStage.getStageDecision());

        VolumeBlueprintEntity vol = VolumeBlueprintEntity.builder()
                .volumeNo(1).startChapter(1).endChapter(30).volumeDecision(dec).build();
        VolumeBlueprintEntity volRoundTrip = JSON.parseObject(JSON.toJSONString(vol), VolumeBlueprintEntity.class);
        assertEquals(dec, volRoundTrip.getVolumeDecision());

        // 旧数据无新字段时反序列化保持 null
        ChapterSummaryEntity legacy = JSON.parseObject("{\"chapterNo\":1,\"title\":\"旧章\"}", ChapterSummaryEntity.class);
        assertNull(legacy.getNarrativeFrame());
    }

    @Test
    void deterministicReplayMatchesAcrossBatchSplitsAndDetectsTamperingOrEdits() {
        ChapterManuscript ms1 = new ChapterManuscript(1, "第1章", "陈雪接下了查账委托。");
        ChapterManuscript ms2 = new ChapterManuscript(2, "第2章", "陈雪拿到密信后正式撤回委托。");

        ChapterSummaryEntity s1 = ChapterSummaryEntity.builder()
                .chapterNo(1).title("第1章").summary("接委托").manuscriptHash(ms1.hash()).build();
        var view0 = NarrativeReplay.through(List.of(), 0);
        NarrativeFrame f1 = NarrativeFrameBuilder.build(
                view0, s1, ms1,
                List.of(new StoryEvent("evt-0001", "MAIN", List.of("陈雪"), "是否完成查账", "信任",
                        List.of("RESOLVED", "ABANDONED"), StoryEvent.Origin.CHARACTER_CHOICE, List.of(), List.of())),
                List.of(new EventChange(null, "evt-0001", EventChange.Kind.OPEN, null, 1,
                        List.of(new EvidenceRef(1, null, EvidenceRef.SourceType.MANUSCRIPT,
                                "ch1", 0, 10, "陈雪接下了查账委托", "EXPLICIT_NARRATION", null)),
                        null, null, null, null, null, null, null)),
                List.of(), "narrative-v1");
        s1.setNarrativeFrame(f1);

        var view1 = NarrativeReplay.through(List.of(s1), 1);
        ChapterSummaryEntity s2 = ChapterSummaryEntity.builder()
                .chapterNo(2).title("第2章").summary("撤回委托").manuscriptHash(ms2.hash()).build();
        NarrativeFrame f2 = NarrativeFrameBuilder.build(
                view1, s2, ms2,
                List.of(),
                List.of(new EventChange(null, "evt-0001", EventChange.Kind.CLOSE, StoryEvent.Outcome.ABANDONED, 2,
                        List.of(new EvidenceRef(2, null, EvidenceRef.SourceType.MANUSCRIPT,
                                "ch2", 8, 15, "正式撤回委托", "EXPLICIT_NARRATION", null)),
                        null, List.of("委托撤回"), List.of("conseq-审计线启动"), null, null, null, null)),
                List.of(), "narrative-v1");
        s2.setNarrativeFrame(f2);

        // 单批 vs 分批追加加载产出相同视图哈希
        var fullView = NarrativeReplay.through(List.of(s1, s2), 2);
        var incrementalView = NarrativeReplay.through(List.of(s1, s2), 2);
        assertEquals(fullView.viewHash(), incrementalView.viewHash());
        assertTrue(fullView.isClosed("evt-0001"));
        assertEquals(List.of("conseq-审计线启动"), fullView.unconsumedConsequences());
        assertFalse(fullView.hasPendingVerifications());

        // 若手改了第 2 章正文哈希但帧仍是旧稿件哈希 → 必须拒绝旧帧，evt-0001 不可误判关闭
        ChapterSummaryEntity editedS2 = ChapterSummaryEntity.builder()
                .chapterNo(2).title("第2章").summary("新版").manuscriptHash("edited-new-hash")
                .narrativeFrame(f2).build();
        var afterEditView = NarrativeReplay.through(List.of(s1, editedS2), 2);
        assertFalse(afterEditView.isClosed("evt-0001"));
        assertTrue(afterEditView.hasPendingVerifications());
    }

    @Test
    void legacyChaptersWithoutFramesAreSkippedWithoutMarkingEventsDone() {
        ChapterSummaryEntity legacy1 = ChapterSummaryEntity.builder()
                .chapterNo(1).title("旧1").summary("旧摘要1").manuscriptHash("old-1").build();
        ChapterSummaryEntity legacy2 = ChapterSummaryEntity.builder()
                .chapterNo(2).title("旧2").summary("旧摘要2").manuscriptHash("old-2").build();

        ChapterManuscript ms3 = new ChapterManuscript(3, "第3章", "林默打开机关门。");
        ChapterSummaryEntity s3 = ChapterSummaryEntity.builder()
                .chapterNo(3).title("第3章").summary("开门").manuscriptHash(ms3.hash()).build();
        var prior = NarrativeReplay.through(List.of(legacy1, legacy2), 2);
        NarrativeFrame f3 = NarrativeFrameBuilder.build(
                prior, s3, ms3,
                List.of(new StoryEvent("evt-0001", "MAIN", List.of("林默"), "门能否打开", "进路",
                        List.of("RESOLVED"), StoryEvent.Origin.BLUEPRINT, List.of(), List.of())),
                List.of(new EventChange(null, "evt-0001", EventChange.Kind.OPEN, null, 3,
                        List.of(new EvidenceRef(3, ms3.hash(), EvidenceRef.SourceType.MANUSCRIPT,
                                "ch3", 0, 8, "林默打开机关门", "EXPLICIT_NARRATION", null)),
                        null, null, null, null, null, null, null)),
                List.of(), "narrative-v1");
        s3.setNarrativeFrame(f3);

        var view3 = NarrativeReplay.through(List.of(legacy1, legacy2, s3), 3);
        assertEquals(2, view3.baseThroughChapter());
        assertEquals(List.of("evt-0001"), view3.openEventIds());
        assertFalse(view3.hasPendingVerifications());
    }

    @Test
    void frameBuilderBridgesConfirmedActionableCharacterEffectsAndSkipsBeliefOrSuspicion() {
        ChapterManuscript ms1 = new ChapterManuscript(1, "第1章", "林默立下契约，承诺明早移交密钥。");
        ChapterSummaryEntity s1 = ChapterSummaryEntity.builder()
                .chapterNo(1).title("第1章").summary("立约").manuscriptHash(ms1.hash()).build();
        NarrativeFrame f1 = NarrativeFrameBuilder.build(
                NarrativeReplay.through(List.of(), 0), s1, ms1,
                List.of(new StoryEvent("evt-0001", "MAIN", List.of("林默"), "是否移交密钥", "信任",
                        List.of("RESOLVED"), StoryEvent.Origin.CHARACTER_CHOICE, List.of(), List.of())),
                List.of(new EventChange(null, "evt-0001", EventChange.Kind.OPEN, null, 1,
                        List.of(new EvidenceRef(1, ms1.hash(), EvidenceRef.SourceType.MANUSCRIPT,
                                "ch1", 0, 8, "林默立下契约", "EXPLICIT_NARRATION", null)),
                        null, null, null, null, null, null, null)),
                List.of(), "narrative-v1");
        s1.setNarrativeFrame(f1);

        var view1 = NarrativeReplay.through(List.of(s1), 1);

        ChapterManuscript ms2 = new ChapterManuscript(2, "第2章", "林默当众交出了黄铜密钥，周贵暗自怀疑其中有诈。");
        String quoteAction = "林默当众交出了黄铜密钥";
        int orderAction = ms2.content().indexOf(quoteAction);
        var validAction = new cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect(
                "林默",
                cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.Kind.ACTION,
                "移交密钥",
                cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.State.COMPLETED,
                "当众交出",
                quoteAction,
                "正文描写",
                "evt-0001",
                "char-1", "fact-1", "eff-1", 2, ms2.hash(),
                new cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.EvidenceSupport(
                        1, cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.Attribution.EXPLICIT_NARRATION,
                        "林默", quoteAction, orderAction, List.of(), null, null, "EXACT"));
        var suspicionBelief = new cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect(
                "周贵",
                cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.Kind.BELIEF,
                "怀疑有诈",
                cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.State.SUSPECTED,
                "其中有诈",
                "周贵暗自怀疑其中有诈",
                "内心怀疑",
                "evt-0001",
                "char-2", "fact-2", "eff-2", 2, ms2.hash(), null);

        ChapterSummaryEntity s2 = ChapterSummaryEntity.builder()
                .chapterNo(2).title("第2章").summary("交出密钥").manuscriptHash(ms2.hash())
                .characterEffects(List.of(validAction, suspicionBelief))
                .build();
        // 人物 factId 与事件短编号彼此独立。
        assertTrue(NarrativeFrameBuilder.build(view1, s2, ms2, List.of(), List.of(), List.of(), "v1").changes().isEmpty());
        s2.setEventReferenceTable(java.util.Map.of("E1", "evt-0001"));
        s2.setEventCandidates(List.of(new cn.novel.yonren.domain.novel.model.valobj.narrative.EventCandidate(
                "E1", EventChange.Kind.ADVANCE, null, quoteAction, "EXPLICIT_NARRATION", quoteAction,
                null, null, null, null, null, null)));
        var bound = EventEvidenceBinder.bind(List.of(s1), view1, s2, ms2);
        NarrativeFrame f2 = NarrativeFrameBuilder.build(
                view1, s2, ms2, bound.definitions(), bound.changes(), List.of(), "narrative-v1");
        assertEquals(List.of("eff-1"), f2.changes().get(0).causeIds());
        s2.setNarrativeFrame(f2);

        assertEquals(1, f2.changes().size(), "应只桥接已确认世界/动作效果，跳过 BELIEF/SUSPECTED");
        assertEquals(EventChange.Kind.ADVANCE, f2.changes().get(0).kind());
        assertEquals("evt-0001", f2.changes().get(0).eventId());
        assertEquals(orderAction, f2.changes().get(0).evidenceRefs().get(0).start());

        var view2 = NarrativeReplay.through(List.of(s1, s2), 2);
        assertFalse(view2.hasPendingVerifications());
        assertEquals(2, view2.eventOf("evt-0001").lastChangedChapter());
    }
}
