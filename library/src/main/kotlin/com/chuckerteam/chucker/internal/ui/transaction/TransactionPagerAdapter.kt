package com.chuckerteam.chucker.internal.ui.transaction

import android.content.Context
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.FragmentStatePagerAdapter
import androidx.viewpager.widget.PagerAdapter
import com.chuckerteam.chucker.R

internal class TransactionPagerAdapter(
    context: Context,
    fm: FragmentManager,
) : FragmentStatePagerAdapter(fm, BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT) {
    private val titles =
        arrayOf(
            context.getString(R.string.chucker_overview),
            context.getString(R.string.chucker_request),
            context.getString(R.string.chucker_response),
            context.getString(R.string.chucker_events),
        )

    private var showEventsTab = false

    fun setShowEventsTab(show: Boolean) {
        if (showEventsTab != show) {
            showEventsTab = show
            notifyDataSetChanged()
        }
    }

    override fun getItem(position: Int): Fragment =
        when (position) {
            OVERVIEW_TAB_INDEX -> TransactionOverviewFragment()
            REQUEST_TAB_INDEX -> TransactionPayloadFragment.newInstance(PayloadType.REQUEST)
            RESPONSE_TAB_INDEX -> TransactionPayloadFragment.newInstance(PayloadType.RESPONSE)
            EVENTS_TAB_INDEX -> TransactionEventsFragment.newInstance()
            else -> throw IllegalArgumentException("no item")
        }

    override fun getCount(): Int = if (showEventsTab) SSE_TAB_COUNT else DEFAULT_TAB_COUNT

    override fun getPageTitle(position: Int): CharSequence = titles[position]

    override fun getItemPosition(item: Any): Int =
        if (!showEventsTab && item is TransactionEventsFragment) {
            PagerAdapter.POSITION_NONE
        } else {
            PagerAdapter.POSITION_UNCHANGED
        }

    private companion object {
        private const val OVERVIEW_TAB_INDEX = 0
        private const val REQUEST_TAB_INDEX = 1
        private const val RESPONSE_TAB_INDEX = 2
        private const val EVENTS_TAB_INDEX = 3
        private const val DEFAULT_TAB_COUNT = 3
        private const val SSE_TAB_COUNT = 4
    }
}
