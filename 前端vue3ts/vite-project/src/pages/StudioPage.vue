<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import type { ComponentPublicInstance } from 'vue'
import { RouterLink, useRouter } from 'vue-router'
import { ACCEPTED_EXTENSIONS, API_BASE_URL, MAX_FILE_BYTES, USE_MOCK } from '../config'
import { ApiError } from '../api/client'
import { deleteTask, getTask, listTasks, retryTask, setTaskRetention } from '../api/tasks'
import { uploadAndCreateTask } from '../api/uploads'
import { currentUser, isAdmin, isLocalAccount, logout, withToken } from '../auth/session'
import { claimTask, filterForUser } from '../auth/ownership'
import { useTaskPolling } from '../composables/useTaskPolling'
import StatusTimeline from '../components/StatusTimeline.vue'
import type {
  SourceLang,
  SubtitleFormat,
  SubtitleMode,
  TargetLang,
  TaskStage,
  TaskStatus,
  TaskSummary,
} from '../types/api'

const router = useRouter()
/** 只有管理员才显示「管理」入口；数据权限仍然由后端 /api/admin 判定 */
const isAdminUser = computed(() => isAdmin())

const fileInput = ref<HTMLInputElement | null>(null)
const subtitleInput = ref<HTMLInputElement | null>(null)
const selectedFile = ref<File | null>(null)
const selectedSubtitleFile = ref<File | null>(null)
const sourceLang = ref<SourceLang>('auto')
const targetLang = ref<TargetLang>('zh')
const dragActive = ref(false)

const uploading = ref(false)
const uploadProgress = ref(0)
const uploadError = ref('')

/**
 * 进度到 100% 只代表浏览器把文件传完了。
 * 服务端还要转码（HEVC 片约 27 秒）和算音频指纹，这段时间如果界面不吭声，
 * 用户会以为卡死。所以到 100% 之后改文案，别让它看起来停在原地。
 */
const uploadButtonText = computed(() => {
  if (!uploading.value) {
    return '上传并生成字幕'
  }
  return uploadProgress.value >= 100 ? '处理中，请稍候…' : `正在上传 ${uploadProgress.value}%`
})

const uploadStatusText = computed(() =>
  uploadProgress.value >= 100 ? '文件已传完，正在建任务…' : `${uploadProgress.value}%`,
)

/**
 * 传输结束、还在等后端确认（转码 + 算指纹 + 查片库）时，进度条就不再动。
 * 这种“停在 100%”的状态最容易被当成卡死，所以把它从进度条里摘出来，
 * 压成按钮下面一行小字，进度条本身直接收掉。
 */
const waitingServer = computed(() => uploading.value && uploadProgress.value >= 100)

/** 右下角轻提示：出现两秒自己消失，不遮挡视频和任务列表 */
const toastText = ref('')
let toastTimer: ReturnType<typeof setTimeout> | undefined

function showToast(text: string, ms = 2200) {
  toastText.value = text
  if (toastTimer) {
    clearTimeout(toastTimer)
  }
  toastTimer = setTimeout(() => {
    toastText.value = ''
  }, ms)
}

onUnmounted(() => {
  if (toastTimer) {
    clearTimeout(toastTimer)
  }
})

/** 任务进度做单调递增，避免后端进度抖动时进度条往回缩 */
const shownProgress = ref(0)

const tasks = ref<TaskSummary[]>([])
const listLoading = ref(false)
const listError = ref('')
const retryingId = ref('')
const retentionUpdatingId = ref('')
const confirmDeleteId = ref('')
const deletingId = ref('')

const {
  task: activeTask,
  error: pollError,
  polling,
  start: startPolling,
  stop: stopPolling,
} = useTaskPolling()

const activeSubtitles = computed(() => activeTask.value?.result?.subtitles ?? [])
const DOWNLOAD_FORMATS: SubtitleFormat[] = ['srt', 'vtt', 'json']
const DOWNLOAD_LABELS: Record<SubtitleFormat, string> = {
  srt: '下载双语 SRT',
  vtt: '下载双语 VTT',
  json: '下载字幕 JSON',
}
const activeDownloads = computed(() =>
  DOWNLOAD_FORMATS.flatMap((format) => {
    const url = activeTask.value?.result?.downloads?.[format]
    // 下载链接是后端拼好的相对路径，这里补上 token，否则 <a> 请求会被判成匿名
    return url ? [{ format, label: DOWNLOAD_LABELS[format], url: withToken(url) }] : []
  }),
)

const videoEl = ref<HTMLVideoElement | null>(null)
const playerShellEl = ref<HTMLElement | null>(null)
const isFullscreen = ref(false)
const playerError = ref(false)
const playerCollapsed = ref(false)
const subtitlesExpanded = ref(false)
const activeSubtitleMode = ref<SubtitleMode>('bilingual')

const SUBTITLE_MODE_LABELS: Record<SubtitleMode, string> = {
  source: '原文',
  translation: '译文',
  bilingual: '双语',
}

/** 收起时不显示任何字幕，展开时显示全部（后端预览上限 50 条） */
const visibleSubtitles = computed(() =>
  subtitlesExpanded.value ? activeSubtitles.value : [],
)

/** 我们的字幕是否显示；关掉后视频自带字幕也不会出现（软字幕统一屏蔽） */
const subtitlesVisible = ref(true)
/** 浏览器暴露的内嵌软字幕轨道数；硬字幕（烧进画面）无法从 DOM 检测 */
const embeddedSubtitleCount = ref(0)

/** 视频自带的软字幕一律设为 disabled，避免和系统生成的字幕重叠 */
function disableEmbeddedSubtitles() {
  const el = videoEl.value
  if (!el) {
    return
  }
  const tracks = Array.from(el.textTracks)
  tracks.forEach((track) => {
    track.mode = 'disabled'
  })
  embeddedSubtitleCount.value = tracks.length
}

/** 部分容器的字幕轨道在 metadata 之后才加载，补一个 addtrack 监听 */
function onTrackAdded(event: TrackEvent) {
  if (event.track) {
    event.track.mode = 'disabled'
  }
  embeddedSubtitleCount.value = videoEl.value?.textTracks.length ?? 0
}

/** 模板里的 ref 位于 v-for 内，Vue 会收集成数组，用函数 ref 精确取到当前播放器 */
function setVideoEl(el: Element | ComponentPublicInstance | null) {
  // 卸载时传 null 可能晚于新播放器挂载，这里只接收真实元素，避免把引用清空
  if (el instanceof HTMLVideoElement) {
    videoEl.value = el
    if (el.dataset.trackGuard !== '1') {
      el.dataset.trackGuard = '1'
      el.textTracks.addEventListener('addtrack', onTrackAdded)
    }
  }
}

/** 同上：播放器外壳在 v-for 内，普通 ref 会得到数组，必须用函数 ref */
function setPlayerShellEl(el: Element | ComponentPublicInstance | null) {
  if (el instanceof HTMLElement) {
    playerShellEl.value = el
  }
}

