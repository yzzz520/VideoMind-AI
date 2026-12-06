/**
 * 本地 Mock 实现，行为与真实接口一致。
 * 只在 config.ts 的 USE_MOCK = true 时生效，用于后端未启动时的前端自测。
 */
import { ApiError } from '../api/client'
import { MAX_FILE_BYTES } from '../config'
import type {
  CreateTaskPayload,
  Task,
  TaskCreated,
  TaskListResponse,
  TaskResult,
  TaskStage,
  TaskStatus,
  TaskSummary,
} from '../types/api'

interface MockRecord {
  id: string
  fileName: string
  createdAtMs: number
  shouldFail: boolean
  result: TaskResult
  task: Task
}

const records = new Map<string, MockRecord>()

function delay(ms: number): Promise<void> {
  return new Promise((resolve) => {
    window.setTimeout(resolve, ms)
  })
}

function uid(prefix: string): string {
  return `${prefix}${Math.random().toString(36).slice(2, 10)}`
}

function iso(ms: number): string {
  return new Date(ms).toISOString()
}

function buildResult(payload: CreateTaskPayload, taskId: string): TaskResult {
  return {
    durationMs: 6420000,
    sourceLang: payload.sourceLang,
    targetLang: payload.targetLang,
    subtitleCount: 428,
    subtitles: [
      {
        id: 1,
        startMs: 1200,
        endMs: 3400,
        sourceText: 'We used to look up at the sky and wonder at our place in the stars.',
        translatedText: '我们曾经仰望星空，思考我们在宇宙中的位置。',
      },
      {
        id: 2,
        startMs: 3600,
        endMs: 6100,
        sourceText: 'Now we just look down and worry about our place in the dirt.',
        translatedText: '如今我们只会低头，担心自己在这片尘土中的位置。',
      },
      {
        id: 3,
        startMs: 6300,
        endMs: 8900,
        sourceText: 'Mankind was born on Earth. It was never meant to die here.',
        translatedText: '人类诞生于地球，但从未注定要在这里消亡。',
      },
      {
        id: 4,
        startMs: 9100,
        endMs: 11800,
        sourceText: "We'll find a way. We always have.",
        translatedText: '我们会找到办法的，一直都是。',
      },
    ],
    downloads: {
      srt: `/api/tasks/${taskId}/subtitles?format=srt`,
      vtt: `/api/tasks/${taskId}/subtitles?format=vtt`,
      json: `/api/tasks/${taskId}/subtitles?format=json`,
    },
  }
}

function createRecord(fileName: string, shouldFail: boolean, result: TaskResult): MockRecord {
  const id = `tsk_${uid('')}`
  const now = Date.now()
  const record: MockRecord = {
    id,
    fileName,
    createdAtMs: now,
    shouldFail,
    result,
    task: {
      taskId: id,
      fileName,
      status: 'QUEUED',
      stage: null,
      progress: 0,
      errorCode: null,
      errorMessage: null,
      result: null,
      createdAt: iso(now),
      updatedAt: iso(now),
      expiresAt: iso(now + 24 * 60 * 60 * 1000),
      retainForever: false,
    },
  }
  records.set(id, record)
  return record
}

/** 根据创建时间推算当前状态，避免后台定时器 */
function computeTask(record: MockRecord): Task {
  const elapsed = Date.now() - record.createdAtMs
  let status: TaskStatus = 'QUEUED'
  let stage: TaskStage | null = null
  let progress = 0
  let errorCode: string | null = null
  let errorMessage: string | null = null
  let result: TaskResult | null = null

  if (record.shouldFail) {
    if (elapsed < 1200) {
      status = 'QUEUED'
    } else if (elapsed < 3200) {
      status = 'RUNNING'
      stage = 'EXTRACT_AUDIO'
      progress = 8
    } else if (elapsed < 6000) {
      status = 'RUNNING'
      stage = 'VAD'
      progress = 18
    } else if (elapsed < 9400) {
      status = 'RUNNING'
      stage = 'ASR'
      progress = 42
    } else {
      status = 'FAILED'
      stage = 'ASR'
      progress = 42
      errorCode = 'ASR_FAILED'
      errorMessage = '语音识别失败：音频解码异常，请重试'
    }
  } else if (elapsed < 1200) {
    status = 'QUEUED'
  } else if (elapsed < 3200) {
    status = 'RUNNING'
    stage = 'EXTRACT_AUDIO'
    progress = 8
  } else if (elapsed < 6000) {
    status = 'RUNNING'
    stage = 'VAD'
    progress = 18
  } else if (elapsed < 12000) {
    status = 'RUNNING'
    stage = 'ASR'
    progress = Math.round(20 + ((elapsed - 6000) / 6000) * 50)
  } else if (elapsed < 15500) {
    status = 'RUNNING'
    stage = 'TRANSLATE'
    progress = Math.round(70 + ((elapsed - 12000) / 3500) * 20)
  } else if (elapsed < 17000) {
    status = 'RUNNING'
    stage = 'RENDER'
    progress = 95
  } else {
    status = 'SUCCEEDED'
    progress = 100
    result = record.result
  }

  return {
    ...record.task,
    status,
    stage,
    progress,
    errorCode,
    errorMessage,
    result,
    updatedAt: iso(Date.now()),
    expiresAt:
      status === 'SUCCEEDED'
        ? iso(record.createdAtMs + 7 * 24 * 60 * 60 * 1000)
        : iso(record.createdAtMs + 24 * 60 * 60 * 1000),
    retainForever: record.task.retainForever ?? false,
  }
}

