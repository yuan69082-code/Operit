package com.ai.assistance.operit.api.chat.llmprovider

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ai.assistance.operit.data.model.AttachmentInfo
import com.ai.assistance.operit.data.sync.SentMedia
import com.ai.assistance.operit.util.LocaleUtils
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MediaLinkBuilderFormatAndroidTest {

    private val target = InstrumentationRegistry.getInstrumentation().targetContext
    private val context = target.createConfigurationContext(LocaleUtils.createLocaleOverrideConfiguration(Locale.CHINESE))
    private val english = target.createConfigurationContext(LocaleUtils.createLocaleOverrideConfiguration(Locale.ENGLISH))

    @Test fun imageLink_containsLocalizedLabel() {
        assertTrue(MediaLinkBuilder.image(context, "id1").contains(">图片</link>"))
        val link = MediaLinkBuilder.image(english, "id1")
        assertEquals("""<link type="image" id="id1">Image</link>""", link)
        assertEquals(listOf("id1"), MediaLinkParser.extractImageLinkIds(link))
    }

    @Test fun audioLink_containsLocalizedLabel() {
        assertTrue(MediaLinkBuilder.audio(context, "id1").contains(">音频</link>"))
        val link = MediaLinkBuilder.audio(english, "id1")
        assertEquals("""<link type="audio" id="id1">Audio</link>""", link)
        assertEquals(listOf(MediaLinkTag("audio", "id1")), MediaLinkParser.extractMediaLinkTags(link))
    }

    @Test fun videoLink_containsLocalizedLabel() {
        assertTrue(MediaLinkBuilder.video(context, "id1").contains(">视频</link>"))
        val link = MediaLinkBuilder.video(english, "id1")
        assertEquals("""<link type="video" id="id1">Video</link>""", link)
        assertEquals(listOf(MediaLinkTag("video", "id1")), MediaLinkParser.extractMediaLinkTags(link))
    }

    @Test fun pdfWithSpacesAndAmpersand_roundTripsAndKeepsOnlyTheAttachmentForSync() {
        val name = "visit notes & plan.pdf"
        val item = AttachmentInfo("document-1", name, "application/pdf", 128L)
        for (localized in listOf(context, english)) {
            val link = MediaLinkBuilder.file(localized, "pdf-1", name)
            assertEquals("""<link type="file" id="pdf-1" filename="visit notes &amp; plan.pdf">PDF</link>""", link)
            assertEquals(listOf(MediaLinkTag("file", "pdf-1", name)), MediaLinkParser.extractMediaLinkTags(link))
            assertEquals(
                """<attachment id="document-1" filename="$name" type="application/pdf" size="128"></attachment>""",
                SentMedia.withoutLocalLinks(SentMedia.attach(link, item))
            )
        }
    }
}
