package tachiyomi.domain.manga.interactor

import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository

class NetworkToLocalManga(
    private val mangaRepository: MangaRepository,
) {

    suspend fun await(manga: Manga): Manga = await(listOf(manga)).single()

    suspend fun await(manga: List<Manga>): List<Manga> = mangaRepository.resolveNetworkManga(manga)
}
