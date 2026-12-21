<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import {
  state,
  editMessage,
  sendUserMessage,
  setMessageUseful,
  prepareRestore,
  streamingAssistantMessage,
} from '../stores/chat'
import type { ChatMessage } from '../stores/chat'
import MarkdownView from './MarkdownView.vue'
import ToolCallCard from './ToolCallCard.vue'
import ReviewFindings from './ReviewFindings.vue'
import { copyText } from '../utils/clipboard'

const props = defineProps<{ message: ChatMessage }>()

const isUser = computed(() => props.message.role === 'user')
const isAssistant = computed(() => props.message.role === 'assistant')
const isSummary = computed(() => props.message.role === 'context_summary')
const isRestoreNote = computed(() => props.message.role === 'restore_note')

const hasContent = computed(() => (props.message.content ?? '').trim().length > 0)
const attachments = computed(() => props.message.attachments ?? [])
const contextPreview = computed(() => (props.message.contextText ?? '').slice(0, 4000))

const isPause = computed(() => !!props.message.pauseReason)
const canContinue = computed(() => !!props.message.pauseReason)

const isStreaming = computed(() => {
  if (!isAssistant.value) return false
  return streamingAssistantMessage()?.id === props.message.id
})

const hasReasoning = computed(() => (props.message.reasoning ?? '').trim().length > 0)
const reasoningOpen = ref(false)
const summaryOpen = ref(false)

const reasoningDone = computed(() => hasContent.value || props.message.toolCalls.length > 0)

const fallbackNote = computed(() => {
  const failed = props.message.fallbackFromModel
  if (!failed) return ''
  const resolved = props.message.autoResolvedModel || state.session?.model || state.selectedModel || ''
  return resolved
    ? `${failed} недоступна → ответ от ${resolved}`
    : `${failed} недоступна → ответ от другой модели`
})

// Единый инлайн-индикатор ожидания: показываем блок «Думаю» сразу после старта
// сообщения (даже если reasoning ещё пуст) и до появления контента или инструментов.
const showReasoningBlock = computed(
  () => hasReasoning.value || (isStreaming.value && !hasContent.value && props.message.toolCalls.length === 0),
)

const latestAssistantId = computed(() => {
  const messages = state.session?.messages ?? []
  for (let i = messages.length - 1; i >= 0; i--) {
    if (messages[i].role === 'assistant' && !messages[i].isError && !messages[i].pauseReason) return messages[i].id
  }
  return ''
})

// Live tokens/s while streaming
const now = ref(Date.now())
let liveTimer: number | undefined
watch(
  isStreaming,
  (streaming) => {
    if (streaming) {
      now.value = Date.now()
      liveTimer = window.setInterval(() => {
        now.value = Date.now()
      }, 500)
    } else if (liveTimer) {
      window.clearInterval(liveTimer)
      liveTimer = undefined
    }
  },
  { immediate: true },
)
onBeforeUnmount(() => {
  if (liveTimer) window.clearInterval(liveTimer)
  if (copyTimer) window.clearTimeout(copyTimer)
})

const liveTokensPerSecond = computed(() => {
  if (!isStreaming.value) return null
  const start = state.streamStartTimes[props.message.id] ?? props.message.createdAt
  const elapsed = Math.max(0.3, (now.value - start) / 1000)
  const chars = (props.message.content?.length ?? 0) + (props.message.reasoning?.length ?? 0)
  if (chars < 8) return null
  return Math.round((chars / 4 / elapsed) * 10) / 10
})

// Relative time, ticking every 30s
const timeNow = ref(Date.now())
const timeTimer = window.setInterval(() => {
  timeNow.value = Date.now()
}, 30_000)
onBeforeUnmount(() => window.clearInterval(timeTimer))

const relativeTime = computed(() => {
  if (!isAssistant.value || props.message.id !== latestAssistantId.value) return ''
  const then = props.message.createdAt
  if (!then) return ''
  const minutes = Math.max(0, Math.round((timeNow.value - then) / 60_000))
  if (minutes < 1) return 'Только что'
  if (minutes < 60) return `${minutes} мин назад`
  const hours = Math.round(minutes / 60)
  if (hours < 24) return `${hours} ч назад`
  return `${Math.round(hours / 24)} дн назад`
})

