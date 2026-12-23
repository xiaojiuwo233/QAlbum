package com.xjw.qalbum.ui.video

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.ParcelFileDescriptor
import android.view.Surface
import android.view.TextureView
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import coil3.compose.AsyncImage
import com.xjw.qalbum.data.db.entity.VideoEntity
import com.xjw.qalbum.service.demo.DemoNames
import com.xjw.qalbum.service.video.VideoLibrary
import com.xjw.qalbum.ui.common.LocalDemoMode
import com.xjw.qalbum.ui.common.formatBytes
import com.xjw.qalbum.ui.common.formatDateTime
import com.xjw.qalbum.ui.components.ConfirmDialog
import com.xjw.qalbum.ui.components.PreviewAction
import com.xjw.qalbum.ui.components.PreviewSnapshot
import com.xjw.qalbum.ui.components.SaveToAlbumSheet
import com.xjw.qalbum.ui.components.ViewerActionBar
import com.xjw.qalbum.ui.components.ViewerChromeColor
import com.xjw.qalbum.ui.components.ViewerIconButton
import com.xjw.qalbum.ui.components.ViewerTopBar
import com.xjw.qalbum.ui.components.rememberPreviewPager
import kotlinx.coroutines.delay

/** 全屏播放视频：左右切换，当前页自动播放，单击切换浮层，双击暂停 */
@Composable
internal fun VideoPlayerPager(
    snapshot: PreviewSnapshot,
    onClose: () -> Unit,
    open: suspend (VideoEntity) -> ParcelFileDescriptor?,
    posterOf: (VideoEntity) -> Any,
    exportSubdirs: List<String>,
    onCreateSubdir: (String) -> Unit,
    onSave: (VideoEntity, String?) -> Unit,
    onDelete: (VideoEntity) -> Unit,
) {
    if (snapshot.ids.isEmpty()) {
        LaunchedEffect(Unit) { onClose() }
        return
    }
    val pagerState = rememberPreviewPager(snapshot)
    var chromeVisible by remember { mutableStateOf(true) }
    var detailsVisible by remember { mutableStateOf(false) }
    var showSaveSheet by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<VideoEntity?>(null) }
    val fade = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        BackHandler(enabled = detailsVisible) { detailsVisible = false }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            HorizontalPager(
                state = pagerState,
                key = { snapshot.ids[it] },
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                val video = snapshot[page]?.tag as? VideoEntity ?: return@HorizontalPager
                VideoPage(
                    video = video,
                    // 停稳后才开始播放
                    active = page == pagerState.settledPage,
                    chromeVisible = chromeVisible,
                    poster = posterOf(video),
                    open = open,
                    onTap = {
                        chromeVisible = !chromeVisible
                        if (!chromeVisible) detailsVisible = false
                    },
                )
            }

            val page = pagerState.currentPage.coerceIn(0, snapshot.ids.lastIndex)
            val current = snapshot[page]?.tag as? VideoEntity ?: return@Box

            AnimatedVisibility(
                visible = chromeVisible,
                enter = fadeIn(fade),
                exit = fadeOut(fade),
                modifier = Modifier.align(Alignment.TopCenter),
            ) {
                val info = listOfNotNull("${page + 1}/${snapshot.ids.size}", formatBytes(current.size), formatDuration(current.durationMs)).joinToString(" · ")
                ViewerTopBar(time = current.mtime, info = info, onBack = onClose) {
                    ViewerIconButton(Icons.Outlined.Info, "详情") { detailsVisible = !detailsVisible }
                }
            }

            AnimatedVisibility(
                visible = chromeVisible && !detailsVisible,
                enter = slideInVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) { it / 2 } + fadeIn(fade),
                exit = slideOutVertically(MaterialTheme.motionScheme.fastSpatialSpec()) { it / 2 } + fadeOut(fade),
                modifier = Modifier.align(Alignment.BottomCenter),
            ) {
                ViewerActionBar {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        PreviewAction(icon = Icons.Outlined.Download, label = "保存") { showSaveSheet = true }
                        PreviewAction(icon = Icons.Outlined.DeleteForever, label = "删除") { pendingDelete = current }
                    }
                }
            }

            if (detailsVisible) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { detailsVisible = false },
                )
            }
            AnimatedVisibility(
                visible = detailsVisible,
                enter = slideInVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) { it } + fadeIn(fade),
                exit = slideOutVertically(MaterialTheme.motionScheme.fastSpatialSpec()) { it } + fadeOut(fade),
                modifier = Modifier.align(Alignment.BottomCenter),
            ) {
                VideoDetailsCard(current)
            }

            if (showSaveSheet) {
                SaveToAlbumSheet(
                    imageCount = 1,
                    subdirs = exportSubdirs,
                    onCreateSubdir = onCreateSubdir,
                    onDismiss = { showSaveSheet = false },
                    onConfirm = { subdir, _ ->
                        showSaveSheet = false
                        onSave(current, subdir)
                    },
                    allowTrash = false,
                    folder = VideoLibrary.ALBUM_DIR,
                )
            }
            pendingDelete?.let { target ->
                ConfirmDialog(
                    icon = Icons.Outlined.DeleteForever,
                    title = "删除这个视频？",
                    text = "${formatBytes(target.size)}，删除后无法恢复。",
                    confirmLabel = "删除",
                    destructive = true,
                    onDismiss = { pendingDelete = null },
                    onConfirm = {
                        pendingDelete = null
                        onDelete(target)
                    },
                )
            }
        }
    }
}

