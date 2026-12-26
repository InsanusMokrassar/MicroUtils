package dev.inmo.micro_utils.repos

/** Report the cached SharedPreferences cases independently of their uncached counterparts. */
class CachedAndroidKeyValueStoreTests : AndroidKeyValueStoreTests() {
    /** Enable the listener and in-memory copy used for lookups. */
    override val cacheValues = true
}
