import { page } from "$app/state"
import type { FullFileMetadata } from "$lib/code/auth/types"
import { uiState } from "$lib/code/stateObjects/uiState.svelte"
import { generateRandomNumber, isFolder, keysOf, removeString, sortFileMetadata } from "$lib/code/util/codeUtil.svelte"
import { isDriveList, normalizePath, pathSegments, filenameOf } from "$lib/code/util/path"
import { SvelteSet } from "svelte/reactivity"
import { devicePixelRatio as windowDevicePixelRatio, innerHeight as windowInnerHeight, innerWidth as windowInnerWidth } from "svelte/reactivity/window"
import { VisibilityManager } from "../../../routes/(app)/(files)/files/[...path]/_code/fileBrowserUtil.svelte"
import { SingleChildBooleanTree } from "../../../routes/(app)/(files)/files/[...path]/_code/fileUtilities"
import { getFileCategoryFromFilename, type FileCategory } from "../data/files"
import { fileSortingDirections, fileSortingModes, type FileSortingMode, type SortingDirection } from "../types/fileTypes"
import { getContentUrl } from "../util/stateUtils"
import { appState } from "./appState.svelte"
import { auth } from "./authState.svelte"
import { config, pickFullscreenPixelSize } from "../config/values"
import { loadFilePreferenceSettings, setPreferenceSetting } from "../module/settings"
import { textFileViewerState } from "../../../routes/(app)/(files)/files/[...path]/_code/textFileViewerState.svelte"

type StateMetadataProps = { fileEntriesUrlPath: string, pagePath: string, pageTitle: string, isArrayOnly: boolean }
export type StateMetadata = { type: "files",                                                                            } & StateMetadataProps
                          | { type: "shared",      shareId: string, shareToken: string, shareTopLevelFilename: string, onLogout?: () => void } & StateMetadataProps
                          | { type: "accessible",                                                                       } & StateMetadataProps
                          | { type: "allShared",                                                                        } & StateMetadataProps
                          | { type: "saved",                                                                            } & StateMetadataProps


class FilesState {
    meta: StateMetadata = $state(undefined!)
    getShareToken(): string | undefined { return this.getIsShared() ? this.meta.shareToken : undefined }

    /**
     * The current file path opened
     */
    path: string = $derived.by(() => {
        if (appState.currentPath.files || appState.currentPath.sharedFiles) {
            let path = page.params.path
            if (!path) return "/"
            // `/files/C:/Users` opens `C:/Users`
            return normalizePath(path)
        } else {
            return "/"
        }
    })

    /**
     * File path segments of the current path
     */
    segments = $derived(pathSegments(this.path))
    
    /**
     * Loading indicators
     */
    metaLoading = $state(false)
    contentLoading = $state(false)

    isFolderOpen = $derived.by(() => { return isFolder(this.data.currentMeta) })
    isFileListOpen = $derived.by(() => {
        const currentMeta = this.data.currentMeta
        const hasEntries = !!this.data.entries
        
        if (this.isFolderOpen || currentMeta == null && hasEntries) return true
        return false
    })
    isSearchOpen = $derived.by(() => {
        return !!filesState.search.sortedEntries
    })
    isShared = $derived(this.meta?.type === "shared")
    // Share paths have no drive, so a share's top folder is never the drive list
    isDriveListOpen = $derived(this.meta?.type === "files" && isDriveList(this.path))
    getIsShared = (): this is { meta: { type: "shared"; shareToken: string } } => this.isShared

    /**
     * File data
     */
    data = new FileDataStateClass()
    ui = new FileUiStateClasss()
    search = new FileSearchStateClass()
    currentFile = new FileStateClass()
    /** Entries of the list on screen: search results while search is open, otherwise the folder */
    activeSortedEntries = $derived(this.isSearchOpen ? this.search.sortedEntries : this.data.sortedEntries)

    abortController = new AbortController()
    abort() {
        try {
            this.abortController.abort()
        } catch (e) {}
        this.abortController = new AbortController()
    }

    /**
     * Scrolling state
     */
    scroll = $state({
        container: null as HTMLElement | null,
        pathPositions: {} as Record<string, number>,
        /** Folder scroll position from before a search started, restored when it closes */
        preSearch: null as { path: string, top: number } | null,
    })

    /**
     * Selected entry state
     */
    selectedEntries = new SelectedEntryStateClass()
    typeAhead = new TypeAheadStateClass()
    lastFilePathLoaded = $state(null) as string | null

