import { createApp } from 'vue'
import App from './App.vue'
import './style.css'
import { handleHostEvent, dismissOverlays, state } from './stores/chat'
import { applyWheelScroll } from './utils/wheelScroll'

declare global {
  interface Window {
    __tcSend?: (payload: string) => void
    __tcReceive?: (payload: string) => void
    __tcWheel?: (deltaX: number, deltaY: number, x: number, y: number) => void
  }
}

window.__tcWheel = (deltaX: number, deltaY: number, x: number, y: number) => {
  applyWheelScroll(deltaX, deltaY, x, y, state.chatScrollSpeed)
}

window.__tcReceive = (raw: string) => {
  try {
    const event = JSON.parse(raw)
    handleHostEvent(event.type, event.payload ?? {})
  } catch (error) {
    console.error('Failed to parse host event', error, raw)
  }
}

window.addEventListener('blur', () => dismissOverlays())

createApp(App).mount('#app')
