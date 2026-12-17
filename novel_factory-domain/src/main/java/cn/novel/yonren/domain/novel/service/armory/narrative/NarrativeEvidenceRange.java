package cn.novel.yonren.domain.novel.service.armory.narrative;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import java.util.*;

/** 缓存依赖整段稿件。老书没有指纹时，仅兼容读，禁止据此自动切换路线。 */
public final class NarrativeEvidenceRange {
    private NarrativeEvidenceRange() {}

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
