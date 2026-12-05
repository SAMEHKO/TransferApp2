package com.yourapp.transfer

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Base64
import android.util.Xml
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class BranchBalance(
    val branchName: String,
    val balance: String,
    val received: String = ""
)

data class InventoryProduct(
    val barcode: String,
    val itemNumber: String,
    val name: String,
    val supplier: String = "",
    val unit: String = "",
    val packSize: String = "",
    val cost: String = "",
    val sellingPrice: String = "",
    val totalBalance: String = "",
    val totalReceived: String = "",
    val branches: List<BranchBalance> = emptyList()
)

class InventoryIndex(val items: List<InventoryProduct>) {
    private val byBarcode = HashMap<String, InventoryProduct>(items.size)
    private val byItemNumber = HashMap<String, InventoryProduct>(items.size)

    init {
        items.forEach { p ->
            val b = p.barcode.trim()
            val n = p.itemNumber.trim().lowercase(Locale.ROOT)
            if (b.isNotEmpty()) byBarcode[b] = p
            if (n.isNotEmpty()) byItemNumber[n] = p
        }
    }

    fun findExact(query: String): InventoryProduct? {
        val clean = query.trim()
        if (clean.isEmpty()) return null
        return byBarcode[clean] ?: byItemNumber[clean.lowercase(Locale.ROOT)]
    }

    fun searchMatches(query: String, limit: Int = 20): List<InventoryProduct> {
        val clean = query.trim()
        if (clean.isEmpty()) return emptyList()
        val exact = findExact(clean)
        if (exact != null) return listOf(exact)
        val lower = clean.lowercase(Locale.ROOT)
        return items.asSequence()
            .filter {
                it.barcode.contains(clean, ignoreCase = true) ||
                    it.itemNumber.lowercase(Locale.ROOT).contains(lower) ||
                    it.name.contains(clean, ignoreCase = true)
            }
            .take(limit)
            .toList()
    }
}

sealed class RowItem {
    abstract val id: String

    data class Item(
        override val id: String = UUID.randomUUID().toString(),
        val barcode: String,
        val model: String = "",
        val name: String,
        val actualQty: String = "",
        val cost: String = "",
        val price: String = "",
        val qty: Int
    ) : RowItem()

    data class Separator(
        override val id: String = UUID.randomUUID().toString(),
        val branchName: String
    ) : RowItem()
}

data class SavedSheet(
    val id: String,
    val updatedAt: Long,
    val rows: List<RowItem>
)

private enum class AdminAction {
    OPEN_SETTINGS,
    PUBLISH_CLOUD
}

private const val PREFS_NAME = "transfer_sheets_prefs"
private const val KEY_SHEETS = "saved_sheets_json"
private const val KEY_ACTIVE_ID = "active_sheet_id"
private const val KEY_GH_OWNER = "gh_owner"
private const val KEY_GH_REPO = "gh_repo"
private const val KEY_GH_TOKEN = "gh_token"
private const val KEY_ADMIN_PIN = "admin_pin"
private const val KEY_INV_HASH = "inventory_sha256"
private const val DEFAULT_GH_OWNER = "SAMEHKO"
private const val DEFAULT_GH_REPO = "TransferApp"
private const val DEFAULT_ADMIN_PIN = "1234"
private const val REMOTE_INVENTORY_FILE = "inventory.xlsx"
private const val INVENTORY_FILE_NAME = "inventory_master.json"
private const val TWENTY_FOUR_HOURS_MS = 24L * 60L * 60L * 1000L

private fun loadInventory(context: Context): List<InventoryProduct> {
    val file = File(context.filesDir, INVENTORY_FILE_NAME)
    if (!file.exists()) return emptyList()
    val result = mutableListOf<InventoryProduct>()
    try {
        val arr = JSONArray(file.readText(Charsets.UTF_8))
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val bArr = obj.optJSONArray("branches") ?: JSONArray()
            val branches = mutableListOf<BranchBalance>()
            for (j in 0 until bArr.length()) {
                val bObj = bArr.getJSONObject(j)
                branches.add(
                    BranchBalance(
                        branchName = bObj.optString("name", ""),
                        balance = bObj.optString("bal", "0"),
                        received = bObj.optString("rec", "")
                    )
                )
            }
            result.add(
                InventoryProduct(
                    barcode = obj.optString("barcode", ""),
                    itemNumber = obj.optString("itemNumber", ""),
                    name = obj.optString("name", ""),
                    supplier = obj.optString("supplier", ""),
                    unit = obj.optString("unit", ""),
                    packSize = obj.optString("packSize", ""),
                    cost = obj.optString("cost", ""),
                    sellingPrice = obj.optString("sellingPrice", ""),
                    totalBalance = obj.optString("totalBalance", ""),
                    totalReceived = obj.optString("totalReceived", ""),
                    branches = branches
                )
            )
        }
    } catch (_: Exception) {
        return emptyList()
    }
    return result
}

private fun saveInventory(context: Context, items: List<InventoryProduct>) {
    val arr = JSONArray()
    items.forEach { p ->
        val bArr = JSONArray()
        p.branches.forEach { b ->
            bArr.put(
                JSONObject().apply {
                    put("name", b.branchName)
                    put("bal", b.balance)
                    put("rec", b.received)
                }
            )
        }
        arr.put(
            JSONObject().apply {
                put("barcode", p.barcode)
                put("itemNumber", p.itemNumber)
                put("name", p.name)
                put("supplier", p.supplier)
                put("unit", p.unit)
                put("packSize", p.packSize)
                put("cost", p.cost)
                put("sellingPrice", p.sellingPrice)
                put("totalBalance", p.totalBalance)
                put("totalReceived", p.totalReceived)
                put("branches", bArr)
            }
        )
    }
    File(context.filesDir, INVENTORY_FILE_NAME).writeText(arr.toString(), Charsets.UTF_8)
}

private fun deleteInventory(context: Context) {
    val file = File(context.filesDir, INVENTORY_FILE_NAME)
    if (file.exists()) file.delete()
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .remove(KEY_INV_HASH)
        .apply()
}

private fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
}

private fun cleanSpaces(text: String): String {
    return text.trim().replace(Regex("\\s+"), " ")
}

private fun normalizeExcelValue(raw: String, isBarcode: Boolean): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    return try {
        if (isBarcode) {
            if (trimmed.contains('E', ignoreCase = true) || trimmed.endsWith(".0")) {
                BigDecimal(trimmed).stripTrailingZeros().toPlainString()
            } else {
                trimmed
            }
        } else {
            val bd = BigDecimal(trimmed)
            val rounded = bd.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros()
            if (rounded.scale() < 0) rounded.setScale(0).toPlainString() else rounded.toPlainString()
        }
    } catch (_: Exception) {
        cleanSpaces(trimmed)
    }
}

private fun parseSharedStrings(xmlBytes: ByteArray): List<String> {
    val strings = mutableListOf<String>()
    val parser = Xml.newPullParser()
    parser.setInput(ByteArrayInputStream(xmlBytes), "UTF-8")
    var eventType = parser.eventType
    var inSi = false
    val currentSi = StringBuilder()

    while (eventType != XmlPullParser.END_DOCUMENT) {
        when (eventType) {
            XmlPullParser.START_TAG -> {
                when (parser.name) {
                    "si" -> {
                        inSi = true
                        currentSi.setLength(0)
                    }
                    "t" -> {
                        if (inSi) currentSi.append(parser.nextText())
                    }
                }
            }
            XmlPullParser.END_TAG -> {
                if (parser.name == "si") {
                    strings.add(currentSi.toString())
                    inSi = false
                }
            }
        }
        eventType = parser.next()
    }
    return strings
}

private fun extractColumnLetter(cellRef: String): String {
    val sb = StringBuilder()
    for (ch in cellRef) {
        if (ch.isLetter()) sb.append(ch.uppercaseChar()) else break
    }
    return sb.toString()
}

private fun columnLettersToIndex(col: String): Int {
    var idx = 0
    for (ch in col) {
        idx = idx * 26 + (ch - 'A' + 1)
    }
    return idx - 1
}

