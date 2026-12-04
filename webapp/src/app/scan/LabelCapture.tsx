import { useEffect, useRef, useState } from 'react'
import { readCapturedLabel, storeCapturedLabel } from '@/lib/captured-label-draft'
import { captureVideoFrame } from '@/lib/barcodeScanner'

async function snapshot(video: HTMLVideoElement): Promise<File> {
  const canvas = document.createElement('canvas')
  if (captureVideoFrame(video, canvas)) {
    const blob = await new Promise<Blob | null>(resolve => canvas.toBlob(resolve, 'image/jpeg', 0.95))
    if (blob) return new File([blob], 'label.jpg', { type: blob.type })
  }
  throw new Error('No camera frame available. Try taking the photo again.')
}

function Preview({ file, number }: { file: File; number: number }) {
  const image = useRef<HTMLImageElement>(null)
  useEffect(() => {
    const url = URL.createObjectURL(file)
    image.current!.src = url
    return () => URL.revokeObjectURL(url)
  }, [file])
  // This local blob URL never goes through the image optimizer.
  // eslint-disable-next-line @next/next/no-img-element
  return <img ref={image} alt={`Label photo ${number}`} className="max-h-40 rounded object-contain" />
}

type CaptureActions = {
  video: HTMLVideoElement
  session: AbortSignal
  onSelection: (selected: boolean) => void
  likely: boolean
  onDraft: (nonce: string) => void
}

export default function LabelCapture({ video, session, likely, onSelection, onDraft }: CaptureActions) {
  const [photos, setPhotos] = useState<Array<{ id: number; file: File }>>([])
  const [reading, setReading] = useState(false)
  const [taking, setTaking] = useState(false)
  const [error, setError] = useState('')
  const selection = useRef(new AbortController())
  const nextPhotoId = useRef(0)

  function discard() {
    selection.current.abort()
    selection.current = new AbortController()
    setPhotos([])
    setTaking(false)
    setReading(false)
    setError('')
    onSelection(false)
  }

  async function take(index = photos.length) {
    const signal = AbortSignal.any([session, selection.current.signal])
    onSelection(true)
    setTaking(true)
    setError('')
    try {
      const file = await snapshot(video)
      if (signal.aborted) return
      const next = [...photos]
      next[index] = { id: ++nextPhotoId.current, file }
      setPhotos(next)
    } catch {
      if (signal.aborted) return
      setError('Could not take the photo. Try again.')
      onSelection(photos.length > 0)
    } finally {
      if (!signal.aborted) setTaking(false)
    }
  }

  async function readLabels() {
    const signal = AbortSignal.any([session, selection.current.signal])
    setReading(true)
    setError('')
    try {
      const result = await readCapturedLabel(photos.map(photo => photo.file), signal)
      if (signal.aborted) return
      onDraft(storeCapturedLabel(result))
    } catch {
      if (signal.aborted) return
      setError('Could not read the labels. Check the photos and try again.')
      setReading(false)
    }
  }

  return (
    <section aria-label="Label photos" className="space-y-4">
      <p role="status">{likely ? 'Label detected. Take a photo when the text is in focus.' : 'Photograph the product name, serving size and nutrition table.'}</p>
      {error && <p role="alert">{error}</p>}
      <button type="button" className="btn btn-primary" disabled={reading || taking || photos.length >= 4} onClick={() => take()}>Take photo</button>
      <p aria-live="polite">{photos.length} of 4 photos selected</p>
      <ol className="grid gap-4 sm:grid-cols-2">
        {photos.map(({ id, file }, index) => (
          <li key={id} className="space-y-2">
            <Preview file={file} number={index + 1} />
            <div className="flex gap-3">
              <button type="button" className="btn btn-secondary" disabled={reading || taking} onClick={() => take(index)}>Retake photo {index + 1}</button>
              <button type="button" className="btn btn-secondary" disabled={reading || taking} onClick={() => {
                setPhotos(photos.filter(photo => photo.id !== id))
                onSelection(photos.length > 1)
              }}>Remove photo {index + 1}</button>
            </div>
          </li>
        ))}
      </ol>
      <p>Read labels sends only the selected photos to Gemini for review.</p>
      <div className="flex gap-3">
        <button type="button" className="btn btn-primary" disabled={reading || taking || !photos.length} onClick={readLabels}>
          {reading ? 'Reading labels...' : 'Read labels'}
        </button>
        {(taking || photos.length > 0) && <button type="button" className="btn btn-secondary" onClick={discard}>Discard photos</button>}
      </div>
    </section>
  )
}
