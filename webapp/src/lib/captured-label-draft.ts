import { getSession } from 'next-auth/react'
import { gql, graphqlRequest } from '@/lib/graphql'
import { labelPhoto } from '@/app/products/new/labelPhoto'

const EXTRACT = gql`
  mutation ExtractProductLabel($photos: [String!]!) {
    extractProductLabel(photos: $photos) { draftJson }
  }
`

export interface CapturedLabel {
  draft: Record<string, string | null>
  photos: string[]
}

export async function readLabelPhotos(files: File[], signal?: AbortSignal): Promise<CapturedLabel> {
  if (!files.length || files.length > 4) throw new Error('Choose one to four label photos.')
  const photos: string[] = []
  for (const file of files) {
    photos.push(await labelPhoto(file, files.length))
    signal?.throwIfAborted()
  }
  const result = await graphqlRequest<{ extractProductLabel: { draftJson: string } }>(EXTRACT, { photos })
  const values = JSON.parse(result.extractProductLabel.draftJson)
  if (!values || typeof values !== 'object' || Array.isArray(values)) throw new Error('Invalid draft')
  const draft = Object.fromEntries(Object.entries(values).map(([key, value]) =>
    [key, typeof value === 'number' || typeof value === 'string' ? String(value) : null]))
  return { draft, photos }
}

function currentOwner() {
  return getSession({ broadcast: false }).then(session => session?.user?.email ?? null, () => null)
}

// Bind the JPEGs to the session at capture, not the session when Gemini finishes.
const owners = new WeakMap<string[], Promise<string | null>>()
export async function readCapturedLabel(photos: File[], signal?: AbortSignal): Promise<CapturedLabel> {
  const owner = currentOwner()
  const value = await readLabelPhotos(photos, signal)
  owners.set(value.photos, owner)
  return value
}

const lifetime = 5 * 60_000
let transfer: {
  nonce: string
  value: CapturedLabel
  owner: Promise<string | null>
  expires: number
  timer: ReturnType<typeof setTimeout>
} | null = null

export function storeCapturedLabel(value: CapturedLabel): string {
  if (transfer) clearTimeout(transfer.timer)
  const nonce = crypto.randomUUID()
  transfer = {
    nonce, value, owner: owners.get(value.photos) ?? currentOwner(), expires: Date.now() + lifetime,
    timer: setTimeout(() => { transfer = null }, lifetime),
  }
  return nonce
}

export async function takeCapturedLabel(nonce: string, account: string | null): Promise<CapturedLabel | null> {
  if (transfer?.nonce !== nonce) return null
  const { value, expires, owner, timer } = transfer
  transfer = null
  clearTimeout(timer)
  return account && await owner === account && Date.now() < expires ? value : null
}
