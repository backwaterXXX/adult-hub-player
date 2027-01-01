package com.adulthub.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What this release may ask of the box.
 *
 * The recovery of a playback listens to the network, and a listener costs a permission. A declared
 * permission is invisible to the viewer until it is misused: it is granted at install, it survives
 * updates, and nothing in the code forces it to stay the size of the reason it was added for. So the
 * set is pinned against the release it grew from, and the spending of the new one is pinned against
 * the calls a player actually needs.
 */
class ReleasePermissionContractTest {

    private val permissionName = Regex("android\\.permission\\.[A-Z_]+")

    private val mainManifest = SourceContract.text("app", "src", "main", "AndroidManifest.xml")
    private val tvManifest = SourceContract.text("app", "src", "tv", "AndroidManifest.xml")
    private val mobileManifest = SourceContract.text("app", "src", "mobile", "AndroidManifest.xml")
    private val connectivitySource = SourceContract.text(
        "app",
        "src",
        "main",
        "java",
        "com",
        "adulthub",
        "tv",
        "player",
        "PlaybackConnectivitySource.kt"
    )
    private val recoveryCoordinator = SourceContract.text(
        "app",
        "src",
        "main",
        "java",
        "com",
        "adulthub",
        "tv",
        "player",
        "PlaybackRecoveryCoordinator.kt"
    )
    private val permissionHost = SourceContract.text(
        "app",
        "src",
        "main",
        "java",
        "com",
        "adulthub",
        "tv",
        "ui",
        "components",
        "LocalNetworkPermissionHost.kt"
    )

    @Test
    fun `the shipped release declares exactly the four permissions it can account for`() {
        assertEquals(
            "INTERNET carries the stream, ACCESS_NETWORK_STATE is spent on the recovery below, " +
                "REQUEST_INSTALL_PACKAGES on the update prompt and ACCESS_LOCAL_NETWORK on Android 17",
            setOf(
                "android.permission.INTERNET",
                "android.permission.ACCESS_NETWORK_STATE",
                "android.permission.REQUEST_INSTALL_PACKAGES",
                "android.permission.ACCESS_LOCAL_NETWORK"
            ),
            permissionName.findAll(mainManifest).map { it.value }.toSet()
        )
        assertEquals(4, SourceContract.occurrences(mainManifest, "<uses-permission android:name="))
    }

    @Test
    fun `neither flavour screen adds a permission of its own`() {
        // A recovery that is a television behaviour still costs nothing on the phone, because the
        // permission lives in the manifest the two builds share and nowhere else.
        assertEquals(0, SourceContract.occurrences(tvManifest, "uses-permission"))
        assertEquals(0, SourceContract.occurrences(mobileManifest, "uses-permission"))
    }

    @Test
    fun `the network state permission buys one callback and its retirement`() {
        assertEquals(
            "the default network is the one the stream runs over",
            1,
            SourceContract.occurrences(connectivitySource, "registerDefaultNetworkCallback(")
        )
        assertEquals(
            "a listener nobody retires outlives the playback it was there for",
            1,
            SourceContract.occurrences(connectivitySource, "unregisterNetworkCallback(")
        )
        // Anything past the default network would be a request for a particular kind of link, which is
        // what the survey and the cellular flags are for - and a player needs neither.
        for (unused in listOf("requestNetwork(", "NetworkRequest", "getNetworkInfo(")) {
            assertFalse("'$unused' would spend the permission on more than watching", connectivitySource.contains(unused))
        }
        // The retirement is spelled "un" then "register", so the boundary is what separates a second
        // registration from the one callback this release is allowed to ask for.
        assertEquals(
            "a bare registration would leave a listener nobody retires",
            0,
            Regex("\\bregisterNetworkCallback\\(").findAll(connectivitySource).count()
        )
        assertTrue(connectivitySource.contains("NET_CAPABILITY_INTERNET"))
    }

    @Test
    fun `no permission in this release is asked of the viewer at runtime`() {
        // A recovery must not stop a film with a dialog, so the state permission stays install-time and
        // the one runtime prompt in the app remains the local network question that predates it.
        for (source in listOf(connectivitySource, recoveryCoordinator)) {
            assertFalse(source.contains("ACCESS_NETWORK_STATE"))
            for (prompt in listOf("requestPermissions(", "ActivityResultContracts", "shouldShowRequestPermissionRationale")) {
                assertFalse("'$prompt' would interrupt playback", source.contains(prompt))
            }
        }
        assertEquals(1, SourceContract.occurrences(permissionHost, "ActivityResultContracts.RequestPermission()"))
        assertEquals(1, SourceContract.occurrences(permissionHost, "launcher.launch("))
    }
}
