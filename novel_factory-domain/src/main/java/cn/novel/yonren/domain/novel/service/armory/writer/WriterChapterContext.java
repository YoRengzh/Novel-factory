package cn.novel.yonren.domain.novel.service.armory.writer;

import cn.novel.yonren.domain.novel.model.valobj.plan.FactReference;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * DIRECT 正文材料所需的确定性输入，不包含全量规划前缀。
 *
 * <p>所有文本都应是可交给正文写手的语义内容，不含审计 hash 和未来章节。事实引用与按场景定位的历史原文
 * 单独传递，由组装器按场景就近投送，避免其他场景的旧事混入当前段。
 */
public record WriterChapterContext(
        Set<FactReference> verifiedReferences,
        String characterGuidance,
        String characterFeedback,
        String edgeState,
        String continuityGuidance,
        String secrecyGuidance,
        String authorGuidance,
        String recalledMemories,
        String previousChapterTail,
        String initialStoryFacts,
        String povCharacter,
        List<String> unrevealedKeywords,
        boolean hasStateSnapshot,
        String recentSynopsis,
        Map<String, String> sceneRecalls) {

    public WriterChapterContext {
        unrevealedKeywords = unrevealedKeywords == null ? List.of() : List.copyOf(unrevealedKeywords);
        sceneRecalls = sceneRecalls == null || sceneRecalls.isEmpty() ? Map.of() : Map.copyOf(sceneRecalls);
    }

    public WriterChapterContext(Set<FactReference> verifiedReferences, String characterGuidance, String characterFeedback,
                                String edgeState, String continuityGuidance, String secrecyGuidance, String authorGuidance,
                                String recalledMemories, String previousChapterTail, String initialStoryFacts,
                                String povCharacter, List<String> unrevealedKeywords, boolean hasStateSnapshot) {
        this(verifiedReferences, characterGuidance, characterFeedback, edgeState, continuityGuidance, secrecyGuidance,
                authorGuidance, recalledMemories, previousChapterTail, initialStoryFacts, povCharacter,
                unrevealedKeywords, hasStateSnapshot, "", Map.of());
    }

    public WriterChapterContext(Set<FactReference> verifiedReferences, String characterGuidance, String characterFeedback,
                                String edgeState, String continuityGuidance, String secrecyGuidance, String authorGuidance,
                                String recalledMemories, String previousChapterTail, String initialStoryFacts,
                                String povCharacter, List<String> unrevealedKeywords) {
        this(verifiedReferences, characterGuidance, characterFeedback, edgeState, continuityGuidance, secrecyGuidance,
                authorGuidance, recalledMemories, previousChapterTail, initialStoryFacts, povCharacter,
                unrevealedKeywords, edgeState != null && edgeState.contains("【当前故事状态"), "", Map.of());
    }

    public WriterChapterContext(Set<FactReference> verifiedReferences, String characterGuidance, String characterFeedback,
                                String edgeState, String continuityGuidance, String secrecyGuidance, String authorGuidance,
                                String recalledMemories, String previousChapterTail, String initialStoryFacts,
                                String povCharacter) {
        this(verifiedReferences, characterGuidance, characterFeedback, edgeState, continuityGuidance, secrecyGuidance,
                authorGuidance, recalledMemories, previousChapterTail, initialStoryFacts, povCharacter, List.of());
    }

    public WriterChapterContext(
            Set<FactReference> verifiedReferences,
            String characterGuidance,
            String characterFeedback,
            String edgeState,
            String continuityGuidance,
            String secrecyGuidance,
            String authorGuidance,
            String recalledMemories,
            String previousChapterTail,
            String initialStoryFacts) {
        this(verifiedReferences, characterGuidance, characterFeedback, edgeState,
                continuityGuidance, secrecyGuidance, authorGuidance,
                recalledMemories, previousChapterTail, initialStoryFacts, null);
    }

    public static WriterChapterContext empty() {
        return new WriterChapterContext(Set.of(), "", "", "", "", "", "", "", "", "", null);
    }
}
