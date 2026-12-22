package org.ffp.mobile.network

import java.math.BigDecimal

data class WarehouseOption(val id: Long, val code: String, val name: String, val demoData: Boolean = false)
data class InventoryRow(
    val id: Long, val code: String?, val name: String, val unit: String, val condition: String?,
    val expiry: String?, val onHand: BigDecimal, val onOrder: BigDecimal?, val available: BigDecimal?,
    val lines: Int, val containerId: Long?, val container: String?, val serial: String?, val description: String?,
    val purpose: String? = null, val lotNumber: String? = null, val dateReceived: String? = null, val batchId: Long? = null,
    val category: String? = null, val subCategory: String? = null,
    val location: String? = null, val multipleLocations: Boolean = false, val bin: String? = null,
)
data class InventoryPage(val warehouseId: Long, val retrievedAt: String, val page: Int, val size: Int,
    val total: Int?, val rows: List<InventoryRow>, val demoData: Boolean = false)
