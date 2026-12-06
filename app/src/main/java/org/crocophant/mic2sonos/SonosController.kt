package org.crocophant.mic2sonos

import android.content.Context
import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Controls Sonos device playback via SOAP commands over port 1400.
 * Supports playing audio streams, announcements, and fetching device metadata.
 */
class SonosController(private val context: Context) {

    companion object {
        private const val TAG = "SonosController"
    }

    private val client = HttpClient(CIO) {
        engine {
            requestTimeout = 10000
        }
    }

    private val audioClip = SonosAudioClip(context)
    private val nowPlaying = SonosNowPlaying()

    suspend fun play(
        device: SonosDevice,
        streamUrl: String,
        title: String = "Live Microphone",
        forceRadio: Boolean = true
    ) {
        val url = "http://${device.ipAddress}:${device.port}/MediaRenderer/AVTransport/Control"

        val escapedTitle = title
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

        // SoCo-style metadata for radio streams
        // Note: This will be XML-escaped when embedded in SOAP body
        val metadataRaw =
            """<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns:r="urn:schemas-rinconnetworks-com:metadata-1-0/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"><item id="R:0/0/0" parentID="R:0/0" restricted="true"><dc:title>$escapedTitle</dc:title><upnp:class>object.item.audioItem.audioBroadcast</upnp:class><desc id="cdudn" nameSpace="urn:schemas-rinconnetworks-com:metadata-1-0/">SA_RINCON65031_</desc></item></DIDL-Lite>"""

        // XML-escape the metadata for embedding in SOAP body
        val metadata = metadataRaw
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")

        // For AAC streams, use aac:// scheme; for MP3 streams use x-rincon-mp3radio://
        // Check if it's an AAC stream based on file extension
        val isAacStream = streamUrl.contains(".aac")
        val actualUri = if (forceRadio && streamUrl.startsWith("http://")) {
            if (isAacStream) {
                "aac://" + streamUrl.removePrefix("http://")
            } else {
                "x-rincon-mp3radio://" + streamUrl.removePrefix("http://")
            }
        } else if (forceRadio && streamUrl.startsWith("https://")) {
            if (isAacStream) {
                "aac://" + streamUrl.removePrefix("https://")
            } else {
                "x-rincon-mp3radio://" + streamUrl.removePrefix("https://")
            }
        } else {
            streamUrl
        }

        Log.d(TAG, "Original URI: $streamUrl")
        Log.d(TAG, "Actual URI sent to Sonos: $actualUri")
        Log.d(TAG, "Metadata: $metadata")

        val setAVTransportURIBody =
            """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
    <s:Body>
        <u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
            <InstanceID>0</InstanceID>
            <CurrentURI>$actualUri</CurrentURI>
            <CurrentURIMetaData>$metadata</CurrentURIMetaData>
        </u:SetAVTransportURI>
    </s:Body>
</s:Envelope>"""

        withContext(Dispatchers.IO) {
            try {
                // First, stop any current playback
                Log.d(TAG, "Stopping current playback on ${device.name}")
                val stopBody =
                    """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
    <s:Body>
        <u:Stop xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
            <InstanceID>0</InstanceID>
        </u:Stop>
    </s:Body>
</s:Envelope>"""
                try {
                    client.post(url) {
                        header("SOAPACTION", "\"urn:schemas-upnp-org:service:AVTransport:1#Stop\"")
                        contentType(ContentType.Text.Xml)
                        setBody(stopBody)
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "Stop failed (may be already stopped): ${e.message}")
                }

                Log.d(TAG, "Setting AVTransport URI to $actualUri for device ${device.name}")
                val setUriResponse = client.post(url) {
                    header(
                        "SOAPACTION",
                        "\"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI\""
                    )
                    contentType(ContentType.Text.Xml)
                    setBody(setAVTransportURIBody)
                }
                val setUriResponseBody = setUriResponse.bodyAsText()
                Log.i(TAG, "SetAVTransportURI response status: ${setUriResponse.status}")
                Log.i(TAG, "SetAVTransportURI response body: $setUriResponseBody")

                val playBody =
                    """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
    <s:Body>
        <u:Play xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
            <InstanceID>0</InstanceID>
            <Speed>1</Speed>
        </u:Play>
    </s:Body>
</s:Envelope>"""

                Log.d(TAG, "Sending Play command to device ${device.name}")
                client.post(url) {
                    header("SOAPACTION", "\"urn:schemas-upnp-org:service:AVTransport:1#Play\"")
                    contentType(ContentType.Text.Xml)
                    setBody(playBody)
                }
                Log.i(TAG, "Successfully started playback on ${device.name}")

                // Check transport state to see if Sonos reports any errors
                kotlinx.coroutines.delay(500)
                var transportInfo = getTransportInfo(device)
                Log.i(TAG, "Transport state at 0.5s: $transportInfo")

                // Also check what URI is actually set
                var mediaInfo = getMediaInfo(device)
                Log.i(TAG, "Media URI at 0.5s: $mediaInfo")

                // Check again after more time
                kotlinx.coroutines.delay(2000)
                transportInfo = getTransportInfo(device)
                Log.i(TAG, "Transport state at 2.5s: $transportInfo")
                mediaInfo = getMediaInfo(device)
                Log.i(TAG, "Media URI at 2.5s: $mediaInfo")

                // Check volume
                val volumeInfo = getVolume(device)
                Log.i(TAG, "Current volume: $volumeInfo")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start playback on ${device.name}", e)
                throw e
            }
        }
    }