const videoUrl = computed(() => {
  const task = activeTask.value
  // <video> 不带 Authorization，token 只能走查询串
  return task ? withToken(`${API_BASE_URL}/tasks/${encodeURIComponent(task.taskId)}/video`) : ''
})

const subtitleTrackUrl = computed(() => {
  const task = activeTask.value
  return task
    ? withToken(
        `${API_BASE_URL}/tasks/${encodeURIComponent(task.taskId)}/subtitles?format=vtt&disposition=inline&mode=${activeSubtitleMode.value}`,
      )
    : ''
})

interface SubtitleCue {
  start: number
  end: number
  lines: string[]
}

const cues = ref<SubtitleCue[]>([])
const currentPlaybackTime = ref(0)
let cueRequestId = 0

const activeCueLines = computed(() => {
  const t = currentPlaybackTime.value
  const cue = cues.value.find((item) => t >= item.start && t < item.end)
  return cue ? cue.lines : []
})

/** 电影字幕习惯不带句末句号，问号感叹号保留；省略号不动 */
function tidyLine(line: string) {
  if (line.endsWith('...')) {
    return line
  }
  return line.replace(/[。．]$/, '').replace(/\.$/, '')
}

function timecodeToSeconds(value: string) {
  const parts = value.split(':').map(Number)
  if (parts.length === 3) {
    return parts[0] * 3600 + parts[1] * 60 + parts[2]
  }
  if (parts.length === 2) {
    return parts[0] * 60 + parts[1]
  }
  return 0
}

function parseVtt(text: string): SubtitleCue[] {
  const blocks = text.replace(/\r/g, '').split(/\n{2,}/)
  const parsed: SubtitleCue[] = []
  for (const block of blocks) {
    const rows = block.split('\n').filter((row) => row.trim())
    const timingIndex = rows.findIndex((row) => row.includes('-->'))
    if (timingIndex === -1) {
      continue
    }
    const [startRaw, endRaw] = rows[timingIndex].split('-->')
    const start = timecodeToSeconds(startRaw.trim())
    const end = timecodeToSeconds(endRaw.trim().split(/\s+/)[0])
    const lines = rows
      .slice(timingIndex + 1)
      .map((row) => tidyLine(row.replace(/<[^>]+>/g, '').trim()))
      .filter(Boolean)
    if (lines.length) {
      parsed.push({ start, end, lines })
    }
  }
  return parsed
}

async function loadCues() {
  const url = subtitleTrackUrl.value
  const requestId = ++cueRequestId
  if (!url) {
    cues.value = []
    return
  }
  try {
    const response = await fetch(url)
    if (!response.ok) {
      throw new Error(String(response.status))
    }
    const text = await response.text()
    if (requestId !== cueRequestId) {
      return
    }
    const parsed = parseVtt(text)
    // 双语轨道是“原文在前、译文在后”，播放时让译文在上更符合中文阅读习惯
    cues.value =
      activeSubtitleMode.value === 'bilingual'
        ? parsed.map((cue) => ({ ...cue, lines: [...cue.lines].reverse() }))
        : parsed
  } catch {
    if (requestId === cueRequestId) {
      cues.value = []
    }
  }
}

watch(subtitleTrackUrl, () => void loadCues(), { immediate: true })

function onPlaybackTime(event: Event) {
  currentPlaybackTime.value = (event.target as HTMLVideoElement).currentTime
}

/**
 * 播放看门狗。
 *
 * 视频播放中途停住有两种来源：流没接上（后端 / 代理），或者解码器自己卡住。
 * 前者用户会看到「缓冲转圈」，后者画面就定住了、进度条也不动。
 * 两种情况都可以靠重新加载同一条流救回来，不必刷新整个页面。
 *
 * 判定：进入 waiting 后 4 秒还没回到可以连续播放的状态（readyState < 3），
 * 就记下当前时间、重新 load 一次，再跳回原位置继续播。
 */
let stallTimer: ReturnType<typeof setTimeout> | undefined
let recoveringTimer: ReturnType<typeof setTimeout> | undefined

function clearStallTimer() {
  if (stallTimer) {
    clearTimeout(stallTimer)
    stallTimer = undefined
  }
}

function onVideoWaiting() {
  clearStallTimer()
  stallTimer = setTimeout(() => {
    const el = videoEl.value
    if (!el || el.paused || el.readyState >= 3) {
      return
    }
    recoverPlayback(el)
  }, 4000)
}

/** 能连续播放或有数据进来，就算恢复了 */
function onVideoFlowing() {
  clearStallTimer()
  if (recoveringTimer) {
    clearTimeout(recoveringTimer)
    recoveringTimer = undefined
  }
}

function recoverPlayback(el: HTMLVideoElement) {
  const resumeAt = el.currentTime
  try {
    el.load()
  } catch {
    return
  }
  el.addEventListener(
    'loadedmetadata',
    () => {
      // 往回退一点，避免正好落在同一个卡点上
      const duration = Number.isFinite(el.duration) ? el.duration : resumeAt
      el.currentTime = Math.max(0, Math.min(resumeAt + 0.2, duration - 0.1))
      void el.play().catch(() => {})
      showToast('播放中断，已自动重连', 1600)
    },
    { once: true },
  )
  // loadedmetadata 一直不来（文件被删等）就不要挂着了
  recoveringTimer = setTimeout(() => {
    if (el.readyState === 0) {
      playerError.value = true
    }
  }, 15000)
}

/** 模式变化会改变 subtitleTrackUrl，watch 会重新拉取对应字幕 */
function switchSubtitleMode(mode: SubtitleMode) {
  activeSubtitleMode.value = mode
}

/** 点击字幕时把播放头移到该条开始时间并继续播放 */
function seekTo(ms: number) {
  const el = videoEl.value
  if (!el || !el.isConnected) {
    return
  }
  // 播放器收起时先展开，避免操作到一个不可见的元素
  playerCollapsed.value = false
  el.currentTime = ms / 1000
  void el.play()
}

/** 收起播放器前先暂停，避免隐藏后声音继续播放 */
function togglePlayer() {
  if (!playerCollapsed.value) {
    videoEl.value?.pause()
  }
  playerCollapsed.value = !playerCollapsed.value
}

/** 全屏时点击画面切换播放/暂停 */
function togglePlayback() {
  const el = videoEl.value
  if (!el || !el.isConnected) {
    return
  }
  if (el.paused) {
    void el.play().catch(() => {})
  } else {
    el.pause()
  }
}

/** 部分浏览器（如 iPhone Safari）没有元素级全屏 API，按钮直接隐藏 */
const fullscreenSupported = computed(() => {
  const doc = document as Document & { webkitFullscreenEnabled?: boolean }
  return Boolean(doc.fullscreenEnabled || doc.webkitFullscreenEnabled)
})

/** 兼容旧版 Safari 的 webkit 前缀全屏 API */
function currentFullscreenElement(): Element | null {
  const doc = document as Document & { webkitFullscreenElement?: Element | null }
  return doc.fullscreenElement ?? doc.webkitFullscreenElement ?? null
}

/**
 * 原生 controls 的全屏只放大 video 元素，外部的字幕层会被挡在顶层之外。
 * 所以隐藏原生全屏按钮，改为全屏整个播放器外壳，字幕才能一起进入全屏。
 */
