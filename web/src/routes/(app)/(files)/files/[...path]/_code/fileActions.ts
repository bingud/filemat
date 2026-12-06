import { moveMultipleFiles, moveFile, deleteFiles, deleteWarning, downloadFilesAsZip, downloadFiles, downloadFilesAsFolder, supportsDirectoryPicker } from "$lib/code/module/files/files"
import { filesState } from "$lib/code/stateObjects/filesState.svelte";
import { confirmDialogState, downloadChooserState, folderSelectorState } from "$lib/code/stateObjects/subState/utilStates.svelte";
import { arrayRemove, formData, handleErr, handleException, isFolder, parseJson, safeFetch, valuesOf } from "$lib/code/util/codeUtil.svelte"
import { toast } from "@jill64/svelte-toast";
import { textFileViewerState } from "./textFileViewerState.svelte";
import { getContentUrl } from "$lib/code/util/stateUtils";
import { Validator } from "$lib/code/util/validation"
import { childPath, isDirectChildOf, filenameOf, isChildOf } from "$lib/code/util/path"
import type { FullFileMetadata } from "$lib/code/auth/types"


export async function option_moveSelectedFiles() {
    if (!filesState.selectedEntries.hasSelected || !filesState.data.folderMeta) return

    const newParentPath = await folderSelectorState.show!({
        title: "Choose the target folder.",
        initialSelection: filesState.path,
        hideFilenameInput: true,
    })
    if (!newParentPath) return

    if (filesState.selectedEntries.hasMultiple) {
        moveMultipleFiles(newParentPath, filesState.selectedEntries.list)
    } else {
        const selected = filesState.selectedEntries.singlePath
        if (!selected || !filesState.data.entries) return

        const filename = filenameOf(selected)
        moveFile(selected, childPath(newParentPath, filename))
    }
}


/**
 * The selected entries: the selected search results while searching, else the selection in the folder.
 * Search results are looked up in the results, since most of them are not in the open folder.
 */
function selectedMetaList(): FullFileMetadata[] {
    const selected = filesState.selectedEntries
    if (!filesState.isSearchOpen) return selected.metaList

    const results = new Map((filesState.search.entries ?? []).map((entry) => [entry.path, entry]))
    return selected.searchList.map((path) => results.get(path)).filter((entry) => !!entry)
}

/** Names the files to delete, so the dialog says what goes: `"a.txt"`, or `3 files: a.txt, b.txt, c.txt` and at most 5 names */
export function deletedNames(list: { path: string, filename?: string | null }[]): string {
    const names = list.map((entry) => `"${entry.filename || filenameOf(entry.path)}"`)
    if (names.length === 1) return names[0]
    const shown = names.slice(0, 5).join(`, `)
    const more = names.length > 5 ? ` and ${names.length - 5} more` : ``
    return `${names.length} files: ${shown}${more}`
}

export function option_deleteSelectedFiles() {
    const list = selectedMetaList()
    if (!list.length) return;

    confirmDialogState.show({
        title: "Delete File",
        message: `Are you sure you want to delete ${deletedNames(list)}? ${deleteWarning()}`,
        confirmText: "Delete",
        cancelText: "Cancel"
    })?.then((confirmed: boolean) => {
        if (!confirmed) return;

        deleteFiles(list)
    })
}


export async function option_downloadSelectedFiles(e: MouseEvent, inputList: string[] | null = null) {
    const selected = inputList || filesState.selectedEntries.list
    if (!selected || !selected.length) return

    if (selected.length > 1) {
        await downloadMultiOrFolder(selected)
        return
    }

    const path = selected[0]
    const meta = metaForDownloadPath(path)

    if (meta && isFolder(meta)) {
        await downloadMultiOrFolder(selected)
        return
    }

    downloadFiles(getContentUrl(path, { download: true }), { method: `GET` })
}

/** Resolve entry/folder meta for a path without requiring it to be selected. */
function metaForDownloadPath(path: string) {
    if (filesState.data.folderMeta?.path === path) {
        return filesState.data.folderMeta
    }

    const entries = filesState.isSearchOpen
        ? filesState.search.entries
        : filesState.data.entries

    return entries?.find(e => e.path === path) ?? null
}

export async function option_downloadCurrentFolder() {
    const folder = filesState.data.folderMeta
    if (!folder) return

    await downloadMultiOrFolder([folder.path])
}

