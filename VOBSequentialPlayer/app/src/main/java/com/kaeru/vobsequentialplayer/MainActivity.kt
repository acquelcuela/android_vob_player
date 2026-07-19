package com.kaeru.vobsequentialplayer

import android.app.PictureInPictureParams
import android.app.PendingIntent
import android.app.RemoteAction
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothProfile
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState as MediaPlaybackState
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.AssetFileDescriptor
import android.graphics.drawable.Icon
import android.net.Uri
import android.provider.DocumentsContract
import android.os.Bundle
import android.os.SystemClock
import android.util.Rational
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.documentfile.provider.DocumentFile
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.LifecycleOwner
import com.kaeru.vobsequentialplayer.ui.theme.VOBSequentialPlayerTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.firstOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

private const val ACTION_TOGGLE_PLAY_PAUSE = "com.kaeru.vobsequentialplayer.action.TOGGLE_PLAY_PAUSE"

private val Context.playbackDataStore by preferencesDataStore(name = "playback_state")

private object PlaybackKeys {
    val folderUri = stringPreferencesKey("folder_uri")
    val fileUri = stringPreferencesKey("file_uri")
    val positionMs = longPreferencesKey("position_ms")
    val timestamp = longPreferencesKey("timestamp")
    val historyJson = stringPreferencesKey("history_json")
}

data class PlaybackState(
    val folderUri: String?,
    val fileUri: String?,
    val positionMs: Long,
    val timestamp: Long
)

data class HistoryEntry(
    val folderUri: String,
    val folderName: String,
    val fileUri: String,
    val fileName: String,
    val fileSizeBytes: Long,
    val positionMs: Long,
    val durationMs: Long,
    val timestamp: Long
)

class MainActivity : ComponentActivity() {
    var isPlayerActive = mutableStateOf(false)
    var isInPipMode = mutableStateOf(false)
    private var pipActionPendingIntent: PendingIntent? = null
    private var pipActionLabelRes = android.R.drawable.ic_media_play

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            VOBSequentialPlayerTheme {
                MainApp(activity = this@MainActivity)
            }
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (isPlayerActive.value && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build()
            enterPictureInPictureMode(params)
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: android.content.res.Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPipMode.value = isInPictureInPictureMode
    }

    override fun onStop() {
        // Closing the PiP window (X button / swipe away) stops the activity
        // while it's still reporting PiP mode, unlike a normal backgrounding
        // where onPictureInPictureModeChanged(false) fires first.
        if (isInPipMode.value) {
            PipCommandBus.commands.tryEmit(PlayerCommand.Stop)
        }
        super.onStop()
    }

    fun updatePipActions(isPlaying: Boolean) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return

        val intent = Intent(this, PipActionReceiver::class.java).apply {
            action = ACTION_TOGGLE_PLAY_PAUSE
        }
        val pendingIntent = PendingIntent.getBroadcast(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        pipActionPendingIntent = pendingIntent
        pipActionLabelRes = if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play

        val action = RemoteAction(
            Icon.createWithResource(this, pipActionLabelRes),
            if (isPlaying) "Pause" else "Play",
            if (isPlaying) "Pause" else "Play",
            pendingIntent
        )
        setPictureInPictureParams(
            PictureInPictureParams.Builder()
                .setActions(listOf(action))
                .setAspectRatio(Rational(16, 9))
                .build()
        )
    }
}

class PipActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_TOGGLE_PLAY_PAUSE) return
        PipCommandBus.commands.tryEmit(PlayerCommand.TogglePlayPause)
    }
}

sealed class Screen {
    data object Loading : Screen()
    data object FileList : Screen()
    data object History : Screen()
    data class Player(
        val files: List<VobFileItem>,
        val currentIndex: Int,
        val startPositionMs: Long = 0L
    ) : Screen()
}

data class VobFileItem(
    val name: String,
    val uri: Uri,
    val sizeBytes: Long
)

object PipCommandBus {
    val commands = kotlinx.coroutines.flow.MutableSharedFlow<PlayerCommand>(extraBufferCapacity = 8)
}

sealed class PlayerCommand {
    data object TogglePlayPause : PlayerCommand()
    data object Play : PlayerCommand()
    data object Pause : PlayerCommand()
    data object Stop : PlayerCommand()
    data object Next : PlayerCommand()
    data object Previous : PlayerCommand()
    data class SeekTo(val positionMs: Long) : PlayerCommand()
}

class MainViewModel : ViewModel() {
    var currentScreen by mutableStateOf<Screen>(Screen.Loading)
    var vobFiles by mutableStateOf<List<VobFileItem>>(emptyList())
    var historyEntries by mutableStateOf<List<HistoryEntry>>(emptyList())
    var startupResumeEntry by mutableStateOf<HistoryEntry?>(null)
    var isLoading by mutableStateOf(false)
    var currentFolderUri by mutableStateOf<Uri?>(null)
    var currentFolderName by mutableStateOf<String?>(null)
    var currentArtistName by mutableStateOf<String?>(null)
    var playbackFinishedMessage by mutableStateOf<String?>(null)

    suspend fun bootstrap(context: Context) {
        isLoading = true
        historyEntries = loadHistoryEntries(context)
        startupResumeEntry = historyEntries.firstOrNull()
        currentScreen = Screen.FileList
        isLoading = false
    }

