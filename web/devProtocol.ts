import { existsSync, readFileSync, writeFileSync } from "node:fs"
import path from "node:path"
import readline from "node:readline"
import { createSecureContext } from "node:tls"
import type { ConfigEnv, Plugin, UserConfig, ViteDevServer } from "vite"

/**
 * How `vite dev` serves the web: plain HTTP, HTTPS trusted through a local certificate authority (mkcert),
 * or HTTPS with a self-signed certificate (browser warning, no service worker).
 *
 * Entirely optional: HTTP needs nothing from here. The HTTPS packages are loaded only when HTTPS is chosen,
 * and anything that goes wrong with them (missing, broken, hanging, declined) serves HTTP with a message instead.
 * Builds and tests never use this.
 */
export type DevProtocol = `http` | `trusted` | `untrusted`

const protocols: DevProtocol[] = [`http`, `trusted`, `untrusted`]
/** The saved answer, one word. Git ignores it: it belongs to this machine */
const choiceFile = path.resolve(__dirname, `.dev-protocol`)
const askTimeoutMs = 2 * 60 * 1000
/** Longest wait for a certificate: a download or the system's permission prompt */
const certificateTimeoutMs = 2 * 60 * 1000
/** Set once the question was asked in this process, so the restart it causes doesn't ask again */
const askedEnv = `FM_DEV_PROTOCOL_ASKED`
/** The answer given in this process, for the restart it causes even when it couldn't be saved */
const answerEnv = `FM_DEV_PROTOCOL_ANSWER`

function isProtocol(value: string): value is DevProtocol {
    return (protocols as string[]).includes(value)
}

function savedProtocol(): DevProtocol | null {
    try {
        if (!existsSync(choiceFile)) return null
        const value = readFileSync(choiceFile, `utf8`).trim()
        return isProtocol(value) ? value : null
    } catch {
        return null
    }
}

function warn(message: string) {
    console.warn(`\n[filemat] ${message}\n`)
}

/**
 * Plugins for the dev server's protocol.
 * `--mode http|trusted|untrusted` picks one for this run, `--mode choose` asks again, otherwise the saved answer is used.
 * With no saved answer the server starts on HTTP and asks in the terminal.
 */
export function devProtocolPlugins(env: ConfigEnv): Plugin[] {
    // Only the dev server: not builds, previews or Vitest (which also runs as `serve`)
    if (env.command !== `serve` || env.isPreview || process.env.VITEST) return []

    try {
        const saved = savedProtocol()
        const answered = process.env[answerEnv] ?? ``
        const protocol = isProtocol(env.mode) ? env.mode : isProtocol(answered) ? answered : saved ?? `http`
        const ask = !isProtocol(env.mode) && (env.mode === `choose` || saved == null) && !process.env[askedEnv]

        const plugins = [askPlugin(protocol, ask)]
        if (protocol !== `http`) plugins.push(httpsPlugin(protocol))
        return plugins
    } catch (e) {
        warn(`Dev server protocol setup failed, serving HTTP: ${e}`)
        return []
    }
}

/** Serves HTTPS when its certificate loads, HTTP otherwise */
function httpsPlugin(protocol: `trusted` | `untrusted`): Plugin {
    return {
        name: `filemat-dev-https`,
        apply: `serve`,
        async config(config, env) {
            try {
                const https = await withTimeout(
                    protocol === `trusted` ? trustedCertificate(config, env) : untrustedCertificate(),
                    certificateTimeoutMs,
                    `no certificate after ${certificateTimeoutMs / 60000} minutes`,
                )
                // A key and certificate Node can't use would stop the server from starting
                createSecureContext(https)
                return { server: { https }, preview: { https } }
            } catch (e) {
                warn(`${protocol === `trusted` ? `Trusted` : `Untrusted`} HTTPS could not be set up, serving HTTP: ${e}\n`
                    + `Run \`npm run dev:choose\` to try again or pick another protocol.`)
                return undefined
            }
        },
    }
}

type Certificate = { key: string | Buffer, cert: string | Buffer }

