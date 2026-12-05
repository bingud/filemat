package org.filemat.server.config.database

import org.filemat.server.module.permission.model.FilePermission
import org.filemat.server.module.permission.model.PermissionType
import org.filemat.server.module.permission.model.SystemPermission
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The single-value permission converters write the index their readers parse */
class TypeConvertersTest {

    @Test
    fun `a system permission is read back as written`() {
        SystemPermission.entries.forEach {
            assertEquals(it, StringToSystemPermissionConverter().convert(SystemPermissionToStringConverter().convert(it)))
        }
    }

    @Test
    fun `a file permission is read back as written`() {
        FilePermission.entries.forEach {
            assertEquals(it, StringToFilePermissionConverter().convert(FilePermissionToStringConverter().convert(it)))
        }
    }

    @Test
    fun `a permission type index out of range says so`() {
        assertThrows<IllegalStateException> { PermissionType.fromInt(PermissionType.entries.size) }
    }
}
