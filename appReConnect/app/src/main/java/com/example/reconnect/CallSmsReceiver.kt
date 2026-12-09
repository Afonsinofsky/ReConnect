package com.example.reconnect

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.TelephonyManager
import android.util.Log

/**
 * Garante que apenas um único número (0-9) é enviado ao ESP32-C6 por chamada/SMS/notificação,
 * evitando envios duplicados quando tanto o BroadcastReceiver como o NotificationListenerService disparam.
 */
object SlotDispatcher {
    private const val DEDUPE_WINDOW_MS = 4_000L

    private var lastSlot: Int? = null
    private var lastSentMs: Long = 0L

    @Synchronized
    fun dispatchSlot(context: Context, slot: Int) {
        val now = System.currentTimeMillis()
        if ((lastSlot == slot) && ((now - lastSentMs) < DEDUPE_WINDOW_MS)) {
            Log.d("SlotDispatcher", "Slot $slot ignorado (já enviado recentemente)")
            return
        }
        lastSlot = slot
        lastSentMs = now
        BleHolder.getOrCreate(context.applicationContext).sendSlot(slot)
    }
}

/**
 * Guarda temporariamente o último número recebido via chamada ou SMS,
 * para ajudar o NotificationListenerService quando a notificação só mostra o nome do contacto.
 */
object RecentTelephonyCache {
    private const val EXPIRY_MS = 10_000L

    @Volatile
    private var lastNumber: String? = null

    @Volatile
    private var lastTimestampMs: Long = 0L

    fun record(number: String?) {
        val cleaned = number?.trim().orEmpty()
        if (cleaned.isNotEmpty()) {
            lastNumber = cleaned
            lastTimestampMs = System.currentTimeMillis()
        }
    }

    fun getRecentNumber(): String? {
        val number = lastNumber ?: return null
        return if ((System.currentTimeMillis() - lastTimestampMs) <= EXPIRY_MS) {
            number
        } else {
            null
        }
    }
}

/**
 * Captura chamadas recebidas diretamente do sistema para obter o número exato do chamador.
 */
class PhoneStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return

        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
        if (state == TelephonyManager.EXTRA_STATE_RINGING) {
            @Suppress("DEPRECATION")
            val incomingNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
            if (!incomingNumber.isNullOrBlank()) {
                Log.d("PhoneStateReceiver", "Chamada recebida de: $incomingNumber")
                RecentTelephonyCache.record(incomingNumber)
                PhoneMapping.findSlotForPhone(context, incomingNumber)?.let { slot ->
                    SlotDispatcher.dispatchSlot(context, slot)
                }
            }
        }
    }
}

/**
 * Captura SMS recebidas diretamente do sistema para obter o número exato do remetente.
 */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        val sender = messages.firstOrNull()?.originatingAddress
        if (!sender.isNullOrBlank()) {
            Log.d("SmsReceiver", "SMS recebido de: $sender")
            RecentTelephonyCache.record(sender)
            PhoneMapping.findSlotForPhone(context, sender)?.let { slot ->
                SlotDispatcher.dispatchSlot(context, slot)
            }
        }
    }
}