    fun loadFolder(
        context: Context,
        treeUri: Uri,
        resumeEntry: HistoryEntry? = null,
        forceOpen: Boolean = false
    ) {
        viewModelScope.launch {
            loadFolderInternal(
                context = context,
                treeUri = treeUri,
                resumeEntry = resumeEntry,
                forceOpen = forceOpen
            )
        }
    }

    private suspend fun restoreIfPossible(
        context: Context,
        treeUri: Uri,
        files: List<VobFileItem>,
        resumeEntry: HistoryEntry? = null
    ) {
        val state = resumeEntry ?: historyEntries.firstOrNull { it.folderUri == treeUri.toString() }
        if (state == null) return
        val restoredIndex = files.indexOfFirst { it.uri.toString() == state.fileUri }
        if (restoredIndex < 0) return

        currentScreen = Screen.Player(
            files = files,
            currentIndex = restoredIndex,
            startPositionMs = state.positionMs.coerceAtLeast(0L)
        )
    }

    private suspend fun scanForVobFiles(
        context: Context,
        treeUri: Uri
    ): List<VobFileItem> = withContext(Dispatchers.IO) {
        try {
            val dir = DocumentFile.fromTreeUri(context, treeUri) ?: return@withContext emptyList()
            if (!dir.exists() || !dir.isDirectory) return@withContext emptyList()

            dir.listFiles()
                .filter { it.isFile && it.name?.endsWith(".vob", ignoreCase = true) == true }
                .sortedBy { it.name?.lowercase() }
                .map { VobFileItem(it.name ?: "Unknown", it.uri, it.length().coerceAtLeast(0L)) }
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    suspend fun savePlaybackState(
        context: Context,
        folderUri: Uri?,
        folderName: String?,
        fileUri: Uri?,
        fileName: String?,
        fileSizeBytes: Long,
        positionMs: Long,
        durationMs: Long
    ) {
        if (folderUri == null || fileUri == null) return
        val entry = HistoryEntry(
            folderUri = folderUri.toString(),
            folderName = folderName ?: resolveDisplayFolderName(context, folderUri),
            fileUri = fileUri.toString(),
            fileName = fileName ?: "Unknown",
            fileSizeBytes = fileSizeBytes.coerceAtLeast(0L),
            positionMs = positionMs.coerceAtLeast(0L),
            durationMs = durationMs.coerceAtLeast(0L),
            timestamp = System.currentTimeMillis()
        )
        context.playbackDataStore.edit { prefs ->
            prefs[PlaybackKeys.folderUri] = folderUri.toString()
            prefs[PlaybackKeys.fileUri] = fileUri.toString()
            prefs[PlaybackKeys.positionMs] = positionMs.coerceAtLeast(0L)
            prefs[PlaybackKeys.timestamp] = System.currentTimeMillis()
            val currentHistory = loadHistoryEntriesSync(prefs[PlaybackKeys.historyJson])
            prefs[PlaybackKeys.historyJson] = encodeHistory(upsertHistory(currentHistory, entry))
        }
        historyEntries = upsertHistory(historyEntries, entry)
    }

    suspend fun deleteHistoryEntry(context: Context, entry: HistoryEntry) {
        context.playbackDataStore.edit { prefs ->
            val current = loadHistoryEntriesSync(prefs[PlaybackKeys.historyJson])
            val updated = current.filterNot { it.fileUri == entry.fileUri && it.folderUri == entry.folderUri }
            prefs[PlaybackKeys.historyJson] = encodeHistory(updated)
        }
        historyEntries = historyEntries.filterNot { it.fileUri == entry.fileUri && it.folderUri == entry.folderUri }
    }

    suspend fun clearHistory(context: Context) {
        context.playbackDataStore.edit { prefs ->
            prefs.remove(PlaybackKeys.historyJson)
            prefs.remove(PlaybackKeys.folderUri)
            prefs.remove(PlaybackKeys.fileUri)
            prefs.remove(PlaybackKeys.positionMs)
            prefs.remove(PlaybackKeys.timestamp)
        }
        historyEntries = emptyList()
        startupResumeEntry = null
    }

    suspend fun openHistoryEntry(context: Context, entry: HistoryEntry) {
        currentScreen = Screen.Loading
        isLoading = true
        startupResumeEntry = null
        loadFolderInternal(
            context = context,
            treeUri = Uri.parse(entry.folderUri),
            resumeEntry = entry,
            forceOpen = false
        )
    }

    fun dismissStartupResume() {
        startupResumeEntry = null
    }

    private suspend fun loadFolderInternal(
        context: Context,
        treeUri: Uri,
        resumeEntry: HistoryEntry? = null,
        forceOpen: Boolean = false
    ) {
        currentFolderUri = treeUri
        currentFolderName = resolveDisplayFolderName(context, treeUri)
        currentArtistName = resolveAncestorFolderName(context, treeUri, 2)
        isLoading = true
        val files = scanForVobFiles(context, treeUri)
        vobFiles = files
        historyEntries = loadHistoryEntries(context)
        val entryToRestore = resumeEntry ?: historyEntries.firstOrNull { it.folderUri == treeUri.toString() }
        if (entryToRestore != null) {
            restoreIfPossible(context, treeUri, files, entryToRestore)
        } else if (forceOpen) {
            currentScreen = Screen.FileList
        } else if (currentScreen == Screen.Loading) {
            currentScreen = Screen.FileList
        }
        isLoading = false
    }

    fun showPlaybackFinished(folderName: String?) {
        playbackFinishedMessage = if (!folderName.isNullOrBlank()) {
            "「$folderName」の再生が終わりました。"
        } else {
            "再生が終わりました。"
        }
    }

    fun clearPlaybackFinishedMessage() {
        playbackFinishedMessage = null
    }
}

private suspend fun loadHistoryEntries(context: Context): List<HistoryEntry> {
    val prefs = context.playbackDataStore.data.firstOrNull() ?: return emptyList()
    val history = loadHistoryEntriesSync(prefs[PlaybackKeys.historyJson])
    if (history.isNotEmpty()) {
        return normalizeHistoryEntries(context, history)
    }

    val folderUri = prefs[PlaybackKeys.folderUri] ?: return emptyList()
    val fileUri = prefs[PlaybackKeys.fileUri] ?: return emptyList()
    return listOf(
        HistoryEntry(
            folderUri = folderUri,
            folderName = resolveDisplayFolderName(context, Uri.parse(folderUri)),
            fileUri = fileUri,
            fileName = Uri.parse(fileUri).lastPathSegment ?: "Unknown",
            fileSizeBytes = 0L,
            positionMs = prefs[PlaybackKeys.positionMs] ?: 0L,
            durationMs = 0L,
            timestamp = prefs[PlaybackKeys.timestamp] ?: 0L
        )
    )
}

private fun normalizeHistoryEntries(context: Context, entries: List<HistoryEntry>): List<HistoryEntry> {
    return entries.map { entry ->
        val normalizedFolderName = resolveDisplayFolderName(context, Uri.parse(entry.folderUri))
        val normalizedSizeBytes = entry.fileSizeBytes.takeIf { it > 0L }
            ?: resolveFileSizeBytes(context, Uri.parse(entry.fileUri))
        val normalizedDurationMs = entry.durationMs.takeIf { it > 0L } ?: 0L
        entry.copy(
            folderName = normalizedFolderName,
            fileName = entry.fileName.ifBlank { Uri.parse(entry.fileUri).lastPathSegment ?: "Unknown" },
            fileSizeBytes = normalizedSizeBytes,
            durationMs = normalizedDurationMs
        )
    }
}

private fun loadHistoryEntriesSync(json: String?): List<HistoryEntry> {
    if (json.isNullOrBlank()) return emptyList()
    return try {
        val array = JSONArray(json)
        buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                add(item.toHistoryEntry())
            }
        }.sortedByDescending { it.timestamp }
    } catch (_: Exception) {
        emptyList()
    }
}

