# ai-service — 字幕流水线

Spring Boot 后端把任务标成 `QUEUED` 之后，真正干活的是这里。

一条命令完成：视频进 → 双语字幕出。

```text
mp4
 → FFmpeg 抽音频 / Silero VAD 分段
 → Qwen3-ASR 多语言转写
 → Qwen3-ForcedAligner 词/字级时间戳
 → 幻觉句清洗
 → 按词级时间戳切字幕句
 → 全片摘要 + 自动术语提取
 → Qwen3.5 批量翻译（带前后文与术语表）
 → 导出 SRT / VTT + 结构化 JSON
```

也可以直接导入人工校正过的 SRT，跳过 ASR、清洗和自动切句，只验证术语与翻译质量。

## 文件

| 文件 | 作用 |
|---|---|
| `pipeline.py` | **入口**。串起下面五步、算进度、定错误码。Java 只调这一个 |
| `vad_route_asr.py` | FFmpeg 抽 16k 单声道 → Silero VAD。`--vad-only` 只生成切段计划 |
| `qwen_route_asr.py` | 读取 VAD 计划 → Qwen3-ASR → Qwen3-ForcedAligner → 去重 |
| `asr_cache.py` | 按媒体 SHA-256、模型、语言和 VAD 参数缓存 ASR 结果 |
| `import_srt.py` | 导入已有 SRT，转换为统一字幕数据，跳过 ASR |
| `postprocess_asr.py` | 剔除「ご視聴ありがとうございました」这类固定幻觉句 |
| `split_subtitle_cues.py` | 用词级时间戳把长句切成 ≤6.5 秒的字幕句，日语按助词切 |
| `summarize_terms.py` | 用全片文本生成主题摘要与自动术语表 |
| `ollama_translate_subtitles.py` | 8 条一批，带前后文和术语表，`think:false`，失败二分重试 |
| `export_bilingual_srt.py` | 输出双语 / 单语 SRT 与 VTT，无 BOM |

## 资源在哪

模型和虚拟环境都已经就位，跟代码放在一起：

```text
ai-service/
├── .venv/                                  3.1 GB
│   └── faster-whisper / Silero VAD，只做预处理
├── .venv-qwen-asr/
│   └── Qwen3-ASR + ForcedAligner 的独立运行环境
├── models/Qwen3-ASR-0.6B/
├── models/Qwen3-ForcedAligner-0.6B/
└── *.py
```

直接跑就行，**不需要设任何环境变量**。

这份 `.venv` 是从实验目录整体复制过来的。它能直接搬是因为依赖的是 uv 装的那份 Python 3.11
（`pyvenv.cfg` 里指着 `C:\Users\Y\AppData\Roaming\uv\python\...`），不是系统 Python，
换目录不影响解析。搬完实测 `import faster_whisper` 正常、跑完整流程正常。

只有想把模型挪到别的盘时才需要覆盖：

```powershell
$env:VIDEOMIND_MODEL_DIR = "D:\ai-models\faster-whisper-large-v3-turbo"
```

`VIDEOMIND_WHISPER_VENV` / `VIDEOMIND_QWEN_ASR_VENV` 同理，默认就是本目录下的
`.venv` 和 `.venv-qwen-asr`。

还需要：

- **FFmpeg**：默认找 WinGet 装的路径，找不到再查 PATH，也可以用 `--ffmpeg` 指定
- **Ollama**：`http://127.0.0.1:11434`，模型 `qwen3.5:9b`

## 跑一条

```powershell
cd C:\Users\Y\Desktop\VideoMind-AI\ai-service

.\.venv\Scripts\python.exe pipeline.py `
  --input  "D:\videomind\uploads\tsk_xxx\movie.mp4" `
  --source ja --target zh `
  --subtitles "D:\subtitles\reviewed.srt" `
  --workdir "D:\videomind\work\tsk_xxx" `
  --output  "D:\videomind\work\tsk_xxx\result.json" `
  --glossary "D:\videomind\glossary.json"
```

设备默认 `auto`：有 NVIDIA 显卡时 Qwen 路由走 CUDA + bfloat16，没有显卡时走 CPU。
VAD 始终在 `.venv` 中单独运行，不加载 Whisper 模型。

## 给 Java 的接口约定

**进度**：stdout 每行一个 JSON，前缀固定。

```text
@@PROGRESS@@ {"stage": "ASR", "progress": 42, "detail": "chunk 21/49"}
@@PROGRESS@@ {"stage": "TRANSLATE", "progress": 88, "detail": "40/68 条"}
@@PROGRESS@@ {"stage": "DONE", "progress": 100, "detail": "68 条字幕"}
```

阶段顺序：`PREPARE → ASR → CLEAN → CUE → TERMS → TRANSLATE → EXPORT → DONE`。
导入 SRT 时：`PREPARE → IMPORT_SUBTITLES → TERMS → TRANSLATE → EXPORT → DONE`。

`--subtitles` 必须同时明确指定 `--source`，不能使用 `auto`。

**除了 `@@PROGRESS@@` 行和最后一行摘要，stdout 不会有别的输出**，所有日志都走 stderr，直接原样存进 `error_message` 就行。

**失败**：退出码非 0，最后一行：

