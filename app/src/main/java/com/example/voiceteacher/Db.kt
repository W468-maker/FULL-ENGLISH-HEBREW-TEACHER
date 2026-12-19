package com.example.voiceteacher

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** מסד נתונים מקומי: אוצר מילים, טעויות, שיעורים ופרופיל התלמידה. */
class Db(context: Context) : SQLiteOpenHelper(context.applicationContext, "teacher.db", null, 1) {

    data class Word(val word: String, val hebrew: String, val example: String, val box: Int)
    data class Mistake(val wrong: String, val right: String, val category: String, val count: Int)
    data class Stats(val lessons: Int, val minutes: Int, val words: Int, val mastered: Int, val due: Int)

    companion object {
        private const val HOUR = 60L * 60L * 1000L
        private const val DAY = 24L * HOUR
        // מרווחי חזרה לפי "קופסה" (שיטת לייטנר)
        private val INTERVALS = longArrayOf(6 * HOUR, DAY, 3 * DAY, 7 * DAY, 21 * DAY, 60 * DAY)
        private const val MAX_BOX = 5
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE vocab (id INTEGER PRIMARY KEY AUTOINCREMENT, word TEXT NOT NULL UNIQUE, " +
                "hebrew TEXT, example TEXT, learned_at INTEGER, last_seen INTEGER, " +
                "box INTEGER DEFAULT 0, next_review INTEGER DEFAULT 0)"
        )
        db.execSQL(
            "CREATE TABLE mistakes (id INTEGER PRIMARY KEY AUTOINCREMENT, wrong TEXT NOT NULL, right TEXT NOT NULL, " +
                "category TEXT, count INTEGER DEFAULT 1, last_seen INTEGER, UNIQUE(wrong, right))"
        )
        db.execSQL(
            "CREATE TABLE lessons (id INTEGER PRIMARY KEY AUTOINCREMENT, started INTEGER, " +
                "duration_sec INTEGER DEFAULT 0, tail TEXT)"
        )
        db.execSQL("CREATE TABLE profile (k TEXT PRIMARY KEY, v TEXT)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // גרסה 1 בלבד כרגע. שינויי סכמה עתידיים יתווספו כאן בלי למחוק נתונים.
    }

    private fun now() = System.currentTimeMillis()

    // ---------- אוצר מילים ----------

    @Synchronized
    fun saveWord(word: String, hebrew: String, example: String) {
        val w = word.trim().lowercase()
        if (w.isEmpty()) return
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("word", w)
            put("hebrew", hebrew.trim())
            put("example", example.trim())
            put("learned_at", now())
            put("last_seen", now())
            put("box", 0)
            put("next_review", now() + HOUR / 2)
        }
        val id = db.insertWithOnConflict("vocab", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        if (id == -1L) {
            // המילה כבר קיימת: מרעננים רק את זמן הנראות ומשלימים תרגום חסר
            db.execSQL(
                "UPDATE vocab SET last_seen=?, hebrew=CASE WHEN ?<>'' THEN ? ELSE hebrew END WHERE word=?",
                arrayOf<Any>(now(), hebrew.trim(), hebrew.trim(), w)
            )
        }
    }

    @Synchronized
    fun markReview(word: String, remembered: Boolean) {
        val w = word.trim().lowercase()
        val db = writableDatabase
        var box = -1
        db.rawQuery("SELECT box FROM vocab WHERE word=?", arrayOf(w)).use { if (it.moveToFirst()) box = it.getInt(0) }
        if (box < 0) return
        val newBox = if (remembered) minOf(box + 1, MAX_BOX) else maxOf(box - 2, 0)
        db.execSQL(
            "UPDATE vocab SET box=?, next_review=?, last_seen=? WHERE word=?",
            arrayOf<Any>(newBox, now() + INTERVALS[newBox], now(), w)
        )
    }

    @Synchronized
    fun dueWords(limit: Int): List<Word> {
        val out = ArrayList<Word>()
        readableDatabase.rawQuery(
            "SELECT word, hebrew, example, box FROM vocab WHERE next_review<=? ORDER BY box ASC, next_review ASC LIMIT ?",
            arrayOf(now().toString(), limit.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(Word(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getInt(3)))
        }
        return out
    }

    @Synchronized
    fun recentWords(limit: Int): List<Word> {
        val out = ArrayList<Word>()
        readableDatabase.rawQuery(
            "SELECT word, hebrew, example, box FROM vocab ORDER BY learned_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(Word(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getInt(3)))
        }
        return out
    }

    // ---------- טעויות ----------

    @Synchronized
    fun saveMistake(wrong: String, right: String, category: String) {
        val w = wrong.trim()
        val r = right.trim()
        if (w.isEmpty() || r.isEmpty()) return
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("wrong", w)
            put("right", r)
            put("category", category.trim())
            put("count", 1)
            put("last_seen", now())
        }
        val id = db.insertWithOnConflict("mistakes", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        if (id == -1L) {
            db.execSQL(
                "UPDATE mistakes SET count=count+1, last_seen=? WHERE wrong=? AND right=?",
                arrayOf<Any>(now(), w, r)
            )
        }
    }

    @Synchronized
    fun topMistakes(limit: Int): List<Mistake> {
        val out = ArrayList<Mistake>()
        readableDatabase.rawQuery(
            "SELECT wrong, right, category, count FROM mistakes ORDER BY count DESC, last_seen DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(Mistake(c.getString(0), c.getString(1), c.getString(2) ?: "", c.getInt(3)))
        }
        return out
    }

    // ---------- פרופיל ----------

    @Synchronized
    fun setProfile(key: String, value: String) {
        val cv = ContentValues().apply { put("k", key); put("v", value.trim()) }
        writableDatabase.insertWithOnConflict("profile", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun getProfile(key: String): String? {
        readableDatabase.rawQuery("SELECT v FROM profile WHERE k=?", arrayOf(key)).use {
            if (it.moveToFirst()) return it.getString(0)?.ifBlank { null }
        }
        return null
    }

    // ---------- שיעורים ----------

    @Synchronized
    fun startLesson(): Long {
        val cv = ContentValues().apply { put("started", now()); put("duration_sec", 0) }
        return writableDatabase.insert("lessons", null, cv)
    }

    @Synchronized
    fun addLessonTime(id: Long, seconds: Long, tail: String) {
        writableDatabase.execSQL(
            "UPDATE lessons SET duration_sec=duration_sec+?, tail=? WHERE id=?",
            arrayOf<Any>(seconds, tail, id)
        )
    }

    @Synchronized
    fun lastTail(): String? {
        readableDatabase.rawQuery(
            "SELECT tail FROM lessons WHERE tail IS NOT NULL AND tail<>'' ORDER BY id DESC LIMIT 1", null
        ).use { if (it.moveToFirst()) return it.getString(0) }
        return null
    }

    @Synchronized
    fun stats(): Stats {
        fun scalar(sql: String, args: Array<String>? = null): Int =
            readableDatabase.rawQuery(sql, args).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        return Stats(
            lessons = scalar("SELECT COUNT(*) FROM lessons WHERE duration_sec>30"),
            minutes = scalar("SELECT COALESCE(SUM(duration_sec),0)/60 FROM lessons"),
            words = scalar("SELECT COUNT(*) FROM vocab"),
            mastered = scalar("SELECT COUNT(*) FROM vocab WHERE box>=4"),
            due = scalar("SELECT COUNT(*) FROM vocab WHERE next_review<=?", arrayOf(now().toString()))
        )
    }
}
