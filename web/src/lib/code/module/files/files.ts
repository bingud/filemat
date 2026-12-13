import {
    clearIncompleteUpload,
    findIncompleteByPath,
    getTusUploadEndpoint,
    headTusUpload,
    listStoredTusUploads,
    removeStoredTusUpload,
    terminateTusUpload,
    tryFinalizeCompleteTusUpload,
} from "$lib/code/module/files/tusIncompleteUploads"
import {
    deleteUploadFileHandle,
    fileFromStoredHandle,
    getUploadFileHandle,
    putUploadFileHandle,
    supportsOpenFilePicker,
} from "$lib/code/module/files/uploadFileHandleStore"
import { confirmDialogState, uploadConflictDialogState } from "$lib/code/stateObjects/subState/utilStates.svelte"
import {
    applyDownloadResolutions,
    collectDownloadConflicts,
    filenameOfRelativePath,
    joinRelativePath,
    parentRelativePath,
    toLocalFilename,
    uniqueLocalFilename,
    type FolderDownloadResolution,
    type PlannedDownloadEntry,
    type ResolvedDownloadPlan,
} from "$lib/code/module/files/folderDownload"
import { filesState } from "$lib/code/stateObjects/filesState.svelte"
import { appState } from "$lib/code/stateObjects/appState.svelte"
import type { FileMetadata, FullFileMetadata } from "$lib/code/auth/types"
import type { FileCategory } from "$lib/code/data/files"
import { addComputedValuesToFileMeta, arrayRemove, decodeBase64, entriesOf, forEachObject, formData, generateRandomNumber, generateRandomString, getUniqueFilename, handleErr, handleException, isFile, isFolder, isSymlink, letterS, parseJson, Result, safeFetch, sortArrayAlphabetically, unixNowMillis, valuesOf } from "$lib/code/util/codeUtil.svelte"
import { childPath, isDirectChildOf, parentPath, filenameOf, isChildOf, filePageUrl } from "$lib/code/util/path"
import { uploadState, type FileUpload, type PreviousTusUpload, type TusUploadOptions } from "$lib/code/stateObjects/subState/uploadState.svelte"
import { downloadState, type FileDownload } from "$lib/code/stateObjects/subState/downloadState.svelte"
import { toast } from "@jill64/svelte-toast"
import { goto } from "$app/navigation"
import { persistentToast_loading } from "$lib/code/util/uiUtil"
import { getContentUrl } from "$lib/code/util/stateUtils"
import { credentialsForContentRead, isCrossOriginUrl, joinContentUrl } from "$lib/code/util/contentUrl"
import * as tus from "tus-js-client"


export type FileData = { meta: FullFileMetadata, entries: FullFileMetadata[] | null }
export const UPLOAD_CONCURRENCY_LIMIT = 1
const SNAPSHOT_BEFORE_UPLOAD_MAX_BYTES = 64 * 1024 * 1024

export type { TusUploadOptions }

/**
 * Fetches file metadata (and folder entries if the file is a folder)
 */
export async function getFileData(
    path: string,
    urlPath: string,
    signal: AbortSignal | undefined,
    options: { foldersOnly?: boolean, silent?: boolean, shareToken?: string }
): Promise<Result<FileData>> {
    const body = formData({ path: path, foldersOnly: options.foldersOnly || false })
    if (options.shareToken) {
        body.append("shareToken", options.shareToken)
    }

    const response = await safeFetch(urlPath, {
        body: body,
        signal: signal
    })
    if (response.failed) {
        handleErr({
            description: `Failed to fetch file data`,
            // An aborted request was replaced by a newer navigation, nothing failed
            notification: options.silent || signal?.aborted ? undefined : `Failed to open file.`,
        })
        return Result.error(`Failed to fetch folder entries`)
    }
    const status = response.code
    const json = response.json()

    if (status.notFound) {
        return Result.notFound()
    } else if (status.failed) {
        if (path === "/" && json.error === "no-permission") return Result.reject(json.message)

        handleErr({
            description: `Failed to open file.`,
            notification: options.silent ? undefined : (json.message || `Failed to open file.`),
            isServerDown: status.serverDown
        })
        return Result.error(json.message)
    }

    let data = json as FileData
    if (data.entries) {
        data.entries.forEach(addComputedValuesToFileMeta)
    }

    addComputedValuesToFileMeta(data.meta)

    return Result.ok(data)
}

export async function getFileListFromCustomEndpoint({
    path, urlPath, signal, silent, bodyParams
}: {
    path: string
    urlPath: string
    signal: AbortSignal | undefined
    silent: boolean
    bodyParams?: Record<string, string>
}): Promise<Result<FullFileMetadata[]>> {
    const body = formData({ path: path, foldersOnly: false })
    if (bodyParams) {
        entriesOf(bodyParams).forEach(([k, v]) => {
            body.append(k, v)
        })
    }

    const response = await safeFetch(urlPath, {
        body: body,
        signal: signal
    })
    if (response.failed) {
        handleErr({
            description: `Failed to fetch folder entries`,
            notification: silent ? undefined : `Failed to open folder.`,
        })
        return Result.error(`Failed to fetch folder entries`)
    }
    const status = response.code
    const json = response.json()

    if (status.notFound) {
        return Result.notFound()
    } else if (status.failed) {
        handleErr({
            description: `Failed to open folder.`,
            notification: silent ? undefined : (json?.message || `Failed to open folder.`),
            isServerDown: status.serverDown
        })
        return Result.error(json.message)
    }

    if (json) {
        json.forEach(addComputedValuesToFileMeta)
    }

    return Result.ok(json)
}


export async function streamFileContent(
    path: string, 
    options: {
        shareToken?: string, 
        signal: AbortSignal
    }
): Promise<Blob | null> {
    const body = formData({ path: path })
    if (options.shareToken) {
        body.append("shareToken", options.shareToken)
    }

    const contentUrl = joinContentUrl(`/api/v1/file/content`)
    const response = await safeFetch(contentUrl, {
        body: body,
        signal: options.signal,
        credentials: credentialsForContentRead(contentUrl),
    }, true)
    if (response.failed) {
        const exception = response.exception
        if (exception.name === "AbortError") {
            return null
        }

        handleErr({
            description: `Failed to receive streamed file`,
            notification: `Failed to download file.`,
        })
        return null
    }

    const status = response.code
    if (status.notFound) {
        handleErr({
            description: `File content not found`,
            notification: `This file was not found.`,
        })
        return null
    } else if (status.failed) {
        const text = await response.text()
        const json = parseJson(text)
        handleErr({
            description: `Failed to download file.`,
            notification: json?.message || `Failed to download file.`,
            isServerDown: status.serverDown,
        })
        return null
    }

    if (!response.body) return null

    const reader = (response.body as any as ReadableStream<Uint8Array>).getReader()
    const chunks = []
    let receivedLength = 0

    while (true) {
        const { done, value } = await reader.read()
        if (done) break

        chunks.push(value)
        receivedLength += value.length
    }

    const blob = new Blob(chunks as BlobPart[], {
        type: response.headers.get("Content-Type") || "application/octet-stream",
    })
    return blob
}

/**
 * Get the contents of a blob
 */
export async function getBlobContent(blob: Blob, fileCategory: FileCategory): Promise<any | null> {
    switch (fileCategory) {
        case "html":
        case "text":
        case "md":
            return await blob.text();
        case "image":
        case "video":
        case "audio":
            return URL.createObjectURL(blob); // Use as a source in media elements
        case "pdf":
            return blob.arrayBuffer(); // Can be used with PDF viewers
        default:
            return null;
    }
}


