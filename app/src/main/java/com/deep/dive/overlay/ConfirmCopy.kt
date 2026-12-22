package com.deep.dive.overlay

import com.deep.dive.agent.FileModule
import com.deep.dive.i18n.tr
import com.deep.dive.phone.AlarmTool
import com.deep.dive.phone.CallTool
import com.deep.dive.phone.ContactAdder
import com.deep.dive.phone.SmsTool
import com.deep.dive.risk.RiskCategory

/** Wording of a confirmation card, on the overlay. */
data class ConfirmCopy(
    /** The small coloured label, e.g. "삭제 확인". */
    val kicker: String,
    val question: String,
    /** Detail lines for the grey box under the question. */
    val details: List<String>,
    /** Details are paths and are drawn in the mono font. */
    val monoDetails: Boolean,
    val note: String?,
    val allowLabel: String,
)

fun confirmCopy(category: RiskCategory, summary: String): ConfirmCopy {
    val trash = if (category == RiskCategory.DELETE) FileModule.parseTrash(summary) else null
    if (trash != null) {
        val (paths, extra) = trash
        val total = paths.size + extra
        return ConfirmCopy(
            kicker = tr("Confirm delete", "삭제 확인"),
            question = tr("Move $total file${if (total == 1) "" else "s"} to the trash?", "파일 ${total}개를 휴지통으로 옮길까요?"),
            details = paths + listOfNotNull(if (extra > 0) tr("$extra more", "외 ${extra}개") else null),
            monoDetails = true,
            note = tr("Moves them to the app's trash folder (.PhoneUseTrash). You can restore them later.", "앱 휴지통 폴더(.PhoneUseTrash)로 옮겨요. 나중에 되돌릴 수 있어요."),
            allowLabel = tr("Move to trash", "휴지통으로 옮기기"),
        )
    }
    if (category == RiskCategory.SEND && summary.startsWith(SmsTool.CONFIRM_PREFIX)) {
        // Who it goes to (the number, or "name (number)"), then the whole text as it will go out (the details box scrolls).
        val rest = summary.removePrefix(SmsTool.CONFIRM_PREFIX)
        val to = rest.substringBefore('\n').trim()
        val named = to.any(Char::isLetter)
        val body = rest.substringAfter('\n', "")
        return ConfirmCopy(
            kicker = tr("Confirm text message", "문자 전송 확인"),
            question = tr("Send this text to $to?", if (named) "${to}에게 이 문자를 보낼까요?" else "${to}에 이 문자를 보낼까요?"),
            details = listOf(body),
            monoDetails = false,
            note = tr("To $to · ${body.length} characters", "${if (named) "받는 사람" else "받는 번호"} $to · ${body.length}자"),
            allowLabel = tr("Send", "보내기"),
        )
    }
    if (category == RiskCategory.SEND && summary.startsWith(CallTool.CONFIRM_PREFIX)) {
        val rest = summary.removePrefix(CallTool.CONFIRM_PREFIX)
        val number = rest.substringBefore('\n').trim()
        val name = rest.substringAfter('\n', "").trim()
        return ConfirmCopy(
            kicker = tr("Confirm call", "전화 확인"),
            question = if (name.isEmpty()) tr("Call $number?", "${number}에 전화할까요?") else tr("Call $name?", "${name}에게 전화할까요?"),
            details = if (name.isEmpty()) emptyList() else listOf(number),
            monoDetails = false,
            note = tr("The call starts right away.", "허용하면 바로 전화가 걸려요."),
            allowLabel = tr("Call", "전화 걸기"),
        )
    }
    if (category == RiskCategory.CHANGE && summary.startsWith(AlarmTool.ALARM_PREFIX)) {
        // The time, then the repeat days and the name when there are any.
        val lines = summary.removePrefix(AlarmTool.ALARM_PREFIX).split('\n').map { it.trim() }
        val time = lines.first()
        return ConfirmCopy(
            kicker = tr("Confirm alarm", "알람 확인"),
            question = tr("Set an alarm for $time?", "${time}에 알람을 맞출까요?"),
            details = lines.drop(1).filter { it.isNotEmpty() },
            monoDetails = false,
            note = null,
            allowLabel = tr("Set", "맞추기"),
        )
    }
    if (category == RiskCategory.CHANGE && summary.startsWith(AlarmTool.TIMER_PREFIX)) {
        val lines = summary.removePrefix(AlarmTool.TIMER_PREFIX).split('\n').map { it.trim() }
        val length = lines.first()
        return ConfirmCopy(
            kicker = tr("Confirm timer", "타이머 확인"),
            question = tr("Start a $length timer?", "$length 타이머를 시작할까요?"),
            details = lines.drop(1).filter { it.isNotEmpty() },
            monoDetails = false,
            note = null,
            allowLabel = tr("Start", "시작"),
        )
    }
    if (category == RiskCategory.CHANGE && summary.startsWith(ContactAdder.CONFIRM_PREFIX)) {
        return ConfirmCopy(
            kicker = tr("Confirm new contact", "연락처 저장 확인"),
            question = tr("Save this contact?", "이 연락처를 저장할까요?"),
            details = summary.removePrefix(ContactAdder.CONFIRM_PREFIX).split('\n').map { it.trim() }.filter { it.isNotEmpty() },
            monoDetails = false,
            note = null,
            allowLabel = tr("Save", "저장"),
        )
    }
    val details = listOf(summary.trim()).filter { it.isNotEmpty() }
    return when (category) {
        RiskCategory.MONEY -> ConfirmCopy(tr("Confirm payment", "결제 확인"), tr("This leads to a payment. Continue?", "결제로 이어지는 동작이에요. 진행할까요?"), details, false, null, tr("Allow payment", "결제 허용"))
        RiskCategory.SECURITY -> ConfirmCopy(tr("Confirm security action", "보안 확인"), tr("This affects your account or permissions. Continue?", "계정·권한에 관한 동작이에요. 진행할까요?"), details, false, null, tr("Allow", "허용"))
        RiskCategory.DELETE -> ConfirmCopy(tr("Confirm delete", "삭제 확인"), tr("This deletes something. Continue?", "지우는 동작이에요. 진행할까요?"), details, false, null, tr("Allow delete", "삭제 허용"))
        RiskCategory.SEND -> ConfirmCopy(tr("Confirm send", "전송 확인"), tr("Send it as is?", "이대로 보낼까요?"), details, false, null, tr("Send", "보내기"))
        RiskCategory.CHANGE -> ConfirmCopy(tr("Confirm change", "변경 확인"), tr("This changes a phone setting. Go ahead?", "폰 설정을 바꿔요. 이대로 할까요?"), details, false, null, tr("Continue", "진행"))
    }
}

