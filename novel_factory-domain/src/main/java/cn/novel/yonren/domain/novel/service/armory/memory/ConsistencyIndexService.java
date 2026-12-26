package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ConsistencyIndexEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterIssueEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.quality.MechanismUsageReview;
import cn.novel.yonren.domain.novel.service.armory.StoryCommandAssembler;
import cn.novel.yonren.domain.novel.service.armory.quality.EvidenceMatch;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 将已通过证据校验的章节摘要投影为跨章一致性索引，不替代三账本。 */
@Service
public class ConsistencyIndexService {

    /**
     * 每节渲染条数上限：索引随连载增长，需要约束前缀体量。上限只影响
     * {@link #renderPrompt} 渲染视图，不截断底层数据（审计与排期仍看全量 index）。
     */
    private static final int MAX_RENDER_ENTRIES = 12;

    /**
     * 时间线按**章号**窗口：只渲染最近 W 章的条目。
     * 时间线是"每章一条"的心跳数据，老条目与近章摘要（覆盖近 10 章）和三账本重复，
     * 且随连载线性膨胀。按章号而非插入序截取：TIMELINE 事实与每章 timePoint 混排时不依赖插入序。
     */
    private static final int TIMELINE_WINDOW_CHAPTERS = 12;

    /** 年龄类关键数字的识别词：subject 命中即视为年龄事实（如"主角甲月龄""主角年龄"） */
    private static final String[] AGE_SUBJECT_KEYWORDS = {"月龄", "年龄", "岁数"};
    public ConsistencyIndexEntity rebuild(List<ChapterSummaryEntity> summaries, StoryVO storyVO) {
        ConsistencyIndexEntity index = ConsistencyIndexEntity.builder().build();
        if (summaries == null) return index;
        Map<String, ConsistencyIndexEntity.InjuryEntry> injuries = new LinkedHashMap<>();
        Map<String, ConsistencyIndexEntity.MechanismEntry> mechanisms = new LinkedHashMap<>();
        int maxChapter = summaries.stream()
                .filter(s -> s != null && s.getChapterNo() != null)
                .mapToInt(ChapterSummaryEntity::getChapterNo).max().orElse(0);
        var narrativeView = maxChapter > 0
                ? cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay.through(summaries, maxChapter)
                : null;
        for (ChapterSummaryEntity summary : summaries) {
            if (summary == null || summary.getChapterNo() == null) continue;
            Integer chapterNo = summary.getChapterNo();
            boolean miniArc = summary.getTimeParagraph() != null || summary.getArcReview() != null;
            String point = miniArc ? summary.getTimePoint() : summary.establishedTimePoint();
            if (!blank(point)) {
                index.getTimeline().add(new ConsistencyIndexEntity.TimelineEntry(
                        summary.getTitle(), chapterNo, point, miniArc ? summary.getTimePointEvidence() : null));
            }
            if (Boolean.TRUE.equals(summary.getCheatMechanismUsed()) && cheatRuleEnabled(storyVO)) {
                String name = storyVO.getFeatures().getCheatMechanismName();
                if (blank(name)) name = "未命名金手指";
                mechanisms.put(name, new ConsistencyIndexEntity.MechanismEntry(name, "故事设定机制", true, chapterNo, usageInterval(storyVO)));
            }
            for (ChapterSummaryEntity.StateEntry state : safe(summary.getCharacterStates())) {
                if (!FactAuthority.isWorldFact(state) || !containsInjury(state.getStatus())) continue;
                String key = state.getName() + "#" + injuryLocation(state.getStatus());
                ConsistencyIndexEntity.InjuryEntry prior = injuries.get(key);
                injuries.put(key, new ConsistencyIndexEntity.InjuryEntry(state.getName(), injuryLocation(state.getStatus()), injurySeverity(state.getStatus()), prior == null ? chapterNo : prior.getFirstChapter(), state.getStatus(), state.getEvidence()));
            }
            for (ChapterSummaryEntity.StateEntry state : safe(summary.getItemStates())) {
                if (!FactAuthority.isWorldFact(state)) continue;
                if (narrativeView != null && narrativeView.isObjectBlockedByBreakpoint(state.getName())) {
                    continue;
                }
                String raw = state.getName() + " " + nullToBlank(state.getStatus());
                if (isMechanism(raw, storyVO) && cheatRuleEnabled(storyVO)) {
                    mechanisms.put(state.getName(), new ConsistencyIndexEntity.MechanismEntry(
                            state.getName(), "摘要物品状态", true, chapterNo, usageInterval(storyVO)));
                }
            }
            appendConsistencyFacts(index, injuries, summary, chapterNo);
        }
        index.setInjuries(new ArrayList<>(injuries.values()));
        index.setMechanisms(new ArrayList<>(mechanisms.values()));
        appendMiniArcFacts(index, summaries, maxChapter);
        return index;
    }

    private static final Pattern CONTAINS_DIGIT = Pattern.compile("[0-9一二三四五六七八九十百千万两]+");

