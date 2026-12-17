package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EventCandidate;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange;
import cn.novel.yonren.domain.novel.model.valobj.narrative.EvidenceRef;
import cn.novel.yonren.domain.novel.model.valobj.narrative.NarrativeFrame;
import cn.novel.yonren.domain.novel.model.valobj.narrative.PlanBinding;
import cn.novel.yonren.domain.novel.model.valobj.narrative.RoutePatch;
import cn.novel.yonren.domain.novel.model.valobj.narrative.StoryEvent;
import cn.novel.yonren.domain.novel.model.valobj.plan.FactReference;
import cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.memory.CharacterStateProjector;
import cn.novel.yonren.domain.novel.service.armory.plan.FactReferenceSource;
import cn.novel.yonren.domain.novel.service.armory.plan.ScenePlanPolicy;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 长篇叙事偏差处理只读离线回放链（计划第二步交付物）：
 * <ul>
 *     <li>不修改任何正式书库目录，不修改生产代码，模型网关一旦被调用立即失败；</li>
 *     <li>方法 1 在纯内存中复现三大具体风险（expectedValue 同义改写误判、computeCauseHash 混入 L0 软提示及内存计数重启清零、entryStates 物品边界）与合成对照；</li>
 *     <li>方法 2 通过 {@code -Ddeviation.replay.stories=...} 读取显式指定的本地故事目录，输出 {@code target/deviation-replay/dependencies.csv}、{@code findings.csv}、{@code metrics.md}。</li>
 * </ul>
 */
class PlanDeviationReplayTest {

    private static final Pattern CHAPTER_HEADER = Pattern.compile("^第(\\d+)章\\s?(.*)$");
    private static final Path OUTPUT_DIR = Path.of("target", "deviation-replay");

    /** 严禁触发任何真实模型调用的守卫网关。 */
    private static final LlmGateway FORBIDDEN_LLM = (StoryVO.Module module, LlmCall call) -> {
        fail("只读离线回放链禁止调用任何模型网关：" + (call == null ? "null" : call.getLabel()));
        return "";
    };

