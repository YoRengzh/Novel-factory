package cn.novel.yonren.domain.novel.service.armory;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.config.PromptBudgetProperties;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptContext;
import cn.novel.yonren.domain.novel.model.valobj.prompt.PromptRule;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import cn.novel.yonren.domain.novel.service.armory.llm.ModelFallbackChain;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ChapterSummaryService;
import cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowPriorityService;
import cn.novel.yonren.domain.novel.service.armory.memory.RollingOutlineService;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import cn.novel.yonren.domain.novel.service.armory.node.ValidateUserInputNode;
import cn.novel.yonren.domain.novel.service.armory.plan.ChapterPlanChecks;
import cn.novel.yonren.domain.novel.service.armory.plan.ChapterPlanPromptService;
import cn.novel.yonren.domain.novel.service.armory.plan.ContinuityRhythmPolicy;
import cn.novel.yonren.domain.novel.service.armory.prompt.PromptBudgetGuard;
import cn.novel.yonren.domain.novel.service.armory.prompt.PromptBuilder;
import cn.novel.yonren.domain.novel.service.armory.prompt.PromptRuleFileLoader;
import cn.novel.yonren.domain.novel.service.armory.prompt.strategy.AntiAiToneStrategy;
import cn.novel.yonren.domain.novel.service.armory.prompt.strategy.HardConstraintStrategy;
import cn.novel.yonren.domain.novel.service.armory.prompt.strategy.PlotStructureStrategy;
import cn.novel.yonren.domain.novel.service.armory.writer.WriterChapterContext;
import cn.novel.yonren.domain.novel.service.armory.writer.WriterContextAssembler;
import cn.novel.yonren.types.enums.ModelScene;
import cn.novel.yonren.types.enums.PromptScene;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 单轨精简架构核心行为契约测试：
 * 1. 蓝图与章纲软引导（无后 6 章禁写与伏笔排期封锁）；
 * 2. 摘要覆盖式 stateSnapshot 单源核销、客观起始章号继承、引号事实入账与回滚零污染；
 * 3. WriterContextAssembler 消费快照时不重复拼接旧流水账；
 * 4. ModelFallbackChain 兜底不突破主场景上限且保持关思考；
 * 5. ValidateUserInputNode 放宽非必填与 StoryCommandAssembler 内嵌主要人物防呆拆分。
 */
class UnifiedWritingFlowTest {

    @Test
    void planPromptInjectsBlueprintAsSoftReferenceWithoutBlockingFutureChapters() {
        var memory = new ChapterMemoryService(new ForeshadowPriorityService());
        var promptService = new ChapterPlanPromptService();
        ReflectionTestUtils.setField(promptService, "chapterMemoryService", memory);
        ReflectionTestUtils.setField(promptService, "promptBudgetGuard", new PromptBudgetGuard(new PromptBudgetProperties()));
        ReflectionTestUtils.setField(promptService, "rollingOutlineService", new RollingOutlineService());
        ReflectionTestUtils.setField(promptService, "storyMemoryService", mock(StoryMemoryService.class));
        var blueprint = StageBlueprintEntity.builder()
                .stageNo(1).startChapter(1).endChapter(10)
                .stageGoal("查明账房漏洞并稳住商号")
                .suspenseLadder(List.of("毫无察觉", "发现账页异常", "当众对质"))
                .mainLineByChapter(List.of(
                        new StageBlueprintEntity.MainLineBeat(1, "清点旧账发现差额"),
                        new StageBlueprintEntity.MainLineBeat(2, "核对货栈收据"),
                        new StageBlueprintEntity.MainLineBeat(3, "追查印鉴去向"),
                        new StageBlueprintEntity.MainLineBeat(4, "当面质询掌柜")))
                .build();
        var ctx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContext("商号悬疑设定")
                .stageBlueprint(blueprint)
                .chapterSummaries(List.of())
                .build();

        String prompt = promptService.buildPlanPrompt(ctx, 2, 2, blueprint, false, null, null);

        assertTrue(prompt.contains("参考第2章：核对货栈收据"), "单章规划应看到本章蓝图软参考");
        assertTrue(prompt.contains("参考第3章：追查印鉴去向"), "应给出邻近后章供顺势推进参考");
        assertFalse(prompt.contains("不要将下列内容写进本段"), "不得把后几章里程碑当禁写清单");
        assertFalse(prompt.contains("本段不得兑现"), "不得注入伏笔排期硬封锁");
        assertFalse(prompt.contains("蓝图逐字对表"), "不得要求逐字照抄蓝图");
    }

