package com.rparves.moneymanager.data

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.File
import android.net.Uri
import android.provider.DocumentsContract
import com.rparves.moneymanager.app
import com.rparves.moneymanager.reminder.Reminder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class ImportResult(val added: Int, val duplicates: Int, val skipped: Int, val from: Long? = null, val to: Long? = null) {
    /** e.g. "Mar 2023 – Nov 2026", so the user can see where the entries landed */
    fun range(): String? {
        if (from == null || to == null) return null
        val f = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)
        val z = ZoneId.systemDefault()
        return Instant.ofEpochMilli(from).atZone(z).format(f) + " – " + Instant.ofEpochMilli(to).atZone(z).format(f)
    }

    fun message(source: String): String = buildString {
        append("Added $added transactions $source")
        range()?.let { append(", dated ").append(it) }
        append(".")
        if (duplicates > 0) append("\n$duplicates were already in the app.")
        if (skipped > 0) append("\n$skipped rows were skipped (no readable date or amount).")
    }
}

/** CSV export/import and full JSON backup/restore. Everything runs off the main thread. */
object Backup {
    const val AUTO_FILE = "MoneyManager-backup.json"
    private val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)

    private fun Context.out(uri: Uri): OutputStream =
        runCatching { contentResolver.openOutputStream(uri, "wt") }.getOrNull()
            ?: contentResolver.openOutputStream(uri) ?: error("Couldn't open the file for writing")

    private fun Context.readText(uri: Uri): String =
        (contentResolver.openInputStream(uri) ?: error("Couldn't open the file"))
            .bufferedReader(Charsets.UTF_8).use { it.readText() }.removePrefix("\uFEFF")

    private fun minorToText(m: Long) = String.format(Locale.US, "%s%d.%02d", if (m < 0) "-" else "", kotlin.math.abs(m) / 100, kotlin.math.abs(m) % 100)

    private fun csvCell(v: String): String =
        if (v.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + v.replace("\"", "\"\"") + "\"" else v

    // ---------- CSV export ----------
    suspend fun exportCsv(ctx: Context, uri: Uri): Int = withContext(Dispatchers.IO) {
        val dao = ctx.app().dao
        val accs = dao.allAccounts().associateBy { it.id }
        val cats = dao.allCategories().associateBy { it.id }
        val txns = dao.allTxns()
        val zone = ZoneId.systemDefault()
        ctx.out(uri).bufferedWriter(Charsets.UTF_8).use { w ->
            w.write("\uFEFF") // lets Excel read ৳ and other symbols correctly
            w.write("Date,Type,Account,Category,Subcategory,Amount,Note\n")
            txns.forEach { t ->
                val cells = listOf(
                    Instant.ofEpochMilli(t.date).atZone(zone).format(stamp),
                    if (t.isIncome) "Income" else "Expense",
                    accs[t.accountId]?.name ?: "",
                    cats[t.categoryId]?.name ?: "",
                    t.subId?.let { cats[it]?.name } ?: "",
                    minorToText(t.amount),
                    t.note,
                )
                w.write(cells.joinToString(",") { csvCell(it) })
                w.write("\n")
            }
        }
        txns.size
    }

    // ---------- SQLite database ----------
    private const val DB_NAME = "money.db"

    /** Copies the app's own database file. Opens in any SQLite tool (DB Browser for SQLite, etc.). */
    suspend fun exportSqlite(ctx: Context, uri: Uri): Int = withContext(Dispatchers.IO) {
        val app = ctx.app()
        // Fold the write-ahead log into the main file so the copy is complete
        app.db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").use { it.moveToFirst() }
        val file = ctx.getDatabasePath(DB_NAME)
        ctx.out(uri).use { o -> file.inputStream().use { it.copyTo(o) } }
        app.dao.allTxns().size
    }

    private fun Cursor.long(col: String): Long = getLong(getColumnIndexOrThrow(col))
    private fun Cursor.str(col: String): String = getColumnIndex(col).let { if (it < 0 || isNull(it)) "" else getString(it) }
    private fun Cursor.longOrNull(col: String): Long? = getColumnIndex(col).let { if (it < 0 || isNull(it)) null else getLong(it) }

    /**
     * Imports a SQLite file. Two kinds are understood:
     * - a database exported from this app: replaces all data (like restoring a backup);
     * - a Realbyte "Money Manager" backup (.mmbak, plain or zipped): its income and expenses are ADDED to yours.
     * Returns a message for the user.
     */
    suspend fun importSqlite(ctx: Context, uri: Uri): String {
        val tmp = File(ctx.cacheDir, "import-${System.currentTimeMillis()}.db")
        try {
            withContext(Dispatchers.IO) { copySqliteTo(ctx, uri, tmp) }
            val db = withContext(Dispatchers.IO) { SQLiteDatabase.openDatabase(tmp.path, null, SQLiteDatabase.OPEN_READWRITE) }
            try {
                val tables = withContext(Dispatchers.IO) {
                    db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { c ->
                        buildList { while (c.moveToNext()) add(c.getString(0)) }
                    }
                }
                val upper = tables.map { it.uppercase() }.toSet()
                return when {
                    "TRANSACTIONS" in upper && "ACCOUNTS" in upper && "CATEGORIES" in upper -> {
                        val data = withContext(Dispatchers.IO) { readOwn(db) }
                        withContext(Dispatchers.IO) { ctx.app().dao.replaceAll(data.accounts, data.categories, data.txns, data.goals, data.bills) }
                        "Restored ${data.txns.size} transactions from the database"
                    }
                    "INOUTCOME" in upper -> {
                        val (rows, notes) = withContext(Dispatchers.IO) { readRealbyte(db, tables) }
                        val r = importRows(ctx, rows)
                        buildString {
                            append(r.message("from the Money Manager backup"))
                            notes.forEach { append("\n").append(it).append(".") }
                        }
                    }
                    "ZINOUTCOME" in upper -> throw IllegalArgumentException(
                        "This is an iPhone Money Manager backup, which isn't supported yet. Export to Excel from that app and import the .xlsx instead."
                    )
                    else -> throw IllegalArgumentException(
                        "This SQLite file isn't a Money Manager database. Tables found: " +
                            tables.filterNot { it.startsWith("sqlite_") || it == "android_metadata" }.take(8).joinToString().ifBlank { "none" }
                    )
                }
            } finally {
                db.close()
            }
        } finally {
            listOf("", "-wal", "-shm", "-journal").forEach { File(tmp.path + it).delete() }
        }
    }

    /** Copies the picked file to [dest]; unwraps it first if it's a ZIP (some .mmbak files are zipped). */
    private fun copySqliteTo(ctx: Context, uri: Uri, dest: File) {
        val bytes = (ctx.contentResolver.openInputStream(uri) ?: error("Couldn't open the file")).use { it.readBytes() }
        fun isSqlite(b: ByteArray) = b.size >= 16 && String(b, 0, 15, Charsets.US_ASCII) == "SQLite format 3"
        val db = when {
            isSqlite(bytes) -> bytes
            bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() -> {
                var found: ByteArray? = null
                java.util.zip.ZipInputStream(bytes.inputStream()).use { z ->
                    var e = z.nextEntry
                    while (e != null && found == null) {
                        if (!e.isDirectory) { val b = z.readBytes(); if (isSqlite(b)) found = b }
                        e = z.nextEntry
                    }
                }
                found ?: throw IllegalArgumentException("The ZIP file doesn't contain a SQLite database")
            }
            else -> throw IllegalArgumentException("This isn't a SQLite database file")
        }
        dest.writeBytes(db)
    }

    private fun columns(db: SQLiteDatabase, table: String): Map<String, String> =
        db.rawQuery("PRAGMA table_info(`$table`)", null).use { c ->
            buildMap { while (c.moveToNext()) c.getString(1).let { put(it.uppercase(), it) } }
        }

    private fun readOwn(db: SQLiteDatabase): Snapshot {
        val tables = db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }
        val accounts = db.rawQuery("SELECT * FROM accounts", null).use { c ->
            buildList { while (c.moveToNext()) add(Account(c.long("id"), c.str("name"), c.longOrNull("initial") ?: 0, c.str("type").ifBlank { "cash" })) }
        }
        require(accounts.isNotEmpty()) { "The database has no accounts" }
        val categories = db.rawQuery("SELECT * FROM categories", null).use { c ->
            buildList { while (c.moveToNext()) add(Category(c.long("id"), c.str("name"), c.long("isIncome") != 0L, c.long("color"), c.longOrNull("parentId"))) }
        }
        val txns = db.rawQuery("SELECT * FROM transactions", null).use { c ->
            buildList {
                while (c.moveToNext()) add(
                    Txn(c.long("id"), c.long("isIncome") != 0L, c.long("amount"), c.long("categoryId"), c.long("accountId"), c.str("note"), c.long("date"), c.longOrNull("subId"))
                )
            }
        }
        val goals = if ("goals" !in tables) emptyList() else db.rawQuery("SELECT * FROM goals", null).use { c ->
            buildList { while (c.moveToNext()) add(Goal(c.long("id"), c.str("name"), c.long("target"), c.longOrNull("saved") ?: 0)) }
        }
        val bills = if ("bills" !in tables) emptyList() else db.rawQuery("SELECT * FROM bills", null).use { c ->
            buildList { while (c.moveToNext()) add(Bill(c.long("id"), c.str("name"), c.long("amount"), c.long("dueDay").toInt(), c.str("paidMonth"))) }
        }
        return Snapshot(accounts, categories, txns, goals, bills)
    }

    /**
     * Realbyte Money Manager (Android) backup: ASSETS = accounts, ZCATEGORY = categories (pUid = parent),
     * INOUTCOME = transactions with DO_TYPE 0 income, 1 expense, 3/4 transfer, 7/8 balance adjustment.
     * Turns it into the same rows as an Excel import, so names are matched and duplicates skipped.
     */
    private fun readRealbyte(db: SQLiteDatabase, tables: List<String>): Pair<List<List<String>>, List<String>> {
        fun table(name: String) = tables.firstOrNull { it.equals(name, true) }
        fun pick(cols: Map<String, String>, vararg names: String) = names.firstNotNullOfOrNull { cols[it.uppercase()] }
        fun Cursor.text(col: String?): String = if (col == null) "" else getColumnIndex(col).let { i -> if (i < 0 || isNull(i)) "" else getString(i).orEmpty().trim() }
        fun deleted(c: Cursor, col: String?) = c.text(col).let { it == "1" || it.equals("true", true) }

        // Accounts
        val accounts = HashMap<String, String>()
        table("ASSETS")?.let { t ->
            val cols = columns(db, t)
            val uid = pick(cols, "uid", "ZUID", "_id")
            val name = pick(cols, "NIC_NAME", "NAME", "ZNAME", "ACC_NAME")
            val del = pick(cols, "IS_DEL", "C_IS_DEL")
            if (uid != null && name != null) db.rawQuery("SELECT * FROM `$t`", null).use { c ->
                while (c.moveToNext()) if (!deleted(c, del)) accounts[c.text(uid)] = c.text(name)
            }
        }
        // Categories (with parents for subcategories)
        data class Cat(val name: String, val parent: String)
        val cats = HashMap<String, Cat>()
        table("ZCATEGORY")?.let { t ->
            val cols = columns(db, t)
            val uid = pick(cols, "uid", "ZUID", "_id")
            val name = pick(cols, "NAME", "ZNAME")
            val parent = pick(cols, "pUid", "PUID", "P_UID", "PARENT_UID")
            val del = pick(cols, "IS_DEL", "C_IS_DEL")
            if (uid != null && name != null) db.rawQuery("SELECT * FROM `$t`", null).use { c ->
                while (c.moveToNext()) if (!deleted(c, del)) cats[c.text(uid)] = Cat(c.text(name), c.text(parent))
            }
        }

        val t = table("INOUTCOME")!!
        val cols = columns(db, t)
        val type = pick(cols, "DO_TYPE") ?: throw IllegalArgumentException("The backup's transactions table has no DO_TYPE column")
        val wdate = pick(cols, "WDATE")
        val zdate = pick(cols, "ZDATE")
        val money = pick(cols, "ZMONEY", "AMOUNT_ACCOUNT", "ZAMOUNT", "AMOUNT")
            ?: throw IllegalArgumentException("The backup's transactions table has no amount column")
        val asset = pick(cols, "assetUid", "ASSET_UID")
        val ctg = pick(cols, "ctgUid", "CTG_UID")
        val content = pick(cols, "ZCONTENT")
        val memo = pick(cols, "ZDATA", "MEMO")
        val del = pick(cols, "IS_DEL", "C_IS_DEL")
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)
        val zone = ZoneId.systemDefault()

        val earliest = LocalDate.of(1990, 1, 1)
        val latest = LocalDate.now().plusYears(2)
        /** Returns a "yyyy-MM-dd HH:mm" string, or null if the value isn't a plausible date. */
        fun dateText(raw: String): String? {
            if (raw.isBlank()) return null
            val n = raw.toDoubleOrNull()
            val dt = when {
                n == null -> parseDate(raw)?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDateTime() }
                n > 1e11 -> Instant.ofEpochMilli(n.toLong()).atZone(zone).toLocalDateTime()   // epoch milliseconds
                n in 19000101.0..21001231.0 -> runCatching {                                  // yyyymmdd
                    val v = n.toLong(); LocalDate.of((v / 10000).toInt(), ((v / 100) % 100).toInt(), (v % 100).toInt()).atTime(12, 0)
                }.getOrNull()
                n > 1e8 -> Instant.ofEpochMilli((n * 1000).toLong()).atZone(zone).toLocalDateTime() // epoch seconds
                else -> null
            } ?: return null
            if (dt.toLocalDate().isBefore(earliest) || dt.toLocalDate().isAfter(latest)) return null
            return dt.format(fmt)
        }

        val rows = mutableListOf(listOf("Date", "Type", "Account", "Category", "Subcategory", "Amount", "Note"))
        var transfers = 0
        var adjustments = 0
        db.rawQuery("SELECT * FROM `$t`", null).use { c ->
            while (c.moveToNext()) {
                if (deleted(c, del)) continue
                when (c.text(type)) {
                    "0", "1" -> {}
                    "3", "4" -> { transfers++; continue }
                    "7", "8" -> { adjustments++; continue }
                    else -> continue
                }
                val isIncome = c.text(type) == "0"
                val date = dateText(c.text(zdate)) ?: dateText(c.text(wdate)) ?: ""
                val cat = cats[c.text(ctg)]
                val parent = cat?.parent?.takeIf { it.isNotBlank() && it != "0" && it != "-1" }?.let { cats[it] }
                val catName = parent?.name ?: cat?.name ?: ""
                val subName = if (parent != null) cat?.name.orEmpty() else ""
                val note = c.text(content).ifBlank { c.text(memo) }
                val amount = c.text(money).replace(",", "")
                rows.add(listOf(date, if (isIncome) "Income" else "Expense", accounts[c.text(asset)].orEmpty(), catName, subName, amount, note))
            }
        }
        val notes = buildList {
            if (transfers > 0) add("${transfers / 2 + transfers % 2} transfers between accounts weren't imported")
            if (adjustments > 0) add("$adjustments balance adjustments weren't imported, so check your account balances")
        }
        return rows to notes
    }

    private class Snapshot(
        val accounts: List<Account>, val categories: List<Category>, val txns: List<Txn>, val goals: List<Goal>, val bills: List<Bill>,
    )

    private fun java.io.InputStream.readNBytesCompat(n: Int): ByteArray {
        val buf = ByteArray(n)
        var read = 0
        while (read < n) { val r = read(buf, read, n - read); if (r < 0) break; read += r }
        return buf.copyOf(read)
    }

    // ---------- Excel export ----------
    suspend fun exportXlsx(ctx: Context, uri: Uri): Int = withContext(Dispatchers.IO) {
        val dao = ctx.app().dao
        val accs = dao.allAccounts().associateBy { it.id }
        val cats = dao.allCategories().associateBy { it.id }
        val txns = dao.allTxns()
        val zone = ZoneId.systemDefault()
        val rows = txns.map { t ->
            listOf<Any>(
                Instant.ofEpochMilli(t.date).atZone(zone).toLocalDateTime(),
                if (t.isIncome) "Income" else "Expense",
                accs[t.accountId]?.name ?: "",
                cats[t.categoryId]?.name ?: "",
                t.subId?.let { cats[it]?.name } ?: "",
                BigDecimal(t.amount).movePointLeft(2),
                t.note,
            )
        }
        ctx.out(uri).use { Xlsx.write(it, "Transactions", listOf("Date", "Type", "Account", "Category", "Subcategory", "Amount", "Note"), rows) }
        txns.size
    }

    // ---------- CSV import ----------
    fun parseCsv(text: String): List<List<String>> {
        val firstLine = text.lineSequence().firstOrNull().orEmpty()
        val delim = listOf(',', ';', '\t').maxBy { d -> firstLine.count { it == d } }
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (quoted) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') { cell.append('"'); i++ } else quoted = false
                } else cell.append(ch)
            } else when (ch) {
                '"' -> quoted = true
                delim -> { row.add(cell.toString()); cell.clear() }
                '\r' -> {}
                '\n' -> { row.add(cell.toString()); cell.clear(); rows.add(row); row = mutableListOf() }
                else -> cell.append(ch)
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) { row.add(cell.toString()); rows.add(row) }
        return rows.filter { r -> r.any { it.isNotBlank() } }
    }

    private val dateTimeFormats = listOf("yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "dd/MM/yyyy HH:mm", "dd-MM-yyyy HH:mm", "M/d/yyyy H:mm")
        .map { DateTimeFormatter.ofPattern(it, Locale.US) }
    private val dateFormats = listOf("yyyy-MM-dd", "dd/MM/yyyy", "dd-MM-yyyy", "d/M/yyyy", "dd.MM.yyyy", "MMM d, yyyy", "d MMM yyyy")
        .map { DateTimeFormatter.ofPattern(it, Locale.US) }

    private fun parseDate(raw: String): Long? {
        val s = raw.trim()
        val zone = ZoneId.systemDefault()
        // Excel stores dates as a day count since 1899-12-30, with the time as a fraction
        s.toDoubleOrNull()?.takeIf { it in 20000.0..80000.0 }?.let { serial ->
            val days = kotlin.math.floor(serial).toLong()
            val secs = Math.round((serial - days) * 86400)
            return LocalDate.of(1899, 12, 30).plusDays(days).atStartOfDay().plusSeconds(secs)
                .let { if (secs == 0L) it.withHour(12) else it }
                .atZone(zone).toInstant().toEpochMilli()
        }
        dateTimeFormats.forEach { f -> runCatching { return LocalDateTime.parse(s, f).atZone(zone).toInstant().toEpochMilli() } }
        dateFormats.forEach { f -> runCatching { return LocalDate.parse(s, f).atTime(12, 0).atZone(zone).toInstant().toEpochMilli() } }
        return null
    }

    private fun parseAmount(raw: String): Long? {
        val bd = raw.trim().toBigDecimalOrNull()
            ?: raw.filter { it.isDigit() || it == '.' || it == '-' }.toBigDecimalOrNull() ?: return null
        return bd.multiply(BigDecimal(100)).setScale(0, RoundingMode.HALF_UP).toLong()
    }

    private fun guessType(name: String): String {
        val n = name.lowercase()
        return when {
            "card" in n || "credit" in n -> "card"
            "bank" in n -> "bank"
            "wallet" in n || "bkash" in n || "nagad" in n || "rocket" in n -> "wallet"
            else -> "cash"
        }
    }

    /** Imports an Excel (.xlsx) or CSV file; the format is detected from the file itself. */
    suspend fun importFile(ctx: Context, uri: Uri): ImportResult = withContext(Dispatchers.IO) {
        val bytes = (ctx.contentResolver.openInputStream(uri) ?: error("Couldn't open the file")).use { it.readBytes() }
        val rows = when {
            bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() -> Xlsx.read(bytes)
            bytes.size > 4 && bytes[0] == 0xD0.toByte() && bytes[1] == 0xCF.toByte() ->
                throw IllegalArgumentException("This is an old .xls file. Open it in Excel or Google Sheets, save it as .xlsx, then import that file.")
            else -> parseCsv(String(bytes, Charsets.UTF_8).removePrefix("\uFEFF"))
        }
        importRows(ctx, rows)
    }

    private val dateHeaders = listOf("date", "time", "date/time", "period", "day")
    private val amountHeaders = listOf("amount", "value", "sum", "bdt")

    private suspend fun importRows(ctx: Context, all: List<List<String>>): ImportResult {
        val dao = ctx.app().dao
        // Some exports put a title above the header row: find the real header in the first rows
        val headerIdx = all.take(10).indexOfFirst { r ->
            val cells = r.map { it.trim().lowercase() }
            cells.any { it in dateHeaders } && cells.any { c -> amountHeaders.any { c == it || c.startsWith(it) } }
        }.coerceAtLeast(0)
        val rows = all.drop(headerIdx)
        require(rows.size >= 2) { "The file has no transactions" }
        val header = rows.first().map { it.trim().lowercase() }
        fun col(vararg names: String): Int {
            val exact = header.indexOfFirst { it in names }
            return if (exact >= 0) exact else header.indexOfFirst { h -> names.any { h.startsWith(it) } }
        }
        val iDate = col(*dateHeaders.toTypedArray())
        val iType = col("type", "income/expense", "in/out", "kind")
        val iAcc = col("account", "accounts", "wallet")
        val iCat = col("category")
        val iSub = col("subcategory", "sub category", "sub-category")
        val iAmt = col(*amountHeaders.toTypedArray())
        val iNote = col("note", "memo", "description", "notes")
        require(iDate >= 0 && iAmt >= 0) { "Couldn't find Date and Amount columns" }

        val accounts = dao.allAccounts().associateBy { it.name.lowercase() }.toMutableMap()
        val cats = dao.allCategories()
        val tops = cats.filter { it.parentId == null }.associateBy { it.name.lowercase() to it.isIncome }.toMutableMap()
        val subs = cats.filter { it.parentId != null }.associateBy { it.parentId!! to it.name.lowercase() }.toMutableMap()
        fun keyOf(t: Txn) = "${t.date / 60000}|${t.amount}|${t.isIncome}|${t.accountId}|${t.categoryId}|${t.note}"
        val seen = dao.allTxns().map { keyOf(it) }.toMutableSet()

        val out = mutableListOf<Txn>()
        var dup = 0
        var skipped = 0
        for (r in rows.drop(1)) {
            fun get(i: Int) = if (i in r.indices) r[i].trim() else ""
            val date = parseDate(get(iDate))
            val signed = parseAmount(get(iAmt))
            if (date == null || signed == null || signed == 0L) { skipped++; continue }
            val typeText = get(iType).lowercase()
            if ("transfer" in typeText) { skipped++; continue }
            val isIncome = when {
                typeText.startsWith("inc") || typeText == "in" || typeText == "+" -> true
                typeText.startsWith("exp") || typeText == "out" || typeText == "-" -> false
                else -> false
            }
            val accName = get(iAcc).ifBlank { accounts.values.firstOrNull()?.name ?: "Cash" }
            val acc = accounts[accName.lowercase()] ?: Account(name = accName, type = guessType(accName)).let { a ->
                a.copy(id = dao.insertAccount(a)).also { accounts[accName.lowercase()] = it }
            }
            val catName = get(iCat).ifBlank { "Other" }
            val cat = tops[catName.lowercase() to isIncome] ?: Category(
                name = catName, isIncome = isIncome, color = Seed.palette[Math.floorMod(catName.lowercase().hashCode(), Seed.palette.size)],
            ).let { c -> c.copy(id = dao.insertCategory(c)).also { tops[catName.lowercase() to isIncome] = it } }
            val subName = get(iSub)
            val sub = if (subName.isBlank()) null else subs[cat.id to subName.lowercase()] ?: Category(
                name = subName, isIncome = isIncome, color = cat.color, parentId = cat.id,
            ).let { c -> c.copy(id = dao.insertCategory(c)).also { subs[cat.id to subName.lowercase()] = it } }

            val t = Txn(
                isIncome = isIncome, amount = kotlin.math.abs(signed), categoryId = cat.id, accountId = acc.id,
                note = get(iNote), date = date, subId = sub?.id,
            )
            if (!seen.add(keyOf(t))) { dup++; continue }
            out.add(t)
        }
        if (out.isNotEmpty()) dao.insertTxns(out)
        return ImportResult(out.size, dup, skipped, out.minOfOrNull { it.date }, out.maxOfOrNull { it.date })
    }

    // ---------- JSON backup ----------
    suspend fun backupJson(ctx: Context): String = withContext(Dispatchers.IO) {
        val app = ctx.app()
        val dao = app.dao
        val p = app.prefs
        JSONObject().apply {
            put("app", "MoneyManager")
            put("format", 2)
            put("createdAt", System.currentTimeMillis())
            put("settings", JSONObject().apply {
                put("currency", p.currency); put("name", p.name)
                put("reminderOn", p.reminderOn); put("reminderHour", p.reminderHour); put("reminderMinute", p.reminderMinute)
            })
            put("accounts", JSONArray(dao.allAccounts().map {
                JSONObject().put("id", it.id).put("name", it.name).put("initial", it.initial).put("type", it.type)
            }))
            put("categories", JSONArray(dao.allCategories().map {
                JSONObject().put("id", it.id).put("name", it.name).put("isIncome", it.isIncome).put("color", it.color)
                    .put("parentId", it.parentId ?: JSONObject.NULL)
            }))
            put("transactions", JSONArray(dao.allTxns().map {
                JSONObject().put("id", it.id).put("isIncome", it.isIncome).put("amount", it.amount)
                    .put("categoryId", it.categoryId).put("accountId", it.accountId).put("note", it.note)
                    .put("date", it.date).put("subId", it.subId ?: JSONObject.NULL)
            }))
            put("goals", JSONArray(dao.allGoals().map {
                JSONObject().put("id", it.id).put("name", it.name).put("target", it.target).put("saved", it.saved)
            }))
            put("bills", JSONArray(dao.billsList().map {
                JSONObject().put("id", it.id).put("name", it.name).put("amount", it.amount).put("dueDay", it.dueDay).put("paidMonth", it.paidMonth)
            }))
        }.toString()
    }

    suspend fun writeBackup(ctx: Context, uri: Uri) {
        val json = backupJson(ctx)
        withContext(Dispatchers.IO) { ctx.out(uri).bufferedWriter(Charsets.UTF_8).use { it.write(json) } }
        withContext(Dispatchers.Main) { ctx.app().prefs.lastBackup = System.currentTimeMillis() }
    }

    private fun JSONObject.longOrNull(k: String): Long? = if (isNull(k)) null else getLong(k)
    private fun <T> JSONArray?.mapObjects(f: (JSONObject) -> T): List<T> =
        if (this == null) emptyList() else (0 until length()).map { f(getJSONObject(it)) }

    /** Replaces everything in the app with the backup. Returns the number of transactions restored. */
    suspend fun restore(ctx: Context, uri: Uri): Int {
        val app = ctx.app()
        val text = withContext(Dispatchers.IO) { ctx.readText(uri) }
        val o = runCatching { JSONObject(text) }.getOrNull()
        require(o != null && o.optString("app") == "MoneyManager") { "This isn't a Money Manager backup file" }
        val accounts = o.optJSONArray("accounts").mapObjects {
            Account(it.getLong("id"), it.getString("name"), it.optLong("initial"), it.optString("type", "cash"))
        }
        require(accounts.isNotEmpty()) { "The backup has no accounts" }
        val categories = o.optJSONArray("categories").mapObjects {
            Category(it.getLong("id"), it.getString("name"), it.getBoolean("isIncome"), it.getLong("color"), it.longOrNull("parentId"))
        }
        val txns = o.optJSONArray("transactions").mapObjects {
            Txn(
                it.getLong("id"), it.getBoolean("isIncome"), it.getLong("amount"), it.getLong("categoryId"),
                it.getLong("accountId"), it.optString("note"), it.getLong("date"), it.longOrNull("subId"),
            )
        }
        val goals = o.optJSONArray("goals").mapObjects { Goal(it.getLong("id"), it.getString("name"), it.getLong("target"), it.optLong("saved")) }
        val bills = o.optJSONArray("bills").mapObjects {
            Bill(it.getLong("id"), it.getString("name"), it.getLong("amount"), it.getInt("dueDay"), it.optString("paidMonth"))
        }
        withContext(Dispatchers.IO) { app.dao.replaceAll(accounts, categories, txns, goals, bills) }
        withContext(Dispatchers.Main) {
            o.optJSONObject("settings")?.let { s ->
                app.prefs.currency = s.optString("currency", app.prefs.currency)
                app.prefs.name = s.optString("name", app.prefs.name)
                app.prefs.reminderOn = s.optBoolean("reminderOn", app.prefs.reminderOn)
                app.prefs.reminderHour = s.optInt("reminderHour", app.prefs.reminderHour)
                app.prefs.reminderMinute = s.optInt("reminderMinute", app.prefs.reminderMinute)
            }
            Reminder.schedule(ctx)
        }
        return txns.size
    }

    // ---------- Automatic daily backup into a folder the user picked ----------
    suspend fun autoBackup(ctx: Context): Boolean {
        val prefs = ctx.app().prefs
        val treeText = withContext(Dispatchers.Main) { prefs.backupTree }
        if (treeText.isBlank()) return false
        val tree = Uri.parse(treeText)
        val target = withContext(Dispatchers.IO) {
            val cr = ctx.contentResolver
            val rootId = DocumentsContract.getTreeDocumentId(tree)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, rootId)
            var found: Uri? = null
            cr.query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext()) {
                    if (c.getString(1) == AUTO_FILE) { found = DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)); break }
                }
            }
            found ?: DocumentsContract.createDocument(
                cr, DocumentsContract.buildDocumentUriUsingTree(tree, rootId), "application/json", AUTO_FILE,
            )
        } ?: return false
        writeBackup(ctx, target)
        return true
    }

    fun folderLabel(treeText: String): String {
        if (treeText.isBlank()) return ""
        val id = runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(treeText)) }.getOrDefault(treeText)
        return id.substringAfter(':').ifBlank { "Internal storage" }
    }
}
