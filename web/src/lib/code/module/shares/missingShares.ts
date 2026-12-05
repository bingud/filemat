import type { MissingFileShare } from "$lib/code/auth/types"
import { formData, handleErr, handleException, safeFetch } from "$lib/code/util/codeUtil.svelte"

/**
 * The file name of a missing share's file, from the path it had. Windows and Linux paths both work.
 */
export function missingShareName(share: MissingFileShare): string {
    if (!share.path) return `Unknown file`
    const parts = share.path.split(/[\\/]/).filter((part) => part.length > 0)
    return parts[parts.length - 1] || share.path
}

/**
 * Loads the shares whose file is gone: the user's own, or everyone's with `getAll`. Null when it failed (the user is told).
 */
export async function loadMissingShares(getAll: boolean): Promise<MissingFileShare[] | null> {
    const response = await safeFetch(`/api/v1/file/missing-shares`, {
        body: formData({ getAll: `${getAll}` })
    })
    if (response.failed) {
        handleException(`Fetch exception while loading missing shares.`, `Failed to load shares of missing files.`, response.exception)
        return null
    }

    const json = response.json()
    if (response.code.failed || !Array.isArray(json)) {
        handleErr({
            description: `Failed to load missing shares.`,
            notification: json?.message || `Failed to load shares of missing files.`,
            isServerDown: response.code.serverDown
        })
        return null
    }
    return json as MissingFileShare[]
}

/**
 * Deletes a share whose file is gone. Returns whether it was deleted (the user is told when not).
 */
export async function deleteMissingShare(share: MissingFileShare): Promise<boolean> {
    const response = await safeFetch(`/api/v1/file/share/delete`, {
        body: formData({ shareId: share.shareId, entityId: share.fileId })
    })
    if (response.failed) {
        handleException(`Fetch exception while deleting a missing share.`, `Failed to delete this share.`, response.exception)
        return false
    }
    if (response.code.failed) {
        handleErr({
            description: `Failed to delete a missing share.`,
            notification: response.json()?.message || `Failed to delete this share.`,
            isServerDown: response.code.serverDown
        })
        return false
    }
    return true
}
