package com.shynivr.pico

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.shynivr.pico.data.MediaItem
import com.shynivr.pico.data.PrefsStore
import com.shynivr.pico.data.ResolvedPlayback
import com.shynivr.pico.data.ServerProfile
import com.shynivr.pico.data.VrDetector
import com.shynivr.pico.data.VrProjection
import com.shynivr.pico.data.VrStereoMode
import com.shynivr.pico.player2d.Player2DActivity
import com.shynivr.pico.ui.panel.CinemaColors
import com.shynivr.pico.ui.panel.MainUiState
import com.shynivr.pico.ui.panel.MainViewModel
import com.shynivr.pico.ui.panel.PanelTab
import com.shynivr.pico.ui.panel.PosterImage
import com.shynivr.pico.ui.panel.ShyniVrTheme
import com.shynivr.pico.vr.FourXvrLauncher
import com.shynivr.pico.vr.VrPlayerActivity
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private val externalPlayerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        // Returning from 4XVR keeps Shyni VR active directly underneath
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            ShyniVrTheme {
                val state by vm.state.collectAsState()
                ShyniPanelApp(
                    state = state,
                    vm = vm,
                    onLaunchVr = { resolved -> launchVrPlayer(resolved) },
                    onLaunch2D = { resolved -> launch2DPlayer(resolved) },
                    onLaunchExternal = { resolved -> launchExternalPlayer(resolved) },
                    onExitApp = {
                        finishAndRemoveTask()
                        kotlin.system.exitProcess(0)
                    }
                )
            }
        }
    }

    private fun launchVrPlayer(resolved: ResolvedPlayback) {
        val intent = Intent(this, VrPlayerActivity::class.java).apply {
            putExtra(EXTRA_PLAYBACK_JSON, json.encodeToString(resolved))
        }
        startActivity(intent)
    }

    private fun launch2DPlayer(resolved: ResolvedPlayback) {
        val intent = Intent(this, Player2DActivity::class.java).apply {
            putExtra(EXTRA_PLAYBACK_JSON, json.encodeToString(resolved))
        }
        startActivity(intent)
    }

    private fun launchExternalPlayer(resolved: ResolvedPlayback) {
        val intent = FourXvrLauncher.buildIntent(this, resolved)
        runCatching { externalPlayerLauncher.launch(intent) }
    }

    companion object {
        const val EXTRA_PLAYBACK_JSON = "extra_playback_json"
    }
}

@Composable
private fun ShyniPanelApp(
    state: MainUiState,
    vm: MainViewModel,
    onLaunchVr: (ResolvedPlayback) -> Unit,
    onLaunch2D: (ResolvedPlayback) -> Unit,
    onLaunchExternal: (ResolvedPlayback) -> Unit,
    onExitApp: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    Surface(modifier = Modifier.fillMaxSize(), color = CinemaColors.Background) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopNavBar(
                state = state,
                onSelectTab = vm::selectTab,
                onRefresh = vm::refreshAll,
                onUpdateClick = { vm.startUpdateDownload(context) },
                onExitApp = onExitApp
            )

            // Status / Error banner
            if (!state.error.isNullOrBlank() || !state.statusMessage.isNullOrBlank()) {
                val isErr = !state.error.isNullOrBlank()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (isErr) Color(0xFF3A1A1E) else Color(0xFF142E24))
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = state.error ?: state.statusMessage.orEmpty(),
                        color = if (isErr) CinemaColors.Danger else CinemaColors.Success,
                        fontSize = 14.sp,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = vm::clearMessage) {
                        Text("닫기", color = CinemaColors.TextPrimary)
                    }
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (state.tab) {
                    PanelTab.HOME -> HomeScreen(state, onOpenItem = vm::openItem, onGoSettings = { vm.selectTab(PanelTab.SETTINGS) })
                    PanelTab.LIBRARIES -> LibrariesScreen(
                        state,
                        onSelectLib = { lib ->
                            if (lib.id == -999) {
                                vm.selectTab(PanelTab.SETTINGS)
                                vm.runDiagnostics()
                            } else {
                                vm.selectLibrary(lib)
                            }
                        },
                        onOpenItem = vm::openItem,
                        onUnlockServer = { srv, pw, cb -> vm.unlockFedServer(srv, pw, cb) }
                    )
                    PanelTab.SEARCH -> SearchScreen(state, onQueryChange = vm::updateSearchQuery, onSearch = vm::runSearch, onOpenItem = vm::openItem)
                    PanelTab.SETTINGS -> SettingsScreen(state, vm, onLaunchVr = onLaunchVr, onLaunch2D = onLaunch2D)
                }

                if (state.loading || state.resolvingPlayback) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0x66000000)),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = CinemaColors.Accent)
                            Spacer(Modifier.height(10.dp))
                            Text(
                                text = if (state.resolvingPlayback) "재생 스트림 준비 중..." else "불러오는 중...",
                                color = CinemaColors.TextPrimary,
                                fontSize = 15.sp
                            )
                        }
                    }
                }
            }
        }
    }

    // Detail dialog
    state.selectedItem?.let { item ->
        ItemDetailDialog(
            item = item,
            state = state,
            onDismiss = vm::closeItem,
            onSelectSeason = vm::selectSeason,
            onPlayVr = { target -> vm.resolveAndLaunch(target, onLaunchVr) },
            onPlay2D = { target -> vm.resolveAndLaunch(target, onLaunch2D) },
            onPlayExternal = { target -> vm.resolveAndLaunch(target, onLaunchExternal) }
        )
    }

    // TOTP 2FA dialog
    if (state.totpChallenge != null) {
        var code by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = vm::dismissTotp,
            containerColor = CinemaColors.Surface,
            title = { Text("2단계 인증 (TOTP)", color = CinemaColors.TextPrimary) },
            text = {
                Column {
                    Text(state.totpMessage, color = CinemaColors.TextSecondary, fontSize = 14.sp)
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = code,
                        onValueChange = { if (it.length <= 6) code = it.filter(Char::isDigit) },
                        label = { Text("6자리 인증번호") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = { vm.submitTotp(code) }, enabled = code.length == 6) {
                    Text("확인")
                }
            },
            dismissButton = {
                TextButton(onClick = vm::dismissTotp) { Text("취소") }
            }
        )
    }
}

