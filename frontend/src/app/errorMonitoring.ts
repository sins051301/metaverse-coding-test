import {
  browserTracingIntegration,
  init,
  replayIntegration,
} from '@sentry/react'

export function startErrorMonitoring() {
  const dsn = import.meta.env.VITE_SENTRY_DSN
  if (!dsn) return

  init({
    dsn,
    environment: import.meta.env.MODE,
    integrations: [browserTracingIntegration(), replayIntegration()],
    tracesSampleRate: 0.1,
    replaysSessionSampleRate: 0,
    replaysOnErrorSampleRate: 1,
  })
}
