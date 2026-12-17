package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 阶段退出条件核验测试：证据机械校验（子串命中）、编造判未达成、条数不齐/异常 fail-soft
 */
class StageExitReviewServiceTest {

    private LlmGateway llmGateway;
    private StageExitReviewService service;

    @BeforeEach
    void setUp() {
        llmGateway = mock(LlmGateway.class);
        service = new StageExitReviewService(llmGateway);
    }

    @Test
    void review_acceptsVerifiableEvidenceAndAlignsConditions() {
        StageBlueprintEntity stage = stage();
        stubModel("{\"results\":["
                + "{\"condition\":\"主角突破至炼气九层\",\"met\":true,\"chapterNo\":5,"
                + "\"evidence\":\"丹田气旋一涨，炼气九层的门槛被他一脚跨过\"},"
                + "{\"condition\":\"幽冥谷与外门公开敌对\",\"met\":true,\"chapterNo\":9,"
                + "\"evidence\":\"幽冥谷\"}]}");

        List<StageBlueprintEntity.ExitConditionResult> results =
                service.review(module(), stage, summaries(), null);

        assertEquals(2, results.size());
        // 条件原文机械回填（不信任模型回显）
        assertEquals("主角突破至炼气九层", results.get(0).getCondition());
        assertTrue(results.get(0).getMet());
        assertEquals(5, results.get(0).getChapterNo());
        // 证据可来自账本状态串（幽冥谷：公开敌对）
        assertTrue(results.get(1).getMet());
        assertEquals("幽冥谷", results.get(1).getEvidence());
    }

    @Test
    void review_fabricatedEvidenceJudgedUnmet() {
        StageBlueprintEntity stage = stage();
        stubModel("{\"results\":["
                + "{\"condition\":\"主角突破至炼气九层\",\"met\":true,\"chapterNo\":5,"
                + "\"evidence\":\"这句话在摘要里根本不存在\"},"
                + "{\"condition\":\"幽冥谷与外门公开敌对\",\"met\":true,\"chapterNo\":9,"
                + "\"evidence\":\"幽冥谷\"}]}");

        List<StageBlueprintEntity.ExitConditionResult> results =
                service.review(module(), stage, summaries(), null);

        // 宁严勿松：引用非该章记忆原文 → 按未达成处理，证据置空
        assertFalse(results.get(0).getMet());
        assertNull(results.get(0).getEvidence());
        assertTrue(results.get(0).getNote().contains("证据校验失败"));
        assertTrue(results.get(1).getMet());
    }

    @Test
    void review_chapterNoOutOfRangeJudgedUnmet() {
        StageBlueprintEntity stage = stage();
        stubModel("{\"results\":["
                + "{\"condition\":\"主角突破至炼气九层\",\"met\":true,\"chapterNo\":99,"
                + "\"evidence\":\"丹田气旋一涨\"},"
                + "{\"condition\":\"幽冥谷与外门公开敌对\",\"met\":true,\"chapterNo\":9,"
                + "\"evidence\":\"幽冥谷\"}]}");

        List<StageBlueprintEntity.ExitConditionResult> results =
                service.review(module(), stage, summaries(), null);

        assertFalse(results.get(0).getMet());
        assertTrue(results.get(0).getNote().contains("越界"));
        assertTrue(results.get(1).getMet());
    }

    @Test
    void review_countMismatchReturnsNull() {
        StageBlueprintEntity stage = stage();
        stubModel("{\"results\":[{\"condition\":\"只回了一条\",\"met\":true,\"chapterNo\":9,\"evidence\":\"气旋\"}]}");

        assertNull(service.review(module(), stage, summaries(), null));
    }

    @Test
    void review_llmFailureReturnsNull() {
        StageBlueprintEntity stage = stage();
        when(llmGateway.complete(any(), any(LlmCall.class))).thenThrow(new RuntimeException("timeout"));

        assertNull(service.review(module(), stage, summaries(), null));
    }

    @Test
    void review_noConditionsReturnsNull() {
        StageBlueprintEntity stage = StageBlueprintEntity.builder()
                .stageNo(1).startChapter(1).endChapter(10).build();

        assertNull(service.review(module(), stage, summaries(), null));
    }

