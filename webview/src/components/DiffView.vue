<script setup lang="ts">
import { computed } from 'vue'

const props = defineProps<{ diff?: string | null; command?: string | null }>()

const lines = computed(() => {
  const diff = props.diff ?? ''
  if (!diff) return []
  return diff.split('\n').map((line) => ({
    text: line,
    kind: classify(line),
  }))
})

function classify(line: string): string {
  if (line.startsWith('+++') || line.startsWith('---') || line.startsWith('***') || line.startsWith('@@')) {
    return 'hunk'
  }
  if (line.startsWith('+')) return 'add'
  if (line.startsWith('-')) return 'del'
  return 'ctx'
}
</script>

<template>
  <div class="diff-view">
    <pre v-if="command" class="command-preview">{{ command }}</pre>
    <template v-else>
      <div v-if="lines.length" class="diff-lines">
        <div v-for="(line, index) in lines" :key="index" class="diff-line" :class="line.kind">{{ line.text }}</div>
      </div>
      <div v-else class="diff-empty">Нет предпросмотра</div>
    </template>
  </div>
</template>
