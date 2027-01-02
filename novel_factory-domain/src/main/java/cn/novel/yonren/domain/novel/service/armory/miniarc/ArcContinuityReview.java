package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.ArcFactChange;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.BibleFact;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** 只给复盘记录提供有出处的差异线索。提及、对话、比喻均不能证明人物归属或状态变化。 */
public final class ArcContinuityReview {
    private ArcContinuityReview() {}

    public record Observation(String topic, String prior, Integer chapter, Integer paragraph, String quote, String reason) {}

    private static final Pattern CHILD_AGE = Pattern.compile(
            "(?:[一二三四五六七八九十两]{1,3}|\\d{1,2})周?岁(?:的?孩子|的?小孩)|[他她](?:才|刚|已|今年)?[一二三四五六七八九十两\\d]{1,3}周?岁");
    private static final Pattern SCHOOL = Pattern.compile(
            "(?:^|[，。！？])([\\p{IsHan}]{2,10}?(?:小学|中学|高中|大学))(?=放假|放了假|开学|停课)");
    private static final Pattern WEEK_DATE = Pattern.compile(
            "(?:本周|星期|礼拜|周)[一二三四五六日天][（(， ]{0,2}\\d{1,2}月\\d{1,2}[日号]");
    private static final Pattern WEEKEND = Pattern.compile("(?:周末|(?:周|星期|礼拜)[六日天])");
    private static final Pattern YEAR = Pattern.compile("(?<!\\d)(\\d{4})年");

    public static List<Observation> observe(MiniArcPlannerService.ArcContext arc, String name,
                                            HistoryManuscriptLookupService lookup,
                                            List<MiniArcSplitter.ChapterSlice> slices, List<ArcFactChange> changes) {
        List<Observation> result = new ArrayList<>();
        int start = slices.get(0).chapterNo();
        String age = arc.characters().ageNote();
        if (MiniArcClock.extractAgeFromPhrase(age) == null) age = null;
        String school = StringUtils.defaultIfBlank(arc.characters().school(), arc.schoolHistory());
        var clock = arc.clock();
        Pattern enrollment = clock.growthGradeLevel() == null || StringUtils.isBlank(name) ? null
                : Pattern.compile(Pattern.quote(name) + "(?:已经|现在|今年|刚)?(?:在读|就读|上|读|升入|升到|升上)了?(?:"
                        + MiniArcClock.EXPLICIT_STAGE_GRADE.pattern() + ")");
        for (var slice : slices) {
            for (var p : MiniArcSplitter.paragraphs(slice.content())) {
                String text = p.text();
                int ch = slice.chapterNo();
                var child = CHILD_AGE.matcher(text);
                if (child.find()) {
                    if (age == null) age = previous(lookup, start, CHILD_AGE);
                    var value = MiniArcClock.extractAgeFromPhrase(child.group());
                    if (!age.isBlank() && value != null && !value.equals(MiniArcClock.extractAgeFromPhrase(age))) {
                        result.add(new Observation("年龄", age, ch, p.number(), near(text, child.start()),
                                "核对是否同一人物、比喻或已有时间过渡"));
                    }
                }
                var found = SCHOOL.matcher(text);
                if (found.find() && !school.contains(found.group(1))) {
                    result.add(new Observation("学校", school, ch, p.number(), near(text, found.start(1)),
                            "学校事件，学籍归属不明"));
                }
                var date = WEEK_DATE.matcher(text);
                if (date.find()) {
                    String weekend = previous(lookup, start, WEEKEND);
                    if (!weekend.isEmpty()) result.add(new Observation("日期", weekend, ch, p.number(),
                            near(text, date.start()), "对照已写周末核实月日与星期，年份未推算"));
                }
                var year = YEAR.matcher(text);
                if (clock.trustedYear() != null && year.find() && Integer.parseInt(year.group(1)) < clock.trustedYear()) {
                    result.add(new Observation("年份", clock.trustedAnchor(), ch, p.number(), near(text, year.start()),
                            "早于已写年份，核对是否回忆"));
                }
                if (enrollment != null) {
                    var match = enrollment.matcher(text);
                    if (!match.find()) continue;
                    var grade = MiniArcClock.parseSchoolGradeLevel(text.substring(match.start()));
                    if (grade != null && !grade.equals(clock.growthGradeLevel())) {
                        result.add(new Observation("年级", clock.growthState(), ch, p.number(), near(text, match.start()),
                                "年级有变化，核对是否已写升学过渡"));
                    }
                }
            }
        }
        if (changes != null) for (var change : changes) {
            if (!BibleFact.STATUS_PENDING_REVIEW.equals(change.getStatus())) continue;
            result.add(new Observation(change.getKey(), change.getCandidateFactId(), change.getChapterNo(),
                    change.getParagraphStart(), change.getEvidence(), change.getReviewReason()));
        }
        return List.copyOf(result);
    }

    private static String previous(HistoryManuscriptLookupService lookup, int start, Pattern pattern) {
        if (lookup == null) return "";
        for (int ch = start - 1; ch > 0; ch--) {
            var paragraphs = lookup.chapterParagraphs(ch);
            for (int i = paragraphs.size() - 1; i >= 0; i--) {
                var p = paragraphs.get(i);
                var match = pattern.matcher(p.text());
                if (match.find()) return ch + "." + p.number() + " " + near(p.text(), match.start());
            }
        }
        return "";
    }

    private static String near(String text, int pos) {
        return text.substring(Math.max(0, pos - 22), Math.min(text.length(), pos + 42));
    }
}
