package com.cloudorz.openmonitor.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.NavigateNext
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.cloudorz.openmonitor.R
import com.cloudorz.openmonitor.core.ui.hapticClickable
import com.cloudorz.openmonitor.core.ui.component.SettingsGroup

private const val QQ_CHANNEL_ID = "OpenMonitor1"
private const val QQ_CHANNEL_URL = "https://pd.qq.com/s/ft7tc3xae"

@Composable
fun CommunitySection() {
    SettingsGroup(
        title = stringResource(R.string.settings_group_community),
        items = listOf(
            { TelegramListItem() },
            { QqGroupListItem() },
            { QqChannelListItem() },
        ),
    )
}

@Composable
fun CommunityCompactListItem() {
    val context = LocalContext.current
    val qqNotInstalled = stringResource(R.string.qq_not_installed)
    val toastQqGroup = stringResource(R.string.community_toast_qq_group)
    val toastQqChannel = stringResource(R.string.community_toast_qq_channel)
    val toastTelegram = stringResource(R.string.community_toast_telegram)

    fun copyAndOpen(clipLabel: String, identifier: String, url: String, toast: String, onLaunchFailed: (() -> Unit)? = null) {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText(clipLabel, identifier))
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
            Toast.makeText(context, toast, Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            onLaunchFailed?.invoke()
        }
    }

    ListItem(
        colors = ListItemDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(1.dp),
            supportingColor = MaterialTheme.colorScheme.outline,
        ),
        headlineContent = { Text(stringResource(R.string.settings_group_community)) },
        supportingContent = { Text(stringResource(R.string.community_join_us)) },
        leadingContent = { Icon(Icons.Filled.Groups, contentDescription = null) },
        trailingContent = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CommunityChannelButton(
                    iconRes = R.drawable.ic_qq,
                    label = stringResource(R.string.community_label_qq_group),
                    contentDescription = stringResource(R.string.join_qq_group),
                    onClick = {
                        copyAndOpen(
                            clipLabel = "QQ Group",
                            identifier = CommunityLinks.QQ_GROUP_NUMBER,
                            url = CommunityLinks.QQ_GROUP_URL,
                            toast = toastQqGroup,
                            onLaunchFailed = {
                                Toast.makeText(context, qqNotInstalled, Toast.LENGTH_SHORT).show()
                            },
                        )
                    },
                )
                CommunityChannelButton(
                    iconRes = R.drawable.ic_qq_channel,
                    label = stringResource(R.string.community_label_qq_channel),
                    contentDescription = stringResource(R.string.join_qq_channel),
                    onClick = {
                        copyAndOpen(
                            clipLabel = "QQ Channel",
                            identifier = QQ_CHANNEL_ID,
                            url = QQ_CHANNEL_URL,
                            toast = toastQqChannel,
                        )
                    },
                )
                CommunityChannelButton(
                    iconRes = R.drawable.ic_telegram,
                    label = stringResource(R.string.community_label_telegram),
                    contentDescription = stringResource(R.string.join_telegram),
                    onClick = {
                        copyAndOpen(
                            clipLabel = "Telegram",
                            identifier = CommunityLinks.TELEGRAM_URL,
                            url = CommunityLinks.TELEGRAM_URL,
                            toast = toastTelegram,
                        )
                    },
                )
            }
        },
    )
}

