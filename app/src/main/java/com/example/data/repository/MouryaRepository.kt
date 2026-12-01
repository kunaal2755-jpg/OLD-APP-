package com.example.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.example.data.local.AppDatabase
import com.example.data.model.Customer
import com.example.data.model.OrderEntity
import com.example.data.model.OrderItemEntity
import com.example.data.model.OrderWithItems
import com.example.data.model.RecycleBinItem
import com.example.data.model.ShopSettings
import com.example.data.model.SizePricing
import com.example.data.model.StaffAttendance
import com.example.data.model.StaffMember
import com.example.data.model.StaffPayment
import com.example.data.model.TileProduct
import com.example.util.BackupRestoreHelper
import com.example.util.TelegramNotifier
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

class MouryaRepository(val database: AppDatabase) {

    private val settingsDao = database.shopSettingsDao()
    private val sizePricingDao = database.sizePricingDao()
    private val tileLocationDao = database.tileLocationDao()
    private val productDao = database.tileProductDao()
    private val customerDao = database.customerDao()
    private val orderDao = database.orderDao()
    private val orderItemDao = database.orderItemDao()
    private val orderDeliveryDao = database.orderDeliveryDao()
    private val orderReturnExchangeDao = database.orderReturnExchangeDao()
    private val stockMovementDao = database.stockMovementDao()
    private val clientLicenseDao = database.clientLicenseDao()
    val appUserDao = database.appUserDao()
    val recycleBinDao = database.recycleBinDao()
    private val staffDao = database.staffDao()
    val adminGlobalConfigDao = database.adminGlobalConfigDao()

    val adminGlobalConfig: Flow<com.example.data.model.AdminGlobalConfig?> = adminGlobalConfigDao.getConfig()

    suspend fun saveAdminGlobalConfig(context: Context, config: com.example.data.model.AdminGlobalConfig): Boolean {
        adminGlobalConfigDao.saveConfig(config)
        com.example.util.PermanentVaultHelper.saveAdminConfig(context, config)
        return com.example.util.PermanentVaultHelper.publishCloudAdminConfig(config)
    }

    val stockMovements: Flow<List<com.example.data.model.StockMovement>> = stockMovementDao.getRecentMovements()

    suspend fun recordMovement(title: String, desc: String, changeDisplay: String, isPositive: Boolean) {
        stockMovementDao.insert(
            com.example.data.model.StockMovement(
                title = title,
                description = desc,
                changeDisplay = changeDisplay,
                isPositive = isPositive
            )
        )
    }

    // ------------------------------------------------------------------------
    // Shop Settings
    // ------------------------------------------------------------------------
    val shopSettings: Flow<ShopSettings> = settingsDao.getSettings().map { it ?: ShopSettings() }

    suspend fun getCurrentShopSettings(): ShopSettings {
        return settingsDao.getSettingsSync() ?: ShopSettings()
    }

    suspend fun saveSettings(settings: ShopSettings) {
        settingsDao.saveSettings(settings)
    }

    // ------------------------------------------------------------------------
    // Size Pricing Rules
    // ------------------------------------------------------------------------
    val allSizePricings: Flow<List<SizePricing>> = sizePricingDao.getAllPricings()

    suspend fun saveSizePricing(sizeName: String, pricePerBox: Double, piecesPerBox: Int = 0): Long {
        val clean = sizeName.trim()
        val normKey = com.example.util.PdfSizeDisplayConfig.normalizeSizeKey(clean)
        val existing = sizePricingDao.getAllPricingsSync().find {
            com.example.util.PdfSizeDisplayConfig.normalizeSizeKey(it.sizeName) == normKey
        } ?: sizePricingDao.getPricingForSize(clean)
        return if (existing != null) {
            sizePricingDao.update(existing.copy(sizeName = clean, defaultPricePerBox = pricePerBox, defaultPiecesPerBox = piecesPerBox))
            existing.id
        } else {
            sizePricingDao.insert(SizePricing(sizeName = clean, defaultPricePerBox = pricePerBox, defaultPiecesPerBox = piecesPerBox))
        }
    }

    suspend fun deleteSizePricing(id: Long) {
        sizePricingDao.deleteById(id)
    }

    suspend fun getPricingForSize(sizeName: String): Double? {
        val normKey = com.example.util.PdfSizeDisplayConfig.normalizeSizeKey(sizeName.trim())
        return sizePricingDao.getAllPricingsSync().find {
            com.example.util.PdfSizeDisplayConfig.normalizeSizeKey(it.sizeName) == normKey
        }?.defaultPricePerBox
    }

    suspend fun updateProductsOfSize(sizeName: String, newPrice: Double, newPiecesPerBox: Int): Int {
        val allProds = productDao.getAllProductsSync()
        val normKey = com.example.util.PdfSizeDisplayConfig.normalizeSizeKey(sizeName.trim())
        var count = 0
        allProds.filter { com.example.util.PdfSizeDisplayConfig.normalizeSizeKey(it.size) == normKey }.forEach { prod ->
            val updated = prod.copy(
                defaultSellingPrice = if (newPrice > 0) newPrice else prod.defaultSellingPrice,
                piecesPerBox = if (newPiecesPerBox > 0) newPiecesPerBox else prod.piecesPerBox
            )
            productDao.update(updated)
            count++
        }
        return count
    }

    // ------------------------------------------------------------------------
    // Tile Storage Locations (Settings -> Auto-Sync Rename Across All Tiles)
    // ------------------------------------------------------------------------
    val allTileLocations: Flow<List<com.example.data.model.TileLocation>> = tileLocationDao.getAllLocations()

    suspend fun ensureDefaultLocationsExist() {
        if (tileLocationDao.getAllLocationsSync().isEmpty()) {
            tileLocationDao.insert(com.example.data.model.TileLocation(name = "दुकान (Shop)"))
            tileLocationDao.insert(com.example.data.model.TileLocation(name = "गोदाम (Godown)"))
            tileLocationDao.insert(com.example.data.model.TileLocation(name = "वेयरहाउस (Warehouse)"))
        }
    }

    suspend fun addTileLocation(name: String): Result<Long> {
        val clean = name.trim()
        if (clean.isBlank()) return Result.failure(IllegalArgumentException("लोकेशन का नाम खाली नहीं हो सकता!"))
        val existing = tileLocationDao.getByName(clean)
        if (existing != null) {
            return Result.failure(IllegalArgumentException("'$clean' लोकेशन पहले से मौजूद है!"))
        }
        val id = tileLocationDao.insert(com.example.data.model.TileLocation(name = clean))
        return Result.success(id)
    }

