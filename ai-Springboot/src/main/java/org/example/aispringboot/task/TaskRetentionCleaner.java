package org.example.aispringboot.task;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class TaskRetentionCleaner {

    private static final Logger log = LoggerFactory.getLogger(TaskRetentionCleaner.class);
    private static final int BATCH_SIZE = 50;

    private final TaskRepository repository;
    private final TaskStorageService storage;

    public TaskRetentionCleaner(TaskRepository repository, TaskStorageService storage) {
        this.repository = repository;
        this.storage = storage;
    }

    @Scheduled(fixedDelayString = "${videomind.retention.cleanup-interval-ms:3600000}")
    public void cleanupExpired() {
        List<TaskRow> expired = repository.findExpired(BATCH_SIZE);
        for (TaskRow task : expired) {
            boolean deleted = repository.deleteByTaskId(task.taskId()) > 0;
            if (!deleted) {
                continue;
            }
            storage.deleteWorkDirectory(task.taskId());
            if (!repository.existsByFilePath(task.filePath(), task.taskId())) {
                storage.deleteUploadDirectory(task.taskId());
            }
            log.info("已自动清理过期任务 {}", task.taskId());
        }
    }
}
