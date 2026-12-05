package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class InternalStateDocumentCopyTest {
    @Test fun numericCopiesKeepThePreviousRoundTripAndSourceHashes() {
        val original = JSONObject().put("smallLong", 1L).put("largeLong", Long.MAX_VALUE)
            .put("values", JSONArray().put(1.0).put(-0.0).put(1.25).put(0.125f)
                .put(JSONObject().put("nested", 2.0)))
        val previousRoundTrip = JSONObject(original.toString())
        val copied = InternalStateDocument.copyObject(original)

        assertEquals(InnerStructure.serialized(previousRoundTrip), InnerStructure.serialized(copied))
        assertEquals(InnerStructure.hash(previousRoundTrip), InnerStructure.hash(copied))
        assertEquals(previousRoundTrip.get("smallLong").javaClass, copied.get("smallLong").javaClass)
        assertTrue(original.get("smallLong") is Long)
        assertTrue(original.getJSONArray("values").get(0) is Double)
    }

    @Test fun freshTreeOwnershipNormalizesNumbersWithoutDuplicatingContainers() {
        val history = object : InternalStateHistoryAccess {
            override fun definition(id: String, version: Int): JSONObject? = null
            override fun latestContact(chat: String?, at: Long): Long? = null
            override fun contacts(chat: String?, after: Long, until: Long): Sequence<Long> = emptySequence()
        }
        val nested = JSONObject().put("numeric", 1.0).put("smallLong", 2L)
        val rows = JSONArray().put(nested).put(-0.0)
        val fresh = JSONObject().put("rows", rows)
        val expected = JSONObject(fresh.toString())
        val owned = InternalStateDocument.takeOwnership(fresh, history)

        assertSame(rows, owned.getJSONArray("rows"))
        assertSame(nested, owned.getJSONArray("rows").getJSONObject(0))
        assertSame(history, owned.history)
        assertEquals(InnerStructure.hash(expected), InnerStructure.hash(owned))
        assertEquals(InnerStructure.serialized(expected), InnerStructure.serialized(owned))
    }

    @Test fun detachedContainersShareImmutableTextWithoutSerializingTheHistory() {
        val text = "retained history ".repeat(1024)
        val original = object : JSONObject() {
            override fun toString(): String = error("Whole-document serialization is not a copy")
        }.put("events", JSONArray().put(JSONObject().put("text", text).put("value", 1L)))
            .put("null", JSONObject.NULL)
        val copy = InternalStateDocument.copyObject(original)
        val copiedEvent = copy.getJSONArray("events").getJSONObject(0)
        assertSame(text, copiedEvent.getString("text"))
        copiedEvent.put("value", 2)
        copy.getJSONArray("events").put(JSONObject())
        assertEquals(1, original.getJSONArray("events").length())
        assertEquals(1L, original.getJSONArray("events").getJSONObject(0).getLong("value"))
        assertTrue(copy.isNull("null"))
    }

    @Test fun documentCopiesKeepHistoryAccessAndDetachNestedContainers() {
        val history = object : InternalStateHistoryAccess {
            override fun definition(id: String, version: Int): JSONObject? = null
            override fun latestContact(chat: String?, at: Long): Long? = null
            override fun contacts(chat: String?, after: Long, until: Long): Sequence<Long> = emptySequence()
        }
        val input = JSONObject().put("instances", JSONArray().put(JSONObject().put("value", 4)))
        val document = InternalStateDocument(input, history)
        input.getJSONArray("instances").getJSONObject(0).put("value", 8)
        assertEquals(4, document.getJSONArray("instances").getJSONObject(0).getInt("value"))
        val copied = InternalStateDocument.copy(document) as InternalStateDocument
        assertSame(history, copied.history)
        copied.getJSONArray("instances").getJSONObject(0).put("value", 9)
        assertEquals(4, document.getJSONArray("instances").getJSONObject(0).getInt("value"))
    }
}
