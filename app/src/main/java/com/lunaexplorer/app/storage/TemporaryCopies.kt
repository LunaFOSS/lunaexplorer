package com.lunaexplorer.app.storage

import com.lunaexplorer.app.model.TemporaryCopyMode
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val QUEUED_COPY =
    "Luna needs a local working copy until the save finishes, including while conflicts are pending."

internal interface UploadCopies {
    val uploadCopyPurpose: String
}

// A queued operation can process many siblings in parallel. Its answers expire with the job.
internal class TemporaryCopyBatch : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TemporaryCopyBatch>
    val answers = mutableMapOf<String, Boolean>()
}

internal class TemporaryCopies(
    private val availabilityChanged: () -> Unit = {},
    private val load: suspend () -> TemporaryCopyMode,
) {
    class Question(val purpose: String) {
        internal val answer = CompletableDeferred<Boolean>()
    }

    private val pending = MutableStateFlow<Question?>(null)
    val prompt = pending.asStateFlow()
    private val prompts = Mutex()
    private val hosts = mutableSetOf<Any>()
    @Volatile private var mode: TemporaryCopyMode? = null
    private var advertised: Boolean? = null
    @Volatile var policyRevision = 0L
        private set

    fun update(value: TemporaryCopyMode) = change {
        if (mode != value) policyRevision++
        mode = value
        if (value != TemporaryCopyMode.ASK) pending.value?.answer?.complete(false)
    }

    fun attach(owner: Any) = change { hosts.add(owner) }
    fun detach(owner: Any) = change {
        hosts.remove(owner)
        if (hosts.isEmpty()) pending.value?.answer?.complete(false)
    }

    private fun available() = mode == TemporaryCopyMode.ALLOW || mode == TemporaryCopyMode.ASK && hosts.isNotEmpty()

    private inline fun change(action: () -> Unit) {
        val notify = synchronized(this) {
            action()
            val last = advertised
            if (last != null) advertised = available()
            last != advertised
        }
        if (notify) availabilityChanged()
    }

    suspend fun canRequestDocumentCopy(): Boolean {
        current()
        return synchronized(this) { available().also { advertised = it } }
    }

    @Synchronized fun respond(question: Question, allow: Boolean) {
        if (pending.value === question) question.answer.complete(allow)
    }

    private suspend fun current(): TemporaryCopyMode {
        mode?.let { return it }
        val saved = load()
        return synchronized(this) { mode ?: saved.also { mode = it } }
    }

    private fun blocked(message: String): Nothing = throw StorageException(StorageError.UNSUPPORTED, message)

    suspend fun allowsOptionalCopy(): Boolean = current() == TemporaryCopyMode.ALLOW

    suspend fun requireCopy(purpose: String) {
        val context = currentCoroutineContext()
        context.ensureActive()
        if (current() == TemporaryCopyMode.ALLOW) return
        prompts.withLock {
            when (current()) {
                TemporaryCopyMode.ALLOW -> return
                TemporaryCopyMode.BLOCK -> blocked("Temporary local copies are blocked in Advanced settings")
                TemporaryCopyMode.ASK -> Unit
            }
            val answers = context[TemporaryCopyBatch]?.answers
            val allowed = answers?.get(purpose) ?: run {
                val question = Question(purpose)
                synchronized(this) {
                    if (hosts.isEmpty() || mode != TemporaryCopyMode.ASK) {
                        blocked("Temporary copy needs approval. Try again with Luna open.")
                    }
                    pending.value = question
                }
                try {
                    question.answer.await().also { answers?.put(purpose, it) }
                } finally {
                    pending.compareAndSet(question, null)
                }
            }
            context.ensureActive()
            if (!allowed || mode == TemporaryCopyMode.BLOCK) blocked("Temporary local copy declined")
        }
    }
}
