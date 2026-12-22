package chat.skein.ui

import chat.skein.data.PresenceVisibility
import chat.skein.resources.Res
import chat.skein.resources.settings_summary_last_seen_hidden
import chat.skein.resources.settings_summary_pin_on
import chat.skein.resources.settings_summary_receipts_off
import chat.skein.resources.wallpaper_indigo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The settings hub's order rule, and the three things it may say about itself. */
class SettingsHubTest {

    @Test
    fun `the hub keeps its order - use, then change, then the one that ends things`() {
        val order = HubRow.entries

        assertEquals(HubRow.Starred, order.first(), "the row a user comes to USE is first")
        assertEquals(
            HubRow.DeleteAccount,
            order.last(),
            "delete account ends strictly more than sign out, so it is the LAST row",
        )
        assertEquals(
            listOf(
                HubRow.Starred,
                HubRow.Notifications,
                HubRow.Privacy,
                HubRow.Chats,
                HubRow.Devices,
                HubRow.Help,
                HubRow.PrivacyPolicy,
                HubRow.SignOut,
                HubRow.DeleteAccount,
            ),
            order,
            "the sequence the flat hub shipped with, unchanged by the grouping, plus delete account below sign out " +
                "and the privacy policy row above it",
        )
    }

    @Test
    fun `the privacy policy row sits directly above sign out`() {
        val order = HubRow.entries
        val signOutIndex = order.indexOf(HubRow.SignOut)

        assertEquals(
            HubRow.PrivacyPolicy,
            order[signOutIndex - 1],
            "an added row lands above Sign out",
        )
    }

    @Test
    fun `sign out precedes delete account, and both are last`() {
        val order = HubRow.entries
        assertEquals(HubRow.SignOut, order[order.size - 2])
        assertEquals(HubRow.DeleteAccount, order[order.size - 1])
    }

    /**
     * Each group is one unbroken run.
     *
     * This is the assertion that makes the headings safe. [SettingsScreen] emits a heading
     * wherever [HubRow.group] changes, so a row moved out of its run would draw its group's
     * heading a SECOND time further down the list — a visible defect, but only to somebody who
     * opened the screen. Here it is a failing test instead.
     */
    @Test
    fun `every group is a contiguous run, so no heading is drawn twice`() {
        val runs = HubRow.entries.map { it.group }.zipWithNext().count { (a, b) -> a != b } + 1

        assertEquals(
            HubGroup.entries.size,
            runs,
            "the rows change group $runs times, so one group is split across the list and its " +
                "heading is drawn more than once: ${HubRow.entries.map { "${it.name}=${it.group}" }}",
        )
        assertEquals(
            HubGroup.entries,
            HubRow.entries.map { it.group }.distinct(),
            "the groups are drawn out of their declared order",
        )
    }

    /** Every row is complete: the `when` in the screen is exhaustive, this is the table. */
    @Test
    fun `every row carries a title, a description and an icon`() {
        HubRow.entries.forEach { row ->
            assertTrue(row.title !== row.description, "${row.name} uses one string for both its lines")
        }
        assertEquals(
            HubRow.entries.size,
            HubRow.entries.map { it.description }.distinct().size,
            "two rows share a description, so one of them is describing the other's page",
        )
        assertEquals(
            HubRow.entries.size,
            HubRow.entries.map { it.icon }.distinct().size,
            "two rows share an icon, which defeats the only thing the icons are for",
        )
    }

    /**
     * The case this file exists for. A fresh [SettingsUi] is what the hub renders for the
     * first frames of every visit and for the whole of an offline one.
     */
    @Test
    fun `an unread account says nothing about its privacy`() {
        assertEquals(emptyList(), privacyFacts(SettingsUi()), "unread state produced a summary")
        assertEquals(
            emptyList(),
            privacyFacts(SettingsUi(readReceipts = null, presenceVisibility = null, pinArmed = null)),
            "explicit nulls produced a summary",
        )
    }

    /**
     * A read that landed on the defaults also says nothing, and that is not the same silence.
     *
     * Receipts on, last seen everyone, no PIN is what a new account has, so stating it tells
     * the reader what they already assumed and spends the row's one line doing it. The row
     * falls back to its standing description in both cases, which is why the two silences can
     * be the same silence without either becoming a claim.
     */
    @Test
    fun `an account left at the open defaults says nothing either`() {
        val open = SettingsUi(
            readReceipts = true,
            presenceVisibility = PresenceVisibility.EVERYONE,
            pinArmed = false,
        )

        assertEquals(emptyList(), privacyFacts(open), "the defaults were stated back to the user")
    }

    @Test
    fun `each choice the user made is stated, in the privacy page's own order`() {
        assertEquals(
            listOf(Res.string.settings_summary_receipts_off),
            privacyFacts(SettingsUi(readReceipts = false)),
        )
        assertEquals(
            listOf(Res.string.settings_summary_last_seen_hidden),
            privacyFacts(SettingsUi(presenceVisibility = PresenceVisibility.NOBODY)),
        )
        assertEquals(
            listOf(Res.string.settings_summary_pin_on),
            privacyFacts(SettingsUi(pinArmed = true)),
        )
        // All three, in PRIVACY_PAGE_ORDER's sequence: read receipts, last seen, then the PIN.
        // A summary that read in SettingsUi's field order would put the PIN second.
        assertEquals(
            listOf(
                Res.string.settings_summary_receipts_off,
                Res.string.settings_summary_last_seen_hidden,
                Res.string.settings_summary_pin_on,
            ),
            privacyFacts(
                SettingsUi(
                    readReceipts = false,
                    presenceVisibility = PresenceVisibility.NOBODY,
                    pinArmed = true,
                ),
            ),
            "the facts do not read in the order the page they open lays them out in",
        )
    }

    /**
     * The other two summaries the hub draws are field reads rather than functions, so this pins
     * the null semantics they depend on instead.
     *
     * `pausedUntil` is already filtered by `SettingsViewModel.loadPausedUntil`, which returns
     * the stored instant only while it is still in the future — so an absent value here means
     * "not paused" and never "paused, but expired". `wallpaperDefault` resolves through
     * [SkeinWallpapers.byId], whose forward-compatibility rule pays off on this row by
     * declining to name a wallpaper it cannot draw.
     */
    @Test
    fun `the other two hub summaries are absent rather than wrong when there is nothing to say`() {
        assertEquals(null, SettingsUi().pausedUntil, "a fresh hub claims a pause")
        assertEquals(null, SkeinWallpapers.byId(SettingsUi().wallpaperDefault), "a fresh hub names a wallpaper")
        assertEquals(null, SkeinWallpapers.byId("a-wallpaper-from-a-later-build"), "an unknown id was named anyway")
        assertEquals(Res.string.wallpaper_indigo, SkeinWallpapers.byId("indigo")?.label, "a known id is not named")
    }
}
