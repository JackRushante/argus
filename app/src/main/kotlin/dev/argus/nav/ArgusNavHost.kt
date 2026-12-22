package dev.argus.nav

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.argus.ui.components.ArgusNavigationBar
import dev.argus.ui.components.ArgusNavItem
import dev.argus.ui.components.NavBadge
import dev.argus.ui.theme.ArgusMono
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationManagerCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dev.argus.R
import dev.argus.automation.vm.ArgusAppViewModel
import dev.argus.automation.vm.AutomationDetailViewModel
import dev.argus.automation.vm.AutomationListViewModel
import dev.argus.automation.vm.ChatViewModel
import dev.argus.automation.vm.DetailEvent
import dev.argus.automation.vm.DryRunViewModel
import dev.argus.engine.dryrun.DryRunField
import dev.argus.automation.vm.ExecutionLogViewModel
import dev.argus.automation.vm.OnboardingEvent
import dev.argus.automation.vm.OnboardingViewModel
import dev.argus.automation.vm.SettingsViewModel
import dev.argus.automation.vm.SecretsEvent
import dev.argus.automation.vm.SecretsViewModel
import dev.argus.automation.vm.TemplateGalleryEvent
import dev.argus.automation.vm.TemplateGalleryViewModel
import dev.argus.automation.vm.ModesViewModel
import dev.argus.data.backup.RulesBackupFormat
import dev.argus.shizuku.ShizukuGatewayStatus
import dev.argus.ui.components.LocalShellPrivilege
import dev.argus.ui.components.shellPrivilegeOf
import dev.argus.ui.model.AutoBackupFrequencyUi
import dev.argus.ui.model.AutomationDetailCallbacks
import dev.argus.ui.model.AutomationListCallbacks
import dev.argus.ui.model.ChatCallbacks
import dev.argus.ui.model.DryRunCallbacks
import dev.argus.ui.model.PermanentGrantUi
import dev.argus.ui.model.ContactRow
import dev.argus.ui.model.ExecutionLogCallbacks
import dev.argus.ui.model.OnboardingCallbacks
import dev.argus.ui.model.SettingsCallbacks
import dev.argus.ui.model.ShizukuStatus
import dev.argus.ui.model.StatusFilter
import dev.argus.ui.model.StepKind
import dev.argus.ui.model.TemplateCategoryUi
import dev.argus.ui.model.SecretsCallbacks
import dev.argus.ui.model.TemplateGalleryCallbacks
import dev.argus.ui.presentation.ChatDictation
import dev.argus.ui.screens.AutomationDetailScreen
import dev.argus.ui.screens.AutomationListScreen
import dev.argus.ui.screens.ChatScreen
import dev.argus.ui.screens.DryRunScreen
import dev.argus.ui.screens.ExecutionLogScreen
import dev.argus.ui.screens.OnboardingScreen
import dev.argus.ui.screens.SettingsScreen
import dev.argus.ui.screens.SecretsScreen
import dev.argus.ui.screens.TemplateGalleryScreen
import dev.argus.ui.screens.ModesScreen
import dev.argus.ui.model.ModesCallbacks
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.time.LocalDate

private object Routes {
    const val CHAT = "chat"
    const val LIST = "list"
    const val LOG = "log"
    const val SETTINGS = "settings"
    const val DETAIL = "detail/{id}"
    const val ONBOARDING = "onboarding"
    const val TEMPLATES = "templates"
    const val MODES = "modes"
    const val SECRETS = "secrets"
    const val DRY_RUN = "dryRun/{id}"
    const val LOG_PATTERN = "$LOG?automationId={automationId}&automationName={automationName}"

    fun detail(id: String): String = "detail/${Uri.encode(id)}"

    fun dryRun(id: String): String = "dryRun/${Uri.encode(id)}"

    fun log(automationId: String, automationName: String): String =
        "$LOG?automationId=${Uri.encode(automationId)}&automationName=${Uri.encode(automationName)}"
}

private data class TopDestination(
    val route: String,
    @StringRes val labelRes: Int,
    val icon: ImageVector,
)

private val TopDestinations = listOf(
    TopDestination(Routes.CHAT, R.string.nav_chat, Icons.Rounded.ChatBubble),
    TopDestination(Routes.LIST, R.string.nav_automations, Icons.Rounded.Bolt),
    TopDestination(Routes.LOG, R.string.nav_log, Icons.Rounded.History),
    TopDestination(Routes.SETTINGS, R.string.nav_system, Icons.Rounded.Tune),
)
private val TopLevelRoutes = TopDestinations.mapTo(hashSetOf()) { it.route }

