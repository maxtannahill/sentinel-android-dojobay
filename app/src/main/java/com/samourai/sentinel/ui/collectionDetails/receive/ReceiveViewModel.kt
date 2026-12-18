package com.samourai.sentinel.ui.collectionDetails.receive

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.dao.TxDao
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.service.InboundCollectionRefreshCoordinator
import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState
import com.samourai.sentinel.ui.collectionDetails.send.OwnAddressReservations
import com.samourai.sentinel.ui.collectionDetails.send.RecentlyPaidOwnAddresses
import com.samourai.sentinel.ui.collectionDetails.send.addressOfScript
import com.samourai.sentinel.ui.collectionDetails.send.currentFreshnessState
import com.samourai.sentinel.ui.collectionDetails.send.worseFreshness
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber

internal data class ReceiveOfferSelection(
    val collectionId: String,
    val pubKey: String,
)

internal data class ReceiveOfferUpdate(
    val selection: ReceiveOfferSelection,
    val generation: Int,
    val resolution: ReceiveOfferResolution,
    val paymentChecking: Boolean = false,
)

/**
 * Resolves the next-fresh address without changing a stored counter.
 * Hidden fragments retain their request and parked reservation, but only
 * the visible fragment runs a walk.
 */
class ReceiveViewModel : ViewModel() {

    var pubKeyCollection: PubKeyCollection? = null

    fun setCollection(collection: PubKeyCollection) {
        pubKeyCollection = collection
    }

    private val txDao: TxDao by inject(TxDao::class.java)
    private val labelRepository: LabelRepository by inject(LabelRepository::class.java)
    private val collectionRepository: CollectionRepository by inject(CollectionRepository::class.java)
    private val inbound: InboundCollectionRefreshCoordinator by inject(
        InboundCollectionRefreshCoordinator::class.java,
    )

    private data class Request(
        val collection: PubKeyCollection,
        val pub: PubKeyModel,
    ) {
        val selection = ReceiveOfferSelection(collection.id, pub.pubKey)
    }

    private var request: Request? = null
    private var offerJob: Job? = null
    private var requestGeneration = 0
    private var visible = false
    /** Last coordinator sequence this screen reacted to. Phase is not enough. */
    private var lastInboundSequence: Long? = null

    @Volatile
    private var currentOfferAddress: String? = null
    private val offerReservation = OwnAddressReservations.register {
        currentOfferAddress
    }

    private val _offer = MutableLiveData<ReceiveOfferUpdate?>()
    internal val offer: LiveData<ReceiveOfferUpdate?> = _offer

    init {
        viewModelScope.launch {
            inbound.states.collect { states ->
                val current = request ?: return@collect
                val state = states[current.collection.id]
                val sequence = state?.sequence
                if (sequence == lastInboundSequence) return@collect
                lastInboundSequence = sequence
                if (!visible || state == null) return@collect
                val phase = state.phase
                requestOffer(
                    target = current,
                    paymentChecking = phase == InboundCollectionRefreshCoordinator.Phase.QUEUED ||
                        phase == InboundCollectionRefreshCoordinator.Phase.SYNCING,
                )
            }
        }
    }

    internal fun requestOffer(collection: PubKeyCollection, pub: PubKeyModel) {
        pubKeyCollection = collection
        val next = Request(collection, pub)
        request = next
        lastInboundSequence = inbound.states.value[collection.id]?.sequence
        offerJob?.cancel()
        currentOfferAddress = null
        _offer.value = ReceiveOfferUpdate(
            next.selection,
            ++requestGeneration,
            ReceiveOfferResolution.Waiting(FreshnessState.SYNCING),
        )
        if (visible) requestOffer(next)
    }

    internal fun setVisible(isVisible: Boolean) {
        if (visible == isVisible) return
        visible = isVisible
        if (!visible) {
            offerJob?.cancel()
            requestGeneration++
            return
        }
        request?.let { requestOffer(it) }
    }