async function toggleFullscreen() {
  const shell = playerShellEl.value as
    | (HTMLElement & { webkitRequestFullscreen?: () => void })
    | null
  if (!shell) {
    return
  }
  try {
    if (currentFullscreenElement() === shell) {
      const doc = document as Document & { webkitExitFullscreen?: () => void }
      if (doc.exitFullscreen) {
        await doc.exitFullscreen()
      } else {
        doc.webkitExitFullscreen?.()
      }
    } else if (shell.requestFullscreen) {
      await shell.requestFullscreen()
    } else {
      shell.webkitRequestFullscreen?.()
    }
  } catch {
    // 浏览器拒绝全屏请求时保持原状
  }
}

function syncFullscreenState() {
  isFullscreen.value = currentFullscreenElement() === playerShellEl.value
}

/**
 * 退出按钮与字幕位置共用一个“鼠标活跃”状态：
 * 静止 2 秒后按钮隐藏、字幕下沉到贴近画面底部；移动或暂停时字幕抬高避开控制条。
 */
const exitButtonVisible = ref(false)
const mouseActive = ref(false)
const isPlaying = ref(false)
let exitButtonTimer: number | null = null
let lastMouseMoveAt = 0

const subtitleRaised = computed(() => mouseActive.value || !isPlaying.value)

function clearExitButtonTimer() {
  if (exitButtonTimer !== null) {
    window.clearTimeout(exitButtonTimer)
    exitButtonTimer = null
  }
}

function scheduleIdle() {
  clearExitButtonTimer()
  exitButtonTimer = window.setTimeout(() => {
    exitButtonTimer = null
    exitButtonVisible.value = false
    mouseActive.value = false
  }, 2000)
}

function showExitButtonBriefly() {
  exitButtonVisible.value = true
  mouseActive.value = true
  scheduleIdle()
}

function onPlayerMouseMove() {
  // 鼠标事件很密集，节流到 100ms，避免频繁重建定时器
  const now = Date.now()
  if (now - lastMouseMoveAt < 100) {
    return
  }
  lastMouseMoveAt = now
  mouseActive.value = true
  if (isFullscreen.value) {
    exitButtonVisible.value = true
  }
  scheduleIdle()
}

function keepExitButtonVisible() {
  clearExitButtonTimer()
  exitButtonVisible.value = true
  mouseActive.value = true
}

watch(isFullscreen, (value) => {
  if (value) {
    showExitButtonBriefly()
  } else {
    clearExitButtonTimer()
    exitButtonVisible.value = false
    mouseActive.value = false
  }
})

onMounted(() => {
  document.addEventListener('fullscreenchange', syncFullscreenState)
  document.addEventListener('webkitfullscreenchange', syncFullscreenState)
})
onUnmounted(() => {
  document.removeEventListener('fullscreenchange', syncFullscreenState)
  document.removeEventListener('webkitfullscreenchange', syncFullscreenState)
  clearExitButtonTimer()
})

const sourceOptions: { value: SourceLang; label: string }[] = [
  { value: 'auto', label: '自动检测' },
  { value: 'zh', label: '中文' },
  { value: 'yue', label: '粤语' },
  { value: 'en', label: '英语' },
  { value: 'ja', label: '日语' },
  { value: 'ko', label: '韩语' },
]

const targetOptions: { value: TargetLang; label: string }[] = [
  { value: 'zh', label: '中文' },
  { value: 'en', label: '英语' },
  { value: 'ja', label: '日语' },
  { value: 'ko', label: '韩语' },
]

const STATUS_TEXT: Record<TaskStatus, string> = {
  PENDING: '准备中',
  QUEUED: '排队中',
  RUNNING: '处理中',
  SUCCEEDED: '已完成',
  FAILED: '失败',
  CANCELLED: '已取消',
}

const STAGE_TEXT: Record<TaskStage, string> = {
  EXTRACT_AUDIO: '提取音频',
  VAD: '语音分段',
  ASR: '语音识别',
  TRANSLATE: '语境翻译',
  RENDER: '生成字幕',
}

watch(activeTask, (value) => {
  if (!value) {
    return
  }
  shownProgress.value = Math.max(shownProgress.value, value.progress)
  const summary: TaskSummary = {
    taskId: value.taskId,
    fileName: value.fileName,
    status: value.status,
    stage: value.stage,
    progress: value.progress,
    errorCode: value.errorCode,
    errorMessage: value.errorMessage,
    createdAt: value.createdAt,
    updatedAt: value.updatedAt,
    expiresAt: value.expiresAt,
    retainForever: value.retainForever,
  }
  const index = tasks.value.findIndex((item) => item.taskId === value.taskId)
  if (index >= 0) {
    tasks.value[index] = summary
  } else {
    tasks.value.unshift(summary)
  }
})

function statusText(status: TaskStatus): string {
  return STATUS_TEXT[status]
}

function stageText(stage: TaskStage | null): string {
  return stage ? STAGE_TEXT[stage] : ''
}

function formatBytes(bytes: number): string {
  if (bytes >= 1024 * 1024 * 1024) {
    return `${(bytes / (1024 * 1024 * 1024)).toFixed(1)} GB`
  }
  if (bytes >= 1024 * 1024) {
    return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
  }
  if (bytes >= 1024) {
    return `${(bytes / 1024).toFixed(0)} KB`
  }
  return `${bytes} B`
}

function formatTime(iso: string): string {
  const date = new Date(iso)
  return Number.isNaN(date.getTime()) ? iso : date.toLocaleString('zh-CN', { hour12: false })
}

function formatMs(ms: number): string {
  const total = Math.floor(ms / 1000)
  const minutes = String(Math.floor(total / 60)).padStart(2, '0')
  const seconds = String(total % 60).padStart(2, '0')
  return `${minutes}:${seconds}`
}

/** 卡片进度条宽度：当前选中的任务用单调递增值，其余用后端原值 */
function barWidth(item: TaskSummary): number {
  const value = activeTask.value?.taskId === item.taskId ? shownProgress.value : item.progress
  return Math.max(0, Math.min(100, value))
}

function pickFile() {
  if (uploading.value) {
    return
  }
  fileInput.value?.click()
}

function applyFile(file: File) {
  uploadError.value = ''
  const ext = file.name.split('.').pop()?.toLowerCase() ?? ''
  if (!ACCEPTED_EXTENSIONS.includes(ext)) {
    uploadError.value = `不支持的格式 .${ext}，请上传 ${ACCEPTED_EXTENSIONS.join(' / ')}`
    return
  }
  if (file.size > MAX_FILE_BYTES) {
    uploadError.value = `文件 ${formatBytes(file.size)}，超过 ${formatBytes(MAX_FILE_BYTES)} 上限`
    return
  }
  selectedFile.value = file
}

function onFileChange(event: Event) {
  const target = event.target as HTMLInputElement
  const file = target.files?.[0]
  if (file) {
    applyFile(file)
  }
  target.value = ''
}

