package com.cloudorz.openmonitor.ui.user

import android.content.Intent
import com.cloudorz.openmonitor.ui.component.AppIcon
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.cloudorz.openmonitor.BuildConfig
import com.cloudorz.openmonitor.R
import com.cloudorz.openmonitor.core.ui.hapticClick
import com.cloudorz.openmonitor.ui.CommunitySection

@Composable
fun AboutScreen() {
    val context = LocalContext.current
    val view = LocalView.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(24.dp))

        // ── App Header ──
        AppIcon(size = 72.dp)

        Spacer(Modifier.height(16.dp))

        Text(
            text = "OpenMonitor",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
        )

        Spacer(Modifier.height(4.dp))

        Text(
            text = BuildConfig.VERSION_NAME,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(12.dp))

        Text(
            text = stringResource(R.string.app_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 8.dp),
        )

        Spacer(Modifier.height(28.dp))

        // ── Build Info Card ──
        BuildInfoCard()

        Spacer(Modifier.height(14.dp))

        Spacer(Modifier.height(24.dp))

        // ── Links ──
        OutlinedButton(
            onClick = {
                view.hapticClick()
                try {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, "https://github.com/1orz/OpenMonitor".toUri()),
                    )
                } catch (_: Exception) {}
            },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_github),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.about_source_code))
        }

        Spacer(Modifier.height(8.dp))

        // ── Community ──
        CommunitySection()

        Spacer(Modifier.height(32.dp))
    }
}

// ─── Build Info Card ─────────────────────────────────────────────────────────

/**
 * Compact one-line build info: "版本: x · 提交: abc · 作者: 1orz" where
 * the author's name is a tappable hyperlink to their GitHub profile.
 * License row dropped — license metadata lives in the open-source
 * licenses screen and the README, repeating it here adds noise.
 */
@Composable
private fun BuildInfoCard() {
    val labelStyle = MaterialTheme.typography.bodySmall
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val onSurface = MaterialTheme.colorScheme.onSurface
    val primary = MaterialTheme.colorScheme.primary

    // Resolve resources up-front; `buildAnnotatedString { }` body isn't
    // a @Composable scope so stringResource can't be called inside.
    val versionLabel = stringResource(R.string.about_version)
    val commitLabel = stringResource(R.string.about_commit)
    val authorLabel = stringResource(R.string.about_author)

    val labelSpan = labelStyle.toSpanStyle().copy(color = onSurfaceVariant)
    val valueSpan = SpanStyle(fontFamily = FontFamily.Monospace, color = onSurface)
    val sepSpan = SpanStyle(color = onSurfaceVariant)
    val linkStyles = TextLinkStyles(
        style = SpanStyle(
            color = primary,
            textDecoration = TextDecoration.Underline,
        ),
    )

    val text = buildAnnotatedString {
        // Version
        withStyle(labelSpan) { append("$versionLabel: ") }
        withStyle(valueSpan) { append(BuildConfig.VERSION_NAME) }

        withStyle(sepSpan) { append("  ·  ") }

        // Commit
        withStyle(labelSpan) { append("$commitLabel: ") }
        withStyle(valueSpan) { append(BuildConfig.GIT_COMMIT) }

        withStyle(sepSpan) { append("  ·  ") }

        // Author (linked → user's GitHub profile)
        withStyle(labelSpan) { append("$authorLabel: ") }
        withLink(LinkAnnotation.Url(url = "https://github.com/1orz", styles = linkStyles)) {
            append("1orz")
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
        )
    }
}
