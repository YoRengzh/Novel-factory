package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ClosingMove;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.ContinuityMode;
import cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity.OpeningMove;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock;
import cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.DayPhase;
import cn.novel.yonren.types.enums.ChapterType;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 全题材通用章间时间节奏与开尾姿态硬门禁（纯确定性代码校验）。
 *
 * <p>不绑定公历/农历/修仙历法，全部基于 {@link StoryClock} 相对天数与时段枚举、
 * {@link ContinuityMode}、{@link OpeningMove} 与 {@link ClosingMove} 执行算术与窗口互斥校验。
 */
public final class ContinuityRhythmPolicy {

    /** 短期内无迁徙/换境声明禁止跨极端的默认天数阈值 */
    public static final int SHORT_TERM_CLIMATE_DAYS = 30;

    /** 环境起手 / 余韵收尾在近 N 章内最多出现次数 */
    private static final int ATMOSPHERE_WINDOW_SIZE = 4;

    /** 咬合锚校验：提取连续 2+ 个汉字词或英数字词 */
    private static final Pattern ANCHOR_TOKEN = Pattern.compile("[\\p{IsHan}]{2,}|[A-Za-z0-9]{2,}");

    private static final Set<String> ANCHOR_STOP_WORDS = Set.of(
            "上一章", "上章", "本章", "这一章", "开头", "结尾", "时候", "继续", "接着", "随后", "直接", "决定", "问题", "事情");

    private static final Pattern WINTER_COLD_MARKERS = Pattern.compile(
            "寒冬|严冬|隆冬|冬末|初冬|冬日|大雪|暴雪|风雪|积雪|冰封|霜冻|刺骨|棉袄|棉衣|羽绒服|呵出白气|鼻尖冻");

    private static final Pattern SUMMER_HEAT_MARKERS = Pattern.compile(
            "盛夏|酷暑|初夏|夏日|烈日|炎夏|知了|蝉鸣|竹席|凉席|蒲扇|汗流浃背|酷热|暑气");

    private ContinuityRhythmPolicy() {
    }

    /** 基于上章时钟与本章计划确定性推算本章结束时的 {@link StoryClock}。 */
    public static StoryClock resolveClock(ChapterPlanItemEntity item, StoryClock prevClock) {
        if (item == null) {
            return prevClock;
        }
        ChapterContinuity continuity = item.getContinuity();
        int baseDays = prevClock == null || prevClock.getElapsedDays() == null ? 0 : Math.max(0, prevClock.getElapsedDays());
        int elapsedDays = baseDays;
        if (continuity != null && continuity.getMode() == ContinuityMode.TIME_SKIP) {
            int delta = continuity.getDeltaDays() == null ? 1 : Math.max(1, continuity.getDeltaDays());
            elapsedDays = baseDays + delta;
        } else if (continuity == null && prevClock != null && StringUtils.isNotBlank(item.getTimeAdvance())) {
            // 兼容旧计划无 continuity 但有显式次日/跨天描述的情况
            String ta = item.getTimeAdvance().trim();
            if (ta.contains("次日") || ta.contains("第二天") || ta.contains("翌日") || ta.contains("隔日") || ta.contains("转天")) {
                elapsedDays = baseDays + 1;
            }
        }

        DayPhase endPhase = DayPhase.UNSPECIFIED;
        if (continuity != null) {
            if (continuity.getEndPhase() != null && continuity.getEndPhase().isSpecified()) {
                endPhase = continuity.getEndPhase();
            } else if (continuity.getStartPhase() != null && continuity.getStartPhase().isSpecified()) {
                endPhase = continuity.getStartPhase();
            }
        }
        if (!endPhase.isSpecified()) {
            endPhase = inferPhaseFromItem(item);
        }
        if (!endPhase.isSpecified() && prevClock != null && prevClock.getDayPhase() != null
                && elapsedDays == baseDays) {
            endPhase = prevClock.getDayPhase();
        }

        String climate = continuity != null && StringUtils.isNotBlank(continuity.getClimateOrSeason())
                ? continuity.getClimateOrSeason().trim()
                : (prevClock == null ? null : prevClock.getClimateOrSeason());

        String displayTime = continuity != null && StringUtils.isNotBlank(continuity.getDisplayTime())
                ? continuity.getDisplayTime().trim()
                : firstNonBlank(item.getTimeAdvance(), lastSceneTime(item), prevClock == null ? null : prevClock.getDisplayTime());

        return StoryClock.builder()
                .elapsedDays(elapsedDays)
                .dayPhase(endPhase)
                .climateOrSeason(climate)
                .displayTime(displayTime)
                .build();
    }

