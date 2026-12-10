package tachiyomi.domain.chapter.interactor

import tachiyomi.core.util.lang.withNonCancellableContext
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.interactor.SetMangaChapterFlags
import tachiyomi.domain.manga.model.Manga

class SetMangaDefaultChapterFlags(
    private val libraryPreferences: LibraryPreferences,
    private val setMangaChapterFlags: SetMangaChapterFlags,
    private val getFavorites: GetFavorites,
) {

    suspend fun await(manga: Manga) {
        withNonCancellableContext { update(listOf(manga.id)) }
    }

    suspend fun awaitAll() {
        withNonCancellableContext { update(getFavorites.await().map { it.id }) }
    }

    private suspend fun update(mangaIds: List<Long>) {
        if (mangaIds.isEmpty()) return
        with(libraryPreferences) {
            setMangaChapterFlags.awaitSetAllFlags(
                mangaIds = mangaIds,
                unreadFilter = filterChapterByRead().get(),
                downloadedFilter = filterChapterByDownloaded().get(),
                bookmarkedFilter = filterChapterByBookmarked().get(),
                sortingMode = sortChapterBySourceOrNumber().get(),
                sortingDirection = sortChapterByAscendingOrDescending().get(),
                displayMode = displayChapterByNameOrNumber().get(),
            )
        }
    }
}