private fun readAllXlsxRowsFromStream(inputStream: InputStream): List<Map<String, String>> {
    var sharedStringsBytes: ByteArray? = null
    var sheetBytes: ByteArray? = null

    ZipInputStream(inputStream).use { zip ->
        var entry = zip.nextEntry
        while (entry != null) {
            val name = entry.name
            when {
                name == "xl/sharedStrings.xml" -> sharedStringsBytes = zip.readBytes()
                name == "xl/worksheets/sheet1.xml" || (sheetBytes == null && name.startsWith("xl/worksheets/sheet") && name.endsWith(".xml")) -> {
                    sheetBytes = zip.readBytes()
                }
            }
            zip.closeEntry()
            entry = zip.nextEntry
        }
    }

    val sBytes = sheetBytes ?: return emptyList()
    val sharedStrings = sharedStringsBytes?.let { parseSharedStrings(it) } ?: emptyList()

    val rows = mutableListOf<Map<String, String>>()
    val parser = Xml.newPullParser()
    parser.setInput(ByteArrayInputStream(sBytes), "UTF-8")

    var eventType = parser.eventType
    var currentRowCells = HashMap<String, String>()
    var currentCellCol = ""
    var currentCellType = ""

    while (eventType != XmlPullParser.END_DOCUMENT) {
        when (eventType) {
            XmlPullParser.START_TAG -> {
                when (parser.name) {
                    "row" -> currentRowCells = HashMap()
                    "c" -> {
                        val ref = parser.getAttributeValue(null, "r") ?: ""
                        currentCellCol = extractColumnLetter(ref)
                        currentCellType = parser.getAttributeValue(null, "t") ?: ""
                    }
                    "v" -> {
                        if (currentCellCol.isNotEmpty()) {
                            val rawVal = parser.nextText()
                            val resolved = if (currentCellType == "s") {
                                val idx = rawVal.toIntOrNull()
                                if (idx != null && idx in sharedStrings.indices) sharedStrings[idx] else ""
                            } else {
                                rawVal
                            }
                            currentRowCells[currentCellCol] = resolved
                        }
                    }
                    "t" -> {
                        if (currentCellCol.isNotEmpty() && currentCellType == "inlineStr") {
                            currentRowCells[currentCellCol] = parser.nextText()
                        }
                    }
                }
            }
            XmlPullParser.END_TAG -> {
                if (parser.name == "row") {
                    if (currentRowCells.isNotEmpty()) {
                        rows.add(currentRowCells)
                    }
                    currentCellCol = ""
                }
            }
        }
        eventType = parser.next()
    }
    return rows
}

private fun parseInventoryFromBytes(xlsxBytes: ByteArray): List<InventoryProduct> {
    val rows = readAllXlsxRowsFromStream(ByteArrayInputStream(xlsxBytes))
    if (rows.isEmpty()) return emptyList()

    var headerRowIdx = -1
    for (i in 0 until minOf(15, rows.size)) {
        val values = rows[i].values.map { cleanSpaces(it) }
        val hasBarcode = values.any { it.contains("باركود") || it.contains("بركود") || it.equals("barcode", true) }
        val hasName = values.any { it.contains("اسم الصنف") || it.contains("الصنف") }
        if (hasBarcode && (hasName || values.size >= 4)) {
            headerRowIdx = i
            break
        }
    }

    var barcodeCol = "A"
    var itemNumCol = "B"
    var nameCol = "C"
    var supplierCol = ""
    var unitCol = ""
    var packCol = ""
    var costCol = "E"
    var priceCol = "F"
    var actualQtyCol = "D"
    var totalBalanceCol = ""
    var totalReceivedCol = ""

    val branchDefs = mutableListOf<Triple<String, String, String>>()

    if (headerRowIdx >= 0) {
        val headerRow = rows[headerRowIdx]
        val sortedCols = headerRow.keys.sortedBy { columnLettersToIndex(it) }
        costCol = ""
        priceCol = ""
        actualQtyCol = ""

        sortedCols.forEachIndexed { idx, col ->
            val h = cleanSpaces(headerRow[col] ?: "")
            when {
                h.contains("باركود") || h.contains("بركود") || h.equals("barcode", true) -> barcodeCol = col
                h.contains("رقم الصنف") || h.contains("رقم الموديل") || h.contains("الموديل") -> itemNumCol = col
                h.contains("اسم الصنف") -> nameCol = col
                h.contains("المورد") -> supplierCol = col
                h.contains("العبوة") -> unitCol = col
                h.contains("شد الطرد") -> packCol = col
                h.contains("التكلفة") -> costCol = col
                h.contains("سعر البيع") || h == "السعر" -> priceCol = col
                h.contains("الكمية الفعلية") || h.contains("الكميه الفعليه") -> actualQtyCol = col
                h.contains("الاجمالي") && h.contains("الرصيد") -> totalBalanceCol = col
                h.contains("الاجمالي") && h.contains("المستلم") -> totalReceivedCol = col
                h.contains("رصيد") && !h.contains("الاجمالي") -> {
                    val branchName = cleanSpaces(h.replace("رصيد", ""))
                    val nextCol = sortedCols.getOrNull(idx + 1)
                    val nextHeader = if (nextCol != null) cleanSpaces(headerRow[nextCol] ?: "") else ""
                    val recCol = if (nextCol != null && nextHeader.contains("مستلم") && !nextHeader.contains("الاجمالي")) {
                        nextCol
                    } else {
                        ""
                    }
                    branchDefs.add(Triple(branchName.ifEmpty { "فرع" }, col, recCol))
                }
            }
        }
    }

    val startIdx = if (headerRowIdx >= 0) headerRowIdx + 1 else 0
    val products = mutableListOf<InventoryProduct>()

    for (i in startIdx until rows.size) {
        val row = rows[i]
        val barcode = normalizeExcelValue(row[barcodeCol] ?: "", isBarcode = true)
        val itemNum = cleanSpaces(row[itemNumCol] ?: "")
        val name = cleanSpaces(row[nameCol] ?: "")
        if (barcode.isEmpty() && itemNum.isEmpty()) continue

        val supplier = if (supplierCol.isNotEmpty()) cleanSpaces(row[supplierCol] ?: "") else ""
        val unit = if (unitCol.isNotEmpty()) cleanSpaces(row[unitCol] ?: "") else ""
        val pack = if (packCol.isNotEmpty()) normalizeExcelValue(row[packCol] ?: "", isBarcode = false) else ""
        val cost = if (costCol.isNotEmpty()) normalizeExcelValue(row[costCol] ?: "", isBarcode = false) else ""
        val price = if (priceCol.isNotEmpty()) normalizeExcelValue(row[priceCol] ?: "", isBarcode = false) else ""

        val branches = branchDefs.map { (bName, balCol, recCol) ->
            val bal = normalizeExcelValue(row[balCol] ?: "0", isBarcode = false).ifEmpty { "0" }
            val rec = if (recCol.isNotEmpty()) normalizeExcelValue(row[recCol] ?: "0", isBarcode = false).ifEmpty { "0" } else ""
            BranchBalance(branchName = bName, balance = bal, received = rec)
        }

        val totalBal = when {
            totalBalanceCol.isNotEmpty() -> normalizeExcelValue(row[totalBalanceCol] ?: "0", isBarcode = false)
            actualQtyCol.isNotEmpty() -> normalizeExcelValue(row[actualQtyCol] ?: "0", isBarcode = false)
            else -> ""
        }
        val totalRec = if (totalReceivedCol.isNotEmpty()) {
            normalizeExcelValue(row[totalReceivedCol] ?: "0", isBarcode = false)
        } else {
            ""
        }

        products.add(
            InventoryProduct(
                barcode = barcode,
                itemNumber = itemNum,
                name = name,
                supplier = supplier,
                unit = unit,
                packSize = pack,
                cost = cost,
                sellingPrice = price,
                totalBalance = totalBal,
                totalReceived = totalRec,
                branches = branches
            )
        )
    }
    return products
}

private sealed class SyncDownloadResult {
    data class Updated(val items: List<InventoryProduct>) : SyncDownloadResult()
    object AlreadyUpToDate : SyncDownloadResult()
    object NotFoundOnServer : SyncDownloadResult()
    data class Error(val message: String) : SyncDownloadResult()
}

