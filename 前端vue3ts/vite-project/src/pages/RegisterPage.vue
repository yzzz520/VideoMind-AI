<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ApiError } from '../api/client'
import AuthPanel from '../components/AuthPanel.vue'
import PasswordInput from '../components/PasswordInput.vue'
import { register } from '../auth/session'

const router = useRouter()

const username = ref('')
const password = ref('')
const confirm = ref('')
const submitting = ref(false)
const errorMessage = ref('')

const canSubmit = computed(
  () => username.value.trim().length >= 3 && password.value.length >= 6 && confirm.value.length > 0,
)

async function submit() {
  if (!canSubmit.value || submitting.value) {
    return
  }
  errorMessage.value = ''
  if (password.value !== confirm.value) {
    errorMessage.value = '两次输入的密码不一致'
    return
  }
  submitting.value = true
  try {
    await register(username.value, password.value)
    await router.replace('/studio')
  } catch (error) {
    errorMessage.value = error instanceof ApiError ? error.message : '注册失败，请稍后重试'
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <AuthPanel
    title="注册账号"
    subtitle="账号用来区分任务归属，登录后只看到自己的任务。"
    footer-text="已经有账号？"
    footer-link-text="直接登录"
    footer-to="/login"
  >
    <form class="auth-form" @submit.prevent="submit">
      <label class="auth-field">
        <span>用户名</span>
        <input
          v-model="username"
          class="auth-input"
          type="text"
          autocomplete="username"
          placeholder="至少 3 个字符"
        />
      </label>
      <label class="auth-field">
        <span>密码</span>
        <PasswordInput
          v-model="password"
          autocomplete="new-password"
          placeholder="至少 6 位"
        />
      </label>
      <label class="auth-field">
        <span>确认密码</span>
        <PasswordInput
          v-model="confirm"
          autocomplete="new-password"
          placeholder="再输入一次"
        />
      </label>

      <p v-if="errorMessage" class="auth-error">{{ errorMessage }}</p>

      <button class="auth-submit" type="submit" :disabled="!canSubmit || submitting">
        {{ submitting ? '注册中…' : '注册并进入工作台' }}
      </button>

      <p class="auth-hint">
        密码在服务器只保存加盐哈希，不存明文；登录态是本机一张有时效的令牌。
      </p>
    </form>
  </AuthPanel>
</template>
