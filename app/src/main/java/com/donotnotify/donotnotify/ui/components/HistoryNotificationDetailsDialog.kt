package com.donotnotify.donotnotify.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.text.format.DateUtils
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.donotnotify.donotnotify.AppInfoStorage
import com.donotnotify.donotnotify.R
import com.donotnotify.donotnotify.SimpleNotification
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Details of a History notification, laid out like the notification itself (no field labels),
 * with Create Rule as the primary action.
 */
@Composable
fun HistoryNotificationDetailsDialog(
    notification: SimpleNotification,
    isActionAvailable: Boolean,
    appInfoStorage: AppInfoStorage,
    onDismiss: () -> Unit,
    onTriggerAction: () -> Unit,
    onCreateRule: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
            Column(
                modifier = Modifier
                    .padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 12.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                NotificationDetailsContent(notification, appInfoStorage)

                // Create Rule is the dialog's primary action: the only filled button, full-width
                // so the label never wraps. Open appears only when the notification's action is
                // still available.
                Button(
                    onClick = onCreateRule,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 20.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(stringResource(R.string.create_rule))
                }

                Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                    TextButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.close))
                    }
                    if (isActionAvailable) {
                        TextButton(onClick = onTriggerAction, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.open))
                        }
                    }
                }
            }
        }
    }
}

/**
 * What both details dialogs show: the app and when the notification arrived, its title and text
 * (long-press copies either), and the channel it came from.
 */
@Composable
internal fun NotificationDetailsContent(notification: SimpleNotification, appInfoStorage: AppInfoStorage) {
    val context = LocalContext.current
    val appIcon by produceState<Bitmap?>(initialValue = null, key1 = notification.packageName) {
        val packageName = notification.packageName ?: return@produceState
        value = withContext(Dispatchers.IO) { appInfoStorage.getAppIcon(packageName) }
    }
    val time = DateUtils.formatDateTime(
        context,
        notification.timestamp,
        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH
    )

    Row(verticalAlignment = Alignment.CenterVertically) {
        appIcon?.let { icon ->
            Image(
                bitmap = icon.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.onSurfaceVariant)
            )
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            text = notification.appLabel ?: notification.packageName.orEmpty(),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        Text(
            text = "  ·  $time",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
    }

    Spacer(modifier = Modifier.height(16.dp))
    if (!notification.title.isNullOrBlank()) {
        CopyableText(
            text = notification.title,
            copyLabel = stringResource(R.string.label_title),
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface
        )
    }
    if (!notification.text.isNullOrBlank()) {
        CopyableText(
            text = notification.text,
            copyLabel = stringResource(R.string.label_text),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp)
        )
    }

    NotificationChannelItem(notification, modifier = Modifier.padding(top = 12.dp))
}

/** Text that copies itself to the clipboard on long-press. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CopyableText(
    text: String,
    copyLabel: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val copiedMsg = stringResource(R.string.toast_copied_to_clipboard)
    Text(
        text = text,
        style = style,
        color = color,
        modifier = modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = {},
                onLongClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText(copyLabel, text))
                    Toast.makeText(context, copiedMsg, Toast.LENGTH_SHORT).show()
                }
            )
    )
}
