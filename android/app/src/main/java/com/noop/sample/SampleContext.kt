package com.noop.sample

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.ContextParams
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.PowerManager
import android.os.Process
import android.system.Os
import android.util.Log
import android.view.Display
import androidx.annotation.RequiresApi
import com.noop.data.StoreFile
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.util.concurrent.Executor

/**
 * What the app gets for a context in the sample's process.
 *
 * Sample mode is the app itself, in a process of its own (`:sample`, `com.noop.ui.SampleActivity`). There,
 * `NoopApplication.attachBaseContext` and the activity's put this in place of the phone's context, so every file the live
 * code opens is another file than the user's:
 *
 * - databases, files, files kept out of backups, and caches are under one folder, `no_backup/sample`;
 * - every settings name starts with `sample.`, because Android keeps settings files in one fixed place.
 *
 * Files are half of it. An alarm, a notification, a job, a widget and a service belong to the app, not to a process: to
 * cancel an alarm here would be to cancel the user's own. So everything that reaches one of those through a context is
 * refused here, and the core's own requests go nowhere ([open]). The code that sends something out of the app asks [inSample]
 * first, and says so on its row. This is what holds when one of them forgets.
 */
@SuppressLint("UnspecifiedRegisterReceiverFlag") // the receiver overloads pass on the flags they were given
internal class SampleContext private constructor(base: Context) : ContextWrapper(base) {
    private val root = File(base.noBackupFilesDir, FOLDER)

    private fun folder(name: String): File = File(root, name).apply { mkdirs() }

    // ---- Files ----

    override fun getDataDir(): File = root
    override fun getFilesDir(): File = folder("files")
    override fun getNoBackupFilesDir(): File = folder("no_backup")
    override fun getCacheDir(): File = folder("cache")
    override fun getCodeCacheDir(): File = folder("code_cache")
    override fun getDir(name: String, mode: Int): File = folder("app_$name")

    override fun getFileStreamPath(name: String): File = File(getFilesDir(), name)
    override fun fileList(): Array<String> = getFilesDir().list() ?: emptyArray()
    override fun openFileInput(name: String): FileInputStream = FileInputStream(getFileStreamPath(name))
    override fun openFileOutput(name: String, mode: Int): FileOutputStream =
        FileOutputStream(getFileStreamPath(name), (mode and Context.MODE_APPEND) != 0)
    override fun deleteFile(name: String): Boolean = getFileStreamPath(name).delete()

    // Shared storage has no place that is the sample's own, so here there is none.
    override fun getExternalFilesDir(type: String?): File? = null
    override fun getExternalFilesDirs(type: String?): Array<File> = emptyArray()
    override fun getExternalCacheDir(): File? = null
    override fun getExternalCacheDirs(): Array<File> = emptyArray()
    @Deprecated("Deprecated in Java")
    override fun getExternalMediaDirs(): Array<File> = emptyArray()
    override fun getObbDir(): File? = null
    override fun getObbDirs(): Array<File> = emptyArray()

    // ---- Databases ----

    override fun getDatabasePath(name: String): File {
        val asked = File(name)
        if (!asked.isAbsolute) return File(folder("databases"), name)
        if (!asked.path.startsWith(root.path + File.separator)) throw Refusal("a database outside its own folder")
        return asked
    }

    override fun databaseList(): Array<String> = folder("databases").list() ?: emptyArray()

    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
        openOrCreateDatabase(name, mode, factory, null)

    override fun openOrCreateDatabase(
        name: String,
        mode: Int,
        factory: SQLiteDatabase.CursorFactory?,
        errorHandler: DatabaseErrorHandler?,
    ): SQLiteDatabase {
        var flags = SQLiteDatabase.CREATE_IF_NECESSARY
        if ((mode and Context.MODE_ENABLE_WRITE_AHEAD_LOGGING) != 0) flags = flags or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING
        if ((mode and Context.MODE_NO_LOCALIZED_COLLATORS) != 0) flags = flags or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        return SQLiteDatabase.openDatabase(getDatabasePath(name).path, factory, flags, errorHandler ?: StoreFile.keepsTheFile)
    }

