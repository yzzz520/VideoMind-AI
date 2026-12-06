import { USE_MOCK } from '../config'
import {
  mockDeleteTask,
  mockGetTask,
  mockListTasks,
  mockRetryTask,
  mockSetTaskRetention,
} from '../mocks/mockApi'
import type { Task, TaskCreated, TaskListQuery, TaskListResponse } from '../types/api'
import { request } from './client'

/**
 * 查询单个任务，轮询用。
 * 上传和创建任务已合并到 uploads.ts 的 uploadAndCreateTask。
 */
export function getTask(taskId: string): Promise<Task> {
  if (USE_MOCK) {
    return mockGetTask(taskId)
  }
  return request<Task>(`/tasks/${encodeURIComponent(taskId)}`)
}

/** 任务列表，不返回 result，响应要轻 */
export function listTasks(query: TaskListQuery = {}): Promise<TaskListResponse> {
  const page = query.page ?? 1
  const size = query.size ?? 20
  if (USE_MOCK) {
    return mockListTasks(page, size)
  }
  return request<TaskListResponse>(`/tasks?page=${page}&size=${size}`)
}

/** 失败任务重试，后端会生成新的 taskId */
export function retryTask(taskId: string): Promise<TaskCreated> {
  if (USE_MOCK) {
    return mockRetryTask(taskId)
  }
  return request<TaskCreated>(`/tasks/${encodeURIComponent(taskId)}/retry`, {
    method: 'POST',
  })
}

/** 删除任务：后端会同时清理数据库记录（含字幕）和磁盘上的视频文件 */
export function deleteTask(taskId: string): Promise<void> {
  if (USE_MOCK) {
    return mockDeleteTask(taskId)
  }
  return request<void>(`/tasks/${encodeURIComponent(taskId)}`, {
    method: 'DELETE',
  })
}

/** 永久保留或恢复默认过期清理。 */
export function setTaskRetention(taskId: string, retainForever: boolean): Promise<void> {
  if (USE_MOCK) {
    return mockSetTaskRetention(taskId, retainForever)
  }
  return request<void>(`/tasks/${encodeURIComponent(taskId)}/retention`, {
    method: 'POST',
    body: JSON.stringify({ retainForever }),
  })
}