private fun encodeHistory(entries: List<HistoryEntry>): String {
    val array = JSONArray()
    entries.sortedByDescending { it.timestamp }
        .take(10)
        .forEach { array.put(it.toJson()) }
    return array.toString()
}

private fun upsertHistory(existing: List<HistoryEntry>, entry: HistoryEntry): List<HistoryEntry> {
    return (listOf(entry) + existing.filterNot {
        it.folderUri == entry.folderUri && it.fileUri == entry.fileUri
    })
        .sortedByDescending { it.timestamp }
        .take(10)
}

private fun HistoryEntry.toJson(): JSONObject {
    return JSONObject()
        .put("folderUri", folderUri)
        .put("folderName", folderName)
        .put("fileUri", fileUri)
        .put("fileName", fileName)
        .put("fileSizeBytes", fileSizeBytes)
        .put("positionMs", positionMs)
        .put("durationMs", durationMs)
        .put("timestamp", timestamp)
}

private fun JSONObject.toHistoryEntry(): HistoryEntry {
    return HistoryEntry(
        folderUri = optString("folderUri", ""),
        folderName = optString("folderName", "Unknown Folder"),
        fileUri = optString("fileUri", ""),
        fileName = optString("fileName", "Unknown"),
        fileSizeBytes = optLong("fileSizeBytes", 0L),
        positionMs = optLong("positionMs", 0L),
        durationMs = optLong("durationMs", 0L),
        timestamp = optLong("timestamp", 0L)
    )
}

private fun resolveFolderName(context: Context, treeUri: Uri): String {
    return runCatching {
        DocumentFile.fromTreeUri(context, treeUri)?.name
    }.getOrNull()?.takeIf { it.isNotBlank() }
        ?: treeUri.lastPathSegment
        ?: "Unknown Folder"
}

private fun resolveAncestorFolderName(context: Context, treeUri: Uri, levelsUp: Int): String {
    val documentId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        ?: runCatching { DocumentsContract.getDocumentId(treeUri) }.getOrNull()
    if (!documentId.isNullOrBlank()) {
        val path = documentId.substringAfter(':', documentId)
        val segments = path.split('/').filter { it.isNotBlank() }
        val targetIndex = segments.size - 1 - levelsUp
        if (targetIndex in segments.indices) {
            return segments[targetIndex]
        }
    }

    val start = DocumentFile.fromTreeUri(context, treeUri)
    var current = start
    for (i in 0 until levelsUp) {
        current = current?.parentFile ?: break
    }
    return current?.name?.takeIf { it.isNotBlank() }
        ?: current?.uri?.lastPathSegment
        ?: resolveFolderName(context, treeUri)
}

