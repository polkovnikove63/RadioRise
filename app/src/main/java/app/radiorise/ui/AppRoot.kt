package app.radiorise.ui

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import app.radiorise.core.model.SessionPhase
import app.radiorise.data.ce.StartTab
import app.radiorise.di.AppContainer
import app.radiorise.radio.playback.NormalRadioService
import app.radiorise.radio.playback.RadioPlayback
import app.radiorise.ui.theme.FabAccent
import app.radiorise.ui.theme.RadioRiseTheme
import app.radiorise.ui.theme.cardBorder
import app.radiorise.ui.nav.Routes
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Маппинг стартовой вкладки → NavKey (cold start). */
internal fun startTabAsNavKey(tab: StartTab): NavKey = when (tab) {
    StartTab.ALARMS -> Routes.Alarms
    StartTab.RADIO -> Routes.Radio
}

/** Секунды до повторного скрытия панели после тапа по хэндлу. */
private const val NAV_HANDLE_TIMEOUT_MS = 5_000L

/** Длительность auto-hide rail / отступа контента — один tween, без рывка. */
private const val NAV_RAIL_ANIM_MS = 300

/** Ширина rail на планшете: дефолт M3 ~80 dp слишком узкий для пальца. */
private val TabletRailWidth = 108.dp
private val TabletRailIconSize = 30.dp
private val TabletRailItemMinHeight = 76.dp

/** Rail в ландшафте телефона: узкая колонка иконок без подписей — 64 dp ширины. */
private val PhoneLandscapeRailWidth = 64.dp

/** Высота M3 NavigationBar — для animateDpAsState на телефоне (без рывка Scaffold). */
private val PhoneNavBarHeight = 80.dp

/** Единый источник пунктов навигации: нижний бар и rail рендерят один и тот же список. */
private data class NavDestination(
    val route: NavKey,
    val icon: ImageVector,
    val label: String,
)

private val NAV_DESTINATIONS = listOf(
    NavDestination(Routes.Alarms, Icons.Filled.Alarm, "Будильники"),
    NavDestination(Routes.Radio, Icons.Filled.Radio, "Радио"),
    NavDestination(Routes.Settings, Icons.Filled.Settings, "Настройки"),
)

/**
 * Корень UI: навигация (будильники/радио/настройки) + полноэкранный звонок оверлеем,
 * когда есть активная DE-сессия (источник истины — RingSession в DE). Навигация
 * не уходит из композиции на время звонка — стек и showPlayerSheet сохраняются.
 *
 * Адаптивность: Compact (телефон, портрет) — нижний NavigationBar; Medium/Expanded
 * (>600 dp) и телефон в ландшафте (широко, но высота < 480 dp) — боковой NavigationRail:
 * в ландшафте вертикальное место дороже горизонтального, нижний бар съедал бы ~80 dp
 * высоты. Rail в ландшафте узкий и без подписей. При включённой
 * настройке autoHideNavBar панель прячется, пока радио играет/подключается; возврат —
 * по тапу на хэндл внизу (временно, на 5 с).
 */
