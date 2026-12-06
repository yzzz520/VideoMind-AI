import { API_BASE_URL, USE_MOCK } from '../config'
import { mockUploadTask } from '../mocks/mockApi'
import { ApiError } from './client'
import type { CreateTaskPayload, TaskCreated } from '../types/api'

/**
 * 一次请求完成「上传文件 + 创建任务」。
 * 用 XHR 而不是 fetch，是因为只有 XHR 能拿到真实的上传进度。
 */
export function uploadAndCreateTask(
  file: File,
  payload: CreateTaskPayload,
  onProgress: (percent: number) => void,
): Promise<TaskCreated> {
  if (USE_MOCK) {
    return mockUploadTask(file, payload, onProgress)
  }

  return new Promise<TaskCreated>((resolve, reject) => {
    const form = new FormData()
    form.append('file', file)
    form.append('sourceLang', payload.sourceLang)
    form.append('targetLang', payload.targetLang)
    if (payload.subtitleFile) {
      form.append('subtitleFile', payload.subtitleFile)
    }

    const xhr = new XMLHttpRequest()
    xhr.open('POST', `${API_BASE_URL}/tasks`)

    const token = localStorage.getItem('videomind.token')
    if (token) {
      xhr.setRequestHeader('Authorization', `Bearer ${token}`)
    }

    xhr.upload.onprogress = (event) => {
      if (event.lengthComputable) {
        onProgress(Math.round((event.loaded / event.total) * 100))
      }
    }

    xhr.onload = () => {
      const body = parseJson(xhr.responseText)
      if (xhr.status >= 200 && xhr.status < 300) {
        if (body && typeof body.code === 'number') {
          if (body.code === 0) {
            onProgress(100)
            resolve(body.data as TaskCreated)
            return
          }
          reject(new ApiError(String(body.code), body.message || '创建任务失败', xhr.status))
          return
        }
        resolve(body as TaskCreated)
        return
      }
      const error = (body ?? {}) as { code?: string; message?: string }
      reject(
        new ApiError(
          String(error.code ?? 'UPLOAD_FAILED'),
          error.message ?? `上传失败（${xhr.status}），请重试`,
          xhr.status,
        ),
      )
    }

    xhr.onerror = () => {
      reject(new ApiError('NETWORK_ERROR', '上传网络异常，请重试', 0))
    }

    xhr.send(form)
  })
}

function parseJson(text: string): any {
  try {
    return text ? JSON.parse(text) : null
  } catch {
    return null
  }
}