@Composable
fun ArgusNavHost() {
    val context = LocalContext.current
    val systemSettingUnavailable = stringResource(R.string.system_setting_unavailable)
    val backupPickerUnavailable = stringResource(R.string.backup_picker_unavailable)
    val shareCopied = stringResource(R.string.share_copied)
    val shareClipLabel = stringResource(R.string.share_clip_label)
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val appViewModel: ArgusAppViewModel = hiltViewModel()
    val chatViewModel: ChatViewModel = hiltViewModel()
    val listViewModel: AutomationListViewModel = hiltViewModel()
    val settingsViewModel: SettingsViewModel = hiltViewModel()

    val onboardingCompleted by appViewModel.onboardingCompleted.collectAsStateWithLifecycle()
    val chatState by chatViewModel.state.collectAsStateWithLifecycle()
    val listState by listViewModel.state.collectAsStateWithLifecycle()
    val settingsState by settingsViewModel.state.collectAsStateWithLifecycle()

    var showContactEditor by rememberSaveable { mutableStateOf(false) }
    var showContactPicker by rememberSaveable { mutableStateOf(false) }
    val backStackEntry by navController.currentBackStackEntryAsState()
    val destinationRoute = backStackEntry?.destination?.route
    val currentBaseRoute = destinationRoute?.substringBefore('?')?.substringBefore('/')
    val showBottomBar = onboardingCompleted && currentBaseRoute in TopLevelRoutes
    LaunchedEffect(onboardingCompleted, destinationRoute) {
        if (!onboardingCompleted && destinationRoute != null &&
            currentBaseRoute != Routes.ONBOARDING
        ) {
            navController.navigate(Routes.ONBOARDING) {
                popUpTo(navController.graph.findStartDestination().id) { inclusive = true }
                launchSingleTop = true
            }
        }
    }
    var unreadChat by rememberSaveable { mutableStateOf(false) }
    var observedChatItems by rememberSaveable { mutableIntStateOf(chatState.items.size) }
    LaunchedEffect(chatState.items.size, currentBaseRoute) {
        when {
            currentBaseRoute == Routes.CHAT -> unreadChat = false
            chatState.items.size > observedChatItems -> unreadChat = true
        }
        observedChatItems = chatState.items.size
    }

    val showMessage: (String) -> Unit = { text ->
        scope.launch {
            snackbarHostState.showSnackbar(text, duration = SnackbarDuration.Short)
        }
    }
    val openIntent: (Intent) -> Unit = { intent ->
        runCatching {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { showMessage(systemSettingUnavailable) }
    }
    var permissionRefresh by remember { mutableIntStateOf(0) }
    val openAppDetailsSettings = {
        openIntent(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}"),
            ),
        )
    }
    val afterPermissionResult = {
        permissionRefresh += 1
        settingsViewModel.refresh()
    }
    // B33: dopo due rifiuti Android non mostra più la richiesta; i richiedenti sotto portano
    // allora alle impostazioni dell'app con un messaggio, invece di restare muti.
    val requestNotificationPermission = rememberPermissionRequester(
        onResult = afterPermissionResult,
        openAppSettings = openAppDetailsSettings,
        showMessage = showMessage,
    )
    // Telefonia (P2-2): chiamate chiede anche READ_CALL_LOG, senza cui il broadcast
    // PHONE_STATE non porta il numero e le regole "chiamata da X" non possono matchare.
    val requestTelephonyPermissions = rememberPermissionRequester(
        onResult = afterPermissionResult,
        openAppSettings = openAppDetailsSettings,
        showMessage = showMessage,
    )
    val requestBluetoothPermission = rememberPermissionRequester(
        onResult = afterPermissionResult,
        openAppSettings = openAppDetailsSettings,
        showMessage = showMessage,
    )
    // 0.8: outgoing SMS and calls, contacts (screening of unknown callers only): asked only from the System health row.
    val requestOutgoingTelephonyPermission = rememberPermissionRequester(
        onResult = afterPermissionResult,
        openAppSettings = openAppDetailsSettings,
        showMessage = showMessage,
    )
    // 0.8: READ_CALENDAR, chiesto solo dalla riga «Regole del calendario» per le regole che lo usano.
    val requestCalendarPermission = rememberPermissionRequester(
        onResult = afterPermissionResult,
        openAppSettings = openAppDetailsSettings,
        showMessage = showMessage,
    )
    // 0.8: il ruolo «filtro chiamate» si chiede col dialogo di sistema di RoleManager.
    val requestRoleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { afterPermissionResult() }
    val requestCallScreeningRole = {
        val roles = context.getSystemService(RoleManager::class.java)
        val requested = roles != null &&
            roles.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING) &&
            !roles.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) &&
            runCatching {
                requestRoleLauncher.launch(roles.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING))
            }.isSuccess
        if (!requested) afterPermissionResult()
    }
    val requestNotificationAccess = {
        val runtimePermissionMissing = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        if (runtimePermissionMissing) {
            requestNotificationPermission(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        } else if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            openIntent(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
            )
        } else {
            permissionRefresh += 1
            settingsViewModel.refresh()
        }
    }
    val openBatterySettings = {
        // Richiesta package-specific consentita solo da gesto utente (app personale sideloaded);
        // se il dialogo diretto non è disponibile si ripiega sulla lista di sistema.
        val exempt = runCatching {
            context.getSystemService(PowerManager::class.java)
                .isIgnoringBatteryOptimizations(context.packageName)
        }.getOrDefault(false)
        val direct = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val opened = !exempt && runCatching { context.startActivity(direct) }.isSuccess
        if (!opened) {
            openIntent(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        Unit
    }
    val openNotificationListenerSettings = {
        openIntent(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }
    val openLocationSettings = openAppDetailsSettings
    val locationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        permissionRefresh += 1
        openLocationSettings()
    }
    val requestLocationAccess = {
        val foregroundGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        if (foregroundGranted) {
            openLocationSettings()
        } else {
            locationPermission.launch(
                arrayOf(
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                ),
            )
        }
    }
    // Backup delle regole (0.4.0, F1): il file lo sceglie l'utente con il Storage Access Framework,
    // senza alcun permesso. L'opzione «togli posizioni e contatti» viaggia da «Esporta» al risultato.
    var backupStripPersonalData by rememberSaveable { mutableStateOf(false) }
    val exportRulesFile = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(RulesBackupFormat.MIME_TYPE),
    ) { uri -> settingsViewModel.exportRules(uri, backupStripPersonalData) }
    val importRulesFile = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> settingsViewModel.importRules(uri) }
    // Backup automatico (0.7.2): la cartella la sceglie l'utente; il permesso persistente lo prende il VM.
    val chooseAutoBackupFolder = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri -> settingsViewModel.chooseAutoBackupFolder(uri) }
    // Dettatura nella chat (0.7.2): il testo riconosciuto si accoda al campo, mai inviato da solo.
    val dictationUnavailable = stringResource(R.string.dictation_unavailable)
    val dictation = rememberSpeechDictation(
        onRecognised = { text ->
            chatViewModel.onInputChange(ChatDictation.merge(chatViewModel.state.value.input, text))
        },
        onUnavailable = { showMessage(dictationUnavailable) },
    )
    val openShizukuDownload = {
        openIntent(Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_DOWNLOAD_URL)))
    }
    val openShizukuManager = {
        // Evita getLaunchIntentForPackage(): la package visibility di Android 11+ può nascondere
        // Shizuku pur essendo installato. Proviamo direttamente un selector limitato al package.
        val launch = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(SHIZUKU_PACKAGE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val opened = runCatching { context.startActivity(launch) }.isSuccess
        if (!opened) openShizukuDownload()
    }

    fun switchTop(route: String) {
        if (route == Routes.CHAT) unreadChat = false
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            // Il Log aperto dalla barra mostra sempre il log completo: lo stato salvato potrebbe
            // essere quello filtrato su una regola, arrivato dal Dettaglio.
            restoreState = '?' !in route && route != Routes.LOG
        }
    }

    // 0.7.2: tocco di un avviso di salute, passato dal trampolino non esportato dentro il processo (mai
    // dall'intent di MainActivity). Resta in attesa finché l'onboarding non è concluso.
    val healthAlertLink by HealthAlertNavigation.requests.collectAsStateWithLifecycle()
    LaunchedEffect(healthAlertLink, onboardingCompleted) {
        val link = healthAlertLink ?: return@LaunchedEffect
        if (!onboardingCompleted) return@LaunchedEffect
        when (link) {
            is AppDeepLink.Rule -> {
                val top = navController.currentBackStackEntry
                val openRule = top?.arguments?.getString("id").takeIf { top?.destination?.route == Routes.DETAIL }
                when (detailNavigation(openRule, link.id)) {
                    DetailNavigation.STAY -> Unit
                    // Il ViewModel del Dettaglio legge l'id una volta sola: per un'altra regola serve una
                    // destinazione nuova, non `launchSingleTop` su quella aperta.
                    DetailNavigation.REPLACE -> navController.navigate(Routes.detail(link.id)) {
                        popUpTo(Routes.DETAIL) { inclusive = true }
                    }
                    DetailNavigation.OPEN -> navController.navigate(Routes.detail(link.id))
                }
            }
            AppDeepLink.System -> switchTop(Routes.SETTINGS)
        }
        HealthAlertNavigation.consume(link)
    }

    MessageEffect(listViewModel.messages, snackbarHostState)
    MessageEffect(settingsViewModel.messages, snackbarHostState)

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            if (showBottomBar) {
                ArgusBottomBar(
                    currentRoute = currentBaseRoute,
                    pendingCount = listState.pendingCount,
                    needsReviewCount = listState.needsReviewCount,
                    chatUnread = unreadChat,
                    onSelect = ::switchTop,
                )
            }
        },
    ) { innerPadding ->
        // Con quali privilegi girano i comandi shell (Shizuku come root o come shell): lo leggono
        // i blocchi comando di Chat, Approvazione e Dettaglio.
        CompositionLocalProvider(
            LocalShellPrivilege provides shellPrivilegeOf(settingsState.shizukuRunsAsRoot),
        ) {
            NavHost(
                navController = navController,
                startDestination = if (onboardingCompleted) Routes.CHAT else Routes.ONBOARDING,
                // consumeWindowInsets evita il doppio conteggio bottom-bar+IME: a tastiera aperta
                // il contenuto (campo chat incluso) si solleva esattamente dell'altezza dell'IME.
                modifier = Modifier
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
                    .imePadding(),
            ) {
                composable(Routes.CHAT) {
                    ChatScreen(
                        state = chatState.copy(dictationAvailable = dictation.available),
                        callbacks = object : ChatCallbacks {
                            override fun onInputChange(text: String) = chatViewModel.onInputChange(text)
                            override fun onSend() = chatViewModel.onSend()
                            override fun onCancelPending() = chatViewModel.onCancelPending()
                            override fun onOpenDraft(draftId: String) {
                                navController.navigate(Routes.detail(draftId))
                            }
                            override fun onRetry() = chatViewModel.onRetry()
                            override fun onClearConversation() = chatViewModel.onClearConversation()
                            override fun onCheckConnection() = chatViewModel.refreshHealth()
                            override fun onOpenSystem() = switchTop(Routes.SETTINGS)
                            override fun onCopyRawResponse() = chatViewModel.onCopyRawResponse()
                            override fun onDictate() = dictation.launch()
                        },
                        modifier = Modifier.testTag("screen_chat"),
                    )
                }

                composable(Routes.LIST) {
                    AutomationListScreen(
                        state = listState,
                        callbacks = object : AutomationListCallbacks {
                            override fun onOpen(id: String) {
                                navController.navigate(Routes.detail(id))
                            }
                            override fun onToggleEnabled(id: String, enabled: Boolean) {
                                listViewModel.onToggleEnabled(id, enabled)
                            }
                            override fun onFilter(f: StatusFilter) = listViewModel.onFilter(f)
                            override fun onEmptyCta() = switchTop(Routes.CHAT)
                            override fun onBannerTap() = switchTop(Routes.SETTINGS)
                            override fun onResumeAutomations() = listViewModel.onResumeAutomations()
                            override fun onOpenLog() = switchTop(Routes.LOG)
                            override fun onOpenTemplates() {
                                navController.navigate(Routes.TEMPLATES) { launchSingleTop = true }
                            }
                            override fun onSelectLabel(label: String?) = listViewModel.onSelectLabel(label)
                            override fun onSetLabelPaused(label: String, paused: Boolean) =
                                listViewModel.onSetLabelPaused(label, paused)
                        },
                        modifier = Modifier.testTag("screen_list"),
                    )
                }

                // 0.7.2: galleria dei modelli. Ogni modello entra come bozza importata e si apre l'approvazione.
                composable(Routes.TEMPLATES) {
                    val viewModel: TemplateGalleryViewModel = hiltViewModel()
                    val state by viewModel.state.collectAsStateWithLifecycle()
                    val importTemplateFile = rememberLauncherForActivityResult(
                        ActivityResultContracts.OpenDocument(),
                    ) { uri -> viewModel.onImportFile(uri) }
                    LaunchedEffect(viewModel) {
                        viewModel.events.collect { event ->
                            when (event) {
                                is TemplateGalleryEvent.Message -> showMessage(event.text)
                                is TemplateGalleryEvent.OpenDraft -> navController.navigate(Routes.detail(event.draftId))
                                TemplateGalleryEvent.OpenList -> switchTop(Routes.LIST)
                            }
                        }
                    }
                    TemplateGalleryScreen(
                        state = state,
                        callbacks = object : TemplateGalleryCallbacks {
                            override fun onBack() {
                                navController.popBackStack()
                            }
                            override fun onFilter(category: TemplateCategoryUi?) = viewModel.onFilter(category)
                            override fun onUseTemplate(id: String) = viewModel.onUseTemplate(id)
                            override fun onImportFile() {
                                runCatching {
                                    importTemplateFile.launch(
                                        arrayOf(RulesBackupFormat.MIME_TYPE, "text/plain", "application/octet-stream"),
                                    )
                                }.onFailure { showMessage(backupPickerUnavailable) }
                            }
                            override fun onImportTextChange(text: String) = viewModel.onImportTextChange(text)
                            override fun onImportText(text: String) = viewModel.onImportText(text)
                        },
                        modifier = Modifier.testTag("screen_templates"),
                    )
                }

                // 0.8: System › Modes (modalità e variabili salvate).
                composable(Routes.MODES) {
                    val viewModel: ModesViewModel = hiltViewModel()
                    val state by viewModel.state.collectAsStateWithLifecycle()
                    LaunchedEffect(viewModel) { viewModel.messages.collect { showMessage(it) } }
                    ModesScreen(
                        state = state,
                        callbacks = object : ModesCallbacks {
                            override fun onBack() {
                                navController.popBackStack()
                            }
                            override fun onSwitchMode(name: String) = viewModel.onSwitchMode(name)
                            override fun onAddMode(name: String) = viewModel.onAddMode(name)
                            override fun onRenameMode(from: String, to: String) = viewModel.onRenameMode(from, to)
                            override fun onDeleteMode(name: String) = viewModel.onDeleteMode(name)
                            override fun onEditValue(key: String, value: String) = viewModel.onEditValue(key, value)
                            override fun onDeleteValue(key: String) = viewModel.onDeleteValue(key)
                        },
                        modifier = Modifier.testTag("screen_modes"),
                    )
                }

                // 0.8: System › Secrets. Nomi e conteggi soltanto: un valore va dal foglio alla cassaforte.
                composable(Routes.SECRETS) {
                    val viewModel: SecretsViewModel = hiltViewModel()
                    val state by viewModel.state.collectAsStateWithLifecycle()
                    LaunchedEffect(viewModel) {
                        viewModel.events.collect { event ->
                            when (event) {
                                is SecretsEvent.Message -> showMessage(event.text)
                            }
                        }
                    }
                    SecretsScreen(
                        state = state,
                        callbacks = object : SecretsCallbacks {
                            override fun onBack() {
                                navController.popBackStack()
                            }
                            override fun onSave(name: String, value: String) = viewModel.onSave(name, value)
                            override fun onDelete(name: String) = viewModel.onDelete(name)
                        },
                        modifier = Modifier.testTag("screen_secrets"),
                    )
                }

                composable(
                    route = Routes.LOG_PATTERN,
                    arguments = listOf(
                        navArgument("automationId") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                        navArgument("automationName") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                    ),
                ) { logEntry ->
                    val viewModel: ExecutionLogViewModel = hiltViewModel()
                    val state by viewModel.state.collectAsStateWithLifecycle()
                    MessageEffect(viewModel.messages, snackbarHostState)
                    // Il filtro su una regola esiste solo se la destinazione lo porta negli argomenti
                    // (si arriva dal Dettaglio): riaprire il Log da qui con argomenti vuoti lo toglie.
                    val routeAutomationId = logEntry.arguments?.getString("automationId")
                    val routeAutomationName = logEntry.arguments?.getString("automationName")
                    LaunchedEffect(routeAutomationId, routeAutomationName) {
                        viewModel.onRouteArguments(routeAutomationId, routeAutomationName)
                    }
                    // Esporta: il testo (senza dati personali) si condivide con il foglio di Android.
                    LaunchedEffect(viewModel) {
                        viewModel.exports.collect { text ->
                            val send = Intent(Intent.ACTION_SEND)
                                .setType("text/plain")
                                .putExtra(Intent.EXTRA_TEXT, text)
                            val chooser = Intent.createChooser(send, null)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { context.startActivity(chooser) }
                        }
                    }
                    ExecutionLogScreen(
                        state = state,
                        callbacks = object : ExecutionLogCallbacks {
                            override fun onExpand(id: String) = viewModel.onExpand(id)
                            override fun onClearFilter() = viewModel.onClearFilter()
                            override fun onOpenAutomation(id: String) {
                                navController.navigate(Routes.detail(id))
                            }
                            override fun onSendNow(logId: String) = viewModel.onSendNow(logId)
                            override fun onMarkSent(logId: String) = viewModel.onMarkSent(logId)
                            override fun onSetRetention(days: Int) = viewModel.onSetRetention(days)
                            override fun onClearLog() = viewModel.onClearLog()
                            override fun onExport() = viewModel.onExport()
                        },
                        modifier = Modifier.testTag("screen_log"),
                    )
                }

                composable(Routes.SETTINGS) {
                    RefreshOnResume(settingsViewModel::refresh)
                    // Schermata di sistema visibile: con Shizuku autorizzato e identità ignota la sonda
                    // collega il servizio una volta per sapere se gira come root.
                    RefreshOnResume(settingsViewModel::onSystemVisible)
                    LaunchedEffect(permissionRefresh) { settingsViewModel.refresh() }
                    SettingsScreen(
                        state = settingsState,
                        callbacks = object : SettingsCallbacks {
                            override fun onEditBridgeUrl(url: String) = Unit
                            override fun onSaveBridge(url: String, bearerToken: String?) {
                                settingsViewModel.saveBridge(url, bearerToken)
                            }
                            override fun onTestConnection() = settingsViewModel.testConnection()
                            override fun onOpenShizukuFix() {
                                when (shizukuFixFor(settingsState.shizuku)) {
                                    ShizukuFix.REQUEST_PERMISSION ->
                                        settingsViewModel.requestShizukuPermission()
                                    ShizukuFix.OPEN_DOWNLOAD -> openShizukuDownload()
                                    ShizukuFix.OPEN_MANAGER -> openShizukuManager()
                                }
                            }
                            override fun onOpenBatteryFix() {
                                openBatterySettings()
                            }
                            override fun onOpenExactAlarmFix() {
                                // «Sveglie e promemoria» è la sola via per concedere le sveglie esatte (Android 12+);
                                // se la schermata non si apre si ripiega sulle impostazioni dell'app.
                                val opened = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                                    runCatching {
                                        context.startActivity(
                                            Intent(
                                                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                                Uri.parse("package:${context.packageName}"),
                                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
                                    }.isSuccess
                                if (!opened) openAppDetailsSettings()
                            }
                            override fun onOpenWriteSettingsFix() {
                                // «Modifica impostazioni di sistema» (0.4.1): permesso speciale che si concede solo
                                // da questa schermata; se non si apre si ripiega sulle impostazioni dell'app.
                                val opened = runCatching {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_MANAGE_WRITE_SETTINGS,
                                            Uri.parse("package:${context.packageName}"),
                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                }.isSuccess
                                if (!opened) openAppDetailsSettings()
                            }
                            override fun onOpenUsageAccessFix() {
                                // «Accesso ai dati di utilizzo» (0.5.1, regole app aperta/chiusa): si concede solo da
                                // questa schermata di sistema (o con Shizuku/root da «Concedi i permessi permanenti»).
                                // Prima la pagina di Argus, poi l'elenco generale; se nulla si apre, i dettagli app.
                                val opened = listOf(
                                    Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:${context.packageName}")),
                                    Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS),
                                ).any { intent ->
                                    runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                                        .isSuccess
                                }
                                if (!opened) openAppDetailsSettings()
                            }
                            override fun onOpenAccessibilityFix() {
                                // Impostazioni di Accessibilità (0.5.1): l'utente accende Argus dall'elenco; da
                                // Android 13 un APK fuori dagli store può chiedere prima «Consenti impostazioni
                                // con restrizioni» nelle info dell'app. Se non si apre, ripiego sulle info dell'app.
                                val opened = runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                }.isSuccess
                                if (!opened) openAppDetailsSettings()
                            }
                            override fun onOpenNotificationAccessFix() = requestNotificationAccess()
                            override fun onOpenNotificationListenerFix() {
                                openNotificationListenerSettings()
                            }
                            override fun onOpenLocationFix() = requestLocationAccess()
                            override fun onRequestSmsPermission() {
                                requestTelephonyPermissions(arrayOf(Manifest.permission.RECEIVE_SMS))
                            }
                            override fun onRequestCallPermissions() {
                                requestTelephonyPermissions(
                                    arrayOf(
                                        Manifest.permission.READ_PHONE_STATE,
                                        Manifest.permission.READ_CALL_LOG,
                                    ),
                                )
                            }
                            override fun onRequestBluetoothPermission() {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    requestBluetoothPermission(arrayOf(Manifest.permission.BLUETOOTH_CONNECT))
                                } else {
                                    permissionRefresh += 1
                                    settingsViewModel.refresh()
                                }
                            }
                            override fun onRequestSendSmsPermission() {
                                requestOutgoingTelephonyPermission(arrayOf(Manifest.permission.SEND_SMS))
                            }
                            override fun onRequestCallPhonePermission() {
                                requestOutgoingTelephonyPermission(arrayOf(Manifest.permission.CALL_PHONE))
                            }
                            override fun onRequestCallScreeningRole() = requestCallScreeningRole()
                            override fun onRequestContactsPermission() {
                                requestOutgoingTelephonyPermission(arrayOf(Manifest.permission.READ_CONTACTS))
                            }
                            override fun onRequestCalendarPermission() {
                                requestCalendarPermission(arrayOf(Manifest.permission.READ_CALENDAR))
                            }
                            override fun onRemoveContact(conversationId: String) {
                                settingsViewModel.removeContact(conversationId)
                            }
                            override fun onAddContact() {
                                showContactPicker = true
                            }
                            override fun onAddObservedContact(contact: ContactRow) {
                                settingsViewModel.addContact(
                                    contact.displayName,
                                    contact.conversationId,
                                )
                                showContactPicker = false
                            }
                            override fun onBudgetChange(maxPerHour: Int) {
                                settingsViewModel.onBudgetChange(maxPerHour)
                            }
                            override fun onBudgetDayChange(maxPerDay: Int) {
                                settingsViewModel.onBudgetDayChange(maxPerDay)
                            }
                            override fun onBudgetMonthlyCostChange(maxCostMonthMicros: Long) {
                                settingsViewModel.onBudgetMonthlyCostChange(maxCostMonthMicros)
                            }
                            override fun onBudgetMonthlyTokensChange(maxTokensPerMonth: Long) {
                                settingsViewModel.onBudgetMonthlyTokensChange(maxTokensPerMonth)
                            }
                            override fun onSaveBudgetLimits(
                                maxPerHour: Int,
                                maxPerDay: Int,
                                maxCostMonthMicros: Long,
                                maxTokensMonth: Long,
                            ) {
                                settingsViewModel.onSaveBudgetLimits(
                                    maxPerHour,
                                    maxPerDay,
                                    maxCostMonthMicros,
                                    maxTokensMonth,
                                )
                            }
                            override fun onExportRules(stripPersonalData: Boolean) {
                                backupStripPersonalData = stripPersonalData
                                runCatching {
                                    exportRulesFile.launch(RulesBackupFormat.defaultFileName(LocalDate.now()))
                                }.onFailure { showMessage(backupPickerUnavailable) }
                            }
                            override fun onImportRules() {
                                runCatching {
                                    importRulesFile.launch(
                                        arrayOf(RulesBackupFormat.MIME_TYPE, "text/plain", "application/octet-stream"),
                                    )
                                }.onFailure { showMessage(backupPickerUnavailable) }
                            }
                            override fun onImportTextChange(text: String) = settingsViewModel.onImportTextChange(text)
                            override fun onImportText(text: String) = settingsViewModel.importText(text)
                            override fun onDismissBackupResult() = settingsViewModel.dismissBackupResult()
                            override fun onOpenImportedRules() {
                                settingsViewModel.dismissBackupResult()
                                switchTop(Routes.LIST)
                            }
                            override fun onSubmitImportPassphrase(passphrase: String) =
                                settingsViewModel.submitImportPassphrase(passphrase)
                            override fun onSetAutoBackupEnabled(enabled: Boolean) =
                                settingsViewModel.setAutoBackupEnabled(enabled)
                            override fun onChooseAutoBackupFolder() {
                                runCatching { chooseAutoBackupFolder.launch(null) }
                                    .onFailure { showMessage(backupPickerUnavailable) }
                            }
                            override fun onSetAutoBackupFrequency(frequency: AutoBackupFrequencyUi) =
                                settingsViewModel.setAutoBackupFrequency(frequency)
                            override fun onSetAutoBackupPassphrase(passphrase: String) =
                                settingsViewModel.setAutoBackupPassphrase(passphrase)
                            override fun onRunAutoBackupNow() = settingsViewModel.runAutoBackupNow()
                            override fun onSetAutomationsPaused(paused: Boolean) =
                                settingsViewModel.setAutomationsPaused(paused)
                            override fun onOpenModes() {
                                navController.navigate(Routes.MODES) { launchSingleTop = true }
                            }
                            override fun onSetHealthAlertsEnabled(enabled: Boolean) =
                                settingsViewModel.setHealthAlertsEnabled(enabled)
                            override fun onSetResponseTimeout(minutes: Int) =
                                settingsViewModel.setResponseTimeout(minutes)
                            override fun onSetRootEnabled(enabled: Boolean) =
                                settingsViewModel.setRootEnabled(enabled)
                            override fun onGrantPermanent(grants: Set<PermanentGrantUi>) =
                                settingsViewModel.grantPermanent(grants)
                            override fun onRevokePrivacy() = settingsViewModel.revokePrivacy()
                            override fun onRerunOnboarding() {
                                navController.navigate(Routes.ONBOARDING)
                            }
                            override fun onOpenSecrets() {
                                navController.navigate(Routes.SECRETS) { launchSingleTop = true }
                            }
                            override fun onSelectProvider(providerId: String) =
                                settingsViewModel.selectProvider(providerId)
                            override fun onSaveProviderConfig(
                                providerId: String,
                                baseUrl: String?,
                                model: String?,
                                apiKey: String?,
                                reasoningEffort: String?,
                            ) = settingsViewModel.saveProviderConfig(
                                providerId, baseUrl, model, apiKey, reasoningEffort,
                            )
                            override fun onRemoveProviderKey(providerId: String) =
                                settingsViewModel.removeProviderKey(providerId)
                        },
                        modifier = Modifier.testTag("screen_settings"),
                    )
                }

                composable(
                    route = Routes.DETAIL,
                    arguments = listOf(navArgument("id") { type = NavType.StringType }),
                ) {
                    val viewModel: AutomationDetailViewModel = hiltViewModel()
                    val state by viewModel.state.collectAsStateWithLifecycle()
                    // 0.7.2, «Condividi» → «Salva file»: lo stesso selettore di documenti dell'export.
                    var shareStripForFile by rememberSaveable { mutableStateOf(true) }
                    val saveShareFile = rememberLauncherForActivityResult(
                        ActivityResultContracts.CreateDocument(RulesBackupFormat.MIME_TYPE),
                    ) { uri -> viewModel.onSaveShareFile(uri, shareStripForFile) }
                    LaunchedEffect(viewModel) {
                        viewModel.events.collect { event ->
                            when (event) {
                                is DetailEvent.Close -> {
                                    navController.popBackStack()
                                    showMessage(event.message)
                                }
                                is DetailEvent.Message -> showMessage(event.text)
                                // 0.7.0: «Cambia app» su una regola armata apre l'approvazione della bozza di modifica.
                                is DetailEvent.OpenDetail -> navController.navigate(Routes.detail(event.id))
                                is DetailEvent.OpenChat -> {
                                    chatViewModel.prefillEdit(
                                        text = event.prompt,
                                        automationId = event.automationId,
                                        automationFingerprint = event.automationFingerprint,
                                        draftId = event.draftId,
                                        draftRevision = event.draftRevision,
                                        baseDraft = event.baseDraft,
                                    )
                                    switchTop(Routes.CHAT)
                                }
                            }
                        }
                    }
                    when {
                        state.loading -> LoadingScreen()
                        state.missing || state.detail == null -> MissingDetailScreen {
                            navController.popBackStack()
                        }
                        else -> {
                            val detail = requireNotNull(state.detail)
                            AutomationDetailScreen(
                                state = detail,
                                callbacks = object : AutomationDetailCallbacks {
                                    override fun onArm() = viewModel.onArm()
                                    override fun onReject() = viewModel.onReject()
                                    override fun onSetEnabled(enabled: Boolean) {
                                        viewModel.onSetEnabled(enabled)
                                    }
                                    override fun onDelete() = viewModel.onDelete()
                                    override fun onAskEdit() = viewModel.onAskEdit()
                                    override fun onRunNow() = viewModel.onRunNow()
                                    override fun onAddToHome() = viewModel.onAddToHome()
                                    override fun onUseInTile() = viewModel.onUseInTile()
                                    override fun onDiagnose() = viewModel.onDiagnose()
                                    // Come la barra in basso: cambia scheda, conservando lo stato salvato.
                                    override fun onOpenSystem() = switchTop(Routes.SETTINGS)
                                    // 0.7.0: banner salute del Dettaglio, tappabile verso le impostazioni come quello della Lista.
                                    override fun onBannerTap() = switchTop(Routes.SETTINGS)
                                    override fun onLoadAppChoices() = viewModel.onLoadAppChoices()
                                    override fun onChangeApp(slot: Int, packageName: String) =
                                        viewModel.onChangeApp(slot, packageName)
                                    override fun onUseOtpCopy() = viewModel.onUseOtpCopy()
                                    override fun onAddLabel(label: String) = viewModel.onAddLabel(label)
                                    override fun onRemoveLabel(label: String) = viewModel.onRemoveLabel(label)
                                    // 0.8: active before the first unlock (organisation, no new approval).
                                    override fun onSetBeforeUnlock(enabled: Boolean) =
                                        viewModel.onSetBeforeUnlock(enabled)
                                    override fun onOpenFullLog() {
                                        state.automationId?.let {
                                            switchTop(Routes.log(it, detail.name))
                                        }
                                    }
                                    override fun onBack() {
                                        navController.popBackStack()
                                    }
                                    // 0.7.2: «Condividi regola».
                                    override fun onShare() = viewModel.onShare()
                                    override fun onDismissShare() = viewModel.onDismissShare()
                                    override fun onShareAsText(stripPersonalData: Boolean) {
                                        val text = viewModel.shareText(stripPersonalData) ?: return
                                        val send = Intent(Intent.ACTION_SEND)
                                            .setType("text/plain")
                                            .putExtra(Intent.EXTRA_SUBJECT, detail.name)
                                            .putExtra(Intent.EXTRA_TEXT, text)
                                        runCatching {
                                            context.startActivity(
                                                Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                            )
                                        }.onFailure { showMessage(systemSettingUnavailable) }
                                    }
                                    override fun onSaveShareFile(stripPersonalData: Boolean) {
                                        val name = viewModel.shareFileName() ?: return
                                        shareStripForFile = stripPersonalData
                                        runCatching { saveShareFile.launch(name) }
                                            .onFailure { showMessage(backupPickerUnavailable) }
                                    }
                                    // 0.8: dry run of this rule (or draft); nothing is executed.
                                    override fun onDryRun() {
                                        navController.navigate(Routes.dryRun(detail.id)) { launchSingleTop = true }
                                    }
                                    override fun onCopyShare(stripPersonalData: Boolean) {
                                        val text = viewModel.shareText(stripPersonalData) ?: return
                                        if (copySharedRule(context, shareClipLabel, text, sensitive = !stripPersonalData)) {
                                            // Da Android 13 il sistema conferma da sé la copia.
                                            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) showMessage(shareCopied)
                                        } else {
                                            showMessage(systemSettingUnavailable)
                                        }
                                    }
                                },
                                modifier = Modifier.testTag("screen_detail"),
                            )
                        }
                    }
                }

                // 0.8: dry run. Sample event and answers live only in the view model's memory.
                composable(
                    route = Routes.DRY_RUN,
                    arguments = listOf(navArgument("id") { type = NavType.StringType }),
                ) {
                    val viewModel: DryRunViewModel = hiltViewModel()
                    val state by viewModel.state.collectAsStateWithLifecycle()
                    DryRunScreen(
                        state = state,
                        callbacks = object : DryRunCallbacks {
                            override fun onBack() {
                                navController.popBackStack()
                            }
                            override fun onFieldChange(field: DryRunField, value: String) =
                                viewModel.onFieldChange(field, value)
                            override fun onVerifiedScanChange(verified: Boolean) = viewModel.onVerifiedScanChange(verified)
                            override fun onSimulateEndChange(end: Boolean) = viewModel.onSimulateEndChange(end)
                            override fun onRun() = viewModel.onRun()
                            override fun onAnswer(key: String, value: String) = viewModel.onAnswer(key, value)
                            override fun onNoAnswer(key: String) = viewModel.onNoAnswer(key)
                        },
                        modifier = Modifier.testTag("screen_dry_run"),
                    )
                }

                composable(Routes.ONBOARDING) {
                    val viewModel: OnboardingViewModel = hiltViewModel()
                    val state by viewModel.state.collectAsStateWithLifecycle()
                    RefreshOnResume(viewModel::refresh)
                    LaunchedEffect(permissionRefresh) { viewModel.refresh() }
                    BackHandler { viewModel.onBack() }
                    LaunchedEffect(viewModel) {
                        viewModel.events.collect { event ->
                            when (event) {
                                is OnboardingEvent.Message -> showMessage(event.text)
                                OnboardingEvent.Close, OnboardingEvent.Complete -> {
                                    if (!navController.popBackStack()) {
                                        navController.navigate(Routes.CHAT) {
                                            popUpTo(Routes.ONBOARDING) { inclusive = true }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    OnboardingScreen(
                        state = state,
                        callbacks = object : OnboardingCallbacks {
                            override fun onStepCta(kind: StepKind) {
                                when (kind) {
                                    StepKind.WELCOME_PRIVACY -> viewModel.acceptPrivacy()
                                    StepKind.BRAIN_CONFIG -> Unit // Il dialog è gestito dallo schermo.
                                    StepKind.SHIZUKU -> {
                                        when (shizukuFixFor(viewModel.currentShizukuStatus())) {
                                            ShizukuFix.REQUEST_PERMISSION ->
                                                viewModel.requestShizukuPermission()
                                            ShizukuFix.OPEN_DOWNLOAD -> openShizukuDownload()
                                            ShizukuFix.OPEN_MANAGER -> openShizukuManager()
                                        }
                                    }
                                    StepKind.NOTIFICATION_ACCESS -> {
                                        // Ordine delle CTA: prima il permesso di pubblicazione,
                                        // poi l'accesso listener per lettura/reply WhatsApp.
                                        val canPost = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                                            ContextCompat.checkSelfPermission(
                                                context,
                                                Manifest.permission.POST_NOTIFICATIONS,
                                            ) == PackageManager.PERMISSION_GRANTED
                                        if (!canPost ||
                                            !NotificationManagerCompat.from(context).areNotificationsEnabled()
                                        ) {
                                            requestNotificationAccess()
                                        } else {
                                            openNotificationListenerSettings()
                                        }
                                    }
                                    StepKind.BATTERY_OEM -> openBatterySettings()
                                    StepKind.BACKGROUND_LOCATION -> requestLocationAccess()
                                }
                            }
                            override fun onSaveBridge(url: String, bearerToken: String?) {
                                viewModel.saveBridge(url, bearerToken)
                            }
                            override fun onSelectProvider(providerId: String) =
                                viewModel.selectProvider(providerId)
                            override fun onSaveProviderConfig(
                                providerId: String,
                                baseUrl: String?,
                                model: String?,
                                apiKey: String?,
                                reasoningEffort: String?,
                            ) = viewModel.saveProviderConfig(
                                providerId, baseUrl, model, apiKey, reasoningEffort,
                            )
                            override fun onSkip(kind: StepKind) = viewModel.onSkip(kind)
                            override fun onNext() = viewModel.onNext()
                            override fun onBack() = viewModel.onBack()
                            override fun onFinish() = viewModel.onFinish()
                        },
                        modifier = Modifier.testTag("screen_onboarding"),
                    )
                }
            }
        }
    }

    if (showContactPicker) {
        ContactPickerDialog(
            candidates = settingsState.observedCandidates,
            onDismiss = { showContactPicker = false },
            onPick = { contact ->
                settingsViewModel.addContact(contact.displayName, contact.conversationId)
                showContactPicker = false
            },
            onManualEntry = {
                showContactPicker = false
                showContactEditor = true
            },
        )
    }
    if (showContactEditor) {
        ContactEditorDialog(
            onDismiss = { showContactEditor = false },
            onSave = { name, id ->
                settingsViewModel.addContact(name, id)
                showContactEditor = false
            },
        )
    }
}

/**
 * Picker whitelist (P1): propone le conversazioni 1:1 osservate dal listener (WhatsApp e, dalla 0.8,
 * Telegram, Signal e Google Messaggi), ciascuna con la sua app.
 * I gruppi non compaiono mai; l'inserimento manuale dell'hash resta diagnostica avanzata.
 */
@Composable
private fun ContactPickerDialog(
    candidates: List<ContactRow>,
    onDismiss: () -> Unit,
    onPick: (ContactRow) -> Unit,
    onManualEntry: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.whitelist_add_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (candidates.isEmpty()) {
                    Text(stringResource(R.string.whitelist_empty))
                } else {
                    Text(stringResource(R.string.whitelist_recent))
                    Column(
                        modifier = Modifier
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        candidates.forEach { contact ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onPick(contact) }
                                    .padding(vertical = 10.dp, horizontal = 4.dp),
                            ) {
                                Text(
                                    contact.app?.let { "${contact.displayName} · $it" } ?: contact.displayName,
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                                Text(
                                    maskConversationId(contact.conversationId),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = ArgusMono,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onManualEntry) { Text(stringResource(R.string.manual_entry)) }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}

/**
 * 0.7.2: copia negli appunti il testo di una regola condivisa. Il testo integrale (con chat, numeri e segreti)
 * è marcato sensibile, così la tastiera e l'anteprima degli appunti non lo mostrano.
 */
private fun copySharedRule(context: android.content.Context, label: String, text: String, sensitive: Boolean): Boolean =
    runCatching {
        val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
        val clip = android.content.ClipData.newPlainText(label, text)
        if (sensitive) {
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        clipboard.setPrimaryClip(clip)
    }.isSuccess

private fun maskConversationId(value: String): String =
    if (value.length <= 18) value else "${value.take(14)}…${value.takeLast(4)}"

@Composable
private fun MessageEffect(messages: Flow<String>, host: SnackbarHostState) {
    LaunchedEffect(messages, host) {
        messages.collect { host.showSnackbar(it, duration = SnackbarDuration.Short) }
    }
}

@Composable
private fun RefreshOnResume(onResume: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, onResume) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) onResume()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
}

@Composable
private fun LoadingScreen() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

@Composable
private fun MissingDetailScreen(onBack: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.rule_unavailable_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(stringResource(R.string.rule_unavailable_detail))
            Button(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.back))
            }
        }
    }
}

@Composable
private fun ContactEditorDialog(
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit,
) {
    // Il conversation ID è PII: l'editor effimero non lo salva nel Bundle di Activity.
    var name by remember { mutableStateOf("") }
    var conversationId by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.whitelist_add_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.whitelist_editor_detail))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(stringResource(R.string.name_label)) },
                )
                OutlinedTextField(
                    value = conversationId,
                    onValueChange = { conversationId = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(stringResource(R.string.conversation_id_label)) },
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            Button(
                onClick = { onSave(name.trim(), conversationId.trim()) },
                enabled = name.isNotBlank() && conversationId.isNotBlank(),
            ) { Text(stringResource(R.string.add)) }
        },
    )
}