    override fun deleteDatabase(name: String): Boolean = SQLiteDatabase.deleteDatabase(getDatabasePath(name))
    override fun moveDatabaseFrom(sourceContext: Context, name: String): Boolean = false

    // ---- Settings ----

    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        super.getSharedPreferences(PREFIX + name, mode)
    override fun deleteSharedPreferences(name: String): Boolean = super.deleteSharedPreferences(PREFIX + name)
    override fun moveSharedPreferencesFrom(sourceContext: Context, name: String): Boolean = false

    // ---- Contexts made from this one: the phone answers with its own, so each is wrapped again ----

    override fun createConfigurationContext(overrideConfiguration: Configuration): Context =
        of(super.createConfigurationContext(overrideConfiguration))
    override fun createDeviceProtectedStorageContext(): Context = of(super.createDeviceProtectedStorageContext())
    override fun createDisplayContext(display: Display): Context = of(super.createDisplayContext(display))
    override fun createContextForSplit(splitName: String): Context = of(super.createContextForSplit(splitName))
    override fun createPackageContext(packageName: String, flags: Int): Context =
        super.createPackageContext(packageName, flags).let { if (packageName == getPackageName()) of(it) else it }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun createAttributionContext(attributionTag: String?): Context = of(super.createAttributionContext(attributionTag))

    @RequiresApi(Build.VERSION_CODES.R)
    override fun createWindowContext(type: Int, options: Bundle?): Context = of(super.createWindowContext(type, options))

    @RequiresApi(Build.VERSION_CODES.S)
    override fun createWindowContext(display: Display, type: Int, options: Bundle?): Context =
        of(super.createWindowContext(display, type, options))

    @RequiresApi(Build.VERSION_CODES.S)
    override fun createContext(contextParams: ContextParams): Context = of(super.createContext(contextParams))

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    override fun createDeviceContext(deviceId: Int): Context = of(super.createDeviceContext(deviceId))

    // ---- What belongs to the whole app, or is outside it ----

    /**
     * Bluetooth and the paired-device service are answered with "this phone has none", which every caller reads. The
     * others are taken for granted by their callers, so asking for one is refused out loud.
     */
    override fun getSystemService(name: String): Any? = when (name) {
        Context.BLUETOOTH_SERVICE, Context.COMPANION_DEVICE_SERVICE -> null
        Context.ALARM_SERVICE, Context.JOB_SCHEDULER_SERVICE, Context.NOTIFICATION_SERVICE,
        Context.APPWIDGET_SERVICE, HEALTH_CONNECT_SERVICE -> throw Refusal(name)
        else -> super.getSystemService(name)
    }

    // The user may have allowed the camera and the microphone for their own data. The sample sees and hears nothing.
    override fun checkPermission(permission: String, pid: Int, uid: Int): Int =
        if (permission in CLOSED) PackageManager.PERMISSION_DENIED else super.checkPermission(permission, pid, uid)
    override fun checkSelfPermission(permission: String): Int =
        if (permission in CLOSED) PackageManager.PERMISSION_DENIED else super.checkSelfPermission(permission)
    override fun checkCallingOrSelfPermission(permission: String): Int =
        if (permission in CLOSED) PackageManager.PERMISSION_DENIED else super.checkCallingOrSelfPermission(permission)

