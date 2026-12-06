/*
 * WorkerConfig —— 打开定时任务支持，并提供一个专门跑流水线的线程池。
 *
 * 为什么线程池要单独一个：
 * Spring 默认的 @Scheduled 只有一个线程。如果我在 @Scheduled 方法里直接 .waitFor() 等
 * Python 跑完，那这个唯一的调度线程就被占死几分钟，别的定时任务（以后可能有清理任务、
 * 心跳任务）全都排队等着。所以 poll() 只负责"认领 + 丢给线程池"，立刻返回。
 *
 * 线程数 = maxConcurrent，默认 1：只有一张 4060，同时跑两个 ASR 会直接显存爆掉。
 */
package org.example.aispringboot.worker;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling                       // 让 @Scheduled 生效
@EnableConfigurationProperties(WorkerProperties.class)   // 把 videomind.worker.* 绑成 Bean
public class WorkerConfig {

    @Bean(name = "pipelineExecutor", destroyMethod = "shutdown")
    public ExecutorService pipelineExecutor(WorkerProperties properties) {
        int size = Math.max(1, properties.getMaxConcurrent());
        AtomicInteger seq = new AtomicInteger();

        return Executors.newFixedThreadPool(size, runnable -> {
            Thread thread = new Thread(runnable, "pipeline-" + seq.incrementAndGet());
            // daemon：Spring 关闭时不用等它，进程被 destroyForcibly 由 Worker 自己负责
            thread.setDaemon(true);
            return thread;
        });
    }
}
