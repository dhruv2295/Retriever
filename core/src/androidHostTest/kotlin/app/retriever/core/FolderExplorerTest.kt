package app.retriever.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The file explorer's tree: everyday folders first, any app's media at the top under its name, its noise hidden. */
class FolderExplorerTest {
    private val stats = listOf(
        FolderStats("DCIM/Camera", 40, 4_000, latestModified = 50, mediaFiles = 40),
        FolderStats("DCIM/Screenshots", 5, 500, latestModified = 90, mediaFiles = 5),
        FolderStats("Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images", 7, 700, latestModified = 70, mediaFiles = 7),
        FolderStats("Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents", 2, 2_000, latestModified = 60),
        // A chat app's databases and backups: nothing but files of no kind the app knows.
        FolderStats("Android/media/com.whatsapp/WhatsApp/Databases", 3, 30_000, latestModified = 99, otherFiles = 3),
        FolderStats("Android/media/org.telegram.messenger/Telegram/Telegram Images", 4, 400, latestModified = 40, mediaFiles = 4),
        FolderStats("Android/media/com.spotify.music/Spotify/Podcasts", 6, 6_000, latestModified = 30),
        FolderStats("Download", 3, 9_000, latestModified = 20),
        FolderStats("Download/Invoices", 4, 400, latestModified = 80),
        FolderStats("Zines", 1, 100, latestModified = 95),
        FolderStats("Archive", 2, 50_000, latestModified = 10),
        FolderStats("", 1, 10, latestModified = 5),
    )

    @Test
    fun theTopPutsEverydayFoldersFirstThenAppMediaAndTheRestNewestFirst() {
        val top = folderTree(stats, null)
        assertEquals(listOf("Download", "DCIM", "Zines", "WhatsApp", "Telegram", "Spotify", "Archive", ""), top.map { it.name })
        // Unnamed by the platform, an app's media takes its first telling folder's name: WhatsApp/Media reads "WhatsApp".
        val whatsApp = top.single { it.name == "WhatsApp" }
        assertEquals("Android/media/com.whatsapp/WhatsApp/Media", whatsApp.path)
        assertEquals("Android/media/com.whatsapp", whatsApp.subtitlePath)
        assertEquals(9, whatsApp.files)
        assertEquals(2, whatsApp.subfolderCount)
        assertEquals(0, whatsApp.directFiles)
        assertEquals(true, whatsApp.isMediaHeavy, "7 of 9 are photos")
        val spotify = top.single { it.name == "Spotify" }
        assertEquals("Android/media/com.spotify.music/Spotify/Podcasts", spotify.path)
        assertEquals("Android/media/com.spotify.music", spotify.subtitlePath)
        // Every app's media is at the top and the databases are hidden, so Android, now empty, is gone.
        assertTrue(top.none { it.name == "Android" })
        val download = top.single { it.name == "Download" }
        assertEquals(7, download.files)
        assertEquals(9_400, download.bytes)
        assertEquals(80, download.latestModified)
        assertEquals(3, download.directFiles)
        assertEquals(1, download.subfolderCount)
        assertEquals(false, download.isMediaHeavy)
        assertEquals(FolderNode("", "", 1, 10, 5, directFiles = 1), top.last())
    }

    @Test
    fun anyAppsMediaIsPromotedAndNamedByItsInstalledLabel() {
        val more = stats + listOf(
            FolderStats("Android/media/org.thoughtcrime.securesms/Signal/Signal Photos", 3, 300, latestModified = 15, mediaFiles = 3),
            FolderStats("Android/media/org.thoughtcrime.securesms/Signal/Backups", 2, 9_000, latestModified = 16, otherFiles = 2),
            FolderStats("Android/media/com.example.photos/Media/Album", 2, 200, latestModified = 12, mediaFiles = 2),
            FolderStats("Android/media/com.example.photos/Media/Trips", 1, 100, latestModified = 11, mediaFiles = 1),
            FolderStats("Android/media/com.gone.app/files", 1, 100, latestModified = 3),
        )
        val labels = mapOf("com.whatsapp" to " WhatsApp Messenger ", "org.thoughtcrime.securesms" to "Signal", "com.spotify.music" to "")
        val top = folderTree(more, null, FolderSort.NAME, appLabel = labels::get)
        val byPath = top.associate { it.path to it.name }
        assertEquals("WhatsApp Messenger", byPath["Android/media/com.whatsapp/WhatsApp/Media"], "the installed label, trimmed")
        assertEquals("Spotify", byPath["Android/media/com.spotify.music/Spotify/Podcasts"], "a blank label falls back")
        // Signal's backups are noise, so its one folder left passes through to Signal Photos.
        val signal = top.single { it.name == "Signal" }
        assertEquals("Android/media/org.thoughtcrime.securesms/Signal/Signal Photos", signal.path)
        assertEquals(3, signal.files)
        // Only generic folders: named by its package, past "com".
        assertEquals("Example", byPath["Android/media/com.example.photos/Media"])
        assertEquals("Gone", byPath["Android/media/com.gone.app/files"])
        assertEquals("Android/media/com.gone.app", top.single { it.name == "Gone" }.subtitlePath)
        // Inside an app's media its folders show as usual.
        assertEquals(listOf("Album", "Trips"), folderTree(more, "Android/media/com.example.photos/Media").map { it.name })
    }

