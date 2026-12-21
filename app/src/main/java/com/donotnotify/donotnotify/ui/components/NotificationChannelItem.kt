package com.donotnotify.donotnotify.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.donotnotify.donotnotify.R
import com.donotnotify.donotnotify.SimpleNotification
import com.donotnotify.donotnotify.channelLabel

/**
 * The channel line of both notification details dialogs: a caption and the channel's name on one
 * tappable line that leads to the channel's page in system settings, where it can be turned off.
 * Long-pressing copies the name. Absent when the channel is unknown (entries saved before
 * channels were recorded, Android 7).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun NotificationChannelItem(notification: SimpleNotification, modifier: Modifier = Modifier) {
    val value = notification.channelLabel() ?: return
    val context = LocalContext.current
    val label = stringResource(R.string.channel)
    val copiedMsg = stringResource(R.string.toast_copied_to_clipboard)
    val settingsIntent = channelSettingsIntent(notification)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .combinedClickable(
                onClickLabel = stringResource(R.string.open_channel_settings),
                onClick = {
                    settingsIntent?.let { runCatching { context.startActivity(it) } }
                },
                onLongClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
                    Toast.makeText(context, copiedMsg, Toast.LENGTH_SHORT).show()
                }
            )
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        if (settingsIntent != null) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun channelSettingsIntent(notification: SimpleNotification): Intent? {
    val packageName = notification.packageName
    val channelId = notification.channelId
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageName.isNullOrBlank() || channelId.isNullOrBlank()) {
        return null
    }
    return Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        .putExtra(Settings.EXTRA_CHANNEL_ID, channelId)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
