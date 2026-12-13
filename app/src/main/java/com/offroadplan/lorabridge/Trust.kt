package com.offroadplan.lorabridge

import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

/** Whether a caller (by uid) is signed with the one certificate OffroadPlan is released with. */
fun interface Trust {
    fun isTrusted(uid: Int): Boolean
}

/** Refuses everyone while no certificate is configured, so a build without one never answers a stranger. */
class CertTrust(private val packageManager: PackageManager, expectedSha256Hex: String) : Trust {
    private val expected = expectedSha256Hex.lowercase().replace(":", "").trim()

    override fun isTrusted(uid: Int): Boolean {
        if (expected.length != 64) return false
        val names = packageManager.getPackagesForUid(uid).orEmpty()
        if (names.isEmpty()) return false
        return names.all { signedWith(it) }
    }

    @Suppress("DEPRECATION")
    private fun signedWith(pkg: String): Boolean = try {
        val signers = if (Build.VERSION.SDK_INT >= 28) {
            packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
                ?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory }
        } else {
            packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures
        }
        signers.orEmpty().any { sha256Hex(it.toByteArray()) == expected }
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    companion object {
        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
