package dev.argus.engine.safety

import dev.argus.engine.model.Action
import dev.argus.engine.model.ClipboardExtract
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OtpExtractorTest {
    /** Messaggi inventati. */
    private val withCode = mapOf(
        "Il tuo codice di verifica è 482913. Non condividerlo." to "482913",
        "482913 è il tuo codice di accesso" to "482913",
        "Your verification code is 123-456" to "123456",
        "G-654321 is your Google verification code." to "654321",
        "Codice OTP: 55 ignora. PIN 7391 valido 5 minuti" to "7391",
        "La password temporanea è 90817263" to "90817263",
        "Usa il codice 123 456 per confermare" to "123456",
        "OTP 2024 per l'operazione" to "2024",
        "Accedi con il codice.\n\n@banca.example #314159" to "314159",
        "Autorizzi il pagamento di 1.250,00 EUR del 12/05/2026 alle 14:30? OTP 662244" to "662244",
        "Il codice è 5566, per assistenza chiama il 800 123456" to "5566",
        "Ordine 77812345: il tuo codice di sicurezza è 4471" to "4471",
        "Sconto attivato. Il tuo codice di conferma è 808080" to "808080",
        "Code: 0042. Valid for 10 minutes." to "0042",
    )

    private val withoutCode = listOf(
        "Ci vediamo domani alle 18:30 in via Roma 12",
        "Saldo disponibile: 2500 euro al 01/12/2026",
        "Chiamami al +39 3331234567 o al 333 123 4567",
        "Promo: usa il codice 2025 per il 30% di sconto",
        "Offerta valida: coupon 12345 fino a domenica",
        "Il codice sconto di quest'anno scade nel 2026",
        "Importo addebitato € 4500, codice non richiesto",
        "Il pacco 123456 arriva domani",
        "Codice cliente in bolletta. Per informazioni 0871 123456",
        "Buon anno 2027! Nessun codice qui",
        "Il codice è nella mail, controlla: scadenza 31.12.2026",
        "Your code of conduct was updated in 2026",
    )

    @Test
    fun `the code is found in messages that carry one`() {
        withCode.forEach { (text, code) -> assertEquals(code, OtpExtractor.extract(text), text) }
    }

    @Test
    fun `messages without a code copy nothing`() {
        withoutCode.forEach { assertNull(OtpExtractor.extract(it), it) }
    }

    @Test
    fun `an existing copy action keeps its bytes and the new option is written`() {
        val json = Json { encodeDefaults = true }
        assertEquals(
            """{"type":"copy_to_clipboard","extractionRegex":null}""",
            json.encodeToString(Action.serializer(), Action.CopyToClipboard()),
        )
        assertEquals(
            """{"type":"copy_to_clipboard","extractionRegex":null,"extract":"OTP"}""",
            json.encodeToString(Action.serializer(), Action.CopyToClipboard(extract = ClipboardExtract.OTP)),
        )
    }
}
