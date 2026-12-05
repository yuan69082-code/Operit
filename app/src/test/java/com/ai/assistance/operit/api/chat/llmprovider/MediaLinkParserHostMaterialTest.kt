package com.ai.assistance.operit.api.chat.llmprovider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class MediaLinkParserHostMaterialTest {
    // Matches Android JSONObject text: quoted attributes and closing slashes are escaped.
    // Previously the historical opening link consumed everything through the live link.
    private val state = """{"important_changes":[{"detail":"<link type=\"image\" id=\"historical-image\">old<\/link>"},{"detail":"<link type=\"audio\" id=\"historical-audio\">old<\/link>"}],"frame_id":"state-frame:current","available_event_ids":["input:current"]}"""
    private val host = "<operit_request_context source=\"host\" scope=\"current_turn\">\n" +
        "<operit_state>\n$state\n</operit_state>\n</operit_request_context>"
    private val image = "<link type=\"image\" id=\"current-image\">new</link>"
    private val audio = "<link type=\"audio\" id=\"current-audio\">new</link>"
    private val file = "<link type=\"file\" id=\"current-file\" filename=\"report.pdf\">new</link>"

    @Test fun hostOnlyIsEvidenceAndNeverAnAttachmentRequest() {
        assertFalse(MediaLinkParser.hasImageLinks(host))
        assertFalse(MediaLinkParser.hasMediaLinks(host))
        assertEquals(emptyList<String>(), MediaLinkParser.extractImageLinkIds(host))
        assertEquals(emptyList<MediaLinkTag>(), MediaLinkParser.extractMediaLinkTags(host))
        assertEquals(host, MediaLinkParser.removeImageLinks(host))
        assertEquals(host, MediaLinkParser.removeMediaLinks(host))
    }

    @Test fun removeLinksPreservesEntireFrameAndCurrentUserText() {
        val request = "$host\nquestion $image $audio $file end"
        val removed = MediaLinkParser.removeMediaLinks(MediaLinkParser.removeImageLinks(request))
        assertEquals("$host\nquestion    end", removed)
        assertEquals(listOf("current-image"), MediaLinkParser.extractImageLinkIds(request))
        assertEquals(listOf(MediaLinkTag("audio", "current-audio"), MediaLinkTag("file", "current-file", "report.pdf")),
            MediaLinkParser.extractMediaLinkTags(request))
    }

    @Test fun replacementsSeeOnlyRealLinksBeforeAndAfterHost() {
        val request = "$image BEFORE $host AFTER $audio"
        assertEquals("[image:current-image] BEFORE $host AFTER [audio:current-audio]",
            MediaLinkParser.transformLinkTags(request) { type, id, _ -> "[$type:$id]" })
        assertEquals("current-image BEFORE $host AFTER $audio",
            MediaLinkParser.replaceImageLinks(request) { it })
        assertEquals("$image BEFORE $host AFTER audio:current-audio",
            MediaLinkParser.replaceMediaLinks(request) { type, id -> "$type:$id" })
    }

    @Test fun standaloneStateAndMultipleHostBlocksRemainIntact() {
        val standalone = "<operit_state>\n$state\n</operit_state>"
        assertEquals("$standalone $host  $host",
            MediaLinkParser.removeImageLinks("$standalone $host $image $host"))
        assertEquals(listOf("current-image"),
            MediaLinkParser.extractImageLinkIds("$standalone $host $image $host"))
    }
}
