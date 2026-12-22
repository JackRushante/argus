package dev.argus.automation.prompt

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 0.8: i pulsanti delle domande. Il receiver capisce solo URI nostri, id ben formati e risposte chiuse. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidUserPromptSurfaceTest {
    private val id = "0123456789abcdef0123456789abcdef"

    @Test
    fun `only our own answer uris are understood`() {
        val run = AndroidUserPromptSurface.promptUri(id, AndroidUserPromptSurface.RUN)
        assertEquals(id to PromptTouch.Answered(PromptAnswer.Run), AndroidUserPromptSurface.parse(AndroidUserPromptSurface.ACTION_ANSWER, run))
        assertEquals(
            id to PromptTouch.Answered(PromptAnswer.Cancel),
            AndroidUserPromptSurface.parse(
                AndroidUserPromptSurface.ACTION_ANSWER,
                AndroidUserPromptSurface.promptUri(id, AndroidUserPromptSurface.CANCEL),
            ),
        )
        assertEquals(
            id to PromptTouch.Answered(PromptAnswer.Choice(3)),
            AndroidUserPromptSurface.parse(AndroidUserPromptSurface.ACTION_ANSWER, AndroidUserPromptSurface.promptUri(id, "3")),
        )
        listOf("4", "-1", "01", "x", "expire").forEach { answer ->
            assertNull(
                AndroidUserPromptSurface.parse(AndroidUserPromptSurface.ACTION_ANSWER, AndroidUserPromptSurface.promptUri(id, answer)),
                answer,
            )
        }
        assertEquals(
            id to PromptTouch.Dismissed,
            AndroidUserPromptSurface.parse(AndroidUserPromptSurface.ACTION_DISMISS, AndroidUserPromptSurface.promptUri(id, "dismiss")),
        )
        assertNull(AndroidUserPromptSurface.parse(AndroidUserPromptSurface.ACTION_DISMISS, run))
        assertNull(AndroidUserPromptSurface.parse("other.ACTION", run))
        assertNull(AndroidUserPromptSurface.parse(AndroidUserPromptSurface.ACTION_ANSWER, AndroidUserPromptSurface.promptUri("short", "run")))
        assertNull(AndroidUserPromptSurface.parse(AndroidUserPromptSurface.ACTION_ANSWER, null))
        assertEquals(
            id to PromptTouch.Expired,
            AndroidUserPromptSurface.parse(AndroidUserPromptSurface.ACTION_EXPIRE, AndroidUserPromptSurface.promptUri(id, "expire")),
        )
    }

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Nei test del modulo le risorse non ci sono: i testi sono finti, il resto è vero. */
    private val texts = object : ContextWrapper(context) {
        override fun getApplicationContext(): Context = this
        override fun getResources(): Resources {
            val real = super.getResources()
            @Suppress("DEPRECATION")
            return object : Resources(real.assets, real.displayMetrics, real.configuration) {
                override fun getText(id: Int): CharSequence = "text"
            }
        }
    }

    private fun prompt(kind: PromptKind, choices: List<String> = emptyList()) = PendingPrompt(
        kind = kind,
        id = id,
        token = "a".repeat(64),
        automationId = "r1",
        ruleName = "Uscita",
        fingerprint = "c".repeat(64),
        executionId = "x1",
        createdAtMillis = 0,
        expiresAtMillis = 60_000,
        prompt = "Esco?",
        choices = choices,
    )

    private fun shown(kind: PromptKind, choices: List<String> = emptyList()): Notification {
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(AndroidUserPromptSurface(texts).show(prompt(kind, choices), 0))
        return shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.single()
    }

    @Test
    fun `every answer that runs something needs the phone unlocked`() {
        val confirm = shown(PromptKind.CONFIRM)
        assertEquals(listOf(true, false), confirm.actions.map { it.isAuthenticationRequired })
        val ask = shown(PromptKind.ASK, listOf("Sì", "No", "Dopo"))
        assertEquals(listOf(true, true, true), ask.actions.map { it.isAuthenticationRequired })
    }

    @Test
    fun `dismissing the notification tells Argus, for confirmations and questions`() {
        listOf(shown(PromptKind.CONFIRM), shown(PromptKind.ASK, listOf("Sì", "No"))).forEach { notification ->
            val intent = shadowOf(notification.deleteIntent).savedIntent
            assertEquals(UserPromptReceiver::class.java.name, intent.component?.className)
            assertEquals(id to PromptTouch.Dismissed, AndroidUserPromptSurface.parse(intent.action, intent.data))
            assertEquals("a".repeat(64), intent.getStringExtra(AndroidUserPromptSurface.EXTRA_TOKEN))
        }
    }

    @Test
    fun `the buttons of a four choice question open a screen, so the system asks to unlock first`() {
        val button = shadowOf(AndroidUserPromptSurface(texts).choiceIntent(prompt(PromptKind.ASK, listOf("a", "b", "c", "d")), "3"))
        assertTrue(button.isActivityIntent)
        val opened = button.savedIntent
        assertEquals(UserPromptChoiceActivity::class.java.name, opened.component?.className)
        assertEquals(id to PromptTouch.Answered(PromptAnswer.Choice(3)), AndroidUserPromptSurface.parse(opened.action, opened.data))
    }

    @Test
    fun `the four choice screen hands the answer over only on an unlocked phone`() {
        val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
        val request = AndroidUserPromptSurface.promptRequest(
            context,
            UserPromptChoiceActivity::class.java,
            AndroidUserPromptSurface.ACTION_ANSWER,
            AndroidUserPromptSurface.promptUri(id, "3"),
            "a".repeat(64),
        )
        keyguard.setIsDeviceLocked(true)
        assertTrue(Robolectric.buildActivity(UserPromptChoiceActivity::class.java, request).create().get().isFinishing)
        assertTrue(shadowOf(context as Application).broadcastIntents.isEmpty())

        keyguard.setIsDeviceLocked(false)
        assertTrue(Robolectric.buildActivity(UserPromptChoiceActivity::class.java, request).create().get().isFinishing)
        val sent = shadowOf(context as Application).broadcastIntents.single()
        assertEquals(UserPromptReceiver::class.java.name, sent.component?.className)
        assertEquals(request.data, sent.data)
        assertEquals("a".repeat(64), sent.getStringExtra(AndroidUserPromptSurface.EXTRA_TOKEN))
    }
}
