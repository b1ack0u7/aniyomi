package eu.kanade.tachiyomi.data.preference

import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.preference.PreferenceDataStore
import tachiyomi.core.common.preference.CategoryPreferenceWitness

class SharedPreferencesDataStore(private val prefs: SharedPreferences) : PreferenceDataStore() {

    override fun getBoolean(key: String?, defValue: Boolean): Boolean {
        return prefs.getBoolean(key, defValue)
    }

    override fun putBoolean(key: String?, value: Boolean) {
        edit {
            putBoolean(key, value)
        }
    }

    override fun getInt(key: String?, defValue: Int): Int {
        return prefs.getInt(key, defValue)
    }

    override fun putInt(key: String?, value: Int) {
        edit {
            putInt(key, value)
        }
    }

    override fun getLong(key: String?, defValue: Long): Long {
        return prefs.getLong(key, defValue)
    }

    override fun putLong(key: String?, value: Long) {
        edit {
            putLong(key, value)
        }
    }

    override fun getFloat(key: String?, defValue: Float): Float {
        return prefs.getFloat(key, defValue)
    }

    override fun putFloat(key: String?, value: Float) {
        edit {
            putFloat(key, value)
        }
    }

    override fun getString(key: String?, defValue: String?): String? {
        return prefs.getString(key, defValue)
    }

    override fun putString(key: String?, value: String?) {
        edit {
            putString(key, value)
        }
    }

    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
        return prefs.getStringSet(key, defValues)
    }

    override fun putStringSet(key: String?, values: MutableSet<String>?) {
        edit {
            putStringSet(key, values)
        }
    }
    private inline fun edit(write: SharedPreferences.Editor.() -> Unit) {
        synchronized(CategoryPreferenceWitness.lock) {
            prefs.edit(action = write)
        }
    }
}