    /**
     * File sorting
     */
    sortingMode: FileSortingMode = $state("modified")
    sortingDirection: SortingDirection = $state("desc")
    mixFilesAndFolders = $state(false)
    setFileSortingMode(mode: FileSortingMode) {
        this.sortingMode = mode
        localStorage.setItem("fm-sorting-mode", mode)
    }
    setFileSortingDirection(dir: SortingDirection) {
        this.sortingDirection = dir
        localStorage.setItem("fm-sorting-direction", dir)
    }
    setMixFilesAndFolders(mode: boolean) {
        this.mixFilesAndFolders = mode
        localStorage.setItem("fm-mix-files-and-folders", mode.toString())
    }

    constructor() {
        // Load file sorting options
        const mode = localStorage.getItem("fm-sorting-mode")
        const direction = localStorage.getItem("fm-sorting-direction")
        const mix = localStorage.getItem("fm-mix-files-and-folders")

        if (mode && keysOf(fileSortingModes).includes(mode as any)) this.sortingMode = mode as FileSortingMode
        if (direction && fileSortingDirections.includes(direction as any)) this.sortingDirection = direction as SortingDirection
        if (mix) this.mixFilesAndFolders = (mix === "true")
    }
    
    /**
     * Clear state on file navigation
     */
    clearAllState() {
        this.data.clear()
        this.ui.destroy()
        this.search.clear()
    }

    clearOpenState() {
        this.data.clearOpenContent()
        this.ui.clear()
    }
    clearFileData() {
        this.data.clearFileData()
    }

    unselect() {
        if (this.selectedEntries) this.selectedEntries.reset()
    }
}


/**
 * # Classes
 */
class SelectedEntryStateClass {
    selectedPositions = new SingleChildBooleanTree()

    list: string[] = $state([])
    searchList: string[] = $state([])

    set: SvelteSet<string> = new SvelteSet()
    searchSet: SvelteSet<string> = new SvelteSet()

    currentList = $derived(filesState.isSearchOpen ? this.searchList : this.list)
    currentSet = $derived(filesState.isSearchOpen ? this.searchSet : this.set)

    metaList: FullFileMetadata[] = $derived.by(() => {
        return this.list.map((path) => {
            const meta = path === filesState.path 
                    ? filesState.data.currentMeta || null
                    : filesState.data.entryMap.get(path) || null

            return meta
        }).filter(v => !!v)
    })
    metadataMap: { [key: string]: FullFileMetadata } = $derived.by(() => {
        let map: {[key: string]: FullFileMetadata} = {}

        for (const item of this.metaList) {
            map[item.path] = item as any
        }

        return map
    })

    searchMetaList: FullFileMetadata[] = $derived.by(() => {
        return this.searchList.map((path) => {
            const meta = path === filesState.path 
                    ? filesState.data.currentMeta || null
                    : filesState.data.entryMap.get(path) || null

            return meta
        }).filter(v => !!v)
    })
    activeMetaList = $derived(filesState.isSearchOpen ? this.searchMetaList : this.metaList)

    singlePath = $derived.by(() => {
        if (filesState.isSearchOpen) {
            if (this.searchList.length === 1) {
                return this.searchList[0]
            }
            return null
        }
        return this.list[0] || null
    })
    singleMeta = $derived.by(() => {
        // Only return if one entry is selected
        const metaList = this.activeMetaList
        if (metaList.length === 0) {
            return filesState.data.folderMeta
        }

        if (metaList.length > 1) return null

        const value = metaList[0]
        return value
    })
    /** Nothing selected, or the open folder itself (its breadcrumb's Details) */
    isCurrentFolderSelected = $derived(
        filesState.data.folderMeta != null && (
            this.activeMetaList.length === 0
            || (this.activeMetaList.length === 1 && this.activeMetaList[0].path === filesState.data.folderMeta.path)
        )
    )

    hasMultiple = $derived(filesState.isSearchOpen ? (this.searchList.length > 1) : (this.list.length > 1))
    hasSelected = $derived(filesState.isSearchOpen ? (this.searchList.length > 0) : (this.list.length > 0))
    isCurrentPathSelected = $derived(filesState.path === this.singlePath)
    count = $derived(filesState.isSearchOpen ? this.searchList.length : this.list.length)

    setSelected(path: string | string[], preventSave = false) {
        const paths = Array.isArray(path) ? path : [path]

        if (filesState.isSearchOpen) {
            this.searchList = paths
            this.searchSet.clear()
            paths.forEach(p => this.searchSet.add(p))
        } else {
            if (paths.length === 0 && !preventSave) {
                const folderPath = filesState.data.folderMeta?.path ?? filesState.path
                this.selectedPositions.clearPersistedChildSelection(folderPath)
            }
            this.list = paths
            this.set.clear()
            paths.forEach(p => this.set.add(p))
            if (!preventSave) {
                paths.forEach(p => this.selectedPositions.set(p, true))
            }
        }
    }
    addSelected(path: string) {
        if (filesState.isSearchOpen) {
            this.searchSet.add(path)
            
            if (this.searchList.includes(path)) return
            this.searchList.push(path)
        } else {
            this.set.add(path)

            if (this.list.includes(path)) return
            this.list.push(path)
        }
    }
    unselect(path: string, preventSave = false) {
        if (filesState.isSearchOpen) {
            removeString(this.searchList, path)
            this.searchSet.delete(path)
        } else {
            removeString(this.list, path)
            this.set.delete(path)
        }
        if (!preventSave) {
            this.selectedPositions.set(path, false)
        }
    }
    unselectAll(paths: string[] | undefined = undefined) {
        if (paths) {
            paths.forEach(deletedPath => {
                this.unselect(deletedPath)
            })
        } else {
            this.setSelected([])
        }
    }
    reselect(path: string) {
        this.unselect(path, true)
        this.addSelected(path)
    }