private fun resolveDisplayFolderName(context: Context, treeUri: Uri): String {
    val parentName = resolveAncestorFolderName(context, treeUri, 1)
    return parentName.takeIf { it.isNotBlank() && it != "VIDEO_TS" }
        ?: resolveFolderName(context, treeUri)
}

private fun resolveFileSizeBytes(context: Context, fileUri: Uri): Long {
    return runCatching {
        DocumentFile.fromSingleUri(context, fileUri)?.length()
    }.getOrNull()?.takeIf { it > 0L } ?: 0L
}

private fun releasePlaybackAudioFocus(
    audioManager: AudioManager,
    audioFocusRequest: AudioFocusRequest?,
    audioFocusChangeListener: AudioManager.OnAudioFocusChangeListener
) {
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
        if (audioFocusRequest != null) {
            audioManager.abandonAudioFocusRequest(audioFocusRequest)
        }
    } else {
        @Suppress("DEPRECATION")
        audioManager.abandonAudioFocus(audioFocusChangeListener)
    }
}

private data class RecentFolderItem(
    val folderUri: String,
    val folderName: String,
    val timestamp: Long
)

private fun recentFolders(entries: List<HistoryEntry>): List<RecentFolderItem> {
    return entries
        .groupBy { it.folderUri }
        .map { (_, group) ->
            val latest = group.maxByOrNull { it.timestamp } ?: group.first()
            RecentFolderItem(
                folderUri = latest.folderUri,
                folderName = latest.folderName,
                timestamp = latest.timestamp
            )
        }
        .sortedByDescending { it.timestamp }
        .take(10)
}

@Composable
fun MainApp(viewModel: MainViewModel = viewModel(), activity: MainActivity) {
    LaunchedEffect(Unit) {
        if (viewModel.currentScreen == Screen.Loading) {
            viewModel.bootstrap(activity)
        }
    }

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        if (viewModel.playbackFinishedMessage != null) {
            AlertDialog(
                onDismissRequest = { viewModel.clearPlaybackFinishedMessage() },
                title = { Text("再生が終わりました") },
                text = { Text(viewModel.playbackFinishedMessage ?: "再生が終わりました。") },
                confirmButton = {
                    Button(onClick = { viewModel.clearPlaybackFinishedMessage() }) {
                        Text("OK")
                    }
                }
            )
        }

        if (viewModel.currentScreen == Screen.FileList && viewModel.startupResumeEntry != null) {
            val resumeEntry = viewModel.startupResumeEntry
            if (resumeEntry != null) {
                AlertDialog(
                    onDismissRequest = {
                        viewModel.dismissStartupResume()
                    },
                    title = { Text("前回の続き") },
                    text = {
                        Text("前回の続きから再生しますか？")
                    },
                    confirmButton = {
                        Button(onClick = {
                            viewModel.viewModelScope.launch {
                                viewModel.openHistoryEntry(activity, resumeEntry)
                            }
                        }) {
                            Text("OK")
                        }
                    },
                    dismissButton = {
                        Button(onClick = {
                            viewModel.dismissStartupResume()
                        }) {
                            Text("キャンセル")
                        }
                    }
                )
            }
        }

        when (val screen = viewModel.currentScreen) {
            is Screen.Loading -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
            is Screen.FileList -> VobFileListScreen(
                viewModel = viewModel,
                modifier = Modifier.padding(innerPadding),
                onFileSelected = { index ->
                    viewModel.currentScreen = Screen.Player(viewModel.vobFiles, index)
                }
            )
            is Screen.History -> HistoryScreen(
                viewModel = viewModel,
                activity = activity,
                modifier = Modifier.padding(innerPadding),
                onBack = {
                    viewModel.currentScreen = Screen.FileList
                },
                onOpenFolder = { entry ->
                    viewModel.viewModelScope.launch {
                        viewModel.openHistoryEntry(activity, entry)
                    }
                },
                onDeleteEntry = { entry ->
                    viewModel.viewModelScope.launch {
                        viewModel.deleteHistoryEntry(activity, entry)
                    }
                },
                onClearAll = {
                    viewModel.viewModelScope.launch {
                        viewModel.clearHistory(activity)
                        viewModel.currentScreen = Screen.FileList
                    }
                }
            )

            is Screen.Player -> PlayerScreen(
                files = screen.files,
                currentIndex = screen.currentIndex,
                startPositionMs = screen.startPositionMs,
                modifier = Modifier.padding(innerPadding),
                activity = activity,
                folderName = viewModel.currentFolderName,
                onSavePlaybackState = { fileUri, positionMs, durationMs ->
                    viewModel.viewModelScope.launch {
                        viewModel.savePlaybackState(
                            context = activity,
                            folderUri = viewModel.currentFolderUri,
                            folderName = viewModel.currentFolderName,
                            fileUri = fileUri,
                            fileName = viewModel.vobFiles.getOrNull(screen.currentIndex)?.name ?: "Unknown",
                            fileSizeBytes = viewModel.vobFiles.getOrNull(screen.currentIndex)?.sizeBytes ?: 0L,
                            positionMs = positionMs,
                            durationMs = durationMs
                        )
                    }
                },
                onBack = {
                    activity.isPlayerActive.value = false
                    viewModel.currentScreen = Screen.FileList
                },
                onNavigate = { newIndex ->
                    viewModel.currentScreen = Screen.Player(screen.files, newIndex)
                },
                onPlaybackFinished = {
                    activity.isPlayerActive.value = false
                    viewModel.currentScreen = Screen.FileList
                    viewModel.showPlaybackFinished(viewModel.currentFolderName)
                }
            )
        }
    }
}