    @Test
    fun androidStaysWithFilesOfItsOwnButNeverCountsAppMediaTwice() {
        val more = stats + FolderStats("Android/obb/game", 2, 2_000, latestModified = 1)
        val android = folderTree(more, null).single { it.name == "Android" }
        assertEquals(2, android.files)
        assertEquals(2_000, android.bytes)
        assertNull(android.subtitlePath)
        assertEquals(listOf("obb"), folderTree(more, "Android").map { it.name })
        assertEquals(emptyList(), folderTree(more, "Android/media"), "every app's media is at the top")
    }

    @Test
    fun noiseShowsWhenAskedAndAppFoldersPassThroughToTheirLeaf() {
        val whatsApp = folderTree(stats, "Android/media/com.whatsapp/WhatsApp/Media")
        assertEquals(listOf("WhatsApp Documents", "WhatsApp Images"), whatsApp.map { it.name })
        assertEquals(listOf("Media"), folderTree(stats, "Android/media/com.whatsapp/WhatsApp").map { it.name }, "Databases is noise")
        assertEquals(
            listOf("Databases", "Media"),
            folderTree(stats, "Android/media/com.whatsapp/WhatsApp", hideNoiseOnly = false).map { it.name },
        )
        // With the noise shown, WhatsApp holds two folders, so it is the one at the top.
        val shown = folderTree(stats, null, hideNoiseOnly = false).single { it.subtitlePath == "Android/media/com.whatsapp" }
        assertEquals("Android/media/com.whatsapp/WhatsApp", shown.path)
        assertEquals(12, shown.files)
        // A chain of single folders inside an app's media takes one tap, named by its leaf and said to be in its parent.
        val deep = listOf(FolderStats("Android/media/com.x/Root/a/b/Leaf", 1, 1, 1), FolderStats("Android/media/com.x/Root/c", 1, 1, 1))
        val leaf = folderTree(deep, "Android/media/com.x/Root").single { it.name == "Leaf" }
        assertEquals("Android/media/com.x/Root/a/b/Leaf", leaf.path)
        assertEquals("Android/media/com.x/Root/a/b", leaf.subtitlePath)
        // Everyday folders keep their place: DCIM is never joined into DCIM/Camera.
        assertEquals(listOf("Camera", "Screenshots"), folderTree(stats, "DCIM").map { it.name })
        assertTrue(folderTree(stats, "DCIM").all { it.isMediaHeavy })
    }

    @Test
    fun breadcrumbsJoinAnAppsWrappersIntoOneStep() {
        val images = "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images"
        assertEquals(
            listOf(FolderBreadcrumb("Android/media/com.whatsapp/WhatsApp/Media", "WhatsApp"), FolderBreadcrumb(images, "WhatsApp Images")),
            folderBreadcrumbs(images, stats),
        )
        assertEquals(
            listOf(FolderBreadcrumb("Android/media/com.whatsapp/WhatsApp/Media", "WhatsApp Messenger")),
            folderBreadcrumbs("Android/media/com.whatsapp/WhatsApp/Media", stats) { if (it == "com.whatsapp") "WhatsApp Messenger" else null },
        )
        // A wrapper above the app's top folder is the app itself, never an empty "Android" or "media" step.
        assertEquals(
            listOf(FolderBreadcrumb("Android/media/com.whatsapp/WhatsApp", "WhatsApp")),
            folderBreadcrumbs("Android/media/com.whatsapp/WhatsApp", stats),
        )
        // Without stats, the app's own folder stands for it.
        assertEquals(
            listOf(
                FolderBreadcrumb("Android/media/org.telegram.messenger", "Telegram"),
                FolderBreadcrumb("Android/media/org.telegram.messenger/Telegram", "Telegram"),
            ),
            folderBreadcrumbs("Android/media/org.telegram.messenger/Telegram"),
        )
        assertEquals(listOf(FolderBreadcrumb("DCIM", "DCIM"), FolderBreadcrumb("DCIM/Camera", "Camera")), folderBreadcrumbs("DCIM/Camera", stats))
        assertEquals(listOf(FolderBreadcrumb("", "")), folderBreadcrumbs(""))
    }

    @Test
    fun eachSortOrdersALevel() {
        val names = { sort: FolderSort -> folderTree(stats, null, sort).map { it.name } }
        assertEquals(listOf("Zines", "DCIM", "Download", "WhatsApp", "Telegram", "Spotify", "Archive", ""), names(FolderSort.RECENT))
        assertEquals(listOf("Archive", "DCIM", "Download", "Spotify", "Telegram", "WhatsApp", "Zines", ""), names(FolderSort.NAME))
        assertEquals(listOf("Archive", "Download", "Spotify", "DCIM", "WhatsApp", "Telegram", "Zines", ""), names(FolderSort.LARGEST))
        assertEquals(listOf("DCIM", "WhatsApp", "Download", "Spotify", "Telegram", "Archive", "Zines", ""), names(FolderSort.MOST_FILES))
        // Below the top, SMART is A to Z.
        val dcim = listOf(FolderStats("DCIM/b", 1, 1, 9), FolderStats("DCIM/A", 1, 1, 1), FolderStats("DCIM/c", 1, 1, 5))
        assertEquals(listOf("A", "b", "c"), folderTree(dcim, "DCIM").map { it.name })
        assertEquals(listOf("b", "c", "A"), folderTree(dcim, "DCIM", FolderSort.RECENT).map { it.name })
    }
}
