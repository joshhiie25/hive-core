package com.hive.core

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout

/** Temporary ROM picker. Once Comb exists it opens the ROM and asks Hive over AIDL instead. */
class LauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pick = Button(this).apply {
            text = "Elegir ROM (GB, GBC, GBA, NES, SNES)"
            setOnClickListener { pickRom() }
        }
        setContentView(LinearLayout(this).apply {
            gravity = Gravity.CENTER
            addView(pick)
        })
    }

    @Suppress("DEPRECATION")
    private fun pickRom() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
        startActivityForResult(intent, REQUEST_ROM)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (requestCode != REQUEST_ROM || resultCode != RESULT_OK) return
        startActivity(
            Intent(this, GameActivity::class.java)
                .setData(uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        )
    }

    private companion object {
        const val REQUEST_ROM = 1
    }
}
