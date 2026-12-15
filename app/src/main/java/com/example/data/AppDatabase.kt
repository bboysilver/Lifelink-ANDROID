package com.example.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        Contact::class,
        EventLog::class,
        AppSetting::class,
        SafetyIncident::class,
        SafetyRecipient::class,
        SafetyFollowUp::class
    ],
    version = 4,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun contactDao(): ContactDao
    abstract fun eventLogDao(): EventLogDao
    abstract fun settingDao(): SettingDao
    abstract fun safetyIncidentDao(): SafetyIncidentDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "lifelink_database"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                    .build()
                INSTANCE = instance
                instance
            }
        }

        internal val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `safety_incidents` (
                        `id` TEXT NOT NULL,
                        `type` TEXT NOT NULL,
                        `occurredAtMs` INTEGER NOT NULL,
                        `deviceAlias` TEXT NOT NULL,
                        `message` TEXT NOT NULL,
                        `batteryPercent` INTEGER,
                        `subscriptionId` INTEGER NOT NULL,
                        `createdAtMs` INTEGER NOT NULL,
                        `completedAtMs` INTEGER,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `safety_recipients` (
                        `eventId` TEXT NOT NULL,
                        `incidentId` TEXT NOT NULL,
                        `contactId` INTEGER NOT NULL,
                        `name` TEXT NOT NULL,
                        `phoneNumber` TEXT NOT NULL,
                        `attemptCount` INTEGER NOT NULL,
                        `dispatchState` TEXT NOT NULL,
                        `updatedAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`eventId`),
                        FOREIGN KEY(`incidentId`) REFERENCES `safety_incidents`(`id`)
                            ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_safety_recipients_incidentId` " +
                        "ON `safety_recipients` (`incidentId`)"
                )
            }
        }

        internal val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Older versions treated receipt of any delivery report as proof of delivery.
                db.execSQL("UPDATE safety_recipients SET dispatchState = 'SENT' WHERE dispatchState = 'DELIVERED'")
                db.execSQL("UPDATE event_logs SET type = 'SMS_DELIVERY_UNCONFIRMED', message = '이전 버전 문자 기록 · 전달 여부 미확인' WHERE type = 'SMS_DELIVERED'")
                db.execSQL("UPDATE safety_recipients SET phoneNumber = '', name = '' WHERE contactId NOT IN (SELECT id FROM contacts)")
            }
        }

        internal val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `safety_followups` (
                        `incidentId` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `updatedAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`incidentId`),
                        FOREIGN KEY(`incidentId`) REFERENCES `safety_incidents`(`id`)
                            ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
            }
        }
    }
}
