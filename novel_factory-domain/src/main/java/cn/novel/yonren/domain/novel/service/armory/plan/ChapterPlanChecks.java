package cn.novel.yonren.domain.novel.service.armory.plan;

import cn.novel.yonren.domain.novel.model.aggregate.ChapterPlanAggregate;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowSpanPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.PlotStagnationPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.SuspenseLadderPolicy;
import cn.novel.yonren.domain.novel.service.armory.quality.NarrativeProgressionPolicy;
import cn.novel.yonren.domain.novel.model.valobj.plan.FactReference;
import com.fasterxml.jackson.annotation.JsonCreator;
import cn.novel.yonren.types.enums.ResponseCode;
import cn.novel.yonren.types.exception.AppException;
import cn.novel.yonren.types.utils.JsonParseFallback;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.converter.BeanOutputConverter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


public final class ChapterPlanChecks {

    private ChapterPlanChecks() {
    }

    private static final Pattern ADMINISTRATIVE_HOOK = Pattern.compile(
            "^(?:(?:约好|约定|商定|决定|打算|准备|说好)\\s*)?(?:"
                    + "(?:等|到)?(?:明天|明早|明日|明晚|次日|翌日|今晚|今夜|改天|回头)(?:一早|早上|晚上)?"
                    + "(?:再|先|去|才|就|要|得)*"
                    + "(?:问|打听|核实|核对|点清|清点|盘点|确认|看情况|看看|说|议|办|处理|回去|休息|睡下|碰面|商量)[^。！？!?；;\\r\\n]*"
                    + "|(?:众人|两人|大家|二人)?(?:便|就|都)?(?:各自)?(?:(?:回|进)(?:屋|房|家))?(?:睡下|歇下|歇息|休息|睡觉))$");
    private static final Pattern HOOK_TENSION = Pattern.compile(
            "却|但|偏偏|谁知|突然|忽然|意外|没想到|风险|最后|期限|截止|否则|不然|一旦|"
                    + "再也|来不及|代价|赌注|暴露|变故|失踪|生死|失败|威胁|证据|异常|暗示|不安|退路");

    /** 只提醒纯日程落点：含风险、情绪暗涌或新变量时宁可漏报，不否定安静收尾。 */
    static List<Integer> administrativeHooks(List<ChapterPlanItemEntity> chapters) {
        if (chapters == null) return List.of();
        return chapters.stream().filter(java.util.Objects::nonNull)
                .filter(item -> item.getChapterNo() != null && item.getChapterType() != null)
                .filter(item -> "normal".equals(item.getChapterType().getCode()) || "climax".equals(item.getChapterType().getCode()))
                .filter(item -> {
                    String hook = StringUtils.stripToEmpty(item.getEndingHook()).replaceFirst("[。!！；;\\s]+$", "");
                    return hook.length() <= 48 && !HOOK_TENSION.matcher(hook).find() && ADMINISTRATIVE_HOOK.matcher(hook).matches();
                })
                .map(ChapterPlanItemEntity::getChapterNo).toList();
    }

    static String administrativeHookFeedback(List<Integer> chapters) {
        return chapters.isEmpty() ? "" : "\n\n【章末落点纠偏】第 " + String.join("、", chapters.stream().map(String::valueOf).toList())
                + " 章的 endingHook 只有普通日程或散场。保留原场景因果；让结尾出现实质决定、新变量、"
                + "关系转折或可感知的余波，不靠推迟到明天制造悬念。\n";
    }

    /** 只改本次生成的计划文本；历史摘要仍按原文参与校验。 */
    static void canonicalizeSuspenseBeats(List<ChapterPlanItemEntity> chapters, List<String> ladder) {
        if (chapters == null || !SuspenseLadderPolicy.usable(ladder)) return;
        for (ChapterPlanItemEntity item : chapters) {
            if (item == null) continue;
            String canonical = SuspenseLadderPolicy.canonicalBeat(item.getSuspenseBeat(), ladder);
            if (canonical != null) item.setSuspenseBeat(canonical);
        }
    }

