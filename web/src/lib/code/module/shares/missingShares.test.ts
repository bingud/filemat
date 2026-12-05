import { afterEach, describe, expect, it, vi } from "vitest"

const toastMock = vi.hoisted(() => ({
    error: vi.fn(),
    loading: vi.fn(),
    remove: vi.fn(),
    plain: vi.fn(),
    success: vi.fn(),
}))
vi.mock(`@jill64/svelte-toast`, () => ({ toast: toastMock }))
vi.mock(`$app/navigation`, () => ({ goto: vi.fn() }))

import { deleteMissingShare, loadMissingShares, missingShareName } from "./missingShares"
import type { MissingFileShare } from "$lib/code/auth/types"

function share(path: string | null): MissingFileShare {
    return { shareId: `photos-abc`, fileId: `01JFILE`, userId: `01JUSER`, path, createdDate: 0, maxAge: 0, isPassword: false }
}

function answer(status: number, body: string) {
    const fetchMock = vi.fn(async (_url: string, _init?: RequestInit) => new Response(body, { status }))
    vi.stubGlobal(`fetch`, fetchMock)
    return fetchMock
}

describe(`missing shares`, () => {
    afterEach(() => {
        vi.unstubAllGlobals()
        toastMock.error.mockClear()
    })

    it(`names the file from a Windows or a Linux path`, () => {
        expect(missingShareName(share(String.raw`C:\Users\me\Documents\report.pdf`))).toBe(`report.pdf`)
        expect(missingShareName(share(`/home/me/photos/cat.jpg`))).toBe(`cat.jpg`)
        expect(missingShareName(share(`/home/me/folder/`))).toBe(`folder`)
        expect(missingShareName(share(null))).toBe(`Unknown file`)
    })

    it(`asks for the user's own or everyone's missing shares`, async () => {
        const fetchMock = answer(200, JSON.stringify([share(`/a.txt`)]))

        const own = await loadMissingShares(false)
        await loadMissingShares(true)

        expect(own?.map((s) => s.path)).toEqual([`/a.txt`])
        expect(fetchMock.mock.calls[0][0]).toBe(`/api/v1/file/missing-shares`)
        expect((fetchMock.mock.calls[0][1]?.body as FormData).get(`getAll`)).toBe(`false`)
        expect((fetchMock.mock.calls[1][1]?.body as FormData).get(`getAll`)).toBe(`true`)
    })

    it(`tells the user when the list can't be loaded`, async () => {
        answer(400, JSON.stringify({ message: `You do not have permission to view all shared files.` }))

        expect(await loadMissingShares(true)).toBeNull()
        expect(toastMock.error).toHaveBeenCalledWith(expect.stringContaining(`You do not have permission to view all shared files.`))
    })

    it(`deletes a missing share by its share and file ID`, async () => {
        const fetchMock = answer(200, `ok`)

        expect(await deleteMissingShare(share(null))).toBe(true)

        expect(fetchMock.mock.calls[0][0]).toBe(`/api/v1/file/share/delete`)
        const body = fetchMock.mock.calls[0][1]?.body as FormData
        expect(body.get(`shareId`)).toBe(`photos-abc`)
        expect(body.get(`entityId`)).toBe(`01JFILE`)
    })

    it(`a refused delete keeps the share and says why`, async () => {
        answer(400, JSON.stringify({ message: `You do not have permission to delete this share.` }))

        expect(await deleteMissingShare(share(`/a.txt`))).toBe(false)
        expect(toastMock.error).toHaveBeenCalledWith(expect.stringContaining(`You do not have permission to delete this share.`))
    })

    it(`a network error keeps the share`, async () => {
        vi.stubGlobal(`fetch`, vi.fn(async () => { throw new TypeError(`Failed to fetch`) }))

        expect(await deleteMissingShare(share(`/a.txt`))).toBe(false)
        expect(toastMock.error).toHaveBeenCalledWith(`Failed to delete this share.`)
    })
})
