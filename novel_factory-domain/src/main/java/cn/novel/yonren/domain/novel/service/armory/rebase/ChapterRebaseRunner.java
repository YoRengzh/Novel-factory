package cn.novel.yonren.domain.novel.service.armory.rebase;

import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterPlanItemEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.StoryContextEntity;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.domain.novel.model.valobj.rebase.RebaseRecord;
import cn.novel.yonren.domain.novel.service.armory.llm.LlmErrorClassifier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 观察式重基的执行入口：开关、落盘与主链隔离都收在这里。
 *
 * <p>只在 {@code story.rebase.mode=PROPOSE_ONLY} 时产生候选并写入 runDir/rebase/；
 * 无论候选结果如何，都返回原计划供调用方继续使用——本入口绝不切换正文任务。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChapterRebaseRunner {

    private static final int PREV_TAIL_CHARS = 600;

    private final ChapterRebaseService rebaseService;
    private final ChapterRebaseRecorder recorder;
    private final StoryProperties storyProperties;
    private final IStoryRepository storyRepository;
    private final Map<Path, AtomicInteger> proposalsByRun = new ConcurrentHashMap<>();

    /** 是否启用（供调用方在装配前短路，避免不必要的工作）。 */
    public boolean enabled() {
        return rebaseService.enabled();
    }

    /**
     * 生成候选并落盘，返回原计划（永不返回候选作为执行计划）。
     *
     * @return 本次候选记录；未启用、达本次运行配额上限或落盘失败时为 null
     */
    public RebaseRecord proposeOnly(StoryVO storyVO, ChapterPlanItemEntity item, List<ChapterSummaryEntity> summaries,
                                    StoryContextEntity story, Path storyDir, Path runDir) {
        if (!enabled() || item == null || storyDir == null || runDir == null
                || item.getSchemaVersion() == null || item.getSchemaVersion() != 2
                || item.getScenes() == null || item.getScenes().isEmpty()) {
            return null;
        }
        Path normalizedRun = runDir.toAbsolutePath().normalize();
        int maxProposals = storyProperties.getRebase() == null ? 0 : storyProperties.getRebase().getMaxProposals();
        if (maxProposals > 0 && !tryAcquireProposalSlot(normalizedRun, maxProposals)) {
            return null;
        }
        String previousTail = resolvePreviousTail(summaries, storyDir);
        RebaseRecord record;
        try {
            record = rebaseService.propose(storyVO, item, summaries, story, previousTail);
        } catch (Exception e) {
            LlmErrorClassifier.rethrowControlSignal(e);
            log.warn("第 {} 章重基候选异常，保留原计划：{}", item.getChapterNo(), e.getMessage());
            return null;
        }
        if (record != null) {
            recorder.record(storyDir, runDir, record);
        }
        return record;
    }

    public void releaseRun(Path runDir) {
        if (runDir != null) {
            proposalsByRun.remove(runDir.toAbsolutePath().normalize());
        }
    }

    private boolean tryAcquireProposalSlot(Path runDir, int maxProposals) {
        AtomicInteger count = proposalsByRun.computeIfAbsent(
                runDir.toAbsolutePath().normalize(), ignored -> new AtomicInteger(0));
        while (true) {
            int current = count.get();
            if (current >= maxProposals) {
                return false;
            }
            if (count.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    private String resolvePreviousTail(List<ChapterSummaryEntity> summaries, Path storyDir) {
        if (summaries == null || summaries.isEmpty()) {
            return null;
        }
        ChapterSummaryEntity latest = summaries.get(summaries.size() - 1);
        if (latest == null) {
            return null;
        }
        if (storyDir != null && latest.getChapterNo() != null) {
            try {
                ChapterContentEntity prev = storyRepository.readChapter(storyDir, latest.getChapterNo());
                if (prev != null && StringUtils.isNotBlank(prev.getContent())) {
                    String content = prev.getContent().stripTrailing();
                    return content.length() <= PREV_TAIL_CHARS
                            ? content
                            : content.substring(content.length() - PREV_TAIL_CHARS);
                }
            } catch (Exception e) {
                log.debug("读取第 {} 章结尾正文失败，降级使用摘要：{}", latest.getChapterNo(), e.getMessage());
            }
        }
        return latest.getSummary();
    }
}
