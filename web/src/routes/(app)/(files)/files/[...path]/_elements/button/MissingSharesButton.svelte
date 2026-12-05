<script lang="ts">
    import type { MissingFileShare } from "$lib/code/auth/types"
    import { deleteMissingShare, loadMissingShares, missingShareName } from "$lib/code/module/shares/missingShares"
    import { confirmDialogState } from "$lib/code/stateObjects/subState/utilStates.svelte"
    import { explicitEffect, formatUnixTimestamp } from "$lib/code/util/codeUtil.svelte"
    import CloseIcon from "$lib/component/icons/CloseIcon.svelte"
    import TrashIcon from "$lib/component/icons/TrashIcon.svelte"
    import { Dialog } from "bits-ui"
    import { sharedFilesPageState } from "../../../../shared-files/state.svelte"

    // Shares whose file is gone (deleted or moved outside Filemat). The file list can't show them, so they are listed here.
    let shares: MissingFileShare[] = $state([])
    let open = $state(false)
    let deleting: string | null = $state(null)

    async function load() {
        const result = await loadMissingShares(sharedFilesPageState.showAll)
        if (result) shares = result
    }

    explicitEffect(() => [sharedFilesPageState.showAll], () => {
        shares = []
        load()
    })

    async function remove(share: MissingFileShare) {
        const confirmation = await confirmDialogState.show({
            title: `Delete file share`,
            message: `Do you want to delete this share of ${missingShareName(share)}? Its public link stops working.`,
        })
        if (!confirmation) return

        deleting = share.shareId
        const deleted = await deleteMissingShare(share)
        deleting = null
        if (!deleted) return

        shares = shares.filter((v) => v.shareId !== share.shareId)
        if (shares.length === 0) open = false
    }
</script>


{#if shares.length > 0}
    <Dialog.Root bind:open={open}>
        <Dialog.Trigger>
            {#snippet child({props})}
                <button {...props} title="Shares whose file was deleted or moved outside Filemat" class="h-full flex items-center justify-center gap-2 bg-surface-content-button rounded-md px-4">
                    <span class="size-4"><TrashIcon /></span>
                    <span>Missing files ({shares.length})</span>
                </button>
            {/snippet}
        </Dialog.Trigger>

        <Dialog.Portal>
            <Dialog.Overlay onclick={() => { open = false }}
                class="fixed inset-0 z-50 bg-black/50"
            />
            <Dialog.Content interactOutsideBehavior="ignore">
                <div class="rounded-lg bg-surface shadow-popover fixed left-[50%] top-[50%] z-50 w-[30rem] max-w-[calc(100%-2rem)] max-h-[calc(100svh-2rem)] translate-x-[-50%] translate-y-[-50%] p-5 flex flex-col gap-4">
                    <div class="flex items-center justify-between w-full shrink-0">
                        <h3>Shares of missing files</h3>
                        <Dialog.Close>
                            <div class="rounded-md hover:bg-neutral-300 dark:hover:bg-neutral-700 h-[2.5rem] aspect-square p-2">
                                <CloseIcon></CloseIcon>
                            </div>
                        </Dialog.Close>
                    </div>

                    <p class="text-sm opacity-70 shrink-0">These files were deleted or moved outside Filemat. Their links show nothing. Delete the shares you don't need.</p>

                    <div class="flex flex-col rounded-lg bg-bg w-full p-2 gap-2 overflow-y-auto flex-1 custom-scrollbar">
                        {#each shares as share (share.shareId)}
                            <div class="flex items-center gap-2 rounded-md p-2 bg-surface-content-button">
                                <div class="flex flex-col min-w-0 flex-1">
                                    <span class="truncate" title={share.path ?? undefined}>{missingShareName(share)}</span>
                                    <span class="text-sm opacity-70 truncate">{share.shareId} · {formatUnixTimestamp(share.createdDate)}</span>
                                    {#if share.path}
                                        <span class="text-sm opacity-70 truncate" title={share.path}>{share.path}</span>
                                    {/if}
                                </div>
                                <button
                                    on:click={() => remove(share)}
                                    disabled={deleting === share.shareId}
                                    title="Delete this share"
                                    class="shrink-0 rounded-md hover:bg-neutral-400/50 dark:hover:bg-neutral-700 size-[2.5rem] p-2"
                                >
                                    <TrashIcon />
                                </button>
                            </div>
                        {/each}
                    </div>
                </div>
            </Dialog.Content>
        </Dialog.Portal>
    </Dialog.Root>
{/if}
