package com.example.wardenchat.data

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.wardenchat.ui.LinkUpViewModel
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.tasks.await

class MailboxCheckWorker(
    private val appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private const val TAG = "WardenChat"
    }

    override suspend fun doWork(): Result {
        Log.d(TAG, "MailboxCheckWorker başladı.")

        val userPrefsRepo = UserPreferencesRepository(appContext)
        val myId = userPrefsRepo.myIdFlow.first() ?: ""
        Log.d(TAG, "Worker okunan kimlik kodu (myId): '$myId'")

        val prefs = appContext.getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
        val isForeground = prefs.getBoolean(AppConstants.KEY_IS_FOREGROUND, false)
        val force = inputData.getBoolean("force", false)
        Log.d(TAG, "Worker isAppInForeground: $isForeground, force: $force")

        if (myId.isBlank()) {
            Log.d(TAG, "Worker: myId boş, görev sonlandırılıyor.")
            if (force) {
                MessageNotifier.showTest(appContext)
            }
            return Result.success()
        }

        try {
            val auth = FirebaseAuth.getInstance()
            if (auth.currentUser == null) {
                Log.d(TAG, "Worker: Kullanıcı oturum açmamış, signInAnonymously() çağrılıyor...")
                auth.signInAnonymously().await()
                Log.d(TAG, "Worker: signInAnonymously() tamamlandı, UID: ${auth.currentUser?.uid}")
            }

            Log.d(TAG, "Worker: Firestore sorgulanıyor -> mailbox/$myId/messages")
            val snapshot = try {
                FirebaseFirestore.getInstance()
                    .collection("mailbox")
                    .document(myId)
                    .collection("messages")
                    .get()
                    .await()
            } catch (e: Exception) {
                Log.e(TAG, "Worker Hata (Firestore query): ${e.message}", e)
                null
            }

            val messages = snapshot?.documents.orEmpty()
            val msgCount = messages.size
            Log.d(TAG, "Worker: Sorgudan dönen mesaj sayısı: $msgCount")

            if (isForeground && !force) {
                Log.d(TAG, "Worker: Uygulama ön planda (isForeground=true), bildirim bastırıldı.")
                return Result.success()
            }

            if (msgCount > 0) {
                val maxTimestamp = messages.maxOf { it.getLong("timestamp") ?: 0L }
                val lastNotifiedTs = prefs.getLong("last_notified_ts", 0L)

                if (force || maxTimestamp > lastNotifiedTs) {
                    val latest = messages.maxByOrNull { it.getLong("timestamp") ?: 0L }
                    val senderId = latest?.getString("senderId")
                    val senderLabel = LinkUpViewModel.sanitizeSenderName(latest?.getString("senderName"))
                        ?: senderId
                        ?: "Bilinmeyen"

                    MessageNotifier.showNewMessages(appContext, msgCount, senderLabel, senderId)
                    prefs.edit().putLong("last_notified_ts", maxTimestamp).apply()
                    Log.d(TAG, "Worker: Bildirim gönderildi (gönderen: $senderLabel, adet: $msgCount, maxTs: $maxTimestamp)")
                } else {
                    Log.d(TAG, "Worker: Yeni mesaj yok (maxTimestamp <= lastNotifiedTs), bildirim bastırıldı.")
                }
            } else if (force) {
                MessageNotifier.showTest(appContext)
                Log.d(TAG, "Worker: Force testi aktif olduğu için örnek test bildirimi gösterildi.")
            }

            return Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "Worker Hata (doWork): ${e.message}", e)
            if (force) {
                MessageNotifier.showTest(appContext)
            }
            return Result.retry()
        }
    }
}
