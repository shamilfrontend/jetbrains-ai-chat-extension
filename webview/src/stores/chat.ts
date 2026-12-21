import { reactive } from 'vue'

export interface UiToolCall {
  id: string
  exposedName: string
  rawName: string
  serverId: string
  serverLabel: string
  arguments: string
  status: string
  result?: string | null
  approvalTitle?: string | null
  approvalDiff?: string | null
  approvalCommand?: string | null
  approvalState?: string | null
}

export interface ChatAttachment {
  id: string
  kind: string
  label: string
  path?: string | null
  content?: string | null
  preview?: string | null
  dataUrl?: string | null
  mediaType?: string | null
  isSelection?: boolean
  fromHeuristic?: boolean
}

export interface ReviewComment {
  path: string
  line?: number | null
  text: string
}

export interface ChangedFile {
  path: string
  status: 'added' | 'modified' | 'deleted'
  conflicted?: boolean
}

export interface ChatMessage {
  id: string
  role: 'user' | 'assistant' | 'context_summary' | 'restore_note'
  content: string
  reasoning?: string | null
  toolCalls: UiToolCall[]
  contextLabel?: string | null
  contextText?: string | null
  attachments?: ChatAttachment[]
  createdAt: number
  isError?: boolean
  promptTokens?: number | null
  completionTokens?: number | null
  autoResolvedModel?: string | null
  fallbackFromModel?: string | null
  durationMs?: number | null
  tokensPerSecond?: number | null
  pauseReason?: string | null
  checkpointId?: string | null
  useful?: boolean | null
  reviewComments?: ReviewComment[]
}

export interface QueuedMessage {
  id: string
  text: string
  mode: string
  model: string
  attachments: ChatAttachment[]
}

export interface ActivePlanState {
  planPath: string
  name: string
  overview: string
  status: string
  progressLabel?: string | null
  completedTodos?: number
  totalTodos?: number
}

export interface ChatSession {
  id: string
  title: string
  createdAt: number
  updatedAt: number
  mode: string
  provider?: string
  model: string
  messages: ChatMessage[]
  pinned?: boolean
  folderId?: string | null
  queued?: QueuedMessage[]
  activePlan?: ActivePlanState | null
  compactedAtMessageCount?: number
}

export interface SessionSummary {
  id: string
  title: string
  updatedAt: number
  pinned?: boolean
  folderId?: string | null
}

export interface ChatFolder {
  id: string
  name: string
  order: number
}

export interface ChatTab {
  id: string
  title: string
}

export interface SlashCommandInfo {
  name: string
  description: string
  builtin?: boolean
}

export interface ApprovalRequest {
  messageId: string
  toolCallId: string
  toolName: string
  serverLabel: string
  title: string
  diff?: string | null
  command?: string | null
  allowAlways?: boolean
  untrustedContent?: boolean
}

export interface Theme {
  bg: string
  elevated: string
  fg: string
  muted: string
  border: string
  accent: string
  accentFg: string
  codeBg: string
  isDark: boolean
}

export interface McpServerStatus {
  name: string
  connected: boolean
  toolCount: number
  error?: string | null
}

export interface McpStatus {
  ideConnected: boolean
  ideMessage: string
  servers: McpServerStatus[]
}

export interface AttachedContext {
  label: string
  path: string
  preview: string
  isSelection: boolean
}

export interface ModelReasoningCapabilities {
  canTurnOff: boolean
  efforts: string[]
  default: string | null
}

export interface ModelEntry {
  provider: string
  providerTitle: string
  model: string
  label: string
  key: string
}

export interface RestoreFilePreview {
  path: string
  action: string
}

export interface RestorePreview {
  messageId: string
  files: RestoreFilePreview[]
  conflicts: string[]
  noRollbackNote: string
}

export const MIN_CHAT_FONT_SIZE = 10
export const MAX_CHAT_FONT_SIZE = 20
export const MIN_CHAT_SCROLL_SPEED = 10
export const MAX_CHAT_SCROLL_SPEED = 150
export const AUTO_MODEL = 'auto'

