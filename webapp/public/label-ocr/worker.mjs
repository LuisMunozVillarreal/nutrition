import { createOCREngine } from './vendor/lib.js'

async function loadEngine() {
  const [ocr, model] = await Promise.all([
    createOCREngine(),
    fetch('./eng.traineddata').then(response => {
      if (!response.ok) throw new Error('OCR model unavailable')
      return response.arrayBuffer()
    }),
  ])
  ocr.loadModel(model)
  return ocr
}

let engine
self.onmessage = async ({ data: frame }) => {
  try {
    engine ??= loadEngine()
    const ocr = await engine
    ocr.loadImage(frame)
    self.postMessage(ocr.getText())
  } catch {
    self.postMessage(null)
  }
}
