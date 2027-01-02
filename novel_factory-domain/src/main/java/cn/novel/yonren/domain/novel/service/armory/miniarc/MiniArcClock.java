package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcFactChange;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.BibleFact;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate;
import cn.novel.yonren.domain.novel.service.armory.plan.ContinuityRhythmPolicy;
import cn.novel.yonren.domain.novel.service.armory.plan.StoryPacing;
import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 小幕模式的确定性叙事时钟：以章末 {@link StoryClock} 为唯一状态，不依赖摘要自由文本猜日期。
 *
 * <p>推进规则：
 * 1. 章内跨度 = {@code startOffsetDays + spanDays}（均为非负钳制，未配置时兼容旧 deltaDays）；
 * 2. 已知公历基准时按结构化跨度推算，仅在跨度缺失时采纳不倒退的展示日期；
 *    首个明确日期可建立基准，起止日期与星期一同推导；
 * 3. 无可靠公历锚时只累加天数，保留作者给出的纪年/季节展示文本，不编造公历日期。
 */
public final class MiniArcClock {

    private MiniArcClock() {
    }

    /** 本章规划确定的起止时钟；start 为开场时刻，end 为章末时刻（均与上一章末衔接）。 */
    public record ChapterClock(StoryClock start, StoryClock end) {
    }

    /** 从历史摘要链读取上一章末的可信时钟。 */
    public static StoryClock previousClock(List<ChapterSummaryEntity> history) {
        return ContinuityRhythmPolicy.latestClock(history, null);
    }

    /** 从历史摘要链读取上一章末的可信公历日期锚。 */
    public static StoryDate previousDate(List<ChapterSummaryEntity> history) {
        return ContinuityRhythmPolicy.latestDate(history, null);
    }

    /**
     * 计算本章起止时钟（含小幕首章的幕间跳时）。
     *
     * @param prevClock 上一章末时钟（可为 null，首章从第 0 天起步）
     * @param prevDate  上一章末公历日期锚（可为 null）
     * @param continuity 本章计划的时间契约（startOffsetDays/spanDays/startPhase/endPhase/displayTime）
     * @param timeAdvance 兼容旧字段（仅在无结构化时间字段时兜底）
     * @param arcEntry 仅小幕首章传入当前幕的幕间跳时；其余章传 null
     */
    public static ChapterClock resolve(StoryClock prevClock, StoryDate prevDate,
                                       ChapterContinuity continuity, String timeAdvance,
                                       ChapterSummaryEntity.ArcStart arcEntry) {
        StoryClock baseClock = prevClock;
        StoryDate baseDate = prevDate;
        if (arcEntry != null) {
            Integer jumpDays = arcEntry.getEntryStartOffsetDays();
            String jumpText = arcEntry.getEntryTimeText();
            if ((jumpDays != null && jumpDays > 0) || StringUtils.isNotBlank(jumpText)) {
                baseClock = jumpForArcStart(prevClock, prevDate, jumpDays, jumpText);
                if (baseClock != null) {
                    baseDate = StoryDate.parseRangeEnd(baseClock.getDisplayTime(), prevDate);
                }
            }
        }
        return resolve(baseClock, baseDate, continuity, timeAdvance);
    }

    /**
     * 计算本章起止时钟。
     *
     * @param prevClock 上一章末时钟（可为 null，首章从第 0 天起步）
     * @param prevDate  上一章末公历日期锚（可为 null）
     * @param continuity 本章计划的时间契约（startOffsetDays/spanDays/startPhase/endPhase/displayTime）
     * @param timeAdvance 兼容旧字段（仅在无结构化时间字段时兜底）
     */
    public static ChapterClock resolve(StoryClock prevClock, StoryDate prevDate,
                                       ChapterContinuity continuity, String timeAdvance) {
        int baseDays = prevClock == null || prevClock.getElapsedDays() == null
                ? 0 : Math.max(0, prevClock.getElapsedDays());
        int offset = 0;
        int span = 0;
        if (continuity != null) {
            if (continuity.getStartOffsetDays() != null) {
                offset = clampDays(continuity.getStartOffsetDays());
            } else if (continuity.getMode() == ChapterContinuity.ContinuityMode.TIME_SKIP) {
                offset = continuity.getDeltaDays() == null ? 1 : clampDays(continuity.getDeltaDays());
            }
            if (continuity.getSpanDays() != null) {
                span = clampDays(continuity.getSpanDays());
            }
        }
        String timeText = continuity != null && StringUtils.isNotBlank(continuity.getDisplayTime())
                ? continuity.getDisplayTime().trim()
                : StringUtils.trimToNull(timeAdvance);

        StoryClock.DayPhase startPhase = continuity == null ? null : continuity.getStartPhase();
        StoryClock.DayPhase endPhase = continuity == null ? null : continuity.getEndPhase();
        if (startPhase == null || !startPhase.isSpecified()) {
            startPhase = prevClock == null || prevClock.getDayPhase() == null
                    ? StoryClock.DayPhase.UNSPECIFIED : prevClock.getDayPhase();
        }
        if (endPhase == null || !endPhase.isSpecified()) {
            endPhase = startPhase;
        }
        String climate = continuity != null && StringUtils.isNotBlank(continuity.getClimateOrSeason())
                ? continuity.getClimateOrSeason().trim()
                : (prevClock == null ? null : prevClock.getClimateOrSeason());

        StoryDate explicitEnd = StoryDate.parseRangeEnd(timeText, prevDate);
        boolean structured = continuity != null
                && (continuity.getStartOffsetDays() != null || continuity.getSpanDays() != null);
        if (!structured && prevDate != null && explicitEnd != null && !explicitEnd.isBefore(prevDate)) {
            offset = prevDate.daysUntil(explicitEnd);
        }
        StoryDate endDate = prevDate == null ? explicitEnd : prevDate.plusDays(offset + span);
        StoryDate startDate = endDate == null ? null : endDate.plusDays(-span);
        int endDays = baseDays + offset + span;
        if (offset == 0 && prevClock != null) {
            startPhase = laterPhase(prevClock.getDayPhase(), startPhase);
        }
        if (span == 0) {
            endPhase = laterPhase(startPhase, endPhase);
        }
        String displayTime = endDate != null ? formatDate(endDate, endPhase)
                : StringUtils.defaultIfBlank(timeText, prevClock == null ? null : prevClock.getDisplayTime());

        StoryClock start = StoryClock.builder()
                .elapsedDays(baseDays + offset)
                .dayPhase(startPhase)
                .climateOrSeason(climate)
                .displayTime(startDate != null ? formatDate(startDate, startPhase) : displayTime)
                .build();
        StoryClock end = StoryClock.builder()
                .elapsedDays(endDays)
                .dayPhase(endPhase)
                .climateOrSeason(climate)
                .displayTime(displayTime)
                .build();
        return new ChapterClock(start, end);
    }

    /** 把本章确定性时钟写回摘要：摘要模型无权篡改或倒退时钟，正文明确修正须经引文核对后由调用方传入。 */
    public static void bindSummaryClock(ChapterSummaryEntity summary, StoryClock endClock) {
        if (summary == null || endClock == null) {
            return;
        }
        summary.setStoryClock(endClock);
        if (StringUtils.isNotBlank(endClock.getDisplayTime())) {
            summary.setTimePoint(endClock.getDisplayTime());
            summary.setTimePointScope("CURRENT");
        }
    }