const copied = ref(false)
let copyTimer: number | undefined
function onCopy() {
  void copyText(props.message.content ?? '').then((ok) => {
    if (!ok) return
    copied.value = true
    if (copyTimer) window.clearTimeout(copyTimer)
    copyTimer = window.setTimeout(() => {
      copied.value = false
    }, 1200)
  })
}

function toggleUseful() {
  setMessageUseful(props.message.id, !(props.message.useful ?? false))
}

const usageLabel = computed(() => {
  const parts: string[] = []
  if (props.message.promptTokens != null) parts.push(`Запрос: ${props.message.promptTokens}`)
  if (props.message.completionTokens != null) parts.push(`Ответ: ${props.message.completionTokens}`)
  const tps = props.message.tokensPerSecond ?? liveTokensPerSecond.value
  if (tps != null) parts.push(`${tps} ток/с`)
  return parts.join(' · ')
})

// User edit / restore
const editing = ref(false)
const editText = ref('')
const editArea = ref<HTMLTextAreaElement | null>(null)

function startEdit() {
  editText.value = props.message.content
  editing.value = true
  nextTick(() => {
    const el = editArea.value
    if (!el) return
    el.focus()
    el.setSelectionRange(el.value.length, el.value.length)
  })
}

function cancelEdit() {
  editing.value = false
}

function saveEdit() {
  const value = editText.value.trim()
  if (!value) return
  editing.value = false
  editMessage(props.message.id, value)
}

function onEditKeydown(event: KeyboardEvent) {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault()
    saveEdit()
  } else if (event.key === 'Escape') {
    cancelEdit()
  }
}

const canRestore = computed(() => {
  if (isUser.value && props.message.checkpointId && state.restorable.includes(props.message.checkpointId)) {
    return !state.running
  }
  return false
})

function onRestore() {
  prepareRestore(props.message.id)
}

function onContinue() {
  sendUserMessage('Продолжи с того же места.')
}

function attachmentIcon(kind: string): string {
  if (kind === 'image') return 'IMG'
  if (kind === 'folder') return 'DIR'
  if (kind === 'selection') return 'SEL'
  if (kind === 'snippet') return 'TXT'
  return 'FILE'
}
</script>

