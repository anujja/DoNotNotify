package com.donotnotify.donotnotify.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.donotnotify.donotnotify.AppInfoStorage
import com.donotnotify.donotnotify.R
import com.donotnotify.donotnotify.SimpleNotification

/**
 * Details of a Blocked notification: the same layout as the History dialog, with View Rule as
 * the primary action when the rule that blocked it is still known.
 */
@Composable
fun NotificationDetailsDialog(
    notification: SimpleNotification,
    appInfoStorage: AppInfoStorage,
    onDismiss: () -> Unit,
    onViewRule: (() -> Unit)? = null
) {
    Dialog(onDismissRequest = onDismiss) {
        Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
            Column(
                modifier = Modifier
                    .padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 12.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                NotificationDetailsContent(notification, appInfoStorage)

                if (onViewRule != null) {
                    Button(
                        onClick = onViewRule,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 20.dp)
                    ) {
                        Text(stringResource(R.string.view_rule))
                    }
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = if (onViewRule != null) 4.dp else 12.dp)
                ) {
                    Text(stringResource(R.string.close))
                }
            }
        }
    }
}
