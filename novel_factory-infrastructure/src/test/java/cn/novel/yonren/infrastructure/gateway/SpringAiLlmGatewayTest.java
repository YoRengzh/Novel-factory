package cn.novel.yonren.infrastructure.gateway;

import cn.novel.yonren.api.dto.LlmConfigSaveRequestDTO;
import cn.novel.yonren.domain.novel.adapter.llm.ChatGptGateway;
import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.LlmRuntimeConfig;
import cn.novel.yonren.domain.novel.service.job.GenerationJob;
import cn.novel.yonren.domain.novel.service.job.JobRegistry;
import cn.novel.yonren.domain.novel.service.job.LlmBudgetFuse;
import cn.novel.yonren.types.enums.ModelScene;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * LLM 网关测试：模型客户端缓存键必须区分 buildChatModel 固化的全部参数——* temperature 曾不在键内，同 model+maxTokens 不同温度的场景复用同一客户端，
 * 先构建者的温度对后者生效（summary 0.2 vs chapter-content 0.5 碰撞）
 */
class SpringAiLlmGatewayTest {

    @Test
    void complete_routesChatGptModeToResponsesGateway() {
        LlmRuntimeConfig runtime = mock(LlmRuntimeConfig.class);
        LlmBudgetFuse budget = mock(LlmBudgetFuse.class);
        ChatGptGateway chatGpt = mock(ChatGptGateway.class);
        StoryVO.Module module = new StoryVO.Module();
        module.setAiApi(api());
        StoryVO.Module.ChatModel model = chatModel("gpt-6.1-sol", 16384L, 0.2);
        module.setChatModel(model);
        var content = new StoryVO.Module.ChatModel();
        content.setReadTimeoutSeconds(1);
        module.setSceneModels(Map.of(ModelScene.CHAPTER_CONTENT.getConfigKey(), content));
        LlmCall call = LlmCall.builder().scene(ModelScene.CHAPTER_CONTENT)
                .systemPrompt("system").userPrompt("user").build();
        when(runtime.usesChatGptAuth()).thenReturn(true);
        when(runtime.applyApi(module)).thenReturn(module);
        // 全局兜底重构后，网关在解析主模型前会先应用一次 applyFallback；
        // mock 默认返回 null 会把 module 变成空设置（生产实现无覆盖时原样返回）
        when(runtime.applyFallback(any())).thenAnswer(inv -> inv.getArgument(0));
        when(runtime.applyModel(ModelScene.CHAPTER_CONTENT, model)).thenReturn(model);
        when(chatGpt.complete("gpt-6.1-sol", "system", "user", false))
                .thenReturn(new ChatGptGateway.Completion("{\"ok\":true}", 10, 5, 15));
        SpringAiLlmGateway gateway = new SpringAiLlmGateway(1, 20, 600, runtime, budget, chatGpt);

        assertEquals("{\"ok\":true}", gateway.complete(module, call));
        verify(chatGpt).complete("gpt-6.1-sol", "system", "user", false);
        verify(runtime, org.mockito.Mockito.never()).resolveSceneReadTimeoutSeconds(any(), any());
    }

    @Test
    void complete_routesChatGptModeToThreeArgWhenEnableThinkingUnset() {
        LlmRuntimeConfig runtime = mock(LlmRuntimeConfig.class);
        LlmBudgetFuse budget = mock(LlmBudgetFuse.class);
        ChatGptGateway chatGpt = mock(ChatGptGateway.class);
        StoryVO.Module module = new StoryVO.Module();
        module.setAiApi(api());
        StoryVO.Module.ChatModel model = chatModel("gpt-6.1-sol", 16384L, 0.2);
        model.setEnableThinking(null);
        module.setChatModel(model);
        LlmCall call = LlmCall.builder().systemPrompt("system").userPrompt("user").build();
        when(runtime.usesChatGptAuth()).thenReturn(true);
        when(runtime.applyApi(module)).thenReturn(module);
        when(runtime.applyFallback(any())).thenAnswer(inv -> inv.getArgument(0));
        when(runtime.applyModel(null, model)).thenReturn(model);
        when(chatGpt.complete("gpt-6.1-sol", "system", "user"))
                .thenReturn(new ChatGptGateway.Completion("{\"ok\":true}", 10, 5, 15));
        SpringAiLlmGateway gateway = new SpringAiLlmGateway(1, 20, 600, runtime, budget, chatGpt);

        assertEquals("{\"ok\":true}", gateway.complete(module, call));
        verify(chatGpt).complete("gpt-6.1-sol", "system", "user");
    }

    @Test
    void dedicatedSceneFailsClosedForLegacyGatewayMissingRouteUnifiedModelAndOAuth(@TempDir Path tmp) {
        var runtime = new LlmRuntimeConfig(tmp.resolve("override.json"));
        var oauth = mock(ChatGptGateway.class);
        var gateway = new SpringAiLlmGateway(1, 1, 1, runtime, mock(LlmBudgetFuse.class), oauth);
        var module = adjudicateModule("http://127.0.0.1:1/v1");
        var call = adjudicateCall();
        LlmGateway legacyGateway = (ignoredModule, ignoredCall) -> "";
        assertFalse(legacyGateway.supportsDedicatedScene(module, call.getScene()));
        assertTrue(gateway.supportsDedicatedScene(module, call.getScene()));
        assertFalse(gateway.supportsDedicatedScene(module, ModelScene.CHAPTER_SUMMARY));

        var configuredScenes = module.getSceneModels();
        module.setSceneModels(Map.of("summary", chatModel("summary-only", 4096L, 0.1)));
        assertFalse(gateway.supportsDedicatedScene(module, call.getScene()));
        assertThrows(IllegalStateException.class, () -> gateway.complete(module, call));

        module.setSceneModels(configuredScenes);
        module.setUnifiedModelEnabled(true);
        assertFalse(gateway.supportsDedicatedScene(module, call.getScene()));
        assertThrows(IllegalStateException.class, () -> gateway.complete(module, call));

        module.setUnifiedModelEnabled(false);
        var overlay = new LlmConfigSaveRequestDTO();
        overlay.setAuthMode(LlmRuntimeConfig.AUTH_CHATGPT);
        runtime.save(overlay);
        assertFalse(gateway.supportsDedicatedScene(module, call.getScene()));
        assertThrows(IllegalStateException.class, () -> gateway.complete(module, call));
        org.mockito.Mockito.verifyNoInteractions(oauth);
    }

