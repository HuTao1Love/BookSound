package com.zyagodin.booksound

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.zyagodin.booksound.api.ApiPaths

/** Return to the existing settings screen, closing the Custom Tab above it. */
class PhoneLoginActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data
        if (intent.action == Intent.ACTION_VIEW && uri != null && uri.toString().startsWith("${ApiPaths.PHONE_CALLBACK}?")) {
            startActivity(Intent(this, MainActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                data = uri
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            })
        }
        finish()
    }
}
