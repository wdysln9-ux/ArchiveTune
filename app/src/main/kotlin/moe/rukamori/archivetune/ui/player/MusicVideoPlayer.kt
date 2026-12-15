/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */
package moe.rukamori.archivetune.ui.player

import android.content.Context
import android.content.ContextWrapper
import android.app.Activity
import android.content.pm.ActivityInfo
import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request as ExtractorRequest
import org.schabi.newpipe.extractor.downloader.Response as ExtractorResponse
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap

private object MusicVideoStreamResolver {
    data class Stream(val url: String, val heights: List<Int>, val aspectRatio: Float)
    private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"
    private val http = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val viewCountCache = ConcurrentHashMap<String, Long>()

    suspend fun getViewCount(videoId: String): Long? = withContext(Dispatchers.IO) {
        viewCountCache[videoId]?.let { return@withContext it }
        initialize()
        val count = StreamInfo.getInfo("https://www.youtube.com/watch?v=$videoId").viewCount
        if (count >= 0L) viewCountCache[videoId] = count
        count.takeIf { it >= 0L }
    }

    private val downloader = object : Downloader() {
        override fun execute(request: ExtractorRequest): ExtractorResponse {
            val builder = okhttp3.Request.Builder()
                .url(request.url())
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://www.youtube.com/")
            request.headers().orEmpty().forEach { (name, values) ->
                builder.removeHeader(name)
                values.forEach { value -> builder.addHeader(name, value) }
            }
            val body = request.dataToSend()?.toRequestBody("application/octet-stream".toMediaType())
            builder.method(request.httpMethod().uppercase(), body)
            http.newCall(builder.build()).execute().use { response ->
                return ExtractorResponse(
                    response.code,
                    response.message,
                    response.headers.toMultimap(),
                    response.body?.string().orEmpty(),
                    response.request.url.toString(),
                )
            }
        }
    }

    @Volatile private var initialized = false
    private fun initialize() {
        if (initialized) return
        synchronized(this) {
            if (!initialized) {
                NewPipe.init(downloader)
                initialized = true
            }
        }
    }

    suspend fun resolve(videoId: String, preferredHeight: Int): Stream = withContext(Dispatchers.IO) {
        initialize()
        val info = StreamInfo.getInfo("https://www.youtube.com/watch?v=$videoId")
        // YouTube increasingly serves video-only streams. Audio is already handled
        // by ArchiveTune's main player, so these streams are fully usable here.
        // NewPipe separates progressive (audio + video) and adaptive
        // video-only formats. The music player already supplies audio, so
        // resolve from BOTH collections and prefer video-only formats.
        val streams = (info.videoOnlyStreams + info.videoStreams)
            .filter { it.isUrl && it.content.isNotBlank() && it.height > 0 }
            .distinctBy { it.content }
            .sortedWith(compareBy<org.schabi.newpipe.extractor.stream.VideoStream> { if (it in info.videoOnlyStreams) 0 else 1 }.thenBy { it.height })
        if (streams.isEmpty()) throw IOException("YouTube tidak menyediakan stream video untuk video musik ini.")
        val heights = streams.map { it.height }.distinct()
        val selected = streams.filter { it.height <= preferredHeight }.maxByOrNull { it.height }
            ?: streams.minByOrNull { it.height }
            ?: throw IOException("Resolusi video tidak tersedia.")
        val aspectRatio = if (selected.width > 0 && selected.height > 0) {
            selected.width.toFloat() / selected.height.toFloat()
        } else {
            16f / 9f
        }
        Stream(selected.content, heights, aspectRatio)
    }
}

private object MusicVideoPlayerSession {
    @Volatile private var sharedPlayer: ExoPlayer? = null
    var loadedVideoId: String? = null
    var loadedHeight: Int? = null
    var loadedStream: MusicVideoStreamResolver.Stream? = null

    fun obtain(create: () -> ExoPlayer): ExoPlayer =
        sharedPlayer ?: synchronized(this) {
            sharedPlayer ?: create().also { sharedPlayer = it }
        }

    fun markLoaded(videoId: String, height: Int, stream: MusicVideoStreamResolver.Stream) {
        loadedVideoId = videoId
        loadedHeight = height
        loadedStream = stream
    }
}

internal suspend fun fetchMusicVideoViewCount(videoId: String): Long? =
    runCatching { MusicVideoStreamResolver.getViewCount(videoId) }.getOrNull()

