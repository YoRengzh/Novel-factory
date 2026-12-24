package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryDate;
import cn.novel.yonren.domain.novel.service.armory.plan.ContinuityRhythmPolicy;
import org.apache.commons.lang3.StringUtils;

import java.util.List;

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

    // ==================== 新整幕流程：以实写正文为准的幕末主线时钟 ====================

    private static final java.util.regex.Pattern NON_CURRENT = java.util.regex.Pattern.compile(
            "(?:回忆起?|想起|约好|约定|约在|定于|定在|订好|订在|预约|打算|计划|商定|说好|承诺|答应)\\D{0,4}$");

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

    /** 将幕末主线时间写入本幕最后一章摘要；中间章不复制。 */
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