const defaultTheme: Theme = {
  bg: '#1e1f22',
  elevated: '#2b2d30',
  fg: '#dfe1e5',
  muted: '#9da0a8',
  border: '#393b40',
  accent: '#60a5fa',
  accentFg: '#0b1220',
  codeBg: '#16181b',
  isDark: true,
}

export const state = reactive({
  ready: false,
  configured: true,
  projectKey: '',
  projectName: '',
  session: null as ChatSession | null,
  sessions: [] as SessionSummary[],
  folders: [] as ChatFolder[],
  openTabs: [] as ChatTab[],
  activeTabId: '',
  models: [] as ModelEntry[],
  commands: [] as SlashCommandInfo[],
  selectedModel: '',
  selectedProvider: '',
  theme: { ...defaultTheme } as Theme,
  mcp: { ideConnected: false, ideMessage: 'Проверка подключения к MCP Server JetBrains...', servers: [] } as McpStatus,
  running: false,
  status: { status: 'idle', message: '' },
  approvals: [] as ApprovalRequest[],
  attachedContext: null as AttachedContext | null,
  attachments: [] as ChatAttachment[],
  queue: [] as QueuedMessage[],
  restorable: [] as string[],
  changedFiles: [] as ChangedFile[],
  restorePreview: null as RestorePreview | null,
  appliedReviewMessages: [] as string[],
  error: '',
  maxRunTokens: 0,
  defaultContextWindow: 128000,
  contextWindows: {} as Record<string, number>,
  reasoningCapabilities: {} as Record<string, ModelReasoningCapabilities>,
  modelEfforts: {} as Record<string, string>,
  tokenCalibration: 1,
  contextOverheadTokens: 0,
  contextBreakdown: { systemTokens: 0, toolsTokens: 0, mcpTokens: 0 },
  reserveOutputTokens: 8192,
  reserveOutputTokensByModel: {} as Record<string, number>,
  autoContextWindow: 128000,
  modelVision: {} as Record<string, boolean>,
  fileSearch: { requestId: '', query: '', results: [] as string[] },
  draftPrefill: null as { text: string; seq: number } | null,
  chatFontSize: 13,
  chatScrollSpeed: 40,
  scrollTick: 0,
  streamStartTimes: {} as Record<string, number>,
})

/**
 * Сообщение, которое сейчас стримится в активном прогоне.
 * Единый источник истины для инлайн-индикатора в MessageBubble и нижней строки статуса в App.
 */
export function streamingAssistantMessage(): ChatMessage | null {
  if (!state.running || !state.session) return null
  const messages = state.session.messages
  const last = messages[messages.length - 1]
  if (!last || last.role !== 'assistant') return null
  if (last.isError || last.pauseReason) return null
  return last
}

export function sendToHost(payload: Record<string, unknown>) {
  const sender = window.__tcSend
  if (sender) {
    sender(JSON.stringify(payload))
  }
}

function applyTheme(theme: Partial<Theme>) {
  const merged = { ...defaultTheme, ...theme }
  state.theme = merged
  const root = document.documentElement.style
  root.setProperty('--bg', merged.bg)
  root.setProperty('--elevated', merged.elevated)
  root.setProperty('--fg', merged.fg)
  root.setProperty('--muted', merged.muted)
  root.setProperty('--border', merged.border)
  root.setProperty('--accent', merged.accent)
  root.setProperty('--accent-fg', merged.accentFg)
  root.setProperty('--code-bg', merged.codeBg)
  document.documentElement.dataset.theme = merged.isDark ? 'dark' : 'light'
}

function applyChatFontSize(size: number) {
  const clamped = Math.min(MAX_CHAT_FONT_SIZE, Math.max(MIN_CHAT_FONT_SIZE, Math.round(size || 13)))
  state.chatFontSize = clamped
  document.documentElement.style.setProperty('--chat-font-size', `${clamped}px`)
}

