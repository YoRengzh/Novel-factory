package cn.novel.yonren.domain.novel.service.armory.revise;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterIssueEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.RevisionDecisionEntity;
import cn.novel.yonren.domain.novel.model.entity.StyleStatEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import com.alibaba.fastjson2.JSON;
import cn.novel.yonren.domain.novel.service.armory.memory.StyleStatService;
import cn.novel.yonren.domain.novel.service.armory.plan.ScenePlanPolicy;
import cn.novel.yonren.domain.novel.service.armory.prompt.WritingContractPolicy;
import cn.novel.yonren.domain.novel.model.valobj.plan.FactReference;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.types.enums.ModelScene;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 章节修订服务测试
 */
class ChapterReviseServiceTest {

    private LlmGateway llmGateway;
    private StyleStatService styleStatService;
    private ChapterReviseService service;

    @BeforeEach
    void setUp() {
        llmGateway = mock(LlmGateway.class);
        styleStatService = new StyleStatService();
        // 既有用例全部针对「整章重写」形态，关掉定向补丁让它们保持"恰好一次调用"的断言强度；
        // 定向补丁路径由下面的 patch* 用例单独覆盖（各自传入开启补丁的配置）
        service = new ChapterReviseService(llmGateway, styleStatService, reviseProperties(false));
    }

    private static StoryProperties reviseProperties(boolean patchEnabled) {
        StoryProperties properties = new StoryProperties();
        properties.getRevise().setPatchEnabled(patchEnabled);
        return properties;
    }

    /** 开启定向补丁的服务实例 */
    private ChapterReviseService patchService() {
        return new ChapterReviseService(llmGateway, styleStatService, reviseProperties(true));
    }

    @Test
    void collapsedManuscriptSkipsPatchAndReusesFrozenWriterContext() {
        service = patchService();
        String content = "小陈拔剑，事件A发生，事件B也发生。" + "他核对旧信日期，折好信纸放回匣中，决定翌日当面求证。".repeat(45);
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(JSON.toJSONString(
                new ChapterContentEntity(1, "测试章", content)));
        var context = new cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext(
                "【冻结人物卡】小陈不愿把信交给陌生人。\n【原始计划】事件A发生，事件B发生。",
                "【原写手规则】", new cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript(1, "测试章", "残稿"));
        var result = service.revise(storyVO(), planItem(), "残稿", List.of(blockingIssue()), null, null,
                emptyStyleStat(), 1, null, context);
        assertTrue(result.decision().isAccepted());
        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        assertTrue(captor.getValue().getLabel().startsWith("collapse-rewrite"));
        assertTrue(captor.getValue().getUserPrompt().contains("【冻结人物卡】"));
        assertTrue(captor.getValue().getUserPrompt().contains("不规定对白句数"));
        assertTrue(captor.getValue().getSystemPrompt().contains("审校修订员"));
    }

    @Test
    void collapsedRewriteBelowFloorCannotBeAccepted() {
        service = patchService();
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("{\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"小陈拔剑，事件A发生，事件B发生。\"}");
        var context = new cn.novel.yonren.domain.novel.model.valobj.revise.RewriteContext("完整写手计划", null,
                new cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript(1, "测试章", "残稿"));
        var result = service.revise(storyVO(), planItem(), "残稿", List.of(blockingIssue()), null, null,
                emptyStyleStat(), 1, null, context);
        assertFalse(result.decision().isAccepted());
        assertTrue(result.decision().getReason().contains("800"));
    }

