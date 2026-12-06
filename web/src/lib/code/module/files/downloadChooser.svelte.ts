import { handleException } from "$lib/code/util/codeUtil.svelte"

export type DownloadChoice =
    | { kind: `cancel` }
    | { kind: `zip` }
    | { kind: `folder`, handle: FileSystemDirectoryHandle }

type DirectoryPicker = (options?: { mode?: `read` | `readwrite` }) => Promise<FileSystemDirectoryHandle>

export const AUTO_ZIP_SECONDS = 15

function browserDirectoryPicker(): DirectoryPicker | null {
    const picker = (window as Window & { showDirectoryPicker?: DirectoryPicker }).showDirectoryPicker
    return picker ? picker.bind(window) : null
}

/**
 * The "ZIP or files" choice for a folder download. ZIP starts by itself after [AUTO_ZIP_SECONDS].
 * The dialog component only shows this state and calls its methods.
 */
export class DownloadChooser {
    isOpen = $state(false)
    remainingSeconds = $state(AUTO_ZIP_SECONDS)
    /** Whether a ZIP will start by itself; stops once Files is clicked */
    countdownRunning = $state(false)

    private resolvePromise: ((value: DownloadChoice) => void) | null = null
    private timerId: ReturnType<typeof setInterval> | null = null
    private deadlineMs = 0
    private getPicker: () => DirectoryPicker | null

    constructor(getPicker: () => DirectoryPicker | null = browserDirectoryPicker) {
        this.getPicker = getPicker
    }

    show(): Promise<DownloadChoice> {
        if (this.resolvePromise) {
            const previous = this.resolvePromise
            this.resolvePromise = null
            previous({ kind: `cancel` })
        }

        this.remainingSeconds = AUTO_ZIP_SECONDS
        this.isOpen = true
        this.startTimer()

        return new Promise<DownloadChoice>((resolve) => {
            this.resolvePromise = resolve
        })
    }

    chooseZip() {
        this.finish({ kind: `zip` })
    }

    cancel() {
        this.finish({ kind: `cancel` })
    }

    /** Must be called from the click itself: the browser opens the picker only for a user gesture */
    async chooseFiles() {
        this.clearTimer()
        const picker = this.getPicker()
        if (!picker) {
            this.finish({ kind: `zip` })
            return
        }
        try {
            const handle = await picker({ mode: `readwrite` })
            this.finish({ kind: `folder`, handle })
        } catch (e) {
            // The chooser stays open without the countdown: after Files, a ZIP starts only when Zip is clicked
            if (e instanceof DOMException && e.name === `AbortError`) return
            handleException(`Failed to open the folder picker.`, `Could not use that folder. Pick another one, or download a ZIP.`, e)
        }
    }

    /** The dialog was closed some other way (Escape, clicking outside) */
    onClosed() {
        this.finish({ kind: `cancel` })
    }

    private startTimer() {
        this.clearTimer()
        this.countdownRunning = true
        this.deadlineMs = Date.now() + AUTO_ZIP_SECONDS * 1000
        this.remainingSeconds = AUTO_ZIP_SECONDS
        this.timerId = setInterval(() => {
            const left = Math.max(0, Math.ceil((this.deadlineMs - Date.now()) / 1000))
            this.remainingSeconds = left
            if (left <= 0) {
                this.finish({ kind: `zip` })
            }
        }, 200)
    }

    private clearTimer() {
        this.countdownRunning = false
        if (this.timerId !== null) {
            clearInterval(this.timerId)
            this.timerId = null
        }
    }

    private finish(result: DownloadChoice) {
        if (!this.resolvePromise) return
        this.clearTimer()
        const resolve = this.resolvePromise
        this.resolvePromise = null
        this.isOpen = false
        resolve(result)
    }
}
