package io.github.novakr12.soundscape

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DownloadedFirstTest {
    private lateinit var cache: SimpleCache
    private val saved = ByteArray(1000) { 1 }
    private val streamed = ByteArray(1000) { 2 }

    @Before
    fun open() {
        val context = RuntimeEnvironment.getApplication()
        cache = SimpleCache(File(context.cacheDir, "test-downloads"), NoOpCacheEvictor(), StandaloneDatabaseProvider(context))
    }

    @After
    fun close() = cache.release()

    private fun spec(position: Long = 0, length: Long = -1) = DataSpec.Builder()
        .setUri(Uri.parse("https://music.example.com/api/full-song/1"))
        .setKey("song")
        .setPosition(position)
        .setLength(length)
        .build()

    private fun download(spec: DataSpec) {
        val source = CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory { ByteArrayDataSource(saved) }
        CacheWriter(source.createDataSource(), spec, null, null).cache()
    }

    private fun read(source: DataSource, position: Long): Set<Byte> {
        source.open(spec(position))
        return try {
            DataSourceUtil.readToEnd(source).toSet()
        } finally {
            source.close()
        }
    }

    private fun player() = Downloads.downloadedFirst(cache) { ByteArrayDataSource(streamed) }.createDataSource()

    @Test
    fun playsAFinishedDownload() {
        download(spec())
        assertEquals(setOf<Byte>(1), read(player(), 0))
        assertEquals(setOf<Byte>(1), read(player(), 500))
    }

    @Test
    fun neverMixesAStreamWithADownload() {
        download(spec(length = 400))
        val playing = player()
        assertEquals(setOf<Byte>(2), read(playing, 0))
        download(spec())
        assertEquals(setOf<Byte>(2), read(playing, 500))
        assertEquals(setOf<Byte>(1), read(player(), 500))
    }

    @Test
    fun tellsWhatIsTranscodedOnlyWhileStreaming() {
        val label = "FLAC 1024 to Opus 160 kbps"
        val heard = mutableListOf<Pair<String, String?>>()
        fun play() {
            val streaming = Downloads.downloadedFirst(cache) {
                object : DataSource by ByteArrayDataSource(streamed) {
                    override fun getResponseHeaders() = mapOf("X-Soundscape-Transcoding" to listOf(label))
                }
            }
            read(Downloads.Transcoded(streaming.createDataSource()) { id, text -> heard += id to text }, 0)
        }
        play()
        download(spec())
        play()
        assertEquals(listOf("song" to label, "song" to null), heard)
    }
}
