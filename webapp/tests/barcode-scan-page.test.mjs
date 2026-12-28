import assert from 'node:assert/strict'
import { afterEach, test, vi } from 'vitest'
import React, { act } from 'react'
import { JSDOM } from 'jsdom'

const dom = new JSDOM('<!doctype html><html><body></body></html>', {
  url: 'http://localhost/',
})
const NativeURL = globalThis.URL
for (const key of [
  'window',
  'document',
  'navigator',
  'HTMLElement',
  'Node',
  'Event',
  'MouseEvent',
  'getComputedStyle',
]) {
  Object.defineProperty(globalThis, key, {
    configurable: true,
    value: dom.window[key],
  })
}
globalThis.URL = class TestURL extends NativeURL {
  constructor(url, base) {
    super(url, base ?? 'http://localhost/')
  }
}
globalThis.requestAnimationFrame = (callback) =>
  setTimeout(() => callback(Date.now()), 0)
globalThis.cancelAnimationFrame = (handle) => clearTimeout(handle)
Object.defineProperty(document, 'hidden', { configurable: true, value: false })
globalThis.IS_REACT_ACT_ENVIRONMENT = true

// Imported after the DOM globals are installed, mirroring the repo's
// component test setup; a static import evaluates the library too early.
const rtl = await import('@testing-library/react')
const { act, fireEvent, render } = rtl.default ?? rtl

let push = vi.fn()
let session = { user: { isStaff: true } }
let graphqlImpl = async () => ({})
let graphqlCalls = []
let supported = false
let detector = null
let cameraResult = null
let cameraImpl = async () => cameraResult
let scanResult = null
let scanSignals = []
let stopCalls = []
let detectorCreateCalls = 0
let cameraStartCalls = 0
let frozenFrame = false
let captureCalls = []
let scanSearchParams = new URLSearchParams()
const router = { push }

vi.doMock('next/navigation', () => ({
  useRouter: () => router,
  useSearchParams: () => scanSearchParams,
}))
vi.doMock('next-auth/react', () => ({ useSession: () => ({ data: session }) }))
vi.doMock('next/link', () => ({
  default: ({ href, children, ...props }) =>
    React.createElement('a', { href, ...props }, children),
}))
vi.doMock('@/lib/graphql', () => ({
  gql: (parts, ...values) => String.raw({ raw: parts }, ...values),
  graphqlRequest: async (...args) => {
    graphqlCalls.push(args)
    return graphqlImpl(...args)
  },
}))
vi.doMock('@/lib/barcodeScanner', () => ({
  isBarcodeDetectorSupported: () => supported,
  createBarcodeDetector: async () => {
    detectorCreateCalls += 1
    return detector
  },
  startCameraStream: async (...args) => {
    cameraStartCalls += 1
    return cameraImpl(...args)
  },
  stopCameraStream: (stream) => {
    if (stream) stopCalls.push(stream)
  },
  captureVideoFrame: (...args) => {
    captureCalls.push(args)
    return frozenFrame
  },
  readBarcodeFromVideo: async (_video, _detector, signal) => {
    scanSignals.push(signal)
    return scanResult
  },
}))

let mountedView

async function mount() {
  const { default: Page } = await import('../src/app/scan/page.tsx')
  await act(async () => { mountedView = render(React.createElement(Page)) })
  return mountedView.container
}

async function settle(check) {
  let lastError
  for (let attempt = 0; attempt < 30; attempt += 1) {
    await act(async () => {
      await new Promise((resolve) => setImmediate(resolve))
    })
    try {
      check()
      return
    } catch (error) {
      lastError = error
    }
  }
  throw lastError
}

function buttonByText(container, text) {
  return [...container.querySelectorAll('button')].find((button) =>
    button.textContent.includes(text),
  )
}

afterEach(async () => {
  if (mountedView) await act(async () => { mountedView.unmount() })
  mountedView = undefined
  push.mockClear()
  session = { user: { isStaff: true } }
  graphqlCalls = []
  graphqlImpl = async () => ({})
  supported = false
  detector = null
  cameraResult = null
  cameraImpl = async () => cameraResult
  scanResult = null
  scanSignals = []
  stopCalls = []
  detectorCreateCalls = 0
  cameraStartCalls = 0
  frozenFrame = false
  captureCalls = []
  scanSearchParams = new URLSearchParams()
  vi.restoreAllMocks()
})

test('intake search focuses immediately and filters products by brand and name', async () => {
  session = { user: { isStaff: false } }
  scanSearchParams = new URLSearchParams('mode=intake&dayId=7&intakeMeal=dinner&intakeNumServings=3')
  graphqlImpl = async (operation) => operation.includes('foodProducts') ? {
    foodProducts: [
      { id: 'p1', brand: 'Farm', name: 'Yoghurt', size: 500, sizeUnit: 'g' },
      { id: 'p2', brand: null, name: 'Rice', size: 1, sizeUnit: 'kg' },
    ],
  } : { mostUsedFoods: [] }
  const container = await mount()
  const search = container.querySelector('input[type=search]')
  assert.ok(search && document.activeElement === search)
  fireEvent.change(search, { target: { value: ' farm ' } })
  await settle(() => assert.ok(buttonByText(container, 'Farm Yoghurt')))
  assert.equal(buttonByText(container, 'Rice'), undefined)
  fireEvent.change(search, { target: { value: 'xyz' } })
  assert.match(container.textContent, /No matching foods/)
  fireEvent.change(search, { target: { value: 'RICE' } })
  assert.equal(graphqlCalls.filter(([op]) => op.includes('foodProducts')).length, 1)
  fireEvent.click(buttonByText(container, 'Rice'))
  assert.deepEqual(push.mock.calls, [['/intakes/new?intakeMeal=dinner&intakeNumServings=3&dayId=7&productId=p2']])
})

test('typing pauses camera reads and clearing a failed search resumes scanning', async () => {
  scanSearchParams = new URLSearchParams('mode=intake&dayDate=2026-10-01')
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  let resolveScan
  scanResult = new Promise((resolve) => { resolveScan = resolve })
  graphqlImpl = async (operation) => {
    if (operation.includes('foodProducts')) throw new Error('offline')
    if (operation.includes('MostUsedFoods')) return { mostUsedFoods: [] }
    return { foodProductByBarcode: { product: { id: 'p1' } } }
  }
  const container = await mount()
  await settle(() => assert.equal(scanSignals.length, 1))
  const search = container.querySelector('#food-search')
  fireEvent.change(search, { target: { value: 'rice' } })
  await settle(() => assert.match(container.textContent, /Could not load foods/))
  assert.ok(scanSignals[0].aborted)
  await act(async () => { resolveScan('123') })
  assert.equal(push.mock.calls.length, 0)
  scanResult = '456'
  const clear = buttonByText(container, 'Clear search')
  clear.focus()
  fireEvent.click(clear)
  assert.ok(document.activeElement === search)
  assert.equal(search.value, '')
  await settle(() => assert.deepEqual(push.mock.calls, [['/intakes/new?dayDate=2026-10-01&productId=p1']]))
})

test('manual entry can restart the camera after food search clears a barcode result', async () => {
  scanSearchParams = new URLSearchParams('mode=intake')
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = new Promise(() => {})
  graphqlImpl = async (operation) => {
    if (operation.includes('MostUsedFoods')) return { mostUsedFoods: [] }
    if (operation.includes('foodProducts')) return { foodProducts: [] }
    return { foodProductByBarcode: { product: null, openFoodFacts: null } }
  }
  const container = await mount()
  await settle(() => assert.equal(scanSignals.length, 1))
  fireEvent.click(buttonByText(container, 'Type barcode instead'))
  fireEvent.change(container.querySelector('#barcode-input'), { target: { value: '123' } })
  fireEvent.submit(container.querySelector('form'))
  await settle(() => assert.ok(buttonByText(container, 'Scan another')))

  const search = container.querySelector('#food-search')
  fireEvent.change(search, { target: { value: 'rice' } })
  await settle(() => assert.match(container.textContent, /No matching foods/))
  const clear = buttonByText(container, 'Clear search')
  clear.focus()
  fireEvent.click(clear)
  assert.ok(document.activeElement === search)
  assert.equal(container.querySelector('#barcode-input').value, '123')
  assert.equal(cameraStartCalls, 1)
  const restart = mountedView.getByRole('button', { name: 'Use camera' })
  fireEvent.click(restart)
  await settle(() => assert.equal(scanSignals.length, 2))
  assert.match(container.textContent, /Point the camera/)
})

