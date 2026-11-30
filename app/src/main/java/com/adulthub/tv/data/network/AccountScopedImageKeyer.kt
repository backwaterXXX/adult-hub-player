package com.adulthub.tv.data.network

import coil3.Uri
import coil3.key.Keyer
import coil3.request.Options

/**
 * Keeps the cached pictures of one account apart from the pictures of another.
 *
 * The artwork of the signed-in server is fetched with the session token, so the
 * same address can answer with different bytes for two accounts. Coil keys its
 * memory and disk caches by the address alone, so without a namespace the next
 * account on a shared device could be shown a picture cached for the previous
 * one. Addresses that never carry the token keep the shared key: they are the
 * same picture for every account.
 *
 * Returning `null` for the other addresses leaves them to the built-in keyers.
 */
class AccountScopedImageKeyer(
    private val accountKey: () -> String,
    private val carriesCredentials: (String) -> Boolean
) : Keyer<Uri> {
    override fun key(data: Uri, options: Options): String? {
        val url = data.toString()
        if (!carriesCredentials(url)) return null
        return "${accountKey()}|$url"
    }
}
