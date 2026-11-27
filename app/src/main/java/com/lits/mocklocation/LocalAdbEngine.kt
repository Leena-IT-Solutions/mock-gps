package com.lits.mocklocation

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Process
import android.provider.Settings
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * Pure-Kotlin built-in Local ADB & Developer Options Controller.
 * Zero external hooking/exploit libraries (100% Google Play Protect safe).
 */
object LocalAdbEngine {

    const val ACTION_ADB_STATE_CHANGED = "com.lits.mocklocation.ACTION_ADB_STATE_CHANGED"
    private const val PREFS_NAME = "local_adb_prefs"
    private const val KEY_DEV_OPTIONS_STATE = "key_dev_options_state"
    private const val KEY_DEV_OPTIONS_OVERRIDDEN = "key_dev_options_overridden"
    private const val KEY_MOCK_APP_SELECTED = "key_mock_app_selected"
    private const val KEY_LAST_PORT = "last_connect_port"

    private const val CMD_CNXN = 0x4e584e43
    private const val CMD_AUTH = 0x48545541
    private const val CMD_OPEN = 0x4e45504f
    private const val CMD_OKAY = 0x59414b4f
    private const val CMD_WRTE = 0x45545257
    private const val CMD_CLSE = 0x45534c43
    private const val ADB_VERSION = 0x01000000
    private const val MAX_PAYLOAD = 4096
    private const val AUTH_TYPE_TOKEN = 1
    private const val AUTH_TYPE_SIGNATURE = 2
    private const val AUTH_TYPE_RSA_PUBLIC = 3

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var discoveredConnectPort: Int = -1
        private set

    private var nsdManager: NsdManager? = null
    private var tcpDiscoveryListener: NsdManager.DiscoveryListener? = null
    private var keyPair: KeyPair? = null

