package com.gomusicdl.shared.platform

import okio.FileSystem
import okio.Path.Companion.toPath
import java.io.File

actual val platformFileSystem: FileSystem = FileSystem.SYSTEM

actual fun createPlatformTempFile(prefix: String, suffix: String): KmpFile {
    val safePrefix = if (prefix.length >= 3) prefix else prefix.padEnd(3, '_')
    val f = File.createTempFile(safePrefix, suffix)
    return KmpFile(f.absolutePath.toPath())
}
