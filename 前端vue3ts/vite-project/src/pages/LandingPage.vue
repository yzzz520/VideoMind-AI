<script setup lang="ts">
import { RouterLink } from 'vue-router'

const features = [
  {
    title: '长视频预处理',
    desc: 'FFmpeg 提取完整音轨，VAD 按语音活动切分，单段控制在 30 秒以内，重叠区按时间戳去重。',
    icon: 'M2 12h3l2.5-7 3 14 2.5-9 2 2h5',
  },
  {
    title: '多语言 ASR 路由',
    desc: '中文与粤语走 SenseVoice-Small，英日韩走 faster-whisper large-v3-turbo，auto 先检测语言再分流。',
    icon: 'M4 5h9M8.5 3v2c0 4-2.2 7-5.5 8M5.5 9c1 2.6 3 4.6 6 5.6M13 20l4-10 4 10M14.6 16.5h4.8',
  },
  {
    title: '时间轴还原',
    desc: '字幕时间戳来自 ASR 与程序整理，翻译模型无权修改时间轴，保证音画同步稳定可靠。',
    icon: 'M12 21a9 9 0 100-18 9 9 0 000 18zM12 7v5l3.5 2',
  },
  {
    title: '影视语境翻译',
    desc: 'Qwen3.5 + Ollama，每批 5 到 8 条连续字幕，低温度采样并做术语一致性校验与异常拆批重试。',
    icon: 'M4 6h16M4 12h11M4 18h7',
  },
  {
    title: '数据分层存储',
    desc: 'MySQL 是字幕与任务的主数据源，原文、标点恢复、纠错建议和最终译文分别保存，互不覆盖。',
    icon: 'M12 3l9 5-9 5-9-5 9-5zM3 13l9 5 9-5M3 17l9 5 9-5',
  },
  {
    title: 'RAG 智能问答',
    desc: 'Qwen3-Embedding 写入 Qdrant，检索同时限定 user_id 与 video_id，引用回到 MySQL 校验并保留时间戳。',
    icon: 'M11 19a8 8 0 100-16 8 8 0 000 16zM21 21l-4.3-4.3',
  },
]

const pipeline = [
  { name: '视频导入', desc: '对象存储临时中转' },
  { name: '音频提取', desc: 'FFmpeg 完整音轨' },
  { name: 'VAD 分段', desc: '单段 ≤ 30 秒' },
  { name: 'ASR 识别', desc: '置信度与幻觉过滤' },
  { name: '语境翻译', desc: '批处理与术语校验' },
  { name: '字幕与问答', desc: 'JSON / SRT / VTT' },
]

const routes = [
  { lang: 'zh / yue', model: 'SenseVoice-Small + ct-punc' },
  { lang: 'en / ja / ko', model: 'faster-whisper large-v3-turbo' },
  { lang: 'auto', model: '先检测语言，再进入对应路线' },
]

const outputs = [
  { fmt: 'JSON', desc: '结构化字幕与时间轴，便于二次处理与入库。' },
  { fmt: 'SRT', desc: '通用外挂字幕，兼容主流播放器与剪辑软件。' },
  { fmt: 'VTT', desc: '面向 Web 播放器的字幕格式，可直接嵌入页面。' },
]

const stats = [
  { value: '30s', label: 'VAD 单段上限' },
  { value: '5–8', label: '翻译批处理条数' },
  { value: '3', label: '字幕输出格式' },
  { value: '2', label: 'ASR 语言路由' },
]

const stack = [
  'Vue 3', 'TypeScript', 'Spring Boot', 'Python Worker', 'FFmpeg',
  'SenseVoice', 'faster-whisper', 'Ollama · Qwen3.5', 'Qwen3-Embedding',
  'Qdrant', 'MySQL', 'Redis Streams', 'MinIO',
]

const wave = [22, 40, 62, 34, 54, 78, 46, 30, 58, 72, 38, 26, 50, 66, 42, 28, 60, 44, 32, 54, 70, 36, 24, 48]
</script>

