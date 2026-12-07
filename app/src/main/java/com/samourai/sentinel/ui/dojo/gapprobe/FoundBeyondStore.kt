package com.samourai.sentinel.ui.dojo.gapprobe

import com.samourai.sentinel.data.db.PayloadRecord
import com.samourai.sentinel.data.db.SentinelCollectionStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.koin.java.KoinJavaComponent

/**
 * Stored found-beyond addresses, in their own app payload
 * (`found.beyond.payload`), encrypted like the others when a PIN is set
 * and erased with them.
 *
 * Nothing is written until the stored copy has been read: a payload that
 * cannot be read (locked, corrupt) makes [update] fail instead of
 * replacing it with a shorter list.
 */
class FoundBeyondStore(private val recordProvider: () -> PayloadRecord) {

    private val record by lazy { recordProvider() }
    private val state = MutableStateFlow<List<FoundBeyondAddress>>(emptyList())
    private var loaded = false

    val entries: StateFlow<List<FoundBeyondAddress>> get() = state.asStateFlow()

    @Synchronized
    fun load(): List<FoundBeyondAddress> {
        if (!loaded) {
            state.value = record.readOrThrow<ArrayList<FoundBeyondAddress>>()?.filterNotNull().orEmpty()
            loaded = true
        }
        return state.value
    }

    fun hasEntriesFor(collectionId: String): Boolean = load().any { it.collectionId == collectionId }

    @Synchronized
    fun update(transform: (List<FoundBeyondAddress>) -> List<FoundBeyondAddress>) {
        val current = load()
        val next = transform(current)
        if (next == current) return
        record.write(ArrayList(next))
        state.value = next
    }

    fun removeCollection(collectionId: String) = update { list -> list.filterNot { it.collectionId == collectionId } }

    companion object {
        val shared: FoundBeyondStore by lazy {
            FoundBeyondStore { KoinJavaComponent.get<SentinelCollectionStore>(SentinelCollectionStore::class.java).getFoundBeyond() }
        }
    }
}
