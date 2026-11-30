package org.osservatorionessuno.qf.modules

import android.util.Log
import org.osservatorionessuno.cadb.ShellExec
import org.osservatorionessuno.libmvt.android.parsers.APKParser
import org.osservatorionessuno.libmvt.android.parsers.CertificateParser
import org.osservatorionessuno.libmvt.android.parsers.RemoteAPKParser
import org.osservatorionessuno.libmvt.common.Utils
import org.osservatorionessuno.qf.AcquisitionLog
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.zip.GZIPInputStream

/**
 * The APKs of another device, read through its shell and parsed by [RemoteAPKParser]: the
 * file list from `unzip -l`, the signer certificates from PackageManager's install record,
 * the manifest from `unzip -p`. [prefetch] reads a whole batch with one gzipped command;
 * [parse] answers from it and reads per APK whatever is missing. One instance per
 * acquisition: the `getPackageInfo` ordinal and the flags width are probed once.
 */
class RemoteApks(private val shell: ShellExec, private val log: AcquisitionLog) {
    /** One APK; [userId] is the Android user the package is installed for (0 = owner, 10+ = profiles). */
    data class Apk(val packageName: String, val apkPath: String, val userId: Int = 0)

    companion object {
        private const val TAG = "RemoteApks"
        /** [android.content.pm.PackageManager.GET_SIGNATURES] | GET_SIGNING_CERTIFICATES as decimal. */
        private const val SIGNING_FLAGS = 64 or 0x08000000
        /** Probe range for IPackageManager.getPackageInfo ordinal (varies by API/OEM). */
        private val PACKAGE_INFO_CODES = 2..12

        // Section markers of the batch output; BLOCK reads one whole APK back.
        private const val APK = "==APK"
        private const val LIST = "==LIST=="
        private const val CERT = "==CERT=="
        private const val MANIFEST = "==MANIFEST=="
        private const val END = "==END=="
        private val BLOCK = Regex("$APK (\\d+)==\\n$LIST\\n(.*?)(?:$CERT\\n(.*?))?$MANIFEST\\n(.*?)\\n$END\\n", RegexOption.DOT_MATCHES_ALL)
    }

    // Only a successful probe is kept: a missing package or a failed call is retried next time.
    private var packageInfoCode: Int? = null

    // Split APKs parse the same package several times in a row: answer from the first.
    private val certificateCache = HashMap<Pair<String, Int>, List<CertificateParser.CertificateInfo>>()
    private val pmDumpCache = HashMap<String, RemoteAPKParser.PmDumpInfo>()
    // versionCode to versionName from the first manifest of the package that had them; a
    // split's manifest has none, and pm dump costs ~0.7 s.
    private val versionCache = HashMap<String, Pair<String, String>>()
    // Filled by prefetch, consumed by the next parse of that path: holds one batch at most.
    private val entriesCache = HashMap<String, List<String>>()
    private val manifestCache = HashMap<String, ByteArray>()

    /**
     * `IPackageManager.getPackageInfo(String, flags, int userId)` takes `int flags` before API 33
     * and `long flags` after, so the `service call` argument width must match or `userId` is
     * misread. Unknown SDK defaults to `i64`, which is right on API 33+ and, for user 0, on older
     * releases too (the high word doubles as userId=0).
     */
    private val flagsType: String by lazy {
        val sdk = shellOr(0, "getprop failed") {
            var v = 0
            shell.execForEachLine("getprop ro.build.version.sdk") { v = it.trim().toIntOrNull() ?: v }
            v
        }
        if (sdk in 1..32) "i32" else "i64"
    }

    fun prefetch(apks: List<Apk>) {
        if (apks.isEmpty()) return
        // The getPackageInfo ordinal is probed on the first package the slow way.
        if (packageInfoCode == null) apks.first().let { first ->
            certificatesViaServiceCall(first.packageName, first.userId)
                .also { if (it.isNotEmpty()) certificateCache[first.packageName to first.userId] = it }
        }
        val certPending = HashSet<Pair<String, Int>>()
        val script = apks.mapIndexed { i, apk ->
            val wantCert = packageInfoCode != null && (apk.packageName to apk.userId) !in certificateCache &&
                certPending.add(apk.packageName to apk.userId)
            apkScript(i, apk, wantCert)
        }
        // stderr stays out of the gzip stream.
        val compressed = ByteArrayOutputStream()
        shellOr(Unit, "APK batch failed") { shell.execToStream("{ ${script.joinToString("; ")}; } 2>/dev/null | gzip", compressed) }
        ingest(apks, compressed.toByteArray())
    }

    /** The commands for one APK of the batch; echo is a builtin, so a marker costs no process. */
    private fun apkScript(index: Int, apk: Apk, withCert: Boolean): String = listOfNotNull(
        "echo '$APK $index=='",
        "echo $LIST",
        // Only tracked entries leave the device.
        "unzip -l ${Utils.shQuote(apk.apkPath)} | grep -E ' (assets|lib|res/raw|res/xml)/'",
        if (withCert) "echo $CERT; ${serviceCallCmd(packageInfoCode!!, apk.packageName, apk.userId)}" else null,
        "echo $MANIFEST",
        "unzip -p ${Utils.shQuote(apk.apkPath)} AndroidManifest.xml | base64",
        "echo",
        "echo $END",
    ).joinToString("; ")