/**
 * Initiate a file upload with TUS.
 */
export async function uploadWithTus(isMultiple: boolean = true) {
    if (supportsOpenFilePicker()) {
        try {
            const showOpenFilePicker = (window as any).showOpenFilePicker as (options?: any) => Promise<any[]>
            const handles = await showOpenFilePicker({
                multiple: isMultiple,
                excludeAcceptAllOption: false,
            })
            for (const handle of handles || []) {
                const file = await handle.getFile() as File
                // Await so incomplete-upload confirm dialogs cannot stack/race.
                await startTusUpload(file, { fileHandle: handle })
            }
        } catch {
            // User cancelled the picker (or the API failed). Do not open a second picker.
        }
        return
    }

    const input = document.createElement('input')
    input.type = 'file'
    input.style.display = 'none'
    input.multiple = isMultiple

    input.onchange = async (e) => {
        const files = (e.target as HTMLInputElement).files
        if (!files || files.length === 0) {
            return
        }

        for (const file of files) {
            // Await so incomplete-upload confirm dialogs cannot stack/race.
            await startTusUpload(file)
        }

        // Clean up the input element
        input.value = ''
        document.body.removeChild(input)
    }

    // Append to body, trigger click, and remove
    document.body.appendChild(input)
    input.click()
}


/**
 * Initiate a TUS file upload
 */
export async function startTusUpload(file: File, options: TusUploadOptions = {}) {
    uploadState.panelOpen = true

    // Construct the full target path
    const inputFilename = file.name

    // Windows folders ignore case unless the listing says otherwise
    const caseSensitive = filesState.data.folderMeta?.caseSensitive ?? appState.platform.pathStyle !== `windows`
    const targetFilename = options.targetFilename || getUniqueFilename(
        inputFilename,
        (filesState.data.entries ?? []).map(v => v.filename!),
        !caseSensitive,
    )
    const targetPath = options.targetPath || childPath(filesState.path, targetFilename)

    // Folder sessions already resolved conflicts; a leftover incomplete for the same
    // path must not open Continue/Restart dialogs. Clear local state immediately and
    // terminate the old server upload in the background so we never block the batch.
    if (options.metadata?.folderUploadSessionId) {
        const incomplete = findIncompleteByPath(targetPath)
        if (incomplete) {
            uploadState.removeUpload(targetPath)
            void removeStoredTusUpload(incomplete.urlStorageKey)
            void terminateTusUpload(incomplete.uploadUrl)
            void deleteUploadFileHandle(targetPath, incomplete.uploadUrl, incomplete.urlStorageKey)
        }
    } else {
        const conflictDecision = await resolveIncompletePathConflict(targetPath)
        if (conflictDecision === `abort`) return
        if (conflictDecision === `continue`) {
            const incomplete = findIncompleteByPath(targetPath)
            if (incomplete) {
                if (options.fileHandle) {
                    await putUploadFileHandle(targetPath, options.fileHandle)
                    if (incomplete.uploadUrl) await putUploadFileHandle(incomplete.uploadUrl, options.fileHandle)
                }
                await resumeIncompleteUpload(incomplete, file)
            }
            return
        }
    }

    beginTusUpload(file, options, targetPath, targetFilename)
}

function beginTusUpload(
    file: File,
    options: TusUploadOptions,
    targetPath: string,
    targetFilename: string,
    previousUpload: PreviousTusUpload | null = null,
) {
    console.log(`Attempting to upload ${file.name} to ${targetPath}`)

    if (options.fileHandle) {
        void putUploadFileHandle(targetPath, options.fileHandle)
    }

    // Get the actual uploaded filename from the server
    let actualFilename: string | null = null

    const upload = new tus.Upload(file, {
        endpoint: getTusUploadEndpoint(),
        retryDelays: [0, 1000, 3000, 5000, 7000, 10000, 15000, 20000],
        metadata: {
            ...(options.metadata || {}),
            path: targetPath,
        },
        chunkSize: 64 * 1024 * 1024, // 64 MB chunk
        removeFingerprintOnSuccess: true,
        onBeforeRequest: (req) => {
            const xhr = req.getUnderlyingObject() as XMLHttpRequest | null
            if (xhr) xhr.withCredentials = true
        },
        onUploadUrlAvailable: () => {
            const handle = options.fileHandle
            if (!handle) return
            // Persist under path immediately; also under upload URL once known.
            void putUploadFileHandle(targetPath, handle)
            if (upload.url) {
                void putUploadFileHandle(upload.url, handle)
            }
            const state = uploadState.get(targetPath)
            if (state) {
                state.uploadUrl = upload.url
                state.fileHandle = handle
            }
        },
        onAfterResponse: (_req, response) => {
            // Get the actual uploaded filename from the server
            // If the file already exists, the server will add a number to the end of the filename
            const res = response.getUnderlyingObject() as XMLHttpRequest | null
            const actualFilenameHeader = res?.getResponseHeader("actual-uploaded-filename")
            if (actualFilenameHeader) {
                actualFilename = decodeBase64(actualFilenameHeader)

                const state = uploadState.all[targetPath]
                if (state) {
                    state.actualPath = actualFilename
                }
            }
        },
        onError: (error) => {
            try {
                const isAborted = error?.message?.includes("aborted")
                if (isAborted) {
                    const state = uploadState.get(targetPath)
                    if (state) {
                        if (state.action === `pausing` || state.status === `paused`) {
                            state.status = `paused`
                            state.action = null
                        } else {
                            state.status = `canceled`
                        }
                    }
                    return
                }

                const res = (error as tus.DetailedError).originalResponse?.getUnderlyingObject() as XMLHttpRequest | null
                const text = res?.responseText
                const json = parseJson(text || "")
                const fileChanged = isUploadFileChangedError(error)
                const message = fileChanged
                    ? `Failed to upload "${file.name}" because the local file changed while it was being uploaded.`
                    : json?.message || text || "Failed to upload file."

                const isCustomError = json?.error === "custom"
                handleException(`Failed to upload file with TUS. Is custom error: ${isCustomError}`, message, error)

                const state = uploadState.all[targetPath]
                if (state) {
                    state.status = "failed"
                }

                // Permanent failures should not become "incomplete" after refresh.
                // Transient/network failures keep tus localStorage so the upload can resume.
                if (isCustomError || fileChanged) {
                    void forgetPersistedTusUpload(upload, targetPath, previousUpload)
                }
            } finally { startUploadFromQueue() }
        },
        onProgress: (bytesUploaded, bytesTotal) => {
            const percentage = Number(((bytesUploaded / bytesTotal) * 100).toFixed(2))
            
            const state = uploadState.all[targetPath]
            if (state) {
                state.status = "uploading"

                state.percentage = percentage
                state.bytesTotal = bytesTotal
                state.bytesUploaded = bytesUploaded
            }
        },
        onSuccess: () => {
            try {
                const uploadedFile = upload.file as File

                const uploadFolder = parentPath(targetPath) ?? `/`
                const actualUploadedPath = actualFilename ? childPath(uploadFolder, actualFilename) : null

                // Add the uploaded file to entries if it belongs in the current folder
                if (!options.refreshCurrentFolderOnSuccess && filesState.path === uploadFolder) {
                    filesState.data.entries?.push({
                        path: actualUploadedPath || targetPath,
                        filename: actualFilename || targetFilename,
                        modifiedDate: unixNowMillis(),
                        createdDate: unixNowMillis(),
                        fileType: "FILE",
                        size: uploadedFile.size,
                        permissions: filesState.data.folderMeta!.permissions,
                        isWritable: true,
                        isExecutable: true,
                        isSaved: false,
                        isSymlink: false,
                    })
                }

                const state = uploadState.all[targetPath]
                if (state) {
                    state.status = "success"
                }
                deleteUploadFileHandle(targetPath, upload.url, previousUpload?.uploadUrl, previousUpload?.urlStorageKey)

                if (options.refreshCurrentFolderOnSuccess) {
                    options.onSuccess?.()
                }
            } finally { startUploadFromQueue() }
        },
        onShouldRetry: (err, retryAttempt, options) => {
            if (isUploadFileChangedError(err)) return false

            // Try to extract JSON from the failed response
            const originalResponse = err.originalResponse?.getUnderlyingObject() as XMLHttpRequest | null
            if (originalResponse) {
                const text = originalResponse.responseText
                const json = parseJson(text || "")

                // If it's our custom error, abort retries
                if (json?.error === "custom") {
                    return false
                }
            }

            // Otherwise retry if we still have attempts left
            return retryAttempt < (options.retryDelays?.length || 0)
        },
    });

    if (previousUpload) {
        upload.resumeFromPreviousUpload(previousUpload as any)
    }

    (upload as any).onAbort = () => {
        startUploadFromQueue()
    }

    const rawStart = upload.start.bind(upload)
    upload.start = () => startUploadWithOptionalSnapshot(upload, file, options, targetPath, rawStart)

    // Preserve progress already known for this path (e.g. incomplete after refresh).
    // Otherwise queued resumes briefly show 0 MB until their request starts.
    const existing = uploadState.get(targetPath)
    const extras = {
        uploadUrl: upload.url || previousUpload?.uploadUrl || null,
        urlStorageKey: previousUpload?.urlStorageKey || existing?.urlStorageKey || null,
        previousUpload,
        bytesUploaded: existing?.bytesUploaded || 0,
        bytesTotal: existing?.bytesTotal || file.size,
        fileHandle: options.fileHandle || existing?.fileHandle || null,
    }

    // Get count of currently uploading files
    const currentlyUploadedFiles = uploadState.list.filter(v => v.status === "uploading")
    const currentlyUploadedCount = currentlyUploadedFiles.length

    // Check whether to queue or start upload
    if (currentlyUploadedCount < UPLOAD_CONCURRENCY_LIMIT) {
        if (!uploadState.addUpload(targetPath, upload, "uploading", options, extras)) return
        // Start the upload
        upload.start()
    } else {
        if (!uploadState.addUpload(targetPath, upload, "queued", options, extras)) return
    }
}