/** "tap: ", "type_text: " in front of what a screen step touches (see ToolExecutor.cardControl). */
private val TOOL_PREFIX = Regex("""^[a-z_]+: """)

/**
 * A confirmation in one or two short lines, for the card of a call and for the voice: "Send?" and the message, "Delete?"
 * and what the dialog says. With only a button's name to go by, it says which button and what that may do.
 */
fun approvalQuestion(category: RiskCategory, summary: String): String {
    val copy = confirmCopy(category, summary)
    val text = summary.trim()
    // The tools that say themselves what they do have a question of their own.
    if (copy.details != listOf(text)) return (listOf(copy.question) + copy.details.filter { it.isNotBlank() }).joinToString("\n")
    val typed = listOf("Type and send: ", "입력 후 전송: ").firstOrNull { text.startsWith(it) }
    val step = text.replaceFirst(TOOL_PREFIX, "")
    val quoted = if (typed != null) text.removePrefix(typed) else step.indexOf(" — \"").takeIf { it >= 0 }?.let { step.substring(it + 3) }
    if (quoted == null && step != text) {
        val may = when (category) {
            RiskCategory.MONEY -> tr("It may cost money.", "돈이 나갈 수 있어요.")
            RiskCategory.DELETE -> tr("It may delete something for good.", "완전히 지워질 수 있어요.")
            RiskCategory.SEND -> tr("It may send or post something.", "보내거나 올릴 수 있어요.")
            RiskCategory.SECURITY, RiskCategory.CHANGE -> ""
        }
        return when (text.substringBefore(':')) {
            "swipe", "two_finger_swipe" -> tr("Swipe from “$step”? $may", "“$step”에서 쓸어넘길까요? $may")
            "drag" -> tr("Drag from “$step”? $may", "“$step”에서 드래그할까요? $may")
            "long_press" -> tr("Press and hold “$step”? $may", "“$step” 길게 누를까요? $may")
            else -> tr("Tap “$step”? $may", "“$step” 누를까요? $may")
        }.trim()
    }
    val ask = when (category) {
        RiskCategory.MONEY -> tr("Pay?", "결제할까요?")
        RiskCategory.DELETE -> tr("Delete?", "삭제할까요?")
        RiskCategory.SEND -> tr("Send?", "보낼까요?")
        RiskCategory.SECURITY, RiskCategory.CHANGE -> tr("Go ahead?", "진행할까요?")
    }
    return "$ask\n${quoted ?: text}"
}