    @Test
    void review_promptCarriesConditionsAndChapterMemory() {
        StageBlueprintEntity stage = stage();
        stubModel("{\"results\":[{\"condition\":\"主角突破至炼气九层\",\"met\":false}]}");
        Map<String, String> sink = new HashMap<>();

        service.review(module(), stage, summaries(), sink);

        // prompt 经 sink 回流供复盘
        assertTrue(sink.containsKey("system"));
        assertTrue(sink.get("user").contains("1. 主角突破至炼气九层"));
        assertTrue(sink.get("user").contains("2. 幽冥谷与外门公开敌对"));
        assertTrue(sink.get("user").contains("宁严勿松"));
        // 可核验文本 = 摘要 + 账本状态串，与机械校验同源
        assertTrue(sink.get("user").contains("丹田气旋一涨，炼气九层的门槛被他一脚跨过"));
        assertTrue(sink.get("user").contains("（幽冥谷：公开敌对）"));
    }

    @Test
    void review_compoundConditionPartialProgressIsVisible() {
        // 原子化：复合条件拆成 2 个分句独立核验。只有 1 个落地 → 整条仍未达成，
        // 但"已达成 1/2 + 还差哪个分句"必须可见——原实现只给一句"未达成"，模型无从知道补什么
        StageBlueprintEntity stage = StageBlueprintEntity.builder()
                .stageNo(1).startChapter(1).endChapter(10)
                .exitConditions(List.of("文本中出现幽冥谷使者夜袭的描写，且幽冥谷与外门公开敌对"))
                .build();
        stubModel("{\"results\":["
                + "{\"met\":true,\"chapterNo\":9,\"evidence\":\"幽冥谷使者夜袭外门\"},"
                + "{\"met\":false,\"note\":\"正文未提及公开敌对\"}]}");

        List<StageBlueprintEntity.ExitConditionResult> results =
                service.review(module(), stage, summaries(), null);

        assertEquals(1, results.size());
        assertFalse(results.get(0).getMet(), "分句未全部达成时整条不算达成");
        assertEquals(1, results.get(0).getMetAtoms());
        assertEquals(2, results.get(0).getTotalAtoms());
        assertNull(results.get(0).getEvidence(), "整条未达成的条目不留引用");
        assertTrue(results.get(0).getNote().contains("1 个未达成"));
        assertTrue(results.get(0).getNote().contains("公开敌对"), "缺口须精确指到未达成的那个分句");
    }

    @Test
    void review_compoundConditionAllAtomsMet_countsAsMet() {
        StageBlueprintEntity stage = StageBlueprintEntity.builder()
                .stageNo(1).startChapter(1).endChapter(10)
                .exitConditions(List.of("文本中出现幽冥谷使者夜袭的描写，且幽冥谷与外门公开敌对"))
                .build();
        stubModel("{\"results\":["
                + "{\"met\":true,\"chapterNo\":9,\"evidence\":\"幽冥谷使者夜袭外门\"},"
                + "{\"met\":true,\"chapterNo\":9,\"evidence\":\"幽冥谷\"}]}");

        List<StageBlueprintEntity.ExitConditionResult> results =
                service.review(module(), stage, summaries(), null);

        assertTrue(results.get(0).getMet());
        assertEquals(2, results.get(0).getMetAtoms());
        assertEquals(2, results.get(0).getTotalAtoms());
        assertEquals(9, results.get(0).getChapterNo());
        assertNull(results.get(0).getNote());
    }

    @Test
    void review_promptNumbersAtomsAndAnnotatesParentCondition() {
        StageBlueprintEntity stage = StageBlueprintEntity.builder()
                .stageNo(1).startChapter(1).endChapter(10)
                .stageGoal("站稳外门")
                .exitConditions(List.of("主角突破至炼气九层", "出现夜袭描写，且公开敌对"))
                .build();
        stubModel("{\"results\":[{\"met\":false},{\"met\":false},{\"met\":false}]}");
        Map<String, String> sink = new HashMap<>();

        service.review(module(), stage, summaries(), sink);

        String prompt = sink.get("user");
        // 条数 = 原子数（1 + 2），单原子条件不带父条件注解
        assertTrue(prompt.contains("共 3 条"));
        assertTrue(prompt.contains("1. 主角突破至炼气九层"));
        assertTrue(prompt.contains("2. 出现夜袭描写　←　任务「出现夜袭描写，且公开敌对」的第 1/2 个分句"));
        assertTrue(prompt.contains("3. 公开敌对　←　任务「出现夜袭描写，且公开敌对」的第 2/2 个分句"));
        assertTrue(prompt.contains("逐分句独立判定"));
    }

