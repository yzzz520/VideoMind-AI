import { ref } from 'vue'
import { ApiError, request } from '../api/client'
import { API_BASE_URL } from '../config'

/**
 * 登录态。
 *
 * 后端还没有 /auth 接口，所以这里做成「先走后端、后端没有就本地模拟」：
 * 一旦后端补上 POST /api/auth/login 与 /api/auth/register，这两个函数不用改，
 * 直接把本地那段回退逻辑删掉即可。
 *
 * 本地模拟只把「用户名 + 密码的 SHA-256」放进 localStorage，不存明文。
 * 但这终究是浏览器里的假账号，只能用来演示页面流程，不能当作安全边界。
 */

export interface AuthUser {
  userId: string
  username: string
  /** USER / ADMIN；后端旧账号或本地模拟账号可能是 undefined，按 USER 处理 */
  role?: string
  createdAt: string
}

/** 与 api/client.ts 里的 TOKEN_KEY 必须一致，否则请求带不上 Authorization */
const TOKEN_KEY = 'videomind.token'
const USER_KEY = 'videomind.user'
const LOCAL_USERS_KEY = 'videomind.local.users'

interface LocalUser extends AuthUser {
  passwordHash: string
}

interface AuthPayload {
  token: string
  user: AuthUser
}

export const currentUser = ref<AuthUser | null>(readUser())

function readUser(): AuthUser | null {
  try {
    const raw = localStorage.getItem(USER_KEY)
    return raw ? (JSON.parse(raw) as AuthUser) : null
  } catch {
    return null
  }
}

function persist(payload: AuthPayload) {
  localStorage.setItem(TOKEN_KEY, payload.token)
  localStorage.setItem(USER_KEY, JSON.stringify(payload.user))
  currentUser.value = payload.user
}

export function logout() {
  localStorage.removeItem(TOKEN_KEY)
  localStorage.removeItem(USER_KEY)
  currentUser.value = null
}

/**
 * 探测后端有没有认证接口。
 *
 * 后端的全局异常处理器会把「路径不存在」也包成 HTTP 500 / code 50001，
 * 光看状态码分不清"接口没做"和"接口出错"，所以拿一个空密码试探一次：
 * 只要返回 400 / 401 / 409 这类业务状态，就说明路由是活的，只是参数不对。
 */
const AUTH_PROBE_STATUSES = new Set([200, 400, 401, 403, 409, 422, 429])
let authApiReady: boolean | null = null

