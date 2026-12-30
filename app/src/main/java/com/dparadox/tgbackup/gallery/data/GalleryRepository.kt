package com.dparadox.tgbackup.gallery.data

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.insertSeparators
import androidx.paging.map
import com.dparadox.tgbackup.gallery.db.dao.MediaItemDao
import com.dparadox.tgbackup.gallery.db.dao.AlbumDao
import com.dparadox.tgbackup.gallery.model.Album
import com.dparadox.tgbackup.gallery.model.MediaItem
import com.dparadox.tgbackup.gallery.model.TimelineItem
import android.content.IntentSender
import android.net.Uri
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class GalleryRepository @Inject constructor(
    private val mediaStoreDataSource: MediaStoreDataSource,
    private val mediaItemDao: MediaItemDao,
    private val albumDao: AlbumDao
) {

    suspend fun syncMediaStore() = mediaStoreDataSource.syncMediaStore()

    suspend fun getMediaItem(mediaStoreId: Long): MediaItem? {
        return mediaItemDao.getByMediaStoreId(mediaStoreId)?.let { MediaItem.fromEntity(it) }
    }

    fun observeMediaItem(mediaStoreId: Long): Flow<MediaItem?> {
        return mediaItemDao.observeByMediaStoreId(mediaStoreId).map { it?.let { MediaItem.fromEntity(it) } }
    }

    fun observeTimelineIds(): Flow<List<Long>> = mediaItemDao.observeTimeline().map { list -> list.map { it.mediaStoreId } }
    fun observeAlbumIds(bucketId: String): Flow<List<Long>> = mediaItemDao.observeByAlbum(bucketId).map { list -> list.map { it.mediaStoreId } }
    fun observeFavoriteIds(): Flow<List<Long>> = mediaItemDao.observeFavorites().map { list -> list.map { it.mediaStoreId } }
    fun observeTrashIds(): Flow<List<Long>> = mediaItemDao.observeTrash().map { list -> list.map { it.mediaStoreId } }

    fun pagingTimeline(): Flow<PagingData<TimelineItem>> = Pager(
        config = PagingConfig(
            pageSize = 60,
            prefetchDistance = 30,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { mediaItemDao.pagingSourceTimeline() }
    ).flow.map { pagingData ->
        pagingData.map { TimelineItem.Item(MediaItem.fromEntity(it)) }
            .insertSeparators { before: TimelineItem.Item?, after: TimelineItem.Item? ->
                if (after == null) return@insertSeparators null
                val afterDate = MediaItem.formatDay(after.media.dateTaken)
                if (before == null || MediaItem.formatDay(before.media.dateTaken) != afterDate) {
                    TimelineItem.Header(afterDate)
                } else {
                    null
                }
            }
    }

    fun pagingByAlbum(bucketId: String): Flow<PagingData<MediaItem>> = Pager(
        config = PagingConfig(
            pageSize = 60,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { mediaItemDao.pagingSourceByAlbum(bucketId) }
    ).flow.mapPaged { MediaItem.fromEntity(it) }

    fun pagingFavorites(): Flow<PagingData<MediaItem>> = Pager(
        config = PagingConfig(pageSize = 60, enablePlaceholders = false),
        pagingSourceFactory = { mediaItemDao.pagingSourceFavorites() }
    ).flow.mapPaged { MediaItem.fromEntity(it) }

    fun pagingTrash(): Flow<PagingData<MediaItem>> = Pager(
        config = PagingConfig(pageSize = 60, enablePlaceholders = false),
        pagingSourceFactory = { mediaItemDao.pagingSourceTrash() }
    ).flow.mapPaged { MediaItem.fromEntity(it) }

    suspend fun setFavorite(ids: List<Long>, isFavorite: Boolean) {
        mediaItemDao.setFavorite(ids, isFavorite)
    }

    suspend fun moveToTrash(ids: List<Long>) {
        if (ids.isEmpty()) return
        mediaItemDao.moveToTrash(ids, System.currentTimeMillis())
        albumDao.recountItemCounts()
    }

    suspend fun restoreFromTrash(ids: List<Long>) {
        if (ids.isEmpty()) return
        mediaItemDao.restoreFromTrash(ids)
        albumDao.recountItemCounts()
    }

    suspend fun deleteFromDb(ids: List<Long>) {
        mediaItemDao.deletePermanently(ids)
    }

    /** Permanently delete every trashed item (system confirmation may follow). */
    suspend fun emptyTrash(): IntentSender? = deletePermanently(mediaItemDao.getTrashIds())

    suspend fun restoreAllFromTrash() {
        restoreFromTrash(mediaItemDao.getTrashIds())
    }

    suspend fun deletePermanently(ids: List<Long>): IntentSender? {
        if (ids.isEmpty()) return null
        val items = ids.chunked(500).flatMap { mediaItemDao.getByMediaStoreIds(it) }
        if (items.isEmpty()) return null
        val uris = items.map { Uri.parse(it.uri) }
        val intentSender = mediaStoreDataSource.deleteMedia(uris)
        if (intentSender == null) {
            mediaItemDao.deletePermanently(ids)
        }
        return intentSender
    }

    fun observeAlbums(): Flow<List<Album>> = albumDao.observeAll().map { entities ->
        entities.map {
            Album(
                bucketId = it.bucketId,
                bucketName = it.bucketName,
                coverUri = it.coverUri?.let { uri -> android.net.Uri.parse(uri) },
                itemCount = it.itemCount,
                dateModified = it.dateModified
            )
        }
    }

    suspend fun getAlbums(): List<Album> = albumDao.getAll().map {
        Album(
            bucketId = it.bucketId,
            bucketName = it.bucketName,
            coverUri = it.coverUri?.let { uri -> android.net.Uri.parse(uri) },
            itemCount = it.itemCount,
            dateModified = it.dateModified
        )
    }

    suspend fun purgeExpiredTrash() {
        val cutoff = System.currentTimeMillis() - TRASH_RETENTION_MS
        val expiredIds = mediaItemDao.getExpiredTrashIds(cutoff)
        if (expiredIds.isEmpty()) return
        // Delete the actual files, not just the DB rows: removing only the
        // rows would let the next MediaStore sync resurrect the items as
        // normal gallery entries. On Android 11+ deleting media the app
        // does not own needs a system confirmation dialog, which a
        // background refresh cannot show — in that case the items stay in
        // the Recycle Bin until the user empties it manually.
        val intentSender = deletePermanently(expiredIds)
        if (intentSender == null) {
            albumDao.recountItemCounts()
        }
    }

    companion object {
        const val TRASH_RETENTION_MS = 30L * 24 * 60 * 60 * 1000 // 30 days
    }
}

private fun <T : Any, R : Any> Flow<PagingData<T>>.mapPaged(transform: (T) -> R): Flow<PagingData<R>> =
    this.map { pagingData ->
        pagingData.map { transform(it) }
    }
