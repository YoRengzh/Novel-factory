package cn.novel.yonren.types.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonParseFallbackTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void parse_validJsonParsesDirectly() {
        String raw = "{\"chapters\":[{\"chapterNo\":1,\"title\":\"标题\"}]}";

        JsonNode result = JsonParseFallback.parse(raw, JsonParseFallbackTest::parseTree);

        assertNotNull(result);
        assertTrue(result.has("chapters"));
    }

    @Test
    void parse_repairsDanglingComma() {
        String bad = "{\"issues\":[{\"dimension\":\"aesthetic\",\"severity\":\"MINOR\",\"evidence\":\"原文\",\"description\":\"AI味\",\"suggestion\":\"改\"},]}";

        JsonNode result = JsonParseFallback.parse(bad, JsonParseFallbackTest::parseTree);

        assertNotNull(result);
        assertTrue(result.has("issues"));
    }

    @Test
    void parse_stripsMarkdownFence() {
        String raw = "```json\n{\"summary\":\"剧情。\"}\n```";

        JsonNode result = JsonParseFallback.parse(raw, JsonParseFallbackTest::parseTree);

        assertNotNull(result);
        assertEquals("剧情。", result.get("summary").asText());
    }

    @Test
    void parse_returnsNullOnGarbage() {
        assertNull(JsonParseFallback.parse("不是 JSON", JsonParseFallbackTest::parseTree));
    }

    @Test
    void parse_returnsNullOnNullAndBlank() {
        assertNull(JsonParseFallback.parse(null, JsonParseFallbackTest::parseTree));
        assertNull(JsonParseFallback.parse("   ", JsonParseFallbackTest::parseTree));
    }

    @Test
    void parse_repairsInteriorQuotesInStringValues() {
        // 模拟 glm-4-air 在 keyEvents 里输出裸引号的故障模式
        String bad = "{\"chapters\":[{\"chapterNo\":1,\"title\":\"青崖蒙冤\","
                + "\"keyEvents\":[\"对方提及\"照雪计划\"\"," + "\"断刀发出微弱震动\"]}]}";

        JsonNode result = JsonParseFallback.parse(bad, JsonParseFallbackTest::parseTree);

        assertNotNull(result);
        assertEquals("对方提及\"照雪计划\"",
                result.get("chapters").get(0).get("keyEvents").get(0).asText());
    }

    @Test
    void parse_repairsCommaInKeyAndInteriorQuotesTogether() {
        // 实测故障：键名吞逗号（"title,"身世"）+ 值内裸引号同时出现
        String bad = "{\"chapters\":[{\"chapterNo\":8,\"title,\"身世\",\"goal\":\"追查身世\","
                + "\"keyEvents\":[\"提及\"寒江令\"\"]}]}";

        JsonNode result = JsonParseFallback.parse(bad, JsonParseFallbackTest::parseTree);

        assertNotNull(result);
        JsonNode chapter = result.get("chapters").get(0);
        assertEquals("身世", chapter.get("title").asText());
        assertEquals("提及\"寒江令\"", chapter.get("keyEvents").get(0).asText());
    }

    @ParameterizedTest
    @ValueSource(strings = {"content", "章节内容_2", "𠮷名", "re\u0301sume\u0301"})
    void parse_recoversDamagedIdentifierKeyAfterStringFieldWithoutMergingValues(String key) {
        String bad = "{\"title\":\"alpha\",\"" + key + ",\"beta\"}";

        JsonNode result = JsonParseFallback.parse(bad, JsonParseFallbackTest::parseTree);

        assertNotNull(result);
        assertEquals(2, result.size());
        assertEquals("alpha", result.path("title").asText());
        assertEquals("beta", result.path(key).asText());
    }

    @Test
    void parse_repairsCommaSeparatedQuotedSnippetsInsideObjectValue() {
        String bad = """
                {
                  "issues": [
                    {
                      "dimension": "aesthetic",
                      "severity": "MINOR",
                      "evidence": "不是渗，是涌。","不是散，是裂。""不是血，是雾气凝的。""不是问。",
                      "description": "全章"不是X，是Y"定义句式出现约十处，建议删减。",
                      "suggestion": "改用直接描写。"
                    }
                  ],
                  "tags": ["冷峻", "悬疑"]
                }
                """;

        JsonNode result = JsonParseFallback.parse(bad, JsonParseFallbackTest::parseTree);

        assertNotNull(result);
        JsonNode issue = result.get("issues").get(0);
        assertTrue(issue.get("evidence").asText().contains("不是渗，是涌。"));
        assertTrue(issue.get("evidence").asText().contains("不是散，是裂。"));
        assertTrue(issue.get("description").asText().contains("\"不是X，是Y\""));
        assertEquals(2, result.get("tags").size());
    }

    @Test
    void parseComplete_stripsUppercaseFenceAndPrefixBeforeCodeFenceWithoutBalancingTruncatedJson() {
        JsonNode upper = JsonParseFallback.parseComplete("```JSON\n{\"issues\":[]}\n```", JsonParseFallbackTest::parseTree);
        assertNotNull(upper);
        assertTrue(upper.get("issues").isArray());

        JsonNode prefixed = JsonParseFallback.parseComplete("审校结果如下：\n```json\n{\"issues\":[]}\n```", JsonParseFallbackTest::parseTree);
        assertNotNull(prefixed);
        assertTrue(prefixed.get("issues").isArray());

        assertNull(JsonParseFallback.parseComplete("输出如下：\n```json\n{\"issues\":[\n```", JsonParseFallbackTest::parseTree));
    }

    @Test
    void parse_supportsTypedTarget() {
        String raw = "{\"chapterNo\":1,\"title\":\"标题\",\"content\":\"正文\"}";

        Chapter chapter = JsonParseFallback.parse(raw, text -> {
            try {
                return MAPPER.readValue(text, Chapter.class);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        assertNotNull(chapter);
        assertEquals("标题", chapter.title);
    }

    private static JsonNode parseTree(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public static class Chapter {
        public int chapterNo;
        public String title;
        public List<String> keyEvents;
    }

}
