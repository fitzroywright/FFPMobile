package org.ffp.mobile.database

import android.content.Context
import androidx.room.*
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.ffp.mobile.security.KeystoreVault

// Disposable, bounded report cache. The transaction outbox has a separate lifecycle.
@Entity(tableName = "inventory_snapshot")
data class InventorySnapshotEntity(
    @PrimaryKey val slot: Int = 1,
    val origin: String,
    val account: String,
    val snapshot: ByteArray,
)

@Dao
interface InventoryDao {
    @Query("SELECT snapshot FROM inventory_snapshot WHERE slot=1 AND origin=:origin AND account=:account")
    suspend fun load(origin: String, account: String): ByteArray?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun replace(value: InventorySnapshotEntity)

    @Query("DELETE FROM inventory_snapshot WHERE origin=:origin AND account=:account")
    suspend fun clear(origin: String, account: String)
}

@Database(entities = [InventorySnapshotEntity::class], version = 1, exportSchema = true)
abstract class InventoryDatabase : RoomDatabase() {
    abstract fun inventory(): InventoryDao

    companion object {
        fun open(context: Context, vault: KeystoreVault): InventoryDatabase {
            System.loadLibrary("sqlcipher")
            return Room.databaseBuilder(context, InventoryDatabase::class.java, "ffp-inventory.db")
                .openHelperFactory(SupportOpenHelperFactory(vault.databasePassphrase()))
                .build()
        }
    }
}
