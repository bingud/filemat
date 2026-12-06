import { afterEach, describe, expect, it, vi } from "vitest"
import type { FullFileMetadata } from "$lib/code/auth/types"

const filesMocks = vi.hoisted(() => ({
    deleteFiles: vi.fn(),
    downloadFilesAsZip: vi.fn(),
    downloadFilesAsFolder: vi.fn(async () => {}),
    supportsDirectoryPicker: vi.fn(() => true),
}))
const deleteFilesMock = filesMocks.deleteFiles
vi.mock(`$lib/code/module/files/files`, () => ({
    ...filesMocks,
    deleteWarning: () => ``,
}))
vi.mock(`$app/navigation`, () => ({ goto: vi.fn() }))

const safeFetchMock = vi.hoisted(() => vi.fn())
vi.mock(`$lib/code/util/codeUtil.svelte`, async (importOriginal) => ({
    ...(await importOriginal<typeof import("$lib/code/util/codeUtil.svelte")>()),
    safeFetch: safeFetchMock,
}))

// A plain stand-in for the files page state. The real one is created by the page, and its `$derived` values don't update in unit tests.
const fakeFilesState = vi.hoisted(() => ({
    path: `/`,
    isSearchOpen: false,
    search: { entries: null as unknown[] | null },
    selectedEntries: { metaList: [] as unknown[], searchList: [] as string[] },
    data: { entries: null as unknown[] | null, folderMeta: null as unknown },
    ui: { newFilePopoverOpen: false },
    getShareToken: (): string | undefined => undefined,
}))
vi.mock(`$lib/code/stateObjects/filesState.svelte`, () => ({ filesState: fakeFilesState }))

let confirmMessage = ``
const downloadChooserShow = vi.hoisted(() => vi.fn())
vi.mock(`$lib/code/stateObjects/subState/utilStates.svelte`, () => ({
    confirmDialogState: {
        show: async (options: { message: string }) => {
            confirmMessage = options.message
            return true
        },
    },
    downloadChooserState: { show: downloadChooserShow },
    folderSelectorState: {},
}))

import { deletedNames, handleNewFolder, option_deleteSelectedFiles, option_downloadCurrentFolder } from "./fileActions"

function meta(path: string): FullFileMetadata {
    return { path, modifiedDate: 0, createdDate: 0, fileType: `FILE`, size: 1 } as FullFileMetadata
}

describe(`option_deleteSelectedFiles`, () => {
    afterEach(() => {
        deleteFilesMock.mockClear()
        confirmMessage = ``
        fakeFilesState.isSearchOpen = false
        fakeFilesState.search.entries = null
        fakeFilesState.selectedEntries.metaList = []
        fakeFilesState.selectedEntries.searchList = []
    })

    it(`in search results, deletes the selected results, not the folder's selection`, async () => {
        const folderFile = meta(`/folder/report.pdf`)
        const result = meta(`/elsewhere/deep/result.txt`)
        fakeFilesState.selectedEntries.metaList = [folderFile]
        fakeFilesState.isSearchOpen = true
        fakeFilesState.search.entries = [meta(`/elsewhere/other.txt`), result]
        fakeFilesState.selectedEntries.searchList = [result.path]

        option_deleteSelectedFiles()
        await vi.waitFor(() => expect(deleteFilesMock).toHaveBeenCalled())

        expect(deleteFilesMock).toHaveBeenCalledWith([result])
        // The dialog names what goes
        expect(confirmMessage).toContain(`delete "result.txt"?`)
    })

    it(`in the folder view, deletes the folder's selection`, async () => {
        const folderFile = meta(`/folder/report.pdf`)
        fakeFilesState.selectedEntries.metaList = [folderFile]

        option_deleteSelectedFiles()
        await vi.waitFor(() => expect(deleteFilesMock).toHaveBeenCalled())

        expect(deleteFilesMock).toHaveBeenCalledWith([folderFile])
    })

    it(`does nothing in search results when no result is selected`, async () => {
        fakeFilesState.selectedEntries.metaList = [meta(`/folder/report.pdf`)]
        fakeFilesState.isSearchOpen = true
        fakeFilesState.search.entries = [meta(`/elsewhere/result.txt`)]

        option_deleteSelectedFiles()
        await new Promise((resolve) => setTimeout(resolve, 10))

        expect(deleteFilesMock).not.toHaveBeenCalled()
        expect(confirmMessage).toBe(``)
    })
})

describe(`option_downloadCurrentFolder`, () => {
    const folderHandle = { name: `Target` } as FileSystemDirectoryHandle

    afterEach(() => {
        vi.clearAllMocks()
        fakeFilesState.data.folderMeta = null
    })

    it(`saves the folder's files to the picked folder when Files is chosen, without a ZIP`, async () => {
        fakeFilesState.data.folderMeta = { ...meta(`/photos`), fileType: `FOLDER` }
        downloadChooserShow.mockResolvedValue({ kind: `folder`, handle: folderHandle })

        await option_downloadCurrentFolder()

        expect(filesMocks.downloadFilesAsFolder).toHaveBeenCalledWith([`/photos`], folderHandle, undefined)
        expect(filesMocks.downloadFilesAsZip).not.toHaveBeenCalled()
    })

    it(`downloads a ZIP when Zip is chosen`, async () => {
        fakeFilesState.data.folderMeta = { ...meta(`/photos`), fileType: `FOLDER` }
        downloadChooserShow.mockResolvedValue({ kind: `zip` })

        await option_downloadCurrentFolder()

        expect(filesMocks.downloadFilesAsZip).toHaveBeenCalledWith([`/photos`], undefined)
        expect(filesMocks.downloadFilesAsFolder).not.toHaveBeenCalled()
    })
})

describe(`handleNewFolder`, () => {
    afterEach(() => {
        vi.unstubAllGlobals()
        safeFetchMock.mockReset()
        fakeFilesState.path = `/`
        fakeFilesState.data.entries = null
    })

    it(`lists the new folder so it can be saved right away`, async () => {
        vi.stubGlobal(`prompt`, () => `New folder`)
        safeFetchMock.mockResolvedValue({
            failed: false,
            code: { notFound: false, failed: false, serverDown: false },
            // The server answers with the folder's metadata
            json: () => ({ path: `/home/New folder`, fileType: `FOLDER`, size: 0, modifiedDate: 1, createdDate: 1, permissions: [`READ`], isSaved: false }),
        })
        fakeFilesState.path = `/home`
        fakeFilesState.data.entries = []

        await handleNewFolder()

        expect(safeFetchMock).toHaveBeenCalledWith(`/api/v1/folder/create`, expect.anything())
        const entries = fakeFilesState.data.entries as FullFileMetadata[]
        expect(entries).toHaveLength(1)
        expect(entries[0].path).toBe(`/home/New folder`)
        // The menu offers Save only when the entry says whether it's saved
        expect(entries[0].isSaved).toBe(false)
    })
})

describe(`deletedNames`, () => {
    it(`names one file, or up to five with the count`, () => {
        expect(deletedNames([meta(`/a/x.txt`)])).toBe(`"x.txt"`)
        expect(deletedNames([meta(`/a/x.txt`), meta(`/a/y`)])).toBe(`2 files: "x.txt", "y"`)
        const seven = [`1`, `2`, `3`, `4`, `5`, `6`, `7`].map((n) => meta(`/a/${n}.txt`))
        expect(deletedNames(seven)).toBe(`7 files: "1.txt", "2.txt", "3.txt", "4.txt", "5.txt" and 2 more`)
    })
})
