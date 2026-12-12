<script lang="ts">
    import { browser } from "$app/environment"
    import type { FullFileMetadata } from "$lib/code/auth/types";
    import { type RowPreviewSize, type GridPreviewSize, config } from "$lib/code/config/values";
    import { appState } from "$lib/code/stateObjects/appState.svelte";
    import { filesState } from "$lib/code/stateObjects/filesState.svelte";
    import { debounceFunction, explicitEffect } from "$lib/code/util/codeUtil.svelte";
    import { onDestroy } from "svelte";
    import { changeSortingMode, type FileListProps } from "../../_code/fileBrowserUtil.svelte";
    import { loadVisibleContentMeta } from "../../_code/fileContentMetadata";
    import FileContextMenuPopover from "../ui/FileContextMenuPopover.svelte";
    import GridFileEntry from "./GridFileEntry.svelte";
    import RowFileEntry from "./RowFileEntry.svelte";

    let {
        sortedEntries,
        visibilityManager,
        event_dragStart,
        event_dragOver,
        event_dragLeave,
        event_drop,
        event_dragEnd,
        entryOnClick,
        onClickSelectCheckbox,
        option_rename,
        option_move,
        option_copy,
        option_delete,
        option_details,
        option_save,
        closeFileContextMenuPopover,
    }: FileListProps = $props()

    let entryMenuButton: HTMLElement | null = $state(null)
    let menuEntry: FullFileMetadata | null = $state(null)

    let entryMenuYPos: number | null = $state(null)
    let entryMenuXPos: number | null = $state(null)

    $effect(() => {
        if (filesState.ui.fileContextMenuPopoverOpen === false) {
            closeContextMenu()
        }
    })

    // Reorder the image loading queue whenever the sort order changes
    explicitEffect(() => [sortedEntries], () => {
        const paths = sortedEntries?.map(e => e.path) || []
        visibilityManager.reorderQueue(paths)
    })

    // Pre-register headless images for all entries when loadAllPreviews is enabled,
    // so skeleton entries that are never rendered still get their thumbnails fetched
    explicitEffect(() => [sortedEntries, appState.settings.loadAllPreviews, filesState.ui.previewSize], () => {
        if (!appState.settings.loadAllPreviews || !sortedEntries) return
        const size = filesState.ui.previewSize as GridPreviewSize
        visibilityManager.preloadAllPreviews(sortedEntries, size.pixelSize)
    })

    let contentMetaAbort = new AbortController()

    // Wait until scrolling settles, then fetch contentMeta for visible files.
    const loadVisibleContentMetaDebounced = debounceFunction(() => {
        loadVisibleContentMeta(sortedEntries, visibilityManager.visibleEntryPaths, contentMetaAbort.signal)
    }, 100, 2000)

    // Set visibility listener before mount
    if (browser && visibilityManager) {
        visibilityManager.onVisibleEntriesChange = loadVisibleContentMetaDebounced
    }

    // Refetch when the listing objects are replaced. Sorting reuses those objects.
    // Search results and lists without a folder have no folderMeta, so they watch the raw entries.
    explicitEffect(() => [
        visibilityManager === filesState.ui.searchVisibilityManager
            ? filesState.search.entries
            : (filesState.data.folderMeta ?? filesState.data.entries),
        filesState.getShareToken(),
    ], () => {
        loadVisibleContentMetaDebounced()
    })

    onDestroy(() => {
        contentMetaAbort.abort()
        if (visibilityManager.onVisibleEntriesChange === loadVisibleContentMetaDebounced) {
            visibilityManager.onVisibleEntriesChange = null
        }
    })

    /**
     * Header checkbox: selects every entry, or unselects all if any is selected
     */
    function toggleSelectAll() {
        if (filesState.selectedEntries.hasSelected) {
            filesState.selectedEntries.unselectAll()
        } else if (sortedEntries?.length) {
            filesState.selectedEntries.setSelected(sortedEntries.map(e => e.path))
        }
    }

    function closeContextMenu() {
        entryMenuButton = null
        menuEntry = null
        entryMenuYPos = null
        entryMenuXPos = null
    }

    function entryMenuPopoverOnOpenChange(open: boolean) {
        if (!open) {
            entryMenuButton = null
            menuEntry = null
            entryMenuXPos = null
            entryMenuYPos = null
        }
    }

    function entryOnContextMenu(e: MouseEvent, entry: FullFileMetadata) {
        e.preventDefault()

        filesState.ui.fileContextMenuPopoverOpen = false
        entryMenuXPos = null
        entryMenuYPos = null

        setTimeout(() => {
            entryMenuXPos = e.clientX
            entryMenuYPos = e.clientY
            filesState.ui.fileContextMenuPopoverOpen = true
            menuEntry = entry
        })
    }

    /**
     * onClick for entry menu
     */
    function entryMenuOnClick(button: HTMLButtonElement, entry: FullFileMetadata) {
        entryMenuButton = button
        menuEntry = entry
        filesState.ui.fileContextMenuPopoverOpen = true
    }
</script>


