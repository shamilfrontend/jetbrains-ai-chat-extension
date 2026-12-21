<script setup lang="ts">
import { computed } from 'vue'
import { state } from '../stores/chat'
import PlanCard from './PlanCard.vue'

const activePlan = computed(() => state.session?.activePlan ?? null)

interface ParsedPlanTool {
  planPath?: string
  name?: string
  overview?: string
  progressLabel?: string | null
}

function parsePlanToolResult(result?: string | null): ParsedPlanTool | null {
  if (!result) return null
  try {
    const parsed = JSON.parse(result)
    if (parsed && typeof parsed === 'object' && typeof parsed.planPath === 'string') {
      return {
        planPath: parsed.planPath,
        name: typeof parsed.name === 'string' ? parsed.name : '',
        overview: typeof parsed.overview === 'string' ? parsed.overview : '',
        progressLabel: parsed.progressLabel ?? null,
      }
    }
  } catch {
    return null
  }
  return null
}

const isUpdate = computed(() => {
  const plan = activePlan.value
  if (!plan) return false
  let lastCreate = false
  let lastAny = false
  for (const message of state.session?.messages ?? []) {
    for (const call of message.toolCalls) {
      if (call.status !== 'done') continue
      if (call.exposedName !== 'create_plan' && call.exposedName !== 'update_plan') continue
      const parsed = parsePlanToolResult(call.result)
      if (!parsed || parsed.planPath !== plan.planPath) continue
      lastAny = true
      if (call.exposedName === 'create_plan') lastCreate = true
    }
  }
  return lastAny && !lastCreate
})
</script>

<template>
  <div v-if="activePlan" class="pinned-plan">
    <PlanCard
      :plan-path="activePlan.planPath"
      :name="activePlan.name"
      :overview="activePlan.overview"
      :progress-label="activePlan.progressLabel"
      :is-update="isUpdate"
      :completed-todos="activePlan.completedTodos ?? 0"
      :total-todos="activePlan.totalTodos ?? 0"
    />
  </div>
</template>
