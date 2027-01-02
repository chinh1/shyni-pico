package com.shynivr.pico.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Clean Kotlin port of Shyni REST API tailored strictly for video libraries & VR playback.
 * Uses the same auth, TOTP 2FA, Federation browse-token, stream-ticket and progress
 * protocol as chinh1/Shyniamp.
 */
object ShyniApi {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val loginMutex = Mutex()

    val okHttp: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val fedTokens = mutableMapOf<String, Triple<String, Long, String>>() // key -> (token, expiresAtMs, base)
    private var librariesCache: Pair<Long, List<LibraryInfo>>? = null
    private const val LIB_CACHE_TTL_MS = 60_000L

    // Last parsed federation server list (including servers whose libraries are hidden behind a password).
    @Volatile
    private var federationSnapshot: List<FedServerInfo> = emptyList()
    fun getFederationSnapshot(): List<FedServerInfo> = federationSnapshot

    private fun isLockedObject(o: JSONObject): Boolean {
        val boolKeys = listOf(
            "locked", "is_locked", "password_required", "requires_password", "has_password",
            "pin_required", "requires_pin", "has_pin", "protected", "is_protected", "needs_password",
            "password_protected", "auth_required", "locked_by_password"
        )
        for (k in boolKeys) {
            if (o.has(k)) {
                val v = o.opt(k)
                if (v is Boolean && v) return true
                if (v is Number && v.toInt() != 0) return true
                if (v is String && v.lowercase() in setOf("true", "1", "yes", "locked", "password", "pin")) return true
            }
        }
        for (k in listOf("status", "state", "access", "access_state", "lock_state", "visibility", "security")) {
            val s = o.optString(k, "").lowercase()
            if (s in setOf("locked", "password", "password_required", "protected", "pin", "private", "restricted")) return true
        }
        return false
    }

    private fun parseFedServerObject(srv: JSONObject): FedServerInfo {
        val isRemote = srv.optBoolean("remote", false) ||
            (srv.optInt("server_id", -1) > 0 && !srv.has("remote"))
        val rsid = srv.optInt("server_id", srv.optInt("id", -1)).takeIf { it > 0 }
        val name = firstString(srv, "server_name", "name", "title") ?: "원격 서버"
        val libs = srv.optJSONArray("libraries") ?: srv.optJSONArray("sections") ?: srv.optJSONArray("views")
        return FedServerInfo(
            serverId = if (isRemote) rsid else null,
            name = name,
            remote = isRemote,
            locked = isLockedObject(srv),
            reachable = srv.optBoolean("reachable", true),
            libraryCount = libs?.length() ?: 0
        )
    }

    // ---- PIN-locked ("spoiler") private libraries ----
    // Mirrors Shyni.Windows' ShyniApiClient:
    //   GET  spoiler/client/servers              -> [{server_id, server_name, base_url, remote, available}]
    //   POST spoiler/client/servers/{id}/token   -> {token}                 (remote spoiler servers only)
    //   GET  spoiler/client/status               -> {pin_enabled}
    //   POST spoiler/client/unlock {pin}         -> {token, expires_in, idle_timeout_seconds, ...}
    //   GET  spoiler/client/libraries            -> {libraries:[...]}       (X-Shyni-Spoiler: token)
    //   POST spoiler/client/refresh              -> fresh grant             (X-Shyni-Spoiler)
    //   POST spoiler/client/lock                 -> ends the visit          (X-Shyni-Spoiler)
    private class PrivateSession(
        val visitId: String,
        val serverId: String,
        val serverName: String,
        val baseUrl: String,
        val bearer: String,
        val spoilerToken: String,
        var expiresAtMs: Long,
        var maxExpiresAtMs: Long,
        var idleTimeoutMs: Long,
        var lastRefreshAttemptMs: Long,
        val libraries: List<LibraryInfo>
    )

    @Volatile private var privateSession: PrivateSession? = null
    @Volatile private var spoilerServers: List<SpoilerServerInfo> = emptyList()
    private val spoilerLock = Any()

