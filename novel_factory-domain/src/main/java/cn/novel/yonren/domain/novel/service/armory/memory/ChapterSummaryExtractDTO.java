package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.List;

/**
 * 章节摘要专用提取 DTO：仅向模型暴露必要提取字段，彻底屏蔽 {@link ChapterSummaryEntity} 上 27 个
 * 内部机械/审校/挂起/裁决字段（原本通过 BeanOutputConverter 注入了 13,703 字符垃圾 Schema）。
 * 同时保留少量可选兼容字段用于反序列化历史格式测试样本。
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class ChapterSummaryExtractDTO {

    private String summary;
    private ChapterSummaryEntity.StoryStateSnapshot stateSnapshot;
    private List<String> verifiableDetails;
    private List<ChapterSummaryEntity.StateEntry> characterStates;
    private List<ItemState> itemStates;
    private List<ChapterSummaryEntity.StateEntry> factionStates;
    private List<ChapterSummaryEntity.SeedEntry> foreshadowSeeds;
    private List<ChapterSummaryEntity.ForeshadowResolutionClaim> foreshadowResolutionClaims;
    private String timePoint;
    private String timePointScope;
    private String timePointEvidence;
    private String placePoint;
    private cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock storyClock;
    private String cultivationRealm;
    private Boolean cheatMechanismUsed;
    private String cheatMechanismEvidence;
    private List<ChapterSummaryEntity.ConsistencyFact> consistencyFacts;
    private List<String> continuityConflicts;

    // 兼容旧测试或模型惯性偶发返回的字段；不在 Prompt JSON 示例中要求输出
    private List<String> foreshadowingNew;
    private List<String> foreshadowingResolved;
    private List<ChapterSummaryEntity.CharacterBeat> characterBeats;
    private List<CharacterEffect> characterEffects;

    /**
     * 物品状态提取项：在通用状态条目基础上允许模型显式声明历史物品身份引用。
     * priorName 指向已确认物品，transition 表达 CONTINUED/CHANGED/CONFLICT；
     * 二者缺省即旧格式，按既有名称键照旧处理，不做近似合并。
     */
    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ItemState {
        private String name;
        private String status;
        private String evidence;
        private String priorName;
        private String transition;
        /** 可选窄范围结构化属性变化（HOLDING / LOCATION / AVAILABILITY），供后续事实增量准入，不强填。 */
        private String attribute;
        private String attributeValue;
        private String relatedEntity;
        private String operation;
        private String attribution;
        private CharacterEffect.EvidenceSupport evidenceSupport;

        public ChapterSummaryEntity.StateEntry toEntry() {
            return new ChapterSummaryEntity.StateEntry(name, status, evidence, null, null, evidenceSupport);
        }
    }

    ChapterSummaryEntity toEntity(List<ChapterSummaryEntity> history, int chapterNo) {
        var result = ChapterSummaryEntity.builder()
                .summary(summary)
                .stateSnapshot(stateSnapshot)
                .verifiableDetails(verifiableDetails)
                .characterStates(characterStates)
                .factionStates(factionStates)
                .foreshadowingNew(foreshadowingNew)
                .foreshadowSeeds(foreshadowSeeds)
                .foreshadowingResolved(foreshadowingResolved)
                .foreshadowResolutionClaims(foreshadowResolutionClaims)
                .timePoint(timePoint)
                .placePoint(placePoint)
                .storyClock(storyClock)
                .cultivationRealm(cultivationRealm)
                .cheatMechanismUsed(cheatMechanismUsed)
                .cheatMechanismEvidence(cheatMechanismEvidence)
                .consistencyFacts(consistencyFacts)
                .continuityConflicts(continuityConflicts)
                .characterBeats(characterBeats)
                .characterEffects(characterEffects)
                .build();
        ItemStateBinding.bind(result, itemStates, history, chapterNo);
        return result;
    }
}
