// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// The JNI bridge (native/src/lib.rs) and how its library is found.
package kr.jclab.wloop.wasmtime

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** An error reported by the native layer (invalid module, failed instantiation, internal failure). */
class WasmtimeException(message: String) : RuntimeException(message)

/** Signatures must match native/src/lib.rs. Every method but the free* ones may throw [WasmtimeException]. */
internal object Native {
    @JvmStatic external fun engineNew(signalsBasedTraps: Boolean, maxWasmStack: Long, optimize: Boolean): Long
    @JvmStatic external fun engineFree(engine: Long)
    @JvmStatic external fun moduleNew(engine: Long, wasm: ByteArray): Long
    @JvmStatic external fun moduleFree(module: Long)
    @JvmStatic external fun moduleImports(module: Long): Array<String>
    @JvmStatic external fun moduleExports(module: Long): Array<String>
    @JvmStatic external fun instanceNew(engine: Long, module: Long, dispatcher: Dispatcher): Long
    @JvmStatic external fun instanceFree(instance: Long)
    @JvmStatic external fun slots(instance: Long): ByteBuffer
    @JvmStatic external fun call(instance: Long, export: Int): Int
    @JvmStatic external fun takeError(instance: Long): String?
    @JvmStatic external fun memoryView(instance: Long): ByteBuffer?
    @JvmStatic external fun memoryGrow(instance: Long, delta: Int): Int
}

/**
 * Loads the native library once: from the `wloop.wasmtime.library` system property (a file path) if set, else the
 * copy bundled for this platform (extracted to a cache directory), else `wloop_wasmtime_jni` on `java.library.path`.
 */
internal object NativeLibrary {
    const val PROPERTY = "wloop.wasmtime.library"
    private const val BASE = "wloop_wasmtime_jni"

    /** null when loaded, else why it could not be. */
    val failure: String? by lazy {
        try {
            load()
            null
        } catch (e: Throwable) {
            "${e.javaClass.simpleName}: ${e.message}"
        }
    }

    val platform: String? by lazy {
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        val o = when {
            os.startsWith("linux") -> "linux"
            os.startsWith("mac") || os.startsWith("darwin") -> "macos"
            os.startsWith("windows") -> "windows"
            else -> return@lazy null
        }
        val a = when (arch) {
            "amd64", "x86_64", "x64" -> "x86_64"
            "aarch64", "arm64" -> "aarch64"
            else -> return@lazy null
        }
        "$o-$a"
    }

    private fun load() {
        System.getProperty(PROPERTY)?.takeIf { it.isNotBlank() }?.let {
            System.load(File(it).absolutePath)
            return
        }
        val p = platform
        val name = System.mapLibraryName(BASE)
        val resource = p?.let { NativeLibrary::class.java.getResource("native/$it/$name") }
        if (resource == null) {
            try {
                System.loadLibrary(BASE)
                return
            } catch (e: UnsatisfiedLinkError) {
                val os = "${System.getProperty("os.name")}/${System.getProperty("os.arch")}"
                throw UnsatisfiedLinkError("no bundled wloop-host-wasmtime library for $os, and none on java.library.path (${e.message})")
            }
        }
        val bytes = resource.openStream().use { it.readBytes() }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }.take(16)
        val dir = Path.of(System.getProperty("java.io.tmpdir"), "wloop-wasmtime-$hash")
        val file = dir.resolve(name)
        if (!Files.isRegularFile(file) || Files.size(file) != bytes.size.toLong()) {
            Files.createDirectories(dir)
            val tmp = Files.createTempFile(dir, name, ".tmp")
            try {
                Files.write(tmp, bytes)
                try {
                    Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE)
                } catch (e: IOException) {
                    // Another process put it there first (and may have it loaded, so it cannot be replaced on Windows).
                    if (!Files.isRegularFile(file) || Files.size(file) != bytes.size.toLong()) throw e
                }
            } finally {
                Files.deleteIfExists(tmp)
            }
        }
        System.load(file.toAbsolutePath().toString())
    }
}