    @Test
    void revise_acceptsWhenAllGatesPass() {
        String revisedJson = "{\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"小陈拔剑，事件A发生，事件B也发生，结尾呼应钩子。\"}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(revisedJson);

        ChapterReviseService.ReviseResult result = service.revise(
                storyVO(), planItem(), "原稿正文，小陈拔剑。",
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        assertTrue(result.decision().isAttempted());
        assertTrue(result.decision().isAccepted());
        assertNotNull(result.revisedContent());
        assertEquals("小陈拔剑，事件A发生，事件B也发生，结尾呼应钩子。", result.revisedContent().getContent());
    }

    @Test
    void revise_rejectsWhenTooShort() {
        String revisedJson = "{\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"短。\"}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(revisedJson);

        ChapterReviseService.ReviseResult result = service.revise(
                storyVO(), planItem(), "原稿正文比较长，包含很多内容。",
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        assertTrue(result.decision().isAttempted());
        assertFalse(result.decision().isAccepted());
        assertNull(result.revisedContent());
    }

    @Test
    void revise_toleratesSingleLexicalCoverageLoss_forExplainedFactCorrection() {
        // 保留旧容忍线以兼容有依据的事实修正，不把它测试成可任意删除真实事件。
        String revisedJson = "{\"completed\":true,\"reason\":\"冻结事实未赋予预知能力，删除错误的未来年份断言，保留查验日期的场景功能\","
                + "\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"小陈拔剑，事件A发生。翻到卷末那张未署日期的旧纸，他仍无法确定来历，只能将疑点记下，留待当面求证。\"}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(revisedJson);
        ChapterPlanItemEntity item = planItem();
        item.setKeyEvents(List.of("事件A", "小陈预知未来确切年份"));

        ChapterReviseService.ReviseResult result = service.revise(
                storyVO(), item, "原稿正文，小陈拔剑，事件A发生，小陈预知未来确切年份。",
                List.of(blockingIssue()), "可信冻结事实：小陈无预知能力", null, emptyStyleStat(), 1, null);

        assertTrue(result.decision().isAttempted());
        assertTrue(result.decision().isAccepted(), "最多1条词面变化保留兼容，实际事实修正仍须后续语义复核");
    }

    @Test
    void revise_rejectsWhenMultipleKeyEventsMissing() {
        String revisedJson = "{\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"小陈收剑入鞘，独自走向山门，夜里无话，梦里全是白天的影子，醒来时天已大亮，但事件C被删除了。\"}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(revisedJson);

        ChapterReviseService.ReviseResult result = service.revise(
                storyVO(), planItem(), "原稿正文，小陈拔剑，事件A发生，事件B发生，结尾他望向远方。",
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        assertTrue(result.decision().isAttempted());
        assertFalse(result.decision().isAccepted(), "丢失 ≥2 条事件说明修订在跑偏，必须拒绝");
        assertTrue(result.decision().getReason().contains("事件A"));
    }

    @Test
    void revise_ignoresEventsOriginalNeverCovered() {
        // 原稿本就未覆盖的事件不再强求：生成期已放行的既成事实，修订无从"恢复"从未存在的内容
        String keyEvent = "主角乙分析结晶，发现它并非天然矿石，而是某种阵法的核心组件，且内部封存着一缕残魂";
        String revisedJson = "{\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"小陈拔剑，事件A发生，事件B发生，他还检查了洞府的禁制并记下了三处松动，结尾呼应钩子。\"}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(revisedJson);

        ChapterPlanItemEntity item = planItem();
        item.setKeyEvents(List.of("事件A", keyEvent));

        ChapterReviseService.ReviseResult result = service.revise(
                storyVO(), item, "原稿正文，小陈拔剑，事件A发生，事件B发生，结尾他望向远方。",
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        assertTrue(result.decision().isAttempted());
        assertTrue(result.decision().isAccepted(),
                "原稿未覆盖 keyEvent（主角乙结晶）不得成为拒绝理由——修订不需要恢复从未存在的内容");
    }

    @Test
    void revise_acceptsWhenLongKeyEventCoveredByParaphrase() {
        // 长关键事件：正文用转化后的措辞覆盖核心要素（"天然矿石""一缕残魂"等专有短语），而非一字不差照抄
        String keyEvent = "主角乙分析结晶，发现它并非天然矿石，而是某种阵法的核心组件，且内部封存着一缕残魂";
        String revisedJson = "{\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"主角乙拿起那枚结晶核心，用灵力探查，发现它根本不是天然矿石，而是阵法核心，其中还封着一缕残魂。\"}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(revisedJson);

        ChapterPlanItemEntity item = planItem();
        item.setKeyEvents(List.of(keyEvent));

        ChapterReviseService.ReviseResult result = service.revise(
                storyVO(), item, "原稿正文比较长，主角乙分析结晶，发现它并非天然矿石，内部还封存着一缕残魂，用于满足字数闸。",
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        assertTrue(result.decision().isAttempted());
        assertTrue(result.decision().isAccepted(), "关键事件被转化覆盖时不应误判为缺失");
    }

    @Test
    void revise_rejectsWhenLongKeyEventTrulyMissing() {
        String keyEvent = "主角乙分析结晶，发现它并非天然矿石，而是某种阵法的核心组件，且内部封存着一缕残魂";
        String secondEvent = "主角乙在封存处外围布下三道警戒符，确认无人跟踪后才落锁闭门";
        // 修订稿与两条事件不得共享 ≥4 字连续子串（否则按"转化覆盖"放行），且长度须过 0.8 字数闸
        String revisedJson = "{\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"洞府里的烛火晃了晃，什么异常都没有发生，天色渐暗，他把卷宗收回匣中，吹熄了灯，转身回了小屋休息，一路无话，梦里只有风声掠过屋檐的声音，醒来时天已大亮，昨夜的事像没有发生过一样。\"}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(revisedJson);

        ChapterPlanItemEntity item = planItem();
        item.setKeyEvents(List.of(keyEvent, secondEvent));

        ChapterReviseService.ReviseResult result = service.revise(
                storyVO(), item, "原稿正文比较长，主角乙分析结晶，发现它并非天然矿石，内部还封存着一缕残魂，随后又在封存处外围布下三道警戒符，确认无人跟踪后才落锁闭门。",
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        assertTrue(result.decision().isAttempted());
        assertFalse(result.decision().isAccepted());
        assertTrue(result.decision().getReason().contains("缺失关键事件"));
    }

    @Test
    void revise_acceptsWhenStyleWorsens_styleGateIsAdvisory() {
        // 风格账闸降级为告知——"新增跨章重复句/疲劳词跨线"是 MINOR 级问题，
        // 不得否决 BLOCKING 修复（原实现直接拒稿，导致多章两轮修订全灭、硬伤带病落盘）
        String revisedJson = "{\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"小陈拔剑，事件A发生，事件B发生，结尾呼应钩子。这也是一句很长的话用来凑字数。\"}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(revisedJson);

        StyleStatEntity stat = styleStatWithRepeatedSentence();

        ChapterReviseService.ReviseResult result = service.revise(
                storyVO(), planItem(), "原稿正文，小陈拔剑，事件A发生，事件B发生，结尾呼应钩子。",
                List.of(blockingIssue()), null, null, stat, 1, null);

        assertTrue(result.decision().isAttempted());
        assertTrue(result.decision().isAccepted(), "风格问题不再拒稿：BLOCKING 修复优先");
        assertNotNull(result.revisedContent());
    }

    @Test
    void revise_acceptsWhenFatigueWordCrossesThreshold() {
        // 疲劳词越线同样降级为告知（原实现会拒稿）
        StyleStatEntity stat = emptyStyleStat();
        // 全书已累计 4 次（阈值 5）——修订稿把"微微"推过线
        styleStatService.merge(stat, "微微点头，微微抬眸，微微弯起嘴角，微微退后半步。");
        String revisedJson = "{\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"小陈拔剑，微微侧目，事件A发生，尾音微微上扬，事件B也发生，结尾呼应钩子。\"}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(revisedJson);

        ChapterReviseService.ReviseResult result = service.revise(
                storyVO(), planItem(), "原稿正文，小陈拔剑。",
                List.of(blockingIssue()), null, null, stat, 1, null);

        assertTrue(result.decision().isAttempted());
        assertTrue(result.decision().isAccepted(), "疲劳词越线不再拒稿：BLOCKING 修复优先");
        assertNotNull(result.revisedContent());
    }

    @Test
    void revise_doesNotAddUnrelatedMicroActionOrMetaphorRewriteTasks() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(REWRITE_JSON);
        String original = "他喉结滚动了一下。她又喉结滚动，再次喉结滚动。他呼吸一滞，随即呼吸一滞。";
        service.revise(storyVO(), planItem(), original,
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.contains(WritingContractPolicy.renderEditorialScope()));
        assertTrue(prompt.contains("保留作者原有风格、视角和语气"));
        assertFalse(prompt.contains("【微动作黑名单】"));
        assertFalse(prompt.contains("至多 1 次"));
        assertFalse(prompt.contains("新颖比喻"));
    }

    @Test
    void revise_styleObservationsDoNotOrderWholeChapterWordRemoval() {
        String revisedJson = "{\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"小陈拔剑，事件A发生，事件B也发生，结尾呼应钩子。\"}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(revisedJson);

        StyleStatEntity stat = emptyStyleStat();
        // 模拟全书已累计 4 次（阈值 5），逼近超频红线
        styleStatService.merge(stat, "微微点头，微微抬眸，微微弯起嘴角，微微退后半步。");

        service.revise(storyVO(), planItem(), "原稿正文，小陈拔剑。",
                List.of(blockingIssue()), null, null, stat, 1, null);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();

        assertTrue(prompt.contains("【风格观测边界】"));
        assertFalse(prompt.contains("【疲劳词禁新增名单】"));
        assertFalse(prompt.contains("绝对禁止再出现"));
        assertTrue(prompt.contains("不据此扩大修订范围"));
    }

    @Test
    void revise_promptCarriesPreviousRejectionReason() {
        String revisedJson = "{\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"小陈拔剑，事件A发生，事件B也发生，结尾呼应钩子。\"}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(revisedJson);

        service.revise(storyVO(), planItem(), "原稿正文，小陈拔剑。",
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1,
                "修订稿使疲劳词 '轻轻' 达到超频阈值");

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();

        assertTrue(prompt.contains("【上一轮修订反馈】"));
        assertTrue(prompt.contains("修订稿使疲劳词 '轻轻' 达到超频阈值"));
    }

    @Test
    void revise_promptCarriesKeyEventRedline() {
        String revisedJson = "{\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"小陈拔剑，事件A发生，事件B也发生，结尾呼应钩子。\"}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(revisedJson);

        service.revise(storyVO(), planItem(), "原稿正文，小陈拔剑。",
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();

        assertTrue(prompt.contains("【关键事件红线】"));
        assertTrue(prompt.contains("严禁删除、合并或把关键事件降级为一句背景概述"));
        assertTrue(prompt.contains("事实修正优先"));
        assertTrue(prompt.contains("最多 1 条词面覆盖变化"));
        assertTrue(prompt.contains("不等于允许删除真实事件"));
        assertTrue(prompt.contains("completed=false"));
        assertTrue(prompt.contains("计划需调整"));
        assertFalse(prompt.contains("缺失任何一条即拒稿"));
        assertFalse(prompt.contains("事件本身必须照常发生"));
        assertFalse(prompt.contains("一律以账本为准"));
    }

    @Test
    void revise_promptOmitsKeyEventRedline_whenPlanHasNoKeyEvents() {
        String revisedJson = "{\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"结尾呼应钩子。\"}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(revisedJson);

        ChapterPlanItemEntity item = planItem();
        item.setKeyEvents(null);

        service.revise(storyVO(), item, "原稿正文。",
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        assertFalse(captor.getValue().getUserPrompt().contains("【关键事件红线】"));
    }

    @Test
    void revise_promptScopesAestheticEvidence_withoutInventingMechanicalCertainty() {
        String revisedJson = "{\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"小陈拔剑，事件A发生，事件B也发生，结尾呼应钩子。\"}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(revisedJson);

        ChapterIssueEntity mechanical = ChapterIssueEntity.builder()
                .dimension("aesthetic")
                .severity("BLOCKING")
                .evidence("喉结滚动")
                .description("身体反应套话复读")
                .suggestion("替换为微动作")
                .build();
        service.revise(storyVO(), planItem(), "门外风声很紧。\n他喉结滚动了一下。\n屋里无人应声。",
                List.of(mechanical), null, null, emptyStyleStat(), 1, null);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();

        assertTrue(prompt.contains("【本轮文风问题定位】"));
        assertTrue(prompt.contains("喉结滚动"));
        assertTrue(prompt.contains("【原稿上下话轮参考】"));
        assertTrue(prompt.contains("（前段）门外风声很紧。"));
        assertTrue(prompt.contains("（后段）屋里无人应声。"));
        assertTrue(prompt.contains("只修改 issue 指向且核实成立的局部"));
        assertTrue(prompt.contains("禁止直接整句删空造成上下文断头"));
        assertFalse(prompt.contains("程序逐字扫描确认"));
        assertFalse(prompt.contains("删除或替换每一个命中词"));
    }

    @Test
    void revise_promptOmitsMechanicalSection_forNonAestheticIssues() {
        String revisedJson = "{\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"小陈拔剑，事件A发生，事件B也发生，结尾呼应钩子。\"}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(revisedJson);

        service.revise(storyVO(), planItem(), "原稿正文，小陈拔剑。",
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        assertFalse(captor.getValue().getUserPrompt().contains("【本轮文风问题定位】"));
    }

    // ==================== 定向补丁 ====================

    /** 含计划里两个关键事件的原稿（补丁只动其中一句，事件不受影响） */
    private static final String PATCH_ORIGINAL = "小陈拔剑，事件A发生，事件B随后发生。他坐下了。";

    private static final String PATCH_ONLY_JSON =
            "{\"patches\":[{\"anchor\":\"他坐下了。\",\"replacement\":\"他坐下了——剑是他刚从石缝里拔出来的。\"}]}";

    /** 补丁被采纳时应得到的正文（原稿其余部分逐字保留） */
    private static final String PATCHED_CONTENT = "小陈拔剑，事件A发生，事件B随后发生。他坐下了——剑是他刚从石缝里拔出来的。";

    private static final String REWRITE_JSON =
            "{\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"小陈拔剑，事件A发生，事件B也发生，结尾呼应钩子。\"}";

    @Test
    void styleOnlyPatchCannotIntroduceDenseTurnsButFactCorrectionsStillReachReview() {
        String extra = "不是冷，是痛。不是催促，是告别。不是打量，是试探。";
        String badPatch = "{\"patches\":[{\"anchor\":\"他坐下了。\",\"replacement\":\"" + extra + "\"}]}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(badPatch, badPatch,
                "{\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"小陈拔剑，事件A发生，" + extra + "事件B随后发生。\"}");
        var issue = blockingIssue();
        issue.setDimension("aesthetic");
        var editorial = patchService().revise(storyVO(), planItem(), PATCH_ORIGINAL,
                List.of(issue), null, null, emptyStyleStat(), 1, null);
        assertFalse(editorial.decision().isAccepted());
        assertTrue(editorial.decision().getReason().contains("否定转折"));
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(badPatch);
        issue.setDimension("consistency");
        var factual = patchService().revise(storyVO(), planItem(), PATCH_ORIGINAL,
                List.of(issue), null, null, emptyStyleStat(), 1, null);
        assertTrue(factual.decision().isAccepted());
    }

    @Test
    void patch_acceptedWhenAnchorAppliesAndGatesPass() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(PATCH_ONLY_JSON);

        ChapterReviseService.ReviseResult result = patchService().revise(
                storyVO(), planItem(), PATCH_ORIGINAL,
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        assertTrue(result.decision().isAccepted());
        assertEquals(PATCHED_CONTENT, result.revisedContent().getContent());
        assertTrue(result.decision().getReason().contains("定向补丁"));
        // 补丁只动正文局部：标题必须留空，交由 QualityGate 保留原标题（免得把标题清成 null）
        assertNull(result.revisedContent().getTitle(), "补丁路径不该带标题");
        // 只调用一次：补丁成功就完全跳过整章重写
        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        assertTrue(captor.getValue().getLabel().startsWith("patch-"));
    }

    @Test
    void patch_appliesMultiplePatchesByPosition_notByOrderInJson() {
        String original = "事件A发生。他坐下了。事件B随后发生。他抬起头。";
        // 故意倒序给出：套用必须按"在原稿中的位置"，与 JSON 里的顺序无关
        String json = "{\"patches\":["
                + "{\"anchor\":\"他抬起头。\",\"replacement\":\"他抬起头，*看向门口*。\"},"
                + "{\"anchor\":\"他坐下了。\",\"replacement\":\"他坐下了，手按在剑柄上。\"}]}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(json);

        ChapterReviseService.ReviseResult result = patchService().revise(
                storyVO(), planItem(), original,
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        assertTrue(result.decision().isAccepted());
        assertEquals("事件A发生。他坐下了，手按在剑柄上。事件B随后发生。他抬起头，看向门口。",
                result.revisedContent().getContent());
    }

    @Test
    void patch_escalatesToRewrite_whenResponseExplainsStructuralChange() {
        when(llmGateway.complete(any(), any(LlmCall.class)))
                .thenReturn("{\"patches\":[],\"rewriteReason\":\"事件B目前先于事件A，须一起调整开端和结尾的因果顺序\"}", REWRITE_JSON);

        ChapterReviseService.ReviseResult result = patchService().revise(
                storyVO(), planItem(), PATCH_ORIGINAL,
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        assertTrue(result.decision().isAccepted());
        assertEquals("小陈拔剑，事件A发生，事件B也发生，结尾呼应钩子。", result.revisedContent().getContent());
        assertTrue(result.decision().getReason().contains("采纳闸门"));
        ArgumentCaptor<LlmCall> calls = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway, org.mockito.Mockito.times(2)).complete(any(), calls.capture());
        assertEquals("patch-第1章", calls.getAllValues().get(0).getLabel());
        assertEquals("revise-第1章", calls.getAllValues().get(1).getLabel());
        assertTrue(calls.getAllValues().get(1).getUserPrompt().contains("须一起调整开端和结尾"));
    }

    @Test
    void patch_retriesWithDiagnostic_whenAnchorNotFound() {
        String invalid = "{\"patches\":[{\"anchor\":\"他坐了下来。\",\"replacement\":\"他坐稳了。\"}]}";
        String valid = "{\"patches\":[{\"anchor\":\"他坐下了。\",\"replacement\":\"他坐稳了。\"}]}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(invalid, valid);

        ChapterReviseService.ReviseResult result = patchService().revise(
                storyVO(), planItem(), PATCH_ORIGINAL,
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        assertTrue(result.decision().isAccepted());
        assertEquals(PATCH_ORIGINAL.replace("他坐下了。", "他坐稳了。"), result.revisedContent().getContent());
        assertNull(result.revisedContent().getTitle());
        assertTrue(patchCalls().get(1).getUserPrompt().contains("锚点在原稿中不存在"));
    }

    @Test
    void patch_fallsBackToRewrite_whenAnchorAppearsMoreThanOnceTwice() {
        String original = "事件A发生。他坐下了。事件B发生。他坐下了。";
        String json = "{\"patches\":[{\"anchor\":\"他坐下了。\",\"replacement\":\"他坐稳了。\"}]}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(json, json, REWRITE_JSON);

        ChapterReviseService.ReviseResult result = patchService().revise(
                storyVO(), planItem(), original,
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        assertPatchFallbackRewriteAccepted(result, "锚点在原稿中出现多次");
    }

    @Test
    void patch_fallsBackToRewrite_whenAnchorsOverlapTwice() {
        String original = "事件A发生。他坐下了。事件B发生。";
        String json = "{\"patches\":["
                + "{\"anchor\":\"事件A发生。他坐下了。\",\"replacement\":\"事件A发生。他坐下了，手按在剑柄上。\"},"
                + "{\"anchor\":\"他坐下了。\",\"replacement\":\"他坐稳了。\"}]}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(json, json, REWRITE_JSON);

        ChapterReviseService.ReviseResult result = patchService().revise(
                storyVO(), planItem(), original,
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        assertPatchFallbackRewriteAccepted(result, "补丁锚点互相重叠");
    }

    @Test
    void patch_fallsBackToRewrite_whenPatchChangesNothingTwice() {
        String json = "{\"patches\":[{\"anchor\":\"他坐下了。\",\"replacement\":\"他坐下了。\"}]}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(json, json, REWRITE_JSON);

        ChapterReviseService.ReviseResult result = patchService().revise(
                storyVO(), planItem(), PATCH_ORIGINAL,
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        assertPatchFallbackRewriteAccepted(result, "补丁未改变任何内容");
    }

    @Test
    void patch_fallsBackToRewrite_whenPatchedTextFailsGateTwice() {
        String json = "{\"patches\":[{\"anchor\":\"小陈拔剑，事件A发生，事件B随后发生。\",\"replacement\":\"\"}]}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(json, json, REWRITE_JSON);

        ChapterReviseService.ReviseResult result = patchService().revise(
                storyVO(), planItem(), PATCH_ORIGINAL,
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        assertPatchFallbackRewriteAccepted(result, "补丁未过采纳闸门");
    }

    @Test
    void patch_retriesTruncatedJsonAndFallsBackToRewriteOnUnexplainedEmptyPlan() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(
                "{\"rewriteReason\":\"需要重排场景\",\"patches\":[", "{\"patches\":[]}", REWRITE_JSON);

        ChapterReviseService.ReviseResult result = patchService().revise(
                storyVO(), planItem(), PATCH_ORIGINAL,
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        assertTrue(result.decision().isAccepted());
        ArgumentCaptor<LlmCall> calls = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway, org.mockito.Mockito.times(3)).complete(any(), calls.capture());
        assertTrue(calls.getAllValues().get(1).getUserPrompt().contains("补丁 JSON 无法解析"));
        assertTrue(calls.getAllValues().get(2).getUserPrompt().contains("空补丁未说明"));
    }

    @Test
    void patch_rejectsInsteadOfSilentlyDropping_whenDanglingParagraphDetected() {
        String original = "事件A发生。\n\n他坐下了，盯着窗外。\n\n事件B随后发生。";
        var outcome = ChapterReviseService.applyPatchesKeepingParagraphs(original, List.of(
                patch("盯着窗外。", ""), patch("事件B随后发生。", "事件B很快发生。")));
        assertFalse(outcome.applied(), "任意补丁触发残段保护时禁止静默吞掉部分补丁后仍返回 applied=true");
        assertTrue(outcome.failureReason().contains("残段"));
    }

    private ChapterReviseService.Patch patch(String anchor, String replacement) {
        ChapterReviseService.Patch p = new ChapterReviseService.Patch();
        p.setAnchor(anchor);
        p.setReplacement(replacement);
        return p;
    }

    private void assertPatchFallbackRewriteAccepted(ChapterReviseService.ReviseResult result, String reason) {
        assertTrue(result.decision().isAccepted());
        assertNotNull(result.revisedContent());
        ArgumentCaptor<LlmCall> calls = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway, org.mockito.Mockito.times(3)).complete(any(), calls.capture());
        assertEquals("patch-第1章", calls.getAllValues().get(0).getLabel());
        assertEquals("patch-第1章", calls.getAllValues().get(1).getLabel());
        assertEquals("revise-第1章", calls.getAllValues().get(2).getLabel());
        assertTrue(calls.getAllValues().get(1).getUserPrompt().contains(reason));
        assertTrue(calls.getAllValues().get(2).getUserPrompt().contains(reason));
    }

    private List<LlmCall> patchCalls() {
        ArgumentCaptor<LlmCall> calls = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway, org.mockito.Mockito.times(2)).complete(any(), calls.capture());
        List<LlmCall> captured = calls.getAllValues();
        assertTrue(captured.stream().allMatch(call -> call.getLabel().equals("patch-第1章")));
        return captured;
    }

    @Test
    void patch_disabledByConfig_goesStraightToRewrite() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(REWRITE_JSON);

        ChapterReviseService.ReviseResult result = service.revise(
                storyVO(), planItem(), PATCH_ORIGINAL,
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        assertTrue(result.decision().isAccepted());
        // 关掉补丁时只有一次调用，且是整章重写那条路径
        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        assertTrue(captor.getValue().getLabel().startsWith("revise-"));
    }

    @Test
    void patch_promptDemandsVerbatimUniqueAnchor_andSharesBusinessContext() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(PATCH_ONLY_JSON);

        patchService().revise(storyVO(), planItem(), PATCH_ORIGINAL,
                List.of(blockingIssue()), "账本内容", null, emptyStyleStat(), 1, null);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();

        assertTrue(prompt.contains("定向补丁"));
        assertTrue(prompt.contains("逐字存在、且只出现一次"), "必须讲清锚点的唯一性要求");
        assertTrue(prompt.contains("anchor 会被程序逐字索引"), "要让它知道改一个字即整份丢弃的代价");
        assertTrue(prompt.contains("{\"patches\":[],\"rewriteReason\":"), "结构性升级必须给出具体原因");
        // 两种形态共用业务上下文：补丁 prompt 同样带关键事件红线与账本
        assertTrue(prompt.contains("【关键事件红线】"));
        assertTrue(prompt.contains("账本内容"));
        // 但不应带整章重写的输出 schema
        assertFalse(prompt.contains("请严格按照以下 JSON 格式输出整章："));
    }

    @Test
    void revisionPrompts_keepCompleteSceneContractAndFrozenAuthorContext() {
        ChapterPlanItemEntity item = planItem();
        item.setScenes(List.of(new ScenePlan("scene-quiet", List.of("小陈"), "理解旧信", "尚不知来历",
                List.of(new FactReference("inventory", 3, "frozen-hash", "旧信", "持有", "昨日收到")),
                "", "消化：独处回想", List.of("milestone-later"), "故居", "夜晚")));
        String original = PATCH_ORIGINAL + "字".repeat(810);
        RewriteContext context = new RewriteContext("【作者边界】第一人称，舒缓内省，不追加谈判。",
                "原作者系统规则", new ChapterManuscript(1, "测试章", original));
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(PATCH_ONLY_JSON);

        patchService().revise(storyVO(), item, original, List.of(blockingIssue()), "待核实的摘要账本",
                null, emptyStyleStat(), 1, null, context);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.contains(context.writerUserPrompt()));
        assertTrue(captor.getValue().getSystemPrompt().contains("审校修订员"));
        assertFalse(prompt.contains("不要输出 JSON、代码块或任何解释说明"));
        assertTrue(prompt.contains(ScenePlanPolicy.renderCompact(item.getScenes())));
        assertTrue(prompt.contains("可信冻结事实"));
        assertTrue(prompt.contains("不编造取回过程"));
        assertTrue(prompt.contains("不改写历史稿"));
        assertTrue(prompt.contains(WritingContractPolicy.renderEditorialScope()));
        assertFalse(prompt.contains("至多 1 次"));
    }

    @Test
    void patchPromptLabelsOnlyLiteralManuscriptFragmentsEvenWhenEvidencePartiallyMatches() {
        String first = "小陈把刻痕按在旧信背面";
        String second = "他听见门外响了两声木梆";
        String fabricated = "随后金匣突然说出血契真名";
        String original = first + "。他吹灭了油灯。" + second + "。";
        String evidence = first + "……" + fabricated + "，" + second;
        var issue = ChapterIssueEntity.builder().dimension("foreshadow").severity("BLOCKING")
                .description("可能提前揭晓").evidence(evidence).planEvidence("只可怀疑匣子有问题").build();
        when(llmGateway.complete(any(), any(LlmCall.class)))
                .thenReturn("{\"completed\":false,\"reason\":\"证据不足\"}");

        patchService().revise(storyVO(), planItem(), original, List.of(issue), null, null,
                null, 1, null);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.contains("evidence：" + evidence), "仍可核对审校提供的原始证据");
        assertEquals(List.of("原稿定位：" + first, "原稿定位：" + second), prompt.lines()
                .map(String::stripLeading).filter(line -> line.startsWith("原稿定位：")).toList());
    }

    @Test
    void rewritePrompt_keepsCompleteSceneContractWithoutRawSubtext() {
        ChapterPlanItemEntity item = planItem();
        String privateCue = "此人知道密信的未揭晓来历";
        item.setScenes(List.of(new ScenePlan("scene-wait", List.of("小陈"), "等信", "",
                List.of(), "", "余韵：仍未决", List.of("pending"), "旧屋", "清晨", null,
                "内心｜小陈｜" + privateCue)));
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(REWRITE_JSON);
        service.revise(storyVO(), item, PATCH_ORIGINAL, List.of(blockingIssue()), null, null,
                emptyStyleStat(), 1, null);
        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.contains(ScenePlanPolicy.renderCompact(item.getScenes())));
        assertFalse(prompt.contains(privateCue));
    }

    @Test
    void scopedPatchAndRewriteSendOnlyWriterPlanAndRevisionEvidence() {
        String visibleIncident = "小陈听见柜里有响动";
        String frozenFact = "当铺的木柜一直锁着";
        String revealLimit = "小陈只可怀疑柜里有东西，不能确认来历";
        String original = PATCH_ORIGINAL + visibleIncident + "。" + "字".repeat(810);
        String planSecret = "账房先生的真身是白鹤";
        String auditSecret = "禁泄谜底是铜钟密约";
        String writerOutputRule = "不要输出 JSON、代码块或任何解释说明";
        ChapterPlanItemEntity item = planItem();
        item.setSuspenseBeat(planSecret);
        item.setKeyEvents(List.of("事件A", planSecret));
        String subtextSecret = "小陈其实知道柜中物件的来历";
        item.setScenes(List.of(new ScenePlan("safe", List.of("小陈"), "查看木柜", "未拿到钥匙", List.of(),
                "等掌柜回来", "余韵", List.of(), "当铺", null, null, "内心｜小陈｜" + subtextSecret)));
        RewriteContext context = RewriteContext.scoped("【写手可见章纲】" + revealLimit + "\n【冻结设定】" + frozenFact,
                writerOutputRule, new ChapterManuscript(1, "测试章", original), null, false);
        // QualityGate 决定反馈与事实的可见范围；修订按收到的安全文本渲染，不补回原始章纲或审校账本。
        var issue = ChapterIssueEntity.builder().dimension("foreshadow").severity("BLOCKING")
                .description("人物提前确认柜中物件来历").evidence(visibleIncident + "……[未公开信息已遮蔽]")
                .suggestion("只保留对响动的怀疑").factEvidence(frozenFact).planEvidence(revealLimit).build();
        String ledger = "【相关账本条目】木柜仍锁着，钥匙由掌柜保管";
        String register = "【语言与时代语域检查】\n只用当铺约定的称谓";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(
                "{\"patches\":[],\"rewriteReason\":\"需要一起调整开场与结尾的事件顺序\"}",
                JSON.toJSONString(new ChapterContentEntity(1, "测试章", original)));

        var result = patchService().revise(storyVO(), item, original, List.of(issue), ledger,
                "【审校用禁泄清单】" + auditSecret + "\n\n" + register, null, 1, null, context);

        assertTrue(result.decision().isAccepted());
        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway, org.mockito.Mockito.times(2)).complete(any(), captor.capture());
        LlmCall patch = captor.getAllValues().get(0);
        LlmCall rewrite = captor.getAllValues().get(1);
        assertEquals("patch-第1章", patch.getLabel());
        assertEquals("revise-第1章", rewrite.getLabel());
        for (LlmCall call : captor.getAllValues()) {
            assertEquals(ModelScene.CHAPTER_REVISE, call.getScene());
            String prompt = call.getUserPrompt();
            String fullRequest = call.getSystemPrompt() + "\n" + prompt;
            assertTrue(call.getSystemPrompt().contains("审校修订员"));
            assertFalse(fullRequest.contains(writerOutputRule));
            assertFalse(fullRequest.contains(planSecret));
            assertFalse(fullRequest.contains(subtextSecret));
            assertFalse(fullRequest.contains(auditSecret));
            assertTrue(prompt.contains(context.writerUserPrompt()));
            assertTrue(prompt.contains(original));
            assertTrue(prompt.contains(ledger));
            assertTrue(prompt.contains(register));
            assertTrue(prompt.contains("[foreshadow] " + issue.getDescription()));
            assertTrue(prompt.contains("evidence：" + issue.getEvidence()));
            assertTrue(prompt.contains("suggestion：" + issue.getSuggestion()));
            assertTrue(prompt.contains("既定事实原句：" + frozenFact));
            assertTrue(prompt.contains("本章揭晓上限原句：" + revealLimit));
            assertEquals(List.of("原稿定位：" + visibleIncident), prompt.lines().map(String::stripLeading)
                    .filter(line -> line.startsWith("原稿定位：")).toList());
            assertTrue(prompt.contains("{\"completed\":false,\"reason\":"));
        }
        assertTrue(patch.getUserPrompt().contains("逐字存在、且只出现一次"));
        assertTrue(patch.getUserPrompt().contains("\"patches\":[{\"anchor\":"));
        assertFalse(patch.getUserPrompt().contains("\"chapterNo\":"));
        assertTrue(rewrite.getUserPrompt().contains("\"chapterNo\":1,\"title\":"));
        assertTrue(rewrite.getUserPrompt().contains("需要一起调整开场与结尾的事件顺序"));
        assertFalse(rewrite.getUserPrompt().contains("\"patches\":"));
    }

    @Test
    void collapsedScopedRewriteDoesNotReintroducePlanBeyondFrozenContext() {
        String secret = "巡夜人其实是纸鹤";
        ChapterPlanItemEntity item = planItem();
        item.setSuspenseBeat(secret);
        String original = "残稿";
        RewriteContext context = RewriteContext.scoped("【冻结章纲】小陈只能听见脚步。", "只输出正文",
                new ChapterManuscript(1, "测试章", original), null, false);
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("{\"completed\":false}");

        patchService().revise(storyVO(), item, original, List.of(blockingIssue()),
                null, null, null, 1, null, context);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        LlmCall call = captor.getValue();
        assertEquals("collapse-rewrite-第1章", call.getLabel());
        assertTrue(call.getUserPrompt().contains(context.writerUserPrompt()));
        assertFalse(call.getUserPrompt().contains(secret));
        assertFalse(call.getSystemPrompt().contains(context.writerSystemPrompt()));
    }

    @Test
    void scopedRewriteWithEmptyFrozenContextDoesNotFallBackToUnfilteredPlan() {
        String secret = "巡夜人其实是纸鹤";
        ChapterPlanItemEntity item = planItem();
        item.setSuspenseBeat(secret);
        String original = PATCH_ORIGINAL + "字".repeat(810);
        RewriteContext context = RewriteContext.scoped(null, null,
                new ChapterManuscript(1, "测试章", original), null, false);
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("{\"completed\":false}");

        service.revise(storyVO(), item, original, List.of(blockingIssue()), null, null, null, 1, null, context);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.contains(original));
        assertFalse(prompt.contains(secret));
    }

    @Test
    void scopedPatchRetryDoesNotQuoteUnfilteredKeyEventsInGateFeedback() {
        String anchor = "小陈查验旧信，两人收好账册。";
        String original = anchor + "字".repeat(810);
        String secret = "花押对应白鹤暗号";
        ChapterPlanItemEntity item = planItem();
        item.setKeyEvents(List.of("小陈查验旧信，" + secret, "两人收好账册"));
        RewriteContext context = RewriteContext.scoped("【写手可见材料】" + anchor, null,
                new ChapterManuscript(1, "测试章", original), null, false);
        String patch = "{\"patches\":[{\"anchor\":\"" + anchor + "\",\"replacement\":\"他走到窗前。\"}]}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(patch, "{\"completed\":false}");

        var result = patchService().revise(storyVO(), item, original, List.of(blockingIssue()),
                null, null, null, 1, null, context);

        assertTrue(result.decision().isPlanAdjustmentRequired());
        String retryPrompt = patchCalls().get(1).getUserPrompt();
        assertTrue(retryPrompt.contains("补丁未过采纳闸门：修订稿缺失 2 条关键事件"));
        assertFalse(retryPrompt.contains(secret));
    }

    @Test
    void rewriteExplicitlyIncomplete_isRejectedEvenWithValidContent() {
        String json = "{\"completed\":false,\"reason\":\"冻结事实中人物已死，原计划需调整\","
                + "\"chapterNo\":1,\"title\":\"拒绝稿\",\"content\":\"小陈拔剑，事件A发生，事件B随后发生，足够长的无效稿。\"}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("```json\n" + json + "\n```");
        var result = service.revise(storyVO(), planItem(), PATCH_ORIGINAL, List.of(blockingIssue()),
                null, null, emptyStyleStat(), 1, null);
        assertFalse(result.decision().isAccepted());
        assertNull(result.revisedContent());
        assertTrue(result.decision().getReason().contains("人物已死"));
        assertTrue(result.decision().getReason().contains("计划需调整"));
        verify(llmGateway).complete(any(), any(LlmCall.class));
    }

    @Test
    void patchExplicitlyIncomplete_doesNotApplyOrFallBackToRewrite() {
        String json = "{\"completed\":false,\"reason\":\"无证据支持取回物品，计划需调整\","
                + "\"patches\":[{\"anchor\":\"他坐下了。\",\"replacement\":\"他坐下并凭空取回剑。\"}]}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(json, REWRITE_JSON);
        var result = patchService().revise(storyVO(), planItem(), PATCH_ORIGINAL, List.of(blockingIssue()),
                null, null, emptyStyleStat(), 1, null);
        assertFalse(result.decision().isAccepted());
        assertNull(result.revisedContent());
        assertTrue(result.decision().getReason().contains("无证据"));
        verify(llmGateway).complete(any(), any(LlmCall.class));
    }

    @Test
    void patchStopsAfterMissingAnchorAndTruncatedExplicitRefusal() {
        String missingAnchor = "{\"patches\":[{\"anchor\":\"他坐了下来。\",\"replacement\":\"他坐稳了。\"}]}";
        String refusal = "```json\n{\"completed\":false,\"reason\":\"冻结事实不支持取回物品，计划需调整\","
                + "\"patches\":[{\"anchor\":\"他坐下了。\",\"replacement\":\"未写完";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(missingAnchor, refusal, REWRITE_JSON);

        var result = patchService().revise(storyVO(), planItem(), PATCH_ORIGINAL, List.of(blockingIssue()),
                null, null, emptyStyleStat(), 1, null);

        assertTrue(result.decision().isAttempted());
        assertFalse(result.decision().isAccepted());
        assertTrue(result.decision().isPlanAdjustmentRequired());
        assertTrue(result.decision().getReason().contains("冻结事实不支持取回物品，计划需调整"));
        assertNull(result.revisedContent());
        assertTrue(patchCalls().get(1).getUserPrompt().contains("锚点在原稿中不存在"));
    }

    @Test
    void truncatedReasonDoesNotEraseCompleteFalseStatus() {
        when(llmGateway.complete(any(), any(LlmCall.class)))
                .thenReturn("{\"completed\":false,\"reason\":\"未写完");

        var result = patchService().revise(storyVO(), planItem(), PATCH_ORIGINAL, List.of(blockingIssue()),
                null, null, null, 1, null);

        assertTrue(result.decision().isPlanAdjustmentRequired());
        assertTrue(result.decision().getReason().contains("未提供冲突依据"));
        assertNull(result.revisedContent());
        verify(llmGateway).complete(any(), any(LlmCall.class));
    }

    @Test
    void nestedFalseAndQuotedStatusInTruncatedPatchDoNotCountAsRefusal() {
        String truncated = "{\"metadata\":{\"completed\":false},\"patches\":[{\"replacement\":\"\\\"completed\\\":false";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(truncated, PATCH_ONLY_JSON);

        var result = patchService().revise(storyVO(), planItem(), PATCH_ORIGINAL, List.of(blockingIssue()),
                null, null, null, 1, null);

        assertTrue(result.decision().isAccepted());
        assertFalse(result.decision().isPlanAdjustmentRequired());
        assertEquals(PATCHED_CONTENT, result.revisedContent().getContent());
        assertTrue(patchCalls().get(1).getUserPrompt().contains("补丁 JSON 无法解析"));
    }

    @Test
    void collapsedRewriteExplicitlyIncomplete_isRejectedWithoutInventingAbilities() {
        String json = JSON.toJSONString(java.util.Map.of("completed", false,
                "reason", "冻结能力只有近距感知，远距传物无依据，计划需调整",
                "chapterNo", 1, "title", "无效稿", "content", "事件A发生，事件B发生。" + "字".repeat(820)));
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(json);
        RewriteContext context = new RewriteContext("冻结能力：仅能近距感知。", "原系统边界",
                new ChapterManuscript(1, "测试章", "残稿"));
        var result = patchService().revise(storyVO(), planItem(), "残稿", List.of(blockingIssue()),
                null, null, emptyStyleStat(), 1, null, context);
        assertFalse(result.decision().isAccepted());
        assertNull(result.revisedContent());
        assertTrue(result.decision().getReason().contains("远距传物无依据"));
        verify(llmGateway).complete(any(), any(LlmCall.class));
    }

    @Test
    void explicitIncompleteWithoutReason_isRejectedNotParsedAsOldSchema() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn("{\"completed\":false}");
        var result = service.revise(storyVO(), planItem(), PATCH_ORIGINAL, List.of(blockingIssue()),
                null, null, emptyStyleStat(), 1, null);
        assertFalse(result.decision().isAccepted());
        assertNull(result.revisedContent());
        assertTrue(result.decision().getReason().contains("未完成"));
    }

    @Test
    void incompleteStatusWithStructuredReason_cannotBeLostDuringContentParsing() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(
                "{\"completed\":false,\"reason\":{\"conflict\":\"能力无依据\"},"
                        + "\"chapterNo\":1,\"title\":\"无效稿\",\"content\":\"小陈拔剑，事件A发生，事件B发生，长度足够的无效稿。\"}");
        var result = service.revise(storyVO(), planItem(), PATCH_ORIGINAL, List.of(blockingIssue()),
                null, null, emptyStyleStat(), 1, null);
        assertFalse(result.decision().isAccepted());
        assertNull(result.revisedContent());
        assertTrue(result.decision().getReason().contains("能力无依据"));
    }

    @Test
    void cancellationAfterPatchCall_doesNotApplyOrFallBack() {
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        String original = PATCH_ORIGINAL + "字".repeat(810);
        RewriteContext context = new RewriteContext("冻结作者上下文", "系统边界",
                new ChapterManuscript(1, "测试章", original), () -> {
                    if (cancelled.get()) throw new java.util.concurrent.CancellationException("取消本轮");
                });
        when(llmGateway.complete(any(), any(LlmCall.class))).thenAnswer(invocation -> {
            cancelled.set(true);
            return PATCH_ONLY_JSON;
        });
        org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.CancellationException.class,
                () -> patchService().revise(storyVO(), planItem(), original, List.of(blockingIssue()),
                        null, null, emptyStyleStat(), 1, null, context));
        verify(llmGateway).complete(any(), any(LlmCall.class));
    }

    @Test
    void revisePromptIncludesFreezeAndLocalOrderGuidance() {
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(
                "{\"chapterNo\":1,\"title\":\"测试章\",\"content\":\"小陈拔剑，事件A发生，事件B也发生，结尾呼应钩子。\"}");
        service.revise(storyVO(), planItem(), "原稿正文，小陈拔剑。",
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);
        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.contains("局部修订顺序"));
        assertTrue(prompt.contains("冻结其余无问题段落"));
    }