async function downloadMultiOrFolder(paths: string[]) {
    const shareToken = filesState.getShareToken()
    const roots = dropNestedDownloadPaths(paths)

    if (!supportsDirectoryPicker()) {
        downloadFilesAsZip(roots, shareToken)
        return
    }

    const choice = await downloadChooserState.show()
    if (!choice || choice.kind === `cancel`) return

    if (choice.kind === `zip`) {
        downloadFilesAsZip(roots, shareToken)
        return
    }

    await downloadFilesAsFolder(roots, choice.handle, shareToken)
}

/** Drop paths that already sit under another selected folder so a search mix of parent+child is walked once. */
function dropNestedDownloadPaths(paths: string[]): string[] {
    return paths.filter(path => !paths.some(other => other !== path && isChildOf(path, other)))
}

export async function handleNewFolder() {
    filesState.ui.newFilePopoverOpen = false

    const folderName = prompt("Enter folder name:")
    if (!folderName) return
    const invalidReason = Validator.filename(folderName)
    if (invalidReason) {
        toast.error(invalidReason)
        return
    }

    const parentPath = filesState.path
    const targetPath = childPath(parentPath, folderName)

    const response = await safeFetch('/api/v1/folder/create', {
        method: 'POST',
        body: formData({ path: targetPath })
    })
    if (response.failed) {
        handleErr({
            description: "Failed to create folder",
            notification: "Failed to create folder.",
        })
        return
    }

    const status = response.code
    const json = response.json()

    if (status.notFound) {
        handleErr({
            description: "Parent folder not found when creating folder",
            notification: "This folder was not found."
        })
        return
    } else if (status.failed) {
        handleErr({
            description: "Failed to create folder.",
            notification: json.message || "Failed to create folder.",
            isServerDown: status.serverDown
        })
        return
    }

    // The user may have left the folder while it was being created
    if (filesState.path !== parentPath) return

    // The server's metadata: the user's real permissions on the folder, and whether it's saved
    // Listed under the path the user sees, which may differ from the server's resolved one under a linked folder
    const folderMeta: FullFileMetadata = { ...(json as FullFileMetadata), path: targetPath, filename: folderName, isSymlink: false }
    filesState.data.entries?.push(folderMeta)
}


export async function saveEditedFile() {
    if (!textFileViewerState.isFileSavable) return console.log(`File is not savable.`)
    if (!textFileViewerState.textEditor) return console.log(`Editor is null.`)

    const confirmation = await confirmDialogState.show({ 
        title: "Save file",
        message: "Are you sure you want to save this file?",
        confirmText: "Yes",
        cancelText: "Cancel"
    })
    if (!confirmation) return console.log(`Save canceled.`)

    const filePath = textFileViewerState.filePath
    if (!filePath) return console.log(`Edited file path is null.`)

    const doc = textFileViewerState.textEditor.state.doc
    const newContent = doc.toString()

    if (filesState.data.decodedContent === newContent) return console.log(`Content did not change.`)

    const response = await safeFetch(`/api/v1/file/edit`, {  
        body: formData({ path: filePath, content: newContent.toString() })
    })
    if (response.failed) {
        handleException(`Exception when editing file.`, `Failed to edit file.`, response.exception)
        return
    }

    const text = response.content
    const json = parseJson(text)
    
    if (response.code.failed) {
        handleErr({
            description: `Failed to edit file (${response.status}).`,
            notification: json.message || `Failed to edit file.`,
            isServerDown: response.code.serverDown
        })
        return
    }

    const modifiedDate = json.modifiedDate
    const size = json.size

    // Update file data
    if (filesState.path === filePath) {
        filesState.data.decodedContent = newContent
        filesState.data.fileMeta!.modifiedDate = modifiedDate
        filesState.data.fileMeta!.size = size
    }

    // Update folder data
    if (filesState.data.folderMeta && isDirectChildOf(filePath, filesState.data.folderMeta.path)) {
        filesState.data.entries!.forEach(entry => {
            if (entry.path === filePath) {
                entry.modifiedDate = modifiedDate
                entry.size = size
            }
        })
    }

    textFileViewerState.isFileSavable = false

    toast.success(`File saved.`)
}

export async function option_cancelFileEdit() {
    const c = await confirmDialogState.show({
        title: "Unsaved changes",
        message: "Do you want to cancel unsaved changes to this file?",
        confirmText: "Yes",
        cancelText: "No"
    })
    if (!c) return

    textFileViewerState.createTextEditor()
}