/** 当前页创建播放器，其余页只显示封面 */
@Composable
private fun VideoPage(
    video: VideoEntity,
    active: Boolean,
    chromeVisible: Boolean,
    poster: Any,
    open: suspend (VideoEntity) -> ParcelFileDescriptor?,
    onTap: () -> Unit,
) {
    val context = LocalContext.current
    val state = remember(video.id) { PlayerState(context, video) }
    val demo = LocalDemoMode.current
    if (active && !demo) {
        DisposableEffect(state) {
            state.create()
            onDispose { state.release() }
        }
        LaunchedEffect(state) { state.load { open(video) } }
        LaunchedEffect(state, state.playing) {
            while (state.playing) {
                state.syncPosition()
                delay(200)
            }
        }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        DisposableEffect(lifecycle, state) {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_PAUSE -> state.pause()
                    // 切回应用时画面可能已丢失，暂停时重画一帧
                    Lifecycle.Event.ON_RESUME -> state.redraw()
                    else -> Unit
                }
            }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }
        val view = LocalView.current
        DisposableEffect(view, state.playing) {
            view.keepScreenOn = state.playing
            onDispose { view.keepScreenOn = false }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(state) {
                detectTapGestures(onTap = { onTap() }, onDoubleTap = { state.toggle() })
            },
        contentAlignment = Alignment.Center,
    ) {
        val aspect = state.aspect
        Box(if (aspect > 0f) Modifier.aspectRatio(aspect) else Modifier.fillMaxSize()) {
            if (active && !demo) {
                AndroidView(
                    factory = { ctx -> TextureView(ctx).apply { surfaceTextureListener = state.surfaceListener } },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            // 第一帧出来前显示封面
            if (!active || !state.rendering) {
                AsyncImage(model = poster, contentDescription = video.filename, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            }
        }

        val error = if (demo) "演示模式不播放视频" else state.error
        when {
            error != null -> Surface(color = ViewerChromeColor, contentColor = Color.White, shape = MaterialTheme.shapes.large) {
                Text(error, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
            }
            active && !state.prepared -> LoadingIndicator(modifier = Modifier.size(56.dp))
            else -> AnimatedVisibility(visible = chromeVisible && active, enter = fadeIn(), exit = fadeOut()) {
                FilledIconButton(
                    onClick = state::toggle,
                    shapes = IconButtonDefaults.shapes(),
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = ViewerChromeColor, contentColor = Color.White),
                    modifier = Modifier.size(64.dp),
                ) {
                    Icon(
                        when {
                            state.playing -> Icons.Filled.Pause
                            state.completed -> Icons.Filled.Replay
                            else -> Icons.Filled.PlayArrow
                        },
                        contentDescription = if (state.playing) "暂停" else "播放",
                        modifier = Modifier.size(36.dp),
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = chromeVisible && active && state.prepared,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            ProgressBar(state)
        }
    }
}

/** 进度条 */
@Composable
private fun ProgressBar(state: PlayerState) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    val duration = state.duration.coerceAtLeast(1L)
    val fraction = dragging ?: (state.position.toFloat() / duration).coerceIn(0f, 1f)
    val slider = remember { SliderState() }
    slider.value = fraction
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 16.dp, end = 16.dp, bottom = 92.dp)
            .widthIn(max = 640.dp),
    ) {
        Text(formatClock((fraction * duration).toLong()), style = MaterialTheme.typography.labelMedium, color = Color.White)
        Spacer(Modifier.width(10.dp))
        Slider(
            state = slider,
            onValueChange = { dragging = it },
            onValueChangeFinished = {
                dragging?.let { state.seekTo((it * duration).toLong()) }
                dragging = null
            },
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = Color.White,
                inactiveTrackColor = Color.White.copy(alpha = 0.3f),
            ),
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(10.dp))
        Text(formatClock(state.duration), style = MaterialTheme.typography.labelMedium, color = Color.White)
    }
}

@Composable
private fun VideoDetailsCard(video: VideoEntity) {
    val context = LocalContext.current
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.extraLarge,
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(12.dp)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { },
    ) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val demo = LocalDemoMode.current
            val path = if (demo) DemoNames.videoPath(video) else video.path
            Text(if (demo) DemoNames.videoFilename(video) else video.filename, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            DetailRow("来源", if (video.source == VideoEntity.SOURCE_CHAT) "聊天视频" else "收到的文件")
            DetailRow("大小", formatBytes(video.size))
            formatDuration(video.durationMs)?.let { DetailRow("时长", it) }
            if (video.width > 0 && video.height > 0) DetailRow("尺寸", "${video.width} × ${video.height}")
            DetailRow("修改时间", formatDateTime(video.mtime))
            Row(verticalAlignment = Alignment.Top) {
                Text(
                    path,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f).padding(top = 10.dp),
                )
                IconButton(onClick = { copyPath(context, path) }, shapes = IconButtonDefaults.shapes()) {
                    Icon(Icons.Outlined.ContentCopy, contentDescription = "复制路径")
                }
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.3f),
        )
        Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(0.7f))
    }
}

