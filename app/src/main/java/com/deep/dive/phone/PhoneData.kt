package com.deep.dive.phone

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeParseException

data class LatLng(val lat: Double, val lng: Double)

/**
 * Gallery images only: a MediaStore image item, a Photo Picker item, or an image document of the media provider.
 * Other MediaStore collections (files, downloads, audio, video) and other providers are never thumbnailed, copied
 * or shared as photos.
 */
private val PHOTO_URI = Regex(
    """content://(?:""" +
        """media/[A-Za-z0-9_-]+/images/media/\d+""" +
        """|media/picker(?:_get_content)?/\d+/com\.android\.providers\.media\.photopicker/media/\d+""" +
        """|com\.android\.providers\.media\.photopicker/media/\d+""" +
        """|com\.android\.providers\.media\.documents/document/image(?::|%3A)\d+""" +
        """)""",
)

fun isPhotoUri(uri: String): Boolean = PHOTO_URI.matches(uri)

/** Parses an ISO date, local date-time or offset date-time; offsets are converted to [zone]. */
internal fun parseIso(s: String, zone: ZoneId = ZoneId.systemDefault()): LocalDateTime? {
    val t = s.trim()
    return try {
        OffsetDateTime.parse(t).atZoneSameInstant(zone).toLocalDateTime()
    } catch (e: DateTimeParseException) {
        try {
            LocalDateTime.parse(t)
        } catch (e: DateTimeParseException) {
            try {
                LocalDate.parse(t).atStartOfDay()
            } catch (e: DateTimeParseException) {
                null
            }
        }
    }
}
