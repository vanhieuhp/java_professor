import { defineConfig } from 'vite';

const backend = 'http://localhost:8080';

// Proxy để FE và BE cùng origin -> không cần cấu hình CORS phía Spring.
export default defineConfig({
  server: {
    port: 5173,
    proxy: {
      '/auth': backend,
      '/notify': backend,
      '/debug': backend,
      '/sse': backend,
    },
  },
});
