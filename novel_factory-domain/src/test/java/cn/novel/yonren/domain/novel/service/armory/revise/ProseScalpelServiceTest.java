package cn.novel.yonren.domain.novel.service.armory.revise;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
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

    private static String longManuscript() {
        return ("苏尘踩着湿滑的青苔石棱往上摸了半丈，指腹蹭破了一层皮，血丝混着冷露渗进石缝。\n\n"
                + "他摸进那座积灰的石殿时，长明灯昏黄的火苗摇了两下。这并不是幻觉，而是真实的灵气波动。\n\n"
                + "刘全比苏尘早入药园一年，平日最爱在管事面前刷脸踩人。此刻他拿起桌上的半块干饼咬了一口，盯着苏尘冷笑。\n\n"
                + "“这株草带着金纹，你藏在篮底想混过去？”刘全把草往台上一拍。\n\n"
                + "苏尘拎起旁边一株正常青穗草搁到案上：“拿碗水来泡一泡，真金还是病纹一眼便知。”\n\n")
                + "院外山风灌进棚里，油灯晃出一圈昏影，苏尘收起药篮，转身往北屋走去。".repeat(32);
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
        assertTrue(prompt.contains("每条补丁先做删除测试"));
        assertTrue(prompt.contains("并做具体性测试"));
        assertTrue(prompt.contains("事实、证据、人物声口、关键停顿、伏笔或必要衔接"));
        assertTrue(prompt.contains("新增的判断、交换条件、情绪余波或人物取舍有叙事作用，应保留"));
        assertTrue(prompt.contains("“不是A，而是B / 并非A，而是B / 不再是A，而是B”：删去虚设的否定前半句，保留肯定内容 B"));
        assertTrue(prompt.contains("“是A，而不是B”：删去虚设的否定后半句，保留肯定内容 A"));
        assertTrue(prompt.contains("“不是A，是B”“不是A。是B。”“不是A，不是B，是C”“不像A，更像B”“没有立刻A，而是B / 并未立刻A，而是B”"));
        assertTrue(prompt.contains("紧接着对白又复述同一原理"));
        assertTrue(prompt.contains("行内用双破折号/单破折号插入的物品用途注解"));
        assertTrue(prompt.contains("首次交代的用途、来源、能力、因果或伏笔须保留"));
        assertFalse(prompt.contains("【本章机械定位的高频重复句式"));
    }

    @Test
    void skipsDeletingUniqueDashAsideAndAppliesRedundantAsideDeletion() {
        String original = "炭条专门画图用。\n\n刘全把炭条——专门画图用——塞进衣袖。\n\n"
                + "星盘里忽然传来一声叹息——那是师父留在星盘里的神念。\n\n" + longManuscript();
        LlmGateway gateway = (module, call) -> """
                {"patches":[
                  {"anchor":"那是师父留在星盘里的神念","replacement":""},
                  {"anchor":"——专门画图用——","replacement":""}
                ]}
                """;

        String trimmed = new ProseScalpelService(gateway, enabledProps(8)).trim(new StoryVO.Module(), item(), original, 1);

        assertEquals(original.replace("——专门画图用——", ""), trimmed);
    }

    @Test
    void injectsMechanicalStyleFindingsIntoPromptWhenOverused() {
        LlmGateway gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn("{\"patches\":[]}");
        String overloaded = ("他不是怕了，是手腕发麻。不是毒，是雾气。不是风。是脚步。\n\n"
                + "刀锋像冰一样冷，声音像铁一样沉，雾气像水一样涌过来，影子像鬼一样晃。\n\n"
                + "他在门口等了五息，停了三息，又过了半息才推门。\n\n") + longManuscript();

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
        String tail = "院外山风灌进棚里，油灯晃出一圈昏影，苏尘收起药篮，转身往北屋走去。".repeat(32);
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
    void rejectsChangesInsideQuotesWhileKeepingSafeNarrationPatch() {
        LlmGateway gateway = mock(LlmGateway.class);
        String dialogue = "守卫道：\u201c不是内鬼，不是逃兵，是巡夜人。\n\n\n"
                + "　　\u201c他昨天也来过。\u201d\n\n她回道：『请先核对封条。』\n\n"
                + "访客低声说：‘还没找到钥匙。’\n\n";
        when(gateway.complete(any(), any())).thenReturn("""
                {"patches":[
                  {"anchor":"不是内鬼，不是逃兵，","replacement":""},
                  {"anchor":"请先核对","replacement":"核对"},
                  {"anchor":"还没找到钥匙","replacement":"找到钥匙"},
                  {"anchor":"刘全比苏尘早入药园一年，平日最爱在管事面前刷脸踩人。","replacement":""}
                ]}
                """);

        String trimmed = new ProseScalpelService(gateway, enabledProps(8))
                .trim(new StoryVO.Module(), item(), dialogue + longManuscript(), 1);

        assertNotNull(trimmed);
        assertTrue(trimmed.startsWith(dialogue));
        assertFalse(trimmed.contains("平日最爱在管事面前刷脸踩人"));
    }

    @Test
    void acceptsShortDraftShrinkByItsOwnRatioButStillRejectsExcessiveTrim() {
        LlmGateway gateway = mock(LlmGateway.class);
        String anchor = "巷口的积水映出灯影，年轻人收起药篮，沿着石阶慢慢往北屋走去。";
        String original = anchor + "院外风穿过棚柱，湿苔贴在石缝里，他回头看了一眼才推门。";
        assertTrue(original.length() < 100);
        when(gateway.complete(any(), any())).thenReturn(
                "{\"patches\":[{\"anchor\":" + com.alibaba.fastjson2.JSON.toJSONString(anchor)
                        + ",\"replacement\":\"年轻人收起药篮，沿着石阶慢慢往北屋走去。\"}]}");

        String trimmed = new ProseScalpelService(gateway, enabledProps(1))
                .trim(new StoryVO.Module(), item(), original, 1);
        assertNotNull(trimmed);
        assertTrue(trimmed.contains("年轻人收起药篮"));
        assertFalse(trimmed.contains("巷口的积水映出灯影"));
        assertTrue(trimmed.length() >= original.length() * 0.8);
        assertTrue(trimmed.length() < cn.novel.yonren.domain.novel.service.armory.quality.ChapterLengthPolicy.COLLAPSE_FLOOR_CHARACTERS);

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
        String filler = "院外山风穿过廊下石灯，苏尘拎起药篮走进西厢屋里。".repeat(33);
        String original = fluff + fluff + fluff + filler;
        assertTrue(cn.novel.yonren.domain.novel.service.armory.quality.ChapterLengthPolicy
                .effectiveCharacterCount(original) >= 800);
        when(gateway.complete(any(), any())).thenReturn(
                "{\"patches\":[{\"anchor\":" + com.alibaba.fastjson2.JSON.toJSONString(fluff + fluff)
                        + ",\"replacement\":\"\"}]}");

        // 删后约占原稿 90%（高于 80% 比例），但已跌破 800 字坍缩线，必须拒收
        assertNull(new ProseScalpelService(gateway, enabledProps(1))
                .trim(new StoryVO.Module(), item(), original, 1));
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
    void rejectsEqualLengthRewriteWhileAllowingPunctuationFix() {
        String original = "他拿起桌上旧灯盏准备出门。\n\n" + longManuscript();
        LlmGateway gateway = (module, call) -> """
                {"patches":[
                  {"anchor":"他拿起桌上旧灯盏准备出门。","replacement":"她放下手里新瓷碗转身离去。"},
                  {"anchor":"刘全比苏尘早入药园一年，平日最爱在管事面前刷脸踩人。","replacement":""}
                ]}
                """;
        String trimmed = new ProseScalpelService(gateway, enabledProps(8))
                .trim(new StoryVO.Module(), item(), original, 1);

        assertNotNull(trimmed);
        assertTrue(trimmed.contains("他拿起桌上旧灯盏准备出门。"), "等长替换剧情句必须被只删不扩锁拦下");
        assertFalse(trimmed.contains("她放下手里新瓷碗转身离去。"));
    }

    @Test
    void skipsSinglePatchCrossingEightyPercentFloorWhileKeepingEarlierPatches() {
        String safeFluff = "刘全比苏尘早入药园一年，平日最爱在管事面前刷脸踩人。";
        String hugeChunk = "刘全蹲在药棚西侧晒艾草，苏尘低头查看炭火，风吹青麻绳窸窣作响。".repeat(25);
        String original = safeFluff + "\n\n" + hugeChunk;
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
    }
}
