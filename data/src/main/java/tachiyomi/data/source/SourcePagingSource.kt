package tachiyomi.data.source

import androidx.paging.PagingState
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import kotlinx.coroutines.CancellationException
import tachiyomi.core.util.lang.withIOContext
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.toDomainManga
import tachiyomi.domain.source.repository.SourcePagingSourceType

class SourceSearchPagingSource(
    source: CatalogueSource,
    private val query: String,
    private val filters: FilterList,
    networkToLocalManga: NetworkToLocalManga,
) : SourcePagingSource(source, networkToLocalManga) {
    override suspend fun requestNextPage(currentPage: Int): MangasPage {
        return source.getSearchManga(currentPage, query, filters)
    }
}

class SourcePopularPagingSource(
    source: CatalogueSource,
    networkToLocalManga: NetworkToLocalManga,
) : SourcePagingSource(source, networkToLocalManga) {
    override suspend fun requestNextPage(currentPage: Int): MangasPage {
        return source.getPopularManga(currentPage)
    }
}

class SourceLatestPagingSource(
    source: CatalogueSource,
    networkToLocalManga: NetworkToLocalManga,
) : SourcePagingSource(source, networkToLocalManga) {
    override suspend fun requestNextPage(currentPage: Int): MangasPage {
        return source.getLatestUpdates(currentPage)
    }
}

abstract class SourcePagingSource(
    protected val source: CatalogueSource,
    private val networkToLocalManga: NetworkToLocalManga,
) : SourcePagingSourceType() {

    private val seenMangaUrls = mutableSetOf<String>()

    abstract suspend fun requestNextPage(currentPage: Int): MangasPage

    override suspend fun load(params: LoadParams<Long>): LoadResult<Long, Manga> {
        val page = params.key ?: 1

        return try {
            val mangasPage = withIOContext {
                requestNextPage(page.toInt())
                    .takeIf { it.mangas.isNotEmpty() }
                    ?: throw NoResultsException()
            }
            if (params is LoadParams.Refresh) seenMangaUrls.clear()
            val pageUrls = mutableSetOf<String>()
            val remote = mangasPage.mangas.filter { manga ->
                val url = manga.url.trim().trimEnd('/')
                url.isEmpty() || (url !in seenMangaUrls && pageUrls.add(url))
            }
            val manga = networkToLocalManga.await(remote.map { it.toDomainManga(source.id) })
            seenMangaUrls.addAll(pageUrls)
            LoadResult.Page(
                data = manga,
                prevKey = null,
                nextKey = if (mangasPage.hasNextPage) page + 1 else null,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LoadResult.Error(e)
        }
    }

    override fun getRefreshKey(state: PagingState<Long, Manga>): Long? {
        return state.anchorPosition?.let { anchorPosition ->
            val anchorPage = state.closestPageToPosition(anchorPosition)
            anchorPage?.prevKey ?: anchorPage?.nextKey
        }
    }
}

class NoResultsException : Exception()
