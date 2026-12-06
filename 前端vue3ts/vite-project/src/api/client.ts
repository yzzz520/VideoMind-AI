import { API_BASE_URL } from '../config'
import type { ApiErrorBody } from '../types/api'

const TOKEN_KEY = 'videomind.token'

/** 后端统一响应信封：{ code: 0, message: "success", data: ... } */
interface Envelope<T> {
  code: number
  message: string
  data: T
}

/** 统一的接口错误，页面通过 code 做逻辑分支，通过 message 展示给用户 */
export class ApiError extends Error {
  readonly code: string
  readonly status: number
  readonly requestId: string | null

  constructor(code: string, message: string, status: number, requestId: string | null = null) {
    super(message)
    this.name = 'ApiError'
    this.code = code
    this.status = status
    this.requestId = requestId
  }
}

/**
 * 业务后端请求入口。
 * 统一解包 { code, message, data } 信封，调用方只拿到 data。
 */
export async function request<T>(path: string, init: RequestInit = {}): Promise<T> {
  const headers = new Headers(init.headers)
  if (init.body && !headers.has('Content-Type')) {
    headers.set('Content-Type', 'application/json')
  }
  const token = localStorage.getItem(TOKEN_KEY)
  if (token) {
    headers.set('Authorization', `Bearer ${token}`)
  }

  let response: Response
  try {
    response = await fetch(`${API_BASE_URL}${path}`, { ...init, headers })
  } catch {
    throw new ApiError('NETWORK_ERROR', '无法连接后端服务，请确认服务已启动', 0)
  }

  if (response.status === 204) {
    return undefined as unknown as T
  }

  const text = await response.text()
  const body = text ? parseJson(text) : null

  if (!response.ok) {
    const error = (body ?? {}) as Partial<ApiErrorBody>
    throw new ApiError(
      String(error.code ?? 'INTERNAL_ERROR'),
      error.message ?? `请求失败（${response.status}）`,
      response.status,
      error.requestId ?? null,
    )
  }

  // 解包统一响应：code !== 0 视为业务失败
  const envelope = body as Partial<Envelope<T>> | null
  if (envelope && typeof envelope.code === 'number') {
    if (envelope.code !== 0) {
      throw new ApiError(String(envelope.code), envelope.message || '请求失败', response.status)
    }
    return envelope.data as T
  }

  // 非信封格式（理论上不该出现），原样返回
  return body as T
}

function parseJson(text: string): unknown {
  try {
    return JSON.parse(text)
  } catch {
    return null
  }
}