test('Use camera cannot reopen the stream while a matched intake is navigating', async () => {
  scanSearchParams = new URLSearchParams('mode=intake')
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = new Promise(() => {})
  graphqlImpl = async (operation) => operation.includes('MostUsedFoods')
    ? { mostUsedFoods: [] }
    : { foodProductByBarcode: { product: { id: 'p1' } } }
  const container = await mount()
  await settle(() => assert.equal(scanSignals.length, 1))
  fireEvent.click(buttonByText(container, 'Type barcode instead'))
  fireEvent.change(container.querySelector('#barcode-input'), { target: { value: '123' } })
  fireEvent.submit(container.querySelector('form'))
  // The mocked router records the push but keeps the scanner mounted.
  await settle(() => assert.equal(push.mock.calls.length, 1))
  await act(async () => { fireEvent.click(buttonByText(container, 'Use camera')) })
  assert.equal(cameraStartCalls, 1)
  assert.equal(stopCalls.length, 1)
})

test('restarting the camera cancels a pending manual lookup and re-enables manual entry', async () => {
  scanSearchParams = new URLSearchParams('mode=intake')
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = new Promise(() => {})
  const lookup = Promise.withResolvers()
  graphqlImpl = async (operation) => operation.includes('MostUsedFoods') ? { mostUsedFoods: [] } : lookup.promise
  const container = await mount()
  await settle(() => assert.equal(scanSignals.length, 1))
  fireEvent.click(buttonByText(container, 'Type barcode instead'))
  fireEvent.change(container.querySelector('#barcode-input'), { target: { value: '123' } })
  fireEvent.submit(container.querySelector('form'))
  assert.ok(buttonByText(container, 'Looking up').disabled)

  fireEvent.click(buttonByText(container, 'Use camera'))
  await settle(() => assert.equal(scanSignals.length, 2))
  fireEvent.click(buttonByText(container, 'Type barcode instead'))
  assert.equal(container.querySelector('button[type=submit]').disabled, false)
  await act(async () => { lookup.resolve({ foodProductByBarcode: { product: { id: 'late' } } }) })
  assert.equal(push.mock.calls.length, 0)
})

test('typing cancels pending manual lookup without disabling the next attempt', async () => {
  scanSearchParams = new URLSearchParams('mode=intake')
  let resolveLookup
  graphqlImpl = async (operation) => {
    if (operation.includes('MostUsedFoods')) return { mostUsedFoods: [] }
    if (operation.includes('foodProducts')) return { foodProducts: [] }
    return new Promise((resolve) => { resolveLookup = resolve })
  }
  const container = await mount()
  fireEvent.click(buttonByText(container, 'Enter a barcode manually'))
  fireEvent.change(container.querySelector('#barcode-input'), { target: { value: '123' } })
  fireEvent.submit(container.querySelector('form'))
  const search = container.querySelector('#food-search')
  fireEvent.change(search, { target: { value: 'rice' } })
  await act(async () => { resolveLookup({ foodProductByBarcode: { product: { id: 'late' } } }) })
  assert.equal(push.mock.calls.length, 0)
  fireEvent.change(search, { target: { value: '' } })
  assert.equal(buttonByText(container, 'Look up').disabled, false)
})

test.each(['frequent', 'existing', 'draft', 'manual', 'search'].flatMap((path) =>
  ['dayId', 'dayDate', 'today', 'continuation'].map((dayKey) => [path, dayKey]),
))('food-first %s journey opens the details form with %s', async (path, dayKey) => {
  const { default: IntakePage } = await import('../src/app/intakes/new/page.tsx')
  const { default: ScanPage } = await import('../src/app/scan/page.tsx')
  const { default: ProductPage } = await import('../src/app/products/new/page.tsx')
  scanSearchParams = new URLSearchParams({ mode: 'intake' })
  if (dayKey !== 'today') scanSearchParams.set(dayKey === 'continuation' ? 'dayDate' : dayKey, dayKey === 'dayId' ? '7' : '2026-10-01')
  if (dayKey === 'continuation') {
    scanSearchParams.set('intakeMeal', 'dinner')
    scanSearchParams.set('intakeNumServings', '3')
  }
  const food = { servingId: 's1', foodId: 'f1', name: 'Oats', brand: null, servingSize: 40, servingUnit: 'g', useCount: 8 }
  const product = { id: 'p1', name: 'Oats', brand: null, size: 200, sizeUnit: 'g', servings: [{ id: 's1', servingSize: 40, servingUnit: 'serving' }] }
  graphqlImpl = async (operation) => {
    if (operation.includes('IntakeContext')) return { intakeDays: [{ id: '7', day: '2026-10-01' }], foodProduct: product, intakeFood: scanSearchParams.has('servingId') ? food : null }
    if (operation.includes('MostUsedFoods')) return { mostUsedFoods: [food] }
    if (operation.includes('SearchProducts')) return { foodProducts: [product] }
    if (operation.includes('FoodProductByBarcode')) return { foodProductByBarcode: {
      product: path === 'existing' ? product : null,
      openFoodFacts: path === 'draft' ? {
        barcode: '123', name: 'Oats', brand: null, size: 200, sizeUnit: 'g', numServings: 5,
        nutritionalInfoSize: 100, nutritionalInfoUnit: 'g', energyKcal: 100, proteinG: 5, fatG: 2, carbsG: 10,
      } : null,
    } }
    if (operation.includes('CreateFoodProduct')) return { createFoodProduct: { id: 'p1' } }
    return { createIntake: { id: 'i1' } }
  }
  mountedView = render(React.createElement(ScanPage))
  const container = mountedView.container
  await settle(() => assert.ok(buttonByText(container, 'Oats')))
  assert.equal(container.querySelector('h1').textContent, 'Log a meal')
  assert.equal(container.querySelector('#dayDate'), null)
  if (path === 'frequent') {
    await act(async () => { buttonByText(container, 'Oats').click() })
  } else if (path === 'search') {
    const input = mountedView.queryByRole('searchbox', { name: 'Search foods' })
    assert.ok(input, 'The meal scanner must offer product search')
    await act(async () => { fireEvent.change(input, { target: { value: 'oats' } }) })
    await act(async () => { buttonByText(container.querySelector('ul'), 'Oats').click() })
  } else {
    await act(async () => { buttonByText(container, 'Enter a barcode manually').click() })
    fireEvent.change(container.querySelector('#barcode-input'), { target: { value: '123' } })
    await act(async () => { fireEvent.submit(container.querySelector('form')) })
    if (path !== 'existing') {
      await act(async () => { buttonByText(container, path === 'draft' ? 'Create product from this data' : 'Review and create product').click() })
      scanSearchParams = new URL(push.mock.calls.at(-1)[0]).searchParams
      await act(async () => { mountedView.rerender(React.createElement(ProductPage)) })
      assert.equal(container.querySelector('#numServings').value, path === 'draft' ? '5' : '1.0')
      for (const [name, value] of Object.entries({ name: 'Oats', size: '200', energyKcal: '100', proteinG: '5', fatG: '2', carbsG: '10' })) {
        fireEvent.change(container.querySelector(`#${name}`), { target: { value } })
      }
      await act(async () => { fireEvent.submit(container.querySelector('form')) })
      assert.equal(graphqlCalls.find(([operation]) => operation.includes('CreateFoodProduct'))[1].numServings, path === 'draft' ? 5 : 1)
    }
  }
  scanSearchParams = new URL(push.mock.calls.at(-1)[0]).searchParams
  await act(async () => { mountedView.rerender(React.createElement(IntakePage)) })
  const today = new Date()
  const expectedDate = dayKey === 'today'
    ? [today.getFullYear(), String(today.getMonth() + 1).padStart(2, '0'), String(today.getDate()).padStart(2, '0')].join('-')
    : '2026-10-01'
  assert.equal(container.querySelector('#dayDate').value, expectedDate)
  assert.equal(container.querySelector('#meal').value, dayKey === 'continuation' ? 'dinner' : 'breakfast')
  assert.equal(container.querySelector('#numServings').value, dayKey === 'continuation' ? '3' : '1.0')
  assert.equal(container.querySelector('a[href^="/scan?"]') === null, true)
  assert.doesNotMatch(container.textContent, /Scan a product or choose a frequent food/)
  fireEvent.change(container.querySelector('#meal'), { target: { value: 'lunch' } })
  fireEvent.change(container.querySelector('#numServings'), { target: { value: '2' } })
  // Assert the submitted mutation, not just query-string propagation.
  await act(async () => { fireEvent.submit(container.querySelector('form')) })
  assert.deepEqual(graphqlCalls.find(([operation]) => operation.includes('mutation CreateIntake'))[1], {
    ...(dayKey === 'dayId' ? { dayId: 7 } : { dayDate: expectedDate }), foodId: 's1', meal: 'lunch', numServings: 2,
  })
  assert.equal(push.mock.calls.at(-1)[0], dayKey === 'dayId' ? '/days/7' : '/intakes')
})