    /** 将计划的时钟与开尾姿态确定性绑定到章节摘要（供正常摘要与降级路径共用）。 */
    public static void bindSummaryClockAndMoves(ChapterSummaryEntity summary,
                                                ChapterPlanItemEntity item,
                                                List<ChapterSummaryEntity> history) {
        if (summary == null) {
            return;
        }
        StoryClock prevClock = latestClock(history, summary.getChapterNo());
        StoryClock resolved = resolveClock(item, prevClock);
        if (resolved != null) {
            if (StringUtils.isNotBlank(summary.getTimePoint()) && StringUtils.isBlank(resolved.getDisplayTime())) {
                resolved.setDisplayTime(summary.getTimePoint().trim());
            } else if (StringUtils.isNotBlank(summary.getTimePoint()) && item != null && item.getContinuity() == null) {
                // 无结构化 continuity 时尊重摘要实际时间点
                resolved.setDisplayTime(summary.getTimePoint().trim());
                DayPhase parsed = StoryClock.parsePhase(summary.getTimePoint());
                if (parsed.isSpecified()) {
                    resolved.setDayPhase(parsed);
                }
            }
            if (StringUtils.isBlank(summary.getTimePoint()) && StringUtils.isNotBlank(resolved.getDisplayTime())) {
                summary.setTimePoint(resolved.getDisplayTime());
            }
            summary.setStoryClock(resolved);
        }
        if (item != null && item.getContinuity() != null) {
            ChapterContinuity c = item.getContinuity();
            if (c.getMode() != null) {
                summary.setContinuityMode(c.getMode());
            }
            if (c.getOpeningMove() != null) {
                summary.setOpeningMove(c.getOpeningMove());
            }
            if (c.getClosingMove() != null) {
                summary.setClosingMove(c.getClosingMove());
            }
        }
    }

    /** 取小于 beforeChapterNo 的最新一条有效时钟。 */
    public static StoryClock latestClock(List<ChapterSummaryEntity> history, Integer beforeChapterNo) {
        if (history == null || history.isEmpty()) {
            return null;
        }
        List<ChapterSummaryEntity> ordered = history.stream()
                .filter(Objects::nonNull)
                .filter(s -> s.getChapterNo() != null)
                .filter(s -> beforeChapterNo == null || s.getChapterNo() < beforeChapterNo)
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();
        StoryClock rolling = null;
        for (ChapterSummaryEntity s : ordered) {
            if (s.getStoryClock() != null) {
                rolling = s.getStoryClock();
            } else if (StringUtils.isNotBlank(s.getTimePoint())) {
                DayPhase phase = StoryClock.parsePhase(s.getTimePoint());
                int days = rolling == null || rolling.getElapsedDays() == null ? 0 : rolling.getElapsedDays();
                if (rolling != null && isExplicitNextDay(s.getTimePoint())) {
                    days += 1;
                }
                rolling = StoryClock.builder()
                        .elapsedDays(days)
                        .dayPhase(phase)
                        .climateOrSeason(rolling == null ? null : rolling.getClimateOrSeason())
                        .displayTime(s.getTimePoint().trim())
                        .build();
            }
        }
        return rolling;
    }

