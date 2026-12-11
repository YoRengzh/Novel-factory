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
    private List<String> verifiableDetails;
    private List<ChapterSummaryEntity.StateEntry> characterStates;
    private List<ChapterSummaryEntity.StateEntry> itemStates;
    private List<ChapterSummaryEntity.StateEntry> factionStates;
    private List<ChapterSummaryEntity.SeedEntry> foreshadowSeeds;
    private List<ChapterSummaryEntity.ForeshadowResolutionClaim> foreshadowResolutionClaims;
    private String timePoint;
    private String placePoint;
    private cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock storyClock;
    private String cultivationRealm;
    private Boolean cheatMechanismUsed;
    private List<ChapterSummaryEntity.ConsistencyFact> consistencyFacts;
    private List<String> continuityConflicts;

    // 兼容旧测试或模型惯性偶发返回的字段；不在 Prompt JSON 示例中要求输出
    private List<String> foreshadowingNew;
    private List<String> foreshadowingResolved;
    private List<ChapterSummaryEntity.CharacterBeat> characterBeats;
    private List<CharacterEffect> characterEffects;

    public ChapterSummaryEntity toEntity() {
        return ChapterSummaryEntity.builder()
                .summary(summary)
                .verifiableDetails(verifiableDetails)
                .characterStates(characterStates)
                .itemStates(itemStates)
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
                .consistencyFacts(consistencyFacts)
                .continuityConflicts(continuityConflicts)
                .characterBeats(characterBeats)
                .characterEffects(characterEffects)
                .build();
    }
}
