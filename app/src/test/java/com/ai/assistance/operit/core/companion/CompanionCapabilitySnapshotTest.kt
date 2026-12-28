package com.ai.assistance.operit.core.companion

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CompanionCapabilitySnapshotTest {
    private fun snapshot(visibility: JSONObject, rolePackage: String = "calendar") = JSONObject()
        .put("camera_permission", false)
        .put("model_and_tools", JSONObject().put("tool_visibility", visibility)
            .put("allowed_packages", JSONArray().put(rolePackage)))

    @Test fun visibilityOrderDoesNotChangeCapabilitiesOrRewriteAnOldSnapshot() {
        val old = snapshot(JSONObject().put("use_package", true).put("sleep", false))
        val now = snapshot(JSONObject().put("sleep", false).put("use_package", true))
        val before = old.toString() to now.toString()
        assertFalse(CompanionContext.capabilitySnapshotChanged(old, now))
        assertEquals(before, old.toString() to now.toString())
        assertFalse(CompanionContext.capabilitySnapshotChanged(null, now))
        assertFalse(CompanionContext.capabilitySnapshotChanged(old, null))
    }

    @Test fun visibilityRevocationAndOtherAuthorityChangesRemainObservable() {
        val visibility = JSONObject().put("use_package", true).put("sleep", false)
        val old = snapshot(visibility)
        assertTrue(CompanionContext.capabilitySnapshotChanged(old,
            snapshot(JSONObject().put("sleep", false).put("use_package", false))))
        assertTrue(CompanionContext.capabilitySnapshotChanged(old, snapshot(JSONObject().put("use_package", true))))
        assertTrue(CompanionContext.capabilitySnapshotChanged(old, snapshot(visibility, "gallery")))
        assertTrue(CompanionContext.capabilitySnapshotChanged(old, snapshot(visibility).put("camera_permission", true)))
    }
}
