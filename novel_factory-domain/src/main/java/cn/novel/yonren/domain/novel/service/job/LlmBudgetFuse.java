package cn.novel.yonren.domain.novel.service.job;

import cn.novel.yonren.domain.novel.config.StoryProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * LLM 预算熔断（防失控 job 烧钱）：网关在每次 usage 记账时上报本调用 token 数，
 * 流水按作业计数，触发熔断时计入同一次手动提交下所有前序自动批次。
 * 阈值来自 story.budget（warn/hard 任一为 null 即关闭对应档位；两者均 null 时整体禁用）。
 * 新的手动提交开启独立预算，usage 流水仍按 jobId 归因。
 */
@Service
@Slf4j
public class LlmBudgetFuse {

    private final StoryProperties storyProperties;
    private final JobRegistry jobRegistry;

    public LlmBudgetFuse(StoryProperties storyProperties, JobRegistry jobRegistry) {
        this.storyProperties = storyProperties;
        this.jobRegistry = jobRegistry;
    }

    /**
     * 网关逐调用上报（成功与失败路径均可调用）：jobId 缺失（同步调试路径无 MDC）或 token 缺失时忽略；
     * 任何异常自吞，绝不反噬调用链
     */
    public void record(String jobId, Long totalTokens) {
        try {
            if (jobId == null || totalTokens == null || totalTokens <= 0) {
                return;
            }
            // 用量观测与预算开关解耦：即使未配置熔断阈值，也必须累计真实 token。
            GenerationJob job = jobRegistry.get(jobId);
            if (job == null) return;
            long total = job.addTokens(totalTokens);

            StoryProperties.BudgetProperties budget = storyProperties.getBudget();
            if (budget == null
                    || (budget.getWarnTotalTokens() == null && budget.getHardTotalTokens() == null)) {
                return;
            }
            if (budget.getHardTotalTokens() != null && total >= budget.getHardTotalTokens()) {
                if (job.requestBudgetExceeded()) {
                    log.error("作业 {} 预算熔断：含前序批次累计 token {} 达硬上限 {}，停止生成"
                            + "（已完成章节均已通过逐章检查点落盘，可 resume 续写）",
                            jobId, total, budget.getHardTotalTokens());
                }
            } else if (budget.getWarnTotalTokens() != null && total >= budget.getWarnTotalTokens() && job.markBudgetWarning()) {
                log.warn("作业 {} token 用量预警：累计 {} 已达预警线 {}（硬上限 {}）",
                        jobId, total, budget.getWarnTotalTokens(), budget.getHardTotalTokens());
            }
        } catch (Exception e) {
            log.warn("预算熔断记账失败（不影响生成）：{}", e.getMessage());
        }
    }

}