<template>
  <div v-if="isUser" class="message user-message" :data-message-id="message.id">
    <div class="message-hover-actions" v-if="!editing">
      <button
        v-if="canRestore"
        class="msg-action-btn"
        type="button"
        title="Восстановить файлы к состоянию до этого сообщения и всех ходов после него"
        @click="onRestore"
      >
        <svg viewBox="0 0 16 16" width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round">
          <path d="M3 8a5 5 0 1 0 1.5-3.6" />
          <path d="M3 3.5v2.8h2.8" />
        </svg>
      </button>
      <button class="msg-action-btn" type="button" title="Редактировать сообщение" @click="startEdit">
        <svg viewBox="0 0 16 16" width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round">
          <path d="M11.3 2.7a1.5 1.5 0 0 1 2.1 2.1L5.6 12.6 2.5 13.5l.9-3.1 7.9-7.7Z" />
        </svg>
      </button>
    </div>
    <div v-if="editing" class="user-edit">
      <textarea
        ref="editArea"
        v-model="editText"
        class="user-edit-input"
        rows="3"
        placeholder="Редактировать сообщение..."
        @keydown="onEditKeydown"
      ></textarea>
      <div class="user-edit-actions">
        <button class="btn btn-primary btn-small" type="button" :disabled="!editText.trim()" @click="saveEdit">Сохранить</button>
        <button class="btn btn-small" type="button" @click="cancelEdit">Отмена</button>
      </div>
    </div>
    <div v-else class="user-bubble">
      <div v-if="attachments.length" class="user-attachments">
        <template v-for="attachment in attachments" :key="attachment.id">
          <img
            v-if="attachment.kind === 'image' && attachment.dataUrl"
            :src="attachment.dataUrl"
            class="user-attachment-img"
            :alt="attachment.label"
          />
          <span v-else class="user-attachment-chip" :title="attachment.path || attachment.label">
            <span class="attachment-kind">{{ attachmentIcon(attachment.kind) }}</span>
            {{ attachment.label }}
          </span>
        </template>
      </div>
      <div v-else-if="message.contextLabel" class="user-context">
        <details>
          <summary>Контекст: {{ message.contextLabel }}</summary>
          <pre>{{ contextPreview }}</pre>
        </details>
      </div>
      <div class="user-text">{{ message.content }}</div>
    </div>
  </div>

  <div v-else-if="isSummary" class="message assistant-message" :data-message-id="message.id">
    <div class="summary-card">
      <button type="button" class="summary-head" @click="summaryOpen = !summaryOpen">
        <span class="summary-chevron">{{ summaryOpen ? '▾' : '▸' }}</span>
        <span>Сводка контекста</span>
      </button>
      <div v-if="summaryOpen" class="summary-body">
        <MarkdownView :content="message.content" :allow-apply="false" />
      </div>
    </div>
  </div>

  <div v-else-if="isRestoreNote" class="restore-note" :data-message-id="message.id">{{ message.content }}</div>

  <div v-else class="message assistant-message" :class="{ 'assistant-error': message.isError }" :data-message-id="message.id">
    <div v-if="fallbackNote" class="auto-resolved-note">{{ fallbackNote }}</div>
    <div v-else-if="message.autoResolvedModel" class="auto-resolved-note">Auto → {{ message.autoResolvedModel }}</div>

    <div v-if="showReasoningBlock" class="reasoning-block">
      <button type="button" class="reasoning-toggle" @click="reasoningOpen = !reasoningOpen">
        <span v-if="isStreaming && !reasoningDone" class="spinner small"></span>
        <span>{{ isStreaming && !reasoningDone ? 'Думаю' : 'Коротко подумал' }}</span>
        <span v-if="reasoningDone" class="reasoning-chevron" :class="{ open: reasoningOpen }">›</span>
      </button>
      <span v-if="liveTokensPerSecond != null" class="reasoning-speed">{{ liveTokensPerSecond }} ток/с</span>
    </div>
    <div v-if="hasReasoning && reasoningOpen" class="reasoning-content">
      <MarkdownView :content="message.reasoning ?? ''" :allow-apply="false" :streaming="isStreaming && !reasoningDone" />
    </div>

    <div v-if="message.pauseReason" class="pause-block">
      <div class="pause-text">{{ message.content }}</div>
      <button v-if="canContinue" class="btn btn-primary btn-small" type="button" @click="onContinue">Продолжить</button>
    </div>

    <div v-if="message.toolCalls.length" class="tool-list">
      <ToolCallCard v-for="call in message.toolCalls" :key="call.id" :call="call" />
    </div>
    <MarkdownView v-if="hasContent && !isPause" :content="message.content" :allow-apply="true" :streaming="isStreaming" />
    <ReviewFindings
      v-if="!isStreaming && message.reviewComments?.length"
      :message-id="message.id"
      :comments="message.reviewComments"
    />
    <div v-if="isAssistant && hasContent && !isPause && !message.isError" class="assistant-footer">
      <button type="button" class="msg-foot-btn" :title="copied ? 'Скопировано' : 'Копировать'" @click="onCopy">
        <svg v-if="copied" viewBox="0 0 16 16" width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
          <path d="M3 8.5 6.5 12 13 4.5" />
        </svg>
        <svg v-else viewBox="0 0 16 16" width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round">
          <rect x="5.5" y="5.5" width="8" height="8" rx="1.5" />
          <path d="M3 10.5V3.8A1.3 1.3 0 0 1 4.3 2.5h6.2" />
        </svg>
      </button>
      <button
        type="button"
        class="msg-foot-btn"
        :class="{ active: message.useful }"
        title="Полезно"
        @click="toggleUseful"
      >
        <svg viewBox="0 0 16 16" width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round">
          <path d="M5.5 7.2 8 2.5c.8 0 1.4.6 1.3 1.4l-.3 2h3a1.2 1.2 0 0 1 1.2 1.4l-.7 4.3A1.5 1.5 0 0 1 11 12.7H5.5" />
          <path d="M5.5 7v5.7H3.2V7h2.3Z" />
        </svg>
      </button>
      <span v-if="usageLabel" class="assistant-usage">{{ usageLabel }}</span>
      <span v-if="relativeTime" class="assistant-time">{{ relativeTime }}</span>
    </div>
  </div>
</template>
