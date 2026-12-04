import { afterEach, beforeEach, expect, test, vi } from 'vitest'
import { startLabelDetection } from '../src/lib/labelDetection.ts'

let canvas, worker, video, onLabel
const sample = () => vi.advanceTimersToNextTimer()

beforeEach(() => {
  vi.useFakeTimers()
  const ctx = { drawImage: vi.fn(), getImageData: () => ({ data: new Uint8ClampedArray(4) }) }
  canvas = { getContext: () => ctx }
  worker = { postMessage: vi.fn(), terminate: vi.fn() }
  video = { readyState: 4, videoWidth: 1920, videoHeight: 1080 }
  onLabel = vi.fn()
  vi.stubGlobal('document', { createElement: () => canvas })
  vi.stubGlobal('Worker', class { constructor() { return worker } })
})
afterEach(() => { vi.useRealTimers(); vi.unstubAllGlobals() })

test('cleanup suppresses queued results and ends inference without stopping the camera', () => {
  const stop = startLabelDetection(video, onLabel)
  sample()
  const queued = worker.onmessage
  const lateError = worker.onerror
  vi.advanceTimersByTime(6000)
  expect(worker.postMessage).toHaveBeenCalledTimes(1)
  expect([canvas.width, canvas.height]).toEqual([960, 540])
  stop(); stop()
  queued({ data: 'Calories Protein' })
  lateError()
  expect(onLabel).not.toHaveBeenCalled()
  expect(worker.terminate).toHaveBeenCalledTimes(1)
  expect(vi.getTimerCount()).toBe(0)
})

test('waits for decoded visible frames before loading OCR, then samples again after a miss', () => {
  video.readyState = 1
  startLabelDetection(video, onLabel)
  sample()
  video.readyState = 4
  document.hidden = true
  sample()
  document.hidden = false
  expect(worker.postMessage).not.toHaveBeenCalled()
  sample()
  worker.onmessage({ data: 'PROTEIN protein' })
  expect(onLabel).toHaveBeenLastCalledWith(false)
  sample()
  worker.onmessage({ data: 'Calories 100\nProtein 7g' })
  expect(onLabel).toHaveBeenLastCalledWith(true)
  expect(worker.postMessage).toHaveBeenCalledTimes(2)
})

test.each(['missing Worker', 'no canvas context', 'worker error', 'OCR error', 'timeout'])(
  '%s disables hints without disabling the shutter or retrying broken OCR', failure => {
    if (failure === 'missing Worker') vi.stubGlobal('Worker', undefined)
    if (failure === 'no canvas context') canvas.getContext = () => null
    startLabelDetection(video, onLabel)
    sample()
    if (failure === 'worker error') worker.onerror()
    if (failure === 'OCR error') worker.onmessage({ data: null })
    vi.advanceTimersByTime(60000)
    expect(onLabel.mock.calls).toEqual([[false]])
    expect(vi.getTimerCount()).toBe(0)
    if (failure === 'OCR error') expect(worker.postMessage).toHaveBeenCalledTimes(1)
    expect(video.readyState).toBe(4)
  },
)

test('stopping before the first sample never starts OCR', () => {
  const stop = startLabelDetection(video, onLabel)
  stop()
  vi.advanceTimersByTime(60000)
  expect(worker.postMessage).not.toHaveBeenCalled()
  expect(onLabel).not.toHaveBeenCalled()
})
