package org.ffp.mobile.network

data class CountHeader(val id: Long, val warehouseId: Long, val warehouse: String,
    val number: String, val name: String, val description: String?, val date: String?, val lines: Int, val demoData: Boolean = false)
data class BlindLine(val id: Long, val productNo: String?, val name: String,
    val description: String?, val unit: String?, val condition: String?, val expiry: String?,
    val unitId: Long? = null,val conditionId: Long? = null,val code: String? = null,
    val codes: List<String>? = null,val clientId: String? = null,val referenceId: Long? = null) {
    fun sameStock(other: BlindLine) = name == other.name && description.orEmpty() == other.description.orEmpty() &&
        unitId == other.unitId && conditionId == other.conditionId && expiry == other.expiry
    fun matchesCode(value: String) = value.isNotBlank() && (code == value || value in codes.orEmpty())
}
data class CountState(val warehouseId: Long,val sheetId: Long,val number: String,
    val status: String,val submissionId: String?,val sequence: Long,val reason: String?,
    val posted: Boolean,val locked: Boolean,val canReturn: Boolean = false) {
    val closed get() = posted || locked
}

data class CountReturn(val reason: String)
data class CountReference(val id: Long,val name: String)
data class BlindSheet(val header: CountHeader, val items: List<BlindLine>,
    val catalogue: List<BlindLine>? = null,val units: List<CountReference>? = null,
    val conditions: List<CountReference>? = null,val revision: String? = null,
    val stageId: String? = null,val canSubmit: Boolean = false,
    val canAdd: Boolean = false) {
    // A revision identifies a blind sheet even before a processing window is available.
    val snapshotId: String? get() = stageId?.takeIf { it.isNotBlank() } ?: revision
}

data class CountValue(val lineId: Long,val quantity: String)
data class NewCountValue(val clientId: String,val referenceId: Long,val code: String?,val name: String,
    val description: String?,val unitId: Long,val conditionId: Long,val expiry: String?,val quantity: String)
data class CountSubmission(val submissionId: String,val warehouseId: Long,val sheetId: Long,
    val stageId: String,val revision: String,val demoData: Boolean,val createdAt: String,
    val values: List<CountValue>,val additions: List<NewCountValue>,val version: Int = 1)
data class CountReceipt(val submissionId: String,val warehouseId: Long,val sheetId: Long,
    val stageId: String,val revision: String,val processedAt: String,val addedIds: Map<String,Long>)
