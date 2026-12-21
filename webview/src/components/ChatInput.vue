<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  state,
  AUTO_MODEL,
  sendUserMessage,
  stopGeneration,
  attachCurrentContext,
  attachPath,
  pickFiles,
  searchFiles,
  setMode,
  setModel,
  resolveModelEffort,
  setModelEffort,
  isVisionModel,
  currentProvider,
  currentModelKey,
  type ModelEntry,
} from '../stores/chat'
import AttachmentChips from './AttachmentChips.vue'
import QueuedMessagesPanel from './QueuedMessagesPanel.vue'
import ChangedFilesBar from './ChangedFilesBar.vue'
import ContextUsageIndicator from './ContextUsageIndicator.vue'
import { attachImageFile } from '../utils/attachments'
import { useDismissOnOutside } from '../utils/overlays'

const text = ref('')
const textarea = ref<HTMLTextAreaElement | null>(null)

const modes = [
  { id: 'AGENT', label: 'Agent', hint: 'Работа с файлами, терминалом и поиском' },
  { id: 'PLAN', label: 'Plan', hint: 'Только чтение проекта и план действий' },
  { id: 'CHAT', label: 'Chat', hint: 'Ответы без использования инструментов' },
]

const currentMode = computed(() => state.session?.mode ?? 'AGENT')
const currentModeMeta = computed(() => modes.find((mode) => mode.id === currentMode.value) ?? modes[0])
const currentModel = computed(() => state.session?.model || state.selectedModel)
const currentModelLabel = computed(() => {
  if (currentModel.value === AUTO_MODEL) return 'Auto'
  if (!currentModel.value) return 'Модель не выбрана'
  const entry = state.models.find(
    (item) => item.provider === currentProvider() && item.model === currentModel.value,
  )
  return entry?.label || currentModel.value
})
const supportsVision = computed(() => isVisionModel(currentModel.value))

const modeMenuOpen = ref(false)
const modeRoot = ref<HTMLElement | null>(null)
const modeTrigger = ref<HTMLButtonElement | null>(null)

const modelMenuOpen = ref(false)
const modelPane = ref<'effort' | 'model' | null>(null)
const modelRoot = ref<HTMLElement | null>(null)
const modelTrigger = ref<HTMLButtonElement | null>(null)
const modelMenuRef = ref<HTMLElement | null>(null)
const modelSideBySide = ref(false)
const modelMenuStyle = ref<Record<string, string>>({})

const attachMenuOpen = ref(false)
const attachRoot = ref<HTMLElement | null>(null)

const currentCaps = computed(() =>
  currentModel.value === AUTO_MODEL ? null : state.reasoningCapabilities[currentModelKey()] ?? null,
)
const hasModelNuance = computed(() => {
  const caps = currentCaps.value
  return !!caps && (caps.canTurnOff || caps.efforts.length > 0)
})

type MenuModelOption = ModelEntry & { isAuto: boolean }

const availableModels = computed<MenuModelOption[]>(() => {
  const provider = currentProvider()
  const list: MenuModelOption[] = [
    {
      provider,
      providerTitle: '',
      model: AUTO_MODEL,
      label: 'Auto',
      key: 'auto',
      isAuto: true,
    },
  ]
  const seen = new Set<string>()
  for (const entry of state.models) {
    const key = `${entry.provider}/${entry.model}`
    if (entry.model === AUTO_MODEL || seen.has(key)) continue
    seen.add(key)
    list.push({ ...entry, isAuto: false })
  }
  const current = currentModel.value
  if (current && current !== AUTO_MODEL && !list.some((o) => o.model === current && o.provider === provider)) {
    list.push({
      provider,
      providerTitle: provider,
      model: current,
      label: current,
      key: `${provider}/${current}`,
      isAuto: false,
    })
  }
  return list
})

function modelOptionName(option: ModelEntry): string {
  return option.model === AUTO_MODEL ? 'Auto' : option.label || option.model
}

function isSelectedModelOption(option: MenuModelOption): boolean {
  if (option.isAuto || option.model === AUTO_MODEL) return currentModel.value === AUTO_MODEL
  return option.model === currentModel.value && option.provider === currentProvider()
}

const effortLabels: Record<string, string> = {
  low: 'Низкий',
  medium: 'Средний',
  high: 'Высокий',
  max: 'Макс.',
}

