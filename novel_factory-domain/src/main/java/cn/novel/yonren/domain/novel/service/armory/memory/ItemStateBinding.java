package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;

import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** 只绑定本章显式引用的历史身份。先处理歧义，再交给通用证据核验。 */
final class ItemStateBinding {
    private ItemStateBinding() { }

    static void bind(ChapterSummaryEntity summary, List<ChapterSummaryExtractDTO.ItemState> items,
                     List<ChapterSummaryEntity> history, int chapterNo) {
        if (items == null) return;
        Set<String> known = new HashSet<>();
        if (history != null) {
            for (var h : history) {
                if (h == null || h.getChapterNo() == null || h.getChapterNo() <= 0
                        || h.getChapterNo() >= chapterNo || h.getItemStates() == null) continue;
                for (var entry : h.getItemStates()) {
                    if (entry != null && StringUtils.isNoneBlank(entry.getName(), entry.getStatus())) {
                        known.add(entry.getName().trim());
                    }
                }
            }
        }
        var accepted = new LinkedHashMap<String, ChapterSummaryEntity.StateEntry>();
        var rejected = new LinkedHashSet<String>();
        for (var item : items) {
            if (item == null || StringUtils.isBlank(item.getName())) continue;
            String name = item.getName().trim();
            String prior = StringUtils.trimToNull(item.getPriorName());
            String target = prior == null ? name : prior;
            String transition = StringUtils.trimToEmpty(item.getTransition()).toUpperCase(Locale.ROOT);
            boolean valid = switch (transition) {
                case "" -> prior == null;
                case "CONTINUED", "CHANGED" -> known.contains(target);
                default -> false;
            };
            if (!valid || (!name.equals(target) && known.contains(name))
                    || accepted.containsKey(target)) {
                rejected.add(target);
                continue;
            }
            var entry = item.toEntry();
            entry.setName(target);
            accepted.put(target, entry);
        }
        if (!rejected.isEmpty()) {
            var conflicts = new ArrayList<String>();
            if (summary.getContinuityConflicts() != null) conflicts.addAll(summary.getContinuityConflicts());
            for (String key : rejected) {
                accepted.remove(key);
                conflicts.add("物品“" + key + "”的身份或状态变化未确认，本章更新已隔离。");
            }
            summary.setContinuityConflicts(conflicts);
        }
        summary.setItemStates(new ArrayList<>(accepted.values()));
    }

    /**
     * 补证救回物品条目的统一身份准入：绝不绕过本章已隔离的身份冲突或重复覆盖已绑定条目。
     * 返回通过准入的条目列表；未通过的条目留在 rejectedOut 中以便保留在 pendingFacts。
     */
    static List<ChapterSummaryEntity.StateEntry> admitRescuedItems(
            ChapterSummaryEntity summary,
            List<ChapterSummaryEntity.StateEntry> rescuedItems,
            List<ChapterSummaryEntity.StateEntry> rejectedOut) {
        if (rescuedItems == null || rescuedItems.isEmpty()) {
            return List.of();
        }
        Set<String> quarantined = new HashSet<>();
        if (summary != null && summary.getContinuityConflicts() != null) {
            for (String conflict : summary.getContinuityConflicts()) {
                if (conflict == null) continue;
                int start = conflict.indexOf("物品“");
                int end = start >= 0 ? conflict.indexOf("”的身份或状态变化未确认", start) : -1;
                if (start >= 0 && end > start + 3) {
                    quarantined.add(conflict.substring(start + 3, end).trim());
                }
            }
        }
        Set<String> existingNames = new HashSet<>();
        if (summary != null && summary.getItemStates() != null) {
            for (var existing : summary.getItemStates()) {
                if (existing != null && StringUtils.isNotBlank(existing.getName())) {
                    existingNames.add(existing.getName().trim());
                }
            }
        }
        List<ChapterSummaryEntity.StateEntry> admitted = new ArrayList<>();
        Set<String> seenInBatch = new HashSet<>();
        for (var entry : rescuedItems) {
            if (entry == null || StringUtils.isBlank(entry.getName()) || StringUtils.isBlank(entry.getStatus())) {
                if (entry != null && rejectedOut != null) rejectedOut.add(entry);
                continue;
            }
            String key = entry.getName().trim();
            if (quarantined.contains(key) || existingNames.contains(key) || !seenInBatch.add(key)) {
                if (rejectedOut != null) rejectedOut.add(entry);
                continue;
            }
            admitted.add(entry);
        }
        return admitted;
    }
}
