package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ForeshadowScheduleEntity;
import java.util.Set;
import java.util.HashSet;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.entity.VolumeBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.service.armory.StoryCommandAssembler;
import cn.novel.yonren.domain.novel.service.armory.plan.StoryPacing;
import cn.novel.yonren.domain.novel.service.armory.quality.NarrativeProgressionPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.UsedPatternPolicy;
import cn.novel.yonren.types.utils.JsonParseFallback;
import com.alibaba.fastjson2.JSON;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 滚动大纲服务：阶段蓝图的触发判断/窗口计算/prompt 组装/解析规整，纯函数无状态——
 * LLM 调用与落盘由蓝图节点与仓储承担。
 * 治长线漂移：近程记忆只有 5 章摘要，阶段方向原先只存在于静态大纲；
 * 每跨过阶段边界生成一版阶段蓝图链式锚定，生成输入固定四件套：
 * 原始大纲（北极星）+ 上一版蓝图（强制结转审计）+ 近章摘要 + 待回收伏笔。
 * 窗口规则：新书第一阶段默认 1-10 章；后续阶段以自然弧线决定终点，默认窗长 30-80 章。
 * 作者章段、归属卷与全书硬上限可收窄阶段；续写批次只确定需覆盖哪些章，不限定蓝图终点。
 */
@Service
@Slf4j
public class RollingOutlineService {

    /** 首阶段默认窗长（章）：唯一写死处，仅故事起步的首版蓝图使用 */
    public static final int STAGE_LENGTH = 10;
    /** 后续阶段窗长下限（章，含）：30 */
    public static final int MIN_STAGE_LENGTH = 30;
    /** 后续阶段窗长上限（章，含）：80 */
    public static final int MAX_STAGE_LENGTH = 80;
    /** 里程碑任务条数上限 */
    public static final int MAX_TASKS = 6;

    /**
     * **章级主线推进的排期窗**（章）。
     *
     * 阶段可覆盖至多 80 章，一次产出等量章级推进容易截断。
     * 蓝图先给出首窗，规划接近缺口时再根据最新正文记忆逐窗补齐。
     * 取 15 = 3 个标准计划段（段长 5 章）。
     */
    public static final int MAINLINE_WINDOW = 15;
    /** 阶段进入护栏条数上限 */
    public static final int MAX_ENTRY_CONSTRAINTS = 6;
    /** 阶段退出条件条数上限 */
    public static final int MAX_EXIT_CONDITIONS = 8;
    /** 结转任务条数上限 */
    public static final int MAX_CARRIED_TASKS = 8;
    /** 收官节点上限，避免模型不断追加新终局 */
    public static final int MAX_FINALE_BEATS = 12;
    /** 完结预算前置提前量（章）：距硬性完结上限 ≤ 该值时蓝图进入收官收敛（不再开新线/逐步清空终局节点） */
    public static final int CONVERGENCE_LEAD = 60;
    /** 卷窗长下限（章，含）：一次剧情移动（承转合）的最小体量 */
    public static final int MIN_VOLUME_LENGTH = 300;
    /** 卷窗长上限（章，含）：单卷最大体量（超限由末卷收敛排布消化） */
    public static final int MAX_VOLUME_LENGTH = 800;
    /** 卷内"承转合"节拍条数上限 */
    public static final int MAX_VOLUME_BEATS = 4;
    /** 卷内弧清单条数上限 */
    public static final int MAX_VOLUME_ARC_PLAN = 8;
    /** 卷结束条件条数上限 */
    public static final int MAX_VOLUME_EXIT_CONDITIONS = 8;
    /** 卷级伏笔种子条数上限 */
    public static final int MAX_VOLUME_SEEDS = 8;
    /** 蓝图生成回看的近章摘要数 */
    public static final int BLUEPRINT_SUMMARY_COUNT = 10;

    private static final JsonMapper BLUEPRINT_MAPPER = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    /**
     * 悬念档位表的**聚焦补采结果**（只含补采的两个字段）。
     */
    public record SuspenseLadderPatch(String coreSuspense, List<String> suspenseLadder) {
    }

    /**
     * 补采 prompt 的时序锚渲染（三处聚焦补采共用）：与主蓝图（{@code buildGenerationPrompt}）
     * 同一口径——先摘要锚（当前年龄），新书首段无摘要时退设定兜底锚；两者皆无则返回空串不注入（不编造）。
     * 档位表/章级推进/排期 intent 都会下沉为计划与正文，源头不带锚，下游闸门就会与产出互相打架。
     */
    private String renderAnchorForPrompt(StoryContextEntity storyContext, List<ChapterSummaryEntity> summaries) {
        String anchor = ConsistencyIndexService.renderTimeAnchor(summaries);
        if (StringUtils.isBlank(anchor) && storyContext != null) {
            anchor = ConsistencyIndexService.renderSettingsAgeAnchorIfNoSummaries(summaries,
                    storyContext.getWorldSetting(), storyContext.getProtagonist(), storyContext.getOutline());
        }
        return StringUtils.isBlank(anchor) ? "" : "\n" + anchor + "\n";
    }