function effortLabelOf(value: string): string {
  return effortLabels[value.toLowerCase()] ?? value.charAt(0).toUpperCase() + value.slice(1)
}

const resolvedModelEffort = computed(() => resolveModelEffort(currentModel.value))

const modelEffortSegments = computed(() => {
  const caps = currentCaps.value
  if (!caps) return []
  const current = resolvedModelEffort.value
  const items: { key: string; label: string; active: boolean }[] = []
  if (caps.canTurnOff) {
    items.push({ key: 'off', label: 'Выкл', active: current === 'off' })
  }
  caps.efforts.forEach((effort) => {
    items.push({ key: effort, label: effortLabelOf(effort), active: current === effort })
  })
  return items
})

const activeModelEffortLabel = computed(
  () => modelEffortSegments.value.find((segment) => segment.active)?.label ?? '',
)

function closeModelMenu() {
  modelMenuOpen.value = false
  modelPane.value = null
}

function updateModelMenuPosition() {
  const anchor = modelTrigger.value
  if (!anchor || !modelMenuOpen.value) return
  const rect = anchor.getBoundingClientRect()
  const gap = 6
  const pad = 8
  const below = window.innerHeight - rect.bottom - gap - pad
  const above = rect.top - gap - pad
  const needed = 170
  let placeTop: boolean
  if (above >= needed && above >= below) {
    placeTop = true
  } else if (below >= needed) {
    placeTop = false
  } else {
    placeTop = above >= below
  }
  const available = placeTop ? above : below
  const maxHeight = Math.max(120, Math.min(360, Math.floor(available)))
  const menu = modelMenuRef.value
  const width = menu?.offsetWidth || (modelSideBySide.value ? 380 : 240)
  const maxLeft = Math.max(pad, window.innerWidth - width - pad)
  const left = Math.max(pad, Math.min(rect.left, maxLeft))
  const style: Record<string, string> = {
    left: `${left}px`,
    maxHeight: `${maxHeight}px`,
    '--model-menu-max-height': `${maxHeight}px`,
  }
  if (placeTop) {
    style.bottom = `${window.innerHeight - rect.top + gap}px`
  } else {
    style.top = `${rect.bottom + gap}px`
  }
  modelMenuStyle.value = style
}

function toggleModelMenu() {
  if (modelMenuOpen.value) {
    closeModelMenu()
    return
  }
  modeMenuOpen.value = false
  attachMenuOpen.value = false
  modelSideBySide.value = window.innerWidth >= 520
  modelPane.value = hasModelNuance.value ? null : 'model'
  modelMenuOpen.value = true
  nextTick(updateModelMenuPosition)
}

function toggleModelPane(pane: 'effort' | 'model') {
  modelPane.value = modelPane.value === pane ? null : pane
  nextTick(updateModelMenuPosition)
}

function backToModelMain() {
  modelPane.value = null
  nextTick(updateModelMenuPosition)
}

function chooseModelEffort(effort: string) {
  if (!currentModel.value) return
  setModelEffort(currentModel.value, effort, currentProvider())
}

function chooseModelOption(option: MenuModelOption) {
  if (!option.model) return
  if (!isSelectedModelOption(option)) {
    setModel(option.model, option.provider)
  }
  closeModelMenu()
}

function toggleAttachMenu() {
  attachMenuOpen.value = !attachMenuOpen.value
  if (attachMenuOpen.value) {
    modelMenuOpen.value = false
    modeMenuOpen.value = false
  }
}

function attachActiveContext() {
  attachMenuOpen.value = false
  attachCurrentContext()
}

function chooseFiles() {
  attachMenuOpen.value = false
  pickFiles()
}

function toggleModeMenu() {
  modeMenuOpen.value = !modeMenuOpen.value
  if (modeMenuOpen.value) closeModelMenu()
}

function chooseMode(id: string) {
  modeMenuOpen.value = false
  if (id !== currentMode.value) setMode(id)
}

// region @-mentions

const mentionOptions = ref<string[]>([])
const mention = ref({ open: false, query: '', start: 0, end: 0, active: 0 })
const mentionMenu = ref<HTMLElement | null>(null)
let mentionRequestId = ''
let mentionTimer: number | undefined

type HighlightPart = { text: string; match: boolean }
type MentionItem = {
  path: string
  name: string
  dir: string
  nameParts: HighlightPart[]
  dirParts: HighlightPart[]
}

