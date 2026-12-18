package com.carspot.player.data

import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

object AtomicFileStorage {
    private val ioLock = Any()

    fun writeStringAtomic(file: File, content: String) {
        synchronized(ioLock) {
            val parent = file.parentFile
            if (parent != null && !parent.exists()) {
                parent.mkdirs()
            }
            val tmpFile = File(file.parentFile, "${file.name}.tmp")
            FileOutputStream(tmpFile).use { fos ->
                fos.write(content.toByteArray(StandardCharsets.UTF_8))
                fos.flush()
                try {
                    fos.fd.sync()
                } catch (_: Exception) {
                    // Best-effort sync on devices/filesystems that support it.
                }
            }
            if (file.exists() && !file.delete()) {
                // On Windows/some filesystems renameTo may fail if destination exists; delete first.
                // If delete failed, try direct overwrite as fallback.
                if (!tmpFile.renameTo(file)) {
                    file.writeText(content, StandardCharsets.UTF_8)
                    tmpFile.delete()
                    return
                }
            }
            if (!tmpFile.renameTo(file)) {
                file.writeText(content, StandardCharsets.UTF_8)
                tmpFile.delete()
            }
        }
    }

    fun readStringSafe(file: File): String? {
        synchronized(ioLock) {
            if (!file.exists() || !file.isFile) return null
            return try {
                file.readText(StandardCharsets.UTF_8)
            } catch (_: Exception) {
                null
            }
        }
    }

    fun deleteSafe(file: File) {
        synchronized(ioLock) {
            val tmpFile = File(file.parentFile, "${file.name}.tmp")
            if (tmpFile.exists()) tmpFile.delete()
            if (file.exists()) file.delete()
        }
    }
}
