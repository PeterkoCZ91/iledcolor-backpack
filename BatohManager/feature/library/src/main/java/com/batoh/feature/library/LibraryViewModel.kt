package com.batoh.feature.library

import android.app.Application
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.core.content.ContextCompat
import com.batoh.core.common.Result
import com.batoh.core.domain.model.Gif
import com.batoh.core.domain.usecase.DeleteGifUseCase
import com.batoh.core.domain.model.GifRenameException
import com.batoh.core.domain.model.LibraryEntry
import com.batoh.core.domain.usecase.GetLibraryEntriesUseCase
import com.batoh.core.domain.usecase.RenameGifUseCase
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import com.batoh.core.domain.usecase.ImportGifUseCase
import com.batoh.core.domain.usecase.InspectGifUseCase
import kotlinx.coroutines.launch
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import javax.inject.Inject

/** State of the "Find duplicates" tool; null in the ViewModel means the dialog is closed. */
sealed interface DuplicateScanState {
    object Scanning : DuplicateScanState
    /** [groups] hold collection GIFs (first = suggested original to keep); empty = no duplicates. */
    data class Done(val groups: List<List<Gif>>) : DuplicateScanState
}

sealed interface LibraryUiState {
    object Loading : LibraryUiState
    /**
     * The collection is not empty. [entries] are already filtered by [query] and sorted;
     * they may be empty when nothing matches the search.
     */
    data class Success(
        val entries: List<LibraryEntry>,
        val summary: LibrarySummary,
        val query: String = "",
        val sort: LibrarySort = LibrarySort.DEFAULT
    ) : LibraryUiState {
        val gifs: List<Gif> get() = entries.map { it.gif }
    }
    data class Error(val message: String) : LibraryUiState
    object Empty : LibraryUiState
}

