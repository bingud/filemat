<script lang="ts">
    import { beforeNavigate, goto } from "$app/navigation"
    import { dynamicInterval, explicitEffect, generateRandomNumber, isFile, isFolder, letterS, unixNow } from "$lib/code/util/codeUtil.svelte"
    import { isChildOf, isDirectChildOf, parentPath } from "$lib/code/util/path"
    import Loader from "$lib/component/Loader.svelte"
    import { onDestroy, onMount } from "svelte"
    import { breadcrumbState, createBreadcrumbState, destroyBreadcrumbState } from "./_code/breadcrumbState.svelte"
    import Breadcrumbs from './_elements/layout/Breadcrumbs.svelte';
    import DetailsSidebar from './_elements/layout/DetailsSidebar.svelte';
    import { createFilesState, destroyFilesState, filesState, type StateMetadata } from "$lib/code/stateObjects/filesState.svelte"
    import { fade, fly } from "svelte/transition"
    import { linear } from "svelte/easing"
    import { uiState } from "$lib/code/stateObjects/uiState.svelte"
    import NewFolderIcon from '$lib/component/icons/NewFolderIcon.svelte'
    import NewFileIcon from '$lib/component/icons/NewFileIcon.svelte'
    import TrashIcon from '$lib/component/icons/TrashIcon.svelte'
    import DownloadIcon from '$lib/component/icons/DownloadIcon.svelte'
    import MoveIcon from '$lib/component/icons/MoveIcon.svelte'
    import FileDropzone from './_elements/ui/FileDropzone.svelte'
    import { clientState } from '$lib/code/stateObjects/clientState.svelte'
    import FileBrowser from './_elements/FileBrowser/FileBrowser.svelte'
    import FileViewer from './_elements/layout/FileViewer.svelte'
    import { event_filesDropped, handleKeyDown, handleNewFile, loadPageData, recoverScrollPosition, reloadCurrentFolder, saveScrollPosition } from './_code/pageLogic'
    import { handleNewFolder, option_cancelFileEdit, option_deleteSelectedFiles, option_downloadSelectedFiles, option_moveSelectedFiles, saveEditedFile } from './_code/fileActions'
    import NewFileButton from './_elements/button/NewFileButton.svelte'
    import FileSortingButton from "./_elements/button/FileSortingButton.svelte"
    import FileViewTypeButton from "./_elements/button/FileViewTypeButton.svelte"
    import FileDetailsButton from "./_elements/button/FileDetailsButton.svelte"
    import { textFileViewerState } from "./_code/textFileViewerState.svelte"
    import SaveIcon from "$lib/component/icons/SaveIcon.svelte"
    import { auth } from "$lib/code/stateObjects/authState.svelte"
    import { sharedFilesPageState } from "../../shared-files/state.svelte";
    import { hasAnyPermission } from "$lib/code/module/permissions";
    import SharedFileScopeSwitchPopover from "./_elements/button/SharedFileScopeSwitchPopover.svelte";
    import MissingSharesButton from "./_elements/button/MissingSharesButton.svelte";
    import FileSearchButton from "./_elements/button/FileSearchButton.svelte";
    import ShareLogoutButton from "./_elements/button/ShareLogoutButton.svelte";
    import CloseIcon from "$lib/component/icons/CloseIcon.svelte";
    import { openEntry, scrollEntryIntoViewNow } from "./_code/fileBrowserUtil.svelte";
    import OpenFileAsCategoryButton from "./_elements/button/OpenFileAsCategoryButton.svelte";
    import { confirmDialogState } from "$lib/code/stateObjects/subState/utilStates.svelte";
    import ArrowLeftIcon from "$lib/component/icons/ArrowLeftIcon.svelte";
    import UndoIcon from "$lib/component/icons/UndoIcon.svelte";
    import { fullscreenPreviewSize } from "$lib/code/config/values";
    import { appState } from "$lib/code/stateObjects/appState.svelte";
    import UnselectIcon from "$lib/component/icons/UnselectIcon.svelte";

    let {
        meta,
    }: {
        meta: StateMetadata,
    } = $props()

    const stateMeta: StateMetadata = meta || {
        type: "files",
        fileEntriesUrlPath: "/api/v1/folder/file-and-folder-entries",
        pagePath: "/files",
        pageTitle: "Files",
        isArrayOnly: false,
    }

    const filesStateNonce = createFilesState(stateMeta)
    const breadcrumbStateNonce = createBreadcrumbState()

    const pageDataPollingConfig = { idleDelay: 60, delay: 30 }
    let pollingInterval: ReturnType<typeof dynamicInterval> | null = null
    
    let listHeight = $state(0)
    let snapEnabled = $derived(
        filesState.ui.fileViewType === `grid` && appState.settings.previewSize.grid === fullscreenPreviewSize && appState.settings.fullscreenScrollSnap
    )
    let rootFolderError_lacksPermission = $state(false)
    let rootFolderError_isNotExposed = $state(false)

    onMount(() => {
        window.addEventListener('keydown', handleKeyDown)

        // Automatically refresh folder entries
        pollingInterval = dynamicInterval(() => {
            reloadCurrentFolder()
        }, () => ((clientState.isIdle ? pageDataPollingConfig.idleDelay : pageDataPollingConfig.delay) * 1000))

        return () => {
            window.removeEventListener('keydown', handleKeyDown)
            pollingInterval?.cancel()
        }
    })

    $effect(() => {
        if (filesState.scroll.container) {
            filesState.ui.visibilityManager.setScrollContainer(filesState.scroll.container)
            filesState.ui.searchVisibilityManager.setScrollContainer(filesState.scroll.container)
        }
    })

    onDestroy(() => {
        destroyFilesState(filesStateNonce)
        destroyBreadcrumbState(breadcrumbStateNonce)
    })

    const title = $derived(filesState.segments[filesState.segments.length - 1] || (filesState.getIsShared() ? filesState.meta.shareTopLevelFilename : undefined) || stateMeta.pageTitle)
    $effect(() => {
        return appState.title.register(title)
    })

    let lastDataLoadDate: number = unixNow()

    // Load page data when path changes
    explicitEffect(() => [ 
        filesState.path,
    ], () => {
        const effectResult = () => { pollingInterval?.cancel() }

        const newPath = filesState.path
        if (!newPath) return effectResult

        const newMeta = filesState.isSearchOpen 
            ? filesState.search.entries?.find(m => m.path === newPath) || null
            : null
        
        // Opening a file hit from search (keep search UI)
        const isSearchedFile = filesState.isSearchOpen && newMeta && isFile(newMeta) && !filesState.data.fileMeta
        // Navigating to the folder that the search was run in
        const isSearchedParent = filesState.isSearchOpen && filesState.search.searchPath === newPath

        filesState.abort()
        filesState.typeAhead.reset()
        // Leave search only when leaving search context entirely
        if (!isSearchedFile && !isSearchedParent) filesState.search.clear()

        const folderMeta = filesState.data.folderMeta
        // New path is a direct child of the folder we already have loaded
        const pathIsChild = folderMeta ? isDirectChildOf(newPath, folderMeta.path) : false
        // New path is that same already-loaded folder
        const pathIsParentFolder = folderMeta ? folderMeta.path === newPath : false

        // Closing an open file back to its folder (the open file may have changed via prev/next)
        const returnedFromFilePath = pathIsParentFolder ? filesState.data.fileMeta?.path ?? null : null

        // Child navigations start scrolled to top
        if (pathIsChild) {
            delete filesState.scroll.pathPositions[newPath]
        }

        // How much cached state to drop for this navigation
        if (!isSearchedFile) {
            if (pathIsParentFolder || isSearchedParent) {
                // Back to folder: drop open-file content, keep folder entries
                filesState.clearOpenState()
            } else if (pathIsChild && filesState.data.fileMeta != null) {
                // Sibling/other child file: drop file bytes only, keep folder list
                filesState.clearFileData()
            } else if (pathIsChild && filesState.data.fileMeta == null) {
                // Sub-folder
                const child = filesState.data.entryMap.get(newPath)
                if (child && isFolder(child)) {
                    filesState.ui.visibilityManager.clearUnusedPreviews()
                }
            } else if (!pathIsChild && !pathIsParentFolder) {
                // Unrelated path: full reset
                filesState.clearAllState()
            }
        }

        const shareToken = filesState.getIsShared() ? filesState.meta.shareToken : undefined

        // Skip fetch when returning to the already-loaded folder (reuse entries)
        if (pathIsParentFolder === false && !isSearchedParent) {
            const bodyParams = stateMeta.type === "allShared" ? { getAll: `${sharedFilesPageState.showAll}` } : undefined

            const dataStatusPromise = newPath === "/" && (stateMeta.isArrayOnly) 
                ? loadPageData(newPath, { urlPath: stateMeta.fileEntriesUrlPath, fileDataType: "array",  shareToken: shareToken,            bodyParams })
                : loadPageData(newPath, { urlPath: stateMeta.fileEntriesUrlPath, fileDataType: "object", loadParentFolder: !isSearchedFile, shareToken: shareToken })
            
            dataStatusPromise.then((status) => {
                if (status === "no-permission") {
                    rootFolderError_lacksPermission = true
                } else if (status === "not-exposed") {
                    rootFolderError_isNotExposed = true
                }

                if (pathIsChild && !filesState.data.fileMeta) {
                    // Opened a child folder: don't keep that folder path as a selected entry
                    filesState.selectedEntries.unselect(newPath, true)
                    // Still remember it under the parent for restore when navigating back up
                    filesState.selectedEntries.saveSelectedState(newPath, true)
                } else if (filesState.data.fileMeta) {
                    // Opened a file: keep it selected in the list (+ tree via setSelected)
                    filesState.selectedEntries.setSelected(filesState.data.fileMeta.path)
                } else if (filesState.data.folderMeta) {
                    // Opened a folder: remember it under its parent for restore-on-up
                    filesState.selectedEntries.saveSelectedState(filesState.data.folderMeta.path, true)
                }
                // An open file has no scroll position of its own: the folder list under the viewer keeps its place,
                // so closing the file returns to where the list was
                if (!filesState.data.fileMeta) recoverScrollPosition()
            })

            // Only poll folder listings, not while jumping between child files
            if (!pathIsChild) pollingInterval?.reset()
        } else {
            queueMicrotask(() => {
                // Go straight to the last viewed file (prev/next scrolls the list under the viewer),
                // restoring the old position first would show a jump. Fall back to it if the file isn't listed.
                if (!returnedFromFilePath || !scrollEntryIntoViewNow(returnedFromFilePath, `instant`)) {
                    recoverScrollPosition()
                }
            })
        }

        return effectResult
    })

    // Search results are laid over the hidden folder list in the same scroll area
    let wasSearchOpen = false
    explicitEffect(() => [
        filesState.isSearchOpen
    ], () => {
        const container = filesState.scroll.container
        if (filesState.isSearchOpen) {
            // Start at the top of the results instead of wherever the folder was scrolled to
            container?.scrollTo({ top: 0 })
        } else if (wasSearchOpen) {
            const preSearch = filesState.scroll.preSearch
            if (preSearch && preSearch.path === filesState.path) {
                container?.scrollTo({ top: preSearch.top })
            } else if (preSearch) {
                // Left the searched folder; navigation saved the search's scroll (0) over the original position
                filesState.scroll.pathPositions[preSearch.path] = preSearch.top
            }
            filesState.scroll.preSearch = null
        }
        wasSearchOpen = filesState.isSearchOpen
    })

    // Run when user stops being idle
    explicitEffect(() => [
        clientState.isIdle 
    ], () => {
        if (clientState.isIdle === false) {
            const now = unixNow()
            const elapsed = now - (lastDataLoadDate ?? 0)

            // Fetch page data if last fetch was too long ago
            if (elapsed > pageDataPollingConfig.delay) {
                pollingInterval?.reset()
                reloadCurrentFolder()
            }
        }
    })

    // Drop selection when it doesn't belong to the current directory scope
    explicitEffect(() => [ 
        filesState.selectedEntries.singlePath,
        filesState.path,
        filesState.data.fileMeta
    ], () => {
        const selected = filesState.selectedEntries.singlePath
        const current = filesState.path || "/"
        // File view: scope is the parent folder (so siblings stay valid)
        const directory = filesState.data.fileMeta
            ? (parentPath(current) ?? `/`)
            : current

        // Selection is outside this directory (and isn't the directory itself)
        if (selected && !isChildOf(selected, directory) && selected !== directory) {
            filesState.selectedEntries.reset()
        }
    })

    beforeNavigate((nav) => {
        if (filesState.metaLoading) {
            nav.cancel()
            return
        }

        if (textFileViewerState.isFileSavable) {
            confirmDialogState.show({
                title: "Unsaved changes",
                message: "This file has unsaved changes. Are you sure you want to exit?",
                cancelText: "Cancel",
                confirmText: "Yes"
            })?.then((r) => {
                if (!r) return

                if (r === true) {
                    textFileViewerState.isFileSavable = false
                    
                    const destination = nav.to?.url.href
                    if (destination) {
                        goto(destination)
                    }
                }
            })

            nav.cancel()
            return
        }

        saveScrollPosition()
    })

    async function cancelSearch() {
        const searched = filesState.search.searchPath
        if (searched && filesState.path !== searched) {
            // Wait for navigation so the pre-search scroll position can be restored
            await openEntry(searched)
        }

        filesState.search.clear()
    }
    function closeSearchedFile() {
        if (!filesState.search.searchPath) return
        openEntry(filesState.search.searchPath)
    }

    function onScroll(e: any) {
        filesState.ui.fileContextMenuPopoverOpen = false
    }