@Composable
fun VobFileListScreen(
    viewModel: MainViewModel,
    modifier: Modifier = Modifier,
    onFileSelected: (Int) -> Unit
) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        uri?.let {
            context.contentResolver.takePersistableUriPermission(
                it,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            viewModel.loadFolder(context, it)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { launcher.launch(null) }) {
                Text("フォルダを選択")
            }
            Button(onClick = { viewModel.currentScreen = Screen.History }) {
                Text("履歴")
            }
        }

        Spacer(Modifier.height(16.dp))

        if (!viewModel.currentFolderName.isNullOrBlank() || !viewModel.currentArtistName.isNullOrBlank()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                )
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        text = viewModel.currentFolderName ?: "Unknown Folder",
                        style = MaterialTheme.typography.titleMedium
                    )
                    if (!viewModel.currentArtistName.isNullOrBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "アーティスト: ${viewModel.currentArtistName}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        when {
            viewModel.isLoading -> Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 24.dp),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
            viewModel.vobFiles.isEmpty() -> Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("VOBファイルが見つかりません。フォルダを選択してください。")
            }
            else -> {
                Text(
                    "VOBファイル ${viewModel.vobFiles.size} 件",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                HorizontalDivider()
                Spacer(Modifier.height(8.dp))
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    itemsIndexed(viewModel.vobFiles) { index, file ->
                        val isLargeFile = file.sizeBytes >= 1_000L * 1024L * 1024L
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .clickable { onFileSelected(index) },
                            colors = CardDefaults.cardColors(
                                containerColor = if (isLargeFile) {
                                    MaterialTheme.colorScheme.secondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surface
                                }
                            )
                        ) {
                            Row(
                                Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(width = 96.dp, height = 54.dp)
                                        .background(
                                            if (isLargeFile) {
                                                MaterialTheme.colorScheme.tertiaryContainer
                                            } else {
                                                Color(0xFF1E1E1E)
                                            }
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        "VOB",
                                        color = if (isLargeFile) {
                                            MaterialTheme.colorScheme.onTertiaryContainer
                                        } else {
                                            Color.Gray
                                        },
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                }

                                Spacer(Modifier.width(12.dp))

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        file.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        formatFileSize(file.sizeBytes),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (isLargeFile) {
                                            MaterialTheme.colorScheme.onSecondaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }

                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "${index + 1}",
                                    color = MaterialTheme.colorScheme.primary,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun HistoryScreen(
    viewModel: MainViewModel,
    activity: MainActivity,
    modifier: Modifier = Modifier,
    onBack: () -> Unit,
    onOpenFolder: (HistoryEntry) -> Unit,
    onDeleteEntry: (HistoryEntry) -> Unit,
    onClearAll: () -> Unit
) {
    val folders = recentFolders(viewModel.historyEntries)

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = onBack) { Text("Back") }
            Button(onClick = onClearAll, enabled = viewModel.historyEntries.isNotEmpty()) {
                Text("Clear All")
            }
        }

        Spacer(Modifier.height(16.dp))

        Text(
            text = "Recent Folders",
            style = MaterialTheme.typography.titleMedium
        )
        Spacer(Modifier.height(8.dp))

        if (folders.isEmpty()) {
            Text("No recent folders.")
        } else {
            LazyColumn(
                modifier = Modifier.height(160.dp)
            ) {
                itemsIndexed(folders) { _, folder ->
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .clickable {
                                val latest = viewModel.historyEntries
                                    .filter { it.folderUri == folder.folderUri }
                                    .maxByOrNull { it.timestamp }
                                if (latest != null) onOpenFolder(latest)
                            }
                    ) {
                        Column(Modifier.padding(16.dp)) {
                            Text(folder.folderName, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                folder.folderUri,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        Text(
            text = "Playback History",
            style = MaterialTheme.typography.titleMedium
        )
        Spacer(Modifier.height(8.dp))

        if (viewModel.historyEntries.isEmpty()) {
            Text("No history yet.")
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                itemsIndexed(viewModel.historyEntries) { _, entry ->
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .clickable { onOpenFolder(entry) }
                    ) {
                        Column(Modifier.padding(16.dp)) {
                            Text(entry.folderName, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                entry.fileName,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                formatFileSize(entry.fileSizeBytes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                if (entry.durationMs > 0L) {
                                    "Resume ${formatTime(entry.positionMs)} / ${formatTime(entry.durationMs)}"
                                } else {
                                    "Resume ${formatTime(entry.positionMs)} / Duration N/A"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { onOpenFolder(entry) }) {
                                    Text("Open")
                                }
                                Button(onClick = { onDeleteEntry(entry) }) {
                                    Text("Delete")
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
fun PlayerScreen(
    files: List<VobFileItem>,
    currentIndex: Int,
    startPositionMs: Long = 0L,
    modifier: Modifier = Modifier,
    activity: MainActivity,
    folderName: String?,
    onSavePlaybackState: (Uri, Long, Long) -> Unit,
    onBack: () -> Unit,
    onNavigate: (Int) -> Unit,
    onPlaybackFinished: () -> Unit
) {
    if (files.isEmpty()) {
        Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("No files to play")
        }
        return
    }

    val context = LocalContext.current
    val currentFile = files[currentIndex]
    val hasPrev = currentIndex > 0
    val hasNext = currentIndex < files.size - 1
    val isInPip = activity.isInPipMode
    val titleText = buildString {
        if (!folderName.isNullOrBlank()) {
            append(folderName)
            append("  ")
        }
        append("${currentIndex + 1}/${files.size}  ")
        append(currentFile.name)
    }

    val libVLC = remember {
        val options = arrayListOf(
            "-vvv",
            "--codec=all",
            "--demux=ps",
            "--no-drop-late-frames",
            "--no-skip-frames"
        )
        LibVLC(context, options)
    }
    val mediaPlayer = remember(libVLC) { MediaPlayer(libVLC) }
    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    val audioAttributes = remember {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
    }
    val audioFocusChangeListener = remember {
        AudioManager.OnAudioFocusChangeListener { focusChange ->
            when (focusChange) {
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    PipCommandBus.commands.tryEmit(PlayerCommand.Pause)
                }
            }
        }
    }
    val audioFocusRequest = remember(context, audioAttributes, audioFocusChangeListener) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(audioAttributes)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener(audioFocusChangeListener)
                .build()
        } else {
            null
        }
    }

    var controlsVisible by remember { mutableStateOf(true) }
    var isPlaying by remember { mutableStateOf(false) }
    var currentTime by remember { mutableStateOf(0L) }
    var totalTime by remember { mutableStateOf(0L) }
    var durationLocked by remember { mutableStateOf(false) }
    var isNavigating by remember { mutableStateOf(false) }
    var hasAppliedResumePosition by remember { mutableStateOf(false) }
    var vlcViewReady by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf("") }
    var sliderDragging by remember { mutableStateOf(false) }
    var sliderPosition by remember { mutableStateOf(0f) }
    var videoLayout by remember { mutableStateOf<VLCVideoLayout?>(null) }
    val clickSource = remember { MutableInteractionSource() }
    val lifecycleOwner = LocalLifecycleOwner.current
    val noisyReceiver = remember {
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    AudioManager.ACTION_AUDIO_BECOMING_NOISY -> {
                        PipCommandBus.commands.tryEmit(PlayerCommand.Pause)
                    }
                    BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                        val state = intent.getIntExtra(
                            BluetoothProfile.EXTRA_STATE,
                            BluetoothProfile.STATE_DISCONNECTED
                        )
                        if (state == BluetoothProfile.STATE_DISCONNECTED) {
                            PipCommandBus.commands.tryEmit(PlayerCommand.Pause)
                        }
                    }
                }
            }
        }
    }
    val mediaSession = remember(context) {
        MediaSession(context, "VOBSequentialPlayer").apply {
            setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
            )
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    PipCommandBus.commands.tryEmit(PlayerCommand.Play)
                }

                override fun onPause() {
                    PipCommandBus.commands.tryEmit(PlayerCommand.Pause)
                }

                override fun onStop() {
                    PipCommandBus.commands.tryEmit(PlayerCommand.Stop)
                }

                override fun onSkipToNext() {
                    PipCommandBus.commands.tryEmit(PlayerCommand.Next)
                }

                override fun onSkipToPrevious() {
                    PipCommandBus.commands.tryEmit(PlayerCommand.Previous)
                }

                override fun onSeekTo(pos: Long) {
                    PipCommandBus.commands.tryEmit(PlayerCommand.SeekTo(pos))
                }
            })
            isActive = true
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            onSavePlaybackState(currentFile.uri, currentTime, totalTime)
            mediaPlayer.stop()
            mediaPlayer.detachViews()
            mediaPlayer.release()
            libVLC.release()
            mediaSession.setActive(false)
            mediaSession.release()
            activity.isPlayerActive.value = false
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            runCatching {
                releasePlaybackAudioFocus(audioManager, audioFocusRequest, audioFocusChangeListener)
            }
        }
    }

    DisposableEffect(context) {
        val filter = IntentFilter().apply {
            addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(
            context,
            noisyReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        onDispose {
            runCatching { context.unregisterReceiver(noisyReceiver) }
        }
    }

    DisposableEffect(activity, isPlaying) {
        if (isPlaying) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    DisposableEffect(videoLayout, mediaPlayer) {
        val layout = videoLayout
        if (layout != null) {
            runCatching {
                mediaPlayer.detachViews()
            }
            runCatching {
                mediaPlayer.attachViews(layout, null, false, false)
                vlcViewReady = true
            }.onFailure { e ->
                errorMessage = e.message ?: "VLC init error"
            }
        }
        onDispose {
            if (layout != null) {
                runCatching {
                    mediaPlayer.detachViews()
                }
            }
        }
    }

    DisposableEffect(lifecycleOwner, videoLayout) {
        val observer = object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                val layout = videoLayout ?: return
                runCatching {
                    mediaPlayer.detachViews()
                    mediaPlayer.attachViews(layout, null, false, false)
                }.onFailure { e ->
                    errorMessage = e.message ?: "Failed to restore video output"
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(mediaPlayer, currentIndex) {
        isNavigating = false
        val listener = MediaPlayer.EventListener { event ->
            when (event.type) {
                MediaPlayer.Event.TimeChanged -> currentTime = mediaPlayer.time
                MediaPlayer.Event.LengthChanged -> totalTime = mediaPlayer.length
                MediaPlayer.Event.Playing -> {
                    isPlaying = true
                    activity.isPlayerActive.value = true
                    activity.updatePipActions(true)
                    mediaSession.isActive = true
                }
                MediaPlayer.Event.Paused,
                MediaPlayer.Event.Stopped -> {
                    isPlaying = false
                    activity.isPlayerActive.value = false
                    activity.updatePipActions(false)
                    runCatching {
                        releasePlaybackAudioFocus(audioManager, audioFocusRequest, audioFocusChangeListener)
                    }
                    mediaSession.isActive = true
                }
                MediaPlayer.Event.EndReached -> {
                    if (hasNext && !isNavigating) {
                        isNavigating = true
                        onNavigate(currentIndex + 1)
                    } else if (!isNavigating) {
                        onSavePlaybackState(
                            currentFile.uri,
                            totalTime.takeIf { it > 0L } ?: currentTime,
                            totalTime
                        )
                        onPlaybackFinished()
                    }
                }
                MediaPlayer.Event.EncounteredError -> {
                    errorMessage = "Failed to play ${currentFile.name}"
                    isPlaying = false
                }
            }
        }
        mediaPlayer.setEventListener(listener)
        onDispose { mediaPlayer.setEventListener(null) }
    }

    fun requestPlaybackAudioFocus(): Boolean {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val request = audioFocusRequest ?: return false
            audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    fun playWithAudioFocus() {
        if (requestPlaybackAudioFocus()) {
            mediaPlayer.play()
        } else {
            isPlaying = false
        }
    }

    LaunchedEffect(currentFile.uri, vlcViewReady) {
        if (!vlcViewReady) return@LaunchedEffect

        currentTime = 0L
        totalTime = 0L
        durationLocked = false
        errorMessage = ""
        hasAppliedResumePosition = false

        try {
            val media = createMedia(context, libVLC, currentFile.uri)
            mediaPlayer.stop()
            mediaPlayer.media = media
            media.release()
            playWithAudioFocus()
            if (startPositionMs > 0L && !hasAppliedResumePosition) {
                delay(300)
                mediaPlayer.time = startPositionMs
                hasAppliedResumePosition = true
            }
        } catch (e: Exception) {
            errorMessage = "Failed to play ${currentFile.name}: ${e.message ?: "Unknown error"}"
        }
    }

    LaunchedEffect(mediaPlayer, currentIndex) {
        while (true) {
            if (!sliderDragging) {
                val playerTime = mediaPlayer.time.coerceAtLeast(0L)
                val playerLength = mediaPlayer.length.coerceAtLeast(0L)

                if (!durationLocked && playerLength > 0L && playerLength < 24 * 60 * 60 * 1000L) {
                    totalTime = playerLength
                    durationLocked = true
                }

                if (totalTime > 0L) {
                    currentTime = playerTime.coerceIn(0L, totalTime)
                    sliderPosition = mediaPlayer.position.coerceIn(0f, 1f)
                } else {
                    currentTime = playerTime
                    sliderPosition = 0f
                }
            }
            delay(200)
        }
    }

    LaunchedEffect(mediaPlayer) {
        PipCommandBus.commands.collect { command ->
            when (command) {
                PlayerCommand.TogglePlayPause -> {
                    if (mediaPlayer.isPlaying) {
                        mediaPlayer.pause()
                    } else {
                        playWithAudioFocus()
                    }
                }
                PlayerCommand.Play -> playWithAudioFocus()
                PlayerCommand.Pause -> {
                    mediaPlayer.pause()
                    releasePlaybackAudioFocus(audioManager, audioFocusRequest, audioFocusChangeListener)
                }
                PlayerCommand.Stop -> {
                    mediaPlayer.pause()
                    onSavePlaybackState(currentFile.uri, currentTime, totalTime)
                    releasePlaybackAudioFocus(audioManager, audioFocusRequest, audioFocusChangeListener)
                }
                PlayerCommand.Next -> {
                    if (hasNext && !isNavigating) {
                        isNavigating = true
                        onNavigate(currentIndex + 1)
                    }
                }
                PlayerCommand.Previous -> {
                    if (currentTime > 3000L) {
                        mediaPlayer.time = 0L
                    } else if (hasPrev && !isNavigating) {
                        isNavigating = true
                        onNavigate(currentIndex - 1)
                    } else {
                        mediaPlayer.time = 0L
                    }
                }
                is PlayerCommand.SeekTo -> {
                    mediaPlayer.time = command.positionMs.coerceAtLeast(0L)
                }
            }
        }
    }

    LaunchedEffect(mediaSession, currentFile.uri, folderName, totalTime, currentTime, isPlaying) {
        val playbackTitle = folderName?.takeIf { it.isNotBlank() } ?: currentFile.name
        mediaSession.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, playbackTitle)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, playbackTitle)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, totalTime.coerceAtLeast(0L))
                .build()
        )

        val actions = MediaPlaybackState.ACTION_PLAY_PAUSE or
            MediaPlaybackState.ACTION_PLAY or
            MediaPlaybackState.ACTION_PAUSE or
            MediaPlaybackState.ACTION_STOP or
            MediaPlaybackState.ACTION_SKIP_TO_NEXT or
            MediaPlaybackState.ACTION_SKIP_TO_PREVIOUS or
            MediaPlaybackState.ACTION_SEEK_TO

        val state = if (isPlaying) MediaPlaybackState.STATE_PLAYING else MediaPlaybackState.STATE_PAUSED
        mediaSession.setPlaybackState(
            MediaPlaybackState.Builder()
                .setActions(actions)
                .setState(
                    state,
                    currentTime.coerceAtLeast(0L),
                    if (isPlaying) 1f else 0f,
                    SystemClock.elapsedRealtime()
                )
                .build()
        )
        mediaSession.isActive = true
    }

    LaunchedEffect(currentFile.uri, isPlaying) {
        if (!isPlaying) return@LaunchedEffect
        while (true) {
            delay(5000)
            onSavePlaybackState(currentFile.uri, currentTime, totalTime)
        }
    }

    LaunchedEffect(controlsVisible, isPlaying) {
        if (controlsVisible && isPlaying) {
            delay(3000)
            controlsVisible = false
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .clickable(
                interactionSource = clickSource,
                indication = null
            ) { controlsVisible = !controlsVisible }
    ) {
        AndroidView(
            factory = { ctx ->
                VLCVideoLayout(ctx).apply {
                    videoLayout = this
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        if (errorMessage.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.7f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = errorMessage,
                    color = Color.Red,
                    modifier = Modifier.padding(16.dp)
                )
            }
        }

        AnimatedVisibility(
            visible = controlsVisible && !isInPip.value,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f))
            ) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth()
                        .padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .background(Color(0xFF202124))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                role = Role.Button
                            ) { onBack() }
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        Text("← リストへ", color = Color.White)
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = titleText,
                        color = Color.White,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SimpleControlButton(
                        label = "-15",
                        onClick = {
                            mediaPlayer.time = (mediaPlayer.time - 15_000L).coerceAtLeast(0L)
                        },
                        width = 72.dp
                    )

                    SimpleControlButton(
                        label = if (isPlaying) "❚❚" else "▶",
                        onClick = {
                            if (mediaPlayer.isPlaying) mediaPlayer.pause() else mediaPlayer.play()
                        },
                        width = 92.dp
                    )

                    SimpleControlButton(
                        label = "+15",
                        onClick = {
                            val nextTime = mediaPlayer.time + 15_000L
                            mediaPlayer.time = if (totalTime > 0L) {
                                nextTime.coerceAtMost(totalTime)
                            } else {
                                nextTime
                            }
                        },
                        width = 72.dp
                    )
                }

                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 32.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(formatTime(currentTime), color = Color.White)
                    Slider(
                        value = sliderPosition,
                        onValueChange = { value ->
                            sliderDragging = true
                            sliderPosition = value
                            if (totalTime > 0L) {
                                currentTime = (totalTime * value).toLong()
                            }
                        },
                        onValueChangeFinished = {
                            if (totalTime > 0L) {
                                mediaPlayer.setPosition(sliderPosition)
                            }
                            sliderDragging = false
                        },
                        enabled = totalTime > 0L,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp)
                    )
                    Text(formatTime(totalTime), color = Color.White)
                }
            }
        }
    }
}

