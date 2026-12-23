import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { preview } from 'vite';

export async function serve(handle) {
  const port = Number(process.env.BACKEND_PORT ?? 3101);
  const backend = 'http://127.0.0.1:' + port;
  const tls = file => readFileSync(join(process.env.RUNNER_TEMP, file));
  return preview({
    configFile: false,
    root: process.env.FRONTEND,
    preview: {
      host: '127.0.0.1',
      port: 17443,
      strictPort: true,
      https: { key: tls('web.key'), cert: tls('web.pem') },
      proxy: {
        '/backend': { target: backend, changeOrigin: true, rewrite: path => path.replace(/^\/backend/, '') },
        // AuthServerClient resolves absolute paths at the origin root.
        '/auth/': { target: backend, changeOrigin: true },
        '/api/v2/wallet': { target: 'ws://127.0.0.1:' + (port + 1), changeOrigin: true, ws: true },
      },
    },
    plugins: [{
      name: 'android-test-endpoints',
      configurePreviewServer({ middlewares }) {
        middlewares.use(async (req, res, next) => {
          if (!req.url?.startsWith('/test/')) return next();
          res.setHeader('Cache-Control', 'no-store');
          try {
            await handle(req, res);
          } catch {
            if (!res.headersSent) res.writeHead(500);
            res.end();
          }
        });
      },
    }],
  });
}
