package com.dparadox.tgbackup.gallery.data

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.dparadox.tgbackup.gallery.db.dao.AlbumDao
import com.dparadox.tgbackup.gallery.db.dao.MediaItemDao
import com.dparadox.tgbackup.gallery.db.entity.AlbumEntity
import com.dparadox.tgbackup.gallery.db.entity.MediaItemEntity
import com.dparadox.tgbackup.gallery.model.Album
import com.dparadox.tgbackup.gallery.model.MediaItem
import dagger.hilt.android.qualifiers.ApplicationContext
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Queries MediaStore for device images/videos and syncs metadata
 * into Room for the gallery feature.
 */
@Singleton
class MediaStoreDataSource @Inject constructor(
    @ApplicationContext private val context: Context,
    private val mediaItemDao: MediaItemDao,
    private val albumDao: AlbumDao
) {

    private val projectionImages = arrayOf(
        MediaStore.Images.Media._ID,
        MediaStore.Images.Media.DISPLAY_NAME,
        MediaStore.Images.Media.MIME_TYPE,
        MediaStore.Images.Media.SIZE,
        MediaStore.Images.Media.DATE_TAKEN,
        MediaStore.Images.Media.DATE_ADDED,
        MediaStore.Images.Media.DATE_MODIFIED,
        MediaStore.Images.Media.BUCKET_ID,
        MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
        MediaStore.Images.Media.WIDTH,
        MediaStore.Images.Media.HEIGHT,
        MediaStore.Images.Media.DATA
    )

    private val projectionVideos = arrayOf(
        MediaStore.Video.Media._ID,
        MediaStore.Video.Media.DISPLAY_NAME,
        MediaStore.Video.Media.MIME_TYPE,
        MediaStore.Video.Media.SIZE,
        MediaStore.Video.Media.DATE_TAKEN,
        MediaStore.Video.Media.DATE_ADDED,
        MediaStore.Video.Media.DATE_MODIFIED,
        MediaStore.Video.Media.BUCKET_ID,
        MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
        MediaStore.Video.Media.WIDTH,
        MediaStore.Video.Media.HEIGHT,
        MediaStore.Video.Media.DURATION,
        MediaStore.Video.Media.DATA
    )

    // Serializes full rescans: concurrent refreshes (several gallery
    // ViewModels init at once) queue instead of scanning in parallel.
    private val syncMutex = Mutex()

    /**
     * True only when the app can see the whole library. With partial or
     * denied media access MediaStore returns a subset, and orphan cleanup
     * against that subset would wipe favorite/trash state for items that
     * still exist on the device — so cleanup is skipped in that case.
     */
    private fun hasFullMediaAccess(): Boolean {
        fun granted(permission: String) =
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            granted(Manifest.permission.READ_MEDIA_IMAGES) &&
                granted(Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            granted(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    suspend fun syncMediaStore() = syncMutex.withLock {
        withContext(Dispatchers.IO) {
            val all = queryImages() + queryVideos()
            // Chunked: a single IN (...) with a whole library can exceed
            // SQLite's bound-variable limit on large collections.
            val existing = all.map { it.mediaStoreId }
                .chunked(500)
                .flatMap { mediaItemDao.getByMediaStoreIds(it) }

            // Preserve local gallery state (favorite/hidden/trash)
            val existingState = existing.associateBy { it.mediaStoreId }
            val merged = all.map { item ->
                val prior = existingState[item.mediaStoreId]
                if (prior != null) {
                    item.copy(
                        id = prior.id,
                        isFavorite = prior.isFavorite,
                        isHidden = prior.isHidden,
                        isTrashed = prior.isTrashed,
                        trashedAt = prior.trashedAt,
                        deletedAt = prior.deletedAt
                    )
                } else {
                    item
                }
            }

            // Skip unchanged rows: re-upserting the whole library on every
            // refresh invalidated every paging source for no reason.
            val changed = merged.filter { it != existingState[it.mediaStoreId] }
            if (changed.isNotEmpty()) {
                changed.chunked(500).forEach { mediaItemDao.upsertAll(it) }
            }

            val fullAccess = hasFullMediaAccess()
            if (fullAccess) {
                // Remove records whose file no longer exists in MediaStore.
                // Compare against every stored ID, not just the IDs that
                // were just queried (that subset can never contain orphans).
                val allIds = all.map { it.mediaStoreId }.toSet()
                val toRemove = mediaItemDao.getAllMediaStoreIds()
                    .filter { it !in allIds }
                if (toRemove.isNotEmpty()) {
                    toRemove.chunked(500).forEach { mediaItemDao.deletePermanently(it) }
                }
            }

            syncAlbums(merged, deleteStale = fullAccess)
        }
    }

    private fun queryImages(): List<MediaItemEntity> {
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

        val items = mutableListOf<MediaItemEntity>()
        context.contentResolver.query(
            collection,
            projectionImages,
            null,
            null,
            "${MediaStore.Images.Media.DATE_TAKEN} DESC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
            val takenCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
            val addedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
            val modifiedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)
            val bucketIdCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_ID)
            val bucketNameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
            val widthCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)
            val heightCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)
            val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATA)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val uri = ContentUris.withAppendedId(collection, id)
                items += MediaItemEntity(
                    mediaStoreId = id,
                    uri = uri.toString(),
                    filePath = cursor.getString(dataCol)?.takeIf { it.isNotBlank() },
                    displayName = cursor.getString(nameCol) ?: "IMG_$id",
                    mimeType = cursor.getString(mimeCol) ?: "image/*",
                    sizeBytes = cursor.getLong(sizeCol),
                    dateTaken = cursor.getLong(takenCol).takeIf { it > 0 } ?: cursor.getLong(addedCol),
                    dateAdded = cursor.getLong(addedCol),
                    dateModified = cursor.getLong(modifiedCol),
                    bucketId = cursor.getString(bucketIdCol) ?: "default",
                    bucketName = cursor.getString(bucketNameCol) ?: "Gallery",
                    width = cursor.getInt(widthCol),
                    height = cursor.getInt(heightCol)
                )
            }
        }
        return items
    }

    private fun queryVideos(): List<MediaItemEntity> {
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

        val items = mutableListOf<MediaItemEntity>()
        context.contentResolver.query(
            collection,
            projectionVideos,
            null,
            null,
            "${MediaStore.Video.Media.DATE_TAKEN} DESC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.MIME_TYPE)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            val takenCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_TAKEN)
            val addedCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
            val modifiedCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)
            val bucketIdCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.BUCKET_ID)
            val bucketNameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
            val widthCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.WIDTH)
            val heightCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.HEIGHT)
            val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
            val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATA)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val uri = ContentUris.withAppendedId(collection, id)
                items += MediaItemEntity(
                    mediaStoreId = id,
                    uri = uri.toString(),
                    filePath = cursor.getString(dataCol)?.takeIf { it.isNotBlank() },
                    displayName = cursor.getString(nameCol) ?: "VID_$id",
                    mimeType = cursor.getString(mimeCol) ?: "video/*",
                    sizeBytes = cursor.getLong(sizeCol),
                    dateTaken = cursor.getLong(takenCol).takeIf { it > 0 } ?: cursor.getLong(addedCol),
                    dateAdded = cursor.getLong(addedCol),
                    dateModified = cursor.getLong(modifiedCol),
                    bucketId = cursor.getString(bucketIdCol) ?: "default",
                    bucketName = cursor.getString(bucketNameCol) ?: "Videos",
                    width = cursor.getInt(widthCol),
                    height = cursor.getInt(heightCol),
                    durationMs = cursor.getLong(durationCol).takeIf { it > 0 }
                )
            }
        }
        return items
    }

    private suspend fun syncAlbums(mediaItems: List<MediaItemEntity>, deleteStale: Boolean) {
        // Trashed items are hidden from album grids, so they must not keep
        // an album alive or inflate its count.
        val visible = mediaItems.filter { !it.isTrashed && !it.isHidden }
        val albums = visible
            .groupBy { it.bucketId }
            .map { (bucketId, items) ->
                val newest = items.maxByOrNull { it.dateTaken } ?: items.first()
                AlbumEntity(
                    bucketId = bucketId,
                    bucketName = newest.bucketName,
                    coverUri = newest.uri,
                    itemCount = items.size,
                    dateModified = newest.dateModified
                )
            }
        val existingAlbums = albumDao.getAll().associateBy { it.bucketId }
        val changed = albums.map { album ->
            val prior = existingAlbums[album.bucketId]
            if (prior != null) album.copy(id = prior.id) else album
        }.filter { it != existingAlbums[it.bucketId] }
        if (changed.isNotEmpty()) {
            albumDao.upsertAll(changed)
        }
        if (deleteStale) {
            // Albums whose folder was emptied/deleted outside the app must
            // not linger as stale entries.
            if (albums.isEmpty()) {
                albumDao.clearAll()
            } else {
                albumDao.deleteNotIn(albums.map { it.bucketId })
            }
        }
    }

    fun observeAlbums(): Flow<List<Album>> = albumDao.observeAll().let { flow ->
        flow {
            flow.collect { entities ->
                emit(entities.map { entity ->
                    Album(
                        id = entity.id,
                        bucketId = entity.bucketId,
                        bucketName = entity.bucketName,
                        coverUri = entity.coverUri?.let { Uri.parse(it) },
                        itemCount = entity.itemCount,
                        dateModified = entity.dateModified
                    )
                })
            }
        }.flowOn(Dispatchers.IO)
    }

    fun observeTimeline(): Flow<List<MediaItem>> = mediaItemDao.observeTimeline().let { flow ->
        flow {
            flow.collect { entities ->
                emit(entities.map { MediaItem.fromEntity(it) })
            }
        }.flowOn(Dispatchers.IO)
    }

    fun observeFavorites(): Flow<List<MediaItem>> = mediaItemDao.observeFavorites().let { flow ->
        flow {
            flow.collect { entities ->
                emit(entities.map { MediaItem.fromEntity(it) })
            }
        }.flowOn(Dispatchers.IO)
    }

    fun observeHidden(): Flow<List<MediaItem>> = mediaItemDao.observeHidden().let { flow ->
        flow {
            flow.collect { entities ->
                emit(entities.map { MediaItem.fromEntity(it) })
            }
        }.flowOn(Dispatchers.IO)
    }

    fun observeTrash(): Flow<List<MediaItem>> = mediaItemDao.observeTrash().let { flow ->
        flow {
            flow.collect { entities ->
                emit(entities.map { MediaItem.fromEntity(it) })
            }
        }.flowOn(Dispatchers.IO)
    }

    fun observeTrashCount(): Flow<Int> = mediaItemDao.observeTrashCount()
    fun observeHiddenCount(): Flow<Int> = mediaItemDao.observeHiddenCount()
    fun observeFavoriteCount(): Flow<Int> = mediaItemDao.observeFavoriteCount()

    suspend fun deleteMedia(uris: List<Uri>): IntentSender? = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return@withContext MediaStore.createDeleteRequest(context.contentResolver, uris).intentSender
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                uris.forEach { context.contentResolver.delete(it, null, null) }
            } catch (e: SecurityException) {
                val recoverableSecurityException = e as? android.app.RecoverableSecurityException
                return@withContext recoverableSecurityException?.userAction?.actionIntent?.intentSender
            }
        } else {
            uris.forEach { context.contentResolver.delete(it, null, null) }
        }
        null
    }
}
