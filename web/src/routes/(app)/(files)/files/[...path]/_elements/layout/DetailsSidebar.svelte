<script lang="ts">
    import { formatBytes, formatUnixMillis, formatMediaDuration, formData, safeFetch, debounceFunction, handleErr, handleException, isFolder, explicitEffect, isFile, calculateFilesSize } from "$lib/code/util/codeUtil.svelte";
    import { filenameOf } from "$lib/code/util/path";
    import type { EntityPermission, FilePermission, FullFileMetadata, MiniUser } from "$lib/code/auth/types";
    import { onDestroy } from "svelte";
    import { filesState } from "$lib/code/stateObjects/filesState.svelte";
    import type { ulid } from "$lib/code/types/types";
    import { hasAnyPermission, hasPermission } from "$lib/code/module/permissions";
    import { getRole } from "$lib/code/util/stateUtils";
    import { fade } from "svelte/transition";
    import CloseIcon from "$lib/component/icons/CloseIcon.svelte";
    import { Dialog } from "$lib/component/bits-ui-wrapper";
    import FilePermissionCreator from "../ui/FilePermissionCreator.svelte";
    import FilePermissionEditor from "../ui/FilePermissionEditor.svelte";
    import type { EntityPermissionMeta } from "../../_code/fileUtilities";
    import { filePermissionCount, filePermissionMeta } from "$lib/code/data/permissions";
    import RoleIcon from "$lib/component/icons/RoleIcon.svelte";
    import UserIcon from "$lib/component/icons/UserIcon.svelte";
    import PlusIcon from "$lib/component/icons/PlusIcon.svelte";
    import { appState } from "$lib/code/stateObjects/appState.svelte";
    import Tooltip from "$lib/component/popover/Tooltip.svelte";
    import FileSharingDialog from "../ui/fileSharing/FileSharingDialog.svelte";
    import { auth } from "$lib/code/stateObjects/authState.svelte";
    import { onActualClick } from "$lib/code/util/uiUtil";
    import { toast } from "@jill64/svelte-toast";
    import RulerIcon from "$lib/component/icons/RulerIcon.svelte";
    import { isMediaContentFile } from "$lib/code/data/files";
    import { loadContentMetadata, applyContentMeta } from "../../_code/fileContentMetadata";

    type PermissionData = {
        permissions: EntityPermission[],
        ownerId: ulid,
        miniUserList: Record<ulid, string>
        // Permissions stay at the path when the file is moved outside Filemat
        isPathOnly: boolean
    }

    type FolderSizeResult = {
        fileCount: number
        folderCount: number
        totalSize: number
        failedFolderCount: number
    }

    let abortController = new AbortController()
    let permissionData: PermissionData | null = $state(null)
    let showPermissions = $state(false)
    let permissionDataLoading = $state(false)
    let permissionDataDebounced = $state(false)
    let permissionCreatorOpen = $state(false)

    let filenameWrapped = $state(true)
    let sharingDialogOpen = $state(false)
    let folderSizeLoading = $state(false)
    let folderSizeResult: FolderSizeResult | null = $state(null)
    let folderSizeAbort = new AbortController()
    // Aborts the selected-file content metadata request when the selection changes.
    let contentMetaAbort = new AbortController()

    let editedPermission: EntityPermissionMeta | null = $state(null)

    let isBlockedSymlink = $derived.by(() => {
        if (!filesState.selectedEntries.singleMeta) return null
        return filesState.selectedEntries.singleMeta.isSymlink && !appState.followSymlinks
    })
    
    // Role and user IDs that already have a file permission
    let existing = $derived.by(() => {
        if (!permissionData) return null
        let users: ulid[] = []
        let roles: ulid[] = []

        permissionData.permissions.forEach(v => {
            if (v.permissionType === "USER") {
                users.push(v.userId!)
            } else {
                roles.push(v.roleId!)
            }
        })

        return { users: users, roles: roles }
    })

    let canManageFilePermissions = $derived.by(() => {
        if (hasAnyPermission(["MANAGE_ALL_FILE_PERMISSIONS"])) return true

        if (!permissionData) return false
        if (hasAnyPermission(["MANAGE_OWN_FILE_PERMISSIONS"]) && permissionData.ownerId === auth.principal?.userId) return true
        return false
    })

    let displayFilename = $derived.by(() => {
        const meta = filesState.selectedEntries.singleMeta
        if (!meta) return ""

        if (meta.path === "/") {
            if (filesState.getIsShared()) {
                return filesState.meta.shareTopLevelFilename || "/"
            }
            return "/"
        }

        return meta.filename || filenameOf(meta.path)
    })

    /** Path for entity permission API: explicit selection, else current folder. */
    let permissionEntityPath = $derived.by(() => {
        return filesState.selectedEntries.singlePath ?? filesState.data.folderMeta?.path ?? null
    })

    let contentMetadata = $derived(filesState.selectedEntries.singleMeta?.contentMeta ?? null)

    // Load permissions and contentMeta when the selected file or sidebar changes.
    let lastLoaded = ""
    explicitEffect(() => [
        filesState.selectedEntries.singlePath,
        filesState.ui.detailsOpen,
        filesState.data.folderMeta?.path,
        filesState.getShareToken(),
    ], () => {
        folderSizeResult = null
        folderSizeLoading = false
        folderSizeAbort.abort()
        folderSizeAbort = new AbortController()

        // File permissions (not shown on public shares)
        if (!filesState.isShared) {
            const loadPath = permissionEntityPath

            if (!loadPath) {
                abortController.abort()
                abortController = new AbortController()
                lastLoaded = ""
                showPermissions = false
                permissionData = null
                permissionDataLoading = false
                permissionDataDebounced = false
            } else if (filesState.ui.detailsOpen && lastLoaded !== loadPath && auth.authenticated) {
                showPermissions = false
                permissionData = null
                permissionDataDebounced = true
                loadPermissionDataDebounced(loadPath)
            }
        }

        // Fetch contentMeta for the selected file if it doesnt have it yet
        if (filesState.ui.detailsOpen) {
            const selectedMeta = filesState.selectedEntries.singleMeta
            if (
                selectedMeta
                && isFile(selectedMeta)
                && selectedMeta.contentMeta == null
                && isMediaContentFile(selectedMeta.filename ?? selectedMeta.path)
            ) {
                loadContentMetadataDebounced(selectedMeta)
            }
        }
    })

    const loadContentMetadataDebounced = debounceFunction(async (entry: FullFileMetadata) => {
        contentMetaAbort.abort()
        contentMetaAbort = new AbortController()
        const json = await loadContentMetadata(entry.path, contentMetaAbort.signal)
        // Selection changed while this request was in flight.
        if (filesState.selectedEntries.singleMeta?.path !== entry.path) return
        if (json) applyContentMeta(entry.path, json)
    }, 100, 5000)

    onDestroy(() => {
        if (abortController) {
            abortController.abort()
        }
        folderSizeAbort.abort()
        contentMetaAbort.abort()
    })

    // Debounced function to load permission data
    const loadPermissionDataDebounced = debounceFunction(async (path: string) => {
        permissionDataDebounced = false

        abortController.abort()
        abortController = new AbortController()

        if (hasAnyPermission(["MANAGE_ALL_FILE_PERMISSIONS", "MANAGE_OWN_FILE_PERMISSIONS"])) {
            permissionDataLoading = true
            await loadPermissionData(path, abortController.signal)
            if (path !== permissionEntityPath) return
            lastLoaded = path
            permissionDataLoading = false
            showPermissions = true
        }
    }, 100, 5000)

    /**
     * Loads the permission data for the given path
     * @param path - The path to load the permission data for
     * @param signal - The abort signal
     */
    async function loadPermissionData(path: string, signal: AbortSignal) {
        const response = await safeFetch(`/api/v1/permission/entity`, {
            body: formData({ path: path, "include-mini-user-list": true }),
            signal: signal
        })
        if (response.failed) {
            if (response.exception.name === "AbortError") return
            handleErr({
                description: `Failed to fetch permission data for path ${path}`,
                notification: `Failed to load file permissions.`
            })
            return
        }
        const json = response.json()
        const status = response.code

        if (status.notFound) {
            if (filesState.selectedEntries.singleMeta?.fileType.includes("LINK") == false) {
                handleErr({
                    description: `File not found when getting permission data`,
                    notification: `Failed to load permissions. File was not found.`
                })
            }
            return
        } else if (status.failed) {
            // Silence error if user doesnt have admin permissions
            if (response.status === 400 && hasPermission("MANAGE_ALL_FILE_PERMISSIONS")) {
                handleErr({
                    description: `Failed to load file permissions.`,
                    notification: json.message || `Failed to load file permissions.`,
                    isServerDown: status.serverDown
                })
            }
            return
        }

        if (path !== permissionEntityPath) return

        const miniUsers = json.miniUserList
        json.miniUserList = {}
        miniUsers.forEach((v: MiniUser) => {
            json.miniUserList[v.userId] = v.username
        })
        permissionData = json
    }

    async function onCalculateFolderSize() {
        const path = filesState.selectedEntries.singleMeta?.path
        if (!path) return

        folderSizeLoading = true
        folderSizeAbort.abort()
        folderSizeAbort = new AbortController()
        const signal = folderSizeAbort.signal

        const response = await safeFetch(`/api/v1/folder/size`, {
            body: formData({ path: path }),
            signal: signal,
        })

        if (signal.aborted) return
        folderSizeLoading = false

        if (response.failed) {
            if (response.exception?.name === `AbortError`) return
            handleException(
                `Failed to calculate folder size for path ${path}`,
                `Failed to calculate folder size.`,
                response.exception
            )
            return
        }

        const json = response.json()
        if (response.code.failed || json?.fileCount == null) {
            handleErr({
                description: `Failed to calculate folder size for path ${path}`,
                notification: json?.message || `Failed to calculate folder size.`,
                isServerDown: response.code.serverDown
            })
            return
        }

        folderSizeResult = json as FolderSizeResult
        if (folderSizeResult.failedFolderCount > 0) {
            toast.error(`Failed to open ${folderSizeResult.failedFolderCount} sub-folders.`)
        }
    }

    function onFilePermissionCreated(perm: EntityPermission, target: { user: MiniUser | null, roleId: ulid | null }) {
        if (permissionData) {
            permissionData.permissions.push(perm)

            if (target.user) {
                permissionData.miniUserList[target.user.userId] = target.user.username
            }

            permissionCreatorOpen = false
        }
    }

    function onPermissionClicked(perm: EntityPermissionMeta) {
        editedPermission = perm
    }

    function onPermissionUpdated(id: ulid, newPermissions: FilePermission[] | null, deleted: boolean) {
        if (permissionData) {
            if (deleted) {
                // Remove the permission from the list if it was deleted
                permissionData.permissions = permissionData.permissions.filter(p => p.permissionId !== id);
            } else {
                // Update the permissions array for the modified permission
                const permissionIndex = permissionData.permissions.findIndex(p => p.permissionId === id);
                if (permissionIndex !== -1 && newPermissions) {
                    permissionData.permissions[permissionIndex].permissions = newPermissions;
                }
            }
            
            // Reset the edited permission after update
            editedPermission = null;
        }
    }
