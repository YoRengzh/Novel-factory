package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcFactChange;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcStart;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.BibleFact;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 动态设定视图：不落盘独立文件，读档时定位最近一个小幕起点，顺序应用该幕内已提交的事实变更。
 *
 * <p>只保存会持续影响后续选择的稳定事实（身份/归属/常驻地点/关键资源/关系/明确约定）；
 * 临时工具、随口感慨、普通教学过程不进入设定表。事实按精确 key 替换或结束，不做模糊合并。
 */
public final class DynamicBible {

    /** 当前小幕视图：起点章号 + 幕契约 + 应用变更后的当前事实 + 是否已有收束结果。 */
    public record ArcView(Integer startChapter, ArcStart arc, List<BibleFact> facts,
                          String outcome, Integer outcomeChapter) {
        public ArcView {
            facts = facts == null ? List.of() : List.copyOf(facts);
        }

        public ArcView(Integer startChapter, ArcStart arc, List<BibleFact> facts) {
            this(startChapter, arc, facts, null, null);
        }

        public boolean hasArc() {
            return startChapter != null && arc != null;
        }

        /** 当前小幕是否已经写出足以收束的结果。 */
        public boolean closed() {
            return StringUtils.isNotBlank(outcome);
        }

        public String goal() {
            return arc == null ? null : arc.getGoal();
        }

        public String resultCriteria() {
            return arc == null ? null : arc.getResultCriteria();
        }

        /** 已写章数（当前章之前的同幕章节数）。 */
        public int writtenBefore(int currentChapter) {
            return startChapter == null || currentChapter <= startChapter ? 0 : currentChapter - startChapter;
        }
    }

    /** 旧提示曾把栏目紧贴在键前，去掉模型照抄的同名栏目，其他键仍精确匹配。 */
    static String factKey(String raw, String category) {
        String key = raw.strip();
        if (StringUtils.isBlank(category)) return key;
        String label = "[" + category.strip() + "]";
        while (key.startsWith(label)) {
            key = key.substring(label.length()).stripLeading();
        }
        return key;
    }

    private DynamicBible() {
    }

    /** 旧格式幕首选键读取：保留作者确认项、约定与指定键的原值（供旧章编辑回流兼容读取）。 */
    public static List<BibleFact> selectBible(List<BibleFact> current, List<String> keepKeys) {
        if (current == null || current.isEmpty()) {
            return List.of();
        }
        java.util.Set<String> keep = new java.util.LinkedHashSet<>();
        if (keepKeys != null) {
            for (String key : keepKeys) {
                if (StringUtils.isNotBlank(key)) {
                    keep.add(key.trim());
                }
            }
        }
        List<BibleFact> result = new ArrayList<>();
        for (BibleFact fact : current) {
            if (fact == null || StringUtils.isBlank(fact.getKey())) {
                continue;
            }
            boolean author = "AUTHOR".equalsIgnoreCase(fact.getSource());
            boolean agreement = "AGREEMENT".equalsIgnoreCase(fact.getCategory());
            if (author || agreement || keep.contains(fact.getKey().trim())) {
                result.add(fact.copy());
            }
        }
        return List.copyOf(result);
    }

    /** 定位最近一次幕首并顺序应用此后所有事实变更，得到当前幕与当前动态设定。 */
    public static ArcView view(List<ChapterSummaryEntity> history, int beforeChapter) {
        List<ChapterSummaryEntity> ordered = ordered(history, beforeChapter);
        int startIndex = -1;
        for (int i = ordered.size() - 1; i >= 0; i--) {
            ChapterSummaryEntity s = ordered.get(i);
            if (s != null && s.getArcStart() != null) {
                startIndex = i;
                break;
            }
        }
        if (startIndex < 0) {
            return new ArcView(null, null, List.of());
        }
        ChapterSummaryEntity startSummary = ordered.get(startIndex);
        ArcStart arc = startSummary.getArcStart();
        Map<String, BibleFact> facts = new LinkedHashMap<>();
        for (BibleFact fact : arc.bibleOrEmpty()) {
            if (fact != null && StringUtils.isNotBlank(fact.getKey())) {
                BibleFact original = fact.copy();
                original.setKey(factKey(fact.getKey(), fact.getCategory()));
                facts.put(original.getKey(), original);
            }
        }
        String outcome = null;
        Integer outcomeChapter = null;
        for (int i = startIndex; i < ordered.size(); i++) {
            ChapterSummaryEntity summary = ordered.get(i);
            if (summary == null) {
                continue;
            }
            if (summary.getFactChanges() != null) {
                for (ArcFactChange change : summary.getFactChanges()) {
                    apply(facts, change, summary.getChapterNo());
                }
            }
            if (outcome == null && StringUtils.isNotBlank(summary.getArcOutcome())) {
                outcome = summary.getArcOutcome();
                outcomeChapter = summary.getChapterNo();
            }
        }
        return new ArcView(startSummary.getChapterNo(), arc, List.copyOf(facts.values()), outcome, outcomeChapter);
    }

