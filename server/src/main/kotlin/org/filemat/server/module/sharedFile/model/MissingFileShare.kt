package org.filemat.server.module.sharedFile.model

import com.github.f4b6a3.ulid.Ulid
import kotlinx.serialization.Serializable
import org.filemat.server.config.UlidSerializer

/**
 * A share whose file is gone, deleted or moved outside the app. The Shared page lists it so its owner can delete it.
 * [path] is where the file was, or null when nothing is known.
 */
@Serializable
data class MissingFileShare(
    val shareId: String,
    @Serializable(with = UlidSerializer::class)
    val fileId: Ulid,
    @Serializable(with = UlidSerializer::class)
    val userId: Ulid,
    val path: String?,
    val createdDate: Long,
    val maxAge: Long,
    val isPassword: Boolean,
)
