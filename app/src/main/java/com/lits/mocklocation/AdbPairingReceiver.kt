package com.lits.mocklocation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.app.RemoteInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AdbPairingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != LocalAdbEngine.ACTION_PAIR_INPUT) return

        val results = RemoteInput.getResultsFromIntent(intent)
        val pairingCode = results?.getCharSequence(LocalAdbEngine.KEY_TEXT_REPLY)?.toString()?.trim()
        if (pairingCode.isNullOrEmpty()) {
            LocalAdbEngine.postPairingNotification(context, "⚠️ Pairing code was empty. Tap 'Enter 6-Digit Pairing Code' and try again.")
            return
        }

        LocalAdbEngine.postPairingNotification(context, "⏳ Pairing with code $pairingCode and granting permissions...")

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val (success, msg) = LocalAdbEngine.pairAndExecute(context, pairingCode)
                withContext(Dispatchers.Main) {
                    Toast.makeText(context.applicationContext, msg, Toast.LENGTH_LONG).show()
                    if (!success) {
                        LocalAdbEngine.postPairingNotification(context, "❌ $msg")
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
