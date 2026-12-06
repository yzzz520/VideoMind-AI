<script setup lang="ts">
import { RouterLink } from 'vue-router'

defineProps<{
  title: string
  subtitle: string
  footerText: string
  footerLinkText: string
  footerTo: string
}>()
</script>

<template>
  <main class="auth">
    <div class="auth-glow" aria-hidden="true"></div>

    <RouterLink class="auth-brand" to="/">
      <span class="auth-mark">
        <svg viewBox="0 0 24 24" fill="none" aria-hidden="true">
          <path d="M8 5.5v13l10-6.5-10-6.5z" fill="currentColor" />
        </svg>
      </span>
      <span>VideoMind<span class="auth-ai">AI</span></span>
    </RouterLink>

    <section class="auth-card">
      <h1>{{ title }}</h1>
      <p class="auth-sub">{{ subtitle }}</p>
      <slot />
      <p class="auth-footer">
        {{ footerText }}
        <RouterLink :to="footerTo">{{ footerLinkText }}</RouterLink>
      </p>
    </section>

    <RouterLink class="auth-back" to="/">← 返回首页</RouterLink>
  </main>
</template>

<style scoped>
.auth {
  position: relative;
  min-height: 100vh;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 22px;
  padding: 40px 20px 64px;
  overflow: hidden;
}

.auth-glow {
  position: absolute;
  inset: -20% -10% auto -10%;
  height: 520px;
  background:
    radial-gradient(600px 300px at 30% 20%, rgba(94, 234, 212, 0.16), transparent 70%),
    radial-gradient(600px 300px at 70% 10%, rgba(129, 140, 248, 0.18), transparent 70%);
  filter: blur(10px);
  pointer-events: none;
}

.auth-brand {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 10px;
  font-weight: 700;
  font-size: 17px;
  letter-spacing: -0.01em;
}

.auth-mark {
  display: grid;
  place-items: center;
  width: 32px;
  height: 32px;
  border-radius: 9px;
  color: #04231f;
  background: linear-gradient(135deg, var(--accent), var(--accent-2));
  box-shadow: 0 6px 18px rgba(94, 234, 212, 0.25);
}

.auth-mark svg {
  width: 17px;
  height: 17px;
}

.auth-ai {
  color: var(--accent);
  font-weight: 800;
  margin-left: 2px;
}

.auth-card {
  position: relative;
  width: min(420px, 100%);
  padding: 32px 30px 26px;
  border-radius: 18px;
  border: 1px solid var(--border);
  background: linear-gradient(180deg, rgba(17, 25, 42, 0.86), rgba(8, 13, 24, 0.92));
  box-shadow: 0 30px 70px rgba(0, 0, 0, 0.5);
}

.auth-card h1 {
  margin: 0 0 8px;
  font-size: 22px;
  font-weight: 650;
}

.auth-sub {
  margin: 0 0 22px;
  font-size: 13.5px;
  line-height: 1.6;
  color: var(--muted);
}

.auth-footer {
  margin-top: 20px;
  font-size: 13px;
  color: var(--muted);
  text-align: center;
}

.auth-footer a {
  color: var(--accent);
  margin-left: 4px;
}

.auth-back {
  position: relative;
  font-size: 13px;
  color: var(--faint);
}

.auth-back:hover {
  color: var(--muted);
}
</style>