    suspend fun getVolume(device: SonosDevice): String {
        val url = "http://${device.ipAddress}:${device.port}/MediaRenderer/RenderingControl/Control"
        val body =
            """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
    <s:Body>
        <u:GetVolume xmlns:u="urn:schemas-upnp-org:service:RenderingControl:1">
            <InstanceID>0</InstanceID>
            <Channel>Master</Channel>
        </u:GetVolume>
    </s:Body>
</s:Envelope>"""

        return withContext(Dispatchers.IO) {
            try {
                val response = client.post(url) {
                    header(
                        "SOAPACTION",
                        "\"urn:schemas-upnp-org:service:RenderingControl:1#GetVolume\""
                    )
                    contentType(ContentType.Text.Xml)
                    setBody(body)
                }
                val responseBody = response.bodyAsText()
                val volumeMatch = Regex("<CurrentVolume>(\\d+)</CurrentVolume>").find(responseBody)
                volumeMatch?.groupValues?.get(1) ?: "unknown"
            } catch (e: Exception) {
                Log.e(TAG, "Failed to get volume", e)
                "Error: ${e.message}"
            }
        }
    }

    suspend fun getMediaInfo(device: SonosDevice): String {
        val url = "http://${device.ipAddress}:${device.port}/MediaRenderer/AVTransport/Control"
        val body =
            """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
    <s:Body>
        <u:GetMediaInfo xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
            <InstanceID>0</InstanceID>
        </u:GetMediaInfo>
    </s:Body>
</s:Envelope>"""

        return withContext(Dispatchers.IO) {
            try {
                val response = client.post(url) {
                    header(
                        "SOAPACTION",
                        "\"urn:schemas-upnp-org:service:AVTransport:1#GetMediaInfo\""
                    )
                    contentType(ContentType.Text.Xml)
                    setBody(body)
                }
                val responseBody = response.bodyAsText()
                // Extract just the CurrentURI for cleaner logging
                val uriMatch = Regex("<CurrentURI>(.*?)</CurrentURI>").find(responseBody)
                val uri = uriMatch?.groupValues?.get(1) ?: "not found"
                Log.d(TAG, "GetMediaInfo CurrentURI: $uri")
                uri
            } catch (e: Exception) {
                Log.e(TAG, "Failed to get media info", e)
                "Error: ${e.message}"
            }
        }
    }

    suspend fun getTransportInfo(device: SonosDevice): String {
        val url = "http://${device.ipAddress}:${device.port}/MediaRenderer/AVTransport/Control"
        val body =
            """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
    <s:Body>
        <u:GetTransportInfo xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
            <InstanceID>0</InstanceID>
        </u:GetTransportInfo>
    </s:Body>
</s:Envelope>"""

        return withContext(Dispatchers.IO) {
            try {
                val response = client.post(url) {
                    header(
                        "SOAPACTION",
                        "\"urn:schemas-upnp-org:service:AVTransport:1#GetTransportInfo\""
                    )
                    contentType(ContentType.Text.Xml)
                    setBody(body)
                }
                val responseBody = response.bodyAsText()
                Log.d(TAG, "GetTransportInfo response: $responseBody")
                responseBody
            } catch (e: Exception) {
                Log.e(TAG, "Failed to get transport info", e)
                "Error: ${e.message}"
            }
        }
    }

    /**
     * Play audio as an announcement with automatic ducking.
     * Uses the Sonos audioClip API which ducks current playback
     * and restores it after the clip finishes.
     *
     * @param device The Sonos device to announce on
     * @param streamUrl The URL of the audio stream to play
     * @param volume Optional announcement volume (0-100), doesn't affect music volume
     * @return Result with success/failure info
     */
    suspend fun playAnnouncement(
        device: SonosDevice,
        streamUrl: String,
        volume: Int? = null
    ): Result<AudioClipResponse> {
        Log.i(TAG, "Playing announcement on ${device.name}: $streamUrl (volume: $volume)")
        return audioClip.playAudioClip(device, streamUrl, volume)
    }

    /**
     * Play live microphone stream as an announcement.
     * The currently playing music will be ducked and restored after streaming stops.
     */
    suspend fun playAnnouncementStream(
        device: SonosDevice,
        localIp: String,
        port: Int,
        volume: Int? = null
    ): Result<AudioClipResponse> {
        val streamUrl = "http://$localIp:$port/stream.wav"
        Log.i(TAG, "Starting announcement stream: $streamUrl")
        return playAnnouncement(device, streamUrl, volume)
    }

    /**
     * Get currently playing track information from the device.
     */
    suspend fun getNowPlaying(device: SonosDevice): NowPlayingInfo {
        return nowPlaying.getNowPlaying(device)
    }

