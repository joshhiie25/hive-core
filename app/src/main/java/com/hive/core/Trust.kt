package com.hive.core

import org.bouncycastle.math.ec.rfc8032.Ed25519
import java.util.Base64

/** The only thing Hive trusts: an ed25519 key. Everything downloaded must trace back to a signature by it. */
object Trust {
    // Development key (hive-cells/tools/publish.py key). Replace with the production key before any release.
    const val ROOT_KEY = "ZegQ3WrwotW6VEP/Mxug6RifnWRQaEjKC8654WZojRk="

    /**
     * True only if [signature] is a valid signature of [data] by [rootKey].
     * BouncyCastle's own implementation, because java.security has no Ed25519 before Android 14
     * (checked on an Android 13 device). shortcut: the whole bcprov jar is a dependency; enable
     * R8 shrinking for release builds so only this class ships.
     */
    fun verify(data: ByteArray, signature: ByteArray, rootKey: String = ROOT_KEY): Boolean {
        val key = Base64.getDecoder().decode(rootKey)
        if (signature.size != Ed25519.SIGNATURE_SIZE || key.size != Ed25519.PUBLIC_KEY_SIZE) return false
        return try {
            Ed25519.verify(signature, 0, key, 0, data, 0, data.size)
        } catch (e: RuntimeException) {
            false // fail closed
        }
    }
}
