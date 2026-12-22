package org.ffp.mobile.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.ffp.mobile.network.MobileApplication.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class DashboardTest {
    @get:Rule val compose = createComposeRule()

    @Test fun orderedMenusAndSharedTruck() {
        assertEquals(listOf("Inventory", "Delivery Orders", "Goods Receival", "Return to Stock",
            "Stock Transfers", "Stock Count"), menu(WAREHOUSE).map { it.label })
        assertEquals(listOf("Gate Records", "Employee Attendance", "Vehicle Movements", "Delivery Orders"),
            menu(SECURITY).map { it.label })
        assertEquals(listOf("Tasks", "Itinerary", "Purchase Requisitions", "Payment Requests"),
            menu(FIELD).map { it.label })
        listOf(WAREHOUSE, SECURITY).forEach { app ->
            assertEquals(R.drawable.dash_delivery, menu(app).single { it.label == "Delivery Orders" }.icon)
        }
    }

    @Test fun permissionAndRouteRequired() {
        assertFalse(menu(WAREHOUSE).any { it.permission == "repackaging" })
        val routes = mapOf("tasks" to {}, "itinerary" to {}, "payment-requests" to {}, "delivery-orders" to {})
        assertTrue(menu(FIELD).available(emptySet(), routes).isEmpty())
        assertEquals(listOf("Tasks", "Itinerary"), menu(FIELD)
            .available(routes.keys - "payment-requests", routes).map { it.label })
        assertEquals(listOf("Payment Requests"), menu(FIELD)
            .available(setOf("payment-requests", "purchase-requisitions"), routes).map { it.label })
    }

    @Test fun warehouseVisibilityFollowsGrantsAndUnavailableTilesCannotOpen() {
        val grants = setOf("inventory-reports","stock-counts","delivery-orders")
        val items = warehouseMenu(grants)
        assertEquals(listOf("Inventory","Delivery Orders","Stock Count"),items.map { it.label })
        assertTrue(warehouseMenu(emptySet()).isEmpty())
        compose.setContent {
            Dashboard("Warehouse","Location","Food For The Poor",items,"Online",{},{},{}) {
                if (it.permission == "delivery-orders") null else ({})
            }
        }
        compose.onNodeWithText("Delivery Orders").assertIsNotEnabled()
        compose.onNodeWithText("Stock Count").assertHasClickAction()
        compose.onNodeWithText("Inventory").assertHasClickAction()
        compose.onNodeWithText("Goods Receival").assertDoesNotExist()
    }

    @Test fun syncRequiresConfirmation() {
        val zero = SyncSummary(pending = 0)
        assertEquals("Sync unavailable", zero.label(true))
        assertEquals("All changes synchronized", zero.copy(confirmed = true).label(true))
        assertEquals("Offline", zero.copy(confirmed = true).label(false))
        assertEquals("Synchronizing", zero.copy(running = true).label(true))
        assertEquals("Sync error", zero.copy(error = true).label(true))
        assertEquals("3 pending", zero.copy(pending = 3).label(true))
    }

    @Test fun renderAndNavigate() {
        val app = androidx.compose.runtime.mutableStateOf(WAREHOUSE)
        var opened = ""
        compose.setContent {
            Dashboard(app.value.name, "Location", "Food For The Poor", menu(app.value), "Offline",
                {}, {}, { opened = "sync" }) { item -> { opened = item.permission } }
        }
        val truck = compose.onNodeWithText("Delivery Orders")
        val bounds = truck.getUnclippedBoundsInRoot()
        for (current in listOf(WAREHOUSE, SECURITY, FIELD)) {
            compose.runOnIdle { app.value = current }
            menu(current).forEach {
                compose.onNodeWithText(it.label).performScrollTo().assertIsDisplayed().performClick()
                compose.runOnIdle { assertEquals(it.permission, opened) }
            }
            if (current == FIELD) truck.assertDoesNotExist()
            compose.onNodeWithText(menu(current).last().label).assertWidthIsEqualTo(bounds.right - bounds.left).assertHeightIsEqualTo(bounds.bottom - bounds.top)
            compose.onNodeWithText("Food For The Poor").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Offline").performClick()
            compose.runOnIdle { assertEquals("sync", opened) }
        }
    }
}
