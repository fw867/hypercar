package io.github.hypercar.carui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.hypot
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay

/**
 * 假锁屏（2026-12-04）。
 *
 * 用途：投屏期间把手机「看起来锁上」，避免误触；**不是系统锁屏**，也不阻止电源键真熄屏。
 *
 * 交互（按需求实现）：
 *  - 从点击/悬浮球位置**泛开一圈涟漪**铺满全屏 → 显示锁屏界面；
 *  - 界面含专辑图（如有）、音乐控制、音量条、时间；
 *  - 全屏范围**上滑解锁**；
 *  - 10 秒不操作 → 窗口亮度归 0（黑屏），单击任意位置重新点亮并再次泛开涟漪。
 */
class FakeLockActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 全屏沉浸：隐藏状态栏/导航栏，假锁屏期间不能下拉、不留系统 UI。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContent {
            FakeLockScreen(onUnlock = { finish() }, onSetBrightness = { value -> setWindowBrightness(value) })
        }
    }

    /**
     * 置后台即退出（2026-12-05 用户确认这是预期行为）：
     * 用户点通知跳到别的 App、或从多任务离开，本页自动结束，不占着前台。
     * 退出前先把临时限制还原，避免"限制没撤销"。
     */
    override fun onStop() {
        FakeLockRestrictions.restore(applicationContext)
        if (!isChangingConfigurations && !isFinishing) finish()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
    }

    override fun onDestroy() {
        // 兜底：任何退出路径都要还原限制（解锁 / 置后台 / 系统回收）
        FakeLockRestrictions.restore(applicationContext)
        super.onDestroy()
    }

    /** 只改本窗口亮度，不动系统设置（避免影响其它场景/需要权限）。 */
    private fun setWindowBrightness(value: Float) {
        val attrs = window.attributes
        attrs.screenBrightness = value.coerceIn(-1f, 1f)
        window.attributes = attrs
    }

    companion object {
        fun intent(context: Context): Intent =
            Intent(context, FakeLockActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}

private enum class LockPhase { RIPPLE, LOCK, DIM }

/** 松手未达阈值时的回弹动画（解锁判定与取消共用同一组参数）。 */
private fun springBack() = androidx.compose.animation.core.spring<Float>(
    stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow,
    dampingRatio = androidx.compose.animation.core.Spring.DampingRatioMediumBouncy,
)

@Composable
private fun FakeLockScreen(onUnlock: () -> Unit, onSetBrightness: (Float) -> Unit) {
    val context = LocalContext.current
    // 直接读系统 MediaSession（不依赖投屏会话）。
    // **黑屏相位不轮询、不重组**：假锁屏期间尽量减少本机活动（2026-12-05）。
    var music by remember { mutableStateOf(LockMusic()) }
    var phase by remember { mutableStateOf(LockPhase.DIM) }
    var rippleFrom by remember { mutableStateOf(Offset.Zero) }
    val ripple = remember { Animatable(0f) }
    var rippleDone by remember { mutableStateOf(false) }
    val configuration = LocalConfiguration.current
    val screenW = configuration.screenWidthDp.dp
    val screenH = configuration.screenHeightDp.dp

    LaunchedEffect(phase) {
        if (phase == LockPhase.DIM) return@LaunchedEffect
        while (true) {
            music = LockMusicReader.read(context)
            kotlinx.coroutines.delay(2_000)   // 亮屏时 2s 一次，足够跟手
        }
    }

    // 涟漪：只做**背景层的渐变圆环**，不遮挡内容；内容在点击后立即可见。
    fun startRipple(from: Offset) {
        rippleFrom = from
        rippleDone = false
        // 唤醒时取消自设亮度（跟随系统），不再强制最大亮度。
        onSetBrightness(-1f)
        phase = LockPhase.LOCK
    }

    LaunchedEffect(rippleFrom, phase) {
        if (phase != LockPhase.LOCK) return@LaunchedEffect
        ripple.snapTo(0f)
        val maxRadius = hypot(rippleFrom.x.toDouble(), rippleFrom.y.toDouble()).toFloat() +
            hypot(screenW.value.toDouble(), screenH.value.toDouble()).toFloat()
        ripple.animateTo(maxRadius, tween(durationMillis = 900, easing = LinearEasing))
        rippleDone = true
    }

    // 进入即黑屏（默认先熄屏）
    // 黑屏相位：把物理屏刷新率降到 60Hz（只影响物理屏，不影响虚显）
    LaunchedEffect(Unit) { onSetBrightness(0f); FakeLockRestrictions.applyLowRefresh(context) }
    // 一旦点亮就还原，避免"进过别的应用后限制还在"
    LaunchedEffect(phase) { if (phase != LockPhase.DIM) FakeLockRestrictions.restore(context) }

    // 10 秒无操作 → 黑屏
    LaunchedEffect(phase) {
        if (phase != LockPhase.LOCK) return@LaunchedEffect
        delay(10_000)
        if (phase == LockPhase.LOCK) {
            phase = LockPhase.DIM
            onSetBrightness(0f)
        }
    }

    BackHandler { /* 假锁屏不用返回键退出，必须上滑解锁 */ }

    Box(
        Modifier
            .fillMaxSize()
            .background(if (phase == LockPhase.DIM) Color.Black else Color(0xFF0B0F17))
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    if (phase == LockPhase.DIM) startRipple(offset)
                }
            },
    ) {
        // ① 背景层：渐变圆环扩散（stroke，不填充），从点击处扩到全屏
        androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
            if (!rippleDone && ripple.value > 1f) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colorStops = arrayOf(
                            0.72f to Color.Transparent,
                            0.86f to Color(0xFF22D3EE).copy(alpha = .95f),
                            0.97f to Color(0xFF7B51EB).copy(alpha = .85f),
                            1f to Color.Transparent,
                        ),
                        center = rippleFrom,
                        radius = ripple.value,
                    ),
                    radius = ripple.value,
                    center = rippleFrom,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = (size.minDimension * 0.075f).coerceAtLeast(28f)),
                )
            }
        }
        // ② 内容层：点击后立即显示（不再等涟漪跑完）；黑屏时整体隐藏
        // ② 内容层：上滑时跟手放大（1.0 → 1.2），到阈值停住；松手达到阈值则解锁，
        // ② 内容层：上滑解锁，规则集中在这里（2026-12-04 梳理）：
        //    · 跟手：pull 按拖动累加，缩放 1.0 → 1.2（到阈值封顶）
        //    · 反向拖动 → pull 减小 → 画面缩小
        //    · 松手判定（任一满足即解锁）：位移达到阈值 200dp，**或**上滑速度够快（fling）
        //    · 都不满足 → 弹簧回弹到 1.0
        if (phase != LockPhase.DIM) {
            val density = androidx.compose.ui.platform.LocalDensity.current
            val threshold = with(density) { 200.dp.toPx() }
            val flingVelocity = with(density) { 1200.dp.toPx() }   // px/s，快速上滑的判定线
            val pull = remember { Animatable(0f) }
            val progress = (-pull.value / threshold).coerceIn(0f, 1f)
            val scale = 1f + progress * 0.2f
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        var lastY = 0f
                        var lastAt = 0L
                        var velocity = 0f
                        kotlinx.coroutines.coroutineScope {
                            detectVerticalDragGestures(
                                onDragStart = { offset ->
                                    lastY = offset.y
                                    lastAt = android.os.SystemClock.uptimeMillis()
                                    velocity = 0f
                                },
                                onDragCancel = {
                                    launch { pull.animateTo(0f, springBack()) }
                                },
                                onDragEnd = {
                                    if (pull.value <= -threshold || velocity <= -flingVelocity) {
                                        onUnlock()
                                    } else {
                                        launch { pull.animateTo(0f, springBack()) }
                                    }
                                },
                            ) { change, drag ->
                                change.consume()
                                val now = android.os.SystemClock.uptimeMillis()
                                val dt = (now - lastAt).coerceAtLeast(1L)
                                // 指数平滑，避免单帧抖动导致误判
                                velocity = velocity * 0.55f + (drag * 1000f / dt) * 0.45f
                                lastAt = now
                                lastY += drag
                                val next = (pull.value + drag).coerceIn(-threshold, 0f)
                                launch { pull.snapTo(next) }
                            }
                        }
                    }
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        // 越往上滑越淡一点，强化"要解锁了"的反馈
                        alpha = 1f - progress * 0.18f
                    },
            ) {
                LockContent(
                    music = music,
                    onPlayPause = { LockMusicReader.toggle(context) },
                    onNext = { LockMusicReader.next(context) },
                    onPrevious = { LockMusicReader.previous(context) },
                )
            }
        }
    }
}