async function resolveIncompletePathConflict(targetPath: string): Promise<"proceed" | "continue" | "abort"> {
    let incomplete = findIncompleteByPath(targetPath)
    if (!incomplete?.uploadUrl) return `proceed`

    const head = await headTusUpload(incomplete.uploadUrl)
    if (!head.ok) {
        await removeStoredTusUpload(incomplete.urlStorageKey)
        uploadState.removeUpload(targetPath)
        return `proceed`
    }

    const choice = await confirmDialogState.show({
        title: `Incomplete upload found`,
        message: `An incomplete upload already exists for this file.`,
        confirmText: `Resume upload`,
        alternateText: `New upload`,
        cancelText: `Cancel`,
    })

    if (choice === true) return `continue`
    if (choice === `alternate`) {
        await clearIncompleteUpload(incomplete)
        return `proceed`
    }
    return `abort`
}

/**
 * Pick a local file for resume (File System Access API when available, else input).
 * When a handle is returned, caller can persist it for later resumes.
 */
export function pickFileForResume(acceptName?: string): Promise<{ file: File, handle?: FileSystemFileHandle } | null> {
    if (supportsOpenFilePicker()) {
        const showOpenFilePicker = (window as any).showOpenFilePicker as (options?: any) => Promise<any[]>
        return showOpenFilePicker({
            multiple: false,
            excludeAcceptAllOption: false,
        }).then(async handles => {
            const handle = handles?.[0]
            if (!handle) return null
            const file = await handle.getFile() as File
            return { file, handle }
        }).catch(() => null)
    }

    return new Promise(resolve => {
        const input = document.createElement(`input`)
        input.type = `file`
        input.style.display = `none`
        if (acceptName) {
            // Hint only; user can still pick any file.
            input.title = `Select ${acceptName}`
        }
        input.onchange = () => {
            const file = input.files?.[0] || null
            document.body.removeChild(input)
            resolve(file ? { file } : null)
        }
        input.oncancel = () => {
            document.body.removeChild(input)
            resolve(null)
        }
        document.body.appendChild(input)
        input.click()
    })
}

function fileMatchesPreviousUpload(file: File, previous: PreviousTusUpload | null, expectedSize: number): boolean {
    if (previous?.size != null && previous.size !== file.size) return false
    if (expectedSize > 0 && file.size !== expectedSize) return false
    // keep-both remaps target path; prefer original name from relativePath when present.
    const originalName = previous?.metadata?.relativePath
        ? filenameOf(previous.metadata.relativePath)
        : null
    if (originalName && file.name !== originalName) return false
    return true
}

function isClientProgressComplete(fileUpload: FileUpload, previous?: PreviousTusUpload | null): boolean {
    const total = fileUpload.bytesTotal || previous?.size || 0
    if (total <= 0) return false
    return fileUpload.bytesUploaded >= total
}

/**
 * Mark an upload done after finalize (or after the TUS temp was already deleted
 * because finalize succeeded and the client missed the response).
 */
async function markUploadFinalized(
    fileUpload: FileUpload,
    opts: {
        uploadUrl?: string | null
        urlStorageKey?: string | null
        actualFilename?: string | null
        assumedAlreadyFinalized?: boolean
    } = {},
) {
    await removeStoredTusUpload(opts.urlStorageKey)
    await deleteUploadFileHandle(fileUpload.path, opts.uploadUrl, opts.urlStorageKey)
    fileUpload.status = `success`
    if (opts.actualFilename) {
        fileUpload.actualPath = childPath(parentPath(fileUpload.path) ?? `/`, opts.actualFilename)
    }
    fileUpload.options.onSuccess?.()
    toast.success(opts.assumedAlreadyFinalized ? `Upload already completed.` : `Upload finalized.`)
}

/**
 * When bytes are fully on the server, finalize (or treat a gone upload as already finalized).
 * @returns true if the upload was resolved (success or hard failure that should stop retry/resume)
 */
async function resolveCompleteServerUpload(
    fileUpload: FileUpload,
    uploadUrl: string,
    previous: PreviousTusUpload | null,
): Promise<boolean> {
    const head = await headTusUpload(uploadUrl)

    // Temp upload already deleted after a successful finalize the client never saw.
    if (!head.ok) {
        if (isClientProgressComplete(fileUpload, previous)) {
            await markUploadFinalized(fileUpload, {
                uploadUrl,
                urlStorageKey: previous?.urlStorageKey,
                assumedAlreadyFinalized: true,
            })
            return true
        }
        return false
    }

    if (
        head.offset == null
        || head.length == null
        || head.length <= 0
        || head.offset < head.length
    ) {
        return false
    }

    const finalized = await tryFinalizeCompleteTusUpload(uploadUrl, head.offset)
    if (finalized.ok) {
        await markUploadFinalized(fileUpload, {
            uploadUrl,
            urlStorageKey: previous?.urlStorageKey,
            actualFilename: finalized.actualFilename,
        })
        return true
    }

    // Finalize already ran and wiped the TUS folder — do not start a duplicate upload.
    if (finalized.notFound) {
        await markUploadFinalized(fileUpload, {
            uploadUrl,
            urlStorageKey: previous?.urlStorageKey,
            assumedAlreadyFinalized: true,
        })
        return true
    }

    handleErr({
        description: `Failed to finalize complete TUS upload`,
        notification: finalized.message || `Failed to finalize the upload. Try again or restart it.`,
    })
    return true
}