function applySettingsPayload(payload: any) {
  state.maxRunTokens = payload.maxRunTokens ?? state.maxRunTokens
  state.defaultContextWindow = payload.defaultContextWindow ?? state.defaultContextWindow
  if (payload.contextWindows && typeof payload.contextWindows === 'object') {
    state.contextWindows = { ...payload.contextWindows }
  }
  if (payload.reasoningCapabilities && typeof payload.reasoningCapabilities === 'object') {
    state.reasoningCapabilities = { ...payload.reasoningCapabilities }
  }
  if (payload.modelEfforts && typeof payload.modelEfforts === 'object') {
    state.modelEfforts = { ...payload.modelEfforts }
  }
  if (payload.tokenCalibration != null) {
    state.tokenCalibration = Number(payload.tokenCalibration) || 1
  }
  if (payload.contextOverheadTokens != null) {
    state.contextOverheadTokens = Number(payload.contextOverheadTokens) || 0
  }
  if (payload.contextBreakdown && typeof payload.contextBreakdown === 'object') {
    state.contextBreakdown = {
      systemTokens: Number(payload.contextBreakdown.systemTokens) || 0,
      toolsTokens: Number(payload.contextBreakdown.toolsTokens) || 0,
      mcpTokens: Number(payload.contextBreakdown.mcpTokens) || 0,
    }
  }
  if (payload.reserveOutputTokens != null) {
    state.reserveOutputTokens = Number(payload.reserveOutputTokens) || 0
  }
  if (payload.reserveOutputTokensByModel && typeof payload.reserveOutputTokensByModel === 'object') {
    state.reserveOutputTokensByModel = { ...payload.reserveOutputTokensByModel }
  }
  if (payload.autoContextWindow != null) {
    state.autoContextWindow = Number(payload.autoContextWindow) || state.autoContextWindow
  }
  if (payload.modelVision && typeof payload.modelVision === 'object') {
    state.modelVision = { ...payload.modelVision }
  }
  if (Array.isArray(payload.commands)) {
    state.commands = payload.commands
  }
  if (payload.chatFontSize != null) {
    applyChatFontSize(payload.chatFontSize)
  }
  if (payload.chatScrollSpeed != null) {
    const speed = Number(payload.chatScrollSpeed)
    state.chatScrollSpeed = Number.isFinite(speed)
      ? Math.min(MAX_CHAT_SCROLL_SPEED, Math.max(MIN_CHAT_SCROLL_SPEED, Math.round(speed)))
      : 40
  }
}

export function currentProvider(): string {
  return state.session?.provider || state.selectedProvider
}

export function modelKey(provider: string, model: string): string {
  return `${provider}/${model}`
}

export function currentModelKey(model?: string): string {
  const target = model ?? state.session?.model ?? state.selectedModel
  if (!target || target === AUTO_MODEL) return ''
  return modelKey(currentProvider(), target)
}

export function resolveContextWindow(model: string): number {
  if (model === AUTO_MODEL) {
    return state.autoContextWindow > 0 ? state.autoContextWindow : state.defaultContextWindow
  }
  const limit = state.contextWindows[currentModelKey(model)]
  return limit && limit > 0 ? limit : state.defaultContextWindow
}

export function resolveModelEffort(model: string): string | null {
  if (!model) return null
  const key = currentModelKey(model)
  const capabilities = state.reasoningCapabilities[key]
  if (!capabilities) return null
  const manual = state.modelEfforts[key]
  if (manual === 'off') return capabilities.canTurnOff ? 'off' : capabilities.default ?? null
  if (manual && capabilities.efforts.includes(manual)) return manual
  return capabilities.default ?? null
}

export function resolveReserveOutputTokens(model?: string): number {
  const target = model ?? state.session?.model ?? state.selectedModel
  if (!target || target === AUTO_MODEL) return state.reserveOutputTokens
  const reserve = state.reserveOutputTokensByModel[currentModelKey(target)]
  return typeof reserve === 'number' && reserve >= 0 ? reserve : state.reserveOutputTokens
}

