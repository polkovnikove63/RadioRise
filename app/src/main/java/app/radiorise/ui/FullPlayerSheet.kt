package app.radiorise.ui

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.radiorise.core.model.Station
import app.radiorise.data.remote.NetworkFactory
import app.radiorise.di.AppContainer
import app.radiorise.radio.playback.NormalRadioService
import app.radiorise.radio.playback.RadioPlayback
import app.radiorise.ui.theme.FabAccent
import app.radiorise.ui.theme.FabOnAccent
import app.radiorise.ui.theme.cardBorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request

/** Длительность появления/исчезновения оверлея плеера на планшете. */
private const val PLAYER_OVERLAY_MS = 240

/**
 * Полноэкранный плеер (итерация 2+, сценарий «радио в машине»): крупное название,
 * строка метаданных (страна · жанр), логотип/буква и большой Play/Stop.
 * Открывается тапом на мини-плеер с любой вкладки (AppRoot).
 *
 * Адаптивный контейнер: на Compact (телефон, портрет) — ModalBottomSheet со
 * стрелкой сверху; на Medium/Expanded (планшет, ландшафт) — оверлей в том же
 * окне с fade/scale (без системного Dialog — он давал резкий «прыжок»).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FullPlayerSheet(
    container: AppContainer,
    state: RadioPlayback.State,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // Станция для favicon/избранного: по URL потока (то, что играет сейчас),
    // иначе — последняя запущенная (после перезапуска процесса).
    val stations by container.stationRepository.observeAll()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val settings by container.settingsRepository.settings.collectAsStateWithLifecycle(initialValue = null)
    val station = remember(stations, state.url, settings?.lastPlayedStationId) {
        stations.firstOrNull { it.url == state.url }
            ?: settings?.lastPlayedStationId?.let { id -> stations.firstOrNull { it.id == id } }
    }
    val playing = state.status == RadioPlayback.Status.PLAYING ||
            state.status == RadioPlayback.Status.CONNECTING
    val metaLine = remember(station) { stationMetaLine(station) }

    val controls: @Composable () -> Unit = {
        PlayerControls(
            container = container,
            station = station,
            playing = playing,
            onPlayStop = {
                if (playing) {
                    NormalRadioService.stop()
                } else {
                    // Перезапуск после ошибки: URL потока живёт в RadioPlayback.State.
                    state.url?.let { NormalRadioService.play(context, it, state.title) }
                }
            },
        )
    }
    val body: @Composable () -> Unit = {
        StationCircle(stationName = station?.name ?: state.title, faviconUrl = station?.favicon)
        Spacer(Modifier.height(20.dp))
        Text(
            station?.name ?: state.title ?: "Радио",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (metaLine != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                metaLine,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(40.dp))
        controls()
    }

    if (currentWindowWidthSizeClass() == WindowWidthSizeClass.Compact) {
        // Телефон: bottom sheet, стрелка сверху.
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 24.dp)
                    .padding(top = 8.dp, bottom = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // «Закрыть» — стрелка в правом верхнем углу sheet-а, с отступом от статус-бара.
                Box(Modifier.fillMaxWidth()) {
                    IconButton(
                        onClick = {
                            scope.launch { sheetState.hide() }.invokeOnCompletion {
                                if (!sheetState.isVisible) onDismiss()
                            }
                        },
                        modifier = Modifier.align(Alignment.CenterEnd),
                    ) {
                        Icon(
                            Icons.Filled.KeyboardArrowDown,
                            contentDescription = "Закрыть",
                            modifier = Modifier.size(32.dp),
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                body()
            }
        }
    } else {
        // Планшет/ландшафт: оверлей в том же окне — fade + лёгкий scale,
        // без системного Dialog (его window-анимация выглядела как рывок).
        // MutableTransitionState(false→true): enter с первого кадра, без пустого мига.
        val transition = remember {
            MutableTransitionState(false).apply { targetState = true }
        }
        var closing by remember { mutableStateOf(false) }
        val requestClose = { if (!closing) closing = true }
        BackHandler(enabled = !closing, onBack = requestClose)
        LaunchedEffect(closing) {
            if (closing) {
                transition.targetState = false
                delay(PLAYER_OVERLAY_MS.toLong())
                onDismiss()
            }
        }

        // Последний child в BoxScope — рисуется поверх контента; RingScreen выше (zIndex 1f).
        Box(Modifier.fillMaxSize()) {
            // Затемнение: отдельно, чтобы карточка не ловила клик scrim-а.
            AnimatedVisibility(
                visibleState = transition,
                enter = fadeIn(tween(PLAYER_OVERLAY_MS)),
                exit = fadeOut(tween(PLAYER_OVERLAY_MS)),
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.55f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = requestClose,
                        ),
                )
            }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                AnimatedVisibility(
                    visibleState = transition,
                    enter = fadeIn(tween(PLAYER_OVERLAY_MS)) +
                        scaleIn(initialScale = 0.94f, animationSpec = tween(PLAYER_OVERLAY_MS)),
                    exit = fadeOut(tween(PLAYER_OVERLAY_MS)) +
                        scaleOut(targetScale = 0.94f, animationSpec = tween(PLAYER_OVERLAY_MS)),
                ) {
                    Card(
                        modifier = Modifier
                            .widthIn(max = 400.dp)
                            .fillMaxHeight(0.8f),
                        shape = RoundedCornerShape(28.dp),
                        border = cardBorder(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ),
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            Column(
                                Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                body()
                            }
                            IconButton(
                                onClick = requestClose,
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(start = 12.dp, top = 20.dp),
                            ) {
                                Icon(Icons.Filled.Close, contentDescription = "Закрыть")
                            }
                        }
                    }
                }
            }
        }
    }
}

/** «GB · Classical» / «RU · Pop» — страна и первый тег; пустые поля пропускаются. */
internal fun stationMetaLine(station: Station?): String? {
    if (station == null) return null
    val country = station.countryCode?.trim()?.takeIf { it.isNotEmpty() }?.uppercase()
    val genre = station.tags
        ?.split(',', '/', '|')
        ?.map { it.trim() }
        ?.firstOrNull { it.isNotEmpty() }
        ?.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
    return listOfNotNull(country, genre).takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/**
 * Управление в одну строку по центру: избранное (48 dp) — слева, огромный
 * Play/Stop (96 dp) — строго по центру (три равных слота), справа — пустой
 * слот того же размера для баланса.
 */
@Composable
private fun PlayerControls(
    container: AppContainer,
    station: Station?,
    playing: Boolean,
    onPlayStop: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            IconButton(
                onClick = {
                    station?.let {
                        scope.launch { container.stationRepository.setFavorite(it, !it.favorite) }
                    }
                },
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    if (station?.favorite == true) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                    contentDescription = if (station?.favorite == true) {
                        "Убрать из избранного: ${station?.name}"
                    } else {
                        "Добавить в избранное: ${station?.name}"
                    },
                    modifier = Modifier.size(32.dp),
                    tint = if (station?.favorite == true) {
                        FabAccent
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            FilledIconButton(
                onClick = onPlayStop,
                modifier = Modifier.size(96.dp),
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = FabAccent,
                    contentColor = FabOnAccent,
                ),
            ) {
                Icon(
                    if (playing) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                    contentDescription = if (playing) "Остановить радио" else "Слушать",
                    modifier = Modifier.size(56.dp),
                )
            }
        }
        // Пустой слот — сердечко слева не смещает Play/Stop с центра.
        Box(Modifier.weight(1f))
    }
}

