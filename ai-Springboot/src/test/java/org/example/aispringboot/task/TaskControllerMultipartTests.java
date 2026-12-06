package org.example.aispringboot.task;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
        "videomind.worker.enabled=false",
        "videomind.media.normalize-on-upload=false"
})
@AutoConfigureMockMvc
class TaskControllerMultipartTests {

    private static final Path STORAGE = createStorage();

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private TaskRepository taskRepository;

    @DynamicPropertySource
    static void storageProperties(DynamicPropertyRegistry registry) {
        registry.add("videomind.storage.root", STORAGE::toString);
    }

    @AfterAll
    static void cleanup() throws IOException {
        if (!Files.exists(STORAGE)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(STORAGE)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Test cleanup must not hide the assertion result.
                }
            });
        }
    }

    @Test
    void createsTaskWithImportedSrt() throws Exception {
        mockTaskLookup(true);

        MockMultipartFile video = new MockMultipartFile(
                "file", "sample.mp4", "video/mp4", new byte[] {1, 2, 3});
        MockMultipartFile subtitles = new MockMultipartFile(
                "subtitleFile", "reviewed.srt", "application/x-subrip",
                "1\n00:00:01,000 --> 00:00:02,000\nHello\n".getBytes());

        mockMvc.perform(multipart("/api/tasks")
                        .file(video)
                        .file(subtitles)
                        .param("sourceLang", "en")
                        .param("targetLang", "zh"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.status").value("QUEUED"));

        verify(taskRepository).insert(
                anyString(),
                argThat(path -> path.startsWith("tsk_") && path.endsWith("/sample.mp4")),
                argThat(path -> path.startsWith("tsk_") && path.endsWith("/source.srt")),
                eq("sample.mp4"),
                eq("en"),
                eq("zh"),
                eq("QUEUED"),
                eq(0),
                isNull());

        try (Stream<Path> paths = Files.walk(STORAGE)) {
            boolean subtitleSaved = paths.anyMatch(path -> path.endsWith("source.srt"));
            org.junit.jupiter.api.Assertions.assertTrue(subtitleSaved);
        }
    }

    @Test
    void createsLegacyTaskWithoutSubtitle() throws Exception {
        mockTaskLookup(false);

        MockMultipartFile video = new MockMultipartFile(
                "file", "legacy.mp4", "video/mp4", new byte[] {4, 5, 6});

        mockMvc.perform(multipart("/api/tasks")
                        .file(video)
                        .param("sourceLang", "auto")
                        .param("targetLang", "zh"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.status").value("QUEUED"));

        verify(taskRepository).insert(
                anyString(),
                argThat(path -> path.startsWith("tsk_") && path.endsWith("/legacy.mp4")),
                isNull(),
                eq("legacy.mp4"),
                eq("auto"),
                eq("zh"),
                eq("QUEUED"),
                eq(0),
                isNull());
    }

    @Test
    void rejectsSrtWithoutExplicitSourceLanguage() throws Exception {
        MockMultipartFile video = new MockMultipartFile(
                "file", "sample.mp4", "video/mp4", new byte[] {1});
        MockMultipartFile subtitles = new MockMultipartFile(
                "subtitleFile", "reviewed.srt", "application/x-subrip",
                "1\n00:00:01,000 --> 00:00:02,000\nHello\n".getBytes());

        mockMvc.perform(multipart("/api/tasks")
                        .file(video)
                        .file(subtitles)
                        .param("sourceLang", "auto")
                        .param("targetLang", "zh"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(40004));
    }

    @Test
    void servesThreeSubtitleModes() throws Exception {
        String resultJson = """
                {
                  "durationMs": 5000,
                  "sourceLang": "en",
                  "targetLang": "zh",
                  "subtitleCount": 1,
                  "subtitles": [
                    {
                      "id": 1,
                      "startMs": 1000,
                      "endMs": 2000,
                      "sourceText": "Hello",
                      "translatedText": "你好"
                    }
                  ],
                  "downloads": {}
                }
                """;
        when(taskRepository.findByTaskId("tsk_modes")).thenReturn(Optional.of(
                taskRow("tsk_modes", "SUCCEEDED", resultJson)));

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/tasks/tsk_modes/subtitles")
                        .param("format", "vtt")
                        .param("mode", "source"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Hello")))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("你好"))));

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/tasks/tsk_modes/subtitles")
                        .param("format", "vtt")
                        .param("mode", "translation"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("你好")))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("Hello"))));

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/tasks/tsk_modes/subtitles")
                        .param("format", "vtt")
                        .param("mode", "bilingual"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Hello")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("你好")));

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/tasks/tsk_modes/cues"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceLang").value("en"))
                .andExpect(jsonPath("$.data.targetLang").value("zh"))
                .andExpect(jsonPath("$.data.cues[0].sourceText").value("Hello"))
                .andExpect(jsonPath("$.data.cues[0].translatedText").value("你好"))
                .andExpect(jsonPath("$.data.cues[0].sourceLines[0]").value("Hello"))
                .andExpect(jsonPath("$.data.cues[0].translatedLines[0]").value("你好"));
    }

    @Test
    void stripsTrailingSubtitlePunctuationFromAllOutputs() throws Exception {
        String resultJson = """
                {
                  "durationMs": 5000,
                  "sourceLang": "en",
                  "targetLang": "zh",
                  "subtitleCount": 1,
                  "subtitles": [
                    {
                      "id": 1,
                      "startMs": 1000,
                      "endMs": 2000,
                      "sourceText": "Really?",
                      "translatedText": "真的吗。",
                      "sourceLines": ["Really?"],
                      "translatedLines": ["真的吗。"]
                    }
                  ],
                  "downloads": {}
                }
                """;
        when(taskRepository.findByTaskId("tsk_punctuation")).thenReturn(Optional.of(
                taskRow("tsk_punctuation", "SUCCEEDED", resultJson)));

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/tasks/tsk_punctuation/cues"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cues[0].sourceText").value("Really?"))
                .andExpect(jsonPath("$.data.cues[0].translatedText").value("真的吗"))
                .andExpect(jsonPath("$.data.cues[0].translatedLines[0]").value("真的吗"));

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/tasks/tsk_punctuation/subtitles")
                        .param("format", "vtt")
                        .param("mode", "translation"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("真的吗")))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("真的吗。"))));

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/tasks/tsk_punctuation/subtitles")
                        .param("format", "json"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("\"translatedText\":\"真的吗\"")))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("真的吗。"))));
    }

    @Test
    void updatesRetentionPolicy() throws Exception {
        when(taskRepository.findByTaskId("tsk_retain")).thenReturn(Optional.of(
                taskRow("tsk_retain", "SUCCEEDED", null)));

        mockMvc.perform(post("/api/tasks/tsk_retain/retention")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"retainForever\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        verify(taskRepository).setRetention("tsk_retain", true);
    }

    private void mockTaskLookup(boolean withSubtitles) {
        when(taskRepository.findByTaskId(anyString())).thenAnswer(invocation -> {
            String taskId = invocation.getArgument(0);
            String subtitlePath = withSubtitles ? taskId + "/source.srt" : null;
            return Optional.of(new TaskRow(
                    1L,
                    taskId,
                    null,
                    null,
                    taskId + "/sample.mp4",
                    subtitlePath,
                    "sample.mp4",
                    withSubtitles ? "en" : "auto",
                    "zh",
                    null,
                    "QUEUED",
                    null,
                    0,
                    null,
                    null,
                    null,
                    0,
                    LocalDateTime.now(),
                    LocalDateTime.now(),
                    LocalDateTime.now().plusDays(7),
                    false));
        });
    }

    private TaskRow taskRow(String taskId, String status, String resultJson) {
        return new TaskRow(
                1L,
                taskId,
                null,
                null,
                taskId + "/sample.mp4",
                null,
                "sample.mp4",
                "en",
                "zh",
                null,
                status,
                "RENDER",
                100,
                null,
                null,
                resultJson,
                0,
                LocalDateTime.now(),
                LocalDateTime.now(),
                LocalDateTime.now().plusDays(7),
                false);
    }

    private static Path createStorage() {
        try {
            return Files.createTempDirectory("videomind-task-test-");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