    public static ArcView current(List<ChapterSummaryEntity> history, int chapterNo, ArcStart start,
                                  StoryContextEntity story) {
        ArcView base = start == null ? view(history, chapterNo) : new ArcView(chapterNo, start, start.bibleOrEmpty());
        return new ArcView(base.startChapter(), base.arc(), withAuthoring(base.facts(), story, chapterNo),
                base.outcome(), base.outcomeChapter());
    }

    /** 应用一条事实变更：SET 精确替换/新增，END 移除该键。 */
    public static void apply(Map<String, BibleFact> facts, ArcFactChange change, Integer chapterNo) {
        if (facts == null || change == null || StringUtils.isBlank(change.getKey())) {
            return;
        }
        String key = factKey(change.getKey(), change.getCategory());
        String op = StringUtils.defaultIfBlank(change.getOperation(), "SET").trim().toUpperCase(Locale.ROOT);
        if ("END".equals(op)) {
            facts.remove(key);
            return;
        }
        if (StringUtils.isBlank(change.getValue())) {
            return;
        }
        facts.put(key, new BibleFact(key,
                StringUtils.defaultIfBlank(change.getCategory(), "OTHER"),
                change.getValue().trim(), chapterNo == null ? change.getChapterNo() : chapterNo,
                change.getEvidence(), "MODEL"));
    }

    /** 只叠加生效的提取纠错。未来意图由创作指导单独呈现。 */
    public static List<BibleFact> withAuthoring(List<BibleFact> facts, StoryContextEntity story, int chapterNo) {
        StoryAuthoringSnapshot active = story == null ? null : story.getStoryAuthoring();
        if (active == null || active.entries() == null || active.entries().isEmpty()) {
            return facts == null ? List.of() : facts;
        }
        Map<String, BibleFact> merged = new LinkedHashMap<>();
        if (facts != null) {
            for (BibleFact fact : facts) {
                if (fact != null && StringUtils.isNotBlank(fact.getKey())) {
                    merged.put(identityKey(fact), fact.copy());
                }
            }
        }
        for (StoryAuthoringSnapshot.Entry entry : active.entries()) {
            if (entry == null || entry.entityName() == null || StringUtils.isBlank(entry.entityName())) {
                continue;
            }
            int from = Math.max(active.effectiveFromChapter(), entry.effectiveFromChapter());
            if (from > chapterNo || entry.operation() != StoryAuthoringSnapshot.Operation.EXTRACTION_CORRECTION) {
                continue;
            }
            String targetName = entry.entityName().trim();
            for (String mapKey : new ArrayList<>(merged.keySet())) {
                BibleFact current = merged.get(mapKey);
                if (current == null || !targetName.equals(current.getKey())
                        || !java.util.Objects.equals(entry.before(), current.getValue())
                        || (entry.kind() == StoryAuthoringSnapshot.Kind.FACT
                        && !java.util.Objects.equals(entry.evidence(), current.getEvidence()))
                        || (current.getChapterNo() != null && entry.sourceChapter() != null
                        && current.getChapterNo() > entry.sourceChapter())) {
                    continue;
                }
                merged.put(mapKey, new BibleFact(current.getKey(), current.getCategory(), entry.after(),
                        entry.sourceChapter(), entry.evidence(), "AUTHOR", current.getFactId()));
            }
        }
        return List.copyOf(merged.values());
    }

    /** 稳定身份键：有 factId 按身份，无 factId 的旧数据按原键兼容。 */
    public static String identityKey(BibleFact fact) {
        if (fact == null) {
            return "";
        }
        if (StringUtils.isNotBlank(fact.getFactId())) {
            return "F:" + fact.getFactId().trim();
        }
        return "K:" + StringUtils.trimToEmpty(fact.getKey());
    }

    /**
     * 新整幕流程的当前事实重放：不从“最近一次幕首 bible 快照”重建，不随开新幕丢弃未提及状态。
     *
     * <p>无新式幕末记录时以最后一个旧视图作为内存起点；有新旧混合记录时以首个新幕之前的旧视图
     * 初始化，之后只按顺序重放新变更。返回身份键到事实的有序映射。
     */
    public static Map<String, BibleFact> replayFactMap(List<ChapterSummaryEntity> history, int beforeChapter) {
        List<ChapterSummaryEntity> ordered = ordered(history, beforeChapter);
        Integer firstNewStart = null;
        for (ChapterSummaryEntity s : ordered) {
            if (s.getArcReview() != null) {
                int start = s.getArcReview().getStartChapter() != null
                        ? s.getArcReview().getStartChapter() : s.getChapterNo();
                firstNewStart = firstNewStart == null ? start : Math.min(firstNewStart, start);
            }
        }
        Map<String, BibleFact> facts = new LinkedHashMap<>();
        if (firstNewStart == null) {
            for (BibleFact fact : view(history, beforeChapter).facts()) {
                if (fact != null && StringUtils.isNotBlank(fact.getKey())) {
                    BibleFact copy = fact.copy();
                    copy.setKey(factKey(copy.getKey(), copy.getCategory()));
                    facts.put(identityKey(copy), copy);
                }
            }
            return facts;
        }

        for (BibleFact base : view(history, firstNewStart).facts()) {
            if (base != null && StringUtils.isNotBlank(base.getKey())) {
                BibleFact copy = base.copy();
                copy.setKey(factKey(copy.getKey(), copy.getCategory()));
                facts.put(identityKey(copy), copy);
            }
        }
        for (ChapterSummaryEntity s : ordered) {
            if (s.getChapterNo() < firstNewStart || s.getFactChanges() == null) {
                continue;
            }
            for (ArcFactChange change : s.getFactChanges()) {
                Integer sourceChapter = change != null && change.getChapterNo() != null
                        ? change.getChapterNo() : s.getChapterNo();
                applyReplayChange(facts, change, sourceChapter);
            }
        }
        return facts;
    }