function onDrop(event: DragEvent) {
  dragActive.value = false
  const file = event.dataTransfer?.files?.[0]
  if (file) {
    applyFile(file)
  }
}

function clearFile() {
  selectedFile.value = null
  selectedSubtitleFile.value = null
  uploadProgress.value = 0
  uploadError.value = ''
}

function pickSubtitle() {
  if (!uploading.value) {
    subtitleInput.value?.click()
  }
}

function onSubtitleChange(event: Event) {
  const target = event.target as HTMLInputElement
  const file = target.files?.[0]
  if (file) {
    if (!file.name.toLowerCase().endsWith('.srt')) {
      uploadError.value = '导入字幕只支持 SRT'
    } else {
      selectedSubtitleFile.value = file
      uploadError.value = ''
      if (sourceLang.value === 'auto') {
        uploadError.value = '导入 SRT 时请在下方明确选择源语言'
      }
    }
  }
  target.value = ''
}

function clearSubtitle() {
  selectedSubtitleFile.value = null
}

async function loadTasks() {
  listLoading.value = true
  listError.value = ''
  try {
    const response = await listTasks({ page: 1, size: 20 })
    // 后端已按 token 过滤；只有浏览器本地模拟账号才需要前端补一层归属过滤
    const userId = currentUser.value?.userId
    tasks.value = userId && isLocalAccount() ? filterForUser(response.items, userId) : response.items
  } catch (err) {
    listError.value = err instanceof ApiError ? err.message : '任务列表加载失败'
  } finally {
    listLoading.value = false
  }
}

async function submit() {
  const file = selectedFile.value
  if (!file || uploading.value) {
    return
  }
  if (selectedSubtitleFile.value && sourceLang.value === 'auto') {
    uploadError.value = '导入 SRT 时请先明确选择源语言'
    return
  }

  uploading.value = true
  uploadError.value = ''
  uploadProgress.value = 0

  try {
    // 一次请求完成「上传 + 建任务」，进度来自 XHR 的真实上传事件
    const created = await uploadAndCreateTask(
      file,
      {
        sourceLang: sourceLang.value,
        targetLang: targetLang.value,
        subtitleFile: selectedSubtitleFile.value,
      },
      (percent) => {
        uploadProgress.value = percent
      },
    )

    selectedFile.value = null
    selectedSubtitleFile.value = null
    uploadProgress.value = 0
    // 本地模拟账号需要手工登记归属；走后端时任务创建即带 user_id，不用再记
    if (currentUser.value && isLocalAccount()) {
      claimTask(created.taskId, currentUser.value.userId)
    }
    await loadTasks()
    openTask(created.taskId)
    showToast('已加入任务，字幕在后台生成，可以继续看其它视频')
  } catch (err) {
    uploadError.value = err instanceof ApiError ? err.message : '上传失败，请重试'
    showToast(uploadError.value, 2800)
  } finally {
    uploading.value = false
  }
}

function openTask(taskId: string) {
  // 全屏时不再重新打开任务：startPolling 会清空 task，详情卸载会让浏览器自动退出全屏
  if (isFullscreen.value) {
    return
  }
  shownProgress.value = 0
  playerError.value = false
  playerCollapsed.value = false
  subtitlesExpanded.value = false
  subtitlesVisible.value = true
  embeddedSubtitleCount.value = 0
  activeSubtitleMode.value = 'bilingual'
  confirmDeleteId.value = ''
  startPolling(taskId)
}

async function toggleRetention(item: TaskSummary) {
  if (retentionUpdatingId.value) {
    return
  }
  retentionUpdatingId.value = item.taskId
  listError.value = ''
  try {
    await setTaskRetention(item.taskId, !item.retainForever)
    await loadTasks()
    if (activeTask.value?.taskId === item.taskId) {
      activeTask.value = await getTask(item.taskId)
    }
  } catch (err) {
    listError.value = err instanceof ApiError ? err.message : '更新保留策略失败'
  } finally {
    retentionUpdatingId.value = ''
  }
}

async function retry(item: TaskSummary) {
  if (retryingId.value) {
    return
  }
  retryingId.value = item.taskId
  listError.value = ''
  try {
    const created = await retryTask(item.taskId)
    await loadTasks()
    startPolling(created.taskId)
  } catch (err) {
    listError.value = err instanceof ApiError ? err.message : '重试失败，请稍后重试'
  } finally {
    retryingId.value = ''
  }
}

function requestDelete(taskId: string) {
  confirmDeleteId.value = taskId
}

function cancelDelete() {
  confirmDeleteId.value = ''
}

async function confirmDelete(item: TaskSummary) {
  if (deletingId.value) {
    return
  }
  deletingId.value = item.taskId
  listError.value = ''
  try {
    await deleteTask(item.taskId)
    // 删掉的是当前正在看的任务时，停止轮询并清空详情，避免继续请求已不存在的记录
    if (activeTask.value?.taskId === item.taskId) {
      stopPolling()
      activeTask.value = null
      shownProgress.value = 0
    }
    confirmDeleteId.value = ''
    await loadTasks()
  } catch (err) {
    listError.value = err instanceof ApiError ? err.message : '删除失败，请稍后重试'
  } finally {
    deletingId.value = ''
  }
}

/** 退出登录：先停轮询再清 token，避免退出后还在拉别人的任务详情 */
async function signOut() {
  stopPolling()
  logout()
  await router.replace('/login')
}

onMounted(loadTasks)
</script>

