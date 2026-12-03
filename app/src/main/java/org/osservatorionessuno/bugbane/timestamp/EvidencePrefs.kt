package org.osservatorionessuno.bugbane.timestamp

import android.content.Context
import android.os.Build
import androidx.core.content.edit
import org.osservatorionessuno.bugbane.utils.Keys

/**
 * Which seal kinds the user wants for each acquisition. `webpki` and the device attestation
 * are on by default, nothing on an emulator (CI, development); with every network kind off
 * nothing is enqueued and no request is ever made.
 */
object EvidencePrefs {
    val emulator: Boolean =
        Build.HARDWARE in setOf("ranchu", "goldfish", "cutf", "cutf_cvm") || Build.FINGERPRINT.startsWith("generic") || Build.PRODUCT.startsWith("sdk")

    private fun key(kind: String) = "evidence_$kind"

    fun isWanted(context: Context, kind: String): Boolean =
        context.getSharedPreferences(Keys.PREFS_NAME, Context.MODE_PRIVATE).getBoolean(key(kind), (kind == "webpki" || kind == KeyAttestation.KIND) && !emulator)

    fun setWanted(context: Context, kind: String, wanted: Boolean) =
        context.getSharedPreferences(Keys.PREFS_NAME, Context.MODE_PRIVATE).edit { putBoolean(key(kind), wanted) }

    /** What the analyst onboarding slide proposes: every kind on a real device, nothing on an emulator. */
    fun suggestedForAnalyst(kind: String): Boolean = !emulator

    /** The wanted kinds in [AcquisitionTimestamper.KINDS] order. */
    fun wanted(context: Context): List<String> = AcquisitionTimestamper.KINDS.filter { isWanted(context, it) }
}
