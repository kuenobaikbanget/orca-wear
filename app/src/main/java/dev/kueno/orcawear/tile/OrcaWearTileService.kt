package dev.kueno.orcawear.tile

import android.graphics.Color as AndroidColor
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.sp
import androidx.wear.protolayout.DimensionBuilders.wrap
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.kueno.orcawear.MainActivity
import dev.kueno.orcawear.data.ConfigLoader
import dev.kueno.orcawear.model.BotConfig

class OrcaWearTileService : TileService() {

    override fun onTileRequest(
        requestParams: RequestBuilders.TileRequest
    ): ListenableFuture<TileBuilders.Tile> {
        val loaded = ConfigLoader.load(applicationContext)
        val bots = loaded.config.bots.take(3).ifEmpty {
            ConfigLoader.defaultFallbackConfig.bots.take(3)
        }

        val rootLayout = buildTileLayout(bots)
        val timeline = TimelineBuilders.Timeline.Builder()
            .addTimelineEntry(
                TimelineBuilders.TimelineEntry.Builder()
                    .setLayout(
                        LayoutElementBuilders.Layout.Builder()
                            .setRoot(rootLayout)
                            .build()
                    )
                    .build()
            )
            .build()

        val tile = TileBuilders.Tile.Builder()
            .setResourcesVersion(RESOURCES_VERSION)
            .setTileTimeline(timeline)
            .build()

        return Futures.immediateFuture(tile)
    }

