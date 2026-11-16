import assert from 'node:assert/strict'
import { afterEach, test, vi } from 'vitest'
import React from 'react'
import { JSDOM } from 'jsdom'

const dom = new JSDOM('<!doctype html><html><body></body></html>', { url: 'http://localhost/' })
for (const key of ['window', 'document', 'navigator', 'HTMLElement', 'Node', 'Event', 'MouseEvent', 'getComputedStyle']) {
  Object.defineProperty(globalThis, key, { configurable: true, value: dom.window[key] })
}
globalThis.IS_REACT_ACT_ENVIRONMENT = true
const rtl = await import('@testing-library/react')
const { act, fireEvent, render } = rtl.default ?? rtl
let view
let session = { user: { isStaff: false } }
const push = vi.fn()
const products = [
  { id: 'p1', name: 'Rolled oats', brand: null, size: 500, sizeUnit: 'g' },
  { id: 'p2', name: 'Milk', brand: 'Farm', size: 1, sizeUnit: 'l' },
]
let request = vi.fn(async () => ({ foodProducts: products }))
vi.doMock('next-auth/react', () => ({ useSession: () => ({ data: session }) }))
vi.doMock('next/navigation', () => ({ useRouter: () => ({ push }) }))
vi.doMock('@/lib/graphql', () => ({
  gql: (parts, ...values) => String.raw({ raw: parts }, ...values),
  graphqlRequest: (...args) => request(...args),
}))
afterEach(async () => {
  await act(async () => { view?.unmount() })
  view = undefined
  session = { user: { isStaff: false } }
  request = vi.fn(async () => ({ foodProducts: products }))
  push.mockClear()
})

test('Products searches names and brands without requiring a barcode and preserves staff controls', async () => {
  const { default: Page } = await import('../src/app/products/page.tsx')
  await act(async () => { view = render(React.createElement(Page)) })
  const input = view.queryByRole('searchbox', { name: 'Search products' })
  assert.ok(input, 'Products must offer a labelled search input')
  fireEvent.change(input, { target: { value: '  OATS ' } })
  assert.ok(view.queryByText('Rolled oats'))
  assert.equal(view.queryByText('Milk'), null)
  fireEvent.change(input, { target: { value: 'fArM' } })
  assert.ok(view.queryByText('Milk'))
  assert.equal(view.queryByText('Rolled oats'), null)
  fireEvent.click(view.getByText('Milk'))
  assert.equal(push.mock.calls.length, 0)
  assert.equal(view.queryByText('New Product'), null)
  fireEvent.change(input, { target: { value: 'missing' } })
  assert.ok(view.queryByText('No products match your search.'))
  fireEvent.change(input, { target: { value: '   ' } })
  assert.ok(view.queryByText('Rolled oats'))
  assert.ok(view.queryByText('Milk'))
  session = { user: { isStaff: true } }
  view.rerender(React.createElement(Page))
  fireEvent.click(view.getByText('Milk'))
  assert.equal(push.mock.calls.at(-1)[0], '/products/p2')
  assert.ok(view.queryByText('New Product'))
  assert.equal(request.mock.calls.length, 1)
})
