<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { state, notifyReady, dismissError, attachInline, streamingAssistantMessage } from './stores/chat'
import MessageBubble from './components/MessageBubble.vue'
import ChatInput from './components/ChatInput.vue'
import ApprovalPanel from './components/ApprovalPanel.vue'
import ChatTabs from './components/ChatTabs.vue'
import PinnedPlanCard from './components/PinnedPlanCard.vue'
import RestoreDialog from './components/RestoreDialog.vue'
import { attachDroppedFiles } from './utils/attachments'

const messagesEl = ref<HTMLElement | null>(null)
const autoScroll = ref(true)
const showScrollButton = ref(false)
const PAGE_SIZE = 80
const VIRTUALIZE_THRESHOLD = 80
const VIRTUAL_OVERSCAN = 6
const ESTIMATED_HEIGHT = 140
const visibleCount = ref(PAGE_SIZE)
const dragActive = ref(false)
let resizeObserver: ResizeObserver | undefined
let itemResizeObserver: ResizeObserver | undefined

const heights = reactive(new Map<string, number>())
const scrollTop = ref(0)
const viewportHeight = ref(0)

const messages = computed(() => state.session?.messages ?? [])
const hasMessageContent = computed(() => messages.value.length > 0)
const ideBannerMessage = computed(() => {
  const message = state.mcp.ideMessage.trim()
  return message || 'MCP Server JetBrains не подключён.'
})
const showIdeBanner = computed(() => {
  if (state.mcp.ideConnected) return false
  const message = state.mcp.ideMessage.trim()
  return !message.startsWith('Проверка подключения') && !message.startsWith('Подключение к')
})
const visibleMessages = computed(() => messages.value.slice(-visibleCount.value))

// Нижняя строка статуса не дублирует инлайн-блок «Думаю» / стрим ответа в сообщении.
// Остаётся для подготовки прогона, выбора модели и выполнения инструментов.
const showWorkingLine = computed(() => {
  if (!state.running) return false
  const streaming = streamingAssistantMessage()
  if (!streaming) return true
  if (streaming.toolCalls.length > 0) return true
  const status = state.status.status
  return status !== 'thinking' && status !== 'streaming'
})
const hiddenCount = computed(() => Math.max(0, messages.value.length - visibleMessages.value.length))

const virtualized = computed(() => visibleMessages.value.length > VIRTUALIZE_THRESHOLD)

const virtualLayout = computed(() => {
  const list = visibleMessages.value
  const offsets = new Array<number>(list.length + 1)
  offsets[0] = 0
  for (let i = 0; i < list.length; i++) {
    const height = heights.get(list[i].id) ?? ESTIMATED_HEIGHT
    offsets[i + 1] = offsets[i] + height
  }
  return { offsets, total: offsets[list.length] }
})

const windowRange = computed(() => {
  const list = visibleMessages.value
  if (!virtualized.value) return { start: 0, end: list.length }
  const { offsets } = virtualLayout.value
  const top = scrollTop.value
  const bottom = top + Math.max(viewportHeight.value, 200)
  let start = 0
  while (start < list.length - 1 && offsets[start + 1] < top - 400) start++
  let end = start
  while (end < list.length && offsets[end] < bottom + 400) end++
  start = Math.max(0, start - VIRTUAL_OVERSCAN)
  end = Math.min(list.length, Math.max(end + VIRTUAL_OVERSCAN, start + 1))
  return { start, end }
})

const renderedMessages = computed(() => visibleMessages.value.slice(windowRange.value.start, windowRange.value.end))
const topSpacerHeight = computed(() => (virtualized.value ? virtualLayout.value.offsets[windowRange.value.start] : 0))
const bottomSpacerHeight = computed(() => {
  if (!virtualized.value) return 0
  return Math.max(0, virtualLayout.value.total - virtualLayout.value.offsets[windowRange.value.end])
})