@Composable
fun AppRoot(container: AppContainer) {
    val context = LocalContext.current
    val session by container.alarmRepository.observeSession()
        .collectAsStateWithLifecycle(initialValue = null)
    val currentSession = session
    val ringing = currentSession != null && currentSession.phase != SessionPhase.TERMINAL
    // ringUi всегда в композиции: иначе при старте звонка collect «прыгал» бы в ветку оверлея.
    val ringUi by container.ringUiState.collectAsStateWithLifecycle()

    // Ждём первую эмиссию CE-настроек: иначе rememberNavBackStack зафиксирует Alarms
    // и при startTab=RADIO будет мигание вкладки.
    // Важно: не уходим в early-return при ringing — иначе rememberNavBackStack /
    // showPlayerSheet выкидываются из композиции и после звонка стек сбрасывается.
    val uiSettingsState by container.settingsRepository.settings.collectAsStateWithLifecycle(initialValue = null)
    val loadedSettings = uiSettingsState
    if (loadedSettings == null) {
        Box(Modifier.fillMaxSize())
        return
    }
    val backStack = rememberNavBackStack(startTabAsNavKey(loadedSettings.startTab))

    // --- Адаптивный режим + auto-hide панели навигации -----------------------------
    // useRail/isPhoneLandscape считаются в BoxWithConstraints ниже: от фактических
    // размеров окна, согласованных с тем, что реально отрисовано.

    val playback by RadioPlayback.state.collectAsStateWithLifecycle()
    val autoHide = loadedSettings.autoHideNavBar
    // Активное радио = играет или подключается; ERROR/IDLE панель не прячут.
    val radioActive = playback.status == RadioPlayback.Status.CONNECTING ||
            playback.status == RadioPlayback.Status.PLAYING
    // Мини-плеер виден при любом статусе кроме IDLE (в т.ч. ERROR) — независимо
    // от auto-hide: «папа в машине» всегда видит станцию и кнопку Стоп.
    val miniPlayerVisible = playback.status != RadioPlayback.Status.IDLE
    // Высота мини-плеера на планшете: хэндл возврата лежит в том же контенте,
    // при скрытой панели его надо поднять над плеером (на телефоне bottomBar
    // сам поднимает контент — здесь это не нужно).
    var miniPlayerHeight by remember { mutableStateOf(0.dp) }
    val density = LocalDensity.current
    // Временный показ после тапа по хэндлу — перекрывает auto-hide на 5 секунд.
    // В key эффекта — счётчик тапов: повторный тап перезапускает таймер с нуля
    // (по ключу temporarilyShown эффект не рестартовал бы, и панель скрылась бы
    // по недотянутому первому таймеру).
    var temporarilyShown by remember { mutableStateOf(false) }
    var handleTaps by remember { mutableStateOf(0) }
    val navVisible = !autoHide || !radioActive || temporarilyShown
    // Полноэкранный плеер: тап по мини-плееру с любой вкладки (rememberSaveable —
    // sheet переживает поворот экрана).
    var showPlayerSheet by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(handleTaps) {
        if (handleTaps > 0) {
            temporarilyShown = true
            delay(NAV_HANDLE_TIMEOUT_MS)
            temporarilyShown = false
        }
    }

    // Переключение вкладок не копит стек — общее для бар-а и rail-а.
    val onNavigate: (NavKey) -> Unit = { route ->
        if (backStack.lastOrNull() != route) {
            backStack.clear(); backStack.add(route)
        }
    }

    // Вёрстка в BoxWithConstraints: rail/бар и компактные режимы выбираются
    // по фактическим размерам окна (согласовано с тем, что отрисовано),
    // а не только по window size class.
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Телефон в ландшафте: ширина как у планшета (rail/twoPane по ширине
        // включаются), но высота < 480 dp — экран короткий.
        val isPhoneLandscape = maxWidth > maxHeight && maxHeight < 480.dp
        // Rail — планшет (Medium/Expanded) и телефон в ландшафте: боковое меню
        // освобождает ~80 dp высоты под список станций, которых в ландшафте и так
        // мало. В ландшафте rail узкий и без подписей (см. railWidth ниже).
        val useRail = currentWindowWidthSizeClass() != WindowWidthSizeClass.Compact ||
                isPhoneLandscape

        Scaffold(
            bottomBar = {
                if (!useRail) {
                    // Телефон: высота слота бара анимируется (как railSpace на планшете),
                    // сам NavigationBar — slide внутри слота. Иначе после exit контент
                    // резко прыгал вверх на высоту бара.
                    val navBarSpace by animateDpAsState(
                        targetValue = if (navVisible) PhoneNavBarHeight else 0.dp,
                        animationSpec = tween(NAV_RAIL_ANIM_MS),
                        label = "navBarSpace",
                    )
                    Column {
                        // Мини-плеер над навигацией; показ не зависит от auto-hide.
                        AnimatedVisibility(
                            visible = miniPlayerVisible,
                            enter = fadeIn(tween(300)),
                            exit = fadeOut(tween(300)),
                        ) {
                            MiniPlayer(
                                state = playback,
                                onStop = { NormalRadioService.stop() },
                                onDismiss = { RadioPlayback.dismiss() },
                                compact = false,
                                onOpen = { showPlayerSheet = true },
                            )
                        }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(navBarSpace),
                        ) {
                            // Явный animation.AnimatedVisibility: иначе резолвится ColumnScope.
                            androidx.compose.animation.AnimatedVisibility(
                                visible = navVisible,
                                modifier = Modifier.align(Alignment.BottomCenter),
                                enter = slideInVertically(
                                    initialOffsetY = { it },
                                    animationSpec = tween(NAV_RAIL_ANIM_MS),
                                ) + fadeIn(tween(NAV_RAIL_ANIM_MS)),
                                exit = slideOutVertically(
                                    targetOffsetY = { it },
                                    animationSpec = tween(NAV_RAIL_ANIM_MS),
                                ) + fadeOut(tween(NAV_RAIL_ANIM_MS)),
                            ) {
                                NavigationBar {
                                    NAV_DESTINATIONS.forEach { dest ->
                                        NavigationBarItem(
                                            selected = backStack.lastOrNull() == dest.route,
                                            onClick = { onNavigate(dest.route) },
                                            icon = { Icon(dest.icon, contentDescription = null) },
                                            label = { Text(dest.label) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            },
        ) { padding ->
            // Padding — на сам Box (а не на NavDisplay): тогда хэндл возврата
            // выравнивается над bottomBar (мини-плеером), а не рисуется под ним.
            Box(Modifier.fillMaxSize().padding(padding)) {
                if (useRail) {
                    // Планшет: rail поверх, отступ контента анимируется (animateDpAsState).
                    // Раньше AnimatedVisibility убирал rail из Row после slideOut → контент
                    // резко съезжал в сторону на ширину rail (108 dp). Теперь ширина и
                    // slide идут одним tween — без рывка.
                    // Ландшафт телефона — узкий иконочный rail, планшет — широкий с подписями.
                    val railWidth = if (isPhoneLandscape) PhoneLandscapeRailWidth else TabletRailWidth
                    val railSpace by animateDpAsState(
                        targetValue = if (navVisible) railWidth else 0.dp,
                        animationSpec = tween(NAV_RAIL_ANIM_MS),
                        label = "railSpace",
                    )
                    Box(Modifier.fillMaxSize()) {
                        Column(
                            Modifier
                                .fillMaxSize()
                                .padding(start = railSpace),
                        ) {
                            NavDisplay(
                                backStack = backStack,
                                onBack = { backStack.removeLastOrNull() },
                                modifier = Modifier.fillMaxWidth().weight(1f),
                                entryProvider = entryProvider { appEntries(backStack, container) },
                            )
                            AnimatedVisibility(
                                visible = miniPlayerVisible,
                                modifier = Modifier
                                    .onSizeChanged { miniPlayerHeight = with(density) { it.height.toDp() } },
                                enter = fadeIn(tween(300)) + expandVertically(animationSpec = tween(300)),
                                exit = fadeOut(tween(300)) + shrinkVertically(animationSpec = tween(300)),
                            ) {
                                MiniPlayer(
                                    state = playback,
                                    onStop = { NormalRadioService.stop() },
                                    onDismiss = { RadioPlayback.dismiss() },
                                    compact = isPhoneLandscape,
                                    bottomGap = 8.dp,
                                    onOpen = { showPlayerSheet = true },
                                )
                            }
                        }
                        AnimatedVisibility(
                            visible = navVisible,
                            modifier = Modifier.align(Alignment.CenterStart),
                            enter = slideInHorizontally(
                                initialOffsetX = { -it },
                                animationSpec = tween(NAV_RAIL_ANIM_MS),
                            ) + fadeIn(tween(NAV_RAIL_ANIM_MS)),
                            exit = slideOutHorizontally(
                                targetOffsetX = { -it },
                                animationSpec = tween(NAV_RAIL_ANIM_MS),
                            ) + fadeOut(tween(NAV_RAIL_ANIM_MS)),
                        ) {
                            // WindowInsets(0): статус-бар уже учтён Scaffold-ом выше.
                            NavigationRail(
                                modifier = Modifier.width(railWidth),
                                windowInsets = WindowInsets(0, 0, 0, 0),
                            ) {
                                // Ландшафт телефона: только иконки, плотно — подписи
                                // не влезают в узкий rail и съедают высоту. Планшет — как раньше.
                                if (!isPhoneLandscape) Spacer(Modifier.height(8.dp))
                                NAV_DESTINATIONS.forEach { dest ->
                                    NavigationRailItem(
                                        selected = backStack.lastOrNull() == dest.route,
                                        onClick = { onNavigate(dest.route) },
                                        modifier = Modifier
                                            .padding(vertical = if (isPhoneLandscape) 2.dp else 6.dp)
                                            .heightIn(
                                                min = if (isPhoneLandscape) 52.dp else TabletRailItemMinHeight,
                                            ),
                                        icon = {
                                            Icon(
                                                dest.icon,
                                                // Иконка без подписи — имя пункта в contentDescription.
                                                contentDescription = if (isPhoneLandscape) dest.label else null,
                                                modifier = Modifier.size(
                                                    if (isPhoneLandscape) 26.dp else TabletRailIconSize,
                                                ),
                                            )
                                        },
                                        label = if (isPhoneLandscape) {
                                            null
                                        } else {
                                            {
                                                Text(
                                                    dest.label,
                                                    style = MaterialTheme.typography.labelLarge,
                                                    maxLines = 1,
                                                )
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                } else {
                    NavDisplay(
                        backStack = backStack,
                        onBack = { backStack.removeLastOrNull() },
                        modifier = Modifier.fillMaxSize(),
                        entryProvider = entryProvider { appEntries(backStack, container) },
                    )
                }

                // Хэндл возврата панели: тонкая полупрозрачная полоска по центру снизу,
                // видна только когда панель скрыта. Тап — временный показ на 5 с.
                // На планшете поднимается над мини-плеером, чтобы тапы не конфликтовали.
                AnimatedVisibility(
                    visible = !navVisible,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = if (useRail && miniPlayerVisible) miniPlayerHeight else 0.dp),
                    enter = fadeIn(tween(300)),
                    exit = fadeOut(tween(300)),
                ) {
                    NavBarHandle(onClick = { handleTaps++ })
                }
            }
        }
    }

    // Полноэкранный плеер поверх навигации (под RingScreen, если звонок активен).
    if (showPlayerSheet) {
        FullPlayerSheet(
            container = container,
            state = playback,
            onDismiss = { showPlayerSheet = false },
        )
    }

    // Звонок — оверлей: NavBackStack / showPlayerSheet остаются в композиции,
    // после stop/snooze пользователь возвращается на ту же вкладку.
    if (ringing && currentSession != null) {
        val s = currentSession
        Box(Modifier.fillMaxSize().zIndex(1f)) {
            // Экран звонка всегда тёмный (AOD-дизайн, чёрный фон RingScreen):
            // в светлой теме приложения тёмные onBackground/onSurfaceVariant
            // были бы нечитаемы. Как в AlarmActivity.
            RadioRiseTheme(darkTheme = true, dynamicColors = false) {
                RingScreen(
                onStopped = {
                    // appScope: после TERMINAL composition оверлея уходит —
                    // rememberCoroutineScope на RingScreen отменил бы reconcile.
                    container.appScope.launch {
                        container.sessionController.stop(s.sessionId, UUID.randomUUID().toString())
                    }
                },
                onSnoozed = {
                    container.appScope.launch {
                        val next = container.sessionController.snooze(
                            s.sessionId,
                            UUID.randomUUID().toString(),
                        )
                        if (next != null) {
                            Toast.makeText(
                                context.applicationContext,
                                "Следующий сигнал в ${formatWallClock(next)}",
                                Toast.LENGTH_LONG,
                            ).show()
                        } else {
                            Toast.makeText(
                                context.applicationContext,
                                "Не удалось отложить",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                },
                uiState = ringUi,
                container = container,
                )
            }
        }
    }
}

/** Содержимое NavDisplay — одинаково для бар-а и rail-а. */
private fun EntryProviderScope<NavKey>.appEntries(
    backStack: NavBackStack<NavKey>,
    container: AppContainer,
) {
    entry<Routes.Alarms> {
        AlarmsScreen(
            container = container,
            onEdit = { id -> backStack.add(Routes.Editor(id)) },
            onCreate = { backStack.add(Routes.Editor(null)) },
        )
    }
    entry<Routes.Editor> { key ->
        AlarmEditorScreen(
            container = container,
            alarmId = key.alarmId,
            onDone = { backStack.removeLastOrNull() },
        )
    }
    entry<Routes.Radio> {
        RadioScreen(container = container)
    }
    entry<Routes.Settings> {
        SettingsScreen(container = container)
    }
}

/**
 * Мини-плеер (04.4, перенесён из RadioScreen — глобальный для всех вкладок):
 * что играет, состояние подключения и stop. Прогресса у live нет.
 * Тап по карточке (не по кнопкам) открывает полноэкранный плеер с любой вкладки.
 *
 * @param compact телефон в ландшафте: ультра-тонкая полоса 48 dp — название станции
 *   одной строкой (ellipsis) + Стоп 32 dp, без подзаголовка и отступов.
 * @param bottomGap нижний отступ для Tablet/rail-вёрстки, где плеер лежит в контенте.
 */
@Composable
private fun MiniPlayer(
    state: RadioPlayback.State,
    onStop: () -> Unit,
    onDismiss: () -> Unit,
    compact: Boolean = false,
    bottomGap: Dp = 0.dp,
    onOpen: () -> Unit = {},
) {
    if (compact) {
        // Ландшафт телефона: плоская полоса ровно 48 dp — без Card, рамок и теней
        // (они съедают высоту и выглядят как отдельная «карточка»). Название одной
        // строкой + Стоп 32 dp; фон surfaceContainerHigh отделяет полосу от списка.
        Surface(
            onClick = onOpen,
            modifier = Modifier.fillMaxWidth().padding(bottom = bottomGap),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    state.title ?: "Радио",
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (state.status == RadioPlayback.Status.ERROR) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Скрыть",
                        modifier = Modifier
                            .size(40.dp)
                            .clickable(onClick = onDismiss)
                            .padding(4.dp)
                            .size(32.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Icon(
                        Icons.Filled.Stop,
                        contentDescription = "Остановить радио",
                        tint = FabAccent,
                        modifier = Modifier
                            .size(40.dp)
                            .clickable(onClick = onStop)
                            .padding(4.dp)
                            .size(32.dp),
                    )
                }
            }
        }
        return
    }
    // Поднятый над списком: отступ сверху + рамка + лёгкая тень отделяют плеер от контента.
    Card(
        onClick = onOpen,
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = bottomGap)
            .then(if (compact) Modifier else Modifier.padding(top = 8.dp)),
        border = cardBorder(),
        elevation = CardDefaults.cardElevation(defaultElevation = 3.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .then(
                    if (compact) {
                        Modifier.height(56.dp).padding(horizontal = 12.dp)
                    } else {
                        Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                    },
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    state.title ?: "Радио",
                    style = MaterialTheme.typography.titleSmall, // 14 sp — и в compact-режиме
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    when (state.status) {
                        RadioPlayback.Status.CONNECTING -> "Подключение…"
                        RadioPlayback.Status.PLAYING -> "В эфире"
                        RadioPlayback.Status.ERROR -> "Ошибка подключения"
                        RadioPlayback.Status.IDLE -> ""
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.status == RadioPlayback.Status.ERROR) {
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Filled.Close, contentDescription = "Скрыть")
                }
            } else {
                IconButton(onClick = onStop) {
                    // Оранжевый акцент: стоп — главное действие баннера «В эфире».
                    Icon(Icons.Filled.Stop, contentDescription = "Остановить радио", tint = FabAccent)
                }
            }
        }
    }
}

/** Хэндл: невидимая зона тапа 48 dp (минимум Material для touch-target), внутри — полоска 48×4 dp. */
@Composable
private fun NavBarHandle(onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .width(48.dp)
                .height(4.dp)
                .background(
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                    RoundedCornerShape(2.dp),
                ),
        )
    }
}