    // ---- 口径收编（裸 indexOf → EvidenceMatch）后的边界测试 ----

    @Test
    void review_toleratesQuoteFormDifferenceInEvidence() {
        // 记忆原文用全角 “固定搭档已生效”，模型引用改用半角双引号 ——只差引号形态，事实同一
        StageBlueprintEntity stage = quotedStage();
        stubModel("{\"results\":["
                + "{\"condition\":\"无月与软软结为固定队伍搭档\",\"met\":true,\"chapterNo\":6,"
                + "\"evidence\":\"系统提示\\\"固定搭档已生效\\\"\"},"
                + unmet(1) + "," + unmet(2) + "]}");

        List<StageBlueprintEntity.ExitConditionResult> results =
                service.review(module(), stage, quotedSummaries(), null);

        assertTrue(results.get(0).getMet(), "引号形态差异不应让证据作废（半角双引号）");
    }

    @Test
    void review_toleratesAsciiSingleQuoteInEvidence() {
        // 模型改用半角单引号引用同一句 ——同属引号形态差异
        StageBlueprintEntity stage = quotedStage();
        stubModel("{\"results\":["
                + "{\"condition\":\"无月与软软结为固定队伍搭档\",\"met\":true,\"chapterNo\":6,"
                + "\"evidence\":\"系统提示'固定搭档已生效'\"},"
                + unmet(1) + "," + unmet(2) + "]}");

        List<StageBlueprintEntity.ExitConditionResult> results =
                service.review(module(), stage, quotedSummaries(), null);

        assertTrue(results.get(0).getMet(), "引号形态差异不应让证据作废（半角单引号）");
    }

    @Test
    void review_toleratesEllipsisJoinedSegmentsWithinSameChapter() {
        // 模型用省略号把同一章内相距较远的两段原文压缩成一条引用 ——各段都能在该章定位
        StageBlueprintEntity stage = quotedStage();
        stubModel("{\"results\":["
                + "{\"condition\":\"无月与软软结为固定队伍搭档\",\"met\":true,\"chapterNo\":6,"
                + "\"evidence\":\"角色癸上线与软软在犹豫三秒后几乎同时确认绑定成功……固定搭档已生效\"},"
                + unmet(1) + "," + unmet(2) + "]}");

        List<StageBlueprintEntity.ExitConditionResult> results =
                service.review(module(), stage, quotedSummaries(), null);

        assertTrue(results.get(0).getMet(), "同章内的省略号分段引用应放行");
    }

    @Test
    void review_crossChapterStitchedEvidenceStillUnmet() {
        // 两段都是**逐字真实**的原文（第一段在 ch6、第二段在 ch2），但用省略号拼成了一条。
        // 放宽的是「表述差异」，不是「事实有无」——跨章拼接必须仍然拒收：
        // 校验要求每一段都能在**你所填章号那一章**定位，第二段在 ch6 里找不到，故判未达成。
        StageBlueprintEntity stage = quotedStage();
        stubModel("{\"results\":["
                + "{\"condition\":\"无月与软软结为固定队伍搭档\",\"met\":true,\"chapterNo\":6,"
                + "\"evidence\":\"角色癸上线与软软在犹豫三秒后几乎同时确认绑定成功……两人组队进入地狱难度熔岩洞穴副本\"},"
                + unmet(1) + "," + unmet(2) + "]}");

        List<StageBlueprintEntity.ExitConditionResult> results =
                service.review(module(), stage, quotedSummaries(), null);

        assertFalse(results.get(0).getMet(), "跨章拼接的引文无法在任何单章内定位，必须判未达成");
        assertTrue(results.get(0).getNote().contains("证据校验失败"));
    }

    @Test
    void review_unmetEvidenceStillRejectedWhenNotInMemoryAtAll() {
        // 反编造门不放弃：完全不在记忆里的引用仍判未达成
        StageBlueprintEntity stage = quotedStage();
        stubModel("{\"results\":["
                + "{\"condition\":\"无月与软软结为固定队伍搭档\",\"met\":true,\"chapterNo\":6,"
                + "\"evidence\":\"这句话在两个章节的记忆里都根本不存在\"},"
                + unmet(1) + "," + unmet(2) + "]}");

        List<StageBlueprintEntity.ExitConditionResult> results =
                service.review(module(), stage, quotedSummaries(), null);

        assertFalse(results.get(0).getMet());
        assertNull(results.get(0).getEvidence());
    }

