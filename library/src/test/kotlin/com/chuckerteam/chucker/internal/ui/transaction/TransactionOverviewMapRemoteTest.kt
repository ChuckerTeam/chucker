package com.chuckerteam.chucker.internal.ui.transaction

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.MenuItem
import android.view.View
import android.widget.TextView
import androidx.appcompat.view.menu.MenuItemImpl
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager.widget.ViewPager
import com.chuckerteam.chucker.R
import com.chuckerteam.chucker.internal.data.entity.HttpTransaction
import com.chuckerteam.chucker.internal.data.entity.createRequest
import com.chuckerteam.chucker.internal.data.repository.HttpTransactionRepository
import com.chuckerteam.chucker.internal.data.repository.RepositoryProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
internal class TransactionOverviewMapRemoteTest {
    private val repository = mockk<HttpTransactionRepository>()

    @Before
    fun setUp() {
        mockkObject(RepositoryProvider)
        every { RepositoryProvider.initialize(any()) } just runs
        every { RepositoryProvider.transaction() } returns repository
    }

    @After
    fun tearDown() = unmockkAll()

    private fun launchWith(transaction: HttpTransaction): TransactionActivity {
        every { repository.getTransaction(any()) } returns MutableLiveData(transaction)
        val application = ApplicationProvider.getApplicationContext<Application>()
        val activity =
            Robolectric
                .buildActivity(TransactionActivity::class.java, Intent(application, TransactionActivity::class.java))
                .setup()
                .get()
        shadowOf(Looper.getMainLooper()).idle()
        return activity
    }

    private fun TransactionActivity.mappedRow() = findViewById<TextView>(R.id.mappedUrl)

    private fun TransactionActivity.mapRemoteItem(): MenuItem? {
        val toolbar = findViewById<Toolbar>(R.id.toolbar)
        return toolbar.menu.findItem(R.id.map_remote)
    }

    private fun TransactionActivity.chooseMapRemote() {
        findViewById<Toolbar>(R.id.toolbar).menu.performIdentifierAction(R.id.map_remote, 0)
    }

    private fun TransactionActivity.selectTab(position: Int) {
        findViewById<ViewPager>(R.id.viewPager).currentItem = position
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `rules are set up from the overflow menu of the overview tab only`() {
        val activity = launchWith(createRequest())

        val item = activity.mapRemoteItem()!!
        assertThat(item.isVisible).isTrue()
        assertThat((item as MenuItemImpl).requiresOverflow()).isTrue()

        activity.selectTab(1)
        assertThat(activity.mapRemoteItem()!!.isVisible).isFalse()
    }

    @Test
    fun `rule is set up with the encoded url of the call`() {
        val transaction =
            createRequest().apply { populateUrl("https://example.com/users/a%2Fb?page=1".toHttpUrl()) }
        val activity = launchWith(transaction)

        activity.chooseMapRemote()

        val intent = shadowOf(activity).nextStartedActivity
        assertThat(intent.getStringExtra("request_url")).isEqualTo("https://example.com/users/a%2Fb?page=1")
        assertThat(intent.getBooleanExtra("network_interceptor", true)).isFalse()
    }

    @Test
    fun `rule screen is told when the call was recorded by a network interceptor`() {
        val activity = launchWith(createRequest().apply { hostIp = "192.168.1.1" })

        activity.chooseMapRemote()

        val intent = shadowOf(activity).nextStartedActivity
        assertThat(intent.getBooleanExtra("network_interceptor", false)).isTrue()
    }

    @Test
    fun `row is hidden when no rule matched`() {
        val activity = launchWith(createRequest())

        assertThat(activity.mappedRow().visibility).isEqualTo(View.GONE)
    }

    @Test
    fun `row shows where the call was mapped to`() {
        val activity = launchWith(createRequest().apply { mappedUrl = "https://mock.example.com/" })

        assertThat(activity.mappedRow().visibility).isEqualTo(View.VISIBLE)
        assertThat(activity.mappedRow().text.toString()).isEqualTo("https://mock.example.com/")
    }

    @Test
    fun `row is highlighted so that a mapped call stands out`() {
        val activity = launchWith(createRequest().apply { mappedUrl = "https://mock.example.com/" })

        val highlight = ContextCompat.getColor(activity, R.color.chucker_color_error)
        assertThat(activity.findViewById<TextView>(R.id.mappedUrlLabel).currentTextColor).isEqualTo(highlight)
        assertThat(activity.mappedRow().currentTextColor).isEqualTo(highlight)
    }
}
