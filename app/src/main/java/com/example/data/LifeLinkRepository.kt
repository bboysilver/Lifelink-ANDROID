package com.example.data

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class LifeLinkRepository(private val db: AppDatabase) {

    val allContacts: Flow<List<Contact>> = db.contactDao().getAllContacts()
    val allLogs: Flow<List<EventLog>> = db.eventLogDao().getAllEventLogs()
    val lastSmsSentAt: Flow<Long?> = db.eventLogDao().getLastSmsSentAt()
    val recentSafetyReviews: Flow<List<SafetyReviewItem>> = db.safetyIncidentDao().getRecentReviews(limit = 20)
    val latestSmsRecord: Flow<RecentSmsRecord?> = db.safetyIncidentDao().getLatestSmsRecord()

    // Preferences / Settings Keys
    companion object {
        private val recipientLock = Mutex()
        const val KEY_MONITOR_HOURS = "monitor_hours"
        const val KEY_SETUP_COMPLETED = "setup_completed"
    }

    // Settings
    suspend fun getSetting(key: String, defaultValue: String): String = withContext(Dispatchers.IO) {
        db.settingDao().getSetting(key)?.value ?: defaultValue
    }

    suspend fun saveSetting(key: String, value: String) = withContext(Dispatchers.IO) {
        db.settingDao().saveSetting(AppSetting(key, value))
        insertLog("SETTINGS_CHANGED", "설정 수정을 반영했습니다", "$key -> $value")
    }

    // Contacts
    internal suspend fun recipientsForNewIncident(): List<Contact> =
        db.contactDao().getContactSnapshot().take(MAX_GUARDIANS)

    suspend fun insertContact(contact: Contact) = withContext(Dispatchers.IO) {
        val result = db.contactDao().insertContactIfAllowed(contact)
        if (result == ContactInsertResult.ADDED) {
            insertLog("SAFETY_INIT", "보호자 긴급 연락처를 등록했습니다.")
        }
        result
    }

    suspend fun deleteContact(contact: Contact, requireRemainingContact: Boolean) = withContext(Dispatchers.IO) {
        val deleted = recipientLock.withLock {
            db.contactDao().deleteContactIfAllowed(contact, requireRemainingContact)
        }
        if (deleted) {
            insertLog("SAFETY_INIT", "보호자 연락처를 삭제하고 해당 번호의 추가 문자 요청을 중단했습니다.")
        }
        deleted
    }

    // Serialize the final modem handoff with deletion, including stale worker snapshots.
    internal suspend fun <T : Any> withRegisteredContact(contact: Contact, send: () -> T): T? =
        recipientLock.withLock {
            val current = db.contactDao().getContact(contact.id)
            if (current == null || current.phoneNumber != contact.phoneNumber) {
                if (current == null) db.contactDao().forgetRecipient(contact.id)
                null
            } else send()
        }

    suspend fun getContactCount(): Int = withContext(Dispatchers.IO) {
        db.contactDao().getContactCount()
    }

    // Logs
    internal fun eventHistory(sinceMs: Long, limit: Int) = db.eventLogDao().getAllEventLogs(sinceMs, limit)

    internal fun familyHistory(sinceMs: Long) = db.safetyIncidentDao().getRecentReviews(sinceMs)

    suspend fun insertLog(type: String, message: String, detail: String = "") = withContext(Dispatchers.IO) {
        db.eventLogDao().insertLog(EventLog(type = type, message = message, detail = detail))
    }

    suspend fun clearLogs() = withContext(Dispatchers.IO) {
        db.withTransaction {
            db.eventLogDao().clearLogs()
            db.safetyIncidentDao().clearFollowUps()
            db.safetyIncidentDao().deleteCompletedBefore(Long.MAX_VALUE)
        }
    }

    suspend fun deleteLogsBefore(cutoffMs: Long): Int = withContext(Dispatchers.IO) {
        db.safetyIncidentDao().deleteFollowUpsBefore(cutoffMs)
        db.eventLogDao().deleteBefore(cutoffMs)
    }

    suspend fun recordFamilyFollowUp(
        incidentId: String,
        status: FamilyFollowUpStatus,
        nowMs: Long = System.currentTimeMillis()
    ): FollowUpSaveResult = withContext(Dispatchers.IO) {
        db.withTransaction {
            val dao = db.safetyIncidentDao()
            if (dao.getIncident(incidentId) == null ||
                dao.getRecipients(incidentId).none { it.attemptCount > 0 }
            ) return@withTransaction FollowUpSaveResult.EVENT_UNAVAILABLE
            if (dao.getFollowUp(incidentId)?.status == status.name) {
                return@withTransaction FollowUpSaveResult.UNCHANGED
            }
            // A local, manually entered note is not a recipient acknowledgement.
            dao.saveFollowUp(SafetyFollowUp(incidentId, status.name, nowMs))
            db.eventLogDao().insertLog(
                EventLog(
                    timestamp = nowMs,
                    type = "FAMILY_FOLLOW_UP",
                    message = "가족 확인 결과를 직접 기록했습니다: ${status.label}",
                    detail = "사건: $incidentId · 이 기기에만 저장됨"
                )
            )
            FollowUpSaveResult.SAVED
        }
    }

}
