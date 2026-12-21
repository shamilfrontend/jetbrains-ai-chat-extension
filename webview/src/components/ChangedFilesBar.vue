<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { state, openChangedFileDiff, acceptChanges, rejectChanges, type ChangedFile } from '../stores/chat'

const expanded = ref(false)
const busy = ref(false)

const files = computed(() => state.changedFiles)
const actionsDisabled = computed(() => state.running || busy.value)

watch(
  () => state.changedFiles,
  () => {
    busy.value = false
  },
)

watch(
  () => state.error,
  () => {
    busy.value = false
  },
)

function statusLetter(status: ChangedFile['status']): string {
  if (status === 'added') return 'A'
  if (status === 'deleted') return 'D'
  return 'M'
}

function statusLabel(status: ChangedFile['status']): string {
  if (status === 'added') return 'Новый файл'
  if (status === 'deleted') return 'Удалён'
  return 'Изменён'
}

function fileName(path: string): string {
  const index = path.lastIndexOf('/')
  return index >= 0 ? path.slice(index + 1) : path
}

function dirName(path: string): string {
  const index = path.lastIndexOf('/')
  return index > 0 ? path.slice(0, index) : ''
}

function onAccept() {
  if (actionsDisabled.value) return
  busy.value = true
  acceptChanges()
}

function onReject() {
  if (actionsDisabled.value) return
  busy.value = true
  rejectChanges()
}
</script>

<template>
  <div v-if="files.length" class="changed-files-bar">
    <div class="changed-files-head">
      <button type="button" class="changed-files-toggle" @click="expanded = !expanded">
        <span class="changed-files-chevron">{{ expanded ? '▾' : '▸' }}</span>
        <span>Изменённые файлы ({{ files.length }})</span>
      </button>
      <div class="changed-files-actions">
        <button
          class="btn btn-small"
          type="button"
          :disabled="actionsDisabled"
          :title="state.running ? 'Агент выполняется: дождитесь завершения' : 'Вернуть файлы к состоянию до изменений агента'"
          @click="onReject"
        >
          Отклонить все
        </button>
        <button
          class="btn btn-small btn-primary"
          type="button"
          :disabled="actionsDisabled"
          :title="state.running ? 'Агент выполняется: дождитесь завершения' : 'Принять изменения и скрыть список'"
          @click="onAccept"
        >
          Принять все
        </button>
      </div>
    </div>
    <div v-if="expanded" class="changed-files-list">
      <button
        v-for="file in files"
        :key="file.path"
        type="button"
        class="changed-file"
        :class="'changed-file-' + file.status"
        :title="file.path + ' — сравнить «До/После»'"
        @click="openChangedFileDiff(file.path)"
      >
        <span class="changed-file-status" :title="statusLabel(file.status)">{{ statusLetter(file.status) }}</span>
        <span class="changed-file-name">{{ fileName(file.path) }}</span>
        <span v-if="dirName(file.path)" class="changed-file-dir">{{ dirName(file.path) }}</span>
        <span
          v-if="file.conflicted"
          class="changed-file-conflict"
          title="Файл изменён вручную после агента и не будет перезаписан при откате"
        >
          изменён вручную
        </span>
      </button>
    </div>
  </div>
</template>
