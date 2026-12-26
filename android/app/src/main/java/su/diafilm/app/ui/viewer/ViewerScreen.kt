package su.diafilm.app.ui.viewer

import android.app.Activity
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.scaleIn
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.text.style.TextAlign
import su.diafilm.app.data.SavedRepository
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.SubcomposeAsyncImage
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.size.Size
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import su.diafilm.app.R
import su.diafilm.app.data.Graph
import su.diafilm.app.data.ViewerOrientation
import su.diafilm.app.ui.components.AutoSizeText
import su.diafilm.app.ui.components.DiceIcon
import su.diafilm.app.ui.components.ErrorBox
import su.diafilm.app.ui.components.FilmLoader
import su.diafilm.app.ui.components.FullScreenLoader
import su.diafilm.app.ui.theme.Dia
import kotlin.math.roundToInt

@Composable
fun ViewerScreen(url: String, savedId: Int?, categorySlug: String?, onBack: () -> Unit) {
    val vm: ViewerViewModel = viewModel(key = "viewer|$url|$savedId") { ViewerViewModel(url, savedId, categorySlug) }
    KeepScreenOnImmersive()
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val c = vm.content
        when {
            vm.error != null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                ErrorBox(vm.error!!) { su.diafilm.app.data.Http.clearBlock(); vm.load() }
            }
            c == null -> FullScreenLoader(caption = "Заряжаем плёнку…")
            else -> key(c.id) { Player(vm, c, onBack) }
        }
    }
}

