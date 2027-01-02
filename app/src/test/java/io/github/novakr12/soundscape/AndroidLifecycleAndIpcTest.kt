package io.github.novakr12.soundscape

import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowApplication
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidLifecycleAndIpcTest {
    private lateinit var context: Context

    private fun track(
        id: String,
        title: String = "Song $id",
        artist: String = "Artist",
        album: String? = null,
    ) = BridgeTrack(
        trackId = id,
        songId = "song-$id",
        title = title,
        artist = artist,
        album = album,
        cover = null,
        duration = 180.0,
        level = 1.0,
    )

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
    }

    @Test
    fun buildPlayDownloadsBundleUsesInlineJsonWhenSmallAndTempFileWhenOversized() {
        val smallTracks = listOf(track("t1", title = "Song One"))
        val smallBundle = PlaybackBridge.buildPlayDownloadsBundle(context.filesDir, smallTracks, 0)
        assertNotNull(smallBundle.getString(PlaybackBridge.KEY_TRACKS_JSON))
        assertNull(smallBundle.getString(PlaybackBridge.KEY_TRACKS_FILE))
        assertEquals(0, smallBundle.getInt(PlaybackBridge.KEY_INDEX))

        val hugeTracks = (0 until 1200).map { i ->
            track(
                id = "track-$i",
                title = "Long Song Title Number $i For Binder Limit Testing",
                artist = "Example Artist $i",
                album = "Example Album Name $i",
            )
        }
        val hugeBundle = PlaybackBridge.buildPlayDownloadsBundle(context.filesDir, hugeTracks, 7)
        assertNull(hugeBundle.getString(PlaybackBridge.KEY_TRACKS_JSON))
        val stagedName = hugeBundle.getString(PlaybackBridge.KEY_TRACKS_FILE)
        assertNotNull(stagedName)
        assertEquals(7, hugeBundle.getInt(PlaybackBridge.KEY_INDEX))

        val stagedFile = File(context.filesDir, stagedName!!)
        assertTrue(stagedFile.exists())
        val consumed = QueueOps.consumeStagedTracks(context.filesDir, stagedName)
        assertNotNull(consumed)
        assertFalse(stagedFile.exists())
        val decoded = PlaybackCodecs.decodeTracks(consumed)
        assertEquals(1200, decoded.size)
        assertEquals("track-7", decoded[7].trackId)
    }

    @Test
    fun appBridgeProviderRoundTripsPrefsAndBatchedSettingsSnapshot() {
        val controller = Robolectric.buildContentProvider(AppBridgeProvider::class.java)
            .create("${context.packageName}.bridge")
        val provider = controller.get()

        val putUser = Bundle().apply { putString(AppBridgeProvider.KEY_VALUE, "alice") }
        assertNotNull(provider.call(AppBridgeProvider.METHOD_PREF_PUT_STRING, Settings.USER, putUser))
        val gotUser = provider.call(AppBridgeProvider.METHOD_PREF_GET_STRING, Settings.USER, null)
        assertEquals("alice", gotUser?.getString(AppBridgeProvider.KEY_VALUE))

        val putWifi = Bundle().apply { putBoolean(AppBridgeProvider.KEY_VALUE, true) }
        assertNotNull(provider.call(AppBridgeProvider.METHOD_PREF_PUT_BOOLEAN, Settings.WIFI_ONLY, putWifi))

        val putMobileQuality = Bundle().apply {
            putBoolean(AppBridgeProvider.KEY_REMOVE, false)
            putLong(AppBridgeProvider.KEY_VALUE, 160L)
        }
        assertNotNull(provider.call(AppBridgeProvider.METHOD_PREF_PUT_LONG, Settings.MOBILE_QUALITY, putMobileQuality))

        val snapshot = provider.call(AppBridgeProvider.METHOD_PREF_SETTINGS_SNAPSHOT, null, null)
        assertNotNull(snapshot)
        assertEquals("alice", snapshot!!.getString(Settings.USER))
        assertTrue(snapshot.getBoolean(Settings.WIFI_ONLY))
        assertEquals(160, snapshot.getInt(Settings.MOBILE_QUALITY))
        assertEquals(0, snapshot.getInt(Settings.DOWNLOAD_QUALITY))
        assertFalse(snapshot.getBoolean(Settings.TOKEN))
        assertTrue(snapshot.containsKey(Settings.NOTIFICATIONS))
        assertTrue(snapshot.containsKey(Settings.DISCORD))
        assertTrue(snapshot.containsKey(Settings.WEEKLY_RECAP))
        assertTrue(snapshot.containsKey(Settings.STREAK_REMINDER))
        assertTrue(snapshot.containsKey(Settings.UPDATE_NOTICE))

        val deviceId = provider.call(AppBridgeProvider.METHOD_PREF_DEVICE_ID, null, null)
            ?.getString(AppBridgeProvider.KEY_VALUE)
        assertNotNull(deviceId)
        assertTrue(deviceId!!.isNotBlank())

        val status = provider.call(AppBridgeProvider.METHOD_PLAYBACK_STATUS, null, null)
        assertNotNull(status)
        assertFalse(status!!.getBoolean(AppBridgeProvider.KEY_RUNNING))

        assertNotNull(provider.call(AppBridgeProvider.METHOD_PREF_FORGET_CONNECTION, null, null))
        assertNull(
            provider.call(AppBridgeProvider.METHOD_PREF_GET_STRING, Settings.USER, null)
                ?.getString(AppBridgeProvider.KEY_VALUE),
        )
    }

    @Test
    fun pinnedDownloadsStayWithTheAccountThatPinnedThem() {
        val settings = Settings.local(context)
        settings.server = "https://a.b"
        settings.connectAs("t1", "ana")
        settings.autoSyncLoved = true
        settings.forgetConnection()
        settings.connectAs("t2", "ana")
        assertTrue(settings.autoSyncLoved)
        settings.forgetConnection()
        settings.connectAs("t3", "ben")
        assertFalse(settings.autoSyncLoved)
        assertEquals("ben", settings.user)
    }

    @Test
    fun aNewOwnerGetsNeitherTheQueueNorThePlaysOfTheLastOne() {
        val server = "https://a.b"
        val settings = Settings.local(context)
        settings.server = server
        settings.connectAs("t1", "ana")
        QueueOps.saveFile(context.filesDir, SavedQueue(server, listOf(track("t1")), 0, 1.0, "off", false))
        OfflinePlays.add(context, track("t1"), 1_700_000_000)
        settings.forgetConnection()
        settings.connectAs("t2", "ana")
        assertNotNull(QueueOps.loadFile(context.filesDir, server))
        assertEquals(1, OfflinePlays.waiting(context).size)
        settings.forgetConnection()
        settings.connectAs("t3", "ben")
        assertNull(QueueOps.loadFile(context.filesDir, server))
        assertTrue(OfflinePlays.waiting(context).isEmpty())
    }

    @Test
    fun appBridgeProviderClearsSavedQueueFile() {
        val server = "https://music.example.com"
        val controller = Robolectric.buildContentProvider(AppBridgeProvider::class.java)
            .create("${context.packageName}.bridge")
        val provider = controller.get()

        val saved = SavedQueue(
            server = server,
            tracks = listOf(track("t1", title = "One", artist = "A")),
            position = 0,
            time = 12.5,
            repeat = "off",
            shuffle = false,
        )
        QueueOps.saveFile(context.filesDir, saved)
        assertNotNull(QueueOps.loadFile(context.filesDir, server))

        provider.call(AppBridgeProvider.METHOD_PLAYBACK_CLEAR_SAVED_QUEUE, null, null)
        assertNull(QueueOps.loadFile(context.filesDir, server))
    }

    @Test
    fun appAccentCoverColorRespectsExplicitAppThemeOverride() {
        AppAccent.applyFromPage(context, accent = "#1db954", fallback = "#1db954", fromCover = true)

        context.resources.configuration.uiMode =
            (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                Configuration.UI_MODE_NIGHT_NO
        AppTheme.apply(context, AppTheme.DARK)
        val darkColor = AppAccent.applyCoverColor(context, AppAccent.MONOCHROME_DARK)
        assertEquals(AppAccent.parseColor(AppAccent.MONOCHROME_DARK), darkColor)

        context.resources.configuration.uiMode =
            (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                Configuration.UI_MODE_NIGHT_YES
        AppTheme.apply(context, AppTheme.LIGHT)
        val lightColor = AppAccent.applyCoverColor(context, AppAccent.MONOCHROME_DARK)
        assertEquals(AppAccent.parseColor(AppAccent.MONOCHROME_LIGHT), lightColor)
    }

    @Test
    fun localLibraryStoreAddsAndRemovesFoldersCleanly() {
        val uri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMusic")
        val added = LocalLibraryStore.addFolder(context, uri)
        assertEquals(1, added.size)
        assertEquals(uri.toString(), LocalLibraryStore.folders(context).single().uri)

        val removed = LocalLibraryStore.removeFolder(context, uri.toString())
        assertTrue(removed.isEmpty())
        assertTrue(LocalLibraryStore.folders(context).isEmpty())
    }

    @Test
    fun aSongUnderTwoLocalFoldersIsListedOnceAndOutlivesOneOfThem() {
        val root = "content://com.android.externalstorage.documents/tree"
        val folders = listOf("$root/primary%3AMusic%2FRock", "$root/primary%3AMusic")
        folders.forEach { LocalLibraryStore.addFolder(context, Uri.parse(it)) }
        val entries = folders.map { folder ->
            LocalEntry(
                track = LocalLibrary.buildTrack("$folder/document/primary%3AMusic%2FRock%2Fa.mp3", "a.mp3", "A", "Band", null, 1_000L),
                folderUri = folder,
                folderName = "Music",
                fileName = "a.mp3",
            )
        }
        File(context.filesDir, "local_library.json").writeText(LocalLibrary.encodeEntries(entries))
        assertEquals(listOf(entries[0]), LocalLibraryStore.loadCached(context))
        assertEquals(1, LocalLibraryStore.tracksForPlayback(context).size)
        LocalLibraryStore.removeFolder(context, folders[0])
        assertEquals(listOf(entries[1]), LocalLibraryStore.loadCached(context))
    }

    @Test
    fun queueOpsStageTextRoundTripsAndDeletesOversizedDownloadsJson() {
        val largeMap = (0 until 4000).associate { "track-$it" to "done" }
        val encoded = PlaybackCodecs.encodeStringMap(largeMap)
        assertTrue(encoded.toByteArray(Charsets.UTF_8).size > QueueOps.INLINE_TRACKS_LIMIT_BYTES)

        val stagedName = QueueOps.stageText(context.filesDir, QueueOps.DOWNLOADS_HANDOFF_PREFIX, encoded)
        assertNotNull(stagedName)
        val stagedFile = File(context.filesDir, stagedName!!)
        assertTrue(stagedFile.exists())

        assertNull(QueueOps.consumeStagedText(context.filesDir, QueueOps.DOWNLOADS_HANDOFF_PREFIX, "../evil.json"))

        val consumed = QueueOps.consumeStagedText(context.filesDir, QueueOps.DOWNLOADS_HANDOFF_PREFIX, stagedName)
        assertEquals(encoded, consumed)
        assertFalse(stagedFile.exists())
        assertEquals(4000, PlaybackCodecs.decodeStringMap(consumed).size)
    }

    @Test
    fun buildObeyPageBundleKeepsSmallCommandsInlineAndStagesLargePayloadsInCache() {
        val smallJson = """{"do":"play"}"""
        val smallBundle = PlaybackBridge.buildObeyPageBundle(context.cacheDir, smallJson)
        assertEquals(smallJson, smallBundle.getString(PlaybackBridge.KEY_COMMAND_JSON))
        assertNull(smallBundle.getString(PlaybackBridge.KEY_COMMAND_FILE))

        val longTitle = "Berliner Philharmoniker, Herbert von Karajan - Symphony No. 9 in D Minor, Op. 125"
        val bigTracks = (0 until 500).joinToString(",") { i ->
            """{"trackId":"t-$i","songId":"s-$i","title":"$longTitle ($i)","artist":"Berliner Philharmoniker","album":"Complete Symphonies Box Set","cover":"/api/cover/t-$i","duration":240,"level":1.0}"""
        }
        val hugeJson = """{"do":"take","position":0,"time":0,"playing":true,"tracks":[$bigTracks]}"""
        assertTrue(hugeJson.toByteArray(Charsets.UTF_8).size > QueueOps.INLINE_TRACKS_LIMIT_BYTES)

        val hugeBundle = PlaybackBridge.buildObeyPageBundle(context.cacheDir, hugeJson)
        assertNull(hugeBundle.getString(PlaybackBridge.KEY_COMMAND_JSON))
        val stagedName = hugeBundle.getString(PlaybackBridge.KEY_COMMAND_FILE)
        assertNotNull(stagedName)
        val stagedFile = File(context.cacheDir, stagedName!!)
        assertTrue(stagedFile.exists())

        val consumed = QueueOps.consumeStagedCommand(context.cacheDir, stagedName)
        assertEquals(hugeJson, consumed)
        assertFalse(stagedFile.exists())
    }

    @Test
    fun appBridgeProviderDetectsPlaybackProcessRestartAtSameDownloadVersion() {
        ShadowApplication.setProcessName("${context.packageName}:playback")
        val controller = Robolectric.buildContentProvider(AppBridgeProvider::class.java)
            .create("${context.packageName}.bridge")
        val provider = controller.get()
        val originalToken = Downloads.instanceToken
        try {
            Downloads.instanceToken = "boot-token-1"
            val first = provider.call(AppBridgeProvider.METHOD_DOWNLOADS_STATES, null, null)!!
            assertFalse(first.getBoolean(AppBridgeProvider.KEY_UNCHANGED))
            val version = first.getLong(AppBridgeProvider.KEY_VERSION)
            assertEquals("boot-token-1", first.getString(AppBridgeProvider.KEY_INSTANCE))

            val sameProcess = provider.call(
                AppBridgeProvider.METHOD_DOWNLOADS_STATES,
                null,
                Bundle().apply {
                    putLong(AppBridgeProvider.KEY_SINCE_VERSION, version)
                    putString(AppBridgeProvider.KEY_SINCE_INSTANCE, "boot-token-1")
                },
            )!!
            assertTrue(sameProcess.getBoolean(AppBridgeProvider.KEY_UNCHANGED))
            assertEquals("boot-token-1", sameProcess.getString(AppBridgeProvider.KEY_INSTANCE))

            // Simulate a :playback process restart that lands on the exact same version number.
            Downloads.instanceToken = "boot-token-2"
            val afterRestart = provider.call(
                AppBridgeProvider.METHOD_DOWNLOADS_STATES,
                null,
                Bundle().apply {
                    putLong(AppBridgeProvider.KEY_SINCE_VERSION, version)
                    putString(AppBridgeProvider.KEY_SINCE_INSTANCE, "boot-token-1")
                },
            )!!
            assertFalse(afterRestart.getBoolean(AppBridgeProvider.KEY_UNCHANGED))
            assertEquals("boot-token-2", afterRestart.getString(AppBridgeProvider.KEY_INSTANCE))
            assertEquals(version, afterRestart.getLong(AppBridgeProvider.KEY_VERSION))

            val summaryAfterRestart = provider.call(
                AppBridgeProvider.METHOD_DOWNLOADS_SUMMARY,
                null,
                Bundle().apply {
                    putLong(AppBridgeProvider.KEY_SINCE_VERSION, version)
                    putString(AppBridgeProvider.KEY_SINCE_INSTANCE, "boot-token-1")
                },
            )!!
            assertFalse(summaryAfterRestart.getBoolean(AppBridgeProvider.KEY_UNCHANGED))
            assertNotEquals("boot-token-1", summaryAfterRestart.getString(AppBridgeProvider.KEY_INSTANCE))
        } finally {
            Downloads.instanceToken = originalToken
            ShadowApplication.setProcessName(null)
        }
    }
}
