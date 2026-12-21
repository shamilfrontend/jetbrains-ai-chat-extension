<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { state, applyReview } from '../stores/chat'
import type { ReviewComment } from '../stores/chat'

const props = defineProps<{ messageId: string; comments: ReviewComment[] }>()

const selected = ref<number[]>(props.comments.map((_, index) => index))

watch(
  () => props.comments,
  (comments) => {
    selected.value = comments.map((_, index) => index)
  },
)

const applied = computed(() => state.appliedReviewMessages.includes(props.messageId))
const selectedCount = computed(() => selected.value.length)
const allSelected = computed(() => selectedCount.value === props.comments.length)

function toggle(index: number) {
  if (applied.value || state.running) return
  if (selected.value.includes(index)) {
    selected.value = selected.value.filter((i) => i !== index)
  } else {
    selected.value = [...selected.value, index].sort((a, b) => a - b)
  }
}

function toggleAll() {
  if (applied.value || state.running) return
  if (allSelected.value) {
    selected.value = []
  } else {
    selected.value = props.comments.map((_, index) => index)
  }
}

function applySelected() {
  if (applied.value || state.running || !selectedCount.value) return
  applyReview(props.messageId, selected.value)
}

function locationText(comment: ReviewComment): string {
  return comment.line != null ? `${comment.path}:${comment.line}` : comment.path
}
</script>

<template>
  <div v-if="comments.length" class="review-findings">
    <div class="review-findings-head">
      <span class="review-findings-title">Замечания review ({{ comments.length }})</span>
      <button
        class="btn btn-small btn-ghost"
        type="button"
        :disabled="applied || state.running"
        @click="toggleAll"
      >
        {{ allSelected ? 'Снять все' : 'Выбрать все' }}
      </button>
    </div>
    <div class="review-findings-list">
      <label
        v-for="(comment, index) in comments"
        :key="`${comment.path}:${comment.line ?? 0}:${index}`"
        class="review-finding"
        :class="{ selected: selected.includes(index), applied }"
      >
        <input
          type="checkbox"
          :checked="selected.includes(index)"
          :disabled="applied || state.running"
          @change="toggle(index)"
        />
        <div class="review-finding-body">
          <span class="review-finding-location">{{ locationText(comment) }}</span>
          <span class="review-finding-text">{{ comment.text }}</span>
        </div>
      </label>
    </div>
    <div class="review-findings-actions">
      <span v-if="applied" class="review-findings-applied">Применение замечаний запущено</span>
      <template v-else>
        <button
          class="btn btn-primary btn-small"
          type="button"
          :disabled="!selectedCount || state.running"
          @click="applySelected"
        >
          Применить выбранные ({{ selectedCount }})
        </button>
        <span v-if="state.running" class="review-findings-hint">Агент уже выполняется</span>
      </template>
    </div>
  </div>
</template>
