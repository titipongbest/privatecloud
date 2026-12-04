package com.pocketcloud.client

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.UiScrollable
import androidx.test.uiautomator.UiSelector
import androidx.test.uiautomator.Until
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

/**
 * Real Two-App Cross-Process E2E Test on Android 14 Emulator:
 * Drives the REAL installed `com.pocketcloud.server` APK and the REAL `com.pocketcloud.client` APK
 * in two completely separate Android processes:
 *  1) Opens Server app -> picks real SAF folder `/Documents/PocketCloudE2E` -> starts ForegroundService
 *  2) Reads the real 6-digit PIN & 6-char Cloud ID (XXX-XXX) directly from Server app's screen
 *  3) Opens Client app -> proves Client AUTOMATICALLY DISCOVERS the running Server app!
 *  4) Connects via auto-discovered server + PIN -> proves real SAF file `hello_e2e.txt` is listed!
 *  5) Disconnects -> reconnects using ONLY the 6-char Cloud ID + PIN -> proves `hello_e2e.txt` is listed!
 */
@RunWith(AndroidJUnit4::class)
class TwoAppCrossProcessEmulatorTest {

    private val tag = "TwoAppE2E"
    private val serverPkg = "com.pocketcloud.server"
    private val clientPkg = "com.pocketcloud.client"

    private fun scrollFind(device: UiDevice, pattern: Pattern, maxSwipes: Int = 5): UiObject2? {
        device.wait(Until.findObject(By.text(pattern)), 2000)?.let { return it }
        val scrollable = UiScrollable(UiSelector().scrollable(true))
        repeat(maxSwipes) {
            runCatching { scrollable.scrollForward() }
            Thread.sleep(400)
            device.findObject(By.text(pattern))?.let { return it }
        }
        return null
    }

    private fun scrollFindText(device: UiDevice, exactText: String, maxSwipes: Int = 5): UiObject2? {
        device.wait(Until.findObject(By.text(exactText)), 2500)?.let { return it }
        val scrollable = UiScrollable(UiSelector().scrollable(true))
        repeat(maxSwipes) {
            runCatching { scrollable.scrollForward() }
            Thread.sleep(400)
            device.findObject(By.text(exactText))?.let { return it }
        }
        return null
    }

    private fun scrollToTop(device: UiDevice) {
        val scrollable = UiScrollable(UiSelector().scrollable(true))
        repeat(4) {
            runCatching { scrollable.scrollBackward() }
        }
        Thread.sleep(300)
    }

