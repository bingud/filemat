<script lang="ts">
    import type { FileMetadata, FullFileMetadata } from "$lib/code/auth/types"
    import { isFolder, safeFetch, formData, handleException, handleErr, includesList } from "$lib/code/util/codeUtil.svelte"
    import { childPath, parentPath, filenameOf } from "$lib/code/util/path"
    import { onMount } from "svelte"
    import { filesState } from "$lib/code/stateObjects/filesState.svelte"
    import UploadPanel from "../ui/UploadPanel.svelte"
    import DownloadPanel from "../ui/DownloadPanel.svelte"
    import { uploadState } from "$lib/code/stateObjects/subState/uploadState.svelte"
    import { downloadState } from "$lib/code/stateObjects/subState/downloadState.svelte"
    import { copyFile, deleteFiles, deleteWarning, moveFile, moveMultipleFiles } from "$lib/code/module/files/files"
    import { confirmDialogState, folderSelectorState, inputDialogState } from "$lib/code/stateObjects/subState/utilStates.svelte"
    import FolderTreeSelector from "../ui/FolderTreeSelector.svelte"
    import { appState } from '$lib/code/stateObjects/appState.svelte'
    import { isDialogOpen } from "$lib/code/util/stateUtils"
    import { Validator } from "$lib/code/util/validation"
    import { toast } from "@jill64/svelte-toast"
    import { textFileViewerState } from "../../_code/textFileViewerState.svelte"
    import { openEntry, selectSiblingFile, scrollSelectedEntryIntoView, handleTypeAheadKey, handleEscapeUnselect, selectEntryVertically } from "../../_code/fileBrowserUtil.svelte";
    import FileList from "./FileList.svelte";
    import TypeAheadChip from "./TypeAheadChip.svelte";
    import Loader from "$lib/component/Loader.svelte";

    // TODO - Temporary fix
    // Svelte doesnt feel like being reactive
    $effect(() => {
        filesState.currentFile.originalFileCategory
        filesState.currentFile.displayedFileCategory
    })

    onMount(() => {
        // Set the selected entry path
        setSelectedEntryPath()

        window.addEventListener('keydown', handleKeyDown)
        window.addEventListener('pointerdown', resetTypeAhead, true)

        return () => {
            window.removeEventListener('keydown', handleKeyDown)
            window.removeEventListener('pointerdown', resetTypeAhead, true)
        }
    })

    function resetTypeAhead() {
        filesState.typeAhead.reset()
    }


    function setSelectedEntryPath() {
        const selectedEntryPath = filesState.selectedEntries.selectedPositions.getChild(filesState.path)
        if (!selectedEntryPath) return

        const filename = childPath(filesState.path, selectedEntryPath)
        
        if (filesState.data.entries?.some(v => v.path === filename)) {
            filesState.selectedEntries.setSelected(filename)
            // Scroll to the selected entry after a small delay to ensure DOM is updated
            scrollSelectedEntryIntoView()
        }
    }

    function handleKeyDown(event: KeyboardEvent) {
        if (isDialogOpen()) return resetTypeAhead()
        if (textFileViewerState.isFocused) return
        if (filesState.metaLoading) return

        if (handleTypeAheadKey(event)) return
        if (handleEscapeUnselect(event)) return

        // Check if Delete key was pressed
        if (event.key === 'Delete' && !event.ctrlKey && !event.altKey && !event.metaKey) {
            // Check if we have a selected entry
            if (filesState.selectedEntries.singlePath && filesState.data.entries) {
                // Find the selected entry in the entries list
                const selectedEntry = filesState.data.entries.find(e => e.path === filesState.selectedEntries.singlePath)
                if (selectedEntry) {
                    // Delete the selected entry
                    option_delete(selectedEntry)
                }
            }
        } 
        
        // Handle Up and Down arrow keys for entry navigation
        if (
            (event.key === 'ArrowUp' || event.key === 'ArrowDown' || event.key === 'ArrowLeft' || event.key === 'ArrowRight')
            && !event.ctrlKey && !event.altKey && !event.metaKey 
            && filesState.data.sortedEntries?.length
        ) {
            event.preventDefault()
            
            const direction = event.key === 'ArrowUp' || event.key === 'ArrowLeft'
                ? "previous"
                : "next"
            
            if (filesState.data.fileMeta) {
                selectSiblingFile(direction, true, true)
            } else if (event.key === 'ArrowUp' || event.key === 'ArrowDown') {
                selectEntryVertically(direction)
            } else {
                selectSiblingFile(direction)
            }
        }
    }

    /**
     * onClick for file entry
     */
    function entryOnClick(e: MouseEvent, entry: FileMetadata) {
        if (e.shiftKey) {
            if (filesState.selectedEntries.hasSelected) {
                e.preventDefault()
                return handleEntrySelection(e, entry.path)
            } else {
                return
            }
        }

        if (e.ctrlKey || e.metaKey) return

        if (filesState.selectedEntries.singlePath !== entry.path && !appState.settings.clickToOpenFile) {
            e.preventDefault()
            filesState.selectedEntries.setSelected(entry.path)
            // Scroll selected entry into view
            scrollSelectedEntryIntoView()
        } else {
            e.preventDefault()
            if (entry.isSymlink && !appState.followSymlinks) return
            filesState.selectedEntries.setSelected(entry.path)
            openEntry(entry.path)
        }
    }

    function handleEntrySelection(event: MouseEvent, path: string) {
        while (event.shiftKey) {
            const lastSelectedPath = filesState.selectedEntries.currentList[filesState.selectedEntries.currentList.length - 1]
            if (!lastSelectedPath) break
            const entries = (filesState.isSearchOpen ? filesState.search.sortedEntries : filesState.data.sortedEntries)?.map(v => v.path)
            if (!entries) break

            const anchorIndex = entries.findIndex(v => v === lastSelectedPath)
            const newIndex = entries.findIndex(v => v === path)

            const selections = entries.slice(Math.min(anchorIndex, newIndex), Math.max(anchorIndex, newIndex) + 1).map(v => v)

            // Unselect all if already selected
            if (includesList(filesState.selectedEntries.currentList, selections)) {
                filesState.selectedEntries.unselectAll(selections)
                filesState.selectedEntries.addSelected(lastSelectedPath)
                return
            }

            for (const entry of selections) {
                filesState.selectedEntries.addSelected(entry)
            }

            filesState.selectedEntries.reselect(lastSelectedPath)
            return
        }

        const isSelected = filesState.selectedEntries.currentList.includes(path)
        if (isSelected) {
            filesState.selectedEntries.unselect(path)
        } else {
            if (filesState.data.folderMeta) {
                filesState.selectedEntries.unselect(filesState.data.folderMeta.path)
            }
            filesState.selectedEntries.addSelected(path)
        }
    }

    function option_details(entry: FileMetadata) {
        filesState.selectedEntries.setSelected(entry.path)
        filesState.ui.detailsOpen = true
        closeFileContextMenu()
    }

    function option_delete(entry: FileMetadata) {
        // Show confirmation dialog and handle the result
        confirmDialogState.show({
            title: "Delete File",
            message: `Are you sure you want to delete "${entry.filename!}"? ${deleteWarning()}`,
            confirmText: "Delete",
            cancelText: "Cancel"
        })?.then((confirmed: boolean) => {
            if (confirmed) {
                deleteFiles([entry])
            }
        })
        
        closeFileContextMenu()
    }

    async function option_move(entry: FileMetadata) {
        if (filesState.isSearchOpen) return

        closeFileContextMenu()

        const newPath = await folderSelectorState.show!({
            title: "Choose the new file location:",
            initialSelection: parentPath(entry.path) ?? `/`,
            defaultFilename: entry.filename,
            resultType: "destination"
        })
        if (!newPath) return

        moveFile(entry.path, newPath)
    }

    async function option_copy(entry: FileMetadata) {
        closeFileContextMenu()

        const newPath = await folderSelectorState.show!({
            title: "Choose location for the copied file:",
            initialSelection: parentPath(entry.path) ?? `/`,
            defaultFilename: entry.filename,
            resultType: "destination"
        })
        if (!newPath) return

        copyFile(entry.path, newPath)
    }

    async function option_save(entry: FileMetadata, action: "save" | "unsave") {
        const isSave = action === "save"

        const path = isSave ? `create` : `remove`
        const response = await safeFetch(`/api/v1/saved-file/${path}`, {
            body: formData({ path: entry.path })
        })
        if (response.failed) {
            handleException(`Failed to ${action} file.`, `Failed to ${action} file.`, response.exception)
            return
        }

        const json = response.json()
        if (response.code.failed) {
            handleErr({
                description: `Failed to ${action} file`,
                notification: json.message || `Failed to ${action} file.`,
                isServerDown: response.code.serverDown
            })
            return
        }

        if (filesState.isSearchOpen && filesState.search.entries) {
            const listEntry = filesState.search.entries.find(v => v.path === entry.path)
            if (listEntry) listEntry.isSaved = isSave
        }
        
        if (filesState.data.entries) {
            const listEntry = filesState.data.entries.find(v => v.path === entry.path)

            if (!isSave && filesState.meta.type === "saved" && listEntry) {
                const index = filesState.data.entries.indexOf(listEntry)

                if (index !== -1) {
                    filesState.data.entries.splice(index, 1)
                }
            } else {
                if (listEntry) listEntry.isSaved = isSave
            }
        }
        
        closeFileContextMenu()
    }

    async function option_rename(entry: FileMetadata) {
        filesState.ui.fileContextMenuPopoverOpen = false
        const newFilename = await inputDialogState.show({
            title: "Rename file", 
            message: "Enter the new filename:", 
            confirmText: "Rename", 
            cancelText: "Cancel",
            defaultValue: entry.filename || "",
        })
        if (!newFilename) return
        if (newFilename === entry.filename) return
        const invalidReason = Validator.filename(newFilename)
        if (invalidReason) {
            toast.error(invalidReason)
            return
        }

        const parent = parentPath(entry.path) ?? `/`
        const newPath = childPath(parent, newFilename)
        await moveFile(entry.path, newPath)
    }

    function closeFileContextMenu() {
        filesState.ui.fileContextMenuPopoverOpen = false
    }

    /**
     * # Drag and dropping
    */
    let draggedPaths: string[] | null = null
    let dragImageElement = $state() as HTMLParagraphElement
    let dragging = $state(false)

    function event_dragOver(e: DragEvent, entry: FullFileMetadata) {
        const element = e.currentTarget as HTMLElement

        const isFolder = entry.fileType === "FOLDER" || entry.fileType === "FOLDER_LINK" && appState.followSymlinks
        const isDropArea = draggedPaths && !draggedPaths.includes(entry.path)

        if (isFolder && isDropArea) {
            e.preventDefault()        
            element.classList.add("dragover")
        }
    }

    function event_dragLeave(e: DragEvent, entry: FullFileMetadata) {
        const element = e.currentTarget as HTMLElement
        element.classList.remove("dragover")
    }

    function event_drop(e: DragEvent, entry: FullFileMetadata) {
        if (entry.fileType === "FOLDER_LINK" && !appState.followSymlinks || entry.fileType !== "FOLDER") return
        if (!entry.permissions?.includes("WRITE")) return
        if (draggedPaths == null || draggedPaths.length < 1) return

        if (draggedPaths.includes(entry.path)) return

        if (draggedPaths.length > 1) {
            moveMultipleFiles(entry.path, draggedPaths)
        } else {
            const movedPath = draggedPaths[0]
            const newPath = childPath(entry.path, filenameOf(movedPath))
            moveFile(movedPath, newPath)
        }
    }

    function event_dragStart(e: DragEvent, entry: FullFileMetadata) {
        if (filesState.isSearchOpen) return
        dragging = true
        const isEntrySelected = filesState.selectedEntries.list.includes(entry.path)
        if (!isEntrySelected) {
            draggedPaths = [entry.path]
        } else {
            draggedPaths = filesState.selectedEntries.list
        }
        
        if (e.dataTransfer && dragImageElement) {
            dragImageElement.style.display = "block"
            dragImageElement.textContent = `Move ${draggedPaths!.length} file${draggedPaths!.length > 1 ? 's':''}`
            e.dataTransfer!.setDragImage(dragImageElement, 0, 0)

            setTimeout(() => {
                dragImageElement.style.display = "none"
            })
        }
    }

    function event_dragEnd(e: DragEvent, entry: FullFileMetadata) {
        draggedPaths = null
        dragging = false
    }