private suspend fun syncInventoryFromCloud(
    context: Context,
    owner: String,
    repo: String,
    force: Boolean
): SyncDownloadResult = withContext(Dispatchers.IO) {
    try {
        val cacheBust = System.currentTimeMillis()
        val urlStr = "https://raw.githubusercontent.com/$owner/$repo/main/$REMOTE_INVENTORY_FILE?v=$cacheBust"
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 25000
        }
        val code = conn.responseCode
        if (code == 404) {
            return@withContext SyncDownloadResult.NotFoundOnServer
        }
        if (code !in 200..299) {
            return@withContext SyncDownloadResult.Error("HTTP $code")
        }
        val bytes = conn.inputStream.use { it.readBytes() }
        val newHash = sha256Hex(bytes)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val oldHash = prefs.getString(KEY_INV_HASH, null)

        if (!force && oldHash == newHash && File(context.filesDir, INVENTORY_FILE_NAME).exists()) {
            return@withContext SyncDownloadResult.AlreadyUpToDate
        }

        val parsed = parseInventoryFromBytes(bytes)
        if (parsed.isEmpty()) {
            return@withContext SyncDownloadResult.Error("ملف الإكسل فارغ")
        }
        saveInventory(context, parsed)
        prefs.edit().putString(KEY_INV_HASH, newHash).apply()
        SyncDownloadResult.Updated(parsed)
    } catch (e: Exception) {
        SyncDownloadResult.Error(e.message ?: "خطأ في الاتصال")
    }
}

private suspend fun publishInventoryToGitHub(
    context: Context,
    xlsxBytes: ByteArray,
    owner: String,
    repo: String,
    token: String
): Result<Unit> = withContext(Dispatchers.IO) {
    try {
        val apiUrl = "https://api.github.com/repos/$owner/$repo/contents/$REMOTE_INVENTORY_FILE"
        var existingSha: String? = null

        val getConn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            connectTimeout = 15000
            readTimeout = 15000
        }
        if (getConn.responseCode == 200) {
            val body = getConn.inputStream.bufferedReader().use { it.readText() }
            existingSha = JSONObject(body).optString("sha", "").ifEmpty { null }
        }

        val payload = JSONObject().apply {
            put("message", "Update inventory.xlsx from mobile")
            put("content", Base64.encodeToString(xlsxBytes, Base64.NO_WRAP))
            if (existingSha != null) put("sha", existingSha)
        }

        val putConn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            doOutput = true
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            connectTimeout = 20000
            readTimeout = 30000
        }
        putConn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }

        val putCode = putConn.responseCode
        if (putCode in 200..299) {
            val hash = sha256Hex(xlsxBytes)
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_INV_HASH, hash)
                .apply()
            Result.success(Unit)
        } else {
            val err = putConn.errorStream?.bufferedReader()?.use { it.readText() } ?: "HTTP $putCode"
            Result.failure(Exception("فشل الرفع ($putCode): $err"))
        }
    } catch (e: Exception) {
        Result.failure(e)
    }
}

private fun loadValidSheets(context: Context): List<SavedSheet> {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val raw = prefs.getString(KEY_SHEETS, null) ?: return emptyList()
    val now = System.currentTimeMillis()
    val result = mutableListOf<SavedSheet>()
    try {
        val arr = JSONArray(raw)
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val updatedAt = obj.optLong("updatedAt", 0L)
            if (now - updatedAt > TWENTY_FOUR_HOURS_MS) continue
            val id = obj.optString("id", UUID.randomUUID().toString())
            val rowsArr = obj.optJSONArray("rows") ?: JSONArray()
            val rows = mutableListOf<RowItem>()
            for (j in 0 until rowsArr.length()) {
                val rObj = rowsArr.getJSONObject(j)
                val rowId = rObj.optString("id", UUID.randomUUID().toString())
                when (rObj.optString("type")) {
                    "item" -> rows.add(
                        RowItem.Item(
                            id = rowId,
                            barcode = rObj.optString("barcode", ""),
                            model = rObj.optString("model", ""),
                            name = rObj.optString("name", ""),
                            actualQty = rObj.optString("actualQty", ""),
                            cost = rObj.optString("cost", ""),
                            price = rObj.optString("price", ""),
                            qty = rObj.optInt("qty", 1)
                        )
                    )
                    "sep" -> rows.add(
                        RowItem.Separator(
                            id = rowId,
                            branchName = rObj.optString("branchName", "فرع")
                        )
                    )
                }
            }
            result.add(SavedSheet(id = id, updatedAt = updatedAt, rows = rows))
        }
    } catch (_: Exception) {
        return emptyList()
    }
    return result.sortedByDescending { it.updatedAt }
}

private fun persistSheets(context: Context, sheets: List<SavedSheet>, activeId: String) {
    val now = System.currentTimeMillis()
    val validSheets = sheets.filter { now - it.updatedAt <= TWENTY_FOUR_HOURS_MS }
    val arr = JSONArray()
    validSheets.forEach { sheet ->
        val obj = JSONObject().apply {
            put("id", sheet.id)
            put("updatedAt", sheet.updatedAt)
            val rowsArr = JSONArray()
            sheet.rows.forEach { row ->
                val rObj = JSONObject()
                when (row) {
                    is RowItem.Item -> {
                        rObj.put("type", "item")
                        rObj.put("id", row.id)
                        rObj.put("barcode", row.barcode)
                        rObj.put("model", row.model)
                        rObj.put("name", row.name)
                        rObj.put("actualQty", row.actualQty)
                        rObj.put("cost", row.cost)
                        rObj.put("price", row.price)
                        rObj.put("qty", row.qty)
                    }
                    is RowItem.Separator -> {
                        rObj.put("type", "sep")
                        rObj.put("id", row.id)
                        rObj.put("branchName", row.branchName)
                    }
                }
                rowsArr.put(rObj)
            }
            put("rows", rowsArr)
        }
        arr.put(obj)
    }
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .putString(KEY_SHEETS, arr.toString())
        .putString(KEY_ACTIVE_ID, activeId)
        .apply()
}

private fun saveCurrentSheet(context: Context, sheetId: String, rows: List<RowItem>): List<SavedSheet> {
    val existing = loadValidSheets(context).toMutableList()
    if (rows.isEmpty()) {
        existing.removeAll { it.id == sheetId }
        persistSheets(context, existing, sheetId)
        return existing
    }
    val updated = SavedSheet(
        id = sheetId,
        updatedAt = System.currentTimeMillis(),
        rows = rows
    )
    existing.removeAll { it.id == sheetId }
    existing.add(0, updated)
    persistSheets(context, existing, sheetId)
    return existing
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    TransferApp(onSendEmail = { file -> sendEmail(file) })
                }
            }
        }
    }

    private fun sendEmail(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.provider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            putExtra(Intent.EXTRA_SUBJECT, "ورقة تحويل بين الفروع")
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "ارسال عبر الايميل"))
    }
}

