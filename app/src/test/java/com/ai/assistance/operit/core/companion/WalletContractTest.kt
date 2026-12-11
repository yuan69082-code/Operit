package com.ai.assistance.operit.core.companion

import android.app.Application
import com.ai.assistance.operit.data.ledger.LedgerMutation
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class WalletContractTest {
    @Test fun moneyMustBeIntegerCentsAndCannotBeRoundedOrCoercedFromText() {
        fun request(amount: Any) = JSONObject().put("operation_id", "account-op").put("expected_revision", 0)
            .put("record", JSONObject().put("id", "bank").put("name", "银行卡").put("openingCents", amount))
        for (invalid in listOf<Any>(12.34, "1234")) {
            try { WalletContract.mutation("save_account", null, request(invalid)); fail("Must preserve exact integer cents") }
            catch (_: IllegalArgumentException) { }
        }
        val valid = WalletContract.mutation("save_account", null, request(1_234)) as LedgerMutation.SaveAccount
        assertEquals(1_234L, valid.record.openingCents)
    }

    @Test fun editingRequiresACompleteRecordInsteadOfSilentlyClearingOmittedFields() {
        val details = JSONObject().put("operation_id", "debt-op").put("expected_revision", 1)
            .put("record", JSONObject().put("id", "loan").put("name", "借款").put("openingCents", 1_000).put("dueAt", JSONObject.NULL))
        try { WalletContract.mutation("save_debt", null, details); fail("Missing note must not erase existing note") }
        catch (_: IllegalArgumentException) { }
        details.getJSONObject("record").put("note", "原备注")
        assertEquals("原备注", (WalletContract.mutation("save_debt", null, details) as LedgerMutation.SaveDebt).record.note)
    }

    @Test fun unknownFieldsCannotPretendToGrantAccessOrConfirmRealPayments() {
        val details = JSONObject().put("operation_id", "op").put("expected_revision", 1).put("assistantId", "other")
        try { WalletContract.mutation("delete_entry", "entry", details); fail("Grant is a user setting") }
        catch (_: IllegalArgumentException) { }
    }
}
