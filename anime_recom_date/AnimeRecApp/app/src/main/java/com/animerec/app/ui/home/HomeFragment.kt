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
package com.animerec.app.ui.home

import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.fragment.findNavController
import com.animerec.app.R
import com.animerec.app.data.Resource
import com.animerec.app.recommendation.RecommendationEngine
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yuyakaido.android.cardstackview.CardStackLayoutManager
import com.yuyakaido.android.cardstackview.CardStackListener
import com.yuyakaido.android.cardstackview.CardStackView
import com.yuyakaido.android.cardstackview.Direction
import com.yuyakaido.android.cardstackview.Duration
import com.yuyakaido.android.cardstackview.RewindAnimationSetting
import com.yuyakaido.android.cardstackview.StackFrom
import com.yuyakaido.android.cardstackview.SwipeAnimationSetting

/**
 * Home fragment with the swipe recommendation interface.
 */
class HomeFragment : Fragment(), CardStackListener {
    
    private lateinit var viewModel: RecommendationViewModel
    private var cardStackView: CardStackView? = null
    private var layoutManager: CardStackLayoutManager? = null
    private var adapter: AnimeCardAdapter? = null
    private var loadingIndicator: ProgressBar? = null
    private var emptyStateText: TextView? = null
    private var mediaFilterChipGroup: ChipGroup? = null
    private var undoButton: View? = null
    
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel = ViewModelProvider(this)[RecommendationViewModel::class.java]
    }
    
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_home, container, false)
    }
    
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        
        // Initialize UI components
        cardStackView = view.findViewById(R.id.card_stack_view)
        loadingIndicator = view.findViewById(R.id.loading_indicator)
        emptyStateText = view.findViewById(R.id.empty_state_text)
        mediaFilterChipGroup = view.findViewById(R.id.media_filter_chip_group)
        undoButton = view.findViewById(R.id.undo_button)
        
        // Set up media format filter chips
        mediaFilterChipGroup?.setOnCheckedStateChangeListener { _, checkedIds ->
            val filter = when {
                checkedIds.contains(R.id.chip_anime) -> "anime"
                checkedIds.contains(R.id.chip_manga) -> "manga"
                checkedIds.contains(R.id.chip_novel) -> "novel"
                else -> null // "All" or no selection
            }
            viewModel.setMediaFilter(filter)
        }
        
        // Enable hardware acceleration for smoother animations
        cardStackView?.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        
        // Set up the card stack view
        layoutManager = CardStackLayoutManager(requireContext(), this).apply {
            setStackFrom(StackFrom.Top)
            setVisibleCount(3)
            setTranslationInterval(8.0f)
            setScaleInterval(0.95f)
            setMaxDegree(20.0f)
            setDirections(Direction.HORIZONTAL + Direction.VERTICAL)
            setCanScrollHorizontal(true)
            setCanScrollVertical(true)
            setSwipeThreshold(0.3f)
        }
        
        adapter = AnimeCardAdapter(requireContext())
        
        cardStackView?.layoutManager = layoutManager
        cardStackView?.adapter = adapter
        
        // Observe recommendations
        viewModel.recommendations.observe(viewLifecycleOwner) { resource ->
            when (resource) {
                is Resource.Loading -> {
                    showLoading(true)
                    emptyStateText?.visibility = View.GONE
                }
                is Resource.Success -> {
                    showLoading(false)
                    
                    if (resource.data.isEmpty()) {
                        emptyStateText?.setText(R.string.no_recommendations)
                        emptyStateText?.visibility = View.VISIBLE
                        cardStackView?.visibility = View.GONE
                    } else {
                        emptyStateText?.visibility = View.GONE
                        cardStackView?.visibility = View.VISIBLE
                        // A fresh adapter means the view was just rebuilt
                        // (back from Details, tab switch, rotation). Put the
                        // stack back on the card the user was looking at
                        // instead of starting the deck over at card 0.
                        val freshAdapter = (adapter?.itemCount ?: 0) == 0
                        adapter?.submitList(resource.data) {
                            if (freshAdapter) restoreStackPosition(resource.data.size)
                            updateStackExhaustedState()
                        }
                        
                        // Check if we should show the tutorial
                        showSwipeTutorialIfNeeded()
                    }
                    updateUndoVisibility()
                }
                is Resource.Error -> {
                    showLoading(false)
                    Toast.makeText(requireContext(), resource.message, Toast.LENGTH_LONG).show()
                    
                    // If we have no recommendations, show empty state
                    if ((adapter?.itemCount ?: 0) == 0) {
                        emptyStateText?.text = getString(R.string.home_load_failed, resource.message)
                        emptyStateText?.visibility = View.VISIBLE
                        cardStackView?.visibility = View.GONE
                    }
                }
            }
        }
        
        // Set up swipe instruction clicks to perform the swipe actions
        view.findViewById<TextView>(R.id.swipe_left_instruction).setOnClickListener {
            if ((adapter?.itemCount ?: 0) > 0) {
                performSwipe(Direction.Left)
            }
        }
        
        view.findViewById<TextView>(R.id.swipe_right_instruction).setOnClickListener {
            if ((adapter?.itemCount ?: 0) > 0) {
                performSwipe(Direction.Right)
            }
        }
        
        view.findViewById<TextView>(R.id.swipe_up_instruction).setOnClickListener {
            if ((adapter?.itemCount ?: 0) > 0) {
                performSwipe(Direction.Top)
            }
        }
        
        view.findViewById<TextView>(R.id.swipe_down_instruction).setOnClickListener {
            if ((adapter?.itemCount ?: 0) > 0) {
                performSwipe(Direction.Bottom)
            }
        }
        
        // When the list is replaced rather than appended (filter switch,
        // refresh, first load), the layout manager's topPosition still points
        // into the *old* list. Left alone, the stack shows the wrong card and
        // the next swipe records against the wrong item.
        viewModel.resetStackPosition.observe(viewLifecycleOwner) {
            viewModel.stackTopPosition = 0
            layoutManager?.topPosition = 0
            cardStackView?.scrollToPosition(0)
        }

        // When every card has been swiped, the stack is empty but nothing
        // said so. The empty-state text doubles as a refresh button.
        emptyStateText?.setOnClickListener {
            if (viewModel.recommendations.value !is Resource.Loading) {
                viewModel.refreshRecommendations()
            }
        }

        // Undo the last swipe
        undoButton?.setOnClickListener { viewModel.undoLastSwipe() }

        viewModel.undoAvailable.observe(viewLifecycleOwner) { updateUndoVisibility() }

        viewModel.undoEvent.observe(viewLifecycleOwner) { message ->
            rewindCard()
            Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
        }

        viewModel.message.observe(viewLifecycleOwner) { message ->
            Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
        }

        // Load initial recommendations. The ViewModel outlives this view, so
        // when the view is rebuilt the list is already there; reloading it
        // would swap in a new deck and throw away the user's place.
        if (viewModel.recommendations.value !is Resource.Success) {
            viewModel.loadRecommendations()
        }
    }
    
    /**
     * Show swipe tutorial dialog for first-time users.
     */
    private fun showSwipeTutorialIfNeeded() {
        val prefs = requireContext().getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        val tutorialShown = prefs.getBoolean("swipe_tutorial_shown", false)
        
        if (!tutorialShown) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("How to Use")
                .setMessage(
                    "• Swipe RIGHT to add to your watchlist\n" +
                    "• Swipe LEFT to mark as not interested\n" +
                    "• Swipe UP to mark as already watched/read\n" +
                    "• Swipe DOWN to view more details"
                )
                .setPositiveButton("Got it!") { _, _ ->
                    prefs.edit().putBoolean("swipe_tutorial_shown", true).apply()
                }
                .setCancelable(false)
                .show()
        }
    }
    
    /**
     * Animate the last-swiped card back onto the stack.
     */
    private fun rewindCard() {
        val setting = RewindAnimationSetting.Builder()
            .setDirection(Direction.Bottom)
            .setDuration(Duration.Normal.duration)
            .build()
        layoutManager?.setRewindAnimationSetting(setting)
        cardStackView?.rewind()
    }

    /** Move the stack back to the card the user had reached before the view was rebuilt. */
    private fun restoreStackPosition(size: Int) {
        val position = viewModel.stackTopPosition.coerceIn(0, size)
        if (position == 0) return
        layoutManager?.topPosition = position
        cardStackView?.scrollToPosition(position)
    }

    /**
     * Show the "all caught up" state once the user has swiped past the last
     * card, and hide it again when more cards arrive or a swipe is undone.
     */
    private fun updateStackExhaustedState() {
        val count = adapter?.itemCount ?: 0
        val top = layoutManager?.topPosition ?: 0
        if (count == 0) return // Empty and error states are handled by the observer.
        val exhausted = top >= count
        if (exhausted) {
            emptyStateText?.setText(R.string.home_all_caught_up)
            emptyStateText?.visibility = View.VISIBLE
        } else {
            emptyStateText?.visibility = View.GONE
        }
    }

    private fun updateUndoVisibility() {
        val canUndo = viewModel.undoAvailable.value == true && (adapter?.itemCount ?: 0) > 0
        undoButton?.visibility = if (canUndo) View.VISIBLE else View.GONE
    }

    /**
     * Perform a swipe in the given direction.
     */
    private fun performSwipe(direction: Direction) {
        val setting = SwipeAnimationSetting.Builder()
            .setDirection(direction)
            .setDuration(Duration.Slow.duration) // Changed from Normal to Slow for better visibility
            .build()
        
        layoutManager?.setSwipeAnimationSetting(setting)
        cardStackView?.swipe()
    }
    
    /**
     * Show or hide the loading indicator.
     */
    private fun showLoading(isLoading: Boolean) {
        loadingIndicator?.visibility = if (isLoading) View.VISIBLE else View.GONE
    }
    
    // CardStackListener implementation
    override fun onCardDragging(direction: Direction?, ratio: Float) {
        // Update UI based on drag direction if needed
    }
    
    override fun onCardSwiped(direction: Direction?) {
        val currentAdapter = adapter ?: return
        val currentLayoutManager = layoutManager ?: return
        if (currentAdapter.itemCount == 0) return
        
        val swipedPosition = currentLayoutManager.topPosition - 1
        if (swipedPosition < 0 || swipedPosition >= currentAdapter.itemCount) return
        
        val swipedItem = currentAdapter.currentList[swipedPosition]
        viewModel.stackTopPosition = currentLayoutManager.topPosition
        
        when (direction) {
            Direction.Right -> {
                // Add to watchlist / readlist
                viewModel.addToWatchlist(swipedItem)
                val listName = if (swipedItem.type == com.animerec.app.models.ContentType.ANIME) "watchlist" else "readlist"
                Toast.makeText(requireContext(), "Added to $listName", Toast.LENGTH_SHORT).show()
            }
            Direction.Left -> {
                // Mark as not interested
                viewModel.markAsNotInterested(swipedItem)
                Toast.makeText(requireContext(), "Marked as not interested", Toast.LENGTH_SHORT).show()
            }
            Direction.Top -> {
                // Mark as already watched
                viewModel.markAsWatched(swipedItem)
                Toast.makeText(requireContext(), "Marked as watched", Toast.LENGTH_SHORT).show()
            }
            Direction.Bottom -> {
                // Show details
                viewModel.showDetails(swipedItem)
                
                // Navigate to details fragment (safe — check current destination first)
                try {
                    val navController = findNavController()
                    if (navController.currentDestination?.id == R.id.homeFragment) {
                        val bundle = Bundle().apply {
                            putInt("contentId", swipedItem.id)
                            putString("contentType", swipedItem.type.name)
                        }
                        navController.navigate(R.id.action_homeFragment_to_detailsFragment, bundle)
                    }
                } catch (e: IllegalArgumentException) {
                    Log.w("HomeFragment", "Navigation to details failed: ${e.message}")
                }
            }
            else -> {}
        }
        
        // Load more if needed
        if (currentLayoutManager.topPosition >= currentAdapter.itemCount - 3) {
            viewModel.loadMoreRecommendations()
        }
        updateStackExhaustedState()
    }
    
    override fun onCardRewound() {
        viewModel.stackTopPosition = layoutManager?.topPosition ?: 0
        updateStackExhaustedState()
    }
    
    override fun onCardCanceled() {
        // Handle card cancellation if needed
    }
    
    override fun onCardAppeared(view: View?, position: Int) {
        // Handle card appearance if needed
    }
    
    override fun onCardDisappeared(view: View?, position: Int) {
        // Handle card disappearance if needed
    }
    
    override fun onDestroyView() {
        // Null out all view references to prevent 34+ MB memory leak.
        // CardStackView cannot accept null layout manager / adapter at the
        // library level, so we just drop our strong references instead.
        cardStackView = null
        layoutManager = null
        adapter = null
        loadingIndicator = null
        emptyStateText = null
        mediaFilterChipGroup = null
        undoButton = null
        super.onDestroyView()
    }
}