package com.dparadox.tgbackup.gallery.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.dparadox.tgbackup.data.UploadedFileDao
import com.dparadox.tgbackup.gallery.data.GalleryRepository
import com.dparadox.tgbackup.gallery.model.MediaItem
import com.dparadox.tgbackup.gallery.model.TimelineItem
import dagger.hilt.android.lifecycle.HiltViewModel
import android.content.IntentSender
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Shared ViewModel for gallery grids that need paging + multi-select.
 * Timeline and album-detail screens both use this.
 */
@HiltViewModel
class GalleryGridViewModel @Inject constructor(
    private val galleryRepository: GalleryRepository,
    uploadedFileDao: UploadedFileDao
) : ViewModel() {

    /**
     * Local paths (content URIs) already backed up to Telegram — drives the
     * grid badge. Mapping runs off the main thread and the Room query is only
     * collected while a grid is actually observing it.
     */
    val backedUpPaths: StateFlow<Set<String>> =
        uploadedFileDao.getAllRecords()
            .map { records ->
                records.asSequence()
                    .filter { it.status == "success" && it.filePath.isNotEmpty() }
                    .map { it.filePath }
                    .toSet()
            }
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    val pagingTimeline: Flow<PagingData<TimelineItem>> = galleryRepository.pagingTimeline()
        .cachedIn(viewModelScope)

    val pagingFavorites: Flow<PagingData<MediaItem>> = galleryRepository.pagingFavorites()
        .cachedIn(viewModelScope)

    val pagingTrash: Flow<PagingData<MediaItem>> = galleryRepository.pagingTrash()
        .cachedIn(viewModelScope)

    // Lazy-init album paging per bucket (created on first access)
    private val albumPages = mutableMapOf<String, Flow<PagingData<MediaItem>>>()
    fun pagingByAlbum(bucketId: String): Flow<PagingData<MediaItem>> =
        albumPages.getOrPut(bucketId) {
            galleryRepository.pagingByAlbum(bucketId).cachedIn(viewModelScope)
        }

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private val _isSelectionMode = MutableStateFlow(false)
    val isSelectionMode: StateFlow<Boolean> = _isSelectionMode.asStateFlow()

    private val _selectedIds = MutableStateFlow<Set<Long>>(emptySet())
    val selectedIds: StateFlow<Set<Long>> = _selectedIds.asStateFlow()

    private val _pendingDeleteIntent = MutableStateFlow<IntentSender?>(null)
    val pendingDeleteIntent: StateFlow<IntentSender?> = _pendingDeleteIntent.asStateFlow()

    init {
        refreshMedia()
    }

    private var refreshJob: Job? = null
    private var refreshQueued = false

    fun refreshMedia() {
        if (refreshJob?.isActive == true) {
            // One follow-up run is enough; do not stack full rescans.
            refreshQueued = true
            return
        }
        refreshJob = viewModelScope.launch {
            _isSyncing.value = true
            try {
                do {
                    refreshQueued = false
                    galleryRepository.syncMediaStore()
                    galleryRepository.purgeExpiredTrash()
                } while (refreshQueued)
            } finally {
                _isSyncing.value = false
            }
        }
    }

    fun toggleFavorite(mediaStoreId: Long, isFavorite: Boolean) {
        viewModelScope.launch {
            galleryRepository.setFavorite(listOf(mediaStoreId), isFavorite)
        }
    }

    fun enterSelectionMode(mediaStoreId: Long) {
        _isSelectionMode.value = true
        _selectedIds.value = setOf(mediaStoreId)
    }

    fun toggleSelect(mediaStoreId: Long) {
        val current = _selectedIds.value
        _selectedIds.value = if (mediaStoreId in current) current - mediaStoreId else current + mediaStoreId
    }

    fun exitSelectionMode() {
        _isSelectionMode.value = false
        _selectedIds.value = emptySet()
    }

    fun moveToTrash(mediaStoreIds: List<Long>) {
        viewModelScope.launch {
            galleryRepository.moveToTrash(mediaStoreIds)
            exitSelectionMode()
        }
    }

    fun restoreFromTrash(mediaStoreIds: List<Long>) {
        viewModelScope.launch {
            galleryRepository.restoreFromTrash(mediaStoreIds)
            exitSelectionMode()
        }
    }

    fun deletePermanently(mediaStoreIds: List<Long>) {
        viewModelScope.launch {
            val intent = galleryRepository.deletePermanently(mediaStoreIds)
            if (intent != null) {
                _pendingDeleteIntent.value = intent
            }
            exitSelectionMode()
        }
    }

    fun consumeDeleteIntent() {
        _pendingDeleteIntent.value = null
    }

    fun batchFavorite(ids: List<Long>) {
        viewModelScope.launch {
            galleryRepository.setFavorite(ids, true)
            exitSelectionMode()
        }
    }

    fun batchUnfavorite(ids: List<Long>) {
        viewModelScope.launch {
            galleryRepository.setFavorite(ids, false)
            exitSelectionMode()
        }
    }

    fun emptyTrash() {
        viewModelScope.launch {
            val intent = galleryRepository.emptyTrash()
            if (intent != null) {
                _pendingDeleteIntent.value = intent
            } else {
                refreshMedia()
            }
            exitSelectionMode()
        }
    }

    fun restoreAllFromTrash() {
        viewModelScope.launch {
            galleryRepository.restoreAllFromTrash()
            exitSelectionMode()
        }
    }
}
