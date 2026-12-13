import { appState } from "$lib/code/stateObjects/appState.svelte"
import { auth } from "$lib/code/stateObjects/authState.svelte"
import { postToServiceWorker } from "$lib/code/util/serviceWorker"

export function joinWithContentBase(base: string, path: string): string {
    if (!base) {
        return path.startsWith(`/`) ? path : `/${path}`
    }
    const prefix = base.endsWith(`/`) ? base.slice(0, -1) : base
    const suffix = path.startsWith(`/`) ? path : `/${path}`
    return `${prefix}${suffix}`
}

export function joinContentUrl(path: string): string {
    return joinWithContentBase(appState.contentBaseUrl, path)
}

export function isCrossOriginUrl(url: string): boolean {
    try {
        const parsed = new URL(url, window.location.href)
        if (parsed.protocol !== `http:` && parsed.protocol !== `https:`) return false
        return parsed.origin !== window.location.origin
    } catch {
        return false
    }
}

export function credentialsForUrl(url: string): RequestCredentials {
    return isCrossOriginUrl(url) ? `include` : `same-origin`
}

/** Credentials for a `@Cors` file read. Anonymous callers must not send the auth cookie. */
export function credentialsForContentRead(url: string): RequestCredentials {
    if (!isCrossOriginUrl(url)) return `same-origin`
    return auth.authenticated === true ? `include` : `omit`
}

/** The part of [url] after the content base's `/api/v1/`, such as `file/content?path=...`. Null for any other URL. */
export function contentApiRoute(url: string, base: string = appState.contentBaseUrl): string | null {
    try {
        const parsed = new URL(url, window.location.href)
        const prefix = new URL(joinWithContentBase(base, `/api/v1/`), window.location.href)
        if (parsed.origin !== prefix.origin || !parsed.pathname.startsWith(prefix.pathname)) return null
        return parsed.pathname.slice(prefix.pathname.length) + parsed.search
    } catch {
        return null
    }
}

export function contentBaseOrigin(): string | null {
    const base = appState.contentBaseUrl
    if (!base) return null
    try {
        return new URL(base, window.location.href).origin
    } catch {
        return null
    }
}

/** Logged-out cross-origin images omit cookies, so the response may use `*`. */
export function contentCrossOrigin(): "anonymous" | "use-credentials" | undefined {
    const origin = contentBaseOrigin()
    if (!origin || typeof window === `undefined`) return undefined
    if (origin === window.location.origin) return undefined
    return auth.authenticated === true ? `use-credentials` : `anonymous`
}

export function notifyServiceWorkerContentBaseUrl() {
    postToServiceWorker({
        type: `contentBaseUrl`,
        origin: contentBaseOrigin(),
    })
}
