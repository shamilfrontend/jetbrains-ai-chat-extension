<script setup lang="ts">
import { computed, ref } from 'vue'
import type { UiToolCall } from '../stores/chat'
import { state, openPlan } from '../stores/chat'
import PlanCard from './PlanCard.vue'

const props = defineProps<{ call: UiToolCall }>()
const expanded = ref(props.call.status === 'error')

const isPlanTool = computed(() => props.call.exposedName === 'create_plan' || props.call.exposedName === 'update_plan')

interface PlanInfo {
  planPath: string
  name: string
  overview: string
  status: string
  progressLabel?: string | null
  todos: { id: string; content: string; status: string }[]
}

const planInfo = computed<PlanInfo | null>(() => {
  if (!isPlanTool.value) return null
  if (props.call.status !== 'done' && props.call.status !== 'error') return null
  if (!props.call.result) return null
  try {
    const parsed = JSON.parse(props.call.result)
    if (parsed && typeof parsed.planPath === 'string') {
      return {
        planPath: parsed.planPath,
        name: parsed.name ?? '',
        overview: parsed.overview ?? '',
        status: parsed.status ?? 'ready',
        progressLabel: parsed.progressLabel ?? null,
        todos: parsed.todos ?? [],
      }
    }
  } catch {
    return null
  }
  return null
})

const showPlanCard = computed(() => isPlanTool.value && (planInfo.value != null || props.call.status !== 'done'))

const planCompletedTodos = computed(
  () => (planInfo.value?.todos ?? []).filter((todo) => todo.status === 'completed').length,
)
const planTotalTodos = computed(() => (planInfo.value?.todos ?? []).length)

const isActivePlan = computed(
  () => !!planInfo.value && state.session?.activePlan?.planPath === planInfo.value.planPath,
)

const pendingTitle = computed(() => {
  if (props.call.exposedName === 'create_plan') return 'Создание плана…'
  return 'Обновление плана…'
})

const statusLabel = computed(() => {
  switch (props.call.status) {
    case 'pending':
      return 'ожидает'
    case 'awaiting_approval':
      return 'нужно подтверждение'
    case 'running':
      return 'выполняется'
    case 'done':
      return 'готово'
    case 'error':
      return 'ошибка'
    case 'rejected':
      return 'отклонено'
    default:
      return props.call.status
  }
})

const statusClass = computed(() => {
  switch (props.call.status) {
    case 'done':
      return 'status-done'
    case 'error':
    case 'rejected':
      return 'status-error'
    case 'running':
    case 'awaiting_approval':
      return 'status-running'
    default:
      return 'status-pending'
  }
})

const prettyArgs = computed(() => {
  try {
    return JSON.stringify(JSON.parse(props.call.arguments || '{}'), null, 2)
  } catch {
    return props.call.arguments
  }
})

const resultPreview = computed(() => {
  const result = props.call.result ?? ''
  if (result.length > 8000) {
    return result.slice(0, 8000) + '\n...[показано начало результата]'
  }
  return result
})
</script>

<template>
  <template v-if="showPlanCard">
    <button
      v-if="planInfo && isActivePlan"
      class="plan-inline-row"
      type="button"
      :title="`Открыть план: ${planInfo.planPath}`"
      @click="openPlan(planInfo.planPath)"
    >
      <span class="tool-dot"></span>
      <span class="plan-inline-title">
        {{ call.exposedName === 'update_plan' ? 'План обновлён' : 'План создан' }}
      </span>
      <span class="plan-inline-name">{{ planInfo.name || 'План' }}</span>
    </button>
    <PlanCard
      v-else-if="planInfo"
      :plan-path="planInfo.planPath"
      :name="planInfo.name"
      :overview="planInfo.overview"
      :progress-label="planInfo.progressLabel"
      :is-update="call.exposedName === 'update_plan'"
      :status-class="statusClass"
      :completed-todos="planCompletedTodos"
      :total-todos="planTotalTodos"
    />
    <div v-else class="plan-card" :class="statusClass">
      <div class="plan-card-head">
        {{ call.exposedName === 'update_plan' ? 'План обновлён' : 'План создан' }}
      </div>
      <div class="plan-card-pending">
        <span>{{ call.status === 'error' || call.status === 'rejected' ? statusLabel : pendingTitle }}</span>
      </div>
      <div v-if="call.status === 'error' && call.result" class="plan-card-error">{{ resultPreview }}</div>
    </div>
  </template>

  <div v-else class="tool-card" :class="statusClass">
    <button class="tool-head" type="button" @click="expanded = !expanded">
      <span class="tool-chevron">{{ expanded ? '▾' : '▸' }}</span>
      <span class="tool-dot"></span>
      <span class="tool-name">{{ call.rawName || call.exposedName }}</span>
      <span class="tool-server">{{ call.serverId === 'ide' ? 'IDE' : call.serverLabel || 'MCP' }}</span>
      <span class="tool-status">{{ statusLabel }}</span>
    </button>
    <div v-if="expanded" class="tool-body">
      <div class="tool-section-title">Аргументы</div>
      <pre class="tool-json">{{ prettyArgs }}</pre>
      <template v-if="call.result">
        <div class="tool-section-title">Результат</div>
        <pre class="tool-result">{{ resultPreview }}</pre>
      </template>
      <div v-if="call.status === 'awaiting_approval'" class="tool-awaiting">
        Ожидает вашего подтверждения ниже.
      </div>
    </div>
  </div>
</template>
