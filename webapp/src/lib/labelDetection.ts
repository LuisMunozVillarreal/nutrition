const sampleInterval = 2000
const maxSide = 960
const terms = [
  /\bnutrition(?:al)?\s+(?:facts|information)\b/i, /\bserving\s+size\b/i,
  /\bcalories\b/i, /\btotal\s+fat\b/i, /\bsaturat(?:ed|es)\b/i,
  /\bcarbohydrates?\b/i, /\bsugars?\b/i, /\bfib(?:er|re)\b/i,
  /\bproteins?\b/i, /\bsodium\b/i, /\bcholesterol\b/i, /\bdaily\s+value\b/i,
]

/** Samples the caller's camera; never takes ownership of the stream or shutter. */
export function startLabelDetection(
  video: HTMLVideoElement,
  onLabel: (likely: boolean) => void,
): () => void {
  const canvas = document.createElement('canvas')
  let stopped = false
  let worker: Worker | undefined
  let timer = setTimeout(sample, sampleInterval)

  function stop() {
    stopped = true
    clearTimeout(timer)
    worker?.terminate()
    worker = undefined
  }

  function unavailable() {
    if (stopped) return
    stop()
    onLabel(false)
  }

  function result({ data }: MessageEvent<string | null>) {
    if (stopped) return
    if (data === null) return unavailable()
    clearTimeout(timer)
    timer = setTimeout(sample, sampleInterval)
    onLabel(terms.filter(term => term.test(data)).length >= 2)
  }

  function sample() {
    const { videoWidth: width, videoHeight: height } = video
    if (document.hidden || video.readyState < 2 || !width || !height) {
      timer = setTimeout(sample, sampleInterval)
      return
    }
    try {
      const scale = Math.min(1, maxSide / Math.max(width, height))
      canvas.width = Math.round(width * scale)
      canvas.height = Math.round(height * scale)
      const ctx = canvas.getContext('2d', { willReadFrequently: true })
      if (!ctx) return unavailable()
      ctx.drawImage(video, 0, 0, canvas.width, canvas.height)
      const frame = ctx.getImageData(0, 0, canvas.width, canvas.height)
      if (!worker) {
        worker = new Worker('/label-ocr/worker.mjs', { type: 'module' })
        worker.onmessage = result
        worker.onerror = worker.onmessageerror = unavailable
      }
      worker.postMessage(frame, [frame.data.buffer])
      // A stalled asset load or recognition must not retain the worker forever.
      timer = setTimeout(unavailable, 30000)
    } catch {
      unavailable()
    }
  }
  return stop
}