@Composable
private fun CommunityChannelButton(
    iconRes: Int,
    label: String,
    contentDescription: String,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .hapticClickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = contentDescription,
            modifier = Modifier.size(22.dp),
        )
        Spacer(modifier = Modifier.size(2.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun TelegramListItem() {
    val context = LocalContext.current
    val copiedToast = stringResource(R.string.qq_group_copied)
    ListItem(
        modifier = Modifier.hapticClickable(onClick = {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, CommunityLinks.TELEGRAM_URL.toUri()))
            } catch (_: Exception) {}
        }),
        colors = ListItemDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(1.dp),
        ),
        headlineContent = { Text(stringResource(R.string.join_telegram)) },
        supportingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = CommunityLinks.TELEGRAM_URL,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(modifier = Modifier.width(4.dp))
                IconButton(
                    onClick = {
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                        clipboard?.setPrimaryClip(ClipData.newPlainText("Telegram", CommunityLinks.TELEGRAM_URL))
                        Toast.makeText(context, copiedToast, Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.size(20.dp),
                ) {
                    Icon(Icons.Filled.ContentCopy, null, modifier = Modifier.size(14.dp))
                }
            }
        },
        leadingContent = {
            Icon(
                painter = painterResource(R.drawable.ic_telegram),
                contentDescription = null,
                modifier = Modifier.size(24.dp),
            )
        },
        trailingContent = {
            Icon(Icons.AutoMirrored.Filled.NavigateNext, contentDescription = null)
        },
    )
}

@Composable
private fun QqGroupListItem() {
    val context = LocalContext.current
    val copiedToast = stringResource(R.string.qq_group_copied)
    val notInstalledToast = stringResource(R.string.qq_not_installed)
    ListItem(
        modifier = Modifier.hapticClickable(onClick = {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, CommunityLinks.QQ_GROUP_URL.toUri()))
            } catch (_: Exception) {
                Toast.makeText(context, notInstalledToast, Toast.LENGTH_SHORT).show()
            }
        }),
        colors = ListItemDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(1.dp),
        ),
        headlineContent = { Text(stringResource(R.string.join_qq_group)) },
        supportingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = CommunityLinks.QQ_GROUP_NUMBER,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(modifier = Modifier.width(4.dp))
                IconButton(
                    onClick = {
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                        clipboard?.setPrimaryClip(ClipData.newPlainText("QQ Group", CommunityLinks.QQ_GROUP_NUMBER))
                        Toast.makeText(context, copiedToast, Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.size(20.dp),
                ) {
                    Icon(Icons.Filled.ContentCopy, null, modifier = Modifier.size(14.dp))
                }
            }
        },
        leadingContent = {
            Icon(
                painter = painterResource(R.drawable.ic_qq),
                contentDescription = null,
                modifier = Modifier.size(24.dp),
            )
        },
        trailingContent = {
            Icon(Icons.AutoMirrored.Filled.NavigateNext, contentDescription = null)
        },
    )
}

@Composable
private fun QqChannelListItem() {
    val context = LocalContext.current
    val copiedToast = stringResource(R.string.qq_channel_copied)
    ListItem(
        modifier = Modifier.hapticClickable(onClick = {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, QQ_CHANNEL_URL.toUri()))
            } catch (_: Exception) {
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                clipboard?.setPrimaryClip(ClipData.newPlainText("QQ Channel", QQ_CHANNEL_URL))
                Toast.makeText(context, copiedToast, Toast.LENGTH_SHORT).show()
            }
        }),
        colors = ListItemDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(1.dp),
        ),
        headlineContent = { Text(stringResource(R.string.join_qq_channel)) },
        supportingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = QQ_CHANNEL_ID,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(modifier = Modifier.width(4.dp))
                IconButton(
                    onClick = {
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                        clipboard?.setPrimaryClip(ClipData.newPlainText("QQ Channel", QQ_CHANNEL_ID))
                        Toast.makeText(context, copiedToast, Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.size(20.dp),
                ) {
                    Icon(Icons.Filled.ContentCopy, null, modifier = Modifier.size(14.dp))
                }
            }
        },
        leadingContent = {
            Icon(
                painter = painterResource(R.drawable.ic_qq_channel),
                contentDescription = null,
                modifier = Modifier.size(24.dp),
            )
        },
        trailingContent = {
            Icon(Icons.AutoMirrored.Filled.NavigateNext, contentDescription = null)
        },
    )
}
