package com.example

import com.example.data.fake.FakeCatalogRepository
import com.example.ui.model.LibraryTab
import com.example.ui.model.SearchCategory
import com.example.ui.viewmodel.CadenceShellUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CadenceShellStateTest {
    @Test
    fun defaultLibraryTabsContainSixCoreTabsWithoutPodcastsOrVideos() {
        val state = CadenceShellUiState()
        assertFalse(state.podcastsTabEnabled)
        assertEquals(
            listOf(
                LibraryTab.QUICK_PICKS,
                LibraryTab.SONGS,
                LibraryTab.PLAYLISTS,
                LibraryTab.ARTISTS,
                LibraryTab.ALBUMS,
                LibraryTab.FEATURED,
            ),
            state.visibleLibraryTabs,
        )
    }

    @Test
    fun enablingPodcastsAppendsPodcastsTab() {
        val state = CadenceShellUiState(podcastsTabEnabled = true)
        assertEquals(7, state.visibleLibraryTabs.size)
        assertTrue(LibraryTab.PODCASTS in state.visibleLibraryTabs)
    }

    @Test
    fun searchCategoriesExcludeVideos() {
        assertEquals(
            listOf(
                SearchCategory.SONGS,
                SearchCategory.ALBUMS,
                SearchCategory.ARTISTS,
                SearchCategory.PLAYLISTS,
                SearchCategory.YTDLP,
            ),
            SearchCategory.entries,
        )
        assertTrue(SearchCategory.entries.none { it.name.equals("VIDEOS", ignoreCase = true) })
        assertEquals(SearchCategory.YTDLP, CadenceShellUiState().searchCategory)
    }

    @Test
    fun fakeCatalogMapsSampleDtosToUiTracksAndAlbums() {
        assertTrue(FakeCatalogRepository.tracks.isNotEmpty())
        assertTrue(FakeCatalogRepository.albums.isNotEmpty())
        assertTrue(FakeCatalogRepository.artists.isNotEmpty())
        assertEquals(
            FakeCatalogRepository.sampleDtos.size,
            FakeCatalogRepository.tracks.size,
        )
    }
}
