package com.chuckerteam.chucker.internal.ui.transaction

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.distinctUntilChanged
import androidx.lifecycle.map
import com.chuckerteam.chucker.internal.data.entity.HttpTransaction
import com.chuckerteam.chucker.internal.data.entity.SseEvent
import com.chuckerteam.chucker.internal.data.repository.RepositoryProvider
import com.chuckerteam.chucker.internal.support.combineLatest

internal class TransactionViewModel(
    transactionId: Long,
) : ViewModel() {
    private val mutableEncodeUrl = MutableLiveData<Boolean>(false)

    val encodeUrl: LiveData<Boolean> = mutableEncodeUrl

    val transactionTitle: LiveData<String> =
        RepositoryProvider
            .transaction()
            .getTransaction(transactionId)
            .combineLatest(encodeUrl) { transaction, encodeUrl ->
                if (transaction != null) {
                    "${transaction.method} ${transaction.getFormattedPath(encode = encodeUrl)}"
                } else {
                    ""
                }
            }

    val doesUrlRequireEncoding: LiveData<Boolean> =
        RepositoryProvider
            .transaction()
            .getTransaction(transactionId)
            .map { transaction ->
                if (transaction == null) {
                    false
                } else {
                    transaction.getFormattedPath(encode = true) != transaction.getFormattedPath(encode = false)
                }
            }

    val doesRequestBodyRequireEncoding: LiveData<Boolean> =
        RepositoryProvider
            .transaction()
            .getTransaction(transactionId)
            .map { transaction ->
                transaction?.requestContentType?.contains("x-www-form-urlencoded", ignoreCase = true) ?: false
            }

    val transaction: LiveData<HttpTransaction?> = RepositoryProvider.transaction().getTransaction(transactionId)

    // Sharing as text puts the whole payload in the share Intent, which crashes with
    // TransactionTooLargeException once it gets close to the 1MB Binder limit (#1160).
    val isShareAsTextAvailable: LiveData<Boolean> =
        transaction.map { transaction ->
            transaction == null ||
                transaction.requestTextLength() + transaction.responseTextLength() <= MAX_SHARE_AS_TEXT_LENGTH
        }

    val isShareAsCurlAvailable: LiveData<Boolean> =
        transaction.map { transaction ->
            transaction == null || transaction.requestTextLength() <= MAX_SHARE_AS_TEXT_LENGTH
        }

    val isSseTransaction: LiveData<Boolean> =
        transaction
            .map { it?.isSse == true }
            .distinctUntilChanged()

    val sseEvents: LiveData<List<SseEvent>> =
        RepositoryProvider.transaction().getSseEvents(transactionId)

    val formatRequestBody: LiveData<Boolean> =
        doesRequestBodyRequireEncoding
            .combineLatest(encodeUrl) { requiresEncoding, encodeUrl ->
                !(requiresEncoding && encodeUrl)
            }

    fun switchUrlEncoding() = encodeUrl(!encodeUrl.value!!)

    fun encodeUrl(encode: Boolean) {
        mutableEncodeUrl.value = encode
    }

    private fun HttpTransaction.requestTextLength(): Int = (requestHeaders?.length ?: 0) + (requestBody?.length ?: 0)

    private fun HttpTransaction.responseTextLength(): Int = (responseHeaders?.length ?: 0) + (responseBody?.length ?: 0)

    companion object {
        // Checked against the stored text. Pretty printing can make the shared text a few times
        // longer, so shareAsUtf8Text also checks the final length and falls back to a file.
        internal const val MAX_SHARE_AS_TEXT_LENGTH = 50_000
    }
}

internal class TransactionViewModelFactory(
    private val transactionId: Long = 0L,
) : ViewModelProvider.NewInstanceFactory() {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass == TransactionViewModel::class.java) { "Cannot create $modelClass" }
        @Suppress("UNCHECKED_CAST")
        return TransactionViewModel(transactionId) as T
    }
}
