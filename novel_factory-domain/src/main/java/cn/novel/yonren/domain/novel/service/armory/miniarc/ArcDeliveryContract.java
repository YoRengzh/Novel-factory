package cn.novel.yonren.domain.novel.service.armory.miniarc;

import cn.novel.yonren.domain.novel.model.entity.ArmoryCommandEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.CreativeNotes;
import cn.novel.yonren.domain.novel.service.armory.memory.OutlineSegmentParser;
import org.apache.commons.lang3.StringUtils;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 小幕的交付对象只取作者写前明示的要求。构想、切章、章名和实写摘要均不增加验收义务。 */
public record ArcDeliveryContract(int startChapter, List<String> requirements) {
    private static final Pattern REQUIRED = Pattern.compile("(?<![不无非])必须|务必|一定要|必写|须要|需要明确写出");
    private static final Pattern PROHIBITED = Pattern.compile("禁止|严禁|不得|不准|不许|切勿|不要|绝不|不能|不可");
    private static final Pattern CURRENT = Pattern.compile("本幕|这一幕|此幕|本章|这一章|本次");
    private static final Pattern LATER = Pattern.compile("下一幕|下幕|下章|下一章|后续章节|最终卷|大结局");

    public ArcDeliveryContract {
        requirements = List.copyOf(requirements);
    }

    public static ArcDeliveryContract freeze(ArmoryCommandEntity command, int startChapter, String outlineHint) {
        return freeze(command, startChapter, outlineHint, true);
    }

    public static ArcDeliveryContract freeze(ArmoryCommandEntity command, int startChapter,
                                             String outlineHint, boolean firstArcInBatch) {
        Set<String> targets = new LinkedHashSet<>();
        collect(targets, CreativeNotes.normalize(command.getCreativeNotes()), firstArcInBatch, "");
        var story = command.getStoryContextEntity();
        var active = story == null ? null : story.getStoryAuthoring();
        if (active != null) {
            for (var entry : active.entries()) {
                int from = Math.max(active.effectiveFromChapter(), entry.effectiveFromChapter());
                if (entry.operation() == StoryAuthoringSnapshot.Operation.FUTURE_INTENT && from <= startChapter) {
                    collect(targets, entry.after(), from == startChapter,
                            StringUtils.isBlank(entry.entityName()) ? "" : entry.entityName() + "：");
                }
            }
        }

        // 多章大纲中的远期目标不能提前变成本幕欠交。只取当前段，不能回落为完整的跨阶段大纲。
        String outline = outlineHint;
        if (StringUtils.isBlank(outline) && story != null
                && OutlineSegmentParser.parse(story.getChapterGoal()).isEmpty()) {
            outline = story.getChapterGoal();
        }
        if (StringUtils.isNotBlank(outline)) {
            var segments = OutlineSegmentParser.parse(outline);
            var current = segments.segmentFor(startChapter);
            boolean local = segments.isEmpty() ? startChapter == 1
                    : current != null && current.startChapter() == current.endChapter();
            collect(targets, outline, local, "");
        }
        return new ArcDeliveryContract(startChapter, List.copyOf(targets));
    }

    private static void collect(Set<String> targets, String source, boolean local, String prefix) {
        if (StringUtils.isBlank(source)) return;
        for (String raw : source.split("(?<=[。！？；!?;])|\\R")) {
            String sentence = raw.strip();
            if (sentence.isEmpty() || LATER.matcher(sentence).lookingAt()) continue;
            // 禁止项持续生效。肯定式的单次指令只在起始幕或明确限定本幕时核验。
            if (PROHIBITED.matcher(sentence).find()
                    || (local || CURRENT.matcher(sentence).find()) && REQUIRED.matcher(sentence).find()) {
                targets.add(prefix + sentence);
            }
        }
    }

    /** 每次重新投影，不向可变的章节兼容计划泄露冻结的目标。 */
    public ChapterPlanItemEntity plan() {
        return ChapterPlanItemEntity.builder().chapterNo(startChapter).title("整幕交付")
                .goal(String.join("\n", requirements)).keyEvents(requirements).build();
    }

    /** 按最终章序合并，各章正文无额外正文标记。标题携带各章版本指纹，章界或标题变化也使旧报告失效。 */
    public ChapterManuscript manuscript(List<ChapterContentEntity> chapters) {
        if (chapters.isEmpty()) throw new IllegalArgumentException("整幕交付缺少正文");
        List<ChapterManuscript> parts = chapters.stream().map(ChapterManuscript::of).toList();
        for (int i = 0; i < parts.size(); i++) {
            if (parts.get(i).chapterNo() != startChapter + i) throw new IllegalArgumentException("整幕交付章号不连续");
        }
        if (parts.size() == 1) return parts.get(0);
        String versions = parts.stream().map(ChapterManuscript::hash).collect(Collectors.joining("\n"));
        return new ChapterManuscript(startChapter, "整幕-" + ChapterManuscript.digest(versions),
                parts.stream().map(ChapterManuscript::content).collect(Collectors.joining("\n\n")));
    }
}
