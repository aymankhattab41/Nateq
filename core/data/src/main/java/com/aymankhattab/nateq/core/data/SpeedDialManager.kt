package com.aymankhattab.nateq.core.data

import android.content.Context
import android.content.SharedPreferences

/**
 * مدير الذاكرة للاتصال السريع (1 - 10000 موقع).
 * يُخزَّن في مخزن الإعدادات الموحّد [SettingsRepository] حتى يمرّ
 * عبر قناة المزامنة والنسخ الاحتياطي نفسها، بلا ملف تفضيلات منفصل.
 */
object SpeedDialManager {

    private const val LEGACY_PREFS = "lord_speed_dial_prefs"
    private const val LEGACY_KEY_ASSIGNED = "assigned_slots"
    private const val LEGACY_PREFIX_NAME = "slot_name_"
    private const val LEGACY_PREFIX_PHONE = "slot_phone_"
    private const val LEGACY_PREFIX_CONTACT_ID = "slot_contact_id_"
    private const val LEGACY_PREFIX_LOOKUP_KEY = "slot_lookup_key_"
    private const val LEGACY_PREFIX_ROW_ID = "slot_phone_row_id_"

    const val MIN_SLOT = 1
    const val MAX_SLOT = 10000

    data class SpeedDialEntry(
        val slot: Int,
        val name: String,
        val phoneNumber: String,
        val contactId: Long? = null,
        val lookupKey: String? = null,
        val phoneRowId: Long? = null
    )

    data class SystemContactMatch(
        val contactId: Long,
        val lookupKey: String,
        val phoneRowId: Long,
        val name: String,
        val number: String
    )

    sealed class MigrationResult {
        data class Migrated(val entry: SpeedDialEntry) : MigrationResult()
        object NotNeeded : MigrationResult()
        object Ambiguous : MigrationResult()
        object NotFound : MigrationResult()
    }

    private fun prefs(context: Context): SharedPreferences {
        val target = SettingsRepository.activeInstanceOrCreate(context).prefs
        migrateLegacyOnce(context, target)
        return target
    }

    /** ترحيل لمرة واحدة من ملف الاتصال السريع القديم إلى المخزن الموحّد. */
    private fun migrateLegacyOnce(
        context: Context,
        target: SharedPreferences
    ) {
        if (target.contains(SettingsRepository.KEY_SPEED_DIAL_MIGRATED)) {
            return
        }
        val old = context.getSharedPreferences(
            LEGACY_PREFS, Context.MODE_PRIVATE
        )
        val oldValues = HashMap(old.all)
        val editor = target.edit()
        for ((key, value) in oldValues) {
            val mapped = when {
                key == LEGACY_KEY_ASSIGNED ->
                    SettingsRepository.KEY_SPEED_DIAL_SLOTS
                key.startsWith(LEGACY_PREFIX_NAME) ->
                    SettingsRepository.PREFIX_SPEED_DIAL_NAME +
                        key.removePrefix(LEGACY_PREFIX_NAME)
                key.startsWith(LEGACY_PREFIX_ROW_ID) ->
                    SettingsRepository.PREFIX_SPEED_DIAL_ROW_ID +
                        key.removePrefix(LEGACY_PREFIX_ROW_ID)
                key.startsWith(LEGACY_PREFIX_PHONE) ->
                    SettingsRepository.PREFIX_SPEED_DIAL_PHONE +
                        key.removePrefix(LEGACY_PREFIX_PHONE)
                key.startsWith(LEGACY_PREFIX_CONTACT_ID) ->
                    SettingsRepository.PREFIX_SPEED_DIAL_CONTACT_ID +
                        key.removePrefix(LEGACY_PREFIX_CONTACT_ID)
                key.startsWith(LEGACY_PREFIX_LOOKUP_KEY) ->
                    SettingsRepository.PREFIX_SPEED_DIAL_LOOKUP_KEY +
                        key.removePrefix(LEGACY_PREFIX_LOOKUP_KEY)
                else -> continue
            }
            putValue(editor, mapped, value)
        }
        editor.putBoolean(
            SettingsRepository.KEY_SPEED_DIAL_MIGRATED, true
        ).apply()
        if (oldValues.isNotEmpty()) old.edit().clear().apply()
    }