/**
 * Pause an upload. Queued items are parked immediately so they do not auto-start.
 * In-flight uploads abort the current request and keep server bytes.
 */
export async function pauseUpload(fileUpload: FileUpload) {
    if (fileUpload.action) return

    if (fileUpload.status === `queued`) {
        fileUpload.status = `paused`
        return
    }

    if (fileUpload.status !== `uploading` || !fileUpload.upload) return

    fileUpload.action = `pausing`
    if (fileUpload.upload.url) {
        fileUpload.uploadUrl = fileUpload.upload.url
    }

    try {
        await fileUpload.upload.abort(false)
    } catch {
        // Request may already be finished; still mark paused below.
    }

    if (fileUpload.status === `uploading` || fileUpload.action === `pausing`) {
        fileUpload.status = `paused`
        fileUpload.action = null
        startUploadFromQueue()
    }
}

/**
 * Resume a paused upload (same tab; Upload instance still available).
 */
export function resumePausedUpload(fileUpload: FileUpload) {
    if (fileUpload.status !== `paused` || !fileUpload.upload) return

    if (fileUpload.upload.url) {
        fileUpload.uploadUrl = fileUpload.upload.url
    }

    const currentlyUploadedCount = uploadState.list.filter(v => v.status === `uploading`).length
    if (currentlyUploadedCount >= UPLOAD_CONCURRENCY_LIMIT) {
        fileUpload.status = `queued`
        return
    }

    fileUpload.status = `uploading`
    fileUpload.upload.start()
}

/**
 * Resume from the upload panel: paused uses the live Upload; incomplete reattaches the file.
 */
export async function resumeUpload(fileUpload: FileUpload) {
    if (fileUpload.status === `paused`) {
        resumePausedUpload(fileUpload)
        return
    }
    if (fileUpload.status === `incomplete`) {
        await resumeIncompleteUpload(fileUpload)
    }
}

/** Pause every active upload; park queued ones so they do not auto-start. */
export async function pauseAllUploads() {
    const list = [...uploadState.list]
    // Park queued uploads first so aborting in-flight ones cannot start them.
    for (const up of list) {
        if (up.status === `queued`) {
            await pauseUpload(up)
        }
    }
    for (const up of list) {
        if (up.status === `uploading`) {
            await pauseUpload(up)
        }
    }
}

/** Resume every paused/incomplete upload. */
export async function resumeAllUploads() {
    const list = [...uploadState.list]
    for (const up of list) {
        if (up.status === `paused` || up.status === `incomplete`) {
            await resumeUpload(up)
        }
    }
}

/** Resume an incomplete upload after the user reattaches the local file. */
export async function resumeIncompleteUpload(fileUpload: FileUpload, preselectedFile?: File) {
    if (fileUpload.status !== `incomplete`) return

    const previous = fileUpload.previousUpload
    if (!previous?.uploadUrl) {
        handleErr({
            description: `Incomplete upload is missing upload URL`,
            notification: `Cannot resume this upload. Please restart it.`,
        })
        return
    }

    // Bytes already on server: tus would emit success without PATCH/finalize.
    // Force an empty PATCH so the server re-runs finalize instead.
    if (await resolveCompleteServerUpload(fileUpload, previous.uploadUrl, previous)) {
        return
    }

    let file = preselectedFile || null
    let fileHandle: FileSystemFileHandle | undefined = fileUpload.fileHandle || undefined

    if (!file) {
        // Use in-memory handle first (loaded at sync) so requestPermission stays close to the click.
        if (!fileHandle) {
            const storedHandle =
                await getUploadFileHandle(fileUpload.path)
                || await getUploadFileHandle(previous.uploadUrl)
                || await getUploadFileHandle(previous.urlStorageKey)
            if (storedHandle) fileHandle = storedHandle as FileSystemFileHandle
        }

        if (fileHandle) {
            file = await fileFromStoredHandle(fileHandle)
            if (!file) {
                // Permission denied or handle stale — clear and fall through to picker.
                fileHandle = undefined
                fileUpload.fileHandle = null
            }
        }
    }

    if (!file) {
        const picked = await pickFileForResume(filenameOf(fileUpload.path))
        if (!picked) return
        file = picked.file
        fileHandle = picked.handle
    }

    if (!fileMatchesPreviousUpload(file, previous, fileUpload.bytesTotal)) {
        handleErr({
            description: `Picked file does not match incomplete upload`,
            notification: `That file does not match the incomplete upload. Pick the original file to continue.`,
        })
        return
    }

    const options: TusUploadOptions = {
        ...fileUpload.options,
        targetPath: fileUpload.path,
        targetFilename: filenameOf(fileUpload.path),
        snapshotBeforeUpload: false,
        fileHandle,
    }

    if (fileHandle) {
        fileUpload.fileHandle = fileHandle
        void putUploadFileHandle(fileUpload.path, fileHandle)
        if (previous.uploadUrl) void putUploadFileHandle(previous.uploadUrl, fileHandle)
        if (previous.urlStorageKey) void putUploadFileHandle(previous.urlStorageKey, fileHandle)
    }

    beginTusUpload(file, options, fileUpload.path, filenameOf(fileUpload.path), previous)
}

async function forgetPersistedTusUpload(
    upload: tus.Upload,
    targetPath: string,
    previousUpload: PreviousTusUpload | null,
) {
    const url = upload.url || previousUpload?.uploadUrl || null
    if (previousUpload?.urlStorageKey) {
        await removeStoredTusUpload(previousUpload.urlStorageKey)
    } else if (url) {
        const stored = await listStoredTusUploads()
        const match = stored.find(entry => entry.uploadUrl === url)
        if (match) await removeStoredTusUpload(match.urlStorageKey)
    }
    await deleteUploadFileHandle(targetPath, url, previousUpload?.urlStorageKey)
}

export async function cancelUpload(fileUpload: FileUpload) {
    if (fileUpload.action === `canceling`) return
    fileUpload.action = `canceling`

    if (
        fileUpload.status === `incomplete`
        || fileUpload.status === `paused`
        || fileUpload.status === `queued`
        || !fileUpload.upload
    ) {
        const uploadUrl = fileUpload.uploadUrl || fileUpload.upload?.url || null
        if (fileUpload.upload) {
            try {
                await fileUpload.upload.abort(!!uploadUrl)
            } catch {
                // fall through to manual cleanup
            }
        }
        await terminateTusUpload(uploadUrl)
        await removeStoredTusUpload(fileUpload.urlStorageKey)
        await deleteUploadFileHandle(
            fileUpload.path,
            uploadUrl,
            fileUpload.urlStorageKey,
        )
        uploadState.removeUpload(fileUpload.path)
        startUploadFromQueue()
        return
    }

    try {
        await fileUpload.upload.abort(true)
    } catch {
        await terminateTusUpload(fileUpload.uploadUrl || fileUpload.upload.url)
        await removeStoredTusUpload(fileUpload.urlStorageKey)
    }
    await deleteUploadFileHandle(
        fileUpload.path,
        fileUpload.uploadUrl,
        fileUpload.upload.url,
        fileUpload.urlStorageKey,
    )
    uploadState.removeUpload(fileUpload.path)
    const onAbort = (fileUpload.upload as any)?.onAbort
    if (onAbort && typeof onAbort === `function`) {
        onAbort()
    }
}

