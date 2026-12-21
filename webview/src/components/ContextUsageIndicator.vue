<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { resolveContextWindow, resolveReserveOutputTokens, state } from '../stores/chat'
import {
  CONTEXT_USAGE_META,
  RESERVE_COLOR,
  estimateDraftTokens,
  estimateMessagesTokens,
  formatTokenCount,
  type ContextCategoryId,
} from '../utils/context'
import { useDismissOnOutside } from '../utils/overlays'

const props = defineProps<{ draftText?: string }>()

const ringSize = 16
const stroke = 2
const radius = (ringSize - stroke) / 2
const circumference = 2 * Math.PI * radius

const open = ref(false)
const triggerRef = ref<HTMLButtonElement | null>(null)
const popoverRef = ref<HTMLElement | null>(null)
const popoverStyle = ref<Record<string, string>>({})

const messages = computed(() => state.session?.messages ?? [])
const hasMessages = computed(() => messages.value.length > 0)
const currentModel = computed(() => state.session?.model || state.selectedModel || '')
const contextWindow = computed(() => resolveContextWindow(currentModel.value))
const reserveTokens = computed(() => Math.min(contextWindow.value, resolveReserveOutputTokens(currentModel.value)))

const rawCategories = computed<Record<ContextCategoryId, number>>(() => {
  const breakdown = state.contextBreakdown
  const breakdownTotal = breakdown.systemTokens + breakdown.toolsTokens + breakdown.mcpTokens
  const system = breakdownTotal > 0 ? breakdown.systemTokens : state.contextOverheadTokens
  const tools = breakdownTotal > 0 ? breakdown.toolsTokens : 0
  const mcp = breakdownTotal > 0 ? breakdown.mcpTokens : 0
  const conversation =
    estimateMessagesTokens(messages.value) + estimateDraftTokens(props.draftText ?? '', state.attachments)
  return { system, tools, mcp, conversation }
})

const categories = computed(() => {
  const calibration = state.tokenCalibration || 1
  const raw = rawCategories.value
  return (Object.keys(CONTEXT_USAGE_META) as ContextCategoryId[])
    .map((id) => ({
      ...CONTEXT_USAGE_META[id],
      tokens: Math.max(0, Math.round(raw[id] * calibration)),
    }))
    .filter((category) => category.tokens > 0)
})

const usedTokens = computed(() => categories.value.reduce((sum, category) => sum + category.tokens, 0))
const percentFull = computed(() => {
  if (!contextWindow.value || contextWindow.value <= 0) return 0
  return Math.min(100, Math.round((usedTokens.value / contextWindow.value) * 100))
})

const ringColor = computed(() => {
  if (percentFull.value >= 95) return 'var(--bad)'
  if (percentFull.value >= 80) return 'var(--warn)'
  return 'currentColor'
})

const dashOffset = computed(
  () => circumference - (Math.min(100, Math.max(0, percentFull.value)) / 100) * circumference,
)

const usedBarWidth = computed(() => {
  if (!contextWindow.value || contextWindow.value <= 0) return 0
  return Math.min(100, (usedTokens.value / contextWindow.value) * 100)
})

const reserveBarWidth = computed(() => {
  if (!contextWindow.value || contextWindow.value <= 0) return 0
  return Math.min(100, (reserveTokens.value / contextWindow.value) * 100)
})

function updatePosition() {
  const trigger = triggerRef.value
  if (!trigger) return
  const rect = trigger.getBoundingClientRect()
  const gap = 8
  const pad = 8
  const above = rect.top - gap - pad
  const below = window.innerHeight - rect.bottom - gap - pad
  const placeAbove = above >= 180 || above >= below
  const maxHeight = Math.max(80, Math.floor(placeAbove ? above : below))
  const style: Record<string, string> = {
    left: '5%',
    right: '5%',
    width: '90%',
    maxHeight: `${maxHeight}px`,
  }
  if (placeAbove) {
    style.bottom = `${Math.round(window.innerHeight - rect.top + gap)}px`
  } else {
    style.top = `${Math.round(rect.bottom + gap)}px`
  }
  popoverStyle.value = style
}

