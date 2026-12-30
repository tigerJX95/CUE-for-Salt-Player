package spw.cue

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

// A missing channel inherits the legacy store. An empty channel is authoritative.
// Null provenance denotes an untagged file, not an empty set of inherited keys.
internal data class VisibilityFile(val entries: Set<String>, val inherited: Set<String>? = null) {
    companion object {
        const val MARKER = "#cue-scope-v1"
        const val PREFIX = "#inherited "
        private const val MAX_BYTES = 32 * 1024 * 1024
        private const val MAX_LINE = 256
        private const val MAX_KEYS = 200_000
        private fun validKey(key: String) = key.length == 64 && key.all { it in '0'..'9' || it in 'a'..'f' }

        private fun checkFormat(ok: Boolean) {
            if (!ok) throw IOException("分轨记录格式异常或超过上限，已停止操作并保留原文件")
        }

        // Even with CRLF and provenance for every key the canonical file fits in MAX_BYTES.
        fun validateWrite(entries: Set<String>) {
            checkFormat(entries.size <= MAX_KEYS && entries.all(::validKey))
        }

        fun read(path: Path, channel: Boolean = false): VisibilityFile? {
            val attrs = try {
                Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                return null
            }
            checkFormat(attrs.isRegularFile && attrs.size() <= MAX_BYTES)
            val entries = linkedSetOf<String>()
            val inherited = hashSetOf<String>()
            var tagged = false
            val line = ByteArray(MAX_LINE)
            var used = 0
            fun finishLine() {
                if (used == 0) return
                val value = String(line, 0, used, Charsets.ISO_8859_1)
                used = 0
                when {
                    channel && value == MARKER -> tagged = true
                    channel && value.startsWith(PREFIX) -> {
                        val key = value.substring(PREFIX.length)
                        checkFormat(validKey(key))
                        inherited.add(key)
                        checkFormat(inherited.size <= MAX_KEYS)
                    }
                    else -> {
                        checkFormat(validKey(value))
                        entries.add(value)
                        checkFormat(entries.size <= MAX_KEYS)
                    }
                }
            }
            Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                val buffer = ByteArray(16384)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    checkFormat(count > 0 && total <= MAX_BYTES)
                    for (i in 0 until count) {
                        val byte = buffer[i]
                        if (byte.toInt() == 10 || byte.toInt() == 13) finishLine()
                        else {
                            checkFormat(used < MAX_LINE)
                            line[used++] = byte
                        }
                    }
                }
            }
            finishLine()
            checkFormat(inherited.isEmpty() || (tagged && entries.containsAll(inherited)))
            return VisibilityFile(entries, if (tagged) inherited else null)
        }
    }
}
