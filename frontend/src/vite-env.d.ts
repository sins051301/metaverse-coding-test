interface ImportMetaEnv {
  readonly VITE_BACKEND_ORIGIN: string
  readonly VITE_SENTRY_DSN?: string
}

interface ImportMeta {
  readonly env: ImportMetaEnv
}
