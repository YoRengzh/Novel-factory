package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.BibleFact;
import org.apache.commons.lang3.StringUtils;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 动态事实生命周期规则器（纯函数、零模型调用）：
 * <ol>
 *   <li>解析稳定事项归属 {@code (subject, topic, exclusiveSlot)}，使同一事项换说法仍可定位原记录；</li>
 *   <li>仅对天然单值互斥的核心槽位（在读年级、在读学校、当前年龄、常驻住址、职业岗位）允许同主体自动演进替换，
 *       不同槽位（如在读学校 vs 在读年级）与不同主体绝不互相覆盖；</li>
 *   <li>非互斥槽位遇到“同主体、同类别、事项高度相近但漏填 ref”的新增写入时，判定为疑似冲突并转入
 *       {@link BibleFact#STATUS_PENDING_REVIEW} 待核态，既不静默覆盖旧记录也不直接污染有效记忆。</li>
 * </ol>
 */
public final class FactLifecyclePolicy {

    /** 同一主体在同一时刻只应有一个当前有效值的受控单值互斥槽位。 */
    public enum ExclusiveSlot {
        GRADE("在读年级"),
        SCHOOL("在读学校"),
        AGE("当前年龄"),
        RESIDENCE("常驻住址"),
        OCCUPATION("职业岗位");

        private final String canonicalTopic;

        ExclusiveSlot(String canonicalTopic) {
            this.canonicalTopic = canonicalTopic;
        }

        public String canonicalTopic() {
            return canonicalTopic;
        }
    }

    /** 事项归属解析结果。 */
    public record FactBinding(String subject, String topic, ExclusiveSlot exclusiveSlot) {
        public boolean hasSubject() {
            return StringUtils.isNotBlank(subject);
        }
    }

    private static final Pattern NON_SCHOOL_GRADE_CONTEXT = Pattern.compile(
            "竞赛|奥数|奥赛|题目|试题|试卷|习题|课本|教材|练习册|参考书|读物|组别|年级组");
    private static final Pattern GRADE_TOPIC = Pattern.compile(
            "年级|学段|学籍|就读阶段|插班|升入|在读班级|所在班级|班级$");
    private static final Pattern SCHOOL_TOPIC = Pattern.compile(
            "学校|校名|就读学校|就读小学|就读中学|就读初中|就读高中|就读大学|所在小学|所在中学|转学|小学名|中学名");
    private static final Pattern AGE_TOPIC = Pattern.compile(
            "年龄|岁数|周岁|几岁");
    private static final Pattern SCHOOL_CLASS = Pattern.compile("[一二三四五六七八九十0-9][）)]?班|年级");
    private static final Pattern RESIDENCE_TOPIC = Pattern.compile(
            "住址|住所|居住地|常驻住址|现居|家住|新家|搬家|搬至|迁居|落脚处|住处");
    private static final Pattern RESIDENCE_EXCLUDE = Pattern.compile(
            "摆桌|单价|定价|房租|押金|租金|摊位|菜单|货架|门板");
    private static final Pattern OCCUPATION_TOPIC = Pattern.compile(
            "职业|就业状态|就业|工作岗位|职务|职位|营生|工种|身份职业|工作状态");
    private static final Pattern OCCUPATION_EXCLUDE = Pattern.compile(
            "定价|单价|计件|工价|工资|月薪|欠款|借款|存款|学费|分红");

    /** 常见后缀事项词（用于无分隔符的紧凑键拆出 subject 与 topic，按长到短排列）。 */
    private static final List<String> SUFFIX_TOPICS = List.of(
            "就读阶段", "就业状态", "工作状态", "工作岗位", "常驻住址", "在读年级", "在读学校", "就读年级", "就读学校",
            "就读小学", "就读中学", "当前年龄", "所在班级", "在读班级", "身份职业", "家庭住址", "现居住地",
            "居住地", "年龄差", "错题本", "计件价", "计件单价", "布料约定", "留货条件", "留货约定",
            "年级", "学段", "学籍", "学校", "校名", "小学", "中学", "班级", "年龄", "周岁", "岁数",
            "住址", "住所", "住处", "位置", "职业", "职务", "职位", "身份", "单价", "定价", "房租",
            "借款", "欠款", "约定", "承诺", "规矩", "关系", "摆桌");

    private static final Pattern KEY_SPLITTER = Pattern.compile("[·•—\\-：:/|｜]");
    private static final Pattern SUBJECT_NOISE = Pattern.compile("^(?:目前|当前|现在|原来|此前|新|旧)");
    private static final Pattern SUBJECT_TRAIL = Pattern.compile("(?:的|目前|当前|现在|一家|家里的)$");

    private FactLifecyclePolicy() {
    }

    /** 解析事实或变更的主体、规范事项和单值互斥槽位。 */
    public static FactBinding resolve(String key, String category, String value,
                                      String explicitSubject, String explicitTopic) {
        String cleanKey = StringUtils.trimToEmpty(key);
        String subject = normalizeSubject(explicitSubject);
        String rawTopic = StringUtils.trimToNull(explicitTopic);

        if (StringUtils.isBlank(subject) || StringUtils.isBlank(rawTopic)) {
            String[] split = splitSubjectAndTopic(cleanKey);
            if (StringUtils.isBlank(subject)) {
                subject = normalizeSubject(split[0]);
            }
            if (StringUtils.isBlank(rawTopic)) {
                rawTopic = StringUtils.trimToNull(split[1]);
            }
        }
        String topicForSlot = StringUtils.defaultIfBlank(rawTopic, cleanKey);
        ExclusiveSlot slot = detectExclusiveSlot(cleanKey, topicForSlot, category, value);
        String canonicalTopic = slot != null ? slot.canonicalTopic() : normalizeTopic(rawTopic, cleanKey);
        return new FactBinding(subject, canonicalTopic, slot);
    }

    public static FactBinding resolve(BibleFact fact) {
        if (fact == null) {
            return new FactBinding(null, null, null);
        }
        return resolve(fact.getKey(), fact.getCategory(), fact.getValue(), fact.getSubject(), fact.getTopic());
    }

    /** 判定受控单值互斥槽位；严格区分在读年级 vs 在读学校，排除非学籍语境与年龄差。 */
    static ExclusiveSlot detectExclusiveSlot(String key, String topic, String category, String value) {
        if (StringUtils.containsAny(key, "班级职务", "班级职位", "班干部", "班级岗位", "同桌", "同班同学")) {
            return null;
        }
        String probe = (StringUtils.defaultString(topic) + " " + StringUtils.defaultString(key)).strip();
        String cat = StringUtils.defaultIfBlank(category, "OTHER").trim().toUpperCase(Locale.ROOT);
        if ("AGREEMENT".equals(cat) || "ASSET".equals(cat) || "RELATION".equals(cat)) {
            return null;
        }
        if (StringUtils.isNotBlank(probe)) {
            if (AGE_TOPIC.matcher(probe).find() && !probe.contains("年龄差")) {
                return ExclusiveSlot.AGE;
            }
            if (SCHOOL_TOPIC.matcher(probe).find() && !NON_SCHOOL_GRADE_CONTEXT.matcher(probe).find()
                    && !GRADE_TOPIC.matcher(probe).find()) {
                return ExclusiveSlot.SCHOOL;
            }
            if (GRADE_TOPIC.matcher(probe).find() && !NON_SCHOOL_GRADE_CONTEXT.matcher(probe).find()) {
                return ExclusiveSlot.GRADE;
            }
            if (RESIDENCE_TOPIC.matcher(probe).find() && !RESIDENCE_EXCLUDE.matcher(probe).find()) {
                return ExclusiveSlot.RESIDENCE;
            }
            if (OCCUPATION_TOPIC.matcher(probe).find() && !OCCUPATION_EXCLUDE.matcher(probe).find()) {
                return ExclusiveSlot.OCCUPATION;
            }
        }
        // 兜底：IDENTITY 类别下键名未直写“年级”但值明确是学段（例如 key="陆瑾瑜学业"，value="小学三年级"）
        if ("IDENTITY".equals(cat) && StringUtils.isNotBlank(value)
                && !SCHOOL_TOPIC.matcher(probe).find()
                && !RESIDENCE_TOPIC.matcher(probe).find()
                && !OCCUPATION_TOPIC.matcher(probe).find()
                && !probe.contains("年龄差")
                && MiniArcClock.parseSchoolGradeLevel(value) != null
                && !NON_SCHOOL_GRADE_CONTEXT.matcher(probe).find()) {
            return ExclusiveSlot.GRADE;
        }
        return null;
    }

    /**
     * 在当前有效事实中查找同主体 + 同受控单值互斥槽位的唯一既有项。
     * 用于“同一事项换说法”且漏填 ref 时自动绑定回原 factId，使旧值退出有效记忆。
     */
    public static BibleFact findExclusiveMatch(Collection<BibleFact> activeFacts, FactBinding incoming) {
        if (activeFacts == null || activeFacts.isEmpty() || incoming == null
                || incoming.exclusiveSlot() == null || !incoming.hasSubject()) {
            return null;
        }
        BibleFact matched = null;
        for (BibleFact existing : activeFacts) {
            if (existing == null || !existing.isActive()) continue;
            FactBinding existingBinding = resolve(existing);
            if (existingBinding.exclusiveSlot() == incoming.exclusiveSlot()
                    && subjectsEquivalent(existingBinding.subject(), incoming.subject())) {
                if (matched == null || isNewer(existing, matched)) {
                    matched = existing;
                }
            }
        }
        return matched;
    }

    /**
     * 在非互斥槽位新增写入（ref 为空）时，检查是否存在“同主体、同类别、事项高度相近”的既有项。
     * 命中时不覆盖原记录，返回该既有项供上层将新写入标记为 {@link BibleFact#STATUS_PENDING_REVIEW} 待核。
     */
    public static BibleFact findAmbiguousCandidate(Collection<BibleFact> activeFacts,
                                                   String incomingKey, String incomingCategory,
                                                   String incomingValue, FactBinding incoming) {
        if (activeFacts == null || activeFacts.isEmpty() || incoming == null || StringUtils.isBlank(incomingKey)) {
            return null;
        }
        String cat = StringUtils.defaultIfBlank(incomingCategory, "OTHER").trim().toUpperCase(Locale.ROOT);
        // 约定类允许同一主体存在多条独立约定（含同键不同内容的周末安排等），绝不误判为待核冲突
        if ("AGREEMENT".equals(cat)) {
            return null;
        }
        String normIncomingKey = incomingKey.trim();
        String normIncomingTopic = normalizeForSimilarity(incoming.topic(), incoming.subject());
        if (normIncomingTopic.length() < 2) {
            return null;
        }

        BibleFact best = null;
        double bestSim = 0.0;
        for (BibleFact existing : activeFacts) {
            if (existing == null || !existing.isActive() || StringUtils.isBlank(existing.getFactId())) {
                continue;
            }
            String existingCat = StringUtils.defaultIfBlank(existing.getCategory(), "OTHER").trim().toUpperCase(Locale.ROOT);
            if (!cat.equals(existingCat)) {
                continue;
            }
            if (normIncomingKey.equals(StringUtils.trimToEmpty(existing.getKey()))) {
                // 同键且同值属于无变化重复，不同值但同主体同类别且漏 ref 则视为疑似覆盖待核
                if (StringUtils.equals(StringUtils.trimToEmpty(incomingValue), StringUtils.trimToEmpty(existing.getValue()))) {
                    continue;
                }
                return existing;
            }
            FactBinding existingBinding = resolve(existing);
            // 明确属于不同受控槽位的绝不视为疑似同事项
            if (incoming.exclusiveSlot() != null && existingBinding.exclusiveSlot() != null
                    && incoming.exclusiveSlot() != existingBinding.exclusiveSlot()) {
                continue;
            }
            if (!incoming.hasSubject() || !existingBinding.hasSubject()
                    || !subjectsEquivalent(incoming.subject(), existingBinding.subject())) {
                continue;
            }
            String existingTopic = normalizeForSimilarity(existingBinding.topic(), existingBinding.subject());
            if (existingTopic.length() < 2) {
                continue;
            }
            double sim = topicSimilarity(normIncomingTopic, existingTopic);
            if (sim >= 0.50 && sim > bestSim) {
                bestSim = sim;
                best = existing;
            }
        }
        return best;
    }

    /**
     * 判断旧项是否因“同主体 + 受控单值槽位变化线索”或“主体出现在本幕正文”而应被带入整理候选 B 表，
     * 解决正文换说法（例如旧项叫“二年级插班生”，正文写“开学升三年级”）导致旧项落选 B 表的问题。
     */
    public static boolean shouldRecallForSummary(BibleFact fact, String rawArcText) {
        if (fact == null || !fact.isActive() || StringUtils.isBlank(rawArcText)) {
            return false;
        }
        FactBinding binding = resolve(fact);
        if (binding.exclusiveSlot() == null || !binding.hasSubject()) {
            return false;
        }
        if (!rawArcText.contains(binding.subject())) {
            return false;
        }
        return switch (binding.exclusiveSlot()) {
            case GRADE -> GRADE_TOPIC.matcher(rawArcText).find()
                    || StringUtils.containsAny(rawArcText, "开学", "升学", "跳级", "转班", "留级");
            case SCHOOL -> SCHOOL_TOPIC.matcher(rawArcText).find()
                    || StringUtils.containsAny(rawArcText, "小学", "中学", "初中", "高中", "大学", "报名", "入学");
            case AGE -> AGE_TOPIC.matcher(rawArcText).find()
                    || StringUtils.containsAny(rawArcText, "岁", "生日");
            case RESIDENCE -> RESIDENCE_TOPIC.matcher(rawArcText).find()
                    || StringUtils.containsAny(rawArcText, "搬", "迁", "过户", "新房", "新屋", "门面");
            case OCCUPATION -> OCCUPATION_TOPIC.matcher(rawArcText).find()
                    || StringUtils.containsAny(rawArcText, "下岗", "进厂", "开铺", "入职", "辞职", "调任");
        };
    }

    /** 判断显式 ref 更新时，模型提交的新 key 是否只是同义重述而本质仍属同一事项，且未夹带污染前缀/注记。 */
    public static boolean isCompatibleExplicitRefRename(BibleFact target, String submittedKey,
                                                        String submittedSubject, String submittedTopic,
                                                        String submittedCategory, String submittedValue) {
        if (target == null || StringUtils.isBlank(submittedKey)) {
            return false;
        }
        String clean = submittedKey.trim();
        // 严格延续第 26 项与既有单测：拒绝多抄展示前缀“key：”或展示注记“（...，来源第X章）”
        if (clean.startsWith("key：") || clean.startsWith("key:")
                || clean.contains("来源第") || (clean.contains("（") && clean.contains("）") && !target.getKey().contains("（"))) {
            return false;
        }
        boolean sameKey = clean.equals(StringUtils.trimToEmpty(target.getKey()));
        FactBinding targetBinding = resolve(target);
        if (targetBinding.hasSubject() && StringUtils.isNotBlank(submittedSubject)
                && !subjectsEquivalent(targetBinding.subject(), submittedSubject)) {
            // 多方约定或物品可能按另一方表述。“的”前面也可能是整段动作，不能当作可靠人名。
            String party = submittedSubject.strip();
            return sameKey && targetBinding.exclusiveSlot() == null
                    && ("AGREEMENT".equalsIgnoreCase(target.getCategory()) || "ASSET".equalsIgnoreCase(target.getCategory()))
                    && party.length() >= 2 && clean.contains(party);
        }
        if (sameKey) {
            return true;
        }
        FactBinding submittedBinding = resolve(clean, StringUtils.defaultIfBlank(submittedCategory, target.getCategory()),
                submittedValue, submittedSubject, submittedTopic);
        return targetBinding.exclusiveSlot() != null
                && targetBinding.exclusiveSlot() == submittedBinding.exclusiveSlot()
                && targetBinding.hasSubject()
                && subjectsEquivalent(targetBinding.subject(), submittedBinding.subject());
    }

    /** 综合身份中的在读班级不能被一次活动的座位、资格等局部变化整体抹去。 */
    static boolean losesSchoolClass(BibleFact target, String value) {
        return "IDENTITY".equalsIgnoreCase(target.getCategory()) && target.getKey().endsWith("身份")
                && SCHOOL_CLASS.matcher(StringUtils.defaultString(target.getValue())).find()
                && !SCHOOL_CLASS.matcher(value).find()
                && !StringUtils.containsAny(value, "毕业", "转学", "退学", "休学");
    }

    static boolean subjectsEquivalent(String a, String b) {
        String na = normalizeSubject(a);
        String nb = normalizeSubject(b);
        return StringUtils.isNotBlank(na) && na.equals(nb);
    }

    private static boolean isNewer(BibleFact a, BibleFact b) {
        int chA = a.getChapterNo() == null ? 0 : a.getChapterNo();
        int chB = b.getChapterNo() == null ? 0 : b.getChapterNo();
        return chA >= chB;
    }

    private static String[] splitSubjectAndTopic(String key) {
        if (StringUtils.isBlank(key)) {
            return new String[]{null, null};
        }
        // 1. “主体 + 的 + 事项”
        int deIdx = key.indexOf('的');
        if (deIdx >= 2 && deIdx <= 8 && deIdx < key.length() - 1) {
            return new String[]{key.substring(0, deIdx), key.substring(deIdx + 1)};
        }
        // 2. 分隔符：“陆瑾瑜-在读年级” / “陆瑾瑜·年级”
        var m = KEY_SPLITTER.matcher(key);
        if (m.find() && m.start() >= 2 && m.start() <= 8 && m.end() < key.length()) {
            return new String[]{key.substring(0, m.start()), key.substring(m.end())};
        }
        // 3. 紧凑后缀匹配：“陆瑾瑜年级” / “陆家住址” / “陆建军就业状态”
        for (String suffix : SUFFIX_TOPICS) {
            if (key.endsWith(suffix) && key.length() > suffix.length()) {
                String prefix = key.substring(0, key.length() - suffix.length()).strip();
                if (prefix.length() >= 2 && prefix.length() <= 8) {
                    return new String[]{prefix, suffix};
                }
            }
        }
        return new String[]{null, key};
    }

    private static String normalizeSubject(String raw) {
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        String s = raw.strip();
        s = SUBJECT_NOISE.matcher(s).replaceFirst("");
        s = SUBJECT_TRAIL.matcher(s).replaceFirst("").strip();
        if (s.length() < 2 || s.length() > 10) {
            return null;
        }
        return s;
    }

    private static String normalizeTopic(String rawTopic, String fallbackKey) {
        String t = StringUtils.defaultIfBlank(rawTopic, fallbackKey);
        return StringUtils.isBlank(t) ? null : t.strip();
    }

    private static String normalizeForSimilarity(String topic, String subject) {
        String s = StringUtils.defaultString(topic).strip();
        if (StringUtils.isNotBlank(subject)) {
            s = s.replace(subject, "");
        }
        return s.replaceAll("[\\s，,。；;：:（）()\\[\\]·—\\-的]", "");
    }

    private static double topicSimilarity(String a, String b) {
        if (a.equals(b)) return 1.0;
        String shorter = a.length() <= b.length() ? a : b;
        String longer = a.length() <= b.length() ? b : a;
        if (shorter.length() >= 2 && (longer.contains(shorter) || isOrderedSubsequence(shorter, longer))) {
            double ratio = (double) shorter.length() / longer.length();
            if (ratio >= 0.65) {
                return 0.75;
            }
            if (longer.contains(shorter) && ratio >= 0.50) {
                return 0.70;
            }
        }
        Set<String> ga = bigrams(a);
        Set<String> gb = bigrams(b);
        if (ga.isEmpty() || gb.isEmpty()) return 0.0;
        int inter = 0;
        for (String g : ga) {
            if (gb.contains(g)) inter++;
        }
        int union = ga.size() + gb.size() - inter;
        return union == 0 ? 0.0 : (double) inter / union;
    }

    private static boolean isOrderedSubsequence(String shorter, String longer) {
        int i = 0;
        for (int j = 0; j < longer.length() && i < shorter.length(); j++) {
            if (shorter.charAt(i) == longer.charAt(j)) {
                i++;
            }
        }
        return i == shorter.length();
    }

    private static Set<String> bigrams(String s) {
        Set<String> out = new LinkedHashSet<>();
        if (s.length() < 2) {
            if (!s.isEmpty()) out.add(s);
            return out;
        }
        for (int i = 0; i < s.length() - 1; i++) {
            out.add(s.substring(i, i + 2));
        }
        return out;
    }
}
