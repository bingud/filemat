import type { ulid } from "../types/types"

export type FileMetadata = {
    path: string,
    filename: string | null,
    modifiedDate: number,
    createdDate: number,
    fileType: FileType,
    size: number,
    isExecutable: boolean,
    isWritable: boolean,
    isSymlink: boolean,
    // Set on a listed folder: whether names in it are case-sensitive
    caseSensitive?: boolean,
}

export type FullFileMetadata = FileMetadata & {
    permissions: FilePermission[] | null,
    isSaved?: boolean,
    contentMeta?: FileContentMetadata,
}

export type FileContentMetadata = {
    width?: number
    height?: number
    durationMs?: number
}

export type FileShare = {
    shareId: string,
    userId: string,
    createdDate: number,
    maxAge: number,
    isPassword: string,
    fileId: string,
}

/**
 * A share whose file is gone, deleted or moved outside Filemat. `path` is where the file was, or null.
 */
export type MissingFileShare = {
    shareId: string,
    fileId: string,
    userId: string,
    path: string | null,
    createdDate: number,
    maxAge: number,
    isPassword: boolean,
}

export type FileType =
    | "FILE" 
    | "FOLDER" 
    | "FILE_LINK" 
    | "FOLDER_LINK" 
    | "OTHER"

export type Principal = {
    userId: ulid,
    email: string,
    username: string,
    mfaTotpStatus: boolean,
    isBanned: boolean,
    roles: ulid[],
    homeFolderPath: string | null,
}

export type Role = {
    roleId: ulid,
    name: string,
    createdDate: number,
    permissions: SystemPermission[]
}

export type SystemPermission =
  | "ACCESS_ALL_FILES"
  | "MANAGE_OWN_FILE_PERMISSIONS"
  | "MANAGE_ALL_FILE_PERMISSIONS"   
  | "MANAGE_USERS"
  | "MANAGE_SYSTEM"
  | "EDIT_ROLES"
  | "EXPOSE_FOLDERS"
  | "SUPER_ADMIN"
  | "MANAGE_ALL_FILE_SHARES"
  | "CHANGE_OWN_HOME_FOLDER";

export type FilePermission =
  | "READ"
  | "DELETE"
  | "WRITE"
  | "SHARE"
  | "RENAME"
  | "MOVE";

export type AnyPermission = SystemPermission | FilePermission;


export enum PermissionType {
    "file" = 1,
    "system" = 2
}

export type HttpStatus = 200 | 400 | 401 | 403 | 404 | 500 | 503


export type PublicUser = {
    userId: ulid,
    email: string,
    username: string,
    mfaTotpStatus: boolean,
    mfaTotpRequired: boolean,
    createdDate: number,
    lastLoginDate: number | null,
    isBanned: boolean,
    homeFolderPath: string | null,
}

export type FullPublicUser = PublicUser & {
    roles: ulid[]
}

export type RoleMeta = Role & { userIds: ulid[] }

export type MiniUser = {
    userId: ulid,
    username: string
}

export type EntityPermission = {
    permissionId: ulid,
    permissionType: "USER" | "ROLE",
    entityId: ulid,
    userId: ulid | null,
    roleId: ulid | null,
    permissions: FilePermission[],
    createdDate: number,
}

export type PublicAccountProperty = keyof FullPublicUser
export type AccountProperty =  | "userId" | "email" | "username" | "password" | "mfaTotpSecret" | "mfaTotpStatus" | "mfaTotpCodes" | "createdDate" | "lastLoginDate" | "isBanned" | "mfaTotpRequired"

export type TotpMfaCredentials = { secret: string, url: string, codes: string[] }