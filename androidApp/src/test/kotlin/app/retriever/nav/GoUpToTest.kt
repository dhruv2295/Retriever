package app.retriever.nav

import app.retriever.files.folderRoute
import org.junit.Assert.assertEquals
import org.junit.Test

class GoUpToTest {
    private val dcim = folderRoute("DCIM")
    private val camera = folderRoute("DCIM/Camera")

    @Test fun aFolderOnTheStackIsGoneBackTo() {
        val stack = mutableListOf<Route>(HomeRoute, FoldersRoute, dcim, camera, folderRoute("DCIM/Camera/Trips"))
        stack.goUpTo(dcim)
        assertEquals(listOf(HomeRoute, FoldersRoute, dcim), stack)
        stack.goUpTo(FoldersRoute)
        assertEquals(listOf(HomeRoute, FoldersRoute), stack)
    }

    @Test fun aFolderOpenedByShowInFolderGivesItsPlaceToTheParent() {
        val search = SearchRoute("beach", run = true)
        val stack = mutableListOf<Route>(HomeRoute, search, camera)
        stack.goUpTo(dcim)
        assertEquals(listOf(HomeRoute, search, dcim), stack)
        stack.goUpTo(FoldersRoute)
        assertEquals(listOf(HomeRoute, search, FoldersRoute), stack)
    }

    @Test fun onlyTheFoldersUnderTheTargetGiveWay() {
        val download = folderRoute("Download")
        val stack = mutableListOf<Route>(HomeRoute, download, camera, folderRoute("DCIM/Camera/Trips"))
        stack.goUpTo(dcim)
        assertEquals(listOf(HomeRoute, download, dcim), stack)
    }
}
