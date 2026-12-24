package cn.novel.yonren.domain.novel.service.armory.character;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.valobj.character.*;
import cn.novel.yonren.domain.novel.service.armory.factory.DefaultArmoryFactory;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 蓝图前冻结人物设计；普通续写继承激活引用，不逐章读取工作副本。 */
@Slf4j
@Service
public class CharacterProfilePlanningService {
    @Resource private IStoryRepository repository;
    @Resource private CharacterDecisionDesignService designer;

    public void ensure(ArmoryCommandEntity command, DefaultArmoryFactory.DynamicContext context) throws Exception {
        var story = command.getStoryContextEntity();
        CharacterDecisionDesignService.ensureRunning(context);
        var active = context.getStoryDir() == null ? null : repository.readActiveCharacterExecution(context.getStoryDir());
        if (story.getCharacterDepthSettings() == null && active != null) {
            story.setCharacterDepthSettings(active.settings());
            story.setCharacterDepthMode(active.settings().mode());
            story.setCharacterDecisionProfiles(active.profiles());
        }
        String mode = CharacterDepthSettings.mode(story);
        if ("OFF".equals(mode)) return;
        if (context.getChapterOffset() > 0 && story.getStoryAuthoring() != null
                && story.getStoryAuthoring().characterExecution() == null && story.getCharacterDepthSettings() == null) {
            log.warn("人物设计LEGACY_APPLY：沿历史最小模式，需作者在书内明确保存新版模式");
            return;
        }
        if (story.getCharacterDepthSettings() == null) story.setCharacterDepthSettings(CharacterDepthSettings.defaults(mode));
        if ("OBSERVE".equals(mode)) {
            log.info("人物深度OBSERVE：不建卡、不改变规划与正文；策略{}", story.getCharacterDepthSettings().policyVersion());
            return;
        }
        boolean newApply = context.getChapterOffset() == 0 && active == null && story.getStoryAuthoring() == null;
        if (story.getCharacterDecisionProfiles() != null) {
            CharacterDecisionProfileService.validatePersisted(story.getCharacterDecisionProfiles());
            if (newApply) requireAppliedProfile(story.getCharacterDecisionProfiles(),
                    protagonistName(story.getProtagonist(), story.getOutline()));
            log.info("人物设计沿冻结档案{}", story.getCharacterDecisionProfiles().revision());
            return;
        }
        // 历史冻结的无卡 APPLY 也是原有执行依据，不因再次经过节点而补建或改版。
        if (!newApply) return;
        String protagonist = protagonistName(story.getProtagonist(), story.getOutline());
        if (protagonist == null) throw new IllegalArgumentException("新建 APPLY 需要唯一明确的主角姓名，请在主人公中写“姓名：…”");
        List<String> names = coreNames(story.getProtagonist(), story.getCharacterProfiles(), story.getOutline(),
                story.getCharacterDepthSettings().maxNewProfilesPerPass());
        var designed = designer.design(command, context, names);
        CharacterDecisionDesignService.ensureRunning(context);
        var drafts = CharacterDecisionProfileService.draft(designed.profiles());
        if (drafts.isEmpty() || drafts.stream().anyMatch(profile -> !names.contains(profile.displayName())
                || CharacterDecisionProfileService.fieldEntries(profile).isEmpty())
                || drafts.stream().noneMatch(profile -> protagonist.equals(profile.displayName()))) {
            throw new IllegalStateException("新建 APPLY 人物建档失败：未生成主角的有效决策卡（" + designed.diagnostic() + "），已停止蓝图与正文生成");
        }
        var profiles = CharacterDecisionProfileService.adoptAuto(null, drafts, context.getChapterOffset() + 1);
        requireAppliedProfile(profiles, protagonist);
        story.setCharacterDecisionProfiles(profiles);
        if (context.getStoryDir() == null) context.setStoryDir(repository.createStoryDirectory());
        repository.writeStoryBible(context.getStoryDir(), command);
        repository.writeActiveCharacterExecution(context.getStoryDir(), CharacterExecutionContext.from(story));
        if (context.getJob() != null) context.getJob().setStoryDirName(context.getStoryDir().getFileName().toString());
        log.info("人物设计{}：模式{}，策略{}，档案{}，生效章{}", designed.diagnostic(), mode,
                story.getCharacterDepthSettings().policyVersion(), profiles == null ? "NO_PROFILES" : profiles.revision(), context.getChapterOffset() + 1);
    }