    /**
     * 规划段机械硬校验：返回 null 表示通过，非空为需要带反馈重规划的违规描述。
     *
     * <p>兼容策略：若章节未携带 {@code continuity} 对象（老计划或老单测），该章跳过此门禁。
     */
    public static String validate(List<ChapterPlanItemEntity> chapters,
                                  List<ChapterSummaryEntity> history,
                                  boolean hardJumpRequired) {
        if (chapters == null || chapters.isEmpty()) {
            return null;
        }
        Integer startNo = chapters.get(0) == null ? null : chapters.get(0).getChapterNo();
        List<ChapterSummaryEntity> priorSummaries = history == null ? List.of() : history.stream()
                .filter(Objects::nonNull)
                .filter(s -> s.getChapterNo() != null && (startNo == null || s.getChapterNo() < startNo))
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();

        StoryClock prevClock = latestClock(priorSummaries, startNo);
        ChapterSummaryEntity prevSummary = priorSummaries.isEmpty() ? null : priorSummaries.get(priorSummaries.size() - 1);
        ContinuityMode prevMode = prevSummary == null ? null : prevSummary.getContinuityMode();
        DayPhase prevStartPhase = DayPhase.UNSPECIFIED;
        ClosingMove prevClosing = prevSummary == null ? null : prevSummary.getClosingMove();

        List<OpeningMove> recentOpenings = new ArrayList<>();
        List<ClosingMove> recentClosings = new ArrayList<>();
        for (ChapterSummaryEntity s : priorSummaries) {
            if (s.getOpeningMove() != null) {
                recentOpenings.add(s.getOpeningMove());
            }
            if (s.getClosingMove() != null) {
                recentClosings.add(s.getClosingMove());
            }
        }
        trimToWindow(recentOpenings, ATMOSPHERE_WINDOW_SIZE - 1);
        trimToWindow(recentClosings, ATMOSPHERE_WINDOW_SIZE - 1);

        Set<String> prevEntities = extractPrevReferenceTokens(prevSummary);
        String prevClimate = prevClock == null ? null : prevClock.getClimateOrSeason();

        List<String> violations = new ArrayList<>();
        for (ChapterPlanItemEntity item : chapters) {
            if (item == null || item.getChapterNo() == null) {
                continue;
            }
            int ch = item.getChapterNo();
            ChapterContinuity c = item.getContinuity();
            if (c == null) {
                prevClock = resolveClock(item, prevClock);
                prevMode = null;
                prevStartPhase = DayPhase.UNSPECIFIED;
                prevClosing = null;
                prevEntities = Set.of();
                continue;
            }

            ContinuityMode mode = c.getMode();
            int delta = c.getDeltaDays() == null ? 0 : c.getDeltaDays();
            DayPhase startPhase = c.getStartPhase() == null ? DayPhase.UNSPECIFIED : c.getStartPhase();
            DayPhase endPhase = c.getEndPhase() == null ? DayPhase.UNSPECIFIED : c.getEndPhase();
            OpeningMove opening = c.getOpeningMove();
            ClosingMove closing = c.getClosingMove();

            // 1. 算术一致性校验
            if ((mode == ContinuityMode.IMMEDIATE || mode == ContinuityMode.SAME_DAY) && delta > 0) {
                violations.add("第" + ch + "章 continuity.mode=" + mode + " 时 deltaDays 必须为 0（当前=" + delta + "）");
            }
            if (mode == ContinuityMode.TIME_SKIP && delta < 1) {
                violations.add("第" + ch + "章 continuity.mode=TIME_SKIP 时 deltaDays 必须 ≥ 1（当前=" + delta + "）");
            }
            if (mode == ContinuityMode.SAME_DAY && prevClock != null && prevClock.getDayPhase() != null
                    && prevClock.getDayPhase().isSpecified() && startPhase.isSpecified()
                    && startPhase.order() < prevClock.getDayPhase().order()) {
                violations.add("第" + ch + "章同日顺延（SAME_DAY）时间倒流：上章停在 "
                        + prevClock.getDayPhase().label() + "，本章不能从 " + startPhase.label() + " 起手");
            }
            if (startPhase.isSpecified() && endPhase.isSpecified() && endPhase.order() < startPhase.order()) {
                violations.add("第" + ch + "章章内时段倒流：startPhase=" + startPhase.label()
                        + " 晚于 endPhase=" + endPhase.label() + "；跨夜请直接推进至次日或置 endPhase=NIGHT");
            }

            // 2. 禁止连续跨日碎跳
            if (ch > 1 && !hardJumpRequired && item.getChapterType() != ChapterType.TRANSITION
                    && prevMode == ContinuityMode.TIME_SKIP && mode == ContinuityMode.TIME_SKIP) {
                violations.add("第" + ch + "章不可连续跨日跳接（TIME_SKIP）：上一章已跨时间，本章应改用 IMMEDIATE 或 SAME_DAY 把情节演透");
            }

            // 3. 禁止连续“跨日清晨重启”
            if (ch > 1 && !hardJumpRequired
                    && prevMode == ContinuityMode.TIME_SKIP && isMorningPhase(prevStartPhase)
                    && mode == ContinuityMode.TIME_SKIP && isMorningPhase(startPhase)) {
                violations.add("第" + ch + "章禁止连续跨日并在清晨/上午重启（上章与本章均为 TIME_SKIP+" + startPhase + "）");
            }

            // 4. 悬停收尾强锁下章无缝紧接
            if (ch > 1 && (prevClosing == ClosingMove.CLIFFHANGER_ACTION || prevClosing == ClosingMove.UNRESOLVED_DIALOGUE)
                    && mode != ContinuityMode.IMMEDIATE) {
                violations.add("第" + ch + "章承接失配：上一章以 " + prevClosing + "（动作/对白悬停）收尾，本章 mode 必须为 IMMEDIATE 无缝紧接");
            }

            // 5. 开尾姿态防同构互斥
            if (mode == ContinuityMode.IMMEDIATE
                    && (opening == OpeningMove.SCENE_ATMOSPHERE || opening == OpeningMove.TIME_BRIDGE)) {
                violations.add("第" + ch + "章为无缝紧接（IMMEDIATE），openingMove 严禁选用 " + opening
                        + "，请改用 ACTION_IN_PROGRESS / DIALOGUE_FIRST / REACTION_CONSEQUENCE");
            }
            if (mode != ContinuityMode.TIME_SKIP && opening == OpeningMove.TIME_BRIDGE) {
                violations.add("第" + ch + "章非 TIME_SKIP，openingMove 不能为 TIME_BRIDGE");
            }
            if (opening == OpeningMove.SCENE_ATMOSPHERE && recentOpenings.contains(OpeningMove.SCENE_ATMOSPHERE)) {
                violations.add("第" + ch + "章 openingMove=SCENE_ATMOSPHERE 与近 " + (ATMOSPHERE_WINDOW_SIZE - 1)
                        + " 章撞车（环境白描开头不得连续或高频复用）");
            }
            if (closing == ClosingMove.AMBIENT_AFTERGLOW && recentClosings.contains(ClosingMove.AMBIENT_AFTERGLOW)) {
                violations.add("第" + ch + "章 closingMove=AMBIENT_AFTERGLOW 与近 " + (ATMOSPHERE_WINDOW_SIZE - 1)
                        + " 章撞车（环境余韵收尾不得连续或高频复用）");
            }

            // 6. 第 2 章起必填承接咬合锚
            if (ch > 1) {
                String anchor = StringUtils.trimToEmpty(c.getCarryoverAnchor());
                if (anchor.length() < 4) {
                    violations.add("第" + ch + "章缺少有效 carryoverAnchor（至少 4 字，说明直接咬住上章结尾哪个人/物/未完动作）");
                } else if ((mode == ContinuityMode.IMMEDIATE || mode == ContinuityMode.SAME_DAY)
                        && !prevEntities.isEmpty() && !sharesAnyToken(anchor, prevEntities)) {
                    violations.add("第" + ch + "章 carryoverAnchor（" + anchor + "）未命中上章结尾人物/物品/地点/核心事项，疑似另起炉灶");
                }
            }

            // 7. 短期气候/季节突变拦截
            String curClimate = StringUtils.trimToNull(c.getClimateOrSeason());
            if (ch > 1 && delta < SHORT_TERM_CLIMATE_DAYS && !Boolean.TRUE.equals(c.getClimateShiftDeclared())) {
                String checkText = StringUtils.defaultString(curClimate) + " " + collectScenesText(item);
                if (isOppositeClimate(prevClimate, checkText)) {
                    violations.add("第" + ch + "章短期内出现极端气候/季节冲突（上章气候锚「"
                            + prevClimate + "」，跨度仅 " + delta + " 天且未声明换境/迁徙）");
                }
            }

            // 推进滚动状态供同段下一章检查
            prevClock = resolveClock(item, prevClock);
            prevMode = mode;
            prevStartPhase = startPhase;
            prevClosing = closing;
            if (curClimate != null) {
                prevClimate = curClimate;
            } else if (prevClock != null && StringUtils.isNotBlank(prevClock.getClimateOrSeason())) {
                prevClimate = prevClock.getClimateOrSeason();
            }
            if (opening != null) {
                recentOpenings.add(opening);
                trimToWindow(recentOpenings, ATMOSPHERE_WINDOW_SIZE - 1);
            }
            if (closing != null) {
                recentClosings.add(closing);
                trimToWindow(recentClosings, ATMOSPHERE_WINDOW_SIZE - 1);
            }
            prevEntities = extractItemTokens(item);
        }

        return violations.isEmpty() ? null : String.join("；", violations);
    }

