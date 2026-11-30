package com.adulthub.tv.data.network

import coil3.request.Options
import coil3.toUri
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AccountScopedImageKeyerTest {

    private val options = mockk<Options>(relaxed = true)
    private val serverUrl = "https://adult-hub.example.org"
    private val artworkUrl = "$serverUrl/Items/1/Images/Primary?maxHeight=300"

    private fun keyer(account: String) = AccountScopedImageKeyer(
        accountKey = { account },
        // Artwork of the signed-in server is fetched with the session token.
        carriesCredentials = { url -> ImageTokenOriginPolicy.allows(url, listOf(serverUrl)) }
    )

    @Test
    fun `the same authenticated address gets a different key per account`() {
        val first = keyer("account-a").key(artworkUrl.toUri(), options)
        val second = keyer("account-b").key(artworkUrl.toUri(), options)

        assertEquals("account-a|$artworkUrl", first)
        assertNotEquals(first, second)
    }

    @Test
    fun `one account keeps one key for the same address`() {
        val keyer = keyer("account-a")

        assertEquals(
            keyer.key(artworkUrl.toUri(), options),
            keyer.key(artworkUrl.toUri(), options)
        )
    }

    @Test
    fun `an address that never carries the token keeps the shared key`() {
        val thirdParty = "https://cdn.example.net/thumb.jpg".toUri()

        assertNull(keyer("account-a").key(thirdParty, options))
    }

    @Test
    fun `a local resource keeps the shared key`() {
        assertNull(keyer("account-a").key("android.resource://com.adulthub.tv/drawable/poster".toUri(), options))
    }
}
