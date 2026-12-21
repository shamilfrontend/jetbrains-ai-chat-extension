<script setup lang="ts">
import { computed } from 'vue'
import { state, deleteSession, setSessionFolder, togglePin } from '../stores/chat'
import type { SessionSummary } from '../stores/chat'

const props = defineProps<{ item: SessionSummary }>()
const emit = defineEmits<{ (e: 'select', id: string): void }>()

const active = computed(() => props.item.id === state.session?.id)

const folderValue = computed(() => {
  const fid = props.item.folderId
  if (!fid) return ''
  return state.folders.some((f) => f.id === fid) ? fid : ''
})

function formatFullDate(timestamp: number): string {
  if (!timestamp) return ''
  try {
    return new Date(timestamp).toLocaleString('ru-RU', {
      day: '2-digit',
      month: '2-digit',
      year: 'numeric',
      hour: '2-digit',
      minute: '2-digit',
    })
  } catch {
    return ''
  }
}

function onSelect() {
  emit('select', props.item.id)
}

function onFolderChange(event: Event) {
  const value = (event.target as HTMLSelectElement).value
  setSessionFolder(props.item.id, value || null)
}
</script>

<template>
  <div
    class="history-item"
    :class="{ active }"
    :aria-current="active ? 'true' : undefined"
    :title="formatFullDate(item.updatedAt) || item.title"
    role="button"
    tabindex="0"
    @click="onSelect"
    @keydown.enter.prevent="onSelect"
    @keydown.space.prevent="onSelect"
  >
    <svg
      class="history-check"
      viewBox="0 0 16 16"
      width="14"
      height="14"
      fill="none"
      stroke="currentColor"
      stroke-width="1.3"
      stroke-linecap="round"
      stroke-linejoin="round"
    >
      <circle cx="8" cy="8" r="6.2" />
      <path d="M5.4 8.2 7.3 10 10.7 6.3" />
    </svg>
    <span class="history-item-title">{{ item.title }}</span>
    <div class="history-item-actions">
      <button
        class="history-row-btn"
        type="button"
        :class="{ pinned: item.pinned }"
        :title="item.pinned ? 'Открепить чат' : 'Закрепить чат'"
        @click.stop="togglePin(item.id)"
      >
        <svg viewBox="0 0 16 16" width="13" height="13" fill="none" stroke="currentColor" stroke-width="1.3" stroke-linecap="round" stroke-linejoin="round">
          <path d="M9.5 2.5 13.5 6.5 12 8l-2.2-.3-2.5 2.5.7 2.3-1.1 1.1-3.4-3.4-2.5 2.5" />
          <path d="M6.7 5.5 10.5 9.3" />
        </svg>
      </button>
      <span class="history-folder-select-wrap" @click.stop>
        <select class="history-folder-select" :value="folderValue" title="Папка чата" @change="onFolderChange">
          <option value="">Без папки</option>
          <option v-for="folder in state.folders" :key="folder.id" :value="folder.id">{{ folder.name }}</option>
        </select>
      </span>
      <button class="history-delete" type="button" title="Удалить сессию" @click.stop="deleteSession(item.id)">
        ×
      </button>
    </div>
  </div>
</template>
