/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.candidates.horizontal

import android.content.res.Configuration
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.RectShape
import android.view.View
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.CandidateWord
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.daemon.launchOnReady
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.BooleanKey.ExpandedCandidatesEmpty
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.TransitionEvent.ExpandedCandidatesUpdated
import org.fcitx.fcitx5.android.input.bar.KawaiiBarComponent
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.candidates.CandidateViewHolder
import org.fcitx.fcitx5.android.input.candidates.expanded.decoration.FlexboxVerticalDecoration
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateMode.AlwaysFillWidth
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateMode.AutoFillWidth
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateMode.NeverFillWidth
import org.fcitx.fcitx5.android.input.dependency.UniqueViewComponent
import org.fcitx.fcitx5.android.input.dependency.context
import org.fcitx.fcitx5.android.input.dependency.fcitx
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.inputView
import org.fcitx.fcitx5.android.input.dependency.theme
import org.mechdancer.dependency.manager.must
import splitties.dimensions.dp
import timber.log.Timber
import kotlin.math.max

class HorizontalCandidateComponent :
    UniqueViewComponent<HorizontalCandidateComponent, RecyclerView>(), InputBroadcastReceiver {

    companion object {
        private const val LOAD_MORE_BATCH_SIZE = 48
        private const val LOAD_MORE_THRESHOLD = 8
    }

    private val context by manager.context()
    private val service by manager.inputMethodService()
    private val fcitx by manager.fcitx()
    private val theme by manager.theme()
    private val inputView by manager.inputView()
    private val bar: KawaiiBarComponent by manager.must()

    private val fillStyle by AppPrefs.getInstance().keyboard.horizontalCandidateStyle
    private val maxSpanCountPref by lazy {
        AppPrefs.getInstance().keyboard.run {
            if (context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT)
                expandedCandidateGridSpanCount
            else
                expandedCandidateGridSpanCountLandscape
        }
    }

    private var layoutMinWidth = 0

    private var candidateGeneration = 0
    private var hasMoreCandidates = false
    private var isLoadingMore = false
    private var loadMoreScheduled = false
    private var loadMoreJob: Job? = null

    // Since expanded candidate window is created once the expand button was clicked,
    // we need to replay the last offset
    private val _expandedCandidateOffset = MutableSharedFlow<Int>(
        replay = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    val expandedCandidateOffset = _expandedCandidateOffset.asSharedFlow()

    private fun refreshExpanded(childCount: Int) {
        _expandedCandidateOffset.tryEmit(childCount)
        bar.expandButtonStateMachine.push(
            ExpandedCandidatesUpdated,
            ExpandedCandidatesEmpty to (adapter.total == childCount)
        )
    }

    val adapter: HorizontalCandidateViewAdapter by lazy {
        object : HorizontalCandidateViewAdapter(theme) {
            override fun onBindViewHolder(holder: CandidateViewHolder, position: Int) {
                super.onBindViewHolder(holder, position)
                holder.itemView.setOnClickListener {
                    fcitx.launchOnReady { it.select(holder.idx) }
                }
                holder.itemView.setOnLongClickListener {
                    inputView.showCandidateActionMenu(holder.idx, holder.candidate.text, holder.ui.root)
                    true
                }
            }

            override fun onViewRecycled(holder: CandidateViewHolder) {
                holder.itemView.setOnClickListener(null)
                holder.itemView.setOnLongClickListener(null)
                super.onViewRecycled(holder)
            }
        }
    }

    val layoutManager: LinearLayoutManager by lazy {
        object : LinearLayoutManager(context, RecyclerView.HORIZONTAL, false) {
            private var fillExtraWidth = 0
            private var lastLayoutWidth = -1

            override fun canScrollVertically() = false
            override fun canScrollHorizontally() = true

            override fun onLayoutChildren(
                recycler: RecyclerView.Recycler,
                state: RecyclerView.State
            ) {
                if (width != lastLayoutWidth) {
                    lastLayoutWidth = width
                    fillExtraWidth = 0
                }
                super.onLayoutChildren(recycler, state)
            }

            override fun measureChildWithMargins(child: View, widthUsed: Int, heightUsed: Int) {
                val lp = child.layoutParams as RecyclerView.LayoutParams
                val heightSpec = RecyclerView.LayoutManager.getChildMeasureSpec(
                    height,
                    heightMode,
                    paddingTop + paddingBottom + lp.topMargin + lp.bottomMargin + heightUsed,
                    lp.height,
                    canScrollVertically()
                )
                // measure the natural width first
                child.measure(
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    heightSpec
                )
                val naturalWidth = child.measuredWidth
                val targetWidth = when (fillStyle) {
                    NeverFillWidth -> naturalWidth
                    AutoFillWidth -> max(naturalWidth, layoutMinWidth)
                    AlwaysFillWidth -> naturalWidth + fillExtraWidth
                }
                if (targetWidth != naturalWidth) {
                    child.measure(
                        View.MeasureSpec.makeMeasureSpec(targetWidth, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(child.measuredHeight, View.MeasureSpec.EXACTLY)
                    )
                }
            }

            override fun onItemsChanged(recyclerView: RecyclerView) {
                super.onItemsChanged(recyclerView)
                fillExtraWidth = 0
            }

            override fun onItemsAdded(recyclerView: RecyclerView, positionStart: Int, itemCount: Int) {
                super.onItemsAdded(recyclerView, positionStart, itemCount)
                fillExtraWidth = 0
            }

            override fun onItemsRemoved(
                recyclerView: RecyclerView,
                positionStart: Int,
                itemCount: Int
            ) {
                super.onItemsRemoved(recyclerView, positionStart, itemCount)
                fillExtraWidth = 0
            }

            private fun updateFillWidth() {
                if (fillStyle != AlwaysFillWidth) {
                    if (fillExtraWidth != 0) {
                        fillExtraWidth = 0
                        requestLayout()
                    }
                    return
                }
                if (fillExtraWidth != 0 || adapter.itemCount == 0 ||
                    childCount != adapter.itemCount
                ) {
                    return
                }
                val available = width - paddingLeft - paddingRight
                var used = 0
                for (i in 0 until childCount) {
                    val child = getChildAt(i) ?: continue
                    used += getDecoratedMeasuredWidth(child)
                    val lp = child.layoutParams as RecyclerView.LayoutParams
                    used += lp.leftMargin + lp.rightMargin
                }
                val free = available - used
                if (free > 0) {
                    fillExtraWidth = free / childCount
                    if (fillExtraWidth > 0) requestLayout()
                }
            }

            override fun onLayoutCompleted(state: RecyclerView.State) {
                super.onLayoutCompleted(state)
                updateFillWidth()
                refreshExpanded(childCount)
                val lastVisible = findLastVisibleItemPosition()
                if (lastVisible == RecyclerView.NO_POSITION ||
                    lastVisible >= adapter.itemCount - 1 - LOAD_MORE_THRESHOLD
                ) {
                    scheduleLoadMore()
                }
            }
        }
    }

    private fun scheduleLoadMore() {
        if (loadMoreScheduled || isLoadingMore || !hasMoreCandidates) return
        loadMoreScheduled = true
        view.post {
            loadMoreScheduled = false
            maybeLoadMore()
        }
    }

    private fun maybeLoadMore() {
        if (isLoadingMore || !hasMoreCandidates) return
        val offset = adapter.candidates.size
        if (offset == 0) return
        val total = adapter.total
        if (total >= 0 && offset >= total) {
            hasMoreCandidates = false
            return
        }
        isLoadingMore = true
        val generation = candidateGeneration
        loadMoreJob = service.lifecycleScope.launch(Dispatchers.Main) {
            val more = try {
                fcitx.runOnReady { getCandidates(offset, LOAD_MORE_BATCH_SIZE) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Failed to load more candidates")
                emptyArray<CandidateWord>()
            }
            if (generation != candidateGeneration) return@launch
            if (more.isEmpty()) {
                isLoadingMore = false
                hasMoreCandidates = false
                return@launch
            }
            appendLoadedCandidates(more, total, generation)
        }
    }

    private fun appendLoadedCandidates(
        more: Array<CandidateWord>,
        total: Int,
        generation: Int
    ) {
        if (generation != candidateGeneration) return
        // RecyclerView throws if its adapter is mutated during layout or scroll
        if (view.isComputingLayout) {
            view.post { appendLoadedCandidates(more, total, generation) }
            return
        }
        isLoadingMore = false
        adapter.appendCandidates(more)
        if (more.size < LOAD_MORE_BATCH_SIZE ||
            (total >= 0 && adapter.candidates.size >= total)
        ) {
            hasMoreCandidates = false
        }
    }

    private val dividerDrawable by lazy {
        ShapeDrawable(RectShape()).apply {
            val intrinsicSize = max(1, context.dp(1))
            intrinsicWidth = intrinsicSize
            intrinsicHeight = intrinsicSize
            paint.color = theme.dividerColor
        }
    }

    override val view by lazy {
        object : RecyclerView(context) {
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                if (fillStyle == AutoFillWidth) {
                    val maxSpanCount = maxSpanCountPref.getValue()
                    layoutMinWidth = max(0, w / maxSpanCount - dividerDrawable.intrinsicWidth)
                }
            }
        }.apply {
            id = R.id.candidate_view
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            isHorizontalScrollBarEnabled = false
            adapter = this@HorizontalCandidateComponent.adapter
            layoutManager = this@HorizontalCandidateComponent.layoutManager
            addItemDecoration(FlexboxVerticalDecoration(dividerDrawable))
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (dx == 0) return
                    val itemCount = this@HorizontalCandidateComponent.adapter.itemCount
                    if (itemCount == 0) return
                    val lastVisible =
                        this@HorizontalCandidateComponent.layoutManager.findLastVisibleItemPosition()
                    if (lastVisible != RecyclerView.NO_POSITION &&
                        lastVisible >= itemCount - 1 - LOAD_MORE_THRESHOLD
                    ) {
                        scheduleLoadMore()
                    }
                }
            })
        }
    }

    override fun onCandidateUpdate(data: FcitxEvent.CandidateListEvent.Data) {
        val candidates = data.candidates
        val total = data.total
        candidateGeneration++
        loadMoreJob?.cancel()
        loadMoreJob = null
        isLoadingMore = false
        hasMoreCandidates = candidates.isNotEmpty() && (total < 0 || candidates.size < total)
        val maxSpanCount = maxSpanCountPref.getValue()
        when (fillStyle) {
            AutoFillWidth -> {
                layoutMinWidth =
                    max(0, view.width / maxSpanCount - dividerDrawable.intrinsicWidth)
            }
            NeverFillWidth, AlwaysFillWidth -> {
                layoutMinWidth = 0
            }
        }
        adapter.updateCandidates(candidates, total)
        view.scrollToPosition(0)
        // not sure why empty candidates won't trigger `LinearLayoutManager#onLayoutCompleted()`
        if (candidates.isEmpty()) {
            refreshExpanded(0)
        }
    }
}