/** Cancel every non-finished upload and remove finished rows from the panel. */
export async function cancelAllUploads() {
    const list = [...uploadState.list]
    for (const up of list) {
        if (
            up.status === `success`
            || up.status === `canceled`
            || up.status === `skipped`
            || up.status === `failed`
        ) {
            uploadState.removeUpload(up.path)
            continue
        }
        await cancelUpload(up)
    }
}

function startUploadWithOptionalSnapshot(
    upload: tus.Upload,
    file: File,
    options: TusUploadOptions,
    targetPath: string,
    rawStart: () => void,
) {
    if (!options.snapshotBeforeUpload || file.size > SNAPSHOT_BEFORE_UPLOAD_MAX_BYTES) {
        rawStart()
        return
    }

    file.arrayBuffer()
        .then(buffer => {
            const snapshot = new File([buffer], file.name, {
                type: file.type,
                lastModified: file.lastModified,
            })
            const uploadWithFile = upload as unknown as { file: File }
            uploadWithFile.file = snapshot
            rawStart()
        })
        .catch(error => {
            handleException(
                `Failed to snapshot file before upload.`,
                `Failed to prepare "${file.name}" for upload. The file may have changed while it was being read.`,
                error,
            )

            const state = uploadState.all[targetPath]
            if (state) {
                state.status = "failed"
            }
            startUploadFromQueue()
        })
}

function isUploadFileChangedError(error: unknown): boolean {
    const text = `${(error as Error | undefined)?.message || ""} ${error || ""}`.toLowerCase()
    return text.includes("err_upload_file_changed") || text.includes("upload_file_changed")
}

function startUploadFromQueue() {
    const uploads = sortArrayAlphabetically(
        uploadState.list.filter(v => v.status === "queued"), 
        (v) => v.path
    )
    
    if (!uploads.length) return

    const currentlyUploadedCount = uploadState.list.filter(v => v.status === `uploading`).length
    if (currentlyUploadedCount >= UPLOAD_CONCURRENCY_LIMIT) return

    const first = uploads[0]
    if (!first.upload) {
        first.status = "failed"
        startUploadFromQueue()
        return
    }
    if (first.upload.url) {
        first.uploadUrl = first.upload.url
    }
    first.upload.start()
    first.status = "uploading"
}

/**
 * Retry a failed upload by creating a fresh tus.Upload.
 * Reusing the spent Upload instance is unreliable: it keeps a stale URL/source
 * and exhausted retry state, which can make manual retry silently do nothing.
 */
export async function retryTusUpload(fileUpload: FileUpload) {
    if (fileUpload.status !== "failed" && fileUpload.status !== "canceled") return
    if (!fileUpload.upload) return

    const previous = fileUpload.previousUpload
    const uploadUrl = fileUpload.uploadUrl || fileUpload.upload.url || previous?.uploadUrl || null
    if (uploadUrl && await resolveCompleteServerUpload(fileUpload, uploadUrl, previous)) {
        return
    }

    const file = fileUpload.upload.file as File
    const options: TusUploadOptions = {
        ...fileUpload.options,
        targetPath: fileUpload.path,
        targetFilename: filenameOf(fileUpload.path),
    }

    // Drop the spent Upload so we don't resume from its dead URL/source.
    try {
        fileUpload.upload.abort(false)
    } catch {
        // ignore abort errors on already-failed uploads
    }
    uploadState.removeUpload(fileUpload.path)

    startTusUpload(file, options)
}


/**
 * Warning for delete dialogs. Windows users expect the Recycle Bin, which Filemat does not use.
 */
export function deleteWarning() {
    return appState.platform.pathStyle === `windows`
        ? `Deleted files do not go to the Recycle Bin and cannot be restored.`
        : `This cannot be undone.`
}

export async function deleteFiles(entries: FileMetadata[]) {
    if (!entries.length) return
    const paths = entries.map(v => v.path)
    const serialized = JSON.stringify(paths)
    
    const removeToast = persistentToast_loading(`Deleting file${letterS(entries.length)}...`)
    const response = await safeFetch(`/api/v1/file/delete-list`, {
        method: "POST",
        body: formData({ pathList: serialized }),
        credentials: "same-origin"
    })
    removeToast()
    
    if (response.failed) {
        handleErr({
            description: response.exception,
            notification: `Failed to delete files: \n"${paths.join('\n')}"`
        })
        return
    }
    
    const status = response.code
    const json = response.json()
    
    if (status.failed) {
        handleErr({
            description: `Failed to delete file.`,
            notification: json.message || `Failed to delete file. (${status})`,
            isServerDown: status.serverDown
        })
        return
    }

    const result = json as { deleted: string[], failed: { path: string, message: string }[] }
    const successfullyDeleted = result.deleted
    if (result.failed.length) {
        const first = result.failed[0]
        handleErr({
            description: `Failed to delete files.`,
            notification: result.failed.length === 1
                ? `Failed to delete "${filenameOf(first.path)}": ${first.message}`
                : `${result.failed.length} files were not deleted. ${first.message}`,
        })
    }
    // Remove the deleted entry from the current entries list
    if (filesState.data.entries && entries) {
        filesState.data.entries = filesState.data.entries.filter(e => successfullyDeleted.includes(e.path) === false)
    }
    // And from the search results, where files can be deleted too
    if (filesState.search.entries) {
        filesState.search.entries = filesState.search.entries.filter(e => successfullyDeleted.includes(e.path) === false)
    }

    // Navigate to parent folder if current file was deleted
    const currentPath = filesState.data.currentMeta?.path || null
    if (currentPath && entries.some(e => currentPath === e.path || isChildOf(currentPath, e.path))) {
        let closestParent = parentPath(currentPath)
        entries.forEach((entry) => {
            if (closestParent != null && (closestParent === entry.path || isChildOf(closestParent, entry.path))) {
                closestParent = parentPath(closestParent)
            }
        })

        const pagePath = filesState.isShared ? filesState.meta.pagePath : "/files"
        if (closestParent) navigateToFilePath(closestParent, pagePath)
    }
    
    // If deleted entry was selected, clear selection
    filesState.selectedEntries.unselectAll(successfullyDeleted)

    const unsuccessfulCount = paths.length - successfullyDeleted.length
    if (unsuccessfulCount > 0) {
        handleErr({
            notification: `Failed to delete ${unsuccessfulCount} file${letterS(unsuccessfulCount)}.`
        })
    }
}


export function downloadFilesAsZip(paths: string[], shareToken: string | undefined = undefined) {
    const serializedList = JSON.stringify(paths)

    const body = formData({ pathList: serializedList })
    if (shareToken) {
        body.append(`shareToken`, shareToken)
    }

    downloadFiles(joinContentUrl(`/api/v1/file/zip-multiple-content`), { body })
}

export function supportsDirectoryPicker(): boolean {
    return typeof (window as Window & { showDirectoryPicker?: unknown }).showDirectoryPicker === `function`
}

const FOLDER_ENTRIES_URL = `/api/v1/folder/file-and-folder-entries`

type FolderSaveContext = {
    batchAbort: AbortController
    shareToken: string | null
    jobIds: string[]
    touchedPaths: Set<string>
    plan: PlannedDownloadEntry[]
    // Local names given per local folder, so two server names never write one local file
    localNames: Map<string, string[]>
}

/**
 * Streams selected files/folders into a local directory via the File System Access API.
 * Progress is shown in DownloadPanel (no blob buffering, no sticky toast).
 */
