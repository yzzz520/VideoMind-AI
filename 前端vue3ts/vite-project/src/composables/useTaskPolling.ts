import { onScopeDispose, ref } from 'vue'
import { getTask } from '../api/tasks'
import { ApiError } from '../api/client'
import type { Task, TaskStatus } from '../types/api'

/** 退避策略：2s → 2s → 5s → 5s → 10s 封顶 */
const POLL_DELAYS = [2000, 2000, 5000, 5000, 10000]
const MAX_POLL_MS = 30 * 60 * 1000
const TERMINAL: TaskStatus[] = ['SUCCEEDED', 'FAILED', 'CANCELLED']

/**
 * 任务轮询：带退避、页面隐藏暂停、终态停止、总超时保护。
 * 组件卸载时自动停止。
 */
export function useTaskPolling() {
  const task = ref<Task | null>(null)
  const error = ref<ApiError | null>(null)
  const polling = ref(false)

  let timer: number | null = null
  let attempt = 0
  let startedAt = 0
  let currentTaskId = ''
  let stopped = true

  function clearTimer() {
    if (timer !== null) {
      window.clearTimeout(timer)
      timer = null
    }
  }

  function nextDelay(): number {
    return POLL_DELAYS[Math.min(attempt, POLL_DELAYS.length - 1)]
  }

  function schedule() {
    clearTimer()
    timer = window.setTimeout(() => {
      timer = null
      void tick()
    }, nextDelay())
  }

  async function tick() {
    if (stopped || !currentTaskId) {
      return
    }
    // 页面隐藏时不发请求，等 visibilitychange 回来立刻查一次
    if (document.hidden) {
      return
    }
    if (Date.now() - startedAt > MAX_POLL_MS) {
      polling.value = false
      error.value = new ApiError('POLL_TIMEOUT', '任务处理超时，请稍后在任务列表中查看', 0)
      return
    }

    try {
      const latest = await getTask(currentTaskId)
      if (stopped) {
        return
      }
      task.value = latest
      error.value = null
      if (TERMINAL.includes(latest.status)) {
        polling.value = false
        return
      }
      attempt += 1
      schedule()
    } catch (err) {
      if (stopped) {
        return
      }
      const apiError =
        err instanceof ApiError ? err : new ApiError('INTERNAL_ERROR', '查询任务失败，请重试', 0)
      error.value = apiError
      // 40401 = TASK_NOT_FOUND，40301 = FORBIDDEN：继续轮询没有意义，立即停止
      if (apiError.code === '40401' || apiError.code === '40301') {
        polling.value = false
        return
      }
      attempt += 1
      schedule()
    }
  }

  function onVisibilityChange() {
    if (!polling.value) {
      return
    }
    if (document.hidden) {
      clearTimer()
    } else {
      void tick()
    }
  }

  function start(taskId: string) {
    stop()
    currentTaskId = taskId
    stopped = false
    attempt = 0
    startedAt = Date.now()
    task.value = null
    error.value = null
    polling.value = true
    document.addEventListener('visibilitychange', onVisibilityChange)
    void tick()
  }

  function stop() {
    stopped = true
    polling.value = false
    clearTimer()
    document.removeEventListener('visibilitychange', onVisibilityChange)
  }

  onScopeDispose(stop)

  return { task, error, polling, start, stop }
}
