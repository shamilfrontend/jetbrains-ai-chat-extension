<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import {
  state,
  openSession,
  createFolder,
  renameFolder,
  deleteFolder,
} from '../stores/chat'
import type { ChatFolder, SessionSummary } from '../stores/chat'
import { useDismissOnOutside } from '../utils/overlays'
import SessionRow from './SessionRow.vue'

const props = defineProps<{ open: boolean }>()
const emit = defineEmits<{ (e: 'close'): void }>()

const search = ref('')
const panelEl = ref<HTMLElement | null>(null)
const searchEl = ref<HTMLInputElement | null>(null)

const collapsed = ref<string[]>([])
const newFolderOpen = ref(false)
const newFolderName = ref('')
const newFolderInput = ref<HTMLInputElement | null>(null)
const editingFolderId = ref<string | null>(null)
const editingFolderName = ref('')
const editingFolderInput = ref<HTMLInputElement | null>(null)

const GROUP_ORDER = ['Сегодня', 'Вчера', 'На этой неделе', 'В этом месяце', 'Ранее']

function startOfDay(timestamp: number): number {
  const date = new Date(timestamp)
  date.setHours(0, 0, 0, 0)
  return date.getTime()
}

function groupLabel(timestamp: number): string {
  const today = startOfDay(Date.now())
  const day = startOfDay(timestamp)
  const diffDays = Math.round((today - day) / 86_400_000)
  if (diffDays <= 0) return 'Сегодня'
  if (diffDays === 1) return 'Вчера'
  if (diffDays < 7) return 'На этой неделе'
  if (diffDays < 30) return 'В этом месяце'
  return 'Ранее'
}

const filteredSessions = computed(() => {
  const query = search.value.trim().toLowerCase()
  if (!query) return state.sessions
  return state.sessions.filter((item) => (item.title || '').toLowerCase().includes(query))
})

const folderIds = computed(() => new Set(state.folders.map((folder) => folder.id)))

const pinnedSessions = computed(() => filteredSessions.value.filter((item) => item.pinned))

function sessionsOfFolder(folderId: string): SessionSummary[] {
  return filteredSessions.value.filter((item) => !item.pinned && item.folderId === folderId)
}

const ungrouped = computed(() =>
  filteredSessions.value.filter(
    (item) => !item.pinned && (!item.folderId || !folderIds.value.has(item.folderId)),
  ),
)

const dateGroups = computed(() => {
  const buckets = new Map<string, SessionSummary[]>()
  for (const item of ungrouped.value) {
    const label = groupLabel(item.updatedAt)
    const bucket = buckets.get(label)
    if (bucket) {
      bucket.push(item)
    } else {
      buckets.set(label, [item])
    }
  }
  return GROUP_ORDER.filter((label) => buckets.has(label)).map((label) => ({
    label,
    items: buckets.get(label) ?? [],
  }))
})

const hasAnySessions = computed(() => pinnedSessions.value.length > 0 || ungrouped.value.length > 0 || state.folders.some((folder) => sessionsOfFolder(folder.id).length > 0))

function select(id: string) {
  openSession(id)
  emit('close')
}

function onEscape() {
  emit('close')
  const trigger = document.querySelector<HTMLElement>('[data-history-toggle]')
  trigger?.focus()
}

useDismissOnOutside({
  isOpen: () => props.open,
  roots: () => [panelEl.value, document.querySelector('[data-history-toggle]')],
  onDismiss: () => emit('close'),
})

function isCollapsed(folderId: string): boolean {
  return collapsed.value.includes(folderId)
}

function toggleCollapse(folderId: string) {
  if (isCollapsed(folderId)) {
    collapsed.value = collapsed.value.filter((id) => id !== folderId)
  } else {
    collapsed.value = [...collapsed.value, folderId]
  }
}

function startCreateFolder() {
  newFolderOpen.value = true
  newFolderName.value = ''
  nextTick(() => newFolderInput.value?.focus())
}

function submitCreateFolder() {
  const name = newFolderName.value.trim()
  if (name) createFolder(name)
  newFolderOpen.value = false
  newFolderName.value = ''
}

function cancelCreateFolder() {
  newFolderOpen.value = false
  newFolderName.value = ''
}

function startRenameFolder(folder: ChatFolder) {
  editingFolderId.value = folder.id
  editingFolderName.value = folder.name
  nextTick(() => {
    editingFolderInput.value?.focus()
    editingFolderInput.value?.select()
  })
}

