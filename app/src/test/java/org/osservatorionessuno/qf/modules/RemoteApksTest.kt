package org.osservatorionessuno.qf.modules

import android.content.ContextWrapper
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.charset.Charset
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipFile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.osservatorionessuno.cadb.ShellExec
import org.osservatorionessuno.libmvt.android.parsers.APKParser
import org.osservatorionessuno.libmvt.android.parsers.CertificateParser
import org.osservatorionessuno.libmvt.common.Utils
import org.osservatorionessuno.qf.AcquisitionLog

class RemoteApksTest {
    private val log = AcquisitionLog(ContextWrapper(null))
    private val signed = fixture("apks/signed_test.apk")
    private val tampered = fixture("apks/tampered_test.apk")

    @Test
    fun remoteAndLocalAgree() {
        for (apk in listOf(signed, tampered)) {
            val local = APKParser.parseAPK(apk)
            val remote = RemoteApks(LocalApkShell(apk, local.packageName), log).parse(local.packageName, apk.absolutePath)
            assertEquals(local.packageName, remote.packageName)
            assertEquals(local.versionCode, remote.versionCode)
            assertEquals(local.versionName, remote.versionName)
            assertEquals(local.files.sorted(), remote.files.sorted())
            assertEquals(local.suspicious, remote.suspicious)
            assertTrue(remote.verified)
            assertEquals(local.certificates.map { it.checksums.sha256 }, remote.certificates.map { it.checksums.sha256 })
        }
    }

    @Test
    fun certificateDiscoveryRecoversAcrossPackagesAndDevices() {
        val local = APKParser.parseAPK(signed)
        val expected = local.certificates.map { it.checksums.sha256 }
        // Older Android PackageInfo replies contain UTF-16 package names.
        val shell = LocalApkShell(signed, local.packageName, parcelCharset = Charsets.UTF_16LE)
        fun certificates(target: ShellExec, pkg: String = local.packageName) =
            RemoteApks(target, log).parse(pkg, signed.absolutePath).certificates.map { it.checksums.sha256 }

        assertTrue(certificates(shell, "com.example.missing").isEmpty())
        assertEquals(expected, certificates(shell))
        assertEquals(expected, certificates(LocalApkShell(signed, local.packageName, serviceCallCode = 4)))
        shell.serviceCallCode = -1
        assertTrue(certificates(shell).isEmpty())
        shell.serviceCallCode = 3
        assertEquals(expected, certificates(shell))
    }

    @Test
    fun cachesSuccessfulDiscoveryAndRetriesFailures() {
        val local = APKParser.parseAPK(signed)
        val shell = LocalApkShell(signed, local.packageName, serviceCallCode = 4)
        val remote = RemoteApks(shell, log)
        fun checkCalls(pkg: String, expectedCodes: List<Int>, hasSigner: Boolean) {
            shell.serviceCallCodes.clear()
            val info = remote.parse(pkg, signed.absolutePath)
            assertEquals(if (hasSigner) local.certificates else emptyList<CertificateParser.CertificateInfo>(), info.certificates)
            assertEquals(expectedCodes, shell.serviceCallCodes)
        }
        shell.failServiceCalls = true
        checkCalls(local.packageName, (2..12).toList(), false)
        shell.failServiceCalls = false
        checkCalls("com.example.missing", (2..12).toList(), false)
        checkCalls(local.packageName, listOf(2, 3, 4), true)
        // Same package again (a split APK): answered from the cache, no call at all.
        checkCalls(local.packageName, emptyList(), true)
        checkCalls("com.example.missing", listOf(4), false)
        shell.failServiceCalls = true
        checkCalls(local.packageName, emptyList(), true)
        checkCalls("com.example.missing", listOf(4), false)
    }

