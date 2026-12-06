<script setup lang="ts">
import { ref } from 'vue'

/**
 * 带「显示/隐藏」眼睛的密码框。
 *
 * 密码打错一位就得全删重输，尤其手机键盘上，所以给一个可见性开关。
 * 默认仍然是密文，只在用户主动点开时才明文，不用改任何校验逻辑。
 */
withDefaults(
  defineProps<{
    modelValue: string
    autocomplete?: string
    placeholder?: string
  }>(),
  { autocomplete: 'current-password', placeholder: '输入密码' },
)

const emit = defineEmits<{ 'update:modelValue': [value: string] }>()
const visible = ref(false)

function onInput(event: Event) {
  emit('update:modelValue', (event.target as HTMLInputElement).value)
}
</script>

<template>
  <div class="auth-password">
    <input
      :value="modelValue"
      :type="visible ? 'text' : 'password'"
      :autocomplete="autocomplete"
      :placeholder="placeholder"
      class="auth-input"
      @input="onInput"
    />
    <button
      class="auth-eye"
      type="button"
      :aria-label="visible ? '隐藏密码' : '显示密码'"
      :title="visible ? '隐藏密码' : '显示密码'"
      @click="visible = !visible"
    >
      <!-- 睁眼：当前是密文，点了就明文显示 -->
      <svg v-if="!visible" viewBox="0 0 24 24" width="18" height="18" aria-hidden="true">
        <path
          d="M1.8 12S5.7 5.4 12 5.4 22.2 12 22.2 12 18.3 18.6 12 18.6 1.8 12 1.8 12Z"
          fill="none"
          stroke="currentColor"
          stroke-width="1.7"
          stroke-linejoin="round"
        />
        <circle cx="12" cy="12" r="3.1" fill="none" stroke="currentColor" stroke-width="1.7" />
      </svg>
      <!-- 闭眼带斜线：当前是明文，点了回到密文 -->
      <svg v-else viewBox="0 0 24 24" width="18" height="18" aria-hidden="true">
        <path
          d="M1.8 12S5.7 5.4 12 5.4 22.2 12 22.2 12 18.3 18.6 12 18.6 1.8 12 1.8 12Z"
          fill="none"
          stroke="currentColor"
          stroke-width="1.7"
          stroke-linejoin="round"
        />
        <circle cx="12" cy="12" r="3.1" fill="none" stroke="currentColor" stroke-width="1.7" />
        <path d="M3.5 3.5 20.5 20.5" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" />
      </svg>
    </button>
  </div>
</template>
