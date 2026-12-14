'use client'

import { ArrowRight, BookOpen, Scale, UtensilsCrossed } from 'lucide-react'
import { signOut, useSession } from 'next-auth/react'
import Link from 'next/link'
import { useEffect, useMemo, useRef, useState } from 'react'
import { gql, graphqlRequest } from '@/lib/graphql'
import {
  buildWeightTrendSeries,
  isCurrentLocalDate,
  millisecondsUntilNextLocalDay,
  type DashboardMeasurement,
} from './dashboardHelpers'
import WeightTrendChart from './WeightTrendChart'

const DASHBOARD_QUERY = gql`
  query GetDashboard($timezoneOffsetMinutes: Int!) {
    me {
      firstName
      dashboard(timezoneOffsetMinutes: $timezoneOffsetMinutes) {
        latestWeight
        latestBodyFat
        goalBodyFat
        recentMeasurements {
          id
          createdAt
          weight
          bodyFatPerc
        }
        todayNutrition {
          id
          day
          energyKcal
          energyKcalGoal
          intakeCount
        }
      }
    }
  }
`

interface TodayNutrition {
  id: string
  day: string
  energyKcal: number
  energyKcalGoal: number
  intakeCount: number
}

interface DashboardSummary {
  latestWeight: number | null
  latestBodyFat: number | null
  goalBodyFat: number | null
  recentMeasurements: DashboardMeasurement[]
  todayNutrition: TodayNutrition | null
}

interface DashboardResponse {
  me: {
    firstName: string
    dashboard: DashboardSummary
  } | null
}