    @Test
    void reproducesThreeCoreRisksAndSyntheticControlsWithoutAnyLlmCall() {
        assertFalse(FORBIDDEN_LLM.supportsDedicatedScene(null, null));

        // 1. 构造截至第 1 章的可信历史：通过 CharacterEvidenceBinder 签发真实人物决定 + 一条开放事件 + 一条物品状态变更
        String body1 = "陆远山拍板明天去厂里核实条款。周秀兰把工资信封交给了厂财务。";
        ChapterManuscript ms1 = new ChapterManuscript(1, "决断", body1);
        CharacterEffect rawDecision = new CharacterEffect(
                "陆远山", CharacterEffect.Kind.DECISION, "核实集资条款", CharacterEffect.State.ESTABLISHED,
                "决定明天去厂里核实条款", "陆远山拍板明天去厂里核实条款。", "正文明确描写", null);
        StoryEvent evt1 = new StoryEvent("evt-main-1", null, List.of("陆远山"),
                "陆远山能否核实集资条款？", null, List.of(), StoryEvent.Origin.CHARACTER_CHOICE,
                List.of(), List.of(), "拿到书面条款或确认无法获取");
        ChapterSummaryEntity s1 = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .title("决断")
                .manuscriptHash(ms1.hash())
                .characterEffects(List.of(rawDecision))
                .itemStates(List.of(new ChapterSummaryEntity.StateEntry("工资信封", "已交给厂财务", "周秀兰把工资信封交给了厂财务。")))
                .build();
        cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder.bind(s1, ms1, List.of(), false);
        CharacterEffect ch1Decision = s1.getCharacterEffects().get(0);
        String factId = ch1Decision.factId();
        EventChange openEvt1 = new EventChange(null, "evt-main-1", EventChange.Kind.OPEN, null, 1,
                List.of(new EvidenceRef(1, ms1.hash(), EvidenceRef.SourceType.MANUSCRIPT, "event",
                        0, 15, "陆远山拍板明天去厂里核实条款。", "EXPLICIT_NARRATION", null)),
                List.of(ch1Decision.effectId()), List.of(), List.of(), null, null, null, null);
        NarrativeReplay.NarrativeView emptyPrior = NarrativeReplay.through(List.of(), 0);
        s1.setNarrativeFrame(NarrativeFrameBuilder.build(emptyPrior, s1, ms1,
                List.of(evt1), List.of(openEvt1), List.of(), "narrative-v1"));

        List<ChapterSummaryEntity> history1 = List.of(s1);
        NarrativeReplay.NarrativeView view1 = NarrativeReplay.through(history1, 1);
        CharacterStateProjector.Snapshot snap1 = CharacterStateProjector.project(history1, 2);
        assertTrue(snap1.facts().containsKey(factId), "签发后的人物决定必须进入可信投影");

        // 风险 2 验证 A：同一来源、同一未变更的决定（expectedEffectId 一致）仅措辞改写 -> 不得误判为硬冲突
        ChapterPlanItemEntity paraphrasePlan = ChapterPlanItemEntity.builder()
                .chapterNo(2)
                .title("赴厂")
                .planBinding(new PlanBinding(2, null, null, null, view1.viewHash(), snap1.hash(),
                        List.of(), List.of(new PlanBinding.Dependency(
                                PlanBinding.DependencyKind.REQUIRES_STATE, factId, "ESTABLISHED",
                                "CHAPTER", "决定次日赴厂核实条款", ch1Decision.effectId())), List.of(), null, null))
                .scenes(List.of(new ScenePlan("ch-2-scene-1", List.of("陆远山"), "赴厂核实", null,
                        List.of(), "核对条款", "正常", null, null, null, null)))
                .build();
        PlanImpactPolicy.ImpactReport paraphraseReport = PlanImpactPolicy.analyze(
                paraphrasePlan, view1, snap1, Set.of(), paraphrasePlan);
        assertFalse(paraphraseReport.hasHardConflict(),
                "同一未变更的人物决定（effectId 一致）仅措辞改写不得误判为硬冲突");

        // 风险 2 验证 B：同状态 ESTABLISHED 但后文实际更新了决定内容（生成新 effectId）-> 必须捕获为 L2 硬冲突，绝不漏判
        String body1Updated = "陆远山改了主意，拍板直接拒绝交清集资尾款不再核实。";
        ChapterManuscript ms1Updated = new ChapterManuscript(2, "改意", body1Updated);
        ChapterSummaryEntity s2Updated = ChapterSummaryEntity.builder()
                .chapterNo(2).title("改意").manuscriptHash(ms1Updated.hash())
                .characterEffects(List.of(new CharacterEffect(
                        "陆远山", CharacterEffect.Kind.DECISION, "核实集资条款", CharacterEffect.State.ESTABLISHED,
                        "决定直接拒绝交清集资尾款不再核实", body1Updated, "正文明确描写", factId)))
                .build();
        cn.novel.yonren.domain.novel.service.armory.memory.CharacterEvidenceBinder.bind(s2Updated, ms1Updated, history1, false);
        CharacterStateProjector.Snapshot snapAfterChange = CharacterStateProjector.project(List.of(s1, s2Updated), 3);
        ChapterPlanItemEntity reversedPlan = ChapterPlanItemEntity.builder()
                .chapterNo(3)
                .title("按旧决定赴厂")
                .planBinding(new PlanBinding(3, null, null, null, view1.viewHash(), snap1.hash(),
                        List.of(), List.of(new PlanBinding.Dependency(
                                PlanBinding.DependencyKind.REQUIRES_STATE, factId, "ESTABLISHED",
                                "CHAPTER", ch1Decision.value(), ch1Decision.effectId())), List.of(), null, null))
                .scenes(List.of(new ScenePlan("ch-3-scene-1", List.of("陆远山"), "赴厂核实", null,
                        List.of(), "核对", "正常", null, null, null, null)))
                .build();
        PlanImpactPolicy.ImpactReport reversedReport = PlanImpactPolicy.analyze(
                reversedPlan, view1, snapAfterChange, Set.of(), reversedPlan);
        assertTrue(reversedReport.hasHardConflict(), "同状态实质决定更新（新 effectId 且值变化）必须被识别为硬冲突");
        assertTrue(reversedReport.findings().stream().anyMatch(f -> "CHARACTER_PREMISE_INVALIDATED".equals(f.code())));

        // 风险 1 / 现状能力边界实证：物品类 entryStates 状态迁移（未拆封 -> 已交给厂财务）当前不触发 STALE_SCENE_PREMISE
        ChapterPlanItemEntity staleItemEntryPlan = ChapterPlanItemEntity.builder()
                .chapterNo(2)
                .title("取信封")
                .scenes(List.of(new ScenePlan("ch-2-scene-1", List.of("周秀兰"), "从抽屉取未拆封工资信封", null,
                        List.of(new FactReference("ITEM", null, null, "工资信封", "未拆封，仍在抽屉里", null)),
                        "拿钱", "正常", null, null, null, null)))
                .build();
        PlanImpactPolicy.ImpactReport itemEntryReport = PlanImpactPolicy.analyze(
                staleItemEntryPlan, view1, snap1, Set.of(), staleItemEntryPlan);
        assertFalse(itemEntryReport.hasHardConflict(),
                "复现现状代码边界：PlanImpactPolicy 仅对 character+key 的 WITHDRAWN/FAILED 触发 STALE_SCENE_PREMISE，不拦截物品状态迁移");

        // 风险 3 实证 A：无关事件触发 L0 停滞软提示会改变同一硬冲突的 causeHash，从而绕过 maxReplansPerCause 上限
        StoryEvent evtOther = new StoryEvent("evt-other-stall", null, List.of("周秀兰"),
                "旧书摊蓝皮书能否买到？", null, List.of(), StoryEvent.Origin.WORLD_EVENT,
                List.of(), List.of(), "买到或卖完");
        ChapterSummaryEntity s1WithOther = ChapterSummaryEntity.builder()
                .chapterNo(1).title("决断").manuscriptHash(ms1.hash())
                .characterEffects(List.of(ch1Decision)).build();
        EventChange openOther = new EventChange("chg-2", "evt-other-stall", EventChange.Kind.OPEN, null, 1,
                List.of(new EvidenceRef(1, ms1.hash(), EvidenceRef.SourceType.MANUSCRIPT, "event",
                        0, 15, "陆远山拍板明天去厂里核实条款。", "EXPLICIT_NARRATION", null)),
                List.of(), List.of(), List.of(), null, null, null, null);
        s1WithOther.setNarrativeFrame(NarrativeFrameBuilder.build(emptyPrior, s1WithOther, ms1,
                List.of(evt1, evtOther), List.of(openEvt1, openOther), List.of(), "narrative-v1"));

        String body2 = "周秀兰路过旧书摊又看了一眼蓝皮书。";
        ChapterManuscript ms2 = new ChapterManuscript(2, "触达1", body2);
        ChapterSummaryEntity s2 = ChapterSummaryEntity.builder().chapterNo(2).title("触达1").manuscriptHash(ms2.hash()).build();
        EventChange touch1 = new EventChange("chg-3", "evt-other-stall", EventChange.Kind.TOUCH_NO_PROGRESS, null, 2,
                List.of(new EvidenceRef(2, ms2.hash(), EvidenceRef.SourceType.MANUSCRIPT, "event",
                        0, body2.length(), body2, "EXPLICIT_NARRATION", null)),
                List.of(), List.of(), List.of(), null, null, null, null);
        NarrativeReplay.NarrativeView v1Other = NarrativeReplay.through(List.of(s1WithOther), 1);
        s2.setNarrativeFrame(NarrativeFrameBuilder.build(v1Other, s2, ms2, List.of(), List.of(touch1), List.of(), "narrative-v1"));

        String body3 = "周秀兰再次路过旧书摊看了一眼蓝皮书。";
        ChapterManuscript ms3 = new ChapterManuscript(3, "触达2", body3);
        ChapterSummaryEntity s3 = ChapterSummaryEntity.builder().chapterNo(3).title("触达2").manuscriptHash(ms3.hash()).build();
        EventChange touch2 = new EventChange("chg-4", "evt-other-stall", EventChange.Kind.TOUCH_NO_PROGRESS, null, 3,
                List.of(new EvidenceRef(3, ms3.hash(), EvidenceRef.SourceType.MANUSCRIPT, "event",
                        0, body3.length(), body3, "EXPLICIT_NARRATION", null)),
                List.of(), List.of(), List.of(), null, null, null, null);
        NarrativeReplay.NarrativeView v2Other = NarrativeReplay.through(List.of(s1WithOther, s2), 2);
        s3.setNarrativeFrame(NarrativeFrameBuilder.build(v2Other, s3, ms3, List.of(), List.of(touch2), List.of(), "narrative-v1"));

        List<ChapterSummaryEntity> historyStalled = List.of(s1WithOther, s2, s3);
        NarrativeReplay.NarrativeView viewNoStall = NarrativeReplay.through(historyStalled, 3, 5);
        NarrativeReplay.NarrativeView viewWithStall = NarrativeReplay.through(historyStalled, 3, 2);
        assertTrue(viewNoStall.stallReviewEventIds().isEmpty());
        assertEquals(List.of("evt-other-stall"), viewWithStall.stallReviewEventIds());

        ChapterPlanItemEntity ch4HardConflict = ChapterPlanItemEntity.builder()
                .chapterNo(4)
                .title("硬冲突章")
                .planBinding(new PlanBinding(4, null, null, null, viewNoStall.viewHash(), snap1.hash(),
                        List.of(), List.of(new PlanBinding.Dependency(
                                PlanBinding.DependencyKind.REQUIRES_STATE, factId, "ESTABLISHED",
                                "CHAPTER", "决定直接交清集资尾款不再核实")), List.of(), null, null))
                .scenes(List.of(new ScenePlan("ch-4-scene-1", List.of("陆远山"), "交钱", null,
                        List.of(), "付款", "正常", null, null, null, null)))
                .build();
        PlanImpactPolicy.ImpactReport rWithoutStall = PlanImpactPolicy.analyze(
                ch4HardConflict, viewNoStall, snap1, Set.of(), ch4HardConflict);
        PlanImpactPolicy.ImpactReport rWithStall = PlanImpactPolicy.analyze(
                ch4HardConflict, viewWithStall, snap1, Set.of(), ch4HardConflict);
        assertEquals(rWithoutStall.causeHash(), rWithStall.causeHash(),
                "修复后：存在硬冲突时，无关 L0 停滞提示 EVENT_STALL_REVIEW 不得改变同一硬冲突的 causeHash");

        // 风险 3 验证 B：重排计数通过 GenerationJob 序列化持久化和恢复后，同章同因不再重复消耗重排配额
        StoryProperties.NarrativeProperties l2Props = new StoryProperties.NarrativeProperties();
        l2Props.setMode(StoryProperties.NarrativeProperties.Mode.APPLY);
        l2Props.setMaxAutoScope(StoryProperties.NarrativeProperties.AutoScope.L2);
        l2Props.setMaxReplansPerCause(1);

        EffectivePlanService service = new EffectivePlanService();
        AtomicInteger replanCalls = new AtomicInteger();
        EffectivePlanService.SingleChapterReplanner stubReplanner = (orig, report, guidance) -> {
            replanCalls.incrementAndGet();
            return ScenePlanPolicy.copyWithScenes(orig, orig.getScenes());
        };
        var persistedJob = new cn.novel.yonren.domain.novel.service.job.GenerationJob();
        Map<String, Integer> inMemoryAttempts = persistedJob.snapshotReplanAttempts();
        var firstAttempt = service.prepare(new EffectivePlanService.PrepareRequest(
                null, null, ch4HardConflict, historyStalled, null, null, null, l2Props, false,
                inMemoryAttempts, stubReplanner));
        assertTrue(firstAttempt.isBlocked());
        assertEquals(1, replanCalls.get());
        persistedJob.recordReplanAttempts(inMemoryAttempts);

        // 模拟落盘 job-status.json 后进程重启恢复：同章同因（即便同时附带无关 L0 停滞提示）不再重复重排
        var restoredJob = JSON.parseObject(JSON.toJSONString(persistedJob),
                cn.novel.yonren.domain.novel.service.job.GenerationJob.class);
        Map<String, Integer> restoredAttempts = restoredJob.snapshotReplanAttempts();
        var attemptAfterRestart = service.prepare(new EffectivePlanService.PrepareRequest(
                null, null, ch4HardConflict, historyStalled, null, null, null, l2Props, false,
                restoredAttempts, stubReplanner));
        assertTrue(attemptAfterRestart.isBlocked());
        assertEquals(1, replanCalls.get(),
                "修复后：恢复作业计数后同章同因不得再次触发重排");

        // 合成 L1 重复动作对照（模拟第 13 章重演「已完成抄录章程」）：验证首次判定保留且空 steps 下不会触发 L1
        String body12 = "陆远山去财务处抄回了集资章程抄本。";
        ChapterManuscript ms12 = new ChapterManuscript(12, "抄录", body12);
        FactReference verifiedCompleted = new FactReference("ITEM", 12, ms12.hash(), "集资章程抄本", "已抄回", body12);
        ScenePlan repeatScene = new ScenePlan("ch-13-scene-1", List.of("陆远山"), "去财务处抄回集资章程抄本", null,
                List.of(verifiedCompleted), "拿到条款", "正常", null, null, null,
                new SceneCausality(List.of(), List.of(), null, List.of(verifiedCompleted)));
        ChapterPlanItemEntity ch13Synthetic = ChapterPlanItemEntity.builder()
                .chapterNo(13)
                .title("合成重演")
                .scenes(List.of(repeatScene))
                .build();
        PlanImpactPolicy.ImpactReport ch13First = PlanImpactPolicy.analyze(
                ch13Synthetic, view1, snap1, Set.of(verifiedCompleted), ch13Synthetic);
        assertEquals(RoutePatch.Scope.NONE, ch13First.maxScope(),
                "注意 ScenePlanPolicy 仅检查 steps 中显式步骤动作的 COMPLETED_ACTION_REPEAT，steps 为空（与新书 24 场现状一致）时不会触发 L1");
    }

