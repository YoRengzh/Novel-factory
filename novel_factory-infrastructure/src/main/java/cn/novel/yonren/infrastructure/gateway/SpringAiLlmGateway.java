package cn.novel.yonren.infrastructure.gateway;

import cn.novel.yonren.domain.novel.adapter.llm.ChatGptGateway;
import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.LlmRuntimeConfig;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier;
import cn.novel.yonren.domain.novel.service.armory.llm.ModelFallbackChain;
import cn.novel.yonren.domain.novel.service.job.GenerationJob;
import cn.novel.yonren.domain.novel.service.job.JobRegistry;
import cn.novel.yonren.domain.novel.service.job.LlmBudgetFuse;
import cn.novel.yonren.types.enums.LlmProtocol;
import cn.novel.yonren.types.enums.ModelScene;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.anthropic.api.AnthropicApi;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.ResponseFormat;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * LLM 网关的 Spring AI 适配实现：客户端构建、消息组装、参数覆盖等供应商细节全部收敛于此，
 * 领域层只依赖 LlmGateway 端口。按 ai-api.protocol 分派三套传输实现：
 * openai（Chat Completions，默认）/ anthropic（Messages）/ responses（Responses API），
 * 烧穿判定、降级链、usage 记账对三协议通用（全部构建在 ChatResponse/Usage 抽象上）。
 * 模型客户端按供应商配置缓存复用（单例化），usage 以 JSONL 记账（覆盖全部调用方）。
 */
@Component
public class SpringAiLlmGateway implements LlmGateway {

    private static final Logger log = LoggerFactory.getLogger(SpringAiLlmGateway.class);

    /** usage 记账文件，与 logback 的 CWD 相对日志目录约定一致 */
    private static final Path USAGE_LOG_PATH = Path.of("data", "log", "llm-usage.jsonl");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Object USAGE_LOCK = new Object();

    private static final int ANTHROPIC_DEFAULT_MAX_TOKENS = 8192;
    static final int ANTHROPIC_CACHE_MIN_SYSTEM_CHARS = 1024;

    /** 传输层最大尝试次数（默认 1，即不重试；5xx 重试收权到业务层，避免 token 白烧） */
    private final int maxAttempts;

    /** 模型客户端按有效端点与构建选项缓存，关闭思考兼容策略随实例存活（三协议共用同一缓存）。 */
    private final ConcurrentHashMap<String, ChatModel> chatModelCache = new ConcurrentHashMap<>();

    /**
     * 出网请求工厂（连接/读取超时）：RestClient.builder() 与 JDK HttpClient 默认均不设超时，
     * 供应商静默不回包时调用线程会永久阻塞（表现为作业卡死且无任何异常/重试）。
     * 这里统一注入超时，把"永久挂住"转成"超时异常 → 走既有瞬时失败重试"
     */
    private final Transport transport;
    private final Transport foreshadowTransport;
    private final int connectTimeoutSeconds;

    private record Transport(ClientHttpRequestFactory requestFactory, RetryTemplate retryTemplate,
                             int readTimeoutSeconds, boolean singleAttempt) { }

    /**
     * 思考烧穿的处置策略（novel.llm.on-budget-burn）：
     * skip（默认）= 记失败账后沿降级链换站，链尾也没得换时把空串交调用方 fail-soft；
     * fail = 烧穿即抛异常终止本批——烧穿一次 10-30 分钟，链上剩下的站大概率也是思考型，
     * 与其让作业再挂半小时不如快速失败让人换配置（resume 不丢已落盘章节）。
     * fail 模式下黑名单仍生效：把链上其他烧穿站点也滤掉，只对未试过的站做最后一搏。
     */
    private final boolean failOnBudgetBurn;

    /** 前端设置面板写入的运行时覆盖（api 地址/key/model/maxTokens），未设置时原样透传 */
    private final LlmRuntimeConfig llmRuntimeConfig;

    /** 作业注册表：烧穿黑名单按 jobId 取作业实例；无 MDC（离线工具/同步调试）时为 null 不启用 */
    private final JobRegistry jobRegistry;

    /** 预算熔断：每次 usage 记账顺路上报 token，超阈值置位 job 停机信号（不反噬调用链） */
    private final LlmBudgetFuse budgetFuse;

    /** Continue with ChatGPT：封装 OAuth 凭据与 Responses API，主网关不接触令牌。 */
    private final ChatGptGateway chatGptGateway;

    /** 保留离线校准工具的旧构造签名；这些工具只走 API Key 模式（无作业语境，黑名单自然失效）。 */
    public SpringAiLlmGateway(int maxAttempts, int connectTimeoutSeconds, int readTimeoutSeconds,
                              LlmRuntimeConfig llmRuntimeConfig, LlmBudgetFuse budgetFuse) {
        this(maxAttempts, connectTimeoutSeconds, readTimeoutSeconds, false, llmRuntimeConfig, budgetFuse,
                new UnavailableChatGptGateway(), new JobRegistry());
    }

    /** 网关单测的旧构造签名。 */
    public SpringAiLlmGateway(int maxAttempts, int connectTimeoutSeconds, int readTimeoutSeconds,
                              LlmRuntimeConfig llmRuntimeConfig, LlmBudgetFuse budgetFuse,
                              ChatGptGateway chatGptGateway) {
        this(maxAttempts, connectTimeoutSeconds, readTimeoutSeconds, false, llmRuntimeConfig, budgetFuse,
                chatGptGateway, new JobRegistry());
    }

    @Autowired
    public SpringAiLlmGateway(@Value("${spring.ai.retry.max-attempts:1}") int maxAttempts,
                              @Value("${novel.llm.connect-timeout-seconds:20}") int connectTimeoutSeconds,
                              @Value("${novel.llm.read-timeout-seconds:600}") int readTimeoutSeconds,
                              @Value("${novel.llm.on-budget-burn:skip}") String onBudgetBurn,
                              LlmRuntimeConfig llmRuntimeConfig,
                              LlmBudgetFuse budgetFuse,
                              ChatGptGateway chatGptGateway,
                              JobRegistry jobRegistry,
                              @Value("${story.foreshadow-adjudicate.timeout-seconds:"
                                      + StoryProperties.ForeshadowAdjudicateProperties.DEFAULT_TIMEOUT_SECONDS + "}")
                              int foreshadowTimeoutSeconds) {
        this(maxAttempts, connectTimeoutSeconds, readTimeoutSeconds, "fail".equalsIgnoreCase(onBudgetBurn),
                llmRuntimeConfig, budgetFuse, chatGptGateway, jobRegistry, foreshadowTimeoutSeconds);
    }

    public SpringAiLlmGateway(int maxAttempts, int connectTimeoutSeconds, int readTimeoutSeconds,
                              boolean onBudgetBurnFail, LlmRuntimeConfig llmRuntimeConfig,
                              LlmBudgetFuse budgetFuse, ChatGptGateway chatGptGateway,
                              JobRegistry jobRegistry) {
        this(maxAttempts, connectTimeoutSeconds, readTimeoutSeconds, onBudgetBurnFail,
                llmRuntimeConfig, budgetFuse, chatGptGateway, jobRegistry,
                StoryProperties.ForeshadowAdjudicateProperties.DEFAULT_TIMEOUT_SECONDS);
    }

    SpringAiLlmGateway(int maxAttempts, int connectTimeoutSeconds, int readTimeoutSeconds,
                       boolean onBudgetBurnFail, LlmRuntimeConfig llmRuntimeConfig,
                       LlmBudgetFuse budgetFuse, ChatGptGateway chatGptGateway, JobRegistry jobRegistry,
                       int foreshadowTimeoutSeconds) {
        this.maxAttempts = maxAttempts;
        this.failOnBudgetBurn = onBudgetBurnFail;
        this.llmRuntimeConfig = llmRuntimeConfig;
        this.budgetFuse = budgetFuse;
        this.chatGptGateway = chatGptGateway;
        this.jobRegistry = jobRegistry;
        this.connectTimeoutSeconds = connectTimeoutSeconds;
        int defaultReadTimeout = readTimeoutSeconds > 0 ? readTimeoutSeconds : 600;
        this.transport = new Transport(HttpTimeouts.requestFactory(connectTimeoutSeconds, defaultReadTimeout),
                RetryTemplate.builder().maxAttempts(maxAttempts)
                        .retryOn(List.of(TransientAiException.class, ResourceAccessException.class,
                                java.net.http.HttpTimeoutException.class))
                        .build(), defaultReadTimeout, false);
        int dedicatedTimeout = foreshadowTimeoutSeconds > 0 ? foreshadowTimeoutSeconds
                : StoryProperties.ForeshadowAdjudicateProperties.DEFAULT_TIMEOUT_SECONDS;
        int connect = connectTimeoutSeconds > 0 ? connectTimeoutSeconds : 20;
        this.foreshadowTransport = new Transport(
                HttpTimeouts.requestFactory(Math.min(connect, dedicatedTimeout), dedicatedTimeout),
                RetryTemplate.builder().maxAttempts(1).build(), dedicatedTimeout, true);
        log.info("LLM 网关初始化：传输层最大尝试次数 = {}，连接超时 = {}s，读取超时 = {}s，思考烧穿处置 = {}",
                maxAttempts, connectTimeoutSeconds, readTimeoutSeconds, failOnBudgetBurn ? "fail" : "skip");
    }

