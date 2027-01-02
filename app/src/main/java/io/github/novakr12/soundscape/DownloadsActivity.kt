package io.github.novakr12.soundscape

import android.content.ComponentName
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.common.util.concurrent.ListenableFuture

@OptIn(UnstableApi::class)
class DownloadsActivity : AppCompatActivity() {
    private data class ItemKey(val trackId: String, val state: Int, val bytes: Long, val percent: Int)
    private data class ViewKey(
        val summary: String?,
        val wifiOnly: Boolean,
        val autoSyncLoved: Boolean,
        val pinnedCount: Int,
        val syncing: Boolean,
        val syncStatus: String?,
        val items: List<ItemKey>,
    )

    private sealed class Row {
        data class Header(
            val summary: String?,
            val wifiOnly: Boolean,
            val autoSyncLoved: Boolean,
            val pinnedCount: Int,
            val syncing: Boolean,
            val syncStatus: String?,
            val empty: Boolean,
        ) : Row()
        data class GroupHeader(
            val groupKey: String,
            val album: String,
            val meta: String,
            val playable: List<BridgeTrack>,
            val trackIds: List<String>,
        ) : Row()

        data class Song(
            val trackId: String,
            val label: String,
            val playable: List<BridgeTrack>?,
            val index: Int,
        ) : Row()

        data object Footer : Row()
    }

