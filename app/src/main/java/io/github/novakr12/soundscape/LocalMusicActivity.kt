package io.github.novakr12.soundscape

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.res.Configuration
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
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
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
import com.google.common.util.concurrent.ListenableFuture
import java.util.Locale

class LocalMusicActivity : AppCompatActivity() {
    private val main = Handler(Looper.getMainLooper())
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var pendingPlay: Pair<List<BridgeTrack>, Int>? = null

    private var folders: List<LocalFolder> = emptyList()
    private var allEntries: List<LocalEntry> = emptyList()
    private var filteredEntries: List<LocalEntry> = emptyList()
    private var albumGroups: List<LocalAlbum> = emptyList()
    private var groupMode: LocalGroupMode = LocalGroupMode.SONGS
    private var searchQuery: String = ""
    private var scanning: Boolean = false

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
    private lateinit var listView: ListView
    private val adapter = LocalListAdapter()

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        folders = LocalLibraryStore.addFolder(this, uri)
        updateHeader()
        triggerScan()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        matchBarsToTheme()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(this@LocalMusicActivity, R.color.page))
        }
        val sidePad = dp(20)
        val topPad = dp(16)
        val bottomPad = dp(16)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.updatePadding(
                left = sidePad + bars.left,
                top = topPad + bars.top,
                right = sidePad + bars.right,
                bottom = bottomPad + bars.bottom,
            )
            insets
        }

        val titleView = text(getString(R.string.local_title), 26f, bold = true).apply {
            setPadding(0, 0, 0, dp(4))
        }
        summaryView = text("", 14f, muted = true).apply {
            setPadding(0, 0, 0, dp(6))
        }
        val howView = text(getString(R.string.local_how), 13f, muted = true).apply {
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
            addTextChangedListener(
                object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        searchQuery = s?.toString().orEmpty()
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
        listView = ListView(this).apply {
            adapter = this@LocalMusicActivity.adapter
            dividerHeight = 1
            emptyView = this@LocalMusicActivity.emptyView
        }

        root.addView(titleView)
        root.addView(summaryView)
        root.addView(howView)
        root.addView(actionsScroller)
        root.addView(searchInput)
        root.addView(tabsRow)
        root.addView(
            listView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        root.addView(
            emptyView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        setContentView(root)
        reloadFromStore(scanIfNeeded = true)
    }

    override fun onStart() {
        super.onStart()
        val future = MediaController.Builder(
            this,
            SessionToken(this, ComponentName(this, PlaybackService::class.java)),
        ).buildAsync()
        controllerFuture = future
        future.addListener({
            val attached = runCatching { future.get() }.getOrNull() ?: return@addListener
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
        updateHeader()
        adapter.notifyDataSetChanged()
    }

    override fun onStop() {
        controller = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        matchBarsToTheme()
    }

    private fun openFolderPicker() {
        try {
            pickFolder.launch(null)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.local_no_picker, Toast.LENGTH_SHORT).show()
        }
    }

    private fun reloadFromStore(scanIfNeeded: Boolean) {
        folders = LocalLibraryStore.folders(this)
        allEntries = LocalLibraryStore.loadCached(this)
        rebuildVisibleList()
        if (scanIfNeeded && folders.isNotEmpty() && allEntries.isEmpty()) {
            triggerScan()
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
        rebuildVisibleList()
    }

    private fun rebuildVisibleList() {
        filteredEntries = LocalLibrary.filterEntries(allEntries, searchQuery)
        albumGroups = LocalLibrary.groupAlbums(filteredEntries)
        updateHeader()
        adapter.notifyDataSetChanged()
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
        val color = if (selected) AppAccent.currentColor(this) else ContextCompat.getColor(this, R.color.muted)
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
                updateHeader()
                adapter.notifyDataSetChanged()
            }
        }
    }

    private fun sendPlayLocal(target: MediaController, tracks: List<BridgeTrack>, at: Int) {
        target.sendCustomCommand(
            PlaybackBridge.CMD_PLAY_DOWNLOADS,
            Bundle().apply {
                putString(PlaybackBridge.KEY_TRACKS_JSON, PlaybackCodecs.encodeTracks(tracks))
                putInt(PlaybackBridge.KEY_INDEX, at)
            },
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
                folders = LocalLibraryStore.removeFolder(this, folder.uri)
                allEntries = LocalLibraryStore.loadCached(this)
                rebuildVisibleList()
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

    private inner class LocalListAdapter : BaseAdapter() {
        override fun getCount(): Int = when (groupMode) {
            LocalGroupMode.SONGS -> filteredEntries.size
            LocalGroupMode.ALBUMS -> albumGroups.size
            LocalGroupMode.FOLDERS -> folders.size
        }

        override fun getItem(position: Int): Any = when (groupMode) {
            LocalGroupMode.SONGS -> filteredEntries[position]
            LocalGroupMode.ALBUMS -> albumGroups[position]
            LocalGroupMode.FOLDERS -> folders[position]
        }

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = (convertView as? LinearLayout) ?: LinearLayout(this@LocalMusicActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(12), 0, dp(12))
                val textBox = LinearLayout(this@LocalMusicActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(text("", 16f, bold = true))
                    addView(text("", 13f, muted = true))
                }
                val action = Button(
                    this@LocalMusicActivity,
                    null,
                    android.R.attr.borderlessButtonStyle,
                ).apply {
                    isAllCaps = false
                    setTextColor(AppAccent.currentColor(context))
                }
                addView(
                    textBox,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    },
                )
                addView(action)
            }

            val textBox = row.getChildAt(0) as LinearLayout
            val titleView = textBox.getChildAt(0) as TextView
            val subtitleView = textBox.getChildAt(1) as TextView
            val actionButton = row.getChildAt(1) as Button
            actionButton.setTextColor(AppAccent.currentColor(this@LocalMusicActivity))

            when (groupMode) {
                LocalGroupMode.SONGS -> {
                    val entry = filteredEntries[position]
                    titleView.text = entry.track.title
                    val duration = formatDuration(entry.track.duration)
                    val albumPart = entry.track.album?.let { " · $it" }.orEmpty()
                    val durationPart = duration?.let { " · $it" }.orEmpty()
                    subtitleView.text = "${entry.track.artist}$albumPart$durationPart"
                    actionButton.visibility = View.GONE
                    row.setOnClickListener {
                        playTracks(filteredEntries.map { it.track }, position)
                    }
                }
                LocalGroupMode.ALBUMS -> {
                    val album = albumGroups[position]
                    titleView.text = album.name
                    subtitleView.text = "${album.artist} · ${getString(R.string.local_folder_tracks, album.entries.size)}"
                    actionButton.visibility = View.VISIBLE
                    actionButton.text = getString(R.string.local_play)
                    actionButton.setOnClickListener {
                        playTracks(album.entries.map { it.track }, 0)
                    }
                    row.setOnClickListener { showAlbumDialog(album) }
                }
                LocalGroupMode.FOLDERS -> {
                    val folder = folders[position]
                    val folderEntries = filteredEntries.filter { it.folderUri == folder.uri }
                    titleView.text = folder.name
                    subtitleView.text = getString(R.string.local_folder_tracks, folderEntries.size)
                    actionButton.visibility = View.VISIBLE
                    actionButton.text = getString(R.string.local_remove_folder)
                    actionButton.setOnClickListener { confirmRemoveFolder(folder) }
                    row.setOnClickListener {
                        if (folderEntries.isNotEmpty()) {
                            playTracks(folderEntries.map { it.track }, 0)
                        }
                    }
                }
            }
            return row
        }
    }
}
