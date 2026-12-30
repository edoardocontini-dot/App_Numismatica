package it.contini.numismatica.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.security.MessageDigest

/**
 * Local storage: the collection plus caches of Numista answers (to save API requests).
 * Small answers live in the `cache` table; big ones (the ~2.7 MB issuer list) live in files,
 * because Android cannot read a database row larger than its 2 MB CursorWindow
 * ("Row too big to fit into CursorWindow").
 */
class Db(context: Context) : SQLiteOpenHelper(context, "numismatica.db", null, 4) {

    private val bigDir = File(context.filesDir, "http-cache")

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE owned (
                type_id INTEGER PRIMARY KEY,
                title TEXT NOT NULL,
                category TEXT NOT NULL,
                issuer_code TEXT NOT NULL,
                issuer_name TEXT NOT NULL,
                min_year INTEGER,
                max_year INTEGER,
                thumb TEXT,
                composition TEXT,
                demonetized INTEGER,
                quantity INTEGER NOT NULL DEFAULT 1,
                grade TEXT NOT NULL DEFAULT '',
                notes TEXT NOT NULL DEFAULT '',
                issue_year TEXT NOT NULL DEFAULT '',
                added_at INTEGER NOT NULL,
                purchase_price REAL,
                purchase_date TEXT NOT NULL DEFAULT '',
                provenance TEXT NOT NULL DEFAULT '',
                mintage INTEGER
            )
            """.trimIndent()
        )
        db.execSQL("CREATE TABLE cache (url TEXT PRIMARY KEY, body TEXT NOT NULL, fetched_at INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE owned ADD COLUMN purchase_price REAL")
            db.execSQL("ALTER TABLE owned ADD COLUMN purchase_date TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE owned ADD COLUMN provenance TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE owned ADD COLUMN mintage INTEGER")
        }
        if (oldVersion < 4) {
            // Rows too big to be read back (the issuer list saved by versions up to 1.0.9)
            db.execSQL("DELETE FROM cache WHERE length(body) > $MAX_ROW_CHARS")
        }
    }

    // ---------- cache ----------

    /** Cached body regardless of age (used by the Excel export to avoid new requests). */
    fun cachedAnyAge(url: String): String? = cachedSince(url, 0L)

    fun cached(url: String, maxAgeMs: Long): String? = cachedSince(url, System.currentTimeMillis() - maxAgeMs)

    private fun cachedSince(url: String, minTime: Long): String? {
        val f = bigFile(url)
        if (f.isFile) {
            return if (f.lastModified() > minTime) runCatching { f.readText() }.getOrNull() else null
        }
        return try {
            readableDatabase.rawQuery(
                "SELECT body FROM cache WHERE url = ? AND fetched_at > ?",
                arrayOf(url, minTime.toString())
            ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (e: RuntimeException) {
            // e.g. SQLiteBlobTooBigException: drop the unreadable row and fetch again
            runCatching { writableDatabase.delete("cache", "url = ?", arrayOf(url)) }
            null
        }
    }

    fun putCache(url: String, body: String) {
        val f = bigFile(url)
        if (body.length > MAX_ROW_CHARS) {
            bigDir.mkdirs()
            val tmp = File(bigDir, f.name + ".tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
            writableDatabase.delete("cache", "url = ?", arrayOf(url))
        } else {
            if (f.exists()) f.delete()
            val v = ContentValues().apply {
                put("url", url); put("body", body); put("fetched_at", System.currentTimeMillis())
            }
            writableDatabase.insertWithOnConflict("cache", null, v, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    private fun bigFile(url: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(bigDir, "$hash.json")
    }

    // ---------- collection ----------

    fun allOwned(): List<OwnedItem> =
        readableDatabase.rawQuery("SELECT * FROM owned ORDER BY issuer_name COLLATE NOCASE, min_year, title", null)
            .use { c -> buildList { while (c.moveToNext()) add(c.toOwned()) } }

    fun upsertOwned(item: OwnedItem) {
        writableDatabase.insertWithOnConflict("owned", null, item.toValues(), SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteOwned(typeId: Long) {
        writableDatabase.delete("owned", "type_id = ?", arrayOf(typeId.toString()))
    }

    fun replaceAllOwned(items: List<OwnedItem>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("owned", null, null)
            items.forEach { db.insertWithOnConflict("owned", null, it.toValues(), SQLiteDatabase.CONFLICT_REPLACE) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun OwnedItem.toValues() = ContentValues().apply {
        put("type_id", typeId)
        put("title", title)
        put("category", category)
        put("issuer_code", issuerCode)
        put("issuer_name", issuerName)
        if (minYear != null) put("min_year", minYear) else putNull("min_year")
        if (maxYear != null) put("max_year", maxYear) else putNull("max_year")
        put("thumb", thumb)
        put("composition", composition)
        if (demonetized != null) put("demonetized", if (demonetized) 1 else 0) else putNull("demonetized")
        put("quantity", quantity)
        put("grade", grade)
        put("notes", notes)
        put("issue_year", issueYear)
        put("added_at", addedAt)
        if (purchasePrice != null) put("purchase_price", purchasePrice) else putNull("purchase_price")
        put("purchase_date", purchaseDate)
        put("provenance", provenance)
        if (mintage != null) put("mintage", mintage) else putNull("mintage")
    }

    private fun Cursor.toOwned(): OwnedItem {
        fun s(col: String) = getColumnIndexOrThrow(col).let { if (isNull(it)) null else getString(it) }
        fun i(col: String) = getColumnIndexOrThrow(col).let { if (isNull(it)) null else getInt(it) }
        return OwnedItem(
            typeId = getLong(getColumnIndexOrThrow("type_id")),
            title = s("title") ?: "",
            category = s("category") ?: "",
            issuerCode = s("issuer_code") ?: "",
            issuerName = s("issuer_name") ?: "",
            minYear = i("min_year"),
            maxYear = i("max_year"),
            thumb = s("thumb"),
            composition = s("composition"),
            demonetized = i("demonetized")?.let { it == 1 },
            quantity = i("quantity") ?: 1,
            grade = s("grade") ?: "",
            notes = s("notes") ?: "",
            issueYear = s("issue_year") ?: "",
            addedAt = getLong(getColumnIndexOrThrow("added_at")),
            purchasePrice = getColumnIndexOrThrow("purchase_price").let { if (isNull(it)) null else getDouble(it) },
            purchaseDate = s("purchase_date") ?: "",
            provenance = s("provenance") ?: "",
            mintage = getColumnIndexOrThrow("mintage").let { if (isNull(it)) null else getLong(it) },
        )
    }

    companion object {
        /** Bodies longer than this go to a file (a CursorWindow holds 2 MB, i.e. ~1M UTF-16 chars). */
        const val MAX_ROW_CHARS = 300_000
    }
}