/**
 * Логотип станции: круг 140 dp с мягкой «парящей» тенью. Есть HTTPS-favicon —
 * картинка (безопасный клиент каталога); нет — первая буква на FabAccent,
 * чуть меньше displayMedium, чтобы не доминировала.
 */
@Composable
private fun StationCircle(stationName: String?, faviconUrl: String?) {
    val favicon by produceState<ImageBitmap?>(initialValue = null, faviconUrl) {
        if (faviconUrl == null) return@produceState
        value = withContext(Dispatchers.IO) {
            runCatching {
                NetworkFactory.okHttp("favicon")
                    .newCall(Request.Builder().url(faviconUrl).build())
                    .execute()
                    .use { resp ->
                        if (!resp.isSuccessful) {
                            null
                        } else {
                            resp.body?.byteStream()
                                ?.let(BitmapFactory::decodeStream)
                                ?.asImageBitmap()
                        }
                    }
            }.getOrNull()
        }
    }
    val bitmap = favicon
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(168.dp),
    ) {
        // Мягкое оранжевое свечение под кругом (AMOLED: лёгкий «паритет» без шума).
        Box(
            Modifier
                .size(156.dp)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            FabAccent.copy(alpha = 0.28f),
                            FabAccent.copy(alpha = 0.08f),
                            Color.Transparent,
                        ),
                    ),
                    CircleShape,
                ),
        )
        Box(
            Modifier
                .size(140.dp)
                .shadow(
                    elevation = 18.dp,
                    shape = CircleShape,
                    ambientColor = FabAccent.copy(alpha = 0.35f),
                    spotColor = FabAccent.copy(alpha = 0.45f),
                )
                .clip(CircleShape)
                .then(
                    if (bitmap == null) {
                        Modifier.background(FabAccent)
                    } else {
                        Modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = "Логотип станции",
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Text(
                    stationName?.trim()?.firstOrNull()?.uppercase() ?: "R",
                    style = MaterialTheme.typography.headlineLarge.copy(fontSize = 52.sp),
                    fontWeight = FontWeight.SemiBold,
                    color = FabOnAccent,
                )
            }
        }
    }
}
