package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef;
import cn.novel.yonren.domain.novel.model.valobj.narrative.FactChange;
import cn.novel.yonren.domain.novel.model.valobj.narrative.FactEventLink;
import cn.novel.yonren.domain.novel.model.valobj.narrative.NarrativeFrame;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import com.alibaba.fastjson2.JSON;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PR 4 回归测试：
 * 覆盖 SET/END/SUSPEND、断点不复活旧值、晚到独立新证据恢复、失败草案不清空历史、
 * 对白/主观语境拦截、同章多变化顺序确认、直接依赖失效隔离、v1/v2 双向序列化与未知版本拒绝。
 */
class FactTransitionPolicyTest {

    @Test
    void setEndSuspendAndLateIndependentObservationWorkWithoutRevivingStaleValues() {
        // 第1章：确立铜钥匙持有与可用性
        ChapterManuscript ms1 = new ChapterManuscript(1, "立账", "林默亲手将铜钥匙收入贴身内袋，钥匙齿口完好。");
        var res1 = FactTransitionPolicy.evaluate(NarrativeReplay.through(List.of(), 0), ms1, List.of(
                FactTransitionPolicy.CandidateChange.observation(
                        "铜钥匙", FactChange.Attribute.HOLDING, FactChange.Operation.SET,
                        "林默持有", "林默", "林默亲手将铜钥匙收入贴身内袋"),
                FactTransitionPolicy.CandidateChange.observation(
                        "铜钥匙", FactChange.Attribute.AVAILABILITY, FactChange.Operation.SET,
                        "完好可用", null, "钥匙齿口完好")
        ));
        assertEquals(2, res1.admitted().size());
        assertTrue(res1.pending().isEmpty());

        ChapterSummaryEntity s1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ms1.hash()).build();
        NarrativeFrame f1 = NarrativeFrameBuilder.buildWithFacts(
                NarrativeReplay.through(List.of(), 0), s1, ms1, List.of(), List.of(), List.of(),
                res1.admitted(), List.of(), "narrative-v1");
        s1.setNarrativeFrame(f1);
        assertEquals(NarrativeFrame.SCHEMA_VERSION_V2, f1.schemaVersion());

        var view1 = NarrativeReplay.through(List.of(s1), 1);
        assertEquals("林默持有", view1.factOf("铜钥匙", FactChange.Attribute.HOLDING).value());
        assertEquals("完好可用", view1.factOf("铜钥匙", FactChange.Attribute.AVAILABILITY).value());

        // 第2章：明确终止持有（END），但可用性未被修改仍保持完好；同时草案推演失败绝不清空第1章历史
        ChapterManuscript draftMs = new ChapterManuscript(2, "草案", "林默把铜钥匙扔进了深潭，钥匙彻底遗失。");
        var draftResult = FactTransitionPolicy.evaluateDraft(view1, draftMs, List.of(
                FactTransitionPolicy.CandidateChange.observation(
                        "铜钥匙", FactChange.Attribute.HOLDING, FactChange.Operation.END,
                        null, null, "林默把铜钥匙扔进了深潭")
        ));
        assertTrue(draftResult.draftOnly());
        assertTrue(draftResult.admitted().isEmpty(), "草案模式不得产出正式写入变更");
        assertEquals(NarrativeReplay.FactStatus.ENDED,
                draftResult.previewProjection().get(new NarrativeReplay.FactPropertyKey("铜钥匙", FactChange.Attribute.HOLDING)).status());
        // 原已提交视图 view1 丝毫未受草案影响
        assertEquals(NarrativeReplay.FactStatus.CONFIRMED, view1.factOf("铜钥匙", FactChange.Attribute.HOLDING).status());

        // 正式第2章：END 终止持有
        ChapterManuscript ms2 = new ChapterManuscript(2, "失钥", "夜雨中铜钥匙从林默破损的袋口滑落暗渠。");
        var res2 = FactTransitionPolicy.evaluate(view1, ms2, List.of(
                FactTransitionPolicy.CandidateChange.observation(
                        "铜钥匙", FactChange.Attribute.HOLDING, FactChange.Operation.END,
                        null, null, "夜雨中铜钥匙从林默破损的袋口滑落暗渠")
        ));
        ChapterSummaryEntity s2 = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(ms2.hash()).build();
        s2.setNarrativeFrame(NarrativeFrameBuilder.buildWithFacts(
                view1, s2, ms2, List.of(), List.of(), List.of(), res2.admitted(), List.of(), "narrative-v1"));

