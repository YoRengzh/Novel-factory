package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.service.armory.memory.OutlineSegmentParser;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 故事时间定位：时序锚实际值（最新摘要）与大纲段预算年的统一解析口径。
 * 规划层（时间账重锚与 fail-closed 校验）与观测层（进度达标指标）必须看同一把尺子，
 * 两边各算各的就会出现"体检说滞后、规划说无需跳接"的口径分裂。
 *
 * {@link #parseYear(String)} 是全书唯一的自由文本取年口径：摘要 timePoint 的年份写法
     * 在四位阿拉伯数字年份与四位中文数字年份之间切换，两侧实现都必须调它而不是各写正则。
 */
public final class StoryPacing {

    private static final Pattern YEAR = Pattern.compile("(\\d{4})年");

    /**
     * 中文数字年份：逐位式（含零字与全角数字变体）以及千/百/十位值式。
     * 逐位式取数后拼成四位；位值式由 {@link #HK_FINANCE_YEAR} 兜底。
     */
    private static final Pattern CN_YEAR = Pattern.compile("([〇零○ＯO0一二三四五六七八九０-９]{4})年");
    /**
     * 位值式年份兜底：凡出现"X千…年"即按千位与尾部位值解析。
     * 不写死"百/十"的出现顺序——位值式年份可能省略"百"或"十"，硬套模式会解析失败，
     * 而解析失败会退回上一处年份、触发整段误判（比"少认一种写法"危险得多）。
     */
    private static final Pattern HK_FINANCE_YEAR = Pattern.compile(
            "([一二三四五六七八九两])千([〇零○一二三四五六七八九十百]*)年");

    private static final Map<Character, Integer> CN_DIGIT = buildCnDigitMap();

    private static Map<Character, Integer> buildCnDigitMap() {
        Map<Character, Integer> map = new java.util.HashMap<>();
        char[] digits = {'〇', '一', '二', '三', '四', '五', '六', '七', '八', '九'};
        for (int i = 0; i < digits.length; i++) {
            map.put(digits[i], i);
        }
        // 零的常见异体：零（小写）、○（圆圈）、０（全角）、O/o（字母，模型偶发）
        map.put('零', 0);
        map.put('○', 0);
        map.put('０', 0);
        map.put('O', 0);
        map.put('o', 0);
        // 全角数字 ０-９
        for (int i = 0; i <= 9; i++) {
            map.put((char) ('０' + i), i);
        }
        return Map.copyOf(map);
    }

    private static final Pattern STAGE_TOKEN_SPLIT = Pattern.compile("[/|｜、，,·—\\-–~～－至到\\s]+");
    private static final Pattern PURE_YEAR_OR_AGE_TOKEN = Pattern.compile(
            "^(?:[0-9]{1,4}年?|[0-9一二三四五六七八九十]{1,3}岁)$");
    private static final String STAGE_STRUCTURAL_SUFFIXES = "期境阶篇段";

    // ==================== 全题材统一进度对齐 ====================

    public enum AlignmentStatus {
        ALIGNED, BEHIND, AHEAD, UNAVAILABLE
    }

    /**
     * 全题材大纲进度对齐结果：区分“按章号对应的目标段”与“实写实际所处的有效段”，
     * 防止裸章号硬切导致未到期的年代、年龄、境界或身份被提前灌入当下场景。
     */
    public record OutlineAlignment(AlignmentStatus status,
                                   OutlineSegmentParser.OutlineSegment chapterSegment,
                                   OutlineSegmentParser.OutlineSegment activeSegment,
                                   OutlineSegmentParser.OutlineSegment nextSegment,
                                   int overdueChapters,
                                   String basis,
                                   String actualSnapshot) {
        public boolean isBehind() {
            return status == AlignmentStatus.BEHIND && activeSegment != null;
        }
    }

    /**
     * 全题材统一对齐器：按确定性优先级依次以「公历年份轴 → 通用自定义纪年轴 → 年龄轴 → 阶段标签互斥词元」
     * 对比最新实写摘要与 chapterNo 对应大纲段；无大纲/无摘要/超纲时 fail-soft 返回 UNAVAILABLE。
     */
    public static OutlineAlignment align(OutlineSegmentParser.Outline outline, int chapterNo,
                                         List<ChapterSummaryEntity> summaries) {
        if (outline == null || outline.isEmpty() || chapterNo <= 0 || summaries == null || summaries.isEmpty()) {
            return new OutlineAlignment(AlignmentStatus.UNAVAILABLE, null, null, null, 0, "", "");
        }
        OutlineSegmentParser.OutlineSegment chapterSegment = outline.segmentFor(chapterNo);
        if (chapterSegment == null) {
            return new OutlineAlignment(AlignmentStatus.UNAVAILABLE, null, null, null, 0, "", "");
        }
        List<ChapterSummaryEntity> executed = executedSummariesBefore(summaries, chapterNo);
        if (executed.isEmpty()) {
            return new OutlineAlignment(AlignmentStatus.UNAVAILABLE, chapterSegment, chapterSegment,
                    nextSegmentAfter(outline.segments(), chapterSegment), 0, "", "");
        }
        List<OutlineSegmentParser.OutlineSegment> segments = outline.segments();
        int chapterIdx = indexOfSegment(segments, chapterSegment);
        OutlineSegmentParser.OutlineSegment defaultNext = nextSegmentAfter(segments, chapterSegment);

        // 1. 公历年份轴
        Integer actualYear = latestCalendarYear(executed);
        if (actualYear != null && chapterSegment.yearStart() != null) {
            String snapshot = buildActualSnapshot(executed, actualYear, null, null, latestAnchorAge(executed));
            if (actualYear < chapterSegment.yearStart()) {
                if (chapterIdx > 0) {
                    OutlineSegmentParser.OutlineSegment active = findPriorByYear(segments, chapterIdx, actualYear);
                    int overdue = Math.max(0, chapterNo - active.endChapter());
                    return new OutlineAlignment(AlignmentStatus.BEHIND, chapterSegment, active,
                            nextSegmentAfter(segments, active), overdue,
                            "公历年份轴：实写停留在 " + actualYear + " 年，落后于目标段起始 " + chapterSegment.yearStart() + " 年",
                            snapshot);
                }
                return new OutlineAlignment(AlignmentStatus.ALIGNED, chapterSegment, chapterSegment, defaultNext, 0, "", snapshot);
            }
            if (chapterSegment.yearEnd() != null && actualYear > chapterSegment.yearEnd()) {
                OutlineSegmentParser.OutlineSegment active = findLaterByYear(segments, chapterIdx, actualYear);
                return new OutlineAlignment(AlignmentStatus.AHEAD, chapterSegment, active,
                        nextSegmentAfter(segments, active), 0,
                        "公历年份轴：实写已推进至 " + actualYear + " 年，超前于当前段末 " + chapterSegment.yearEnd() + " 年",
                        snapshot);
            }
            return new OutlineAlignment(AlignmentStatus.ALIGNED, chapterSegment, chapterSegment, defaultNext, 0,
                    "公历年份轴：实写 " + actualYear + " 年在目标段内", snapshot);
        }

        // 2. 通用自定义纪年轴（古风年号、自定义历法、星历等）
        if (StringUtils.isNotBlank(chapterSegment.eraPrefix()) && chapterSegment.eraYearStart() != null) {
            String prefix = chapterSegment.eraPrefix();
            Integer actualEraYear = latestEraYear(executed, prefix);
            if (actualEraYear != null) {
                String snapshot = buildActualSnapshot(executed, null, prefix, actualEraYear, latestAnchorAge(executed));
                if (actualEraYear < chapterSegment.eraYearStart()) {
                    if (chapterIdx > 0) {
                        OutlineSegmentParser.OutlineSegment active = findPriorByEraYear(segments, chapterIdx, prefix, actualEraYear);
                        int overdue = Math.max(0, chapterNo - active.endChapter());
                        return new OutlineAlignment(AlignmentStatus.BEHIND, chapterSegment, active,
                                nextSegmentAfter(segments, active), overdue,
                                "自定义纪年轴（" + prefix + "）：实写停留在 " + prefix + actualEraYear + " 年，落后于目标段起始 "
                                        + prefix + chapterSegment.eraYearStart() + " 年",
                                snapshot);
                    }
                    return new OutlineAlignment(AlignmentStatus.ALIGNED, chapterSegment, chapterSegment, defaultNext, 0, "", snapshot);
                }
                if (chapterSegment.eraYearEnd() != null && actualEraYear > chapterSegment.eraYearEnd()) {
                    OutlineSegmentParser.OutlineSegment active = findLaterByEraYear(segments, chapterIdx, prefix, actualEraYear);
                    return new OutlineAlignment(AlignmentStatus.AHEAD, chapterSegment, active,
                            nextSegmentAfter(segments, active), 0,
                            "自定义纪年轴（" + prefix + "）：实写已推进至 " + prefix + actualEraYear + " 年，超前于当前段末 "
                                    + prefix + chapterSegment.eraYearEnd() + " 年",
                            snapshot);
                }
                return new OutlineAlignment(AlignmentStatus.ALIGNED, chapterSegment, chapterSegment, defaultNext, 0,
                        "自定义纪年轴：实写 " + prefix + actualEraYear + " 年在目标段内", snapshot);
            }
        }

        // 3. 年龄轴
        Integer actualAge = latestAnchorAge(executed);
        if (actualAge != null && chapterSegment.ageStart() != null) {
            String snapshot = buildActualSnapshot(executed, actualYear, null, null, actualAge);
            if (actualAge < chapterSegment.ageStart()) {
                if (chapterIdx > 0) {
                    OutlineSegmentParser.OutlineSegment active = findPriorByAge(segments, chapterIdx, actualAge);
                    int overdue = Math.max(0, chapterNo - active.endChapter());
                    return new OutlineAlignment(AlignmentStatus.BEHIND, chapterSegment, active,
                            nextSegmentAfter(segments, active), overdue,
                            "年龄轴：实写年龄 " + actualAge + " 岁，落后于目标段起始 " + chapterSegment.ageStart() + " 岁",
                            snapshot);
                }
                return new OutlineAlignment(AlignmentStatus.ALIGNED, chapterSegment, chapterSegment, defaultNext, 0, "", snapshot);
            }
            if (chapterSegment.ageEnd() != null && actualAge > chapterSegment.ageEnd()) {
                OutlineSegmentParser.OutlineSegment active = findLaterByAge(segments, chapterIdx, actualAge);
                return new OutlineAlignment(AlignmentStatus.AHEAD, chapterSegment, active,
                        nextSegmentAfter(segments, active), 0,
                        "年龄轴：实写年龄 " + actualAge + " 岁，超前于当前段末 " + chapterSegment.ageEnd() + " 岁",
                        snapshot);
            }
            return new OutlineAlignment(AlignmentStatus.ALIGNED, chapterSegment, chapterSegment, defaultNext, 0,
                    "年龄轴：实写 " + actualAge + " 岁在目标段内", snapshot);
        }

        // 4. 无历法/纯阶段标签互斥词元交叉比对（零词表硬编码，适配玄幻/星际/权谋等）
        if (chapterIdx > 0 && StringUtils.isNotBlank(chapterSegment.stageTag())) {
            Set<String> targetTokens = extractStageTokens(chapterSegment.stageTag());
            if (!targetTokens.isEmpty()) {
                String stateText = buildObjectiveStateText(executed);
                if (StringUtils.isNotBlank(stateText)) {
                    for (int i = chapterIdx - 1; i >= 0; i--) {
                        OutlineSegmentParser.OutlineSegment prevSeg = segments.get(i);
                        if (StringUtils.isBlank(prevSeg.stageTag())) {
                            continue;
                        }
                        Set<String> prevTokens = extractStageTokens(prevSeg.stageTag());
                        if (prevTokens.isEmpty()) {
                            continue;
                        }
                        Set<String> prevOnly = new LinkedHashSet<>(prevTokens);
                        prevOnly.removeAll(targetTokens);
                        Set<String> targetOnly = new LinkedHashSet<>(targetTokens);
                        targetOnly.removeAll(prevTokens);
                        if (prevOnly.isEmpty() || targetOnly.isEmpty()) {
                            continue;
                        }
                        List<String> hitPrev = matchedTokens(stateText, prevOnly);
                        List<String> hitTarget = matchedTokens(stateText, targetOnly);
                        if (!hitPrev.isEmpty() && hitTarget.isEmpty()) {
                            int overdue = Math.max(0, chapterNo - prevSeg.endChapter());
                            String snapshot = buildActualSnapshot(executed, actualYear, null, null, actualAge);
                            return new OutlineAlignment(AlignmentStatus.BEHIND, chapterSegment, prevSeg,
                                    nextSegmentAfter(segments, prevSeg), overdue,
                                    "阶段标签比对：现状命中前序段「" + String.join("/", hitPrev)
                                            + "」，尚未进入目标段「" + chapterSegment.stageTag() + "」",
                                    snapshot);
                        }
                    }
                }
            }
        }

        String snapshot = buildActualSnapshot(executed, actualYear, null, null, actualAge);
        return new OutlineAlignment(AlignmentStatus.ALIGNED, chapterSegment, chapterSegment, defaultNext, 0, "", snapshot);
    }

    private static List<ChapterSummaryEntity> executedSummariesBefore(List<ChapterSummaryEntity> summaries, int chapterNo) {
        List<ChapterSummaryEntity> filtered = new ArrayList<>();
        boolean allNumbered = true;
        for (ChapterSummaryEntity s : summaries) {
            if (s == null) {
                continue;
            }
            if (s.getChapterNo() != null) {
                if (s.getChapterNo() >= chapterNo) {
                    continue;
                }
            } else {
                allNumbered = false;
            }
            filtered.add(s);
        }
        if (allNumbered && filtered.size() > 1) {
            filtered.sort(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo));
        }
        return filtered;
    }

    private static Integer latestCalendarYear(List<ChapterSummaryEntity> executed) {
        Integer year = latestAnchorYear(executed);
        if (year != null) {
            return year;
        }
        for (int i = executed.size() - 1; i >= 0; i--) {
            ChapterSummaryEntity s = executed.get(i);
            if (s.getStoryClock() != null) {
                year = parseYear(s.getStoryClock().getDisplayTime());
                if (year != null) {
                    return year;
                }
            }
            if (s.getStateSnapshot() != null) {
                year = parseYear(s.getStateSnapshot().getCurrentTime());
                if (year != null) {
                    return year;
                }
            }
        }
        return null;
    }

    private static Integer latestEraYear(List<ChapterSummaryEntity> executed, String eraPrefix) {
        for (int i = executed.size() - 1; i >= 0; i--) {
            ChapterSummaryEntity s = executed.get(i);
            Integer parsed = OutlineSegmentParser.parseEraYear(s.establishedTimePoint(), eraPrefix);
            if (parsed != null) {
                return parsed;
            }
            if (s.getStoryClock() != null) {
                parsed = OutlineSegmentParser.parseEraYear(s.getStoryClock().getDisplayTime(), eraPrefix);
                if (parsed != null) {
                    return parsed;
                }
            }
            if (s.getStateSnapshot() != null) {
                parsed = OutlineSegmentParser.parseEraYear(s.getStateSnapshot().getCurrentTime(), eraPrefix);
                if (parsed != null) {
                    return parsed;
                }
            }
        }
        return null;
    }

    private static OutlineSegmentParser.OutlineSegment findPriorByYear(
            List<OutlineSegmentParser.OutlineSegment> segments, int chapterIdx, int actualYear) {
        for (int i = chapterIdx - 1; i >= 0; i--) {
            OutlineSegmentParser.OutlineSegment seg = segments.get(i);
            if (seg.yearStart() != null && actualYear >= seg.yearStart()
                    && (seg.yearEnd() == null || actualYear <= seg.yearEnd())) {
                return seg;
            }
        }
        for (int i = chapterIdx - 1; i >= 0; i--) {
            OutlineSegmentParser.OutlineSegment seg = segments.get(i);
            if (seg.yearStart() != null && seg.yearStart() <= actualYear) {
                return seg;
            }
        }
        for (int i = 0; i < chapterIdx; i++) {
            if (segments.get(i).yearStart() != null) {
                return segments.get(i);
            }
        }
        return segments.get(chapterIdx - 1);
    }

    private static OutlineSegmentParser.OutlineSegment findLaterByYear(
            List<OutlineSegmentParser.OutlineSegment> segments, int chapterIdx, int actualYear) {
        for (int i = chapterIdx + 1; i < segments.size(); i++) {
            OutlineSegmentParser.OutlineSegment seg = segments.get(i);
            if (seg.yearStart() != null && actualYear >= seg.yearStart()
                    && (seg.yearEnd() == null || actualYear <= seg.yearEnd())) {
                return seg;
            }
        }
        return segments.get(chapterIdx);
    }

    private static OutlineSegmentParser.OutlineSegment findPriorByEraYear(
            List<OutlineSegmentParser.OutlineSegment> segments, int chapterIdx, String eraPrefix, int actualEraYear) {
        for (int i = chapterIdx - 1; i >= 0; i--) {
            OutlineSegmentParser.OutlineSegment seg = segments.get(i);
            if (eraPrefix.equals(seg.eraPrefix()) && seg.eraYearStart() != null && actualEraYear >= seg.eraYearStart()
                    && (seg.eraYearEnd() == null || actualEraYear <= seg.eraYearEnd())) {
                return seg;
            }
        }
        for (int i = chapterIdx - 1; i >= 0; i--) {
            OutlineSegmentParser.OutlineSegment seg = segments.get(i);
            if (eraPrefix.equals(seg.eraPrefix()) && seg.eraYearStart() != null && seg.eraYearStart() <= actualEraYear) {
                return seg;
            }
        }
        for (int i = 0; i < chapterIdx; i++) {
            if (eraPrefix.equals(segments.get(i).eraPrefix()) && segments.get(i).eraYearStart() != null) {
                return segments.get(i);
            }
        }
        return segments.get(chapterIdx - 1);
    }

    private static OutlineSegmentParser.OutlineSegment findLaterByEraYear(
            List<OutlineSegmentParser.OutlineSegment> segments, int chapterIdx, String eraPrefix, int actualEraYear) {
        for (int i = chapterIdx + 1; i < segments.size(); i++) {
            OutlineSegmentParser.OutlineSegment seg = segments.get(i);
            if (eraPrefix.equals(seg.eraPrefix()) && seg.eraYearStart() != null && actualEraYear >= seg.eraYearStart()
                    && (seg.eraYearEnd() == null || actualEraYear <= seg.eraYearEnd())) {
                return seg;
            }
        }
        return segments.get(chapterIdx);
    }

    private static OutlineSegmentParser.OutlineSegment findPriorByAge(
            List<OutlineSegmentParser.OutlineSegment> segments, int chapterIdx, int actualAge) {
        for (int i = chapterIdx - 1; i >= 0; i--) {
            OutlineSegmentParser.OutlineSegment seg = segments.get(i);
            if (seg.ageStart() != null && actualAge >= seg.ageStart()
                    && (seg.ageEnd() == null || actualAge <= seg.ageEnd())) {
                return seg;
            }
        }
        for (int i = chapterIdx - 1; i >= 0; i--) {
            OutlineSegmentParser.OutlineSegment seg = segments.get(i);
            if (seg.ageStart() != null && seg.ageStart() <= actualAge) {
                return seg;
            }
        }
        for (int i = 0; i < chapterIdx; i++) {
            if (segments.get(i).ageStart() != null) {
                return segments.get(i);
            }
        }
        return segments.get(chapterIdx - 1);
    }

    private static OutlineSegmentParser.OutlineSegment findLaterByAge(
            List<OutlineSegmentParser.OutlineSegment> segments, int chapterIdx, int actualAge) {
        for (int i = chapterIdx + 1; i < segments.size(); i++) {
            OutlineSegmentParser.OutlineSegment seg = segments.get(i);
            if (seg.ageStart() != null && actualAge >= seg.ageStart()
                    && (seg.ageEnd() == null || actualAge <= seg.ageEnd())) {
                return seg;
            }
        }
        return segments.get(chapterIdx);
    }

    private static Set<String> extractStageTokens(String stageTag) {
        Set<String> tokens = new LinkedHashSet<>();
        if (StringUtils.isBlank(stageTag)) {
            return tokens;
        }
        for (String raw : STAGE_TOKEN_SPLIT.split(stageTag.strip())) {
            String token = raw == null ? "" : raw.strip();
            if (token.length() < 2 || PURE_YEAR_OR_AGE_TOKEN.matcher(token).matches()) {
                continue;
            }
            tokens.add(token);
            // 3 字阶段词去除通用结构虚字尾缀（如「炼气期」→「炼气」、「外门篇」→「外门」），零题材词表硬编码
            if (token.length() == 3 && STAGE_STRUCTURAL_SUFFIXES.indexOf(token.charAt(2)) >= 0) {
                String stem = token.substring(0, 2);
                if (!PURE_YEAR_OR_AGE_TOKEN.matcher(stem).matches()) {
                    tokens.add(stem);
                }
            }
        }
        return tokens;
    }

    private static String buildObjectiveStateText(List<ChapterSummaryEntity> executed) {
        StringBuilder sb = new StringBuilder();
        // 境界取最新非空值（避免旧章过时境界覆盖已突破的最新境界）
        for (int i = executed.size() - 1; i >= 0; i--) {
            String realm = executed.get(i).getCultivationRealm();
            if (StringUtils.isNotBlank(realm)) {
                sb.append(realm.trim()).append(' ');
                break;
            }
        }
        // 最新一份状态快照的时地与人物状态
        for (int i = executed.size() - 1; i >= 0; i--) {
            ChapterSummaryEntity.StoryStateSnapshot snap = executed.get(i).getStateSnapshot();
            if (snap == null || !snap.hasContent()) {
                continue;
            }
            if (StringUtils.isNotBlank(snap.getCurrentTime())) {
                sb.append(snap.getCurrentTime().trim()).append(' ');
            }
            if (StringUtils.isNotBlank(snap.getCurrentPlace())) {
                sb.append(snap.getCurrentPlace().trim()).append(' ');
            }
            if (snap.getCharacterSnapshots() != null) {
                for (ChapterSummaryEntity.StoryStateSnapshot.CharacterSnapshot cs : snap.getCharacterSnapshots()) {
                    if (cs != null && StringUtils.isNotBlank(cs.getState())) {
                        sb.append(cs.getState().trim()).append(' ');
                    }
                }
            }
            break;
        }
        // 最新 3 章地点与最新章人物状态兜底
        int from = Math.max(0, executed.size() - 3);
        for (int i = executed.size() - 1; i >= from; i--) {
            ChapterSummaryEntity s = executed.get(i);
            if (StringUtils.isNotBlank(s.getPlacePoint())) {
                sb.append(s.getPlacePoint().trim()).append(' ');
            }
            if (i == executed.size() - 1 && s.getCharacterStates() != null) {
                for (ChapterSummaryEntity.StateEntry st : s.getCharacterStates()) {
                    if (st != null && StringUtils.isNotBlank(st.getStatus())) {
                        sb.append(st.getStatus().trim()).append(' ');
                    }
                }
            }
        }
        return sb.toString().trim();
    }

    private static List<String> matchedTokens(String text, Set<String> candidates) {
        List<String> hits = new ArrayList<>();
        for (String token : candidates) {
            if (text.contains(token)) {
                hits.add(token);
            }
        }
        return hits;
    }

    private static String buildActualSnapshot(List<ChapterSummaryEntity> executed,
                                              Integer actualYear, String eraPrefix, Integer actualEraYear,
                                              Integer actualAge) {
        List<String> parts = new ArrayList<>();
        if (actualYear != null) {
            parts.add(actualYear + "年");
        }
        if (StringUtils.isNotBlank(eraPrefix) && actualEraYear != null) {
            parts.add(eraPrefix + actualEraYear + "年");
        }
        if (actualAge != null) {
            parts.add(actualAge + "岁");
        }
        for (int i = executed.size() - 1; i >= 0; i--) {
            if (StringUtils.isNotBlank(executed.get(i).getCultivationRealm())) {
                parts.add(executed.get(i).getCultivationRealm().trim());
                break;
            }
        }
        for (int i = executed.size() - 1; i >= 0; i--) {
            ChapterSummaryEntity s = executed.get(i);
            String place = s.getStateSnapshot() != null && StringUtils.isNotBlank(s.getStateSnapshot().getCurrentPlace())
                    ? s.getStateSnapshot().getCurrentPlace().trim()
                    : StringUtils.trimToNull(s.getPlacePoint());
            if (place != null) {
                parts.add(place);
                break;
            }
        }
        return String.join("｜", parts);
    }

    private static int indexOfSegment(List<OutlineSegmentParser.OutlineSegment> segments,
                                      OutlineSegmentParser.OutlineSegment target) {
        for (int i = 0; i < segments.size(); i++) {
            OutlineSegmentParser.OutlineSegment s = segments.get(i);
            if (s.startChapter() == target.startChapter() && s.endChapter() == target.endChapter()) {
                return i;
            }
        }
        return -1;
    }

    private static OutlineSegmentParser.OutlineSegment nextSegmentAfter(
            List<OutlineSegmentParser.OutlineSegment> segments, OutlineSegmentParser.OutlineSegment seg) {
        if (segments == null || seg == null) {
            return null;
        }
        int idx = indexOfSegment(segments, seg);
        return idx >= 0 && idx + 1 < segments.size() ? segments.get(idx + 1) : null;
    }

    private StoryPacing() {
    }

    /**
     * 从一段自由文本里解析年份（全书唯一的年份解析口径）：
     * 优先四位阿拉伯数字后接“年”，其次四位中文数字后接“年”；都取不到返回 null。
     *
     * 两种格式都必须识别：同一时间线可能切换年份写法。遗漏中文写法会使解析器
     * 回溯到更早的阿拉伯年份，将已经推进的时间误判为停滞，
     * 导致规划侧重复注入跳年任务、观测侧误报滞后。
     */
    public static Integer parseYear(String text) {
        if (StringUtils.isBlank(text)) {
            return null;
        }
        Matcher arabic = YEAR.matcher(text);
        if (arabic.find()) {
            return Integer.parseInt(arabic.group(1));
        }
        Matcher cn = CN_YEAR.matcher(text);
        if (cn.find()) {
            Integer parsed = digitsToYear(cn.group(1));
            if (parsed != null) {
                return parsed;
            }
        }
        // 千/百/十位值式年份——少见格式的兜底
        Matcher hk = HK_FINANCE_YEAR.matcher(text);
        if (hk.find()) {
            Integer parsed = hkFinanceToYear(hk);
            if (parsed != null) {
                return parsed;
            }
        }
        return null;
    }

    /** 四位中文数字字符 → 年份（"二〇〇八" → 2008）；任一位不可识别返回 null */
    private static Integer digitsToYear(String fourDigits) {
        int year = 0;
        for (int i = 0; i < fourDigits.length(); i++) {
            Integer d = CN_DIGIT.get(fourDigits.charAt(i));
            if (d == null) {
                return null;
            }
            year = year * 10 + d;
        }
        return year;
    }

    /**
     * 位值式年份："两千零八年"→2008、"一千九百八十七年"→1987。
     * 读法：先取千位，再把尾巴里的"某百/某十/某"逐项累加；"两"按 2 处理。
     */
    private static Integer hkFinanceToYear(Matcher m) {
        char thousandChar = m.group(1).charAt(0);
        Integer thousand = (thousandChar == '两') ? 2 : CN_DIGIT.get(thousandChar);
        if (thousand == null) {
            return null;
        }
        int year = thousand * 1000;
        String tail = m.group(2);
        if (StringUtils.isBlank(tail)) {
            return year;
        }
        Integer pending = null; // 尚未落位的数字（如"九百"里的九）
        for (int i = 0; i < tail.length(); i++) {
            char c = tail.charAt(i);
            if (c == '百') {
                year += (pending == null ? 1 : pending) * 100;
                pending = null;
            } else if (c == '十') {
                year += (pending == null ? 1 : pending) * 10;
                pending = null;
            } else {
                Integer d = CN_DIGIT.get(c);
                if (d != null) {
                    // 单位前的数字先挂起；连续数字（"零八"这种）直接落位到更低位
                    if (pending != null) {
                        year += pending;
                    }
                    pending = d;
                }
            }
        }
        if (pending != null) {
            year += pending;
        }
        return year;
    }

    /** 当前时序锚年份：从最新章向前找第一个可解析年份的 timePoint；全书未写或摘要均无时间记录时返回 null */
    public static Integer latestAnchorYear(List<ChapterSummaryEntity> chapters) {
        if (chapters == null) {
            return null;
        }
        for (int i = chapters.size() - 1; i >= 0; i--) {
            ChapterSummaryEntity s = chapters.get(i);
            if (s == null || StringUtils.isBlank(s.establishedTimePoint())) {
                continue;
            }
            Integer year = parseYear(s.establishedTimePoint());
            if (year != null) {
                return year;
            }
        }
        return null;
    }

    /** 大纲对 chapterNo 所在段预算的起始年份；大纲缺该段、超纲或段无数值年份（境界纪年等）时返回 null（豁免跳接） */
    public static Integer budgetStartYear(String chapterGoal, int chapterNo) {
        if (StringUtils.isBlank(chapterGoal)) {
            return null;
        }
        OutlineSegmentParser.Outline outline = OutlineSegmentParser.parse(chapterGoal);
        if (outline.isEmpty()) {
            return null;
        }
        OutlineSegmentParser.OutlineSegment budget = outline.segmentFor(chapterNo);
        return budget == null ? null : budget.yearStart();
    }

    // ==================== 年龄 ====================

    /**
     * 年龄类事实的 subject 识别词（与 {@code ConsistencyIndexService.AGE_SUBJECT_KEYWORDS} 同源）。
     *
     * 刻意不含裸"岁"字：subject 是模型自由写的短串，含"岁"不等于在陈述当前年龄——
     * 实测反例：「角色甲幼时留下的旧物」（叙述"六年前九岁时涂过的旧纸"）也含"岁"，
     * 被误当作当前年龄读成 4 岁，直接让体检报出"年龄滞后 7 岁"的假 CRITICAL。
     * 只有"年龄/月龄/岁数"这类**状态词**才代表当前状态。
     */
    private static final String[] AGE_SUBJECT_KEYWORDS = {"月龄", "年龄", "岁数"};

    /** 年龄值：阿拉伯数字 + 岁（整串匹配，"11 岁"） */
    private static final Pattern ARABIC_AGE = Pattern.compile("(\\d{1,3})\\s*岁");
    /** 年龄值：中文数字 + 岁（整串匹配，"十一岁"） */
    private static final Pattern CN_AGE = Pattern.compile("([一二三四五六七八九十]{1,3})\\s*岁");
    /** 年龄值：纯中文数字（整串匹配，"十一"——摘要 age 事实的 value 有时不带"岁"） */
    private static final Pattern CN_NUMERAL_ONLY = Pattern.compile("[一二三四五六七八九十]{1,3}");

    /** 年龄取数所用的状态词命中判断（供观测层与规划层共用同一口径） */
    public static boolean isAgeSubject(String subject) {
        if (StringUtils.isBlank(subject)) {
            return false;
        }
        for (String keyword : AGE_SUBJECT_KEYWORDS) {
            if (subject.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 从年龄值串里解析岁数（全书唯一的年龄取数口径）：
     * 兼容阿拉伯（"9岁" "11 岁" "14"）与中文数字（"九岁" "十一岁" "十一"）；其余返回 null。
     *
     * 整体匹配而非全文搜索：只有"整串就是年龄"才算数。一旦改成在长串里找数字，
     * "六年前九岁"这类叙述也会被读出 9 岁——这正是体检误报年龄滞后的成因之一。
     * 月龄写法（"十一个月"）同样返回 null：它是月不是岁，当 11 岁用会把婴儿读成少年；
     * 调用方拿到 null 即豁免该维度，不臆造。
     */
    public static Integer parseAge(String value) {
        if (StringUtils.isBlank(value)) {
            return null;
        }
        String trimmed = value.trim();
        // 纯数字（"14"）——最明确的写法
        if (trimmed.matches("\\d{1,3}")) {
            return Integer.parseInt(trimmed);
        }
        // 阿拉伯数字 + 岁（"9岁" "11 岁"）——整串匹配
        Matcher arabic = ARABIC_AGE.matcher(trimmed);
        if (arabic.matches()) {
            return Integer.parseInt(arabic.group(1));
        }
        // 中文数字 + 岁（"九岁" "十一岁"）——整串匹配
        Matcher cn = CN_AGE.matcher(trimmed);
        if (cn.matches()) {
            return OutlineSegmentParser.chineseNumeral(cn.group(1));
        }
        // 纯中文数字（"十一" "四"）——实录：摘要 age 事实的 value 有时不带"岁"
        if (CN_NUMERAL_ONLY.matcher(trimmed).matches()) {
            return OutlineSegmentParser.chineseNumeral(trimmed);
        }
        return null;
    }

    /**
     * 当前主角年龄：从最新章向前找第一条**状态类**年龄事实（subject 含 年龄/月龄/岁数）。
     *
     * 回溯语义与 {@link #latestAnchorYear} 一致：越靠近末章越新；找不到返回 null
     * （调用方据此豁免该维度，不臆造）。
     */
    public static Integer latestAnchorAge(List<ChapterSummaryEntity> chapters) {
        if (chapters == null) {
            return null;
        }
        for (int i = chapters.size() - 1; i >= 0; i--) {
            ChapterSummaryEntity s = chapters.get(i);
            if (s == null || s.getConsistencyFacts() == null) {
                continue;
            }
            for (ChapterSummaryEntity.ConsistencyFact f : s.getConsistencyFacts()) {
                if (f == null || f.getType() == null || !"NUMBER".equalsIgnoreCase(f.getType().trim())) {
                    continue;
                }
                if (!isAgeSubject(f.getSubject())) {
                    continue;
                }
                Integer age = parseAge(f.getValue());
                if (age != null) {
                    return age;
                }
            }
        }
        return null;
    }

    // ==================== 大纲重锚 ====================

    /**
     * 重锚后的段预算：大纲段时间标记按正文实际锚点整体平移后的取值。
     *
     * @param yearStart/yearEnd 平移后的段预算年份（原段无年份时为 null）
     * @param ageStart/ageEnd   平移后的段预算年龄
     * @param shiftYears        平移量（正 = 大纲跑在正文前面、预算向后让；0 = 无滞后）
     */
    public record SlidBudget(Integer yearStart, Integer yearEnd, Integer ageStart, Integer ageEnd, int shiftYears) {
    }

    /**
     * **重锚平移量**：大纲段起始年份到正文实际锚点的距离（大纲跑在正文前面为正）。
     * 同一次蓝图生成/校验内的所有段必须共用**同一个**平移量（从段首所在段计算），
     * 否则多段窗口的段间距会被压乱——调用方不得逐段各算各的。
     * 锚点缺失（全书未写/摘要无时间记录）或段无数值年份（境界纪年）时返回 null（不平移，不臆造）。
     */
    public static Integer calendarShiftYears(OutlineSegmentParser.OutlineSegment seg, Integer anchorYear) {
        if (seg == null || anchorYear == null || seg.yearStart() == null) {
            return null;
        }
        return seg.yearStart() - anchorYear;
    }

    /**
     * 按平移量滑动段预算。年龄维度优先用独立平移量（{@code shiftAges}，由调用方按
     * 实际年龄锚计算；年龄≠年份，生日在年内漂移）；取不到时退用年份平移量（一岁≈一年）。
     * shiftYears 为 null（无锚/无预算）时原样返回，不平移。
     */
    public static SlidBudget slideSegment(OutlineSegmentParser.OutlineSegment seg,
                                          Integer shiftYears, Integer shiftAges) {
        if (seg == null || shiftYears == null) {
            return new SlidBudget(seg == null ? null : seg.yearStart(), seg == null ? null : seg.yearEnd(),
                    seg == null ? null : seg.ageStart(), seg == null ? null : seg.ageEnd(), 0);
        }
        int ageShift = shiftAges != null ? shiftAges : shiftYears;
        return new SlidBudget(
                seg.yearStart() == null ? null : seg.yearStart() - shiftYears,
                seg.yearEnd() == null ? null : seg.yearEnd() - shiftYears,
                seg.ageStart() == null ? null : seg.ageStart() - ageShift,
                seg.ageEnd() == null ? null : seg.ageEnd() - ageShift,
                shiftYears);
    }

    // ==================== 阶段窗口的时间预算 ====================

    /**
     * 阶段窗口的时间预算 = **正文锚点 + 本窗口章号区间在大纲里自身跨过的时间**。
     *
     * 只取窗口起止章之间的大纲时间增量，加在正文事实锚上。
     * 段内按章号线性插值，单一年份段视为常数。
     * 不提前继承后段段末，也不把尚未实现的计划声明变成后续永久下限。
     *
     * 预算不设上限：本方法不限制"故事能走多远"——正文真推进了锚点随之前移；
     * 大纲若给本窗口安排了十年跨度，增量就是十年，照常放行。
     *
     * @param anchor       正文实际锚点（年份或年龄）；为 null 时返回 null（调用方退回旧口径）
     * @param ageDimension true=年龄维度，false=年份维度
     */
    public static Integer pacedBudget(OutlineSegmentParser.Outline outline, Integer startChapter,
                                      Integer endChapter, Integer anchor, boolean ageDimension) {
        if (outline == null || anchor == null || startChapter == null || endChapter == null) {
            return null;
        }
        Integer atStart = outlineTimeAt(outline, startChapter, ageDimension);
        Integer atEnd = outlineTimeAt(outline, endChapter, ageDimension);
        if (atStart == null || atEnd == null) {
            return null;
        }
        return anchor + Math.max(0, atEnd - atStart);
    }

    /**
     * 大纲在指定章号处的时间值：段内按章号线性插值，单一年份的段为常数。
     * 章号超出大纲覆盖时取最近的一段（末段/首段），与 {@code segmentFor} 的 fail-soft 口径一致。
     */
    public static Integer outlineTimeAt(OutlineSegmentParser.Outline outline, int chapterNo, boolean ageDimension) {
        if (outline == null || outline.segments().isEmpty()) {
            return null;
        }
        List<OutlineSegmentParser.OutlineSegment> segments = outline.segments();
        OutlineSegmentParser.OutlineSegment seg = outline.segmentFor(chapterNo);
        if (seg == null) {
            int lastEnd = segments.get(segments.size() - 1).endChapter();
            seg = chapterNo > lastEnd ? segments.get(segments.size() - 1) : segments.get(0);
        }
        Integer start = ageDimension ? seg.ageStart() : seg.yearStart();
        Integer end = ageDimension ? seg.ageEnd() : seg.yearEnd();
        if (start == null) {
            return end;
        }
        if (end == null || end.equals(start)) {
            return start;
        }
        int span = Math.max(1, seg.endChapter() - seg.startChapter() + 1);
        if (span == 1) {
            return start;
        }
        int offset = Math.min(Math.max(chapterNo, seg.startChapter()), seg.endChapter()) - seg.startChapter();
        // 分母取 span-1：段首章 = yearStart、**段末章 = yearEnd**。用 span 作分母时末章只到
        // start + (span-1)/span 的进度，段末年永远差一点——快进段（10 章跨 3 年）会少算 0.3 年
        return start + (int) Math.round((double) offset * (end - start) / (span - 1));
    }
}
