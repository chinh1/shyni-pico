package com.shynivr.pico.data

import kotlinx.serialization.Serializable

/**
 * Projection geometry used by the OpenXR VR player.
 * Integer IDs match the native C++ enum in vr_types.h.
 */
enum class VrProjection(val id: Int, val label: String) {
    FLAT(0, "평면"),
    CURVED(1, "커브드"),
    VR180(2, "180°"),
    VR360(3, "360°"),
    FISHEYE(4, "피시 180°");

    companion object {
        fun fromId(id: Int): VrProjection = entries.firstOrNull { it.id == id } ?: CURVED
    }
}

/**
 * Stereoscopic frame packing mode.
 * Integer IDs match the native C++ enum in vr_types.h.
 */
enum class VrStereoMode(val id: Int, val label: String) {
    MONO(0, "2D"),
    SBS(1, "SBS 좌우"),
    OU(2, "OU 상하"),
    SBS_SWAP(3, "SBS 반전"),
    OU_SWAP(4, "OU 반전");

    companion object {
        fun fromId(id: Int): VrStereoMode = entries.firstOrNull { it.id == id } ?: MONO
    }
}

@Serializable
data class ServerProfile(
    val id: String = "default",
    val name: String = "내 샤이니 서버",
    val url: String = "",
    val username: String = "",
    val password: String = ""
) {
    val trimmedUrl: String
        get() = url.trim().trimEnd('/')
}

@Serializable
data class LibRef(
    val lib: Int,
    val remoteServerId: Int? = null,
    val baseUrl: String? = null,
    val private: Boolean = false
) {
    val isRemote: Boolean get() = remoteServerId != null && !private
}

@Serializable
data class LibraryInfo(
    val id: Int,
    val name: String,
    val type: String, // "movies", "shows", "videos", "music", "books", etc.
    val itemCount: Int = 0,
    val remoteServerId: Int? = null,
    val remoteServerName: String? = null,
    val baseUrl: String? = null,
    val reachable: Boolean = true,
    val federatedId: String? = null,
    val locked: Boolean = false,
    val private: Boolean = false,
    val privateServerId: String? = null,
    val privateServerName: String? = null
) {
    /** Grouping key for the server this library belongs to. */
    val serverKey: String
        get() = when {
            private -> "p_${privateServerId.orEmpty()}"
            remoteServerId != null -> "r$remoteServerId"
            else -> "local"
        }
    val serverLabel: String
        get() = when {
            private -> privateServerName?.takeIf { it.isNotBlank() } ?: "PIN 서버"
            else -> remoteServerName?.takeIf { it.isNotBlank() } ?: "내 서버"
        }

    val ref: LibRef
        get() = LibRef(
            lib = id,
            remoteServerId = if (private) null else remoteServerId,
            baseUrl = baseUrl,
            private = private
        )
    val isVideoLibrary: Boolean
        get() = type.lowercase() !in setOf(
            "music", "audio", "audiobook", "audiobooks",
            "book", "books", "comic", "comics", "manga", "novel", "photo", "photos"
        )
}

/** A server entry from /libraries/federated or spoiler/client/servers (PIN-locked private libraries). */
@Serializable
data class FedServerInfo(
    val serverId: Int?,
    val name: String,
    val remote: Boolean,
    val locked: Boolean = false,
    val reachable: Boolean = true,
    val libraryCount: Int = 0,
    val spoiler: Boolean = false,
    val spoilerServerId: String? = null,
    val available: Boolean = true
) {
    val key: String
        get() = if (spoiler) "p_${spoilerServerId.orEmpty()}" else serverId?.let { "r$it" } ?: "local"
}

/** Entry from GET spoiler/client/servers. */
@Serializable
data class SpoilerServerInfo(
    val serverId: String,
    val name: String,
    val baseUrl: String = "",
    val remote: Boolean = false,
    val available: Boolean = true
)

