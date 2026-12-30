package it.contini.numismatica.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs on a real Android emulator: checks that big Numista answers (the ~2.7 MB issuer list)
 * can be saved and read back, which failed up to 1.0.9 with "Row too big to fit into CursorWindow".
 */
@RunWith(AndroidJUnit4::class)
class DbCacheTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun clean() {
        context.deleteDatabase("numismatica.db")
        context.filesDir.resolve("http-cache").deleteRecursively()
    }

    @Test
    fun bigAnswerIsStoredAndReadBack() {
        val db = Db(context)
        val big = "{\"issuers\":[" + "{\"code\":\"x\",\"name\":\"Ünïcødé €\"},".repeat(80_000) + "{}]}"
        db.putCache("https://api.numista.com/v3/issuers?lang=it", big)
        assertEquals(big, db.cached("https://api.numista.com/v3/issuers?lang=it", 60_000))
        assertEquals(big, db.cachedAnyAge("https://api.numista.com/v3/issuers?lang=it"))
        // a fresh helper (= app restarted) still finds it
        assertEquals(big.length, Db(context).cached("https://api.numista.com/v3/issuers?lang=it", 60_000)?.length)
    }

    @Test
    fun smallAnswersStayInTheDatabase() {
        val db = Db(context)
        db.putCache("small", "{\"a\":1}")
        assertEquals("{\"a\":1}", db.cached("small", 60_000))
        assertNull(db.cached("missing", 60_000))
    }

    @Test
    fun expiredAnswerIsNotReturned() {
        val db = Db(context)
        db.putCache("small", "{\"a\":1}")
        Thread.sleep(20)
        assertNull(db.cached("small", 1))
        val big = "y".repeat(400_000)
        db.putCache("big", big)
        Thread.sleep(1100) // file times can have 1 s resolution
        assertNull(db.cached("big", 1))
        assertEquals(big.length, db.cachedAnyAge("big")?.length)
    }

    @Test
    fun oversizedRowFromOldVersionIsDroppedInsteadOfCrashing() {
        val db = Db(context)
        // what versions up to 1.0.9 wrote: the whole issuer list in one row
        val v = ContentValues().apply {
            put("url", "legacy"); put("body", "z".repeat(3_000_000)); put("fetched_at", System.currentTimeMillis())
        }
        db.writableDatabase.insertWithOnConflict("cache", null, v, SQLiteDatabase.CONFLICT_REPLACE)
        assertNull(db.cached("legacy", 60_000))
        // and it was removed, so the next download can be saved normally
        db.writableDatabase.rawQuery("SELECT COUNT(*) FROM cache WHERE url = 'legacy'", null).use {
            it.moveToFirst(); assertEquals(0, it.getInt(0))
        }
        db.putCache("legacy", "ok")
        assertEquals("ok", db.cached("legacy", 60_000))
    }

    @Test
    fun upgradeFromVersion3RemovesOversizedRows() {
        // build a version-3 database like the one on the phone today
        context.openOrCreateDatabase("numismatica.db", 0, null).use { raw ->
            raw.execSQL(
                "CREATE TABLE owned (type_id INTEGER PRIMARY KEY, title TEXT NOT NULL, category TEXT NOT NULL, " +
                    "issuer_code TEXT NOT NULL, issuer_name TEXT NOT NULL, min_year INTEGER, max_year INTEGER, thumb TEXT, " +
                    "composition TEXT, demonetized INTEGER, quantity INTEGER NOT NULL DEFAULT 1, grade TEXT NOT NULL DEFAULT '', " +
                    "notes TEXT NOT NULL DEFAULT '', issue_year TEXT NOT NULL DEFAULT '', added_at INTEGER NOT NULL, " +
                    "purchase_price REAL, purchase_date TEXT NOT NULL DEFAULT '', provenance TEXT NOT NULL DEFAULT '', mintage INTEGER)"
            )
            raw.execSQL("CREATE TABLE cache (url TEXT PRIMARY KEY, body TEXT NOT NULL, fetched_at INTEGER NOT NULL)")
            raw.execSQL("INSERT INTO owned (type_id, title, category, issuer_code, issuer_name, added_at) VALUES (1, '500 Lire', 'coin', 'italie', 'Italy', 0)")
            val v = ContentValues().apply {
                put("url", "issuers"); put("body", "z".repeat(3_000_000)); put("fetched_at", System.currentTimeMillis())
            }
            raw.insert("cache", null, v)
            raw.execSQL("INSERT INTO cache VALUES ('small', 'ok', ${System.currentTimeMillis()})")
            raw.version = 3
        }
        val db = Db(context)
        assertEquals(1, db.allOwned().size) // the collection is kept
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM cache WHERE url = 'issuers'", null).use {
            it.moveToFirst(); assertEquals(0, it.getInt(0))
        }
        assertEquals("ok", db.cached("small", 60_000))
    }
}
