package cn.novel.yonren.infrastructure.gateway.chatgpt;

import cn.novel.yonren.domain.novel.adapter.llm.ChatGptGateway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class OpenAiChatGptGatewayTest {

    @TempDir
    Path tmp;

    @Test
    void beginAuthorization_buildsOfficialPkceFlowAndKeepsStableHostId() {
        Path credentials = tmp.resolve("chatgpt-auth.json");
        String callback = "http://127.0.0.1:8081/api/auth/chatgpt/callback";
        OpenAiChatGptGateway first = new OpenAiChatGptGateway(credentials, mock(HttpClient.class));

        ChatGptGateway.Authorization authorization = first.beginAuthorization(callback);
        Map<String, String> query = query(URI.create(authorization.url()));

        assertEquals("https", URI.create(authorization.url()).getScheme());
        assertEquals("auth.openai.com", URI.create(authorization.url()).getHost());
        assertEquals("dynamic_agent_client", query.get("client_id"));
        assertEquals(callback, query.get("redirect_uri"));
        assertEquals("S256", query.get("code_challenge_method"));
        assertEquals("https://api.openai.com/v1", query.get("resource"));
        assertTrue(query.get("scope").contains("chatgpt.tokens.use.direct"));
        assertTrue(query.get("ext_agent_host_id").startsWith("urn:uuid:"));
        assertTrue(query.get("state").length() >= 32);
        assertTrue(query.get("nonce").length() >= 32);

        OpenAiChatGptGateway relaunched = new OpenAiChatGptGateway(credentials, mock(HttpClient.class));
        Map<String, String> second = query(URI.create(relaunched.beginAuthorization(callback).url()));
        assertEquals(query.get("ext_agent_host_id"), second.get("ext_agent_host_id"));
    }

    @Test
    void beginAuthorization_rejectsNonLoopbackCallback() {
        OpenAiChatGptGateway gateway = new OpenAiChatGptGateway(
                tmp.resolve("chatgpt-auth.json"), mock(HttpClient.class));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> gateway.beginAuthorization("http://localhost:8081/api/auth/chatgpt/callback"));

        assertEquals("ChatGPT OAuth 回调必须使用 http://127.0.0.1:<port>/api/auth/chatgpt/callback", error.getMessage());
    }

    @Test
    void status_restoresPersistedTokenExpiryAcrossRelaunch() throws Exception {
        Path credentials = tmp.resolve("chatgpt-auth.json");
        Files.writeString(credentials, """
                {"extAgentHostId":"urn:uuid:11111111-1111-1111-1111-111111111111","credentials":{
                  "clientId":"oaiapp_test","email":"reader@example.com","accessToken":"access",
                  "refreshToken":"refresh","expiresAt":"2099-01-02T03:04:05Z"
                }}
                """, StandardCharsets.UTF_8);

        ChatGptGateway.AuthStatus status = new OpenAiChatGptGateway(
                credentials, mock(HttpClient.class)).status();

        assertTrue(status.authorized());
        assertEquals("reader@example.com", status.email());
        assertEquals("2099-01-02T03:04:05Z", status.expiresAt().toString());
    }

    private static Map<String, String> query(URI uri) {
        return Arrays.stream(uri.getRawQuery().split("&"))
                .map(part -> part.split("=", 2))
                .collect(Collectors.toMap(parts -> decode(parts[0]), parts -> decode(parts[1])));
    }

    private static String decode(String value) {
        return java.net.URLDecoder.decode(value, java.nio.charset.StandardCharsets.UTF_8);
    }

    @Test
    @SuppressWarnings("unchecked")
    void complete_enableThinkingFalseSendsReasoningNoneAndFallsBackOn400() throws Exception {
        Path credentials = tmp.resolve("chatgpt-auth.json");
        Files.writeString(credentials, """
                {"extAgentHostId":"urn:uuid:11111111-1111-1111-1111-111111111111","credentials":{
                  "clientId":"oaiapp_test","email":"reader@example.com","accessToken":"access",
                  "refreshToken":"refresh","expiresAt":"2099-01-02T03:04:05Z"
                }}
                """, StandardCharsets.UTF_8);

        var http = mock(HttpClient.class);
        var capturedBodies = new java.util.ArrayList<String>();
        var seq = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.when(http.send(org.mockito.ArgumentMatchers.any(java.net.http.HttpRequest.class),
                org.mockito.ArgumentMatchers.any(java.net.http.HttpResponse.BodyHandler.class))).thenAnswer(inv -> {
            java.net.http.HttpRequest req = inv.getArgument(0);
            var sub = new java.util.concurrent.Flow.Subscriber<java.nio.ByteBuffer>() {
                final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                @Override public void onSubscribe(java.util.concurrent.Flow.Subscription s) { s.request(Long.MAX_VALUE); }
                @Override public void onNext(java.nio.ByteBuffer item) {
                    byte[] arr = new byte[item.remaining()];
                    item.get(arr);
                    out.writeBytes(arr);
                }
                @Override public void onError(Throwable throwable) {}
                @Override public void onComplete() {}
            };
            req.bodyPublisher().ifPresent(p -> p.subscribe(sub));
            capturedBodies.add(sub.out.toString(StandardCharsets.UTF_8));
            int i = seq.getAndIncrement();
            var resp = mock(java.net.http.HttpResponse.class);
            if (i == 0) {
                org.mockito.Mockito.when(resp.statusCode()).thenReturn(400);
                org.mockito.Mockito.when(resp.body()).thenReturn(new java.io.ByteArrayInputStream(
                        "{\"error\":\"reasoning.effort none is unsupported\"}".getBytes(StandardCharsets.UTF_8)));
            } else {
                org.mockito.Mockito.when(resp.statusCode()).thenReturn(200);
                String sse = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"done\"}\n\n"
                        + "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"usage\":{\"input_tokens\":1,\"output_tokens\":2,\"total_tokens\":3}}}\n\n";
                org.mockito.Mockito.when(resp.body()).thenReturn(new java.io.ByteArrayInputStream(
                        sse.getBytes(StandardCharsets.UTF_8)));
            }
            return resp;
        });

        var gateway = new OpenAiChatGptGateway(credentials, http);
        var result = gateway.complete("gpt-5.2", "sys", "usr", Boolean.FALSE);

        assertEquals("done", result.content());
        assertEquals(2, capturedBodies.size());
        assertTrue(capturedBodies.get(0).contains("\"effort\":\"none\""));
        assertTrue(capturedBodies.get(1).contains("\"effort\":\"minimal\""));
    }

    @Test
    @SuppressWarnings("unchecked")
    void handlesEnableThinkingTrue422DowngradeAndDoesNotRetryTemperatureUnsupported() throws Exception {
        Path credentials = tmp.resolve("auth-422.json");
        Files.writeString(credentials, """
                {"credentials":{"accessToken":"valid-token","refreshToken":"rt","expiresAt":"2099-01-01T00:00:00Z","clientId":"cid"}}
                """);
        var http = mock(HttpClient.class);
        var sent = new java.util.ArrayList<String>();
        var seq = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.when(http.send(org.mockito.ArgumentMatchers.any(java.net.http.HttpRequest.class),
                org.mockito.ArgumentMatchers.any(java.net.http.HttpResponse.BodyHandler.class))).thenAnswer(inv -> {
            java.net.http.HttpRequest req = inv.getArgument(0);
            var collector = new java.io.ByteArrayOutputStream();
            req.bodyPublisher().orElseThrow().subscribe(new java.util.concurrent.Flow.Subscriber<>() {
                @Override public void onSubscribe(java.util.concurrent.Flow.Subscription s) { s.request(Long.MAX_VALUE); }
                @Override public void onNext(java.nio.ByteBuffer item) { byte[] b = new byte[item.remaining()]; item.get(b); collector.writeBytes(b); }
                @Override public void onError(Throwable t) {}
                @Override public void onComplete() {}
            });
            sent.add(collector.toString(StandardCharsets.UTF_8));
            int n = seq.getAndIncrement();
            var resp = mock(java.net.http.HttpResponse.class);
            if (n == 0) {
                org.mockito.Mockito.when(resp.statusCode()).thenReturn(422);
                org.mockito.Mockito.when(resp.body()).thenReturn(new java.io.ByteArrayInputStream(
                        "{\"error\":\"reasoning effort medium is unsupported\"}".getBytes(StandardCharsets.UTF_8)));
            } else if (n == 1) {
                org.mockito.Mockito.when(resp.statusCode()).thenReturn(200);
                String sse = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"ok-on\"}\n\n"
                        + "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"usage\":{\"input_tokens\":1,\"output_tokens\":2,\"total_tokens\":3}}}\n\n";
                org.mockito.Mockito.when(resp.body()).thenReturn(new java.io.ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)));
            } else {
                org.mockito.Mockito.when(resp.statusCode()).thenReturn(400);
                org.mockito.Mockito.when(resp.body()).thenReturn(new java.io.ByteArrayInputStream(
                        "{\"error\":\"temperature is unsupported\"}".getBytes(StandardCharsets.UTF_8)));
            }
            return resp;
        });

        var gateway = new OpenAiChatGptGateway(credentials, http);
        var ok = gateway.complete("gpt-5.4", "sys", "usr", Boolean.TRUE);
        assertEquals("ok-on", ok.content());
        assertEquals(2, sent.size());
        assertTrue(sent.get(0).contains("\"effort\":\"medium\""));
        org.junit.jupiter.api.Assertions.assertFalse(sent.get(1).contains("\"reasoning\""));

        assertThrows(IllegalStateException.class,
                () -> gateway.complete("gpt-5.4", "sys", "usr", Boolean.FALSE));
        assertEquals(3, sent.size(), "temperature unsupported 不应重试");
    }

    @Test
    @SuppressWarnings("unchecked")
    void doesNotRetryWhenStructuredParamIsTemperatureDespiteMentioningReasoning() throws Exception {
        Path credentials = tmp.resolve("auth-param-temp.json");
        Files.writeString(credentials, """
                {"credentials":{"accessToken":"valid-token","refreshToken":"rt","expiresAt":"2099-01-01T00:00:00Z","clientId":"cid"}}
                """);
        var http = mock(HttpClient.class);
        var sentCount = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.when(http.send(org.mockito.ArgumentMatchers.any(java.net.http.HttpRequest.class),
                org.mockito.ArgumentMatchers.any(java.net.http.HttpResponse.BodyHandler.class))).thenAnswer(inv -> {
            sentCount.incrementAndGet();
            var resp = mock(java.net.http.HttpResponse.class);
            org.mockito.Mockito.when(resp.statusCode()).thenReturn(400);
            org.mockito.Mockito.when(resp.body()).thenReturn(new java.io.ByteArrayInputStream(
                    "{\"error\":{\"param\":\"temperature\",\"message\":\"temperature is unsupported when reasoning is enabled\"}}"
                            .getBytes(StandardCharsets.UTF_8)));
            return resp;
        });

        var gateway = new OpenAiChatGptGateway(credentials, http);
        assertThrows(IllegalStateException.class,
                () -> gateway.complete("gpt-5.4", "sys", "usr", Boolean.FALSE));
        assertEquals(1, sentCount.get(), "param=temperature 即使错误文案含 reasoning 也严禁触发重发");
    }
}