function submitRenameFolder() {
  const id = editingFolderId.value
  if (!id) return
  const name = editingFolderName.value.trim()
  if (name) renameFolder(id, name)
  editingFolderId.value = null
  editingFolderName.value = ''
}

function cancelRenameFolder() {
  editingFolderId.value = null
  editingFolderName.value = ''
}

function removeFolder(folder: ChatFolder) {
  deleteFolder(folder.id)
}

watch(
  () => props.open,
  async (open) => {
    if (!open) return
    search.value = ''
    await nextTick()
    searchEl.value?.focus()
  },
)

</script>

<template>
  <aside v-if="open" ref="panelEl" class="history-panel" @keydown.esc.stop="onEscape">
    <div class="history-search-wrap">
      <svg
        class="history-search-icon"
        viewBox="0 0 16 16"
        width="14"
        height="14"
        fill="none"
        stroke="currentColor"
        stroke-width="1.4"
        stroke-linecap="round"
      >
        <circle cx="7" cy="7" r="4.6" />
        <path d="m10.6 10.6 3 3" />
      </svg>
      <input
        ref="searchEl"
        v-model="search"
        class="history-search"
        type="text"
        placeholder="Поиск чатов..."
      />
    </div>

    <div class="history-folders-bar">
      <button class="history-folder-add" type="button" @click="startCreateFolder">+ Папка</button>
      <div v-if="newFolderOpen" class="history-folder-create">
        <input
          ref="newFolderInput"
          v-model="newFolderName"
          class="history-folder-input"
          type="text"
          placeholder="Название папки"
          @keydown.enter.prevent="submitCreateFolder"
          @keydown.esc.prevent="cancelCreateFolder"
        />
        <button class="btn btn-small btn-primary" type="button" :disabled="!newFolderName.trim()" @click="submitCreateFolder">
          OK
        </button>
      </div>
    </div>

    <div class="history-list">
      <template v-if="hasAnySessions">
        <section v-if="pinnedSessions.length" class="history-group">
          <div class="history-group-title">Закреплённые</div>
          <SessionRow v-for="item in pinnedSessions" :key="item.id" :item="item" @select="select" />
        </section>

        <section v-for="folder in state.folders" :key="folder.id" class="history-group">
          <div class="history-folder-head">
            <button class="history-folder-toggle" type="button" @click="toggleCollapse(folder.id)">
              <span class="history-folder-chevron">{{ isCollapsed(folder.id) ? '▸' : '▾' }}</span>
            </button>
            <template v-if="editingFolderId === folder.id">
              <input
                ref="editingFolderInput"
                v-model="editingFolderName"
                class="history-folder-input"
                type="text"
                @keydown.enter.prevent="submitRenameFolder"
                @keydown.esc.prevent="cancelRenameFolder"
                @blur="submitRenameFolder"
              />
            </template>
            <template v-else>
              <span
                class="history-group-title history-folder-name"
                title="Двойной клик — переименовать"
                @dblclick="startRenameFolder(folder)"
              >
                {{ folder.name }}
              </span>
            </template>
            <button class="history-row-btn" type="button" title="Удалить папку" @click="removeFolder(folder)">×</button>
          </div>
          <template v-if="!isCollapsed(folder.id)">
            <SessionRow
              v-for="item in sessionsOfFolder(folder.id)"
              :key="item.id"
              :item="item"
              @select="select"
            />
            <div v-if="!sessionsOfFolder(folder.id).length" class="history-folder-empty">Нет чатов</div>
          </template>
        </section>

        <section v-for="group in dateGroups" :key="group.label" class="history-group">
          <div class="history-group-title">{{ group.label }}</div>
          <SessionRow v-for="item in group.items" :key="item.id" :item="item" @select="select" />
        </section>
      </template>
      <div v-else class="history-empty">
        {{ search.trim() ? 'Ничего не найдено.' : 'Сохранённых сессий пока нет.' }}
      </div>
    </div>

    <div class="history-footer">
      <span
        class="mcp-pill"
        :class="state.mcp.ideConnected ? 'ok' : 'warn'"
        :title="state.mcp.ideMessage"
      >
        <span class="dot"></span>
        IDE MCP: {{ state.mcp.ideConnected ? 'подключён' : 'не найден' }}
      </span>
      <span
        v-for="server in state.mcp.servers"
        :key="server.name"
        class="mcp-pill"
        :class="server.connected ? 'ok' : 'warn'"
        :title="server.error || 'Внешний MCP-сервер'"
      >
        <span class="dot"></span>
        {{ server.name }}: {{ server.connected ? server.toolCount + ' инстр.' : 'ошибка' }}
      </span>
    </div>
  </aside>
</template>