@Composable
private fun TopNavBar(
    state: MainUiState,
    onSelectTab: (PanelTab) -> Unit,
    onRefresh: () -> Unit,
    onUpdateClick: () -> Unit,
    onExitApp: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(CinemaColors.Surface)
            .padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "SHYNI VR",
            color = CinemaColors.Accent,
            fontSize = 20.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 1.5.sp
        )
        Spacer(Modifier.width(10.dp))
        Surface(
            color = CinemaColors.SurfaceHigh,
            shape = RoundedCornerShape(6.dp),
            border = BorderStroke(1.dp, CinemaColors.Border)
        ) {
            Text(
                text = "v${BuildConfig.VERSION_NAME}",
                color = CinemaColors.AccentWarm,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
            )
        }
        Spacer(Modifier.width(20.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
            PanelTab.entries.forEach { tab ->
                val selected = state.tab == tab
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (selected) CinemaColors.Accent else Color.Transparent,
                    border = if (selected) null else BorderStroke(1.dp, CinemaColors.Border),
                    modifier = Modifier.clickable { onSelectTab(tab) }
                ) {
                    Text(
                        text = tab.label,
                        color = if (selected) Color(0xFF061A26) else CinemaColors.TextPrimary,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        fontSize = 15.sp,
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp)
                    )
                }
            }
        }

        val upd = state.updateInfo
        if (upd != null && upd.hasUpdate) {
            Surface(
                color = Color(0xFF1A432E),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, CinemaColors.Success),
                modifier = Modifier.clickable { onUpdateClick() }
            ) {
                val pct = state.updateProgress?.let { "${(it * 100).toInt()}%" }
                Text(
                    text = if (pct != null) "받는 중 $pct" else "업데이트 v${upd.versionName}",
                    color = Color(0xFFB9F6CA),
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                )
            }
            Spacer(Modifier.width(8.dp))
        }
        if (state.loggedIn) {
            IconButton(onClick = onRefresh) {
                Icon(Icons.Default.Refresh, contentDescription = "새로고침", tint = CinemaColors.TextPrimary)
            }
            Spacer(Modifier.width(6.dp))
        }
        Surface(
            color = Color(0xFF4A1B20),
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, CinemaColors.Danger),
            modifier = Modifier.clickable { onExitApp() }
        ) {
            Text(
                text = "종료",
                color = Color(0xFFFFD0D0),
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp)
            )
        }
    }
}

