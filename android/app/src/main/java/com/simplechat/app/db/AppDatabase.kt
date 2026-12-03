package com.simplechat.app.db

// [FLESH]

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ConversationEntity::class,
        MessageEntity::class,
        PresetEntity::class,
        ConversationPresetEntity::class,
        CompactionEntity::class,
        DraftEntity::class,
        AttachmentRefEntity::class,
        TagEntity::class,
        TagSummaryEntity::class,
        TagLinkEntity::class,
        MessageTagEntity::class,
        MessageInputProcessingEntity::class,
    ],
    // v2：messages 从「槽位」改成「树」（slotIndex → parentId）
    // v3：messages 增加 attachments（图片 / 纯文本附件）
    // v4：messages 增加 model（记下这条是哪个模型写的）
    // v5：新增 drafts（未发送的输入草稿）
    // v6：drafts 增加 title（「新对话」的待用标题）
    // v7：messages 增加 timeline / stopReason（Anthropic 兼容通道的内容块时间线）
    // v8：新增 attachment_refs（落盘图片的引用，删会话时据此清理文件）
    // v9：附件可被多个会话引用（分叉后删除原会话不能丢图）
    // v10：消息记录 prompt 缓存命中量（用量与余额页按命中/未命中分别计价）
    // v22：新增 tag_links（标签共现，用于「相关标签」）
    // v26：messages 增加 contentKind（协议消息标记：正文空、只有过程块）
    // v27：新增 message_tags（多对多）+ tags.status（active/superseded）
    // v28：新增 message_input_processing（A 侧折叠与撤回的文本对）
    version = 28,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun conversationDao(): ConversationDao

    abstract fun messageDao(): MessageDao

    abstract fun presetDao(): PresetDao

    abstract fun conversationPresetDao(): ConversationPresetDao

    abstract fun compactionDao(): CompactionDao

    abstract fun draftDao(): DraftDao

    abstract fun attachmentRefDao(): AttachmentRefDao

    abstract fun tagDao(): TagDao

    abstract fun tagSummaryDao(): TagSummaryDao

    abstract fun tagLinkDao(): TagLinkDao

    abstract fun messageTagDao(): MessageTagDao

    abstract fun messageInputProcessingDao(): MessageInputProcessingDao

    companion object {

        /**
         * v2 → v3：只加一列，纯增量。
         *
         * ⚠️ **每次改 schema 都必须配一条显式 Migration。**
         *
         * 这里原本是 `fallbackToDestructiveMigration(dropAllTables = true)` ——
         * 开发期图省事，但它意味着"用户升级一次 App，全部对话凭空消失"。
         * 用户真机上已经有成篇的稿子，这个代价不能接受。
         * 宁可让它崩（看得见、能修），也不能让它静默清库。
         */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN attachments TEXT")
            }
        }

        /**
         * v3 → v4：加一列 `model`，纯增量。
         *
         * 只给**新生成的消息**写得进去 —— 老消息这一列是 NULL，
         * 界面上就不显示模型名（而不是显示一个猜的），这是刻意的：
         * 老会话里可能混着好几个模型，硬填一个反而是假信息。
         */
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN model TEXT")
            }
        }

        /**
         * v4 → v5：新增 `drafts` 表，纯增量。
         *
         * 会话里没发出去的输入草稿。⚠️ SQL 必须和 Room 生成的 schema **逐字对齐**
         * （列序、NOT NULL、主键写法都算），否则升级时的 schema 校验会当场崩。
         */
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `drafts` (" +
                        "`conversationId` TEXT NOT NULL, " +
                        "`text` TEXT NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`conversationId`))"
                )
            }
        }

        /**
         * v5 → v6：`drafts` 加一列 `title`，纯增量。
         *
         * 「新对话」的待用标题 —— 用户在发出第一条消息之前就起好了名，而那时会话行
         * 还不存在。与草稿同一个处境，一起记在 `drafts` 里。
         */
        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE drafts ADD COLUMN title TEXT")
            }
        }

        /**
         * v6 → v7：`messages` 加两列，纯增量。
         *
         * - `timeline`：Anthropic 兼容通道的内容块时间线（JSON），null 表示这条回复
         *   没有结构（OpenAI 兼容通道、或升级前的老消息）。
         * - `stopReason`：结束原因，续写能力与安全拒绝的收尾都依赖它。
         *
         * 老消息两列都是 NULL —— 界面照旧走「思考栏 + 正文」的老渲染，
         * 不需要回填，也无从回填（信息当初就没收到）。
         */
        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN timeline TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN stopReason TEXT")
            }
        }

        /**
         * v7 → v8：新增落盘图片的引用表。
         *
         * 只加表、不动老数据。**旧的图片仍在 `messages.attachments` 里内联**
         * （历史数据不迁移，读写两条路并存），所以升级不会丢图，也不会变大。
         */
        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `attachment_refs` (" +
                        "`path` TEXT NOT NULL, " +
                        "`conversationId` TEXT NOT NULL, " +
                        "PRIMARY KEY(`path`))",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_attachment_refs_conversationId` " +
                        "ON `attachment_refs` (`conversationId`)",
                )
            }
        }

        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE `attachment_refs_new` (`path` TEXT NOT NULL, `conversationId` TEXT NOT NULL, PRIMARY KEY(`path`, `conversationId`))")
                db.execSQL("INSERT INTO attachment_refs_new(path, conversationId) SELECT path, conversationId FROM attachment_refs")
                db.execSQL("DROP TABLE attachment_refs")
                db.execSQL("ALTER TABLE attachment_refs_new RENAME TO attachment_refs")
                db.execSQL("CREATE INDEX `index_attachment_refs_conversationId` ON attachment_refs(`conversationId`)")
            }
        }

        /** v9 → v10：只加一列，老消息保持 null（= 那轮没有服务端用量，界面按"未知"处理）。 */
        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN tokens_cache_hit INTEGER")
            }
        }

        private val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN imageGeneration INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN imageRequest TEXT")
            }
        }

        private val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE conversations ADD COLUMN wallpaperOverride TEXT")
            }
        }

        private val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 回收站：只加列，老数据为 NULL（= 不在回收站）
                db.execSQL("ALTER TABLE conversations ADD COLUMN deletedAt INTEGER")
            }
        }

        private val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tags ADD COLUMN strength REAL NOT NULL DEFAULT 1.0")
                db.execSQL("ALTER TABLE tags ADD COLUMN readCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tags ADD COLUMN lastReadAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tags ADD COLUMN lastDecayAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "ALTER TABLE tags ADD COLUMN depth TEXT NOT NULL DEFAULT 'summary'"
                )
            }
        }

        /** v22：标签共现表。故意不加外键——删标签时由调用方清这里。 */
        /** 最近原文与最后归入时间：老标签两条都空，等价于「没记录」。 */
        internal val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tags ADD COLUMN recentMessages TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE tags ADD COLUMN lastSeenAt INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** 协议消息标记：老数据一律 text（正文为空的协议消息当时还不存在）。 */
        internal val MIGRATION_25_26 = object : Migration(25, 26) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN contentKind TEXT NOT NULL DEFAULT 'text'")
            }
        }

        /** 标签的 mentions 列与归入计数；老标签没有这些数据，给默认值。 */
        internal val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tags ADD COLUMN mentions TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE tags ADD COLUMN msgCount INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** 命令回执标记：老数据一律 0（都不是回执）。 */
        internal val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE messages ADD COLUMN receipt INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        internal val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS tag_links (
                        fromTag TEXT NOT NULL,
                        toTag TEXT NOT NULL,
                        coCount INTEGER NOT NULL DEFAULT 0,
                        updatedAt INTEGER NOT NULL,
                        PRIMARY KEY (fromTag, toTag)
                    )
                    """.trimIndent()
                )
            }
        }

        internal val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS tag_summaries (
                        id TEXT NOT NULL PRIMARY KEY,
                        tagId TEXT NOT NULL,
                        level INTEGER NOT NULL,
                        text TEXT NOT NULL,
                        sourceRefs TEXT NOT NULL,
                        createdAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_tag_summaries_tagId ON tag_summaries(tagId)")
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_tag_summaries_tagId_level " +
                        "ON tag_summaries(tagId, level)"
                )
                db.execSQL("ALTER TABLE tags ADD COLUMN summary TEXT")
                db.execSQL("ALTER TABLE tags ADD COLUMN negativeCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tags ADD COLUMN currentLevel INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tags ADD COLUMN lastCompressedAt INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS tags (
                        id TEXT NOT NULL PRIMARY KEY,
                        name TEXT NOT NULL,
                        description TEXT,
                        embedding BLOB NOT NULL,
                        createdAt INTEGER NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("ALTER TABLE messages ADD COLUMN tagId TEXT")
            }
        }

        private val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 补救会把正文整段换掉，原回答留一列供折叠展示
                db.execSQL("ALTER TABLE messages ADD COLUMN originalContent TEXT")
            }
        }

        private val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Early development databases could report v15 without wallpaperOverride.
                val hasWallpaper = db.query("PRAGMA table_info(conversations)").use { columns ->
                    val name = columns.getColumnIndexOrThrow("name")
                    generateSequence { if (columns.moveToNext()) columns.getString(name) else null }
                        .any { it == "wallpaperOverride" }
                }
                if (!hasWallpaper) db.execSQL("ALTER TABLE conversations ADD COLUMN wallpaperOverride TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN trashedAt INTEGER")
                db.execSQL("ALTER TABLE messages ADD COLUMN trashOperationId TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN isDeletedNode INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Some development builds added the column before bumping user_version.
                val exists = db.query("PRAGMA table_info(messages)").use { columns ->
                    val nameIndex = columns.getColumnIndexOrThrow("name")
                    generateSequence { if (columns.moveToNext()) columns.getString(nameIndex) else null }
                        .any { it == "versionGroup" }
                }
                if (!exists) db.execSQL("ALTER TABLE messages ADD COLUMN versionGroup TEXT")
            }
        }

        private val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE conversations ADD COLUMN memoryEnabled INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE drafts ADD COLUMN memoryEnabled INTEGER NOT NULL DEFAULT 1")
            }
        }

        /** v27：message_tags 多对多表 + tags.status 列。 */
        internal val MIGRATION_26_27 = object : Migration(26, 27) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `message_tags` (" +
                        "`messageId` TEXT NOT NULL, " +
                        "`tagId` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`messageId`, `tagId`))"
                )
                // 回填：旧 messages 行的 tagId 就是主标签关联，不迁移则升级后
                // 标签-消息多对多关系全丢（旧列保留兼容，新代码走 message_tags）。
                db.execSQL(
                    "INSERT OR IGNORE INTO `message_tags` (`messageId`, `tagId`, `createdAt`) " +
                        "SELECT id, tagId, createdAt FROM messages WHERE tagId IS NOT NULL"
                )
                db.execSQL("ALTER TABLE tags ADD COLUMN status TEXT NOT NULL DEFAULT 'active'")
            }
        }

        /** v28：message_input_processing（A 侧折叠与撤回的文本对落库）。 */
        internal val MIGRATION_27_28 = object : Migration(27, 28) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `message_input_processing` (" +
                        "`messageId` TEXT NOT NULL, " +
                        "`version` INTEGER NOT NULL, " +
                        "`originalText` TEXT NOT NULL, " +
                        "`processedText` TEXT NOT NULL, " +
                        "`processedAt` INTEGER NOT NULL, " +
                        "`isActive` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`messageId`, `version`))"
                )
                // 部分唯一索引：同一 messageId 至多一条 isActive=1（新库由 DAO 的
                // deactivate-then-insert 保证，索引覆盖升级路径）。
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_mip_active` " +
                        "ON `message_input_processing` (`messageId`) WHERE `isActive` = 1"
                )
            }
        }

        fun build(context: Context, name: String = "simplechat.db"): AppDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                AppDatabase::class.java,
                name,
            )
                .addMigrations(
                    MIGRATION_2_3,
                    MIGRATION_3_4,
                    MIGRATION_4_5,
                    MIGRATION_5_6,
                    MIGRATION_6_7,
                    MIGRATION_7_8,
                    MIGRATION_8_9,
                    MIGRATION_9_10,
                    MIGRATION_10_11,
                    MIGRATION_11_12,
                    MIGRATION_12_13,
                    MIGRATION_13_14,
                    MIGRATION_14_15,
                    MIGRATION_15_16,
                    MIGRATION_16_17,
                    MIGRATION_17_18,
                    MIGRATION_18_19,
                    MIGRATION_19_20,
                    MIGRATION_20_21,
                    MIGRATION_21_22,
                    MIGRATION_22_23,
                    MIGRATION_23_24,
                    MIGRATION_24_25,
                    MIGRATION_25_26,
                    MIGRATION_26_27,
                    MIGRATION_27_28,
                )
                .build()
    }
}