    /**
     * 正文明确写出不同日期且引文已核对时，用正文日期修正本章末时钟；
     * 无法解析或早于本章开场时保留候选时钟。
     */
    public static ChapterClock applyEvidence(StoryClock prevClock, StoryDate prevDate,
                                             ChapterClock candidate, String evidenceText) {
        if (candidate == null || StringUtils.isBlank(evidenceText)) {
            return candidate;
        }
        StoryClock start = candidate.start();
        StoryDate startDate = StoryDate.parseRangeEnd(start.getDisplayTime(), prevDate);
        StoryDate explicitEnd = StoryDate.parseRangeEnd(evidenceText, startDate);
        if (explicitEnd == null || (startDate != null && explicitEnd.isBefore(startDate))) {
            return candidate;
        }
        int span = startDate == null ? candidate.end().getElapsedDays() - start.getElapsedDays()
                : startDate.daysUntil(explicitEnd);
        StoryClock.DayPhase phase = StoryClock.parsePhase(evidenceText);
        if (!phase.isSpecified()) {
            phase = candidate.end().getDayPhase();
        }
        if (span == 0) {
            phase = laterPhase(start.getDayPhase(), phase);
        }
        if (startDate == null) {
            start = StoryClock.builder().elapsedDays(start.getElapsedDays()).dayPhase(start.getDayPhase())
                    .climateOrSeason(start.getClimateOrSeason())
                    .displayTime(formatDate(explicitEnd.plusDays(-span), start.getDayPhase())).build();
        }
        StoryClock end = StoryClock.builder().elapsedDays(start.getElapsedDays() + span).dayPhase(phase)
                .climateOrSeason(candidate.end().getClimateOrSeason()).displayTime(formatDate(explicitEnd, phase)).build();
        return new ChapterClock(start, end);
    }

    /**
     * 幕间跳时：以当前时钟为基准叠加一次开场偏移。
     * 明确公历日期按真实日差推进；只有纯天数则只记天数；未知月长/纪年保留展示文本不编造日期。
     * 目标早于当前时保持当前并返回原时钟（单调不倒退）。
     */
    public static StoryClock jumpForArcStart(StoryClock current, StoryDate currentDate,
                                             Integer offsetDays, String timeText) {
        int baseDays = current == null || current.getElapsedDays() == null
                ? 0 : Math.max(0, current.getElapsedDays());
        int offset = offsetDays == null ? 0 : clampDays(offsetDays);
        StoryDate target = StoryDate.parseRangeEnd(timeText, currentDate);
        if (target != null && currentDate != null) {
            if (target.isBefore(currentDate)) {
                return current;
            }
            offset = currentDate.daysUntil(target);
        } else if (target == null && offset == 0 && StringUtils.isBlank(timeText)) {
            return current;
        }
        StoryClock.DayPhase phase = StoryClock.parsePhase(StringUtils.defaultString(timeText));
        if (current != null && (!phase.isSpecified() || offset == 0)) {
            phase = laterPhase(current.getDayPhase(), phase);
        }
        if (target == null && currentDate != null) {
            target = currentDate.plusDays(offset);
        }
        String display = target != null ? formatDate(target, phase)
                : StringUtils.defaultIfBlank(timeText, current == null ? null : current.getDisplayTime());
        return StoryClock.builder().elapsedDays(baseDays + offset).dayPhase(phase)
                .climateOrSeason(current == null ? null : current.getClimateOrSeason()).displayTime(display)
                .build();
    }

