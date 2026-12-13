package com.android.systemui.qs.pipeline.data.repository

import android.content.ComponentName
import com.android.systemui.qs.pipeline.shared.TileSpec

object TilesSettingConverter {

    const val DELIMITER = ","

    private val MIGRATED_CUSTOM_TILES =
        mapOf(
            ComponentName(
                "org.lineageos.settings",
                "org.lineageos.settings.power.PowerProfileTileService",
            ) to "power_profile",
            ComponentName(
                "org.lineageos.settings",
                "org.lineageos.settings.charge.ChargingControlTileService",
            ) to "charging_control",
        )

    private fun migrate(spec: TileSpec): TileSpec =
        if (spec is TileSpec.CustomTileSpec) {
            MIGRATED_CUSTOM_TILES[spec.componentName]?.let(TileSpec::create) ?: spec
        } else {
            spec
        }

    fun toTilesList(commaSeparatedTiles: String) =
        commaSeparatedTiles
            .split(DELIMITER)
            .map(TileSpec::create)
            .map(::migrate)
            .filter { it != TileSpec.Invalid }
            .distinct()

    fun toTilesSet(commaSeparatedTiles: String) =
        commaSeparatedTiles
            .split(DELIMITER)
            .map(TileSpec::create)
            .map(::migrate)
            .filter { it != TileSpec.Invalid }
            .toSet()
}

