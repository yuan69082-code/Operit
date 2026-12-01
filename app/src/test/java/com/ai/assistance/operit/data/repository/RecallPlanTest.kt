package com.ai.assistance.operit.data.repository

import org.junit.Assert.*
import org.junit.Test

class RecallPlanTest {
    @Test fun broadQuestionsSelectDifferentTimesButSpecificQuestionsKeepRelevanceOrder() {
        val ranked = listOf(8L, 7L, 6L, 1L, 9L)
        assertEquals(listOf(8L, 1L, 9L), RecallPlan.choose(ranked, "我们这半年怎么变的", 3) { it })
        assertEquals(listOf(8L, 7L, 6L), RecallPlan.choose(ranked, "那次肠粉加了什么", 3) { it })
        assertEquals(listOf(9L, 8L, 7L), RecallPlan.choose(ranked, "这个项目进展如何", 3) { it })
        assertEquals(RecallPlan.Need.PERSON, RecallPlan.need("你还记得小林吗"))
        assertEquals(RecallPlan.Need.PROGRESS, RecallPlan.need("继续"))
        assertTrue(RecallPlan.choose(emptyList<Long>(), "我们这些年怎么样", 3) { it }.isEmpty())
    }
}
