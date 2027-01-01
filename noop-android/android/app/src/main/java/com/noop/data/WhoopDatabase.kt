package com.noop.data

import android.content.Context
import com.noop.core.StorePort
import com.noop.push.PushDao

/** Process host for the typed core store. Room files from older builds are adopted by CoreRoomAdoption. */
class WhoopDatabase private constructor() {
    private val dao: WhoopDao = StoreWhoopDao(StorePort)

    fun whoopDao(): WhoopDao = dao

    fun pushDao(): PushDao = PushDao(StorePort)

    companion object {
        /** The Room store's file name in earlier builds; only `CoreRoomAdoption` and the Test Centre look for it. */
        const val DB_NAME = "noop_whoop.db"

        /** The last Room schema version (42), kept for the migration-step trace the Test Centre logs. */
        const val SCHEMA_VERSION = 42

        @Volatile
        private var instance: WhoopDatabase? = null

        /** Process-wide singleton. Safe to call from any thread. */
        fun get(context: Context): WhoopDatabase =
            instance ?: synchronized(this) {
                instance ?: run {
                    StorePort.attach(context)
                    WhoopDatabase().also { instance = it }
                }
            }
    }
}
