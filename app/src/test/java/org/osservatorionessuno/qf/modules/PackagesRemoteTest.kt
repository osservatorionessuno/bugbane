package org.osservatorionessuno.qf.modules

import android.content.ContextWrapper
import java.io.IOException
import java.io.OutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.osservatorionessuno.cadb.ShellExec
import org.osservatorionessuno.qf.AcquisitionLog

class PackagesRemoteTest {
    /** Answers each command from [reply]; a command whose reply is null fails like a dropped link. */
    private class FakeShell(private val reply: (String) -> List<String>?) : ShellExec {
        val commands = mutableListOf<String>()
        override fun execForEachLine(command: String, onLine: (String) -> Unit) {
            commands += command
            val lines = reply(command) ?: throw IOException("All attempts failed")
            lines.forEach(onLine)
        }
        override fun execToStream(command: String, output: OutputStream) = throw UnsupportedOperationException()
    }

    private val md5 = "d41d8cd98f00b204e9800998ecf8427e"
    private val sha1 = "da39a3ee5e6b4b0d3255bfef95601890afd80709"
    private val sha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    private val sha512 = "cf83e1357eefb8bdf1542850d66d8007d620e4050b5715dc83f4a921d36ce9ce47d0d13c5d85f2b0ff8318d2877eec2f63b931bd47417a81a538327af927da3e"

    @Test
    fun hashesEveryPathOfTheBatchFromOneCommand() {
        val shell = FakeShell { cmd ->
            // A retried exec restreams its output: the same lines twice must not matter.
            val once = listOf(
                "F:/data/app/a/base.apk", "$md5  /data/app/a/base.apk", "$sha1  /data/app/a/base.apk",
                "$sha256  /data/app/a/base.apk", "$sha512  /data/app/a/base.apk",
                "F:/data/app/b/base.apk", "md5sum: /data/app/b/base.apk: No such file or directory",
            )
            once + once
        }
        val hashes = Packages().hashFilesRemotely(shell, listOf("/data/app/a/base.apk", "/data/app/b/base.apk"), AcquisitionLog(ContextWrapper(null)))
        assertEquals(1, shell.commands.size)
        assertEquals(Packages.FileHashes(md5, sha1, sha256, sha512), hashes["/data/app/a/base.apk"])
        // A path that yielded nothing is absent, so the caller hashes it alone.
        assertNull(hashes["/data/app/b/base.apk"])
    }

    @Test
    fun aDeadBatchResolvesItsPackagesOneByOne() {
        val shell = FakeShell { cmd ->
            when {
                cmd.startsWith("for p in") -> null
                cmd == "pm path 'com.a'" -> listOf("package:/data/app/a/base.apk", "package:/data/app/a/split.apk")
                else -> emptyList()
            }
        }
        val paths = Packages().collectPackagePaths(shell, listOf("com.a", "com.b"))
        assertEquals(mapOf("com.a" to listOf("/data/app/a/base.apk", "/data/app/a/split.apk")), paths)
        assertEquals(listOf("for p in 'com.a' 'com.b'; do echo \"PKG:\$p\"; pm path \"\$p\"; done", "pm path 'com.a'", "pm path 'com.b'"), shell.commands)
    }
}
