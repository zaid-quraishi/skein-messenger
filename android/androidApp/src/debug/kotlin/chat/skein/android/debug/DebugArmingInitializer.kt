package chat.skein.android.debug

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import chat.skein.ClientLog
import chat.skein.android.SkeinApplication
import chat.skein.db.fts5CompileOption
import chat.skein.db.verifyFts5
import chat.skein.db.verifySqliteVersion

class DebugArmingInitializer : ContentProvider() {

    override fun onCreate(): Boolean {
        context?.let(DebugArming::installIfArmed)
        context?.let(::probeFts5)
        return true
    }

    private fun probeFts5(context: android.content.Context) {
        val app = context.applicationContext as? SkeinApplication ?: return
        Thread {
            runCatching {
                val driver = app.container.platform.sqlDriver()
                ClientLog.dbFts5(driver.verifyFts5(), driver.verifySqliteVersion(), driver.fts5CompileOption())
            }.onFailure {
                ClientLog.dbFts5(present = false, sqliteVersion = "probe-threw", compileOption = "${it.message}")
            }
        }.start()
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = throw UnsupportedOperationException("not a data provider")

    override fun getType(uri: Uri): String? = throw UnsupportedOperationException("not a data provider")

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("not a data provider")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("not a data provider")

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("not a data provider")
}