test.each([
  ['intakeMeal', 'brunch'], ['intakeMeal', ''],
  ['intakeNumServings', ''], ['intakeNumServings', ' '], ['intakeNumServings', '2junk'],
  ['intakeNumServings', '0x10'], ['intakeNumServings', 'NaN'], ['intakeNumServings', 'Infinity'],
  ['intakeNumServings', '1e999'], ['intakeNumServings', '0'], ['intakeNumServings', '-2'],
  ['intakeNumServings', '0.01'],
])('intake blocks malformed %s=%s until corrected', async (field, value) => {
  const { default: IntakePage } = await import('../src/app/intakes/new/page.tsx')
  scanSearchParams = new URLSearchParams({ dayDate: '2026-10-01', intakeMeal: 'lunch', intakeNumServings: '2', [field]: value })
  graphqlImpl = async () => ({ intakeDays: [] })
  mountedView = render(React.createElement(IntakePage))
  const container = mountedView.container
  await act(async () => {})
  assert.equal(container.querySelector('[data-testid="save-btn"]').disabled, true)
  assert.equal(Boolean(container.querySelector('a[href^="/scan?"]')), false)
  assert.match(container.querySelector('[role="alert"]').textContent, field === 'intakeMeal' ? /Select a valid meal/ : /Enter a valid number of servings/)
  if (field === 'intakeMeal') assert.equal(container.querySelector('#meal').value, '')
  // Even a forced form submission must not bypass validation.
  await act(async () => { fireEvent.submit(container.querySelector('form')) })
  assert.equal(graphqlCalls.some(([operation]) => operation.includes('mutation CreateIntake')), false)
  fireEvent.change(container.querySelector(field === 'intakeMeal' ? '#meal' : '#numServings'), { target: { value: field === 'intakeMeal' ? 'dinner' : '2.5' } })
  assert.equal(container.querySelector('[data-testid="save-btn"]').disabled, false)
  await act(async () => { fireEvent.submit(container.querySelector('form')) })
  const variables = graphqlCalls.find(([operation]) => operation.includes('mutation CreateIntake'))[1]
  assert.equal(variables.meal, field === 'intakeMeal' ? 'dinner' : 'lunch')
  assert.equal(variables.numServings, field === 'intakeMeal' ? 2 : 2.5)
})

test.each([
  [{}, 'unsupported'],
  [{ dayId: '7', intakeMeal: 'dinner', intakeNumServings: '2' }, 'pending'],
  [{ dayDate: '2026-10-01' }, 'unknown'],
  [{ dayDate: '' }, 'unsupported'],
])('meal chooser offers custom intake with context %j when camera is %s', async (context, camera) => {
  session = { user: { isStaff: false } }
  scanSearchParams = new URLSearchParams({ mode: 'intake', ...context })
  supported = camera !== 'unsupported'
  detector = {}
  cameraResult = { getTracks: () => [] }
  let resolveScan
  scanResult = camera === 'pending' ? new Promise((resolve) => { resolveScan = resolve }) : '123'
  graphqlImpl = async (operation) => {
    if (operation.includes('MostUsedFoods')) return { mostUsedFoods: [] }
    if (operation.includes('FoodProductByBarcode')) return { foodProductByBarcode: { product: null, openFoodFacts: null } }
    if (operation.includes('IntakeContext')) return { intakeDays: [{ id: '7', day: '2026-10-01' }] }
    return { createIntake: { id: 'i1' } }
  }
  const container = await mount()
  await settle(() => assert.match(container.textContent, camera === 'pending' ? /Point the camera/ : camera === 'unknown' ? /No product found/ : /Camera barcode scanning is not available/))
  const customButton = buttonByText(container, 'Enter a custom intake')
  assert.ok(customButton)
  await act(async () => { customButton.click() })
  const destination = new URL(push.mock.calls.at(-1)[0])
  assert.equal(destination.pathname, '/intakes/new')
  assert.deepEqual(Object.fromEntries(destination.searchParams), context)
  if (camera === 'pending') {
    assert.equal(scanSignals[0].aborted, true)
    assert.deepEqual(stopCalls, [cameraResult])
    await act(async () => { resolveScan('123') })
    assert.equal(push.mock.calls.length, 1)
  }
  scanSearchParams = destination.searchParams
  const { default: IntakePage } = await import('../src/app/intakes/new/page.tsx')
  await act(async () => { mountedView.rerender(React.createElement(IntakePage)) })
  assert.ok(container.querySelector('#energyKcal'))
  assert.equal(container.querySelector('a[href^="/scan?"]') === null, true)
  if (context.dayDate === '') {
    assert.equal(container.querySelector('#dayDate').value, '')
    assert.equal(container.querySelector('[data-testid="save-btn"]').disabled, true)
    await act(async () => { fireEvent.submit(container.querySelector('form')) })
    assert.equal(graphqlCalls.some(([operation]) => operation.includes('mutation CreateIntake')), false)
  } else {
    const date = container.querySelector('#dayDate').value
    fireEvent.change(container.querySelector('#energyKcal'), { target: { value: '250' } })
    await act(async () => { fireEvent.submit(container.querySelector('form')) })
    assert.deepEqual(graphqlCalls.find(([operation]) => operation.includes('mutation CreateIntake'))[1], {
      ...(context.dayId ? { dayId: 7 } : { dayDate: date }),
      meal: context.intakeMeal ?? 'breakfast', numServings: Number(context.intakeNumServings ?? 1),
      energyKcal: 250, proteinG: 0, fatG: 0, carbsG: 0,
    })
  }
})