    /** 为规划层渲染动态节奏与开尾避让硬约束（全题材通用）。 */
    public static String renderPlanningGuidance(List<ChapterSummaryEntity> history, boolean hardJumpRequired) {
        if (history == null || history.isEmpty()) {
            return "";
        }
        List<ChapterSummaryEntity> ordered = history.stream()
                .filter(Objects::nonNull)
                .filter(s -> s.getChapterNo() != null)
                .sorted(Comparator.comparingInt(ChapterSummaryEntity::getChapterNo))
                .toList();
        if (ordered.isEmpty()) {
            return "";
        }
        ChapterSummaryEntity last = ordered.get(ordered.size() - 1);
        StoryClock lastClock = latestClock(ordered, null);

        StringBuilder sb = new StringBuilder();
        sb.append("\n\n【章间节奏与首尾承接硬约束】");
        if (lastClock != null) {
            sb.append("\n- 当前权威时钟基准：").append(lastClock.renderLabel());
        }
        if (last.getClosingMove() == ClosingMove.CLIFFHANGER_ACTION
                || last.getClosingMove() == ClosingMove.UNRESOLVED_DIALOGUE) {
            sb.append("\n- 上章以 ").append(last.getClosingMove())
                    .append("（动作/对白悬停）收尾：本章 continuity.mode **必须为 IMMEDIATE**，openingMove 必须直接接住该动作或话头。");
        } else if (!hardJumpRequired && last.getContinuityMode() == ContinuityMode.TIME_SKIP) {
            sb.append("\n- 上章已跨日跳接（TIME_SKIP）：本章 **禁止再用 TIME_SKIP**，请选 IMMEDIATE 或 SAME_DAY 把情节演透。");
        } else if (!hardJumpRequired) {
            sb.append("\n- 默认优先使用 IMMEDIATE 或 SAME_DAY 保持整块连续性；仅在当前事件明确告一段落且需要推时间时才用 TIME_SKIP。");
        }

        int from = Math.max(0, ordered.size() - (ATMOSPHERE_WINDOW_SIZE - 1));
        List<ChapterSummaryEntity> window = ordered.subList(from, ordered.size());
        boolean usedAtmOpen = window.stream().anyMatch(s -> s.getOpeningMove() == OpeningMove.SCENE_ATMOSPHERE);
        boolean usedAtmClose = window.stream().anyMatch(s -> s.getClosingMove() == ClosingMove.AMBIENT_AFTERGLOW);
        if (usedAtmOpen || usedAtmClose) {
            sb.append("\n- 开尾手法互斥禁用：");
            if (usedAtmOpen) {
                sb.append("近 ").append(window.size()).append(" 章已用过 SCENE_ATMOSPHERE，本章**禁止再用环境/景物起手**；");
            }
            if (usedAtmClose) {
                sb.append("近 ").append(window.size()).append(" 章已用过 AMBIENT_AFTERGLOW，本章**禁止再用环境/声音余韵收尾**。");
            }
        }
        return sb.toString();
    }

