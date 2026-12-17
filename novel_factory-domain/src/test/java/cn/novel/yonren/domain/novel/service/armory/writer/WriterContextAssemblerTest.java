package cn.novel.yonren.domain.novel.service.armory.writer;

import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.memory.CharacterStateProjector;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WriterContextAssemblerTest {

    private static ScenePlan scene(String id, String location, String intention, String outcome, String... cast) {
        return new ScenePlan(id, List.of(cast), intention, "管事说没带钥匙", List.of(), outcome,
                "推进", List.of(), location, null);
    }

    private static ChapterPlanItemEntity item(ScenePlan... scenes) {
        return ChapterPlanItemEntity.builder().chapterNo(3).schemaVersion(2)
                .characters(List.of("沈砚", "周芸")).scenes(List.of(scenes)).build();
    }

    @Test
    void disabledSectionBudgetReallyKeepsAllLocationsTogether() {
        var plan = WriterContextAssembler.assemble(item(
                scene("s-1", "药铺", "借钥匙", "被拒"),
                scene("s-2", "后巷", "追查", "看见账本")), List.of(), 0);

        assertEquals(1, plan.sections().size());
        assertTrue(plan.sections().get(0).render().contains("借钥匙"));
        assertTrue(plan.sections().get(0).render().contains("看见账本"));
        assertFalse(plan.knowledgeBoundarySupplied());
    }

    @Test
    void writerReceivesVerificationSubjectAndCriterionWithoutInventedAlternative() {
        var causality = new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality(
                null, null, null, null, List.of(
                new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality.VerificationObligation(
                        "许衡", "苏尘", "基础法术", "独立完成一次施法", "合格才准报名", null)));
        var scene = new ScenePlan("exam", List.of("许衡", "苏尘"), "接受考校", "施法迟缓", List.of(),
                "依据考校结果判定资格", "考校", List.of(), "报名廊", null, causality);
        String text = WriterContextAssembler.assemble(item(scene), List.of()).sections().get(0).render();

        assertTrue(text.contains("求证对象：苏尘"));
        assertTrue(text.contains("需查实事项：基础法术"));
        assertTrue(text.contains("凭据/判断依据：独立完成一次施法"));
        assertFalse(text.contains("允许的变通条件"));
    }

    @Test
    void skipsOnlyAnEndingThatExactlyRepeatsTheLastOutcome() {
        var chapter = item(scene("a", "甲地", "起因", "先决条件改变"),
                scene("b", "乙地", "新选择", "结果已确认"));
        chapter.setEndingHook(" 结果已确认 ");
        String once = WriterContextAssembler.assemble(chapter, List.of()).sections().get(0).render();
        assertTrue(once.contains("本场落点：结果已确认"));
        assertFalse(once.contains("本章结尾备选落点"));
        chapter.setEndingHook("结果已确认，先决条件改变的原因仍待查明");
        String distinct = WriterContextAssembler.assemble(chapter, List.of()).sections().get(0).render();
        assertTrue(distinct.contains(chapter.getEndingHook()));
        chapter.setEndingHook("先决条件改变");
        assertTrue(WriterContextAssembler.assemble(chapter, List.of()).sections().get(0).render()
                .contains("本章结尾备选落点"));
    }

    @Test
    void rendersScenesVerbatimWithoutIdsOrHashes() {
        var plan = WriterContextAssembler.assemble(item(
                scene("s-1", "药铺", "沈砚要借钥匙", "管事说没带")), List.of());

        String text = plan.sections().get(0).render();
        assertTrue(text.contains("沈砚要借钥匙"));
        assertTrue(text.contains("管事说没带"));
        assertFalse(text.contains("s-1"), "场景 ID 是规划层标识，不进正文材料");
        assertFalse(text.contains("hash"));
    }

    @Test
    void shortChapterStaysOneSectionDespiteLocationChange() {
        var plan = WriterContextAssembler.assemble(item(
                scene("s-1", "药铺", "借钥匙", "被拒"),
                scene("s-2", "药铺", "再问一次", "管事改口"),
                scene("s-3", "后巷", "跟踪管事", "发现账本")), List.of());

        assertEquals(1, plan.sections().size(), "整章装得下就不分段，避免关闭候选与整章修订");
        String text = plan.sections().get(0).render();
        assertTrue(text.contains("再问一次"));
        assertTrue(text.contains("发现账本"));
    }

    @Test
    void splitsOnlyWhenMaterialExceedsBudget() {
        var plan = WriterContextAssembler.assemble(item(
                scene("s-1", "药铺", "借钥匙", "被拒"),
                scene("s-2", "后巷", "跟踪管事", "发现账本")), List.of(), 60);

        assertEquals(2, plan.sections().size(), "超预算时在换场处断开");
        assertTrue(plan.sections().get(0).render().contains("借钥匙"));
        assertFalse(plan.sections().get(0).render().contains("发现账本"));
    }

    @Test
    void directPayoffAppearsOnceWithLatestSupportingSceneWithoutChangingBrief() {
        String label = "【本章读者回报】";
        var item = item(scene("s-1", "药铺", "索回押金", "掌柜同意退回押金", "沈砚"),
                scene("s-2", "账房", "取押金", "账房退回押金，交割结束", "沈砚"),
                scene("s-3", "后巷", "离开药铺", "沈砚扣上木匣", "沈砚"));
        var baseline = WriterContextAssembler.assemble(item, List.of(), 40);
        item.setChapterPayoff("退回押金");

        var sections = WriterContextAssembler.assemble(item, List.of(), 40).sections();

        assertEquals(3, sections.size());
        assertFalse(sections.get(0).render().contains(label));
        String resultSection = sections.get(1).render();
        assertTrue(resultSection.contains("本场落点：账房退回押金，交割结束\n" + label));
        assertTrue(resultSection.contains("已经呈现就不再解释或复述"));
        assertTrue(resultSection.contains("不是已发生事实或新增交付项"));
        assertFalse(sections.get(2).render().contains(label));
        assertEquals(baseline.sections().stream().map(ChapterWritingPlan.Section::brief).toList(),
                sections.stream().map(ChapterWritingPlan.Section::brief).toList());
    }

    @Test
    void sectionOnlyCarriesItsOwnCastState() {
        var summary = boundSummary("沈砚怀疑管事偷了账本。周芸的目标是查清盐账。");
        var plan = WriterContextAssembler.assemble(item(
                scene("s-1", "药铺", "借钥匙", "被拒", "沈砚"),
                scene("s-2", "后巷", "追查", "发现账本", "周芸")), List.of(summary), 40);

        assertEquals(2, plan.sections().size());
        String first = plan.sections().get(0).render();
        String second = plan.sections().get(1).render();
        assertTrue(first.contains("沈砚"));
        assertFalse(first.contains("查清盐账"), "不在场人物的目标不进本段材料");
        assertTrue(second.contains("查清盐账"));
    }

    @Test
    void writerStateProjectionDropsAuditFields() {
        var summary = boundSummary("沈砚怀疑管事偷了账本。");
        var plan = WriterContextAssembler.assemble(item(
                scene("s-1", "药铺", "借钥匙", "被拒", "沈砚")), List.of(summary));

        String text = plan.sections().get(0).render();
        assertTrue(text.contains("怀疑：管事偷了账本"));
        assertFalse(text.contains("character-fact-"), "正文投影不带 factId");
        assertFalse(text.contains("第2章"), "正文禁止章节号元信息");
        assertFalse(text.contains("hash"));
    }

    /** 按真实链路绑定证据：未绑定的人物状态不会进入投影，测试不能绕过这道校验。 */
    private static ChapterSummaryEntity boundSummary(String content) {
        var chapter = ChapterContentEntity.builder().chapterNo(2).title("查账").content(content).build();
        var manuscript = ChapterManuscript.of(chapter);
        var summary = ChapterSummaryEntity.builder().chapterNo(2)
                .manuscriptHash(manuscript.hash())
                .characterEffects(List.of(
                        new CharacterEffect("沈砚", CharacterEffect.Kind.BELIEF, "账本去向",
                                CharacterEffect.State.SUSPECTED, "管事偷了账本", "沈砚怀疑管事偷了账本。",
                                "观察", null),
                        new CharacterEffect("周芸", CharacterEffect.Kind.GOAL, "查盐账",
                                CharacterEffect.State.ESTABLISHED, "查清盐账", "周芸的目标是查清盐账。",
                                "自述", null)))
                .build();
        CharacterStateProjector.bind(summary, manuscript, List.of());
        return summary;
    }

    @Test
    void chapterGoalOnEverySectionButEndingOnlyOnLast() {
        var item = ChapterPlanItemEntity.builder().chapterNo(3).schemaVersion(2)
                .goal("拿到盐账副本")
                .endingHook("他把账本揣进怀里，没有回头")
                .characters(List.of("沈砚"))
                .scenes(List.of(
                        scene("s-1", "药铺", "借钥匙", "被拒"),
                        scene("s-2", "后巷", "追查", "发现账本")))
                .build();

        var plan = WriterContextAssembler.assemble(item, List.of(), 40);

        assertEquals(2, plan.sections().size());
        assertTrue(plan.sections().get(0).render().contains("拿到盐账副本"), "每段都要知道本章要做什么");
        assertFalse(plan.sections().get(0).render().contains("没有回头"), "中途段落不给章末落点");
        assertTrue(plan.sections().get(1).render().contains("没有回头"), "结尾落点只给最后一段");
    }

    @Test
    void directContextCarriesVerifiedFactsWithoutAuditPayload() {
        var verified = new cn.novel.yonren.domain.novel.model.valobj.plan.FactReference(
                "ITEM", 2, "a".repeat(64), "铜钥匙", "只能开外门", "锁孔只容得下外门钥匙");
        var scene = new ScenePlan("s-1", List.of("沈砚"), "进入内室", "内室落锁",
                List.of(verified), "停在外门", "推进", List.of(), "账房", null);
        var context = new WriterChapterContext(java.util.Set.of(verified), "", "", "", "", "", "", "", "", "");

        String text = WriterContextAssembler.assemble(item(scene), List.of(), context, 6000)
                .sections().get(0).render();

        assertTrue(text.contains("铜钥匙：只能开外门"));
        assertFalse(text.contains("a".repeat(64)));
        assertFalse(text.contains("锁孔只容得下外门钥匙"), "正文要事实语义，不需要审计引文");
    }

    @Test
    void directContextKeepsCharacterCardsPhysicalStateAndPreviousTail() {
        var context = new WriterChapterContext(java.util.Set.of(),
                "【人物决策卡·设计依据而非已发生事实】\n沈砚\n底线：不拿无辜者作交换",
                "【人物此前选择及后果】\n目标：查账；选择：相信管事；后果：账本被转移",
                "【截至上一章末的物理状态】\n- 时间与地点：夜里，药铺",
                "【与本章有关的未收线索】\n- 管事藏起的账本",
                "不得提前确认内鬼身份", "", "", "管事在他身后合上了门。", "");

        var section = WriterContextAssembler.assemble(item(
                scene("s-1", "药铺", "追问账本", "管事承认见过账本")), List.of(), context, 6000)
                .sections().get(0);

        assertTrue(section.render().contains("不拿无辜者作交换"));
        assertTrue(section.render().contains("账本被转移"));
        assertTrue(section.render().contains("夜里，药铺"));
        assertTrue(section.render().contains("管事在他身后合上了门。"));
        assertTrue(section.render().contains("不得提前确认内鬼身份"));
        assertTrue(section.brief().contains("追问账本"), "DIRECT 必须给动态资料选择器非空 Brief");
        assertFalse(section.brief().contains("不得提前确认内鬼身份"));
    }

    @Test
    void legacyPlanFallsBackToKeyEvents() {
        var legacy = ChapterPlanItemEntity.builder().chapterNo(1)
                .keyEvents(List.of("借钥匙", "看见账本")).build();

        var plan = WriterContextAssembler.assemble(legacy, List.of());

        assertEquals(1, plan.sections().size());
        assertTrue(plan.sections().get(0).render().contains("借钥匙"));
        assertTrue(plan.sections().get(0).render().contains("看见账本"));
    }

    @Test
    void omitsActorMicromanagementAndChoiceFieldsWhileKeepingCoreStepsAndObligations() {
        var actor = new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality.ActorInput(
                "苏尘", "保住大考资格", "被刘全刁难", List.of(), List.of("废苗簿"), "以为这是普通青穗草",
                null, "搓手低头说", "用蛀牙比喻绕着讲");
        var choice = new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality.Choice(
                "保名声 vs 保资格", "当众动手", "结下私怨", "刘全怀恨在心");
        var step = new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality.CausalStep(
                "苏尘", "将病苗登记废苗簿", "刘全", "脸色铁青收手", "硬藏只会引来搜查", List.of(), choice);
        var obligation = new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality.VerificationObligation(
                "许衡", "苏尘", "辨药", "说清病纹出处", "决定报名资格", null);
        var causality = new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality(
                List.of(actor), List.of(step), null, List.of(), List.of(obligation));
        var scene = new ScenePlan("s-1", List.of("苏尘", "刘全"), "交差", "刘全发难",
                List.of(), "刘全收手", "立威", List.of(), "收药棚", null, causality);

        String text = WriterContextAssembler.assemble(item(scene), List.of()).sections().get(0).render();

        assertTrue(text.contains("局面与意图：交差"));
        assertTrue(text.contains("核心阻碍：刘全发难"));
        assertTrue(text.contains("关键推进：苏尘：将病苗登记废苗簿 → 刘全：脸色铁青收手"));
        assertTrue(text.contains("本场落点：刘全收手"));
        assertTrue(text.contains("求证对象：苏尘"));
        assertFalse(text.contains("苏尘想达到"));
        assertFalse(text.contains("苏尘承受的压力"));
        assertFalse(text.contains("苏尘此刻以为"));
        assertFalse(text.contains("本场腔调或小动作"));
        assertFalse(text.contains("当场说话或应对方式"));
        assertFalse(text.contains("搓手低头说"));
        assertFalse(text.contains("用蛀牙比喻绕着讲"));
        assertFalse(text.contains("行动依据"));
        assertFalse(text.contains("价值冲突"));
        assertFalse(text.contains("放弃的做法"));
        assertFalse(text.contains("这个选择的代价"));
        assertFalse(text.contains("预计关系影响"));
        assertFalse(text.contains("节奏与余味"), "不将规划分析用的function总结词喂给写手");
    }

    @Test
    void usesFunctionAsFallbackLandingWhenOutcomeIsBlank() {
        var scene = new ScenePlan("s-1", List.of("苏尘"), "探路", "石梯湿滑",
                List.of(), null, "发现石殿入口", List.of(), "后山", null);

        String text = WriterContextAssembler.assemble(item(scene), List.of()).sections().get(0).render();

        assertTrue(text.contains("本场落点：发现石殿入口"));
        assertFalse(text.contains("节奏与余味"));
    }

    @Test
    void ignoresUnresolvedOrMisnamedKnowledgeRefsInDirectMode() {
        var actor = new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality.ActorInput(
                "苏尘", "验证青芝", "时间紧迫", List.of("尚可青芝"), List.of("青芝"), "丹裂可补");
        var causality = new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality(
                List.of(actor), List.of(), null, List.of(), List.of());
        var scene = new ScenePlan("s-1", List.of("苏尘"), "补丹裂", "青芝药粉有限",
                List.of(), "贴补成功", "衔接", List.of(), "廊下", null, causality);

        var plan = WriterContextAssembler.assemble(item(scene), List.of(), WriterChapterContext.empty(), 6000);

        assertEquals(1, plan.sections().size());
        assertTrue(plan.sections().get(0).render().contains("补丹裂"));
    }

    @Test
    void stripsAllActorMicromanagementAndWithheldSecretsFromWriterMaterial() {
        var povActor = new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality.ActorInput(
                "黎恩", "包扎后尽快出门", "伤势不好解释", List.of(), List.of("旧滤芯"),
                "以为对方没起疑", null, "听到药签时转去问价", "暗匣里是抵押凭证", "他已抵押老宅");
        var sideActor = new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality.ActorInput(
                "周贵", "摸清黎恩来历", "在药园资历浅怕担责", List.of(), List.of("值夜册子"), "草药来历可疑",
                (cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality.ProfileRef) null,
                "说话慢半拍爱敲案边", "假借核查顺路试探", "她偷换药材");
        var causality = new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality(
                List.of(povActor, sideActor),
                List.of(new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality.CausalStep(
                        "周贵", "把药签推过柜台", "黎恩", "接过药签直接核对数目", null, null)),
                null, List.of(), List.of());
        var scene = new ScenePlan("s-1", List.of("黎恩", "周贵"), "核对药签", "气氛僵硬",
                List.of(), "暂压不上报", "对峙", List.of(), "值房", null, causality);
        var context = new WriterChapterContext(java.util.Set.of(), "", "", "", "", "", "", "", "", "",
                "黎恩", List.of("抵押凭证"));

        String text = WriterContextAssembler.assemble(item(scene), List.of(), context, 6000).sections().get(0).render();

        assertTrue(text.contains("周贵：把药签推过柜台 → 黎恩：接过药签直接核对数目"));
        assertFalse(text.contains("说话慢半拍爱敲案边"));
        assertFalse(text.contains("假借核查顺路试探"));
        assertFalse(text.contains("顾忌与底牌"));
        assertFalse(text.contains("抵押凭证"));
        assertFalse(text.contains("抵押老宅"));
        assertFalse(text.contains("偷换药材"));
    }

    @Test
    void directSubtextRequiresTrustedInScenePovAndFiltersUnrevealedWords() {
        String ownCue = "想用还价探对方底线";
        String otherCue = "暂时不愿承认误拿";
        String forbidden = "暗押凭条";
        var ownScene = new ScenePlan("s-1", List.of("黎恩", "周贵"), "交接药签", "不肯明价", List.of(),
                "暂不成交", "交涉", List.of(), "值房", null, null,
                "内心｜黎恩｜" + ownCue + "\n内心｜周贵｜" + otherCue);
        var otherScene = new ScenePlan("s-2", List.of("周贵"), "检查旧账", "光线太暗", List.of(),
                "看清抬头", "核对", List.of(), "后巷", null, null, "内心｜黎恩｜并未在场的盘算");
        var guardedScene = new ScenePlan("s-3", List.of("黎恩"), "核对人数", "来客未齐", List.of(),
                "人数确认", "核对", List.of(), "厅堂", null, null, "内心｜黎恩｜想起" + forbidden);
        var item = item(ownScene, otherScene, guardedScene);
        var context = new WriterChapterContext(java.util.Set.of(), "", "", "", "", "", "", "", "", "",
                "黎恩", List.of(forbidden));
        var section = WriterContextAssembler.assemble(item, List.of(), context, 0).sections().get(0);

        assertTrue(section.render().contains("台面下心思与信息差：黎恩的盘算：" + ownCue));
        assertTrue(section.render().contains("不把规划句子原样写成台词"));
        assertFalse(section.render().contains(otherCue));
        assertFalse(section.render().contains("并未在场的盘算"));
        assertFalse(section.render().contains(forbidden));
        assertFalse(section.brief().contains(ownCue));
        assertFalse(WriterContextAssembler.assemble(item, List.of(), WriterChapterContext.empty(), 0)
                .sections().get(0).render().contains("台面下心思与信息差"));
    }

    @Test
    void directOutcomeAndBriefKeepDialogueButOmitInternalRecoveryMarker() {
        String dialogue = "沈砚说：“【本章回收 F7-2】只是旁人的记号。”";
        var scene = scene("s-1", "药铺", "查验字条", dialogue + "\n【本章回收 F7-2】", "沈砚");
        var section = WriterContextAssembler.assemble(item(scene), List.of()).sections().get(0);

        for (String text : List.of(section.render(), section.brief())) {
            assertTrue(text.contains(dialogue));
            assertFalse(text.lines().anyMatch("【本章回收 F7-2】"::equals));
        }
        assertTrue(scene.outcome().endsWith("\n【本章回收 F7-2】"));
    }

    @Test
    void keepsSpecificVoiceCuesThatMentionReportingPhrases() {
        assertEquals("不只说重点还爱讲来龙去脉，简短交代撤防口令后反问",
                WriterContextAssembler.sanitizeVoiceAndTics(
                        "不只说重点还爱讲来龙去脉，务必只答要点，简短交代撤防口令后反问，能省则省就好"));
    }

    @Test
    void keepsNegatedTerseVoiceDescriptionsWhileFilteringPositiveDirectives() {
        assertEquals("从不惜字如金，爱讲道理，不爱用短句，并不算少言寡语，别写成说话短，不是少说话的人",
                WriterContextAssembler.sanitizeVoiceAndTics(
                        "从不惜字如金，爱讲道理，说话短，不爱用短句，惜字如金，并不算少言寡语，只说关键处，别写成说话短，不是少说话的人"));
    }

    @Test
    void hydratedCastAndShortFactsRenderIntoWriterPromptWhenPlanLacksHashes() throws Exception {
        var repo = org.mockito.Mockito.mock(cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.class);
        var storyDir = java.nio.file.Path.of("hydrated-story");
        var chapter1 = ChapterContentEntity.builder().chapterNo(1).title("对账")
                .content("沈砚右腕带伤仍拎着铁箱。").build();
        var hash1 = ChapterManuscript.of(chapter1).hash();
        org.mockito.Mockito.when(repo.readChapter(storyDir, 1)).thenReturn(chapter1);
        var summary1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(hash1)
                .characterStates(List.of(new ChapterSummaryEntity.StateEntry("沈砚", "右腕带伤", "沈砚右腕带伤")))
                .itemStates(List.of(new ChapterSummaryEntity.StateEntry("铁箱", "在沈砚手中", "拎着铁箱")))
                .build();
        var shortConstraint = new cn.novel.yonren.domain.novel.model.valobj.plan.FactReference(
                "ITEM", null, null, "铁箱", "在沈砚手中", null);
        var scene = new ScenePlan("s-1", List.of("沈砚"), "验看铁箱", "柜房人多",
                List.of(), "确认锁扣完好", "对质", List.of(), "药铺", null,
                new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality(
                        null, null, null, List.of(shortConstraint)));
        var rawPlan = item(scene);

        var hydrated = cn.novel.yonren.domain.novel.service.armory.plan.FactReferenceSource.hydrateForWriting(
                rawPlan, List.of(summary1), 2, repo, storyDir);
        var context = new WriterChapterContext(hydrated.verifiedReferences(), "", "", "", "", "", "", "", "", "",
                "沈砚", List.of());

        String text = WriterContextAssembler.assemble(hydrated.resolvedItem(), List.of(summary1), context, 0)
                .sections().get(0).render();
        assertTrue(text.contains("已核实入场事实：沈砚：右腕带伤"), text);
        assertTrue(text.contains("已核实的行动限制：铁箱：在沈砚手中"), text);
        assertFalse(text.contains(hash1), "渲染进写手的正文材料不应带 hash");
    }

    @Test
    void directWriterFiltersCompletedActionReplayAndProjectsForbiddenConstraints() throws Exception {
        var repo = org.mockito.Mockito.mock(cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.class);
        var storyDir = java.nio.file.Path.of("conflict-story");
        var chapter1 = ChapterContentEntity.builder().chapterNo(1).title("交割")
                .content("沈砚当场把旧密函交给了掌柜。").build();
        var hash1 = ChapterManuscript.of(chapter1).hash();
        org.mockito.Mockito.when(repo.readChapter(storyDir, 1)).thenReturn(chapter1);
        var summary1 = ChapterSummaryEntity.builder().chapterNo(1).manuscriptHash(hash1)
                .itemStates(List.of(new ChapterSummaryEntity.StateEntry("旧密函", "已交付给掌柜", "沈砚当场把旧密函交给了掌柜")))
                .build();
        var entryFact = new cn.novel.yonren.domain.novel.model.valobj.plan.FactReference(
                "ITEM", null, null, "旧密函", "已交付给掌柜", null);
        var replayStep = new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality.CausalStep(
                "沈砚", "再次把旧密函交付给掌柜", "掌柜", "接过密函", null, null);
        var inspectStep = new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality.CausalStep(
                "沈砚", "核对旧密函的回执印章", "掌柜", "亮出回执", null, null);
        var causality = new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality(
                null, List.of(replayStep, inspectStep,
                        new cn.novel.yonren.domain.novel.model.valobj.plan.SceneCausality.CausalStep(
                                "掌柜", "将旧密函退还沈砚", "沈砚", "收下", null, null)), null, null, null,
                List.of("不得假定密函仍在沈砚怀中"));
        var scene = new ScenePlan("s-1", List.of("沈砚", "掌柜"), "查验回执", "掌柜推诿",
                List.of(entryFact), "拿到回执编号", "内部审计备注：不进写手", List.of(), "药铺", null, causality);

        var hydrated = cn.novel.yonren.domain.novel.service.armory.plan.FactReferenceSource.hydrateForWriting(
                item(scene), List.of(summary1), 2, repo, storyDir);
        var context = new WriterChapterContext(hydrated.verifiedReferences(), "", "", "", "", "", "", "", "", "",
                "沈砚", List.of());

        String text = WriterContextAssembler.assemble(hydrated.resolvedItem(), List.of(summary1), context, 0)
                .sections().get(0).render();

        assertFalse(text.contains("再次把旧密函交付给掌柜"), text);
        assertTrue(text.contains("将旧密函退还沈砚"), text);
        assertTrue(text.contains("核对旧密函的回执印章"), text);
        assertTrue(text.contains("不可重演限制：不得假定密函仍在沈砚怀中；「旧密函」已处于「已交付给掌柜」，不得重演该动作"), text);
        assertFalse(text.contains("内部审计备注"), text);
    }
}