@Composable
private fun SimpleControlButton(
    label: String,
    onClick: () -> Unit,
    width: androidx.compose.ui.unit.Dp
) {
    Box(
        modifier = Modifier
            .width(width)
            .background(Color.Black.copy(alpha = 0.20f))
            .clickable(
                interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = onClick
            )
            .padding(vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = Color.White,
            style = MaterialTheme.typography.titleLarge
        )
    }
}

fun formatTime(ms: Long): String {
    val s = ms / 1000
    return String.format("%02d:%02d", s / 60, s % 60)
}

fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return "-- MB"
    val mb = bytes / 1024.0 / 1024.0
    return if (mb >= 10.0) {
        String.format("%.1f MB", mb)
    } else {
        String.format("%.2f MB", mb)
    }
}

private fun createMedia(
    context: Context,
    libVLC: LibVLC,
    uri: Uri
): Media {
    val asset: AssetFileDescriptor? = context.contentResolver.openAssetFileDescriptor(uri, "r")
    return if (asset != null) {
        val media = Media(libVLC, asset)
        media.setDefaultMediaPlayerOptions()
        media.addOption(":demux=ps")
        media.addOption(":no-video-title-show")
        media
    } else {
        val media = Media(libVLC, uri)
        media.setDefaultMediaPlayerOptions()
        media.addOption(":demux=ps")
        media.addOption(":no-video-title-show")
        media
    }
}

private suspend fun readPlaybackState(context: Context): PlaybackState? {
    return context.playbackDataStore.data.firstOrNull()
        ?.let { prefs ->
            PlaybackState(
                folderUri = prefs[PlaybackKeys.folderUri],
                fileUri = prefs[PlaybackKeys.fileUri],
                positionMs = prefs[PlaybackKeys.positionMs] ?: 0L,
                timestamp = prefs[PlaybackKeys.timestamp] ?: 0L
            )
        }
}
