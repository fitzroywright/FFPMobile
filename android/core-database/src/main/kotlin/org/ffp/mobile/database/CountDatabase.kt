package org.ffp.mobile.database

import android.content.Context
import androidx.room.*
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.ffp.mobile.security.KeystoreVault

@Entity(primaryKeys = ["owner","warehouse","sheet"])
data class Download(val owner: String, val warehouse: Long, val sheet: Long, val payload: ByteArray)

@Entity(primaryKeys = ["owner","warehouse","sheet","line"])
data class PhysicalCount(val owner: String, val warehouse: Long, val sheet: Long, val line: Long, val quantity: String,
    @ColumnInfo(defaultValue = "0") val modified: Long = System.currentTimeMillis())

@Entity(primaryKeys = ["owner","warehouse","sheet","line"])
data class CountAddition(val owner: String,val warehouse: Long,val sheet: Long,val line: Long,val payload: ByteArray)

data class CountProgress(val warehouse: Long,val sheet: Long,val counted: Int,val added: Int)

@Dao
interface CountDao {
    @Query("""SELECT d.warehouse,d.sheet,
        (SELECT COUNT(*) FROM PhysicalCount p WHERE p.owner=d.owner AND p.warehouse=d.warehouse AND p.sheet=d.sheet) counted,
        (SELECT COUNT(*) FROM CountAddition a WHERE a.owner=d.owner AND a.warehouse=d.warehouse AND a.sheet=d.sheet) added
        FROM Download d WHERE d.owner=:owner AND d.sheet>0""")
    suspend fun progress(owner: String): List<CountProgress>

    // The pointer is updated when a sheet advances to a different revision.
    @Query("""SELECT d.warehouse,d.sheet,
        (SELECT COUNT(*) FROM PhysicalCount p WHERE p.owner=CAST(d.payload AS TEXT) AND p.warehouse=d.warehouse AND p.sheet=d.sheet) counted,
        (SELECT COUNT(*) FROM CountAddition a WHERE a.owner=CAST(d.payload AS TEXT) AND a.warehouse=d.warehouse AND a.sheet=d.sheet) added
        FROM Download d WHERE d.owner=:pointer AND d.sheet>0""")
    suspend fun currentProgress(pointer: String): List<CountProgress>

    @Query("SELECT payload FROM CountAddition WHERE owner=:owner AND warehouse=:warehouse AND sheet=:sheet ORDER BY rowid")
    suspend fun additions(owner: String,warehouse: Long,sheet: Long): List<ByteArray>

    @Insert
    suspend fun insertAddition(line: CountAddition)

    @Transaction
    suspend fun add(line: CountAddition,count: PhysicalCount) {
        insertAddition(line)
        save(count)
    }

    @Query("SELECT payload FROM Download WHERE owner=:owner AND warehouse=:warehouse AND sheet=:sheet")
    suspend fun load(owner: String, warehouse: Long, sheet: Long): ByteArray?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun store(download: Download)

    @Query("SELECT * FROM CountAddition WHERE owner=:owner AND warehouse=:warehouse AND sheet=:sheet")
    suspend fun additionRows(owner: String,warehouse: Long,sheet: Long): List<CountAddition>

    @Transaction
    suspend fun storeList(headers: Download, states: Download) {
        store(headers)
        store(states)
    }

    @Transaction
    suspend fun storeSnapshot(sheet: Download, pointer: Download, seed: List<PhysicalCount>,legacy: String? = null) {
        if (load(sheet.owner,sheet.warehouse,sheet.sheet) == null) {
            if (legacy!=null) {
                counts(legacy,sheet.warehouse,sheet.sheet).forEach { save(it.copy(owner=sheet.owner)) }
                additionRows(legacy,sheet.warehouse,sheet.sheet).forEach { insertAddition(it.copy(owner=sheet.owner)) }
            } else seed.forEach { save(it) }
        }
        store(sheet)
        store(pointer)
    }

    @Query("SELECT * FROM PhysicalCount WHERE owner=:owner AND warehouse=:warehouse AND sheet=:sheet")
    suspend fun counts(owner: String, warehouse: Long, sheet: Long): List<PhysicalCount>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun save(count: PhysicalCount)

    @Query("DELETE FROM PhysicalCount WHERE owner=:owner AND warehouse=:warehouse AND sheet=:sheet AND line=:line")
    suspend fun clear(owner: String, warehouse: Long, sheet: Long, line: Long)
}

@Database(entities = [Download::class, PhysicalCount::class, CountAddition::class], version = 2, exportSchema = true)
abstract class CountDatabase : RoomDatabase() {
    abstract fun counts(): CountDao
    companion object {
        val migration = object : androidx.room.migration.Migration(1,2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE PhysicalCount ADD COLUMN modified INTEGER NOT NULL DEFAULT 0")
                db.execSQL("""CREATE TABLE CountAddition (owner TEXT NOT NULL, warehouse INTEGER NOT NULL,
                    sheet INTEGER NOT NULL, line INTEGER NOT NULL, payload BLOB NOT NULL,
                    PRIMARY KEY(owner,warehouse,sheet,line))""")
            }
        }
        fun open(context: Context, vault: KeystoreVault): CountDatabase {
            System.loadLibrary("sqlcipher")
            return Room.databaseBuilder(context, CountDatabase::class.java, "ffp-counts.db")
                .addMigrations(migration)
                .openHelperFactory(SupportOpenHelperFactory(vault.databasePassphrase())).build()
        }
    }
}