    @Test
    void review_unmetMultiPointConditionCarriesStructuralHint() {
        // 对比型条件的证据天然分散在多章，核验只受单章一段连续原文 ——未达成注记要点出这层原因
        StageBlueprintEntity stage = quotedStage();
        stubModel("{\"results\":["
                + unmet(0) + ","
                + unmet(1) + ","
                + "{\"condition\":\"角色壬线下清冷与线上撒娇的两种行为模式对比\",\"met\":true,\"chapterNo\":6,"
                + "\"evidence\":\"编造的对比证据\"}]}");

        List<StageBlueprintEntity.ExitConditionResult> results =
                service.review(module(), stage, quotedSummaries(), null);

        assertFalse(results.get(2).getMet());
        assertTrue(results.get(2).getNote().contains("疑似结构性缺口"),
                "多点取证型条件的未达成注记应带结构性提示，便于归因");
        assertTrue(results.get(2).getNote().contains("对比/并列型"));
    }

    @Test
    void review_singleSceneConditionHasNoStructuralHint() {
        // 单场景条件的未达成就是内容问题，不该被盖上"结构性缺口"的帽子
        StageBlueprintEntity stage = quotedStage();
        stubModel("{\"results\":["
                + "{\"condition\":\"无月与软软结为固定队伍搭档\",\"met\":true,\"chapterNo\":6,"
                + "\"evidence\":\"编造\"},"
                + unmet(1) + "," + unmet(2) + "]}");

        List<StageBlueprintEntity.ExitConditionResult> results =
                service.review(module(), stage, quotedSummaries(), null);

        assertFalse(results.get(0).getMet());
        assertFalse(results.get(0).getNote().contains("疑似结构性缺口"));
    }

    /** 未达成的模型输出条目（不带证据） */
    private String unmet(int index) {
        String[] conditions = {
                "无月与软软结为固定队伍搭档",
                "敲键盘节奏与冷门BGM带出未解释细节",
                "角色壬线下清冷与线上撒娇的两种行为模式对比"};
        return "{\"condition\":\"" + conditions[index] + "\",\"met\":false,\"note\":\"未达成\"}";
    }

    private StageBlueprintEntity quotedStage() {
        return StageBlueprintEntity.builder()
                .stageNo(1)
                .startChapter(1)
                .endChapter(6)
                .stageGoal("确立线上固定搭档关系")
                .exitConditions(List.of(
                        "无月与软软结为固定队伍搭档",
                        "敲键盘节奏与冷门BGM带出未解释细节",
                        "角色壬线下清冷与线上撒娇的两种行为模式对比"))
                .build();
    }

    /** 第 6 章原文含全角引号；第 2 章另有一段，用于验证"跨章拼接必须被拒" */
    private List<ChapterSummaryEntity> quotedSummaries() {
        return List.of(
                ChapterSummaryEntity.builder()
                        .chapterNo(2).title("第2章")
                        .summary("两人组队进入地狱难度熔岩洞穴副本，二人成功首通。")
                        .build(),
                ChapterSummaryEntity.builder()
                        .chapterNo(6).title("第6章")
                        .summary("中午十二点，角色癸上线与软软在犹豫三秒后几乎同时确认绑定成功，"
                                + "系统提示“固定搭档已生效”。")
                        .build());
    }

    // ---- 二阶段：正文复核----
    // 一阶段的核验文本是「摘要 + 三账本」，而摘要只记剧情主干、不记动作细节；
    // 于是会出现"正文写了、摘要没记、核验判未达成"的假阴性。复核用正文补这一层，但**门槛不变**。

