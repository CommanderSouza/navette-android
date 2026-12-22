package local.escale.integration

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Bundle

/**
 * What an app shares with Escale, the launcher: a provider that answers calls from Escale alone.
 * Escale is known by its signing certificate, so another app taking its name gets nothing. A
 * debug build answers the debug launcher signed with its own key instead.
 *
 * This file is the same in every app; the original is in Escale's repository, at
 * features/integrations/client/EscaleProvider.kt, and docs/integrations.md there describes the calls.
 */
abstract class EscaleProvider : ContentProvider() {
    /** Answers one call, on a background thread. Null means the call is not known. */
    protected abstract fun answer(context: Context, method: String, arg: String?, extras: Bundle?): Bundle?

    final override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val context = context ?: return null
        if (!isEscale(context, callingPackage)) throw SecurityException("Only Escale may ask")
        val identity = Binder.clearCallingIdentity()
        try {
            return answer(context, method, arg, extras)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    /** [caller] comes from the system, which has checked that it belongs to the calling process. */
    private fun isEscale(context: Context, caller: String?): Boolean {
        val packages = context.packageManager
        val debug = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        return when (caller) {
            ESCALE -> packages.hasSigningCertificate(ESCALE, CERTIFICATE.hexToByteArray(), PackageManager.CERT_INPUT_SHA256)
            "$ESCALE.debug" -> debug && packages.checkSignatures(context.packageName, caller) == PackageManager.SIGNATURE_MATCH
            else -> false
        }
    }

    final override fun onCreate() = true
    final override fun getType(uri: Uri) = null
    final override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?) = null
    final override fun insert(uri: Uri, values: ContentValues?) = null
    final override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    final override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0

    companion object {
        private const val ESCALE = "local.escale.android"
        private const val CERTIFICATE = "0528e1980a28b450ad8877fe5e06f810c4b937f0e3e0851caf1d5689eebbac2f"

        /** Tells Escale that what this app shares has changed, so it asks again. */
        fun changed(context: Context) =
            context.contentResolver.notifyChange(Uri.parse("content://${context.packageName}.escale"), null)
    }
}
