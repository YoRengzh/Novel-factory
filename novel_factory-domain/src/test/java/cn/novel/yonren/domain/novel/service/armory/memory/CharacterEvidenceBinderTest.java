package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.BeatAttribution;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.BeatField;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.BeatFieldSupport;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.CharacterBeat;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.Attribution;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.EvidenceSupport;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.Kind;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect.State;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CharacterEvidenceBinderTest {

    @Test
    void bindsEffectsAndBeatFieldsTogetherAndIsolatesStrictOrMissingSupport() {
        String text = "沈砚决定当场公开旧账本。林青说：“我明天去核查。”";
        ChapterManuscript manuscript = new ChapterManuscript(1, "决断", text);

        CharacterEffect explicitEffect = new CharacterEffect(
                "沈砚", Kind.DECISION, "公开旧账本", State.ESTABLISHED, "当场公开旧账本",
                "沈砚决定当场公开旧账本。", "正文明确描写", null,
                "fake-char-id", "fake-fact-id", "fake-effect-id", 99, "wrong-hash",
                new EvidenceSupport(1, Attribution.EXPLICIT_NARRATION, "沈砚",
                        "沈砚决定当场公开旧账本。", 999, null, null, null, "FAKE"));
        CharacterEffect looseEffect = new CharacterEffect(
                "林青", Kind.INTENT, "明天核查", State.INTENDED, "明天去核查",
                "林青说：“我明天去核查。”", "对话表达", null);

        CharacterBeat validBeat = new CharacterBeat("林青", null, null, null, null,
                "去核查", null);
        validBeat.setSupport(Map.of(BeatField.nextIntent,
                new BeatFieldSupport(BeatAttribution.DIRECT_STATEMENT, "林青说：“我明天去核查。”", null, null)));

        CharacterBeat unverifiedBeat = new CharacterBeat("周贵", null, "私下销毁收据", null, null, null, "旧引文");

        ChapterSummaryEntity summary = ChapterSummaryEntity.builder()
                .chapterNo(1)
                .manuscriptHash(manuscript.hash())
                .characterEffects(List.of(explicitEffect, looseEffect))
                .characterBeats(List.of(validBeat, unverifiedBeat))
                .build();

        CharacterEvidenceBinder.sanitizeModelSuppliedCharacterFields(summary);
        CharacterBeatEvidencePolicy.sanitizeNewObservations(summary, manuscript);
        var result = CharacterEvidenceBinder.bind(summary, manuscript, List.of(), true);

        assertEquals(2, result.effectsInput());
        assertEquals(1, result.effectsAccepted());
        assertEquals(1, result.effectsPending());
        assertEquals(1, result.beatFieldsAccepted());
        assertEquals(1, result.beatFieldsPending());
        assertTrue(result.strictSupport());

        assertEquals(1, summary.getCharacterEffects().size());
        assertNotEquals("fake-fact-id", summary.getCharacterEffects().get(0).factId());
        assertEquals(manuscript.hash(), summary.getCharacterEffects().get(0).manuscriptHash());
        assertEquals(1, summary.getPendingCharacterEffects().size());
        assertEquals("林青", summary.getPendingCharacterEffects().get(0).character());
        assertNull(unverifiedBeat.getDecision());
        assertNotNull(unverifiedBeat.getPendingFields());
    }
}