    @Test
    void replaysExplicitLocalStoriesReadOnlyAndWritesAuditArtifacts() throws Exception {
        String rawProp = System.getProperty("deviation.replay.stories");
        Assumptions.assumeTrue(StringUtils.isNotBlank(rawProp),
                "未传入 -Ddeviation.replay.stories，跳过本地存档只读回放（默认离线单测不受外部书库影响）");

        List<Path> storyDirs = new ArrayList<>();
        for (String part : rawProp.split(";")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                Path p = Path.of(trimmed);
                assertTrue(Files.isDirectory(p), "指定故事目录不存在：" + p);
                storyDirs.add(p);
            }
        }
        assertFalse(storyDirs.isEmpty(), "至少需要一个有效故事目录");

        Files.createDirectories(OUTPUT_DIR);
        List<String> depRows = new ArrayList<>();
        depRows.add("story_id,chapter_no,source_kind,scene_id,target_or_subject,expected_state,expected_value_or_status,chapter_no_declared,in_prior_catalog_or_ledger,verified_against_manuscript,initial_finding_codes,note");

        List<String> findingRows = new ArrayList<>();
        findingRows.add("story_id,chapter_no,layer,attribution_bucket,code_or_kind,scope,hard_conflict,target,archived_result,rebound_current_binder_result,detail");