/** 复制路径。部分系统复制后不提示，所以总是提示 */
internal fun copyPath(context: Context, path: String) {
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("路径", path))
    Toast.makeText(context, "已复制路径", Toast.LENGTH_SHORT).show()
}

private fun formatClock(ms: Long): String = formatDuration(ms.coerceAtLeast(0)) ?: "0:00"

/** 一个视频的播放状态。MediaPlayer 在主线程创建，数据源是只读描述符；播放时申请音频焦点，被抢走时暂停 */
@Stable
private class PlayerState(private val context: Context, video: VideoEntity) {
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var focus: AudioFocusRequest? = null
    private val audio = context.getSystemService(AudioManager::class.java)

    /** 准备好就播放，期间切到后台则不播放 */
    private var autoplay = true

    var prepared by mutableStateOf(false)
        private set
    var playing by mutableStateOf(false)
        private set
    var completed by mutableStateOf(false)
        private set
    var rendering by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var position by mutableLongStateOf(0L)
        private set
    var duration by mutableLongStateOf(video.durationMs.coerceAtLeast(0L))
        private set
    var aspect by mutableFloatStateOf(if (video.width > 0 && video.height > 0) video.width.toFloat() / video.height else 0f)
        private set

    val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
            surface = Surface(texture).also { player?.setSurface(it) }
        }

        override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit

        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
            runCatching { player?.setSurface(null) }
            surface?.release()
            surface = null
            rendering = false
            return true
        }

        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
    }

    fun create() {
        val mp = MediaPlayer()
        mp.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
        mp.setOnPreparedListener {
            prepared = true
            duration = it.duration.toLong().coerceAtLeast(0L)
            if (autoplay) start()
        }
        mp.setOnVideoSizeChangedListener { _, width, height -> if (width > 0 && height > 0) aspect = width.toFloat() / height }
        mp.setOnInfoListener { _, what, _ ->
            if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) rendering = true
            false
        }
        mp.setOnCompletionListener {
            playing = false
            completed = true
            position = duration
            abandonFocus()
        }
        mp.setOnErrorListener { _, what, extra ->
            error = "无法播放此视频，错误码 $what/$extra"
            playing = false
            true
        }
        surface?.let(mp::setSurface)
        player = mp
    }

    suspend fun load(open: suspend () -> ParcelFileDescriptor?) {
        val pfd = open()
        val mp = player
        if (pfd == null || mp == null) {
            pfd?.close()
            if (mp != null) error = "无法打开视频：文件访问未就绪或文件不存在"
            return
        }
        try {
            pfd.use { mp.setDataSource(it.fileDescriptor) }
            mp.prepareAsync()
        } catch (e: Exception) {
            error = "无法播放此视频"
        }
    }

    fun toggle() {
        if (!prepared) return
        if (playing) {
            pause()
        } else {
            if (completed) seekTo(0)
            start()
        }
    }

    private fun start() {
        val mp = player ?: return
        requestFocus()
        mp.start()
        playing = true
        completed = false
    }

    fun pause() {
        autoplay = false
        val mp = player ?: return
        if (prepared && playing) mp.pause()
        playing = false
    }

    fun seekTo(ms: Long) {
        val mp = player ?: return
        if (!prepared) return
        mp.seekTo(ms, MediaPlayer.SEEK_CLOSEST)
        position = ms
        completed = false
    }

    fun redraw() {
        val mp = player ?: return
        if (prepared && !playing) mp.seekTo(position, MediaPlayer.SEEK_CLOSEST)
    }

    fun syncPosition() {
        val mp = player ?: return
        if (prepared) position = mp.currentPosition.toLong()
    }

    fun release() {
        abandonFocus()
        player?.release()
        player = null
        prepared = false
        playing = false
        rendering = false
    }

    private fun requestFocus() {
        val manager = audio ?: return
        val request = focus ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            .setOnAudioFocusChangeListener { change -> if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) pause() }
            .build()
            .also { focus = it }
        manager.requestAudioFocus(request)
    }

    private fun abandonFocus() {
        focus?.let { audio?.abandonAudioFocusRequest(it) }
    }
}