async function detectAuthApi(): Promise<boolean> {
  if (authApiReady !== null) {
    return authApiReady
  }
  try {
    const response = await fetch(`${API_BASE_URL}/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username: '__probe__', password: '' }),
    })
    authApiReady = AUTH_PROBE_STATUSES.has(response.status)
  } catch {
    authApiReady = false
  }
  return authApiReady
}

async function sha256(text: string): Promise<string> {
  const data = new TextEncoder().encode(text)
  const digest = await crypto.subtle.digest('SHA-256', data)
  return Array.from(new Uint8Array(digest))
    .map((byte) => byte.toString(16).padStart(2, '0'))
    .join('')
}

function readLocalUsers(): LocalUser[] {
  try {
    const raw = localStorage.getItem(LOCAL_USERS_KEY)
    return raw ? (JSON.parse(raw) as LocalUser[]) : []
  } catch {
    return []
  }
}

function writeLocalUsers(users: LocalUser[]) {
  localStorage.setItem(LOCAL_USERS_KEY, JSON.stringify(users))
}

function localLogin(user: LocalUser): AuthPayload {
  return {
    token: `local-${crypto.randomUUID()}`,
    user: { userId: user.userId, username: user.username, createdAt: user.createdAt },
  }
}

export async function login(username: string, password: string): Promise<AuthUser> {
  const name = username.trim()
  if (!name || !password) {
    throw new ApiError('INVALID_PARAM', '请填写用户名和密码', 400)
  }

  if (await detectAuthApi()) {
    try {
      const payload = await request<AuthPayload>('/auth/login', {
        method: 'POST',
        body: JSON.stringify({ username: name, password }),
      })
      persist(payload)
      return payload.user
    } catch (err) {
      // 后端上线前在本浏览器里注册过的账号，后端库里没有。
      // 本地凭据能验通过的话，就用同一套用户名密码在后端补建一次，让老账号无缝过渡。
      const migrated = await migrateLocalAccount(name, password)
      if (migrated) {
        return migrated
      }
      throw err
    }
  }

  const users = readLocalUsers()
  const found = users.find((item) => item.username === name)
  if (!found) {
    throw new ApiError('USER_NOT_FOUND', '用户名或密码不正确', 401)
  }
  if (found.passwordHash !== (await sha256(password))) {
    throw new ApiError('BAD_CREDENTIALS', '用户名或密码不正确', 401)
  }
  const payload = localLogin(found)
  persist(payload)
  return payload.user
}

/**
 * 把浏览器里的本地账号迁到后端。
 *
 * 只在「本地有同名用户 + 密码校验通过」时执行，等价于用户本人带着正确密码重新注册一次；
 * 后端若已存在同名账号（说明是别人的），register 会 409，这里返回 null 让上层抛原始错误。
 */
async function migrateLocalAccount(username: string, password: string): Promise<AuthUser | null> {
  const found = readLocalUsers().find((item) => item.username === username)
  if (!found || found.passwordHash !== (await sha256(password))) {
    return null
  }
  try {
    const payload = await request<AuthPayload>('/auth/register', {
      method: 'POST',
      body: JSON.stringify({ username, password }),
    })
    persist(payload)
    return payload.user
  } catch {
    return null
  }
}

/**
 * 登录态与后端能力对齐。
 *
 * 后端 auth 上线后，浏览器里还留着 `local-` 开头的假 token。这个 token 后端解析不了，
 * 会被当成匿名（只能看到匿名任务），表现就是「明明登录了却一片空」。所以启动时清掉它，
 * 让用户用同一套账号密码重新登录一次（会走上面的迁移逻辑自动建号）。
 */
export async function normalizeSession(): Promise<void> {
  if (!(await detectAuthApi())) {
    return
  }
  if (isLocalAccount()) {
    logout()
  }
}

/** 当前是否由后端认证（否则是浏览器本地模拟） */
export async function isRemoteAuth(): Promise<boolean> {
  return detectAuthApi()
}

/** 当前 token，给 <video src>、<a href> 这类浏览器自发请求拼查询串用 */
export function authToken(): string {
  return localStorage.getItem(TOKEN_KEY) ?? ''
}

/**
 * 当前账号是不是管理员。
 *
 * 只用来决定「要不要显示管理入口 / 允不允许进 /admin 页」。
 * 真正的数据权限在后端：/api/admin/** 每次都会回库确认 role，
 * 这里改 localStorage 也拿不到任何管理数据。
 */
export function isAdmin(): boolean {
  return (currentUser.value?.role ?? '').toUpperCase() === 'ADMIN'
}

/**
 * 把登录 token 挂到资源链接上。
 *
 * <video src> 和 <a download> 由浏览器直接发起，带不上 Authorization 头，
 * 后端为此支持 ?token= 这种取法。普通接口仍然只用请求头，不用这个函数。
 */
export function withToken(url: string): string {
  const token = authToken()
  if (!token || url.includes('token=')) {
    return url
  }
  const separator = url.includes('?') ? '&' : '?'
  return `${url}${separator}token=${encodeURIComponent(token)}`
}

export async function register(username: string, password: string): Promise<AuthUser> {
  const name = username.trim()
  if (name.length < 3) {
    throw new ApiError('INVALID_PARAM', '用户名至少 3 个字符', 400)
  }
  if (password.length < 6) {
    throw new ApiError('INVALID_PARAM', '密码至少 6 位', 400)
  }

  if (await detectAuthApi()) {
    const payload = await request<AuthPayload>('/auth/register', {
      method: 'POST',
      body: JSON.stringify({ username: name, password }),
    })
    persist(payload)
    return payload.user
  }

  const users = readLocalUsers()
  if (users.some((item) => item.username === name)) {
    throw new ApiError('USERNAME_TAKEN', '该用户名已被注册', 409)
  }
  const created: LocalUser = {
    userId: `u_${crypto.randomUUID().slice(0, 8)}`,
    username: name,
    createdAt: new Date().toISOString(),
    passwordHash: await sha256(password),
  }
  writeLocalUsers([...users, created])
  const payload = localLogin(created)
  persist(payload)
  return payload.user
}

/** 当前登录的是不是本地模拟账号（后端接口还没做时用来提示） */
export function isLocalAccount(): boolean {
  return (localStorage.getItem(TOKEN_KEY) ?? '').startsWith('local-')
}