@Composable
private fun LockContent(
    music: LockMusic,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp, vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // HyperCar 标识：渐变圆 + 字母，不依赖图标资源
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .background(Brush.linearGradient(listOf(Color(0xFF22D3EE), Color(0xFF7B51EB)))),
                contentAlignment = Alignment.Center,
            ) {
                Text("H", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.width(10.dp))
            Text("HyperCar", color = Color.White.copy(alpha = .85f), fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp)
        }
        Spacer(Modifier.height(26.dp))
        // 专辑图（有就用，没有显示占位）
        Box(
            Modifier
                .fillMaxWidth(0.66f)
                .height(240.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(Color(0xFF161C27)),
            contentAlignment = Alignment.Center,
        ) {
            val art = music.albumArt
            if (art != null) {
                androidx.compose.foundation.Image(
                    art.asImageBitmap(), null,
                    Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                )
            } else {
                Text("♪", color = Color.White.copy(alpha = .35f), fontSize = 64.sp)
            }
        }
        Spacer(Modifier.height(18.dp))
        // 与车机首页音乐卡共用同一套信息/控制组件，外观与行为一致
        MusicCardInfo(
            title = music.title,
            artist = music.artist,
            playing = music.playing,
            available = music.available,
            positionMs = music.positionMs,
            durationMs = music.durationMs,
            ink = Color.White,
            sub = Color.White.copy(alpha = .6f),
            onPlayPause = onPlayPause,
            onNext = onNext,
            onPrevious = onPrevious,
            controlTint = Color.White,
            titleSize = 22.sp,
            artistSize = 14.sp,
            emptyHint = "没有正在播放的音乐",
        )
        Spacer(Modifier.weight(1f))
        Icon(Icons.Rounded.KeyboardArrowUp, null, tint = Color.White.copy(alpha = .7f), modifier = Modifier.size(30.dp))
        Text("上滑解锁", color = Color.White.copy(alpha = .7f), fontSize = 13.sp)
    }
}
