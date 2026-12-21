package org.ffp.mobile.database

import android.content.Context
import androidx.room.*
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.ffp.mobile.security.KeystoreVault

@Entity(primaryKeys = ["owner","warehouse","sheet"])
data class Download(val owner: String, val warehouse: Long, val sheet: Long, val payload: ByteArray)

@Entity(primaryKeys = ["owner","warehouse","sheet","line"])
data class PhysicalCount(val owner: String, val warehouse: Long, val sheet: Long, val line: Long, val quantity: String)

@Dao
interface CountDao {
    @Query("SELECT payload FROM Download WHERE owner=:owner AND warehouse=:warehouse AND sheet=:sheet")
    suspend fun load(owner: String, warehouse: Long, sheet: Long): ByteArray?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun store(download: Download)

    @Query("SELECT * FROM PhysicalCount WHERE owner=:owner AND warehouse=:warehouse AND sheet=:sheet")
    suspend fun counts(owner: String, warehouse: Long, sheet: Long): List<PhysicalCount>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun save(count: PhysicalCount)

    @Query("DELETE FROM PhysicalCount WHERE owner=:owner AND warehouse=:warehouse AND sheet=:sheet AND line=:line")
    suspend fun clear(owner: String, warehouse: Long, sheet: Long, line: Long)
}

@Database(entities = [Download::class, PhysicalCount::class], version = 1, exportSchema = true)
abstract class CountDatabase : RoomDatabase() {
    abstract fun counts(): CountDao
    companion object {
        fun open(context: Context, vault: KeystoreVault): CountDatabase {
            System.loadLibrary("sqlcipher")
            return Room.databaseBuilder(context, CountDatabase::class.java, "ffp-counts.db")
                .openHelperFactory(SupportOpenHelperFactory(vault.databasePassphrase())).build()
        }
    }
}
