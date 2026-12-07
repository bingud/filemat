import { addRoleToUser } from "$lib/code/admin/roles"
import { deleteUser as deleteUserRequest } from "$lib/code/admin/users"
import type { AccountProperty, FullPublicUser, PublicAccountProperty } from "$lib/code/auth/types"
import { rolesToPermissions } from "$lib/code/module/permissions"
import { appState } from "$lib/code/stateObjects/appState.svelte"
import { auth } from "$lib/code/stateObjects/authState.svelte"
import { confirmDialogState, inputDialogState } from "$lib/code/stateObjects/subState/utilStates.svelte"
import type { ulid } from "$lib/code/types/types"
import { formData, handleErr, handleException, lockFunction, removeString, safeFetch } from "$lib/code/util/codeUtil.svelte"
import { getRole } from "$lib/code/util/stateUtils"
import { toast } from "@jill64/svelte-toast"
import { goto } from "$app/navigation"
import { userPageState as state, userPageState } from "./state.svelte"


export async function editUserProperty(userId: ulid, property: PublicAccountProperty, currentValue: string) {
    const newValue = await inputDialogState.show({
        title: `Edit ${property}`,
        message: `Enter the new value:`,
        cancelText: `Cancel`,
        confirmText: `Confirm`,
        defaultValue: currentValue,
    })
    if (!newValue) return

    const response = await safeFetch(`/api/v1/admin/user/edit-property`, {
        body: formData({
            userId: userId,
            property: property,
            value: newValue
        })
    })
    if (response.failed) {
        handleException(`Failed to update user property (${property}).`, `Failed to update ${property}.`, response.exception)
        return
    }

    const json = response.json()

    if (response.code.failed) {
        handleErr({
            description: `Failed to update user property (${property}).`,
            notification: json.message || `Failed to update ${property}.`,
            isServerDown: response.code.serverDown
        })
        return
    }

    if (userPageState.user?.userId === userId) {
        userPageState.user[property] = newValue as never
    }
    toast.success(`Updated ${property}.`)
}

export async function removeSelectedRoles() {
    if (state.removingRoles) return
    state.removingRoles = true
    try {
        if (state.selectedRoles.length < 1 || !state.selectingRoles || !state.user) return

        if (auth.principal!.userId === state.user.userId) {
            if (state.selectedRoles.includes(appState.systemRoleIds!.admin)) {
                if (!confirm("Are you sure you want to remove your own admin role?")) return
            }

            const roles = state.selectedRoles.map(v => getRole(v)!)
            const permissions = rolesToPermissions(roles).map(v => v.id)

            if (permissions.includes("SUPER_ADMIN")) {
                if (!confirm("Are you sure you want to remove your own super admin role?")) return
            }
        }

        const userId = state.user.userId
        const body = formData({ userId: userId, roleIdList: JSON.stringify(state.selectedRoles) })
        const response = await safeFetch(`/api/v1/admin/user-role/remove`, { body: body })
        if (response.failed) {
            handleErr({
                description: `Failed to remove selected roles from user`,
                notification: `Failed to remove selected roles.`,
            })
            return
        }
        const json = response.json()
        const status = response.code

        if (status.notFound) {
            handleErr({
                description: `User not found when removing roles`,
                notification: `This user was not found.`
            })
            return
        } else if (status.failed) {
            handleErr({
                description: `Failed to remove selected roles.`,
                notification: json.message || `Failed to remove selected roles.`,
                isServerDown: status.serverDown
            })
            return
        }

        const removedRoles = json as ulid[]
        if (state.user && state.user.userId === userId) {
            removedRoles.forEach((roleId) => {
                removeString(state.user!.roles, roleId)
            })
        }

        const removedRolesDifference = state.selectedRoles.length - removedRoles.length
        if (removedRolesDifference > 0) {
            handleErr({
                description: `Failed to remove ${removedRolesDifference} roles from user`,
                notification: `Failed to remove ${removedRolesDifference} ${removedRolesDifference === 1 ? "role" : "roles"}.`
            })
        }

        toggleRoleSelection()
    } finally {
        state.removingRoles = false
    }
}

export function toggleRoleSelection() {
    state.selectedRoles = []
    state.selectingRoles = !state.selectingRoles
}

export function selectRole(id: ulid) {
    const selectedRoles = state.selectedRoles
    
    if (!selectedRoles.includes(id)) {
        selectedRoles.push(id)
    } else {
        removeString(selectedRoles, id)
    }
}

export async function loadUser(userId: ulid) {
    const body = formData({ userId: userId })
    const response = await safeFetch(`/api/v1/admin/user/get`, { method: "POST", body: body, credentials: "same-origin" })
    if (response.failed) {
        handleErr({
            description: `Failed to fetch user by user id`,
            notification: `Failed to load user data.`,
        })
        return
    }
    const status = response.code
    const json = response.json()

    if (status.notFound) {
        handleErr({
            description: `User not found`,
            notification: `This user was not found.`
        })
        return
    } else if (status.failed) {
        handleErr({
            description: `Failed to load user data.`,
            notification: json.message || `Failed to load user data.`,
            isServerDown: status.serverDown
        })
        state.user = null
        return
    }
    
    state.user = json as FullPublicUser
}

