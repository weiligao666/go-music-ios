package com.gomusicdl.shared.platform

import okio.BufferedSink
import okio.BufferedSource
import okio.FileHandle
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use

expect val platformFileSystem: FileSystem

expect fun createPlatformTempFile(prefix: String, suffix: String): KmpFile

/**
 * Lightweight multiplatform file handle backed by Okio [FileSystem], providing ergonomic
 * replacements for `java.io.File`, streaming IO, and random-access [FileHandle] reads.
 */
class KmpFile(val path: Path) {

    constructor(pathString: String) : this(pathString.toPath())

    constructor(parent: KmpFile, childName: String) : this(parent.path / childName)

    val name: String get() = path.name

    val absolutePath: String get() = path.toString()

    val extension: String
        get() {
            val n = path.name
            val dot = n.lastIndexOf('.')
            return if (dot > 0 && dot < n.lastIndex) n.substring(dot + 1) else ""
        }

    val nameWithoutExtension: String
        get() {
            val n = path.name
            val dot = n.lastIndexOf('.')
            return if (dot > 0) n.substring(0, dot) else n
        }

    val parent: KmpFile? get() = path.parent?.let { KmpFile(it) }

    fun child(childName: String): KmpFile = KmpFile(path / childName)

    fun exists(): Boolean = platformFileSystem.exists(path)

    fun isDirectory(): Boolean = platformFileSystem.metadataOrNull(path)?.isDirectory == true

    fun lastModifiedAtMs(): Long = platformFileSystem.metadataOrNull(path)?.lastModifiedAtMillis ?: 0L

    fun listChildren(): List<KmpFile> =
        runCatching { platformFileSystem.list(path).map { KmpFile(it) } }.getOrDefault(emptyList())

    fun length(): Long = platformFileSystem.metadataOrNull(path)?.size ?: 0L

    fun mkdirs(): KmpFile {
        platformFileSystem.createDirectories(path, mustCreate = false)
        return this
    }

    fun ensureParentDirs() {
        path.parent?.let { platformFileSystem.createDirectories(it, mustCreate = false) }
    }

    fun delete(): Boolean {
        return runCatching {
            if (platformFileSystem.exists(path)) {
                platformFileSystem.delete(path, mustExist = false)
                true
            } else {
                false
            }
        }.getOrDefault(false)
    }

    fun renameTo(target: KmpFile): Boolean {
        return runCatching {
            target.ensureParentDirs()
            if (target.exists()) {
                platformFileSystem.delete(target.path, mustExist = false)
            }
            platformFileSystem.atomicMove(path, target.path)
            true
        }.getOrDefault(false)
    }

    fun readBytes(): ByteArray = platformFileSystem.read(path) { readByteArray() }

    fun writeBytes(bytes: ByteArray) {
        ensureParentDirs()
        platformFileSystem.write(path) { write(bytes) }
    }

    fun readText(): String = platformFileSystem.read(path) { readUtf8() }

    fun writeText(text: String) {
        ensureParentDirs()
        platformFileSystem.write(path) { writeUtf8(text) }
    }

    inline fun <T> useSource(block: (BufferedSource) -> T): T =
        platformFileSystem.source(path).buffer().use(block)

    inline fun <T> useSink(block: (BufferedSink) -> T): T {
        ensureParentDirs()
        return platformFileSystem.sink(path).buffer().use(block)
    }

    inline fun <T> useReadOnlyHandle(block: (FileHandle) -> T): T =
        platformFileSystem.openReadOnly(path).use(block)

    inline fun <T> useReadWriteHandle(block: (FileHandle) -> T): T {
        ensureParentDirs()
        return platformFileSystem.openReadWrite(path).use(block)
    }

    override fun toString(): String = path.toString()

    companion object {
        fun createTempFile(prefix: String = "gomusic_", suffix: String = ".tmp"): KmpFile =
            createPlatformTempFile(prefix, suffix)
    }
}