@Composable
fun TransferApp(onSendEmail: (File) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    var ghOwner by remember { mutableStateOf(prefs.getString(KEY_GH_OWNER, DEFAULT_GH_OWNER) ?: DEFAULT_GH_OWNER) }
    var ghRepo by remember { mutableStateOf(prefs.getString(KEY_GH_REPO, DEFAULT_GH_REPO) ?: DEFAULT_GH_REPO) }
    var ghToken by remember { mutableStateOf(prefs.getString(KEY_GH_TOKEN, "") ?: "") }
    var adminPin by remember { mutableStateOf(prefs.getString(KEY_ADMIN_PIN, DEFAULT_ADMIN_PIN) ?: DEFAULT_ADMIN_PIN) }
    var pendingAdminAction by remember { mutableStateOf<AdminAction?>(null) }
    var isSyncing by remember { mutableStateOf(false) }

    var inventoryList by remember { mutableStateOf(loadInventory(context)) }
    val inventoryIndex = remember(inventoryList) { InventoryIndex(inventoryList) }

    var activeMode by remember { mutableIntStateOf(0) }
    var branchSearchInput by remember { mutableStateOf("") }
    var selectedBranchProduct by remember { mutableStateOf<InventoryProduct?>(null) }
    var searchSuggestions by remember { mutableStateOf<List<InventoryProduct>>(emptyList()) }
    var lastNotFoundQuery by remember { mutableStateOf<String?>(null) }

    val initialSheets = remember { loadValidSheets(context) }
    val initialActiveId = remember {
        val savedActiveId = prefs.getString(KEY_ACTIVE_ID, null)
        if (savedActiveId != null && initialSheets.any { it.id == savedActiveId }) {
            savedActiveId
        } else {
            initialSheets.firstOrNull()?.id ?: UUID.randomUUID().toString()
        }
    }

    var activeSheetId by remember { mutableStateOf(initialActiveId) }
    var list by remember {
        mutableStateOf(
            initialSheets.firstOrNull { it.id == initialActiveId }?.rows ?: emptyList()
        )
    }
    var savedSheets by remember { mutableStateOf(initialSheets) }

    var scannedBarcode by remember { mutableStateOf("") }
    var showQtyDialog by remember { mutableStateOf(false) }
    var showManualDialog by remember { mutableStateOf(false) }
    var showSeparatorDialog by remember { mutableStateOf(false) }
    var showOptionsMenu by remember { mutableStateOf(false) }
    var showSavedSheetsDialog by remember { mutableStateOf(false) }
    var showSyncSettingsDialog by remember { mutableStateOf(false) }
    var editItem by remember { mutableStateOf<RowItem.Item?>(null) }
    var showCamera by remember { mutableStateOf(true) }
    var torchEnabled by remember { mutableStateOf(false) }

    var qtyInput by remember { mutableStateOf("") }
    var nameInput by remember { mutableStateOf("") }
    var modelInput by remember { mutableStateOf("") }
    var actualQtyInput by remember { mutableStateOf("") }
    var costInput by remember { mutableStateOf("") }
    var priceInput by remember { mutableStateOf("") }
    var foundInCatalog by remember { mutableStateOf(false) }

    val duplicateBarcodes = remember(list) {
        list.filterIsInstance<RowItem.Item>()
            .map { it.barcode.trim() }
            .filter { it.isNotEmpty() }
            .groupingBy { it }
            .eachCount()
            .filter { it.value > 1 }
            .keys
    }

    // Auto-sync on app launch for all devices
    LaunchedEffect(Unit) {
        isSyncing = true
        when (val res = syncInventoryFromCloud(context, ghOwner, ghRepo, force = false)) {
            is SyncDownloadResult.Updated -> {
                inventoryList = res.items
                Toast.makeText(context, "🔄 تم تحديث المخزون تلقائياً (${res.items.size} صنف)", Toast.LENGTH_SHORT).show()
            }
            else -> Unit
        }
        isSyncing = false
    }

    val localImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    val bytes = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    }
                    if (bytes == null) {
                        Toast.makeText(context, "تعذر قراءة الملف", Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    val imported = withContext(Dispatchers.IO) { parseInventoryFromBytes(bytes) }
                    if (imported.isEmpty()) {
                        Toast.makeText(context, "لم يتم العثور على أصناف في الملف", Toast.LENGTH_LONG).show()
                    } else {
                        withContext(Dispatchers.IO) { saveInventory(context, imported) }
                        inventoryList = imported
                        Toast.makeText(context, "تم الاستيراد محلياً (${imported.size} صنف)", Toast.LENGTH_LONG).show()
                    }
                } catch (_: Exception) {
                    Toast.makeText(context, "تأكد أن الملف بصيغة .xlsx", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val cloudPublishLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                isSyncing = true
                try {
                    val bytes = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    }
                    if (bytes == null) {
                        Toast.makeText(context, "تعذر قراءة الملف", Toast.LENGTH_SHORT).show()
                        isSyncing = false
                        return@launch
                    }
                    val imported = withContext(Dispatchers.IO) { parseInventoryFromBytes(bytes) }
                    if (imported.isEmpty()) {
                        Toast.makeText(context, "لم يتم العثور على أصناف في الملف", Toast.LENGTH_LONG).show()
                        isSyncing = false
                        return@launch
                    }
                    withContext(Dispatchers.IO) { saveInventory(context, imported) }
                    inventoryList = imported

                    val uploadRes = publishInventoryToGitHub(context, bytes, ghOwner, ghRepo, ghToken.trim())
                    if (uploadRes.isSuccess) {
                        Toast.makeText(context, "☁️ تم نشر المخزون لجميع الأجهزة (${imported.size} صنف)", Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(context, uploadRes.exceptionOrNull()?.message ?: "فشل النشر", Toast.LENGTH_LONG).show()
                    }
                } catch (e: Exception) {
                    Toast.makeText(context, "خطأ: ${e.message}", Toast.LENGTH_LONG).show()
                } finally {
                    isSyncing = false
                }
            }
        }
    }

    LaunchedEffect(list, activeSheetId) {
        savedSheets = saveCurrentSheet(context, activeSheetId, list)
    }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val isDialogOpen = showQtyDialog || showManualDialog || showSeparatorDialog || showSavedSheetsDialog || showSyncSettingsDialog || pendingAdminAction != null || editItem != null

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(if (showCamera) Color(0xFFE8F5E9) else Color(0xFFFFEBEE))
                        .clickable {
                            showCamera = !showCamera
                            if (!showCamera) torchEnabled = false
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = if (showCamera) "📷 إيقاف" else "📷 تشغيل",
                        fontSize = 12.sp,
                        color = if (showCamera) Color(0xFF1B5E20) else Color(0xFFB71C1C)
                    )
                }

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color(0xFFE3F2FD))
                        .clickable(enabled = !isSyncing) {
                            scope.launch {
                                isSyncing = true
                                when (val res = syncInventoryFromCloud(context, ghOwner, ghRepo, force = true)) {
                                    is SyncDownloadResult.Updated -> {
                                        inventoryList = res.items
                                        Toast.makeText(context, "✅ تم تحديث المخزون (${res.items.size} صنف)", Toast.LENGTH_SHORT).show()
                                    }
                                    SyncDownloadResult.AlreadyUpToDate -> {
                                        Toast.makeText(context, "المخزون محدّث بالفعل", Toast.LENGTH_SHORT).show()
                                    }
                                    SyncDownloadResult.NotFoundOnServer -> {
                                        Toast.makeText(context, "لا يوجد ملف مخزون منشور بعد", Toast.LENGTH_LONG).show()
                                    }
                                    is SyncDownloadResult.Error -> {
                                        Toast.makeText(context, "تعذر التحديث: ${res.message}", Toast.LENGTH_LONG).show()
                                    }
                                }
                                isSyncing = false
                            }
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = if (isSyncing) "⏳ جاري..." else "🔄 تحديث",
                        fontSize = 12.sp,
                        color = Color(0xFF0D47A1)
                    )
                }
            }

            Text(
                text = if (activeMode == 0) "ورقة التحويل" else "فحص الفروع",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )

            Box {
                IconButton(onClick = {
                    savedSheets = loadValidSheets(context)
                    showOptionsMenu = true
                }) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "خيارات"
                    )
                }

                DropdownMenu(
                    expanded = showOptionsMenu,
                    onDismissRequest = { showOptionsMenu = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("🔒☁️ نشر المخزون لجميع الأجهزة") },
                        onClick = {
                            showOptionsMenu = false
                            pendingAdminAction = AdminAction.PUBLISH_CLOUD
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("📥 استيراد مخزون على هذا الجهاز فقط") },
                        onClick = {
                            showOptionsMenu = false
                            localImportLauncher.launch(
                                arrayOf(
                                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                    "*/*"
                                )
                            )
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("🔒⚙️ إعدادات المزامنة (المشرف)") },
                        onClick = {
                            showOptionsMenu = false
                            pendingAdminAction = AdminAction.OPEN_SETTINGS
                        }
                    )
                    if (inventoryList.isNotEmpty()) {
                        DropdownMenuItem(
                            text = { Text("🗑️ حذف بيانات المخزون", color = Color(0xFFB71C1C)) },
                            onClick = {
                                showOptionsMenu = false
                                deleteInventory(context)
                                inventoryList = emptyList()
                                selectedBranchProduct = null
                                searchSuggestions = emptyList()
                                Toast.makeText(context, "تم حذف بيانات المخزون", Toast.LENGTH_SHORT).show()
                            }
                        )
                    }
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text("📄 الأوراق المحفوظة (24 ساعة)") },
                        onClick = {
                            showOptionsMenu = false
                            savedSheets = loadValidSheets(context)
                            showSavedSheetsDialog = true
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("💾 حفظ المسودة الآن") },
                        onClick = {
                            showOptionsMenu = false
                            if (list.isEmpty()) {
                                Toast.makeText(context, "الورقة فارغة", Toast.LENGTH_SHORT).show()
                            } else {
                                savedSheets = saveCurrentSheet(context, activeSheetId, list)
                                Toast.makeText(context, "تم الحفظ مؤقتاً لمدة 24 ساعة", Toast.LENGTH_SHORT).show()
                            }
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("🆕 ورقة جديدة") },
                        onClick = {
                            showOptionsMenu = false
                            if (list.isNotEmpty()) {
                                savedSheets = saveCurrentSheet(context, activeSheetId, list)
                            }
                            activeSheetId = UUID.randomUUID().toString()
                            list = emptyList()
                            activeMode = 0
                            Toast.makeText(context, "تم فتح ورقة جديدة وحفظ السابقة", Toast.LENGTH_SHORT).show()
                        }
                    )
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { activeMode = 0 },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (activeMode == 0) MaterialTheme.colorScheme.primary else Color(0xFFE0E0E0),
                    contentColor = if (activeMode == 0) Color.White else Color.Black
                ),
                contentPadding = PaddingValues(vertical = 6.dp)
            ) {
                Text("📋 ورقة التحويل", fontSize = 13.sp)
            }
            Button(
                onClick = { activeMode = 1 },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (activeMode == 1) Color(0xFF107C41) else Color(0xFFE0E0E0),
                    contentColor = if (activeMode == 1) Color.White else Color.Black
                ),
                contentPadding = PaddingValues(vertical = 6.dp)
            ) {
                Text("🔍 تشييك الفروع", fontSize = 13.sp)
            }
        }

        if (showCamera) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(190.dp)
                    .clipToBounds()
                    .background(Color.Black),
                contentAlignment = Alignment.Center
            ) {
                if (hasCameraPermission) {
                    BarcodeCameraPreview(
                        isScanningEnabled = !isDialogOpen,
                        torchEnabled = torchEnabled,
                        onBarcodeDetected = { code ->
                            val cleanCode = code.trim()
                            if (activeMode == 0) {
                                scannedBarcode = cleanCode
                                val match = inventoryIndex.findExact(cleanCode)
                                if (match != null) {
                                    foundInCatalog = true
                                    modelInput = match.itemNumber
                                    nameInput = match.name
                                    actualQtyInput = match.totalBalance
                                    costInput = match.cost
                                    priceInput = match.sellingPrice
                                } else {
                                    foundInCatalog = false
                                    modelInput = ""
                                    nameInput = ""
                                    actualQtyInput = ""
                                    costInput = ""
                                    priceInput = ""
                                }
                                qtyInput = ""
                                showQtyDialog = true
                            } else {
                                branchSearchInput = cleanCode
                                val found = inventoryIndex.findExact(cleanCode)
                                selectedBranchProduct = found
                                searchSuggestions = emptyList()
                                lastNotFoundQuery = if (found == null) cleanCode else null
                            }
                        }
                    )
                    SmallFloatingActionButton(
                        onClick = { torchEnabled = !torchEnabled },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp),
                        containerColor = if (torchEnabled) Color(0xFFFFD54F) else Color(0xAA000000),
                        contentColor = if (torchEnabled) Color.Black else Color.White
                    ) {
                        Text(if (torchEnabled) "🔦" else "💡")
                    }
                } else {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("مطلوب صلاحية الكاميرا لمسح الباركود", color = Color.White)
                        Spacer(modifier = Modifier.height(8.dp))
                        Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                            Text("منح الصلاحية")
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
        }

        if (activeMode == 0) {
            Button(
                onClick = { showManualDialog = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("✍️ إدخال يدوي - بالباركود أو رقم الصنف")
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "عدد الأصناف: ${list.filterIsInstance<RowItem.Item>().size}",
                    style = MaterialTheme.typography.titleMedium
                )
                if (inventoryList.isNotEmpty()) {
                    Text(
                        text = "المخزون: ${inventoryList.size} صنف",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF1B5E20)
                    )
                }
            }

            LazyColumn(modifier = Modifier.weight(1f)) {
                items(list, key = { it.id }) { row ->
                    when (row) {
                        is RowItem.Item -> {
                            val isDuplicate = row.barcode.trim() in duplicateBarcodes
                            var totalDrag by remember(row.id) { mutableFloatStateOf(0f) }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(if (isDuplicate) Color(0xFFFFEBEE) else Color.Transparent)
                                    .clickable { editItem = row }
                                    .pointerInput(row.id) {
                                        detectHorizontalDragGestures(
                                            onDragEnd = {
                                                if (totalDrag < -120f) {
                                                    list = list.filterNot { it.id == row.id }
                                                }
                                                totalDrag = 0f
                                            },
                                            onDragCancel = { totalDrag = 0f },
                                            onHorizontalDrag = { _, dragAmount ->
                                                totalDrag += dragAmount
                                            }
                                        )
                                    }
                                    .padding(vertical = 8.dp, horizontal = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1.3f)) {
                                    Text(row.barcode, fontWeight = FontWeight.Medium)
                                    if (row.model.isNotBlank()) {
                                        Text("رقم: ${row.model}", fontSize = 11.sp, color = Color.Gray)
                                    }
                                }
                                Column(modifier = Modifier.weight(1.5f)) {
                                    Text(row.name)
                                    if (row.price.isNotBlank() || row.actualQty.isNotBlank()) {
                                        val meta = buildString {
                                            if (row.price.isNotBlank()) append("سعر: ${row.price}")
                                            if (row.price.isNotBlank() && row.actualQty.isNotBlank()) append(" • ")
                                            if (row.actualQty.isNotBlank()) append("رصيد: ${row.actualQty}")
                                        }
                                        Text(meta, fontSize = 11.sp, color = Color(0xFF1B5E20))
                                    }
                                }
                                Text(row.qty.toString(), modifier = Modifier.weight(0.5f))
                                Text(
                                    text = "🗑️",
                                    modifier = Modifier
                                        .clickable { list = list.filterNot { it.id == row.id } }
                                        .padding(horizontal = 4.dp)
                                )
                            }
                            HorizontalDivider()
                        }

                        is RowItem.Separator -> {
                            Text(
                                text = "--- ${row.branchName} ---",
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 6.dp)
                                    .background(Color(0xFFFFF3CD))
                                    .clickable { list = list.filterNot { it.id == row.id } }
                                    .padding(10.dp),
                                color = Color.Black
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Button(onClick = { showSeparatorDialog = true }) {
                    Text("--- فاصل فرع ---")
                }
                Button(
                    onClick = {
                        if (list.isEmpty()) {
                            Toast.makeText(context, "الورقة فارغة", Toast.LENGTH_SHORT).show()
                        } else {
                            savedSheets = saveCurrentSheet(context, activeSheetId, list)
                            val file = exportToExcel(context, list)
                            onSendEmail(file)
                        }
                    }
                ) {
                    Text("💾 حفظ + 📧 ارسال")
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = branchSearchInput,
                    onValueChange = { input ->
                        branchSearchInput = input
                        val exact = inventoryIndex.findExact(input)
                        if (exact != null) {
                            selectedBranchProduct = exact
                            searchSuggestions = emptyList()
                            lastNotFoundQuery = null
                        } else if (input.trim().length >= 2) {
                            searchSuggestions = inventoryIndex.searchMatches(input)
                        } else {
                            searchSuggestions = emptyList()
                        }
                    },
                    label = { Text("ابحث بالباركود أو رقم الصنف") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = {
                        val clean = branchSearchInput.trim()
                        if (clean.isNotEmpty()) {
                            val exact = inventoryIndex.findExact(clean)
                            if (exact != null) {
                                selectedBranchProduct = exact
                                searchSuggestions = emptyList()
                                lastNotFoundQuery = null
                            } else {
                                val matches = inventoryIndex.searchMatches(clean)
                                if (matches.size == 1) {
                                    selectedBranchProduct = matches.first()
                                    searchSuggestions = emptyList()
                                    lastNotFoundQuery = null
                                } else if (matches.isNotEmpty()) {
                                    selectedBranchProduct = null
                                    searchSuggestions = matches
                                    lastNotFoundQuery = null
                                } else {
                                    selectedBranchProduct = null
                                    searchSuggestions = emptyList()
                                    lastNotFoundQuery = clean
                                }
                            }
                        }
                    }
                ) {
                    Text("بحث")
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            if (inventoryList.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFFF5F5F5))
                        .padding(16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("لا توجد بيانات مخزون بعد", fontWeight = FontWeight.Bold)
                        Spacer(modifier = Modifier.height(8.dp))
                        Button(
                            onClick = {
                                scope.launch {
                                    isSyncing = true
                                    when (val res = syncInventoryFromCloud(context, ghOwner, ghRepo, force = true)) {
                                        is SyncDownloadResult.Updated -> {
                                            inventoryList = res.items
                                            Toast.makeText(context, "✅ تم جلب المخزون (${res.items.size} صنف)", Toast.LENGTH_SHORT).show()
                                        }
                                        SyncDownloadResult.NotFoundOnServer -> {
                                            Toast.makeText(context, "لم ينشر المشرف ملف المخزون بعد", Toast.LENGTH_LONG).show()
                                        }
                                        is SyncDownloadResult.Error -> {
                                            Toast.makeText(context, "خطأ: ${res.message}", Toast.LENGTH_LONG).show()
                                        }
                                        SyncDownloadResult.AlreadyUpToDate -> Unit
                                    }
                                    isSyncing = false
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF107C41))
                        ) {
                            Text("🔄 جلب المخزون من السحابة")
                        }
                    }
                }
            } else {
                LazyColumn(modifier = Modifier.weight(1f)) {
                    if (lastNotFoundQuery != null) {
                        item {
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 6.dp),
                                colors = CardDefaults.cardColors(containerColor = Color(0xFFFFEBEE))
                            ) {
                                Text(
                                    text = "لم يتم العثور على ($lastNotFoundQuery) في ملف المخزون",
                                    modifier = Modifier.padding(14.dp),
                                    color = Color(0xFFB71C1C),
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    if (searchSuggestions.isNotEmpty() && selectedBranchProduct == null) {
                        item {
                            Text(
                                text = "نتائج مطابقة (${searchSuggestions.size}) - اضغط لعرض التفاصيل:",
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(bottom = 6.dp)
                            )
                        }
                        items(searchSuggestions) { item ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        selectedBranchProduct = item
                                        searchSuggestions = emptyList()
                                    }
                                    .padding(vertical = 8.dp, horizontal = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(item.name, fontWeight = FontWeight.Medium)
                                    Text("رقم: ${item.itemNumber} • باركود: ${item.barcode}", fontSize = 12.sp, color = Color.Gray)
                                }
                                Text(item.sellingPrice, fontWeight = FontWeight.Bold, color = Color(0xFF107C41))
                            }
                            HorizontalDivider()
                        }
                    }

                    selectedBranchProduct?.let { product ->
                        item {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(containerColor = Color(0xFFF1F8E9))
                            ) {
                                Column(modifier = Modifier.padding(14.dp)) {
                                    Text(
                                        text = product.name.ifBlank { "بدون اسم" },
                                        style = MaterialTheme.typography.titleLarge,
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFF1B5E20)
                                    )
                                    Text(
                                        text = "رقم الصنف: ${product.itemNumber.ifBlank { "-" }}  •  الباركود: ${product.barcode}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = Color.DarkGray
                                    )
                                    if (product.supplier.isNotBlank() || product.unit.isNotBlank()) {
                                        Text(
                                            text = buildString {
                                                if (product.unit.isNotBlank()) append("العبوة: ${product.unit}")
                                                if (product.packSize.isNotBlank()) append(" (شد ${product.packSize})")
                                                if (product.supplier.isNotBlank()) append(" • ${product.supplier}")
                                            },
                                            fontSize = 12.sp,
                                            color = Color.Gray
                                        )
                                    }

                                    Spacer(modifier = Modifier.height(8.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = "سعر البيع: ${product.sellingPrice.ifBlank { "-" }}",
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xFF0D47A1)
                                        )
                                        Text(
                                            text = "التكلفة: ${product.cost.ifBlank { "-" }}",
                                            fontWeight = FontWeight.Medium,
                                            color = Color.DarkGray
                                        )
                                    }

                                    Spacer(modifier = Modifier.height(10.dp))
                                    HorizontalDivider()
                                    Spacer(modifier = Modifier.height(8.dp))

                                    Text(
                                        text = "الأرصدة في الفروع:",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 15.sp
                                    )
                                    Spacer(modifier = Modifier.height(6.dp))

                                    product.branches.forEach { b ->
                                        val balNum = b.balance.toDoubleOrNull() ?: 0.0
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 3.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(Color.White)
                                                .padding(horizontal = 12.dp, vertical = 8.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = b.branchName,
                                                fontWeight = FontWeight.Medium,
                                                modifier = Modifier.weight(1f)
                                            )
                                            Column(horizontalAlignment = Alignment.End) {
                                                Text(
                                                    text = "رصيد: ${b.balance}",
                                                    fontWeight = FontWeight.Bold,
                                                    color = if (balNum > 0) Color(0xFF107C41) else Color(0xFFB71C1C)
                                                )
                                                if (b.received.isNotBlank() && b.received != "0") {
                                                    Text(
                                                        text = "مستلم: ${b.received}",
                                                        fontSize = 11.sp,
                                                        color = Color.Gray
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    if (product.totalBalance.isNotBlank() || product.totalReceived.isNotBlank()) {
                                        Spacer(modifier = Modifier.height(10.dp))
                                        HorizontalDivider()
                                        Spacer(modifier = Modifier.height(8.dp))
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text(
                                                text = "إجمالي الرصيد: ${product.totalBalance.ifBlank { "-" }}",
                                                fontWeight = FontWeight.Bold,
                                                color = Color(0xFF1B5E20)
                                            )
                                            if (product.totalReceived.isNotBlank()) {
                                                Text(
                                                    text = "إجمالي المستلم: ${product.totalReceived}",
                                                    fontWeight = FontWeight.Medium,
                                                    color = Color.DarkGray
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (selectedBranchProduct == null && searchSuggestions.isEmpty() && lastNotFoundQuery == null) {
                        item {
                            Text(
                                text = "المخزون المحفوظ: ${inventoryList.size} صنف — صوّر الباركود بالكاميرا أو ابحث برقم الصنف أو الباركود بالأعلى.",
                                modifier = Modifier.padding(12.dp),
                                color = Color.Gray
                            )
                        }
                    }
                }
            }
        }
    }

    // Admin Passcode Verification Dialog
    pendingAdminAction?.let { action ->
        var enteredPin by remember { mutableStateOf("") }
        var pinError by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { pendingAdminAction = null },
            title = { Text("🔒 صلاحية المشرف") },
            text = {
                Column {
                    Text(
                        text = "أدخل رمز المشرف للمتابعة (الافتراضي لأول مرة: 1234):",
                        fontSize = 13.sp,
                        color = Color.Gray
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = enteredPin,
                        onValueChange = {
                            enteredPin = it
                            pinError = false
                        },
                        label = { Text("رمز المشرف") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        isError = pinError,
                        singleLine = true
                    )
                    if (pinError) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text("❌ رمز المشرف غير صحيح", color = Color(0xFFB71C1C), fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (enteredPin.trim() == adminPin) {
                            pendingAdminAction = null
                            when (action) {
                                AdminAction.OPEN_SETTINGS -> showSyncSettingsDialog = true
                                AdminAction.PUBLISH_CLOUD -> {
                                    if (ghToken.isBlank()) {
                                        showSyncSettingsDialog = true
                                        Toast.makeText(context, "أدخل رمز النشر (GitHub Token) أولاً", Toast.LENGTH_LONG).show()
                                    } else {
                                        cloudPublishLauncher.launch(
                                            arrayOf(
                                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                                "*/*"
                                            )
                                        )
                                    }
                                }
                            }
                        } else {
                            pinError = true
                        }
                    }
                ) {
                    Text("دخول")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingAdminAction = null }) {
                    Text("إلغاء")
                }
            }
        )
    }

    if (showSyncSettingsDialog) {
        var tempOwner by remember { mutableStateOf(ghOwner) }
        var tempRepo by remember { mutableStateOf(ghRepo) }
        var tempToken by remember { mutableStateOf(ghToken) }
        var tempPin by remember { mutableStateOf(adminPin) }

        AlertDialog(
            onDismissRequest = { showSyncSettingsDialog = false },
            title = { Text("إعدادات المزامنة (المشرف)") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        text = "هذه الإعدادات تُضبط في جوال المشرف فقط:",
                        fontSize = 12.sp,
                        color = Color.Gray
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = tempPin,
                        onValueChange = { tempPin = it },
                        label = { Text("تغيير رمز المشرف") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = tempOwner,
                        onValueChange = { tempOwner = it },
                        label = { Text("اسم حساب GitHub") },
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = tempRepo,
                        onValueChange = { tempRepo = it },
                        label = { Text("اسم المستودع") },
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = tempToken,
                        onValueChange = { tempToken = it },
                        label = { Text("رمز النشر (GitHub Token)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        ghOwner = tempOwner.trim().ifEmpty { DEFAULT_GH_OWNER }
                        ghRepo = tempRepo.trim().ifEmpty { DEFAULT_GH_REPO }
                        ghToken = tempToken.trim()
                        adminPin = tempPin.trim().ifEmpty { DEFAULT_ADMIN_PIN }
                        prefs.edit()
                            .putString(KEY_GH_OWNER, ghOwner)
                            .putString(KEY_GH_REPO, ghRepo)
                            .putString(KEY_GH_TOKEN, ghToken)
                            .putString(KEY_ADMIN_PIN, adminPin)
                            .apply()
                        showSyncSettingsDialog = false
                        Toast.makeText(context, "تم حفظ إعدادات المشرف", Toast.LENGTH_SHORT).show()
                    }
                ) {
                    Text("حفظ")
                }
            },
            dismissButton = {
                TextButton(onClick = { showSyncSettingsDialog = false }) {
                    Text("إلغاء")
                }
            }
        )
    }

    if (showSavedSheetsDialog) {
        val timeFormat = remember { SimpleDateFormat("hh:mm a", Locale("ar")) }
        AlertDialog(
            onDismissRequest = { showSavedSheetsDialog = false },
            title = { Text("الأوراق المحفوظة (آخر 24 ساعة)") },
            text = {
                if (savedSheets.isEmpty()) {
                    Text("لا توجد أوراق محفوظة خلال آخر 24 ساعة.")
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                        items(savedSheets, key = { it.id }) { sheet ->
                            val itemCount = sheet.rows.filterIsInstance<RowItem.Item>().size
                            val firstBranch = sheet.rows.filterIsInstance<RowItem.Separator>().firstOrNull()?.branchName
                            val hoursPassed = ((System.currentTimeMillis() - sheet.updatedAt) / (60 * 60 * 1000)).toInt()
                            val hoursLeft = (24 - hoursPassed).coerceAtLeast(1)
                            val isCurrent = sheet.id == activeSheetId
                            val label = buildString {
                                if (!firstBranch.isNullOrBlank()) append("$firstBranch • ")
                                append("$itemCount صنف")
                                if (isCurrent) append(" (الحالية)")
                            }
                            val subLabel = "الساعة ${timeFormat.format(Date(sheet.updatedAt))} • تُحذف خلال $hoursLeft س"

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        activeSheetId = sheet.id
                                        list = sheet.rows
                                        activeMode = 0
                                        showSavedSheetsDialog = false
                                    }
                                    .background(if (isCurrent) Color(0xFFE8F5E9) else Color.Transparent)
                                    .padding(vertical = 10.dp, horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(label, style = MaterialTheme.typography.bodyLarge)
                                    Text(subLabel, style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                                }
                                Text(
                                    text = "🗑️",
                                    modifier = Modifier
                                        .clickable {
                                            val updated = savedSheets.filterNot { it.id == sheet.id }
                                            savedSheets = updated
                                            persistSheets(context, updated, activeSheetId)
                                            if (sheet.id == activeSheetId) {
                                                activeSheetId = UUID.randomUUID().toString()
                                                list = emptyList()
                                            }
                                        }
                                        .padding(horizontal = 8.dp)
                                )
                            }
                            HorizontalDivider()
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSavedSheetsDialog = false }) {
                    Text("إغلاق")
                }
            }
        )
    }

    if (showQtyDialog) {
        AlertDialog(
            onDismissRequest = { showQtyDialog = false },
            title = { Text("باركود: $scannedBarcode") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    if (foundInCatalog) {
                        Text(
                            text = "✅ موجود في المخزون",
                            color = Color(0xFF1B5E20),
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(bottom = 6.dp)
                        )
                        if (modelInput.isNotBlank()) Text("رقم الصنف: $modelInput", fontSize = 13.sp)
                        if (actualQtyInput.isNotBlank()) Text("إجمالي الرصيد: $actualQtyInput", fontSize = 13.sp)
                        if (priceInput.isNotBlank()) Text("سعر البيع: $priceInput", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { nameInput = it },
                        label = { Text("اسم الصنف") },
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = qtyInput,
                        onValueChange = { qtyInput = it },
                        label = { Text("كمية التحويل") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        list = list + RowItem.Item(
                            barcode = scannedBarcode,
                            model = modelInput.trim(),
                            name = nameInput.trim(),
                            actualQty = actualQtyInput.trim(),
                            cost = costInput.trim(),
                            price = priceInput.trim(),
                            qty = qtyInput.toIntOrNull() ?: 1
                        )
                        qtyInput = ""
                        nameInput = ""
                        modelInput = ""
                        actualQtyInput = ""
                        costInput = ""
                        priceInput = ""
                        foundInCatalog = false
                        showQtyDialog = false
                    }
                ) {
                    Text("تم - مسح اللي بعده")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        qtyInput = ""
                        nameInput = ""
                        modelInput = ""
                        actualQtyInput = ""
                        costInput = ""
                        priceInput = ""
                        foundInCatalog = false
                        showQtyDialog = false
                    }
                ) {
                    Text("إلغاء")
                }
            }
        )
    }

    if (showManualDialog) {
        var mQuery by remember { mutableStateOf("") }
        var mBarcode by remember { mutableStateOf("") }
        var mModel by remember { mutableStateOf("") }
        var mName by remember { mutableStateOf("") }
        var mActualQty by remember { mutableStateOf("") }
        var mCost by remember { mutableStateOf("") }
        var mPrice by remember { mutableStateOf("") }
        var mQty by remember { mutableStateOf("") }
        var mFound by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { showManualDialog = false },
            title = { Text("إدخال يدوي (باركود أو رقم الصنف)") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    OutlinedTextField(
                        value = mQuery,
                        onValueChange = { input ->
                            mQuery = input
                            mBarcode = input.trim()
                            val match = inventoryIndex.findExact(input)
                            if (match != null) {
                                mFound = true
                                mBarcode = match.barcode.ifBlank { input.trim() }
                                mModel = match.itemNumber
                                mName = match.name
                                mActualQty = match.totalBalance
                                mCost = match.cost
                                mPrice = match.sellingPrice
                            } else {
                                mFound = false
                            }
                        },
                        label = { Text("الباركود أو رقم الصنف") },
                        singleLine = true
                    )
                    if (mFound) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text("✅ موجود في المخزون", color = Color(0xFF1B5E20), fontWeight = FontWeight.Bold)
                        if (mModel.isNotBlank()) Text("رقم الصنف: $mModel", fontSize = 13.sp)
                        if (mActualQty.isNotBlank()) Text("إجمالي الرصيد: $mActualQty", fontSize = 13.sp)
                        if (mPrice.isNotBlank()) Text("سعر البيع: $mPrice", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = mName,
                        onValueChange = { mName = it },
                        label = { Text("اسم الصنف") },
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = mQty,
                        onValueChange = { mQty = it },
                        label = { Text("كمية التحويل") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        list = list + RowItem.Item(
                            barcode = mBarcode.trim(),
                            model = mModel.trim(),
                            name = mName.trim(),
                            actualQty = mActualQty.trim(),
                            cost = mCost.trim(),
                            price = mPrice.trim(),
                            qty = mQty.toIntOrNull() ?: 1
                        )
                        showManualDialog = false
                    }
                ) {
                    Text("إضافة")
                }
            },
            dismissButton = {
                TextButton(onClick = { showManualDialog = false }) {
                    Text("إلغاء")
                }
            }
        )
    }

    if (showSeparatorDialog) {
        var bName by remember { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { showSeparatorDialog = false },
            title = { Text("فاصل فرع") },
            text = {
                OutlinedTextField(
                    value = bName,
                    onValueChange = { bName = it },
                    label = { Text("اسم الفرع - مثال: فرع مكة") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        list = list + RowItem.Separator(
                            branchName = bName.trim().ifEmpty { "فرع" }
                        )
                        showSeparatorDialog = false
                    }
                ) {
                    Text("إضافة فاصل")
                }
            },
            dismissButton = {
                TextButton(onClick = { showSeparatorDialog = false }) {
                    Text("إلغاء")
                }
            }
        )
    }

    editItem?.let { item ->
        var eBarcode by remember(item.id) { mutableStateOf(item.barcode) }
        var eModel by remember(item.id) { mutableStateOf(item.model) }
        var eName by remember(item.id) { mutableStateOf(item.name) }
        var eActualQty by remember(item.id) { mutableStateOf(item.actualQty) }
        var eCost by remember(item.id) { mutableStateOf(item.cost) }
        var ePrice by remember(item.id) { mutableStateOf(item.price) }
        var eQty by remember(item.id) { mutableStateOf(item.qty.toString()) }

        AlertDialog(
            onDismissRequest = { editItem = null },
            title = { Text("تعديل صنف") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    OutlinedTextField(
                        value = eBarcode,
                        onValueChange = { eBarcode = it },
                        label = { Text("الباركود") },
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = eModel,
                        onValueChange = { eModel = it },
                        label = { Text("رقم الصنف") },
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = eName,
                        onValueChange = { eName = it },
                        label = { Text("اسم الصنف") },
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = eActualQty,
                        onValueChange = { eActualQty = it },
                        label = { Text("إجمالي الرصيد") },
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = eCost,
                        onValueChange = { eCost = it },
                        label = { Text("التكلفة") },
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = ePrice,
                        onValueChange = { ePrice = it },
                        label = { Text("سعر البيع") },
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = eQty,
                        onValueChange = { eQty = it },
                        label = { Text("كمية التحويل") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val updated = item.copy(
                                barcode = eBarcode.trim(),
                                model = eModel.trim(),
                                name = eName.trim(),
                                actualQty = eActualQty.trim(),
                                cost = eCost.trim(),
                                price = ePrice.trim(),
                                qty = eQty.toIntOrNull() ?: item.qty
                            )
                            list = list.map { if (it.id == item.id) updated else it }
                            editItem = null
                        }
                    ) {
                        Text("حفظ التعديل")
                    }
                    Button(
                        onClick = {
                            list = list.filterNot { it.id == item.id }
                            editItem = null
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color.Red)
                    ) {
                        Text("حذف")
                    }
                }
            }
        )
    }
}

@OptIn(ExperimentalGetImage::class)
@Composable
fun BarcodeCameraPreview(
    isScanningEnabled: Boolean,
    torchEnabled: Boolean,
    onBarcodeDetected: (String) -> Unit
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnDetected by rememberUpdatedState(onBarcodeDetected)
    val scanningEnabledState by rememberUpdatedState(isScanningEnabled)
    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
    val barcodeScanner = remember { BarcodeScanning.getClient() }
    var cameraControlRef by remember { mutableStateOf<Camera?>(null) }
    var cameraProviderRef by remember { mutableStateOf<ProcessCameraProvider?>(null) }

    LaunchedEffect(torchEnabled, cameraControlRef) {
        cameraControlRef?.cameraControl?.enableTorch(torchEnabled)
    }

    DisposableEffect(Unit) {
        onDispose {
            cameraProviderRef?.unbindAll()
            cameraExecutor.shutdown()
            barcodeScanner.close()
        }
    }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            val previewView = PreviewView(ctx).apply {
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            }
            val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)

            cameraProviderFuture.addListener({
                val cameraProvider = cameraProviderFuture.get()
                cameraProviderRef = cameraProvider
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }

                val imageAnalyzer = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { analysis ->
                        analysis.setAnalyzer(cameraExecutor) { imageProxy ->
                            val mediaImage = imageProxy.image
                            if (mediaImage != null && scanningEnabledState) {
                                val image = InputImage.fromMediaImage(
                                    mediaImage,
                                    imageProxy.imageInfo.rotationDegrees
                                )
                                barcodeScanner.process(image)
                                    .addOnSuccessListener { barcodes ->
                                        val firstValue = barcodes.firstOrNull()?.rawValue
                                        if (!firstValue.isNullOrBlank() && scanningEnabledState) {
                                            ContextCompat.getMainExecutor(ctx).execute {
                                                currentOnDetected(firstValue)
                                            }
                                        }
                                    }
                                    .addOnCompleteListener {
                                        imageProxy.close()
                                    }
                            } else {
                                imageProxy.close()
                            }
                        }
                    }

                try {
                    cameraProvider.unbindAll()
                    cameraControlRef = cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        imageAnalyzer
                    )
                } catch (_: Exception) {
                }
            }, ContextCompat.getMainExecutor(ctx))

            previewView
        }
    )
}