    @Test
    fun onlyIoFailuresDegrade_anythingElsePropagates() {
        val pkg = APKParser.parseAPK(signed).packageName
        class Cancelled : RuntimeException("user cancelled")
        val cancelling = object : ShellExec {
            override fun execForEachLine(command: String, onLine: (String) -> Unit) = throw Cancelled()
            override fun execToStream(command: String, output: OutputStream) = throw Cancelled()
        }
        assertThrows(Cancelled::class.java) { RemoteApks(cancelling, log).parse(pkg, signed.absolutePath) }
        assertThrows(Cancelled::class.java) { RemoteApks(cancelling, log).prefetch(listOf(RemoteApks.Apk(pkg, signed.absolutePath))) }
        val offline = object : ShellExec {
            override fun execForEachLine(command: String, onLine: (String) -> Unit) = throw IOException("gone")
            override fun execToStream(command: String, output: OutputStream) = throw IOException("gone")
        }
        val remote = RemoteApks(offline, log)
        remote.prefetch(listOf(RemoteApks.Apk(pkg, signed.absolutePath)))
        val info = remote.parse(pkg, signed.absolutePath)
        assertFalse(info.verified)
        assertTrue(info.certificates.isEmpty())
        assertEquals(pkg, info.packageName)
    }

    @Test
    fun missingOrInvalidManifestFallsBackToPmPermissions() {
        val pkg = APKParser.parseAPK(signed).packageName
        val localShell = LocalApkShell(signed, pkg)
        for (manifest in listOf(byteArrayOf(), byteArrayOf(3))) {
            val shell = object : ShellExec by localShell {
                override fun execToStream(command: String, output: OutputStream) = output.write(manifest)
                override fun execForEachLine(command: String, onLine: (String) -> Unit) {
                    localShell.execForEachLine(command, onLine)
                    if (command.startsWith("pm dump ")) onLine("      android.permission.REQUEST_INSTALL_PACKAGES")
                }
            }
            val info = RemoteApks(shell, log).parse(pkg, signed.absolutePath)
            assertTrue(info.suspicious)
            assertEquals("from-pm-dump", info.versionName)
            assertEquals("0", info.versionCode)
        }
    }

    @Test
    fun secondaryUserPackagesUseFlagsWidthOfTheDeviceApi() {
        val local = APKParser.parseAPK(signed)
        for (sdk in listOf(30, 34)) {
            val shell = LocalApkShell(signed, local.packageName, sdk = sdk, userId = 10)
            val remote = RemoteApks(shell, log)
            assertTrue(remote.parse(local.packageName, signed.absolutePath).certificates.isEmpty(), "sdk=$sdk user 0")
            assertEquals(local.certificates, remote.parse(local.packageName, signed.absolutePath, 10).certificates, "sdk=$sdk user 10")
        }
    }

    @Test
    fun prefetchAnswersTheBatchFromOneCommand() {
        val local = APKParser.parseAPK(signed)
        val shell = LocalApkShell(signed, local.packageName, serviceCallCode = 4)
        val remote = RemoteApks(shell, log)
        remote.prefetch(listOf(RemoteApks.Apk(local.packageName, signed.absolutePath), RemoteApks.Apk("com.example.missing", tampered.absolutePath)))
        // Ordinal discovery on the first package, then the batch itself.
        assertEquals(listOf(2, 3, 4), shell.serviceCallCodes)
        assertEquals(1, shell.commands.count { "==APK " in it })
        shell.commands.clear()
        shell.serviceCallCodes.clear()

        val info = remote.parse(local.packageName, signed.absolutePath)
        assertEquals(local.files.sorted(), info.files.sorted())
        assertEquals(local.certificates, info.certificates)
        assertEquals(local.versionName, info.versionName)
        assertEquals(local.suspicious, info.suspicious)
        assertTrue(shell.commands.isEmpty(), "answered from the batch, got ${shell.commands}")

        // The batch had no signer for the missing package: only that step is retried per package.
        val missing = remote.parse("com.example.missing", tampered.absolutePath)
        assertEquals(APKParser.parseAPK(tampered).files.sorted(), missing.files.sorted())
        assertFalse(missing.verified)
        assertEquals(listOf(4), shell.serviceCallCodes)
        assertTrue(shell.commands.all { it.startsWith("service call ") || it.startsWith("pm dump ") }, shell.commands.toString())
    }