    @Test
    void recheck_recoversUnmetConditionUsingChapterText() {
        StageBlueprintEntity stage = stage();
        // 一阶段：两条都判未达成（模型在两稿里都没找到证据）
        stubModel("{\"results\":["
                + "{\"condition\":\"主角突破至炼气九层\",\"met\":false,\"note\":\"记忆中未找到\"},"
                + "{\"condition\":\"幽冥谷与外门公开敌对\",\"met\":false,\"note\":\"记忆中未找到\"}]}");
        List<StageBlueprintEntity.ExitConditionResult> firstPass =
                service.review(module(), stage, summaries(), null);
        assertFalse(firstPass.get(0).getMet());

        // 二阶段：正文里有逐字原文 → 应改判达成；第二条正文里确实没有 → 维持未达成
        stubModel("{\"results\":["
                + "{\"condition\":\"主角突破至炼气九层\",\"met\":true,\"chapterNo\":5,"
                + "\"evidence\":\"炼气九层的门槛被他一脚跨过\"},"
                + "{\"condition\":\"幽冥谷与外门公开敌对\",\"met\":false,\"note\":\"正文也没有\"}]}");
        Map<Integer, String> chapterText = Map.of(
                5, "小陈夜探废矿，丹田气旋一涨，炼气九层的门槛被他一脚跨过。");

        List<StageBlueprintEntity.ExitConditionResult> out = service.recheckAgainstChapterText(
                module(), stage, firstPass, chapterText, null);

        assertTrue(out.get(0).getMet(), "正文里能找到逐字证据，应改判达成");
        assertTrue(out.get(0).getNote().contains("正文复核通过"), "改判理由要留痕，便于区分口径修正与质量改善");
        assertFalse(out.get(1).getMet(), "正文里确实没有的内容，维持未达成");
    }

    @Test
    void recheck_doesNotRelaxTheEvidenceBar() {
        // 模型声称在正文里找到，但引文其实不在正文 → 不得改判。
        // 复核放宽的是"去哪找证据"，不是"要不要证据"。
        StageBlueprintEntity stage = stage();
        stubModel("{\"results\":["
                + "{\"condition\":\"主角突破至炼气九层\",\"met\":false,\"note\":\"未找到\"},"
                + "{\"condition\":\"幽冥谷与外门公开敌对\",\"met\":false,\"note\":\"未找到\"}]}");
        List<StageBlueprintEntity.ExitConditionResult> firstPass =
                service.review(module(), stage, summaries(), null);

        stubModel("{\"results\":["
                + "{\"condition\":\"主角突破至炼气九层\",\"met\":true,\"chapterNo\":5,"
                + "\"evidence\":\"这句概括正文里根本没有\"},"
                + "{\"condition\":\"幽冥谷与外门公开敌对\",\"met\":false,\"note\":\"x\"}]}");

        List<StageBlueprintEntity.ExitConditionResult> out = service.recheckAgainstChapterText(
                module(), stage, firstPass, Map.of(5, "小陈夜探废矿。"), null);

        assertFalse(out.get(0).getMet(), "引文不在正文里 → 不得改判");
    }

    @Test
    void recheck_softFailsWithoutChapterText() {
        // 取不到任何正文（内存为空且磁盘回读失败）→ 保留一阶段结论，绝不误判为达成
        StageBlueprintEntity stage = stage();
        stubModel("{\"results\":["
                + "{\"condition\":\"主角突破至炼气九层\",\"met\":false,\"note\":\"未找到\"},"
                + "{\"condition\":\"幽冥谷与外门公开敌对\",\"met\":false,\"note\":\"未找到\"}]}");
        List<StageBlueprintEntity.ExitConditionResult> firstPass =
                service.review(module(), stage, summaries(), null);

        List<StageBlueprintEntity.ExitConditionResult> out = service.recheckAgainstChapterText(
                module(), stage, firstPass, Map.of(), null);

        assertFalse(out.get(0).getMet(), "无正文可核时保留一阶段结论");
    }

    @Test
    void recheck_isNoOpWhenNothingUnmet() {
        // 全部达成 → 不该发起任何复核调用（省一次 LLM 调用）
        StageBlueprintEntity stage = stage();
        stubModel("{\"results\":["
                + "{\"condition\":\"主角突破至炼气九层\",\"met\":true,\"chapterNo\":5,"
                + "\"evidence\":\"炼气九层的门槛被他一脚跨过\"},"
                + "{\"condition\":\"幽冥谷与外门公开敌对\",\"met\":true,\"chapterNo\":9,"
                + "\"evidence\":\"幽冥谷\"}]}");
        List<StageBlueprintEntity.ExitConditionResult> firstPass =
                service.review(module(), stage, summaries(), null);
        assertTrue(firstPass.get(0).getMet());

        org.mockito.Mockito.clearInvocations(llmGateway);
        List<StageBlueprintEntity.ExitConditionResult> out = service.recheckAgainstChapterText(
                module(), stage, firstPass, Map.of(5, "正文"), null);

        assertEquals(firstPass, out);
        org.mockito.Mockito.verify(llmGateway, org.mockito.Mockito.never()).complete(any(), any());
    }