<template>
  <div class="studio">
    <header class="studio-top">
      <RouterLink class="studio-brand" to="/">
        <span class="studio-mark">
          <svg viewBox="0 0 24 24" fill="none" aria-hidden="true">
            <path d="M8 5.5v13l10-6.5-10-6.5z" fill="currentColor" />
          </svg>
        </span>
        <span>VideoMind<span class="studio-ai">AI</span></span>
      </RouterLink>
      <nav class="studio-links">
        <RouterLink to="/">官网首页</RouterLink>
        <span class="studio-chip">工作台</span>
        <template v-if="currentUser">
          <RouterLink v-if="isAdminUser" to="/admin" class="studio-admin">管理</RouterLink>
          <span class="studio-user" :title="`当前账号：${currentUser.username}`">
            {{ currentUser.username }}
          </span>
          <button class="studio-signout" type="button" @click="signOut">退出</button>
        </template>
        <RouterLink v-else to="/login">登录</RouterLink>
      </nav>
    </header>

    <main class="studio-main">
      <header>
        <p class="studio-eyebrow">工作台</p>
        <h1 class="studio-title">上传视频，生成双语字幕</h1>
        <p class="studio-sub">
          选择一个视频文件，后端会完成音频提取、语音识别与语境翻译。上传后可以在这里实时查看任务进度和字幕结果。
        </p>
      </header>

      <div class="studio-grid">
        <section class="panel">
          <h2 class="panel-title">1. 选择文件</h2>

          <div
            class="dropzone"
            :class="{ active: dragActive, disabled: uploading }"
            role="button"
            tabindex="0"
            @click="pickFile"
            @keydown.enter.prevent="pickFile"
            @keydown.space.prevent="pickFile"
            @dragover.prevent="dragActive = true"
            @dragleave.prevent="dragActive = false"
            @drop.prevent="onDrop"
          >
            <template v-if="selectedFile">
              <p class="file-name">{{ selectedFile.name }}</p>
              <p class="file-meta">{{ formatBytes(selectedFile.size) }}</p>
              <button class="link-btn" type="button" @click.stop="clearFile">重新选择</button>
            </template>
            <template v-else>
              <p class="dz-title">拖拽视频到这里，或点击选择</p>
              <p class="dz-hint">
                支持 {{ ACCEPTED_EXTENSIONS.join(' / ') }}，单文件最大
                {{ formatBytes(MAX_FILE_BYTES) }}
              </p>
            </template>
            <input
              ref="fileInput"
              class="visually-hidden"
              type="file"
              accept="video/*,audio/*,.mkv"
              @change="onFileChange"
              @click.stop
            />
          </div>

          <div class="lang-row">
            <label class="field">
              <span>原语言</span>
              <select v-model="sourceLang" :disabled="uploading">
                <option v-for="item in sourceOptions" :key="item.value" :value="item.value">
                  {{ item.label }}
                </option>
              </select>
            </label>
            <label class="field">
              <span>目标语言</span>
              <select v-model="targetLang" :disabled="uploading">
                <option v-for="item in targetOptions" :key="item.value" :value="item.value">
                  {{ item.label }}
                </option>
              </select>
            </label>
          </div>

          <p class="formats">输出格式：SRT · VTT · JSON</p>

          <div class="subtitle-import">
            <input
              ref="subtitleInput"
              class="visually-hidden"
              type="file"
              accept=".srt"
              @change="onSubtitleChange"
            />
            <button
              class="ghost-btn subtitle-pick"
              type="button"
              :disabled="uploading"
              @click="pickSubtitle"
            >
              {{ selectedSubtitleFile ? '更换已有字幕' : '导入已有 SRT（可选）' }}
            </button>
            <button
              v-if="selectedSubtitleFile"
              class="link-btn"
              type="button"
              :disabled="uploading"
              @click="clearSubtitle"
            >
              移除
            </button>
          </div>
          <p v-if="selectedSubtitleFile" class="subtitle-file-name">
            将跳过 ASR，直接翻译：{{ selectedSubtitleFile.name }}
          </p>

          <button
            class="primary-btn"
            type="button"
            :disabled="!selectedFile || uploading"
            @click="submit"
          >
            {{ uploadButtonText }}
          </button>

          <div v-if="uploading && !waitingServer" class="progress">
            <div class="progress-bar"><span :style="{ width: uploadProgress + '%' }"></span></div>
            <span class="progress-text">{{ uploadStatusText }}</span>
          </div>
          <p v-if="waitingServer" class="waiting-note">
            文件已传完，服务端在建任务，稍后会自动出现在下面列表里
          </p>

          <p v-if="uploadError" class="error-text">{{ uploadError }}</p>
          <p v-if="USE_MOCK" class="mock-note">
            当前为 Mock 演示模式：不会上传真实文件，任务进度为模拟数据。后端就绪后把
            <code>src/config.ts</code> 里的 <code>USE_MOCK</code> 改为 false 即可联调。
          </p>
        </section>

        <section class="panel">
          <div class="panel-head">
            <h2 class="panel-title">2. 任务</h2>
            <button class="ghost-btn" type="button" :disabled="listLoading" @click="loadTasks">
              {{ listLoading ? '刷新中…' : '刷新' }}
            </button>
          </div>

          <p v-if="listError" class="error-text">{{ listError }}</p>
          <p v-if="!tasks.length && !listLoading" class="empty">还没有任务，先上传一个视频试试。</p>

          <ul v-if="tasks.length" class="task-list">
            <li
              v-for="item in tasks"
              :key="item.taskId"
              class="task-card"
              :class="{ selected: activeTask?.taskId === item.taskId }"
              role="button"
              tabindex="0"
              @click="openTask(item.taskId)"
              @keydown.enter.prevent="openTask(item.taskId)"
            >
              <div class="task-head">
                <div>
                  <p class="task-name">{{ item.fileName }}</p>
                  <p class="task-meta">{{ formatTime(item.createdAt) }}</p>
                </div>
                <span class="status-pill" :data-status="item.status">
                  {{ statusText(item.status) }}
                </span>
              </div>

              <StatusTimeline :status="item.status" :stage="item.stage" />

              <div class="task-bar" :data-status="item.status">
                <span :style="{ width: barWidth(item) + '%' }"></span>
              </div>

              <div class="task-foot">
                <span>{{ item.progress }}%</span>
                <span v-if="item.stage">{{ stageText(item.stage) }}</span>
                <span v-if="item.errorMessage" class="task-error">{{ item.errorMessage }}</span>
              </div>

              <div v-if="activeTask && activeTask.taskId === item.taskId" class="task-detail">
                <p v-if="polling" class="detail-note">正在实时刷新进度…</p>
                <p v-if="pollError" class="error-text">{{ pollError.message }}</p>

                <template v-if="activeTask.status === 'SUCCEEDED'">
                  <div v-show="!playerCollapsed">
                    <div class="subtitle-mode-row">
                      <button
                        v-for="mode in (['source', 'translation', 'bilingual'] as SubtitleMode[])"
                        :key="mode"
                        class="subtitle-mode-btn"
                        :class="{ active: activeSubtitleMode === mode }"
                        type="button"
                        @click.stop="switchSubtitleMode(mode)"
                      >
                        {{ SUBTITLE_MODE_LABELS[mode] }}
                      </button>
                    </div>
                    <div
                      :ref="setPlayerShellEl"
                      class="player-shell"
                      @click.stop
                      @keydown.stop
                      @mousemove="onPlayerMouseMove"
                    >
                      <video
                        :ref="setVideoEl"
                        class="player"
                        controls
                        controlslist="nofullscreen"
                        playsinline
                        preload="metadata"
                        :src="videoUrl"
                        @error="playerError = true"
                        @loadedmetadata="disableEmbeddedSubtitles"
                        @timeupdate="onPlaybackTime"
                        @seeked="onPlaybackTime"
                        @waiting="onVideoWaiting"
                        @stalled="onVideoWaiting"
                        @playing="onVideoFlowing"
                        @canplay="onVideoFlowing"
                        @play="isPlaying = true"
                        @pause="isPlaying = false"
                      ></video>
                      <div class="player-hitarea" @click="togglePlayback"></div>
                      <div
                        v-if="activeCueLines.length && subtitlesVisible"
                        class="subtitle-overlay"
                        :class="{ raised: subtitleRaised }"
                      >
                        <p
                          v-for="(line, index) in activeCueLines"
                          :key="index"
                          class="subtitle-line"
                          :class="{ secondary: index > 0 }"
                        >
                          {{ line }}
                        </p>
                      </div>
                      <button
                        v-show="isFullscreen && exitButtonVisible"
                        class="player-exit-btn"
                        type="button"
                        @click.stop="toggleFullscreen"
                        @mouseenter="keepExitButtonVisible"
                        @mouseleave="showExitButtonBriefly"
                      >
                        退出全屏
                      </button>
                    </div>
                    <p v-if="playerError" class="player-warning">
                      该文件格式浏览器无法直接播放（常见于 mkv 或 H.265 编码），可以先下载字幕文件使用。
                    </p>
                  </div>
                  <div class="player-actions">
                    <button
                      class="ghost-btn"
                      type="button"
                      @click.stop="subtitlesVisible = !subtitlesVisible"
                    >
                      {{ subtitlesVisible ? '隐藏字幕' : '显示字幕' }}
                    </button>
                    <button
                      class="ghost-btn"
                      type="button"
                      @click.stop="togglePlayer"
                    >
                      {{ playerCollapsed ? '展开视频' : '收起视频' }}
                    </button>
                    <button
                      v-if="fullscreenSupported"
                      class="ghost-btn"
                      type="button"
                      @click.stop="toggleFullscreen"
                    >
                      {{ isFullscreen ? '退出全屏' : '全屏' }}
                    </button>
                  </div>
                  <p v-if="embeddedSubtitleCount > 0" class="player-hint">
                    检测到视频自带 {{ embeddedSubtitleCount }} 条软字幕，已自动屏蔽，只显示系统生成的字幕
                  </p>
                </template>

                <template v-if="activeSubtitles.length">
                  <template v-if="subtitlesExpanded">
                    <p class="detail-title">
                      字幕预览（共 {{ activeTask.result?.subtitleCount ?? activeSubtitles.length }} 条）
                    </p>
                    <ul class="sub-list">
                      <li
                        v-for="line in visibleSubtitles"
                        :key="line.id"
                        class="sub-item"
                        role="button"
                        tabindex="0"
                        @click.stop="seekTo(line.startMs)"
                        @keydown.enter.prevent="seekTo(line.startMs)"
                      >
                        <span class="sub-time">{{ formatMs(line.startMs) }} → {{ formatMs(line.endMs) }}</span>
                        <p class="sub-src">{{ line.sourceText }}</p>
                        <p v-if="line.translatedText" class="sub-dst">{{ line.translatedText }}</p>
                      </li>
                    </ul>
                  </template>
                  <button
                    class="ghost-btn subtitle-toggle"
                    type="button"
                    @click.stop="subtitlesExpanded = !subtitlesExpanded"
                  >
                    {{ subtitlesExpanded ? '收起' : `展开前 ${activeSubtitles.length} 条` }}
                  </button>
                  <div v-if="activeDownloads.length" class="download-list">
                    <a
                      v-for="item in activeDownloads"
                      :key="item.format"
                      class="download-link"
                      :href="item.url"
                      @click.stop
                    >
                      {{ item.label }}
                    </a>
                  </div>
                </template>

                <div class="retention-row">
                  <span>
                    {{
                      item.retainForever
                        ? '该任务已永久保留'
                        : item.expiresAt
                          ? `自动清理时间：${formatTime(item.expiresAt)}`
                          : '未设置自动清理时间'
                    }}
                  </span>
                  <button
                    class="ghost-btn"
                    type="button"
                    :disabled="retentionUpdatingId === item.taskId"
                    @click.stop="toggleRetention(item)"
                  >
                    {{
                      retentionUpdatingId === item.taskId
                        ? '更新中…'
                        : item.retainForever
                          ? '取消永久保留'
                          : '永久保留'
                    }}
                  </button>
                </div>

                <button
                  v-if="activeTask.status === 'FAILED'"
                  class="ghost-btn retry-btn"
                  type="button"
                  :disabled="retryingId === item.taskId"
                  @click.stop="retry(item)"
                >
                  {{ retryingId === item.taskId ? '重试中…' : '重试任务' }}
                </button>
              </div>

              <div class="task-actions">
                <template v-if="confirmDeleteId === item.taskId">
                  <span class="delete-hint">删除后视频和字幕都无法恢复</span>
                  <button
                    class="ghost-btn delete-btn"
                    type="button"
                    :disabled="deletingId === item.taskId"
                    @click.stop="confirmDelete(item)"
                  >
                    {{ deletingId === item.taskId ? '删除中…' : '确认删除' }}
                  </button>
                  <button
                    class="ghost-btn"
                    type="button"
                    :disabled="deletingId === item.taskId"
                    @click.stop="cancelDelete"
                  >
                    取消
                  </button>
                </template>
                <button
                  v-else
                  class="ghost-btn delete-btn"
                  type="button"
                  :disabled="item.status === 'RUNNING'"
                  :title="item.status === 'RUNNING' ? '任务正在处理，等它结束才能删' : ''"
                  @click.stop="requestDelete(item.taskId)"
                >
                  删除
                </button>
              </div>
            </li>
          </ul>
        </section>
      </div>
    </main>

    <Transition name="toast-fade">
      <div v-if="toastText" class="toast">{{ toastText }}</div>
    </Transition>
  </div>
