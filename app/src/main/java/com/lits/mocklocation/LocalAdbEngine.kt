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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * Pure-Kotlin built-in Local ADB & Developer Options Controller.
 * Implements AOSP 524-byte RSAPublicKey encoding + ADB CNXN/AUTH/STLS protocol
 * to automatically run `appops set <pkg> MOCK_LOCATION allow` and `pm grant <pkg> WRITE_SECURE_SETTINGS`.
 */
object LocalAdbEngine {

    const val ACTION_ADB_STATE_CHANGED = "com.lits.mocklocation.ACTION_ADB_STATE_CHANGED"
    private const val PREFS_NAME = "local_adb_prefs"
    private const val KEY_LAST_PORT = "last_connect_port"

    private const val CMD_CNXN = 0x4e584e43
    private const val CMD_AUTH = 0x48545541
    private const val CMD_OPEN = 0x4e45504f
    private const val CMD_OKAY = 0x59414b4f
    private const val CMD_WRTE = 0x45545257
    private const val CMD_CLSE = 0x45534c43
    private const val CMD_STLS = 0x534c5453

    private const val ADB_VERSION = 0x01000000
    private const val STLS_VERSION = 0x01000000
    private const val MAX_PAYLOAD = 4096
    private const val AUTH_TYPE_TOKEN = 1
    private const val AUTH_TYPE_SIGNATURE = 2
    private const val AUTH_TYPE_RSA_PUBLIC = 3

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var discoveredTcpPort: Int = -1
        private set

    @Volatile
    var discoveredTlsPort: Int = -1
        private set

    private var nsdManager: NsdManager? = null
    private var tcpDiscoveryListener: NsdManager.DiscoveryListener? = null
    private var tlsDiscoveryListener: NsdManager.DiscoveryListener? = null
    private var keyPair: KeyPair? = null
    private var selfSignedCert: X509Certificate? = null

    fun isDeveloperOptionsEnabled(context: Context): Boolean {
        return try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
        } catch (_: Exception) {
            false
        }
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

    fun ensureMockLocationAppSelected(context: Context) {
        val appCtx = context.applicationContext
        if (trySetMockLocationDirect(appCtx)) return
        scope.launch {
            if (executeBackgroundGrant(appCtx, null)) {
                notifyStateChanged(appCtx)
            }
        }
    }

