package dev.kueno.orcawear.ui

import dev.kueno.orcawear.model.PairWatchUiState
import dev.kueno.orcawear.model.SyncState
import dev.kueno.orcawear.ui.theme.OrcaColors
import org.junit.Assert.assertEquals
import org.junit.Test

class PairWatchSheetTest {

    @Test
    fun `pairingLayer resolvesToPairWatch`() {
        assertEquals(
            SwipeLayer.PAIR_WATCH,
            resolveSwipeLayer(null, ActiveSheet.PAIR_WATCH)
        )
        assertEquals(
            SwipeLayer.VOICE_CONFIRM,
            resolveSwipeLayer("halo", ActiveSheet.PAIR_WATCH)
        )
    }

    @Test
    fun `pairingCodeDisplay padsAndFormatsSixDigits`() {
        assertEquals("___-___", formatPairingCodeDisplay(""))
        assertEquals("482-___", formatPairingCodeDisplay("482"))
        assertEquals("482-917", formatPairingCodeDisplay("482917"))
        assertEquals("482-917", formatPairingCodeDisplay("4a8 2-917"))
        assertEquals("482-917", formatPairingCodeDisplay("482917999"))
    }

    @Test
    fun `appendPairingDigit accepts only ascii digits up to six`() {
        assertEquals("4", appendPairingDigit("", '4'))
        assertEquals("", appendPairingDigit("", 'x'))
        assertEquals("482917", appendPairingDigit("48291", '7'))
        assertEquals("482917", appendPairingDigit("482917", '0'))
    }

    @Test
    fun `pairWatchStatus maps idle loading success and error`() {
        assertEquals("Siap dipasangkan", pairWatchStatusLabel(PairWatchUiState()))
        assertEquals(
            OrcaColors.TextSecondary,
            pairWatchStatusColor(PairWatchUiState())
        )
        assertEquals(
            "Menghubungkan…",
            pairWatchStatusLabel(PairWatchUiState(SyncState.LOADING, "Menghubungkan…"))
        )
        assertEquals(
            OrcaColors.LiveAmber,
            pairWatchStatusColor(PairWatchUiState(SyncState.LOADING))
        )
        assertEquals(
            "Terhubung (2 bot)",
            pairWatchStatusLabel(PairWatchUiState(SyncState.SUCCESS, "Terhubung (2 bot)"))
        )
        assertEquals(
            OrcaColors.LiveGreen,
            pairWatchStatusColor(PairWatchUiState(SyncState.SUCCESS))
        )
        assertEquals(
            "Kode kedaluwarsa",
            pairWatchStatusLabel(PairWatchUiState(SyncState.ERROR, "Kode kedaluwarsa"))
        )
        assertEquals(
            OrcaColors.ErrorRed,
            pairWatchStatusColor(PairWatchUiState(SyncState.ERROR))
        )
    }
}
