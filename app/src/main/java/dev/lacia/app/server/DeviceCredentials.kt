package dev.lacia.app.server

import android.content.Context
import dev.lacia.core.router.X25519Math

/**
 * This device's hosted-server credential, exactly what SERVER_API_DOC.md §1 tells the phone
 * to keep after pairing: the deployment it belongs to, the long-lived device token (the
 * credential itself — treat it like a key), and the two Layer B halves from `layerB.pub`.
 *
 * The Layer **B** private key stays in the app's private storage rather than the Android
 * Keystore for one honest reason: the Keystore cannot hold a raw X25519 scalar below API 33
 * (and nothing this protocol version does on the phone needs agreement under it — the server
 * seals episode artifacts *to* the public half, and this client never opens them). Migrating
 * it into Keystore-backed storage is the follow-up once Phase 1 makes artifact reading real.
 *
 * The Layer **A** halves live on the server: only the server's public half is kept here, and
 * it turns on the envelope for gateway and decide calls.
 */
class DeviceCredentials(context: Context) {

    private val preferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** E.g. https://lacia.canton.graphics — the host this device was paired against. */
    var serverUrl: String
        get() = preferences.getString(KEY_SERVER_URL, "") ?: ""
        private set(value) = preferences.edit().putString(KEY_SERVER_URL, value).apply()

    /** `lt_…`, long-lived, revocable from the dashboard; there is no refresh flow. */
    var deviceToken: String
        get() = preferences.getString(KEY_DEVICE_TOKEN, "") ?: ""
        private set(value) = preferences.edit().putString(KEY_DEVICE_TOKEN, value).apply()

    var deviceId: Long
        get() = preferences.getLong(KEY_DEVICE_ID, -1L)
        private set(value) = preferences.edit().putLong(KEY_DEVICE_ID, value).apply()

    var deviceName: String
        get() = preferences.getString(KEY_DEVICE_NAME, "") ?: ""
        private set(value) = preferences.edit().putString(KEY_DEVICE_NAME, value).apply()

    /** The email of the account that issued this device's pairing code, for display only. */
    var accountEmail: String
        get() = preferences.getString(KEY_ACCOUNT_EMAIL, "") ?: ""
        private set(value) = preferences.edit().putString(KEY_ACCOUNT_EMAIL, value).apply()

    /** The server's Layer A public key, base64url without padding; empty means TLS-only mode. */
    var layerAPublicBase64Url: String
        get() = preferences.getString(KEY_LAYER_A, "") ?: ""
        private set(value) = preferences.edit().putString(KEY_LAYER_A, value).apply()

    /** This device's Layer B private scalar, base64url; never uploaded, never displayed. */
    var layerBPrivateBase64Url: String
        get() = preferences.getString(KEY_LAYER_B_PRIVATE, "") ?: ""
        private set(value) = preferences.edit().putString(KEY_LAYER_B_PRIVATE, value).apply()

    val serverUrlOrDefault: String
        get() = serverUrl.ifBlank { OFFICIAL_URL }

    val isPaired: Boolean
        get() = deviceToken.isNotBlank() && serverUrl.isNotBlank()

    /** Returns the Layer B public half to send in `layerB.pub`, generating the pair once. */
    fun ensureLayerBKeyPair(): String {
        if (layerBPrivateBase64Url.isNotBlank()) {
            val privateRaw = X25519Math.decodeBase64Url(layerBPrivateBase64Url)
            if (privateRaw.size == 32) return X25519Math.base64Url(X25519Math.publicFromPrivate(privateRaw))
        }
        val (privateRaw, publicRaw) = X25519Math.newKeyPair()
        layerBPrivateBase64Url = X25519Math.base64Url(privateRaw)
        return X25519Math.base64Url(publicRaw)
    }

    fun save(
        serverUrl: String,
        deviceId: Long,
        deviceToken: String,
        deviceName: String,
        accountEmail: String?,
        layerAPublicBase64Url: String,
    ) {
        this.serverUrl = serverUrl
        this.deviceId = deviceId
        this.deviceToken = deviceToken
        this.deviceName = deviceName
        this.accountEmail = accountEmail.orEmpty()
        this.layerAPublicBase64Url = layerAPublicBase64Url
    }

    fun clear() {
        preferences.edit().clear().apply()
    }

    /** The plain client the agent loop uses when this device is paired. */
    // The server's own model call waits up to 180 s before giving up; a client that cuts
    // earlier turns a slow-but-valid reasoning reply into SocketTimeoutException (seen on
    // two sweep tasks: SimpleCalendarEventOnDateAtTime, SystemWifiTurnOff).
    fun gatewayClient(timeoutMs: Int = 200_000): dev.lacia.core.router.HostedLlmClient =
        dev.lacia.core.router.HostedLlmClient(
            serverUrlOrDefault,
            deviceToken,
            layerAPublicRaw(),
            timeoutMs,
        )

    /** The Layer A public key as raw bytes, or null for a TLS-only deployment. */
    fun layerAPublicRaw(): ByteArray? =
        layerAPublicBase64Url.takeIf { it.isNotBlank() }
            ?.let { X25519Math.decodeBase64Url(it) }
            ?.takeIf { it.size == 32 }

    companion object {
        private const val FILE = "lacia.device"
        private const val KEY_SERVER_URL = "server-url"
        private const val KEY_DEVICE_TOKEN = "device-token"
        private const val KEY_DEVICE_ID = "device-id"
        private const val KEY_DEVICE_NAME = "device-name"
        private const val KEY_ACCOUNT_EMAIL = "account-email"
        private const val KEY_LAYER_A = "layer-a-pub"
        private const val KEY_LAYER_B_PRIVATE = "layer-b-private"

        /** SERVER_API_DOC.md's live deployment; the official server's address. */
        const val OFFICIAL_URL = "https://lacia.canton.graphics"
    }
}