    public static String feedback(String issue) {
        if (StringUtils.isBlank(issue)) {
            return "";
        }
        return "\n【章间连续性与开尾节奏纠偏】" + issue
                + "\n请修正上述违规章节的 continuity 字段（mode/deltaDays/startPhase/endPhase/carryoverAnchor/openingMove/closingMove）与对应场景安排，重新输出完整合规计划。";
    }

    private static boolean isMorningPhase(DayPhase phase) {
        return phase == DayPhase.DAWN || phase == DayPhase.MORNING;
    }

    private static boolean isExplicitNextDay(String timePoint) {
        return timePoint.contains("次日") || timePoint.contains("第二天")
                || timePoint.contains("翌日") || timePoint.contains("隔日") || timePoint.contains("转天");
    }

    private static DayPhase inferPhaseFromItem(ChapterPlanItemEntity item) {
        if (item.getScenes() != null && !item.getScenes().isEmpty()) {
            for (int i = item.getScenes().size() - 1; i >= 0; i--) {
                ScenePlan scene = item.getScenes().get(i);
                if (scene != null && StringUtils.isNotBlank(scene.time())) {
                    DayPhase parsed = StoryClock.parsePhase(scene.time());
                    if (parsed.isSpecified()) {
                        return parsed;
                    }
                }
            }
        }
        if (StringUtils.isNotBlank(item.getTimeAdvance())) {
            return StoryClock.parsePhase(item.getTimeAdvance());
        }
        return DayPhase.UNSPECIFIED;
    }