@Composable
private fun Player(vm: ViewerViewModel, c: ViewerViewModel.Content, onBack: () -> Unit) {
    val isTv = Graph.isTv
    val frames = c.frames
    val pageCount = frames.size + 1 // последний — кадр «Конец»
    val pager = rememberPagerState(initialPage = c.startFrame) { pageCount }
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current

    val saved by Graph.saved.items.collectAsStateWithLifecycle()
    val downloads by Graph.saved.downloads.collectAsStateWithLifecycle()
    val isSaved = c.offline || saved.any { it.id == c.id }
    val dl = downloads[c.id]
    // AI-версия (кадры с домашнего сервера) и заказ на неё
    val savedFilm = saved.firstOrNull { it.id == c.id }
    val aiFrames = savedFilm?.let { Graph.saved.aiFrameFiles(it) }?.takeIf { it.size == frames.size }
    val aiState by Graph.ai.state.collectAsStateWithLifecycle()
    val aiJob = aiState.jobs.firstOrNull { it.id == c.id }
    var enhanced by remember { mutableStateOf(Graph.prefs.enhanced(c.id)) }
    var showAi by remember { mutableStateOf(Graph.prefs.showAi(c.id)) }
    val usingAi = showAi && aiFrames != null
    fun toast(text: String) = android.widget.Toast.makeText(ctx, text, android.widget.Toast.LENGTH_LONG).show()
    fun toggleEnhance() {
        enhanced = !enhanced
        Graph.prefs.setEnhanced(c.id, enhanced)
        toast(
            when {
                usingAi && enhanced -> "Улучшение без AI будет видно на оригинале (синяя кнопка — оригинал)"
                enhanced -> "Изображение улучшено: цвет, контраст, резкость"
                else -> "Обычное изображение"
            }
        )
    }
    fun toggleAi() {
        if (aiFrames == null) return
        showAi = !showAi
        Graph.prefs.setShowAi(c.id, showAi)
        toast(if (showAi) "AI-версия" else "Оригинал")
    }
    fun startAi() {
        if (Graph.ai.normalize() == null) { toast("Укажите адрес домашнего сервера: главный экран → «Настройки»"); return }
        if (!isSaved) {
            vm.save()
            Graph.ai.startWhenSaved(c.id)
            toast("Сохраняем диафильм, затем отправим его на домашний сервер")
        } else {
            val err = Graph.ai.start(c.id)
            toast(err ?: "Отправляем на домашний сервер. Ход работы — в «Сохранённом»")
        }
    }
    val aiStatus = when {
        aiJob == null -> null
        aiJob.stage == "error" -> "AI: ошибка"
        else -> "AI: " + aiStageText(aiJob)
    }

    var orientation by remember { mutableStateOf(Graph.prefs.orientation) }
    // На ТВ всегда вертикальная лента: ▼ — следующий кадр, ▲ — предыдущий.
    val vertical = isTv || orientation != ViewerOrientation.HORIZONTAL
    var overlay by remember { mutableStateOf(true) }
    var menuOpen by remember { mutableStateOf(false) }
    var menuSel by remember { mutableIntStateOf(RADIAL_CENTER) }
    var showInfo by remember { mutableStateOf(false) }
    var zoomed by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val rootFocus = remember { FocusRequester() }
    // OK срабатывает по ОТПУСКАНИЮ кнопки и только если нажатие началось в этом же режиме.
    // Иначе «хвост» нажатия (KeyUp) попадает в только что открытую панель и сразу её закрывает.
    var okArmed by remember { mutableStateOf(false) }

    // Плавная «протяжка плёнки»: мягкий разгон и торможение, без пружинного отскока
    val turnSpec = remember {
        tween<Float>(durationMillis = if (isTv) 520 else 380, easing = CubicBezierEasing(0.33f, 0f, 0.2f, 1f))
    }
    fun go(delta: Int) {
        val base = if (pager.isScrollInProgress) pager.targetPage else pager.currentPage
        val target = (base + delta).coerceIn(0, pageCount - 1)
        if (target == base && !pager.isScrollInProgress) return
        scope.launch { pager.animateScrollToPage(target, animationSpec = turnSpec) }
    }

    // ---- Пункты кругового меню (ТВ) ----
    val iconInfo = rememberVectorPainter(Icons.Filled.Info)
    val iconDelete = rememberVectorPainter(Icons.Filled.Delete)
    val iconRestart = rememberVectorPainter(Icons.Filled.Refresh)
    val iconExit = rememberVectorPainter(Icons.AutoMirrored.Filled.ArrowBack)
    val iconClose = rememberVectorPainter(Icons.Filled.Close)
    val iconSave = painterResource(R.drawable.ic_download)
    val iconDice = painterResource(R.drawable.ic_dice)
    val iconEnhance = painterResource(R.drawable.ic_enhance)
    val iconAi = painterResource(R.drawable.ic_ai)
    val menuItems = buildList {
        add(RadialItem("info", "О диафильме", iconInfo))
        add(RadialItem("enhance", if (enhanced) "Обычное изображение" else "Улучшить изображение", iconEnhance))
        add(
            when {
                aiFrames != null -> RadialItem("aiToggle", if (usingAi) "Показать оригинал" else "Показать AI-версию", iconAi)
                aiJob != null && aiJob.stage != "error" -> RadialItem("aiCancel", "${aiStatus} — отменить", iconAi)
                aiJob != null -> RadialItem("aiStart", "AI: ошибка — повторить", iconAi)
                else -> RadialItem("aiStart", "Улучшить через AI (домашний сервер)", iconAi)
            }
        )
        add(
            when {
                dl != null && dl.error == null ->
                    RadialItem("dl", "Сохраняется… ${if (dl.total > 0) dl.done * 100 / dl.total else 0}%", iconSave, enabled = false)
                isSaved -> RadialItem("delete", "Удалить с устройства", iconDelete)
                else -> RadialItem("save", "Сохранить для просмотра без интернета", iconSave)
            }
        )
        if (vm.category != null) add(RadialItem("random", "Случайный диафильм", iconDice))
        add(RadialItem("restart", "Смотреть сначала", iconRestart))
        add(RadialItem("exit", "Выйти к списку", iconExit))
    }
    fun activate(i: Int) {
        menuOpen = false
        when (menuItems.getOrNull(i)?.id) {
            "info" -> showInfo = true
            "enhance" -> toggleEnhance()
            "aiToggle" -> toggleAi()
            "aiStart" -> startAi()
            "aiCancel" -> { Graph.ai.cancel(c.id); toast("Улучшение через AI отменено") }
            "save" -> vm.save()
            "delete" -> confirmDelete = true
            "random" -> vm.random()
            "restart" -> scope.launch { pager.scrollToPage(0) }
            "exit" -> onBack()
        }
    }

    // Автоскрытие информационной панели
    LaunchedEffect(overlay, menuOpen, pager.currentPage, showInfo) {
        if (overlay && !menuOpen && !showInfo) { delay(3500); overlay = false }
    }
    // Запоминаем кадр, заранее подгружаем следующие (на диск, без расхода памяти)
    LaunchedEffect(pager.currentPage) {
        vm.rememberFrame(pager.currentPage)
        for (i in 1..2) {
            frames.getOrNull(pager.currentPage + i)?.let {
                ctx.imageLoader.enqueue(
                    ImageRequest.Builder(ctx).data(it).memoryCachePolicy(CachePolicy.DISABLED).build()
                )
            }
        }
    }
    // Фокус всегда на ленте, пока не открыт диалог
    LaunchedEffect(showInfo, confirmDelete) {
        if (!showInfo && !confirmDelete) runCatching { rootFocus.requestFocus() }
    }
    BackHandler(enabled = menuOpen) { menuOpen = false }
    BackHandler(enabled = showInfo) { showInfo = false }

    Box(
        Modifier
            .fillMaxSize()
            .focusRequester(rootFocus)
            .focusable()
            .onPreviewKeyEvent { e ->
                if (confirmDelete) return@onPreviewKeyEvent false
                val ok = e.key == Key.DirectionCenter || e.key == Key.Enter || e.key == Key.NumPadEnter
                val down = e.type == KeyEventType.KeyDown
                val up = e.type == KeyEventType.KeyUp
                val firstPress = down && e.nativeKeyEvent.repeatCount == 0

                // Открыта информация о диафильме: OK закрывает её (по отпусканию)
                if (showInfo) {
                    return@onPreviewKeyEvent when {
                        ok && firstPress -> { okArmed = true; true }
                        ok && up -> { if (okArmed) { okArmed = false; showInfo = false }; true }
                        ok -> true
                        else -> false // «Назад» обрабатывает BackHandler
                    }
                }

                // Открыто круговое меню
                if (menuOpen) {
                    if (ok) {
                        if (firstPress) okArmed = true
                        if (up && okArmed) { okArmed = false; activate(menuSel) }
                        return@onPreviewKeyEvent true
                    }
                    if (!down) return@onPreviewKeyEvent false
                    val dir = when (e.key) {
                        Key.DirectionUp -> 0f to -1f
                        Key.DirectionDown -> 0f to 1f
                        Key.DirectionLeft -> -1f to 0f
                        Key.DirectionRight -> 1f to 0f
                        else -> null
                    }
                    return@onPreviewKeyEvent when {
                        dir != null -> { menuSel = radialMove(menuItems.size, menuSel, dir.first, dir.second); true }
                        e.key == Key.Menu -> { menuOpen = false; true }
                        else -> false
                    }
                }

                // Обычный просмотр
                if (ok || e.key == Key.Menu) {
                    if (firstPress) { okArmed = false; menuSel = RADIAL_CENTER; menuOpen = true }
                    return@onPreviewKeyEvent true
                }
                if (!down) return@onPreviewKeyEvent false
                if (firstPress) when (e.nativeKeyEvent.keyCode) {
                    android.view.KeyEvent.KEYCODE_PROG_YELLOW -> { toggleEnhance(); return@onPreviewKeyEvent true }
                    android.view.KeyEvent.KEYCODE_PROG_BLUE -> {
                        if (aiFrames != null) toggleAi() else toast(aiStatus ?: "AI-версии пока нет: OK → «Улучшить через AI»")
                        return@onPreviewKeyEvent true
                    }
                }
                when (e.key) {
                    Key.DirectionDown, Key.PageDown, Key.MediaNext, Key.MediaFastForward, Key.ChannelDown -> { go(1); true }
                    Key.DirectionUp, Key.PageUp, Key.MediaPrevious, Key.MediaRewind, Key.ChannelUp -> { go(-1); true }
                    // На ТВ влево/вправо не листают; на телефоне с клавиатурой — в горизонтальном режиме
                    Key.DirectionRight -> if (!isTv && !vertical) { go(1); true } else isTv
                    Key.DirectionLeft -> if (!isTv && !vertical) { go(-1); true } else isTv
                    else -> false
                }
            },
    ) {
        val page: @Composable (Int) -> Unit = { p ->
            if (p < frames.size) {
                ZoomableFrame(
                    model = if (usingAi) aiFrames!![p] else frames[p],
                    enhance = enhanced && !usingAi,
                    onTap = { overlay = !overlay },
                    onZoom = { zoomed = it },
                )
            } else {
                EndFrame(
                    isTv = isTv,
                    hasRandom = vm.category != null,
                    randomBusy = vm.randomBusy,
                    onRestart = { scope.launch { pager.scrollToPage(0) } },
                    onRandom = vm::random,
                    onBack = onBack,
                )
            }
        }
        if (vertical) {
            VerticalPager(pager, userScrollEnabled = !zoomed, beyondViewportPageCount = 1, key = { it }) { page(it) }
        } else {
            HorizontalPager(pager, userScrollEnabled = !zoomed, beyondViewportPageCount = 1, key = { it }) { page(it) }
        }

        AnimatedVisibility(overlay && !menuOpen, enter = fadeIn(), exit = fadeOut()) {
            if (isTv) {
                TvInfoBar(c, pager, isSaved, dl, extra = listOfNotNull(
                    if (usingAi) "AI-версия" else null,
                    if (enhanced && !usingAi) "изображение улучшено" else null,
                    aiStatus,
                ).joinToString(" · "))
            } else {
                Overlay(
                    vm = vm, c = c, pager = pager, vertical = vertical,
                    isSaved = isSaved, dl = dl,
                    enhanced = enhanced, usingAi = usingAi, aiReady = aiFrames != null, aiStatus = aiStatus,
                    onEnhance = { toggleEnhance() },
                    onAi = {
                        when {
                            aiFrames != null -> toggleAi()
                            aiJob != null && aiJob.stage != "error" -> toast(aiStatus ?: "")
                            else -> startAi()
                        }
                    },
                    onBack = onBack,
                    onToggleOrientation = {
                        orientation = if (vertical) ViewerOrientation.HORIZONTAL else ViewerOrientation.VERTICAL
                        Graph.prefs.orientation = orientation
                    },
                    onInfo = { showInfo = true },
                    onDelete = { confirmDelete = true },
                    onSeek = { p -> scope.launch { pager.scrollToPage(p) } },
                )
            }
        }

        AnimatedVisibility(menuOpen, enter = fadeIn(tween(160)) + scaleIn(tween(200), initialScale = 0.9f), exit = fadeOut(tween(140))) {
            val total = frames.size
            RadialMenu(
                items = menuItems,
                selected = menuSel,
                title = c.title,
                subtitle = if (pager.currentPage < total) "кадр ${pager.currentPage + 1} из $total" else "конец диафильма",
                closeIcon = iconClose,
                onSelect = { menuSel = it },
                onActivate = { activate(it) },
            )
        }

        if (showInfo) InfoPanel(c) { showInfo = false }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Удалить из «Сохранённого»?") },
            text = { Text("Файлы «${c.title}» будут удалены с устройства. Онлайн-просмотр останется доступен.") },
            confirmButton = {
                TextButton(onClick = { confirmDelete = false; vm.deleteSaved(); onBack() }) { Text("Удалить") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Отмена") } },
        )
    }
}

/** Информационная полоска для ТВ: без кнопок, только название, кадр и подсказка. */
@Composable
private fun TvInfoBar(c: ViewerViewModel.Content, pager: PagerState, isSaved: Boolean, dl: SavedRepository.Progress?, extra: String) {
    val total = c.frames.size
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.85f), Color.Transparent)))
                .padding(horizontal = 32.dp, vertical = 20.dp),
        ) {
            AutoSizeText(c.title, style = MaterialTheme.typography.titleLarge, color = Dia.Cream, maxLines = 2)
            val status = when {
                dl != null && dl.error == null -> " · сохраняется ${if (dl.total > 0) dl.done * 100 / dl.total else 0}%"
                dl?.error != null -> " · не удалось сохранить"
                isSaved -> " · сохранён на устройстве"
                else -> ""
            }
            Text(
                (if (pager.currentPage < total) "кадр ${pager.currentPage + 1} из $total" else "конец") + status +
                    (if (extra.isNotEmpty()) " · $extra" else ""),
                style = MaterialTheme.typography.bodyMedium, color = Dia.Muted,
            )
        }
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f))))
                .padding(horizontal = 32.dp, vertical = 18.dp),
        ) {
            LinearProgressIndicator(
                progress = { if (total > 0) (pager.currentPage + 1).coerceAtMost(total).toFloat() / total else 0f },
                color = Dia.Amber,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "▲ ▼ — листать   ·   OK — меню   ·   жёлтая — улучшить   ·   синяя — оригинал/AI   ·   Назад — выход",
                style = MaterialTheme.typography.bodyMedium, color = Dia.Muted,
            )
        }
    }
}