```text
@@ERROR@@ {"code": 50002, "stage": "ASR", "message": "..."}
```

错误码与《前端接口契约》一致：

| 码 | 含义 | 典型原因 |
|---|---|---|
| `40001` | 参数错误 | 输入文件不存在 |
| `40003` | 格式不支持 | 不是 mp4/mkv/mp3 之类 |
| `40004` | 语言不支持 | 源语言或目标语言不在支持列表 |
| `40005` | 文件为空 | 上传了 0 字节 |
| `50002` | ASR 失败 | 模型报错、切句失败 |
| `50003` | 翻译失败 | 模型输出不合规且重试耗尽 |
| `50004` | 超时 | 默认上限 = 视频时长 × 4 + 300 秒 |
| `50006` | 视频无法解析 | 文件损坏、没有音轨 |
| `50007` | 模型不可用 | 没显卡却指定 cuda、Ollama 没启动 |

**成功**：`result.json` 的顶层字段就是前端契约里的 `result`，直接塞进 `translate_task.result_json`：

```json
{
  "durationMs": 465142,
  "sourceLang": "ja",
  "targetLang": "zh",
  "subtitleCount": 68,
  "subtitles": [
    { "id": 1, "startMs": 620, "endMs": 2580,
      "sourceText": "クレヨンしんちゃんはじまるぞ!",
      "translatedText": "蜡笔小新开始啰！" }
  ],
  "downloads": { "srt": "...", "vtt": "...", "json": "..." },
  "meta": { "elapsedSeconds": 224.1, "stages": [], "asr": {}, "translation": {} }
}
```

`meta` 是给排障和面试演示看的（各阶段耗时、RTF、删了多少低置信段），Java 不解析也没关系。

## 当前支持

| 源语言 | 状态 |
|---|---|
| 英语 `en` | 已用 Qwen 官方英语样本跑通 |
| 日语 `ja` | 已用 465 秒真实视频跑通，仍有少量专有名词识别误差 |
| 韩语 `ko` | 已用韩语 TTS 样本跑通，真实影视质量待抽检 |
| 中文 `zh` | 已用 Qwen 官方中文样本跑通，字级时间戳正常 |
| 粤语 `yue` | 已用粤语 TTS 跑通，并完成粤语到中文翻译 |
| 自动 `auto` | 已用中文样本验证自动识别结果为 `zh` |
| 已有 SRT | ✅ `zh` / `yue` / `en` / `ja` / `ko` 均可跳过 ASR 直接翻译 |

自动语言检测使用 Qwen3-ASR 返回的语言，并按假名、谚文、汉字比例做轻量复核。
切段来自 Silero VAD，每个窗口记录 `vadSpeechRatio`，用于后续过滤和排障。

ASR 缓存默认位于 `ai-service/.cache/asr/`，可用 `VIDEOMIND_ASR_CACHE_DIR` 修改，
或用 `--no-cache` 强制重新识别。

ASR 处理约定：

- VAD 搜索静默点在 25 秒目标段前后 5 秒内，正常不超过约 30 秒。
- Qwen 和 ForcedAligner 串行加载，前一个模型释放后才加载下一个。
- 每个段记录 `vadSpeechRatio`，片尾固定幻觉词只在 VAD 覆盖较低时删除。
- 相邻重叠字幕会按中文/日文前后缀合并，避免窗口边界重复。

目标语言：`zh` / `en` / `ja` / `ko`。

## 换机器 / 上云怎么办

`.venv` **不能跨操作系统复制**。Windows 里的 `Scripts\python.exe` 拿到 Linux 上就是个废文件。
这是很多人搬项目时踩的第一个坑。

所以以后部署到那台阿里云 Linux 时：

1. **模型可以拷**。`model.bin` 这些是平台无关的，直接 scp / rsync 过去。
2. **venv 必须重建**：

   ```bash
   python3.11 -m venv .venv
   .venv/bin/pip install -U pip
   .venv/bin/pip install faster-whisper ctranslate2 requests
   .venv-qwen-asr/bin/pip install -r requirements-qwen-asr.txt
   ```

3. **代码不用改**。`--device auto` 会先问 `nvidia-smi`，那台 8c32G 没有显卡，
   自动落到 CPU + int8。

Windows 内部换目录（比如从 C 盘挪到 D 盘）可以直接复制整个目录，
只要 uv 那份 Python 3.11 还在原处就行。

## 已知限制

- 一次只跑一个目标语言（`--target` 单值）。要多语言得跑多遍。
- Qwen3-ASR GPU 环境已使用 torch 2.8.0+cu128、torchaudio 2.8.0+cu128 和 qwen-asr 0.0.6 验证。
- 粤语和中文方言的准确率仍需要用真实影视片段抽检。
- 0.6B 模型在日语样本里仍有少量错词；如果人工抽检不达标，下一步对照 Qwen3-ASR-1.7B。
- 同语言对（`ja → ja`）会跳过翻译，直接复制原文，省两三分钟。
- 翻译偶尔会对个别句子返回空，脚本会二分拆批重试；仍失败的句子在 SRT 里用原文兜底并打警告，不会留下空洞。
- 自动语言检测是启发式投票，混合语言视频仍建议手动指定主语言。