@HiltViewModel
class LibraryViewModel @Inject constructor(
    application: Application,
    private val getLibraryEntriesUseCase: GetLibraryEntriesUseCase,
    private val savedStateHandle: SavedStateHandle,
    private val deleteGifUseCase: DeleteGifUseCase,
    private val renameGifUseCase: RenameGifUseCase,
    private val importGifUseCase: ImportGifUseCase,
    private val inspectGifUseCase: InspectGifUseCase
) : AndroidViewModel(application) {
    private val _previewDiagnoses = MutableStateFlow<Map<String, PreviewDiagnosis>>(emptyMap())
    /** Keyed by [Gif.id]; only tiles whose preview failed have an entry. */
    val previewDiagnoses = _previewDiagnoses.asStateFlow()
    private val _actionMessage = MutableStateFlow<String?>(null)
    val actionMessage = _actionMessage.asStateFlow()
    private val _importing = MutableStateFlow(false)
    val importing = _importing.asStateFlow()
    private val _deleteConsent = MutableStateFlow<IntentSender?>(null)
    val deleteConsent = _deleteConsent.asStateFlow()
    private var pendingDelete: Gif? = null
    private var pendingDuplicateCount = 0
    /** Context of a batch delete (duplicates or selection) waiting for the system consent dialog. */
    private var pendingBatch: PendingBatch? = null
    private class PendingBatch(val bulk: Boolean, val deleted: Int, val failed: Int)
    private val _duplicates = MutableStateFlow<DuplicateScanState?>(null)
    val duplicates = _duplicates.asStateFlow()
    private var duplicateJob: kotlinx.coroutines.Job? = null
    fun showMessage(message: String) { _actionMessage.value = message }

    // Bumped by retry() to re-subscribe to the library source after a load error.
    private val reloadTrigger = MutableStateFlow(0)

    private val prefs = application.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
    /** Search text; kept in saved state so it survives process death, not app restarts. */
    val query: StateFlow<String> = savedStateHandle.getStateFlow(KEY_QUERY, "")
    private val _sort = MutableStateFlow(LibrarySort.fromPref(prefs.getString(PREF_SORT, null)))
    /** Sort order, persisted across app restarts. */
    val sort = _sort.asStateFlow()

    fun setQuery(value: String) { savedStateHandle[KEY_QUERY] = value.take(MAX_QUERY_LENGTH) }

    fun setSort(value: LibrarySort) {
        _sort.value = value
        prefs.edit().putString(PREF_SORT, value.prefValue).apply()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val uiState: StateFlow<LibraryUiState> = combine(
        reloadTrigger.flatMapLatest {
            // MediaStore refreshes (e.g. after a rename) emit Loading again; keep showing the
            // current collection until fresh data arrives instead of flashing the skeleton.
            var loaded = false
            getLibraryEntriesUseCase().filter { result ->
                if (result is Result.Loading) !loaded else { loaded = true; true }
            }
        },
        query,
        _sort
    ) { result, query, sort ->
            when (result) {
                is Result.Loading -> LibraryUiState.Loading
                is Result.Success -> {
                    val all = result.data
                    if (all.isEmpty()) LibraryUiState.Empty
                    else {
                        val shown = LibraryTools.filterAndSort(all, query, sort)
                        LibraryUiState.Success(shown, LibraryTools.summarize(shown, all), query, sort)
                    }
                }
                is Result.Error -> LibraryUiState.Error(localizedString(R.string.library_load_failed))
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = LibraryUiState.Loading
        )

    // Selection of GIFs to merge (ids in selection order); survives process death, deleted GIFs are filtered out.
    private val rawSelection: StateFlow<ArrayList<String>> =
        savedStateHandle.getStateFlow(KEY_SELECTION, ArrayList<String>())
    /** The whole collection regardless of search (a selected GIF may currently be filtered out); null = not loaded yet. */
    private val allGifs: StateFlow<List<Gif>?> = getLibraryEntriesUseCase()
        .filter { it is Result.Success }
        .map { (it as Result.Success).data.map { entry -> entry.gif } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val selection: StateFlow<List<String>> = combine(rawSelection, allGifs) { ids, gifs ->
        if (gifs == null) ids else LibrarySelection.prune(ids, gifs.map { it.id }.toSet())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private fun setSelection(ids: List<String>) { savedStateHandle[KEY_SELECTION] = ArrayList(ids) }

    /** Long press: starts selection with this GIF (an already selected one stays). */
    fun startSelection(gif: Gif) {
        if (gif.id !in selection.value) toggleSelection(gif)
    }

    fun toggleSelection(gif: Gif) {
        val current = selection.value
        // No cap here: a big selection is fine for deleting; only Join is limited (see canChain).
        _actionMessage.value = null
        setSelection(LibrarySelection.toggle(current, gif.id, max = Int.MAX_VALUE))
    }

    /** Selects every currently shown (searched/filtered) GIF, keeping the existing selection order. */
    fun selectAll(shown: List<Gif>) {
        _actionMessage.value = null
        setSelection(LibrarySelection.selectAll(selection.value, shown.map { it.id }))
    }

    fun clearSelection() = setSelection(emptyList())

    /** URIs of the selected GIFs in selection order, or an empty list if fewer than 2. */
    fun chainUris(): List<String> {
        val gifs = allGifs.value ?: return emptyList()
        val sel = selection.value
        if (!LibrarySelection.canChain(sel)) return emptyList()
        return LibrarySelection.uris(sel, gifs)
    }

    /** Recovery action for [LibraryUiState.Error]: reload the local library. */
    fun retry() { reloadTrigger.value++ }

    fun deleteGif(gif: Gif) {
        if (pendingDelete != null) return
        viewModelScope.launch {
            when (val result = deleteGifUseCase(gif)) {
                is Result.Success -> _actionMessage.value = localizedString(R.string.library_delete_success)
                is Result.Error -> {
                    val exception = result.exception
                    try {
                        val sender = when {
                            Build.VERSION.SDK_INT >= 30 && exception is SecurityException ->
                                MediaStore.createDeleteRequest(getApplication<Application>().contentResolver,
                                    listOf(Uri.parse(gif.originalUrl))).intentSender
                            Build.VERSION.SDK_INT == 29 && exception is android.app.RecoverableSecurityException ->
                                exception.userAction.actionIntent.intentSender
                            else -> null
                        }
                        if (sender != null) {
                            pendingDelete = gif
                            _deleteConsent.value = sender
                        } else _actionMessage.value = localizedString(R.string.library_delete_failed)
                    } catch (e: Exception) {
                        _actionMessage.value = localizedString(R.string.library_delete_failed)
                    }
                }
                Result.Loading -> _actionMessage.value = localizedString(R.string.library_delete_incomplete)
            }
        }
    }

    /** Hashes only files of equal size (off the main thread) and publishes the duplicate groups. */
    fun findDuplicates() {
        if (duplicateJob?.isActive == true) return
        _duplicates.value = DuplicateScanState.Scanning
        duplicateJob = viewModelScope.launch {
            try {
                val entries = (getLibraryEntriesUseCase().first { it is Result.Success } as Result.Success).data
                val byId = entries.associate { it.gif.id to it.gif }
                val resolver = getApplication<Application>().contentResolver
                val finder = DuplicateFinder { c ->
                    byId[c.id]?.let { resolver.openInputStream(Uri.parse(it.originalUrl)) }
                }
                val groups = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    finder.find(entries.map { DuplicateCandidate(it.gif.id, it.gif.title, it.sizeBytes) })
                }
                _duplicates.value = DuplicateScanState.Done(groups.map { g -> g.files.mapNotNull { byId[it.id] } })
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _duplicates.value = null
                _actionMessage.value = localizedString(R.string.library_duplicates_failed)
            }
        }
    }

    fun dismissDuplicates() {
        duplicateJob?.cancel()
        _duplicates.value = null
    }

    /**
     * Deletes the user-confirmed extra copies. Files Android refuses to delete directly are sent
     * as one system delete request (API 30+) so the user confirms once.
     */
    fun deleteDuplicates(gifs: List<Gif>) {
        _duplicates.value = null
        deleteBatch(gifs, bulk = false)
    }

    /** Deletes the selected GIFs (the screen asks for one confirmation first); same machinery as duplicates. */
    fun deleteSelected() {
        val gifs = LibrarySelection.resolve(selection.value, allGifs.value ?: return)
        if (gifs.isEmpty()) { clearSelection(); return }
        deleteBatch(gifs, bulk = true)
    }

    private fun deleteBatch(gifs: List<Gif>, bulk: Boolean) {
        if (gifs.isEmpty() || pendingDelete != null || pendingDuplicateCount > 0) return
        viewModelScope.launch {
            val needConsent = ArrayList<Gif>()
            var deleted = 0
            var failed = 0
            for (gif in gifs) {
                val result = deleteGifUseCase(gif)
                if (result is Result.Success) deleted++
                else if (result is Result.Error && Build.VERSION.SDK_INT >= 30 && result.exception is SecurityException) needConsent.add(gif)
                else failed++
            }
            if (Build.VERSION.SDK_INT >= 30 && needConsent.isNotEmpty()) {
                try {
                    val sender = MediaStore.createDeleteRequest(getApplication<Application>().contentResolver,
                        needConsent.map { Uri.parse(it.originalUrl) }).intentSender
                    pendingBatch = PendingBatch(bulk, deleted, failed)
                    pendingDuplicateCount = needConsent.size
                    _deleteConsent.value = sender
                    return@launch
                } catch (e: Exception) {
                    failed += needConsent.size
                }
            }
            finishBatch(bulk, deleted, failed)
        }
    }

    private fun finishBatch(bulk: Boolean, deleted: Int, failed: Int) {
        if (bulk) clearSelection()
        _actionMessage.value = if (bulk) bulkResultMessage(deleted, failed) else duplicatesResultMessage(deleted, failed)
    }

    /** Called when Coil cannot show a tile; reads the file to explain why and gate edit/send. */
    fun onPreviewFailed(gif: Gif) {
        if (_previewDiagnoses.value.containsKey(gif.id)) return
        _previewDiagnoses.value = _previewDiagnoses.value + (gif.id to PreviewDiagnosis.Checking)
        viewModelScope.launch {
            val diagnosis = try {
                inspectGifUseCase(gif).toDiagnosis()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                PreviewDiagnosis.Broken(com.batoh.core.domain.model.GifFileProblem.UNREADABLE)
            }
            if (_previewDiagnoses.value[gif.id] == PreviewDiagnosis.Checking) {
                _previewDiagnoses.value = _previewDiagnoses.value + (gif.id to diagnosis)
            }
        }
    }

    fun onPreviewLoaded(gif: Gif) {
        if (_previewDiagnoses.value.containsKey(gif.id)) _previewDiagnoses.value = _previewDiagnoses.value - gif.id
    }

    private val _renameConsent = MutableStateFlow<IntentSender?>(null)
    /** Write-access request to launch when Android refuses the rename (file of an older install). */
    val renameConsent = _renameConsent.asStateFlow()
    // Kept in SavedStateHandle: the system consent dialog can outlive the process.
    private val pendingRenameStore = PendingRenameStore(savedStateHandle)
    /** True between launching the system consent dialog and receiving its result. */
    private var renameConsentInFlight = false
    private val _renaming = MutableStateFlow(false)
    val renaming = _renaming.asStateFlow()

    fun renameGif(gif: Gif, newName: String) {
        // A pending rename blocks a new one only while its consent dialog is really open/launching;
        // a stale one (launch failed, result lost) is dropped so rename cannot stay "busy" forever.
        val consentOpen = _renameConsent.value != null || renameConsentInFlight
        if (_renaming.value || (pendingRenameStore.peek() != null && consentOpen)) {
            _actionMessage.value = localizedString(R.string.library_rename_busy)
            return
        }
        pendingRenameStore.take()
        _renaming.value = true
        viewModelScope.launch {
            try { handleRename(gif, newName, mayAskConsent = true) } finally { _renaming.value = false }
        }
    }

    private suspend fun handleRename(gif: Gif, newName: String, mayAskConsent: Boolean) {
        when (val result = renameGifUseCase(gif, newName)) {
            is Result.Success -> _actionMessage.value = localizedString(R.string.library_rename_success, result.data)
            is Result.Error -> {
                val exception = result.exception
                if (exception is GifRenameException) {
                    _actionMessage.value = localizedString(exception.failure.messageRes())
                    return
                }
                val sender = if (mayAskConsent && exception is SecurityException) {
                    try {
                        when {
                            Build.VERSION.SDK_INT >= 30 -> MediaStore.createWriteRequest(
                                getApplication<Application>().contentResolver,
                                listOf(Uri.parse(gif.originalUrl))).intentSender
                            Build.VERSION.SDK_INT == 29 && exception is android.app.RecoverableSecurityException ->
                                exception.userAction.actionIntent.intentSender
                            else -> null
                        }
                    } catch (e: Exception) { null }
                } else null
                if (sender != null) {
                    pendingRenameStore.save(gif, newName)
                    _renameConsent.value = sender
                } else {
                    _actionMessage.value = localizedString(
                        if (exception is SecurityException) R.string.library_rename_no_permission
                        else R.string.library_rename_failed)
                }
            }
            Result.Loading -> _actionMessage.value = localizedString(R.string.library_rename_failed)
        }
    }

    fun renameConsentLaunched() {
        _renameConsent.value = null
        renameConsentInFlight = true
    }
    fun renameConsentResult(approved: Boolean) {
        renameConsentInFlight = false
        val pending = pendingRenameStore.take()
        if (pending == null) {
            // Nothing to retry (e.g. state lost); tell the user instead of silently doing nothing.
            _actionMessage.value = localizedString(R.string.library_rename_failed)
            return
        }
        if (!approved) {
            _actionMessage.value = localizedString(R.string.library_rename_cancelled)
            return
        }
        _renaming.value = true
        viewModelScope.launch {
            // Retry once; a second refusal is reported instead of asking again.
            try { handleRename(pending.first, pending.second, mayAskConsent = false) } finally { _renaming.value = false }
        }
    }

    fun deleteConsentLaunched() { _deleteConsent.value = null }
    private fun duplicatesResultMessage(deleted: Int, failed: Int): String {
        val context = ContextCompat.getContextForLanguage(getApplication<Application>())
        val done = context.resources.getQuantityString(R.plurals.library_duplicates_result, deleted, deleted)
        return if (failed == 0) done else done + " " + context.getString(R.string.library_duplicates_delete_partial, failed)
    }

    private fun bulkResultMessage(deleted: Int, failed: Int): String {
        val context = ContextCompat.getContextForLanguage(getApplication<Application>())
        val done = if (deleted > 0) context.resources.getQuantityString(R.plurals.library_bulk_delete_result, deleted, deleted) else ""
        return if (failed == 0) done else (done + " " + context.getString(R.string.library_bulk_delete_partial, failed)).trim()
    }

    fun deleteConsentResult(approved: Boolean) {
        val dupCount = pendingDuplicateCount
        pendingDuplicateCount = 0
        if (dupCount > 0) {
            val batch = pendingBatch
            pendingBatch = null
            val bulk = batch?.bulk ?: false
            val deleted = (batch?.deleted ?: 0) + if (approved) dupCount else 0
            val failed = (batch?.failed ?: 0)
            if (deleted == 0 && failed == 0) _actionMessage.value = localizedString(R.string.library_delete_cancelled)
            else finishBatch(bulk, deleted, if (approved) failed else failed + dupCount)
            return
        }
        val gif = pendingDelete
        pendingDelete = null
        if (!approved) _actionMessage.value = localizedString(R.string.library_delete_cancelled)
        else if (Build.VERSION.SDK_INT == 29 && gif != null) deleteGif(gif)
        else _actionMessage.value = localizedString(R.string.library_delete_success)
    }

    fun importGif(uri: Uri) {
        if (_importing.value) return
        _importing.value = true
        _actionMessage.value = localizedString(R.string.library_importing_message)
        viewModelScope.launch {
            try {
                _actionMessage.value = when (val result = importGifUseCase(uri)) {
                    is Result.Success -> localizedString(R.string.library_import_success)
                    is Result.Error -> localizedString(R.string.library_import_failed)
                    Result.Loading -> localizedString(R.string.library_import_incomplete)
                }
            } finally { _importing.value = false }
        }
    }

    private fun localizedString(id: Int, vararg args: Any): String {
        val context = ContextCompat.getContextForLanguage(getApplication<Application>())
        return if (args.isEmpty()) context.getString(id) else context.getString(id, *args)
    }

    private companion object {
        const val PREFS_NAME = "library_prefs"
        const val PREF_SORT = "sort"
        const val KEY_QUERY = "library_query"
        const val KEY_SELECTION = "library_chain_selection"
        const val MAX_QUERY_LENGTH = 100
    }
}
