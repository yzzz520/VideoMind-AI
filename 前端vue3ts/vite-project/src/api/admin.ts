import { request } from './client'

/**
 * 管理员面板接口（/api/admin）。
 *
 * 全部只读 + 两个清理动作，权限由后端按库里的 role 判定；
 * 前端这里只负责拿数据，不做任何「我有 role 就放行」的判断。
 */

export interface AdminUserUsage {
  userId: string | null
  username: string
  role: string
  createdAt: string | null
  lastActiveAt: string | null
  taskTotal: number
  succeeded: number
  failed: number
  active: number
  videoCount: number
  diskBytes: number
  retained: number
}

export interface AdminTotals {
  userCount: number
  taskTotal: number
  succeeded: number
  failed: number
  queued: number
  running: number
  videoCount: number
  diskBytes: number
}

export interface AdminOverview {
  users: AdminUserUsage[]
  anonymous: AdminUserUsage | null
  totals: AdminTotals
}

export interface AdminTask {
  taskId: string
  userId: string | null
  username: string
  fileName: string
  status: string
  stage: string | null
  progress: number
  errorCode: string | null
  errorMessage: string | null
  createdAt: string | null
  updatedAt: string | null
  retainForever: boolean
}

export interface AdminTaskPage {
  items: AdminTask[]
  total: number
  page: number
  size: number
  statusCounts: Record<string, number>
}

export interface AdminStorage {
  totalBytes: number
  usableBytes: number
  uploadsBytes: number
  workBytes: number
  logsBytes: number
}

export interface AdminOllama {
  reachable: boolean
  baseUrl: string
  models: string[]
  latencyMs: number
}

export interface AdminRunningTask {
  taskId: string
  userId: string | null
  username: string
  fileName: string
  stage: string | null
  progress: number
  startedAt: string | null
}

export interface AdminHealth {
  storage: AdminStorage
  ollama: AdminOllama
  queued: number
  running: number
  runningTasks: AdminRunningTask[]
  avgTaskSeconds24h: number | null
  tasksLast24h: number
  workerEnabled: boolean
  maxConcurrent: number
}

export function fetchOverview() {
  return request<AdminOverview>('/admin/overview')
}

export function fetchAdminTasks(params: { status?: string; page?: number; size?: number } = {}) {
  const search = new URLSearchParams()
  if (params.status && params.status !== 'ALL') {
    search.set('status', params.status)
  }
  search.set('page', String(params.page ?? 1))
  search.set('size', String(params.size ?? 20))
  return request<AdminTaskPage>(`/admin/tasks?${search.toString()}`)
}

export function fetchHealth() {
  return request<AdminHealth>('/admin/health')
}

export function retryAdminTask(taskId: string) {
  return request<string>(`/admin/tasks/${encodeURIComponent(taskId)}/retry`, { method: 'POST' })
}

export function deleteAdminTask(taskId: string) {
  return request<void>(`/admin/tasks/${encodeURIComponent(taskId)}`, { method: 'DELETE' })
}
