<script lang="ts">
    import type { FullFileMetadata } from "$lib/code/auth/types";
    import { filesState } from "$lib/code/stateObjects/filesState.svelte"
    import { inputDialogState } from "$lib/code/stateObjects/subState/utilStates.svelte";
    import { addComputedValuesToFileMeta, formData, handleErr, handleException, isServerDown, parseJson, streamNDJSON } from "$lib/code/util/codeUtil.svelte";
    import MagnifyingGlassIcon from "$lib/component/icons/MagnifyingGlassIcon.svelte"
    import { openSearchPanel } from "@codemirror/search"
    import { textFileViewerState } from "../../_code/textFileViewerState.svelte";

    async function search() {
        // Open text search of text editor
        if (filesState.currentFile.isSearchable) {
            const editor = textFileViewerState.textEditor
            if (!editor) return
            
            openSearchPanel(editor)
            return
        }

        const input = await inputDialogState.show({
            title: "Search files",
            message: "Enter searched file name:",
            confirmText: "Search",
            cancelText: "Close",
        })
        if (!input) return

        const path = filesState.path
        // The folder list shrinks under the results, which would lose the current scroll position
        const container = filesState.scroll.container
        filesState.scroll.preSearch = container ? { path, top: container.scrollTop } : null
        // A folder selection left behind would still be acted on after the search
        filesState.selectedEntries.reset()
        filesState.search.text = input
        filesState.search.entries = []
        filesState.search.isLoading = true
        filesState.search.searchPath = path

        streamNDJSON<FullFileMetadata>(`/api/v1/file/search`, {
            fetchProps: {
                method: "POST", body: formData({ path: path, shareToken: filesState.getShareToken(), text: input }), 
            }, 
            funs: {
                onStart: (cancel) => {
                    filesState.search.abortFunction = cancel
                },
                onMessage: (meta, cancel) => {
                    if (!meta) return
                    if (filesState.path !== path) {
                        cancel()
                        return
                    }

                    addComputedValuesToFileMeta(meta)

                    filesState.search.entries!.push(meta)
                },
                onError: async (response) => {
                    const text = await response.text()
                    const json = parseJson(text)
                    handleErr({
                        description: `Failed to stream file search results.`,
                        notification: json.message || `Failed to load search results.`,
                        isServerDown: isServerDown(response.status)
                    })
                },
                onException: (e) => {
                    handleException(`Failed to stream file search results`, `Failed to load search results.`, e)
                },
                onFinish: (aborted: boolean) => {
                    filesState.search.isLoading = false
                }
            }
        })
    }
</script>


<!-- The drive list can't be searched as a whole -->
{#if !filesState.isDriveListOpen}
    <button title="Search files" on:click={() => { search() }} class="file-action-button">
        <MagnifyingGlassIcon />
    </button>
{/if}