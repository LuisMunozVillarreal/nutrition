// @vitest-environment jsdom
import assert from 'node:assert/strict'
import React from 'react'
import { act, cleanup, fireEvent, render } from '@testing-library/react'
import { afterEach, test, vi } from 'vitest'
import ScanPage from '../src/app/scan/page.tsx'

const { request, push } = vi.hoisted(() => ({ request: vi.fn(), push: vi.fn() }))
const { labelDetection, stopLabels } = vi.hoisted(() => {
  const stopLabels = vi.fn()
  return { labelDetection: vi.fn(() => stopLabels), stopLabels }
})
vi.mock('@/lib/labelDetection', () => ({ startLabelDetection: labelDetection }))
let staff = true
let params = new URLSearchParams('mode=product')
const router = { push }
vi.mock('next/navigation', () => ({ useRouter: () => router, useSearchParams: () => params }))
let email = 'staff@example.com'
const session = () => ({ user: { isStaff: staff, email } })
vi.mock('next-auth/react', () => ({ getSession: async () => session(), useSession: () => ({ status: 'authenticated', data: session() }) }))
vi.mock('@/lib/graphql', () => ({ gql: String.raw, graphqlRequest: request }))
afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  labelDetection.mockClear()
  stopLabels.mockClear()
  request.mockReset()
  push.mockReset()
  staff = true
  email = 'staff@example.com'
  params = new URLSearchParams('mode=product')
})

async function click(view, name) {
  await act(async () => fireEvent.click(view.getByRole('button', { name })))
}
function camera(stream) {
  const getUserMedia = vi.fn(async () => stream)
  vi.stubGlobal('navigator', { mediaDevices: { getUserMedia } })
  vi.spyOn(HTMLMediaElement.prototype, 'play').mockResolvedValue()
  return getUserMedia
}

test('staff see a shutter and both detectors on one live camera without switching views', async () => {
  const stop = vi.fn()
  const getUserMedia = camera({ getTracks: () => [{ stop }] })
  const detect = vi.fn(() => new Promise(() => {}))
  vi.stubGlobal('BarcodeDetector', class { detect = detect })
  const view = render(React.createElement(ScanPage))
  await act(async () => {})
  assert.equal(view.queryByRole('button', { name: 'Take photo' })?.disabled, false)
  assert.equal(view.container.querySelectorAll('video').length, 1)
  const video = view.container.querySelector('video')
  assert.equal(getUserMedia.mock.calls.length, 1)
  assert.equal(detect.mock.calls[0][0] === video, true)
  assert.equal(labelDetection.mock.calls[0][0] === video, true)
  const report = labelDetection.mock.calls[0][1]
  await act(async () => report(true))
  assert.match(view.container.textContent, /Label detected/i)
  await act(async () => report(false))
  assert.doesNotMatch(view.container.textContent, /Label detected/i)
  assert.equal(view.queryByRole('button', { name: /Capture label|Back to barcode/ }) === null, true)
  assert.equal(request.mock.calls.length, 0)
  staff = false
  await act(async () => view.rerender(React.createElement(ScanPage)))
  await act(async () => report(true))
  assert.equal(stop.mock.calls.length, 1)
  assert.equal(stopLabels.mock.calls.length, 1)
  assert.equal(labelDetection.mock.calls.length, 1)
  assert.equal(view.queryByRole('button', { name: 'Take photo' }) === null, true)
  assert.doesNotMatch(view.container.textContent, /Label detected/i)
})

function stillCamera() {
  const stop = vi.fn()
  camera({ getTracks: () => [{ stop }] })
  vi.spyOn(HTMLVideoElement.prototype, 'videoWidth', 'get').mockReturnValue(640)
  vi.spyOn(HTMLVideoElement.prototype, 'videoHeight', 'get').mockReturnValue(480)
  vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue({ drawImage: vi.fn(), fillRect: vi.fn() })
  let frame = 0
  vi.spyOn(HTMLCanvasElement.prototype, 'toBlob').mockImplementation(callback => {
    // A different JPEG header and trailing frame ID for each shutter press.
    callback(new Blob([new Uint8Array([255,216,255,192,0,17,8,1,224,2,128,++frame])], { type: 'image/jpeg' }))
  })
  class PreviewURL extends URL {
    static createObjectURL = vi.fn(() => `blob:frame-${frame}`)
    static revokeObjectURL = vi.fn()
  }
  vi.stubGlobal('URL', PreviewURL)
  return stop
}

