import type { TaskSummary } from '../types/api'

/**
 * 任务归属（只在前端做隔离）。
 *
 * 后端目前不区分用户，所有任务都堆在同一张表里。这里用 localStorage 记一份
 * 「任务 → 用户」的映射，让每个账号只看到自己提交的任务。
 * 这只是界面隔离，不是安全隔离：换浏览器、清缓存、直接调接口都能绕过。
 * 真要隔离必须等后端给 translate_task.user_id 填上值并按 token 过滤。
 */

const OWNERS_KEY = 'videomind.task.owners'
/** 记录历史任务被谁认领过，避免每个新用户都把存量任务吃一遍 */
const CLAIMED_KEY = 'videomind.task.claimedBy'

type Owners = Record<string, string>

function readOwners(): Owners {
  try {
    const raw = localStorage.getItem(OWNERS_KEY)
    return raw ? (JSON.parse(raw) as Owners) : {}
  } catch {
    return {}
  }
}

function writeOwners(owners: Owners) {
  localStorage.setItem(OWNERS_KEY, JSON.stringify(owners))
}

/** 上传成功后立刻登记归属 */
export function claimTask(taskId: string, userId: string) {
  const owners = readOwners()
  owners[taskId] = userId
  writeOwners(owners)
}

/**
 * 过滤出当前用户能看到的任务。
 *
 * 历史任务（没有归属记录的）交给第一个登录的账号统一认领，
 * 否则老数据在谁的列表里都不出现，看着像丢了。
 */
export function filterForUser(tasks: TaskSummary[], userId: string): TaskSummary[] {
  const owners = readOwners()
  const legacy = tasks.filter((item) => !owners[item.taskId])

  if (legacy.length > 0) {
    const claimedBy = localStorage.getItem(CLAIMED_KEY)
    if (!claimedBy) {
      for (const item of legacy) {
        owners[item.taskId] = userId
      }
      writeOwners(owners)
      localStorage.setItem(CLAIMED_KEY, userId)
      return tasks
    }
  }

  return tasks.filter((item) => owners[item.taskId] === userId)
}

/** 退出登录时不动归属记录：换个账号登录还能各看各的 */
