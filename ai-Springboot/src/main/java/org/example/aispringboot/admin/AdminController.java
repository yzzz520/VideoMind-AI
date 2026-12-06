/*
 * AdminController 管理员面板接口。
 *
 * 全部挂在 /api/admin 下，每个方法进来第一件事都是 requireAdmin()。
 * 权限以数据库为准，不信 token 里的 role：token 里那份只是签发时的快照，
 * 撤掉一个人的管理员身份必须立刻生效，不能等他 token 过期。
 *
 * 只提供「看」和「清理任务」两类能力：
 *   - 不给管理员看别人的视频画面、字幕正文（那属于隐私，元数据足够排障）；
 *   - 不做删除用户（级联到任务、文件、片库引用，漏一处就是脏数据）。
 */
package org.example.aispringboot.admin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

import org.example.aispringboot.auth.AuthContext;
import org.example.aispringboot.auth.SysUserRepository;
import org.example.aispringboot.common.BusinessException;
import org.example.aispringboot.common.ErrorCode;
import org.example.aispringboot.common.Result;
import org.example.aispringboot.task.TaskRepository;
import org.example.aispringboot.task.TaskRow;
import org.example.aispringboot.task.TaskStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private static final Logger log = LoggerFactory.getLogger(AdminController.class);

    private final AdminService adminService;
    private final SysUserRepository users;
    private final TaskRepository taskRepository;
    private final TaskStorageService taskStorageService;
    private final Path storageRoot;

    public AdminController(AdminService adminService,
                           SysUserRepository users,
                           TaskRepository taskRepository,
                           TaskStorageService taskStorageService,
                           @Value("${videomind.storage.root}") String storageRoot) {
        this.adminService = adminService;
        this.users = users;
        this.taskRepository = taskRepository;
        this.taskStorageService = taskStorageService;
        this.storageRoot = Paths.get(storageRoot).toAbsolutePath().normalize();
    }

    // ------------------------------------------------------------------
    // 一档：用户用量
    // ------------------------------------------------------------------

    @GetMapping("/overview")
    public Result<AdminViews.Overview> overview() {
        requireAdmin();
        return Result.ok(adminService.overview());
    }

    // ------------------------------------------------------------------
    // 二档：全局任务 + 清理
    // ------------------------------------------------------------------

    @GetMapping("/tasks")
    public Result<AdminViews.AdminTaskPage> tasks(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        requireAdmin();
        return Result.ok(adminService.tasks(status, page, size));
    }

    @PostMapping("/tasks/{taskId}/retry")
    public Result<String> retry(@PathVariable String taskId) {
        requireAdmin();
        TaskRow source = taskRepository.findByTaskId(taskId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TASK_NOT_FOUND));
        if (!"FAILED".equals(source.status())) {
            throw new BusinessException(ErrorCode.TASK_NOT_RETRYABLE, "只有失败的任务可以重试");
        }
        Path sourceFile = storageRoot.resolve(source.filePath()).normalize();
        if (!sourceFile.startsWith(storageRoot) || !Files.exists(sourceFile)) {
            throw new BusinessException(ErrorCode.TASK_NOT_FOUND, "任务文件已被清理，无法重试");
        }
        String newTaskId = "tsk_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        // 归属沿用原任务：管理员代重试不改变这条任务是谁的
        taskRepository.insert(newTaskId, source.filePath(), source.subtitlePath(), source.fileName(),
                source.sourceLang(), source.targetLang(), "QUEUED", 0, source.userId());
        log.info("管理员 {} 代重试任务 {} -> {}", AuthContext.userId(), taskId, newTaskId);
        return Result.ok(newTaskId);
    }

    @DeleteMapping("/tasks/{taskId}")
    public Result<Void> delete(@PathVariable String taskId) {
        requireAdmin();
        TaskRow row = taskRepository.findByTaskId(taskId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TASK_NOT_FOUND));
        if ("RUNNING".equals(row.status())) {
            throw new BusinessException(ErrorCode.TASK_ALREADY_RUNNING, "任务正在处理中，暂时不能删除");
        }
        if ("QUEUED".equals(row.status()) && !taskRepository.deleteIfQueued(taskId)) {
            throw new BusinessException(ErrorCode.TASK_ALREADY_RUNNING, "任务刚好开始处理，请稍后重试");
        }
        if (!"QUEUED".equals(row.status())) {
            taskRepository.deleteByTaskId(taskId);
        }
        taskStorageService.deleteWorkDirectory(taskId);
        if (!taskRepository.existsByFilePath(row.filePath(), taskId)) {
            taskStorageService.deleteUploadDirectory(uploadDirName(row.filePath()));
        }
        log.info("管理员 {} 删除任务 {}（owner={}）", AuthContext.userId(), taskId, row.userId());
        return Result.ok();
    }

    // ------------------------------------------------------------------
    // 三档：系统健康
    // ------------------------------------------------------------------

    @GetMapping("/health")
    public Result<AdminViews.Health> health() {
        requireAdmin();
        return Result.ok(adminService.health());
    }

    // ------------------------------------------------------------------
    // 权限
    // ------------------------------------------------------------------

    private void requireAdmin() {
        String userId = AuthContext.userId();
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "请先登录管理员账号");
        }
        String role = users.findByUserId(userId).map(SysUserRepository.SysUser::role).orElse(null);
        if (!"ADMIN".equals(role)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "需要管理员权限");
        }
    }

    /** 上传目录以 file_path 的第一段命名；重试任务与原任务共用同一个目录 */
    private String uploadDirName(String filePath) {
        if (filePath == null || filePath.isBlank()) {
            return "";
        }
        String normalized = filePath.replace('\\', '/');
        int slash = normalized.indexOf('/');
        return slash <= 0 ? normalized : normalized.substring(0, slash);
    }
}