    private static final Set<String> NON_NAMES = Set.of("主角", "主人公", "男主", "女主", "男主角", "女主角",
            "姓名", "名字", "身份", "能力", "性格", "年龄", "背景", "职业", "设定", "人物", "事实", "组织", "势力",
            "宗门", "修为", "能力等级", "外门弟子", "普通弟子", "普通职员", "普通人", "年轻人", "同伴", "对手", "导师",
            "反派", "配角", "路人", "学生", "职员", "一个人", "某人", "未知", "未定", "待定", "暂无", "无", "没有",
            "name", "identity", "role", "age", "personality", "ability", "background", "occupation", "protagonist", "null");
    private static final Pattern NAME_LABEL = Pattern.compile("^(?:姓名|名字|主人公|主角|男主角|女主角|男主|女主|(?i:name|protagonist|main\\s+character|hero|heroine))\\s*[：:]\\s*(.*)$");
    private static final String PROTAGONIST_ROLE = "(?>主人公|[男女]主角|主角|[男女]主)";
    private static final String NAME_VERB = "(?>名叫|名为|叫做|叫作|叫)";
    private static final String OUTLINE_CLAUSE_START = "(?:^|[\\r\\n。！？!?；;])\\h*";
    private static final Pattern CHINESE_OUTLINE_DECLARATION = Pattern.compile(OUTLINE_CLAUSE_START
            + PROTAGONIST_ROLE + "\\h*([：:]|" + NAME_VERB + ")\\h*([^，,。！？!?；;：:（(\\r\\n]+)");
    private static final Pattern NAME_BEFORE_SHI = Pattern.compile("^([\\p{IsHan}]{2,6}?)\\h*是\\h*(?=\\S)");
    private static final Pattern NAME_BEFORE_WEI = Pattern.compile("^([\\p{IsHan}]{2,6}?)\\h*为\\h*(?=\\S)");
    private static final String QUOTE_PAIRS = "“”「」『』\"\"";
    private static final Pattern BARE_PROTAGONIST_PREFIX = Pattern.compile(
            "^" + PROTAGONIST_ROLE + "\\h*(?:[：:]\\h*([\\p{IsHan}]{2,6})"
                    + "|(?!叫|名叫|名为|是|为|的)([\\p{IsHan}]{2,4}))$");
    private static final Pattern PROTAGONIST_NAME_DECLARATION = Pattern.compile(
            "^" + PROTAGONIST_ROLE + "\\h*" + NAME_VERB + "\\h*(.+)$");
    private static final Pattern PROTAGONIST_DESCRIPTION = Pattern.compile(
            "^" + PROTAGONIST_ROLE + "\\h*(?:叫|名叫|名为|是|为|的)");

    /** 剥离“主角黎恩”“主人公：苏尘”之类无冒号/带冒号的称谓前缀，还原纯粹人名。 */
    public static String stripProtagonistPrefix(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.strip();
        var matcher = BARE_PROTAGONIST_PREFIX.matcher(trimmed);
        if (matcher.matches()) {
            String candidate = matcher.group(1) == null ? matcher.group(2) : matcher.group(1);
            if (isName(candidate, matcher.group(1) != null)) {
                return candidate;
            }
        }
        return trimmed;
    }
    private static final List<Pattern> OUTLINE_NAMES = List.of(
            Pattern.compile(OUTLINE_CLAUSE_START + PROTAGONIST_ROLE
                    + "\\h*(?!叫|名叫|名为|是|为|的)([\\p{IsHan}]{2,6}?)\\h*[是为]\\h*(?=[\\p{IsHan}])"),
            Pattern.compile("(?:^|[\\r\\n.!?;])\\s*(?i:(?:the\\s+)?(?:protagonist|main\\s+character|hero|heroine))\\s*:\\s*([\\p{L}][\\p{L}\\p{M} .·’'-]{0,79}?)(?=\\s+(?i:is)\\b|\\s*[,.;:(\\r\\n]|\\s*$)"),
            Pattern.compile("(?:^|[\\r\\n.!?;])\\s*(?i:(?:the\\s+)?(?:protagonist|main\\s+character|hero|heroine))\\s+([\\p{L}][\\p{L}\\p{M} .·’'-]{0,79}?)\\s+(?i:is)\\b"));

    static List<String> coreNames(String protagonist, String facts, int limit) {
        return coreNames(protagonist, facts, null, limit);
    }

