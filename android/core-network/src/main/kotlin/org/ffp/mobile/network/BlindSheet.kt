package org.ffp.mobile.network

data class CountHeader(val id: Long, val warehouseId: Long, val warehouse: String,
    val number: String, val name: String, val description: String?, val date: String?, val lines: Int, val demoData: Boolean = false)
data class BlindLine(val id: Long, val productNo: String?, val name: String,
    val description: String?, val unit: String?, val condition: String?, val expiry: String?)
data class BlindSheet(val header: CountHeader, val items: List<BlindLine>)