function close() {
  open.value = false
}

function toggle() {
  if (!hasMessages.value) return
  open.value = !open.value
  if (open.value) nextTick(updatePosition)
}

function onWindowResize() {
  if (open.value) updatePosition()
}

useDismissOnOutside({
  isOpen: () => open.value,
  roots: () => [triggerRef.value, popoverRef.value],
  onDismiss: close,
})

watch(hasMessages, (value) => {
  if (!value) close()
})

watch(
  () => state.session?.id,
  () => {
    close()
  },
)

watch(open, (value) => {
  if (value) nextTick(updatePosition)
})

onMounted(() => {
  window.addEventListener('resize', onWindowResize)
})

onBeforeUnmount(() => {
  window.removeEventListener('resize', onWindowResize)
})

defineExpose({ close })
</script>

<template>
  <button
    v-if="hasMessages"
    ref="triggerRef"
    class="context-trigger"
    type="button"
    title="Использование в контексте"
    aria-label="Использование в контексте"
    :aria-expanded="open"
    @click.stop="toggle"
  >
    <svg :width="ringSize" :height="ringSize" :viewBox="`0 0 ${ringSize} ${ringSize}`" class="context-trigger-ring">
      <circle
        :cx="ringSize / 2"
        :cy="ringSize / 2"
        :r="radius"
        fill="none"
        stroke="currentColor"
        :stroke-width="stroke"
        opacity="0.25"
      />
      <circle
        :cx="ringSize / 2"
        :cy="ringSize / 2"
        :r="radius"
        fill="none"
        :stroke="ringColor"
        :stroke-width="stroke"
        stroke-linecap="round"
        :stroke-dasharray="circumference"
        :stroke-dashoffset="dashOffset"
        :transform="`rotate(-90 ${ringSize / 2} ${ringSize / 2})`"
      />
    </svg>
  </button>

  <Teleport to="body">
    <div
      v-if="open && hasMessages"
      ref="popoverRef"
      class="context-usage-popover"
      :style="popoverStyle"
      @click.stop
    >
      <div class="context-usage-title">Использование в контексте</div>
      <div class="context-usage-summary">
        <span>{{ percentFull }}% заполнено</span>
        <span>~{{ formatTokenCount(usedTokens) }} / {{ formatTokenCount(contextWindow) }} токенов</span>
      </div>

      <div class="context-usage-bar">
        <div class="context-usage-used" :style="{ width: `${usedBarWidth}%` }">
          <div
            v-for="category in categories"
            :key="category.id"
            :style="{
              width: `${usedTokens > 0 ? (category.tokens / usedTokens) * 100 : 0}%`,
              backgroundColor: category.color,
            }"
            :title="`${category.label}: ${formatTokenCount(category.tokens)}`"
          />
        </div>
        <div
          v-if="reserveTokens > 0"
          class="context-usage-reserve"
          :style="{ width: `${reserveBarWidth}%`, backgroundColor: RESERVE_COLOR }"
          :title="`Резерв для ответа модели: ${formatTokenCount(reserveTokens)}`"
        />
      </div>

      <div class="context-usage-legend">
        <div v-for="category in categories" :key="category.id" class="context-usage-row">
          <div class="context-usage-row-main">
            <span class="context-usage-swatch" :style="{ backgroundColor: category.color }" />
            <span class="context-usage-label">{{ category.label }}</span>
          </div>
          <span class="context-usage-value">{{ formatTokenCount(category.tokens) }}</span>
        </div>
        <div class="context-usage-row context-usage-reserve-row">
          <div class="context-usage-row-main">
            <span class="context-usage-swatch" :style="{ backgroundColor: RESERVE_COLOR }" />
            <span class="context-usage-label">Резерв для ответа модели</span>
          </div>
          <span class="context-usage-value">{{ formatTokenCount(reserveTokens) }}</span>
        </div>
      </div>
    </div>
  </Teleport>
</template>