export async function downloadFilesAsFolder(
    paths: string[],
    rootHandle: FileSystemDirectoryHandle,
    shareToken: string | undefined = undefined,
) {
    const batchAbort = new AbortController()
    const ctx: FolderSaveContext = {
        batchAbort,
        shareToken: shareToken ?? null,
        jobIds: [],
        touchedPaths: new Set(),
        plan: [],
        localNames: new Map(),
    }

    downloadState.batchAborts.add(batchAbort)
    downloadState.panelOpen = true
    downloadState.panelExpanded = true

    try {
        for (const path of paths) {
            if (isFolderSaveAborted(ctx, null)) break
            await planPathForDownload(path, ``, ctx, null)
        }

        if (isFolderSaveAborted(ctx, null)) return

        const conflicts = await collectDownloadConflicts(rootHandle, ctx.plan)
        let resolutions: Record<string, FolderDownloadResolution> = {}
        if (conflicts.length) {
            const resolved = await uploadConflictDialogState.show({
                conflicts,
                confirmText: `Start download`,
            })
            if (!resolved) {
                discardFolderSave(ctx)
                return
            }
            resolutions = resolved
        }

        if (isFolderSaveAborted(ctx, null)) return

        const resolvedPlan = await applyDownloadResolutions(rootHandle, ctx.plan, conflicts, resolutions)
        const skippedCount = resolvedPlan.files.filter(file => file.skipped).length
        const queuedCount = resolvedPlan.files.filter(file => !file.skipped).length

        if (skippedCount) {
            toast.plain(`${skippedCount} file${letterS(skippedCount)} skipped.`)
        }

        await materializeDownloadPlan(rootHandle, resolvedPlan, ctx, {
            createLocal: queuedCount > 0 || skippedCount === 0,
        })
        for (const jobId of ctx.jobIds) {
            const job = downloadState.getJob(jobId)
            if (job) job.listing = false
        }
        if (queuedCount > 0) {
            await processDownloadQueue(ctx)
        }
    } catch (e) {
        if (!batchAbort.signal.aborted) {
            handleException(`Failed to save files to folder.`, `Failed to save files to folder.`, e)
        }
    } finally {
        for (const jobId of ctx.jobIds) {
            const job = downloadState.getJob(jobId)
            if (job) job.listing = false
        }
        downloadState.batchAborts.delete(batchAbort)
    }

    let failedCount = 0
    for (const path of ctx.touchedPaths) {
        if (downloadState.files[path]?.status === `failed`) failedCount++
    }
    if (failedCount > 0) {
        handleErr({
            notification: `Failed to save ${failedCount} file${letterS(failedCount)}.`,
        })
    }
}

function discardFolderSave(ctx: FolderSaveContext) {
    ctx.batchAbort.abort()
    for (const jobId of ctx.jobIds) {
        downloadState.removeJob(jobId)
    }
    ctx.jobIds.length = 0
    ctx.touchedPaths.clear()
    ctx.plan = []
}

function isFolderSaveAborted(ctx: FolderSaveContext, jobId: string | null): boolean {
    if (ctx.batchAbort.signal.aborted) return true
    if (!jobId) return false
    const job = downloadState.getJob(jobId)
    if (!job) return ctx.jobIds.includes(jobId)
    return job.abortController.signal.aborted
}

function mergedSaveSignal(ctx: FolderSaveContext, jobId: string | null): AbortSignal {
    const job = jobId ? downloadState.getJob(jobId) : null
    if (!job) return ctx.batchAbort.signal

    const merged = new AbortController()
    const onAbort = () => merged.abort()
    if (ctx.batchAbort.signal.aborted || job.abortController.signal.aborted) {
        merged.abort()
        return merged.signal
    }
    ctx.batchAbort.signal.addEventListener(`abort`, onAbort, { once: true })
    job.abortController.signal.addEventListener(`abort`, onAbort, { once: true })
    return merged.signal
}

function addSaveJob(
    ctx: FolderSaveContext,
    id: string,
    options: { kind: `file` | `folder`, displayPath: string },
) {
    const job = downloadState.addJob(id, options)
    if (!ctx.jobIds.includes(id)) ctx.jobIds.push(id)
    return job
}

function addSaveFile(
    ctx: FolderSaveContext,
    path: string,
    options: Parameters<typeof downloadState.addFile>[1],
) {
    const entry = downloadState.addFile(path, {
        ...options,
        shareToken: options.shareToken ?? ctx.shareToken,
    })
    if (entry) ctx.touchedPaths.add(path)
    return entry
}

async function planPathForDownload(
    path: string,
    parentRelativePathValue: string,
    ctx: FolderSaveContext,
    jobId: string | null,
): Promise<void> {
    const isRoot = jobId === null
    const currentJobId = jobId ?? path

    if (isRoot) {
        addSaveJob(ctx, currentJobId, {
            kind: `file`,
            displayPath: filenameOf(path) || path,
        })
    }

    if (isFolderSaveAborted(ctx, currentJobId)) return

    const result = await getFileData(path, FOLDER_ENTRIES_URL, mergedSaveSignal(ctx, currentJobId), {
        shareToken: ctx.shareToken ?? undefined,
        silent: true,
    })

    if (isFolderSaveAborted(ctx, currentJobId)) return
    if (result.isUnsuccessful || !result.value) {
        const job = downloadState.getJob(currentJobId)
        if (job) job.listing = false
        addSaveFile(ctx, path, {
            jobId: currentJobId,
            displayPath: filenameOf(path),
            status: `failed`,
        })
        return
    }

    const { meta, entries } = result.value
    await planFromMeta(meta, entries, parentRelativePathValue, ctx, isRoot ? null : currentJobId)
}

async function planFromMeta(
    meta: FileMetadata,
    entries: FullFileMetadata[] | null | undefined,
    parentRelativePathValue: string,
    ctx: FolderSaveContext,
    jobId: string | null,
): Promise<void> {
    if (isFolderSaveAborted(ctx, jobId)) return

    const name = meta.filename || filenameOf(meta.path)
    if (!name) {
        const rootJobId = jobId ?? meta.path
        if (!jobId) {
            addSaveJob(ctx, rootJobId, {
                kind: `file`,
                displayPath: filenameOf(meta.path) || meta.path,
            })
        }
        const job = downloadState.getJob(rootJobId)
        if (job) job.listing = false
        addSaveFile(ctx, meta.path, {
            jobId: rootJobId,
            displayPath: filenameOf(meta.path),
            status: `failed`,
        })
        return
    }

    const isRoot = jobId === null
    const currentJobId = jobId ?? meta.path
    if (isRoot) {
        addSaveJob(ctx, currentJobId, {
            kind: isFolder(meta) ? `folder` : `file`,
            displayPath: name,
        })
    }

    if (isFolderSaveAborted(ctx, currentJobId)) return

    if (isFolder(meta)) {
        // A file's local name is picked in planKnownFile
        const localName = uniqueLocalFilename(parentRelativePathValue, toLocalFilename(name), ctx.localNames)
        const relativePath = joinRelativePath(parentRelativePathValue, localName)
        ctx.plan.push({
            remotePath: meta.path,
            relativePath,
            name: localName,
            kind: `directory`,
            size: 0,
            jobId: currentJobId,
        })

        if (!entries?.length) return

        for (const entry of entries) {
            if (isFolderSaveAborted(ctx, currentJobId)) return
            if (isFolder(entry)) {
                await planPathForDownload(entry.path, relativePath, ctx, currentJobId)
            } else if (isFile(entry)) {
                planKnownFile(entry, relativePath, currentJobId, ctx)
            }
        }
        return
    }

    if (isFile(meta)) {
        planKnownFile(meta, parentRelativePathValue, currentJobId, ctx)
        return
    }

    addSaveFile(ctx, meta.path, {
        jobId: currentJobId,
        displayPath: name,
        status: `failed`,
    })
}