function highlightParts(text: string, query: string): HighlightPart[] {
  if (!text) return []
  const q = query.toLowerCase()
  if (!q) return [{ text, match: false }]
  const lower = text.toLowerCase()
  const needle = q

  const index = lower.indexOf(needle)
  if (index !== -1) {
    const parts: HighlightPart[] = []
    let cursor = 0
    let pos = index
    while (pos !== -1) {
      if (pos > cursor) parts.push({ text: text.slice(cursor, pos), match: false })
      parts.push({ text: text.slice(pos, pos + needle.length), match: true })
      cursor = pos + needle.length
      pos = lower.indexOf(needle, cursor)
    }
    if (cursor < text.length) parts.push({ text: text.slice(cursor), match: false })
    return parts
  }

  // Backend also matches subsequences (FileMentionRanker.isSubsequence) - highlight greedily.
  const indices: number[] = []
  let qi = 0
  for (let i = 0; i < lower.length && qi < needle.length; i++) {
    if (lower[i] === needle[qi]) {
      indices.push(i)
      qi++
    }
  }
  if (qi !== needle.length) return [{ text, match: false }]

  const parts: HighlightPart[] = []
  let cursor = 0
  for (const i of indices) {
    if (i > cursor) parts.push({ text: text.slice(cursor, i), match: false })
    parts.push({ text: text.slice(i, i + 1), match: true })
    cursor = i + 1
  }
  if (cursor < text.length) parts.push({ text: text.slice(cursor), match: false })
  return parts
}

function toMentionItem(path: string, query: string): MentionItem {
  const slash = path.lastIndexOf('/')
  const name = slash === -1 ? path : path.slice(slash + 1)
  const dir = slash === -1 ? '' : path.slice(0, slash)
  return {
    path,
    name,
    dir,
    nameParts: highlightParts(name, query),
    dirParts: highlightParts(dir, query),
  }
}

const mentionItems = computed<MentionItem[]>(() =>
  mentionOptions.value.map((path) => toMentionItem(path, mention.value.query)),
)

function scrollActiveMention() {
  nextTick(() => {
    mentionMenu.value?.querySelector('.mention-option.active')?.scrollIntoView({ block: 'nearest' })
  })
}

function closeMention() {
  mention.value.open = false
  mentionOptions.value = []
}

function detectMention() {
  const el = textarea.value
  if (!el) return closeMention()
  const pos = el.selectionStart ?? text.value.length
  const before = text.value.slice(0, pos)
  const match = /(?:^|\s)@([^\s@]*)$/.exec(before)
  if (!match) {
    closeMention()
    return
  }
  closeSlash()
  const query = match[1] ?? ''
  const start = pos - query.length - 1
  mention.value = { open: true, query, start, end: pos, active: 0 }
  if (mentionTimer) window.clearTimeout(mentionTimer)
  mentionTimer = window.setTimeout(() => {
    if (mention.value.open && mention.value.query === query) {
      mentionRequestId = searchFiles(query)
    }
  }, 120)
}

watch(
  () => state.fileSearch.requestId,
  () => {
    if (!mention.value.open) return
    if (state.fileSearch.requestId !== mentionRequestId) return
    if (state.fileSearch.query !== mention.value.query) return
    mentionOptions.value = state.fileSearch.results.slice(0, 20)
    mention.value.active = 0
    scrollActiveMention()
  },
)

function selectMention(path: string) {
  const item = mention.value
  const after = text.value.slice(item.end)
  const inserted = `@${path} `
  text.value = text.value.slice(0, item.start) + inserted + after
  const cursor = item.start + inserted.length
  closeMention()
  nextTick(() => {
    textarea.value?.focus()
    textarea.value?.setSelectionRange(cursor, cursor)
    autoResize()
  })
  attachPath(path, false)
}

// endregion

// region /-commands

const slash = ref({ open: false, query: '', start: 0, end: 0, active: 0 })
const slashMenu = ref<HTMLElement | null>(null)

const slashItems = computed(() => {
  const query = slash.value.query.toLowerCase()
  if (!query) return state.commands
  return state.commands.filter((command) => command.name.toLowerCase().includes(query))
})

function closeSlash() {
  slash.value.open = false
}