    private static final int OPENING_OUTLINE_WINDOW_CHARS = 800;
    /** 开篇大纲常以亲属/近身称谓代替全名（如「父母」「父亲」「师父」），据此提升对应角色的首轮建卡优先级。 */
    private static final List<String[]> ROLE_ALIAS_GROUPS = List.of(
            new String[]{"父亲", "父亲", "父母", "爹", "老爸", "爸爸"},
            new String[]{"母亲", "母亲", "父母", "娘", "老妈", "妈妈"},
            new String[]{"爷爷", "爷爷", "祖父", "爷奶"},
            new String[]{"奶奶", "奶奶", "祖母", "爷奶"},
            new String[]{"哥哥", "哥哥", "兄长"},
            new String[]{"姐姐", "姐姐", "阿姐"},
            new String[]{"弟弟", "弟弟"},
            new String[]{"妹妹", "妹妹"},
            new String[]{"师父", "师父", "师尊", "师傅"},
            new String[]{"青梅", "青梅", "竹马", "玩伴"}
    );

    static List<String> coreNames(String protagonist, String facts, String outline, int limit) {
        Set<String> names = new LinkedHashSet<>();
        String main = protagonistName(protagonist, outline);
        if (main != null) names.add(main);
        Map<String, String> declaredDescriptions = new LinkedHashMap<>();
        addDeclaredNames(names, facts, false, declaredDescriptions);
        if (limit <= 0) return List.of();
        if (names.size() <= limit || outline == null || outline.isBlank()) {
            return names.stream().limit(limit).toList();
        }
        String opening = outline.length() > OPENING_OUTLINE_WINDOW_CHARS
                ? outline.substring(0, OPENING_OUTLINE_WINDOW_CHARS) : outline;
        List<String> others = new ArrayList<>();
        for (String name : names) {
            if (!name.equals(main)) others.add(name);
        }
        Map<String, Integer> originalOrder = new LinkedHashMap<>();
        for (int i = 0; i < others.size(); i++) {
            originalOrder.put(others.get(i), i);
        }
        others.sort(Comparator
                .comparingInt((String n) -> openingRelevanceBucket(n, declaredDescriptions.get(n), opening))
                .thenComparingInt(n -> openingFirstPos(n, opening))
                .thenComparingInt(originalOrder::get));
        List<String> ordered = new ArrayList<>(Math.min(limit, names.size()));
        if (main != null) ordered.add(main);
        for (String name : others) {
            if (ordered.size() >= limit) break;
            ordered.add(name);
        }
        return List.copyOf(ordered);
    }

    /** 0=开篇大纲直接点名；1=开篇大纲提及对应近亲/近身称谓（如父母/父亲/师父）；2=其余按原序。 */
    private static int openingRelevanceBucket(String name, String description, String opening) {
        if (opening.contains(name)) return 0;
        if (description != null && !description.isBlank()) {
            for (String[] group : ROLE_ALIAS_GROUPS) {
                if (description.contains(group[0])) {
                    for (int i = 1; i < group.length; i++) {
                        if (opening.contains(group[i])) return 1;
                    }
                }
            }
        }
        return 2;
    }

    private static int openingFirstPos(String name, String opening) {
        int idx = opening.indexOf(name);
        return idx >= 0 ? idx : Integer.MAX_VALUE;
    }

    private static String protagonistName(String protagonist, String outline) {
        Set<String> declared = new LinkedHashSet<>();
        addDeclaredNames(declared, protagonist, true);
        Set<String> explicit = new LinkedHashSet<>();
        if (outline != null) {
            var named = CHINESE_OUTLINE_DECLARATION.matcher(outline);
            while (named.find()) {
                boolean explicitNameBoundary = !"：:".contains(named.group(1))
                        || named.end() < outline.length() && "，,；;：:（(".indexOf(outline.charAt(named.end())) >= 0;
                String name = outlineDeclaredName(named.group(2).strip(), explicitNameBoundary, declared);
                if (name != null) explicit.add(name);
            }
            for (Pattern pattern : OUTLINE_NAMES) {
                var matcher = pattern.matcher(outline);
                while (matcher.find()) if (isName(matcher.group(1).strip(), true)) explicit.add(matcher.group(1).strip());
            }
        }
        if (declared.size() > 1 || explicit.size() > 1 || !declared.isEmpty() && !explicit.isEmpty() && !declared.equals(explicit)) {
            throw new IllegalArgumentException("主角姓名存在歧义或与大纲冲突，请明确唯一姓名");
        }
        Set<String> selected = declared.isEmpty() ? explicit : declared;
        return selected.isEmpty() ? null : selected.iterator().next();
    }