test.each(['camera', 'manual'])('starting product search cancels a pending %s lookup for regular users', async (source) => {
  session = { user: { isStaff: false } }
  scanSearchParams = new URLSearchParams({ mode: 'intake', dayDate: '', intakeMeal: '', intakeNumServings: 'bad' })
  supported = source === 'camera'
  detector = {}
  cameraResult = { getTracks: () => [] }
  let finish
  scanResult = new Promise((resolve) => { if (source === 'camera') finish = resolve })
  graphqlImpl = async (operation) => {
    if (operation.includes('MostUsedFoods')) return { mostUsedFoods: [] }
    if (operation.includes('SearchProducts')) return { foodProducts: [{ id: 'p/2', name: 'Milk', brand: 'Farm', size: 1, sizeUnit: 'l' }] }
    return new Promise((resolve) => { finish = resolve })
  }
  const container = await mount()
  await act(async () => {})
  if (source === 'manual') {
    await act(async () => { buttonByText(container, 'Enter a barcode manually').click() })
    fireEvent.change(container.querySelector('#barcode-input'), { target: { value: '123' } })
    await act(async () => { fireEvent.submit(container.querySelector('form')) })
  }
  const input = mountedView.getByRole('searchbox', { name: 'Search foods' })
  await act(async () => { fireEvent.change(input, { target: { value: 'farm' } }) })
  if (source === 'camera') {
    assert.equal(scanSignals[0].aborted, true, 'Searching must stop camera detection')
    assert.deepEqual(stopCalls, [cameraResult])
  }
  await act(async () => {
    finish(source === 'camera' ? '123' : { foodProductByBarcode: { product: { id: 'wrong' }, openFoodFacts: null } })
  })
  assert.equal(push.mock.calls.length, 0, 'Late barcode lookup must not interrupt search')
  await act(async () => { buttonByText(container, 'Farm Milk').click() })
  const destination = new URL(push.mock.calls.at(-1)[0])
  assert.equal(destination.pathname, '/intakes/new')
  assert.deepEqual(Object.fromEntries(destination.searchParams), { productId: 'p/2', dayDate: '', intakeMeal: '', intakeNumServings: 'bad' })
  assert.equal(graphqlCalls.some(([operation]) => operation.includes('mutation')), false)
})

test('standalone search lets users resume camera scanning without leaving the page', async () => {
  graphqlImpl = async () => ({ foodProducts: [], mostUsedFoods: [] })
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = new Promise(() => {})
  const container = await mount()
  await settle(() => assert.equal(scanSignals.length, 1))
  await act(async () => { fireEvent.change(mountedView.getByRole('searchbox'), { target: { value: 'oats' } }) })
  const resume = buttonByText(container, 'Clear search')
  assert.ok(resume, 'Search must not strand the user in manual barcode entry')
  await act(async () => { resume.click() })
  await settle(() => assert.equal(scanSignals.length, 2))
  assert.equal(scanSignals[1].aborted, false)
  assert.match(container.textContent, /Point the camera at a product barcode/)
})

test('resuming an unavailable camera clears a pending manual lookup', async () => {
  const container = await mount()
  await act(async () => { buttonByText(container, 'Enter a barcode manually').click() })
  let finish
  graphqlImpl = async () => new Promise((resolve) => { finish = resolve })
  fireEvent.change(container.querySelector('#barcode-input'), { target: { value: '123' } })
  await act(async () => { fireEvent.submit(container.querySelector('form')) })
  assert.equal(buttonByText(container, 'Looking up').disabled, true)
  await act(async () => { buttonByText(container, 'Use camera').click() })
  await act(async () => { buttonByText(container, 'Enter a barcode manually').click() })
  assert.ok(buttonByText(container, 'Look up'), 'Cancelled lookup must not leave manual entry busy')
  assert.equal(buttonByText(container, 'Look up').disabled, false)
  await act(async () => { finish({ foodProductByBarcode: { product: { id: 'late' }, openFoodFacts: null } }) })
  assert.equal(push.mock.calls.length, 0)
})

test('meal entry titles the existing chooser without changing the standalone scanner title', async () => {
  const container = await mount()
  await act(async () => {})
  assert.equal(container.querySelector('h1').textContent, 'Scan Barcode')
  assert.equal(buttonByText(container, 'Enter a custom intake'), undefined)
  scanSearchParams = new URLSearchParams({ mode: 'intake' })
  const { default: Page } = await import('../src/app/scan/page.tsx')
  await act(async () => { mountedView.rerender(React.createElement(Page)) })
  assert.equal(container.querySelector('h1').textContent, 'Log a meal')
  assert.match(container.textContent, /Your most-used foods/)
  assert.ok(container.querySelector('[data-testid="scanner-panel"]'))
  assert.equal(container.querySelector('#dayDate'), null)
  assert.equal(container.querySelector('#meal'), null)
  assert.equal(container.querySelector('#numServings'), null)
})

test('meal scanner shows the three most-used foods above a half-height camera', async () => {
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = new Promise(() => {})
  graphqlImpl = async (operation) => operation.includes('MostUsedFoods')
    ? {
        mostUsedFoods: [
          { servingId: 's1', foodId: 'f1', name: 'Oats', brand: null, servingSize: 40, servingUnit: 'g', useCount: 8 },
          { servingId: 's2', foodId: 'f2', name: 'Yoghurt', brand: 'Farm', servingSize: 1, servingUnit: 'container', useCount: 6 },
          { servingId: 's3', foodId: 'f3', name: 'Rice', brand: null, servingSize: 100, servingUnit: 'g', useCount: 4 },
        ],
      }
    : {}

  const container = await mount()
  await settle(() => assert.match(container.textContent, /Your most-used foods/))
  assert.match(container.textContent, /Oats/)
  assert.match(container.textContent, /Farm Yoghurt/)
  assert.match(container.textContent, /Rice/)
  const cameraView = container.querySelector('[data-testid="camera-view"]')
  assert.ok(!cameraView.className.includes('w-1/2'))
  assert.match(cameraView.querySelector('video').className, /aspect-\[3\/2\]/)
  assert.match(cameraView.querySelector('video').className, /sm:aspect-\[32\/9\]/)
  assert.doesNotMatch(cameraView.querySelector('video').className, /h-\[50vh\]/)
  assert.match(cameraView.querySelector('canvas').className, /aspect-\[3\/2\]/)
  assert.match(cameraView.querySelector('canvas').className, /sm:aspect-\[32\/9\]/)
  assert.doesNotMatch(cameraView.querySelector('canvas').className, /h-\[50vh\]/)

  await act(async () => { buttonByText(container, 'Oats').click() })
  assert.equal(push.mock.calls[0][0], '/intakes/new?servingId=s1')
})

test('switching from product to intake mode reloads meal suggestions', async () => {
  scanSearchParams = new URLSearchParams([['mode', 'product']])
  const container = await mount()
  await settle(() => assert.match(container.textContent, /Camera barcode scanning is not available/))
  assert.equal(graphqlCalls.length, 0)

  scanSearchParams = new URLSearchParams([['mode', 'intake'], ['dayId', '7']])
  const { default: Page } = await import('../src/app/scan/page.tsx')
  await act(async () => { mountedView.rerender(React.createElement(Page)) })
  await settle(() => assert.match(container.textContent, /Your most-used foods/))
  assert.equal(graphqlCalls.length, 1)
})

test('product scanner shows only the camera workflow and does not load meal suggestions', async () => {
  scanSearchParams = new URLSearchParams([['mode', 'product']])
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = new Promise(() => {})

  const container = await mount()
  await settle(() => assert.match(container.textContent, /Point the camera at a product barcode/))

  assert.doesNotMatch(container.textContent, /Your most-used foods/)
  assert.equal(graphqlCalls.length, 0)
  const cameraView = container.querySelector('[data-testid="camera-view"]')
  assert.ok(!cameraView.className.includes('w-1/2'))
  assert.match(cameraView.querySelector('video').className, /aspect-\[3\/2\]/)
  assert.match(cameraView.querySelector('video').className, /sm:aspect-\[32\/9\]/)
  assert.doesNotMatch(cameraView.querySelector('video').className, /h-\[50vh\]/)
  assert.match(cameraView.querySelector('canvas').className, /aspect-\[3\/2\]/)
  assert.match(cameraView.querySelector('canvas').className, /sm:aspect-\[32\/9\]/)
  assert.doesNotMatch(cameraView.querySelector('canvas').className, /h-\[50vh\]/)
})

