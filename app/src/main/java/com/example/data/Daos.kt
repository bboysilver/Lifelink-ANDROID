package com.example.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

const val MAX_GUARDIANS = 5

enum class ContactInsertResult { ADDED, DUPLICATE, LIMIT_REACHED }

@Dao
interface ContactDao {
    @Query("SELECT * FROM contacts WHERE id = :id")
    suspend fun getContact(id: Int): Contact?

    @Query("SELECT * FROM contacts ORDER BY createdAt, id")
    fun getAllContacts(): Flow<List<Contact>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertContact(contact: Contact)

    @Delete
    suspend fun deleteContact(contact: Contact)

    @Query("UPDATE safety_recipients SET phoneNumber = '', name = '' WHERE contactId = :contactId")
    suspend fun forgetRecipient(contactId: Int)

    @Query("SELECT COUNT(*) FROM contacts")
    suspend fun getContactCount(): Int

    @Query("SELECT * FROM contacts ORDER BY createdAt, id")
    suspend fun getContactSnapshot(): List<Contact>

    @Transaction
    suspend fun insertContactIfAllowed(contact: Contact): ContactInsertResult {
        val existing = getContactSnapshot()
        if (existing.any { it.phoneNumber.filter(Char::isDigit) == contact.phoneNumber.filter(Char::isDigit) }) {
            return ContactInsertResult.DUPLICATE
        }
        if (existing.size >= MAX_GUARDIANS) return ContactInsertResult.LIMIT_REACHED
        insertContact(contact)
        return ContactInsertResult.ADDED
    }

    @Transaction
    suspend fun deleteContactIfAllowed(contact: Contact, requireRemainingContact: Boolean): Boolean {
        if (requireRemainingContact && getContactCount() <= 1) return false
        if (getContact(contact.id) != contact) return false
        forgetRecipient(contact.id)
        deleteContact(contact)
        return true
    }
}

@Dao
interface EventLogDao {
    @Query("SELECT * FROM event_logs WHERE timestamp > :sinceMs ORDER BY timestamp DESC, id DESC LIMIT :limit")
    fun getAllEventLogs(sinceMs: Long = 0, limit: Int = -1): Flow<List<EventLog>>

    @Query("SELECT MAX(timestamp) FROM event_logs WHERE type = 'SMS_SENT'")
    fun getLastSmsSentAt(): Flow<Long?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLog(log: EventLog)

    @Query("DELETE FROM event_logs")
    suspend fun clearLogs()

    @Query("DELETE FROM event_logs WHERE timestamp < :cutoffMs")
    suspend fun deleteBefore(cutoffMs: Long): Int
}

@Dao
interface SettingDao {
    @Query("SELECT * FROM settings WHERE `key` = :key")
    suspend fun getSetting(key: String): AppSetting?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveSetting(setting: AppSetting)
}

@Dao
interface SafetyIncidentDao {
    @Query(
        """
        SELECT i.id AS incidentId, i.type, i.occurredAtMs,
            (SELECT COUNT(*) FROM safety_recipients r WHERE r.incidentId = i.id
                AND r.dispatchState IN ('SENT', 'DELIVERED')) AS sentRecipients,
            (SELECT COUNT(*) FROM safety_recipients r WHERE r.incidentId = i.id) AS totalRecipients,
            (SELECT COUNT(*) FROM safety_recipients r WHERE r.incidentId = i.id
                AND r.dispatchState = 'DELIVERED') AS deliveredRecipients,
            f.status AS followUpStatus, f.updatedAtMs AS followUpUpdatedAtMs
        FROM safety_incidents i
        LEFT JOIN safety_followups f ON f.incidentId = i.id
        WHERE i.occurredAtMs > :sinceMs AND EXISTS (SELECT 1 FROM safety_recipients r
            WHERE r.incidentId = i.id AND r.attemptCount > 0)
        ORDER BY i.occurredAtMs DESC, i.id DESC LIMIT :limit
        """
    )
    fun getRecentReviews(sinceMs: Long = 0, limit: Int = -1): Flow<List<SafetyReviewItem>>

    @Query(
        """
        SELECT r.eventId, r.dispatchState, r.updatedAtMs
        FROM safety_recipients r
        WHERE r.attemptCount > 0
        ORDER BY r.updatedAtMs DESC, r.eventId DESC LIMIT 1
        """
    )
    fun getLatestSmsRecord(): Flow<RecentSmsRecord?>

    @Query("SELECT * FROM safety_followups WHERE incidentId = :incidentId")
    suspend fun getFollowUp(incidentId: String): SafetyFollowUp?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveFollowUp(followUp: SafetyFollowUp)

    @Query("DELETE FROM safety_followups")
    suspend fun clearFollowUps()

    @Query("DELETE FROM safety_followups WHERE updatedAtMs < :cutoffMs")
    suspend fun deleteFollowUpsBefore(cutoffMs: Long): Int

    @Query("SELECT * FROM safety_incidents WHERE id = :incidentId")
    suspend fun getIncident(incidentId: String): SafetyIncident?

    @Query("SELECT * FROM safety_recipients WHERE eventId = :eventId")
    suspend fun getRecipient(eventId: String): SafetyRecipient?

    @Query("SELECT * FROM safety_recipients WHERE incidentId = :incidentId ORDER BY eventId")
    suspend fun getRecipients(incidentId: String): List<SafetyRecipient>

    @Query(
        """
        SELECT safety_recipients.* FROM safety_recipients
        INNER JOIN safety_incidents
            ON safety_incidents.id = safety_recipients.incidentId
        WHERE safety_incidents.completedAtMs IS NULL
        ORDER BY safety_incidents.createdAtMs, safety_recipients.eventId
        """
    )
    suspend fun getPendingRecipients(): List<SafetyRecipient>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIncident(incident: SafetyIncident): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertRecipients(recipients: List<SafetyRecipient>)

    @Query(
        """
        UPDATE safety_recipients
        SET attemptCount = :attemptCount,
            dispatchState = :dispatchState,
            updatedAtMs = :updatedAtMs
        WHERE eventId = :eventId
        """
    )
    suspend fun updateRecipientStatus(
        eventId: String,
        attemptCount: Int,
        dispatchState: String,
        updatedAtMs: Long
    )

    @Query(
        """
        UPDATE safety_incidents
        SET completedAtMs = :completedAtMs
        WHERE id = :incidentId AND completedAtMs IS NULL
        """
    )
    suspend fun markCompleted(incidentId: String, completedAtMs: Long)

    @Query("UPDATE safety_recipients SET phoneNumber = '' WHERE incidentId = :incidentId")
    suspend fun redactPhoneNumbers(incidentId: String)

    @Transaction
    suspend fun completeAndRedact(incidentId: String, completedAtMs: Long) {
        markCompleted(incidentId, completedAtMs)
        redactPhoneNumbers(incidentId)
    }

    @Query(
        "DELETE FROM safety_incidents WHERE completedAtMs IS NOT NULL AND completedAtMs < :cutoffMs"
    )
    suspend fun deleteCompletedBefore(cutoffMs: Long): Int
}