function detectSlash() {
  const el = textarea.value
  if (!el) return closeSlash()
  const pos = el.selectionStart ?? text.value.length
  const before = text.value.slice(0, pos)
  const match = /(?:^|\s)\/([A-Za-z0-9_-]*)$/.exec(before)
  if (!match) {
    closeSlash()
    return
  }
  closeMention()
  const query = match[1] ?? ''
  const start = pos - query.length - 1
  const active =
    slash.value.open && slash.value.query === query && slashItems.value.length > 0
      ? slash.value.active % slashItems.value.length
      : 0
  slash.value = { open: true, query, start, end: pos, active }
}

function scrollActiveSlash() {
  nextTick(() => {
    slashMenu.value?.querySelector('.mention-option.active')?.scrollIntoView({ block: 'nearest' })
  })
}

function selectSlash(name: string) {
  const item = slash.value
  const after = text.value.slice(item.end)
  const inserted = `/${name} `
  text.value = text.value.slice(0, item.start) + inserted + after
  const cursor = item.start + inserted.length
  closeSlash()
  nextTick(() => {
    textarea.value?.focus()
    textarea.value?.setSelectionRange(cursor, cursor)
    autoResize()
  })
}

// endregion

function onWindowResize() {
  if (modelMenuOpen.value) closeModelMenu()
}

useDismissOnOutside({
  isOpen: () => modeMenuOpen.value,
  roots: () => [modeRoot.value],
  onDismiss: () => {
    modeMenuOpen.value = false
  },
})

useDismissOnOutside({
  isOpen: () => modelMenuOpen.value,
  roots: () => [modelRoot.value],
  onDismiss: () => {
    closeModelMenu()
  },
})

useDismissOnOutside({
  isOpen: () => attachMenuOpen.value,
  roots: () => [attachRoot.value],
  onDismiss: () => {
    attachMenuOpen.value = false
  },
})

useDismissOnOutside({
  isOpen: () => mention.value.open,
  roots: () => [mentionMenu.value, textarea.value],
  onDismiss: () => {
    closeMention()
  },
})

useDismissOnOutside({
  isOpen: () => slash.value.open,
  roots: () => [slashMenu.value, textarea.value],
  onDismiss: () => {
    closeSlash()
  },
})

onMounted(() => {
  window.addEventListener('resize', onWindowResize)
})

onBeforeUnmount(() => {
  window.removeEventListener('resize', onWindowResize)
  if (mentionTimer) window.clearTimeout(mentionTimer)
})

function autoResize() {
  const el = textarea.value
  if (!el) return
  el.style.height = 'auto'
  el.style.height = Math.min(el.scrollHeight, 180) + 'px'
}

function submit() {
  const value = text.value.trim()
  if (!value) return
  closeMention()
  closeSlash()
  sendUserMessage(value)
  text.value = ''
  nextTick(autoResize)
}

function onKeydown(event: KeyboardEvent) {
  if (slash.value.open && slashItems.value.length > 0) {
    if (event.key === 'ArrowDown') {
      event.preventDefault()
      slash.value.active = (slash.value.active + 1) % slashItems.value.length
      scrollActiveSlash()
      return
    }
    if (event.key === 'ArrowUp') {
      event.preventDefault()
      slash.value.active = (slash.value.active - 1 + slashItems.value.length) % slashItems.value.length
      scrollActiveSlash()
      return
    }
    if (event.key === 'Enter' || event.key === 'Tab') {
      event.preventDefault()
      const selected = slashItems.value[slash.value.active]
      if (selected) selectSlash(selected.name)
      return
    }
    if (event.key === 'Escape') {
      event.preventDefault()
      closeSlash()
      return
    }
  }
  if (mention.value.open && mentionOptions.value.length > 0) {
    if (event.key === 'ArrowDown') {
      event.preventDefault()
      mention.value.active = (mention.value.active + 1) % mentionOptions.value.length
      scrollActiveMention()
      return
    }
    if (event.key === 'ArrowUp') {
      event.preventDefault()
      mention.value.active = (mention.value.active - 1 + mentionOptions.value.length) % mentionOptions.value.length
      scrollActiveMention()
      return
    }
    if (event.key === 'Enter' || event.key === 'Tab') {
      event.preventDefault()
      const selected = mentionOptions.value[mention.value.active]
      if (selected) selectMention(selected)
      return
    }
    if (event.key === 'Escape') {
      event.preventDefault()
      closeMention()
      return
    }
  }
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault()
    submit()
  }
}

