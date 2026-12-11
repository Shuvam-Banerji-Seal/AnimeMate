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
package com.animerec.app.ui.history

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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * ViewModel for the history screen.
 */
class HistoryViewModel(application: Application) : AndroidViewModel(application) {
    
    private val TAG = "HistoryViewModel"
    private val repository = (application as AnimeRecApp).repository
    
    private val _historyItems = MutableLiveData<Resource<List<AnimeContent>>>(Resource.Loading)
    val historyItems: LiveData<Resource<List<AnimeContent>>> = _historyItems

    /**
     * Selected tabs. They live here, not in the fragment, because the
     * fragment's view is rebuilt every time the user comes back from Details;
     * the tabs used to snap back to Anime / Completed while the list showed
     * whatever had been loaded last.
     */
    var contentTab = 0
    var statusTab = 0

    /** One-off messages for the user, such as a rating that failed to save. */
    private val _message = com.animerec.app.util.SingleLiveEvent<String>()
    val message: LiveData<String> = _message

    private var loadJob: Job? = null
    private var lastType: ContentType? = null
    private var lastStatus: String? = null

    /** True once a list has been requested, so a rebuilt view doesn't reload it. */
    fun hasLoaded(): Boolean = lastStatus != null

    /** Reload whatever list is on screen, e.g. after a rating changes. */
    fun reload() {
        val type = lastType ?: return
        val status = lastStatus ?: return
        loadHistory(type, status)
    }
    
    /**
     * Load history items for a specific content type and status.
     */
    fun loadHistory(contentType: ContentType, status: String) {
        // Cancel the previous request: switching tabs quickly used to let a
        // slow, older response land last and show the wrong list.
        loadJob?.cancel()
        lastType = contentType
        lastStatus = status
        _historyItems.value = Resource.Loading
        
        loadJob = viewModelScope.launch {
            try {
                val result = when (contentType) {
                    ContentType.ANIME -> repository.getAnimeList(status)
                    ContentType.MANGA -> repository.getMangaList(status)
                    ContentType.NOVEL -> repository.getNovelList(status)
                }
                
                // The repository turns a cancelled request into an Error, so
                // check here that a newer load hasn't replaced this one.
                ensureActive()
                _historyItems.value = result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error loading history", e)
                ErrorLogManager.logEvent(TAG, "ERROR", "History load failed: ${e.message}")
                _historyItems.value = Resource.Error("Failed to load history: ${e.message}")
            }
        }
    }
    
    /**
     * Rate a content item.
     */
    fun rateContent(content: AnimeContent, score: Int) {
        viewModelScope.launch {
            try {
                val result = when (content.type) {
                    ContentType.ANIME -> repository.rateAnime(content.id, score)
                    ContentType.MANGA, ContentType.NOVEL -> repository.rateManga(content.id, score)
                }
                
                if (result is Resource.Success) {
                    // Refresh the list the user is looking at. This used to
                    // guess the list from the item's status text and could
                    // switch the screen to a different list.
                    reload()
                } else if (result is Resource.Error) {
                    _message.value = "Couldn't save your rating: ${result.message}"
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error rating content", e)
                ErrorLogManager.logEvent(TAG, "ERROR", "Rating failed: ${e.message}")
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
                    // Refresh the list on screen; the item drops out of it
                    // if it moved to another status.
                    reload()
                } else if (result is Resource.Error) {
                    _message.value = "Couldn't update the status: ${result.message}"
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error updating status", e)
                ErrorLogManager.logEvent(TAG, "ERROR", "Status update failed: ${e.message}")
            }
        }
    }
}