    /** 带作者纠错叠加的新流程当前动态设定。 */
    public static List<BibleFact> currentFacts(List<ChapterSummaryEntity> history, int beforeChapter,
                                               StoryContextEntity story) {
        List<BibleFact> base = new ArrayList<>(replayFactMap(history, beforeChapter).values());
        return withAuthoring(base, story, beforeChapter);
    }

    /** 重放单条已落盘事实变更（SET 保留 factId，END 只移除命中的稳定身份或旧键）。 */
    public static void applyReplayChange(Map<String, BibleFact> facts, ArcFactChange change, Integer sourceChapter) {
        if (facts == null || change == null) {
            return;
        }
        String op = StringUtils.defaultIfBlank(change.getOperation(), "SET").trim().toUpperCase(Locale.ROOT);
        boolean end = "END".equals(op);
        if (StringUtils.isNotBlank(change.getFactId())) {
            String mapKey = "F:" + change.getFactId().trim();
            if (end) {
                facts.remove(mapKey);
                return;
            }
            if (StringUtils.isBlank(change.getValue())) {
                return;
            }
            BibleFact existing = facts.get(mapKey);
            String key = StringUtils.defaultIfBlank(change.getKey(), existing == null ? null : existing.getKey());
            if (StringUtils.isBlank(key)) {
                return;
            }
            String category = StringUtils.defaultIfBlank(change.getCategory(),
                    existing == null ? "OTHER" : existing.getCategory());
            facts.put(mapKey, new BibleFact(key.trim(), category, change.getValue().trim(), sourceChapter,
                    change.getEvidence(), "MODEL", change.getFactId().trim()));
            return;
        }
        if (StringUtils.isBlank(change.getKey())) {
            return;
        }
        String key = factKey(change.getKey(), change.getCategory());
        String mapKey = "K:" + key;
        if (end) {
            facts.remove(mapKey);
            return;
        }
        if (StringUtils.isBlank(change.getValue())) {
            return;
        }
        facts.put(mapKey, new BibleFact(key,
                StringUtils.defaultIfBlank(change.getCategory(), "OTHER"),
                change.getValue().trim(), sourceChapter, change.getEvidence(), "MODEL", null));
    }

    /** 先放作者纠错、约定和近期状态，长篇初始资料排在最后。 */
    private static int priority(BibleFact fact) {
        if (Integer.valueOf(0).equals(fact.getChapterNo())) return 3;
        if ("AUTHOR".equalsIgnoreCase(fact.getSource())) return 0;
        return "AGREEMENT".equalsIgnoreCase(fact.getCategory()) ? 1 : 2;
    }

    public static String render(List<BibleFact> facts, int maxChars) {
        if (facts == null || facts.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("【动态设定·已发生事实】只列当前有效状态；未列出的背景从原文与前情承接。\n");
        int headerLength = sb.length();
        var ordered = facts.stream().filter(java.util.Objects::nonNull)
                .sorted(Comparator.comparingInt(DynamicBible::priority)
                        .thenComparing(BibleFact::getChapterNo, Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
        for (BibleFact fact : ordered) {
            if (StringUtils.isBlank(fact.getKey()) || StringUtils.isBlank(fact.getValue())) {
                continue;
            }
            StringBuilder line = new StringBuilder("- ");
            line.append(fact.getKey().trim()).append("：").append(fact.getValue().trim());
            if (fact.getChapterNo() != null && fact.getChapterNo() > 0) {
                line.append("（第").append(fact.getChapterNo()).append("章）");
            }
            line.append("\n");
            if (sb.length() + line.length() > maxChars) {
                continue;
            }
            sb.append(line);
        }
        return sb.length() > headerLength ? sb.toString() : "";
    }

    /** 取当前小幕开始前那一刻的动态设定（用于幕末整理/跨幕携带）。 */
    public static List<BibleFact> factsBefore(List<ChapterSummaryEntity> history, int chapterNo) {
        return view(history, chapterNo).facts();
    }

    private static List<ChapterSummaryEntity> ordered(List<ChapterSummaryEntity> history, int beforeChapter) {
        if (history == null || history.isEmpty()) {
            return List.of();
        }
        return history.stream()
                .filter(s -> s != null && s.getChapterNo() != null)
                .filter(s -> beforeChapter <= 0 || s.getChapterNo() < beforeChapter)
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();
    }
}
