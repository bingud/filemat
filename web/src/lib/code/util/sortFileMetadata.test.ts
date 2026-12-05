import { describe, expect, it } from "vitest"
import { sortFileMetadata } from "./codeUtil.svelte"
import type { FileType, FullFileMetadata } from "$lib/code/auth/types"

function entry(filename: string, fileType: FileType): FullFileMetadata {
    return { path: `/data/${filename}`, filename, fileType, size: 0, modifiedDate: 0, createdDate: 0, permissions: null } as unknown as FullFileMetadata
}

describe(`sortFileMetadata`, () => {
    const list = [entry(`b.txt`, `FILE`), entry(`socket`, `OTHER`), entry(`a`, `FOLDER`)]

    it(`leaves out sockets and FIFOs with folders first`, () => {
        expect(sortFileMetadata(list, `name`, `asc`, false).map(it => it.filename)).toEqual([`a`, `b.txt`])
    })

    it(`leaves out sockets and FIFOs with files and folders mixed`, () => {
        expect(sortFileMetadata(list, `name`, `asc`, true).map(it => it.filename)).toEqual([`a`, `b.txt`])
    })
})