@Composable
private fun Overlay(
    vm: ViewerViewModel,
    c: ViewerViewModel.Content,
    pager: PagerState,
    vertical: Boolean,
    isSaved: Boolean,
    dl: SavedRepository.Progress?,
    enhanced: Boolean,
    usingAi: Boolean,
    aiReady: Boolean,
    aiStatus: String?,
    onEnhance: () -> Unit,
    onAi: () -> Unit,
    onBack: () -> Unit,
    onToggleOrientation: () -> Unit,
    onInfo: () -> Unit,
    onDelete: () -> Unit,
    onSeek: (Int) -> Unit,
) {
    val total = c.frames.size

    Box(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.85f), Color.Transparent)))
                .padding(horizontal = 4.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад", tint = Dia.Cream)
            }
            Column(Modifier.weight(1f)) {
                AutoSizeText(c.title, style = MaterialTheme.typography.titleMedium, color = Dia.Cream, maxLines = 2)
                val frameText = if (pager.currentPage < total) "кадр ${pager.currentPage + 1} из $total" else "конец"
                Text(
                    frameText + (if (c.offline) " · офлайн" else "") + (if (usingAi) " · AI-версия" else "") +
                        (if (enhanced && !usingAi) " · улучшено" else "") + (aiStatus?.let { " · $it" } ?: ""),
                    color = Dia.Muted, style = MaterialTheme.typography.bodySmall,
                )
            }
            IconButton(onClick = onToggleOrientation) {
                Icon(
                    painterResource(if (vertical) R.drawable.ic_swipe_vertical else R.drawable.ic_swipe_horizontal),
                    contentDescription = "Направление листания", tint = Dia.Cream,
                )
            }
            IconButton(onClick = onInfo) { Icon(Icons.Filled.Info, contentDescription = "О диафильме", tint = Dia.Cream) }
            IconButton(onClick = onEnhance) {
                Icon(painterResource(R.drawable.ic_enhance), contentDescription = "Улучшить изображение",
                    tint = if (enhanced) Dia.Amber else Dia.Cream)
            }
            IconButton(onClick = onAi) {
                Icon(painterResource(R.drawable.ic_ai), contentDescription = "Улучшить через AI",
                    tint = when { usingAi -> Dia.Amber; aiStatus != null -> Dia.Muted; else -> Dia.Cream })
            }
            when {
                dl != null && dl.error == null -> Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(
                        progress = { if (dl.total > 0) dl.done.toFloat() / dl.total else 0f },
                        color = Dia.Amber, modifier = Modifier.size(28.dp), strokeWidth = 3.dp,
                    )
                }
                isSaved -> {
                    Icon(Icons.Filled.Check, contentDescription = "Сохранено", tint = Dia.Amber, modifier = Modifier.padding(horizontal = 8.dp))
                    IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, contentDescription = "Удалить с устройства", tint = Dia.Cream) }
                }
                else -> IconButton(onClick = vm::save) {
                    Icon(
                        painterResource(R.drawable.ic_download),
                        contentDescription = "Сохранить для офлайна",
                        tint = if (dl?.error != null) Color(0xFFFF8A80) else Dia.Cream,
                    )
                }
            }
            if (vm.category != null) {
                IconButton(onClick = vm::random) {
                    if (vm.randomBusy) CircularProgressIndicator(Modifier.size(20.dp), color = Dia.Cream, strokeWidth = 2.dp)
                    else DiceIcon(Modifier.size(24.dp))
                }
            }
        }

        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f))))
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            if (total > 1) {
                var drag by remember { mutableFloatStateOf(-1f) }
                Slider(
                    value = if (drag >= 0) drag else pager.currentPage.coerceAtMost(total - 1).toFloat(),
                    onValueChange = { drag = it },
                    onValueChangeFinished = { onSeek(drag.roundToInt()); drag = -1f },
                    valueRange = 0f..(total - 1).toFloat(),
                )
            }
            val hint = if (vertical) "Листайте свайпом вверх и вниз · двойное касание — увеличить"
            else "Листайте свайпом влево и вправо · двойное касание — увеличить"
            Text(hint, color = Dia.Muted, style = MaterialTheme.typography.bodySmall)
            if (dl?.error != null) {
                Text("Не удалось сохранить: ${dl.error}", color = Color(0xFFFF8A80), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** Кадр с масштабированием: щипок двумя пальцами, двойное касание, перетаскивание при увеличении. */
@Composable
private fun ZoomableFrame(model: Any, enhance: Boolean, onTap: () -> Unit, onZoom: (Boolean) -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var box by remember { mutableStateOf(IntSize.Zero) }
    val ctx = LocalContext.current

    fun clamp(o: Offset, s: Float): Offset {
        val mx = box.width * (s - 1) / 2
        val my = box.height * (s - 1) / 2
        return Offset(o.x.coerceIn(-mx, mx), o.y.coerceIn(-my, my))
    }

    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { box = it }
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = { p ->
                        if (scale > 1f) {
                            scale = 1f; offset = Offset.Zero
                        } else {
                            scale = 2.5f
                            offset = clamp((Offset(box.width / 2f, box.height / 2f) - p) * 1.5f, 2.5f)
                        }
                        onZoom(scale > 1f)
                    },
                )
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val ev = awaitPointerEvent()
                        val fingers = ev.changes.count { it.pressed }
                        if (fingers >= 2 || scale > 1f) {
                            val ns = (scale * ev.calculateZoom()).coerceIn(1f, 5f)
                            offset = if (ns > 1f) clamp(offset + ev.calculatePan(), ns) else Offset.Zero
                            scale = ns
                            onZoom(ns > 1f)
                            ev.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (ev.changes.any { it.pressed })
                }
            }
            .graphicsLayer {
                scaleX = scale; scaleY = scale
                translationX = offset.x; translationY = offset.y
            },
        contentAlignment = Alignment.Center,
    ) {
        val request = remember(model, enhance) {
            ImageRequest.Builder(ctx).data(model).apply {
                if (!Graph.isTv) size(Size.ORIGINAL) // на телефоне — полное разрешение для увеличения
                if (enhance) transformations(su.diafilm.app.data.EnhanceTransformation)
            }.build()
        }
        SubcomposeAsyncImage(
            model = request,
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize(),
            loading = {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    FilmLoader(Modifier.fillMaxWidth(0.55f), caption = "Протягиваем кадр…")
                }
            },
            error = {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Кадр не загрузился — проверьте соединение", color = Dia.Muted)
                }
            },
        )
    }
}

