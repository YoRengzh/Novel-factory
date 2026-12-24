package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import org.apache.commons.lang3.StringUtils;

import java.nio.file.Path;
import java.util.*;
import lombok.extern.slf4j.Slf4j;

/** 缓存依赖整段稿件。老书没有指纹时，仅兼容读，禁止据此自动切换路线。 */
@Slf4j
public final class NarrativeEvidenceRange {
    private NarrativeEvidenceRange() {}

    public static Map<Integer, String> collectChapterTexts(IStoryRepository storyRepository, Integer start, Integer end,
                                                           List<ChapterSummaryEntity> summaries,
                                                           List<ChapterContentEntity> contents, Path storyDir) {
        Map<Integer, String> texts = new java.util.LinkedHashMap<>();
        Map<Integer, ChapterContentEntity> available = new HashMap<>();
        if (contents != null) {
            for (var chapter : contents) {
                if (chapter != null) available.put(chapter.getChapterNo(), chapter);
            }
        }
        if (summaries == null) return texts;
        for (var summary : summaries) {
            if (summary == null || summary.getChapterNo() == null) continue;
            int no = summary.getChapterNo();
            if (start != null && no < start || end != null && no > end) continue;
            var chapter = available.get(no);
            if (chapter == null && storyDir != null && storyRepository != null) {
                try {
                    chapter = storyRepository.readChapter(storyDir, no);
                } catch (Exception e) {
                    cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier.rethrowControlSignal(e);
                    log.warn("复核未取得第 {} 章正文：{}", no, e.getMessage());
                }
            }
            if (chapter == null || !summary.getChapterNo().equals(chapter.getChapterNo())
                    || StringUtils.isBlank(chapter.getContent())) continue;
            if (StringUtils.isNotBlank(summary.getManuscriptHash())
                    && !summary.getManuscriptHash().equals(ChapterManuscript.of(chapter).hash())) continue;
            texts.put(no, chapter.getContent());
        }
        return texts;
    }

    public static String fingerprint(Integer start, Integer end, Collection<ChapterSummaryEntity> history) {
        if (start == null || start < 1 || end == null || end < start || history == null) return null;
        var hashes = new TreeMap<Integer, String>();
        for (var s : history) {
            if (s == null || s.getChapterNo() == null || s.getChapterNo() < start || s.getChapterNo() > end) continue;
            if (s.isPartial() || s.getManuscriptHash() == null || s.getManuscriptHash().isBlank()
                    || hashes.put(s.getChapterNo(), s.getManuscriptHash()) != null) return null;
        }
        if (hashes.size() != end - start + 1) return null;
        return start + ":" + end + ":" + ChapterManuscript.digest(hashes.toString());
    }

    public static boolean matches(String value, Collection<ChapterSummaryEntity> history) {
        if (value == null) return false;
        String[] fields = value.split(":", 3);
        if (fields.length != 3) return false;
        try {
            return value.equals(fingerprint(Integer.valueOf(fields[0]), Integer.valueOf(fields[1]), history));
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    public static void invalidateStale(List<StageBlueprintEntity> stages, List<VolumeBlueprintEntity> volumes,
                                       List<ChapterSummaryEntity> history) {
        if (stages != null) for (var s : stages) {
            if (s == null) continue;
            // 终审涉及全书。改写早期章节也会使收官结论失效，待核状态不自动重新发起续写。
            if (s.getFinaleBasis() != null && !matches(s.getFinaleBasis(), history)) {
                s.setFinaleAudit(null);
                s.setCompletionState(null);
                s.setFinaleBasis(null);
                s.setFinaleObligationHash(null);
            }
            String key = s.getEvidenceRangeFingerprint();
            if (key != null && !key.equals(fingerprint(s.getStartChapter(), s.getEndChapter(), history))) {
                s.setStageDecision(null);
                s.setExitResults(null);
                s.setStageReport(null);
                s.setEvidenceRangeFingerprint(null);
            }
        }
        if (volumes != null) for (var v : volumes) {
            if (v == null) continue;
            String key = v.getEvidenceRangeFingerprint();
            if (key != null && !key.equals(fingerprint(v.getStartChapter(), v.getEndChapter(), history))) {
                v.setVolumeDecision(null);
                v.setVolumeExitResults(null);
                v.setEvidenceRangeFingerprint(null);
            }
        }
    }
}
