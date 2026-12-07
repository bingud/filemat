<script lang="ts">
    import type { snippet } from '$lib/code/types/types';
    import { Dialog } from '$lib/component/bits-ui-wrapper'

    let {
        children,
        title,
        description,
        onOpenChange,
        onOpenChangeComplete,
        isOpen = $bindable(),
        class: classes,
    }: {
        children: snippet,
        title?: string | null,
        description?: string,
        onOpenChange?: (state: boolean) => any,
        /**
         * Called once the dialog has finished opening or closing (after its animation)
         */
        onOpenChangeComplete?: (state: boolean) => any,
        isOpen: boolean,
        class?: string
    } = $props()
</script>


<Dialog.Root bind:open={isOpen} onOpenChange={onOpenChange} onOpenChangeComplete={onOpenChangeComplete}>
    <Dialog.Portal>
        <Dialog.Overlay
            class="fixed inset-0 z-dialog-overlay bg-black/50"
        />
        <Dialog.Content
            class="
                fixed translate-x-[-50%] translate-y-[-50%] left-[50%] top-[50%] z-dialog
                flex flex-col gap-4 p-6 bg-surface sm:rounded-sm
                w-[30rem] max-w-[min(42rem,95vw)] max-h-[95svh] min-w-0
                {classes || ""}
            "
        >
            {#if title}
                <Dialog.Title class="min-w-0 text-lg font-semibold text-neutral-800 dark:text-neutral-50 wrap-break-word">
                    {title}
                </Dialog.Title>
            {/if}
            {#if description}
                <Dialog.Description class="min-w-0 text-sm max-w-full whitespace-pre-wrap wrap-break-word">
                    {description}
                </Dialog.Description>
            {/if}
            
            {@render children()}
        </Dialog.Content>
    </Dialog.Portal>
</Dialog.Root>