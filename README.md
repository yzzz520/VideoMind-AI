# VideoMind AI

VideoMind AI 是一个面向电影、课程和长视频的开源字幕生成与翻译系统。

它不是单纯的语音转文字工具，而是围绕以下能力构建：

- 长视频音频提取与 VAD 分段。
- 多语言 ASR 与时间轴还原。
- 原文、纠错建议和双语译文分离存储。
- 影视语境翻译与术语一致性校验。
- JSON、SRT、VTT 外挂字幕输出。
- 基于字幕的 RAG 智能问答。

## 核心技术方案

### ASR 路由

```text
zh / yue -> SenseVoice-Small + ct-punc
en / ja / ko -> faster-whisper large-v3-turbo
auto -> 先检测语言，再进入对应路线
```

长音频处理原则：

- FFmpeg 提取完整音轨。
- VAD 按语音活动切分，单段控制在 30 秒以内。
- 分段保留少量重叠，最终按时间戳去重。
- `condition_on_previous_text=False`。
- 解码提示只使用固定术语，不滚动注入上一段完整文本。
- 使用置信度、压缩率和幻觉短语进行过滤。

### 翻译

```text
Qwen3.5 9B
Ollama
```

翻译规则：

- 每批 5 到 8 条连续字幕。
- 只发送字幕 ID 和原文，不发送时间戳。
- `temperature=0.1`。
- `num_ctx=8192`。
- `repeat_penalty=1.1`。
- `think=false`。
- 严格校验字幕数量、ID 和目标语言字段。
- 输出异常时重试、拆批，最终标记人工复核。
- 模型不能覆盖 ASR 原文，只能给出纠错建议。

### Embedding 与 RAG

```text
Qwen3-Embedding 0.6B
Ollama
Qdrant
```

- MySQL 保存字幕、译文、RAG chunk 文本和业务数据。
- Qdrant 保存向量与过滤元数据。
- RAG 检索必须同时限定 `user_id` 和 `video_id`。
- 引用必须回到 MySQL 校验并保留时间戳。

### 后端数据访问

```text
Java 21
Spring Boot 4.2
Spring Data JDBC
MySQL 8
Flyway
```

项目不再使用 MyBatis-Plus。当前数据模型以关系表为主，Spring Data JDBC 足以覆盖仓储、事务和聚合读写，同时降低 Spring Boot 4 的第三方 starter 兼容风险。

## 项目结构

```text
VideoMind-AI/
├── 前端vue3ts/          # Vue 3 + TypeScript 前端
├── ai-Springboot/       # Spring Boot 4.2 后端、MySQL 迁移与业务编排
├── ai-service/          # Python AI Worker、ASR、翻译和 RAG
├── deploy/              # Docker、Redis、Qdrant、MinIO 等部署配置
└── 技术文档/             # 架构、接口、模型与开发文档
```

## 计划架构

```text
Vue 3 + TypeScript
  -> Spring Boot API
  -> Redis Streams
  -> Python AI Worker
       -> FFmpeg
       -> VAD
       -> SenseVoice / large-v3-turbo
       -> Ollama Qwen3.5
       -> Ollama Embedding
       -> Qdrant
  -> MySQL
  -> MinIO / S3
```

职责边界：

- Spring Boot 负责用户、任务、权限、MySQL 业务数据和队列发布。
- Python Worker 负责媒体处理、ASR、翻译、字幕生成和向量化。
- Ollama 负责翻译和 Embedding。
- Qdrant 只负责向量检索。
- Vue 不直接访问 Ollama、Qdrant 或模型密钥。
- 视频对象存储只用于临时中转，不作为永久视频库。

## 核心数据原则

- MySQL 是字幕、译文、任务和问答主数据源。
- Qdrant 不保存完整字幕正文。
- SRT/VTT 是派生文件，时间轴来自 ASR 和程序整理。
- 翻译模型无权修改时间戳。
- 一个视频对应一个当前有效处理任务。
- 原文、标点恢复文本、纠错建议和最终译文分别保存。

## 当前状态

- 项目目录已建立。
- Git 版本控制已初始化。
- SenseVoice、large-v3-turbo、Ollama 翻译和字幕实验已有阶段成果。
- 正式业务代码尚未开始。

## 开发约定

- 每完成一个可运行阶段提交一次 Git。
- 不提交模型、音视频、API Key、JWT 密钥或本地运行数据。
- 新功能先补接口和验收标准，再实现代码。
- 小功能放入现有模块；独立复杂 Agent 再新建顶层目录。
- 提交信息使用大写类型前缀，例如：

```text
feat: 创建用户注册与登录接口
fix: 修正字幕时间轴重叠
docs: 补充 ASR 语言路由说明
refactor: 拆分任务流水线
test: 增加日语字幕回归样例
```

## Git 使用

初始化提交创建后，可用以下命令检查与回退：

```bash
git status
git log --oneline --decorate
git diff
git restore <file>
git revert <commit>
```

不要使用 `git reset --hard` 处理尚未确认的本地修改。

## 安全

- `.env`、模型密钥和第三方凭证不进入 Git。
- 上传文件、临时音频、模型权重和本地数据库目录不进入 Git。
- 处理完成后清理临时音视频。
- 日志不得记录完整对白、密码、Token 或密钥。
