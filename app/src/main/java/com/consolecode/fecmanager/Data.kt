package com.consolecode.fecmanager

import android.content.Context
import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "cards")
data class CardEntity(
    @PrimaryKey val uid: String,
    val label: String = "",
    val balance: Long = 0,
    val active: Boolean = true,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "transactions")
data class TransactionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uid: String,
    val type: String,
    val amount: Long,
    val balanceAfter: Long,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "settings")
data class SettingEntity(@PrimaryKey val key: String, val value: String)

@Dao
interface FecDao {
    fun cards(): Flow<List<CardEntity>> = observeCards()

    fun transactions(): Flow<List<TransactionEntity>> = observeTransactions()

    fun totalBalance(): Flow<Long> = observeTotalBalance()

    @Query("SELECT * FROM cards ORDER BY createdAt DESC")
    fun observeCards(): Flow<List<CardEntity>>

    @Query("SELECT * FROM cards WHERE uid = :uid LIMIT 1")
    suspend fun getCard(uid: String): CardEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCard(card: CardEntity)

    @Update
    suspend fun updateCard(card: CardEntity)

    @Query("DELETE FROM cards WHERE uid = :uid")
    suspend fun deleteCard(uid: String)

    @Transaction
    suspend fun debitGame(uid: String, cost: Long): Boolean {
        return try {
            debitForGame(uid, cost)
            true
        } catch (_: Exception) {
            false
        }
    }

    suspend fun saveCard(card: CardEntity) {
        if (getCard(card.uid) == null) {
            insertCard(card)
        } else {
            updateCard(card)
        }
    }

    suspend fun recharge(uid: String, amount: Long): Boolean {
        return try {
            recharge(uid, amount, "")
            true
        } catch (_: Exception) {
            false
        }
    }

    suspend fun setSetting(setting: SettingEntity) {
        putSetting(setting)
    }

    @Query("SELECT COUNT(*) FROM cards")
    suspend fun cardCount(): Int

    @Query("SELECT * FROM transactions ORDER BY createdAt DESC LIMIT 100")
    fun observeTransactions(): Flow<List<TransactionEntity>>

    @Insert
    suspend fun insertTransaction(tx: TransactionEntity)

    @Query("SELECT value FROM settings WHERE `key` = :key LIMIT 1")
    suspend fun getSetting(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putSetting(setting: SettingEntity)

    @Query("SELECT COALESCE(SUM(balance), 0) FROM cards")
    fun observeTotalBalance(): Flow<Long>

    @Transaction
    suspend fun recharge(uid: String, amount: Long, note: String) {
        require(amount > 0) { "Recharge amount must be greater than zero." }
        val card = getCard(uid) ?: error("Card not found.")
        require(card.active) { "Card is inactive." }
        val updated = card.copy(balance = card.balance + amount)
        updateCard(updated)
        insertTransaction(TransactionEntity(uid = uid, type = "RECHARGE", amount = amount,
            balanceAfter = updated.balance, note = note))
    }

    @Transaction
    suspend fun debitForGame(uid: String, cost: Long): Long {
        val card = getCard(uid) ?: error("UNKNOWN_CARD")
        if (!card.active) error("INACTIVE_CARD")
        if (card.balance < cost) error("LOW_BALANCE")
        val updated = card.copy(balance = card.balance - cost)
        updateCard(updated)
        insertTransaction(TransactionEntity(uid = uid, type = "GAME", amount = -cost,
            balanceAfter = updated.balance, note = "Game play"))
        return updated.balance
    }
}

@Database(entities = [CardEntity::class, TransactionEntity::class, SettingEntity::class], version = 1, exportSchema = false)
abstract class FecDatabase : RoomDatabase() {
    abstract fun dao(): FecDao
    companion object {
        @Volatile private var INSTANCE: FecDatabase? = null
        fun get(context: Context): FecDatabase = INSTANCE ?: synchronized(this) {
            INSTANCE ?: Room.databaseBuilder(context.applicationContext, FecDatabase::class.java, "fec_manager.db")
                .build().also { INSTANCE = it }
        }
    }
}
