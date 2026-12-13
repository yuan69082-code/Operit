package com.ai.assistance.operit.data.sync

import com.ai.assistance.operit.data.model.AttachmentInfo

/** Direct provider links and the original file serve different consumers. Keep one tappable card. */
internal object SentMedia {
    private val pairedLink = Regex(
        """<link type="(?:audio|video|file)" id="[^"]+"(?: filename="[^"]*")?>[^<]*</link> (?=<attachment id="[^"]+" filename="[^"]+" type="(?:audio/[^"]+|video/[^"]+|application/pdf)" size="[0-9]+"></attachment>)"""
    )

    fun attach(link: String, item: AttachmentInfo): String {
        val name = item.fileName.replace('"', '＂').replace('<', '＜').replace('>', '＞')
        return """$link <attachment id="${item.filePath}" filename="$name" type="${item.mimeType}" size="${item.fileSize}"></attachment>"""
    }

    fun withoutLocalLinks(content: String): String = pairedLink.replace(content, "")
}