</template>

<style scoped>
.studio {
  width: min(1180px, 100% - 48px);
  margin: 0 auto;
  padding-bottom: 72px;
  /* 让本页内容自成合成层，避免页面级渐变背景在视频解码时被错误绘制到内容之上 */
  isolation: isolate;
  position: relative;
  z-index: 0;
}

.studio-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 20px 0;
  border-bottom: 1px solid var(--border);
}

.studio-brand {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  font-weight: 700;
  font-size: 17px;
}

.studio-mark {
  display: grid;
  place-items: center;
  width: 30px;
  height: 30px;
  border-radius: 9px;
  color: #04231f;
  background: linear-gradient(135deg, var(--accent), var(--accent-3));
}

.studio-mark svg {
  width: 15px;
  height: 15px;
}

.studio-ai {
  color: var(--accent);
  margin-left: 3px;
}

.studio-links {
  display: flex;
  align-items: center;
  gap: 16px;
  font-size: 14px;
  color: var(--muted);
}

.studio-links a:hover {
  color: var(--text);
}

.studio-chip {
  padding: 6px 14px;
  border-radius: 999px;
  font-size: 12.5px;
  color: var(--accent);
  background: rgba(94, 234, 212, 0.1);
  border: 1px solid rgba(94, 234, 212, 0.3);
}

.studio-admin {
  padding: 2px 9px;
  border-radius: 999px;
  border: 1px solid rgba(94, 234, 212, 0.4);
  font-size: 12.5px;
  color: var(--accent);
  text-decoration: none;
  transition: background 0.18s ease, border-color 0.18s ease;
}

.studio-admin:hover {
  background: rgba(94, 234, 212, 0.1);
  border-color: rgba(94, 234, 212, 0.6);
}

.studio-user {
  max-width: 140px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 13px;
  color: var(--text);
}

.studio-signout {
  padding: 0;
  border: none;
  background: none;
  font: inherit;
  font-size: 13px;
  color: var(--muted);
  cursor: pointer;
}.studio-signout:hover {
  color: var(--accent);
}

.studio-main {
  padding-top: 44px;
}

.studio-eyebrow {
  font-size: 12.5px;
  letter-spacing: 0.14em;
  text-transform: uppercase;
  color: var(--accent);
}

