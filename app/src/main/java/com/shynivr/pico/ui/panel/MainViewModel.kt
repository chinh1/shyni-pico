package com.shynivr.pico.ui.panel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shynivr.pico.data.ApiException
import com.shynivr.pico.data.AppUpdater
import com.shynivr.pico.data.HomeSection
import com.shynivr.pico.data.UpdateInfo
import com.shynivr.pico.data.LibraryInfo
import com.shynivr.pico.data.MediaItem
import com.shynivr.pico.data.PrefsStore
import com.shynivr.pico.data.ResolvedPlayback
import com.shynivr.pico.data.SeasonInfo
import com.shynivr.pico.data.ServerProfile
import com.shynivr.pico.data.ShyniApi
import com.shynivr.pico.data.TotpRequiredException
import com.shynivr.pico.data.TotpWrongCodeException
import com.shynivr.pico.data.VrDetector
import com.shynivr.pico.data.VrPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class PanelTab(val label: String) {
    HOME("홈"),
    LIBRARIES("라이브러리"),
    SEARCH("검색"),
    SETTINGS("설정")
}

data class MainUiState(
    val tab: PanelTab = PanelTab.HOME,
    val loading: Boolean = false,
    val error: String? = null,
    val statusMessage: String? = null,
    val loggedIn: Boolean = false,
    val homeSections: List<HomeSection> = emptyList(),
    val libraries: List<LibraryInfo> = emptyList(),
    val fedServers: List<com.shynivr.pico.data.FedServerInfo> = emptyList(),
    val selectedLibrary: LibraryInfo? = null,
    val libraryItems: List<MediaItem> = emptyList(),
    val searchQuery: String = "",
    val searchResults: List<MediaItem> = emptyList(),
    val selectedItem: MediaItem? = null,
    val seasons: List<SeasonInfo> = emptyList(),
    val selectedSeasonId: Int? = null,
    val episodes: List<MediaItem> = emptyList(),
    val resolvingPlayback: Boolean = false,
    val totpChallenge: String? = null,
    val totpMessage: String = "",
    val vrPrefs: VrPreferences = VrPreferences(),
    val diagnosticText: String = "",
    val updateInfo: UpdateInfo? = null,
    val checkingUpdate: Boolean = false,
    val updateProgress: Float? = null,
    val updateStatus: String? = null
)

class MainViewModel : ViewModel() {
    private val _state = MutableStateFlow(MainUiState(vrPrefs = PrefsStore.loadVrPrefs()))
    val state: StateFlow<MainUiState> = _state.asStateFlow()

    init {
        if (PrefsStore.hasServerConfig) {
            autoConnectAndLoad()
        } else {
            _state.update { it.copy(tab = PanelTab.SETTINGS) }
        }
        checkForUpdate(silent = true)
    }

    fun selectTab(tab: PanelTab) {
        _state.update { it.copy(tab = tab, error = null) }
        if (tab == PanelTab.LIBRARIES && _state.value.libraries.isEmpty() && _state.value.loggedIn) {
            loadLibraries()
        }
    }

    fun clearMessage() {
        _state.update { it.copy(error = null, statusMessage = null) }
    }

