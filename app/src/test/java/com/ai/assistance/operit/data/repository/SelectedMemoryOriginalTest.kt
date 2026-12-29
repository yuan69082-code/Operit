package com.ai.assistance.operit.data.repository

import com.ai.assistance.operit.data.model.ChatMessage
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SelectedMemoryOriginalTest {
    private val target = MemoryTaskBinding("B", "memory_Q", 3, "g", "group")
    private val original = ChatMessage(timestamp = 1L, sender = "user", content = "周五到蓝伞店")
    private val edited = original.copy(content = "周六去海边")
    private val chosen = SelectedMemoryOriginal.capture(42, target.chat, original)

    @Test fun sameIdAndVariantCannotAuthorizeLaterText() {
        val queued = chosen.encode(target)
        assertEquals(target, MemoryTaskBinding.decode(queued))
        assertFalse(queued.contains(original.content))
        val reopened = requireNotNull(SelectedMemoryOriginal.decode(queued))
        assertEquals(chosen, reopened)
        assertEquals("g:1:0:b58e883d72fa0184c0f3c029b731484de480cf5fa5132b1ff31327426590d360", reopened.sourceKey)
        assertTrue(reopened.matches(42, "g", original))
        assertFalse(reopened.matches(42, "g", edited))
        val newChoice = SelectedMemoryOriginal.capture(42, "g", edited)
        assertNotEquals(reopened.sourceKey, newChoice.sourceKey)
        val window = MemoryHistory.SourceWindow.capture("g", listOf(edited))
        assertThrows(IllegalArgumentException::class.java) { window.select(listOf(reopened.sourceKey)) }
        assertEquals(edited.content, window.select(listOf(newChoice.sourceKey)).messages.single().text)
    }

    @Test fun originalIdentityIncludesChatRowSenderTimeAndVariant() {
        assertFalse(chosen.matches(43, "g", original))
        assertFalse(chosen.matches(42, "G", original))
        assertFalse(chosen.matches(42, "g", original.copy(sender = "ai")))
        assertFalse(chosen.matches(42, "g", original.copy(timestamp = 2L)))
        assertFalse(chosen.matches(42, "g", original.copy(selectedVariantIndex = 1)))
        val variant = original.copy(selectedVariantIndex = 2, content = " 🌂 原话  ", timestamp = 4294967297L)
        val pin = SelectedMemoryOriginal.capture(4294967298L, "g", variant)
        assertEquals(pin, SelectedMemoryOriginal.decode(pin.encode(target)))
        assertFalse(pin.matches(pin.messageId, "g", variant.copy(content = variant.content.trim())))
        assertThrows(IllegalArgumentException::class.java) { pin.encode(target.copy(chat = "other")) }
        assertThrows(IllegalArgumentException::class.java) { pin.encode(target.copy(group = null)) }
    }

    @Test fun missingOrMalformedSelectionIsNotEvidence() {
        assertNull(SelectedMemoryOriginal.decode(null))
        assertNull(SelectedMemoryOriginal.decode("{"))
        assertNull(SelectedMemoryOriginal.decode(target.encode()))
        for ((name, value) in listOf("id" to 0, "id" to 42.1, "at" to "1", "variant" to -1,
            "variant" to 4294967296L, "key" to JSONObject.NULL)) {
            val envelope = JSONObject(chosen.encode(target))
            envelope.getJSONObject("selection").put(name, value)
            assertNull(SelectedMemoryOriginal.decode(envelope.toString()))
        }
    }
}