/** mkcert: downloads itself and installs its certificate authority the first time (the system asks for permission) */
async function trustedCertificate(config: UserConfig, env: ConfigEnv): Promise<Certificate> {
    const { default: mkcert } = await import(`vite-plugin-mkcert`)
    // Typed as any plugin option, but it is always one plugin
    const inner = mkcert() as Plugin
    const innerConfig = inner.config as (config: UserConfig, env: ConfigEnv) => Promise<UserConfig | undefined>
    const https = (await innerConfig(config, env))?.server?.https
    if (!https || typeof https !== `object` || !https.key || !https.cert) throw new Error(`mkcert gave no certificate`)
    return { key: https.key as Buffer, cert: https.cert as Buffer }
}

/** Self-signed, made and cached by @vitejs/plugin-basic-ssl. Changes nothing on the system */
async function untrustedCertificate(): Promise<Certificate> {
    const { getCertificate } = await import(`@vitejs/plugin-basic-ssl`)
    const pem = await getCertificate(path.resolve(__dirname, `node_modules/.vite/basic-ssl`))
    return { key: pem, cert: pem }
}

function withTimeout<T>(promise: Promise<T>, ms: number, message: string): Promise<T> {
    let timer: ReturnType<typeof setTimeout> | undefined
    const timeout = new Promise<never>((_, reject) => { timer = setTimeout(() => reject(new Error(message)), ms) })
    return Promise.race([promise, timeout]).finally(() => clearTimeout(timer))
}

function askPlugin(current: DevProtocol, ask: boolean): Plugin {
    return {
        name: `filemat-dev-protocol`,
        apply: `serve`,
        configureServer(server) {
            // Agents, CI and scripts have no terminal to answer in
            if (!ask || !process.stdin.isTTY) return
            server.httpServer?.once(`listening`, () => setTimeout(() => {
                try {
                    askProtocol(server, current)
                } catch (e) {
                    warn(`Could not ask for the dev server protocol: ${e}`)
                }
            }, 100))
        },
    }
}

function askProtocol(server: ViteDevServer, current: DevProtocol) {
    process.env[askedEnv] = `1`
    const logger = server.config.logger

    const rl = readline.createInterface({ input: process.stdin, output: process.stdout })
    let done = false
    const finish = (answer: string | null) => {
        if (done) return
        done = true
        clearTimeout(timer)
        rl.close()
        // Closing the question pauses the terminal input, which Vite's own shortcuts still read
        process.stdin.resume()

        if (answer == null) {
            logger.info(`\nNo answer in 2 minutes, staying on ${current.toUpperCase()}. \`npm run dev:choose\` asks again.`)
            return
        }

        const picked: DevProtocol | null = ({ "": `http`, "1": `http`, "2": `trusted`, "3": `untrusted` } as Record<string, DevProtocol>)[answer.trim()] ?? null
        if (!picked) {
            logger.info(`Unknown answer, staying on ${current.toUpperCase()}. \`npm run dev:choose\` asks again.`)
            return
        }

        process.env[answerEnv] = picked
        try {
            writeFileSync(choiceFile, `${picked}\n`)
            logger.info(`Saved: ${picked}. \`npm run dev:choose\` changes it.`)
        } catch (e) {
            warn(`Could not save the answer, using ${picked} for this run only: ${e}`)
        }
        if (picked !== current) {
            server.restart().catch((e) => warn(`Restart failed, still serving ${current.toUpperCase()}: ${e}`))
        }
    }
    const timer = setTimeout(() => finish(null), askTimeoutMs)
    // A closed terminal ends the question like no answer
    rl.on(`close`, () => finish(null))

    rl.question(
        `\nHow should the Filemat dev server be served?\n`
        + `  1) HTTP (default)\n`
        + `  2) HTTPS, trusted: installs a local certificate authority with mkcert (your system asks for permission once)\n`
        + `  3) HTTPS, untrusted: self-signed, the browser warns and service workers don't run\n`
        + `Answer 1-3 (HTTP after 2 minutes): `,
        (answer) => finish(answer),
    )
}