test('product scan results appear above the camera and keep existing products out of intake', async () => {
  scanSearchParams = new URLSearchParams([['mode', 'product']])
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '3017620422003'
  graphqlImpl = async () => ({
    foodProductByBarcode: {
      product: { id: 'p1', name: 'Oats', brand: null, size: 500, sizeUnit: 'g' },
      openFoodFacts: null,
    },
  })

  const container = await mount()
  await settle(() => assert.match(container.textContent, /Product already exists/))

  const result = container.querySelector('[data-testid="scan-result"]')
  const camera = container.querySelector('[data-testid="camera-panel"]')
  assert.ok(result.compareDocumentPosition(camera) & dom.window.Node.DOCUMENT_POSITION_FOLLOWING)
  assert.equal(
    [...result.querySelectorAll('a')].find((link) => link.textContent.includes('View Product'))?.getAttribute('href'),
    '/products/p1',
  )
  assert.equal(push.mock.calls.length, 0)
})

test('product scanner hides the staff product link from regular users', async () => {
  scanSearchParams = new URLSearchParams([['mode', 'product']])
  session = { user: { isStaff: false } }
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '3017620422003'
  graphqlImpl = async () => ({
    foodProductByBarcode: {
      product: { id: 'p1', name: 'Oats', brand: null, size: 500, sizeUnit: 'g' },
      openFoodFacts: null,
    },
  })

  const container = await mount()
  await settle(() => assert.match(container.textContent, /Product already exists/))
  assert.equal(
    [...container.querySelectorAll('a')].find((link) => link.textContent.includes('View Product')),
    undefined,
  )
})

test('product scanner labels an existing branded product', async () => {
  scanSearchParams = new URLSearchParams([['mode', 'product']])
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '3017620422003'
  graphqlImpl = async () => ({
    foodProductByBarcode: {
      product: { id: 'p1', name: 'Oats', brand: 'Farm', size: 500, sizeUnit: 'g' },
      openFoodFacts: null,
    },
  })

  const container = await mount()
  await settle(() => assert.match(container.textContent, /Farm Oats/))
})

test('product scanner returns Open Food Facts data to the product form without meal context', async () => {
  scanSearchParams = new URLSearchParams([['mode', 'product']])
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '3017620422003'
  graphqlImpl = async () => ({
    foodProductByBarcode: {
      product: null,
      openFoodFacts: {
        barcode: '3017620422003', brand: null, name: 'Oats', url: '',
        size: 500, sizeUnit: 'g', numServings: 5,
        nutritionalInfoSize: 100, nutritionalInfoUnit: 'g',
        energyKcal: 100, proteinG: 10, fatG: 2, carbsG: 12,
        saturatedFatG: null, sugarsG: null, fibreG: null, saltG: null,
      },
    },
  })

  const container = await mount()
  await settle(() => assert.ok(buttonByText(container, 'Create product from this data')))
  await act(async () => { buttonByText(container, 'Create product from this data').click() })

  const destination = push.mock.calls.at(-1)[0]
  assert.match(destination, /^\/products\/new\?/)
  assert.match(destination, /fromBarcodeScan=1/)
  assert.doesNotMatch(destination, /fromMealLog|intakeDayId/)
})

test('product scanner returns an unknown barcode to the product form without meal context', async () => {
  scanSearchParams = new URLSearchParams([['mode', 'product']])
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '123'
  graphqlImpl = async () => ({
    foodProductByBarcode: { product: null, openFoodFacts: null },
  })

  const container = await mount()
  await settle(() => assert.ok(buttonByText(container, 'Review and create product')))
  await act(async () => { buttonByText(container, 'Review and create product').click() })

  assert.equal(
    push.mock.calls.at(-1)[0],
    '/products/new?barcode=123&fromBarcodeScan=1',
  )
})

test('meal scanner ignores most-used foods that resolve after unmount', async () => {
  let resolveMostUsed
  graphqlImpl = async () => new Promise((resolve) => { resolveMostUsed = resolve })
  await mount()
  await settle(() => assert.equal(graphqlCalls.length, 1))
  await act(async () => { mountedView.unmount() })
  mountedView = undefined
  await act(async () => {
    resolveMostUsed({
      mostUsedFoods: [
        { servingId: 's1', foodId: 'f1', name: 'Late', brand: null, servingSize: 1, servingUnit: 'g', useCount: 1 },
      ],
    })
  })
  assert.equal(push.mock.calls.length, 0)
})

test('choosing a most-used food cancels a pending camera read and prevents later navigation', async () => {
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  let resolveScan
  scanResult = new Promise((resolve) => { resolveScan = resolve })
  graphqlImpl = async (operation) => operation.includes('MostUsedFoods')
    ? { mostUsedFoods: [{ servingId: 's1', foodId: 'f1', name: 'Oats', brand: null, servingSize: 40, servingUnit: 'g', useCount: 8 }] }
    : { foodProductByBarcode: { product: { id: 'p1' }, openFoodFacts: null } }

  const container = await mount()
  await settle(() => assert.equal(scanSignals.length, 1))
  await act(async () => { buttonByText(container, 'Oats').click() })
  assert.equal(scanSignals[0].aborted, true)
  resolveScan('3017620422003')
  await act(async () => { await new Promise(setImmediate) })
  assert.deepEqual(push.mock.calls.map(([destination]) => destination), ['/intakes/new?servingId=s1'])
})

test('choosing a most-used food invalidates a pending manual lookup', async () => {
  let resolveLookup
  graphqlImpl = async (operation) => {
    if (operation.includes('MostUsedFoods')) {
      return { mostUsedFoods: [{ servingId: 's1', foodId: 'f1', name: 'Oats', brand: null, servingSize: 40, servingUnit: 'g', useCount: 8 }] }
    }
    return new Promise((resolve) => { resolveLookup = resolve })
  }

  const container = await mount()
  await act(async () => { buttonByText(container, 'Enter a barcode manually').click() })
  await act(async () => {
    fireEvent.change(container.querySelector('#barcode-input'), { target: { value: '123' } })
    fireEvent.submit(container.querySelector('form'))
  })
  await settle(() => assert.equal(typeof resolveLookup, 'function'))
  await act(async () => { buttonByText(container, 'Oats').click() })
  await act(async () => { buttonByText(container, 'Oats').click() })
  resolveLookup({ foodProductByBarcode: { product: { id: 'p1' }, openFoodFacts: null } })
  await act(async () => { await new Promise(setImmediate) })
  assert.deepEqual(push.mock.calls.map(([destination]) => destination), ['/intakes/new?servingId=s1'])
})

test.each([['dayId', 'day 7', 'day+7'], ['dayDate', '2026-10-01', '2026-10-01'], ['dayDate', '', '']])('most-used food preserves intake scanner %s', async (selector, value, encoded) => {
  scanSearchParams = new URLSearchParams([['mode', 'intake'], [selector, value]])
  graphqlImpl = async () => ({
    mostUsedFoods: [{ servingId: 's1', foodId: 'f1', name: 'Oats', brand: null, servingSize: 40, servingUnit: 'g', useCount: 8 }],
  })

  const container = await mount()
  await settle(() => assert.ok(buttonByText(container, 'Oats')))
  await act(async () => { buttonByText(container, 'Oats').click() })

  assert.equal(push.mock.calls[0][0], `/intakes/new?servingId=s1&${selector}=${encoded}`)
})

test('overlapping camera starts cannot orphan the newer stream', async () => {
  supported = true
  detector = {}
  const starts = []
  cameraImpl = async () => new Promise((resolve) => { starts.push(resolve) })
  scanResult = new Promise(() => {})

  await mount()
  await settle(() => assert.equal(starts.length, 1))
  scanSearchParams = new URLSearchParams([['mode', 'intake'], ['dayId', '7']])
  const { default: Page } = await import('../src/app/scan/page.tsx')
  await act(async () => { mountedView.rerender(React.createElement(Page)) })
  await settle(() => assert.equal(starts.length, 2))

  const newerStream = { getTracks: () => [] }
  const olderStream = { getTracks: () => [] }
  await act(async () => { starts[1](newerStream); await new Promise(setImmediate) })
  await act(async () => { starts[0](olderStream); await new Promise(setImmediate) })
  assert.deepEqual(stopCalls, [olderStream])

  await act(async () => { mountedView.unmount() })
  mountedView = undefined
  assert.deepEqual(stopCalls, [olderStream, newerStream])
})

