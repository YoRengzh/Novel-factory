package cn.novel.yonren.domain.novel.service.armory.quality;

import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 保守的软检查：重复的准备动作、具体对象、明确未推进三者同时成立，才提示复核。 */
public final class PlotStagnationPolicy {
    private static final Pattern ACTION = Pattern.compile(
            "核对|核实|核查|复核|查验|查证|检查|确认|打听|询问|追问|盘点|清点|商议|商量|讨论|筹备|准备");
    private static final Pattern LEADING_OBJECT = Pattern.compile(
            "^(?:了|过)?(?:一下|一遍)?\\s*(?:(?:同一|这一|那一|这|那|该)(?:张|份|件|桩|宗|枚|项|批|口|笔|个)?)?\\s*[「『“《]?");
    private static final Pattern OBJECT_END = Pattern.compile(
            "[\\p{P}\\s]|的(?:事情|事宜|情况|手续细节)|(?:后)?(?:但|却|仍|尚|还没|没有|未能|未获|只好|暂缓|并|留到|拖到|推到|是否)");
    // 只识别有明确事务/物件类型的动作宾语；不能把人名、场所和泛词的重合当成同一件事。
    private static final Pattern OBJECT_TYPE = Pattern.compile(
            "(?:报名|申请|审批|名额|资格|手续|期限|协议|单|单据|票据|清单|表|名单|回执|副本|底稿|印章|账册|账簿|账本|账页|"
                    + "钥匙|铁盒|铜匣|木匣|信物|封印|丹方|阵盘|阵眼|剑谱|灵石|书信|文件|案卷|证词|证件|监控|线索)$");
    private static final Set<String> GENERIC_OBJECTS = Set.of("线索", "文件", "手续", "申请", "审批", "协议", "报名", "资格", "名额");
    private static final Pattern OBJECT = Pattern.compile("[\\p{IsHan}A-Za-z0-9]{2,20}");
    private static final Pattern SENTENCES = Pattern.compile("[。！？；!?;\\r\\n]+");
    private static final Pattern NO_PROGRESS = Pattern.compile(
            "(?:(?:仍(?:旧|然)?|尚|一直|始终|迟迟|还)?(?:未能|未获|未|没能|没有|没))(?:能|有|任何|新的?|实质)*"
                    + "(?:结果|结论|进展|定论|下文|查清|查明|查实|证实|确认|核实|办妥|办结|签字|签批|敲定|谈妥|结案|过审|获批|交割|交付|展开|落地|报成|落定|落实|完成|决定)"
                    + "|(?:仍|尚|还|暂无|毫无|无)(?:无)?(?:结果|结论|定论|进展|下文)"
                    + "|(?:留到|拖到|推到|挪到)(?:明天|次日|翌日)再");
    private static final Pattern CHANGE = Pattern.compile(
            "办妥|办结|结案|落定|签字|签批|签约|签订|盖章|收讫|交回|交付|交割|交还|递交|提交|受理|"
                    + "获批|获准|破获|退款|退回|驳回|拒绝|撤回|中止|终止|取消|退场|放弃|选定|敲定|谈妥|达成|"
                    + "拿到|领到|找到|查出|查明|查清|查实|认出|确认了|锁定|排除|发现|证实|证伪|揭开|拆穿|识破|"
                    + "倒戈|背叛|决裂|拒付|失踪|袭击|受伤|被捕|碎裂|调包|掉包|截走|失窃|逃脱|突破|破境|觉醒|新证据|新证人|"
                    + "让步|改口|改成|改为|降到|降至|涨到|涨至|撤销|作废|兑付|赔付|撕毁");
    private static final Pattern NEGATED = Pattern.compile(
            "(?:未|没有|没|无法|不能|没能|无|尚待)(?:能|获|来得及|正式|实际|当场|最终|成功)?$");

    private PlotStagnationPolicy() {
    }

    private record Topic(String action, String object) { }

    private record Observation(Topic topic, boolean executed) { }

    public record Finding(int chapterNo, String action, String object, int executedPredecessors) {
        public String description() {
            String source = switch (executedPredecessors) {
                case 2 -> "实写摘要";
                case 1 -> "实写摘要及同段前序计划";
                default -> "同段前序计划（尚未实写）";
            };
            return "第 " + (chapterNo - 2) + "–" + (chapterNo - 1) + " 章的" + source
                    + "连续围绕「" + object + "」" + action + "而无明确结果；第 " + chapterNo + " 章又安排相同的未决动作。";
        }

        /** 与重规划文案分离，正文只按本章可实现的权威计划和实际前情接续。 */
        public String writingNotice() {
            return "本章若仍承接「" + object + "」，先看前章实际落点：已经做过的准备或查问不再重演。"
                    + "在既有场景及事实允许的范围内，写清当场可见的回应、后果或变化，不把等待再演一遍，不擅改计划或提前揭谜。";
        }
    }

