package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.quality.ForeshadowReplay;
import cn.novel.yonren.domain.novel.service.armory.quality.PlaceTrajectoryPolicy;
import cn.novel.yonren.types.enums.ChapterType;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 阶段节奏报告服务：阶段收束时的纯机械统计（字数/伏笔/账本变更），零 LLM 成本。
 * 报告写回蓝图的 stageReport 随 rolling-outline.json 落盘，并注入下一版蓝图生成 prompt，
 * 供下一阶段规划校准节奏（失衡即警示，不硬阻塞——弱信号不当闸门）
 */
@Service
public class StageReportService {

    /** 章均字数警示阈值：低于此值提示正文密度不足 */
    private static final int AVG_LENGTH_WARN_THRESHOLD = 1500;

    /**
     * 构建阶段节奏报告（纯函数）；区间内无正文且无摘要时返回 null
     */
    public String buildStageReport(StageBlueprintEntity stage,
                                   List<ChapterSummaryEntity> summaries,
                                   List<ChapterContentEntity> contents) {
        if (stage == null || stage.getStartChapter() == null || stage.getEndChapter() == null) {
            return null;
        }
        int start = stage.getStartChapter();
        int end = stage.getEndChapter();
        int expectedChapters = end - start + 1;
        if (expectedChapters <= 0) {
            return null;
        }
        Map<Integer, ChapterContentEntity> contentByChapter = indexContents(contents, start, end);
        Map<Integer, ChapterSummaryEntity> summaryByChapter = indexSummaries(summaries, start, end);
        if (contentByChapter.isEmpty() && summaryByChapter.isEmpty()) {
            return null;
        }
        List<ChapterSummaryEntity> stageSummaries = List.copyOf(summaryByChapter.values());

        int totalLength = 0;
        int lengthCoveredChapters = 0;
        int totalValidChars = 0;
        int validCharsCoveredChapters = 0;
        for (int ch = start; ch <= end; ch++) {
            ChapterSummaryEntity summary = summaryByChapter.get(ch);
            ChapterContentEntity content = contentByChapter.get(ch);
            Integer resolvedLength = resolveChapterLength(content, summary);
            if (resolvedLength != null) {
                totalLength += resolvedLength;
                lengthCoveredChapters++;
            }
            if (summary != null && summary.getValidChars() != null) {
                totalValidChars += summary.getValidChars();
                validCharsCoveredChapters++;
            }
        }
        int summaryCount = stageSummaries.size();
        boolean fullLengthCoverage = lengthCoveredChapters == expectedChapters;
        boolean fullSummaryCoverage = summaryCount == expectedChapters;
        int avgLength = lengthCoveredChapters > 0 ? totalLength / lengthCoveredChapters : 0;

        ForeshadowReplay.Projection projection = ForeshadowReplay.through(summaries, null, end);
        List<ForeshadowReplay.Line> foreshadows = projection.lines();
        long foreshadowNew = foreshadows.stream().filter(line -> line.planting().chapterNo() >= start).count();
        long foreshadowResolved = foreshadows.stream()
                .filter(line -> line.state() == ForeshadowReplay.State.DONE && line.payoffChapter() >= start).count();
        ForeshadowReplay.UnverifiedStats unverified = projection.unverifiedInRange(start, end);
        int characterUpdates = 0;
        int itemUpdates = 0;
        int factionUpdates = 0;
        for (ChapterSummaryEntity summary : stageSummaries) {
            characterUpdates += count(summary.getCharacterStates());
            itemUpdates += count(summary.getItemStates());
            factionUpdates += count(summary.getFactionStates());
        }

        StringBuilder sb = new StringBuilder();
        if (fullLengthCoverage) {
            sb.append("- 章节：第 ").append(start).append("-").append(end).append(" 章共 ")
                    .append(lengthCoveredChapters).append(" 章，合计 ").append(totalLength)
                    .append(" 字（章均 ").append(avgLength).append(" 字）");
            if (validCharsCoveredChapters == expectedChapters) {
                int avgValidChars = totalValidChars / validCharsCoveredChapters;
                sb.append("；有效字合计 ").append(totalValidChars).append(" 字（章均 ")
                        .append(avgValidChars).append(" 字）");
            }
            sb.append('\n');
        } else {
            sb.append("- 章节：第 ").append(start).append("-").append(end).append(" 章（已统计长度 ")
                    .append(lengthCoveredChapters).append("/").append(expectedChapters).append(" 章");
            if (lengthCoveredChapters > 0) {
                sb.append("，合计 ").append(totalLength).append(" 字，章均 ").append(avgLength).append(" 字");
            }
            if (validCharsCoveredChapters > 0) {
                sb.append("；有效字覆盖 ").append(validCharsCoveredChapters).append("/")
                        .append(expectedChapters).append(" 章合计 ").append(totalValidChars).append(" 字");
            }
            sb.append("，覆盖不足，暂不生成字数密度建议）\n");
        }
        sb.append("- 伏笔：新埋 ").append(foreshadowNew).append(" 条 / 回收 ").append(foreshadowResolved).append(" 条");
        if (unverified.distinctLines() > 0) {
            sb.append(" / 待核验回收 ").append(unverified.distinctLines()).append(" 条");
            if (unverified.allDisabledOrNoModel()) {
                sb.append("（裁决未启用）");
            }
        }
        sb.append('\n');
        sb.append("- 账本更新：角色 ").append(characterUpdates).append(" 项 / 物品 ").append(itemUpdates)
                .append(" 项 / 势力 ").append(factionUpdates).append(" 项\n");

        Map<String, Integer> placeFreq = new LinkedHashMap<>();
        for (ChapterSummaryEntity summary : stageSummaries) {
            String place = PlaceTrajectoryPolicy.placeOf(summary);
            if (StringUtils.isNotBlank(place)) {
                placeFreq.merge(place, 1, Integer::sum);
            }
        }
        int distinctPlaces = placeFreq.size();
        long transitionCount = stageSummaries.stream()
                .filter(s -> ChapterType.of(s.getChapterType()).isTransition()).count();
        if (summaryCount > 0) {
            if (distinctPlaces > 0) {
                sb.append("- 地点：本阶段出现 ").append(distinctPlaces).append(" 个不同地点（")
                        .append(String.format("%.2f", (double) distinctPlaces / summaryCount))
                        .append(" 个/章）；其中复用 ≥2 章的地点 ")
                        .append(placeFreq.values().stream().filter(v -> v >= 2).count()).append(" 个\n");
            }
            sb.append("- 章型：过渡章 ").append(transitionCount).append(" 章 / 共 ").append(summaryCount).append(" 章");
            if (!fullSummaryCoverage) {
                sb.append("（摘要覆盖 ").append(summaryCount).append("/").append(expectedChapters).append(" 章，暂不评估比例建议）");
            }
            sb.append('\n');
        }

        if (summaryCount > 0 && characterUpdates == 0) {
            sb.append("- 警示：本阶段角色账本零更新，剧情对格局推进不足。\n");
        }
        if (foreshadowNew > 0 && foreshadowResolved == 0) {
            if (unverified.distinctLines() > 0) {
                String reasonDesc = unverified.allDisabledOrNoModel() ? "裁决未启用" : "待复核";
                sb.append("- 说明：本阶段存在 ").append(unverified.distinctLines())
                        .append(" 条待核验回收候选（").append(reasonDesc)
                        .append("），暂不按“只埋未收”安排补戏。\n");
            } else {
                sb.append("- 警示：本阶段伏笔只埋未收，下一阶段需安排回收。\n");
            }
        }
        if (fullLengthCoverage && avgLength < AVG_LENGTH_WARN_THRESHOLD) {
            sb.append("- 警示：章均字数偏低，注意正文信息密度。\n");
        }
        if (fullSummaryCoverage && distinctPlaces >= summaryCount) {
            sb.append("- 警示：本阶段地点数 ≥ 章数（**每章都在换新场景**），空间感无法建立，")
                    .append("下一阶段必须显著回收地点、让同一地点连续承载多章。\n");
        }
        if (fullSummaryCoverage && transitionCount * 3 > summaryCount) {
            sb.append("- 警示：过渡章占比超过 1/3，节奏偏松，下一阶段应提高推进章比例。\n");
        }
        return sb.toString();
    }

