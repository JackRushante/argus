package dev.argus.automation.connectivity

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.argus.automation.R
import dev.argus.automation.foreground.SharedForegroundSentinel
import dev.argus.automation.span.PrefsSpanStore
import dev.argus.automation.triggers.AndroidDeviceEventSources
import dev.argus.automation.triggers.DeviceEventDemand
import dev.argus.automation.triggers.DeviceEventIngress
import dev.argus.engine.model.AutomationId
import dev.argus.engine.model.ConnMedium
import dev.argus.engine.model.ConnState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface ConnectivitySentinelEntryPoint {
    fun connectivityEventIngress(): ConnectivityEventIngress
    fun connectivitySentinelStatus(): ConnectivitySentinelStatus
    fun deviceEventIngress(): DeviceEventIngress
    fun deviceEventDemand(): DeviceEventDemand
    fun sharedForegroundSentinel(): SharedForegroundSentinel
    fun spanStore(): PrefsSpanStore
}

/**
 * Unica sentinella persistente per i trigger che Android non può consegnare a processo spento:
 * Wi-Fi (NetworkCallback) e alimentazione (receiver dinamico). Non conserva né logga SSID.
 *
 * 0.4.1: ospita anche le sorgenti di eventi di sistema senza Shizuku (schermo, batteria, uscita
 * audio, modalità, riproduzione), registrate SOLO se una regola armata le richiede
 * ([DeviceEventDemand]) e tolte quando non servono più, a servizio già acceso.
 */
