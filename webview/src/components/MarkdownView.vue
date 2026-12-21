<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { renderMarkdownWithBlocks } from '../utils/markdown'
import { copyText } from '../utils/clipboard'
import { sendToHost } from '../stores/chat'

const props = withDefaults(
  defineProps<{ content: string; allowApply?: boolean; streaming?: boolean }>(),
  {
    allowApply: true,
    streaming: false,
  },
)

const STREAM_RENDER_INTERVAL_MS = 150

const renderedSource = ref(props.content)
let streamTimer: number | undefined
let pendingSource: string | null = null

function cancelStreamTimer() {
  if (streamTimer !== undefined) {
    window.clearTimeout(streamTimer)
    streamTimer = undefined
  }
}

function scheduleStreamingRender(value: string) {
  pendingSource = value
  if (streamTimer !== undefined) return
  streamTimer = window.setTimeout(() => {
    streamTimer = undefined
    if (pendingSource !== null) {
      renderedSource.value = pendingSource
      pendingSource = null
    }
  }, STREAM_RENDER_INTERVAL_MS)
}

watch(
  () => props.content,
  (value) => {
    if (props.streaming) {
      scheduleStreamingRender(value)
    } else {
      cancelStreamTimer()
      pendingSource = null
      renderedSource.value = value
    }
  },
)

watch(
  () => props.streaming,
  (isStreaming) => {
    if (!isStreaming) {
      cancelStreamTimer()
      pendingSource = null
      renderedSource.value = props.content
    }
  },
)

onBeforeUnmount(cancelStreamTimer)

const result = computed(() =>
  renderMarkdownWithBlocks(renderedSource.value, props.allowApply, props.streaming),
)

const EXTERNAL_LINK_SCHEME = /^(https?:|mailto:)/i

function interceptExternalLink(event: MouseEvent): boolean {
  const target = event.target as HTMLElement | null
  if (!target) return false
  const anchor = target.closest('a[href]') as HTMLAnchorElement | null
  if (!anchor) return false
  const href = (anchor.getAttribute('href') ?? '').trim()
  event.preventDefault()
  if (EXTERNAL_LINK_SCHEME.test(href)) {
    sendToHost({ type: 'openExternal', url: href })
  }
  return true
}

function onAuxClick(event: MouseEvent) {
  interceptExternalLink(event)
}

function onClick(event: MouseEvent) {
  const target = event.target as HTMLElement | null
  if (!target) return
  if (interceptExternalLink(event)) return
  const applyBtn = target.closest('[data-apply-index]') as HTMLElement | null
  if (applyBtn) {
    const index = Number(applyBtn.dataset.applyIndex)
    const block = result.value.blocks[index]
    if (block) {
      sendToHost({ type: 'applyCode', code: block.code, language: block.language || null })
    }
    return
  }
  const openLink = target.closest('[data-open-path]') as HTMLElement | null
  if (openLink) {
    const path = openLink.dataset.openPath
    if (path) {
      const line = openLink.dataset.openLine ? Number(openLink.dataset.openLine) : null
      sendToHost({ type: 'openFile', path, line })
    }
    return
  }
  const urlLink = target.closest('[data-open-url]') as HTMLElement | null
  if (urlLink) {
    const url = (urlLink.dataset.openUrl ?? '').trim()
    if (EXTERNAL_LINK_SCHEME.test(url)) {
      sendToHost({ type: 'openExternal', url })
    }
    return
  }
  const copyBtn = target.closest('[data-copy-index]') as HTMLElement | null
  if (copyBtn) {
    const index = Number(copyBtn.dataset.copyIndex)
    const block = result.value.blocks[index]
    if (block) {
      void copyText(block.code)
      copyBtn.textContent = 'Скопировано'
      window.setTimeout(() => {
        copyBtn.textContent = 'Копировать'
      }, 1200)
    }
  }
}
</script>

<template>
  <div class="markdown" v-html="result.html" @click="onClick" @auxclick="onAuxClick"></div>
</template>