    /**
     * 组装**悬念档位补采 prompt**。
     *
     * 档位表是主线推进校验的标尺，长蓝图输出可能遗漏这两个字段。
     * 缺失时聚焦补采，避免档位校验和进度观测静默失效。
     * 输入只取故事大纲与本阶段目标/任务，减少无关上下文。
     * 与主蓝图同口径注入时序锚，新书首段使用设定兜底。
     */
    public String buildSuspenseLadderRepairPrompt(StoryContextEntity storyContext,
                                                  StageBlueprintEntity blueprint,
                                                  List<ChapterSummaryEntity> summaries) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是一名资深小说主编。上一步为长篇连载制定阶段蓝图时，遗漏了「主线推进标尺」两项字段，")
                .append("现在**只补这两项**，不要重复输出其他字段。\n\n");
        sb.append("【故事大纲】\n").append(nullToBlank(storyContext == null ? null : storyContext.getOutline())).append("\n");
        sb.append("【主人公】\n").append(nullToBlank(storyContext == null ? null : storyContext.getProtagonist())).append("\n");
        sb.append(renderAnchorForPrompt(storyContext, summaries));
        sb.append("【本阶段目标】\n").append(nullToBlank(blueprint == null ? null : blueprint.getStageGoal())).append("\n");
        if (blueprint != null && blueprint.getTasks() != null && !blueprint.getTasks().isEmpty()) {
            sb.append("【本阶段里程碑】\n");
            for (String task : blueprint.getTasks()) {
                sb.append("- ").append(nullToBlank(task)).append("\n");
            }
        }
        sb.append("\n【要求】\n")
                .append("1. coreSuspense：一句话写明**本书的核心悬念**——全书围绕「什么未知」展开，跨阶段稳定；\n")
                .append("2. suspenseLadder：该悬念的**推进档位表**，3-6 档、有序，从「完全不知」排到「彻底摊牌」；\n")
                .append("3. 每档必须写成**可观察**的表述（谁知道了什么 / 谁做了什么决定 / 什么被公开），")
                .append("**严禁**写成内心感受、情绪波动或氛围渲染；\n")
                .append("4. 档位索引不得倒退；与蓝图逐字对表且去标签后非重复的 mainLineAdvance 可承载同一粗档内的推进，")
                .append("缺少这种细推进时仍按连续 3 章同档的风险门禁处理，不要靠提前揭谜凑换档；\n")
                .append("5. 不要输出 Markdown，不要输出解释文字。\n");
        sb.append("\n请严格按照以下 JSON 格式输出（**只输出这两个字段**）：\n")
                .append("{\"coreSuspense\":\"本书核心悬念一句话\",")
                .append("\"suspenseLadder\":[\"档位1（完全不知）\",\"档位2（可观察的中间态）\",\"档位3（彻底摊牌）\"]}");
        return sb.toString();
    }

    /**
     * 解析补采输出（只认这两个字段）；不可用返回 null——调用方据此告警，不让缺失静默通过。
     */
    public SuspenseLadderPatch parseSuspenseLadderPatch(String raw) {
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        try {
            SuspenseLadderPatch patch = JsonParseFallback.parse(raw, text -> {
                try {
                    return BLUEPRINT_MAPPER.readValue(text, SuspenseLadderPatch.class);
                } catch (Exception e) {
                    throw new IllegalArgumentException(e);
                }
            });
            if (patch == null || patch.suspenseLadder() == null || patch.suspenseLadder().size() < 2) {
                return null;
            }
            return patch;
        } catch (Exception e) {
            log.warn("悬念档位补采输出解析失败：{}", e.getMessage());
            return null;
        }
    }

    // ==================== 章级主线推进 · 聚焦补采 ====================

    /**
     * 章级主线推进的**聚焦补采结果**（只含这一个字段）。
     */
    public record MainLinePatch(List<StageBlueprintEntity.MainLineBeat> mainLineByChapter) {
    }

    /** 排期窗终点：{@code min(endChapter, startChapter + MAINLINE_WINDOW - 1)} */
    public static int mainLineWindowEnd(StageBlueprintEntity blueprint) {
        if (blueprint == null || blueprint.getStartChapter() == null) {
            return 0;
        }
        return mainLineWindowEnd(blueprint, blueprint.getStartChapter());
    }

    public static int mainLineWindowEnd(StageBlueprintEntity blueprint, int start) {
        int end = blueprint.getEndChapter() == null ? start : blueprint.getEndChapter();
        return Math.min(end, addLength(start, MAINLINE_WINDOW));
    }

    /**
     * 组装**章级主线推进补采 prompt**。
     *
     * 逐章数组在长蓝图输出中可能被遗漏，缺失时使用聚焦补采，
     * 不将可靠性建立在模型对一次完整提示的服从上。
     *
     * 输入带**已确定的档位表**：章级推进必须与档位相容（不得出现档位倒退），
     * 否则两张表会互相打架——校验侧却是各自独立跑的，冲突要到很晚才暴露。
     */
    public String buildMainLineRepairPrompt(StoryContextEntity storyContext, StageBlueprintEntity blueprint,
                                            List<ChapterSummaryEntity> summaries) {
        int start = blueprint == null || blueprint.getStartChapter() == null ? 1 : blueprint.getStartChapter();
        return buildMainLineWindowPrompt(storyContext, blueprint, summaries, start, mainLineWindowEnd(blueprint));
    }

    public String buildMainLineWindowPrompt(StoryContextEntity storyContext, StageBlueprintEntity blueprint,
                                            List<ChapterSummaryEntity> summaries, int start, int end) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是一名资深小说主编。补齐本阶段的逐章主线推进，**只补这一项**，不要重复输出其他字段。\n");
        if (blueprint != null && blueprint.getEndChapter() != null) {
            sb.append("阶段截止第").append(blueprint.getEndChapter()).append("章，按实写进展和剩余篇幅安排当前窗口。")
                    .append("已完成的事项承接后果，未证实的线索保留知情边界，不为窗口结束强行收束阶段。\n");
        }
        sb.append("【故事大纲】\n").append(nullToBlank(storyContext == null ? null : storyContext.getOutline())).append("\n");
        sb.append("【主人公】\n").append(nullToBlank(storyContext == null ? null : storyContext.getProtagonist())).append("\n");
        sb.append(renderAnchorForPrompt(storyContext, summaries));
        sb.append("【本阶段目标】\n").append(nullToBlank(blueprint == null ? null : blueprint.getStageGoal())).append("\n");
        if (blueprint != null && blueprint.getTasks() != null && !blueprint.getTasks().isEmpty()) {
            sb.append("【本阶段里程碑】\n");
            for (String task : blueprint.getTasks()) {
                sb.append("- ").append(nullToBlank(task)).append("\n");
            }
        }
        if (blueprint != null && blueprint.getSuspenseLadder() != null && !blueprint.getSuspenseLadder().isEmpty()) {
            sb.append("【核心悬念】\n").append(nullToBlank(blueprint.getCoreSuspense())).append("\n");
            sb.append("【悬念推进档位表】（已确定，章级推进必须与之相容，档位索引不得倒退）\n");
            List<String> ladder = blueprint.getSuspenseLadder();
            for (int i = 0; i < ladder.size(); i++) {
                sb.append("  ").append(i + 1).append(". ").append(nullToBlank(ladder.get(i))).append("\n");
            }
        }
        if (blueprint != null && blueprint.getMainLineByChapter() != null) {
            for (var beat : blueprint.getMainLineByChapter()) {
                if (beat == null || beat.getChapterNo() == null || StringUtils.isBlank(beat.getAdvance())) continue;
                if (beat.getChapterNo() == start - 1 || beat.getChapterNo() == end + 1) {
                    sb.append("相邻排期（仅供衔接，实际进展以正文为准）第").append(beat.getChapterNo())
                            .append("章：").append(beat.getAdvance()).append('\n');
                }
            }
        }
        appendRecentProgress(sb, summaries, start);
        sb.append("旧排期不能证明事情已发生，已完成的行动只排后果或新变化。\n");
        sb.append(NarrativeProgressionPolicy.guidance());
        sb.append(mainLineRequirements(start, end));
        sb.append("\n请严格按照以下 JSON 格式输出（只输出这一项，替换所有占位内容）：\n")
                .append("{\"mainLineByChapter\":").append(mainLineExample(start, end)).append("}");
        return sb.toString();
    }

    private void appendRecentProgress(StringBuilder sb, List<ChapterSummaryEntity> summaries, int start) {
        List<ChapterSummaryEntity> past = summaries == null ? List.of() : summaries.stream()
                .filter(s -> s != null && s.getChapterNo() != null && s.getChapterNo() < start)
                .toList();
        sb.append("\n【已发生的近章推进·不是待执行模板】\n");
        for (ChapterSummaryEntity summary : recentSummaries(past)) {
            sb.append("- 第").append(summary.getChapterNo()).append("章：")
                    .append(StringUtils.abbreviate(nullToBlank(summary.getSummary()), 180)).append("\n");
        }
    }

    private String mainLineExample(int start, int end) {
        List<StageBlueprintEntity.MainLineBeat> example = new ArrayList<>();
        for (int no = start; no <= end; no++) {
            example.add(new StageBlueprintEntity.MainLineBeat(no,
                    "【从允许的剧情线中选一】第" + no + "章独有的具体选择、局面变化及后续影响（替换占位内容）"));
        }
        return JSON.toJSONString(example);
    }

    private String mainLineRequirements(int start, int end) {
        int count = Math.max(1, end - start + 1);
        StringBuilder sb = new StringBuilder();
        sb.append("\n【逐章主线推进要求】\n")
                .append("1. 为第 ").append(start).append("–").append(end).append(" 章的**每一章**写一条「本章主线推进」，")
                .append("共 ").append(count).append(" 条，章号从 ").append(start).append(" 连续排到 ")
                .append(end).append("，不得缺章或跳号；\n")
                .append("2. 每条写**本章在主线上的推进**：谁知道了什么 / 谁做了什么决定 / 什么被公开，")
                .append("**严禁**写成内心感受、情绪波动或氛围渲染；\n")
                .append("3. 相邻两章**不得雷同**——读者要能一眼看出这两章各自推进了什么；")
                .append("更不得用「继续观察」「进一步推进」这类空话占位；\n")
                .append("3.1 ⚠️ **每条必须回答『比上一章多知道了什么 / 改变了什么决定』**——这是主线推进的实质：\n")
                .append("  若上一章已说过「角色丁决定守密」，本章不能写成「角色丁守住秘密」——那是同一件事换场景；")
                .append("  要写的是「角色丁把守密从答应升级为**主动对外遮挡**」或「角色甲把判断从怀疑升级为**摊牌**」；")
                .append("  若两章的推进语可互换位置（把本章和上一章的顺序对调也读得通），说明推进写空了，必须重写；\n")
                .append("  （实测反例：连续 4 章的推进都是「核心圈初步形成保护性默契」+ 各换场景——内容变了、档位语义没变，")
                .append("   阅读观感就是整段停滞。档位语义级推进 = 新事实被知晓 / 新决定被做出，不是「又发生了一件事」。）\n")
                .append("3.2 ⚠️ **每条推进须写出人物在具体动机与阻力下的真实抉择与局面变化**——")
                .append("可以由交锋博弈、合作破局、暗流试探承载，也可以由改变后续行动的关键独处决断承载，")
                .append("**避免**写成纯机械行政流程仪式（只见清点、签收、锁门、交接而不见人物取舍与波澜）。\n")
                .append("3.3 ⚠️ **每条推进必须以通用剧情线标签开头**，四选一：")
                .append("【主线】（核心主冲突、阶段关键目标与破局推进）/【成长】（能力、实力、资源、筹码或功法/技能的实质提升）")
                .append("/【暗线】（伏笔、疑点调查、幕后隐情与线索试探）/【关系】（人物互动、情感羁绊、阵营联结与势力博弈）；\n")
                .append("  ⚠️ **核心推进配额：主线 + 成长 合计每段 ≥2/5**——保证故事重心始终推进主干冲突与主角能力/筹码演变，不致脱靶；\n")
                .append("  主线与成长章须落到故事大纲本阶段的核心里程碑链条上，")
                .append("不得用“整理记录/日常走流程/原地复盘”类行政动作充数——那是事务不是推进；\n")
                .append("  且**暗线每段至多半数、不得连续超过两章**——暗线信息可自然融入主线或关系场中推进，")
                .append("避免整段连排暗线导致主干推进与角色成长长期缺席。\n")
                .append("4. 整体必须与上方档位表相容：档位索引不得倒退，且每一章的推进应能对应到某个档位；\n")
                .append("5. 不要输出 Markdown，不要输出解释文字。\n");
        return sb.toString();
    }

    // ==================== 章级推进 · 线别纪律 ====================

    /**
     * 章级推进允许的通用剧情线标签：核心推进线（主线/成长）受下限配额约束，
     * 暗线受上限约束，关系线填满人物与阵营互动空间（全题材通用，不绑定单书题材）。
     */
    public static final Set<String> MAIN_LINE_TAGS = Set.of("主线", "成长", "暗线", "关系");

    /** 核心推进线标签：主线与成长配额下限见 {@link #mainLineDisciplineIssues} */
    public static final Set<String> HARD_LINE_TAGS = Set.of("主线", "成长");

    /** 核心推进配额下限分子/分母：每段 ≥ 总章数×2/5（5 章段即 ≥2 章） */
    public static final int HARD_LINE_MIN_NUMERATOR = 2;
    public static final int HARD_LINE_DENOMINATOR = 5;

    /** 线别分布观测行的固定显示顺序（核心推进在前） */
    private static final String[] TAG_DISPLAY_ORDER = {"主线", "成长", "暗线", "关系"};

    /**
     * 章级推进的**线别纪律**机械校验：每条推进必须以通用剧情线标签开头；
     * 暗线每段不得超过半数或连续超过两章；核心推进线（主线/成长）每段不得低于 2/5。
     */
    public static List<String> mainLineDisciplineIssues(StageBlueprintEntity blueprint) {
        List<String> issues = new ArrayList<>();
        if (blueprint == null || blueprint.getMainLineByChapter() == null) {
            return issues;
        }
        List<StageBlueprintEntity.MainLineBeat> beats = blueprint.getMainLineByChapter().stream()
                .filter(b -> b != null && b.getChapterNo() != null && StringUtils.isNotBlank(b.getAdvance()))
                .toList();
        if (beats.isEmpty()) {
            return issues;
        }
        int suspense = 0;
        int hardLine = 0;
        Integer prevNo = null;
        int consecutiveDark = 0;
        int streakStart = 0;
        for (StageBlueprintEntity.MainLineBeat beat : beats) {
            String advance = beat.getAdvance().trim();
            String tag = null;
            if (advance.startsWith("【")) {
                int close = advance.indexOf('】');
                if (close > 1 && MAIN_LINE_TAGS.contains(advance.substring(1, close))) {
                    tag = advance.substring(1, close);
                }
            }
            if (tag == null) {
                issues.add("第 " + beat.getChapterNo() + " 章推进未标通用剧情线标签"
                        + "（须以【主线】/【成长】/【暗线】/【关系】之一开头）："
                        + brief(advance));
                consecutiveDark = 0;
                prevNo = beat.getChapterNo();
                continue;
            }
            if (HARD_LINE_TAGS.contains(tag)) {
                hardLine++;
            }
            boolean isDark = "暗线".equals(tag);
            if (isDark) {
                suspense++;
                if (prevNo != null && beat.getChapterNo() == prevNo + 1 && consecutiveDark > 0) {
                    consecutiveDark++;
                    if (consecutiveDark == 3) {
                        issues.add("第 " + streakStart + "-" + beat.getChapterNo() + " 章暗线连续三章以上"
                                + "——部分暗线信息应融入主线或关系场承载");
                    }
                } else {
                    consecutiveDark = 1;
                    streakStart = beat.getChapterNo();
                }
            } else {
                consecutiveDark = 0;
            }
            prevNo = beat.getChapterNo();
        }
        if (suspense * 2 > beats.size()) {
            issues.add("暗线里程碑 " + suspense + "/" + beats.size() + " 超过半数"
                    + "——把其中一部分改由【主线】/【关系】场景承载同一信息");
        }
        if (hardLine * HARD_LINE_DENOMINATOR < beats.size() * HARD_LINE_MIN_NUMERATOR) {
            issues.add("核心推进线（主线/成长）仅 " + hardLine + "/" + beats.size() + " 章，"
                    + "低于配额下限 2/5——每段至少 2/5 章必须落实主线或角色成长"
                    + "（单纯行政走流程或重复摸鱼不算实质推进）");
        }
        return issues;
    }

    /**
     * 线别分布观测行（固定顺序：主粮在前、未标兜底）——每段蓝图一眼可查，
     * 不必再人工数 rolling-outline.json。观测不到的失衡就不会被修。
     */
    public static String mainLineDistribution(StageBlueprintEntity blueprint) {
        if (blueprint == null || blueprint.getMainLineByChapter() == null) {
            return "（无章级推进）";
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String tag : TAG_DISPLAY_ORDER) {
            counts.put(tag, 0);
        }
        int untagged = 0;
        for (StageBlueprintEntity.MainLineBeat beat : blueprint.getMainLineByChapter()) {
            if (beat == null || StringUtils.isBlank(beat.getAdvance())) {
                continue;
            }
            String advance = beat.getAdvance().trim();
            String tag = null;
            if (advance.startsWith("【")) {
                int close = advance.indexOf('】');
                if (close > 1 && MAIN_LINE_TAGS.contains(advance.substring(1, close))) {
                    tag = advance.substring(1, close);
                }
            }
            if (tag == null) {
                untagged++;
            } else {
                counts.merge(tag, 1, Integer::sum);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            sb.append(sb.length() > 0 ? " " : "").append(entry.getKey()).append(entry.getValue());
        }
        if (untagged > 0) {
            sb.append(" 未标").append(untagged);
        }
        return sb.toString();
    }

    /** 线别纪律驳回的回注话术：与聚焦补采同款差异化修正指令 */
    public static String mainLineDisciplineFeedback(List<String> issues) {
        return "\n\n【上一版章级主线推进被机械驳回】以下问题必须修正（其余部分可保留）：\n- "
                + String.join("；\n- ", issues)
                + "\n\n修正要求（逐条执行，**不得只换措辞**）："
                + "\n1. 每条推进以【主线】/【成长】/【暗线】/【关系】之一**开头**；"
                + "\n2. 核心推进线（主线/成长）每段至少占 2/5——不足时把对应章的推进改由主线目标或实质成长承载，"
                + "内容取自章节大纲本阶段的里程碑链条，纯事务走流程不算数；"
                + "\n3. 暗线至多半数、不得连续超过两章——暗线信息不删，可融入主线或关系交锋中承载；"
                + "\n4. 每条推进写出明确的人物动机、冲突阻力和局面变化，避免纯单调流程动作；"
                + "\n5. 重新输出**完整** mainLineByChapter（章数与章号不变）。";
    }

    /** 违规信息里截断以便阅读 */
    private static String brief(String value) {
        return value == null ? "" : (value.length() <= 30 ? value : value.substring(0, 30) + "…");
    }

    // ==================== 伏笔兑现排期表 · 聚焦补采P2b） ====================

    /**
     * 伏笔排期补采结果（只含这一个字段）。
     *
     * ⚠️ 分量名必须**逐字等于 prompt 里给的 JSON key**（{@code foreshadowSchedule}）——
     * 叫 {@code schedule} 会让 Jackson 找不到属性、整个 patch 反序列化为 null，
     * 而调用方只会看到"补采没拿到结果"，根因极难追。（与 {@code MainLinePatch.mainLineByChapter} 同款约定。）
     */
    public record ForeshadowSchedulePatch(
            List<ForeshadowScheduleEntity.ScheduleItem> foreshadowSchedule) {
    }

    /**
     * 组装**伏笔兑现排期表补采 prompt**（P2b）。
     *
     * 同为**聚焦补采**：排期表是个逐条对象数组，放在长 prompt 里被静默省略的概率只会比档位表更高。
     *
     * 核心要求是"至少 1 条跨阶段"——这是治「段计划视野 5 章 ⇒ 只能本段内埋本段内收」
     * 的唯一结构性手段。不写死这条，排期表会退化成"把本来就会收的线登记一遍"。
     *
     * 时序锚与主规划同源，避免未来事实进入当前排期意图后与审校约束冲突。
     */
    public String buildForeshadowScheduleRepairPrompt(StoryContextEntity storyContext,
                                                     StageBlueprintEntity blueprint,
                                                     int hardTotal,
                                                     List<ForeshadowScheduleEntity.ScheduleItem> carried,
                                                     List<ChapterSummaryEntity> summaries) {
        int start = blueprint == null || blueprint.getStartChapter() == null ? 1 : blueprint.getStartChapter();
        int end = blueprint == null || blueprint.getEndChapter() == null ? start : blueprint.getEndChapter();

        StringBuilder sb = new StringBuilder();
        sb.append("你是一名资深小说主编。上一步为长篇连载制定阶段蓝图时，遗漏了「伏笔兑现排期表」，")
                .append("现在**只补这一项**，不要重复输出其他字段。\n\n");
        sb.append("【故事大纲】\n").append(nullToBlank(storyContext == null ? null : storyContext.getOutline())).append("\n");
        sb.append("【本阶段目标】\n").append(nullToBlank(blueprint == null ? null : blueprint.getStageGoal())).append("\n");
        sb.append(renderAnchorForPrompt(storyContext, summaries));
        if (blueprint != null && blueprint.getTasks() != null && !blueprint.getTasks().isEmpty()) {
            sb.append("【本阶段里程碑】\n");
            for (String task : blueprint.getTasks()) {
                sb.append("- ").append(nullToBlank(task)).append("\n");
            }
        }
        if (carried != null && !carried.isEmpty()) {
            sb.append("【上一版已排期、仍在养的长线】（**不要重复排**，它们会自动结转）\n");
            for (ForeshadowScheduleEntity.ScheduleItem item : carried) {
                sb.append("- ").append(nullToBlank(item.getIntent()))
                        .append("（第").append(item.getPlantChapter()).append("章埋 → 第")
                        .append(item.getPayoffChapter()).append("章收，状态 ").append(item.getStatus()).append("）\n");
            }
        }
        sb.append("\n【要求】\n")
                .append("1. 列出本阶段新安排的伏笔，每条给出 intent（要达成什么，一两句话说清）/ ")
                .append("plantChapter（计划埋设章）/ payoffChapter（计划回收章）；\n")
                .append("2. plantChapter 必须落在本阶段区间（第 ").append(start).append("-").append(end).append(" 章）内；\n")
                .append("3. **payoffChapter 必须大于 plantChapter**；\n");
        // ⚠️ "至少 1 条跨阶段"只在**还有后续章节**时才提得出。
        // 若全书就在本阶段收束（hardTotal <= end），这条要求**永远无法满足**——
        // 照写会让模型被反复要求做不可能的事、且调用方空转重问。故条件化。
        if (hardTotal > end) {
            sb.append("4. **至少 1 条的 payoffChapter 要大于 ").append(end)
                    .append("**——即这条线要跨到后续阶段才收。这是硬要求：全部在本阶段内收，")
                    .append("等于又回到「埋下去立刻兑现」，读者来不及惦记；\n");
        } else {
            sb.append("4. 全书在本阶段收束，**所有线都必须在第 ").append(end)
                    .append(" 章前收完**，不得留悬而未决的长线；\n");
        }
        sb.append("5. payoffChapter 不得超过全书硬性完结上限第 ").append(hardTotal).append(" 章；\n")
                .append("6. 短线（跨度 1-3 章）允许存在，但**不得全部都是短线**，总条数 3-8 条；\n")
                .append("7. intent 必须服从上方【时序锚】的真实事实：不得要求主角完成本书设定之外的动作、")
                .append("表达媒介或知识外化；已有设定明确允许的认知超前、特殊训练不得被年龄常识抹平。")
                .append("展示类排期按剧情需要安排，不设条数配额。\n")
                .append("8. 不要输出 Markdown，不要输出解释文字。\n");
        sb.append("\n请严格按照以下 JSON 格式输出（**只输出这一个字段**）：\n")
                .append("{\"foreshadowSchedule\":[{\"intent\":\"这条线要达成什么\",\"plantChapter\":")
                .append(start).append(",\"payoffChapter\":").append(end + 1).append("}]}");
        return sb.toString();
    }

    /**
     * 解析排期表补采输出；不可用返回 null（调用方告警，不让缺失静默通过）。
     *
     * 逐条机械校验：章号齐全、{@code plant} 落在阶段区间内、{@code payoff > plant}、
     * {@code payoff <= hardTotal}。任一条不合格即整表退回（半张表比没有更危险：
     * 打标会因章号错位而大面积漏配）。
     *
     * ⚠️ **"至少 1 条跨阶段"不在这里判定**——那是"补采质量"问题而非"格式"问题，
     * 由调用方决定是重问一次还是告警放行（见 {@code BuildStageBlueprintNode}）。
     */
    public ForeshadowSchedulePatch parseForeshadowSchedulePatch(String raw, StageBlueprintEntity blueprint,
                                                               int hardTotal) {
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        int start = blueprint == null || blueprint.getStartChapter() == null ? 1 : blueprint.getStartChapter();
        int end = blueprint == null || blueprint.getEndChapter() == null ? start : blueprint.getEndChapter();
        try {
            ForeshadowSchedulePatch patch = JsonParseFallback.parse(raw, text -> {
                try {
                    return BLUEPRINT_MAPPER.readValue(text, ForeshadowSchedulePatch.class);
                } catch (Exception e) {
                    throw new IllegalArgumentException(e);
                }
            });
            if (patch == null || patch.foreshadowSchedule() == null || patch.foreshadowSchedule().isEmpty()) {
                return null;
            }
            int stageNo = blueprint == null || blueprint.getStageNo() == null || blueprint.getStageNo() <= 0
                    ? 1 : blueprint.getStageNo();
            int seq = 0;
            List<ForeshadowScheduleEntity.ScheduleItem> valid = new ArrayList<>();
            for (ForeshadowScheduleEntity.ScheduleItem item : patch.foreshadowSchedule()) {
                if (item == null || StringUtils.isBlank(item.getIntent())
                        || item.getPlantChapter() == null || item.getPayoffChapter() == null) {
                    log.warn("伏笔排期补采：条目缺字段，整表退回");
                    return null;
                }
                if (item.getPlantChapter() < start || item.getPlantChapter() > end) {
                    log.warn("伏笔排期补采：plantChapter {} 不在阶段区间 {}-{}，整表退回",
                            item.getPlantChapter(), start, end);
                    return null;
                }
                if (item.getPayoffChapter() <= item.getPlantChapter()) {
                    log.warn("伏笔排期补采：payoffChapter {} 未大于 plantChapter {}，整表退回",
                            item.getPayoffChapter(), item.getPlantChapter());
                    return null;
                }
                if (item.getPayoffChapter() > hardTotal) {
                    log.warn("伏笔排期补采：payoffChapter {} 超出全书上限 {}，整表退回",
                            item.getPayoffChapter(), hardTotal);
                    return null;
                }
                item.setScheduleId("S" + stageNo + "-" + (++seq));
                item.setSpan(item.getPayoffChapter() - item.getPlantChapter());
                item.setStatus(ForeshadowScheduleEntity.STATUS_PLANNED);
                valid.add(item);
            }
            return new ForeshadowSchedulePatch(valid);
        } catch (Exception e) {
            log.warn("伏笔排期补采输出解析失败：{}", e.getMessage());
            return null;
        }
    }

    /**
     * 排期表**链式结转 + 去重**（P2b）。
     *
     * 新版补采的条目与上一版结转的活线条目会撞车（模型看不见上一版的全貌），
     * 故按 **intent 归一文本去重，保留结转版**——结转条目带着 {@code status} 履历
     * （已 PLANTED 的线不该被打回 PLANNED，否则打标会重来一遍）。
     */
    public List<ForeshadowScheduleEntity.ScheduleItem> mergeScheduleItems(
            List<ForeshadowScheduleEntity.ScheduleItem> carried,
            List<ForeshadowScheduleEntity.ScheduleItem> fresh) {
        List<ForeshadowScheduleEntity.ScheduleItem> merged = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ForeshadowScheduleEntity.ScheduleItem item : union(carried, fresh)) {
            String key = normalizeIntent(item.getIntent());
            if (key.isEmpty() || !seen.add(key)) {
                continue;
            }
            merged.add(item);
        }
        return merged;
    }

    private static List<ForeshadowScheduleEntity.ScheduleItem> union(
            List<ForeshadowScheduleEntity.ScheduleItem> carried,
            List<ForeshadowScheduleEntity.ScheduleItem> fresh) {
        List<ForeshadowScheduleEntity.ScheduleItem> all = new ArrayList<>();
        if (carried != null) {
            all.addAll(carried);
        }
        if (fresh != null) {
            all.addAll(fresh);
        }
        return all;
    }

    private static String normalizeIntent(String intent) {
        return intent == null ? "" : intent.replaceAll("[\\s\u3000“”\"「」『』，。、,.]", "");
    }

    /**
     * 解析章级主线推进补采输出；不可用返回 null——调用方据此告警，不让缺失静默通过。
     *
     * 校验口径：条目非空、且章号**连续覆盖排期窗**才认。
     * 部分覆盖（如只给了前 3 章的条目）按不可用处理——半张表比没有更危险：
     * 校验会因"缺章"不断驳回，而模型每次补采都只给前几条。
     */
    public MainLinePatch parseMainLinePatch(String raw, StageBlueprintEntity blueprint) {
        int start = blueprint == null || blueprint.getStartChapter() == null ? 1 : blueprint.getStartChapter();
        return parseMainLinePatch(raw, start, mainLineWindowEnd(blueprint));
    }

    public MainLinePatch parseMainLinePatch(String raw, int start, int end) {
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        try {
            MainLinePatch patch = JsonParseFallback.parse(raw, text -> {
                try {
                    return BLUEPRINT_MAPPER.readValue(text, MainLinePatch.class);
                } catch (Exception e) {
                    throw new IllegalArgumentException(e);
                }
            });
            if (patch == null || patch.mainLineByChapter() == null || patch.mainLineByChapter().isEmpty()) {
                return null;
            }
            List<StageBlueprintEntity.MainLineBeat> beats = patch.mainLineByChapter().stream()
                    .filter(b -> b != null && b.getChapterNo() != null && StringUtils.isNotBlank(b.getAdvance()))
                    .sorted(Comparator.comparingInt(StageBlueprintEntity.MainLineBeat::getChapterNo))
                    .toList();
            if (beats.size() != Math.max(1, end - start + 1)) {
                log.warn("章级主线推进补采条目数不符：期望 {} 条（第 {}-{} 章），实际 {} 条",
                        Math.max(1, end - start + 1), start, end, beats.size());
                return null;
            }
            for (int i = 0; i < beats.size(); i++) {
                if (beats.get(i).getChapterNo() != start + i) {
                    log.warn("章级主线推进补采章号不连续：第 {} 条为第 {} 章，期望第 {} 章",
                            i + 1, beats.get(i).getChapterNo(), start + i);
                    return null;
                }
            }
            return new MainLinePatch(beats);
        } catch (Exception e) {
            log.warn("章级主线推进补采输出解析失败：{}", e.getMessage());
            return null;
        }
    }

    /**
     * 触发判断：无蓝图，或最新蓝图的覆盖区间未及下一章（跨过阶段边界即生成新版）
     */
    public boolean needsGeneration(List<StageBlueprintEntity> blueprints, int nextChapterNo) {
        return stageAt(blueprints, nextChapterNo) == null;
    }

    public StageBlueprintEntity latestOf(List<StageBlueprintEntity> blueprints) {
        if (blueprints == null || blueprints.isEmpty()) {
            return null;
        }
        return blueprints.get(blueprints.size() - 1);
    }

    /**
     * 计算下一版蓝图的窗口：
     * ① 真正从第 1 章起步才使用固定首窗；老故事没有蓝图时从下一未写章开始。
     * ② 有前版时接续其终点，但不跨回已经写完的章段。
     */
    public StageWindow nextWindow(StageBlueprintEntity previous, int nextChapterNo) {
        if (previous == null) {
            return nextChapterNo == 1 ? StageWindow.fixed(1, 1) : StageWindow.adaptive(1, nextChapterNo);
        }
        int prevEnd = previous.getEndChapter() != null ? previous.getEndChapter() : nextChapterNo - 1;
        int stageNo = previous.getStageNo() == null ? 1 : previous.getStageNo() + 1;
        return StageWindow.adaptive(stageNo, Math.max(nextChapterNo, prevEnd + 1));
    }

    /**
     * 蓝图窗口：fixed 表示窗长由默认值写死；adaptive 表示终点由模型按弧线自定（30-80 章钳制）
     */
    public record StageWindow(int stageNo, int startChapter, boolean adaptive) {

        public static StageWindow fixed(int stageNo, int startChapter) {
            return new StageWindow(stageNo, startChapter, false);
        }

        public static StageWindow adaptive(int stageNo, int startChapter) {
            return new StageWindow(stageNo, startChapter, true);
        }
    }

    /**
     * 批次计划分段：一段 = 一批连续章节 + 归属的阶段蓝图（可为 null，无蓝图模式）
     */
    public record StageSegment(int startChapter, int endChapter, StageBlueprintEntity blueprint) {
    }

    /**
     * 批次分段严格裁剪到实际批次范围；缺口用上一版作软参考，不提前透出未来蓝图。
     * 无任何蓝图时返回整批单段（blueprint=null，走无蓝图模式）
     */
    public List<StageSegment> segmentBatch(List<StageBlueprintEntity> blueprints, int batchStart, int batchEnd) {
        if (batchEnd < batchStart) {
            return List.of();
        }
        List<StageSegment> segments = new ArrayList<>();
        int cursor = batchStart;
        while (cursor <= batchEnd) {
            StageBlueprintEntity covering = stageAt(blueprints, cursor);
            int end = covering == null ? (int) Math.min(batchEnd, nextStageStart(blueprints, cursor) - 1)
                    : Math.min(batchEnd, covering.getEndChapter());
            segments.add(new StageSegment(cursor, end,
                    covering == null ? stageBefore(blueprints, cursor) : covering));
            if (end == batchEnd) {
                break;
            }
            cursor = end + 1;
        }
        return segments;
    }

    public StageBlueprintEntity stageAt(List<StageBlueprintEntity> blueprints, int chapterNo) {
        if (blueprints != null) {
            for (StageBlueprintEntity stage : blueprints) {
                if (stage != null && stage.getStartChapter() != null && stage.getEndChapter() != null
                        && stage.getStartChapter() <= chapterNo && chapterNo <= stage.getEndChapter()) {
                    return stage;
                }
            }
        }
        return null;
    }

    /** 缺口仅允许以上一版作软参考，不能提前使用尚未开始的蓝图。 */
    public StageBlueprintEntity stageBefore(List<StageBlueprintEntity> blueprints, int chapterNo) {
        StageBlueprintEntity previous = null;
        if (blueprints != null) {
            for (StageBlueprintEntity stage : blueprints) {
                if (stage != null && stage.getEndChapter() != null && stage.getEndChapter() < chapterNo
                        && (previous == null || stage.getEndChapter() > previous.getEndChapter())) {
                    previous = stage;
                }
            }
        }
        return previous;
    }

    private long nextStageStart(List<StageBlueprintEntity> blueprints, int chapterNo) {
        long next = (long) Integer.MAX_VALUE + 1;
        if (blueprints != null) {
            for (StageBlueprintEntity stage : blueprints) {
                if (stage != null && stage.getStartChapter() != null && stage.getEndChapter() != null
                        && stage.getStartChapter() <= stage.getEndChapter() && stage.getStartChapter() > chapterNo) {
                    next = Math.min(next, stage.getStartChapter());
                }
            }
        }
        return next;
    }

    /** 批次不参与窗口预算。作者段、实际归属卷及全书上限优先于标准窗长。 */
    public record StageScope(StageWindow window, EndBounds bounds, Integer hardTotal,
                             OutlineSegmentParser.Outline outline, VolumeBlueprintEntity volume,
                             VolumeBlueprintEntity.ArcPlan arc) {
    }

    public record EndBounds(int min, int max) {
        int clamp(Integer proposed) {
            return proposed == null ? min : Math.max(min, Math.min(max, proposed));
        }
    }

    public StageScope stageScope(StageWindow window, Integer hardTotal,
                                 OutlineSegmentParser.Outline outline, VolumeBlueprintEntity volume) {
        int start = window.startChapter();
        if (!covers(volume, start)) {
            volume = null;
        }
        int ceiling = Math.min(bookEnd(hardTotal), outlineVolumeEnd(outline, start));
        if (volume != null) {
            ceiling = Math.min(ceiling, volume.getEndChapter());
        }
        OutlineSegmentParser.OutlineSegment segment = outline.segmentFor(start);
        if (segment != null) {
            ceiling = Math.min(ceiling, segment.endChapter());
        } else {
            for (var later : outline.segments()) {
                if (later.startChapter() > start) {
                    ceiling = Math.min(ceiling, later.startChapter() - 1);
                }
            }
        }
        // 卷弧是预计预算，只有完整且恰好铺满本卷时才有可信的章号映射。
        // 有明确作者段时优先跟随作者边界，不用模型估算再切碎该段。
        ArcWindow arc = arcAt(volume, start);
        if (arc != null && segment == null) {
            ceiling = Math.min(ceiling, arc.endChapter());
        }
        int maxEnd = Math.min(ceiling, addLength(start, window.adaptive() ? MAX_STAGE_LENGTH : STAGE_LENGTH));
        int minEnd = window.adaptive() ? Math.min(maxEnd, addLength(start, MIN_STAGE_LENGTH)) : maxEnd;
        if (arc != null && maxEnd > arc.endChapter()) {
            arc = null; // 作者段优先时，不能给跨弧的阶段硬绑起点的模型弧号。
        }
        return new StageScope(window, new EndBounds(minEnd, maxEnd), hardTotal, outline, volume,
                arc == null ? null : arc.plan());
    }

    private record ArcWindow(VolumeBlueprintEntity.ArcPlan plan, int endChapter) {}

    private ArcWindow arcAt(VolumeBlueprintEntity volume, int start) {
        if (volume == null || volume.getArcPlan() == null || volume.getArcPlan().isEmpty()) {
            return null;
        }
        long cursor = volume.getStartChapter();
        ArcWindow result = null;
        Integer previousNo = null;
        for (var arc : volume.getArcPlan()) {
            if (arc == null || arc.getArcNo() == null || arc.getArcNo() <= 0 || arc.getEstimatedChapters() == null
                    || arc.getEstimatedChapters() <= 0 || (previousNo != null && arc.getArcNo() <= previousNo)) {
                return null;
            }
            long end = cursor + arc.getEstimatedChapters() - 1;
            if (end > volume.getEndChapter()) {
                return null;
            }
            if (cursor <= start && start <= end) {
                result = new ArcWindow(arc, (int) end);
            }
            previousNo = arc.getArcNo();
            cursor = end + 1;
        }
        return cursor == (long) volume.getEndChapter() + 1 ? result : null;
    }

    private static int bookEnd(Integer hardTotal) {
        return hardTotal != null && hardTotal > 0 ? hardTotal : Integer.MAX_VALUE;
    }

    private static int addLength(int start, int length) {
        return (int) Math.min((long) start + length - 1, Integer.MAX_VALUE);
    }

    private static int outlineVolumeEnd(OutlineSegmentParser.Outline outline, int chapterNo) {
        var authorVolume = outline.volumeFor(chapterNo);
        if (authorVolume != null) {
            return authorVolume.endChapter();
        }
        int ceiling = Integer.MAX_VALUE;
        for (var later : outline.volumes()) {
            if (later.startChapter() > chapterNo) {
                ceiling = Math.min(ceiling, later.startChapter() - 1);
            }
        }
        return ceiling;
    }

    /**
     * 组装蓝图生成 prompt（无硬性完结上限）：委托 hardTotal=null
     */
    public String buildGenerationPrompt(StoryContextEntity storyContext,
                                        StageBlueprintEntity previous,
                                        List<ChapterSummaryEntity> summaries,
                                        List<String> foreshadowLines,
                                        StageWindow window,
                                        int batchEnd) {
        return buildGenerationPrompt(storyContext, previous, summaries, foreshadowLines, window, batchEnd, null);
    }

    /**
     * 组装蓝图生成 prompt：输入四件套 + 反配额约束 + 结转审计要求。
     * 旧签名保留 batchEnd 参数，但续写批末不再限制阶段终点。
     * hardTotal 为全书硬性完结上限（null=未强制）：非空时把上限注入完结契约，并在
     * ① 距上限 ≤ CONVERGENCE_LEAD 时进入收官收敛（不再开新线、逐步清空终局节点）；
     * ② 本阶段窗口直达上限时强制收官卷（finalVolumeDeclared=true + EPILOGUE + 终局节点全部完成）。
     */
    public String buildGenerationPrompt(StoryContextEntity storyContext,
                                        StageBlueprintEntity previous,
                                        List<ChapterSummaryEntity> summaries,
                                        List<String> foreshadowLines,
                                        StageWindow window,
                                        int batchEnd,
                                        Integer hardTotal) {
        // 无当前卷调用：退化两段式（存量故事/卷生成失败），不注入卷方向锚
        return buildGenerationPrompt(storyContext, previous, summaries, foreshadowLines,
                window, batchEnd, hardTotal, null);
    }

    /**
     * 组装弧（阶段蓝图）生成 prompt（八参：携带当前卷）。在【上一版阶段蓝图】前插入【所属卷方向锚】：
     * 卷是全书长期锚，弧在其窗口内行使阶段蓝图职责——把卷主旨/承转合/卷内弧清单注入，锚定本弧的全局位置；
     * prompt 末尾同时给出弧归属的 JSON 字段（volumeNo/volumeTitle/arcNo/arcGoal）供模型回填卷内序号。
     */
    public String buildGenerationPrompt(StoryContextEntity storyContext,
                                        StageBlueprintEntity previous,
                                        List<ChapterSummaryEntity> summaries,
                                        List<String> foreshadowLines,
                                        StageWindow window,
                                        int batchEnd,
                                        Integer hardTotal,
                                        VolumeBlueprintEntity volume) {
        var outline = OutlineSegmentParser.parse(storyContext == null ? null : storyContext.getChapterGoal());
        return buildGenerationPrompt(storyContext, previous, summaries, foreshadowLines,
                stageScope(window, hardTotal, outline, volume), null);
    }

    public String buildGenerationPrompt(StoryContextEntity storyContext, StageBlueprintEntity previous,
                                        List<ChapterSummaryEntity> summaries, List<String> foreshadowLines,
                                        StageScope scope, StoryVO.StoryFeatures features) {
        StageWindow window = scope.window();
        Integer hardTotal = scope.hardTotal();
        VolumeBlueprintEntity volume = scope.volume();
        int minEnd = scope.bounds().min();
        int maxEnd = scope.bounds().max();
        int exampleEnd = scope.bounds().clamp(addLength(window.startChapter(), 45));
        StringBuilder sb = new StringBuilder();
        sb.append("你是一名资深小说主编，负责为长篇连载制定阶段蓝图（滚动大纲），保证长线剧情不偏离主线。\n\n");
        sb.append(NarrativeProgressionPolicy.guidance());
        appendCoreAdvantageDiscipline(sb, features);
        String usedPatterns = UsedPatternPolicy.render(summaries, window.startChapter(), UsedPatternPolicy.PLAN_LOOKBACK);
        if (StringUtils.isNotBlank(usedPatterns)) {
            sb.append(usedPatterns).append("\n");
        }

        sb.append("【故事大纲】\n").append(nullToBlank(storyContext == null ? null : storyContext.getOutline())).append("\n");
        sb.append("\n【主人公】\n").append(nullToBlank(storyContext == null ? null : storyContext.getProtagonist())).append("\n");

        // 时序锚：把主角当前年龄摆进蓝图决策视野。蓝图是"里程碑/悬念档位/退出条件"的
        // 源头——若蓝图自己就产出"婴儿完成数论验证"这类超龄里程碑，下游计划层无论怎样都会照抄。
        // 无年龄事实时不渲染（不编造）；新书首段还没有摘要，用设定兜底锚顶上（否则首个蓝图零年龄约束）。
        String timeAnchor = ConsistencyIndexService.renderTimeAnchor(summaries);
        if (StringUtils.isBlank(timeAnchor) && storyContext != null) {
            timeAnchor = ConsistencyIndexService.renderSettingsAgeAnchorIfNoSummaries(summaries,
                    storyContext.getWorldSetting(), storyContext.getProtagonist(), storyContext.getOutline());
        }
        if (StringUtils.isNotBlank(timeAnchor)) {
            sb.append("\n").append(timeAnchor).append("\n");
        }

        if (volume != null) {
            sb.append("\n【所属卷方向锚】（本弧所在的卷——全书长期锚，本弧必须在其框架内推进）\n");
            sb.append("当前所在第 ").append(volume.getVolumeNo()).append(" 卷《")
                    .append(nullToBlank(volume.getTitle())).append("》（第 ")
                    .append(volume.getStartChapter()).append("-")
                    .append(volume.getEndChapter()).append(" 章）。\n");
            sb.append("卷主旨：").append(nullToBlank(volume.getThemeShift())).append("\n");
            if (volume.getBeats() != null && !volume.getBeats().isEmpty()) {
                sb.append("卷承转合：").append(String.join("；", volume.getBeats())).append("\n");
            }
            if (volume.getSeeds() != null && !volume.getSeeds().isEmpty()) {
                sb.append("卷级伏笔（滚向卷尾回收）：").append(String.join("；", volume.getSeeds())).append("\n");
            }
            if (volume.getArcPlan() != null && !volume.getArcPlan().isEmpty()) {
                sb.append("卷内弧清单（含弧预算，规划阶段窗口时对齐）：");
                for (VolumeBlueprintEntity.ArcPlan arc : volume.getArcPlan()) {
                    if (arc != null && StringUtils.isNotBlank(arc.getOneLineGoal())) {
                        sb.append("【弧").append(arc.getArcNo()).append("】").append(arc.getOneLineGoal());
                        if (arc.getEstimatedChapters() != null) {
                            sb.append("（预计 ").append(arc.getEstimatedChapters()).append(" 章）");
                        }
                        if (StringUtils.isNotBlank(arc.getTurningPoint())) {
                            sb.append("〔转折：").append(arc.getTurningPoint()).append("〕");
                        }
                        sb.append("；");
                    }
                }
                sb.append("\n");
            }
            if (scope.arc() != null) {
                sb.append("阶段起点所在的卷内弧：第 ").append(scope.arc().getArcNo()).append(" 弧，")
                        .append(nullToBlank(scope.arc().getOneLineGoal())).append("。\n");
            }
            if (isFinalVolume(volume, hardTotal)) {
                sb.append("本弧位于全书末卷：较卷级粗收敛更细地清空终局——本弧内不得再开辟新的远期主线/势力/设定，")
                        .append("终局节点的推进应按弧内窗口逐步收窄，为到硬性完结上限自然收束留足窗口；严禁拖戏或注水。\n");
            }
        }

        // 进度对齐块：本阶段窗口覆盖的大纲段与里程碑——蓝图任务必须服务大纲路标。
        // 此前 chapterGoal（作者的分章预算）从不进蓝图 prompt，规划层在 4 岁旧城街区上写"9 岁华杯赛"路标而无人对表。
        // chapterGoal 无结构（散文大纲/解析失败）时豁免——与体检的进度对齐指标同源同容错。
        // 大纲重锚：正文实际时间与大纲预算不一致时，按正文锚点整体平移，
        // 学校线里程碑锚在年龄上，硬追日历等于永远执行"未到期"的路标）——大纲段的时间预算按正文
        // 实际锚点**整体平移**后作为本阶段执行时间线：学校线里程碑保留顺序随实际时间滑动；
        // 设定中锚定具体年代的真实历史事件不随平移（它们锚定真实年份，正文迟早会走到）。同一次生成内所有段
        // 共用同一个平移量（从段首所在段计算），段间距不得被压乱。
        OutlineSegmentParser.Outline outline = scope.outline();
        OutlineSegmentParser.OutlineSegment segment = outline.segmentFor(window.startChapter());
        if (segment != null && maxEnd >= window.startChapter()) {
            Integer anchorYear = StoryPacing.latestAnchorYear(summaries);
            Integer anchorAge = StoryPacing.latestAnchorAge(summaries);
            Integer shiftYears = StoryPacing.calendarShiftYears(segment, anchorYear);
            Integer shiftAges = segment.ageStart() != null && anchorAge != null ? segment.ageStart() - anchorAge : null;
            StoryPacing.SlidBudget slid = StoryPacing.slideSegment(segment, shiftYears, shiftAges);
            sb.append("\n【进度对齐·大纲路标】第 ").append(segment.startChapter()).append("-")
                    .append(segment.endChapter()).append(" 章：").append(segment.milestone()).append("\n");
            if (StringUtils.isNotBlank(segment.timeLabel())) {
                sb.append("原大纲时间：").append(segment.timeLabel()).append("\n");
            }
            if (shiftYears != null && shiftYears > 0) {
                sb.append("时间账重锚：正文实际在 ").append(anchorYear).append(" 年")
                        .append(anchorAge == null ? "" : "/" + anchorAge + " 岁")
                        .append("，成长类里程碑按实际时间整体平移 ").append(shiftYears)
                        .append(" 年，固定历史事件仍按客观年份。\n");
            }
            if (slid.yearStart() != null || slid.ageStart() != null) {
                sb.append("段级重锚预算：")
                        .append(slid.yearStart() == null ? "" : slid.yearStart()
                                + (slid.yearEnd() == null || slid.yearEnd().equals(slid.yearStart())
                                ? "" : "-" + slid.yearEnd()) + "年")
                        .append(slid.ageStart() == null ? "" : " " + slid.ageStart()
                                + (slid.ageEnd() == null || slid.ageEnd().equals(slid.ageStart())
                                ? "" : "-" + slid.ageEnd()) + "岁")
                        .append("；本弧仅按有效窗推进，不提前兑现段末或借用下一段预算。\n");
            }
            sb.append("【任务配比·硬约束】本阶段 tasks 必须将核心主线与成长里程碑")
                    .append("合理排进窗口内对应章——核心推进线（主线/成长）每段 ≥2/5、暗线不超过半数；")
                    .append("当前窗口内确实排不完的里程碑可顺延至后续段，但顺序不得乱、不得跳过。\n");
        }

        sb.append("\n【上一版阶段蓝图】\n");
        if (previous == null) {
            sb.append("（无——这是第一版阶段蓝图）\n");
        } else {
            sb.append("阶段目标：").append(nullToBlank(previous.getStageGoal())).append("\n");
            if (previous.getTasks() != null) {
                for (String task : previous.getTasks()) {
                    sb.append("- ").append(task).append("\n");
                }
            }
            // 结转清单原样作为输入，模型才能逐条处置上一版未完成事项，不能凭摘要重猜。
            if (previous.getCarriedTasks() != null && !previous.getCarriedTasks().isEmpty()) {
                sb.append("\n【上一版结转任务】（第 3 条要求逐条处置：完成/进行中/放弃，严禁静默丢弃）\n");
                for (StageBlueprintEntity.CarriedTaskEntity task : previous.getCarriedTasks()) {
                    if (task == null || StringUtils.isBlank(task.getContent())) {
                        continue;
                    }
                    sb.append("- [").append(StringUtils.defaultIfBlank(task.getStatus(), "进行中")).append("] ")
                            .append(task.getContent().trim());
                    if (StringUtils.isNotBlank(task.getNote())) {
                        sb.append("（").append(task.getNote().trim()).append("）");
                    }
                    sb.append("\n");
                }
            }
            if (previous.getExitResults() != null && !previous.getExitResults().isEmpty()) {
                sb.append("\n【上一阶段退出条件核验】（机械核验结果，未达成项必须结转）\n");
                for (StageBlueprintEntity.ExitConditionResult result : previous.getExitResults()) {
                    if (Boolean.TRUE.equals(result.getMet())) {
                        sb.append("- 已达成：").append(nullToBlank(result.getCondition()))
                                .append("（证据：第").append(result.getChapterNo()).append("章「")
                                .append(nullToBlank(result.getEvidence())).append("」）\n");
                    } else {
                        sb.append("- 未达成：").append(nullToBlank(result.getCondition()))
                                .append("（缺口：").append(nullToBlank(result.getNote())).append("）\n");
                    }
                }
            }
            if (StringUtils.isNotBlank(previous.getStageReport())) {
                sb.append("\n【上一阶段节奏报告】（机械统计，供本阶段规划校准）\n")
                        .append(previous.getStageReport()).append("\n");
            }
        }

        sb.append("\n【近章剧情摘要】（截至当前进度的实际情况）\n");
        List<ChapterSummaryEntity> recent = recentSummaries(summaries);
        if (recent.isEmpty()) {
            sb.append("（尚无章节摘要——本蓝图完全依据故事大纲制定）\n");
        } else {
            for (ChapterSummaryEntity summary : recent) {
                sb.append("- 第").append(summary.getChapterNo()).append("章《").append(nullToBlank(summary.getTitle()))
                        .append("》：").append(nullToBlank(summary.getSummary())).append("\n");
            }
        }

        sb.append("\n【当前待回收伏笔】\n");
        if (foreshadowLines == null || foreshadowLines.isEmpty()) {
            sb.append("（暂无）\n");
        } else {
            for (String line : foreshadowLines) {
                sb.append("- ").append(line).append("\n");
            }
        }

        sb.append("\n【篇幅与完结契约】\n");
        if (previous == null) {
            sb.append("这是首版蓝图。请根据故事大纲给出 estimatedTotalChapters（预计总章数），它只是估算，不是硬性完结章号。\n");
        } else {
            sb.append("预计总章数：").append(previous.getEstimatedTotalChapters() == null ? "未设定" : previous.getEstimatedTotalChapters())
                    .append("；当前阶段：").append(StringUtils.defaultString(previous.getStoryPhase(), "NORMAL"))
                    .append("；已声明收官卷：").append(Boolean.TRUE.equals(previous.getFinalVolumeDeclared()) ? "是" : "否").append("\n");
            if (previous.getRemainingFinaleBeats() != null && !previous.getRemainingFinaleBeats().isEmpty()) {
                sb.append("尚未完成的终局节点：").append(String.join("、", previous.getRemainingFinaleBeats())).append("\n");
            }
        }
        sb.append("预计总章数必须给出合理整数；同时给出 estimatedRemainingChaptersMin/Max。只有所有终局节点完成后才允许 remainingFinaleBeats 为空，禁止仅因达到预计章数就完结。\n");

        if (hardTotal != null && hardTotal > 0) {
            sb.append("全书硬性完结上限：第 ").append(hardTotal).append(" 章。任何阶段的 endChapter 与章节规划都不得超出该章；")
                    .append("剧情必须在此上限前自然收束，禁止为逼近上限而开新的远期主线、新增主要反派或长期支线。\n");
        }
        {
            // 直达上限（本窗口终点被机械收束到硬上限）才算全书最后一阶段；收敛以距上限剩余预算判断
            boolean reachingCap = hardTotal != null && hardTotal > 0 && minEnd == hardTotal;
            boolean converging = hardTotal != null && hardTotal > 0
                    && hardTotal - window.startChapter() <= CONVERGENCE_LEAD;
            if (reachingCap) {
                sb.append("本阶段将直达完结上限第 ").append(hardTotal).append(" 章，是全书最后一个阶段：finalVolumeDeclared 必须为 true，")
                        .append("storyPhase 必须为 EPILOGUE，remainingFinaleBeats 必须安排在本阶段内全部完成并清空；")
                        .append("不得再新增任何终局节点、新角色或新设定。\n");
            } else if (converging) {
                sb.append("距硬性完结上限第 ").append(hardTotal).append(" 章已不足 ").append(CONVERGENCE_LEAD)
                        .append(" 章，本阶段起进入收官收敛：不再开启新的长距离主线/势力/设定，")
                        .append("冲突规模宜随剩余预算递减，remainingFinaleBeats 需逐步清空，为到限自然收束留出窗口，严禁拖戏或注水。\n");
            }
        }

        sb.append("\n【阶段窗口】\n");
        if (!window.adaptive()) {
            sb.append("本阶段窗口由系统默认值固定：第 ").append(window.startChapter())
                    .append("-").append(maxEnd)
                    .append(" 章（若遇作者段、卷末或全书上限，以实际硬边界为准）。\n");
        } else if (minEnd == maxEnd) {
            sb.append("本阶段起点为第 ").append(window.startChapter())
                    .append(" 章；受有效弧窗边界约束，endChapter 必须为 ").append(maxEnd).append("。\n");
        } else {
            sb.append("本阶段起点为第 ").append(window.startChapter()).append(" 章，终点请根据本阶段任务的自然弧线设定。")
                    .append("窗长约束 30-80 章，受有效弧窗边界约束：endChapter 必须落在 ")
                    .append(minEnd).append("~").append(maxEnd).append(" 之间。上一版遗留任务如仍在推进，窗口应为其预留空间。\n");
        }
        sb.append("续写批次长度不是阶段终点；不得因批次短就强行收束主线或回收待定伏笔。\n");

        sb.append("\n【任务】");
        if (window.adaptive()) {
            sb.append("为第 ").append(window.startChapter()).append(" 章起（第 ").append(window.stageNo())
                    .append(" 阶段）制定阶段蓝图，窗口终点按上方约束自行设定。\n");
        } else {
            sb.append("为第 ").append(window.startChapter()).append("-").append(maxEnd)
                    .append(" 章（第 ").append(window.stageNo()).append(" 阶段）制定阶段蓝图。\n");
        }
        sb.append("\n【要求】\n")
                .append("1. stageGoal：1-2 句，描述本阶段结束时故事应到达的状态，必须服务于故事大纲的方向。\n")
                .append("2. tasks：3-6 条里程碑，必须是**状态型目标**——每条都要能回答"
                        + "\"谁比之前多知道了什么 / 谁做了什么不可逆的决定 / 谁与谁的关系变了\"（如\"主角突破至筑基期\""
                        + "\"揭开古物来历的一半\"\"与某家关系转为敌对\"）。\n")
                .append("  · 严禁写成活动配额（如\"安排3场战斗\"\"回收5个伏笔\"）。\n")
                .append("  · ⚠️ **同样严禁写成\"完成某个动作/手续\"**：实测反例——"
                        + "\"完成寄信或归档手续\"\"将凭证按序收进文件夹\"。"
                        + "这类目标无法用场面承载，章节只能被写成流程说明（写手把每个动作拆开逐一描写，"
                        + "全章没有戏）；必须把动作**换成谁因此改变了什么**，"
                        + "例如\"双方就关键分歧达成新默契，原本的对立或隐瞒发生实质转变\"。\n")
                .append("  · 取词与题材相称：现实题材不要套用修炼类词（突破/修为/境界），"
                        + "改用认知与关系词（确认/摊牌/放手/默许/被说服/达成默契）。\n")
                .append("  · 自检：把一条 task 里的动作部分删掉后，若只剩下\"信寄出去了\"这类流程结果，"
                        + "那它是流程不是里程碑，必须重写成它造成的认知或关系变化。\n")
                .append("  · 2.1 ⚠️ **剧情线配比**：里程碑必须给核心主线与角色成长留出充足份额——")
                .append("暗线/支线探索每段**至多半数且不宜长期挤占主线**，避免整段连排暗线把主角自身主线推进挤出舞台。\n")
                .append("3. carriedTasks：对【上一版阶段蓝图】中每条未完成任务逐条结转——已完成标\"完成\"，")
                .append("部分推进标\"进行中\"并在 note 注明进展，决定不再推进标\"放弃\"并在 note 注明理由；")
                .append("严禁静默丢弃未完成任务。若无上一版蓝图则输出空数组。\n")
                .append("3.1 🚫 **冻结线红线**：若【上一版结转任务】中含\"静默期/冻结/禁止/不得推进\"字样的条目，")
                .append("该剧情线本阶段**只允许结转，不得安排任何新任务**——严禁把它写进 tasks、exitConditions、")
                .append("suspenseLadder 或 mainLineByChapter；正确做法是在 carriedTasks 里原样保持\"进行中\"，")
                .append("不得把\"静默限制\"误读为新塞碎片推进，避免凭空出现与已封存/已了结前情矛盾的新实物或新案情。\n")
                .append("4. 待回收伏笔可把相关条目编排进本阶段任务，但必须与剧情自然契合，严禁为清账强行回收。\n")
                .append("5. entryConstraints：只列已由设定或实写前情确认的入场事实，无则 []。计划、推测、转述和承诺不能证明已经履行。")
                .append("任务、退出条件和逐章排期也须核对隐含前提。缺乏依据的先决变化须先安排发生或保留未知。")
                .append("与旧蓝图冲突时以最新实写为准，已达成任务标完成，后续只安排后果或新变化。\n")
                .append("6. exitConditions：3-6 条可核对的达成谓词，必须可观察、可引用、有终止性——")
                .append("\"主角境界达到筑基\"可核对，\"主角变强\"不可核对；")
                .append("每条至少对应 stageGoal 或 tasks 中一项，阶段末章后将逐条机械核验，无法核验的写法一律不许出现。\n")
                .append("6.1 ⚠️ **一条条件只能指向一个可引用的场景**：核验时要求为每条给出**单章内的一段连续原文**作证据，")
                .append("所以下列写法一律禁止，必须拆成多条独立条件：\n")
                .append("  · 对比/并列两种要素：「A 与 B 的行为模式对比」「线下 X 与线上 Y」")
                .append("→ 拆成「A 如何表现」「B 如何表现」两条；\n")
                .append("  · 二选一：「出现 X 或 Y」「至少带出 X 或 Y 中的一项」")
                .append("→ 只写证据实际会落地的那个场景（二选一还额外要求你把场景收敛，否则核验时两边都对不上）；\n")
                .append("  · 跨章演化：「从 A 状态转变为 B 状态」→ 拆成「A 状态已成立」「B 状态已成立」两条。\n")
                .append("  ⇒ 自检标准：这条条件的证据，能否在**某一章**里找到一段连续原文？找不到就说明它该拆开。\n")
                .append("6.2 ⚠️ **条件只描述「叙事状态是否成立」，不得预设实现细节**。核验是拿摘要/正文去**匹配语义**，")
                .append("而你并不知道正文最终会怎么落笔；一旦把写法写死，同一叙事意图用别的写法实现就会被判未达成。")
                .append("下列写法一律禁止：\n")
                .append("  · **指定台词原文**：「说出『到此为止』」「台词中出现『XXXX』」")
                .append("→ 写「表达出终止追查的明确态度」——同义措辞（如\"到这儿为止\"）同样应判达成；\n")
                .append("  · **指定精确次数**：「连续三次」「至少两次」「反复不少于 N 回」")
                .append("→ 写「有过持续观察/多次关注的表现」；次数是执行细节，写死会把\"写了但次数不同\"判失败；\n")
                .append("  · **指定物件位置/载体**：「某容器内存放 X」「存放在抽屉最里层」「以某物覆盖」")
                .append("→ 写「X 已被妥善收存（位置不限）」，除非该位置本身就是剧情关键；\n")
                .append("  · **指定场景细枝**：「完成一次日常聚餐」「在某个具体时辰」")
                .append("→ 写该场景要承载的叙事作用（如\"新居生活秩序已建立\"），让正文自选承载方式；\n")
                .append("  · **指定说话人身份之外的措辞限定**：「由某位特定人物按固定句式说出」「用否定句式」→ 只保留\"由谁说出\"。\n")
                .append("  ⇒ 自检标准：把这条条件交给一个**没看过正文**的人，他能仅凭\"叙事状态\"判断达成与否吗？")
                .append("若他必须逐字比对台词、数字或位置才能判断，就说明写法写死了。\n")
                .append("7. 上一阶段未达成的退出条件由系统**原样注入**本阶段 exitConditions 并在阶段末重验一次；")
                .append("你无须在 carriedTasks 里重复登记，**严禁**把它们的原文或改写版再写进 exitConditions，")
                .append("也严禁改写其措辞或标为放弃（重验仍不达成的由系统自动出账）；")
                .append("但本阶段 tasks 必须包含使其达成的路径。\n")
                .append("8. storyPhase 只能填写 NORMAL/PREPARATION/ESCALATION/WAR/RESOLUTION/EPILOGUE；")
                .append("当故事仍在终局准备（集结、筹备防线、取证、达成关键突破）时不得填写 RESOLUTION 或 EPILOGUE。\n")
                .append("9. finalVolumeDeclared 只有在主要冲突已经进入收官卷时才可为 true；一旦上一版为 true，必须保持 true，不得回退。\n")
                .append("10. remainingFinaleBeats 列出尚未完成的关键对决/摊牌、核心真相揭晓、终局局势定型、善后与尾声等节点；")
                .append("节点未清空前不得声称全书完结，也不得新增主要反派或长期支线。\n")
                .append("11. ⚠️ coreSuspense / suspenseLadder——**主线推进的机械标尺**，必须认真给出：\n")
                .append("    - coreSuspense：一句话写明**本书的核心悬念**（全书围绕'什么未知'展开），跨阶段保持稳定；\n")
                .append("    - suspenseLadder：该悬念的**推进档位表**，3-6 档、有序，从'完全不知'排到'彻底摊牌'；\n")
                .append("    - 每档必须写成**可观察**的表述（谁知道了什么 / 谁做了什么决定 / 什么被公开），")
                .append("严禁写成内心感受、情绪波动或氛围；\n")
                .append("    - 档位会被逐章机械比对（章计划回填 suspenseBeat）：索引不得倒退；")
                .append("与蓝图逐字对表且去标签后非重复的 mainLineAdvance 可以承载同一粗档内的推进，")
                .append("缺少这种细推进时，仍保留连续 3 章同档的风险门禁；\n")
                .append("    - '产生怀疑又被自我否定圆回'且没有新事实/决定/关系变化，不算推进；")
                .append("但粗档未变不等于没有推进，不得为过闸而提前揭谜。\n")
                .append("    - 档位表保持 3-6 档，不要求档数等于阶段章数；粗档位之间的具体差异由 mainLineByChapter 表达，")
                .append("不得为凑一章一档而反复制造新问题或提前摊牌。相邻两档必须**语义可区分**，")
                .append("严禁把'形成默契/关系深化/局势升级'这类能装下整段的宽词当档位。\n")
                .append("12. ⚠️ 里程碑必须与人物阶段（年龄/生理/状态）相符（对照上方【时序锚】，如给出）：\n")
                .append("    - 先按【时序锚】估算本阶段结束时的故事时间与主角年龄；\n")
                .append("    - tasks / suspenseLadder / exitConditions 中不得出现本书设定之外的能力或媒介要求；")
                .append("已明确允许的认知超前、特殊训练和特殊生理设定按设定保留，不用年龄常识抹平；\n")
                .append("    - 他人从行动、物证或交流中得出结论需要足够证据，但不规定必须观察几次或依次经历固定步骤；\n")
                .append("    - 圣经章节带目标只表示剧情方向，不得据此让主角跨越尚未到达的生理阶段；\n")
                .append("    - tasks / mainLineByChapter 中的行动和表达须符合角色在对应章段已确立的能力、身份和处境；\n")
                .append("    - 本阶段若跨过成长节点（周岁、入园、入学等），必须在 tasks 中显式安排过渡，不得跳级设定。\n")
                .append("12.1 ⚠️ stageEndYear / stageEndAge（必填）：声明本阶段末的故事时间与主角年龄——")
                .append("**从上方【进度对齐·大纲路标】的重锚预算取值**（已按正文实际时间平移；")
                .append("设定中锚定具体年代的真实历史事件年份不随平移）。相邻两个阶段的 stageEnd 仍须**单调递增**且不重叠。")
                .append("13. 不要输出 Markdown，不要输出解释文字。\n");

        int mainLineEnd = Math.min(exampleEnd, addLength(window.startChapter(), MAINLINE_WINDOW));
        sb.append("\nmainLineByChapter 必填，与蓝图一次输出；覆盖实际 endChapter 内的前 ")
                .append(MAINLINE_WINDOW).append(" 章（较短阶段覆盖全部），不要等下一次补采。\n")
                .append(mainLineRequirements(window.startChapter(), mainLineEnd));
        sb.append("\n请严格按照以下 JSON 格式输出：\n")
                .append("{\"stageNo\":").append(window.stageNo())
                .append(",\"startChapter\":").append(window.startChapter())
                .append(",\"endChapter\":").append(exampleEnd)
                .append(",\"storyPhase\":").append(hardTotal != null && hardTotal > 0 && exampleEnd == hardTotal
                        ? "\"RESOLUTION\",\"finalVolumeDeclared\":true" : "\"PREPARATION\",\"finalVolumeDeclared\":false")
                .append(",\"estimatedTotalChapters\":158,\"estimatedRemainingChaptersMin\":120,\"estimatedRemainingChaptersMax\":135")
                .append(",\"remainingFinaleBeats\":[\"终局节点1\"],\"completedFinaleBeats\":[]")
                .append(",\"volumeNo\":").append(volume == null ? null : volume.getVolumeNo())
                .append(",\"volumeTitle\":").append(JSON.toJSONString(volume == null ? null : volume.getTitle()))
                .append(",\"arcNo\":").append(scope.arc() == null ? (volume == null ? null : 1) : scope.arc().getArcNo())
                .append(",\"arcGoal\":").append(JSON.toJSONString(scope.arc() == null
                        ? (volume == null ? null : "本弧一句话目标（对应卷内弧清单）") : scope.arc().getOneLineGoal()))
                .append(",\"stageGoal\":\"阶段目标\",\"tasks\":[\"里程碑1\"],")
                .append("\"coreSuspense\":\"本书核心悬念一句话\",")
                .append("\"suspenseLadder\":[\"档位1（完全不知）\",\"档位2（可观察的中间态）\",\"档位3（彻底摊牌）\"],")
                .append("\"entryConstraints\":[\"本阶段开始时应成立的局面1\"],")
                .append("\"exitConditions\":[\"可核对的达成谓词1\"],")
                .append("\"mainLineByChapter\":").append(mainLineExample(window.startChapter(), mainLineEnd)).append(",")
                .append("\"carriedTasks\":[{\"content\":\"上一版任务\",\"status\":\"完成\",\"note\":\"说明\"}]}");
        return sb.toString();
    }

    /**
     * 解析模型输出并规整（无硬性完结上限）：委托 hardTotal=null
     */
    public StageBlueprintEntity parse(String raw, StageBlueprintEntity previous, int nextChapterNo, int batchEnd) {
        return parse(raw, previous, nextChapterNo, batchEnd, null);
    }

    /** 批末参数仅保留调用兼容，不参与窗口钳制。 */
    public StageBlueprintEntity parse(String raw, StageBlueprintEntity previous, int nextChapterNo, int batchEnd,
                                      Integer hardTotal) {
        return parse(raw, previous, stageScope(nextWindow(previous, nextChapterNo), hardTotal,
                OutlineSegmentParser.Outline.EMPTY, null), null);
    }

    public StageBlueprintEntity parse(String raw, StageBlueprintEntity previous, StageScope scope,
                                      StoryVO.StoryFeatures features) {
        StageBlueprintEntity blueprint = normalize(
                JsonParseFallback.parse(raw, this::readBlueprint), previous, scope);
        for (String condition : absoluteAdvantageBans(blueprint, features)) {
            log.warn("阶段蓝图第{}阶段生成了疑似全程禁用核心优势的退出条件（仅告警，保留原条件）：{}",
                    blueprint.getStageNo(), condition);
        }
        return blueprint;
    }

    private static void appendCoreAdvantageDiscipline(StringBuilder prompt, StoryVO.StoryFeatures features) {
        if (features == null || !Boolean.TRUE.equals(features.getHasCheatMechanism())) {
            return;
        }
        String name = StoryCommandAssembler.mechanismIdentifier(features.getCheatMechanismName());
        prompt.append("\n【核心优势纪律】主角具备作者已明确的核心优势")
                .append(name == null ? "" : "（" + name + "）")
                .append("。可隐藏来源、以符合外在年龄和身份的方式行动；认知/信息差与当场破局不必公开机制。")
                .append("除非作者已明确封印、失效或限定使用情境，不要新增要求全阶段完全禁用该优势的退出条件；")
                .append("不要改写已存在的作者条件，也不要为体现优势而增加配额或提前揭示秘密。\n");
    }

    /** 只识别无条件、明确禁用优势的完整谓词；限场/隐藏来源/引用他人说法均不作判定。 */
    static List<String> absoluteAdvantageBans(StageBlueprintEntity blueprint, StoryVO.StoryFeatures features) {
        if (blueprint == null || blueprint.getExitConditions() == null
                || features == null || !Boolean.TRUE.equals(features.getHasCheatMechanism())) {
            return List.of();
        }
        String name = StoryCommandAssembler.mechanismIdentifier(features.getCheatMechanismName());
        String ability = "(?:未来信息|前世记忆|重生记忆|金手指|核心能力|核心优势|系统能力"
                + (name == null ? "" : "|" + java.util.regex.Pattern.quote(name)) + ")";
        String subject = "(?:(?:主角|主人公|本阶段|此阶段|整个阶段|本卷)\\s*){0,2}";
        String total = "(?:全程|完全|一律|绝对|永远|永久|始终|任何时候都)";
        String deny = "(?:不得|禁止|不许|不能)\\s*(?:依赖|借用|利用|使用|运用|凭借|动用|调用)\\s*";
        String any = "(?:任何|一切|所有)";
        var pattern = java.util.regex.Pattern.compile("^" + subject + "(?:" + total + "\\s*" + deny
                + "(?:" + any + ")?\\s*|" + deny + any + "\\s*)" + ability + "[。！!；;]?$" );
        return blueprint.getExitConditions().stream().filter(StringUtils::isNotBlank)
                .filter(condition -> pattern.matcher(condition.strip()).matches()).toList();
    }

    private StageBlueprintEntity readBlueprint(String raw) {
        try {
            return BLUEPRINT_MAPPER.readValue(raw, StageBlueprintEntity.class);
        } catch (Exception e) {
            // 抛非受检异常交给 JsonParseFallback 按"解析失败"语义降级（JsonRepair 后重解）
            throw new IllegalArgumentException(e);
        }
    }

    /**
     * 规整：首窗固定，后续自适应，均受有效窗约束；漏报终点时取区间下限。
     * 真实硬上限优先于模型的终局自评。
     */
    public StageBlueprintEntity normalize(StageBlueprintEntity blueprint, StageBlueprintEntity previous,
                                          int nextChapterNo, int batchEnd) {
        return normalize(blueprint, previous, nextChapterNo, batchEnd, null);
    }

    /**
     * 规整（携带硬性完结上限）：见四参重载；hardTotal 非空且终点直达上限时机械强制收官
     */
    public StageBlueprintEntity normalize(StageBlueprintEntity blueprint, StageBlueprintEntity previous,
                                          int nextChapterNo, int batchEnd, Integer hardTotal) {
        return normalize(blueprint, previous, stageScope(nextWindow(previous, nextChapterNo), hardTotal,
                OutlineSegmentParser.Outline.EMPTY, null));
    }

    private StageBlueprintEntity normalize(StageBlueprintEntity blueprint, StageBlueprintEntity previous,
                                           StageScope scope) {
        StageWindow window = scope.window();
        Integer hardTotal = scope.hardTotal();
        if (blueprint == null || scope.bounds().max() < window.startChapter()) {
            return null;
        }
        blueprint.setStageNo(window.stageNo());
        blueprint.setStartChapter(window.startChapter());
        blueprint.setStoryPhase(StringUtils.defaultIfBlank(blueprint.getStoryPhase(),
                previous == null ? "NORMAL" : StringUtils.defaultIfBlank(previous.getStoryPhase(), "NORMAL")));
        if (previous != null && phaseRank(blueprint.getStoryPhase()) < phaseRank(previous.getStoryPhase())) {
            blueprint.setStoryPhase(previous.getStoryPhase());
        }
        if (previous != null && Boolean.TRUE.equals(previous.getFinalVolumeDeclared())) {
            blueprint.setFinalVolumeDeclared(true);
        } else if (blueprint.getFinalVolumeDeclared() == null) {
            blueprint.setFinalVolumeDeclared(false);
        }
        if (blueprint.getEstimatedTotalChapters() == null && previous != null) {
            blueprint.setEstimatedTotalChapters(previous.getEstimatedTotalChapters());
        }
        if (blueprint.getEstimatedRemainingChaptersMin() == null && previous != null) {
            blueprint.setEstimatedRemainingChaptersMin(previous.getEstimatedRemainingChaptersMin());
        }
        if (blueprint.getEstimatedRemainingChaptersMax() == null && previous != null) {
            blueprint.setEstimatedRemainingChaptersMax(previous.getEstimatedRemainingChaptersMax());
        }
        if (blueprint.getEstimatedTotalChapters() != null && blueprint.getEstimatedTotalChapters() > 0) {
            int remaining = Math.max(0, blueprint.getEstimatedTotalChapters() - (window.startChapter() - 1));
            int fallbackMin = Math.max(0, (int) Math.floor(remaining * 0.85));
            int fallbackMax = (int) Math.ceil(remaining * 1.15);
            if (blueprint.getEstimatedRemainingChaptersMin() == null) {
                blueprint.setEstimatedRemainingChaptersMin(fallbackMin);
            }
            if (blueprint.getEstimatedRemainingChaptersMax() == null) {
                blueprint.setEstimatedRemainingChaptersMax(fallbackMax);
            }
            if (blueprint.getEstimatedRemainingChaptersMin() < 0) {
                blueprint.setEstimatedRemainingChaptersMin(0);
            }
            if (blueprint.getEstimatedRemainingChaptersMax() < blueprint.getEstimatedRemainingChaptersMin()) {
                blueprint.setEstimatedRemainingChaptersMax(blueprint.getEstimatedRemainingChaptersMin());
            }
        }
        if (blueprint.getRemainingFinaleBeats() == null && previous != null) {
            blueprint.setRemainingFinaleBeats(previous.getRemainingFinaleBeats());
        }
        if (blueprint.getCompletedFinaleBeats() == null && previous != null) {
            blueprint.setCompletedFinaleBeats(previous.getCompletedFinaleBeats());
        }
        blueprint.setRemainingFinaleBeats(capStrings(blueprint.getRemainingFinaleBeats(), MAX_FINALE_BEATS));
        blueprint.setCompletedFinaleBeats(capStrings(blueprint.getCompletedFinaleBeats(), MAX_FINALE_BEATS));
        blueprint.setEndChapter(scope.bounds().clamp(blueprint.getEndChapter()));
        VolumeBlueprintEntity volume = scope.volume();
        blueprint.setVolumeNo(volume == null ? null : volume.getVolumeNo());
        blueprint.setVolumeTitle(volume == null ? null : StringUtils.trimToNull(volume.getTitle()));
        if (scope.arc() != null) {
            blueprint.setArcNo(scope.arc().getArcNo());
            blueprint.setArcGoal(scope.arc().getOneLineGoal());
        }
        // 退出结果、报告只能由写完后的核验生成，不从模型蓝图接受。
        blueprint.setExitResults(null);
        blueprint.setStageReport(null);
        markFinalStageAtBookEnd(blueprint, hardTotal);
        blueprint.setStageGoal(StringUtils.trimToNull(blueprint.getStageGoal()));
        blueprint.setTasks(capStrings(blueprint.getTasks(), MAX_TASKS));
        blueprint.setEntryConstraints(capStrings(blueprint.getEntryConstraints(), MAX_ENTRY_CONSTRAINTS));
        blueprint.setExitConditions(capStrings(blueprint.getExitConditions(), MAX_EXIT_CONDITIONS));
        blueprint.setCarriedTasks(capCarriedTasks(blueprint.getCarriedTasks(), MAX_CARRIED_TASKS));
        return blueprint;
    }

    /** 新生成或未写完的复用阶段到达真正硬上限时均须收官。 */
    public void markFinalStageAtBookEnd(StageBlueprintEntity stage, Integer hardTotal) {
        if (hardTotal != null && hardTotal > 0 && hardTotal.equals(stage.getEndChapter())) {
            stage.setFinalVolumeDeclared(true);
            if (phaseRank(stage.getStoryPhase()) < phaseRank("RESOLUTION")) {
                stage.setStoryPhase("RESOLUTION");
            }
        }
    }

    /**
     * 卷窗口：起点以未写章为下限，并承接上一卷。作者明确卷段优先，否则使用标准卷窗。
     */
    public record VolumeWindow(int volumeNo, int startChapter) {
    }

    /**
     * 卷触发判断：无卷，或最新卷的覆盖区间未及下一章（跨过卷边界即生成新卷）
     */
    public boolean needsVolumeGeneration(List<VolumeBlueprintEntity> volumes, int nextChapterNo) {
        return volumeAt(volumes, nextChapterNo) == null;
    }

    public VolumeBlueprintEntity latestVolumeOf(List<VolumeBlueprintEntity> volumes) {
        if (volumes == null || volumes.isEmpty()) {
            return null;
        }
        return volumes.get(volumes.size() - 1);
    }

    /** 章号所属卷。未被实际范围覆盖时不外推，避免把上一卷或下一卷的方向错交给缺口。 */
    public VolumeBlueprintEntity volumeAt(List<VolumeBlueprintEntity> volumes, int chapterNo) {
        VolumeBlueprintEntity found = null;
        if (volumes != null) {
            for (VolumeBlueprintEntity volume : volumes) {
                if (covers(volume, chapterNo) && (found == null || volume.getStartChapter() > found.getStartChapter())) {
                    found = volume;
                }
            }
        }
        return found;
    }

    private static boolean covers(VolumeBlueprintEntity volume, int chapterNo) {
        return volume != null && volume.getStartChapter() != null && volume.getEndChapter() != null
                && volume.getStartChapter() <= chapterNo && chapterNo <= volume.getEndChapter();
    }

    /**
     * 是否全书末卷：卷的覆盖区间越到硬性完结上限（endChapter 达到/越过 hardTotal），
     * 或已无硬上限但该卷覆盖当前进度且其终点不低于 hardTotal 兜底。用于给弧注入"末卷细收敛"框架
     */
    public boolean isFinalVolume(VolumeBlueprintEntity volume, Integer hardTotal) {
        if (volume == null || volume.getEndChapter() == null) {
            return false;
        }
        if (hardTotal != null && hardTotal > 0) {
            return volume.getEndChapter() >= hardTotal;
        }
        return false;
    }

    /**
     * 下一卷起点：无卷则连载起点，有卷则上一卷终点 + 1（卷与卷连续覆盖，不留缺口）
     */
    public int nextVolumeStart(List<VolumeBlueprintEntity> volumes, int nextChapterNo) {
        VolumeBlueprintEntity latest = latestVolumeOf(volumes);
        if (latest == null || latest.getEndChapter() == null) {
            return nextChapterNo;
        }
        return latest.getEndChapter() + 1;
    }

    public record VolumeScope(VolumeWindow window, EndBounds bounds, Integer hardTotal,
                              OutlineSegmentParser.OutlineVolumeSkeleton authorVolume,
                              List<OutlineSegmentParser.OutlineSegment> segments) {
    }

    public VolumeScope volumeScope(VolumeWindow window, Integer hardTotal, OutlineSegmentParser.Outline outline) {
        int start = window.startChapter();
        var authorVolume = outline.volumeFor(start);
        int maxEnd = Math.min(bookEnd(hardTotal), outlineVolumeEnd(outline, start));
        if (authorVolume == null) {
            maxEnd = Math.min(maxEnd, addLength(start, MAX_VOLUME_LENGTH));
        }
        int minEnd = authorVolume == null ? Math.min(maxEnd, addLength(start, MIN_VOLUME_LENGTH)) : maxEnd;
        int end = maxEnd;
        var segments = outline.segments().stream()
                .filter(seg -> seg.endChapter() >= start && seg.startChapter() <= end)
                .filter(seg -> authorVolume == null || seg.volumeNo() == 0 || seg.volumeNo() == authorVolume.volumeNo())
                .sorted(Comparator.comparingInt(OutlineSegmentParser.OutlineSegment::startChapter)).toList();
        return new VolumeScope(window, new EndBounds(minEnd, maxEnd), hardTotal, authorVolume, segments);
    }

    public VolumeScope nextVolumeScope(VolumeBlueprintEntity previous, int nextChapterNo, Integer hardTotal,
                                       OutlineSegmentParser.Outline outline) {
        int start = previous == null || previous.getEndChapter() == null ? nextChapterNo
                : Math.max(nextChapterNo, previous.getEndChapter() + 1);
        int priorNo = previous == null || previous.getVolumeNo() == null ? 0 : previous.getVolumeNo();
        var authorVolume = outline.volumeFor(start);
        int volumeNo = authorVolume != null && authorVolume.volumeNo() > priorNo ? authorVolume.volumeNo() : priorNo + 1;
        return volumeScope(new VolumeWindow(volumeNo, start), hardTotal, outline);
    }

    /**
     * 修复旧的宽卷预算：只缩短未写尾部、不改历史起点/卷号。
     * 缩短后不连贯的未开写预案不再复用，由真实覆盖链按需生成。
     */
    public List<VolumeBlueprintEntity> reconcileVolumes(List<VolumeBlueprintEntity> stored, int writtenThrough,
                                                        Integer hardTotal, OutlineSegmentParser.Outline outline) {
        List<VolumeBlueprintEntity> volumes = new ArrayList<>();
        int coveredThrough = writtenThrough;
        if (stored == null) {
            return volumes;
        }
        for (VolumeBlueprintEntity volume : stored) {
            if (volume == null || volume.getStartChapter() == null || volume.getEndChapter() == null) {
                continue;
            }
            int start = volume.getStartChapter();
            int end = volume.getEndChapter();
            if (end < start || (start > writtenThrough && start != (long) coveredThrough + 1)) {
                continue;
            }
            int limit = Math.min(bookEnd(hardTotal), outlineVolumeEnd(outline, start));
            int bounded = endWithHistory(end, limit, writtenThrough);
            if (bounded < start) {
                continue;
            }
            if (bounded < end) {
                log.info("卷蓝图第{}卷更新未写预算：终点 {} → {}（已写至 {}）", volume.getVolumeNo(), end, bounded, writtenThrough);
                volume.setEndChapter(bounded);
                volume.setVolumeExitResults(null);
            }
            volumes.add(volume);
            coveredThrough = Math.max(coveredThrough, bounded);
        }
        return volumes;
    }

    public static int endWithHistory(int originalEnd, int effectiveLimit, int writtenThrough) {
        return Math.min(originalEnd, Math.max(effectiveLimit, writtenThrough));
    }

    /**
     * 组装卷蓝图生成 prompt：原始大纲 + 上一卷 + 近章摘要，锚定一层剧情移动（承转合）。
     * hardTotal 非空时钳制本卷终点到上限，并声明"本卷为全书末卷"的收敛排布要求
     */
    public String buildVolumePrompt(StoryContextEntity storyContext,
                                    VolumeBlueprintEntity previous,
                                    List<ChapterSummaryEntity> summaries,
                                    VolumeWindow window,
                                    Integer hardTotal) {
        var outline = OutlineSegmentParser.parse(storyContext == null ? null : storyContext.getChapterGoal());
        return buildVolumePrompt(storyContext, previous, summaries, volumeScope(window, hardTotal, outline));
    }

    public String buildVolumePrompt(StoryContextEntity storyContext, VolumeBlueprintEntity previous,
                                    List<ChapterSummaryEntity> summaries, VolumeScope scope) {
        VolumeWindow window = scope.window();
        Integer hardTotal = scope.hardTotal();
        EndBounds bounds = scope.bounds();
        StringBuilder sb = new StringBuilder();
        sb.append("你是一名资深小说总编，负责为长篇连载制定\"卷\"蓝图（全书长期锚）：一卷 = 一次剧情移动（承转合），由若干弧组成。\n\n");
        sb.append(NarrativeProgressionPolicy.guidance());

        sb.append("【故事大纲】\n").append(nullToBlank(storyContext == null ? null : storyContext.getOutline())).append("\n");
        sb.append("\n【主人公】\n").append(nullToBlank(storyContext == null ? null : storyContext.getProtagonist())).append("\n");

        sb.append("\n【上一卷】\n");
        if (previous == null) {
            sb.append("（无——这是第一卷）\n");
        } else {
            sb.append("上一卷终点：第").append(previous.getEndChapter()).append("章\n");
            sb.append("卷主旨：").append(nullToBlank(previous.getThemeShift())).append("\n");
            if (previous.getBeats() != null) {
                for (String beat : previous.getBeats()) {
                    sb.append("- ").append(beat).append("\n");
                }
            }
        }

        sb.append("\n【近章剧情摘要】（截至当前进度的实际推进）\n");
        List<ChapterSummaryEntity> recent = recentSummaries(summaries);
        if (recent.isEmpty()) {
            sb.append("（尚无章节摘要——本卷完全依据故事大纲制定）\n");
        } else {
            for (ChapterSummaryEntity summary : recent) {
                sb.append("- 第").append(summary.getChapterNo()).append("章《").append(nullToBlank(summary.getTitle()))
                        .append("》：").append(nullToBlank(summary.getSummary())).append("\n");
            }
        }

        sb.append("\n【篇幅契约】\n");
        sb.append("请给出本卷的预计总章数（endChapter - startChapter + 1 的合理整数），")
                .append("并保持与全书长期推进节奏一致——不得为凑体量注水，也不得让卷体量过小而把剧情移动切碎。\n");
        if (hardTotal != null && hardTotal > 0) {
            sb.append("全书硬性完结上限：第 ").append(hardTotal).append(" 章。本卷 endChapter 不得超出该章。\n");
            if (bounds.min() == hardTotal) {
                sb.append("本卷即全书末卷：themeShift 必须指向最终状态转变，beats 按终局收敛，")
                        .append("卷内弧必须全部安排终局推进，禁止为凑体量新增长期主线或新势力。\n");
            }
        }
        if (scope.authorVolume() != null) {
            sb.append("\n【卷预算钳制·硬约束】作者大纲第 ").append(scope.authorVolume().volumeNo())
                    .append(" 卷《").append(scope.authorVolume().title()).append("》，有效章区间固定为第 ")
                    .append(window.startChapter()).append("-").append(bounds.max()).append(" 章。\n");
        }
        if (!scope.segments().isEmpty()) {
            sb.append("\n【卷内弧线预算】弧线按下列大纲段的顺序与章数分配推进；部分覆盖时不提前兑现段末。\n");
            for (var segment : scope.segments()) {
                int from = Math.max(window.startChapter(), segment.startChapter());
                int to = Math.min(bounds.max(), segment.endChapter());
                sb.append("- 第 ").append(from).append("-").append(to).append(" 章（").append(to - from + 1).append(" 章）");
                if (StringUtils.isNotBlank(segment.timeLabel())) {
                    sb.append("【原段时间：").append(segment.timeLabel()).append("】");
                }
                sb.append("：").append(segment.milestone()).append("\n");
            }
        }

        sb.append("\n【任务】为第 ").append(window.startChapter()).append(" 章起（第 ")
                .append(window.volumeNo()).append(" 卷）制定一卷长期锚定蓝图，本卷起点为第 ")
                .append(window.startChapter()).append(" 章，列出一段独立且完整的剧情移动。\n");

        sb.append("\n【要求】\n")
                .append("1. themeShift：1-2 句，描述本卷结束时主角/世界应到达的状态转变，必须服务故事大纲方向。\n")
                .append("2. beats：2-4 步\"承转合\"节拍，每步一句，标识本卷内部的剧情推进骨架。\n")
                .append("3. arcPlan：按有效卷长给出至多 8 条卷内弧，每条 {arcNo, oneLineGoal, estimatedChapters, turningPoint}。")
                .append("estimatedChapters 为预计章数，各弧之和应约等于本卷章数；有作者段预算时优先对齐，可将过长段分成几弧。")
                .append("turningPoint 用一句话写该弧的转折点（可空）。\n")
                .append("4. volumeExitConditions：3-6 条可核对的达成谓词（可观察、有终止性），卷末机械核验。\n")
                .append("5. seeds：卷级长线伏笔种子，供后续各弧埋设、卷尾统一回收。\n")
                .append("6. endChapter ").append(bounds.min() == bounds.max()
                        ? "固定为 " + bounds.max() : "按剧情移动自然收束，须落在 " + bounds.min() + "~" + bounds.max())
                .append("；不得超出完结上限或作者卷边界。\n")
                .append("7. 不要输出 Markdown，不要输出解释文字。\n");

        int exampleEnd = bounds.clamp(addLength(window.startChapter(), 480));
        int exampleArcChapters = Math.max(1, Math.min(12, exampleEnd - window.startChapter() + 1));
        sb.append("\n请严格按照以下 JSON 格式输出：\n")
                .append("{\"volumeNo\":").append(window.volumeNo())
                .append(",\"startChapter\":").append(window.startChapter())
                .append(",\"endChapter\":").append(exampleEnd)
                .append(",\"title\":\"卷名\",\"themeShift\":\"本卷结束时的状态转变\",")
                .append("\"beats\":[\"承：...\",\"转：...\"],")
                .append("\"arcPlan\":[{\"arcNo\":1,\"oneLineGoal\":\"本弧一句话目标\",\"estimatedChapters\":")
                .append(exampleArcChapters).append(",\"turningPoint\":\"该弧转折点\"}],")
                .append("\"volumeExitConditions\":[\"可核对的达成谓词1\"],")
                .append("\"seeds\":[\"卷级长线伏笔种子1\"]}");
        return sb.toString();
    }

    /**
     * 解析模型输出并规整卷蓝图；两轮降级全败返回 null（卷是增强件，调用方 fail-soft 继续）
     */
    public VolumeBlueprintEntity parseVolume(String raw, VolumeBlueprintEntity previous,
                                             int nextChapterNo, int batchEnd, Integer hardTotal) {
        return parseVolume(raw, nextVolumeScope(previous, nextChapterNo, hardTotal, OutlineSegmentParser.Outline.EMPTY));
    }

    public VolumeBlueprintEntity parseVolume(String raw, VolumeScope scope) {
        return normalizeVolume(JsonParseFallback.parse(raw, this::readVolume), scope);
    }

    private VolumeBlueprintEntity readVolume(String raw) {
        try {
            return BLUEPRINT_MAPPER.readValue(raw, VolumeBlueprintEntity.class);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    /**
     * 规整卷蓝图：起止、编号遵循统一有效卷窗，列表封顶去空。批次末章不收缩长期蓝图。
     */
    public VolumeBlueprintEntity normalizeVolume(VolumeBlueprintEntity volume, VolumeBlueprintEntity previous,
                                                 int nextChapterNo, int batchEnd, Integer hardTotal) {
        return normalizeVolume(volume, nextVolumeScope(previous, nextChapterNo, hardTotal, OutlineSegmentParser.Outline.EMPTY));
    }

    private VolumeBlueprintEntity normalizeVolume(VolumeBlueprintEntity volume, VolumeScope scope) {
        VolumeWindow window = scope.window();
        if (volume == null || scope.bounds().max() < window.startChapter()) {
            return null;
        }
        volume.setVolumeNo(window.volumeNo());
        volume.setStartChapter(window.startChapter());
        volume.setEndChapter(scope.bounds().clamp(volume.getEndChapter()));
        volume.setVolumeExitResults(null);
        String authorTitle = scope.authorVolume() == null ? null : scope.authorVolume().title();
        volume.setTitle(StringUtils.defaultIfBlank(authorTitle, StringUtils.trimToNull(volume.getTitle())));
        volume.setThemeShift(StringUtils.trimToNull(volume.getThemeShift()));
        volume.setBeats(capStrings(volume.getBeats(), MAX_VOLUME_BEATS));
        volume.setArcPlan(capArcPlan(volume.getArcPlan(), MAX_VOLUME_ARC_PLAN));
        volume.setVolumeExitConditions(capStrings(volume.getVolumeExitConditions(), MAX_VOLUME_EXIT_CONDITIONS));
        volume.setSeeds(capStrings(volume.getSeeds(), MAX_VOLUME_SEEDS));
        return volume;
    }

    private List<VolumeBlueprintEntity.ArcPlan> capArcPlan(List<VolumeBlueprintEntity.ArcPlan> plans, int limit) {
        if (plans == null) {
            return List.of();
        }
        List<VolumeBlueprintEntity.ArcPlan> capped = new ArrayList<>();
        for (VolumeBlueprintEntity.ArcPlan plan : plans) {
            if (capped.size() >= limit) {
                break;
            }
            if (plan == null || StringUtils.isBlank(plan.getOneLineGoal())) {
                continue;
            }
            capped.add(VolumeBlueprintEntity.ArcPlan.builder()
                    .arcNo(plan.getArcNo() == null ? capped.size() + 1 : plan.getArcNo())
                    .oneLineGoal(plan.getOneLineGoal().trim())
                    .estimatedChapters(plan.getEstimatedChapters() == null ? null
                            : Math.max(1, Math.min(80, plan.getEstimatedChapters())))
                    .turningPoint(StringUtils.trimToNull(plan.getTurningPoint()))
                    .build());
        }
        return capped;
    }

    private List<ChapterSummaryEntity> recentSummaries(List<ChapterSummaryEntity> summaries) {
        if (summaries == null || summaries.isEmpty()) {
            return List.of();
        }
        List<ChapterSummaryEntity> ordered = new ArrayList<>(summaries);
        ordered.sort(Comparator.comparing(ChapterSummaryEntity::getChapterNo));
        int from = Math.max(0, ordered.size() - BLUEPRINT_SUMMARY_COUNT);
        return ordered.subList(from, ordered.size());
    }

    private List<String> capStrings(List<String> values, int limit) {
        if (values == null) {
            return List.of();
        }
        List<String> capped = new ArrayList<>();
        for (String value : values) {
            if (capped.size() >= limit) {
                break;
            }
            if (StringUtils.isNotBlank(value)) {
                capped.add(value.trim());
            }
        }
        return capped;
    }

    private List<StageBlueprintEntity.CarriedTaskEntity> capCarriedTasks(List<StageBlueprintEntity.CarriedTaskEntity> carried, int limit) {
        if (carried == null) {
            return List.of();
        }
        List<StageBlueprintEntity.CarriedTaskEntity> capped = new ArrayList<>();
        for (StageBlueprintEntity.CarriedTaskEntity task : carried) {
            if (capped.size() >= limit) {
                break;
            }
            if (task == null || StringUtils.isBlank(task.getContent())) {
                continue;
            }
            String status = StringUtils.defaultIfBlank(task.getStatus(), "进行中");
            capped.add(new StageBlueprintEntity.CarriedTaskEntity(task.getContent().trim(), status.trim(),
                    StringUtils.trimToNull(task.getNote())));
        }
        return capped;
    }

    private int phaseRank(String phase) {
        if (phase == null) return 0;
        return switch (phase.toUpperCase()) {
            case "PREPARATION" -> 1;
            case "ESCALATION" -> 2;
            case "WAR" -> 3;
            case "RESOLUTION" -> 4;
            case "EPILOGUE" -> 5;
            default -> 0;
        };
    }

    private String nullToBlank(String value) {
        return value == null ? "" : value;
    }

}