export function isVisionModel(model?: string): boolean {
  const target = model ?? state.session?.model ?? state.selectedModel
  if (!target) return false
  if (target === AUTO_MODEL) {
    return Object.values(state.modelVision).some(Boolean)
  }
  return !!state.modelVision[currentModelKey(target)]
}

function sessionTitle(id: string): string {
  const summary = state.sessions.find((s) => s.id === id)
  return summary?.title || 'Новый чат'
}

function ensureTab(id: string, title?: string) {
  if (!id) return
  const existing = state.openTabs.find((tab) => tab.id === id)
  if (existing) {
    if (title) existing.title = title
  } else {
    state.openTabs.push({ id, title: title || sessionTitle(id) })
  }
  state.activeTabId = id
}

function syncTabTitles() {
  for (const tab of state.openTabs) {
    const summary = state.sessions.find((s) => s.id === tab.id)
    const title = summary?.title || (state.session?.id === tab.id ? state.session.title : '')
    if (title) tab.title = title
  }
  for (const tab of [...state.openTabs]) {
    if (!state.sessions.some((s) => s.id === tab.id) && state.session?.id !== tab.id) {
      state.openTabs = state.openTabs.filter((t) => t.id !== tab.id)
    }
  }
}

const pendingDeltas = new Map<string, { content: string; reasoning: string }>()
let rafHandle = 0

function flushDeltas() {
  rafHandle = 0
  if (!state.session) {
    pendingDeltas.clear()
    return
  }
  for (const [id, delta] of pendingDeltas) {
    const message = state.session.messages.find((m) => m.id === id)
    if (!message) continue
    if (delta.content) message.content += delta.content
    if (delta.reasoning) message.reasoning = (message.reasoning ?? '') + delta.reasoning
  }
  pendingDeltas.clear()
  state.scrollTick++
}

function scheduleDeltaFlush() {
  if (rafHandle) return
  if (typeof requestAnimationFrame === 'function') {
    rafHandle = requestAnimationFrame(flushDeltas)
  } else {
    rafHandle = window.setTimeout(flushDeltas, 16) as unknown as number
  }
}

function replaceMessage(message: ChatMessage) {
  if (!state.session) return
  flushDeltas()
  const index = state.session.messages.findIndex((m) => m.id === message.id)
  if (index >= 0) {
    state.session.messages[index] = message
  } else {
    state.session.messages.push(message)
  }
  state.scrollTick++
}

function updateToolCall(messageId: string, toolCall: UiToolCall) {
  if (!state.session) return
  const message = state.session.messages.find((m) => m.id === messageId)
  if (!message) return
  const index = message.toolCalls.findIndex((c) => c.id === toolCall.id)
  if (index >= 0) {
    message.toolCalls[index] = toolCall
  } else {
    message.toolCalls.push(toolCall)
  }
  state.scrollTick++
}

function applySessionPayload(payload: any) {
  state.session = payload.session ?? null
  state.selectedModel = payload.session?.model || state.selectedModel
  if (payload.session?.provider) state.selectedProvider = payload.session.provider
  state.approvals = []
  state.error = ''
  state.status = { status: 'idle', message: '' }
  if (Array.isArray(payload.restorable)) {
    state.restorable = payload.restorable
  }
  state.changedFiles = payload.changes ?? []
  state.queue = payload.session?.queued ?? state.queue
  if (state.session) {
    state.queue = state.session.queued ?? []
    ensureTab(state.session.id, state.session.title)
  }
  syncTabTitles()
  state.scrollTick++
}

/**
 * Полный сброс проектного состояния перед применением init.
 * Страховка на случай переиспользования страницы/браузера другим проектом.
 */