<template>
  <div class="page">
    <header class="nav">
      <a class="brand" href="#top">
        <span class="brand-mark">
          <svg viewBox="0 0 24 24" fill="none" aria-hidden="true">
            <path d="M8 5.5v13l10-6.5-10-6.5z" fill="currentColor" />
          </svg>
        </span>
        <span class="brand-name">VideoMind<span class="brand-ai">AI</span></span>
      </a>
      <nav class="nav-links">
        <a href="#features">核心能力</a>
        <a href="#pipeline">处理链路</a>
        <a href="#routes">语言路由</a>
        <a href="#outputs">字幕输出</a>
      </nav>
      <RouterLink class="nav-cta" to="/studio">进入工作台</RouterLink>
    </header>

    <main id="top">
      <section class="hero">
        <div class="hero-glow" aria-hidden="true"></div>
        <div class="hero-copy">
          <span class="badge"><span class="dot"></span>开源 · 长视频字幕生成与翻译系统</span>
          <h1>让每一部长视频，<br /><span class="grad">都拥有可靠的字幕</span></h1>
          <p class="lead">
            VideoMind AI 面向电影、课程与长视频，串起音频提取、VAD 分段、多语言 ASR、
            影视语境翻译到外挂字幕输出的完整链路，并基于字幕提供可溯源的 RAG 问答。
          </p>
          <div class="hero-actions">
            <RouterLink class="btn primary" to="/studio">进入工作台</RouterLink>
            <a class="btn ghost" href="#pipeline">查看技术架构</a>
          </div>
          <dl class="stats">
            <div v-for="s in stats" :key="s.label" class="stat">
              <dt>{{ s.value }}</dt>
              <dd>{{ s.label }}</dd>
            </div>
          </dl>
        </div>

        <div class="hero-visual" aria-hidden="true">
          <div class="player">
            <div class="player-top">
              <span class="player-title">Interstellar · 片段预览</span>
              <span class="player-tag">双语字幕</span>
            </div>
            <div class="screen">
              <div class="wave">
                <span v-for="(h, i) in wave" :key="i" :style="{ height: h + '%' }"></span>
              </div>
              <div class="timeline">
                <span class="progress"></span>
              </div>
              <div class="subtitle">
                <p class="sub-zh">我们曾经仰望星空，思考我们在宇宙中的位置。</p>
                <p class="sub-en">We used to look up at the sky and wonder at our place in the stars.</p>
              </div>
            </div>
            <div class="player-foot">
              <span class="chip">00:42:17</span>
              <span class="chip muted">SRT · 双语</span>
              <span class="chip ok">时间轴已校验</span>
            </div>
          </div>
        </div>
      </section>

      <section id="features" class="section">
        <div class="section-head">
          <span class="eyebrow">核心能力</span>
          <h2>围绕长视频字幕构建的完整闭环</h2>
          <p>不是单纯的语音转文字，而是从音频到可交付字幕、再到内容问答的系统化处理。</p>
        </div>
        <div class="grid">
          <article v-for="f in features" :key="f.title" class="card">
            <span class="icon">
              <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6"
                stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                <path :d="f.icon" />
              </svg>
            </span>
            <h3>{{ f.title }}</h3>
            <p>{{ f.desc }}</p>
          </article>
        </div>
      </section>

      <section id="pipeline" class="section">
        <div class="section-head">
          <span class="eyebrow">处理链路</span>
          <h2>从一段音频，到一份可用的字幕</h2>
          <p>Spring Boot 负责业务与队列，Python Worker 负责媒体处理、识别与翻译，职责边界清晰。</p>
        </div>
        <ol class="pipeline">
          <li v-for="(p, i) in pipeline" :key="p.name" class="step">
            <span class="step-no">{{ String(i + 1).padStart(2, '0') }}</span>
            <h3>{{ p.name }}</h3>
            <p>{{ p.desc }}</p>
          </li>
        </ol>
        <div class="arch">
          <span>Vue 3</span><i>→</i><span>Spring Boot API</span><i>→</i><span>Redis Streams</span>
          <i>→</i><span>Python AI Worker</span><i>→</i><span>MySQL / Qdrant / MinIO</span>
        </div>
      </section>

      <section id="routes" class="section">
        <div class="section-head">
          <span class="eyebrow">语言路由</span>
          <h2>按语种选择更合适的识别模型</h2>
          <p>长音频统一走分段识别，提示词只使用固定术语，避免错误在段落之间滚动放大。</p>
        </div>
        <div class="routes">
          <div v-for="r in routes" :key="r.lang" class="route">
            <span class="route-lang">{{ r.lang }}</span>
            <span class="route-arrow">→</span>
            <span class="route-model">{{ r.model }}</span>
          </div>
        </div>
      </section>

      <section id="outputs" class="section">
        <div class="section-head">
          <span class="eyebrow">字幕输出</span>
          <h2>一份内容，三种交付形态</h2>
          <p>SRT 与 VTT 都是派生文件，时间轴始终以 ASR 与程序整理的结果为准。</p>
        </div>
        <div class="outputs">
          <article v-for="o in outputs" :key="o.fmt" class="output">
            <span class="fmt">{{ o.fmt }}</span>
            <p>{{ o.desc }}</p>
          </article>
        </div>
      </section>

      <section class="section stack-section">
        <div class="section-head">
          <span class="eyebrow">技术栈</span>
          <h2>可替换、可扩展的组件组合</h2>
        </div>
        <ul class="stack">
          <li v-for="s in stack" :key="s">{{ s }}</li>
        </ul>
      </section>

      <section class="cta">
        <h2>让长视频的字幕，回归可靠与可维护</h2>
        <p>原文、纠错建议与译文分开保存，引用可回溯到时间戳与业务数据。</p>
        <RouterLink class="btn primary" to="/studio">开始上传视频</RouterLink>
      </section>
    </main>

    <footer class="footer">
      <span class="brand-name">VideoMind<span class="brand-ai">AI</span></span>
      <p>开源字幕生成与翻译系统 · 面向电影、课程与长视频</p>
    </footer>
  </div>
</template>