    private StageBlueprintEntity stage() {
        return StageBlueprintEntity.builder()
                .stageNo(1)
                .startChapter(1)
                .endChapter(10)
                .stageGoal("主角站稳外门")
                .exitConditions(List.of("主角突破至炼气九层", "幽冥谷与外门公开敌对"))
                .build();
    }

    private List<ChapterSummaryEntity> summaries() {
        return List.of(
                ChapterSummaryEntity.builder()
                        .chapterNo(5).title("第5章")
                        .summary("小陈夜探废矿，丹田气旋一涨，炼气九层的门槛被他一脚跨过。")
                        .build(),
                ChapterSummaryEntity.builder()
                        .chapterNo(9).title("第9章")
                        .summary("幽冥谷使者夜袭外门。")
                        .characterStates(List.of(new ChapterSummaryEntity.StateEntry(
                                "幽冥谷", "公开敌对", "幽冥谷使者夜袭外门")))
                        .build());
    }

    private StoryVO.Module module() {
        return new StoryVO.Module();
    }

    @Test
    void recheck_capsOverlongStageProseWithinBudgetAndKeepsRelevantEvidence() {
        StageBlueprintEntity stage = stage();
        stubModel("{\"results\":["
                + "{\"condition\":\"主角突破至炼气九层\",\"met\":false,\"note\":\"未找到\"},"
                + "{\"condition\":\"幽冥谷与外门公开敌对\",\"met\":false,\"note\":\"未找到\"}]}");
        List<StageBlueprintEntity.ExitConditionResult> firstPass =
                service.review(module(), stage, summaries(), null);

        Map<Integer, String> hugeStage = new java.util.LinkedHashMap<>();
        String filler = "山风吹过青石台阶，杂役弟子们照常扫地挑水，日复一日地打理药园杂务。\n";
        for (int ch = 1; ch <= 9; ch++) {
            hugeStage.put(ch, filler.repeat(80));
        }
        hugeStage.put(10, filler.repeat(40)
                + "\n小陈盘膝坐于石台，丹田气旋骤然贯通，炼气九层的门槛被他一脚跨过。\n"
                + filler.repeat(20));

        stubModel("{\"results\":["
                + "{\"condition\":\"主角突破至炼气九层\",\"met\":true,\"chapterNo\":10,"
                + "\"evidence\":\"炼气九层的门槛被他一脚跨过\"},"
                + "{\"condition\":\"幽冥谷与外门公开敌对\",\"met\":false,\"note\":\"无\"}]}");
        Map<String, String> sink = new java.util.HashMap<>();
        List<StageBlueprintEntity.ExitConditionResult> out = service.recheckAgainstChapterText(
                module(), stage, firstPass, hugeStage, sink);

        assertTrue(out.get(0).getMet(), "片段召回保留了末章证据段落，应成功改判");
        assertTrue(sink.get("recheck-user").length() < 14_500,
                "复核 prompt 必须受预算裁剪，实际长度=" + sink.get("recheck-user").length());
        assertTrue(sink.get("recheck-user").contains("炼气九层的门槛被他一脚跨过"));
    }

    @Test
    void reviewPolymorphic_verifiesEvidenceAndDegradesFabricatedClaimsToUnknown() {
        var objective = new cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective(
                "stage-1", 1, 1, "是否拿到通行令并进入内门",
                List.of(),
                List.of(
                        new cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective.ConditionSpec(
                                "C1", "主角拿到通行令",
                                cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective.ConditionKind.REQUIRED_STATE,
                                cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective.ConditionSource.BLUEPRINT,
                                "STAGE", 1),
                        new cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective.ConditionSpec(
                                "C2", "长老同意破格录入",
                                cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective.ConditionKind.REQUIRED_STATE,
                                cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective.ConditionSource.BLUEPRINT,
                                "STAGE", 1),
                        new cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective.ConditionSpec(
                                "C3", "山门开启",
                                cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective.ConditionKind.REQUIRED_STATE,
                                cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective.ConditionSource.BLUEPRINT,
                                "STAGE", 1)
                ),
                List.of(), List.of(), null, List.of());

        Map<Integer, String> texts = Map.of(
                5, "小陈接过青铜通行令收进袖中。",
                6, "长老冷声拒绝了破格录入的请求。");
        stubModel("{\"results\":["
                + "{\"conditionId\":\"C1\",\"verdict\":\"MET\",\"chapterNo\":5,\"evidence\":\"小陈接过青铜通行令\"},"
                + "{\"conditionId\":\"C2\",\"verdict\":\"REFUTED\",\"counterChapterNo\":6,\"counterEvidence\":\"长老冷声拒绝了破格录入\"},"
                + "{\"conditionId\":\"C3\",\"verdict\":\"MET\",\"chapterNo\":5,\"evidence\":\"假编造的山门开启引文\"}"
                + "]}");

        var poly = service.reviewPolymorphic(module(), objective, summaries(), texts, null);

        assertFalse(poly.serviceUnavailable());
        assertEquals(cn.novel.yonren.domain.novel.model.valobj.narrative.ConditionVerdict.MET,
                poly.evaluations().get(0).verdict());
        assertTrue(poly.evaluations().get(0).evidenceRefs().get(0).hasValidSpan());
        assertEquals(cn.novel.yonren.domain.novel.model.valobj.narrative.ConditionVerdict.REFUTED,
                poly.evaluations().get(1).verdict());
        assertEquals(cn.novel.yonren.domain.novel.model.valobj.narrative.ConditionVerdict.UNKNOWN,
                poly.evaluations().get(2).verdict());
    }

