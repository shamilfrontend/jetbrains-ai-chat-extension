const WHEEL_PIXELS_PER_UNIT = 40

let pointerX = 0
let pointerY = 0
let pointerKnown = false

if (typeof window !== 'undefined') {
  window.addEventListener(
    'mousemove',
    (event) => {
      pointerX = event.clientX
      pointerY = event.clientY
      pointerKnown = true
    },
    { passive: true },
  )
}

function isScrollable(el: Element, horizontal: boolean): boolean {
  const style = getComputedStyle(el)
  if (horizontal) {
    return (style.overflowX === 'auto' || style.overflowX === 'scroll') && el.scrollWidth > el.clientWidth + 1
  }
  return (style.overflowY === 'auto' || style.overflowY === 'scroll') && el.scrollHeight > el.clientHeight + 1
}

function elementUnderPointer(x: number, y: number): Element | null {
  if (pointerKnown) {
    const tracked = document.elementFromPoint(pointerX, pointerY)
    if (tracked) return tracked
  }
  const direct = document.elementFromPoint(x, y)
  if (direct) return direct
  const dpr = window.devicePixelRatio || 1
  return dpr !== 1 ? document.elementFromPoint(x / dpr, y / dpr) : null
}

/**
 * Применяет прокрутку от колеса/трекпада, пришедшую из Swing (AWT MouseWheelEvent)
 * с полной точностью, без integer-округления JCEF. Скроллит ближайший прокручиваемый
 * элемент под курсором, остаток передаёт родителям (scroll chaining).
 */
export function applyWheelScroll(
  deltaXUnits: number,
  deltaYUnits: number,
  x: number,
  y: number,
  speedPercent: number,
) {
  const factor = WHEEL_PIXELS_PER_UNIT * (speedPercent / 100)
  let dx = deltaXUnits * factor
  let dy = deltaYUnits * factor
  if (!dx && !dy) return

  let el: Element | null = elementUnderPointer(x, y)
  while (el && el !== document.body && el !== document.documentElement) {
    if (dy !== 0 && isScrollable(el, false)) {
      const before = el.scrollTop
      el.scrollTop = before + dy
      dy -= el.scrollTop - before
      if (Math.abs(dy) < 0.5) dy = 0
    }
    if (dx !== 0 && isScrollable(el, true)) {
      const before = el.scrollLeft
      el.scrollLeft = before + dx
      dx -= el.scrollLeft - before
      if (Math.abs(dx) < 0.5) dx = 0
    }
    if (dy === 0 && dx === 0) return
    el = el.parentElement
  }
}