function syncMeasuredHeights() {
  const root = messagesEl.value
  if (!root) return
  const nodes = root.querySelectorAll<HTMLElement>('[data-message-id]')
  nodes.forEach((node) => {
    const id = node.dataset.messageId
    if (!id) return
    const height = Math.ceil(node.getBoundingClientRect().height)
    if (height > 0 && heights.get(id) !== height) heights.set(id, height)
    itemResizeObserver?.observe(node)
  })
}

function showEarlier() {
  visibleCount.value += PAGE_SIZE
}

function measureScroll(): boolean {
  const el = messagesEl.value
  if (!el) {
    showScrollButton.value = false
    return true
  }
  const distance = el.scrollHeight - el.clientHeight - el.scrollTop
  const atBottom = distance < 4
  showScrollButton.value = !atBottom && el.scrollHeight > el.clientHeight + 4
  return atBottom
}

function onScroll() {
  const el = messagesEl.value
  if (el) {
    scrollTop.value = el.scrollTop
    viewportHeight.value = el.clientHeight
  }
  autoScroll.value = measureScroll()
}

function scrollToBottom() {
  const el = messagesEl.value
  if (!el) return
  el.scrollTop = el.scrollHeight
  scrollTop.value = el.scrollTop
}

function jumpToBottom() {
  autoScroll.value = true
  scrollToBottom()
  requestAnimationFrame(() => {
    scrollToBottom()
    measureScroll()
  })
}

watch(
  () => state.scrollTick,
  async () => {
    await nextTick()
    if (autoScroll.value) scrollToBottom()
    measureScroll()
    syncMeasuredHeights()
  },
)

watch(
  () => visibleMessages.value.length,
  async () => {
    await nextTick()
    if (autoScroll.value) scrollToBottom()
    measureScroll()
    syncMeasuredHeights()
  },
)

watch(renderedMessages, () => {
  void nextTick(() => syncMeasuredHeights())
})

watch(
  () => state.session?.id,
  async () => {
    visibleCount.value = PAGE_SIZE
    autoScroll.value = true
    heights.clear()
    scrollTop.value = 0
    await nextTick()
    scrollToBottom()
    measureScroll()
    syncMeasuredHeights()
  },
)

function hasFiles(event: DragEvent): boolean {
  const types = event.dataTransfer?.types
  if (!types) return false
  return Array.from(types).includes('Files') || Array.from(types).includes('text/plain')
}

function onDragEnter(event: DragEvent) {
  if (!hasFiles(event)) return
  event.preventDefault()
  dragActive.value = true
}

function onDragOver(event: DragEvent) {
  if (!hasFiles(event)) return
  event.preventDefault()
  if (event.dataTransfer) event.dataTransfer.dropEffect = 'copy'
}

function onDragLeave(event: DragEvent) {
  const related = event.relatedTarget as Node | null
  const root = event.currentTarget as HTMLElement | null
  if (root && related && root.contains(related)) return
  dragActive.value = false
}

async function onDrop(event: DragEvent) {
  if (!hasFiles(event)) return
  event.preventDefault()
  dragActive.value = false
  const dt = event.dataTransfer
  if (!dt) return
  const files = Array.from(dt.files ?? [])
  if (files.length) {
    await attachDroppedFiles(files)
    return
  }
  const text = dt.getData('text/plain')
  if (text && text.trim()) {
    attachInline('snippet', 'Фрагмент текста', text.trim(), null, 'text/plain')
  }
}

onMounted(() => {
  notifyReady()
  scrollToBottom()
  measureScroll()
  syncMeasuredHeights()
  if (typeof ResizeObserver !== 'undefined') {
    itemResizeObserver = new ResizeObserver((entries) => {
      let changed = false
      for (const entry of entries) {
        const node = entry.target as HTMLElement
        const id = node.dataset?.messageId
        if (!id) continue
        const height = Math.ceil(entry.contentRect.height)
        if (height > 0 && heights.get(id) !== height) {
          heights.set(id, height)
          changed = true
        }
      }
      if (changed && autoScroll.value) {
        requestAnimationFrame(() => scrollToBottom())
      }
    })
  }
  const el = messagesEl.value
  if (el && typeof ResizeObserver !== 'undefined') {
    resizeObserver = new ResizeObserver(() => {
      const root = messagesEl.value
      if (root) {
        viewportHeight.value = root.clientHeight
        scrollTop.value = root.scrollTop
      }
      if (autoScroll.value) scrollToBottom()
      measureScroll()
    })
    resizeObserver.observe(el)
  }
})

