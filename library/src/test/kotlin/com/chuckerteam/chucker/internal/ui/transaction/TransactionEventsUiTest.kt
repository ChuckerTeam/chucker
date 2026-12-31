package com.chuckerteam.chucker.internal.ui.transaction

import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager.widget.PagerAdapter
import com.chuckerteam.chucker.R
import com.chuckerteam.chucker.databinding.ChuckerFragmentTransactionEventsBinding
import com.chuckerteam.chucker.internal.data.entity.SseEvent
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
internal class TransactionEventsUiTest {
    @Test
    fun `retry header follows the latest saved event including zero and clears on removal`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.setTheme(R.style.Chucker_Theme)
        val binding = ChuckerFragmentTransactionEventsBinding.inflate(LayoutInflater.from(context))
        val event = sampleEvent(0, "message", null, "first")
        binding.bindRetryInterval(listOf(event))
        assertThat(binding.eventsRetry.visibility).isEqualTo(View.GONE)

        val first = event.copy(retryMs = 3000L)
        binding.bindRetryInterval(listOf(first))
        assertThat(binding.eventsRetry.text.toString()).isEqualTo("Last retry interval: 3000 ms")
        binding.bindRetryInterval(listOf(first, event.copy(sequenceNumber = 1, retryMs = 0L)))
        assertThat(binding.eventsRetry.visibility).isEqualTo(View.VISIBLE)
        assertThat(binding.eventsRetry.text.toString()).isEqualTo("Last retry interval: 0 ms")

