package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 统一人物证据绑定入口：正常生成、编辑回流与旁路观测共用同一套状态增量与字段观察绑定口径，
 * 避免两路只绑定一半或身份/证据校验标准分裂。
 */
@Slf4j
public final class CharacterEvidenceBinder {

    private CharacterEvidenceBinder() {
    }

    /** 本次人物证据绑定与隔离的诊断统计。 */
    public record BindingResult(
            int effectsInput,
            int effectsAccepted,
            int effectsPending,
            int beatFieldsAccepted,
            int beatFieldsPending,
            boolean strictSupport) {
        public static final BindingResult EMPTY = new BindingResult(0, 0, 0, 0, 0, false);
    }

    /**
     * 先绑定 {@link CharacterEffect} 权威状态，再绑定 {@link ChapterSummaryEntity.CharacterBeat} 字段观察，
     * 返回完整绑定/隔离计数供观测与诊断。
     */
    public static BindingResult bind(ChapterSummaryEntity summary, ChapterManuscript manuscript,
                                     List<ChapterSummaryEntity> history, boolean strictSupport) {
        if (summary == null) {
            return BindingResult.EMPTY;
        }
        Objects.requireNonNull(manuscript, "manuscript");
        int effectsInput = summary.getCharacterEffects() == null ? 0 : summary.getCharacterEffects().size();
        CharacterStateProjector.bind(summary, manuscript, history, strictSupport);
        CharacterBeatEvidencePolicy.bind(summary, manuscript, history);

        int effectsAccepted = summary.getCharacterEffects() == null ? 0 : summary.getCharacterEffects().size();
        int effectsPending = summary.getPendingCharacterEffects() == null ? 0 : summary.getPendingCharacterEffects().size();
        int beatFieldsAccepted = 0;
        int beatFieldsPending = 0;
        if (summary.getCharacterBeats() != null) {
            for (ChapterSummaryEntity.CharacterBeat beat : summary.getCharacterBeats()) {
                if (beat == null) {
                    continue;
                }
                if (beat.getSupport() != null) {
                    beatFieldsAccepted += beat.getSupport().size();
                }
                if (beat.getPendingFields() != null) {
                    beatFieldsPending += beat.getPendingFields().size();
                }
            }
        }
        if (effectsInput > 0 || effectsPending > 0 || beatFieldsAccepted > 0 || beatFieldsPending > 0) {
            log.info("人物证据绑定完成：chapterNo={}, strictSupport={}, effects={}/{}(pending={}), beatFields={}(pending={})",
                    manuscript.chapterNo(), strictSupport, effectsAccepted, effectsInput,
                    effectsPending, beatFieldsAccepted, beatFieldsPending);
        }
        return new BindingResult(effectsInput, effectsAccepted, effectsPending,
                beatFieldsAccepted, beatFieldsPending, strictSupport);
    }

    /**
     * 剥离模型私自填写的内部身份与版本字段（characterId/factId/effectId/chapterNo/manuscriptHash/order/verification），
     * 确保所有权威标识只由本地程序重算。
     */
    public static CharacterEffect stripModelSuppliedIds(CharacterEffect effect) {
        if (effect == null) {
            return null;
        }
        CharacterEffect.EvidenceSupport support = effect.evidenceSupport();
        CharacterEffect.EvidenceSupport cleanSupport = support == null ? null
                : new CharacterEffect.EvidenceSupport(
                        support.version(),
                        support.attribution(),
                        support.subject(),
                        support.context(),
                        null,
                        support.supportRefs(),
                        support.scope(),
                        support.target(),
                        null);
        return new CharacterEffect(
                effect.character(),
                effect.kind(),
                effect.key(),
                effect.state(),
                effect.value(),
                effect.evidence(),
                effect.acquisition(),
                effect.referenceId(),
                cleanSupport);
    }

    /**
     * 清理新抽取摘要中模型自报的人物身份字段（仅供新抽取路径，不影响已绑定的历史记录）。
     */
    public static void sanitizeModelSuppliedCharacterFields(ChapterSummaryEntity summary) {
        if (summary == null || summary.getCharacterEffects() == null || summary.getCharacterEffects().isEmpty()) {
            return;
        }
        List<CharacterEffect> cleaned = new ArrayList<>(summary.getCharacterEffects().size());
        for (CharacterEffect effect : summary.getCharacterEffects()) {
            if (effect != null) {
                cleaned.add(stripModelSuppliedIds(effect));
            }
        }
        summary.setCharacterEffects(cleaned);
    }
}
