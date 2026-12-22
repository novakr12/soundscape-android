package io.github.novakr12.soundscape

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.common.util.concurrent.ListenableFuture
import java.util.Locale

class LocalMusicActivity : AppCompatActivity() {
    private sealed class LocalRow {
        data class Song(val entry: LocalEntry, val accent: Int) : LocalRow()
        data class Album(val album: LocalAlbum, val accent: Int) : LocalRow()
        data class Folder(val folder: LocalFolder, val trackCount: Int, val accent: Int) : LocalRow()
    }

    private val main = Handler(Looper.getMainLooper())
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var pendingPlay: Pair<List<BridgeTrack>, Int>? = null

    private var folders: List<LocalFolder> = emptyList()
    private var allEntries: List<LocalEntry> = emptyList()
    private var filteredEntries: List<LocalEntry> = emptyList()
    private var entriesByFolder: Map<String, List<LocalEntry>> = emptyMap()
    private var albumGroups: List<LocalAlbum> = emptyList()
    private var groupMode: LocalGroupMode = LocalGroupMode.SONGS
    private var searchQuery: String = ""
    private var scanning: Boolean = false

    private lateinit var rootView: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var howView: TextView
    private lateinit var summaryView: TextView
    private lateinit var emptyView: TextView
    private lateinit var addFolderButton: Button
    private lateinit var foldersButton: Button
    private lateinit var rescanButton: Button
    private lateinit var shuffleButton: Button
    private lateinit var songsTabButton: Button
    private lateinit var albumsTabButton: Button
    private lateinit var foldersTabButton: Button
    private lateinit var searchInput: EditText
    private lateinit var recyclerView: RecyclerView
    private val adapter = LocalListAdapter()

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        val ctx = applicationContext
        Pools.io.execute {
            val updated = LocalLibraryStore.addFolder(ctx, uri)
            main.post {
                if (isFinishing || isDestroyed) return@post
                folders = updated
                updateHeader()
                triggerScan()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            val savedMode = savedInstanceState.getString(STATE_GROUP_MODE)
            groupMode = LocalGroupMode.entries.firstOrNull { it.name == savedMode } ?: LocalGroupMode.SONGS
            searchQuery = savedInstanceState.getString(STATE_SEARCH_QUERY).orEmpty()
        }
        matchBarsToTheme()

        rootView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppAccent.currentPageColor(this@LocalMusicActivity))
        }
        val sidePad = dp(20)
        val topPad = dp(16)
        val bottomPad = dp(16)
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime(),
            )
            view.updatePadding(
                left = sidePad + bars.left,
                top = topPad + bars.top,
                right = sidePad + bars.right,
                bottom = bottomPad + bars.bottom,
            )
            insets
        }

        titleView = text(getString(R.string.local_title), 26f, bold = true).apply {
            setPadding(0, 0, 0, dp(4))
        }
        summaryView = text("", 14f, muted = true).apply {
            setPadding(0, 0, 0, dp(6))
        }
        howView = text(getString(R.string.local_how), 13f, muted = true).apply {
            setPadding(0, 0, 0, dp(10))
        }

        addFolderButton = actionButton(getString(R.string.local_add_folder)) { openFolderPicker() }
        foldersButton = actionButton(getString(R.string.local_folders_btn, 0)) { showFoldersDialog() }
        rescanButton = actionButton(getString(R.string.local_rescan)) { triggerScan() }
        shuffleButton = actionButton(getString(R.string.local_shuffle)) { playShuffled() }

        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(addFolderButton, rowButtonParams(0))
            addView(foldersButton, rowButtonParams(dp(8)))
            addView(rescanButton, rowButtonParams(dp(8)))
            addView(shuffleButton, rowButtonParams(dp(8)))
        }
        val actionsScroller = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(actionsRow)
            setPadding(0, 0, 0, dp(10))
        }

        searchInput = EditText(this).apply {
            hint = getString(R.string.local_search_hint)
            setTextColor(ContextCompat.getColor(this@LocalMusicActivity, R.color.text))
            setHintTextColor(ContextCompat.getColor(this@LocalMusicActivity, R.color.muted))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isSingleLine = true
            setPadding(dp(4), dp(8), dp(4), dp(10))
            if (searchQuery.isNotEmpty()) setText(searchQuery)
            addTextChangedListener(
                object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        val next = s?.toString().orEmpty()
                        if (next == searchQuery) return
                        searchQuery = next
                        rebuildVisibleList()
                    }
                },
            )
        }

        songsTabButton = tabButton(getString(R.string.local_tab_songs)) { selectMode(LocalGroupMode.SONGS) }
        albumsTabButton = tabButton(getString(R.string.local_tab_albums)) { selectMode(LocalGroupMode.ALBUMS) }
        foldersTabButton = tabButton(getString(R.string.local_tab_folders)) { selectMode(LocalGroupMode.FOLDERS) }
        val tabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(6))
            addView(songsTabButton, tabParams())
            addView(albumsTabButton, tabParams())
            addView(foldersTabButton, tabParams())
        }

        emptyView = text("", 15f, muted = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(32), dp(16), dp(32))
        }
        recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@LocalMusicActivity)
            addItemDecoration(DividerItemDecoration(this@LocalMusicActivity, LinearLayoutManager.VERTICAL))
            itemAnimator = null
            adapter = this@LocalMusicActivity.adapter
        }

        rootView.addView(titleView)
        rootView.addView(summaryView)
        rootView.addView(howView)
        rootView.addView(actionsScroller)
        rootView.addView(searchInput)
        rootView.addView(tabsRow)
        rootView.addView(
            recyclerView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        rootView.addView(
            emptyView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        setContentView(rootView)
        applySurfaceColors()
        reloadFromStore(scanIfNeeded = true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_GROUP_MODE, groupMode.name)
        outState.putString(STATE_SEARCH_QUERY, searchQuery)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        val future = MediaController.Builder(
            this,
            SessionToken(this, ComponentName(this, PlaybackService::class.java)),
        ).setListener(
            object : MediaController.Listener {
                override fun onDisconnected(disconnected: MediaController) {
                    if (controller === disconnected) {
                        controller = null
                    }
                }
            },
        ).buildAsync()
        controllerFuture = future
        future.addListener({
            if (controllerFuture !== future || isFinishing || isDestroyed) return@addListener
            val attached = runCatching { future.get() }.getOrNull() ?: return@addListener
            if (!attached.isConnected) return@addListener
            controller = attached
            val queued = pendingPlay
            if (queued != null) {
                pendingPlay = null
                sendPlayLocal(attached, queued.first, queued.second)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onResume() {
        super.onResume()
        applySurfaceColors()
        updateHeader()
        submitRows()
    }

    private fun applySurfaceColors() {
        val page = AppAccent.currentPageColor(this)
        val fg = AppAccent.currentTextColor(this)
        val muted = AppAccent.currentMutedColor(this)
        rootView.setBackgroundColor(page)
        titleView.setTextColor(fg)
        summaryView.setTextColor(muted)
        howView.setTextColor(muted)
        emptyView.setTextColor(muted)
        searchInput.setTextColor(fg)
        searchInput.setHintTextColor(muted)
        matchBarsToTheme()
    }

    override fun onStop() {
        controller = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun openFolderPicker() {
        try {
            pickFolder.launch(null)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.local_no_picker, Toast.LENGTH_SHORT).show()
        }
    }

    private fun reloadFromStore(scanIfNeeded: Boolean) {
        val ctx = applicationContext
        Pools.io.execute {
            val loadedFolders = LocalLibraryStore.folders(ctx)
            val loadedEntries = LocalLibraryStore.loadCached(ctx)
            main.post {
                if (isFinishing || isDestroyed) return@post
                folders = loadedFolders
                allEntries = loadedEntries
                rebuildVisibleList()
                if (scanIfNeeded && folders.isNotEmpty() && allEntries.isEmpty()) {
                    triggerScan()
                }
            }
        }
    }

    private fun triggerScan() {
        if (scanning) return
        if (folders.isEmpty()) {
            allEntries = emptyList()
            rebuildVisibleList()
            return
        }
        scanning = true
        updateHeader()
        Pools.io.execute {
            val scanned = LocalLibraryStore.scan(applicationContext)
            main.post {
                if (isFinishing || isDestroyed) return@post
                scanning = false
                allEntries = scanned
                folders = LocalLibraryStore.folders(this)
                rebuildVisibleList()
            }
        }
    }

    private fun selectMode(mode: LocalGroupMode) {
        if (groupMode == mode) return
        groupMode = mode
        updateHeader()
        submitRows()
    }

    private fun rebuildVisibleList() {
        filteredEntries = LocalLibrary.filterEntries(allEntries, searchQuery)
        entriesByFolder = filteredEntries.groupBy { it.folderUri }
        albumGroups = LocalLibrary.groupAlbums(filteredEntries)
        updateHeader()
        submitRows()
    }

    private fun submitRows() {
        val accent = AppAccent.currentColor(this)
        val rows: List<LocalRow> = when (groupMode) {
            LocalGroupMode.SONGS -> filteredEntries.map { entry ->
                LocalRow.Song(entry, accent)
            }
            LocalGroupMode.ALBUMS -> albumGroups.map { album ->
                LocalRow.Album(album, accent)
            }
            LocalGroupMode.FOLDERS -> folders.map { folder ->
                LocalRow.Folder(folder, entriesByFolder[folder.uri]?.size ?: 0, accent)
            }
        }
        val empty = rows.isEmpty()
        recyclerView.visibility = if (empty) View.GONE else View.VISIBLE
        emptyView.visibility = if (empty) View.VISIBLE else View.GONE
        adapter.submitList(rows)
    }

    private fun updateHeader() {
        summaryView.text = when {
            scanning -> getString(R.string.local_scanning)
            folders.isEmpty() -> getString(R.string.local_none)
            else -> getString(R.string.local_summary, allEntries.size, folders.size)
        }
        emptyView.text = when {
            scanning -> getString(R.string.local_scanning)
            folders.isEmpty() -> getString(R.string.local_none)
            allEntries.isEmpty() -> getString(R.string.local_empty_folder)
            else -> getString(R.string.local_no_matches)
        }

        foldersButton.text = getString(R.string.local_folders_btn, folders.size)
        foldersButton.isEnabled = folders.isNotEmpty()
        rescanButton.isEnabled = !scanning && folders.isNotEmpty()
        shuffleButton.isEnabled = filteredEntries.isNotEmpty()

        updateTabStyle(songsTabButton, groupMode == LocalGroupMode.SONGS)
        updateTabStyle(albumsTabButton, groupMode == LocalGroupMode.ALBUMS)
        updateTabStyle(foldersTabButton, groupMode == LocalGroupMode.FOLDERS)
    }

    private fun updateTabStyle(button: Button, selected: Boolean) {
        val color = if (selected) AppAccent.currentColor(this) else AppAccent.currentMutedColor(this)
        button.setTextColor(color)
        button.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun playShuffled() {
        val tracks = filteredEntries.map { it.track }.shuffled()
        if (tracks.isEmpty()) return
        playTracks(tracks, 0)
    }

    private fun playTracks(tracks: List<BridgeTrack>, at: Int) {
        if (tracks.isEmpty()) return
        val safeIndex = at.coerceIn(0, tracks.lastIndex)
        val track = tracks[safeIndex]
        if (AppAccent.isFromCover(this) && LocalLibrary.isLocalTrackId(track.trackId)) {
            refreshCoverAccent(LocalLibrary.uriFromTrackId(track.trackId))
        }
        val attached = controller
        if (attached == null) {
            pendingPlay = tracks to safeIndex
            return
        }
        sendPlayLocal(attached, tracks, safeIndex)
    }

    private fun refreshCoverAccent(uriString: String) {
        val ctx = applicationContext
        Pools.io.execute {
            val extracted = AppAccent.extractFromMediaUri(ctx, uriString)
            AppAccent.applyCoverColor(ctx, extracted)
            main.post {
                if (isFinishing || isDestroyed) return@post
                applySurfaceColors()
                updateHeader()
                submitRows()
            }
        }
    }

    private fun sendPlayLocal(target: MediaController, tracks: List<BridgeTrack>, at: Int) {
        target.sendCustomCommand(
            PlaybackBridge.CMD_PLAY_DOWNLOADS,
            PlaybackBridge.buildPlayDownloadsBundle(filesDir, tracks, at),
        )
    }

    private fun showFoldersDialog() {
        if (folders.isEmpty()) return
        val labels = folders.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.local_folders_btn, folders.size))
            .setItems(labels) { _, which ->
                val chosen = folders.getOrNull(which) ?: return@setItems
                confirmRemoveFolder(chosen)
            }
            .setPositiveButton(R.string.local_add_folder) { _, _ -> openFolderPicker() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmRemoveFolder(folder: LocalFolder) {
        AlertDialog.Builder(this)
            .setTitle(folder.name)
            .setMessage(folder.uri)
            .setPositiveButton(R.string.local_remove_folder) { _, _ ->
                val ctx = applicationContext
                Pools.io.execute {
                    val updatedFolders = LocalLibraryStore.removeFolder(ctx, folder.uri)
                    val updatedEntries = LocalLibraryStore.loadCached(ctx)
                    main.post {
                        if (isFinishing || isDestroyed) return@post
                        folders = updatedFolders
                        allEntries = updatedEntries
                        rebuildVisibleList()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showAlbumDialog(album: LocalAlbum) {
        val tracks = album.entries.map { it.track }
        val labels = album.entries.mapIndexed { idx, entry ->
            "${idx + 1}. ${entry.track.title}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(album.name)
            .setItems(labels) { _, which ->
                playTracks(tracks, which)
            }
            .setPositiveButton(R.string.local_play_all) { _, _ ->
                playTracks(tracks, 0)
            }
            .setNeutralButton(R.string.local_shuffle) { _, _ ->
                playTracks(tracks.shuffled(), 0)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun formatDuration(seconds: Double?): String? {
        if (seconds == null || seconds <= 0.0) return null
        val total = seconds.toLong()
        val mins = total / 60
        val secs = total % 60
        return String.format(Locale.ROOT, "%d:%02d", mins, secs)
    }

    private fun text(content: String, sizeSp: Float, bold: Boolean = false, muted: Boolean = false): TextView =
        TextView(this).apply {
            text = content
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(ContextCompat.getColor(context, if (muted) R.color.muted else R.color.text))
            if (bold) setTypeface(null, Typeface.BOLD)
        }

    private fun actionButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun tabButton(label: String, onClick: () -> Unit): Button = Button(
        this,
        null,
        android.R.attr.borderlessButtonStyle,
    ).apply {
        text = label
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setOnClickListener { onClick() }
    }

    private fun rowButtonParams(leftMargin: Int): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply {
        marginStart = leftMargin
    }

    private fun tabParams(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        0,
        ViewGroup.LayoutParams.WRAP_CONTENT,
        1f,
    )

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics,
    ).toInt()

    private object LocalRowDiff : DiffUtil.ItemCallback<LocalRow>() {
        override fun areItemsTheSame(oldItem: LocalRow, newItem: LocalRow): Boolean = when {
            oldItem is LocalRow.Song && newItem is LocalRow.Song ->
                oldItem.entry.track.trackId == newItem.entry.track.trackId
            oldItem is LocalRow.Album && newItem is LocalRow.Album ->
                oldItem.album.name == newItem.album.name && oldItem.album.artist == newItem.album.artist
            oldItem is LocalRow.Folder && newItem is LocalRow.Folder ->
                oldItem.folder.uri == newItem.folder.uri
            else -> false
        }

        override fun areContentsTheSame(oldItem: LocalRow, newItem: LocalRow): Boolean = oldItem == newItem
    }

    private class LocalRowHolder(
        val row: LinearLayout,
        val titleView: TextView,
        val subtitleView: TextView,
        val actionButton: Button,
    ) : RecyclerView.ViewHolder(row)

    private inner class LocalListAdapter : ListAdapter<LocalRow, LocalRowHolder>(LocalRowDiff) {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LocalRowHolder {
            val row = LinearLayout(this@LocalMusicActivity).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(12), 0, dp(12))
                showTouches()
            }
            val titleView = text("", 16f, bold = true)
            val subtitleView = text("", 13f, muted = true)
            val textBox = LinearLayout(this@LocalMusicActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(titleView)
                addView(subtitleView)
            }
            val action = Button(
                this@LocalMusicActivity,
                null,
                android.R.attr.borderlessButtonStyle,
            ).apply {
                isAllCaps = false
            }
            row.addView(
                textBox,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                },
            )
            row.addView(action)
            return LocalRowHolder(row, titleView, subtitleView, action)
        }

        override fun onBindViewHolder(holder: LocalRowHolder, position: Int) {
            holder.titleView.setTextColor(AppAccent.currentTextColor(this@LocalMusicActivity))
            holder.subtitleView.setTextColor(AppAccent.currentMutedColor(this@LocalMusicActivity))
            when (val item = getItem(position)) {
                is LocalRow.Song -> {
                    val entry = item.entry
                    holder.actionButton.setTextColor(item.accent)
                    holder.titleView.text = entry.track.title
                    val duration = formatDuration(entry.track.duration)
                    val album = entry.track.album?.takeIf { it.isNotBlank() }
                    holder.subtitleView.text = when {
                        album != null && duration != null ->
                            getString(R.string.local_meta_triple, entry.track.artist, album, duration)
                        album != null ->
                            getString(R.string.local_meta_pair, entry.track.artist, album)
                        duration != null ->
                            getString(R.string.local_meta_pair, entry.track.artist, duration)
                        else -> entry.track.artist
                    }
                    holder.actionButton.visibility = View.GONE
                    holder.actionButton.setOnClickListener(null)
                    holder.row.setOnClickListener {
                        val tracks = filteredEntries.map { it.track }
                        val idx = tracks.indexOfFirst { it.trackId == entry.track.trackId }
                        if (idx >= 0) {
                            playTracks(tracks, idx)
                        } else {
                            playTracks(listOf(entry.track), 0)
                        }
                    }
                }
                is LocalRow.Album -> {
                    val album = item.album
                    holder.actionButton.setTextColor(item.accent)
                    holder.titleView.text = album.name
                    holder.subtitleView.text = getString(
                        R.string.local_meta_pair,
                        album.artist,
                        getString(R.string.local_folder_tracks, album.entries.size),
                    )
                    holder.actionButton.visibility = View.VISIBLE
                    holder.actionButton.text = getString(R.string.local_play)
                    holder.actionButton.setOnClickListener {
                        playTracks(album.entries.map { it.track }, 0)
                    }
                    holder.row.setOnClickListener { showAlbumDialog(album) }
                }
                is LocalRow.Folder -> {
                    val folder = item.folder
                    holder.actionButton.setTextColor(item.accent)
                    holder.titleView.text = folder.name
                    holder.subtitleView.text = getString(R.string.local_folder_tracks, item.trackCount)
                    holder.actionButton.visibility = View.VISIBLE
                    holder.actionButton.text = getString(R.string.local_remove_folder)
                    holder.actionButton.setOnClickListener { confirmRemoveFolder(folder) }
                    holder.row.setOnClickListener {
                        val entries = entriesByFolder[folder.uri].orEmpty()
                        if (entries.isNotEmpty()) {
                            playTracks(entries.map { it.track }, 0)
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val STATE_GROUP_MODE = "group_mode"
        const val STATE_SEARCH_QUERY = "search_query"
    }
}
