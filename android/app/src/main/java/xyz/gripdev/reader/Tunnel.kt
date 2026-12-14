package xyz.gripdev.reader

/** iroh client to the hub, implemented in rust/reader-android. */
object Tunnel {
    val available: Boolean = runCatching { System.loadLibrary("reader_android") }.isSuccess

    @JvmStatic external fun start(keyPath: String): String
    @JvmStatic external fun call(hubId: String, relayUrl: String, requestJson: String, timeoutMs: Int): String
    @JvmStatic external fun verifyHub(hubId: String, nonce: String, sigHex: String): Boolean
    @JvmStatic external fun stop()
}