    @Test
    void dedicatedSceneUsesItsOwnEndpointCredentialsAndOutputBudget(@TempDir Path tmp) throws Exception {
        var input = new AtomicReference<JsonNode>();
        var endpoint = new AtomicReference<String>();
        var authorization = new AtomicReference<String>();
        var hits = new AtomicInteger();
        var mapper = new ObjectMapper();
        var server = localChatServer(exchange -> {
            hits.incrementAndGet();
            endpoint.set(exchange.getRequestURI().getPath());
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            input.set(mapper.readTree(exchange.getRequestBody()));
            reply(exchange, 200, ADJUDICATE_RESPONSE);
        });
        try {
            var module = adjudicateModule(localBase(server) + "/common/v1");
            var call = adjudicateCall();
            var model = module.getSceneModels().get(call.getScene().getConfigKey());
            model.setBaseUrl(localBase(server) + "/dedicated/v1");
            model.setApiKey("dedicated-test-key");
            var runtime = new LlmRuntimeConfig(tmp.resolve("override.json"));
            var gateway = new SpringAiLlmGateway(1, 2, 5, runtime, mock(LlmBudgetFuse.class));

            assertTrue(gateway.supportsDedicatedScene(module, call.getScene()));
            assertEquals("{\"ok\":true}", gateway.complete(module, call));
            assertEquals("/dedicated/v1/chat/completions", endpoint.get());
            assertEquals("Bearer dedicated-test-key", authorization.get());
            assertEquals("adjudicator", input.get().path("model").asText());
            assertEquals(4096, input.get().path("max_tokens").asInt());
            assertEquals(1, hits.get());

            call.setMaxTokens(4097);
            assertThrows(IllegalArgumentException.class, () -> gateway.complete(module, call));
            assertEquals(1, hits.get(), "单次调用不能突破该场景的输出预算");
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 503})
    void dedicatedSceneDoesNotRetryOrFallBackAfterProviderRefusal(int status, @TempDir Path tmp) throws Exception {
        var hits = new AtomicInteger();
        var server = localChatServer(exchange -> {
            hits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            reply(exchange, status, status == 400 ? UNSUPPORTED_ENABLE_THINKING : "{\"error\":\"unavailable\"}");
        });
        try {
            var module = adjudicateModule(localBase(server) + "/v1");
            var gateway = new SpringAiLlmGateway(3, 2, 5,
                    new LlmRuntimeConfig(tmp.resolve("override.json")), mock(LlmBudgetFuse.class));
            assertTrue(gateway.supportsDedicatedScene(module, ModelScene.FORESHADOW_ADJUDICATE));
            assertThrows(RuntimeException.class, () -> gateway.complete(module, adjudicateCall()));
            assertEquals(1, hits.get(), "不做参数重试、传输重试或全局降级");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void dedicatedTimeoutAppliesToResponseBodyWithoutReusingTheGeneralClient(@TempDir Path tmp) throws Exception {
        var hits = new AtomicInteger();
        var releaseBody = new CountDownLatch(1);
        byte[] body = ADJUDICATE_RESPONSE.getBytes(StandardCharsets.UTF_8);
        var server = localChatServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (hits.incrementAndGet() == 1) {
                reply(exchange, 200, ADJUDICATE_RESPONSE);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body, 0, 1);
            exchange.getResponseBody().flush();
            try {
                releaseBody.await(8, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            var module = adjudicateModule(localBase(server) + "/v1");
            module.setChatModel(module.getSceneModels().get(ModelScene.FORESHADOW_ADJUDICATE.getConfigKey()));
            var gateway = new SpringAiLlmGateway(3, 2, 10, false,
                    new LlmRuntimeConfig(tmp.resolve("override.json")), mock(LlmBudgetFuse.class),
                    mock(ChatGptGateway.class), new JobRegistry(), 1);
            var summary = LlmCall.builder().scene(ModelScene.CHAPTER_SUMMARY).userPrompt("summary").build();
            assertEquals("{\"ok\":true}", gateway.complete(module, summary));

            var failure = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> assertThrows(RuntimeException.class, () -> gateway.complete(module, adjudicateCall())));
            assertFalse(failure instanceof CancellationException, "供应商超时不是作业取消信号");
            assertEquals(2, hits.get());
        } finally {
            releaseBody.countDown();
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void chapterReadTimeoutIsolatedFromTheSharedClientAndAlsoAppliesToFallback(boolean fallback, @TempDir Path tmp)
            throws Exception {
        var hits = new AtomicInteger();
        var releaseBody = new CountDownLatch(1);
        byte[] body = ADJUDICATE_RESPONSE.getBytes(StandardCharsets.UTF_8);
        int slowHit = fallback ? 3 : 2;
        var server = localChatServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            int hit = hits.incrementAndGet();
            if (fallback && hit == 2) {
                reply(exchange, 200, ADJUDICATE_RESPONSE.replace("{\\\"ok\\\":true}", ""));
            } else if (hit == slowHit) {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body, 0, 1);
                exchange.getResponseBody().flush();
                try {
                    releaseBody.await(8, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else {
                reply(exchange, 200, ADJUDICATE_RESPONSE);
            }
        });
        try {
            var module = adjudicateModule(localBase(server) + "/v1");
            var shared = chatModel("shared", 8192L, 0.1);
            module.setChatModel(shared);
            module.setFallbackModel(fallback ? shared : null);
            var chapter = new StoryVO.Module.ChatModel();
            chapter.setModel(fallback ? "primary" : null);
            chapter.setReadTimeoutSeconds(1);
            module.setSceneModels(Map.of(ModelScene.CHAPTER_CONTENT.getConfigKey(), chapter));
            var gateway = new SpringAiLlmGateway(1, 2, 10,
                    new LlmRuntimeConfig(tmp.resolve("override.json")), mock(LlmBudgetFuse.class));
            var summary = LlmCall.builder().scene(ModelScene.CHAPTER_SUMMARY).userPrompt("summary").build();
            var content = LlmCall.builder().scene(ModelScene.CHAPTER_CONTENT).userPrompt("chapter").build();
            assertEquals("{\"ok\":true}", gateway.complete(module, summary)); // 预热同模型的默认读超时客户端

            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> assertThrows(RuntimeException.class, () -> gateway.complete(module, content)));
            assertEquals(slowHit, hits.get());
        } finally {
            releaseBody.countDown();
            server.stop(0);
        }
    }

    @Test
    void lowCreativityObservationRequiresJobContextAndBreaksOnFailedResponse(@TempDir Path tmp) {
        JobRegistry registry = mock(JobRegistry.class);
        GenerationJob job = mock(GenerationJob.class);
        when(registry.get("job-observation")).thenReturn(job);
        var module = new StoryVO.Module();
        module.setAiApi(api());
        module.setChatModel(chatModel("fixture", 4096L, 0.1));
        var gateway = new SpringAiLlmGateway(1, 2, 10, false, new LlmRuntimeConfig(tmp.resolve("override.json")),
                mock(LlmBudgetFuse.class), mock(ChatGptGateway.class), registry) {
            @Override
            org.springframework.ai.chat.model.ChatResponse callOnce(
                    StoryVO.Module effective, StoryVO.Module.ChatModel selected, LlmCall call) {
                if ("failure".equals(call.getUserPrompt())) {
                    throw new IllegalStateException("simulated provider failure");
                }
                ReasoningCapture.set(0, 160L);
                var metadata = org.springframework.ai.chat.metadata.ChatResponseMetadata.builder()
                        .usage(new org.springframework.ai.chat.metadata.DefaultUsage(64, 256, 320)).build();
                return new org.springframework.ai.chat.model.ChatResponse(List.of(
                        new org.springframework.ai.chat.model.Generation(
                                new org.springframework.ai.chat.messages.AssistantMessage("{\"ok\":true}"))), metadata);
            }
        };
        String traceKey = "trace-id";
        org.slf4j.MDC.put(traceKey, "job-observation");
        try {
            for (ModelScene scene : List.of(ModelScene.CHAPTER_SUMMARY, ModelScene.CHAPTER_AUDIT,
                    ModelScene.STAGE_EXIT_REVIEW, ModelScene.CHAPTER_PLAN, ModelScene.STAGE_BLUEPRINT,
                    ModelScene.CHAPTER_CONTENT)) {
                assertEquals("{\"ok\":true}", gateway.complete(module,
                        LlmCall.builder().scene(scene).userPrompt("ok").build()));
            }
            assertThrows(IllegalStateException.class, () -> gateway.complete(module,
                    LlmCall.builder().scene(ModelScene.CHAPTER_AUDIT).userPrompt("failure").build()));
        } finally {
            org.slf4j.MDC.remove(traceKey);
        }
        assertEquals("{\"ok\":true}", gateway.complete(module,
                LlmCall.builder().scene(ModelScene.CHAPTER_SUMMARY).userPrompt("no job").build()));

        var route = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(job, org.mockito.Mockito.times(5)).observeDisabledThinking(route.capture(),
                org.mockito.ArgumentMatchers.eq(false), org.mockito.ArgumentMatchers.eq(160L),
                org.mockito.ArgumentMatchers.eq(256L));
        assertNotNull(route.getValue());
        assertEquals(1, route.getAllValues().stream().distinct().count());
        verify(job).observeDisabledThinking(null, null, null, null);
    }

    @Test
    void compatibilityHttpRetriesDoNotCreateAdditionalBudgetEntries(@TempDir Path tmp) throws Exception {
        var hits = new AtomicInteger();
        var server = localChatServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            switch (hits.incrementAndGet()) {
                case 1 -> reply(exchange, 422, """
                        {"detail":[{"type":"extra_forbidden","loc":["body","reasoning_effort"],
                                    "msg":"Extra inputs are not permitted"}]}
                        """);
                case 2 -> reply(exchange, 400, UNSUPPORTED_ENABLE_THINKING);
                default -> reply(exchange, 200, ADJUDICATE_RESPONSE);
            }
        });
        try {
            var module = adjudicateModule(localBase(server) + "/v1");
            module.setFallbackModel(null);
            var budget = mock(LlmBudgetFuse.class);
            var gateway = new SpringAiLlmGateway(1, 2, 10,
                    new LlmRuntimeConfig(tmp.resolve("override.json")), budget) {
                @Override
                org.springframework.ai.chat.model.ChatResponse callOnce(
                        StoryVO.Module effective, StoryVO.Module.ChatModel selected, LlmCall call) {
                    var response = super.callOnce(effective, selected, call);
                    assertEquals(2, ReasoningCapture.compatibilityHttpRetries());
                    return response;
                }
            };
            assertEquals("{\"ok\":true}", gateway.complete(module,
                    LlmCall.builder().scene(ModelScene.CHAPTER_SUMMARY).userPrompt("summary").build()));
            assertEquals(3, hits.get());
            verify(budget).record(null, 9L);
            org.mockito.Mockito.verifyNoMoreInteractions(budget);
            assertEquals(0, SpringAiLlmGateway.ReasoningCapture.compatibilityHttpRetries(), "作业线程不能残留上次协商次数");
        } finally {
            server.stop(0);
        }
    }

    private static final String ADJUDICATE_RESPONSE = """
            {"id":"local","object":"chat.completion","model":"adjudicator",
             "choices":[{"index":0,"message":{"role":"assistant","content":"{\\"ok\\":true}"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":5,"completion_tokens":4,"total_tokens":9}}
            """;

    private StoryVO.Module adjudicateModule(String baseUrl) {
        var module = new StoryVO.Module();
        var shared = new StoryVO.Module.AiApi();
        shared.setBaseUrl(baseUrl);
        shared.setApiKey("shared-test-key");
        module.setAiApi(shared);
        module.setChatModel(chatModel("general", 8192L, 0.1));
        module.setFallbackModel(chatModel("fallback", 8192L, 0.1));
        module.setSceneModels(Map.of(ModelScene.FORESHADOW_ADJUDICATE.getConfigKey(),
                chatModel("adjudicator", 4096L, 0.1)));
        module.setUnifiedModelEnabled(false);
        return module;
    }

    private static LlmCall adjudicateCall() {
        return LlmCall.builder().scene(ModelScene.FORESHADOW_ADJUDICATE)
                .userPrompt("adjudicate as JSON").label("foreshadow-adjudicate-test").build();
    }

    private static HttpServer localChatServer(HttpHandler handler) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                handler.handle(exchange);
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    private static String localBase(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void reply(HttpExchange exchange, int status, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @Test
    void cacheKeyDistinguishesAllBuildParameters() {
        StoryVO.Module.AiApi api = api();

        StoryVO.Module.ChatModel summary = chatModel("qwen3.8-flash", 16384L, 0.2);
        StoryVO.Module.ChatModel content = chatModel("qwen3.8-flash", 16384L, 0.5);
        StoryVO.Module.ChatModel sameAsSummary = chatModel("qwen3.8-flash", 16384L, 0.2);

        // 同 model+maxTokens 不同温度：必须视为不同客户端
        assertNotEquals(SpringAiLlmGateway.chatModelCacheKey(api, summary),
                SpringAiLlmGateway.chatModelCacheKey(api, content));
        // 完全一致的参数：复用同一缓存客户端
        assertEquals(SpringAiLlmGateway.chatModelCacheKey(api, summary),
                SpringAiLlmGateway.chatModelCacheKey(api, sameAsSummary));
        // 模型名/输出上限不同：区分
        assertNotEquals(SpringAiLlmGateway.chatModelCacheKey(api, summary),
                SpringAiLlmGateway.chatModelCacheKey(api, chatModel("deepseek-v4-pro", 16384L, 0.2)));
        assertNotEquals(SpringAiLlmGateway.chatModelCacheKey(api, summary),
                SpringAiLlmGateway.chatModelCacheKey(api, chatModel("qwen3.8-flash", 2048L, 0.2)));

        // ZDR 会改变请求头行为，必须区分缓存客户端，避免开关切换后复用旧拦截器
        StoryVO.Module.AiApi zdrApi = api();
        zdrApi.setZeroDataRetention(true);
        assertNotEquals(SpringAiLlmGateway.chatModelCacheKey(api, summary),
                SpringAiLlmGateway.chatModelCacheKey(zdrApi, summary));

        // 协议决定走哪套传输实现（Chat Completions / Messages / Responses），
        // 同地址同模型不同协议必须是不同客户端——否则切协议后仍复用旧协议实例
        StoryVO.Module.AiApi anthropicApi = api();
        anthropicApi.setProtocol("anthropic");
        assertNotEquals(SpringAiLlmGateway.chatModelCacheKey(api, summary),
                SpringAiLlmGateway.chatModelCacheKey(anthropicApi, summary));
        StoryVO.Module.AiApi customPath = api();
        customPath.setCompletionsPath("/custom/chat/completions");
        assertNotEquals(SpringAiLlmGateway.chatModelCacheKey(api, summary),
                SpringAiLlmGateway.chatModelCacheKey(customPath, summary));
    }

    @Test
    void looksTruncatedJson_rejectsRealAccidentShapes() {
        // JSON 在字符串内部截断，尾字符启发式不足以判断，必须真解析。
        assertTrue(SpringAiLlmGateway.looksTruncatedJson(
                "{\"chapters\":[{\"chapterNo\":1,\"goal\":\"…李默辩解：「我"));
        // 围栏包裹的截断（responseFormat 不守约的常见形态）
        assertTrue(SpringAiLlmGateway.looksTruncatedJson(
                "```json\n{\"chapters\":[{\"goal\":\"未闭合"));
        // 反例保护：撞上限但 JSON 完整（26524 token/4296 字符的合法计划）必须放行
        assertFalse(SpringAiLlmGateway.looksTruncatedJson(
                "{\"chapters\":[{\"chapterNo\":1,\"goal\":\"完整的一章计划\"}]}"));
        assertFalse(SpringAiLlmGateway.looksTruncatedJson(
                "```json\n{\"ok\":true}\n```"));
    }

    @Test
    void filterBurned_removesBurnedStations_allBurnedFailsFastOrFailSoft() {
        // 已烧穿模型必须从本作业内后续调用的降级链中滤掉。
        // 全链烧穿时 fail 模式快速失败（不重烧）、skip 模式回退原链走既有 fail-soft 出口
        JobRegistry registry = new JobRegistry();
        SpringAiLlmGateway skipGateway = new SpringAiLlmGateway(1, 20, 600, false,
                new LlmRuntimeConfig(), mock(LlmBudgetFuse.class),
                mock(ChatGptGateway.class), registry);
        GenerationJob job = new GenerationJob("job-burn");
        registry.register(job);
        job.recordBurnedModel("chapter-plan", "glm-5.3");

        List<StoryVO.Module.ChatModel> chain = List.of(
                chatModel("glm-5.3", 16384L, 0.7), chatModel("deepseek-v4-pro", 16384L, 0.7));
        List<StoryVO.Module.ChatModel> live = skipGateway.filterBurned(chain, job, "chapter-plan");
        assertEquals(1, live.size(), "烧穿站必须被滤掉");
        assertEquals("deepseek-v4-pro", live.get(0).getModel());

        // 全链烧穿：skip 模式回退原链（长度不变，由链上模型自己再失败一次走既有出口）
        job.recordBurnedModel("chapter-plan", "deepseek-v4-pro");
        List<StoryVO.Module.ChatModel> fellBack = skipGateway.filterBurned(chain, job, "chapter-plan");
        assertEquals(2, fellBack.size(), "skip 模式全链烧穿回退原链");

        // fail 模式全链烧穿：直接快速失败，黑名单内的模型不再重烧
        SpringAiLlmGateway failGateway = new SpringAiLlmGateway(1, 20, 600, true,
                new LlmRuntimeConfig(), mock(LlmBudgetFuse.class),
                mock(ChatGptGateway.class), registry);
        SpringAiLlmGateway.BudgetBurnException e = assertThrows(
                SpringAiLlmGateway.BudgetBurnException.class,
                () -> failGateway.filterBurned(chain, job, "chapter-plan"));
        assertTrue(e.getMessage().contains("chapter-plan"), "必须指明烧穿场景");
        assertTrue(e.getMessage().contains("deepseek-v4-pro"), "必须点名烧穿模型");

        // 无作业语境（离线工具）：原链透传，不启用黑名单
        assertEquals(2, skipGateway.filterBurned(chain, null, "chapter-plan").size());
    }

    @Test
    void budgetBurnException_carriesAttributionEvidence() {
        // fail 模式的终止异常必须自带归因证据：场景/模型/用量/处置指引，
        // 作业层 fail-fast 后用户看错误消息就能定位该改哪个场景的模型
        SpringAiLlmGateway.BudgetBurnException e = new SpringAiLlmGateway.BudgetBurnException(
                cn.novel.yonren.types.enums.ModelScene.CHAPTER_PLAN, "glm-5.3", 32000, 16384L, 0);
        assertTrue(e.getMessage().contains("on-budget-burn=fail"));
        assertTrue(e.getMessage().contains("scene=CHAPTER_PLAN"));
        assertTrue(e.getMessage().contains("glm-5.3"));
        assertTrue(e.getMessage().contains("32000/16384"));
        assertTrue(e.getMessage().contains("resume"), "必须提示已落盘章节可续写");
    }

    @Test
    void isBudgetBurned_keepsCompleteStopResponseEvenWhenReasoningDominates() {
        var dominantReasoning = new SpringAiLlmGateway.ReasoningCapture.Snapshot(12000L, 16271L, 0L, 0L);
        String completeJson = "{\"results\":[{\"met\":true}]}";

        assertTrue(SpringAiLlmGateway.isReasoningDominant(dominantReasoning, 16384L));
        assertFalse(SpringAiLlmGateway.isBudgetBurned(
                completeJson, 16880L, 16384L, dominantReasoning, "STOP", true),
                "STOP 且 JSON 完整时不得误判烧穿");
        assertFalse(SpringAiLlmGateway.isBudgetBurned(
                completeJson, 16880L, 16384L, dominantReasoning, "end_turn", true),
                "Anthropic END_TURN 且 JSON 完整时不得误判烧穿");
        assertTrue(SpringAiLlmGateway.isBudgetBurned(
                completeJson, 16880L, 16384L, dominantReasoning, "LENGTH", true),
                "LENGTH 非正常结束时即使占比高仍判烧穿");
        assertTrue(SpringAiLlmGateway.isBudgetBurned(
                "{\"results\":[{\"met\":", 16880L, 16384L, dominantReasoning, "STOP", true),
                "STOP 但 JSON 截断时仍判烧穿");
        assertFalse(SpringAiLlmGateway.isBudgetBurned(
                "天色渐晚，他收好票据走出铺子。", 15000L, 16384L, dominantReasoning, "STOP", false),
                "纯文本场景 STOP 且正文完整时不得因 looksTruncatedJson 误判烧穿");
        assertTrue(SpringAiLlmGateway.isBudgetBurned(
                "天色渐晚，他刚跨出门槛……", 15000L, 16384L, dominantReasoning, "LENGTH", false),
                "纯文本场景撞上限并 LENGTH 截断时应判烧穿");
    }

    // ===== Anthropic 每调用级 options：思考/温度按本次生效上限整体裁决 =====
    // 回归锚点：runtime options 合并规则是"非空字段压过 default"，思考若固化在默认里，
    // 小参数调用会拼出 max_tokens < budget_tokens 的非法组合被 400（见 anthropicCallOptions 注释）

    @Test
    void anthropicCallOptions_thinkingBudgetFollowsEffectiveMax() {
        StoryVO.Module.ChatModel thinking = chatModel("claude-4-5-sonnet", 16384L, 0.7);
        thinking.setEnableThinking(true);

        org.springframework.ai.anthropic.AnthropicChatOptions normal =
                SpringAiLlmGateway.anthropicCallOptions(thinking, null);
        assertEquals(16384, normal.getMaxTokens().intValue(), "max_tokens 必填，每次都带");
        assertNotNull(normal.getThinking(), "预算充足时按配置开思考");
        assertEquals(8192, normal.getThinking().budgetTokens().intValue(), "budget=上限一半");
        assertTrue(normal.getThinking().budgetTokens() < normal.getMaxTokens(),
                "不变式：budget 必须 < max_tokens（否则 API 400）");
        assertEquals(1.0, normal.getTemperature(), "思考态唯一允许温度，压过配置的 0.7");
    }

    @Test
    void anthropicCallOptions_smallCallDropsThinkingInsteadOfIllegalBudget() {
        StoryVO.Module.ChatModel thinking = chatModel("claude-4-5-sonnet", 16384L, 0.7);
        thinking.setEnableThinking(true);

        // 选择器类小调用 maxTokens=1024：开思考不可能合法（budget≥1024 需 max>2048）→ 本次不开
        LlmCall small = LlmCall.builder().maxTokens(1024).build();
        org.springframework.ai.anthropic.AnthropicChatOptions options =
                SpringAiLlmGateway.anthropicCallOptions(thinking, small);
        assertEquals(1024, options.getMaxTokens().intValue());
        assertNull(options.getThinking(), "预算不足的调用不开思考，而不是拼非法 budget");
        assertEquals(0.7, options.getTemperature(), "无思考时温度按配置");
    }

    @Test
    void anthropicCallOptions_thinkingBeatsCallLevelTemperature() {
        StoryVO.Module.ChatModel thinking = chatModel("claude-4-5-sonnet", 16384L, null);
        thinking.setEnableThinking(true);

        // 调用级温度 0.3 + 思考开启：0.3 与 thinking 组合必被 400，思考约束优先
        LlmCall temp = LlmCall.builder().maxTokens(4096).temperature(0.3).build();
        org.springframework.ai.anthropic.AnthropicChatOptions options =
                SpringAiLlmGateway.anthropicCallOptions(thinking, temp);
        assertEquals(1.0, options.getTemperature());
        assertNotNull(options.getThinking());
        assertEquals(2048, options.getThinking().budgetTokens().intValue(), "budget 跟随本次上限 4096");
    }

    @Test
    void anthropicCallOptions_plainModelDefaults() {
        // 非思考模型：maxTokens 兜底必填值，温度 调用级 ?? 配置级，无思考
        StoryVO.Module.ChatModel plain = chatModel("claude-4-5-haiku", null, null);
        org.springframework.ai.anthropic.AnthropicChatOptions options =
                SpringAiLlmGateway.anthropicCallOptions(plain, null);
        assertEquals(8192, options.getMaxTokens().intValue(), "配置留空给 Messages API 必填兜底");
        assertNull(options.getThinking());
        assertNull(options.getTemperature());

        LlmCall temp = LlmCall.builder().temperature(0.3).build();
        assertEquals(0.3, SpringAiLlmGateway.anthropicCallOptions(plain, temp).getTemperature().doubleValue());
    }

    // ===== Anthropic 思考块剥离（真机实证：Spring AI 1.0.0 把 thinking 块也包装成 Generation =====
    // 且排在首位，网关 getResult() 会把思考文本当正文——必须在拦截器里重写 content

    @Test
    void stripAnthropicThinking_removesThinkingAndKeepsCleanText() throws Exception {
        String body = "{\"id\":\"m1\",\"content\":["
                + "{\"type\":\"thinking\",\"thinking\":\"先想想怎么答\",\"signature\":\"sig\"},"
                + "{\"type\":\"text\",\"text\":\"正文回答\"}"
                + "],\"usage\":{\"input_tokens\":10,\"output_tokens\":20}}";
        SpringAiLlmGateway.ReasoningCapture.clearAll();
        byte[] stripped = SpringAiLlmGateway.stripAnthropicThinking(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        String json = new String(stripped, java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(json.contains("正文回答"), "正文保留");
        assertFalse(json.contains("先想想怎么答"), "思考文本必须剥离，否则 getResult() 拿到的是思考");
        assertFalse(json.contains("thinking"), "thinking 块整体删除");
        var snapshot = SpringAiLlmGateway.ReasoningCapture.take();
        assertEquals(6, snapshot.chars(), "思考字符数计入观测信号");
        assertNull(snapshot.tokens(), "Anthropic 不上报思考 token");
        SpringAiLlmGateway.ReasoningCapture.clearAll();
    }

    @Test
    void stripAnthropicThinking_pureThinkingBecomesEmptyContent() throws Exception {
        // 思考吃光预算（烧穿形态）：无 text 块 → content 置空，网关按"空回复"换站/fail-soft
        String body = "{\"content\":[{\"type\":\"thinking\",\"thinking\":\"想了很久\"}]}";
        byte[] stripped = SpringAiLlmGateway.stripAnthropicThinking(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(stripped);
        assertTrue(root.get("content").isArray() && root.get("content").isEmpty(),
                "纯思考响应的 content 必须置空数组");
    }

    @Test
    void stripAnthropicThinking_noThinkingReturnsBodyUnchanged() throws Exception {
        String body = "{\"content\":[{\"type\":\"text\",\"text\":\"普通回答\"}],\"usage\":{\"input_tokens\":1,\"output_tokens\":2}}";
        byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertSame(bytes, SpringAiLlmGateway.stripAnthropicThinking(bytes),
                "无思考块零改写原样返回（绝大多数调用）");
    }

    @Test
    void stripAnthropicThinking_mergesMultipleTextBlocks() throws Exception {
        // Spring AI 每个 text 块一个 Generation，网关只取首个——多块必须合并否则静默丢正文
        String body = "{\"content\":["
                + "{\"type\":\"thinking\",\"thinking\":\"t\"},"
                + "{\"type\":\"text\",\"text\":\"上半段\"},{\"type\":\"text\",\"text\":\"下半段\"}]}";
        byte[] stripped = SpringAiLlmGateway.stripAnthropicThinking(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var root = new ObjectMapper().readTree(stripped);
        assertEquals(1, root.get("content").size(), "多 text 块合并为单块");
        assertEquals("上半段下半段", root.get("content").get(0).get("text").asText());
    }

    @Test
    void stripAnthropicThinking_mergesMultipleTextBlocksWithoutThinking() throws Exception {
        String body = "{\"content\":[{\"type\":\"text\",\"text\":\"前半\"},{\"type\":\"text\",\"text\":\"后半\"}]}";
        byte[] stripped = SpringAiLlmGateway.stripAnthropicThinking(body.getBytes(StandardCharsets.UTF_8));
        var root = new ObjectMapper().readTree(stripped);
        assertEquals(1, root.get("content").size(), "无 thinking 时多 text 块仍需合并");
        assertEquals("前半后半", root.get("content").get(0).get("text").asText());
    }

    @Test
    void callOptions_respectsJsonModeOnOpenAiAndSkipsOnFalse() {
        StoryVO.Module module = new StoryVO.Module();
        module.setAiApi(api());
        StoryVO.Module.ChatModel model = chatModel("glm-5.2", 16384L, 0.8);

        var jsonDefault = (org.springframework.ai.openai.OpenAiChatOptions) SpringAiLlmGateway.callOptions(
                module, model, LlmCall.builder().userPrompt("hi").build());
        assertNotNull(jsonDefault.getResponseFormat());
        assertEquals(org.springframework.ai.openai.api.ResponseFormat.Type.JSON_OBJECT,
                jsonDefault.getResponseFormat().getType());

        var textOnly = (org.springframework.ai.openai.OpenAiChatOptions) SpringAiLlmGateway.callOptions(
                module, model, LlmCall.builder().userPrompt("hi").jsonMode(Boolean.FALSE).build());
        assertNull(textOnly.getResponseFormat(), "jsonMode=false 不应强开 JSON_OBJECT");
    }

    @Test
    void complete_handlesEmptyGenerationsAndPartialNullUsageWithoutNpe() {
        LlmBudgetFuse budget = mock(LlmBudgetFuse.class);
        JobRegistry registry = new JobRegistry();
        GenerationJob job = new GenerationJob("job-empty-gen");
        registry.register(job);
        org.slf4j.MDC.put("trace-id", "job-empty-gen");
        try {
            SpringAiLlmGateway gateway = new SpringAiLlmGateway(1, 20, 600, false,
                    new LlmRuntimeConfig(), budget, mock(ChatGptGateway.class), registry) {
                @Override
                org.springframework.ai.chat.model.ChatResponse callOnce(
                        StoryVO.Module effective, StoryVO.Module.ChatModel selected, LlmCall call) {
                    org.springframework.ai.chat.metadata.Usage partialUsage = mock(org.springframework.ai.chat.metadata.Usage.class);
                    when(partialUsage.getPromptTokens()).thenReturn(null);
                    when(partialUsage.getCompletionTokens()).thenReturn(16000);
                    when(partialUsage.getTotalTokens()).thenReturn(null);
                    var meta = org.springframework.ai.chat.metadata.ChatResponseMetadata.builder()
                            .usage(partialUsage)
                            .build();
                    return new org.springframework.ai.chat.model.ChatResponse(List.of(), meta);
                }
            };
            StoryVO.Module module = new StoryVO.Module();
            module.setAiApi(api());
            module.setChatModel(chatModel("claude-thinking", 16384L, 1.0));
            module.setFallbackModel(chatModel("fallback-model", 16384L, 0.3));
            module.getFallbackModel().setModel("fallback-model");

            String out = gateway.complete(module, LlmCall.builder().userPrompt("hi")
                    .scene(cn.novel.yonren.types.enums.ModelScene.CHAPTER_PLAN).build());
            assertEquals("", out, "空 generations 链尾返回空串而不抛 NPE");
            assertTrue(job.isModelBurned("chapter-plan", "claude-thinking"),
                    "completionTokens 撞 90% 且无正文应触发烧穿拉黑");
        } finally {
            org.slf4j.MDC.remove("trace-id");
        }
    }

    @Test
    void disableThinkingInjectsAllThreeParametersOnChatCompletions() throws Exception {
        SpringAiLlmGateway gateway = new SpringAiLlmGateway(1, 20, 600,
                new LlmRuntimeConfig(), mock(LlmBudgetFuse.class));
        StoryVO.Module.AiApi relayApi = new StoryVO.Module.AiApi();
        relayApi.setBaseUrl("http://127.0.0.1:9527/v1");
        relayApi.setApiKey("sk-test");
        ClientHttpRequestInterceptor interceptor = gateway.chatInterceptor(relayApi, true);

        List<JsonNode> sentBodies = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        byte[] rawBody = "{\"model\":\"deepseek-v4-pro\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"
                .getBytes(StandardCharsets.UTF_8);

        ClientHttpRequestExecution execution = (request, body) -> {
            sentBodies.add(mapper.readTree(body));
            return jsonResponse(200, "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}");
        };

        try (ClientHttpResponse resp = interceptor.intercept(
                stubRequest("http://127.0.0.1:9527/v1/chat/completions"), rawBody, execution)) {
            assertEquals(200, resp.getStatusCode().value());
        }

        assertEquals(1, sentBodies.size());
        JsonNode sent = sentBodies.get(0);
        assertEquals("deepseek-v4-pro", sent.get("model").asText());
        assertTrue(sent.has("messages"));
        assertFalse(sent.get("enable_thinking").asBoolean());
        assertEquals("disabled", sent.get("thinking").get("type").asText());
        assertEquals("none", sent.get("reasoning_effort").asText());
    }

    private static final String CHAT_URL = "http://127.0.0.1:9527/v1/chat/completions";
    private static final byte[] CHAT_REQUEST = "{\"model\":\"test-model\",\"messages\":[]}"
            .getBytes(StandardCharsets.UTF_8);
    private static final String UNKNOWN_THINKING = "{\"error\":\"unknown field thinking\"}";
    private static final String UNSUPPORTED_ENABLE_THINKING = """
            {"error":{"param":"enable_thinking","code":"unsupported_value","message":"Only true is accepted"}}
            """;
    private static final String CHAT_RESPONSE = "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}";

    @ParameterizedTest
    @ValueSource(strings = {UNKNOWN_THINKING, "Unrecognized request argument supplied: 'thinking'",
            "{\"error\":{\"message\":\"reasoning_effort=none is not supported by this model\"}}"})
    void disableThinkingFallsBackFromAllToEnableThinkingOnlyOnExplicitRejection(String error) throws Exception {
        SpringAiLlmGateway gateway = new SpringAiLlmGateway(1, 20, 600,
                new LlmRuntimeConfig(), mock(LlmBudgetFuse.class));
        ClientHttpRequestInterceptor interceptor = gateway.chatInterceptor(api(), true);

        List<JsonNode> sentBodies = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        AtomicInteger callCount = new AtomicInteger();
        byte[] rawBody = "{\"model\":\"qwen3.7-plus\",\"messages\":[]}".getBytes(StandardCharsets.UTF_8);

        ClientHttpRequestExecution execution = (request, body) -> {
            sentBodies.add(mapper.readTree(body));
            int n = callCount.incrementAndGet();
            if (n == 1) {
                return jsonResponse(400, error);
            }
            return jsonResponse(200, "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}");
        };

        try (ClientHttpResponse first = interceptor.intercept(
                stubRequest("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"), rawBody, execution)) {
            assertEquals(200, first.getStatusCode().value());
        }
        try (ClientHttpResponse second = interceptor.intercept(
                stubRequest("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"), rawBody, execution)) {
            assertEquals(200, second.getStatusCode().value());
        }

        assertEquals(3, sentBodies.size(), "首次 400 后重试 1 次 + 后续请求直接复用降级策略共 3 次出网");
        // 第 1 次：ALL
        assertTrue(sentBodies.get(0).has("enable_thinking"));
        assertTrue(sentBodies.get(0).has("thinking"));
        assertTrue(sentBodies.get(0).has("reasoning_effort"));
        // 第 2 次（重试）与第 3 次（记忆策略）：ENABLE_THINKING_ONLY
        for (int i = 1; i <= 2; i++) {
            JsonNode node = sentBodies.get(i);
            assertFalse(node.get("enable_thinking").asBoolean());
            assertFalse(node.has("thinking"));
            assertFalse(node.has("reasoning_effort"));
        }
    }

    @Test
    void disableThinkingFallsBackToNoneAfterBothInjectedStrategiesAreRejected() throws Exception {
        SpringAiLlmGateway gateway = new SpringAiLlmGateway(1, 20, 600,
                new LlmRuntimeConfig(), mock(LlmBudgetFuse.class));
        ClientHttpRequestInterceptor interceptor = gateway.chatInterceptor(api(), true);

        List<JsonNode> sentBodies = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        AtomicInteger callCount = new AtomicInteger();
        byte[] rawBody = "{\"model\":\"glm-5.3\",\"messages\":[]}".getBytes(StandardCharsets.UTF_8);

        ClientHttpRequestExecution execution = (request, body) -> {
            sentBodies.add(mapper.readTree(body));
            return switch (callCount.incrementAndGet()) {
                case 1 -> jsonResponse(422, """
                        {"detail":[{"type":"extra_forbidden","loc":["body","reasoning_effort"],
                                    "msg":"Extra inputs are not permitted"}]}
                        """);
                case 2 -> jsonResponse(400, UNSUPPORTED_ENABLE_THINKING);
                default -> jsonResponse(200, CHAT_RESPONSE);
            };
        };

        try (ClientHttpResponse first = interceptor.intercept(
                stubRequest("http://127.0.0.1:9527/v1/chat/completions"), rawBody, execution)) {
            assertEquals(200, first.getStatusCode().value());
        }
        try (ClientHttpResponse second = interceptor.intercept(
                stubRequest("http://127.0.0.1:9527/v1/chat/completions"), rawBody, execution)) {
            assertEquals(200, second.getStatusCode().value());
        }

        assertEquals(4, sentBodies.size(), "首次尝试 ALL + 降级 ENABLE_THINKING_ONLY + 剥离 NONE + 后续直发 NONE 共 4 次");
        for (int i = 2; i <= 3; i++) {
            JsonNode node = sentBodies.get(i);
            assertFalse(node.has("enable_thinking"));
            assertFalse(node.has("thinking"));
            assertFalse(node.has("reasoning_effort"));
            assertEquals("glm-5.3", node.get("model").asText());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403, 404, 422, 429})
    void ordinaryClientErrorsDoNotRetryOrChangeStrategy(int status) throws Exception {
        ClientHttpRequestInterceptor interceptor = thinkingInterceptor();
        String error = switch (status) {
            case 400 -> "{\"error\":\"invalid field max_tokens: payload also contains thinking，请检查上限\"}";
            case 422 -> "{\"error\":{\"param\":\"max_tokens\",\"code\":\"invalid_value\","
                    + "\"message\":\"max_tokens too high; thinking is not supported here\"}}";
            // 即使正文像注入参数错误，非参数校验状态也不能触发协商。
            default -> UNKNOWN_THINKING;
        };
        List<JsonNode> sent = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        try (ClientHttpResponse response = interceptor.intercept(stubRequest(CHAT_URL), CHAT_REQUEST,
                (request, body) -> {
                    sent.add(mapper.readTree(body));
                    ClientHttpResponse errorResponse = jsonResponse(status, error);
                    errorResponse.getHeaders().set("x-request-id", "supplier-error");
                    return errorResponse;
                })) {
            assertEquals(status, response.getStatusCode().value());
            assertEquals(String.valueOf(status), response.getStatusText());
            assertEquals("supplier-error", response.getHeaders().getFirst("x-request-id"));
            assertEquals(error, new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8));
        }
        assertEquals(1, sent.size(), "普通客户端错误不应触发额外请求");
        assertTrue(sent.get(0).has("reasoning_effort"));
        assertNextRequestHasAllFields(interceptor);
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 429, 500})
    void unsuccessfulNegotiationPreservesTerminalErrorAndDoesNotCache(int terminalStatus) throws Exception {
        ClientHttpRequestInterceptor interceptor = thinkingInterceptor();
        String terminalError = switch (terminalStatus) {
            // 第二次只注入 enable_thinking；服务端仍报 thinking 不构成当前字段被拒绝。
            case 400 -> UNKNOWN_THINKING;
            case 429 -> "{\"error\":\"rate limit reached\"}";
            default -> "{\"error\":\"upstream failed after going to NONE\"}";
        };
        List<JsonNode> sent = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        try (ClientHttpResponse response = interceptor.intercept(stubRequest(CHAT_URL), CHAT_REQUEST,
                (request, body) -> {
                    sent.add(mapper.readTree(body));
                    if (sent.size() == 1) {
                        return jsonResponse(400, UNKNOWN_THINKING);
                    }
                    if (sent.size() == 2 && terminalStatus == 500) {
                        return jsonResponse(400, UNSUPPORTED_ENABLE_THINKING);
                    }
                    return jsonResponse(terminalStatus, terminalError);
                })) {
            assertEquals(terminalStatus, response.getStatusCode().value());
            assertEquals(terminalError, new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8));
        }
        assertEquals(terminalStatus == 500 ? 3 : 2, sent.size());
        assertTrue(sent.get(0).has("thinking"));
        assertFalse(sent.get(1).has("thinking"));
        assertTrue(sent.get(1).has("enable_thinking"));
        if (terminalStatus == 500) {
            assertFalse(sent.get(2).has("enable_thinking"));
        }
        assertNextRequestHasAllFields(interceptor);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentSuccessfulNegotiationsNeverUndoOrLoseTheLowerStrategy(boolean slowReachesNone) throws Exception {
        ClientHttpRequestInterceptor interceptor = thinkingInterceptor();
        CountDownLatch slowReachedSuccess = new CountDownLatch(1);
        CountDownLatch allowSlowToFinish = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            var slow = executor.submit(() -> {
                try (ClientHttpResponse response = interceptor.intercept(stubRequest(CHAT_URL), CHAT_REQUEST,
                        negotiate(slowReachesNone, () -> {
                            slowReachedSuccess.countDown();
                            awaitLatch(allowSlowToFinish);
                        }))) {
                    return response.getStatusCode().value();
                }
            });
            awaitLatch(slowReachedSuccess);
            try (ClientHttpResponse fast = interceptor.intercept(stubRequest(CHAT_URL), CHAT_REQUEST,
                    negotiate(!slowReachesNone, () -> { }))) {
                assertEquals(200, fast.getStatusCode().value());
            }
            allowSlowToFinish.countDown();
            assertEquals(200, slow.get(5, TimeUnit.SECONDS).intValue());

            try (ClientHttpResponse response = interceptor.intercept(stubRequest(CHAT_URL), CHAT_REQUEST,
                    (request, body) -> {
                        assertSame(CHAT_REQUEST, body, "两次成功的协商最终应记住 NONE");
                        return jsonResponse(200, CHAT_RESPONSE);
                    })) {
                assertEquals(200, response.getStatusCode().value());
            }
        } finally {
            allowSlowToFinish.countDown();
            executor.shutdownNow();
        }
    }

    private ClientHttpRequestInterceptor thinkingInterceptor() {
        return new SpringAiLlmGateway(1, 20, 600, new LlmRuntimeConfig(), mock(LlmBudgetFuse.class))
                .chatInterceptor(api(), true);
    }

    private static void assertNextRequestHasAllFields(ClientHttpRequestInterceptor interceptor) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (ClientHttpResponse response = interceptor.intercept(stubRequest(CHAT_URL), CHAT_REQUEST,
                (request, body) -> {
                    JsonNode sent = mapper.readTree(body);
                    assertTrue(sent.has("enable_thinking"));
                    assertTrue(sent.has("thinking"));
                    assertTrue(sent.has("reasoning_effort"));
                    return jsonResponse(200, CHAT_RESPONSE);
                })) {
            assertEquals(200, response.getStatusCode().value());
        }
    }

    private static ClientHttpRequestExecution negotiate(boolean reachesNone, Runnable beforeSuccess) {
        var count = new AtomicInteger();
        var mapper = new ObjectMapper();
        return (request, body) -> {
            JsonNode sent = mapper.readTree(body);
            int attempt = count.incrementAndGet();
            if (attempt == 1) {
                assertTrue(sent.has("thinking"), "两条协商须从尚未更新的 ALL 开始");
                return jsonResponse(400, UNKNOWN_THINKING);
            }
            if (attempt == 2 && reachesNone) {
                assertTrue(sent.has("enable_thinking"));
                return jsonResponse(400, UNSUPPORTED_ENABLE_THINKING);
            }
            assertFalse(sent.has("thinking"));
            assertEquals(!reachesNone, sent.has("enable_thinking"));
            beforeSuccess.run();
            return jsonResponse(200, CHAT_RESPONSE);
        };
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "等待并发协商超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    @Test
    void disableThinkingSkipsInjectionWhenDisabledOrNonChatPath() throws Exception {
        SpringAiLlmGateway gateway = new SpringAiLlmGateway(1, 20, 600,
                new LlmRuntimeConfig(), mock(LlmBudgetFuse.class));
        ObjectMapper mapper = new ObjectMapper();
        byte[] rawBody = "{\"model\":\"qwen3.8-flash\",\"input\":\"hello\"}".getBytes(StandardCharsets.UTF_8);

        List<JsonNode> sent = new ArrayList<>();
        ClientHttpRequestExecution execution = (request, body) -> {
            sent.add(mapper.readTree(body));
            return jsonResponse(200, "{\"data\":[]}");
        };

        ClientHttpRequestInterceptor disabledInterceptor = gateway.chatInterceptor(api(), false);
        try (ClientHttpResponse resp = disabledInterceptor.intercept(
                stubRequest("http://127.0.0.1:9527/v1/chat/completions"), rawBody, execution)) {
            assertEquals(200, resp.getStatusCode().value());
        }

        ClientHttpRequestInterceptor enabledInterceptor = gateway.chatInterceptor(api(), true);
        try (ClientHttpResponse resp = enabledInterceptor.intercept(
                stubRequest("http://127.0.0.1:9527/v1/embeddings"), rawBody, execution)) {
            assertEquals(200, resp.getStatusCode().value());
        }

        assertEquals(2, sent.size());
        for (JsonNode node : sent) {
            assertFalse(node.has("enable_thinking"));
            assertFalse(node.has("thinking"));
            assertFalse(node.has("reasoning_effort"));
        }
    }

    private static HttpRequest stubRequest(String url) {
        URI uri = URI.create(url);
        HttpHeaders headers = new HttpHeaders();
        Map<String, Object> attrs = new ConcurrentHashMap<>();
        return new HttpRequest() {
            @Override
            public HttpMethod getMethod() {
                return HttpMethod.POST;
            }

            @Override
            public URI getURI() {
                return uri;
            }

            @Override
            public Map<String, Object> getAttributes() {
                return attrs;
            }

            @Override
            public HttpHeaders getHeaders() {
                return headers;
            }
        };
    }

    private static ClientHttpResponse jsonResponse(int status, String body) {
        // 模拟真实客户端的一次性响应流，避免 getBody() 每次新建流掩盖错误信息丢失。
        InputStream stream = new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        HttpHeaders headers = new HttpHeaders();
        headers.add(HttpHeaders.CONTENT_TYPE, "application/json");
        return new ClientHttpResponse() {
            @Override
            public HttpStatusCode getStatusCode() {
                return HttpStatusCode.valueOf(status);
            }

            @Override
            public String getStatusText() {
                return String.valueOf(status);
            }

            @Override
            public void close() {
            }

            @Override
            public InputStream getBody() {
                return stream;
            }

            @Override
            public HttpHeaders getHeaders() {
                return headers;
            }
        };
    }

    @Test
    void injectAnthropicCacheControl_wrapsLongSystemAndSkipsShort() throws Exception {
        byte[] shortReq = "{\"model\":\"claude\",\"system\":\"短规则\",\"messages\":[]}".getBytes(StandardCharsets.UTF_8);
        assertSame(shortReq, SpringAiLlmGateway.injectAnthropicCacheControl(shortReq));

        String longSys = "静态规则".repeat(300);
        byte[] longReq = ("{\"model\":\"claude\",\"system\":\"" + longSys + "\",\"messages\":[]}")
                .getBytes(StandardCharsets.UTF_8);
        byte[] rewritten = SpringAiLlmGateway.injectAnthropicCacheControl(longReq);
        JsonNode root = new ObjectMapper().readTree(rewritten);
        assertTrue(root.get("system").isArray());
        assertEquals(longSys, root.get("system").get(0).get("text").asText());
        assertEquals("ephemeral", root.get("system").get(0).path("cache_control").path("type").asText());

        // system 已是数组且尚无 cache_control 时给末元素补充
        byte[] arrReq = ("{\"model\":\"claude\",\"system\":[{\"type\":\"text\",\"text\":\"" + longSys + "\"}],\"messages\":[]}")
                .getBytes(StandardCharsets.UTF_8);
        JsonNode arrRoot = new ObjectMapper().readTree(SpringAiLlmGateway.injectAnthropicCacheControl(arrReq));
        assertEquals("ephemeral", arrRoot.get("system").get(0).path("cache_control").path("type").asText());
    }

    @Test
    void extractReasoning_capturesCachedPromptTokensFromOpenAiAndDeepSeek() throws Exception {
        SpringAiLlmGateway gateway = new SpringAiLlmGateway(1, 20, 600,
                new LlmRuntimeConfig(), mock(LlmBudgetFuse.class));
        ObjectMapper mapper = new ObjectMapper();
        byte[] req = "{\"model\":\"deepseek-chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"
                .getBytes(StandardCharsets.UTF_8);

        ClientHttpRequestInterceptor interceptor = gateway.chatInterceptor(api(), false);
        String openAiCached = "{\"choices\":[{\"message\":{\"content\":\"ok\"}}],"
                + "\"usage\":{\"prompt_tokens\":2000,\"completion_tokens\":50,\"total_tokens\":2050,"
                + "\"prompt_tokens_details\":{\"cached_tokens\":1536}}}";
        SpringAiLlmGateway.ReasoningCapture.clearAll();
        try (ClientHttpResponse ignored = interceptor.intercept(
                stubRequest("http://127.0.0.1:9527/v1/chat/completions"),
                req,
                (r, b) -> jsonResponse(200, openAiCached))) {
            var snap = SpringAiLlmGateway.ReasoningCapture.take();
            assertNotNull(snap);
            assertEquals(1536L, snap.cachedPromptTokens());
        } finally {
            SpringAiLlmGateway.ReasoningCapture.clearAll();
        }

        String deepSeekCached = "{\"choices\":[{\"message\":{\"content\":\"ok\"}}],"
                + "\"usage\":{\"prompt_tokens\":2000,\"completion_tokens\":50,\"total_tokens\":2050,"
                + "\"prompt_cache_hit_tokens\":1024,\"prompt_cache_miss_tokens\":976}}";
        try (ClientHttpResponse ignored = interceptor.intercept(
                stubRequest("http://127.0.0.1:9527/v1/chat/completions"),
                req,
                (r, b) -> jsonResponse(200, deepSeekCached))) {
            var snap = SpringAiLlmGateway.ReasoningCapture.take();
            assertNotNull(snap);
            assertEquals(1024L, snap.cachedPromptTokens());
        } finally {
            SpringAiLlmGateway.ReasoningCapture.clearAll();
        }
    }

    @Test
    void stripAnthropicThinking_capturesAnthropicCacheTokensWhileKeepingOriginalBody() throws Exception {
        String body = "{\"content\":[{\"type\":\"text\",\"text\":\"正文\"}],"
                + "\"usage\":{\"input_tokens\":500,\"cache_read_input_tokens\":4096,\"cache_creation_input_tokens\":128,\"output_tokens\":20}}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        SpringAiLlmGateway.ReasoningCapture.clearAll();
        try {
            byte[] stripped = SpringAiLlmGateway.stripAnthropicThinking(bytes);
            assertSame(bytes, stripped, "无 thinking 且单 text 块仍返回原引用");
            var snap = SpringAiLlmGateway.ReasoningCapture.take();
            assertNotNull(snap);
            assertEquals(4096L, snap.cachedPromptTokens());
            assertEquals(128L, snap.cacheCreationTokens());
        } finally {
            SpringAiLlmGateway.ReasoningCapture.clearAll();
        }
    }

    @Test
    void sceneFallsBackPerFieldToUnifiedModelAndProtectsExplicitFalseThinkingAndGlobalMaxTokens() throws Exception {
        LlmRuntimeConfig runtime = new LlmRuntimeConfig(java.nio.file.Files.createTempFile("scene-fallback", ".json"));
        LlmConfigSaveRequestDTO req = new LlmConfigSaveRequestDTO();
        req.setMaxTokens(4096L); // 全局覆盖上限，不应错误篡改已继承统一上限的场景模型
        runtime.save(req);

        List<StoryVO.Module.ChatModel> observedModels = new ArrayList<>();
        SpringAiLlmGateway gateway = new SpringAiLlmGateway(1, 20, 600, runtime, mock(LlmBudgetFuse.class)) {
            @Override
            org.springframework.ai.chat.model.ChatResponse callOnce(
                    StoryVO.Module effective, StoryVO.Module.ChatModel selected, LlmCall call) {
                observedModels.add(selected);
                return new org.springframework.ai.chat.model.ChatResponse(List.of(
                        new org.springframework.ai.chat.model.Generation(
                                new org.springframework.ai.chat.messages.AssistantMessage("{\"ok\":true}"))));
            }
        };

        StoryVO.Module module = new StoryVO.Module();
        module.setAiApi(api());
        StoryVO.Module.ChatModel unified = chatModel("unified-base", 16384L, 0.7);
        unified.setEnableThinking(Boolean.TRUE);
        module.setChatModel(unified);
        module.setUnifiedModelEnabled(false);

        // 仅配 model 的场景：应继承统一模型的 maxTokens(16384)、temperature(0.7)、enableThinking(true)
        StoryVO.Module.ChatModel onlyModel = new StoryVO.Module.ChatModel();
        onlyModel.setModel("scene-only-model");
        // 显式 false 思考的场景：不得被统一模型的 true 覆盖
        StoryVO.Module.ChatModel explicitFalse = new StoryVO.Module.ChatModel();
        explicitFalse.setModel("scene-no-thinking");
        explicitFalse.setEnableThinking(Boolean.FALSE);
        module.setSceneModels(java.util.Map.of("summary", onlyModel, "audit", explicitFalse));

        gateway.complete(module, LlmCall.builder().scene(cn.novel.yonren.types.enums.ModelScene.CHAPTER_SUMMARY)
                .userPrompt("summarize").build());
        gateway.complete(module, LlmCall.builder().scene(cn.novel.yonren.types.enums.ModelScene.CHAPTER_AUDIT)
                .userPrompt("audit").build());

        assertEquals(2, observedModels.size());
        assertEquals("scene-only-model", observedModels.get(0).getModel());
        assertEquals(Long.valueOf(16384L), observedModels.get(0).getMaxTokens(),
                "场景空 maxTokens 应先回落统一模型 16384，不得被全局覆盖 4096 越级覆写");
        assertEquals(Double.valueOf(0.7), observedModels.get(0).getTemperature());
        assertEquals(Boolean.TRUE, observedModels.get(0).getEnableThinking());

        assertEquals("scene-no-thinking", observedModels.get(1).getModel());
        assertEquals(Boolean.FALSE, observedModels.get(1).getEnableThinking(),
                "显式 false 不得与未设置混淆而被统一模型 true 覆盖");
    }

    @Test
    void openAiTriStateThinkingInjectsOnTrueDropsOnRejectionAndSkipsOnNull() throws Exception {
        SpringAiLlmGateway gateway = new SpringAiLlmGateway(1, 20, 600,
                new LlmRuntimeConfig(), mock(LlmBudgetFuse.class));
        byte[] rawBody = "{\"model\":\"qwen3.8-max\",\"messages\":[]}".getBytes(StandardCharsets.UTF_8);
        ObjectMapper mapper = new ObjectMapper();

        // 1) enableThinking=null：不注入思考字段
        List<JsonNode> nullBodies = new ArrayList<>();
        ClientHttpRequestInterceptor nullInterceptor = gateway.chatInterceptor(api(), (Boolean) null);
        try (ClientHttpResponse resp = nullInterceptor.intercept(stubRequest(CHAT_URL), rawBody, (req, b) -> {
            nullBodies.add(mapper.readTree(b));
            return jsonResponse(200, CHAT_RESPONSE);
        })) {
            assertEquals(200, resp.getStatusCode().value());
        }
        assertFalse(nullBodies.get(0).has("enable_thinking"));
        assertFalse(nullBodies.get(0).has("thinking"));

        // 2) enableThinking=true：注入 enable_thinking=true；422 拒绝时移除后重试并记住策略
        List<JsonNode> trueBodies = new ArrayList<>();
        AtomicInteger seq = new AtomicInteger();
        ClientHttpRequestInterceptor trueInterceptor = gateway.chatInterceptor(api(), Boolean.TRUE);
        try (ClientHttpResponse resp = trueInterceptor.intercept(stubRequest(CHAT_URL), rawBody, (req, b) -> {
            trueBodies.add(mapper.readTree(b));
            if (seq.getAndIncrement() == 0) {
                return jsonResponse(422, "{\"error\":{\"param\":\"enable_thinking\",\"code\":\"unsupported_parameter\",\"message\":\"unsupported\"}}");
            }
            return jsonResponse(200, CHAT_RESPONSE);
        })) {
            assertEquals(200, resp.getStatusCode().value());
        }
        assertEquals(2, trueBodies.size());
        assertTrue(trueBodies.get(0).get("enable_thinking").asBoolean());
        assertFalse(trueBodies.get(1).has("enable_thinking"));
    }

    @Test
    void dedicatedSceneViaResponsesMakesExactlyOneHttpRequestOnReasoningRejection(@TempDir Path tmp) throws Exception {
        var hits = new AtomicInteger();
        var server = localChatServer(exchange -> {
            hits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            reply(exchange, 400, "{\"error\":{\"param\":\"reasoning.effort\",\"message\":\"reasoning.effort 'none' is unsupported\"}}");
        });
        try {
            var module = adjudicateModule(localBase(server) + "/v1");
            var dedicatedModel = module.getSceneModels().get(ModelScene.FORESHADOW_ADJUDICATE.getConfigKey());
            dedicatedModel.setBaseUrl(localBase(server) + "/v1");
            dedicatedModel.setApiKey("dedicated-test-key");
            dedicatedModel.setProtocol("responses");
            dedicatedModel.setEnableThinking(Boolean.FALSE);
            var gateway = new SpringAiLlmGateway(3, 2, 5,
                    new LlmRuntimeConfig(tmp.resolve("override.json")), mock(LlmBudgetFuse.class));

            assertThrows(RuntimeException.class, () -> gateway.complete(module, adjudicateCall()));
            assertEquals(1, hits.get(), "独立裁决走 Responses 协议时至多发出 1 次请求，绝不内部 none→minimal→移除重试 3 次");
        } finally {
            server.stop(0);
        }
    }

    private StoryVO.Module.AiApi api() {
        StoryVO.Module.AiApi api = new StoryVO.Module.AiApi();
        api.setBaseUrl("https://dashscope.aliyuncs.com/compatible-mode");
        api.setApiKey("sk-test");
        return api;
    }

    private StoryVO.Module.ChatModel chatModel(String model, Long maxTokens, Double temperature) {
        StoryVO.Module.ChatModel chat = new StoryVO.Module.ChatModel();
        chat.setModel(model);
        chat.setMaxTokens(maxTokens);
        chat.setTemperature(temperature);
        chat.setEnableThinking(false);
        return chat;
    }
}