        StringBuilder metrics = new StringBuilder();
        metrics.append("# 长篇叙事偏差只读回放报告（第二步交付）\n\n");
        metrics.append("- 外部模型调用次数：`0`（注入阻断替身，任何调用即失败）\n");
        metrics.append("- 原目录写入次数：`0`（运行前后逐文件 SHA-256 校验通过）\n\n");

        for (Path storyDir : storyDirs) {
            String storyId = storyDir.getFileName().toString();
            Map<Path, String> hashesBefore = snapshotReadOnlyHashes(storyDir);
            StoryReplaySummary summary = replayOneStory(storyDir, storyId, depRows, findingRows);
            Map<Path, String> hashesAfter = snapshotReadOnlyHashes(storyDir);
            assertEquals(hashesBefore, hashesAfter, "只读回放严禁改动输入目录中的任何文件：" + storyId);

            // 若为新 12 章核心开发集（20261217-story-0001 或其快照 story-20261217-0001），严格对齐 21 / 3 / 41 / 0 计数与检查点恢复
            if (storyId.contains("20261217-story-0001") || storyId.contains("story-20261217-0001")) {
                assertEquals(24, summary.totalScenes, "新12章场景总数应为 24");
                assertEquals(21, summary.requiresStateCount, "REQUIRES_STATE 总数应为 21");
                assertEquals(10, summary.requiresStateChapters.size(), "REQUIRES_STATE 分布章数应为 10");
                assertEquals(3, summary.requiresOpenCount, "REQUIRES_OPEN 总数应为 3");
                assertEquals(41, summary.entryStatesTotal, "entryStates 总数应为 41");
                assertEquals(0, summary.constraintsCount, "causality.constraints 总数应为 0");
                assertEquals(0, summary.entryStatesWithChapterNo, "原存档 entryStates 均未填 chapterNo");
                assertTrue(summary.checkpointsVerified >= 3, "第 5/10/12 章检查点恢复一致性应全部通过");
            }

            metrics.append("## ").append(storyId).append("\n\n");
            metrics.append("| 指标 | 数值 |\n|---|---:|\n");
            metrics.append("| 章节 / 计划 / 场景数 | ").append(summary.chapters).append(" / ")
                    .append(summary.plans).append(" / ").append(summary.totalScenes).append(" |\n");
            metrics.append("| 稿件哈希与历史帧链校验 | ").append(summary.hashVerified).append("/")
                    .append(summary.chapters).append("（损坏帧 ").append(summary.corruptedFrames).append("） |\n");
            metrics.append("| 检查点与完整前缀恢复一致 | ").append(summary.checkpointsVerified).append("/")
                    .append(summary.checkpointsFound).append(" |\n");
            metrics.append("| REQUIRES_STATE（跨章数） | ").append(summary.requiresStateCount)
                    .append("（").append(summary.requiresStateChapters.size()).append(" 章） |\n");
            metrics.append("| REQUIRES_OPEN | ").append(summary.requiresOpenCount).append(" |\n");
            metrics.append("| entryStates（人物 / 物品 / 含chapterNo） | ").append(summary.entryStatesTotal)
                    .append("（").append(summary.entryStatesCharacter).append(" / ")
                    .append(summary.entryStatesItem).append(" / ")
                    .append(summary.entryStatesWithChapterNo).append("） |\n");
            metrics.append("| entryStates 回查正文通过 / 未通过 | ").append(summary.entryStatesVerified)
                    .append(" / ").append(summary.entryStatesTotal - summary.entryStatesVerified).append(" |\n");
            metrics.append("| causality.constraints | ").append(summary.constraintsCount).append(" |\n");
            metrics.append("| 逐章新入目录事实（旧连续匹配 / 现可回查） | ").append(summary.exactFacts)
                    .append(" / ").append(summary.verifiedFacts).append(" |\n");
            metrics.append("| 其中物品（旧连续匹配 / 现可回查） | ").append(summary.exactItems)
                    .append(" / ").append(summary.verifiedItems).append(" |\n");
            metrics.append("| 写前 PlanImpactPolicy 硬冲突 / L0 软提示 | ").append(summary.preWriteHardFindings)
                    .append(" / ").append(summary.preWriteSoftFindings).append(" |\n");
            metrics.append("| 写后事件候选（存档签发变化 / 带拒收诊断候选） | ").append(summary.archivedEventChanges)
                    .append(" / ").append(summary.archivedRejectedCandidates).append(" |\n");
            metrics.append("| 带诊断候选独立重绑有变化（含已入账，不能视为新增） | ").append(summary.reboundRecoveredCandidates)
                    .append(" / ").append(summary.archivedRejectedCandidates).append(" |\n");
            metrics.append("| 存档中 planBinding.narrativeViewHash 与写前重放一致 | ").append(summary.viewHashMatches)
                    .append("/").append(summary.plansWithBinding).append(" |\n");
            metrics.append("| 存档中 planBinding.characterProjectionHash 与写前投影一致 | ").append(summary.charHashMatches)
                    .append("/").append(summary.plansWithBinding).append(" |\n\n");
        }