    @Test
    fun prefetchKeepsWhatArrivedBeforeTheLinkDied() {
        val local = APKParser.parseAPK(signed)
        val shell = LocalApkShell(signed, local.packageName).apply { batchDiesAfterFirst = true }
        val remote = RemoteApks(shell, log)
        remote.prefetch(listOf(RemoteApks.Apk(local.packageName, signed.absolutePath), RemoteApks.Apk(local.packageName, tampered.absolutePath)))
        shell.commands.clear()
        val first = remote.parse(local.packageName, signed.absolutePath)
        assertEquals(local.files.sorted(), first.files.sorted())
        assertEquals(local.certificates, first.certificates)
        assertTrue(shell.commands.isEmpty(), shell.commands.toString())
        // The second APK was cut off: fetched per APK as before.
        val second = remote.parse(local.packageName, tampered.absolutePath)
        assertEquals(APKParser.parseAPK(tampered).files.sorted(), second.files.sorted())
        assertTrue(shell.commands.any { it.startsWith("unzip -l ") } && shell.commands.any { it.startsWith("unzip -p ") }, shell.commands.toString())
    }

    @Test
    fun aSplitTakesThePackageVersionFromTheBase() {
        val local = APKParser.parseAPK(signed)
        val shell = LocalApkShell(signed, local.packageName)
        val remote = RemoteApks(shell, log)
        assertEquals(local.versionName, remote.parse(local.packageName, signed.absolutePath).versionName)
        shell.commands.clear()
        // The split's manifest is unreadable: pm dump supplies the permissions, the base the version.
        shell.manifestOverride = ByteArray(0)
        val split = remote.parse(local.packageName, signed.absolutePath + ".split")
        assertEquals(local.versionName, split.versionName)
        assertEquals(local.versionCode, split.versionCode)
        assertEquals(1, shell.commands.count { it.startsWith("pm dump ") }, shell.commands.toString())
    }

    private fun fixture(name: String): File {
        val tmp = File.createTempFile("fixture", ".apk").apply { deleteOnExit() }
        javaClass.classLoader!!.getResourceAsStream(name)!!.use { input -> tmp.outputStream().use { input.copyTo(it) } }
        return tmp
    }

