package cn.novel.yonren.config;

import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Slf4j
@Configuration
public class ThreadPoolConfig {

    /** 资料重建独立于小说生成，维护期间由 JobRegistry 全局门闩拒绝新的生成提交。 */
    @Bean(name = "referenceIndexExecutor", destroyMethod = "shutdown")
    @ConditionalOnMissingBean(name = "referenceIndexExecutor")
    public ThreadPoolExecutor referenceIndexExecutor() {
        return new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(1),
                new CustomizableThreadFactory("novel-reference-index-"),
                new ThreadPoolExecutor.AbortPolicy());
    }

    /** 冻结初稿的只读段落建议与主审重叠，每次最多占用一个额外请求。 */
    @Bean(name = "paragraphReviewExecutor", destroyMethod = "close")
    @ConditionalOnMissingBean(name = "paragraphReviewExecutor")
    public SimpleAsyncTaskExecutor paragraphReviewExecutor() {
        return createMdcExecutor("novel-paragraph-review-", 1);
    }

    /** 并行 LLM 辅助调用池（蓝图补采、双分支推演、质量多章抽评）。 */
    @Bean(name = "parallelLlmExecutor", destroyMethod = "close")
    @ConditionalOnMissingBean(name = "parallelLlmExecutor")
    public SimpleAsyncTaskExecutor parallelLlmExecutor() {
        return createMdcExecutor("novel-parallel-llm-", 4);
    }

    /** 异步全书质量抽评观测池，有界排队+AbortPolicy 绝不阻塞主写作线程。 */
    @Bean(name = "qualityReviewExecutor")
    @ConditionalOnMissingBean(name = "qualityReviewExecutor")
    public ThreadPoolExecutor qualityReviewExecutor() {
        return new ThreadPoolExecutor(1, 1, 60, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(4),
                new CustomizableThreadFactory("novel-quality-review-"),
                new ThreadPoolExecutor.AbortPolicy()) {
            @Override
            public void execute(Runnable command) {
                var context = MDC.getCopyOfContextMap();
                super.execute(() -> {
                    if (context != null) MDC.setContextMap(context);
                    try {
                        command.run();
                    } finally {
                        MDC.clear();
                    }
                });
            }
        };
    }

    private SimpleAsyncTaskExecutor createMdcExecutor(String prefix, int concurrencyLimit) {
        var executor = new SimpleAsyncTaskExecutor(prefix);
        executor.setConcurrencyLimit(concurrencyLimit);
        executor.setDaemon(true);
        executor.setTaskDecorator(task -> {
            var context = MDC.getCopyOfContextMap();
            return () -> {
                if (context != null) MDC.setContextMap(context);
                try {
                    task.run();
                } finally {
                    MDC.clear();
                }
            };
        });
        return executor;
    }

    /** 异步生成作业专用执行器：单线程串行 + AbortPolicy，队列满时由 submit 转 503。 */
    @Bean(name = "jobExecutor")
    @ConditionalOnMissingBean(name = "jobExecutor")
    public ThreadPoolExecutor jobExecutor() {
        return new ThreadPoolExecutor(1, 1, 60, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(16),
                new CustomizableThreadFactory("novel-job-"),
                new ThreadPoolExecutor.AbortPolicy());
    }
}
