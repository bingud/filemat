import { sveltekit } from '@sveltejs/kit/vite';
import tailwindcss from '@tailwindcss/vite';
import { defineConfig, type Plugin } from 'vite';
import path, { resolve } from 'node:path';
import MagicString from 'magic-string'
import { devProtocolPlugins } from './devProtocol'


export default defineConfig((env) => ({
    plugins: [
        injectGlobalCSS(`@import "/src/app.css" reference;`),
        tailwindcss(),
        sveltekit(),
        // Dev server only: HTTP, trusted HTTPS or self-signed HTTPS, asked once in the terminal
        ...devProtocolPlugins(env),
    ],
    resolve: {
        alias: {
            '@': path.resolve(__dirname, './src'),
        }
    },
    css: {
        devSourcemap: true
    },
    // Dev server only: forwards API calls to the Spring backend
    server: {
        proxy: {
            '/api': {
                target: process.env.FM_DEV_BACKEND || 'http://localhost:8080',
                xfwd: true,
            },
        },
    },
}))



function injectGlobalCSS(cssToInject: string): Plugin {
    return {
        name: 'inject-global-css',
        enforce: 'pre',
        transform(code, id) {
            if (!id.endsWith('.svelte') || code.includes(cssToInject)) return null
            
            const s = new MagicString(code)
            const regex = /<style(\s[^>]*)?>/g
            let match
            
            while ((match = regex.exec(code)) !== null) {
                const end = match.index + match[0].length
                s.appendLeft(end, `\n${cssToInject}\n`)
            }
            
            return {
                code: s.toString(),
                map: s.generateMap({ hires: true })
            }
        }
    }
}