function resetProjectState() {
  pendingDeltas.clear()
  state.projectKey = ''
  state.projectName = ''
  state.session = null
  state.sessions = []
  state.folders = []
  state.openTabs = []
  state.activeTabId = ''
  state.approvals = []
  state.queue = []
  state.attachments = []
  state.restorable = []
  state.changedFiles = []
  state.restorePreview = null
  state.appliedReviewMessages = []
  state.draftPrefill = null
  state.attachedContext = null
  state.error = ''
  state.running = false
  state.status = { status: 'idle', message: '' }
  state.fileSearch = { requestId: '', query: '', results: [] }
  state.commands = []
  state.streamStartTimes = {}
}

export function handleHostEvent(type: string, payload: any) {
  switch (type) {
    case 'init': {
      resetProjectState()
      applyTheme(payload.theme ?? {})
      applySettingsPayload(payload)
      state.configured = payload.configured !== false
      state.projectKey = payload.projectKey ?? ''
      state.projectName = payload.projectName ?? ''
      state.session = payload.session ?? null
      state.sessions = payload.sessions ?? []
      state.folders = payload.folders ?? []
      state.restorable = payload.restorable ?? []
      state.changedFiles = payload.changes ?? []
      state.attachments = payload.attachments ?? []
      state.queue = payload.session?.queued ?? []
      state.models = payload.models ?? []
      state.commands = payload.commands ?? []
      state.selectedModel = payload.selectedModel ?? payload.session?.model ?? ''
      state.selectedProvider = payload.selectedProvider ?? payload.session?.provider ?? ''
      state.mcp = payload.mcp ?? state.mcp
      state.openTabs = []
      if (state.session) {
        ensureTab(state.session.id, state.session.title)
      }
      state.ready = true
      state.running = false
      state.approvals = []
      state.scrollTick++
      break
    }
    case 'theme': {
      applyTheme(payload ?? {})
      break
    }
    case 'session': {
      applySessionPayload(payload)
      state.queue = payload.session?.queued ?? []
      break
    }
    case 'sessions': {
      state.sessions = payload.sessions ?? []
      if (Array.isArray(payload.folders)) {
        state.folders = payload.folders
      }
      const currentSummary = state.sessions.find((s) => s.id === state.session?.id)
      if (currentSummary?.title && state.session) {
        state.session.title = currentSummary.title
      }
      syncTabTitles()
      break
    }
    case 'transcript': {
      flushDeltas()
      if (state.session && payload.messages) {
        state.session.messages = payload.messages as ChatMessage[]
        state.queue = state.session.queued ?? []
        state.scrollTick++
      }
      break
    }
    case 'attachmentsUpdated': {
      state.attachments = payload.attachments ?? []
      break
    }
    case 'queue': {
      state.queue = payload.queue ?? []
      if (state.session) state.session.queued = state.queue
      break
    }
    case 'restorable': {
      state.restorable = payload.ids ?? []
      state.changedFiles = payload.changes ?? []
      break
    }
    case 'restorePreview': {
      state.restorePreview = {
        messageId: payload.messageId ?? '',
        files: payload.files ?? [],
        conflicts: payload.conflicts ?? [],
        noRollbackNote: payload.noRollbackNote ?? '',
      }
      break
    }
    case 'restoreResult': {
      state.restorePreview = null
      break
    }
    case 'planState': {
      if (state.session) {
        state.session.activePlan = {
          planPath: payload.planPath ?? '',
          name: payload.name ?? '',
          overview: payload.overview ?? '',
          status: payload.status ?? 'ready',
          progressLabel: payload.progressLabel ?? null,
          completedTodos: payload.completedTodos ?? 0,
          totalTodos: payload.totalTodos ?? 0,
        }
      }
      break
    }
    case 'fileSearchResults': {
      state.fileSearch = {
        requestId: payload.requestId ?? '',
        query: payload.query ?? '',
        results: payload.results ?? [],
      }
      break
    }
    case 'draftPrefill': {
      state.draftPrefill = { text: payload.text ?? '', seq: Date.now() }
      break
    }
    case 'messageAdded': {
      if (state.session && payload.message) {
        flushDeltas()
        if (!state.session.messages.some((m: ChatMessage) => m.id === payload.message.id)) {
          state.session.messages.push(payload.message)
        }
        state.scrollTick++
      }
      break
    }
    case 'messageStarted': {
      if (state.session) {
        flushDeltas()
        if (!state.session.messages.some((m: ChatMessage) => m.id === payload.messageId)) {
          state.session.messages.push({
            id: payload.messageId,
            role: 'assistant',
            content: '',
            reasoning: '',
            toolCalls: [],
            createdAt: Date.now(),
            autoResolvedModel: payload.autoResolvedModel ?? null,
            fallbackFromModel: payload.fallbackFromModel ?? null,
          })
          state.streamStartTimes[payload.messageId] = Date.now()
        }
        state.scrollTick++
      }
      break
    }
    case 'messageDelta': {
      const id = payload.messageId
      if (!id) break
      const current = pendingDeltas.get(id) ?? { content: '', reasoning: '' }
      if (payload.contentDelta) current.content += payload.contentDelta
      if (payload.reasoningDelta) current.reasoning += payload.reasoningDelta
      pendingDeltas.set(id, current)
      scheduleDeltaFlush()
      break
    }
    case 'messageCompleted': {
      if (payload.message) {
        delete state.streamStartTimes[payload.messageId]
        replaceMessage(payload.message as ChatMessage)
      }
      break
    }
    case 'toolUpdate': {
      if (payload.messageId && payload.toolCall) {
        updateToolCall(payload.messageId, payload.toolCall as UiToolCall)
      }
      break
    }
    case 'approvalRequest': {
      const request: ApprovalRequest = {
        messageId: payload.messageId,
        toolCallId: payload.toolCallId,
        toolName: payload.toolName ?? '',
        serverLabel: payload.serverLabel ?? '',
        title: payload.title ?? 'Подтверждение действия',
        diff: payload.diff,
        command: payload.command,
        allowAlways: payload.allowAlways !== false,
        untrustedContent: !!payload.untrustedContent,
      }
      if (!state.approvals.some((a) => a.toolCallId === request.toolCallId)) {
        state.approvals.push(request)
      }
      state.scrollTick++
      break
    }
    case 'approvalResolved': {
      state.approvals = state.approvals.filter((a) => a.toolCallId !== payload.toolCallId)
      break
    }
    case 'approvalsCleared': {
      state.approvals = []
      break
    }
    case 'reviewApplied': {
      if (payload.messageId && !state.appliedReviewMessages.includes(payload.messageId)) {
        state.appliedReviewMessages.push(payload.messageId)
      }
      break
    }
    case 'contextAttached': {
      state.attachedContext = {
        label: payload.label ?? '',
        path: payload.path ?? '',
        preview: payload.preview ?? '',
        isSelection: !!payload.isSelection,
      }
      break
    }
    case 'contextCleared': {
      state.attachedContext = null
      break
    }
    case 'assistantStatus': {
      state.status = {
        status: payload.status ?? 'idle',
        message: payload.message ?? '',
      }
      break
    }
    case 'running': {
      state.running = !!payload.running
      if (!state.running) {
        state.status = { status: 'idle', message: '' }
        state.approvals = []
      }
      break
    }
    case 'error': {
      state.error = payload.message ?? 'Неизвестная ошибка'
      break
    }
    case 'mcpStatus': {
      state.mcp = {
        ideConnected: !!payload.ideConnected,
        ideMessage: payload.ideMessage ?? '',
        servers: payload.servers ?? [],
      }
      break
    }
    case 'models': {
      state.models = payload.models ?? []
      if (payload.selected) state.selectedModel = payload.selected
      if (payload.selectedProvider) {
        state.selectedProvider = payload.selectedProvider
        if (state.session) state.session.provider = payload.selectedProvider
      }
      if (state.session && !state.session.model && payload.selected) {
        state.session.model = payload.selected
      }
      applySettingsPayload(payload)
      break
    }
    case 'configured': {
      state.configured = payload.configured !== false
      break
    }
    case 'settings': {
      applySettingsPayload(payload)
      break
    }
    case 'windowBlur': {
      dismissOverlays()
      break
    }
    default:
      console.debug('Unhandled host event', type, payload)
  }
}