    @Test
    fun realServerAppAndClientAppDiscoverAndConnectEndToEnd() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)

        // Verify server-app APK is genuinely installed on the emulator (never silently skip!)
        val pkgCheck = device.executeShellCommand("pm path $serverPkg").trim()
        assertTrue(
            "com.pocketcloud.server APK must be installed before running 2-App E2E test! pm path=$pkgCheck",
            pkgCheck.contains("package:")
        )

        // Pre-grant runtime permissions so OS dialogs don't block UI automation
        device.executeShellCommand("pm grant $serverPkg android.permission.POST_NOTIFICATIONS")
        device.executeShellCommand("pm grant $serverPkg android.permission.NEARBY_WIFI_DEVICES")
        device.executeShellCommand("pm grant $clientPkg android.permission.NEARBY_WIFI_DEVICES")
        device.executeShellCommand("am force-stop $serverPkg")
        device.executeShellCommand("am force-stop $clientPkg")

        // 1. Launch REAL PocketCloud Server APK
        Log.i(tag, "Launching real PocketCloud Server APK...")
        val serverLaunchOut = device.executeShellCommand("am start -W -n $serverPkg/.MainActivity")
        Log.i(tag, "Server launch: $serverLaunchOut")
        assertTrue(
            "PocketCloud Server did not open",
            device.wait(Until.hasObject(By.text("PocketCloud Server")), 12_000)
        )

        // 2. Pick real SAF folder /Documents/PocketCloudE2E
        val pickFolderBtn = device.wait(Until.findObject(By.text("เลือกโฟลเดอร์เพื่อเริ่มใช้งาน")), 5_000)
            ?: device.findObject(By.text("เลือกโฟลเดอร์ในเครื่อง"))
        if (pickFolderBtn != null) {
            Log.i(tag, "Opening Android SAF folder picker...")
            pickFolderBtn.click()
            device.wait(Until.hasObject(By.text(Pattern.compile("(?i)use this folder|documents"))), 10_000)
            Thread.sleep(1000)

            device.findObject(By.text("Documents"))?.let {
                it.click()
                Thread.sleep(1200)
            }
            device.findObject(By.text("PocketCloudE2E"))?.let {
                it.click()
                Thread.sleep(1200)
            }

            val useFolderBtn = device.wait(
                Until.findObject(By.text(Pattern.compile("(?i)use this folder"))),
                6_000
            )
            assertNotNull("Could not find 'USE THIS FOLDER' in Android SAF picker", useFolderBtn)
            useFolderBtn!!.click()

            val allowBtn = device.wait(
                Until.findObject(By.text(Pattern.compile("(?i)allow"))),
                6_000
            )
            assertNotNull("Could not find 'ALLOW' in Android SAF confirmation", allowBtn)
            allowBtn!!.click()

            assertTrue(
                "Did not return to PocketCloud Server after SAF pick",
                device.wait(Until.hasObject(By.text("PocketCloud Server")), 10_000)
            )
        }

        // 3. Tap "เปิดคลาวด์เซิร์ฟเวอร์"
        val startBtn = device.wait(Until.findObject(By.text("เปิดคลาวด์เซิร์ฟเวอร์")), 8_000)
        assertNotNull("Start Server button did not appear after SAF folder selection", startBtn)
        startBtn!!.click()

        assertTrue(
            "PocketCloud Server did not come online",
            device.wait(Until.hasObject(By.text("เซิร์ฟเวอร์ออนไลน์")), 12_000)
        )
        assertTrue(
            "Server self-diagnostics did not pass",
            device.wait(Until.hasObject(By.textContains("ตรวจสอบตัวเองผ่าน")), 10_000)
        )

        // Scroll to Connection Info Card and read real PIN and Cloud ID off Server's screen
        val cloudIdNode = scrollFind(device, Pattern.compile("^[A-Z0-9]{3}-[A-Z0-9]{3}$"))
        assertNotNull("Could not read Cloud ID (XXX-XXX) from PocketCloud Server screen", cloudIdNode)
        val realCloudId = cloudIdNode!!.text.trim()

        val pinNode = scrollFind(device, Pattern.compile("^\\d{6}$"))
        assertNotNull("Could not read 6-digit PIN from PocketCloud Server screen", pinNode)
        val realPin = pinNode!!.text.trim()
        Log.i(tag, "Server ONLINE! Read realCloudId=$realCloudId, realPin=$realPin")

        // Give Cloud ID signaling a moment to finish connecting to public WSS broker
        device.wait(Until.hasObject(By.text("ออนไลน์ (Wi-Fi/4G/5G)")), 8_000)

        // 4. Switch to REAL PocketCloud Client APK (completely separate Android process!)
        Log.i(tag, "Launching real PocketCloud Client APK...")
        val clientLaunchOut = device.executeShellCommand("am start -W -n $clientPkg/.MainActivity")
        Log.i(tag, "Client launch: $clientLaunchOut")

        assertTrue(
            "PocketCloud Client did not open",
            device.wait(Until.hasObject(By.text("PocketCloud Client")), 12_000)
        )

        // 5. PROOF #1: Client AUTOMATICALLY DISCOVERS the running Server APK!
        var discoveredSelectBtn: UiObject2? = null
        val deadline = System.currentTimeMillis() + 20_000L
        while (System.currentTimeMillis() < deadline) {
            discoveredSelectBtn = scrollFindText(device, "เลือก", maxSwipes = 2)
            if (discoveredSelectBtn != null) break
            Thread.sleep(1000)
        }
        assertNotNull(
            "PocketCloud Client FAILED to auto-discover running PocketCloud Server app!",
            discoveredSelectBtn
        )
        Log.i(tag, "SUCCESS: Client auto-discovered running Server app!")

        // Tap discovered server card to fill address
        discoveredSelectBtn!!.click()
        Thread.sleep(500)
        scrollToTop(device)

        // Enter the real 6-digit PIN read from Server app
        val editTexts = device.findObjects(By.clazz("android.widget.EditText"))
        assertTrue("Expected address and PIN EditText fields", editTexts.size >= 2)
        editTexts[1].click()
        editTexts[1].text = realPin
        device.pressBack()
        Thread.sleep(300)

        val connectBtn = scrollFindText(device, "เชื่อมต่อคลาวด์", maxSwipes = 2)
        assertNotNull("Connect button not found", connectBtn)
        connectBtn!!.click()

        // 6. PROOF #2: Client connects to Server and lists real file `hello_e2e.txt` from SAF!
        assertTrue(
            "Client connected to Server but did not display hello_e2e.txt from shared SAF folder!",
            device.wait(Until.hasObject(By.text("hello_e2e.txt")), 15_000)
        )
        Log.i(tag, "SUCCESS: Client connected via auto-discovery and listed hello_e2e.txt!")

        // 7. PROOF #3: Disconnect and reconnect using ONLY 6-char Cloud ID + PIN!
        val logoutBtn = device.wait(Until.findObject(By.desc("ตัดการเชื่อมต่อ")), 5_000)
        assertNotNull("Disconnect button not found", logoutBtn)
        logoutBtn.click()

        assertTrue(
            "Did not return to ConnectScreen after disconnect",
            device.wait(Until.hasObject(By.text("เชื่อมต่อคลาวด์")), 8_000)
        )
        scrollToTop(device)

        val fieldsAgain = device.findObjects(By.clazz("android.widget.EditText"))
        assertTrue(fieldsAgain.size >= 2)
        fieldsAgain[0].click()
        fieldsAgain[0].text = realCloudId
        fieldsAgain[1].click()
        fieldsAgain[1].text = realPin
        device.pressBack()
        Thread.sleep(300)

        scrollFindText(device, "เชื่อมต่อคลาวด์", maxSwipes = 2)!!.click()

        assertTrue(
            "Client FAILED to connect via 6-char Cloud ID ($realCloudId) to Server app!",
            device.wait(Until.hasObject(By.text("hello_e2e.txt")), 20_000)
        )
        Log.i(tag, "SUCCESS: Client connected via Cloud ID ($realCloudId) and listed hello_e2e.txt!")

        device.executeShellCommand("am force-stop $serverPkg")
    }
}
