import { fileURLToPath, URL } from 'url'

import tailwindcss from '@tailwindcss/vite'
import { viteConfig } from '@halo-dev/ui-plugin-bundler-kit/vite'
import type { UserConfigFnObject } from 'vite'

const config: UserConfigFnObject = viteConfig({
  vite: {
    plugins: [tailwindcss()],
    resolve: {
      alias: {
        '@': fileURLToPath(new URL('./src', import.meta.url)),
      },
    },
  },
})

export default config