test('a staff camera without native barcode support opens once under StrictMode', async () => {
  const getUserMedia = camera({ getTracks: () => [] })
  const view = render(React.createElement(React.StrictMode, null, React.createElement(ScanPage)))
  await act(async () => {})
  assert.equal(getUserMedia.mock.calls.length, 1)
  assert.equal(view.getByRole('button', { name: 'Take photo' }).disabled, false)
  assert.equal(labelDetection.mock.calls.length, 1)
  assert.match(view.container.textContent, /Automatic barcode scanning is unavailable/)
})

test('preview, retake and remove selected stills without sending frames', async () => {
  stillCamera()
  const view = render(React.createElement(ScanPage))
  await act(async () => {})
  for (let count = 0; count < 4; count++) await click(view, 'Take photo')
  assert.equal(view.getByRole('button', { name: 'Take photo' }).disabled, true)
  const previews = () => view.getAllByRole('img').map(img => img.getAttribute('src'))
  assert.deepEqual(previews(), ['blob:frame-1', 'blob:frame-2', 'blob:frame-3', 'blob:frame-4'])
  await click(view, 'Retake photo 2')
  assert.deepEqual(previews(), ['blob:frame-1', 'blob:frame-5', 'blob:frame-3', 'blob:frame-4'])
  await click(view, 'Remove photo 3')
  assert.deepEqual(previews(), ['blob:frame-1', 'blob:frame-5', 'blob:frame-4'])
  assert.equal(view.getByRole('button', { name: 'Take photo' }).disabled, false)
  assert.equal(request.mock.calls.length, 0)
  await click(view, 'Discard photos')
  assert.deepEqual(URL.revokeObjectURL.mock.calls.flat().sort(), [1,2,3,4,5].map(n => `blob:frame-${n}`))
})

// Exercise actual capture, compression, GraphQL operation, handoff and product form.
// Stand in only for browser hardware/codecs, the network and the Next router.
function codecs() {
  vi.stubGlobal('createImageBitmap', vi.fn(async file => {
    const bytes = new Uint8Array(await file.arrayBuffer())
    return { width: bytes.at(-1), height: 1, close: vi.fn() }
  }))
  vi.spyOn(HTMLCanvasElement.prototype, 'toDataURL').mockImplementation(function () {
    return encoded(this.width)
  })
}
const encoded = id => `data:image/jpeg;base64,${btoa(String(id))}`
const extracted = { name: 'Tea', size: 20, sizeUnit: 'g', numServings: 2, nutritionalInfoSize: 100, nutritionalInfoUnit: 'g', energyKcal: 0, proteinG: 0, carbsG: 1, fatG: 0 }
const response = { extractProductLabel: { draftJson: JSON.stringify(extracted) } }

