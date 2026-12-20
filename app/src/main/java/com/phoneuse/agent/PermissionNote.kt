package com.phoneuse.agent

import com.phoneuse.i18n.tr

/** The tool-result note telling the model where the user allows a missing permission. The names follow the app language. */
object PermissionNote {
    fun text(head: String, label: String): String =
        "$head. Tell the user in one short sentence to open ${tr("VD > Settings > Phone permissions", "VD > 설정 > 폰 권한")} and allow $label, then call finish."
}