export const DISMISS_OVERLAYS_EVENT = 'tc-dismiss-overlays'

/** Просит компоненты закрыть открытые дропдауны, меню и поповеры. */
export function dismissOverlays() {
  window.dispatchEvent(new CustomEvent(DISMISS_OVERLAYS_EVENT))
}

export function sendUserMessage(text: string) {
  const trimmed = text.trim()
  if (!trimmed) return
  state.error = ''
  sendToHost({
    type: 'send',
    text: trimmed,
    mode: state.session?.mode ?? 'AGENT',
    model: state.session?.model || state.selectedModel,
    provider: currentProvider(),
  })
}

export function stopGeneration() {
  sendToHost({ type: 'stop' })
}

export function respondToApproval(toolCallId: string, decision: 'approve' | 'reject' | 'always') {
  state.approvals = state.approvals.filter((a) => a.toolCallId !== toolCallId)
  sendToHost({ type: 'approve', toolCallId, decision })
}

export function openApprovalDiff(toolCallId: string) {
  sendToHost({ type: 'openApprovalDiff', toolCallId })
}

export function attachCurrentContext() {
  state.error = ''
  sendToHost({ type: 'attachContext' })
}

export function clearAttachedContext() {
  sendToHost({ type: 'clearContext' })
}

export function removeAttachment(id: string) {
  sendToHost({ type: 'removeAttachment', id })
}

