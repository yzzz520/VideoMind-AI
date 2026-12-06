<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import {
  deleteAdminTask,
  fetchAdminTasks,
  fetchHealth,
  fetchOverview,
  retryAdminTask,
} from '../api/admin'
import type { AdminHealth, AdminOverview, AdminTaskPage } from '../api/admin'
import { ApiError } from '../api/client'
import { currentUser, logout } from '../auth/session'

/**
 * 管理面板。
 *
 * 三块内容对应三个问题：
 *   1. 谁在用、用了多少（用户用量）
 *   2. 现在卡在哪条任务上（全局任务 + 队列）
 *   3. 这台机器还撑得住吗（磁盘、Ollama、耗时）
 *
 * 只读为主，唯一的写操作是「代重试」和「删任务」——这两件事在单 Worker 排队时是真需要的：
 * 用户把失败任务留在列表里反复点重试，会把队列占满。
 */

const router = useRouter()

const loading = ref(false)
const errorMessage = ref('')
const overview = ref<AdminOverview | null>(null)
const health = ref<AdminHealth | null>(null)
const taskPage = ref<AdminTaskPage | null>(null)
const statusFilter = ref('ALL')
const busyTaskId = ref('')
const toast = ref('')
let toastTimer: number | undefined

const STATUS_TABS = [
  { key: 'ALL', label: '全部' },
  { key: 'QUEUED', label: '排队' },
  { key: 'RUNNING', label: '进行中' },
  { key: 'SUCCEEDED', label: '成功' },
  { key: 'FAILED', label: '失败' },
]

const STATUS_LABELS: Record<string, string> = {
  QUEUED: '排队中',
  RUNNING: '处理中',
  SUCCEEDED: '已完成',
  FAILED: '失败',
}

const totalUsers = computed(() => overview.value?.totals.userCount ?? 0)

function showToast(text: string) {
  toast.value = text
  window.clearTimeout(toastTimer)
  toastTimer = window.setTimeout(() => {
    toast.value = ''
  }, 2600)
}

function errorText(error: unknown, fallback: string) {
  return error instanceof ApiError ? error.message : fallback
}

async function loadOverview() {
  overview.value = await fetchOverview()
}

async function loadTasks(status = statusFilter.value) {
  statusFilter.value = status
  taskPage.value = await fetchAdminTasks({ status, page: 1, size: 50 })
}

async function loadHealth() {
  health.value = await fetchHealth()
}

async function loadAll() {
  loading.value = true
  errorMessage.value = ''
  try {
    await Promise.all([loadOverview(), loadTasks(), loadHealth()])
  } catch (error) {
    errorMessage.value = errorText(error, '管理数据加载失败')
  } finally {
    loading.value = false
  }
}

async function switchStatus(status: string) {
  try {
    await loadTasks(status)
  } catch (error) {
    showToast(errorText(error, '任务列表加载失败'))
  }
}

async function onRetry(taskId: string) {
  busyTaskId.value = taskId
  try {
    await retryAdminTask(taskId)
    showToast('已重新排队')
    await Promise.all([loadTasks(), loadOverview(), loadHealth()])
  } catch (error) {
    showToast(errorText(error, '重试失败'))
  } finally {
    busyTaskId.value = ''
  }
}

async function onDelete(taskId: string) {
  if (!window.confirm(`删除任务 ${taskId}？数据库记录和磁盘文件都会清掉，无法恢复。`)) {
    return
  }
  busyTaskId.value = taskId
  try {
    await deleteAdminTask(taskId)
    showToast('任务已删除')
    await Promise.all([loadTasks(), loadOverview(), loadHealth()])
  } catch (error) {
    showToast(errorText(error, '删除失败'))
  } finally {
    busyTaskId.value = ''
  }
}