    @Test
    void stateSnapshotOverwritesResolvedItemsInheritsStartedChapterAndRollsBackCleanly() {
        var gateway = mock(LlmGateway.class);
        var summaryService = new ChapterSummaryService(gateway);
        var memory = new ChapterMemoryService(new ForeshadowPriorityService());

        String ch1Body = "林掌柜低声说：“明日先核对库房旧单，别急着签字。”阿青点头应下。";
        String ch2Body = "次日清晨，阿青把核对完毕的库房旧单拍在桌上，确认少了三十两银子，随即转头去查印章下落。";

        when(gateway.complete(any(), any(LlmCall.class)))
                .thenReturn("""
                        {
                          "summary": "第1章林掌柜叮嘱阿青先核对库房旧单再签字。",
                          "timePoint": "秋月初一傍晚",
                          "characterStates": [{"name":"林掌柜","status":"决定明日核对旧单","evidence":"明日先核对库房旧单"}],
                          "stateSnapshot": {
                            "currentTime": "秋月初一傍晚",
                            "currentPlace": "账房",
                            "openThreads": [
                              {"title":"核对库房旧单","status":"待次日清点","startedChapter":1},
                              {"title":"追查印章下落","status":"尚无头绪","startedChapter":1}
                            ],
                            "resolvedMilestones": [],
                            "knownFacts": ["签字前需先核对库房旧单"],
                            "characterSnapshots": [
                              {"name":"林掌柜","state":"谨慎观望，待核旧单","knows":"尚未查账"},
                              {"name":"账房老陈","state":"在后院休息","knows":"不知林掌柜起疑"}
                            ]
                          }
                        }
                        """)
                .thenReturn("""
                        {
                          "summary": "第2章阿青查明旧单少了三十两银子，开始追查印章下落。",
                          "timePoint": "秋月初二清晨",
                          "continuityConflicts": ["未见冲突，但须注意银两差额固定为三十两"],
                          "stateSnapshot": {
                            "currentTime": "秋月初二清晨",
                            "currentPlace": "库房",
                            "openThreads": [
                              {"title":"追查印章下落","status":"已查明差额三十两，正查用印记录"}
                            ],
                            "resolvedMilestones": ["完成库房旧单核对并确认差额三十两"],
                            "knownFacts": ["库房旧单实少三十两银子"],
                            "characterSnapshots": [
                              {"name":"林掌柜","state":"已确认账目少三十两，转查印章","knows":"旧单核对已完成"}
                            ]
                          }
                        }
                        """);

        var storyVO = new StoryVO();
        storyVO.setModule(new StoryVO.Module());
        var item1 = ChapterPlanItemEntity.builder().chapterNo(1).title("疑账").goal("起疑").build();
        var item2 = ChapterPlanItemEntity.builder().chapterNo(2).title("核单").goal("查明差额").build();

        ChapterSummaryEntity s1 = summaryService.summarizeWithDiagnostics(
                storyVO, item1, ch1Body, 1, null, List.of(), List.of(), null).summary();
        // 对白引号内逐字命中的事实不再被机械归零拦截
        assertEquals(1, s1.getCharacterStates().size(), "对白内逐字命中的事实应正常入账");

        ChapterSummaryEntity s2 = summaryService.summarizeWithDiagnostics(
                storyVO, item2, ch2Body, 2, null, List.of(), List.of(s1), null).summary();
        assertNotNull(s2.getStateSnapshot());
        // 已核销旧待办不再残留在 openThreads，延续未决事项自动继承客观 startedChapter=1
        assertEquals(1, s2.getStateSnapshot().getOpenThreads().size());
        assertEquals("追查印章下落", s2.getStateSnapshot().getOpenThreads().get(0).getTitle());
        assertEquals(1, s2.getStateSnapshot().getOpenThreads().get(0).getStartedChapter());
        // 未在 ch2 出场的账房老陈被自动保留，出场的林掌柜被覆盖核销旧待办
        String renderedCh3Writer = memory.renderCurrentStateSnapshot(List.of(s1, s2), List.of("林掌柜", "账房老陈"), false);
        String renderedCh3Plan = memory.renderCurrentStateSnapshot(List.of(s1, s2), List.of("林掌柜", "账房老陈"), true);
        assertTrue(renderedCh3Writer.contains("已确认账目少三十两"), "出场人物旧待办必须被覆盖核销：" + renderedCh3Writer);
        assertFalse(renderedCh3Writer.contains("谨慎观望，待核旧单"), "已核销旧状态不得继续残留：" + renderedCh3Writer);
        assertTrue(renderedCh3Writer.contains("账房老陈"), "未出场人物快照应自动保留：" + renderedCh3Writer);
        assertFalse(renderedCh3Writer.contains("第1章起"), "写手态不展示章节编号元信息");
        assertTrue(renderedCh3Plan.contains("第1章起，已跨2章"), "规划态未决事项应客观展示起始章号：" + renderedCh3Plan);

        // 写手装配器检测到 stateSnapshot 后不再重复拼接旧流水账
        var item3 = ChapterPlanItemEntity.builder()
                .chapterNo(3).title("查印").goal("查印章")
                .schemaVersion(2)
                .characters(List.of("林掌柜"))
                .scenes(List.of(new ScenePlan("s3-1", List.of("林掌柜"), "查用印簿", "簿册上锁",
                        List.of(), "打开簿册", "推进", List.of(), "账房", "上午")))
                .build();
        var writerPlan = WriterContextAssembler.assemble(item3, List.of(s1, s2),
                new WriterChapterContext(Set.of(), "", "", renderedCh3Writer, "", "", "", "", "", "", null, List.of()), 0);
        String writerText = writerPlan.sections().get(0).render();
        assertTrue(writerText.contains("【当前故事状态"));
        assertFalse(writerText.contains("【本章开始前的人物状态·场内新证据可以更新它】"),
                "已提供覆盖式状态快照时，不得重复注入旧流水账人物状态");

        // 回滚到第 1 章（仅剩 s1）：第 2 章的新增事实彻底消失，零未来污染
        String rolledBack = memory.renderCurrentStateSnapshot(List.of(s1), List.of("林掌柜"), false);
        assertTrue(rolledBack.contains("核对库房旧单"));
        assertFalse(rolledBack.contains("三十两银子"), "回滚后不得串入未来章节状态");
    }

    @Test
    void fallbackChainNeverExceedsPrimaryMaxTokensAndRespectsThinkingDisabled() {
        var primary = new StoryVO.Module.ChatModel();
        primary.setModel("qwen3.7-plus");
        primary.setMaxTokens(4096L);
        primary.setEnableThinking(false);

        var fallback = new StoryVO.Module.ChatModel();
        fallback.setModel("deepseek-v4.1-flash");
        fallback.setMaxTokens(100000L);
        fallback.setEnableThinking(true);

        var module = new StoryVO.Module();
        module.setFallbackModel(fallback);

        List<StoryVO.Module.ChatModel> chain = ModelFallbackChain.build(module, ModelScene.CHAPTER_SUMMARY, primary);
        assertEquals(2, chain.size());
        assertEquals(4096L, chain.get(1).getMaxTokens(), "兜底模型输出上限不得突破主场景上限");
        assertEquals(Boolean.FALSE, chain.get(1).getEnableThinking(), "主场景关闭思考时兜底必须保持关闭思考");
    }

    @Test
    void relaxedValidationAllowsMinimalInputAndSplitsEmbeddedCharacters() {
        var story = StoryContextEntity.builder()
                .novel_title("旧巷奇谈")
                .outline("主角在旧巷发现一本缺页日记，逐步查清往事。")
                .protagonist("沈川，二十岁，书铺学徒。\n主要人物: 陆掌柜（男，书铺老板）；阿宁（女，邻街茶童）。")
                .chapterCount(5)
                .build();
        var cmd = ArmoryCommandEntity.builder().storyContextEntity(story).build();

        // 仅填书名 + 大纲 + 章数即可通过校验，不再强求题材/风格/读者/视角/语气全填
        var validator = new ValidateUserInputNode();
        var nextNode = mock(cn.novel.yonren.domain.novel.service.armory.node.BuildStoryContextNode.class);
        ReflectionTestUtils.setField(validator, "buildStoryContextNode", nextNode);
        assertDoesNotThrow(() -> validator.doApply(cmd, DefaultArmoryFactory.DynamicContext.builder().build()));

        // 通用防呆拆分内嵌在主人公末尾的「主要人物:」
        String[] split = StoryCommandAssembler.splitProtagonistAndCharacters(story.getProtagonist(), null);
        assertEquals("沈川，二十岁，书铺学徒。", split[0]);
        assertTrue(split[1].contains("陆掌柜"));
        assertTrue(split[1].contains("阿宁"));
    }

