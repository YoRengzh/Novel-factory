package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ItemStateBindingTest {

    private ChapterSummaryExtractDTO.ItemState item(String name, String status, String evidence,
                                                   String priorName, String transition) {
        ChapterSummaryExtractDTO.ItemState i = new ChapterSummaryExtractDTO.ItemState();
        i.setName(name);
        i.setStatus(status);
        i.setEvidence(evidence);
        i.setPriorName(priorName);
        i.setTransition(transition);
        return i;
    }

    private ChapterSummaryEntity historyItem(String name) {
        ChapterSummaryEntity h = new ChapterSummaryEntity();
        List<ChapterSummaryEntity.StateEntry> states = new ArrayList<>();
        states.add(new ChapterSummaryEntity.StateEntry(name, "old", "ev"));
        h.setChapterNo(1);
        h.setItemStates(states);
        return h;
    }

    @Test
    void sameItemRenamedUsesPriorName() {
        ChapterSummaryEntity s = new ChapterSummaryEntity();
        List<ChapterSummaryEntity> history = List.of(historyItem("旧剑"));
        List<ChapterSummaryExtractDTO.ItemState> items = List.of(
                item("新剑", "锋利", "ev", "旧剑", "CHANGED"));

        ItemStateBinding.bind(s, items, history, 6);

        assertEquals(1, s.getItemStates().size());
        assertEquals("旧剑", s.getItemStates().get(0).getName());
        assertTrue(s.getContinuityConflicts() == null || s.getContinuityConflicts().isEmpty());
    }

    @Test
    void differentItemSimilarNameNotMerged() {
        ChapterSummaryEntity s = new ChapterSummaryEntity();
        List<ChapterSummaryEntity> history = List.of(historyItem("长剑"));
        List<ChapterSummaryExtractDTO.ItemState> items = List.of(
                item("长剑二号", "新", "ev", null, null));

        ItemStateBinding.bind(s, items, history, 6);

        assertEquals(1, s.getItemStates().size());
        assertEquals("长剑二号", s.getItemStates().get(0).getName());
    }

    @Test
    void historyPrefixCrossOverrideRejected() {
        ChapterSummaryEntity s = new ChapterSummaryEntity();
        List<ChapterSummaryEntity> history = List.of(historyItem("剑"), historyItem("剑鞘"));
        List<ChapterSummaryExtractDTO.ItemState> items = List.of(
                item("剑鞘", "x", "ev", "剑", "CHANGED"));

        ItemStateBinding.bind(s, items, history, 6);

        assertEquals(0, s.getItemStates().size());
        assertTrue(s.getContinuityConflicts() != null && !s.getContinuityConflicts().isEmpty());
    }

    @Test
    void invalidPriorNameNotBooked() {
        ChapterSummaryEntity s = new ChapterSummaryEntity();
        List<ChapterSummaryEntity> history = List.of(historyItem("旧剑"));
        List<ChapterSummaryExtractDTO.ItemState> items = List.of(
                item("新剑", "锋利", "ev", "不存在", "CHANGED"));

        ItemStateBinding.bind(s, items, history, 6);

        assertEquals(0, s.getItemStates().size());
        assertTrue(s.getContinuityConflicts() != null && !s.getContinuityConflicts().isEmpty());
    }

    @Test
    void validChangeAccepted() {
        ChapterSummaryEntity s = new ChapterSummaryEntity();
        List<ChapterSummaryEntity> history = List.of(historyItem("旧剑"));
        List<ChapterSummaryExtractDTO.ItemState> items = List.of(
                item("旧剑", "断", "ev", null, "CHANGED"));

        ItemStateBinding.bind(s, items, history, 6);

        assertEquals(1, s.getItemStates().size());
        assertEquals("断", s.getItemStates().get(0).getStatus());
    }

    @Test
    void conflictQuarantined() {
        ChapterSummaryEntity s = new ChapterSummaryEntity();
        List<ChapterSummaryEntity> history = List.of(historyItem("旧剑"));
        List<ChapterSummaryExtractDTO.ItemState> items = List.of(
                item("旧剑", "断", "ev", null, "CONFLICT"));

        ItemStateBinding.bind(s, items, history, 6);

        assertEquals(0, s.getItemStates().size());
        assertTrue(s.getContinuityConflicts() != null && !s.getContinuityConflicts().isEmpty());
    }

    @Test
    void invalidTransitionNotBooked() {
        ChapterSummaryEntity s = new ChapterSummaryEntity();
        List<ChapterSummaryEntity> history = List.of(historyItem("旧剑"));
        List<ChapterSummaryExtractDTO.ItemState> items = List.of(
                item("旧剑", "断", "ev", null, "BROKEN"));

        ItemStateBinding.bind(s, items, history, 6);

        assertEquals(0, s.getItemStates().size());
        assertTrue(s.getContinuityConflicts() != null && !s.getContinuityConflicts().isEmpty());
    }

    @Test
    void oldFormatWithoutTransitionCompatible() {
        ChapterSummaryEntity s = new ChapterSummaryEntity();
        List<ChapterSummaryEntity> history = List.of(historyItem("旧剑"));
        List<ChapterSummaryExtractDTO.ItemState> items = List.of(
                item("旧剑", "完好", "ev", null, null));

        ItemStateBinding.bind(s, items, history, 6);

        assertEquals(1, s.getItemStates().size());
        assertEquals("完好", s.getItemStates().get(0).getStatus());
    }

    @Test
    void duplicateTargetQuarantined() {
        ChapterSummaryEntity s = new ChapterSummaryEntity();
        List<ChapterSummaryEntity> history = List.of(historyItem("旧剑"));
        List<ChapterSummaryExtractDTO.ItemState> items = List.of(
                item("旧剑", "a", "ev", null, "CHANGED"),
                item("新剑", "b", "ev", "旧剑", "CHANGED"));

        ItemStateBinding.bind(s, items, history, 6);

        assertEquals(0, s.getItemStates().size());
        assertTrue(s.getContinuityConflicts() != null && !s.getContinuityConflicts().isEmpty());
    }

    @Test
    void futureOrSameChapterCannotBeUsedAsPriorIdentity() {
        var future = historyItem("旧剑");
        future.setChapterNo(6);
        var s = new ChapterSummaryEntity();
        ItemStateBinding.bind(s, List.of(item("新剑", "完好", "ev", "旧剑", "CHANGED")), List.of(future), 6);
        assertTrue(s.getItemStates().isEmpty());
        assertEquals(1, s.getContinuityConflicts().size());
    }
}
