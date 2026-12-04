'use client'

import {
  useCallback,
  useEffect,
  useRef,
  useState,
  type FormEvent,
} from 'react'

import { useRouter, useSearchParams } from 'next/navigation'
import Link from 'next/link'
import { startLabelDetection } from '@/lib/labelDetection'
import LabelCapture from './LabelCapture'
import { useSession } from 'next-auth/react'
import { graphqlRequest, gql } from '@/lib/graphql'
import {
  type BarcodeDetectorLike,
  captureVideoFrame,
  createBarcodeDetector,
  readBarcodeFromVideo,
  startCameraStream,
  stopCameraStream,
} from '@/lib/barcodeScanner'

const LOOKUP_QUERY = gql`
  query FoodProductByBarcode($barcode: String!) {
    foodProductByBarcode(barcode: $barcode) {
      product { id name brand size sizeUnit }
      openFoodFacts {
        barcode brand name url size sizeUnit numServings
        nutritionalInfoSize nutritionalInfoUnit
        energyKcal proteinG fatG carbsG saturatedFatG sugarsG fibreG saltG
      }
    }
  }
`

const FOOD_SEARCH_QUERY = gql`
  query SearchFoodProducts {
    foodProducts { id name brand size sizeUnit }
  }
`

const MOST_USED_QUERY = gql`
  query MostUsedFoods {
    mostUsedFoods {
      servingId foodId name brand servingSize servingUnit useCount
    }
  }
`

interface LocalProduct {
  id: string
  name: string
  brand: string | null
  size: number
  sizeUnit: string
}

export interface OpenFoodFactsDraft {
  barcode: string
  brand: string | null
  name: string
  url: string
  size: number | null
  sizeUnit: string | null
  numServings: number
  nutritionalInfoSize: number
  nutritionalInfoUnit: string
  energyKcal: number | null
  proteinG: number | null
  fatG: number | null
  carbsG: number | null
  saturatedFatG: number | null
  sugarsG: number | null
  fibreG: number | null
  saltG: number | null
}

interface BarcodeLookupResult {
  foodProductByBarcode: {
    product: LocalProduct | null
    openFoodFacts: OpenFoodFactsDraft | null
  }
}

interface MostUsedFood {
  servingId: string
  foodId: string
  name: string
  brand: string | null
  servingSize: number
  servingUnit: string
  useCount: number
}

type CameraState = 'starting' | 'active' | 'stopped' | 'unavailable'

const DRAFT_QUERY_FIELDS: Array<keyof OpenFoodFactsDraft> = [
  'barcode',
  'brand',
  'name',
  'size',
  'sizeUnit',
  'numServings',
  'nutritionalInfoSize',
  'nutritionalInfoUnit',
  'energyKcal',
  'proteinG',
  'fatG',
  'carbsG',
  'saturatedFatG',
  'sugarsG',
  'fibreG',
  'saltG',
]

const REQUIRED_NUTRIENTS: Array<
  'energyKcal' | 'proteinG' | 'fatG' | 'carbsG'
> = ['energyKcal', 'proteinG', 'fatG', 'carbsG']

function FoodResults({ query, onSelect }: {
  query: string
  onSelect: (id: string) => void
}) {
  const [products, setProducts] = useState<LocalProduct[] | null>(null)
  const [failed, setFailed] = useState(false)

  useEffect(() => {
    graphqlRequest<{ foodProducts: LocalProduct[] }>(FOOD_SEARCH_QUERY)
      .then(({ foodProducts }) => setProducts(foodProducts))
      .catch(() => setFailed(true))
  }, [])

  if (failed) return <p role="alert">Could not load foods. Clear the search to try again.</p>
  if (!products) return <p role="status">Loading foods...</p>
  const matches = products.filter((product) =>
    `${product.brand ?? ''} ${product.name}`.toLowerCase().includes(query),
  )
  if (!matches.length) return <p role="status">No matching foods.</p>

  return (
    <ul className="max-h-64 overflow-y-auto rounded-xl border border-[var(--line)] bg-[var(--surface)]">
      {matches.map((product) => (
        <li key={product.id}>
          <button
            type="button"
            onClick={() => onSelect(product.id)}
            className="flex w-full items-center justify-between gap-3 px-4 py-3 text-left hover:bg-[var(--soft)] focus-visible:bg-[var(--soft)]"
          >
            <span className="font-medium">{product.brand} {product.name}</span>
            <span className="shrink-0 text-sm text-[var(--muted)]">{product.size} {product.sizeUnit}</span>
          </button>
        </li>
      ))}
    </ul>
  )
}

