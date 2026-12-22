package dev.argus.automation.vm

import dev.argus.ui.presentation.RenderLanguage
import kotlin.test.Test
import kotlin.test.assertNotNull

/** I codici emessi da azioni di base, shell e azioni AI: nessuno resta un codice tecnico nel Log. */
class LogReasonLabelsOutcomesTest {
    private val codes = listOf(
        "action_failed",
        "action_invalid",
        "executor_exception",
        "base_executor_unavailable",
        "unsupported_phase",
        "p4_not_yet_executable",
        "p4_capture_unavailable",
        "alarm_app_unresolved",
        "clipboard_source_missing",
        "clipboard_write_failed",
        "extraction_regex_invalid",
        "otp_not_found",
        "dnd_policy_unavailable",
        "ringer_policy_unavailable",
        "volume_policy_unavailable",
        "ringer_mode_invalid",
        "volume_change_not_applied",
        "ringer_change_not_applied",
        "launch_app_unresolved",
        "open_url_invalid",
        "settings_screen_unresolved",
        "torch_unavailable",
        "vibrator_unavailable",
        "gesture_sensor_failed",
        "request_trigger_sensor_failed",
        "request_trigger_sensor_rejected",
        "reply_package_untrusted",
        "shell_capture_unavailable",
        "shell_output_too_large",
        "shell_timeout",
        "shell_unavailable",
        "generative_lane_unavailable",
        "lane_failed",
        "brain_failed",
        "act_timeout",
        "action_contract_invalid",
        "action_changed",
        "approval_changed",
        "rule_inactive",
        "rule_missing",
        "capture_required",
        "channel_expired",
        "notify_failed",
        "reply_channel_unavailable",
        "reply_send_failed",
        "budget_exceeded",
        "budget_unpriced_model",
        "bridge_configuration",
        "bridge_timeout",
        "bridge_network",
        "bridge_auth",
        "bridge_http",
        "bridge_protocol",
        "bridge_rate_limit",
        "bridge_budget",
        "bridge_http_503",
    )

    @Test
    fun `every emitted outcome has a readable text in both languages`() {
        codes.forEach { code ->
            assertNotNull(LogReasonLabels.label(code, RenderLanguage.EN), code)
            assertNotNull(LogReasonLabels.label(code, RenderLanguage.IT), code)
        }
    }
}
