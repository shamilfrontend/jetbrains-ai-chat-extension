<script setup lang="ts">
import { ref } from 'vue'
import { state, removeQueued, steerQueued } from '../stores/chat'

const expanded = ref(true)

function titleOf(count: number): string {
  return count === 1 ? '1 в очереди' : `${count} в очереди`
}
</script>

<template>
  <div v-if="state.queue.length" class="queue-panel">
    <button type="button" class="queue-head" @click="expanded = !expanded">
      <span class="queue-chevron">{{ expanded ? '▾' : '▸' }}</span>
      <span>{{ titleOf(state.queue.length) }}</span>
    </button>
    <div v-if="expanded" class="queue-list">
      <div v-for="item in state.queue" :key="item.id" class="queue-item">
        <div class="queue-item-text">
          <div class="queue-item-body">{{ item.text || (item.attachments.length ? 'Вложения' : '(пусто)') }}</div>
          <div v-if="item.attachments.length" class="queue-item-attachments">
            <span v-for="attachment in item.attachments" :key="attachment.id" class="queue-attachment">
              {{ attachment.label || attachment.kind }}
            </span>
          </div>
        </div>
        <div class="queue-item-actions">
          <button
            type="button"
            class="btn btn-small"
            title="Отменить текущий прогон и отправить это сообщение сейчас"
            @click="steerQueued(item.id)"
          >
            Отправить сейчас
          </button>
          <button
            type="button"
            class="btn btn-small"
            title="Редактировать сообщение"
            @click="removeQueued(item.id, true)"
          >
            Изменить
          </button>
          <button type="button" class="btn btn-small" title="Удалить из очереди" @click="removeQueued(item.id, false)">
            ×
          </button>
        </div>
      </div>
    </div>
  </div>
</template>