    // Stopping counts too: the service that holds the strap is the user's own, in the other process.
    override fun startService(service: Intent): ComponentName? = off("a service", null)
    override fun startForegroundService(service: Intent): ComponentName? = off("a service", null)
    override fun stopService(name: Intent): Boolean = off("a service", false)
    override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean = off("a service", false)

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun bindService(service: Intent, flags: Int, executor: Executor, conn: ServiceConnection): Boolean =
        off("a service", false)

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    override fun bindService(service: Intent, conn: ServiceConnection, flags: Context.BindServiceFlags): Boolean =
        off("a service", false)

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    override fun bindService(
        service: Intent,
        flags: Context.BindServiceFlags,
        executor: Executor,
        conn: ServiceConnection,
    ): Boolean = off("a service", false)

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun bindIsolatedService(
        service: Intent,
        flags: Int,
        instanceName: String,
        executor: Executor,
        conn: ServiceConnection,
    ): Boolean = off("a service", false)

    /** Nothing was ever bound. */
    override fun unbindService(conn: ServiceConnection) = Unit

    override fun startActivity(intent: Intent) = off("another page", Unit)
    override fun startActivity(intent: Intent, options: Bundle?) = off("another page", Unit)
    override fun startActivities(intents: Array<Intent>) = off("another page", Unit)
    override fun startActivities(intents: Array<Intent>, options: Bundle?) = off("another page", Unit)