    // v1.3 (2026-12-06): IPs of real rooms (no stereo partners, surrounds or subs)
    suspend fun getRoomIps(anyDeviceIp: String): Set<String>? = audioClip.getRoomIps(anyDeviceIp)

    suspend fun stop(device: SonosDevice) {
        val url = "http://${device.ipAddress}:${device.port}/MediaRenderer/AVTransport/Control"
        val stopBody =
            """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
    <s:Body>
        <u:Stop xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
            <InstanceID>0</InstanceID>
        </u:Stop>
    </s:Body>
</s:Envelope>"""

        withContext(Dispatchers.IO) {
            try {
                Log.d(TAG, "Sending Stop command to device ${device.name}")
                client.post(url) {
                    header("SOAPACTION", "\"urn:schemas-upnp-org:service:AVTransport:1#Stop\"")
                    contentType(ContentType.Text.Xml)
                    setBody(stopBody)
                }
                Log.i(TAG, "Successfully stopped playback on ${device.name}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop playback on ${device.name}", e)
            }
        }
    }

    // ---- v1.4 (2026-12-06): volume control and "resume what was playing" for streaming mode ----

    /** What a speaker was doing before we took it over, so it can be put back afterwards. */
    data class Snapshot(
        val uri: String,            // XML-escaped, as returned by the speaker
        val metadata: String,       // XML-escaped DIDL metadata, as returned by the speaker
        val track: Int,
        val relTime: String,
        val wasPlaying: Boolean,
        val volume: Int?
    )

    private suspend fun soap(device: SonosDevice, service: String, action: String, args: String): String? =
        withContext(Dispatchers.IO) {
            val path = if (service == "RenderingControl") "RenderingControl" else "AVTransport"
            val url = "http://${device.ipAddress}:${device.port}/MediaRenderer/$path/Control"
            val body = """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:$action xmlns:u="urn:schemas-upnp-org:service:$service:1"><InstanceID>0</InstanceID>$args</u:$action></s:Body></s:Envelope>"""
            try {
                val response = client.post(url) {
                    header("SOAPACTION", "\"urn:schemas-upnp-org:service:$service:1#$action\"")
                    contentType(ContentType.Text.Xml)
                    setBody(body)
                }
                val text = response.bodyAsText()
                if (response.status.value >= 300) {
                    Log.w(TAG, "$action on ${device.name} failed: ${response.status} $text")
                    null
                } else text
            } catch (e: Exception) {
                Log.e(TAG, "$action on ${device.name} failed", e)
                null
            }
        }

    private fun tag(xml: String, name: String): String =
        Regex("<$name>(.*?)</$name>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1) ?: ""

    suspend fun getVolumeLevel(device: SonosDevice): Int? =
        soap(device, "RenderingControl", "GetVolume", "<Channel>Master</Channel>")
            ?.let { tag(it, "CurrentVolume").toIntOrNull() }

    suspend fun setVolume(device: SonosDevice, volume: Int): Boolean =
        soap(device, "RenderingControl", "SetVolume",
            "<Channel>Master</Channel><DesiredVolume>${volume.coerceIn(0, 100)}</DesiredVolume>") != null

    suspend fun takeSnapshot(device: SonosDevice): Snapshot? {
        val media = soap(device, "AVTransport", "GetMediaInfo", "") ?: return null
        val position = soap(device, "AVTransport", "GetPositionInfo", "") ?: ""
        val transport = soap(device, "AVTransport", "GetTransportInfo", "") ?: ""
        return Snapshot(
            uri = tag(media, "CurrentURI"),
            metadata = tag(media, "CurrentURIMetaData"),
            track = tag(position, "Track").toIntOrNull() ?: 0,
            relTime = tag(position, "RelTime"),
            wasPlaying = tag(transport, "CurrentTransportState") == "PLAYING",
            volume = getVolumeLevel(device)
        ).also { Log.d(TAG, "Snapshot ${device.name}: $it") }
    }

    suspend fun restoreSnapshot(device: SonosDevice, snap: Snapshot) {
        snap.volume?.let { setVolume(device, it) }
        if (snap.uri.isEmpty()) return
        val isQueue = snap.uri.startsWith("x-rincon-queue:")
        soap(device, "AVTransport", "SetAVTransportURI",
            "<CurrentURI>${snap.uri}</CurrentURI><CurrentURIMetaData>${if (isQueue) "" else snap.metadata}</CurrentURIMetaData>")
        if (isQueue && snap.track > 0) {
            soap(device, "AVTransport", "Seek", "<Unit>TRACK_NR</Unit><Target>${snap.track}</Target>")
            if (snap.relTime.isNotEmpty() && snap.relTime != "NOT_IMPLEMENTED") {
                soap(device, "AVTransport", "Seek", "<Unit>REL_TIME</Unit><Target>${snap.relTime}</Target>")
            }
        }
        if (snap.wasPlaying) {
            soap(device, "AVTransport", "Play", "<Speed>1</Speed>")
        }
    }

    fun getDeviceIpAddress(): String? = NetworkUtils.getLocalIpAddress(context)
}
