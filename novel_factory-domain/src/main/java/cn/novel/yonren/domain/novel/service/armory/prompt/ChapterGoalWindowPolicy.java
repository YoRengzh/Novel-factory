package cn.novel.yonren.domain.novel.service.armory.prompt;

import cn.novel.yonren.domain.novel.service.armory.memory.OutlineSegmentParser;
import cn.novel.yonren.domain.novel.service.armory.plan.StoryPacing;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ChapterGoalWindowPolicy {

    /** 兼容旧式「||」无【卷】头格式的回看与前瞻参数 */
    static final int LOOKBACK = 3;
    static final int LOOKAHEAD = 15;

    /** 形如「1-10章」「(1-90章)」的章号区间（仅用于无【卷】头的旧式 || 格式回退） */
    private static final Pattern RANGE = Pattern.compile("(\\d+)\\s*[-–—~～－]\\s*(\\d+)\\s*章");
    private static final String VOLUME_SEPARATOR = "\\|\\|";
    private static final String BAND_SEPARATOR = "；";

    private static final String WINDOW_NOTE = "（章节目标已按当前进度窗口化，仅保留与本阶段相关的章节带；其余章节带按原设定继续推进）";

    private ChapterGoalWindowPolicy() {
    }

    /**
     * 按当前章号裁剪章节带目标（单章入口）。
     *
     * @param chapterGoal      原始章节目标全文，可为 null/空
     * @param currentChapterNo 下一待写章号（<=0 时不裁剪）
     * @return 裁剪后的文本；无法解析或裁不出内容时返回原文
     */
    public static String window(String chapterGoal, int currentChapterNo) {
        return window(chapterGoal, currentChapterNo, currentChapterNo);
    }

    /**
     * 按本次实际规划的章区间 [startChapter, endChapter] 选取原文范围：
     * 复用 {@link OutlineSegmentParser#parseRawSpans(String)}，保留卷前总意图、当卷说明、当前章段及紧邻下一章段原文；
     * 无结构散文大纲或无法确定归属时原样返回，不改写作者原文。
     */
    public static String window(String chapterGoal, int startChapter, int endChapter) {
        return window(chapterGoal, startChapter, endChapter, null);
    }

    /**
     * 按本次实际规划的章区间 [startChapter, endChapter] 与全题材进度对齐结果选取原文范围：
     * 当实写明显落后于章号对应大纲段时，绝不裁掉当前实写所处段原文，并将待跃迁目标段单独隔离标注；
     * 未落后或未提供 alignment 时与 3 参重载行为 100% 一致。
     */
    public static String window(String chapterGoal, int startChapter, int endChapter,
                                StoryPacing.OutlineAlignment alignment) {
        if (chapterGoal == null || chapterGoal.isBlank() || startChapter <= 0) {
            return chapterGoal;
        }
        int effectiveEnd = Math.max(startChapter, endChapter);
        OutlineSegmentParser.RawOutlineSpans spans = OutlineSegmentParser.parseRawSpans(chapterGoal);
        if (!spans.isEmpty()) {
            // 仅当存在明确落后依据（年份/学籍/阶段比对）时才称当前实写所处段与后续待跃迁段。
            if (alignment != null && alignment.isBehind() && StringUtils.isNotBlank(alignment.basis())) {
                String behind = renderBehindFromSpans(chapterGoal, spans, alignment);
                if (behind != null) {
                    return behind;
                }
            }
            String structured = renderFromSpans(chapterGoal, spans, startChapter, effectiveEnd);
            if (structured != null) {
                return structured;
            }
        }
        return legacyPipeWindow(chapterGoal, startChapter, effectiveEnd);
    }

    private static String renderBehindFromSpans(String raw, OutlineSegmentParser.RawOutlineSpans spans,
                                                StoryPacing.OutlineAlignment alignment) {
        OutlineSegmentParser.OutlineSegment activeSeg = alignment.activeSegment();
        if (activeSeg == null) {
            return null;
        }
        OutlineSegmentParser.RawSegmentSpan activeRaw = findRawSegment(spans.segments(), activeSeg);
        if (activeRaw == null) {
            return null;
        }
        String activeText = cleanEdge(raw.substring(activeRaw.startPos(), activeRaw.endPos()));
        if (activeText.isEmpty()) {
            return null;
        }
        OutlineSegmentParser.OutlineSegment nextSeg = alignment.nextSegment() != null
                ? alignment.nextSegment()
                : alignment.chapterSegment();
        OutlineSegmentParser.RawSegmentSpan nextRaw = null;
        if (nextSeg != null && (nextSeg.startChapter() != activeSeg.startChapter()
                || nextSeg.endChapter() != activeSeg.endChapter())) {
            nextRaw = findRawSegment(spans.segments(), nextSeg);
        }

        String preface = spans.prefaceEnd() > 0 ? cleanEdge(raw.substring(0, spans.prefaceEnd())) : "";
        StringBuilder sb = new StringBuilder();
        if (!preface.isEmpty()) {
            sb.append(preface).append("\n");
        }
        String activeVolHeader = volumeHeaderFor(raw, spans.volumes(), activeRaw.volumeNo());
        if (!activeVolHeader.isEmpty()) {
            sb.append(activeVolHeader).append("\n");
        }
        sb.append("【当前实写所处大纲段（第")
                .append(activeRaw.startChapter())
                .append("-")
                .append(activeRaw.endChapter())
                .append("章）】\n")
                .append(activeText);

        if (nextRaw != null) {
            String nextText = cleanEdge(raw.substring(nextRaw.startPos(), nextRaw.endPos()));
            if (!nextText.isEmpty()) {
                sb.append("\n");
                if (nextRaw.volumeNo() > 0 && nextRaw.volumeNo() != activeRaw.volumeNo()) {
                    String nextVolHeader = volumeHeaderFor(raw, spans.volumes(), nextRaw.volumeNo());
                    if (!nextVolHeader.isEmpty()) {
                        sb.append(nextVolHeader).append("\n");
                    }
                }
                sb.append("【后续待跃迁目标段（第")
                        .append(nextRaw.startChapter())
                        .append("-")
                        .append(nextRaw.endChapter())
                        .append("章，尚未进入）】\n")
                        .append(nextText);
            }
        }
        sb.append("\n").append(WINDOW_NOTE);
        return sb.toString();
    }

    private static OutlineSegmentParser.RawSegmentSpan findRawSegment(
            List<OutlineSegmentParser.RawSegmentSpan> segments, OutlineSegmentParser.OutlineSegment target) {
        for (OutlineSegmentParser.RawSegmentSpan seg : segments) {
            if (seg.startChapter() == target.startChapter() && seg.endChapter() == target.endChapter()) {
                return seg;
            }
        }
        return null;
    }

    private static String volumeHeaderFor(String raw, List<OutlineSegmentParser.RawVolumeSpan> volumes, int volumeNo) {
        if (volumeNo <= 0 || volumes == null) {
            return "";
        }
        for (OutlineSegmentParser.RawVolumeSpan vol : volumes) {
            if (vol.volumeNo() == volumeNo) {
                return cleanEdge(raw.substring(vol.headerStart(), vol.headerEnd()));
            }
        }
        return "";
    }

    private static String renderFromSpans(String raw, OutlineSegmentParser.RawOutlineSpans spans,
                                          int startChapter, int endChapter) {
        String preface = spans.prefaceEnd() > 0 ? cleanEdge(raw.substring(0, spans.prefaceEnd())) : "";
        List<OutlineSegmentParser.RawVolumeSpan> volumes = spans.volumes();
        List<OutlineSegmentParser.RawSegmentSpan> segments = spans.segments();

        // 找出与 [startChapter, endChapter] 相交的章段（若有重叠，全部保留；并在同卷内带 1 个紧邻后续章段供过渡衔接）
        List<Integer> matchedSegIndices = new ArrayList<>();
        for (int i = 0; i < segments.size(); i++) {
            var seg = segments.get(i);
            if (seg.endChapter() >= startChapter && seg.startChapter() <= endChapter) {
                matchedSegIndices.add(i);
            }
        }
        Set<Integer> keptSegIndices = new LinkedHashSet<>(matchedSegIndices);
        if (!matchedSegIndices.isEmpty()) {
            int lastIdx = matchedSegIndices.get(matchedSegIndices.size() - 1);
            var lastSeg = segments.get(lastIdx);
            if (lastIdx + 1 < segments.size()) {
                var nextSeg = segments.get(lastIdx + 1);
                boolean sameVolumeNear = nextSeg.volumeNo() == lastSeg.volumeNo()
                        && nextSeg.startChapter() <= Math.max(endChapter, lastSeg.endChapter()) + LOOKAHEAD;
                boolean crossVolumeCrossing = nextSeg.volumeNo() != lastSeg.volumeNo()
                        && nextSeg.startChapter() <= endChapter + LOOKAHEAD;
                if (sameVolumeNear || crossVolumeCrossing) {
                    keptSegIndices.add(lastIdx + 1);
                }
            }
        } else if (!segments.isEmpty()) {
            // 落在两段空隙之间：只取紧挨着的前后相邻段作为参考，不误选远卷
            int prevIdx = -1;
            int nextIdx = -1;
            for (int i = 0; i < segments.size(); i++) {
                var seg = segments.get(i);
                if (seg.endChapter() < startChapter) {
                    prevIdx = i;
                } else if (seg.startChapter() > endChapter && nextIdx < 0) {
                    nextIdx = i;
                }
            }
            if (prevIdx >= 0 && startChapter - segments.get(prevIdx).endChapter() <= 5) {
                keptSegIndices.add(prevIdx);
            }
            if (nextIdx >= 0 && segments.get(nextIdx).startChapter() - endChapter <= 15) {
                keptSegIndices.add(nextIdx);
            }
        }

        // 找出与 [startChapter, endChapter] 或已选中章段相交的卷
        Set<Integer> activeVolumeNos = new LinkedHashSet<>();
        for (var vol : volumes) {
            if (vol.endChapter() >= startChapter && vol.startChapter() <= endChapter) {
                activeVolumeNos.add(vol.volumeNo());
            }
        }
        for (int idx : keptSegIndices) {
            int vNo = segments.get(idx).volumeNo();
            if (vNo > 0) {
                activeVolumeNos.add(vNo);
            }
        }

        List<String> parts = new ArrayList<>();
        if (!volumes.isEmpty()) {
            for (var vol : volumes) {
                if (!activeVolumeNos.contains(vol.volumeNo())) {
                    continue;
                }
                String header = cleanEdge(raw.substring(vol.headerStart(), vol.headerEnd()));
                List<String> volSegs = new ArrayList<>();
                for (int idx : keptSegIndices) {
                    var seg = segments.get(idx);
                    if (seg.volumeNo() == vol.volumeNo()) {
                        String text = cleanEdge(raw.substring(seg.startPos(), seg.endPos()));
                        if (!text.isEmpty()) {
                            volSegs.add(text);
                        }
                    }
                }
                if (!volSegs.isEmpty()) {
                    parts.add(header.isEmpty() ? String.join("\n", volSegs)
                            : (header.endsWith("：") || header.endsWith(":")
                            ? header + String.join("；", volSegs)
                            : header + "\n" + String.join("\n", volSegs)));
                } else {
                    // 该卷有卷范围但未拆分章段（或章号在卷内无对应细段）：仅保留该卷全文说明
                    String fullVol = cleanEdge(raw.substring(vol.headerStart(), vol.bodyEnd()));
                    if (!fullVol.isEmpty()) {
                        parts.add(fullVol);
                    }
                }
            }
            // 补充无卷归属的已命中独立章段
            for (int idx : keptSegIndices) {
                var seg = segments.get(idx);
                if (seg.volumeNo() == 0) {
                    String text = cleanEdge(raw.substring(seg.startPos(), seg.endPos()));
                    if (!text.isEmpty()) {
                        parts.add(text);
                    }
                }
            }
        } else {
            // 无卷头但有章段（例如纯「1-10章...；11-20章...」）
            for (int idx : keptSegIndices) {
                var seg = segments.get(idx);
                String text = cleanEdge(raw.substring(seg.startPos(), seg.endPos()));
                if (!text.isEmpty()) {
                    parts.add(text);
                }
            }
        }

        if (parts.isEmpty()) {
            return null;
        }
        return (preface.isEmpty() ? "" : preface + "\n") + String.join("\n", parts) + "\n" + WINDOW_NOTE;
    }

    /** 兼容无【卷】头、仅用「第一卷(1-20章)：... || 第二卷(21-40章)：...」的老式竖线格式。 */
    private static String legacyPipeWindow(String chapterGoal, int startChapter, int endChapter) {
        if (!chapterGoal.contains("||")) {
            return chapterGoal;
        }
        int lo = Math.max(1, startChapter - LOOKBACK);
        int hi = endChapter + LOOKAHEAD;
        List<String> keptVolumes = new ArrayList<>();
        for (String volume : chapterGoal.split(VOLUME_SEPARATOR)) {
            if (volume == null || volume.isBlank()) {
                continue;
            }
            Matcher volumeRange = RANGE.matcher(volume);
            if (!volumeRange.find()) {
                return chapterGoal;
            }
            int volumeStart = parseInt(volumeRange.group(1));
            int volumeEnd = parseInt(volumeRange.group(2));
            int colon = volume.indexOf('：', volumeRange.end());
            if (colon < 0) {
                return chapterGoal;
            }
            if (volumeEnd < lo || volumeStart > hi) {
                continue;
            }
            String header = volume.substring(0, colon + 1).strip();
            List<String> keptBands = new ArrayList<>();
            for (String band : volume.substring(colon + 1).split(BAND_SEPARATOR)) {
                if (band == null || band.isBlank()) {
                    continue;
                }
                Matcher bandRange = RANGE.matcher(band);
                if (bandRange.find()) {
                    int bandStart = parseInt(bandRange.group(1));
                    int bandEnd = parseInt(bandRange.group(2));
                    if (bandEnd < lo || bandStart > hi) {
                        continue;
                    }
                }
                keptBands.add(band.strip());
            }
            if (!keptBands.isEmpty()) {
                keptVolumes.add(header + String.join(BAND_SEPARATOR, keptBands));
            }
        }
        if (keptVolumes.isEmpty()) {
            return chapterGoal;
        }
        return String.join("\n", keptVolumes) + "\n" + WINDOW_NOTE;
    }

    private static String cleanEdge(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.strip();
        while (trimmed.startsWith("||") || trimmed.startsWith("；") || trimmed.startsWith(";")) {
            trimmed = trimmed.startsWith("||") ? trimmed.substring(2).strip() : trimmed.substring(1).strip();
        }
        while (trimmed.endsWith("||") || trimmed.endsWith("；") || trimmed.endsWith(";")) {
            trimmed = trimmed.endsWith("||") ? trimmed.substring(0, trimmed.length() - 2).strip()
                    : trimmed.substring(0, trimmed.length() - 1).strip();
        }
        return trimmed;
    }

    private static int parseInt(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
