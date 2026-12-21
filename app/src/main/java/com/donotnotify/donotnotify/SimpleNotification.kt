package com.donotnotify.donotnotify

import android.os.Parcelable
import androidx.annotation.Keep
import kotlinx.parcelize.Parcelize
import java.util.UUID

@Keep
@Parcelize
data class SimpleNotification(
    val appLabel: String?,
    val packageName: String?,
    val title: String?,
    val text: String?,
    val timestamp: Long,
    val wasOngoing: Boolean = false,
    val id: String? = UUID.randomUUID().toString(),
    /** The channel the app posted to (Android 8+). Null on older entries and older devices. */
    val channelId: String? = null,
    /** The channel's user-visible name as it was when the notification arrived. */
    val channelName: String? = null
) : Parcelable

/** What to show for the channel: its name, else its id, else null when the channel is unknown. */
fun SimpleNotification.channelLabel(): String? =
    channelName?.takeIf { it.isNotBlank() } ?: channelId?.takeIf { it.isNotBlank() }
