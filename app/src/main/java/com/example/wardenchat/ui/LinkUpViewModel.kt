package com.example.wardenchat.ui

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.wardenchat.data.AppConstants
import com.example.wardenchat.data.ChatMessage
import com.example.wardenchat.data.ConnectionStatus
import com.example.wardenchat.data.MailboxRepository
import com.example.wardenchat.data.MailboxRepository.IdentityClaim
import com.example.wardenchat.data.MessageNotifier
import com.example.wardenchat.data.UserPreferencesRepository
import com.example.wardenchat.data.room.ContactEntity
import com.example.wardenchat.data.room.WardenDatabase
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlin.random.Random

class LinkUpViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        // Pool: Uppercase letters + numbers, excluding O, I, 0, 1
        private const val CHAR_POOL = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
        // Must not exceed the limit in firestore.rules (text.size() <= 4096).
        const val MAX_MESSAGE_LENGTH = 4096
        private val VALID_CODE_REGEX = Regex("^[2-9A-HJ-NP-Z]{3}-[2-9A-HJ-NP-Z]{3}-[2-9A-HJ-NP-Z]{3}$")

        fun sanitizeSenderName(rawName: String?): String? {
            if (rawName == null) return null
            // Strip control characters (\n, \t, etc.), trim, max 20 chars
            val cleaned = rawName.replace(Regex("[\\p{Cntrl}\\n\\t]+"), "").trim()
            val truncated = if (cleaned.length > 20) cleaned.substring(0, 20) else cleaned
            return if (truncated.isNotEmpty()) truncated else null
        }

        fun isValidCode(code: String): Boolean {
            return VALID_CODE_REGEX.matches(code.trim().uppercase())
        }

        fun isValidDisplayName(name: String?): Boolean {
            val trimmed = name?.trim().orEmpty()
            return trimmed.length in 2..20
        }
    }

    private val repository = MailboxRepository(application)
    private val userPrefsRepo = UserPreferencesRepository(application)
    private val contactDao = WardenDatabase.getDatabase(application).contactDao()

    private var mailboxListenerRegistration: ListenerRegistration? = null
    private var isOnline: Boolean = true
    private var identityVerified = false
    private var identityJob: Job? = null
    private var backgroundMessageCount = 0

    private val _myId = MutableStateFlow("")
    val myId: StateFlow<String> = _myId.asStateFlow()

    private val _pendingInviteId = MutableStateFlow<String?>(null)
    val pendingInviteId: StateFlow<String?> = _pendingInviteId.asStateFlow()

    // Display name from DataStore
    val displayName: StateFlow<String?> = userPrefsRepo.displayNameFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = null
        )

    private val _hasUsername = MutableStateFlow<Boolean?>(null)
    val hasUsername: StateFlow<Boolean?> = _hasUsername.asStateFlow()

    private val _showUsernameDialogAfterRegenerate = MutableStateFlow(false)
    val showUsernameDialogAfterRegenerate: StateFlow<Boolean> = _showUsernameDialogAfterRegenerate.asStateFlow()

    // Persistent contacts list from Room database
    val contacts: StateFlow<List<ContactEntity>> = contactDao.getAllContactsFlow()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    // Map of peerId -> List of ChatMessages (in-memory for active session)
    private val _conversations = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())
    val conversations: StateFlow<Map<String, List<ChatMessage>>> = _conversations.asStateFlow()

    private val _connectionStatus = MutableStateFlow(ConnectionStatus.READY)
    val connectionStatus: StateFlow<ConnectionStatus> = _connectionStatus.asStateFlow()

    private val _selfDestructEnabled = MutableStateFlow(false)
    val selfDestructEnabled: StateFlow<Boolean> = _selfDestructEnabled.asStateFlow()

    // Buffered so events raised before the chat list starts collecting (e.g. at startup) are not lost.
    private val _uiEvent = Channel<String>(Channel.BUFFERED)
    val uiEvent: Flow<String> = _uiEvent.receiveAsFlow()

    init {
        observeNetworkConnectivity()
        ensureIdentity()
        observeUsername()
        loadSelfDestructPreference()
    }

    private fun observeNetworkConnectivity() {
        viewModelScope.launch {
            repository.observeNetworkConnectivity().collect { online ->
                isOnline = online
                _connectionStatus.value = if (online) ConnectionStatus.READY else ConnectionStatus.OFFLINE
                if (online) {
                    ensureIdentity()
                } else {
                    _uiEvent.send("İnternet bağlantısı yok")
                }
            }
        }
    }

    private fun observeUsername() {
        viewModelScope.launch {
            userPrefsRepo.displayNameFlow.collect { name ->
                _hasUsername.value = !name.isNullOrBlank()
            }
        }
    }

    private fun loadSelfDestructPreference() {
        viewModelScope.launch {
            val saved = userPrefsRepo.selfDestructFlow.first()
            _selfDestructEnabled.value = saved
            Log.d("WardenChat", "selfDestruct DataStore'dan yüklendi = $saved")
        }
    }

    fun setSelfDestructEnabled(enabled: Boolean) {
        _selfDestructEnabled.value = enabled
        Log.d("WardenChat", "selfDestruct = $enabled")
        viewModelScope.launch {
            userPrefsRepo.saveSelfDestruct(enabled)
        }
    }

    fun toggleSelfDestruct(enabled: Boolean) {
        setSelfDestructEnabled(enabled)
    }

    fun setPendingInviteId(id: String) {
        val formatted = id.trim().uppercase()
        if (isValidCode(formatted)) {
            _pendingInviteId.value = formatted
        }
    }

    fun clearPendingInviteId() {
        _pendingInviteId.value = null
    }

    fun dismissUsernameDialogAfterRegenerate() {
        _showUsernameDialogAfterRegenerate.value = false
    }

    /**
     * Loads the saved ID (or creates one) and makes sure identity_map/{id} belongs to this
     * anonymous account before listening to the mailbox. Security rules only let the owner of a
     * code read its mailbox or send under it. Safe to call repeatedly: it is a no-op once the
     * identity is verified or while a verification is running, and is retried when the network
     * comes back.
     */
    private fun ensureIdentity() {
        if (identityVerified || identityJob?.isActive == true) return
        identityJob = viewModelScope.launch {
            val savedId = userPrefsRepo.myIdFlow.first()
            if (savedId.isNullOrBlank() || !VALID_CODE_REGEX.matches(savedId)) {
                if (!claimNewRandomId()) {
                    Log.w("WardenChat", "Yeni kimlik alınamadı, bağlantı gelince tekrar denenecek")
                }
                return@launch
            }

            _myId.value = savedId
            when (repository.claimIdentity(savedId)) {
                IdentityClaim.OWNED, IdentityClaim.CLAIMED -> onIdentityReady(savedId)
                IdentityClaim.TAKEN -> {
                    // The code is registered to another account, e.g. app data restored on a new
                    // device. It can never be reclaimed, so switch to a fresh code.
                    Log.w("WardenChat", "Kayıtlı kimlik başka bir hesaba ait: $savedId")
                    if (claimNewRandomId()) {
                        _uiEvent.send("Kimlik kodun bu cihazda doğrulanamadı, yeni bir kimlik oluşturuldu")
                    }
                }
                IdentityClaim.ERROR ->
                    Log.w("WardenChat", "Kimlik doğrulanamadı, bağlantı gelince tekrar denenecek")
            }
        }
    }

    private fun onIdentityReady(id: String) {
        identityVerified = true
        startMailboxListener(id)
    }

    private fun randomCode(): String = buildString {
        for (i in 0 until 9) {
            append(CHAR_POOL[Random.nextInt(CHAR_POOL.length)])
            if (i == 2 || i == 5) append('-')
        }
    }

    /**
     * Picks random codes until one can be registered to this account, then saves it and starts
     * listening. Returns false if no code could be claimed (offline or Firebase error).
     */
    private suspend fun claimNewRandomId(): Boolean {
        for (attempt in 1..5) {
            val newId = randomCode()
            when (repository.claimIdentity(newId)) {
                IdentityClaim.OWNED, IdentityClaim.CLAIMED -> {
                    _myId.value = newId
                    _conversations.value = emptyMap()
                    userPrefsRepo.saveMyId(newId)
                    onIdentityReady(newId)
                    return true
                }
                IdentityClaim.TAKEN -> Log.d("WardenChat", "Kimlik çakışması, yeni kod deneniyor")
                IdentityClaim.ERROR -> return false
            }
        }
        return false
    }

    /**
     * Claims a new random ID first, and only then deletes the old mailbox and identity mapping,
     * so a failure (e.g. offline) leaves the current identity working.
     * Triggers the post-regeneration username dialog on success.
     */
    fun generateNewId(onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            identityJob?.join()
            val oldId = _myId.value
            val oldVerified = identityVerified

            mailboxListenerRegistration?.remove()
            mailboxListenerRegistration = null
            identityVerified = false

            if (!claimNewRandomId()) {
                if (oldVerified && oldId.isNotEmpty()) onIdentityReady(oldId)
                onResult(false)
                return@launch
            }

            if (oldId.isNotEmpty() && oldVerified) {
                repository.clearMailbox(oldId)
                repository.clearIdentityMapping(oldId)
            }
            onResult(true)
            _showUsernameDialogAfterRegenerate.value = true
        }
    }

    fun saveDisplayName(name: String) {
        viewModelScope.launch {
            val trimmed = name.trim()
            if (isValidDisplayName(trimmed)) {
                userPrefsRepo.saveDisplayName(trimmed)
                _hasUsername.value = true
            }
        }
    }

    fun removeMessageById(peerId: String, messageId: String) {
        val currentMap = _conversations.value.toMutableMap()
        val list = currentMap[peerId].orEmpty().filterNot { it.id == messageId }
        if (list.isEmpty()) {
            currentMap.remove(peerId)
        } else {
            currentMap[peerId] = list
        }
        _conversations.value = currentMap
    }

    /**
     * Called when the activity returns to the foreground: resets the background message counter
     * and clears the new-message notification.
     */
    fun onAppForeground() {
        backgroundMessageCount = 0
        NotificationManagerCompat.from(getApplication<Application>())
            .cancel(MessageNotifier.NEW_MESSAGE_NOTIFICATION_ID)
    }

    private fun isAppInForeground(): Boolean =
        getApplication<Application>()
            .getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(AppConstants.KEY_IS_FOREGROUND, false)

    /**
     * The live listener deletes messages from Firestore as soon as it receives them, so the
     * periodic worker never sees them. When the app is in the background, notify from here.
     */
    private fun notifyIfInBackground(senderId: String, senderName: String?) {
        if (isAppInForeground()) return
        backgroundMessageCount++
        MessageNotifier.showNewMessages(
            context = getApplication(),
            count = backgroundMessageCount,
            senderLabel = senderName ?: senderId,
            senderId = senderId
        )
    }

    private fun startMailboxListener(id: String) {
        mailboxListenerRegistration?.remove()
        mailboxListenerRegistration = repository.listenToMailbox(
            myId = id,
            onMessageReceived = { senderId, rawSenderName, text, timestamp ->
                val sanitizedSenderName = sanitizeSenderName(rawSenderName)

                val incomingMessage = ChatMessage(
                    text = text,
                    timestamp = timestamp,
                    isMine = false
                )
                val currentMap = _conversations.value.toMutableMap()
                val peerMessages = currentMap[senderId].orEmpty().toMutableList()
                peerMessages.add(incomingMessage)
                currentMap[senderId] = peerMessages
                _conversations.value = currentMap

                viewModelScope.launch {
                    contactDao.insertContact(ContactEntity(peerId = senderId))
                    if (!sanitizedSenderName.isNullOrBlank()) {
                        contactDao.updateDisplayName(senderId, sanitizedSenderName)
                    }
                    contactDao.updateLastMessage(senderId, text, timestamp)
                }

                notifyIfInBackground(senderId, sanitizedSenderName)
                true
            },
            onError = { e ->
                // A snapshot listener stops for good after an error. Drop the verified flag so the
                // identity is checked again (and the listener restarted) when the network returns.
                identityVerified = false
                mailboxListenerRegistration = null
                viewModelScope.launch {
                    val permissionDenied = (e as? FirebaseFirestoreException)?.code ==
                        FirebaseFirestoreException.Code.PERMISSION_DENIED
                    _uiEvent.send(
                        if (permissionDenied) "Mesaj kutusuna erişim reddedildi, kimlik yeniden doğrulanacak"
                        else "Mesaj kutusu dinlenirken hata oluştu"
                    )
                }
            }
        )
    }

    /**
     * Validates and registers a peer ID to start a conversation (persisted in Room).
     * Returns true if valid format, false otherwise.
     */
    fun startChatWithPeer(code: String): Boolean {
        val formattedCode = code.trim().uppercase()
        if (!VALID_CODE_REGEX.matches(formattedCode)) {
            return false
        }
        if (formattedCode == _myId.value) {
            viewModelScope.launch {
                _uiEvent.send("Kendi kimliğinize mesaj gönderemezsiniz")
            }
            return false
        }

        viewModelScope.launch {
            contactDao.insertContact(ContactEntity(peerId = formattedCode))
        }
        return true
    }

    fun deleteContact(peerId: String) {
        viewModelScope.launch {
            contactDao.deleteContactByPeerId(peerId)
        }
        val currentMap = _conversations.value.toMutableMap()
        currentMap.remove(peerId)
        _conversations.value = currentMap
    }

    /**
     * Appends message locally (optimistic UI) and pushes to recipient mailbox in Firestore.
     */
    fun sendMessage(recipientId: String, text: String) {
        val trimmedText = text.trim()
        if (trimmedText.isEmpty()) return
        if (trimmedText.length > MAX_MESSAGE_LENGTH) {
            viewModelScope.launch {
                _uiEvent.send("Mesaj çok uzun (en fazla $MAX_MESSAGE_LENGTH karakter)")
            }
            return
        }

        val currentName = displayName.value ?: "İsimsiz"
        val sanitizedSenderName = sanitizeSenderName(currentName) ?: "İsimsiz"

        val newMessage = ChatMessage(
            text = trimmedText,
            timestamp = System.currentTimeMillis(),
            isMine = true
        )
        val currentMap = _conversations.value.toMutableMap()
        val peerMessages = currentMap[recipientId].orEmpty().toMutableList()
        peerMessages.add(newMessage)
        currentMap[recipientId] = peerMessages
        _conversations.value = currentMap

        viewModelScope.launch {
            contactDao.insertContact(ContactEntity(peerId = recipientId))
            contactDao.updateLastMessage(recipientId, trimmedText, newMessage.timestamp)
        }

        if (!isOnline) {
            viewModelScope.launch {
                _uiEvent.send("İnternet bağlantısı yok, mesaj gönderilemedi")
            }
            return
        }

        repository.sendMessage(
            recipientId = recipientId,
            senderId = _myId.value,
            senderName = sanitizedSenderName,
            text = trimmedText,
            onSuccess = {
                // Sent successfully
            },
            onError = { e ->
                val permissionDenied = (e as? FirebaseFirestoreException)?.code ==
                    FirebaseFirestoreException.Code.PERMISSION_DENIED
                viewModelScope.launch {
                    _uiEvent.send(
                        if (permissionDenied) "Mesaj gönderilemedi: kimliğin henüz doğrulanmadı"
                        else "Mesaj gönderilemedi"
                    )
                }
            }
        )
    }

    fun formatConnectInput(input: String): String {
        val cleaned = input.uppercase().filter { it in CHAR_POOL }
        val limited = if (cleaned.length > 9) cleaned.substring(0, 9) else cleaned

        val result = StringBuilder()
        for (i in limited.indices) {
            if (i == 3 || i == 6) {
                result.append('-')
            }
            result.append(cleaned[i])
        }
        return result.toString()
    }

    override fun onCleared() {
        super.onCleared()
        mailboxListenerRegistration?.remove()
    }
}