test('meal scanner routes a detected local product to the intake form', async () => {
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [{ stop: vi.fn() }] }
  scanResult = '3017620422003'
  graphqlImpl = async (operation) => operation.includes('MostUsedFoods')
    ? { mostUsedFoods: [] }
    : {
        foodProductByBarcode: {
          product: { id: 'p1', name: 'Oats', brand: null, size: 500, sizeUnit: 'g' },
          openFoodFacts: null,
        },
      }
  await mount()
  await settle(() => assert.equal(push.mock.calls.length, 1))
  assert.equal(push.mock.calls[0][0], '/intakes/new?productId=p1')
  assert.deepEqual(graphqlCalls.at(-1)[1], { barcode: '3017620422003' })
  assert.deepEqual(stopCalls, [cameraResult])
})

test.each([['Id', 'day 7', 'day+7'], ['Date', '2026-10-01', '2026-10-01'], ['Date', '', '']])('intake scan routes a local product directly to the intake form %s', async (selector, value, encoded) => {
  scanSearchParams = new URLSearchParams([
    ['mode', 'intake'],
    [`day${selector}`, value],
  ])
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '3017620422003'
  graphqlImpl = async () => ({
    foodProductByBarcode: {
      product: { id: 'product/1', name: 'Oats', brand: null, size: 500, sizeUnit: 'g' },
      openFoodFacts: null,
    },
  })

  await mount()
  await settle(() => assert.equal(push.mock.calls.length, 1))
  assert.equal(
    push.mock.calls[0][0],
    `/intakes/new?day${selector}=${encoded}&productId=product%2F1`,
  )
})

test('intake mode without a day still routes a local product to intake', async () => {
  scanSearchParams = new URLSearchParams([['mode', 'intake']])
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '3017620422003'
  graphqlImpl = async () => ({
    foodProductByBarcode: {
      product: { id: 'p1', name: 'Oats', brand: null, size: 500, sizeUnit: 'g' },
      openFoodFacts: null,
    },
  })

  await mount()
  await settle(() => assert.equal(push.mock.calls.length, 1))
  assert.equal(push.mock.calls[0][0], '/intakes/new?productId=p1')
})

test('scan page keeps the detected camera frame visible after stopping', async () => {
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [{ stop: vi.fn() }] }
  scanResult = '3017620422003'
  frozenFrame = true
  graphqlImpl = async () => ({
    foodProductByBarcode: {
      product: null,
      openFoodFacts: null,
    },
  })

  const container = await mount()
  await settle(() =>
    assert.match(container.textContent, /No product found/),
  )

  const canvas = container.querySelector('canvas[aria-label="Detected barcode frame"]')
  assert.ok(canvas)
  assert.doesNotMatch(canvas.className, /\bhidden\b/)
  assert.match(container.querySelector('video').className, /\bhidden\b/)
  assert.equal(captureCalls.length, 1)
  assert.equal(captureCalls[0][1], canvas)
})

test('scan page shows a lookup state after detecting a barcode', async () => {
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '3017620422003'
  let resolveGraphql
  graphqlImpl = async () =>
    new Promise((resolve) => {
      resolveGraphql = resolve
    })
  const container = await mount()
  await settle(() =>
    assert.match(container.textContent, /Barcode detected. Looking up product/),
  )
  assert.doesNotMatch(
    container.textContent,
    /Camera barcode scanning is not available here/,
  )
  await act(async () => {
    resolveGraphql({
      foodProductByBarcode: { product: null, openFoodFacts: null },
    })
  })
  await settle(() =>
    assert.match(container.textContent, /No product found for barcode/),
  )
})

test('scan page ignores a pending intake lookup after unmount', async () => {
  scanSearchParams = new URLSearchParams([
    ['mode', 'intake'],
    ['dayId', '7'],
  ])
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '3017620422003'
  let resolveGraphql
  graphqlImpl = async () => new Promise((resolve) => { resolveGraphql = resolve })
  const container = await mount()
  await settle(() => assert.match(container.textContent, /Looking up product/))
  await act(async () => { mountedView.unmount() })
  mountedView = undefined
  await act(async () => {
    resolveGraphql({
      foodProductByBarcode: {
        product: { id: 'p1', name: 'Oats', brand: null, size: 500, sizeUnit: 'g' },
        openFoodFacts: null,
      },
    })
    await new Promise(setImmediate)
  })
  assert.equal(push.mock.calls.length, 0)

  let rejectGraphql
  graphqlImpl = async () => new Promise((_resolve, reject) => { rejectGraphql = reject })
  const nextContainer = await mount()
  await settle(() => assert.match(nextContainer.textContent, /Looking up product/))
  await act(async () => { mountedView.unmount() })
  mountedView = undefined
  await act(async () => {
    rejectGraphql(new Error('late lookup failure'))
    await new Promise(setImmediate)
  })
  assert.equal(push.mock.calls.length, 0)
})

test('scan page resets draft and pending manual state when intake context changes', async () => {
  scanSearchParams = new URLSearchParams([
    ['mode', 'intake'],
    ['dayId', '7'],
  ])
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '3017620422003'
  graphqlImpl = async () => ({
    foodProductByBarcode: {
      product: null,
      openFoodFacts: {
        barcode: '3017620422003', brand: null, name: 'Old draft', url: '',
        size: 100, sizeUnit: 'g', numServings: 1,
        nutritionalInfoSize: 100, nutritionalInfoUnit: 'g',
        energyKcal: 1, proteinG: 2, fatG: 3, carbsG: 4,
        saturatedFatG: null, sugarsG: null, fibreG: null, saltG: null,
      },
    },
  })
  const container = await mount()
  await settle(() => assert.match(container.textContent, /Old draft/))

  scanSearchParams = new URLSearchParams([
    ['mode', 'intake'],
    ['dayId', '8'],
  ])
  supported = false
  const { default: Page } = await import('../src/app/scan/page.tsx')
  await act(async () => { mountedView.rerender(React.createElement(Page)) })
  await settle(() => assert.match(container.textContent, /Camera barcode scanning is not available/))
  assert.doesNotMatch(container.textContent, /Old draft/)

  await act(async () => {
    buttonByText(container, 'Enter a barcode manually').click()
  })
  let resolveGraphql
  graphqlImpl = async () => new Promise((resolve) => { resolveGraphql = resolve })
  await act(async () => {
    fireEvent.change(container.querySelector('#barcode-input'), { target: { value: '123' } })
    fireEvent.submit(container.querySelector('form'))
  })
  await settle(() => assert.match(container.textContent, /Looking up/))

  scanSearchParams = new URLSearchParams([
    ['mode', 'intake'],
    ['dayId', '9'],
  ])
  await act(async () => { mountedView.rerender(React.createElement(Page)) })
  await settle(() => assert.match(container.textContent, /Camera barcode scanning is not available/))
  assert.doesNotMatch(container.textContent, /Looking up/)
  await act(async () => {
    resolveGraphql({
      foodProductByBarcode: {
        product: { id: 'p1', name: 'Oats', brand: null, size: 100, sizeUnit: 'g' },
        openFoodFacts: null,
      },
    })
    await new Promise(setImmediate)
  })
  assert.equal(push.mock.calls.length, 0)
})