    private ChapterIssueEntity blockingIssue() {
        return ChapterIssueEntity.builder()
                .dimension("consistency")
                .severity("BLOCKING")
                .evidence("小陈已死又出场")
                .description("事实矛盾")
                .suggestion("修复")
                .build();
    }

    private StoryVO storyVO() {
        StoryVO storyVO = new StoryVO();
        StoryVO.Module module = new StoryVO.Module();
        StoryVO.Module.ChatModel chatModel = new StoryVO.Module.ChatModel();
        chatModel.setMaxTokens(16384L);
        module.setChatModel(chatModel);
        storyVO.setModule(module);
        return storyVO;
    }

    private ChapterPlanItemEntity planItem() {
        ChapterPlanItemEntity item = new ChapterPlanItemEntity();
        item.setChapterNo(1);
        item.setTitle("测试章");
        item.setGoal("测试");
        item.setKeyEvents(List.of("事件A", "事件B"));
        return item;
    }

    private StyleStatEntity emptyStyleStat() {
        return StyleStatEntity.builder()
                .usedSentences(new ArrayList<>())
                .repeatedSentences(new ArrayList<>())
                .fatigueWords(new LinkedHashMap<>())
                .build();
    }

    @Test
    void revise_rejectsBlankOriginalAndBlankPaddingAndNewChapterRefLeak() {
        var blankResult = service.revise(storyVO(), planItem(), "   ",
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);
        assertFalse(blankResult.decision().isAccepted());
        assertNull(blankResult.revisedContent());

        // 用空白和标点凑够 raw length，但有效字数不足 80% -> 必须拒收
        String paddedShort = "短。".concat("   \n\t。，".repeat(10));
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(
                JSON.toJSONString(java.util.Map.of("chapterNo", 1, "title", "测试章", "content", paddedShort)));
        var paddedResult = service.revise(storyVO(), planItem(), "原稿正文比较长，包含很多有效汉字内容。",
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);
        assertFalse(paddedResult.decision().isAccepted(), "空白标点凑字数不得绕过有效字数闸门");

        // 修订稿新引入章节编号泄露 -> 必须拒收
        String leaked = "小陈拔剑，事件A发生，事件B也发生，随后他翻到第一章里的旧账。";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(
                JSON.toJSONString(java.util.Map.of("chapterNo", 1, "title", "测试章", "content", leaked)));
        var leakResult = service.revise(storyVO(), planItem(), "小陈拔剑，事件A发生，事件B也发生，结尾呼应钩子。",
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);
        assertFalse(leakResult.decision().isAccepted(), "修订稿新引入章节编号泄露应被闸门拒绝");
    }

