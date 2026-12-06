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
        } catch {
            // Picker dismissed — keep the chooser open and restart the auto-zip timer.
            if (this.isOpen && this.resolvePromise) {
                this.startTimer()
            }
        }
    }

    /** The dialog was closed some other way (Escape, clicking outside) */
    onClosed() {
        this.finish({ kind: `cancel` })
    }

    private startTimer() {
        this.clearTimer()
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
