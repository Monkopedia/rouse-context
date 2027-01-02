package com.rousecontext.e2e

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.TextView

private const val TAG = "E2EHelper"

/** Launched once after install, so Android lets the receiver get broadcasts. */
class DistributorActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply { text = "E2E push stub is running" })
    }
}

/**
 * The distributor side of the UnifiedPush protocol, without a push server: it
 * hands out an endpoint where the test driver listens, and delivers a message
 * only when the driver broadcasts `com.rousecontext.e2e.PUSH`. The driver does
 * that when the relay tries to push; see `driver/push_server.py`.
 */
class DistributorReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = context.getSharedPreferences("registration", Context.MODE_PRIVATE)
        when (intent.action) {
            "org.unifiedpush.android.distributor.REGISTER" -> {
                val token = intent.getStringExtra("token") ?: return
                val app = intent.getStringExtra("application") ?: return
                prefs.edit().putString("token", token).putString("application", app).commit()
                send(context, app, token, "NEW_ENDPOINT") {
                    putExtra("endpoint", "https://push.rouse-e2e.test/up")
                }
                Log.i(TAG, "registered $app")
            }
            "com.rousecontext.e2e.PUSH" -> {
                val token = prefs.getString("token", null)
                val app = prefs.getString("application", null)
                val message = intent.getStringExtra("message")
                if (token == null || app == null || message == null) {
                    Log.e(TAG, "push dropped: registered=$app message=$message")
                    return
                }
                send(context, app, token, "MESSAGE") {
                    putExtra("message", message)
                    putExtra("bytesMessage", message.toByteArray())
                }
                Log.i(TAG, "pushed to $app")
            }
        }
    }

    private fun send(
        context: Context,
        app: String,
        token: String,
        event: String,
        extras: Intent.() -> Unit
    ) {
        context.sendBroadcast(
            Intent("org.unifiedpush.android.connector.$event")
                .setPackage(app)
                .putExtra("token", token)
                .apply(extras)
        )
    }
}