    /**
     * 计划输出宽松解析器：Jackson 默认严格模式会拒绝字符串内未转义的控制字符（如真实换行），
     * 模型长文本输出偶发该问题；枚举按小写 code 大小写不敏感匹配，未知值由调用方归一化。
     * 规划执行器的降级链与 ParseChapterPlanNode 的纵深兜底共用这一个入口。
     *
     * 必须关闭未知字段即失败：模型常在同一 JSON 里顺手多输出 notes/tips 之类的键，
     * 严格模式会让整份计划解析失败（四级文本修复救不了语义错误），本批直接终止；
     * 未知枚举读成 null 而不是抛异常，才能让 ParseChapterPlanNode 的
     * “未知 chapterType 归一化为 NORMAL” 兜底真正执行。同时模型常把可选单对象字段
     * （如 causality.terms）顺手写成空数组 []，开启 ACCEPT_EMPTY_ARRAY_AS_NULL_OBJECT
     * 按 null 容错，避免整段规划白白重跑。与 ChapterSummaryService /
     * ChapterReviseService 的转换器保持同一口径
     */
    private static final BeanOutputConverter<ChapterPlanAggregate> CHAPTER_PLAN_CONVERTER =
            new BeanOutputConverter<>(ChapterPlanAggregate.class,
                    com.fasterxml.jackson.databind.json.JsonMapper.builder()
                            .enable(com.fasterxml.jackson.core.json.JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
                            .enable(com.fasterxml.jackson.databind.MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
                            .disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                            .enable(com.fasterxml.jackson.databind.DeserializationFeature.READ_UNKNOWN_ENUM_VALUES_AS_NULL)
                            .enable(com.fasterxml.jackson.databind.DeserializationFeature.ACCEPT_EMPTY_ARRAY_AS_NULL_OBJECT)
                            .addMixIn(FactReference.class, FactReferenceTextMixin.class)
                            .build());

    // 只在模型输出入口放宽字符串，避免 Fastjson2 将委派标注误用为存档对象的构造器。
    private abstract static class FactReferenceTextMixin {
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public static FactReference fromText(String text) {
            return null;
        }
    }

    public static ChapterPlanAggregate parseLenient(String raw) {
        return JsonParseFallback.parse(raw, CHAPTER_PLAN_CONVERTER::convert);
    }

    /** 根据 v2 场景刷新旧版调用方需要的章级字段。 */
    public static void projectScenePlans(ChapterPlanAggregate aggregate) {
        if (aggregate.getChapters() != null) {
            aggregate.getChapters().forEach(ScenePlanPolicy::normalize);
        }
    }

    /**
     * 续写编号校正防线：offset>0 且首章编号为 1（批内编号惯性）时，
     * 全量 +offset 平移为全局编号；模型已输出全局编号则不动。
     */
    public static void normalizeChapterNumbers(ChapterPlanAggregate aggregate, int offset) {
        if (aggregate == null || aggregate.getChapters() == null || aggregate.getChapters().isEmpty() || offset <= 0) {
            return;
        }
        ChapterPlanItemEntity first = aggregate.getChapters().get(0);
        if (first == null || first.getChapterNo() == null || first.getChapterNo() != 1) {
            return;
        }
        for (ChapterPlanItemEntity item : aggregate.getChapters()) {
            if (item != null && item.getChapterNo() != null) {
                item.setChapterNo(item.getChapterNo() + offset);
            }
        }
    }

    /**
     * 段级结构校验：段章数、起始章号连续性、必填字段、编号唯一。
     * 失败信息区分原因（章数/字段/编号），避免"这个参数不能为空"式模糊报错掩盖真实故障
     */
    public static void validateSegmentStructure(List<ChapterPlanItemEntity> chapters,
                                                int expectedChapterCount, int expectedStart) {
        if (chapters == null) {
            throw new AppException(ResponseCode.NULL_EXCEPTION.getCode(),
                    "章节计划输出为空（预期 " + expectedChapterCount + " 章，自第 " + expectedStart + " 章起）");
        }
        if (chapters.size() != expectedChapterCount) {
            throw new AppException(ResponseCode.NULL_EXCEPTION.getCode(),
                    "章节计划章数不符：预期 " + expectedChapterCount + " 章（第 " + expectedStart + "-"
                            + (expectedStart + expectedChapterCount - 1) + " 章），实际 " + chapters.size() + " 章");
        }

        Set<Integer> chapterNoSet = new HashSet<>();
        for (int i = 0; i < chapters.size(); i++) {
            ChapterPlanItemEntity item = chapters.get(i);
            if (item == null) {
                throw new AppException(ResponseCode.NULL_EXCEPTION.getCode(),
                        "章节计划第 " + (expectedStart + i) + " 章（位置 " + (i + 1) + "）为空对象");
            }
            if (item.getChapterNo() == null || item.getChapterNo() != expectedStart + i) {
                throw new AppException(ResponseCode.NULL_EXCEPTION.getCode(),
                        "章节计划编号不连续：第 " + (i + 1) + " 章应编号 " + (expectedStart + i)
                                + "，实际编号 " + item.getChapterNo());
            }
            String missing = missingFields(item);
            if (missing != null) {
                throw new AppException(ResponseCode.NULL_EXCEPTION.getCode(),
                        "章节计划第 " + item.getChapterNo() + " 章字段缺失：" + missing);
            }
            if (!chapterNoSet.add(item.getChapterNo())) {
                throw new AppException(ResponseCode.PARAM_REPETITION.getCode(),
                        "章节计划编号重复：" + item.getChapterNo());
            }
        }
    }

    static List<PlotStagnationPolicy.Finding> validatePlotStagnation(List<ChapterPlanItemEntity> chapters,
                                                                     List<ChapterSummaryEntity> history) {
        return PlotStagnationPolicy.checkStagnation(history, chapters);
    }

    /** 仅供规划重试；正文使用每章单独的简短建议。 */
    static String plotStagnationFeedback(List<PlotStagnationPolicy.Finding> findings) {
        if (findings.isEmpty()) {
            return "";
        }
        StringBuilder feedback = new StringBuilder("\n\n【微观事务停滞·规划纠偏】");
        findings.stream().limit(3).forEach(finding -> feedback.append("\n- ").append(finding.description()));
        return feedback.append("\n仅修正重复的筹备、查问或等待：承接已写事实，优先在开场或首个相关场景写出这项事务的可见结果、")
                .append("实质变化或转入新的冲突。不得只替换措辞、换地点或跳日期；不得擅自提前揭谜。其余合规安排保留，输出完整计划。")
                .toString();
    }

    /** 旧入口没有蓝图证据，保留原有门禁，不能仅因 mainLineAdvance 非空就放行。 */
    public static String validateSuspenseAdvance(List<ChapterPlanItemEntity> chapters, List<String> ladder) {
        return validateSuspenseAdvance(chapters, ladder, Set.of());
    }

    /**
     * 细推进豁免入口：蓝图逐章精确对表，且去标签后内容非空、非重复，才允许复用粗档。
     * 跨段只接入紧邻本段的最多两章摘要，避免重审久远历史或跨越摘要缺口。
     * 摘要未存 mainLineAdvance：仅在摘要含蓝图推进正文时接入历史；证据缺失不虚构跨段停滞，段内仍保留旧门禁。
     */
    public static String validateSuspenseAdvance(List<ChapterPlanItemEntity> chapters,
                                                StageBlueprintEntity blueprint,
                                                List<ChapterSummaryEntity> executedSummaries) {
        if (chapters == null || chapters.isEmpty()) {
            return null;
        }
        List<String> ladder = blueprint == null ? null : blueprint.getSuspenseLadder();
        List<StageBlueprintEntity.MainLineBeat> planned = blueprint == null ? null : blueprint.getMainLineByChapter();
        Map<Integer, String> expected = expectedAdvances(planned);
        List<ChapterPlanItemEntity> observations = new ArrayList<>();
        Integer start = chapters.get(0) == null ? null : chapters.get(0).getChapterNo();
        if (start != null && executedSummaries != null) {
            Map<Integer, ChapterSummaryEntity> history = new HashMap<>();
            for (ChapterSummaryEntity summary : executedSummaries) {
                if (summary != null && summary.getChapterNo() != null && summary.getChapterNo() < start) {
                    history.put(summary.getChapterNo(), summary);
                }
            }
            for (int no = start - 1; no >= Math.max(1, start - SuspenseLadderPolicy.HOLD_LIMIT + 1); no--) {
                ChapterSummaryEntity summary = history.get(no);
                // 历史正文不可重规划。老摘要带正文附注或无法唯一定位时不拿它当连续档位证据。
                if (summary == null || (SuspenseLadderPolicy.usable(ladder)
                        && SuspenseLadderPolicy.resolveIndex(summary.getSuspenseBeat(), ladder) < 0)) {
                    break;
                }
                String want = expected.get(no);
                String expectedFact = want == null ? "" : want.replaceFirst("^【[^】]+】", "");
                if (expectedFact.isEmpty() || !normalizeAdvance(summary.getSummary()).contains(expectedFact)) {
                    break;
                }
                observations.add(0, ChapterPlanItemEntity.builder()
                        .chapterNo(no).suspenseBeat(summary.getSuspenseBeat()).mainLineAdvance(want)
                        .chapterType("transition".equalsIgnoreCase(summary.getChapterType())
                                ? cn.novel.yonren.types.enums.ChapterType.TRANSITION : null)
                        .build());
            }
        }
        observations.addAll(chapters);
        Set<String> issues = new LinkedHashSet<>();
        Set<Integer> currentNos = new HashSet<>();
        for (ChapterPlanItemEntity chapter : chapters) {
            if (chapter != null) {
                currentNos.add(chapter.getChapterNo());
            }
        }
        Set<Integer> verified = new HashSet<>();
        Map<String, Integer> seen = new HashMap<>();
        Set<String> repeated = new HashSet<>();
        for (ChapterPlanItemEntity item : observations) {
            if (item == null || item.getChapterNo() == null) {
                continue;
            }
            String got = normalizeAdvance(item.getMainLineAdvance());
            String fingerprint = fineAdvanceFingerprint(got, ladder);
            if (fingerprint.isEmpty()) {
                if (!got.isEmpty() && currentNos.contains(item.getChapterNo())) {
                    issues.add("第 " + item.getChapterNo() + " 章的 mainLineAdvance 去标签和粗档原文后没有细推进内容");
                }
                continue;
            }
            Integer previous = seen.putIfAbsent(fingerprint, item.getChapterNo());
            if (previous != null) {
                repeated.add(fingerprint);
                verified.remove(previous);
                if (currentNos.contains(item.getChapterNo())) {
                    issues.add("第 " + previous + "–" + item.getChapterNo()
                            + " 章的 mainLineAdvance 去标签和粗档原文后重复，不能用冒牌细推进豁免同档门禁");
                }
            }
            if (!repeated.contains(fingerprint) && got.equals(expected.get(item.getChapterNo()))) {
                verified.add(item.getChapterNo());
            }
        }
        String mainLineIssue = validateMainLineAdvance(chapters, planned);
        if (mainLineIssue != null) {
            issues.add(mainLineIssue);
        }
        String suspenseIssue = validateSuspenseAdvance(observations, ladder, verified);
        if (suspenseIssue != null) {
            issues.add(suspenseIssue);
        }
        return issues.isEmpty() ? null : String.join("；", issues);
    }

    private static String validateSuspenseAdvance(List<ChapterPlanItemEntity> chapters, List<String> ladder,
                                                  Set<Integer> verified) {
        if (chapters == null || chapters.isEmpty()) {
            return null;
        }
        List<SuspenseLadderPolicy.Beat> beats = new ArrayList<>(chapters.size());
        for (int i = 0; i < chapters.size(); i++) {
            ChapterPlanItemEntity item = chapters.get(i);
            if (item == null) {
                continue;
            }
            // 章号可能缺失（上游未规范化）：退回"列表内序号"定位，
            // 避免违规信息里出现"第 0 章"这种无法定位的告警
            int displayNo = item.getChapterNo() == null ? i + 1 : item.getChapterNo();
            beats.add(new SuspenseLadderPolicy.Beat(displayNo, item.getSuspenseBeat(),
                    item.getChapterType() == cn.novel.yonren.types.enums.ChapterType.TRANSITION,
                    item.getChapterNo() != null && verified.contains(item.getChapterNo())));
        }
        List<String> issues = new ArrayList<>();
        // 无蓝图时仍执行旧去重；只有独有细推进经过蓝图核验的章才能复用粗档原文。
        issues.addAll(SuspenseLadderPolicy.duplicateBeatViolations(beats));
        if (SuspenseLadderPolicy.usable(ladder)) {
            issues.addAll(SuspenseLadderPolicy.violations(beats, ladder));
        }
        return issues.isEmpty() ? null : String.join("；", issues);
    }

    static final String MAIN_LINE_SCENE_GUIDANCE = "mainLineAdvance 只作蓝图原文追溯，不代表事件已经发生。"
            + "实际推进以 scenes 为准。蓝图细目与已发生事实、人物认知或能力冲突时，用正文重定本章目标。已经兑现的从人物选择和结果的后果出发；"
            + "只得到线索的延续尚未完成的部分，并保留知情边界；尚未发生的按当前条件推进，禁止为凑推进提前兑现后段里程碑。"
            + "在 intention/resistance/outcome 写清承接后的行动、阻力和结果，"
            + "用 function 或 causality.steps[].because 交代调整依据，不新增字段。";

    public static String suspenseFeedback(String issue) {
        return "\n\n【上一版计划被机械驳回】以下问题必须修正（其余部分可保留）：\n- " + issue
                + "\n\n修正要求（逐条执行，**不得只换措辞**）："
                + "\n1. suspenseBeat 只填本章结束时的档位表原文，不得缺失或倒退；"
                + "\n2. 已排期章的 mainLineAdvance 必须**逐字取自**蓝图对应章号的原文，去掉章号/线名/档位等标签后"
                + "仍须非空且不重复。" + MAIN_LINE_SCENE_GUIDANCE + "不要给 suspenseBeat 追加文字绕过校验；"
                + "\n3. 只有上述细推进已通过蓝图对表和去重，才允许连续多章使用同一粗档及同一句 suspenseBeat。"
                + "无蓝图、缺字段、不匹配或雷同均不享受豁免，保留原同档门禁；不要为换档提前揭谜；"
                + "\n4. 重新输出**完整**计划（章数不变），不得自行改写蓝图来消除重复。";
    }

    /**
     * 蓝图是否给出**可用**的悬念档位表（至少 2 档）。
     * "可用"的定义只有一处，prompt 侧与校验侧共用，免得两边对不上
     * （那会让闸门看似存在实则空转）。
     */
    public static boolean hasUsableLadder(StageBlueprintEntity blueprint) {
        return blueprint != null && SuspenseLadderPolicy.usable(blueprint.getSuspenseLadder());
    }

    /**
     * 必填字段校验。
     *
     * <p>v2 场景计划的结构要求与旧事件清单不同：场景本身承载"做什么、遇到什么阻力、结果如何"，
     * 因此不再强制 {@code keyEvents}——它是 {@code ScenePlanPolicy.normalize} 从场景派生的视图，
     * 派生在解析阶段完成，此时为空不代表缺失。旧计划（{@code schemaVersion} 为 null）语义不变。
     */
    private static String missingFields(ChapterPlanItemEntity item) {
        boolean sceneContract = Integer.valueOf(2).equals(item.getSchemaVersion());
        boolean eventsMissing = item.getKeyEvents() == null || item.getKeyEvents().isEmpty();
        boolean scenesMissing = item.getScenes() == null || item.getScenes().isEmpty();
        if (StringUtils.isBlank(item.getTitle()) || StringUtils.isBlank(item.getGoal())
                || (sceneContract ? scenesMissing : eventsMissing)) {
            List<String> missing = new ArrayList<>();
            if (StringUtils.isBlank(item.getTitle())) {
                missing.add("title");
            }
            if (StringUtils.isBlank(item.getGoal())) {
                missing.add("goal");
            }
            if (sceneContract ? scenesMissing : eventsMissing) {
                missing.add(sceneContract ? "scenes" : "keyEvents");
            }
            return String.join("/", missing);
        }
        return null;
    }

    // ==================== 章级主线推进校验 ====================


    public static String validateMainLineAdvance(List<ChapterPlanItemEntity> chapters,
                                                 List<StageBlueprintEntity.MainLineBeat> planned) {
        if (chapters == null || chapters.isEmpty() || planned == null || planned.isEmpty()) {
            return null;
        }
        Map<Integer, String> expected = expectedAdvances(planned);
        List<String> issues = new ArrayList<>();
        Map<String, Integer> seen = new HashMap<>();
        for (ChapterPlanItemEntity item : chapters) {
            if (item == null || item.getChapterNo() == null) {
                continue;
            }
            int no = item.getChapterNo();
            String want = expected.get(no);
            String got = normalizeAdvance(item.getMainLineAdvance());

            // 续排缺失时没有可回填的原文。空值不参与细推进豁免，擅填仍须校验。
            if (got.isBlank()) {
                if (want != null) {
                    issues.add("第 " + no + " 章未回填 mainLineAdvance（应逐字取自蓝图：" + brief(want) + "）");
                }
                continue;
            }
            if (want == null) {
                issues.add("第 " + no + " 章蓝图未给出唯一的 mainLineAdvance 原文，不能核验细推进");
            } else if (!got.equals(want) && !stripLeadingChapterPrefix(got).equals(stripLeadingChapterPrefix(want))) {
                issues.add("第 " + no + " 章的 mainLineAdvance 与蓝图不符：应为「" + brief(want)
                        + "」，实际「" + brief(got) + "」——必须逐字取自蓝图");
            }
            String fingerprint = fineAdvanceFingerprint(got, null);
            if (fingerprint.isEmpty()) {
                issues.add("第 " + no + " 章的 mainLineAdvance 去标签后没有细推进内容");
                continue;
            }
            Integer previous = seen.putIfAbsent(fingerprint, no);
            if (previous != null) {
                issues.add("第 " + previous + "–" + no + " 章的 mainLineAdvance 去标签后**逐字相同**（「" + brief(got)
                        + "」）——各章必须推进不同的事，换章号或线名不算推进");
            }
        }
        return issues.isEmpty() ? null : String.join("；", issues);
    }

    private static Map<Integer, String> expectedAdvances(List<StageBlueprintEntity.MainLineBeat> planned) {
        Map<Integer, String> expected = new HashMap<>();
        Set<Integer> seen = new HashSet<>();
        if (planned != null) {
            for (StageBlueprintEntity.MainLineBeat beat : planned) {
                if (beat == null || beat.getChapterNo() == null) {
                    continue;
                }
                if (!seen.add(beat.getChapterNo())) {
                    expected.remove(beat.getChapterNo());
                } else if (StringUtils.isNotBlank(beat.getAdvance())) {
                    expected.put(beat.getChapterNo(), normalizeAdvance(beat.getAdvance()));
                }
            }
        }
        return expected;
    }

    /** 只识别格式上的冒牌差异，不把文本不同伪称为语义不同；场景重演仍由独立闸门检查。 */
    private static String fineAdvanceFingerprint(String value, List<String> ladder) {
        String text = normalizeAdvance(value)
                .replaceAll("【[^】]*】|\\[[^\\]]*\\]", "")
                .replaceAll("第[0-9零〇一二三四五六七八九十百千两]+章", "")
                .replaceAll("(?:档位[0-9零〇一二三四五六七八九十百千两]+|第[0-9零〇一二三四五六七八九十百千两]+档)", "")
                .replaceFirst("^[0-9]+[.、)）:：]", "")
                .replaceFirst("^(?:主线推进|本章独有推进|推进子项|[^:：]{1,12}线)[：:]", "");
        if (ladder != null) {
            for (String rung : ladder) {
                String entry = normalizeAdvance(rung);
                if (!entry.isEmpty()) {
                    text = text.replace(entry, "");
                }
            }
        }
        return NarrativeProgressionPolicy.normalizeForRepetition(text);
    }

    /** 归一化：去空白与引号（与项目其它文本比对口径一致；实现复用仓库统一入口，勿另写正则） */
    private static String normalizeAdvance(String value) {
        return ForeshadowSpanPolicy.normalize(value);
    }

    /** 仅剥除句首“第N章：”格式前缀，避免规划模型按章节行照抄章号前缀触发整段重规划。 */
    private static String stripLeadingChapterPrefix(String normalized) {
        if (normalized == null) {
            return "";
        }
        return normalized.replaceFirst("^第[0-9零〇一二三四五六七八九十百千两]+章[:：、.\\-—]*", "");
    }

    /** 违规信息里截断以便阅读 */
    private static String brief(String value) {
        return value == null ? "" : (value.length() <= 30 ? value : value.substring(0, 30) + "…");
    }


    /**
 * timeAdvance 完整性检查 由「必填」改为「选填」。
     *
     * 为什么不再必填：原实现要求每章都声明时间推进，缺失即驳回。这等于把"时间推进"
     * 列为每章的交付项——事件只占一个下午的章也必须交出一段时间，模型只能拿"第二天""过了几日"
     * 这类无信息过渡去凑。时间应当是情节的背景，不是每章的配额。
     *
     * 现在空值本身合法：表示本章不跨时间，写手按同日连续处理。
     */
    public static String validateTimeAdvance(List<ChapterPlanItemEntity> chapters) {
        // 选填语义下无完整性要求，保留方法签名供调用方沿用。
        return null;
    }

    public static String timeAdvanceFeedback(String issue) {
        // 选填后不再因缺失而驳回；保留文案供需要提示的调用点使用。
        return "\n\n【时间声明提示】以下章节的时间表述无法解析：" + issue
                + "\n\ntimeAdvance 是**选填**的：本章若都在同一天，留空即可，不必为凑数编一个日期。"
                + "需要跨时间时再写（如“次日清晨”“三日后”），写实到哪天就到哪天。";
    }

    /**
     * **跳月不得吞线**：某章 timeAdvance 一次跨越 ≥1 个月时，该章（或紧随其后的一章）必须显式
     * 收束上一段铺开的待收线索，不能仅以概述带过期间的过程与结果。
     *
     * 时间跳跃可能省略尚未收束的线索：已铺开的任务需要在跳月章或下一章给出可核验的落点，
     * 避免时间推进与线索交付脱节。
     *
     * 判据为什么用"待收线索关键词"而不是语义理解：机械层没有语义能力，能做的是
     * 逐字比对——把待收线索的描述切成关键词，看跳月章的关键事件里有没有命中。
     * 命中即认为"这条线在本章被交代过"。宁可漏报（关键词切不准就不报）也不误报，
     * 与其它规划闸门同款保守口径。
     *
     * 跳月判定：从 timeAdvance 文本里抽"推进约 N 个月 / 跳月 / N 个月后 / 跨月"等表述，
     * 或年份发生变化（跨年必然跨月）。只认显式写法——目标日期若只按“年/月/日”格式给出，
     * 没有明确跨月声明，即使相对上一章跨度较大，也由 {@code timeAdvance} 的单调性负责，本闸门不猜。
     *
     * @param chapters   本段计划
     * @param openThreads 上段遗产：尚未回收的伏笔内容（可为 null/空，此时不校验）
     * @return null = 通过或无跳月；非 null = 违规说明（调用方带反馈重规划）
     */
    public static String validateJumpDoesNotSwallowThreads(List<ChapterPlanItemEntity> chapters,
                                                          List<String> openThreads) {
        if (chapters == null || chapters.isEmpty() || openThreads == null || openThreads.isEmpty()) {
            return null;
        }
        List<String> swallowed = new ArrayList<>();
        for (int i = 0; i < chapters.size(); i++) {
            ChapterPlanItemEntity chapter = chapters.get(i);
            if (chapter == null || StringUtils.isBlank(chapter.getTimeAdvance())
                    || !isMonthJump(chapter.getTimeAdvance())) {
                continue;
            }
            // 跳月章的"交代窗口"= 本章 + 下一章（跳月常在一章末尾发生，收束写在下一章开头）
            String window = eventsText(chapter)
                    + (i + 1 < chapters.size() ? eventsText(chapters.get(i + 1)) : "");
            List<String> missed = unmatchedThreads(openThreads, window);
            if (!missed.isEmpty()) {
                swallowed.add("第" + chapter.getChapterNo() + "章跳月（" + brief(chapter.getTimeAdvance())
                        + "）期间未交代 " + missed.size() + " 条已铺开的线：" + String.join("；", missed));
            }
        }
        return swallowed.isEmpty() ? null : String.join("｜", swallowed);
    }

    /** 跳月违规的修正指令（与其它规划闸门同款：点名 + 可执行改法） */
    public static String jumpSwallowFeedback(String issue) {
        return "\n\n【上一版计划的时间跳跃吞掉了已铺开的线索】以下问题必须修正：\n- " + issue
                + "\n\n修正要求（逐条执行，**不得只换措辞**）："
                + "\n1. 跳月那章（或其下一章）必须**显式落地**上面点名的每条线："
                + "在关键事件里写出它在本段时间内发生了什么结果——不必展开全过程，"
                + "但必须有可核验的落点（谁做了什么决定、什么被确认、什么被公开）；"
                + "\n2. 严禁用「这期间一切如常」「日子被试卷切碎」这类概述替代具体落点；"
                + "\n3. 若某条线确实要在跳月后才推进，就不许在本段跳月——把跳月挪到该线收束之后；"
                + "\n4. 重新输出**完整**计划（章数不变）。";
    }

    /** timeAdvance 是否表示"一次跨越 ≥1 个月"（只认显式写法，不做日期推算） */
    static boolean isMonthJump(String timeAdvance) {
        if (StringUtils.isBlank(timeAdvance)) {
            return false;
        }
        String text = timeAdvance.trim();
        // 显式"月"表述：跳月 / 跨月 / N 个月 / 两个半月 / 数月
        if (text.matches(".*(跳月|跨月|几个月|数月|半[个]?月).*")) {
            return true;
        }
        if (text.matches(".*[0-9一二三四五六七八九十两]+\\s*个半月.*")) {
            return true;
        }
        if (text.matches(".*[0-9一二三四五六七八九十两]+\\s*个月.*")) {
            return true;
        }
        // 跨年（必然跨月）：出现"次年/第二年/N 年后/跨年"
        return text.matches(".*(次年|第二年|跨年|[0-9一二三四五六七八九十]+\\s*年后).*");
    }

    /** 章节关键事件的拼接文本（归一化，供关键词命中判定） */
    private static String eventsText(ChapterPlanItemEntity chapter) {
        if (chapter == null || chapter.getKeyEvents() == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String event : chapter.getKeyEvents()) {
            if (StringUtils.isNotBlank(event)) {
                sb.append(normalizeAdvance(event));
            }
        }
        return sb.toString();
    }

    /**
     * 待收线索里**未被窗口文本命中**的那些。
     *
     * 判据取"命中任一段落级关键词即算交代"：机械层没有分词器，一条伏笔描述切出来的
     * 片段质量参差，主体词比修饰语更容易命中。要求过半命中会把
     * "只写了主体、没写修饰"的正常交代也判成未交代——那正是误报。
     * 反过来只要求命中一段，意味着模型只要提到这条线的核心名词就算过关，
     * 宁可漏报（写得含糊也算交代）也不误伤，与其它规划闸门同款保守口径。
     */
    private static List<String> unmatchedThreads(List<String> openThreads, String window) {
        List<String> missed = new ArrayList<>();
        for (String thread : openThreads) {
            if (StringUtils.isBlank(thread)) {
                continue;
            }
            List<String> keywords = threadKeywords(thread);
            if (keywords.isEmpty()) {
                continue;
            }
            boolean hit = keywords.stream().anyMatch(window::contains);
            if (!hit) {
                missed.add(brief(thread));
            }
        }
        return missed;
    }

    /**
     * 把一条伏笔描述切成关键词锚点。
     *
     * 为什么用滑窗而不是整段：中文没有词分隔，按标点切出来的往往是整句，
     * 同一主体在正文中换一种表述后，整句比对便无法命中。
     * 故对每个标点分段再做 3 字滑窗，任一窗口命中即算提到过这条线。
     *
     * 为什么是 3 字：2 字窗口容易命中通用词，范围过宽；
     * 4 字以上切不出足够的窗口。3 字是"能命中又不至于过宽"的折中。
     * 同一分段内窗口去重，避免长句产生大量重复锚点。
     */
    private static List<String> threadKeywords(String thread) {
        java.util.LinkedHashSet<String> tokens = new java.util.LinkedHashSet<>();
        for (String raw : thread.split("[\\s，。；：、（）()「」《》【】,.。:;!?！？]+")) {
            String segment = normalizeAdvance(raw);
            if (segment.length() < KEYWORD_ANCHOR_LENGTH) {
                continue;
            }
            for (int i = 0; i + KEYWORD_ANCHOR_LENGTH <= segment.length(); i++) {
                tokens.add(segment.substring(i, i + KEYWORD_ANCHOR_LENGTH));
            }
        }
        return new ArrayList<>(tokens);
    }

    /** 关键词锚点长度：3 字（见 {@link #threadKeywords} 的取舍说明） */
    private static final int KEYWORD_ANCHOR_LENGTH = 3;


    /**
     * 追进度跳接校验：跳接段的末章 timeAdvance 必须显式推进到预算年份（或其次年），
     * 不允许通过留空 timeAdvance 绕过强制时间跳跃。
     */
    public static String validateTimeAdvancePacing(List<ChapterPlanItemEntity> chapters, Integer budgetStartYear) {
        if (budgetStartYear == null || chapters == null || chapters.isEmpty()) {
            return null;
        }
        ChapterPlanItemEntity last = chapters.get(chapters.size() - 1);
        if (last == null || StringUtils.isBlank(last.getTimeAdvance())) {
            return "末章（第" + (last == null ? "?" : last.getChapterNo())
                    + "章）未声明 timeAdvance，未推进到预算年份 " + budgetStartYear;
        }
        for (int y : new int[]{budgetStartYear, budgetStartYear + 1}) {
            if (last.getTimeAdvance().contains(String.valueOf(y))) {
                return null;
            }
        }
        return "末章（第" + last.getChapterNo() + "章）timeAdvance 未推进到预算年份 " + budgetStartYear
                + "（当前声明：" + brief(last.getTimeAdvance()) + "）";
    }

    public static String timeAdvancePacingFeedback(Integer budgetStartYear) {
        return "\n\n【上一版计划的时间跳跃被机械驳回】本段是追进度跳接段：故事时间必须从当前锚年直接"
                + "跳跃到大纲预算年 " + budgetStartYear + " 年。\n修正要求（逐条执行）："
                + "\n1. 第一章开篇即写时间跳跃（「N 年后」式过渡，可配合蒙太奇交代跨越期内的关键变化）；"
                + "\n2. 末章 timeAdvance 必须显式包含年份「" + budgetStartYear + " 年」（如：推进到 "
                + budgetStartYear + " 年秋）；"
                + "\n3. 结转任务一律在跳跃后的时间线下执行或一句带过清偿，不得再展开跳跃前的日常场景。";
    }

    public static String mainLineFeedback(String issue) {
        return "\n\n【上一版计划的章级主线推进被机械驳回】以下问题必须修正：\n- " + issue
                + "\n\n修正要求（逐条执行）："
                + "\n1. 表中已排期各章的 mainLineAdvance 必须**逐字取自**上方【章级主线推进】块中该章的原文，"
                + "不得改写、替换或追加解释；"
                + "\n2. " + MAIN_LINE_SCENE_GUIDANCE
                + "\n3. 各章 mainLineAdvance 去掉章号/线名/档位等标签后不得重复；"
                + "suspenseBeat 只填粗档原文，不要靠追加一句说明或提前揭谜换档；"
                + "\n4. 重新输出**完整**计划（章数不变）。";
    }

    // ==================== 跨章场景重演校验 ====================

    /**
     * 判"同一场景/同一动作被写了两遍"的判定线：归一化后最长公共连续片段 ≥ 该字数。
     *
     * 取 10：兼顾实体名与通用片段造成的短匹配，以及同一场景复用形成的长匹配。
     * 对关键事件与推进字段分别比对，不以角色、地点或模板文本代替独有的事件内容。
     */
    static final int SCENE_REPLAY_MIN_MATCH = 10;

    /**
     * **跨章场景重演校验**：段内任意两章（**不限于相邻**）的关键事件若共享一段较长的连续文本，
     * 判为同一场景/同一动作被安排了两遍；悬念档位与章级推进字段之间同样比对。
     * 同时在传入近章历史摘要时，对单章滚动规划（{@code chapters.size() == 1}）也做跨历史近章重演
     * 与静态道具反复收放/涂写循环检测。
     */
    public static String validateSceneReplay(List<ChapterPlanItemEntity> chapters) {
        return validateSceneReplay(chapters, null, null);
    }

    /** 带档位表的重载：调用方持有蓝图时传入，消除"同档位+各自独有推进"的误报 */
    public static String validateSceneReplay(List<ChapterPlanItemEntity> chapters, List<String> suspenseLadder) {
        return validateSceneReplay(chapters, suspenseLadder, null);
    }

    /** 完整重载：同步校验段内重演与相对近期历史摘要的跨章场景/道具动作重演。 */
    public static String validateSceneReplay(List<ChapterPlanItemEntity> chapters,
                                             List<String> suspenseLadder,
                                             List<ChapterSummaryEntity> recentSummaries) {
        if (chapters == null || chapters.isEmpty()) {
            return null;
        }
        List<String> issues = new ArrayList<>();
        if (chapters.size() >= 2) {
            // 推进指纹按章只算一次：剥离已命中的档位原文后，两两比对"独有推进"
            List<String> advances = new ArrayList<>(chapters.size());
            for (ChapterPlanItemEntity chapter : chapters) {
                advances.add(advanceFingerprint(chapter, suspenseLadder));
            }
            for (int i = 0; i < chapters.size(); i++) {
                ChapterPlanItemEntity a = chapters.get(i);
                if (a == null) {
                    continue;
                }
                for (int j = i + 1; j < chapters.size(); j++) {
                    ChapterPlanItemEntity b = chapters.get(j);
                    if (b == null) {
                        continue;
                    }
                    // 同一对章至多报一条：先报事件重演（更常见、更好改），命中就不再报推进重合
                    String sharedEvents = sharedSpan(sceneFingerprint(a), sceneFingerprint(b));
                    if (sharedEvents != null) {
                        issues.add("第 " + a.getChapterNo() + " 与第 " + b.getChapterNo()
                                + " 章的关键事件高度重合（共享「" + sharedEvents + "」）——同一场景/同一动作"
                                + "不得在段内两章重演，请合并到一章，或改写其中一章的事件与推进");
                        continue;
                    }
                    String sharedAdvance = sharedSpan(advances.get(i), advances.get(j));
                    if (sharedAdvance != null) {
                        issues.add("第 " + a.getChapterNo() + " 与第 " + b.getChapterNo()
                                + " 章的悬念档位/主线推进描述重合（共享「" + brief(sharedAdvance) + "」）——"
                                + "同一件事被排给了两章：请让其中一章改为推进别的事，"
                                + "或把两章合成一章（在共用原文后追加一句话不算换了一件事）");
                    }
                }
            }
        }
        if (recentSummaries != null && !recentSummaries.isEmpty()) {
            for (ChapterPlanItemEntity chapter : chapters) {
                if (chapter == null || chapter.getChapterNo() == null) {
                    continue;
                }
                checkAgainstRecentSummaries(chapter, recentSummaries, issues);
            }
        }
        return issues.isEmpty() ? null : String.join("；", issues);
    }

    private static final int HISTORY_REPLAY_LOOKBACK = 3;
    private static final int HISTORY_PROP_LOOKBACK = 2;
    private static final Pattern STATIC_PROP_ACTION_PATTERN = Pattern.compile(
            "折好|夹进|夹在|压在|压回|压到|塞进|塞回|收进|收入|放回|放到|画圈|画了个圈|描了一笔|摊平|抽出");
    /** 道具虽出现收放/抽出动词，但若同一道具直接参与真实交接、损毁、新发现或决策改变，则属于推进新后果而非静态死循环 */
    private static final Pattern PROP_ACTIVE_OUTCOME_PATTERN = Pattern.compile(
            "交出|交给|交还|转交|退还|归还|出示给|递给|撕毁|烧毁|弄丢|被抢|被偷|发现.{0,12}(?:缺|伪|假|破绽|异常|编号|公章)|揭穿|逼出|改口|拒交|报案|查问|核对|核实|定下|签字|签合同|盖章");
    /** 否定或未发生意向前缀：如“谁都没签字”“打算交给”绝不能豁免道具静态收放 */
    private static final Pattern NEGATED_OR_INTENT_PREFIX = Pattern.compile(
            "(?:没|没有|未|并未|并不|不曾|无人|谁都没|谁也没有|没人|拒不|打算|准备|计划|想要|试图|企图|扬言|准备明天|打算明天|准备明早|打算明早).{0,8}$");
    /** 下一分句中明确回指前句道具的指代词 */
    private static final Pattern PROP_BACKREF_PATTERN = Pattern.compile(
            "(?:把|将|拿|用|向|给|对)?(?:它|其|这[张本份件块枚条封页]|那[张本份件块枚条封页]|此[物纸单书])");
    private static final Pattern CLAUSE_SPLIT_PATTERN = Pattern.compile("[，,。；;！？!\\n]+");
    private static final Pattern PROP_BEFORE_ACTION_PATTERN = Pattern.compile(
            "(?:把|将|拿出|取出|抽出|打开|翻开|拿着)(?:那[张只本块枚封页条]|[这该])?([\\p{IsHan}]{2,6}?)(?:折好|夹进|夹在|压在|压回|压到|塞进|塞回|收进|收入|放回|放到|摊平|抽出|上画|外画)");
    private static final Set<String> GENERIC_PROP_STOPWORDS = Set.of(
            "东西", "物件", "纸", "钱", "水", "门", "桌", "衣", "手", "书", "本", "袋", "盒",
            "桌面", "手心", "手里", "兜里", "抽屉", "房间", "自己", "对方", "孩子", "父母");

    private static void checkAgainstRecentSummaries(ChapterPlanItemEntity chapter,
                                                    List<ChapterSummaryEntity> recentSummaries,
                                                    List<String> issues) {
        int currentNo = chapter.getChapterNo();
        String chapterNorm = stripNamesFromNormalized(sceneAndHookFingerprint(chapter), chapter.getCharacters(), null);
        String hookText = StringUtils.defaultString(chapter.getEndingHook());
        List<String> eventList = chapter.getKeyEvents() == null ? List.of() : chapter.getKeyEvents();
        String allChapterActionText = hookText + "\n" + String.join("\n", eventList);
        boolean hasStaticPropAction = STATIC_PROP_ACTION_PATTERN.matcher(allChapterActionText).find();

        boolean reportedEventReplay = false;
        boolean reportedPropLoop = false;
        for (int i = recentSummaries.size() - 1; i >= 0; i--) {
            ChapterSummaryEntity summary = recentSummaries.get(i);
            if (summary == null || summary.getChapterNo() == null) {
                continue;
            }
            int diff = currentNo - summary.getChapterNo();
            if (diff <= 0 || diff > HISTORY_REPLAY_LOOKBACK) {
                continue;
            }
            String historyRaw = buildHistoryActionText(summary);
            if (!reportedEventReplay && !chapterNorm.isEmpty() && !historyRaw.isEmpty()) {
                String historyNorm = stripNamesFromNormalized(
                        normalizeAdvance(historyRaw), chapter.getCharacters(), summary);
                String span = sharedSpan(chapterNorm, historyNorm);
                if (span != null) {
                    issues.add("第 " + currentNo + " 章与前序第 " + summary.getChapterNo()
                            + " 章的事件/动作高度重合（共享「" + span + "」）——"
                            + "已在前章演过的场景或动作不得跨章重演，请直接从既成结果推进新剧情");
                    reportedEventReplay = true;
                }
            }
            if (!reportedPropLoop && hasStaticPropAction && diff <= HISTORY_PROP_LOOKBACK
                    && STATIC_PROP_ACTION_PATTERN.matcher(historyRaw).find()) {
                List<String> props = extractPropCandidates(summary, historyRaw, chapter.getCharacters());
                for (String prop : props) {
                    String hookAction = findPureStaticPropAction(hookText, prop);
                    boolean hookHits = hookAction != null;
                    int keyEventHits = 0;
                    String firstEventAction = null;
                    String firstEventSnippet = null;
                    for (String ev : eventList) {
                        String evAction = findPureStaticPropAction(ev, prop);
                        if (evAction != null) {
                            keyEventHits++;
                            if (firstEventAction == null) {
                                firstEventAction = evAction;
                                firstEventSnippet = ev;
                            }
                        }
                    }
                    if (hookHits || keyEventHits >= 2) {
                        String hitAction = hookHits ? hookAction : firstEventAction;
                        String hitSource = hookHits ? "结尾钩子" : "关键事件×" + keyEventHits;
                        String hitSnippet = StringUtils.abbreviate(
                                StringUtils.trimToEmpty(hookHits ? hookText : firstEventSnippet), 60);
                        issues.add("第 " + currentNo + " 章与第 " + summary.getChapterNo()
                                + " 章重复同一道具「" + prop + "」的静态收放/涂写动作（" + hitSource
                                + "命中「" + hitAction + "」：「" + hitSnippet + "」）——"
                                + "前章已收好或标记的物件不得跨章反复折/夹/压/画圈，请直接从既成状态推进新冲突");
                        reportedPropLoop = true;
                        break;
                    }
                }
            }
            if (reportedEventReplay && reportedPropLoop) {
                break;
            }
        }
    }

    private static String findPureStaticPropAction(String text, String prop) {
        if (StringUtils.isBlank(text) || StringUtils.isBlank(prop) || !text.contains(prop)) {
            return null;
        }
        String[] clauses = CLAUSE_SPLIT_PATTERN.split(text);
        for (int i = 0; i < clauses.length; i++) {
            String clause = clauses[i] == null ? "" : clauses[i].trim();
            if (!clause.contains(prop)) {
                continue;
            }
            java.util.regex.Matcher staticMatcher = STATIC_PROP_ACTION_PATTERN.matcher(clause);
            if (!staticMatcher.find()) {
                continue;
            }
            // 同分句中若有针对该道具的真实活跃后果（非否定/非意向）则豁免
            if (hasRealActiveOutcome(clause)) {
                return null;
            }
            // 若紧邻后一分句明确包含该道具或回指代词，且存在非否定/非意向的真实活跃后果，则豁免
            if (i + 1 < clauses.length) {
                String next = clauses[i + 1] == null ? "" : clauses[i + 1].trim();
                if ((next.contains(prop) || PROP_BACKREF_PATTERN.matcher(next).find())
                        && hasRealActiveOutcome(next)) {
                    return null;
                }
            }
            return staticMatcher.group();
        }
        return null;
    }

    private static boolean hasRealActiveOutcome(String clause) {
        if (StringUtils.isBlank(clause)) {
            return false;
        }
        java.util.regex.Matcher m = PROP_ACTIVE_OUTCOME_PATTERN.matcher(clause);
        while (m.find()) {
            String prefix = clause.substring(0, m.start());
            if (!NEGATED_OR_INTENT_PREFIX.matcher(prefix).find()) {
                return true;
            }
        }
        return false;
    }

    private static String sceneAndHookFingerprint(ChapterPlanItemEntity item) {
        StringBuilder sb = new StringBuilder(sceneFingerprint(item));
        if (StringUtils.isNotBlank(item.getEndingHook())) {
            sb.append(normalizeAdvance(item.getEndingHook()));
        }
        return sb.toString();
    }

    private static String buildHistoryActionText(ChapterSummaryEntity summary) {
        StringBuilder sb = new StringBuilder();
        if (StringUtils.isNotBlank(summary.getSummary())) {
            sb.append(summary.getSummary()).append('\n');
        }
        if (summary.getItemStates() != null) {
            for (ChapterSummaryEntity.StateEntry entry : summary.getItemStates()) {
                if (entry == null) {
                    continue;
                }
                if (StringUtils.isNotBlank(entry.getName())) {
                    sb.append(entry.getName());
                }
                if (StringUtils.isNotBlank(entry.getStatus())) {
                    sb.append(entry.getStatus());
                }
                sb.append('\n');
            }
        }
        if (summary.getCharacterBeats() != null) {
            for (ChapterSummaryEntity.CharacterBeat beat : summary.getCharacterBeats()) {
                if (beat == null) {
                    continue;
                }
                if (StringUtils.isNotBlank(beat.getDecision())) {
                    sb.append(beat.getDecision());
                }
                if (StringUtils.isNotBlank(beat.getConsequence())) {
                    sb.append(beat.getConsequence());
                }
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    private static String stripNamesFromNormalized(String normalized,
                                                   List<String> chapterCharacters,
                                                   ChapterSummaryEntity summary) {
        if (StringUtils.isBlank(normalized)) {
            return "";
        }
        String result = normalized;
        Set<String> names = new LinkedHashSet<>();
        appendNames(names, chapterCharacters);
        if (summary != null && summary.getCharacterStates() != null) {
            for (ChapterSummaryEntity.StateEntry s : summary.getCharacterStates()) {
                if (s != null && StringUtils.isNotBlank(s.getName())) {
                    names.add(normalizeAdvance(s.getName()));
                }
            }
        }
        for (String name : names) {
            if (name.length() >= 2) {
                result = result.replace(name, "");
            }
        }
        return result;
    }

    private static List<String> extractPropCandidates(ChapterSummaryEntity summary,
                                                      String historyRaw,
                                                      List<String> characters) {
        Set<String> charNames = new HashSet<>();
        if (characters != null) {
            characters.stream().filter(StringUtils::isNotBlank).map(String::trim).forEach(charNames::add);
        }
        LinkedHashSet<String> props = new LinkedHashSet<>();
        if (summary.getItemStates() != null) {
            for (ChapterSummaryEntity.StateEntry item : summary.getItemStates()) {
                if (item != null && StringUtils.isNotBlank(item.getName())) {
                    String name = item.getName().trim();
                    if (isValidPropCandidate(name, charNames)) {
                        props.add(name);
                    }
                }
            }
        }
        Matcher matcher = PROP_BEFORE_ACTION_PATTERN.matcher(historyRaw);
        while (matcher.find()) {
            String candidate = matcher.group(1).trim();
            if (isValidPropCandidate(candidate, charNames)) {
                props.add(candidate);
            }
        }
        return List.copyOf(props);
    }

    private static boolean isValidPropCandidate(String name, Set<String> charNames) {
        return name.length() >= 2 && name.length() <= 8
                && !GENERIC_PROP_STOPWORDS.contains(name)
                && !charNames.contains(name);
    }

    /**
     * 事件指纹：关键事件逐条归一化后相连。
     *
     * **刻意不含 characters**：人物名相连会拼出长片段（5 个角色名就有 15 字），
     * 同一批配角反复出场是正常的，把它算进来会让"同一批人在场"被误判成"同一场景"。
     * 实测人物名单独出现时把误报基线从 4-6 抬到 6-7，收益不足、风险实在。
     */
    private static String sceneFingerprint(ChapterPlanItemEntity item) {
        StringBuilder sb = new StringBuilder();
        if (item.getKeyEvents() != null) {
            for (String event : item.getKeyEvents()) {
                if (StringUtils.isNotBlank(event)) {
                    sb.append(normalizeAdvance(stripForeshadowTemplate(event)));
                }
            }
        }
        return sb.toString();
    }

    /**
     * 剥离关键事件里的伏笔登记模板前缀。
     *
     * 共享登记模板不是实际剧情，不能因模板相同而误报跨章事件重合。
     * 只剥前缀、不剥实际内容；同一伏笔动作的真实重演仍参与检测。
     */
    private static String stripForeshadowTemplate(String event) {
        if (event == null) {
            return null;
        }
        String text = event.trim();
        if (!text.startsWith("（伏笔埋设）") && !text.startsWith("（伏笔回收）")
                && !text.startsWith("(伏笔埋设)") && !text.startsWith("(伏笔回收)")) {
            return text;
        }
        // 取登记模板首个全角/半角冒号之后的实际内容；
        // 无冒号（模型未按格式写）时退化为整条保留，不做过度剥离
        int colon = text.indexOf('：');
        if (colon < 0) {
            colon = text.indexOf(':');
        }
        return colon >= 0 && colon + 1 < text.length() ? text.substring(colon + 1).trim() : text;
    }

    /**
     * 推进指纹：悬念档位 + 章级主线推进（两者合看，任一被复述都算"同一件事被排给两章"）。
     *
     * 已唯一定位的档位表原文先剥离，避免共享粗档原文掩盖各章独有的细推进。
     * 剥离仅在 {@code resolveIndex >= 0} 时生效；关键事件侧不豁免真实重复动作。
     */
    private static String advanceFingerprint(ChapterPlanItemEntity item, List<String> suspenseLadder) {
        // 唯一格式等价的档位只携带档位本身，不把标点差异留作细推进。
        String beat = SuspenseLadderPolicy.resolveIndex(item.getSuspenseBeat(), suspenseLadder) >= 0
                ? "" : normalizeAdvance(item.getSuspenseBeat());
        return beat + normalizeAdvance(item.getMainLineAdvance());
    }

    /** 共享连续片段达到判定线时返回该片段，否则 null */
    private static String sharedSpan(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) {
            return null;
        }
        String span = ForeshadowSpanPolicy.longestCommonSubstringText(a, b);
        return span.length() >= SCENE_REPLAY_MIN_MATCH ? span : null;
    }

    public static String sceneReplayFeedback(String issue) {
        return "\n\n【上一版计划的跨章场景重演被机械驳回】以下问题必须修正：\n- " + issue
                + "\n\n修正要求（逐条执行，**不得只换措辞**）："
                + "\n1. 同一场景、同一物理动作或同一道具的静态收放/折叠/画圈/压藏流程只允许占用段内**一章**（含单章滚动规划相对前序近章，总计一次）："
                + "已在前章做过的动作或已收好、已标记的物件，在后章不得再完整做一遍或用作章末重复落点——"
                + "要么合并到前章，要么让后章直接从「已完成收放/确认」的状态向前推进新冲突与新局面；"
                + "\n2. 把重复的动作或结果改在 scenes 内，不另写 keyEvents；" + MAIN_LINE_SCENE_GUIDANCE
                + "\n3. 在档位原文之后**追加一句话**并不能让两章变成不同的推进——"
                + "suspenseBeat 可在细推进通过核验后复用粗档原文；已排期章的 mainLineAdvance 仍逐字取自蓝图，"
                + "不要改写档位或追加文字冒充差异，也不要仅因同粗档就提前揭谜；"
                + "\n4. 重新输出**完整**计划（章数不变）。";
    }

    // ==================== 对话承载校验 ====================

    /**
     * 对话承载事件下限：normal/climax/finale 章 ≥{@value DIALOGUE_SCENES_MIN}，transition 章 ≥
     * {@link #DIALOGUE_SCENES_MIN_TRANSITION}。**口径只有这一处**——
     * prompt 侧（ChapterPlanPromptService）引用同一常量拼装要求文本，
     * 与 {@link #hasUsableLadder} 同套路，防"两边对不上让闸门看似存在实则空转"。
     */
    static final int DIALOGUE_SCENES_MIN = 2;

    /** transition 章的对话承载事件下限（过渡章允许留白，但仍须一场当面戏） */
    static final int DIALOGUE_SCENES_MIN_TRANSITION = 1;

    // ==================== 事件密度基准 ====================

    /**
     * 常规章关键事件数基准：常态供给块与密度反馈块**共用此一处**。
     *
     * 为什么要单点：此前常态块写"以 4 条为基准"、密度反馈块写"每章关键事件 ≥ 3 个"——
     * 同一 prompt 内两条供给基准不一致，而反馈块是**纠偏**用的，要求反比常态更低，
     * 等于让模型取低线即合规，反馈块效力被常态块稀释。与 {@link #DIALOGUE_SCENES_MIN} 同套路。
     */
    static final int KEY_EVENTS_BASELINE_NORMAL = 4;

    /** 高潮/收束章的关键事件下限：信息密度最高的章写薄了等于白给 */
    static final int KEY_EVENTS_BASELINE_CLIMAX = 4;

    /** 声明被认作"逐字复制"的最短归一化长度：低于此长的"声明"无法定位到具体事件，视为未声明 */
    private static final int DIALOGUE_DECLARATION_MIN_CHARS = 8;

    /**
     * **对话承载校验**：把「有没有戏可演」从散文规则变成可机械核验的结构契约。
     *
     * 为什么必须新增：keyEvents 是自由文本，事件的性质（双人当面戏 / 单人独处）
     * 不在结构里——【对话承载·硬约束】写了"至少 2 个"却无人执法，第 105 章 5 条关键事件
     * 全是"整理私信/写笔记/看屏幕"的单人特写照样放行（characters 里甚至写着"电脑屏幕"）。
     * 声明（dialogueScenes）+ 逐字比对 + 人名计数，就是这条规则的执法通道。
     *
     * 逐章核验五条：
     *
     *   · 存在：dialogueScenes 缺失/空 = 没契约（字段不进输出等于不存在）；
     *   · 数量：有效声明（逐字命中 keyEvents 的**不同**事件数）达标；
     *   · 诚实：声明必须逐字取自本章 keyEvents（归一化后互为包含），防占位虚报；
     *   · 双人：匹配到的 keyEvent 须写到 ≥2 个人名——"谁对谁"的全名落点，代词不算；
     *   · 占比：非 transition 章"单人事件"（人名 <2）不得超过一半——治第 96 章的
     *       "2 条合规但其余全是独白"逃逸形态。
     *
     *
     * 人名来源：角色账本名册（rosterNames，调用方传入）∪ 本章 characters——
     * 并集容忍"本章首次登场、账本还没有的新角色"；防"电脑屏幕"这类伪角色靠的是
     * 它必须先被列进 characters 这道显式动作，同时被占比检查与体检观测兜住——
     * 软闸门不为跟模型军备竞赛。
     *
     * 降级：人名池不足 2 个（新书首段、characters 只列一人）时，人名与占比两条
     * 跳过（无人可数，强查只会全章误报），存在/数量/诚实三条仍执法。
     *
     * 软闸门：与其它推进校验同款——带反馈重规划一次，二次仍不过则告警放行。
     */
    public static String validateDialogueCarriage(List<ChapterPlanItemEntity> chapters,
                                                  List<String> rosterNames) {
        if (chapters == null || chapters.isEmpty()) {
            return null;
        }
        List<String> issues = new ArrayList<>();
        for (int i = 0; i < chapters.size(); i++) {
            ChapterPlanItemEntity item = chapters.get(i);
            if (item == null) {
                continue;
            }
            // 章号可能缺失（上游未规范化）：退回"列表内序号"定位（与 validateSuspenseAdvance 同口径）
            int no = item.getChapterNo() == null ? i + 1 : item.getChapterNo();
            boolean transition = item.getChapterType() != null && item.getChapterType().isTransition();
            int required = transition ? DIALOGUE_SCENES_MIN_TRANSITION : DIALOGUE_SCENES_MIN;
            // v2 场景计划不设对白配额：场景的 intention/resistance/outcome 已经承载"有没有戏可演"，
            // 而 dialogueScenes 只是派生视图。继续按条数要求会逼模型在场景之外另造一份事件清单。
            if (Integer.valueOf(2).equals(item.getSchemaVersion())) {
                continue;
            }
            List<String> events = item.getKeyEvents();
            if (events == null || events.isEmpty()) {
                // 结构性缺失由 validateSegmentStructure 负责（缺 keyEvents 在那里已判死），不重复报
                continue;
            }
            List<String> scenes = item.getDialogueScenes();
            if (scenes == null || scenes.isEmpty()) {
                issues.add("第 " + no + " 章未声明 dialogueScenes：本章需 ≥" + required
                        + " 条对话承载事件（逐字取自 keyEvents 复制进该字段）");
                continue;
            }
            // 声明诚实性 + 有效数量：逐字命中 keyEvents 的不同事件才算数（同一条重复声明只计一次）
            Set<Integer> matched = new LinkedHashSet<>();
            for (String scene : scenes) {
                if (StringUtils.isBlank(scene)) {
                    continue;
                }
                int idx = matchEventIndex(events, scene);
                if (idx < 0) {
                    issues.add("第 " + no + " 章的 dialogueScenes「" + brief(scene)
                            + "」与本章关键事件对不上——必须逐字复制，不得改写或另写");
                } else {
                    matched.add(idx);
                }
            }
            if (matched.size() < required) {
                issues.add("第 " + no + " 章有效对话承载事件仅 " + matched.size() + " 条（要求 ≥" + required
                        + "）——把更多关键事件写成双人当面戏");
            }
            // 人名与占比：池不足 2 人时降级（无人可数，强查只会全章误报）
            List<String> pool = namePool(rosterNames, item.getCharacters());
            if (pool.size() < 2) {
                continue;
            }
            for (int idx : matched) {
                String event = events.get(idx);
                int names = countNames(event, pool);
                if (names < 2) {
                    issues.add("第 " + no + " 章对话承载事件「" + brief(event) + "」只写到 " + names
                            + " 个人物全名——必须写明谁对谁（代词不算）");
                }
            }
            if (!transition) {
                long solo = events.stream().filter(e -> countNames(e, pool) < 2).count();
                if (solo * 2 > events.size()) {
                    issues.add("第 " + no + " 章单人事件 " + solo + "/" + events.size()
                            + " 过半——独处/内心梳理推进需改为双人当面戏");
                }
            }
        }
        return issues.isEmpty() ? null : String.join("；", issues);
    }

    /** 违规信息回注规划层的差异化修正指令：核心是解开"蓝图逐字锁"与"要有戏"的死结 */
    public static String dialogueCarriageFeedback(String issue) {
        return "\n\n【上一版计划的对话承载被机械驳回】以下问题必须修正（其余部分可保留）：\n- " + issue
                + "\n\n修正要求（逐条执行，**不得只换措辞**）："
                + "\n1. mainLineAdvance **照旧逐字取自蓝图**——蓝图定的主线里程碑是本章的**落点**，"
                + "不是**事件本体**：里程碑不许改，但必须由 ≥2 场双人对峙/盘问/合作/拒绝承载"
                + "（如「把关键信息暗中留存」应演成「被同伴撞见临时锁屉，两人就『你在隐瞒什么』对峙，"
                + "他在周旋中完成记录」——同一信息落点，戏是补出来的，不是改蓝图）；"
                + "\n2. 每条对话承载事件写明**谁对谁、围绕什么分歧**，人物一律用**全名**（代词不计入校验）；"
                + "\n3. 把这 ≥2 条事件（transition 章 ≥1 条）**逐字复制**进对应章的 dialogueScenes 字段；"
                + "\n4. 非 transition 章单人事件不得过半——主角需要「想明白一件事」时，让它在对话中发生；"
                + "\n5. 严禁用寒暄与注水凑对话事件——单场景内反复确认已知状态的对话会被【注水反馈】驳回；"
                + "\n6. 重新输出**完整**计划（章数不变）。";
    }

    /** 声明 → 事件定位：归一化后互为包含（容忍前后缀差），返回首个命中的事件下标，无命中 -1 */
    private static int matchEventIndex(List<String> events, String declared) {
        String d = normalizeAdvance(declared);
        if (d.length() < DIALOGUE_DECLARATION_MIN_CHARS) {
            return -1;
        }
        for (int i = 0; i < events.size(); i++) {
            String e = normalizeAdvance(events.get(i));
            if (e.length() < 4) {
                continue;
            }
            if (e.contains(d) || d.contains(e)) {
                return i;
            }
        }
        return -1;
    }

    /** 人名池：账本名册 ∪ 本章 characters，按归一化去重（两处来源任一为 null 安全） */
    private static List<String> namePool(List<String> rosterNames, List<String> characters) {
        Set<String> seen = new LinkedHashSet<>();
        appendNames(seen, rosterNames);
        appendNames(seen, characters);
        return new ArrayList<>(seen);
    }

    private static void appendNames(Set<String> seen, List<String> names) {
        if (names == null) {
            return;
        }
        for (String name : names) {
            if (StringUtils.isNotBlank(name)) {
                seen.add(normalizeAdvance(name));
            }
        }
    }

    /** 事件文本中出现的不同人名个数（归一化包含判定；空名已在上游过滤） */
    private static int countNames(String text, List<String> pool) {
        String t = normalizeAdvance(text);
        int count = 0;
        for (String name : pool) {
            if (!name.isEmpty() && t.contains(name)) {
                count++;
            }
        }
        return count;
    }
}