    fun autoConnectAndLoad() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            try {
                ShyniApi.ensureToken()
                _state.update { it.copy(loggedIn = true) }
                refreshAll()
            } catch (e: TotpRequiredException) {
                _state.update {
                    it.copy(loading = false, totpChallenge = e.challengeToken, totpMessage = e.promptMessage)
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(loading = false, loggedIn = false, error = e.message, tab = PanelTab.SETTINGS)
                }
            }
        }
    }

    fun connectServer(profile: ServerProfile) {
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null, statusMessage = null) }
            try {
                val msg = ShyniApi.testConnection(profile)
                _state.update { it.copy(loggedIn = true, statusMessage = msg, tab = PanelTab.HOME) }
                refreshAll()
            } catch (e: TotpRequiredException) {
                _state.update {
                    it.copy(loading = false, totpChallenge = e.challengeToken, totpMessage = e.promptMessage)
                }
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = e.message ?: "연결 실패") }
            }
        }
    }

    fun submitTotp(code: String) {
        val ch = _state.value.totpChallenge ?: return
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            try {
                ShyniApi.login(totpCode = code, challengeToken = ch)
                _state.update {
                    it.copy(
                        loggedIn = true,
                        totpChallenge = null,
                        totpMessage = "",
                        statusMessage = "2단계 인증 완료",
                        tab = PanelTab.HOME
                    )
                }
                refreshAll()
            } catch (e: TotpWrongCodeException) {
                _state.update { it.copy(loading = false, totpMessage = e.message ?: "인증번호가 틀렸습니다.") }
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, totpChallenge = null, error = e.message) }
            }
        }
    }

    fun dismissTotp() {
        _state.update { it.copy(totpChallenge = null, totpMessage = "") }
    }

    fun refreshAll() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            try {
                val libs = ShyniApi.getLibraries(forceRefresh = true)
                val sections = ShyniApi.getHomeSections()
                val firstLib = libs.firstOrNull()
                val firstItems = if (firstLib != null) {
                    runCatching { ShyniApi.getLibraryItems(firstLib) }.getOrDefault(emptyList())
                } else emptyList()
                _state.update {
                    it.copy(
                        loading = false,
                        loggedIn = true,
                        libraries = libs,
                        fedServers = ShyniApi.getFederationSnapshot(),
                        homeSections = sections,
                        selectedLibrary = it.selectedLibrary ?: firstLib,
                        libraryItems = if (it.selectedLibrary == null) firstItems else it.libraryItems
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = e.message) }
            }
        }
    }

    private fun loadLibraries() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            try {
                val libs = ShyniApi.getLibraries()
                val sel = libs.firstOrNull()
                val items = if (sel != null) ShyniApi.getLibraryItems(sel) else emptyList()
                _state.update { it.copy(loading = false, libraries = libs, fedServers = ShyniApi.getFederationSnapshot(), selectedLibrary = sel, libraryItems = items) }
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = e.message) }
            }
        }
    }

    fun selectLibrary(lib: LibraryInfo) {
        viewModelScope.launch {
            _state.update { it.copy(selectedLibrary = lib, loading = true, error = null) }
            try {
                val items = ShyniApi.getLibraryItems(lib)
                _state.update { it.copy(loading = false, libraryItems = items) }
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = e.message) }
            }
        }
    }

    /** Unlocks a PIN-protected ("spoiler") library server and reloads its libraries. */
    fun unlockFedServer(
        server: com.shynivr.pico.data.FedServerInfo,
        pin: String,
        onResult: (Boolean, String) -> Unit
    ) {
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null, statusMessage = null) }
            try {
                val msg = ShyniApi.unlockPrivateServer(server.spoilerServerId, server.name, pin)
                val libs = ShyniApi.getLibraries(forceRefresh = true)
                val sections = ShyniApi.getHomeSections()
                _state.update {
                    it.copy(
                        loading = false,
                        libraries = libs,
                        fedServers = ShyniApi.getFederationSnapshot(),
                        homeSections = sections,
                        statusMessage = msg,
                        error = null,
                        selectedLibrary = it.selectedLibrary ?: libs.firstOrNull()
                    )
                }
                onResult(true, msg)
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = e.message) }
                onResult(false, e.message ?: "잠금 해제 실패")
            }
        }
    }

    fun updateSearchQuery(q: String) {
        _state.update { it.copy(searchQuery = q) }
    }

    fun runSearch() {
        val q = _state.value.searchQuery.trim()
        if (q.isEmpty()) return
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            try {
                val res = ShyniApi.searchAll(q)
                _state.update { it.copy(loading = false, searchResults = res) }
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = e.message) }
            }
        }
    }

    fun openItem(item: MediaItem) {
        _state.update { it.copy(selectedItem = item, seasons = emptyList(), episodes = emptyList(), selectedSeasonId = null) }
        viewModelScope.launch {
            if (item.isShow) {
                val seasons = ShyniApi.getSeasons(item)
                val firstSeasonId = seasons.firstOrNull()?.id
                val eps = ShyniApi.getEpisodes(item, firstSeasonId)
                _state.update { it.copy(seasons = seasons, selectedSeasonId = firstSeasonId, episodes = eps) }
            } else {
                val detail = ShyniApi.getMovieDetail(item)
                _state.update { it.copy(selectedItem = detail) }
            }
        }
    }

    fun selectSeason(seasonId: Int) {
        val show = _state.value.selectedItem ?: return
        viewModelScope.launch {
            _state.update { it.copy(selectedSeasonId = seasonId, loading = true) }
            val eps = ShyniApi.getEpisodes(show, seasonId)
            _state.update { it.copy(loading = false, episodes = eps) }
        }
    }

    fun closeItem() {
        _state.update { it.copy(selectedItem = null, seasons = emptyList(), episodes = emptyList()) }
    }

    fun resolveAndLaunch(item: MediaItem, onReady: (ResolvedPlayback) -> Unit) {
        viewModelScope.launch {
            _state.update { it.copy(resolvingPlayback = true, error = null) }
            try {
                val resolved = ShyniApi.resolvePlayback(item)
                _state.update { it.copy(resolvingPlayback = false) }
                onReady(resolved)
            } catch (e: ApiException) {
                _state.update { it.copy(resolvingPlayback = false, error = e.message) }
            } catch (e: Exception) {
                _state.update { it.copy(resolvingPlayback = false, error = e.message ?: "재생 주소를 가져오지 못했습니다.") }
            }
        }
    }

    fun resolveDirectUrl(url: String, title: String = "테스트 영상"): ResolvedPlayback {
        val (proj, stereo) = VrDetector.detect(title, url)
        return ResolvedPlayback(
            streamUrl = url.trim(),
            itemId = 0,
            libraryId = 0,
            title = title,
            filename = url.trim(),
            detectedProjection = proj,
            detectedStereo = stereo
        )
    }

    /**
     * Merges the settings-screen fields into the latest stored preferences instead of
     * overwriting the whole object, so values changed inside the :vr player process
     * (dim, sharpness, passthrough, projection during playback, ...) are preserved.
     */
    fun saveVrPrefs(
        projectionId: Int? = null,
        stereoId: Int? = null,
        screenDistance: Float? = null,
        screenScale: Float? = null,
        curvature: Float? = null,
        screenTiltDeg: Float? = null,
        saturation: Float? = null,
        colorTemp: Float? = null,
        subtitleSizeSp: Float? = null,
        subtitleBottomMargin: Float? = null
    ) {
        val current = PrefsStore.loadVrPrefs()
        val updated = current.copy(
            projectionId = projectionId ?: current.projectionId,
            stereoId = stereoId ?: current.stereoId,
            screenDistance = screenDistance ?: current.screenDistance,
            screenScale = screenScale ?: current.screenScale,
            curvature = curvature ?: current.curvature,
            screenTiltDeg = screenTiltDeg ?: current.screenTiltDeg,
            saturation = saturation ?: current.saturation,
            colorTemp = colorTemp ?: current.colorTemp,
            subtitleSizeSp = subtitleSizeSp ?: current.subtitleSizeSp,
            subtitleBottomMargin = subtitleBottomMargin ?: current.subtitleBottomMargin
        )
        PrefsStore.saveVrPrefs(updated)
        _state.update { it.copy(vrPrefs = updated, statusMessage = "VR 기본 설정이 저장되었습니다.") }
    }

    fun runDiagnostics() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            val report = ShyniApi.runDiagnostics()
            _state.update { it.copy(loading = false, diagnosticText = report) }
        }
    }

    fun checkForUpdate(silent: Boolean = false) {
        viewModelScope.launch {
            if (!silent) _state.update { it.copy(checkingUpdate = true, updateStatus = null) }
            runCatching { AppUpdater.checkLatest() }
                .onSuccess { info ->
                    val status = when {
                        info.hasUpdate -> "새 버전 v${info.versionName} 사용 가능!"
                        !silent -> "최신 버전(v${info.versionName})을 사용 중입니다."
                        else -> null
                    }
                    _state.update { it.copy(checkingUpdate = false, updateInfo = info, updateStatus = status) }
                }
                .onFailure { e ->
                    if (!silent) {
                        _state.update { it.copy(checkingUpdate = false, updateStatus = "업데이트 확인 실패: ${e.message}") }
                    }
                }
        }
    }

    fun startUpdateDownload(context: android.content.Context) {
        val info = _state.value.updateInfo ?: return
        if (_state.value.updateProgress != null) return
        viewModelScope.launch {
            _state.update { it.copy(updateProgress = 0f, updateStatus = "v${info.versionName} 다운로드 중...") }
            runCatching {
                val apk = AppUpdater.downloadApk(context, info) { p ->
                    _state.update { it.copy(updateProgress = p) }
                }
                val started = AppUpdater.installApk(context, apk)
                _state.update {
                    it.copy(
                        updateProgress = null,
                        updateStatus = if (started) "설치 화면을 열었습니다. 완료 후 다시 실행하세요."
                        else "'알 수 없는 앱 설치' 허용을 켠 뒤 다시 눌러 주세요."
                    )
                }
            }.onFailure { e ->
                _state.update { it.copy(updateProgress = null, updateStatus = "업데이트 실패: ${e.message}") }
            }
        }
    }

    fun logout() {
        ShyniApi.resetSession()
        _state.update {
            it.copy(
                loggedIn = false,
                homeSections = emptyList(),
                libraries = emptyList(),
                libraryItems = emptyList(),
                selectedLibrary = null,
                searchResults = emptyList(),
                tab = PanelTab.SETTINGS,
                statusMessage = "로그아웃되었습니다."
            )
        }
    }
}
