<script setup lang="ts">
import type { ChatAttachment } from '../stores/chat'
import { removeAttachment } from '../stores/chat'

defineProps<{ attachments: ChatAttachment[] }>()

function kindLabel(kind: string): string {
  if (kind === 'image') return 'IMG'
  if (kind === 'folder') return 'DIR'
  if (kind === 'selection') return 'SEL'
  if (kind === 'snippet') return 'TXT'
  return 'FILE'
}
</script>

<template>
  <div v-if="attachments.length" class="attachment-chips">
    <div
      v-for="attachment in attachments"
      :key="attachment.id"
      class="attachment-chip"
      :title="attachment.path || attachment.label"
    >
      <img
        v-if="attachment.kind === 'image' && attachment.dataUrl"
        :src="attachment.dataUrl"
        class="attachment-thumb"
        :alt="attachment.label"
      />
      <template v-else>
        <span class="attachment-kind">{{ kindLabel(attachment.kind) }}</span>
        <div class="attachment-chip-text">
          <div class="attachment-chip-label">{{ attachment.label }}</div>
          <div v-if="attachment.preview" class="attachment-chip-preview">
            {{ attachment.preview.split('\n')[0]?.slice(0, 80) }}
          </div>
        </div>
      </template>
      <button
        class="context-chip-close"
        type="button"
        title="Убрать вложение"
        @click="removeAttachment(attachment.id)"
      >
        ×
      </button>
    </div>
  </div>
</template>
