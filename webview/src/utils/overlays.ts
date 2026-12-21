import { onBeforeUnmount, onMounted } from 'vue'
import { DISMISS_OVERLAYS_EVENT } from '../stores/chat'

export interface DismissOnOutsideOptions {
  /** Показывать ли сейчас оверлей; для закрытого хелпер ничего не делает. */
  isOpen: () => boolean
  /** Корни оверлея: триггер, меню, вынесенный в Teleport поповер. */
  roots: () => Array<Element | null | undefined>
  onDismiss: () => void
  closeOnEscape?: boolean
}

/**
 * Закрывает дропдаун/поповер при клике вне его корней, по Escape и по событию
 * от хоста (клик мимо webview). Слушает pointerdown в capture-фазе, чтобы
 * успеть до обработчиков внутри страницы.
 */
export function useDismissOnOutside(options: DismissOnOutsideOptions) {
  const onPointerDown = (event: PointerEvent) => {
    if (!options.isOpen()) return
    const target = event.target as Node | null
    if (!target) {
      options.onDismiss()
      return
    }
    for (const root of options.roots()) {
      if (root && (root === target || root.contains(target))) return
    }
    options.onDismiss()
  }

  const onKeyDown = (event: KeyboardEvent) => {
    if (event.key !== 'Escape') return
    if (options.closeOnEscape === false) return
    if (!options.isOpen()) return
    options.onDismiss()
  }

  const onHostDismiss = () => {
    if (options.isOpen()) options.onDismiss()
  }

  onMounted(() => {
    window.addEventListener('pointerdown', onPointerDown, true)
    window.addEventListener('keydown', onKeyDown)
    window.addEventListener(DISMISS_OVERLAYS_EVENT, onHostDismiss)
  })

  onBeforeUnmount(() => {
    window.removeEventListener('pointerdown', onPointerDown, true)
    window.removeEventListener('keydown', onKeyDown)
    window.removeEventListener(DISMISS_OVERLAYS_EVENT, onHostDismiss)
  })
}
