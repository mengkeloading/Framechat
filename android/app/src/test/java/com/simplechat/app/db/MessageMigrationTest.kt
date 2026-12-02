package com.simplechat.app.db

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** v25 → v26：messages 增加 contentKind 列，老数据回填 text。 */
@RunWith(RobolectricTestRunner::class)
@Ignore("Robolectric 与 targetSdk 37 不兼容，CI 运行时失败；待修复后恢复")
class MessageMigrationTest {

    @Test
    fun migrationAddsContentKindAndKeepsRows() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(null)
            .callback(object : SupportSQLiteOpenHelper.Callback(25) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    // v25 的 messages 形状（迁移所需的最小集合）
                    db.execSQL(
                        """
                        CREATE TABLE messages (
                            id TEXT NOT NULL PRIMARY KEY,
                            conversationId TEXT NOT NULL,
                            parentId TEXT NOT NULL,
                            variantIndex INTEGER NOT NULL,
                            active INTEGER NOT NULL,
                            role TEXT NOT NULL,
                            content TEXT NOT NULL,
                            attachments TEXT,
                            reasoning TEXT,
                            originalContent TEXT,
                            tagId TEXT,
                            receipt INTEGER NOT NULL DEFAULT 0,
                            status TEXT NOT NULL,
                            errorMessage TEXT,
                            model TEXT,
                            excluded INTEGER NOT NULL DEFAULT 0,
                            thinkingMs INTEGER,
                            ttftMs INTEGER,
                            tps REAL,
                            tokens_in INTEGER,
                            tokens_out INTEGER,
                            tokens_cache_hit INTEGER,
                            timeline TEXT,
                            stopReason TEXT,
                            imageGeneration INTEGER NOT NULL DEFAULT 0,
                            imageRequest TEXT
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        "INSERT INTO messages (id, conversationId, parentId, variantIndex, active, role, content, status) " +
                            "VALUES ('m1', 'c1', 'p1', 0, 1, 'assistant', '老回复', 'DONE')"
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()

        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        val raw = helper.writableDatabase
        AppDatabase.MIGRATION_25_26.migrate(raw)

        // 老行还在，新列回填 text
        raw.query("SELECT content, contentKind FROM messages").use { c ->
            c.moveToFirst()
            assertEquals("老回复", c.getString(0))
            assertEquals("text", c.getString(1))
        }
    }
}
