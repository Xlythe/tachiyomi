package eu.kanade.tachiyomi.di

import android.app.ActivityManager
import android.app.Application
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
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.DependencyGraph
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metro.createGraphFactory
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.extension.interactor.TrustExtension
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.tachiyomi.core.security.SecurityPreferences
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
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.source.AndroidSourceManager
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.util.system.isDevFlavor
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import nl.adaptivity.xmlutil.XmlDeclMode
import nl.adaptivity.xmlutil.core.XmlVersion
import nl.adaptivity.xmlutil.serialization.XML
import tachiyomi.core.preference.AndroidPreferenceStore
import tachiyomi.core.preference.PreferenceStore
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
import tachiyomi.data.source.StubSourceRepositoryImpl
import tachiyomi.domain.backup.service.BackupPreferences
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.repository.StubSourceRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.source.local.image.LocalCoverManager
import tachiyomi.source.local.io.LocalSourceFileSystem
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektModule
import uy.kohesive.injekt.api.InjektRegistrar
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.addSingletonFactory
import uy.kohesive.injekt.api.get

@DependencyGraph(AppScope::class)
internal interface AppGraph {
    val sqlDriver: SqlDriver
    val database: Database
    val databaseHandler: DatabaseHandler
    val json: Json
    val xml: XML
    val protoBuf: ProtoBuf
    val uniFileTempFileManager: UniFileTempFileManager
    val chapterCache: ChapterCache
    val coverCache: CoverCache
    val networkHelper: NetworkHelper
    val javaScriptEngine: JavaScriptEngine
    val sourceManager: SourceManager
    val stubSourceRepository: StubSourceRepository
    val extensionManager: ExtensionManager
    val downloadProvider: DownloadProvider
    val downloadManager: DownloadManager
    val downloadCache: DownloadCache
    val trackerManager: TrackerManager
    val delayedTrackingStore: DelayedTrackingStore
    val imageSaver: ImageSaver
    val storageFolderProvider: AndroidStorageFolderProvider
    val localSourceFileSystem: LocalSourceFileSystem
    val localCoverManager: LocalCoverManager
    val storageManager: StorageManager
    val preferences: PreferenceStore
    val networkPreferences: NetworkPreferences
    val sourcePreferences: SourcePreferences
    val securityPreferences: SecurityPreferences
    val libraryPreferences: LibraryPreferences
    val readerPreferences: ReaderPreferences
    val trackPreferences: TrackPreferences
    val downloadPreferences: DownloadPreferences
    val backupPreferences: BackupPreferences
    val storagePreferences: StoragePreferences
    val uiPreferences: UiPreferences
    val basePreferences: BasePreferences

    @DependencyGraph.Factory
    fun interface Factory {
        fun create(@Provides app: Application): AppGraph
    }

    @Provides
    @SingleIn(AppScope::class)
    fun provideSqlDriver(app: Application): SqlDriver = createSqlDriver(app)

    @Provides
    @SingleIn(AppScope::class)
    fun provideDatabase(driver: SqlDriver): Database = Database(
        driver = driver,
        historyAdapter = History.Adapter(last_readAdapter = DateColumnAdapter),
        mangasAdapter = Mangas.Adapter(
            genreAdapter = StringListColumnAdapter,
            update_strategyAdapter = UpdateStrategyColumnAdapter,
        ),
    )

    @Provides
    @SingleIn(AppScope::class)
    fun provideDatabaseHandler(
        database: Database,
        driver: SqlDriver,
    ): DatabaseHandler = AndroidDatabaseHandler(database, driver)

    @Provides
    @SingleIn(AppScope::class)
    fun provideJson(): Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Provides
    @SingleIn(AppScope::class)
    fun provideXml(): XML = XML {
        defaultPolicy { ignoreUnknownChildren() }
        autoPolymorphic = true
        xmlDeclMode = XmlDeclMode.Charset
        indent = 2
        xmlVersion = XmlVersion.XML10
    }

    @Provides
    @SingleIn(AppScope::class)
    fun provideProtoBuf(): ProtoBuf = ProtoBuf

    @Provides
    @SingleIn(AppScope::class)
    fun provideUniFileTempFileManager(app: Application): UniFileTempFileManager = UniFileTempFileManager(app)

    @Provides
    @SingleIn(AppScope::class)
    fun provideChapterCache(app: Application, json: Json): ChapterCache = ChapterCache(app, json)

