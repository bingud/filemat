import { afterEach, beforeEach, describe, expect, it, vi } from "vitest"
const handleExceptionMock = vi.hoisted(() => vi.fn())
vi.mock(`$lib/code/util/codeUtil.svelte`, () => ({ handleException: handleExceptionMock }))

import { AUTO_ZIP_SECONDS, DownloadChooser, type DownloadChoice } from "./downloadChooser.svelte"

const folder = { name: `Downloads` } as FileSystemDirectoryHandle

/** A chooser whose folder picker answers with [answer], and the choice it ends with, once it does */
function openChooser(answer: () => Promise<FileSystemDirectoryHandle>) {
    const picker = vi.fn((_options?: { mode?: `read` | `readwrite` }) => answer())
    const chooser = new DownloadChooser(() => picker)
    const state = { choice: null as DownloadChoice | null }
    chooser.show().then((choice) => { state.choice = choice })
    return { chooser, picker, state }
}

/** Waits past the auto-ZIP countdown */
async function waitOutCountdown() {
    await vi.advanceTimersByTimeAsync((AUTO_ZIP_SECONDS + 5) * 1000)
}

describe(`DownloadChooser`, () => {
    beforeEach(() => vi.useFakeTimers())
    afterEach(() => {
        vi.useRealTimers()
        handleExceptionMock.mockClear()
    })

    it(`downloads a ZIP when Zip is clicked`, async () => {
        const { chooser, state } = openChooser(async () => folder)

        chooser.chooseZip()
        await vi.advanceTimersByTimeAsync(0)

        expect(state.choice).toEqual({ kind: `zip` })
        expect(chooser.isOpen).toBe(false)
    })

    it(`starts the ZIP by itself when nothing is chosen`, async () => {
        const { chooser, state } = openChooser(async () => folder)

        await vi.advanceTimersByTimeAsync((AUTO_ZIP_SECONDS - 1) * 1000)
        expect(state.choice).toBeNull()

        await waitOutCountdown()
        expect(state.choice).toEqual({ kind: `zip` })
        expect(chooser.isOpen).toBe(false)
    })

    it(`saves to the folder picked after Files is clicked`, async () => {
        const { chooser, picker, state } = openChooser(async () => folder)

        await chooser.chooseFiles()
        await waitOutCountdown()

        expect(picker).toHaveBeenCalledWith({ mode: `readwrite` })
        expect(state.choice).toEqual({ kind: `folder`, handle: folder })
    })

    it(`does not start a ZIP by itself after Files is clicked and the picker is closed`, async () => {
        const { chooser, state } = openChooser(() => Promise.reject(new DOMException(`The user aborted a request.`, `AbortError`)))

        await chooser.chooseFiles()
        await waitOutCountdown()

        expect(state.choice).toBeNull()
        // Still open, to pick again or choose Zip
        expect(chooser.isOpen).toBe(true)
        expect(chooser.countdownRunning).toBe(false)
        expect(handleExceptionMock).not.toHaveBeenCalled()
    })

    it(`does not start a ZIP by itself when the browser refuses the picked folder`, async () => {
        const { chooser, state } = openChooser(() => Promise.reject(new DOMException(`The request is not allowed.`, `NotAllowedError`)))

        await chooser.chooseFiles()
        await waitOutCountdown()

        expect(state.choice?.kind).not.toBe(`zip`)
        expect(chooser.isOpen).toBe(true)
        // Says why, unlike closing the picker
        expect(handleExceptionMock).toHaveBeenCalledOnce()
    })

    it(`still downloads a ZIP when Zip is clicked after the picker was closed`, async () => {
        const { chooser, state } = openChooser(() => Promise.reject(new DOMException(`The user aborted a request.`, `AbortError`)))

        await chooser.chooseFiles()
        chooser.chooseZip()
        await vi.advanceTimersByTimeAsync(0)

        expect(state.choice).toEqual({ kind: `zip` })
    })

    it(`cancels when the dialog is closed`, async () => {
        const { chooser, state } = openChooser(async () => folder)

        chooser.onClosed()
        await waitOutCountdown()

        expect(state.choice).toEqual({ kind: `cancel` })
    })
})
