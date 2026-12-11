/*
 * AnimeRec - Anime Recommendation App
 * Copyright (C) 2025 Shuvam Banerji Seal
 *
 * Developed by: Shuvam Banerji Seal
 * GitHub: https://github.com/technicallittlemaster
 *
 * This file is part of AnimeRec.
 * Licensed under the MIT License.
 */
package com.animerec.app.ui.watchlist

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.animerec.app.AnimeRecApp
import com.animerec.app.data.Resource
import com.animerec.app.models.AnimeContent
import com.animerec.app.models.ContentType
import com.animerec.app.util.ErrorLogManager
import com.animerec.app.util.SingleLiveEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * ViewModel for the watchlist screen.
 */
class WatchlistViewModel(application: Application) : AndroidViewModel(application) {
    
    private val TAG = "WatchlistViewModel"
    private val repository = (application as AnimeRecApp).repository
    
    private val _watchlistItems = MutableLiveData<Resource<List<AnimeContent>>>(Resource.Loading)
    val watchlistItems: LiveData<Resource<List<AnimeContent>>> = _watchlistItems

    /** One-off messages for the user, such as a status change that failed. */
    private val _message = SingleLiveEvent<String>()
    val message: LiveData<String> = _message

    /**
     * Selected tab. Kept here because the fragment's view is rebuilt when the
     * user comes back from Details, which used to reset it to Anime.
     */
    var selectedTab = 0

    private var loadJob: Job? = null
    private var lastType: ContentType? = null

    /** True once a list has been requested, so a rebuilt view doesn't reload it. */
    fun hasLoaded(): Boolean = lastType != null
    
    /**
     * Load watchlist for specific content type.
     */
    fun loadWatchlist(contentType: ContentType) {
        // Only the newest request may update the screen; a slow response for
        // the previous tab used to overwrite the current one.
        loadJob?.cancel()
        lastType = contentType
        _watchlistItems.value = Resource.Loading
        
        loadJob = viewModelScope.launch {
            try {
                val result = when (contentType) {
                    ContentType.ANIME -> repository.getAnimeWatchlist()
                    ContentType.MANGA -> repository.getMangaWatchlist()
                    ContentType.NOVEL -> repository.getNovelWatchlist()
                }
                
                // The repository turns a cancelled request into an Error, so
                // check here that a newer load hasn't replaced this one.
                ensureActive()
                _watchlistItems.value = result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error loading watchlist", e)
                ErrorLogManager.logEvent(TAG, "ERROR", "Watchlist load failed: ${e.message}")
                _watchlistItems.value = Resource.Error("Failed to load watchlist: ${e.message}")
            }
        }
    }
    
    /**
     * Update the status of a content item.
     */
    fun updateStatus(content: AnimeContent, newStatus: String) {
        viewModelScope.launch {
            try {
                val result = when (content.type) {
                    ContentType.ANIME -> repository.updateAnimeStatus(content.id, newStatus)
                    ContentType.MANGA, ContentType.NOVEL -> repository.updateMangaStatus(content.id, newStatus)
                }
                
                if (result is Resource.Success) {
                    // Refresh the list on screen. Using content.type could
                    // switch a manga tab over to a different list.
                    loadWatchlist(lastType ?: content.type)
                } else if (result is Resource.Error) {
                    _message.value = "Couldn't update \"${content.title}\": ${result.message}"
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error updating status", e)
                ErrorLogManager.logEvent(TAG, "ERROR", "Status update failed: ${e.message}")
            }
        }
    }
    
    /**
     * Remove an item from the watchlist (by marking it as dropped or completed).
     */
    fun removeFromWatchlist(content: AnimeContent) {
        updateStatus(content, "dropped")
    }
}