@Composable
private fun ArgusBottomBar(
    currentRoute: String?,
    pendingCount: Int,
    needsReviewCount: Int,
    chatUnread: Boolean,
    onSelect: (String) -> Unit,
) {
    val pendingDescription = if (pendingCount > 0) stringResource(R.string.nav_badge_pending, pendingCount) else null
    val problemsDescription = stringResource(R.string.nav_badge_problems)
    val unreadDescription = stringResource(R.string.nav_badge_unread)
    val items = TopDestinations.map { destination ->
        val badge: NavBadge? = when {
            destination.route == Routes.LIST && pendingCount > 0 -> NavBadge.Count(pendingCount)
            destination.route == Routes.SETTINGS && needsReviewCount > 0 -> NavBadge.Alert
            destination.route == Routes.CHAT && chatUnread -> NavBadge.Dot
            else -> null
        }
        ArgusNavItem(
            route = destination.route,
            label = stringResource(destination.labelRes),
            icon = destination.icon,
            badge = badge,
            badgeDescription = when (badge) {
                is NavBadge.Count -> pendingDescription
                NavBadge.Alert -> problemsDescription
                NavBadge.Dot -> unreadDescription
                null -> null
            },
            testTag = "nav_${destination.route}",
        )
    }
    ArgusNavigationBar(items = items, selectedRoute = currentRoute, onSelect = onSelect)
}

