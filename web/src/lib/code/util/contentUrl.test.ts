import { afterEach, beforeEach, describe, expect, it, vi } from "vitest"

vi.mock("$lib/code/stateObjects/appState.svelte", () => ({ appState: { contentBaseUrl: `` } }))
vi.mock("$lib/code/stateObjects/authState.svelte", () => ({ auth: { authenticated: true } }))
vi.mock("$lib/code/util/serviceWorker", () => ({ postToServiceWorker: () => {} }))

import { contentApiRoute } from "./contentUrl"

describe(`contentApiRoute`, () => {
    beforeEach(() => {
        vi.stubGlobal(`window`, { location: { href: `https://app.example.com/files/a` } })
    })
    afterEach(() => {
        vi.unstubAllGlobals()
    })

    it(`returns the route below /api/v1/ with its query`, () => {
        const base = `https://files.example.com`
        expect(contentApiRoute(`${base}/api/v1/file/content?path=%2Fa%20b&download=true`, base))
            .toBe(`file/content?path=%2Fa%20b&download=true`)
    })

    it(`keeps a path prefix of the content base out of the route`, () => {
        const base = `https://files.example.com/filemat/`
        expect(contentApiRoute(`https://files.example.com/filemat/api/v1/file/content?path=x`, base))
            .toBe(`file/content?path=x`)
    })

    it(`works for a same-origin content URL`, () => {
        expect(contentApiRoute(`/api/v1/file/content?path=x`, ``)).toBe(`file/content?path=x`)
    })

    it(`refuses a URL outside the content base`, () => {
        const base = `https://files.example.com/filemat`
        expect(contentApiRoute(`https://other.example.com/filemat/api/v1/file/content`, base)).toBeNull()
        expect(contentApiRoute(`https://files.example.com/api/v1/file/content`, base)).toBeNull()
        expect(contentApiRoute(`https://files.example.com/filemat/api/v2/file/content`, base)).toBeNull()
    })
})
