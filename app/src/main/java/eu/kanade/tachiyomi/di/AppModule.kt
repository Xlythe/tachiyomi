package eu.kanade.tachiyomi.di

import android.app.ActivityManager
import android.app.Application
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteConcurrencyModel.MultipleReadersSingleWriter
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteConfiguration
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteConnectionFactory
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteDatabaseType
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteDriver
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.saver.ImageSaver
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.network.JavaScriptEngine
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.AndroidSourceManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import nl.adaptivity.xmlutil.XmlDeclMode
import nl.adaptivity.xmlutil.core.XmlVersion
import nl.adaptivity.xmlutil.serialization.XML
import tachiyomi.core.storage.AndroidStorageFolderProvider
import tachiyomi.core.storage.UniFileTempFileManager
import tachiyomi.data.AndroidDatabaseHandler
import tachiyomi.data.Database
import tachiyomi.data.DatabaseHandler
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.History
import tachiyomi.data.Mangas
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.image.LocalCoverManager
import tachiyomi.source.local.io.LocalSourceFileSystem
import uy.kohesive.injekt.api.InjektModule
import uy.kohesive.injekt.api.InjektRegistrar
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.addSingletonFactory
import uy.kohesive.injekt.api.get

class AppModule(val app: Application) : InjektModule {

    private val sqlDriver by lazy { createSqlDriver(app) }

    override fun InjektRegistrar.registerInjectables() {
        addSingleton(app)

        addSingletonFactory<SqlDriver> { sqlDriver }
        addSingletonFactory {
            Database(
                driver = get(),
                historyAdapter = History.Adapter(
                    last_readAdapter = DateColumnAdapter,
                ),
                mangasAdapter = Mangas.Adapter(
                    genreAdapter = StringListColumnAdapter,
                    update_strategyAdapter = UpdateStrategyColumnAdapter,
                ),
            )
        }
        addSingletonFactory<DatabaseHandler> { AndroidDatabaseHandler(get(), get()) }

        addSingletonFactory {
            Json {
                ignoreUnknownKeys = true
                explicitNulls = false
            }
        }
        addSingletonFactory {
            XML {
                defaultPolicy {
                    ignoreUnknownChildren()
                }
                autoPolymorphic = true
                xmlDeclMode = XmlDeclMode.Charset
                indent = 2
                xmlVersion = XmlVersion.XML10
            }
        }
        addSingletonFactory<ProtoBuf> {
            ProtoBuf
        }

        addSingletonFactory { UniFileTempFileManager(app) }

        addSingletonFactory { ChapterCache(app, get()) }
        addSingletonFactory { CoverCache(app) }

        addSingletonFactory { NetworkHelper(app, get()) }
        addSingletonFactory { JavaScriptEngine(app) }

        addSingletonFactory<SourceManager> { AndroidSourceManager(app, get(), get()) }
        addSingletonFactory { ExtensionManager(app) }

        addSingletonFactory { DownloadProvider(app) }
        addSingletonFactory { DownloadManager(app) }
        addSingletonFactory { DownloadCache(app) }

        addSingletonFactory { TrackerManager() }
        addSingletonFactory { DelayedTrackingStore(app) }

        addSingletonFactory { ImageSaver(app) }

        addSingletonFactory { AndroidStorageFolderProvider(app) }
        addSingletonFactory { LocalSourceFileSystem(get()) }
        addSingletonFactory { LocalCoverManager(app, get()) }
        addSingletonFactory { StorageManager(app, get()) }

        // Asynchronously init expensive components for a faster cold start
        ContextCompat.getMainExecutor(app).execute {
            get<NetworkHelper>()

            get<SourceManager>()

            get<Database>()

            get<DownloadManager>()
        }
    }
}

private fun createSqlDriver(app: Application): SqlDriver {
    val databasePath = app.getDatabasePath("tachiyomi.db")
    val isLowRam = app.getSystemService<ActivityManager>()?.isLowRamDevice == true
    return AndroidxSqliteDriver(
        connectionFactory = object : AndroidxSqliteConnectionFactory {
            override val driver: SQLiteDriver = BundledSQLiteDriver()

            override fun createConnection(name: String): SQLiteConnection {
                return driver.open(name).apply { execSQL("PRAGMA busy_timeout = 3000") }
            }
        },
        databaseType = AndroidxSqliteDatabaseType.FileProvider {
            databasePath.parentFile?.mkdirs()
            databasePath.absolutePath
        },
        schema = Database.Schema,
        configuration = AndroidxSqliteConfiguration(
            isForeignKeyConstraintsEnabled = true,
            isForeignKeyConstraintsCheckedAfterCreateOrUpdate = false,
            concurrencyModel = MultipleReadersSingleWriter(isWal = true, walCount = if (isLowRam) 1 else 4),
        ),
        onOpen = { repairInterimCustomTitleMigration() },
    )
}

private fun SqlDriver.repairInterimCustomTitleMigration() {
    fun hasColumn(table: String, column: String): Boolean {
        return executeQuery(
            identifier = null,
            sql = "PRAGMA table_info($table)",
            mapper = { cursor ->
                var found = false
                while (!found && cursor.next().value) {
                    found = cursor.getString(1) == column
                }
                QueryResult.Value(found)
            },
            parameters = 0,
        ).value
    }

    // An interim build reused migration 28 for chapter-title editing.
    if (!hasColumn("mangas", "custom_title")) {
        execute(null, "ALTER TABLE mangas ADD COLUMN custom_title TEXT", 0)
    }
    if (hasColumn("libraryView", "custom_title")) return

    execute(null, "DROP VIEW IF EXISTS libraryView", 0)
    execute(
        null,
        """
        CREATE VIEW libraryView AS
        SELECT
            M.*,
            coalesce(C.total, 0) AS totalCount,
            coalesce(C.readCount, 0) AS readCount,
            coalesce(C.latestUpload, 0) AS latestUpload,
            coalesce(C.fetchedAt, 0) AS chapterFetchedAt,
            coalesce(C.lastRead, 0) AS lastRead,
            coalesce(C.bookmarkCount, 0) AS bookmarkCount,
            coalesce(MC.category_id, 0) AS category
        FROM mangas M
        LEFT JOIN(
            SELECT
                chapters.manga_id,
                count(*) AS total,
                sum(read) AS readCount,
                coalesce(max(chapters.date_upload), 0) AS latestUpload,
                coalesce(max(history.last_read), 0) AS lastRead,
                coalesce(max(chapters.date_fetch), 0) AS fetchedAt,
                sum(chapters.bookmark) AS bookmarkCount
            FROM chapters
            LEFT JOIN excluded_scanlators
            ON chapters.manga_id = excluded_scanlators.manga_id
            AND chapters.scanlator = excluded_scanlators.scanlator
            LEFT JOIN history
            ON chapters._id = history.chapter_id
            WHERE excluded_scanlators.scanlator IS NULL
            AND chapters.manga_id IN (SELECT _id FROM mangas WHERE favorite = 1)
            GROUP BY chapters.manga_id
        ) AS C
        ON M._id = C.manga_id
        LEFT JOIN mangas_categories AS MC
        ON MC.manga_id = M._id
        WHERE M.favorite = 1
        """.trimIndent(),
        0,
    )
}
