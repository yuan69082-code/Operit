package com.ai.assistance.operit.ui.features.settings.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StudyNavigationTest {
    @Test
    fun roomShortcutsOpenTheMatchingSection() {
        assertEquals("书房", initialRoomTab("日记"))
        assertEquals("日记", initialStudySection("日记"))
        assertEquals("资料", initialStudySection("资料库"))
        assertEquals("书架", initialStudySection("阅读角"))
        assertTrue(returnToRoom("房间", "书房"))
        assertTrue(returnToRoom("房间", "布置"))
        assertFalse(returnToRoom("布置", "布置"))
        assertFalse(returnToRoom(initialRoomTab("资料库"), "书房"))
    }

    @Test
    fun aChapterReturnsToTheSectionThatOpenedIt() {
        assertEquals("notes", studyBookBackTarget("chapter", "notes"))
        assertEquals("contents", studyBookBackTarget("chapter", "contents"))
        assertEquals("contents", studyBookBackTarget("notes", "notes"))
        assertNull(studyBookBackTarget("contents", "notes"))
    }
}
