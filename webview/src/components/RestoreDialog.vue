<script setup lang="ts">
import { computed } from 'vue'
import { state, applyRestore, closeRestorePreview } from '../stores/chat'

const preview = computed(() => state.restorePreview)

function actionLabel(action: string): string {
  switch (action) {
    case 'restore':
      return 'восстановить'
    case 'delete':
      return 'удалить (создан агентом)'
    case 'conflict':
      return 'конфликт — пропустить'
    case 'missing':
      return 'снимок недоступен'
    default:
      return action
  }
}

function confirm() {
  if (!preview.value) return
  applyRestore(preview.value.messageId)
}
</script>

<template>
  <div v-if="preview" class="modal-backdrop" @click.self="closeRestorePreview">
    <div class="modal-card">
      <div class="modal-head">
        <span>Восстановить файлы</span>
        <button class="context-chip-close" type="button" title="Закрыть" @click="closeRestorePreview">×</button>
      </div>
      <div class="modal-subtitle">
        Файлы будут возвращены к состоянию до выбранного сообщения и всех ходов после него. Переписка не обрезается.
      </div>
      <div class="restore-list">
        <div v-if="!preview.files.length" class="restore-empty">Файлы не изменялись.</div>
        <div v-for="file in preview.files" :key="file.path" class="restore-file" :class="'restore-' + file.action">
          <span class="restore-path">{{ file.path }}</span>
          <span class="restore-action">{{ actionLabel(file.action) }}</span>
        </div>
      </div>
      <div v-if="preview.conflicts.length" class="restore-conflicts">
        Конфликты (файл менялся после агента, такие файлы не восстанавливаются):
        {{ preview.conflicts.join(', ') }}
      </div>
      <div v-if="preview.noRollbackNote" class="restore-note-line">{{ preview.noRollbackNote }}</div>
      <div class="modal-actions">
        <button class="btn" type="button" @click="closeRestorePreview">Отмена</button>
        <button class="btn btn-primary" type="button" @click="confirm">Восстановить</button>
      </div>
    </div>
  </div>
</template>
