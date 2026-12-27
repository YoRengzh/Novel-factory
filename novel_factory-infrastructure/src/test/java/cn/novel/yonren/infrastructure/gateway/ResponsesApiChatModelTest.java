package cn.novel.yonren.infrastructure.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.metadata.Usage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Responses 协议客户端测试：端点推导（/v1 自适应 + completionsPath 逃生口）与
 * 响应解析（正文拼接 / usage 映射 / 思考 token 喂 ReasoningCapture / failed 状态抛错）
 */
class ResponsesApiChatModelTest {
    @Test
    void nullErrorAndExplicitEndStatesPreserveUsageWithoutPublishingFragments() {
        String template = """
                {"error":null,"status":"%s","output":[{"type":"message","content":[
                {"type":"output_text","text":"正文"}%s]}],"usage":{"input_tokens":8,"output_tokens":5}}
                """;
        var ok = ResponsesApiChatModel.parseResponse(template.formatted("completed", ""), "m");
        assertEquals("正文", ok.getResult().getOutput().getText());
        org.junit.jupiter.api.Assertions.assertFalse(SpringAiLlmGateway.isBudgetBurned(
                "正文", 950, 1000L, null, ok.getResult().getMetadata().getFinishReason(), false));
        var partial = ResponsesApiChatModel.parseResponse(template.formatted("incomplete", ""), "m");
        assertEquals("", partial.getResult().getOutput().getText());
        for (String stop : new String[]{"incomplete", "length", "MAX_TOKENS"}) {
            assertTrue(SpringAiLlmGateway.isBudgetBurned("未完", 0, null, null, stop, false));
        }
        var refused = ResponsesApiChatModel.parseResponse(template.formatted("completed",
                ",{\"type\":\"refusal\",\"refusal\":\"拒绝\"}"), "m");
        assertEquals("content_filter", refused.getResult().getMetadata().getFinishReason());
        assertEquals("", refused.getResult().getOutput().getText());
        assertEquals(13, refused.getMetadata().getUsage().getTotalTokens());
        assertThrows(IllegalStateException.class, () ->
                ResponsesApiChatModel.parseResponse(template.formatted("failed", ""), "m"));
    }

    @Test
    void endpoint_adaptsToV1AndHonorsCompletionsPath() {
        assertEquals("https://api.example.com/v1/responses",
                ResponsesApiChatModel.responsesEndpoint("https://api.example.com", null));
        assertEquals("https://api.example.com/v1/responses",
                ResponsesApiChatModel.responsesEndpoint("https://api.example.com/v1/", null));
        assertEquals("https://api.example.com/v1/responses",
                ResponsesApiChatModel.responsesEndpoint("https://api.example.com/v1", null));
        // completionsPath 显式给定：按用户写法原样拼（中转站自定义挂载的逃生口）
        assertEquals("https://api.example.com/custom/responses",
                ResponsesApiChatModel.responsesEndpoint("https://api.example.com", "/custom/responses"));
        assertEquals("https://api.example.com/custom/responses",
                ResponsesApiChatModel.responsesEndpoint("https://api.example.com", "custom/responses"));
    }

    @Test
    void endpoint_ignoresCrossProtocolCompletionsPath() {
        // completionsPath 是 OpenAI 语义字段（智谱用户 yml 的 /chat/completions）：
        // 切到 responses 协议后原样沿用会拼错端点——必须忽略并按默认推导
        assertEquals("https://api.example.com/v1/responses",
                ResponsesApiChatModel.responsesEndpoint("https://api.example.com", "/chat/completions"));
        assertEquals("https://api.example.com/v1/responses",
                ResponsesApiChatModel.responsesEndpoint("https://api.example.com", "/v4/chat/completions"));
    }