    /** 实写只取紧邻段首的两章；之后只使用本段已经看过的计划。缺章、冲突版本和弱证据均打断链。 */
    public static List<Finding> checkStagnation(List<ChapterSummaryEntity> history, List<ChapterPlanItemEntity> segment) {
        if (segment == null || segment.isEmpty() || segment.get(0) == null || segment.get(0).getChapterNo() == null) {
            return List.of();
        }
        int start = segment.get(0).getChapterNo();
        Map<Integer, Observation> previous = new HashMap<>();
        if (history != null) {
            for (ChapterSummaryEntity summary : history) {
                Integer no = summary == null ? null : summary.getChapterNo();
                if (no != null && no > 0 && no >= start - 2 && no < start) {
                    Topic topic = previous.containsKey(no) ? null : writtenTopic(summary);
                    previous.put(no, new Observation(topic, true));
                }
            }
        }
        List<Finding> findings = new ArrayList<>();
        for (ChapterPlanItemEntity chapter : segment) {
            Integer no = chapter == null ? null : chapter.getChapterNo();
            if (no == null || no < start) {
                continue;
            }
            Topic topic = plannedTopic(chapter);
            Observation a = previous.get(no - 2);
            Observation b = previous.get(no - 1);
            if (topic != null && a != null && b != null && topic.equals(a.topic()) && topic.equals(b.topic())) {
                findings.add(new Finding(no, topic.action(), topic.object(), (a.executed() ? 1 : 0) + (b.executed() ? 1 : 0)));
            }
            previous.put(no, new Observation(topic, false));
        }
        return List.copyOf(findings);
    }

    private static Topic writtenTopic(ChapterSummaryEntity summary) {
        if (summary.isPartial() || (summary.getVerifiableDetails() != null
                && summary.getVerifiableDetails().stream().anyMatch(PlotStagnationPolicy::showsChange))) {
            return null;
        }
        return explicitPendingTopic(summary.getSummary());
    }

    private static Topic plannedTopic(ChapterPlanItemEntity chapter) {
        Topic known = null;
        if (chapter.getScenes() != null && !chapter.getScenes().isEmpty()) {
            for (ScenePlan scene : chapter.getScenes()) {
                Topic topic = scene == null ? null : plannedSceneTopic(scene);
                if (topic == null || (known != null && !known.equals(topic))) {
                    return null;
                }
                known = topic;
            }
        } else if (!Integer.valueOf(2).equals(chapter.getSchemaVersion()) && chapter.getKeyEvents() != null) {
            for (String event : chapter.getKeyEvents()) {
                Topic topic = explicitPendingTopic(event);
                if (topic == null || (known != null && !known.equals(topic))) {
                    return null;
                }
                known = topic;
            }
        }
        return known;
    }

    private static Topic plannedSceneTopic(ScenePlan scene) {
        String outcome = StringUtils.defaultString(scene.outcome());
        if (showsChange(outcome) || !NO_PROGRESS.matcher(outcome).find()) {
            return null;
        }
        if (scene.causality() != null && scene.causality().steps() != null
                && scene.causality().steps().stream().anyMatch(step ->
                        step != null && (showsChange(step.action()) || showsChange(step.response())))) {
            return null;
        }
        Set<Topic> topics = topics(scene.intention());
        topics.addAll(topics(outcome));
        return topics.size() == 1 ? topics.iterator().next() : null;
    }

    private static Topic explicitPendingTopic(String text) {
        if (StringUtils.isBlank(text) || showsChange(text)) {
            return null;
        }
        Set<Topic> topics = topics(text);
        if (topics.size() != 1) {
            return null;
        }
        Topic only = topics.iterator().next();
        for (String sentence : SENTENCES.split(text)) {
            var open = NO_PROGRESS.matcher(sentence);
            // 未决标记与动作-对象必须落在同一句，不拿同章其他事务的未决状态给它作证。
            if (open.find() && topics(sentence.substring(0, open.start())).contains(only)) {
                return only;
            }
        }
        return null;
    }

    private static Set<Topic> topics(String text) {
        Set<Topic> topics = new LinkedHashSet<>();
        if (StringUtils.isBlank(text)) {
            return topics;
        }
        var action = ACTION.matcher(text);
        while (action.find()) {
            if (negatedAt(text, action.start())) {
                continue;
            }
            String rest = LEADING_OBJECT.matcher(text.substring(action.end())).replaceFirst("");
            var end = OBJECT_END.matcher(rest);
            String object = end.find() ? rest.substring(0, end.start()) : rest;
            if (OBJECT.matcher(object).matches() && OBJECT_TYPE.matcher(object).find() && !GENERIC_OBJECTS.contains(object)) {
                topics.add(new Topic(actionGroup(action.group()), object));
            }
        }
        return topics;
    }

    private static String actionGroup(String action) {
        return switch (action) {
            case "打听", "询问", "追问" -> "查问";
            case "盘点", "清点" -> "盘点";
            case "商议", "商量", "讨论" -> "商议";
            case "筹备", "准备" -> "筹备";
            default -> "核查";
        };
    }

    private static boolean showsChange(String text) {
        if (StringUtils.isBlank(text)) {
            return false;
        }
        var matcher = CHANGE.matcher(text);
        while (matcher.find()) {
            if (!negatedAt(text, matcher.start())) {
                return true;
            }
        }
        return false;
    }

    private static boolean negatedAt(String text, int start) {
        return NEGATED.matcher(text.substring(Math.max(0, start - 8), start)).find();
    }
}
