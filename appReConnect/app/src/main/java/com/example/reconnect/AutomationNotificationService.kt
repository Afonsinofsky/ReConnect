package com.example.reconnect

import android.Manifest
import android.app.Notification
import android.app.Person
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.ContactsContract
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.net.toUri

/**
 * Serviço de escuta de notificações.
 * Captura o número de telemóvel de chamadas/mensagens/notificações,
 * converte no slot associado (0-9) e envia apenas esse número para o ESP32-C6.
 */
class AutomationNotificationService : NotificationListenerService() {

    companion object {
        private const val TAG = "NotifService"
        private val BIDI_REGEX = Regex("[\u200E\u200F\u202A-\u202E\u2066-\u2069]")
        private val PHONE_REGEX = Regex("""\+?\d[\d\s\-().]{5,}\d""")
        private val TRAILING_COUNT_REGEX = Regex("""\s*\(\d+\)\s*$""")
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.d(TAG, "NotificationListenerService ligado — a iniciar BLE")
        BleHolder.getOrCreate(applicationContext).scanAndConnect()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        sbn ?: return

        if (sbn.packageName == packageName) return
        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val extras = notification.extras ?: Bundle.EMPTY
        val slot = findMatchingSlot(notification, extras, sbn.packageName) ?: return

        Log.d(TAG, "Número reconhecido -> a enviar slot $slot para o ESP32-C6")
        SlotDispatcher.dispatchSlot(applicationContext, slot)
    }

    private fun findMatchingSlot(
        notification: Notification,
        extras: Bundle,
        appPackage: String,
    ): Int? {
        val phoneCandidates = mutableListOf<String>()
        val contactNames = mutableListOf<String>()
        val contactUris = mutableListOf<Uri>()

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()

        // 1. Extrair números dos campos de texto da notificação
        val textFields = buildList {
            add(title)
            add(text)
            add(bigText)
            extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()?.let(::add)
            extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.let(::add)
            extras.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString()?.let(::add)
            extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { line ->
                line?.toString()?.let(::add)
            }
        }
        textFields.forEach { field ->
            phoneCandidates.addAll(extractPhoneNumbers(field))
        }

        if (title.isNotBlank()) {
            addNameVariants(title, contactNames)
        }

        // 2. Extrair número ou contacto de Person / MessagingStyle
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            extractFromPeopleList(extras, phoneCandidates, contactNames, contactUris)
            extractFromMessages(extras, phoneCandidates, contactNames, contactUris)
        }

        @Suppress("DEPRECATION")
        extras.getStringArray(Notification.EXTRA_PEOPLE)?.forEach { uriString ->
            parseContactUriString(uriString, phoneCandidates, contactUris)
        }

        PhoneMapping.findSlotForAnyPhone(this, phoneCandidates)?.let { return it }

