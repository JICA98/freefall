package dev.zenithblue.freefall.act

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppResolverTest {
    private val gmail = AppEntry("Gmail", "com.google.android.gm", "com.google.android.gm.ConversationListActivityGmail")
    private val maps = AppEntry("Maps", "com.google.android.apps.maps", ".MapsActivity")
    private val settings = AppEntry("Settings", "com.android.settings", ".Settings")
    private val notesA = AppEntry("Notes", "com.vendor.notes", ".Main")
    private val notesB = AppEntry("Notes", "com.other.notes", ".Main")
    private val notesLower = AppEntry("notes", "com.third.notes", ".Main")
    private val apps = listOf(gmail, maps, settings)

    @Test
    fun theExactLabelFindsTheApp() {
        assertEquals(AppMatch.One(gmail), AppResolver.resolve("Gmail", apps))
        assertEquals(AppMatch.One(settings), AppResolver.resolve("  Settings ", apps))
    }

    @Test
    fun caseIsIgnoredWhenNoLabelMatchesExactly() {
        assertEquals(AppMatch.One(gmail), AppResolver.resolve("gmail", apps))
        assertEquals(AppMatch.One(maps), AppResolver.resolve("MAPS", apps))
    }

    @Test
    fun anExactMatchWinsOverOneThatDiffersInCase() {
        assertEquals(AppMatch.One(notesLower), AppResolver.resolve("notes", listOf(notesA, notesLower)))
        assertEquals(AppMatch.One(notesA), AppResolver.resolve("Notes", listOf(notesA, notesLower)))
    }

    @Test
    fun twoAppsWithTheSameNameAreNotGuessed() {
        assertEquals(AppMatch.Many(listOf(notesA, notesB)), AppResolver.resolve("Notes", listOf(gmail, notesA, notesB)))
        // Without an exact match, two labels that differ only in case are just as unclear.
        assertEquals(AppMatch.Many(listOf(notesA, notesLower)), AppResolver.resolve("NOTES", listOf(notesA, notesLower)))
    }

    @Test
    fun severalLauncherEntriesOfOneAppCountOnce() {
        val second = gmail.copy(activity = "com.google.android.gm.Other")
        assertEquals(AppMatch.One(gmail), AppResolver.resolve("Gmail", listOf(gmail, second, maps)))
    }

    @Test
    fun aPartOfANameNeverOpensAnApp() {
        val googleMaps = AppEntry("Google Maps", "com.google.android.apps.maps", ".MapsActivity")
        val m = AppResolver.resolve("Maps", listOf(gmail, googleMaps, settings))
        assertEquals(AppMatch.None(listOf(googleMaps)), m)
        assertEquals(AppMatch.None(listOf(googleMaps)), AppResolver.resolve("Google Maps Go", listOf(gmail, googleMaps)))
    }

    @Test
    fun anUnknownNameFindsNothing() {
        assertEquals(AppMatch.None(emptyList()), AppResolver.resolve("Spreadsheet Wizard", apps))
        assertEquals(AppMatch.None(emptyList()), AppResolver.resolve("   ", apps))
        val many = (1..20).map { AppEntry("Tool $it", "com.tool$it") }
        val none = AppResolver.resolve("Tool", many) as AppMatch.None
        assertTrue(none.similar.size == AppResolver.MAX_CANDIDATES)
    }
}