    private StyleStatEntity styleStatWithRepeatedSentence() {
        StyleStatEntity stat = emptyStyleStat();
        // 先让 service 按自己的切分规则记录长句，保证测试句子与运行时一致
        styleStatService.merge(stat, "这也是一句很长的话用来凑字数");
        return stat;
    }

    @Test
    void patch_splitsAdjacentMultiSpeakerDialogueIntoParagraphsWithoutBreakingSingleSpeaker() {
        String pasted = "边角有点皱，但红圈还在。“你没弄皱。”沈清欢说。“我夹在里面的。”陆瑾瑜把糖纸放到桌角，“昨天你借我，我就收起来了。”";
        String normalized = ChapterReviseService.normalizeMultiSpeakerPatchReplacement(pasted);
        assertEquals("边角有点皱，但红圈还在。\n\n“你没弄皱。”沈清欢说。\n\n“我夹在里面的。”陆瑾瑜把糖纸放到桌角，“昨天你借我，我就收起来了。”",
                normalized, "多说话人粘连对白应独立成段，同时单人逗号承接动作不得被拆断");

        String singleCommaTurn = "“走吧，”他顿了顿，“天黑了。”";
        assertEquals(singleCommaTurn, ChapterReviseService.normalizeMultiSpeakerPatchReplacement(singleCommaTurn));

        String singleIntro = "他推开木门。“来了。”他低声道。";
        assertEquals(singleIntro, ChapterReviseService.normalizeMultiSpeakerPatchReplacement(singleIntro));

        String original = "事件A发生。小陈把旧信递过去。事件B随后发生。";
        String rawPatchJson = "{\"patches\":[{\"anchor\":\"小陈把旧信递过去。\","
                + "\"replacement\":\"小陈把旧信递过去。“信件完好。”小陈说。“我放盒底了。”李四接过信，“等天亮再看。”\"}]}";
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(rawPatchJson);

        ChapterReviseService.ReviseResult result = patchService().revise(
                storyVO(), planItem(), original,
                List.of(blockingIssue()), null, null, emptyStyleStat(), 1, null);

        assertTrue(result.decision().isAccepted());
        assertEquals("事件A发生。小陈把旧信递过去。\n\n“信件完好。”小陈说。\n\n“我放盒底了。”李四接过信，“等天亮再看。”事件B随后发生。",
                result.revisedContent().getContent());
        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        assertTrue(captor.getValue().getUserPrompt().contains("让不同说话人的对白各自独立成段"));
    }