    @Provides
    @SingleIn(AppScope::class)
    fun provideCoverCache(app: Application): CoverCache = CoverCache(app)

    @Provides
    @SingleIn(AppScope::class)
    fun provideNetworkHelper(
        app: Application,
        preferences: NetworkPreferences,
    ): NetworkHelper = NetworkHelper(app, preferences)

    @Provides
    @SingleIn(AppScope::class)
    fun provideJavaScriptEngine(app: Application): JavaScriptEngine = JavaScriptEngine(app)

    @Provides
    @SingleIn(AppScope::class)
    fun provideSourceManager(
        app: Application,
        extensions: ExtensionManager,
        repository: StubSourceRepository,
    ): SourceManager = AndroidSourceManager(app, extensions, repository)

    @Provides
    @SingleIn(AppScope::class)
    fun provideStubSourceRepository(handler: DatabaseHandler): StubSourceRepository = StubSourceRepositoryImpl(handler)

    @Provides
    @SingleIn(AppScope::class)
    fun provideExtensionManager(
        app: Application,
        preferences: SourcePreferences,
        chapterCache: ChapterCache,
    ): ExtensionManager = ExtensionManager(app, preferences, Injekt.get<TrustExtension>(), chapterCache)

    @Provides
    @SingleIn(AppScope::class)
    fun provideDownloadProvider(app: Application): DownloadProvider = DownloadProvider(app)

    @Provides
    @SingleIn(AppScope::class)
    fun provideDownloadManager(app: Application): DownloadManager = DownloadManager(app)

    @Provides
    @SingleIn(AppScope::class)
    fun provideDownloadCache(app: Application): DownloadCache = DownloadCache(app)

    @Provides
    @SingleIn(AppScope::class)
    fun provideTrackerManager(): TrackerManager = TrackerManager()

    @Provides
    @SingleIn(AppScope::class)
    fun provideDelayedTrackingStore(app: Application): DelayedTrackingStore = DelayedTrackingStore(app)

    @Provides
    @SingleIn(AppScope::class)
    fun provideImageSaver(app: Application): ImageSaver = ImageSaver(app)

    @Provides
    @SingleIn(AppScope::class)
    fun provideStorageFolderProvider(app: Application): AndroidStorageFolderProvider = AndroidStorageFolderProvider(app)

    @Provides
    @SingleIn(AppScope::class)
    fun provideLocalSourceFileSystem(
        storageManager: StorageManager,
    ): LocalSourceFileSystem = LocalSourceFileSystem(storageManager)

    @Provides
    @SingleIn(AppScope::class)
    fun provideLocalCoverManager(
        app: Application,
        fileSystem: LocalSourceFileSystem,
    ): LocalCoverManager = LocalCoverManager(app, fileSystem)

    @Provides
    @SingleIn(AppScope::class)
    fun provideStorageManager(
        app: Application,
        preferences: StoragePreferences,
    ): StorageManager = StorageManager(app, preferences)

    @Provides
    @SingleIn(AppScope::class)
    fun providePreferences(app: Application): PreferenceStore = AndroidPreferenceStore(app)

    @Provides
    @SingleIn(AppScope::class)
    fun provideNetworkPreferences(
        preferences: PreferenceStore,
    ): NetworkPreferences = NetworkPreferences(preferenceStore = preferences, verboseLogging = isDevFlavor)

    @Provides
    @SingleIn(AppScope::class)
    fun provideSourcePreferences(preferences: PreferenceStore): SourcePreferences = SourcePreferences(preferences)

    @Provides
    @SingleIn(AppScope::class)
    fun provideSecurityPreferences(preferences: PreferenceStore): SecurityPreferences = SecurityPreferences(preferences)

    @Provides
    @SingleIn(AppScope::class)
    fun provideLibraryPreferences(preferences: PreferenceStore): LibraryPreferences = LibraryPreferences(preferences)

    @Provides
    @SingleIn(AppScope::class)
    fun provideReaderPreferences(preferences: PreferenceStore): ReaderPreferences = ReaderPreferences(preferences)

    @Provides
    @SingleIn(AppScope::class)
    fun provideTrackPreferences(preferences: PreferenceStore): TrackPreferences = TrackPreferences(preferences)

    @Provides
    @SingleIn(AppScope::class)
    fun provideDownloadPreferences(preferences: PreferenceStore): DownloadPreferences = DownloadPreferences(preferences)

