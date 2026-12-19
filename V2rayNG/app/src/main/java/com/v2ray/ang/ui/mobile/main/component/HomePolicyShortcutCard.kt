package com.v2ray.ang.ui.mobile.main.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.v2ray.ang.R
import com.v2ray.ang.ui.mobile.PolicyOverview
import com.v2ray.ang.ui.mobile.PolicySummary

private val PANEL_SHAPE = RoundedCornerShape(24.dp)
private val POLICY_ROW_SHAPE = RoundedCornerShape(16.dp)

/**
 * Unified home header: connection state and action, current default outbound, and the traffic
 * policy shortcut. The status area tests the current server, the round button starts/stops the
 * service, and the lower row opens the traffic policy screen.
 */
@Composable
fun HomeStatusPanel(
    displayText: String,
    isRunning: Boolean,
    overview: PolicyOverview?,
    onToggleService: () -> Unit,
    onTestConnection: () -> Unit,
    onPolicyClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val containerColor = if (isRunning) colors.primaryContainer else colors.surfaceContainerHigh
    val contentColor = if (isRunning) colors.onPrimaryContainer else colors.onSurface
    val mutedColor = contentColor.copy(alpha = 0.72f)

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = PANEL_SHAPE,
        color = containerColor,
        contentColor = contentColor,
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = if (compact) 8.dp else 12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable(role = Role.Button, onClick = onTestConnection)
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(if (isRunning) colors.primary else colors.outline)
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = displayText,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            color = contentColor,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (compact) {
                            Text(
                                text = policyDefaultText(overview),
                                style = MaterialTheme.typography.bodySmall,
                                color = mutedColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                Spacer(Modifier.width(12.dp))
                if (compact) {
                    IconButton(onClick = onPolicyClick) {
                        Icon(
                            painter = painterResource(R.drawable.ic_routing_24dp),
                            contentDescription = stringResource(R.string.home_policy_shortcut_title),
                            tint = contentColor,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                }
                FilledIconButton(
                    onClick = onToggleService,
                    modifier = Modifier.size(if (compact) 48.dp else 56.dp),
                    shape = CircleShape,
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = if (isRunning) colors.error else colors.primary,
                        contentColor = if (isRunning) colors.onError else colors.onPrimary
                    )
                ) {
                    Icon(
                        painter = painterResource(
                            if (isRunning) R.drawable.ic_stop_24dp else R.drawable.ic_play_24dp
                        ),
                        contentDescription = stringResource(
                            if (isRunning) R.string.acc_stop else R.string.acc_start
                        ),
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

            if (!compact) {
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 8.dp),
                    color = contentColor.copy(alpha = 0.12f)
                )

                HomePolicyShortcutCard(
                    overview = overview,
                    onClick = onPolicyClick,
                    contentColor = contentColor,
                    mutedColor = mutedColor,
                )
            }
        }
    }
}

@Composable
private fun policyDefaultText(overview: PolicyOverview?): String {
    val context = LocalContext.current
    return if (overview == null) {
        stringResource(R.string.home_policy_shortcut_summary)
    } else {
        stringResource(
            R.string.home_policy_default_line,
            PolicySummary.defaultText(context, overview.snapshot.selected),
        )
    }
}

@Composable
fun HomePolicyShortcutCard(
    overview: PolicyOverview?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    mutedColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    showDefault: Boolean = true,
    showMeta: Boolean = true,
) {
    val context = LocalContext.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(POLICY_ROW_SHAPE)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_routing_24dp),
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.home_policy_shortcut_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (showDefault) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = policyDefaultText(overview),
                    style = if (overview == null) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
                    color = if (overview == null) mutedColor else contentColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (showMeta && overview != null) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = PolicySummary.homeRulesText(context, overview),
                    style = MaterialTheme.typography.labelSmall,
                    color = mutedColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Icon(
            painter = painterResource(R.drawable.ic_expand_more_24dp),
            contentDescription = null,
            tint = mutedColor,
            modifier = Modifier
                .size(20.dp)
                .rotate(-90f),
        )
    }
}