    @Test
    void dialogueContextWindowLocatesMultipleOccurrencesAndEllipsisEvidence() {
        String multiBody = "清晨小陈刚踏进值房。\n\n"
                + "他把铜盒推到桌心：“这单生意你到底做不做？”\n\n"
                + "管事捏着算盘没立刻回话。\n\n"
                + "午后转到北仓后巷。\n\n"
                + "他把铜盒推到桌心：“这单生意你到底做不做？”\n\n"
                + "后巷外传来三声梆子响。\n\n"
                + "旁人递过来一份盖印货单，落款写着天明前核验完成。";
        ChapterIssueEntity repeatIssue = ChapterIssueEntity.builder()
                .dimension("aesthetic").severity("BLOCKING")
                .evidence("“这单生意你到底做不做？”")
                .description("跨章对白逐字重复")
                .build();
        ChapterIssueEntity ellipsisIssue = ChapterIssueEntity.builder()
                .dimension("aesthetic").severity("BLOCKING")
                .evidence("旁人递过来……天明前核验完成")
                .description("对白节奏需理顺")
                .build();

        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(REWRITE_JSON);
        service.revise(storyVO(), planItem(), multiBody,
                List.of(repeatIssue, ellipsisIssue), null, null, emptyStyleStat(), 1, null);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.contains("【第 1 处（第 2 段）】"), "应标注第一处所在段落：" + prompt);
        assertTrue(prompt.contains("（后段）管事捏着算盘没立刻回话。"), prompt);
        assertTrue(prompt.contains("【第 2 处（第 5 段）】"), "应标注第二处所在段落：" + prompt);
        assertTrue(prompt.contains("（后段）后巷外传来三声梆子响。"), prompt);
        assertTrue(prompt.contains("旁人递过来一份盖印货单"), "带省略号 evidence 应通过字面片段回退定位话轮：" + prompt);
    }

    @Test
    void dialogueContextWindowPrioritizesJointEllipsisMatchBeyondTopThreeSingleFragmentHits() {
        String prefix = "“你把账本交出来，别逼我翻脸。”";
        String suffix = "今夜必须把旧账一次结清。";
        String original = prefix + "第1段旁白。\n\n"
                + prefix + "第2段旁白。\n\n"
                + prefix + "第3段旁白。\n\n"
                + prefix + "双方僵持半晌，屋檐滴水不断，" + suffix + "\n\n"
                + "第5段收尾。";
        String ellipsisEvidence = prefix + "……" + suffix;

        ChapterIssueEntity issue = ChapterIssueEntity.builder()
                .dimension("aesthetic").severity("BLOCKING")
                .evidence(ellipsisEvidence)
                .description("对白节奏冗余").build();
        when(llmGateway.complete(any(), any(LlmCall.class))).thenReturn(REWRITE_JSON);

        service.revise(storyVO(), planItem(), original,
                List.of(issue), null, null, emptyStyleStat(), 1, null);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(llmGateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.contains(suffix), "前3段仅含前半句时，真正同时命中前后两段的第4段必须被优先展示，不得被前3处截断：" + prompt);
    }

}