        // 3. Se a notificação mostrar o nome do contacto guardado, consultar ContactsContract
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            for (uri in contactUris) {
                PhoneMapping.findSlotForAnyPhone(this, lookupPhonesByContactUri(uri))?.let { return it }
            }
            for (name in contactNames.distinct()) {
                PhoneMapping.findSlotForAnyPhone(this, lookupPhonesByDisplayName(name))?.let { return it }
            }
        }

        // 4. Fallback via PhoneStateReceiver / SmsReceiver para chamadas e SMS
        if (isCallOrSmsNotification(notification, appPackage)) {
            RecentTelephonyCache.getRecentNumber()?.let { recentNumber ->
                PhoneMapping.findSlotForPhone(this, recentNumber)?.let { return it }
            }
        }

        return null
    }

    private fun addNameVariants(rawName: String, contactNames: MutableList<String>) {
        val clean = cleanBidi(rawName).trim()
        if (clean.isEmpty()) return
        contactNames.add(clean)
        val withoutCount = clean.replace(TRAILING_COUNT_REGEX, "").trim()
        if (withoutCount.isNotEmpty() && (withoutCount != clean)) {
            contactNames.add(withoutCount)
        }
        val withoutTilde = withoutCount.removePrefix("~").trim()
        if (withoutTilde.isNotEmpty() && (withoutTilde != withoutCount)) {
            contactNames.add(withoutTilde)
        }
    }

    private fun extractFromPeopleList(
        extras: Bundle,
        phoneCandidates: MutableList<String>,
        contactNames: MutableList<String>,
        contactUris: MutableList<Uri>,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return

        val people: ArrayList<Person>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST, Person::class.java)
        } else {
            @Suppress("DEPRECATION")
            extras.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST)
        }

        people?.forEach { person ->
            collectPerson(person, phoneCandidates, contactNames, contactUris)
        }
    }

    private fun extractFromMessages(
        extras: Bundle,
        phoneCandidates: MutableList<String>,
        contactNames: MutableList<String>,
        contactUris: MutableList<Uri>,
    ) {
        val rawMessages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelableArray(Notification.EXTRA_MESSAGES, Bundle::class.java)
        } else {
            @Suppress("DEPRECATION")
            extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        }

        rawMessages?.forEach { item ->
            val msgBundle = (item as? Bundle) ?: return@forEach

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val senderPerson = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    msgBundle.getParcelable("sender_person", Person::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    msgBundle.getParcelable("sender_person")
                }
                senderPerson?.let { collectPerson(it, phoneCandidates, contactNames, contactUris) }
            }

            msgBundle.getCharSequence("sender")?.toString()?.takeIf { it.isNotBlank() }?.let {
                addNameVariants(it, contactNames)
                phoneCandidates.addAll(extractPhoneNumbers(it))
            }

            msgBundle.getCharSequence("text")?.toString()?.let {
                phoneCandidates.addAll(extractPhoneNumbers(it))
            }
        }
    }

    private fun collectPerson(
        person: Person,
        phoneCandidates: MutableList<String>,
        contactNames: MutableList<String>,
        contactUris: MutableList<Uri>,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        person.uri?.let { parseContactUriString(it, phoneCandidates, contactUris) }
        person.name?.toString()?.takeIf { it.isNotBlank() }?.let {
            addNameVariants(it, contactNames)
            phoneCandidates.addAll(extractPhoneNumbers(it))
        }
    }

    private fun parseContactUriString(
        uriString: String,
        phoneCandidates: MutableList<String>,
        contactUris: MutableList<Uri>,
    ) {
        when {
            uriString.startsWith("tel:", ignoreCase = true) -> {
                phoneCandidates.add(Uri.decode(uriString.removePrefix("tel:")))
            }
            uriString.startsWith("content://", ignoreCase = true) -> {
                contactUris.add(uriString.toUri())
            }
        }
    }

    private fun isCallOrSmsNotification(notification: Notification, appPackage: String): Boolean {
        if ((notification.category == Notification.CATEGORY_CALL) ||
            (notification.category == Notification.CATEGORY_MESSAGE)
        ) {
            return true
        }
        val lower = appPackage.lowercase()
        return lower.contains("dialer") ||
            lower.contains("telecom") ||
            lower.contains("incallui") ||
            lower.contains("phone") ||
            lower.contains("messaging") ||
            lower.contains("mms")
    }

    private fun lookupPhonesByContactUri(contactUri: Uri): List<String> {
        val result = mutableListOf<String>()
        try {
            val lookupUri = ContactsContract.Contacts.lookupContact(contentResolver, contactUri) ?: return result
            val contactId = contentResolver.query(
                lookupUri,
                arrayOf(ContactsContract.Contacts._ID),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            } ?: return result

            contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?",
                arrayOf(contactId),
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    cursor.getString(0)?.let(result::add)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Erro ao consultar contacto por URI: ${e.message}")
        }
        return result
    }

    private fun lookupPhonesByDisplayName(displayName: String): List<String> {
        val result = mutableListOf<String>()
        if (displayName.isBlank()) return result
        try {
            contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} = ?",
                arrayOf(displayName),
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    cursor.getString(0)?.let(result::add)
                }
            }

            if (result.isEmpty()) {
                val filterUri = Uri.withAppendedPath(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI,
                    Uri.encode(displayName),
                )
                contentResolver.query(
                    filterUri,
                    arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        cursor.getString(0)?.let(result::add)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Erro ao consultar contacto por nome: ${e.message}")
        }
        return result
    }

    private fun cleanBidi(text: String): String =
        text.replace(BIDI_REGEX, "").replace('\u00A0', ' ')

    private fun extractPhoneNumbers(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val cleaned = cleanBidi(text)
        return PHONE_REGEX.findAll(cleaned)
            .map { match -> match.value.filter { it.isDigit() || (it == '+') } }
            .filter { digits -> digits.count { it.isDigit() } >= 7 }
            .toList()
    }
}
