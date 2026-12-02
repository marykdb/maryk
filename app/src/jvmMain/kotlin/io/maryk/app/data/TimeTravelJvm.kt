package io.maryk.app.data

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toJavaZoneId
import kotlinx.datetime.toKotlinUtcOffset

internal actual fun validTimeTravelOffsets(time: LocalDateTime, zone: TimeZone): List<UtcOffset> =
    zone.toJavaZoneId().rules.getValidOffsets(time.toJavaLocalDateTime()).map { it.toKotlinUtcOffset() }