    /**
     * Sets whether path is selected. Only saves into selection tree, does not select entry.
     */
    saveSelectedState(path: string, selected: boolean) {
        this.selectedPositions.set(path, selected)
    }

    reset() {
        this.list = []
        this.searchList = []
        this.set.clear()
        this.searchSet.clear()
    }
}

/**
 * Type-ahead selection: typed filename prefix and the entries it matches
 */
class TypeAheadStateClass {
    query = $state(``)
    active = $derived(this.query.length > 0)

    /**
     * Paths of entries in the active list whose filename contains the query, in display order
     */
    matchPaths: string[] = $derived.by(() => {
        if (!this.query) return []
        const entries = filesState.activeSortedEntries
        if (!entries) return []

        const query = this.query.toLowerCase()
        return entries
            .filter(entry => (entry.filename ?? ``).toLowerCase().includes(query))
            .map(entry => entry.path)
    })
    matchSet = $derived(new Set(this.matchPaths))
    /**
     * Index of the selected entry within matchPaths, -1 if the selection is not a match
     */
    matchIndex = $derived(this.matchPaths.indexOf(filesState.selectedEntries.singlePath ?? ``))

    reset() {
        this.query = ``
    }
}

class FileUiStateClasss {
    /**
     * Is details opened
     */
    detailsOpen = $state(uiState.isDesktop)

    /**
     * Is popover for file creation / upload open
     */
    newFilePopoverOpen = $state(false)

    /**
     * Is a file context menu popover open
     */
    fileContextMenuPopoverOpen = $state(false)
    
    /**
     * File view type
     */
    fileViewType = $state("rows")  as "rows" | "grid"

    /**
     * Is file sorting menu popover open
     */
    fileSortingMenuPopoverOpen = $state(false)

    visibilityManager = $state(new VisibilityManager())
    searchVisibilityManager = $state(new VisibilityManager())

    toggleSidebar() {
        this.detailsOpen = !this.detailsOpen
    }
    switchFileViewType(): typeof this.fileViewType {
        const newType = this.fileViewType === "rows" 
                ? "grid" 
                : "rows"

        this.fileViewType = newType
        setPreferenceSetting("file_view_type", newType)
        return newType
    }

    /**
     * Thumbnail size for the fullscreen preview size: a fullscreen tile is at most as large as the
     * window, so the window's longest edge in device pixels is all the detail it can show.
     */
    fullscreenPixelSize = $derived.by(() => {
        const longestEdge = Math.max(windowInnerWidth.current ?? 0, windowInnerHeight.current ?? 0)
        return pickFullscreenPixelSize(longestEdge * (windowDevicePixelRatio.current ?? 1))
    })

    previewSize = $derived.by(() => {
        const isRows = this.fileViewType === "rows"

        if (isRows) {
            const sizes = config.preview.row
            const size = appState.settings.previewSize.rows

            return sizes[size] || sizes[2]
        } else {
            const sizes = config.preview.grid
            const size = appState.settings.previewSize.grid
            const gridSize = sizes[size] || sizes[2]

            return gridSize.fullscreen ? { ...gridSize, pixelSize: this.fullscreenPixelSize } : gridSize
        }
    })

    fileNavZoneLastMousePosition = { y: 0, x: 0 }

    clear() {
        if (!uiState.isDesktop) this.detailsOpen = false
        this.fileContextMenuPopoverOpen = false
        this.newFilePopoverOpen = false
        this.fileSortingMenuPopoverOpen = false
        this.fileNavZoneLastMousePosition = { y: 0, x: 0 }
    }

    destroy() {
        this.clear()
        this.visibilityManager.destroy()
        this.searchVisibilityManager.destroy()
    }
}

class FileDataStateClass {
    // Metadata of currently open file
    fileMeta = $state(null) as FullFileMetadata | null
    // Metadata of currently open parent folder
    folderMeta = $state(null) as FullFileMetadata | null

    currentMeta = $derived.by(() => {
        return this.fileMeta || this.folderMeta
    })

