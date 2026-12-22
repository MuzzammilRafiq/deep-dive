package com.deep.dive.agent

import com.deep.dive.BuildConfig.APP_NAME
import com.deep.dive.i18n.tr
import com.deep.dive.phone.PhoneReply
import com.deep.dive.phone.PhoneOutcome

/** User-facing results from the tool. Device facts omit private arguments and output; plan updates show their checklist. */
sealed class ActionFact(
    private val unverified: Boolean = false,
    open val canObserve: Boolean = false,
    open val repeatKey: Any? = null,
) {
    abstract fun detail(): String

    val uncertain: String? get() = if (unverified)
        tr("$APP_NAME couldn't confirm the outcome.", "${APP_NAME}가 결과를 확인하지 못했어요.") else null

    object Unknown : ActionFact(unverified = true) {
        override fun detail() = tr("$APP_NAME tried this step.", "${APP_NAME}가 이 단계를 시도했어요.")
    }

    /** This describes the operation's return, without making a claim about an external or lasting effect. */
    object Returned : ActionFact() {
        override fun detail() = tr("The step returned a result.", "이 단계에서 결과를 받았어요.")
    }

    object Read : ActionFact() {
        override fun detail() = tr("$APP_NAME read the screen.", "${APP_NAME}가 화면을 읽었어요.")
    }

    object Failed : ActionFact() {
        override fun detail() = tr("$APP_NAME couldn't complete this step.", "${APP_NAME}가 이 단계를 완료하지 못했어요.")
    }

    object Declined : ActionFact() {
        override fun detail() = tr("You declined the confirmation.", "확인 요청을 거절했어요.")
    }

    object Permission : ActionFact() {
        override fun detail() = tr("$APP_NAME needed permission to continue.", "계속하려면 권한이 필요했어요.")
    }

    object ScreenUnavailable : ActionFact() {
        override fun detail() = tr("$APP_NAME couldn't read the screen it needed.", "${APP_NAME}가 필요한 화면을 읽지 못했어요.")
    }

    object TargetChanged : ActionFact() {
        override fun detail() = tr("$APP_NAME stopped because the screen had changed.", "화면이 바뀌어 ${APP_NAME}가 멈췄어요.")
    }

    object TargetMissing : ActionFact() {
        override fun detail() = tr("$APP_NAME couldn't find the requested control.", "${APP_NAME}가 요청된 항목을 찾지 못했어요.")
    }

    object Interrupted : ActionFact() {
        override fun detail() = tr("The step stopped when you took over the screen.", "사용자가 화면을 조작해 이 단계가 중지됐어요.")
    }

    object Waited : ActionFact() {
        override fun detail() = tr("$APP_NAME waited before continuing.", "${APP_NAME}가 잠시 기다렸어요.")
    }

    data class FilesMoved(val moved: Int, val matched: Int) : ActionFact() {
        override fun detail() = when (matched) {
            0 -> tr("No files matched.", "일치하는 파일이 없었어요.")
            1 -> if (moved == 1) tr("Moved the matching file.", "일치하는 파일을 옮겼어요.")
                else tr("Couldn't move the matching file.", "일치하는 파일을 옮기지 못했어요.")
            else -> tr("Moved $moved of $matched matching files.", "일치하는 파일 ${matched}개 중 ${moved}개를 옮겼어요.")
        }
    }

    data class ItemsTrashed(val moved: Int, val total: Int) : ActionFact() {
        override fun detail() = if (total == 1) tr("Moved the item to the trash.", "항목을 휴지통으로 옮겼어요.")
            else tr("Moved $moved of $total items to the trash.", "항목 ${total}개 중 ${moved}개를 휴지통으로 옮겼어요.")
    }

    object TextSubmitFailed : ActionFact() {
        override fun detail() = tr("$APP_NAME entered the text and couldn't submit it.", "텍스트를 입력했지만 제출하지 못했어요.")
    }

    class Native(private val outcome: PhoneOutcome) : ActionFact(unverified = outcome.unverified) {
        override fun detail() = outcome.text
    }

    /** [canObserve] requires an existing readable check after the action. A changed tree alone proves no effect. */
    class Dispatched(
        private val tool: String,
        override val canObserve: Boolean,
        override val repeatKey: Any? = null,
        /** Bounded control label for a delegated tap's tool output. Never part of the UI fact or instructions. */
        internal val helperTargetLabel: String? = null,
    ) : ActionFact(unverified = true) {
        override fun detail() = when (tool) {
            "tap" -> tr("$APP_NAME tapped the screen.", "${APP_NAME}가 화면을 탭했어요.")
            "long_press" -> tr("$APP_NAME pressed and held the screen.", "${APP_NAME}가 화면을 길게 눌렀어요.")
            "type_text" -> tr("$APP_NAME entered text.", "${APP_NAME}가 텍스트를 입력했어요.")
            "media_control" -> PhoneOutcome.mediaReadback(null).text
            "scroll" -> tr("$APP_NAME sent the scroll action.", "${APP_NAME}가 스크롤을 시도했어요.")
            "swipe", "drag", "pinch", "two_finger_swipe", "rotate" ->
                tr("$APP_NAME performed the gesture.", "${APP_NAME}가 화면에서 제스처를 수행했어요.")
            "open_app", "open_route", "open_uri" -> tr("$APP_NAME sent the request to open it.", "${APP_NAME}가 열기 요청을 보냈어요.")
            else -> tr("$APP_NAME sent the action to the phone.", "${APP_NAME}가 휴대폰에 동작을 요청했어요.")
        }
    }

    object AppVisible : ActionFact() {
        override fun detail() = tr("$APP_NAME saw the requested app in front.", "요청한 앱이 화면에 표시된 것을 확인했어요.")
    }

    class Checked(private val on: Boolean, override val repeatKey: Any?) : ActionFact() {
        override fun detail() = if (on) tr("The control was checked afterward.", "이후 해당 항목이 선택된 것을 확인했어요.")
            else tr("The control was unchecked afterward.", "이후 해당 항목의 선택이 해제된 것을 확인했어요.")
    }

    /** [sent] counts only substeps whose invocation completed, even if a later action partially ran and failed. */
    class Batch(val sent: Int, val total: Int, private val stop: ActionFact?, readable: Boolean) :
        ActionFact(unverified = stop == null && sent > 0, canObserve = stop == null && sent > 0 && readable) {
        override fun detail(): String {
            val counts = tr("$APP_NAME carried out $sent of $total actions.", "${APP_NAME}가 동작 ${total}개 중 ${sent}개를 수행했어요.")
            return if (stop == null) counts else "$counts ${stop.detail()}"
        }
    }
}

internal fun PhoneReply.actionFact() = outcome?.let { ActionFact.Native(it) } ?: when (this) {
    is PhoneReply.Ok -> ActionFact.Returned
    is PhoneReply.Failed -> ActionFact.Failed
    is PhoneReply.PermissionNeeded -> ActionFact.Permission
    PhoneReply.Cancelled -> ActionFact.Declined
}