</script>


<div class="h-full w-full flex flex-col gap-6 py-6 bg-surface min-h-0">
    {#if filesState.metaLoading && filesState.meta.type !== "allShared"}
        <div></div>
    {:else if filesState.selectedEntries.hasMultiple}
        {@const count = filesState.selectedEntries.count}
        {@const total = filesState.activeSortedEntries?.length ?? count}
        {@const collectiveSize = calculateFilesSize(filesState.selectedEntries.metaList)}

        <div class="w-full flex flex-col px-6 shrink-0 flex-none">
            <h3 class="truncate text-lg">{count}/{total} files selected</h3>
        </div>

        <hr class="basic-hr flex-none">

        <div class="w-full flex flex-col px-6 gap-6 flex-none">
            <div class="detail-container">
                <p class="detail-title">Size</p>
                <p>{formatBytes(collectiveSize)}</p>
            </div>
        </div>

        <hr class="basic-hr flex-none">

    {:else if filesState.selectedEntries.singleMeta}
        {@const selectedMeta = filesState.selectedEntries.singleMeta}
        {@const listing = filesState.selectedEntries.isCurrentFolderSelected ? filesState.data.entries : null}
        {@const isDriveList = filesState.isDriveListOpen && filesState.selectedEntries.isCurrentFolderSelected}
        {@const fileCountValue = folderSizeResult
            ? `${folderSizeResult.fileCount} (${folderSizeResult.folderCount} folders)`
            : listing != null ? String(listing.length) : null}
        {@const sizeBytes = isDriveList ? null : folderSizeResult?.totalSize
            ?? (listing != null ? calculateFilesSize(listing) : isFolder(selectedMeta) ? null : selectedMeta.size)}

        <div use:onActualClick={() => { filenameWrapped = !filenameWrapped }} class="w-full flex flex-col px-6 shrink-0 flex-none">
            <h3 class:truncate={!filenameWrapped} class="text-lg break-all">{displayFilename}</h3>
        </div>

        <hr class="basic-hr shrink-0 flex-none">

        {#if (isFolder(selectedMeta) && !selectedMeta.isExecutable) || !selectedMeta.isWritable}
            {@const folder = isFolder(selectedMeta)}
            {@const noOpen = folder && !selectedMeta.isExecutable}
            {@const noEdit = !selectedMeta.isWritable}

            <p class="px-6 text-sm">
                Missing permission to
                {#if noOpen}open{/if}
                {#if noOpen && noEdit} or {/if}
                {#if noEdit}edit{/if}
                this {folder ? 'folder' : 'file'}
            </p>
            <hr class="basic-hr shrink-0 flex-none" />
        {/if}

        {#if selectedMeta.fileType.endsWith("LINK")}
            <p class="px-6 text-sm">This file is a symbolic link.</p>

            <hr class="basic-hr flex-none">
        {/if}
        
        <div class="w-full flex flex-col px-6 gap-6 flex-none">
            {#if fileCountValue != null}
                <div class="detail-container">
                    <p class="detail-title">{folderSizeResult ? `Total files` : `File count`}</p>
                    <p>{fileCountValue}</p>
                </div>
            {/if}

            {#if sizeBytes != null}
                <div class="detail-container" title={!folderSizeResult && listing != null ? `Collective size of all files in this folder. Sub-directories are not counted.` : undefined}>
                    <p class="detail-title">{folderSizeResult ? `Total size` : listing != null ? `Size` : `File Size`}</p>
                    <p>{formatBytes(sizeBytes)}</p>
                </div>
            {/if}

            {#if !isDriveList}
                <div class="detail-container">
                    <p class="detail-title">Last modified at</p>
                    <p>{formatUnixMillis(selectedMeta.modifiedDate)}</p>
                </div>

                <div class="detail-container">
                    <p class="detail-title">Created at</p>
                    <p>{formatUnixMillis(selectedMeta.createdDate)}</p>
                </div>
            {/if}

            {#if contentMetadata?.width && contentMetadata?.height}
                <div class="detail-container">
                    <p class="detail-title">Dimensions</p>
                    <p>{contentMetadata.width} × {contentMetadata.height}</p>
                </div>
            {/if}

            {#if contentMetadata?.durationMs != null}
                <div class="detail-container">
                    <p class="detail-title">Duration</p>
                    <p>{formatMediaDuration(contentMetadata.durationMs / 1000)}</p>
                </div>
            {/if}
        </div>
        
        {#if auth.authenticated && !filesState.isShared}
            <div class="px-6 flex flex-col gap-2">
                {#if isFolder(selectedMeta) && !isDriveList && (!folderSizeResult || folderSizeResult.failedFolderCount > 0)}
                    <button
                        disabled={folderSizeLoading}
                        class="basic-button bg-surface-content-button! disabled:opacity-50 disabled:cursor-not-allowed"
                        on:click={onCalculateFolderSize}
                    >
                        <span class="size-4"><RulerIcon /></span>
                        <span>Calculate folder size</span>
                    </button>
                {/if}
                <FileSharingDialog path={selectedMeta.path} bind:open={sharingDialogOpen} />
            </div>
        {/if}

        <hr class="basic-hr flex-none">

        <!-- Permissions -->
        {#if auth.authenticated && canManageFilePermissions}
            <div class="w-full flex flex-col gap-6 flex-auto min-h-0 max-h-fit">
                <div class="flex w-full justify-between items-center px-6 h-[2.5rem] flex-none">
                    <h4 class="">Permissions</h4>

                    {#if !isBlockedSymlink}
                        <!-- Create permission button -->
                        <Dialog.Root bind:open={permissionCreatorOpen}>
                            <Dialog.Trigger>
                                <button disabled={!permissionData} title="Create a permission for this file" class="size-[2.5rem] p-2 rounded-md bg-surface-content-button disabled:opacity-50 disabled:cursor-not-allowed">
                                    <div class="size-full aspect-square">
                                        <PlusIcon></PlusIcon>
                                    </div>
                                </button>
                            </Dialog.Trigger>

                            <Dialog.Portal>
                                <Dialog.Overlay
                                    class="fixed inset-0 z-50 bg-black/50"
                                />
                                <Dialog.Content>
                                    <div class="bg-surface shadow-popover fixed z-50 p-5 flex flex-col gap-4 min-h-0 overflow-y-auto custom-scrollbar inset-0 w-full sm:inset-auto sm:left-[50%] sm:top-[50%] sm:translate-x-[-50%] sm:translate-y-[-50%] sm:w-[30rem] sm:max-w-[calc(100%-2rem)] sm:h-auto sm:max-h-[80svh] sm:rounded-lg">
                                        <div class="flex items-center justify-between w-full flex-none">
                                            <h3>Create a file permission</h3>
                                            <Dialog.Close>
                                                <div class="rounded-md hover:bg-neutral-300 dark:hover:bg-neutral-700 h-[2.5rem] aspect-square p-2">
                                                    <CloseIcon></CloseIcon>
                                                </div>
                                            </Dialog.Close>
                                        </div>
                                        {#if permissionData?.isPathOnly}
                                            {@render pathOnlyNote()}
                                        {/if}
                                        {#if permissionEntityPath}
                                            <FilePermissionCreator path={permissionEntityPath} onFinish={onFilePermissionCreated} excludedRoles={existing!.roles} excludedUsers={existing!.users}></FilePermissionCreator>
                                        {/if}
                                    </div>
                                </Dialog.Content>
                            </Dialog.Portal>
                        </Dialog.Root>
                    {/if}
                </div>

                {#if isBlockedSymlink}
                    <div class="center px-2 mx-2">
                        <p class="text-neutral-600 dark:text-neutral-400">
                            A symbolic link file does not hold permissions.
                        </p>
                    </div>
                {:else}
                    <div class="flex flex-col bg-surface rounded-md px-2 py-2 mx-2 overflow-y-auto min-h-[3rem] flex-auto custom-scrollbar">
                        {#if showPermissions && permissionData && permissionData.permissions.length > 0}
                            <div in:fade={{duration: 75}} class="w-fill min-h-full h-fit flex flex-col gap-1">
                                <!-- User Permissions -->
                                {#each permissionData.permissions.filter(v => v.permissionType === "USER") as meta}
                                    {@const username = permissionData.miniUserList[meta.userId!]}
                                    {@render permissionCard({ permission: meta, username: username, role: null } as EntityPermissionMeta)}
                                {/each}

                                <!-- Role permissions -->
                                {#each permissionData.permissions.filter(v => v.permissionType === "ROLE") as meta}
                                    {@const role = getRole(meta.roleId!)}
                                    {@render permissionCard({ permission: meta, username: null, role: role} as EntityPermissionMeta)}
                                {/each}

                                {#snippet permissionCard(meta: EntityPermissionMeta)}
                                    <button on:click={() => { onPermissionClicked(meta) }} class="flex flex-col gap-2 rounded-md bg-surface-content-button w-full px-3 py-2">
                                        <div class="flex items-center gap-1">
                                            <div class="aspect-square h-[1.2rem]">
                                                {#if meta.permission.permissionType === "ROLE"}
                                                    <RoleIcon></RoleIcon>
                                                {:else}
                                                    <UserIcon></UserIcon>
                                                {/if}
                                            </div>
                                            <Tooltip text={meta.username ?? meta.role!.name} class="truncate">
                                                <p class="truncate">{meta.username ?? meta.role!.name}</p>
                                            </Tooltip>
                                        </div>
                                        <div class="flex gap-2 flex-wrap">
                                            {#if meta.permission.permissions.length === filePermissionCount}
                                                <span class="inline-flex items-center rounded-md bg-surface px-2.5 py-1">All Permissions</span>
                                            {:else if meta.permission.permissions.length === 0}
                                                <span class="inline-flex items-center rounded-md bg-surface px-2.5 py-1">No Permissions</span>
                                            {:else}
                                                {#each meta.permission.permissions as perm}
                                                    {@const meta = filePermissionMeta[perm]}
                                                    <span class="inline-flex items-center rounded-md bg-surface px-2.5 py-1">{meta.name}</span>
                                                {/each}
                                            {/if}
                                        </div>
                                    </button>
                                {/snippet}

                                {#if editedPermission}
                                    <Dialog.Root onOpenChange={(open) => { if (!open) { editedPermission = null } }} open={true}>
                                        <Dialog.Portal>
                                            <Dialog.Overlay
                                                class="fixed inset-0 z-50 bg-black/50"
                                            />

                                            <Dialog.Content>
                                                <div class="bg-surface shadow-popover fixed z-50 p-5 flex flex-col gap-4 min-h-0 overflow-y-auto custom-scrollbar inset-0 w-full max-w-full sm:inset-auto sm:left-[50%] sm:top-[50%] sm:translate-x-[-50%] sm:translate-y-[-50%] sm:w-[30rem] sm:h-auto sm:max-h-[80svh] sm:rounded-lg">
                                                    <div class="flex items-center justify-between w-full flex-none">
                                                        <h3>Edit file permission</h3>
                                                        <Dialog.Close>
                                                            <div class="rounded-md hover:bg-neutral-300 dark:hover:bg-neutral-700 h-[2.5rem] aspect-square p-2">
                                                                <CloseIcon></CloseIcon>
                                                            </div>
                                                        </Dialog.Close>
                                                    </div>
                                                    
                                                    <FilePermissionEditor onPermissionUpdated={onPermissionUpdated} editedPermission={editedPermission} />
                                                </div>
                                            </Dialog.Content>
                                        </Dialog.Portal>
                                    </Dialog.Root>
                                {/if}
                            </div>
                        {:else if permissionData && permissionData.permissions.length === 0}
                            <div in:fade={{duration: 75}} class="center">
                                <p class="text-neutral-500 dark:text-neutral-400 py-2">No permissions</p>
                            </div>
                        {:else if permissionDataLoading}
                            <!-- <div in:fade={{duration:75}} class="center py-2">
                                <Loader></Loader>
                            </div> -->
                        {:else if permissionDataDebounced}
                            <!-- Waiting for debounce timer -->
                        {:else}
                            {#if selectedMeta.isSymlink}
                                <div in:fade={{duration: 75}} class="center">
                                    <p class="text-neutral-600 dark:text-neutral-400 py-2">
                                        Failed to load permissions of linked file.
                                    </p>
                                </div>
                            {:else}
                                <div in:fade={{duration: 75}} class="center">
                                    <p class="text-neutral-600 dark:text-neutral-400 py-2">Failed to load permissions.</p>
                                </div>
                            {/if}
                        {/if}
                    </div>
                    {#if permissionData?.isPathOnly && permissionData.permissions.length > 0}
                        <div class="px-2 mx-2 pt-2">
                            {@render pathOnlyNote()}
                        </div>
                    {/if}
                {/if}

                {#snippet pathOnlyNote()}
                    <p class="text-sm text-neutral-600 dark:text-neutral-400">
                        Permissions stay with this path. If the file is moved or renamed outside Filemat, they don't follow it. This happens on FAT, exFAT and network drives, and for hard links.
                    </p>
                {/snippet}
            </div>
        {/if}
    {:else if appState.currentPath.accessibleFiles}
        <div class="w-full flex flex-col px-6 shrink-0 flex-none">
            <h3 class="truncate text-lg">Accessible Files</h3>
        </div>

        <hr class="basic-hr flex-none">

        <div class="w-full flex flex-col px-6 shrink-0 flex-none">
            <p>All files that you have permission to view.</p>
        </div>
    {:else if appState.currentPath.allSharedFiles}
        <div class="w-full flex flex-col px-6 shrink-0 flex-none">
            <h3 class="truncate text-lg">Shared Files</h3>
        </div>

        <hr class="basic-hr flex-none">

        <div class="w-full flex flex-col px-6 shrink-0 flex-none gap-6">
            <p>This page shows all the files that you have shared.</p>
            {#if hasAnyPermission(["MANAGE_ALL_FILE_SHARES"])}
                <p>You have permission to manage shares of all files.</p>
            {/if}
        </div>
    {:else if appState.currentPath.savedFiles}
        <div class="w-full flex flex-col px-6 shrink-0 flex-none">
            <h3 class="truncate text-lg">Saved Files</h3>
        </div>

        <hr class="basic-hr flex-none">

        <div class="w-full flex flex-col px-6 shrink-0 flex-none gap-6">
            <p>This page shows all your bookmarked files.</p>
        </div>
    {:else}
        <div class="w-full h-full flex flex-col items-center pt-4">
            <p class="opacity-80 select-none">Select a file to see details</p>
        </div>
    {/if}
</div>


<style lang="postcss">
    .detail-container {
        @apply flex flex-col;
    }

    .detail-title {
        @apply text-sm opacity-80;
    }
</style>
