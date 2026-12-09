package com.wdr.readestx6d.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.wdr.readestx6d.data.entity.BookConfigEntity
import com.wdr.readestx6d.data.entity.BookEntity
import com.wdr.readestx6d.data.entity.BookNoteEntity

@Database(
    entities = [
        BookEntity::class,
        BookConfigEntity::class,
        BookNoteEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun bookDao(): BookDao
    abstract fun bookConfigDao(): BookConfigDao
    abstract fun bookNoteDao(): BookNoteDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "readest_x6d.db"
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