class ConnectivitySentinelService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val wifiLock = Any()
    private val activeWifiNetworks = linkedSetOf<Network>()

    private lateinit var ingress: ConnectivityEventIngress
    private lateinit var status: ConnectivitySentinelStatus
    private lateinit var connectivityManager: ConnectivityManager
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    private var powerReceiverRegistered = false
    private var deviceSources: AndroidDeviceEventSources? = null
    private var deviceIngress: DeviceEventIngress? = null
    private var monitorMarker: ConnectivityMonitorMarker? = null
    private var deviceDemandJob: Job? = null
    private var lastWifiName: String? = null
    private val wifiReference = WifiInitialReference()
    private var startupFailed = false

    /**
     * `true` solo se il monitor precedente era attivo in continuo e non è stato fermato dalla
     * domanda (kill, update): allora un cambio rispetto allo stato salvato è una transizione
     * persa da recuperare. Altrimenti la prima osservazione è solo un riferimento (D11).
     */
    private var recoverMissed = false

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val state = when (intent.action) {
                Intent.ACTION_POWER_CONNECTED -> ConnState.CONNECTED
                Intent.ACTION_POWER_DISCONNECTED -> ConnState.DISCONNECTED
                else -> return
            }
            observePower(state, initial = false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val entry = EntryPointAccessors.fromApplication(
            applicationContext,
            ConnectivitySentinelEntryPoint::class.java,
        )
        ingress = entry.connectivityEventIngress()
        status = entry.connectivitySentinelStatus()
        val monitorMarker = PrefsConnectivityMonitorMarker(applicationContext)
        this.monitorMarker = monitorMarker
        recoverMissed = monitorMarker.wasActive()
        val deviceEvents = entry.deviceEventIngress()
        deviceIngress = deviceEvents
        val deviceDemand = entry.deviceEventDemand()

        try {
            startAsForegroundService()
            registerPowerMonitoring()
            registerWifiMonitoring()
            startDeviceEventSources(deviceEvents, deviceDemand, entry.spanStore())
            status.setActive(true)
            monitorMarker.setActive(true)
            Log.i(TAG, "sentinella attiva")
            // Ricreato da START_STICKY dopo la morte del processo senza più nessuna domanda: si ferma.
            val sentinel = entry.sharedForegroundSentinel()
            scope.launch {
                try {
                    sentinel.onServiceActive()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "controllo servizio orfano fallito: ${error::class.java.simpleName}")
                }
            }
        } catch (error: SecurityException) {
            failStartup(error)
        } catch (error: RuntimeException) {
            failStartup(error)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        if (startupFailed) START_NOT_STICKY else START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        cleanupRegistrations()
        // Stop esplicito (marker azzerato dal backend): il livello batteria salvato non vale più.
        if (monitorMarker?.wasActive() == false) deviceIngress?.stopBatteryObservation()
        if (::status.isInitialized) status.setActive(false)
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        Log.i(TAG, "sentinella arrestata")
        super.onDestroy()
    }

    /** Segue la domanda: registra le sorgenti richieste (anche dopo l'avvio) e toglie le altre. */
    private fun startDeviceEventSources(ingress: DeviceEventIngress, demand: DeviceEventDemand, spans: PrefsSpanStore) {
        val sources = AndroidDeviceEventSources(
            this,
            ingress,
            scope,
            recoverMissed,
            appPackages = { demand.appPackages.value },
            appUsageWatches = { demand.appUsage.value },
            spanOpenSince = { id -> spans.get(id)?.startedAtMillis },
            intentWatches = { demand.intentWatches.value },
        )
        deviceSources = sources
        deviceDemandJob = scope.launch {
            demand.sources.collect { required -> sources.apply(required) }
        }
        // 0.8: le azioni degli intent attesi cambiano a ogni arm/disarm: il receiver si riregistra.
        scope.launch {
            demand.intentWatches.collect { sources.refreshIntents() }
        }
    }

    private fun startAsForegroundService() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.argus_connectivity_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.argus_connectivity_channel_description)
                setShowBadge(false)
            },
        )
        val contentIntent = packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            PendingIntent.getActivity(
                this,
                0,
                launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_argus_notification)
            .setContentTitle(getString(R.string.argus_connectivity_notification_title))
            .setContentText(getString(R.string.argus_connectivity_notification_text))
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .build()
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
    }

    private fun registerPowerMonitoring() {
        currentPowerState()?.let { initial -> observePower(initial, initial = true) }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        ContextCompat.registerReceiver(
            this,
            powerReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        powerReceiverRegistered = true

        // Chiude la finestra tra snapshot e registrazione; l'ingress deduplica lo stesso stato.
        currentPowerState()?.let { current -> observePower(current, initial = false) }
    }

    private fun currentPowerState(): ConnState? = powerConnectionState(
        registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)),
    )

    private fun observePower(state: ConnState, initial: Boolean) {
        dispatchObservation(
            medium = ConnMedium.POWER,
            state = state,
            name = null,
            sourceIdentity = POWER_SOURCE_ID,
            initial = initial,
        )
    }

    private fun registerWifiMonitoring() {
        connectivityManager = getSystemService(ConnectivityManager::class.java)

        val before = currentWifiNetworks()
        val beforeName = before.asSequence().mapNotNull(::ssidOf).firstOrNull()
        synchronized(wifiLock) {
            activeWifiNetworks.clear()
            activeWifiNetworks.addAll(before)
            lastWifiName = beforeName
        }
        observeWifi(
            state = if (before.isEmpty()) ConnState.DISCONNECTED else ConnState.CONNECTED,
            name = beforeName,
            initial = true,
        )

        val callback = createWifiCallback()
        connectivityManager.registerNetworkCallback(
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build(),
            callback,
        )
        wifiCallback = callback

        // Se la rete cambia fra snapshot e callback, questo secondo snapshot recupera il bordo.
        reconcileWifiSnapshot(currentWifiNetworks())
    }

    private fun createWifiCallback(): ConnectivityManager.NetworkCallback =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onAvailable(network: Network) = handleWifiAvailable(network)

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities,
                ) = handleWifiCapabilities(network, networkCapabilities)

                override fun onLost(network: Network) = handleWifiLost(network)
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = handleWifiAvailable(network)

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities,
                ) = handleWifiCapabilities(network, networkCapabilities)

                override fun onLost(network: Network) = handleWifiLost(network)
            }
        }

    private fun currentWifiNetworks(): Set<Network> = connectivityManager.allNetworks
        .filterTo(linkedSetOf()) { network ->
            connectivityManager.getNetworkCapabilities(network)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }

    private fun reconcileWifiSnapshot(current: Set<Network>) {
        val name = current.asSequence().mapNotNull(::ssidOf).firstOrNull()
        val previousConnected: Boolean
        synchronized(wifiLock) {
            previousConnected = activeWifiNetworks.isNotEmpty()
            activeWifiNetworks.clear()
            activeWifiNetworks.addAll(current)
            lastWifiName = name
        }
        val connected = current.isNotEmpty()
        if (connected != previousConnected || connected && name != null) {
            observeWifi(
                state = if (connected) ConnState.CONNECTED else ConnState.DISCONNECTED,
                name = name,
                initial = false,
            )
        }
    }

    private fun handleWifiAvailable(network: Network) {
        val name = ssidOf(network)
        val wasDisconnected: Boolean
        synchronized(wifiLock) {
            wasDisconnected = activeWifiNetworks.isEmpty()
            activeWifiNetworks += network
            if (name != null) lastWifiName = name
        }
        if (wasDisconnected || name != null) {
            observeWifi(ConnState.CONNECTED, name, initial = false)
        }
    }

    private fun handleWifiCapabilities(network: Network, capabilities: NetworkCapabilities) {
        val name = ssidFrom(capabilities)
        val wasDisconnected: Boolean
        synchronized(wifiLock) {
            wasDisconnected = activeWifiNetworks.isEmpty()
            activeWifiNetworks += network
            if (name != null) lastWifiName = name
        }
        if (wasDisconnected || name != null) {
            observeWifi(ConnState.CONNECTED, name, initial = false)
        }
    }

    private fun handleWifiLost(network: Network) {
        val disconnected: Boolean
        val disconnectedName: String?
        synchronized(wifiLock) {
            activeWifiNetworks -= network
            disconnected = activeWifiNetworks.isEmpty()
            disconnectedName = if (disconnected) lastWifiName else null
            if (disconnected) lastWifiName = null
        }
        if (disconnected) {
            observeWifi(ConnState.DISCONNECTED, disconnectedName, initial = false)
        }
    }

    private fun ssidOf(network: Network): String? =
        connectivityManager.getNetworkCapabilities(network)?.let(::ssidFrom)

    private fun ssidFrom(capabilities: NetworkCapabilities): String? = wifiSsidFrom(capabilities)

    private fun observeWifi(state: ConnState, name: String?, initial: Boolean) {
        dispatchObservation(
            medium = ConnMedium.WIFI,
            state = state,
            name = name,
            sourceIdentity = WIFI_SOURCE_ID,
            initial = wifiReference.classify(state, name, initial, recoverMissed),
        )
    }

    private fun dispatchObservation(
        medium: ConnMedium,
        state: ConnState,
        name: String?,
        sourceIdentity: String,
        initial: Boolean,
    ) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                ingress.observe(
                    medium = medium,
                    connectionState = state,
                    name = name,
                    sourceIdentity = sourceIdentity,
                    atMillis = System.currentTimeMillis(),
                    initial = initial,
                    recoverMissed = recoverMissed,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "dispatch $medium fallito: ${error::class.java.simpleName}")
            }
        }
    }

    private fun failStartup(error: RuntimeException) {
        startupFailed = true
        Log.e(TAG, "avvio sentinella fallito: ${error::class.java.simpleName}")
        cleanupRegistrations()
        status.setActive(false)
        stopSelf()
    }

    private fun cleanupRegistrations() {
        deviceDemandJob?.cancel()
        deviceDemandJob = null
        deviceSources?.let { sources -> runCatching { sources.close() } }
        deviceSources = null
        wifiCallback?.let { callback ->
            runCatching { connectivityManager.unregisterNetworkCallback(callback) }
        }
        wifiCallback = null
        if (powerReceiverRegistered) {
            runCatching { unregisterReceiver(powerReceiver) }
            powerReceiverRegistered = false
        }
    }

    private companion object {
        const val TAG = "ArgusConnectivity"
        const val CHANNEL_ID = "argus_connectivity_sentinel"
        const val NOTIFICATION_ID = 0x41524743
        const val WIFI_SOURCE_ID = "device-wifi"
        const val POWER_SOURCE_ID = "device-power"
    }
}

