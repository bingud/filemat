<script lang="ts">
    import { downloadChooserState } from "$lib/code/stateObjects/subState/utilStates.svelte"
    import CustomDialog from "./CustomDialog.svelte"

    // Closed some other way than a button, such as Escape
    $effect(() => {
        if (!downloadChooserState.isOpen) downloadChooserState.onClosed()
    })
</script>

<CustomDialog
    bind:isOpen={downloadChooserState.isOpen}
    onOpenChange={(open) => { if (!open) downloadChooserState.onClosed() }}
    title="Choose download method"
    description={downloadChooserState.countdownRunning
        ? `ZIP download will start in ${downloadChooserState.remainingSeconds}s.`
        : `Pick a folder to save the files to, or download a ZIP.`}
    class="w-[30rem]!"
>
    <div class="flex justify-end gap-2 flex-wrap">
        <button
            type="button"
            onclick={() => downloadChooserState.cancel()}
            class="basic-button"
        >
            Cancel
        </button>
        <button
            type="button"
            onclick={() => downloadChooserState.chooseZip()}
            class="basic-button"
        >
            Zip
        </button>
        <button
            type="button"
            onclick={() => downloadChooserState.chooseFiles()}
            class="basic-button bg-surface-content-button!"
        >
            Files
        </button>
    </div>
</CustomDialog>
