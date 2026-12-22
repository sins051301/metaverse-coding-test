import { StrictMode } from 'react'
import { reactErrorHandler } from '@sentry/react'
import { createRoot } from 'react-dom/client'
import '@/shared/styles/theme.css'
import '@/app/styles/global.css'
import '@/shared/styles/remoteCursor.css'
import { App } from '@/app/App'
import { startErrorMonitoring } from '@/app/errorMonitoring'

startErrorMonitoring()

createRoot(document.getElementById('root')!, {
  onUncaughtError: reactErrorHandler(),
  onCaughtError: reactErrorHandler(),
  onRecoverableError: reactErrorHandler(),
}).render(
  <StrictMode>
    <App />
  </StrictMode>,
)
