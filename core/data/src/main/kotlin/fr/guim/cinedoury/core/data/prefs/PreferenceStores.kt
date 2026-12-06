package fr.guim.cinedoury.core.data.prefs

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import fr.guim.cinedoury.core.source.FailureLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

/**
 * A DataStore of preferences that starts over when its file cannot be read (S7, `SPEC.md` § 4.34):
 * a settings file cut short (storage full, power lost) costs the settings, never a crash at every
 * start.
 */
fun preferencesStore(
    scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
    file: () -> File,
): DataStore<Preferences> =
    PreferenceDataStoreFactory.create(
        corruptionHandler =
            ReplaceFileCorruptionHandler { error ->
                FailureLog.error("Preferences: ${file().name} unreadable, started over", error)
                emptyPreferences()
            },
        scope = scope,
        produceFile = file,
    )