</script>


<!-- File browser -->
{#if filesState.data.sortedEntries && filesState.data.sortedEntries.length > 0}
    <div
        data-file-list="folder"
        class="
            {filesState.isSearchOpen ? 'max-h-full overflow-y-hidden opacity-0' : ''}
        "
    >
        <FileList
            sortedEntries={filesState.data.sortedEntries}
            visibilityManager={filesState.ui.visibilityManager}
            {event_dragStart}
            {event_dragOver}
            {event_dragLeave}
            {event_drop}
            {event_dragEnd}
            {entryOnClick}
            onClickSelectCheckbox={handleEntrySelection}
            {option_rename}
            {option_move}
            {option_copy}
            {option_delete}
            {option_details}
            {option_save}
            closeFileContextMenuPopover={closeFileContextMenu}
        ></FileList>
    </div>
{:else if filesState.data.sortedEntries && filesState.data.sortedEntries.length === 0}
    {#if filesState.meta.type === "allShared"}
        <div class="center">
            <p>No files have been shared.</p>
        </div>
    {:else if filesState.meta.type === "accessible"}
        <div class="center">
            <p>You don't have access to any files.</p>
        </div>
    {:else if filesState.meta.type === "saved"}
        <div class="center">
            <p>No files have been saved.</p>
        </div>
    {:else}
        <div class="center">
            <p>This folder is empty.</p>
        </div>
    {/if}
{:else}
    <div class="center">
        <p>No folder is open.</p>
    </div>
{/if}


<!-- Search results -->
{#if filesState.search.sortedEntries}
    {#if filesState.search.sortedEntries.length > 0 || filesState.search.isLoading}
        <div
            data-file-list="search"
            class="
                w-full h-fit absolute top-0 left-0
                {filesState.path !== filesState.search.searchPath ? 'max-h-full overflow-y-hidden opacity-0' : ''}
            "
        >
            <FileList
                sortedEntries={filesState.search.sortedEntries}
                visibilityManager={filesState.ui.searchVisibilityManager}
                {event_dragStart}
                {event_dragOver}
                {event_dragLeave}
                {event_drop}
                {event_dragEnd}
                {entryOnClick}
                onClickSelectCheckbox={handleEntrySelection}
                {option_rename}
                {option_move}
                {option_copy}
                {option_delete}
                {option_details}
                {option_save}
                closeFileContextMenuPopover={closeFileContextMenu}
            ></FileList>
        </div>
    {:else}
        <div class="center absolute top-0 left-0 z-10">
            <p>No files have been found.</p>
        </div>
    {/if}

    {#if filesState.search.isLoading}
        <div class="center fixed top-0 left-0 z-20 pointer-events-none">
            <Loader />
        </div>
    {/if}
{/if}


<TypeAheadChip></TypeAheadChip>


<!-- Transfer panels -->
{#if (uploadState.count > 0 && uploadState.panelOpen) || (downloadState.count > 0 && downloadState.panelOpen)}
    <div class="
        fixed z-overlay h-full w-full top-0 left-0 pb-4 pointer-events-none flex flex-col items-end justify-end gap-2
        pr-[1rem] pl-[1rem]
        {filesState.ui.detailsOpen ? "lg:pr-[calc(1rem+var(--spacing-details-sidebar))]" : ""}
    ">
        {#if downloadState.count > 0 && downloadState.panelOpen}
            <div class="w-[36rem] h-fit max-h-[50%] max-w-full pointer-events-auto">
                <DownloadPanel></DownloadPanel>
            </div>
        {/if}
        {#if uploadState.count > 0 && uploadState.panelOpen}
            <div class="w-[36rem] h-fit max-h-[50%] max-w-full pointer-events-auto">
                <UploadPanel></UploadPanel>
            </div>
        {/if}
    </div>
{/if}


<FolderTreeSelector></FolderTreeSelector>


<p bind:this={dragImageElement} class="fixed top-[100vh] right-[100vw] py-4 px-6 rounded-lg whitespace-nowrap bg-neutral-300 dark:bg-neutral-800" style="display: none">-</p>


<style lang="postcss">
    :global(.dragover) {
        @apply dark:bg-neutral-700;
    }
</style>