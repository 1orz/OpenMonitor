package com.cloudorz.openmonitor.feature.battery

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cloudorz.openmonitor.core.model.battery.BatteryEstimation
import com.cloudorz.openmonitor.core.model.battery.BatteryStatus
import com.cloudorz.openmonitor.core.ui.R

@Composable
fun BatteryStatusCard(
    battery: BatteryStatus,
    estimation: BatteryEstimation,
    sparklineData: List<Int>,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            // Section title
            Text(
                text = stringResource(R.string.battery_status),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold,
            )

            Spacer(modifier = Modifier.height(12.dp))

            // Battery percentage + status
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = "${battery.capacity}%",
                    fontSize = 48.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Column {
                    Text(
                        text = if (battery.isCharging) {
                            stringResource(R.string.battery_charging)
                        } else {
                            stringResource(R.string.battery_discharging)
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = if (battery.isCharging) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    )
                    if (estimation.remainingMinutes > 0) {
                        val hours = estimation.remainingMinutes / 60
                        val minutes = estimation.remainingMinutes % 60
                        Text(
                            text = "${hours}${stringResource(R.string.battery_hour)} ${minutes}${stringResource(R.string.battery_minute)}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (estimation.drainRatePercentPerMinute != 0.0) {
                        Text(
                            text = "%.2f%%/${stringResource(R.string.battery_minute)}".format(
                                -estimation.drainRatePercentPerMinute,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Real-time metrics row — updates every ~200 ms. Use BasicText with a
            // hoisted style so each tick skips Material's LocalTextStyle merge and
            // doesn't allocate a fresh TextStyle.
            val bodyMediumTypography = MaterialTheme.typography.bodyMedium
            val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
            val realtimeStyle = remember(bodyMediumTypography, onSurfaceVariant) {
                bodyMediumTypography.copy(color = onSurfaceVariant)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                BasicText(text = "%.1f°C".format(battery.temperatureCelsius), style = realtimeStyle)
                BasicText(text = "%.3fV".format(battery.voltageV), style = realtimeStyle)
                BasicText(text = "%.1fW".format(battery.displayPowerW), style = realtimeStyle)
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Current sparkline
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                ),
            ) {
                Column(modifier = Modifier.padding(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.battery_current),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        // Live current — also updates every ~200 ms.
                        val labelSmallTypography = MaterialTheme.typography.labelSmall
                        val currentStyle = remember(labelSmallTypography) {
                            labelSmallTypography.copy(fontWeight = FontWeight.Bold)
                        }
                        BasicText(
                            text = "${battery.currentMa} mA",
                            style = currentStyle,
                        )
                    }
                    CurrentSparkline(data = sparklineData)
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(12.dp))

            // Info section
            Text(
                text = stringResource(R.string.battery_info),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                InfoItem(
                    label = stringResource(R.string.battery_technology),
                    value = battery.technology.ifEmpty { "Li-ion" },
                )
                InfoItem(
                    label = stringResource(R.string.battery_health),
                    value = battery.health.ifEmpty { "${battery.healthPercent}%" },
                )
                if (battery.cycleCount != null) {
                    InfoItem(
                        label = stringResource(R.string.battery_cycle_count),
                        value = "${battery.cycleCount}",
                    )
                }
            }
            FrameworkExtrasRow(battery = battery)

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(12.dp))

            // Capacity section
            Text(
                text = stringResource(R.string.battery_capacity_health),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                InfoItem(
                    label = stringResource(R.string.battery_design_capacity),
                    value = if (battery.capacityMah > 0) {
                        "%.0f mAh".format(battery.capacityMah)
                    } else {
                        "--"
                    },
                )
                if (battery.chargeFullMah != null) {
                    InfoItem(
                        label = stringResource(R.string.battery_actual_capacity),
                        value = estimatedIf(battery.isEstimatedCapacity, "%.0f mAh".format(battery.chargeFullMah)),
                    )
                }
                if (battery.realHealthPercent != null) {
                    InfoItem(
                        label = stringResource(R.string.battery_health_percent),
                        value = estimatedIf(battery.isEstimatedCapacity, "${battery.realHealthPercent}%"),
                    )
                } else {
                    InfoItem(
                        label = stringResource(R.string.battery_current_energy),
                        value = "%.1f Wh".format(
                            battery.capacityMah / 1000.0 * battery.voltageV * battery.capacity / 100.0,
                        ),
                    )
                }
            }
            if (battery.chargeCounterMah != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    InfoItem(
                        label = stringResource(R.string.battery_remaining_charge),
                        value = "%.0f mAh".format(battery.chargeCounterMah),
                    )
                    InfoItem(
                        label = stringResource(R.string.battery_current_energy),
                        value = "%.1f Wh".format(
                            battery.capacityMah / 1000.0 * battery.voltageV * battery.capacity / 100.0,
                        ),
                    )
                }
            }
        }
    }
}

/** Appends the localised "(est.)" suffix when [estimated]. */
@Composable
private fun estimatedIf(estimated: Boolean, value: String): String =
    if (estimated) stringResource(R.string.basic_estimated_suffix, value) else value

/**
 * Charger / charging-policy / average-current facts that the framework
 * exposes without root (battery intent extras, BatteryManager properties).
 * Renders nothing when none are available.
 */
@Composable
private fun FrameworkExtrasRow(battery: BatteryStatus) {
    val policyRes = when (battery.chargingPolicy) {
        CHARGING_POLICY_DEFAULT -> R.string.basic_battery_policy_default
        CHARGING_POLICY_ADAPTIVE_AON, CHARGING_POLICY_ADAPTIVE_AC -> R.string.basic_battery_policy_adaptive
        CHARGING_POLICY_ADAPTIVE_LONGLIFE -> R.string.basic_battery_policy_long_life
        else -> null
    }
    val charger = battery.chargerType.takeIf { it.isNotBlank() && battery.isCharging }
    val rating = battery.maxChargerPowerW
    val avgCurrent = battery.currentAverageMa
    if (charger == null && rating == null && avgCurrent == null && policyRes == null) return
    Spacer(modifier = Modifier.height(8.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        if (charger != null) {
            InfoItem(label = stringResource(R.string.basic_battery_charger), value = charger)
        }
        if (rating != null) {
            InfoItem(label = stringResource(R.string.basic_battery_charger_rating), value = "%.1f W".format(rating))
        }
        if (avgCurrent != null) {
            InfoItem(label = stringResource(R.string.basic_battery_avg_current), value = "$avgCurrent mA")
        }
        if (policyRes != null) {
            InfoItem(label = stringResource(R.string.basic_battery_charging_policy), value = stringResource(policyRes))
        }
    }
}

// Values of BatteryManager.EXTRA_CHARGING_STATUS (public, API 34); the
// matching CHARGING_POLICY_* constants themselves are @SystemApi.
private const val CHARGING_POLICY_DEFAULT = 1
private const val CHARGING_POLICY_ADAPTIVE_AON = 2
private const val CHARGING_POLICY_ADAPTIVE_AC = 3
private const val CHARGING_POLICY_ADAPTIVE_LONGLIFE = 4

@Composable
private fun InfoItem(label: String, value: String) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Bold,
        )
    }
}