    private static String outlineDeclaredName(String value, boolean delimited, Set<String> declared) {
        String quoted = quotedName(value);
        if (quoted != null) return isName(quoted, true) ? quoted : null;
        boolean wholeName = isName(value, true);
        var shi = NAME_BEFORE_SHI.matcher(value);
        boolean hasShiDescription = shi.find();
        if (wholeName && (declared.contains(value) || delimited && !hasShiDescription)) return value;
        for (String name : declared) {
            if (!value.startsWith(name)) continue;
            String after = value.substring(name.length()).stripLeading();
            if (after.length() > 1 && "是为".indexOf(after.charAt(0)) >= 0 && !after.substring(1).isBlank()) {
                return name;
            }
        }
        if (hasShiDescription && isName(shi.group(1), true)) return shi.group(1);
        var wei = NAME_BEFORE_WEI.matcher(value);
        if (wei.find() && isName(wei.group(1), true)) return wei.group(1);
        return wholeName ? value : null;
    }

    private static String quotedName(String value) {
        if (value.isEmpty()) return null;
        for (int i = 0; i < QUOTE_PAIRS.length(); i += 2) {
            if (value.charAt(0) == QUOTE_PAIRS.charAt(i)) {
                int end = value.indexOf(QUOTE_PAIRS.charAt(i + 1), 1);
                return end < 0 ? null : value.substring(1, end).strip();
            }
        }
        return null;
    }

    private static void addDeclaredNames(Set<String> names, String text, boolean protagonist) {
        addDeclaredNames(names, text, protagonist, null);
    }

    private static void addDeclaredNames(Set<String> names, String text, boolean protagonist,
                                         Map<String, String> descriptions) {
        if (text == null || text.isBlank()) return;
        boolean first = true;
        for (String part : text.split("[\\r\\n；;]+")) {
            String declaration = part.strip().replaceFirst("^(?:[-*•]|\\d+[.、)])\\s*", "");
            var label = NAME_LABEL.matcher(declaration);
            boolean labeled = label.matches();
            if (protagonist && !first && !labeled) continue;
            first = false;
            if (labeled) declaration = label.group(1);
            String prefix = declaration.split("[（(：:，,。.!！?？]", 2)[0].strip();
            boolean boundary = labeled || !prefix.equals(declaration);
            for (String name : prefix.split("、")) {
                String candidate = name.strip();
                if (protagonist && !labeled) {
                    var named = PROTAGONIST_NAME_DECLARATION.matcher(candidate);
                    if (named.matches()) {
                        String explicitName = outlineDeclaredName(named.group(1).strip(), true, Set.of());
                        if (explicitName != null) names.add(explicitName);
                        continue;
                    }
                    if (PROTAGONIST_DESCRIPTION.matcher(candidate).find()) continue;
                    candidate = stripProtagonistPrefix(candidate);
                }
                if (labeled) {
                    if (protagonist) {
                        String explicitName = outlineDeclaredName(candidate, boundary, Set.of());
                        if (explicitName != null) names.add(explicitName);
                        continue;
                    }
                    String quoted = quotedName(candidate);
                    if (quoted != null) candidate = quoted;
                }
                if (isName(candidate, boundary)) {
                    names.add(candidate);
                    if (descriptions != null) {
                        descriptions.putIfAbsent(candidate, declaration);
                    }
                }
            }
        }
    }

    private static boolean isName(String name, boolean explicit) {
        if (NON_NAMES.contains(name.toLowerCase(java.util.Locale.ROOT))) return false;
        return name.matches(explicit ? "[\\p{IsHan}]{2,6}" : "[\\p{IsHan}]{2,4}")
                || !name.matches(".*[\\p{IsHan}].*") && (explicit
                ? name.matches("[\\p{L}][\\p{L}\\p{M} .·’'-]{0,79}")
                : name.matches("\\p{Lu}[\\p{L}\\p{M}’'-]*(?:[ .·-]\\p{Lu}[\\p{L}\\p{M}’'-]*){0,5}"));
    }

    private static void requireAppliedProfile(CharacterDecisionProfileSet set, String protagonist) {
        if (protagonist == null) throw new IllegalArgumentException("新建 APPLY 需要唯一明确的主角姓名，请在主人公中写“姓名：…”");
        String normalizedName = stripProtagonistPrefix(protagonist);
        if (set.profiles().isEmpty() || set.profiles().stream().anyMatch(profile -> profile.adoption() == CharacterDecisionProfile.Adoption.DRAFT
                || CharacterDecisionProfileService.fieldEntries(profile).isEmpty())
                || set.profiles().stream().noneMatch(profile -> normalizedName.equals(stripProtagonistPrefix(profile.displayName())))) {
            throw new IllegalStateException("新建 APPLY 人物建档失败：需要已采纳且含有效字段的主角决策卡，已停止蓝图与正文生成");
        }
    }
}
