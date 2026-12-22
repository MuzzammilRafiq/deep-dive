package com.deep.dive.agent

import com.deep.dive.BuildConfig.APP_NAME
import com.deep.dive.i18n.tr

/** The tool-result note telling the model where the user allows a missing permission. The names follow the app language. */
object PermissionNote {
    fun text(head: String, label: String): String =
        "$head. Tell the user in one short sentence to open ${tr("$APP_NAME > Settings > Phone permissions", "$APP_NAME > 설정 > 폰 권한")} and allow $label, then call finish."
}
