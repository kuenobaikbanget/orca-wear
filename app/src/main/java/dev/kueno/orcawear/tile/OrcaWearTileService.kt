package dev.kueno.orcawear.tile

import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.sp
import androidx.wear.protolayout.DimensionBuilders.weight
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
import dev.kueno.orcawear.OrcaWearApplication
import dev.kueno.orcawear.data.ChatStore
import dev.kueno.orcawear.data.ConfigLoader
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.ui.AvatarRepository
import java.io.File

class OrcaWearTileService : TileService() {

    override fun onTileRequest(
        requestParams: RequestBuilders.TileRequest
    ): ListenableFuture<TileBuilders.Tile> {
        val botStates = loadTileBotStates()
        val resourcesVersion = computeResourcesVersion(botStates.map { it.bot })

        val rootLayout = buildTileLayout(botStates)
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
            .setResourcesVersion(resourcesVersion)
            .setTileTimeline(timeline)
            .build()

        return Futures.immediateFuture(tile)
    }

    override fun onTileResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest
    ): ListenableFuture<ResourceBuilders.Resources> {
        val bots = loadTileBots()
        val resourcesVersion = computeResourcesVersion(bots)

        val resourcesBuilder = ResourceBuilders.Resources.Builder()
            .setVersion(resourcesVersion)
        bots.forEach { bot ->
            // Every bot gets an inline image: circular photo (runtime PNG or bundled
            // drawable) or a circular initial badge fallback — all pre-rendered at
            // 64×64 RGB_565 (8 KB per bot, Binder-safe). A render failure for one
            // bot must not break the whole resources response.
            runCatching {
                val avatar = TileAvatarRenderer.renderAvatar(applicationContext, bot)
                val inlineImage = ResourceBuilders.InlineImageResource.Builder()
                    .setData(TileAvatarRenderer.toRgb565Bytes(avatar))
                    .setWidthPx(TileAvatarRenderer.AVATAR_PX)
                    .setHeightPx(TileAvatarRenderer.AVATAR_PX)
                    .setFormat(ResourceBuilders.IMAGE_FORMAT_RGB_565)
                    .build()
                resourcesBuilder.addIdToImageMapping(
                    TileAvatarRenderer.avatarResourceId(bot.id),
                    ResourceBuilders.ImageResource.Builder()
                        .setInlineResource(inlineImage)
                        .build()
                )
            }
        }
        return Futures.immediateFuture(resourcesBuilder.build())
    }

    private fun loadTileBots(): List<BotConfig> {
        val loaded = ConfigLoader.load(applicationContext)
        return loaded.config.bots.take(3).ifEmpty {
            ConfigLoader.defaultFallbackConfig.bots.take(3)
        }
    }

    /**
     * Live per-bot state for the Tile: persisted unread counts and pending
     * attention flags from [ChatStore].
     */
    private fun loadTileBotStates(): List<TileBotState> {
        val context = applicationContext
        val store = (context as? OrcaWearApplication)?.chatRepository?.store
            ?: ChatStore(File(context.filesDir, ChatStore.STORE_FILENAME))
        val unreadCounts = store.getUnreadCounts()
        val attentionBotIds = store.getPendingAttentionBotIds()
        return loadTileBots().map { bot ->
            TileBotState(
                bot = bot,
                unreadCount = (unreadCounts[bot.id] ?: 0).coerceAtLeast(0),
                needsAttention = bot.id in attentionBotIds
            )
        }
    }

    /**
     * Dynamic resourcesVersion: fingerprints the shown bot ids + each bot's runtime
     * avatar file (exists/lastModified/length) + bundled drawable presence, so Wear
     * OS re-fetches Tile resources whenever a new avatar PNG is pushed.
     */
    private fun computeResourcesVersion(bots: List<BotConfig>): String {
        val avatarFiles = bots.associate { bot ->
            bot.id.lowercase() to AvatarFileFingerprint.of(
                AvatarRepository.avatarFile(applicationContext, bot.id)
            )
        }
        val bundledIds = bots.mapNotNull { bot ->
            AvatarRepository.bundledDrawableFor(bot.id)?.let { bot.id.lowercase() }
        }.toSet()
        return TileResourcesVersion.compute(
            botIds = bots.map { it.id },
            avatarFiles = avatarFiles,
            bundledAvatarIds = bundledIds
        )
    }

    private fun buildTileLayout(botStates: List<TileBotState>): LayoutElementBuilders.LayoutElement {
        val totalUnread = TileLiveStatus.totalUnread(botStates)
        val hasAttention = TileLiveStatus.hasAttention(botStates)
        val columnBuilder = LayoutElementBuilders.Column.Builder()
            .setWidth(expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)

        columnBuilder.addContent(
            LayoutElementBuilders.Text.Builder()
                .setText(TileLiveStatus.tileHeaderText(totalUnread, hasAttention))
                .setFontStyle(
                    LayoutElementBuilders.FontStyle.Builder()
                        .setSize(sp(10f))
                        .setWeight(LayoutElementBuilders.FONT_WEIGHT_BOLD)
                        .setColor(argb(TileLiveStatus.tileHeaderColorArgb(totalUnread, hasAttention)))
                        .build()
                )
                .build()
        )

        columnBuilder.addContent(
            LayoutElementBuilders.Spacer.Builder()
                .setHeight(dp(8f))
                .build()
        )

        botStates.forEachIndexed { index, state ->
            val pillWidth = if (index == 1) dp(156f) else dp(140f)
            columnBuilder.addContent(buildBotPill(state, pillWidth))
            if (index < botStates.lastIndex) {
                columnBuilder.addContent(
                    LayoutElementBuilders.Spacer.Builder()
                        .setHeight(dp(6f))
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
        state: TileBotState,
        width: androidx.wear.protolayout.DimensionBuilders.DpProp
    ): LayoutElementBuilders.LayoutElement {
        val bot = state.bot
        val badgeLabel = TileLiveStatus.badgeLabel(state.unreadCount, state.needsAttention)
        // With unread/attention the tap opens the thread to read first; only an
        // all-clear bot keeps the instant-voice workflow.
        val startVoice = TileLiveStatus.shouldStartVoiceOnTileTap(
            state.unreadCount,
            state.needsAttention
        )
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
                            .setValue(startVoice)
                            .build()
                    )
                    .build()
            )
            .build()

        // 22dp circular bot avatar (photo or initial badge), pre-rendered with the
        // circular clip + accent ring baked into the inline image pixels.
        val avatarImage = LayoutElementBuilders.Image.Builder()
            .setResourceId(TileAvatarRenderer.avatarResourceId(bot.id))
            .setWidth(dp(TileAvatarRenderer.AVATAR_DP))
            .setHeight(dp(TileAvatarRenderer.AVATAR_DP))
            .setContentScaleMode(LayoutElementBuilders.CONTENT_SCALE_MODE_CROP)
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
            .addContent(avatarImage)
            .addContent(
                LayoutElementBuilders.Spacer.Builder()
                    .setWidth(dp(8f))
                    .build()
            )

        if (badgeLabel.isNotEmpty()) {
            // Wrap nameText in a weight(1f) Box so ProtoLayout measures the badge
            // at its full natural width first and ellipsizes longer bot names cleanly.
            val badgeColor = TileLiveStatus.badgeColorArgb(state.unreadCount, state.needsAttention)
            rowBuilder
                .addContent(
                    LayoutElementBuilders.Box.Builder()
                        .setWidth(weight(1f))
                        .setHeight(wrap())
                        .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_START)
                        .addContent(nameText)
                        .build()
                )
                .addContent(
                    LayoutElementBuilders.Spacer.Builder()
                        .setWidth(dp(6f))
                        .build()
                )
                .addContent(buildBadge(badgeLabel, badgeColor))
        } else {
            rowBuilder.addContent(nameText)
            // The host label gives way to the unread/attention badge to keep pills uncluttered.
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
        }

        return LayoutElementBuilders.Box.Builder()
            .setWidth(width)
            .setHeight(dp(38f))
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(argb(TileAvatarRenderer.PILL_SURFACE_ARG))
                            .setCorner(
                                ModifiersBuilders.Corner.Builder()
                                    .setRadius(dp(19f))
                                    .build()
                            )
                            .build()
                    )
                    .setBorder(
                        ModifiersBuilders.Border.Builder()
                            .setWidth(dp(1f))
                            .setColor(
                                argb(
                                    TileLiveStatus.borderColorArgb(
                                        state.unreadCount,
                                        state.needsAttention
                                    )
                                )
                            )
                            .build()
                    )
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setStart(dp(10f))
                            .setEnd(dp(10f))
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
                            .setContentDescription(tilePillDescription(state))
                            .build()
                    )
                    .build()
            )
            .addContent(rowBuilder.build())
            .build()
    }

    /** Compact unread/attention badge pinned to the right side of the bot row. */
    private fun buildBadge(
        label: String,
        colorArgb: Int
    ): LayoutElementBuilders.LayoutElement {
        return LayoutElementBuilders.Box.Builder()
            .setWidth(wrap())
            .setHeight(dp(18f))
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(argb(TileLiveStatus.withAlpha(colorArgb, 0.16f)))
                            .setCorner(
                                ModifiersBuilders.Corner.Builder()
                                    .setRadius(dp(9f))
                                    .build()
                            )
                            .build()
                    )
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setStart(dp(5f))
                            .setEnd(dp(5f))
                            .build()
                    )
                    .build()
            )
            .addContent(
                LayoutElementBuilders.Text.Builder()
                    .setText(label)
                    .setFontStyle(
                        LayoutElementBuilders.FontStyle.Builder()
                            .setSize(sp(10f))
                            .setWeight(LayoutElementBuilders.FONT_WEIGHT_BOLD)
                            .setColor(argb(colorArgb))
                            .build()
                    )
                    .build()
            )
            .build()
    }

    private fun tilePillDescription(state: TileBotState): String = when {
        state.unreadCount > 0 ->
            "Buka percakapan ${state.bot.name}, ${state.unreadCount} pesan belum dibaca"
        state.needsAttention -> "Buka percakapan ${state.bot.name}, bot menunggu perhatian"
        else -> "Bicara ke ${state.bot.name}"
    }
}