    private static Integer resolveChapterLength(ChapterContentEntity content, ChapterSummaryEntity summary) {
        if (content != null && content.getContent() != null) {
            String expectedHash = summary == null ? null : StringUtils.trimToNull(summary.getManuscriptHash());
            if (expectedHash == null) {
                return content.getContent().length();
            }
            if (expectedHash.equals(ChapterManuscript.of(content).hash())) {
                return content.getContent().length();
            }
            return summary.getContentLength();
        }
        return summary == null ? null : summary.getContentLength();
    }

    private static Map<Integer, ChapterContentEntity> indexContents(List<ChapterContentEntity> contents, int start, int end) {
        Map<Integer, ChapterContentEntity> indexed = new TreeMap<>();
        if (contents == null) {
            return indexed;
        }
        for (ChapterContentEntity content : contents) {
            if (content == null || content.getChapterNo() == null) {
                continue;
            }
            int no = content.getChapterNo();
            if (no >= start && no <= end) {
                indexed.put(no, content);
            }
        }
        return indexed;
    }

    private static Map<Integer, ChapterSummaryEntity> indexSummaries(List<ChapterSummaryEntity> summaries, int start, int end) {
        Map<Integer, ChapterSummaryEntity> indexed = new TreeMap<>();
        if (summaries == null) {
            return indexed;
        }
        for (ChapterSummaryEntity summary : summaries) {
            if (summary == null || summary.getChapterNo() == null) {
                continue;
            }
            int no = summary.getChapterNo();
            if (no >= start && no <= end) {
                indexed.put(no, summary);
            }
        }
        return indexed;
    }

    private int count(List<?> values) {
        return values == null ? 0 : values.size();
    }
}