.studio-title {
  margin: 12px 0;
  font-size: clamp(28px, 3.4vw, 40px);
  font-weight: 700;
  letter-spacing: -0.02em;
}

.studio-sub {
  max-width: 660px;
  margin-bottom: 36px;
  color: var(--muted);
  font-size: 15px;
}

.studio-grid {
  display: grid;
  grid-template-columns: minmax(0, 400px) minmax(0, 1fr);
  gap: 20px;
  align-items: start;
}

.panel {
  padding: 24px;
  border-radius: 16px;
  border: 1px solid var(--border);
  background: var(--surface);
}

.panel-title {
  margin: 0 0 16px;
  font-size: 16px;
  font-weight: 600;
  letter-spacing: 0;
}

.panel-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 16px;
}

.panel-head .panel-title {
  margin: 0;
}

.dropzone {
  position: relative;
  padding: 26px 20px;
  border-radius: 12px;
  border: 1px dashed var(--border-strong);
  background: rgba(255, 255, 255, 0.02);
  text-align: center;
  cursor: pointer;
  transition: border-color 0.2s ease, background 0.2s ease;
}

.dropzone:hover,
.dropzone.active {
  border-color: rgba(94, 234, 212, 0.5);
  background: rgba(94, 234, 212, 0.06);
}

.dropzone.disabled {
  cursor: not-allowed;
  opacity: 0.7;
}

.dz-title {
  font-size: 14px;
  color: var(--text);
}

.dz-hint {
  margin-top: 8px;
  font-size: 12.5px;
  color: var(--faint);
}

.file-name {
  font-size: 14px;
  color: var(--text);
  word-break: break-all;
}

.file-meta {
  margin-top: 6px;
  font-size: 12.5px;
  color: var(--faint);
}

.link-btn {
  margin-top: 10px;
  padding: 0;
  border: none;
  background: none;
  color: var(--accent);
  font-size: 12.5px;
  cursor: pointer;
}

.lang-row {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
  margin-top: 18px;
}

.field {
  display: flex;
  flex-direction: column;
  gap: 8px;
  font-size: 12.5px;
  color: var(--muted);
}

.field select {
  width: 100%;
  padding: 10px 12px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--bg-soft);
  color: var(--text);
  font-size: 14px;
}

.field select:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 1px;
}

.formats {
  margin-top: 16px;
  font-size: 12.5px;
  color: var(--faint);
}

.subtitle-import {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 12px;
}

.subtitle-pick {
  flex: 1;
}

.subtitle-file-name {
  margin-top: 8px;
  font-size: 12px;
  color: var(--accent);
  word-break: break-all;
}

.primary-btn {
  width: 100%;
  margin-top: 18px;
  padding: 12px 18px;
  border: none;
  border-radius: 11px;
  color: #04231f;
  font-size: 15px;
  font-weight: 600;
  background: linear-gradient(135deg, var(--accent), var(--accent-3));
  cursor: pointer;
  transition: transform 0.18s ease, box-shadow 0.18s ease;
}

.primary-btn:hover:not(:disabled) {
  transform: translateY(-1px);
  box-shadow: 0 12px 28px rgba(56, 189, 248, 0.25);
}

.primary-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.ghost-btn {
  padding: 7px 14px;
  border-radius: 9px;
  border: 1px solid var(--border-strong);
  background: transparent;
  color: var(--text);
  font-size: 13px;
  cursor: pointer;
  transition: border-color 0.2s ease, color 0.2s ease;
}

.ghost-btn:hover:not(:disabled) {
  border-color: var(--accent);
  color: var(--accent);
}

.ghost-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.progress {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 16px;
}

.progress-bar {
  flex: 1;
  height: 6px;
  border-radius: 3px;
  background: rgba(148, 163, 184, 0.16);
  overflow: hidden;
}

.progress-bar span {
  display: block;
  height: 100%;
  background: linear-gradient(90deg, var(--accent), var(--accent-2));
  transition: width 0.2s ease;
}

.progress-text {
  font-family: var(--mono);
  font-size: 12.5px;
  color: var(--muted);
}

.waiting-note {
  margin-top: 14px;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--muted);
}

/* 右下角轻提示：只占一角，不挡视频，两秒自己走 */
.toast {
  position: fixed;
  right: 24px;
  bottom: 24px;
  z-index: 60;
  max-width: 320px;
  padding: 12px 16px;
  border-radius: 12px;
  border: 1px solid var(--border-strong);
  background: rgba(12, 18, 32, 0.96);
  box-shadow: 0 18px 44px rgba(0, 0, 0, 0.5);
  font-size: 13px;
  line-height: 1.55;
  color: var(--text);
}

.toast-fade-enter-active,
.toast-fade-leave-active {
  transition: opacity 0.25s ease, transform 0.25s ease;
}

.toast-fade-enter-from,
.toast-fade-leave-to {
  opacity: 0;
  transform: translateY(8px);
}

.error-text {
  margin-top: 12px;
  font-size: 13px;
  color: #f87171;
}

.mock-note {
  margin-top: 14px;
  padding: 10px 12px;
  border-radius: 10px;
  border: 1px solid rgba(129, 140, 248, 0.2);
  background: rgba(129, 140, 248, 0.08);
  font-size: 12.5px;
  color: var(--muted);
}

.mock-note code {
  font-family: var(--mono);
  color: var(--text);
}

.empty {
  padding: 28px 0;
  text-align: center;
  font-size: 14px;
  color: var(--faint);
}

.task-list {
  display: grid;
  gap: 12px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.task-card {
  padding: 18px;
  border-radius: 14px;
  border: 1px solid var(--border);
  background: rgba(255, 255, 255, 0.02);
  cursor: pointer;
  transition: border-color 0.2s ease, background 0.2s ease;
}

.task-card:hover {
  border-color: var(--border-strong);
  background: rgba(255, 255, 255, 0.04);
}

.task-card.selected {
  border-color: rgba(94, 234, 212, 0.45);
  background: rgba(94, 234, 212, 0.05);
}

.task-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}

.task-name {
  font-size: 14.5px;
  color: var(--text);
  word-break: break-all;
}

.task-meta {
  margin-top: 4px;
  font-size: 12px;
  color: var(--faint);
}

.status-pill {
  flex-shrink: 0;
  padding: 4px 10px;
  border-radius: 999px;
  font-size: 12px;
  color: var(--faint);
  background: rgba(148, 163, 184, 0.12);
}

.status-pill[data-status='RUNNING'] {
  color: var(--accent-3);
  background: rgba(56, 189, 248, 0.12);
}

.status-pill[data-status='SUCCEEDED'] {
  color: var(--accent);
  background: rgba(94, 234, 212, 0.12);
}

.status-pill[data-status='FAILED'] {
  color: #f87171;
  background: rgba(248, 113, 113, 0.12);
}

.task-bar {
  height: 4px;
  margin-bottom: 10px;
  border-radius: 2px;
  background: rgba(148, 163, 184, 0.14);
  overflow: hidden;
}