    public static String formatDate(StoryDate date, StoryClock.DayPhase phase) {
        if (date == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(date.year()).append("年").append(date.month()).append("月").append(date.day()).append("日");
        sb.append(" ").append(StoryDate.formatDayOfWeekCn(date.dayOfWeek()));
        if (phase != null && phase.isSpecified()) {
            sb.append(" ").append(phase.label());
        }
        return sb.toString();
    }

    private static StoryClock.DayPhase laterPhase(StoryClock.DayPhase a, StoryClock.DayPhase b) {
        return a != null && (b == null || a.order() > b.order()) ? a : b;
    }

    private static int clampDays(Integer days) {
        return days == null ? 0 : Math.max(0, days);
    }

    // ==================== 整幕整理：逐章实写时间和旧幕末时钟 ====================

    private static final java.util.regex.Pattern NON_CURRENT = java.util.regex.Pattern.compile(
            "(?:回忆起?|想起|约好|约定|约在|定于|定在|订好|订在|预约|打算|计划|商定|说好|承诺|答应)\\D{0,4}$");
    private static final java.util.regex.Pattern YEAR_PREFIX = java.util.regex.Pattern.compile("^(\\d{4})年");
    private static final java.util.regex.Pattern ANY_YEAR = java.util.regex.Pattern.compile("(\\d{4})年");
    private static final java.util.regex.Pattern ARABIC_MONTH = java.util.regex.Pattern.compile("(1[0-2]|0?[1-9])月");
    private static final java.util.regex.Pattern CN_MONTH = java.util.regex.Pattern.compile("(十二|十一|十|九|八|七|六|五|四|三|二|一|正|腊)月");
    private static final java.util.regex.Pattern NEW_YEAR_TRANSITION = java.util.regex.Pattern.compile(
            "过年|春节|除夕|大年初一|正月|元旦|开春|来年|次年|新的一年|跨年");

    /** 整幕整理得出的主线时间结果：仅幕末章入账。 */
    public record ArcTime(StoryClock clock, String timePoint, String timePointEvidence, String timePointScope) {
    }

    /**
     * 以实写正文为依据计算本幕末主线时钟：
     * 上次实际时钟与精确锚只在正文给出可靠绝对日期或明确相对天数时用于推算；
     * 模糊精度保留原文表述并标记未确认（PENDING），未确认天数不填零猜测，回忆/未来约定不推进时钟。
     */
    public static ArcTime resolveArcTime(StoryClock prevClock, StoryDate prevDate, String timePoint,
                                         String timeEvidence, Integer deltaDays, String manuscript) {
        int baseElapsed = prevClock == null || prevClock.getElapsedDays() == null
                ? 0 : Math.max(0, prevClock.getElapsedDays());
        String evidence = StringUtils.trimToNull(timeEvidence);
        String text = StringUtils.trimToNull(timePoint);
        String climate = prevClock == null ? null : prevClock.getClimateOrSeason();
        int at = evidence == null || manuscript == null ? -1 : manuscript.indexOf(evidence);
        // 单独星期没有说明相隔几周，不能消耗日历天数。
        StoryDate requested = StoryDate.parseAbsolute(text, prevDate);
        if (requested == null && (StoryDate.hasNonDeferredNextDay(text)
                || StringUtils.containsAny(text, "同日", "当日", "当晚", "当天", "后", "过了", "经过", "隔了"))) {
            requested = StoryDate.advanceFromRelative(text, prevDate);
        }
        boolean supported = at >= 0 && text != null && !nonCurrent(manuscript, at, evidence, text);
        // 模糊时间保留有依据的年份锚：正文直出、同年单调推进、或有跨年/回绕依据的 +1 年；无依据沿用旧年时剥除。
        if (supported && requested == null && prevDate == null) {
            var year = YEAR_PREFIX.matcher(text);
            if (year.find() && !manuscript.contains(year.group())) {
                int candidateYear = Integer.parseInt(year.group(1));
                if (!yearSupportedByPreviousClock(prevClock, candidateYear, text, manuscript)) {
                    text = StringUtils.trimToNull(text.substring(year.end()));
                    supported = text != null;
                }
            }
        }
        if (supported && requested != null) {
            supported = requested.equals(StoryDate.parseRangeEnd(evidence, prevDate))
                    && (prevDate == null || !requested.isBefore(prevDate));
        }
        if (!supported) {
            // 不把已排除的日期或经过天数带进下一幕。
            String previous = prevClock == null ? null : prevClock.getDisplayTime();
            return new ArcTime(prevClock, previous, null, "PENDING");
        }

        int elapsed = baseElapsed;
        if (requested != null && prevDate != null) {
            elapsed += prevDate.daysUntil(requested);
        } else if (deltaDays != null && deltaDays > 0 && StoryDate.supportsElapsedDays(evidence, deltaDays)) {
            elapsed += deltaDays;
        }
        StoryClock.DayPhase phase = StoryClock.parsePhase(evidence);
        if (!phase.isSpecified() && prevClock != null && requested != null && requested.equals(prevDate)) {
            phase = prevClock.getDayPhase();
        }
        String display = requested == null ? text : formatDate(requested, phase);
        StoryClock clock = StoryClock.builder().elapsedDays(elapsed).dayPhase(phase)
                .climateOrSeason(climate).displayTime(display).build();
        return new ArcTime(clock, display, evidence, requested == null ? "PENDING" : "CURRENT");
    }

    private static boolean yearSupportedByPreviousClock(StoryClock prevClock, int candidateYear,
                                                        String text, String manuscript) {
        if (prevClock == null || StringUtils.isBlank(prevClock.getDisplayTime())) {
            return false;
        }
        String prevDisplay = prevClock.getDisplayTime();
        var prevYearMatcher = ANY_YEAR.matcher(prevDisplay);
        if (!prevYearMatcher.find()) {
            return false;
        }
        int prevYear = Integer.parseInt(prevYearMatcher.group(1));
        Integer prevMonth = roughMonth(prevDisplay);
        Integer curMonth = roughMonth(text);
        boolean prevYearEnd = StringUtils.containsAny(prevDisplay, "除夕", "岁末", "年底", "腊月");
        boolean crossedNewYear = NEW_YEAR_TRANSITION.matcher(StringUtils.defaultString(manuscript)).find();

        if (candidateYear == prevYear) {
            if (prevYearEnd || crossedNewYear) {
                return false;
            }
            return prevMonth != null && curMonth != null && curMonth >= prevMonth;
        }
        if (candidateYear == prevYear + 1) {
            if (prevYearEnd || crossedNewYear) {
                return true;
            }
            return prevMonth != null && curMonth != null && curMonth < prevMonth;
        }
        return false;
    }

    private static Integer roughMonth(String text) {
        if (StringUtils.isBlank(text)) {
            return null;
        }
        var arabic = ARABIC_MONTH.matcher(text);
        if (arabic.find()) {
            return Integer.parseInt(arabic.group(1));
        }
        var cn = CN_MONTH.matcher(text);
        if (cn.find()) {
            return switch (cn.group(1)) {
                case "一", "正" -> 1;
                case "二" -> 2;
                case "三" -> 3;
                case "四" -> 4;
                case "五" -> 5;
                case "六" -> 6;
                case "七" -> 7;
                case "八" -> 8;
                case "九" -> 9;
                case "十" -> 10;
                case "十一" -> 11;
                case "十二", "腊" -> 12;
                default -> null;
            };
        }
        if (StringUtils.containsAny(text, "除夕", "岁末", "年底")) return 12;
        if (StringUtils.containsAny(text, "元旦", "年初", "春节")) return 1;
        if (StringUtils.containsAny(text, "春", "清明")) return 3;
        if (StringUtils.containsAny(text, "夏", "暑", "端午")) return 6;
        if (StringUtils.containsAny(text, "秋", "中秋", "霜降")) return 9;
        if (StringUtils.containsAny(text, "冬", "寒")) return 11;
        return null;
    }

    private static boolean nonCurrent(String manuscript, int at, String evidence, String text) {
        int pos = evidence.indexOf(text);
        if (pos < 0) {
            var number = java.util.regex.Pattern.compile("\\d").matcher(evidence);
            pos = number.find() ? number.start() : 0;
        }
        // 引文可能恰好从日期起，仍要看正文中紧贴它的前缀。
        return NON_CURRENT.matcher(manuscript).region(Math.max(0, at + pos - 16), at + pos).find()
                || StoryDate.firstDeferredAppointmentStart(evidence) >= 0;
    }

    /** 最近一次实写记录的时间展示文本：只读最近一条，不向前捞旧精确日期伪装成当前日期。 */
    public static String latestTimeDisplay(List<ChapterSummaryEntity> history) {
        if (history == null || history.isEmpty()) {
            return null;
        }
        List<ChapterSummaryEntity> ordered = history.stream()
                .filter(s -> s != null && s.getChapterNo() != null)
                .sorted(java.util.Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();
        for (int i = ordered.size() - 1; i >= 0; i--) {
            ChapterSummaryEntity s = ordered.get(i);
            if (StringUtils.isNotBlank(s.getTimePoint())) {
                return s.getTimePoint().trim() + (s.hasUnconfirmedTime() ? "（时间精度有限，勿当作精确日期推算）" : "");
            }
            if (s.getStoryClock() != null && StringUtils.isNotBlank(s.getStoryClock().getDisplayTime())) {
                return s.getStoryClock().getDisplayTime().trim();
            }
        }
        return null;
    }

    /** 上次精确公历日期锚：仅当最近一次带时间的实写记录本身精确时才返回，否则 null。 */
    public static StoryDate latestExactDate(List<ChapterSummaryEntity> history) {
        if (history == null || history.isEmpty()) {
            return null;
        }
        List<ChapterSummaryEntity> ordered = history.stream()
                .filter(s -> s != null && s.getChapterNo() != null)
                .sorted(java.util.Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();
        for (int i = ordered.size() - 1; i >= 0; i--) {
            ChapterSummaryEntity s = ordered.get(i);
            if (s.hasUnconfirmedTime()) {
                return null;
            }
            String display = s.getStoryClock() != null ? s.getStoryClock().getDisplayTime() : s.getTimePoint();
            if (StringUtils.isBlank(display)) {
                display = s.getTimePoint();
            }
            if (StringUtils.isNotBlank(display)) {
                return StoryDate.parseAbsolute(display, null);
            }
        }
        return null;
    }

    /** 最近一次实写时钟（供幕间相对推进基准；无则回退最近已确认时钟）。 */
    public static StoryClock latestWrittenClock(List<ChapterSummaryEntity> history) {
        if (history == null || history.isEmpty()) {
            return previousClock(history);
        }
        List<ChapterSummaryEntity> ordered = history.stream()
                .filter(s -> s != null && s.getChapterNo() != null)
                .sorted(java.util.Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();
        for (int i = ordered.size() - 1; i >= 0; i--) {
            if (ordered.get(i).getStoryClock() != null) {
                return ordered.get(i).getStoryClock();
            }
        }
        return previousClock(history);
    }

    /**
     * 实写节点按章追加。分章合并后保留章内全部已核实的时间节点（{@code chapterTimeNodes}），
     * 主 {@code timePoint} 默认取章内最后一条有依据节点，但若末条仅为无年份/学段/月季的弱时间词，
     * 而同章更早段落已确立年份或学段强锚，则主节点优先保留该强锚，防止短章合并吞噬关键时间锚。
     */
    public static void bindChapterTime(ChapterSummaryEntity summary, MiniArcSplitter.ChapterSlice slice,
                                       List<MiniArcSplitter.CutItem> cuts, List<ChapterSummaryEntity> history,
                                       ArcTime legacyEnd) {
        var paragraphs = MiniArcSplitter.paragraphs(slice.content());
        record ValidCutTime(int localParagraph, ArcTime time, int rank) {
        }
        List<ValidCutTime> valid = new java.util.ArrayList<>();
        if (cuts != null) {
            for (int i = 0; i < cuts.size(); i++) {
                var cut = cuts.get(i);
                if (cut == null || cut.getEnd() == null) continue;
                String text = StringUtils.trimToNull(cut.getTimePoint());
                Integer p = cut.getTimeParagraph();
                if (text == null || p == null || p > cut.getEnd() || (i > 0 && p <= cuts.get(i - 1).getEnd())
                        || p < slice.startParagraph() || p > slice.endParagraph()) continue;
                int local = p - slice.startParagraph() + 1;
                if (local < 1 || local > paragraphs.size()) continue;
                String source = paragraphs.get(local - 1).text();
                if (!source.contains(text)) continue;
                // 稀疏节点之间可能已过数日，不能拿上一个日期替相对短句补全年月日。
                ArcTime time = resolveArcTime(latestWrittenClock(history), null, text, text, null, source);
                if (time.timePointEvidence() == null || earlierThanHistory(time.timePoint(), history)) continue;
                valid.add(new ValidCutTime(local, time, timeAnchorRank(time.timePoint())));
            }
        }
        if (!valid.isEmpty()) {
            if (valid.size() > 1) {
                List<ChapterSummaryEntity.ChapterTimeNode> nodes = new java.util.ArrayList<>(valid.size());
                for (ValidCutTime v : valid) {
                    nodes.add(new ChapterSummaryEntity.ChapterTimeNode(
                            v.localParagraph(), v.time().timePoint(), v.time().timePointEvidence(), v.time().timePointScope()));
                }
                summary.setChapterTimeNodes(List.copyOf(nodes));
            }
            ValidCutTime chosen = valid.get(valid.size() - 1);
            if (chosen.rank() == 0) {
                for (int i = valid.size() - 2; i >= 0; i--) {
                    if (valid.get(i).rank() == 2) {
                        chosen = valid.get(i);
                        break;
                    }
                }
            }
            bindArcEndClock(summary, chosen.time());
            summary.setTimeParagraph(chosen.localParagraph());
            return;
        }
        // 兼容原来的整幕返回，不能把无新证据时沿用的旧时钟写成新节点。
        if (legacyEnd != null && legacyEnd.timePointEvidence() != null
                && !earlierThanHistory(legacyEnd.timePoint(), history)) {
            bindArcEndClock(summary, legacyEnd);
        }
    }

    /** 时间节点信息密度分级：2=含明确年份或学段强锚；1=含明确月份/季节/跨年节点；0=普通局部时段。 */
    public static int timeAnchorRank(String text) {
        if (StringUtils.isBlank(text)) return 0;
        if (StoryPacing.parseYear(text) != null || isExplicitSchoolGrade(text)) {
            return 2;
        }
        if (roughMonth(text) != null || NEW_YEAR_TRANSITION.matcher(text).find()) {
            return 1;
        }
        return 0;
    }

    private static boolean earlierThanHistory(String text, List<ChapterSummaryEntity> history) {
        Integer year = StoryPacing.parseYear(text);
        if (year == null) return false;
        StoryDate date = StoryDate.parseAbsolute(text, null);
        for (var s : history) {
            for (String prior : chapterTimelinePoints(s)) {
                Integer earlier = StoryPacing.parseYear(prior);
                if (earlier == null) continue;
                if (year < earlier) return true;
                if (date != null && year.equals(earlier)) {
                    StoryDate floor = StoryDate.parseAbsolute(prior, null);
                    if (floor != null && date.isBefore(floor)) return true;
                }
            }
        }
        return false;
    }

    static String timelinePoint(ChapterSummaryEntity s) {
        if (s == null) return null;
        String text = s.getTimePoint();
        if (!s.hasUnconfirmedTime()) return text;
        if (!"PENDING".equalsIgnoreCase(s.getTimePointScope())) return null;
        // 旧书 PENDING 只展示正文能支持的时间，尤其避免沿用整理时补出的括号年份。
        String evidence = s.getTimePointEvidence();
        return StringUtils.isNotBlank(evidence) && StringUtils.contains(evidence, text) ? text : null;
    }

    /** 读取单章内所有经正文支持的时间节点（兼容合章多节点与单节点旧记录）。 */
    static List<String> chapterTimelinePoints(ChapterSummaryEntity s) {
        if (s == null) return List.of();
        List<String> points = new java.util.ArrayList<>();
        if (s.getChapterTimeNodes() != null && !s.getChapterTimeNodes().isEmpty()) {
            for (var node : s.getChapterTimeNodes()) {
                if (node == null || StringUtils.isBlank(node.getTimePoint())) continue;
                String text = node.getTimePoint().trim();
                boolean unconfirmed = "PENDING".equalsIgnoreCase(node.getScope())
                        || "REFERENCE".equalsIgnoreCase(node.getScope())
                        || "UNKNOWN".equalsIgnoreCase(node.getScope());
                if (!unconfirmed || ("PENDING".equalsIgnoreCase(node.getScope())
                        && StringUtils.isNotBlank(node.getEvidence())
                        && StringUtils.contains(node.getEvidence(), text))) {
                    if (!points.contains(text)) {
                        points.add(text);
                    }
                }
            }
        }
        String primary = timelinePoint(s);
        if (StringUtils.isNotBlank(primary) && !points.contains(primary)) {
            points.add(primary);
        }
        return points;
    }

    private static final java.util.regex.Pattern NON_SCHOOL_GRADE_CONTEXT = java.util.regex.Pattern.compile(
            "竞赛|奥数|奥赛|题目|试题|试卷|习题|课本|教材|练习册|参考书|读物|组别|年级组");
    static final java.util.regex.Pattern EXPLICIT_STAGE_GRADE = java.util.regex.Pattern.compile(
            "(?:小学|初中|高中|大学)?[一二三四五六七八九1-9]年级(?:[上下]学期|[上下]册)?"
                    + "|初[一二三](?:[上下]学期)?|高[一二三](?:[上下]学期)?|大[一二三四](?:[上下]学期)?");

    /** 排戏专用历史时间精简展示：保留最近明确年份、最近明确学段、紧邻上幕区间最后一条，去重按原顺序展示。 */
    public static String planTimeline(List<ChapterSummaryEntity> history, int beforeChapter,
                                      Integer prevArcStartChapter) {
        if (history == null || history.isEmpty()) return "";
        record TimeNode(int chapterNo, String text) {
        }
        List<TimeNode> visible = new java.util.ArrayList<>();
        List<ChapterSummaryEntity> ordered = history.stream()
                .filter(s -> s != null && s.getChapterNo() != null && s.getChapterNo() < beforeChapter)
                .sorted(java.util.Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();
        for (var s : ordered) {
            for (String text : chapterTimelinePoints(s)) {
                // 跨幕同文仍是上幕的时间证据，先保留出处，选出各类末条后再合并。
                if (StringUtils.isBlank(text)) continue;
                visible.add(new TimeNode(s.getChapterNo(), text));
            }
        }
        if (visible.isEmpty()) return "";

        int latestYearIdx = -1;
        int latestGradeIdx = -1;
        int latestPrevArcIdx = -1;
        boolean hasPrevBounds = prevArcStartChapter != null
                && prevArcStartChapter >= 1 && prevArcStartChapter <= beforeChapter - 1;
        for (int i = 0; i < visible.size(); i++) {
            TimeNode node = visible.get(i);
            if (StoryPacing.parseYear(node.text()) != null) {
                latestYearIdx = i;
            }
            if (isExplicitSchoolGrade(node.text())) {
                latestGradeIdx = i;
            }
            if (hasPrevBounds && node.chapterNo() >= prevArcStartChapter && node.chapterNo() <= beforeChapter - 1) {
                latestPrevArcIdx = i;
            }
        }

        java.util.TreeSet<Integer> picked = new java.util.TreeSet<>();
        if (latestYearIdx >= 0) picked.add(latestYearIdx);
        if (latestGradeIdx >= 0) picked.add(latestGradeIdx);
        if (latestPrevArcIdx >= 0) picked.add(latestPrevArcIdx);
        if (picked.isEmpty()) return "";

        List<String> formatted = new java.util.ArrayList<>(picked.size());
        for (int idx : picked) {
            TimeNode node = visible.get(idx);
            formatted.add("第" + node.chapterNo() + "章 " + StringUtils.abbreviate(node.text(), 60));
        }
        return String.join(" → ", formatted);
    }

    /** 识别明确在读学籍线索（一~九年级、初一~初三、高一~高三、大一~大四），排除教材/竞赛/组别等非学籍语境。 */
    public static boolean isExplicitSchoolGrade(String text) {
        if (StringUtils.isBlank(text) || !EXPLICIT_STAGE_GRADE.matcher(text).find()) {
            return false;
        }
        return !NON_SCHOOL_GRADE_CONTEXT.matcher(text).find();
    }

    /**
     * 解析标准在读学段等级（1~6=小学一至六年级，7~9=初一至初三/七至九年级，10~12=高一至高三，13~16=大一至大四；
     * 幼儿园/学前=0；非明确学籍语境返回 null）。供成长状态单调判断与大纲阶段差距比对共用。
     */
    public static Integer parseSchoolGradeLevel(String text) {
        if (StringUtils.isBlank(text) || NON_SCHOOL_GRADE_CONTEXT.matcher(text).find()) {
            return null;
        }
        if (StringUtils.containsAny(text, "幼儿园", "学前班", "大班", "中班", "小班") && !text.contains("年级")) {
            return 0;
        }
        var m = EXPLICIT_STAGE_GRADE.matcher(text);
        if (!m.find()) {
            return null;
        }
        String hit = m.group();
        if (hit.startsWith("大")) {
            return switch (hit.charAt(1)) {
                case '一' -> 13;
                case '二' -> 14;
                case '三' -> 15;
                case '四' -> 16;
                default -> null;
            };
        }
        if (hit.startsWith("高")) {
            return switch (hit.charAt(1)) {
                case '一' -> 10;
                case '二' -> 11;
                case '三' -> 12;
                default -> null;
            };
        }
        if (hit.startsWith("初")) {
            return switch (hit.charAt(1)) {
                case '一' -> 7;
                case '二' -> 8;
                case '三' -> 9;
                default -> null;
            };
        }
        int idx = hit.indexOf("年级");
        if (idx <= 0) return null;
        char g = hit.charAt(idx - 1);
        return switch (g) {
            case '一', '1' -> 1;
            case '二', '2' -> 2;
            case '三', '3' -> 3;
            case '四', '4' -> 4;
            case '五', '5' -> 5;
            case '六', '6' -> 6;
            case '七', '7' -> 7;
            case '八', '8' -> 8;
            case '九', '9' -> 9;
            default -> null;
        };
    }

    /**
     * 四维独立时间状态快照：
     * 1. 可信时间锚（模糊时间不覆盖年份锚，远期年份明确标注不确定性，不直接冒充当前年份）；
     * 2. 当前场景时间（紧邻上幕实写落点）；
     * 3. 累计经过时间（仅记录可确定的天数推进）；
     * 4. 人物成长状态（融合时间线学段与主角动态事实，最新生效章号压制旧值，缺生日时允许未知/学龄范围）。
     */
    public record WorldTimeState(
            String trustedAnchor,
            Integer trustedYear,
            Integer trustedYearChapter,
            String currentSceneTime,
            String elapsedTime,
            String growthText,
            Integer growthGradeLevel,
            Integer growthEffectiveChapter) {

        /** 只标明在读依据及来源。学段文字不能决定是否已有独立的年龄证据。 */
        public String growthState() {
            if (StringUtils.isBlank(growthText)) return null;
            return growthText + (growthEffectiveChapter != null && growthEffectiveChapter > 0
                    ? "（第" + growthEffectiveChapter + "章确立）" : "（已确立）");
        }

        public boolean hasAnySignal() {
            return StringUtils.isNotBlank(trustedAnchor)
                    || StringUtils.isNotBlank(currentSceneTime)
                    || StringUtils.isNotBlank(elapsedTime)
                    || StringUtils.isNotBlank(growthText);
        }
    }

    /** 从已提交历史与有效动态事实纯函数构建四维时间与成长状态。 */
    public static WorldTimeState resolveWorldTimeState(List<ChapterSummaryEntity> history,
                                                       List<ChapterSummaryEntity.BibleFact> activeFacts,
                                                       String protagonistName,
                                                       int beforeChapter,
                                                       Integer prevArcStartChapter) {
        record IndexedNode(int chapterNo, String text) {
        }
        List<IndexedNode> nodes = new java.util.ArrayList<>();
        Integer maxConfirmedElapsed = null;
        if (history != null) {
            List<ChapterSummaryEntity> ordered = history.stream()
                    .filter(s -> s != null && s.getChapterNo() != null && s.getChapterNo() < beforeChapter)
                    .sorted(java.util.Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                    .toList();
            for (ChapterSummaryEntity s : ordered) {
                if (s.getStoryClock() != null && s.getStoryClock().getElapsedDays() != null
                        && s.getStoryClock().getElapsedDays() > 0) {
                    maxConfirmedElapsed = maxConfirmedElapsed == null
                            ? s.getStoryClock().getElapsedDays()
                            : Math.max(maxConfirmedElapsed, s.getStoryClock().getElapsedDays());
                }
                for (String pt : chapterTimelinePoints(s)) {
                    if (StringUtils.isNotBlank(pt)) {
                        nodes.add(new IndexedNode(s.getChapterNo(), pt.trim()));
                    }
                }
            }
        }

        // 1. 可信时间锚
        IndexedNode yearNode = null;
        Integer trustedYear = null;
        for (int i = nodes.size() - 1; i >= 0; i--) {
            Integer y = StoryPacing.parseYear(nodes.get(i).text());
            if (y != null) {
                yearNode = nodes.get(i);
                trustedYear = y;
                break;
            }
        }

        // 4. 人物成长状态（先算，以便判断可信年份锚之后是否已跨学期/升学）
        Integer growthChapter = null;
        String growthText = null;
        Integer growthLevel = null;
        for (IndexedNode n : nodes) {
            if (isExplicitSchoolGrade(n.text())) {
                Integer lvl = parseSchoolGradeLevel(n.text());
                if (growthChapter == null || n.chapterNo() > growthChapter
                        || (n.chapterNo() == growthChapter && lvl != null && (growthLevel == null || lvl >= growthLevel))) {
                    growthChapter = n.chapterNo();
                    growthText = n.text();
                    growthLevel = lvl;
                }
            }
        }
        if (activeFacts != null) {
            for (var f : activeFacts) {
                if (f == null || !f.isActive() || StringUtils.isBlank(f.getKey()) || StringUtils.isBlank(f.getValue())) continue;
                if (!isProtagonistGrowthFact(f, protagonistName)) continue;
                int ch = f.getChapterNo() == null ? 0 : f.getChapterNo();
                Integer lvl = parseSchoolGradeLevel(f.getValue());
                if (lvl == null) lvl = parseSchoolGradeLevel(f.getKey() + " " + f.getValue());
                if (growthChapter == null || ch > growthChapter
                        || (ch == growthChapter && lvl != null && (growthLevel == null || lvl > growthLevel))) {
                    growthChapter = ch;
                    growthText = f.getValue().trim();
                    growthLevel = lvl;
                }
            }
        }

        String trustedAnchorText = null;
        if (yearNode != null) {
            int gap = Math.max(0, (beforeChapter - 1) - yearNode.chapterNo());
            boolean hasLaterTransition = false;
            for (IndexedNode n : nodes) {
                if (n.chapterNo() > yearNode.chapterNo()
                        && (NEW_YEAR_TRANSITION.matcher(n.text()).find() || isExplicitSchoolGrade(n.text()))) {
                    hasLaterTransition = true;
                    break;
                }
            }
            if (growthChapter != null && growthChapter > yearNode.chapterNo()) {
                hasLaterTransition = true;
            }
            if (hasLaterTransition || gap > 12) {
                trustedAnchorText = yearNode.text() + "（第" + yearNode.chapterNo()
                        + "章确立；此后已有跨期推进或相隔" + gap + "章，当前确切年份未在正文重申，勿直接冒充当年）";
            } else {
                trustedAnchorText = yearNode.text() + "（第" + yearNode.chapterNo() + "章确立）";
            }
        }

        // 2. 当前场景时间
        String sceneTimeText = null;
        boolean hasPrevBounds = prevArcStartChapter != null
                && prevArcStartChapter >= 1 && prevArcStartChapter <= beforeChapter - 1;
        if (hasPrevBounds) {
            for (int i = nodes.size() - 1; i >= 0; i--) {
                int ch = nodes.get(i).chapterNo();
                if (ch >= prevArcStartChapter && ch <= beforeChapter - 1) {
                    sceneTimeText = nodes.get(i).text() + "（第" + ch + "章）";
                    break;
                }
            }
        } else if (!nodes.isEmpty() && nodes.get(nodes.size() - 1).chapterNo() == beforeChapter - 1) {
            IndexedNode last = nodes.get(nodes.size() - 1);
            sceneTimeText = last.text() + "（第" + last.chapterNo() + "章）";
        }
        if (sceneTimeText == null && history != null && !history.isEmpty() && beforeChapter > 1) {
            sceneTimeText = "上幕未单列日历节点（承接上幕末场景）";
        }

        // 3. 累计经过时间
        String elapsedText = null;
        if (maxConfirmedElapsed != null && maxConfirmedElapsed > 0) {
            elapsedText = "已确定累计推进 " + maxConfirmedElapsed + " 天";
        } else if (history != null && !history.isEmpty() && beforeChapter > 1) {
            elapsedText = "跨度未精确计量（模糊时段不臆造天数）";
        }

        return new WorldTimeState(trustedAnchorText, trustedYear,
                yearNode == null ? null : yearNode.chapterNo(),
                sceneTimeText, elapsedText, growthText, growthLevel, growthChapter);
    }

    /** 判断动态事实是否为主角本人的在读年级/学段状态（用于成长状态融合与旧年级淘汰）。 */
    public static boolean isProtagonistGrowthFact(ChapterSummaryEntity.BibleFact fact, String protagonistName) {
        if (fact == null || StringUtils.isBlank(fact.getKey()) || StringUtils.isBlank(fact.getValue())) {
            return false;
        }
        var binding = FactLifecyclePolicy.resolve(fact);
        return binding.exclusiveSlot() == FactLifecyclePolicy.ExclusiveSlot.GRADE
                && isProtagonistSubject(fact, binding, protagonistName);
    }

    /** 只供本幕交接。旧班级引文不回写时钟、学籍或大纲阶段。 */
    public record ClassSource(BibleFact fact, String quote) {}

    public record GrowthBasis(Integer currentAge, Integer ageChapter, Integer enrollmentChapter, ClassSource classSource) {
        boolean outdatedVoice(String expression, int cardChapter) {
            Integer fixedAge = extractAgeFromPhrase(expression);
            if (fixedAge == null) return false;
            if (currentAge != null) {
                return ageChapter > cardChapter && !fixedAge.equals(currentAge);
            }
            return enrollmentChapter != null && enrollmentChapter > cardChapter;
        }
    }

    /**
     * 排戏前可信人物与成长现状快照（融合时间线与有效动态事实，允许年龄范围/未知标注与待核计数）：
     * <ul>
     *   <li>{@code growthStage} 与 {@code previousStage} 分别保留当前和过去的在读依据；</li>
     *   <li>{@code ageDetail} 保留有来源的年龄，{@code ageCaveat} 单独说明当前周岁是否未定；</li>
     *   <li>{@code school}：当前在读学校（独立于年级，防止校名漂移）；</li>
     *   <li>{@code residences}：当前常驻地点与家庭住址；</li>
     *   <li>{@code occupations}：主角/直系家人当前职业与营生；</li>
     *   <li>{@code pendingReviewNotes}：未覆盖旧值的待核疑似冲突提醒。</li>
     * </ul>
     */
    public record CharacterStatusSnapshot(
            String growthStage,
            String ageDetail,
            String school,
            List<String> residences,
            List<String> occupations,
            List<String> pendingReviewNotes,
            java.util.Set<String> coveredFactKeys,
            GrowthBasis growthBasis,
            String previousStage,
            String ageCaveat) {

        public CharacterStatusSnapshot(String growthStage, String ageNote, String school,
                                       List<String> residences, List<String> occupations,
                                       List<String> pendingReviewNotes, java.util.Set<String> coveredFactKeys) {
            this(growthStage, ageNote, school, residences, occupations, pendingReviewNotes, coveredFactKeys,
                    new GrowthBasis(null, null, null, null), null, null);
        }

        public CharacterStatusSnapshot(String growthStage, String ageNote, String school,
                                       List<String> residences, List<String> occupations,
                                       List<String> pendingReviewNotes) {
            this(growthStage, ageNote, school, residences, occupations, pendingReviewNotes, java.util.Set.of());
        }

        public String ageNote() {
            if (ageDetail == null) return ageCaveat;
            return ageCaveat == null ? ageDetail : ageDetail + "；" + ageCaveat;
        }

        // 排戏的必选时间块已带学段及周岁提示，写手没有这个时间块。
        String ageAfterTimeBlock(boolean planning) {
            return planning && growthStage != null ? ageDetail : ageNote();
        }

        // 只有班级回查线索时，提示跟随短出处，不能单独占用“已核实当前有效值”栏。
        boolean ageWithClassSource() {
            return growthStage == null && ageDetail == null && growthBasis.classSource() != null;
        }

        public String render() {
            return render(true, false);
        }

        String render(boolean includePending) {
            return render(includePending, false);
        }

        String renderForPlan() {
            return render(true, true);
        }

        private String render(boolean includePending, boolean planning) {
            StringBuilder sb = new StringBuilder();
            if (!planning && StringUtils.isNotBlank(growthStage)) {
                sb.append("- 成长阶段：").append(growthStage).append('\n');
            }
            if (StringUtils.isNotBlank(previousStage)) {
                sb.append("- 成长阶段曾为：").append(previousStage).append('\n');
            }
            String ageNote = ageAfterTimeBlock(planning);
            if (!ageWithClassSource() && StringUtils.isNotBlank(ageNote)) {
                sb.append("- 年龄状态：").append(ageNote).append('\n');
            }
            if (StringUtils.isNotBlank(school)) {
                sb.append("- 在读学校：").append(school).append('\n');
            }
            if (residences != null && !residences.isEmpty()) {
                sb.append("- 当前地点与住址：").append(String.join("；", residences)).append('\n');
            }
            if (occupations != null && !occupations.isEmpty()) {
                sb.append("- 职业与营生现状：").append(String.join("；", occupations)).append('\n');
            }
            if (includePending && pendingReviewNotes != null && !pendingReviewNotes.isEmpty()) {
                sb.append("- 待核变更提醒（暂未覆盖原值，请以正文实写为准）：")
                        .append(String.join("；", pendingReviewNotes)).append('\n');
            }
            return sb.isEmpty() ? "" : "【当前人物与成长现状（已核实当前有效值）】\n" + sb.toString().strip();
        }
    }

    /** 融合已提交时间线、有效动态事实与待核事实，生成主角及家庭的当前可信成长与生活状态。 */
    public static CharacterStatusSnapshot resolveCharacterStatus(List<ChapterSummaryEntity> history,
                                                                 List<ChapterSummaryEntity.BibleFact> activeFacts,
                                                                 List<ChapterSummaryEntity.BibleFact> pendingReviewFacts,
                                                                 String protagonistName,
                                                                 int beforeChapter,
                                                                 Integer prevArcStartChapter) {
        return characterStatus(history, activeFacts, pendingReviewFacts, protagonistName, beforeChapter,
                resolveWorldTimeState(history, activeFacts, protagonistName, beforeChapter, prevArcStartChapter));
    }

    static CharacterStatusSnapshot characterStatus(List<ChapterSummaryEntity> history,
                                                    List<ChapterSummaryEntity.BibleFact> activeFacts,
                                                    List<ChapterSummaryEntity.BibleFact> pendingReviewFacts,
                                                    String protagonistName, int beforeChapter, WorldTimeState full) {

        String growthStage = full.growthState();
        String previousStage = null;
        String school = null;
        List<String> residences = new java.util.ArrayList<>();
        List<String> occupations = new java.util.ArrayList<>();
        List<String> pendingNotes = new java.util.ArrayList<>();
        java.util.Set<String> coveredFactKeys = new java.util.LinkedHashSet<>();

        Integer latestAge = null;
        Integer latestAgeChapter = null;
        String latestAgeSource = null;

        // 1. 扫描历史时间线中的显式年龄（如“2002年春，他四岁”或“四岁”）
        if (history != null) {
            for (ChapterSummaryEntity s : history) {
                if (s == null || s.getChapterNo() == null || s.getChapterNo() >= beforeChapter) continue;
                for (String pt : chapterTimelinePoints(s)) {
                    Integer a = extractAgeFromPhrase(pt);
                    if (a != null && (latestAgeChapter == null || s.getChapterNo() >= latestAgeChapter)) {
                        latestAge = a;
                        latestAgeChapter = s.getChapterNo();
                        latestAgeSource = pt;
                    }
                }
            }
        }

        // 2. 扫描当前有效动态事实中的受控单值槽位
        if (activeFacts != null) {
            var sorted = activeFacts.stream()
                    .filter(f -> f != null && f.isActive() && StringUtils.isNotBlank(f.getKey()) && StringUtils.isNotBlank(f.getValue()))
                    .sorted(java.util.Comparator.comparing(ChapterSummaryEntity.BibleFact::getChapterNo,
                            java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())))
                    .toList();
            for (var f : sorted) {
                var binding = FactLifecyclePolicy.resolve(f);
                boolean isProtagonist = isProtagonistSubject(f, binding, protagonistName);
                String chTag = f.getChapterNo() != null && f.getChapterNo() > 0 ? "（第" + f.getChapterNo() + "章）" : "";
                if (binding.exclusiveSlot() == FactLifecyclePolicy.ExclusiveSlot.GRADE && isProtagonist
                        && f.getPreviousValues() != null && !f.getPreviousValues().isEmpty()
                        && StringUtils.isNotBlank(growthStage) && previousStage == null) {
                    String prevVal = f.getPreviousValues().get(f.getPreviousValues().size() - 1).getValue();
                    if (StringUtils.isNotBlank(prevVal)) {
                        previousStage = prevVal;
                    }
                } else if (binding.exclusiveSlot() == FactLifecyclePolicy.ExclusiveSlot.AGE && isProtagonist) {
                    Integer a = extractAgeFromPhrase(f.getValue());
                    int ch = f.getChapterNo() == null ? 0 : f.getChapterNo();
                    if (a != null && (latestAgeChapter == null || ch >= latestAgeChapter)) {
                        latestAge = a;
                        latestAgeChapter = ch;
                        latestAgeSource = f.getValue().trim();
                    }
                } else if (binding.exclusiveSlot() == FactLifecyclePolicy.ExclusiveSlot.SCHOOL && isProtagonist && school == null) {
                    school = f.getValue().trim() + chTag;
                } else if ((binding.exclusiveSlot() == FactLifecyclePolicy.ExclusiveSlot.RESIDENCE
                        || "HOME".equalsIgnoreCase(f.getCategory()))
                        && isProtagonistOrHousehold(f, binding, protagonistName)
                        && residences.size() < 2) {
                    String entry = f.getKey().trim() + "：" + f.getValue().trim() + chTag;
                    if (!residences.contains(entry)) {
                        residences.add(entry);
                        coveredFactKeys.add(DynamicBible.identityKey(f));
                    }
                } else if (binding.exclusiveSlot() == FactLifecyclePolicy.ExclusiveSlot.OCCUPATION
                        && isProtagonistOrHousehold(f, binding, protagonistName)
                        && occupations.size() < 2) {
                    String entry = f.getKey().trim() + "：" + f.getValue().trim() + chTag;
                    if (!occupations.contains(entry)) {
                        occupations.add(entry);
                        coveredFactKeys.add(DynamicBible.identityKey(f));
                    }
                }
            }
        }

        // 联名班级只作历史出处，不能提升为主角个人的在读年级。
        Integer enrollmentChapter = full.growthEffectiveChapter();
        if (enrollmentChapter != null && (enrollmentChapter >= beforeChapter
                || !schoolContext(full.growthText()))) enrollmentChapter = null;
        var source = enrollmentChapter == null
                ? historicalClass(history, activeFacts, protagonistName, beforeChapter) : null;
        if (source != null) enrollmentChapter = source.fact().getChapterNo();

        // 3. 合成年龄状态：区分明确年龄、已跨期/升学后的范围提示与未知状态，防无依据跳龄
        Integer currentAge = null;
        String ageDetail = null;
        if (latestAge != null && latestAgeChapter != null) {
            boolean outpacedByGrowth = enrollmentChapter != null && enrollmentChapter > latestAgeChapter;
            int gap = Math.max(0, (beforeChapter - 1) - latestAgeChapter);
            if (outpacedByGrowth || gap > 12) {
                ageDetail = "第" + latestAgeChapter + "章曾为" + latestAge + "岁（" + latestAgeSource + "）";
            } else {
                currentAge = latestAge;
                ageDetail = latestAge + "岁（第" + latestAgeChapter + "章确立）";
            }
        }
        String ageCaveat = currentAge == null && (ageDetail != null || enrollmentChapter != null)
                ? "当前精确周岁未定" : null;

        // 4. 汇总待核变更提醒（最多展示 2 条，防噪音）
        if (pendingReviewFacts != null) {
            for (var pf : pendingReviewFacts) {
                if (pf == null || StringUtils.isBlank(pf.getKey()) || StringUtils.isBlank(pf.getValue())) continue;
                if (pendingNotes.size() >= 2) break;
                String note = pf.getKey().trim() + "→" + pf.getValue().trim();
                if (StringUtils.isNotBlank(pf.getCandidateFactId())) {
                    note += "（疑似关联 " + pf.getCandidateFactId() + "）";
                }
                pendingNotes.add(note);
            }
        }

        return new CharacterStatusSnapshot(growthStage, ageDetail, school,
                List.copyOf(residences), List.copyOf(occupations), List.copyOf(pendingNotes),
                java.util.Set.copyOf(coveredFactKeys),
                new GrowthBasis(currentAge, latestAgeChapter, enrollmentChapter, source), previousStage, ageCaveat);
    }

    private static boolean schoolContext(String text) {
        return StringUtils.isNotBlank(text) && !text.contains("自学") && !NON_SCHOOL_GRADE_CONTEXT.matcher(text).find();
    }

    private static final Pattern CLASS_LABEL = Pattern.compile(
            "[一二三四五六七八九十0-9]+[（(][一二三四五六七八九十0-9]+[）)]班|"
                    + "(?:" + EXPLICIT_STAGE_GRADE.pattern() + ")[一二三四五六七八九十0-9]+班");

    /** 旧档联名键未必说明谁在哪个班。只回引最近一项能与本人及班级同时对上的原话。 */
    private static ClassSource historicalClass(List<ChapterSummaryEntity> history, List<BibleFact> facts,
                                               String name, int before) {
        if (StringUtils.isBlank(name) || facts == null || history == null) return null;
        BibleFact latest = null;
        boolean conflict = false;
        for (var f : facts) {
            if (f == null || !f.isActive() || f.getChapterNo() == null || f.getChapterNo() <= 0
                    || f.getChapterNo() >= before || !StringUtils.contains(f.getKey(), name)
                    || !StringUtils.contains(f.getValue(), name)
                    || FactLifecyclePolicy.resolve(f).exclusiveSlot() != FactLifecyclePolicy.ExclusiveSlot.GRADE) continue;
            if (latest == null || f.getChapterNo() > latest.getChapterNo()) {
                latest = f;
                conflict = false;
            } else if (f.getChapterNo().equals(latest.getChapterNo()) && !f.getValue().equals(latest.getValue())) {
                conflict = true;
            }
        }
        if (latest == null || conflict || !schoolContext(latest.getValue())) return null;
        if (StringUtils.isNotBlank(latest.getSubject()) && !latest.getSubject().contains(name)) return null;
        String token = singleClassLabel(latest.getValue());
        if (token == null) return null;
        int chapter = latest.getChapterNo();
        String quote = classQuote(latest.getEvidence(), name, token);
        if (quote != null) return new ClassSource(latest, quote);

        // 老版本的事实可能只留下段号，逐字引文在同幕 progress。不能仅凭同章借用其他段落。
        for (var s : history) {
            if (s == null || s.getChapterNo() == null || s.getChapterNo() < chapter || s.getChapterNo() >= before
                    || s.getArcReview() == null || s.getFactChanges() == null) continue;
            for (ArcFactChange change : s.getFactChanges()) {
                if (change == null || !Objects.equals(change.getChapterNo(), chapter)
                        || !Objects.equals(change.getFactId(), latest.getFactId())
                        || !latest.getKey().equals(change.getKey()) || !latest.getValue().equals(change.getValue())
                        || !"SET".equalsIgnoreCase(change.getOperation())
                        || BibleFact.STATUS_PENDING_REVIEW.equalsIgnoreCase(change.getStatus())
                        || change.getParagraphStart() == null || change.getParagraphStart() < 1
                        || !change.getParagraphStart().equals(change.getParagraphEnd())
                        || (change.getEndChapterNo() != null && change.getEndChapterNo() != chapter)) continue;
                for (var progress : s.getArcReview().progressOrEmpty()) {
                    if (progress == null || !Objects.equals(progress.getChapterNo(), chapter)
                            || (progress.getEndChapterNo() != null && progress.getEndChapterNo() != chapter)
                            || !change.getParagraphStart().equals(progress.getParagraphStart())
                            || !change.getParagraphEnd().equals(progress.getParagraphEnd())) continue;
                    quote = classQuote(progress.getEvidence(), name, token);
                    if (quote != null) return new ClassSource(latest, quote);
                }
            }
        }
        return null;
    }

    private static String singleClassLabel(String text) {
        var label = CLASS_LABEL.matcher(text);
        if (!label.find()) return null;
        String token = label.group();
        return label.find() ? null : token;
    }

    private static String classQuote(String text, String name, String token) {
        if (StringUtils.isBlank(text)) return null;
        for (String sentence : text.split("(?<=[。！？；])(?!”)|(?<=[。！？；]”)|\\R")) {
            if (sentence.contains(name) && schoolContext(sentence)
                    && token.equals(singleClassLabel(sentence))) return sentence.strip();
        }
        return null;
    }

    private static final java.util.regex.Pattern EMBEDDED_AGE = java.util.regex.Pattern.compile(
            "(\\d{1,2}|[一二三四五六七八九十两]{1,3})\\s*(?:周)?岁");
    private static final java.util.regex.Pattern AGE_DIFF_PREFIX = java.util.regex.Pattern.compile(
            "(?:大|小|差|相差|年长|年幼|大上|小上|大着|小着|不到|未满)$");

    /** 从短语或时间节点中提取明确年龄（如“2002年春，他四岁”→4），排除“小两岁/大三岁”等年龄差表达。 */
    static Integer extractAgeFromPhrase(String text) {
        if (StringUtils.isBlank(text)) return null;
        Integer direct = StoryPacing.parseAge(text);
        if (direct != null) return direct;
        var m = EMBEDDED_AGE.matcher(text);
        while (m.find()) {
            String prefix = text.substring(Math.max(0, m.start() - 3), m.start());
            if (AGE_DIFF_PREFIX.matcher(prefix).find()) continue;
            String num = m.group(1);
            Integer parsed = StoryPacing.parseAge(num);
            if (parsed != null && parsed >= 1 && parsed <= 120) {
                return parsed;
            }
        }
        return null;
    }

    private static boolean isProtagonistSubject(ChapterSummaryEntity.BibleFact f,
                                                FactLifecyclePolicy.FactBinding binding,
                                                String protagonistName) {
        String subject = binding.subject();
        if (StringUtils.isBlank(subject)) return false;
        return "主角".equals(subject) || "主人公".equals(subject)
                || FactLifecyclePolicy.subjectsEquivalent(subject, protagonistName);
    }

    private static boolean isProtagonistOrHousehold(ChapterSummaryEntity.BibleFact f,
                                                    FactLifecyclePolicy.FactBinding binding,
                                                    String protagonistName) {
        if (isProtagonistSubject(f, binding, protagonistName)) return true;
        String key = StringUtils.defaultString(f.getKey());
        if (StringUtils.isBlank(protagonistName)) {
            return StringUtils.containsAny(key, "家", "父", "母", "爸", "妈");
        }
        String surname = protagonistName.substring(0, 1);
        return key.contains(surname + "家") || key.startsWith(surname)
                || StringUtils.containsAny(key, "家庭", "一家", "早点摊", "汽配铺", "铺子", "新家", "老家");
    }

    /** 只读已提交的有意义节点，保留章号，避免把很久以前的时间误当作今天。 */
    public static String timeline(List<ChapterSummaryEntity> history, int beforeChapter) {
        if (history == null || history.isEmpty()) return "";
        var recent = new java.util.ArrayDeque<String>();
        String last = null;
        for (var s : history) {
            if (s == null || s.getChapterNo() == null || s.getChapterNo() >= beforeChapter) continue;
            String text = timelinePoint(s);
            if (StringUtils.isBlank(text) || text.equals(last)) continue;
            recent.addLast("第" + s.getChapterNo() + "章 " + StringUtils.abbreviate(text, 60));
            if (recent.size() > 6) recent.removeFirst();
            last = text;
        }
        return String.join(" → ", recent);
    }

    /** 写入当前章的主线时间，历史节点保持不变。 */
    public static void bindArcEndClock(ChapterSummaryEntity endSummary, ArcTime time) {
        if (endSummary == null || time == null) {
            return;
        }
        endSummary.setStoryClock(time.clock());
        endSummary.setTimePoint(time.timePoint());
        endSummary.setTimePointEvidence(time.timePointEvidence());
        endSummary.setTimePointScope(time.timePointScope());
    }
}