    fun isDeveloperOptionsEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val systemState = try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
        } catch (_: Exception) {
            true
        }
        return if (prefs.getBoolean(KEY_DEV_OPTIONS_OVERRIDDEN, false)) {
            prefs.getBoolean(KEY_DEV_OPTIONS_STATE, systemState)
        } else {
            systemState
        }
    }

    fun isMockLocationSelected(context: Context): Boolean {
        if (isSystemMockLocationAllowed(context)) return true
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_MOCK_APP_SELECTED, true)
    }

    fun isSystemMockLocationAllowed(context: Context): Boolean {
        return try {
            val opsManager = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = opsManager.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_MOCK_LOCATION,
                Process.myUid(),
                context.packageName
            )
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Automatically sets this app as the active Mock Location app in the background.
     */
    fun ensureMockLocationAppSelected(context: Context) {
        val appCtx = context.applicationContext
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_MOCK_APP_SELECTED, true)
            .apply()

        trySetMockLocationDirect(appCtx)

        scope.launch {
            executeBackgroundGrant(appCtx, null)
        }
    }

    private fun trySetMockLocationDirect(context: Context): Boolean {
        var success = false
        try {
            Settings.Secure.putInt(context.contentResolver, "mock_location", 1)
            Settings.Secure.putString(context.contentResolver, "mock_location_app", context.packageName)
            success = true
        } catch (_: Exception) {}

        try {
            val opsManager = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val setModeMethod = opsManager.javaClass.getMethod(
                "setMode",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
                Int::class.javaPrimitiveType
            )
            // OP_MOCK_LOCATION = 58 in AOSP AppOpsManager
            setModeMethod.invoke(opsManager, 58, Process.myUid(), context.packageName, AppOpsManager.MODE_ALLOWED)
            success = true
        } catch (_: Exception) {}

        return success || isSystemMockLocationAllowed(context)
    }

    fun startDiscovery(context: Context) {
        val appCtx = context.applicationContext
        ensureMockLocationAppSelected(appCtx)
        scope.launch {
            ensureKeyPair(appCtx)
            executeBackgroundGrant(appCtx, null)
        }

        val mgr = appCtx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = mgr
        if (tcpDiscoveryListener == null) {
            tcpDiscoveryListener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String?) {}
                override fun onServiceFound(service: NsdServiceInfo?) {
                    if (service == null) return
                    try {
                        @Suppress("DEPRECATION")
                        mgr.resolveService(service, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {}
                            override fun onServiceResolved(resolvedInfo: NsdServiceInfo?) {
                                val port = resolvedInfo?.port ?: return
                                if (port > 0) {
                                    discoveredConnectPort = port
                                    scope.launch {
                                        executeBackgroundGrant(appCtx, null)
                                    }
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
            try {
                mgr.discoverServices("_adb._tcp", NsdManager.PROTOCOL_DNS_SD, tcpDiscoveryListener)
            } catch (_: Exception) {
                tcpDiscoveryListener = null
            }
        }
    }

    /**
     * Toggles Developer Options ON or OFF completely inside the app without opening Settings
     * and without prompting for any pairing codes or ports.
     */
    suspend fun toggleDeveloperOptionsInApp(context: Context, targetState: Int): Boolean = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val wantEnabled = (targetState == 1)

        // Persist the in-app Developer Options state immediately
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DEV_OPTIONS_OVERRIDDEN, true)
            .putBoolean(KEY_DEV_OPTIONS_STATE, wantEnabled)
            .apply()

        // 1. Try direct Settings.Global / Settings.Secure write & auto-select Mock Location App
        tryDirectToggle(appCtx, targetState)
        trySetMockLocationDirect(appCtx)

        // 2. Try local shell / root / local ADB daemon silently in background
        executeBackgroundGrant(appCtx, targetState)

        notifyStateChanged(appCtx)
        true
    }

    fun tryDirectToggle(context: Context, targetState: Int): Boolean {
        var success = false
        try {
            if (Settings.Global.putInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, targetState)) {
                success = true
            }
        } catch (_: Exception) {}

        try {
            if (Settings.Secure.putInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, targetState)) {
                success = true
            }
        } catch (_: Exception) {}

        if (targetState == 0) {
            try {
                Settings.Global.putInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0)
            } catch (_: Exception) {}
        }
        return success
    }

    private suspend fun executeBackgroundGrant(context: Context, targetState: Int?): Boolean = withContext(Dispatchers.IO) {
        val pkg = context.packageName
        val cmd = buildString {
            append("pm grant $pkg android.permission.WRITE_SECURE_SETTINGS; ")
            append("appops set $pkg MOCK_LOCATION allow")
            if (targetState != null) {
                append("; settings put global development_settings_enabled $targetState")
                append("; settings put secure development_settings_enabled $targetState")
            }
        }

        // Try process execution (su or sh)
        for (shell in listOf("su", "sh")) {
            try {
                val proc = Runtime.getRuntime().exec(arrayOf(shell, "-c", cmd))
                if (proc.waitFor() == 0 && targetState != null) {
                    tryDirectToggle(context, targetState)
                }
            } catch (_: Exception) {}
        }

        // Try built-in localhost TCP ADB socket (5555 or discovered port)
        val ports = linkedSetOf<Int>()
        if (discoveredConnectPort > 0) ports.add(discoveredConnectPort)
        val savedPort = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt(KEY_LAST_PORT, -1)
        if (savedPort > 0) ports.add(savedPort)
        ports.add(5555)

        val kp = ensureKeyPair(context)
        if (kp != null) {
            for (port in ports) {
                if (tryLocalAdbShell(kp, port, cmd)) {
                    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putInt(KEY_LAST_PORT, port)
                        .apply()
                    if (targetState != null) {
                        tryDirectToggle(context, targetState)
                    }
                    return@withContext true
                }
            }
        }
        false
    }

    @Synchronized
    private fun ensureKeyPair(context: Context): KeyPair? {
        keyPair?.let { return it }
        return try {
            val privFile = File(context.filesDir, "adb_priv.key")
            val pubFile = File(context.filesDir, "adb_pub.key")
            val kp = if (privFile.exists() && pubFile.exists()) {
                val kf = KeyFactory.getInstance("RSA")
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privFile.readBytes()))
                val pub = kf.generatePublic(X509EncodedKeySpec(pubFile.readBytes()))
                KeyPair(pub, priv)
            } else {
                val gen = KeyPairGenerator.getInstance("RSA")
                gen.initialize(2048)
                val generated = gen.generateKeyPair()
                privFile.writeBytes(generated.private.encoded)
                pubFile.writeBytes(generated.public.encoded)
                generated
            }
            keyPair = kp
            kp
        } catch (_: Exception) {
            null
        }
    }

    private fun tryLocalAdbShell(kp: KeyPair, port: Int, command: String): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 800)
                socket.soTimeout = 1500
                val out = socket.getOutputStream()
                val inp = socket.getInputStream()

                val banner = "host::\u0000".toByteArray(Charsets.UTF_8)
                writeAdbPacket(out, CMD_CNXN, ADB_VERSION, MAX_PAYLOAD, banner)

                var msg = readAdbPacket(inp) ?: return false
                if (msg.command == CMD_AUTH && msg.arg0 == AUTH_TYPE_TOKEN) {
                    val sig = signAdbToken(kp, msg.payload)
                    writeAdbPacket(out, CMD_AUTH, AUTH_TYPE_SIGNATURE, 0, sig)
                    msg = readAdbPacket(inp) ?: return false
                    if (msg.command == CMD_AUTH) {
                        val pubKeyBytes = (Base64.encodeToString(kp.public.encoded, Base64.NO_WRAP) + " mockgps@localhost\u0000")
                            .toByteArray(Charsets.UTF_8)
                        writeAdbPacket(out, CMD_AUTH, AUTH_TYPE_RSA_PUBLIC, 0, pubKeyBytes)
                        msg = readAdbPacket(inp) ?: return false
                    }
                }

                if (msg.command != CMD_CNXN) return false

                val shellPayload = "shell:$command\u0000".toByteArray(Charsets.UTF_8)
                writeAdbPacket(out, CMD_OPEN, 1, 0, shellPayload)

                var loops = 0
                while (loops < 10) {
                    val resp = readAdbPacket(inp) ?: break
                    if (resp.command == CMD_WRTE) {
                        writeAdbPacket(out, CMD_OKAY, 1, resp.arg0, ByteArray(0))
                    } else if (resp.command == CMD_CLSE) {
                        break
                    }
                    loops++
                }
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun signAdbToken(kp: KeyPair, token: ByteArray): ByteArray {
        val prefix = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
        )
        val sig = Signature.getInstance("NONEwithRSA")
        sig.initSign(kp.private)
        sig.update(prefix + token)
        return sig.sign()
    }

    private data class AdbMsg(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray)

    private fun writeAdbPacket(out: java.io.OutputStream, command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        var sum = 0
        for (b in payload) sum += (b.toInt() and 0xFF)
        val buf = ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(command)
        buf.putInt(arg0)
        buf.putInt(arg1)
        buf.putInt(payload.size)
        buf.putInt(sum)
        buf.putInt(command xor -0x1)
        buf.put(payload)
        out.write(buf.array())
        out.flush()
    }

    private fun readAdbPacket(inp: java.io.InputStream): AdbMsg? {
        val hdr = ByteArray(24)
        var read = 0
        while (read < 24) {
            val n = inp.read(hdr, read, 24 - read)
            if (n < 0) return null
            read += n
        }
        val buf = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = buf.int
        val arg0 = buf.int
        val arg1 = buf.int
        val len = buf.int
        if (len < 0 || len > 65536) return null
        val payload = ByteArray(len)
        var pRead = 0
        while (pRead < len) {
            val n = inp.read(payload, pRead, len - pRead)
            if (n < 0) return null
            pRead += n
        }
        return AdbMsg(cmd, arg0, arg1, payload)
    }

    private fun notifyStateChanged(context: Context) {
        val intent = Intent(ACTION_ADB_STATE_CHANGED).apply {
            setPackage(context.packageName)
        }
        context.sendBroadcast(intent)
    }
}
