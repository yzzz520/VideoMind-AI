<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ApiError } from '../api/client'
import AuthPanel from '../components/AuthPanel.vue'
import PasswordInput from '../components/PasswordInput.vue'
import { login } from '../auth/session'

const router = useRouter()
const route = useRoute()

const username = ref('')
const password = ref('')
const submitting = ref(false)
const errorMessage = ref('')

const canSubmit = computed(() => username.value.trim().length > 0 && password.value.length > 0)

async function submit() {
  if (!canSubmit.value || submitting.value) {
    return
  }
  submitting.value = true
  errorMessage.value = ''
  try {
    await login(username.value, password.value)
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/studio'
    await router.replace(redirect)
  } catch (error) {
    errorMessage.value = error instanceof ApiError ? error.message : '登录失败，请稍后重试'
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <AuthPanel
    title="登录 VideoMind"
    subtitle="登录后进入工作台，上传视频、查看属于你的字幕任务。"
    footer-text="还没有账号？"
    footer-link-text="注册一个"
    footer-to="/register"
  >
    <form class="auth-form" @submit.prevent="submit">
      <label class="auth-field">
        <span>用户名</span>
        <input
          v-model="username"
          class="auth-input"
          type="text"
          autocomplete="username"
          placeholder="输入用户名"
        />
      </label>
      <label class="auth-field">
        <span>密码</span>
        <PasswordInput
          v-model="password"
          autocomplete="current-password"
          placeholder="输入密码"
        />
      </label>

      <p v-if="errorMessage" class="auth-error">{{ errorMessage }}</p>

      <button class="auth-submit" type="submit" :disabled="!canSubmit || submitting">
        {{ submitting ? '登录中…' : '登录' }}
      </button>

      <p class="auth-hint">
        登录态保存在本机浏览器；换设备或清缓存后重新登录即可，任务数据在服务器上。
      </p>
    </form>
  </AuthPanel>
</template>