@Composable
internal fun MusicVideoArtwork(
    videoId: String,
    isPlaying: Boolean,
    audioPlayer: Player,
    positionMs: Long,
    modifier: Modifier = Modifier,
    clipShape: Shape = RectangleShape,
    onAspectRatioChanged: (Float) -> Unit = {},
    poster: (@Composable () -> Unit)? = null,
    fallback: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val latestIsPlaying by rememberUpdatedState(isPlaying)
    val preferences = remember(context) {
        context.getSharedPreferences("music_video_player", Context.MODE_PRIVATE)
    }
    var selectedHeight by remember {
        mutableStateOf(preferences.getInt("preferred_height", 480))
    }
    var stream by remember(videoId, selectedHeight) {
        mutableStateOf<MusicVideoStreamResolver.Stream?>(null)
    }
    var error by remember(videoId, selectedHeight) { mutableStateOf(false) }
    var loading by remember(videoId, selectedHeight) { mutableStateOf(true) }
    var controlsVisible by remember(videoId) { mutableStateOf(false) }
    // Keep the video/poster choice globally across player styles, tracks, and app restarts.
    var showPoster by remember(context, preferences) {
        mutableStateOf(preferences.getBoolean("show_poster", false))
    }
    var qualityMenuExpanded by remember { mutableStateOf(false) }
    var fullscreen by androidx.compose.runtime.saveable.rememberSaveable(videoId) { mutableStateOf(false) }
    var resolvedHeights by remember(videoId) { mutableStateOf(listOf(360, 480, 720, 1080)) }
    var videoAspectRatio by remember(videoId) { mutableStateOf(16f / 9f) }
    var resumeAudioAfterVideoBuffer by remember(videoId) { mutableStateOf(false) }

    val videoPlayer = remember {
        MusicVideoPlayerSession.obtain {
            val appContext = context.applicationContext
            val httpFactory = DefaultHttpDataSource.Factory()
                .setUserAgent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36")
                .setDefaultRequestProperties(mapOf("Referer" to "https://www.youtube.com/"))
            val dataSourceFactory = DefaultDataSource.Factory(appContext, httpFactory)
            ExoPlayer.Builder(appContext)
                .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
                .build()
                .apply {
                    volume = 0f
                    repeatMode = Player.REPEAT_MODE_ONE
                }
        }
    }

    LaunchedEffect(videoId, selectedHeight) {
        loading = true
        error = false
        // Keep audio and video from drifting while a new URL or quality is prepared.
        val shouldResumeAudio = isPlaying
        if (shouldResumeAudio) audioPlayer.pause()
        videoPlayer.playWhenReady = false
        try {
            val cached = MusicVideoPlayerSession.loadedStream
                ?.takeIf {
                    MusicVideoPlayerSession.loadedVideoId == videoId &&
                        MusicVideoPlayerSession.loadedHeight == selectedHeight &&
                        videoPlayer.mediaItemCount > 0 &&
                        videoPlayer.playbackState != Player.STATE_IDLE &&
                        videoPlayer.playbackState != Player.STATE_ENDED &&
                        videoPlayer.playerError == null
                }
            val resolved = cached ?: MusicVideoStreamResolver.resolve(videoId, selectedHeight)
            stream = resolved
            resolvedHeights = resolved.heights
            videoAspectRatio = resolved.aspectRatio
            onAspectRatioChanged(resolved.aspectRatio)
            if (cached == null) {
                videoPlayer.pause()
                videoPlayer.clearMediaItems()
                videoPlayer.setMediaItem(MediaItem.fromUri(resolved.url))
                videoPlayer.prepare()
                MusicVideoPlayerSession.markLoaded(videoId, selectedHeight, resolved)
            }
            if (kotlin.math.abs(videoPlayer.currentPosition - positionMs) > 900L) {
                videoPlayer.seekTo(positionMs.coerceAtLeast(0L))
            }
            val ready = withTimeoutOrNull(25_000L) {
                while (videoPlayer.playbackState != Player.STATE_READY && videoPlayer.playerError == null) {
                    delay(100L)
                }
                videoPlayer.playbackState == Player.STATE_READY
            } ?: false
            if (!ready) throw IOException("Video tidak mencapai status siap diputar.")
            videoPlayer.playWhenReady = latestIsPlaying
            if (shouldResumeAudio && latestIsPlaying) audioPlayer.play()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            error = true
        } finally {
            loading = false
        }
    }

    DisposableEffect(videoPlayer, audioPlayer, isPlaying) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_BUFFERING) {
                    if (audioPlayer.isPlaying || audioPlayer.playWhenReady) {
                        resumeAudioAfterVideoBuffer = true
                        audioPlayer.pause()
                    }
                } else if (playbackState == Player.STATE_READY && resumeAudioAfterVideoBuffer) {
                    // Buffering paused the audio player itself, so the external isPlaying
                    // state may already be false here. Resume based on the saved pre-buffer
                    // playback state instead of checking that now-paused state.
                    resumeAudioAfterVideoBuffer = false
                    audioPlayer.play()
                }
            }
        }
        videoPlayer.addListener(listener)
        onDispose { videoPlayer.removeListener(listener) }
    }

    LaunchedEffect(isPlaying, showPoster, stream) {
        videoPlayer.playWhenReady = isPlaying && stream != null && !showPoster
    }

    LaunchedEffect(stream, isPlaying) {
        while (stream != null && isPlaying) {
            delay(1_000L)
            if (videoPlayer.playbackState == Player.STATE_READY && audioPlayer.isPlaying) {
                val drift = audioPlayer.currentPosition - videoPlayer.currentPosition
                // Small timing differences are normal. Avoid repeatedly seeking during playback.
                if (kotlin.math.abs(drift) > 1_800L) {
                    videoPlayer.seekTo(audioPlayer.currentPosition.coerceAtLeast(0L))
                }
            }
        }
    }

    var lastObservedAudioPosition by remember(videoId) { mutableStateOf(positionMs) }
    LaunchedEffect(positionMs, stream) {
        val audioJump = kotlin.math.abs(positionMs - lastObservedAudioPosition)
        lastObservedAudioPosition = positionMs
        // Only treat a large discontinuity as a user seek; ordinary progress ticks must not seek video.
        if (stream != null && audioJump > 1_800L &&
            kotlin.math.abs(videoPlayer.currentPosition - positionMs) > 1_200L &&
            videoPlayer.playbackState == Player.STATE_READY
        ) {
            videoPlayer.seekTo(positionMs.coerceAtLeast(0L))
        }
    }

    LaunchedEffect(fullscreen) {
        val activity = context.findActivity()
        if (fullscreen) {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        } else {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    // Do not reset orientation from a context-keyed effect: configuration changes during
    // rotation can dispose it and immediately force the activity back to portrait.
    DisposableEffect(videoId) {
        onDispose {
            context.findActivity()?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    @Composable
    fun VideoSurface(isFullscreen: Boolean) {
        Box(
            modifier = Modifier.fillMaxSize().background(Color.Black),
        ) {
            if (showPoster) {
                Box(Modifier.fillMaxSize()) {
                    if (poster != null) poster() else fallback()
                }
            } else {
            AndroidView(
                    factory = { viewContext ->
                        PlayerView(viewContext).apply {
                            player = videoPlayer
                            useController = false
                            setOnClickListener { controlsVisible = !controlsVisible }
                            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                        }
                    },
                    update = {
                        it.player = videoPlayer
                        it.setOnClickListener { controlsVisible = !controlsVisible }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (!showPoster && loading) {
                // Keep the video thumbnail visible while the stream is being resolved and prepared.
                AsyncImage(
                    model = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                Text("Memuat video…", color = Color.White, modifier = Modifier.align(Alignment.Center))
            } else if (!showPoster && error) {
                Surface(
                    color = Color(0xCC171717),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.align(Alignment.Center).padding(16.dp),
                ) {
                    Text("Video tidak dapat dimuat", color = Color.White, modifier = Modifier.padding(12.dp))
                }
            }
            // One-tap switch is always available, including in fullscreen.
            Box(
                modifier = Modifier.align(Alignment.TopEnd).padding(10.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0xCC171717))
                    .clickable {
                        showPoster = !showPoster
                        preferences.edit().putBoolean("show_poster", showPoster).apply()
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(if (showPoster) "Video" else "Poster", color = Color.White)
            }
            if (controlsVisible && !loading && !error && !showPoster) {
                Row(
                    modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box {
                        IconButton(onClick = { qualityMenuExpanded = true }) {
                            Icon(Icons.Default.Settings, contentDescription = "Kualitas video", tint = Color.White)
                        }
                        DropdownMenu(expanded = qualityMenuExpanded, onDismissRequest = { qualityMenuExpanded = false }) {
                            DropdownMenuItem(
                                text = { Text("Remember (" + selectedHeight + "p)") },
                                onClick = { qualityMenuExpanded = false },
                            )
                            resolvedHeights.distinct().sorted().forEach { height ->
                                DropdownMenuItem(
                                    text = { Text(height.toString() + "p") },
                                    onClick = {
                                        selectedHeight = height
                                        preferences.edit().putInt("preferred_height", height).apply()
                                        qualityMenuExpanded = false
                                    },
                                )
                            }
                        }
                    }
                    IconButton(onClick = { fullscreen = !fullscreen }) {
                        Icon(
                            if (isFullscreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                            contentDescription = if (isFullscreen) "Keluar layar penuh" else "Layar penuh",
                            tint = Color.White,
                        )
                    }
                }
            }
        }
    }

    Box(modifier = modifier.background(Color.Black)) {
        if (error && !loading) {
            fallback()
        } else if (!fullscreen) {
            VideoSurface(isFullscreen = false)
        }
    }

    if (fullscreen) {
        Dialog(
            onDismissRequest = { fullscreen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            val dialogView = LocalView.current
            val dialogWindow = (dialogView.parent as? DialogWindowProvider)?.window
            DisposableEffect(dialogWindow) {
                val controller = dialogWindow?.let {
                    WindowCompat.getInsetsController(it, it.decorView)
                }
                controller?.systemBarsBehavior =
                    androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller?.hide(WindowInsetsCompat.Type.systemBars())
                onDispose {
                    controller?.show(WindowInsetsCompat.Type.systemBars())
                }
            }
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                VideoSurface(isFullscreen = true)
            }
        }
    }
}


private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