test('scan page prefills the new product page from an OFF draft', async () => {
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '3017620422003'
  graphqlImpl = async () => ({
    foodProductByBarcode: {
      product: null,
      openFoodFacts: {
        barcode: '3017620422003',
        brand: 'Ferrero',
        name: 'Nutella',
        url: 'https://world.openfoodfacts.org/product/3017620422003',
        size: 350,
        sizeUnit: 'g',
        numServings: 1,
        nutritionalInfoSize: 100,
        nutritionalInfoUnit: 'g',
        energyKcal: 539,
        proteinG: 6.3,
        fatG: 30.9,
        carbsG: 57.5,
        saturatedFatG: null,
        sugarsG: null,
        fibreG: null,
        saltG: 0.11,
      },
    },
  })
  const container = await mount()
  await settle(() =>
    assert.match(container.textContent, /Found on Open Food Facts/),
  )
  assert.match(container.textContent, /Nutella/)
  await act(async () => {
    buttonByText(container, 'Create product from this data').click()
  })
  assert.equal(
    push.mock.calls.at(-1)[0],
    '/products/new?barcode=3017620422003&brand=Ferrero&name=Nutella' +
      '&size=350&sizeUnit=g&numServings=1&nutritionalInfoSize=100' +
      '&nutritionalInfoUnit=g&energyKcal=539&proteinG=6.3&fatG=30.9' +
      '&carbsG=57.5&saltG=0.11&fromBarcodeScan=1&fromMealLog=1',
  )
})

test.each([['Id', 'day 7', 'day+7'], ['Date', '2026-10-01', '2026-10-01'], ['Date', '', '']])('intake scan preserves only its trusted day context for product creation %s', async (selector, value, encoded) => {
  scanSearchParams = new URLSearchParams([
    ['mode', 'intake'],
    [`day${selector}`, value],
    ['returnTo', 'https://attacker.example/'],
  ])
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '3017620422003'
  graphqlImpl = async () => ({
    foodProductByBarcode: {
      product: null,
      openFoodFacts: {
        barcode: '3017620422003', brand: null, name: 'Oats', url: '',
        size: 500, sizeUnit: 'g', numServings: 5,
        nutritionalInfoSize: 100, nutritionalInfoUnit: 'g',
        energyKcal: 100, proteinG: 10, fatG: 2, carbsG: 12,
        saturatedFatG: null, sugarsG: null, fibreG: null, saltG: null,
      },
    },
  })

  const container = await mount()
  await settle(() => assert.match(container.textContent, /Found on Open Food Facts/))
  await act(async () => {
    buttonByText(container, 'Create product from this data').click()
  })
  const destination = push.mock.calls.at(-1)[0]
  assert.equal(new URL(destination, 'https://example.com').searchParams.get(`intakeDay${selector}`), value)
  assert.ok(destination.includes(encoded))
  assert.doesNotMatch(destination, /returnTo|attacker/)
})

test('scan page warns when OFF nutrition is incomplete before review', async () => {
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '3017620422003'
  graphqlImpl = async () => ({
    foodProductByBarcode: {
      product: null,
      openFoodFacts: {
        barcode: '3017620422003',
        brand: 'Unknown',
        name: 'Incomplete food',
        url: 'https://world.openfoodfacts.org/product/3017620422003',
        size: 100,
        sizeUnit: 'g',
        numServings: 1,
        nutritionalInfoSize: 100,
        nutritionalInfoUnit: 'g',
        energyKcal: null,
        proteinG: 2,
        fatG: 3,
        carbsG: 4,
        saturatedFatG: null,
        sugarsG: null,
        fibreG: null,
        saltG: null,
      },
    },
  })
  const container = await mount()
  await settle(() =>
    assert.match(container.textContent, /Product data is incomplete/),
  )
  await act(async () => {
    buttonByText(container, 'Review and complete product data').click()
  })
  const destination = push.mock.calls.at(-1)[0]
  assert.match(destination, /proteinG=2/)
  assert.doesNotMatch(destination, /energyKcal=/)
  assert.match(destination, /fromBarcodeScan=1/)
})

test('scan page requires review when OFF package quantity is unknown', async () => {
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '3017620422003'
  graphqlImpl = async () => ({
    foodProductByBarcode: {
      product: null,
      openFoodFacts: {
        barcode: '3017620422003', brand: null, name: 'Multipack', url: '',
        size: null, sizeUnit: null, numServings: 1,
        nutritionalInfoSize: 100, nutritionalInfoUnit: 'g',
        energyKcal: 1, proteinG: 2, fatG: 3, carbsG: 4,
        saturatedFatG: null, sugarsG: null, fibreG: null, saltG: null,
      },
    },
  })
  const container = await mount()
  await settle(() =>
    assert.match(container.textContent, /Product data is incomplete/),
  )
  await act(async () => {
    buttonByText(container, 'Review and complete product data').click()
  })
  const destination = push.mock.calls.at(-1)[0]
  assert.doesNotMatch(destination, /[?&]size=/)
  assert.match(destination, /fromBarcodeScan=1/)
})

test('scan page requires review when OFF package unit is unknown', async () => {
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '3017620422003'
  graphqlImpl = async () => ({
    foodProductByBarcode: {
      product: null,
      openFoodFacts: {
        barcode: '3017620422003', brand: null, name: 'Unknown unit', url: '',
        size: 100, sizeUnit: null, numServings: 1,
        nutritionalInfoSize: 100, nutritionalInfoUnit: 'g',
        energyKcal: 1, proteinG: 2, fatG: 3, carbsG: 4,
        saturatedFatG: null, sugarsG: null, fibreG: null, saltG: null,
      },
    },
  })
  const container = await mount()
  await settle(() =>
    assert.match(container.textContent, /Product data is incomplete/),
  )
})

test('scan page does not offer staff-only product creation to regular users', async () => {
  session = { user: { isStaff: false } }
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '3017620422003'
  graphqlImpl = async () => ({
    foodProductByBarcode: {
      product: null,
      openFoodFacts: {
        barcode: '3017620422003', brand: null, name: 'Found food', url: '',
        size: 100, sizeUnit: 'g', numServings: 1,
        nutritionalInfoSize: 100, nutritionalInfoUnit: 'g',
        energyKcal: 1, proteinG: 2, fatG: 3, carbsG: 4,
        saturatedFatG: null, sugarsG: null, fibreG: null, saltG: null,
      },
    },
  })
  const container = await mount()
  await settle(() =>
    assert.match(container.textContent, /A staff user must review and create/),
  )
  assert.equal(buttonByText(container, 'Create product from this data'), undefined)
})

test.each([['Id', 'day 7', 'day+7'], ['Date', '2026-10-01', '2026-10-01'], ['Date', '', '']])('scan page reports unknown barcodes %s', async (selector, value, encoded) => {
  scanSearchParams = new URLSearchParams([
    ['mode', 'intake'],
    [`day${selector}`, value],
  ])
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '123'
  graphqlImpl = async () => ({
    foodProductByBarcode: { product: null, openFoodFacts: null },
  })
  const container = await mount()
  await settle(() =>
    assert.match(container.textContent, /No product found for barcode 123/),
  )
  await act(async () => {
    buttonByText(container, 'Review and create product').click()
  })
  assert.equal(
    push.mock.calls.at(-1)[0],
    `/products/new?barcode=123&fromBarcodeScan=1&fromMealLog=1&intakeDay${selector}=${encoded}`,
  )
})

test('unknown meal-scan barcodes open creation with meal continuation', async () => {
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '123'
  graphqlImpl = async () => ({
    foodProductByBarcode: { product: null, openFoodFacts: null },
  })
  const container = await mount()
  await settle(() => assert.match(container.textContent, /No product found/))
  await act(async () => {
    buttonByText(container, 'Review and create product').click()
  })
  assert.equal(
    push.mock.calls.at(-1)[0],
    '/products/new?barcode=123&fromBarcodeScan=1&fromMealLog=1',
  )
})

test('unknown barcodes keep manual creation staff-only', async () => {
  session = { user: { isStaff: false } }
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '123'
  graphqlImpl = async () => ({
    foodProductByBarcode: { product: null, openFoodFacts: null },
  })
  const container = await mount()
  await settle(() => assert.match(
    container.textContent,
    /A staff user must review and create this product/,
  ))
  assert.equal(buttonByText(container, 'Review and create product'), undefined)
})

