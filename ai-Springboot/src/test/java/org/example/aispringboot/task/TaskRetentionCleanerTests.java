package org.example.aispringboot.task;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;

class TaskRetentionCleanerTests {

    @Test
    void removesExpiredTaskAndArtifacts() {
        TaskRepository repository = mock(TaskRepository.class);
        TaskStorageService storage = mock(TaskStorageService.class);
        TaskRow task = new TaskRow(
                1L,
                "tsk_expired",
                null,
                null,
                "tsk_expired/sample.mp4",
                null,
                "sample.mp4",
                "en",
                "zh",
                null,
                "SUCCEEDED",
                "RENDER",
                100,
                null,
                null,
                "{}",
                0,
                LocalDateTime.now().minusDays(8),
                LocalDateTime.now().minusDays(8),
                LocalDateTime.now().minusDays(1),
                false);

        when(repository.findExpired(50)).thenReturn(List.of(task));
        when(repository.deleteByTaskId("tsk_expired")).thenReturn(1);
        when(repository.existsByFilePath("tsk_expired/sample.mp4", "tsk_expired")).thenReturn(false);

        new TaskRetentionCleaner(repository, storage).cleanupExpired();

        verify(storage).deleteWorkDirectory("tsk_expired");
        verify(storage).deleteUploadDirectory("tsk_expired");
    }
}
