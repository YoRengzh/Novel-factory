package cn.novel.yonren.domain.novel.service.armory.quality;

import java.util.HashMap;
import java.util.Map;

/**
 * 单章内复用正文统计。分段重排、修订与候选换稿都以实际文本查找结果。
 * 实例限同一线程使用，候选生成汇合后再统计。
 */
public final class ChapterTextMetrics {
    private static final NarrativeStylePolicy.Observations EMPTY_NARRATIVE = NarrativeStylePolicy.inspect(null);
    private final Map<String, Integer> lengths = new HashMap<>();
    private final Map<String, NarrativeStylePolicy.Observations> narrative = new HashMap<>();
    private final Map<String, Integer> utterances = new HashMap<>();
    private final Map<String, Double> dialogueRatios = new HashMap<>();

    public int effectiveChars(String content) {
        return content == null ? 0 : lengths.computeIfAbsent(content, ChapterLengthPolicy::effectiveCharacterCount);
    }

    public boolean isCollapsed(String content) {
        return content != null && !content.isBlank()
                && effectiveChars(content) < ChapterLengthPolicy.COLLAPSE_FLOOR_CHARACTERS;
    }

    public NarrativeStylePolicy.Observations narrative(String content) {
        return content == null ? EMPTY_NARRATIVE : narrative.computeIfAbsent(content, NarrativeStylePolicy::inspect);
    }

    public int utteranceCount(String content) {
        return content == null ? 0 : utterances.computeIfAbsent(content, DialogueRatioPolicy::utteranceCount);
    }

    public double dialogueRatio(String content) {
        return content == null ? 0.0 : dialogueRatios.computeIfAbsent(content, DialogueRatioPolicy::ratioOf);
    }
}