    override fun onTileResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest
    ): ListenableFuture<ResourceBuilders.Resources> {
        val resources = ResourceBuilders.Resources.Builder()
            .setVersion(RESOURCES_VERSION)
            .build()
        return Futures.immediateFuture(resources)
    }

    private fun buildTileLayout(bots: List<BotConfig>): LayoutElementBuilders.LayoutElement {
        val columnBuilder = LayoutElementBuilders.Column.Builder()
            .setWidth(expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)

        columnBuilder.addContent(
            LayoutElementBuilders.Text.Builder()
                .setText("ORCA")
                .setFontStyle(
                    LayoutElementBuilders.FontStyle.Builder()
                        .setSize(sp(10f))
                        .setWeight(LayoutElementBuilders.FONT_WEIGHT_BOLD)
                        .setColor(argb(0xFF71717A.toInt()))
                        .build()
                )
                .build()
        )

        columnBuilder.addContent(
            LayoutElementBuilders.Spacer.Builder()
                .setHeight(dp(8f))
                .build()
        )

        bots.forEachIndexed { index, bot ->
            val pillWidth = if (index == 1) dp(156f) else dp(140f)
            columnBuilder.addContent(buildBotPill(bot, pillWidth))
            if (index < bots.lastIndex) {
                columnBuilder.addContent(
                    LayoutElementBuilders.Spacer.Builder()
                        .setHeight(dp(7f))
                        .build()
                )
            }
        }

        return LayoutElementBuilders.Box.Builder()
            .setWidth(expand())
            .setHeight(expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(argb(0xFF000000.toInt()))
                            .build()
                    )
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setAll(dp(12f))
                            .build()
                    )
                    .build()
            )
            .addContent(columnBuilder.build())
            .build()
    }

    private fun buildBotPill(
        bot: BotConfig,
        width: androidx.wear.protolayout.DimensionBuilders.DpProp
    ): LayoutElementBuilders.LayoutElement {
        val accentArgb = parseArgbColor(bot.accentHex, 0xFF38BDF8.toInt())

        val launchAction = ActionBuilders.LaunchAction.Builder()
            .setAndroidActivity(
                ActionBuilders.AndroidActivity.Builder()
                    .setPackageName(packageName)
                    .setClassName(MainActivity::class.java.name)
                    .addKeyToExtraMapping(
                        MainActivity.EXTRA_BOT_ID,
                        ActionBuilders.AndroidStringExtra.Builder()
                            .setValue(bot.id)
                            .build()
                    )
                    .addKeyToExtraMapping(
                        MainActivity.EXTRA_START_VOICE,
                        ActionBuilders.AndroidBooleanExtra.Builder()
                            .setValue(true)
                            .build()
                    )
                    .build()
            )
            .build()

        val accentDot = LayoutElementBuilders.Box.Builder()
            .setWidth(dp(9f))
            .setHeight(dp(9f))
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(argb(accentArgb))
                            .setCorner(
                                ModifiersBuilders.Corner.Builder()
                                    .setRadius(dp(5f))
                                    .build()
                            )
                            .build()
                    )
                    .build()
            )
            .build()

        val nameText = LayoutElementBuilders.Text.Builder()
            .setText(bot.name)
            .setMaxLines(1)
            .setOverflow(LayoutElementBuilders.TEXT_OVERFLOW_ELLIPSIZE)
            .setFontStyle(
                LayoutElementBuilders.FontStyle.Builder()
                    .setSize(sp(14f))
                    .setWeight(LayoutElementBuilders.FONT_WEIGHT_MEDIUM)
                    .setColor(argb(0xFFFAFAFA.toInt()))
                    .build()
            )
            .build()

        val rowBuilder = LayoutElementBuilders.Row.Builder()
            .setWidth(expand())
            .setHeight(wrap())
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(accentDot)
            .addContent(
                LayoutElementBuilders.Spacer.Builder()
                    .setWidth(dp(9f))
                    .build()
            )
            .addContent(nameText)

        if (bot.host.isNotBlank()) {
            rowBuilder.addContent(
                LayoutElementBuilders.Spacer.Builder()
                    .setWidth(dp(6f))
                    .build()
            )
            rowBuilder.addContent(
                LayoutElementBuilders.Text.Builder()
                    .setText("•")
                    .setFontStyle(
                        LayoutElementBuilders.FontStyle.Builder()
                            .setSize(sp(10f))
                            .setColor(argb(0xFF52525B.toInt()))
                            .build()
                    )
                    .build()
            )
            rowBuilder.addContent(
                LayoutElementBuilders.Spacer.Builder()
                    .setWidth(dp(5f))
                    .build()
            )
            rowBuilder.addContent(
                LayoutElementBuilders.Text.Builder()
                    .setText(bot.host)
                    .setMaxLines(1)
                    .setOverflow(LayoutElementBuilders.TEXT_OVERFLOW_ELLIPSIZE)
                    .setFontStyle(
                        LayoutElementBuilders.FontStyle.Builder()
                            .setSize(sp(10f))
                            .setColor(argb(0xFFA1A1AA.toInt()))
                            .build()
                    )
                    .build()
            )
        }

        return LayoutElementBuilders.Box.Builder()
            .setWidth(width)
            .setHeight(dp(36f))
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(argb(0xFF141417.toInt()))
                            .setCorner(
                                ModifiersBuilders.Corner.Builder()
                                    .setRadius(dp(18f))
                                    .build()
                            )
                            .build()
                    )
                    .setBorder(
                        ModifiersBuilders.Border.Builder()
                            .setWidth(dp(1f))
                            .setColor(argb(0xFF27272A.toInt()))
                            .build()
                    )
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setStart(dp(12f))
                            .setEnd(dp(12f))
                            .build()
                    )
                    .setClickable(
                        ModifiersBuilders.Clickable.Builder()
                            .setId("launch_${bot.id}")
                            .setOnClick(launchAction)
                            .build()
                    )
                    .setSemantics(
                        ModifiersBuilders.Semantics.Builder()
                            .setContentDescription("Bicara ke ${bot.name}")
                            .build()
                    )
                    .build()
            )
            .addContent(rowBuilder.build())
            .build()
    }

    private fun parseArgbColor(hex: String, fallback: Int): Int {
        return runCatching { AndroidColor.parseColor(hex.trim()) }.getOrDefault(fallback)
    }

    companion object {
        private const val RESOURCES_VERSION = "1"
    }
}
