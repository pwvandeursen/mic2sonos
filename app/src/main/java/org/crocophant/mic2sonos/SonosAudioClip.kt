package org.crocophant.mic2sonos

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.security.cert.X509Certificate
import java.security.SecureRandom
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Sonos AudioClip API client for announcement mode.
 *
 * Uses WebSocket connection to port 1443 with the audioClip:1 namespace
 * to play audio clips with automatic volume ducking of current playback.
 *
 * ## Implementation Sources:
 *
 * - **sonos-websocket Python library** (Home Assistant):
 *   https://github.com/jjlawren/sonos-websocket/blob/main/sonos_websocket/websocket.py
 *   - API key, protocol header, and message format
 *   - Flow: empty command → get householdId → getGroups → loadAudioClip
 *
 * - **Sonos Control API Documentation**:
 *   https://docs.sonos.com/reference/audioclip-loadaudioclip-playerid
 *   - audioClip namespace and loadAudioClip command
 *   - AUDIO_CLIP capability check
 *
 * - **Home Assistant Sonos Integration**:
 *   https://github.com/home-assistant/core/blob/dev/homeassistant/components/sonos/media_player.py
 *   - announce parameter usage with volume
 *
 * - **Sonos Groups API**:
 *   https://docs.sonos.com/reference/groups-objects
 *   - Player object structure with websocketUrl and capabilities
 */
class SonosAudioClip(private val context: Context) {

    companion object {
        private const val TAG = "SonosAudioClip"

        // API key from sonos-websocket library
        // Source: https://github.com/jjlawren/sonos-websocket/blob/main/sonos_websocket/websocket.py#L14
        private const val SONOS_API_KEY = "123e4567-e89b-12d3-a456-426655440000"

        // WebSocket port for local Sonos API (mentioned in Home Assistant docs)
        // Source: https://www.home-assistant.io/integrations/sonos/#network-requirements
        private const val WEBSOCKET_PORT = 1443

        // Protocol header from sonos-websocket library
        // Source: https://github.com/jjlawren/sonos-websocket/blob/main/sonos_websocket/websocket.py#L15
        private const val WEBSOCKET_PROTOCOL = "v1.api.smartspeaker.audio"
    }

    // v1.1 (2026-11-05): switched from the CIO engine to OkHttp. CIO checks the certificate
    // against a reverse-DNS name of the speaker IP, which fails on networks whose DNS
    // returns a custom name for Sonos players. Sonos uses self-signed certificates on the
    // local network, so certificate and hostname checks are skipped for this LAN-only client.
    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private val trustAll = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    // v1.2 (2026-12-06): reason for the last failed player lookup, shown in the app
    @Volatile
    private var lastPlayerLookupDetail: String = ""

    private val client = HttpClient(OkHttp) {
        install(WebSockets)
        engine {
            config {
                val sslContext = SSLContext.getInstance("TLS")
                sslContext.init(null, arrayOf(trustAll), SecureRandom())
                sslSocketFactory(sslContext.socketFactory, trustAll)
                hostnameVerifier { _, _ -> true }
            }
        }
    }

