package local.oss.chronicle.data.local

import android.content.SharedPreferences
import javax.inject.Inject

/** Locally persisted, user-authored removals from Home's Continue Listening section. */
class ContinueListeningDismissalStore
    @Inject
    constructor(private val sharedPreferences: SharedPreferences) {
        fun dismissedBookIds(): Set<String> =
            sharedPreferences.getStringSet(KEY_DISMISSED_BOOK_IDS, emptySet()).orEmpty().toSet()

        fun dismiss(bookId: String) {
            sharedPreferences.edit()
                .putStringSet(KEY_DISMISSED_BOOK_IDS, dismissedBookIds() + bookId)
                .apply()
        }

        fun clear(bookId: String) {
            val updated = dismissedBookIds() - bookId
            sharedPreferences.edit().putStringSet(KEY_DISMISSED_BOOK_IDS, updated).apply()
        }

        fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
            sharedPreferences.registerOnSharedPreferenceChangeListener(listener)
        }

        fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
            sharedPreferences.unregisterOnSharedPreferenceChangeListener(listener)
        }

        companion object {
            const val KEY_DISMISSED_BOOK_IDS = "continue_listening_dismissed_book_ids"
        }
    }