/** 整个面板里唯一需要格式化的东西就是体积，写成一个函数比到处算 KB/MB 清楚 */
function formatBytes(bytes: number | null | undefined): string {
  const value = bytes ?? 0
  if (value <= 0) {
    return '0'
  }
  const units = ['B', 'KB', 'MB', 'GB', 'TB']
  let size = value
  let unit = 0
  while (size >= 1024 && unit < units.length - 1) {
    size /= 1024
    unit += 1
  }
  return `${size >= 100 ? size.toFixed(0) : size.toFixed(1)} ${units[unit]}`
}

function formatDuration(seconds: number | null | undefined): string {
  if (seconds == null) {
    return '—'
  }
  if (seconds < 60) {
    return `${seconds.toFixed(1)} 秒`
  }
  const minutes = Math.floor(seconds / 60)
  const rest = Math.round(seconds % 60)
  return `${minutes} 分 ${rest} 秒`
}

/** 后端给的是 ISO 字符串，这里只保留「月-日 时:分」，面板不需要秒和时区 */
function formatTime(iso: string | null | undefined): string {
  if (!iso) {
    return '—'
  }
  const date = new Date(iso.endsWith('Z') || iso.includes('+') ? iso : `${iso}Z`)
  if (Number.isNaN(date.getTime())) {
    return iso
  }
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`
}

function shortId(taskId: string): string {
  return taskId.length > 12 ? `${taskId.slice(0, 8)}…${taskId.slice(-4)}` : taskId
}

function diskPercent(total: number, usable: number): number {
  if (!total) {
    return 0
  }
  return Math.min(100, Math.max(0, ((total - usable) / total) * 100))
}

async function signOut() {
  logout()
  await router.replace('/login')
}

onMounted(loadAll)
onUnmounted(() => window.clearTimeout(toastTimer))
</script>

<template>
  <div class="admin">
    <header class="admin-top">
      <div class="admin-top-left">
        <button class="admin-back" type="button" @click="router.push('/studio')">← 工作台</button>
        <div>
          <h1>管理面板</h1>
          <p class="admin-sub">
            当前账号 {{ currentUser?.username }}
            <span class="admin-badge">ADMIN</span>
          </p>
        </div>
      </div>
      <div class="admin-top-right">
        <button class="admin-ghost" type="button" :disabled="loading" @click="loadAll">
          {{ loading ? '刷新中…' : '刷新' }}
        </button>
        <button class="admin-ghost" type="button" @click="signOut">退出</button>
      </div>
    </header>

    <p v-if="errorMessage" class="admin-error">{{ errorMessage }}</p>

    <!-- 一档：用户用量 -->
    <section class="admin-card">
      <div class="admin-card-head">
        <h2>用户用量</h2>
        <span class="admin-meta">
          共 {{ totalUsers }} 个账号 ·
          任务 {{ overview?.totals.taskTotal ?? 0 }} ·
          视频 {{ overview?.totals.videoCount ?? 0 }} ·
          占用 {{ formatBytes(overview?.totals.diskBytes) }}
        </span>
      </div>

      <div class="admin-table-wrap">
        <table class="admin-table">
          <thead>
            <tr>
              <th>用户名</th>
              <th>用户 ID</th>
              <th>角色</th>
              <th class="num">任务</th>
              <th class="num">成功</th>
              <th class="num">失败</th>
              <th class="num">进行中</th>
              <th class="num">视频</th>
              <th class="num">占用</th>
              <th>最后活跃</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="user in overview?.users ?? []" :key="user.userId ?? 'anonymous'">
              <td class="strong">{{ user.username }}</td>
              <td class="mono">{{ user.userId ?? '—' }}</td>
              <td>
                <span :class="['role-pill', user.role === 'ADMIN' ? 'role-admin' : '']">{{ user.role }}</span>
              </td>
              <td class="num">{{ user.taskTotal }}</td>
              <td class="num ok">{{ user.succeeded }}</td>
              <td class="num" :class="{ bad: user.failed > 0 }">{{ user.failed }}</td>
              <td class="num">{{ user.active }}</td>
              <td class="num">{{ user.videoCount }}</td>
              <td class="num">{{ formatBytes(user.diskBytes) }}</td>
              <td>{{ formatTime(user.lastActiveAt) }}</td>
            </tr>
            <tr v-if="overview?.anonymous" class="anon-row">
              <td class="strong">{{ overview.anonymous.username }}</td>
              <td class="mono">—</td>
              <td><span class="role-pill">未归属</span></td>
              <td class="num">{{ overview.anonymous.taskTotal }}</td>
              <td class="num ok">{{ overview.anonymous.succeeded }}</td>
              <td class="num" :class="{ bad: overview.anonymous.failed > 0 }">{{ overview.anonymous.failed }}</td>
              <td class="num">{{ overview.anonymous.active }}</td>
              <td class="num">{{ overview.anonymous.videoCount }}</td>
              <td class="num">{{ formatBytes(overview.anonymous.diskBytes) }}</td>
              <td>{{ formatTime(overview.anonymous.lastActiveAt) }}</td>
            </tr>
            <tr v-if="!overview?.users?.length && !overview?.anonymous">
              <td colspan="10" class="empty">还没有任何账号</td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>

    <!-- 二档：全局任务 -->
    <section class="admin-card">
      <div class="admin-card-head">
        <h2>全部任务</h2>
        <div class="admin-tabs">
          <button
            v-for="tab in STATUS_TABS"
            :key="tab.key"
            class="admin-tab"
            :class="{ active: statusFilter === tab.key }"
            type="button"
            @click="switchStatus(tab.key)"
          >
            {{ tab.label }}
            <span class="tab-count">{{ taskPage?.statusCounts?.[tab.key] ?? 0 }}</span>
          </button>
        </div>
      </div>

      <div class="admin-table-wrap">
        <table class="admin-table">
          <thead>
            <tr>
              <th>任务</th>
              <th>用户</th>
              <th>文件</th>
              <th>状态</th>
              <th class="num">进度</th>
              <th>创建时间</th>
              <th>失败原因</th>
              <th class="ops">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="task in taskPage?.items ?? []" :key="task.taskId">
              <td class="mono" :title="task.taskId">{{ shortId(task.taskId) }}</td>
              <td>{{ task.username }}</td>
              <td class="file-cell" :title="task.fileName">{{ task.fileName }}</td>
              <td>
                <span :class="['status-pill', `status-${task.status.toLowerCase()}`]">
                  {{ STATUS_LABELS[task.status] ?? task.status }}
                </span>
              </td>
              <td class="num">{{ task.progress }}%</td>
              <td>{{ formatTime(task.createdAt) }}</td>
              <td class="err-cell" :title="task.errorMessage ?? ''">{{ task.errorCode ?? '—' }}</td>
              <td class="ops">
                <button
                  v-if="task.status === 'FAILED'"
                  class="mini-btn"
                  type="button"
                  :disabled="busyTaskId === task.taskId"
                  @click="onRetry(task.taskId)"
                >
                  重试
                </button>
                <button
                  v-if="task.status !== 'RUNNING'"
                  class="mini-btn danger"
                  type="button"
                  :disabled="busyTaskId === task.taskId"
                  @click="onDelete(task.taskId)"
                >
                  删除
                </button>
                <span v-if="task.status === 'RUNNING'" class="ops-hint">处理中</span>
              </td>
            </tr>
            <tr v-if="!taskPage?.items?.length">
              <td colspan="8" class="empty">这一档没有任务</td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>

    <!-- 三档：系统健康 -->
    <section class="admin-grid">
      <div class="admin-card">
        <h2>磁盘</h2>
        <template v-if="health">
          <div class="meter">
            <div class="meter-bar">
              <div
                class="meter-fill"
                :style="{ width: `${diskPercent(health.storage.totalBytes, health.storage.usableBytes)}%` }"
              ></div>
            </div>
            <p class="meter-text">
              已用 {{ formatBytes(health.storage.totalBytes - health.storage.usableBytes) }} /
              {{ formatBytes(health.storage.totalBytes) }}，剩余
              <strong>{{ formatBytes(health.storage.usableBytes) }}</strong>
            </p>
          </div>
          <dl class="admin-dl">
            <div><dt>上传目录</dt><dd>{{ formatBytes(health.storage.uploadsBytes) }}</dd></div>
            <div><dt>中间产物</dt><dd>{{ formatBytes(health.storage.workBytes) }}</dd></div>
            <div><dt>日志</dt><dd>{{ formatBytes(health.storage.logsBytes) }}</dd></div>
          </dl>
        </template>
        <p v-else class="empty">—</p>
      </div>

      <div class="admin-card">
        <h2>队列</h2>
        <template v-if="health">
          <div class="queue-row">
            <div class="queue-num">
              <span class="queue-value">{{ health.queued }}</span>
              <span class="queue-label">排队中</span>
            </div>
            <div class="queue-num">
              <span class="queue-value">{{ health.running }}</span>
              <span class="queue-label">处理中</span>
            </div>
            <div class="queue-num">
              <span class="queue-value">{{ health.maxConcurrent }}</span>
              <span class="queue-label">并发上限</span>
            </div>
          </div>
          <p class="health-note">
            Worker {{ health.workerEnabled ? '已开启' : '已关闭' }}
            <span v-if="!health.workerEnabled" class="warn">（新任务会一直停在排队）</span>
          </p>
          <ul v-if="health.runningTasks.length" class="running-list">
            <li v-for="item in health.runningTasks" :key="item.taskId">
              <span class="mono">{{ shortId(item.taskId) }}</span>
              <span class="running-file" :title="item.fileName">{{ item.fileName }}</span>
              <span>{{ item.stage ?? '—' }} {{ item.progress }}%</span>
            </li>
          </ul>
        </template>
        <p v-else class="empty">—</p>
      </div>

      <div class="admin-card">
        <h2>Ollama</h2>
        <template v-if="health">
          <p class="health-line">
            <span :class="['dot', health.ollama.reachable ? 'dot-ok' : 'dot-bad']"></span>
            {{ health.ollama.reachable ? '可达' : '连不上' }}
            <span class="admin-meta">{{ health.ollama.latencyMs }} ms</span>
          </p>
          <p class="health-note mono">{{ health.ollama.baseUrl }}</p>
          <div v-if="health.ollama.models.length" class="model-list">
            <span v-for="model in health.ollama.models" :key="model" class="model-pill">{{ model }}</span>
          </div>
          <p v-else class="health-note">没有列出模型，翻译阶段会失败</p>
        </template>
        <p v-else class="empty">—</p>
      </div>

      <div class="admin-card">
        <h2>近 24 小时</h2>
        <template v-if="health">
          <div class="queue-row">
            <div class="queue-num">
              <span class="queue-value">{{ health.tasksLast24h }}</span>
              <span class="queue-label">成功任务</span>
            </div>
            <div class="queue-num">
              <span class="queue-value small">{{ formatDuration(health.avgTaskSeconds24h) }}</span>
              <span class="queue-label">平均耗时</span>
            </div>
          </div>
          <p class="health-note">平均耗时按 created_at → updated_at 计算，含排队时间。</p>
        </template>
        <p v-else class="empty">—</p>
      </div>
    </section>

    <p v-if="toast" class="admin-toast">{{ toast }}</p>
  </div>
</template>

<style scoped>
.admin {
  max-width: 1180px;
  margin: 0 auto;
  padding: 28px 20px 64px;
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.admin-top {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}

.admin-top-left {
  display: flex;
  align-items: flex-start;
  gap: 14px;
}

.admin-top h1 {
  margin: 2px 0 4px;
  font-size: 22px;
  letter-spacing: 0.2px;
}

.admin-sub {
  margin: 0;
  font-size: 13px;
  color: var(--muted);
  display: flex;
  align-items: center;
  gap: 8px;
}

.admin-badge {
  padding: 1px 7px;
  border-radius: 999px;
  border: 1px solid rgba(94, 234, 212, 0.45);
  color: var(--accent);
  font-size: 11px;
  letter-spacing: 0.6px;
}

.admin-top-right {
  display: flex;
  gap: 8px;
}

.admin-back,
.admin-ghost {
  padding: 7px 12px;
  border-radius: 9px;
  border: 1px solid var(--border-strong);
  background: rgba(255, 255, 255, 0.04);
  color: var(--text);
  font: inherit;
  font-size: 13px;
  cursor: pointer;
  transition: background 0.18s ease, border-color 0.18s ease;
}

.admin-back:hover,
.admin-ghost:hover:not(:disabled) {
  background: rgba(255, 255, 255, 0.08);
  border-color: rgba(94, 234, 212, 0.4);
}

.admin-ghost:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.admin-card {
  padding: 18px 18px 16px;
  border-radius: 16px;
  border: 1px solid var(--border-strong);
  background: rgba(255, 255, 255, 0.03);
}

.admin-card h2 {
  margin: 0 0 12px;
  font-size: 15px;
  font-weight: 620;
}

.admin-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}

.admin-card-head h2 {
  margin: 0;
}

.admin-meta {
  font-size: 12px;
  color: var(--faint);
}

.admin-table-wrap {
  overflow-x: auto;
}

.admin-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 13px;
}

.admin-table th {
  text-align: left;
  font-weight: 500;
  font-size: 12px;
  color: var(--faint);
  padding: 8px 10px;
  border-bottom: 1px solid var(--border-strong);
  white-space: nowrap;
}

.admin-table td {
  padding: 9px 10px;
  border-bottom: 1px solid rgba(255, 255, 255, 0.05);
  vertical-align: middle;
}

.admin-table tr:last-child td {
  border-bottom: none;
}

.admin-table .num {
  text-align: right;
  font-variant-numeric: tabular-nums;
}

.admin-table .ops {
  text-align: right;
  white-space: nowrap;
}

.admin-table .ok {
  color: #5eead4;
}

.admin-table .bad {
  color: #fca5a5;
}

.strong {
  font-weight: 600;
}

.mono {
  font-family: ui-monospace, 'Cascadia Code', Consolas, monospace;
  font-size: 12px;
  color: var(--muted);
}

.file-cell {
  max-width: 220px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.err-cell {
  max-width: 150px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: #fca5a5;
}

.empty {
  text-align: center;
  color: var(--faint);
  padding: 18px 0;
  font-size: 13px;
}

.anon-row {
  background: rgba(255, 255, 255, 0.02);
}

.role-pill {
  padding: 1px 8px;
  border-radius: 999px;
  border: 1px solid var(--border-strong);
  font-size: 11px;
  color: var(--muted);
}

.role-admin {
  border-color: rgba(94, 234, 212, 0.45);
  color: var(--accent);
}

.status-pill {
  padding: 1px 8px;
  border-radius: 999px;
  font-size: 11.5px;
  border: 1px solid transparent;
}

.status-queued {
  color: #fcd34d;
  border-color: rgba(252, 211, 77, 0.35);
  background: rgba(252, 211, 77, 0.08);
}

.status-running {
  color: #7dd3fc;
  border-color: rgba(125, 211, 252, 0.35);
  background: rgba(125, 211, 252, 0.08);
}

.status-succeeded {
  color: #5eead4;
  border-color: rgba(94, 234, 212, 0.35);
  background: rgba(94, 234, 212, 0.08);
}

.status-failed {
  color: #fca5a5;
  border-color: rgba(248, 113, 113, 0.35);
  background: rgba(248, 113, 113, 0.08);
}

.admin-tabs {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}

.admin-tab {
  padding: 5px 10px;
  border-radius: 8px;
  border: 1px solid var(--border-strong);
  background: transparent;
  color: var(--muted);
  font: inherit;
  font-size: 12.5px;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.admin-tab:hover {
  color: var(--text);
  border-color: rgba(94, 234, 212, 0.35);
}

.admin-tab.active {
  color: var(--accent);
  border-color: rgba(94, 234, 212, 0.5);
  background: rgba(94, 234, 212, 0.08);
}

.tab-count {
  font-size: 11px;
  color: var(--faint);
  font-variant-numeric: tabular-nums;
}

.mini-btn {
  padding: 4px 10px;
  margin-left: 6px;
  border-radius: 7px;
  border: 1px solid var(--border-strong);
  background: rgba(255, 255, 255, 0.04);
  color: var(--text);
  font: inherit;
  font-size: 12px;
  cursor: pointer;
}

.mini-btn:hover:not(:disabled) {
  border-color: rgba(94, 234, 212, 0.45);
}

.mini-btn.danger {
  color: #fca5a5;
  border-color: rgba(248, 113, 113, 0.3);
}

.mini-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.ops-hint {
  font-size: 12px;
  color: var(--faint);
}

.admin-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(260px, 1fr));
  gap: 16px;
}

.meter-bar {
  height: 8px;
  border-radius: 999px;
  background: rgba(255, 255, 255, 0.08);
  overflow: hidden;
}

.meter-fill {
  height: 100%;
  border-radius: inherit;
  background: linear-gradient(135deg, var(--accent), var(--accent-2));
}

.meter-text {
  margin: 8px 0 0;
  font-size: 12.5px;
  color: var(--muted);
}

.admin-dl {
  margin: 12px 0 0;
  display: grid;
  gap: 6px;
  font-size: 12.5px;
}

.admin-dl div {
  display: flex;
  justify-content: space-between;
  gap: 12px;
}

.admin-dl dt {
  color: var(--faint);
}

.admin-dl dd {
  margin: 0;
  font-variant-numeric: tabular-nums;
}

.queue-row {
  display: flex;
  gap: 18px;
  flex-wrap: wrap;
}

.queue-num {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.queue-value {
  font-size: 24px;
  font-weight: 620;
  font-variant-numeric: tabular-nums;
  line-height: 1.1;
}

.queue-value.small {
  font-size: 17px;
  padding-top: 5px;
}

.queue-label {
  font-size: 12px;
  color: var(--faint);
}

.health-line {
  margin: 0;
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
}

.health-note {
  margin: 8px 0 0;
  font-size: 12px;
  color: var(--faint);
  line-height: 1.55;
}

.dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  display: inline-block;
}

.dot-ok {
  background: #5eead4;
  box-shadow: 0 0 8px rgba(94, 234, 212, 0.6);
}

.dot-bad {
  background: #f87171;
  box-shadow: 0 0 8px rgba(248, 113, 113, 0.5);
}

.model-list {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 10px;
}

.model-pill {
  padding: 2px 8px;
  border-radius: 999px;
  border: 1px solid var(--border-strong);
  font-size: 11.5px;
  color: var(--muted);
}

.running-list {
  list-style: none;
  margin: 12px 0 0;
  padding: 0;
  display: grid;
  gap: 6px;
  font-size: 12px;
  color: var(--muted);
}

.running-list li {
  display: flex;
  align-items: center;
  gap: 8px;
}

.running-file {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--faint);
}

.warn {
  color: #fcd34d;
}

.admin-error {
  margin: 0;
  padding: 10px 14px;
  border-radius: 10px;
  border: 1px solid rgba(248, 113, 113, 0.35);
  background: rgba(248, 113, 113, 0.1);
  color: #fca5a5;
  font-size: 13px;
}

.admin-toast {
  position: fixed;
  left: 50%;
  bottom: 34px;
  transform: translateX(-50%);
  margin: 0;
  padding: 9px 16px;
  border-radius: 10px;
  background: rgba(15, 23, 42, 0.92);
  border: 1px solid var(--border-strong);
  font-size: 13px;
  color: var(--text);
  z-index: 60;
}
</style>