    private static final class UnavailableChatGptGateway implements ChatGptGateway {
        private IllegalStateException unavailable() { return new IllegalStateException("Continue with ChatGPT 未装配"); }
        public AuthStatus status() { return new AuthStatus(false, null, null); }
        public Authorization beginAuthorization(String redirectUri) { throw unavailable(); }
        public AuthStatus finishAuthorization(String code, String state, String clientId, String redirectUri) { throw unavailable(); }
        public void logout() { }
        public List<ModelOption> models() { return List.of(); }
        public Completion complete(String model, String instructions, String input) { throw unavailable(); }
    }

    @Override
    public String complete(StoryVO.Module module, LlmCall call) {
        // 思考捕获用 ThreadLocal 传递：无论成功、失败还是降级换站，出方法前必须清，
        // 否则线程池复用会把本次调用的思考用量带给下一章
        try {
            return completeInner(module, call);
        } finally {
            ReasoningCapture.clearAll();
        }
    }

    @Override
    public boolean supportsDedicatedScene(StoryVO.Module module, ModelScene scene) {
        return llmRuntimeConfig.resolveDedicatedRoute(module, scene) != null;
    }

    private String completeInner(StoryVO.Module module, LlmCall call) {
        ModelScene scene = call.getScene();
        boolean dedicated = scene != null && scene.requiresDedicatedRoute();
        StoryVO.Module effective;
        StoryVO.Module.ChatModel primary;
        if (dedicated) {
            // capability 只是预检，实际调用时重新解析一次，避免运行时设置变化后落入通用路由。
            var route = llmRuntimeConfig.resolveDedicatedRoute(module, scene);
            if (route == null) {
                IllegalStateException missing = new IllegalStateException("LLM 独立路由不可用：scene=" + scene);
                recordUsage(module, null, call, null, 0L, null, missing);
                throw missing;
            }
            effective = new StoryVO.Module();
            effective.setAiApi(route.api());
            primary = route.model();
            if (call.getMaxTokens() != null && (call.getMaxTokens() <= 0 || call.getMaxTokens() > primary.getMaxTokens())) {
                throw new IllegalArgumentException("LLM 调用输出上限超出独立场景预算：scene=" + scene);
            }
        } else {
            // 通用场景原有运行时覆盖、OAuth 及降级逻辑不变。
            effective = llmRuntimeConfig.applyFallback(llmRuntimeConfig.applyApi(module));
            primary = llmRuntimeConfig.applyModel(scene, resolveChatModel(effective, scene));
            if (llmRuntimeConfig.usesChatGptAuth()) {
                return completeWithChatGpt(effective, primary, call);
            }
        }
        String sceneKey = scene == null ? null : scene.getConfigKey();
        String jobId = jobId();
        GenerationJob job = jobId == null || jobRegistry == null ? null : jobRegistry.get(jobId);
        boolean observeThinking = job != null && (scene == ModelScene.CHAPTER_SUMMARY
                || scene == ModelScene.CHAPTER_AUDIT || scene == ModelScene.STAGE_EXIT_REVIEW
                || scene == ModelScene.CHAPTER_PLAN || scene == ModelScene.STAGE_BLUEPRINT);
        List<StoryVO.Module.ChatModel> chain = ModelFallbackChain.build(effective, scene, primary);
        if (chain.isEmpty()) {
            if (observeThinking) {
                job.observeDisabledThinking(null, null, null, null);
            }
            IllegalStateException missing = new IllegalStateException(
                    "LLM 调用缺少可用模型配置：scene=" + call.getScene());
            recordUsage(effective, null, call, null, 0L, null, missing);
            throw missing;
        }
        // 作业内烧穿黑名单：链中已烧穿的模型直接滤掉，全部烧穿则快速失败，
        // 避免同一场景在无可用预算下重复付费。
        if (dedicated && job != null && job.isModelBurned(sceneKey, primary.getModel())) {
            job.checkActive();
            throw new IllegalStateException("LLM 独立路由已在本作业内耗尽输出预算：scene=" + scene);
        }
        List<StoryVO.Module.ChatModel> live = filterBurned(chain, job, sceneKey);
        if (live.size() < chain.size()) {
            log.warn("场景 {} 降级链含本作业已烧穿的模型，已滤除后执行：{} → {}",
                    call.getScene(),
                    chain.stream().map(StoryVO.Module.ChatModel::getModel).toList(),
                    live.stream().map(StoryVO.Module.ChatModel::getModel).toList());
        }
        for (int i = 0; i < live.size(); i++) {
            if (job != null) {
                job.checkActive();
            }
            StoryVO.Module.ChatModel selected = live.get(i);
            long start = System.currentTimeMillis();
            ReasoningCapture.beginCandidate();
            try {
                ChatResponse response = callOnce(effective, selected, call);
                String content = response == null || response.getResult() == null
                        || response.getResult().getOutput() == null
                        ? "" : StringUtils.defaultString(response.getResult().getOutput().getText());
                ReasoningCapture.Snapshot reasoning = ReasoningCapture.take();
                content = stripThinkingMarkup(content);
                Usage usage = response == null || response.getMetadata() == null
                        ? null : response.getMetadata().getUsage();
                long completionTokens = usage == null || usage.getCompletionTokens() == null
                        ? 0L : usage.getCompletionTokens();
                Long effectiveMaxTokens = call.getMaxTokens() != null
                        ? call.getMaxTokens().longValue() : selected.getMaxTokens();
                long contentChars = StringUtils.length(content);
                String finishReason = response == null || response.getResult() == null
                        || response.getResult().getMetadata() == null
                        ? "-" : String.valueOf(response.getResult().getMetadata().getFinishReason());
                boolean expectJson = !Boolean.FALSE.equals(call.getJsonMode());
                if ("content_filter".equalsIgnoreCase(finishReason) || "refusal".equalsIgnoreCase(finishReason)) {
                    var refused = new ModelRefusalException();
                    recordUsage(effective, selected, call, null, System.currentTimeMillis() - start, usage, refused);
                    throw refused;
                }
                boolean reasonDominates = isReasoningDominant(reasoning, effectiveMaxTokens);
                boolean burnedBudget = isBudgetBurned(
                        content, completionTokens, effectiveMaxTokens, reasoning, finishReason, expectJson);
                boolean burnLike = burnedBudget || StringUtils.isBlank(content);
                if (observeThinking) {
                    if (burnLike) {
                        job.observeDisabledThinking(null, null, null, null);
                    } else {
                        observeDisabledThinking(job, effective, selected, scene, reasoning, completionTokens);
                    }
                }
                if (burnLike && i + 1 < live.size()) {
                    if (burnedBudget && job != null) {
                        job.recordBurnedModel(sceneKey, selected.getModel());
                    }
                    recordUsage(effective, selected, call, null, System.currentTimeMillis() - start,
                            usage, new IllegalStateException("模型返回空内容或思考吃穿输出预算：scene="
                                    + call.getScene() + ", model=" + selected.getModel()
                                    + ", completionTokens=" + completionTokens + "/" + effectiveMaxTokens
                                    + ", contentChars=" + contentChars));
                    log.warn("场景 {} 主模型 {} 思考吃穿输出预算（completionTokens={}/{}，contentChars={}，"
                                    + "finishReason={}），已记失败账{}，降级到备选模型 {}",
                            call.getScene(), selected.getModel(), completionTokens, effectiveMaxTokens,
                            contentChars, finishReason,
                            burnedBudget && job != null ? "并拉黑（本作业内该场景不再重试此模型）" : "",
                            live.get(i + 1).getModel());
                    continue;
                }
                if (burnLike && (failOnBudgetBurn || explicitlyTruncated(finishReason)) && !dedicated) {
                    if (burnedBudget && job != null) {
                        job.recordBurnedModel(sceneKey, selected.getModel());
                    }
                    BudgetBurnException burned = new BudgetBurnException(call.getScene(),
                            selected.getModel(), completionTokens, effectiveMaxTokens, contentChars);
                    recordUsage(effective, selected, call, null, System.currentTimeMillis() - start,
                            usage, burned);
                    throw burned;
                }
                if (burnLike) {
                    if (dedicated && burnedBudget && job != null) {
                        job.recordBurnedModel(sceneKey, selected.getModel());
                    }
                    recordUsage(effective, selected, call, content, System.currentTimeMillis() - start,
                            usage,
                            new IllegalStateException("模型返回空内容或思考吃穿输出预算（链尾无可降级）：scene="
                                    + call.getScene() + ", model=" + selected.getModel()
                                    + ", completionTokens=" + completionTokens + "/" + effectiveMaxTokens
                                    + ", contentChars=" + contentChars));
                    return dedicated ? "" : content;
                }
                if (reasonDominates && !(observeThinking && Boolean.FALSE.equals(selected.getEnableThinking()))) {
                    log.warn("场景 {} 模型 {} 思考占比偏高（reasoningTokens={}/{}，contentChars={}，finishReason={}），"
                                    + "但输出完整已采纳；建议调大 max-tokens 或关闭该场景思考",
                            call.getScene(), selected.getModel(), reasoning.tokens(), effectiveMaxTokens,
                            contentChars, finishReason);
                }
                recordUsage(effective, selected, call, content, System.currentTimeMillis() - start,
                        usage, null);
                return content;
            } catch (BudgetBurnException | ModelRefusalException e) {
                throw e;
            } catch (Exception e) {
                if (observeThinking) {
                    job.observeDisabledThinking(null, null, null, null);
                }
                LlmErrorClassifier.rethrowControlSignal(e);
                recordUsage(effective, selected, call, null, System.currentTimeMillis() - start, null, e);
                boolean hasNext = i + 1 < live.size();
                if (!hasNext || !shouldFallback(e)) {
                    throw e;
                }
                log.warn("场景 {} 主模型 {} 调用失败（{}），降级到备选模型 {}；异常消息：{}；供应商响应：{}",
                        call.getScene(), selected.getModel(),
                        LlmErrorClassifier.classify(e).getDesc(), live.get(i + 1).getModel(),
                        StringUtils.abbreviate(String.valueOf(e.getMessage()), 300),
                        responseBodyOf(e));
            }
        }
        // 循环内必然 return 或 throw，此处不可达；保留以满足编译器
        throw new IllegalStateException("降级链耗尽但未捕获到异常：scene=" + call.getScene());
    }

