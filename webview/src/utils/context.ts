import type { ChatAttachment, ChatMessage } from '../stores/chat'

export const IMAGE_TOKENS = 1000
export const MAX_IMAGE_TOKENS = 8192
export const RESERVE_COLOR = '#38BDF8'

export type ContextCategoryId = 'system' | 'tools' | 'mcp' | 'conversation'

export interface ContextCategoryMeta {
  id: ContextCategoryId
  label: string
  color: string
}

export const CONTEXT_USAGE_META: Record<ContextCategoryId, ContextCategoryMeta> = {
  system: { id: 'system', label: 'Системный промпт', color: '#9CA3AF' },
  tools: { id: 'tools', label: 'Определения инструментов', color: '#C4B5FD' },
  mcp: { id: 'mcp', label: 'MCP и динамические инструменты', color: '#F9A8D4' },
  conversation: { id: 'conversation', label: 'Диалог', color: '#FB923C' },
}

export function formatTokenCount(n: number): string {
  if (n >= 1_000_000) {
    const v = n / 1_000_000
    return `${v >= 10 ? Math.round(v) : v.toFixed(1).replace(/\.0$/, '')}M`
  }
  if (n >= 1_000) {
    const v = n / 1_000
    return `${v >= 10 ? Math.round(v) : v.toFixed(1).replace(/\.0$/, '')}K`
  }
  return String(n)
}

export function tokensForChars(chars: number): number {
  return chars <= 0 ? 0 : Math.ceil(chars / 4)
}

export function estimateTextTokens(text: string | null | undefined): number {
  return tokensForChars((text ?? '').length)
}

export function estimateImageTokens(dataUrl?: string | null): number {
  if (!dataUrl) return IMAGE_TOKENS
  return Math.max(IMAGE_TOKENS, Math.min(MAX_IMAGE_TOKENS, tokensForChars(dataUrl.length)))
}

export function estimateAttachmentTokens(attachment: ChatAttachment): number {
  if (attachment.kind === 'image') return estimateImageTokens(attachment.dataUrl)
  return estimateTextTokens(attachment.content ?? attachment.preview ?? '')
}

export function estimateDraftTokens(text: string, attachments: ChatAttachment[]): number {
  let total = estimateTextTokens(text)
  for (const attachment of attachments) {
    total += estimateAttachmentTokens(attachment)
  }
  return total
}

export function estimateMessagesTokens(messages: ChatMessage[]): number {
  let total = 0
  for (const message of messages) {
    if (message.role === 'user') {
      total += estimateTextTokens(message.content)
      const attachments = message.attachments ?? []
      if (attachments.length > 0) {
        for (const attachment of attachments) {
          total += estimateAttachmentTokens(attachment)
        }
      } else {
        total += estimateTextTokens(message.contextText)
      }
    } else if (message.role === 'assistant') {
      if (message.isError || message.pauseReason) continue
      total += estimateTextTokens(message.content)
      total += estimateTextTokens(message.reasoning)
      for (const call of message.toolCalls ?? []) {
        total += estimateTextTokens(call.arguments)
        total += estimateTextTokens(call.result)
        total += estimateTextTokens(call.exposedName)
      }
    } else if (message.role === 'context_summary' || message.role === 'restore_note') {
      total += estimateTextTokens(message.content)
    }
  }
  return total
}
