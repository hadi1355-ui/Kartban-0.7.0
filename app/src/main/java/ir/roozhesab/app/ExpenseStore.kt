package ir.roozhesab.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Local-only encrypted expense store. Schema v2 adds encrypted sender and bank-name fields. */
class ExpenseStore(context: Context) : SQLiteOpenHelper(context, "roozhesab.db", null, 2) {
    private val crypto = LocalCrypto()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE expenses(id INTEGER PRIMARY KEY AUTOINCREMENT, amount BLOB NOT NULL, category BLOB NOT NULL, note BLOB NOT NULL, occurred_at INTEGER NOT NULL, fingerprint TEXT UNIQUE, bank_name BLOB, sender BLOB)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE expenses ADD COLUMN bank_name BLOB")
            db.execSQL("ALTER TABLE expenses ADD COLUMN sender BLOB")
        }
    }

    data class Expense(
        val id: Long, val amount: Long, val category: String, val note: String,
        val occurredAt: Long, val bankName: String = "", val sender: String = "", val fingerprint: String? = null
    )

    @Synchronized fun insert(amount: Long, category: String, note: String, at: Long, fingerprint: String? = null): Boolean {
        require(amount > 0)
        val values = ContentValues().apply {
            put("amount", crypto.encrypt(amount.toString()))
            put("category", crypto.encrypt(category))
            put("note", crypto.encrypt(note))
            put("occurred_at", at)
            if (fingerprint != null) put("fingerprint", fingerprint)
        }
        return writableDatabase.insertWithOnConflict("expenses", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L
    }

    /** Insert a newly seen SMS, or refresh only its machine-derived fields. User edits survive rescans. */
    @Synchronized fun upsertSms(
        amount: Long, occurredAt: Long, fingerprint: String, sender: String, bankName: String
    ): Boolean {
        require(amount > 0)
        val db = writableDatabase
        val values = ContentValues().apply {
            put("amount", crypto.encrypt(amount.toString()))
            put("occurred_at", occurredAt)
            if (sender.isNotBlank()) put("sender", crypto.encrypt(sender))
            if (bankName.isNotBlank()) put("bank_name", crypto.encrypt(bankName))
        }
        db.beginTransaction()
        try {
            val existingId = db.rawQuery("SELECT id FROM expenses WHERE fingerprint=? LIMIT 1", arrayOf(fingerprint)).use { c ->
                if (c.moveToFirst()) c.getLong(0) else null
            }
            if (existingId != null) {
                // Intentionally do NOT update category or note: these may have been edited by user.
                db.update("expenses", values, "id=?", arrayOf(existingId.toString()))
                db.setTransactionSuccessful()
                return false
            }
            values.put("category", crypto.encrypt("نیازمند دسته‌بندی"))
            values.put("note", crypto.encrypt("برداشت بانکی"))
            values.put("fingerprint", fingerprint)
            val inserted = db.insertWithOnConflict("expenses", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L
            db.setTransactionSuccessful()
            return inserted
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized fun all(): List<Expense> {
        val result = mutableListOf<Expense>()
        readableDatabase.rawQuery("SELECT id,amount,category,note,occurred_at,bank_name,sender,fingerprint FROM expenses ORDER BY occurred_at DESC", null).use { c ->
            while (c.moveToNext()) {
                result += Expense(
                    c.getLong(0), crypto.decrypt(c.getBlob(1)).toLong(), crypto.decrypt(c.getBlob(2)),
                    crypto.decrypt(c.getBlob(3)), c.getLong(4),
                    c.getBlob(5)?.let { crypto.decrypt(it) }.orEmpty(),
                    c.getBlob(6)?.let { crypto.decrypt(it) }.orEmpty(),
                    c.getString(7)
                )
            }
        }
        return result
    }


    /** Replace all local records after a user-confirmed restore from a validated backup. */
    @Synchronized fun replaceAll(items: List<Expense>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("expenses", null, null)
            items.forEach { item ->
                require(item.amount > 0 && item.occurredAt > 0)
                val values = ContentValues().apply {
                    if (item.id > 0) put("id", item.id)
                    put("amount", crypto.encrypt(item.amount.toString()))
                    put("category", crypto.encrypt(item.category))
                    put("note", crypto.encrypt(item.note))
                    put("occurred_at", item.occurredAt)
                    if (item.fingerprint != null) put("fingerprint", item.fingerprint)
                    if (item.bankName.isNotBlank()) put("bank_name", crypto.encrypt(item.bankName))
                    if (item.sender.isNotBlank()) put("sender", crypto.encrypt(item.sender))
                }
                db.insertOrThrow("expenses", null, values)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    /** Portable JSON backup. The exported file is readable and must be kept private. */
    @Synchronized fun exportBackup(settings: SettingsStore): String {
        val root = JSONObject().put("format", "kartban-backup").put("formatVersion", 1)
            .put("createdAt", System.currentTimeMillis())
        val rows = JSONArray()
        all().forEach { item ->
            rows.put(JSONObject().put("id", item.id).put("amount", item.amount)
                .put("category", item.category).put("note", item.note)
                .put("occurredAt", item.occurredAt).put("bankName", item.bankName)
                .put("sender", item.sender).put("fingerprint", item.fingerprint ?: JSONObject.NULL))
        }
        root.put("expenses", rows).put("settings", settings.toBackupJson())
        return root.toString(2)
    }

    /** Validate the entire file before replacing data; returns the restored expense count. */
    @Synchronized fun importBackup(raw: String, settings: SettingsStore): Int {
        require(raw.length <= 25_000_000) { "حجم فایل پشتیبان بیش از حد مجاز است." }
        val root = JSONObject(raw)
        require(root.optString("format") == "kartban-backup" && root.optInt("formatVersion") == 1) { "قالب فایل پشتیبان معتبر نیست." }
        val rows = root.getJSONArray("expenses")
        require(rows.length() <= 100000) { "تعداد رکوردهای فایل غیرعادی است." }
        val parsed = ArrayList<Expense>(rows.length())
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val amount = row.getLong("amount")
            val at = row.getLong("occurredAt")
            require(amount > 0 && at > 0) { "اطلاعات یکی از هزینه‌ها معتبر نیست." }
            val restoredId = row.optLong("id", 0)
            require(restoredId >= 0) { "شناسه یکی از هزینه‌ها معتبر نیست." }
            val fp = if (row.isNull("fingerprint")) null else row.optString("fingerprint").takeIf { it.isNotBlank() }
            parsed += Expense(restoredId, amount, row.optString("category", "سایر"),
                row.optString("note", ""), at, row.optString("bankName", ""), row.optString("sender", ""), fp)
        }
        val settingsJson = root.optJSONObject("settings") ?: JSONObject()
        replaceAll(parsed)
        settings.restoreFromBackup(settingsJson)
        return parsed.size
    }

    @Synchronized fun delete(id: Long) { writableDatabase.delete("expenses", "id=?", arrayOf(id.toString())) }

    @Synchronized fun update(id: Long, amount: Long, category: String, note: String) {
        require(amount > 0)
        val values = ContentValues().apply {
            put("amount", crypto.encrypt(amount.toString()))
            put("category", crypto.encrypt(category))
            put("note", crypto.encrypt(note))
        }
        writableDatabase.update("expenses", values, "id=?", arrayOf(id.toString()))
    }
}

private class LocalCrypto {
    private val alias = "roozhesab.local.expenses.v1"
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }
    fun encrypt(value: String): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv; val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return ByteBuffer.allocate(4 + iv.size + encrypted.size).putInt(iv.size).put(iv).put(encrypted).array()
    }
    fun decrypt(value: ByteArray): String {
        val buffer = ByteBuffer.wrap(value); val ivSize = buffer.int
        require(ivSize in 12..16 && buffer.remaining() > ivSize)
        val iv = ByteArray(ivSize).also(buffer::get); val encrypted = ByteArray(buffer.remaining()).also(buffer::get)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }
}
