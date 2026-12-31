package com.chuckerteam.chucker.internal.ui.transaction

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.widget.SearchView
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import com.chuckerteam.chucker.R
import com.chuckerteam.chucker.databinding.ChuckerFragmentTransactionEventsBinding
import com.chuckerteam.chucker.internal.data.entity.HttpTransaction
import com.chuckerteam.chucker.internal.data.entity.SseEvent

internal class TransactionEventsFragment :
    Fragment(),
    SearchView.OnQueryTextListener {
    private val viewModel: TransactionViewModel by activityViewModels { TransactionViewModelFactory() }

    private var binding: ChuckerFragmentTransactionEventsBinding? = null
    private val eventsAdapter = TransactionEventsAdapter(::copyEventPayload)

    private var allEvents: List<SseEvent> = emptyList()
    private var currentTransaction: HttpTransaction? = null
    private var currentSearchQuery: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        setHasOptionsMenu(true)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val viewBinding = ChuckerFragmentTransactionEventsBinding.inflate(inflater, container, false)
        binding = viewBinding
        return viewBinding.root
    }

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)

        binding?.eventsRecyclerView?.apply {
            setHasFixedSize(false)
            adapter = eventsAdapter
            addItemDecoration(DividerItemDecoration(requireContext(), LinearLayoutManager.VERTICAL))
        }

        viewModel.transaction.observe(viewLifecycleOwner) { transaction ->
            currentTransaction = transaction
            renderHeader(transaction)
            renderFilteredEvents()
        }

        viewModel.sseEvents.observe(viewLifecycleOwner) { events ->
            val hadEvents = allEvents.isNotEmpty()
            allEvents = events
            eventsAdapter.pruneExpansionState(events)
            binding?.bindRetryInterval(events)
            renderHeader(currentTransaction)
            renderFilteredEvents()
            if (hadEvents != events.isNotEmpty()) {
                requireActivity().invalidateOptionsMenu()
            }
        }
    }

    override fun onDestroyView() {
        binding?.eventsRecyclerView?.adapter = null
        binding = null
        super.onDestroyView()
    }

    @Suppress("DEPRECATION")
    override fun onCreateOptionsMenu(
        menu: Menu,
        inflater: MenuInflater,
    ) {
        menu.findItem(R.id.encode_url)?.isVisible = false
        menu.findItem(R.id.save_body)?.isVisible = false

        val searchMenuItem = menu.findItem(R.id.search)
        if (searchMenuItem != null) {
            searchMenuItem.isVisible = allEvents.isNotEmpty()
            val searchView = searchMenuItem.actionView as? SearchView
            searchView?.setOnQueryTextListener(this)
            searchView?.setIconifiedByDefault(true)
        }

        super.onCreateOptionsMenu(menu, inflater)
    }

    override fun onQueryTextSubmit(query: String): Boolean = false

    override fun onQueryTextChange(newText: String): Boolean {
        currentSearchQuery = newText
        renderFilteredEvents()
        return true
    }

    private fun renderHeader(transaction: HttpTransaction?) {
        val viewBinding = binding ?: return
        val count = maxOf(transaction?.sseEventCount ?: 0, allEvents.size)
        val countLabel =
            resources.getQuantityString(R.plurals.chucker_sse_event_count, count, count)
        val isClosed = transaction?.sseStreamClosed == true
        val isTruncated = transaction?.sseEventsTruncated == true

        viewBinding.eventsHeader.text =
            when {
                isClosed && isTruncated ->
                    getString(R.string.chucker_sse_header_closed_capped, countLabel, allEvents.size)
                isClosed ->
                    getString(R.string.chucker_sse_header_closed, countLabel)
                isTruncated ->
                    getString(R.string.chucker_sse_header_live_capped, countLabel, allEvents.size)
                else ->
                    getString(R.string.chucker_sse_header_live, countLabel)
            }
    }

    private fun renderFilteredEvents() {
        val viewBinding = binding ?: return
        val filtered = filterEvents(allEvents, currentSearchQuery)
        eventsAdapter.submitList(filtered)

        val isEmpty = filtered.isEmpty()
        viewBinding.eventsRecyclerView.isVisible = !isEmpty
        viewBinding.eventsEmptyView.isVisible = isEmpty
        if (isEmpty) {
            viewBinding.eventsEmptyView.setText(resolveEmptyMessageRes())
        }
    }

    private fun resolveEmptyMessageRes(): Int =
        when {
            currentSearchQuery.isNotBlank() && allEvents.isNotEmpty() ->
                R.string.chucker_sse_search_no_matches
            currentTransaction?.sseStreamClosed == true ->
                R.string.chucker_sse_events_empty_closed
            else ->
                R.string.chucker_sse_events_empty_live
        }

    private fun copyEventPayload(event: SseEvent) {
        val context = context ?: return
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = ClipData.newPlainText(event.eventType, event.data)
        clipboard.setPrimaryClip(clip)
        Toast.makeText(context, R.string.chucker_sse_event_copied, Toast.LENGTH_SHORT).show()
    }

    companion object {
        fun newInstance(): TransactionEventsFragment = TransactionEventsFragment()

        internal fun filterEvents(
            events: List<SseEvent>,
            query: String,
        ): List<SseEvent> {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return events
            return events.filter { event ->
                event.data.contains(trimmed, ignoreCase = true) ||
                    event.eventType.contains(trimmed, ignoreCase = true) ||
                    event.eventId?.contains(trimmed, ignoreCase = true) == true
            }
        }
    }
}

internal fun ChuckerFragmentTransactionEventsBinding.bindRetryInterval(events: List<SseEvent>) {
    // The parser carries the last valid retry value forward to subsequent events.
    val retryMs = events.lastOrNull()?.retryMs
    eventsRetry.isVisible = retryMs != null
    eventsRetry.text = retryMs?.let { root.resources.getString(R.string.chucker_sse_retry_interval, it) }
}