export default function Dashboard() {
  const { data: session, status } = useSession()
  const [response, setResponse] = useState<DashboardResponse | null>(null)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState(false)
  const requestSequence = useRef(0)

  useEffect(() => {
    if (status !== 'authenticated') return
    let cancelled = false
    let midnightTimer: ReturnType<typeof setTimeout> | undefined

    async function loadDashboard() {
      const requestId = ++requestSequence.current
      setLoading(true)
      setError(false)
      try {
        const result = await graphqlRequest<DashboardResponse>(DASHBOARD_QUERY, {
          timezoneOffsetMinutes: new Date().getTimezoneOffset(),
        })
        if (!result.me && requestId === requestSequence.current) {
          await signOut({ callbackUrl: '/login' })
          return
        }
        if (!cancelled && requestId === requestSequence.current) setResponse(result)
      } catch (loadError) {
        console.error('Failed to fetch dashboard data', loadError)
        if (!cancelled && requestId === requestSequence.current) setError(true)
      } finally {
        if (!cancelled && requestId === requestSequence.current) setLoading(false)
      }
    }

    function scheduleMidnightRefresh() {
      midnightTimer = setTimeout(async () => {
        await loadDashboard()
        if (!cancelled) scheduleMidnightRefresh()
      }, millisecondsUntilNextLocalDay())
    }

    function refreshWhenVisible() {
      if (!document.hidden) void loadDashboard()
    }

    void loadDashboard()
    scheduleMidnightRefresh()
    window.addEventListener('focus', refreshWhenVisible)
    document.addEventListener('visibilitychange', refreshWhenVisible)

    return () => {
      cancelled = true
      requestSequence.current += 1
      // scheduleMidnightRefresh() always ran before any cleanup, so the timer
      // handle is set; clearTimeout(undefined) is a documented no-op.
      clearTimeout(midnightTimer)
      window.removeEventListener('focus', refreshWhenVisible)
      document.removeEventListener('visibilitychange', refreshWhenVisible)
    }
  }, [status])

  const summary = response?.me?.dashboard
  // Memoize the fallback so the dependency identity stays stable across renders.
  const measurements = useMemo(() => summary?.recentMeasurements ?? [], [summary?.recentMeasurements])
  const trend = useMemo(() => buildWeightTrendSeries(measurements, 14), [measurements])
  const latestMeasurement = measurements.at(-1)
  const today = summary?.todayNutrition ?? null
  const todayIsCurrent = today !== null && isCurrentLocalDate(today.day)
  const currentDay = today && todayIsCurrent ? today : null
  const mealLogHref = currentDay
    ? `/scan?${new URLSearchParams({ mode: 'intake', dayId: currentDay.id })}`
    : '/scan?mode=intake'
  const currentWeight = latestMeasurement?.weight ?? summary?.latestWeight ?? null
  const currentBodyFat = latestMeasurement?.bodyFatPerc ?? summary?.latestBodyFat ?? null
  const firstName = response?.me?.firstName || session?.user?.name?.split(' ')[0]

  return (
    <div className="today-page">
      <header className="today-header">
        <h1 data-testid="dashboard-greeting">{firstName ? `Today, ${firstName}` : 'Today'}</h1>
        <section aria-label="Quick actions" className="today-actions">
          <Link href={mealLogHref}><UtensilsCrossed aria-hidden="true" size={20} />Log meal</Link>
          <Link href="/measurements/new"><Scale aria-hidden="true" size={20} />Log weight</Link>
        </section>
      </header>

      {error ? (
        <div role="alert" className="today-panel">
          Dashboard data could not be loaded. Please refresh and try again.
        </div>
      ) : loading && !response ? (
        <div role="status" className="today-panel">Loading dashboard…</div>
      ) : (
        <div className="today-grid">
          <div>
            <CalorieBalance day={currentDay} />
            <section className="today-diary">
              <h2>Food diary</h2>
              <div className="today-row">
                <BookOpen aria-hidden="true" size={22} />
                <p>{currentDay
                  ? `${currentDay.intakeCount} ${currentDay.intakeCount === 1 ? 'entry' : 'entries'} logged today`
                  : 'No plan day found for today'}</p>
                <Link href={currentDay ? `/days/${encodeURIComponent(currentDay.id)}` : '/days'}>
                  {currentDay ? 'Open diary' : 'Choose a day'} <ArrowRight aria-hidden="true" size={16} />
                </Link>
              </div>
            </section>
          </div>
          <div className="today-panel">
            <section className="today-trend">
              <div className="today-row">
                <h2>Weight trend</h2>
                <Link href="/measurements">View all <ArrowRight aria-hidden="true" size={16} /></Link>
              </div>
              {currentWeight === null ? <p>No weight logged yet</p> : (
                <strong className="today-weight">{currentWeight} kg</strong>
              )}
              {trend.length < 2 ? <p>Log at least two measurements to see your trend</p> : (
                <WeightTrendChart
                  series={trend}
                  emptyMessage="Log at least two measurements to see your trend"
                  emptyActionHref="/measurements/new"
                  emptyActionLabel="Log weight"
                />
              )}
            </section>
            <section className="today-fat">
              <h2>Body fat</h2>
              {currentBodyFat === null && summary?.goalBodyFat == null ? (
                <p>No body composition data yet</p>
              ) : (
                <dl>
                  <FatMetric label="Current" value={currentBodyFat} />
                  <FatMetric label="Goal" value={summary?.goalBodyFat} />
                </dl>
              )}
            </section>
          </div>
        </div>
      )}
    </div>
  )
}

function FatMetric({ label, value }: { label: string; value?: number | null }) {
  return <div><dt>{label}</dt><dd>{value == null ? 'Not set' : `${value}%`}</dd></div>
}

function CalorieBalance({ day }: { day: TodayNutrition | null }) {
  const logged = Math.round(day?.energyKcal ?? 0)
  const goal = Math.round(day?.energyKcalGoal ?? 0)
  const balance = goal - logged

  return (
    <section className="today-balance">
      <h2>Calorie balance</h2>
      {!day ? <p>Choose a plan day to see your calorie balance.</p> : goal <= 0 ? (
        <strong>{logged} kcal logged</strong>
      ) : (
        <>
          <strong>{Math.abs(balance)} kcal {balance < 0 ? 'over' : 'left'}</strong>
          <p>{logged} of {goal} kcal logged</p>
          <div className="today-track">
            <div
              role="progressbar"
              aria-label="Calories logged today"
              aria-valuemin={0}
              aria-valuemax={goal}
              aria-valuenow={Math.min(logged, goal)}
              aria-valuetext={`${logged} of ${goal} kilocalories`}
              style={{ width: `${Math.min(100, logged / goal * 100)}%` }}
            />
          </div>
        </>
      )}
    </section>
  )
}
