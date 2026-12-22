package dev.argus.automation.telephony

import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.telecom.CallScreeningService
import android.util.Log
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.argus.automation.di.ApplicationScope
import dev.argus.automation.foreground.ReceiverWorkLauncher
import dev.argus.automation.phone.PhoneEventIngress
import dev.argus.engine.model.ScreenCallOp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

@EntryPoint
@InstallIn(SingletonComponent::class)
interface CallScreeningEntryPoint {
    fun callScreeningCoordinator(): CallScreeningCoordinator
    fun phoneEventIngress(): PhoneEventIngress
    fun receiverWorkLauncher(): ReceiverWorkLauncher

    @ApplicationScope
    fun applicationScope(): CoroutineScope
}

/**
 * Il lavoro su una chiamata filtrata, fuori dalla vita del servizio (0.8.2): Android distrugge il servizio appena ha la
 * risposta, e le altre azioni della regola (una notifica, un SMS, un'attesa) si fermavano a metà.
 */
internal class ScreenedCallWork(
    private val scope: CoroutineScope,
    private val decide: suspend (number: String?, respond: (ScreenCallOp?) -> Boolean) -> ScreenCallOp?,
    /** Avvia il programma delle regole come fa ogni receiver: servizio in primo piano e telefono sveglio. */
    private val launchWork: (suspend () -> Unit) -> Unit,
    private val deliverRejected: suspend (number: String?, atMillis: Long) -> Unit,
) {
    fun start(number: String?, receivedAtMillis: Long, answer: (ScreenCallOp?) -> Boolean): Job = scope.launch {
        // Il coordinatore risponde con [answer] e registra solo ciò che è stato applicato: se la risposta
        // di riserva è già partita la chiamata squilla e per le regole risulta «lasciata squillare».
        val applied = try {
            decide(number, answer)
        } catch (error: CancellationException) {
            answer(null)
            throw error
        } catch (_: Exception) {
            answer(null)
            null
        }
        Log.d(TAG, "call screened: applied=${applied ?: "ring"}")
        // Rifiutata: non squillerà, quindi le regole «chiamata in arrivo» partono da qui. Se squilla
        // arriva al motore dal solito broadcast.
        if (applied == ScreenCallOp.REJECT) launchWork { deliverRejected(number, receivedAtMillis) }
    }

    private companion object {
        const val TAG = "ArgusScreening"
    }
}

/**
 * Servizio di filtro chiamate (ruolo «filtro chiamate» di Android, chiesto solo quando una regola lo usa).
 * Android lo chiama per ogni chiamata in arrivo prima che squilli e aspetta una risposta per pochi secondi.
 *
 * Fallisce aperto: senza decisione, oltre il tempo, su qualunque errore la chiamata squilla. Una risposta
 * «lascia squillare» parte comunque da sola dopo [FALLBACK_MILLIS], qualunque cosa stia facendo il resto. Il
 * numero resta in memoria per la durata della decisione e non va mai nei log.
 */
class ArgusCallScreeningService : CallScreeningService() {
    private val main = Handler(Looper.getMainLooper())

    override fun onScreenCall(callDetails: Call.Details) {
        if (callDetails.callDirection != Call.Details.DIRECTION_INCOMING) {
            respondSafely(callDetails, null)
            return
        }
        val answered = AtomicBoolean(false)
        fun answer(op: ScreenCallOp?): Boolean =
            answered.compareAndSet(false, true).also { first -> if (first) respondSafely(callDetails, op) }
        main.postDelayed({ answer(null) }, FALLBACK_MILLIS)
        val number = callDetails.handle?.schemeSpecificPart?.takeIf { it.isNotBlank() }
        val entry = runCatching {
            EntryPointAccessors.fromApplication(applicationContext, CallScreeningEntryPoint::class.java)
        }.getOrNull()
        if (entry == null) {
            answer(null)
            return
        }
        ScreenedCallWork(
            scope = entry.applicationScope(),
            decide = { caller, respond -> entry.callScreeningCoordinator().decide(caller, respond) },
            launchWork = { work -> entry.receiverWorkLauncher().launch("call_screening", work) },
            deliverRejected = { caller, at -> entry.phoneEventIngress().onScreenedIncomingCall(caller, at) },
        ).start(number, System.currentTimeMillis(), ::answer)
    }

    private fun respondSafely(details: Call.Details, op: ScreenCallOp?) {
        runCatching { respondToCall(details, responseFor(op)) }
    }

    private companion object {
        /** Sotto i circa 5 secondi che Android aspetta. */
        const val FALLBACK_MILLIS = 4_000L

        fun responseFor(op: ScreenCallOp?): CallResponse = when (op) {
            null -> CallResponse.Builder().build()
            ScreenCallOp.REJECT -> CallResponse.Builder()
                .setDisallowCall(true)
                .setRejectCall(true)
                .setSkipCallLog(false)
                .setSkipNotification(false)
                .build()
            ScreenCallOp.SILENCE -> CallResponse.Builder().setSilenceCall(true).build()
        }
    }
}