    suspend fun renameTileLocation(id: Long, newName: String): Result<Int> {
        val cleanNew = newName.trim()
        if (cleanNew.isBlank()) return Result.failure(IllegalArgumentException("नया नाम खाली नहीं हो सकता!"))
        return try {
            database.withTransaction {
                val existing = tileLocationDao.getById(id)
                    ?: return@withTransaction Result.failure(IllegalStateException("लोकेशन नहीं मिली!"))
                val duplicate = tileLocationDao.getByName(cleanNew)
                if (duplicate != null && duplicate.id != id) {
                    return@withTransaction Result.failure(IllegalArgumentException("'$cleanNew' नाम की लोकेशन पहले से मौजूद है!"))
                }
                val oldName = existing.name
                tileLocationDao.update(existing.copy(name = cleanNew))
                val updatedTilesCount = productDao.renameLocationAcrossProducts(oldName, cleanNew)
                Result.success(updatedTilesCount)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteTileLocation(id: Long): Result<Int> {
        return try {
            database.withTransaction {
                val existing = tileLocationDao.getById(id)
                    ?: return@withTransaction Result.failure(IllegalStateException("लोकेशन नहीं मिली!"))
                tileLocationDao.deleteById(id)
                val clearedCount = productDao.clearLocationAcrossProducts(existing.name)
                Result.success(clearedCount)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ------------------------------------------------------------------------
    // Tile Products & Stock
    // ------------------------------------------------------------------------
    val allProducts: Flow<List<TileProduct>> = productDao.getAllProducts()

    suspend fun getProductById(id: Long): TileProduct? = productDao.getProductById(id)

    suspend fun addProduct(product: TileProduct): Result<Long> {
        val existing = productDao.getProductByCode(product.code.trim())
        if (existing != null) {
            return Result.failure(IllegalArgumentException("Tile code '${product.code}' already exists!"))
        }
        val id = productDao.insert(product.copy(code = product.code.trim()))
        return Result.success(id)
    }

    suspend fun updateProduct(product: TileProduct): Result<Unit> {
        val existing = productDao.getProductByCode(product.code.trim())
        if (existing != null && existing.id != product.id) {
            return Result.failure(IllegalArgumentException("Tile code '${product.code}' is used by another product!"))
        }
        productDao.update(product.copy(code = product.code.trim()))
        return Result.success(Unit)
    }

    suspend fun deleteProduct(id: Long): Result<Unit> {
        val prod = productDao.getProductById(id)
        if (prod != null) {
            val json = JSONObject().apply {
                put("id", prod.id)
                put("code", prod.code)
                put("name", prod.name)
                put("size", prod.size)
                put("photoUri", prod.photoUri ?: "")
                put("description", prod.description)
                put("piecesPerBox", prod.piecesPerBox)
                put("stockPieces", prod.stockPieces)
                put("defaultSellingPrice", prod.defaultSellingPrice)
                put("purchaseCost", prod.purchaseCost)
                put("createdAt", prod.createdAt)
            }.toString()

            recycleBinDao.insert(
                RecycleBinItem(
                    itemType = "PRODUCT",
                    originalId = id,
                    title = "टाइल्स: ${prod.name}",
                    subtitle = "कोड: ${prod.code} • ${prod.stockDisplay}",
                    payloadJson = json
                )
            )
        }
        productDao.deleteById(id)
        return Result.success(Unit)
    }

    suspend fun adjustDirectStock(productId: Long, newStockPieces: Int) {
        productDao.updateStock(productId, newStockPieces.coerceAtLeast(0))
    }

    // ------------------------------------------------------------------------
    // Customers
    // ------------------------------------------------------------------------
    val allCustomers: Flow<List<Customer>> = customerDao.getAllCustomers()

    suspend fun saveCustomer(customer: Customer): Long {
        return if (customer.id == 0L) {
            customerDao.insert(customer)
        } else {
            customerDao.update(customer)
            customer.id
        }
    }

    suspend fun deleteCustomer(id: Long) {
        val cust = customerDao.getCustomerById(id)
        if (cust != null) {
            val json = JSONObject().apply {
                put("id", cust.id)
                put("name", cust.name)
                put("phone", cust.phone)
                put("address", cust.address)
                put("notes", cust.notes)
                put("outstandingBalance", cust.outstandingBalance)
                put("createdAt", cust.createdAt)
            }.toString()

            recycleBinDao.insert(
                RecycleBinItem(
                    itemType = "CUSTOMER",
                    originalId = id,
                    title = "ग्राहक: ${cust.name}",
                    subtitle = "फोन: ${cust.phone} • बैलेंस: ₹${cust.outstandingBalance.toInt()}",
                    payloadJson = json
                )
            )
        }
        customerDao.deleteById(id)
    }

    // ------------------------------------------------------------------------
    // Orders & Transactions
    // ------------------------------------------------------------------------
    val allOrders: Flow<List<OrderEntity>> = orderDao.getAllOrders()

    fun getOrderWithItems(orderId: Long): Flow<OrderWithItems?> {
        return combine(
            allOrders,
            orderItemDao.getItemsForOrder(orderId)
        ) { orders, items ->
            val order = orders.find { it.id == orderId }
            if (order != null) OrderWithItems(order, items) else null
        }
    }

    suspend fun getOrderWithItemsSync(orderId: Long): OrderWithItems? {
        val order = orderDao.getOrderById(orderId) ?: return null
        val items = orderItemDao.getItemsForOrderSync(orderId)
        return OrderWithItems(order, items)
    }

    suspend fun createOrder(
        order: OrderEntity,
        items: List<OrderItemEntity>,
        isDeliveredImmediately: Boolean = true
    ): Result<Long> {
        return try {
            database.withTransaction {
                val isConfirmed = order.status == "CONFIRMED"

                if (isConfirmed) {
                    // Check stock only for real inventory tiles (skip manual & marble items with productId <= 0)
                    for (item in items) {
                        if (item.productId <= 0L || item.itemType != "TILE") continue
                        val product = productDao.getProductById(item.productId)
                            ?: return@withTransaction Result.failure(
                                IllegalStateException("Product '${item.tileName}' not found.")
                            )
                        val requiredPieces = item.totalPieces
                        if (product.stockPieces < requiredPieces) {
                            return@withTransaction Result.failure(
                                IllegalStateException(
                                    "Insufficient stock for ${product.name}! Available: ${product.stockDisplay}, Required: ${item.fullBoxes} Bx + ${item.loosePieces} Pcs"
                                )
                            )
                        }
                    }

                    // Deduct stock for real inventory tiles
                    for (item in items) {
                        if (item.productId <= 0L || item.itemType != "TILE") continue
                        val product = productDao.getProductById(item.productId) ?: continue
                        val newStock = product.stockPieces - item.totalPieces
                        productDao.updateStock(product.id, newStock)
                    }
                }

                val now = System.currentTimeMillis()
                val deliveryStatus = if (isDeliveredImmediately) "FULL_DELIVERED" else "NOT_DELIVERED"
                val orderToSave = order.copy(
                    confirmedAt = if (isConfirmed) now else order.confirmedAt,
                    deliveryStatus = deliveryStatus
                )

                val orderId = orderDao.insert(orderToSave)
                val itemsWithOrderId = items.map { item ->
                    item.copy(
                        orderId = orderId,
                        deliveredBoxes = if (isDeliveredImmediately) item.fullBoxes else 0,
                        deliveredPieces = if (isDeliveredImmediately) item.loosePieces else 0
                    )
                }
                orderItemDao.insertAll(itemsWithOrderId)

                if (isDeliveredImmediately) {
                    val insertedItems = orderItemDao.getItemsForOrderSync(orderId)
                    val initialLogs = insertedItems.map { item ->
                        com.example.data.model.OrderDeliveryLog(
                            orderId = orderId,
                            orderItemId = item.id,
                            tileCode = item.tileCode,
                            tileName = item.tileName,
                            tileSize = item.tileSize,
                            piecesPerBox = item.piecesPerBox,
                            boxesDelivered = item.fullBoxes,
                            piecesDelivered = item.loosePieces,
                            deliveredAt = now,
                            receiverName = order.customerName,
                            notes = "बिल बनाते समय पूरी डिलीवरी (Full Delivery at Billing)"
                        )
                    }
                    if (initialLogs.isNotEmpty()) {
                        orderDeliveryDao.insertAll(initialLogs)
                    }
                }

                Result.success(orderId)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ------------------------------------------------------------------------
    // Partial / Staged Tile Delivery Tracking (Booking -> Pickup Over Time)
    // ------------------------------------------------------------------------
    fun getDeliveriesForOrder(orderId: Long): Flow<List<com.example.data.model.OrderDeliveryLog>> =
        orderDeliveryDao.getDeliveriesForOrder(orderId)

    suspend fun getDeliveriesForOrderSync(orderId: Long): List<com.example.data.model.OrderDeliveryLog> =
        orderDeliveryDao.getDeliveriesForOrderSync(orderId)

    fun getReturnExchangeLogsForOrder(orderId: Long): Flow<List<com.example.data.model.OrderReturnExchangeLog>> =
        orderReturnExchangeDao.getForOrder(orderId)

    suspend fun getReturnExchangeLogsForOrderSync(orderId: Long): List<com.example.data.model.OrderReturnExchangeLog> =
        orderReturnExchangeDao.getForOrderSync(orderId)

    private suspend fun recomputeOrderDeliveryStatus(orderId: Long): String {
        val items = orderItemDao.getItemsForOrderSync(orderId)
        val newStatus = when {
            items.isEmpty() -> "FULL_DELIVERED"
            items.all { it.isFullyDelivered } -> "FULL_DELIVERED"
            items.all { it.deliveredTotalPieces <= 0 } -> "NOT_DELIVERED"
            else -> "PARTIAL_PENDING"
        }
        orderDao.updateDeliveryStatus(orderId, newStatus)
        return newStatus
    }

    /**
     * Records a new staged pickup for one or more tile items in an order.
     * entries = List of Triple(orderItemId, boxesTakenNow, loosePiecesTakenNow)
     */
    suspend fun recordPartialDelivery(
        orderId: Long,
        entries: List<Triple<Long, Int, Int>>,
        receiverName: String,
        notes: String,
        deliveredAt: Long = System.currentTimeMillis()
    ): Result<String> {
        return try {
            database.withTransaction {
                val validEntries = entries.filter { (_, b, p) -> b > 0 || p > 0 }
                if (validEntries.isEmpty()) {
                    return@withTransaction Result.failure(IllegalArgumentException("कृपया कम से कम 1 बॉक्स या पीस की मात्रा दर्ज करें!"))
                }

                for ((itemId, addBoxes, addPcs) in validEntries) {
                    val item = orderItemDao.getItemById(itemId)
                        ?: return@withTransaction Result.failure(IllegalStateException("ऑर्डर आइटम नहीं मिला!"))
                    val ppb = item.piecesPerBox.coerceAtLeast(1)
                    val addTotal = (addBoxes * ppb) + addPcs
                    if (addTotal <= 0) continue
                    if (addTotal > item.pendingTotalPieces) {
                        return@withTransaction Result.failure(
                            IllegalArgumentException("${item.tileName}: बाकी बची मात्रा (${item.pendingFullBoxes} Bx + ${item.pendingLoosePieces} Pcs) से अधिक डिलीवरी दर्ज नहीं की जा सकती!")
                        )
                    }

                    val newDeliveredTotal = item.deliveredTotalPieces + addTotal
                    val newDelBoxes = newDeliveredTotal / ppb
                    val newDelLoose = newDeliveredTotal % ppb
                    orderItemDao.updateDeliveredQty(item.id, newDelBoxes, newDelLoose)

                    orderDeliveryDao.insert(
                        com.example.data.model.OrderDeliveryLog(
                            orderId = orderId,
                            orderItemId = item.id,
                            tileCode = item.tileCode,
                            tileName = item.tileName,
                            tileSize = item.tileSize,
                            piecesPerBox = ppb,
                            boxesDelivered = addTotal / ppb,
                            piecesDelivered = addTotal % ppb,
                            deliveredAt = deliveredAt,
                            receiverName = receiverName.trim(),
                            notes = notes.trim()
                        )
                    )
                }

                val status = recomputeOrderDeliveryStatus(orderId)
                Result.success(status)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun markAllRemainingDelivered(
        orderId: Long,
        receiverName: String,
        notes: String
    ): Result<String> {
        return try {
            database.withTransaction {
                val items = orderItemDao.getItemsForOrderSync(orderId)
                val pendingEntries = items
                    .filter { !it.isFullyDelivered }
                    .map { Triple(it.id, it.pendingFullBoxes, it.pendingLoosePieces) }
                if (pendingEntries.isEmpty()) {
                    return@withTransaction Result.failure(IllegalStateException("सभी टाइल्स की डिलीवरी पहले ही पूरी हो चुकी है!"))
                }
                val now = System.currentTimeMillis()
                for (item in items) {
                    if (item.isFullyDelivered) continue
                    val ppb = item.piecesPerBox.coerceAtLeast(1)
                    val remBoxes = item.pendingFullBoxes
                    val remLoose = item.pendingLoosePieces
                    orderItemDao.updateDeliveredQty(item.id, item.fullBoxes, item.loosePieces)
                    orderDeliveryDao.insert(
                        com.example.data.model.OrderDeliveryLog(
                            orderId = orderId,
                            orderItemId = item.id,
                            tileCode = item.tileCode,
                            tileName = item.tileName,
                            tileSize = item.tileSize,
                            piecesPerBox = ppb,
                            boxesDelivered = remBoxes,
                            piecesDelivered = remLoose,
                            deliveredAt = now,
                            receiverName = receiverName.trim(),
                            notes = notes.trim().ifBlank { "शेष सभी टाइल्स की पूरी डिलीवरी" }
                        )
                    )
                }
                val status = recomputeOrderDeliveryStatus(orderId)
                Result.success(status)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteDeliveryLogEntry(logId: Long): Result<Unit> {
        return try {
            database.withTransaction {
                val log = orderDeliveryDao.getById(logId)
                    ?: return@withTransaction Result.failure(IllegalStateException("डिलीवरी रिकॉर्ड नहीं मिला!"))
                val items = orderItemDao.getItemsForOrderSync(log.orderId)
                val targetItem = items.find { it.id == log.orderItemId }
                    ?: items.find { it.tileCode.equals(log.tileCode, ignoreCase = true) }

                if (targetItem != null) {
                    val ppb = targetItem.piecesPerBox.coerceAtLeast(1)
                    val rollbackTotal = (targetItem.deliveredTotalPieces - log.totalPiecesDelivered).coerceAtLeast(0)
                    orderItemDao.updateDeliveredQty(targetItem.id, rollbackTotal / ppb, rollbackTotal % ppb)
                }
                orderDeliveryDao.deleteById(logId)
                recomputeOrderDeliveryStatus(log.orderId)
                Result.success(Unit)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun confirmPendingOrder(orderId: Long): Result<Unit> {
        return try {
            database.withTransaction {
                val order = orderDao.getOrderById(orderId)
                    ?: return@withTransaction Result.failure(IllegalStateException("Order not found."))
                if (order.status == "CONFIRMED") {
                    return@withTransaction Result.failure(IllegalStateException("Order is already confirmed."))
                }

                val items = orderItemDao.getItemsForOrderSync(orderId)

                // Validate stock (only real inventory tiles)
                for (item in items) {
                    if (item.productId <= 0L || item.itemType != "TILE") continue
                    val product = productDao.getProductById(item.productId)
                        ?: return@withTransaction Result.failure(
                            IllegalStateException("Product '${item.tileName}' not found.")
                        )
                    if (product.stockPieces < item.totalPieces) {
                        return@withTransaction Result.failure(
                            IllegalStateException(
                                "Insufficient stock for ${product.name}! Available: ${product.stockDisplay}, Required: ${item.fullBoxes} Bx + ${item.loosePieces} Pcs"
                            )
                        )
                    }
                }

                // Deduct stock
                for (item in items) {
                    if (item.productId <= 0L || item.itemType != "TILE") continue
                    val product = productDao.getProductById(item.productId) ?: continue
                    productDao.updateStock(product.id, product.stockPieces - item.totalPieces)
                }

                orderDao.updateStatus(orderId, "CONFIRMED", System.currentTimeMillis())
                Result.success(Unit)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateOrder(
        updatedOrder: OrderEntity,
        newItems: List<OrderItemEntity>
    ): Result<Unit> {
        return try {
            database.withTransaction {
                val oldOrder = orderDao.getOrderById(updatedOrder.id)
                    ?: return@withTransaction Result.failure(IllegalStateException("Order not found"))
                val oldItems = orderItemDao.getItemsForOrderSync(updatedOrder.id)

                val wasConfirmed = oldOrder.status == "CONFIRMED"
                val willBeConfirmed = updatedOrder.status == "CONFIRMED"

                if (wasConfirmed && !willBeConfirmed) {
                    // Revert old stock
                    for (item in oldItems) {
                        if (item.productId <= 0L || item.itemType != "TILE") continue
                        val product = productDao.getProductById(item.productId)
                        if (product != null) {
                            productDao.updateStock(product.id, product.stockPieces + item.totalPieces)
                        }
                    }
                } else if (wasConfirmed && willBeConfirmed) {
                    // Calculate deltas only for real inventory tiles
                    val oldPiecesMap = oldItems.filter { it.productId > 0L && it.itemType == "TILE" }
                        .groupBy { it.productId }.mapValues { entry -> entry.value.sumOf { it.totalPieces } }
                    val newPiecesMap = newItems.filter { it.productId > 0L && it.itemType == "TILE" }
                        .groupBy { it.productId }.mapValues { entry -> entry.value.sumOf { it.totalPieces } }

                    val allProductIds = (oldPiecesMap.keys + newPiecesMap.keys).distinct()

                    // Check stock sufficiency
                    for (pid in allProductIds) {
                        val oldP = oldPiecesMap[pid] ?: 0
                        val newP = newPiecesMap[pid] ?: 0
                        val delta = newP - oldP
                        if (delta > 0) {
                            val product = productDao.getProductById(pid)
                                ?: return@withTransaction Result.failure(IllegalStateException("Product not found"))
                            if (product.stockPieces < delta) {
                                return@withTransaction Result.failure(
                                    IllegalStateException("Insufficient stock for '${product.name}'!")
                                )
                            }
                        }
                    }

                    // Apply deltas
                    for (pid in allProductIds) {
                        val oldP = oldPiecesMap[pid] ?: 0
                        val newP = newPiecesMap[pid] ?: 0
                        val delta = newP - oldP
                        if (delta != 0) {
                            val product = productDao.getProductById(pid) ?: continue
                            productDao.updateStock(pid, product.stockPieces - delta)
                        }
                    }
                } else if (!wasConfirmed && willBeConfirmed) {
                    // Deduct all new pieces (inventory tiles only)
                    for (item in newItems) {
                        if (item.productId <= 0L || item.itemType != "TILE") continue
                        val product = productDao.getProductById(item.productId)
                            ?: return@withTransaction Result.failure(IllegalStateException("Product '${item.tileName}' not found"))
                        if (product.stockPieces < item.totalPieces) {
                            return@withTransaction Result.failure(
                                IllegalStateException("Insufficient stock for '${product.name}'!")
                            )
                        }
                    }
                    for (item in newItems) {
                        if (item.productId <= 0L || item.itemType != "TILE") continue
                        val product = productDao.getProductById(item.productId) ?: continue
                        productDao.updateStock(product.id, product.stockPieces - item.totalPieces)
                    }
                }

                // Preserve existing delivered quantities per product when editing order items
                val oldDeliveredByProduct = oldItems.associateBy { it.productId }
                val adjustedItems = newItems.map { item ->
                    val prev = oldDeliveredByProduct[item.productId]
                    val ppb = item.piecesPerBox.coerceAtLeast(1)
                    val prevDelPieces = prev?.deliveredTotalPieces ?: if (oldOrder.deliveryStatus == "FULL_DELIVERED") item.totalPieces else 0
                    val clamped = prevDelPieces.coerceIn(0, item.totalPieces)
                    item.copy(
                        orderId = updatedOrder.id,
                        deliveredBoxes = clamped / ppb,
                        deliveredPieces = clamped % ppb
                    )
                }

                // Update order and items
                orderDao.update(
                    updatedOrder.copy(
                        confirmedAt = if (willBeConfirmed && updatedOrder.confirmedAt == null) System.currentTimeMillis() else updatedOrder.confirmedAt
                    )
                )
                orderItemDao.deleteItemsForOrder(updatedOrder.id)
                orderItemDao.insertAll(adjustedItems)
                recomputeOrderDeliveryStatus(updatedOrder.id)

                Result.success(Unit)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun processTileReturn(
        orderId: Long,
        orderItemId: Long,
        returnBoxes: Int,
        returnLoose: Int,
        returnReason: String = ""
    ): Result<Unit> {
        return try {
            database.withTransaction {
                val order = orderDao.getOrderById(orderId)
                    ?: return@withTransaction Result.failure(IllegalStateException("Order not found."))
                val orderItem = orderItemDao.getItemById(orderItemId)
                    ?: return@withTransaction Result.failure(IllegalStateException("Item not found in order."))

                val piecesPerBox = if (orderItem.piecesPerBox > 0) orderItem.piecesPerBox else 1
                val returnedTotalPieces = (returnBoxes * piecesPerBox) + returnLoose

                if (returnedTotalPieces <= 0) {
                    return@withTransaction Result.failure(IllegalStateException("Return quantity must be greater than 0."))
                }

                if (returnedTotalPieces > orderItem.totalPieces) {
                    return@withTransaction Result.failure(
                        IllegalStateException("वापसी संख्या बेची गई मात्रा (${orderItem.fullBoxes} Bx + ${orderItem.loosePieces} Pcs) से अधिक नहीं हो सकती!")
                    )
                }

                // 1. Calculate return refund value
                val pieceRate = if (orderItem.piecesPerBox > 0) orderItem.pricePerBox / orderItem.piecesPerBox else 0.0
                val refundAmount = (returnBoxes * orderItem.pricePerBox) + (returnLoose * pieceRate)

                // 2. Restock tile in inventory if order was CONFIRMED
                if (order.status == "CONFIRMED" && orderItem.productId > 0) {
                    val prod = productDao.getProductById(orderItem.productId)
                    if (prod != null) {
                        productDao.updateStock(prod.id, prod.stockPieces + returnedTotalPieces)
                    }
                }

                // 3. Update or remove order item
                val remainingPieces = orderItem.totalPieces - returnedTotalPieces
                if (remainingPieces <= 0) {
                    // Entire item returned
                    orderItemDao.deleteById(orderItem.id)
                } else {
                    val newFullBoxes = remainingPieces / piecesPerBox
                    val newLoose = remainingPieces % piecesPerBox
                    val newLineTotal = (newFullBoxes * orderItem.pricePerBox) + (newLoose * pieceRate)
                    orderItemDao.update(
                        orderItem.copy(
                            fullBoxes = newFullBoxes,
                            loosePieces = newLoose,
                            lineTotal = newLineTotal
                        )
                    )
                }

                // 4. Update order financial totals
                val newSubtotal = (order.subtotal - refundAmount).coerceAtLeast(0.0)
                val newGrandTotal = (newSubtotal - order.discount).coerceAtLeast(0.0)
                // If paidAmount exceeds new grand total, excess can be refunded
                val newPaidAmount = order.paidAmount.coerceAtMost(newGrandTotal)
                val newBalance = (newGrandTotal - newPaidAmount).coerceAtLeast(0.0)

                val reasonSuffix = if (returnReason.isNotBlank()) " ($returnReason)" else ""
                val returnNote = "\n[वापसी / Return]: ${orderItem.tileName} $returnBoxes Bx + $returnLoose Pcs (Refund: -₹${refundAmount.toInt()})$reasonSuffix"
                val updatedNotes = (order.notes + returnNote).trim()

                // Append refund to payment history
                val updatedHistoryJson = try {
                    val arr = if (order.paymentHistoryJson.isNotBlank()) org.json.JSONArray(order.paymentHistoryJson) else org.json.JSONArray()
                    arr.put(org.json.JSONObject().apply {
                        put("amount", -refundAmount)
                        put("date", java.text.SimpleDateFormat("dd/MM/yyyy hh:mm a", java.util.Locale.ENGLISH).format(java.util.Date()))
                        put("mode", "TILE_RETURN_REFUND")
                        put("note", "टाइल वापसी समायोजन: ${orderItem.tileName} ($returnBoxes Bx, $returnLoose Pcs)$reasonSuffix")
                        put("balanceAfter", newBalance)
                    })
                    arr.toString()
                } catch (_: Exception) {
                    order.paymentHistoryJson
                }

                orderDao.update(
                    order.copy(
                        subtotal = newSubtotal,
                        grandTotal = newGrandTotal,
                        paidAmount = newPaidAmount,
                        balanceAmount = newBalance,
                        paymentHistoryJson = updatedHistoryJson,
                        notes = updatedNotes
                    )
                )

                Result.success(Unit)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteOrder(orderId: Long, restoreStock: Boolean): Result<Unit> {
        return try {
            database.withTransaction {
                val order = orderDao.getOrderById(orderId)
                    ?: return@withTransaction Result.failure(IllegalStateException("Order not found."))
                val items = orderItemDao.getItemsForOrderSync(orderId)

                // Archive to Recycle Bin before deleting
                val rootJson = JSONObject()
                val orderObj = JSONObject().apply {
                    put("id", order.id)
                    put("invoiceNumber", order.invoiceNumber)
                    put("customerId", order.customerId ?: -1L)
                    put("customerName", order.customerName)
                    put("customerPhone", order.customerPhone)
                    put("customerAddress", order.customerAddress)
                    put("status", order.status)
                    put("showPriceOnPdf", order.showPriceOnPdf)
                    put("subtotal", order.subtotal)
                    put("discount", order.discount)
                    put("grandTotal", order.grandTotal)
                    put("notes", order.notes)
                    put("createdAt", order.createdAt)
                    put("confirmedAt", order.confirmedAt ?: -1L)
                }
                rootJson.put("order", orderObj)

                val itemsArr = JSONArray()
                for (it in items) {
                    val itObj = JSONObject().apply {
                        put("id", it.id)
                        put("orderId", it.orderId)
                        put("productId", it.productId)
                        put("tileCode", it.tileCode)
                        put("tileName", it.tileName)
                        put("tileSize", it.tileSize)
                        put("piecesPerBox", it.piecesPerBox)
                        put("tilePhotoUri", it.tilePhotoUri ?: "")
                        put("fullBoxes", it.fullBoxes)
                        put("loosePieces", it.loosePieces)
                        put("pricePerBox", it.pricePerBox)
                        put("lineTotal", it.lineTotal)
                    }
                    itemsArr.put(itObj)
                }
                rootJson.put("items", itemsArr)

                recycleBinDao.insert(
                    RecycleBinItem(
                        itemType = "ORDER",
                        originalId = orderId,
                        title = "बिल #${order.invoiceNumber}",
                        subtitle = "${order.customerName} • ₹${order.grandTotal.toInt()} • ${order.status}",
                        payloadJson = rootJson.toString()
                    )
                )

                if (order.status == "CONFIRMED" && restoreStock) {
                    for (item in items) {
                        if (item.productId <= 0L || item.itemType != "TILE") continue
                        val product = productDao.getProductById(item.productId)
                        if (product != null) {
                            productDao.updateStock(product.id, product.stockPieces + item.totalPieces)
                        }
                    }
                }

                orderReturnExchangeDao.deleteForOrder(orderId)
                orderDeliveryDao.deleteForOrder(orderId)
                orderItemDao.deleteItemsForOrder(orderId)
                orderDao.deleteById(orderId)
                Result.success(Unit)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Complete Return / Exchange / Cash Refund / Hold Replacement workflow:
     * - outcomeType: "REFUND_CASH", "REFUND_BALANCE", "EXCHANGE_TILE", "EXCHANGE_OTHER"
     * - replacementDeliveryStatus: "TAKEN" (अभी ले गए) or "HOLD" (होल्ड / बाद में ले जाएंगे) or "NONE"
     */
    suspend fun processReturnOrExchange(
        orderId: Long,
        orderItemId: Long,
        returnBoxes: Int,
        returnLoose: Int,
        outcomeType: String,
        replacementProductId: Long? = null,
        replacementCustomName: String = "",
        replacementCustomSize: String = "",
        replacementBoxes: Int = 0,
        replacementLoose: Int = 0,
        replacementRatePerBox: Double = 0.0,
        replacementCustomTotal: Double = 0.0,
        replacementDeliveryStatus: String = "TAKEN",
        notes: String = ""
    ): Result<String> {
        return try {
            database.withTransaction {
                val order = orderDao.getOrderById(orderId)
                    ?: return@withTransaction Result.failure(IllegalStateException("ऑर्डर नहीं मिला।"))
                val orderItem = orderItemDao.getItemById(orderItemId)
                    ?: return@withTransaction Result.failure(IllegalStateException("ऑर्डर आइटम नहीं मिला।"))

                val ppb = orderItem.piecesPerBox.coerceAtLeast(1)
                val returnedTotalPieces = (returnBoxes * ppb) + returnLoose
                if (returnedTotalPieces <= 0) {
                    return@withTransaction Result.failure(IllegalArgumentException("कृपया वापसी की सही मात्रा दर्ज करें!"))
                }
                if (returnedTotalPieces > orderItem.totalPieces) {
                    return@withTransaction Result.failure(
                        IllegalArgumentException("वापसी संख्या बेची गई मात्रा (${orderItem.fullBoxes} Bx + ${orderItem.loosePieces} Pcs) से अधिक नहीं हो सकती!")
                    )
                }

                val pieceRate = if (orderItem.totalPieces > 0) orderItem.lineTotal / orderItem.totalPieces else 0.0
                val returnedAmount = (returnedTotalPieces * pieceRate).coerceAtLeast(0.0)

                // 1. Restore returned tile stock if CONFIRMED & inventory tile
                if (order.status == "CONFIRMED" && orderItem.productId > 0L && orderItem.itemType == "TILE") {
                    val prod = productDao.getProductById(orderItem.productId)
                    if (prod != null) {
                        productDao.updateStock(prod.id, prod.stockPieces + returnedTotalPieces)
                        stockMovementDao.insert(
                            com.example.data.model.StockMovement(
                                title = "${prod.size} (${prod.code})",
                                description = "टाइल वापसी • #${order.invoiceNumber}",
                                changeDisplay = "+$returnBoxes Bx" + if (returnLoose > 0) ", +$returnLoose Pcs" else "",
                                isPositive = true
                            )
                        )
                    }
                }

                // 2. Reduce or delete returned OrderItemEntity (and clamp delivered qty)
                val remainingPieces = orderItem.totalPieces - returnedTotalPieces
                if (remainingPieces <= 0) {
                    orderItemDao.deleteById(orderItem.id)
                } else {
                    val newBoxes = remainingPieces / ppb
                    val newLoose = remainingPieces % ppb
                    val newLineTotal = remainingPieces * pieceRate
                    val clampedDel = orderItem.deliveredTotalPieces.coerceAtMost(remainingPieces)
                    orderItemDao.update(
                        orderItem.copy(
                            fullBoxes = newBoxes,
                            loosePieces = newLoose,
                            lineTotal = newLineTotal,
                            deliveredBoxes = clampedDel / ppb,
                            deliveredPieces = clampedDel % ppb
                        )
                    )
                }

                // 3. Process Replacement if Exchange
                val now = System.currentTimeMillis()
                var repName = ""
                var repCode = ""
                var repSize = ""
                var repBoxes = 0
                var repLoose = 0
                var repAmount = 0.0
                var finalDelStatus = "NONE"

                if (outcomeType == "EXCHANGE_TILE") {
                    val repProduct = replacementProductId?.let { productDao.getProductById(it) }
                        ?: return@withTransaction Result.failure(IllegalArgumentException("कृपया बदले में दी जाने वाली दूसरी टाइल चुनें!"))
                    val repPpb = repProduct.piecesPerBox.coerceAtLeast(1)
                    val repTotalPieces = (replacementBoxes * repPpb) + replacementLoose
                    if (repTotalPieces <= 0) {
                        return@withTransaction Result.failure(IllegalArgumentException("कृपया बदली टाइल की मात्रा (बॉक्स/पीस) दर्ज करें!"))
                    }
                    if (order.status == "CONFIRMED" && repProduct.stockPieces < repTotalPieces) {
                        return@withTransaction Result.failure(
                            IllegalStateException("${repProduct.name} का स्टॉक कम है! उपलब्ध: ${repProduct.stockDisplay}")
                        )
                    }
                    val rate = if (replacementRatePerBox > 0.0) replacementRatePerBox else repProduct.defaultSellingPrice
                    repAmount = (replacementBoxes * rate) + (replacementLoose * (rate / repPpb))
                    repName = repProduct.name
                    repCode = repProduct.code
                    repSize = repProduct.size
                    repBoxes = replacementBoxes
                    repLoose = replacementLoose
                    finalDelStatus = if (replacementDeliveryStatus == "HOLD") "HOLD" else "TAKEN"

                    if (order.status == "CONFIRMED") {
                        productDao.updateStock(repProduct.id, repProduct.stockPieces - repTotalPieces)
                        stockMovementDao.insert(
                            com.example.data.model.StockMovement(
                                title = "${repProduct.size} (${repProduct.code})",
                                description = "बदली (Exchange ${if (finalDelStatus == "HOLD") "HOLD" else "TAKEN"}) • #${order.invoiceNumber}",
                                changeDisplay = "-$repBoxes Bx" + if (repLoose > 0) ", -$repLoose Pcs" else "",
                                isPositive = false
                            )
                        )
                    }

                    val newItemId = orderItemDao.insert(
                        OrderItemEntity(
                            orderId = orderId,
                            productId = repProduct.id,
                            tileCode = repProduct.code,
                            tileName = repProduct.name,
                            tileSize = repProduct.size,
                            piecesPerBox = repPpb,
                            tilePhotoUri = repProduct.photoUri,
                            fullBoxes = repBoxes,
                            loosePieces = repLoose,
                            pricePerBox = rate,
                            lineTotal = repAmount,
                            deliveredBoxes = if (finalDelStatus == "TAKEN") repBoxes else 0,
                            deliveredPieces = if (finalDelStatus == "TAKEN") repLoose else 0,
                            itemType = "TILE"
                        )
                    )
                    if (finalDelStatus == "TAKEN") {
                        orderDeliveryDao.insert(
                            com.example.data.model.OrderDeliveryLog(
                                orderId = orderId,
                                orderItemId = newItemId,
                                tileCode = repProduct.code,
                                tileName = repProduct.name,
                                tileSize = repProduct.size,
                                piecesPerBox = repPpb,
                                boxesDelivered = repBoxes,
                                piecesDelivered = repLoose,
                                deliveredAt = now,
                                receiverName = order.customerName,
                                notes = "बदली (Exchange) में तुरंत ले गए"
                            )
                        )
                    }
                } else if (outcomeType == "EXCHANGE_OTHER") {
                    if (replacementCustomName.isBlank()) {
                        return@withTransaction Result.failure(IllegalArgumentException("कृपया बदले में दिए गए सामान का नाम लिखें!"))
                    }
                    repName = replacementCustomName.trim()
                    repCode = "EXCH"
                    repSize = replacementCustomSize.trim().ifBlank { "Other" }
                    repBoxes = replacementBoxes.coerceAtLeast(1)
                    repLoose = 0
                    repAmount = replacementCustomTotal.coerceAtLeast(0.0)
                    finalDelStatus = if (replacementDeliveryStatus == "HOLD") "HOLD" else "TAKEN"

                    val newItemId = orderItemDao.insert(
                        OrderItemEntity(
                            orderId = orderId,
                            productId = -System.currentTimeMillis(),
                            tileCode = repCode,
                            tileName = repName,
                            tileSize = repSize,
                            piecesPerBox = 1,
                            tilePhotoUri = null,
                            fullBoxes = repBoxes,
                            loosePieces = 0,
                            pricePerBox = if (repBoxes > 0) repAmount / repBoxes else repAmount,
                            lineTotal = repAmount,
                            deliveredBoxes = if (finalDelStatus == "TAKEN") repBoxes else 0,
                            deliveredPieces = 0,
                            itemType = "MANUAL"
                        )
                    )
                    if (finalDelStatus == "TAKEN") {
                        orderDeliveryDao.insert(
                            com.example.data.model.OrderDeliveryLog(
                                orderId = orderId,
                                orderItemId = newItemId,
                                tileCode = repCode,
                                tileName = repName,
                                tileSize = repSize,
                                piecesPerBox = 1,
                                boxesDelivered = repBoxes,
                                piecesDelivered = 0,
                                deliveredAt = now,
                                receiverName = order.customerName,
                                notes = "बदली (Exchange) में अन्य सामान ले गए"
                            )
                        )
                    }
                }

                // 4. Recalculate Order Financials
                val netDiff = repAmount - returnedAmount // +ve: customer pays more, -ve: refund/credit
                val updatedItemsNow = orderItemDao.getItemsForOrderSync(orderId)
                val newSubtotal = updatedItemsNow.sumOf { it.lineTotal }.coerceAtLeast(0.0)
                val newGrandTotal = (newSubtotal - order.discount).coerceAtLeast(0.0)
                val newPaidAmount = when (outcomeType) {
                    "REFUND_CASH" -> (order.paidAmount - returnedAmount).coerceAtLeast(0.0)
                    else -> order.paidAmount.coerceAtMost(newGrandTotal)
                }
                val newBalance = (newGrandTotal - newPaidAmount).coerceAtLeast(0.0)

                val statusLabelHi = when (outcomeType) {
                    "REFUND_CASH" -> "पैसे नकद वापस (Cash Refund ₹${returnedAmount.toInt()})"
                    "REFUND_BALANCE" -> "बिल बकाया में घटाया (-₹${returnedAmount.toInt()})"
                    "EXCHANGE_TILE" -> "बदली टाइल: $repName ($repBoxes Bx" + (if (repLoose > 0) "+$repLoose Pcs" else "") + ") [${if (finalDelStatus == "HOLD") "होल्ड / बाकी" else "ले गए"}]"
                    else -> "बदली सामान: $repName (Qty: $repBoxes, ₹${repAmount.toInt()}) [${if (finalDelStatus == "HOLD") "होल्ड / बाकी" else "ले गए"}]"
                }
                val noteLine = "\n[वापसी/बदली]: ${orderItem.tileName} ($returnBoxes Bx" + (if (returnLoose > 0) "+$returnLoose Pcs" else "") + ") -> $statusLabelHi" +
                    if (notes.isNotBlank()) " • $notes" else ""

                val updatedHistoryJson = try {
                    val arr = if (order.paymentHistoryJson.isNotBlank()) JSONArray(order.paymentHistoryJson) else JSONArray()
                    arr.put(JSONObject().apply {
                        put("amount", if (outcomeType == "REFUND_CASH") -returnedAmount else netDiff)
                        put("date", java.text.SimpleDateFormat("dd/MM/yyyy hh:mm a", java.util.Locale.ENGLISH).format(java.util.Date(now)))
                        put("mode", outcomeType)
                        put("note", "$statusLabelHi" + if (notes.isNotBlank()) " ($notes)" else "")
                        put("balanceAfter", newBalance)
                    })
                    arr.toString()
                } catch (_: Exception) {
                    order.paymentHistoryJson
                }

                orderDao.update(
                    order.copy(
                        subtotal = newSubtotal,
                        grandTotal = newGrandTotal,
                        paidAmount = newPaidAmount,
                        balanceAmount = newBalance,
                        paymentHistoryJson = updatedHistoryJson,
                        notes = (order.notes + noteLine).trim()
                    )
                )

                // 5. Save dedicated Return/Exchange log record
                orderReturnExchangeDao.insert(
                    com.example.data.model.OrderReturnExchangeLog(
                        orderId = orderId,
                        returnedItemId = orderItem.id,
                        returnedTileCode = orderItem.tileCode,
                        returnedTileName = orderItem.tileName,
                        returnedTileSize = orderItem.tileSize,
                        returnedBoxes = returnBoxes,
                        returnedPieces = returnLoose,
                        returnedAmount = returnedAmount,
                        outcomeType = outcomeType,
                        replacementItemName = repName,
                        replacementTileCode = repCode,
                        replacementTileSize = repSize,
                        replacementBoxes = repBoxes,
                        replacementPieces = repLoose,
                        replacementAmount = repAmount,
                        replacementDeliveryStatus = finalDelStatus,
                        netAmountDifference = netDiff,
                        notes = notes.trim(),
                        createdAt = now
                    )
                )

                recomputeOrderDeliveryStatus(orderId)
                Result.success("✅ वापसी/बदली रिकॉर्ड सुरक्षित: $statusLabelHi")
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updatePdfPriceVisibility(orderId: Long, showPrice: Boolean) {
        orderDao.updateShowPriceOnPdf(orderId, showPrice)
    }

    suspend fun updatePdfSizeTotalVisibility(orderId: Long, showSizeTotal: Boolean) {
        orderDao.updateShowSizeTotalOnPdf(orderId, showSizeTotal)
    }

    suspend fun updatePdfDeliveryStatusVisibility(orderId: Long, showDelivery: Boolean) {
        orderDao.updateShowDeliveryStatusOnPdf(orderId, showDelivery)
    }

    suspend fun addOrderPayment(
        orderId: Long,
        additionalAmount: Double,
        paymentMode: String,
        note: String
    ): Result<Double> {
        return try {
            database.withTransaction {
                val order = orderDao.getOrderById(orderId)
                    ?: return@withTransaction Result.failure(IllegalStateException("Order not found"))
                val newPaid = (order.paidAmount + additionalAmount).coerceAtMost(order.grandTotal)
                val newBalance = (order.grandTotal - newPaid).coerceAtLeast(0.0)

                val historyArr = try {
                    if (order.paymentHistoryJson.isNotBlank()) JSONArray(order.paymentHistoryJson) else JSONArray()
                } catch (e: Exception) {
                    JSONArray()
                }

                val paymentObj = JSONObject().apply {
                    put("amount", additionalAmount)
                    put("date", java.text.SimpleDateFormat("dd/MM/yyyy hh:mm a", java.util.Locale.ENGLISH).format(java.util.Date()))
                    put("mode", paymentMode)
                    put("note", note)
                    put("balanceAfter", newBalance)
                }
                historyArr.put(paymentObj)

                orderDao.updateOrderPayment(orderId, newPaid, newBalance, historyArr.toString())
                Result.success(newBalance)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getOrderById(orderId: Long): OrderEntity? = orderDao.getOrderById(orderId)

    // ------------------------------------------------------------------------
    // Staff, Attendance, Advance & Salary Management
    // ------------------------------------------------------------------------
    val allStaff: Flow<List<StaffMember>> = staffDao.getAllStaff()
    val activeStaff: Flow<List<StaffMember>> = staffDao.getAllActiveStaff()
    val recentStaffPayments: Flow<List<StaffPayment>> = staffDao.getRecentPayments()

    suspend fun getStaffById(id: Long): StaffMember? = staffDao.getStaffById(id)

    suspend fun saveStaff(staff: StaffMember): Long {
        return if (staff.id == 0L) {
            staffDao.insertStaff(staff)
        } else {
            staffDao.updateStaff(staff)
            staff.id
        }
    }

    suspend fun deleteStaff(id: Long) {
        val staff = staffDao.getStaffById(id)
        if (staff != null) {
            val json = JSONObject().apply {
                put("id", staff.id)
                put("name", staff.name)
                put("phone", staff.phone)
                put("role", staff.role)
                put("monthlySalary", staff.monthlySalary)
                put("joiningDate", staff.joiningDate)
                put("isActive", staff.isActive)
                put("notes", staff.notes)
            }.toString()

            recycleBinDao.insert(
                RecycleBinItem(
                    itemType = "STAFF",
                    originalId = id,
                    title = "कर्मचारी: ${staff.name}",
                    subtitle = "${staff.role} • ₹${staff.monthlySalary.toInt()}/माह",
                    payloadJson = json
                )
            )
        }
        staffDao.deleteStaffById(id)
    }

    fun getAttendanceForStaff(staffId: Long): Flow<List<StaffAttendance>> =
        staffDao.getAttendanceForStaff(staffId)

    fun getAttendanceForStaffInMonth(staffId: Long, monthPrefix: String): Flow<List<StaffAttendance>> =
        staffDao.getAttendanceForStaffInMonth(staffId, monthPrefix)

    fun getAttendanceForDate(dateString: String): Flow<List<StaffAttendance>> =
        staffDao.getAttendanceForDate(dateString)

    suspend fun recordAttendance(attendance: StaffAttendance): Long {
        val cleanDate = attendance.dateString.trim()
        staffDao.deleteAttendance(attendance.staffId, cleanDate)
        return staffDao.recordAttendance(attendance.copy(dateString = cleanDate))
    }

    suspend fun deleteAttendance(staffId: Long, dateString: String) {
        staffDao.deleteAttendance(staffId, dateString.trim())
    }

    fun getPaymentsForStaff(staffId: Long): Flow<List<StaffPayment>> =
        staffDao.getPaymentsForStaff(staffId)

    fun getPaymentsForStaffInMonth(staffId: Long, monthYear: String): Flow<List<StaffPayment>> =
        staffDao.getPaymentsForStaffInMonth(staffId, monthYear)

    suspend fun recordStaffPayment(payment: StaffPayment): Long =
        staffDao.recordPayment(payment)

    suspend fun deleteStaffPayment(id: Long) =
        staffDao.deletePaymentById(id)

    fun getSettlementsForStaff(staffId: Long): Flow<List<com.example.data.model.StaffMonthlySettlement>> =
        staffDao.getSettlementsForStaff(staffId)

    suspend fun getSettlement(staffId: Long, monthKey: String): com.example.data.model.StaffMonthlySettlement? =
        staffDao.getSettlement(staffId, monthKey)

    suspend fun saveStaffSettlement(settlement: com.example.data.model.StaffMonthlySettlement) {
        staffDao.saveSettlement(settlement)
    }

    suspend fun autoMarkPresentForDate(dateString: String, timeMillis: Long = System.currentTimeMillis()): Int {
        val rawDate = dateString.trim()
        // Normalize to yyyy-MM-dd so it always matches StaffAttendance.dateString & monthly salary queries!
        val cleanDate = try {
            if (rawDate.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) {
                rawDate
            } else if (rawDate.matches(Regex("\\d{2}/\\d{2}/\\d{4}"))) {
                val parsed = java.text.SimpleDateFormat("dd/MM/yyyy", java.util.Locale.ENGLISH).parse(rawDate)
                if (parsed != null) {
                    java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ENGLISH).format(parsed)
                } else {
                    java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ENGLISH).format(java.util.Date(timeMillis))
                }
            } else {
                java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ENGLISH).format(java.util.Date(timeMillis))
            }
        } catch (_: Exception) {
            java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ENGLISH).format(java.util.Date(timeMillis))
        }

        val allActive = staffDao.getAllActiveStaffSync()
        val existingToday = staffDao.getAttendanceForDateSync(cleanDate).associateBy { it.staffId }
        var markedCount = 0

        for (staff in allActive) {
            val existing = existingToday[staff.id]
            if (existing == null) {
                // Not marked yet, mark PRESENT
                staffDao.recordAttendance(
                    StaffAttendance(
                        staffId = staff.id,
                        dateString = cleanDate,
                        dateMillis = timeMillis,
                        status = "PRESENT",
                        notes = "ऑटो-हाजिरी (Auto Present)"
                    )
                )
                markedCount++
            }
            // If already marked (ABSENT, HALF_DAY, PAID_LEAVE, or PRESENT), skip as requested!
        }
        return markedCount
    }

    // ------------------------------------------------------------------------
    // Recycle Bin / Backup Trash (Auto-purge after 10 days & restore to place)
    // ------------------------------------------------------------------------
    val allRecycleItems: Flow<List<RecycleBinItem>> = recycleBinDao.getAllRecycleItems()
    val recycleBinCount: Flow<Int> = recycleBinDao.getRecycleCount()

    suspend fun purgeOldRecycleBinItems() {
        val tenDays = 10L * 24 * 60 * 60 * 1000L
        recycleBinDao.purgeOlderThan(System.currentTimeMillis(), tenDays)
    }

    suspend fun restoreRecycleItem(id: Long): Result<String> {
        return try {
            val item = recycleBinDao.getItemById(id)
                ?: return Result.failure(IllegalStateException("आइटम रीसायकल बिन में नहीं मिला"))

            when (item.itemType) {
                "CUSTOMER" -> {
                    val co = JSONObject(item.payloadJson)
                    val cust = Customer(
                        id = 0L,
                        name = co.getString("name"),
                        phone = co.optString("phone", ""),
                        address = co.optString("address", ""),
                        notes = co.optString("notes", ""),
                        outstandingBalance = co.optDouble("outstandingBalance", 0.0),
                        createdAt = co.optLong("createdAt", System.currentTimeMillis())
                    )
                    customerDao.insert(cust)
                }
                "PRODUCT" -> {
                    val po = JSONObject(item.payloadJson)
                    var code = po.getString("code")
                    if (productDao.getProductByCode(code) != null) {
                        code = "${code}-REST"
                    }
                    val prod = TileProduct(
                        id = 0L,
                        code = code,
                        name = po.getString("name"),
                        size = po.getString("size"),
                        photoUri = po.optString("photoUri").ifEmpty { null },
                        description = po.optString("description", ""),
                        piecesPerBox = po.optInt("piecesPerBox", 5),
                        stockPieces = po.optInt("stockPieces", 0),
                        defaultSellingPrice = po.optDouble("defaultSellingPrice", 0.0),
                        purchaseCost = po.optDouble("purchaseCost", 0.0),
                        createdAt = po.optLong("createdAt", System.currentTimeMillis())
                    )
                    productDao.insert(prod)
                }
                "ORDER" -> {
                    val root = JSONObject(item.payloadJson)
                    val oo = root.getJSONObject("order")
                    val confAt = oo.optLong("confirmedAt", -1L)
                    val custId = oo.optLong("customerId", -1L)
                    val order = OrderEntity(
                        id = 0L,
                        invoiceNumber = oo.getString("invoiceNumber"),
                        customerId = if (custId > 0) custId else null,
                        customerName = oo.getString("customerName"),
                        customerPhone = oo.optString("customerPhone", ""),
                        customerAddress = oo.optString("customerAddress", ""),
                        status = oo.optString("status", "PENDING"),
                        showPriceOnPdf = oo.optBoolean("showPriceOnPdf", true),
                        subtotal = oo.optDouble("subtotal", 0.0),
                        discount = oo.optDouble("discount", 0.0),
                        grandTotal = oo.optDouble("grandTotal", 0.0),
                        notes = oo.optString("notes", ""),
                        createdAt = oo.optLong("createdAt", System.currentTimeMillis()),
                        confirmedAt = if (confAt > 0) confAt else null
                    )
                    val newOrderId = orderDao.insert(order)
                    if (root.has("items")) {
                        val arr = root.getJSONArray("items")
                        val items = mutableListOf<OrderItemEntity>()
                        for (i in 0 until arr.length()) {
                            val io = arr.getJSONObject(i)
                            items.add(
                                OrderItemEntity(
                                    id = 0L,
                                    orderId = newOrderId,
                                    productId = io.getLong("productId"),
                                    tileCode = io.getString("tileCode"),
                                    tileName = io.getString("tileName"),
                                    tileSize = io.getString("tileSize"),
                                    piecesPerBox = io.getInt("piecesPerBox"),
                                    tilePhotoUri = io.optString("tilePhotoUri").ifEmpty { null },
                                    fullBoxes = io.getInt("fullBoxes"),
                                    loosePieces = io.optInt("loosePieces", 0),
                                    pricePerBox = io.getDouble("pricePerBox"),
                                    lineTotal = io.getDouble("lineTotal")
                                )
                            )
                        }
                        if (items.isNotEmpty()) {
                            orderItemDao.insertAll(items)
                        }
                    }
                }
                "STAFF" -> {
                    val so = JSONObject(item.payloadJson)
                    val staff = StaffMember(
                        id = 0L,
                        name = so.getString("name"),
                        phone = so.optString("phone", ""),
                        role = so.optString("role", "Worker"),
                        monthlySalary = so.optDouble("monthlySalary", 0.0),
                        joiningDate = so.optLong("joiningDate", System.currentTimeMillis()),
                        isActive = so.optBoolean("isActive", true),
                        notes = so.optString("notes", "")
                    )
                    staffDao.insertStaff(staff)
                }
            }

            recycleBinDao.deleteById(id)
            Result.success("आइटम को अपनी जगह सफलतापूर्वक वापस रीस्टोर कर दिया गया!")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun restoreAllRecycleItems(): Result<Int> {
        val items = recycleBinDao.getAllRecycleItemsSync()
        var count = 0
        for (it in items) {
            if (restoreRecycleItem(it.id).isSuccess) {
                count++
            }
        }
        return Result.success(count)
    }

    suspend fun deleteRecycleItemPermanently(id: Long) {
        recycleBinDao.deleteById(id)
    }

    suspend fun clearRecycleBin() {
        recycleBinDao.clearAll()
    }

    // ------------------------------------------------------------------------
    // User Accounts, Self-Registration & Admin Approval
    // ------------------------------------------------------------------------
    val allUsers: Flow<List<com.example.data.model.AppUser>> = appUserDao.getAllUsers()
    val pendingUsers: Flow<List<com.example.data.model.AppUser>> = appUserDao.getUsersByApprovalStatus("PENDING")
    val pendingApprovalCount: Flow<Int> = appUserDao.getPendingApprovalCount()

    suspend fun getUserByPhone(phone: String): com.example.data.model.AppUser? =
        appUserDao.getUserByPhone(phone.trim())

    suspend fun getUserById(id: Long): com.example.data.model.AppUser? =
        appUserDao.getUserById(id)

    suspend fun registerClientUser(
        context: Context,
        name: String,
        shopName: String,
        phone: String,
        password: String,
        address: String
    ): Result<com.example.data.model.AppUser> {
        val cleanPhone = phone.trim()
        val existing = appUserDao.getUserByPhone(cleanPhone)
        if (existing != null) {
            return Result.failure(IllegalStateException("यह मोबाइल नंबर ($cleanPhone) पहले से रजिस्टर्ड है।"))
        }

        val adminConfig = adminGlobalConfigDao.getConfigSync()
        if (adminConfig != null && !adminConfig.allowUserSelfRegistration) {
            return Result.failure(IllegalStateException("❌ एडमिन द्वारा नया यूजर रजिस्ट्रेशन वर्तमान में बंद रखा गया है।"))
        }

        val requiresApproval = adminConfig?.requireAdminApproval ?: true
        val trialDays = adminConfig?.defaultTrialDays ?: 30
        val expiresAt = if (trialDays == -1) Long.MAX_VALUE else (System.currentTimeMillis() + (trialDays.toLong() * 86400000L))

        val newUser = com.example.data.model.AppUser(
            name = name.trim(),
            shopName = shopName.trim(),
            phone = cleanPhone,
            password = password.trim(),
            role = "CLIENT",
            approvalStatus = if (requiresApproval) "PENDING" else "APPROVED",
            isActive = !requiresApproval,
            address = address.trim(),
            planDays = trialDays,
            planName = if (trialDays == -1) "आजीवन (Lifetime)" else "$trialDays Days Trial",
            expiresAt = expiresAt,
            notes = "सेल्फ-रजिस्टर किया गया"
        )
        val id = appUserDao.insert(newUser)
        val created = newUser.copy(id = id)

        // Save immediately to permanent vault so "Clear Data" never deletes this account!
        com.example.util.PermanentVaultHelper.saveUsersRegistry(context, appUserDao.getAllUsersSync())

        // 1. Broadcast registration to cloud channels so Admin App receives it instantly across devices!
        com.example.util.PermanentVaultHelper.publishNewRegistration(created)

        // 2. Notify Admin on Telegram if configured
        try {
            val liveAdminConfig = com.example.util.PermanentVaultHelper.fetchLiveCloudAdminConfig()
                ?: adminGlobalConfigDao.getConfigSync()
            val activeTelegram = com.example.util.TelegramActiveConfig.resolve(liveAdminConfig, settingsDao.getSettingsSync())
            if (activeTelegram.isReady && activeTelegram.alertUserAction) {
                val text = "🆕 *नया रजिस्ट्रेशन अनुरोध!*\n\n" +
                        "👤 *नाम:* ${created.name}\n" +
                        "🏪 *दुकान:* ${created.shopName}\n" +
                        "📱 *मोबाइल:* ${created.phone}\n" +
                        "📍 *पता:* ${created.address}\n\n" +
                        "⚠️ *कृपया एडमिन ऐप में जाकर इसे स्वीकृत (Approve) करें।*"
                TelegramNotifier.sendMessage(
                    botToken = activeTelegram.botToken,
                    chatId = activeTelegram.chatId,
                    text = text,
                    parseMode = "Markdown"
                )
            }
        } catch (_: Exception) {}

        return Result.success(created)
    }

    suspend fun approveUser(userId: Long, context: Context? = null): Result<Boolean> {
        appUserDao.updateApproval(userId, "APPROVED", true)
        val user = appUserDao.getUserById(userId)
        var cloudOk = false
        if (user != null) {
            val normPhone = com.example.util.PermanentVaultHelper.normalizePhone(user.phone)
            com.example.util.PermanentVaultHelper.unmarkPhoneDeleted(normPhone, context)
            val ok1 = com.example.util.PermanentVaultHelper.publishCloudUser(user.copy(phone = normPhone, approvalStatus = "APPROVED", isActive = true))
            val ok2 = com.example.util.PermanentVaultHelper.publishBlockedUser(normPhone, false)
            cloudOk = ok1 || ok2
            try {
                val liveAdminConfig = com.example.util.PermanentVaultHelper.fetchLiveCloudAdminConfig()
                    ?: adminGlobalConfigDao.getConfigSync()
                val activeTelegram = com.example.util.TelegramActiveConfig.resolve(liveAdminConfig, settingsDao.getSettingsSync())
                if (activeTelegram.isReady && activeTelegram.alertUserAction) {
                    val text = "✅ *यूजर खाता स्वीकृत (Approved)!*\n\n" +
                            "👤 *नाम:* ${user.name}\n" +
                            "🏪 *दुकान:* ${user.shopName}\n" +
                            "📱 *मोबाइल:* ${user.phone}\n\n" +
                            "यूजर अब अपने मोबाइल नंबर व पासवर्ड से ऐप में लॉगिन कर सकता है।"
                    TelegramNotifier.sendMessage(
                        botToken = activeTelegram.botToken,
                        chatId = activeTelegram.chatId,
                        text = text,
                        parseMode = "Markdown"
                    )
                }
            } catch (_: Exception) {}
        }
        if (context != null) {
            com.example.util.PermanentVaultHelper.saveUsersRegistry(context, appUserDao.getAllUsersSync())
        }
        return Result.success(cloudOk)
    }

    suspend fun rejectUser(userId: Long, context: Context? = null): Result<Boolean> {
        appUserDao.updateApproval(userId, "REJECTED", false)
        val user = appUserDao.getUserById(userId)
        var cloudOk = false
        if (user != null) {
            val normPhone = com.example.util.PermanentVaultHelper.normalizePhone(user.phone)
            val ok1 = com.example.util.PermanentVaultHelper.publishCloudUser(user.copy(phone = normPhone, approvalStatus = "REJECTED", isActive = false))
            val ok2 = com.example.util.PermanentVaultHelper.publishBlockedUser(normPhone, true)
            cloudOk = ok1 || ok2
        }
        if (context != null) {
            com.example.util.PermanentVaultHelper.saveUsersRegistry(context, appUserDao.getAllUsersSync())
        }
        return Result.success(cloudOk)
    }


    suspend fun saveUser(user: com.example.data.model.AppUser, context: Context? = null): Long {
        val normPhone = com.example.util.PermanentVaultHelper.normalizePhone(user.phone)
        val normalized = user.copy(phone = normPhone.ifBlank { user.phone.trim() })
        com.example.util.PermanentVaultHelper.unmarkPhoneDeleted(normalized.phone, context)
        val id = if (normalized.id == 0L) {
            appUserDao.insert(normalized)
        } else {
            appUserDao.update(normalized)
            normalized.id
        }
        val saved = appUserDao.getUserById(id) ?: normalized.copy(id = id)
        com.example.util.PermanentVaultHelper.publishCloudUser(saved)
        if (context != null) {
            com.example.util.PermanentVaultHelper.saveUsersRegistry(context, appUserDao.getAllUsersSync())
        }
        return id
    }

    suspend fun updateUser(user: com.example.data.model.AppUser, context: Context? = null, previousPhone: String? = null): Boolean {
        val normPhone = com.example.util.PermanentVaultHelper.normalizePhone(user.phone)
        val normalized = user.copy(phone = normPhone.ifBlank { user.phone.trim() })
        com.example.util.PermanentVaultHelper.unmarkPhoneDeleted(normalized.phone, context)
        appUserDao.update(normalized)
        // If Admin changed the user's mobile number, revoke the old phone so old session logs out immediately!
        if (!previousPhone.isNullOrBlank()) {
            val prevNorm = com.example.util.PermanentVaultHelper.normalizePhone(previousPhone)
            if (prevNorm.isNotBlank() && prevNorm != normalized.phone) {
                com.example.util.PermanentVaultHelper.publishBlockedUser(prevNorm, true)
            }
        }
        val cloudOk = com.example.util.PermanentVaultHelper.publishCloudUser(normalized)
        if (context != null) {
            com.example.util.PermanentVaultHelper.saveUsersRegistry(context, appUserDao.getAllUsersSync())
        }
        return cloudOk
    }

    suspend fun updateUserPassword(userId: Long, newPass: String, context: Context? = null) {
        appUserDao.updatePassword(userId, newPass.trim())
        val user = appUserDao.getUserById(userId)
        if (user != null) {
            com.example.util.PermanentVaultHelper.publishCloudUser(user)
        }
        if (context != null) {
            com.example.util.PermanentVaultHelper.saveUsersRegistry(context, appUserDao.getAllUsersSync())
        }
    }

    suspend fun updateUserStatus(userId: Long, isActive: Boolean, context: Context? = null): Boolean {
        appUserDao.updateStatus(userId, isActive)
        if (isActive) {
            appUserDao.updateApproval(userId, "APPROVED", true)
        } else {
            appUserDao.updateApproval(userId, "BLOCKED", false)
        }
        val user = appUserDao.getUserById(userId)
        var cloudOk = false
        if (user != null) {
            val normPhone = com.example.util.PermanentVaultHelper.normalizePhone(user.phone)
            val updated = user.copy(phone = normPhone.ifBlank { user.phone.trim() }, isActive = isActive, approvalStatus = if (isActive) "APPROVED" else "BLOCKED")
            val ok1 = com.example.util.PermanentVaultHelper.publishBlockedUser(updated.phone, !isActive)
            val ok2 = com.example.util.PermanentVaultHelper.publishCloudUser(updated)
            cloudOk = ok1 || ok2
            try {
                val cfg = com.example.util.TelegramActiveConfig.resolve(
                    adminGlobalConfigDao.getConfigSync(),
                    settingsDao.getSettingsSync()
                )
                val action = if (isActive) "✅ यूजर सक्रिय (Unblocked) किया गया" else "🚫 यूजर ब्लॉक (Blocked) किया गया - तुरंत ऑटो-लॉगआउट ट्रिगर"
                com.example.util.TelegramNotifier.notifyUserAction(cfg, user.name, user.phone, action)
            } catch (_: Exception) {}
        }
        if (context != null) {
            com.example.util.PermanentVaultHelper.saveUsersRegistry(context, appUserDao.getAllUsersSync())
        }
        return cloudOk
    }

    suspend fun deleteUser(id: Long, context: Context? = null): Boolean {
        val user = appUserDao.getUserById(id)
        var cloudOk = false
        if (user != null) {
            cloudOk = com.example.util.PermanentVaultHelper.publishDeletedUser(user.phone, context)
            appUserDao.deleteByPhone(user.phone)
            try {
                val cfg = com.example.util.TelegramActiveConfig.resolve(
                    adminGlobalConfigDao.getConfigSync(),
                    settingsDao.getSettingsSync()
                )
                com.example.util.TelegramNotifier.notifyUserAction(
                    cfg,
                    user.name,
                    user.phone,
                    "⚠️ यूजर आईडी हटाई गई (Deleted by Admin) - सभी डिवाइस से तुरंत ऑटो-लॉगआउट ट्रिगर"
                )
            } catch (_: Exception) {}
        }
        appUserDao.deleteById(id)
        if (context != null) {
            val remainingUsers = appUserDao.getAllUsersSync().filter {
                !com.example.util.PermanentVaultHelper.isPhoneDeleted(it.phone, context)
            }
            com.example.util.PermanentVaultHelper.saveUsersRegistry(context, remainingUsers)
        }
        return cloudOk
    }

    suspend fun ensureDefaultUserExists() {
        if (com.example.util.PermanentVaultHelper.isPhoneDeleted("9876543210")) {
            return
        }

        if (appUserDao.getUserCount() == 0) {
            val cloudUser = com.example.util.PermanentVaultHelper.fetchLiveCloudUser("9876543210")
            if (cloudUser != null) {
                if (cloudUser.approvalStatus == "DELETED") {
                    return
                }
                if (cloudUser.approvalStatus == "APPROVED" && cloudUser.isActive) {
                    appUserDao.insert(cloudUser)
                    return
                }
            }

            val defaultUser = com.example.data.model.AppUser(
                name = "दुकानदार",
                shopName = "TILES AND MARBLES",
                phone = "9876543210",
                password = "123456",
                planDays = 365,
                planName = "1 Year (1 वर्ष)",
                amountCharged = 3499.0,
                approvalStatus = "APPROVED",
                isActive = true,
                notes = "Master Client Account"
            )
            val id = appUserDao.insert(defaultUser)
            com.example.util.PermanentVaultHelper.publishCloudUser(defaultUser.copy(id = id))
        } else {
            val defaultUser = appUserDao.getUserByPhone("9876543210")
            if (defaultUser != null && (!defaultUser.isActive || defaultUser.approvalStatus == "REJECTED" || defaultUser.approvalStatus == "BLOCKED")) {
                val cloudUser = com.example.util.PermanentVaultHelper.fetchLiveCloudUser("9876543210")
                if (cloudUser != null && cloudUser.isActive && cloudUser.approvalStatus == "APPROVED") {
                    appUserDao.update(defaultUser.copy(isActive = true, approvalStatus = "APPROVED"))
                }
            }
        }
    }

    // ------------------------------------------------------------------------
    // Strict Per-User Data Isolation + Multi-Device Cloud Sync
    // ------------------------------------------------------------------------
    suspend fun clearBusinessDataForUserSwitch(user: com.example.data.model.AppUser) {
        database.withTransaction {
            orderReturnExchangeDao.clearAll()
            orderDeliveryDao.clearAll()
            orderItemDao.clearAll()
            orderDao.clearAll()
            productDao.clearAll()
            customerDao.clearAll()
            stockMovementDao.clearAll()
            staffDao.clearAllAttendance()
            staffDao.clearAllPayments()
            staffDao.clearAllSettlements()
            staffDao.clearAllStaff()
            recycleBinDao.clearAll()
            settingsDao.saveSettings(
                ShopSettings(
                    shopName = user.shopName.ifBlank { "TILES AND MARBLES" },
                    ownerName = user.name,
                    ownerPhone = user.phone,
                    address = user.address
                )
            )
        }
        ensureDefaultLocationsExist()
    }

    suspend fun syncCloudBackupForUser(context: Context, userPhone: String): Result<String> {
        return com.example.util.PermanentVaultHelper.saveShopSnapshot(context, database, userPhone)
    }

    suspend fun restoreCloudBackupForUser(context: Context, userPhone: String): Result<Boolean> {
        return com.example.util.PermanentVaultHelper.restoreShopSnapshot(context, database, userPhone, forceCloud = true)
    }

    val sizePricings = allSizePricings
    suspend fun getSettingsSync(): ShopSettings? = settingsDao.getSettingsSync()

    suspend fun markAttendance(staffId: Long, dateMillis: Long, dateString: String, status: String, notes: String): Long {
        val cleanDate = dateString.trim()
        staffDao.deleteAttendance(staffId, cleanDate)
        return staffDao.recordAttendance(
            StaffAttendance(
                staffId = staffId,
                dateMillis = dateMillis,
                dateString = cleanDate,
                status = status,
                notes = notes
            )
        )
    }

    val allLicenses: Flow<List<com.example.data.model.ClientLicense>> = clientLicenseDao.getAllLicenses()
    suspend fun saveLicense(license: com.example.data.model.ClientLicense): Long {
        return if (license.id == 0L) {
            clientLicenseDao.insert(license)
        } else {
            clientLicenseDao.update(license)
            license.id
        }
    }
    suspend fun updateLicense(license: com.example.data.model.ClientLicense) = clientLicenseDao.update(license)
    suspend fun deleteLicense(id: Long) = clientLicenseDao.deleteById(id)

    suspend fun getAllDataForBackup(): Map<String, Any> {
        val settings = settingsDao.getSettingsSync() ?: ShopSettings()
        val pricings = sizePricingDao.getAllPricingsSync()
        val products = productDao.getAllProductsSync()
        val customers = customerDao.getAllCustomersSync()
        val orders = orderDao.getAllOrdersSync()
        val items = orderItemDao.getAllItemsSync()
        return mapOf(
            "settings" to settings,
            "pricings" to pricings,
            "products" to products,
            "customers" to customers,
            "orders" to orders,
            "items" to items
        )
    }
}