    /** Caches every APK whose block arrived whole; a block cut by a dead link does not match. */
    private fun ingest(apks: List<Apk>, compressed: ByteArray) {
        // Inflate first: a Reader over a cut stream drops the lines it already decoded.
        val text = ByteArrayOutputStream()
        try {
            GZIPInputStream(ByteArrayInputStream(compressed)).copyTo(text)
        } catch (e: IOException) {
            log.warning("APK batch output ended early: ${e.message}")
        }
        for (match in BLOCK.findAll(String(text.toByteArray(), Charsets.UTF_8))) {
            val (index, list, cert, manifest) = match.destructured
            val apk = apks.getOrNull(index.toInt()) ?: continue
            entriesCache[apk.apkPath] = RemoteAPKParser.parseUnzipList(list)
            manifestCache[apk.apkPath] = runCatching { Base64.getMimeDecoder().decode(manifest) }.getOrDefault(ByteArray(0))
            if (cert.isNotEmpty()) {
                RemoteAPKParser.certificatesFromParcelBytes(Utils.parcelBytesFromServiceCallOutput(cert))
                    .takeIf { it.isNotEmpty() }
                    ?.let { certificateCache[apk.packageName to apk.userId] = it }
            }
        }
    }

    fun parse(packageName: String, apkPath: String, userId: Int = 0): APKParser.APKInfo {
        val entries = entriesCache.remove(apkPath) ?: listTrackedEntries(apkPath)
        val certificates = certificateCache[packageName to userId]
            ?: certificatesViaServiceCall(packageName, userId)
                .also { if (it.isNotEmpty()) certificateCache[packageName to userId] = it }
        val manifest = if (apkPath in manifestCache) manifestCache.remove(apkPath)?.takeIf { it.isNotEmpty() }
            else extractManifest(apkPath)
        val pmDump = {
            pmDumpCache[packageName]
                ?: fetchPmDump(packageName)?.also { pmDumpCache[packageName] = it }
                ?: RemoteAPKParser.PmDumpInfo()
        }
        val info = RemoteAPKParser.assemble(packageName, entries, certificates, manifest, pmDump, versionCache[packageName])
        if (info.versionCode.isNotBlank() || info.versionName.isNotBlank()) versionCache[packageName] = info.versionCode to info.versionName
        return info
    }

    private fun certificatesViaServiceCall(packageName: String, userId: Int): List<CertificateParser.CertificateInfo> {
        val codes = packageInfoCode?.let { it..it } ?: PACKAGE_INFO_CODES
        for (code in codes) {
            val certs = shellOr(emptyList(), "service call $code failed for $packageName") {
                val out = StringBuilder()
                shell.execForEachLine(serviceCallCmd(code, packageName, userId)) { out.appendLine(it) }
                RemoteAPKParser.certificatesFromParcelBytes(Utils.parcelBytesFromServiceCallOutput(out.toString()))
            }
            if (certs.isNotEmpty()) {
                packageInfoCode = code
                return certs
            }
        }
        Log.w(TAG, "No signer certificates from service-call codes $codes for $packageName")
        return emptyList()
    }

    private fun serviceCallCmd(code: Int, packageName: String, userId: Int): String =
        "service call package $code s16 ${Utils.shQuote(packageName)} $flagsType $SIGNING_FLAGS i32 $userId"

    private fun listTrackedEntries(apkPath: String): List<String> =
        shellOr(emptyList(), "unzip -l failed for $apkPath") {
            val sb = StringBuilder()
            shell.execForEachLine("unzip -l ${Utils.shQuote(apkPath)}") { sb.appendLine(it) }
            RemoteAPKParser.parseUnzipList(sb.toString())
        }

    private fun extractManifest(apkPath: String): ByteArray? =
        shellOr(null, "unzip -p AndroidManifest.xml failed for $apkPath") {
            val buf = ByteArrayOutputStream()
            shell.execToStream("unzip -p ${Utils.shQuote(apkPath)} AndroidManifest.xml", buf)
            buf.toByteArray().takeIf { it.isNotEmpty() }
        }

    /** Null when the command failed, so the caller does not cache it. */
    private fun fetchPmDump(packageName: String): RemoteAPKParser.PmDumpInfo? =
        shellOr(null, "pm dump failed for $packageName") {
            val sb = StringBuilder()
            shell.execForEachLine("pm dump ${Utils.shQuote(packageName)}") { sb.appendLine(it) }
            RemoteAPKParser.parsePmDumpOutput(sb.toString())
        }

    /** A command that cannot run degrades to [fallback]; anything else (a user cancel) propagates. */
    private inline fun <T> shellOr(fallback: T, what: String, block: () -> T): T =
        try {
            block()
        } catch (e: IOException) {
            log.warning("$what: ${e.message}")
            fallback
        }
}