    @Test
    void parse_extractsTextUsageAndReasoningTokens() {
        String body = """
                {
                  "id": "resp_123", "status": "completed",
                  "output": [
                    {"type":"reasoning","summary":[{"type":"summary_text","text":"想想章节结构"}]},
                    {"type":"message","content":[
                      {"type":"output_text","text":"第一段"},
                      {"type":"output_text","text":"第二段"}
                    ]}
                  ],
                  "usage": {
                    "input_tokens": 100,
                    "output_tokens": 8192,
                    "total_tokens": 8292,
                    "output_tokens_details": {"reasoning_tokens": 7500}
                  }
                }
                """;
        SpringAiLlmGateway.ReasoningCapture.clearAll();
        ChatResponse response = ResponsesApiChatModel.parseResponse(body, "gpt-5.1");

        assertEquals("第一段第二段", response.getResult().getOutput().getText(), "output_text 块按序拼接");
        Usage usage = response.getMetadata().getUsage();
        assertEquals(100, usage.getPromptTokens().longValue());
        assertEquals(8192, usage.getCompletionTokens().longValue(), "output_tokens 是烧穿判据①④的基准");
        assertEquals(8292, usage.getTotalTokens().longValue());
        // 思考 token 必须喂线程级捕获槽：判据④（思考占预算 ≥80%）的唯一数据源
        var snapshot = SpringAiLlmGateway.ReasoningCapture.take();
        assertEquals(7500L, snapshot.tokens().longValue());
        assertTrue(snapshot.chars() > 0, "reasoning summary 文本长度也应计入观测信号");
        assertEquals("completed", response.getResult().getMetadata().getFinishReason());
        SpringAiLlmGateway.ReasoningCapture.clearAll();
    }