    @Test
    void stateSnapshotReplacesStaleFactsGuardsDropsResolvesForeshadowAndDropsAutoSecrecy() {
        var prevSnap = ChapterSummaryEntity.StoryStateSnapshot.builder()
                .currentTime("2002年5月第13天")
                .currentPlace("旧弄堂")
                .knownFacts(List.of(
                        "家里存款五千元",
                        "月房贷两百三十元",
                        "无线电杂志藏在枕下饼干盒",
                        "房东约定下周三验房"))
                .resolvedMilestones(List.of("第1章阻止父母投入高息集资"))
                .openThreads(List.of(ChapterSummaryEntity.StoryStateSnapshot.OpenThread.builder()
                        .title("检查杂志").status("母亲计划明天查书").startedChapter(13).build()))
                .characterSnapshots(List.of(
                        ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder()
                                .name("沈清欢").state("在家帮母亲洗衣服").knows("知晓陆家看房").build(),
                        ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder()
                                .name("周秀兰").state("怀疑杂志内容").knows("未查过杂志").build()))
                .build();
        var f8Seed = new ChapterSummaryEntity.SeedEntry();
        f8Seed.setForeshadowId("F8-1");
        f8Seed.setContent("陆远山在招聘报背面写下周末看房");
        f8Seed.setExcerpt("陆远山在招聘报背面写下周末看房");
        f8Seed.setImportance(4);
        f8Seed.setResolvable(true);
        f8Seed.setPayoffHints(List.of("家庭搬迁或租房成功"));
        var f13Seed = new ChapterSummaryEntity.SeedEntry();
        f13Seed.setForeshadowId("F13-1");
        f13Seed.setContent("周秀兰计划次日检查杂志");
        f13Seed.setExcerpt("周秀兰计划次日检查杂志");
        f13Seed.setImportance(3);
        f13Seed.setResolvable(true);
        var prevSummary = ChapterSummaryEntity.builder().chapterNo(13).title("搬家前的整理").summary("整理旧物")
                .foreshadowSeeds(List.of(f8Seed, f13Seed))
                .foreshadowingNew(List.of("陆远山在招聘报背面写下周末看房", "周秀兰计划次日检查杂志"))
                .stateSnapshot(prevSnap).build();

        // 1. 自动禁泄彻底退出：旧存档含 payoffHints 也不再生成禁泄清单
        var memory = new ChapterMemoryService(new ForeshadowPriorityService());
        var item14 = ChapterPlanItemEntity.builder().chapterNo(14).title("寻宝图").goal("母亲检查杂志并放行")
                .continuity(cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.builder()
                        .mode(cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ContinuityMode.SAME_DAY)
                        .climateOrSeason("江南初夏潮热")
                        .displayTime("2002年5月第14天深夜")
                        .carryoverAnchor("次日清晨出发")
                        .build())
                .build();
        var secrecy = memory.buildSecrecyGuard(List.of(prevSummary), item14);
        assertTrue(secrecy.isEmpty(), "自动猜词禁泄必须彻底关闭，不再拦截家庭搬迁等剧情");

        // 2. 写手材料传递建议标题与近期标题，不含冲突的 SAME_DAY 禁令与禁泄清单
        var writingPlan = WriterContextAssembler.assemble(item14, List.of(prevSummary),
                new WriterChapterContext(Set.of(), "", "",
                        memory.renderCurrentStateSnapshot(List.of(prevSummary), null, false),
                        "", "【本章禁泄清单】不应输出", "", "", "", "", null, List.of()), 0);
        String writerPrompt = writingPlan.sections().get(0).render();
        assertTrue(writerPrompt.contains("本章建议标题：寻宝图"));
        assertTrue(writerPrompt.contains("《搬家前的整理》"));
        assertFalse(writerPrompt.contains("严禁写成次日重启"));
        assertFalse(writerPrompt.contains("开篇必咬合锚"));
        assertFalse(writerPrompt.contains("【本章禁泄清单】"));

        // 3. 单次摘要直接通过 foreshadowingResolved 核销 F13-1，同时过滤陌生编号 F99-9 与同章新埋 F14-1；
        //    并且整份 stateSnapshot 用“床头柜”替换掉“枕下饼干盒”，resolvedMilestones 仅记本章完结
        var gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any())).thenReturn("""
                {
                  "summary": "周秀兰夜间翻看杂志确认无异后放在床头柜。",
                  "timePoint": "2002年5月第14天深夜",
                  "placePoint": "旧弄堂",
                  "characterStates": [],
                  "itemStates": [],
                  "factionStates": [],
                  "foreshadowSeeds": [{"content":"老陈提起的临时工机会","excerpt":"老陈提起的临时工机会","resolvable":true}],
                  "foreshadowingResolved": ["F13-1", "F99-9", "F14-1"],
                  "consistencyFacts": [],
                  "continuityConflicts": [],
                  "stateSnapshot": {
                    "currentTime": "2002年5月第14天深夜",
                    "currentPlace": "旧弄堂",
                    "openThreads": [],
                    "resolvedMilestones": ["周秀兰完成杂志检查并同意每晚阅读一小时"],
                    "knownFacts": ["家里存款五千元", "月房贷两百三十元", "无线电杂志现置于床头柜"],
                    "characterSnapshots": [{"name":"周秀兰","state":"已确认杂志安全并放行","knows":"已看过杂志内容"}]
                  }
                }
                """);
        var summaryService = new ChapterSummaryService(gateway);
        var storyVO = new StoryVO();
        storyVO.setModule(new StoryVO.Module());

        // 3a. 默认关闭自动伏笔：旧自动伏笔账退出生成全流程（不新立也不核销旧伏笔，历史旧数据原样保留，记忆前缀无伏笔账块）
        var s14Off = summaryService.summarize(storyVO, item14, "周秀兰翻看杂志，老陈提起的临时工机会。", 14,
                null, List.of("[F8-1] 陆远山在招聘报背面写下周末看房", "[F13-1] 周秀兰计划次日检查杂志"),
                List.of(prevSummary));
        assertTrue(s14Off.getForeshadowSeeds().isEmpty() && s14Off.getForeshadowingNew().isEmpty()
                && s14Off.getForeshadowingResolved().isEmpty(),
                "默认关闭自动伏笔时不应新立或核销旧自动伏笔");
        var defaultProps = new StoryProperties();
        memory.setStoryProperties(defaultProps);
        assertTrue(memory.buildMemoryBlocks(List.of(prevSummary, s14Off), "", List.of(), List.of(),
                null, null, List.of(), null, null).stream()
                .noneMatch(b -> ChapterMemoryService.FORESHADOW_BLOCK_LABEL.equals(b.label())),
                "默认关闭自动伏笔时记忆块不应再包含旧伏笔账");

        // 3b. 显式开启自动伏笔：恢复原提取与白名单核销流程，旧历史数据仍可完整重放与渲染
        var enabledProps = new StoryProperties();
        enabledProps.getSummary().setAutoExtractForeshadow(true);
        summaryService.setStoryProperties(enabledProps);
        memory.setStoryProperties(enabledProps);
        var s14 = summaryService.summarize(storyVO, item14, "周秀兰翻看杂志，老陈提起的临时工机会。", 14,
                null, List.of("[F8-1] 陆远山在招聘报背面写下周末看房", "[F13-1] 周秀兰计划次日检查杂志"),
                List.of(prevSummary));

        assertEquals(List.of("F13-1"), s14.getForeshadowingResolved(), "显式开启时只应保留白名单内已实际兑现的旧编号");
        assertEquals(1, s14.getForeshadowSeeds().size(), "显式开启时应恢复新伏笔种子提取");
        var replay = cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowReplay.through(
                List.of(prevSummary, s14), null, 14);
        assertTrue(replay.lines().stream().anyMatch(l -> "F13-1".equals(l.planting().foreshadowId()) && !l.open()),
                "F13-1 应在重放后正式关账");
        assertTrue(replay.lines().stream().anyMatch(l -> "F8-1".equals(l.planting().foreshadowId()) && l.open()),
                "未兑现的 F8-1 保持开放");

        assertNotNull(s14.getStateSnapshot());
        assertTrue(s14.getStateSnapshot().getOpenThreads().isEmpty(), "模型显式返回空数组应允许清空已完成待办");
        assertEquals(List.of("周秀兰完成杂志检查并同意每晚阅读一小时"), s14.getStateSnapshot().getResolvedMilestones(),
                "resolvedMilestones 仅记本章完结，不再无限滚存旧里程碑");
        assertTrue(s14.getStateSnapshot().getKnownFacts().contains("无线电杂志现置于床头柜"));
        assertFalse(s14.getStateSnapshot().getKnownFacts().contains("无线电杂志藏在枕下饼干盒"),
                "整份当前视图覆写后旧位置不得残留");
        assertTrue(s14.getStateSnapshot().getCharacterSnapshots().stream()
                .anyMatch(c -> "沈清欢".equals(c.getName())), "未出场角色应自动保留上版近况");

        // 4. 显式开启且启用 stateSnapshot 时旧伏笔账仍为低优先级，保护故事设定
        var blocks = memory.buildMemoryBlocks(List.of(prevSummary, s14), "", List.of(), List.of(),
                null, null, List.of(), null, null);
        var foreshadowBlock = blocks.stream()
                .filter(b -> ChapterMemoryService.FORESHADOW_BLOCK_LABEL.equals(b.label()))
                .findFirst().orElseThrow();
        assertEquals(5, foreshadowBlock.priority());
    }

    @Test
    void offlineLongRangeBudgetStaysBoundedFrom15To300Chapters() {
        var memory = new ChapterMemoryService(new ForeshadowPriorityService());
        var promptService = new ChapterPlanPromptService();
        ReflectionTestUtils.setField(promptService, "chapterMemoryService", memory);
        ReflectionTestUtils.setField(promptService, "promptBudgetGuard", new PromptBudgetGuard(new PromptBudgetProperties()));
        ReflectionTestUtils.setField(promptService, "rollingOutlineService", new RollingOutlineService());
        ReflectionTestUtils.setField(promptService, "storyMemoryService", mock(StoryMemoryService.class));

        var loader = new PromptRuleFileLoader();
        var promptBuilder = new PromptBuilder(List.of(
                new HardConstraintStrategy(loader),
                new AntiAiToneStrategy(loader),
                new PlotStructureStrategy(loader)));
        var planRuleCtx = PromptContext.builder().theme("都市重生").style("克制写实").directWriterMode(true).build();
        List<PromptRule> planRules = promptBuilder.collectRules(PromptScene.CHAPTER_PLAN, planRuleCtx);
        assertEquals(List.of("plan-targets"), planRules.stream().map(PromptRule::getName).toList(),
                "默认规划只注入轻量的 plan-targets，不再注入正文硬约束/去AI味/结构教材");

        String authorNotes = "作者关键要求：保持克制日常口吻，绝不丢失主角的真实年龄边界与家庭账目一致性。";
        String storySetting = "核心设定：江南小城普通家庭在千禧年初的创业与成长线。";
        String sameCurrentBody = "周六一早，一家人核对完房东留下的钥匙清单，把旧纸箱搬上三轮车。";

        Map<Integer, Integer> planLengths = new LinkedHashMap<>();
        Map<Integer, Integer> writerLengths = new LinkedHashMap<>();
        Map<Integer, Integer> summaryLengths = new LinkedHashMap<>();

        for (int total : List.of(15, 50, 100, 300)) {
            List<ChapterSummaryEntity> history = buildLongRangeHistory(total);
            int nextNo = total + 1;
            var stage = StageBlueprintEntity.builder()
                    .stageNo(total / 15 + 1)
                    .startChapter(total - 5)
                    .endChapter(total + 15)
                    .stageGoal("站稳新居并开启下一段日常成长")
                    .tasks(List.of("适应新住处与新邻里", "推进手头新尝试"))
                    .build();
            var ctx = DefaultArmoryFactory.DynamicContext.builder()
                    .creativeNotes(authorNotes)
                    .storyContext(storySetting)
                    .storyContextEntity(StoryContextEntity.builder()
                            .novel_title("江南旧岁").theme("都市重生").style("克制写实")
                            .worldSetting(storySetting)
                            .chapterGoal("全书核心：普通家庭的时代成长。\n【第一卷·弄堂烟火】(1-45章)\n1-15章 立足弄堂\n16-45章 迁居创业\n"
                                    + "【第二卷·大潮起】(46-120章)\n46-120章 远期跨城发展\n"
                                    + "【第三卷·登顶】(121-320章)\n121-320章 终局篇章")
                            .build())
                    .chapterOffset(total)
                    .chapterSummaries(history)
                    .prevChapterTail("夜风吹过窗台，台灯下的清单已经勾完最后一项。")
                    .stageBlueprint(stage)
                    .build();

            String planPrompt = promptService.buildPlanPrompt(ctx, nextNo, nextNo, stage, false, null, null);
            assertTrue(planPrompt.contains(authorNotes), total + "章时作者创作要点不得丢失");
            assertTrue(planPrompt.contains(storySetting), total + "章时作者故事设定不得被无关历史挤掉");
            assertFalse(planPrompt.contains("第1章旧事1"), total + "章时不得把全书 300 条旧标题灌入规划");
            assertTrue(planPrompt.contains("第" + total + "章今夜风平"), total + "章时应保留近期标题");
            planLengths.put(total, planPrompt.length() + promptBuilder.buildUserTail(PromptScene.CHAPTER_PLAN, planRuleCtx).length());

            var nextItem = ChapterPlanItemEntity.builder()
                    .chapterNo(nextNo)
                    .schemaVersion(2)
                    .title("晨光里的三轮车")
                    .goal("一家人完成验房交接并安顿新居")
                    .scenes(List.of(new ScenePlan("ch-" + nextNo + "-s1", List.of("陆远山", "周秀兰"),
                            "核对房东清单完成交接", "房东临时多问一句水电表读数", List.of(),
                            "抄清读数并拿到钥匙", "推进搬家落地", List.of(), "新居楼下", "清晨", null, null)))
                    .continuity(ChapterContinuity.builder().climateOrSeason("江南初夏").displayTime("次日清晨").build())
                    .build();
            String snapText = memory.renderCurrentStateSnapshot(history, null, false);
            var writerPlan = WriterContextAssembler.assemble(nextItem, history,
                    new WriterChapterContext(Set.of(), "", "", snapText, "", "", "", "", "",
                            "夜风吹过窗台，台灯下的清单已经勾完最后一项。", null, List.of()), 0);
            String writerText = writerPlan.sections().get(0).render();
            assertTrue(writerText.contains("本章建议标题：晨光里的三轮车"));
            assertTrue(writerText.contains("《今夜风平》"));
            assertFalse(writerText.contains("《旧事1》"), total + "章时写手只看近期标题，不看第1章无关标题");
            writerLengths.put(total, writerText.length());

            var gateway = mock(LlmGateway.class);
            var callCaptor = ArgumentCaptor.forClass(LlmCall.class);
            when(gateway.complete(any(), callCaptor.capture())).thenReturn("""
                    {"summary":"核对清单并搬家。","timePoint":"次日清晨","placePoint":"新居楼下",
                    "characterStates":[],"itemStates":[],"factionStates":[],"foreshadowSeeds":[],
                    "foreshadowingResolved":[],"consistencyFacts":[],"continuityConflicts":[],
                    "stateSnapshot":{"currentTime":"次日清晨","currentPlace":"新居楼下","openThreads":[],
                    "resolvedMilestones":["拿到新居钥匙"],"knownFacts":["存款五千元","已搬入新居"],"characterSnapshots":[]}}
                    """);
            var summaryService = new ChapterSummaryService(gateway);
            var storyVO = new StoryVO();
            storyVO.setModule(new StoryVO.Module());
            String hugeOldLedger = "无关旧账条目".repeat(total);
            summaryService.summarize(storyVO, nextItem, sameCurrentBody, nextNo, hugeOldLedger,
                    List.of("[F" + (total - 1) + "-1] 当前活跃线索"), history);
            String summaryPrompt = callCaptor.getValue().getUserPrompt();
            assertFalse(summaryPrompt.contains("无关旧账条目"), total + "章已有状态快照时摘要不得重复灌入整份旧账本");
            summaryLengths.put(total, summaryPrompt.length());
        }

        // 对照相同当前局面：从 15 章扩展到 300 章，三类请求均不得随章数线性膨胀
        assertTrue(Math.abs(planLengths.get(300) - planLengths.get(15)) < 800,
                "规划输入应保持有界：" + planLengths);
        assertTrue(Math.abs(writerLengths.get(300) - writerLengths.get(15)) < 200,
                "写手输入应保持有界：" + writerLengths);
        assertTrue(Math.abs(summaryLengths.get(300) - summaryLengths.get(15)) < 200,
                "摘要输入应保持有界：" + summaryLengths);
    }

    @Test
    void minimalGoalOnlyPlanAndConsecutiveTimeSkipWorkWithoutConflictingBans() {
        var minimal = ChapterPlanItemEntity.builder()
                .chapterNo(16)
                .schemaVersion(2)
                .title("入秋后的第一封信")
                .goal("略过搬家琐事，直接从秋风起时收到邮购包裹写起")
                .continuity(ChapterContinuity.builder()
                        .mode(ChapterContinuity.ContinuityMode.TIME_SKIP)
                        .climateOrSeason("江南初秋")
                        .displayTime("三个月后的清晨")
                        .build())
                .build();
        assertDoesNotThrow(() -> ChapterPlanChecks.validateSegmentStructure(List.of(minimal), 1, 16),
                "无 scenes 的极简章纲应可直接通过结构校验");

        var prevSkip = ChapterSummaryEntity.builder()
                .chapterNo(15)
                .title("夏末旧居")
                .summary("夏末办完交接。")
                .timePoint("2002年夏末")
                .continuityMode(ChapterContinuity.ContinuityMode.TIME_SKIP)
                .closingMove(ChapterContinuity.ClosingMove.CLIFFHANGER_ACTION)
                .openingMove(ChapterContinuity.OpeningMove.SCENE_ATMOSPHERE)
                .build();
        String guidance = ContinuityRhythmPolicy.renderPlanningGuidance(List.of(prevSkip), false);
        assertTrue(guidance.contains("自由选择"), guidance);
        assertFalse(guidance.contains("禁止再用 TIME_SKIP"), guidance);
        assertFalse(guidance.contains("必须为 IMMEDIATE"), guidance);
        assertFalse(guidance.contains("禁止再用环境/景物起手"), guidance);

        var writingPlan = WriterContextAssembler.assemble(minimal, List.of(prevSkip),
                new WriterChapterContext(Set.of(), "", "", "【当前故事状态（截至第15章末）】\n- 当前时间：2002年夏末",
                        "", "", "", "", "", "门轻轻合上了。", null, List.of()), 0);
        String rendered = writingPlan.sections().get(0).render();
        assertTrue(rendered.contains("本章建议标题：入秋后的第一封信"));
        assertTrue(rendered.contains("江南初秋｜三个月后的清晨"));
        assertTrue(rendered.contains("【当前故事状态"));
        assertTrue(rendered.contains("门轻轻合上了。"));
    }

    @Test
    void longSetting8000BudgetPreservesSnapshotCoreSettingAndStageDirectionAcross15To300Chapters() {
        var memory = new ChapterMemoryService(new ForeshadowPriorityService());
        var promptService = new ChapterPlanPromptService();
        ReflectionTestUtils.setField(promptService, "chapterMemoryService", memory);
        var budgetProps = new PromptBudgetProperties();
        budgetProps.setPlanPrefixChars(8000);
        ReflectionTestUtils.setField(promptService, "promptBudgetGuard", new PromptBudgetGuard(budgetProps));
        ReflectionTestUtils.setField(promptService, "rollingOutlineService", new RollingOutlineService());
        var recallMock = mock(StoryMemoryService.class);
        when(recallMock.retrieve(any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), any())).thenReturn(List.of(
                new StoryMemoryService.RecallHit("第3章《旧巷夜谈》：曾提到城南旧厂房出租事宜。", 0.85, "chapter", 3)));
        ReflectionTestUtils.setField(promptService, "storyMemoryService", recallMock);

        String longWorldSetting = "【世界背景详述】" + "江南古城百业兴替、水陆交通与市井风貌。".repeat(120);
        String longOutline = "【全书长概述】" + "主角一家历经多次变迁，从旧巷起步走向更广阔的天地。".repeat(100);
        String multiVolumeGoal = """
                全书总纲：在时代浪潮中稳步成长，保持家庭羁绊与现实质感。
                【卷一·旧巷起步】（1-45章）
                第1-15章：稳住家用，立下第一笔积蓄。
                第16-45章：离开旧巷，试水第一间铺面。
                【卷二·城南风起】（46-120章）
                第46-80章：城南仓库起盘与合作磨合。
                第81-120章：应对供应链风波并站稳脚跟。
                【卷三·跨城拓展】（121-220章）
                第121-220章：省城设点与团队分工成型。
                【卷四·收官长卷】（221-320章）
                第221-320章：回望初心完成终局收束。
                """;
        var story = StoryContextEntity.builder()
                .novel_title("长河旧岁").theme("都市写实").style("平实克制")
                .protagonist("林砚，沉稳细心，重诺守时")
                .characterProfiles("林父：木匠出身；林母：精打细算")
                .worldSetting(longWorldSetting)
                .outline(longOutline)
                .chapterGoal(multiVolumeGoal)
                .build();

        String authorNotes = "作者硬要求：保持平实细节，不得丢失人物现实处境。";
        for (int total : List.of(15, 50, 100, 300)) {
            int nextNo = total + 1;
            List<ChapterSummaryEntity> history = buildLongRangeHistory(total);
            var stage = StageBlueprintEntity.builder()
                    .stageNo(total / 15 + 1)
                    .startChapter(total - 5)
                    .endChapter(total + 15)
                    .stageGoal("第" + nextNo + "章所在阶段核心方向")
                    .tasks(List.of("稳步推进当前主线节点"))
                    .build();
            var ctx = DefaultArmoryFactory.DynamicContext.builder()
                    .creativeNotes(authorNotes)
                    .storyContext(longWorldSetting + "\n" + longOutline)
                    .storyContextEntity(story)
                    .chapterOffset(total)
                    .chapterSummaries(history)
                    .prevChapterTail("窗外微雨初歇，桌上的钥匙清单已逐项勾完。")
                    .stageBlueprint(stage)
                    .build();

            String planPrompt = promptService.buildPlanPrompt(ctx, nextNo, nextNo, stage, false, null, null);
            assertTrue(planPrompt.contains(authorNotes), total + "章：作者创作要点不可丢失");
            assertTrue(planPrompt.contains("【当前故事状态（截至第 " + total + " 章）】"),
                    total + "章：8,000字预算下覆盖式状态快照绝不可被长设定挤成 0 字");
            assertTrue(planPrompt.contains("存款五千元"), total + "章：快照核心事实必须保留");
            assertTrue(planPrompt.contains("第" + nextNo + "章所在阶段核心方向"), total + "章：阶段方向必须保留");
            assertTrue(planPrompt.contains("全书总纲：在时代浪潮中稳步成长"), total + "章：卷前总意图应保留");
            if (nextNo <= 45) {
                assertTrue(planPrompt.contains("试水第一间铺面"), "第16章应命中卷一第二段");
                assertFalse(planPrompt.contains("省城设点与团队分工成型"), "第16章不应灌入卷三远期章段");
            } else if (nextNo > 220) {
                assertTrue(planPrompt.contains("回望初心完成终局收束"), "第301章应命中卷四收官段");
                assertFalse(planPrompt.contains("试水第一间铺面"), "第301章不应灌入卷一旧章段");
            }
        }

        // 同一历史下，批内续章与断点重续首章应产出一致的规划核心内容与开场状态
        List<ChapterSummaryEntity> sharedHistory = buildLongRangeHistory(15);
        var stage = StageBlueprintEntity.builder().stageNo(2).startChapter(11).endChapter(25)
                .stageGoal("迁居后的起步").tasks(List.of("落实首间铺面")).build();
        var inBatchCtx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContextEntity(story).chapterOffset(10).chapterSummaries(sharedHistory)
                .prevChapterTail("夜风拂过桌面。").stageBlueprint(stage).build();
        var resumedCtx = DefaultArmoryFactory.DynamicContext.builder()
                .storyContextEntity(story).chapterOffset(15).chapterSummaries(sharedHistory)
                .prevChapterTail("夜风拂过桌面。").stageBlueprint(stage).build();
        assertEquals(
                promptService.buildPlanPrompt(inBatchCtx, 16, 16, stage, false, null, null),
                promptService.buildPlanPrompt(resumedCtx, 16, 16, stage, false, null, null),
                "同一历史在批内续章与断点重续首章应产出完全一致的规划输入");
    }

    @Test
    void singleSourceTimeAndStrictForeshadowFlowEndToEnd() {
        // 1. 无年龄但有时间仍输出时序锚且不编造年龄
        var ch1 = ChapterSummaryEntity.builder().chapterNo(1).timePoint("2003年4月6日傍晚").placePoint("老码头")
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .currentTime("2003年4月6日傍晚").currentPlace("老码头").knownFacts(List.of("借条压在柜底")).build())
                .build();
        String anchor = cn.novel.yonren.domain.novel.service.armory.memory.ConsistencyIndexService.renderTimeAnchor(List.of(ch1));
        assertTrue(anchor.contains("【时序锚】"));
        assertTrue(anchor.contains("2003年4月6日傍晚"));
        assertFalse(anchor.contains("岁"));

        // 2. 计划日期未兑现时不覆盖正文实际时间，且快照与时钟单源同步；回忆日期 REFERENCE 不污染主时钟
        var gateway = mock(LlmGateway.class);
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"summary":"傍晚仍在码头清点货箱。","timePoint":"2003年4月7日上午","placePoint":"老码头仓库",
                "characterStates":[],"itemStates":[],"factionStates":[],"foreshadowSeeds":[],
                "foreshadowingResolved":["F1-1","凭空编造的回收"],"consistencyFacts":[],"continuityConflicts":[],
                "stateSnapshot":{"currentTime":"2003年4月20日","currentPlace":"错误地点",
                "openThreads":[],"resolvedMilestones":[],"knownFacts":["货箱已清点"],"characterSnapshots":[]}}
                """);
        var summaryService = new ChapterSummaryService(gateway);
        var planItem = ChapterPlanItemEntity.builder().chapterNo(2).title("清点").goal("核对货箱")
                .timeAdvance("推进至2003年4月15日").build();
        var ch2 = summaryService.summarize(new StoryVO(), planItem, "次日上午，他们在老码头仓库清点货箱。",
                2, null, List.of(), List.of(ch1));
        assertEquals("2003年4月7日上午", ch2.getTimePoint(), "未兑现的计划日期不得覆盖正文实际时间");
        assertEquals("2003年4月7日上午", ch2.getStateSnapshot().getCurrentTime(), "快照时间必须与主时钟单源一致");
        assertEquals("老码头仓库", ch2.getStateSnapshot().getCurrentPlace(), "快照地点必须与主地点单源一致");
        assertTrue(ch2.getForeshadowingResolved().isEmpty(), "无在途候选时绝不新增核销");

        // 3. REFERENCE 回忆日期不进入 establishedTimePoint 且不覆盖主时钟
        when(gateway.complete(any(), any(LlmCall.class))).thenReturn("""
                {"summary":"回忆十年前的旧事。","timePoint":"1993年冬","timePointScope":"REFERENCE",
                "placePoint":"老码头仓库","characterStates":[],"itemStates":[],"factionStates":[],
                "foreshadowSeeds":[],"foreshadowingResolved":[],"consistencyFacts":[],"continuityConflicts":[]}
                """);
        var ch3 = summaryService.summarize(new StoryVO(), ChapterPlanItemEntity.builder().chapterNo(3).build(),
                "他想起1993年冬天的旧账。", 3, null, List.of(), List.of(ch1, ch2));
        org.junit.jupiter.api.Assertions.assertNull(ch3.establishedTimePoint(), "REFERENCE 回忆日期不得当作已确立主叙事时点");
        assertEquals("2003年4月7日上午", ch3.getStateSnapshot().getCurrentTime(),
                "回忆章状态快照应沿用上一章可信主叙事时间");
    }

    @Test
    void writerInputStaysConstantWhenUnrelatedHistoryGrowsAndSummaryPreservesThreadStartChapter() {
        // 1. 固定当前场景，追加 200 章无关历史、已核销伏笔和场外人物，写手视图不随无关历史膨胀且不默认附赠场外人物
        var memory = new ChapterMemoryService(new ForeshadowPriorityService());
        var scene = new ScenePlan("s1", List.of("林舟"), "核对账本", "天色已暗", List.of(), null, "确认余款", List.of(), "书房", "傍晚");
        var planItem = ChapterPlanItemEntity.builder().chapterNo(205).schemaVersion(2).title("核账").goal("核对余款")
                .characters(List.of("林舟")).scenes(List.of(scene)).build();

        List<ChapterSummaryEntity> shortHistory = buildHistoryWithOffstageCast(10);
        List<ChapterSummaryEntity> longHistory = buildHistoryWithOffstageCast(204);

        String shortSnap = ChapterMemoryService.renderCurrentStateSnapshot(shortHistory, List.of("林舟"), false, false);
        String longSnap = ChapterMemoryService.renderCurrentStateSnapshot(longHistory, List.of("林舟"), false, false);
        assertFalse(shortSnap.contains("场外甲"), "写手视图不再默认附赠无关场外人物：" + shortSnap);
        assertFalse(longSnap.contains("场外甲"), "长历史下写手视图同样不附赠无关场外人物：" + longSnap);

        var shortPlan = ChapterPlanItemEntity.builder().chapterNo(11).schemaVersion(2).title("核账").goal("核对余款")
                .characters(List.of("林舟")).scenes(List.of(scene)).build();
        var repo = mock(cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.class);
        java.nio.file.Path storyDir = java.nio.file.Path.of("long-run-story");
        // 走真实的旧事定位与场景装配路径，确保 200 章已核销伏笔/无关人物与物品不会注入干扰
        String shortSynopsis = cn.novel.yonren.domain.novel.service.armory.writer.WriterContextSupport
                .recentCompactSynopsis(shortHistory, 11);
        var shortRecalls = cn.novel.yonren.domain.novel.service.armory.writer.WriterContextSupport
                .assembleSceneRecalls(shortPlan, shortHistory, 11, Map.of(), repo, storyDir,
                        shortSnap + "\n" + shortSynopsis + "\n窗外微风吹过。");

        String longSynopsis = cn.novel.yonren.domain.novel.service.armory.writer.WriterContextSupport
                .recentCompactSynopsis(longHistory, 205);
        var longRecalls = cn.novel.yonren.domain.novel.service.armory.writer.WriterContextSupport
                .assembleSceneRecalls(planItem, longHistory, 205, Map.of(), repo, storyDir,
                        longSnap + "\n" + longSynopsis + "\n窗外微风吹过。");
        org.mockito.Mockito.verifyNoInteractions(repo);
        assertTrue(longRecalls.isEmpty(), "200 章已核销伏笔与无关历史不得通过直接召回产生噪声：" + longRecalls);

        var shortCtx = new WriterChapterContext(Set.of(), "", "", shortSnap,
                cn.novel.yonren.domain.novel.service.armory.writer.WriterContextSupport.relevantContinuity(memory, shortHistory, shortPlan, shortSnap),
                "", "", "", "窗外微风吹过。", "", "林舟", List.of(), true, shortSynopsis, shortRecalls);
        var longCtx = new WriterChapterContext(Set.of(), "", "", longSnap,
                cn.novel.yonren.domain.novel.service.armory.writer.WriterContextSupport.relevantContinuity(memory, longHistory, planItem, longSnap),
                "", "", "", "窗外微风吹过。", "", "林舟", List.of(), true, longSynopsis, longRecalls);

        String shortRendered = WriterContextAssembler.assemble(shortPlan, shortHistory, shortCtx, 0).sections().get(0).render();
        String longRendered = WriterContextAssembler.assemble(planItem, longHistory, longCtx, 0).sections().get(0).render();
        assertTrue(Math.abs(longRendered.length() - shortRendered.length()) < 40,
                "追加近 200 章无关历史并走真实召回后，写手材料不应明显增长：short=" + shortRendered.length() + ", long=" + longRendered.length());

        // 2. 摘要输入不附带显示跨度括号，且即使模型误回抄旧跨度括号也能清洗标题并正确继承原始 startedChapter
        var gateway = mock(LlmGateway.class);
        var captor = ArgumentCaptor.forClass(LlmCall.class);
        when(gateway.complete(any(), captor.capture())).thenReturn("""
                {"summary":"核对了账目。","timePoint":"次日傍晚","placePoint":"书房",
                "characterStates":[],"itemStates":[],"factionStates":[],"foreshadowSeeds":[],
                "foreshadowingResolved":[],"consistencyFacts":[],"continuityConflicts":[],
                "stateSnapshot":{"openThreads":[{"title":"修补屋顶（第12章起，已跨5章）","status":"已备妥瓦片"}],
                "resolvedMilestones":[],"knownFacts":["余款三百两"],"characterSnapshots":[]}}
                """);
        var prevWithThread = ChapterSummaryEntity.builder().chapterNo(16).timePoint("昨日傍晚").placePoint("书房")
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .currentTime("昨日傍晚").currentPlace("书房")
                        .openThreads(List.of(ChapterSummaryEntity.StoryStateSnapshot.OpenThread.builder()
                                .title("修补屋顶").status("待购瓦片").startedChapter(12).build()))
                        .knownFacts(List.of("余款三百两"))
                        .build())
                .build();
        var summaryService = new ChapterSummaryService(gateway);
        var ch17 = summaryService.summarize(new StoryVO(),
                ChapterPlanItemEntity.builder().chapterNo(17).schemaVersion(2).title("核账").build(),
                "林舟核对了账目，确认瓦片已经送到。", 17, null, List.of(), List.of(prevWithThread));
        assertFalse(captor.getValue().getUserPrompt().contains("第12章起，已跨"),
                "发给摘要模型的上一章状态快照不得把显示跨度拼进标题");
        assertEquals("修补屋顶", ch17.getStateSnapshot().getOpenThreads().get(0).getTitle());
        assertEquals(12, ch17.getStateSnapshot().getOpenThreads().get(0).getStartedChapter(),
                "同名事项跨章必须稳定继承原始 startedChapter");

        // 3. 长期核心档案 durableFacts 置顶渲染于当前时地之后、其余列表之前，且随历史回滚零污染
        var durableCh1 = ChapterSummaryEntity.builder().chapterNo(1).timePoint("2002年6月24日傍晚").placePoint("老城西街")
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .currentTime("2002年6月24日傍晚").currentPlace("老城西街")
                        .durableFacts(List.of(ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                .category("RESOURCE").key("家庭存款").value("五千元").updatedChapter(1).build()))
                        .knownFacts(List.of("刚买完菜"))
                        .build())
                .build();
        var durableCh2 = ChapterSummaryEntity.builder().chapterNo(2).timePoint("2002年6月25日傍晚").placePoint("新居")
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .currentTime("2002年6月25日傍晚").currentPlace("新居")
                        .durableFacts(List.of(
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("RESOURCE").key("家庭存款").value("四千二百元").updatedChapter(2).build(),
                                ChapterSummaryEntity.StoryStateSnapshot.DurableFact.builder()
                                        .category("BASE").key("现住址").value("城南新村3栋").updatedChapter(2).build()))
                        .knownFacts(List.of("已搬入新居"))
                        .build())
                .build();
        String renderedDurable = ChapterMemoryService.renderCurrentStateSnapshot(List.of(durableCh1, durableCh2), null, false);
        assertTrue(renderedDurable.contains("【长期核心档案】"), renderedDurable);
        assertTrue(renderedDurable.indexOf("【长期核心档案】") < renderedDurable.indexOf("【已知事实"),
                "长期核心档案必须渲染在已知事实列表之前防截断：" + renderedDurable);
        String rolledBackDurable = ChapterMemoryService.renderCurrentStateSnapshot(List.of(durableCh1), null, false);
        assertTrue(rolledBackDurable.contains("五千元"));
        assertFalse(rolledBackDurable.contains("城南新村3栋"), "回滚后不得残留未来章节的长期档案");
    }

    private static List<ChapterSummaryEntity> buildHistoryWithOffstageCast(int latestNo) {
        List<ChapterSummaryEntity> list = new ArrayList<>();
        for (int ch = 1; ch < latestNo - 2; ch++) {
            var resolvedSeed = new ChapterSummaryEntity.SeedEntry(
                    "已结核对账本旧线" + ch, "林舟与场外甲闲谈旧账本，已了结无遗留。", 2);
            resolvedSeed.setForeshadowId("F" + ch + "-1");
            List<String> resolved = ch > 1 ? List.of("F" + (ch - 1) + "-1") : List.of();
            list.add(ChapterSummaryEntity.builder().chapterNo(ch).title("旧事" + ch)
                    .summary("第" + ch + "章无关历史。")
                    .characterStates(List.of(new ChapterSummaryEntity.StateEntry("场外甲", "闲谈旧账本", "林舟与场外甲闲谈旧账本，已了结无遗留。")))
                    .foreshadowingNew(List.of("已结核对账本旧线" + ch))
                    .foreshadowSeeds(List.of(resolvedSeed))
                    .foreshadowingResolved(resolved).build());
        }
        int lastSeedCh = latestNo - 3;
        for (int ch = Math.max(1, latestNo - 2); ch <= latestNo; ch++) {
            var builder = ChapterSummaryEntity.builder().chapterNo(ch).title("近章" + ch)
                    .summary("第" + ch + "章核对账本与日常准备。");
            if (ch == Math.max(1, latestNo - 2) && lastSeedCh >= 1) {
                builder.foreshadowingResolved(List.of("F" + lastSeedCh + "-1"));
            }
            if (ch == latestNo) {
                builder.stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .currentTime("傍晚").currentPlace("书房")
                        .knownFacts(List.of("余款三百两"))
                        .openThreads(List.of(ChapterSummaryEntity.StoryStateSnapshot.OpenThread.builder()
                                .title("核对账本").status("进行中").startedChapter(latestNo - 1).build()))
                        .characterSnapshots(List.of(
                                ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder().name("林舟").state("在书房核账").knows("知晓余款").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder().name("场外甲").state("在别院休整").knows("不知情").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder().name("场外乙").state("在外出行").knows("不知情").build(),
                                ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder().name("场外丙").state("在客栈歇脚").knows("不知情").build()
                        )).build());
            }
            list.add(builder.build());
        }
        return list;
    }

    private static List<ChapterSummaryEntity> buildLongRangeHistory(int totalChapters) {
        List<ChapterSummaryEntity> list = new ArrayList<>(totalChapters);
        for (int ch = 1; ch <= totalChapters - 2; ch++) {
            var seed = new ChapterSummaryEntity.SeedEntry();
            seed.setForeshadowId("F" + ch + "-1");
            seed.setContent("早期第" + ch + "章过往疑问");
            seed.setExcerpt("早期第" + ch + "章过往疑问");
            seed.setResolvable(true);
            list.add(ChapterSummaryEntity.builder()
                    .chapterNo(ch)
                    .title("旧事" + ch)
                    .summary("第" + ch + "章的一段历史经过。")
                    .timePoint("第" + ch + "天")
                    .placePoint("旧街" + ch)
                    .foreshadowSeeds(List.of(seed))
                    .foreshadowingNew(List.of("早期第" + ch + "章过往疑问"))
                    .foreshadowingResolved(ch > 1 ? List.of("F" + (ch - 1) + "-1") : List.of())
                    .build());
        }
        int penult = totalChapters - 1;
        var activeSeed = new ChapterSummaryEntity.SeedEntry();
        activeSeed.setForeshadowId("F" + penult + "-1");
        activeSeed.setContent("当前活跃线索");
        activeSeed.setExcerpt("当前活跃线索");
        activeSeed.setResolvable(true);
        list.add(ChapterSummaryEntity.builder()
                .chapterNo(penult)
                .title("前夜收拾")
                .summary("一家人清点搬家纸箱并确认房东交接时间。")
                .timePoint("2002年5月第14天夜")
                .placePoint("旧弄堂")
                .foreshadowSeeds(List.of(activeSeed))
                .foreshadowingNew(List.of("当前活跃线索"))
                .build());
        list.add(ChapterSummaryEntity.builder()
                .chapterNo(totalChapters)
                .title("今夜风平")
                .summary("最后核对完钥匙清单，准备次日清晨搬家。")
                .timePoint("2002年5月第15天夜")
                .placePoint("旧弄堂")
                .stateSnapshot(ChapterSummaryEntity.StoryStateSnapshot.builder()
                        .currentTime("2002年5月第15天夜")
                        .currentPlace("旧弄堂")
                        .knownFacts(List.of("存款五千元", "月房贷两百三十元", "明天清晨与房东验房交接"))
                        .resolvedMilestones(List.of("完成搬家前打包"))
                        .openThreads(List.of(ChapterSummaryEntity.StoryStateSnapshot.OpenThread.builder()
                                .title("验房交接").status("待明早进行").startedChapter(penult).build()))
                        .characterSnapshots(List.of(ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot.builder()
                                .name("陆远山").state("准备次日验房").knows("知晓交接时间").build()))
                        .build())
                .build());
        return list;
    }
}
