package app.yoshisumi.kakushi

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class ProfileFormKind { MKDIR, RENAME, DUPLICATE, PROPERTIES }

// Keep the exact target the user saw, independent of asynchronous listing reloads.
internal class ProfileFormDraft(val kind: ProfileFormKind, val profile: ProfileInfo, val path: String) {
    val subscription = kind == ProfileFormKind.PROPERTIES && profile.host != null
    var name by mutableStateOf(when (kind) {
        ProfileFormKind.MKDIR -> ""
        ProfileFormKind.RENAME -> path.substringAfterLast('/')
        ProfileFormKind.DUPLICATE -> profile.name.take(96) + " (2)"
        ProfileFormKind.PROPERTIES -> profile.name
    })
    var interval by mutableStateOf(profile.minutes.toString())
    val source = TextFieldState()
    val valid: Boolean get() {
        val minutes = interval.toIntOrNull()
        return when (kind) {
            ProfileFormKind.MKDIR, ProfileFormKind.RENAME -> validLeaf(name.trim())
            else -> name.isNotBlank() && cleanProfileName(name) == name.trim()
        } && (!subscription || ((minutes == 0 || (minutes != null && minutes in 15..525600)) &&
            (source.text.isBlank() || subscriptionHost(source.text.toString()) != null)))
    }
}

internal class ProfileForms : ViewModel() {
    var draft by mutableStateOf<ProfileFormDraft?>(null)
        private set

    fun open(kind: ProfileFormKind, profile: ProfileInfo, path: String = "") {
        if (draft == null) draft = ProfileFormDraft(kind, profile, path)
    }

    fun dismiss(current: ProfileFormDraft): Boolean {
        if (draft !== current) return false
        draft = null
        return true
    }

    // Consume synchronously, then run an immutable snapshot in the shared write scope.
    fun save(current: ProfileFormDraft, operations: ProfileOperations, store: ProfileStore): Boolean {
        if (operations.busy || !current.valid || !dismiss(current)) return false
        val profile = current.profile
        val path = current.path
        val kind = current.kind
        val name = current.name.trim()
        val minutes = current.interval.toIntOrNull() ?: 0
        val source = current.source.text.toString()
        operations.submit {
            withContext(Dispatchers.IO) {
                when (kind) {
                    ProfileFormKind.DUPLICATE -> store.duplicate(profile, name)
                    ProfileFormKind.MKDIR -> store.manage(profile, join(path, name), mkdir = true)
                    ProfileFormKind.RENAME -> store.manage(profile, path, name)
                    ProfileFormKind.PROPERTIES -> if (source.isBlank()) store.edit(profile, name, minutes)
                        else store.update(profile, source, name, minutes)
                }
            }
        }
        return true
    }
}

internal fun join(folder: String, name: String) = if (folder.isEmpty()) name else "$folder/$name"