    /**
     * Explicitly runs the built-in ADB engine to add this app as the Mock Location App
     * (`appops set com.lits.mocklocation MOCK_LOCATION allow`) and returns whether it succeeded.
     */
    suspend fun autoSetMockLocationApp(context: Context): Boolean = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        if (trySetMockLocationDirect(appCtx)) {
            notifyStateChanged(appCtx)
            return@withContext true
        }
        val granted = executeBackgroundGrant(appCtx, null)
        trySetMockLocationDirect(appCtx)
        val allowed = isSystemMockLocationAllowed(appCtx)
        if (granted || allowed) {
            notifyStateChanged(appCtx)
        }
        allowed
    }

    private fun trySetMockLocationDirect(context: Context): Boolean {
        if (isSystemMockLocationAllowed(context)) return true
        try {
            Settings.Secure.putInt(context.contentResolver, "mock_location", 1)
            Settings.Secure.putString(context.contentResolver, "mock_location_app", context.packageName)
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
        } catch (_: Exception) {}

        return isSystemMockLocationAllowed(context)
    }

    fun startDiscovery(context: Context) {
        val appCtx = context.applicationContext
        scope.launch {
            ensureKeyPairAndCert(appCtx)
            if (!isSystemMockLocationAllowed(appCtx)) {
                if (executeBackgroundGrant(appCtx, null)) {
                    notifyStateChanged(appCtx)
                }
            }
        }

        val mgr = appCtx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = mgr

        if (tcpDiscoveryListener == null) {
            tcpDiscoveryListener = createNsdListener(mgr) { port ->
                discoveredTcpPort = port
                scope.launch {
                    if (executeBackgroundGrant(appCtx, null)) {
                        notifyStateChanged(appCtx)
                    }
                }
            }
            try {
                mgr.discoverServices("_adb._tcp", NsdManager.PROTOCOL_DNS_SD, tcpDiscoveryListener)
            } catch (_: Exception) {
                tcpDiscoveryListener = null
            }
        }

        if (tlsDiscoveryListener == null) {
            tlsDiscoveryListener = createNsdListener(mgr) { port ->
                discoveredTlsPort = port
                scope.launch {
                    if (executeBackgroundGrant(appCtx, null)) {
                        notifyStateChanged(appCtx)
                    }
                }
            }
            try {
                mgr.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, tlsDiscoveryListener)
            } catch (_: Exception) {
                tlsDiscoveryListener = null
            }
        }
    }

    private fun createNsdListener(
        mgr: NsdManager,
        onPortFound: (Int) -> Unit
    ): NsdManager.DiscoveryListener {
        return object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String?) {}
            override fun onServiceFound(service: NsdServiceInfo?) {
                if (service == null) return
                try {
                    @Suppress("DEPRECATION")
                    mgr.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {}
                        override fun onServiceResolved(resolvedInfo: NsdServiceInfo?) {
                            val port = resolvedInfo?.port ?: return
                            if (port > 0) onPortFound(port)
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

    suspend fun toggleDeveloperOptionsInApp(context: Context, targetState: Int): Boolean = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val wantEnabled = (targetState == 1)

        if (tryDirectToggle(appCtx, targetState) && isDeveloperOptionsEnabled(appCtx) == wantEnabled) {
            trySetMockLocationDirect(appCtx)
            notifyStateChanged(appCtx)
            return@withContext true
        }

        executeBackgroundGrant(appCtx, targetState)
        tryDirectToggle(appCtx, targetState)
        trySetMockLocationDirect(appCtx)

        notifyStateChanged(appCtx)
        isDeveloperOptionsEnabled(appCtx) == wantEnabled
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
            append("appops set $pkg MOCK_LOCATION allow; ")
            append("pm grant $pkg android.permission.WRITE_SECURE_SETTINGS; ")
            append("settings put secure mock_location 1")
            if (targetState != null) {
                append("; settings put global development_settings_enabled $targetState")
                append("; settings put secure development_settings_enabled $targetState")
            }
        }

        // 1. Try process execution (su or sh)
        for (shell in listOf("su", "sh")) {
            try {
                val proc = Runtime.getRuntime().exec(arrayOf(shell, "-c", cmd))
                if (proc.waitFor() == 0) {
                    if (targetState != null) tryDirectToggle(context, targetState)
                    if (isSystemMockLocationAllowed(context)) return@withContext true
                }
            } catch (_: Exception) {}
        }

        // 2. Try built-in Local ADB client over discovered ports & port 5555
        val ports = linkedSetOf<Int>()
        if (discoveredTcpPort > 0) ports.add(discoveredTcpPort)
        if (discoveredTlsPort > 0) ports.add(discoveredTlsPort)
        val savedPort = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt(KEY_LAST_PORT, -1)
        if (savedPort > 0) ports.add(savedPort)
        ports.add(5555)

        val kp = ensureKeyPairAndCert(context)
        if (kp != null) {
            for (port in ports) {
                if (tryLocalAdbShell(kp, selfSignedCert, port, cmd)) {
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
    private fun ensureKeyPairAndCert(context: Context): KeyPair? {
        keyPair?.let { return it }
        return try {
            val privFile = File(context.filesDir, "adb_priv.key")
            val pubFile = File(context.filesDir, "adb_pub.key")
            val certFile = File(context.filesDir, "adb_cert.der")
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

            selfSignedCert = if (certFile.exists()) {
                val cf = CertificateFactory.getInstance("X.509")
                cf.generateCertificate(ByteArrayInputStream(certFile.readBytes())) as? X509Certificate
            } else {
                val generatedCert = generateSelfSignedX509Certificate(kp)
                if (generatedCert != null) {
                    certFile.writeBytes(generatedCert.encoded)
                }
                generatedCert
            }
            kp
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Connects to the local ADB daemon on 127.0.0.1:port, supports both legacy AUTH (with 524-byte AOSP RSAPublicKey)
     * and Android 11+ STLS (TLS 1.3 upgrade), and executes the shell command to set MOCK_LOCATION allow.
     */
    private fun tryLocalAdbShell(kp: KeyPair, cert: X509Certificate?, port: Int, command: String): Boolean {
        return try {
            Socket().use { rawSocket ->
                rawSocket.connect(InetSocketAddress("127.0.0.1", port), 1000)
                rawSocket.soTimeout = 4000
                var out = rawSocket.getOutputStream()
                var inp = rawSocket.getInputStream()

                val banner = "host::\u0000".toByteArray(Charsets.UTF_8)
                writeAdbPacket(out, CMD_CNXN, ADB_VERSION, MAX_PAYLOAD, banner)

                var msg = readAdbPacket(inp) ?: return false

                // Handle Android 11+ ADB-over-TLS upgrade (CMD_STLS)
                if (msg.command == CMD_STLS && cert != null) {
                    writeAdbPacket(out, CMD_STLS, STLS_VERSION, 0, ByteArray(0))
                    val sslSocket = wrapSocketInTls(rawSocket, kp.private, cert, port) ?: return false
                    out = sslSocket.outputStream
                    inp = sslSocket.inputStream
                    msg = readAdbPacket(inp) ?: return false
                }

                // Handle standard ADB RSA Token Authentication (CMD_AUTH)
                if (msg.command == CMD_AUTH && msg.arg0 == AUTH_TYPE_TOKEN) {
                    val sig = signAdbToken(kp, msg.payload)
                    writeAdbPacket(out, CMD_AUTH, AUTH_TYPE_SIGNATURE, 0, sig)
                    msg = readAdbPacket(inp) ?: return false
                    if (msg.command == CMD_AUTH) {
                        // Send genuine 524-byte AOSP RSAPublicKey struct so adbd shows the "Allow debugging?" prompt
                        val androidPubKey = encodeAndroidRsaPublicKey(kp.public as RSAPublicKey)
                        writeAdbPacket(out, CMD_AUTH, AUTH_TYPE_RSA_PUBLIC, 0, androidPubKey)
                        // Wait up to 15s for the user to tap "Allow" on the system debugging prompt
                        rawSocket.soTimeout = 15000
                        msg = readAdbPacket(inp) ?: return false
                    }
                }

                if (msg.command != CMD_CNXN) return false

                val shellPayload = "shell:$command\u0000".toByteArray(Charsets.UTF_8)
                writeAdbPacket(out, CMD_OPEN, 1, 0, shellPayload)

                var loops = 0
                while (loops < 12) {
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

    /**
     * Encodes a 2048-bit RSAPublicKey into AOSP's 524-byte binary RSAPublicKey struct (little-endian),
     * Base64-encoded with " mockgps@android\0" suffix as required by adbd.
     */
    private fun encodeAndroidRsaPublicKey(pubKey: RSAPublicKey): ByteArray {
        val modulus = pubKey.modulus
        val b32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = b32.subtract(modulus.mod(b32).modInverse(b32)).toLong()
        val r = BigInteger.ONE.shiftLeft(2048)
        val rr = r.multiply(r).mod(modulus)

        val buf = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(64) // ANDROID_PUBKEY_MODULUS_SIZE_WORDS (2048 / 32)
        buf.putInt(n0inv.toInt())
        buf.put(bigIntToLittleEndian256(modulus))
        buf.put(bigIntToLittleEndian256(rr))
        buf.putInt(pubKey.publicExponent.toInt())

        val b64 = Base64.encodeToString(buf.array(), Base64.NO_WRAP)
        return "$b64 mockgps@android\u0000".toByteArray(Charsets.UTF_8)
    }

    private fun bigIntToLittleEndian256(value: BigInteger): ByteArray {
        val be = value.toByteArray()
        val le = ByteArray(256)
        val start = if (be.size > 256 && be[0].toInt() == 0) 1 else 0
        val count = (be.size - start).coerceAtMost(256)
        for (i in 0 until count) {
            le[i] = be[be.size - 1 - i]
        }
        return le
    }

    private fun wrapSocketInTls(
        rawSocket: Socket,
        privateKey: PrivateKey,
        cert: X509Certificate,
        port: Int
    ): SSLSocket? {
        return try {
            val km = object : X509ExtendedKeyManager() {
                override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String = "adb"
                override fun getCertificateChain(alias: String?): Array<X509Certificate> = arrayOf(cert)
                override fun getPrivateKey(alias: String?): PrivateKey = privateKey
                override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> = arrayOf("adb")
                override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
                override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            }
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslContext = SSLContext.getInstance("TLSv1.3")
            sslContext.init(arrayOf<KeyManager>(km), arrayOf<TrustManager>(tm), SecureRandom())
            val sslSocket = sslContext.socketFactory.createSocket(rawSocket, "127.0.0.1", port, false) as SSLSocket
            sslSocket.enabledProtocols = arrayOf("TLSv1.3", "TLSv1.2")
            sslSocket.startHandshake()
            sslSocket
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Pure-Kotlin ASN.1 DER X.509v3 self-signed certificate generator (no BouncyCastle dependency).
     */
    private fun generateSelfSignedX509Certificate(kp: KeyPair): X509Certificate? {
        return try {
            // AlgorithmIdentifier: sha256WithRSAEncryption (1.2.840.113549.1.1.11) + NULL
            val sigAlgId = derSeq(
                byteArrayOf(0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x0b),
                byteArrayOf(0x05, 0x00)
            )
            // Name: CN=MockGPS
            val cnAttr = derSeq(
                byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03),
                derTag(0x0c, "MockGPS".toByteArray(Charsets.UTF_8))
            )
            val name = derSeq(derTag(0x31, cnAttr))
            // Validity: 2024-01-01 to 2036-01-01 UTCTime
            val validity = derSeq(
                derTag(0x17, "240101000000Z".toByteArray(Charsets.US_ASCII)),
                derTag(0x17, "360101000000Z".toByteArray(Charsets.US_ASCII))
            )
            val version = derTag(0xa0, byteArrayOf(0x02, 0x01, 0x02)) // v3
            val serial = byteArrayOf(0x02, 0x01, 0x01)

            val tbs = derSeq(
                version,
                serial,
                sigAlgId,
                name,
                validity,
                name,
                kp.public.encoded
            )

            val signer = Signature.getInstance("SHA256withRSA")
            signer.initSign(kp.private)
            signer.update(tbs)
            val sigBytes = signer.sign()
            val bitStringSig = derTag(0x03, ByteArray(1) + sigBytes)

            val certDer = derSeq(tbs, sigAlgId, bitStringSig)
            val cf = CertificateFactory.getInstance("X.509")
            cf.generateCertificate(ByteArrayInputStream(certDer)) as? X509Certificate
        } catch (_: Exception) {
            null
        }
    }

    private fun derSeq(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (it in items) out.write(it)
        return derTag(0x30, out.toByteArray())
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        if (len < 128) {
            out.write(len)
        } else if (len < 256) {
            out.write(0x81)
            out.write(len)
        } else {
            out.write(0x82)
            out.write((len shr 8) and 0xFF)
            out.write(len and 0xFF)
        }
        out.write(content)
        return out.toByteArray()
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