function ScanPageContent({ isStaff, intakeMode, productMode, intakeDayId, intakeDayDate, intakeDetails }: { isStaff: boolean; intakeMode: boolean; productMode: boolean; intakeDayId: string | null; intakeDayDate: string | null; intakeDetails: string }) {
  const router = useRouter()
  const foodSearchRef = useRef<HTMLInputElement>(null)
  const videoRef = useRef<HTMLVideoElement>(null)
  const canvasRef = useRef<HTMLCanvasElement>(null)
  const lookupGenerationRef = useRef(0)
  const leavingRef = useRef(false)
  const scanControllerRef = useRef<AbortController | null>(null)
  const [live, setLive] = useState<{ video: HTMLVideoElement; detector: BarcodeDetectorLike | null; signal: AbortSignal } | null>(null)
  const [cameraAttempt, setCameraAttempt] = useState(0)
  const [likelyLabel, setLikelyLabel] = useState(false)
  const photoSelection = useRef(false)
  const [hasSelection, setHasSelection] = useState(false)
  const [frameCaptured, setFrameCaptured] = useState(false)
  const [cameraState, setCameraState] = useState<CameraState>('starting')
  const [manual, setManual] = useState(false)
  const [foodSearch, setFoodSearch] = useState('')
  const query = foodSearch.trim().toLowerCase()
  const cameraPaused = manual || Boolean(query)
  const [knownBarcode, setKnownBarcode] = useState<string>()
  const [barcodeInput, setBarcodeInput] = useState('')
  const [searching, setSearching] = useState(false)
  const [lookup, setLookup] = useState<{
    barcode: string
    result: BarcodeLookupResult['foodProductByBarcode']
  } | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [scanKey, setScanKey] = useState(0)
  const [mostUsedFoods, setMostUsedFoods] = useState<MostUsedFood[]>([])

  const navigate = useCallback((destination: string) => {
    if (leavingRef.current) return
    leavingRef.current = true
    lookupGenerationRef.current += 1
    scanControllerRef.current?.abort()
    router.push(destination)
  }, [router])

  useEffect(() => {
    if (productMode) return
    let cancelled = false
    const loadMostUsedFoods = async () => {
      try {
        const result = await graphqlRequest<{ mostUsedFoods?: MostUsedFood[] }>(
          MOST_USED_QUERY,
        )
        if (!cancelled) setMostUsedFoods(result.mostUsedFoods ?? [])
      } catch (loadError) {
        console.error('Failed to fetch most-used foods', loadError)
      }
    }
    void loadMostUsedFoods()
    return () => { cancelled = true }
  }, [productMode])

  const selectProduct = useCallback((id: string) => {
    const params = new URLSearchParams(intakeDetails)
    if (intakeDayId) params.set('dayId', intakeDayId)
    else if (intakeDayDate !== null) params.set('dayDate', intakeDayDate)
    params.set('productId', id)
    navigate(`/intakes/new?${params.toString()}`)
  }, [intakeDayId, intakeDayDate, intakeDetails, navigate])

  const searchBarcode = useCallback(async (barcode: string) => {
    if (leavingRef.current) return
    const generation = ++lookupGenerationRef.current
    setSearching(true)
    setKnownBarcode(barcode)
    setError(null)
    try {
      const res = await graphqlRequest<BarcodeLookupResult>(LOOKUP_QUERY, {
        barcode,
      })
      if (generation !== lookupGenerationRef.current || leavingRef.current) return
      const result = res.foodProductByBarcode
      if (result.product) {
        if (productMode) {
          setLookup({ barcode, result })
          return
        }
        selectProduct(result.product.id)
        return
      }
      setLookup({ barcode, result })
    } catch (err) {
      if (generation !== lookupGenerationRef.current || leavingRef.current) return
      setLookup(null)
      setError(
        err instanceof Error ? err.message : 'Barcode lookup failed',
      )
    } finally {
      if (generation === lookupGenerationRef.current) setSearching(false)
    }
  }, [selectProduct, productMode])

  useEffect(() => () => {
    lookupGenerationRef.current += 1
  }, [intakeDayId, intakeDayDate, intakeDetails])

  const cameraEnabled = !query && (isStaff || !manual)
  useEffect(() => {
    if (!cameraEnabled) return
    const controller = new AbortController()
    scanControllerRef.current = controller
    const { signal } = controller
    const video = videoRef.current!
    const start = async () => {
      const detector = await createBarcodeDetector()
      if (signal.aborted) return
      if (!detector && !isStaff) {
        setCameraState('unavailable')
        return
      }
      const stream = await startCameraStream(video, signal)
      if (signal.aborted) {
        stopCameraStream(stream)
        return
      }
      if (!stream) {
        setCameraState('unavailable')
        return
      }
      signal.addEventListener('abort', () => stopCameraStream(stream), { once: true })
      if (isStaff) {
        const stop = startLabelDetection(video, likely => {
          if (!signal.aborted) setLikelyLabel(likely)
        })
        signal.addEventListener('abort', stop, { once: true })
      }
      setLive({ video, detector, signal })
      setCameraState('active')
    }
    void start()
    return () => controller.abort()
  }, [cameraEnabled, cameraAttempt, isStaff])

  useEffect(() => {
    if (cameraPaused || !live?.detector) return
    const controller = new AbortController()
    const signal = AbortSignal.any([controller.signal, live.signal])
    const scan = async () => {
      const value = await readBarcodeFromVideo(live.video, live.detector!, signal)
      if (signal.aborted || photoSelection.current) return
      if (!isStaff) {
        if (value) setFrameCaptured(captureVideoFrame(live.video, canvasRef.current!))
        scanControllerRef.current!.abort()
        setCameraState(value ? 'stopped' : 'unavailable')
      } else if (!value) {
        setLive({ ...live, detector: null })
      }
      if (value) void searchBarcode(value)
    }
    void scan()
    return () => controller.abort()
  }, [live, cameraPaused, isStaff, scanKey, searchBarcode])

  const changeFoodSearch = (value: string) => {
    setFoodSearch(value)
    if (!query && value.trim()) {
      setLive(null)
      setKnownBarcode(undefined)
      setLikelyLabel(false)
      lookupGenerationRef.current += 1
      setSearching(false)
      setError(null)
      setLookup(null)
      setFrameCaptured(false)
      setCameraState('starting')
    }
  }

  const handleManualSubmit = (event: FormEvent) => {
    event.preventDefault()
    const barcode = barcodeInput.trim()
    if (!barcode || photoSelection.current) return
    searchBarcode(barcode)
  }

  const openProductDraft = useCallback((params: URLSearchParams) => {
    params.set('fromBarcodeScan', '1')
    if (!productMode) {
      params.set('fromMealLog', '1')
      if (intakeDayId) params.set('intakeDayId', intakeDayId)
      else if (intakeDayDate !== null) params.set('intakeDayDate', intakeDayDate)
    }
    navigate(`/products/new?${params.toString()}`)
  }, [intakeDayId, intakeDayDate, navigate, productMode])

  const createFromDraft = useCallback(
    (draft: OpenFoodFactsDraft) => {
      const params = new URLSearchParams(intakeDetails)
      for (const field of DRAFT_QUERY_FIELDS) {
        const value = draft[field]
        if (value !== null && value !== undefined) {
          params.set(field, String(value))
        }
      }
      openProductDraft(params)
    },
    [intakeDetails, openProductDraft],
  )

  const createFromBarcode = useCallback((barcode: string | undefined, labelPhotos = false) => {
    const params = new URLSearchParams(intakeDetails)
    if (barcode) params.set('barcode', barcode)
    if (labelPhotos) params.set('labelPhotos', '1')
    openProductDraft(params)
  }, [intakeDetails, openProductDraft])

  // Claim the draft on shutter press, before the browser finishes encoding the still.
  const updateSelection = (selected: boolean) => {
    photoSelection.current = selected
    setHasSelection(selected)
    if (selected) {
      lookupGenerationRef.current += 1
      setSearching(false)
      setLookup(null)
      setError(null)
    } else {
      setScanKey(key => key + 1)
    }
  }

  const restart = () => {
    if (leavingRef.current) return
    lookupGenerationRef.current += 1
    setSearching(false)
    setLookup(null)
    setError(null)
    setManual(false)
    setKnownBarcode(undefined)
    setFrameCaptured(false)
    if (cameraState !== 'active') {
      setLive(null)
      setCameraState('starting')
      setCameraAttempt(n => n + 1)
    }
    setScanKey((key) => key + 1)
  }

  const draft = lookup?.result.openFoodFacts
  const draftIsComplete =
    draft !== null &&
    draft !== undefined &&
    draft.size !== null &&
    draft.sizeUnit !== null &&
    REQUIRED_NUTRIENTS.every((field) => draft[field] !== null)

  return (
    <div className="max-w-4xl">
      <h1 className="page-title mb-6">{intakeMode ? 'Log a meal' : 'Scan Barcode'}</h1>

      {intakeMode && (
        <div className="mb-6 space-y-2">
          <label className="form-label" htmlFor="food-search">Search foods</label>
          <input
            id="food-search"
            ref={foodSearchRef}
            disabled={hasSelection}
            type="search"
            autoFocus
            className="form-input w-full"
            placeholder="Food name or brand"
            value={foodSearch}
            onChange={(event) => changeFoodSearch(event.target.value)}
          />
          {query && (
            <>
              <FoodResults query={query} onSelect={selectProduct} />
              <button
                type="button"
                className="btn btn-secondary"
                onClick={() => {
                  setFoodSearch('')
                  foodSearchRef.current?.focus()
                }}
              >
                Clear search and return to barcode
              </button>
            </>
          )}
        </div>
      )}

      {!productMode && (
        <section aria-labelledby="most-used-heading" className="mb-6">
        <h2 id="most-used-heading" className="mb-3 text-lg font-semibold">
          Your most-used foods
        </h2>
        {mostUsedFoods.length > 0 ? (
          <div className="grid gap-3 sm:grid-cols-3">
            {mostUsedFoods.map((food) => (
              <button
                key={food.servingId}
                type="button"
                onClick={() => {
                  const params = new URLSearchParams(intakeDetails)
                  params.set('servingId', food.servingId)
                  if (intakeDayId) params.set('dayId', intakeDayId)
                  else if (intakeDayDate !== null) params.set('dayDate', intakeDayDate)
                  navigate(`/intakes/new?${params}`)
                }}
                className="rounded-lg border border-slate-300 p-3 text-left hover:bg-slate-50"
              >
                <span className="block font-medium">
                  {food.brand ? `${food.brand} ` : ''}{food.name}
                </span>
                <span className="block text-sm text-slate-500">
                  {food.servingSize} {food.servingUnit}
                </span>
              </button>
            ))}
          </div>
        ) : (
          <p className="text-sm text-slate-500">
            Your frequently logged foods will appear here.
          </p>
        )}
        </section>
      )}

      <section data-testid="scanner-panel" hidden={Boolean(query)}>
        {error && (
          <p role="alert" className="mb-4 text-red-600">
            {error}
          </p>
        )}

        {lookup && (
          <div data-testid="scan-result" className="mb-6 space-y-4">
            {lookup.result.product && (
              <div className="rounded-lg border border-slate-300 p-4">
                <h2 className="font-semibold">Product already exists</h2>
                <p className="mt-1">
                  {lookup.result.product.brand
                    ? `${lookup.result.product.brand} `
                    : ''}
                  {lookup.result.product.name}
                </p>
                {isStaff && (
                  <Link
                    href={`/products/${lookup.result.product.id}`}
                    className="mt-2 inline-block text-slate-600 underline"
                  >
                    View Product
                  </Link>
                )}
              </div>
            )}
            {draft && (
              <div className="rounded-lg border border-slate-300 p-4">
                <h2 className="font-semibold">
                  Found on Open Food Facts
                </h2>
                <p className="mt-1">{draft.name}</p>
                {!draftIsComplete && (
                  <p role="status" className="mt-2 text-amber-700">
                    Product data is incomplete. Review the package size and fill
                    in any missing main nutrients before saving.
                  </p>
                )}
                {isStaff ? (
                  <button
                    type="button"
                    onClick={() => createFromDraft(draft)}
                    className="mt-2 rounded-lg bg-slate-900 px-4 py-2 text-sm text-white"
                  >
                    {draftIsComplete
                      ? 'Create product from this data'
                      : 'Review and complete product data'}
                  </button>
                ) : (
                  <p className="mt-2 text-slate-600">
                    A staff user must review and create this product.
                  </p>
                )}
              </div>
            )}
            {!lookup.result.product && !lookup.result.openFoodFacts && (
              <div className="space-y-2">
                <p className="text-slate-600">
                  No product found for barcode {lookup.barcode}.
                </p>
                {isStaff ? (
                  <div className="flex flex-wrap gap-2">
                    <button
                      type="button"
                      onClick={() => createFromBarcode(lookup.barcode)}
                      className="rounded-lg bg-slate-900 px-4 py-2 text-sm text-white"
                    >
                      Review and create product
                    </button>
                    <button type="button" className="btn btn-secondary" onClick={() => createFromBarcode(lookup.barcode, true)}>
                      Create from label photos
                    </button>
                  </div>
                ) : (
                  <p className="text-slate-600">
                    A staff user must review and create this product.
                  </p>
                )}
              </div>
            )}
            <button
              type="button"
              onClick={restart}
              className="text-slate-600 underline"
            >
              Scan another
            </button>
          </div>
        )}

        <div data-testid="camera-panel">
      {cameraEnabled && cameraState !== 'unavailable' && (
        <div data-testid="camera-view" className="w-full space-y-4">
          <video
            ref={videoRef}
            className={`aspect-[3/2] w-full rounded-lg bg-slate-900 object-cover sm:aspect-[32/9] ${frameCaptured ? 'hidden' : ''}`}
            muted
            playsInline
          />
          <canvas
            ref={canvasRef}
            aria-label="Detected barcode frame"
            className={`aspect-[3/2] w-full rounded-lg bg-slate-900 object-cover sm:aspect-[32/9] ${frameCaptured ? '' : 'hidden'}`}
          />
          {cameraState === 'starting' && (
            <p className="text-slate-500">Starting camera...</p>
          )}
          {cameraState === 'active' && !manual && (
            <p className="text-slate-500">
              {live!.detector ? 'Point the camera at a product barcode.' : 'Automatic barcode scanning is unavailable. Type the barcode or take a label photo.'}
            </p>
          )}
          {isStaff && live && (
            <LabelCapture video={live.video} session={live.signal} onSelection={updateSelection} likely={likelyLabel} onDraft={nonce => {
              const params = new URLSearchParams(intakeDetails)
              params.set('capturedLabel', nonce)
              if (knownBarcode) params.set('barcode', knownBarcode)
              openProductDraft(params)
            }} />
          )}
          {!manual && <button
            type="button"
            onClick={() => setManual(true)}
            className="text-slate-600 underline"
          >
            Type barcode instead
          </button>}
        </div>
      )}

      {manual && (
        <form onSubmit={handleManualSubmit} className="space-y-4">
          <div>
            <label
              htmlFor="barcode-input"
              className="mb-1 block text-sm font-medium text-slate-700"
            >
              Barcode
            </label>
            <input
              id="barcode-input"
              value={barcodeInput}
              onChange={(event) => { setBarcodeInput(event.target.value); setKnownBarcode(undefined) }}
              placeholder="e.g. 3017620422003"
              className="w-full rounded-lg border border-slate-300 px-3 py-2"
            />
          </div>
          <button
            type="submit"
            disabled={searching || hasSelection}
            className="rounded-lg bg-slate-900 px-4 py-2 text-sm text-white disabled:opacity-50"
          >
            {searching ? 'Looking up...' : 'Look up'}
          </button>
          {!lookup && (
            <button type="button" onClick={restart} className="ml-4 text-slate-600 underline">
              Use camera
            </button>
          )}
        </form>
      )}

      {!manual && searching && (
        <p className="text-slate-600">Barcode detected. Looking up product...</p>
      )}

      {isStaff && cameraState === 'unavailable' && (
        <div>
          <p role="alert">Camera unavailable. Check camera permissions or choose photos from your device.</p>
          <button type="button" className="btn btn-secondary" onClick={() => createFromBarcode(knownBarcode, true)}>Choose label photos instead</button>
        </div>
      )}
      {!manual && cameraState === 'unavailable' && (
        <p className="text-slate-600">
          Camera barcode scanning is not available here.{' '}
          <button
            type="button"
            onClick={() => setManual(true)}
            className="underline"
          >
            Enter a barcode manually
          </button>
        </p>
      )}
        </div>
      </section>

      {intakeMode && (
        <button
          type="button"
          className="btn btn-secondary mt-6"
          onClick={() => {
            const params = new URLSearchParams(intakeDetails)
            if (intakeDayId) params.set('dayId', intakeDayId)
            else if (intakeDayDate !== null) params.set('dayDate', intakeDayDate)
            navigate(`/intakes/new${params.size ? `?${params}` : ''}`)
          }}
        >
          Enter a custom intake
        </button>
      )}
    </div>
  )
}

export default function ScanPage() {
  const { data: session } = useSession()
  const isStaff = session?.user?.isStaff === true
  const searchParams = useSearchParams()
  const productMode = searchParams.get('mode') === 'product'
  const intakeMode = searchParams.get('mode') === 'intake'
  const intakeDetails = new URLSearchParams()
  if (intakeMode) {
    for (const field of ['intakeMeal', 'intakeNumServings']) {
      const value = searchParams.get(field)
      if (value !== null) intakeDetails.set(field, value)
    }
  }

  const requestedDayId = searchParams.get('dayId')?.trim()
  const intakeDayId = intakeMode && requestedDayId
    ? requestedDayId
    : null
  const intakeDayDate = intakeMode && !intakeDayId
    ? searchParams.get('dayDate')
    : null
  return (
    <ScanPageContent
      key={JSON.stringify([session?.user?.email, isStaff, productMode, intakeMode, intakeDayId, intakeDayDate, intakeDetails.toString()])}
      isStaff={isStaff}
      intakeMode={intakeMode}
      intakeDayId={intakeDayId}
      intakeDayDate={intakeDayDate}
      intakeDetails={intakeDetails.toString()}
      productMode={productMode}
    />
  )
}