    private static void observeDisabledThinking(GenerationJob job, StoryVO.Module module,
                                                StoryVO.Module.ChatModel selected, ModelScene scene,
                                                ReasoningCapture.Snapshot reasoning, long completionTokens) {
        Boolean enableThinking = selected.getEnableThinking();
        Long reasoningTokens = reasoning == null ? null : reasoning.tokens();
        String routeKey = null;
        if (Boolean.FALSE.equals(enableThinking) && reasoningTokens != null && reasoningTokens > 0) {
            StoryVO.Module.AiApi api = effectiveApi(module, selected);
            if (api != null) {
                // 用不透明标识区分端点、协议、模型和供应商账户；不在作业或日志中保存地址、密钥。
                String identity = String.join("\u0000", LlmProtocol.parse(api.getProtocol()).getCode(),
                        api.getBaseUrl(), api.getCompletionsPath(), api.getApiKey(),
                        String.valueOf(api.getZeroDataRetention()), selected.getModel());
                routeKey = UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)).toString();
            }
        }
        if (job.observeDisabledThinking(routeKey, enableThinking, reasoningTokens, completionTokens)) {
            log.warn("作业 {}：场景 {} 已请求关闭思考，模型 {} 同一路由仍连续上报显著推理用量"
                            + "（最近 reasoningTokens={}/{} completionTokens）；可核对供应商对关思考的支持",
                    job.getJobId(), scene.getConfigKey(), selected.getModel(), reasoningTokens, completionTokens);
        }
    }

    private String completeWithChatGpt(StoryVO.Module module, StoryVO.Module.ChatModel selected, LlmCall call) {
        String jobId = MDC.get("trace-id");
        GenerationJob job = jobRegistry == null || jobId == null ? null : jobRegistry.get(jobId);
        if (job != null) {
            job.checkActive();
        }
        if (selected == null || StringUtils.isBlank(selected.getModel())) {
            IllegalStateException missing = new IllegalStateException("ChatGPT 模式缺少模型配置");
            recordUsage(module, selected, call, null, 0L, null, missing);
            throw missing;
        }
        long start = System.currentTimeMillis();
        try {
            Boolean enableThinking = selected.getEnableThinking();
            ChatGptGateway.Completion response = enableThinking == null
                    ? chatGptGateway.complete(selected.getModel(), call.getSystemPrompt(), call.getUserPrompt())
                    : chatGptGateway.complete(
                            selected.getModel(), call.getSystemPrompt(), call.getUserPrompt(), enableThinking);
            recordUsageValues(selected, call, response.content(), System.currentTimeMillis() - start,
                    response.promptTokens(), response.completionTokens(), response.totalTokens(), null);
            return response.content();
        } catch (Exception e) {
            recordUsage(module, selected, call, null, System.currentTimeMillis() - start, null, e);
            throw e;
        }
    }

    /** 单次真实调用：消息组装 + 每调用级 runtime options 合并（按协议选择 options 类型） */
    ChatResponse callOnce(StoryVO.Module effective, StoryVO.Module.ChatModel selected, LlmCall call) {
        StoryVO.Module.ChatModel effectiveSelected = applyCallThinkingOverride(selected, call);
        ChatModel chatModel = chatModel(effective, effectiveSelected, call.getScene());
        List<Message> messages = new ArrayList<>();
        if (StringUtils.isNotBlank(call.getSystemPrompt())) {
            messages.add(new SystemMessage(call.getSystemPrompt()));
        }
        messages.add(new UserMessage(call.getUserPrompt()));
        // 每调用级覆盖项走 Prompt 的 runtime options，与模型默认参数合并。
        // Responses 客户端按 ChatOptions 接口读取，复用 OpenAiChatOptions 载体即可
        return chatModel.call(new Prompt(messages, callOptions(effective, effectiveSelected, call)));
    }

    private static StoryVO.Module.ChatModel applyCallThinkingOverride(StoryVO.Module.ChatModel selected, LlmCall call) {
        if (selected == null || call == null || call.getEnableThinking() == null
                || java.util.Objects.equals(selected.getEnableThinking(), call.getEnableThinking())) {
            return selected;
        }
        StoryVO.Module.ChatModel copy = new StoryVO.Module.ChatModel();
        copy.setModel(selected.getModel());
        copy.setMaxTokens(selected.getMaxTokens());
        copy.setTemperature(selected.getTemperature());
        copy.setEnableThinking(call.getEnableThinking());
        copy.setBaseUrl(selected.getBaseUrl());
        copy.setApiKey(selected.getApiKey());
        copy.setProtocol(selected.getProtocol());
        copy.setCompletionsPath(selected.getCompletionsPath());
        copy.setReadTimeoutSeconds(selected.getReadTimeoutSeconds());
        return copy;
    }

    /**
     * 按场景解析本次调用实际使用的模型配置：
     * 总开关开（unifiedModelEnabled=true）、场景为 null、或 scene-models 未配置该场景 → 回退统一 chatModel；
     * 否则使用 scene-models 中对应场景的独立配置。
     */
    private StoryVO.Module.ChatModel resolveChatModel(StoryVO.Module module, ModelScene scene) {
        if (module == null || module.getChatModel() == null) {
            return null;
        }
        if (Boolean.FALSE.equals(module.getUnifiedModelEnabled())
                && scene != null && module.getSceneModels() != null) {
            StoryVO.Module.ChatModel sceneModel = module.getSceneModels().get(scene.getConfigKey());
            if (sceneModel != null) {
                StoryVO.Module.ChatModel base = module.getChatModel();
                StoryVO.Module.ChatModel merged = new StoryVO.Module.ChatModel();
                merged.setModel(StringUtils.isNotBlank(sceneModel.getModel()) ? sceneModel.getModel() : base.getModel());
                merged.setMaxTokens(sceneModel.getMaxTokens() != null ? sceneModel.getMaxTokens() : base.getMaxTokens());
                merged.setTemperature(sceneModel.getTemperature() != null ? sceneModel.getTemperature() : base.getTemperature());
                merged.setEnableThinking(sceneModel.getEnableThinking() != null ? sceneModel.getEnableThinking() : base.getEnableThinking());
                merged.setBaseUrl(sceneModel.getBaseUrl());
                merged.setApiKey(sceneModel.getApiKey());
                merged.setProtocol(sceneModel.getProtocol());
                merged.setCompletionsPath(sceneModel.getCompletionsPath());
                return merged;
            }
        }
        return module.getChatModel();
    }

    /** 异常记账路径的模型解析已并入降级链循环（selected 恒非空），此处不再需要单独兜底 */

    private ChatModel chatModel(StoryVO.Module module, StoryVO.Module.ChatModel selected, ModelScene scene) {
        StoryVO.Module.AiApi api = effectiveApi(module, selected);
        boolean dedicated = scene != null && scene.requiresDedicatedRoute();
        Integer override = scene == ModelScene.CHAPTER_CONTENT
                ? llmRuntimeConfig.resolveSceneReadTimeoutSeconds(module, scene) : null;
        Transport base = dedicated ? foreshadowTransport : transport;
        int readTimeout = override == null ? base.readTimeoutSeconds() : override;
        // 同一个模型可能同时用于正文和其他场景；只在传输设置一致时共享客户端。
        String key = chatModelCacheKey(api, selected) + "|" + dedicated + "|" + readTimeout;
        return chatModelCache.computeIfAbsent(key, k -> buildChatModel(api, selected,
                readTimeout == base.readTimeoutSeconds() ? base : new Transport(
                        HttpTimeouts.requestFactory(connectTimeoutSeconds, readTimeout),
                        base.retryTemplate(), readTimeout, base.singleAttempt())));
    }


    static String chatModelCacheKey(StoryVO.Module.AiApi api, StoryVO.Module.ChatModel selected) {
        // protocol 已在 api 上（effectiveApi 合成后即含场景协议），缓存键带上它才能区分
        // "同地址同模型、不同协议"的两个客户端
        return api.getProtocol() + "|" + api.getBaseUrl() + "|" + api.getApiKey() + "|" + api.getZeroDataRetention()
                + "|" + api.getCompletionsPath() + "|" + selected.getModel() + "|" + selected.getMaxTokens()
                + "|" + selected.getEnableThinking() + "|" + selected.getTemperature();
    }

    private static StoryVO.Module.AiApi effectiveApi(StoryVO.Module module, StoryVO.Module.ChatModel selected) {
        StoryVO.Module.AiApi fallback = module.getAiApi();
        boolean hasSceneApi = selected != null
                && (StringUtils.isNotBlank(selected.getBaseUrl()) || StringUtils.isNotBlank(selected.getApiKey()));
        boolean hasScenePath = selected != null && StringUtils.isNotBlank(selected.getCompletionsPath());
        boolean hasSceneProtocol = selected != null && StringUtils.isNotBlank(selected.getProtocol());
        if (fallback == null || (!hasSceneApi && !hasScenePath && !hasSceneProtocol)) {
            return fallback;
        }
        StoryVO.Module.AiApi api = new StoryVO.Module.AiApi();
        api.setBaseUrl(hasSceneApi && StringUtils.isNotBlank(selected.getBaseUrl())
                ? selected.getBaseUrl() : fallback.getBaseUrl());
        api.setApiKey(hasSceneApi && StringUtils.isNotBlank(selected.getApiKey())
                ? selected.getApiKey() : fallback.getApiKey());
        api.setCompletionsPath(hasScenePath ? selected.getCompletionsPath() : fallback.getCompletionsPath());
        api.setZeroDataRetention(fallback.getZeroDataRetention());
        // 协议：场景显式声明时以场景为准（选中转站即随站切协议），否则继承全局。
        // 全局 OpenAI + 评审场景指向 Anthropic 站时，两边必须各用各的客户端与 options 载体
        api.setProtocol(hasSceneProtocol ? selected.getProtocol() : fallback.getProtocol());
        return api;
    }

    /**
     * 按协议构建模型客户端。三协议共用网关的烧穿判定/降级链/记账——它们只依赖
     * ChatResponse/Usage 抽象，协议差异全部隔离在各 build 方法内部。
     */
    private ChatModel buildChatModel(StoryVO.Module.AiApi api, StoryVO.Module.ChatModel selected, Transport transport) {
        return switch (LlmProtocol.parse(api.getProtocol())) {
            case ANTHROPIC -> buildAnthropicChatModel(api, selected, transport);
            case RESPONSES -> new ResponsesApiChatModel(api, selected, transport.requestFactory(),
                    transport.retryTemplate(), transport.singleAttempt());
            case OPENAI -> buildOpenAiChatModel(api, selected, transport);
        };
    }

    private OpenAiChatModel buildOpenAiChatModel(StoryVO.Module.AiApi api, StoryVO.Module.ChatModel selected,
                                                Transport transport) {
        OpenAiApi.Builder apiBuilder = OpenAiApi.builder()
                .baseUrl(api.getBaseUrl())
                .apiKey(api.getApiKey());
        // 供应商路径不同：智谱无 /v1 前缀，标准 OpenAI 兼容代理留空即默认 /v1/chat/completions。
        // 但 baseUrl 已带 /v1 时（OpenAI 客户端与 AgentHub 文档的常见写法），默认路径再拼 /v1
        // 会变成 /v1/v1/chat/completions → 404 not found。与模型列表 / Responses / Anthropic
        // 的"带不带 /v1 均可"对齐——三协议 + 模型列表都必须同样适配
        if (StringUtils.isNotBlank(api.getCompletionsPath())) {
            apiBuilder.completionsPath(api.getCompletionsPath());
        } else {
            String derived = openAiCompletionsPath(api.getBaseUrl());
            if (StringUtils.isNotBlank(derived)) {
                apiBuilder.completionsPath(derived);
            }
        }
        // 普通场景保留兼容重试；独立裁决不能为协商附加字段而多次出网。
        apiBuilder.restClientBuilder(RestClient.builder().requestFactory(transport.requestFactory())
                .requestInterceptor(chatInterceptor(api, selected.getEnableThinking(), transport.singleAttempt())));
        OpenAiChatOptions.Builder optionBuilder = OpenAiChatOptions.builder()
                .model(selected.getModel());
        // 输出上限留空 = 不显式下发 max_tokens，由供应商按模型自身上限裁决（旧代码直接 intValue()，
        // 留空即 NPE，所以"留空=不限"这条路径从来没真正可用）。不设上限**不等于无限输出**：
        // 每个模型都有硬性 max-output（glm-5.3-flash 131072、deepseek-v4-pro 128000），到点必被截断。
        // 注意代价：没有显式上限时烧穿判据①（撞 90% 上限）与④（思考占 80%）都失去基准，
        // 只剩"正文为空"能识别——所以优先给场景配一个接近天花板的具体值，留空只作最后手段。
        if (selected.getMaxTokens() != null) {
            optionBuilder.maxTokens(selected.getMaxTokens().intValue());
        }
        // 采样温度：配置显式给定时写入默认选项；null 则走供应商默认
        if (selected.getTemperature() != null) {
            optionBuilder.temperature(selected.getTemperature());
        }
        OpenAiChatOptions options = optionBuilder.build();
        return OpenAiChatModel.builder()
                .openAiApi(apiBuilder.build())
                .defaultOptions(options)
                .retryTemplate(transport.retryTemplate())
                .build();
    }

    /**
     * OpenAI 协议的 completionsPath 推导：baseUrl 已带 /v1 时返回 /chat/completions，
     * 否则返回空串（交由 OpenAiApi 默认的 /v1/chat/completions）。
     *
     * 为什么需要它：OpenAiApi 的默认路径固定拼 /v1/chat/completions，用户把
     * baseUrl 写成 https://api.example.com/v1（OpenAI 客户端与多数中转站文档的常见写法）时
     * 会得到 /v1/v1/chat/completions → 404。与 {@code ResponsesApiChatModel.responsesEndpoint}、
     * {@code ModelListClient} 的"带不带 /v1 均可"保持同一适配承诺。
     *
     * 返回空串而不是 /v1/chat/completions：后者会覆盖 OpenAiApi 的内部默认值，
     * 让"默认路径"与"显式路径"两条分支产生分歧，后续改默认值时会漏改一处。
     */
    static String openAiCompletionsPath(String baseUrl) {
        String base = StringUtils.defaultString(baseUrl).trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base.endsWith("/v1") ? "/chat/completions" : "";
    }

    /**
     * Anthropic Messages 协议（/v1/messages）客户端。与 OpenAI 路径的协议差异：
     *
     *   · max_tokens 是必填参数——配置留空时给 {@link #ANTHROPIC_DEFAULT_MAX_TOKENS}，
     *       没法像 OpenAI 那样"留空=不下发"；
     *   · 无 response_format JSON mode（JSON 场景靠 prompt 约束，本就是项目的基线手段）；
     *   · enable_thinking / x-cmd-zdr / DashScope 注入是 OpenAI 路径专属，此处不适用。
     *       思考改由原生 ThinkingConfig 表达，且必须在每次调用时裁决（见
     *       {@link #anthropicCallOptions}）：Spring AI 的 runtime options 合并规则是
     *       "非空字段覆盖默认"，若思考固化在 defaultOptions，带小 maxTokens 的调用
     *       （选择器/摘要）合并后会出现 max_tokens < budget_tokens 的非法组合被 400；
     *   · 温度上限 1.0 的全局校验与 Anthropic 官方一致，无需特判。
     *
     */
    private AnthropicChatModel buildAnthropicChatModel(StoryVO.Module.AiApi api, StoryVO.Module.ChatModel selected,
                                                      Transport transport) {
        String baseUrl = StringUtils.defaultString(api.getBaseUrl());
        // apiKey 空串兜底：Builder.build() 断言非 null（本地无鉴权中转允许不填 key，
        // 官方端点空 key 会得到清晰的 401 而不是构建期异常）
        AnthropicApi.Builder apiBuilder = AnthropicApi.builder()
                .baseUrl(baseUrl)
                .apiKey(StringUtils.defaultString(api.getApiKey()));
        // completionsPath 是 OpenAI 语义的字段（如智谱用户 yml 里的 /chat/completions）：
        // 切到 anthropic 协议后若原样沿用会拼出错误端点、404 难排查——只接受含 messages 的路径
        String customPath = StringUtils.trimToNull(api.getCompletionsPath());
        if (customPath != null) {
            if (customPath.toLowerCase().contains("messages")) {
                apiBuilder.completionsPath(customPath.startsWith("/") ? customPath : "/" + customPath);
            } else {
                log.warn("completionsPath={} 不像 Anthropic Messages 路径，已忽略（anthropic 协议按默认 /v1/messages 拼接）",
                        customPath);
            }
        } else if (baseUrl.endsWith("/v1")) {
            // AnthropicApi 是 baseUrl+completionsPath 直接拼接：base 带 /v1 会拼出 /v1/v1/messages。
            // 与模型列表/Responses 端点"带不带 /v1 均可"的适配承诺保持同款行为
            apiBuilder.completionsPath("/messages");
        }
        // 超时必须注入（与 OpenAI 路径同款）；思考提取拦截器按 /messages 响应形态解析
        apiBuilder.restClientBuilder(anthropicRestClientBuilder(transport.requestFactory()));
        AnthropicChatOptions.Builder optionBuilder = AnthropicChatOptions.builder()
                .model(selected.getModel());
        // defaultOptions 只固化 model + maxTokens 兜底：思考/温度随每次调用生效上限动态裁决
        optionBuilder.maxTokens(selected.getMaxTokens() != null
                ? selected.getMaxTokens().intValue() : ANTHROPIC_DEFAULT_MAX_TOKENS);
        if (Boolean.TRUE.equals(selected.getEnableThinking()) && (selected.getMaxTokens() == null
                || selected.getMaxTokens() < 2048)) {
            log.warn("Anthropic 协议 maxTokens={} 不足以为思考分配预算（需 ≥2048），思考仅在预算充足的具体调用上开启：model={}",
                    selected.getMaxTokens(), selected.getModel());
        }
        return AnthropicChatModel.builder()
                .anthropicApi(apiBuilder.build())
                .defaultOptions(optionBuilder.build())
                .retryTemplate(transport.retryTemplate())
                .build();
    }

    private static boolean shouldFallback(Throwable e) {
        return LlmErrorClassifier.classify(e) != LlmErrorClassifier.Kind.CONTENT_POLICY;
    }

    /**
     * 剥离混进正文的思考标记。部分中转站不把思考放进 reasoning_content，
     * 而是用 <think>…</think>（或 <thinking>）包在 content 里返回。
     * 不剥离的后果：正文里出现大段推理文字，JSON 场景直接解析失败、正文场景出现"模型自述"。
     * 只剥标记块，不碰正常文本；无标记时零开销（indexOf 判断先走）。
     */
    static String stripThinkingMarkup(String content) {
        if (StringUtils.isBlank(content)) {
            return content;
        }
        // 两种形态：① <think>…</think> 标签块；② ```reasoning/think/thinking 围栏块。
        // 正常正文既无 < 也无反引号，两个分支都不进，零正则开销
        String cleaned = content;
        if (cleaned.indexOf('<') >= 0) {
            cleaned = cleaned.replaceAll(
                    "(?is)<think(?:ing)?\\b[^>]*>.*?</think(?:ing)?>", "");
        }
        if (cleaned.indexOf("`") >= 0) {
            cleaned = cleaned.replaceAll(
                    "(?is)```(?:reasoning|think|thinking)[^\\n]*\\n.*?```", "");
        }
        // 只剩空白时说明整段都是思考：返回空串让上层按"空回复"处理（换站/失败），
        // 而不是把一段空白当正文交出去
        return cleaned.isBlank() ? "" : cleaned.stripLeading();
    }

    /**
     * 过滤降级链中本作业已烧穿的站点。全部烧穿时分流：fail 模式直接抛
     * {@link BudgetBurnException}（黑名单内的模型重试必然复发，再调一次只是把同样的
     * token 再烧一遍）；skip 模式回退原链走既有出口（烧穿换站 → 链尾 fail-soft）。
     * 无作业语境（离线工具/无 MDC）原样返回整链
     */
    List<StoryVO.Module.ChatModel> filterBurned(List<StoryVO.Module.ChatModel> chain,
                                                GenerationJob job, String sceneKey) {
        if (job == null) {
            return chain;
        }
        List<StoryVO.Module.ChatModel> live = chain.stream()
                .filter(m -> !job.isModelBurned(sceneKey, m.getModel()))
                .toList();
        if (live.isEmpty()) {
            if (failOnBudgetBurn) {
                throw new BudgetBurnException("本场景全部候选模型均在本作业内烧穿过输出预算"
                        + "（确定性故障，重试必然复发）：scene=" + sceneKey
                        + ", models=" + chain.stream().map(StoryVO.Module.ChatModel::getModel).toList()
                        + "。请把该场景切换到非思考型模型后重试（已生成章节均已落盘，可 resume）");
            }
            return chain;
        }
        return live;
    }

    /** 当前作业 id（logback MDC 的 trace-id）；无作业语境（离线工具/同步调试）返回 null */
    private static String jobId() {
        return MDC.get("trace-id");
    }

    /** fail 模式下的烧穿终止异常：越过降级链直抵作业层，携带归因所需的全部量化证据 */
    static final class BudgetBurnException extends IllegalStateException {
        BudgetBurnException(ModelScene scene, String model, long completionTokens,
                            Long maxTokens, long contentChars) {
            super("思考烧穿输出预算且 novel.llm.on-budget-burn=fail：scene=" + scene
                    + ", model=" + model
                    + ", completionTokens=" + completionTokens + "/" + maxTokens
                    + ", contentChars=" + contentChars
                    + "。请把该场景切换到非思考型模型后重试（已生成章节均已落盘，可 resume）");
        }

        /** 全链烧穿变体：消息已完整自述，直接以文本构造 */
        BudgetBurnException(String message) {
            super(message);
        }
    }

    static boolean isReasoningDominant(ReasoningCapture.Snapshot reasoning, Long effectiveMaxTokens) {
        return effectiveMaxTokens != null && effectiveMaxTokens > 0
                && reasoning != null && reasoning.tokens() != null
                && reasoning.tokens() * 10 >= effectiveMaxTokens * 8;
    }

    private static final class ModelRefusalException extends IllegalStateException {
        ModelRefusalException() { super("content_filter: 模型拒绝生成，未采纳返回内容"); }
    }

    static boolean stoppedNormally(String finishReason) {
        return "STOP".equalsIgnoreCase(finishReason) || "END_TURN".equalsIgnoreCase(finishReason)
                || "completed".equalsIgnoreCase(finishReason);
    }

    private static boolean explicitlyTruncated(String finishReason) {
        return "LENGTH".equalsIgnoreCase(finishReason) || "MAX_TOKENS".equalsIgnoreCase(finishReason)
                || "incomplete".equalsIgnoreCase(finishReason);
    }

    static boolean isBudgetBurned(String content, long completionTokens, Long effectiveMaxTokens,
                                  ReasoningCapture.Snapshot reasoning, String finishReason, boolean expectJson) {
        if (explicitlyTruncated(finishReason)) return true;
        boolean nearCeiling = effectiveMaxTokens != null && effectiveMaxTokens > 0
                && completionTokens * 10 >= effectiveMaxTokens * 9;
        boolean reasonDominates = isReasoningDominant(reasoning, effectiveMaxTokens);
        if (!nearCeiling && !reasonDominates) return false;
        boolean truncatedOrEmpty = StringUtils.isBlank(content) || (expectJson && looksTruncatedJson(content));
        boolean normalStop = stoppedNormally(finishReason);
        return (reasonDominates && (!normalStop || truncatedOrEmpty))
                || (nearCeiling && (truncatedOrEmpty || (!expectJson && !normalStop)));
    }

    /**
     * JSON 截断粗判：剥掉闭合的 markdown 代码围栏后尝试完整解析，失败即判残。
     * 证据驱动：deepseek 备选那次翻车输出死在中文引号中间（…李默辩解：「我），
     * 尾字符是引号本身，"尾字符是否闭合"的启发式判不出来，必须真解析。
     * 仅在撞输出上限时调用（此时截断概率最高），解析开销可忽略
     */
    static boolean looksTruncatedJson(String content) {
        String text = content.trim();
        if (text.startsWith("```")) {
            int firstLineEnd = text.indexOf('\n');
            if (firstLineEnd > 0) {
                text = text.substring(firstLineEnd + 1);
            }
            int fence = text.lastIndexOf("```");
            if (fence >= 0) {
                text = text.substring(0, fence);
            }
        }
        try {
            JSON.readTree(text);
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    /** 从异常链提取 HTTP 4xx/5xx 的响应体（供应商原始报错），供确定性失败的日志归因；提取不到返回 "-" */
    private static String responseBodyOf(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof org.springframework.web.client.RestClientResponseException rest) {
                return StringUtils.abbreviate(rest.getResponseBodyAsString(), 500);
            }
            // Spring AI 自家异常：HTTP 4xx/5xx 的响应体在 message 里（RestClientResponseException 之外的通道）
            if (t instanceof org.springframework.ai.retry.NonTransientAiException nonTransient) {
                return StringUtils.abbreviate(String.valueOf(nonTransient.getMessage()), 500);
            }
            if (t instanceof org.springframework.web.client.HttpStatusCodeException http) {
                return StringUtils.abbreviate(http.getResponseBodyAsString(), 500);
            }
        }
        return "-";
    }


    private static final Set<String> PARAMETER_REJECTION_CODES = Set.of(
            "unknown_parameter", "unrecognized_parameter", "unsupported_parameter", "invalid_parameter",
            "invalidparameter", "unexpected_parameter", "invalid_value", "unsupported_value",
            "extra_forbidden", "value_error", "value_error.extra");
    private static final String PARAMETER_REJECTION = "(?:not (?:supported|allowed|permitted|accepted|recognized|valid)"
            + "|does not support|cannot be disabled|must be enabled|unsupported|unrecognized|unknown|invalid|unexpected"
            + "|extra (?:inputs?|fields?)(?: are)? not permitted)";
    private static final Pattern PARAMETER_REJECTION_REASON = Pattern.compile(
            "\\b" + PARAMETER_REJECTION + "\\b", Pattern.CASE_INSENSITIVE);

    private enum ThinkingDisableStrategy {
        ALL("enable_thinking|thinking|reasoning_effort"),
        ENABLE_THINKING_ONLY("enable_thinking"),
        ENABLE_THINKING_ON("enable_thinking"),
        NONE("");

        private final Pattern parameter;
        private final Pattern explicitRejection;

        ThinkingDisableStrategy(String fields) {
            String path = "(?:" + fields + ")(?:\\.[\\w-]+)*";
            parameter = Pattern.compile("(?:body\\.)?" + path, Pattern.CASE_INSENSITIVE);
            String field = "['\"`]?(?<![\\w.-])" + path + "(?![\\w-]|\\.[\\w-])['\"`]?";
            String disabledValue = "(?:\\s*[:=]\\s*['\"`]?(?:false|true|disabled|none)\\b['\"`]?)?";
            explicitRejection = Pattern.compile(
                    "\\b(?:unknown|unrecognized|unsupported|unexpected|invalid|extra)\\s+"
                            + "(?:(?:request|input)\\s+)?(?:parameters?|fields?|arguments?|keys?|properties|values?(?:\\s+for)?)"
                            + "(?:\\s+supplied)?\\s*[:=]?\\s*" + field
                            + "|" + field + disabledValue + "(?:\\s+(?:is|are|was|value|parameter|field|disabled)\\b)*"
                            + "(?:\\s+|\\s*:\\s*)" + PARAMETER_REJECTION + "\\b",
                    Pattern.CASE_INSENSITIVE);
        }

        ThinkingDisableStrategy lessInjection() {
            return this == ALL ? ENABLE_THINKING_ONLY : NONE;
        }
    }

    private static boolean rejectsThinkingFields(byte[] body, ThinkingDisableStrategy strategy) {
        try {
            return rejectsThinkingFields(JSON.readTree(body), strategy);
        } catch (IOException e) {
            // 部分中转站以纯文本返回参数错误；仍要求字段名与拒绝措辞直接关联。
            return strategy.explicitRejection.matcher(new String(body, StandardCharsets.UTF_8)).find();
        }
    }

    private static boolean rejectsThinkingFields(JsonNode error, ThinkingDisableStrategy strategy) {
        if (error == null) {
            return false;
        }
        if (error.isTextual()) {
            return strategy.explicitRejection.matcher(error.asText()).find();
        }
        if (error.isArray()) {
            for (JsonNode detail : error) {
                if (rejectsThinkingFields(detail, strategy)) {
                    return true;
                }
            }
            return false;
        }
        if (!error.isObject()) {
            return false;
        }
        String parameter = StringUtils.firstNonBlank(error.path("param").asText(null),
                error.path("parameter").asText(null), error.path("field").asText(null));
        var location = error.path("loc");
        if (parameter == null && location.isArray() && "body".equals(location.path(0).asText())) {
            parameter = location.path(1).asText(null);
        }
        if (parameter != null) {
            // 有结构化定位时以它为准，不把错误正文中顺带提到的字段当成拒绝对象。
            return strategy.parameter.matcher(parameter).matches()
                    && (PARAMETER_REJECTION_CODES.contains(error.path("code").asText("").toLowerCase(Locale.ROOT))
                        || PARAMETER_REJECTION_CODES.contains(error.path("type").asText("").toLowerCase(Locale.ROOT))
                        || PARAMETER_REJECTION_REASON.matcher(error.path("message").asText("")).find()
                        || PARAMETER_REJECTION_REASON.matcher(error.path("msg").asText("")).find());
        }
        return rejectsThinkingFields(error.get("error"), strategy)
                || rejectsThinkingFields(error.get("message"), strategy)
                || rejectsThinkingFields(error.get("detail"), strategy);
    }

    private static void rememberThinkingStrategy(AtomicReference<ThinkingDisableStrategy> ref,
                                                 ThinkingDisableStrategy accepted) {
        // 同一实例的并发请求可能从同一策略出发。只向少注入的方向提交已成功的策略。
        ThinkingDisableStrategy current;
        do {
            current = ref.get();
        } while (current.ordinal() < accepted.ordinal() && !ref.compareAndSet(current, accepted));
    }

    private static byte[] applyDisableThinking(byte[] body, ThinkingDisableStrategy strategy) throws IOException {
        if (strategy == ThinkingDisableStrategy.NONE || body == null || body.length == 0) {
            return body;
        }
        ObjectNode node = (ObjectNode) JSON.readTree(body);
        if (strategy == ThinkingDisableStrategy.ENABLE_THINKING_ON) {
            node.put("enable_thinking", true);
            return JSON.writeValueAsBytes(node);
        }
        node.put("enable_thinking", false);
        if (strategy == ThinkingDisableStrategy.ALL) {
            node.putObject("thinking").put("type", "disabled");
            node.put("reasoning_effort", "none");
        }
        return JSON.writeValueAsBytes(node);
    }

    ClientHttpRequestInterceptor chatInterceptor(StoryVO.Module.AiApi api, boolean disableThinking) {
        return chatInterceptor(api, disableThinking ? Boolean.FALSE : null, false);
    }

    ClientHttpRequestInterceptor chatInterceptor(StoryVO.Module.AiApi api, Boolean enableThinking) {
        return chatInterceptor(api, enableThinking, false);
    }

    private ClientHttpRequestInterceptor chatInterceptor(StoryVO.Module.AiApi api, Boolean enableThinking,
                                                         boolean singleAttempt) {
        // 低延迟独立场景只发送 DashScope 兼容的单字段，不试探额外字段。
        ThinkingDisableStrategy initial;
        if (Boolean.FALSE.equals(enableThinking)) {
            initial = singleAttempt ? ThinkingDisableStrategy.ENABLE_THINKING_ONLY : ThinkingDisableStrategy.ALL;
        } else if (Boolean.TRUE.equals(enableThinking)) {
            initial = ThinkingDisableStrategy.ENABLE_THINKING_ON;
        } else {
            initial = ThinkingDisableStrategy.NONE;
        }
        AtomicReference<ThinkingDisableStrategy> strategyRef = new AtomicReference<>(initial);
        return (request, body, execution) -> {
            if (Boolean.TRUE.equals(api.getZeroDataRetention())) {
                request.getHeaders().set("x-cmd-zdr", "1");
            }
            String path = request.getURI() == null ? null : request.getURI().getPath();
            if (path == null || !path.endsWith("/chat/completions")) {
                return execution.execute(request, body);
            }
            ThinkingDisableStrategy start = strategyRef.get();
            ThinkingDisableStrategy active = start;
            byte[] payload = body;
            if (active != ThinkingDisableStrategy.NONE && body != null && body.length > 0) {
                try {
                    payload = applyDisableThinking(body, active);
                } catch (Exception e) {
                    log.warn("注入关闭思考参数失败，按原请求发送：{}", e.getMessage());
                }
            }
            boolean injected = payload != body;
            ClientHttpResponse response = execution.execute(request, payload);
            while (true) {
                var status = response.getStatusCode();
                if (status.is2xxSuccessful()) {
                    if (active != start) {
                        rememberThinkingStrategy(strategyRef, active);
                    }
                    return bufferAndExtractReasoning(response, false);
                }
                // 只把参数校验错误作为协商候选；429、鉴权、找不到模型等直接交给上层处理。
                if (singleAttempt || !injected || active == ThinkingDisableStrategy.NONE
                        || (status.value() != 400 && status.value() != 422)) {
                    return response;
                }
                byte[] errorBody;
                try {
                    errorBody = response.getBody().readAllBytes();
                } catch (IOException e) {
                    response.close();
                    throw e;
                }
                // 响应流可能只能读一次。若不重试，把原始字节、状态和头交还 Spring AI 的错误处理器。
                if (!rejectsThinkingFields(errorBody, active)) {
                    return new BufferedClientHttpResponse(response, errorBody);
                }
                ThinkingDisableStrategy next = active.lessInjection();
                try {
                    payload = applyDisableThinking(body, next);
                } catch (Exception e) {
                    log.warn("构造关闭思考兼容请求失败，不再重试：{}", e.getMessage());
                    return new BufferedClientHttpResponse(response, errorBody);
                }
                response.close();
                log.warn("供应商拒绝思考参数（HTTP {}），按 {} → {} 重试", status.value(), active, next);
                active = next;
                ReasoningCapture.recordCompatibilityRetry();
                response = execution.execute(request, payload);
            }
        };
    }

    /**
     * 把响应体读进内存、提取思考内容，再以可重复读取的包装返回。
     *
     * 为什么必须在这里做：Spring AI 1.0.0 的 {@code OpenAiApi.ChatCompletionMessage}
     * 没有 {@code reasoning_content} 字段，供应商返回的思考内容会被 Jackson 静默丢弃——正文不受污染，
     * 但调用方也拿不到任何思考信号（长度、占用 token），烧穿判定只能靠 usage 反推。
     * 在这一层提取，既补上观测信号，又能剥掉混进 content 的思考标记。
     * anthropicShape=true 时按 /messages 的 content[] thinking 块解析（见 extractAnthropicReasoning）。
     *
     * 代价：响应体全量读入内存。项目全部调用都是非流式（chatModel.call），
     * 单章正文量级几十 KB，可接受；若将来引入流式必须改成增量扫描。
     */
    private ClientHttpResponse bufferAndExtractReasoning(ClientHttpResponse response, boolean anthropicShape) {
        byte[] body;
        try (java.io.InputStream in = response.getBody()) {
            body = in.readAllBytes();
        } catch (Exception e) {
            log.warn("响应体缓冲失败，跳过思考内容提取：{}", e.getMessage());
            return response;
        }
        try {
            if (anthropicShape) {
                body = stripAnthropicThinking(body);
            } else {
                extractReasoning(body);
            }
        } catch (Exception e) {
            // 提取是增强能力，失败绝不影响正常解析
            log.debug("思考内容提取失败（不影响调用）：{}", e.getMessage());
        }
        return new BufferedClientHttpResponse(response, body);
    }

    /** 从响应 JSON 里读出思考长度与思考 token，写入线程级捕获槽 */
    private void extractReasoning(byte[] body) throws Exception {
        if (body.length == 0) {
            return;
        }
        var root = JSON.readTree(body);
        if (root == null || !root.has("choices")) {
            return;
        }
        var choices = root.get("choices");
        if (choices == null || !choices.isArray() || choices.isEmpty()) {
            return;
        }
        var message = choices.get(0).get("message");
        long chars = 0;
        if (message != null) {
            // 主流命名：DashScope / DeepSeek / Kimi 用 reasoning_content；部分中转站用 reasoning
            for (String field : new String[]{"reasoning_content", "reasoning"}) {
                var node = message.get(field);
                if (node != null && !node.isNull()) {
                    chars += node.asText("").length();
                }
            }
        }
        Long reasoningTokens = null;
        Long cachedPromptTokens = null;
        var usage = root.get("usage");
        if (usage != null) {
            var details = usage.get("completion_tokens_details");
            if (details != null && details.has("reasoning_tokens")) {
                reasoningTokens = details.get("reasoning_tokens").asLong();
            } else if (usage.has("reasoning_tokens")) {
                reasoningTokens = usage.get("reasoning_tokens").asLong();
            }
            var promptDetails = usage.get("prompt_tokens_details");
            if (promptDetails != null && promptDetails.has("cached_tokens")
                    && !promptDetails.get("cached_tokens").isNull()) {
                cachedPromptTokens = promptDetails.get("cached_tokens").asLong();
            } else if (usage.has("prompt_cache_hit_tokens") && !usage.get("prompt_cache_hit_tokens").isNull()) {
                cachedPromptTokens = usage.get("prompt_cache_hit_tokens").asLong();
            }
        }
        if (chars > 0 || reasoningTokens != null || cachedPromptTokens != null) {
            ReasoningCapture.set(chars, reasoningTokens, cachedPromptTokens, null);
        }
    }

    /**
     * Anthropic /messages 响应的思考剥离与提取：
     * Spring AI 1.0.0 的 {@code AnthropicChatModel.toChatResponse} 会把 content[] 里的
     * thinking 块也包装成一个 Generation（AssistantMessage 的正文取 thinking 字段），
     * 且思考块排在首位——网关 {@code response.getResult()} 取第一个结果，拿到的将是
     * 思考文本而非正文，因此在拦截器里重写 content：
     *
     *   · 丢弃 thinking / redacted_thinking 块（思考字符数先记入 ReasoningCapture 供观测与记账）；
     *   · 多个 text 块合并为单块（Spring AI 每块一个 Generation，网关只取首个，多块会静默丢正文）；
     *   · 纯思考响应（无 text 块）→ content 置空数组，交给网关按"空回复"走换站/fail-soft。
     *
     * 与 OpenAI 路径同款哲学："交给 Spring AI 的永远是干净正文"。
     * Anthropic 的 usage 只报 input/output tokens，不单独上报思考 token——判据④（思考占比）
     * 对该协议天然缺失，烧穿判定退回判据①③（撞上限/空正文）仍可用
     */
    static byte[] stripAnthropicThinking(byte[] body) throws Exception {
        if (body == null || body.length == 0) {
            return body;
        }
        var root = JSON.readTree(body);
        var content = root.get("content");
        if (content == null || !content.isArray() || content.isEmpty()) {
            return body;
        }
        long thinkingChars = 0;
        StringBuilder text = new StringBuilder();
        boolean hasThinking = false;
        int textBlockCount = 0;
        for (var block : content) {
            if (block == null) {
                continue;
            }
            String type = block.path("type").asText();
            if ("thinking".equals(type) || "redacted_thinking".equals(type)) {
                hasThinking = true;
                thinkingChars += block.path("thinking").asText("").length();
            } else if ("text".equals(type)) {
                textBlockCount++;
                text.append(block.path("text").asText(""));
            }
        }
        var usage = root.get("usage");
        Long cachedPromptTokens = usage != null && usage.has("cache_read_input_tokens")
                && !usage.get("cache_read_input_tokens").isNull()
                ? usage.get("cache_read_input_tokens").asLong() : null;
        Long cacheCreationTokens = usage != null && usage.has("cache_creation_input_tokens")
                && !usage.get("cache_creation_input_tokens").isNull()
                ? usage.get("cache_creation_input_tokens").asLong() : null;
        if (thinkingChars > 0 || cachedPromptTokens != null || cacheCreationTokens != null) {
            ReasoningCapture.set(thinkingChars, null, cachedPromptTokens, cacheCreationTokens);
        }
        if (!hasThinking && textBlockCount <= 1) {
            // 无思考块且非多 text 块时原样返回原引用
            return body;
        }
        com.fasterxml.jackson.databind.node.ArrayNode replaced = JSON.createArrayNode();
        if (text.length() > 0) {
            ObjectNode textBlock = replaced.addObject();
            textBlock.put("type", "text");
            textBlock.put("text", text.toString());
        }
        ((ObjectNode) root).set("content", replaced);
        return JSON.writeValueAsBytes(root);
    }

    static final class ReasoningCapture {
        record Snapshot(long chars, Long tokens, Long cachedPromptTokens, Long cacheCreationTokens) {
        }

        private static final ThreadLocal<Snapshot> HOLDER = new ThreadLocal<>();
        private static final ThreadLocal<Snapshot> FOR_RECORD = new ThreadLocal<>();
        private static final ThreadLocal<Integer> COMPATIBILITY_RETRIES = new ThreadLocal<>();

        static void set(long chars, Long tokens) {
            set(chars, tokens, null, null);
        }

        static void set(long chars, Long tokens, Long cachedPromptTokens, Long cacheCreationTokens) {
            HOLDER.set(new Snapshot(chars, tokens, cachedPromptTokens, cacheCreationTokens));
        }

        /**
         * 取走并清空：每次调用结束后必须调，避免线程复用把上一章的数据带给下一章。
         * 同时留在 FOR_RECORD，让随后的 recordUsage 能把这两个数写进账本
         */
        static Snapshot take() {
            Snapshot snapshot = HOLDER.get();
            HOLDER.remove();
            FOR_RECORD.set(snapshot);
            return snapshot;
        }

        /** 记账用：只读不清（一次调用可能记多次账：成功/失败/降级） */
        static Snapshot currentForRecord() {
            return FOR_RECORD.get();
        }

        /** 主调用/兜底各自计数；协商重试既不新开用量行，也不增加 token 预算。 */
        static void beginCandidate() {
            clearAll();
            COMPATIBILITY_RETRIES.set(0);
        }

        static void recordCompatibilityRetry() {
            Integer count = COMPATIBILITY_RETRIES.get();
            if (count != null) {
                COMPATIBILITY_RETRIES.set(count + 1);
            }
        }

        static int compatibilityHttpRetries() {
            Integer count = COMPATIBILITY_RETRIES.get();
            return count == null ? 0 : count;
        }

        /** 整个调用（含降级链）结束时清理，避免跨调用泄漏 */
        static void clearAll() {
            HOLDER.remove();
            FOR_RECORD.remove();
            COMPATIBILITY_RETRIES.remove();
        }
    }

    /** 可重复读取的响应包装：body 已在内存，Spring AI 仍可正常解析 */
    private static final class BufferedClientHttpResponse implements ClientHttpResponse {
        private final ClientHttpResponse delegate;
        private final byte[] body;

        BufferedClientHttpResponse(ClientHttpResponse delegate, byte[] body) {
            this.delegate = delegate;
            this.body = body;
        }

        @Override
        public org.springframework.http.HttpStatusCode getStatusCode() throws java.io.IOException {
            return delegate.getStatusCode();
        }

        @Override
        public String getStatusText() throws java.io.IOException {
            return delegate.getStatusText();
        }

        @Override
        public void close() {
            delegate.close();
        }

        @Override
        public java.io.InputStream getBody() {
            return new java.io.ByteArrayInputStream(body);
        }

        @Override
        public org.springframework.http.HttpHeaders getHeaders() {
            return delegate.getHeaders();
        }
    }

    static byte[] injectAnthropicCacheControl(byte[] body) throws IOException {
        if (body == null || body.length == 0) {
            return body;
        }
        var root = JSON.readTree(body);
        if (root == null || !root.isObject()) {
            return body;
        }
        var systemNode = root.get("system");
        if (systemNode == null || systemNode.isNull()) {
            return body;
        }
        ObjectNode rootObj = (ObjectNode) root;
        if (systemNode.isTextual()) {
            String text = systemNode.asText();
            if (text.length() < ANTHROPIC_CACHE_MIN_SYSTEM_CHARS) {
                return body;
            }
            var arr = JSON.createArrayNode();
            ObjectNode block = arr.addObject();
            block.put("type", "text");
            block.put("text", text);
            block.putObject("cache_control").put("type", "ephemeral");
            rootObj.set("system", arr);
            return JSON.writeValueAsBytes(rootObj);
        }
        if (systemNode.isArray() && !systemNode.isEmpty()) {
            int totalChars = 0;
            for (var elem : systemNode) {
                if (elem != null && elem.isObject()) {
                    totalChars += elem.path("text").asText("").length();
                }
            }
            var last = systemNode.get(systemNode.size() - 1);
            if (totalChars >= ANTHROPIC_CACHE_MIN_SYSTEM_CHARS && last instanceof ObjectNode lastObj
                    && !lastObj.has("cache_control")) {
                lastObj.putObject("cache_control").put("type", "ephemeral");
                return JSON.writeValueAsBytes(rootObj);
            }
        }
        return body;
    }

    private RestClient.Builder anthropicRestClientBuilder(ClientHttpRequestFactory requestFactory) {
        ClientHttpRequestInterceptor interceptor = (request, body, execution) -> {
            String path = request.getURI() == null ? null : request.getURI().getPath();
            boolean isMessages = path != null && path.endsWith("/messages");
            byte[] payload = body;
            if (isMessages && body != null && body.length > 0) {
                try {
                    payload = injectAnthropicCacheControl(body);
                } catch (Exception e) {
                    log.debug("Anthropic cache_control 注入跳过（不影响调用）：{}", e.getMessage());
                }
            }
            ClientHttpResponse response = execution.execute(request, payload);
            if (!isMessages) {
                return response;
            }
            return bufferAndExtractReasoning(response, true);
        };
        return RestClient.builder().requestFactory(requestFactory).requestInterceptor(interceptor);
    }

    /** LlmCall 中非空字段作为每调用级覆盖；按协议选择 options 载体 */
    static ChatOptions callOptions(StoryVO.Module effective, StoryVO.Module.ChatModel selected, LlmCall call) {
        StoryVO.Module.AiApi resolvedApi = effectiveApi(effective, selected);
        LlmProtocol protocol = LlmProtocol.parse(resolvedApi == null ? null : resolvedApi.getProtocol());
        if (protocol == LlmProtocol.ANTHROPIC) {
            return anthropicCallOptions(selected, call);
        }
        // openai 与 responses 共用 OpenAiChatOptions 载体（responses 客户端按 ChatOptions 接口读取）
        OpenAiChatOptions.Builder builder = OpenAiChatOptions.builder();
        if (protocol == LlmProtocol.OPENAI && !Boolean.FALSE.equals(call == null ? null : call.getJsonMode())) {
            builder.responseFormat(ResponseFormat.builder().type(ResponseFormat.Type.JSON_OBJECT).build());
        }
        if (call != null && call.getMaxTokens() != null) {
            builder.maxTokens(call.getMaxTokens());
        }
        if (call != null && call.getTemperature() != null) {
            builder.temperature(call.getTemperature());
        }
        return builder.build();
    }

    /**
     * Anthropic 的每调用级 options：思考与温度必须按本次生效的上限整体裁决，
     * 不能拆开覆盖——Spring AI 合并规则是"runtime 非空字段压过 defaultOptions"，
     * 任何只覆盖一半的组合都可能拼出 API 拒绝的请求：
     *
     *   · thinking budget ≥1024 且必须 < max_tokens：budget 取本次生效上限的一半，
     *       上限不足 2048 的调用（选择器/摘要）直接不开思考；
     *   · 思考开启时 temperature 只允许 1.0：显式写 1.0 压过配置温度，
     *       否则 defaultOptions 里的温度（若固化）与思考组合必 400；
     *   · maxTokens 每次都带：Messages API 必填，且 budget 依赖它保持一致。
     *
     */
    static AnthropicChatOptions anthropicCallOptions(StoryVO.Module.ChatModel selected, LlmCall call) {
        int effectiveMax = call != null && call.getMaxTokens() != null ? call.getMaxTokens()
                : selected.getMaxTokens() != null ? selected.getMaxTokens().intValue() : ANTHROPIC_DEFAULT_MAX_TOKENS;
        AnthropicChatOptions.Builder builder = AnthropicChatOptions.builder()
                .maxTokens(effectiveMax);
        boolean thinkingWanted = Boolean.TRUE.equals(selected.getEnableThinking());
        if (thinkingWanted && effectiveMax >= 2048) {
            builder.thinking(new AnthropicApi.ChatCompletionRequest.ThinkingConfig(
                    AnthropicApi.ThinkingType.ENABLED, Math.max(1024, effectiveMax / 2)));
            // 思考态唯一允许的温度值：显式 1.0 压过调用级/配置级温度（0.x + thinking 会被 400）
            builder.temperature(1.0);
        } else {
            Double temperature = call != null && call.getTemperature() != null
                    ? call.getTemperature() : selected.getTemperature();
            if (temperature != null) {
                builder.temperature(temperature);
            }
        }
        return builder.build();
    }

    private void recordUsage(StoryVO.Module module, StoryVO.Module.ChatModel selected, LlmCall call,
                             String content, long durationMs, Usage usage, Exception error) {
        Long promptTokens = usage == null || usage.getPromptTokens() == null
                ? null : Long.valueOf(usage.getPromptTokens());
        Long completionTokens = usage == null || usage.getCompletionTokens() == null
                ? null : Long.valueOf(usage.getCompletionTokens());
        Long totalTokens = usage == null || usage.getTotalTokens() == null
                ? null : Long.valueOf(usage.getTotalTokens());
        recordUsageValues(selected, call, content, durationMs,
                promptTokens, completionTokens, totalTokens, error);
    }

    private void recordUsageValues(StoryVO.Module.ChatModel selected, LlmCall call,
                                   String content, long durationMs, Long promptTokens,
                                   Long completionTokens, Long totalTokens, Exception error) {
        try {
            String jobId = MDC.get("trace-id");
            // 即使日志无法落盘，已消费的 token 仍要计入作业预算。
            if (budgetFuse != null) {
                budgetFuse.record(jobId, totalTokens);
            }
            ObjectNode line = JSON.createObjectNode();
            line.put("ts", Instant.now().toString());
            if (call != null) {
                line.put("label", call.getLabel());
            }
            if (jobId != null) {
                line.put("jobId", jobId);
            }
            line.put("model", selected != null ? selected.getModel() : null);
            line.put("promptChars", call == null ? 0
                    : StringUtils.length(call.getSystemPrompt()) + StringUtils.length(call.getUserPrompt()));
            line.put("responseChars", content == null ? 0 : content.length());
            line.put("durationMs", durationMs);
            line.put("success", error == null);
            int compatibilityRetries = ReasoningCapture.compatibilityHttpRetries();
            if (compatibilityRetries > 0) {
                // 仅 Chat Completions 精确拒参后的额外 HTTP 尝试，不是另一次 token 消费。
                line.put("compatibilityHttpRetries", compatibilityRetries);
            }
            if (totalTokens != null) {
                line.put("promptTokens", promptTokens);
                line.put("completionTokens", completionTokens);
                line.put("totalTokens", totalTokens);
            }
            // 思考用量（供应商上报时才有）：量化日志据此显示"思考占比"，
            // 也是判据④（思考 token 占预算 ≥80%）的事后证据。
            // 由 complete() 在本次调用开始时写入线程级暂存，记账后随调用结束清除
            ReasoningCapture.Snapshot reasoning = ReasoningCapture.currentForRecord();
            if (reasoning != null) {
                if (reasoning.chars() > 0) {
                    line.put("reasoningChars", reasoning.chars());
                }
                if (reasoning.tokens() != null) {
                    line.put("reasoningTokens", reasoning.tokens());
                }
                if (reasoning.cachedPromptTokens() != null) {
                    line.put("cachedPromptTokens", reasoning.cachedPromptTokens());
                }
                if (reasoning.cacheCreationTokens() != null && reasoning.cacheCreationTokens() > 0) {
                    line.put("cacheCreationTokens", reasoning.cacheCreationTokens());
                }
            }
            if (error != null) {
                String message = error.getClass().getSimpleName() + ": " + error.getMessage();
                line.put("error", StringUtils.abbreviate(message, 500));
            }
            synchronized (USAGE_LOCK) {
                Files.createDirectories(USAGE_LOG_PATH.getParent());
                Files.writeString(USAGE_LOG_PATH, line + System.lineSeparator(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        } catch (Exception e) {
            log.warn("usage 记账失败（不影响生成）：{}", e.getMessage());
        }
    }

}