    /** Simulates device shell tools by answering from a local APK file. */
    private class LocalApkShell(
        private val apk: File,
        private val packageName: String,
        var serviceCallCode: Int = 3,
        private val parcelCharset: Charset = Charsets.UTF_8,
        private val sdk: Int = 34,
        private val userId: Int = 0,
    ) : ShellExec {
        private val der: ByteArray = signerDer(apk)
        val serviceCallCodes = mutableListOf<Int>()
        val commands = mutableListOf<String>()
        var failServiceCalls = false
        /** The link drops after the first APK of a batch, as a stalled Wi-Fi run does. */
        var batchDiesAfterFirst = false
        var manifestOverride: ByteArray? = null

        override fun execForEachLine(command: String, onLine: (String) -> Unit) {
            commands.add(command)
            if (command.startsWith("service call package ")) {
                serviceCallCodes.add(command.split(' ')[3].toInt())
                if (failServiceCalls) throw IOException("ADB connection interrupted")
            }
            when {
                command.startsWith("unzip -l ") -> unzipListOutput(apk).lineSequence().forEach(onLine)
                command.startsWith("pm dump ") -> pmDumpOutput().lineSequence().forEach(onLine)
                command == "getprop ro.build.version.sdk" -> onLine(sdk.toString())
                command == "service call package $serviceCallCode s16 ${Utils.shQuote(packageName)} " +
                    "${if (sdk >= 33) "i64" else "i32"} 134217792 i32 $userId" ->
                    formatServiceCallDump(packageName.toByteArray(parcelCharset) + der).lineSequence().forEach(onLine)
            }
        }

        override fun execToStream(command: String, output: OutputStream) {
            commands.add(command)
            if (command.contains("'==APK ")) return batch(command, output)
            if (!command.contains("AndroidManifest.xml")) return
            output.write(manifestOverride ?: manifestBytes(apk))
        }

        /** Answers the prefetch script like the device: one section block per APK, gzipped. */
        private fun batch(command: String, output: OutputStream) {
            // syncFlush: what was written before a cut is readable, as a device's gzip pipe is.
            val gzip = GZIPOutputStream(output, true)
            for ((n, segment) in command.split("echo '==APK ").drop(1).withIndex()) {
                if (n == 1 && batchDiesAfterFirst) {
                    gzip.flush()
                    throw IOException("gone")
                }
                val i = segment.substringBefore("==")
                val file = File(Regex("unzip -l '([^']*)'").find(segment)!!.groupValues[1])
                val text = StringBuilder("==APK $i==\n==LIST==\n").append(unzipListOutput(file))
                Regex("service call package (\\d+) s16 '([^']*)' \\S+ \\d+ i32 (\\d+)").find(segment)?.let { call ->
                    val (code, pkg, uid) = call.destructured
                    text.append("==CERT==\n")
                    if (pkg == packageName && code.toInt() == serviceCallCode && uid.toInt() == userId) {
                        text.append(formatServiceCallDump(packageName.toByteArray(parcelCharset) + der))
                    }
                }
                text.append("==MANIFEST==\n")
                    .append(java.util.Base64.getMimeEncoder().encodeToString(manifestBytes(file)))
                    .append("\n==END==\n")
                gzip.write(text.toString().toByteArray())
            }
            gzip.finish()
        }

        private fun manifestBytes(file: File): ByteArray = ZipFile(file).use { zip ->
            zip.getInputStream(zip.getEntry("AndroidManifest.xml") ?: return ByteArray(0)).use { it.readBytes() }
        }

        private fun unzipListOutput(file: File): String {
            val sb = StringBuilder()
            sb.appendLine("Archive:  ${file.absolutePath}")
            sb.appendLine("  Length      Date    Time    Name")
            sb.appendLine("---------  ---------- -----   ----")
            ZipFile(file).use { zip ->
                for (entry in zip.entries()) {
                    if (entry.isDirectory) continue
                    sb.appendLine("%9d  1981-01-01 01:01   %s".format(entry.size, entry.name))
                }
            }
            sb.appendLine("---------                     -------")
            sb.appendLine("        0                     0 files")
            return sb.toString()
        }

        private fun pmDumpOutput(): String =
            """
            Packages:
              Package [$packageName] (deadbeef):
                versionCode=0 minSdk=1 targetSdk=1
                versionName=from-pm-dump
                requested permissions:
            """.trimIndent()
    }

    companion object {
        /** The v1 signer's certificate, from the PKCS#7 block in META-INF. */
        private fun signerDer(apk: File): ByteArray = ZipFile(apk).use { zip ->
            val entry = zip.entries().asSequence().first { it.name.startsWith("META-INF/") && it.name.substringAfterLast('.') in setOf("RSA", "EC", "DSA") }
            val certs = zip.getInputStream(entry).use { CertificateFactory.getInstance("X.509").generateCertificates(it) }
            (certs.first() as X509Certificate).encoded
        }

        /** Format raw bytes as a `service call` hex dump (`0xADDR: w0 w1 w2 w3`). */
        private fun formatServiceCallDump(payload: ByteArray): String {
            val pad = (4 - payload.size % 4) % 4
            val bytes = if (pad == 0) payload else payload + ByteArray(pad)
            val sb = StringBuilder("Result: Parcel(\n")
            var offset = 0
            while (offset < bytes.size) {
                val end = minOf(offset + 16, bytes.size)
                val words = ArrayList<String>(4)
                var i = offset
                while (i + 3 < end) {
                    val w = (bytes[i].toInt() and 0xff) or ((bytes[i + 1].toInt() and 0xff) shl 8) or
                        ((bytes[i + 2].toInt() and 0xff) shl 16) or ((bytes[i + 3].toInt() and 0xff) shl 24)
                    words.add("%08x".format(w.toLong() and 0xffffffffL))
                    i += 4
                }
                sb.append("0x%08x: %s ''\n".format(offset, words.joinToString(" ")))
                offset = end
            }
            sb.append(")\n")
            return sb.toString()
        }
    }
}