    private lateinit var recyclerView: RecyclerView
    private lateinit var adapter: DownloadsAdapter
    private val main = Handler(Looper.getMainLooper())
    private var controller: ListenableFuture<MediaController>? = null
    private var connectedController: MediaController? = null
    private var pendingPlay: Pair<List<BridgeTrack>, Int>? = null
    private var lastShown: ViewKey? = null
    private var syncStatus: String? = null
    private var syncing = false
    private var syncAgain = false
    private val lists = Pools.serial("soundscape-downloads-list")
    private val render = Runnable { show() }
    private val progress = Runnable { show() }
    private val refresh: () -> Unit = {
        main.removeCallbacks(render)
        main.postDelayed(render, REFRESH_DEBOUNCE_MS)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        adapter = DownloadsAdapter()
        val padSide = dp(20)
        val padTop = dp(20)
        val padBottom = dp(32)
        recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@DownloadsActivity)
            itemAnimator = null
            clipToPadding = false
            setBackgroundColor(AppAccent.currentPageColor(this@DownloadsActivity))
            setPadding(padSide, padTop, padSide, padBottom)
            adapter = this@DownloadsActivity.adapter
        }
        setContentView(recyclerView)
        title = getString(R.string.downloads_title)
        ViewCompat.setOnApplyWindowInsetsListener(recyclerView) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.updatePadding(
                top = padTop + bars.top,
                bottom = padBottom + bars.bottom,
                left = padSide + bars.left,
                right = padSide + bars.right,
            )
            insets
        }
        matchBarsToTheme()
        Downloads.watch(this, refresh)
        show()
    }

    override fun onResume() {
        super.onResume()
        recyclerView.setBackgroundColor(AppAccent.currentPageColor(this))
        matchBarsToTheme()
        val app = applicationContext
        Pools.io.execute { Downloads.resume(app) }
        lastShown = null
        show()
    }

    override fun onStop() {
        if (connectedController != null) {
            connectedController = null
            controller?.let { MediaController.releaseFuture(it) }
            controller = null
        }
        super.onStop()
    }

    override fun onDestroy() {
        Downloads.unwatch(this, refresh)
        main.removeCallbacksAndMessages(null)
        pendingPlay = null
        connectedController = null
        lists.shutdown()
        controller?.let { MediaController.releaseFuture(it) }
        controller = null
        super.onDestroy()
    }

    private fun show() {
        if (isFinishing || isDestroyed) return
        val app = applicationContext
        lists.execute {
            val stored = Downloads.stored(app)
            val summary = Downloads.summary(app)
            main.post { show(stored, summary) }
        }
    }

    private fun show(stored: List<Stored>, summary: String?) {
        if (isFinishing || isDestroyed) return
        main.removeCallbacks(progress)
        if (Downloads.isDownloading(stored) && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            main.postDelayed(progress, PROGRESS_EVERY_MS)
        }
        val settings = Settings(this)
        val wifiOnly = settings.downloadsWifiOnly
        val autoSyncLoved = settings.autoSyncLoved
        val pinnedCount = settings.pinnedDownloads.size
        val key = ViewKey(
            summary = summary,
            wifiOnly = wifiOnly,
            autoSyncLoved = autoSyncLoved,
            pinnedCount = pinnedCount,
            syncing = syncing,
            syncStatus = syncStatus,
            items = stored.map { item ->
                ItemKey(
                    trackId = item.track.trackId,
                    state = item.state,
                    bytes = if (item.state == Download.STATE_COMPLETED) item.bytes else 0L,
                    percent = if (item.state == Download.STATE_COMPLETED || item.state == Download.STATE_FAILED) {
                        0
                    } else {
                        item.percent.coerceAtLeast(0f).toInt()
                    },
                )
            },
        )
        if (key == lastShown) return
        lastShown = key

        val rows = ArrayList<Row>(stored.size + 4)
        rows.add(
            Row.Header(
                summary = summary,
                wifiOnly = wifiOnly,
                autoSyncLoved = autoSyncLoved,
                pinnedCount = pinnedCount,
                syncing = syncing,
                syncStatus = syncStatus,
                empty = stored.isEmpty(),
            ),
        )
        if (stored.isNotEmpty()) {
            val groups = stored.groupBy { DownloadData.groupName(it.track) to it.track.artist }
                .entries
                .sortedWith(
                    compareBy(
                        { it.key.first.lowercase() },
                        { it.key.second.lowercase() },
                        { it.key.first },
                        { it.key.second },
                    ),
                )
            for ((groupKey, items) in groups) {
                val (album, artist) = groupKey
                val done = items.count { it.state == Download.STATE_COMPLETED }
                val line = if (done == items.size) {
                    DownloadData.summary(done, items.sumOf { it.bytes }) ?: ""
                } else {
                    getString(R.string.downloads_progress, done, items.size)
                }
                val playable = items.filter { it.state == Download.STATE_COMPLETED }.map { it.track }
                rows.add(
                    Row.GroupHeader(
                        groupKey = "$album\u0000$artist",
                        album = album,
                        meta = "$artist · $line",
                        playable = playable,
                        trackIds = items.map { it.track.trackId },
                    ),
                )
                var playableIndex = 0
                for (item in items) {
                    val state = when (item.state) {
                        Download.STATE_COMPLETED -> ""
                        Download.STATE_FAILED -> " · " + getString(R.string.downloads_failed)
                        Download.STATE_DOWNLOADING ->
                            " · " + getString(R.string.downloads_downloading, item.percent.coerceAtLeast(0f).toInt())
                        else -> " · " + getString(R.string.downloads_waiting, item.percent.coerceAtLeast(0f).toInt())
                    }
                    val index = if (item.state == Download.STATE_COMPLETED) playableIndex++ else -1
                    rows.add(
                        Row.Song(
                            trackId = item.track.trackId,
                            label = "${item.track.title}$state",
                            playable = playable.takeIf { index >= 0 },
                            index = index,
                        ),
                    )
                }
            }
            rows.add(Row.Footer)
        }
        adapter.submitList(rows)
    }

    private fun play(tracks: List<BridgeTrack>, at: Int) {
        if (tracks.isEmpty() || isFinishing || isDestroyed) return
        val index = at.coerceAtLeast(0)
        connectedController?.takeIf { it.isConnected }?.let { active ->
            sendPlayDownloads(active, tracks, index)
            return
        }
        pendingPlay = tracks to index
        if (controller != null) return
        val future = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java)))
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(c: MediaController) {
                    if (connectedController !== c) return
                    connectedController = null
                    controller = null
                }
            })
            .buildAsync()
            .also { controller = it }
        future.addListener({
            if (isFinishing || isDestroyed) return@addListener
            val built = runCatching { future.get() }.getOrNull()
            if (built == null || !built.isConnected) {
                if (controller === future) controller = null
                connectedController = null
                return@addListener
            }
            connectedController = built
            val pending = pendingPlay
            pendingPlay = null
            if (pending != null) {
                sendPlayDownloads(built, pending.first, pending.second)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun openPinnedPlaylistsDialog() {
        val settings = Settings(this)
        val server = settings.server
        val token = settings.token
        if (server == null || token == null) {
            syncStatus = getString(R.string.downloads_connect_first)
            show()
            return
        }
        syncStatus = getString(R.string.downloads_pinned_loading)
        show()
        Pools.io.execute {
            val answer = NoticeWorker.fetch(Car.address(server, "playlists"), token)
            main.post {
                if (isFinishing || isDestroyed) return@post
                val (status, body) = answer ?: run {
                    syncStatus = getString(R.string.downloads_pinned_error)
                    show()
                    return@post
                }
                if (status != 200 || body == null) {
                    syncStatus = getString(R.string.downloads_pinned_error)
                    show()
                    return@post
                }
                val page = Car.page(body)
                if (page == null || !page.connected) {
                    syncStatus = getString(R.string.downloads_pinned_error)
                    show()
                    return@post
                }
                val folders = page.items.mapNotNull { entry ->
                    (entry as? CarEntry.Folder)?.takeIf { PinnedSync.isPlaylistNode(it.node) }
                }
                if (folders.isEmpty()) {
                    syncStatus = getString(R.string.downloads_pinned_empty)
                    show()
                    return@post
                }
                syncStatus = null
                show()
                val existingNodes = Settings(this).pinnedDownloads.mapTo(HashSet()) { it.node }
                val labels = folders.map { folder ->
                    if (folder.subtitle != null) "${folder.title} (${folder.subtitle})" else folder.title
                }.toTypedArray()
                val checked = BooleanArray(folders.size) { existingNodes.contains(folders[it].node) }
                AlertDialog.Builder(this)
                    .setTitle(R.string.downloads_pinned_title)
                    .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                        checked[which] = isChecked
                    }
                    .setPositiveButton(R.string.downloads_pinned_save) { _, _ ->
                        val selected = folders.indices.mapNotNull { index ->
                            if (checked[index]) PinnedTarget(folders[index].node, folders[index].title) else null
                        }
                        Settings(this).pinnedDownloads = PinnedSync.sanitize(selected)
                        DownloadSyncWorker.refreshSchedule(this)
                        show()
                        if (selected.isNotEmpty()) runSyncNow()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun runSyncNow() {
        if (syncing) {
            syncAgain = true
            return
        }
        val settings = Settings(this)
        if (settings.server == null || settings.token == null) {
            syncStatus = getString(R.string.downloads_connect_first)
            show()
            return
        }
        syncing = true
        syncStatus = getString(R.string.downloads_syncing)
        show()
        val app = applicationContext
        Pools.io.execute {
            val outcome = DownloadSyncWorker.sync(app, background = false)
            main.post {
                val again = syncAgain
                syncAgain = false
                syncing = false
                if (isFinishing || isDestroyed) {
                    if (again) DownloadSyncWorker.syncNow(app)
                    return@post
                }
                if (again) {
                    runSyncNow()
                    return@post
                }
                syncStatus = describe(outcome)
                show()
            }
        }
    }

    private fun describe(outcome: DownloadSyncWorker.Companion.SyncOutcome): String = when {
        outcome.unauthorized -> getString(R.string.downloads_connect_first)
        outcome.unreachable -> getString(R.string.downloads_sync_unreachable)
        else -> buildList {
            if (outcome.queued > 0) add(getString(R.string.downloads_sync_queued, outcome.queued))
            if (outcome.unchecked > 0) add(getString(R.string.downloads_sync_unchecked))
            if (outcome.gone > 0) add(getString(R.string.downloads_sync_gone))
            if (isEmpty()) add(getString(R.string.downloads_sync_up_to_date))
            if (Settings(this@DownloadsActivity).autoSyncLoved) add(getString(R.string.downloads_sync_loved_limit))
        }.joinToString(" ")
    }

    private fun sendPlayDownloads(target: MediaController, tracks: List<BridgeTrack>, at: Int) {
        target.sendCustomCommand(
            PlaybackBridge.CMD_PLAY_DOWNLOADS,
            PlaybackBridge.buildPlayDownloadsBundle(filesDir, tracks, at),
        )
    }

    private object RowDiff : DiffUtil.ItemCallback<Row>() {
        override fun areItemsTheSame(oldItem: Row, newItem: Row): Boolean = when {
            oldItem is Row.Header && newItem is Row.Header -> true
            oldItem is Row.GroupHeader && newItem is Row.GroupHeader -> oldItem.groupKey == newItem.groupKey
            oldItem is Row.Song && newItem is Row.Song -> oldItem.trackId == newItem.trackId
            oldItem is Row.Footer && newItem is Row.Footer -> true
            else -> false
        }

        override fun areContentsTheSame(oldItem: Row, newItem: Row): Boolean = oldItem == newItem
    }

    private inner class DownloadsAdapter : ListAdapter<Row, RecyclerView.ViewHolder>(RowDiff) {
        fun updateWifi(checked: Boolean) {
            val first = currentList.firstOrNull() as? Row.Header ?: return
            val next = currentList.toMutableList()
            next[0] = first.copy(wifiOnly = checked)
            submitList(next)
        }

        fun updateAutoLoved(checked: Boolean) {
            val first = currentList.firstOrNull() as? Row.Header ?: return
            val next = currentList.toMutableList()
            next[0] = first.copy(autoSyncLoved = checked)
            submitList(next)
        }

        override fun getItemViewType(position: Int): Int = when (getItem(position)) {
            is Row.Header -> TYPE_HEADER
            is Row.GroupHeader -> TYPE_GROUP
            is Row.Song -> TYPE_SONG
            Row.Footer -> TYPE_FOOTER
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val fullWidth = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            return when (viewType) {
                TYPE_HEADER -> {
                    val titleView = text(getString(R.string.downloads_title), 24f, bold = true)
                    val summaryView = text("", 15f, muted = true)
                    val wifiSwitch = SwitchCompat(this@DownloadsActivity).apply {
                        text = getString(R.string.downloads_wifi_only)
                        minHeight = dp(48)
                    }
                    val lovedSwitch = SwitchCompat(this@DownloadsActivity).apply {
                        text = getString(R.string.downloads_auto_loved)
                        minHeight = dp(48)
                    }
                    val pinnedButton = Button(this@DownloadsActivity).apply {
                        isAllCaps = false
                        setOnClickListener { openPinnedPlaylistsDialog() }
                    }
                    val syncButton = Button(this@DownloadsActivity).apply {
                        text = getString(R.string.downloads_sync_now)
                        isAllCaps = false
                        setOnClickListener { runSyncNow() }
                    }
                    val actionsRow = LinearLayout(this@DownloadsActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        addView(pinnedButton)
                        addView(syncButton)
                    }
                    val syncStatusView = text("", 13f, muted = true)
                    val howView = text(getString(R.string.downloads_how), 15f, muted = true)
                    val localButton = Button(this@DownloadsActivity).apply {
                        text = getString(R.string.downloads_open_local)
                        isAllCaps = false
                        setOnClickListener {
                            startActivity(android.content.Intent(this@DownloadsActivity, LocalMusicActivity::class.java))
                        }
                    }
                    val view = LinearLayout(this@DownloadsActivity).apply {
                        layoutParams = fullWidth
                        orientation = LinearLayout.VERTICAL
                        addView(titleView)
                        addView(summaryView)
                        addView(wifiSwitch)
                        addView(lovedSwitch)
                        addView(actionsRow)
                        addView(syncStatusView)
                        addView(howView)
                        addView(localButton)
                    }
                    HeaderHolder(view, summaryView, wifiSwitch, lovedSwitch, pinnedButton, syncButton, syncStatusView, howView)
                }
                TYPE_GROUP -> {
                    val albumView = text("", 18f, bold = true)
                    val metaView = text("", 14f, muted = true)
                    val playButton = button(getString(R.string.downloads_play))
                    val removeButton = button(getString(R.string.downloads_remove))
                    val actions = LinearLayout(this@DownloadsActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        addView(playButton)
                        addView(removeButton)
                    }
                    val view = LinearLayout(this@DownloadsActivity).apply {
                        layoutParams = fullWidth
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, dp(20), 0, 0)
                        addView(albumView)
                        addView(metaView)
                        addView(actions)
                    }
                    GroupHolder(view, albumView, metaView, playButton, removeButton)
                }
                TYPE_SONG -> {
                    val song = text("", 15f).apply {
                        layoutParams = fullWidth
                        minHeight = dp(40)
                        gravity = Gravity.CENTER_VERTICAL
                        showTouches()
                    }
                    SongHolder(song)
                }
                else -> {
                    val view = LinearLayout(this@DownloadsActivity).apply {
                        layoutParams = fullWidth
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, dp(28), 0, 0)
                        addView(
                            button(getString(R.string.downloads_remove_all)).apply {
                                setOnClickListener {
                                    AlertDialog.Builder(this@DownloadsActivity)
                                        .setMessage(R.string.downloads_remove_all_ask)
                                        .setPositiveButton(R.string.downloads_remove_all) { _, _ ->
                                            Downloads.removeAll(this@DownloadsActivity)
                                        }
                                        .setNegativeButton(android.R.string.cancel, null)
                                        .show()
                                }
                            },
                        )
                    }
                    FooterHolder(view)
                }
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = getItem(position)) {
                is Row.Header -> {
                    val h = holder as HeaderHolder
                    h.summary.text = item.summary ?: getString(R.string.downloads_none)
                    h.wifi.setOnCheckedChangeListener(null)
                    h.wifi.isChecked = item.wifiOnly
                    tintSwitch(h.wifi)
                    h.wifi.setOnCheckedChangeListener { _, checked ->
                        Downloads.setWifiOnly(this@DownloadsActivity, checked)
                        adapter.updateWifi(checked)
                        lastShown = lastShown?.copy(wifiOnly = checked)
                    }
                    h.loved.setOnCheckedChangeListener(null)
                    h.loved.isChecked = item.autoSyncLoved
                    tintSwitch(h.loved)
                    h.loved.setOnCheckedChangeListener { _, checked ->
                        Settings(this@DownloadsActivity).autoSyncLoved = checked
                        DownloadSyncWorker.refreshSchedule(this@DownloadsActivity)
                        adapter.updateAutoLoved(checked)
                        lastShown = lastShown?.copy(autoSyncLoved = checked)
                        show()
                        if (checked) runSyncNow()
                    }
                    h.pinned.text = if (item.pinnedCount > 0) {
                        getString(R.string.downloads_pinned_playlists_count, item.pinnedCount)
                    } else {
                        getString(R.string.downloads_pinned_playlists)
                    }
                    h.sync.isEnabled = !item.syncing && (item.autoSyncLoved || item.pinnedCount > 0)
                    h.syncStatus.text = item.syncStatus ?: ""
                    h.syncStatus.visibility = if (item.syncStatus != null) View.VISIBLE else View.GONE
                    h.how.visibility = if (item.empty) View.VISIBLE else View.GONE
                }
                is Row.GroupHeader -> {
                    val h = holder as GroupHolder
                    h.album.text = item.album
                    h.meta.text = item.meta
                    if (item.playable.isNotEmpty()) {
                        h.play.visibility = View.VISIBLE
                        h.play.setOnClickListener { play(item.playable, 0) }
                    } else {
                        h.play.visibility = View.GONE
                        h.play.setOnClickListener(null)
                    }
                    h.remove.setOnClickListener {
                        Downloads.remove(this@DownloadsActivity, item.trackIds)
                    }
                }
                is Row.Song -> {
                    val h = holder as SongHolder
                    h.song.text = item.label
                    if (item.playable != null && item.index >= 0) {
                        h.song.setOnClickListener { play(item.playable, item.index) }
                        h.song.isClickable = true
                    } else {
                        h.song.setOnClickListener(null)
                        h.song.isClickable = false
                    }
                }
                Row.Footer -> Unit
            }
        }
    }

    private class HeaderHolder(
        view: View,
        val summary: TextView,
        val wifi: SwitchCompat,
        val loved: SwitchCompat,
        val pinned: Button,
        val sync: Button,
        val syncStatus: TextView,
        val how: TextView,
    ) : RecyclerView.ViewHolder(view)

    private class GroupHolder(
        view: View,
        val album: TextView,
        val meta: TextView,
        val play: Button,
        val remove: Button,
    ) : RecyclerView.ViewHolder(view)

    private class SongHolder(val song: TextView) : RecyclerView.ViewHolder(song)

    private class FooterHolder(view: View) : RecyclerView.ViewHolder(view)

    private fun tintSwitch(toggle: SwitchCompat) {
        val accent = AppAccent.currentColor(this)
        val muted = ContextCompat.getColor(this, R.color.muted)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        toggle.thumbTintList = ColorStateList(states, intArrayOf(accent, muted))
        toggle.trackTintList = ColorStateList(
            states,
            intArrayOf(
                ColorUtils.setAlphaComponent(accent, 0x77),
                ColorUtils.setAlphaComponent(muted, 0x44),
            ),
        )
    }

    private fun text(value: String, size: Float, bold: Boolean = false, muted: Boolean = false) = TextView(this).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(if (muted) AppAccent.currentMutedColor(context) else AppAccent.currentTextColor(context))
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun button(label: String) = Button(this).apply {
        text = label
    }

    private fun dp(value: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics,
    ).toInt()

    private companion object {
        const val REFRESH_DEBOUNCE_MS = 250L
        const val PROGRESS_EVERY_MS = 1_000L
        const val TYPE_HEADER = 0
        const val TYPE_GROUP = 1
        const val TYPE_SONG = 2
        const val TYPE_FOOTER = 3
    }
}