.task-bar span {
  display: block;
  height: 100%;
  border-radius: 2px;
  background: linear-gradient(90deg, var(--accent), var(--accent-2));
  transition: width 0.6s ease-out;
}

.task-bar[data-status='SUCCEEDED'] span {
  background: var(--accent);
}

.task-bar[data-status='FAILED'] span {
  background: #f87171;
}

.task-foot {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 14px;
  font-size: 12.5px;
  color: var(--muted);
}

.task-error {
  color: #f87171;
}

.task-detail {
  margin-top: 14px;
  padding-top: 14px;
  border-top: 1px solid var(--border);
}

.detail-note {
  margin-bottom: 10px;
  font-size: 12.5px;
  color: var(--faint);
}

.detail-title {
  margin-bottom: 10px;
  font-size: 12.5px;
  color: var(--muted);
}

.sub-list {
  display: grid;
  gap: 10px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.sub-list li {
  padding: 10px 12px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--bg-soft);
}

.sub-time {
  font-family: var(--mono);
  font-size: 11.5px;
  color: var(--accent);
}

.sub-src {
  margin-top: 6px;
  font-size: 13px;
  color: var(--text);
}

.sub-dst {
  margin-top: 4px;
  font-size: 12.5px;
  color: var(--muted);
}

.player-shell {
  position: relative;
  margin-bottom: 16px;
  /* 字幕字号用容器宽度计算，播放器放大/缩小时比例保持一致 */
  container-type: inline-size;
}

.player {
  display: block;
  width: 100%;
  max-height: 420px;
  border-radius: 12px;
  background: #000;
}

/* Chromium / WebKit：隐藏原生全屏按钮，统一走容器全屏，否则字幕会被挡在全屏元素外 */
.player::-webkit-media-controls-fullscreen-button {
  display: none;
}

.player-shell:fullscreen {
  display: flex;
  align-items: center;
  margin: 0;
  background: #000;
}

.player-shell:fullscreen .player {
  width: 100%;
  height: 100%;
  max-height: none;
  border-radius: 0;
}

.subtitle-overlay {
  position: absolute;
  left: 0;
  right: 0;
  /* 鼠标静止且正在播放时贴近画面底部，像电影字幕 */
  bottom: 5%;
  z-index: 2;
  padding: 0 6%;
  text-align: center;
  pointer-events: none;
  transition: bottom 0.3s ease;
}

/* 鼠标移动、控制条可见或暂停时抬高，避开原生控制条 */
.subtitle-overlay.raised {
  bottom: 11%;
}

/* 只在全屏时启用：点击画面播放/暂停，底部留出原生控制条的位置 */
.player-hitarea {
  display: none;
  position: absolute;
  top: 0;
  right: 0;
  /* 控制条约 48–72px，短屏时百分比不够，取两者较大值 */
  bottom: max(9%, 72px);
  left: 0;
  z-index: 1;
  cursor: pointer;
}

.player-shell:fullscreen .player-hitarea {
  display: block;
}

.player-exit-btn {
  position: absolute;
  top: 16px;
  right: 16px;
  z-index: 3;
  padding: 8px 14px;
  border: 1px solid rgba(255, 255, 255, 0.35);
  border-radius: 8px;
  background: rgba(0, 0, 0, 0.55);
  color: #fff;
  font-size: 13px;
  cursor: pointer;
  opacity: 1;
  transition: opacity 0.25s ease;
}

.player-exit-btn:hover {
  background: rgba(0, 0, 0, 0.78);
}

.player-shell:fullscreen .subtitle-overlay {
  bottom: 5%;
  padding: 0 8%;
}

.player-shell:fullscreen .subtitle-overlay.raised {
  bottom: 11%;
}

.subtitle-line {
  margin: 0;
  font-size: clamp(15px, 2.6vw, 34px);
  font-size: clamp(15px, 2.6cqw, 40px);
  font-weight: 500;
  line-height: 1.3;
  color: #fff;
  text-shadow:
    0 1px 2px rgba(0, 0, 0, 0.95),
    0 0 4px rgba(0, 0, 0, 0.85),
    1px 0 2px rgba(0, 0, 0, 0.8),
    -1px 0 2px rgba(0, 0, 0, 0.8);
}

.subtitle-line.secondary {
  margin-top: 3px;
  font-size: clamp(12px, 1.9vw, 24px);
  font-size: clamp(12px, 1.9cqw, 28px);
  font-weight: 400;
  color: rgba(255, 255, 255, 0.92);
}

.subtitle-mode-row {
  display: inline-flex;
  gap: 4px;
  margin-bottom: 10px;
  padding: 4px;
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--bg-soft);
}

.subtitle-mode-btn {
  padding: 6px 12px;
  border: none;
  border-radius: 7px;
  background: transparent;
  color: var(--muted);
  font-size: 12.5px;
  cursor: pointer;
}

.subtitle-mode-btn.active {
  color: #04231f;
  background: var(--accent);
}

.player-warning {
  margin-bottom: 12px;
  font-size: 13px;
  color: #f5a524;
}

.player-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 14px;
}

.player-hint {
  margin: -6px 0 14px;
  font-size: 12px;
  color: rgba(255, 255, 255, 0.55);
}

.sub-item {
  cursor: pointer;
  transition: background 0.15s ease, border-color 0.15s ease;
}

.sub-item:hover,
.sub-item:focus-visible {
  background: rgba(255, 255, 255, 0.04);
  border-color: var(--border-strong);
}

.subtitle-toggle {
  margin-top: 10px;
}

.download-list {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 12px;
}

.download-link {
  display: inline-flex;
  align-items: center;
  min-height: 34px;
  padding: 0 12px;
  border: 1px solid var(--border-strong);
  border-radius: 9px;
  background: var(--bg-soft);
  color: var(--accent);
  font-size: 12.5px;
  transition: border-color 0.2s ease, background 0.2s ease;
}

.download-link:hover {
  border-color: var(--accent);
  background: rgba(94, 234, 212, 0.08);
}

.retention-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-top: 14px;
  padding-top: 14px;
  border-top: 1px solid var(--border);
  color: var(--faint);
  font-size: 12px;
}

.retry-btn {
  margin-top: 12px;
}

.task-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-top: 12px;
}

.delete-hint {
  flex: 1 1 100%;
  font-size: 12px;
  color: #f87171;
}

.delete-btn {
  color: #f87171;
  border-color: rgba(248, 113, 113, 0.35);
}

.delete-btn:hover:not(:disabled) {
  border-color: #f87171;
  color: #f87171;
  background: rgba(248, 113, 113, 0.08);
}

.delete-btn:disabled {
  opacity: 0.4;
  cursor: not-allowed;
}

.visually-hidden {
  position: absolute;
  width: 1px;
  height: 1px;
  padding: 0;
  margin: -1px;
  overflow: hidden;
  clip: rect(0 0 0 0);
  white-space: nowrap;
  border: 0;
}

@media (max-width: 980px) {
  .studio-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 640px) {
  .studio {
    width: min(1180px, 100% - 32px);
  }

  .studio-links .studio-chip {
    display: none;
  }

  .lang-row {
    grid-template-columns: 1fr;
  }
}
</style>
