import { formData, safeFetch } from "$lib/code/util/codeUtil.svelte"
import { appState } from "$lib/code/stateObjects/appState.svelte"
import { auth } from "$lib/code/stateObjects/authState.svelte"
import { contentApiRoute, isCrossOriginUrl, joinContentUrl, notifyServiceWorkerContentBaseUrl } from "$lib/code/util/contentUrl"

export const CONTENT_COOKIE_MAX_AGE_MS = 60 * 60 * 1000
const RENEW_AFTER_MS = CONTENT_COOKIE_MAX_AGE_MS / 2

let lastContentCookieRenewal = 0
let lastSeenContentBaseUrl = ``
let renewing: Promise<boolean> | null = null

export async function maybeRenewContentSession(force: boolean = false): Promise<boolean> {
    const base = appState.contentBaseUrl
    if (!base) {
        resetContentSessionRenewal()
        notifyServiceWorkerContentBaseUrl()
        return true
    }

    notifyServiceWorkerContentBaseUrl()

    // Unauthenticated clients use shareToken (or relative URLs). Logged-in users
    // still establish the content cookie, including when they open a shared file.
    if (!auth.authenticated) {
        resetContentSessionRenewal()
        return true
    }

    if (!isHttpsAbsoluteUrl(base)) {
        return false
    }

    if (base !== lastSeenContentBaseUrl) {
        lastContentCookieRenewal = 0
        lastSeenContentBaseUrl = base
    }

    const now = Date.now()
    if (!force && lastContentCookieRenewal > 0 && now - lastContentCookieRenewal < RENEW_AFTER_MS) {
        return true
    }

    if (renewing) return renewing

    renewing = renewContentSession()
    try {
        return await renewing
    } finally {
        renewing = null
    }
}

async function renewContentSession(): Promise<boolean> {
    const sessionUrl = joinContentUrl(`/api/v1/auth/content-session`)
    const existing = await safeFetch(sessionUrl, { credentials: `include` }, false, { skipContentAuthRetry: true })
    if (!existing.failed && existing.ok) {
        lastContentCookieRenewal = Date.now()
        return true
    }

    if (existing.failed || existing.status === 401) {
        const ticketResponse = await safeFetch(`/api/v1/auth/content-session-ticket`, {}, false, { skipContentAuthRetry: true })
        if (ticketResponse.failed || ticketResponse.status !== 200) return false

        const ticket = ticketResponse.content
        const body = formData({ ticket })
        const created = await safeFetch(sessionUrl, { body, credentials: `include` }, false, { skipContentAuthRetry: true })
        if (!created.failed && created.ok) {
            lastContentCookieRenewal = Date.now()
            return true
        }
    }

    return false
}

/**
 * Opens a content URL as a page in this tab.
 *
 * Opened directly, a content host on another origin receives only its own unpartitioned cookie, which a browser
 * blocking third-party cookies never stored. So the page posts a ticket to the host first. The host sets the cookie
 * as a first-party cookie, then redirects to the file. Everywhere else the URL is opened as is.
 */
export async function openContentPage(url: string) {
    const route = contentApiRoute(url)
    if (!route || auth.authenticated !== true || !isCrossOriginUrl(url) || !isHttpsAbsoluteUrl(appState.contentBaseUrl)) {
        window.location.assign(url)
        return
    }

    const ticketResponse = await safeFetch(`/api/v1/auth/content-session-ticket`, {}, false, { skipContentAuthRetry: true })
    if (ticketResponse.failed || ticketResponse.status !== 200) {
        window.location.assign(url)
        return
    }

    const form = document.createElement(`form`)
    form.method = `POST`
    form.action = joinContentUrl(`/api/v1/auth/content-open`)
    form.style.display = `none`
    for (const [name, value] of [[`ticket`, ticketResponse.content], [`next`, route]]) {
        const input = document.createElement(`input`)
        input.type = `hidden`
        input.name = name
        input.value = value
        form.appendChild(input)
    }
    document.body.appendChild(form)
    form.submit()
    form.remove()
}

export function resetContentSessionRenewal() {
    lastContentCookieRenewal = 0
    lastSeenContentBaseUrl = ``
}

function isHttpsAbsoluteUrl(value: string): boolean {
    try {
        return new URL(value).protocol === `https:`
    } catch {
        return false
    }
}
