<script setup lang="ts">
import { ref } from 'vue'
import {
  state,
  openSession,
  closeTab,
  moveTab,
  newChat,
  openSettings,
  exportSession,
  reviewChanges,
} from '../stores/chat'
import { useDismissOnOutside } from '../utils/overlays'
import SessionList from './SessionList.vue'

const historyOpen = ref(false)
const exportOpen = ref(false)
const exportRoot = ref<HTMLElement | null>(null)
const dragTabId = ref<string | null>(null)
const dropTarget = ref<{ id: string; before: boolean } | null>(null)

function onDragStart(event: DragEvent, id: string) {
  dragTabId.value = id
  dropTarget.value = null
  if (event.dataTransfer) {
    event.dataTransfer.effectAllowed = 'move'
    event.dataTransfer.setData('text/plain', id)
  }
}

function onDragOver(event: DragEvent, id: string) {
  const source = dragTabId.value
  if (!source || source === id) {
    dropTarget.value = null
    return
  }
  const target = event.currentTarget as HTMLElement | null
  if (!target) return
  const rect = target.getBoundingClientRect()
  const before = event.clientX < rect.left + rect.width / 2
  if (event.dataTransfer) event.dataTransfer.dropEffect = 'move'
  if (dropTarget.value?.id === id && dropTarget.value?.before === before) return
  dropTarget.value = { id, before }
}

function onDrop(event: DragEvent, id: string) {
  const source = dragTabId.value
  if (source && source !== id) {
    let before = dropTarget.value?.id === id ? dropTarget.value.before : undefined
    if (before === undefined) {
      const target = event.currentTarget as HTMLElement | null
      if (target) {
        const rect = target.getBoundingClientRect()
        before = event.clientX < rect.left + rect.width / 2
      }
    }
    moveTab(source, id, before ?? true)
  }
  dragTabId.value = null
  dropTarget.value = null
}

function onDragEnd() {
  dragTabId.value = null
  dropTarget.value = null
}

function toggleExport() {
  exportOpen.value = !exportOpen.value
}

function doExport(format: 'md' | 'json') {
  exportOpen.value = false
  exportSession(format)
}

useDismissOnOutside({
  isOpen: () => exportOpen.value,
  roots: () => [exportRoot.value],
  onDismiss: () => {
    exportOpen.value = false
  },
})
</script>

<template>
  <div class="tabstrip">
    <button
      class="tabstrip-icon history-toggle"
      :class="{ active: historyOpen }"
      type="button"
      data-history-toggle
      title="История чатов"
      aria-haspopup="true"
      :aria-expanded="historyOpen"
      @click="historyOpen = !historyOpen"
    >
      <svg
        viewBox="0 0 16 16"
        width="15"
        height="15"
        fill="none"
        stroke="currentColor"
        stroke-width="1.4"
        stroke-linecap="round"
        stroke-linejoin="round"
      >
        <path d="M2.5 8a5.5 5.5 0 1 0 1.6-3.9" />
        <path d="M2.5 3.2v2.6h2.6" />
        <path d="M8 5.2V8l2 1.2" />
      </svg>
    </button>
    <div class="tabstrip-tabs">
      <div
        v-for="tab in state.openTabs"
        :key="tab.id"
        class="chat-tab"
        :class="{
          active: tab.id === state.activeTabId,
          dragging: tab.id === dragTabId,
          'drop-before': dropTarget?.id === tab.id && dropTarget.before && tab.id !== dragTabId,
          'drop-after': dropTarget?.id === tab.id && !dropTarget.before && tab.id !== dragTabId,
        }"
        :title="tab.title"
        draggable="true"
        @click="openSession(tab.id)"
        @dragstart="onDragStart($event, tab.id)"
        @dragover.prevent="onDragOver($event, tab.id)"
        @drop.prevent="onDrop($event, tab.id)"
        @dragend="onDragEnd"
      >
        <span class="chat-tab-title">{{ tab.title }}</span>
        <button
          v-if="state.openTabs.length > 1"
          class="chat-tab-close"
          type="button"
          title="Закрыть вкладку"
          @click.stop="closeTab(tab.id)"
        >
          ×
        </button>
      </div>
      <button class="tabstrip-icon" type="button" title="Новый чат" @click="newChat">+</button>
    </div>
    <button
      class="tabstrip-icon"
      type="button"
      title="Проверить изменения (git diff)"
      aria-label="Проверить изменения"
      @click="reviewChanges"
    >
      <svg
        viewBox="0 0 16 16"
        width="15"
        height="15"
        fill="none"
        stroke="currentColor"
        stroke-width="1.4"
        stroke-linecap="round"
        stroke-linejoin="round"
      >
        <path d="M3 5.5 5 3.5l2 2" />
        <path d="M5 3.8v6.4a2 2 0 0 0 2 2h4" />
        <path d="M13 10.5l-2 2-2-2" />
      </svg>
    </button>
    <div ref="exportRoot" class="export-wrap">
      <button
        class="tabstrip-icon"
        type="button"
        title="Экспорт текущего чата"
        aria-haspopup="menu"
        :aria-expanded="exportOpen"
        @click="toggleExport"
      >
        <svg
          viewBox="0 0 16 16"
          width="15"
          height="15"
          fill="none"
          stroke="currentColor"
          stroke-width="1.4"
          stroke-linecap="round"
          stroke-linejoin="round"
        >
          <path d="M8 2.5v7.5" />
          <path d="M5 7.5 8 10.5 11 7.5" />
          <path d="M3 12.5h10" />
        </svg>
      </button>
      <div v-if="exportOpen" class="export-menu" role="menu">
        <button type="button" class="export-option" role="menuitem" @click="doExport('md')">Экспорт в Markdown</button>
        <button type="button" class="export-option" role="menuitem" @click="doExport('json')">Экспорт в JSON</button>
      </div>
    </div>
    <button
      class="tabstrip-icon tabstrip-settings"
      type="button"
      title="Настройки: Settings | Tools | AI Chat"
      aria-label="Открыть настройки AI Chat"
      @click="openSettings"
    >
      <svg
        viewBox="0 0 16 16"
        width="15"
        height="15"
        fill="none"
        stroke="currentColor"
        stroke-width="1.3"
        stroke-linecap="round"
        stroke-linejoin="round"
      >
        <circle cx="8" cy="8" r="2.2" />
        <path d="M8 1.8v1.6M8 12.6v1.6M1.8 8h1.6M12.6 8h1.6M3.6 3.6l1.1 1.1M11.3 11.3l1.1 1.1M12.4 3.6l-1.1 1.1M4.7 11.3l-1.1 1.1" />
      </svg>
    </button>
    <SessionList :open="historyOpen" @close="historyOpen = false" />
  </div>
</template>