    @Test
    void fromLegacyResults_mapsUnmetAsUnknownAndReviewVolumePopulatesResults() {
        var stageObj = cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective.fromLegacyStage(stage());
        var legacy = List.of(
                new StageBlueprintEntity.ExitConditionResult("主角突破至炼气九层", true, 5, "炼气九层的门槛", null, 1, 1),
                new StageBlueprintEntity.ExitConditionResult("幽冥谷与外门公开敌对", false, null, null, "未提及", 0, 1));

        var evals = StageExitReviewService.fromLegacyResults(stageObj, legacy, summaries());
        assertEquals(cn.novel.yonren.domain.novel.model.valobj.narrative.ConditionVerdict.MET, evals.get(0).verdict());
        assertEquals(cn.novel.yonren.domain.novel.model.valobj.narrative.ConditionVerdict.UNKNOWN, evals.get(1).verdict());

        var volume = cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity.builder()
                .volumeNo(1).startChapter(1).endChapter(10)
                .themeShift("外门立稳脚跟")
                .volumeExitConditions(List.of("站稳外门"))
                .build();
        stubModel("{\"results\":[{\"conditionId\":\"VC1\",\"verdict\":\"MET\",\"chapterNo\":5,\"evidence\":\"丹田气旋一涨\"}]}");
        var volOut = service.reviewVolumeExitConditions(module(), volume, summaries(), Map.of(), null);
        assertEquals(1, volOut.legacyResults().size());
        assertTrue(volOut.legacyResults().get(0).getMet());
    }

    @Test
    void fromLegacyResultsMatchesByTextWhenBlankConditionsExist_andPolymorphicMetExcludesCounterRefs() {
        StageBlueprintEntity withBlank = StageBlueprintEntity.builder()
                .stageNo(2).startChapter(1).endChapter(10)
                .exitConditions(java.util.Arrays.asList("", "幽冥谷与外门公开敌对"))
                .build();
        var obj = cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective.fromLegacyStage(withBlank);
        var legacy = List.of(
                new StageBlueprintEntity.ExitConditionResult("", false, null, null, "空", 0, 1),
                new StageBlueprintEntity.ExitConditionResult("幽冥谷与外门公开敌对", true, 9, "幽冥谷使者夜袭外门", null, 1, 1));
        var evals = StageExitReviewService.fromLegacyResults(obj, legacy, summaries());
        assertEquals(1, evals.size());
        assertEquals(cn.novel.yonren.domain.novel.model.valobj.narrative.ConditionVerdict.MET, evals.get(0).verdict(),
                "存在空白退出条件时应按条件原文匹配，不能下标错位");

        // 模型判 MET 但同时乱填 counterEvidence 时，验证后的 evidenceRefs 只应保留 SUPPORT
        Map<Integer, String> texts = Map.of(5, "小陈接过青铜通行令，外门并无异议。");
        stubModel("{\"results\":["
                + "{\"conditionId\":\"C1\",\"verdict\":\"MET\",\"chapterNo\":5,\"evidence\":\"小陈接过青铜通行令\","
                + "\"counterChapterNo\":5,\"counterEvidence\":\"外门并无异议\"}"
                + "]}");
        var poly = service.reviewPolymorphic(module(), obj, summaries(), texts, null);
        assertEquals(cn.novel.yonren.domain.novel.model.valobj.narrative.ConditionVerdict.MET,
                poly.evaluations().get(0).verdict());
        assertEquals(1, poly.evaluations().get(0).evidenceRefs().size());
        assertEquals("SUPPORT", poly.evaluations().get(0).evidenceRefs().get(0).scope());
    }