test.each(['product', 'intake'])('read selected stills into an editable %s draft', async mode => {
  const ProductPage = (await import('../src/app/products/new/page.tsx')).default
  const stop = stillCamera()
  codecs()
  params = new URLSearchParams({ mode, dayDate: '2026-01-01', intakeMeal: 'lunch', intakeNumServings: '3' })
  request.mockImplementation(async operation => {
    if (operation.includes('MostUsedFoods')) return { mostUsedFoods: [] }
    if (operation.includes('FoodProductByBarcode')) return { foodProductByBarcode: { product: null, openFoodFacts: null } }
    if (operation.includes('ExtractProductLabel')) return response
    if (operation.includes('foodProductByBarcode')) return { foodProductByBarcode: { product: null } }
    assert.match(operation, /CreateFoodProduct/)
    return { createFoodProduct: { id: 'tea' } }
  })
  const view = render(React.createElement(ScanPage))
  if (mode === 'intake') {
    await act(async () => {})
    await click(view, 'Type barcode instead')
    fireEvent.change(view.getByLabelText('Barcode'), { target: { value: '00123' } })
    await click(view, 'Look up')
    assert.match(view.container.textContent, /No product found for barcode 00123/)
  }
  await act(async () => {})
  assert.equal(view.getByRole('button', { name: 'Read labels' }).disabled, true)
  await click(view, 'Take photo')
  await click(view, 'Take photo')
  await click(view, 'Take photo')
  await click(view, 'Remove photo 2')
  await click(view, 'Retake photo 1')
  assert.equal(request.mock.calls.some(([op]) => op.includes('ExtractProductLabel')), false)
  await click(view, 'Read labels')
  await vi.waitFor(() => assert.equal(push.mock.calls.length, 1))
  assert.deepEqual(request.mock.calls.filter(([op]) => op.includes('ExtractProductLabel')).map(([, vars]) => vars), [{ photos: [encoded(4), encoded(3)] }])
  assert.equal(stop.mock.calls.length, 1)
  const route = new URL(push.mock.lastCall[0], 'https://example.com')
  assert.equal(route.pathname, '/products/new')
  params = route.searchParams
  const { capturedLabel, ...context } = Object.fromEntries(params)
  assert.ok(capturedLabel)
  assert.deepEqual(context, mode === 'product' ? { fromBarcodeScan: '1' } : {
    fromBarcodeScan: '1', fromMealLog: '1', barcode: '00123', intakeMeal: 'lunch', intakeNumServings: '3', intakeDayDate: '2026-01-01',
  })
  await act(async () => view.rerender(React.createElement(ProductPage)))
  assert.deepEqual(view.getAllByRole('img').map(img => img.getAttribute('src')), [encoded(4), encoded(3)])
  const name = view.getByTestId('field-name')
  assert.equal(name.value, 'Tea')
  fireEvent.change(name, { target: { value: 'Mint tea' } })
  await click(view, 'Save')
  assert.equal(request.mock.lastCall[1].name, 'Mint tea')
  assert.equal(request.mock.lastCall[1].barcode, mode === 'product' ? null : '00123')
  assert.equal(navigator.mediaDevices.getUserMedia.mock.calls.length, 1)
  assert.equal(push.mock.lastCall[0], mode === 'product' ? '/products' : '/intakes/new?dayDate=2026-01-01&productId=tea&intakeMeal=lunch&intakeNumServings=3')
})

test('when camera access is denied staff can choose existing label files without inventing a barcode', async () => {
  camera(null).mockRejectedValue(new Error('permission denied'))
  const view = render(React.createElement(ScanPage))
  await act(async () => {})
  assert.match(view.getByRole('alert').textContent, /camera permissions/i)
  await click(view, 'Choose label photos instead')
  const route = new URL(push.mock.lastCall[0], 'https://example.com')
  assert.equal(route.pathname, '/products/new')
  assert.deepEqual(Object.fromEntries(route.searchParams), { labelPhotos: '1', fromBarcodeScan: '1' })
})

test('taking a photo overrides an in-flight automatic meal lookup and retains its barcode', async () => {
  const stop = stillCamera()
  codecs()
  params = new URLSearchParams('mode=intake&dayId=4')
  vi.stubGlobal('BarcodeDetector', class { async detect() { return [{ rawValue: '000123' }] } })
  let finishLookup
  request.mockImplementation(async operation => {
    if (operation.includes('MostUsedFoods')) return { mostUsedFoods: [] }
    if (operation.includes('FoodProductByBarcode')) return new Promise(resolve => { finishLookup = resolve })
    return response
  })
  const view = render(React.createElement(ScanPage))
  await act(async () => {})
  await click(view, 'Take photo')
  await act(async () => finishLookup({ foodProductByBarcode: { product: { id: 'old' } } }))
  assert.equal(push.mock.calls.length, 0)
  assert.equal(view.getAllByRole('img').length, 1)
  await click(view, 'Read labels')
  assert.equal(push.mock.calls.length, 1)
  assert.equal(new URL(push.mock.lastCall[0], 'https://example.com').searchParams.get('barcode'), '000123')
  assert.equal(stop.mock.calls.length, 1)
})

test.each(['back', 'context', 'account', 'permission', 'unmount'])('late extraction cannot store or navigate after %s', async reason => {
  const stop = stillCamera()
  codecs()
  const store = vi.spyOn(await import('@/lib/captured-label-draft'), 'storeCapturedLabel')
  let finish
  request.mockImplementation(op => op.includes('ExtractProductLabel')
    ? new Promise(resolve => { finish = resolve }) : Promise.resolve({ mostUsedFoods: [] }))
  const view = render(React.createElement(ScanPage))
  await act(async () => {})
  await click(view, 'Take photo')
  await click(view, 'Read labels')
  assert.equal(typeof finish, 'function')
  assert.equal(stop.mock.calls.length, 0)
  if (reason === 'back') await click(view, 'Discard photos')
  else if (reason === 'unmount') view.unmount()
  else {
    if (reason === 'context') params = new URLSearchParams('mode=intake&dayId=7')
    if (reason === 'account') email = 'other@example.com'
    if (reason === 'permission') staff = false
    await act(async () => view.rerender(React.createElement(ScanPage)))
  }
  await act(async () => finish(response))
  assert.equal(store.mock.calls.length, 0)
  assert.equal(push.mock.calls.length, 0)
})