<!-- File list -->
<div on:click|stopPropagation class="w-full h-fit overflow-x-clip">
    {#if filesState.ui.fileViewType === "rows"}
        <!-- Header row (separate grid) -->
        <div class="group file-row-grid gap-x-2 pl-2 pr-4 pb-2 font-medium text-neutral-700 dark:text-neutral-400">
            <div class="flex items-center min-w-0">
                <div class="flex items-center justify-center pr-1">
                    <button
                        type="button"
                        on:click={toggleSelectAll}
                        title={filesState.selectedEntries.hasSelected ? `Unselect all` : `Select all`}
                        aria-label={filesState.selectedEntries.hasSelected ? `Unselect all` : `Select all`}
                        class="
                            size-5 shrink-0 rounded flex items-center justify-center bg-surface-content-button border border-neutral-400/50 dark:border-neutral-700/50 cursor-pointer
                            {filesState.selectedEntries.hasSelected ? '' : 'opacity-0 group-hover:opacity-100'}
                        "
                    >
                        {#if filesState.selectedEntries.hasSelected}
                            <svg viewBox="0 0 16 16" fill="none" class="size-full stroke-neutral-700 dark:stroke-neutral-300" aria-hidden="true">
                                <path stroke-linecap="round" stroke-width="2" d="M4 8h8" />
                            </svg>
                        {/if}
                    </button>
                </div>

                <div class="flex items-center gap-2 min-w-0">
                    <!-- Same width as the row thumbnail (row height minus its py-1), so the label starts above the filename -->
                    <div
                        style:width="{(filesState.ui.previewSize as RowPreviewSize).height - 0.5}rem"
                        class="shrink-0"
                        aria-hidden="true"
                    ></div>

                    <button
                        on:click={() => changeSortingMode("name")}
                        class="truncate text-left flex items-center gap-1"
                    >
                        Name
                        <span class="w-3 text-neutral-500 inline-block text-center">
                            {#if filesState.sortingMode === "name"}
                                {filesState.sortingDirection === "asc" ? "▲" : "▼"}
                            {/if}
                        </span>
                    </button>
                </div>
            </div>

            <!-- {#if filesState.isSearchOpen}
                <span aria-hidden="true"></span>
            {/if} -->

            <button
                on:click={() => changeSortingMode("modified")}
                class="whitespace-nowrap max-lg:hidden text-right flex items-center gap-1 justify-end"
            >
                Last Modified
                <span class="w-3 text-neutral-500 inline-block text-center">
                    {#if filesState.sortingMode === "modified"}
                        {filesState.sortingDirection === "asc" ? "▲" : "▼"}
                    {/if}
                </span>
            </button>

            <button
                on:click={() => changeSortingMode("size")}
                class="whitespace-nowrap max-sm:hidden text-right flex items-center gap-1 justify-end"
            >
                Size
                <span class="w-3 text-neutral-500 inline-block text-center">
                    {#if filesState.sortingMode === "size"}
                        {filesState.sortingDirection === "asc" ? "▲" : "▼"}
                    {/if}
                </span>
            </button>
        </div>

        <!-- Each entry is a grid item -->
        {#key config.preview}
            {@const size = filesState.ui.previewSize as RowPreviewSize}

            {#each sortedEntries as entry (entry.path)}
                <div 
                    style:--icon-padding="{size.iconPadding}rem" 
                    style:--menu-icon-padding="{size.menuIconPadding}rem"
                    class="contents"
                >
                    <RowFileEntry
                        {entry}
                        {visibilityManager}
                        {event_dragStart}
                        {event_dragOver}
                        {event_dragLeave}
                        {event_drop}
                        {event_dragEnd}
                        {entryOnClick}
                        {entryOnContextMenu}
                        {onClickSelectCheckbox}
                        {entryMenuOnClick}
                        size={size as RowPreviewSize}
                    />
                </div>
            {/each}
        {/key}
    {:else if filesState.ui.fileViewType === "grid"}
        {@const size = filesState.ui.previewSize as GridPreviewSize}

        <div 
            style:--min-width="{size.width}rem"
            style:--icon-padding="{size.iconPadding}rem"
            class="
                w-full h-fit grid gap-2
            "
            style="
                grid-template-columns: {size.fullscreen ? `minmax(0, 1fr)` : `repeat(auto-fill, minmax(min(var(--min-width),100%), 1fr))`};
            "
        >
            {#each sortedEntries as entry (entry.path)}
                <GridFileEntry
                    {entry}
                    {visibilityManager}
                    {event_dragStart}
                    {event_dragOver}
                    {event_dragLeave}
                    {event_drop}
                    {event_dragEnd}
                    {entryOnClick}
                    {entryOnContextMenu}
                    {onClickSelectCheckbox}
                    {entryMenuOnClick}
                    size={size}
                />
            {/each}
        </div>
    {/if}
</div>


<!-- Entry context menu popover -->
{#if entryMenuButton && menuEntry}
    {#key entryMenuButton || menuEntry}
        <div class="z-popover relative">
            <FileContextMenuPopover
                {entryMenuButton}
                {entryMenuPopoverOnOpenChange}
                {menuEntry}
                {option_rename}
                {option_move}
                {option_copy}
                {option_delete}
                {option_details}
                {option_save}
                {closeFileContextMenuPopover}
            ></FileContextMenuPopover>
        </div>
    {/key}
{/if}

<!-- Entry context menu floating element -->
{#if menuEntry && entryMenuXPos != null && entryMenuYPos != null}
    <div bind:this={entryMenuButton} class="size-0 fixed z-popover" style="top: {entryMenuYPos}px; left: {entryMenuXPos}px"></div>
{/if}


<style lang="postcss">
    :global(.file-row-grid) {
        @apply grid grid-cols-[minmax(0,1fr)_2.5rem] sm:grid-cols-[minmax(0,1fr)_9.6rem_2.5rem] md:grid-cols-[minmax(0,1fr)_8.8rem_4.2rem_2.5rem];
    }

    /* :global(.file-row-grid--search) {
        @apply grid grid-cols-[minmax(0,1fr)_1.25rem_2.5rem] sm:grid-cols-[minmax(0,1fr)_1.25rem_9.6rem_2.5rem] md:grid-cols-[minmax(0,1fr)_1.25rem_8.8rem_4.2rem_2.5rem];
    } */
</style>