    override fun sendBroadcast(intent: Intent) = off("a broadcast", Unit)
    override fun sendBroadcast(intent: Intent, receiverPermission: String?) = off("a broadcast", Unit)
    override fun sendOrderedBroadcast(intent: Intent, receiverPermission: String?) = off("a broadcast", Unit)
    override fun sendOrderedBroadcast(
        intent: Intent,
        receiverPermission: String?,
        resultReceiver: BroadcastReceiver?,
        scheduler: Handler?,
        initialCode: Int,
        initialData: String?,
        initialExtras: Bundle?,
    ) = off("a broadcast", Unit)

    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? =
        if (mayHear(filter)) super.registerReceiver(receiver, filter) else off("a receiver", null)
    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, flags: Int): Intent? =
        if (mayHear(filter)) super.registerReceiver(receiver, filter, flags) else off("a receiver", null)
    override fun registerReceiver(
        receiver: BroadcastReceiver?,
        filter: IntentFilter,
        broadcastPermission: String?,
        scheduler: Handler?,
    ): Intent? =
        if (mayHear(filter)) super.registerReceiver(receiver, filter, broadcastPermission, scheduler) else off("a receiver", null)
    override fun registerReceiver(
        receiver: BroadcastReceiver?,
        filter: IntentFilter,
        broadcastPermission: String?,
        scheduler: Handler?,
        flags: Int,
    ): Intent? =
        if (mayHear(filter)) {
            super.registerReceiver(receiver, filter, broadcastPermission, scheduler, flags)
        } else {
            off("a receiver", null)
        }

    override fun unregisterReceiver(receiver: BroadcastReceiver) {
        try {
            super.unregisterReceiver(receiver)
        } catch (_: IllegalArgumentException) {
            // It was refused above, so the phone does not know it.
        }
    }

    /** The phone's clock, zone and battery. Nothing the radio says, and nothing another part of the app says. */
    private fun mayHear(filter: IntentFilter): Boolean =
        (0 until filter.countActions()).all { filter.getAction(it) in HEARD }

    private fun <T> off(what: String, answer: T): T {
        Log.i(TAG, "off in the sample: $what")
        return answer
    }

    /** Something in the sample's process asked for a part of the app that is off there. */
    class Refusal(what: String) : IllegalStateException("off in the sample: $what")

    companion object {
        /** How the sample's process name ends, as the manifest declares it for `SampleActivity`. */
        const val PROCESS_SUFFIX: String = ":sample"

        private const val TAG = "SampleContext"
        private const val FOLDER = "sample"
        private const val PREFIX = "sample."

        /** `Context.HEALTHCONNECT_SERVICE`, which only Android 14 has. */
        private const val HEALTH_CONNECT_SERVICE = "healthconnect"

        /** Held for as long as the sample's process lives. It says that the files are in use, and is never deleted. */
        private const val LOCK_FILE = "in-use"

        private const val NOWHERE = "http://127.0.0.1:9"

        /** Permissions the sample does not have, whatever the user allowed the app. */
        private val CLOSED = setOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

        private val HEARD = setOf(
            Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIME_TICK, Intent.ACTION_DATE_CHANGED,
            Intent.ACTION_BATTERY_CHANGED, PowerManager.ACTION_POWER_SAVE_MODE_CHANGED,
        )

        @Volatile private var lock: FileLock? = null

        /** The sample's folder in the sample's process; null in every other one. */
        @Volatile private var ownFolder: File? = null

        fun isSampleProcessName(name: String?): Boolean = name != null && name.endsWith(PROCESS_SUFFIX)

        /** [base] with the sample's files behind it. */
        fun of(base: Context): SampleContext = base as? SampleContext ?: SampleContext(base)

        /**
         * The first thing the sample's process does, before anything opens a file: it takes the folder for itself and deletes
         * what an earlier sample left. So a sample that was killed, also while it was filled, is never opened again.
         */
        fun open(base: Context): SampleContext {
            val own = SampleContext(base)
            own.root.mkdirs()
            lock = runCatching { RandomAccessFile(File(own.root, LOCK_FILE), "rw").channel.lock() }
                .onFailure { Log.w(TAG, "the sample's folder is not locked", it) }.getOrNull()
            deleteFiles(base)
            ownFolder = own.root
            // The phone set both of these to the user's cache folder. Java, Swift and SQLite read them for temporary files.
            val temporary = own.getCacheDir().path
            System.setProperty("java.io.tmpdir", temporary)
            environment("TMPDIR", temporary)
            // The core makes its own requests, such as a food looked up online, and no context sees them. Its HTTP library
            // (curl) asks these two where to connect. Nothing answers on that port of the phone, so each request fails at once.
            environment("https_proxy", NOWHERE)
            environment("http_proxy", NOWHERE)
            return own
        }

        private fun environment(name: String, value: String) {
            runCatching { Os.setenv(name, value, true) }.onFailure { Log.w(TAG, "$name is not set", it) }
        }

        /** Whether this process may open [file]: anything in the user's own, and only its own folder in the sample's. */
        fun mayOpen(file: File): Boolean = ownFolder?.let { file.path.startsWith(it.path + File.separator) } ?: true

        /**
         * For the user's own process, when it starts: deletes what a sample left that was killed. One that is open holds the
         * lock, and keeps its files.
         */
        fun deleteLeftOver(app: Context) {
            val lockFile = File(File(app.noBackupFilesDir, FOLDER), LOCK_FILE)
            if (!lockFile.isFile) return
            RandomAccessFile(lockFile, "rw").use { file -> if (file.channel.tryLock() != null) deleteFiles(app) }
        }

        /** The user left the sample: its files go, and then its process, because the core cannot close a store it has open. */
        fun end(app: ContextWrapper) {
            (app.baseContext as? SampleContext)?.let { runCatching { deleteFiles(it.baseContext) } }
            Process.killProcess(Process.myPid())
        }

        /**
         * Deletes the sample's files and settings. Everything it touches is in the sample's folder or starts with its name.
         * [phone] is a context with the phone's own folders, never a [SampleContext].
         */
        private fun deleteFiles(phone: Context) {
            check(phone !is SampleContext)
            for (storage in listOf(phone, phone.createDeviceProtectedStorageContext())) {
                File(storage.noBackupFilesDir, FOLDER).listFiles()?.forEach { if (it.name != LOCK_FILE) it.deleteRecursively() }
                File(storage.dataDir, "shared_prefs").list().orEmpty()
                    .filter { it.startsWith(PREFIX) }
                    .map { it.removeSuffix(".bak").removeSuffix(".xml") }
                    .distinct()
                    .forEach { storage.deleteSharedPreferences(it) }
            }
        }
    }
}
