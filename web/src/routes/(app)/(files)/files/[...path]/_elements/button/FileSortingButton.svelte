<script lang="ts">
    import { filesState } from "$lib/code/stateObjects/filesState.svelte";
    import { fileSortingModes, type FileSortingMode, type SortingDirection } from "$lib/code/types/fileTypes";
    import { entriesOf } from "$lib/code/util/codeUtil.svelte";
    import { Popover } from "$lib/component/bits-ui-wrapper";
    import CircleIcon from "$lib/component/icons/CircleIcon.svelte";
    import SortAscendingIcon from "$lib/component/icons/SortAscendingIcon.svelte";
    import SortDescendingIcon from "$lib/component/icons/SortDescendingIcon.svelte";

    const shortModeLabels: Record<FileSortingMode, string> = {
        name: `Name`,
        modified: `Mod.`,
        size: `Size`,
        created: `Creat.`,
    }

    let mode = $derived(filesState.sortingMode)

    function setMode(newMode: FileSortingMode) {
        filesState.setFileSortingMode(newMode)
    }
    function setDirection(newDirection: SortingDirection) {
        filesState.setFileSortingDirection(newDirection)
    }
    function setMixFilesAndFolders(mix: boolean) {
        filesState.setMixFilesAndFolders(mix)
    }
    
</script>


<Popover.Root bind:open={filesState.ui.fileSortingMenuPopoverOpen}>
    <Popover.Trigger title="Change file sorting mode." class="h-full flex items-center justify-center">
        <div class="file-action-button w-auto! gap-2 {filesState.isShared ? 'px-2! xs:px-4!' : 'px-4!'}">
            <div class="h-[1.2rem]">
                {#if filesState.sortingDirection === "asc"}
                    <SortAscendingIcon></SortAscendingIcon>
                {:else}
                    <SortDescendingIcon></SortDescendingIcon>
                {/if}
            </div>
            <!-- No label on a narrow desktop toolbar (details sidebar open), so the buttons fit -->
            <div class="lg:@max-lg:hidden">
                {#if filesState.isShared}
                    <p class="xs:hidden">{shortModeLabels[mode]}</p>
                    <p class="hidden xs:block capitalize">{mode}</p>
                {:else}
                    <p class="capitalize">{mode}</p>
                {/if}
            </div>
        </div>
    </Popover.Trigger>
    <Popover.Portal>
        <Popover.Content preventScroll={true} align="end" class="relative z-popover">
            <div class="w-[14rem] surface-popover-container">
                {#each entriesOf(fileSortingModes) as [modeId, modeName]}
                    {@const isSelected = mode === modeId}

                    <button on:click={() => setMode(modeId)} class="surface-popover-button">
                        <div class="size-3 flex-shrink-0">
                            {#if isSelected}
                                <CircleIcon />
                            {/if}
                        </div>
                        <span>{modeName}</span>
                    </button>
                {/each}

                <hr class="basic-hr my-2">

                <button on:click={() => { setDirection("asc") }} class="surface-popover-button">
                    <div class="size-5 flex-shrink-0">
                        {#if filesState.sortingDirection === "asc"}
                            <SortAscendingIcon />
                        {/if}
                    </div>
                    <span>
                        {#if mode === "name"}
                            A to Z
                        {:else if mode === "modified"}
                            Newest first
                        {:else if mode === "size"}
                            Smallest first
                        {:else if mode === "created"}
                            Newest first
                        {/if}
                    </span>
                </button>
                <button on:click={() => { setDirection("desc") }} class="surface-popover-button">
                    <div class="size-5 flex-shrink-0">
                        {#if filesState.sortingDirection === "desc"}
                            <SortDescendingIcon />
                        {/if}
                    </div>
                    <span>
                        {#if mode === "name"}
                            Z to A
                        {:else if mode === "modified"}
                            Oldest first
                        {:else if mode === "size"}
                            Largest first
                        {:else if mode === "created"}
                            Oldest first
                        {/if}
                    </span>
                </button>

                <hr class="basic-hr my-2">

                <button on:click={() => { setMixFilesAndFolders(false) }} class="surface-popover-button">
                    <div class="size-3 flex-shrink-0">
                        {#if !filesState.mixFilesAndFolders}
                            <CircleIcon />
                        {/if}
                    </div>
                    <span>Separate folders</span>
                </button>
                <button on:click={() => { setMixFilesAndFolders(true) }} class="surface-popover-button">
                    <div class="size-3 flex-shrink-0">
                        {#if filesState.mixFilesAndFolders}
                            <CircleIcon />
                        {/if}
                    </div>
                    <span>Mix folders</span>
                </button>
            </div>
        </Popover.Content>
    </Popover.Portal>
</Popover.Root>