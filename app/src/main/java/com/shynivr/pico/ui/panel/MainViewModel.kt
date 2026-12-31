package com.shynivr.pico.ui.panel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shynivr.pico.data.ApiException
import com.shynivr.pico.data.HomeSection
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
    val diagnosticText: String = ""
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
                _state.update { it.copy(loading = false, libraries = libs, selectedLibrary = sel, libraryItems = items) }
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

    fun saveVrPrefs(vr: VrPreferences) {
        PrefsStore.saveVrPrefs(vr)
        _state.update { it.copy(vrPrefs = vr, statusMessage = "VR 기본 설정이 저장되었습니다.") }
    }

    fun runDiagnostics() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            val report = ShyniApi.runDiagnostics()
            _state.update { it.copy(loading = false, diagnosticText = report) }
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
