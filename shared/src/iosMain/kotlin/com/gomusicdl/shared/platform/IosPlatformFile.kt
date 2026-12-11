package com.gomusicdl.shared.platform

import okio.FileSystem
import okio.Path.Companion.toPath
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID

actual val platformFileSystem: FileSystem = FileSystem.SYSTEM

actual fun createPlatformTempFile(prefix: String, suffix: String): KmpFile {
    val dir = NSTemporaryDirectory().trimEnd('/')
    val file = KmpFile("$dir/${prefix}${NSUUID().UUIDString}$suffix".toPath())
    file.writeBytes(ByteArray(0))
    return file
}