    private static String lastSceneTime(ChapterPlanItemEntity item) {
        if (item.getScenes() == null) {
            return null;
        }
        for (int i = item.getScenes().size() - 1; i >= 0; i--) {
            ScenePlan scene = item.getScenes().get(i);
            if (scene != null && StringUtils.isNotBlank(scene.time())) {
                return scene.time().trim();
            }
        }
        return null;
    }

    private static String collectScenesText(ChapterPlanItemEntity item) {
        if (item.getScenes() == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ScenePlan s : item.getScenes()) {
            if (s == null) {
                continue;
            }
            sb.append(' ').append(StringUtils.defaultString(s.time()))
                    .append(' ').append(StringUtils.defaultString(s.location()))
                    .append(' ').append(StringUtils.defaultString(s.intention()))
                    .append(' ').append(StringUtils.defaultString(s.outcome()));
        }
        return sb.toString();
    }

    private static boolean isOppositeClimate(String prevClimate, String currentText) {
        if (StringUtils.isBlank(prevClimate) || StringUtils.isBlank(currentText)) {
            return false;
        }
        boolean prevCold = WINTER_COLD_MARKERS.matcher(prevClimate).find();
        boolean prevHot = SUMMER_HEAT_MARKERS.matcher(prevClimate).find();
        boolean curCold = WINTER_COLD_MARKERS.matcher(currentText).find();
        boolean curHot = SUMMER_HEAT_MARKERS.matcher(currentText).find();
        return (prevCold && curHot) || (prevHot && curCold);
    }

    private static Set<String> extractPrevReferenceTokens(ChapterSummaryEntity prev) {
        if (prev == null) {
            return Set.of();
        }
        Set<String> tokens = new LinkedHashSet<>();
        if (StringUtils.isNotBlank(prev.getPlacePoint())) {
            collectTokens(prev.getPlacePoint(), tokens);
        }
        if (prev.getCharacterStates() != null) {
            for (var e : prev.getCharacterStates()) {
                if (e != null) {
                    collectTokens(e.getName(), tokens);
                    collectTokens(e.getStatus(), tokens);
                }
            }
        }
        if (prev.getItemStates() != null) {
            for (var e : prev.getItemStates()) {
                if (e != null) {
                    collectTokens(e.getName(), tokens);
                    collectTokens(e.getStatus(), tokens);
                }
            }
        }
        collectTokens(prev.getSummary(), tokens);
        return tokens;
    }

    private static Set<String> extractItemTokens(ChapterPlanItemEntity item) {
        Set<String> tokens = new LinkedHashSet<>();
        if (item.getCharacters() != null) {
            item.getCharacters().forEach(c -> collectTokens(c, tokens));
        }
        if (item.getScenes() != null) {
            for (ScenePlan s : item.getScenes()) {
                if (s != null) {
                    s.characters().forEach(c -> collectTokens(c, tokens));
                    collectTokens(s.location(), tokens);
                    collectTokens(s.outcome(), tokens);
                }
            }
        }
        collectTokens(item.getEndingHook(), tokens);
        collectTokens(item.getGoal(), tokens);
        return tokens;
    }

    public static void collectTokens(String text, Set<String> out) {
        if (StringUtils.isBlank(text)) {
            return;
        }
        Matcher m = ANCHOR_TOKEN.matcher(text);
        while (m.find()) {
            String token = m.group().trim();
            if (!ANCHOR_STOP_WORDS.contains(token)) {
                out.add(token);
            }
        }
    }

    private static boolean sharesAnyToken(String anchor, Set<String> referenceTokens) {
        Set<String> anchorTokens = new LinkedHashSet<>();
        collectTokens(anchor, anchorTokens);
        for (String t : anchorTokens) {
            if (referenceTokens.contains(t)) {
                return true;
            }
            for (String ref : referenceTokens) {
                if ((t.length() >= 2 && ref.contains(t)) || (ref.length() >= 2 && t.contains(ref))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static <T> void trimToWindow(List<T> list, int maxSize) {
        while (list.size() > maxSize) {
            list.remove(0);
        }
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (StringUtils.isNotBlank(c)) {
                return c.trim();
            }
        }
        return null;
    }
}