private fun escapeXml(value: String): String {
    return value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}

private fun inlineStrCell(ref: String, value: String): String {
    return """<c r="$ref" t="inlineStr"><is><t>${escapeXml(value)}</t></is></c>"""
}

private fun numberCell(ref: String, value: Int): String {
    return """<c r="$ref" t="n"><v>$value</v></c>"""
}

private fun numericOrTextCell(ref: String, value: String): String {
    val trimmed = value.trim()
    val asDouble = trimmed.toDoubleOrNull()
    return if (asDouble != null && (!trimmed.startsWith("0") || trimmed == "0")) {
        """<c r="$ref" t="n"><v>$trimmed</v></c>"""
    } else {
        inlineStrCell(ref, trimmed)
    }
}

fun exportToExcel(context: Context, rows: List<RowItem>): File {
    val sheetRows = StringBuilder()

    sheetRows.append("""<row r="1">""")
    sheetRows.append(inlineStrCell("A1", "الباركود"))
    sheetRows.append(inlineStrCell("B1", "رقم الصنف"))
    sheetRows.append(inlineStrCell("C1", "اسم الصنف"))
    sheetRows.append(inlineStrCell("D1", "الرصيد الإجمالي"))
    sheetRows.append(inlineStrCell("E1", "التكلفة"))
    sheetRows.append(inlineStrCell("F1", "سعر البيع"))
    sheetRows.append(inlineStrCell("G1", "كمية التحويل"))
    sheetRows.append("</row>")

    rows.forEachIndexed { index, row ->
        val r = index + 2
        sheetRows.append("""<row r="$r">""")
        when (row) {
            is RowItem.Item -> {
                sheetRows.append(inlineStrCell("A$r", row.barcode))
                sheetRows.append(inlineStrCell("B$r", row.model))
                sheetRows.append(inlineStrCell("C$r", row.name))
                sheetRows.append(numericOrTextCell("D$r", row.actualQty))
                sheetRows.append(numericOrTextCell("E$r", row.cost))
                sheetRows.append(numericOrTextCell("F$r", row.price))
                sheetRows.append(numberCell("G$r", row.qty))
            }
            is RowItem.Separator -> {
                sheetRows.append(inlineStrCell("A$r", ""))
                sheetRows.append(inlineStrCell("B$r", ""))
                sheetRows.append(inlineStrCell("C$r", "--- ${row.branchName} ---"))
                sheetRows.append(inlineStrCell("D$r", ""))
                sheetRows.append(inlineStrCell("E$r", ""))
                sheetRows.append(inlineStrCell("F$r", ""))
                sheetRows.append(inlineStrCell("G$r", ""))
            }
        }
        sheetRows.append("</row>")
    }

    val sheetXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
  <sheetViews>
    <sheetView rightToLeft="1" workbookViewId="0"/>
  </sheetViews>
  <cols>
    <col min="1" max="1" width="20" customWidth="1"/>
    <col min="2" max="2" width="16" customWidth="1"/>
    <col min="3" max="3" width="28" customWidth="1"/>
    <col min="4" max="4" width="14" customWidth="1"/>
    <col min="5" max="5" width="12" customWidth="1"/>
    <col min="6" max="6" width="12" customWidth="1"/>
    <col min="7" max="7" width="14" customWidth="1"/>
  </cols>
  <sheetData>$sheetRows</sheetData>
</worksheet>"""

    val contentTypesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
  <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
</Types>"""

    val relsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>"""

    val workbookRelsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
</Relationships>"""

    val workbookXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
  <sheets>
    <sheet name="ورقة التحويل" sheetId="1" r:id="rId1"/>
  </sheets>
</workbook>"""

    val file = File(context.cacheDir, "transfer.xlsx")
    ZipOutputStream(BufferedOutputStream(FileOutputStream(file))).use { zip ->
        fun putEntry(name: String, content: String) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(content.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        putEntry("[Content_Types].xml", contentTypesXml)
        putEntry("_rels/.rels", relsXml)
        putEntry("xl/_rels/workbook.xml.rels", workbookRelsXml)
        putEntry("xl/workbook.xml", workbookXml)
        putEntry("xl/worksheets/sheet1.xml", sheetXml)
    }
    return file
}
