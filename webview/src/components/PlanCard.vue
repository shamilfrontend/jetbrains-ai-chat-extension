<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { state, buildPlan, openPlan } from '../stores/chat'

const props = defineProps<{
  planPath: string
  name: string
  overview?: string
  progressLabel?: string | null
  isUpdate?: boolean
  statusClass?: string
  completedTodos?: number
  totalTodos?: number
}>()

const isActivePlan = computed(
  () => !!props.planPath && state.session?.activePlan?.planPath === props.planPath,
)
const planStatus = computed(() => state.session?.activePlan?.status)
const isRunning = computed(() => state.running)

const collapsed = ref(false)
const closed = ref(false)
watch(
  () => props.planPath,
  () => {
    collapsed.value = false
    closed.value = false
  },
)

const totalTodos = computed(() => props.totalTodos ?? 0)
const completedTodos = computed(() => props.completedTodos ?? 0)
const hasTodos = computed(() => totalTodos.value > 0)

const buildLabel = computed(() => {
  if (!isActivePlan.value) return 'Сделать по плану'
  if (planStatus.value === 'building' && isRunning.value) return 'Выполняется…'
  if (planStatus.value === 'building' && !isRunning.value) return 'Продолжить'
  if (planStatus.value === 'built') return 'Выполнить снова'
  return 'Сделать по плану'
})

const canBuild = computed(() => {
  if (!isActivePlan.value || isRunning.value) return false
  return planStatus.value === 'ready' || planStatus.value === 'built' || planStatus.value === 'building'
})
</script>

<template>
  <div v-if="!closed" class="plan-card" :class="[statusClass, { 'plan-card-collapsed': collapsed }]">
    <div class="plan-card-head">
      <span class="plan-card-head-title">{{ isUpdate ? 'План обновлён' : 'План создан' }}</span>
      <template v-if="collapsed">
        <span class="plan-card-collapsed-name">{{ name || 'План' }}</span>
        <span v-if="hasTodos" class="plan-card-collapsed-count">{{ completedTodos }}/{{ totalTodos }}</span>
      </template>
      <button
        class="plan-card-collapse"
        type="button"
        :title="collapsed ? 'Развернуть план' : 'Свернуть план'"
        :aria-expanded="!collapsed"
        @click="collapsed = !collapsed"
      >
        {{ collapsed ? '▸' : '▾' }}
      </button>
      <button
        class="plan-card-close"
        type="button"
        title="Закрыть план"
        aria-label="Закрыть план"
        @click="closed = true"
      >
        ×
      </button>
    </div>
    <template v-if="!collapsed">
      <div class="plan-card-name">{{ name || 'План' }}</div>
      <div v-if="overview" class="plan-card-overview">{{ overview }}</div>
      <div v-if="progressLabel" class="plan-card-progress">{{ progressLabel }}</div>
      <div class="plan-card-actions">
        <span v-if="hasTodos" class="plan-card-count">
          Выполнено {{ completedTodos }} из {{ totalTodos }}
        </span>
        <button class="btn btn-small" type="button" @click="openPlan(planPath)">Открыть план</button>
        <button class="btn btn-primary btn-small" type="button" :disabled="!canBuild" @click="buildPlan">
          {{ buildLabel }}
        </button>
      </div>
    </template>
  </div>
</template>