        Files.writeString(OUTPUT_DIR.resolve("dependencies.csv"), String.join("\n", depRows) + "\n", StandardCharsets.UTF_8);
        Files.writeString(OUTPUT_DIR.resolve("findings.csv"), String.join("\n", findingRows) + "\n", StandardCharsets.UTF_8);
        Files.writeString(OUTPUT_DIR.resolve("metrics.md"), metrics.toString(), StandardCharsets.UTF_8);
    }

    private StoryReplaySummary replayOneStory(Path storyDir, String storyId,
                                              List<String> depRows, List<String> findingRows) throws Exception {
        StoryReplaySummary sum = new StoryReplaySummary();
        Path memDir = storyDir.resolve("memory");
        List<ChapterSummaryEntity> history = JSON.parseArray(
                Files.readString(memDir.resolve("summaries.json"), StandardCharsets.UTF_8),
                ChapterSummaryEntity.class);
        sum.chapters = history.size();

        // 读取每章正式稿并校验稿件哈希，装配只读 IStoryRepository 供 FactReferenceSource.planReviewer 使用
        IStoryRepository readOnlyRepo = mock(IStoryRepository.class);
        Map<Integer, ChapterManuscript> manuscripts = new LinkedHashMap<>();
        for (int n = 1; n <= history.size(); n++) {
            ChapterSummaryEntity s = history.get(n - 1);
            assertEquals(n, s.getChapterNo(), "摘要章号不连续：" + storyId);
            String raw = Files.readString(storyDir.resolve("chapters/chapter-%04d.txt".formatted(n)), StandardCharsets.UTF_8);
            String[] split = raw.split("\n", 2);
            Matcher header = CHAPTER_HEADER.matcher(split[0].trim());
            assertTrue(header.matches() && Integer.parseInt(header.group(1)) == n, "章头异常：" + storyId + " ch=" + n);
            String title = header.group(2);
            String body = split.length > 1 ? split[1] : "";
            ChapterManuscript ms = new ChapterManuscript(n, title, body);
            manuscripts.put(n, ms);
            if (s.getManuscriptHash() != null) {
                assertEquals(ms.hash(), s.getManuscriptHash(), "稿件哈希不一致：" + storyId + " ch=" + n);
                sum.hashVerified++;
            }
            ChapterContentEntity contentEntity = ChapterContentEntity.builder()
                    .chapterNo(n).title(title).content(body).build();
            when(readOnlyRepo.readChapter(storyDir, n)).thenReturn(contentEntity);
        }

        // 收集正式计划 output-NNNN.json
        Map<Integer, ChapterPlanItemEntity> plansByChapter = new TreeMap<>();
        Path genDir = storyDir.resolve("generation-records");
        if (Files.isDirectory(genDir)) {
            try (var stream = Files.walk(genDir, 2)) {
                stream.filter(p -> p.getFileName().toString().matches("output-\\d+\\.json"))
                        .sorted()
                        .forEach(p -> {
                            try {
                                ChapterPlanItemEntity item = JSON.parseObject(
                                        Files.readString(p, StandardCharsets.UTF_8), ChapterPlanItemEntity.class);
                                if (item != null && item.getChapterNo() != null) {
                                    plansByChapter.put(item.getChapterNo(), item);
                                }
                            } catch (Exception e) {
                                throw new RuntimeException(e);
                            }
                        });
            }
        }
        sum.plans = plansByChapter.size();

        // 读取 mechanical-events.jsonl 中各章 event-extraction（用于写后双列归因）
        Map<Integer, JSONObject> extractionByChapter = new LinkedHashMap<>();
        Path mechPath = memDir.resolve("mechanical-events.jsonl");
        if (Files.exists(mechPath)) {
            for (String line : Files.readAllLines(mechPath, StandardCharsets.UTF_8)) {
                if (StringUtils.isBlank(line)) continue;
                JSONObject obj = JSON.parseObject(line);
                if ("event-extraction".equals(obj.getString("type"))) {
                    extractionByChapter.put(obj.getIntValue("chapterNo"), obj);
                }
            }
        }

        // 逐章写前 + 写后回放
        for (int n = 1; n <= history.size(); n++) {
            List<ChapterSummaryEntity> prefix = history.subList(0, n - 1);
            ChapterSummaryEntity curSummary = history.get(n - 1);
            // 只统计本章新记录。目录不截条数，章号、稿件哈希仍由生产代码验证。
            for (var fact : FactReferenceSource.select(history.subList(0, n), n + 1, readOnlyRepo, storyDir, Integer.MAX_VALUE)) {
                if (fact.chapterNo() != n) continue;
                boolean exact = manuscripts.get(n).content().contains(fact.evidence());
                sum.verifiedFacts++;
                if (exact) sum.exactFacts++;
                if ("ITEM".equals(fact.ledger())) {
                    sum.verifiedItems++;
                    if (exact) sum.exactItems++;
                }
                if (!exact) findingRows.add(csv(storyId, n, "CATALOG", "RECOVERED_REFERENCE",
                        fact.ledger(), "NONE", false, fact.subject(), "NOT_CONTIGUOUS", "LOCATED", fact.evidence()));
            }
            NarrativeReplay.NarrativeView priorView = NarrativeReplay.through(prefix, n - 1);
            NarrativeReplay.NarrativeView postView = NarrativeReplay.through(history, n);
            if (postView.hasHistoryCorruption()) {
                sum.corruptedFrames++;
            }
            if (curSummary.getNarrativeFrame() != null && curSummary.getNarrativeFrame().changes() != null) {
                sum.archivedEventChanges += curSummary.getNarrativeFrame().changes().size();
            }

            CharacterStateProjector.Snapshot charSnap = CharacterStateProjector.project(prefix, n);
            ChapterPlanItemEntity plan = plansByChapter.get(n);
            if (plan != null) {
                PlanBinding binding = plan.getPlanBinding();
                if (binding != null) {
                    sum.plansWithBinding++;
                    if (Objects.equals(priorView.viewHash(), binding.narrativeViewHash())) sum.viewHashMatches++;
                    if (Objects.equals(charSnap.hash(), binding.characterProjectionHash())) sum.charHashMatches++;
                }

                // 与 EffectivePlanService.analyze 完全一致：调用 FactReferenceSource.planReviewer + PlanImpactPolicy 五参数重载
                var reviewer = FactReferenceSource.planReviewer(prefix, n, readOnlyRepo, storyDir);
                FactReferenceSource.HydratedFacts hydrated = reviewer.apply(plan);
                PlanImpactPolicy.ImpactReport initialReport = PlanImpactPolicy.analyze(
                        plan, priorView, charSnap, hydrated.verifiedReferences(), hydrated.resolvedItem());

                for (PlanImpactPolicy.ImpactFinding f : initialReport.findings()) {
                    if (f.hardConflict()) sum.preWriteHardFindings++;
                    else sum.preWriteSoftFindings++;
                    findingRows.add(csv(storyId, n, "PRE_WRITE", "PLAN_DEPENDENCY_CHECK", f.code(),
                            f.requiredScope(), f.hardConflict(), f.targetId(),
                            "HARD=" + f.hardConflict(), "N/A", f.detail()));
                }

                // 统计并记录全部依赖与入场状态
                if (binding != null && binding.dependsOn() != null) {
                    for (PlanBinding.Dependency dep : binding.dependsOn()) {
                        if (dep == null) continue;
                        if (dep.kind() == PlanBinding.DependencyKind.REQUIRES_STATE) {
                            sum.requiresStateCount++;
                            sum.requiresStateChapters.add(n);
                            boolean inPrior = charSnap.facts() != null && charSnap.facts().containsKey(dep.targetId());
                            String codes = matchingCodes(initialReport, dep.targetId());
                            depRows.add(csv(storyId, n, "REQUIRES_STATE", "", dep.targetId(),
                                    dep.expectedState(), dep.expectedValue(), "", inPrior, inPrior, codes, ""));
                        } else if (dep.kind() == PlanBinding.DependencyKind.REQUIRES_OPEN) {
                            sum.requiresOpenCount++;
                            boolean inPrior = priorView.eventOf(dep.targetId()) != null
                                    && priorView.isEventTrusted(dep.targetId());
                            String codes = matchingCodes(initialReport, dep.targetId());
                            depRows.add(csv(storyId, n, "REQUIRES_OPEN", "", dep.targetId(),
                                    dep.expectedState(), "", "", inPrior, inPrior, codes, ""));
                        }
                    }
                }

                List<ScenePlan> scenes = plan.getScenes() == null ? List.of() : plan.getScenes();
                sum.totalScenes += scenes.size();
                List<ScenePlan> resolvedScenes = hydrated.resolvedItem() != null && hydrated.resolvedItem().getScenes() != null
                        ? hydrated.resolvedItem().getScenes() : List.of();
                for (int si = 0; si < scenes.size(); si++) {
                    ScenePlan sc = scenes.get(si);
                    ScenePlan resolvedSc = si < resolvedScenes.size() ? resolvedScenes.get(si) : null;
                    if (sc == null) continue;
                    String sid = StringUtils.defaultIfBlank(sc.id(), "scene-" + (si + 1));
                    if (sc.entryStates() != null) {
                        for (FactReference ref : sc.entryStates()) {
                            if (ref == null) continue;
                            sum.entryStatesTotal++;
                            if (ref.chapterNo() != null) sum.entryStatesWithChapterNo++;
                            boolean isChar = isCharacterSubject(ref, prefix);
                            if (isChar) sum.entryStatesCharacter++;
                            else sum.entryStatesItem++;
                            boolean verified = resolvedSc != null && resolvedSc.entryStates() != null
                                    && resolvedSc.entryStates().stream().anyMatch(r -> r != null
                                            && Objects.equals(r.subject(), ref.subject())
                                            && hydrated.verifiedReferences().contains(r));
                            if (verified) sum.entryStatesVerified++;
                            String note = isChar ? "CHARACTER_ENTRY" : "ITEM_ENTRY_NOT_CHECKED_BY_STALE_PREMISE";
                            depRows.add(csv(storyId, n, "ENTRY_STATE", sid, ref.subject(),
                                    ref.ledger(), ref.status(), ref.chapterNo(), "UNKNOWN_PROMPT",
                                    verified, matchingCodes(initialReport, ref.subject()), note));
                        }
                    }
                    if (sc.causality() != null && sc.causality().constraints() != null) {
                        for (FactReference ref : sc.causality().constraints()) {
                            if (ref == null) continue;
                            sum.constraintsCount++;
                            boolean verified = hydrated.verifiedReferences().contains(ref);
                            depRows.add(csv(storyId, n, "CAUSALITY_CONSTRAINT", sid, ref.subject(),
                                    ref.ledger(), ref.status(), ref.chapterNo(), "UNKNOWN_PROMPT",
                                    verified, matchingCodes(initialReport, ref.subject()), ""));
                        }
                    }
                }
            }

            // 写后双列归因（原存档当时被拒 vs 现行最新 EventEvidenceBinder 重绑结果），并区分上游账本滞后
            JSONObject ext = extractionByChapter.get(n);
            if (ext != null && ext.getJSONObject("rejected") != null) {
                JSONObject rejMap = ext.getJSONObject("rejected");
                Map<String, String> refTable = new LinkedHashMap<>();
                JSONObject refsObj = ext.getJSONObject("refs");
                if (refsObj != null) {
                    refsObj.forEach((k, v) -> refTable.put(k, String.valueOf(v)));
                }
                List<String> archivedReasons = curSummary.getNarrativeDiagnostics() == null ? List.of()
                        : curSummary.getNarrativeDiagnostics().stream().map(d -> d.reason()).toList();
                for (String key : rejMap.keySet()) {
                    sum.archivedRejectedCandidates++;
                    EventCandidate cand = rejMap.getJSONObject(key).to(EventCandidate.class);
                    ChapterSummaryEntity copy = JSON.parseObject(JSON.toJSONString(curSummary), ChapterSummaryEntity.class);
                    copy.setNarrativeFrame(null);
                    copy.setNarrativeDiagnostics(List.of());
                    copy.setEventReferenceTable(refTable);
                    copy.setEventCandidates(List.of(cand));
                    EventEvidenceBinder.Bound rebound = EventEvidenceBinder.bind(prefix, priorView, copy, manuscripts.get(n));
                    boolean recovered = !rebound.changes().isEmpty();
                    if (recovered) sum.reboundRecoveredCandidates++;
                    String reboundText = recovered
                            ? rebound.changes().stream().map(c -> c.kind() + "/" + c.evidenceRefs().size()).toList().toString()
                            : "REJECTED:" + (copy.getNarrativeDiagnostics() == null ? "[]"
                                    : copy.getNarrativeDiagnostics().stream().map(d -> d.reason()).toList());
                    String target = cand.ref() != null ? refTable.getOrDefault(cand.ref(), cand.ref()) : "NEW_OPEN";
                    String bucket = (cand.kind() == EventChange.Kind.CLOSE || cand.kind() == EventChange.Kind.ADVANCE)
                            ? "ADVANCE_OR_CLOSE_DIAGNOSTIC" : "OPEN_OR_OTHER_DIAGNOSTIC";
                    findingRows.add(csv(storyId, n, "POST_WRITE", bucket,
                            cand.kind() == null ? "NULL" : cand.kind().name(), "UPSTREAM_BINDER", false, target,
                            "ARCHIVED_DIAGNOSTIC:" + archivedReasons, reboundText,
                            "fact=" + StringUtils.defaultString(cand.fact())));
                }
            }
        }

        // 检查点恢复一致性校验（针对第 5/10/12 章等已保存检查点）
        Path cpRoot = memDir.resolve("checkpoints");
        if (Files.isDirectory(cpRoot)) {
            try (var cps = Files.list(cpRoot)) {
                List<Path> cpDirs = cps.filter(Files::isDirectory).sorted().toList();
                for (Path cpDir : cpDirs) {
                    Path cpSumFile = cpDir.resolve("snapshot/memory/summaries.json");
                    if (!Files.exists(cpSumFile)) continue;
                    sum.checkpointsFound++;
                    List<ChapterSummaryEntity> cpHistory = JSON.parseArray(
                            Files.readString(cpSumFile, StandardCharsets.UTF_8), ChapterSummaryEntity.class);
                    int through = cpHistory.size();
                    if (through == 0 || through > history.size()) continue;
                    NarrativeReplay.NarrativeView cpView = NarrativeReplay.through(cpHistory, through);
                    NarrativeReplay.NarrativeView fullView = NarrativeReplay.through(history.subList(0, through), through);
                    assertEquals(fullView.viewHash(), cpView.viewHash(), "检查点视图哈希与完整前缀不一致：" + cpDir.getFileName());
                    assertEquals(fullView.openEventIds(), cpView.openEventIds());
                    assertEquals(fullView.closedEventIds(), cpView.closedEventIds());
                    assertEquals(fullView.unconsumedConsequences(), cpView.unconsumedConsequences());
                    assertEquals(fullView.stallReviewEventIds(), cpView.stallReviewEventIds());
                    ChapterPlanItemEntity nextPlan = plansByChapter.get(through + 1);
                    if (nextPlan != null) {
                        var cpChar = CharacterStateProjector.project(cpHistory, through + 1);
                        var fullChar = CharacterStateProjector.project(history.subList(0, through), through + 1);
                        var cpReport = PlanImpactPolicy.analyze(nextPlan, cpView, cpChar, Set.of(), nextPlan);
                        var fullReport = PlanImpactPolicy.analyze(nextPlan, fullView, fullChar, Set.of(), nextPlan);
                        assertEquals(fullReport.maxScope(), cpReport.maxScope(), "检查点与完整前缀影响范围不一致");
                        assertEquals(fullReport.causeHash(), cpReport.causeHash(), "检查点与完整前缀原因哈希不一致");
                    }
                    sum.checkpointsVerified++;
                }
            }
        }

        return sum;
    }

    private static boolean isCharacterSubject(FactReference ref, List<ChapterSummaryEntity> prefix) {
        if ("CHARACTER".equalsIgnoreCase(ref.ledger())) return true;
        if ("ITEM".equalsIgnoreCase(ref.ledger())) return false;
        String subj = StringUtils.trimToEmpty(ref.subject());
        for (int i = prefix.size() - 1; i >= 0; i--) {
            ChapterSummaryEntity s = prefix.get(i);
            if (s.getCharacterStates() != null && s.getCharacterStates().stream()
                    .anyMatch(c -> c != null && subj.equals(StringUtils.trimToEmpty(c.getName())))) {
                return true;
            }
            if (s.getItemStates() != null && s.getItemStates().stream()
                    .anyMatch(it -> it != null && subj.equals(StringUtils.trimToEmpty(it.getName())))) {
                return false;
            }
        }
        return false;
    }

    private static String matchingCodes(PlanImpactPolicy.ImpactReport report, String target) {
        if (report == null || report.findings() == null || StringUtils.isBlank(target)) return "";
        return report.findings().stream()
                .filter(f -> target.equals(f.targetId()))
                .map(PlanImpactPolicy.ImpactFinding::code)
                .distinct()
                .reduce((a, b) -> a + ";" + b)
                .orElse("");
    }

    private static Map<Path, String> snapshotReadOnlyHashes(Path storyDir) throws Exception {
        Map<Path, String> map = new TreeMap<>();
        List<Path> targets = new ArrayList<>();
        Path chaptersDir = storyDir.resolve("chapters");
        if (Files.isDirectory(chaptersDir)) {
            try (var s = Files.list(chaptersDir)) {
                s.filter(Files::isRegularFile).forEach(targets::add);
            }
        }
        for (String rel : List.of("memory/summaries.json", "memory/mechanical-events.jsonl")) {
            Path p = storyDir.resolve(rel);
            if (Files.exists(p)) targets.add(p);
        }
        Path genDir = storyDir.resolve("generation-records");
        if (Files.isDirectory(genDir)) {
            try (var s = Files.walk(genDir, 2)) {
                s.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().matches("output-\\d+\\.json"))
                        .forEach(targets::add);
            }
        }
        targets.sort(Comparator.naturalOrder());
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (Path p : targets) {
            md.reset();
            map.put(p, HexFormat.of().formatHex(md.digest(Files.readAllBytes(p))));
        }
        return map;
    }

    private static String csv(Object... cols) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.length; i++) {
            if (i > 0) sb.append(',');
            String s = cols[i] == null ? "" : String.valueOf(cols[i]).replace("\r", " ").replace("\n", " ");
            if (s.contains(",") || s.contains("\"")) {
                sb.append('"').append(s.replace("\"", "\"\"")).append('"');
            } else {
                sb.append(s);
            }
        }
        return sb.toString();
    }

    private static final class StoryReplaySummary {
        int chapters;
        int plans;
        int totalScenes;
        int hashVerified;
        int corruptedFrames;
        int checkpointsFound;
        int checkpointsVerified;
        int requiresStateCount;
        Set<Integer> requiresStateChapters = new LinkedHashSet<>();
        int requiresOpenCount;
        int entryStatesTotal;
        int entryStatesCharacter;
        int entryStatesItem;
        int entryStatesWithChapterNo;
        int entryStatesVerified;
        int constraintsCount;
        int preWriteHardFindings;
        int preWriteSoftFindings;
        int archivedEventChanges;
        int archivedRejectedCandidates;
        int exactFacts, verifiedFacts, exactItems, verifiedItems;
        int reboundRecoveredCandidates;
        int plansWithBinding;
        int viewHashMatches;
        int charHashMatches;
    }
}
