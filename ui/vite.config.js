import react from '@vitejs/plugin-react'

export default {
  plugins: [react()],
  build: { outDir: '../src/main/resources/static', emptyOutDir: true },
}