function planKnownFile(
    meta: FileMetadata,
    parentRelativePathValue: string,
    jobId: string,
    ctx: FolderSaveContext,
) {
    if (isFolderSaveAborted(ctx, jobId)) return

    const name = meta.filename || filenameOf(meta.path)
    if (!name) {
        addSaveFile(ctx, meta.path, {
            jobId,
            displayPath: filenameOf(meta.path),
            status: `failed`,
        })
        return
    }

    const localName = uniqueLocalFilename(parentRelativePathValue, toLocalFilename(name), ctx.localNames)
    ctx.plan.push({
        remotePath: meta.path,
        relativePath: joinRelativePath(parentRelativePathValue, localName),
        name: localName,
        kind: `file`,
        size: meta.size || 0,
        jobId,
    })
}

async function materializeDownloadPlan(
    rootHandle: FileSystemDirectoryHandle,
    resolved: ResolvedDownloadPlan,
    ctx: FolderSaveContext,
    options: { createLocal: boolean },
) {
    const dirs = new Map<string, FileSystemDirectoryHandle>()
    dirs.set(``, rootHandle)

    if (options.createLocal) {
        for (const directory of resolved.directories) {
            if (isFolderSaveAborted(ctx, directory.jobId)) return

            const parentRel = parentRelativePath(directory.localRelativePath)
            const parent = dirs.get(parentRel)
            if (!parent) continue

            try {
                const handle = await parent.getDirectoryHandle(filenameOfRelativePath(directory.localRelativePath), { create: true })
                dirs.set(directory.localRelativePath, handle)
            } catch {
                // Files under this folder are marked failed when their parent handle is missing.
            }
        }
    }

    for (const file of resolved.files) {
        if (isFolderSaveAborted(ctx, file.jobId)) return

        if (file.skipped) {
            addSaveFile(ctx, file.remotePath, {
                jobId: file.jobId,
                displayPath: file.displayName,
                bytesTotal: file.size,
                status: `skipped`,
            })
            continue
        }

        if (!options.createLocal) continue

        const parent = dirs.get(parentRelativePath(file.localRelativePath))
        if (!parent) {
            addSaveFile(ctx, file.remotePath, {
                jobId: file.jobId,
                displayPath: file.displayName,
                status: `failed`,
            })
            continue
        }

        try {
            const fileHandle = await parent.getFileHandle(file.displayName, { create: true })
            if (isFolderSaveAborted(ctx, file.jobId)) return
            addSaveFile(ctx, file.remotePath, {
                jobId: file.jobId,
                displayPath: file.displayName,
                bytesTotal: file.size,
                fileHandle,
                status: `queued`,
            })
        } catch {
            addSaveFile(ctx, file.remotePath, {
                jobId: file.jobId,
                displayPath: file.displayName,
                status: `failed`,
            })
        }
    }
}

async function processDownloadQueue(ctx: FolderSaveContext) {
    const jobIdSet = new Set(ctx.jobIds)
    const queued = valuesOf(downloadState.files).filter(d => d.status === `queued` && jobIdSet.has(d.jobId))

    for (const dl of queued) {
        if (isFolderSaveAborted(ctx, dl.jobId) || dl.status === `canceled`) {
            if (dl.status === `queued`) dl.status = `canceled`
            continue
        }
        await downloadOneQueuedFile(dl)
    }

    if (ctx.batchAbort.signal.aborted) {
        for (const id of ctx.jobIds) {
            for (const dl of downloadState.filesForJob(id)) {
                if (dl.status === `queued`) dl.status = `canceled`
            }
        }
    }
}

async function downloadOneQueuedFile(dl: FileDownload) {
    if (dl.status === `canceled` || dl.status === `failed` || dl.status === `success` || dl.status === `skipped`) return

    if (!dl.fileHandle) {
        dl.status = `failed`
        return
    }

    const job = downloadState.getJob(dl.jobId)
    if (!job || job.abortController.signal.aborted) {
        dl.status = `canceled`
        return
    }

    const abortController = new AbortController()
    const abortFromJob = () => abortController.abort()
    job?.abortController.signal.addEventListener(`abort`, abortFromJob)
    if (job?.abortController.signal.aborted) abortController.abort()

    dl.abortController = abortController
    dl.status = `downloading`
    dl.bytesDownloaded = 0
    dl.percentage = 0

    let writable: FileSystemWritableFileStream | null = null
    try {
        if (abortController.signal.aborted) {
            dl.status = `canceled`
            return
        }

        writable = await dl.fileHandle.createWritable()
        const contentUrl = getContentUrl(dl.path, { shareToken: dl.shareToken })
        const response = await fetch(contentUrl, {
            credentials: credentialsForContentRead(contentUrl),
            signal: abortController.signal,
        })
        if (!response.ok || !response.body) {
            await writable.abort()
            dl.status = `failed`
            return
        }

        const headerLength = Number(response.headers.get(`Content-Length`))
        if (Number.isFinite(headerLength) && headerLength > 0) {
            dl.bytesTotal = headerLength
        }

        let loaded = 0
        const total = dl.bytesTotal
        const progress = new TransformStream<Uint8Array, Uint8Array>({
            transform(chunk, controller) {
                loaded += chunk.byteLength
                dl.bytesDownloaded = loaded
                dl.percentage = total
                    ? Number(((loaded / total) * 100).toFixed(2))
                    : 0
                controller.enqueue(chunk)
            },
        })

        await response.body.pipeThrough(progress).pipeTo(writable, {
            signal: abortController.signal,
        })
        writable = null

        if (abortController.signal.aborted) {
            dl.status = `canceled`
        } else {
            dl.status = `success`
            dl.bytesDownloaded = total || dl.bytesDownloaded
            if (total) dl.percentage = 100
        }
    } catch (e) {
        if (writable) {
            try { await writable.abort() } catch { /* ignore */ }
        }
        if (abortController.signal.aborted || (e instanceof DOMException && e.name === `AbortError`)) {
            dl.status = `canceled`
        } else {
            dl.status = `failed`
        }
    } finally {
        job?.abortController.signal.removeEventListener(`abort`, abortFromJob)
        dl.abortController = null
    }
}

export function cancelDownload(dl: FileDownload) {
    if (dl.status === `success` || dl.status === `canceled` || dl.status === `failed` || dl.status === `skipped`) {
        downloadState.removeFile(dl.path)
        return
    }

    if (dl.status === `queued`) {
        dl.status = `canceled`
        return
    }

    if (dl.status === `downloading`) {
        dl.abortController?.abort()
        dl.status = `canceled`
    }
}

export function cancelDownloadJob(jobId: string) {
    const job = downloadState.getJob(jobId)
    job?.abortController.abort()
    if (job) job.listing = false

    const files = downloadState.filesForJob(jobId)
    const allDone = files.length > 0 && files.every(f => f.status === `success` || f.status === `canceled` || f.status === `failed` || f.status === `skipped`)
    if (allDone) {
        downloadState.removeJob(jobId)
        return
    }

    for (const dl of files) {
        if (dl.status === `queued`) {
            dl.status = `canceled`
        } else if (dl.status === `downloading`) {
            dl.abortController?.abort()
            dl.status = `canceled`
        }
    }
}

