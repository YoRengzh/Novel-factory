package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.plan.SceneRecall;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowReplay;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** 目录只在本段规划中使用。旧事只说明当时的经过，不进入当前事实账本。 */
public record SceneRecallCatalog(String text, Map<String, SceneRecall> sources) {
    private static final int MAX_CHARS = 500;
    private static final String HEADER = "【旧事·当时记录】某场确需承接旧事原话时，可在该场用 recall 填对应编号。\n";

    static SceneRecallCatalog select(List<ChapterSummaryEntity> history, int startNo, String focus,
                                     List<StoryMemoryService.RecallHit> hits) {
        return select(history, startNo, focus, hits, true);
    }

    static SceneRecallCatalog select(List<ChapterSummaryEntity> history, int startNo, String focus,
                                     List<StoryMemoryService.RecallHit> hits, boolean includeAutoForeshadow) {
        var prior = history.stream().filter(s -> s != null && s.getChapterNo() != null && s.getChapterNo() < startNo)
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo).reversed()).toList();
        var chapters = new LinkedHashMap<Integer, String>();
        for (var hit : hits) {
            if (hit.chapterNo() != null && (StoryMemoryService.KIND_CHAPTER.equals(hit.kind())
                    || StoryMemoryService.KIND_LEDGER.equals(hit.kind()))) {
                chapters.putIfAbsent(hit.chapterNo(), hit.text());
            }
        }
        var byChapter = new LinkedHashMap<Integer, List<Entry>>();
        var named = new ArrayList<Entry>();
        for (var s : prior) {
            int no = s.getChapterNo();
            if (no >= startNo - 1 || s.isPartial()) continue;
            var entries = new ArrayList<Entry>();
            addStates(entries, no, s.getItemStates());
            addStates(entries, no, s.getCharacterStates());
            if (s.getConsistencyFacts() != null) {
                for (var fact : s.getConsistencyFacts()) {
                    if (fact != null) entries.add(new Entry(no, fact.getSubject(), fact.getValue(), fact.getEvidence()));
                }
            }
            if (chapters.containsKey(no)) byChapter.put(no, entries);
            else entries.stream().filter(e -> StringUtils.contains(focus, e.name)).forEach(named::add);
        }
        var candidates = new LinkedHashSet<Entry>();
        if (includeAutoForeshadow) {
            var threads = new HashSet<Integer>();
            var snapshot = prior.isEmpty() ? null : prior.get(0).getStateSnapshot();
            if (snapshot != null && snapshot.getOpenThreads() != null) {
                for (var thread : snapshot.getOpenThreads()) {
                    if (thread != null) threads.add(thread.getStartedChapter());
                }
            }
            for (var line : ForeshadowReplay.replay(prior).lines()) {
                var seed = line.planting();
                int no = seed.chapterNo();
                if (line.open() && no < startNo - 1 && (chapters.containsKey(no) || threads.contains(no))) {
                    candidates.add(new Entry(no, seed.content(), "", seed.excerpt()));
                }
            }
        }
        // 按既有检索次序处理各章。原文提及的人物、物品优先，同章不再按关键词打分。
        for (var hit : chapters.entrySet()) {
            var entries = byChapter.getOrDefault(hit.getKey(), List.of());
            entries.stream().filter(e -> StringUtils.contains(hit.getValue(), e.name)
                    || StringUtils.contains(focus, e.name)).forEach(candidates::add);
            candidates.addAll(entries);
        }
        candidates.addAll(named);

        var sources = new LinkedHashMap<String, SceneRecall>();
        var seen = new HashSet<String>();
        var text = new StringBuilder(HEADER);
        for (var entry : candidates) {
            if (StringUtils.isAnyBlank(entry.name, entry.evidence) || seen.contains(entry.name)) continue;
            var source = new SceneRecall(entry.no, entry.evidence);
            if (sources.containsValue(source)) continue;
            String id = "R" + (sources.size() + 1);
            String detail = StringUtils.isBlank(entry.detail) ? "" : "｜" + entry.detail;
            String row = id + " 第" + entry.no + "章 " + entry.name + detail + "\n";
            if (text.length() + row.length() > MAX_CHARS) continue;
            seen.add(entry.name);
            sources.put(id, source);
            text.append(row);
        }
        return new SceneRecallCatalog(sources.isEmpty() ? "" : text.toString(), sources);
    }

    private record Entry(int no, String name, String detail, String evidence) {}

    private static void addStates(List<Entry> records, int no, List<ChapterSummaryEntity.StateEntry> states) {
        if (states == null) return;
        for (var state : states) {
            if (state != null) records.add(new Entry(no, state.getName(), state.getStatus(), state.getEvidence()));
        }
    }

    public static void bind(List<ChapterPlanItemEntity> chapters, Map<String, SceneRecall> sources) {
        for (var item : chapters) {
            if (item.getScenes() == null) continue;
            var scenes = new ArrayList<>(item.getScenes());
            scenes.replaceAll(scene -> scene == null || scene.recall() == null ? scene
                    : scene.withRecall(sources.get(scene.recall().id())));
            item.setScenes(scenes);
        }
    }
}
