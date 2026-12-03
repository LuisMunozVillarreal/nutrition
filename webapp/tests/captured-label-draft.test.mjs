// @vitest-environment jsdom
import assert from 'node:assert/strict'
import { afterEach, test, vi } from 'vitest'
import { readCapturedLabel, storeCapturedLabel, takeCapturedLabel } from '../src/lib/captured-label-draft'

const { compress, request, getSession } = vi.hoisted(() => ({ compress: vi.fn(), request: vi.fn(), getSession: vi.fn() }))
vi.mock('@/app/products/new/labelPhoto', () => ({ labelPhoto: compress }))
vi.mock('@/lib/graphql', () => ({ gql: String.raw, graphqlRequest: request }))
vi.mock('next-auth/react', () => ({ getSession }))
afterEach(() => { vi.resetAllMocks(); vi.useRealTimers() })

const alice = { user: { email: 'alice@example.com' } }
test('the scanner reads one bounded batch and receives the same ordered JPEGs and editable strings', async () => {
  getSession.mockResolvedValue(alice)
  const files = ['front', 'back'].map(name => new File([], name))
  const photos = ['data:image/jpeg;base64,AAAA', 'data:image/jpeg;base64,BBBB']
  compress.mockResolvedValueOnce(photos[0]).mockResolvedValueOnce(photos[1])
  request.mockResolvedValue({ extractProductLabel: { draftJson: JSON.stringify({ name: 'Tea', fatG: 0, size: null, notes: {} }) } })
  assert.deepEqual(await readCapturedLabel(files), { photos, draft: { name: 'Tea', fatG: '0', size: null, notes: null } })
  assert.deepEqual(compress.mock.calls, files.map(file => [file, 2]))
  assert.match(request.mock.calls[0][0], /mutation ExtractProductLabel/)
  assert.deepEqual(request.mock.calls[0][1], { photos })
  for (const invalid of [[], Array(5).fill(files[0])]) await assert.rejects(() => readCapturedLabel(invalid))
  assert.equal(request.mock.calls.length, 1)
})

const value = { draft: { name: 'Tea' }, photos: ['data:image/jpeg;base64,AAAA'] }
test('only the newest nonce works, once, for the storing account', async () => {
  getSession.mockResolvedValue(alice)
  const old = storeCapturedLabel(value)
  const nonce = storeCapturedLabel(value)
  assert.notEqual(old, nonce)
  assert.match(nonce, /^[a-zA-Z0-9_-]+$/)
  assert.equal(await takeCapturedLabel(old, alice.user.email), null)
  assert.deepEqual(await takeCapturedLabel(nonce, alice.user.email), value)
  assert.equal(await takeCapturedLabel(nonce, alice.user.email), null)
  const switched = storeCapturedLabel(value)
  assert.equal(await takeCapturedLabel(switched, 'bob@example.com'), null)
  assert.equal(await takeCapturedLabel(switched, alice.user.email), null)
})

test('the transfer expires even if timers were suspended', async () => {
  vi.useFakeTimers()
  getSession.mockResolvedValue(alice)
  let nonce = storeCapturedLabel(value)
  vi.setSystemTime(Date.now() + 5 * 60_000)
  assert.equal(await takeCapturedLabel(nonce, alice.user.email), null)
  nonce = storeCapturedLabel(value)
  vi.advanceTimersByTime(5 * 60_000)
  assert.equal(await takeCapturedLabel(nonce, alice.user.email), null)
})

test('a label read by one account cannot be transferred after an account switch during extraction', async () => {
  getSession.mockResolvedValueOnce(alice).mockResolvedValue({ user: { email: 'bob@example.com' } })
  compress.mockResolvedValue(value.photos[0])
  request.mockResolvedValue({ extractProductLabel: { draftJson: '{}' } })
  const { draft, photos } = await readCapturedLabel([new File([], 'front')])
  assert.equal(await takeCapturedLabel(storeCapturedLabel({ draft, photos }), 'bob@example.com'), null)
})

test('a missing account or failed session lookup cannot reveal a transfer', async () => {
  getSession.mockResolvedValueOnce(null).mockRejectedValueOnce(new Error('offline'))
  assert.equal(await takeCapturedLabel(storeCapturedLabel(value), null), null)
  assert.equal(await takeCapturedLabel(storeCapturedLabel(value), alice.user.email), null)
})