async function onPaste(event: ClipboardEvent) {
  if (!supportsVision.value) return
  const files = Array.from(event.clipboardData?.files ?? []).filter((file) => file.type.startsWith('image/'))
  if (!files.length) return
  event.preventDefault()
  for (const file of files) {
    await attachImageFile(file)
  }
}

function onInput() {
  autoResize()
  detectMention()
  detectSlash()
}

watch(
  () => state.running,
  () => nextTick(() => textarea.value?.focus()),
)

watch(
  () => state.draftPrefill?.seq,
  () => {
    const prefill = state.draftPrefill
    if (!prefill) return
    text.value = prefill.text
    nextTick(() => {
      autoResize()
      const el = textarea.value
      if (!el) return
      el.focus()
      el.setSelectionRange(el.value.length, el.value.length)
    })
  },
)
</script>

<template>
  <div class="composer">
    <QueuedMessagesPanel />
    <ChangedFilesBar />

    <div class="composer-card">
      <div v-if="mention.open && mentionItems.length" ref="mentionMenu" class="mention-menu">
        <div class="mention-list">
          <button
            v-for="(item, index) in mentionItems"
            :key="item.path"
            type="button"
            class="mention-option"
            :class="{ active: index === mention.active }"
            :title="item.path"
            @mousedown.prevent
            @click="selectMention(item.path)"
          >
            <svg
              class="mention-icon"
              viewBox="0 0 16 16"
              width="14"
              height="14"
              fill="none"
              stroke="currentColor"
              stroke-width="1.4"
              stroke-linecap="round"
              stroke-linejoin="round"
              aria-hidden="true"
            >
              <path d="M9 1.75H4.25a1.5 1.5 0 0 0-1.5 1.5v9.5a1.5 1.5 0 0 0 1.5 1.5h7.5a1.5 1.5 0 0 0 1.5-1.5V6z" />
              <path d="M9 1.75V6h4.25" />
            </svg>
            <span class="mention-name"
              ><template v-for="(part, partIndex) in item.nameParts" :key="partIndex"
                ><span v-if="part.match" class="mention-match">{{ part.text }}</span
                ><template v-else>{{ part.text }}</template></template
              ></span
            >
            <span v-if="item.dir" class="mention-dir"
              ><template v-for="(part, partIndex) in item.dirParts" :key="partIndex"
                ><span v-if="part.match" class="mention-match">{{ part.text }}</span
                ><template v-else>{{ part.text }}</template></template
              ></span
            >
          </button>
        </div>
        <div class="mention-footer">↑↓ выбрать · Enter вставить · Esc закрыть</div>
      </div>

      <div v-if="slash.open && slashItems.length" ref="slashMenu" class="mention-menu slash-menu">
        <div class="mention-list">
          <button
            v-for="(item, index) in slashItems"
            :key="item.name"
            type="button"
            class="mention-option slash-option"
            :class="{ active: index === slash.active }"
            :title="item.description"
            @mousedown.prevent
            @click="selectSlash(item.name)"
          >
            <span class="slash-name">/{{ item.name }}</span>
            <span class="slash-desc">{{ item.description }}</span>
          </button>
        </div>
        <div class="mention-footer">↑↓ выбрать · Enter вставить · Esc закрыть</div>
      </div>

      <AttachmentChips v-if="state.attachments.length" :attachments="state.attachments" />

      <textarea
        ref="textarea"
        v-model="text"
        class="composer-input"
        rows="4"
        placeholder="Опишите задачу или задайте вопрос... (@ - упомянуть файл, / - команда)"
        @input="onInput"
        @keydown="onKeydown"
        @keyup="onInput"
        @click="onInput"
        @paste="onPaste"
      ></textarea>

      <div class="composer-controls">
        <div class="composer-left">
          <div ref="attachRoot" class="attach-wrap">
            <button
              class="tool-btn attach-btn"
              type="button"
              title="Прикрепить файл, выделение или папку"
              aria-haspopup="menu"
              :aria-expanded="attachMenuOpen"
              @click="toggleAttachMenu"
            >
              <svg viewBox="0 0 16 16" width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round">
                <path d="M10.8 4.4 5.9 9.3a1.6 1.6 0 0 0 2.3 2.3l5.2-5.2a2.8 2.8 0 0 0-4-4L4 7.8a4 4 0 0 0 5.7 5.7l4.1-4.1" />
              </svg>
            </button>
            <div v-if="attachMenuOpen" class="attach-menu" role="menu">
              <button type="button" class="attach-option" role="menuitem" @click="attachActiveContext">
                Текущий файл или выделение
              </button>
              <button type="button" class="attach-option" role="menuitem" @click="chooseFiles">
                Выбрать файлы или папки…
              </button>
            </div>
          </div>

          <div ref="modeRoot" class="mode-select" :class="{ open: modeMenuOpen }">
            <button
              ref="modeTrigger"
              class="mode-trigger"
              type="button"
              :title="`Режим: ${currentModeMeta.label} - ${currentModeMeta.hint}`"
              :aria-expanded="modeMenuOpen"
              aria-haspopup="listbox"
              @click="toggleModeMenu"
            >
              <svg
                v-if="currentMode === 'AGENT'"
                class="mode-icon"
                viewBox="0 0 16 16"
                width="14"
                height="14"
                fill="none"
                stroke="currentColor"
                stroke-width="1.3"
                stroke-linecap="round"
                stroke-linejoin="round"
              >
                <path d="M8 8C7 6.5 6 5 4.5 5 2.8 5 2 6.3 2 8s.8 3 2.5 3C6 11 7 9.5 8 8s2-3 3.5-3C13.2 5 14 6.3 14 8s-.8 3-2.5 3C10 11 9 9.5 8 8Z" />
              </svg>
              <svg
                v-else-if="currentMode === 'PLAN'"
                class="mode-icon"
                viewBox="0 0 16 16"
                width="14"
                height="14"
                fill="currentColor"
              >
                <circle cx="3" cy="4" r="1.1" />
                <circle cx="3" cy="8" r="1.1" />
                <circle cx="3" cy="12" r="1.1" />
                <rect x="5.5" y="3.4" width="8" height="1.2" rx="0.6" />
                <rect x="5.5" y="7.4" width="8" height="1.2" rx="0.6" />
                <rect x="5.5" y="11.4" width="8" height="1.2" rx="0.6" />
              </svg>
              <svg
                v-else
                class="mode-icon"
                viewBox="0 0 16 16"
                width="14"
                height="14"
                fill="none"
                stroke="currentColor"
                stroke-width="1.3"
                stroke-linecap="round"
                stroke-linejoin="round"
              >
                <path d="M2.5 3.5h11a1 1 0 0 1 1 1v6a1 1 0 0 1-1 1H7l-3 2.5v-2.5H2.5a1 1 0 0 1-1-1v-6a1 1 0 0 1 1-1Z" />
              </svg>
              <span class="mode-trigger-label">{{ currentModeMeta.label }}</span>
              <svg
                class="mode-chevron"
                viewBox="0 0 16 16"
                width="12"
                height="12"
                fill="none"
                stroke="currentColor"
                stroke-width="1.5"
                stroke-linecap="round"
                stroke-linejoin="round"
              >
                <path d="M4 6.5 8 10.5 12 6.5" />
              </svg>
            </button>

            <div v-if="modeMenuOpen" class="mode-menu" role="listbox">
              <button
                v-for="mode in modes"
                :key="mode.id"
                type="button"
                class="mode-option"
                :class="{ active: currentMode === mode.id }"
                role="option"
                :aria-selected="currentMode === mode.id"
                :title="mode.hint"
                @click="chooseMode(mode.id)"
              >
                <svg
                  v-if="mode.id === 'AGENT'"
                  class="mode-icon"
                  viewBox="0 0 16 16"
                  width="14"
                  height="14"
                  fill="none"
                  stroke="currentColor"
                  stroke-width="1.3"
                  stroke-linecap="round"
                  stroke-linejoin="round"
                >
                  <path d="M8 8C7 6.5 6 5 4.5 5 2.8 5 2 6.3 2 8s.8 3 2.5 3C6 11 7 9.5 8 8s2-3 3.5-3C13.2 5 14 6.3 14 8s-.8 3-2.5 3C10 11 9 9.5 8 8Z" />
                </svg>
                <svg
                  v-else-if="mode.id === 'PLAN'"
                  class="mode-icon"
                  viewBox="0 0 16 16"
                  width="14"
                  height="14"
                  fill="currentColor"
                >
                  <circle cx="3" cy="4" r="1.1" />
                  <circle cx="3" cy="8" r="1.1" />
                  <circle cx="3" cy="12" r="1.1" />
                  <rect x="5.5" y="3.4" width="8" height="1.2" rx="0.6" />
                  <rect x="5.5" y="7.4" width="8" height="1.2" rx="0.6" />
                  <rect x="5.5" y="11.4" width="8" height="1.2" rx="0.6" />
                </svg>
                <svg
                  v-else
                  class="mode-icon"
                  viewBox="0 0 16 16"
                  width="14"
                  height="14"
                  fill="none"
                  stroke="currentColor"
                  stroke-width="1.3"
                  stroke-linecap="round"
                  stroke-linejoin="round"
                >
                  <path d="M2.5 3.5h11a1 1 0 0 1 1 1v6a1 1 0 0 1-1 1H7l-3 2.5v-2.5H2.5a1 1 0 0 1-1-1v-6a1 1 0 0 1 1-1Z" />
                </svg>
                <span class="mode-option-label">{{ mode.label }}</span>
                <svg
                  v-if="currentMode === mode.id"
                  class="mode-check"
                  viewBox="0 0 16 16"
                  width="14"
                  height="14"
                  fill="none"
                  stroke="currentColor"
                  stroke-width="1.6"
                  stroke-linecap="round"
                  stroke-linejoin="round"
                >
                  <path d="M3 8.5 6.5 12 13 4.5" />
                </svg>
              </button>
            </div>
          </div>

          <div ref="modelRoot" class="model-wrap">
            <button
              ref="modelTrigger"
              class="model-trigger"
              type="button"
              :title="`Модель: ${currentModelLabel}`"
              :aria-expanded="modelMenuOpen"
              aria-haspopup="menu"
              @click="toggleModelMenu"
            >
              <span class="model-trigger-label" :title="currentModelLabel">{{ currentModelLabel }}</span>
              <svg
                class="mode-chevron"
                viewBox="0 0 16 16"
                width="12"
                height="12"
                fill="none"
                stroke="currentColor"
                stroke-width="1.5"
                stroke-linecap="round"
                stroke-linejoin="round"
              >
                <path d="M4 6.5 8 10.5 12 6.5" />
              </svg>
            </button>

            <div
              v-if="modelMenuOpen"
              ref="modelMenuRef"
              class="model-menu"
              :class="{
                'model-menu-panes': hasModelNuance && modelSideBySide && modelPane,
                'model-menu-drill': hasModelNuance && !modelSideBySide && modelPane,
              }"
              :style="modelMenuStyle"
              role="menu"
            >
              <div v-if="!hasModelNuance" class="model-pane model-pane-list">
                <button
                  v-for="option in availableModels"
                  :key="option.key"
                  type="button"
                  class="model-option"
                  :class="{ active: isSelectedModelOption(option), 'model-option-auto': option.isAuto }"
                  role="menuitemradio"
                  :aria-checked="isSelectedModelOption(option)"
                  :title="modelOptionName(option)"
                  @click="chooseModelOption(option)"
                >
                  <span class="model-check">
                    <svg
                      v-if="isSelectedModelOption(option)"
                      viewBox="0 0 16 16"
                      width="14"
                      height="14"
                      fill="none"
                      stroke="currentColor"
                      stroke-width="1.6"
                      stroke-linecap="round"
                      stroke-linejoin="round"
                    >
                      <path d="M3 8.5 6.5 12 13 4.5" />
                    </svg>
                  </span>
                  <span class="model-option-name">{{ modelOptionName(option) }}</span>
                  <span v-if="option.isAuto" class="model-option-detail">Баланс качества и скорости</span>
                </button>
              </div>

              <template v-else>
                <div v-if="modelPane === null || modelSideBySide" class="model-pane model-main">
                  <button
                    v-if="modelEffortSegments.length > 0"
                    type="button"
                    class="model-row"
                    :class="{ active: modelPane === 'effort' }"
                    @click="toggleModelPane('effort')"
                  >
                    <span class="model-row-label">Усилие</span>
                    <span class="model-row-value">
                      <span class="model-row-value-text">{{ activeModelEffortLabel }}</span>
                      <svg class="model-chevron" viewBox="0 0 12 12" width="12" height="12" fill="none">
                        <path d="M4.5 2.5L8 6L4.5 9.5" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round" />
                      </svg>
                    </span>
                  </button>
                  <button
                    type="button"
                    class="model-row"
                    :class="{ active: modelPane === 'model' }"
                    @click="toggleModelPane('model')"
                  >
                    <span class="model-row-label">Модель</span>
                    <span class="model-row-value">
                      <span class="model-row-value-text" :title="currentModelLabel">{{ currentModelLabel }}</span>
                      <svg class="model-chevron" viewBox="0 0 12 12" width="12" height="12" fill="none">
                        <path d="M4.5 2.5L8 6L4.5 9.5" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round" />
                      </svg>
                    </span>
                  </button>
                </div>

                <div v-if="modelPane === 'effort'" class="model-pane model-sub">
                  <div v-if="!modelSideBySide" class="model-pane-head">
                    <button class="model-back" type="button" @click="backToModelMain">← Назад</button>
                    <span class="model-pane-title">Усилие</span>
                  </div>
                  <div class="model-pane-hint">
                    Чем выше уровень, тем тщательнее анализ, но медленнее и больше токенов.
                  </div>
                  <button
                    v-for="segment in modelEffortSegments"
                    :key="segment.key"
                    type="button"
                    class="model-option"
                    :class="{ active: segment.active }"
                    role="menuitemradio"
                    :aria-checked="segment.active"
                    @click="chooseModelEffort(segment.key)"
                  >
                    <span class="model-check">
                      <svg
                        v-if="segment.active"
                        viewBox="0 0 16 16"
                        width="14"
                        height="14"
                        fill="none"
                        stroke="currentColor"
                        stroke-width="1.6"
                        stroke-linecap="round"
                        stroke-linejoin="round"
                      >
                        <path d="M3 8.5 6.5 12 13 4.5" />
                      </svg>
                    </span>
                    <span class="model-option-name">{{ segment.label }}</span>
                  </button>
                </div>

                <div v-else-if="modelPane === 'model'" class="model-pane model-sub model-pane-list">
                  <div v-if="!modelSideBySide" class="model-pane-head">
                    <button class="model-back" type="button" @click="backToModelMain">← Назад</button>
                    <span class="model-pane-title">Модель</span>
                  </div>
                  <button
                    v-for="option in availableModels"
                    :key="option.key"
                    type="button"
                    class="model-option"
                    :class="{ active: isSelectedModelOption(option), 'model-option-auto': option.isAuto }"
                    role="menuitemradio"
                    :aria-checked="isSelectedModelOption(option)"
                    :title="modelOptionName(option)"
                    @click="chooseModelOption(option)"
                  >
                    <span class="model-check">
                      <svg
                        v-if="isSelectedModelOption(option)"
                        viewBox="0 0 16 16"
                        width="14"
                        height="14"
                        fill="none"
                        stroke="currentColor"
                        stroke-width="1.6"
                        stroke-linecap="round"
                        stroke-linejoin="round"
                      >
                        <path d="M3 8.5 6.5 12 13 4.5" />
                      </svg>
                    </span>
                    <span class="model-option-name">{{ modelOptionName(option) }}</span>
                    <span v-if="option.isAuto" class="model-option-detail">Баланс качества и скорости</span>
                  </button>
                </div>
              </template>
            </div>
          </div>
        </div>

        <div class="composer-right">
          <ContextUsageIndicator :draft-text="text" />

          <button
            v-if="state.running"
            class="btn btn-stop btn-send"
            type="button"
            title="Остановить генерацию"
            aria-label="Остановить генерацию"
            @click="stopGeneration"
          >
            <svg class="btn-send-icon" viewBox="0 0 16 16" width="12" height="12" fill="currentColor" aria-hidden="true">
              <rect x="3.5" y="3.5" width="9" height="9" rx="1.5" />
            </svg>
          </button>
          <button
            class="btn btn-primary btn-send"
            type="button"
            :disabled="!text.trim()"
            :title="state.running ? 'Агент работает: сообщение встанет в очередь' : 'Отправить'"
            aria-label="Отправить"
            @click="submit"
          >
            <svg class="btn-send-icon" viewBox="0 0 16 16" width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <path d="M8 12.5V3.5" />
              <path d="M4 7.5 8 3.5 12 7.5" />
            </svg>
          </button>
        </div>
      </div>
    </div>
  </div>
</template>
