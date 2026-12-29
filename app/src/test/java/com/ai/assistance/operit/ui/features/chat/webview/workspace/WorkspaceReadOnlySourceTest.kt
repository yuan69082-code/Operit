package com.ai.assistance.operit.ui.features.chat.webview.workspace

import org.junit.Assert.*
import org.junit.Test

class WorkspaceReadOnlySourceTest {
    @Test fun slidePreviewsAreReadOnlyAndTextRemainsEditable() {
        for (name in listOf("presentation.PPTX", "report.pdf", "file.docx", "file.xlsx", "note.txt", "todo.md")) {
            val file = OpenFileInfo(name, "", 0L)
            val expected = !name.endsWith(".txt") && !name.endsWith(".md")
            assertEquals(name, expected, workspaceShouldOpenAsDirectPreview(name))
            assertEquals(name, expected, file.isReadOnlyPreview)
        }
    }

    @Test fun slideTextIsNeverTreatedAsMarkup() {
        val html = presentationTextHtml("Title\n<em>文字 & 表格</em>")
        assertTrue("Title\n&lt;em&gt;文字 &amp; 表格&lt;/em&gt;" in html)
        assertFalse("<em>" in html)
    }
}
