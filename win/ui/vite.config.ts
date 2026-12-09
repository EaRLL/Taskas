import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import path from 'node:path';

const projectRoot = path.resolve(__dirname, '..');
const outDirEnv = process.env.TASKAS_UI_OUT;
const outDir = outDirEnv
    ? path.resolve(projectRoot, outDirEnv)
    : path.resolve(projectRoot, 'Latest/ui');

export default defineConfig({
    base: './',
    plugins: [react()],
    define: {
        'process.env.NODE_ENV': JSON.stringify('production'),
        'process.env': '{}',
        'global': 'globalThis',
    },
    build: {
        outDir,
        emptyOutDir: true,
        sourcemap: false,
        target: 'es2020',
        cssCodeSplit: false,
        rollupOptions: {
            output: {
                format: 'umd',
                name: 'TaskasUI',
                inlineDynamicImports: true,
                entryFileNames: 'assets/[name].js',
                chunkFileNames: 'assets/[name].js',
                assetFileNames: (assetInfo) => {
                    const name = assetInfo.name ?? '';
                    if (name.endsWith('.css')) return 'assets/index.css';
                    return 'assets/[name].[ext]';
                },
            },
        },
    },
    server: {
        port: 5173,
        strictPort: true,
    },
});