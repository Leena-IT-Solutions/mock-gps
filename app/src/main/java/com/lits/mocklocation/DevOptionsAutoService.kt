package com.lits.mocklocation

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class DevOptionsAutoService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var lastPairedCode: String? = null
    private var isPairingInProgress = false
    private var scrollAttempts = 0
    private var clickedWirelessDebuggingItem = false
    private var clickedPairWithCodeItem = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this

        val target = pendingTargetState
        if (target != null) {
            handler.postDelayed({
                requestAutoToggle(this, target)
            }, 250)
        } else if (returnToAppOnConnect) {
            returnToAppOnConnect = false
            returnToMainActivity()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val root = rootInActiveWindow ?: return
        val pkg = event?.packageName?.toString() ?: root.packageName?.toString() ?: ""
        if (!pkg.contains("settings", ignoreCase = true)) return

        // 1. Always check if the 6-digit Wireless Debugging pairing code dialog is on screen
        if (tryAutoPairFromScreenNodes(root)) {
            return
        }

        val target = pendingTargetState ?: return
        val elapsed = System.currentTimeMillis() - pendingStartTimestamp
        if (elapsed > 12000L) {
            pendingTargetState = null
            return
        }

        // If WRITE_SECURE_SETTINGS was just granted by auto-pair, toggle directly in 0ms and return!
        if (LocalAdbEngine.hasWriteSecureSettings(this)) {
            LocalAdbEngine.tryDirectToggle(this, target)
            finishAutoToggleAndReturn(target)
            return
        }

        // 2. If auto-pair mode is active (Wi-Fi connected & not yet self-granted) and elapsed < 6s,
        // automatically navigate Wireless Debugging -> Pair device with pairing code -> read code & port!
        if (autoPairMode && elapsed < 6500L) {
            if (driveAutomatedWirelessPairing(root)) {
                return
            }
        }

        // 3. Direct Master Switch Toggle inside Developer Options
        val currentDevState = isDeveloperOptionsEnabled(this)
        if (currentDevState == (target == 1) && hasClickedMasterSwitch) {
            finishAutoToggleAndReturn(target)
            return
        }

        if (target == 1 && hasClickedMasterSwitch) {
            if (clickConfirmationDialogIfPresent(root)) {
                handler.postDelayed({
                    if (isDeveloperOptionsEnabled(this)) {
                        finishAutoToggleAndReturn(target)
                    }
                }, 200)
                return
            }
        }

        val toggled = findAndToggleMasterSwitch(root, target == 1)
        if (toggled) {
            hasClickedMasterSwitch = true
            handler.postDelayed({
                val rootNow = rootInActiveWindow
                if (target == 1 && rootNow != null) {
                    clickConfirmationDialogIfPresent(rootNow)
                }
                if (isDeveloperOptionsEnabled(this) == (target == 1)) {
                    finishAutoToggleAndReturn(target)
                }
            }, 250)
        }
    }

    private fun driveAutomatedWirelessPairing(root: AccessibilityNodeInfo): Boolean {
        if (isPairingInProgress) return true

        // Handle "Allow wireless debugging on this network?" dialog automatically
        val allowDialogNodes = root.findAccessibilityNodeInfosByText("Allow wireless debugging")
        if (!allowDialogNodes.isNullOrEmpty()) {
            clickConfirmationDialogIfPresent(root)
            return true
        }

        // Check if we are already on the Wireless Debugging screen where "Pair device with pairing code" exists
        val pairWithCodeNodes = root.findAccessibilityNodeInfosByText("Pair device with pairing code")
        if (!pairWithCodeNodes.isNullOrEmpty()) {
            // Make sure Wireless Debugging top switch is ON
            findAndToggleMasterSwitch(root, true)
            if (!clickedPairWithCodeItem) {
                for (n in pairWithCodeNodes) {
                    if (clickNodeOrParent(n)) {
                        clickedPairWithCodeItem = true
                        return true
                    }
                }
            }
            return true
        }

        // Otherwise we are on the Developer Options main list: ensure Dev Options is ON first
        if (!isDeveloperOptionsEnabled(this)) {
            findAndToggleMasterSwitch(root, true)
            clickConfirmationDialogIfPresent(root)
            return true
        }

        // Look for "Wireless debugging" item in the list
        val wirelessNodes = root.findAccessibilityNodeInfosByText("Wireless debugging")
        if (!wirelessNodes.isNullOrEmpty() && !clickedWirelessDebuggingItem) {
            for (n in wirelessNodes) {
                val txt = n.text?.toString()?.trim() ?: ""
                if (txt.equals("Wireless debugging", ignoreCase = true) && clickNodeOrParent(n)) {
                    clickedWirelessDebuggingItem = true
                    return true
                }
            }
        }

        // Scroll down to find "Wireless debugging" (up to 4 scrolls, else fall back to direct switch toggle)
        if (!clickedWirelessDebuggingItem && scrollAttempts < 4) {
            val scrollable = findScrollableNode(root)
            if (scrollable != null) {
                scrollAttempts++
                scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                return true
            }
        }

        autoPairMode = false
        return false
    }

    private fun findScrollableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            val found = findScrollableNode(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    private fun tryAutoPairFromScreenNodes(root: AccessibilityNodeInfo): Boolean {
        if (isPairingInProgress) return true
        val allTexts = mutableListOf<String>()
        collectTexts(root, allTexts)
        if (allTexts.isEmpty()) return false

        var sixDigitCode: String? = null
        var extractedPort: Int? = null
        val codeRegex = Regex("^\\d{6}$")
        val ipPortRegex = Regex("(?:\\d{1,3}\\.){3}\\d{1,3}:(\\d{4,5})")

        for (t in allTexts) {
            val trimmed = t.trim()
            if (sixDigitCode == null && codeRegex.matches(trimmed)) {
                sixDigitCode = trimmed
            }
            if (extractedPort == null) {
                val m = ipPortRegex.find(trimmed)
                if (m != null) {
                    extractedPort = m.groupValues[1].toIntOrNull()
                }
            }
        }

        val code = sixDigitCode ?: return false
        val port = extractedPort ?: LocalAdbEngine.discoveredPairingPort.takeIf { it > 0 } ?: return false
        if (code == lastPairedCode) return true
        lastPairedCode = code
        isPairingInProgress = true

        val target = pendingTargetState
        CoroutineScope(Dispatchers.Main).launch {
            val (ok, _) = LocalAdbEngine.pairAndExecute(applicationContext, code, port, target)
            isPairingInProgress = false
            if (ok) {
                if (target != null) {
                    LocalAdbEngine.tryDirectToggle(applicationContext, target)
                    finishAutoToggleAndReturn(target)
                } else {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    returnToMainActivity()
                }
            }
        }
        return true
    }

    private fun collectTexts(node: AccessibilityNodeInfo?, out: MutableList<String>) {
        if (node == null) return
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        for (i in 0 until node.childCount) {
            collectTexts(node.getChild(i), out)
        }
    }

    private fun clickConfirmationDialogIfPresent(root: AccessibilityNodeInfo): Boolean {
        val buttonIds = listOf("android:id/button1", "com.android.settings:id/button1")
        for (id in buttonIds) {
            val nodes = root.findAccessibilityNodeInfosByViewId(id)
            if (!nodes.isNullOrEmpty()) {
                for (n in nodes) {
                    if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return true
                    }
                }
            }
        }
        val positiveLabels = listOf("OK", "Allow", "Turn on", "Enable", "Yes")
        for (label in positiveLabels) {
            val nodes = root.findAccessibilityNodeInfosByText(label)
            if (!nodes.isNullOrEmpty()) {
                for (n in nodes) {
                    val text = n.text?.toString()?.trim() ?: ""
                    if (text.equals(label, ignoreCase = true) && clickNodeOrParent(n)) {
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun findAndToggleMasterSwitch(root: AccessibilityNodeInfo, wantEnabled: Boolean): Boolean {
        val masterSwitchIds = listOf(
            "com.android.settings:id/switch_bar",
            "com.android.settings:id/main_switch_bar",
            "com.android.settings:id/switch_widget",
            "android:id/switch_widget"
        )
        for (id in masterSwitchIds) {
            val matches = root.findAccessibilityNodeInfosByViewId(id)
            if (!matches.isNullOrEmpty()) {
                val topMatch = matches.minByOrNull {
                    val r = Rect()
                    it.getBoundsInScreen(r)
                    r.top
                }
                if (topMatch != null) {
                    val checkable = findCheckableInSubtree(topMatch) ?: topMatch
                    if (checkable.isCheckable && checkable.isChecked == wantEnabled) {
                        return true
                    }
                    if (clickNodeOrParent(topMatch) || clickNodeOrParent(checkable)) {
                        return true
                    }
                }
            }
        }

        val labelMatches = root.findAccessibilityNodeInfosByText("Use developer options")
        if (!labelMatches.isNullOrEmpty()) {
            for (labelNode in labelMatches) {
                val rowParent = labelNode.parent
                val checkable = findCheckableInSubtree(rowParent) ?: findCheckableInSubtree(rowParent?.parent)
                if (checkable != null && checkable.isChecked == wantEnabled) {
                    return true
                }
                if (clickNodeOrParent(labelNode) || (checkable != null && clickNodeOrParent(checkable))) {
                    return true
                }
            }
        }

        val allSwitches = mutableListOf<AccessibilityNodeInfo>()
        collectSwitchNodes(root, allSwitches)
        val topSwitch = allSwitches
            .filter { node ->
                val r = Rect()
                node.getBoundsInScreen(r)
                r.top in 1..900
            }
            .minByOrNull { node ->
                val r = Rect()
                node.getBoundsInScreen(r)
                r.top
            }

        if (topSwitch != null) {
            if (topSwitch.isChecked == wantEnabled) {
                return true
            }
            if (clickNodeOrParent(topSwitch)) {
                return true
            }
        }

        return false
    }

    private fun findCheckableInSubtree(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isCheckable) return node
        for (i in 0 until node.childCount) {
            val found = findCheckableInSubtree(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    private fun collectSwitchNodes(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null) return
        val cls = node.className?.toString() ?: ""
        if (node.isCheckable && (cls.contains("Switch", ignoreCase = true) || cls.contains("CompoundButton", ignoreCase = true) || cls.contains("Toggle", ignoreCase = true))) {
            out.add(node)
        }
        for (i in 0 until node.childCount) {
            collectSwitchNodes(node.getChild(i), out)
        }
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo?): Boolean {
        var curr = node
        var depth = 0
        while (curr != null && depth < 5) {
            if (curr.isClickable && curr.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            curr = curr.parent
            depth++
        }
        return false
    }

    private fun finishAutoToggleAndReturn(target: Int) {
        pendingTargetState = null
        hasClickedMasterSwitch = false
        autoPairMode = false
        val stateLabel = if (target == 1) "ON" else "OFF"

        performGlobalAction(GLOBAL_ACTION_BACK)
        returnToMainActivity()

        handler.postDelayed({
            Toast.makeText(applicationContext, "✅ Developer Options turned $stateLabel", Toast.LENGTH_SHORT).show()
            val intent = Intent(LocalAdbEngine.ACTION_ADB_STATE_CHANGED).apply {
                setPackage(packageName)
            }
            sendBroadcast(intent)
        }, 150)
    }

    private fun returnToMainActivity() {
        try {
            val intent = Intent(applicationContext, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(intent)
        } catch (_: Exception) {}
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: DevOptionsAutoService? = null
            private set

        @Volatile
        var pendingTargetState: Int? = null

        @Volatile
        var pendingStartTimestamp: Long = 0L

        @Volatile
        var hasClickedMasterSwitch: Boolean = false

        @Volatile
        var autoPairMode: Boolean = false

        @Volatile
        var returnToAppOnConnect: Boolean = false

        fun isDeveloperOptionsEnabled(context: Context): Boolean {
            return try {
                Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
            } catch (_: Exception) {
                false
            }
        }

        private fun isWifiConnected(context: Context): Boolean {
            return try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
                val net = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(net) ?: return false
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            } catch (_: Exception) {
                false
            }
        }

        fun isServiceEnabled(context: Context): Boolean {
            if (instance != null) return true
            val expectedComponent = ComponentName(context, DevOptionsAutoService::class.java)
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabledServices.split(':')
                .mapNotNull { ComponentName.unflattenFromString(it) }
                .any { it == expectedComponent }
        }

        fun requestAutoToggle(context: Context, targetState: Int) {
            pendingTargetState = targetState
            pendingStartTimestamp = System.currentTimeMillis()
            hasClickedMasterSwitch = false
            instance?.scrollAttempts = 0
            instance?.clickedWirelessDebuggingItem = false
            instance?.clickedPairWithCodeItem = false

            // Auto-pair Wireless Debugging first if Wi-Fi is connected and WRITE_SECURE_SETTINGS isn't granted yet
            autoPairMode = !LocalAdbEngine.hasWriteSecureSettings(context) && isWifiConnected(context) && isDeveloperOptionsEnabled(context)

            try {
                val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                }
                context.startActivity(intent)
            } catch (e: Exception) {
                pendingTargetState = null
                Toast.makeText(context, "Unable to toggle Developer Options: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