export function attachPath(path: string, isDirectory = false) {
  sendToHost({ type: 'attachPath', path, isDirectory })
}

export function attachInline(
  kind: string,
  label: string,
  content: string | null,
  dataUrl: string | null = null,
  mediaType: string | null = null,
) {
  sendToHost({ type: 'attachInline', kind, label, content, dataUrl, mediaType })
}

export function attachImage(name: string, mediaType: string | null, dataUrl: string) {
  sendToHost({ type: 'attachImage', name, mediaType, dataUrl })
}

export function pickFiles() {
  sendToHost({ type: 'pickFiles' })
}

let searchSeq = 0
export function searchFiles(query: string): string {
  const requestId = `s${++searchSeq}`
  sendToHost({ type: 'searchFiles', requestId, query })
  return requestId
}

export function setMessageUseful(messageId: string, useful: boolean) {
  if (state.session) {
    const message = state.session.messages.find((m) => m.id === messageId)
    if (message) message.useful = useful
  }
  sendToHost({ type: 'setMessageUseful', messageId, useful })
}

export function editMessage(messageId: string, text: string) {
  const trimmed = text.trim()
  if (!trimmed) return
  sendToHost({ type: 'editMessage', messageId, text: trimmed })
}

export function exportSession(format: 'md' | 'json') {
  sendToHost({ type: 'exportSession', format })
}

export function steerQueued(id: string) {
  sendToHost({ type: 'steerQueued', id })
}

export function removeQueued(id: string, toDraft: boolean) {
  sendToHost({ type: 'removeQueued', id, toDraft })
}

export function prepareRestore(messageId: string) {
  sendToHost({ type: 'prepareRestore', messageId })
}

export function applyRestore(messageId: string) {
  sendToHost({ type: 'applyRestore', messageId })
}

export function acceptChanges() {
  sendToHost({ type: 'acceptChanges' })
}

export function rejectChanges() {
  sendToHost({ type: 'rejectChanges' })
}

export function closeRestorePreview() {
  state.restorePreview = null
}

export function buildPlan() {
  sendToHost({ type: 'buildPlan' })
}

