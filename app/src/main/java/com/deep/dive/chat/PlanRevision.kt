package com.deep.dive.chat

import com.deep.dive.i18n.tr

enum class PlanStatus(val wire: String, val mark: String, val en: String, val ko: String) {
    PENDING("pending", "[ ]", "Pending", "대기 중"),
    IN_PROGRESS("in_progress", "[>]", "In progress", "진행 중"),
    DONE("done", "[x]", "Done", "완료");

    val label get() = tr(en, ko)
}

data class PlanItem(val text: String, val status: PlanStatus) {
    val label get() = text.ifBlank { tr("Untitled step", "이름 없는 단계") }
    val line get() = "${status.label} · $label"
}

data class PlanRevision(val items: List<PlanItem>) {
    val currentItem get() = items.firstOrNull { it.status == PlanStatus.IN_PROGRESS && it.text.isNotBlank() }?.text
    val checklist get() = items.joinToString("\n") { it.line }
    val heading get() = currentItem?.let { tr("Plan · $it", "계획 · $it") } ?: tr("Plan update", "계획 업데이트")

    fun asStep() = StepLog(heading, checklist)
}
