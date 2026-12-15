package com.hive.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class TrustTest {
    // signed with the development key by hive-cells/tools/publish.py's key
    private val data = "hive-test-data".toByteArray()
    private val sig = Base64.getDecoder().decode(
        "Zxn1Jlpv7hoILmVa/f4sSlBr8JZrlMweKty4hwP63B30djEpdLpc9swKMkjC4rontmrlawxeAVuxKmIyhkuXAA=="
    )

    @Test fun acceptsASignatureFromTheRootKey() = assertTrue(Trust.verify(data, sig))

    @Test fun rejectsTamperedData() = assertFalse(Trust.verify("hive-test-datA".toByteArray(), sig))

    @Test fun rejectsATamperedSignature() = assertFalse(Trust.verify(data, sig.copyOf().also { it[0] = (it[0] + 1).toByte() }))

    @Test fun rejectsATruncatedSignature() = assertFalse(Trust.verify(data, sig.copyOf(10)))

    @Test fun rejectsAnotherKey() =
        assertFalse(Trust.verify(data, sig, rootKey = "11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo="))
}