    /** 小幕动态设定按当前有效值投影。 */
    private void appendMiniArcFacts(ConsistencyIndexEntity index, List<ChapterSummaryEntity> summaries, int maxChapter) {
        boolean hasMiniArc = summaries.stream().anyMatch(s -> s != null
                && (s.getArcReview() != null || (s.getFactChanges() != null && !s.getFactChanges().isEmpty())));
        if (!hasMiniArc) {
            return;
        }
        var activeFacts = cn.novel.yonren.domain.novel.service.armory.miniarc.DynamicBible
                .replayFactMap(summaries, maxChapter + 1).values();
        for (var fact : activeFacts) {
            if (fact == null || blank(fact.getKey()) || blank(fact.getValue())) continue;
            String cat = fact.getCategory() == null ? "OTHER" : fact.getCategory().trim().toUpperCase(Locale.ROOT);
            Integer ch = fact.getChapterNo();
            if ("RELATION".equals(cat)) {
                index.getRelations().add(new ConsistencyIndexEntity.RelationEntry(
                        fact.getKey(), fact.getValue(), ch, ch, fact.getEvidence()));
            } else if ("ASSET".equals(cat) && CONTAINS_DIGIT.matcher(fact.getValue()).find()) {
                index.getNumbers().add(new ConsistencyIndexEntity.NumberEntry(
                        fact.getKey(), fact.getValue(), ch, "MINI_ARC"));
            } else {
                index.getTerms().add(new ConsistencyIndexEntity.TermEntry(
                        fact.getKey() + "：" + fact.getValue(), List.of(cat), ch));
            }
        }
    }

    public boolean cheatRuleEnabled(StoryVO storyVO) { return storyVO != null && storyVO.getFeatures() != null && Boolean.TRUE.equals(storyVO.getFeatures().getHasCheatMechanism()); }

    /** 全篇允许的机制原理大段描述次数上限（首次建立 + 关键升级），超出即为违规 */
    public static final int MAX_MECHANISM_DESCRIPTIONS = 2;

    /** 机制原理描述关键词（段落同时含机制名与其中任一关键词，即计一次"原理描述"） */
    private static final String[] MECHANISM_DESCRIPTION_KEYWORDS = {
            "原理", "本质", "运作", "转换", "运作机制", "的本质是", "的原理是", "不再是", "分解成", "变成了"};

    /** 未显式配置机制名时的兜底名表 */
    private static final String[] DEFAULT_MECHANISM_NAMES = {
            "金手指", "系统", "面板", "外挂"};

    private static final Pattern MECHANISM_NAME_REFERENCE = Pattern.compile(
            ".*(?:写着|写有|名为|名叫|叫作|叫做|题为|书名是|提到|念出|想起)[《「\"]?＠[》」\"]?(?:的(?:一页|字样|名字|名称))?[。！？.!?]?");
    private static final String MECHANISM_FILLER_CHARS = "的了着过在是和与及将把被给对从到这那一个个名称字叫称写作说";
    private static final Pattern MECHANISM_PART_SPLIT = Pattern.compile("[\\r\\n、/+＆&，,。.；;：:！？!?（）()]+");

    /**
     * 核对连续原文并排除明显的纯点名；正文中的因果作用仍由摘要/审校语义判断。
     * 不用归一化文本命中引文，仅还原正文传输时可能残留的换行转义，与 ChapterManuscript 一致。
     */
    public static String locateMechanismUsageEvidence(String evidence, String content, String mechanismDefinition) {
        String quote = MechanismUsageReview.locatedQuote(evidence, nullToBlank(content).replace("\\n", "\n"));
        if (quote == null) return null;
        String normalized = EvidenceMatch.normalize(quote);
        String name = EvidenceMatch.normalize(mechanismDefinition);
        if (!name.isEmpty() && name.contains(normalized)) return null;
        String remaining = normalized;
        if (!name.isEmpty()) {
            List<String> parts = Arrays.stream(MECHANISM_PART_SPLIT.split(mechanismDefinition))
                    .map(EvidenceMatch::normalize)
                    .filter(part -> part.codePoints().filter(Character::isLetterOrDigit).limit(2).count() == 2)
                    .distinct()
                    .sorted((a, b) -> Integer.compare(b.length(), a.length()))
                    .toList();
            for (String part : parts) remaining = remaining.replace(part, "＠");
        }
        for (String generic : DEFAULT_MECHANISM_NAMES) remaining = remaining.replace(generic, "＠");
        if (MECHANISM_NAME_REFERENCE.matcher(remaining).matches()) return null;
        return remaining.codePoints().filter(Character::isLetterOrDigit)
                .anyMatch(cp -> MECHANISM_FILLER_CHARS.indexOf(cp) < 0) ? quote : null;
    }

    /** 显式配置的机制名；未配置返回 null（调用方回退默认名表） */
    public static String mechanismName(StoryVO storyVO) {
        String configured = storyVO == null || storyVO.getFeatures() == null
                ? null : storyVO.getFeatures().getCheatMechanismName();
        return StoryCommandAssembler.mechanismIdentifier(configured);
    }

    /**
     * 本章正文是否"有意义提及"了金手指（机制全名或保守拆分别名命中）。
     *
     * 用途：本组检查已改为在**质量门内、摘要落盘之前**执行（要能触发修订），
     * 而摘要还没生成 ⇒ 必须回读正文，否则"本章明明用了金手指、只因摘要滞后"会被判超期未使用，
     * 白白烧一轮整章修订。
     */
    public boolean mentionsMechanism(String content, StoryVO storyVO) {
        if (blank(content)) return false;
        String name = mechanismName(storyVO);
        return blank(name) ? containsAny(content, DEFAULT_MECHANISM_NAMES)
                : containsAny(content, mechanismTerms(name));
    }

