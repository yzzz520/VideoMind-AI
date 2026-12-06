<script setup lang="ts">
import type { TaskStage, TaskStatus } from '../types/api'

const props = defineProps<{
  status: TaskStatus
  stage: TaskStage | null
}>()

const stages: { key: TaskStage; label: string }[] = [
  { key: 'EXTRACT_AUDIO', label: '提取音频' },
  { key: 'VAD', label: '语音分段' },
  { key: 'ASR', label: '语音识别' },
  { key: 'TRANSLATE', label: '语境翻译' },
  { key: 'RENDER', label: '生成字幕' },
]

function currentIndex(): number {
  if (props.status === 'SUCCEEDED') {
    return stages.length
  }
  if (!props.stage) {
    return -1
  }
  return stages.findIndex((item) => item.key === props.stage)
}

function stepClass(index: number): string {
  const active = currentIndex()
  if (props.status === 'FAILED' && index === active) {
    return 'failed'
  }
  if (props.status === 'SUCCEEDED' || index < active) {
    return 'done'
  }
  if (index === active && props.status === 'RUNNING') {
    return 'active'
  }
  return 'pending'
}
</script>

<template>
  <ol class="timeline">
    <li v-for="(step, index) in stages" :key="step.key" class="step" :class="stepClass(index)">
      <span class="dot"></span>
      <span class="label">{{ step.label }}</span>
    </li>
  </ol>
</template>

<style scoped>
.timeline {
  display: flex;
  list-style: none;
  margin: 16px 0 12px;
  padding: 0;
}

.step {
  position: relative;
  flex: 1;
  text-align: center;
  min-width: 0;
}

.step::before {
  content: '';
  position: absolute;
  top: 5px;
  left: -50%;
  width: 100%;
  height: 1px;
  background: var(--border);
}

.step:first-child::before {
  display: none;
}

.dot {
  position: relative;
  z-index: 1;
  display: block;
  width: 10px;
  height: 10px;
  margin: 0 auto 8px;
  border-radius: 50%;
  border: 1px solid var(--border-strong);
  background: var(--bg-soft);
}

.label {
  display: block;
  font-size: 12px;
  line-height: 1.35;
  color: var(--faint);
  white-space: nowrap;
}

.step.done .dot {
  background: var(--accent);
  border-color: var(--accent);
}

.step.done .label {
  color: var(--text);
}

.step.done::before {
  background: rgba(94, 234, 212, 0.35);
}

.step.active .dot {
  background: var(--accent-3);
  border-color: var(--accent-3);
  box-shadow: 0 0 0 4px rgba(56, 189, 248, 0.15);
}

.step.active .label {
  color: var(--accent-3);
}

.step.active::before {
  background: rgba(94, 234, 212, 0.35);
}

.step.failed .dot {
  background: #f87171;
  border-color: #f87171;
}

.step.failed .label {
  color: #f87171;
}

@media (max-width: 420px) {
  .label {
    font-size: 11px;
    white-space: normal;
  }
}
</style>