export function openPlan(path: string) {
  sendToHost({ type: 'openPlan', path })
}

export function reviewChanges() {
  sendToHost({ type: 'reviewChanges' })
}

export function applyReview(messageId: string, indices: number[]) {
  if (!indices.length) return
  sendToHost({ type: 'applyReview', messageId, indices })
}

export function openFile(path: string, line?: number | null) {
  sendToHost({ type: 'openFile', path, line: line ?? null })
}

export function openChangedFileDiff(path: string) {
  sendToHost({ type: 'openChangedFileDiff', path })
}

export function openExternal(url: string) {
  sendToHost({ type: 'openExternal', url })
}

export function applyCode(code: string, language: string | null) {
  sendToHost({ type: 'applyCode', code, language })
}

export function createFolder(name: string) {
  sendToHost({ type: 'createFolder', name })
}

export function renameFolder(id: string, name: string) {
  sendToHost({ type: 'renameFolder', id, name })
}

export function deleteFolder(id: string) {
  sendToHost({ type: 'deleteFolder', id })
}

export function setSessionFolder(sessionId: string, folderId: string | null) {
  sendToHost({ type: 'setSessionFolder', sessionId, folderId })
}

export function togglePin(sessionId: string) {
  sendToHost({ type: 'togglePin', sessionId })
}

export function newChat() {
  sendToHost({ type: 'newChat' })
}

export function openSession(id: string) {
  if (!id) return
  if (state.activeTabId === id && state.session?.id === id) return
  ensureTab(id)
  sendToHost({ type: 'loadSession', id })
}

export function loadSession(id: string) {
  openSession(id)
}

export function closeTab(id: string) {
  if (state.openTabs.length <= 1) return
  const index = state.openTabs.findIndex((tab) => tab.id === id)
  if (index < 0) return
  const wasActive = state.activeTabId === id
  state.openTabs = state.openTabs.filter((tab) => tab.id !== id)
  if (!wasActive) return

  const next = state.openTabs[index] ?? state.openTabs[index - 1]
  if (next) {
    state.activeTabId = next.id
    sendToHost({ type: 'loadSession', id: next.id })
  } else {
    state.activeTabId = ''
    sendToHost({ type: 'newChat' })
  }
}

export function moveTab(sourceId: string, targetId: string, before: boolean) {
  if (!sourceId || !targetId || sourceId === targetId) return
  const from = state.openTabs.findIndex((tab) => tab.id === sourceId)
  const to = state.openTabs.findIndex((tab) => tab.id === targetId)
  if (from < 0 || to < 0) return
  const next = [...state.openTabs]
  const [moved] = next.splice(from, 1)
  const targetIndex = next.findIndex((tab) => tab.id === targetId)
  next.splice(before ? targetIndex : targetIndex + 1, 0, moved)
  state.openTabs = next
}

export function deleteSession(id: string) {
  sendToHost({ type: 'deleteSession', id })
}

export function setMode(mode: string) {
  if (state.session) state.session.mode = mode
  sendToHost({ type: 'setMode', mode })
}

export function setModel(model: string, provider?: string) {
  const targetProvider = provider || currentProvider()
  state.selectedModel = model
  state.selectedProvider = targetProvider
  if (state.session) {
    state.session.model = model
    state.session.provider = targetProvider
  }
  sendToHost({ type: 'setModel', model, provider: targetProvider })
}

export function setModelEffort(model: string, effort: string | null, provider?: string) {
  if (!model) return
  const targetProvider = provider || currentProvider()
  const key = modelKey(targetProvider, model)
  if (effort == null) {
    delete state.modelEfforts[key]
  } else {
    state.modelEfforts[key] = effort
  }
  sendToHost({ type: 'setModelEffort', model, provider: targetProvider, effort })
}

export function openSettings() {
  sendToHost({ type: 'openSettings' })
}

export function dismissError() {
  state.error = ''
}

export function notifyReady() {
  sendToHost({ type: 'ready' })
}
