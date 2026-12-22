package com.deep.dive.phone

import android.content.Context
import com.deep.dive.BuildConfig.APP_NAME
import com.deep.dive.BuildConfig
import com.deep.dive.agent.PhoneAccess
import com.deep.dive.model.ModelClient
import okhttp3.OkHttpClient

/** The Android side of [PhoneAccess]. One [Geocoder] per process, so Nominatim's one-a-second rule holds across runs. */
object AndroidPhone {
    @Volatile private var geocoder: Geocoder? = null

    fun geocoder(http: OkHttpClient): Geocoder =
        geocoder ?: synchronized(this) {
            geocoder ?: Geocoder(http, userAgent = "$APP_NAME/${BuildConfig.VERSION_NAME} (Android)").also { geocoder = it }
        }

    /**
     * [vision] is a model client for photos_look (without hosted tools); null leaves it unable to see.
     */
    fun access(
        context: Context,
        http: OkHttpClient,
        vision: ModelClient? = null,
    ): PhoneAccess {
        val geo = geocoder(http)
        fun declares(permission: String) = Declared.has(context, "android.permission.$permission")
        val contactsReadable = declares("READ_CONTACTS")
        return PhoneAccess(
            location = LocationTool(AndroidLocationSource(context)) { lat, lng -> geo.reverse(lat, lng) },
            places = geo,
            contacts = if (contactsReadable) ContactsTool(AndroidContactsSource(context)) else null,
            calendar = CalendarTool(AndroidCalendarSource(context)),
            alarms = AlarmTool(AndroidAlarmSource(context)),
            photos = PhotosTool(AndroidPhotoSource(context), vision?.let { ModelPhotoVision(it) }, bounds = geo),
            calls = if (declares("CALL_PHONE")) CallTool(AndroidCallSource(context), RecipientResolver(AndroidContactsSource(context))) else null,
            controls = ControlsTool(AndroidControlsSource(context)),
            callLog = if (declares("READ_CALL_LOG")) CallLogTool(AndroidCallLogSource(context)) else null,
            contactAdder = if (declares("WRITE_CONTACTS")) ContactAdder(AndroidContactWriter(context), AndroidContactsSource(context)) else null,
        )
    }
}
