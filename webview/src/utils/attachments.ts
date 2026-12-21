import { attachImage, attachInline, isVisionModel } from '../stores/chat'

const MAX_TEXT_FILE_BYTES = 200_000
const MAX_IMAGE_SIDE = 1600
const IMAGE_QUALITY = 0.85

function isImageFile(file: File): boolean {
  return file.type.startsWith('image/')
}

export async function readImageAsResizedDataUrl(file: File): Promise<string | null> {
  try {
    const dataUrl = await new Promise<string>((resolve, reject) => {
      const reader = new FileReader()
      reader.onload = () => resolve(String(reader.result ?? ''))
      reader.onerror = () => reject(reader.error)
      reader.readAsDataURL(file)
    })
    if (!dataUrl) return null
    const img = await new Promise<HTMLImageElement>((resolve, reject) => {
      const image = new Image()
      image.onload = () => resolve(image)
      image.onerror = () => reject(new Error('image load failed'))
      image.src = dataUrl
    })
    const longest = Math.max(img.naturalWidth, img.naturalHeight)
    if (!longest) return dataUrl
    const scale = Math.min(1, MAX_IMAGE_SIDE / longest)
    const width = Math.max(1, Math.round(img.naturalWidth * scale))
    const height = Math.max(1, Math.round(img.naturalHeight * scale))
    const canvas = document.createElement('canvas')
    canvas.width = width
    canvas.height = height
    const ctx = canvas.getContext('2d')
    if (!ctx) return dataUrl
    ctx.drawImage(img, 0, 0, width, height)
    return canvas.toDataURL('image/jpeg', IMAGE_QUALITY)
  } catch {
    return null
  }
}

export async function attachImageFile(file: File): Promise<boolean> {
  const dataUrl = await readImageAsResizedDataUrl(file)
  if (!dataUrl) return false
  attachImage(file.name || 'image', 'image/jpeg', dataUrl)
  return true
}

export async function attachDroppedFile(file: File): Promise<void> {
  if (isImageFile(file)) {
    if (!isVisionModel()) return
    await attachImageFile(file)
    return
  }
  if (file.size > MAX_TEXT_FILE_BYTES) return
  try {
    const content = await file.text()
    if (content.includes('\u0000')) return
    attachInline('file', file.name, content, null, file.type)
  } catch {
    // ignore unreadable files
  }
}

export async function attachDroppedFiles(files: File[]): Promise<void> {
  for (const file of files) {
    await attachDroppedFile(file)
  }
}