    @Test
    void parse_failedStatus_throwsWithError() {
        String body = "{\"status\":\"failed\",\"error\":{\"code\":\"server_error\",\"message\":\"upstream blew up\"}}";
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> ResponsesApiChatModel.parseResponse(body, "gpt-5.1"));
        assertTrue(ex.getMessage().contains("upstream blew up"), "错误消息面向网关记账与归因：" + ex.getMessage());
    }

    @Test
    void parse_missingUsageRecordsZero() {
        // 个别中转站不回 usage：解析不得崩，用量记 0，烧穿判定退回"正文为空"判据③
        String body = "{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"ok\"}]}]}";
        ChatResponse response = ResponsesApiChatModel.parseResponse(body, "m");
        assertEquals("ok", response.getResult().getOutput().getText());
        assertEquals(0L, response.getMetadata().getUsage().getTotalTokens().longValue());
        assertEquals(0L, response.getMetadata().getUsage().getCompletionTokens().longValue());
    }

    @Test
    void parse_nonJsonResponseThrows() {
        assertThrows(IllegalStateException.class,
                () -> ResponsesApiChatModel.parseResponse("<html>gateway 502</html>", "m"));
    }

    @Test
    void call_enableThinkingFalseSendsReasoningNoneAndFallsBackOn400() throws Exception {
        var api = new cn.novel.yonren.domain.novel.model.valobj.StoryVO.Module.AiApi();
        api.setBaseUrl("https://api.example.com");
        api.setApiKey("sk-test");
        var selected = new cn.novel.yonren.domain.novel.model.valobj.StoryVO.Module.ChatModel();
        selected.setModel("gpt-5.2");
        selected.setEnableThinking(Boolean.FALSE);

        var capturedBodies = new java.util.ArrayList<String>();
        var callIndex = new java.util.concurrent.atomic.AtomicInteger();
        var okJson = "{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"ok\"}]}]}";
        org.springframework.http.client.ClientHttpRequestFactory factory = (uri, method) -> new org.springframework.http.client.ClientHttpRequest() {
            final java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            final org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
            @Override public org.springframework.http.HttpMethod getMethod() { return method; }
            @Override public java.net.URI getURI() { return uri; }
            @Override public java.util.Map<String, Object> getAttributes() { return new java.util.HashMap<>(); }
            @Override public org.springframework.http.HttpHeaders getHeaders() { return headers; }
            @Override public java.io.OutputStream getBody() { return baos; }
            @Override public org.springframework.http.client.ClientHttpResponse execute() {
                capturedBodies.add(baos.toString(java.nio.charset.StandardCharsets.UTF_8));
                int idx = callIndex.getAndIncrement();
                if (idx == 0) {
                    return new org.springframework.mock.http.client.MockClientHttpResponse(
                            "{\"error\":{\"message\":\"reasoning.effort 'none' is unsupported\"}}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                            org.springframework.http.HttpStatus.BAD_REQUEST);
                }
                if (idx == 1) {
                    return new org.springframework.mock.http.client.MockClientHttpResponse(
                            "{\"error\":{\"message\":\"reasoning.effort 'minimal' is unsupported\"}}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                            org.springframework.http.HttpStatus.BAD_REQUEST);
                }
                return new org.springframework.mock.http.client.MockClientHttpResponse(
                        okJson.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        org.springframework.http.HttpStatus.OK);
            }
        };

        var retry = new org.springframework.retry.support.RetryTemplate();
        var model = new ResponsesApiChatModel(api, selected, factory, retry);
        var resp = model.call(new org.springframework.ai.chat.prompt.Prompt("hello"));

        assertEquals("ok", resp.getResult().getOutput().getText());
        assertEquals(3, capturedBodies.size());
        assertTrue(capturedBodies.get(0).contains("\"effort\":\"none\""));
        assertTrue(capturedBodies.get(1).contains("\"effort\":\"minimal\""));
        org.junit.jupiter.api.Assertions.assertFalse(capturedBodies.get(2).contains("\"reasoning\""));
    }

    @Test
    void handlesEnableThinkingTrueAnd422RejectionWhileNotRetryingUnrelated400() {
        var api = new cn.novel.yonren.domain.novel.model.valobj.StoryVO.Module.AiApi();
        api.setBaseUrl("https://api.example.com");
        api.setApiKey("sk-test");
        var bodies = new java.util.ArrayList<String>();
        var attempt = new java.util.concurrent.atomic.AtomicInteger();
        var okJson = "{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"ok-true\"}]}]}";
        org.springframework.http.client.ClientHttpRequestFactory factory = (uri, method) -> new org.springframework.http.client.ClientHttpRequest() {
            final java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            final org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
            @Override public org.springframework.http.HttpMethod getMethod() { return method; }
            @Override public java.net.URI getURI() { return uri; }
            @Override public java.util.Map<String, Object> getAttributes() { return new java.util.HashMap<>(); }
            @Override public org.springframework.http.HttpHeaders getHeaders() { return headers; }
            @Override public java.io.OutputStream getBody() { return baos; }
            @Override public org.springframework.http.client.ClientHttpResponse execute() {
                bodies.add(baos.toString(java.nio.charset.StandardCharsets.UTF_8));
                if (attempt.getAndIncrement() == 0) {
                    return new org.springframework.mock.http.client.MockClientHttpResponse(
                            "{\"error\":\"reasoning.effort is unsupported\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                            org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY);
                }
                return new org.springframework.mock.http.client.MockClientHttpResponse(
                        okJson.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        org.springframework.http.HttpStatus.OK);
            }
        };
        var on = new cn.novel.yonren.domain.novel.model.valobj.StoryVO.Module.ChatModel();
        on.setModel("gpt-5.4");
        on.setEnableThinking(Boolean.TRUE);
        var modelOn = new ResponsesApiChatModel(api, on, factory, new org.springframework.retry.support.RetryTemplate());
        var resp = modelOn.call(new org.springframework.ai.chat.prompt.Prompt("hi"));
        assertEquals("ok-true", resp.getResult().getOutput().getText());
        assertEquals(2, bodies.size());
        assertTrue(bodies.get(0).contains("\"effort\":\"medium\""));
        org.junit.jupiter.api.Assertions.assertFalse(bodies.get(1).contains("\"reasoning\""));

        // temperature is unsupported 这类非 reasoning 400 错误严禁重试
        var tempAttempts = new java.util.concurrent.atomic.AtomicInteger();
        org.springframework.http.client.ClientHttpRequestFactory tempFactory = (uri, method) -> new org.springframework.http.client.ClientHttpRequest() {
            final java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            final org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
            @Override public org.springframework.http.HttpMethod getMethod() { return method; }
            @Override public java.net.URI getURI() { return uri; }
            @Override public java.util.Map<String, Object> getAttributes() { return new java.util.HashMap<>(); }
            @Override public org.springframework.http.HttpHeaders getHeaders() { return headers; }
            @Override public java.io.OutputStream getBody() { return baos; }
            @Override public org.springframework.http.client.ClientHttpResponse execute() {
                tempAttempts.incrementAndGet();
                return new org.springframework.mock.http.client.MockClientHttpResponse(
                        "{\"error\":\"temperature is unsupported for this model\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        org.springframework.http.HttpStatus.BAD_REQUEST);
            }
        };
        var off = new cn.novel.yonren.domain.novel.model.valobj.StoryVO.Module.ChatModel();
        off.setModel("gpt-5.4");
        off.setEnableThinking(Boolean.FALSE);
        var modelOff = new ResponsesApiChatModel(api, off, tempFactory,
                org.springframework.retry.support.RetryTemplate.builder().maxAttempts(1).build());
        assertThrows(
                org.springframework.web.client.RestClientResponseException.class,
                () -> modelOff.call(new org.springframework.ai.chat.prompt.Prompt("hi")));
        assertEquals(1, tempAttempts.get(), "非 reasoning 参数报错不得误重试");
    }

    @Test
    void singleAttemptNeverRetriesReasoningRejectionAndStructuredParamTakesPrecedence() {
        var api = new cn.novel.yonren.domain.novel.model.valobj.StoryVO.Module.AiApi();
        api.setBaseUrl("https://api.example.com");
        api.setApiKey("sk-test");
        var off = new cn.novel.yonren.domain.novel.model.valobj.StoryVO.Module.ChatModel();
        off.setModel("gpt-5.4");
        off.setEnableThinking(Boolean.FALSE);

        // 1) singleAttempt=true（独立路由）：即使上游 400 明确拒绝 reasoning，也只发 1 次请求，绝不 none→minimal→去除 重试 3 次
        var singleAttempts = new java.util.concurrent.atomic.AtomicInteger();
        org.springframework.http.client.ClientHttpRequestFactory singleFactory = (uri, method) -> new org.springframework.http.client.ClientHttpRequest() {
            final java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            final org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
            @Override public org.springframework.http.HttpMethod getMethod() { return method; }
            @Override public java.net.URI getURI() { return uri; }
            @Override public java.util.Map<String, Object> getAttributes() { return new java.util.HashMap<>(); }
            @Override public org.springframework.http.HttpHeaders getHeaders() { return headers; }
            @Override public java.io.OutputStream getBody() { return baos; }
            @Override public org.springframework.http.client.ClientHttpResponse execute() {
                singleAttempts.incrementAndGet();
                return new org.springframework.mock.http.client.MockClientHttpResponse(
                        "{\"error\":{\"param\":\"reasoning.effort\",\"message\":\"reasoning.effort 'none' is unsupported\"}}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        org.springframework.http.HttpStatus.BAD_REQUEST);
            }
        };
        var singleModel = new ResponsesApiChatModel(api, off, singleFactory,
                org.springframework.retry.support.RetryTemplate.builder().maxAttempts(1).build(), true);
        assertThrows(org.springframework.web.client.RestClientResponseException.class,
                () -> singleModel.call(new org.springframework.ai.chat.prompt.Prompt("adjudicate")));
        assertEquals(1, singleAttempts.get(), "singleAttempt 独立路由不得发起 3 次降级重试");

        // 2) 结构化 param=temperature 但 message 顺带提到 reasoning：普通模式也不得误重试
        var paramAttempts = new java.util.concurrent.atomic.AtomicInteger();
        org.springframework.http.client.ClientHttpRequestFactory paramFactory = (uri, method) -> new org.springframework.http.client.ClientHttpRequest() {
            final java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            final org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
            @Override public org.springframework.http.HttpMethod getMethod() { return method; }
            @Override public java.net.URI getURI() { return uri; }
            @Override public java.util.Map<String, Object> getAttributes() { return new java.util.HashMap<>(); }
            @Override public org.springframework.http.HttpHeaders getHeaders() { return headers; }
            @Override public java.io.OutputStream getBody() { return baos; }
            @Override public org.springframework.http.client.ClientHttpResponse execute() {
                paramAttempts.incrementAndGet();
                return new org.springframework.mock.http.client.MockClientHttpResponse(
                        "{\"error\":{\"param\":\"temperature\",\"message\":\"temperature is unsupported when reasoning is enabled\"}}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        org.springframework.http.HttpStatus.BAD_REQUEST);
            }
        };
        var normalModel = new ResponsesApiChatModel(api, off, paramFactory,
                org.springframework.retry.support.RetryTemplate.builder().maxAttempts(1).build(), false);
        assertThrows(org.springframework.web.client.RestClientResponseException.class,
                () -> normalModel.call(new org.springframework.ai.chat.prompt.Prompt("normal")));
        assertEquals(1, paramAttempts.get(), "结构化 param=temperature 时即使文本提到 reasoning 也禁止重试");

        // 3) 结构化 Pydantic loc=["body","reasoning","effort"] 422 报错应正常识别
        assertTrue(ResponsesApiChatModel.isReasoningRejection(422,
                "{\"detail\":[{\"loc\":[\"body\",\"reasoning\",\"effort\"],\"msg\":\"Extra inputs are not permitted\",\"type\":\"extra_forbidden\"}]}"));
        org.junit.jupiter.api.Assertions.assertFalse(ResponsesApiChatModel.isReasoningRejection(400,
                "{\"error\":{\"param\":\"temperature\",\"message\":\"temperature is unsupported when reasoning is enabled\"}}"));
    }
}
