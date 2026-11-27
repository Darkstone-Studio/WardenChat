package com.example.wardenchat.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Source
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import java.util.Date

class MailboxRepository(context: Context) {

    companion object {
        /** Undelivered messages are removed by the Firestore TTL policy after this. */
        private const val MESSAGE_TTL_MS = 7L * 24 * 60 * 60 * 1000
    }

    private val firestore: FirebaseFirestore by lazy { FirebaseFirestore.getInstance() }
    private val auth: FirebaseAuth by lazy { FirebaseAuth.getInstance() }
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val processedDocIds = object : LinkedHashSet<String>() {
        override fun add(element: String): Boolean {
            val added = super.add(element)
            if (size > 200) {
                val iterator = iterator()
                if (iterator.hasNext()) {
                    iterator.next()
                    iterator.remove()
                }
            }
            return added
        }
    }

    /**
     * Ensures Firebase Anonymous Authentication is complete.
     */
    suspend fun ensureAnonymousAuth() {
        if (auth.currentUser == null) {
            try {
                auth.signInAnonymously().await()
                Log.d("WardenChat", "Firebase Anonymous Auth başarılı: ${auth.currentUser?.uid}")
            } catch (e: Exception) {
                Log.e("WardenChat", "Firebase Anonymous Auth hatası: ${e.message}", e)
            }
        }
    }

    /**
     * Outcome of trying to bind an identity code to the current anonymous account.
     */
    enum class IdentityClaim {
        /** identity_map/{code} already belongs to this account. */
        OWNED,
        /** The code was free and is now registered to this account. */
        CLAIMED,
        /** The code belongs to a different account (security rules deny reading it). */
        TAKEN,
        /** Could not be determined (offline, auth failure, ...). Retry later. */
        ERROR
    }

    /**
     * Makes sure identity_map/{code} belongs to the current anonymous account.
     * Security rules only allow reading a free code or your own mapping, and a mapping
     * can be created once but never overwritten, so a code cannot be hijacked.
     */
    suspend fun claimIdentity(code: String): IdentityClaim {
        ensureAnonymousAuth()
        val uid = auth.currentUser?.uid ?: return IdentityClaim.ERROR
        val ref = firestore.collection("identity_map").document(code)

        val snapshot = try {
            ref.get(Source.SERVER).await()
        } catch (e: FirebaseFirestoreException) {
            if (e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                Log.w("WardenChat", "identity_map başka bir hesaba ait: $code")
                return IdentityClaim.TAKEN
            }
            Log.e("WardenChat", "identity_map okunamadı: ${e.code}", e)
            return IdentityClaim.ERROR
        } catch (e: Exception) {
            Log.e("WardenChat", "identity_map okunamadı", e)
            return IdentityClaim.ERROR
        }

        if (snapshot.exists()) {
            return if (snapshot.getString("ownerUid") == uid) IdentityClaim.OWNED else IdentityClaim.TAKEN
        }

        return try {
            ref.set(mapOf("ownerUid" to uid)).await()
            Log.d("WardenChat", "identity_map yazıldı: $code")
            IdentityClaim.CLAIMED
        } catch (e: FirebaseFirestoreException) {
            // Someone else claimed it between our read and write.
            if (e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) IdentityClaim.TAKEN
            else IdentityClaim.ERROR
        } catch (e: Exception) {
            Log.e("WardenChat", "identity_map yazılamadı", e)
            IdentityClaim.ERROR
        }
    }

    /**
     * Clears identity mapping document for oldId.
     */
    suspend fun clearIdentityMapping(peerId: String) {
        if (peerId.isBlank()) return
        try {
            firestore.collection("identity_map")
                .document(peerId)
                .delete()
                .await()
            Log.d("WardenChat", "Identity mapping silindi: $peerId")
        } catch (e: Exception) {
            Log.e("WardenChat", "Identity mapping silinemedi: ${e.message}", e)
        }
    }

