package com.ai.assistance.operit.ui.main.layout

import com.ai.assistance.operit.ui.common.NavItem
import com.ai.assistance.operit.ui.features.memory.screens.MemoryPage
import com.ai.assistance.operit.ui.features.memory.screens.memoryPage
import com.ai.assistance.operit.ui.features.settings.screens.initialRoomTab
import com.ai.assistance.operit.ui.features.settings.screens.returnToRoom
import com.ai.assistance.operit.ui.features.settings.screens.roomTabs
import com.ai.assistance.operit.ui.features.toolbox.screens.visibleInToolbox
import com.ai.assistance.operit.ui.main.navigation.NavigationEntryKind
import com.ai.assistance.operit.ui.main.navigation.NavigationEntrySpec
import com.ai.assistance.operit.ui.main.navigation.NavigationSurface
import com.ai.assistance.operit.ui.main.screens.Screen
import com.ai.assistance.operit.ui.main.screens.ScreenRouteRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuPlacementTest {
    @Test fun phoneDestinationsStayUniqueEvenWhenTheHostIncludesShortcuts() {
        val items = listOf(NavItem.AiChat, NavItem.MemoryBase, NavItem.Settings, NavItem.Toolbox,
            NavItem.Terminal, NavItem.ChatHistorySettings, NavItem.TokenConfig, NavItem.ToolPermissions)
        val tools = vioTools(items)
        val mine = vioMine(items)
        assertEquals(listOf(NavItem.Toolbox, NavItem.ToolPermissions), tools)
        assertEquals(listOf(NavItem.Settings, NavItem.ChatHistorySettings, NavItem.TokenConfig), mine)
        assertEquals(tools, vioTools(listOf(NavItem.Toolbox)))
        assertEquals(mine, vioMine(listOf(NavItem.Settings)))
    }

    private fun entry(screen: Screen) = NavigationEntrySpec(
        entryId = "example", routeId = ScreenRouteRegistry.routeIdOf(screen),
        surface = NavigationSurface.TOOLBOX, title = "钱包", icon = NavItem.Toolbox.icon
    )

    @Test fun wideToolboxKeepsWalletAndKeyAndBothLayoutsKeepTerminalAndPlugins() {
        for (screen in listOf(Screen.PersonalLedger, Screen.TokenConfig)) {
            val item = entry(screen)
            assertFalse(item.visibleInToolbox(true))
            assertTrue(item.visibleInToolbox(false))
            assertTrue(item.copy(kind = NavigationEntryKind.PLUGIN).visibleInToolbox(true))
        }
        for (tabs in listOf(true, false)) {
            assertTrue(entry(Screen.Terminal).visibleInToolbox(tabs))
            assertFalse(entry(Screen.Terminal).copy(surface = NavigationSurface.MAIN_SIDEBAR_TOOLS).visibleInToolbox(tabs))
        }
    }

    @Test fun oldRoutesAreStillAddressable() {
        assertEquals(Screen.Terminal, ScreenRouteRegistry.defaultScreenForNavItem(NavItem.Terminal))
        assertEquals(Screen.ToolPermission, ScreenRouteRegistry.defaultScreenForNavItem(NavItem.ToolPermissions))
        assertEquals(Screen.ChatHistorySettings, ScreenRouteRegistry.defaultScreenForNavItem(NavItem.ChatHistorySettings))
        assertEquals(Screen.TokenConfig, ScreenRouteRegistry.defaultScreenForNavItem(NavItem.TokenConfig))
    }

    @Test fun studyShortcutsKeepTheirReturnDestination() {
        assertFalse("书房" in roomTabs)
        for (shortcut in listOf("书房", "阅读角", "日记", "资料库")) {
            val tab = initialRoomTab(shortcut)
            assertEquals("书房", tab)
            assertFalse(returnToRoom(tab, tab))
            assertTrue(returnToRoom("房间", tab))
        }
        assertEquals("布置", initialRoomTab("设置"))
        assertEquals("房间", initialRoomTab("外观"))
        assertEquals("情侣游戏屋", initialRoomTab("情侣游戏屋"))
    }

    @Test fun openingLegacyLibraryDoesNotActivateDailyManagement() {
        assertEquals(MemoryPage.LOADING, memoryPage("a", false, null, false))
        assertEquals(MemoryPage.LEGACY, memoryPage("a", true, null, false))
        assertEquals(MemoryPage.DAILY_SETUP, memoryPage("a", true, null, true))
        assertEquals(MemoryPage.DAILY_SETUP, memoryPage("a", false, null, true))
        assertEquals(MemoryPage.DAILY, memoryPage("a", true, "a", true))
        assertEquals(MemoryPage.DAILY, memoryPage("a", true, "a", false))
    }

    @Test fun groupAndOtherAssistantLibrariesCannotEnterPersonalSetup() {
        for (setup in listOf(false, true)) {
            assertEquals(MemoryPage.LEGACY, memoryPage("group:g", true, null, setup))
            assertEquals(MemoryPage.WRONG_OWNER, memoryPage("b", true, "", setup))
            assertEquals(MemoryPage.WRONG_OWNER, memoryPage("a", true, "b", setup))
            assertEquals(MemoryPage.WRONG_OWNER, memoryPage("group:g", true, "a", setup))
        }
    }
}