test('scan page shows lookup error messages', async () => {
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '123'
  const consoleError = vi.spyOn(console, 'error').mockImplementation(() => {})
  graphqlImpl = async () => {
    throw new Error('network down')
  }
  const container = await mount()
  await settle(() => assert.match(container.textContent, /network down/))
  assert.ok(container.querySelector('[role="alert"]'))
  assert.match(consoleError.mock.calls[0][0], /Failed to fetch most-used foods/)
})

test('scan page falls back to a generic message for non-Error failures', async () => {
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '123'
  graphqlImpl = async (operation) => {
    if (operation.includes('MostUsedFoods')) return { mostUsedFoods: [] }
    throw 'boom'
  }
  const container = await mount()
  await settle(() =>
    assert.match(container.textContent, /Barcode lookup failed/),
  )
})

test('scan page offers manual entry when the camera is unsupported', async () => {
  supported = false
  const container = await mount()
  await settle(() =>
    assert.match(
      container.textContent,
      /Camera barcode scanning is not available here/,
    ),
  )
  await act(async () => {
    buttonByText(container, 'Enter a barcode manually').click()
  })
  assert.ok(container.querySelector('#barcode-input'))
})

test('scan page falls back when the detector cannot be created', async () => {
  supported = true
  detector = null
  const container = await mount()
  await settle(() =>
    assert.match(
      container.textContent,
      /Camera barcode scanning is not available here/,
    ),
  )
})

test('scan page falls back when the camera stream cannot start', async () => {
  supported = true
  detector = {}
  cameraResult = null
  const container = await mount()
  await settle(() =>
    assert.match(
      container.textContent,
      /Camera barcode scanning is not available here/,
    ),
  )
})

test('scan page stops the camera when no barcode is detected', async () => {
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = null
  const container = await mount()
  await settle(() =>
    assert.match(
      container.textContent,
      /Camera barcode scanning is not available here/,
    ),
  )
  assert.deepEqual(stopCalls, [cameraResult])
})

test('scan page switches to manual entry from the camera view', async () => {
  supported = true
  detector = {}
  let resolveCamera
  cameraResult = new Promise((resolve) => {
    resolveCamera = resolve
  })
  const container = await mount()
  await act(async () => {})
  await act(async () => {
    buttonByText(container, 'Type barcode instead').click()
  })
  assert.ok(container.querySelector('#barcode-input'))
  const stream = { getTracks: () => [] }
  await act(async () => {
    resolveCamera(stream)
  })
  assert.deepEqual(stopCalls, [stream])
})

test('scan page stops an active scan when switching to manual entry', async () => {
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  let resolveScan
  scanResult = new Promise((resolve) => {
    resolveScan = resolve
  })
  const container = await mount()
  await settle(() =>
    assert.match(container.textContent, /Point the camera at a product barcode/),
  )
  await act(async () => {
    buttonByText(container, 'Type barcode instead').click()
  })
  assert.ok(container.querySelector('#barcode-input'))
  assert.equal(scanSignals.at(-1).aborted, true)
  assert.deepEqual(stopCalls, [cameraResult])
  await act(async () => {
    resolveScan('3017620422003')
  })
  assert.equal(graphqlCalls.length, 1)
})

test('scan page looks up manually entered barcodes', async () => {
  supported = false
  const container = await mount()
  await settle(() =>
    assert.match(
      container.textContent,
      /Camera barcode scanning is not available here/,
    ),
  )
  await act(async () => {
    buttonByText(container, 'Enter a barcode manually').click()
  })
  fireEvent.change(container.querySelector('#barcode-input'), {
    target: { value: '3017620422003' },
  })
  graphqlImpl = async () => ({
    foodProductByBarcode: {
      product: { id: 'p9', name: 'Manual', brand: null, size: 1, sizeUnit: 'g' },
      openFoodFacts: null,
    },
  })
  await act(async () => {
    fireEvent.submit(container.querySelector('form'))
  })
  await settle(() => assert.equal(push.mock.calls.length, 1))
  assert.equal(push.mock.calls[0][0], '/intakes/new?productId=p9')
  assert.deepEqual(graphqlCalls.at(-1)[1], { barcode: '3017620422003' })
})

test('scan page ignores empty manual submissions', async () => {
  supported = false
  const container = await mount()
  await settle(() =>
    assert.match(
      container.textContent,
      /Camera barcode scanning is not available here/,
    ),
  )
  await act(async () => {
    buttonByText(container, 'Enter a barcode manually').click()
  })
  await act(async () => {
    fireEvent.submit(container.querySelector('form'))
  })
  assert.equal(graphqlCalls.length, 1)
})

test('scan page disables manual lookup while searching', async () => {
  supported = false
  const container = await mount()
  await settle(() =>
    assert.match(
      container.textContent,
      /Camera barcode scanning is not available here/,
    ),
  )
  await act(async () => {
    buttonByText(container, 'Enter a barcode manually').click()
  })
  fireEvent.change(container.querySelector('#barcode-input'), {
    target: { value: '3017620422003' },
  })
  let resolveGraphql
  graphqlImpl = async () =>
    new Promise((resolve) => {
      resolveGraphql = resolve
    })
  await act(async () => {
    fireEvent.submit(container.querySelector('form'))
  })
  const submitButton = buttonByText(container, 'Looking up')
  assert.ok(submitButton)
  assert.equal(submitButton.disabled, true)
  await act(async () => {
    resolveGraphql({
      foodProductByBarcode: {
        product: { id: 'p1', name: 'A', brand: null, size: 1, sizeUnit: 'g' },
        openFoodFacts: null,
      },
    })
  })
  await settle(() => assert.equal(push.mock.calls.length, 1))
  assert.equal(push.mock.calls[0][0], '/intakes/new?productId=p1')
})

test('scan page restarts the camera after a result', async () => {
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  scanResult = '123'
  graphqlImpl = async () => ({
    foodProductByBarcode: {
      product: null,
      openFoodFacts: null,
    },
  })
  const container = await mount()
  await settle(() =>
    assert.match(container.textContent, /No product found/),
  )
  assert.equal(graphqlCalls.length, 2)
  await act(async () => {
    buttonByText(container, 'Scan another').click()
  })
  await settle(() => assert.equal(graphqlCalls.length, 3))
  assert.deepEqual(graphqlCalls.at(-1)[1], { barcode: '123' })
})

test('scan page stops the camera stream when unmounted mid-start', async () => {
  supported = true
  detector = {}
  let resolveCamera
  cameraResult = new Promise((resolve) => {
    resolveCamera = resolve
  })
  await mount()
  await act(async () => {})
  await act(async () => {
    mountedView.unmount()
  })
  mountedView = undefined
  const stream = { getTracks: () => [] }
  await act(async () => {
    resolveCamera(stream)
  })
  assert.ok(stopCalls.includes(stream))
})

test('scan page does not acquire a camera after detector startup is cancelled', async () => {
  supported = true
  let resolveDetector
  detector = new Promise((resolve) => {
    resolveDetector = resolve
  })
  await mount()
  await settle(() => assert.equal(detectorCreateCalls, 1))
  await act(async () => {
    mountedView.unmount()
  })
  mountedView = undefined
  await act(async () => {
    resolveDetector({})
  })
  assert.equal(cameraStartCalls, 0)
})

test('scan page stops the camera stream when unmounted mid-scan', async () => {
  supported = true
  detector = {}
  cameraResult = { getTracks: () => [] }
  let resolveScan
  scanResult = new Promise((resolve) => {
    resolveScan = resolve
  })
  const container = await mount()
  await settle(() =>
    assert.match(container.textContent, /Point the camera at a product barcode/),
  )
  await act(async () => {
    mountedView.unmount()
  })
  mountedView = undefined
  assert.ok(stopCalls.includes(cameraResult))
  await act(async () => {
    resolveScan('3017620422003')
  })
  assert.equal(graphqlCalls.length, 1)
})