    /**
     * Sends a message to the recipient's mailbox in Firestore.
     * Path: mailbox/{recipientId}/messages
     *
     * Senders can no longer read or trim someone else's mailbox (security rules forbid it).
     * Instead every message carries expireAt, and a Firestore TTL policy removes messages that
     * were never delivered.
     */
    fun sendMessage(
        recipientId: String,
        senderId: String,
        senderName: String,
        text: String,
        onSuccess: () -> Unit,
        onError: (Exception) -> Unit,
    ) {
        Log.d("WardenChat", "Gönderiliyor: alıcı=$recipientId, gönderen=$senderId")

        val now = System.currentTimeMillis()
        val messageMap = hashMapOf(
            "text" to text,
            "senderId" to senderId,
            "senderName" to senderName,
            "timestamp" to now,
            "delivered" to false,
            "expireAt" to Timestamp(Date(now + MESSAGE_TTL_MS))
        )

        firestore.collection("mailbox")
            .document(recipientId)
            .collection("messages")
            .add(messageMap)
            .addOnSuccessListener { docRef ->
                Log.d("WardenChat", "Mesaj yazıldı: ${docRef.id}")
                onSuccess()
            }
            .addOnFailureListener { e ->
                Log.e("WardenChat", "Mesaj yazılamadı", e)
                onError(e)
            }
    }

    /**
     * Listens for incoming messages in my mailbox.
     * Path: mailbox/{myId}/messages
     * Deletes each document only after successful callback processing.
     */
    fun listenToMailbox(
        myId: String,
        onMessageReceived: (senderId: String, senderName: String, text: String, timestamp: Long) -> Boolean,
        onError: (Exception) -> Unit
    ): ListenerRegistration {
        Log.d("WardenChat", "Dinleniyor: mailbox/$myId/messages")

        return firestore.collection("mailbox")
            .document(myId)
            .collection("messages")
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    Log.e("WardenChat", "Listener hatası", error)
                    onError(error)
                    return@addSnapshotListener
                }

                Log.d("WardenChat", "Snapshot geldi, değişiklik sayısı: ${snapshot?.documentChanges?.size}")

                if (snapshot != null) {
                    for (dc in snapshot.documentChanges) {
                        if (dc.type == DocumentChange.Type.ADDED) {
                            val docId = dc.document.id
                            if (processedDocIds.contains(docId)) {
                                continue
                            }

                            val text = dc.document.getString("text") ?: ""
                            val senderId = dc.document.getString("senderId") ?: ""

                            if (text.isBlank() || senderId.isBlank()) {
                                // Invalid data, delete and continue
                                dc.document.reference.delete()
                                continue
                            }

                            val senderName = dc.document.getString("senderName") ?: ""
                            val timestamp = dc.document.getLong("timestamp") ?: System.currentTimeMillis()

                            val success = onMessageReceived(senderId, senderName, text, timestamp)
                            if (success) {
                                processedDocIds.add(docId)
                                dc.document.reference.delete()
                                    .addOnSuccessListener { Log.d("WardenChat", "Okunan mesaj Firestore'dan silindi: $docId") }
                                    .addOnFailureListener { delErr -> Log.e("WardenChat", "Okunan mesaj silinemedi", delErr) }
                            }
                        }
                    }
                }
            }
    }

    /**
     * Deletes every message left in the mailbox. Must finish before the identity mapping is
     * removed, because only the owner of the code may delete its messages.
     */
    suspend fun clearMailbox(myId: String) {
        if (myId.isBlank()) return
        Log.d("WardenChat", "Mailbox temizleniyor... myId: $myId")
        try {
            val snapshot = firestore.collection("mailbox")
                .document(myId)
                .collection("messages")
                .get(Source.SERVER)
                .await()
            snapshot.documents.map { it.reference.delete() }.forEach { it.await() }
            Log.d("WardenChat", "Mailbox başarıyla temizlendi: $myId")
        } catch (e: Exception) {
            Log.e("WardenChat", "Mailbox temizleme hatası", e)
        }
    }

    /**
     * Observes real-time network connectivity status.
     */
    fun observeNetworkConnectivity(): Flow<Boolean> = callbackFlow {
        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.d("WardenChat", "Ağ bağlantısı mevcut")
                trySend(true)
            }

            override fun onLost(network: Network) {
                Log.d("WardenChat", "Ağ bağlantısı koptu")
                trySend(false)
            }
        }

        val activeNetwork = connectivityManager.activeNetwork
        val hasInternet = activeNetwork != null &&
                connectivityManager.getNetworkCapabilities(activeNetwork)
                    ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        Log.d("WardenChat", "İlk ağ durumu: $hasInternet")
        trySend(hasInternet)

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        connectivityManager.registerNetworkCallback(request, networkCallback)

        awaitClose {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        }
    }
}