        binding.bindRetryInterval(emptyList())
        assertThat(binding.eventsRetry.visibility).isEqualTo(View.GONE)
        assertThat(binding.eventsRetry.text.toString()).isEmpty()
    }

    @Test
    fun `filterEvents matches data, eventType, and eventId case-insensitively`() {
        val events =
            listOf(
                sampleEvent(sequence = 0, type = "message", id = "evt-1", data = """{"delta":"Hello"}"""),
                sampleEvent(sequence = 1, type = "tool_call", id = "evt-2", data = """{"name":"search"}"""),
                sampleEvent(sequence = 2, type = "done", id = null, data = "[DONE]"),
            )

        assertThat(TransactionEventsFragment.filterEvents(events, "   ")).hasSize(3)
        assertThat(TransactionEventsFragment.filterEvents(events, "hello").map { it.sequenceNumber })
            .containsExactly(0)
        assertThat(TransactionEventsFragment.filterEvents(events, "TOOL_CALL").map { it.sequenceNumber })
            .containsExactly(1)
        assertThat(TransactionEventsFragment.filterEvents(events, "evt-2").map { it.sequenceNumber })
            .containsExactly(1)
        assertThat(TransactionEventsFragment.filterEvents(events, "missing")).isEmpty()
    }

    @Test
    fun `pager adapter toggles conditional Events tab cleanly`() {
        val activity = Robolectric.buildActivity(FragmentActivity::class.java).setup().get()
        val adapter = TransactionPagerAdapter(activity, activity.supportFragmentManager)

        assertThat(adapter.count).isEqualTo(3)
        assertThat(adapter.getPageTitle(2)).isEqualTo(activity.getString(R.string.chucker_response))

        adapter.setShowEventsTab(true)
        assertThat(adapter.count).isEqualTo(4)
        assertThat(adapter.getPageTitle(3)).isEqualTo(activity.getString(R.string.chucker_events))
        val eventsFragment = adapter.getItem(3)
        assertThat(eventsFragment).isInstanceOf(TransactionEventsFragment::class.java)

        adapter.setShowEventsTab(false)
        assertThat(adapter.count).isEqualTo(3)
        assertThat(adapter.getItemPosition(eventsFragment)).isEqualTo(PagerAdapter.POSITION_NONE)
    }

    @Test
    fun `events adapter binds offset, event type, optional id, and invokes click callback`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.setTheme(R.style.Chucker_Theme)
        val parent = FrameLayout(context)
        var clicked: SseEvent? = null
        val adapter = TransactionEventsAdapter { clicked = it }

        val withId = sampleEvent(sequence = 0, type = "message", id = "42", data = "payload-1", offsetMs = 140L)
        val withoutId = sampleEvent(sequence = 1, type = "done", id = null, data = "[DONE]", offsetMs = 380L)
        val untimed =
            withoutId.copy(
                receivedAtMillis = SseEvent.TIMING_UNAVAILABLE,
                offsetMs = SseEvent.TIMING_UNAVAILABLE,
            )
        val zero = sampleEvent(sequence = 2, type = "message", id = null, data = "first", offsetMs = 0L)
        adapter.submitList(listOf(withId, untimed, zero))

        val holder0 = adapter.onCreateViewHolder(parent, 0)
        adapter.onBindViewHolder(holder0, 0)
        val itemView0 = holder0.itemView
        assertThat(itemView0.findViewById<TextView>(R.id.eventOffset).text.toString())
            .isEqualTo("+140 ms")
        assertThat(itemView0.findViewById<TextView>(R.id.eventType).text.toString())
            .isEqualTo("event: message")
        val idView0 = itemView0.findViewById<TextView>(R.id.eventId)
        assertThat(idView0.visibility).isEqualTo(View.VISIBLE)
        assertThat(idView0.text.toString()).isEqualTo("id: 42")
        assertThat(itemView0.findViewById<TextView>(R.id.eventData).text.toString())
            .isEqualTo("payload-1")

        itemView0.performClick()
        assertThat(clicked).isEqualTo(withId)

        // Reuse the same holder across streams in both directions.
        val offset = itemView0.findViewById<TextView>(R.id.eventOffset)
        adapter.onBindViewHolder(holder0, 1)
        assertThat(offset.visibility).isEqualTo(View.GONE)
        assertThat(offset.text.toString()).isEmpty()
        assertThat(idView0.visibility).isEqualTo(View.GONE)
        itemView0.performClick()
        assertThat(clicked).isEqualTo(untimed)

        adapter.onBindViewHolder(holder0, 2)
        assertThat(offset.visibility).isEqualTo(View.VISIBLE)
        assertThat(offset.text.toString()).isEqualTo("+0 ms")
    }

    @Test
    fun `long events expand independently of copy and keep their state across holder reuse`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.setTheme(R.style.Chucker_Theme)
        val copied = mutableListOf<SseEvent>()
        val adapter = TransactionEventsAdapter { copied.add(it) }
        val holder = adapter.onCreateViewHolder(FrameLayout(context), 0)
        val row = holder.itemView
        val toggle = row.findViewById<TextView>(R.id.eventToggle)
        val data = row.findViewById<TextView>(R.id.eventData)
        val twelve = sampleEvent(0, "message", null, (1..12).joinToString("\n"))
        val long = twelve.copy(sequenceNumber = 1, data = twelve.data + "\nlast line")
        holder.bind(twelve)
        row.layoutEvent()
        assertThat(toggle.visibility).isEqualTo(View.GONE)
        holder.bind(twelve.copy(data = "\n".repeat(12) + "after blank lines"))
        row.layoutEvent()
        assertThat(toggle.visibility).isEqualTo(View.VISIBLE)
        holder.bind(long)
        row.layoutEvent()
        assertThat(toggle.visibility).isEqualTo(View.VISIBLE)
        assertThat(toggle.text.toString()).isEqualTo("Show more")
        row.performClick()
        assertThat(copied).containsExactly(long)

        toggle.performClick()
        row.layoutEvent()
        assertThat(data.lineCount).isEqualTo(13)
        assertThat(toggle.text.toString()).isEqualTo("Show less")
        assertThat(copied).hasSize(1)
        row.performClick()
        assertThat(copied).containsExactly(long, long)
        holder.bind(long.copy(transactionId = 2))
        row.layoutEvent()
        assertThat(data.maxLines).isEqualTo(12)
        adapter.pruneExpansionState(listOf(long, long.copy(sequenceNumber = 2)))
        holder.bind(long)
        row.layoutEvent()
        assertThat(data.lineCount).isEqualTo(13)
        toggle.performClick()
        row.layoutEvent()
        assertThat(data.maxLines).isEqualTo(12)
        assertThat(copied).hasSize(2)

        toggle.performClick()
        adapter.pruneExpansionState(listOf(long.copy(sequenceNumber = 2)))
        holder.bind(long)
        row.layoutEvent()
        assertThat(data.maxLines).isEqualTo(12)
    }

    @Test
    @Config(sdk = [33])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `a single wrapped line expands only when the rendered preview overflows`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.setTheme(R.style.Chucker_Theme)
        val adapter = TransactionEventsAdapter {}
        val holder = adapter.onCreateViewHolder(FrameLayout(context), 0)
        val toggle = holder.itemView.findViewById<TextView>(R.id.eventToggle)
        holder.bind(sampleEvent(0, "message", null, "word ".repeat(120)))
        holder.itemView.layoutEvent(width = 240)
        assertThat(toggle.visibility).isEqualTo(View.VISIBLE)
        holder.itemView.layoutEvent(width = 4000)
        assertThat(toggle.visibility).isEqualTo(View.GONE)
    }

    private fun View.layoutEvent(width: Int = 600) {
        measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        layout(0, 0, measuredWidth, measuredHeight)
        findViewById<TextView>(R.id.eventData).viewTreeObserver.dispatchOnPreDraw()
    }

    private fun sampleEvent(
        sequence: Int,
        type: String,
        id: String?,
        data: String,
        offsetMs: Long = sequence * 100L,
    ) = SseEvent(
        transactionId = 1L,
        sequenceNumber = sequence,
        eventType = type,
        eventId = id,
        data = data,
        retryMs = null,
        receivedAtMillis = 1000L + offsetMs,
        offsetMs = offsetMs,
    )
}
