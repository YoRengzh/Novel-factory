package cn.novel.yonren.domain.novel.service.armory.audit;

import cn.novel.yonren.domain.novel.adapter.llm.LlmGateway;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 段落信息增量审校测试：只读逐处建议、默认关闭与异常/取消契约。
 */
class ParagraphDensityAuditServiceTest {

    private LlmGateway llmGateway;
    private StoryProperties storyProperties;
    private ParagraphDensityAuditService service;

    @BeforeEach
    void setUp() {
        llmGateway = mock(LlmGateway.class);
        storyProperties = new StoryProperties();
        service = new ParagraphDensityAuditService(llmGateway, storyProperties);
    }

    @Test
    void disabledByDefault_neverCallsLlm() {
        assertFalse(storyProperties.getParagraphAudit().isEnabled(), "新链路默认关闭");
        assertTrue(service.suggest(new StoryVO.Module(), "正文内容。", 1, 0).isEmpty());
        verifyNoInteractions(llmGateway);
    }

    @Test
    void llmFailure_returnsEmptyList() {
        storyProperties.getParagraphAudit().setEnabled(true);
        when(llmGateway.complete(any(), any())).thenThrow(new RuntimeException("boom"));

        assertTrue(service.suggest(new StoryVO.Module(), "正文内容。", 1, 0).isEmpty());
    }

    @Test
    void cancellationSignalPropagates() {
        storyProperties.getParagraphAudit().setEnabled(true);
        when(llmGateway.complete(any(), any())).thenThrow(new CancellationException("cancelled"));

        assertThrows(CancellationException.class,
                () -> service.suggest(new StoryVO.Module(), "正文内容。", 1, 0));
    }

    @Test
    void suggestChecksStructuredActionAndReplacementWithoutInterpretingReason() {
        storyProperties.getParagraphAudit().setEnabled(true);
        String manuscript = "周老汉先提起湖西乱石滩的旧事。\n\n"
                + "谢云舟识海里星盘微微一颤，随手替老头添了半碗酒。\n\n"
                + "他又提起湖西乱石滩的旧事。\n\n"
                + "他又低声问了一句，把水势图折进袖口。\n\n"
                + "谢云舟把灯移到桌角。";
        when(llmGateway.complete(any(), any())).thenReturn("""
                {
                  "suggestions": [
                    {
                      "action": "KEEP",
                      "anchor": "谢云舟识海里星盘微微一颤，随手替老头添了半碗酒。",
                      "replacement": "",
                      "evidence": "周老汉先提起湖西乱石滩的旧事。",
                      "reason": "这是关键知情节点，不能删除。"
                    },
                    {
                      "action": "REWRITE",
                      "anchor": "他又低声问了一句，把水势图折进袖口。",
                      "replacement": "",
                      "evidence": "谢云舟识海里星盘微微一颤",
                      "reason": "前句已写试探动作，可略去重复提示。"
                    },
                    {
                      "action": "DELETE",
                      "anchor": "他又提起湖西乱石滩的旧事。",
                      "replacement": "",
                      "evidence": "周老汉先提起湖西乱石滩的旧事。",
                      "reason": "保留前文的交代即可，这句可整句删除。"
                    },
                    {
                      "action": "DELETE",
                      "anchor": "谢云舟把灯移到桌角。",
                      "replacement": "灯留在桌角。",
                      "evidence": "周老汉先提起湖西乱石滩的旧事。",
                      "reason": "可以缩短。"
                    },
                    {
                      "action": "REWRITE",
                      "anchor": "他又低声问了一句，把水势图折进袖口。",
                      "replacement": "他把水势图折进袖口。",
                      "evidence": "谢云舟识海里星盘微微一颤",
                      "reason": "前句已写试探动作，可略去重复提示。"
                    }
                  ]
                }
                """);

        var suggestions = service.suggest(new StoryVO.Module(), manuscript, 2, 0);

        assertEquals(2, suggestions.size());
        assertEquals("他又提起湖西乱石滩的旧事。", suggestions.get(0).anchor());
        assertEquals("", suggestions.get(0).replacement());
        assertEquals("他又低声问了一句，把水势图折进袖口。", suggestions.get(1).anchor());
        assertEquals("他把水势图折进袖口。", suggestions.get(1).replacement());
    }
}
