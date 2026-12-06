import { createRouter, createWebHashHistory } from 'vue-router'
import { currentUser, isAdmin, normalizeSession } from '../auth/session'

/**
 * 使用 hash 模式，保证在纯静态托管上刷新 /studio 不会 404。
 * 后端改为 SPA 托管时，可换成 createWebHistory。
 */
const router = createRouter({
  history: createWebHashHistory(),
  routes: [
    {
      path: '/',
      name: 'landing',
      component: () => import('../pages/LandingPage.vue'),
    },
    {
      path: '/login',
      name: 'login',
      component: () => import('../pages/LoginPage.vue'),
      meta: { guestOnly: true },
    },
    {
      path: '/register',
      name: 'register',
      component: () => import('../pages/RegisterPage.vue'),
      meta: { guestOnly: true },
    },
    {
      path: '/studio',
      name: 'studio',
      component: () => import('../pages/StudioPage.vue'),
      meta: { requiresAuth: true },
    },
    {
      path: '/admin',
      name: 'admin',
      component: () => import('../pages/AdminPage.vue'),
      meta: { requiresAuth: true, requiresAdmin: true },
    },
    { path: '/:pathMatch(.*)*', redirect: '/' },
  ],
  scrollBehavior: () => ({ top: 0 }),
})

/**
 * 工作台要登录，登录页反过来不给已登录的人看。
 * 后端按 token 过滤任务后，登录态就是真正的数据边界，前端过滤只在本机模拟账号时兜底。
 */
router.beforeEach(async (to) => {
  // 后端 auth 上线前留在浏览器里的假 token 会被后端当成匿名，先清掉再判断
  await normalizeSession()
  const loggedIn = currentUser.value !== null
  if (to.meta.requiresAuth && !loggedIn) {
    return { name: 'login', query: { redirect: to.fullPath } }
  }
  // 管理页只放管理员进；真正的数据权限在后端，这里只是不给普通用户一个空白页
  if (to.meta.requiresAdmin && !isAdmin()) {
    return { name: 'studio' }
  }
  if (to.meta.guestOnly && loggedIn) {
    return { name: 'studio' }
  }
  return true
})

export default router
