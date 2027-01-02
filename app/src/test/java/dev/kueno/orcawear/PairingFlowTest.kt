package dev.kueno.orcawear

import dev.kueno.orcawear.model.AppConfig
import dev.kueno.orcawear.model.BotConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingFlowTest {

    @Test
    fun `pairingFallbackBridgeUrl uses first valid bot webhook`() {
        val config = AppConfig(
            bots = listOf(
                BotConfig(id = "blank", name = "Blank", webhookUrl = ""),
                BotConfig(id = "ftp", name = "FTP", webhookUrl = "ftp://invalid.example/webhook"),
                BotConfig(
                    id = "first",
                    name = "First",
                    webhookUrl = "https://first.example.com/prefix/webhook/"
                ),
                BotConfig(
                    id = "second",
                    name = "Second",
                    webhookUrl = "https://second.example.com/webhook"
                )
            )
        )
        assertEquals(
            "https://first.example.com/prefix",
            ChatRepository.pairingFallbackBridgeUrl(config)
        )
        assertNull(ChatRepository.pairingFallbackBridgeUrl(AppConfig()))
    }
}