onBeforeUnmount(() => {
  resizeObserver?.disconnect()
  resizeObserver = undefined
  itemResizeObserver?.disconnect()
  itemResizeObserver = undefined
})
</script>

<template>
  <div
    class="app"
    @dragenter="onDragEnter"
    @dragover="onDragOver"
    @dragleave="onDragLeave"
    @drop="onDrop"
  >
    <div class="main-col">
      <ChatTabs />

      <div v-if="!state.configured" class="banner banner-warn">
        Провайдер не настроен. Откройте Settings | Tools | AI Chat, добавьте провайдера и укажите API-ключ или Base URL.
      </div>
      <div v-if="showIdeBanner" class="banner banner-warn">
        Инструменты IDE недоступны: {{ ideBannerMessage }}
      </div>
      <div v-if="state.error" class="banner banner-error">
        <span class="banner-text">{{ state.error }}</span>
        <button class="banner-close" type="button" @click="dismissError">×</button>
      </div>

      <div class="messages-wrap">
        <main ref="messagesEl" class="messages" @scroll="onScroll">
          <div v-if="!state.ready" class="loading">Загрузка...</div>
          <div v-else-if="!hasMessageContent" class="empty-state">
            <div class="empty-logo">AI</div>
            <div class="empty-title">AI Chat</div>
            <div class="empty-subtitle">Агент для вашего проекта с несколькими LLM-провайдерами</div>
            <div class="empty-hints">
              <div class="empty-hint"><b>Agent</b> - читает и меняет файлы, запускает команды с вашим подтверждением</div>
              <div class="empty-hint"><b>Plan</b> - только читает проект и предлагает план действий</div>
              <div class="empty-hint"><b>Chat</b> - отвечает без использования инструментов</div>
            </div>
            <div class="empty-note">Инструменты IDE работают через Settings | Tools | MCP Server.</div>
          </div>
          <template v-else>
            <button v-if="hiddenCount > 0" class="show-earlier-btn" type="button" @click="showEarlier">
              Показать раньше ({{ hiddenCount }})
            </button>
            <div
              v-if="topSpacerHeight > 0"
              class="virtual-spacer"
              :style="{ height: topSpacerHeight + 'px' }"
              aria-hidden="true"
            ></div>
            <MessageBubble v-for="message in renderedMessages" :key="message.id" :message="message" />
            <div
              v-if="bottomSpacerHeight > 0"
              class="virtual-spacer"
              :style="{ height: bottomSpacerHeight + 'px' }"
              aria-hidden="true"
            ></div>
            <div v-if="showWorkingLine" class="working-line">
              <span class="spinner"></span>
              <span>{{ state.status.message || 'Работаю...' }}</span>
            </div>
          </template>
        </main>
        <button
          v-show="showScrollButton"
          class="scroll-bottom-btn"
          type="button"
          title="В самый низ"
          aria-label="Прокрутить чат в самый низ"
          @click="jumpToBottom"
        >
          <svg viewBox="0 0 16 16" width="16" height="16" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
            <path d="M4 6.5 8 10.5 12 6.5" />
          </svg>
        </button>
      </div>

      <ApprovalPanel />
      <PinnedPlanCard />
      <ChatInput />
    </div>

    <div v-if="dragActive" class="drop-overlay">
      <div class="drop-overlay-inner">Отпустите файлы, чтобы прикрепить к сообщению</div>
    </div>

    <RestoreDialog />
  </div>
</template>
