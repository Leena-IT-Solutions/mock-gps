package com.lits.mocklocation

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.cert.KadbCert
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

object LocalAdbEngine {

    const val PAIRING_CHANNEL_ID = "local_adb_pairing_channel"
    const val PAIRING_NOTIFICATION_ID = 4040
    const val KEY_TEXT_REPLY = "key_pairing_code_reply"
    const val ACTION_PAIR_INPUT = "com.lits.mocklocation.ACTION_PAIR_INPUT"
    const val ACTION_ADB_STATE_CHANGED = "com.lits.mocklocation.ACTION_ADB_STATE_CHANGED"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var discoveredConnectPort: Int = -1
        private set

    @Volatile
    var discoveredPairingPort: Int = -1
        private set

    private var nsdManager: NsdManager? = null
    private var connectDiscoveryListener: NsdManager.DiscoveryListener? = null
    private var pairingDiscoveryListener: NsdManager.DiscoveryListener? = null
    private var isCertInitialized = false
    private var isListeningForPairingNotification = false

    @Synchronized
    fun ensureCertificates(context: Context) {
        if (isCertInitialized) return
        try {
            val certFile = File(context.filesDir, "kadb_cert.pem")
            val keyFile = File(context.filesDir, "kadb_key.pem")
            if (certFile.exists() && keyFile.exists()) {
                KadbCert.set(certFile.readBytes(), keyFile.readBytes())
            } else {
                val pair = KadbCert.get()
                certFile.writeBytes(pair.first)
                keyFile.writeBytes(pair.second)
            }
            isCertInitialized = true
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun hasWriteSecureSettings(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Starts mDNS discovery for local Android ADB services (_adb-tls-connect._tcp & _adb-tls-pairing._tcp)
     * and automatically grants WRITE_SECURE_SETTINGS + MOCK_LOCATION in the background as soon as reachable.
     */
    fun startDiscovery(context: Context, showPairingNotification: Boolean = false) {
        val appCtx = context.applicationContext
        ensureCertificates(appCtx)
        if (showPairingNotification) {
            isListeningForPairingNotification = true
            createPairingNotificationChannel(appCtx)
            postPairingNotification(
                appCtx,
                if (discoveredPairingPort > 0) {
                    "✅ Wireless Debugging Pairing Ready (Port $discoveredPairingPort) • Tap 'Enter Code'"
                } else {
                    "🔍 Waiting for 'Pair device with pairing code' in Wireless Debugging..."
                }
            )
        }

        // Try immediate background self-grant on known port or 5555
        scope.launch {
            tryAutoGrantInBackground(appCtx)
        }

        val mgr = appCtx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = mgr

        if (connectDiscoveryListener == null) {
            connectDiscoveryListener = createDiscoveryListener(mgr, "_adb-tls-connect._tcp") { port ->
                discoveredConnectPort = port
                scope.launch {
                    tryAutoGrantInBackground(appCtx)
                }
            }
            try {
                mgr.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, connectDiscoveryListener)
            } catch (_: Exception) {
                connectDiscoveryListener = null
            }
        }

        if (pairingDiscoveryListener == null) {
            pairingDiscoveryListener = createDiscoveryListener(mgr, "_adb-tls-pairing._tcp") { port ->
                discoveredPairingPort = port
                if (isListeningForPairingNotification) {
                    postPairingNotification(
                        appCtx,
                        "✅ Pairing Port $port Detected! Tap 'Enter Pairing Code' below and type the 6-digit code."
                    )
                }
                notifyStateChanged(appCtx)
            }
            try {
                mgr.discoverServices("_adb-tls-pairing._tcp", NsdManager.PROTOCOL_DNS_SD, pairingDiscoveryListener)
            } catch (_: Exception) {
                pairingDiscoveryListener = null
            }
        }
    }

    private fun createDiscoveryListener(
        mgr: NsdManager,
        serviceType: String,
        onPortResolved: (Int) -> Unit
    ): NsdManager.DiscoveryListener {
        return object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String?) {}
            override fun onServiceFound(service: NsdServiceInfo?) {
                if (service == null) return
                try {
                    mgr.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {}
                        override fun onServiceResolved(resolvedInfo: NsdServiceInfo?) {
                            val port = resolvedInfo?.port ?: return
                            if (port > 0) {
                                onPortResolved(port)
                            }
                        }
                    })
                } catch (_: Exception) {}
            }
            override fun onServiceLost(service: NsdServiceInfo?) {}
            override fun onDiscoveryStopped(serviceType: String?) {}
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
        }
    }

    /**
     * Connects to the device's own adbd on localhost and executes all required privileged commands.
     */
    suspend fun executeSelfGrantAndToggle(
        context: Context,
        targetDevOptionsState: Int? = null,
        explicitConnectPort: Int? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        ensureCertificates(appCtx)

        val pkg = appCtx.packageName
        val candidatePorts = linkedSetOf<Int>()
        if (explicitConnectPort != null && explicitConnectPort > 0) candidatePorts.add(explicitConnectPort)
        if (discoveredConnectPort > 0) candidatePorts.add(discoveredConnectPort)
        val savedPort = appCtx.getSharedPreferences("local_adb_prefs", Context.MODE_PRIVATE)
            .getInt("last_connect_port", -1)
        if (savedPort > 0) candidatePorts.add(savedPort)
        candidatePorts.add(5555)

        val commands = buildString {
            append("pm grant $pkg android.permission.WRITE_SECURE_SETTINGS; ")
            append("appops set $pkg MOCK_LOCATION allow; ")
            if (targetDevOptionsState != null) {
                append("settings put global development_settings_enabled $targetDevOptionsState; ")
                append("settings put secure development_settings_enabled $targetDevOptionsState")
            }
        }

        for (port in candidatePorts) {
            try {
                val kadb = Kadb.create("127.0.0.1", port, 3000, 5000)
                kadb.use { client ->
                    val response = client.shell(commands)
                    if (response.exitCode == 0 || hasWriteSecureSettings(appCtx)) {
                        appCtx.getSharedPreferences("local_adb_prefs", Context.MODE_PRIVATE)
                            .edit()
                            .putInt("last_connect_port", port)
                            .apply()
                        if (targetDevOptionsState != null) {
                            tryDirectToggle(appCtx, targetDevOptionsState)
                        }
                        notifyStateChanged(appCtx)
                        return@withContext true
                    }
                }
            } catch (_: Exception) {
                // Try next candidate port
            }
        }
        false
    }

    /**
     * Pairs directly with the device's Wireless Debugging pairing port using the 6-digit code
     * and immediately executes the self-grant + Developer Options toggle commands.
     */
    suspend fun pairAndExecute(
        context: Context,
        pairingCode: String,
        explicitPairingPort: Int? = null,
        targetDevOptionsState: Int? = null
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        ensureCertificates(appCtx)

        val cleanCode = pairingCode.trim()
        val pairPort = explicitPairingPort?.takeIf { it > 0 } ?: discoveredPairingPort
        if (pairPort <= 0) {
            return@withContext Pair(
                false,
                "Pairing port not detected yet. Open Wireless Debugging -> 'Pair device with pairing code' so Android opens the pairing port."
            )
        }

        try {
            Kadb.pair("127.0.0.1", pairPort, cleanCode, "LITS Mock GPS")
        } catch (e: Exception) {
            return@withContext Pair(false, "Pairing failed on port $pairPort: ${e.message ?: "Invalid code"}")
        }

        // Give adbd a moment to refresh its authorized TLS connect port after pairing
        var granted = false
        for (attempt in 1..6) {
            if (executeSelfGrantAndToggle(appCtx, targetDevOptionsState)) {
                granted = true
                break
            }
            delay(500)
        }

        isListeningForPairingNotification = false
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.cancel(PAIRING_NOTIFICATION_ID)
        notifyStateChanged(appCtx)

        if (granted || hasWriteSecureSettings(appCtx)) {
            Pair(true, "✅ Paired & self-granted! Developer Options can now be toggled ON/OFF anytime in 1 tap.")
        } else {
            Pair(true, "✅ Paired successfully! Tap TURN ON / TURN OFF again to toggle.")
        }
    }

    private suspend fun tryAutoGrantInBackground(context: Context) {
        if (!hasWriteSecureSettings(context)) {
            executeSelfGrantAndToggle(context, null)
        }
    }

    fun tryDirectToggle(context: Context, targetState: Int): Boolean {
        return try {
            val wroteGlobal = Settings.Global.putInt(
                context.contentResolver,
                Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                targetState
            )
            try {
                Settings.Secure.putInt(
                    context.contentResolver,
                    Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                    targetState
                )
            } catch (_: Exception) {}
            val current = Settings.Global.getInt(
                context.contentResolver,
                Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                0
            )
            wroteGlobal && current == targetState
        } catch (_: Exception) {
            false
        }
    }

    fun createPairingNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                PAIRING_CHANNEL_ID,
                "In-App Wireless Debugging Pairing",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Enter the 6-digit Wireless Debugging pairing code directly in the notification"
            }
            val nm = context.getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    fun postPairingNotification(context: Context, statusText: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        createPairingNotificationChannel(context)

        val remoteInput = RemoteInput.Builder(KEY_TEXT_REPLY)
            .setLabel("Enter 6-digit pairing code")
            .build()

        val replyIntent = Intent(context, AdbPairingReceiver::class.java).apply {
            action = ACTION_PAIR_INPUT
        }

        val replyFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }

        val replyPendingIntent = PendingIntent.getBroadcast(
            context,
            4041,
            replyIntent,
            replyFlags
        )

        val action = NotificationCompat.Action.Builder(
            R.drawable.ic_location,
            "🔑 Enter 6-Digit Pairing Code",
            replyPendingIntent
        )
            .addRemoteInput(remoteInput)
            .setAllowGeneratedReplies(false)
            .build()

        val notification = NotificationCompat.Builder(context, PAIRING_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_location)
            .setContentTitle("Mock GPS • Built-In ADB Self-Setup")
            .setContentText(statusText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(statusText))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .addAction(action)
            .build()

        nm.notify(PAIRING_NOTIFICATION_ID, notification)
    }

    private fun notifyStateChanged(context: Context) {
        val intent = Intent(ACTION_ADB_STATE_CHANGED).apply {
            setPackage(context.packageName)
        }
        context.sendBroadcast(intent)
    }
}
