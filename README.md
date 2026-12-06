# VideoMind AI

本地部署的 AI 视频字幕翻译平台。上传视频后自动完成语音识别、时间轴对齐、语义断句、翻译和字幕导出，全程不依赖云端 API。

做这个的起因是看外语片找不到合适的中文字幕。现成的在线工具要么按分钟收费，要么得把整部片子传到别人的服务器上，长视频还经常被限流。把整条链路搬到本机，用一张消费级显卡跑完，这些限制就都不成立了。

## 能做什么

- 上传 mp4 / mkv / mov / mp3 等，自动整理成浏览器能直接播放的 H.264 + AAC
- 源语言支持中文、英语、日语、韩语、粤语，也支持自动检测
- 生成带字级时间戳的字幕，按语义切成不超过 6.5 秒的短句
- 用本地大模型翻译，带全片摘要和术语表，保证专有名词前后一致
- 导出双语 / 单语 SRT、VTT，播放器外挂加载，可切换显示原文或译文
- 同一部片子上传第二次，靠音轨指纹命中字幕库，秒出结果
- 多用户：JWT 登录，任务按用户隔离
- 管理员面板：用户用量、全局任务、系统健康

## 技术栈

| 层 | 技术 |
|---|---|
| 前端 | Vue 3 + TypeScript + Vite |
| 后端 | Java 21 + Spring Boot 4.2 + Spring Data JDBC |
| 数据库 | MySQL 8 + Flyway（V1–V10 迁移） |
| 语音识别 | Qwen3-ASR-0.6B + Qwen3-ForcedAligner-0.6B |
| 音频切分 | Silero VAD + FFmpeg |
| 翻译 | Ollama + qwen3.5:9b |

## 架构

三层，职责分离：

```text
浏览器
  └─ Vue 3 静态资源（打包进 jar）
        │ HTTP / JWT
        ▼
Spring Boot（8080）
  控制面：接口、鉴权、任务状态机、数据库
        │ 子进程 + stdout 结构化协议
        ▼
Python Worker
  算力面：VAD / ASR / 对齐 / 分句 / 翻译 / 导出
        │
        └─ Ollama（11434）：翻译
```

Java 不直接加载模型，Python 不监听端口。Worker 通过 `@@PROGRESS@@` / `@@ERROR@@` 两类结构化行回报进度和错误码，后端解析后写入数据库，前端轮询拿到进度条和阶段。

这样拆的理由：模型进程崩了不会拖死 Tomcat；换模型只改 Python；两边可以用各自的运行时，Java 不用去碰 torch。

## 流水线

```text
视频
 → FFmpeg 抽 16k 单声道
 → Silero VAD 按静音点切段（单段 ≤ 30 秒）
 → Qwen3-ASR 转写
 → Qwen3-ForcedAligner 词 / 字级时间戳
 → 幻觉句清洗
 → 按词级时间戳切字幕句（≤ 6.5 秒，日语按助词切）
 → 全片摘要 + 自动术语提取
 → Ollama 批量翻译（8 条一批，带前后文与术语表）
 → 导出 SRT / VTT / JSON
```

也支持导入人工校对过的 SRT，跳过识别直接验证翻译质量。

## 跑起来

### 前置

- JDK 21、Maven
- MySQL 8，库名 `videomind`，字符集 `utf8mb4`，排序规则 `utf8mb4_0900_ai_ci`
- FFmpeg
- Python 3.11
- Ollama，并已拉取 `qwen3.5:9b`
- Qwen3-ASR-0.6B 与 Qwen3-ForcedAligner-0.6B 模型

### 步骤

**1. 建库**

```sql
CREATE DATABASE videomind CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
```

**2. 准备 Python 环境**

```bash
cd ai-service
python3.11 -m venv .venv
.venv/bin/pip install -r requirements-qwen-asr.txt
```

Windows 上是 `.venv\Scripts\python.exe`。虚拟环境不能跨操作系统复制，换机器必须重建；模型文件是平台无关的，可以直接拷。

**3. 写配置**

```bash
cp ai-Springboot/src/main/resources/application-example.properties \
   ai-Springboot/src/main/resources/application-dev.properties
```

打开它，把所有 `<...>` 占位符换成本机的真实路径和数据库密码。

**4. 构建**

```bash
# 前端
cd 前端vue3ts/vite-project
npm install
npm run build
# 然后把 dist 目录里的内容拷到 ai-Springboot/src/main/resources/static

# 后端
cd ai-Springboot
mvn package
```

**5. 启动**

```bash
java -jar ai-Springboot/target/ai-Springboot-0.0.1-SNAPSHOT.jar
```

打开 `http://localhost:8080`。首次启动会自动执行 Flyway 迁移建表。

## 已知限制

- 单显卡环境，任务串行执行（`max-concurrent=1`）。同时跑两个会互相抢显存，两个都变慢甚至失败。
- 没有显卡也能跑，但纯 CPU 处理长视频会非常慢，不适合实际使用。
- 一次任务只处理一个目标语言，多语言需要跑多遍。
- 0.6B 的识别模型在日语专有名词上仍有少量错词。
- 粤语和部分方言还没有用真实影视素材大规模抽检。
- 抽象掉了分布式队列和对象存储：单机场景下数据库轮询 + 本地磁盘就够了，引入 Redis、MinIO 只会增加部署负担。

## 目录

```text
VideoMind-AI/
├── ai-Springboot/   Spring Boot 后端、Flyway 迁移、打包后的前端静态资源
├── ai-service/      Python 流水线：VAD / ASR / 对齐 / 分句 / 翻译 / 导出
├── 前端vue3ts/      Vue 3 + TypeScript 前端源码
└── 技术文档/         接口契约与后端落地方案
```

## 管理员账号

系统不会自动创建管理员账号。第一个注册的人是普通用户 `USER`。

需要后台权限时，注册后执行：

```sql
UPDATE sys_user SET role = 'ADMIN' WHERE username = 'your-username';
```

重新登录，页面上就有后台入口了。角色只有两级——普通用户，和能进后台的维护者。

## 配置与安全

数据库密码和 JWT 密钥都在 `application-dev.properties` 里，该文件已被 `.gitignore` 排除，不会进仓库。

仓库里放的是一份模板 `application-example.properties`，尖括号里全是占位符，照着填即可。JWT 密钥需要自行生成一串足够长的随机字符串，不能留空。