    private fun parseSpoilerServers(raw: String): List<SpoilerServerInfo> {
        val arr = extractArray(raw, "servers", "items", "data")
        val out = mutableListOf<SpoilerServerInfo>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val sid = firstString(o, "server_id", "id") ?: continue
            val name = firstString(o, "server_name", "name") ?: sid
            val base = firstString(o, "base_url", "server_url", "peer_base_url")?.trimEnd('/').orEmpty()
            val remote = o.optBoolean("remote", false)
            val available = if (o.has("available")) o.optBoolean("available", true) else true
            out += SpoilerServerInfo(serverId = sid, name = name, baseUrl = base, remote = remote, available = available)
        }
        return out
    }

    /** Fetches spoiler/client/servers; keeps the last snapshot if the request fails. */
    private fun fetchSpoilerServers(): List<SpoilerServerInfo> {
        val raw = try {
            call("spoiler/client/servers")
        } catch (e: Exception) {
            recordDiag("SPOILER servers fail: ${e.message}")
            return spoilerServers
        }
        val list = parseSpoilerServers(raw)
        spoilerServers = list
        recordDiag("SPOILER servers=${list.size}: ${list.joinToString { "${it.serverId}/${it.name}(remote=${it.remote},avail=${it.available})" }}")
        return list
    }

    private fun parseIsoMs(s: String?): Long? {
        if (s.isNullOrBlank()) return null
        return runCatching { OffsetDateTime.parse(s.trim()).toInstant().toEpochMilli() }.getOrNull()
    }

    private fun lockSessionBlocking(s: PrivateSession) {
        runCatching {
            val req = buildRequest(
                "${s.baseUrl}/spoiler/client/lock", "POST", s.bearer, null,
                spoilerToken = s.spoilerToken, emptyBody = true
            )
            okHttp.newCall(req).execute().close()
        }
    }

    private fun canExtend(s: PrivateSession): Boolean = s.expiresAtMs < s.maxExpiresAtMs - 1000L

    private fun tryRefreshPrivate(s: PrivateSession) {
        synchronized(spoilerLock) {
            if (privateSession !== s) return
            s.lastRefreshAttemptMs = System.currentTimeMillis()
            try {
                val raw = requestOwner(s.baseUrl, s.bearer, s.spoilerToken, "spoiler/client/refresh", "POST", null, emptyBody = true)
                val g = runCatching { JSONObject(raw) }.getOrNull() ?: return
                val now = System.currentTimeMillis()
                val expSec = g.optLong("expires_in", 1800L).coerceIn(1L, 28_800L)
                val idleSec = g.optLong("idle_timeout_seconds", 1800L).coerceIn(60L, 28_800L)
                s.expiresAtMs = (now + expSec * 1000L).coerceAtMost(s.maxExpiresAtMs)
                s.idleTimeoutMs = idleSec * 1000L
                recordDiag("SPOILER refreshed (expires in ${expSec}s)")
            } catch (e: ApiException) {
                if (e.statusCode == 403) {
                    s.expiresAtMs = 0L
                } else if (e.statusCode == 404 || e.statusCode == 405) {
                    // Server does not support grant extension: use the grant until it expires.
                    s.maxExpiresAtMs = s.expiresAtMs
                }
                recordDiag("SPOILER refresh fail ${e.statusCode}: ${e.message}")
            } catch (e: Exception) {
                recordDiag("SPOILER refresh fail: ${e.message}")
            }
        }
    }

    /** Returns the active private session, refreshing its grant when it is close to expiry. */
    private fun currentPrivateSession(): PrivateSession {
        val s = privateSession ?: throw ApiException("PIN 잠금을 먼저 해제해 주세요.", 403)
        val now = System.currentTimeMillis()
        if (now >= s.expiresAtMs) {
            if (canExtend(s) && now - s.lastRefreshAttemptMs >= 5_000L) tryRefreshPrivate(s)
            if (System.currentTimeMillis() >= s.expiresAtMs) {
                throw ApiException("PIN 잠금이 해제되었습니다. 라이브러리 탭에서 PIN을 다시 입력해 주세요.", 403)
            }
        } else if (canExtend(s) && s.expiresAtMs - now < s.idleTimeoutMs / 2 && now - s.lastRefreshAttemptMs >= 60_000L) {
            tryRefreshPrivate(s)
        }
        return s
    }

    private fun requestOwner(
        base: String,
        bearer: String,
        spoilerToken: String?,
        path: String,
        method: String = "GET",
        bodyJson: String? = null,
        emptyBody: Boolean = false
    ): String {
        val req = buildRequest("${base.trimEnd('/')}$path", method, bearer, bodyJson, spoilerToken, emptyBody)
        okHttp.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw parseError(text, resp.code, path)
            return text
        }
    }

    /**
     * Unlocks a PIN-protected ("spoiler") library server and loads its private libraries.
     * @param serverHintId server_id from spoiler/client/servers, if already known
     * @param serverName display name, used to match the spoiler server when the id is unknown
     */
    suspend fun unlockPrivateServer(serverHintId: String?, serverName: String?, pin: String): String = withContext(Dispatchers.IO) {
        val servers = fetchSpoilerServers()
        val server = servers.firstOrNull { !serverHintId.isNullOrBlank() && it.serverId == serverHintId }
            ?: servers.firstOrNull { it.available && !serverName.isNullOrBlank() && it.name.equals(serverName, ignoreCase = true) }
            ?: servers.firstOrNull { it.available && !serverName.isNullOrBlank() && (it.name.contains(serverName, true) || serverName.contains(it.name, true)) }
            ?: servers.singleOrNull { it.available }
            ?: throw ApiException("PIN 잠긴 서버를 찾지 못했습니다. 설정 → 서버 응답 진단으로 [SPOILER] 줄을 확인해 주세요.")
        if (!server.available) throw ApiException("'${server.name}' 서버에 연결할 수 없습니다.")

        val base: String
        val bearer: String
        if (server.remote) {
            val homeBase = PrefsStore.serverUrl.trimEnd('/')
            val homeTok = ensureToken()
            val enc = URLEncoder.encode(server.serverId, "UTF-8")
            val raw = try {
                val req = buildRequest("$homeBase/spoiler/client/servers/$enc/token", "POST", homeTok, null, emptyBody = true)
                okHttp.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) throw parseError(text, resp.code, "spoiler/client/servers/$enc/token")
                    text
                }
            } catch (e: ApiException) {
                throw ApiException("원격 서버 토큰을 받지 못했습니다: ${e.message}", e.statusCode)
            }
            val j = runCatching { JSONObject(raw) }.getOrNull()
            val tok = j?.let { firstString(it, "token", "access_token") }
                ?: throw ApiException("원격 서버 토큰을 받지 못했습니다.")
            base = server.baseUrl.ifBlank { j?.let { firstString(it, "base_url", "peer_base_url")?.trimEnd('/') }.orEmpty() }
            if (base.isBlank()) throw ApiException("PIN 서버의 주소를 알 수 없습니다.")
            bearer = tok
        } else {
            base = PrefsStore.serverUrl.trimEnd('/')
            bearer = ensureToken()
        }

        val statusRaw = requestOwner(base, bearer, null, "spoiler/client/status")
        val pinEnabled = runCatching { JSONObject(statusRaw).optBoolean("pin_enabled", false) }.getOrDefault(false)
        if (!pinEnabled) throw ApiException("계정 설정에서 PIN을 먼저 설정해 주세요.")

        val unlockBody = JSONObject().put("pin", pin).toString()
        val unlockRaw = try {
            requestOwner(base, bearer, null, "spoiler/client/unlock", "POST", unlockBody)
        } catch (e: ApiException) {
            throw when (e.statusCode) {
                401, 403 -> ApiException("PIN이 올바르지 않습니다.")
                429 -> ApiException("PIN 입력 시도가 너무 많습니다. 잠시 후 다시 시도해 주세요.")
                else -> e
            }
        }
        val grant = runCatching { JSONObject(unlockRaw) }.getOrNull()
            ?: throw ApiException("PIN 응답을 해석하지 못했습니다.")
        val token = firstString(grant, "token")
            ?: throw ApiException("PIN 응답을 해석하지 못했습니다.")

        val libsRaw = requestOwner(base, bearer, token, "spoiler/client/libraries")
        val libsArr = extractArray(libsRaw, "libraries", "items", "data")
        val now = System.currentTimeMillis()
        val expSec = grant.optLong("expires_in", 1800L).coerceIn(1L, 28_800L)
        val idleSec = grant.optLong("idle_timeout_seconds", 1800L).coerceIn(60L, 28_800L)
        val expiresAtMs = now + expSec * 1000L
        val maxExpiresAtMs = run {
            val e = parseIsoMs(firstString(grant, "expires_at"))
            val m = parseIsoMs(firstString(grant, "max_expires_at"))
            if (e != null && m != null) now + expSec * 1000L + (m - e).coerceIn(0L, 8 * 3_600_000L)
            else now + 8 * 3_600_000L
        }
        val libs = mutableListOf<LibraryInfo>()
        for (i in 0 until libsArr.length()) {
            val o = libsArr.optJSONObject(i) ?: continue
            val id = o.optInt("id", o.optInt("library_id", -1))
            if (id < 0) continue
            val name = firstString(o, "name", "title", "label") ?: "Library $id"
            val type = firstString(o, "type", "kind", "library_type") ?: "movies"
            val count = o.optInt("item_count", o.optInt("count", 0))
            libs += LibraryInfo(
                id = id,
                name = name,
                type = type,
                itemCount = count,
                baseUrl = base,
                locked = false,
                private = true,
                privateServerId = server.serverId,
                privateServerName = server.name
            )
        }

        val previous: PrivateSession?
        synchronized(spoilerLock) {
            previous = privateSession
            privateSession = PrivateSession(
                visitId = UUID.randomUUID().toString(),
                serverId = server.serverId,
                serverName = server.name,
                baseUrl = base,
                bearer = bearer,
                spoilerToken = token,
                expiresAtMs = expiresAtMs,
                maxExpiresAtMs = maxExpiresAtMs,
                idleTimeoutMs = idleSec * 1000L,
                lastRefreshAttemptMs = now,
                libraries = libs
            )
        }
        previous?.let { lockSessionBlocking(it) }
        librariesCache = null
        recordDiag("SPOILER unlock ok server=${server.serverId} libs=${libs.size}")
        "${server.name} 잠금 해제됨"
    }

    // Last diagnostic snapshot for on-headset troubleshooting (no secrets/passwords stored)
    @Volatile
    var lastDiagnostic: String = ""
        private set

    private fun recordDiag(msg: String) {
        lastDiagnostic = (lastDiagnostic + "\n" + msg).trim().takeLast(2400)
    }

    fun clearDiag() {
        lastDiagnostic = ""
    }

    suspend fun runDiagnostics(): String = withContext(Dispatchers.IO) {
        val sb = StringBuilder()
        sb.appendLine("Server: ${PrefsStore.serverUrl}")
        sb.appendLine("Token len: ${getCurrentToken().length}")
        fun probe(label: String, path: String, limit: Int = 320) {
            runCatching {
                val base = PrefsStore.serverUrl
                val tok = getCurrentToken()
                val req = buildRequest("$base$path", "GET", tok, null)
                okHttp.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty().replace("\n", " ")
                    sb.appendLine("[$label] $path -> HTTP ${resp.code} (${body.length}B)")
                    sb.appendLine("  ${body.take(limit)}")
                }
            }.onFailure { e ->
                sb.appendLine("[$label] $path -> ERR: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        probe("FED", "/libraries/federated", limit = 2400)
        probe("FS", "/federation/servers", limit = 1200)
        probe("SPOILER", "/spoiler/client/servers", limit = 1200)
        probe("SPOILER-ST", "/spoiler/client/status", limit = 400)
        probe("LIB", "/libraries")
        probe("HOME", "/home/sections")
        val libs = runCatching { getLibraries(forceRefresh = true) }.getOrDefault(emptyList())
        sb.appendLine("Parsed libs (${libs.size}): ${libs.joinToString { "${it.id}:${it.name}(${it.type},r=${it.remoteServerId})" }}")
        libs.firstOrNull()?.let { first ->
            probe("MOV", "/libraries/${first.id}/movies")
            probe("SHW", "/libraries/${first.id}/shows")
        }
        sb.toString().also { lastDiagnostic = it }
    }

    fun resetSession() {
        PrefsStore.authToken = ""
        PrefsStore.authTokenOwner = ""
        fedTokens.clear()
        librariesCache = null
        synchronized(spoilerLock) {
            privateSession?.let { lockSessionBlocking(it) }
            privateSession = null
        }
        spoilerServers = emptyList()
        federationSnapshot = emptyList()
    }

    fun getCurrentToken(): String {
        val owner = PrefsStore.currentOwnerKey
        return if (PrefsStore.authTokenOwner == owner && PrefsStore.authToken.isNotBlank()) {
            PrefsStore.authToken
        } else ""
    }

    private fun absoluteUrl(originBase: String?, raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty() || s.equals("null", ignoreCase = true)) return null
        if (s.startsWith("http://") || s.startsWith("https://")) return s
        val base = (originBase?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }) ?: PrefsStore.serverUrl
        if (base.isEmpty()) return s
        return if (s.startsWith("/")) "$base$s" else "$base/$s"
    }

    suspend fun ensureToken(): String {
        val existing = getCurrentToken()
        if (existing.isNotEmpty()) return existing
        return login()
    }

    suspend fun login(totpCode: String? = null, challengeToken: String? = null): String =
        loginMutex.withLock {
            withContext(Dispatchers.IO) {
                val base = PrefsStore.serverUrl
                val user = PrefsStore.username
                val pass = PrefsStore.password
                if (base.isEmpty() || user.isEmpty()) {
                    throw ApiException("설정 탭에서 샤이니 서버 주소와 계정을 먼저 입력해 주세요.")
                }

                if (!challengeToken.isNullOrBlank() && !totpCode.isNullOrBlank()) {
                    return@withContext submitTotpInternal(base, user, challengeToken, totpCode)
                }

                val body = JSONObject().apply {
                    put("username", user)
                    put("password", pass)
                    put("device_name", PrefsStore.deviceName)
                    put("app_name", "shynivr")
                }
                val req = buildRequest("$base/auth/login", "POST", null, body.toString())
                okHttp.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        throw parseError(text, resp.code, "/auth/login")
                    }
                    val json = JSONObject(text)
                    val tok = firstString(json, "token", "access_token")
                    if (!tok.isNullOrBlank()) {
                        PrefsStore.authToken = tok
                        PrefsStore.authTokenOwner = "$base".lowercase() + "\n$user"
                        return@withContext tok
                    }
                    val challenge = firstString(json, "challenge_token")
                    if (!challenge.isNullOrBlank()) {
                        throw TotpRequiredException(challenge, "2단계 인증(TOTP) 6자리 번호를 입력해 주세요.")
                    }
                    throw ApiException("로그인 토큰을 받지 못했습니다.")
                }
            }
        }

    private fun submitTotpInternal(base: String, user: String, challengeToken: String, code: String): String {
        val body = JSONObject().apply {
            put("challenge_token", challengeToken)
            put("code", code.trim())
            put("trust_device", true)
        }
        val req = buildRequest("$base/auth/login/totp", "POST", null, body.toString())
        okHttp.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (resp.code == 400) throw TotpWrongCodeException()
            if (!resp.isSuccessful) throw parseError(text, resp.code, "/auth/login/totp")
            val json = JSONObject(text)
            val tok = firstString(json, "token", "access_token")
                ?: throw ApiException("2단계 인증 응답이 올바르지 않습니다.")
            PrefsStore.authToken = tok
            PrefsStore.authTokenOwner = "$base".lowercase() + "\n$user"
            return tok
        }
    }

    suspend fun testConnection(profile: ServerProfile): String = withContext(Dispatchers.IO) {
        val base = profile.trimmedUrl
        if (base.isEmpty() || profile.username.isBlank()) {
            throw ApiException("서버 주소와 아이디를 입력해 주세요.")
        }
        val body = JSONObject().apply {
            put("username", profile.username.trim())
            put("password", profile.password)
            put("device_name", PrefsStore.deviceName)
            put("app_name", "shynivr")
        }
        val req = buildRequest("$base/auth/login", "POST", null, body.toString())
        okHttp.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw parseError(text, resp.code, "/auth/login")
            val json = JSONObject(text)
            val tok = firstString(json, "token", "access_token")
            if (!tok.isNullOrBlank()) {
                PrefsStore.saveServer(profile)
                PrefsStore.authToken = tok
                PrefsStore.authTokenOwner = "${base.lowercase()}\n${profile.username.trim()}"
                return@withContext "연결 성공 (로그인 완료)"
            }
            val ch = firstString(json, "challenge_token")
            if (!ch.isNullOrBlank()) {
                PrefsStore.saveServer(profile)
                throw TotpRequiredException(ch, "2단계 인증(TOTP) 6자리 번호를 입력해 주세요.")
            }
            throw ApiException("서버 응답을 해석할 수 없습니다.")
        }
    }

    suspend fun getLibraries(forceRefresh: Boolean = false): List<LibraryInfo> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            librariesCache?.let { (ts, list) ->
                if (now - ts < LIB_CACHE_TTL_MS && list.isNotEmpty()) return@withContext list
            }
        }
        val libs = mutableListOf<LibraryInfo>()

        // 1. Prefer /libraries/federated
        //    Response: { "servers": [ { "name": ..., "remote": bool, "server_id": N,
        //    "base_url": ..., "reachable": bool, "libraries": [...] } ], "refreshing": bool }
        //    While "refreshing" is true the remote servers' (peer/federated) libraries are still
        //    being fetched, so the first response only contains local libraries. The official
        //    Shyniamp client polls until refreshing becomes false; do the same here so connected
        //    servers (e.g. a second "AV" server) actually show up instead of being cached as missing.
        var fedRaw = runCatching { call("/libraries/federated") }.getOrNull()
        var parseAttempts = 0
        var root: JSONObject? = null
        while (!fedRaw.isNullOrBlank() && parseAttempts < 6) {
            root = runCatching { JSONObject(fedRaw!!) }.getOrNull() ?: break
            if (!root.optBoolean("refreshing", false)) break
            parseAttempts++
            recordDiag("FED refreshing=true (attempt $parseAttempts) - waiting for remote servers")
            Thread.sleep(1200L)
            val next = runCatching { call("/libraries/federated") }.getOrNull()
            if (next.isNullOrBlank()) break
            fedRaw = next
        }
        if (!fedRaw.isNullOrBlank()) {
            root = root ?: runCatching { JSONObject(fedRaw) }.getOrNull()
            val servers = root?.optJSONArray("servers")
            val snap = mutableListOf<FedServerInfo>()
            if (servers != null) {
                var serverCount = 0
                for (si in 0 until servers.length()) {
                    val srv = servers.optJSONObject(si) ?: continue
                    serverCount++
                    val info = parseFedServerObject(srv)
                    snap += info
                    val isRemote = info.remote
                    val rsid = info.serverId
                    val sName = info.name
                    val baseUrl = firstString(srv, "base_url", "server_url", "peer_base_url")?.trimEnd('/')
                    val reachable = info.reachable
                    val serverLocked = info.locked
                    val sLibs = srv.optJSONArray("libraries")
                        ?: srv.optJSONArray("sections")
                        ?: srv.optJSONArray("views")
                    if (sLibs == null) {
                        recordDiag("FED server '$sName' (remote=$isRemote, id=$rsid, reachable=$reachable, locked=$serverLocked) has no libraries array")
                        continue
                    }
                    recordDiag("FED server '$sName' (remote=$isRemote, id=$rsid, reachable=$reachable, locked=$serverLocked): ${sLibs.length()} libraries")
                    if (sLibs.length() == 0) {
                        // Server returned empty libraries: check whether it looks locked even if the flag key is unknown.
                        recordDiag("FED server '$sName' keys=${srv.keys().asSequence().joinToString(",")}")
                    }
                    for (li in 0 until sLibs.length()) {
                        val o = sLibs.optJSONObject(li) ?: continue
                        val id = o.optInt("id", o.optInt("library_id", -1))
                        if (id < 0) continue
                        val name = firstString(o, "name", "title", "label") ?: "Library $id"
                        val type = firstString(o, "type", "kind", "library_type", "media_type") ?: "movies"
                        val count = o.optInt("item_count", o.optInt("count", 0))
                        libs += LibraryInfo(
                            id = id,
                            name = name,
                            type = type,
                            itemCount = count,
                            remoteServerId = rsid,
                            remoteServerName = if (isRemote) sName else null,
                            baseUrl = if (isRemote) baseUrl else null,
                            reachable = reachable,
                            federatedId = firstString(o, "federated_id"),
                            locked = serverLocked || isLockedObject(o)
                        )
                    }
                }
                recordDiag("FED parsed servers=$serverCount, libraries=${libs.size}")
            }
            // Also probe /federation/servers: locked servers may be omitted from the federated
            // libraries payload entirely and only listed here (with a lock/password flag).
            runCatching { call("/federation/servers") }.getOrNull()?.let { fsRaw ->
                val arr = extractArray(fsRaw, "servers", "items", "data")
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val info = parseFedServerObject(o)
                    val exists = snap.any {
                        (info.serverId != null && it.serverId == info.serverId) ||
                            (info.name.isNotBlank() && it.name == info.name)
                    }
                    if (!exists) {
                        snap += info
                        recordDiag("FS extra server '${info.name}' id=${info.serverId} locked=${info.locked} reachable=${info.reachable} keys=${o.keys().asSequence().joinToString(",")}")
                    }
                }
            }
            federationSnapshot = snap
        }

        // 1b. PIN-locked ("spoiler") servers + currently unlocked private libraries.
        val spoilerList = fetchSpoilerServers()
        if (spoilerList.isNotEmpty()) {
            val active = privateSession?.takeIf { System.currentTimeMillis() < it.expiresAtMs }
            val snap = federationSnapshot.toMutableList()
            // The spoiler server hides its libraries from /libraries/federated under the same
            // name (e.g. "AV"); replace that empty entry with the PIN-aware one.
            for (srv in spoilerList) {
                val activeLibs = active?.takeIf { it.serverId == srv.serverId }?.libraries.orEmpty()
                snap.removeAll { !it.spoiler && it.name.equals(srv.name, ignoreCase = true) }
                snap.removeAll { it.spoiler && it.spoilerServerId == srv.serverId }
                snap += FedServerInfo(
                    serverId = null,
                    name = srv.name,
                    remote = srv.remote,
                    locked = activeLibs.isEmpty(),
                    reachable = srv.available,
                    libraryCount = activeLibs.size,
                    spoiler = true,
                    spoilerServerId = srv.serverId,
                    available = srv.available
                )
                if (activeLibs.isNotEmpty()) libs += activeLibs
            }
            federationSnapshot = snap
        }

        // 2. Fallback to /libraries if federated returned nothing
        if (libs.isEmpty()) {
            val raw = call("/libraries")
            val arr = extractArray(raw, "libraries", "items", "data", "results")
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optInt("id", o.optInt("library_id", -1))
                if (id < 0) continue
                val name = firstString(o, "name", "title", "label") ?: "Library $id"
                val type = firstString(o, "type", "kind", "library_type", "media_type") ?: "movies"
                val count = o.optInt("item_count", o.optInt("count", 0))
                libs += LibraryInfo(id = id, name = name, type = type, itemCount = count)
            }
        }

        val videoLibs = libs
            .filter { it.isVideoLibrary }
            .distinctBy { "${it.serverKey}:${it.id}" }
        librariesCache = now to videoLibs
        videoLibs
    }

    suspend fun getHomeSections(): List<HomeSection> = withContext(Dispatchers.IO) {
        val raw = runCatching { call("/home/sections") }
            .onFailure { e -> recordDiag("HOME fail: ${e.message}") }
            .getOrElse { return@withContext emptyList() }
        val arr = extractArray(raw, "sections", "items", "data")
        val sections = mutableListOf<HomeSection>()
        val skipPresets = setOf(
            "quick_picks", "recent_albums", "recent_tracks", "favorite_tracks",
            "top_artists", "music_playlists", "recent_books", "reading_now",
            "audiobooks", "continue_reading", "book_playlists"
        )
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val presetKey = firstString(s, "preset_key", "key").orEmpty().lowercase()
            if (presetKey in skipPresets) continue
            val rawTitle = firstString(s, "title", "name", "label") ?: presetKey
            if (rawTitle.isEmpty()) continue
            val title = rawTitle
            val sType = firstString(s, "type", "kind", "media_type").orEmpty().lowercase()
            if (sType in setOf("music", "album", "albums", "track", "tracks", "artist", "artists", "book", "books", "audiobook", "audiobooks", "playlist", "playlists")) {
                continue
            }
            val itemsArr = s.optJSONArray("items") ?: s.optJSONArray("results") ?: continue
            val items = mutableListOf<MediaItem>()
            for (j in 0 until itemsArr.length()) {
                val itemObj = itemsArr.optJSONObject(j) ?: continue
                val kind = firstString(itemObj, "media_type", "kind", "type").orEmpty().lowercase()
                if (kind in setOf("track", "album", "artist", "book", "comic", "audiobook", "music")) continue
                val libId = itemObj.optInt("library_view_id", itemObj.optInt("library_id", itemObj.optInt("lib", 0)))
                val remoteId = itemObj.optInt("remote_server_id", -1).takeIf { it > 0 }
                val remoteBase = firstString(itemObj, "base_url", "peer_base_url", "server_url")?.trimEnd('/')
                val parsed = parseMediaItem(itemObj, libId, remoteId, remoteBase)
                if (parsed != null) items += parsed
            }
            if (items.isNotEmpty()) {
                sections += HomeSection(
                    id = firstString(s, "id", "preset_key", "key") ?: "sec_$i",
                    title = title,
                    items = items
                )
            }
        }
        sections
    }

    suspend fun getLibraryItems(lib: LibraryInfo, limit: Int = 100, offset: Int = 0): List<MediaItem> =
        withContext(Dispatchers.IO) {
            val isShowLib = lib.type.lowercase() in setOf("show", "shows", "tv", "series", "anime", "drama")
            val primaryPath = if (isShowLib) {
                "/libraries/${lib.id}/shows?limit=$limit&offset=$offset"
            } else {
                "/libraries/${lib.id}/movies?limit=$limit&offset=$offset"
            }
            val fallbackPath = if (isShowLib) {
                "/libraries/${lib.id}/movies?limit=$limit&offset=$offset"
            } else {
                "/libraries/${lib.id}/shows?limit=$limit&offset=$offset"
            }

            fun parseList(raw: String, defaultKind: String): List<MediaItem> {
                val arr = extractArray(raw, "items", "movies", "shows", "results", "data")
                val out = mutableListOf<MediaItem>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    parseMediaItem(o, lib.id, lib.remoteServerId, lib.baseUrl, defaultKind = defaultKind, private = lib.private)?.let {
                        out += it
                    }
                }
                return out
            }

            val primaryKind = if (isShowLib) "show" else "movie"
            val fallbackKind = if (isShowLib) "movie" else "show"
            val errors = mutableListOf<String>()

            fun tryPath(path: String, kind: String): List<MediaItem> {
                return try {
                    val raw = callFor(lib.ref, path)
                    val parsed = parseList(raw, kind)
                    if (parsed.isEmpty()) {
                        recordDiag("Empty $path (${raw.length}B): ${raw.replace("\n", " ").take(180)}")
                    }
                    parsed
                } catch (e: Exception) {
                    errors += "$path -> ${e.message}"
                    recordDiag("ERR $path -> ${e.message}")
                    emptyList()
                }
            }

            val attempts = listOf(
                primaryPath to primaryKind,
                primaryPath.substringBefore("?") to primaryKind,
                fallbackPath to fallbackKind,
                fallbackPath.substringBefore("?") to fallbackKind
            ).distinct()

            for ((p, k) in attempts) {
                val res = tryPath(p, k)
                if (res.isNotEmpty()) return@withContext res
            }
            if (errors.isNotEmpty()) {
                throw ApiException("라이브러리 '${lib.name}' 불러오기 실패:\n${errors.first()}")
            }
            emptyList()
        }

    suspend fun searchAll(query: String): List<MediaItem> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext emptyList()
        val enc = URLEncoder.encode(q, "UTF-8")
        val libs = getLibraries().filter { it.isVideoLibrary }
        val results = mutableListOf<MediaItem>()
        for (lib in libs) {
            val raw = runCatching { callFor(lib.ref, "/libraries/${lib.id}/search?q=$enc&limit=40") }.getOrNull() ?: continue
            val root = runCatching { JSONObject(raw) }.getOrNull()
            val buckets = mutableListOf<JSONArray>()
            if (root != null) {
                for (key in listOf("movies", "shows", "episodes", "videos", "items", "results", "data")) {
                    root.optJSONArray(key)?.let { buckets += it }
                }
            } else {
                runCatching { JSONArray(raw) }.getOrNull()?.let { buckets += it }
            }
            for (arr in buckets) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val kind = firstString(o, "kind", "type", "media_type").orEmpty().lowercase()
                    if (kind in setOf("track", "album", "artist", "book", "comic", "audiobook")) continue
                    parseMediaItem(o, lib.id, lib.remoteServerId, lib.baseUrl, private = lib.private)?.let { results += it }
                }
            }
        }
        results.distinctBy { "${it.libraryId}:${it.kind}:${it.id}" }
    }

    suspend fun getMovieDetail(item: MediaItem): MediaItem = withContext(Dispatchers.IO) {
        val raw = runCatching { callFor(item.ref, "/libraries/${item.libraryId}/movies/${item.id}") }.getOrNull()
            ?: return@withContext item
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return@withContext item
        parseMediaItem(o, item.libraryId, item.remoteServerId, item.remoteBaseUrl, defaultKind = "movie", private = item.private) ?: item
    }

    suspend fun getSeasons(show: MediaItem): List<SeasonInfo> = withContext(Dispatchers.IO) {
        val raw = runCatching { callFor(show.ref, "/libraries/${show.libraryId}/shows/${show.id}/seasons") }
            .getOrElse { return@withContext emptyList() }
        val arr = extractArray(raw, "seasons", "items", "data")
        val list = mutableListOf<SeasonInfo>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optInt("id", o.optInt("season_id", -1))
            if (id < 0) continue
            val num = o.optInt("season_number", o.optInt("number", o.optInt("index", i + 1)))
            val title = firstString(o, "title", "name") ?: "시즌 $num"
            val count = o.optInt("episode_count", o.optInt("count", 0))
            val poster = absoluteUrl(show.remoteBaseUrl, firstString(o, "poster_url", "poster", "thumb", "image"))
            list += SeasonInfo(id = id, seasonNumber = num, title = title, episodeCount = count, posterUrl = poster)
        }
        list.sortedBy { it.seasonNumber }
    }

    suspend fun getEpisodes(show: MediaItem, seasonId: Int? = null): List<MediaItem> = withContext(Dispatchers.IO) {
        val path = if (seasonId != null) {
            "/libraries/${show.libraryId}/shows/${show.id}/seasons/$seasonId/episodes"
        } else {
            "/libraries/${show.libraryId}/shows/${show.id}/episodes"
        }
        val raw = runCatching { callFor(show.ref, path) }.getOrElse { return@withContext emptyList() }
        val arr = extractArray(raw, "episodes", "items", "data")
        val list = mutableListOf<MediaItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            parseMediaItem(o, show.libraryId, show.remoteServerId, show.remoteBaseUrl, defaultKind = "episode", private = show.private)?.let {
                list += it.copy(showId = show.id, private = show.private)
            }
        }
        list.sortedWith(compareBy({ it.seasonNumber ?: 0 }, { it.episodeNumber ?: 0 }, { it.id }))
    }

    suspend fun resolvePlayback(item: MediaItem): ResolvedPlayback = withContext(Dispatchers.IO) {
        val priv = if (item.ref.private) currentPrivateSession() else null
        val base = when {
            priv != null -> priv.baseUrl
            item.ref.isRemote -> peerBase(item.ref)
            else -> PrefsStore.serverUrl
        }
        val tok = when {
            priv != null -> priv.bearer
            item.ref.isRemote -> fedBrowseToken(item.ref)
            else -> ensureToken()
        }
        val spoilerTok = priv?.spoilerToken
        val headers = buildMap {
            put("Authorization", "Bearer $tok")
            put("X-Device-Id", PrefsStore.deviceId)
            if (!spoilerTok.isNullOrBlank()) {
                put("X-Shyni-Spoiler", spoilerTok)
                put("Cache-Control", "no-store")
            }
        }

        // 1. Resolve primary partId, viewItemId, libraryViewId, librarySectionId, filename
        var partId = item.partId
        var filename = item.filename
        var durationSec = item.durationSec
        var libViewId: Int? = item.libraryId.takeIf { it > 0 }
        var viewItemId: Int? = item.viewItemId
        var sectionId: Int? = item.librarySectionId

        // Try movie detail first if movie and missing parts/ids
        if (!item.isShow && item.kind.lowercase() in setOf("movie", "video") && (partId == null || partId <= 0 || viewItemId == null)) {
            val mdRaw = runCatching { callFor(item.ref, "/libraries/${item.libraryId}/movies/${item.id}") }.getOrNull()
            if (!mdRaw.isNullOrBlank()) {
                val md = runCatching { JSONObject(mdRaw) }.getOrNull()
                if (md != null) {
                    if (libViewId == null) libViewId = firstInt(md, "library_view_id", "library_id").takeIf { it > 0 }
                    if (viewItemId == null) viewItemId = firstInt(md, "view_item_id").takeIf { it > 0 }
                    if (sectionId == null) sectionId = firstInt(md, "library_section_id").takeIf { it > 0 }
                    val partsArr = md.optJSONArray("parts")
                    if (partsArr != null && partsArr.length() > 0) {
                        val p0 = partsArr.optJSONObject(0)
                        if (p0 != null) {
                            if (partId == null || partId <= 0) partId = firstInt(p0, "id", "part_id", "media_part_id").takeIf { it > 0 }
                            if (filename.isNullOrBlank()) filename = firstString(p0, "file", "filename", "path", "name")
                            if (durationSec <= 0.0) {
                                durationSec = firstDouble(p0, "duration_sec", "duration_seconds", "duration")
                                    ?: ((firstDouble(p0, "duration_ms") ?: 0.0) / 1000.0)
                            }
                        }
                    }
                    // Check playback_target.part_id if present
                    val target = md.optJSONObject("playback_target")
                    if (target != null && (partId == null || partId <= 0)) {
                        partId = firstInt(target, "part_id", "primary_part_id", "id").takeIf { it > 0 }
                    }
                }
            }
        }

        // Fallback to primary_part endpoint (matches ShyniApi.swift exactly!)
        val ppRaw = runCatching { callFor(item.ref, "/libraries/${item.libraryId}/items/${item.id}/primary_part") }.getOrNull()
        if (!ppRaw.isNullOrBlank()) {
            val pp = runCatching { JSONObject(ppRaw) }.getOrNull()
            if (pp != null) {
                if (partId == null || partId <= 0) partId = firstInt(pp, "part_id", "id", "media_part_id").takeIf { it > 0 }
                firstInt(pp, "library_view_id").takeIf { it > 0 }?.let { libViewId = it }
                firstInt(pp, "view_item_id").takeIf { it > 0 }?.let { viewItemId = it }
                firstInt(pp, "library_section_id").takeIf { it > 0 }?.let { sectionId = it }
                if (filename.isNullOrBlank()) filename = firstString(pp, "file", "filename", "path", "name")
                if (durationSec <= 0.0) {
                    durationSec = firstDouble(pp, "duration_sec", "duration_seconds", "duration")
                        ?: ((firstDouble(pp, "duration_ms") ?: 0.0) / 1000.0)
                }
            }
        }

        val resolvedPartId = partId ?: throw ApiException("재생할 파일(part_id)을 찾지 못했습니다. (item=${item.id}, lib=${item.libraryId})")

        // 2. Request stream ticket with fallback query param combinations (matches ShyniApi.swift)
        val queryAttempts = buildList {
            if (libViewId != null && viewItemId != null) add("?library_view_id=$libViewId&view_item_id=$viewItemId")
            if (libViewId != null) add("?library_view_id=$libViewId")
            if (sectionId != null) add("?library_section_id=$sectionId")
            add("")
        }.distinct()

        var streamUrl: String? = null
        var lastTicketErr: String? = null
        for (q in queryAttempts) {
            try {
                val ticketRaw = callFor(item.ref, "/stream-ticket/$resolvedPartId$q", method = "POST")
                val tj = runCatching { JSONObject(ticketRaw) }.getOrNull()
                if (tj != null) {
                    val directUrl = firstString(tj, "stream_url", "url", "playback_url")
                    val ticket = firstString(tj, "stream_ticket", "ticket")
                    streamUrl = when {
                        !directUrl.isNullOrBlank() -> absoluteUrl(base, directUrl)
                        !ticket.isNullOrBlank() -> {
                            val enc = URLEncoder.encode(ticket, "UTF-8")
                            "$base/stream/$resolvedPartId?ticket=$enc"
                        }
                        else -> null
                    }
                    if (!streamUrl.isNullOrBlank()) break
                }
            } catch (e: Exception) {
                lastTicketErr = "$q -> ${e.message}"
                recordDiag("Ticket fail /stream-ticket/$resolvedPartId$q -> ${e.message}")
            }
        }
        if (streamUrl.isNullOrBlank()) {
            // Final fallback: direct stream URL with Bearer header
            streamUrl = "$base/stream/$resolvedPartId"
            recordDiag("Ticket fallback direct stream: $lastTicketErr")
        }

        // 3. Load external / embedded subtitle list
        val subtitles = loadSubtitles(item.ref, base, resolvedPartId, tok)

        // 4. Auto-detect VR projection / stereo mode from title & filename
        val (proj, stereo) = VrDetector.detect(item.title, filename)

        ResolvedPlayback(
            streamUrl = streamUrl,
            headers = headers,
            partId = resolvedPartId,
            itemId = item.id,
            libraryId = item.libraryId,
            title = item.title,
            filename = filename,
            startPositionMs = (item.progressSec * 1000.0).toLong().coerceAtLeast(0L),
            durationMs = (durationSec * 1000.0).toLong().coerceAtLeast(0L),
            subtitles = subtitles,
            serverBaseUrl = base,
            authToken = tok,
            deviceId = PrefsStore.deviceId,
            isRemote = item.ref.isRemote,
            spoilerToken = spoilerTok.orEmpty(),
            detectedProjection = proj,
            detectedStereo = stereo
        )
    }

    private fun loadSubtitles(ref: LibRef, base: String, partId: Int, tok: String): List<SubtitleTrack> {
        val raw = runCatching { callForBlocking(ref, "/subtitles/$partId") }.getOrNull() ?: return emptyList()
        val arr = extractArray(raw, "subtitles", "tracks", "items", "data")
        val list = mutableListOf<SubtitleTrack>()
        val encTok = URLEncoder.encode(tok, "UTF-8")
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = firstString(o, "id", "subtitle_id") ?: "$i"
            val lang = firstString(o, "lang_code", "language", "lang")
            val format = firstString(o, "format", "codec", "ext")?.lowercase()
            val label = firstString(o, "display_name", "title", "label", "name")
                ?: listOfNotNull(lang?.uppercase(), format?.uppercase()).joinToString(" · ").ifEmpty { "자막 ${i + 1}" }
            val rawUrl = firstString(o, "url", "raw_url", "download_url")
            val isExt = o.optBoolean("is_external", rawUrl != null)
            val streamIdx = o.optInt("stream_index", -1).takeIf { it >= 0 }
            val finalUrl = when {
                !rawUrl.isNullOrBlank() -> absoluteUrl(base, rawUrl)
                streamIdx != null -> "$base/subtitles/track/$partId/$streamIdx?format=vtt&ticket=$encTok"
                else -> "$base/subtitles/raw/$partId/$id?ticket=$encTok"
            }
            list += SubtitleTrack(
                id = id,
                label = label,
                language = lang,
                format = format,
                url = finalUrl,
                isExternal = isExt,
                streamIndex = streamIdx
            )
        }
        return list
    }

    /**
     * Reports playback progress using explicit credentials so it also works
     * cleanly from the isolated :vr player process.
     */
    suspend fun reportProgress(
        serverBaseUrl: String,
        authToken: String,
        deviceId: String,
        itemId: Int,
        libraryId: Int,
        partId: Int?,
        positionMs: Long,
        durationMs: Long,
        state: String, // "playing", "paused", "stopped"
        spoilerToken: String = ""
    ) = withContext(Dispatchers.IO) {
        if (serverBaseUrl.isBlank() || authToken.isBlank() || itemId <= 0) return@withContext
        val body = JSONObject().apply {
            put("item_id", itemId)
            put("library_id", libraryId)
            if (partId != null && partId > 0) put("part_id", partId)
            put("position_ms", positionMs.coerceAtLeast(0L))
            put("position_seconds", positionMs.coerceAtLeast(0L) / 1000.0)
            if (durationMs > 0L) {
                put("duration_ms", durationMs)
                put("duration_seconds", durationMs / 1000.0)
            }
            put("state", state)
        }
        val rb = Request.Builder()
            .url("${serverBaseUrl.trimEnd('/')}/playback/progress")
            .addHeader("Authorization", "Bearer $authToken")
            .addHeader("X-Device-Id", deviceId)
            .post(body.toString().toRequestBody(jsonMediaType))
        if (spoilerToken.isNotBlank()) {
            rb.addHeader("X-Shyni-Spoiler", spoilerToken)
            rb.header("Cache-Control", "no-store")
        }
        val req = rb.build()
        runCatching { okHttp.newCall(req).execute().close() }
    }

    // ---- Internal HTTP / Federation helpers ----

    /** Auth headers needed to load artwork/subtitles for the given URL (home, federated or private). */
    fun imageHeaders(url: String): Map<String, String> {
        val headers = mutableMapOf<String, String>()
        val homeBase = PrefsStore.serverUrl.trimEnd('/')
        val ps = privateSession
        if (ps != null && System.currentTimeMillis() < ps.expiresAtMs && ps.baseUrl.isNotEmpty() && url.startsWith(ps.baseUrl)) {
            headers["Authorization"] = "Bearer ${ps.bearer}"
            headers["X-Device-Id"] = PrefsStore.deviceId
            headers["X-Shyni-Spoiler"] = ps.spoilerToken
            headers["Cache-Control"] = "no-store"
        } else if (homeBase.isNotEmpty() && url.startsWith(homeBase)) {
            val tok = getCurrentToken()
            if (tok.isNotEmpty()) {
                headers["Authorization"] = "Bearer $tok"
                headers["X-Device-Id"] = PrefsStore.deviceId
            }
        }
        return headers
    }

    private fun buildRequest(
        url: String,
        method: String,
        token: String?,
        bodyJson: String?,
        spoilerToken: String? = null,
        emptyBody: Boolean = false
    ): Request {
        val builder = Request.Builder()
            .url(url)
            .addHeader("X-Device-Id", PrefsStore.deviceId)
        if (!token.isNullOrBlank()) {
            builder.addHeader("Authorization", "Bearer $token")
        }
        if (!spoilerToken.isNullOrBlank()) {
            builder.addHeader("X-Shyni-Spoiler", spoilerToken)
            builder.header("Cache-Control", "no-store")
        }
        when (method.uppercase()) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            else -> {
                val body = when {
                    bodyJson != null -> bodyJson.toRequestBody(jsonMediaType)
                    emptyBody -> ByteArray(0).toRequestBody(null)
                    else -> "{}".toRequestBody(jsonMediaType)
                }
                builder.method(method.uppercase(), body)
            }
        }
        return builder.build()
    }

    private fun fedBrowseToken(ref: LibRef, force: Boolean = false): String {
        val serverId = ref.remoteServerId ?: return getCurrentToken()
        val key = "$serverId:${ref.lib}"
        val now = System.currentTimeMillis()
        if (!force) {
            fedTokens[key]?.let { (tok, exp, _) ->
                if (exp - 60_000L > now) return tok
            }
        }
        val raw = call("/federation/servers/$serverId/browse-token?library_id=${ref.lib}", method = "POST")
        val j = JSONObject(raw)
        val tok = firstString(j, "token", "browse_token", "access_token")
            ?: throw ApiException("원격 서버 토큰을 받지 못했습니다.")
        val expIn = firstDouble(j, "expires_in")
        val expMs = if (expIn != null) now + (expIn * 1000.0).toLong().coerceAtMost(43_200_000L)
        else now + 39_600_000L
        val base = ref.baseUrl?.trimEnd('/') ?: firstString(j, "base_url", "peer_base_url")?.trimEnd('/').orEmpty()
        fedTokens[key] = Triple(tok, expMs, base)
        return tok
    }

    private fun peerBase(ref: LibRef): String {
        ref.baseUrl?.trimEnd('/')?.takeIf { it.isNotEmpty() }?.let { return it }
        val key = "${ref.remoteServerId}:${ref.lib}"
        fedTokens[key]?.third?.takeIf { it.isNotEmpty() }?.let { return it }
        fedBrowseToken(ref)
        return fedTokens[key]?.third?.takeIf { it.isNotEmpty() } ?: PrefsStore.serverUrl
    }

    private fun call(path: String, method: String = "GET", bodyJson: String? = null, retryAuth: Boolean = true): String {
        val base = PrefsStore.serverUrl
        if (base.isEmpty()) throw ApiException("설정 탭에서 샤이니 서버를 먼저 등록해 주세요.")
        val tok = getCurrentToken()
        if (tok.isEmpty()) throw ApiException("로그인이 필요합니다. 설정 탭에서 연결해 주세요.", 401)
        val url = if (path.startsWith("http")) path else "$base$path"
        val req = buildRequest(url, method, tok, bodyJson)
        okHttp.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (resp.code == 401 && retryAuth) {
                PrefsStore.authToken = ""
                // Synchronous retry only if password login works without TOTP
                val reloginOk = runCatching {
                    val lb = JSONObject().apply {
                        put("username", PrefsStore.username)
                        put("password", PrefsStore.password)
                        put("device_name", PrefsStore.deviceName)
                        put("app_name", "shynivr")
                    }
                    val lr = buildRequest("$base/auth/login", "POST", null, lb.toString())
                    okHttp.newCall(lr).execute().use { r ->
                        if (!r.isSuccessful) return@use false
                        val j = JSONObject(r.body?.string().orEmpty())
                        val newTok = firstString(j, "token", "access_token") ?: return@use false
                        PrefsStore.authToken = newTok
                        PrefsStore.authTokenOwner = PrefsStore.currentOwnerKey
                        true
                    }
                }.getOrDefault(false)
                if (reloginOk) return call(path, method, bodyJson, retryAuth = false)
            }
            if (!resp.isSuccessful) throw parseError(text, resp.code, path)
            return text
        }
    }

    private fun callFor(ref: LibRef, path: String, method: String = "GET", bodyJson: String? = null): String {
        return callForBlocking(ref, path, method, bodyJson)
    }

    private fun callForBlocking(ref: LibRef, path: String, method: String = "GET", bodyJson: String? = null, retry: Boolean = true): String {
        if (ref.private) {
            val s = currentPrivateSession()
            val req = buildRequest("${s.baseUrl.trimEnd('/')}$path", method, s.bearer, bodyJson, s.spoilerToken)
            okHttp.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw parseError(text, resp.code, path)
                return text
            }
        }
        if (!ref.isRemote) return call(path, method, bodyJson)
        val base = peerBase(ref)
        val tok = fedBrowseToken(ref, force = !retry)
        val req = buildRequest("$base$path", method, tok, bodyJson)
        okHttp.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (resp.code == 401 && retry) return callForBlocking(ref, path, method, bodyJson, retry = false)
            if (!resp.isSuccessful) throw parseError(text, resp.code, path)
            return text
        }
    }

    // ---- JSON helpers ----

    private fun parseMediaItem(
        o: JSONObject,
        defaultLibId: Int,
        remoteServerId: Int?,
        remoteBaseUrl: String?,
        defaultKind: String = "movie",
        private: Boolean = false
    ): MediaItem? {
        val id = firstInt(o, "id", "metadata_item_id", "item_id", "media_id", "view_item_id")
        if (id <= 0) return null
        val libId = firstInt(o, "library_view_id", "library_id", "lib").takeIf { it > 0 } ?: defaultLibId
        val title = firstString(o, "title", "card_title", "show_title", "name", "display_title") ?: return null
        val kind = firstString(o, "media_type", "kind", "type", "entry_type") ?: defaultKind
        val base = remoteBaseUrl ?: PrefsStore.serverUrl
        val poster = absoluteUrl(base, firstString(o, "thumb_url", "poster_url", "poster", "show_thumb_url", "cover_url", "thumb", "thumbnail", "image_url", "image"))
        val backdrop = absoluteUrl(base, firstString(o, "art_url", "backdrop_url", "backdrop", "banner_url", "fanart", "theme_url"))
        val dur = firstDouble(o, "duration_sec", "duration_seconds", "duration")
            ?: ((firstDouble(o, "duration_ms") ?: 0.0) / 1000.0)
        val prog = firstDouble(o, "progress_sec", "progress_seconds", "resume_seconds", "position_seconds")
            ?: ((firstDouble(o, "progress_ms", "position_ms", "view_offset") ?: 0.0) / 1000.0)
        var partId = firstInt(o, "primary_part_id", "part_id", "media_part_id").takeIf { it > 0 }
        var file = firstString(o, "filename", "file", "file_name", "path")
        var resolvedDur = dur
        val partsArr = o.optJSONArray("parts")
        if (partsArr != null && partsArr.length() > 0) {
            val p0 = partsArr.optJSONObject(0)
            if (p0 != null) {
                if (partId == null) partId = firstInt(p0, "id", "part_id").takeIf { it > 0 }
                if (file.isNullOrBlank()) file = firstString(p0, "file", "filename", "path", "name")
                if (resolvedDur <= 0.0) {
                    resolvedDur = firstDouble(p0, "duration_sec", "duration_seconds", "duration")
                        ?: ((firstDouble(p0, "duration_ms") ?: 0.0) / 1000.0)
                }
            }
        }
        val year = o.optInt("year", 0).takeIf { it in 1900..2100 }
        val rating = firstDouble(o, "rating", "score", "vote_average")
        val seasonNum = firstInt(o, "season_number", "season").takeIf { it >= 0 }
        val epNum = firstInt(o, "episode_number", "episode").takeIf { it >= 0 }
        return MediaItem(
            id = id,
            libraryId = libId,
            title = title,
            originalTitle = firstString(o, "original_title"),
            kind = kind,
            year = year,
            overview = firstString(o, "summary", "overview", "plot", "description", "tagline"),
            posterUrl = poster,
            backdropUrl = backdrop ?: poster,
            durationSec = resolvedDur.coerceAtLeast(0.0),
            progressSec = prog.coerceAtLeast(0.0),
            rating = rating,
            partId = partId,
            filename = file,
            resolutionLabel = firstString(o, "resolution", "video_resolution", "edition"),
            codecLabel = firstString(o, "video_codec", "codec"),
            remoteServerId = if (private) null else (remoteServerId ?: o.optInt("remote_server_id", -1).takeIf { it > 0 }),
            remoteBaseUrl = if (private) (remoteBaseUrl ?: PrefsStore.serverUrl) else remoteBaseUrl,
            seasonNumber = seasonNum,
            episodeNumber = epNum,
            viewItemId = firstInt(o, "view_item_id").takeIf { it > 0 },
            librarySectionId = firstInt(o, "library_section_id").takeIf { it > 0 },
            private = private
        )
    }

    private fun firstInt(o: JSONObject, vararg keys: String): Int {
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            val v = o.optInt(k, Int.MIN_VALUE)
            if (v != Int.MIN_VALUE) return v
        }
        return -1
    }

    private fun extractArray(raw: String, vararg keys: String): JSONArray {
        val trimmed = raw.trim()
        if (trimmed.startsWith("[")) return runCatching { JSONArray(trimmed) }.getOrDefault(JSONArray())
        val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return JSONArray()
        for (k in keys) {
            obj.optJSONArray(k)?.let { return it }
        }
        return JSONArray()
    }

    private fun firstString(o: JSONObject, vararg keys: String): String? {
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            val v = o.optString(k, "").trim()
            if (v.isNotEmpty() && !v.equals("null", ignoreCase = true)) return v
        }
        return null
    }

    private fun firstDouble(o: JSONObject, vararg keys: String): Double? {
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            val v = o.optDouble(k, Double.NaN)
            if (!v.isNaN()) return v
        }
        return null
    }

    private fun parseError(text: String, status: Int, path: String): ApiException {
        val detail = runCatching {
            val j = JSONObject(text)
            firstString(j, "detail", "message", "error")
        }.getOrNull()
        return ApiException(detail ?: "요청 실패 ($status): $path", status)
    }
}