export const assignRole = lockFunction(async (roleId: ulid) => {
    const user = state.user
    if (!user) return

    const result = await addRoleToUser(user.userId, roleId)
    if (result === true) {
        if (user) {
            user.roles.push(roleId)

            if (auth.principal!.userId === user.userId) {
                auth.principal!.roles.push(roleId)
            }
        }
    }
})

export async function changeUserPassword(user: typeof state.user) {
    if (!user) return

    const rawPassword = await inputDialogState.show({
        title: "Change password",
        message: `Input the new password for user '${user.username}'`,
        confirmText: "Change password",
        cancelText: "Cancel",
        type: "password"
    })
    if (!rawPassword) return

    const logout = await confirmDialogState.show({
        title: "Log out user?",
        message: "Should all user's devices be logged out?"
    })

    const response = await safeFetch(`/api/v1/admin/user/change-password`, { 
        body: formData({ "userId": user.userId, "logout": logout, password: rawPassword })
    })
    if (response.failed) {
        handleException(`Failed to change user account password.`, `Failed to change password.`, response.exception)
        return
    }

    const json = response.json()
    if (response.code.failed) {
        handleErr({
            description: "Failed to change user account password" + response.status,
            notification: json.message || "Failed to change password.",
            isServerDown: response.code.serverDown,
        })
        return
    } else {
        toast.success(`Password was changed.`)
    }
}

export async function resetUserMfa(user: typeof state.user) {
    if (!user) return

    const wasRequired = user.mfaTotpRequired
    const confirmation = await confirmDialogState.show({
        title: `Reset 2FA for this user?`,
        message: `2FA will be disabled and this user will be logged out everywhere.`,
        confirmText: `Reset 2FA`,
        cancelText: `Cancel`,
    })
    if (!confirmation) return

    const enforceMfa = await confirmDialogState.show({
        title: `Require 2FA for this user?`,
        message: (wasRequired ? `2FA is currently required for this user.\n` : ``)
            + `If 2FA is required, this user will have to re-enable 2FA at their next login. \nOtherwise, only the password will be required for login.`,
        confirmText: wasRequired ? `Keep required` : `Require 2FA`,
        cancelText: wasRequired ? `Stop requiring` : `Don't require`,
    })
    if (enforceMfa == null) return

    const response = await safeFetch(`/api/v1/admin/user/reset-totp-mfa`, {
        body: formData({ userId: user.userId, enforce: enforceMfa })
    })
    if (response.failed) {
        handleException(`Exception when resetting user 2FA.`, `Failed to reset 2FA.`, response.exception)
        return
    }

    const json = response.json()
    if (response.code.failed) {
        handleErr({
            description: `Failed to reset 2FA.`,
            notification: json.message || `Failed to reset 2FA.`,
            isServerDown: response.code.serverDown
        })
        return
    } else {
        toast.success(
            enforceMfa ? `2FA was reset. This user has to set it up again at their next login.`
            : wasRequired ? `2FA was reset and is no longer required.`
            : `2FA was reset.`
        )
        user.mfaTotpStatus = false
        user.mfaTotpRequired = enforceMfa
    }
}

/**
 * Requires 2FA for a user, or stops requiring it. The 2FA the user has stays as it is.
 */
export async function setUserMfaRequired(user: typeof state.user, required: boolean) {
    if (!user || state.settingMfaRequired) return

    const confirmation = await confirmDialogState.show({
        title: required ? `Require 2FA for this user?` : `Stop requiring 2FA for this user?`,
        message: required
            ? (user.mfaTotpStatus
                ? `This user already uses 2FA. They won't be able to turn it off.`
                : `This user doesn't use 2FA yet. They will have to set it up at their next login, and won't be able to turn it off.`)
            : (user.mfaTotpStatus
                ? `This user's 2FA stays on, but they will be able to turn it off.`
                : `This user doesn't use 2FA yet and won't have to set it up.`),
        confirmText: required ? `Require 2FA` : `Stop requiring`,
        cancelText: `Cancel`,
    })
    if (!confirmation) return

    state.settingMfaRequired = true
    try {
        const response = await safeFetch(`/api/v1/admin/user/set-totp-mfa-required`, {
            body: formData({ userId: user.userId, required })
        })
        if (response.failed) {
            handleException(`Exception when changing whether 2FA is required.`, `Failed to change whether 2FA is required.`, response.exception)
            return
        }

        const json = response.json()
        if (response.code.failed) {
            handleErr({
                description: `Failed to change whether 2FA is required.`,
                notification: json.message || `Failed to change whether 2FA is required.`,
                isServerDown: response.code.serverDown
            })
            return
        }

        toast.success(required ? `2FA is now required.` : `2FA is no longer required.`)
        user.mfaTotpRequired = required
    } finally {
        state.settingMfaRequired = false
    }
}

export async function deleteUser() {
    if (state.deletingUser || !state.user) return

    const user = state.user
    if (auth.principal!.userId === user.userId) return

    const confirmation = await confirmDialogState.show({
        title: `Delete user?`,
        message: `Are you sure you want to permanently delete user '${user.username}'? This cannot be undone.`
    })
    if (!confirmation) return

    state.deletingUser = true
    try {
        const result = await deleteUserRequest(user.userId)
        if (result) {
            toast.success(`User '${user.username}' was deleted.`)
            goto(`/settings/users`)
        }
    } finally {
        state.deletingUser = false
    }
}
