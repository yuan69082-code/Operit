package com.ai.assistance.operit.data.sync

import android.content.Context
import com.ai.assistance.operit.data.ledger.LedgerStore
import org.json.JSONObject

internal class WalletReplica(private val store: LedgerStore) : CompanionSource {
    constructor(context: Context) : this(LedgerStore.get(context))
    override val domain = "wallet"
    override fun generation() = store.replicaChanges.get()
    override fun keys() = listOf("wallet")
    override fun read(key: String): JSONObject? {
        require(key == "wallet")
        return store.replicaRead()?.let { JSONObject(it) }
    }
    override suspend fun apply(key: String, expected: String?, row: JSONObject?) {
        require(key == "wallet")
        store.replicaApply(expected, requireNotNull(row).toString())
    }
}