        var view2 = NarrativeReplay.through(List.of(s1, s2), 2);
        var holding2 = view2.factOf("铜钥匙", FactChange.Attribute.HOLDING);
        assertEquals(NarrativeReplay.FactStatus.ENDED, holding2.status(), "END 后绝不能向前查找复活第1章旧值");
        assertNull(holding2.value());
        assertEquals("完好可用", view2.factOf("铜钥匙", FactChange.Attribute.AVAILABILITY).value(), "无关属性继续保持有效");

        // 第3章：断点之后由独立新观察确立新持有，仅从第3章往后生效，绝不回填第2章
        ChapterManuscript ms3 = new ChapterManuscript(3, "拾钥", "周贵在暗渠闸口捞起铜钥匙并锁进公房柜。");
        var res3 = FactTransitionPolicy.evaluate(view2, ms3, List.of(
                FactTransitionPolicy.CandidateChange.observation(
                        "铜钥匙", FactChange.Attribute.HOLDING, FactChange.Operation.SET,
                        "周贵暂管", "周贵", "周贵在暗渠闸口捞起铜钥匙并锁进公房柜")
        ));
        ChapterSummaryEntity s3 = ChapterSummaryEntity.builder().chapterNo(3).manuscriptHash(ms3.hash()).build();
        s3.setNarrativeFrame(NarrativeFrameBuilder.buildWithFacts(
                view2, s3, ms3, List.of(), List.of(), List.of(), res3.admitted(), List.of(), "narrative-v1"));