/** Финальный кадр «КОНЕЦ», как в настоящем диафильме. */
@Composable
private fun EndFrame(
    isTv: Boolean,
    hasRandom: Boolean,
    randomBusy: Boolean,
    onRestart: () -> Unit,
    onRandom: () -> Unit,
    onBack: () -> Unit,
) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier
                .widthIn(max = 560.dp)
                .background(
                    Brush.radialGradient(listOf(Dia.Cream, Dia.Sepia, Color(0xFFB89A62))),
                    RoundedCornerShape(10.dp),
                )
                .padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("КОНЕЦ", color = Dia.Red, fontFamily = FontFamily.Serif, fontWeight = FontWeight.Black, fontSize = 46.sp)
            Spacer(Modifier.height(20.dp))
            if (isTv) {
                // На пульте всё делается через круговое меню
                Text(
                    "OK — меню: сначала, случайный, улучшить изображение, AI, выход\n▲ — к последнему кадру",
                    color = Dia.Ink, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center,
                )
            } else {
                val colors = ButtonDefaults.buttonColors(containerColor = Dia.Ink, contentColor = Dia.Cream)
                Button(onClick = onRestart, colors = colors) { Text("Смотреть сначала") }
                if (hasRandom) {
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = onRandom, colors = ButtonDefaults.buttonColors(containerColor = Dia.Red, contentColor = Dia.Cream)) {
                        if (randomBusy) CircularProgressIndicator(Modifier.size(18.dp), color = Dia.Cream, strokeWidth = 2.dp)
                        else DiceIcon(Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Случайный диафильм")
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onBack) { Text("К списку", color = Dia.Ink) }
            }
        }
    }
}

