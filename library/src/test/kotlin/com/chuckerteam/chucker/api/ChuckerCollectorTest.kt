package com.chuckerteam.chucker.api

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import com.chuckerteam.chucker.internal.data.entity.createRequest
import com.chuckerteam.chucker.internal.data.repository.RepositoryProvider
import com.chuckerteam.chucker.internal.support.NotificationHelper
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
internal class ChuckerCollectorTest {
    @After
    fun tearDown() {
        NotificationHelper.clearBuffer()
        RepositoryProvider.close()
    }

    @Test
    fun `insert runs overdue maintenance and response refreshes the notification`() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val prefs = context.getSharedPreferences("chucker_preferences", Context.MODE_PRIVATE)
            prefs.edit { putLong("last_cleanup", 1L) }
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val collector = ChuckerCollector(context)
            val request = createRequest("queued").apply { requestDate = System.currentTimeMillis() }
            collector.onRequestSent(request)
            awaitNotification(manager, request.notificationText)
            withTimeout(10_000) {
                while (prefs.getLong("last_cleanup", 0L) <= 1L) delay(10)
            }
            assertThat(request.id).isGreaterThan(0L)

            request.responseCode = 200
            request.responseDate = System.currentTimeMillis()
            collector.onResponseReceived(request)
            awaitNotification(manager, request.notificationText)
            assertThat(
                RepositoryProvider
                    .transaction()
                    .getAllTransactions()
                    .single()
                    .responseCode,
            ).isEqualTo(200)
        }

    private suspend fun awaitNotification(
        manager: NotificationManager,
        expected: String,
    ) {
        withTimeout(10_000) {
            do {
                delay(10)
                shadowOf(Looper.getMainLooper()).idle()
                val notification = shadowOf(manager).allNotifications.singleOrNull()
            } while (notification?.extras?.getCharSequence(Notification.EXTRA_TEXT) != expected)
        }
    }
}