        var view3 = NarrativeReplay.through(List.of(s1, s2, s3), 3);
        assertEquals(NarrativeReplay.FactStatus.CONFIRMED, view3.factOf("铜钥匙", FactChange.Attribute.HOLDING).status());
        assertEquals("周贵暂管", view3.factOf("铜钥匙", FactChange.Attribute.HOLDING).value());
        assertEquals(3, view3.factOf("铜钥匙", FactChange.Attribute.HOLDING).chapterNo());
        // 回查第2章截点仍保持 ENDED，不被第3章晚到证据回填历史
        assertEquals(NarrativeReplay.FactStatus.ENDED,
                NarrativeReplay.through(List.of(s1, s2, s3), 2).factOf("铜钥匙", FactChange.Attribute.HOLDING).status());
    }

    @Test
    void dialogueSubjectiveAndUnconfirmedIntraChapterOrderAreQuarantinedToPending() {
        ChapterManuscript ms = new ChapterManuscript(1, "传闻",
                "周贵说道：“我已经把旧印交给林默了。”众人听说铁盒被搬去了北仓。林默打算明天把铜牌交出。"
                        + "林默先后将木牌放在桌上，又将木牌收进袖中。");
        var res = FactTransitionPolicy.evaluate(NarrativeReplay.through(List.of(), 0), ms, List.of(
                FactTransitionPolicy.CandidateChange.observation("旧印", FactChange.Attribute.HOLDING,
                        FactChange.Operation.SET, "林默持有", "林默", "我已经把旧印交给林默了。"),
                FactTransitionPolicy.CandidateChange.observation("铁盒", FactChange.Attribute.LOCATION,
                        FactChange.Operation.SET, "北仓", null, "铁盒被搬去了北仓"),
                FactTransitionPolicy.CandidateChange.observation("铜牌", FactChange.Attribute.HOLDING,
                        FactChange.Operation.END, null, null, "把铜牌交出"),
                // 同章两处木牌位置变化，orderConfirmed=false -> 转待核
                new FactTransitionPolicy.CandidateChange("木牌", null, FactChange.Attribute.LOCATION,
                        FactChange.Operation.SET, "桌上", null, "将木牌放在桌上", "EXPLICIT_NARRATION",
                        List.of(), false, false, null),
                new FactTransitionPolicy.CandidateChange("木牌", null, FactChange.Attribute.LOCATION,
                        FactChange.Operation.SET, "袖中", null, "将木牌收进袖中", "EXPLICIT_NARRATION",
                        List.of(), false, false, null)
        ));

        assertTrue(res.admitted().isEmpty(), "对白、转述、计划与顺序不明的同章多变均不得直接写入客观事实");
        assertEquals(5, res.pending().size());
        assertTrue(res.pending().stream().anyMatch(p -> "DIALOGUE_ONLY".equals(p.code())));
        assertTrue(res.pending().stream().anyMatch(p -> "SUBJECTIVE_OR_HYPOTHETICAL_CONTEXT".equals(p.code())));
        assertTrue(res.pending().stream().anyMatch(p -> "AMBIGUOUS_INTRA_CHAPTER_ORDER".equals(p.code())));
    }

    @Test
    void revokedDependencySuspendsOnlyDependentPropertyAndEventWithoutAffectingUnrelatedState() {
        // 第1章建立主链（收据）与无关链（印章）及两个独立事件
        ChapterManuscript ms1 = new ChapterManuscript(1, "立据",
                "林默签发了北仓收据并盖上青铜印章。北仓验货正式立案。南院修墙同步动工。");
        var res1 = FactTransitionPolicy.evaluate(NarrativeReplay.through(List.of(), 0), ms1, List.of(
                FactTransitionPolicy.CandidateChange.observation("北仓收据", FactChange.Attribute.HOLDING,
                        FactChange.Operation.SET, "林默持有", "林默", "林默签发了北仓收据"),
                FactTransitionPolicy.CandidateChange.observation("青铜印章", FactChange.Attribute.AVAILABILITY,
                        FactChange.Operation.SET, "完好", null, "盖上青铜印章")
        ));
        String receiptVer1 = res1.admitted().get(0).versionId();

        ChapterSummaryEntity s1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ms1.hash()).build();
        NarrativeFrame f1 = NarrativeFrameBuilder.buildWithFacts(
                NarrativeReplay.through(List.of(), 0), s1, ms1,
                List.of(
                        new StoryEvent("evt-north", "MAIN", List.of("林默"), "北仓验货", "账目",
                                List.of("RESOLVED"), StoryEvent.Origin.CHARACTER_CHOICE, List.of(), List.of()),
                        new StoryEvent("evt-south", "SIDE", List.of("周贵"), "南院修墙", "工期",
                                List.of("RESOLVED"), StoryEvent.Origin.CHARACTER_CHOICE, List.of(), List.of())),
                List.of(
                        new EventChange(null, "evt-north", EventChange.Kind.OPEN, null, 1,
                                List.of(new EvidenceRef(1, ms1.hash(), EvidenceRef.SourceType.MANUSCRIPT,
                                        "e1", 18, 26, "北仓验货正式立案", "EXPLICIT_NARRATION", null)),
                                null, null, null, null, null, null, null),
                        new EventChange(null, "evt-south", EventChange.Kind.OPEN, null, 1,
                                List.of(new EvidenceRef(1, ms1.hash(), EvidenceRef.SourceType.MANUSCRIPT,
                                        "e2", 27, 35, "南院修墙同步动工", "EXPLICIT_NARRATION", null)),
                                null, null, null, null, null, null, null)),
                List.of(), res1.admitted(),
                List.of(new FactEventLink("evt-north", null, receiptVer1, "北仓收据", FactChange.Attribute.HOLDING)),
                "narrative-v1");
        s1.setNarrativeFrame(f1);

        var view1 = NarrativeReplay.through(List.of(s1), 1);
        // 第2章：收据依赖第1章版本发生转移（即使假设后面第1章被撤销/断点，第2章也不能沿用同值旧记录）
        ChapterManuscript ms2 = new ChapterManuscript(2, "封存", "林默凭北仓收据封存了库房。");
        var res2 = FactTransitionPolicy.evaluate(view1, ms2, List.of(
                new FactTransitionPolicy.CandidateChange("北仓库房", null, FactChange.Attribute.AVAILABILITY,
                        FactChange.Operation.SET, "已封存", "林默", "林默凭北仓收据封存了库房",
                        "EXPLICIT_NARRATION", List.of(receiptVer1), false, true, null)
        ));
        ChapterSummaryEntity s2 = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(ms2.hash()).build();
        s2.setNarrativeFrame(NarrativeFrameBuilder.buildWithFacts(
                view1, s2, ms2, List.of(), List.of(), List.of(), res2.admitted(), List.of(), "narrative-v1"));

        var normalView2 = NarrativeReplay.through(List.of(s1, s2), 2);
        assertEquals("已封存", normalView2.factOf("北仓库房", FactChange.Attribute.AVAILABILITY).value());
        assertTrue(normalView2.isEventTrusted("evt-north"));
        assertTrue(normalView2.isEventTrusted("evt-south"));

        // 模拟第1章北仓收据被撤回（只保留青铜印章，撤除 receiptVer1），重放两章
        List<FactChange> revokedF1Facts = f1.factChanges().stream()
                .filter(fc -> !"北仓收据".equals(fc.objectKey())).toList();
        NarrativeFrame f1Revoked = NarrativeFrameBuilder.buildWithFacts(
                NarrativeReplay.through(List.of(), 0), s1, ms1, f1.newDefinitions(), f1.changes(),
                List.of(), revokedF1Facts, f1.factEventLinks(), "narrative-v1");
        ChapterSummaryEntity s1Revoked = ChapterSummaryEntity.builder()
                .chapterNo(1).manuscriptHash(ms1.hash()).narrativeFrame(f1Revoked).build();
        var view1Revoked = NarrativeReplay.through(List.of(s1Revoked), 1);
        // 第2章链到新前帧但仍依赖旧 receiptVer1
        ChapterSummaryEntity s2Replayed = ChapterSummaryEntity.builder().chapterNo(2).manuscriptHash(ms2.hash())
                .narrativeFrame(NarrativeFrameBuilder.buildWithFacts(
                        view1Revoked, s2, ms2, List.of(), List.of(), List.of(), res2.admitted(), List.of(), "narrative-v1"))
                .build();

        var isolatedView2 = NarrativeReplay.through(List.of(s1Revoked, s2Replayed), 2);
        assertEquals(NarrativeReplay.FactStatus.SUSPENDED,
                isolatedView2.factOf("北仓库房", FactChange.Attribute.AVAILABILITY).status(),
                "上游收据版本撤销后，直接依赖它的库房封存状态必须挂起，绝不放行");
        assertFalse(isolatedView2.isEventTrusted("evt-north"), "关联事件 evt-north 应被隔离为不可信");
        assertTrue(isolatedView2.isEventTrusted("evt-south"), "无关事件 evt-south 必须继续正常推进");
        assertEquals("完好", isolatedView2.factOf("青铜印章", FactChange.Attribute.AVAILABILITY).value(),
                "无关物品属性必须不受影响");
    }

    @Test
    void v2FrameRoundTripsInJacksonAndFastjson2AndUnknownSchemaVersionIsRejected() throws Exception {
        ChapterManuscript ms1 = new ChapterManuscript(1, "试金", "林默收下古镜。");
        var res = FactTransitionPolicy.evaluate(NarrativeReplay.through(List.of(), 0), ms1, List.of(
                FactTransitionPolicy.CandidateChange.observation("古镜", FactChange.Attribute.HOLDING,
                        FactChange.Operation.SET, "林默持有", "林默", "林默收下古镜")
        ));
        ChapterSummaryEntity s1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(ms1.hash()).build();
        NarrativeFrame v2 = NarrativeFrameBuilder.buildWithFacts(
                NarrativeReplay.through(List.of(), 0), s1, ms1, List.of(), List.of(), List.of(),
                res.admitted(), List.of(new FactEventLink("evt-1", "chg-1", res.admitted().get(0).versionId(),
                        "古镜", FactChange.Attribute.HOLDING)), "narrative-v2");
        s1.setNarrativeFrame(v2);

        // Fastjson2 & Jackson 往返完全一致
        ChapterSummaryEntity fjParsed = JSON.parseObject(JSON.toJSONString(s1), ChapterSummaryEntity.class);
        assertEquals(v2, fjParsed.getNarrativeFrame());
        JsonMapper mapper = JsonMapper.builder().build();
        ChapterSummaryEntity jkParsed = mapper.readValue(mapper.writeValueAsString(s1), ChapterSummaryEntity.class);
        assertEquals(v2, jkParsed.getNarrativeFrame());

        // 未知未来版本（如 schemaVersion=99）严禁按空变化跳过，必须标记历史损坏并给出升级提示
        NarrativeFrame futureFrame = new NarrativeFrame(99, 1, ms1.hash(), NarrativeFrame.GENESIS_HASH,
                "future-hash", null, "narrative-v99", List.of(), List.of(), List.of(), "CONTINUE", null, null);
        ChapterSummaryEntity futureSummary = ChapterSummaryEntity.builder()
                .chapterNo(1).manuscriptHash(ms1.hash()).narrativeFrame(futureFrame).build();
        var futureView = NarrativeReplay.through(List.of(futureSummary), 1);
        assertTrue(futureView.hasHistoryCorruption(), "未知帧版本必须拒绝继续并标记历史损坏");
        assertTrue(futureView.pendingVerifications().stream().anyMatch(m -> m.contains("v99") && m.contains("升级")));
    }
}