    contentFilePath = $state(null) as string | null
    // Raw content of currently open file
    content = $state(null) as Blob | null
    // Decoded content of currently open file
    decodedContent = $state(null) as any | null
    // Download URL of currently open file
    contentUrl = $derived.by(() => {
        if (!this.fileMeta) return null
        return getContentUrl(this.fileMeta.path)
    })
    // All entries in the current directory
    entries = $state(null) as FullFileMetadata[] | null
    // Sorted entries in the current directory
    sortedEntries = $derived.by(() => {
        if (!filesState.data || !filesState.data.entries) return null
        if (filesState.meta.type === "allShared") return this.entries

        return sortFileMetadata(filesState.data.entries, filesState.sortingMode, filesState.sortingDirection, filesState.mixFilesAndFolders)
    })

    // Same object references as `entries`; contentMeta is stored on those objects.
    entryMap = $derived(new Map(this.entries?.map(e => [e.path, e]) || []))

    isFileSymlink = $derived.by(() => {
        if (!this.fileMeta) return false
        return this.fileMeta.fileType.includes("LINK") && !appState.followSymlinks
    })

    clear() {
        this.fileMeta = null
        this.folderMeta = null
        this.content = null
        this.decodedContent = null
        this.entries = null
        this.contentFilePath = null

        filesState.currentFile.clear()
        filesState.ui.visibilityManager.clearUnusedPreviews()
    }

    clearOpenContent() {
        this.fileMeta = null
        this.content = null
        this.decodedContent = null
        this.contentFilePath = null

        filesState.currentFile.clear()
    }

    clearFileData() {
        this.content = null
        this.decodedContent = null
        this.contentFilePath = null
    }
}

class FileSearchStateClass {
    text = $state(null) as string | null
    #_abortFunction: (() => any) | null = null

    entries = $state(null) as FullFileMetadata[] | null
    sortedEntries = $derived.by(() => {
        if (!this.entries) return null
        return sortFileMetadata(this.entries, filesState.sortingMode, filesState.sortingDirection, filesState.mixFilesAndFolders)
    })
    isLoading = $state(false)

    searchPath = $state(null) as string | null

    get abortFunction() {
        return this.#_abortFunction
    }
    set abortFunction(value: (() => any) | null) {
        if (this.#_abortFunction) this.#_abortFunction()
        this.#_abortFunction = value
    }

    clear() {
        if (this.#_abortFunction) this.#_abortFunction()
        this.#_abortFunction = null

        this.text = null
        this.entries = null
        this.searchPath = null
        filesState.selectedEntries.searchList = []
        filesState.selectedEntries.searchSet.clear()
        filesState.ui.searchVisibilityManager.clearUnusedPreviews()
    }
}

class FileStateClass { 
    originalFileCategory: FileCategory | null = $derived.by(() => {
        if (!filesState.data.fileMeta) return null
        if (filesState.data.isFileSymlink) return "text" as FileCategory

        if (filesState.getIsShared() && filesState.path === "/") {
            return getFileCategoryFromFilename(filesState.meta.shareTopLevelFilename)
        }

        const filename = filesState.data.fileMeta.filename || filenameOf(filesState.data.fileMeta.path)
        return getFileCategoryFromFilename(filename)
    })

    displayedFileCategory: FileCategory | null = $derived(this.originalFileCategory)

    isTextual = $derived(this.displayedFileCategory === "text" || this.displayedFileCategory === "md")

    isEditable = $derived(
        (this.isTextual)
        && !filesState.isShared
        && auth.authenticated 
        && (filesState.data.fileMeta && filesState.data.fileMeta.permissions!.includes("WRITE")) 
        && !filesState.data.isFileSymlink
    )

    isSearchable = $derived(
        filesState.data.fileMeta
        && this.isTextual 
        && textFileViewerState.textEditor != null
    )

    clear() {
        this.displayedFileCategory = null
    }
}


/**
 * # Util
 */


export let filesState: FilesState

/**
 * @returns class nonce
 */
export function createFilesState(meta: StateMetadata): number | null {
    const filesStateExisted = !!filesState

    destroyFilesState(appState.filesStateNonce)

    filesState = new FilesState()
    appState.filesStateNonce = generateRandomNumber()
    filesState.meta = meta

    loadFilePreferenceSettings()

    if (filesStateExisted) {
        console.log(`FilesState recreated`)
    } else {
        console.log(`FilesState created`)
    }

    return appState.actualFilesStanceNonce
}

export function destroyFilesState(nonce: number | null) {
    if (appState.actualFilesStanceNonce === nonce) {
        if (filesState) {
            try {
                filesState.clearAllState()
            } catch (e) {}
        }
        filesState = undefined!
        appState.filesStateNonce = null
        console.log(`FilesState destroyed`)
    }
}