@Composable
private fun HomeScreen(
    state: MainUiState,
    onOpenItem: (MediaItem) -> Unit,
    onGoSettings: () -> Unit
) {
    if (!state.loggedIn) {
        EmptyState(
            title = "샤이니 서버에 연결되어 있지 않습니다",
            subtitle = "설정 탭에서 서버 주소와 계정을 입력해 로그인하세요.\n로컬/테스트 URL은 설정 탭에서 바로 VR 극장으로 재생할 수 있습니다.",
            buttonLabel = "설정으로 이동",
            onClick = onGoSettings
        )
        return
    }
    if (state.homeSections.isEmpty() && state.libraryItems.isEmpty()) {
        EmptyState(
            title = "표시할 영상 항목이 없습니다",
            subtitle = "라이브러리 탭에서 영화/시리즈를 확인해 보세요.",
            buttonLabel = "설정 보기",
            onClick = onGoSettings
        )
        return
    }

    LazyColumn(
        contentPadding = PaddingValues(24.dp),
        verticalArrangement = Arrangement.spacedBy(26.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        items(state.homeSections, key = { it.id }) { section ->
            Column {
                Text(
                    text = section.title,
                    color = CinemaColors.TextPrimary,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(12.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    items(section.items, key = { "${section.id}_${it.libraryId}_${it.kind}_${it.id}" }) { item ->
                        MediaPosterCard(item = item, onClick = { onOpenItem(item) })
                    }
                }
            }
        }

        if (state.homeSections.isEmpty() && state.libraryItems.isNotEmpty()) {
            item {
                Text(
                    text = state.selectedLibrary?.name ?: "영상 목록",
                    color = CinemaColors.TextPrimary,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(12.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    items(state.libraryItems.take(20), key = { "${it.libraryId}_${it.kind}_${it.id}" }) { item ->
                        MediaPosterCard(item = item, onClick = { onOpenItem(item) })
                    }
                }
            }
        }
    }
}

@Composable
private fun LibrariesScreen(
    state: MainUiState,
    onSelectLib: (com.shynivr.pico.data.LibraryInfo) -> Unit,
    onOpenItem: (MediaItem) -> Unit,
    onUnlockServer: (com.shynivr.pico.data.FedServerInfo, String, (Boolean, String) -> Unit) -> Unit = { _, _, _ -> }
) {
    var unlockTarget by remember { mutableStateOf<com.shynivr.pico.data.FedServerInfo?>(null) }
    var unlockPassword by remember { mutableStateOf("") }
    var unlockError by remember { mutableStateOf<String?>(null) }
    var unlocking by remember { mutableStateOf(false) }

    // Server sections: prefer the federation snapshot because password-locked servers are listed
    // there with zero libraries; fall back to grouping the libraries we have.
    val sections: List<Pair<com.shynivr.pico.data.FedServerInfo, List<com.shynivr.pico.data.LibraryInfo>>> =
        if (state.fedServers.isNotEmpty()) {
            state.fedServers.map { srv -> srv to state.libraries.filter { it.serverKey == srv.key } }
        } else {
            state.libraries.groupBy { it.serverKey }.map { (_, libs) ->
                val first = libs.first()
                com.shynivr.pico.data.FedServerInfo(
                    serverId = first.remoteServerId,
                    name = first.serverLabel,
                    remote = first.remoteServerId != null,
                    reachable = libs.all { it.reachable },
                    libraryCount = libs.size
                ) to libs
            }
        }

    unlockTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { if (!unlocking) { unlockTarget = null; unlockError = null; unlockPassword = "" } },
            containerColor = CinemaColors.Surface,
            title = { Text("${target.name} 잠금 해제", color = CinemaColors.TextPrimary) },
            text = {
                Column {
                    Text(
                        "이 서버는 PIN으로 잠겨 있습니다. PIN을 입력하면 서버의 라이브러리를 불러옵니다.",
                        color = CinemaColors.TextSecondary,
                        fontSize = 14.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = unlockPassword,
                        onValueChange = { unlockPassword = it },
                        label = { Text("PIN") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        modifier = Modifier.fillMaxWidth()
                    )
                    unlockError?.let {
                        Text(it, color = CinemaColors.Danger, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = unlockPassword.isNotEmpty() && !unlocking && target.spoiler && target.spoilerServerId != null,
                    onClick = {
                        unlocking = true
                        unlockError = null
                        onUnlockServer(target, unlockPassword) { ok, msg ->
                            unlocking = false
                            if (ok) {
                                unlockTarget = null
                                unlockPassword = ""
                                unlockError = null
                            } else {
                                unlockError = msg
                            }
                        }
                    }
                ) { Text(if (unlocking) "확인 중..." else "잠금 해제") }
            },
            dismissButton = {
                TextButton(onClick = { unlockTarget = null; unlockError = null; unlockPassword = "" }) { Text("취소") }
            }
        )
    }

    Row(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp)) {
        // Left sidebar: every connected server, all of its libraries grouped under it
        Column(
            modifier = Modifier
                .width(310.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(18.dp))
                .background(CinemaColors.Surface)
                .padding(horizontal = 10.dp, vertical = 12.dp)
        ) {
            Text(
                text = "서버 · 라이브러리",
                color = CinemaColors.TextPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
            )
            Spacer(Modifier.height(6.dp))
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                sections.forEach { (srv, libs) ->
                    val serverKey = srv.key
                    val serverLabel = srv.name.ifBlank { "내 서버" }
                    val offline = !srv.reachable || libs.any { !it.reachable }
                    val isLocked = srv.locked || libs.any { it.locked }
                    val needsUnlock = srv.spoiler && srv.available && srv.spoilerServerId != null && (isLocked || libs.isEmpty())
                    item(key = "hdr_$serverKey") {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 8.dp, top = 12.dp, bottom = 4.dp, end = 8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(9.dp)
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(
                                        when {
                                            offline -> Color(0xFFB4544A)
                                            isLocked -> Color(0xFF9B7BD4)
                                            else -> Color(0xFFF5A623)
                                        }
                                    )
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = when {
                                    offline -> "$serverLabel (오프라인)"
                                    isLocked -> "$serverLabel (잠금)"
                                    else -> serverLabel
                                },
                                color = if (isLocked) Color(0xFFB9A2EA) else Color(0xFFF5A623),
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    if (needsUnlock) {
                        item(key = "unlock_$serverKey") {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 4.dp, vertical = 2.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color(0xFF2A2140))
                                    .clickable {
                                        unlockError = null
                                        unlockPassword = ""
                                        unlockTarget = srv
                                    }
                                    .padding(horizontal = 12.dp, vertical = 12.dp)
                            ) {
                                Text(
                                    text = "잠금 해제 (PIN 입력)",
                                    color = Color(0xFFD6C6FF),
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                    items(libs, key = { "lib_${it.serverKey}_${it.id}" }) { lib ->
                        val selected = state.selectedLibrary?.id == lib.id &&
                            state.selectedLibrary?.serverKey == lib.serverKey
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(
                                    if (selected) Color(0xFF23384F) else Color.Transparent
                                )
                                .clickable { onSelectLib(lib) }
                                .padding(horizontal = 12.dp, vertical = 12.dp)
                        ) {
                            Text(
                                text = lib.name,
                                color = if (selected) CinemaColors.TextPrimary else CinemaColors.TextSecondary,
                                fontSize = 15.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.width(14.dp))
        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
            if (state.libraries.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                        Text(
                            text = if (state.loggedIn) "표시할 영상 라이브러리가 없습니다.\n연결된 원격 서버는 새로고침 후 표시됩니다." else "설정 탭에서 서버에 먼저 로그인해 주세요.",
                            color = CinemaColors.TextSecondary,
                            fontSize = 16.sp
                        )
                        Spacer(Modifier.height(12.dp))
                        if (state.loggedIn) {
                            Button(onClick = { onSelectLib(com.shynivr.pico.data.LibraryInfo(id = -999, name = "__DIAG__", type = "diag")) }) {
                                Text("응답 진단 보기")
                            }
                        }
                    }
                }
            } else if (state.libraryItems.isEmpty() && !state.loading) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "'${state.selectedLibrary?.name.orEmpty()}' 라이브러리에 영상 항목이 없습니다.",
                        color = CinemaColors.TextSecondary,
                        fontSize = 15.sp
                    )
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 156.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(state.libraryItems, key = { "${it.libraryId}_${it.kind}_${it.id}" }) { item ->
                        MediaPosterCard(item = item, onClick = { onOpenItem(item) }, fillWidth = true)
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchScreen(
    state: MainUiState,
    onQueryChange: (String) -> Unit,
    onSearch: () -> Unit,
    onOpenItem: (MediaItem) -> Unit
) {
    Column(modifier = Modifier.fillMaxSize().padding(24.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = onQueryChange,
                placeholder = { Text("영화, 시리즈, VR 영상 제목 검색...") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Button(onClick = onSearch, modifier = Modifier.height(56.dp)) {
                Icon(Icons.Default.Search, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("검색", fontSize = 15.sp)
            }
        }
        Spacer(Modifier.height(18.dp))
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 156.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            items(state.searchResults, key = { "${it.libraryId}_${it.kind}_${it.id}" }) { item ->
                MediaPosterCard(item = item, onClick = { onOpenItem(item) }, fillWidth = true)
            }
        }
    }
}

@Composable
private fun SettingsScreen(
    state: MainUiState,
    vm: MainViewModel,
    onLaunchVr: (ResolvedPlayback) -> Unit,
    onLaunch2D: (ResolvedPlayback) -> Unit
) {
    val saved = remember { PrefsStore.getServerProfile() }
    var url by remember { mutableStateOf(saved.url) }
    var user by remember { mutableStateOf(saved.username) }
    var pass by remember { mutableStateOf(saved.password) }
    var testUrl by remember { mutableStateOf("") }

    var projId by remember(state.vrPrefs) { mutableIntStateOf(state.vrPrefs.projectionId) }
    var stereoId by remember(state.vrPrefs) { mutableIntStateOf(state.vrPrefs.stereoId) }
    var distance by remember(state.vrPrefs) { mutableFloatStateOf(state.vrPrefs.screenDistance) }
    var scale by remember(state.vrPrefs) { mutableFloatStateOf(state.vrPrefs.screenScale) }
    var curve by remember(state.vrPrefs) { mutableFloatStateOf(state.vrPrefs.curvature) }
    var tilt by remember(state.vrPrefs) { mutableFloatStateOf(state.vrPrefs.screenTiltDeg) }
    var saturation by remember(state.vrPrefs) { mutableFloatStateOf(state.vrPrefs.saturation) }
    var colorTemp by remember(state.vrPrefs) { mutableFloatStateOf(state.vrPrefs.colorTemp) }
    var subSize by remember(state.vrPrefs) { mutableFloatStateOf(state.vrPrefs.subtitleSizeSp) }
    var subMargin by remember(state.vrPrefs) { mutableFloatStateOf(state.vrPrefs.subtitleBottomMargin) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        // Server connection card
        Surface(
            color = CinemaColors.Surface,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, CinemaColors.Border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("샤이니 서버 연결", color = CinemaColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("서버 주소 (예: https://my-shyni.example.com)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = user,
                        onValueChange = { user = it },
                        label = { Text("아이디") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = pass,
                        onValueChange = { pass = it },
                        label = { Text("비밀번호") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = { vm.connectServer(ServerProfile(url = url, username = user, password = pass)) },
                        modifier = Modifier.height(48.dp)
                    ) {
                        Text("연결 및 로그인", fontWeight = FontWeight.Bold)
                    }
                    if (state.loggedIn) {
                        OutlinedButton(onClick = vm::logout, modifier = Modifier.height(48.dp)) {
                            Text("로그아웃")
                        }
                    }
                }
            }
        }

        // Direct VR URL test card
        Surface(
            color = CinemaColors.Surface,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, CinemaColors.Border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("직접 URL VR 테스트 재생", color = CinemaColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text(
                    "로그인 없이도 HTTP/HLS 영상 주소로 VR 극장(PICO 4 / 4 Ultra OpenXR)을 바로 테스트할 수 있습니다.",
                    color = CinemaColors.TextSecondary,
                    fontSize = 13.sp
                )
                OutlinedTextField(
                    value = testUrl,
                    onValueChange = { testUrl = it },
                    label = { Text("영상 URL (MP4 / MKV / M3U8)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = { onLaunchVr(vm.resolveDirectUrl(testUrl, "VR 테스트 영상")) },
                        enabled = testUrl.isNotBlank()
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("VR 극장 재생")
                    }
                    OutlinedButton(
                        onClick = { onLaunch2D(vm.resolveDirectUrl(testUrl, "2D 테스트 영상")) },
                        enabled = testUrl.isNotBlank()
                    ) {
                        Text("2D 창 재생")
                    }
                }
            }
        }

        // Default VR theater preferences
        Surface(
            color = CinemaColors.Surface,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, CinemaColors.Border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("VR 극장 기본 설정", color = CinemaColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text("기본 스크린 형태", color = CinemaColors.TextSecondary, fontSize = 13.sp)
                // Wrap chips into rows of 3 so all projection modes fit on narrow screens.
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    VrProjection.entries.chunked(3).forEach { chunk ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            chunk.forEach { p ->
                                FilterChip(selected = projId == p.id, onClick = { projId = p.id }, label = { Text(p.label) })
                            }
                        }
                    }
                }
                Text("기본 입체(3D) 방식", color = CinemaColors.TextSecondary, fontSize = 13.sp)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    VrStereoMode.entries.take(3).chunked(3).forEach { chunk ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            chunk.forEach { s ->
                                FilterChip(selected = stereoId == s.id, onClick = { stereoId = s.id }, label = { Text(s.label) })
                            }
                        }
                    }
                }
                Text("화면 거리: ${String.format("%.1f", distance)} m", color = CinemaColors.TextPrimary, fontSize = 14.sp)
                Slider(value = distance, onValueChange = { distance = it }, valueRange = 1.0f..10.0f)
                Text("화면 크기: ${String.format("%.2f", scale)}x", color = CinemaColors.TextPrimary, fontSize = 14.sp)
                Slider(value = scale, onValueChange = { scale = it }, valueRange = 0.4f..3.5f)
                Text("곡률: ${String.format("%.0f", curve * 100)}%", color = CinemaColors.TextPrimary, fontSize = 14.sp)
                Slider(value = curve, onValueChange = { curve = it }, valueRange = 0.0f..1.0f)
                Text("화면 기울기: ${String.format("%+.0f", tilt)}° (음수 = 아래로 숙임)", color = CinemaColors.TextPrimary, fontSize = 14.sp)
                Slider(value = tilt, onValueChange = { tilt = it }, valueRange = -30f..30f)
                Text("색감 채도: ${String.format("%.2f", saturation)} (1.0 = 원본, 0 = 흑백)", color = CinemaColors.TextPrimary, fontSize = 14.sp)
                Slider(value = saturation, onValueChange = { saturation = it }, valueRange = 0.0f..1.5f)
                Text(
                    "색온도: ${if (colorTemp < -0.05f) "차갑게 ${String.format("%.0f", -colorTemp * 100)}%" else if (colorTemp > 0.05f) "따뜻하게 ${String.format("%.0f", colorTemp * 100)}%" else "중립"}",
                    color = CinemaColors.TextPrimary, fontSize = 14.sp
                )
                Slider(value = colorTemp, onValueChange = { colorTemp = it }, valueRange = -1.0f..1.0f)
                Text("자막 크기: ${String.format("%.0f", subSize)}", color = CinemaColors.TextPrimary, fontSize = 14.sp)
                Slider(value = subSize, onValueChange = { subSize = it }, valueRange = 20f..56f)
                Text("자막 위치(하단 여백): ${String.format("%.0f", subMargin * 100)}%", color = CinemaColors.TextPrimary, fontSize = 14.sp)
                Slider(value = subMargin, onValueChange = { subMargin = it }, valueRange = 0.0f..0.5f)
                Button(onClick = {
                    vm.saveVrPrefs(
                        projectionId = projId,
                        stereoId = stereoId,
                        screenDistance = distance,
                        screenScale = scale,
                        curvature = curve,
                        screenTiltDeg = tilt,
                        saturation = saturation,
                        colorTemp = colorTemp,
                        subtitleSizeSp = subSize,
                        subtitleBottomMargin = subMargin
                    )
                }) {
                    Text("VR 설정 저장")
                }
            }
        }

        // External 4XVR player target selector (auto-detects clones/repackaged APKs)
        val context = androidx.compose.ui.platform.LocalContext.current
        var detectedPlayers by remember { mutableStateOf(FourXvrLauncher.listVideoPlayers(context)) }
        var pinnedPkg by remember { mutableStateOf(PrefsStore.preferredPlayerPkg) }
        var pinnedAct by remember { mutableStateOf(PrefsStore.preferredPlayerActivity) }

        Surface(
            color = CinemaColors.Surface,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, CinemaColors.Border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("4XVR 직행 플레이어 지정", color = CinemaColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    TextButton(onClick = { detectedPlayers = FourXvrLauncher.listVideoPlayers(context) }) {
                        Text("다시 검색")
                    }
                }
                Text(
                    if (pinnedPkg.isNotBlank()) "현재 고정됨: ${PrefsStore.preferredPlayerLabel.ifBlank { pinnedPkg }} ($pinnedPkg)"
                    else "자동 감지 사용 중 (선택 창이 뜨면 아래에서 원하는 4XVR 앱을 한 번만 눌러 고정하세요)",
                    color = if (pinnedPkg.isNotBlank()) CinemaColors.Success else CinemaColors.TextSecondary,
                    fontSize = 13.sp
                )
                if (detectedPlayers.isEmpty()) {
                    Text("감지된 외부 영상 플레이어가 없습니다.", color = CinemaColors.TextSecondary, fontSize = 13.sp)
                } else {
                    detectedPlayers.forEach { target ->
                        val isPinned = pinnedPkg == target.packageName && pinnedAct == target.activityName
                        Surface(
                            color = if (isPinned) Color(0xFF143248) else CinemaColors.SurfaceHigh,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, if (isPinned) CinemaColors.Accent else CinemaColors.Border),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    PrefsStore.savePreferredPlayer(target.packageName, target.activityName, target.label)
                                    pinnedPkg = target.packageName
                                    pinnedAct = target.activityName
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = target.label + if (target.is4xvrMatch) "  [4XVR 감지]" else "",
                                        color = CinemaColors.TextPrimary,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = "${target.packageName} / ${target.activityName.substringAfterLast('.')}",
                                        color = CinemaColors.TextSecondary,
                                        fontSize = 11.sp
                                    )
                                }
                                Text(
                                    text = if (isPinned) "선택됨" else "지정",
                                    color = if (isPinned) CinemaColors.Accent else CinemaColors.TextSecondary,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                            }
                        }
                    }
                }
                if (pinnedPkg.isNotBlank()) {
                    TextButton(onClick = {
                        PrefsStore.clearPreferredPlayer()
                        pinnedPkg = ""
                        pinnedAct = ""
                    }) {
                        Text("고정 해제 (자동 감지)", color = CinemaColors.TextSecondary)
                    }
                }
            }
        }

        // App update card (in-app GitHub Releases updater)
        Surface(
            color = CinemaColors.Surface,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, CinemaColors.Border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("앱 업데이트", color = CinemaColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text(
                    "현재 버전: v${BuildConfig.VERSION_NAME}",
                    color = CinemaColors.TextSecondary,
                    fontSize = 13.sp
                )
                state.updateStatus?.let { st ->
                    Text(st, color = CinemaColors.Accent, fontSize = 13.sp)
                }
                state.updateProgress?.let { p ->
                    LinearProgressIndicator(
                        progress = { p },
                        color = CinemaColors.Success,
                        modifier = Modifier.fillMaxWidth().height(6.dp)
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = { vm.checkForUpdate(silent = false) },
                        enabled = !state.checkingUpdate && state.updateProgress == null
                    ) {
                        Text(if (state.checkingUpdate) "확인 중..." else "업데이트 확인")
                    }
                    val upd = state.updateInfo
                    if (upd != null && upd.hasUpdate) {
                        Button(
                            onClick = { vm.startUpdateDownload(context) },
                            enabled = state.updateProgress == null,
                            colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Success)
                        ) {
                            Text("v${upd.versionName} 바로 설치", color = Color(0xFF062012), fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        // Server response diagnostics card
        Surface(
            color = CinemaColors.Surface,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, CinemaColors.Border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("서버 응답 진단", color = CinemaColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text(
                    "목록이 비어 있으면 이 버튼을 눌러 HTTP 상태 코드와 실제 응답 구조를 확인하세요.",
                    color = CinemaColors.TextSecondary,
                    fontSize = 13.sp
                )
                Button(onClick = vm::runDiagnostics) {
                    Text("서버 응답 진단 실행")
                }
                if (state.diagnosticText.isNotBlank()) {
                    Surface(
                        color = Color(0xFF070A0F),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = state.diagnosticText,
                            color = Color(0xFFB6E3FF),
                            fontSize = 12.sp,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun MediaPosterCard(item: MediaItem, onClick: () -> Unit, fillWidth: Boolean = false) {
    val (proj, stereo) = remember(item.title, item.filename) { VrDetector.detect(item.title, item.filename) }
    val widthModifier = if (fillWidth) Modifier.fillMaxWidth() else Modifier.width(156.dp)
    Column(
        modifier = widthModifier
            .clip(RoundedCornerShape(12.dp))
            .background(CinemaColors.Surface)
            .clickable(onClick = onClick)
            .padding(bottom = 10.dp)
    ) {
        Box(modifier = Modifier.fillMaxWidth().aspectRatio(2f / 3f)) {
            PosterImage(url = item.posterUrl, fallbackText = item.title, modifier = Modifier.fillMaxSize())
            if (proj != VrProjection.CURVED || stereo != VrStereoMode.MONO) {
                Surface(
                    color = Color(0xCC0D47A1),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)
                ) {
                    val tag = listOfNotNull(
                        proj.takeIf { it != VrProjection.CURVED }?.label,
                        stereo.takeIf { it != VrStereoMode.MONO }?.label
                    ).joinToString(" ")
                    Text(tag, color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                }
            }
            if (item.progressFraction > 0.02f) {
                LinearProgressIndicator(
                    progress = { item.progressFraction },
                    color = CinemaColors.Accent,
                    trackColor = Color(0x66000000),
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(4.dp)
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = item.title,
            color = CinemaColors.TextPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp)
        )
        val sub = listOfNotNull(item.year?.toString(), item.resolutionLabel).joinToString(" · ")
        if (sub.isNotEmpty()) {
            Text(
                text = sub,
                color = CinemaColors.TextSecondary,
                fontSize = 12.sp,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
            )
        }
    }
}

@Composable
private fun ItemDetailDialog(
    item: MediaItem,
    state: MainUiState,
    onDismiss: () -> Unit,
    onSelectSeason: (Int) -> Unit,
    onPlayVr: (MediaItem) -> Unit,
    onPlay2D: (MediaItem) -> Unit,
    onPlayExternal: (MediaItem) -> Unit
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            color = CinemaColors.Surface,
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, CinemaColors.Border),
            modifier = Modifier.fillMaxWidth(0.86f).fillMaxHeight(0.86f)
        ) {
            Column(modifier = Modifier.fillMaxSize().padding(22.dp)) {
                Row(verticalAlignment = Alignment.Top) {
                    PosterImage(
                        url = item.posterUrl,
                        fallbackText = item.title,
                        modifier = Modifier.width(150.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(12.dp))
                    )
                    Spacer(Modifier.width(20.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(item.title, color = CinemaColors.TextPrimary, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                        val meta = listOfNotNull(
                            item.year?.toString(),
                            item.resolutionLabel,
                            item.codecLabel,
                            if (item.durationSec > 60) "${(item.durationSec / 60).toInt()}분" else null
                        ).joinToString(" · ")
                        if (meta.isNotEmpty()) {
                            Spacer(Modifier.height(6.dp))
                            Text(meta, color = CinemaColors.Accent, fontSize = 14.sp)
                        }
                        if (!item.overview.isNullOrBlank()) {
                            Spacer(Modifier.height(10.dp))
                            Text(item.overview, color = CinemaColors.TextSecondary, fontSize = 14.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
                        }
                        if (!item.isShow) {
                            Spacer(Modifier.height(16.dp))
                            val (proj, stereo) = VrDetector.detect(item.title, item.filename)
                            Text(
                                "자동 감지: ${proj.label} · ${stereo.label}",
                                color = CinemaColors.AccentWarm,
                                fontSize = 13.sp
                            )
                            Spacer(Modifier.height(12.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Button(
                                    onClick = { onPlayExternal(item) },
                                    colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Accent),
                                    modifier = Modifier.height(50.dp)
                                ) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (item.progressSec > 5) "4XVR 이어보기" else "4XVR 재생", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                }
                                OutlinedButton(
                                    onClick = { onPlayVr(item) },
                                    modifier = Modifier.height(50.dp)
                                ) {
                                    Text("내장 VR", fontSize = 15.sp)
                                }
                                OutlinedButton(
                                    onClick = { onPlay2D(item) },
                                    modifier = Modifier.height(50.dp)
                                ) {
                                    Text("2D 창", fontSize = 15.sp)
                                }
                            }
                        }
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "닫기", tint = CinemaColors.TextPrimary)
                    }
                }

                if (item.isShow) {
                    Spacer(Modifier.height(18.dp))
                    if (state.seasons.isNotEmpty()) {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(state.seasons, key = { it.id }) { s ->
                                FilterChip(
                                    selected = state.selectedSeasonId == s.id,
                                    onClick = { onSelectSeason(s.id) },
                                    label = { Text(s.title) }
                                )
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                    }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                        items(state.episodes, key = { it.id }) { ep ->
                            Surface(
                                color = CinemaColors.SurfaceHigh,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        val label = listOfNotNull(
                                            ep.episodeNumber?.let { "E%02d".format(it) },
                                            ep.title
                                        ).joinToString(" · ")
                                        Text(label, color = CinemaColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                        if (ep.progressFraction > 0.02f) {
                                            Spacer(Modifier.height(6.dp))
                                            LinearProgressIndicator(
                                                progress = { ep.progressFraction },
                                                color = CinemaColors.Accent,
                                                modifier = Modifier.fillMaxWidth(0.5f).height(4.dp)
                                            )
                                        }
                                    }
                                    Button(onClick = { onPlayExternal(ep) }, modifier = Modifier.height(42.dp)) {
                                        Text("4XVR")
                                    }
                                    Spacer(Modifier.width(6.dp))
                                    OutlinedButton(onClick = { onPlayVr(ep) }, modifier = Modifier.height(42.dp)) {
                                        Text("VR")
                                    }
                                    Spacer(Modifier.width(6.dp))
                                    OutlinedButton(onClick = { onPlay2D(ep) }, modifier = Modifier.height(42.dp)) {
                                        Text("2D")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyState(title: String, subtitle: String, buttonLabel: String, onClick: () -> Unit) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
            Text(title, color = CinemaColors.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            Text(subtitle, color = CinemaColors.TextSecondary, fontSize = 14.sp)
            Spacer(Modifier.height(20.dp))
            Button(onClick = onClick) { Text(buttonLabel) }
        }
    }
}
