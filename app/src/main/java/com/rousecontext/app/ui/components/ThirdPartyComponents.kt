package com.rousecontext.app.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Campaign
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rousecontext.app.R
import com.rousecontext.app.thirdparty.InstallSource
import com.rousecontext.app.thirdparty.ThirdPartyApp
import com.rousecontext.app.thirdparty.ThirdPartyLabel
import com.rousecontext.app.thirdparty.longLabel
import com.rousecontext.app.thirdparty.shortLabel
import com.rousecontext.app.ui.format.ThirdPartyFormat
import com.rousecontext.app.ui.theme.LocalExtendedColors

/*
 * Shared pieces for third-party MCP providers (#851), as approved in the #845
 * mockups: the outlined "Third-party" chip (never Rouse amber), the verified
 * install-source line, app and built-in icon tiles, and the warning badge.
 */

private val CHIP_CORNER = 10.dp

/** The "Third-party" label used on every surface: outlined, with a puzzle piece. */
/** The text of a [ThirdPartyLabel]: the app's name, or "Removed app" (#875, #880). */
@Composable
fun ThirdPartyLabel.text(): String = when (this) {
    is ThirdPartyLabel.Named -> name
    ThirdPartyLabel.Removed -> stringResource(R.string.third_party_removed_app)
}

@Composable
fun ThirdPartyChip(modifier: Modifier = Modifier) {
    val fg = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(CHIP_CORNER))
            .border(1.dp, fg.copy(alpha = CHIP_BORDER_ALPHA), RoundedCornerShape(CHIP_CORNER))
            .padding(horizontal = 6.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Outlined.Extension,
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(12.dp)
        )
        Spacer(Modifier.width(4.dp))
        Text(
            stringResource(R.string.third_party_chip),
            style = MaterialTheme.typography.labelSmall,
            color = fg
        )
    }
}

/** "[Third-party] from F-Droid": the chip plus the verified install source. */
@Composable
fun ThirdPartySourceLine(source: InstallSource?, modifier: Modifier = Modifier) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        ThirdPartyChip()
        if (source != null) {
            Spacer(Modifier.width(8.dp))
            Text(
                installSourceShort(source),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
fun installSourceShort(source: InstallSource): String = stringResource(source.shortLabel())

@Composable
fun installSourceLong(source: InstallSource): String = stringResource(source.longLabel())

/** "7C:CD:2D:5A … 91:0E:44:B3" for a SHA-256 fingerprint. */
@Composable
fun shortFingerprint(hex: String): String {
    val (head, tail) = ThirdPartyFormat.fingerprintParts(hex)
    return if (tail ==
        null
    ) {
        head
    } else {
        stringResource(R.string.third_party_fingerprint_short, head, tail)
    }
}

/** "2 MB", "38 KB" or "512 bytes" (binary units). */
@Composable
fun formattedSize(bytes: Long): String {
    val (number, unit) = ThirdPartyFormat.size(bytes)
    return stringResource(
        when (unit) {
            ThirdPartyFormat.SizeUnit.MB -> R.string.third_party_size_mb
            ThirdPartyFormat.SizeUnit.KB -> R.string.third_party_size_kb
            ThirdPartyFormat.SizeUnit.BYTES -> R.string.third_party_size_bytes
        },
        number
    )
}

/**
 * A third-party app's launcher icon, or (when none could be loaded) a tile
 * with its initial on a colour derived from the package name. Never Rouse amber.
 */
@Composable
fun AppIconTile(app: ThirdPartyApp, size: Dp = 40.dp, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(size / 4)
    val icon = app.icon
    if (icon != null) {
        Image(
            bitmap = icon,
            contentDescription = null,
            modifier = modifier
                .size(size)
                .clip(shape)
        )
        return
    }
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(letterTileColor(app.packageName)),
        contentAlignment = Alignment.Center
    ) {
        Text(
            app.name.trim().take(1).uppercase(),
            color = Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = (size.value / 2).sp
        )
    }
}

/** Built-in integrations get a Rouse-styled glyph tile, so every row has an icon. */
@Composable
fun BuiltInIconTile(integrationId: String, size: Dp = 40.dp, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(size / 4))
            .background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            builtInIcon(integrationId),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(size * BUILT_IN_GLYPH_RATIO)
        )
    }
}

/** The glyph for a built-in integration id. */
fun builtInIcon(integrationId: String): ImageVector = when (integrationId) {
    "health" -> Icons.Default.Favorite
    "notifications" -> Icons.Default.Notifications
    "outreach" -> Icons.Default.Campaign
    "usage" -> Icons.Default.BarChart
    else -> Icons.Default.Extension
}

/** A small rounded warning-coloured badge, e.g. "Update needed". */
@Composable
fun WarningBadge(
    text: String,
    icon: ImageVector = Icons.Default.Warning,
    modifier: Modifier = Modifier
) {
    val ext = LocalExtendedColors.current
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(CHIP_CORNER))
            .background(ext.warningContainer)
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = ext.onWarningContainer,
            modifier = Modifier.size(12.dp)
        )
        Spacer(Modifier.width(4.dp))
        Text(text, style = MaterialTheme.typography.labelSmall, color = ext.onWarningContainer)
    }
}

/** A status label with an icon above a smaller explanation, end-aligned. */
@Composable
fun StatusWithIcon(icon: ImageVector, label: String, sub: String, tint: Color) {
    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.Center) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(4.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, color = tint)
        }
        Text(
            sub,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

private const val CHIP_BORDER_ALPHA = 0.6f
private const val BUILT_IN_GLYPH_RATIO = 0.55f

/**
 * Muted, non-amber tile colours for providers without a loadable icon. Picked
 * by package-name hash so an app keeps its colour across screens.
 */
private val LETTER_TILE_COLORS = listOf(
    Color(0xFF2E7D6B),
    Color(0xFF8D5524),
    Color(0xFF6A5ACD),
    Color(0xFF00838F),
    Color(0xFF5D6D7E),
    Color(0xFF7B4F9D)
)

private fun letterTileColor(packageName: String): Color =
    LETTER_TILE_COLORS[Math.floorMod(packageName.hashCode(), LETTER_TILE_COLORS.size)]
