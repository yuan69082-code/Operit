package com.ai.assistance.operit.core.companion

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CompanionStoreProjectionTest {
    @Test fun streamedMarkersKeepFullReadCoercionForLegacyValues() {
        val store = CompanionStore(RuntimeEnvironment.getApplication())
        val role = "projection-${UUID.randomUUID()}"
        val values = listOf<Any?>(null, JSONObject.NULL, 2, 2L, 2.5, "2", "2.5", "unknown",
            JSONArray().put(2), JSONObject().put("nested", 2), Long.MAX_VALUE)
        values.forEach { value ->
            store.updateSubject(role, "internal-state", "projection_test") { data ->
                data.put("foundation_state", JSONObject().also { if (value != null) it.put("schema", value) })
                data.remove("material_query_cursor")
                if (value != null) data.put("material_query_cursor", value)
            }
            val full = store.read("internal-state:$role")
            val projected = store.readPrivateCategories(role)
            assertEquals(full.optJSONObject("foundation_state")?.optInt("schema"), store.foundationSchema(role))
            assertEquals(full.has("material_query_cursor"), projected.has("material_query_cursor"))
            assertEquals(full.isNull("material_query_cursor"), projected.isNull("material_query_cursor"))
            assertEquals(full.optLong("material_query_cursor"), projected.optLong("material_query_cursor"))
        }
        for (foundation in listOf<Any?>(null, JSONObject.NULL, 2, "old", JSONArray())) {
            store.updateSubject(role, "internal-state", "projection_test") { data ->
                data.remove("foundation_state")
                if (foundation != null) data.put("foundation_state", foundation)
            }
            assertNull(store.foundationSchema(role))
        }
    }
}
