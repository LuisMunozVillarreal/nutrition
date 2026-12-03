import { useEffect, useRef, useState } from 'react'
import { readCapturedLabel, storeCapturedLabel } from '@/lib/captured-label-draft'
import { captureVideoFrame, startCameraStream, stopCameraStream } from '@/lib/barcodeScanner'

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
  onBack: () => void
  onChooseFiles: () => void
  onDraft: (nonce: string) => void
}

export default function LabelCapture({ onBack, onChooseFiles, onDraft }: CaptureActions) {
  const video = useRef<HTMLVideoElement>(null)
  const [camera, setCamera] = useState<'starting' | 'active' | 'unavailable'>('starting')

  const [photos, setPhotos] = useState<Array<{ id: number; file: File }>>([])
  const [reading, setReading] = useState(false)
  const [taking, setTaking] = useState(false)
  const [error, setError] = useState('')
  const generation = useRef(0)
  useEffect(() => () => { generation.current += 1 }, [])

  async function take(index = photos.length) {
    const id = ++generation.current
    setTaking(true)
    setError('')
    try {
      const file = await snapshot(video.current!)
      if (id !== generation.current) return
      const next = [...photos]
      next[index] = { id, file }
      setPhotos(next)
    } catch {
      if (id === generation.current) setError('Could not take the photo. Try again.')
    } finally {
      if (id === generation.current) setTaking(false)
    }
  }

  async function readLabels() {
    const id = ++generation.current
    setReading(true)
    setError('')
    try {
      const result = await readCapturedLabel(photos.map(photo => photo.file))
      if (id !== generation.current) return
      onDraft(storeCapturedLabel(result))
    } catch {
      if (id !== generation.current) return
      setError('Could not read the labels. Check the photos and try again.')
      setCamera('starting')
      setReading(false)
    }
  }

  useEffect(() => {
    if (reading) return
    const controller = new AbortController()
    let active: MediaStream | null = null
    void startCameraStream(video.current!, controller.signal).then(stream => {
      if (controller.signal.aborted) {
        stopCameraStream(stream)
        return
      }
      active = stream
      setCamera(stream ? 'active' : 'unavailable')
    })
    return () => {
      controller.abort()
      stopCameraStream(active)
    }
  }, [reading])

  return (
    <section className="max-w-4xl space-y-4">
      <h1 className="page-title">Capture label</h1>
      <video hidden={reading || camera === 'unavailable'} ref={video} aria-label="Label camera" muted playsInline className="w-full rounded-lg bg-slate-900 object-contain" />
      {camera === 'starting' && <p role="status">Starting camera...</p>}
      {camera === 'unavailable' && !reading && (
        <div>
          <p role="alert">Camera unavailable. Check camera permissions or choose photos from your device.</p>
          <button type="button" className="btn btn-secondary" onClick={onChooseFiles}>Choose label photos instead</button>
        </div>
      )}
      <p>Photograph the product name, serving size and nutrition table. Keep each panel in focus.</p>
      {error && <p role="alert">{error}</p>}
      <button type="button" className="btn btn-primary" disabled={reading || taking || camera !== 'active' || photos.length >= 4} onClick={() => take()}>Take photo</button>
      <p aria-live="polite">{photos.length} of 4 photos selected</p>
      <ol className="grid gap-4 sm:grid-cols-2">
        {photos.map(({ id, file }, index) => (
          <li key={id} className="space-y-2">
            <Preview file={file} number={index + 1} />
            <div className="flex gap-3">
              <button type="button" className="btn btn-secondary" disabled={reading || taking || camera !== 'active'} onClick={() => take(index)}>Retake photo {index + 1}</button>
              <button type="button" className="btn btn-secondary" disabled={reading || taking} onClick={() => setPhotos(photos.filter(photo => photo.id !== id))}>Remove photo {index + 1}</button>
            </div>
          </li>
        ))}
      </ol>
      <p>Read labels sends only the selected photos to Gemini for review.</p>
      <div className="flex gap-3">
        <button type="button" className="btn btn-primary" disabled={reading || taking || !photos.length} onClick={readLabels}>
          {reading ? 'Reading labels...' : 'Read labels'}
        </button>
        <button type="button" className="btn btn-secondary" onClick={() => { generation.current += 1; onBack() }}>Back to barcode</button>
      </div>
    </section>
  )
}