    @Provides
    @SingleIn(AppScope::class)
    fun provideBackupPreferences(preferences: PreferenceStore): BackupPreferences = BackupPreferences(preferences)

    @Provides
    @SingleIn(AppScope::class)
    fun provideStoragePreferences(
        folderProvider: AndroidStorageFolderProvider,
        preferences: PreferenceStore,
    ): StoragePreferences = StoragePreferences(folderProvider = folderProvider, preferenceStore = preferences)

    @Provides
    @SingleIn(AppScope::class)
    fun provideUiPreferences(preferences: PreferenceStore): UiPreferences = UiPreferences(preferences)

    @Provides
    @SingleIn(AppScope::class)
    fun provideBasePreferences(
        app: Application,
        preferences: PreferenceStore,
    ): BasePreferences = BasePreferences(app, preferences)
}

internal class AppModule(private val app: Application) : InjektModule {

    val graph = createGraphFactory<AppGraph.Factory>().create(app)

    override fun InjektRegistrar.registerInjectables() {
        addSingleton(app)
        // Legacy app callers and installed extensions share the same instances as the compiled graph.
        addSingletonFactory { graph.sqlDriver }
        addSingletonFactory { graph.database }
        addSingletonFactory { graph.databaseHandler }
        addSingletonFactory { graph.json }
        addSingletonFactory { graph.xml }
        addSingletonFactory { graph.protoBuf }
        addSingletonFactory { graph.uniFileTempFileManager }
        addSingletonFactory { graph.chapterCache }
        addSingletonFactory { graph.coverCache }
        addSingletonFactory { graph.networkHelper }
        addSingletonFactory { graph.javaScriptEngine }
        addSingletonFactory { graph.sourceManager }
        addSingletonFactory { graph.stubSourceRepository }
        addSingletonFactory { graph.extensionManager }
        addSingletonFactory { graph.downloadProvider }
        addSingletonFactory { graph.downloadManager }
        addSingletonFactory { graph.downloadCache }
        addSingletonFactory { graph.trackerManager }
        addSingletonFactory { graph.delayedTrackingStore }
        addSingletonFactory { graph.imageSaver }
        addSingletonFactory { graph.storageFolderProvider }
        addSingletonFactory { graph.localSourceFileSystem }
        addSingletonFactory { graph.localCoverManager }
        addSingletonFactory { graph.storageManager }
        addSingletonFactory { graph.preferences }
        addSingletonFactory { graph.networkPreferences }
        addSingletonFactory { graph.sourcePreferences }
        addSingletonFactory { graph.securityPreferences }
        addSingletonFactory { graph.libraryPreferences }
        addSingletonFactory { graph.readerPreferences }
        addSingletonFactory { graph.trackPreferences }
        addSingletonFactory { graph.downloadPreferences }
        addSingletonFactory { graph.backupPreferences }
        addSingletonFactory { graph.storagePreferences }
        addSingletonFactory { graph.uiPreferences }
        addSingletonFactory { graph.basePreferences }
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
            coalesce(
                CASE WHEN EXISTS (SELECT 1 FROM excluded_scanlators WHERE manga_id = M._id)
                THEN (
                    SELECT max(H.last_read)
                    FROM history H JOIN chapters CH ON H.chapter_id = CH._id
                    WHERE H.manga_id = M._id
                    AND NOT EXISTS (
                        SELECT 1 FROM excluded_scanlators
                        WHERE manga_id = M._id AND scanlator = CH.scanlator
                    )
                )
                ELSE (SELECT max(H.last_read) FROM history H WHERE H.manga_id = M._id)
                END,
                0
            ) AS lastRead,
            coalesce(C.bookmarkCount, 0) AS bookmarkCount,
            coalesce(MC.category_id, 0) AS category
        FROM mangas M
        LEFT JOIN(
            SELECT
                chapters.manga_id,
                count(*) AS total,
                sum(read) AS readCount,
                coalesce(max(chapters.date_upload), 0) AS latestUpload,
                coalesce(max(chapters.date_fetch), 0) AS fetchedAt,
                sum(chapters.bookmark) AS bookmarkCount
            FROM chapters
            LEFT JOIN excluded_scanlators
            ON chapters.manga_id = excluded_scanlators.manga_id
            AND chapters.scanlator = excluded_scanlators.scanlator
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