    private fun requestOffer(
        target: Request,
        attempt: Int = 0,
        paymentChecking: Boolean = false,
    ) {
        offerJob?.cancel()
        val generation = ++requestGeneration
        currentOfferAddress = null
        _offer.value = ReceiveOfferUpdate(
            target.selection,
            generation,
            ReceiveOfferResolution.Waiting(FreshnessState.SYNCING),
            paymentChecking,
        )
        offerJob = viewModelScope.launch(Dispatchers.Default) {
            val resolution = try {
                loadOffer(target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w("Receive offer failed: %s", e.javaClass.simpleName)
                ReceiveOfferResolution.Unverified
            }
            withContext(Dispatchers.Main) {
                if (!visible || generation != requestGeneration ||
                    request?.selection != target.selection
                ) {
                    return@withContext
                }
                val ready = resolution as? ReceiveOfferResolution.Ready
                val taken = ready != null && ready.offer.address in
                    OwnAddressReservations.heldByOthers(offerReservation)
                if (taken && attempt < 3) {
                    requestOffer(target, attempt + 1, paymentChecking)
                    return@withContext
                }
                currentOfferAddress = ready?.offer?.address
                _offer.value = ReceiveOfferUpdate(
                    target.selection,
                    generation,
                    if (taken) ReceiveOfferResolution.Unverified else resolution,
                    paymentChecking,
                )
            }
        }
    }

    private suspend fun loadOffer(target: Request): ReceiveOfferResolution {
        val holders = collectionRepository.collectionsSnapshot()
            .flatMap { collection ->
                collection.pubs
                    .filter { it.pubKey == target.pub.pubKey }
                    .map { collection.id to it }
            }
        val historyKeys = (holders.map { it.first to it.second.pubKey } +
            (target.collection.id to target.pub.pubKey)).distinct()
        val allPubKeys = (historyKeys.map { it.second } + target.pub.pubKey).distinct()
        val stateBeforeHistory = currentFreshnessState(allPubKeys)
        if (stateBeforeHistory != FreshnessState.CONFIRMED) {
            return ReceiveOfferResolution.Waiting(stateBeforeHistory)
        }

        val historyAddresses = HashSet<String>()
        for ((collectionId, pubKey) in historyKeys) {
            txDao.getAllForPub(collectionId, pubKey)
                .flatMap { tx -> tx.out }
                .mapNotNullTo(historyAddresses) { it.addr }
        }
        val labelled = labelRepository.labelledAddrRefs()
        val reserved = OwnAddressReservations.heldByOthers(offerReservation)
        val params = SentinelState.getNetworkParam()
            ?: return ReceiveOfferResolution.Unverified
        val network = RecentlyPaidOwnAddresses.networkName(SentinelState.isTestNet())
        RecentlyPaidOwnAddresses.pruneSeen(network) { script ->
            addressOfScript(script, params)?.let { it in historyAddresses } == true
        }
        val recentlyPaid = { address: String ->
            RecentlyPaidOwnAddresses.containsAddress(network, address, params)
        }
        val beforeWalk = worseFreshness(
            stateBeforeHistory,
            currentFreshnessState(allPubKeys),
        )
        if (beforeWalk != FreshnessState.CONFIRMED) {
            return ReceiveOfferResolution.Waiting(beforeWalk)
        }

        val addressType = target.pub.type
            ?: return ReceiveOfferResolution.Unverified
        if (addressType == AddressTypes.ADDRESS) {
            val address = target.pub.pubKey
            val used = address in historyAddresses || address in labelled ||
                address in reserved || recentlyPaid(address)
            if (used) return ReceiveOfferResolution.NoneFresh
            if (currentFreshnessState(allPubKeys) != FreshnessState.CONFIRMED) {
                return ReceiveOfferResolution.Waiting(currentFreshnessState(allPubKeys))
            }
            return ReceiveOfferResolution.Ready(
                VerifiedReceiveOffer(
                    target.collection.id,
                    target.pub.pubKey,
                    address,
                    target.pub.account_index,
                ),
            )
        }

        return resolveVerifiedReceiveOffer(
            collectionId = target.collection.id,
            pubKey = target.pub.pubKey,
            type = addressType,
            startIndex = maxOf(
                target.pub.account_index,
                holders.maxOfOrNull { it.second.account_index } ?: 0,
            ),
            historyAddresses = historyAddresses,
            labelledAddresses = labelled,
            reservedAddresses = reserved,
            isRecentlyPaid = recentlyPaid,
            freshnessBefore = beforeWalk,
            freshnessAfter = { currentFreshnessState(allPubKeys) },
        )
    }

    override fun onCleared() {
        OwnAddressReservations.unregister(offerReservation)
        super.onCleared()
    }
}