test.each(['no frame', 'encoder unavailable'])('a snapshot failure keeps prior selections: %s', async failure => {
  stillCamera()
  const view = render(React.createElement(ScanPage))
  await act(async () => {})
  await click(view, 'Take photo')
  if (failure === 'no frame') vi.spyOn(HTMLVideoElement.prototype, 'videoWidth', 'get').mockReturnValue(0)
  else HTMLCanvasElement.prototype.toBlob.mockImplementationOnce(callback => callback(null))
  await click(view, 'Retake photo 1')
  assert.match(view.getByRole('alert').textContent, /Could not take/)
  assert.equal(view.getByRole('img').getAttribute('src'), 'blob:frame-1')
})

test.each(['JPEG', 'failure'])('leaving during snapshot ignores a late %s', async outcome => {
  stillCamera()
  let finish
  HTMLCanvasElement.prototype.toBlob.mockImplementationOnce(callback => { finish = callback })
  const view = render(React.createElement(ScanPage))
  await act(async () => {})
  await click(view, 'Take photo')
  await click(view, 'Discard photos')
  await act(async () => {})
  await act(async () => finish(outcome === 'JPEG' ? new Blob(['frame']) : null))
  assert.equal(URL.createObjectURL.mock.calls.length, 0)
  assert.equal(view.queryAllByRole('alert').length, 0)
  assert.equal(view.getByRole('button', { name: 'Take photo' }).disabled, false)
})

test.each([false, true])('failed extraction leaves the selection available for retry unless cancelled: %s', async cancel => {
  stillCamera()
  codecs()
  let reject
  request.mockImplementationOnce(() => new Promise((_, fail) => { reject = fail })).mockResolvedValueOnce(response)
  const view = render(React.createElement(ScanPage))
  await act(async () => {})
  await click(view, 'Take photo')
  await click(view, 'Read labels')
  if (cancel) await click(view, 'Discard photos')
  await act(async () => reject(new Error('offline')))
  assert.equal(push.mock.calls.length, 0)
  if (cancel) assert.equal(view.queryAllByRole('alert').length, 0)
  else {
    assert.match(view.getByRole('alert').textContent, /Could not read/)
    assert.equal(view.getAllByRole('img').length, 1)
    await click(view, 'Read labels')
    assert.deepEqual(request.mock.calls[1][1], request.mock.calls[0][1])
    assert.equal(push.mock.calls.length, 1)
  }
})

test('leaving before camera permission resolves releases the late stream without attaching it', async () => {
  const stop = vi.fn()
  let permit
  camera(null).mockImplementationOnce(() => new Promise(resolve => { permit = resolve }))
  const view = render(React.createElement(ScanPage))
  await act(async () => {})
  const video = view.container.querySelector('video')
  view.unmount()
  await act(async () => permit({ getTracks: () => [{ stop }] }))
  assert.equal(stop.mock.calls.length, 1)
  assert.ok(!video.srcObject)
})

test('discard during JPEG conversion never sends the stale photos', async () => {
  stillCamera()
  codecs()
  let finish
  createImageBitmap.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
  const view = render(React.createElement(ScanPage))
  await act(async () => {})
  await click(view, 'Take photo')
  await click(view, 'Read labels')
  await click(view, 'Discard photos')
  await act(async () => finish({ width: 1, height: 1, close: vi.fn() }))
  assert.equal(request.mock.calls.length, 0)
  assert.equal(push.mock.calls.length, 0)
})

test('a barcode arriving after the shutter cannot displace a photo', async () => {
  const stop = stillCamera()
  let detect
  vi.stubGlobal('BarcodeDetector', class { detect() { return new Promise(resolve => { detect = resolve }) } })
  const view = render(React.createElement(ScanPage))
  await act(async () => {})
  await click(view, 'Take photo')
  assert.equal(stop.mock.calls.length, 0)
  await act(async () => detect([{ rawValue: '00123' }]))
  assert.equal(view.getAllByRole('img').length, 1)
  assert.equal(request.mock.calls.length, 0)
  assert.equal(push.mock.calls.length, 0)
})