</script>


<!-- 5.5, lg 6.5 -->
<div class="page">
    <div class="w-full flex h-full min-h-0">
        <div class="w-full {filesState.ui.detailsOpen ? 'w-[calc(100%-20rem)]' : 'w-full'} lg:w-full min-w-0 flex flex-col h-full">
            <!-- Header -->
            <div class="w-full shrink-0 lg:mt-2   overflow-y-auto custom-scrollbar lg:gutter-stable-both">
                <div class="
                    w-full flex flex-col items-center justify-between gap-2 overflow-hidden bg-surface rounded-b-lg lg:rounded-lg
                    {auth.authenticated ? 'pb-2' : 'py-2'}
                    lg:py-2 px-2
                ">
                    <!-- Top row -->
                    <div bind:offsetWidth={breadcrumbState.containerWidth} class="w-full flex items-center">
                        <Breadcrumbs></Breadcrumbs>                    
                    </div>

                    <!-- Lower row -->
                    <!-- A size container: its buttons can't widen the page. Labels give way to icons when it is narrow (lg:@max-lg), and if the buttons still don't fit, it scrolls. -->
                    <div class="@container w-full h-[2.5rem] flex items-center justify-between gap-2 overflow-x-auto overflow-y-hidden scrollbar-none">
                        <!-- Left buttons -->
                        <div class="h-full flex items-center gap-2 shrink-0">
                            {#if filesState.isSearchOpen && filesState.search.searchPath !== filesState.path}
                                <button on:click={closeSearchedFile} title="Back to search" class="file-action-button"><ArrowLeftIcon /></button>
                            {/if}
                            {#if filesState.isSearchOpen}
                                <button on:click={cancelSearch} title="Close search" class="file-action-button"><CloseIcon /></button>
                            {/if}

                            {#if filesState.isShared || filesState.selectedEntries.hasSelected}
                                <button on:click={option_downloadSelectedFiles} title="Download selected" class="file-action-button"><DownloadIcon /></button>
                            {/if}
                            <!-- Parent folder options -->
                            {#if filesState.data.folderMeta && filesState.isFileListOpen &&
                                    (filesState.selectedEntries.hasSelected === false || filesState.selectedEntries.isCurrentPathSelected)
                            }
                                {#if filesState.meta.type !== "shared" && !filesState.isSearchOpen}
                                    <button on:click={handleNewFolder} title="Create a new folder inside this folder" class="file-action-button"><NewFolderIcon /></button>
                                    <button on:click={handleNewFile} title="Create a new blank file inside this folder" class="file-action-button"><NewFileIcon /></button>
                                {/if}
                            <!-- Selected child file options -->
                            {:else if filesState.selectedEntries.hasSelected}
                                {#if filesState.meta.type === "files"} 
                                    <button on:click={option_deleteSelectedFiles} title="Delete the selected files" class="file-action-button"><TrashIcon /></button>
                                {/if}
                                {#if filesState.data.fileMeta == null && filesState.meta.type === "files" && !filesState.isSearchOpen}
                                    <button on:click={option_moveSelectedFiles} title="Move the selected file{letterS(filesState.selectedEntries.count)}" class="file-action-button"><MoveIcon /></button>
                                {/if}
                                {#if filesState.isFileListOpen}
                                    <button on:click={() => { filesState.selectedEntries.setSelected([]) }} title="Unselect files" class="file-action-button"><UnselectIcon /></button>
                                {/if}
                            {/if}
                        </div>

                        <!-- Right buttons -->
                        <div class="h-full flex items-center gap-2 shrink-0">
                            {#if filesState.meta.type === "allShared"}
                                <MissingSharesButton></MissingSharesButton>
                            {/if}
                            {#if filesState.meta.type === "allShared" && hasAnyPermission(["MANAGE_ALL_FILE_SHARES"])}
                                <SharedFileScopeSwitchPopover></SharedFileScopeSwitchPopover>
                            {/if}

                            {#if filesState.isFileListOpen}
                                <FileSortingButton></FileSortingButton>
                            
                                <FileViewTypeButton></FileViewTypeButton>
                            {/if}

                            {#if uiState.isDesktop && filesState.isFileListOpen && auth.authenticated && !filesState.isSearchOpen && filesState.data.folderMeta?.permissions?.includes("WRITE")}
                                <NewFileButton />
                            {/if}

                            {#if (uiState.isDesktop || filesState.isShared) && (filesState.currentFile.isSearchable || (filesState.isFileListOpen && !filesState.isSearchOpen && (filesState.meta.type === "files" || filesState.isShared)))}
                                <FileSearchButton />
                            {/if}
                            

                            {#if textFileViewerState.isFileSavable}
                                <button on:click={option_cancelFileEdit} title="Cancel file editing" class="file-action-button"><UndoIcon /></button>
                            
                                <button on:click={() => { saveEditedFile() }} title="Save the file" class="h-full flex items-center justify-center gap-2 bg-surface-content-button rounded-md px-4">
                                    <div class="h-[1.2rem]">
                                        <SaveIcon />
                                    </div>
                                    <p class="lg:@max-lg:hidden">Save</p>
                                </button>
                            {/if}

                            {#if filesState.currentFile.displayedFileCategory}
                                <OpenFileAsCategoryButton location="bar" />
                            {/if}

                            {#if filesState.meta.type === `shared` && filesState.meta.onLogout}
                                <ShareLogoutButton />
                            {/if}

                            {#if uiState.isDesktop || filesState.isShared}
                                <FileDetailsButton></FileDetailsButton>
                            {/if}
                        </div>
                    </div>
                </div>
            </div>

            <!-- Files -->
            <div class="h-[calc(100%-6.5rem)] lg:h-[calc(100%-7.5rem)] w-full my-2 relative">
                {#if filesState.data.entries != null && (filesState.data.folderMeta || stateMeta.isArrayOnly)}
                    <div 
                        bind:this={filesState.scroll.container} 
                        on:scroll|passive|self={onScroll}
                        bind:clientHeight={listHeight}
                        style:--list-height="{listHeight}px"
                        style:scroll-snap-type={snapEnabled ? `y mandatory` : undefined}
                        class="h-full overflow-y-auto overflow-x-hidden custom-scrollbar lg:gutter-stable-both relative
                            {filesState.data.fileMeta || filesState.metaLoading ? '' : ''}
                        ">
                        <FileBrowser />
                    </div>
                {/if}

                {#key filesState.data.fileMeta}
                    {#if filesState.data.fileMeta}
                        <div class="h-full absolute top-0 left-0 center">
                            <FileViewer />
                        </div>
                    {/if}
                {/key}
                
                {#if filesState.metaLoading}
                    <div class="absolute w-full h-full top-0 left-0 flex items-center justify-center">
                        <Loader></Loader>
                    </div>
                {:else if !filesState.data.currentMeta && !stateMeta.isArrayOnly}
                    {#if rootFolderError_lacksPermission}
                        <div class="flex flex-col items-center justify-center size-full gap-4">
                            <p class="text-xl">Missing permission to view the root folder</p>
                            <p class="text-sm">
                                Open the
                                <a href="/accessible-files" class="text-blue-300 hover:underline">Accessible to me</a>
                                tab to view files you have access to.
                            </p>
                        </div>  
                    {:else if rootFolderError_isNotExposed}
                        <div class="flex flex-col items-center justify-center size-full gap-4">
                            <p class="text-xl">The root folder has not been exposed.</p>
                        </div>
                    {:else}
                        <div class="center">
                            <p class="text-xl">Could not open this file</p>
                        </div>
                    {/if}
                {/if}
            </div>
        </div>


        <div class="contents">
            <!-- File info sidebar -->
            {#if filesState.ui.detailsOpen}
                <div on:click={filesState.unselect} class="fixed z-sidebar top-0 left-0 w-full h-full overflow-hidden flex justify-end pointer-events-none lg:contents min-h-0">
                    <div transition:fly={{ duration: 150, x: 400, opacity: 1 }} class="flex flex-col h-full max-w-full w-details-sidebar shrink-0 pointer-events-auto min-h-0">
                        <DetailsSidebar />
                    </div>
                </div>
            {/if}

            <!-- Close sidebar background button -->
            {#if !uiState.isDesktop && filesState.ui.detailsOpen}
                <button aria-label="Close details sidebar" on:click={() => { filesState.ui.detailsOpen = false }} transition:fade={{ duration: 150, easing: linear }} class="absolute z-sidebar-bg top-0 left-0 size-full bg-black/40 !cursor-default pointer-events-auto"></button>
            {/if}
        </div>
    </div>
</div>

{#if filesState.isFolderOpen}
    <FileDropzone on:filesDropped={event_filesDropped}></FileDropzone>
{/if}

<style lang="postcss">
    :global(.file-action-button) {
        @apply h-full w-[2.5rem] shrink-0 flex items-center justify-center rounded-lg p-2 bg-surface-content-button select-none;
    }
</style>