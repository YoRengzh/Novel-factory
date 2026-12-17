package cn.novel.yonren.domain.novel.service.armory.quality;

import org.apache.commons.lang3.StringUtils;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class SuspenseLadderPolicy {

    private static final Pattern WIDTH_FORMS = Pattern.compile("\\p{InHalfwidthAndFullwidthForms}+");
    private static final Pattern WHITESPACE = Pattern.compile("(?U)\\s+");
    // 数字之间的标点可能是小数点或日期分隔符，不当作装饰剥离。
    private static final Pattern DECORATIVE_PUNCTUATION = Pattern.compile("(?<![0-9])\\p{P}|\\p{P}(?![0-9])");
    private static final String NUMBER = "[0-9零〇一二两三四五六七八九十百千万]+";
    // 裸数字只有短序号加明确分隔符才剥离；带标签的序号不受位数限制。
    private static final String LIST_NUMBER = "(?:[0-9]{1,2}|[一二三四五六七八九十]{1,3})";
    private static final Pattern ORDINAL_PREFIX = Pattern.compile(
            "^[\\s\"'“”‘’「」『』]*(?:(?:档位\\s*" + NUMBER + "|第\\s*" + NUMBER + "\\s*档(?:位)?)\\s*[:.、)]"
                    + "|\\(\\s*" + LIST_NUMBER + "\\s*\\)|\\[\\s*" + LIST_NUMBER + "\\s*\\]"
                    + "|" + LIST_NUMBER + "\\s*(?:[、。)]|[.:](?![0-9])))", Pattern.UNICODE_CHARACTER_CLASS);
    private static final String CHAPTER_NUMBER = "第?" + NUMBER;
    private static final String CHAPTER_SPAN = CHAPTER_NUMBER + "(?:章?(?:[-–—]+|[~〜至到])" + CHAPTER_NUMBER + ")?章";
    private static final Pattern CHAPTER_NOTE = Pattern.compile(
            "(?:\\(" + CHAPTER_SPAN + "\\)|\\[" + CHAPTER_SPAN + "\\]|【" + CHAPTER_SPAN + "】)\\p{P}*$");

    /** 缺少可核验章级细推进时的同档停留门槛；不是语义停滞判据。 */
    public static final int HOLD_LIMIT = 3;

    private static boolean transitionExempt(Beat beat, int trailingTransitionRun) {
        return beat.transition() && trailingTransitionRun == 1;
    }

    private SuspenseLadderPolicy() {
    }

    /** verifiedMainLineAdvance 仅由调用方完成蓝图对表、去标签去重后置为 true，不能由附加文本推断。 */
    public record Beat(int chapterNo, String rawBeat, boolean transition, boolean verifiedMainLineAdvance) {
        public Beat(int chapterNo, String rawBeat, boolean transition) {
            this(chapterNo, rawBeat, transition, false);
        }
    }

    /** 最长粗档停留段：仅作观测；达门槛不等于已经判定语义停滞。 */
    public record HoldRun(int length, int startChapterNo, int endChapterNo) {
        public boolean violated() {
            return length >= HOLD_LIMIT;
        }
    }

    /** 档位表可用（至少 2 档）——不足时所有校验与统计一律跳过，不得凭空判定 */
    public static boolean usable(List<String> ladder) {
        return ladder != null && ladder.size() >= 2;
    }

    public static List<String> violations(List<Beat> beats, List<String> ladder) {
        List<String> issues = new ArrayList<>();
        if (beats == null || beats.isEmpty() || !usable(ladder)) {
            return issues;
        }
        Integer prevIndex = null;
        int run = 0;
        int trailingTransitionRun = 0;
        boolean runFlagged = false;
        boolean runVerified = false;
        for (Beat beat : beats) {
            if (beat == null) {
                trailingTransitionRun = 0;
                continue;
            }
            int index = resolveIndex(beat.rawBeat(), ladder);
            if (index < 0) {
                issues.add("第 " + beat.chapterNo() + " 章未声明 suspenseBeat，或所填内容不是档位表原文");
                // 缺声明不计入停留链，避免把格式问题放大成推进问题；同时打断"连续过渡"计数
                trailingTransitionRun = 0;
                continue;
            }
            trailingTransitionRun = beat.transition() ? trailingTransitionRun + 1 : 0;
            if (prevIndex == null) {
                run = 1;
                runVerified = beat.verifiedMainLineAdvance();
            } else {
                if (index < prevIndex) {
                    issues.add("第 " + beat.chapterNo() + " 章**档位倒退**：" + brief(ladder.get(index))
                            + " ← 上一档 " + brief(ladder.get(prevIndex))
                            + "（「产生怀疑又被自我否定圆回」属于倒退，不是推进）");
                }
                boolean sameRung = index == prevIndex;
                run = sameRung ? run + 1 : 1;
                runVerified = sameRung ? runVerified && beat.verifiedMainLineAdvance()
                        : beat.verifiedMainLineAdvance();
                if (!sameRung) {
                    // 换档即换停留段，重新获得一次告警机会
                    runFlagged = false;
                }
            }
            // 同一停留段只报一次：回注给规划模型的信息要保持可读，重复告警只会稀释重点
            // 过渡章豁免已收紧为"段末恰好 1 章过渡"（见 transitionExempt）：连续 ≥2 章过渡照样报违规
            if (run >= HOLD_LIMIT && !runVerified
                    && !transitionExempt(beat, trailingTransitionRun) && !runFlagged) {
                issues.add("第 " + beat.chapterNo() + " 章起**主线原地风险**：已连续 " + run
                        + " 章停留在同一粗档位「" + brief(ladder.get(index))
                        + "」，且缺少与蓝图逐字对表、去标签后非重复的 mainLineAdvance；不能仅凭同档断言语义停滞"
                        + (beat.transition() ? "（且末尾连续 " + trailingTransitionRun
                        + " 章为过渡章，不是单章蓄势）" : ""));
                runFlagged = true;
            }
            prevIndex = index;
        }
        return issues;
    }

    public static HoldRun maxHold(List<Beat> beats, List<String> ladder) {
        HoldRun longest = new HoldRun(0, 0, 0);
        if (beats == null || beats.isEmpty() || !usable(ladder)) {
            return longest;
        }
        Integer prevIndex = null;
        int run = 0;
        int runStart = 0;
        int trailingTransitionRun = 0;
        for (Beat beat : beats) {
            if (beat == null) {
                trailingTransitionRun = 0;
                continue;
            }
            int index = resolveIndex(beat.rawBeat(), ladder);
            if (index < 0) {
                trailingTransitionRun = 0;
                continue;
            }
            trailingTransitionRun = beat.transition() ? trailingTransitionRun + 1 : 0;
            if (prevIndex != null && index == prevIndex) {
                run++;
            } else {
                run = 1;
                runStart = beat.chapterNo();
            }
            // 保留旧的过渡收尾统计口径；细推进豁免不改变粗档停留观测。
            if (!transitionExempt(beat, trailingTransitionRun) && run > longest.length()) {
                longest = new HoldRun(run, runStart, beat.chapterNo());
            }
            prevIndex = index;
        }
        return longest;
    }

    /** 先全表查唯一精确命中，再查唯一格式等价命中；不按前缀或包含关系猜档。 */
    public static int resolveIndex(String rawBeat, List<String> ladder) {
        if (StringUtils.isBlank(rawBeat) || ladder == null) {
            return -1;
        }
        int hit = -1;
        for (int i = 0; i < ladder.size(); i++) {
            if (rawBeat.equals(ladder.get(i))) {
                if (hit >= 0) {
                    return -1;
                }
                hit = i;
            }
        }
        if (hit >= 0) {
            return hit;
        }
        String normalized = normalizeBeat(rawBeat);
        if (normalized.isEmpty()) {
            return -1;
        }
        for (int i = 0; i < ladder.size(); i++) {
            if (normalized.equals(normalizeBeat(ladder.get(i)))) {
                if (hit >= 0) {
                    return -1;
                }
                hit = i;
            }
        }
        return hit;
    }

    /** 唯一定位时返回档位表原文（包括其格式），否则返回 null。 */
    public static String canonicalBeat(String rawBeat, List<String> ladder) {
        int index = resolveIndex(rawBeat, ladder);
        return index < 0 ? null : ladder.get(index);
    }

    private static String trimmed(String value) {
        return value == null ? "" : value.trim();
    }

    // ==================== 相邻章档位描述去重 ====================

    public static List<String> duplicateBeatViolations(List<Beat> beats) {
        List<String> issues = new ArrayList<>();
        if (beats == null || beats.size() < 2) {
            return issues;
        }
        String prev = null;
        int prevNo = 0;
        int run = 1;
        boolean runVerified = false;
        boolean runFlagged = false;
        for (Beat beat : beats) {
            if (beat == null) {
                continue;
            }
            String current = normalizeBeat(beat.rawBeat());
            if (current.isEmpty()) {
                prev = null;
                prevNo = 0;
                run = 1;
                runVerified = false;
                runFlagged = false;
                continue;
            }
            if (current.equals(prev)) {
                run++;
                runVerified &= beat.verifiedMainLineAdvance();
                // 已核验的独有细推进允许复用粗档原文；缺证据后仍须恢复告警。
                if (run >= 2 && !runVerified && !runFlagged) {
                    issues.add("第 " + prevNo + "–" + beat.chapterNo() + " 章的 suspenseBeat 去格式后**逐字相同**"
                            + "（「" + brief(current) + "」），且没有可核验的独有细推进。"
                            + "不同推进应写入 mainLineAdvance 并逐字取自蓝图，不要给 suspenseBeat 追加文字绕过去重");
                    runFlagged = true;
                }
            } else {
                prev = current;
                prevNo = beat.chapterNo();
                run = 1;
                runVerified = beat.verifiedMainLineAdvance();
                runFlagged = false;
            }
        }
        return issues;
    }

    /** 定档和相邻去重共用；仅去格式噪声，不剥正文数字或带内容的括注。 */
    private static String normalizeBeat(String rawBeat) {
        if (rawBeat == null) {
            return "";
        }
        String text = WIDTH_FORMS.matcher(rawBeat).replaceAll(match -> Matcher.quoteReplacement(
                Normalizer.normalize(match.group(), Normalizer.Form.NFKC)));
        text = ORDINAL_PREFIX.matcher(text).replaceFirst("");
        text = WHITESPACE.matcher(text).replaceAll("");
        text = CHAPTER_NOTE.matcher(text).replaceFirst("");
        return DECORATIVE_PUNCTUATION.matcher(text).replaceAll("");
    }

    /** 档位条目是"可观察表述"，可能较长，违规信息里截断以便阅读 */
    private static String brief(String value) {
        String text = trimmed(value);
        return text.length() <= 28 ? text : text.substring(0, 28) + "…";
    }
}