export async function cancelAllDownloads() {
    for (const abort of downloadState.batchAborts) {
        abort.abort()
    }
    downloadState.batchAborts.clear()

    forEachObject(downloadState.jobs, (_id, job) => {
        job.abortController.abort()
        job.listing = false
    })

    forEachObject(downloadState.files, (_k, dl) => {
        if (dl.status === `queued`) {
            dl.status = `canceled`
        } else if (dl.status === `downloading`) {
            dl.abortController?.abort()
            dl.status = `canceled`
        }
    })
}


/**
 * Triggers a native browser download without buffering the body in JS.
 *
 * GET uses an anchor. POST submits a hidden form into a hidden iframe
 * so `Content-Disposition: attachment` streams straight to disk.
 * A GET on a content host with another origin also loads in a hidden iframe: requests from inside the page
 * send the host's partitioned cookie, which an anchor's request doesn't when third-party cookies are blocked.
 */
export function downloadFiles(
    url: string,
    p: {
        body?: FormData,
        method?: `POST` | `GET`
    }
) {
    const method = p.method || `POST`

    if (method === `GET` && isCrossOriginUrl(url)) {
        const iframe = document.createElement(`iframe`)
        iframe.style.display = `none`
        iframe.src = url
        document.body.appendChild(iframe)
        return
    }

    if (method === `GET`) {
        const a = document.createElement(`a`)
        a.style.display = `none`
        a.href = url
        a.download = ``
        document.body.appendChild(a)
        a.click()
        document.body.removeChild(a)
        return
    }

    const iframeName = `filemat-download-${generateRandomString(12)}`
    const iframe = document.createElement(`iframe`)
    iframe.name = iframeName
    iframe.style.display = `none`
    document.body.appendChild(iframe)

    const form = document.createElement(`form`)
    form.method = `POST`
    form.action = url
    form.target = iframeName
    form.style.display = `none`

    if (p.body) {
        for (const [key, value] of p.body.entries()) {
            if (typeof value !== `string`) continue
            const input = document.createElement(`input`)
            input.type = `hidden`
            input.name = key
            input.value = value
            form.appendChild(input)
        }
    }

    document.body.appendChild(form)
    form.submit()
    form.remove()
}


export async function moveFile(path: string, newPath: string) {
    const isRename = parentPath(path) === parentPath(newPath)

    const removeToast = isRename === false ? persistentToast_loading("Moving file...") : () => {}

    const response = await safeFetch(`/api/v1/file/move`, {
        body: formData({ path: path, newPath: newPath })
    })
    removeToast()

    if (response.failed) {
        handleException(`Failed to move file.`, `Failed to move file.`, response.exception)
        return
    }

    const status = response.code
    const json = response.json()

    if (status.notFound) {
        handleErr({
            notification: `Moved file was not found.`
        })
        return
    } else if (status.failed) {
        handleErr({
            description: `Failed to move file.`,
            notification: json.message || `Failed to move file.`,
            isServerDown: status.serverDown
        })
        return
    }

    updateFileListAfterFileMove(path, newPath)
}

export async function copyFile(path: string, newPath: string) {
    const removeToast = persistentToast_loading("Copying file...")

    const response = await safeFetch(`/api/v1/file/copy`, {
        body: formData({ path, newPath })
    })
    removeToast()

    if (response.failed) {
        handleException(`Failed to copy file.`, `Failed to copy file.`, response.exception)
        return
    }
    
    const status = response.code
    const json = response.json()

    if (status.notFound) {
        handleErr({
            notification: `Copied file was not found.`
        })
        return
    } else if (status.failed) {
        handleErr({
            description: `Failed to copy file.`,
            notification: json.message || `Failed to copy file.`,
            isServerDown: status.serverDown
        })
        return
    }

    if (json) {
        const meta = json as FullFileMetadata
        addComputedValuesToFileMeta(meta)

        // Add copied file to entries of current folder
        if (filesState.data.folderMeta && isDirectChildOf(newPath, filesState.data.folderMeta.path)) {
            filesState.data.entries?.push(meta)
        }
    } else {
        // Is destination file in current folder
        if (filesState.data.folderMeta && isDirectChildOf(newPath, filesState.data.folderMeta.path)) {
            // Is original file in current folder
            if (isDirectChildOf(path, filesState.data.folderMeta.path)) {
                const originalEntry = filesState.data.entries!.find(v => v.path === path)
                
                if (originalEntry) {
                    const newEntry = structuredClone(originalEntry)
                    const now = unixNowMillis()
                    newEntry.path = newPath
                    newEntry.modifiedDate = now
                    newEntry.createdDate = now
                    
                    filesState.data.entries!.push(newEntry)
                }
            }
        }
    }
}

export async function moveMultipleFiles(newParentPath: string, paths: string[]) {
    const removeToast = persistentToast_loading("Moving files...")
    
    const response = await safeFetch(`/api/v1/file/move-multiple`, {
        body: formData({ newParent: newParentPath, paths: JSON.stringify(paths) })
    })
    removeToast()

    if (response.failed) {
        handleException(`Failed to move files.`, `Failed to move files.`, response.exception)
        return
    }

    const status = response.code
    const json = response.json()

    if (status.failed) {
        handleErr({
            description: `Failed to move file.`,
            notification: json.message || `Failed to move file.`,
            isServerDown: status.serverDown
        })
        return
    }

    const result = json as { moved: string[], failed: { path: string, message: string }[] }

    result.moved.forEach(oldPath => {
        const newPath = childPath(newParentPath, filenameOf(oldPath))
        updateFileListAfterFileMove(oldPath, newPath)
    })

    // Why each file wasn't moved, like a delete of several files
    if (result.failed.length) {
        const first = result.failed[0]
        handleErr({
            description: `Failed to move files.`,
            notification: result.failed.length === 1
                ? `Failed to move "${filenameOf(first.path)}": ${first.message}`
                : `${result.failed.length} files were not moved. ${first.message}`,
        })
    }
}

function updateFileListAfterFileMove(oldPath: string, newPath: string) {
    console.log(`moving`, oldPath, newPath)
    if (isChildOf(oldPath, filesState.path)) {
        const entry = filesState.data.entries?.find(v => v.path === oldPath)
        if (entry) {
            // Check if file was moved in the same folder
            if (parentPath(oldPath) === parentPath(newPath)) {
                entry.filename = filenameOf(newPath)
                entry.path = newPath
            } else {
                arrayRemove(filesState.data.entries!, (v) => v.path === oldPath)
                filesState.data.entries
            }
        }
    }
    
    filesState.selectedEntries.unselect(oldPath)
}

export async function getFileLastModifiedDate(
    path: string, 
    {
        silent = true,
        shareToken
    }: {
        silent?: boolean,
        shareToken?: string,
    }
): Promise<number | null> {
    const response = await safeFetch(`/api/v1/file/last-modified-date`, { 
        body: formData({ path: path, shareToken: shareToken })
    })
    if (response.failed) {
        handleException(`Failed to get last modified date of current file.`, null, response.exception)
        return null
    }
    const status = response.code
    const content = response.content

    if (status.ok) {
        const int = parseInt(content)
        return int
    } else if (status.notFound) {
        if (!silent) {
            handleErr({
                description: `File not found when getting modification date`,
                notification: `This file was not found.`
            })
        }
        return null
    } else if (status.failed) {
        handleErr({
            description: `Failed to check file modification time.`,
            notification: response.json().message || `Failed to check file modification time.`,
            isServerDown: status.serverDown
        })
        return null
    }

    return null
}

export function navigateToFilePath(path: string, pagePath: string) {
    return goto(filePageUrl(path, pagePath))
}