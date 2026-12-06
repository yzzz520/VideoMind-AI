package org.example.aispringboot.task;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class TaskStorageService {

    private static final Logger log = LoggerFactory.getLogger(TaskStorageService.class);

    private final Path storageRoot;
    private final Path workRoot;

    public TaskStorageService(
            @Value("${videomind.storage.root}") String storageRoot,
            @Value("${videomind.worker.work-root}") String workRoot) {
        this.storageRoot = Paths.get(storageRoot).toAbsolutePath().normalize();
        this.workRoot = Paths.get(workRoot).toAbsolutePath().normalize();
    }

    public void deleteWorkDirectory(String taskId) {
        deleteTree(workRoot.resolve(taskId));
    }

    public void deleteUploadDirectory(String taskId) {
        deleteTree(storageRoot.resolve(taskId));
    }

    private void deleteTree(Path target) {
        Path normalized = target.toAbsolutePath().normalize();
        if (!normalized.startsWith(storageRoot) && !normalized.startsWith(workRoot)) {
            log.warn("拒绝删除存储根目录之外的路径: {}", normalized);
            return;
        }
        if (normalized.equals(storageRoot) || normalized.equals(workRoot) || !Files.exists(normalized)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(normalized)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException error) {
                    log.warn("删除文件失败: {} ({})", path, error.getMessage());
                }
            });
        } catch (IOException error) {
            log.warn("遍历待删除目录失败: {} ({})", normalized, error.getMessage());
        }
    }
}
