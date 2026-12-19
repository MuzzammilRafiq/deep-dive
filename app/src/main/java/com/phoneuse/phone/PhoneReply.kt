package com.phoneuse.phone

import com.phoneuse.cards.CardSpec
import com.phoneuse.i18n.tr

/** A phone tool's user-facing fact. Only these templates, counts and levels may reach the chat. */
class PhoneOutcome private constructor(val text: String, val unverified: Boolean = false) {
    companion object {
        val alarmRequested get() = PhoneOutcome(tr("OpenPhoneUse asked the clock app to set the alarm.", "시계 앱에 알람 설정을 요청했어요."), true)
        val alarmVerified get() = PhoneOutcome(tr("The phone showed an alarm at the requested time.", "요청한 시각에 울릴 알람을 확인했어요."))
        val timerRequested get() = PhoneOutcome(tr("OpenPhoneUse asked the clock app to start the timer.", "시계 앱에 타이머 시작을 요청했어요."), true)
        val callRequested get() = PhoneOutcome(tr("OpenPhoneUse asked the phone to place the call.", "휴대폰에 통화 시작을 요청했어요."), true)
        val callStarted get() = PhoneOutcome(tr("The phone reported that a call had started.", "휴대폰에서 통화가 시작된 것을 확인했어요."))

        fun flashlightRequested(on: Boolean) = PhoneOutcome(
            if (on) tr("The phone accepted the request to turn on the flashlight.", "휴대폰이 손전등 켜기 요청을 받았어요.")
            else tr("The phone accepted the request to turn off the flashlight.", "휴대폰이 손전등 끄기 요청을 받았어요."),
            unverified = true,
        )

        fun mediaReadback(playing: Boolean?): PhoneOutcome {
            val sent = tr("OpenPhoneUse sent the media button press.", "OpenPhoneUse가 미디어 버튼 입력을 보냈어요.")
            val state = when (playing) {
                true -> tr("The phone reported active playback afterward.", "이후 휴대폰에서 미디어가 재생 중인 것을 확인했어요.")
                false -> tr("The phone reported no active playback afterward.", "이후 휴대폰에서 재생 중인 미디어가 없었어요.")
                null -> null
            }
            return PhoneOutcome(listOfNotNull(sent, state).joinToString(" "), unverified = true)
        }

        fun photosCopied(copied: Int, total: Int) = PhoneOutcome(
            tr("OpenPhoneUse copied $copied of $total photos to the album.", "앨범에 사진 ${total}장 중 ${copied}장을 복사했어요."),
        )

        fun volumeReadback(
            level: Int?, requestedLevel: Int?, requestedRinger: RingerMode?, reportedRinger: RingerMode?,
        ): PhoneOutcome {
            val volume = when {
                level == null && requestedLevel != null -> tr("OpenPhoneUse requested $requestedLevel% volume.", "음량을 ${requestedLevel}%로 설정해 달라고 요청했어요.")
                level == null -> null
                requestedLevel == null || level == requestedLevel -> tr("The phone reported $level% volume.", "휴대폰 음량이 ${level}%인 것을 확인했어요.")
                else -> tr(
                    "OpenPhoneUse requested $requestedLevel% volume. The phone reported $level% afterward.",
                    "요청한 음량은 ${requestedLevel}%였고 조절 후 확인한 음량은 ${level}%였어요.",
                )
            }
            val ringer = when {
                requestedRinger == null -> null
                reportedRinger == null -> tr(
                    "OpenPhoneUse requested ${requestedRinger.id} mode.",
                    "${requestedRinger.label} 모드를 요청했어요.",
                )
                requestedRinger == reportedRinger -> tr("The phone reported ${reportedRinger.id} mode.", "휴대폰이 ${reportedRinger.label} 모드인 것을 확인했어요.")
                else -> tr(
                    "OpenPhoneUse requested ${requestedRinger.id} mode. The phone reported ${reportedRinger.id} mode afterward.",
                    "${requestedRinger.label} 모드를 요청했지만 조절 후 확인한 벨 모드는 ${reportedRinger.label}였어요.",
                )
            }
            val unverified = (requestedLevel != null && level == null) || (requestedRinger != null && reportedRinger == null)
            return PhoneOutcome(listOfNotNull(volume, ringer).joinToString(" "), unverified)
        }

        fun ringerBeforeVolumeFailure(mode: RingerMode, verified: Boolean) = if (verified) PhoneOutcome(tr(
            "The phone reported ${mode.id} mode. OpenPhoneUse couldn't finish setting the volume.",
            "${mode.label} 모드인 것을 확인했지만 음량 설정을 완료하지 못했어요.",
        )) else PhoneOutcome(tr(
            "OpenPhoneUse requested ${mode.id} mode and couldn't finish setting the volume.",
            "${mode.label} 모드를 요청했지만 음량 설정을 완료하지 못했어요.",
        ), true)
    }
}

/** What a phone data tool answers; [text] is the tool output. */
sealed interface PhoneReply {
    val text: String
    val outcome: PhoneOutcome? get() = null

    /** [card] is shown under the reply (an event preview, a photo grid). */
    data class Ok(override val text: String, val card: CardSpec? = null, override val outcome: PhoneOutcome? = null) : PhoneReply

    /** The app lacks a runtime permission; the chat shows a [권한 허용] card for [permissions]. */
    data class PermissionNeeded(val label: String, val permissions: List<String>) : PhoneReply {
        override val text get() = "권한 필요: $label"
    }

    data class Failed(val reason: String, override val outcome: PhoneOutcome? = null) : PhoneReply {
        override val text get() = "ERROR: $reason"
    }

    /** The user declined the confirmation card. */
    data object Cancelled : PhoneReply {
        override val text = "CANCELLED by user"
    }
}
