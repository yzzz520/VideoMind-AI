/** 与后端契约一一对应的类型定义 */

export type TaskStatus =
  | 'PENDING'
  | 'QUEUED'
  | 'RUNNING'
  | 'SUCCEEDED'
  | 'FAILED'
  | 'CANCELLED'

export type TaskStage =
  | 'EXTRACT_AUDIO'
  | 'VAD'
  | 'ASR'
  | 'TRANSLATE'
  | 'RENDER'

export type SubtitleFormat = 'srt' | 'vtt' | 'json'
export type SubtitleMode = 'source' | 'translation' | 'bilingual'

export type SourceLang = 'auto' | 'zh' | 'yue' | 'en' | 'ja' | 'ko'

export type TargetLang = 'zh' | 'en' | 'ja' | 'ko'

export interface ApiErrorBody {
  code: string
  message: string
  requestId?: string
}

/** 上传并创建任务的表单字段（文件走 multipart，不进这里） */
export interface CreateTaskPayload {
  sourceLang: SourceLang
  targetLang: TargetLang
  subtitleFile?: File | null
}

export interface TaskCreated {
  taskId: string
  status: TaskStatus
  stage: TaskStage | null
  progress: number
  createdAt: string
}

export interface SubtitleLine {
  id: number
  startMs: number
  endMs: number
  sourceText: string
  translatedText?: string | null
}

export interface TaskResult {
  durationMs: number
  sourceLang: SourceLang
  targetLang: TargetLang
  subtitleCount: number
  subtitles: SubtitleLine[]
  downloads: Partial<Record<SubtitleFormat, string>>
  /** 是否命中影片字幕库直接复用（true 表示没跑 ASR 和翻译） */
  libraryHit?: boolean
}

export interface Task {
  taskId: string
  fileName: string
  status: TaskStatus
  stage: TaskStage | null
  progress: number
  errorCode: string | null
  errorMessage: string | null
  result: TaskResult | null
  createdAt: string
  updatedAt: string
  expiresAt: string | null
  retainForever: boolean
}

export interface TaskSummary {
  taskId: string
  fileName: string
  status: TaskStatus
  stage: TaskStage | null
  progress: number
  errorCode: string | null
  errorMessage: string | null
  createdAt: string
  updatedAt: string
  expiresAt: string | null
  retainForever: boolean
}

export interface TaskListResponse {
  items: TaskSummary[]
  total: number
  page: number
  size: number
}

export interface TaskListQuery {
  page?: number
  size?: number
}
