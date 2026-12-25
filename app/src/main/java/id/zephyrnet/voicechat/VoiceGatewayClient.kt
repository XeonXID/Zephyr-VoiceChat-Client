
package id.zephyrnet.voicechat

import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class VoiceGatewayClient(
    private val onStatus: (String) -> Unit,
    private val onPaired: (player: String, sessionToken: String?) -> Unit,
    private val onAudioOut: (pcm: ByteArray, gain: Double) -> Unit,
    private val onDisconnected: () -> Unit
) {
    companion object {
        const val GATEWAY_URL = "wss://voice.zephyrnet.my.id/voice"

        private const val TAG = "ZephyrGateway"
        private const val MAX_BUFFERED_BYTES = 512L * 1024L
    }

    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val handler = Handler(Looper.getMainLooper())
    private val connected = AtomicBoolean(false)

    @Volatile private var socket: WebSocket? = null
    @Volatile private var manuallyClosed = false
    @Volatile private var pairCode: String? = null
    @Volatile private var resumeToken: String? = null
    @Volatile private var connectionId = 0L
    @Volatile private var retryAttempt = 0
    @Volatile private var reconnectTask: Runnable? = null
    @Volatile private var sessionEstablished = false

    @Synchronized
    fun connectAndPair(code: String, token: String? = null) {
        val normalized = code.trim()
            .uppercase()
            .filter { it.isLetterOrDigit() }

        val cleanToken = token?.takeIf { it.isNotBlank() }

        if (cleanToken == null && normalized.length < 6) {
            status("Masukkan kode pairing dari Minecraft")
            return
        }

        manuallyClosed = false
        retryAttempt = 0
        cancelReconnect()

        pairCode = normalized.takeIf { it.isNotBlank() }
        resumeToken = cleanToken

        // A resumed session is not considered established until the
        // Gateway confirms browser_paired again.
        sessionEstablished = false

        openSocket()
    }

    @Synchronized
    private fun openSocket() {
        if (manuallyClosed) return

        connectionId++
        val id = connectionId

        val old = socket
        socket = null
        connected.set(false)
        old?.cancel()

        status("Menghubungkan ke Gateway…")

        val listener = object : WebSocketListener() {

            private fun isCurrent(): Boolean {
                return connectionId == id && !manuallyClosed
            }

            override fun onOpen(
                webSocket: WebSocket,
                response: Response
            ) {
                if (!isCurrent()) {
                    webSocket.cancel()
                    return
                }

                socket = webSocket
                connected.set(true)

                val token = resumeToken

                val message = if (!token.isNullOrBlank()) {
                    JSONObject()
                        .put("type", "browser_resume")
                        .put("token", token)
                } else {
                    JSONObject()
                        .put("type", "browser_pair")
                        .put("code", pairCode ?: "")
                }

                if (!webSocket.send(message.toString())) {
                    terminalFailure("Gagal mengirim pesan pairing")
                } else {
                    status("Gateway terhubung · memvalidasi sesi…")
                }
            }

            override fun onMessage(
                webSocket: WebSocket,
                text: String
            ) {
                if (!isCurrent()) return

                try {
                    val msg = JSONObject(text)

                    when (msg.optString("type")) {

                        "browser_paired" -> {
                            sessionEstablished = true
                            retryAttempt = 0

                            val player = msg.optString(
                                "player",
                                "Minecraft Player"
                            )

                            val token = msg.optString("sessionToken")
                                .takeIf { it.isNotBlank() }

                            if (token != null) {
                                resumeToken = token
                            }

                            main {
                                onPaired(player, token ?: resumeToken)
                            }

                            status(
                                if (msg.optBoolean("resumed")) {
                                    "Sesi Minecraft berhasil dipulihkan"
                                } else {
                                    "Berhasil terhubung ke Minecraft"
                                }
                            )
                        }

                        "pair_failed" -> {
                            terminalFailure(
                                "Pairing gagal: ${
                                    msg.optString("reason", "unknown")
                                }"
                            )
                        }

                        "resume_failed" -> {
                            // The Gateway rejected the saved token.
                            // The user must create a fresh pairing code.
                            resumeToken = null
                            sessionEstablished = false

                            terminalFailure(
                                "Sesi tidak dapat dipulihkan: ${
                                    msg.optString("reason", "unknown")
                                }. Pair ulang diperlukan."
                            )
                        }

                        "voice_policy" -> {
                            status(
                                "Terhubung · voice range ${
                                    msg.optInt("distance")
                                } blocks"
                            )
                        }

                        "audio_out" -> {
                            if (
                                msg.optString("codec") != "pcm_s16le" ||
                                msg.optInt("sampleRate") != 48000 ||
                                msg.optInt("channels") != 1
                            ) return

                            val encoded = msg.optString("pcm")

                            if (
                                encoded.isBlank() ||
                                encoded.length > 512 * 1024
                            ) return

                            val pcm = Base64.decode(
                                encoded,
                                Base64.DEFAULT
                            )

                            if (
                                pcm.isNotEmpty() &&
                                pcm.size % 2 == 0
                            ) {
                                val gain = msg.optDouble("gain", 1.0)

                                onAudioOut(pcm, gain)
                            }
                        }

                        "browser_left" -> {
                            sessionEstablished = false
                            status("Minecraft mengakhiri sesi")

                            main {
                                onDisconnected()
                            }
                        }

                        "error" -> {
                            status(
                                "Gateway error: ${
                                    msg.optString("message", "Unknown error")
                                }"
                            )
                        }

                        "minecraft_accounts" -> {
                            status("Daftar akun Minecraft diterima")
                        }
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "Invalid Gateway JSON", t)
                }
            }

            override fun onClosed(
                webSocket: WebSocket,
                code: Int,
                reason: String
            ) {
                if (!isCurrent()) return

                connected.set(false)
                socket = null

                main {
                    onDisconnected()
                }

                if (sessionEstablished) {
                    status("Gateway terputus · mencoba sambung ulang")
                    scheduleReconnect(id)
                } else {
                    terminalFailure(
                        "Koneksi ditutup sebelum pairing berhasil"
                    )
                }
            }

            override fun onFailure(
                webSocket: WebSocket,
                t: Throwable,
                response: Response?
            ) {
                if (!isCurrent()) return

                connected.set(false)
                socket = null

                val detail = response?.let {
                    "HTTP ${it.code} ${it.message}"
                } ?: (t.message ?: "network error")

                Log.e(TAG, "WebSocket failure: $detail", t)

                main {
                    onDisconnected()
                }

                if (sessionEstablished) {
                    status(
                        "Koneksi gagal: $detail · mencoba sambung ulang"
                    )
                    scheduleReconnect(id)
                } else {
                    terminalFailure("Koneksi gagal: $detail")
                }
            }
        }

        socket = http.newWebSocket(
            Request.Builder()
                .url(GATEWAY_URL)
                .build(),
            listener
        )
    }

    @Synchronized
    private fun terminalFailure(message: String) {
        if (manuallyClosed) return

        manuallyClosed = true
        sessionEstablished = false
        connected.set(false)

        connectionId++
        cancelReconnect()

        val old = socket
        socket = null
        old?.close(1000, "Connection failed")

        main {
            onDisconnected()
        }

        status(message)
    }

    @Synchronized
    private fun scheduleReconnect(failedId: Long) {
        if (manuallyClosed || !sessionEstablished) return
        if (connectionId != failedId || reconnectTask != null) return

        val delay = (1000L shl retryAttempt.coerceAtMost(5))
            .coerceAtMost(30000L)

        retryAttempt++

        val task = Runnable {
            synchronized(this) {
                reconnectTask = null

                if (
                    manuallyClosed ||
                    !sessionEstablished ||
                    connectionId != failedId
                ) {
                    return@synchronized
                }

                openSocket()
            }
        }

        reconnectTask = task
        handler.postDelayed(task, delay)
    }

    @Synchronized
    private fun cancelReconnect() {
        reconnectTask?.let(handler::removeCallbacks)
        reconnectTask = null
    }

    fun sendAudioFrame(pcm: ByteArray): Boolean {
        val ws = socket ?: return false

        if (!connected.get()) return false
        if (pcm.size != 1920) return false
        if (ws.queueSize() > MAX_BUFFERED_BYTES) return false

        val payload = JSONObject()
            .put("type", "audio_in")
            .put("codec", "pcm_s16le")
            .put("sampleRate", 48000)
            .put("channels", 1)
            .put(
                "data",
                Base64.encodeToString(pcm, Base64.NO_WRAP)
            )
            .toString()

        return ws.send(payload)
    }

    fun sendToggle(type: String, enabled: Boolean) {
        if (
            type != "browser_mute" &&
            type != "browser_deafen"
        ) return

        if (!connected.get()) return

        socket?.send(
            JSONObject()
                .put("type", type)
                .put("enabled", enabled)
                .toString()
        )
    }

    /**
     * DISCONNECT:
     * Close the Android WebSocket but preserve the resume token.
     * Does not send browser_left.
     */
    @Synchronized
    fun disconnect() {
        disconnectPreservingSession()
    }

    @Synchronized
    fun disconnectPreservingSession() {
        manuallyClosed = true
        connected.set(false)

        connectionId++
        cancelReconnect()

        val old = socket
        socket = null

        old?.close(1000, "Client disconnected")

        main {
            onDisconnected()
        }

        status(
            if (resumeToken.isNullOrBlank()) {
                "Terputus"
            } else {
                "Terputus · token sesi tersimpan"
            }
        )
    }

    /**
     * LEAVE SESSION:
     * Explicitly tell Gateway that this client leaves the session.
     * Clears the local resume token.
     */
    @Synchronized
    fun leaveSession() {
        val old = socket
        val wasConnected = connected.get()

        manuallyClosed = true
        sessionEstablished = false
        connected.set(false)

        connectionId++
        cancelReconnect()

        socket = null

        if (wasConnected) {
            old?.send(
                JSONObject()
                    .put("type", "browser_left")
                    .toString()
            )
        }

        old?.close(1000, "User left session")

        resumeToken = null
        pairCode = null

        main {
            onDisconnected()
        }

        status("Keluar dari sesi Minecraft")
    }

    fun getResumeToken(): String? = resumeToken

    private fun status(message: String) {
        main {
            onStatus(message)
        }
    }

    private fun main(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            handler.post(action)
        }
    }

    fun shutdown() {
        // Shutdown is a normal disconnect, not a session leave.
        disconnectPreservingSession()

        http.dispatcher.cancelAll()
        http.connectionPool.evictAll()
    }
}
