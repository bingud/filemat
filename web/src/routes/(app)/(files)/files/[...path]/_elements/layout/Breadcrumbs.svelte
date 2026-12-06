<script lang="ts">
    import ChevronRightIcon from '$lib/component/icons/ChevronRightIcon.svelte'
    import { Popover } from 'bits-ui'
    import { filesState } from '$lib/code/stateObjects/filesState.svelte'
    import InfoIcon from '$lib/component/icons/InfoIcon.svelte'
    import { calculateTextWidth } from "$lib/code/util/uiUtil"
    import { displayPath } from "$lib/code/util/path"
    import { breadcrumbState, type Segment } from '../../_code/breadcrumbState.svelte'
    import { getFilePagePath, openEntry } from '../../_code/fileBrowserUtil.svelte';
    import CopyIcon from '$lib/component/icons/CopyIcon.svelte';

    // Context menu for breadcrumb buttons
    let contextMenuButton: HTMLElement | null = $state(null)
    let menuSegment: Segment | null = $state(null)
    let contextMenuOpen = $state(false)

    let topLevelButtonText = $derived.by(() => {
        if (filesState.getIsShared()) {
            const filename = filesState.meta.shareTopLevelFilename
            if (filename) return filename
        }

        return filesState.meta.pageTitle
    })

    function onContextMenu(event: MouseEvent, segment: Segment, button: HTMLElement) {
        if (filesState.data.currentMeta == null) return
        event.preventDefault()
        contextMenuButton = button as HTMLButtonElement
        menuSegment = segment
        contextMenuOpen = true
    }

    function onContextMenuOpenChange(open: boolean) {
        if (!open) {
            contextMenuButton = null
            menuSegment = null
        }
    }

    function option_details(segment: Segment) {
        filesState.selectedEntries.setSelected(segment.path || `/`)
        filesState.ui.detailsOpen = true
        closeContextMenu()
    }
    function option_copyPath(segment: Segment) {
        navigator.clipboard.writeText(displayPath(segment.path || `/`))
        closeContextMenu()
    }

    function closeContextMenu() {
        contextMenuButton = null
        menuSegment = null
    }
</script>


<!-- Breadcrumbs -->
<!-- Inline-size containment: a long folder name is cut short here instead of widening the whole page to fit it -->
<div class="w-full min-w-0 [contain:inline-size] flex items-center h-[2rem] max-h-full overflow-hidden">
    {#if filesState.path === "/" || filesState.meta.type === "accessible"}
        <button 
            title={topLevelButtonText}
            on:click={() => {
                if (filesState.meta.type === "accessible") {
                    openEntry(`/`)
                }
            }}
            on:contextmenu={(e) => { onContextMenu(e, { name: topLevelButtonText, path: "", width: calculateTextWidth(topLevelButtonText) }, e.currentTarget) }}
            class="py-1 px-2 whitespace-nowrap max-w-full truncate rounded hover:bg-neutral-300 dark:hover:bg-neutral-800"
        >{topLevelButtonText}</button>
    {:else}
        {@const hiddenEmpty = breadcrumbState.hidden.length < 1}
        <!-- Change chevron width in breadcrumb calculator -->

        {#snippet breadcrumbButton(
            segment: Segment, 
            o: { classes: string, withPopup: Boolean, isClickable: boolean }
        )}
            <a 
                href="{getFilePagePath(segment.path, filesState.meta.pagePath)}" 
                title={segment.name} 
                on:click={(e) => {
                    if (o.isClickable) { 
                        filesState.search.clear()
                        openEntry(segment.path)
                        e.preventDefault()
                    }
                }}
                on:contextmenu={(e) => { if (o.withPopup) { onContextMenu(e, segment, e.currentTarget) } }}
                class="py-1 px-2 whitespace-nowrap max-w-full truncate {o.classes}"
            >
                {segment.name}
            </a>
        {/snippet}

        {#if !hiddenEmpty}
            <div class="size-fit z-[1] shrink-0">
                <Popover.Root>
                    <Popover.Trigger>
                        <button class="rounded py-1 px-2 hover:bg-neutral-300 dark:hover:bg-neutral-800">...</button>
                    </Popover.Trigger>
                    <Popover.Content preventScroll={true} align="start" sideOffset={8}>
                        <div class="min-w-[20rem] w-fit max-w-[min(100vw,40rem)] rounded-lg bg-neutral-300 dark:bg-neutral-800 py-2 flex flex-col">
                            {#each breadcrumbState.hidden as segment}
                                {@render breadcrumbButton(
                                    segment, {
                                        classes: "truncate w-full text-start hover:bg-neutral-400 dark:hover:bg-neutral-700", 
                                        withPopup: true,
                                        isClickable: true
                                    }
                                )}
                            {/each}
                        </div>
                    </Popover.Content>
                </Popover.Root>
            </div>
        {/if}
        
        <div class="h-full min-w-0 flex items-center">
            {#each breadcrumbState.visible as segment, index}
                <div class="flex items-center h-full min-w-0">
                    {#if index !== 0 || !hiddenEmpty}
                        <div class="h-full flex items-center justify-center shrink-0">
                            <ChevronRightIcon class="h-[0.6rem]" />
                        </div>
                    {/if}
                    {@render breadcrumbButton(
                        segment, {
                            classes: "rounded hover:bg-neutral-300 dark:hover:bg-neutral-800", 
                            withPopup: (breadcrumbState.visible.length - 1 === index),
                            isClickable: index !== breadcrumbState.fullList.length - 1
                        }
                    )}
                </div>
            {/each}
        </div>
    {/if}
</div>

<!-- Context menu for breadcrumb buttons -->
{#if contextMenuButton && menuSegment && !filesState.isSearchOpen}
    {#key contextMenuButton || menuSegment}
        <div class="z-50 relative">
            <Popover.Root bind:open={contextMenuOpen} onOpenChange={onContextMenuOpenChange}>
                <Popover.Content preventScroll={true} onInteractOutside={() => { contextMenuOpen = false }} customAnchor={contextMenuButton} align="start" >
                    <div class="w-[14rem] max-w-full max-h-full rounded-lg bg-neutral-250 dark:bg-neutral-800 py-2 flex flex-col z-50 select-none">
                        <button on:click={() => { option_details(menuSegment!) }} class="py-1 px-4 text-start hover:bg-neutral-400/50 dark:hover:bg-neutral-700 flex items-center gap-2">
                            <div class="size-5 flex-shrink-0">
                                <InfoIcon />
                            </div>
                            <span>Details</span>
                        </button>

                        <button on:click={() => { option_copyPath(menuSegment!) }} class="py-1 px-4 text-start hover:bg-neutral-400/50 dark:hover:bg-neutral-700 flex items-center gap-2">
                            <div class="size-5 flex-shrink-0">
                                <CopyIcon />
                            </div>
                            <span>Copy path</span>
                        </button>
                    </div>
                </Popover.Content>
            </Popover.Root>
        </div>
    {/key}
{/if}