    /**
     * v1.3 (2026-12-06): ask one speaker for the list of rooms (players) Sonos knows about and
     * return their IP addresses. Stereo-pair partners, surrounds and subs are not in this list,
     * so the app can hide them. Returns null if the list cannot be fetched.
     */
    suspend fun getRoomIps(anyDeviceIp: String): Set<String>? = withContext(Dispatchers.IO) {
        var result: Set<String>? = null
        try {
            withTimeoutOrNull(8000L) {
                client.webSocket(
                    urlString = "wss://$anyDeviceIp:$WEBSOCKET_PORT/websocket/api",
                    request = {
                        headers.append("X-Sonos-Api-Key", SONOS_API_KEY)
                        headers.append("Sec-WebSocket-Protocol", WEBSOCKET_PROTOCOL)
                    }
                ) {
                    val householdId = getHouseholdId() ?: return@webSocket
                    val command = JSONArray().apply {
                        put(JSONObject().apply {
                            put("namespace", "groups:1")
                            put("command", "getGroups")
                            put("householdId", householdId)
                        })
                        put(JSONObject())
                    }
                    send(Frame.Text(command.toString()))
                    var framesRead = 0
                    for (frame in incoming) {
                        if (frame !is Frame.Text) continue
                        framesRead++
                        val response = try { JSONArray(frame.readText()) } catch (e: Exception) { null }
                        val players = response?.optJSONObject(1)?.optJSONArray("players")
                        if (players != null) {
                            val ips = mutableSetOf<String>()
                            for (i in 0 until players.length()) {
                                val wsUrl = players.getJSONObject(i).optString("websocketUrl", "")
                                val host = try { java.net.URI(wsUrl).host ?: "" } catch (e: Exception) { "" }
                                if (host.isEmpty()) continue
                                ips.add(host)
                                try {
                                    java.net.InetAddress.getAllByName(host).forEach { a -> a.hostAddress?.let { ips.add(it) } }
                                } catch (e: Exception) { }
                            }
                            result = ips
                            break
                        }
                        if (framesRead >= 10) break
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "getRoomIps failed via $anyDeviceIp", e)
        }
        result
    }

    /**
     * Play an audio clip on the Sonos device with automatic ducking.
     *
     * @param device The Sonos device to play the clip on
     * @param streamUrl The URL of the audio to play
     * @param volume Optional volume level (0-100) for the announcement
     * @return Result containing success status and any error message
     */
    suspend fun playAudioClip(
        device: SonosDevice,
        streamUrl: String,
        volume: Int? = null,
    ): Result<AudioClipResponse> = withContext(Dispatchers.IO) {
        try {
            val wsUrl = "wss://${device.ipAddress}:$WEBSOCKET_PORT/websocket/api"
            Log.d(TAG, "Connecting to $wsUrl")

            var clipResponse: AudioClipResponse? = null
            var errorMessage: String? = null

            val completed = withTimeoutOrNull(10000L) {
                try {
                    client.webSocket(
                        urlString = wsUrl,
                        request = {
                            headers.append("X-Sonos-Api-Key", SONOS_API_KEY)
                            headers.append("Sec-WebSocket-Protocol", WEBSOCKET_PROTOCOL)
                        }
                    ) {
                        // Step 1: Get householdId by sending empty command
                        val householdId = getHouseholdId()
                        if (householdId == null) {
                            errorMessage = "Failed to get household ID"
                            return@webSocket
                        }
                        Log.d(TAG, "Got household ID: $householdId")

                        // Step 2: Get player ID for this device via getGroups
                        val playerId = getPlayerId(device.ipAddress, householdId)
                        if (playerId == null) {
                            errorMessage = "Player lookup failed: $lastPlayerLookupDetail"
                            return@webSocket
                        }
                        Log.d(TAG, "Got player ID: $playerId")

                        // Step 3: Send loadAudioClip command
                        val appId = context.packageName
                        val name = appId.substringAfterLast('.')
                        clipResponse = loadAudioClip(playerId, streamUrl, volume, appId, name)
                    }
                    true
                } catch (e: Exception) {
                    Log.e(TAG, "WebSocket error", e)
                    errorMessage = e.message
                    false
                }
            }

            when {
                completed == null -> Result.failure(Exception("WebSocket connection timeout"))
                errorMessage != null -> Result.failure(Exception(errorMessage))
                clipResponse != null -> Result.success(clipResponse)
                else -> Result.failure(Exception("Unknown error"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to play audio clip", e)
            Result.failure(e)
        }
    }

    /**
     * Get household ID by sending an empty command.
     * The Sonos device returns the householdId in the response even for invalid commands.
     *
     * Source: sonos-websocket get_household_id()
     * https://github.com/jjlawren/sonos-websocket/blob/main/sonos_websocket/websocket.py
     * "Note: This is an invalid command but returns the household ID anyway."
     */
    private suspend fun DefaultClientWebSocketSession.getHouseholdId(): String? {
        // Send empty command - Sonos returns householdId in error response
        // This is the same technique used by sonos-websocket library
        val command = JSONArray().apply {
            put(JSONObject()) // Empty command object
            put(JSONObject()) // Empty options
        }

        send(Frame.Text(command.toString()))
        Log.d(TAG, "Sent empty command to get householdId")

        for (frame in incoming) {
            if (frame is Frame.Text) {
                val responseText = frame.readText()
                Log.d(TAG, "Received: $responseText")

                val response = JSONArray(responseText)
                if (response.length() >= 1) {
                    val header = response.getJSONObject(0)
                    // The householdId is returned in the header even for failed commands
                    val householdId = header.optString("householdId", "")
                    if (householdId.isNotEmpty()) {
                        return householdId
                    }
                }
                break
            }
        }
        return null
    }

    /**
     * Get player ID by calling getGroups and matching by IP address.
     *
     * Source: sonos-websocket get_player_id() and get_groups()
     * https://github.com/jjlawren/sonos-websocket/blob/main/sonos_websocket/websocket.py
     *
     * The player's websocketUrl contains its IP, which we match against.
     * We also verify the device has AUDIO_CLIP capability.
     *
     * API Reference: https://docs.sonos.com/reference/groups-objects
     */
    private suspend fun DefaultClientWebSocketSession.getPlayerId(
        deviceIp: String,
        householdId: String
    ): String? {
        // Command format from sonos-websocket: namespace + command + householdId
        val command = JSONArray().apply {
            put(JSONObject().apply {
                put("namespace", "groups:1")
                put("command", "getGroups")
                put("householdId", householdId)
            })
            put(JSONObject()) // Empty options
        }

        send(Frame.Text(command.toString()))
        Log.d(TAG, "Sent getGroups command with householdId: $householdId")

        // v1.2 (2026-12-06): read up to 10 frames and skip unrelated event messages instead of
        // giving up after the first frame; match the speaker by IP or by the hostname in its
        // websocketUrl; record why the lookup failed so the app can show it.
        lastPlayerLookupDetail = "no getGroups response from speaker"
        var framesRead = 0
        for (frame in incoming) {
            if (frame !is Frame.Text) continue
            framesRead++
            val responseText = frame.readText()
            Log.d(TAG, "Received (getGroups wait): $responseText")
            val response = try { JSONArray(responseText) } catch (e: Exception) { null }
            if (response == null || response.length() < 2) {
                if (framesRead >= 10) break else continue
            }
            val header = response.getJSONObject(0)
            val data = response.optJSONObject(1) ?: JSONObject()
            val players = data.optJSONArray("players")
            if (players == null) {
                if (!header.optBoolean("success", true)) {
                    lastPlayerLookupDetail = "getGroups refused: ${header.optString("type", "unknown")}"
                    return null
                }
                if (framesRead >= 10) break else continue
            }

            val seen = mutableListOf<String>()
            for (i in 0 until players.length()) {
                val player = players.getJSONObject(i)
                val wsUrl = player.optString("websocketUrl", "")
                val host = try { java.net.URI(wsUrl).host ?: "" } catch (e: Exception) { "" }
                seen.add("${player.optString("name", "?")}@$host")
                val ipMatches = host == deviceIp || wsUrl.contains("//$deviceIp:") ||
                    (host.isNotEmpty() && try {
                        java.net.InetAddress.getAllByName(host).any { it.hostAddress == deviceIp }
                    } catch (e: Exception) { false })
                if (!ipMatches) continue

                val capabilities = player.optJSONArray("capabilities")
                if (capabilities == null) {
                    // Capability list missing: try anyway, loadAudioClip will report if unsupported
                    return player.optString("id").ifEmpty { null }
                }
                val caps = (0 until capabilities.length()).map { capabilities.getString(it) }
                if ("AUDIO_CLIP" in caps) return player.optString("id")
                lastPlayerLookupDetail = "speaker has no AUDIO_CLIP capability (has: ${caps.joinToString(",")})"
                Log.w(TAG, lastPlayerLookupDetail)
                return null
            }
            lastPlayerLookupDetail = "speaker $deviceIp not in groups list (${seen.joinToString("; ")})"
            Log.w(TAG, lastPlayerLookupDetail)
            return null
        }
        return null
    }

    /**
     * Send loadAudioClip command to play audio with automatic ducking.
     *
     * Source: sonos-websocket play_clip()
     * https://github.com/jjlawren/sonos-websocket/blob/main/sonos_websocket/websocket.py
     *
     * API Reference: https://docs.sonos.com/reference/audioclip-loadaudioclip-playerid
     *
     * The audioClip:1 namespace provides:
     * - Automatic volume ducking of current playback
     * - Priority system for multiple clips
     * - Automatic restoration of previous volume
     */
    private suspend fun DefaultClientWebSocketSession.loadAudioClip(
        playerId: String,
        streamUrl: String,
        volume: Int?,
        appId: String,
        name: String
    ): AudioClipResponse {
        // Options format from sonos-websocket play_clip()
        val options = JSONObject().apply {
            put("name", name)
            put("appId", appId)
            put("streamUrl", streamUrl)
            if (volume != null) {
                put("volume", volume)
            }
        }

        // Command format: [header, options] as JSON array
        val command = JSONArray().apply {
            put(JSONObject().apply {
                put("namespace", "audioClip:1")
                put("command", "loadAudioClip")
                put("playerId", playerId)
            })
            put(options)
        }

        send(Frame.Text(command.toString()))
        Log.d(TAG, "Sent loadAudioClip command: $command")

        // v1.2 (2026-12-06): skip event messages until the loadAudioClip reply arrives (max 10 frames)
        var framesRead = 0
        for (frame in incoming) {
            if (frame !is Frame.Text) continue
            framesRead++
            val responseText = frame.readText()
            Log.d(TAG, "AudioClip response: $responseText")

            val response = try { JSONArray(responseText) } catch (e: Exception) { null }
            if (response != null && response.length() >= 2) {
                val header = response.getJSONObject(0)
                val data = response.optJSONObject(1) ?: JSONObject()
                val isReply = header.optString("response", "") == "loadAudioClip" ||
                    !header.optBoolean("success", true) || data.has("id")
                if (isReply) {
                    val success = header.optBoolean("success", false)
                    val clipId = data.optString("id", "")
                    return AudioClipResponse(
                        success = success,
                        clipId = clipId,
                        error = if (!success) header.optString("type", "Unknown error") else null
                    )
                }
            }
            if (framesRead >= 10) break
        }

        return AudioClipResponse(success = false, error = "No response received")
    }

}

data class AudioClipResponse(
    val success: Boolean,
    val clipId: String? = null,
    val error: String? = null
)
