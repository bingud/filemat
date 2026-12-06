package org.filemat.server.testutil

import io.mockk.every
import org.filemat.server.common.util.resolvePath
import org.filemat.server.module.file.model.FilePath
import org.filemat.server.module.file.service.file.FileService

/**
 * Makes a mocked [FileService] resolve the paths users ask for as [resolvePath] does, so a missing path is not found.
 * [followSymlinks] is read at each call, so a test can change the setting.
 */
fun FileService.resolvingPaths(followSymlinks: () -> Boolean = { false }): FileService = apply {
    every { resolvePathFor(any(), any()) } answers { resolvePath(secondArg<FilePath>(), followSymlinks()) }
}