@Composable
private fun InfoPanel(c: ViewerViewModel.Content, onClose: () -> Unit) {
    // Фокус остаётся на ленте: OK с пульта обрабатывается в Player (закрыть по второму нажатию).
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .widthIn(max = 520.dp)
                .padding(24.dp)
                .background(Dia.Surface, RoundedCornerShape(12.dp))
                .padding(20.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            AutoSizeText(c.title, style = MaterialTheme.typography.titleLarge, color = Dia.Amber, maxLines = 4)
            Spacer(Modifier.height(10.dp))
            c.meta.forEach { m ->
                Row(Modifier.padding(vertical = 2.dp)) {
                    Text("${m.label}: ", color = Dia.Muted, style = MaterialTheme.typography.bodyMedium)
                    Text(m.value, color = Dia.Cream, style = MaterialTheme.typography.bodyMedium)
                }
            }
            Text("Кадров в просмотрщике: ${c.frames.size}", color = Dia.Muted, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 6.dp))
            Spacer(Modifier.height(14.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (Graph.isTv) {
                    Text("OK — закрыть", color = Dia.Muted, style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(end = 12.dp))
                }
                Button(
                    onClick = onClose,
                    colors = ButtonDefaults.buttonColors(containerColor = Dia.Amber, contentColor = Dia.FilmBase),
                    modifier = Modifier.border(3.dp, Dia.Cream, RoundedCornerShape(50)),
                ) { Text("Закрыть") }
            }
        }
    }
}

/** Экран не гаснет во время просмотра; на телефоне — полноэкранный режим. */
@Composable
private fun KeepScreenOnImmersive() {
    val view = LocalView.current
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        val window = (view.context as? Activity)?.window
        val ctrl = window?.let { WindowCompat.getInsetsController(it, view) }
        ctrl?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ctrl?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            view.keepScreenOn = false
            ctrl?.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}


/** Текст хода AI-улучшения для экрана. */
fun aiStageText(j: su.diafilm.app.data.AiRepository.JobView): String = when (j.stage) {
    "uploading" -> "отправляется ${j.done} из ${j.total}"
    "queued" -> if (j.position > 0) "в очереди (впереди ${j.position})" else "в очереди"
    "processing" -> "улучшается: кадр ${j.done} из ${j.total}" + (j.etaSec?.let { " · ещё ~${maxOf(1, it / 60)} мин" } ?: "")
    "downloading" -> "загружается ${j.done} из ${j.total}"
    "error" -> j.error ?: "ошибка"
    else -> "ожидает отправки"
}