    private fun putValue(
        editor: SharedPreferences.Editor,
        key: String,
        value: Any?
    ) {
        when (value) {
            is String -> editor.putString(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is Set<*> -> {
                @Suppress("UNCHECKED_CAST")
                editor.putStringSet(key, value as Set<String>)
            }
        }
    }

    fun isValidSlot(slot: Int): Boolean = slot in MIN_SLOT..MAX_SLOT

    fun getSlot(context: Context, slot: Int): SpeedDialEntry? {
        if (!isValidSlot(slot)) return null
        val p = prefs(context)
        val nameKey = SettingsRepository.PREFIX_SPEED_DIAL_NAME + slot
        val phoneKey = SettingsRepository.PREFIX_SPEED_DIAL_PHONE + slot
        val name = p.getString(nameKey, null) ?: return null
        val phone = p.getString(phoneKey, null) ?: return null

        val idKey = SettingsRepository.PREFIX_SPEED_DIAL_CONTACT_ID + slot
        val contactId = if (p.contains(idKey)) {
            val id = p.getLong(idKey, 0L)
            if (id > 0L) id else null
        } else null

        val lookupKey = p.getString(
            SettingsRepository.PREFIX_SPEED_DIAL_LOOKUP_KEY + slot,
            null
        )

        val rowKey = SettingsRepository.PREFIX_SPEED_DIAL_ROW_ID + slot
        val phoneRowId = if (p.contains(rowKey)) {
            val rid = p.getLong(rowKey, 0L)
            if (rid > 0L) rid else null
        } else null

        return SpeedDialEntry(
            slot = slot,
            name = name,
            phoneNumber = phone,
            contactId = contactId,
            lookupKey = lookupKey,
            phoneRowId = phoneRowId
        )
    }

    fun saveSlot(
        context: Context,
        slot: Int,
        name: String,
        phoneNumber: String,
        contactId: Long? = null,
        lookupKey: String? = null,
        phoneRowId: Long? = null
    ): Boolean {
        if (!isValidSlot(slot)) return false
        val p = prefs(context)
        val currentSet = p.getStringSet(
            SettingsRepository.KEY_SPEED_DIAL_SLOTS, emptySet()
        )?.toMutableSet() ?: mutableSetOf()
        currentSet.add(slot.toString())

        val editor = p.edit()
            .putString(
                SettingsRepository.PREFIX_SPEED_DIAL_NAME + slot,
                name.trim()
            )
            .putString(
                SettingsRepository.PREFIX_SPEED_DIAL_PHONE + slot,
                phoneNumber.trim()
            )
            .putStringSet(
                SettingsRepository.KEY_SPEED_DIAL_SLOTS, currentSet
            )

        val idKey = SettingsRepository.PREFIX_SPEED_DIAL_CONTACT_ID + slot
        if (contactId != null && contactId > 0L) {
            editor.putLong(idKey, contactId)
        } else {
            editor.remove(idKey)
        }

        val lookup = SettingsRepository.PREFIX_SPEED_DIAL_LOOKUP_KEY + slot
        if (!lookupKey.isNullOrBlank()) {
            editor.putString(lookup, lookupKey.trim())
        } else {
            editor.remove(lookup)
        }

        val rowKey = SettingsRepository.PREFIX_SPEED_DIAL_ROW_ID + slot
        if (phoneRowId != null && phoneRowId > 0L) {
            editor.putLong(rowKey, phoneRowId)
        } else {
            editor.remove(rowKey)
        }

        editor.apply()
        return true
    }

    fun deleteSlot(context: Context, slot: Int): Boolean {
        if (!isValidSlot(slot)) return false
        val p = prefs(context)
        val currentSet = p.getStringSet(
            SettingsRepository.KEY_SPEED_DIAL_SLOTS, emptySet()
        )?.toMutableSet() ?: mutableSetOf()
        currentSet.remove(slot.toString())

        p.edit()
            .remove(SettingsRepository.PREFIX_SPEED_DIAL_NAME + slot)
            .remove(SettingsRepository.PREFIX_SPEED_DIAL_PHONE + slot)
            .remove(
                SettingsRepository.PREFIX_SPEED_DIAL_CONTACT_ID + slot
            )
            .remove(
                SettingsRepository.PREFIX_SPEED_DIAL_LOOKUP_KEY + slot
            )
            .remove(
                SettingsRepository.PREFIX_SPEED_DIAL_ROW_ID + slot
            )
            .putStringSet(
                SettingsRepository.KEY_SPEED_DIAL_SLOTS, currentSet
            )
            .apply()
        return true
    }

    fun getAllAssignedSlots(context: Context): List<SpeedDialEntry> {
        val p = prefs(context)
        val currentSet = p.getStringSet(
            SettingsRepository.KEY_SPEED_DIAL_SLOTS, emptySet()
        ) ?: emptySet()
        val list = mutableListOf<SpeedDialEntry>()
        for (slotStr in currentSet) {
            val slot = slotStr.toIntOrNull() ?: continue
            if (!isValidSlot(slot)) continue
            val entry = getSlot(context, slot) ?: continue
            list.add(entry)
        }
        return list.sortedBy { it.slot }
    }

    fun migrateSlotIfPossible(
        context: Context,
        slot: Int,
        matches: List<SystemContactMatch>
    ): MigrationResult {
        val entry = getSlot(context, slot) ?: return MigrationResult.NotFound
        if (entry.contactId != null && entry.contactId > 0L) {
            return MigrationResult.NotNeeded
        }
        return if (matches.size == 1) {
            val match = matches[0]
            saveSlot(
                context = context,
                slot = slot,
                name = match.name,
                phoneNumber = match.number,
                contactId = match.contactId,
                lookupKey = match.lookupKey,
                phoneRowId = match.phoneRowId
            )
            val updated = getSlot(context, slot) ?: entry
            MigrationResult.Migrated(updated)
        } else if (matches.size > 1) {
            MigrationResult.Ambiguous
        } else {
            MigrationResult.NotFound
        }
    }

    /** لا يمسح بقية الإعدادات — فقط مفاتيح الاتصال السريع. */
    fun clearAll(context: Context) {
        val p = prefs(context)
        val editor = p.edit()
        for (key in p.all.keys) {
            if (key.startsWith(SettingsRepository.PREFIX_SPEED_DIAL) ||
                key == SettingsRepository.KEY_SPEED_DIAL_SLOTS
            ) {
                editor.remove(key)
            }
        }
        editor.apply()
        val old = context.getSharedPreferences(
            LEGACY_PREFS, Context.MODE_PRIVATE
        )
        if (old.all.isNotEmpty()) old.edit().clear().apply()
    }
}