/**
 * Prima osservazione Wi-Fi di un monitor appena acceso (B4). Da Android 12 lo snapshot iniziale
 * non porta l'SSID (le capability lette senza `FLAG_INCLUDE_LOCATION_INFO` sono redatte): il nome
 * arriva poco dopo dalla prima callback. Quella callback completa il RIFERIMENTO iniziale e non è
 * una transizione: altrimenti armare «quando mi collego a Casa» stando già a casa scatterebbe
 * subito. Restituisce il flag `initial` da passare all'ingress.
 */
internal class WifiInitialReference {
    private var awaitingName = false

    @Synchronized
    fun classify(state: ConnState, name: String?, initial: Boolean, recoverMissed: Boolean): Boolean {
        if (initial) {
            // Con un monitor già attivo in continuo la prima osservazione è un recupero, non un
            // riferimento: allora il nome tardivo resta un arricchimento come prima.
            awaitingName = !recoverMissed && state == ConnState.CONNECTED && name == null
            return true
        }
        if (!awaitingName) return false
        if (state == ConnState.DISCONNECTED) {
            awaitingName = false
            return false
        }
        if (name != null) awaitingName = false
        return true
    }
}

/**
 * Il nome della rete Wi-Fi da capability lette con `FLAG_INCLUDE_LOCATION_INFO`; null se redatto o ignoto.
 * Lo usano la sentinella del trigger e la condizione `wifi_connected`.
 */
internal fun wifiSsidFrom(capabilities: NetworkCapabilities): String? =
    (capabilities.transportInfo as? WifiInfo)?.ssid
        ?.removeSurrounding("\"")
        ?.trim()
        ?.takeIf { it.isNotEmpty() && it != WifiManager.UNKNOWN_SSID }

/** Uno sticky snapshot assente/incompleto è ignoto: non va inventato come DISCONNECTED. */
internal fun powerConnectionState(battery: Intent?): ConnState? {
    if (battery == null || !battery.hasExtra(BatteryManager.EXTRA_PLUGGED)) return null
    return if (battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) == 0) {
        ConnState.DISCONNECTED
    } else {
        ConnState.CONNECTED
    }
}
