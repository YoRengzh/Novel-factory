package cn.novel.yonren.domain.novel.config;

import cn.novel.yonren.domain.novel.config.StoryProperties.CausalityProperties.Mode;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.llm.ModelFallbackChain;
import cn.novel.yonren.types.enums.ModelScene;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 scene-models（Map<String,ChatModel>）+ unified-model-enabled 能被 Spring 正确绑定。
 * 直接加载真实 novel-generation.yml，走 @ConfigurationProperties 的完整绑定链路。
 */
@EnableConfigurationProperties(StoryProperties.class)
class StoryPropertiesBindingTest {

    @Test
    void bindsOptionalChapterContentReadTimeout() {
        Binder binder = new Binder(new MapConfigurationPropertySource(Map.of(
                "story.module.scene-models.chapter-content.read-timeout-seconds", "180")));
        StoryProperties properties = binder.bind("story", StoryProperties.class)
                .orElseThrow(() -> new AssertionError("story 配置绑定失败"));

        assertEquals(180, properties.toStoryVO().getModule().getSceneModels()
                .get(ModelScene.CHAPTER_CONTENT.getConfigKey()).getReadTimeoutSeconds());
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void auditModeBindsIndependentlyWithoutEnablingPlanOrCandidates(Mode mode) {
        Binder binder = new Binder(new MapConfigurationPropertySource(Map.of(
                "story.causality.audit-mode", mode.name(),
                "story.causality.plan-mode", "OFF",
                "story.audit.enabled", "true")));
        StoryProperties properties = binder.bind("story", StoryProperties.class)
                .orElseThrow(() -> new AssertionError("story 配置绑定失败"));

        assertEquals(mode, properties.getCausality().getAuditMode());
        assertEquals(Mode.OFF, properties.getCausality().getPlanMode());
        assertTrue(properties.getAudit().isEnabled());
        assertFalse(properties.getCandidate().isEnabled());
        assertFalse(properties.getCandidate().isTriggerOnMinorResidue());
        assertFalse(properties.getCandidate().isTriggerOnRevisedPass());
        assertFalse(properties.getCandidate().isTriggerOnDebt());
    }

    @Test
    void repositoryAuditModeStaysOffPendingAuthorizedModelCalibration() throws Exception {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = loader.load("novel-gen",
                new FileSystemResource("../novel_factory-app/src/main/resources/novel-generation.yml"));
        Binder binder = new Binder(ConfigurationPropertySources.from(sources));
        StoryProperties.CausalityProperties causality = binder.bind(
                        "story.causality", StoryProperties.CausalityProperties.class)
                .orElseThrow(() -> new AssertionError("story.causality 绑定失败"));
        StoryProperties.CandidateProperties candidate = binder.bind(
                        "story.candidate", StoryProperties.CandidateProperties.class)
                .orElseThrow(() -> new AssertionError("story.candidate 绑定失败"));

        assertEquals(Mode.OFF, causality.getAuditMode(), "没有真实模型校准授权时，运行配置维持 OFF 兼容");
        assertEquals(Mode.OFF, causality.getPlanMode(), "正文交付验收不要求开启计划核验");
        assertFalse(candidate.isTriggerOnMinorResidue());
        assertFalse(candidate.isTriggerOnRevisedPass());
        assertFalse(candidate.isTriggerOnDebt(), "交付 ISSUE 不得自动打开 DEBT 候选费用开关");
    }

    @Test
    void defaultReferenceSelectorDoesNotRequireASeparateEmbeddingApiKey() throws Exception {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = loader.load("novel-gen",
                new FileSystemResource("../novel_factory-app/src/main/resources/novel-generation.yml"));
        Binder binder = new Binder(ConfigurationPropertySources.from(sources));

        ReferenceSelectorProperties selector = binder.bind(
                        "story.prompt.reference-selector", ReferenceSelectorProperties.class)
                .orElseThrow(() -> new AssertionError("story.prompt.reference-selector 绑定失败"));

        assertEquals("llm", selector.getMode(), "只配置聊天模型时应默认使用 LLM 索引选择");
        assertTrue(selector.getContentBlocks().isEnabled(),
                "novel-generation.yml 应默认开启块级资料注入，避免 vector 模式下整篇塞文件");
        assertEquals(2000, selector.getContentBlocks().getMaxChars());
    }

    @Test
    void foreshadowAdjudicateUsesItsOwnDisabledByDefaultSettingsAndModel() throws Exception {
        assertFalse(new StoryProperties().getForeshadowAdjudicate().isEnabled());
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        Binder binder = new Binder(ConfigurationPropertySources.from(loader.load("novel-gen",
                new FileSystemResource("../novel_factory-app/src/main/resources/novel-generation.yml"))));
        StoryProperties properties = binder.bind("story", StoryProperties.class)
                .orElseThrow(() -> new AssertionError("story 配置绑定失败"));

        var adjudicate = properties.getForeshadowAdjudicate();
        assertFalse(adjudicate.isEnabled());
        assertEquals(6, adjudicate.getMaxItems());
        assertEquals(20, adjudicate.getCandidateLimit());
        assertEquals(60, adjudicate.getTimeoutSeconds());
        assertFalse(properties.getLedgerAdjudicate().isEnabled());
        assertEquals(12, properties.getLedgerAdjudicate().getMaxItems());

        var models = properties.getModule().getSceneModels();
        var dedicated = models.get(ModelScene.FORESHADOW_ADJUDICATE.getConfigKey());
        assertNotNull(dedicated);
        assertTrue(ModelScene.FORESHADOW_ADJUDICATE.requiresDedicatedRoute());
        assertEquals(models.get(ModelScene.STAGE_EXIT_REVIEW.getConfigKey()).getModel(), dedicated.getModel());
        assertEquals(4096L, dedicated.getMaxTokens());
    }

    @Test
    void bindsSceneModelsFromRealYaml() throws Exception {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = loader.load("novel-gen",
                new FileSystemResource("../novel_factory-app/src/main/resources/novel-generation.yml"));

        Binder binder = new Binder(ConfigurationPropertySources.from(sources));
        StoryVO.Module module = binder.bind("story.module", StoryVO.Module.class)
                .orElseThrow(() -> new AssertionError("story.module 绑定失败"));

        // 总开关
        assertFalse(module.getUnifiedModelEnabled(), "unified-model-enabled 应为 false");

        // scene-models 应绑定成功
        Map<String, StoryVO.Module.ChatModel> sceneModels = module.getSceneModels();
        assertNotNull(sceneModels, "scene-models 不应为 null");
        assertEquals(ModelScene.values().length, sceneModels.size());
        assertFalse(sceneModels.containsKey("setting-draft"), "设定集应使用全局聊天模型");

        // 结构校验：每个场景模型名必须落在可调用模型集合内，提前拦截拼错调用名导致的运行期 404。
        // 具体用哪个模型允许随时手调，不在断言范围内。
        // 带日期后缀的快照档与无后缀别名都有效，一并收录以兼容固定版本配置。
        var callable = java.util.Set.of("deepseek-v3.2", "deepseek-v4-pro", "deepseek-v4-flash", "deepseek-v4.1-flash",
                "qwen3.7-plus", "qwen3.7-plus-2026-05-26", "qwen3.7-max-2026-05-20",
                "qwen3.7-max-2026-06-08",
                // 兼容 chapter-plan 的快照模型名。
                "qwen3.7-max-2026-05-17",
                // preview 档同样允许用于 audit / audit-verify；白名单只校验可调用性，不评价产出质量。
                "qwen3.7-max-preview",
                // 大小写两种写法都保留，兼容运行时覆盖及供应商规范名；供应商侧不区分大小写。
                "DeepSeek-V4-Pro", "DeepSeek-V4-Flash",
                "qwen-3.7-plus",
                "qwen3.8-flash", "qwen3.8-max", "kimi-k3", "glm-5.2",
                // 兼容 chapter-plan / chapter-rewrite 的模型配置。
                "qwen3.8-27b",
                // 无后缀名与快照档都有效。
                "qwen3.7-max",
                // stage-blueprint 快照档用于固定版本，避免上游静默换权重；无后缀别名也可用。
                "qwen3.8-max-0902",
                // 兼容不同供应商的命名空间模型名，白名单不限制当前供应商选择。
                "deepseek/deepseek-v4.1-flash", "zai-org/GLM-5.3", "google/gemini-3.8-flash",
                "Qwen/Qwen3.8-Max",
                // glm-5.3 的思考在独立 reasoning_content 字段；不同供应商的同名模型需分别配置。
                // 强制思考模型明确拒绝关闭思考字段时，网关才尝试去除被拒绝的参数。
                // kimi-k3 强制思考且温度必须为 1.0，其他 temperature 会被 400 拒绝。
                "glm-5.3");
        for (Map.Entry<String, StoryVO.Module.ChatModel> entry : sceneModels.entrySet()) {
            StoryVO.Module.ChatModel model = entry.getValue();
            assertTrue(model != null && callable.contains(model.getModel()),
                    "场景 " + entry.getKey() + " 的模型名不在「实弹验证可调用」白名单："
                            + (model == null ? "null" : model.getModel())
                            + "。若这是刚换上的模型，请先实测一次（curl 打 chat/completions 看是否 200），"
                            + "然后把名字加进本测试的 callable 集合；若是拼错了就改 yml。");
        }

        // 抽查：人物决策卡输出上限必须高于思考预算。低于约 8192 时，代理可能分配固定 10000
        // 思考预算并耗尽正文容量；上限 16384 只提供余量，不改变实际输出量。
        StoryVO.Module.ChatModel design = sceneModels.get("character-design");
        assertEquals(16384L, design.getMaxTokens().longValue(), "人物决策卡上限需高于思考量，避免烧穿后降级");

        // 抽查：正文温度 0.8（轻装写作模式释放表达张力）
        assertEquals(0.8, sceneModels.get("chapter-content").getTemperature(), 0.001, "正文温度应为 0.8");

        // 抽查：摘要温度 0.2（结构化记忆压缩）
        assertEquals(0.2, sceneModels.get("summary").getTemperature(), 0.001, "摘要温度应为 0.2");

        // 配置回归守卫：embedding-api 必须挂在 story.module 之下。
        // YAML 缩进错误可能把 embedding-api 归到 run-plan 等兄弟块，绑定层必须拦住。
        // 否则 module.embeddingApi 会为 null，生成期才会暴露未配置嵌入服务的问题。
        assertNotNull(module.getEmbeddingApi(), "story.module.embedding-api 未绑定成功"
                + "（检查 yml 缩进：它必须位于 story.module 之下，而不是 run-plan 或其他块）");
        // 模型名允许随时手调；守卫目标是绑定成功，而非绑定到某个具体模型。
        assertTrue(module.getEmbeddingApi().getModel() != null && !module.getEmbeddingApi().getModel().isBlank(),
                "embedding 模型名不应为空");
        assertNotNull(module.getEmbeddingApi().getBaseUrl(), "embedding base-url 不应为空");
        assertNotNull(module.getEmbeddingApi().getApiKey(), "embedding api-key 不应为空");
        // 维度必须显式钉死：不依赖供应商默认值，供应商调整默认维度时不会炸集合
        assertEquals(1024, module.getEmbeddingApi().getDimensions(), "embedding dimensions 应为 1024");

        // 抽查：修订温度 0.4（低随机性，指令遵循优先）
        // 注：ZDR 断言已随 Command Code 回退一并移除——DashScope 不发送 x-cmd-zdr 头
        assertEquals(0.4, sceneModels.get("revise").getTemperature(), 0.001, "修订温度应为 0.4");

        // 全局兜底模型（替代按场景 model-fallbacks 表）：绑定失败不会报错，
        // 只会静默不启用兜底——"兜底静默失效"恰恰是挂机时最难发现的那类故障
        var fallback = module.getFallbackModel();
        assertNotNull(fallback, "story.module.fallback-model 未绑定成功（检查 yml 缩进）");
        assertEquals("deepseek-v4.1-flash", fallback.getModel(), "全局兜底应恢复仓库原有型号");
        assertTrue(callable.contains(fallback.getModel()), "兜底模型名必须在可调用名单内");
        // 兜底必须自带输出上限：异族模型的上限与主模型常不同，沿用会直接 400
        assertNotNull(fallback.getMaxTokens(), "兜底模型应显式配置 max-tokens");

        // 从实际绑定的 YAML 建链：每个场景的主模型都必须保留，兜底不能因同名同站被去重。
        for (ModelScene scene : ModelScene.values()) {
            var primary = sceneModels.get(scene.getConfigKey());
            assertNotNull(primary, "场景未绑定：" + scene.getConfigKey());
            if (scene.requiresDedicatedRoute()) {
                assertEquals(List.of(primary), ModelFallbackChain.build(module, scene, primary),
                        "独立场景不应添加全局兜底");
            } else {
                assertFallbackChain(module, scene, primary);
            }
        }
        assertNotNull(module.getChatModel(), "全局聊天模型应绑定成功");
        assertTrue(callable.contains(module.getChatModel().getModel()), "全局聊天模型名必须在可调用名单内");
        assertFallbackChain(module, null, module.getChatModel());
    }

    private static void assertFallbackChain(StoryVO.Module module, ModelScene scene, StoryVO.Module.ChatModel primary) {
        var fallback = module.getFallbackModel();
        var chain = ModelFallbackChain.build(module, scene, primary);
        assertEquals(List.of(primary.getModel(), fallback.getModel()),
                chain.stream().map(StoryVO.Module.ChatModel::getModel).toList(),
                "主模型 → 全局兜底必须为两站：" + (scene == null ? "全局" : scene.getConfigKey()));
        Long expectedMaxTokens = (primary.getMaxTokens() != null && fallback.getMaxTokens() != null)
                ? Math.min(primary.getMaxTokens(), fallback.getMaxTokens())
                : (primary.getMaxTokens() != null ? primary.getMaxTokens() : fallback.getMaxTokens());
        assertEquals(expectedMaxTokens, chain.get(1).getMaxTokens(), "兜底输出上限不得超过主场景上限");
        Boolean expectedThinking = Boolean.FALSE.equals(primary.getEnableThinking())
                ? Boolean.FALSE : fallback.getEnableThinking();
        assertEquals(expectedThinking, chain.get(1).getEnableThinking(), "主场景关思考时兜底必须保持关思考");
    }

    @Test
    void repositoryDefaultsUseDirectWriterAndDisableParagraphAudit() throws Exception {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = loader.load("novel-gen",
                new FileSystemResource("../novel_factory-app/src/main/resources/novel-generation.yml"));
        Binder binder = new Binder(ConfigurationPropertySources.from(sources));
        StoryProperties properties = binder.bind("story", StoryProperties.class)
                .orElseThrow(() -> new AssertionError("story 配置绑定失败"));

        assertEquals(StoryProperties.WriterContextMode.DIRECT, properties.getWriterContextMode());
        assertFalse(properties.getParagraphAudit().isEnabled());
        assertTrue(properties.getPlan().isRollingSingleChapter());
        assertFalse(properties.getAudit().isEnabled());
        assertFalse(properties.getProseScalpel().isEnabled());
        assertFalse(properties.getSummary().isAutoExtractForeshadow(),
                "novel-generation.yml 应默认关闭每章摘要自动挖伏笔");
        assertTrue(properties.getProseScalpel().isGateBySignals());
        assertEquals(6, properties.getProseScalpel().getMaxPatches());

        var planModel = properties.getModule().getSceneModels().get(ModelScene.CHAPTER_PLAN.getConfigKey());
        assertEquals(Boolean.FALSE, planModel.getEnableThinking());
        assertEquals(6144L, planModel.getMaxTokens());
        assertEquals(0.5, planModel.getTemperature(), 0.001);
        assertEquals(4096L, properties.getModule().getSceneModels().get(ModelScene.CHAPTER_SUMMARY.getConfigKey()).getMaxTokens());
        assertEquals(6144L, properties.getModule().getSceneModels().get(ModelScene.CHAPTER_AUDIT.getConfigKey()).getMaxTokens());
        Integer planPrefixChars = binder.bind("story.prompt.budget.plan-prefix-chars", Integer.class).orElse(null);
        assertEquals(8000, planPrefixChars);
        assertEquals(StoryProperties.NarrativeProperties.Mode.OFF, properties.getNarrative().getMode());
        assertEquals(StoryProperties.NarrativeProperties.AutoScope.NONE, properties.getNarrative().getMaxAutoScope());
        assertEquals(StoryProperties.NarrativeProperties.StageTransitionMode.OBSERVE,
                properties.getNarrative().getStageTransition());
        assertFalse(properties.getNarrative().isStrictCharacterSupport());
        assertEquals(6, properties.getNarrative().getMaxCharacterEffects());
        assertEquals(4, properties.getNarrative().getMaxCharacterBeats());
        assertEquals(1, properties.getNarrative().getMaxReplansPerCause());
        assertEquals(2, properties.getNarrative().getStallReviewAfterTouches());
        assertEquals("narrative-v1", properties.getNarrative().getPolicyVersion());
    }

    @Test
    void bindsNarrativeExtractionSettingsIndependently() {
        Binder binder = new Binder(new MapConfigurationPropertySource(Map.of(
                "story.narrative.mode", "APPLY",
                "story.narrative.max-auto-scope", "L2",
                "story.narrative.stage-transition", "APPLY",
                "story.narrative.strict-character-support", "true",
                "story.narrative.max-character-effects", "8",
                "story.narrative.max-character-beats", "3",
                "story.narrative.max-replans-per-cause", "2",
                "story.narrative.stall-review-after-touches", "4",
                "story.narrative.policy-version", "narrative-v2")));
        StoryProperties properties = binder.bind("story", StoryProperties.class)
                .orElseThrow(() -> new AssertionError("story.narrative 绑定失败"));

        assertEquals(StoryProperties.NarrativeProperties.Mode.APPLY, properties.getNarrative().getMode());
        assertEquals(StoryProperties.NarrativeProperties.AutoScope.L2, properties.getNarrative().getMaxAutoScope());
        assertEquals(StoryProperties.NarrativeProperties.StageTransitionMode.APPLY,
                properties.getNarrative().getStageTransition());
        assertTrue(properties.getNarrative().isStrictCharacterSupport());
        assertEquals(8, properties.getNarrative().getMaxCharacterEffects());
        assertEquals(3, properties.getNarrative().getMaxCharacterBeats());
        assertEquals(2, properties.getNarrative().getMaxReplansPerCause());
        assertEquals(4, properties.getNarrative().getStallReviewAfterTouches());
        assertEquals("narrative-v2", properties.getNarrative().getPolicyVersion());
    }

    @Test
    void bindsSummaryAutoExtractForeshadowDefaultFalseAndOverridableTrue() {
        StoryProperties defaults = new StoryProperties();
        assertFalse(defaults.getSummary().isAutoExtractForeshadow(),
                "Java 默认应关闭每章摘要自动挖伏笔");
        assertFalse(defaults.isAutoExtractForeshadowEnabled(),
                "便捷读取方法默认应返回 false");
        defaults.setSummary(null);
        assertFalse(defaults.isAutoExtractForeshadowEnabled(),
                "summary 为空时应安全返回 false");

        Binder binder = new Binder(new MapConfigurationPropertySource(Map.of(
                "story.summary.auto-extract-foreshadow", "true")));
        StoryProperties properties = binder.bind("story", StoryProperties.class)
                .orElseThrow(() -> new AssertionError("story.summary 绑定失败"));
        assertTrue(properties.getSummary().isAutoExtractForeshadow());
        assertTrue(properties.isAutoExtractForeshadowEnabled());
    }
}