@Serializable
data class MediaItem(
    val id: Int,
    val libraryId: Int,
    val title: String,
    val originalTitle: String? = null,
    val kind: String = "movie", // "movie", "show", "episode", "video"
    val year: Int? = null,
    val overview: String? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val durationSec: Double = 0.0,
    val progressSec: Double = 0.0,
    val rating: Double? = null,
    val partId: Int? = null,
    val filename: String? = null,
    val resolutionLabel: String? = null,
    val codecLabel: String? = null,
    val remoteServerId: Int? = null,
    val remoteBaseUrl: String? = null,
    val showId: Int? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val viewItemId: Int? = null,
    val librarySectionId: Int? = null,
    val private: Boolean = false
) {
    val ref: LibRef
        get() = LibRef(
            lib = libraryId,
            remoteServerId = if (private) null else remoteServerId,
            baseUrl = remoteBaseUrl,
            private = private
        )
    val progressFraction: Float
        get() = if (durationSec > 1.0) (progressSec / durationSec).toFloat().coerceIn(0f, 1f) else 0f
    val isShow: Boolean get() = kind.lowercase() in setOf("show", "series", "tv")
}

@Serializable
data class HomeSection(
    val id: String,
    val title: String,
    val items: List<MediaItem>
)

@Serializable
data class SeasonInfo(
    val id: Int,
    val seasonNumber: Int,
    val title: String,
    val episodeCount: Int = 0,
    val posterUrl: String? = null
)

@Serializable
data class SubtitleTrack(
    val id: String,
    val label: String,
    val language: String? = null,
    val format: String? = null,
    val url: String? = null,
    val isExternal: Boolean = true,
    val streamIndex: Int? = null
)

@Serializable
data class ResolvedPlayback(
    val streamUrl: String,
    val headers: Map<String, String> = emptyMap(),
    val partId: Int? = null,
    val itemId: Int,
    val libraryId: Int,
    val title: String,
    val filename: String? = null,
    val startPositionMs: Long = 0L,
    val durationMs: Long = 0L,
    val subtitles: List<SubtitleTrack> = emptyList(),
    val serverBaseUrl: String = "",
    val authToken: String = "",
    val deviceId: String = "",
    val isRemote: Boolean = false,
    val spoilerToken: String = "",
    val detectedProjection: VrProjection = VrProjection.CURVED,
    val detectedStereo: VrStereoMode = VrStereoMode.MONO
)

@Serializable
data class VrPreferences(
    val projectionId: Int = VrProjection.CURVED.id,
    val stereoId: Int = VrStereoMode.MONO.id,
    val screenDistance: Float = 3.0f,     // meters (1.0 .. 10.0)
    val screenScale: Float = 1.25f,       // multiplier (0.4 .. 3.5)
    val screenHeightOffset: Float = 0.0f, // meters (-1.5 .. 1.5)
    val curvature: Float = 0.38f,         // 0.0 (flat) .. 1.0 (deep wrap)
    val subtitleSizeSp: Float = 36f,
    val subtitleBottomMargin: Float = 0.12f,
    val cinemaDimLevel: Float = 0.65f,    // 0.0 (lounge) .. 1.0 (pitch black void)
    val sharpness: Float = 0.35f,         // 0.0 .. 1.0 (CAS unsharp)
    val passthrough: Boolean = false,     // XR ALPHA_BLEND passthrough background (device permitting)
    val lockToHead: Boolean = false,      // flat/curved screen follows the head instead of the world
    val screenTiltDeg: Float = 0f,        // screen pitch in degrees (-30 .. 30)
    val saturation: Float = 1.0f,         // 0.0 (grayscale) .. 1.5
    val colorTemp: Float = 0.0f           // -1.0 (cool) .. 1.0 (warm)
)

class ApiException(override val message: String, val statusCode: Int = 0) : Exception(message)
class TotpRequiredException(val challengeToken: String, val promptMessage: String) : Exception(promptMessage)
class TotpWrongCodeException : Exception("인증번호가 올바르지 않습니다.")
