package org.thoughtcrime.securesms.groups.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import network.loki.messenger.R
import org.thoughtcrime.securesms.groups.GroupCapacityLevel
import org.thoughtcrime.securesms.groups.groupCapacityLevel
import org.thoughtcrime.securesms.ui.qaTag
import org.thoughtcrime.securesms.ui.theme.LocalColors
import org.thoughtcrime.securesms.ui.theme.LocalDimensions
import org.thoughtcrime.securesms.ui.theme.LocalType
import org.thoughtcrime.securesms.ui.theme.PreviewTheme
import org.thoughtcrime.securesms.ui.theme.primaryGreen

/**
 * Shows "{count}/{limit}" beside a short bar that fills as the group does, centred in the width it
 * is given. [count] may include members that are selected but not added yet.
 *
 * The bar turns orange once the group is nearly full and red once it is full; the count turns red
 * only then.
 */
@Composable
fun GroupMemberCapacity(
    count: Int,
    limit: Int,
    modifier: Modifier = Modifier,
) {
    val level = groupCapacityLevel(count, limit)
    val colors = LocalColors.current
    val barColor: Color = when (level) {
        GroupCapacityLevel.NORMAL -> primaryGreen
        GroupCapacityLevel.NEARLY_FULL -> colors.warning
        GroupCapacityLevel.FULL -> colors.danger
    }

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "$count/$limit",
            modifier = Modifier.qaTag(R.string.qa_group_member_count),
            style = LocalType.current.small,
            color = if (level == GroupCapacityLevel.FULL) colors.danger else colors.textSecondary,
        )

        Spacer(Modifier.width(LocalDimensions.current.xxsSpacing))

        LinearProgressIndicator(
            progress = { if (limit > 0) (count.toFloat() / limit).coerceIn(0f, 1f) else 1f },
            modifier = Modifier
                .width(80.dp)
                .height(LocalDimensions.current.indicatorHeight)
                .qaTag(R.string.qa_group_member_count_bar)
                // UI tests read the bar's colour from this description, so it is not localised.
                .semantics { contentDescription = level.testValue },
            color = barColor,
            trackColor = colors.borders,
            strokeCap = StrokeCap.Round,
            gapSize = 0.dp,
            drawStopIndicator = {},
        )
    }
}

/**
 * Returns the colour of "{count} of {limit} members" where it stands on its own as a row's
 * subtitle: orange once the group is nearly full and red once it is full, or null to keep the row's
 * own colour.
 */
@Composable
fun groupMemberCountColor(count: Int, limit: Int): Color? = when (groupCapacityLevel(count, limit)) {
    GroupCapacityLevel.NORMAL -> null
    GroupCapacityLevel.NEARLY_FULL -> LocalColors.current.warning
    GroupCapacityLevel.FULL -> LocalColors.current.danger
}

private val GroupCapacityLevel.testValue: String
    get() = when (this) {
        GroupCapacityLevel.NORMAL -> "normal"
        GroupCapacityLevel.NEARLY_FULL -> "near-limit"
        GroupCapacityLevel.FULL -> "at-limit"
    }

@Preview
@Composable
private fun PreviewGroupMemberCapacity() {
    PreviewTheme {
        Column {
            GroupMemberCapacity(count = 12, limit = 50)
            Spacer(Modifier.height(16.dp))
            GroupMemberCapacity(count = 45, limit = 50)
            Spacer(Modifier.height(16.dp))
            GroupMemberCapacity(count = 53, limit = 50)
        }
    }
}
