@file:OptIn(ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.Dispatchers
import org.mobilenativefoundation.store6.core.internal.InMemorySourceOfTruth

class StoreConformanceOnSingleThreadTest : StoreConformanceTest() {
    override fun <K : StoreKey, V : Any> installSot(builder: StoreBuilder<K, V>) {
        builder.dispatcher(Dispatchers.Default.limitedParallelism(1))
    }
}

class SingleFlightConformanceOnSingleThreadTest : SingleFlightConformanceTest() {
    override fun <K : StoreKey, V : Any> installSot(builder: StoreBuilder<K, V>) {
        builder.dispatcher(Dispatchers.Default.limitedParallelism(1))
    }
}

class EmissionSequenceConformanceOnSingleThreadTest : EmissionSequenceConformanceTest() {
    override fun <K : StoreKey, V : Any> installSot(builder: StoreBuilder<K, V>) {
        builder.dispatcher(Dispatchers.Default.limitedParallelism(1))
        builder.persistence(trackedSot(InMemorySourceOfTruth()))
    }
}

class StoreConformanceOnUnconfinedTest : StoreConformanceTest() {
    override fun <K : StoreKey, V : Any> installSot(builder: StoreBuilder<K, V>) {
        builder.dispatcher(Dispatchers.Unconfined)
    }
}

class SingleFlightConformanceOnUnconfinedTest : SingleFlightConformanceTest() {
    override fun <K : StoreKey, V : Any> installSot(builder: StoreBuilder<K, V>) {
        builder.dispatcher(Dispatchers.Unconfined)
    }
}

class EmissionSequenceConformanceOnUnconfinedTest : EmissionSequenceConformanceTest() {
    override fun <K : StoreKey, V : Any> installSot(builder: StoreBuilder<K, V>) {
        builder.dispatcher(Dispatchers.Unconfined)
        builder.persistence(trackedSot(InMemorySourceOfTruth()))
    }
}
