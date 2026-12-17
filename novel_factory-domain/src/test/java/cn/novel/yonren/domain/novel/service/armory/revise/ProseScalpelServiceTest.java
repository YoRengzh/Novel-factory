package cn.novel.yonren.domain.novel.service.armory.revise;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.quality.ChapterLengthPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.ChapterTextMetrics;
import cn.novel.yonren.domain.novel.service.armory.quality.DialogueRatioPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.ParagraphStructurePolicy;
import cn.novel.yonren.types.enums.ModelScene;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ProseScalpelServiceTest {

    private static final String OVERUSED_TIMINGS = "他在门口等了五息，停了三息，又过了半息才推门。";

    private static String longManuscript() {
        return ("苏尘踩着湿滑的青苔石棱往上摸了半丈，指腹蹭破了一层皮，血丝混着冷露渗进石缝。\n\n"
                + "他摸进那座积灰的石殿时，长明灯昏黄的火苗摇了两下。这并不是幻觉，而是真实的灵气波动。\n\n"
                + "刘全比苏尘早入药园一年，平日最爱在管事面前刷脸踩人。此刻他拿起桌上的半块干饼咬了一口，盯着苏尘冷笑。\n\n"
                + "“这株草带着金纹，你藏在篮底想混过去？”刘全把草往台上一拍。\n\n"
                + "苏尘拎起旁边一株正常青穗草搁到案上：“拿碗水来泡一泡，真金还是病纹一眼便知。”\n\n")
                + "院外山风灌进棚里，油灯晃出一圈昏影，苏尘收起药篮，转身往北屋走去。".repeat(60);
    }

    private static ChapterPlanItemEntity item() {
        return ChapterPlanItemEntity.builder()
                .chapterNo(1)
                .characters(List.of("苏尘", "刘全"))
                .build();
    }

    private static StoryProperties enabledProps(int maxPatches) {
        StoryProperties props = new StoryProperties();
        props.getProseScalpel().setEnabled(true);
        props.getProseScalpel().setMaxPatches(maxPatches);
        return props;
    }

    @Test
    void trimsInsideParagraphsWithoutErasingScenesOrLeavingCutOffEndings() {
        String opening = "记录改了。\n\n副本已经寄出。\n\n她撤回申请。\n\n理由只有一条——合同到期。";
        LlmGateway gateway = (module, call) -> """
                {"patches":[
                  {"anchor":"记录改了。\\n\\n副本已经寄出。","replacement":""},
                  {"anchor":"她撤回申请。","replacement":""},
                  {"anchor":"合同到期。","replacement":""},
                  {"anchor":"刘全比苏尘早入药园一年，平日最爱在管事面前刷脸踩人。","replacement":""}
                ]}
                """;
        String edited = new ProseScalpelService(gateway, enabledProps(8))
                .trim(new StoryVO.Module(), item(), opening + "\n\n" + longManuscript(), 1);
        assertNotNull(edited);
        assertTrue(edited.startsWith(opening));
        assertFalse(edited.contains("平日最爱在管事面前刷脸踩人"));
    }

    @Test
    void returnsNullWithoutCallingLlmWhenDisabled() {
        LlmGateway gateway = mock(LlmGateway.class);
        StoryProperties props = new StoryProperties();
        ProseScalpelService service = new ProseScalpelService(gateway, props);

        assertNull(service.trim(new StoryVO.Module(), item(), longManuscript(), 1));
        verifyNoInteractions(gateway);
    }

    @Test
    void appliesShrinkPatchesRejectsExpansionAndToleratesBadAnchor() {
        LlmGateway gateway = mock(LlmGateway.class);
        String original = longManuscript();
        when(gateway.complete(any(), any())).thenReturn("""
                {
                  "patches": [
                    {
                      "anchor": "这并不是幻觉，而是真实的灵气波动。",
                      "replacement": "掌心那股灵气波动清清楚楚。"
                    },
                    {
                      "anchor": "刘全比苏尘早入药园一年，平日最爱在管事面前刷脸踩人。",
                      "replacement": ""
                    },
                    {
                      "anchor": "油灯晃出一圈昏影",
                      "replacement": "尝试强行扩写一整段完全多余的话来破坏只删不扩铁律，这段话明显比原来的锚点长出很多很多。"
                    },
                    {
                      "anchor": "原文里根本不存在的锚点句",
                      "replacement": ""
                    }
                  ]
                }
                """);

        ProseScalpelService service = new ProseScalpelService(gateway, enabledProps(8));
        String trimmed = service.trim(new StoryVO.Module(), item(), original, 1);

        assertNotNull(trimmed);
        assertTrue(trimmed.contains("掌心那股灵气波动清清楚楚。"));
        assertFalse(trimmed.contains("这并不是幻觉，而是"));
        assertFalse(trimmed.contains("平日最爱在管事面前刷脸踩人"));
        assertFalse(trimmed.contains("尝试强行扩写"), "扩写补丁必须被长度锁丢弃");
        assertTrue(trimmed.contains("油灯晃出一圈昏影"));
        assertTrue(trimmed.contains("苏尘") && trimmed.contains("刘全"));

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(gateway).complete(any(), captor.capture());
        assertEquals(0.2, captor.getValue().getTemperature());
        assertEquals(ModelScene.PARAGRAPH_AUDIT, captor.getValue().getScene());
        assertNull(captor.getValue().getMaxTokens());
    }

    @Test
    void promptKeepsAffirmedClauseInBothContrastDirections() {
        LlmGateway gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn("{\"patches\":[]}");
        ProseScalpelService service = new ProseScalpelService(gateway, enabledProps(8));

        service.trim(new StoryVO.Module(), item(), longManuscript(), 1);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(gateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.contains("每条补丁先做删除与必要性测试"));
        assertTrue(prompt.contains("并做具体性测试"));
        assertTrue(prompt.contains("事实、证据、人物声口、关键停顿、伏笔或必要衔接"));
        assertTrue(prompt.contains("有新决策或情绪余波的句子保留"));
        assertTrue(prompt.contains("上帝旁白与破折号注解"));
        assertTrue(prompt.contains("人物自我解释动机与否定转折套话"));
        assertTrue(prompt.contains("连续机械动作引导与扎堆微动作套话"));
        assertTrue(prompt.contains("严禁改动任何引号内的对白文字"));
        assertTrue(prompt.contains("紧接对白、只复述同一原理的旁白可精简"));
        assertTrue(prompt.contains("贴身心理、记忆与认知反差、情绪余波、潜台词和配角的真实质疑不是解释腔"));
        assertTrue(prompt.contains("只有否定项是虚设、转折不承载真实判断时"));
        assertTrue(prompt.contains("拿不准是否冗余，就保留原稿"));
        assertFalse(prompt.contains("【本章机械定位的高频重复句式"));
    }

    @Test
    void allowsDeletingRedundantOrAsideDashesNowThatInlineAsideLockIsRemoved() {
        String original = "旧怀表里忽然传来一声轻响——那是老师父留下的机关暗扣。\n\n"
                + "刘全把炭条——专门画图用——塞进衣袖。\n\n" + longManuscript();
        LlmGateway gateway = (module, call) -> """
                {"patches":[
                  {"anchor":"——专门画图用——","replacement":""},
                  {"anchor":"——那是老师父留下的机关暗扣","replacement":""}
                ]}
                """;

        String trimmed = new ProseScalpelService(gateway, enabledProps(8)).trim(new StoryVO.Module(), item(), original, 1);

        assertNotNull(trimmed);
        assertFalse(trimmed.contains("——专门画图用——"));
        assertFalse(trimmed.contains("那是老师父留下的机关暗扣"));
    }

    @Test
    void injectsMechanicalStyleFindingsIntoPromptWhenOverused() {
        LlmGateway gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn("{\"patches\":[]}");
        String overloaded = ("他不是怕了，是手腕发麻。不是毒，是雾气。不是风。是脚步。\n\n"
                + "刀锋像冰一样冷，声音像铁一样沉，雾气像水一样涌过来，影子像鬼一样晃。月光像银粉洒落，脚步像急鼓一样响。\n\n"
                + OVERUSED_TIMINGS + "\n\n") + longManuscript();

        new ProseScalpelService(gateway, enabledProps(8)).trim(new StoryVO.Module(), item(), overloaded, 2);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(gateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.contains("【本章机械定位的高频重复句式"));
        assertTrue(prompt.contains("否定转折候选"));
        assertTrue(prompt.contains("明喻候选"));
        assertTrue(prompt.contains("按息计时候选"));
    }

    @Test
    void onlyInjectsOverusedMechanicalStyleFamiliesWithoutFlaggingNormalSentences() {
        LlmGateway gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn("{\"patches\":[]}");
        String onlyBreathOverused = ("他不是胆小，是没带武器。油灯下的火光像豆子一样晃了晃。\n\n"
                + "他在门口等了五息，停了三息，又过了半息才推门。\n\n") + longManuscript();

        new ProseScalpelService(gateway, enabledProps(8)).trim(new StoryVO.Module(), item(), onlyBreathOverused, 2);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(gateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.contains("按息计时候选"));
        assertTrue(prompt.contains("超标按“息”计时"));
        assertFalse(prompt.contains("否定转折候选"));
        assertFalse(prompt.contains("明喻候选"));
        assertFalse(prompt.contains("邻近扎堆明喻"));
        assertFalse(prompt.contains("超标明喻"));
        assertFalse(prompt.contains("超标否定转折"));
    }

    @Test
    void flagsClosestSimilesOnlyWhenClusterReachesThreshold() {
        LlmGateway gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn("{\"patches\":[]}");
        String clusteredOnly = "刀锋像冰一样冷。声音像铁一样沉。眼神像鹰一样锐。\n\n"
                + longManuscript()
                + "院外山风灌进棚里，油灯晃出一圈昏影，苏尘收起药篮，转身往北屋走去。".repeat(20);

        new ProseScalpelService(gateway, enabledProps(8)).trim(new StoryVO.Module(), item(), clusteredOnly, 3);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(gateway).complete(any(), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertTrue(prompt.contains("邻近扎堆明喻示例（3 处）"));
        assertTrue(prompt.contains("超标明喻"));
        assertFalse(prompt.contains("明喻候选示例"));
        assertFalse(prompt.contains("否定转折候选示例"));
        assertFalse(prompt.contains("按息计时候选示例"));
    }

    @Test
    void rejectsPatchesThatDropCharacterOrNumericFacts() {
        LlmGateway gateway = mock(LlmGateway.class);
        String original = "苏尘手里只有 1280 块灵石。\n\n" + longManuscript();
        when(gateway.complete(any(), any())).thenReturn("""
                {
                  "patches": [
                    {
                      "anchor": "苏尘手里只有 1280 块灵石。",
                      "replacement": "苏尘手里空空如也。"
                    }
                  ]
                }
                """);

        ProseScalpelService service = new ProseScalpelService(gateway, enabledProps(8));
        assertNull(service.trim(new StoryVO.Module(), item(), original, 1), "删掉关键数字必须被完整性锁拦回");
    }

    @Test
    void rejectsOverAggressiveTrimBelowEightyPercent() {
        LlmGateway gateway = mock(LlmGateway.class);
        String tail = "院外山风灌进棚里，油灯晃出一圈昏影，苏尘收起药篮，转身往北屋走去。".repeat(63);
        String original = "苏尘站在院里。\n\n" + tail + "\n\n刘全在门边看着。";
        when(gateway.complete(any(), any())).thenReturn(
                "{\"patches\":[{\"anchor\":" + com.alibaba.fastjson2.JSON.toJSONString(tail) + ",\"replacement\":\"\"}]}");

        ProseScalpelService service = new ProseScalpelService(gateway, enabledProps(8));
        assertNull(service.trim(new StoryVO.Module(), item(), original, 1), "删减超过20%篇幅必须回退保留原稿");
    }

    @Test
    void failsSoftWhenLlmThrowsOrReturnsMalformedJson() {
        LlmGateway gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any()))
                .thenThrow(new RuntimeException("timeout"))
                .thenReturn("not json at all");
        ProseScalpelService service = new ProseScalpelService(gateway, enabledProps(8));

        assertNull(service.trim(new StoryVO.Module(), item(), longManuscript(), 1));
        assertNull(service.trim(new StoryVO.Module(), item(), longManuscript(), 1));
    }

    @Test
    void skipsUnsafePatchThatDropsAnchorWhileKeepingSafeShrinkPatch() {
        LlmGateway gateway = mock(LlmGateway.class);
        String original = "苏尘手里攥着 1280 块下品灵石。\n\n" + longManuscript();
        when(gateway.complete(any(), any())).thenReturn("""
                {
                  "patches": [
                    {
                      "anchor": "苏尘手里攥着 1280 块下品灵石。",
                      "replacement": "苏尘攥着灵石。"
                    },
                    {
                      "anchor": "刘全比苏尘早入药园一年，平日最爱在管事面前刷脸踩人。",
                      "replacement": ""
                    }
                  ]
                }
                """);

        ProseScalpelService service = new ProseScalpelService(gateway, enabledProps(8));
        String trimmed = service.trim(new StoryVO.Module(), item(), original, 1);

        assertNotNull(trimmed);
        assertTrue(trimmed.contains("1280"), "破坏数字锚点的坏补丁应被单独跳过");
        assertFalse(trimmed.contains("平日最爱在管事面前刷脸踩人"), "同批安全去简历补丁应正常保留生效");
    }

    @Test
    void allowsLightDialoguePolishWhileRejectingBlankingOutDialogueAndUnsafeDeletes() {
        LlmGateway gateway = mock(LlmGateway.class);
        String dialogue = "守卫皱眉道：\u201c不是内鬼，是巡夜人。\u201d\n\n"
                + "她回道：『请先核对封条。』\n\n";
        when(gateway.complete(any(), any())).thenReturn("""
                {"patches":[
                  {"anchor":"守卫皱眉道：“不是内鬼，是巡夜人。”","replacement":"守卫摆手：“不是内鬼，是巡夜人。”"},
                  {"anchor":"她回道：『请先核对封条。』","replacement":"她沉声道：『先验明封条完好。』"},
                  {"anchor":"『请先核对封条。』","replacement":""},
                  {"anchor":"刘全比苏尘早入药园一年，平日最爱在管事面前刷脸踩人。","replacement":""}
                ]}
                """);

        String trimmed = new ProseScalpelService(gateway, enabledProps(8))
                .trim(new StoryVO.Module(), item(), dialogue + longManuscript(), 1);

        assertNotNull(trimmed);
        assertTrue(trimmed.contains("守卫摆手：“不是内鬼，是巡夜人。”"), "仅删改引号外动作引导语、对白原文不动应放行");
        assertTrue(trimmed.contains("她回道：『请先核对封条。』"), "改写引号内对白事实的补丁必须被拦截");
        assertTrue(trimmed.contains("『请先核对封条。』"), "整句删空对白引号的破坏补丁必须被拦截");
        assertFalse(trimmed.contains("平日最爱在管事面前刷脸踩人"));
    }

    @Test
    void acceptsShortDraftMechanicalExceptionButStillChecksItsShrinkRatio() {
        LlmGateway gateway = mock(LlmGateway.class);
        String anchor = "巷口的积水映出灯影，年轻人收起药篮，沿着石阶慢慢往北屋走去。";
        String original = anchor + "院外风穿过棚柱，湿苔贴在石缝里，他回头看了一眼才推门。\n\n" + OVERUSED_TIMINGS;
        assertTrue(original.length() < 100);
        assertTrue(ProseScalpelService.shouldAttemptTrim(original, new ChapterTextMetrics(), true));
        when(gateway.complete(any(), any())).thenReturn(
                "{\"patches\":[{\"anchor\":" + com.alibaba.fastjson2.JSON.toJSONString(anchor)
                        + ",\"replacement\":\"年轻人收起药篮，沿着石阶慢慢往北屋走去。\"}]}");

        String trimmed = new ProseScalpelService(gateway, enabledProps(1))
                .trim(new StoryVO.Module(), item(), original, 1);
        assertNotNull(trimmed);
        assertTrue(trimmed.contains("年轻人收起药篮"));
        assertFalse(trimmed.contains("巷口的积水映出灯影"));
        assertTrue(trimmed.length() >= original.length() * 0.8);
        assertTrue(trimmed.length() < ChapterLengthPolicy.COLLAPSE_FLOOR_CHARACTERS);

        when(gateway.complete(any(), any())).thenReturn(
                "{\"patches\":[{\"anchor\":" + com.alibaba.fastjson2.JSON.toJSONString(anchor)
                        + ",\"replacement\":\"年轻人离开。\"}]}");
        assertNull(new ProseScalpelService(gateway, enabledProps(1))
                .trim(new StoryVO.Module(), item(), original, 1));
    }

    @Test
    void rejectsTrimThatDragsNonCollapsedDraftBelowCollapseFloor() {
        LlmGateway gateway = mock(LlmGateway.class);
        String fluff = "这段事后解释其实完全多余，当时他只是把门板合严实了而已，并不需要再从头分析一遍来龙去脉。";
        String remaining = "院外山风穿过廊下石灯，苏尘拎起药篮走进西厢屋里。".repeat(34) + OVERUSED_TIMINGS;
        String original = fluff + "\n\n" + remaining;
        int originalChars = ChapterLengthPolicy.effectiveCharacterCount(original);
        int remainingChars = ChapterLengthPolicy.effectiveCharacterCount(remaining);
        assertTrue(originalChars >= ChapterLengthPolicy.COLLAPSE_FLOOR_CHARACTERS);
        assertTrue(remainingChars >= originalChars * 0.80 && remainingChars < ChapterLengthPolicy.COLLAPSE_FLOOR_CHARACTERS);
        when(gateway.complete(any(), any())).thenReturn(
                "{\"patches\":[{\"anchor\":" + com.alibaba.fastjson2.JSON.toJSONString(fluff)
                        + ",\"replacement\":\"\"}]}");

        assertNull(new ProseScalpelService(gateway, enabledProps(1))
                .trim(new StoryVO.Module(), item(), original, 1));
        verify(gateway).complete(any(), any());
    }

    @Test
    void normalizationMayTrimOutsideQuotesButNeverChangesQuotedText() {
        LlmGateway gateway = mock(LlmGateway.class);
        String dialogue = " \n“原对白。”\n\n";
        when(gateway.complete(any(), any())).thenReturn("""
                {"patches":[{"anchor":"刘全比苏尘早入药园一年，平日最爱在管事面前刷脸踩人。","replacement":""}]}
                """);

        String trimmed = new ProseScalpelService(gateway, enabledProps(1))
                .trim(new StoryVO.Module(), item(), dialogue + longManuscript(), 1);

        assertNotNull(trimmed);
        assertTrue(trimmed.contains("“原对白。”"));
        assertTrue(cn.novel.yonren.domain.novel.service.armory.quality.NarrativeStylePolicy
                .quotedTextUnchanged(dialogue + longManuscript(), trimmed));
        assertFalse(trimmed.contains("平日最爱在管事面前刷脸踩人"));
    }

    @Test
    void skipsPatchThatLeavesDanglingCommaWhileKeepingCleanPatch() {
        LlmGateway gateway = mock(LlmGateway.class);
        String original = longManuscript();
        when(gateway.complete(any(), any())).thenReturn("""
                {
                  "patches": [
                    {
                      "anchor": "血丝混着冷露渗进石缝。",
                      "replacement": ""
                    },
                    {
                      "anchor": "刘全比苏尘早入药园一年，平日最爱在管事面前刷脸踩人。",
                      "replacement": ""
                    }
                  ]
                }
                """);

        ProseScalpelService service = new ProseScalpelService(gateway, enabledProps(8));
        String trimmed = service.trim(new StoryVO.Module(), item(), original, 1);

        assertNotNull(trimmed);
        assertTrue(trimmed.contains("血丝混着冷露渗进石缝。"), "会留下逗号残段的补丁必须被跳过");
        assertFalse(trimmed.contains("平日最爱在管事面前刷脸踩人"), "正常整句删除补丁应保留生效");
    }

    @Test
    void repairedParagraphCannotOffsetNewDamageElsewhereInBatch() {
        LlmGateway gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn("""
                {"patches":[
                  {"anchor":"夜雾里看不太清他的表情，","replacement":"夜雾里看不太清他的表情。"},
                  {"anchor":"走进院子。","replacement":""},
                  {"anchor":"他望着灯火，","replacement":"他望着灯火。"},
                  {"anchor":"转身回屋。","replacement":""}
                ]}
                """);
        String original = "夜雾里看不太清他的表情，\n\n他拿起油灯，走进院子。\n\n他望着灯火，转身回屋。\n\n"
                + longManuscript();
        String edited = new ProseScalpelService(gateway, enabledProps(8))
                .trim(new StoryVO.Module(), item(), original, 2);
        assertNotNull(edited);
        assertTrue(edited.contains("夜雾里看不太清他的表情。"));
        assertTrue(edited.contains("他拿起油灯，走进院子。"));
        assertTrue(edited.contains("他望着灯火。\n\n"));
    }

    @Test
    void skipsPatchThatLeavesBrokenDurationClauseAndKeepsPromptGuard() {
        LlmGateway gateway = mock(LlmGateway.class);
        String original = "缓了两息，苏尘才撑着手臂坐起来。\n\n" + longManuscript();
        when(gateway.complete(any(), any())).thenReturn("""
                {
                  "patches": [
                    {
                      "anchor": "缓了两息，苏尘才撑着手臂坐起来。",
                      "replacement": "缓了，苏尘才撑着手臂坐起来。"
                    },
                    {
                      "anchor": "刘全比苏尘早入药园一年，平日最爱在管事面前刷脸踩人。",
                      "replacement": ""
                    }
                  ]
                }
                """);

        ProseScalpelService service = new ProseScalpelService(gateway, enabledProps(8));
        String trimmed = service.trim(new StoryVO.Module(), item(), original, 1);

        assertNotNull(trimmed);
        assertTrue(trimmed.contains("缓了两息，苏尘才撑着手臂坐起来。"), "删计时词留下的残缺动补短语必须被拒收");
        assertFalse(trimmed.contains("缓了，苏尘才撑着手臂坐起来。"));
        assertFalse(trimmed.contains("平日最爱在管事面前刷脸踩人"), "同批合格补丁应保留生效");

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(gateway).complete(any(), captor.capture());
        assertTrue(captor.getValue().getUserPrompt().contains("严禁删成“缓了，”“等了，”“停了，”这类缺少补语的残句"));
    }

    @Test
    void allowsModestSmoothingRewriteWithinBoundsWhileRejectingHeavyExpansion() {
        String original = "他放下桌上旧灯盏准备出门。\n\n"
                + "油灯晃出一圈昏影。\n\n" + longManuscript();
        LlmGateway gateway = (module, call) -> """
                {"patches":[
                  {"anchor":"他放下桌上旧灯盏准备出门。","replacement":"他吹熄桌边旧灯盏，拎包迈出门槛。"},
                  {"anchor":"油灯晃出一圈昏影。","replacement":"尝试强行扩写一整段完全多余的长段落来试探上限，这里加进了一连串冗长而与当前动作毫无关系的环境科普与心理总结文字。"},
                  {"anchor":"刘全比苏尘早入药园一年，平日最爱在管事面前刷脸踩人。","replacement":""}
                ]}
                """;
        String trimmed = new ProseScalpelService(gateway, enabledProps(8))
                .trim(new StoryVO.Module(), item(), original, 1);

        assertNotNull(trimmed);
        assertTrue(trimmed.contains("拎包迈出门槛。"), "温和微润顺句在 +40 字与比例上限内应放行");
        assertTrue(trimmed.contains("油灯晃出一圈昏影。"), "超限扩写补丁必须被拦截");
        assertFalse(trimmed.contains("尝试强行扩写"));
        assertFalse(trimmed.contains("平日最爱在管事面前刷脸踩人"));
    }

    @Test
    void skipsSinglePatchCrossingEightyPercentFloorWhileKeepingEarlierPatches() {
        String safeFluff = "刘全比苏尘早入药园一年，平日最爱在管事面前刷脸踩人。";
        String hugeChunk = "刘全蹲在药棚西侧晒艾草，苏尘低头查看炭火，风吹青麻绳窸窣作响。".repeat(65);
        String original = "苏尘在檐下劈柴。" + safeFluff + "\n\n" + hugeChunk + "苏尘递给刘全一把铲子。";
        LlmGateway gateway = (module, call) -> "{\"patches\":["
                + "{\"anchor\":" + com.alibaba.fastjson2.JSON.toJSONString(safeFluff) + ",\"replacement\":\"\"},"
                + "{\"anchor\":" + com.alibaba.fastjson2.JSON.toJSONString(hugeChunk) + ",\"replacement\":\"\"}"
                + "]}";

        String trimmed = new ProseScalpelService(gateway, enabledProps(8))
                .trim(new StoryVO.Module(), item(), original, 1);

        assertNotNull(trimmed, "超 80% 的单条大删补丁应仅自身被跳过，保留前面安全的去冗余补丁");
        assertFalse(trimmed.contains(safeFluff));
        assertTrue(trimmed.contains("刘全蹲在药棚西侧晒艾草"));
    }

    @Test
    void shouldTrim_skipsCleanProseAndTriggersOnExplanationSignals() {
        String clean = "苏尘推开北屋木门，灶台还留着半碗凉水。他把药篮放到条凳边，拿起铁勺舀了一瓢水倒进锅里。\n\n"
                + "刘全站在廊檐下咳嗽了一声：“今日的青穗草只剩三捆，你点清楚再入库。”".repeat(12);
        assertFalse(ProseScalpelService.shouldTrim(clean));
        assertTrue(ProseScalpelService.shouldTrim(clean + "\n\n这不是偶然，而是早就写好的圈套。"));
        assertTrue(ProseScalpelService.shouldTrim(clean + "\n\n他递过炭条——专门用来画阵纹用的——示意对方收下。"));
        assertTrue(ProseScalpelService.shouldTrim(clean + "\n\n局面 somehow 变得安静下来。"));
        String actionStreak = clean + "\n\n他挑眉看去：“怎么？”\n她低头拨弄茶杯：“账不对。”\n周贵手一顿：“哪笔？”";
        assertTrue(ProseScalpelService.shouldTrim(actionStreak), "连续三段动作+冒号+短台词必须触发刮油刀");
    }

    @Test
    void shortDraftDoesNotTrimForAnIsolatedCueOrForReactionWordsInsideDialogue() {
        LlmGateway gateway = mock(LlmGateway.class);
        StoryProperties props = enabledProps(8);
        ProseScalpelService service = new ProseScalpelService(gateway, props);
        ChapterTextMetrics metrics = new ChapterTextMetrics();

        for (String shortDraft : List.of("苏尘把账册搁在油灯旁。", "局面 somehow 变得安静下来。", "这意味着夜巡换了班。",
                "伙计念着戏文：“没吭声。没接话。手一顿。顿了顿。嘴角一扯。皱了皱眉。”")) {
            for (boolean gateBySignals : new boolean[]{false, true}) {
                props.getProseScalpel().setGateBySignals(gateBySignals);
                assertFalse(ProseScalpelService.shouldAttemptTrim(shortDraft, metrics, gateBySignals), shortDraft);
                assertNull(service.trim(new StoryVO.Module(), item(), shortDraft, 1));
            }
        }
        verifyNoInteractions(gateway);
    }

    @Test
    void usesEffectiveCharactersAndKeepsSignalToggleForNonShortDrafts() {
        String below = "灯".repeat(1799) + "。\n\n";
        String atThreshold = below + "油";
        assertFalse(ProseScalpelService.shouldAttemptTrim(below, null, false));
        assertTrue(ProseScalpelService.shouldAttemptTrim(atThreshold, null, false));
        assertFalse(ProseScalpelService.shouldAttemptTrim(atThreshold, null, true));
        assertTrue(ProseScalpelService.shouldAttemptTrim(atThreshold + " somehow。", null, true));
    }

    @Test
    void shouldTrim_triggersOnMechanicalReactionOveruseAndAdjacentParagraphReplay() {
        String base = "他把修配单据放在桌角，顺手倒了半杯温水。\n\n"
                + "街口有人推着自行车走过，车铃清脆地响了两声。";
        assertFalse(ProseScalpelService.shouldTrim(base), "正常干净短文本不得误触发");

        String reactionHeavy = base + "\n\n"
                + "老周没吭声。唐明也愣了一下。旁边学徒手一顿。\n\n"
                + "老周顿了顿，低头看账本。小吴没接话。唐明皱了皱眉，合上夹子。";
        assertTrue(ProseScalpelService.shouldTrim(reactionHeavy), "机械反应套话扎堆必须触发刮油刀");

        String replayHeavy = base + "\n\n"
                + "他把旧报纸仔细折好放到桌角，又搬了两本图册稳稳压在报纸上面。\n\n"
                + "灶间里传来水烧开的响声，锅盖微微跳动了一下。\n\n"
                + "他重新抽出那张旧报纸瞄了一眼，随后把报纸折好放回桌角，又压上两本图册。";
        assertTrue(ProseScalpelService.shouldTrim(replayHeavy), "邻近段落动作复读必须触发刮油刀");
        String fragmented = "屋檐落雨。\n水溅起。\n泥里多了脚印。\n狗叫了一声。\n隔壁响了门闩。\n石阶还亮着。\n她拢了拢衣袖。\n一辆车驶过去。";
        for (String shortDraft : List.of(reactionHeavy, replayHeavy, fragmented)) {
            assertTrue(ProseScalpelService.shouldAttemptTrim(shortDraft, null, false));
            assertTrue(ProseScalpelService.shouldAttemptTrim(shortDraft, null, true));
        }

        LlmGateway gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn("{\"patches\":[]}");
        ProseScalpelService service = new ProseScalpelService(gateway, enabledProps(8));
        service.trim(new StoryVO.Module(), item(), reactionHeavy, 1);
        service.trim(new StoryVO.Module(), item(), replayHeavy, 2);

        ArgumentCaptor<LlmCall> captor = ArgumentCaptor.forClass(LlmCall.class);
        verify(gateway, org.mockito.Mockito.times(2)).complete(any(), captor.capture());
        assertTrue(captor.getAllValues().get(0).getUserPrompt().contains("机械反应套话候选"));
        assertTrue(captor.getAllValues().get(1).getUserPrompt().contains("邻近动作复读候选"));
    }

    @Test
    void rejectsQuoteContentRewriteEvenWhenQuoteCountUnchangedButAllowsNarrationTrim() {
        String base = "他推门进去时桌边还点着半截油灯，\n\n" + "山风穿过长廊吹得木窗作响，他顺手把账册合上压在砚台底下。".repeat(20);
        String original = "周贵搓了搓手，低声道：“不是内鬼，是巡夜人。”\n\n" + base + "\n\n" + OVERUSED_TIMINGS;

        LlmGateway badGateway = (module, call) -> """
                {"patches":[{"anchor":"周贵搓了搓手，低声道：“不是内鬼，是巡夜人。”","replacement":"周贵沉声道：“内鬼就是巡夜人。”"}]}
                """;
        assertNull(new ProseScalpelService(badGateway, enabledProps(6))
                .trim(new StoryVO.Module(), item(), original, 1), "引号数不变但改动对白文字必须被拦截");

        LlmGateway goodGateway = (module, call) -> """
                {"patches":[{"anchor":"周贵搓了搓手，低声道：“不是内鬼，是巡夜人。”","replacement":"周贵道：“不是内鬼，是巡夜人。”"}]}
                """;
        String edited = new ProseScalpelService(goodGateway, enabledProps(6))
                .trim(new StoryVO.Module(), item(), original, 1);
        assertNotNull(edited, "仅删改引号外动作引导语、引号内对白逐字不变应放行");
        assertTrue(edited.contains("周贵道：“不是内鬼，是巡夜人。”"));
        assertFalse(edited.contains("搓了搓手"));
    }

    @Test
    void protectsInnerContrastAndSubtextInLongDraftWhileAcceptingSafePatch() {
        String subtext = "她把话咽了回去。他恐怕连这次道别也不肯听完。";
        String judgment = "她原以为刘全会替她遮掩，直到看见他袖口那块泥，才明白他刚从北门回来。";
        String original = String.join("\n\n", subtext, judgment, longManuscript());
        assertTrue(ChapterLengthPolicy.effectiveCharacterCount(original) >= 1800);
        LlmGateway gateway = (module, call) -> """
                {"patches":[
                  {"anchor":"%s","replacement":""},
                  {"anchor":"她原以为刘全会替她遮掩，","replacement":""},
                  {"anchor":"刘全比苏尘早入药园一年，平日最爱在管事面前刷脸踩人。","replacement":""}
                ]}
                """.formatted(subtext);

        String edited = new ProseScalpelService(gateway, enabledProps(8))
                .trim(new StoryVO.Module(), item(), original, 1);
        assertNotNull(edited);
        assertTrue(edited.contains(subtext));
        assertTrue(edited.contains(judgment));
        assertFalse(edited.contains("平日最爱在管事面前刷脸踩人"));
    }

    @Test
    void rejectsDeletingAWholeParagraphOfGenuineDoubtEvenAtLowDialogueRatio() {
        String doubt = "问的不是疼不疼，是为何从头到尾都不说。";
        String original = longManuscript() + "\n\n" + doubt;
        LlmGateway gateway = (module, call) -> """
                {"patches":[{"anchor":"%s","replacement":""}]}
                """.formatted(doubt);

        assertNull(new ProseScalpelService(gateway, enabledProps(1))
                .trim(new StoryVO.Module(), item(), original, 1));
    }

    @Test
    void rejectsCumulativeDialogueOverloadUsingTheGenreLimit() {
        String first = "这本账册当然是用来记账的。";
        String second = "门口那盏灯原是用来照明的。";
        String original = String.join("\n\n", "“你也在？”\n“我在等渡船。”\n“码头关了。”\n“那就等到开门。”\n“你要等谁？”\n“我答应过她。”\n“她来不了了。”",
                first, second, OVERUSED_TIMINGS, "山风吹得木窗作响，他伸手拢紧围巾。".repeat(50), "灯罩是用来挡风的。");
        String edited = original.replace(first, "");
        String twice = edited.replace(second, "");
        assertEquals(7.0 / 11, dialogueRatio(edited));
        assertTrue(ProseScalpelService.preservesDialogueRatio(original, edited, null));
        assertFalse(ProseScalpelService.preservesDialogueRatio(edited, twice, null));
        assertTrue(ProseScalpelService.preservesDialogueRatio(edited, twice, "romance"));
        assertFalse(ProseScalpelService.preservesDialogueRatio(twice, twice.replace("灯罩是用来挡风的。", ""), "romance"));
    }

    @Test
    void checksReparagraphedDialogueRatioOnPatchingAndFinalNormalization() {
        String anchor = "账册是专门记账用的。";
        String draft = "“册子呢？”\n\n“放在案上。”" + OVERUSED_TIMINGS
                + "石".repeat(420) + "。" + "瓦".repeat(420) + "。" + anchor;
        String before = draft + " ".repeat(900 - draft.length());
        String candidate = before.replace(anchor, "");
        assertEquals(DialogueRatioPolicy.ratioOf(before), DialogueRatioPolicy.ratioOf(candidate));
        assertFalse(DialogueRatioPolicy.ratioTooHigh(dialogueRatio(before), null));
        assertTrue(DialogueRatioPolicy.ratioTooHigh(dialogueRatio(candidate), null));
        LlmGateway gateway = (module, call) -> """
                {"patches":[{"anchor":"%s","replacement":""}]}
                """.formatted(anchor);
        ProseScalpelService service = new ProseScalpelService(gateway, enabledProps(1));
        assertNull(service.trim(new StoryVO.Module(), item(), before, 1));

        // 多出的空格让补丁稿仍能重排；采纳阶段剥掉空格却会把对白占比抬到 1，应只保留原补丁稿。
        String padding = " ".repeat(anchor.length());
        String edited = service.trim(new StoryVO.Module(), item(), before + padding, 1);
        assertEquals(candidate + padding, edited);
        assertFalse(DialogueRatioPolicy.ratioTooHigh(dialogueRatio(edited), null));
    }

    private static double dialogueRatio(String content) {
        return DialogueRatioPolicy.ratioOf(ParagraphStructurePolicy.reparagraph(content));
    }

    @Test
    void enforcesChapterCeilingOfOnePointZeroEightAcrossMultipleValidPatches() {
        String seg1 = "苏尘沿着石阶走进前院西侧厢房门口，把竹篮轻轻搁在青石台阶上，抬头确认檐角铜铃没有被人动过位置，随后才伸手推门。";
        String seg2 = "刘全站在木架旁边清点晾晒好的青穗草，听见门口鞋底蹭过碎石的声音，慢悠悠转过半个身子，打量着刚进屋来的外门杂役。";
        String seg3 = "灶间里的老赵头正往陶罐里添冷水，见两人迎面站着谁也没先开口，便用木勺敲了敲锅沿，示意赶紧把今天的草药搬去东棚。";
        String tail = "风吹过药棚北窗下的长条凳，几张泛黄的出入签被吹得微微翻起一角，又落回原地。";
        String original = String.join("\n\n", seg1, seg2, seg3, tail, OVERUSED_TIMINGS);
        int origEff = ChapterLengthPolicy.effectiveCharacterCount(original);

        // 三段各约 60 字，各增加 12 字（单条 ≤ anchor.length() + 12 的单条放行线），但合计增加 36 字 > 8% 全章上限
        LlmGateway gateway = (module, call) -> "{\"patches\":["
                + "{\"anchor\":" + com.alibaba.fastjson2.JSON.toJSONString(seg1) + ",\"replacement\":"
                + com.alibaba.fastjson2.JSON.toJSONString(seg1 + "接着侧身进了屋里。") + "},"
                + "{\"anchor\":" + com.alibaba.fastjson2.JSON.toJSONString(seg2) + ",\"replacement\":"
                + com.alibaba.fastjson2.JSON.toJSONString(seg2 + "手里还捏着半截麻绳。") + "},"
                + "{\"anchor\":" + com.alibaba.fastjson2.JSON.toJSONString(seg3) + ",\"replacement\":"
                + com.alibaba.fastjson2.JSON.toJSONString(seg3 + "免得耽误下午煎药时辰。") + "}"
                + "]}";

        String edited = new ProseScalpelService(gateway, enabledProps(6))
                .trim(new StoryVO.Module(), item(), original, 1);
        assertNotNull(edited, "前几条安全微调可落地，越过全章 1.08 倍上限的后续补丁应被截停");
        int editedEff = ChapterLengthPolicy.effectiveCharacterCount(edited);
        assertTrue(edited.contains("接着侧身进了屋里。"));
        assertTrue(editedEff <= (int) Math.ceil(origEff * 1.08),
                "全章有效字不得超过 1.08 倍上限，实际 " + editedEff + " vs 上限 " + Math.ceil(origEff * 1.08));
        assertFalse(edited.contains("免得耽误下午煎药时辰"), "触发超限的第 3 条补丁应被拦截");
    }
}
