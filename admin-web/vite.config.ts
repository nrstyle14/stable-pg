import react from '@vitejs/plugin-react'
import { fileURLToPath } from 'node:url'
import { loadEnv } from 'vite'
import { defineConfig } from 'vitest/config'

// 서버와 같은 저장소 루트의 .env에서 TOKEN_DECIMALS 하나만 읽는다. 다른 설정(비밀값 포함)은 번들에 들어가지 않는다.
// 같은 이름의 환경 변수가 있으면 그 값이 우선한다.
function tokenDecimals(mode: string): number {
  const root = fileURLToPath(new URL('..', import.meta.url))
  const value = mode === 'test' ? '6' : loadEnv(mode, root, 'TOKEN_DECIMALS').TOKEN_DECIMALS
  if (!value || !/^\d{1,2}$/.test(value)) {
    throw new Error('TOKEN_DECIMALS가 비어 있거나 숫자가 아닙니다. 저장소 루트의 .env에 서버와 같은 값을 넣으세요.')
  }
  return Number(value)
}

export default defineConfig(({ mode }) => ({
  plugins: [react()],
  define: { __TOKEN_DECIMALS__: JSON.stringify(tokenDecimals(mode)) },
  server: { port: 5173, strictPort: true, proxy: { '/admin/v1': 'http://localhost:8080' } },
  test: { environment: 'jsdom', setupFiles: './src/test-setup.ts', restoreMocks: true },
}))
