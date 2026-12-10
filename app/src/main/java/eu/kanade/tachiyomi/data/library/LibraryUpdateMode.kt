package eu.kanade.tachiyomi.data.library

internal enum class LibraryUpdateMode {
    RECENT,
    FULL,
    ;

    fun canRun(isCharging: Boolean): Boolean = this == RECENT || isCharging

    companion object {
        fun forManualRefresh(isCharging: Boolean): LibraryUpdateMode = if (isCharging) FULL else RECENT

        fun chargingIntervalHours(regularIntervalHours: Int): Long = maxOf(24, regularIntervalHours).toLong()
    }
}