private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
internal const val SHIZUKU_DOWNLOAD_URL = "https://shizuku.rikka.app/download/"

/** Cosa fa «Correggi» sulla riga/step Shizuku per lo stato corrente. */
internal enum class ShizukuFix { REQUEST_PERMISSION, OPEN_MANAGER, OPEN_DOWNLOAD }

/**
 * In esecuzione ma senza permesso: si chiede il permesso. Troppo vecchio: si apre direttamente la
 * pagina di download (l'app va aggiornata, aprirla non serve). Altrimenti si apre l'app Shizuku.
 */
internal fun shizukuFixFor(status: ShizukuStatus): ShizukuFix = when (status) {
    ShizukuStatus.RUNNING_NOT_AUTHORIZED -> ShizukuFix.REQUEST_PERMISSION
    ShizukuStatus.UNSUPPORTED -> ShizukuFix.OPEN_DOWNLOAD
    ShizukuStatus.NOT_INSTALLED,
    ShizukuStatus.INSTALLED_NOT_RUNNING,
    ShizukuStatus.AUTHORIZED,
    ShizukuStatus.DEGRADED_AFTER_REBOOT,
    -> ShizukuFix.OPEN_MANAGER
}

/** Come sopra, per l'onboarding che legge lo stato del gateway. */
internal fun shizukuFixFor(status: ShizukuGatewayStatus): ShizukuFix = when (status) {
    ShizukuGatewayStatus.RUNNING_NOT_AUTHORIZED -> ShizukuFix.REQUEST_PERMISSION
    ShizukuGatewayStatus.UNSUPPORTED -> ShizukuFix.OPEN_DOWNLOAD
    ShizukuGatewayStatus.NOT_INSTALLED,
    ShizukuGatewayStatus.INSTALLED_NOT_RUNNING,
    ShizukuGatewayStatus.AUTHORIZED,
    -> ShizukuFix.OPEN_MANAGER
}
