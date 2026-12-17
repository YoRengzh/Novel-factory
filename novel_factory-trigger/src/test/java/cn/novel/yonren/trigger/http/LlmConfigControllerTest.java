package cn.novel.yonren.trigger.http;

import cn.novel.yonren.api.dto.LlmConfigDTO;
import cn.novel.yonren.api.dto.LlmConfigSaveRequestDTO;
import cn.novel.yonren.domain.novel.service.armory.LlmRuntimeConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * LLM 配置端点测试：GET 返回含场景矩阵的全量视图；PUT 保存后回全量视图；
 * reset/resetScenes 语义透传（校验在 LlmRuntimeConfig）。
 * 分层重构后：properties 已下沉 viewFull()（domain 内部注入）。
 */
class LlmConfigControllerTest {

    @Mock
    private LlmRuntimeConfig llmRuntimeConfig;

    @InjectMocks
    private LlmConfigController controller;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
    }

    @Test
    void get_returnsFullViewWithSceneMatrix() {
        LlmConfigDTO dto = new LlmConfigDTO();
        dto.setConfigured(true);
        dto.setBaseUrl("https://runtime.example.com");
        dto.setModel("runtime-model");
        dto.setHasKey(true);
        dto.setApiKeyMasked("sk-***key1");
        when(llmRuntimeConfig.viewFull()).thenReturn(dto);

        LlmConfigDTO result = controller.get();

        assertNotNull(result);
        assertTrue(result.isConfigured());
        assertEquals("https://runtime.example.com", result.getBaseUrl());
        assertEquals("sk-***key1", result.getApiKeyMasked());
        verify(llmRuntimeConfig).viewFull();
    }

    @Test
    void save_persistsThenEchoesFullView() {
        LlmConfigSaveRequestDTO request = new LlmConfigSaveRequestDTO();
        request.setBaseUrl("https://new.example.com");
        request.setApiKey("sk-new-1");
        request.setModel("new-model");
        request.setMaxTokens(2048L);
        LlmConfigDTO fullView = new LlmConfigDTO();
        fullView.setConfigured(true);
        fullView.setBaseUrl("https://new.example.com");
        fullView.setModel("new-model");
        when(llmRuntimeConfig.save(any(LlmConfigSaveRequestDTO.class))).thenReturn(new LlmConfigDTO());
        when(llmRuntimeConfig.viewFull()).thenReturn(fullView);

        LlmConfigDTO result = controller.save(request);

        assertEquals("https://new.example.com", result.getBaseUrl());
        assertEquals("new-model", result.getModel());
        verify(llmRuntimeConfig).save(request);
        // 保存后回全量视图（含场景矩阵），前端整页刷新当前生效状态
        verify(llmRuntimeConfig).viewFull();
    }

    @Test
    void settingsJsonRoundTripsChapterReadTimeout() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var request = mapper.readValue("""
                {"scenes":{"chapter-content":{"readTimeoutSeconds":120}}}
                """, LlmConfigSaveRequestDTO.class);
        assertEquals(120, request.getScenes().get("chapter-content").getReadTimeoutSeconds().intValue());
        var view = new LlmConfigDTO();
        var chapter = new LlmConfigDTO.SceneView();
        chapter.setKey("chapter-content");
        chapter.setStaticReadTimeoutSeconds(180);
        chapter.setOverrideReadTimeoutSeconds(120);
        view.setScenes(java.util.List.of(chapter));
        when(llmRuntimeConfig.viewFull()).thenReturn(view);

        var row = mapper.valueToTree(controller.save(request)).path("scenes").path(0);
        assertEquals(180, row.path("staticReadTimeoutSeconds").asInt());
        assertEquals(120, row.path("overrideReadTimeoutSeconds").asInt());
        verify(llmRuntimeConfig).save(request);
    }

    @Test
    void save_resetFlagForwardedToConfig() {
        LlmConfigSaveRequestDTO reset = new LlmConfigSaveRequestDTO();
        reset.setReset(true);
        LlmConfigDTO cleared = new LlmConfigDTO();
        cleared.setConfigured(false);
        when(llmRuntimeConfig.save(any(LlmConfigSaveRequestDTO.class))).thenReturn(cleared);
        LlmConfigDTO fullView = new LlmConfigDTO();
        fullView.setConfigured(false);
        when(llmRuntimeConfig.viewFull()).thenReturn(fullView);

        LlmConfigDTO result = controller.save(reset);

        assertFalse(result.isConfigured());
        verify(llmRuntimeConfig).save(reset);
    }

    @Test
    void get_viewFullEchoedUnchanged() {
        LlmConfigDTO dto = new LlmConfigDTO();
        when(llmRuntimeConfig.viewFull()).thenReturn(dto);

        assertSame(dto, controller.get());
    }

    // ===== 模型列表拉取端点（providers/models）=====

    @Mock
    private cn.novel.yonren.domain.novel.adapter.llm.ModelCatalogPort modelCatalogPort;

    @Test
    void fetchModels_byProviderId_usesStoredCredentials() {
        LlmRuntimeConfig.ProviderOverlay provider = new LlmRuntimeConfig.ProviderOverlay();
        provider.setBaseUrl("https://relay.example.com");
        provider.setApiKey("sk-relay");
        when(llmRuntimeConfig.providerOf("relay-a")).thenReturn(provider);
        when(modelCatalogPort.fetchModels("https://relay.example.com", "sk-relay", null))
                .thenReturn(java.util.List.of("m1", "m2"));

        java.util.List<String> result = controller.fetchModels(fetchRequest("relay-a", null, null, null));

        assertEquals(2, result.size());
        assertEquals("m1", result.get(0));
        // 拉取成功必须回写按站缓存（场景矩阵的「站名·模型」标注数据源）
        verify(llmRuntimeConfig).cacheProviderModels("relay-a", java.util.List.of("m1", "m2"));
    }

    @Test
    void fetchModels_providerProtocolPassedThrough_explicitWins() {
        LlmRuntimeConfig.ProviderOverlay provider = new LlmRuntimeConfig.ProviderOverlay();
        provider.setBaseUrl("https://claude.example.com");
        provider.setApiKey("sk-relay");
        provider.setProtocol("anthropic");
        when(llmRuntimeConfig.providerOf("claude-relay")).thenReturn(provider);
        // 未显式给协议：回退中转站存的 anthropic（决定 ModelListClient 用哪套鉴权头）
        when(modelCatalogPort.fetchModels("https://claude.example.com", "sk-relay", "anthropic"))
                .thenReturn(java.util.List.of("claude-4"));
        assertEquals(1, controller.fetchModels(fetchRequest("claude-relay", null, null, null)).size());

        // 显式协议（试连表单当前值）压过中转站存的
        when(modelCatalogPort.fetchModels("https://claude.example.com", "sk-relay", "responses"))
                .thenReturn(java.util.List.of("gpt-5"));
        assertEquals(1, controller.fetchModels(fetchRequest("claude-relay", null, null, "responses")).size());
    }

    @Test
    void fetchModels_manualTestWithoutProvider_doesNotCache() {
        when(modelCatalogPort.fetchModels("https://manual.example.com", null, null))
                .thenReturn(java.util.List.of("m"));

        controller.fetchModels(fetchRequest(null, "https://manual.example.com", null, null));

        verify(llmRuntimeConfig, org.mockito.Mockito.never()).cacheProviderModels(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    void fetchModels_explicitBaseUrlWinsWithProviderKey() {
        LlmRuntimeConfig.ProviderOverlay provider = new LlmRuntimeConfig.ProviderOverlay();
        provider.setBaseUrl("https://relay.example.com");
        provider.setApiKey("sk-relay");
        when(llmRuntimeConfig.providerOf("relay-a")).thenReturn(provider);
        when(modelCatalogPort.fetchModels("https://manual.example.com", "sk-relay", null))
                .thenReturn(java.util.List.of("m"));

        // 试连语义：显式地址 + 中转站存的密钥（保存前用表单当前值探测）
        java.util.List<String> result = controller.fetchModels(
                fetchRequest("relay-a", "https://manual.example.com", null, null));

        assertEquals(1, result.size());
    }

    @Test
    void fetchModels_unknownProvider_404() {
        when(llmRuntimeConfig.providerOf("missing")).thenReturn(null);

        org.springframework.web.server.ResponseStatusException ex = assertThrows(
                org.springframework.web.server.ResponseStatusException.class,
                () -> controller.fetchModels(fetchRequest("missing", null, null, null)));
        assertEquals(org.springframework.http.HttpStatus.NOT_FOUND, ex.getStatusCode());
    }

    @Test
    void fetchModels_withoutBaseUrl_400() {
        org.springframework.web.server.ResponseStatusException ex = assertThrows(
                org.springframework.web.server.ResponseStatusException.class,
                () -> controller.fetchModels(fetchRequest(null, "  ", null, null)));
        assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, ex.getStatusCode());
    }

    private static cn.novel.yonren.api.dto.ModelFetchRequestDTO fetchRequest(
            String providerId, String baseUrl, String apiKey, String protocol) {
        cn.novel.yonren.api.dto.ModelFetchRequestDTO req = new cn.novel.yonren.api.dto.ModelFetchRequestDTO();
        req.setProviderId(providerId);
        req.setBaseUrl(baseUrl);
        req.setApiKey(apiKey);
        req.setProtocol(protocol);
        return req;
    }
}