    /**
     * 本章正文是否出现"机制名 + 原理解释关键词"的大段描述（段落 ≥ 50 字，每章最多计一次）。
     * 与 {@link #mentionsMechanism} 的区别：本方法要求大段解释原理，只是提到名字不算。
     * 机械统计结果由 ChapterWorker 写入摘要 {@code mechanismDescribed}，供跨批累计。
     */
    public boolean describesMechanism(String content, StoryVO storyVO) {
        if (blank(content)) return false;
        String name = mechanismName(storyVO);
        for (String paragraph : content.split("\\n+")) {
            if (paragraph.length() < 50) continue;
            boolean hasMechanism = blank(name)
                    ? containsAny(paragraph, DEFAULT_MECHANISM_NAMES)
                    : paragraph.contains(name);
            if (hasMechanism && containsAny(paragraph, MECHANISM_DESCRIPTION_KEYWORDS)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 金手指超期未使用检测：每个完整间隔只报一次；没有明确金手指设定时始终返回空。
     *
     * interval <= 1 直接放行：间隔为 1 会让模运算每章命中。
     * 每章使用的要求应由规划层表达，机械门禁只做兜底，避免互相矛盾的使用配额。
     *
     * @param currentContent 本章正文，可为 null。非空且本章已提及机制时直接放行——本检查在质量门内
     *                       于摘要落盘前执行，只有回读正文才能避免"本章用了但摘要还没生成"的误判
     */
    public List<ChapterIssueEntity> mechanismUsageIssues(List<ChapterSummaryEntity> summaries, StoryVO storyVO,
                                                         int chapterNo, String currentContent) {
        if (!cheatRuleEnabled(storyVO)) return List.of();
        if (mentionsMechanism(currentContent, storyVO)) return List.of();
        return mechanismUsageIssues(summaries, storyVO, chapterNo);
    }

    /** 兼容重载：不提供本章正文，仅按摘要判定（摘要已落盘时的口径） */
    public List<ChapterIssueEntity> mechanismUsageIssues(List<ChapterSummaryEntity> summaries, StoryVO storyVO, int chapterNo) {
        if (!cheatRuleEnabled(storyVO)) return List.of();
        int interval = usageInterval(storyVO);
        if (interval <= 1) return List.of();
        // 新摘要只在终稿引文核验成功后记 true；旧档的历史布尔值仍兼容，不回写。
        // false / null（已确认未体现 / 未核实）均不能重置使用间隔。
        int lastUsed = summaries == null ? 0 : summaries.stream()
                .filter(summary -> summary != null && summary.getChapterNo() != null
                        && summary.getChapterNo() <= chapterNo && Boolean.TRUE.equals(summary.getCheatMechanismUsed()))
                .mapToInt(ChapterSummaryEntity::getChapterNo).max().orElse(0);
        int gap = chapterNo - lastUsed;
        if (gap < interval || gap % interval != 0) return List.of();
        String name = mechanismName(storyVO);
        if (blank(name)) name = "已设定的金手指/系统";
        return List.of(ChapterIssueEntity.builder()
                .dimension("mechanism")
                .severity("BLOCKING")
                .evidence("截至第 " + chapterNo + " 章，连续 " + gap + " 章未记录核心机制的实际作用")
                .description(name + "在近 " + interval + " 章未体现实际作用")
                .suggestion("本章在既有能力边界内自然体现其对判断、选择或结果的实际影响，不得新增能力")
                .build());
    }

    /**
     * 金手指/核心能力运作机制跨章重复描述检测（**增量口径**）。
     *
     * 只在本章新引入描述且此前额度已满时报告，不让历史累计值使后续每章重复命中。
     * 历史取自摘要的 {@code mechanismDescribed}，不能依赖每批重置的 chapterContents。
     * 该字段由 ChapterWorker 机械写入，并随摘要跨批预载。
     *
     *
     * @param currentDescribed 本章正文是否引入机制描述（{@link #describesMechanism}）
     */
    public List<ChapterIssueEntity> mechanismDescriptionIssues(List<ChapterSummaryEntity> summaries, StoryVO storyVO,
                                                              int chapterNo, boolean currentDescribed) {
        if (!cheatRuleEnabled(storyVO)) return List.of();
        if (!currentDescribed) return List.of();
        List<Integer> priorDescribed = new ArrayList<>();
        if (summaries != null) {
            for (ChapterSummaryEntity summary : summaries) {
                if (summary == null || summary.getChapterNo() == null) continue;
                if (summary.getChapterNo() < chapterNo && Boolean.TRUE.equals(summary.getMechanismDescribed())) {
                    priorDescribed.add(summary.getChapterNo());
                }
            }
        }
        if (priorDescribed.size() < MAX_MECHANISM_DESCRIPTIONS) return List.of();
        String name = mechanismName(storyVO);
        if (blank(name)) name = "已设定的金手指/核心能力";
        List<Integer> all = new ArrayList<>(priorDescribed);
        all.add(chapterNo);
        return List.of(ChapterIssueEntity.builder()
                .dimension("mechanism")
                .severity("BLOCKING")
                .evidence("第 " + chapterNo + " 章再次大段描述机制原理；额度已于第 " + priorDescribed + " 章用满")
                .description(name + "运作机制跨章重复描述超过上限（全篇至多 " + MAX_MECHANISM_DESCRIPTIONS
                        + " 次：首次建立+关键升级），本样本累计 " + all)
                .suggestion("本章直接用行动展示操作过程和结果，删掉原理性解释段落；如需提醒机制存在，用角色的一个习惯性动作或一句话带过")
                .build());
    }

    /**
     * 机制类门禁的合并入口：供质量门在选定的正文上**重算**（修订稿复审也走这里）。
     * 两条检查都是 (summaries 历史 + 本章正文) 的纯函数，故每次改稿后都能重跑——
     * 修订真的清掉问题即闭环，不会永远挂在债上。
     */
    public List<ChapterIssueEntity> mechanismIssues(StoryVO storyVO, List<ChapterSummaryEntity> summaries,
                                                    int chapterNo, String currentContent) {
        List<ChapterIssueEntity> issues = new ArrayList<>(
                mechanismUsageIssues(summaries, storyVO, chapterNo, currentContent));
        issues.addAll(mechanismDescriptionIssues(summaries, storyVO, chapterNo,
                describesMechanism(currentContent, storyVO)));
        return issues;
    }

    /** 逗号、连接词等可分出名称与说明，但说明片段本身未必是别名。 */
    private static final String MECHANISM_LIST_SEPARATOR = "[、/+＆&]++";
    private static final String MECHANISM_SPLIT_REGEX =
            "(?:以及|[及与和]|带来(?:的)?|[，,。.；;：:！？!?（）()])++";
    private static final String EDGE_PUNCTUATION_REGEX =
            "^[，,。.;；:：（）()【】《》“”‘’\"'\\s]+|[，,。.;；:：（）()【】《》“”‘’\"'\\s]+$";
    private static final int MIN_PRIMARY_TERM_LENGTH = 4;
    private static final int MIN_DESCRIPTION_TERM_LENGTH = 8;

    private String[] mechanismTerms(String name) {
        java.util.LinkedHashSet<String> terms = new java.util.LinkedHashSet<>();
        String normalized = name == null ? "" : name.trim();
        if (!normalized.isEmpty()) {
            terms.add(normalized);
            String stripped = normalized.replaceAll(EDGE_PUNCTUATION_REGEX, "").trim();
            if (!stripped.isEmpty()) {
                terms.add(stripped);
            }
            for (String entry : stripped.split(MECHANISM_LIST_SEPARATOR)) {
                String[] parts = entry.strip().split(MECHANISM_SPLIT_REGEX);
                for (int i = 0; i < parts.length; i++) {
                    String term = parts[i].replaceAll(EDGE_PUNCTUATION_REGEX, "").strip();
                    int minimum = i == 0 ? MIN_PRIMARY_TERM_LENGTH : MIN_DESCRIPTION_TERM_LENGTH;
                    if (term.codePoints().filter(Character::isLetterOrDigit).limit(minimum).count() == minimum) {
                        terms.add(term);
                    }
                }
            }
        }
        return terms.toArray(String[]::new);
    }

    private static boolean containsAny(String text, String... keywords) {
        for (String keyword : keywords) {
            if (!blank(keyword) && text.contains(keyword)) return true;
        }
        return false;
    }

    /** 渲染有限长度的事实索引；仅注入已确认摘要字段，避免替代三账本。 */
    public String renderPrompt(ConsistencyIndexEntity index) {
        if (index == null) return "";
        StringBuilder sb = new StringBuilder("【跨章一致性索引】\n");
        append(sb, "时间线", windowTimeline(index.getTimeline()));
        append(sb, "伤情", index.getInjuries());
        append(sb, "术语", index.getTerms());
        append(sb, "关键数字", index.getNumbers());
        append(sb, "机制", index.getMechanisms());
        append(sb, "关系台账（当前态）", index.getRelations());
        return sb.length() == "【跨章一致性索引】\n".length() ? "" : sb.toString();
    }

    /**
     * 时间线窗口：只保留最近 {@link #TIMELINE_WINDOW_CHAPTERS} 章的条目。
     * 按条目自带章号判定（时间线是每章一条的心跳数据，老条目与近章摘要/三账本重复，
     * 随连载线性膨胀——125 章时仅此一节约 1.2k 字符）。只影响渲染视图，不动底层数据。
     */
    private static List<?> windowTimeline(List<?> timeline) {
        if (timeline == null || timeline.isEmpty()) {
            return timeline;
        }
        int latest = -1;
        for (Object o : timeline) {
            if (o instanceof ConsistencyIndexEntity.TimelineEntry t && t.getChapterNo() != null) {
                latest = Math.max(latest, t.getChapterNo());
            }
        }
        if (latest < 0) {
            return timeline;
        }
        int floor = latest - TIMELINE_WINDOW_CHAPTERS + 1;
        List<Object> windowed = new ArrayList<>();
        for (Object o : timeline) {
            if (o instanceof ConsistencyIndexEntity.TimelineEntry t) {
                if (t.getChapterNo() != null && t.getChapterNo() >= floor) {
                    windowed.add(o);
                }
            } else {
                // 非时间线条目（理论不存在）保守保留，不做静默丢弃
                windowed.add(o);
            }
        }
        return windowed;
    }

    /**
     * 时序锚：把「当前故事时间 + 主角当前年龄」渲染成一段自包含的硬锚文本。
     *
     * 每一路 prompt 都需显式提供当前年龄，避免把未来学段目标误当成当前能力。
     *
     * 为什么不编造：只从摘要里已记录、且经证据校验入账的年龄类关键数字取材；
     * 无年龄事实时返回空串，由装配器过滤该块，绝不猜一个年龄塞进去。
     *
     * 推算语义：年龄值记于其来源章号；调用方（计划/正文/蓝图）
     * 应当按当前故事时间往前推算，因此文本显式提示"按故事时间推算至本章"，而非把旧值当成本章值。
     *
     * @return 无年龄事实时返回空串
     */
    public static String renderTimeAnchor(List<ChapterSummaryEntity> summaries) {
        if (summaries == null || summaries.isEmpty()) {
            return "";
        }
        String timePoint = null;
        Integer timeChapterNo = null;
        var latestClock = cn.novel.yonren.domain.novel.service.armory.plan.ContinuityRhythmPolicy.latestClock(summaries, null);
        String ageValue = null;
        Integer ageChapterNo = null;
        String ageSubject = null;
        for (ChapterSummaryEntity summary : summaries) {
            if (summary == null || summary.getChapterNo() == null) {
                continue;
            }
            if (!blank(summary.establishedTimePoint())) {
                timePoint = summary.establishedTimePoint();
                timeChapterNo = summary.getChapterNo();
            }
            for (ChapterSummaryEntity.ConsistencyFact fact : safe(summary.getConsistencyFacts())) {
                if (!FactAuthority.isWorldFact(fact)) {
                    continue;
                }
                if (!"NUMBER".equalsIgnoreCase(nullToBlank(fact.getType()).trim())) {
                    continue;
                }
                if (!containsAny(fact.getSubject(), AGE_SUBJECT_KEYWORDS)) {
                    continue;
                }
                // 取章号最大者（摘要列表通常按章序累积，仍显式取最新，防乱序输入）
                if (ageChapterNo == null || summary.getChapterNo() >= ageChapterNo) {
                    ageValue = fact.getValue();
                    ageChapterNo = summary.getChapterNo();
                    ageSubject = blank(fact.getScope()) ? stripAgeSuffix(fact.getSubject()) : fact.getScope();
                }
            }
        }
        if (blank(ageValue) && blank(timePoint) && latestClock == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder("【时序锚】");
        if (latestClock != null) {
            sb.append("截至上一章末故事时钟（本章起点）：").append(latestClock.renderLabel())
                    .append(timeChapterNo == null ? "" : "（第" + timeChapterNo + "章）");
        } else if (!blank(timePoint)) {
            sb.append("截至上一章末故事时间（本章起点）：").append(timePoint)
                    .append(timeChapterNo == null ? "" : "（第" + timeChapterNo + "章）");
        }
        if (!blank(ageValue)) {
            if (latestClock != null || !blank(timePoint)) {
                sb.append("；");
            }
            sb.append(blank(ageSubject) ? "主角" : ageSubject).append("年龄：").append(ageValue)
                    .append("（第").append(ageChapterNo).append("章摘要记录；请按故事时间推算至本章，不得倒推变小）。\n")
                    .append(anchorConstraints());
        } else {
            sb.append("。\n");
        }
        return sb.toString();
    }

    /** 写手侧精简 1 行时序基准（不重复塞入 160 字审校条款）。 */
    public static String renderWriterTimeAnchor(List<ChapterSummaryEntity> summaries) {
        if (summaries == null || summaries.isEmpty()) {
            return "";
        }
        String timePoint = null;
        var latestClock = cn.novel.yonren.domain.novel.service.armory.plan.ContinuityRhythmPolicy.latestClock(summaries, null);
        String ageValue = null;
        String ageSubject = null;
        Integer ageChapterNo = null;
        for (ChapterSummaryEntity summary : summaries) {
            if (summary == null || summary.getChapterNo() == null) {
                continue;
            }
            if (!blank(summary.establishedTimePoint())) {
                timePoint = summary.establishedTimePoint();
            }
            for (ChapterSummaryEntity.ConsistencyFact fact : safe(summary.getConsistencyFacts())) {
                if (!FactAuthority.isWorldFact(fact)) {
                    continue;
                }
                if (!"NUMBER".equalsIgnoreCase(nullToBlank(fact.getType()).trim())
                        || !containsAny(fact.getSubject(), AGE_SUBJECT_KEYWORDS)) {
                    continue;
                }
                if (ageChapterNo == null || summary.getChapterNo() >= ageChapterNo) {
                    ageValue = fact.getValue();
                    ageChapterNo = summary.getChapterNo();
                    ageSubject = blank(fact.getScope()) ? stripAgeSuffix(fact.getSubject()) : fact.getScope();
                }
            }
        }
        if (blank(ageValue) && blank(timePoint) && latestClock == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder("截至上一章末基准：");
        if (latestClock != null) {
            sb.append("叙事时钟=").append(latestClock.renderLabel()).append("；");
        } else if (!blank(timePoint)) {
            sb.append("时间=").append(timePoint).append("；");
        }
        if (!blank(ageValue)) {
            sb.append(blank(ageSubject) ? "主角" : ageSubject).append("年龄=").append(ageValue)
                    .append("（年龄不得倒推；外在体能言行遵守生理与身份边界，含口语词汇、句式条理与话语权；内在认知保留设定已确立的优势）");
        }
        return sb.toString();
    }

    /** 写手首章精简 1 行起始年龄基准。 */
    public static String renderWriterSettingsAgeAnchor(String worldSetting, String protagonist, String outline) {
        String text = nullToBlank(worldSetting) + "\n" + nullToBlank(outline);
        Matcher matcher = SETTINGS_CHILD_AGE.matcher(text);
        if (!matcher.find()) {
            return "";
        }
        Integer age = parseAgeNumber(matcher.group(1) != null ? matcher.group(1) : matcher.group(2));
        if (age == null || age < 1 || age > 18) {
            return "";
        }
        String subject = leadingName(protagonist);
        return (subject == null ? "主角" : subject) + "起始年龄=" + age
                + "岁（按故事时间推算，外在体能言行贴合该年龄边界与既有身份，含口语词汇、句式条理与话语权；内在认知保留设定已确立的优势）";
    }

    /**
     * 设定兜底年龄锚：无摘要时 {@link #renderTimeAnchor} 为空，
     * 此处从明确的故事设定保守提取起始年龄。
     *
     * 命中从严：只在年龄明确绑定幼龄阶段词（"以4岁幼童的身份""4岁的孩童"）或"年仅/年方N岁"
     * 时才命中——"前世38岁""他38岁时"这类成人年龄一律不锚，宁可无锚也不误锚。
     *
     * 只允许无摘要时兜底（见 {@link #renderSettingsAgeAnchorIfNoSummaries}）：
     * 有摘要后以摘要锚为准，否则会把故事起始年龄钉死在中期。
     *
     * @return 锚文本；未命中返回空串（不编造）
     */
    public static String renderSettingsAgeAnchor(String worldSetting, String protagonist, String outline) {
        String text = nullToBlank(worldSetting) + "\n" + nullToBlank(outline);
        Matcher matcher = SETTINGS_CHILD_AGE.matcher(text);
        if (!matcher.find()) {
            return "";
        }
        Integer age = parseAgeNumber(matcher.group(1) != null ? matcher.group(1) : matcher.group(2));
        if (age == null || age < 1 || age > 18) {
            return "";
        }
        return renderOpeningAgeAnchor(leadingName(protagonist), age);
    }

    /** 首章审校只接受直接绑定主角的开篇设定，或主人公简介开头明确声明的年龄。 */
    public static String renderAuditSettingsAgeAnchor(List<ChapterSummaryEntity> history,
                                                       String worldSetting, String protagonist) {
        if (history != null && !history.isEmpty()) {
            return "";
        }
        String profile = nullToBlank(protagonist).strip();
        Integer profileAge = findAuditAge(AUDIT_PROFILE_AGE, profile);
        String name = null;
        Matcher head = AUDIT_PROFILE_NAME.matcher(profile);
        if (profileAge == null && head.lookingAt() && !AUDIT_AGE_TIME_SHIFT.matcher(head.group(1)).find()) {
            name = head.group(1);
            profileAge = findAuditAge(AUDIT_PROFILE_AGE, profile.substring(head.end()));
        }

        String role = "(?:主角|主人公)";
        String subject = name == null ? role : "(?:" + role + "(?:\\h*[:：]?\\h*" + Pattern.quote(name)
                + ")?|" + Pattern.quote(name) + ")";
        // 不在逗号或冒号后另起一句，以保留“十年后，……”及换行标题的时间限定。
        String start = "(?:\\A|[。！？!?；;.]|\\R)\\h*";
        String opening = "(?:故事开始时|(?:故事)?开篇时?)";
        String declaration = subject + AUDIT_AGE_SEPARATOR + AUDIT_AGE_FIELD;
        String setting = nullToBlank(worldSetting).replaceAll("([，,：:])\\h*\\R\\s*", "$1");
        Integer age = findAuditAge(Pattern.compile(start + "(?:故事|小说|本书)从\\h*" + declaration
                + "\\h*时(?:开始|展开|讲起)" + AUDIT_AGE_END), setting);
        if (age == null) {
            age = findAuditAge(Pattern.compile(start + "(?:" + opening + AUDIT_AGE_SEPARATOR + ")?"
                    + subject + AUDIT_AGE_SEPARATOR + "(?:(?:在)?" + opening + "\\h*)?"
                    + AUDIT_AGE_FIELD + AUDIT_CHILD_STAGE + AUDIT_AGE_END), setting);
        }
        if (age == null) {
            age = profileAge;
        }
        return age == null ? "" : renderOpeningAgeAnchor(name, age);
    }

    private static Integer findAuditAge(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            Integer age = parseAgeNumber(matcher.group("age"));
            if (age != null && age > 0) {
                return age;
            }
        }
        return null;
    }

    private static String renderOpeningAgeAnchor(String subject, int age) {
        return "【时序锚】" + (subject == null ? "主角" : subject) + "起始年龄：" + age
                + "岁（来自故事设定；这是故事开篇的年龄，请按故事时间推算至本章，不得倒推变小）。\n"
                + anchorConstraints();
    }

    /** 便捷入口：仅"无摘要"时回退设定锚；有摘要返回空串（摘要锚优先，防起始年龄被钉死在中期） */
    public static String renderSettingsAgeAnchorIfNoSummaries(List<ChapterSummaryEntity> summaries,
                                                              String worldSetting, String protagonist, String outline) {
        if (summaries != null && !summaries.isEmpty()) {
            return "";
        }
        return renderSettingsAgeAnchor(worldSetting, protagonist, outline);
    }

    /** 锚的硬约束正文：摘要时序锚与设定兜底锚共用同一份措辞，避免两处漂移 */
    private static String anchorConstraints() {
        return "硬约束：年龄、伤势、训练与特殊能力以本书已建立事实和设定为准。"
                + "本书明确允许的认知超前、特殊能力与表达媒介必须保留，不用年龄常识抹平；"
                + "本书未建立的新能力、新媒介不能临场发明来解题。"
                + "他人从行动、物证或交流中得出结论需要足够证据，但不规定必须观察几次、"
                + "也不要求固定的“留意→起疑→试探”顺序。"
                + "角色的外在行动与表达须符合已确立的生理能力、身份伪装和处境（含口语词汇、句式条理与社交话语权），"
                + "旁人面对超出该外壳的言行须给出合乎人设与已知信息的真实反应（不得无波澜配合）；"
                + "不因外在限制降低内在已确立的认知优势。判断具体行为须结合同一角色在本书中的事实。";
    }

    /** 设定兜底锚的命中式：年龄必须绑定幼龄阶段词或"年仅/年方"，否则不锚（防误锚成人年龄） */
    private static final Pattern SETTINGS_CHILD_AGE = Pattern.compile(
            "(\\d{1,2}|[一二三四五六七八九十]{1,3})\\s*岁\\s*的?\\s*(?:幼童|孩童|儿童|孩子|幼儿|婴儿|少年)"
                    + "|(?:年仅|年方)\\s*(\\d{1,2}|[一二三四五六七八九十]{1,3})\\s*岁");

    // 审校只接受相邻的姓名/主角标识和明确年龄字段，不在身份、动作或亲属描述中跳词寻找年龄。
    private static final String AUDIT_AGE_SEPARATOR = "\\h*[,，:：（(]?\\h*";
    private static final String AUDIT_AGE_FIELD = "(?:(?:年龄\\h*[:：为是]?|年仅|年方|现年|今年|是(?:个|一名|一个)?)\\h*)?"
            + "(?<age>[0-9]{1,2}|[一二三四五六七八九十]{1,3})\\h*岁";
    private static final String AUDIT_CHILD_STAGE = "(?:\\h*的?\\h*(?:幼童|孩童|儿童|孩子|小孩|幼儿|婴儿|少年|少女|男孩|女孩))?";
    private static final String AUDIT_AGE_END = "\\h*(?=$|[，,。；;！？!?）).]|\\R)";
    private static final Pattern AUDIT_PROFILE_AGE = Pattern.compile(
            "\\A" + AUDIT_AGE_SEPARATOR + AUDIT_AGE_FIELD + AUDIT_CHILD_STAGE + AUDIT_AGE_END);
    private static final Pattern AUDIT_PROFILE_NAME = Pattern.compile(
            "(?:(?:姓名|主角|主人公)\\h*[:：]\\h*)?([\\p{IsHan}·]{2,6}?|[A-Za-z][A-Za-z'’-]*)"
                    + "(?=$|[\\h，,:：（(]|年仅|年方|现年|今年|年龄)");
    private static final Pattern AUDIT_AGE_TIME_SHIFT = Pattern.compile(
            "前世|上一世|来世|未来|将来|日后|之后|曾经|后来|明年|次年|成年后|长大后"
                    + "|[0-9一二三四五六七八九十多几]+[年岁]后");

    /** 年龄数字解析：阿拉伯数字直读；中文数字支持 ≤ 九十九；解析失败返回 null */
    private static Integer parseAgeNumber(String raw) {
        if (blank(raw)) {
            return null;
        }
        String text = raw.trim();
        if (text.chars().allMatch(Character::isDigit)) {
            try {
                return Integer.parseInt(text);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        int tenIndex = text.indexOf('十');
        if (tenIndex < 0) {
            return chineseDigit(text);
        }
        Integer tens = tenIndex == 0 ? 1 : chineseDigit(text.substring(0, tenIndex));
        Integer ones = tenIndex == text.length() - 1 ? 0 : chineseDigit(text.substring(tenIndex + 1));
        return tens == null || ones == null ? null : tens * 10 + ones;
    }

    private static Integer chineseDigit(String text) {
        if (text == null || text.length() != 1) {
            return null;
        }
        int index = "零一二三四五六七八九".indexOf(text.charAt(0));
        return index < 0 ? null : index;
    }

    /** 主人公字段的头部人名（"主角甲，灵魂是……"→"主角甲"）；解析不出返回 null（锚里回退"主角"） */
    private static String leadingName(String protagonist) {
        if (blank(protagonist)) {
            return null;
        }
        String first = protagonist.split("[，,。；;、\\s]", 2)[0].trim();
        return first.length() >= 2 && first.length() <= 6 ? first : null;
    }

    /** 去掉 subject 里的年龄后缀，得到人物名（"主角甲月龄"→"主角甲"）；scope 缺失时的兜底 */
    private static String stripAgeSuffix(String subject) {
        String stripped = subject;
        for (String keyword : AGE_SUBJECT_KEYWORDS) {
            stripped = stripped.replace(keyword, "");
        }
        return stripped.trim();
    }

    private void append(StringBuilder sb, String title, List<?> values) {
        if (values == null || values.isEmpty()) return;
        // 只渲染最近的 MAX_RENDER_ENTRIES 条：list 按章节序累积，此前 limit 取头部会
        // 永远停在开篇旧事实上；渲染视图必须取近期条目。
        List<?> recent = values.size() > MAX_RENDER_ENTRIES
                ? values.subList(values.size() - MAX_RENDER_ENTRIES, values.size()) : values;
        sb.append(title).append("：");
        recent.forEach(value -> sb.append(compact(value)).append("；"));
        sb.append('\n');
    }

    /**
     * 紧凑渲染：只输出业务所需字段，避免完整 toString 字段名占满 prompt，
     * 给审校反馈和风格警示留出预算。
     */
    private static String compact(Object value) {
        if (value instanceof ConsistencyIndexEntity.TimelineEntry t) {
            // storyTime（故事内历法时间）是写手的对齐锚点，一并保留
            return "第" + t.getChapterNo() + "章 " + abbreviate(t.getEvent(), 60)
                    + (t.getStoryTime() == null ? "" : "〔" + t.getStoryTime() + "〕");
        }
        if (value instanceof ConsistencyIndexEntity.InjuryEntry i) {
            return i.getCharacter() + "：" + abbreviate(i.getLastStatus(), 40)
                    + (i.getFirstChapter() == null ? "" : "（首见第" + i.getFirstChapter() + "章）");
        }
        if (value instanceof ConsistencyIndexEntity.TermEntry t) {
            return t.getCanonical() + (t.getAliases() == null || t.getAliases().isEmpty() ? ""
                    : "（别名:" + String.join("/", t.getAliases()) + "）");
        }
        if (value instanceof ConsistencyIndexEntity.NumberEntry n) {
            return n.getName() + "=" + abbreviate(String.valueOf(n.getValue()), 30) + "（第" + n.getChapterNo() + "章）";
        }
        if (value instanceof ConsistencyIndexEntity.MechanismEntry m) {
            return m.getName() + "（间隔" + m.getUsageInterval() + "章，上次第" + m.getLastUsedChapter() + "章）";
        }
        if (value instanceof ConsistencyIndexEntity.RelationEntry r) {
            return r.getPair() + "——" + abbreviate(String.valueOf(r.getRelation()), 40)
                    + (r.getLastChapter() == null ? "" : "（至第" + r.getLastChapter() + "章）");
        }
        return String.valueOf(value);
    }

    private static String abbreviate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + '…';
    }

    private int usageInterval(StoryVO storyVO) {
        return StoryCommandAssembler.effectiveCheatUsageInterval(storyVO == null || storyVO.getFeatures() == null
                ? null : storyVO.getFeatures().getCheatUsageInterval());
    }
    private boolean containsInjury(String status) { String s = status.toLowerCase(Locale.ROOT); return s.contains("伤") || s.contains("创") || s.contains("骨折") || s.contains("中毒") || s.contains("残疾"); }
    private String injuryLocation(String status) { for (String part : status.split("[，,；;。 ]")) if (part.contains("肩") || part.contains("臂") || part.contains("腿") || part.contains("胸") || part.contains("腹") || part.contains("头") || part.contains("背")) return part; return "未明确部位"; }
    private String injurySeverity(String status) { if (status.contains("重伤") || status.contains("濒死") || status.contains("致命")) return "重"; if (status.contains("轻伤")) return "轻"; return "未评级"; }
    private boolean isMechanism(String text, StoryVO storyVO) {
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains("系统") || lower.contains("金手指") || lower.contains("外挂") || lower.contains("面板")) {
            return true;
        }
        String configured = mechanismName(storyVO);
        if (configured == null) {
            return false;
        }
        for (String term : mechanismTerms(configured)) {
            if (!blank(term) && lower.contains(term.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }
    private void appendConsistencyFacts(ConsistencyIndexEntity index, Map<String, ConsistencyIndexEntity.InjuryEntry> injuries,
                                        ChapterSummaryEntity summary, Integer chapterNo) {
        for (ChapterSummaryEntity.ConsistencyFact fact : safe(summary.getConsistencyFacts())) {
            if (!FactAuthority.isWorldFact(fact) || blank(fact.getType())) continue;
            switch (fact.getType().trim().toUpperCase(Locale.ROOT)) {
                case "TIMELINE" -> index.getTimeline().add(new ConsistencyIndexEntity.TimelineEntry(fact.getSubject(), chapterNo, fact.getValue(), fact.getEvidence()));
                case "INJURY" -> injuries.put(fact.getSubject() + "#" + nullToBlank(fact.getScope()), new ConsistencyIndexEntity.InjuryEntry(fact.getSubject(), fact.getScope(), injurySeverity(nullToBlank(fact.getValue())), chapterNo, fact.getValue(), fact.getEvidence()));
                case "TERM" -> index.getTerms().add(new ConsistencyIndexEntity.TermEntry(fact.getSubject(), blank(fact.getValue()) ? List.of() : List.of(fact.getValue()), chapterNo));
                case "NUMBER" -> index.getNumbers().add(new ConsistencyIndexEntity.NumberEntry(fact.getSubject(), fact.getValue(), chapterNo, fact.getScope()));
                // 人际关系 新增）：此前关系变化只存于 characterBeats 的自由文本，
                // 是唯一"不可机械核验"的主要维度；RELATION 事实让它进入与伤情/术语同一套证据链
                case "RELATION" -> upsertRelation(index, fact.getSubject(), fact.getValue(), chapterNo, fact.getEvidence());
                default -> { }
            }
        }
    }

    /**
     * 关系按「双方」去重并保留最近一次更新：台账要回答的是"**现在**什么关系"，
     * 而不是"哪一章变过"（变化过程由 characterBeats 承载，台账只存当前态）。
     * 同一对双方再次出现 = 关系演变，覆盖旧值并更新 lastChapter，首见章号保留在 firstChapter
     */
    private void upsertRelation(ConsistencyIndexEntity index, String pair, String relation,
                                Integer chapterNo, String evidence) {
        if (blank(pair)) return;
        for (ConsistencyIndexEntity.RelationEntry existing : index.getRelations()) {
            if (pair.equals(existing.getPair())) {
                existing.setRelation(nullToBlank(relation));
                existing.setLastChapter(chapterNo);
                existing.setEvidence(evidence);
                return;
            }
        }
        index.getRelations().add(new ConsistencyIndexEntity.RelationEntry(
                pair, nullToBlank(relation), chapterNo, chapterNo, evidence));
    }
    private static boolean blank(String value) { return value == null || value.isBlank(); }
    private static String nullToBlank(String value) { return value == null ? "" : value; }
    private static <T> List<T> safe(List<T> values) { return values == null ? List.of() : values; }
}