/** 模拟「上传 + 建任务」一体化接口 */
export async function mockUploadTask(
  file: File,
  payload: CreateTaskPayload,
  onProgress: (percent: number) => void,
): Promise<TaskCreated> {
  if (file.size > MAX_FILE_BYTES) {
    throw new ApiError('40002', '文件超过 2GB 上限', 400)
  }

  const steps = [8, 18, 27, 36, 48, 59, 68, 77, 86, 94, 100]
  for (const percent of steps) {
    await delay(90)
    onProgress(percent)
  }

  await delay(320)
  const shouldFail = file.name.toLowerCase().includes('fail')
  const taskId = `tsk_${uid('')}`
  const created = createRecord(file.name, shouldFail, buildResult(payload, taskId))
  return {
    taskId: created.id,
    status: 'QUEUED',
    stage: null,
    progress: 0,
    createdAt: created.task.createdAt,
  }
}

export async function mockGetTask(taskId: string): Promise<Task> {
  await delay(160)
  const record = records.get(taskId)
  if (!record) {
    throw new ApiError('40401', '任务不存在或已被清理', 404)
  }
  const task = computeTask(record)
  record.task = task
  return { ...task }
}

export async function mockListTasks(page = 1, size = 20): Promise<TaskListResponse> {
  await delay(150)
  const all = [...records.values()]
    .map((record) => {
      const task = computeTask(record)
      record.task = task
      return task
    })
    .sort((a, b) => b.createdAt.localeCompare(a.createdAt))

  const start = (page - 1) * size
  const items: TaskSummary[] = all.slice(start, start + size).map((task) => ({
    taskId: task.taskId,
    fileName: task.fileName,
    status: task.status,
    stage: task.stage,
    progress: task.progress,
    errorCode: task.errorCode,
    errorMessage: task.errorMessage,
    createdAt: task.createdAt,
    updatedAt: task.updatedAt,
    expiresAt: task.expiresAt,
    retainForever: task.retainForever,
  }))
  return { items, total: all.length, page, size }
}

export async function mockRetryTask(taskId: string): Promise<TaskCreated> {
  await delay(320)
  const record = records.get(taskId)
  if (!record) {
    throw new ApiError('40401', '任务不存在或已被清理', 404)
  }
  if (computeTask(record).status !== 'FAILED') {
    throw new ApiError('40901', '当前任务不能重试', 409)
  }
  const next = createRecord(record.fileName, false, record.result)
  return {
    taskId: next.id,
    status: 'QUEUED',
    stage: null,
    progress: 0,
    createdAt: next.task.createdAt,
  }
}

export async function mockDeleteTask(taskId: string): Promise<void> {
  await delay(260)
  const record = records.get(taskId)
  if (!record) {
    throw new ApiError('40401', '任务不存在或已被清理', 404)
  }
  const status = computeTask(record).status
  if (status === 'QUEUED' || status === 'RUNNING') {
    throw new ApiError('40902', '任务正在处理中，暂时不能删除', 409)
  }
  records.delete(taskId)
}

export async function mockSetTaskRetention(
  taskId: string,
  retainForever: boolean,
): Promise<void> {
  await delay(160)
  const record = records.get(taskId)
  if (!record) {
    throw new ApiError('40401', '任务不存在或已被清理', 404)
  }
  record.task.retainForever = retainForever
  record.task.expiresAt = retainForever ? null : iso(Date.now() + 7 * 24 * 60 * 60 * 1000)
}
