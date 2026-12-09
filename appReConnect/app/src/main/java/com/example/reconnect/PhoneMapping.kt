package com.example.reconnect

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Gere o mapeamento entre slots (0-9) e números de telefone.
 * Usa SharedPreferences para persistir os dados.
 */
object PhoneMapping {

    private const val PREFS_NAME = "phone_mapping_prefs"
    private const val KEY_PREFIX = "slot_"
    private const val KEY_DEVICE_NAME = "esp_device_name"
    const val SLOT_COUNT = 10
    const val DEFAULT_DEVICE_NAME = "ESP32C6_Notif"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Guarda o nome do dispositivo BLE (ESP32) a emparelhar. */
    fun setDeviceName(context: Context, name: String) {
        prefs(context).edit { putString(KEY_DEVICE_NAME, name) }
    }

    /** Lê o nome configurado para o dispositivo ESP32. */
    fun getDeviceName(context: Context): String =
        prefs(context).getString(KEY_DEVICE_NAME, DEFAULT_DEVICE_NAME) ?: DEFAULT_DEVICE_NAME

    /** Devolve o nome efetivo para o scan (usa o padrão se estiver em branco). */
    fun getEffectiveDeviceName(context: Context): String =
        getDeviceName(context).trim().ifEmpty { DEFAULT_DEVICE_NAME }

    /** Guarda o número de telefone para um slot (0-9). */
    fun setPhone(context: Context, slot: Int, phone: String) {
        prefs(context).edit { putString("$KEY_PREFIX$slot", phone.trim()) }
    }

    /** Lê o número de telefone de um slot (0-9). */
    fun getPhone(context: Context, slot: Int): String =
        prefs(context).getString("$KEY_PREFIX$slot", "") ?: ""

    /** Lê todos os 10 slots como uma lista. */
    fun getAll(context: Context): List<String> =
        (0 until SLOT_COUNT).map { getPhone(context, it) }

    /**
     * Dado um número de telefone (vindo de uma notificação, chamada ou SMS),
     * devolve o índice do slot (0-9) ao qual está associado, ou null se não estiver mapeado.
     *
     * Normaliza os dígitos (remove espaços, hífens, +, carateres invisíveis) e compara:
     * - os últimos 9 dígitos quando ambos têm >= 9 dígitos (lida com +351, 00351, etc.), ou
     * - a correspondência exata quando um dos números é mais curto (ex: números internos/curtos >= 4 dígitos).
     */
    fun findSlotForPhone(context: Context, incomingPhone: String): Int? {
        val incomingAllDigits = incomingPhone.filter { it.isDigit() }
        if (incomingAllDigits.length < 4) return null

        val incomingLast9 = incomingAllDigits.takeLast(9)

        for (slot in 0 until SLOT_COUNT) {
            val saved = getPhone(context, slot)
            if (saved.isBlank()) continue
            val savedAllDigits = saved.filter { it.isDigit() }
            if (savedAllDigits.length < 4) continue

            val matches = if ((savedAllDigits.length >= 9) && (incomingAllDigits.length >= 9)) {
                savedAllDigits.takeLast(9) == incomingLast9
            } else {
                savedAllDigits == incomingAllDigits
            }

            if (matches) {
                return slot
            }
        }
        return null
    }

    /** Procura o primeiro slot correspondente a qualquer um dos números fornecidos. */
    fun findSlotForAnyPhone(context: Context, candidates: Iterable<String>): Int? =
        candidates.firstNotNullOfOrNull { findSlotForPhone(context, it) }
}