    @Test
    void reviewPolymorphic_retriesOnceOnCountMismatchAndToleratesBracketedIdsOrBareArray() {
        var objective = new cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective(
                "stage-1", 1, 1, "核心线索与隐藏决策是否落地",
                List.of(),
                List.of(
                        new cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective.ConditionSpec(
                                "C1", "主角拿到通行令",
                                cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective.ConditionKind.REQUIRED_STATE,
                                cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective.ConditionSource.BLUEPRINT,
                                "STAGE", 1),
                        new cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective.ConditionSpec(
                                "C2", "主角获得密令线索，且决定暂不公开该线索",
                                cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective.ConditionKind.REQUIRED_STATE,
                                cn.novel.yonren.domain.novel.model.valobj.narrative.StageObjective.ConditionSource.BLUEPRINT,
                                "STAGE", 1)
                ),
                List.of(), List.of(), null, List.of());

        Map<Integer, String> texts = Map.of(
                5, "小陈接过青铜通行令收进袖中。",
                10, "小陈在矿道壁上读到密令线索，随即决定暂不公开该线索。");
        // 第 1 次把复合条件 C2 合并成 2 条（期望 3 条）；第 2 次纠偏后返回裸数组且带 [C1]/[C2] 方括号
        when(llmGateway.complete(any(), any(LlmCall.class)))
                .thenReturn("{\"results\":["
                        + "{\"conditionId\":\"C1\",\"verdict\":\"MET\",\"chapterNo\":5,\"evidence\":\"小陈接过青铜通行令\"},"
                        + "{\"conditionId\":\"C2\",\"verdict\":\"MET\",\"chapterNo\":10,\"evidence\":\"读到密令线索\"}"
                        + "]}")
                .thenReturn("["
                        + "{\"conditionId\":\"[C1]\",\"verdict\":\"MET\",\"chapterNo\":5,\"evidence\":\"小陈接过青铜通行令\"},"
                        + "{\"conditionId\":\"[C2]\",\"verdict\":\"MET\",\"chapterNo\":10,\"evidence\":\"读到密令线索\"},"
                        + "{\"conditionId\":\"C2\",\"verdict\":\"MET\",\"chapterNo\":10,\"evidence\":\"决定暂不公开该线索\"}"
                        + "]");

        Map<String, String> sink = new HashMap<>();
        var poly = service.reviewPolymorphic(module(), objective, summaries(), texts, sink);

        assertFalse(poly.serviceUnavailable(), "格式纠偏重试成功后不应降级为不可用");
        assertEquals(cn.novel.yonren.domain.novel.model.valobj.narrative.ConditionVerdict.MET,
                poly.evaluations().get(0).verdict());
        assertEquals(cn.novel.yonren.domain.novel.model.valobj.narrative.ConditionVerdict.MET,
                poly.evaluations().get(1).verdict());
        assertEquals(2, poly.evaluations().get(1).totalAtoms());
        assertTrue(sink.get("poly-user").contains("条数必须严格等于 3"));
        assertTrue(sink.get("poly-user").contains("严禁合并相同 conditionId"));
        assertTrue(sink.get("poly-user").contains("【输出示例】"));

        // 两次都条数不齐时仍严格降级为 serviceUnavailable=true 且全 UNKNOWN
        when(llmGateway.complete(any(), any(LlmCall.class)))
                .thenReturn("{\"results\":[{\"conditionId\":\"C1\",\"verdict\":\"MET\",\"chapterNo\":5,\"evidence\":\"小陈接过青铜通行令\"}]}");
        var failed = service.reviewPolymorphic(module(), objective, summaries(), texts, null);
        assertTrue(failed.serviceUnavailable());
        assertTrue(failed.evaluations().stream()
                .allMatch(e -> e.verdict() == cn.novel.yonren.domain.novel.model.valobj.narrative.ConditionVerdict.UNKNOWN));
    }

    private void stubModel(String content) {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(content);
    }
}
